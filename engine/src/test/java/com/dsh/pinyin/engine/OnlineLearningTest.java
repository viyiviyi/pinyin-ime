package com.dsh.pinyin.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;

/**
 * 在线学习：模型能不能从"用户上屏了什么"里学。
 *
 * 1.0.78 换成注意力模型时把在线训练整个砍了 —— 当时嵌入和输出**绑定共用一份权重**，
 * 动输出头等于动整张嵌入表。1.0.84 把两者解绑（多一份 CHARS × DIM 的输出矩阵，
 * 参数量 1.98M → 3.43M），这件事才重新变得便宜。
 *
 * 这一组测试钉三件事：
 *   1. 学一步之后，被上屏的那个 token 在同一上文里的分**确实变高**；
 *   2. 只动它那一行，别的行一个字节都不许碰；
 *   3. 反复学不会让那一行的长度一路膨胀（膨胀到最后它给什么上文都打高分，
 *      会把别的手感全压死）。
 */
public class OnlineLearningTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    private static ImeEngine newEngine() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", new File(DICT).exists());
        Assume.assumeTrue("模型还没生成，跳过", new File(MODEL).exists());
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            return ImeEngine.create(dictIn, modelIn, false);
        }
    }

    @Test
    public void 学一步会把被上屏的token推高() throws IOException {
        ImeEngine engine = newEngine();
        Vocabulary vocab = engine.vocabulary();
        NeuralRanker ranker = engine.ranker();

        int[] tokens = vocab.charsOf("天气");
        assertTrue("「天气」得能转成 token", tokens.length == 2);

        // 拿"今"当上文（随便一个非空上下文；空上下文时模型不表态，学不到东西）
        NeuralRanker.Context ctx = ranker.context(vocab.charsOf("今"));
        assertTrue("上文得能建出来", ctx != null);

        int target = tokens[0];
        float before = ranker.score(ctx, target);
        ranker.learn(ctx, target, null, 0.5f);
        float after = ranker.score(ctx, target);

        assertTrue("学一步之后这个 token 在同一上文里的分该变高：" + before + " → " + after,
                after > before);
    }

    @Test
    public void 只动被上屏的那一行() throws IOException {
        ImeEngine engine = newEngine();
        Vocabulary vocab = engine.vocabulary();
        NeuralRanker ranker = engine.ranker();

        int[] tokens = vocab.charsOf("天气");
        NeuralRanker.Context ctx = ranker.context(vocab.charsOf("今"));

        float[] before = ranker.outputWeights().clone();
        ranker.learn(ctx, tokens[0], null, 0.5f);
        float[] after = ranker.outputWeights();

        int dim = ModelConfig.DIM;
        int changed = 0;
        for (int t = 0; t < ModelConfig.CHARS; t++) {
            for (int i = 0; i < dim; i++) {
                if (before[t * dim + i] != after[t * dim + i]) {
                    changed++;
                    break;
                }
            }
        }
        assertEquals("只该动被上屏的那一行，实际动了 " + changed + " 行", 1, changed);
    }

    @Test
    public void 反复学不会让那一行的长度膨胀() throws IOException {
        ImeEngine engine = newEngine();
        Vocabulary vocab = engine.vocabulary();
        NeuralRanker ranker = engine.ranker();

        int target = vocab.charsOf("天")[0];
        NeuralRanker.Context ctx = ranker.context(vocab.charsOf("今"));

        double before = norm(ranker.outputWeights(), target);
        for (int i = 0; i < 200; i++) {
            ranker.learn(ctx, target, null, 0.5f);
        }
        double after = norm(ranker.outputWeights(), target);

        // 允许一点点浮点误差，但不许涨上去
        assertTrue("学 200 步之后这一行的长度不该变大："
                        + String.format(java.util.Locale.US, "%.4f → %.4f", before, after),
                after <= before * 1.001);
    }

    @Test
    public void 上屏一个词会真的调一次在线学习() throws IOException {
        ImeEngine engine = newEngine();
        // 先垫一句话，让上文不是空的（空上文时模型不表态，也不该学）
        engine.commit("jintian", "今天", "");
        float[] before = engine.ranker().outputWeights().clone();
        engine.commit("tianqi", "天气", "");

        float[] after = engine.ranker().outputWeights();
        boolean changed = false;
        for (int i = 0; i < before.length && !changed; i++) {
            if (before[i] != after[i]) {
                changed = true;
            }
        }
        assertTrue("上屏「天气」之后输出矩阵该被推过一次", changed);
    }

    private static double norm(float[] weights, int token) {
        double sum = 0;
        int base = token * ModelConfig.DIM;
        for (int i = 0; i < ModelConfig.DIM; i++) {
            double v = weights[base + i];
            sum += v * v;
        }
        return Math.sqrt(sum);
    }
}
