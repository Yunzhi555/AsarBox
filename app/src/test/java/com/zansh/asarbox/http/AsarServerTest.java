package com.zansh.asarbox.http;

import com.zansh.asarbox.asar.AsarArchive;
import com.zansh.asarbox.asar.AsarTestFiles;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 本地服务测试：真实起 127.0.0.1 端口，验证鉴权、Cookie、MIME、Range 与目录入口。
 */
public class AsarServerTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private AsarArchive archive;
    private AsarServer server;
    private byte[] media;

    @Before
    public void setUp() throws Exception {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("index.html", "<html><body>home</body></html>".getBytes(StandardCharsets.UTF_8));
        files.put("sub/index.html", "<html>sub</html>".getBytes(StandardCharsets.UTF_8));
        files.put("js/game.js", "console.log('ok');".getBytes(StandardCharsets.UTF_8));

        media = new byte[256];
        for (int i = 0; i < media.length; i++) media[i] = (byte) i;
        files.put("media/bg.bin", media);

        File asar = AsarTestFiles.buildAsar(tmp, "server.asar", files, new HashSet<>());
        archive = AsarArchive.open(asar);
        server = new AsarServer(archive);
        server.start(0);
    }

    @After
    public void tearDown() throws Exception {
        if (server != null) server.stop();
        if (archive != null) archive.close();
    }

    @Test
    public void entryServesHtmlAndSetsCookie() throws Exception {
        HttpURLConnection c = open("/index.html?__wgb=" + server.token(), null);
        assertEquals(200, c.getResponseCode());
        assertTrue(c.getContentType().startsWith("text/html"));
        assertEquals("<html><body>home</body></html>", readBody(c));
        String setCookie = c.getHeaderField("Set-Cookie");
        assertNotNull(setCookie);
        assertTrue(setCookie.contains("asarbox_session="));
    }

    @Test
    public void subResourceRequiresCookie() throws Exception {
        String cookie = loginCookie();

        HttpURLConnection withCookie = open("/js/game.js", cookie);
        assertEquals(200, withCookie.getResponseCode());
        assertEquals("text/javascript", withCookie.getContentType());
        assertEquals("console.log('ok');", readBody(withCookie));

        HttpURLConnection withoutAuth = open("/js/game.js", null);
        assertEquals(403, withoutAuth.getResponseCode());
    }

    @Test
    public void supportsRangeRequests() throws Exception {
        String cookie = loginCookie();
        HttpURLConnection c = open("/media/bg.bin", cookie);
        c.setRequestProperty("Range", "bytes=10-19");
        assertEquals(206, c.getResponseCode());
        assertEquals("bytes 10-19/256", c.getHeaderField("Content-Range"));

        byte[] expected = new byte[10];
        System.arraycopy(media, 10, expected, 0, 10);
        assertArrayEquals(expected, readBytes(c));
    }

    @Test
    public void directoryServesIndexHtml() throws Exception {
        HttpURLConnection c = open("/sub/", loginCookie());
        assertEquals(200, c.getResponseCode());
        assertEquals("<html>sub</html>", readBody(c));
    }

    @Test
    public void missingFileReturns404() throws Exception {
        HttpURLConnection c = open("/nope.txt", loginCookie());
        assertEquals(404, c.getResponseCode());
    }

    @Test
    public void injectsSaveScriptsAfterHead() throws Exception {
        byte[] source = "<html><head><meta charset=\"shift_jis\"></head>"
                .getBytes(StandardCharsets.UTF_8);
        String out = new String(AsarServer.injectSaveScripts(source), StandardCharsets.UTF_8);
        assertTrue(out.startsWith("<html><head>"
                + "<script src=\"/__asarbox/save/asset/lz-string.min.js\"></script>"
                + "<script src=\"/__asarbox/save/asset/bootstrap.js\"></script>"
                + "<meta charset=\"shift_jis\">"));
    }

    @Test
    public void injectsAtStartWithoutHead() throws Exception {
        byte[] source = "<body>fragment</body>".getBytes(StandardCharsets.UTF_8);
        String out = new String(AsarServer.injectSaveScripts(source), StandardCharsets.UTF_8);
        assertTrue(out.startsWith("<script src=\"/__asarbox/save/asset/lz-string.min.js\"></script>"
                + "<script src=\"/__asarbox/save/asset/bootstrap.js\"></script>"
                + "<body>fragment</body>"));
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
        return new String(readBytes(c), StandardCharsets.UTF_8);
    }

    private static byte[] readBytes(HttpURLConnection c) throws Exception {
        InputStream in = c.getInputStream();
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } finally {
            in.close();
        }
    }
}
