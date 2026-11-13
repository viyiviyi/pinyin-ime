package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 带手误的切分：`woomen` 要切成 woo→wo + men，而不是 wo + o + men。
 *
 * <p>这条守的是"切得开不等于切得对"。纯合法音节表下 `woomen` 完全能切开
 * （o 本身是合法音节），但那样解出来是「我我们」。容错切分要能给出"多一个
 * 字母"的解释，并且把它排在前面。
 */
public class PinyinSplitTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../tools-cache/pinyin-py2.model";

    private static PinyinDecoder decoder() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        PinyinDict dict;
        try (FileInputStream in = new FileInputStream(DICT)) {
            dict = PinyinDict.load(in);
        }
        Vocabulary vocab = Vocabulary.build(dict);
        PinyinModel model;
        try (FileInputStream in = new FileInputStream(MODEL)) {
            model = PinyinModel.load(in);
        }
        return new PinyinDecoder(model, dict, vocab);
    }

    @Test
    public void 多打的重复字母切回正确音节() throws Exception {
        PinyinDecoder decoder = decoder();
        // woomen：wo + 多一个 o + men。模型要给出「我们」而不是「我我们」。
        String top = decoder.decode("woomen", new int[0], 3).get(0).text;
        assertEquals("多打一个 o 之后应该解出「我们」", "我们", top);

        // keeyi：ke + 多一个 e + yi
        assertEquals("多打一个 e 之后应该解出「可以」", "可以",
                decoder.decode("keeyi", new int[0], 3).get(0).text);

        // 对照：一有手误就乱套是不行的，最常见的两字输入必须还是原来那个
        assertEquals("你好不该被容错搅乱", "你好",
                decoder.decode("nihao", new int[0], 3).get(0).text);

        // 真歧义（dian+ge 两个字 / di+an+ge 三个字）只要求切分两种都给出来，
        // 选哪个交给模型 —— 那是语义问题，不是切分规则能定的。
        boolean sawDianGe = false;
        for (PinyinDecoder.Split split : decoder.splits("diange", 4)) {
            if (split.syllables.size() == 2 && "dian".equals(split.syllables.get(0))
                    && "ge".equals(split.syllables.get(1))) {
                sawDianGe = true;
            }
        }
        assertTrue("diange 的切法里该有 dian + ge", sawDianGe);
    }

    @Test
    public void 长句里后面的拼音帮前面纠错() throws Exception {
        PinyinDecoder decoder = decoder();
        // qy 是 qu 敲错了一个键（u 敲成 y），只有靠后面的 gongsi 才能定下「去」
        String top = decoder.decode("mingtianwoyaoqygongsi", new int[0], 3).get(0).text;
        assertTrue("长句里带一处手误也要解出整句，实际：" + top,
                top.startsWith("明天我要") && top.endsWith("公司"));
    }

    @Test
    public void 半截拼音也能出候选() throws Exception {
        PinyinDecoder decoder = decoder();
        // 末音节打一半就停下来（训练时专门用 truncate 学过这种输入）
        assertTrue("ji 应该能出以 ji 开头的字",
                !decoder.decode("ji", new int[0], 3).isEmpty());
        assertTrue("jintianwan 这种半截也要有候选",
                !decoder.decode("jintianwan", new int[0], 3).isEmpty());
    }
}
