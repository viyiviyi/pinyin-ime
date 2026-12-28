package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 错误拼音索引要能把"打错了的输入"查回正确的词。
 *
 * <p>这是简拼纠错的关键一步：原来只打首字母时错一个键，召回是 0 —— 因为
 * 匹配是逐个首字母严格比对。现在有了索引，查表就能命中。
 */
public class TypoIndexTest {

    private static final String INDEX = "../app/src/main/assets/typo-index.bin";
    private static final String DICT = "../app/src/main/assets/pinyin.dict";

    private TypoIndex load() throws Exception {
        File idx = new File(INDEX);
        Assume.assumeTrue("还没有生成错误拼音索引（跑 build_typo_index.py）", idx.exists());
        PinyinDict dict;
        try (FileInputStream in = new FileInputStream(DICT)) {
            dict = PinyinDict.load(in);
        }
        try (FileInputStream in = new FileInputStream(INDEX)) {
            return TypoIndex.load(in, dict);
        }
    }

    /** 能读进来，键数量合理。 */
    @Test
    public void 索引能加载() throws Exception {
        TypoIndex index = load();
        assertTrue("键太少了，多半没生成对：" + index.keyCount(),
                index.keyCount() > 100_000);
    }

    /**
     * 全打首字母、敲错一个键，要能查回来。
     *
     * <p>`yg`（一个）敲成 `ug` 是最典型的场景：y 和 u 在键盘上挨着。
     */
    @Test
    public void 简拼错一个键能查回来() throws Exception {
        TypoIndex index = load();
        // y 在 QWERTY 上的邻居是 t 和 u（r 不是邻居，别拿它当用例 —— 那样
        // 测的就不是"相邻键手滑"了）
        for (String[] c : new String[][]{
                {"ug", "一个"},      // y → u
                {"tg", "一个"},      // y → t
        }) {
            List<String> hit = index.lookup(c[0]);
            assertTrue("敲 " + c[0] + " 该能查到「" + c[1] + "」，实际：" + hit,
                    hit.contains(c[1]));
        }
    }

    /** 两字母音节里敲错一个键，也要能查回来。 */
    @Test
    public void 两字母音节错一个键能查回来() throws Exception {
        TypoIndex index = load();
        // bi'ru（比如）：**只换一个键** —— b→g/v/h，或者 i→u/o/k。
        // 注意不能两个字母同时换（guru 是 b→g 且 i→u），那不是"手滑一下"。
        for (String bad : new String[]{"giru", "viru", "hiru", "buru", "boru"}) {
            List<String> hit = index.lookup(bad);
            assertTrue("敲 " + bad + " 该能查到「比如」，实际：" + hit,
                    hit.contains("比如"));
        }
    }

    /** 正确的输入不该被索引"劫持"成别的词。 */
    @Test
    public void 正确输入也查得到() throws Exception {
        TypoIndex index = load();
        List<String> hit = index.lookup("yg");
        assertFalse("yg 该能查到一些词", hit.isEmpty());
        assertTrue("yg 里该有「一个」", hit.contains("一个"));
    }

    /** 乱敲的串不该命中。 */
    @Test
    public void 乱敲的串查不到() throws Exception {
        TypoIndex index = load();
        assertEquals(0, index.lookup("zzzzzzzz").size());
        assertEquals(0, index.lookup("").size());
    }

    /** 查表要快 —— 这是它相对模型的最大优势。 */
    @Test
    public void 查表足够快() throws Exception {
        TypoIndex index = load();
        String[] probes = {"ug", "yg", "nh", "zhguo", "miru", "sj", "wm", "ds"};
        for (String p : probes) {
            index.lookup(p);   // 预热
        }
        long started = System.nanoTime();
        int rounds = 10000;
        for (int i = 0; i < rounds; i++) {
            index.lookup(probes[i % probes.length]);
        }
        double us = (System.nanoTime() - started) / 1000.0 / rounds;
        System.out.println("一次查表平均 " + String.format("%.2f", us) + " 微秒");
        assertTrue("查表不该这么慢：" + us + " 微秒", us < 50);
    }
}
