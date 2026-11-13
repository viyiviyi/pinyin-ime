package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 模型对"下一个字"的完整预测：给定上文，整张字表里概率最高的 10 个。
 *
 * <p>这和候选排序不是一回事。候选排序只在"拼音允许的那几十个同音字"里比高低，
 * 看不出模型本身懂不懂语义；这里把整张 7000 字的表全打一遍分，取前 10，
 * 一眼就能看出它是不是真的学到了搭配。
 */
public class NextCharProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    /** 能一眼判断对错的上文：正经话、口语、工作语域、中英混排。 */
    private static final String[] CONTEXTS = {
            "今天天气",
            "我们明天早上",
            "他说话很",
            "这道菜太好",
            "我打开电脑准备",
            "请你把文件",
            "这个方案我觉",
            "火车司机在",
            "机班需要填写报",
            "无人值守的机",
            "吃饭了吗你",
            "这也太离谱了",
            "明天见吧老",
            "我们公司下个月",
            "他把手机放在桌",
            "the weather is",
            "我用python写",
    };

    @Test
    public void 模型预测的下一个字() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        PinyinDict dict;
        try (FileInputStream in = new FileInputStream(DICT)) {
            dict = PinyinDict.load(in);
        }
        Vocabulary vocab = Vocabulary.build(dict);
        NeuralRanker ranker;
        try (FileInputStream in = new FileInputStream(MODEL)) {
            ranker = ModelSerializer.load(in, vocab);
        }

        List<String> tokens = vocab.tokens();
        StringBuilder report = new StringBuilder();
        report.append("模型对下一个字的完整预测（整张字表取前 10）\n");
        report.append("==========================================\n\n");

        for (String context : CONTEXTS) {
            int[] ids = vocab.charsOf(context);
            if (ids.length == 0) {
                continue;
            }
            NeuralRanker.Context ctx = ranker.context(ids);
            int n = tokens.size();
            float[] logits = new float[n];
            for (int i = 0; i < n; i++) {
                logits[i] = ranker.score(ctx, i);
            }
            // log-softmax，转成百分比
            float max = Float.NEGATIVE_INFINITY;
            for (float v : logits) {
                if (v > max) {
                    max = v;
                }
            }
            double sum = 0;
            for (float v : logits) {
                sum += Math.exp(v - max);
            }
            Integer[] order = new Integer[n];
            for (int i = 0; i < n; i++) {
                order[i] = i;
            }
            java.util.Arrays.sort(order, (a, b) -> Float.compare(logits[b], logits[a]));

            report.append(String.format(Locale.US, "上文「%s」→%n", context));
            for (int k = 0; k < 10; k++) {
                int id = order[k];
                double p = Math.exp(logits[id] - max) / sum * 100;
                report.append(String.format(Locale.US, "    %2d. %-4s %6.2f%%%n", k + 1,
                        printable(tokens.get(id)), p));
            }
            report.append('\n');
        }

        Path out = Paths.get("build", "next-char-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/next-char-probe.txt");
    }

    private static String printable(String token) {
        if (token == null || token.isEmpty()) {
            return "(空)";
        }
        char c = token.charAt(0);
        if (Character.isWhitespace(c)) {
            return "(空格)";
        }
        return token;
    }
}
