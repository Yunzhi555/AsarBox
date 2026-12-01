package com.zansh.asarbox.save;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.util.Log;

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
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * 单机存档仓库。
 *
 * 私有快照：filesDir/saves/&lt;gameId&gt;/state.json（最近一次页面快照或导入结果）。
 * 共享投放目录：Download/AsarBox/Saves/&lt;游戏名&gt;/，每次打开游戏扫描一次；
 * 文件指纹（文件名 + 大小 + 修改时间）变化才重新导入，所以「替换同名文件」即可换档。
 *
 * 游戏本体和 asar 不会被修改，存档全部落在应用私有目录。
 */
public class SaveStore {

    private static final String TAG = "SaveStore";
    private static final String SHARED_ROOT = "AsarBox";
    private static final String SHARED_SAVES = "Saves";
    private static final int MAX_IMPORT_BYTES = 64 * 1024 * 1024;
    private static final int MAX_STATE_BYTES = 64 * 1024 * 1024;

    private final Context context;
    private final String gameName;
    private final File dir;
    private final File stateFile;
    private final File fingerprintFile;
    private final File seedFile;
    private long lastWriteAt;

    public SaveStore(Context context, String gameId, String gameName) {
        this.context = context.getApplicationContext();
        this.gameName = gameName == null ? "" : gameName;
        this.dir = new File(new File(this.context.getFilesDir(), "saves"), sanitizeId(gameId));
        this.stateFile = new File(dir, "state.json");
        this.fingerprintFile = new File(dir, "imported.txt");
        this.seedFile = new File(dir, "seed.txt");
    }

    public File stateFile() {
        return stateFile;
    }

    public File privateDir() {
        return dir;
    }

    /** Download/AsarBox/Saves/&lt;游戏名&gt;/ */
    public File sharedDir() {
        File downloads = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS);
        return new File(new File(new File(downloads, SHARED_ROOT), SHARED_SAVES),
                safeName(gameName));
    }

    // ------------------------------------------------------------------ 快照

    public synchronized JSONObject loadState() {
        if (!stateFile.isFile()) return null;
        byte[] data = readFile(stateFile, MAX_STATE_BYTES);
        if (data == null) return null;
        try {
            return new JSONObject(new String(data, StandardCharsets.UTF_8));
        } catch (JSONException e) {
            Log.w(TAG, "state.json 解析失败", e);
            return null;
        }
    }

    /** 原始快照字节，供页面灌档；避免解析整份 JSON 后再序列化。 */
    public synchronized byte[] stateBytes() {
        if (!stateFile.isFile()) return null;
        return readFile(stateFile, MAX_STATE_BYTES);
    }

    /** 页面定时上报的快照。保留已有的 seedId，避免下次打开重复灌档。 */
    public synchronized boolean saveSnapshot(JSONObject posted) throws JSONException {
        // 刚导入/清空后，旧页面可能还会发一次快照，丢掉它避免覆盖新存档
        if (System.currentTimeMillis() - lastWriteAt < 3000L) return true;
        posted.put("format", SaveBundle.FORMAT);
        posted.put("version", SaveBundle.VERSION);
        posted.put("seedId", readSeed());
        posted.put("updatedAt", System.currentTimeMillis());
        posted.remove("rpgSlots");
        return writeState(posted);
    }

    private boolean writeState(JSONObject state) {
        if (!dir.exists() && !dir.mkdirs()) {
            Log.w(TAG, "无法创建存档目录 " + dir);
            return false;
        }
        byte[] data = state.toString().getBytes(StandardCharsets.UTF_8);
        File tmp = new File(dir, "state.json.tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(data);
            fos.flush();
        } catch (IOException e) {
            Log.e(TAG, "写入存档失败", e);
            tmp.delete();
            return false;
        }
        if (!tmp.renameTo(stateFile)) {
            try (FileOutputStream fos = new FileOutputStream(stateFile)) {
                fos.write(data);
            } catch (IOException e) {
                Log.e(TAG, "替换存档失败", e);
                tmp.delete();
                return false;
            }
            tmp.delete();
        }
        writeSeed(state.optString("seedId", ""));
        return true;
    }

    /** seedId 单独存一个小文件，快照时不必为了读它而解析几十 MB 的 state.json。 */
    private void writeSeed(String seed) {
        if (seed == null) seed = "";
        try {
            writeBytes(seedFile, seed.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "写入 seed 失败", e);
        }
    }

    private String readSeed() {
        String seed = readTextQuiet(seedFile);
        if (!seed.isEmpty()) return seed;
        // 兼容旧版本只有 state.json 的情况；下次写入后就会生成 seed.txt
        JSONObject existing = loadState();
        return existing == null ? "" : existing.optString("seedId", "");
    }

    // ------------------------------------------------------------------ 导入

    /** 扫描共享目录；内容有变化才导入。 */
    public synchronized Result importSharedIfChanged() {
        File shared = sharedDir();
        if (!shared.isDirectory()) {
            shared.mkdirs();
        }
        List<File> files = listFiles(shared);
        String fingerprint = fingerprint(files);
        String old = readTextQuiet(fingerprintFile);
        if (fingerprint.equals(old)) return Result.skipped();

        if (files.isEmpty()) {
            writeFingerprint(fingerprint);
            return Result.skipped();
        }

        SaveBundle bundle = new SaveBundle();
        List<String> errors = new ArrayList<>();
        for (File file : files) {
            parseFile(file, bundle, errors);
        }
        if (bundle.isEmpty()) {
            writeFingerprint(fingerprint);
            String message = errors.isEmpty()
                    ? "共享存档目录里没有可识别的存档文件" : errors.get(0);
            return Result.failed(message);
        }
        if (!writeState(bundle.toState(newSeedId()))) {
            return Result.failed("写入私有存档目录失败");
        }
        lastWriteAt = System.currentTimeMillis();
        writeFingerprint(fingerprint);
        return Result.ok("已导入共享存档：" + describe(bundle));
    }

    /** 用户通过系统文件选择器手动导入（可多选）。 */
    public synchronized Result importUris(List<Uri> uris) {
        SaveBundle bundle = new SaveBundle();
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
                        data = readLimited(in, MAX_IMPORT_BYTES);
                    } finally {
                        try {
                            in.close();
                        } catch (IOException ignored) {
                        }
                    }
                    if (data == null) throw new SaveException("文件超过 64 MB");
                    bundle.merge(SaveParser.parse(name, data));
                } catch (SaveException e) {
                    errors.add(name + "：" + e.getMessage());
                } catch (Exception e) {
                    errors.add(name + "：读取失败");
                }
            }
        }
        if (bundle.isEmpty()) {
            if (picked == 0) return Result.failed("没有选择文件");
            return Result.failed(errors.isEmpty() ? "没有可导入的存档" : join(errors));
        }
        if (!writeState(bundle.toState(newSeedId()))) {
            return Result.failed("写入私有存档目录失败");
        }
        lastWriteAt = System.currentTimeMillis();
        // 手动导入优先于共享目录里的旧文件，避免下次开游戏被它覆盖
        writeFingerprint(fingerprint(listFiles(sharedDir())));
        String message = "已导入存档：" + describe(bundle);
        if (!errors.isEmpty()) message += "\n跳过：" + join(errors);
        return Result.ok(message);
    }

    /** 用户通过系统目录选择器导入一整个 PC 存档目录（递归）。 */
    public synchronized Result importTree(Uri treeUri) {
        if (treeUri == null) return Result.failed("没有选择目录");
        SaveBundle bundle = new SaveBundle();
        List<String> errors = new ArrayList<>();
        int[] counts = new int[1];
        boolean walked;
        try {
            String rootId = DocumentsContract.getTreeDocumentId(treeUri);
            walkTree(treeUri, rootId, "", bundle, errors, counts, 0);
            walked = true;
        } catch (Exception e) {
            walked = false;
        }
        if (!walked) {
            return Result.failed("无法读取这个目录，请换一个目录再试");
        }
        if (bundle.isEmpty()) {
            if (counts[0] == 0) {
                return Result.failed("目录里没有找到存档文件\n"
                        + "支持 .rpgsave、.rmmzsave、state.json / localstorage.json 和 .zip");
            }
            return Result.failed(errors.isEmpty() ? "没有可导入的存档" : join(errors));
        }
        if (!writeState(bundle.toState(newSeedId()))) {
            return Result.failed("写入私有存档目录失败");
        }
        lastWriteAt = System.currentTimeMillis();
        writeFingerprint(fingerprint(listFiles(sharedDir())));
        String message = "已导入 PC 存档：" + describe(bundle);
        if (!errors.isEmpty()) message += "\n跳过：" + join(errors);
        return Result.ok(message);
    }

    /** 递归遍历 SAF 目录；counts[0] 记录识别到的候选存档文件数。 */
    private void walkTree(Uri treeUri, String documentId, String prefix, SaveBundle bundle,
                          List<String> errors, int[] counts, int depth) {
        if (depth > 8 || counts[0] > 2000) return;
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId);
        Cursor cursor = null;
        try {
            cursor = context.getContentResolver().query(children,
                    new String[]{
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            DocumentsContract.Document.COLUMN_MIME_TYPE,
                            DocumentsContract.Document.COLUMN_SIZE
                    }, null, null, null);
            if (cursor == null) return;
            while (cursor.moveToNext()) {
                String childId = cursor.getString(0);
                String name = cursor.getString(1);
                String mime = cursor.getString(2);
                long size = cursor.isNull(3) ? -1 : cursor.getLong(3);
                if (childId == null || name == null || name.startsWith(".")) continue;
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    walkTree(treeUri, childId, prefix + name + "/", bundle, errors, counts,
                            depth + 1);
                    continue;
                }
                String lower = name.toLowerCase(Locale.ROOT);
                if (!lower.endsWith(".json") && !lower.endsWith(".zip")
                        && !lower.endsWith(".rpgsave") && !lower.endsWith(".rmmzsave")) {
                    continue;
                }
                counts[0]++;
                if (size > MAX_IMPORT_BYTES) {
                    errors.add(name + "：文件超过 64 MB");
                    continue;
                }
                Uri childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId);
                try {
                    InputStream in = context.getContentResolver().openInputStream(childUri);
                    if (in == null) throw new IOException("无法打开文件");
                    byte[] data;
                    try {
                        data = readLimited(in, MAX_IMPORT_BYTES);
                    } finally {
                        try {
                            in.close();
                        } catch (IOException ignored) {
                        }
                    }
                    if (data == null) throw new SaveException("文件超过 64 MB");
                    bundle.merge(SaveParser.parse(prefix + name, data));
                } catch (SaveException e) {
                    errors.add(name + "：" + e.getMessage());
                } catch (Exception e) {
                    errors.add(name + "：读取失败");
                }
            }
        } catch (Exception e) {
            errors.add("目录读取失败");
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    private void parseFile(File file, SaveBundle bundle, List<String> errors) {
        String name = file.getName();
        String lower = name.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".json") && !lower.endsWith(".zip")
                && !lower.endsWith(".rpgsave") && !lower.endsWith(".rmmzsave")) {
            return;
        }
        byte[] data = readFile(file, MAX_IMPORT_BYTES);
        if (data == null) {
            errors.add(name + "：文件超过 64 MB");
            return;
        }
        try {
            bundle.merge(SaveParser.parse(name, data));
        } catch (SaveException e) {
            errors.add(name + "：" + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 导出 / 清空

    /** 导出到共享目录 state.json，方便备份或分享给别人。 */
    public synchronized Result export() {
        JSONObject state = loadState();
        if (state == null) {
            return Result.failed("这个游戏还没有存档可以导出，先进游戏玩一会儿吧");
        }
        File shared = sharedDir();
        if (!shared.isDirectory() && !shared.mkdirs()) {
            return Result.failed("无法写入共享目录，请先授予「所有文件访问」权限。\n"
                    + "私有存档位置：" + stateFile.getAbsolutePath());
        }
        File out = new File(shared, "state.json");
        String text;
        try {
            text = state.toString(2);
        } catch (JSONException e) {
            text = state.toString();
        }
        try {
            writeBytes(out, text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            return Result.failed("导出失败：" + e.getMessage());
        }
        writeFingerprint(fingerprint(listFiles(shared)));
        return Result.ok("已导出到：" + out.getAbsolutePath());
    }

    /** 删除私有快照，但保留导入指纹，避免下次开游戏又自动灌回同一份存档。 */
    public synchronized void clear() {
        if (stateFile.exists()) stateFile.delete();
        File tmp = new File(dir, "state.json.tmp");
        if (tmp.exists()) tmp.delete();
        if (seedFile.exists()) seedFile.delete();
        lastWriteAt = System.currentTimeMillis();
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

    private static String describe(SaveBundle bundle) {
        List<String> parts = new ArrayList<>();
        if (bundle.localStorage().length() > 0) {
            parts.add("本地存储 " + bundle.localStorage().length() + " 项");
        }
        if (bundle.slotCount() > 0) {
            parts.add("RPG Maker MV 存档槽 " + bundle.slotCount() + " 个");
        }
        if (bundle.mzSlotCount() > 0 || bundle.mzGlobal() != null) {
            String mz = "RPG Maker MZ 存档槽 " + bundle.mzSlotCount() + " 个";
            if (bundle.mzGlobal() != null) mz += "（含全局信息）";
            parts.add(mz);
        }
        if (bundle.indexedDB() != null) {
            parts.add("IndexedDB");
        }
        return parts.isEmpty() ? "空存档" : String.join("、", parts);
    }

    private static List<File> listFiles(File dir) {
        List<File> out = new ArrayList<>();
        if (dir == null || !dir.isDirectory()) return out;
        File[] arr = dir.listFiles();
        if (arr == null) return out;
        for (File f : arr) {
            if (f.isFile() && !f.getName().startsWith(".")) out.add(f);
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

    private static String newSeedId() {
        return UUID.randomUUID().toString();
    }

    private void writeFingerprint(String fingerprint) {
        if (!dir.exists() && !dir.mkdirs()) return;
        try {
            writeBytes(fingerprintFile, fingerprint.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "写入导入指纹失败", e);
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
        if (name == null || name.isEmpty()) {
            name = uri.getLastPathSegment();
        }
        return name == null ? "存档文件" : name;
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

    /** 游戏名 → 合法目录名 */
    public static String safeName(String name) {
        if (name == null) name = "";
        String s = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        while (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        if (s.isEmpty()) s = "game";
        if (s.length() > 60) s = s.substring(0, 60);
        return s;
    }

    private static String sanitizeId(String id) {
        if (id == null || id.isEmpty()) return "unknown";
        return id.replaceAll("[^A-Za-z0-9_-]", "_");
    }
}
