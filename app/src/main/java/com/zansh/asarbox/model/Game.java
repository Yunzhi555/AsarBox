package com.zansh.asarbox.model;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.UUID;

/**
 * 一个已添加到游戏库的 asar 游戏。只记录路径，不复制、不修改游戏本体。
 */
public class Game {

    public String id;
    public String name;
    /** asar 文件的绝对路径 */
    public String asarPath;
    /** asar 内的入口 html 相对路径，例如 "index.html" 或 "www/index.html" */
    public String entryPath;
    /** 识别出的引擎类型，例如 "RPG Maker MV"、"TyranoScript" */
    public String engine = "";
    /** 本地服务的固定端口：保证 origin 稳定，localStorage 进度才认得出旧档 */
    public int port;
    public long sizeBytes;
    public long addedAt;
    public long lastPlayed;
    /** 注入式汉化开关：关闭后页面显示原文 */
    public boolean translate = true;

    public Game() {
    }

    public Game(String name, String asarPath, String entryPath) {
        this.id = UUID.randomUUID().toString();
        this.name = name;
        this.asarPath = asarPath;
        this.entryPath = entryPath;
        this.addedAt = System.currentTimeMillis();
        this.lastPlayed = 0L;
    }

    public JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("name", name);
        o.put("asarPath", asarPath);
        o.put("entryPath", entryPath);
        o.put("engine", engine);
        o.put("port", port);
        o.put("sizeBytes", sizeBytes);
        o.put("addedAt", addedAt);
        o.put("lastPlayed", lastPlayed);
        o.put("translate", translate);
        return o;
    }

    public static Game fromJson(JSONObject o) {
        Game g = new Game();
        g.id = o.optString("id", UUID.randomUUID().toString());
        g.name = o.optString("name", "未命名游戏");
        g.asarPath = o.optString("asarPath", "");
        g.entryPath = o.optString("entryPath", "index.html");
        g.engine = o.optString("engine", "");
        g.port = o.optInt("port", 0);
        g.sizeBytes = o.optLong("sizeBytes", 0L);
        g.addedAt = o.optLong("addedAt", 0L);
        g.lastPlayed = o.optLong("lastPlayed", 0L);
        g.translate = o.optBoolean("translate", true);
        return g;
    }
}
