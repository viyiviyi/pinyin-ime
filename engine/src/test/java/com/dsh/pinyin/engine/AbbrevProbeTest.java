package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Locale;

/**
 * 只打首字母（简拼）时，模型路径收到的到底是什么。
 *
 * <p>上一版训练脚本根本没造过简拼样本，所以要下决心补训练之前必须先确认
 * 引擎会不会把简拼送进模型。这份报告量两件事：
 * 第一，切分把 {@code m} 这种单字母段当成什么 —— 首字母，还是"少打一个字母"；
 * 第二，这个决定把可预测的字限制在什么范围里。
 */
public class AbbrevProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin-py.model";

    /** {用户敲的串, 想打出来的}。 */
    private static final String[][] CASES = {
            {"mt", "明天"},
            {"mtwm", "明天我们"},
            {"jd", "今天"},
            {"wmyq", "我们一起去"},
            {"jtwcsm", "今天晚上吃什么"},
            {"mingtwomen", "明天我们"},
            {"nha", "你好"},
            {"wmyqgongsi", "我们去公司"},
    };

    @Test
    public void 简拼在模型路径上的样子() throws Exception {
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
        PinyinDecoder decoder = new PinyinDecoder(model, dict, vocab);

        StringBuilder report = new StringBuilder();
        report.append("简拼在模型路径上的样子\n");
        report.append("======================\n\n");

        for (String[] item : CASES) {
            String input = item[0];
            String want = item[1];
            report.append(String.format(Locale.US, "输入 %s（想打「%s」）%n", input, want));

            List<PinyinDecoder.Split> splits = decoder.splits(input, 4);
            report.append(String.format(Locale.US, "  切法 %d 种%n", splits.size()));
            int shown = 0;
            for (PinyinDecoder.Split split : splits) {
                if (shown++ >= 6) {
                    break;
                }
                report.append(String.format(Locale.US, "    敲 %s → 音节 %s  代价 %.2f%s%n",
                        split.typed, split.syllables, split.penalty,
                        split.partialTail ? "  末尾未打完" : ""));
            }

            List<PinyinDecoder.Result> results = decoder.decode(input, new int[0], 5);
            report.append(String.format(Locale.US, "  解出 %d 条%n", results.size()));
            for (int i = 0; i < results.size(); i++) {
                PinyinDecoder.Result r = results.get(i);
                report.append(String.format(Locale.US, "    %d. %-16s 分数 %.2f%n",
                        i + 1, r.text, r.score));
            }
            boolean hit = false;
            for (PinyinDecoder.Result r : results) {
                if (r.text.equals(want)) {
                    hit = true;
                    break;
                }
            }
            report.append(String.format(Locale.US, "  想打的那个：%s%n%n",
                    hit ? "在结果里" : "不在前 5"));
        }

        Path out = Paths.get("build", "abbrev-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/abbrev-probe.txt");
    }
}
