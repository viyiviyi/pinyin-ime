package com.dsh.pinyin.engine;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 候选重排器：一次前向给一批候选打分，按"上下文下哪个更像"重排。
 *
 * <p>它只做排序，不产生候选 —— 候选集合由词库与切分算法给出，它负责把那批
 * 候选按上下文排对。和前一个被拿掉的拼音生成模型的分工正好相反：那个是
 * "用模型造候选"（26MB、一次前向几十毫秒），这个是"只给已有候选排队"。
 *
 * <p>训练目标就是"选哪个"：输入
 * <pre>
 *   [上文汉字…][SEP][用户敲的拼音字母][SEP][候选1的字][END][候选2的字][END]…
 * </pre>
 * 每个 {@code END} 位置出一个标量，同一批候选做 softmax，正确候选的那一项是目标。
 * 所以模型没有"预测下一个字"这条路可走，学的就是候选之间的相对次序。
 *
 * <h2>为什么自带词表</h2>
 *
 * <p>它是用 {@code pretrain_pinyin.build_vocab} 训的，而主语言模型用的词表在
 * 标点那一段和它不是同一份（Python 读 Java 源码的 PUNCT 时被转义符截断，少读了
 * 10 个标点，汉字空间与占位符编号因此都差了一截）。两套词表混用，hash 永远对不上，
 * 硬对上去还会让 id 错位。所以权重文件里原样带了一份自己的 token 表，这里按它
 * 编码，不碰 {@link Vocabulary}。
 *
 * <p>v3 的输入里没有拼音，所以"打错了一个字母"这种信息它看不到，只能靠上文和
 * 词频，实测不如词库先验。v4 把用户敲的字母喂进去（{@link #score(String, String,
 * List)}），"这个候选和敲的字母对不对得上"才成为它必须判断的事；训练目标也改成
 * "正确候选排第一、与它同音的排在其他候选之前"。
 */
public final class CandidateReranker {

    private static final int MAGIC = 0x52524E31; // 'RRN1'
    /** v3 = 只有 [上文][候选]；v4 = 中间多一段 [拼音]。布局相同，词表在文件里。 */
    private static final int VERSION_MIN = 3;
    private static final int VERSION_MAX = 4;

    /**
     * 原生前向能不能用。
     *
     * <p>Java 版一次前向在手机上要一秒级（标量、没有 SIMD），所以随包带了一份
     * C 实现（{@link #nativeScore}，NEON 的 vmlaq_f32）。桌面 JVM 上没有这个
     * .so，自动退回 Java 版 —— 两条路算出来的分数必须一致，parity 测试守着。
     */
    private static final boolean NATIVE;
    static {
        boolean ok;
        try {
            System.loadLibrary("reranker");
            ok = true;
        } catch (Throwable e) {
            ok = false;
        }
        NATIVE = ok;
    }

    /**
     * 诊断信息往哪写。
     *
     * <p>引擎是纯 Java 模块，不能直接调 {@code android.util.Log}；而 Android 10 之后
     * stdout/stderr 不再进 logcat，所以自检的结论（包括两条路的耗时）必须由宿主
     * 注入一个出口。输入法启动时把它接到 Log 上，桌面测试不接，什么也不打。
     */
    public interface Logger {
        void log(String message);
    }

    private static volatile Logger logger;

    public static void setLogger(Logger sink) {
        logger = sink;
    }

    private static void note(String message) {
        Logger sink = logger;
        if (sink != null) {
            sink.log(message);
        }
    }

    private static native long nativeInit(byte[] model);
    private static native float[] nativeScore(long handle, int[] seq, int[] selPos);
    private static native void nativeRelease(long handle);

    private final int dim;
    private final int heads;
    private final int headDim;
    private final int layers;
    private final int ffn;
    private final int sepId;
    private final int endId;

    /** 它自己的 token 表：字符 → 下标。表外字符没有编号，候选会被跳过。 */
    private final Map<Character, Integer> charIds;

    private final float[] embed;
    private final float[] scoreW;
    private final float[][] wq;
    private final float[][] wk;
    private final float[][] wv;
    private final float[][] wo;
    private final float[][] wf1;
    private final float[][] wf2;
    private final float[][] ln1g;
    private final float[][] ln1b;
    private final float[][] ln2g;
    private final float[][] ln2b;
    private final float[] lnfg;
    private final float[] lnfb;
    private final float[] invFreq;
    /** 原生权重的句柄；0 表示走 Java 前向。 */
    private long nativeHandle;
    /** 原生前向自检过没有（见 {@link #checkNative}）。 */
    private boolean nativeChecked;

    private CandidateReranker(int dim, int heads, int layers, int ffn, int sepId, int endId,
                              Map<Character, Integer> charIds, float[] embed, float[] scoreW,
                              float[][] wq, float[][] wk, float[][] wv, float[][] wo,
                              float[][] wf1, float[][] wf2, float[][] ln1g,
                              float[][] ln1b, float[][] ln2g, float[][] ln2b,
                              float[] lnfg, float[] lnfb, float[] invFreq,
                              long nativeHandle) {
        this.dim = dim;
        this.heads = heads;
        this.headDim = dim / heads;
        this.layers = layers;
        this.ffn = ffn;
        this.sepId = sepId;
        this.endId = endId;
        this.charIds = charIds;
        this.embed = embed;
        this.scoreW = scoreW;
        this.wq = wq;
        this.wk = wk;
        this.wv = wv;
        this.wo = wo;
        this.wf1 = wf1;
        this.wf2 = wf2;
        this.ln1g = ln1g;
        this.ln1b = ln1b;
        this.ln2g = ln2g;
        this.ln2b = ln2b;
        this.lnfg = lnfg;
        this.lnfb = lnfb;
        this.invFreq = invFreq;
        this.nativeHandle = nativeHandle;
    }

    /** 读取 v3 权重文件（自带词表 + fp16 权重）。 */
    public static CandidateReranker load(InputStream in) throws IOException {
        byte[] data = readAll(in);
        if (data.length < 34) {
            throw new IOException("重排器文件太小");
        }
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
        if (buf.getInt() != MAGIC) {
            throw new IOException("不是 RRN1 文件");
        }
        int version = buf.getShort() & 0xFFFF;
        if (version < VERSION_MIN || version > VERSION_MAX) {
            throw new IOException("不认识的重排器版本 " + version);
        }
        int nTokens = buf.getInt();
        int dim = buf.getInt();
        int heads = buf.getInt();
        int layers = buf.getInt();
        int ffn = buf.getInt();
        int sepId = buf.getInt();
        int endId = buf.getInt();
        int tokenCount = buf.getInt();
        if (tokenCount != nTokens) {
            throw new IOException("token 表长度对不上：" + tokenCount + " vs " + nTokens);
        }
        Map<Character, Integer> charIds = new HashMap<>(tokenCount * 2);
        for (int i = 0; i < tokenCount; i++) {
            int length = buf.getShort() & 0xFFFF;
            if (buf.remaining() < length) {
                throw new EOFException("token 表被截断");
            }
            byte[] raw = new byte[length];
            buf.get(raw);
            String token = new String(raw, java.nio.charset.StandardCharsets.UTF_8);
            if (token.length() == 1) {
                charIds.put(token.charAt(0), i);
            }
        }

        int chars = nTokens + 1; // 训练时 E 的行数比 token 数多一行
        Reader reader = new Reader(data, buf.position());
        float[] embed = reader.read(chars * dim);
        float[] scoreW = reader.read(dim);
        float[][] wq = new float[layers][];
        float[][] wk = new float[layers][];
        float[][] wv = new float[layers][];
        float[][] wo = new float[layers][];
        float[][] wf1 = new float[layers][];
        float[][] wf2 = new float[layers][];
        float[][] ln1g = new float[layers][];
        float[][] ln1b = new float[layers][];
        float[][] ln2g = new float[layers][];
        float[][] ln2b = new float[layers][];
        for (int l = 0; l < layers; l++) {
            wq[l] = reader.read(dim * dim);
            wk[l] = reader.read(dim * dim);
            wv[l] = reader.read(dim * dim);
            wo[l] = reader.read(dim * dim);
            wf1[l] = reader.read(ffn * dim);
            wf2[l] = reader.read(dim * ffn);
            ln1g[l] = reader.read(dim);
            ln1b[l] = reader.read(dim);
            ln2g[l] = reader.read(dim);
            ln2b[l] = reader.read(dim);
        }
        float[] lnfg = reader.read(dim);
        float[] lnfb = reader.read(dim);

        // RoPE 的频率表：头维的一半，和训练脚本一个公式（ROPE_BASE = 10000）
        float[] invFreq = new float[dim / heads / 2];
        for (int i = 0; i < invFreq.length; i++) {
            invFreq[i] = (float) (1.0 / Math.pow(10000.0, (2.0 * i) / (dim / heads)));
        }
        // 交给原生一份原始字节：它自己解析权重，之后每次前向就不用再搬 5.8MB
        long nativeHandle = NATIVE ? nativeInit(data) : 0L;
        CandidateReranker created = new CandidateReranker(dim, heads, layers, ffn, sepId,
                endId, charIds, embed, scoreW, wq, wk, wv, wo, wf1, wf2, ln1g, ln1b,
                ln2g, ln2b, lnfg, lnfb, invFreq, nativeHandle);
        // 一挂上就先自检：真机上 Java 与原生两条路的分数必须一致，顺便把两条路的
        // 耗时打出来（用 logcat 能看到）。桌面上没有这个 .so，不会走到这里。
        created.checkNative();
        return created;
    }

    /**
     * 给一批候选打分。
     *
     * @param context 上文（汉字），越靠后的越新
     * @param words   候选词
     * @return 与 words 一一对应的分数；含词表外字符的候选给
     *         {@link Float#NEGATIVE_INFINITY}，调用方让它留在原位
     */
    public float[] score(String context, List<String> words) {
        return score(context, null, words);
    }

    /**
     * 给一批候选打分（带拼音）。
     *
     * @param context 上文（汉字），越靠后的越新
     * @param pinyin  用户实际敲的那串字母（可以带错）
     * @param words   候选词
     * @return 与 words 一一对应的分数；含词表外字符的候选给
     *         {@link Float#NEGATIVE_INFINITY}，调用方让它留在原位
     */
    public float[] score(String context, String pinyin, List<String> words) {
        return score(context, pinyin, words, null);
    }

    /** 引擎分 → 档位 token 的公式，和训练脚本的 bucket_of 必须一致。 */
    private static final float BUCKET_MIN = 1.0f;
    private static final float BUCKET_WIDTH = 2.0f;
    private static final int BUCKET_COUNT = 10;

    /**
     * 给一批候选打分（带拼音和引擎分档位）。
     *
     * <p>顺序会被打乱，但"引擎给它的原始分"必须让模型看见：候选词常见不常见，
     * 词频表最清楚，模型不该从零去学。档位是那个分数的粗粒度表示（10 档），
     * 一个 token 就能带上。
     *
     * @param engineScores 与 words 对齐的引擎原始分；null 表示不带这个信息
     */
    public float[] score(String context, String pinyin, List<String> words,
                         float[] engineScores) {
        if (!nativeChecked) {
            checkNative();
        }
        float[] out = new float[words.size()];
        java.util.Arrays.fill(out, Float.NEGATIVE_INFINITY);
        if (words.isEmpty()) {
            return out;
        }
        int[] ctx = encode(context);
        if (ctx == null) {
            ctx = new int[0];
        }
        int[] py = encodePinyin(pinyin);
        // 序列：[上文][SEP][拼音][SEP][候选1][END][候选2][END]…
        int length = ctx.length + 2 + py.length;
        int[] seq = new int[length + words.size() * 6];
        int at = 0;
        for (int token : ctx) {
            seq[at++] = token;
        }
        seq[at++] = sepId;
        for (int token : py) {
            seq[at++] = token;
        }
        seq[at++] = sepId;
        int[] ends = new int[words.size()];
        for (int w = 0; w < words.size(); w++) {
            int[] word = encode(words.get(w));
            if (word == null || word.length == 0) {
                ends[w] = -1;
                continue;
            }
            if (at + word.length + 2 > seq.length) {
                seq = java.util.Arrays.copyOf(seq, seq.length * 2);
            }
            // 每个候选前面挂一个引擎分档位 token。
            int bucket = engineScores == null ? 0 : bucketOf(engineScores[w]);
            Integer bucketId = charIds.get(Character.forDigit(bucket, 10));
            seq[at++] = bucketId == null ? sepId : bucketId;
            for (int token : word) {
                seq[at++] = token;
            }
            ends[w] = at;
            seq[at++] = endId;
        }
        int len = at;
        int[] trimmed = java.util.Arrays.copyOf(seq, len);
        boolean[] sel = new boolean[len];
        for (int e : ends) {
            if (e >= 0) {
                sel[e] = true;
            }
        }
        int[] selPos = new int[ends.length];
        int nSel = 0;
        for (int i = 0; i < ends.length; i++) {
            if (ends[i] >= 0) {
                selPos[nSel++] = ends[i];
            }
        }
        selPos = java.util.Arrays.copyOf(selPos, nSel);
        float[] scores;
        if (nativeHandle != 0L) {
            scores = nativeScore(nativeHandle, trimmed, selPos);
        } else {
            scores = forward(trimmed, sel);
        }
        int[] pos = new int[len];
        int k = 0;
        for (int i = 0; i < len; i++) {
            if (sel[i]) {
                pos[k++] = i;
            }
        }
        // 按出现顺序填回（含表外字符的候选保持 -INF）
        int index = 0;
        for (int w = 0; w < words.size(); w++) {
            if (ends[w] >= 0) {
                out[w] = scores[index++];
            }
        }
        return out;
    }

    /**
     * 原生前向第一次上阵之前，拿同一批候选和 Java 版对一遍。
     *
     * <p>C 实现里任何一个 transpose、mask、half→float 的细节写错，都不会抛异常，
     * 只会把候选顺序排乱 —— 桌面上跑的是 Java 版（没有这个 .so），CI 抓不到。
     * 所以让它在真机上第一次调用时自己验一次：分数对不上就把 native 关掉，
     * 退回 Java（慢，但结果对）。
     */
    private void checkNative() {
        nativeChecked = true;
        if (nativeHandle == 0L) {
            return;
        }
        List<String> words = java.util.Arrays.asList("你好", "今天", "明天", "我们");
        String context = "今天天气不错";
        int[] ctx = encode(context);
        if (ctx == null) {
            ctx = new int[0];
        }
        int[] py = encodePinyin("jintiantianqibucuo");
        int length = ctx.length + 2 + py.length;
        for (String word : words) {
            length += word.length() + 2;   // 引擎分档位 + END
        }
        int[] seq = new int[length];
        int[] selPos = new int[words.size()];
        int at = 0;
        for (int token : ctx) {
            seq[at++] = token;
        }
        seq[at++] = sepId;
        for (int token : py) {
            seq[at++] = token;
        }
        seq[at++] = sepId;
        for (int w = 0; w < words.size(); w++) {
            int[] word = encode(words.get(w));
            if (word == null) {
                nativeChecked = true;
                return;
            }
            Integer bucketId = charIds.get('0');
            seq[at++] = bucketId == null ? sepId : bucketId;
            for (int token : word) {
                seq[at++] = token;
            }
            selPos[w] = at;
            seq[at++] = endId;
        }
        boolean[] sel = new boolean[at];
        for (int p : selPos) {
            sel[p] = true;
        }
        int[] trimmed = java.util.Arrays.copyOf(seq, at);
        long t0 = System.nanoTime();
        float[] javaScores = forward(trimmed, sel);
        long t1 = System.nanoTime();
        float[] nativeScores = nativeScore(nativeHandle, trimmed, selPos);
        long t2 = System.nanoTime();
        float diff = 0f;
        for (int i = 0; i < javaScores.length; i++) {
            diff = Math.max(diff, Math.abs(javaScores[i] - nativeScores[i]));
        }
        note("重排器前向对比：java " + (t1 - t0) / 1_000_000.0
                + " 毫秒，native " + (t2 - t1) / 1_000_000.0 + " 毫秒，最大误差 " + diff);
        if (nativeScores == null || nativeScores.length != javaScores.length) {
            nativeHandle = 0L;
            note("重排器原生前向自检失败（长度不符），回退 Java");
            return;
        }
        float worst = 0f;
        for (int i = 0; i < javaScores.length; i++) {
            worst = Math.max(worst, Math.abs(javaScores[i] - nativeScores[i]));
        }
        if (worst > 0.05f) {
            nativeHandle = 0L;
            note("重排器原生前向自检失败（最大误差 " + worst + "），回退 Java");
        }
    }

    private static int bucketOf(float score) {
        int index = (int) ((score - BUCKET_MIN) / BUCKET_WIDTH);
        if (index < 0) {
            index = 0;
        }
        if (index >= BUCKET_COUNT) {
            index = BUCKET_COUNT - 1;
        }
        return index;
    }

    /**
     * 拼音串编码：表外字符（撇号、数字）直接跳过，不是"整段作废"。
     *
     * <p>训练时 {@code build_tokens} 只有 26 个字母和汉字，导出数据里的撇号在
     * Python 侧被 {@code if c in ids} 过滤掉了 —— 两边必须同一个口径。
     */
    private int[] encodePinyin(String pinyin) {
        if (pinyin == null || pinyin.isEmpty()) {
            return new int[0];
        }
        int[] ids = new int[pinyin.length()];
        int n = 0;
        for (int i = 0; i < pinyin.length(); i++) {
            Integer id = charIds.get(pinyin.charAt(i));
            if (id != null) {
                ids[n++] = id;
            }
        }
        return java.util.Arrays.copyOf(ids, n);
    }

    /** 把一个字符串编码成 token 下标；含表外字符返回 null。 */
    private int[] encode(String text) {
        if (text == null || text.isEmpty()) {
            return new int[0];
        }
        int[] ids = new int[text.length()];
        for (int i = 0; i < text.length(); i++) {
            Integer id = charIds.get(text.charAt(i));
            if (id == null) {
                return null;
            }
            ids[i] = id;
        }
        return ids;
    }

    /** 一次完整前向（双向注意力，和训练时一致）。 */
    float[] forward(int[] seq, boolean[] sel) {
        int len = seq.length;
        float[] h = new float[len * dim];
        for (int i = 0; i < len; i++) {
            int id = seq[i];
            System.arraycopy(embed, id * dim, h, i * dim, dim);
        }

        float[] z = new float[len * dim];
        float[] q = new float[len * dim];
        float[] k = new float[len * dim];
        float[] v = new float[len * dim];
        float[] att = new float[len * dim];
        float[] tmp = new float[len * dim];
        float[] ffnBuf = new float[len * ffn];

        for (int l = 0; l < layers; l++) {
            for (int i = 0; i < len; i++) {
                layerNorm(h, i * dim, ln1g[l], ln1b[l], z, i * dim);
            }
            linear(z, len, dim, wq[l], dim, q);
            linear(z, len, dim, wk[l], dim, k);
            linear(z, len, dim, wv[l], dim, v);
            rope(q, len);
            rope(k, len);
            attention(q, k, v, len, att);
            linear(att, len, dim, wo[l], dim, tmp);
            for (int i = 0; i < len * dim; i++) {
                h[i] += tmp[i];
            }

            for (int i = 0; i < len; i++) {
                layerNorm(h, i * dim, ln2g[l], ln2b[l], z, i * dim);
            }
            linear(z, len, dim, wf1[l], ffn, ffnBuf);
            for (int i = 0; i < len * ffn; i++) {
                ffnBuf[i] = gelu(ffnBuf[i]);
            }
            linear(ffnBuf, len, ffn, wf2[l], dim, tmp);
            for (int i = 0; i < len * dim; i++) {
                h[i] += tmp[i];
            }
        }

        for (int i = 0; i < len; i++) {
            layerNorm(h, i * dim, lnfg, lnfb, z, i * dim);
        }
        int count = 0;
        for (boolean b : sel) {
            if (b) {
                count++;
            }
        }
        float[] out = new float[count];
        int o = 0;
        for (int i = 0; i < len; i++) {
            if (!sel[i]) {
                continue;
            }
            float sum = 0f;
            for (int d = 0; d < dim; d++) {
                sum += z[i * dim + d] * scoreW[d];
            }
            out[o++] = sum;
        }
        return out;
    }

    private void rope(float[] x, int len) {
        int half = headDim / 2;
        for (int pos = 0; pos < len; pos++) {
            for (int hd = 0; hd < heads; hd++) {
                int base = pos * dim + hd * headDim;
                for (int i = 0; i < half; i++) {
                    double angle = pos * (double) invFreq[i];
                    float cos = (float) Math.cos(angle);
                    float sin = (float) Math.sin(angle);
                    float a = x[base + i];
                    float b = x[base + half + i];
                    x[base + i] = a * cos - b * sin;
                    x[base + half + i] = a * sin + b * cos;
                }
            }
        }
    }

    private void attention(float[] q, float[] k, float[] v, int len, float[] out) {
        float scale = (float) (1.0 / Math.sqrt(headDim));
        float[] scores = new float[len];
        for (int pos = 0; pos < len; pos++) {
            for (int hd = 0; hd < heads; hd++) {
                int qBase = pos * dim + hd * headDim;
                for (int t = 0; t < len; t++) {
                    int kBase = t * dim + hd * headDim;
                    float sum = 0f;
                    for (int d = 0; d < headDim; d++) {
                        sum += q[qBase + d] * k[kBase + d];
                    }
                    scores[t] = sum * scale;
                }
                softmax(scores, len);
                int oBase = pos * dim + hd * headDim;
                for (int d = 0; d < headDim; d++) {
                    float sum = 0f;
                    for (int t = 0; t < len; t++) {
                        sum += scores[t] * v[t * dim + hd * headDim + d];
                    }
                    out[oBase + d] = sum;
                }
            }
        }
    }

    /** out = in(rows×inDim) × W(outDim×inDim)^T。W 行主序，一行是一个输出维。 */
    private static void linear(float[] in, int rows, int inDim, float[] w, int outDim,
                               float[] out) {
        // 手工四路累加。浮点加法不能重排，一条 sum 会把每次乘加串成依赖链，
        // 一个周期只能等一次 —— 分开四条链才能让 CPU 的乘法单元跑满。实测在
        // 这段代码上快 1.6 倍左右（Android 上的 ART 同样受益，它也不会自动
        // 把这种点积向量化）。
        for (int r = 0; r < rows; r++) {
            int inBase = r * inDim;
            int outBase = r * outDim;
            for (int o = 0; o < outDim; o++) {
                int wBase = o * inDim;
                float s0 = 0f;
                float s1 = 0f;
                float s2 = 0f;
                float s3 = 0f;
                int i = 0;
                for (; i + 3 < inDim; i += 4) {
                    s0 += in[inBase + i] * w[wBase + i];
                    s1 += in[inBase + i + 1] * w[wBase + i + 1];
                    s2 += in[inBase + i + 2] * w[wBase + i + 2];
                    s3 += in[inBase + i + 3] * w[wBase + i + 3];
                }
                for (; i < inDim; i++) {
                    s0 += in[inBase + i] * w[wBase + i];
                }
                out[outBase + o] = (s0 + s1) + (s2 + s3);
            }
        }
    }

    private static void layerNorm(float[] x, int offset, float[] gain, float[] bias,
                                  float[] out, int outOffset) {
        int n = gain.length;
        float mean = 0f;
        for (int i = 0; i < n; i++) {
            mean += x[offset + i];
        }
        mean /= n;
        float var = 0f;
        for (int i = 0; i < n; i++) {
            float d = x[offset + i] - mean;
            var += d * d;
        }
        var /= n;
        float inv = (float) (1.0 / Math.sqrt(var + 1e-5));
        for (int i = 0; i < n; i++) {
            out[outOffset + i] = (x[offset + i] - mean) * inv * gain[i] + bias[i];
        }
    }

    private static float gelu(float x) {
        return (float) (0.5 * x * (1.0 + Math.tanh(
                Math.sqrt(2.0 / Math.PI) * (x + 0.044715 * x * x * x))));
    }

    private static void softmax(float[] values, int n) {
        float max = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < n; i++) {
            if (values[i] > max) {
                max = values[i];
            }
        }
        float sum = 0f;
        for (int i = 0; i < n; i++) {
            values[i] = (float) Math.exp(values[i] - max);
            sum += values[i];
        }
        if (sum > 0f) {
            for (int i = 0; i < n; i++) {
                values[i] /= sum;
            }
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(6 << 20);
        byte[] buf = new byte[1 << 16];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /** 顺序读权重：fp16，读一个展开一个。 */
    private static final class Reader {
        private final ByteBuffer buf;

        Reader(byte[] data, int offset) {
            this.buf = ByteBuffer.wrap(data, offset, data.length - offset)
                    .order(ByteOrder.LITTLE_ENDIAN);
        }

        float[] read(int n) throws EOFException {
            float[] out = new float[n];
            if (buf.remaining() < n * 2) {
                throw new EOFException("重排器文件被截断");
            }
            for (int i = 0; i < n; i++) {
                out[i] = halfToFloat(buf.getShort() & 0xFFFF);
            }
            return out;
        }

        /** IEEE 754 半精度 → 单精度。 */
        static float halfToFloat(int h) {
            int sign = (h >>> 15) & 0x1;
            int exp = (h >>> 10) & 0x1F;
            int mant = h & 0x3FF;
            if (exp == 0) {
                if (mant == 0) {
                    return sign == 0 ? 0f : -0f;
                }
                float value = mant / 1024f;
                value *= (float) Math.pow(2, -14);
                return sign == 0 ? value : -value;
            }
            if (exp == 0x1F) {
                return mant == 0
                        ? (sign == 0 ? Float.POSITIVE_INFINITY : Float.NEGATIVE_INFINITY)
                        : Float.NaN;
            }
            float value = 1f + mant / 1024f;
            value *= (float) Math.pow(2, exp - 15);
            return sign == 0 ? value : -value;
        }
    }
}
