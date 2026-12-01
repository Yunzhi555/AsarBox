package com.zansh.asarbox.asar;

import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从 asar 里推断「真正要显示的网页入口」。
 *
 * Electron 主进程入口（package.json 的 main）通常不是画面，
 * 所以优先从 main 文件里找 loadFile / loadURL 的目标；
 * 找不到再按常见路径探测，最后兜底广度优先找 index.html。
 */
public final class EntryFinder {

    private static final String[] COMMON = {
            "index.html",
            "www/index.html",
            "dist/index.html",
            "build/index.html",
            "public/index.html",
            "app/index.html",
            "game/index.html",
            "html/index.html",
            "resources/app/index.html",
    };

    private static final Pattern LOAD_FILE =
            Pattern.compile("loadFile\\s*\\(\\s*['\"]([^'\"]+)['\"]");
    private static final Pattern LOAD_URL =
            Pattern.compile("loadURL\\s*\\(\\s*['\"]([^'\"]+)['\"]");
    private static final int TEXT_LIMIT = 512 * 1024;

    private EntryFinder() {
    }

    /** @return 相对 asar 根的入口 html 路径；找不到返回 null */
    public static String find(AsarArchive archive) {
        String fromMain = fromPackageMain(archive);
        if (fromMain != null) return fromMain;

        for (String candidate : COMMON) {
            AsarEntry e = archive.resolve(candidate);
            if (e != null && !e.isDir) return candidate;
        }

        String found = findShortestIndex(archive);
        if (found != null) return found;

        // 极少数包把入口命名成 main.htm 之类
        return findShortestBySuffix(archive, ".htm");
    }

    private static String fromPackageMain(AsarArchive archive) {
        AsarEntry pkg = archive.resolve("package.json");
        if (pkg == null || pkg.isDir) return null;

        String main;
        try {
            JSONObject o = new JSONObject(archive.readText(pkg, 64 * 1024));
            main = o.optString("main", "");
        } catch (Exception e) {
            return null;
        }
        if (main.isEmpty()) return null;

        String mainNorm;
        try {
            mainNorm = AsarArchive.normalize(main);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (mainNorm.isEmpty()) return null;

        String lower = mainNorm.toLowerCase();
        if (lower.endsWith(".html") || lower.endsWith(".htm")) {
            AsarEntry e = archive.resolve(mainNorm);
            return e != null && !e.isDir ? mainNorm : null;
        }

        AsarEntry mainEntry = archive.resolve(mainNorm);
        if (mainEntry == null || mainEntry.isDir) return null;

        try {
            String text = archive.readText(mainEntry, TEXT_LIMIT);
            String baseDir = "";
            int slash = mainNorm.lastIndexOf('/');
            if (slash > 0) baseDir = mainNorm.substring(0, slash);

            String hit = firstExisting(archive, text, LOAD_FILE, baseDir);
            if (hit != null) return hit;
            hit = firstExisting(archive, text, LOAD_URL, baseDir);
            if (hit != null) return hit;
        } catch (IOException ignored) {
        }
        return null;
    }

    private static String firstExisting(AsarArchive archive, String text, Pattern pattern,
                                        String baseDir) {
        Matcher m = pattern.matcher(text);
        while (m.find()) {
            String raw = m.group(1);
            if (raw.contains("__dirname") || raw.contains("${")) continue;
            String candidate = toAsarPath(raw);
            if (candidate == null) continue;

            for (String path : candidates(candidate, baseDir)) {
                AsarEntry e = archive.resolve(path);
                if (e != null && !e.isDir) return path;
            }
        }
        return null;
    }

    private static List<String> candidates(String path, String baseDir) {
        List<String> list = new ArrayList<>(2);
        try {
            list.add(AsarArchive.normalize(path));
            if (!baseDir.isEmpty()) {
                list.add(AsarArchive.normalize(baseDir + "/" + path));
            }
        } catch (IllegalArgumentException ignored) {
        }
        return list;
    }

    /** file:///C:/x/dist/index.html -> dist/index.html；同时去掉查询串 */
    private static String toAsarPath(String raw) {
        String p = raw.trim();
        if (p.startsWith("file://")) {
            p = p.substring(7);
            int q = p.indexOf('?');
            if (q >= 0) p = p.substring(0, q);
            int hash = p.indexOf('#');
            if (hash >= 0) p = p.substring(0, hash);
            // 取路径中第一个 html 结尾的部分，兼容 file:///C:/game/dist/index.html
            int idx = p.toLowerCase().indexOf("/index.html");
            if (idx >= 0) return p.substring(idx + 1);
            return null;
        }
        int q = p.indexOf('?');
        if (q >= 0) p = p.substring(0, q);
        return p;
    }

    private static String findShortestIndex(AsarArchive archive) {
        return findShortestBySuffix(archive, "index.html");
    }

    private static String findShortestBySuffix(AsarArchive archive, String suffix) {
        List<String> found = new ArrayList<>();
        ArrayDeque<AsarEntry> queue = new ArrayDeque<>();
        queue.add(archive.root());

        int scanned = 0;
        while (!queue.isEmpty() && scanned < 50000) {
            AsarEntry e = queue.poll();
            scanned++;
            if (e.isDir) {
                for (AsarEntry child : e.children().values()) {
                    if (child.isDir && isSkippedDir(child.name())) continue;
                    queue.add(child);
                }
            } else if (e.path.toLowerCase().endsWith(suffix)) {
                found.add(e.path);
            }
        }

        if (found.isEmpty()) return null;
        found.sort(Comparator.comparingInt((String p) -> depth(p)).thenComparingInt(String::length));
        return found.get(0);
    }

    private static boolean isSkippedDir(String name) {
        return "node_modules".equals(name) || ".git".equals(name) || ".cache".equals(name);
    }

    private static int depth(String path) {
        int n = 0;
        for (int i = 0; i < path.length(); i++) {
            if (path.charAt(i) == '/') n++;
        }
        return n;
    }
}
