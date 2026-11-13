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

/** 纯 Java 前向有多快：接一个 token、给整张表打分、跑一次完整解码。 */
public class JavaForwardSpeedTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    @Test
    public void 纯Java前向的速度() throws Exception {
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

        StringBuilder report = new StringBuilder();
        report.append("纯 Java 前向的实测速度（桌面 JVM，不是手机）\n");
        report.append("==========================================\n\n");
        report.append(String.format(Locale.US, "形状：%d 层，d=%d，%d 头，前馈 %d，字表 %d%n",
                ModelConfig.LAYERS, ModelConfig.DIM, ModelConfig.HEADS,
                ModelConfig.FFN, ModelConfig.CHARS));

        // ---- 1. 一次真实的前向 ----
        //
        // 两个坑都在这里：
        //   · extend 是**惰性**的，只挂一个指针，K/V 要等到打分的 moment 才沿链算；
        //   · 链按 (父节点, token) 复用，反复 extend 同一个会命中缓存。
        // 所以要量真算力，得每次用一个没出现过的上文，再打一次分。
        String baseText = "今天天气不错我们出去走走吧明天再";
        int rounds = 300;
        for (int warm = 0; warm < 50; warm++) {
            ranker.score(ranker.context(vocab.charsOf(baseText + "啊")), 0);
        }
        long started = System.nanoTime();
        float sink = 0f;
        for (int i = 0; i < rounds; i++) {
            // 每次换一个字，保证链是新的，走完整的一遍前向
            String text = baseText + (char) ('一' + (i % 500));
            int[] ids = vocab.charsOf(text);
            NeuralRanker.Context c = ranker.context(ids);
            sink += ranker.score(c, 0);
        }
        long forwardNanos = System.nanoTime() - started;
        report.append(String.format(Locale.US,
                "%n一段 %d 字的上文 + 打一次分（完整前向）  %.2f 毫秒%n",
                baseText.length() + 1, forwardNanos / 1e6 / rounds));
        report.append(String.format(Locale.US,
                "  折算到每个字约 %.2f 微秒（每次输入都要重算一遍上文）%n",
                forwardNanos / 1e3 / rounds / (baseText.length() + 1)));
        if (sink == 12345f) {
            report.append("");
        }

        // ---- 2. 给整张字表打分 ----
        // ensureOutput 只算一次，之后再打分就是纯点积
        int token = vocab.idOf("吧");
        NeuralRanker.Context ctx = ranker.context(vocab.charsOf(baseText));
        ranker.score(ctx, token);
        int scores = 3000;
        started = System.nanoTime();
        for (int i = 0; i < scores; i++) {
            ranker.score(ctx, i % ModelConfig.CHARS);
        }
        long scoreNanos = System.nanoTime() - started;
        report.append(String.format(Locale.US,
                "给一个字打分（点积 d=208）      %.2f 微秒%n", scoreNanos / 1e3 / scores));
        report.append(String.format(Locale.US,
                "整张 %d 字的表全打一遍约        %.2f 毫秒%n",
                ModelConfig.CHARS, scoreNanos / 1e6 / scores * ModelConfig.CHARS));

        // ---- 3. 完整解码 ----
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }
        String[] inputs = {"nihao", "jintian", "mingtianwoyaoqugongsi", "wrzs", "bd"};
        report.append("\n完整候选计算（含解码、打分、精排）：\n");
        for (String input : inputs) {
            engine.candidates(input, 60);
            int n = 30;
            started = System.nanoTime();
            for (int i = 0; i < n; i++) {
                engine.candidates(input, 60);
            }
            long each = System.nanoTime() - started;
            report.append(String.format(Locale.US, "  %-24s %6.2f 毫秒%n",
                    input, each / 1e6 / n));
        }

        Path out = Paths.get("build", "java-forward-speed.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/java-forward-speed.txt");
    }
}
