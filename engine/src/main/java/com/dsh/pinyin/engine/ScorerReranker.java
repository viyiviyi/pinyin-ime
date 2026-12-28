package com.dsh.pinyin.engine;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

/**
 * 候选打分器（SCORER_* 结构）：上文编码一次，候选各自点积，输出一个标量。
 *
 * <p><b>和旧的 CandidateReranker 有什么不同。</b>旧的是自回归语言模型：把
 * [上文][拼音][候选1][候选2]… 拼成一条长序列，每个位置输出整个词表的分布，
 * 300 个候选就是 330 个 token、330×330 的自注意力。新的是纯打分器：
 * <ol>
 *   <li>上文 30 字过 3 层编码器，压成一个向量 —— <b>只算一次</b>；</li>
 *   <li>每个候选算成 64 维静态表示（字义 32 + 拼音 32）加 8 维匹配特征；</li>
 *   <li>上文向量 · 候选向量，一个点积给一个分。</li>
 * </ol>
 * 候选之间不互相看，分数互不影响，所以 300 个候选的耗时几乎等于 30 个。
 *
 * <p><b>职责划分</b>（用户口径）：词是什么由 token 表达；和上文搭不搭由这里算；
 * 有多常用走词库静态词频；用户偏好走 {@link LearningStore}。模型不碰后两样。
 */
public final class ScorerReranker {

    private static final byte[] MAGIC = {'P', 'S', 'C', '1'};
    private static final int VERSION = 1;

    private final int chars;
    private final int dim;
    private final int ffn;
    private final int layers;
    private final int heads;
    private final int headDim;
    private final int wordDim;
    private final int senseDim;
    private final int pinyinDim;
    private final int matchDim;
    private final int maxCtx;

    /** 字义表：[chars][senseDim] */
    private final float[] sense;
    /** 上文位置嵌入：[maxCtx][dim] */
    private final float[] pos;
    /** 每层：q/k/v/o 各 [dim][dim] */
    private final float[][] wq, wk, wv, wo;
    /** 每层：ln1 增益/偏置 */
    private final float[][] ln1g, ln1b;
    /** 每层：前馈 [ffn][dim] 与 [dim][ffn] */
    private final float[][] wf1, wf2;
    /** 每层：ln2 增益/偏置 */
    private final float[][] ln2g, ln2b;
    /** 末端 LayerNorm */
    private final float[] lnfg, lnfb;
    /** 打分头：[wordDim + matchDim][dim] */
    private final float[] head;
    private final float bias;

    private final PinyinVector pinyin;
    private final Vocabulary sceneVocabulary;
    /** 测试用：打开后逐层打印中间值，用来和 Python 对照定位偏差。 */
    private boolean debug;
    /** 词 → 注音，构造时从词库建一次。查不到就是 null。 */
    private final java.util.Map<String, String> wordPinyin;

    private ScorerReranker(Builder b) {
        this.chars = b.chars;
        this.dim = b.dim;
        this.ffn = b.ffn;
        this.layers = b.layers;
        this.heads = b.heads;
        this.headDim = b.headDim;
        this.wordDim = b.wordDim;
        this.senseDim = b.senseDim;
        this.pinyinDim = b.pinyinDim;
        this.matchDim = b.matchDim;
        this.maxCtx = b.maxCtx;
        this.sense = b.sense;
        this.pos = b.pos;
        this.wq = b.wq;
        this.wk = b.wk;
        this.wv = b.wv;
        this.wo = b.wo;
        this.ln1g = b.ln1g;
        this.ln1b = b.ln1b;
        this.wf1 = b.wf1;
        this.wf2 = b.wf2;
        this.ln2g = b.ln2g;
        this.ln2b = b.ln2b;
        this.lnfg = b.lnfg;
        this.lnfb = b.lnfb;
        this.head = b.head;
        this.bias = b.bias;
        this.pinyin = PinyinVector.create(b.pinyinSeed);
        this.sceneVocabulary = b.vocab;
        java.util.Map<String, String> map = new java.util.HashMap<>();
        if (b.dict != null) {
            for (PinyinDict.Entry e : b.dict.entries()) {
                // 同一个词有多条注音时取第一条（词库按词频排过，第一条最常用）
                if (!map.containsKey(e.word)) {
                    map.put(e.word, e.pinyin);
                }
            }
        }
        this.wordPinyin = map;
    }

    /**
     * 和 {@link CandidateReranker#score} 同签名，好让引擎直接换过来用。
     *
     * @param engineScores 引擎给的原始分（静态词频那一路）。**这里不用它** ——
     *                     用户的口径是"常用度归静态词频、搭配归模型"，两路分开
     *                     最后加权，所以模型不该再从原始分里学一遍常用度。
     */
    public float[] score(String context, String pinyin, java.util.List<String> words,
                         float[] engineScores) {
        return score(context, pinyin, words);
    }

    /**
     * 给一批候选打分。
     *
     * @param context     上文（汉字），越靠后的越新
     * @param typedPinyin 用户实际敲的那串字母，可以为空
     * @param words       候选词
     * @return 与 words 一一对应的分数；含词表外字符的给 {@link Float#NEGATIVE_INFINITY}
     */
    /** 测试用：打开逐层调试输出。 */
    public void setDebug(boolean on) {
        this.debug = on;
    }

    private static String fmt4(float[] v) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 4 && i < v.length; i++) {
            b.append(String.format("%.6f ", v[i]));
        }
        return b.toString();
    }

    /** 测试用：把一个候选的向量导出来，parity 时和 Python 逐位比。 */
    public float[] candidateVectorForTest(String word, String typed) {
        return candidateVector(word, typed);
    }

    /** 测试用：把上文编码结果导出来，parity 时和 Python 逐位比。 */
    public float[] contextVectorForTest(String context) {
        return encodeContext(context);
    }

    public float[] score(String context, String typedPinyin, List<String> words) {
        float[] out = new float[words.size()];
        java.util.Arrays.fill(out, Float.NEGATIVE_INFINITY);
        if (words.isEmpty()) {
            return out;
        }
        // 1) 上文编码一次 —— 不管多少候选都只跑这一遍
        float[] ctxVec = encodeContext(context);
        // 2) 打分头把上文向量投到候选空间
        // head 按 [输出=wordDim+matchDim][输入=dim] 存，和 PyTorch Linear 一致
        float[] proj = new float[wordDim + matchDim];
        for (int c = 0; c < proj.length; c++) {
            float sum = 0f;
            int base = c * dim;
            for (int d = 0; d < dim; d++) {
                sum += head[base + d] * ctxVec[d];
            }
            proj[c] = sum;
        }
        // 3) 每个候选一个点积
        for (int i = 0; i < words.size(); i++) {
            float[] cand = candidateVector(words.get(i), typedPinyin);
            if (cand == null) {
                continue;
            }
            float s = bias;
            for (int c = 0; c < proj.length; c++) {
                s += proj[c] * cand[c];
            }
            out[i] = s;
        }
        return out;
    }

    /**
     * 一个候选的向量：字义 + 拼音 + 匹配特征。
     *
     * @return null 表示这个词没有可用字（表外），调用方保留它的原位
     */
    private float[] candidateVector(String word, String typed) {
        float[] v = new float[wordDim + matchDim];
        int n = 0;
        // 按码点走，不能按 char：𠮷 这类字符占两个 char，逐个取会拿到孤立代理，
        // 拼出来是个乱七八糟的字符串，反倒可能命中某个表中项。
        for (int i = 0; i < word.length() && n < 8; ) {
            int cp = word.codePointAt(i);
            int step = Character.charCount(cp);
            i += step;
            int id = sceneVocabulary.idOf(new String(Character.toChars(cp)));
            // 表外字符会落到 UNKNOWN_ID（CHARS-1），不是 -1
            if (id < 0 || id >= ModelConfig.CHARS - 1) {
                continue;
            }
            for (int d = 0; d < senseDim; d++) {
                v[d] += sense[id * senseDim + d];
            }
            n++;
        }
        if (n == 0) {
            return null;
        }
        for (int d = 0; d < senseDim; d++) {
            v[d] /= n;
        }
        // 拼音段：词的注音（表里查不到就留 0）
        String wordPinyin = this.wordPinyin.get(word);
        if (wordPinyin != null && !wordPinyin.isEmpty()) {
            float[] py = averagePinyin(wordPinyin);
            System.arraycopy(py, 0, v, senseDim, pinyinDim);
        }
        // 匹配特征：敲的和这个词差多少
        float[] mf = MatchFeatures.of(typed, wordPinyin);
        System.arraycopy(mf, 0, v, wordDim, matchDim);
        return v;
    }

    private float[] averagePinyin(String wordPinyin) {
        String[] syl = wordPinyin.split("'");
        float[] acc = new float[pinyinDim];
        int n = 0;
        for (String s : syl) {
            if (s.isEmpty()) {
                continue;
            }
            float[] vec = pinyin.vectorOf(s);
            for (int d = 0; d < pinyinDim; d++) {
                acc[d] += vec[d];
            }
            n++;
        }
        if (n > 0) {
            for (int d = 0; d < pinyinDim; d++) {
                acc[d] /= n;
            }
        }
        return acc;
    }

    /** 上文 → [dim] 向量：字义 + 位置 → 3 层 → 末端 LN → 平均池化。 */
    private float[] encodeContext(String context) {
        // **序列长度固定成 maxCtx（64）**，和训练侧一模一样：
        // 训练时 ctx_ids 是 [B, 64]，句子从第 0 位开始放，后面全是 padding。
        // 这边如果按"实际字数"建序列，位置嵌入和平均池化的分母都会对不上，
        // 分数会整体漂 —— 而且不报错，只是排序莫名其妙。
        int capacity = maxCtx;
        String ctx = context == null ? "" : context;
        int take = Math.min(ctx.length(), capacity);
        int from = Math.max(0, ctx.length() - take);

        int[] ids = new int[capacity];
        boolean[] keep = new boolean[capacity];
        java.util.Arrays.fill(ids, ModelConfig.CHARS - 1);
        for (int i = 0; i < take; i++) {
            int id = sceneVocabulary.idOf(String.valueOf(ctx.charAt(from + i)));
            ids[i] = id;
            keep[i] = id >= 0 && id < ModelConfig.CHARS - 1;
        }

        float[][] h = new float[capacity][dim];
        for (int i = 0; i < capacity; i++) {
            int sid = Math.max(0, Math.min(ids[i], ModelConfig.CHARS - 1));
            for (int d = 0; d < senseDim; d++) {
                h[i][d] = sense[sid * senseDim + d];
            }
            for (int d = 0; d < dim; d++) {
                h[i][d] += pos[i * dim + d];
            }
        }
        for (int l = 0; l < layers; l++) {
            h = layer(h, capacity, keep, l);
        }
        // 末端 LN + 只在有效位上做平均池化
        float[] pooled = new float[dim];
        int used = 0;
        for (int i = 0; i < capacity; i++) {
            layerNorm(h[i], lnfg, lnfb);
            if (!keep[i]) {
                continue;
            }
            for (int d = 0; d < dim; d++) {
                pooled[d] += h[i][d];
            }
            used++;
        }
        if (used == 0) {
            // 没有可用上文：**不能返回全零**。
            // 全零过完打分头还是零，所有候选都会拿到同一个 bias —— 拼音段和
            // 匹配特征全被短路，这个打分器等于没接。这里用位置 0 的嵌入走一遍
            // 单 token 前向当锚点，让打分头保持非零投影。
            float[] anchor = new float[dim];
            for (int d = 0; d < dim; d++) {
                anchor[d] = pos[d];
            }
            for (int l = 0; l < layers; l++) {
                anchor = oneToken(anchor, l);
            }
            layerNorm(anchor, lnfg, lnfb);
            return anchor;
        }
        for (int d = 0; d < dim; d++) {
            pooled[d] /= used;
        }
        return pooled;
    }

    /**
     * 单 token 过一层。
     *
     * <p>序列里只有一个 token 时没有别人可看，自注意力退化成"把 V 原样搬过来"，
     * 所以这里省掉 softmax，只算 V → O 的投影。用来给"空上文"造一个非零的锚点。
     */
    private float[] oneToken(float[] h, int l) {
        float[] x = h.clone();
        layerNorm(x, ln1g[l], ln1b[l]);
        float[] v = new float[dim];
        for (int j = 0; j < dim; j++) {
            float sum = 0f;
            int base = j * dim;
            for (int d = 0; d < dim; d++) {
                sum += x[d] * wv[l][base + d];
            }
            v[j] = sum;
        }
        float[] o = new float[dim];
        for (int j = 0; j < dim; j++) {
            float sum = 0f;
            int base = j * dim;
            for (int d = 0; d < dim; d++) {
                sum += v[d] * wo[l][base + d];
            }
            o[j] = sum;
        }
        float[] out = new float[dim];
        for (int d = 0; d < dim; d++) {
            out[d] = h[d] + o[d];
        }
        float[] x2 = out.clone();
        layerNorm(x2, ln2g[l], ln2b[l]);
        float[] mid = new float[ffn];
        for (int j = 0; j < ffn; j++) {
            float sum = 0f;
            int base = j * dim;
            for (int d = 0; d < dim; d++) {
                sum += x2[d] * wf1[l][base + d];
            }
            mid[j] = gelu(sum);
        }
        for (int j = 0; j < dim; j++) {
            float sum = 0f;
            int base = j * ffn;
            for (int d = 0; d < ffn; d++) {
                sum += mid[d] * wf2[l][base + d];
            }
            out[j] += sum;
        }
        return out;
    }

    private float[][] layer(float[][] h, int n, boolean[] keep, int l) {
        // pre-norm 自注意力
        float[][] x = new float[n][dim];
        for (int i = 0; i < n; i++) {
            System.arraycopy(h[i], 0, x[i], 0, dim);
            layerNorm(x[i], ln1g[l], ln1b[l]);
        }
        float[][] q = new float[n][dim];
        float[][] k = new float[n][dim];
        float[][] v = new float[n][dim];
        project(x, q, wq[l], n);
        project(x, k, wk[l], n);
        project(x, v, wv[l], n);
        float[][] att = new float[n][dim];
        float scale = (float) (1.0 / Math.sqrt(headDim));
        float[] scores = new float[n];
        for (int i = 0; i < n; i++) {
            for (int hd = 0; hd < heads; hd++) {
                int base = hd * headDim;
                // **双向注意力**：上文是完整的一句话，每个位置都能看到整句，
                // 不做因果屏蔽。训练脚本里就是这么算的（att 只有 padding mask），
                // 这里加了因果就会和训练侧对不上 —— 第 0 个位置只能看自己，
                // 整句的语义传不过去。
                float max = Float.NEGATIVE_INFINITY;
                for (int j = 0; j < n; j++) {
                    if (keep != null && !keep[j]) {
                        scores[j] = Float.NEGATIVE_INFINITY;
                        continue;
                    }
                    float dot = 0f;
                    for (int d = 0; d < headDim; d++) {
                        dot += q[i][base + d] * k[j][base + d];
                    }
                    scores[j] = dot * scale;
                    if (scores[j] > max) {
                        max = scores[j];
                    }
                }
                float sum = 0f;
                for (int j = 0; j < n; j++) {
                    if (Float.isInfinite(scores[j])) {
                        continue;
                    }
                    scores[j] = (float) Math.exp(scores[j] - max);
                    sum += scores[j];
                }
                if (sum <= 0f) {
                    sum = 1f;
                }
                for (int j = 0; j < n; j++) {
                    if (Float.isInfinite(scores[j])) {
                        continue;
                    }
                    float w = scores[j] / sum;
                    for (int d = 0; d < headDim; d++) {
                        att[i][base + d] += w * v[j][base + d];
                    }
                }
            }
        }
        float[][] out = new float[n][dim];
        project(att, out, wo[l], n);
        for (int i = 0; i < n; i++) {
            for (int d = 0; d < dim; d++) {
                h[i][d] += out[i][d];
            }
        }
        // pre-norm 前馈
        for (int i = 0; i < n; i++) {
            System.arraycopy(h[i], 0, x[i], 0, dim);
            layerNorm(x[i], ln2g[l], ln2b[l]);
        }
        float[][] mid = new float[n][ffn];
        project(x, mid, wf1[l], n);
        for (int i = 0; i < n; i++) {
            for (int d = 0; d < ffn; d++) {
                mid[i][d] = gelu(mid[i][d]);
            }
        }
        float[][] ff = new float[n][dim];
        project(mid, ff, wf2[l], n);
        for (int i = 0; i < n; i++) {
            for (int d = 0; d < dim; d++) {
                h[i][d] += ff[i][d];
            }
        }
        return h;
    }

    /**
     * out = x · Wᵀ，W 按 **[输出维度][输入维度]** 存 —— 和 PyTorch 的
     * {@code nn.Linear.weight} 布局一致。
     *
     * <p>这条不写清楚会出大问题：方阵（128×128）转不转置看不出区别，
     * 但前馈是 512×128、打分头是 72×128，转错了照样能跑、分数也是"某种数"，
     * 只是全错。所以单独写在文档里，并且有 parity 测试守着。
     */
    private static void project(float[][] x, float[][] out, float[] w, int n) {
        int in = x[0].length;
        int o = out[0].length;
        for (int i = 0; i < n; i++) {
            float[] xi = x[i];
            float[] oi = out[i];
            for (int j = 0; j < o; j++) {
                float sum = 0f;
                int base = j * in;
                for (int d = 0; d < in; d++) {
                    sum += xi[d] * w[base + d];
                }
                oi[j] = sum;
            }
        }
    }

    private static void layerNorm(float[] x, float[] gain, float[] bias) {
        int n = x.length;
        float mean = 0f;
        for (float v : x) {
            mean += v;
        }
        mean /= n;
        float var = 0f;
        for (float v : x) {
            float d = v - mean;
            var += d * d;
        }
        var /= n;
        float inv = (float) (1.0 / Math.sqrt(var + 1e-5));
        for (int i = 0; i < n; i++) {
            x[i] = (x[i] - mean) * inv * gain[i] + bias[i];
        }
    }

    private static float gelu(float x) {
        return (float) (0.5 * x * (1 + Math.tanh(0.7978845608 * (x + 0.044715 * x * x * x))));
    }

    // ------------------------------------------------------------ 文件 ----

    public static ScorerReranker load(InputStream raw, Vocabulary vocab, PinyinDict dict)
            throws IOException {
        DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(raw, 1 << 16));
        byte[] magic = new byte[4];
        in.readFully(magic);
        for (int i = 0; i < 4; i++) {
            if (magic[i] != MAGIC[i]) {
                throw new IOException("不是打分器模型文件（期望 PSC1）");
            }
        }
        int version = in.readUnsignedShort();
        if (version != VERSION) {
            throw new IOException("打分器模型版本不支持：" + version);
        }
        Builder b = new Builder();
        b.vocab = vocab;
        b.dict = dict;
        b.chars = in.readInt();
        b.dim = in.readInt();
        b.ffn = in.readInt();
        b.layers = in.readInt();
        b.heads = in.readInt();
        b.headDim = in.readInt();
        b.wordDim = in.readInt();
        b.senseDim = in.readInt();
        b.pinyinDim = in.readInt();
        b.matchDim = in.readInt();
        b.maxCtx = in.readInt();
        b.pinyinSeed = in.readLong();

        b.sense = readFloats(in, b.chars * b.senseDim);
        b.pos = readFloats(in, b.maxCtx * b.dim);
        b.wq = new float[b.layers][];
        b.wk = new float[b.layers][];
        b.wv = new float[b.layers][];
        b.wo = new float[b.layers][];
        b.ln1g = new float[b.layers][];
        b.ln1b = new float[b.layers][];
        b.wf1 = new float[b.layers][];
        b.wf2 = new float[b.layers][];
        b.ln2g = new float[b.layers][];
        b.ln2b = new float[b.layers][];
        for (int l = 0; l < b.layers; l++) {
            b.wq[l] = readFloats(in, b.dim * b.dim);
            b.wk[l] = readFloats(in, b.dim * b.dim);
            b.wv[l] = readFloats(in, b.dim * b.dim);
            b.wo[l] = readFloats(in, b.dim * b.dim);
            b.ln1g[l] = readFloats(in, b.dim);
            b.ln1b[l] = readFloats(in, b.dim);
            b.wf1[l] = readFloats(in, b.ffn * b.dim);
            b.wf2[l] = readFloats(in, b.dim * b.ffn);
            b.ln2g[l] = readFloats(in, b.dim);
            b.ln2b[l] = readFloats(in, b.dim);
        }
        b.lnfg = readFloats(in, b.dim);
        b.lnfb = readFloats(in, b.dim);
        b.head = readFloats(in, (b.wordDim + b.matchDim) * b.dim);
        b.bias = in.readFloat();
        return new ScorerReranker(b);
    }

    private static float[] readFloats(DataInputStream in, int count) throws IOException {
        float[] out = new float[count];
        byte[] buf = new byte[4];
        for (int i = 0; i < count; i++) {
            in.readFully(buf);
            out[i] = ByteBuffer.wrap(buf).order(ByteOrder.BIG_ENDIAN).getFloat();
        }
        return out;
    }

    private static final class Builder {
        int chars, dim, ffn, layers, heads, headDim;
        int wordDim, senseDim, pinyinDim, matchDim, maxCtx;
        long pinyinSeed;
        float[] sense, pos, head, lnfg, lnfb;
        Vocabulary vocab;
        PinyinDict dict;
        float bias;
        float[][] wq, wk, wv, wo, ln1g, ln1b, wf1, wf2, ln2g, ln2b;
    }
}
