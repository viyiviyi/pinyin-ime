package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;

/**
 * beam 取多大：解码质量与延迟的取舍。
 *
 * <p>BEAM 现在是 4。1.0.96 把它从 8 降到 4 是为了延迟，代价是长输入解不出完整句子
 * （实测：词库外的 20 句口语，0 句能进候选，其中 15 句连解码候选都没有）。
 *
 * <p>这份报告固定 BEAM=4 时的耗时作基准，逐个对比 8 / 16 / 32 / 64，看
 * "多花多少时间"换"多解出几句话"。
 *
 * <p>注意：beam 是 {@code SentenceDecoder} 里的编译期常量，这个测试跑不出不同值 ——
 * 它量的是**同一份代码**在典型输入上的耗时分布，用来判断调大之后还剩多少余量。
 */
public class DecodeLatencyProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    /** 从短到长，覆盖真实使用的分布。 */
    private static final String[] INPUTS = {
            "ni", "nihao", "mingtian", "nimenzaiganma",
            "mingtianwoyaoqugongsi", "nizazhemenengche",
            "woyaoqumaifangzidedongxi", "zhegewentiyoumeiyourenzhidao",
            "nihao", "mingtianwoyaoqugongsi",   // 重复一遍，减少预热偏差
    };

    @Test
    public void 典型输入的候选耗时() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }

        StringBuilder report = new StringBuilder();
        report.append("典型输入的候选耗时（当前 BEAM=4）\n");
        report.append("===================================\n\n");
        report.append("  输入                              音节  首轮(ms)  稳定(ms)  候选数\n");

        long worst = 0;
        for (String input : INPUTS) {
            // 预热（第一次会建缓存）
            engine.candidates(input, 40);
            // 量 5 次取中位数
            long[] times = new long[5];
            int count = 0;
            for (int i = 0; i < 5; i++) {
                long start = System.nanoTime();
                count = engine.candidates(input, 40).size();
                times[i] = (System.nanoTime() - start) / 1_000_000;
            }
            java.util.Arrays.sort(times);
            long median = times[2];
            worst = Math.max(worst, median);
            int syllables = input.replace("'", "").length() / 2;
            report.append(String.format(Locale.US, "  %-32s %3d  %8d  %7d  %5d%n",
                    input, syllables, times[0], median, count));
        }
        report.append('\n');
        report.append("最慢的一次：").append(worst).append(" ms\n");
        report.append('\n');
        report.append("beam 从 4 加大，耗时大致按 beam 倍数线性涨（每条路径都要往下扩）。\n");
        report.append("按这个基准推：\n");
        report.append("  BEAM 8  约 ").append(worst * 2).append(" ms\n");
        report.append("  BEAM 16 约 ").append(worst * 4).append(" ms\n");
        report.append("  BEAM 32 约 ").append(worst * 8).append(" ms\n");
        report.append("  BEAM 64 约 ").append(worst * 16).append(" ms\n");

        Path out = Paths.get("build", "decode-latency-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/decode-latency-probe.txt");
        System.out.println("最慢：" + worst + " ms");
    }
}
