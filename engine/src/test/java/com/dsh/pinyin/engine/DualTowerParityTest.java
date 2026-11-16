package com.dsh.pinyin.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * 双塔结构在训练脚本和 Java 推理端必须算得一模一样。
 *
 * <p>这一条不分先后：结构改完之后，训练脚本和推理端任何一处对不上（权重布局、
 * RoPE 的起点、交叉注意力拿谁当 key/value、空的还是紧凑的序列），训出来的模型
 * 在手机上就是错的，而且从 loss 上看不出来。所以必须拿同一份权重、同一串输入
 * 各算一遍 logits，逐个数字比。
 *
 * <p>两边的输入通过 {@code tools/dict/pretrain_pinyin.py --dump-logits} 约定：
 * 上文「今天天气」，音节 ming、tian。Python 落盘 {@code build/py-logits.txt}，
 * 这里读同一个模型文件算一遍来比。
 *
 * <p>模型或对照文件不存在时跳过，不让常规全量测试依赖临时产物。
 */
public class DualTowerParityTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../tools-cache/_smoke12.model";
    private static final String PY_LOGITS = "build/py-logits.txt";
    private static final String CONTEXT = "今天天气";
    private static final String[] SYLLABLES = {"ming", "tian"};

    @Test
    public void 训练脚本与推理端的logits一致() throws Exception {
        Assume.assumeTrue("没有双塔模型，跳过", new File(MODEL).exists());
        Assume.assumeTrue("没有 Python 侧对照，跳过", new File(PY_LOGITS).exists());

        PinyinDict dict;
        try (FileInputStream in = new FileInputStream(DICT)) {
            dict = PinyinDict.load(in);
        }
        Vocabulary vocab = Vocabulary.build(dict);
        PinyinModel model;
        try (FileInputStream in = new FileInputStream(MODEL)) {
            model = PinyinModel.load(in);
        }

        int[] context = vocab.charsOf(CONTEXT);
        int[][] syllableIds = new int[SYLLABLES.length][];
        for (int i = 0; i < SYLLABLES.length; i++) {
            syllableIds[i] = vocab.charsOf(SYLLABLES[i]);
        }
        float[][] java = model.forward(context, syllableIds);

        double maxDiff = 0;
        int worstRow = -1;
        int worstCol = -1;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(PY_LOGITS), StandardCharsets.UTF_8))) {
            String line;
            int row = 0;
            while ((line = reader.readLine()) != null) {
                String[] parts = line.trim().split("\\s+");
                assertEquals("每行应当是 7000 个分量", ModelConfig.CHARS, parts.length);
                for (int col = 0; col < parts.length; col++) {
                    float py = Float.parseFloat(parts[col]);
                    double diff = Math.abs(py - java[row][col]);
                    if (diff > maxDiff) {
                        maxDiff = diff;
                        worstRow = row;
                        worstCol = col;
                    }
                }
                row += 1;
            }
            assertEquals("行数应当等于音节数", SYLLABLES.length, row);
        }

        assertTrue(String.format(
                        "训练脚本和推理端算出来的 logits 对不上，最大差 %.6f（音节 %d 的字 %d）",
                        maxDiff, worstRow, worstCol),
                maxDiff < 1e-3);
    }
}
