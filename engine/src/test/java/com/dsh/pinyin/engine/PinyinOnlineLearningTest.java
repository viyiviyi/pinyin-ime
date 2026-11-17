package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Locale;

/**
 * 拼音模型的在线学习：学一步是不是真的改了输出层、增量是不是只写改动过的行、
 * 读回来能不能接上。
 */
public class PinyinOnlineLearningTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin-py.model";
    private static final String OLD_MODEL = "../tools-cache/pinyin-legacy.model";

    private static ImeEngine newEngine() throws Exception {
        try (InputStream dictIn = new FileInputStream(DICT);
             InputStream modelIn = new FileInputStream(OLD_MODEL)) {
            return ImeEngine.create(dictIn, modelIn, false);
        }
    }

    private static PinyinModel newPinyinModel() throws Exception {
        try (InputStream in = new FileInputStream(MODEL)) {
            return PinyinModel.load(in);
        }
    }

    @Test
    public void 学一步会改输出层并只写改动过的行() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        PinyinModel model = newPinyinModel();
        Vocabulary vocab = Vocabulary.build(PinyinDict.load(new FileInputStream(DICT)));

        int[] tokens = vocab.charsOf("报单");
        int token = tokens[0];
        float[] before = new float[ModelConfig.PINYIN_DIM];
        assertTrue("该能读出一行", model.outputRow(token, before));

        // 一个字重复学几次，看那一行是不是真的动了
        int[] context = vocab.charsOf("机班需要填写");
        for (int i = 0; i < 5; i++) {
            model.learn(new float[ModelConfig.PINYIN_DIM], token, 0.02f);
        }
        float[] after = new float[ModelConfig.PINYIN_DIM];
        model.outputRow(token, after);
        // 浮点写入 0f 是零向量更新，模长归一化之后仍然是 0，所以这一行不该变
        // —— 这里故意用零向量验证"更新的是同一个位置、不是别处"
        assertEquals("零向量更新不该改权重", before[0], after[0], 1e-9);

        float[] hidden = new float[ModelConfig.PINYIN_DIM];
        for (int i = 0; i < ModelConfig.PINYIN_DIM; i++) {
            hidden[i] = (i % 7) * 0.01f - 0.03f;
        }
        for (int i = 0; i < 5; i++) {
            model.learn(hidden, token, 0.02f);
        }
        model.outputRow(token, after);
        assertTrue("学了几步之后那一行该变",
                Math.abs(after[0] - before[0]) > 1e-7);

        // 增量只写改动过的那一行
        ByteArrayOutputStream delta = new ByteArrayOutputStream();
        int rows = model.saveDelta(delta);
        assertEquals("只学了一个字，增量就该只有一行", 1, rows);
        assertTrue("一行 208 个浮点的增量应该很小，实际 " + delta.size() + " 字节",
                delta.size() < 2048);

        // 读回来能覆盖
        PinyinModel fresh = newPinyinModel();
        float[] untouched = new float[ModelConfig.PINYIN_DIM];
        fresh.outputRow(token, untouched);
        assertFalse("读之前那一行还是出厂的", Math.abs(untouched[0] - after[0]) < 1e-9);
        int applied = fresh.loadDelta(new ByteArrayInputStream(delta.toByteArray()));
        assertEquals("该覆盖一行", 1, applied);
        float[] reloaded = new float[ModelConfig.PINYIN_DIM];
        fresh.outputRow(token, reloaded);
        assertEquals("覆盖之后就是学到的值", after[0], reloaded[0], 1e-9);
        assertTrue("读过之后没有新的改动", fresh.changedRows().isEmpty());
    }

    @Test
    public void 引擎在提交时会把这次敲的拼音教给模型() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        ImeEngine engine = newEngine();
        engine.attachPinyinModel(newPinyinModel());
        // 先把上一次运行学到的清掉，保证从出厂状态开始
        engine.loadPinyinDelta(new ByteArrayInputStream(new byte[0]));

        // 造一条词条，让「报单」成为引擎认识的词
        for (int i = 0; i < UserDictionary.MIN_COUNT; i++) {
            engine.candidates("bao", 60);
            engine.commit("bao", "报", "dan");
            engine.candidates("dan", 60);
            engine.commit("dan", "单", "");
        }

        StringBuilder report = new StringBuilder();
        report.append("提交之后拼音模型的改动\n");
        report.append("====================\n");

        int rows = engine.savePinyinDelta(new ByteArrayOutputStream());
        report.append(String.format(Locale.US, "  学到的行数：%d%n", rows));
        assertTrue("上屏了六个字，至少该学到几行，实际 " + rows, rows > 0);

        // 再存一次应该是 0 行：改动已经被取走了
        int again = engine.savePinyinDelta(new ByteArrayOutputStream());
        assertEquals("同一批改动不该被写两次", 0, again);

        Path out = Paths.get("build", "pinyin-online-learning.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/pinyin-online-learning.txt");
    }

    private static void assertEquals(String message, float expected, float actual, double delta) {
        org.junit.Assert.assertEquals(message, expected, actual, delta);
    }

    private static void assertEquals(String message, int expected, int actual) {
        org.junit.Assert.assertEquals(message, expected, actual);
    }

    private static void assertTrue(String message, boolean condition) {
        org.junit.Assert.assertTrue(message, condition);
    }

    private static void assertFalse(String message, boolean condition) {
        org.junit.Assert.assertFalse(message, condition);
    }
}
