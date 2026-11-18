package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.Locale;

/** 打错的时候也要学：多敲一个字母、少敲一个，都该被对齐上。 */
public class PinyinLearnAlignmentTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String PY_MODEL = "../app/src/main/assets/pinyin-py.model";
    private static final String OLD_MODEL = "../tools-cache/pinyin-legacy.model";

    private static ImeEngine newEngine() throws Exception {
        // 拼音模型已经随包拿掉（只留字格那条路），这个类测的是它的在线学习，
        // 没有模型就跳过 —— 不是失败。
        Assume.assumeTrue("拼音模型已移除，跳过", new File(PY_MODEL).exists());
        try (InputStream dictIn = new FileInputStream(DICT);
             InputStream modelIn = new FileInputStream(OLD_MODEL)) {
            ImeEngine engine = ImeEngine.create(dictIn, modelIn, false);
            try (InputStream pyIn = new FileInputStream(PY_MODEL)) {
                engine.attachPinyinModel(PinyinModel.load(pyIn));
            }
            return engine;
        }
    }

    @Test
    public void 多敲少敲一个字母都能学会() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(PY_MODEL).exists());

        // 多敲一个 o：woomen → 我们
        ImeEngine engine = newEngine();
        int typedExact = engine.pinyinDecoderForTest()
                .learn("women", new int[]{}, new int[]{}, 0f);
        assertEquals("空 token 不该学", 0, typedExact);

        int learned = learn(engine, "woomen", "我们");
        assertEquals("多敲一个字母也要学（woomen）", 2, learned);

        // 少敲一个字母：womn → 我们
        assertEquals("少敲一个字母也要学（womn）", 2, learn(engine, "womn", "我们"));

        // 完全对不上：长度差太多
        assertEquals("差两个字母就不认（对齐不了）", 0, learn(engine, "wm", "我们"));
        assertEquals("换成完全不相干的串也不认", 0,
                learn(engine, "zhegeshi", "我们"));
    }

    @Test
    public void 学到的增量落盘后能读回来() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        ImeEngine engine = newEngine();
        learn(engine, "woomen", "我们");

        ByteArrayOutputStream delta = new ByteArrayOutputStream();
        int rows = engine.savePinyinDelta(delta);
        assertTrue("该学到东西，实际 " + rows + " 行", rows > 0);
        assertTrue("增量该很小，实际 " + delta.size() + " 字节", delta.size() < 4096);

        int again = engine.savePinyinDelta(new ByteArrayOutputStream());
        assertEquals("同一批改动不该写第二次", 0, again);

        // 换一个引擎，读回来
        ImeEngine other = newEngine();
        int applied = other.loadPinyinDelta(new ByteArrayInputStream(delta.toByteArray()));
        assertEquals("该覆盖 " + rows + " 行", rows, applied);
        assertTrue("读回来之后没有新改动", other.pinyinModel().changedRows().isEmpty());
    }

    private static int learn(ImeEngine engine, String typed, String word) {
        int[] tokens = engine.vocabulary().charsOf(word);
        return engine.pinyinDecoderForTest().learn(typed, tokens, new int[0],
                PinyinDecoder.LEARN_RATE);
    }

    private static void assertEquals(String message, int expected, int actual) {
        org.junit.Assert.assertEquals(message, expected, actual);
    }

    private static void assertTrue(String message, boolean condition) {
        org.junit.Assert.assertTrue(message, condition);
    }
}
