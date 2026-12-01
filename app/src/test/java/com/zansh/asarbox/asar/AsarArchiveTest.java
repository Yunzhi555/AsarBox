package com.zansh.asarbox.asar;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * asar 解析器单元测试：用自行构造的最小 asar 验证头部、偏移、随机读与入口探测。
 */
public class AsarArchiveTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void readsFilesByOffset() throws Exception {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("index.html", "<html><body>你好</body></html>".getBytes(StandardCharsets.UTF_8));
        files.put("js/game.js", "console.log('ok');".getBytes(StandardCharsets.UTF_8));

        File asar = AsarTestFiles.buildAsar(tmp, "game.asar", files, new HashSet<>());

        try (AsarArchive archive = AsarArchive.open(asar)) {
            AsarEntry index = archive.resolve("index.html");
            assertNotNull(index);
            assertEquals(files.get("index.html").length, index.size());
            assertArrayEquals(files.get("index.html"), archive.readAll(index, 1024));

            AsarEntry js = archive.resolve("/js/game.js");
            assertNotNull(js);
            assertArrayEquals(files.get("js/game.js"), archive.readAll(js, 1024));

            assertNotNull(archive.resolve(""));
            assertNull(archive.resolve("missing.txt"));
            assertNull(archive.resolve("../secret.txt"));

            // 分段读取：从第 6 个字节开始读 4 字节
            byte[] part = new byte[4];
            int n = archive.read(index, 6, part, 0, 4);
            assertEquals(4, n);
            assertArrayEquals(slice(files.get("index.html"), 6, 10), part);
        }
    }

    @Test
    public void findsCommonIndex() throws Exception {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("www/index.html", "<html>www</html>".getBytes(StandardCharsets.UTF_8));
        files.put("www/js/app.js", "x".getBytes(StandardCharsets.UTF_8));

        File asar = AsarTestFiles.buildAsar(tmp, "common.asar", files, new HashSet<>());
        try (AsarArchive archive = AsarArchive.open(asar)) {
            assertEquals("www/index.html", EntryFinder.find(archive));
        }
    }

    @Test
    public void followsPackageMainLoadFile() throws Exception {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("package.json",
                "{\"name\":\"game\",\"main\":\"main.js\"}".getBytes(StandardCharsets.UTF_8));
        files.put("main.js",
                "app.on('ready',()=>{win.loadFile('dist/index.html');});"
                        .getBytes(StandardCharsets.UTF_8));
        files.put("dist/index.html", "<html>dist</html>".getBytes(StandardCharsets.UTF_8));

        File asar = AsarTestFiles.buildAsar(tmp, "electron.asar", files, new HashSet<>());
        try (AsarArchive archive = AsarArchive.open(asar)) {
            assertEquals("dist/index.html", EntryFinder.find(archive));
        }
    }

    @Test
    public void readsUnpackedEntries() throws Exception {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("index.html", "<html>main</html>".getBytes(StandardCharsets.UTF_8));
        files.put("native/addon.bin", "UNPACKED".getBytes(StandardCharsets.UTF_8));
        Set<String> unpacked = new HashSet<>();
        unpacked.add("native/addon.bin");

        File asar = AsarTestFiles.buildAsar(tmp, "unpacked.asar", files, unpacked);
        File unpackedFile = new File(asar.getParentFile(),
                asar.getName() + ".unpacked/native/addon.bin");
        assertTrue(unpackedFile.getParentFile().mkdirs());
        try (FileOutputStream out = new FileOutputStream(unpackedFile)) {
            out.write(files.get("native/addon.bin"));
        }

        try (AsarArchive archive = AsarArchive.open(asar)) {
            AsarEntry entry = archive.resolve("native/addon.bin");
            assertNotNull(entry);
            assertTrue(entry.isUnpacked());
            assertArrayEquals(files.get("native/addon.bin"), archive.readAll(entry, 1024));
        }
    }

    private static byte[] slice(byte[] data, int from, int to) {
        byte[] r = new byte[to - from];
        System.arraycopy(data, from, r, 0, r.length);
        return r;
    }
}
