package com.zansh.asarbox.i18n;

import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** 汉化词典解析测试，重点覆盖 MTool 词典的注释与尾逗号。 */
public class DictParserTest {

    @Test
    public void parsesMtoolFlatJsonWithCommentsAndTrailingComma() throws Exception {
        String json = "{\n"
                + "  // 由 AsarBox 测试生成\n"
                + "  \"する\": \"执行\",\n"
                + "  \"ゲームを始める\": \"开始游戏\",\n"
                + "}";
        JSONObject dict = DictParser.parse("mtool.json", utf8(json));
        assertEquals(2, dict.length());
        assertEquals("执行", dict.getString("する"));
        assertEquals("开始游戏", dict.getString("ゲームを始める"));
    }

    @Test
    public void keepsSlashesInsideStrings() throws Exception {
        String json = "{\"url\":\"http://example.com/a\",\"セーブ\":\"存档\"}";
        JSONObject dict = DictParser.parse("mtool.json", utf8(json));
        assertEquals("http://example.com/a", dict.getString("url"));
        assertEquals("存档", dict.getString("セーブ"));
    }

    @Test
    public void parsesWrappedEntries() throws Exception {
        String json = "{\"format\":\"asarbox-dict\",\"version\":1,"
                + "\"entries\":{\"ロード\":\"读取\"}}";
        JSONObject dict = DictParser.parse("dict.json", utf8(json));
        assertEquals(1, dict.length());
        assertEquals("读取", dict.getString("ロード"));
        assertFalse(dict.has("format"));
    }

    @Test
    public void parsesArrayForm() throws Exception {
        String json = "[{\"original\":\"メニュー\",\"translation\":\"菜单\"},"
                + "{\"jp\":\"アイテム\",\"cn\":\"物品\"},"
                + "[\"装備\",\"装备\"]]";
        JSONObject dict = DictParser.parse("array.json", utf8(json));
        assertEquals(3, dict.length());
        assertEquals("菜单", dict.getString("メニュー"));
        assertEquals("物品", dict.getString("アイテム"));
        assertEquals("装备", dict.getString("装備"));
    }

    @Test
    public void parsesTabSeparatedText() throws Exception {
        String text = "# 注释行\nセーブ\t存档\nロード\t读取\n";
        JSONObject dict = DictParser.parse("dict.txt", utf8(text));
        assertEquals(2, dict.length());
        assertEquals("存档", dict.getString("セーブ"));
    }

    @Test
    public void rejectsEmptyDictionary() {
        try {
            DictParser.parse("empty.json", utf8("{}"));
            fail("空词典应该报错");
        } catch (DictException e) {
            assertTrue(e.getMessage().contains("没有可用"));
        }
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
