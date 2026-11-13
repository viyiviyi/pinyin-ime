package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Locale;

/**
 * 在线学习要花多少资源：一步更新的耗时、一次落盘的数据量、常驻内存。
 *
 * <p>实测量，不估算。落盘用内存流（不落盘），因为要量的是"序列化这 3.4M 个
 * 浮点要多久、多少字节"，磁盘写入速度是另一回事，单独说明。
 */
public class OnlineLearningCostTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    @Test
    public void 在线学习的资源开销() throws Exception {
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
        report.append("在线学习的资源开销（实测）\n");
        report.append("=========================\n\n");

        // ---- 1. 常驻内存 ----
        long params = ModelConfig.paramCount();
        long weightsBytes = params * 4;
        report.append("一、常驻内存\n");
        report.append(String.format(Locale.US, "  参数量 %,d 个%n", params));
        report.append(String.format(Locale.US, "  权重本身 %,d 字节（%.1f MB）%n",
                weightsBytes, weightsBytes / 1048576.0));
        report.append(String.format(Locale.US, "  模型文件 %,d 字节（%.1f MB）%n",
                new File(MODEL).length(), new File(MODEL).length() / 1048576.0));

        // ---- 2. 一步更新 ----
        NeuralRanker.Context ctx = ranker.context(vocab.charsOf("今天天气"));
        int token = vocab.idOf("不");
        int warmup = 2000;
        for (int i = 0; i < warmup; i++) {
            ranker.learn(ctx, token, null, 0.05f);
        }
        int rounds = 20000;
        long started = System.nanoTime();
        for (int i = 0; i < rounds; i++) {
            ranker.learn(ctx, token, null, 0.05f);
        }
        long elapsed = System.nanoTime() - started;
        report.append("\n二、一步更新（改输出矩阵里的一行，");
        report.append(ModelConfig.DIM).append(" 个浮点）\n");
        report.append(String.format(Locale.US, "  %,d 次用时 %.1f ms，单次 %.3f 微秒%n",
                rounds, elapsed / 1e6, elapsed / 1e3 / rounds));

        // 一个字一个词：上屏一个两字词就是两步
        report.append(String.format(Locale.US,
                "  上屏一个两字词 = 2 步 ≈ %.2f 微秒%n", elapsed / 1e3 / rounds * 2));

        // ---- 3. 落盘 ----
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(20 << 20);
        int saveRounds = 3;
        started = System.nanoTime();
        for (int i = 0; i < saveRounds; i++) {
            buffer.reset();
            ModelSerializer.save(ranker, vocab, buffer);
        }
        long saveElapsed = System.nanoTime() - started;
        report.append("\n三、落盘（整份模型序列化）\n");
        report.append(String.format(Locale.US, "  单次序列化 %.2f ms，输出 %,d 字节（%.1f MB）%n",
                saveElapsed / 1e6 / saveRounds, buffer.size(), buffer.size() / 1048576.0));

        // ---- 4. 一次上屏真正变动的字节 ----
        int rowBytes = ModelConfig.DIM * 4;
        report.append(String.format(Locale.US,
                "%n四、一次学习真正改动的内容%n  输出矩阵里的一行 = %,d 个浮点 = %,d 字节%n",
                ModelConfig.DIM, rowBytes));
        report.append(String.format(Locale.US,
                "  但它存不下来一行 —— 模型文件是一个整体，落盘只能整份重写%n"));

        // ---- 5. 上下文缓存 ----
        report.append("\n五、上下文\n");
        report.append("  最多回看 ").append(ModelConfig.MAX_SENTENCES).append(" 句，");
        report.append("每个 token 每层各存一份 K 和 V：\n");
        long perToken = (long) ModelConfig.LAYERS * 2 * ModelConfig.DIM * 4;
        report.append(String.format(Locale.US,
                "    每个 token 约 %,d 字节；400 字的上下文约 %,d 字节（%.1f MB）%n",
                perToken, perToken * 400, perToken * 400 / 1048576.0));

        Path out = Paths.get("build", "online-learning-cost.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/online-learning-cost.txt");
    }
}
