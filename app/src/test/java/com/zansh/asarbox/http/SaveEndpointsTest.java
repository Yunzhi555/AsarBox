package com.zansh.asarbox.http;

import android.content.Context;
import android.content.ContextWrapper;

import com.zansh.asarbox.asar.AsarArchive;
import com.zansh.asarbox.asar.AsarTestFiles;
import com.zansh.asarbox.i18n.TranslationStore;
import com.zansh.asarbox.save.SaveStore;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 存档端点测试：HTML 注入、读取私有快照、POST 快照落盘。
 * 用 MockContext 让 SaveStore 落在临时目录，不依赖真机。
 */
public class SaveEndpointsTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private AsarArchive archive;
    private AsarServer server;
    private SaveStore store;
    private TranslationStore translations;
    private File filesDir;

    @Before
    public void setUp() throws Exception {
        filesDir = tmp.newFolder("files");

        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("index.html", "<html><head></head><body>game</body></html>"
                .getBytes(StandardCharsets.UTF_8));
        File asar = AsarTestFiles.buildAsar(tmp, "save.asar", files, new HashSet<>());
        archive = AsarArchive.open(asar);

        TestContext ctx = new TestContext(filesDir);
        store = new SaveStore(ctx, "game-1", "demo");
        translations = new TranslationStore(ctx, "game-1", "demo", true);

        JSONObject state = new JSONObject();
        JSONObject localStorage = new JSONObject();
        localStorage.put("demoSave", "全通存档");
        state.put("localStorage", localStorage);
        assertTrue(store.saveSnapshot(state));

        server = new AsarServer(ctx, archive, store, translations);
        server.start(0);
    }

    @After
    public void tearDown() throws Exception {
        if (server != null) server.stop();
        if (archive != null) archive.close();
    }

    @Test
    public void htmlGetsSaveScriptsInjected() throws Exception {
        HttpURLConnection c = open("/index.html?__wgb=" + server.token(), null);
        assertEquals(200, c.getResponseCode());
        String html = readBody(c);
        assertTrue(html.contains("/__asarbox/save/asset/bootstrap.js"));
        assertTrue(html.contains("/__asarbox/save/asset/lz-string.min.js"));
        assertTrue(html.contains("/__asarbox/i18n/config.js"));
        assertTrue(html.contains("/__asarbox/i18n/translate.js"));
        assertTrue(html.contains("<body>game</body>"));
    }

    @Test
    public void i18nConfigCarriesSwitchAndDictionary() throws Exception {
        HttpURLConnection c = open("/__asarbox/i18n/config.js", loginCookie());
        assertEquals(200, c.getResponseCode());
        String js = readBody(c);
        assertTrue(js.contains("window.__asarboxI18n={enabled:true"));
        assertTrue(js.contains("window.__asarboxDict={}"));
    }

    @Test
    public void stateEndpointReturnsPrivateSnapshot() throws Exception {
        String cookie = loginCookie();
        HttpURLConnection c = open("/__asarbox/save/state.json", cookie);
        assertEquals(200, c.getResponseCode());
        JSONObject state = new JSONObject(readBody(c));
        assertEquals("全通存档", state.getJSONObject("localStorage").getString("demoSave"));
    }

    @Test
    public void snapshotPostIsPersisted() throws Exception {
        String cookie = loginCookie();
        String body = "{\"localStorage\":{\"demoSave\":\"新进度\"}}";
        HttpURLConnection c = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + server.port() + "/__asarbox/save/snapshot").openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Cookie", cookie);
        c.setRequestProperty("Content-Type", "application/json");
        try (OutputStream out = c.getOutputStream()) {
            out.write(body.getBytes(StandardCharsets.UTF_8));
        }
        assertEquals(204, c.getResponseCode());

        JSONObject saved = store.loadState();
        assertNotNull(saved);
        assertEquals("新进度", saved.getJSONObject("localStorage").getString("demoSave"));
        assertEquals("asarbox-state", saved.getString("format"));
    }

    // ------------------------------------------------------------------ 工具

    private String loginCookie() throws Exception {
        HttpURLConnection c = open("/index.html?__wgb=" + server.token(), null);
        assertEquals(200, c.getResponseCode());
        readBody(c);
        String setCookie = c.getHeaderField("Set-Cookie");
        assertNotNull(setCookie);
        int semi = setCookie.indexOf(';');
        return semi >= 0 ? setCookie.substring(0, semi) : setCookie;
    }

    private HttpURLConnection open(String path, String cookie) throws Exception {
        URL url = new URL("http://127.0.0.1:" + server.port() + path);
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setRequestProperty("Connection", "close");
        if (cookie != null) c.setRequestProperty("Cookie", cookie);
        return c;
    }

    private static String readBody(HttpURLConnection c) throws Exception {
        InputStream in = c.getInputStream();
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            in.close();
        }
    }

    private static class TestContext extends ContextWrapper {
        private final File filesDir;

        TestContext(File filesDir) {
            super(null);
            this.filesDir = filesDir;
        }

        @Override
        public Context getApplicationContext() {
            return this;
        }

        @Override
        public File getFilesDir() {
            return filesDir;
        }
    }
}
