package com.dsh.pinyin.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** 拼音切分器与音节表的测试。 */
public class PinyinSegmenterTest {

    private static List<String> join(List<List<String>> ways, int index) {
        return ways.get(index);
    }

    private static List<String> asList(String... parts) {
        return new ArrayList<>(Arrays.asList(parts));
    }

    @Test
    public void 简单两音节切分() {
        PinyinSegmenter seg = new PinyinSegmenter();
        List<List<String>> ways = seg.segment("nihao");
        assertFalse("nihao 应该有合法切分", ways.isEmpty());
        assertEquals(asList("ni", "hao"), join(ways, 0));
    }

    @Test
    public void 歧义输入给出多种切法且长音节优先() {
        PinyinSegmenter seg = new PinyinSegmenter();
        List<List<String>> ways = seg.segment("xian");
        assertTrue("xian 至少有 2 种切法", ways.size() >= 2);
        // 最长匹配优先：整音节 xian 排在前面
        assertEquals(asList("xian"), join(ways, 0));
        assertTrue("还应给出 xi + an", ways.contains(asList("xi", "an")));
    }

    @Test
    public void 撇号是硬分隔符() {
        PinyinSegmenter seg = new PinyinSegmenter();
        List<List<String>> ways = seg.segment("xi'an");
        assertEquals(1, ways.size());
        assertEquals(asList("xi", "an"), join(ways, 0));
    }

    @Test
    public void 撇号两侧多段也能处理() {
        PinyinSegmenter seg = new PinyinSegmenter();
        List<List<String>> ways = seg.segment("hao'chi");
        assertEquals(asList("hao", "chi"), join(ways, 0));
    }

    @Test
    public void 无法切分时返回空() {
        PinyinSegmenter seg = new PinyinSegmenter();
        assertTrue(seg.segment("qqq").isEmpty());
        assertTrue(seg.segment("").isEmpty());
        assertTrue(seg.segment(null).isEmpty());
        // 有撇号但某一段非法
        assertTrue(seg.segment("ni'qqq").isEmpty());
    }

    @Test
    public void 大写与空格会被归一() {
        PinyinSegmenter seg = new PinyinSegmenter();
        assertEquals(asList("ni", "hao"), join(seg.segment("Ni Hao"), 0));
    }

    @Test
    public void 精确模式不产生模糊音() {
        PinyinSegmenter seg = new PinyinSegmenter(false);
        List<List<String>> ways = seg.segment("zong");
        assertEquals(asList("zong"), join(ways, 0));
        for (List<String> way : ways) {
            assertFalse("精确模式不该出现 zhong", way.contains("zhong"));
        }
    }

    @Test
    public void 模糊模式把翘舌与平舌归为一组() {
        PinyinSegmenter seg = new PinyinSegmenter(true);
        List<List<String>> ways = seg.segment("zong");
        assertTrue("模糊模式下应能切出 zhong", ways.contains(asList("zhong")));
        // 写法和输入一致的那个排在最前
        assertEquals(asList("zong"), join(ways, 0));
    }

    @Test
    public void 模糊模式把前后鼻音归为一组() {
        PinyinSegmenter seg = new PinyinSegmenter(true);
        List<List<String>> ways = seg.segment("fang");
        assertTrue(ways.contains(asList("fan")));
        assertEquals(asList("fang"), join(ways, 0));
    }

    @Test
    public void 路径数量受上限约束() {
        PinyinSegmenter seg = new PinyinSegmenter(true);
        List<List<String>> ways = seg.segment("xianzaiwomenyao", 3);
        assertTrue("不该超过上限", ways.size() <= 3);
    }

    @Test
    public void v代表鱼() {
        PinyinSegmenter seg = new PinyinSegmenter();
        assertEquals(asList("nv"), join(seg.segment("nv"), 0));
        // lue 归一成词典写法 lve
        assertEquals(asList("lve"), join(seg.segment("lue"), 0));
        assertEquals(asList("lve"), join(seg.segment("lve"), 0));
    }

    @Test
    public void 声母与韵母拆分() {
        assertEquals("zh", PinyinSyllables.initialOf("zhong"));
        assertEquals("ong", PinyinSyllables.finalOf("zhong"));
        assertEquals("", PinyinSyllables.initialOf("an"));
        assertEquals("an", PinyinSyllables.finalOf("an"));
        assertEquals("x", PinyinSyllables.initialOf("xian"));
    }

    @Test
    public void 简拼取声母串() {
        PinyinSegmenter seg = new PinyinSegmenter();
        assertEquals("nh", seg.initialsOf("nihao"));
        assertEquals("nh", seg.initialsOf("nihaoma").substring(0, 2));
        assertEquals("", seg.initialsOf("qqq"));
    }

    @Test
    public void 音节表包含常见零声母与长音节() {
        assertTrue(PinyinSyllables.isValid("a"));
        assertTrue(PinyinSyllables.isValid("ou"));
        assertTrue(PinyinSyllables.isValid("zhuang"));
        assertTrue(PinyinSyllables.isValid("chi"));
        assertFalse(PinyinSyllables.isValid("qqq"));
        // 表里不该混进空串
        assertFalse(PinyinSyllables.ALL.contains(""));
    }
}
