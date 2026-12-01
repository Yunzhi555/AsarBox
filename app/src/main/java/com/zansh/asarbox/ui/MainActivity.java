package com.zansh.asarbox.ui;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.zansh.asarbox.R;
import com.zansh.asarbox.asar.AsarArchive;
import com.zansh.asarbox.asar.AsarException;
import com.zansh.asarbox.asar.EntryFinder;
import com.zansh.asarbox.data.GameStore;
import com.zansh.asarbox.model.Game;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 游戏库首页：选择手机里的 app.asar，添加后进入游戏画面。
 */
public class MainActivity extends AppCompatActivity {

    private GameStore store;
    private ListView listView;
    private TextView emptyView;
    private EditText searchView;
    private final List<Game> allGames = new ArrayList<>();
    private final List<Game> items = new ArrayList<>();
    private GameAdapter adapter;
    private ActivityResultLauncher<Intent> pickerLauncher;
    private boolean pendingAdd;
    private String query = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        store = GameStore.get(this);
        listView = findViewById(R.id.list);
        emptyView = findViewById(R.id.empty);
        searchView = findViewById(R.id.search);
        adapter = new GameAdapter();
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((parent, view, position, id) -> openGame(items.get(position)));
        listView.setOnItemLongClickListener((parent, view, position, id) -> {
            showGameMenu(items.get(position));
            return true;
        });
        searchView.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                query = s == null ? "" : s.toString().trim();
                applyFilter();
            }
        });

        pickerLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                        String path = result.getData().getStringExtra(AsarPickerActivity.EXTRA_PATH);
                        if (path != null) addAsar(path);
                    }
                });

        findViewById(R.id.btnAdd).setOnClickListener(v -> {
            if (hasStorageAccess()) {
                launchPicker();
            } else {
                pendingAdd = true;
                requestStorageAccess();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        reload();
        if (pendingAdd && hasStorageAccess()) {
            pendingAdd = false;
            launchPicker();
        }
    }

    private void reload() {
        allGames.clear();
        allGames.addAll(store.list());
        applyFilter();
    }

    /** 按游戏名 / 路径 / 引擎即时过滤，只在已添加的游戏里搜索。 */
    private void applyFilter() {
        items.clear();
        String q = query.toLowerCase(Locale.ROOT);
        for (Game g : allGames) {
            if (!q.isEmpty() && !matches(g, q)) continue;
            items.add(g);
        }
        if (adapter != null) adapter.notifyDataSetChanged();
        if (emptyView == null) return;
        if (!items.isEmpty()) {
            emptyView.setVisibility(View.GONE);
            return;
        }
        emptyView.setText(allGames.isEmpty()
                ? "游戏库为空\n点下方按钮选择一个 app.asar"
                : "没有匹配的游戏\n试试游戏名、路径或引擎关键词");
        emptyView.setVisibility(View.VISIBLE);
    }

    private static boolean matches(Game g, String q) {
        return contains(g.name, q) || contains(g.asarPath, q)
                || contains(g.engine, q) || contains(g.entryPath, q);
    }

    private static boolean contains(String value, String lowerQuery) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(lowerQuery);
    }

    private void launchPicker() {
        pickerLauncher.launch(new Intent(this, AsarPickerActivity.class));
    }

    private boolean hasStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            try {
                startActivity(intent);
            } catch (Exception e) {
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                } catch (Exception ignored) {
                    toast("请在系统设置里授予「所有文件访问」权限");
                }
            }
            toast("请授予「所有文件访问」权限，返回后自动继续");
        } else {
            requestPermissions(new String[]{
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1001);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 1001 && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            if (pendingAdd) {
                pendingAdd = false;
                launchPicker();
            }
        }
    }

    private void addAsar(String path) {
        AlertDialog dialog = new AlertDialog.Builder(this, R.style.DialogDark)
                .setMessage("正在读取 asar…")
                .setCancelable(false)
                .create();
        dialog.show();

        new Thread(() -> {
            String error = null;
            boolean duplicated = false;
            try {
                File file = new File(path);
                for (Game existing : store.list()) {
                    if (path.equals(existing.asarPath)) {
                        duplicated = true;
                        break;
                    }
                }
                if (!duplicated) {
                    AsarArchive archive = AsarArchive.open(file);
                    try {
                        String entry = EntryFinder.find(archive);
                        if (entry == null) {
                            throw new AsarException("没有找到可显示的网页入口（index.html）。\n"
                                    + "这个包可能不是网页游戏，或入口命名比较特殊。");
                        }
                        Game game = new Game(nameOf(path), path, entry);
                        game.engine = detectEngine(archive);
                        game.sizeBytes = archive.archiveSize();
                        store.add(game);
                    } finally {
                        archive.close();
                    }
                }
            } catch (AsarException e) {
                error = e.getMessage();
            } catch (Exception e) {
                error = "无法读取 asar：" + (e.getMessage() == null ? e.getClass().getSimpleName()
                        : e.getMessage());
            }

            final String err = error;
            final boolean dup = duplicated;
            runOnUiThread(() -> {
                dialog.dismiss();
                if (err != null) {
                    showError("无法添加这个游戏", err);
                } else if (dup) {
                    toast("这个 asar 已经在游戏库里了");
                } else {
                    toast("已添加");
                    reload();
                }
            });
        }, "add-asar").start();
    }

    private static String nameOf(String path) {
        String name = new File(path).getName();
        if (name.toLowerCase(Locale.ROOT).endsWith(".asar")) {
            name = name.substring(0, name.length() - 5);
        }
        return name.isEmpty() ? "未命名游戏" : name;
    }

    /** 通过 asar 内的标志性文件识别引擎，只用于展示和搜索。 */
    private static String detectEngine(AsarArchive archive) {
        if (archive.resolve("js/rmmz_core.js") != null
                || archive.resolve("www/js/rmmz_core.js") != null) {
            return "RPG Maker MZ";
        }
        if (archive.resolve("js/rpg_core.js") != null
                || archive.resolve("www/js/rpg_core.js") != null) {
            return "RPG Maker MV";
        }
        if (archive.resolve("tyrano/tyrano.js") != null
                || archive.resolve("data/system/Config.tjs") != null
                || archive.resolve("tyrano.js") != null) {
            return "TyranoScript";
        }
        if (archive.resolve("game.json") != null) {
            return "WebGAL";
        }
        return "Web";
    }

    private void openGame(Game game) {
        startActivity(new Intent(this, GameActivity.class)
                .putExtra(GameActivity.EXTRA_GAME_ID, game.id));
    }

    private void showGameMenu(Game game) {
        new AlertDialog.Builder(this, R.style.DialogDark)
                .setTitle(game.name)
                .setItems(new String[]{"删除游戏（不删除 asar 文件）"}, (d, which) ->
                        new AlertDialog.Builder(this, R.style.DialogDark)
                                .setMessage("从游戏库移除「" + game.name + "」？\nasar 文件不会被删除。")
                                .setNegativeButton("取消", null)
                                .setPositiveButton("删除", (d2, w) -> {
                                    store.remove(game.id);
                                    reload();
                                })
                                .show())
                .show();
    }

    private void showError(String title, String message) {
        new AlertDialog.Builder(this, R.style.DialogDark)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("知道了", null)
                .show();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private class GameAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Object getItem(int position) {
            return items.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View view = convertView;
            if (view == null) {
                view = getLayoutInflater().inflate(R.layout.item_game, parent, false);
            }
            Game g = items.get(position);
            ((TextView) view.findViewById(R.id.name)).setText(g.name);
            ((TextView) view.findViewById(R.id.path)).setText(g.asarPath);
            String entry = g.entryPath == null ? "" : g.entryPath;
            String engine = g.engine == null || g.engine.isEmpty() ? "" : g.engine + "  ·  ";
            ((TextView) view.findViewById(R.id.meta)).setText(
                    engine + formatSize(g.sizeBytes) + "  ·  入口 " + entry);
            return view;
        }
    }

    private static String formatSize(long bytes) {
        if (bytes <= 0) return "未知大小";
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format(Locale.ROOT, "%.0f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format(Locale.ROOT, "%.1f MB", mb);
        return String.format(Locale.ROOT, "%.2f GB", mb / 1024.0);
    }
}
