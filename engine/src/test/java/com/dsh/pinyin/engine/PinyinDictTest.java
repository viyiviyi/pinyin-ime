package com.dsh.pinyin.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** 词库加载与查询的测试。 */
public class PinyinDictTest {

    /** 按 pinyin.dict 的格式拼一份小词库出来，用来单独验证解析逻辑。 */
    private static byte[] buildDict(Object[][] rows) {
        ByteBuffer buf = ByteBuffer.allocate(1 << 16).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(new byte[]{'P', 'Y', 'D', '1'});
        buf.putShort((short) 1);
        buf.putInt(rows.length);
        for (Object[] row : rows) {
            byte[] py = ((String) row[0]).getBytes(StandardCharsets.US_ASCII);
            byte[] hz = ((String) row[1]).getBytes(StandardCharsets.UTF_8);
            buf.putShort((short) py.length);
            buf.put(py);
            buf.put((byte) hz.length);
            buf.put(hz);
            buf.putInt((Integer) row[2]);
        }
        byte[] out = new byte[buf.position()];
        buf.flip();
        buf.get(out);
        return out;
    }

    private static PinyinDict smallDict() throws IOException {
        byte[] data = buildDict(new Object[][]{
                {"ni", "你", 900},
                {"ni", "尼", 120},
                {"hao", "好", 800},
                {"ni'hao", "你好", 600},
                {"ni'hao'ma", "你好吗", 40},
                {"zhong'guo", "中国", 700},
                {"zhong'guo'ren", "中国人", 300},
        });
        return PinyinDict.load(new ByteArrayInputStream(data));
    }

    @Test
    public void 精确查询按词频降序() throws IOException {
        PinyinDict dict = smallDict();
        List<PinyinDict.Entry> list = dict.exact("ni");
        assertEquals(2, list.size());
        assertEquals("你", list.get(0).word);
        assertEquals("尼", list.get(1).word);
    }

    @Test
    public void 精确查询整词() throws IOException {
        PinyinDict dict = smallDict();
        List<PinyinDict.Entry> list = dict.exact("ni'hao");
        assertEquals(1, list.size());
        assertEquals("你好", list.get(0).word);
    }

    @Test
    public void 前缀查询按音节边界对齐() throws IOException {
        PinyinDict dict = smallDict();
        List<PinyinDict.Entry> list = dict.prefix("ni'hao");
        // 只有 ni'hao'ma，不会把 ni 或 ni'hao 自己算进来
        assertEquals(1, list.size());
        assertEquals("你好吗", list.get(0).word);

        List<PinyinDict.Entry> zhong = dict.prefix("zhong'guo");
        assertEquals(1, zhong.size());
        assertEquals("中国人", zhong.get(0).word);
    }

    @Test
    public void 首字母缩写查询() throws IOException {
        PinyinDict dict = smallDict();
        List<PinyinDict.Entry> list = dict.initials("nh");
        assertEquals(1, list.size());
        assertEquals("你好", list.get(0).word);
        assertTrue(dict.initials("zzz").isEmpty());
    }

    @Test
    public void 首字母缩写按音节首字母计算() {
        assertEquals("nh", PinyinDict.initialsOf("ni'hao"));
        assertEquals("zg", PinyinDict.initialsOf("zhong'guo"));
        assertEquals("aq", PinyinDict.initialsOf("an'quan"));
        assertEquals("a", PinyinDict.initialsOf("a"));
    }

    @Test
    public void 单字判定() throws IOException {
        PinyinDict dict = smallDict();
        assertTrue(dict.exact("ni").get(0).isChar());
        assertFalse(dict.exact("ni'hao").get(0).isChar());
    }

    @Test
    public void 坏文件被拒绝() {
        try {
            PinyinDict.load(new ByteArrayInputStream(new byte[]{'X', 'Y', 'Z', '9', 0, 1, 0, 0, 0, 0}));
            throw new AssertionError("应当拒绝错误的文件标识");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("PYD1"));
        }
    }

    @Test
    public void 空流被拒绝() {
        try {
            PinyinDict.load(new ByteArrayInputStream(new byte[0]));
            throw new AssertionError("应当拒绝空文件");
        } catch (IOException expected) {
            // 预期
        }
    }

    /**
     * 真正加载构建产物，验证离线脚本与 Java 解析对得上。
     * 词库还没生成时跳过，不让它挡住其它测试。
     */
    @Test
    public void 加载真实词库() throws IOException {
        File file = new File("../app/src/main/assets/pinyin.dict");
        Assume.assumeTrue("词库还没生成，跳过", file.exists());

        PinyinDict dict;
        try (FileInputStream in = new FileInputStream(file)) {
            dict = PinyinDict.load(in);
        }
        assertTrue("词条数应该在两万以上，实际 " + dict.size(), dict.size() > 20000);

        assertTrue("应该有「你好」", contains(dict.exact("ni'hao"), "你好"));
        assertTrue("应该有单字「你」", contains(dict.exact("ni"), "你"));
        assertTrue("应该有「中国」", contains(dict.exact("zhong'guo"), "中国"));
        assertTrue("简拼 nh 应该能查到「你好」", contains(dict.initials("nh"), "你好"));
        assertTrue("简拼 zg 应该能查到「中国」", contains(dict.initials("zg"), "中国"));
        assertTrue("拼音前缀应该能扩展出更长的词", !dict.prefix("zhong").isEmpty());

        // 多音字：行 在词库里应当同时有 xing 和 hang 两条
        assertTrue("「行」应该有 xing 音", contains(dict.exact("xing"), "行"));
        assertTrue("「行」应该有 hang 音", contains(dict.exact("hang"), "行"));
    }

    private static boolean contains(List<PinyinDict.Entry> list, String word) {
        assertNotNull(list);
        for (PinyinDict.Entry entry : list) {
            if (entry.word.equals(word)) {
                return true;
            }
        }
        return false;
    }
}
