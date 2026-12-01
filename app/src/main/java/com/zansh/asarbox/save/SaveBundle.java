package com.zansh.asarbox.save;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * 一次导入解析出的存档内容，最终序列化成 asarbox-state。
 *
 * localStorage 是扁平 key→value；indexedDB 是浏览器侧导出的结构；
 * rpgSlots 保存 RPG Maker MV 的 .rpgsave 原始内容，由页面脚本合成 RPG Global；
 * mzSlots / mzGlobal 保存 RPG Maker MZ 的 .rmmzsave，由页面脚本写入 localforage。
 */
public final class SaveBundle {

    public static final String FORMAT = "asarbox-state";
    public static final int VERSION = 1;

    private final JSONObject localStorage = new JSONObject();
    private final JSONArray rpgSlots = new JSONArray();
    private final JSONArray mzSlots = new JSONArray();
    private JSONObject indexedDB;
    private JSONObject mzGlobal;
    private final List<String> notes = new ArrayList<>();

    public JSONObject localStorage() {
        return localStorage;
    }

    public JSONArray rpgSlots() {
        return rpgSlots;
    }

    public JSONArray mzSlots() {
        return mzSlots;
    }

    public JSONObject mzGlobal() {
        return mzGlobal;
    }

    public JSONObject indexedDB() {
        return indexedDB;
    }

    public List<String> notes() {
        return notes;
    }

    public boolean isEmpty() {
        return localStorage.length() == 0 && rpgSlots.length() == 0
                && mzSlots.length() == 0 && mzGlobal == null && indexedDB == null;
    }

    public int slotCount() {
        return rpgSlots.length();
    }

    public int mzSlotCount() {
        return mzSlots.length();
    }

    /** 合并 asarbox-state（localStorage / indexedDB / rpgSlots） */
    public void mergeState(JSONObject o) {
        JSONObject ls = o.optJSONObject("localStorage");
        if (ls != null) {
            Iterator<String> it = ls.keys();
            while (it.hasNext()) {
                String k = it.next();
                putQuietly(localStorage, k, ls.optString(k, ""));
            }
        }
        JSONObject idb = o.optJSONObject("indexedDB");
        if (idb != null) indexedDB = idb;
        JSONArray slots = o.optJSONArray("rpgSlots");
        if (slots != null) {
            for (int i = 0; i < slots.length(); i++) {
                JSONObject s = slots.optJSONObject(i);
                if (s == null) continue;
                int slot = s.optInt("slot", 1);
                String data = s.has("data") ? s.optString("data", null) : null;
                String json = s.has("json") ? s.optString("json", null) : null;
                if (data != null || json != null) addRpgSlot(slot, data, json);
            }
        }
        JSONArray mz = o.optJSONArray("mzSlots");
        if (mz != null) {
            for (int i = 0; i < mz.length(); i++) {
                JSONObject s = mz.optJSONObject(i);
                if (s == null) continue;
                int slot = s.optInt("slot", 1);
                String data = s.has("data") ? s.optString("data", null) : null;
                String json = s.has("json") ? s.optString("json", null) : null;
                if (data != null || json != null) addMzSlot(slot, data, json);
            }
        }
        JSONObject mzGlobal = o.optJSONObject("mzGlobal");
        if (mzGlobal != null) {
            String data = mzGlobal.has("data") ? mzGlobal.optString("data", null) : null;
            String json = mzGlobal.has("json") ? mzGlobal.optString("json", null) : null;
            if (data != null || json != null) addMzGlobal(data, json);
        }
    }

    /** 合并扁平 key→value 的 localstorage.json */
    public void mergeFlat(JSONObject o) {
        Iterator<String> it = o.keys();
        while (it.hasNext()) {
            String k = it.next();
            Object v = o.opt(k);
            putQuietly(localStorage, k, v instanceof String ? (String) v : String.valueOf(v));
        }
    }

    public void merge(SaveBundle other) {
        if (other == null) return;
        Iterator<String> it = other.localStorage.keys();
        while (it.hasNext()) {
            String k = it.next();
            putQuietly(localStorage, k, other.localStorage.optString(k, ""));
        }
        if (other.indexedDB != null) indexedDB = other.indexedDB;
        for (int i = 0; i < other.rpgSlots.length(); i++) {
            JSONObject s = other.rpgSlots.optJSONObject(i);
            if (s == null) continue;
            addRpgSlot(s.optInt("slot", 1),
                    s.has("data") ? s.optString("data", null) : null,
                    s.has("json") ? s.optString("json", null) : null);
        }
        for (int i = 0; i < other.mzSlots.length(); i++) {
            JSONObject s = other.mzSlots.optJSONObject(i);
            if (s == null) continue;
            addMzSlot(s.optInt("slot", 1),
                    s.has("data") ? s.optString("data", null) : null,
                    s.has("json") ? s.optString("json", null) : null);
        }
        if (other.mzGlobal != null) {
            String data = other.mzGlobal.has("data")
                    ? other.mzGlobal.optString("data", null) : null;
            String json = other.mzGlobal.has("json")
                    ? other.mzGlobal.optString("json", null) : null;
            addMzGlobal(data, json);
        }
        notes.addAll(other.notes);
    }

    /** RPG Maker MV 存档槽。data 为原始 base64，json 为未压缩的 JSON 文本。 */
    public void addRpgSlot(int slot, String data, String json) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("slot", slot);
            if (data != null) obj.put("data", data);
            if (json != null) obj.put("json", json);
        } catch (JSONException e) {
            return;
        }
        for (int i = 0; i < rpgSlots.length(); i++) {
            JSONObject existing = rpgSlots.optJSONObject(i);
            if (existing != null && existing.optInt("slot", 1) == slot) {
                try {
                    rpgSlots.put(i, obj);
                } catch (JSONException ignored) {
                }
                return;
            }
        }
        rpgSlots.put(obj);
    }

    /** RPG Maker MZ 存档槽。data 为 .rmmzsave 原始 base64，json 为未压缩的 JSON 文本。 */
    public void addMzSlot(int slot, String data, String json) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("slot", slot);
            if (data != null) obj.put("data", data);
            if (json != null) obj.put("json", json);
        } catch (JSONException e) {
            return;
        }
        for (int i = 0; i < mzSlots.length(); i++) {
            JSONObject existing = mzSlots.optJSONObject(i);
            if (existing != null && existing.optInt("slot", 1) == slot) {
                try {
                    mzSlots.put(i, obj);
                } catch (JSONException ignored) {
                }
                return;
            }
        }
        mzSlots.put(obj);
    }

    /** RPG Maker MZ 的 global.rmmzsave。 */
    public void addMzGlobal(String data, String json) {
        JSONObject obj = new JSONObject();
        try {
            if (data != null) obj.put("data", data);
            if (json != null) obj.put("json", json);
        } catch (JSONException e) {
            return;
        }
        mzGlobal = obj;
    }

    public JSONObject toState(String seedId) {
        JSONObject state = new JSONObject();
        try {
            state.put("format", FORMAT);
            state.put("version", VERSION);
            state.put("updatedAt", System.currentTimeMillis());
            state.put("seedId", seedId == null ? "" : seedId);
            state.put("localStorage", localStorage);
            if (indexedDB != null) state.put("indexedDB", indexedDB);
            if (rpgSlots.length() > 0) state.put("rpgSlots", rpgSlots);
            if (mzSlots.length() > 0) state.put("mzSlots", mzSlots);
            if (mzGlobal != null) state.put("mzGlobal", mzGlobal);
        } catch (JSONException ignored) {
        }
        return state;
    }

    private static void putQuietly(JSONObject obj, String key, String value) {
        try {
            obj.put(key, value);
        } catch (JSONException ignored) {
        }
    }
}
