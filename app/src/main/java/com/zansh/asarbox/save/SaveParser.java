package com.zansh.asarbox.save;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 把外部存档文件解析成 SaveBundle。
 *
 * 支持的格式：
 *  - asarbox-state（应用自己导出的 state.json，含 localStorage / indexedDB / rpgSlots）
 *  - localstorage.json（扁平 key→value）
 *  - *.rpgsave（RPG Maker MV，原始 LZString base64 或明文 JSON）
 *  - *.rmmzsave（RPG Maker MZ，含 global.rmmzsave；原样保存，由页面脚本写入 localforage）
 *  - zip（压缩包内包含上述文件）
 */
public final class SaveParser {

    private static final int MAX_ENTRY_BYTES = 64 * 1024 * 1024;

    private SaveParser() {
    }

    public static SaveBundle parse(String name, byte[] data) throws SaveException {
        SaveBundle bundle = new SaveBundle();
        parseInto(bundle, name == null ? "" : name, data, 0);
        return bundle;
    }

    private static void parseInto(SaveBundle bundle, String name, byte[] data, int depth)
            throws SaveException {
        if (data == null || data.length == 0) {
            throw new SaveException("存档文件是空的");
        }
        if (depth > 2) {
            throw new SaveException("压缩包嵌套层数太多");
        }
        String lower = name.toLowerCase(Locale.ROOT);

        if (lower.endsWith(".rmmzsave") || lower.endsWith(".rmmzsave.json")) {
            addMzSave(bundle, name, data);
            return;
        }
        if (lower.endsWith(".zip") || isZip(data)) {
            parseZip(bundle, data, depth);
            return;
        }
        if (lower.endsWith(".rpgsave")) {
            addRpgSave(bundle, name, data);
            return;
        }

        String text = decodeText(data).trim();
        if (text.startsWith("{")) {
            JSONObject obj;
            try {
                obj = new JSONObject(text);
            } catch (JSONException e) {
                throw new SaveException("JSON 解析失败：" + e.getMessage());
            }
            if (obj.has("localStorage") || SaveBundle.FORMAT.equals(obj.optString("format"))) {
                bundle.mergeState(obj);
            } else {
                bundle.mergeFlat(obj);
            }
            return;
        }
        if (text.startsWith("[")) {
            throw new SaveException("这个 JSON 是数组，不是可识别的存档结构");
        }
        throw new SaveException("无法识别的存档格式：" + name);
    }

    private static void parseZip(SaveBundle bundle, byte[] data, int depth) throws SaveException {
        String lastError = null;
        boolean any = false;
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(data))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                String entryName = entry.getName();
                String lower = entryName.toLowerCase(Locale.ROOT);
                if (lower.startsWith("__macosx/") || lower.contains("/__macosx/")) continue;
                if (entryName.startsWith(".") || entryName.contains("/.")) continue;
                byte[] content = readLimited(zis, MAX_ENTRY_BYTES);
                if (content == null) {
                    throw new SaveException("压缩包里的文件超过 64 MB");
                }
                try {
                    parseInto(bundle, entryName, content, depth + 1);
                    any = true;
                } catch (SaveException e) {
                    lastError = e.getMessage();
                }
            }
        } catch (IOException e) {
            throw new SaveException("读取压缩包失败：" + e.getMessage());
        }
        if (!any) {
            throw new SaveException(lastError == null
                    ? "压缩包里没有可识别的存档文件" : lastError);
        }
    }

    private static void addRpgSave(SaveBundle bundle, String name, byte[] data)
            throws SaveException {
        String base = name;
        int slash = base.lastIndexOf('/');
        if (slash >= 0) base = base.substring(slash + 1);
        String lower = base.toLowerCase(Locale.ROOT);
        // global 由页面脚本根据各存档槽重新生成
        if (lower.contains("global")) return;

        String text = decodeText(data).trim();
        if (text.isEmpty()) {
            throw new SaveException("rpgsave 文件是空的");
        }
        int slot = slotFromName(base);
        if (text.startsWith("{")) {
            bundle.addRpgSlot(slot, null, text);
            return;
        }
        String compact = text.replaceAll("\\s+", "");
        if (!compact.matches("[A-Za-z0-9+/=]+")) {
            throw new SaveException("不是有效的 rpgsave 文件");
        }
        bundle.addRpgSlot(slot, compact, null);
    }

    private static void addMzSave(SaveBundle bundle, String name, byte[] data)
            throws SaveException {
        String base = name;
        int slash = base.lastIndexOf('/');
        if (slash >= 0) base = base.substring(slash + 1);
        String lower = base.toLowerCase(Locale.ROOT);

        String text = decodeText(data).trim();
        if (text.isEmpty()) {
            throw new SaveException("rmmzsave 文件是空的");
        }
        if (text.startsWith("{")) {
            if (lower.contains("global")) {
                bundle.addMzGlobal(null, text);
            } else {
                bundle.addMzSlot(slotFromName(base), null, text);
            }
            return;
        }
        String compact = text.replaceAll("\\s+", "");
        if (!compact.matches("[A-Za-z0-9+/=]+")) {
            throw new SaveException("不是有效的 rmmzsave 文件");
        }
        if (lower.contains("global")) {
            bundle.addMzGlobal(compact, null);
        } else {
            bundle.addMzSlot(slotFromName(base), compact, null);
        }
    }

    private static int slotFromName(String name) {        String base = name.toLowerCase(Locale.ROOT);
        int dot = base.indexOf('.');
        if (dot > 0) base = base.substring(0, dot);
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
            } else if (digits.length() > 0) {
                break;
            }
        }
        if (digits.length() == 0) return 1;
        try {
            int n = Integer.parseInt(digits.toString());
            if (n < 1 || n > 99) return 1;
            return n;
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    private static boolean isZip(byte[] data) {
        return data.length >= 4 && data[0] == 'P' && data[1] == 'K'
                && (data[2] == 3 || data[2] == 5 || data[2] == 7);
    }

    private static String decodeText(byte[] data) {
        int offset = 0;
        if (data.length >= 3 && (data[0] & 0xFF) == 0xEF
                && (data[1] & 0xFF) == 0xBB && (data[2] & 0xFF) == 0xBF) {
            offset = 3;
        }
        return new String(data, offset, data.length - offset, StandardCharsets.UTF_8);
    }

    /** 读取到 EOF，超过上限返回 null（不关闭输入流） */
    private static byte[] readLimited(java.io.InputStream in, int limit) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(4096);
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (bos.size() + n > limit) return null;
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }
}
