package com.zansh.asarbox.http;

import android.content.Context;
import android.util.Log;

import com.zansh.asarbox.asar.AsarArchive;
import com.zansh.asarbox.asar.AsarEntry;
import com.zansh.asarbox.i18n.TranslationStore;
import com.zansh.asarbox.save.SaveStore;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 把 asar 归档当作只读网站根目录，通过 127.0.0.1 提供访问。
 *
 * 只读文件头 + 按偏移随机读取，不做整包解压；支持 Range/206，音视频可拖动。
 * 本地服务只监听回环地址，用一次性 token 换取 HttpOnly Cookie，无 Cookie 请求一律 403。
 *
 * 第二阶段增加 /__asarbox/save/* 端点，并在 HTML 里注入存档引导脚本。
 */
public class AsarServer {

    private static final String TAG = "AsarServer";
    private static final int MAX_HEADER_BYTES = 16 * 1024;
    private static final int MAX_SNAPSHOT_BYTES = 32 * 1024 * 1024;
    private static final int MAX_INJECT_BYTES = 8 * 1024 * 1024;
    private static final int MAX_ASSET_BYTES = 2 * 1024 * 1024;

    private static final byte[] SAVE_SCRIPTS = ("<script src=\"/__asarbox/save/asset/lz-string.min.js\"></script>"
            + "<script src=\"/__asarbox/save/asset/bootstrap.js\"></script>")
            .getBytes(StandardCharsets.UTF_8);

    private final AsarArchive archive;
    private final Context appContext;
    private final SaveStore saveStore;
    private final TranslationStore translationStore;
    private final String sessionToken = randomToken();

    private ServerSocket serverSocket;
    private ExecutorService pool;
    // 活动连接必须显式关闭：仅靠 shutdownNow 打断不了阻塞中的 socket 读，
    // 退出游戏后线程和文件句柄可能残留到 15 秒超时。
    private final Set<Socket> clients = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private volatile boolean running;
    private Thread acceptThread;
    private int port;

    public AsarServer(AsarArchive archive) {
        this(null, archive, null, null);
    }

    public AsarServer(Context context, AsarArchive archive, SaveStore saveStore) {
        this(context, archive, saveStore, null);
    }

    public AsarServer(Context context, AsarArchive archive, SaveStore saveStore,
                      TranslationStore translationStore) {
        this.appContext = context == null ? null : context.getApplicationContext();
        this.archive = archive;
        this.saveStore = saveStore;
        this.translationStore = translationStore;
    }

    public int port() {
        return port;
    }

    public String token() {
        return sessionToken;
    }

    public void start(int desiredPort) throws IOException {
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        try {
            ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), desiredPort), 32);
        } catch (IOException e) {
            try {
                ss.close();
            } catch (IOException ignored) {
            }
            throw e;
        }
        ss.setSoTimeout(0);
        serverSocket = ss;
        port = ss.getLocalPort();
        running = true;
        // WebView 会保持多条 keep-alive 连接，线程太少会把后续请求堵在队列里
        pool = new ThreadPoolExecutor(32, 32, 0L, TimeUnit.SECONDS,
                new SynchronousQueue<Runnable>(),
                new ThreadPoolExecutor.AbortPolicy());
        acceptThread = new Thread(this::acceptLoop, "asar-server-accept");
        acceptThread.start();
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {
        }
        if (pool != null) pool.shutdownNow();
        for (Socket socket : clients) closeQuietly(socket);
    }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket socket = serverSocket.accept();
                if (!running) {
                    closeQuietly(socket);
                    break;
                }
                clients.add(socket);
                try {
                    pool.execute(() -> handleSocket(socket));
                } catch (RejectedExecutionException e) {
                    clients.remove(socket);
                    closeQuietly(socket);
                }
            } catch (IOException e) {
                if (running) Log.w(TAG, "accept failed", e);
                break;
            }
        }
    }

    private void handleSocket(Socket socket) {
        BufferedInputStream in = null;
        BufferedOutputStream out = null;
        try {
            socket.setSoTimeout(15000);
            socket.setTcpNoDelay(true);
            in = new BufferedInputStream(socket.getInputStream(), 32 * 1024);
            out = new BufferedOutputStream(socket.getOutputStream(), 64 * 1024);

            int served = 0;
            while (running && served < 500) {
                String requestLine = readLine(in, MAX_HEADER_BYTES);
                if (requestLine == null || requestLine.isEmpty()) break;
                String[] parts = requestLine.split(" ");
                if (parts.length < 2) {
                    writeSimple(out, 400, "text/plain; charset=utf-8", "Bad Request", false);
                    break;
                }
                String method = parts[0].toUpperCase(Locale.ROOT);
                String target = parts[1];

                Map<String, String> headers = new HashMap<>();
                String line;
                int headerBytes = 0;
                while ((line = readLine(in, MAX_HEADER_BYTES)) != null && !line.isEmpty()) {
                    headerBytes += line.length();
                    if (headerBytes > MAX_HEADER_BYTES) break;
                    int idx = line.indexOf(':');
                    if (idx > 0) {
                        headers.put(line.substring(0, idx).trim().toLowerCase(Locale.ROOT),
                                line.substring(idx + 1).trim());
                    }
                }

                boolean keepAlive = isKeepAlive(headers);
                served++;
                boolean keep = handleRequest(method, target, headers, in, out, keepAlive);
                out.flush();
                if (!keep) break;
            }
        } catch (Exception e) {
            // 连接断开属于正常情况，不输出日志，避免 release 噪声
        } finally {
            if (out != null) {
                try {
                    out.flush();
                } catch (IOException ignored) {
                }
            }
            clients.remove(socket);
            closeQuietly(socket);
        }
    }

    private static boolean isKeepAlive(Map<String, String> headers) {
        String conn = headers.get("connection");
        if (conn != null && conn.toLowerCase(Locale.ROOT).contains("close")) return false;
        return true;
    }

    private boolean handleRequest(String method, String target, Map<String, String> headers,
                                  InputStream in, OutputStream out, boolean keepAlive)
            throws IOException {
        if (!authorized(target, headers)) {
            writeSimple(out, 403, "text/plain; charset=utf-8", "Forbidden", false);
            return false;
        }

        String rawPath = target;
        int q = rawPath.indexOf('?');
        if (q >= 0) rawPath = rawPath.substring(0, q);

        String path;
        try {
            path = percentDecode(rawPath);
        } catch (IllegalArgumentException e) {
            writeSimple(out, 400, "text/plain; charset=utf-8", "Bad Request", keepAlive);
            return keepAlive;
        }

        if (path.startsWith("/__asarbox/")) {
            return handleInternal(method, path, headers, in, out, keepAlive);
        }

        if (!"GET".equals(method) && !"HEAD".equals(method)) {
            writeSimple(out, 405, "text/plain; charset=utf-8", "Method Not Allowed", false);
            return false;
        }

        AsarEntry entry = archive.resolve(path);
        if (entry != null && entry.isDir) {
            AsarEntry index = entry.child("index.html");
            if (index == null || index.isDir) index = entry.child("index.htm");
            if (index == null || index.isDir) {
                writeError(out, 404, "找不到入口页面",
                        "目录 /" + trimSlash(path) + " 下没有 index.html。", keepAlive);
                return keepAlive;
            }
            entry = index;
        }
        if (entry == null || entry.isDir) {
            writeError(out, 404, "文件不存在",
                    "asar 里没有这个文件：/" + trimSlash(path), keepAlive);
            return keepAlive;
        }

        writeEntry(entry, method, headers, out, keepAlive, authExtra(headers));
        return keepAlive;
    }

    // ------------------------------------------------------------------ 存档端点

    private boolean handleInternal(String method, String path, Map<String, String> headers,
                                   InputStream in, OutputStream out, boolean keepAlive)
            throws IOException {
        if ("/__asarbox/save/state.json".equals(path)) {
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                writeSimple(out, 405, "text/plain; charset=utf-8", "Method Not Allowed", false);
                return false;
            }
            // 直接返回 state.json 原始字节，避免每次进入游戏都把整份存档解析成
            // JSONObject 再序列化，减少大存档的瞬时内存和启动卡顿。
            byte[] body = saveStore == null ? null : saveStore.stateBytes();
            if (body == null) body = "null".getBytes(StandardCharsets.UTF_8);
            writeHead(out, 200, "application/json; charset=utf-8", body.length,
                    "no-store", keepAlive, null);
            if ("GET".equals(method)) out.write(body);
            return keepAlive;
        }

        if ("/__asarbox/save/snapshot".equals(path)) {
            if (!"POST".equals(method)) {
                writeSimple(out, 405, "text/plain; charset=utf-8", "Method Not Allowed", false);
                return false;
            }
            long length = parseContentLength(headers.get("content-length"));
            if (length <= 0 || length > MAX_SNAPSHOT_BYTES) {
                writeSimple(out, 413, "text/plain; charset=utf-8", "Payload Too Large", false);
                return false;
            }
            byte[] body = readBody(in, (int) length);
            if (body == null) {
                writeSimple(out, 400, "text/plain; charset=utf-8", "Bad Request", false);
                return false;
            }
            boolean saved = false;
            try {
                JSONObject posted = new JSONObject(new String(body, StandardCharsets.UTF_8));
                saved = saveStore != null && saveStore.saveSnapshot(posted);
            } catch (JSONException e) {
                writeSimple(out, 400, "text/plain; charset=utf-8", "Bad JSON", false);
                return false;
            }
            writeSimple(out, saved ? 204 : 500, "text/plain; charset=utf-8",
                    saved ? "" : "save failed", keepAlive);
            return keepAlive;
        }

        if ("/__asarbox/save/asset/bootstrap.js".equals(path)
                || "/__asarbox/save/asset/lz-string.min.js".equals(path)) {
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                writeSimple(out, 405, "text/plain; charset=utf-8", "Method Not Allowed", false);
                return false;
            }
            String asset = path.endsWith("bootstrap.js")
                    ? "save/bootstrap.js" : "save/lz-string.min.js";
            byte[] data = readAsset(asset);
            if (data == null) {
                writeSimple(out, 404, "text/plain; charset=utf-8", "Not Found", keepAlive);
                return keepAlive;
            }
            writeHead(out, 200, "application/javascript; charset=utf-8", data.length,
                    "no-cache", keepAlive, null);
            if ("GET".equals(method)) out.write(data);
            return keepAlive;
        }

        if ("/__asarbox/i18n/config.js".equals(path)) {
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                writeSimple(out, 405, "text/plain; charset=utf-8", "Method Not Allowed", false);
                return false;
            }
            byte[] data = translationStore == null
                    ? "window.__asarboxI18n={enabled:false,count:0};\n".getBytes(StandardCharsets.UTF_8)
                    : translationStore.scriptBytes();
            writeHead(out, 200, "application/javascript; charset=utf-8", data.length,
                    "no-store", keepAlive, null);
            if ("GET".equals(method)) out.write(data);
            return keepAlive;
        }

        if ("/__asarbox/i18n/translate.js".equals(path)) {
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                writeSimple(out, 405, "text/plain; charset=utf-8", "Method Not Allowed", false);
                return false;
            }
            byte[] data = readAsset("i18n/translate.js");
            if (data == null) {
                writeSimple(out, 404, "text/plain; charset=utf-8", "Not Found", keepAlive);
                return keepAlive;
            }
            writeHead(out, 200, "application/javascript; charset=utf-8", data.length,
                    "no-cache", keepAlive, null);
            if ("GET".equals(method)) out.write(data);
            return keepAlive;
        }

        writeSimple(out, 404, "text/plain; charset=utf-8", "Not Found", keepAlive);
        return keepAlive;
    }

    private byte[] readAsset(String name) {
        if (appContext == null) return null;
        try (InputStream in = appContext.getAssets().open(name)) {
            return readLimited(in, MAX_ASSET_BYTES);
        } catch (IOException e) {
            Log.w(TAG, "读取内置资源失败：" + name, e);
            return null;
        }
    }

    private void writeEntry(AsarEntry entry, String method, Map<String, String> headers,
                            OutputStream out, boolean keepAlive, String authExtra)
            throws IOException {
        String contentType = Mime.of(entry.path);
        long total = entry.size();
        String cacheControl = Mime.isHtml(contentType) ? "no-store" : "no-cache";
        String cookie = Mime.isHtml(contentType) ? authExtra : null;

        if (total <= 0) {
            writeHead(out, 200, contentType, 0, cacheControl, keepAlive, cookie);
            return;
        }

        // 注入存档/汉化脚本：只改内存中的响应字节，不写回 asar；按字节插入避免破坏 Shift_JIS 编码
        if ((saveStore != null || translationStore != null)
                && Mime.isHtml(contentType) && total <= MAX_INJECT_BYTES
                && headers.get("range") == null) {
            byte[] html = readEntryBytes(entry, (int) total);
            if (html != null) {
                byte[] injected = injectScripts(html, injectionScripts());
                writeHead(out, 200, contentType, injected.length, "no-store", keepAlive, cookie);
                if ("GET".equals(method)) out.write(injected);
                return;
            }
        }

        long[] range = parseRange(headers.get("range"), total);
        if (range == RANGE_UNSATISFIABLE) {
            writeHead(out, 416, contentType, 0, cacheControl, keepAlive,
                    "Content-Range: bytes */" + total + "\r\n");
            return;
        }
        boolean partial = range != null;
        long start = partial ? range[0] : 0;
        long end = partial ? range[1] : total - 1;
        long length = end - start + 1;
        String extra = joinExtra(partial
                ? "Content-Range: bytes " + start + "-" + end + "/" + total + "\r\n"
                : null, cookie);

        writeHead(out, partial ? 206 : 200, contentType, length, cacheControl, keepAlive, extra);
        if (!"GET".equals(method)) return;

        byte[] buf = new byte[64 * 1024];
        long pos = start;
        long left = length;
        while (left > 0) {
            int want = (int) Math.min(buf.length, left);
            int n = archive.read(entry, pos, buf, 0, want);
            if (n <= 0) break;
            out.write(buf, 0, n);
            pos += n;
            left -= n;
        }
    }

    // ------------------------------------------------------------------ 鉴权

    private static String randomToken() {
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder(32);
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x));
        return sb.toString();
    }

    private boolean authorized(String target, Map<String, String> headers) {
        String host = headers.get("host");
        if (host == null) return false;
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (!h.equals("127.0.0.1:" + port) && !h.equals("localhost:" + port)) return false;
        if (hasSessionCookie(headers.get("cookie"))) return true;
        String t = queryParam(target, "__wgb");
        return t != null && constantTimeEquals(t, sessionToken);
    }

    private boolean hasSessionCookie(String cookie) {
        if (cookie == null) return false;
        for (String part : cookie.split(";")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            if (!"asarbox_session".equals(part.substring(0, eq).trim())) continue;
            return constantTimeEquals(part.substring(eq + 1).trim(), sessionToken);
        }
        return false;
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }

    private static String queryParam(String target, String name) {
        int q = target.indexOf('?');
        if (q < 0) return null;
        for (String part : target.substring(q + 1).split("&")) {
            int eq = part.indexOf('=');
            String key = eq < 0 ? part : part.substring(0, eq);
            if (!name.equals(key)) continue;
            try {
                return eq < 0 ? "" : percentDecode(part.substring(eq + 1));
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        return null;
    }

    /** 首次带 token 访问 HTML 时下发会话 Cookie，之后子资源靠 Cookie 通过鉴权 */
    private String authExtra(Map<String, String> headers) {
        if (hasSessionCookie(headers.get("cookie"))) return null;
        return "Set-Cookie: asarbox_session=" + sessionToken
                + "; Path=/; HttpOnly; SameSite=Strict\r\n";
    }

    private static String joinExtra(String a, String b) {
        if (a == null) return b;
        if (b == null) return a;
        return a + b;
    }

    // ------------------------------------------------------------------ 响应

    private void writeError(OutputStream out, int code, String title, String detail,
                            boolean keepAlive) throws IOException {
        String html = "<!doctype html><meta charset=\"utf-8\">"
                + "<style>body{background:#0f1014;color:#f2f3f7;font-family:sans-serif;"
                + "padding:48px 32px;line-height:1.7}h2{color:#ff5c6c;font-size:18px}"
                + "p{color:#9aa0b0;font-size:14px}</style>"
                + "<h2>" + escapeHtml(title) + "</h2><p>" + escapeHtml(detail) + "</p>";
        byte[] body = html.getBytes(StandardCharsets.UTF_8);
        writeHead(out, code, "text/html; charset=utf-8", body.length, "no-store", keepAlive, null);
        out.write(body);
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static void writeSimple(OutputStream out, int code, String contentType, String body,
                                    boolean keepAlive) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        writeHead(out, code, contentType, b.length, "no-store", keepAlive, null);
        if (b.length > 0) out.write(b);
    }

    private static void writeHead(OutputStream out, int code, String contentType, long length,
                                  String cacheControl, boolean keepAlive, String extra)
            throws IOException {
        StringBuilder sb = new StringBuilder(320);
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n");
        sb.append("Content-Type: ").append(contentType).append("\r\n");
        sb.append("Content-Length: ").append(length).append("\r\n");
        sb.append("Accept-Ranges: bytes\r\n");
        sb.append("Cache-Control: ").append(cacheControl).append("\r\n");
        if (extra != null) sb.append(extra);
        sb.append("Connection: ").append(keepAlive ? "keep-alive" : "close").append("\r\n");
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
    }

    private static String reason(int code) {
        switch (code) {
            case 200:
                return "OK";
            case 204:
                return "No Content";
            case 206:
                return "Partial Content";
            case 400:
                return "Bad Request";
            case 403:
                return "Forbidden";
            case 404:
                return "Not Found";
            case 405:
                return "Method Not Allowed";
            case 413:
                return "Payload Too Large";
            case 416:
                return "Range Not Satisfiable";
            case 500:
                return "Internal Server Error";
            default:
                return "OK";
        }
    }

    // ------------------------------------------------------------------ 工具

    private static final long[] RANGE_UNSATISFIABLE = new long[0];

    private static long parseContentLength(String value) {
        if (value == null) return -1;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static byte[] readBody(InputStream in, int length) throws IOException {
        byte[] data = new byte[length];
        int off = 0;
        while (off < length) {
            int n = in.read(data, off, length - off);
            if (n <= 0) return null;
            off += n;
        }
        return data;
    }

    private static byte[] readLimited(InputStream in, int max) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (bos.size() + n > max) return null;
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private byte[] readEntryBytes(AsarEntry entry, int size) {
        byte[] data = new byte[size];
        int off = 0;
        try {
            while (off < size) {
                int n = archive.read(entry, off, data, off, size - off);
                if (n <= 0) return null;
                off += n;
            }
        } catch (IOException e) {
            return null;
        }
        return data;
    }

    private byte[] injectionScripts() {
        StringBuilder sb = new StringBuilder(512);
        if (translationStore != null) {
            sb.append("<script src=\"/__asarbox/i18n/config.js\"></script>");
            sb.append("<script src=\"/__asarbox/i18n/translate.js\"></script>");
        }
        if (saveStore != null) {
            sb.append("<script src=\"/__asarbox/save/asset/lz-string.min.js\"></script>");
            sb.append("<script src=\"/__asarbox/save/asset/bootstrap.js\"></script>");
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** 在 &lt;head&gt; 后插入引导脚本；找不到 head 就放在 &lt;html&gt; 后，再不行放文件开头 */
    static byte[] injectSaveScripts(byte[] html) {
        return injectScripts(html, SAVE_SCRIPTS);
    }

    static byte[] injectScripts(byte[] html, byte[] scripts) {
        int at = -1;
        int head = indexOfIgnoreCase(html, "<head", 0);
        int anchor = head >= 0 ? head : indexOfIgnoreCase(html, "<html", 0);
        if (anchor >= 0) {
            int gt = indexOf(html, '>', anchor);
            if (gt >= 0) at = gt + 1;
        }
        if (at < 0) {
            at = 0;
            if (html.length >= 3 && (html[0] & 0xFF) == 0xEF
                    && (html[1] & 0xFF) == 0xBB && (html[2] & 0xFF) == 0xBF) {
                at = 3;
            }
        }
        byte[] out = new byte[html.length + scripts.length];
        System.arraycopy(html, 0, out, 0, at);
        System.arraycopy(scripts, 0, out, at, scripts.length);
        System.arraycopy(html, at, out, at + scripts.length, html.length - at);
        return out;
    }

    private static int indexOf(byte[] data, char c, int from) {
        for (int i = Math.max(0, from); i < data.length; i++) {
            if ((data[i] & 0xFF) == c) return i;
        }
        return -1;
    }

    private static int indexOfIgnoreCase(byte[] data, String needle, int from) {
        int n = needle.length();
        for (int i = Math.max(0, from); i + n <= data.length; i++) {
            boolean match = true;
            for (int j = 0; j < n; j++) {
                char a = Character.toLowerCase((char) (data[i + j] & 0xFF));
                char b = Character.toLowerCase(needle.charAt(j));
                if (a != b) {
                    match = false;
                    break;
                }
            }
            if (match) return i;
        }
        return -1;
    }

    /** @return null 表示整文件；RANGE_UNSATISFIABLE 表示 416 */
    private static long[] parseRange(String header, long total) {
        if (header == null || total <= 0) return null;
        String h = header.trim();
        if (!h.startsWith("bytes=")) return null;
        h = h.substring(6).trim();
        int comma = h.indexOf(',');
        if (comma >= 0) h = h.substring(0, comma).trim();
        int dash = h.indexOf('-');
        if (dash < 0) return null;
        try {
            String s = h.substring(0, dash).trim();
            String e = h.substring(dash + 1).trim();
            long start;
            long end;
            if (s.isEmpty()) {
                long suffix = Long.parseLong(e);
                if (suffix <= 0) return RANGE_UNSATISFIABLE;
                start = Math.max(0, total - suffix);
                end = total - 1;
            } else {
                start = Long.parseLong(s);
                end = e.isEmpty() ? total - 1 : Long.parseLong(e);
            }
            if (start < 0 || start >= total || end < start) return RANGE_UNSATISFIABLE;
            if (end >= total) end = total - 1;
            return new long[]{start, end};
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String trimSlash(String s) {
        if (s == null) return "";
        while (s.startsWith("/")) s = s.substring(1);
        return s;
    }

    private static String readLine(InputStream in, int max) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(128);
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') bos.write(c);
            if (bos.size() > max) break;
        }
        if (c < 0 && bos.size() == 0) return null;
        return bos.toString("ISO-8859-1");
    }

    private static String percentDecode(String s) {
        if (s.indexOf('%') < 0) return s;
        ByteArrayOutputStream bos = new ByteArrayOutputStream(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                int hi = Character.digit(s.charAt(i + 1), 16);
                int lo = Character.digit(s.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) throw new IllegalArgumentException("bad escape");
                bos.write((hi << 4) + lo);
                i += 2;
            } else {
                byte[] b = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                bos.write(b, 0, b.length);
            }
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }
}
