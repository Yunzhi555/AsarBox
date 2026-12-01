package com.zansh.asarbox.data;

import android.content.Context;
import android.util.Log;

import com.zansh.asarbox.model.Game;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 游戏库。数据存放在 filesDir/games.json，游戏本体不复制、不修改。
 */
public class GameStore {

    private static final String TAG = "GameStore";
    private static GameStore sInstance;

    public static synchronized GameStore get(Context ctx) {
        if (sInstance == null) sInstance = new GameStore(ctx.getApplicationContext());
        return sInstance;
    }

    private final File file;
    private final List<Game> games = new ArrayList<>();

    private GameStore(Context ctx) {
        file = new File(ctx.getFilesDir(), "games.json");
        load();
    }

    private synchronized void load() {
        games.clear();
        if (!file.exists()) return;
        try {
            RandomAccessFile raf = new RandomAccessFile(file, "r");
            byte[] data = new byte[(int) raf.length()];
            raf.readFully(data);
            raf.close();
            JSONArray arr = new JSONArray(new String(data, StandardCharsets.UTF_8));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null) games.add(Game.fromJson(o));
            }
        } catch (Exception e) {
            Log.e(TAG, "load games failed", e);
        }
    }

    private synchronized void save() {
        JSONArray arr = new JSONArray();
        for (Game g : games) {
            try {
                arr.put(g.toJson());
            } catch (Exception ignored) {
            }
        }
        File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(tmp);
            fos.write(arr.toString().getBytes(StandardCharsets.UTF_8));
            fos.flush();
            fos.close();
            fos = null;
            if (!tmp.renameTo(file)) {
                FileOutputStream direct = new FileOutputStream(file);
                direct.write(arr.toString().getBytes(StandardCharsets.UTF_8));
                direct.close();
                tmp.delete();
            }
        } catch (IOException e) {
            Log.e(TAG, "save games failed", e);
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    public synchronized List<Game> list() {
        return new ArrayList<>(games);
    }

    public synchronized Game get(String id) {
        for (Game g : games) if (g.id.equals(id)) return g;
        return null;
    }

    public synchronized void add(Game g) {
        if (g.port == 0) {
            g.port = suggestPort(g);
            // 库内避免端口冲突：同端口会共享 localStorage
            boolean conflict = true;
            while (conflict) {
                conflict = false;
                for (Game o : games) {
                    if (o.port == g.port) {
                        g.port++;
                        conflict = true;
                        break;
                    }
                }
            }
        }
        games.add(0, g);
        save();
    }

    public synchronized void update(Game g) {
        for (int i = 0; i < games.size(); i++) {
            if (games.get(i).id.equals(g.id)) {
                games.set(i, g);
                save();
                return;
            }
        }
    }

    public synchronized void remove(String id) {
        for (int i = 0; i < games.size(); i++) {
            if (games.get(i).id.equals(id)) {
                games.remove(i);
                save();
                return;
            }
        }
    }

    /** 每个游戏固定一个 127.0.0.1 端口，保证 localStorage 存档的 origin 不变 */
    public static int suggestPort(Game g) {
        int h = g.asarPath.hashCode();
        return 8800 + (Math.abs(h) % 180);
    }
}
