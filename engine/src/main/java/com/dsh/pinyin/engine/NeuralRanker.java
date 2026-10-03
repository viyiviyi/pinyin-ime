package com.dsh.pinyin.engine;

import java.util.Arrays;
import java.util.Random;

/**
 * 端侧可训练的语言模型（token 级）。
 *
 * 任务：给定前面 WINDOW 个 token，给当前位置**每一个可能 token** 打分。
 *
 *     x     = concat( E[t-K+1], ..., E[t-1] )      1152 维（K = 6，按位置拼接）
 *     h     = tanh(W1 x + b1)                       448 维
 *     s(tok) = O[tok] · h
 *
 * 这就是"读成一个句子"的能力：`因为` 后面该接什么、`今天` 后面是 `天气` 还是
 * `气天`，全在这个 h 里。上一版的输入是"上一个词的字嵌入均值"，均值对字序
 * 不敏感，「天气」和「气天」拿到同样的分数 —— 那是它做不到长句的根本原因。
 *
 * 它**不产生候选**，也不决定"能打哪些字"。候选是解码器算的：拼音串切成音节
 * 位置，每个位置给出候选字集合，模型只在这个集合里挑。所以这个类不需要知道
 * 拼音的存在，它只管"读起来像不像话"。
 *
 * 训练用采样 softmax：只对正样本和少量负样本做归一化。输出层有 7000 行，
 * 而真正需要区分开的，只有同时摆在候选栏上的那几个字。
 *
 * 在线学习拿到的监督信号和上一版一样干净：用户选中的那个词是正样本，同时
 * 摆在候选栏上却没被选中的那些是负样本；如果这次是一次纠错，被否掉的那个词
 * 还要额外压一次。
 */
public final class NeuralRanker {

    /** 一次前向的结果。可以拿它给任意多个 token 打分。 */
    public static final class Context {
        /** 生成这个状态用的历史 token（可能比窗口长，前向只用最后 WINDOW 个）。 */
        final int[] history;
        /** 隐层输入：前 WINDOW 个 token 的嵌入拼接，历史不足时前面补零。 */
        final float[] input;
        /** 隐层激活值。 */
        final float[] hidden;

        Context(int[] history) {
            this.history = history;
            this.input = new float[ModelConfig.INPUT];
            this.hidden = new float[ModelConfig.HIDDEN];
        }
    }

    private final int tokenCount;
    private final int unknown;

    private final float[] embed;    // CHARS × EMBED   token 输入嵌入
    private final float[] outVec;   // CHARS × HIDDEN  token 输出向量
    private final float[] w1;       // HIDDEN × INPUT
    private final float[] b1;       // HIDDEN

    // 训练用的临时缓冲，避免每次更新都分配数组
    private final float[] gradHidden = new float[ModelConfig.HIDDEN];
    private final float[] gradZ = new float[ModelConfig.HIDDEN];
    private final float[] gradInput = new float[ModelConfig.INPUT];
    private float[] sampleScores = new float[16];
    private float[] sampleTargets = new float[16];

    /** 用当前形状随机初始化。 */
    public NeuralRanker() {
        this(ModelConfig.CHARS, 20240101L);
    }

    public NeuralRanker(int tokenCount, long seed) {
        if (tokenCount < 2) {
            throw new IllegalArgumentException("token 表至少要有 2 个槽位：" + tokenCount);
        }
        this.tokenCount = tokenCount;
        this.unknown = tokenCount - 1;
        Random rnd = new Random(seed);
        this.embed = randomArray(tokenCount * ModelConfig.EMBED, 0.08f, rnd);
        this.outVec = randomArray(tokenCount * ModelConfig.HIDDEN, 0.05f, rnd);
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

    /** 输出层的行数，也就是 token 表大小。 */
    public int tokenCount() {
        return tokenCount;
    }

    /** 把可能是越界的 token 下标收敛到合法范围。 */
    private int valid(int t) {
        return (t < 0 || t >= tokenCount) ? unknown : t;
    }

    // ------------------------------------------------------------ 前向 ----

    /**
     * 算出"读过这段历史之后"的状态。
     *
     * @param history 前面出现过的 token 序列；为空表示这是句子开头，
     *                此时输入整段为零向量，模型只剩偏置 b1 —— 也就是
     *                "一个句子最可能以什么字开头"这个先验。
     */
    /**
     * 诊断用：context() 被调了多少次、总共花多久。
     *
     * 调用次数本身就是指标 —— 解码器会给同一段历史复用一份结果（见
     * {@code SentenceDecoder.run} 里的 contextCache），所以"被调了几次"和
     * "路径看了几条"之间的差就是缓存挡住的工作量。
     */
    public static boolean debugTiming;
    public static long debugContextCalls;
    public static long debugContextNanos;

    public Context context(int[] history) {
        long started = debugTiming ? System.nanoTime() : 0L;
        Context ctx = computeContext(history);
        if (debugTiming) {
            debugContextCalls++;
            debugContextNanos += System.nanoTime() - started;
        }
        return ctx;
    }

    private Context computeContext(int[] history) {
        Context ctx = new Context(history);
        int n = history == null ? 0 : history.length;
        int take = Math.min(n, ModelConfig.WINDOW);
        int start = n - take;
        // 历史不足一个窗口时，靠前的槽位留零：位置是有意义的，
        // 「刚才才说过」和「很久以前说过」不该被折成同一个输入。
        int slot0 = ModelConfig.WINDOW - take;
        for (int j = 0; j < take; j++) {
            int t = valid(history[start + j]);
            System.arraycopy(embed, t * ModelConfig.EMBED,
                    ctx.input, (slot0 + j) * ModelConfig.EMBED, ModelConfig.EMBED);
        }

        float[] x = ctx.input;
        float[] h = ctx.hidden;
        // 内层做 4 路部分和再相加。
        //
        // 这一层是整个输入法最热的一段代码：一次八音节输入要算一百多次隐层，
        // 每次是 448×1152 ≈ 52 万次乘加（实测 0.43ms，占解码的六成）。原来的写法
        // 每一步都往同一个 sum 上加，后一次加法必须等前一次算完，流水线只能干等；
        // 拆成四个互不依赖的部分和之后这几条链可以并行推进，尾数误差的变化在
        // 1e-6 量级，不会影响候选顺序。INPUT 是 4 的倍数，收尾那一段只是保险。
        for (int i = 0; i < ModelConfig.HIDDEN; i++) {
            int base = i * ModelConfig.INPUT;
            float s0 = 0f;
            float s1 = 0f;
            float s2 = 0f;
            float s3 = 0f;
            int j = 0;
            for (; j + 4 <= ModelConfig.INPUT; j += 4) {
                s0 += w1[base + j] * x[j];
                s1 += w1[base + j + 1] * x[j + 1];
                s2 += w1[base + j + 2] * x[j + 2];
                s3 += w1[base + j + 3] * x[j + 3];
            }
            for (; j < ModelConfig.INPUT; j++) {
                s0 += w1[base + j] * x[j];
            }
            h[i] = (float) Math.tanh(b1[i] + ((s0 + s1) + (s2 + s3)));
        }
        return ctx;
    }

    /** 给一个 token 打分：输出向量与隐层的点积。 */
    public float score(Context ctx, int token) {
        int base = valid(token) * ModelConfig.HIDDEN;
        float[] h = ctx.hidden;
        // 同样是 4 路部分和（打分一次要跑几百上千个 token，见上面的说明）
        float s0 = 0f;
        float s1 = 0f;
        float s2 = 0f;
        float s3 = 0f;
        int i = 0;
        for (; i + 4 <= ModelConfig.HIDDEN; i += 4) {
            s0 += outVec[base + i] * h[i];
            s1 += outVec[base + i + 1] * h[i + 1];
            s2 += outVec[base + i + 2] * h[i + 2];
            s3 += outVec[base + i + 3] * h[i + 3];
        }
        for (; i < ModelConfig.HIDDEN; i++) {
            s0 += outVec[base + i] * h[i];
        }
        return (s0 + s1) + (s2 + s3);
    }

    /** 批量打分。out 的长度不能小于 tokens 的长度。 */
    public void scores(Context ctx, int[] tokens, float[] out) {
        for (int i = 0; i < tokens.length; i++) {
            out[i] = score(ctx, tokens[i]);
        }
    }

    // ------------------------------------------------------------ 训练 ----

    /**
     * 采样 softmax 的一步梯度下降：把 positive 抬起来，把 negatives 压下去。
     *
     * 单步只管**一个位置**的预测。一个词有几个字，调用方就对每个字调一次，
     * 每次的上下文是"这个词前面已经出现的那几个字"。
     *
     * @param positive  用户真正选中的那个 token
     * @param negatives 同时被摆出来、但没被选中的那些 token
     * @param lr        学习率
     */
    public void learn(Context ctx, int positive, int[] negatives, float lr) {
        if (lr <= 0f) {
            return;
        }
        int pos = valid(positive);
        int negCount = negatives == null ? 0 : negatives.length;
        int total = negCount + 1;
        if (sampleScores.length < total) {
            sampleScores = new float[total];
            sampleTargets = new float[total];
        }
        int[] sampleTokens = new int[total];
        float[] scores = sampleScores;
        float[] grads = sampleTargets;

        sampleTokens[0] = pos;
        scores[0] = score(ctx, pos);
        float max = scores[0];
        int used = 1;
        for (int i = 0; i < negCount; i++) {
            int t = valid(negatives[i]);
            // 同一个 token 既当正样本又当负样本时直接跳过，否则梯度会自相抵消
            if (t == pos) {
                continue;
            }
            boolean dup = false;
            for (int j = 0; j < used; j++) {
                if (sampleTokens[j] == t) {
                    dup = true;
                    break;
                }
            }
            if (dup) {
                continue;
            }
            sampleTokens[used] = t;
            scores[used] = score(ctx, t);
            if (scores[used] > max) {
                max = scores[used];
            }
            used++;
        }
        total = used;

        float sum = 0f;
        for (int i = 0; i < total; i++) {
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

        // 隐层梯度：s(t) 对 h 的导数就是那个 token 的输出向量
        Arrays.fill(gradHidden, 0f);
        for (int i = 0; i < total; i++) {
            float g = grads[i];
            if (g == 0f) {
                continue;
            }
            int base = sampleTokens[i] * ModelConfig.HIDDEN;
            for (int k = 0; k < ModelConfig.HIDDEN; k++) {
                gradHidden[k] += g * outVec[base + k];
            }
        }

        // 输出向量：dL/dO[t] = (dL/ds) * h
        for (int i = 0; i < total; i++) {
            float step = lr * grads[i];
            if (step == 0f) {
                continue;
            }
            int base = sampleTokens[i] * ModelConfig.HIDDEN;
            for (int k = 0; k < ModelConfig.HIDDEN; k++) {
                outVec[base + k] -= step * h[k];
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
        int[] history = ctx.history;
        int n = history == null ? 0 : history.length;
        int take = Math.min(n, ModelConfig.WINDOW);
        int start = n - take;
        int slot0 = ModelConfig.WINDOW - take;
        for (int j = 0; j < take; j++) {
            int t = valid(history[start + j]);
            int base = t * ModelConfig.EMBED;
            int offset = (slot0 + j) * ModelConfig.EMBED;
            for (int e = 0; e < ModelConfig.EMBED; e++) {
                embed[base + e] -= lr * gradInput[offset + e];
            }
        }

        for (int k = 0; k < ModelConfig.HIDDEN; k++) {
            float step = lr * gradZ[k];
            int base = k * ModelConfig.INPUT;
            for (int j = 0; j < ModelConfig.INPUT; j++) {
                w1[base + j] -= step * x[j];
            }
            b1[k] -= step;
        }
    }

    // ------------------------------------------------- 给序列化用的视图 ----

    float[] tokenEmbed() {
        return embed;
    }

    float[] outputVectors() {
        return outVec;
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
        for (float v : w1) {
            sum += Math.abs(v);
        }
        for (float v : b1) {
            sum += Math.abs(v);
        }
        return sum;
    }
}
