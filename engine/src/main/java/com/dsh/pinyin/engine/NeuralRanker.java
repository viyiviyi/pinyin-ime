package com.dsh.pinyin.engine;

import java.util.Random;

/**
 * 端侧语言模型：**按句滑动的 1 层注意力网**。
 *
 * <p>给定前面若干 token，给下一个 token 打分。和上一版（固定 6 字窗口的前馈网）
 * 的根本区别是看得见长上下文：窗口按句算，最多 3 句（语料中位 23 字一句，约
 * 69 字），而不是固定 6 个字 —— 6 个字约等于两三个词，分不清「公司」和「公事」。
 *
 * <p>前向（pre-norm，1 层，嵌入与输出绑定共用一份权重）：
 * <pre>
 *   h     = E[t]
 *   a     = Attention(Wq·LN1(h), Wk·LN1(h), Wv·LN1(h))      q/k 施加 RoPE
 *   h     = h + Wo·a
 *   h     = h + Wf2 · gelu(Wf1 · LN2(h))
 *   out   = LNF(h)
 *   s(tok) = E[tok] · out                                   嵌入与输出共用一份权重
 * </pre>
 *
 * <h2>为什么 K/V 能按 token 各自存一份</h2>
 *
 * 只有一层。每个位置的 K 和 V 只由**它自己的嵌入**算出，和前面的 token 无关
 * （Q/K/V 都取自 LN1(E[t])，而 E[t] 与上文无关）。所以上文可以表示成一条链，
 * 每个节点揣着自己的 K/V：
 *
 * <ul>
 *   <li>往末尾接一个 token：只算那一个节点的 K/V，前面的一个都不动；</li>
 *   <li>丢掉最旧的一句：把那几个节点不再算进 attention 就行，后面的一句
 *       一个字都不用重算。</li>
 * </ul>
 *
 * <p>两层以上就不成立了 —— 第二层的 K/V 依赖第一层已经混了上文的输出，删掉
 * 前面就必须把后面整段重算。这正是这个模型只做一层的原因。
 *
 * <h2>位置用 RoPE</h2>
 *
 * RoPE 编码的是相对距离，丢掉最旧那句之后，剩下几句之间的位置关系一点不变。
 * 绝对位置编码在这里会出问题：同样的两个词会因为"前面少了一句"而拿到不同的
 * 相对位置。
 *
 * <p>它**不产生候选**，只在解码器给出的候选集合里做排序，和上一版分工一样。
 */
public final class NeuralRanker {

    /**
     * 一段上文的累积状态。
     *
     * <p>它是一条链：每个节点代表一个 token，存着它自己的 K/V；{@link #parent}
     * 指向上一个 token 的节点。相同的一串上文永远得到同一个末端节点 —— 节点
     * 按 (父节点, token) 复用，所以 beam 里几十条路径共享前缀时，前缀只算一次。
     *
     * <p>{@link #hidden} 是**这个位置作为预测点**的整层输出，只在真的要用它打分
     * 时才算（见 {@link NeuralRanker#score}）。链中间那些节点通常永远不需要它。
     */
    public static final class Context implements Predictor.Ctx {

        /** 上一个 token 的上下文；链的开头是 null。 */
        final Context parent;

        /** 这个位置上的 token（已经收敛到合法范围）。 */
        final int token;

        /** 从链开头数起的位置，第一个 token 是 0。RoPE 拿它当位置。 */
        final int position;

        /**
         * 这一位在**每一层**的 K，各头拼在一起，DIM 维。第一维是层号。
         *
         * <p>**惰性**：往回接一个 token 的时候不算，只有这条路径真的要打分时才
         * 算。beam 在每个位置上会造出成千上万条路径，而一个位置只留得下
         * {@code BEAM} 条 —— 绝大多数路径连一次打分都轮不上。
         *
         * <p>多层下这里和 1 层时有一个本质区别：第 0 层的 K/V 只由 token 自己的
         * 嵌入决定（和上文无关），但第 l 层（l≥1）的输入是第 l-1 层混过上文之后
         * 的输出 —— 所以第 l 层的 K/V **依赖整条链**，必须沿链顺序算，不能只看
         * 自己那一个 token。见 {@link #computeNodeState}。
         */
        private float[][] keys;

        /** 这一位在每一层的 V，同上。 */
        private float[][] values;

        /**
         * 这一位在每一层的输出，第一维是层号。第 l 层是给第 l+1 层当输入用的，
         * 前向只需要沿着链把它接下去，不必重算祖先。
         */
        private float[][] layerOut;

        /** 这一位作为预测点的最终输出（最后一层再过一次 LNF），惰性计算。 */
        private float[] hidden;

        /** 已经派生出去的子节点，按 token 索引。**只是缓存**，随时可以丢掉。 */
        private int[] childTokens = new int[0];
        private Context[] childNodes = new Context[0];
        private int childCount;

        private Context(Context parent, int token, int position) {
            this.parent = parent;
            this.token = token;
            this.position = position;
        }

        /** 链上一共有几个 token（含自己）。 */
        public int length() {
            return position + 1;
        }

        private Context child(int token) {
            for (int i = 0; i < childCount; i++) {
                if (childTokens[i] == token) {
                    return childNodes[i];
                }
            }
            return null;
        }

        private void addChild(Context ctx) {
            if (childCount == childTokens.length) {
                int capacity = childCount == 0 ? 4 : childCount * 2;
                int[] tokens = new int[capacity];
                Context[] nodes = new Context[capacity];
                System.arraycopy(childTokens, 0, tokens, 0, childCount);
                System.arraycopy(childNodes, 0, nodes, 0, childCount);
                childTokens = tokens;
                childNodes = nodes;
            }
            childTokens[childCount] = ctx.token;
            childNodes[childCount] = ctx;
            childCount += 1;
        }

        /** 只留下这一个子节点，别的都丢掉。 */
        void retainOnly(Context child) {
            childTokens = new int[] {child.token};
            childNodes = new Context[] {child};
            childCount = 1;
        }

        /** 把所有派生出去的子节点丢掉。 */
        void clearChildren() {
            childTokens = new int[0];
            childNodes = new Context[0];
            childCount = 0;
        }
    }

    private final int tokenCount;
    private final int unknown;

    private final float[] embed;    // CHARS × DIM
    /**
     * 输出矩阵 CHARS × DIM。1.0.84 起和嵌入**解绑**。
     *
     * 解绑是为了能在线学习：用户上屏一个词之后，只把这一行往它该去的方向推一点
     * （{@link #learn}），嵌入和注意力那几层保持出厂状态。绑在一起的时候动它等于
     * 动整张嵌入表 —— 那是"学一个词、把别的手感也改了"。
     *
     * 出厂模型里 O 就是 E 的副本（见 ModelSerializer 的版本说明），所以解绑前后
     * 前向结果逐位相同，不需要重训。
     */
    private final float[] output;   // CHARS × DIM

    // 每层一组权重。第一维是层号，第二维是这一层的矩阵。
    //
    // 1 层时代这里是一组裸 float[]；3 层起必须按层分开 —— 每层都有自己的
    // Q/K/V/O 投影和前馈。权重布局见 ModelConfig.paramCount() 的说明。
    private final float[][] wq;     // LAYERS × (DIM × DIM)
    private final float[][] wk;     // LAYERS × (DIM × DIM)
    private final float[][] wv;     // LAYERS × (DIM × DIM)
    private final float[][] wo;     // LAYERS × (DIM × DIM)
    private final float[][] ln1g;   // LAYERS × DIM
    private final float[][] ln1b;   // LAYERS × DIM
    private final float[][] wf1;    // LAYERS × (FFN × DIM)
    private final float[][] wf2;    // LAYERS × (DIM × FFN)
    private final float[][] ln2g;   // LAYERS × DIM
    private final float[][] ln2b;   // LAYERS × DIM
    /** 输出前那一组归一化，只有一份（它作用在最后一层的输出上）。 */
    private final float[] lnfg;     // DIM
    private final float[] lnfb;     // DIM

    /** RoPE 每个频率对的 1/base^(2i/d)，构造时算一次。 */
    private final double[] ropeFreq;

    // 前向用的临时缓冲。只在主线程上跑，一次前向内部不会重入。
    private float[] bufZ = new float[ModelConfig.DIM];
    private float[] bufQ = new float[ModelConfig.DIM];
    private float[] bufOut = new float[ModelConfig.DIM];
    private float[] bufTmp = new float[ModelConfig.DIM];
    private float[] bufFfn = new float[ModelConfig.FFN];
    private float[] bufAttn = new float[16];
    private Context[] bufNodes = new Context[16];
    /** 算单个节点时用的前缀数组，和 {@link #bufNodes} 分开（见 prefixBuffer 的说明）。 */
    private Context[] bufPrefix = new Context[16];

    // 最近一次 chain() 铺出来的链。相同前缀直接复用，不重算。
    private int[] chainTokens = new int[0];
    private Context[] chainNodes = new Context[0];

    /** 用当前形状随机初始化。模型文件读不出来时用它兜底。 */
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
        int layers = ModelConfig.LAYERS;
        this.embed = randomArray(tokenCount * ModelConfig.DIM, 0.02f, rnd);
        // 出厂模型里 O 是 E 的副本，这里也照做 —— 兜底路径和正常路径别长得不一样
        this.output = this.embed.clone();
        int mat = ModelConfig.DIM * ModelConfig.DIM;
        this.wq = randomLayers(layers, mat, 0.02f, rnd);
        this.wk = randomLayers(layers, mat, 0.02f, rnd);
        this.wv = randomLayers(layers, mat, 0.02f, rnd);
        this.wo = randomLayers(layers, mat, 0.02f, rnd);
        this.ln1g = onesLayers(layers, ModelConfig.DIM);
        this.ln1b = new float[layers][ModelConfig.DIM];
        this.wf1 = randomLayers(layers, ModelConfig.FFN * ModelConfig.DIM, 0.02f, rnd);
        this.wf2 = randomLayers(layers, ModelConfig.DIM * ModelConfig.FFN, 0.02f, rnd);
        this.ln2g = onesLayers(layers, ModelConfig.DIM);
        this.ln2b = new float[layers][ModelConfig.DIM];
        this.lnfg = ones(ModelConfig.DIM);
        this.lnfb = new float[ModelConfig.DIM];
        this.ropeFreq = ropeFrequencies();
    }

    /** 从文件读出来的权重用这个构造：数组由 ModelSerializer 填。 */
    NeuralRanker(int tokenCount, float[] embed, float[] output,
                 float[][] wq, float[][] wk, float[][] wv, float[][] wo,
                 float[][] ln1g, float[][] ln1b, float[][] wf1, float[][] wf2,
                 float[][] ln2g, float[][] ln2b,
                 float[] lnfg, float[] lnfb) {
        this.tokenCount = tokenCount;
        this.unknown = tokenCount - 1;
        this.embed = embed;
        this.output = output;
        this.wq = wq;
        this.wk = wk;
        this.wv = wv;
        this.wo = wo;
        this.ln1g = ln1g;
        this.ln1b = ln1b;
        this.wf1 = wf1;
        this.wf2 = wf2;
        this.ln2g = ln2g;
        this.ln2b = ln2b;
        this.lnfg = lnfg;
        this.lnfb = lnfb;
        this.ropeFreq = ropeFrequencies();
    }

    private static float[][] randomLayers(int layers, int size, float scale, Random rnd) {
        float[][] out = new float[layers][];
        for (int l = 0; l < layers; l++) {
            out[l] = randomArray(size, scale, rnd);
        }
        return out;
    }

    private static float[][] onesLayers(int layers, int n) {
        float[][] out = new float[layers][];
        for (int l = 0; l < layers; l++) {
            out[l] = ones(n);
        }
        return out;
    }

    private static double[] ropeFrequencies() {
        int half = ModelConfig.HEAD_DIM / 2;
        double[] out = new double[half];
        for (int i = 0; i < half; i++) {
            out[i] = 1.0 / Math.pow(ModelConfig.ROPE_BASE, (2.0 * i) / ModelConfig.HEAD_DIM);
        }
        return out;
    }

    private static float[] ones(int n) {
        float[] out = new float[n];
        java.util.Arrays.fill(out, 1f);
        return out;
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

    // ------------------------------------------------------- 上文的链 ----

    /**
     * 在某个上文的末尾接一个 token，返回新的末端节点。
     *
     * <p>同一个 (上文, token) 只会算一次 K/V —— 节点按 token 缓存在父节点里，
     * 所以 beam 里共享前缀的那些路径不会把前缀重算几十遍。
     *
     * @param base  上文；null 表示"这是一个句子的开头"
     * @param token 要接上去的 token
     */
    public Context extend(Context base, int token) {
        int t = valid(token);
        if (base != null) {
            Context cached = base.child(t);
            if (cached != null) {
                return cached;
            }
        }
        Context ctx = new Context(base, t, base == null ? 0 : base.position + 1);
        if (base != null) {
            base.addChild(ctx);
        }
        return ctx;
    }

    /**
     * 把一串 token 铺成一条链，返回末端节点。
     *
     * <p>和上一次调用共享的前缀会原样复用，所以"上一句打完又打一个字"这种最常见的
     * 情形只多算一个节点的 K/V，不是把整段上文重算一遍。
     */
    public Context chain(int[] tokens) {
        int n = tokens == null ? 0 : tokens.length;
        int limit = Math.min(n, chainTokens.length);
        int common = 0;
        while (common < limit && chainTokens[common] == tokens[common]) {
            common += 1;
        }
        // 把上一轮派生出去、这一轮用不到的分支剪掉。它们只是缓存，丢了照样能算
        // 出一样的结果；不剪的话每跑一次解码就在链上挂一批、内存慢慢涨。
        for (int i = common; i < chainNodes.length; i++) {
            chainNodes[i].clearChildren();
        }
        for (int i = 1; i < common; i++) {
            chainNodes[i - 1].retainOnly(chainNodes[i]);
        }

        Context[] nodes = new Context[n];
        System.arraycopy(chainNodes, 0, nodes, 0, common);
        Context node = common == 0 ? null : chainNodes[common - 1];
        for (int i = common; i < n; i++) {
            node = extend(node, tokens[i]);
            nodes[i] = node;
        }
        chainTokens = n == 0 ? new int[0] : tokens.clone();
        chainNodes = nodes;
        return node;
    }

    /** {@link #chain} 的旧名字，调用方还按"给我一段历史"在用它。 */
    public Context context(int[] history) {
        return chain(history);
    }

    /**
     * 保证这条链上（含末端节点）每一层、每一个位置的状态都算好了。
     *
     * <p>1 层时代这里只算一个 token 的 K/V，因为它只依赖自己的嵌入。3 层起不是
     * 这样了：第 l 层的输入是第 l-1 层**混过上文之后**的输出，所以一个位置的
     * 第 l 层状态依赖它前面每一个位置的第 l-1 层状态。只能从链的开头往后顺序算。
     *
     * <p>真正让它快的仍然是缓存：追加一个 token 时，前面所有位置的状态都已经是
     * 现成的，只需要算新来的那一个；只有"丢掉最旧的一句"时前缀才失效，那时从
     * 第一个位置重算整条链 —— 也就是每 23 到 50 个字才发生一次。
     */
    private void ensureState(Context ctx) {
        if (ctx.layerOut != null) {
            return;
        }
        int n = ctx.length();
        Context[] nodes = nodesBuffer(n);
        Context cursor = ctx;
        for (int i = n - 1; i >= 0; i--) {
            nodes[i] = cursor;
            cursor = cursor.parent;
        }
        // 从最旧的一直算到末端。前面已经算好的会被跳过，所以追加一个 token 时
        // 这个循环实际只跑一次。
        for (int i = 0; i < n; i++) {
            if (nodes[i].layerOut == null) {
                computeNodeState(nodes[i], i + 1);
            }
        }
    }

    /**
     * 算一个位置在**每一层**的状态：K、V、和这一层对它的输出。
     *
     * @param n 这个位置在链上的序号 +1，也就是参与 attention 的前缀长度
     */
    private void computeNodeState(Context ctx, int n) {
        int dim = ModelConfig.DIM;
        int layers = ModelConfig.LAYERS;
        ctx.layerOut = new float[layers][dim];
        ctx.keys = new float[layers][dim];
        ctx.values = new float[layers][dim];

        // 从根到自己这 n 个位置，按时间顺序摆好
        Context[] prefix = prefixBuffer(n);
        Context cursor = ctx;
        for (int i = n - 1; i >= 0; i--) {
            prefix[i] = cursor;
            cursor = cursor.parent;
        }

        // 第 0 层的输入是这个 token 自己的嵌入，其余层的输入是上一层的输出
        float[] h = new float[dim];
        System.arraycopy(embed, ctx.token * dim, h, 0, dim);

        float[] z = scratch(bufZ, dim);
        bufZ = z;
        float[] q = scratch(bufQ, dim);
        bufQ = q;
        float[] out = scratch(bufOut, dim);
        bufOut = out;
        float[] tmp = scratch(bufTmp, dim);
        bufTmp = tmp;
        float[] ffn = scratch(bufFfn, ModelConfig.FFN);
        bufFfn = ffn;
        float[] attn = attnBuffer(n);
        float scale = (float) (1.0 / Math.sqrt(ModelConfig.HEAD_DIM));

        for (int l = 0; l < layers; l++) {
            // q = RoPE(Wq · LN1(h))
            layernorm(h, ln1g[l], ln1b[l], z);
            matvec(wq[l], z, q);
            applyRope(q, ctx.position);

            // 这一位自己的 K/V
            float[] k = new float[dim];
            matvec(wk[l], z, k);
            applyRope(k, ctx.position);
            float[] v = new float[dim];
            matvec(wv[l], z, v);
            ctx.keys[l] = k;
            ctx.values[l] = v;

            // 对本层的前缀做注意力。前缀里每一个位置的第 l 层 K/V 都必须已经算好 ——
            // 这由 ensureState 的顺序保证。
            java.util.Arrays.fill(out, 0f);
            for (int head = 0; head < ModelConfig.HEADS; head++) {
                int base = head * ModelConfig.HEAD_DIM;
                float max = Float.NEGATIVE_INFINITY;
                for (int i = 0; i < n; i++) {
                    float s = dotRange(q, prefix[i].keys[l], base, ModelConfig.HEAD_DIM) * scale;
                    attn[i] = s;
                    if (s > max) {
                        max = s;
                    }
                }
                float sum = 0f;
                for (int i = 0; i < n; i++) {
                    float e = (float) Math.exp(attn[i] - max);
                    attn[i] = e;
                    sum += e;
                }
                if (sum <= 0f) {
                    continue;
                }
                float inv = 1f / sum;
                for (int i = 0; i < n; i++) {
                    float w = attn[i] * inv;
                    if (w == 0f) {
                        continue;
                    }
                    float[] value = prefix[i].values[l];
                    for (int d = 0; d < ModelConfig.HEAD_DIM; d++) {
                        out[base + d] += w * value[base + d];
                    }
                }
            }

            // h = h + Wo·out
            matvec(wo[l], out, tmp);
            for (int i = 0; i < dim; i++) {
                h[i] += tmp[i];
            }

            // h = h + Wf2 · gelu(Wf1 · LN2(h))
            layernorm(h, ln2g[l], ln2b[l], z);
            matvec(wf1[l], z, ffn);
            for (int i = 0; i < ModelConfig.FFN; i++) {
                ffn[i] = gelu(ffn[i]);
            }
            matvec(wf2[l], ffn, tmp);
            for (int i = 0; i < dim; i++) {
                h[i] += tmp[i];
            }

            // 这一层的输出，下一层要用
            System.arraycopy(h, 0, ctx.layerOut[l], 0, dim);
        }

        // out = LNF(最后一层的输出)
        float[] result = new float[dim];
        layernorm(h, lnfg, lnfb, result);
        ctx.hidden = result;
    }

    // ------------------------------------------------------------ 前向 ----

    /**
     * 诊断用：算一次"预测点输出"被调了多少次、总共花多久。
     *
     * <p>次数本身就是指标 —— 一次解码里同一段上文只算一次（节点复用），所以
     * "调了几次"和"路径看了几条"之间的差就是复用挡掉的工作量。
     */
    public static boolean debugTiming;
    public static long debugContextCalls;
    public static long debugContextNanos;

    /**
     * 给一个 token 打分：**输出矩阵**里那一行与这个上文的输出向量做点积。
     *
     * 1.0.84 起和嵌入解绑。出厂时两行内容一样（所以结果和绑定版逐位相同），
     * 但在线学习只推 {@code output} 这一边，嵌入保持出厂状态。
     */
    public float score(Context ctx, int token) {
        if (ctx == null) {
            // 完全没有上文，连一个 token 都没有。模型没有可看的东西，返回 0
            // 让它"不表态" —— 调用方会把这一批 logits 做 log-softmax，全 0
            // 归一化之后每个候选拿到同样的加成，于是排序完全交给词频。
            return 0f;
        }
        ensureOutput(ctx);
        float[] h = ctx.hidden;
        int base = valid(token) * ModelConfig.DIM;
        float s0 = 0f;
        float s1 = 0f;
        float s2 = 0f;
        float s3 = 0f;
        int i = 0;
        for (; i + 4 <= ModelConfig.DIM; i += 4) {
            s0 += output[base + i] * h[i];
            s1 += output[base + i + 1] * h[i + 1];
            s2 += output[base + i + 2] * h[i + 2];
            s3 += output[base + i + 3] * h[i + 3];
        }
        for (; i < ModelConfig.DIM; i++) {
            s0 += output[base + i] * h[i];
        }
        return (s0 + s1) + (s2 + s3);
    }

    /** 批量打分。out 的长度不能小于 tokens 的长度。 */
    public void scores(Context ctx, int[] tokens, float[] out) {
        for (int i = 0; i < tokens.length; i++) {
            out[i] = score(ctx, tokens[i]);
        }
    }

    /**
     * 同一个上文上**把整个字表都打一遍分**，结果按下标写进 out。
     *
     * <p>和逐个调 {@link #score} 的区别只在循环的摆法：隐藏层算一次，之后就是一
     * 行一行的点积。逐个调的时候每次都要走一遍方法调用和外层循环，实测慢一个
     * 量级；这里七千个字的点积只是一百四十万次乘加，几毫秒的事。
     *
     * <p>联想要用它：联想得先知道"下一个字最可能是哪几个字"，才谈得上从词库里
     * 挑出以它们开头的词。
     */
    public void scoresAll(Context ctx, float[] out) {
        if (ctx == null) {
            java.util.Arrays.fill(out, 0f);
            return;
        }
        ensureOutput(ctx);
        float[] h = ctx.hidden;
        int dim = ModelConfig.DIM;
        int limit = Math.min(tokenCount, out.length);
        for (int t = 0; t < limit; t++) {
            int base = t * dim;
            float s0 = 0f;
            float s1 = 0f;
            float s2 = 0f;
            float s3 = 0f;
            int i = 0;
            for (; i + 4 <= dim; i += 4) {
                s0 += output[base + i] * h[i];
                s1 += output[base + i + 1] * h[i + 1];
                s2 += output[base + i + 2] * h[i + 2];
                s3 += output[base + i + 3] * h[i + 3];
            }
            for (; i < dim; i++) {
                s0 += output[base + i] * h[i];
            }
            out[t] = (s0 + s1) + (s2 + s3);
        }
    }

    /**
     * 在线学习一步：把 {@code token} 在输出矩阵里的那一行往"更像"的方向推一点，
     * 同时把它旁边那几个抢位置的往下压。
     *
     * **只动输出矩阵，嵌入和注意力层一个字节都不碰。** 这是 1.0.84 解绑的全部理由：
     * 一个词被上屏，说明"在这个上文之后它是对的"，那正是输出层该学的东西；而嵌入
     * 一动，token 表对应的语义会跟着漂，别处的手感会被一起改掉。
     *
     * 推上去的总量和压下去的总量相等（正样本 rate、负样本各 rate/n），所以各行的
     * 范数不会一路膨胀。
     *
     * @param negatives 负样本 token，调用方挑当前分最高的那几个别的候选最有效
     * @param rate      步长。大了会"学了就忘"，小了看不见效果，实测值见 ImeEngine
     */
    public void learn(Context ctx, int token, int[] negatives, float rate) {
        if (ctx == null || token < 0 || token >= tokenCount || rate <= 0f) {
            return;
        }
        ensureOutput(ctx);
        float[] h = ctx.hidden;
        int base = token * ModelConfig.DIM;

        // 更新前这一行的长度。更新完要把它缩放回同一个长度 —— **只转向、不变长**。
        //
        // 这一步是必需的：不做的话，一个反复上屏的词会让它那一行的模长一路涨，
        // 最后它给什么上文都打高分，把别的手感全压死。老实现靠"负样本把那部分
        // 压回去"来平衡，可负样本要挑得准；转向 + 归一更省事也更稳。
        double before = 0;
        for (int i = 0; i < ModelConfig.DIM; i++) {
            double v = output[base + i];
            before += v * v;
        }
        before = Math.sqrt(before);

        for (int i = 0; i < ModelConfig.DIM; i++) {
            output[base + i] += rate * h[i];
        }
        if (negatives != null && negatives.length > 0) {
            float share = rate / negatives.length;
            for (int neg : negatives) {
                if (neg < 0 || neg >= tokenCount || neg == token) {
                    continue;
                }
                int negBase = neg * ModelConfig.DIM;
                for (int i = 0; i < ModelConfig.DIM; i++) {
                    output[negBase + i] -= share * h[i];
                }
            }
        }

        double after = 0;
        for (int i = 0; i < ModelConfig.DIM; i++) {
            double v = output[base + i];
            after += v * v;
        }
        after = Math.sqrt(after);
        if (before > 1e-6 && after > 1e-6) {
            float scale = (float) (before / after);
            for (int i = 0; i < ModelConfig.DIM; i++) {
                output[base + i] *= scale;
            }
        }
        // 增量保存只认这几行：记下来，收键盘时把它们写出去就够了
        changedRows.add(token);
        if (negatives != null) {
            for (int neg : negatives) {
                if (neg >= 0 && neg < tokenCount && neg != token) {
                    changedRows.add(neg);
                }
            }
        }
    }

    /** 一个上下文末端作为预测点的输出。算过就留着，同一条链只算一次。 */
    private void ensureOutput(Context ctx) {
        if (ctx.hidden != null) {
            return;
        }
        long started = debugTiming ? System.nanoTime() : 0L;
        ensureState(ctx);
        if (debugTiming) {
            debugContextCalls++;
            debugContextNanos += System.nanoTime() - started;
        }
    }

    private Context[] nodesBuffer(int n) {
        if (bufNodes.length < n) {
            bufNodes = new Context[n];
        }
        return bufNodes;
    }

    /**
     * 算一个节点时用到的"从根到自己"的数组。
     *
     * 和 {@link #nodesBuffer} 分开是因为两者会在同一次调用里同时用到：
     * ensureState 先把自己收集的那份摆进 bufNodes，然后逐个调 computeNodeState，
     * 后者又要收集一遍。共用一个缓冲会把前者的内容覆盖掉。
     */
    private Context[] prefixBuffer(int n) {
        if (bufPrefix.length < n) {
            bufPrefix = new Context[n];
        }
        return bufPrefix;
    }

    private float[] attnBuffer(int n) {
        if (bufAttn.length < n) {
            bufAttn = new float[n];
        }
        return bufAttn;
    }

    private static float[] scratch(float[] buffer, int n) {
        return buffer.length >= n ? buffer : new float[n];
    }

    // -------------------------------------------------------- 基本算子 ----

    private static float dotRange(float[] a, float[] b, int from, int count) {
        float s0 = 0f;
        float s1 = 0f;
        float s2 = 0f;
        float s3 = 0f;
        int i = from;
        int end = from + count;
        for (; i + 4 <= end; i += 4) {
            s0 += a[i] * b[i];
            s1 += a[i + 1] * b[i + 1];
            s2 += a[i + 2] * b[i + 2];
            s3 += a[i + 3] * b[i + 3];
        }
        for (; i < end; i++) {
            s0 += a[i] * b[i];
        }
        return (s0 + s1) + (s2 + s3);
    }

    /**
     * 矩阵乘向量：out = W · x，W 是 out.length 行、x.length 列。
     *
     * <p>内层拆成 4 路互不依赖的部分和再相加。这是整个输入法最热的一段代码：
     * 每一步都往同一个 sum 上加的话，后一次加法必须等前一次算完，流水线只能
     * 干等。尾数误差在 1e-6 量级，不会影响候选顺序。
     */
    private static void matvec(float[] w, float[] x, float[] out) {
        int rows = out.length;
        int cols = x.length;
        for (int r = 0; r < rows; r++) {
            int base = r * cols;
            float s0 = 0f;
            float s1 = 0f;
            float s2 = 0f;
            float s3 = 0f;
            int c = 0;
            for (; c + 4 <= cols; c += 4) {
                s0 += w[base + c] * x[c];
                s1 += w[base + c + 1] * x[c + 1];
                s2 += w[base + c + 2] * x[c + 2];
                s3 += w[base + c + 3] * x[c + 3];
            }
            for (; c < cols; c++) {
                s0 += w[base + c] * x[c];
            }
            out[r] = (s0 + s1) + (s2 + s3);
        }
    }

    /** 层归一化，和训练侧的 layernorm 逐项对应（eps 必须是同一个数）。 */
    private static void layernorm(float[] x, float[] gain, float[] bias, float[] out) {
        int n = x.length;
        float mean = 0f;
        for (int i = 0; i < n; i++) {
            mean += x[i];
        }
        mean /= n;
        float var = 0f;
        for (int i = 0; i < n; i++) {
            float d = x[i] - mean;
            var += d * d;
        }
        var /= n;
        float inv = (float) (1.0 / Math.sqrt(var + ModelConfig.LAYER_NORM_EPS));
        for (int i = 0; i < n; i++) {
            out[i] = (x[i] - mean) * inv * gain[i] + bias[i];
        }
    }

    /** gelu 的 tanh 近似。精确版要 erf，两边容易写得不一样。常数在 ModelConfig 里。 */
    private static float gelu(float x) {
        float inner = ModelConfig.SQRT_2_OVER_PI
                * (x + ModelConfig.GELU_CUBIC * x * x * x);
        return 0.5f * x * (1f + (float) Math.tanh(inner));
    }

    /**
     * 旋转位置编码，只用相对距离。
     *
     * <p>每头的前后两半配对旋转，和预训练脚本的 {@code rope()} 一模一样。
     */
    private void applyRope(float[] vec, int position) {
        int half = ModelConfig.HEAD_DIM / 2;
        for (int head = 0; head < ModelConfig.HEADS; head++) {
            int base = head * ModelConfig.HEAD_DIM;
            for (int i = 0; i < half; i++) {
                double theta = position * ropeFreq[i];
                float c = (float) Math.cos(theta);
                float s = (float) Math.sin(theta);
                float x1 = vec[base + i];
                float x2 = vec[base + half + i];
                vec[base + i] = x1 * c - x2 * s;
                vec[base + half + i] = x1 * s + x2 * c;
            }
        }
    }

    // ------------------------------------------------- 给序列化用的视图 ----
    //
    // 1 层时代这些方法直接返回 float[]；3 层起每层一组，返回的第一维是层号，
    // 序列化按 0、1、2 的顺序写出去（见 ModelSerializer 和 pretrain.py 的
    // weight_order，两边必须一致）。
    //
    // 层数故意不另外存一个字段：它只能来自 ModelConfig.LAYERS，多存一份就多
    // 一个会漂的地方。

    float[] tokenEmbed() {
        return embed;
    }

    float[] outputWeights() {
        return output;
    }

    /**
     * 把输出矩阵里的一行整体写回去（读增量文件时用）。
     *
     * <p>在线学习只改这一种东西，所以"学过什么"完全可以只靠这几行表达：
     * 出厂模型只读，增量文件里存 {行号, 208 个浮点}，启动时覆盖上来。
     * 这样一次上屏只需要保存约 840 字节，而不是整份 17 MB。
     */
    void setOutputRow(int token, float[] values) {
        if (token < 0 || token >= tokenCount || values == null
                || values.length != ModelConfig.DIM) {
            return;
        }
        System.arraycopy(values, 0, output, token * ModelConfig.DIM, ModelConfig.DIM);
    }

    /** 输出矩阵的行数（= token 表大小），做增量文件的越界检查用。 */
    int outputRows() {
        return tokenCount;
    }

    /** 把某一行抄到 {@code into} 里，越界返回 false。 */
    boolean outputRow(int token, float[] into) {
        if (token < 0 || token >= tokenCount || into == null || into.length < ModelConfig.DIM) {
            return false;
        }
        System.arraycopy(output, token * ModelConfig.DIM, into, 0, ModelConfig.DIM);
        return true;
    }

    /**
     * 在线学习改动过的行号。增量保存就靠它 —— 只存这几行，不整份重写。
     *
     * <p>用同步集合：学习发生在主线程，落盘在后台线程，两边会同时碰。
     */
    private final java.util.Set<Integer> changedRows =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    java.util.Set<Integer> changedRows() {
        return changedRows;
    }

    /** 落盘之后清掉标记。 */
    void clearChangedRows() {
        changedRows.clear();
    }

    float[][] queryWeights() {
        return wq;
    }

    float[][] keyWeights() {
        return wk;
    }

    float[][] valueWeights() {
        return wv;
    }

    float[][] attnOutputWeights() {
        return wo;
    }

    float[][] attnNormGain() {
        return ln1g;
    }

    float[][] attnNormBias() {
        return ln1b;
    }

    float[][] ffnFirstWeights() {
        return wf1;
    }

    float[][] ffnSecondWeights() {
        return wf2;
    }

    float[][] ffnNormGain() {
        return ln2g;
    }

    float[][] ffnNormBias() {
        return ln2b;
    }

    float[] finalNormGain() {
        return lnfg;
    }

    float[] finalNormBias() {
        return lnfb;
    }

    /** 全部参数的绝对值之和，用于做健全性检查。 */
    public double weightMagnitude() {
        double sum = 0;
        for (float v : embed) {
            sum += Math.abs(v);
        }
        for (float v : output) {
            sum += Math.abs(v);
        }
        for (float[][] layers : new float[][][] {wq, wk, wv, wo, ln1g, ln1b, wf1, wf2, ln2g, ln2b}) {
            for (float[] block : layers) {
                for (float v : block) {
                    sum += Math.abs(v);
                }
            }
        }
        for (float v : lnfg) {
            sum += Math.abs(v);
        }
        for (float v : lnfb) {
            sum += Math.abs(v);
        }
        return sum;
    }
}
