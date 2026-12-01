package com.zansh.asarbox.ui;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Debug;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.zansh.asarbox.BuildConfig;
import com.zansh.asarbox.R;
import com.zansh.asarbox.asar.AsarArchive;
import com.zansh.asarbox.asar.AsarEntry;
import com.zansh.asarbox.asar.EntryFinder;
import com.zansh.asarbox.data.GameStore;
import com.zansh.asarbox.http.AsarServer;
import com.zansh.asarbox.i18n.TranslationStore;
import com.zansh.asarbox.model.Game;
import com.zansh.asarbox.save.SaveStore;

import java.io.File;
import java.io.IOException;
import java.net.URLEncoder;
import java.util.List;
import java.util.Locale;

/**
 * 游戏画面：挂载 asar + 本地 HTTP 服务 + 系统 WebView。
 *
 * 第一阶段只负责「打开 asar 并显示画面」。
 */
public class GameActivity extends AppCompatActivity {

    public static final String EXTRA_GAME_ID = "game_id";
    private static final String TAG = "GameActivity";

    private Game game;
    private AsarArchive archive;
    private AsarServer server;
    private WebView webView;
    private String entryPath;

    private FrameLayout engineHost;
    private FrameLayout fullscreenHost;
    private View loading;
    private TextView loadingText;
    private View errorBox;
    private TextView errorText;
    private View menuButton;

    private View customView;
    private WebChromeClient.CustomViewCallback customViewCallback;
    private volatile boolean destroyed;

    private volatile SaveStore saveStore;
    private volatile TranslationStore translationStore;
    private ActivityResultLauncher<String[]> importLauncher;
    private ActivityResultLauncher<String[]> dictImportLauncher;
    private ActivityResultLauncher<Uri> dirImportLauncher;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_game);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // 横屏时让画面铺到刘海区域，避免左侧留黑边
            getWindow().getAttributes().layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        hideSystemBars();

        game = GameStore.get(this).get(getIntent().getStringExtra(EXTRA_GAME_ID));
        if (game == null) {
            toast("游戏记录不存在");
            finish();
            return;
        }
        game.lastPlayed = System.currentTimeMillis();
        GameStore.get(this).update(game);

        engineHost = findViewById(R.id.engineHost);
        fullscreenHost = findViewById(R.id.fullscreen);
        loading = findViewById(R.id.loading);
        loadingText = findViewById(R.id.loadingText);
        errorBox = findViewById(R.id.errorBox);
        errorText = findViewById(R.id.errorText);
        menuButton = findViewById(R.id.btnMenu);
        menuButton.setAlpha(0.42f);

        findViewById(R.id.btnRetry).setOnClickListener(v -> recreate());
        menuButton.setOnClickListener(this::showMenu);
        importLauncher = registerForActivityResult(
                new ActivityResultContracts.OpenMultipleDocuments(), uris -> {
                    if (uris == null || uris.isEmpty()) return;
                    importSaves(uris);
                });
        dictImportLauncher = registerForActivityResult(
                new ActivityResultContracts.OpenMultipleDocuments(), uris -> {
                    if (uris == null || uris.isEmpty()) return;
                    importDicts(uris);
                });
        dirImportLauncher = registerForActivityResult(
                new ActivityResultContracts.OpenDocumentTree(), uri -> {
                    if (uri == null) return;
                    importSaveTree(uri);
                });

        setupWebView();
        openAsar();
    }

    private void setupWebView() {
        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true);
        }
        webView = new WebView(this);
        webView.setBackgroundColor(Color.BLACK);
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setLongClickable(false);
        webView.setHapticFeedbackEnabled(false);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setSupportMultipleWindows(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setDefaultTextEncodingName("UTF-8");
        s.setTextZoom(100);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handleUrl(request.getUrl());
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                if (loading != null) loading.setVisibility(View.VISIBLE);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (loading != null) loading.setVisibility(View.GONE);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request,
                                        WebResourceError error) {
                if (request.isForMainFrame()) {
                    String desc = error.getDescription() == null ? "" : error.getDescription().toString();
                    showError("游戏页面加载失败\n" + desc);
                }
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request,
                                            android.webkit.WebResourceResponse errorResponse) {
                if (request.isForMainFrame() && errorResponse.getStatusCode() >= 400) {
                    showError("无法打开入口页面（HTTP " + errorResponse.getStatusCode() + "）\n"
                            + "挂载的入口可能不存在：" + entryPath);
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                if (view != null) {
                    ViewGroup parent = (ViewGroup) view.getParent();
                    if (parent != null) parent.removeView(view);
                    view.destroy();
                }
                webView = null;
                showError("游戏渲染进程异常退出（可能是内存不足）。\n点下面按钮重新进入。");
                return true;
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (customView != null) {
                    callback.onCustomViewHidden();
                    return;
                }
                customView = view;
                customViewCallback = callback;
                fullscreenHost.removeAllViews();
                fullscreenHost.addView(view, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                fullscreenHost.setVisibility(View.VISIBLE);
                if (webView != null) webView.setVisibility(View.INVISIBLE);
                if (menuButton != null) menuButton.setVisibility(View.GONE);
                hideSystemBars();
            }

            @Override
            public void onHideCustomView() {
                if (customView == null) return;
                fullscreenHost.removeAllViews();
                fullscreenHost.setVisibility(View.GONE);
                customView = null;
                if (webView != null) webView.setVisibility(View.VISIBLE);
                if (menuButton != null) menuButton.setVisibility(View.VISIBLE);
                customViewCallback = null;
                hideSystemBars();
            }

            @Override
            public boolean onConsoleMessage(ConsoleMessage consoleMessage) {
                if (BuildConfig.DEBUG && consoleMessage != null) {
                    Log.d(TAG + "/js", consoleMessage.message() + " @" + consoleMessage.lineNumber());
                }
                return true;
            }

            @Override
            public boolean onJsAlert(WebView view, String url, String message,
                                     final android.webkit.JsResult result) {
                new AlertDialog.Builder(GameActivity.this, R.style.DialogDark)
                        .setMessage(message)
                        .setCancelable(false)
                        .setPositiveButton("确定", (d, w) -> result.confirm())
                        .show();
                return true;
            }
        });
    }

    private void openAsar() {
        final File asarFile = new File(game.asarPath);
        loading.setVisibility(View.VISIBLE);
        loadingText.setText("正在挂载 asar…");

        new Thread(() -> {
            AsarArchive opened = null;
            AsarServer started = null;
            final SaveStore store = new SaveStore(getApplicationContext(), game.id, game.name);
            final TranslationStore dictStore = new TranslationStore(
                    getApplicationContext(), game.id, game.name, game.translate);
            String saveMessage = null;
            boolean toastLong = false;
            try {
                SaveStore.Result imported = store.importSharedIfChanged();
                if (imported.hasMessage()) {
                    saveMessage = imported.message;
                    toastLong = !imported.imported;
                }
                TranslationStore.Result global = dictStore.scanSharedGlobalIfChanged();
                if (global.hasMessage()) {
                    saveMessage = global.message;
                    toastLong = !global.imported;
                }
                TranslationStore.Result dict = dictStore.scanSharedIfChanged();
                if (dict.hasMessage()) {
                    saveMessage = saveMessage == null ? dict.message
                            : saveMessage + "\n" + dict.message;
                    toastLong = toastLong || !dict.imported;
                }

                opened = AsarArchive.open(asarFile);

                String entry = game.entryPath;
                AsarEntry entryNode = entry == null ? null : opened.resolve(entry);
                if (entryNode == null || entryNode.isDir) {
                    entry = EntryFinder.find(opened);
                    if (entry == null) {
                        throw new com.zansh.asarbox.asar.AsarException(
                                "asar 里没有找到网页入口（index.html）。\n"
                                        + "这个包可能不是网页游戏，或入口命名比较特殊。");
                    }
                    game.entryPath = entry;
                    GameStore.get(this).update(game);
                }

                int base = game.port > 0 ? game.port : GameStore.suggestPort(game);
                IOException lastError = null;
                for (int i = 0; i < 30; i++) {
                    AsarServer s = new AsarServer(getApplicationContext(), opened, store, dictStore);
                    try {
                        s.start(base + i);
                        started = s;
                        break;
                    } catch (IOException e) {
                        lastError = e;
                        s.stop();
                    }
                }
                if (started == null) {
                    throw new IOException("本地服务启动失败（端口被占用）", lastError);
                }

                final AsarArchive finalArchive = opened;
                final AsarServer finalServer = started;
                final String finalEntry = entry;
                final String finalSaveMessage = saveMessage;
                final boolean finalToastLong = toastLong;
                runOnUiThread(() -> {
                    if (destroyed) {
                        finalServer.stop();
                        closeQuietly(finalArchive);
                        return;
                    }
                    saveStore = store;
                    translationStore = dictStore;
                    archive = finalArchive;
                    server = finalServer;
                    entryPath = finalEntry;
                    if (game.port != finalServer.port()) {
                        game.port = finalServer.port();
                        GameStore.get(this).update(game);
                    }
                    if (engineHost.getChildCount() == 0 && webView != null) {
                        engineHost.addView(webView, new FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT));
                    }
                    loadGame();
                    if (finalSaveMessage != null) {
                        Toast.makeText(this, finalSaveMessage,
                                finalToastLong ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT).show();
                    }
                });
            } catch (Exception e) {
                if (started != null) started.stop();
                closeQuietly(opened);
                final String message = friendlyMessage(e);
                runOnUiThread(() -> {
                    if (destroyed) return;
                    saveStore = store;
                    translationStore = dictStore;
                    showError(message);
                });
            }
        }, "open-asar").start();
    }

    private void loadGame() {
        if (server == null || webView == null) return;
        errorBox.setVisibility(View.GONE);
        loading.setVisibility(View.VISIBLE);
        loadingText.setText("正在进入游戏…");
        String url = "http://127.0.0.1:" + server.port() + "/" + encodePath(entryPath)
                + "?__wgb=" + server.token();
        // 只记录入口路径，不打印带令牌的完整 URL
        if (BuildConfig.DEBUG) Log.d(TAG, "load " + entryPath);
        webView.loadUrl(url);
    }

    private static String friendlyMessage(Exception e) {
        if (e instanceof com.zansh.asarbox.asar.AsarException) {
            String m = e.getMessage();
            return m == null ? "asar 解析失败" : m;
        }
        if (e instanceof java.io.FileNotFoundException) {
            return "找不到 asar 文件，可能已被移动或删除：\n" + e.getMessage();
        }
        String m = e.getMessage();
        return "打开游戏失败：\n" + (m == null ? e.getClass().getSimpleName() : m);
    }

    private void showMenu(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        int idx = 0;
        menu.getMenu().add(0, 1, idx++, "重新载入页面");
        String dictLabel;
        if (translationStore == null) {
            dictLabel = "汉化：…";
        } else {
            dictLabel = "汉化：" + (translationStore.isEnabled() ? "开" : "关")
                    + "（词典 " + translationStore.count() + " 条）";
        }
        menu.getMenu().add(0, 2, idx++, dictLabel);
        menu.getMenu().add(0, 3, idx++, "导入汉化词典…");
        menu.getMenu().add(0, 4, idx++, "删除本游戏汉化词典");
        menu.getMenu().add(0, 5, idx++, "词典目录");
        menu.getMenu().add(0, 6, idx++, "导入存档…");
        menu.getMenu().add(0, 7, idx++, "导入 PC 存档目录…");
        menu.getMenu().add(0, 8, idx++, "导出存档");
        menu.getMenu().add(0, 9, idx++, "清空本游戏存档");
        menu.getMenu().add(0, 10, idx++, "存档目录");
        menu.getMenu().add(0, 11, idx++, "释放内存");
        boolean landscape = getResources().getConfiguration().orientation
                == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
        menu.getMenu().add(0, 12, idx++, landscape ? "切换为竖屏" : "切换为横屏");
        menu.getMenu().add(0, 13, idx++, "退出游戏");
        menu.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1:
                    if (webView != null) {
                        errorBox.setVisibility(View.GONE);
                        loading.setVisibility(View.VISIBLE);
                        loadingText.setText("正在重新载入…");
                        webView.reload();
                    }
                    return true;
                case 2:
                    toggleTranslation();
                    return true;
                case 3:
                    if (dictImportLauncher != null) {
                        dictImportLauncher.launch(new String[]{"*/*"});
                    }
                    return true;
                case 4:
                    confirmDeleteDict();
                    return true;
                case 5:
                    showDictPaths();
                    return true;
                case 6:
                    if (importLauncher != null) importLauncher.launch(new String[]{"*/*"});
                    return true;
                case 7:
                    if (dirImportLauncher != null) dirImportLauncher.launch(downloadDirUri());
                    return true;
                case 8:
                    exportSave();
                    return true;
                case 9:
                    confirmClearSave();
                    return true;
                case 10:
                    showSavePaths();
                    return true;
                case 11:
                    releaseMemory();
                    return true;
                case 12: {
                    boolean land = getResources().getConfiguration().orientation
                            == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
                    setRequestedOrientation(land
                            ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                            : ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
                    return true;
                }
                case 13:
                    confirmExit();
                    return true;
            }
            return false;
        });
        menu.show();
    }

    // ------------------------------------------------------------------ 存档

    private void importSaves(List<Uri> uris) {
        final SaveStore store = saveStore;
        if (store == null) {
            toast("游戏还没准备好，请稍后再试");
            return;
        }
        toast("正在导入存档…");
        new Thread(() -> {
            SaveStore.Result result = store.importUris(uris);
            runOnUiThread(() -> {
                if (destroyed) return;
                if (result.imported) {
                    Toast.makeText(this, result.message, Toast.LENGTH_LONG).show();
                    reloadPage("正在应用存档…");
                } else {
                    showDialog("没有导入存档", result.message);
                }
            });
        }, "import-save").start();
    }

    /**
     * 目录选择器默认打开 Download。
     * 用外部存储提供者的文档 URI，能直接浏览真实目录（Downloads 提供者只列出下载记录）。
     */
    private static Uri downloadDirUri() {
        try {
            File root = Environment.getExternalStorageDirectory();
            File download = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS);
            String path = download.getAbsolutePath();
            String rel = path.startsWith(root.getAbsolutePath())
                    ? path.substring(root.getAbsolutePath().length()) : "/Download";
            rel = rel.replace('\\', '/');
            while (rel.startsWith("/")) rel = rel.substring(1);
            return DocumentsContract.buildDocumentUri(
                    "com.android.externalstorage.documents", "primary:" + rel);
        } catch (Exception e) {
            return null;
        }
    }

    private void importSaveTree(Uri treeUri) {        final SaveStore store = saveStore;
        if (store == null) {
            toast("游戏还没准备好，请稍后再试");
            return;
        }
        toast("正在扫描存档目录…");
        new Thread(() -> {
            SaveStore.Result result = store.importTree(treeUri);
            runOnUiThread(() -> {
                if (destroyed) return;
                if (result.imported) {
                    Toast.makeText(this, result.message, Toast.LENGTH_LONG).show();
                    reloadPage("正在应用 PC 存档…");
                } else {
                    showDialog("没有导入存档", result.message);
                }
            });
        }, "import-save-tree").start();
    }

    private void exportSave() {
        final SaveStore store = saveStore;
        if (store == null) {
            toast("游戏还没准备好");
            return;
        }
        // 先让页面做一次包含 IndexedDB 的完整快照，否则可能导出不到最新进度
        if (webView != null) {
            webView.evaluateJavascript(
                    "(function(){try{window.dispatchEvent(new Event('asarbox-snapshot'));}"
                            + "catch(e){}})();", null);
        }
        toast("正在整理存档…");
        Runnable task = () -> new Thread(() -> {
            SaveStore.Result result = store.export();
            runOnUiThread(() -> {
                if (destroyed) return;
                showDialog(result.imported ? "导出完成" : "导出失败", result.message);
            });
        }, "export-save").start();
        if (webView != null) {
            webView.postDelayed(task, 1200);
        } else {
            task.run();
        }
    }

    private void confirmClearSave() {
        if (saveStore == null || server == null) {
            toast("游戏还没准备好");
            return;
        }
        new AlertDialog.Builder(this, R.style.DialogDark)
                .setTitle("清空本游戏存档")
                .setMessage("会删除应用内的存档快照，以及 WebView 里的本地存储和 IndexedDB。\n"
                        + "共享存档目录里的文件不会被删除。\n\n确定清空吗？")
                .setNegativeButton("取消", null)
                .setPositiveButton("清空", (d, w) -> clearSave())
                .show();
    }

    private void clearSave() {
        final SaveStore store = saveStore;
        if (store == null || server == null) return;
        final String origin = "http://127.0.0.1:" + server.port();
        if (webView != null) {
            webView.evaluateJavascript("(function(){try{localStorage.clear();}catch(e){}})();", null);
        }
        WebStorage.getInstance().deleteOrigin(origin);
        store.clear();
        toast("存档已清空");
        reloadPage("正在清空并重新载入…");
    }

    private void showSavePaths() {
        final SaveStore store = saveStore;
        String shared = store == null ? "（游戏尚未加载）"
                : store.sharedDir().getAbsolutePath();
        String privatePath = store == null ? "" : store.stateFile().getAbsolutePath();
        boolean readable = store != null && store.sharedDir().canRead();
        showDialog("存档位置",
                "把别人的存档放进这个目录，重新打开游戏就会自动读取：\n" + shared
                        + (readable ? "" : "\n\n（当前无法访问这个目录，请先授予「所有文件访问」权限）")
                        + "\n\n应用私有快照：\n" + privatePath
                        + "\n\n支持 state.json、localstorage.json、*.rpgsave（MV）、"
                        + "*.rmmzsave（MZ，可含 global.rmmzsave），以及包含它们的 zip。\n"
                        + "PC 版的整个 save 目录可以用「导入 PC 存档目录」选择导入。");
    }

    // ------------------------------------------------------------------ 汉化

    private void toggleTranslation() {
        final TranslationStore store = translationStore;
        if (store == null) {
            toast("游戏还没准备好");
            return;
        }
        final boolean target = !store.isEnabled();
        if (target && store.count() == 0) {
            showDialog("还没有汉化词典",
                    "先把词典放进这个目录，或点「导入汉化词典」：\n"
                            + store.sharedDir().getAbsolutePath()
                            + "\n\n支持 MTool 的 JSON 词典（可带注释）和「原文<Tab>译文」的 txt。");
            return;
        }
        game.translate = target;
        GameStore.get(this).update(game);
        store.setEnabled(target);
        toast(target ? "已开启汉化" : "已关闭汉化，显示原文");
        reloadPage(target ? "正在应用汉化…" : "正在还原原文…");
    }

    private void importDicts(List<Uri> uris) {
        final TranslationStore store = translationStore;
        if (store == null) {
            toast("游戏还没准备好");
            return;
        }
        toast("正在导入词典…");
        new Thread(() -> {
            TranslationStore.Result result = store.importUris(uris);
            runOnUiThread(() -> {
                if (destroyed) return;
                if (result.imported) {
                    game.translate = true;
                    GameStore.get(this).update(game);
                    store.setEnabled(true);
                    Toast.makeText(this, result.message, Toast.LENGTH_LONG).show();
                    reloadPage("正在应用汉化…");
                } else {
                    showDialog("没有导入词典", result.message);
                }
            });
        }, "import-dict").start();
    }

    private void confirmDeleteDict() {
        final TranslationStore store = translationStore;
        if (store == null) {
            toast("游戏还没准备好");
            return;
        }
        if (store.count() == 0) {
            showDialog("没有可删除的词典", "当前游戏还没有汉化词典。");
            return;
        }
        new AlertDialog.Builder(this, R.style.DialogDark)
                .setTitle("删除本游戏汉化词典")
                .setMessage("只删除当前游戏的私有词典，全局词典和其他游戏不受影响。\n"
                        + "删除后需要重新导入才能继续汉化。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (d, w) -> deleteDict())
                .show();
    }

    private void deleteDict() {
        final TranslationStore store = translationStore;
        if (store == null) return;
        boolean deleted = store.deletePrivateDict();
        game.translate = false;
        GameStore.get(this).update(game);
        store.setEnabled(false);
        toast(deleted ? "已删除本游戏汉化词典" : "没有可删除的私有词典");
        reloadPage("正在还原原文…");
    }

    private void showDictPaths() {
        final TranslationStore store = translationStore;
        String shared = store == null ? "（游戏尚未加载）"
                : store.sharedDir().getAbsolutePath();
        String privatePath = store == null ? "" : store.dictFile().getAbsolutePath();
        String globalPath = store == null ? "" : store.globalDictFile().getAbsolutePath();
        String globalShared = store == null ? "" : store.sharedGlobalDir().getAbsolutePath();
        boolean readable = store != null && store.sharedDir().canRead();
        String state = store == null ? ""
                : "当前：" + (store.isEnabled() ? "开" : "关")
                + "，生效词典 " + store.count() + " 条\n\n";
        showDialog("汉化词典",
                state + "词典按游戏隔离，每个游戏只加载自己的私有词典。\n"
                        + "把 MTool 词典放进这个目录，重新打开游戏自动加载：\n" + shared
                        + (readable ? "" : "\n\n（当前无法访问这个目录，请先授予「所有文件访问」权限）")
                        + "\n\n私有词典（优先）：\n" + privatePath
                        + "\n\n全局词典（所有游戏共享，可留空；私有会覆盖全局）：\n"
                        + globalShared + "\n" + globalPath
                        + "\n\n支持 .json（MTool 扁平词典，可带注释/尾逗号）"
                        + "和 .txt（原文<Tab>译文）。\n"
                        + "关闭开关会重新加载原文，游戏文件不会被修改。");
    }

    private void reloadPage(String tip) {
        if (webView == null) return;
        errorBox.setVisibility(View.GONE);
        loading.setVisibility(View.VISIBLE);
        loadingText.setText(tip);
        webView.postDelayed(() -> {
            if (webView != null && !destroyed) webView.reload();
        }, 500);
    }

    /** 主动释放 AsarBox 自身与 WebView 占用的内存；不会清存档或词典。 */
    private void releaseMemory() {
        if (webView == null) {
            toast("游戏还没准备好");
            return;
        }
        final int before = pssMb();
        try {
            // 只清内存缓存，不碰磁盘缓存和存档；随后让 WebView 归还可释放的位图/页面内存
            webView.clearCache(false);
            webView.freeMemory();
        } catch (Exception ignored) {
        }
        System.gc();
        final WebView view = webView;
        view.postDelayed(() -> {
            if (destroyed) return;
            int after = pssMb();
            String delta = before > 0 && after > 0
                    ? "进程内存：" + before + " MB → " + after + " MB"
                    : "已执行内存回收";
            showDialog("释放内存",
                    delta + "\n\n已清理 WebView 内存缓存，并回收可释放的 Java 堆。"
                            + "存档、词典和游戏进度都不会受影响。\n\n"
                            + "说明：系统内核缓存由所有应用共享，普通应用没有权限清空；"
                            + "这里只能释放 AsarBox 自己占用的内存。");
        }, 500);
    }

    private static int pssMb() {
        try {
            Debug.MemoryInfo info = new Debug.MemoryInfo();
            Debug.getMemoryInfo(info);
            return info.getTotalPss() / 1024;
        } catch (Throwable t) {
            return -1;
        }
    }

    private void showDialog(String title, String message) {
        new AlertDialog.Builder(this, R.style.DialogDark)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("知道了", null)
                .show();
    }

    private void confirmExit() {
        new AlertDialog.Builder(this, R.style.DialogDark)
                .setTitle("退出游戏")
                .setMessage("确定要退出吗？")
                .setNegativeButton("继续游戏", null)
                .setPositiveButton("退出", (d, w) -> finish())
                .show();
    }

    private boolean handleUrl(Uri uri) {
        String scheme = uri.getScheme();
        if (scheme == null) return false;
        scheme = scheme.toLowerCase(Locale.ROOT);
        if ("http".equals(scheme) || "https".equals(scheme)) {
            String host = uri.getHost();
            if ("127.0.0.1".equals(host) || "localhost".equals(host)) return false;
            openExternal(uri.toString());
            return true;
        }
        if ("file".equals(scheme)) return true;
        if ("about".equals(scheme) || "javascript".equals(scheme)
                || "data".equals(scheme) || "blob".equals(scheme)) {
            return false;
        }
        openExternal(uri.toString());
        return true;
    }

    private void openExternal(String url) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            toast("无法打开外部链接");
        }
    }

    private void showError(String message) {
        if (loading != null) loading.setVisibility(View.GONE);
        if (errorBox == null) return;
        errorText.setText(message);
        errorBox.setVisibility(View.VISIBLE);
    }

    private void hideSystemBars() {
        WindowInsetsControllerCompat c = WindowCompat.getInsetsController(
                getWindow(), getWindow().getDecorView());
        c.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        c.hide(WindowInsetsCompat.Type.systemBars());
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    @Override
    public void onBackPressed() {
        if (customView != null) {
            if (customViewCallback != null) customViewCallback.onCustomViewHidden();
            return;
        }
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
            return;
        }
        confirmExit();
    }

    @Override
    protected void onPause() {
        if (webView != null) {
            webView.evaluateJavascript("(function(){try{var m=document.querySelectorAll('audio,video');"
                    + "for(var i=0;i<m.length;i++){try{m[i].pause()}catch(e){}}}catch(e){}})();", null);
            webView.onPause();
        }
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) webView.onResume();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        if (server != null) {
            server.stop();
            server = null;
        }
        if (webView != null) {
            ViewGroup parent = (ViewGroup) webView.getParent();
            if (parent != null) parent.removeView(webView);
            webView.stopLoading();
            webView.loadUrl("about:blank");
            webView.clearHistory();
            webView.removeAllViews();
            webView.destroy();
            webView = null;
        }
        if (fullscreenHost != null) fullscreenHost.removeAllViews();
        customView = null;
        customViewCallback = null;
        if (archive != null) {
            closeQuietly(archive);
            archive = null;
        }
        saveStore = null;
        translationStore = null;
        super.onDestroy();
    }

    private static void closeQuietly(AsarArchive archive) {
        if (archive == null) return;
        try {
            archive.close();
        } catch (IOException ignored) {
        }
    }

    private static String encodePath(String path) {
        StringBuilder sb = new StringBuilder();
        if (path == null) return "";
        for (String seg : path.split("/")) {
            if (seg.isEmpty()) continue;
            if (sb.length() > 0) sb.append('/');
            try {
                sb.append(URLEncoder.encode(seg, "UTF-8").replace("+", "%20"));
            } catch (Exception e) {
                sb.append(seg);
            }
        }
        return sb.toString();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
