package com.zansh.asarbox.i18n;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.provider.OpenableColumns;
import android.util.Log;

import com.zansh.asarbox.save.SaveStore;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/**
 * 单机汉化词典仓库。
 *
 * 每个游戏一个独立私有词典：filesDir/translations/&lt;gameId&gt;/dict.json，
 * 导入、启用、停用、删除都只作用于当前游戏，切换游戏不会串词。
 *
 * 可选全局词典：filesDir/translations/_global/dict.json，来源为共享目录
 * Download/AsarBox/Translations/_global/。加载时先放全局，再用游戏私有覆盖，
 * 所以优先级是「游戏私有 &gt; 全局」。
 *
 * 共享投放目录：Download/AsarBox/Translations/&lt;游戏名&gt;/，每次打开游戏扫描；
 * 文件指纹变化时重新合并导入，支持 MTool 的扁平 JSON 词典和 txt。
 *
 * 词典只用于页面注入翻译，不修改游戏本体，关闭开关即可还原原文。
 */
public class TranslationStore {

    private static final String TAG = "TranslationStore";
    private static final String SHARED_ROOT = "AsarBox";
    private static final String SHARED_DIR = "Translations";
    private static final String GLOBAL_ID = "_global";
    private static final int MAX_FILE_BYTES = 64 * 1024 * 1024;
    private static final int MAX_DICT_BYTES = 64 * 1024 * 1024;

    private final Context context;
    private final String gameName;
    private final File dir;
    private final File dictFile;
    private final File fingerprintFile;

    private boolean enabled;
    private JSONObject entries = new JSONObject();
    private byte[] scriptBytes;

    public TranslationStore(Context context, String gameId, String gameName, boolean enabled) {
        this.context = context.getApplicationContext();
        this.gameName = gameName == null ? "" : gameName;
        this.dir = new File(new File(this.context.getFilesDir(), "translations"),
                sanitizeId(gameId));
        this.dictFile = new File(dir, "dict.json");
        this.fingerprintFile = new File(dir, "imported.txt");
        this.enabled = enabled;
        loadAll();
    }

    public synchronized boolean isEnabled() {
        return enabled;
    }

    public synchronized void setEnabled(boolean enabled) {
        this.enabled = enabled;
        this.scriptBytes = null;
    }

    public synchronized int count() {
        return entries.length();
    }

    public File dictFile() {
        return dictFile;
    }

    /** Download/AsarBox/Translations/&lt;游戏名&gt;/ */
    public File sharedDir() {
        File downloads = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS);
        return new File(new File(new File(downloads, SHARED_ROOT), SHARED_DIR),
                SaveStore.safeName(gameName));
    }

    /** Download/AsarBox/Translations/_global/：所有游戏共享的全局词典来源 */
    public File sharedGlobalDir() {
        File downloads = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS);
        return new File(new File(new File(downloads, SHARED_ROOT), SHARED_DIR), GLOBAL_ID);
    }

    /** filesDir/translations/_global/dict.json */
    public File globalDictFile() {
        return new File(globalDir(), "dict.json");
    }

    private File globalDir() {
        return new File(new File(context.getFilesDir(), "translations"), GLOBAL_ID);
    }

    /** 注入用脚本：开关状态 + 词典内容；按字节缓存，避免每次加载页面都重新拼一份大字符串 */
    public synchronized byte[] scriptBytes() {
        if (scriptBytes == null) {
            // JSON.parse 接受，但直接当 JS 表达式时 U+2028/2029 需要转义
            String json = entries.toString()
                    .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
            String js = "window.__asarboxI18n={enabled:" + enabled + ",count:" + entries.length() + "};\n"
                    + "window.__asarboxDict=" + json + ";\n";
            scriptBytes = js.getBytes(StandardCharsets.UTF_8);
        }
        return scriptBytes;
    }

    public synchronized Result scanSharedIfChanged() {
        File shared = sharedDir();
        if (!shared.isDirectory()) {
            shared.mkdirs();
        }
        List<File> files = listDictFiles(shared);
        String fingerprint = fingerprint(files);
        String old = readTextQuiet(fingerprintFile);
        if (fingerprint.equals(old)) return Result.skipped();
        if (files.isEmpty()) {
            writeFingerprint(fingerprint);
            return Result.skipped();
        }

        JSONObject merged = new JSONObject();
        List<String> errors = new ArrayList<>();
        for (File file : files) {
            byte[] data = readFile(file, MAX_FILE_BYTES);
            if (data == null) {
                errors.add(file.getName() + "：文件超过 64 MB");
                continue;
            }
            try {
                mergeInto(merged, DictParser.parse(file.getName(), data));
            } catch (DictException e) {
                errors.add(file.getName() + "：" + e.getMessage());
            }
        }
        if (merged.length() == 0) {
            writeFingerprint(fingerprint);
            return Result.failed(errors.isEmpty()
                    ? "词典目录里没有可用的词典文件" : errors.get(0));
        }
        if (!writeDict(merged)) {
            return Result.failed("写入汉化词典失败");
        }
        writeFingerprint(fingerprint);
        return Result.ok("已加载汉化词典：" + merged.length() + " 条");
    }

    /**
     * 扫描共享全局词典目录；内容变化时才重建 filesDir/translations/_global/dict.json。
     * 全局词典对所有游戏生效，但会被各游戏自己的私有词典覆盖。
     */
    public synchronized Result scanSharedGlobalIfChanged() {
        File shared = sharedGlobalDir();
        if (!shared.isDirectory()) {
            shared.mkdirs();
        }
        List<File> files = listDictFiles(shared);
        String fingerprint = fingerprint(files);
        File mark = new File(globalDir(), "imported.txt");
        if (fingerprint.equals(readTextQuiet(mark))) return Result.skipped();
        if (files.isEmpty()) {
            writeFingerprintFile(mark, fingerprint);
            return Result.skipped();
        }

        JSONObject merged = new JSONObject();
        List<String> errors = new ArrayList<>();
        for (File file : files) {
            byte[] data = readFile(file, MAX_FILE_BYTES);
            if (data == null) {
                errors.add(file.getName() + "：文件超过 64 MB");
                continue;
            }
            try {
                mergeInto(merged, DictParser.parse(file.getName(), data));
            } catch (DictException e) {
                errors.add(file.getName() + "：" + e.getMessage());
            }
        }
        if (merged.length() == 0) {
            writeFingerprintFile(mark, fingerprint);
            return Result.failed(errors.isEmpty()
                    ? "全局词典目录里没有可用的词典文件" : errors.get(0));
        }
        if (!writeGlobalDict(merged)) {
            return Result.failed("写入全局汉化词典失败");
        }
        loadAll();
        writeFingerprintFile(mark, fingerprint);
        return Result.ok("已加载全局汉化词典：" + merged.length() + " 条");
    }

    public synchronized Result importUris(List<Uri> uris) {
        JSONObject merged = new JSONObject();
        List<String> errors = new ArrayList<>();
        int picked = 0;
        if (uris != null) {
            for (Uri uri : uris) {
                if (uri == null) continue;
                picked++;
                String name = displayName(uri);
                try {
                    InputStream in = context.getContentResolver().openInputStream(uri);
                    if (in == null) throw new IOException("无法打开文件");
                    byte[] data;
                    try {
                        data = readLimited(in, MAX_FILE_BYTES);
                    } finally {
                        try {
                            in.close();
                        } catch (IOException ignored) {
                        }
                    }
                    if (data == null) throw new DictException("文件超过 64 MB");
                    mergeInto(merged, DictParser.parse(name, data));
                } catch (DictException e) {
                    errors.add(name + "：" + e.getMessage());
                } catch (Exception e) {
                    errors.add(name + "：读取失败");
                }
            }
        }
        if (merged.length() == 0) {
            if (picked == 0) return Result.failed("没有选择文件");
            return Result.failed(errors.isEmpty() ? "没有可用的词典条目" : join(errors));
        }
        if (!writeDict(merged)) {
            return Result.failed("写入汉化词典失败");
        }
        writeFingerprint(fingerprint(listDictFiles(sharedDir())));
        String message = "已导入汉化词典：" + merged.length() + " 条";
        if (!errors.isEmpty()) message += "\n跳过：" + join(errors);
        return Result.ok(message);
    }

    // ------------------------------------------------------------------ 存储

    /** 先加载全局词典，再叠加当前游戏私有词典：私有覆盖全局。 */
    private void loadAll() {
        JSONObject merged = new JSONObject();
        JSONObject global = readDict(globalDictFile());
        if (global != null) mergeInto(merged, global);
        JSONObject own = readDict(dictFile);
        if (own != null) mergeInto(merged, own);
        entries = merged;
        scriptBytes = null;
    }

    private JSONObject readDict(File file) {
        if (file == null || !file.isFile()) return null;
        byte[] data = readFile(file, MAX_DICT_BYTES);
        if (data == null) return null;
        try {
            JSONObject root = new JSONObject(new String(data, StandardCharsets.UTF_8));
            JSONObject wrapped = root.optJSONObject("entries");
            return wrapped != null ? wrapped : root;
        } catch (JSONException e) {
            Log.w(TAG, "读取词典失败", e);
            return null;
        }
    }

    /** 删除当前游戏的私有词典；全局词典和其他游戏不受影响。 */
    public synchronized boolean deletePrivateDict() {
        boolean had = dictFile.isFile();
        if (had) dictFile.delete();
        File tmp = new File(dir, "dict.json.tmp");
        if (tmp.exists()) tmp.delete();
        loadAll();
        return had;
    }

    private boolean writeDict(JSONObject dict) {
        if (!dir.exists() && !dir.mkdirs()) {
            Log.w(TAG, "无法创建词典目录 " + dir);
            return false;
        }
        if (!writeJson(dictFile, dir, dict)) return false;
        loadAll();
        return true;
    }

    private boolean writeGlobalDict(JSONObject dict) {
        File gdir = globalDir();
        if (!gdir.exists() && !gdir.mkdirs()) {
            Log.w(TAG, "无法创建全局词典目录 " + gdir);
            return false;
        }
        return writeJson(globalDictFile(), gdir, dict);
    }

    private boolean writeJson(File target, File parentDir, JSONObject dict) {
        JSONObject root = new JSONObject();
        try {
            root.put("format", "asarbox-dict");
            root.put("version", 1);
            root.put("updatedAt", System.currentTimeMillis());
            root.put("entries", dict);
        } catch (JSONException e) {
            return false;
        }
        byte[] data = root.toString().getBytes(StandardCharsets.UTF_8);
        File tmp = new File(parentDir, target.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(data);
            fos.flush();
        } catch (IOException e) {
            Log.e(TAG, "写入词典失败", e);
            tmp.delete();
            return false;
        }
        if (!tmp.renameTo(target)) {
            try (FileOutputStream fos = new FileOutputStream(target)) {
                fos.write(data);
            } catch (IOException e) {
                Log.e(TAG, "替换词典失败", e);
                tmp.delete();
                return false;
            }
            tmp.delete();
        }
        return true;
    }

    // ------------------------------------------------------------------ 工具

    public static final class Result {
        public final boolean imported;
        public final String message;

        private Result(boolean imported, String message) {
            this.imported = imported;
            this.message = message;
        }

        static Result ok(String message) {
            return new Result(true, message);
        }

        static Result failed(String message) {
            return new Result(false, message);
        }

        static Result skipped() {
            return new Result(false, null);
        }

        public boolean hasMessage() {
            return message != null && !message.isEmpty();
        }
    }

    private static void mergeInto(JSONObject target, JSONObject source) {
        Iterator<String> it = source.keys();
        while (it.hasNext()) {
            String key = it.next();
            try {
                target.put(key, source.optString(key, ""));
            } catch (JSONException ignored) {
            }
        }
    }

    private static List<File> listDictFiles(File dir) {
        List<File> out = new ArrayList<>();
        if (dir == null || !dir.isDirectory()) return out;
        File[] arr = dir.listFiles();
        if (arr == null) return out;
        for (File f : arr) {
            if (!f.isFile() || f.getName().startsWith(".")) continue;
            String name = f.getName().toLowerCase(Locale.ROOT);
            if (name.endsWith(".json") || name.endsWith(".txt")) out.add(f);
        }
        Collections.sort(out, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        return out;
    }

    private static String fingerprint(List<File> files) {
        StringBuilder sb = new StringBuilder();
        for (File f : files) {
            sb.append(f.getName()).append(':').append(f.length()).append(':')
                    .append(f.lastModified()).append('\n');
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] hash = md.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) hex.append(String.format(Locale.ROOT, "%02x", b));
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(sb.toString().hashCode());
        }
    }

    private void writeFingerprint(String fingerprint) {
        writeFingerprintFile(fingerprintFile, fingerprint);
    }

    private static void writeFingerprintFile(File file, String fingerprint) {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) return;
        try {
            writeBytes(file, fingerprint.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "写入词典指纹失败", e);
        }
    }

    private static String readTextQuiet(File file) {
        byte[] data = readFile(file, 4096);
        return data == null ? "" : new String(data, StandardCharsets.UTF_8).trim();
    }

    private String displayName(Uri uri) {
        String name = null;
        Cursor cursor = null;
        try {
            cursor = context.getContentResolver().query(uri,
                    new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) name = cursor.getString(idx);
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }
        if (name == null || name.isEmpty()) name = uri.getLastPathSegment();
        return name == null ? "词典文件" : name;
    }

    private static byte[] readFile(File file, int max) {
        if (file == null || !file.isFile()) return null;
        if (file.length() > max) return null;
        try (FileInputStream in = new FileInputStream(file)) {
            return readLimited(in, max);
        } catch (IOException e) {
            return null;
        }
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

    private static void writeBytes(File file, byte[] data) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("无法创建目录");
        }
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(data);
        }
    }

    private static String join(List<String> parts) {
        if (parts.isEmpty()) return "";
        if (parts.size() == 1) return parts.get(0);
        StringBuilder sb = new StringBuilder(parts.get(0));
        for (int i = 1; i < parts.size(); i++) sb.append('\n').append(parts.get(i));
        return sb.toString();
    }

    private static String sanitizeId(String id) {
        if (id == null || id.isEmpty()) return "unknown";
        return id.replaceAll("[^A-Za-z0-9_-]", "_");
    }
}
