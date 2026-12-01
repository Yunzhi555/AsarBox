package com.zansh.asarbox.asar;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.Closeable;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Iterator;

/**
 * 只读 asar 归档。
 *
 * 只解析文件头（JSON 文件树），文件内容全部按需从原文件读取，
 * 不解压、不复制，因此几 GB 的 asar 也能秒开。
 *
 * 布局（全部小端）：
 *   [4][headerPickleSize]
 *   [headerPayloadSize][jsonLength][json + 对齐填充]
 *   [文件数据...]
 *   headerPickleSize 含 header 的 Pickle 头，数据起点 = 8 + headerPickleSize
 */
public final class AsarArchive implements Closeable {

    /** 头部 JSON 上限，异常文件直接拒绝，避免把内存吃光 */
    private static final int MAX_HEADER_PICKLE = 128 * 1024 * 1024;

    private final File file;
    private final File unpackedDir;
    private final RandomAccessFile raf;
    private final FileChannel channel;
    private final long dataOffset;
    private final long archiveSize;
    private final AsarEntry root;

    private AsarArchive(File file, RandomAccessFile raf, long dataOffset, AsarEntry root) {
        this.file = file;
        this.unpackedDir = new File(file.getParentFile(), file.getName() + ".unpacked");
        this.raf = raf;
        this.channel = raf.getChannel();
        this.dataOffset = dataOffset;
        this.archiveSize = file.length();
        this.root = root;
    }

    public static AsarArchive open(File file) throws IOException, AsarException {
        if (file == null || !file.isFile()) {
            throw new AsarException("asar 文件不存在");
        }
        RandomAccessFile raf = new RandomAccessFile(file, "r");
        try {
            long fileLen = raf.length();
            if (fileLen < 8) {
                throw new AsarException("文件太小，不是有效的 asar 包");
            }

            byte[] head = new byte[8];
            raf.seek(0);
            raf.readFully(head);
            ByteBuffer hb = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
            int first = hb.getInt();
            int headerPickleSize = hb.getInt();

            if (first != 4 || headerPickleSize <= 0 || headerPickleSize > MAX_HEADER_PICKLE
                    || 8L + headerPickleSize > fileLen) {
                throw new AsarException(
                        "asar 头部结构异常。这个包可能被加密或改写过，当前版本无法读取。");
            }

            byte[] headerPickle = new byte[headerPickleSize];
            raf.seek(8);
            raf.readFully(headerPickle);
            ByteBuffer pb = ByteBuffer.wrap(headerPickle).order(ByteOrder.LITTLE_ENDIAN);
            // Pickle 负载长度（= headerPickleSize - 4），随后才是 JSON 字符串长度
            pb.getInt();
            int jsonLen = pb.getInt();
            if (jsonLen <= 0 || 8L + jsonLen > headerPickleSize) {
                throw new AsarException("asar 头部长度异常，无法解析。");
            }

            byte[] jsonBytes = Arrays.copyOfRange(headerPickle, 8, 8 + jsonLen);
            String json = new String(jsonBytes, StandardCharsets.UTF_8);
            // 部分打包工具会在 JSON 尾部补零
            int end = json.length();
            while (end > 0 && json.charAt(end - 1) == '\u0000') end--;
            json = json.substring(0, end);

            JSONObject obj;
            try {
                obj = new JSONObject(json);
            } catch (JSONException e) {
                throw new AsarException("asar 文件树解析失败，可能不是标准 asar 包。", e);
            }

            AsarEntry root = parseNode("", obj);
            if (!root.isDir) {
                throw new AsarException("asar 文件树缺少根目录。");
            }
            return new AsarArchive(file, raf, 8L + headerPickleSize, root);
        } catch (AsarException | IOException e) {
            raf.close();
            throw e;
        } catch (RuntimeException e) {
            raf.close();
            throw new AsarException("读取 asar 失败：" + e.getMessage(), e);
        }
    }

    private static AsarEntry parseNode(String path, JSONObject node) {
        JSONObject files = node.optJSONObject("files");
        if (files != null) {
            AsarEntry dir = new AsarEntry(path, true);
            Iterator<String> it = files.keys();
            while (it.hasNext()) {
                String name = it.next();
                JSONObject child = files.optJSONObject(name);
                if (child == null) continue;
                String childPath = path.isEmpty() ? name : path + "/" + name;
                dir.putChild(name, parseNode(childPath, child));
            }
            return dir;
        }

        AsarEntry entry = new AsarEntry(path, false);
        String link = node.has("link") ? node.optString("link", null) : null;
        long offset = -1;
        String offsetText = node.optString("offset", "");
        if (!offsetText.isEmpty()) {
            try {
                offset = Long.parseLong(offsetText);
            } catch (NumberFormatException ignored) {
            }
        }
        entry.setFileInfo(node.optLong("size", 0), offset,
                node.optBoolean("unpacked", false),
                node.optBoolean("executable", false),
                link);
        return entry;
    }

    public File file() {
        return file;
    }

    public long archiveSize() {
        return archiveSize;
    }

    public long dataOffset() {
        return dataOffset;
    }

    public AsarEntry root() {
        return root;
    }

    /**
     * 按路径查找节点。path 支持 "a/b/c"、"/a/b/c"；包含 ".." 或 NUL 时返回 null。
     */
    public AsarEntry resolve(String path) {
        String normalized;
        try {
            normalized = normalize(path);
        } catch (IllegalArgumentException e) {
            return null;
        }
        AsarEntry cur = root;
        if (normalized.isEmpty()) return cur;
        for (String seg : normalized.split("/")) {
            if (!cur.isDir) return null;
            cur = cur.child(seg);
            if (cur == null) return null;
        }
        // 解析 asar 内的符号链接
        int guard = 0;
        while (cur != null && cur.link() != null && guard++ < 16) {
            cur = resolve(cur.link());
        }
        return cur;
    }

    public static String normalize(String path) {
        if (path == null) return "";
        StringBuilder sb = new StringBuilder(path.length());
        for (String seg : path.split("/")) {
            if (seg.isEmpty() || ".".equals(seg)) continue;
            if ("..".equals(seg) || seg.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("bad path");
            }
            if (sb.length() > 0) sb.append('/');
            sb.append(seg);
        }
        return sb.toString();
    }

    /**
     * 从文件的 position 处读取最多 len 字节。
     *
     * @return 实际读到的字节数；position 越界或目录时返回 -1
     */
    public int read(AsarEntry entry, long position, byte[] buffer, int off, int len)
            throws IOException {
        if (entry == null || entry.isDir || position < 0 || position >= entry.size()) return -1;
        int want = (int) Math.min(len, entry.size() - position);
        if (want <= 0) return -1;

        if (entry.isUnpacked()) {
            File real = new File(unpackedDir, entry.path);
            if (!real.isFile()) {
                throw new FileNotFoundException("缺少解包文件：" + real.getName());
            }
            RandomAccessFile uf = new RandomAccessFile(real, "r");
            try {
                uf.seek(position);
                return uf.read(buffer, off, want);
            } finally {
                uf.close();
            }
        }

        if (entry.offset() < 0) {
            throw new FileNotFoundException("asar 条目缺少数据偏移：" + entry.path);
        }
        ByteBuffer bb = ByteBuffer.wrap(buffer, off, want);
        long base = dataOffset + entry.offset() + position;
        int read = 0;
        while (read < want) {
            int n = channel.read(bb, base + read);
            if (n <= 0) break;
            read += n;
        }
        return read == 0 ? -1 : read;
    }

    /** 读取整个条目（最多 maxBytes），用于读取配置、HTML 等小文件 */
    public byte[] readAll(AsarEntry entry, int maxBytes) throws IOException {
        if (entry == null || entry.isDir) return new byte[0];
        int size = (int) Math.min(entry.size(), Math.max(0, maxBytes));
        byte[] data = new byte[size];
        int off = 0;
        while (off < size) {
            int n = read(entry, off, data, off, size - off);
            if (n <= 0) break;
            off += n;
        }
        return off == size ? data : Arrays.copyOf(data, off);
    }

    public String readText(AsarEntry entry, int maxBytes) throws IOException {
        byte[] data = readAll(entry, maxBytes);
        String s = new String(data, StandardCharsets.UTF_8);
        if (!s.isEmpty() && s.charAt(0) == '\uFEFF') s = s.substring(1);
        return s;
    }

    @Override
    public void close() throws IOException {
        raf.close();
    }
}
