package com.zansh.asarbox.save;

import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** 存档格式解析测试：state.json、localstorage.json、rpgsave、zip 与不支持格式。 */
public class SaveParserTest {

    @Test
    public void parsesAsarboxState() throws Exception {
        String json = "{\"format\":\"asarbox-state\",\"version\":1,\"seedId\":\"abc\","
                + "\"localStorage\":{\"save1\":\"full-clear\"},"
                + "\"indexedDB\":{\"version\":1,\"databases\":[]}}";
        SaveBundle bundle = SaveParser.parse("state.json", utf8(json));
        assertEquals("full-clear", bundle.localStorage().getString("save1"));
        assertNotNull(bundle.indexedDB());
        assertTrue(bundle.notes().isEmpty());
    }

    @Test
    public void parsesFlatLocalstorageJson() throws Exception {
        String json = "{\"save1\":\"full-clear\",\"achievements\":\"100%\"}";
        SaveBundle bundle = SaveParser.parse("localstorage.json", utf8(json));
        assertEquals(2, bundle.localStorage().length());
        assertEquals("100%", bundle.localStorage().getString("achievements"));
    }

    @Test
    public void parsesRpgsaveSlot() throws Exception {
        String base64 = "eJxVjEEKgDAMBP+SqxQ8Sb9RamtBESz2/0Vr7+7szGZgN0k5FdiLdcf8J8nCXMqCjRoRwSkOWTw4N6Mrx8oUGpyQM3bt";
        SaveBundle bundle = SaveParser.parse("file3.rpgsave", utf8(base64));
        assertEquals(1, bundle.slotCount());
        JSONObject slot = bundle.rpgSlots().getJSONObject(0);
        assertEquals(3, slot.getInt("slot"));
        assertEquals(base64, slot.getString("data"));
    }

    @Test
    public void parsesZipWithMultipleSaves() throws Exception {
        byte[] zip = zipOf(
                "saves/state.json", "{\"localStorage\":{\"slot\":\"data\"}}",
                "saves/file1.rpgsave", "QUJDRA==",
                "saves/file2.rpgsave", "RUZHSA==");
        SaveBundle bundle = SaveParser.parse("save-pack.zip", zip);
        assertEquals("data", bundle.localStorage().getString("slot"));
        assertEquals(2, bundle.slotCount());
    }

    @Test
    public void parsesMzmSaveSlot() throws Exception {
        String base64 = "eJxVjEEKgDAMBP+SqxQ8Sb9RamtBESz2/0Vr7+7szGZgN0k5FdiLdcf8J8nCXMqCjRoRwSkOWTw4N6Mrx8oUGpyQM3bt";
        SaveBundle bundle = SaveParser.parse("file2.rmmzsave", utf8(base64));
        assertEquals(1, bundle.mzSlotCount());
        JSONObject slot = bundle.mzSlots().getJSONObject(0);
        assertEquals(2, slot.getInt("slot"));
        assertEquals(base64, slot.getString("data"));
        assertTrue(bundle.mzGlobal() == null);
    }

    @Test
    public void parsesMzmGlobal() throws Exception {
        SaveBundle bundle = SaveParser.parse("global.rmmzsave", utf8("QUJDRA=="));
        assertNotNull(bundle.mzGlobal());
        assertEquals("QUJDRA==", bundle.mzGlobal().getString("data"));
        assertEquals(0, bundle.mzSlotCount());
    }

    @Test
    public void parsesZipWithMzmSaves() throws Exception {
        byte[] zip = zipOf(
                "save/file1.rmmzsave", "QUJDRA==",
                "save/global.rmmzsave", "RUZHSA==");
        SaveBundle bundle = SaveParser.parse("mz-save.zip", zip);
        assertEquals(1, bundle.mzSlotCount());
        assertNotNull(bundle.mzGlobal());
    }

    @Test
    public void rejectsUnknownFormat() {
        try {
            SaveParser.parse("notes.txt", utf8("hello"));
            fail("应该拒绝未知格式");
        } catch (SaveException e) {
            assertTrue(e.getMessage().contains("无法识别"));
        }
    }

    // ------------------------------------------------------------------ 工具

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] zipOf(String... namesAndContents) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos)) {
            for (int i = 0; i + 1 < namesAndContents.length; i += 2) {
                zos.putNextEntry(new ZipEntry(namesAndContents[i]));
                zos.write(utf8(namesAndContents[i + 1]));
                zos.closeEntry();
            }
        }
        return bos.toByteArray();
    }
}
