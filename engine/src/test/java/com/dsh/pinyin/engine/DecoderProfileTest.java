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
 * 字格解码内部的耗时分布：模型前向调了多少次、花了多久。
 *
 * 起因是长输入卡顿（八音节 100ms 上下），而候选生成各阶段里"字格解码"一个人
 * 就占了九成。这个类把它再往下拆一层：解码的搜索是"每个位置 × 每条 beam 路径
 * 各算一次隐层"，所以要回答的是这两个乘数各是多少、历史有多少重复。
 *
 * 只产出报告，不断言具体数字。
 */
public class DecoderProfileTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    private static final String[] INPUTS = {
            "wo", "women", "womendejia", "womendejiaxiang",
            "womendejiaxiangzainalima", "nhxddxzj", "wysdshzge",
    };

    @Test
    public void 解码内部耗时报告() throws Exception {
        Assume.assumeTrue("词库还没生成，跳过", new File(DICT).exists());
        Assume.assumeTrue("模型还没生成，跳过", new File(MODEL).exists());

        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }

        StringBuilder report = new StringBuilder();
        report.append("字格解码内部耗时\n");
        report.append("================\n\n");
        report.append("每个输入跑一次完整解码。解码的搜索成本有个看不见的乘数：\n");
        report.append("「路径数 × 候选 token 数 × 448 维点积」。路径之间大量共享历史，\n");
        report.append("共享得越多，缓存能挡下的前向和打分就越多 —— 这张表就是量这个的。\n");
        report.append("「路径数」是 beam 里被逐条看过的路径总数，前向/打分次数是真正算了的。\n\n");
        report.append(String.format(Locale.US, "  %-28s %8s %8s %8s %11s %8s %11s %10s%n",
                "输入", "路径数", "前向", "打分", "前向耗时", "缓存挡住", "打分耗时", "解码总耗时"));

        for (String input : INPUTS) {
            engine.decoder().invalidate();
            NeuralRanker.debugTiming = true;
            NeuralRanker.debugContextCalls = 0;
            NeuralRanker.debugContextNanos = 0;
            SentenceDecoder.debugTiming = true;
            SentenceDecoder.debugPathVisits = 0;
            SentenceDecoder.debugScoreCalls = 0;
            SentenceDecoder.debugScoreNanos = 0;
            SentenceDecoder.debugScoreHits = 0;
            long start = System.nanoTime();
            engine.decoder().decode(input, null, 16);
            long decodeNanos = System.nanoTime() - start;
            NeuralRanker.debugTiming = false;
            SentenceDecoder.debugTiming = false;

            report.append(String.format(Locale.US,
                    "  %-28s %8d %8d %8d %8.2f ms %8d %8.2f ms %7.2f ms%n",
                    input, SentenceDecoder.debugPathVisits,
                    NeuralRanker.debugContextCalls, SentenceDecoder.debugScoreCalls,
                    NeuralRanker.debugContextNanos / 1e6,
                    SentenceDecoder.debugScoreHits,
                    SentenceDecoder.debugScoreNanos / 1e6, decodeNanos / 1e6));
        }

        Path out = Paths.get("build", "decoder-profile-report.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 解码内部耗时报告见 engine/build/decoder-profile-report.txt");
    }
}
