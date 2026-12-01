package com.zansh.asarbox.ui;

import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Environment;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.zansh.asarbox.R;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 轻量 asar 选择页：目录浏览 + 只显示 .asar 文件。
 * 支持按当前目录条目的名称即时搜索，并可切换「全部 / 仅文件夹 / 仅文件」。
 * 需要「所有文件访问」权限，未授权时直接退出。
 */
public class AsarPickerActivity extends AppCompatActivity {

    public static final String EXTRA_PATH = "asar_path";
    private static final String PREFS = "asar_picker";
    private static final String KEY_LAST_DIR = "last_dir";
    private static final int SCOPE_ALL = 0;
    private static final int SCOPE_DIRS = 1;
    private static final int SCOPE_FILES = 2;

    private TextView pathView;
    private EditText searchView;
    private Button scopeAll;
    private Button scopeDirs;
    private Button scopeFiles;
    private TextView emptyView;
    /** 当前目录的全部可显示条目（文件夹 + .asar） */
    private final List<File> allItems = new ArrayList<>();
    /** 经过搜索与范围过滤后的条目 */
    private final List<File> items = new ArrayList<>();
    private PickerAdapter adapter;
    private File current;
    private int scope = SCOPE_ALL;
    private String query = "";
    private boolean unreadable;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_asar_picker);

        pathView = findViewById(R.id.path);
        emptyView = findViewById(R.id.empty);
        searchView = findViewById(R.id.search);
        scopeAll = findViewById(R.id.scopeAll);
        scopeDirs = findViewById(R.id.scopeDirs);
        scopeFiles = findViewById(R.id.scopeFiles);
        ListView list = findViewById(R.id.list);
        adapter = new PickerAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> open(items.get(position)));

        Button btnUp = findViewById(R.id.btnUp);
        btnUp.setOnClickListener(v -> goUp());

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
        scopeAll.setOnClickListener(v -> setScope(SCOPE_ALL));
        scopeDirs.setOnClickListener(v -> setScope(SCOPE_DIRS));
        scopeFiles.setOnClickListener(v -> setScope(SCOPE_FILES));
        updateScopeButtons();

        File start = null;
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String last = prefs.getString(KEY_LAST_DIR, null);
        if (last != null) {
            File f = new File(last);
            if (f.isDirectory() && f.canRead()) start = f;
        }
        if (start == null) start = Environment.getExternalStorageDirectory();
        load(start);
    }

    private void load(File dir) {
        if (dir == null || !dir.isDirectory()) {
            toast("无法访问这个目录");
            current = null;
            unreadable = true;
            allItems.clear();
            applyFilter();
            return;
        }
        boolean changed = current == null || !current.equals(dir);
        current = dir;
        pathView.setText(dir.getAbsolutePath());
        if (changed && searchView != null) {
            // 进入新目录时清空搜索，避免带着上一个目录的关键词看不到内容
            searchView.setText("");
            query = "";
        }

        allItems.clear();
        unreadable = false;
        File[] list = dir.listFiles();
        if (list == null) {
            // Android 11+ 的 Android/data、Android/obb 等目录会读不到
            unreadable = true;
        } else {
            List<File> dirs = new ArrayList<>();
            List<File> files = new ArrayList<>();
            for (File f : list) {
                String name = f.getName();
                if (name.startsWith(".")) continue;
                if (f.isDirectory()) {
                    dirs.add(f);
                } else if (name.toLowerCase(Locale.ROOT).endsWith(".asar")) {
                    files.add(f);
                }
            }
            Comparator<File> byName = (a, b) ->
                    a.getName().compareToIgnoreCase(b.getName());
            dirs.sort(byName);
            files.sort(byName);
            allItems.addAll(dirs);
            allItems.addAll(files);
        }
        applyFilter();

        if (!unreadable) {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putString(KEY_LAST_DIR, dir.getAbsolutePath()).apply();
        }
    }

    /** 只过滤当前目录已经列出的条目，不做递归扫描。 */
    private void applyFilter() {
        items.clear();
        if (!unreadable && current != null) {
            String q = query.toLowerCase(Locale.ROOT);
            for (File f : allItems) {
                boolean isDir = f.isDirectory();
                if (scope == SCOPE_DIRS && !isDir) continue;
                if (scope == SCOPE_FILES && isDir) continue;
                if (!q.isEmpty() && !f.getName().toLowerCase(Locale.ROOT).contains(q)) continue;
                items.add(f);
            }
        }
        if (adapter != null) adapter.notifyDataSetChanged();
        updateEmpty();
    }

    private void setScope(int value) {
        if (scope == value) return;
        scope = value;
        updateScopeButtons();
        applyFilter();
    }

    private void updateScopeButtons() {
        styleScope(scopeAll, scope == SCOPE_ALL);
        styleScope(scopeDirs, scope == SCOPE_DIRS);
        styleScope(scopeFiles, scope == SCOPE_FILES);
    }

    private void styleScope(Button button, boolean active) {
        if (button == null) return;
        button.setBackgroundResource(active ? R.drawable.bg_btn_primary : R.drawable.bg_btn_ghost);
        button.setTextColor(active ? 0xFFFFFFFF : getColor(R.color.text_primary));
    }

    private void updateEmpty() {
        if (emptyView == null) return;
        if (unreadable) {
            emptyView.setText("无法读取这个目录\n请确认已授予「所有文件访问」权限，或返回上一级");
            emptyView.setVisibility(View.VISIBLE);
            return;
        }
        if (!items.isEmpty()) {
            emptyView.setVisibility(View.GONE);
            return;
        }
        if (allItems.isEmpty()) {
            emptyView.setText("这个目录里没有 .asar 文件\n可以进入子目录继续找");
        } else if (!query.isEmpty()) {
            String what = scope == SCOPE_DIRS ? "文件夹"
                    : scope == SCOPE_FILES ? ".asar 文件" : "文件或文件夹";
            emptyView.setText("没有匹配的" + what + "\n只在当前目录内搜索，换个关键词试试");
        } else if (scope == SCOPE_DIRS) {
            emptyView.setText("这个目录里没有文件夹");
        } else if (scope == SCOPE_FILES) {
            emptyView.setText("这个目录里没有 .asar 文件");
        } else {
            emptyView.setText("这个目录里没有可显示的条目");
        }
        emptyView.setVisibility(View.VISIBLE);
    }

    private void open(File f) {
        if (f.isDirectory()) {
            load(f);
            return;
        }
        setResult(RESULT_OK, new Intent().putExtra(EXTRA_PATH, f.getAbsolutePath()));
        finish();
    }

    private void goUp() {
        File parent = current == null ? null : current.getParentFile();
        if (parent != null && parent.canRead()) load(parent);
        else toast("已经是最上层目录");
    }

    @Override
    public void onBackPressed() {
        if (searchView != null && searchView.length() > 0) {
            searchView.setText("");
            return;
        }
        File parent = current == null ? null : current.getParentFile();
        if (parent != null && parent.canRead()) {
            load(parent);
        } else {
            super.onBackPressed();
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private class PickerAdapter extends BaseAdapter {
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
            TextView v;
            if (convertView instanceof TextView) {
                v = (TextView) convertView;
            } else {
                v = (TextView) getLayoutInflater().inflate(R.layout.item_picker, parent, false);
            }
            File f = items.get(position);
            if (f.isDirectory()) {
                v.setText("[目录]  " + f.getName() + "/");
                v.setTextColor(getColor(R.color.text_primary));
            } else {
                v.setText("[asar]  " + f.getName());
                v.setTextColor(getColor(R.color.accent));
            }
            return v;
        }
    }
}
