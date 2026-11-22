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
import java.util.ArrayList;
import java.util.List;

/**
 * Java 侧的手写前向必须和 Python 训练那套算出同一个分数。
 *
 * <p>前向里全是循环和 transpose：写错一处不会有异常，只会静静地排错序 ——
 * 排序看起来"有变化"，用户却觉得候选莫名其妙。所以拿 Python 同一份权重的
 * 分数做基准逐条比对。
 *
 * <p>基准由 {@code tools/dict/export_reranker_parity.py} 生成
 * （engine/build/reranker-parity.txt）：五种输入形态各一组，字段用 TAB 隔开。
 * 容差 0.02 是 fp16 权重展开的误差量级；真写错 transpose 时误差是几十。
 */
public class CandidateRerankerParityTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String RERANKER = "../app/src/main/assets/reranker.model";
    private static final String PARITY = "build/reranker-parity.txt";

    @Test
    public void 前向与训练脚本算出的分数一致() throws Exception {
        Assume.assumeTrue("词库还没生成，跳过", new File(DICT).exists());
        Assume.assumeTrue("重排器还没导出，跳过", new File(RERANKER).exists());
        Assume.assumeTrue("先跑 tools/dict/export_reranker_parity.py", new File(PARITY).exists());

        PinyinDict dict;
        try (FileInputStream in = new FileInputStream(DICT)) {
            dict = PinyinDict.load(in);
        }
        Vocabulary vocab = Vocabulary.build(dict);
        CandidateReranker reranker;
        try (FileInputStream in = new FileInputStream(RERANKER)) {
            reranker = CandidateReranker.load(in);
        }

        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(PARITY), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.trim().isEmpty()) {
                    lines.add(line);
                }
            }
        }
        assertTrue("基准文件该有内容", !lines.isEmpty());

        double worst = 0;
        for (String line : lines) {
            String[] parts = line.split("\t");
            assertTrue("每行五个字段（上文\\t拼音\\t候选\\t分数\\t引擎分），实际：" + line,
                    parts.length == 5);
            String context = parts[0];
            String pinyin = parts[1];
            List<String> words = new ArrayList<>();
            for (String word : parts[2].split("\\|")) {
                words.add(word);
            }
            String[] raw = parts[3].split(",");
            assertEquals("候选数与分数数该一致", words.size(), raw.length);

            String[] rawEngine = parts[4].split(",");
            float[] engineScores = new float[rawEngine.length];
            for (int i = 0; i < rawEngine.length; i++) {
                engineScores[i] = Float.parseFloat(rawEngine[i]);
            }
            assertEquals("引擎分数目要与候选一致", words.size(), engineScores.length);
            float[] scores = reranker.score(context, pinyin, words, engineScores);
            assertEquals(words.size(), scores.length);
            for (int i = 0; i < scores.length; i++) {
                float expected = Float.parseFloat(raw[i]);
                worst = Math.max(worst, Math.abs(scores[i] - expected));
                assertEquals("第 " + i + " 个候选（" + parts[2].split("\\|")[i] + "）",
                        expected, scores[i], 0.02f);
            }
        }
        System.out.println("重排器最大误差 " + worst);
    }
}
