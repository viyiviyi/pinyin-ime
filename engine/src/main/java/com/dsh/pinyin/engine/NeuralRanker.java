package com.dsh.pinyin.engine;

import java.util.Arrays;
import java.util.Random;

/**
 * 端侧可训练的语言模型（字级）。
 *
 * 任务：给定「上一个上屏的词 + 当前所在的应用」，给一个候选**词**打分。
 * 词不占输出层的行 —— 模型里只有字向量，词的向量由组成它的字拼出来：
 *
 *     x    = concat( mean(E[c] for c in 上一个词), A[应用] )     48 维
 *     h    = tanh(W1 x + b1)                                     48 维
 *     s(w) = mean(O[c] for c in w) · h
 *
 * 这么做的直接好处是**词表外的词也能打分**：用户造出来的「今天天气」不在任何
 * 词表里，但它的每个字都在字表里，照样能拼出向量、拿到有意义的分数，还能跟着
 * 在线学习一起更新。词级输出层对这种词只能返回 0，学也学不到（正样本下标是 -1）。
 *
 * 两条学习线索都在这里落地：
 *   - 应用内词频：应用是被嵌入进模型的，同一个词在微信和在文档里会拿到不同的
 *     分数，而且这个差异是各自学出来的，不用手工写规则。
 *   - 输错纠正：用户退格重选时，拿"他最后真正想要的那个词"当正样本、
 *     拿"他刚刚否掉的那个词"当负样本，对同一个上下文做一次更新。
 *
 * 训练用采样 softmax：只对正样本和少量负样本做归一化。输出层虽然只有 6000 行，
 * 但每敲一个词都把 6000 个字向量过一遍仍是浪费 —— 真正需要区分开的，只有同时
 * 摆在候选栏上的那几个词。
 */
public final class NeuralRanker {

    /** 一次前向的结果，可以拿它给任意多个词打分。 */
    public static final class Context {
        final float[] hidden;
        final float[] input;
        final int[] prevChars;
        final int appSlot;

        Context(int[] prevChars, int appSlot) {
            this.hidden = new float[ModelConfig.HIDDEN];
            this.input = new float[ModelConfig.INPUT];
            this.prevChars = prevChars;
            this.appSlot = appSlot;
        }
    }

    private final int charCount;
    private final int unknown;

    private final float[] embed;     // CHARS × EMBED   字输入嵌入
    private final float[] outVec;    // CHARS × HIDDEN  字输出向量
    private final float[] appEmbed;  // APP_SLOTS × APP_EMBED
    private final float[] w1;        // HIDDEN × INPUT
    private final float[] b1;        // HIDDEN

    // 训练用的临时缓冲，避免每次更新都分配数组
    private final float[] gradHidden = new float[ModelConfig.HIDDEN];
    private final float[] gradZ = new float[ModelConfig.HIDDEN];
    private final float[] gradInput = new float[ModelConfig.INPUT];
    private float[] sampleScores = new float[16];
    private float[] sampleGrads = new float[16];

    /** 用默认字表大小随机初始化。 */
    public NeuralRanker() {
        this(ModelConfig.CHARS, 20240101L);
    }

    public NeuralRanker(int charCount, long seed) {
        if (charCount < 2) {
            throw new IllegalArgumentException("字表至少要有 2 个槽位：" + charCount);
        }
        this.charCount = charCount;
        this.unknown = charCount - 1;
        Random rnd = new Random(seed);
        this.embed = randomArray(charCount * ModelConfig.EMBED, 0.08f, rnd);
        this.outVec = randomArray(charCount * ModelConfig.HIDDEN, 0.05f, rnd);
        this.appEmbed = randomArray(ModelConfig.APP_SLOTS * ModelConfig.APP_EMBED, 0.08f, rnd);
        // Xavier 初始化：输入维度越大，初始权重越小，否则激活值会饱和
        this.w1 = randomArray(ModelConfig.HIDDEN * ModelConfig.INPUT,
                (float) Math.sqrt(2.0 / ModelConfig.INPUT), rnd);
        this.b1 = new float[ModelConfig.HIDDEN];
    }

    private static float[] randomArray(int n, float scale, Random rnd) {
        float[] out = new float[n];
        for (int i = 0; i < n; i++) {
            out[i] = (float) ((rnd.nextDouble() * 2 - 1) * scale);
        }
        return out;
    }

    /** 输出层的行数，也就是字表大小。 */
    public int charCount() {
        return charCount;
    }

    /** 把可能是越界的字下标收敛到合法范围。 */
    private int valid(int c) {
        return (c < 0 || c >= charCount) ? unknown : c;
    }

    // ------------------------------------------------------------ 前向 ----

    /**
     * 算出当前上下文的隐层表示。
     *
     * @param prevChars 上一个上屏的词的**字下标序列**；没有上文时传 null 或空数组
     * @param appSlot   当前应用占用的槽位
     */
    public Context context(int[] prevChars, int appSlot) {
        Context ctx = new Context(prevChars, appSlot);
        float[] x = ctx.input;
        if (prevChars != null && prevChars.length > 0) {
            float scale = 1f / prevChars.length;
            for (int c : prevChars) {
                int base = valid(c) * ModelConfig.EMBED;
                for (int j = 0; j < ModelConfig.EMBED; j++) {
                    x[j] += embed[base + j] * scale;
                }
            }
        }
        if (appSlot >= 0 && appSlot < ModelConfig.APP_SLOTS) {
            System.arraycopy(appEmbed, appSlot * ModelConfig.APP_EMBED,
                    x, ModelConfig.EMBED, ModelConfig.APP_EMBED);
        }
        float[] h = ctx.hidden;
        for (int i = 0; i < ModelConfig.HIDDEN; i++) {
            int base = i * ModelConfig.INPUT;
            float sum = b1[i];
            for (int j = 0; j < ModelConfig.INPUT; j++) {
                sum += w1[base + j] * x[j];
            }
            h[i] = (float) Math.tanh(sum);
        }
        return ctx;
    }

    /**
     * 给一个词打分。词用它的字下标序列表示，长度不限。
     *
     * 取的是各个字输出向量与隐层的点积**均值**，不是求和 —— 求和的话长词天然
     * 占便宜，跟"这条候选好不好"没关系。
     */
    public float score(Context ctx, int[] chars) {
        if (chars == null || chars.length == 0) {
            return 0f;
        }
        float[] h = ctx.hidden;
        float sum = 0f;
        for (int c : chars) {
            int base = valid(c) * ModelConfig.HIDDEN;
            for (int i = 0; i < ModelConfig.HIDDEN; i++) {
                sum += outVec[base + i] * h[i];
            }
        }
        return sum / chars.length;
    }

    /** 批量打分。 */
    public void score(Context ctx, int[][] words, float[] out) {
        for (int i = 0; i < words.length; i++) {
            out[i] = score(ctx, words[i]);
        }
    }

    /**
     * 把每个字的分数一次算出来：g[c] = O[c] · h。
     *
     * 要给**很多**词打分时用这个 —— 联想要把整个候选池（几万个词）扫一遍，逐个词
     * 调 {@link #score} 等于把字向量反复过一遍；先把每个字的分数算好，之后每个词
     * 就只是查表求均值，快两个数量级。
     *
     * 传进来的字下标必须落在 [0, charCount)，也就是 {@link Vocabulary#charsOf}
     * 产出的那种下标。
     */
    public float[] charScores(Context ctx) {
        float[] out = new float[charCount];
        float[] h = ctx.hidden;
        for (int c = 0; c < charCount; c++) {
            int base = c * ModelConfig.HIDDEN;
            float sum = 0f;
            for (int k = 0; k < ModelConfig.HIDDEN; k++) {
                sum += outVec[base + k] * h[k];
            }
            out[c] = sum;
        }
        return out;
    }

    // ------------------------------------------------------------ 训练 ----

    /**
     * 采样 softmax 的一步梯度下降。
     *
     * @param positive  用户真正选中的词（字下标序列）
     * @param negatives 同时被摆出来、但没被选中的词，用来把它往下压
     * @param lr        学习率
     */
    public void learn(Context ctx, int[] positive, int[][] negatives, float lr) {
        if (positive == null || positive.length == 0 || lr <= 0f) {
            return;
        }
        int negCount = negatives == null ? 0 : negatives.length;
        int total = negCount + 1;
        if (sampleScores.length < total) {
            sampleScores = new float[total];
            sampleGrads = new float[total];
        }
        float[] scores = sampleScores;
        float[] grads = sampleGrads;

        scores[0] = score(ctx, positive);
        float max = scores[0];
        for (int i = 0; i < negCount; i++) {
            int[] w = negatives[i];
            // 同一个词既当正样本又当负样本时直接跳过，否则梯度会自相抵消
            scores[i + 1] = (w != null && w.length > 0 && !Arrays.equals(w, positive))
                    ? score(ctx, w) : Float.NEGATIVE_INFINITY;
            if (scores[i + 1] > max) {
                max = scores[i + 1];
            }
        }

        float sum = 0f;
        for (int i = 0; i < total; i++) {
            if (scores[i] == Float.NEGATIVE_INFINITY) {
                grads[i] = 0f;
                continue;
            }
            float e = (float) Math.exp(scores[i] - max);
            scores[i] = e;
            sum += e;
        }
        if (sum <= 0f) {
            return;
        }
        for (int i = 0; i < total; i++) {
            grads[i] = scores[i] / sum;
        }
        grads[0] -= 1f;   // 正样本：d(-log p)/ds = p - 1

        float[] h = ctx.hidden;

        // 隐层梯度：s(w) 对 h 的导数，是 w 里各个字输出向量的均值
        Arrays.fill(gradHidden, 0f);
        for (int i = 0; i < total; i++) {
            int[] w = wordAt(positive, negatives, i);
            if (w == null || w.length == 0 || grads[i] == 0f) {
                continue;
            }
            float g = grads[i] / w.length;
            for (int c : w) {
                int base = valid(c) * ModelConfig.HIDDEN;
                for (int k = 0; k < ModelConfig.HIDDEN; k++) {
                    gradHidden[k] += g * outVec[base + k];
                }
            }
        }

        // 字输出向量：同一个字在一个词里出现几次就累加几次，和打分时的均值一致
        for (int i = 0; i < total; i++) {
            int[] w = wordAt(positive, negatives, i);
            if (w == null || w.length == 0 || grads[i] == 0f) {
                continue;
            }
            float step = lr * grads[i] / w.length;
            for (int c : w) {
                int base = valid(c) * ModelConfig.HIDDEN;
                for (int k = 0; k < ModelConfig.HIDDEN; k++) {
                    outVec[base + k] -= step * h[k];
                }
            }
        }

        for (int k = 0; k < ModelConfig.HIDDEN; k++) {
            gradZ[k] = gradHidden[k] * (1f - h[k] * h[k]);   // tanh 的导数
        }

        // 输入梯度要用更新前的 w1 来算
        float[] x = ctx.input;
        for (int j = 0; j < ModelConfig.INPUT; j++) {
            float acc = 0f;
            for (int k = 0; k < ModelConfig.HIDDEN; k++) {
                acc += w1[k * ModelConfig.INPUT + j] * gradZ[k];
            }
            gradInput[j] = acc;
        }
        int[] prev = ctx.prevChars;
        if (prev != null && prev.length > 0) {
            float scale = 1f / prev.length;
            for (int c : prev) {
                int base = valid(c) * ModelConfig.EMBED;
                for (int j = 0; j < ModelConfig.EMBED; j++) {
                    embed[base + j] -= lr * gradInput[j] * scale;
                }
            }
        }
        if (ctx.appSlot >= 0 && ctx.appSlot < ModelConfig.APP_SLOTS) {
            int base = ctx.appSlot * ModelConfig.APP_EMBED;
            for (int j = 0; j < ModelConfig.APP_EMBED; j++) {
                appEmbed[base + j] -= lr * gradInput[ModelConfig.EMBED + j];
            }
        }

        for (int k = 0; k < ModelConfig.HIDDEN; k++) {
            float g = gradZ[k];
            int base = k * ModelConfig.INPUT;
            float step = lr * g;
            for (int j = 0; j < ModelConfig.INPUT; j++) {
                w1[base + j] -= step * x[j];
            }
            b1[k] -= step;
        }
    }

    /** 取第 i 个样本的词；i == 0 是正样本。 */
    private static int[] wordAt(int[] positive, int[][] negatives, int i) {
        if (i == 0) {
            return positive;
        }
        int index = i - 1;
        return (negatives == null || index >= negatives.length) ? null : negatives[index];
    }

    // ------------------------------------------------- 给序列化用的视图 ----

    float[] charEmbed() {
        return embed;
    }

    float[] outputVectors() {
        return outVec;
    }

    float[] appEmbed() {
        return appEmbed;
    }

    float[] hiddenWeights() {
        return w1;
    }

    float[] hiddenBias() {
        return b1;
    }

    /** 全部参数的绝对值之和，用于做健全性检查。 */
    public double weightMagnitude() {
        double sum = 0;
        for (float v : embed) {
            sum += Math.abs(v);
        }
        for (float v : outVec) {
            sum += Math.abs(v);
        }
        for (float v : appEmbed) {
            sum += Math.abs(v);
        }
        for (float v : w1) {
            sum += Math.abs(v);
        }
        for (float v : b1) {
            sum += Math.abs(v);
        }
        return sum;
    }
}
