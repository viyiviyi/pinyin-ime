package com.dsh.pinyin.engine;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * 语义分探针：给一个词算"模型觉得它像不像自然语言"。
 *
 * 为什么需要它：用户报的是"组合出来的三字候选几乎都是无意义组合，短句至少得
 * 限制为语义正确的自然语言"。要判断"无意义"，得有个和候选集合无关的绝对量度 ——
 * 引擎里现有的模型分是在**候选集合内做 softmax 归一化**的（见 ImeEngine 里
 * logits/logSumExp 那一段），那一项只在候选之间比相对次序，换个输入就没有可比性，
 * 设不了阈值。这里补的就是那个绝对量度：模型给这个词的**平均每字对数概率**。
 *
 * 两个口径都算，因为它们的差别正是问题本身：
 *
 *   {@link #sameContext}   把词里每个字都拿去问"在**同一个**上文下，这个字排第几"，
 *                          再平均。词的第一个字和最后一个字看到的上文一模一样。
 *                          引擎打分用的就是这种口径（{@code ImeEngine.scoreWord}）。
 *                          它对字序完全不敏感：「明天」和「天明」拿到同一个分。
 *
 *   {@link #stepByStep}    逐字推进：算完第一个字把它接进上文，再算第二个字。
 *                          这才是语言模型本来的读法，字序、搭配都在里面。
 *                          「明天」和「天明」在这里必然不同。
 *
 * 分数是自然对数，越接近 0 越"像话"；-10 表示模型觉得这个字平均只有 e^-10 的
 * 概率，基本是硬凑。
 */
final class SemanticProbe {

    private final NeuralRanker ranker;
    private final Vocabulary vocab;
    private final int[] seed;
    private final Map<String, Float> logZCache = new HashMap<>();

    SemanticProbe(NeuralRanker ranker, Vocabulary vocab) {
        this(ranker, vocab, new int[0]);
    }

    SemanticProbe(NeuralRanker ranker, Vocabulary vocab, int[] seed) {
        this.ranker = ranker;
        this.vocab = vocab;
        this.seed = seed == null ? new int[0] : seed;
    }

    /** 同一个上文给词里每个字打分再平均（引擎现有口径，对字序不敏感）。 */
    float sameContext(String word) {
        int[] tokens = vocab.charsOf(word);
        if (tokens.length == 0) {
            return Float.NaN;
        }
        float logZ = logZ(seed);
        NeuralRanker.Context ctx = ranker.context(seed);
        float sum = 0f;
        for (int token : tokens) {
            sum += ranker.score(ctx, token) - logZ;
        }
        return sum / tokens.length;
    }

    /** 逐字推进：每个字都在"前面已经读过它前面的字"的条件下的对数概率，再平均。 */
    float stepByStep(String word) {
        int[] tokens = vocab.charsOf(word);
        if (tokens.length == 0) {
            return Float.NaN;
        }
        int[] history = seed;
        float sum = 0f;
        for (int token : tokens) {
            NeuralRanker.Context ctx = ranker.context(history);
            sum += ranker.score(ctx, token) - logZ(history);
            history = append(history, token);
        }
        return sum / tokens.length;
    }

    /**
     * 全局配分函数的对数：把 7000 个 token 的分数做 log-sum-exp。
     *
     * 这一步是整个探针里最贵的（每个 token 一次 448 维点积 ≈ 3 百万次乘加，
     * 约 2ms），所以按上文缓存 —— 同一批候选里大量候选共享同一个上文（比如都以
     * 句首开始），没有缓存的话报告要跑几分钟。
     */
    private float logZ(int[] history) {
        String key = Arrays.toString(history);
        Float cached = logZCache.get(key);
        if (cached != null) {
            return cached;
        }
        NeuralRanker.Context ctx = ranker.context(history);
        int count = ranker.tokenCount();
        float max = Float.NEGATIVE_INFINITY;
        float[] scores = new float[count];
        for (int t = 0; t < count; t++) {
            scores[t] = ranker.score(ctx, t);
            if (scores[t] > max) {
                max = scores[t];
            }
        }
        float sum = 0f;
        for (float s : scores) {
            sum += (float) Math.exp(s - max);
        }
        float value = max + (float) Math.log(sum);
        logZCache.put(key, value);
        return value;
    }

    private static int[] append(int[] history, int token) {
        int[] out = Arrays.copyOf(history, history.length + 1);
        out[history.length] = token;
        return out;
    }
}
