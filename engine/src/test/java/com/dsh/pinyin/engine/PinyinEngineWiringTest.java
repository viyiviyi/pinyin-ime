package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 挂上带拼音的模型之后，**用户真正看到的候选**里要能出对。
 *
 * <p>这里走的是一条完整的候选计算：拼音树、组合、带拼音的解码、排序。
 * 前面几条测试验的是解码器本身，这条验的是它接进引擎之后还成立 ——
 * 候选被准入规则砍掉、被词频压到最后，都是真实会发生的。
 */
public class PinyinEngineWiringTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin-py.model";

    private static ImeEngine engine() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        ImeEngine engine;
        try (FileInputStream in = new FileInputStream(DICT)) {
            engine = ImeEngine.create(in, null, false);
        }
        try (FileInputStream in = new FileInputStream(MODEL)) {
            engine.attachPinyinModel(PinyinModel.load(in));
        }
        return engine;
    }

    private static int rankOf(List<ImeEngine.Candidate> list, String word) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).word.equals(word)) {
                return i;
            }
        }
        return -1;
    }

    @Test
    public void 打错的输入在候选里排第一() throws Exception {
        ImeEngine engine = engine();
        assertEquals("woomen 应该第一位就是「我们」", 0, rankOf(engine.candidates("woomen", 60), "我们"));
        assertEquals("keeyi 应该第一位就是「可以」", 0, rankOf(engine.candidates("keeyi", 60), "可以"));
        assertEquals("niimen 应该第一位就是「你们」", 0, rankOf(engine.candidates("niimen", 60), "你们"));
    }

    @Test
    public void 长句带错也能整句排前面() throws Exception {
        ImeEngine engine = engine();
        int rank = rankOf(engine.candidates("mingtianwoyaoqygongsi", 60), "明天我要去公司");
        assertTrue("长句里 qu 敲成 qy，整句该进候选前三，实际第 " + (rank + 1), rank >= 0 && rank < 3);
    }

    @Test
    public void 正常输入不受影响() throws Exception {
        ImeEngine engine = engine();
        assertEquals("nihao 第一位仍是「你好」", 0, rankOf(engine.candidates("nihao", 60), "你好"));
        assertEquals("zhongguo 第一位仍是「中国」", 0, rankOf(engine.candidates("zhongguo", 60), "中国"));
    }
}
