package com.dsh.pinyin.engine;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * 多层模型下，上下文滑窗重算到底要多久。
 *
 * <p>这是"从 1 层加到 3 层"这个决定的**唯一实质代价**：1 层时每个 token 的 K/V
 * 只由自己的嵌入决定，丢掉最旧那句不用重算；3 层时第 l 层依赖第 l-1 层混过上文
 * 的输出，删掉开头就必须把剩下的整条链重算。
 *
 * <p>用户给的口径是"每完成一句、超过 3 句才删第一句，起码 15 字才一次"。所以
 * 要量的是**那一次的代价**，不是每敲一个字都付这个钱。两个数都量：
 *
 *   · 追加一个 token —— 最常见的路径，必须是增量，不能随上文变长而变慢
 *   · 滑窗重算整段 —— 每 23~50 字一次，这个数决定打字会不会顿一下
 *
 * <p>用随机初始化的同形状模型测。耗时只跟形状和层数有关，和权重数值无关 ——
 * 所以不需要等训练完。
 */
public class SlideWindowCostTest {

    /** 语料中位 23 字一句、三句约 69 个 token。 */
    private static final int WINDOW = 69;
    /** 一句的长度，滑窗时挪这么多。 */
    private static final int SENTENCE = 23;

    @Test
    public void 追加是增量_滑窗才重算() throws Exception {
        NeuralRanker ranker = new NeuralRanker();
        int tokens = ranker.tokenCount();
        int[] window = new int[WINDOW];
        for (int i = 0; i < WINDOW; i++) {
            // 用一个固定的伪随机序列，保证每次跑同一串
            window[i] = (i * 37 + 11) % (tokens - 2);
        }

        // 预热：第一次前向包含类加载和分支预测的冷启动，不能算进平均值
        for (int round = 0; round < 3; round++) {
            for (int i = 0; i < 5; i++) {
                NeuralRanker.Context warm = ranker.extend(null, window[i]);
                ranker.score(warm, window[i]);
            }
        }

        // ---- ① 铺满一整个窗口（这件事本身每个新句子才做一次）----
        long fillNanos = 0;
        NeuralRanker.Context full = null;
        for (int round = 0; round < 5; round++) {
            long start = System.nanoTime();
            full = ranker.context(window);
            ranker.score(full, 0);
            fillNanos += System.nanoTime() - start;
        }
        long fillMs = fillNanos / 5 / 1_000_000;

        // ---- ② 往后追加一个 token：应当只多算一个位置 ----
        long appendNanos = 0;
        int appendRounds = 30;
        for (int round = 0; round < appendRounds; round++) {
            long start = System.nanoTime();
            NeuralRanker.Context next = ranker.extend(full, round % (tokens - 2));
            ranker.score(next, 0);
            appendNanos += System.nanoTime() - start;
        }
        long appendMicros = appendNanos / appendRounds / 1_000;

        // ---- ③ 滑窗：丢掉最旧那一句，剩下的必须整条重算 ----
        int[] shifted = new int[WINDOW];
        System.arraycopy(window, SENTENCE, shifted, 0, WINDOW - SENTENCE);
        for (int i = WINDOW - SENTENCE; i < WINDOW; i++) {
            shifted[i] = (i * 53 + 7) % (tokens - 2);
        }
        long slideNanos = 0;
        for (int round = 0; round < 5; round++) {
            // 先把链回到原窗口，保证每轮都是"从满窗口滑一次"
            ranker.context(window);
            long start = System.nanoTime();
            NeuralRanker.Context after = ranker.context(shifted);
            ranker.score(after, 0);
            slideNanos += System.nanoTime() - start;
        }
        long slideMs = slideNanos / 5 / 1_000_000;

        StringBuilder sb = new StringBuilder();
        sb.append("多层滑窗的代价（层数 ").append(ModelConfig.LAYERS)
                .append("，窗口 ").append(WINDOW).append(" 个 token）\n");
        sb.append("════════════════════════════════════════\n\n");
        sb.append(String.format("① 铺满整个窗口（新句子进来时一次）   %6d ms%n", fillMs));
        sb.append(String.format("② 往后追加一个 token（每敲一个字）   %6d 微秒%n", appendMicros));
        sb.append(String.format("③ 滑窗重算整条链（每 %d~%d 字一次）   %6d ms%n",
                SENTENCE, SENTENCE * 2, slideMs));
        sb.append('\n');
        sb.append("判据：②必须远小于①，否则说明追加没有走增量、每次都在重算整段。\n");
        sb.append("③是每一次滑窗的绝对代价 —— 用户能接受的上限是 100ms 以内（不卡顿）。\n");

        Files.createDirectories(Paths.get("build"));
        Files.write(Paths.get("build/slide-window-report.txt"),
                sb.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println(sb);

        org.junit.Assert.assertTrue("追加一个 token 应当是微秒级、明显快于铺满整窗：" +
                        appendMicros + " 微秒 vs " + (fillMs * 1000) + " 微秒",
                appendMicros < fillMs * 1000);
    }
}
