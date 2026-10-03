package com.dsh.pinyin.engine;

import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 一次输入的耗时：不同长度各要多久，拐点在哪。
 *
 * 用户报"连拼到五个字以后越来越卡"，所以要量的是**长度 → 耗时**这条曲线，
 * 而且要在同一台机器上一条曲线量到底 —— 分开看单点没有意义，只有曲线能说明
 * 是线性增长还是指数增长。
 *
 * 每一档先热身若干次（JIT 需要它），再取若干次的中位数。中位数而不是平均值：
 * 偶发的 GC 会把平均值拉得很难看，而输入法关心的是"通常要等多久"。
 *
 * 这里量的是 JVM 上的引擎耗时，和手机上不完全一样（手机 CPU 更慢、还有
 * ART 与 GC 的差别），但**趋势**是一致的，拐点不会被平台换掉。报告里同时给出
 * 候选数，因为耗时和候选数强相关。
 */
public class InputLatencyTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    /** 每个输入热身多少次。 */
    private static final int WARMUP = 5;
    /** 正式量多少次。 */
    private static final int ROUNDS = 15;

    /**
     * 逐字变长的输入：每个都是"再多打一个字"。
     *
     * 用同一个句子的前缀而不是随便换句子，这样增长只来自长度这个变量
     * （不同音节的候选数差很多，混在一起看不出趋势）。
     */
    private static final String[] BY_LENGTH = {
            "wo",
            "women",
            "womende",
            "womendejia",
            "womendejiaxiang",
            "womendejiaxiangzai",
            "womendejiaxiangzainali",
            "womendejiaxiangzainalima",
    };

    /** 首字母串：每个字母一段，切分爆炸最厉害的一类。 */
    private static final String[] INITIALS = {
            "n", "nh", "nhx", "nhxd", "nhxdd", "nhxddx", "nhxddxz", "nhxddxzj",
    };

    @Test
    public void 逐字长度耗时报告() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", new File(DICT).exists());
        Assume.assumeTrue("模型还没生成，跳过", new File(MODEL).exists());

        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }

        StringBuilder report = new StringBuilder();
        report.append("一次输入的耗时\n");
        report.append("==============\n\n");
        report.append("JVM 上跑引擎（词库 + 模型都加载好），每档热身 ").append(WARMUP)
                .append(" 次取 ").append(ROUNDS).append(" 次中位数。\n");
        report.append("手机 CPU 更慢，绝对数字不能照搬，但**增长趋势和拐点**一致。\n\n");

        report.append("逐字加长（音节切分唯一的输入）：\n");
        report.append(String.format(Locale.US, "  %-30s %10s %10s %8s%n",
                "输入", "中位耗时", "候选数", "每个音节"));
        for (String input : BY_LENGTH) {
            Sample sample = measure(engine, input);
            report.append(String.format(Locale.US, "  %-30s %7.1f ms %10d %8.1f ms%n",
                    input, sample.millis, sample.candidates,
                    sample.millis / Math.max(1, syllablesOf(input))));
        }
        report.append('\n');

        report.append("首字母串（每个字母都要穷举切法）：\n");
        report.append(String.format(Locale.US, "  %-30s %10s %10s %8s%n",
                "输入", "中位耗时", "候选数", "每个字母"));
        for (String input : INITIALS) {
            Sample sample = measure(engine, input);
            report.append(String.format(Locale.US, "  %-30s %7.1f ms %10d %8.1f ms%n",
                    input, sample.millis, sample.candidates,
                    sample.millis / Math.max(1, input.length())));
        }
        report.append('\n');

        Path out = Paths.get("build", "input-latency-report.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 输入耗时报告见 engine/build/input-latency-report.txt");

        Sample shortest = measure(engine, BY_LENGTH[0]);
        Sample longest = measure(engine, BY_LENGTH[BY_LENGTH.length - 1]);
        System.out.println(String.format(Locale.US,
                "  最短 %s %.1f ms，最长 %s %.1f ms", BY_LENGTH[0], shortest.millis,
                BY_LENGTH[BY_LENGTH.length - 1], longest.millis));

        // 只钉"引擎没坏掉"：任何输入都得有候选、都得在合理时间内算完。
        // 具体毫秒数不钉 —— 那会因为机器不同而变红。
        assertTrue("长输入一个候选都没有", longest.candidates > 0);
        assertTrue("长输入算得太久，八成有失控的循环：" + longest.millis + " ms",
                longest.millis < 5000);
    }

    /** 一个输入的测量结果。 */
    private static final class Sample {
        double millis;
        int candidates;
    }

    /** 各阶段的名字，和 ImeEngine.phaseNanos 的下标一一对应。 */
    private static final String[] PHASES = {
            "音节切分", "全拼查词", "音节树匹配", "组合（接龙）", "字格解码", "打分（含模型）", "排序与截断",
            "组合-扩展链", "组合-剪枝",
    };

    /**
     * 把一次输入的耗时拆到各阶段上，看拐点出在哪一段。
     *
     * 这是修性能的依据：不拆开就只知道"慢了"，拆开才知道该动谁。跑的时候
     * 打开引擎自己的分阶段计时（关着时它只是一个布尔判断）。
     */
    @Test
    public void 阶段分解报告() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", new File(DICT).exists());
        Assume.assumeTrue("模型还没生成，跳过", new File(MODEL).exists());

        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }

        StringBuilder report = new StringBuilder();
        report.append("一次输入的耗时分解\n");
        report.append("==================\n\n");
        report.append("每档热身 ").append(WARMUP).append(" 次后，正式跑 ").append(ROUNDS)
                .append(" 次，取每次的平均值（单位 ms）。\n\n");
        report.append(String.format(Locale.US, "  %-26s", "输入"));
        for (String phase : PHASES) {
            report.append(String.format(Locale.US, "%12s", phase));
        }
        report.append(String.format(Locale.US, "%12s%n", "合计"));

        List<String> inputs = new ArrayList<>();
        inputs.addAll(Arrays.asList(BY_LENGTH));
        inputs.add("nhxddxzj");

        for (String input : inputs) {
            for (int i = 0; i < WARMUP; i++) {
                engine.candidates(input, 200);
            }
            engine.setProfiling(true);
            for (int i = 0; i < ROUNDS; i++) {
                engine.decoder().invalidate();
                engine.candidates(input, 200);
            }
            engine.setProfiling(false);
            long[] nanos = engine.phaseNanos.clone();
            report.append(String.format(Locale.US, "  %-26s", input));
            double total = 0;
            for (long value : nanos) {
                double ms = value / 1e6 / ROUNDS;
                total += ms;
                report.append(String.format(Locale.US, "%12.2f", ms));
            }
            report.append(String.format(Locale.US, "%12.2f%n", total));
        }

        Path out = Paths.get("build", "phase-profile-report.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 耗时分解报告见 engine/build/phase-profile-report.txt");
    }

    private Sample measure(ImeEngine engine, String input) {
        for (int i = 0; i < WARMUP; i++) {
            engine.candidates(input, 200);
        }
        long[] timings = new long[ROUNDS];
        int candidates = 0;
        for (int i = 0; i < ROUNDS; i++) {
            // 解码器只缓存"最后一个输入"。用户每按一个键输入串就变了，所以真实
            // 使用中它**每次都重算**。基准里连着量同一个串会一路命中缓存，量出来的
            // 是"刷新界面"的耗时，不是"按下一个键"的耗时 —— 必须先作废缓存。
            engine.decoder().invalidate();
            long start = System.nanoTime();
            candidates = engine.candidates(input, 200).size();
            timings[i] = System.nanoTime() - start;
        }
        Arrays.sort(timings);
        Sample sample = new Sample();
        sample.millis = timings[ROUNDS / 2] / 1e6;
        sample.candidates = candidates;
        return sample;
    }

    /** 拼音串里大概有几个音节 —— 只为把耗时摊到"每个音节"上，看量级。 */
    private static int syllablesOf(String input) {
        return Math.max(1, (int) Math.round(input.length() / 2.5));
    }
}
