package com.zansh.asarbox.http;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 按扩展名推断 MIME。网页游戏对 MIME 很敏感（尤其是 js / mjs / wasm）。
 */
public final class Mime {

    private static final Map<String, String> MAP = new HashMap<>();

    static {
        MAP.put("html", "text/html");
        MAP.put("htm", "text/html");
        MAP.put("xhtml", "application/xhtml+xml");
        MAP.put("css", "text/css");
        MAP.put("js", "text/javascript");
        MAP.put("mjs", "text/javascript");
        MAP.put("json", "application/json");
        MAP.put("map", "application/json");
        MAP.put("xml", "application/xml");
        MAP.put("txt", "text/plain");
        MAP.put("csv", "text/csv");
        MAP.put("wasm", "application/wasm");

        MAP.put("png", "image/png");
        MAP.put("jpg", "image/jpeg");
        MAP.put("jpeg", "image/jpeg");
        MAP.put("jfif", "image/jpeg");
        MAP.put("gif", "image/gif");
        MAP.put("webp", "image/webp");
        MAP.put("bmp", "image/bmp");
        MAP.put("svg", "image/svg+xml");
        MAP.put("ico", "image/x-icon");
        MAP.put("avif", "image/avif");

        MAP.put("mp3", "audio/mpeg");
        MAP.put("ogg", "audio/ogg");
        MAP.put("oga", "audio/ogg");
        MAP.put("opus", "audio/ogg");
        MAP.put("wav", "audio/wav");
        MAP.put("m4a", "audio/mp4");
        MAP.put("aac", "audio/aac");
        MAP.put("flac", "audio/flac");
        MAP.put("mp4", "video/mp4");
        MAP.put("m4v", "video/mp4");
        MAP.put("webm", "video/webm");
        MAP.put("ogv", "video/ogg");
        MAP.put("mkv", "video/x-matroska");
        MAP.put("mov", "video/quicktime");

        MAP.put("woff", "font/woff");
        MAP.put("woff2", "font/woff2");
        MAP.put("ttf", "font/ttf");
        MAP.put("otf", "font/otf");
        MAP.put("eot", "application/vnd.ms-fontobject");
        MAP.put("cur", "image/x-icon");
        MAP.put("swf", "application/x-shockwave-flash");
        MAP.put("zip", "application/zip");
        MAP.put("pdf", "application/pdf");
    }

    private Mime() {
    }

    public static String of(String fileName) {
        if (fileName == null) return "application/octet-stream";
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) return "application/octet-stream";
        String ext = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
        String type = MAP.get(ext);
        return type == null ? "application/octet-stream" : type;
    }

    public static boolean isHtml(String mime) {
        return "text/html".equals(mime) || "application/xhtml+xml".equals(mime);
    }
}
