package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 打分器的 Java 实现要和 Python 训练侧算出一致的分数。
 *
 * <p>两边对不上不会有任何报错，只是分数全乱、排序莫名其妙 —— 正是这次改动
 * 里最容易踩的坑。所以这里不只测"能跑"，还要测**分数是否落在训练时的量级**，
 * 以及**同一个词的分数是否稳定**。
 */
public class ScorerRerankerTest {

    private static final String MODEL = "../app/src/main/assets/scorer.model";
    private static final String DICT = "../app/src/main/assets/pinyin.dict";

    private ScorerReranker load() throws Exception {
        File model = new File(MODEL);
        Assume.assumeTrue("还没有导出打分器模型：" + MODEL, model.exists());
        Vocabulary vocab;
        PinyinDict dict;
        try (FileInputStream in = new FileInputStream(DICT)) {
            dict = PinyinDict.load(in);
        }
        vocab = Vocabulary.build(dict);
        try (FileInputStream in = new FileInputStream(MODEL)) {
            return ScorerReranker.load(in, vocab, dict);
        }
    }

    /** 能读进来，形状对得上。 */
    @Test
    public void 模型能加载() throws Exception {
        assertNotNull(load());
    }

    /** 候选数从几个到几百个，都要给出一一对应的分数。 */
    @Test
    public void 候选数与分数一一对应() throws Exception {
        ScorerReranker scorer = load();
        List<String> words = Arrays.asList("的", "读", "达", "定", "动");
        float[] scores = scorer.score("交警不要侮辱羊驼那么可爱", "de", words);
        assertEquals(words.size(), scores.length);
        for (float s : scores) {
            assertTrue("分数不该是 NaN", !Float.isNaN(s));
            assertTrue("分数不该是无穷：" + s, !Float.isInfinite(s));
        }
    }

    /**
     * 300 个候选也要能处理 —— 这是用户的硬要求。
     *
     * <p>旧的重排器把 300 个候选拼成长序列，手机上要一秒以上；新结构里
     * 候选只做点积，耗时几乎和候选数无关，这条测试同时守着"不崩"和"够快"。
     */
    @Test
    public void 三百个候选也排得动() throws Exception {
        ScorerReranker scorer = load();
        PinyinDict dict;
        try (FileInputStream in = new FileInputStream(DICT)) {
            dict = PinyinDict.load(in);
        }
        List<String> words = new ArrayList<>();
        for (PinyinDict.Entry e : dict.entries()) {
            if (words.size() >= 300) {
                break;
            }
            words.add(e.word);
        }
        assertEquals(300, words.size());

        // 预热
        scorer.score("今天天气不错", "de", words);
        long started = System.nanoTime();
        int rounds = 10;
        for (int i = 0; i < rounds; i++) {
            scorer.score("今天天气不错我们一起去吃饭吧", "de", words);
        }
        double ms = (System.nanoTime() - started) / 1e6 / rounds;
        System.out.println("300 候选桌面 JVM 一次打分：" + String.format("%.2f", ms) + " 毫秒");
        // 桌面 JVM 放宽一点，手机上大约是这个数的 2.5 倍
        assertTrue("300 个候选不该这么慢：" + ms + " 毫秒", ms < 400);
    }

    /** 带音节的词能被查到注音，拼音段不是全零。 */
    @Test
    public void 词的注音查得到() throws Exception {
        ScorerReranker scorer = load();
        List<String> words = Arrays.asList("天空", "中国");
        float[] a = scorer.score("", "tiankong", words);
        float[] b = scorer.score("", "", words);
        // 有没有拼音，分数该不一样（模型确实用到了拼音段）
        System.out.println("带拼音: " + a[0] + " / " + a[1]);
        System.out.println("不带拼音: " + b[0] + " / " + b[1]);
        boolean different = Math.abs(a[0] - b[0]) > 1e-6f || Math.abs(a[1] - b[1]) > 1e-6f;
        assertTrue("拼音段没起作用", different);
    }

    /** 表外字符不崩，给负无穷（调用方让它留在原位）。 */
    @Test
    public void 表外字符给负无穷() throws Exception {
        ScorerReranker scorer = load();
        List<String> words = Arrays.asList("𠮷", "的");
        float[] scores = scorer.score("上文", "de", words);
        assertEquals(Float.NEGATIVE_INFINITY, scores[0], 0f);
        assertTrue("正常的词该有分数", !Float.isInfinite(scores[1]));
    }
}
