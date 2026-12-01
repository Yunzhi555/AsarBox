package com.zansh.asarbox.i18n;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Locale;

/**
 * 汉化词典解析。兼容：
 *  - MTool 词典：扁平 JSON 对象（"原文": "译文"），允许 // 与 块注释、尾逗号
 *  - 带包装的 JSON：{"entries": {...}}、{"format": "...", "entries": {...}}
 *  - 数组形式：[{"original": "...", "translation": "..."}]（兼容 key/value、jp/cn 等字段）
 *  - 文本形式：每行「原文\t译文」或「原文=>译文」
 *
 * 解析结果统一为 JSONObject：原文 → 译文。
 */
public final class DictParser {

    private static final int MAX_ENTRIES = 500000;

    private DictParser() {
    }

    public static JSONObject parse(String name, byte[] data) throws DictException {
        if (data == null || data.length == 0) {
            throw new DictException("词典文件是空的");
        }
        String text = decode(data);
        if (text == null) throw new DictException("词典编码无法识别");

        String trimmed = text.trim();
        if (trimmed.isEmpty()) throw new DictException("词典文件是空的");

        JSONObject entries;
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            String cleaned = stripTrailingCommas(stripComments(text));
            try {
                if (cleaned.trim().startsWith("[")) {
                    entries = fromArray(new JSONArray(cleaned));
                } else {
                    entries = fromObject(new JSONObject(cleaned));
                }
            } catch (JSONException e) {
                throw new DictException("词典 JSON 解析失败：" + e.getMessage());
            }
        } else {
            entries = fromText(text);
        }
        if (entries.length() == 0) {
            throw new DictException("词典里没有可用的条目");
        }
        return entries;
    }

    private static JSONObject fromObject(JSONObject obj) {
        JSONObject entries = new JSONObject();
        JSONObject wrapped = obj.optJSONObject("entries");
        if (wrapped == null) wrapped = obj.optJSONObject("dict");
        if (wrapped == null) wrapped = obj.optJSONObject("translation");
        if (wrapped != null) return putAll(entries, wrapped);

        JSONArray array = obj.optJSONArray("data");
        if (array == null) array = obj.optJSONArray("list");
        if (array == null) array = obj.optJSONArray("items");
        if (array == null) array = obj.optJSONArray("translations");
        if (array != null) return fromArray(array);

        return putAll(entries, obj);
    }

    private static JSONObject putAll(JSONObject target, JSONObject source) {
        Iterator<String> it = source.keys();
        while (it.hasNext()) {
            String key = it.next();
            if (key == null) continue;
            Object value = source.opt(key);
            if (!(value instanceof String)) continue;
            String text = (String) value;
            if (key.isEmpty() || text.isEmpty()) continue;
            if (key.equals("format") || key.equals("version") || key.equals("updatedAt")) continue;
            if (target.length() >= MAX_ENTRIES) break;
            try {
                target.put(key, text);
            } catch (JSONException ignored) {
            }
        }
        return target;
    }

    private static JSONObject fromArray(JSONArray array) {
        JSONObject entries = new JSONObject();
        for (int i = 0; i < array.length() && entries.length() < MAX_ENTRIES; i++) {
            Object item = array.opt(i);
            if (item instanceof JSONArray) {
                JSONArray pair = (JSONArray) item;
                if (pair.length() < 2) continue;
                putEntry(entries, pair.optString(0, null), pair.optString(1, null));
            } else if (item instanceof JSONObject) {
                JSONObject obj = (JSONObject) item;
                String key = firstString(obj, "original", "source", "src", "jp", "key", "text");
                String value = firstString(obj, "translation", "target", "dst", "cn", "value", "trans");
                putEntry(entries, key, value);
            }
        }
        return entries;
    }

    private static String firstString(JSONObject obj, String... keys) {
        for (String key : keys) {
            Object value = obj.opt(key);
            if (value instanceof String && !((String) value).isEmpty()) {
                return (String) value;
            }
        }
        return null;
    }

    private static JSONObject fromText(String text) {
        JSONObject entries = new JSONObject();
        for (String line : text.split("\\r?\\n")) {
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) continue;
            String key = null;
            String value = null;
            int tab = line.indexOf('\t');
            if (tab > 0) {
                key = line.substring(0, tab);
                value = line.substring(tab + 1);
            } else {
                int arrow = line.indexOf("=>");
                if (arrow > 0) {
                    key = line.substring(0, arrow);
                    value = line.substring(arrow + 2);
                }
            }
            putEntry(entries, key, value);
            if (entries.length() >= MAX_ENTRIES) break;
        }
        return entries;
    }

    private static void putEntry(JSONObject entries, String key, String value) {
        if (key == null || value == null) return;
        key = key.trim();
        value = value.trim();
        if (key.isEmpty() || value.isEmpty()) return;
        try {
            entries.put(key, value);
        } catch (JSONException ignored) {
        }
    }

    /** 去掉 // 与块注释，字符串内部不受影响 */
    static String stripComments(String text) {
        StringBuilder out = new StringBuilder(text.length());
        boolean inString = false;
        boolean escape = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                out.append(c);
                if (escape) {
                    escape = false;
                } else if (c == '\\') {
                    escape = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
                out.append(c);
                continue;
            }
            if (c == '/' && i + 1 < text.length()) {
                char next = text.charAt(i + 1);
                if (next == '/') {
                    i += 2;
                    while (i < text.length() && text.charAt(i) != '\n') i++;
                    if (i < text.length()) out.append('\n');
                    continue;
                }
                if (next == '*') {
                    i += 2;
                    while (i + 1 < text.length()
                            && !(text.charAt(i) == '*' && text.charAt(i + 1) == '/')) {
                        i++;
                    }
                    i++;
                    continue;
                }
            }
            out.append(c);
        }
        return out.toString();
    }

    /** 去掉对象/数组末尾多余逗号，例如 MTool 词典里常见的 "key": "value", } */
    static String stripTrailingCommas(String text) {
        StringBuilder out = new StringBuilder(text.length());
        boolean inString = false;
        boolean escape = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                out.append(c);
                if (escape) {
                    escape = false;
                } else if (c == '\\') {
                    escape = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
                out.append(c);
                continue;
            }
            if (c == ',') {
                int j = i + 1;
                while (j < text.length() && Character.isWhitespace(text.charAt(j))) j++;
                if (j < text.length() && (text.charAt(j) == '}' || text.charAt(j) == ']')) {
                    continue;
                }
            }
            out.append(c);
        }
        return out.toString();
    }

    /** UTF-8 优先；出现替换字符时尝试 GBK，取损坏更少的那个 */
    static String decode(byte[] data) {
        int offset = 0;
        if (data.length >= 3 && (data[0] & 0xFF) == 0xEF
                && (data[1] & 0xFF) == 0xBB && (data[2] & 0xFF) == 0xBF) {
            offset = 3;
        }
        String utf8 = new String(data, offset, data.length - offset, StandardCharsets.UTF_8);
        int bad = countReplacement(utf8);
        if (bad == 0) return utf8;
        try {
            String gbk = new String(data, offset, data.length - offset,
                    Charset.forName("GBK"));
            if (countReplacement(gbk) < bad) return gbk;
        } catch (Exception ignored) {
        }
        return utf8;
    }

    private static int countReplacement(String s) {
        int count = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '\uFFFD') count++;
        }
        return count;
    }

    static String extension(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
