package com.dsh.pinyin.engine;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/**
 * 带拼音输入的模型：一次前向看完整串拼音，每个音节给出一个汉字分布。
 *
 * <p>和上一版 {@link NeuralRanker} 的本质区别是**注意力是双向的**。上一版只吃
 * 汉字、只往左看，所以「jintian」的第一个字只能靠 jin 决定；这一版把整串拼音
 * 放进输入，第一个音节在算自己的隐状态时就能看到后面所有音节 —— 后面那几个
 * 音节能把前面拼错的音节纠正过来，这正是用户要的"长拼时后面的拼音纠正前面"。
 *
 * <p>输入序列：
 * <pre>
 *   [上文汉字...] [SEP] 字母 字母 字母 [SYL] 字母 字母 [SYL] ...
 *   └── 已上屏的内容 ──┘      └── 每个音节的字母，用 SYL 标出边界 ──┘
 * </pre>
 * 输出只在每个 {@code SYL} 的位置取，所以音节内不预测，长拼天然支持。
 *
 * <p>模型文件格式 v9，见 {@code pretrain_pinyin.py} 的 write_model。
 */
public final class PinyinModel {

    private final int chars;
    private final int dim;
    private final int heads;
    private final int headDim;
    private final int ffn;
    private final int layers;
    private final int sepId;
    private final int sylId;

    private final float[] embed;      // CHARS × DIM
    /**
     * 输出矩阵，和字嵌入**分开**。
     *
     * <p>v9 是权重绑定的（输出投影直接用 {@code embed}），那让在线学习没法只动
     * 输出侧：改一个字的输出分数会连带改掉它作为上文被读进来的表示。v10 把它拆开，
     * 导出时把 E 复制一份，数值上和解绑前完全等价。
     */
    private final float[] output;     // CHARS × DIM
    /** 在线学习改过的行，收键盘时按增量落盘，见 {@link #saveDelta}。 */
    private final java.util.Set<Integer> changedRows = new java.util.LinkedHashSet<>();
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
    private final float[] ropeInvFreq;
    /** RoPE 的 cos/sin 表，按位置预算好后一直用。 */
    private float[][] ropeCosTable;
    private float[][] ropeSinTable;

    private PinyinModel(int chars, int dim, int heads, int headDim, int ffn, int layers,
                        int sepId, int sylId) {
        this.chars = chars;
        this.dim = dim;
        this.heads = heads;
        this.headDim = headDim;
        this.ffn = ffn;
        this.layers = layers;
        this.sepId = sepId;
        this.sylId = sylId;
        this.embed = new float[chars * dim];
        this.output = new float[chars * dim];
        this.wq = new float[layers][dim * dim];
        this.wk = new float[layers][dim * dim];
        this.wv = new float[layers][dim * dim];
        this.wo = new float[layers][dim * dim];
        this.wf1 = new float[layers][ffn * dim];
        this.wf2 = new float[layers][dim * ffn];
        this.ln1g = new float[layers][dim];
        this.ln1b = new float[layers][dim];
        this.ln2g = new float[layers][dim];
        this.ln2b = new float[layers][dim];
        this.lnfg = new float[dim];
        this.lnfb = new float[dim];
        this.ropeInvFreq = new float[headDim / 2];
        double base = ModelConfig.ROPE_BASE;
        for (int i = 0; i < ropeInvFreq.length; i++) {
            ropeInvFreq[i] = (float) (1.0 / Math.pow(base, (2.0 * i) / headDim));
        }
    }

    public int sepToken() {
        return sepId;
    }

    public int syllableToken() {
        return sylId;
    }

    public int chars() {
        return chars;
    }

    /** 读 v9 模型。格式不对直接抛，调用方会退回纯词频。 */
    public static PinyinModel load(InputStream rawIn) throws IOException {
        DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(rawIn, 1 << 16));
        byte[] magic = new byte[4];
        in.readFully(magic);
        if (magic[0] != 'P' || magic[1] != 'Y' || magic[2] != 'M' || magic[3] != '1') {
            throw new IOException("不是 PYM1 模型文件");
        }
        int version = in.readUnsignedShort();
        if (version != 9 && version != 10) {
            throw new IOException("模型版本 " + version + "，这个代码只认 9 和 10");
        }
        int chars = in.readInt();
        long hash = in.readLong();
        int maxSentences = in.readInt();
        int layers = in.readInt();
        int sepId = in.readInt();
        int sylId = in.readInt();
        if (chars != ModelConfig.CHARS) {
            throw new IOException("字表大小对不上：" + chars);
        }
        PinyinModel model = new PinyinModel(chars, ModelConfig.DIM, ModelConfig.HEADS,
                ModelConfig.HEAD_DIM, ModelConfig.FFN, layers, sepId, sylId);
        model.modelHash = hash;
        model.maxSentences = maxSentences;
        readFloats(in, model.embed);
        if (version >= 10) {
            readFloats(in, model.output);
        } else {
            // v9 是权重绑定：输出矩阵就是 E 的一份副本
            System.arraycopy(model.embed, 0, model.output, 0, model.embed.length);
        }
        for (int l = 0; l < layers; l++) {
            readFloats(in, model.wq[l]);
            readFloats(in, model.wk[l]);
            readFloats(in, model.wv[l]);
            readFloats(in, model.wo[l]);
            readFloats(in, model.wf1[l]);
            readFloats(in, model.wf2[l]);
            readFloats(in, model.ln1g[l]);
            readFloats(in, model.ln1b[l]);
            readFloats(in, model.ln2g[l]);
            readFloats(in, model.ln2b[l]);
        }
        readFloats(in, model.lnfg);
        readFloats(in, model.lnfb);
        return model;
    }

    private long modelHash;
    private int maxSentences;

    /** 训练时算出来的 token 表校验和，和词库对不上就说明两边不同源。 */
    public long hash() {
        return modelHash;
    }

    public int maxSentences() {
        return maxSentences;
    }

    private static void readFloats(DataInputStream in, float[] into) throws IOException {
        byte[] buffer = new byte[4 * 4096];
        int done = 0;
        while (done < into.length) {
            int batch = Math.min(4096, into.length - done);
            in.readFully(buffer, 0, batch * 4);
            for (int i = 0; i < batch; i++) {
                // **小端**：Python 的 numpy.tobytes() 在 x86 上写的就是小端，
                // 按大端读会得到一堆面目全非的浮点（实测全部退化成「的/了/我」）。
                int bits = ((buffer[i * 4 + 3] & 0xFF) << 24) | ((buffer[i * 4 + 2] & 0xFF) << 16)
                        | ((buffer[i * 4 + 1] & 0xFF) << 8) | (buffer[i * 4] & 0xFF);
                into[done + i] = Float.intBitsToFloat(bits);
            }
            done += batch;
        }
    }

    /**
     * 在线学习一步：把某个字在**输出矩阵**里的那一行，往"这个上文 + 这串拼音
     * 之后该是它"的方向推一点，然后缩回原来的模长。
     *
     * <p>只动 {@code output}，{@code embed} 和注意力层一个字节都不碰 —— 理由和老的
     * 词级模型完全一样：一个字被上屏，说明"在这个上文、这串拼音之后它是对的"，
     * 那正是输出层该学的东西；嵌入一动，这个字作为上文被读进来时的表示会跟着漂，
     * 别处的手感被一起改掉。
     *
     * <p>推之前记下这一行的模长，推完缩回去。不做的话，反复上屏的字会让它那一行
     * 一路变长，最后它给什么上文都打高分，把别的手感全压死。
     *
     * @param hidden  该音节结束位置那一行的隐状态（{@link #forwardHidden} 给的）
     * @param token   上屏的那个字
     * @param rate    步长
     */
    public void learn(float[] hidden, int token, float rate) {
        if (hidden == null || token < 0 || token >= chars || rate <= 0f) {
            return;
        }
        int base = token * dim;
        double before = 0;
        for (int i = 0; i < dim; i++) {
            double v = output[base + i];
            before += v * v;
        }
        before = Math.sqrt(before);
        for (int i = 0; i < dim; i++) {
            output[base + i] += rate * hidden[i];
        }
        double after = 0;
        for (int i = 0; i < dim; i++) {
            double v = output[base + i];
            after += v * v;
        }
        after = Math.sqrt(after);
        if (before > 1e-6 && after > 1e-6) {
            float scale = (float) (before / after);
            for (int i = 0; i < dim; i++) {
                output[base + i] *= scale;
            }
        }
        changedRows.add(token);
    }

    /**
     * 前向，但把每个音节结束位置的隐状态交出来（给在线学习用）。
     *
     * <p>和 {@link #forward(int[], int[][])} 的区别只是不做投影回字表：在线学习
     * 要的是隐状态本身，拿它去更新输出矩阵，不需要那 7000 次点积。
     */
    public float[][] forwardHidden(int[] contextTokens, int[][] syllableIds) {
        int[][] built = buildIds(contextTokens, syllableIds);
        float[][] hidden = runLayers(built[0]);
        int[] labelAt = built[1];
        float[][] rows = new float[labelAt.length][];
        for (int s = 0; s < labelAt.length; s++) {
            rows[s] = hidden[labelAt[s]];
        }
        return rows;
    }

    /** 拼输入序列，同时记下每个音节结束标记在序列里的位置。 */
    private int[][] buildIds(int[] contextTokens, int[][] syllableIds) {
        int syllables = syllableIds.length;
        int length = contextTokens.length + 1;
        for (int[] letters : syllableIds) {
            length += letters.length + 1;
        }
        int[] ids = new int[length];
        int[] labelAt = new int[syllables];
        int at = 0;
        for (int token : contextTokens) {
            ids[at++] = token;
        }
        ids[at++] = sepId;
        for (int s = 0; s < syllables; s++) {
            for (int letter : syllableIds[s]) {
                ids[at++] = letter;
            }
            ids[at++] = sylId;
            labelAt[s] = at - 1;
        }
        return new int[][]{ids, labelAt};
    }

    /** 在线学习改过哪些行（字 token 下标）。 */
    public java.util.Set<Integer> changedRows() {
        return changedRows;
    }

    public void clearChangedRows() {
        changedRows.clear();
    }

    public int outputRows() {
        return chars;
    }

    /** 取一行输出矩阵；越界返回 false。 */
    public boolean outputRow(int token, float[] into) {
        if (token < 0 || token >= chars || into == null || into.length < dim) {
            return false;
        }
        System.arraycopy(output, token * dim, into, 0, dim);
        return true;
    }

    public void setOutputRow(int token, float[] row) {
        if (token < 0 || token >= chars || row == null || row.length < dim) {
            return;
        }
        System.arraycopy(row, 0, output, token * dim, dim);
    }

    /**
     * 把学到的行按增量写出（格式和 {@link OnlineModelStore} 一样）。
     *
     * <p>只写改动过的行：一次上屏改一行 832 字节，整份模型是 17 MB，差两个数量级。
     */
    public int saveDelta(java.io.OutputStream rawOut) throws java.io.IOException {
        int[] sorted = changedRows.stream().mapToInt(Integer::intValue).sorted().toArray();
        java.io.DataOutputStream out = new java.io.DataOutputStream(
                new java.io.BufferedOutputStream(rawOut, 1 << 13));
        out.write(OnlineModelStore.DELTA_MAGIC);
        out.writeShort(OnlineModelStore.DELTA_VERSION);
        out.writeInt(sorted.length);
        float[] row = new float[dim];
        int written = 0;
        for (int token : sorted) {
            if (!outputRow(token, row)) {
                continue;
            }
            out.writeInt(token);
            for (float value : row) {
                out.writeInt(Float.floatToIntBits(value));
            }
            written++;
        }
        out.flush();
        return written;
    }

    /** 读回增量并覆盖。文件坏了、被截断、空的，一律当"没学过"，不让输入法起不来。 */
    public int loadDelta(java.io.InputStream rawIn) throws java.io.IOException {
        java.io.DataInputStream in = new java.io.DataInputStream(
                new java.io.BufferedInputStream(rawIn, 1 << 13));
        try {
            return readDelta(in);
        } catch (java.io.EOFException truncated) {
            return 0;
        }
    }

    private int readDelta(java.io.DataInputStream in) throws java.io.IOException {
        for (byte b : OnlineModelStore.DELTA_MAGIC) {
            if (in.readByte() != b) {
                return 0;
            }
        }
        if (in.readShort() != OnlineModelStore.DELTA_VERSION) {
            return 0;
        }
        int count = in.readInt();
        if (count < 0 || count > chars) {
            return 0;
        }
        float[] row = new float[dim];
        int applied = 0;
        for (int i = 0; i < count; i++) {
            int token = in.readInt();
            for (int j = 0; j < dim; j++) {
                row[j] = Float.intBitsToFloat(in.readInt());
            }
            if (token >= 0 && token < chars) {
                setOutputRow(token, row);
                applied++;
            }
        }
        return applied;
    }

    /**
     * 一次前向，返回每个音节的汉字分布。
     *
     * @param contextTokens 已上屏的汉字 id（可以为空）
     * @param syllableIds   每个音节的字母 id 序列
     * @return {@code [音节数][chars]} 的 logits；按音节顺序
     */
    public float[][] forward(int[] contextTokens, int[][] syllableIds) {
        int syllables = syllableIds.length;
        int length = contextTokens.length + 1;
        for (int[] letters : syllableIds) {
            length += letters.length + 1;
        }
        int[] ids = new int[length];
        int[] labelAt = new int[syllables];
        int at = 0;
        for (int token : contextTokens) {
            ids[at++] = token;
        }
        ids[at++] = sepId;
        for (int s = 0; s < syllables; s++) {
            for (int letter : syllableIds[s]) {
                ids[at++] = letter;
            }
            ids[at++] = sylId;
            labelAt[s] = at - 1;
        }

        float[][] hidden = runLayers(ids);
        // 只把每个音节结束位置那一行投影回字表，其余位置不要
        float[][] out = new float[syllables][chars];
        for (int s = 0; s < syllables; s++) {
            int row = labelAt[s];
            for (int v = 0; v < chars; v++) {
                int base = v * dim;
                float sum = 0f;
                for (int i = 0; i < dim; i++) {
                    sum += output[base + i] * hidden[row][i];
                }
                out[s][v] = sum;
            }
        }
        return out;
    }

    /**
     * 一次前向，但只给**指定的字**打分。
     *
     * <p>整张 7000 字表投影是解码里最贵的一步，而真正可能的字其实只有读音够近的
     * 那几十上百个。把输出矩阵按列裁掉，单音节从 1.5M 次乘加降到 2 万次左右。
     *
     * @param allowed 每个音节允许的字 token 下标；{@code null} 表示整张表
     * @return {@code [音节数][allowed[s].length]} 的 logits，顺序与 allowed 一致
     */
    public float[][] forward(int[] contextTokens, int[][] syllableIds, int[][] allowed) {
        int syllables = syllableIds.length;
        int length = contextTokens.length + 1;
        for (int[] letters : syllableIds) {
            length += letters.length + 1;
        }
        int[] ids = new int[length];
        int[] labelAt = new int[syllables];
        int at = 0;
        for (int token : contextTokens) {
            ids[at++] = token;
        }
        ids[at++] = sepId;
        for (int s = 0; s < syllables; s++) {
            for (int letter : syllableIds[s]) {
                ids[at++] = letter;
            }
            ids[at++] = sylId;
            labelAt[s] = at - 1;
        }
        float[][] hidden = runLayers(ids);
        int[] counts = new int[syllables];
        for (int s = 0; s < syllables; s++) {
            counts[s] = allowed == null ? chars : allowed[s].length;
        }
        float[][] out = new float[syllables][];
        for (int s = 0; s < syllables; s++) {
            int row = labelAt[s];
            float[] h = hidden[row];
            float[] result = new float[counts[s]];
            for (int k = 0; k < counts[s]; k++) {
                int v = allowed == null ? k : allowed[s][k];
                if (v < 0 || v >= chars) {
                    continue;
                }
                int base = v * dim;
                float sum = 0f;
                for (int i = 0; i < dim; i++) {
                    sum += output[base + i] * h[i];
                }
                result[k] = sum;
            }
            out[s] = result;
        }
        return out;
    }

    /** 位置 t 的 RoPE 余弦表，不够长时扩一次。 */
    private float[][] ropeCos(int length) {
        ensureRope(length);
        return ropeCosTable;
    }

    private float[][] ropeSin(int length) {
        ensureRope(length);
        return ropeSinTable;
    }

    private void ensureRope(int length) {
        if (ropeCosTable != null && ropeCosTable.length >= length) {
            return;
        }
        int size = Math.max(length, ropeCosTable == null ? 64 : ropeCosTable.length * 2);
        int half = headDim / 2;
        float[][] cos = new float[size][half];
        float[][] sin = new float[size][half];
        for (int t = 0; t < size; t++) {
            for (int i = 0; i < half; i++) {
                double angle = t * ropeInvFreq[i];
                cos[t][i] = (float) Math.cos(angle);
                sin[t][i] = (float) Math.sin(angle);
            }
        }
        ropeCosTable = cos;
        ropeSinTable = sin;
    }

    /** 整条序列过 3 层注意力，返回每层的最终隐状态。 */
    private float[][] runLayers(int[] ids) {
        int length = ids.length;
        float[][] h = new float[length][dim];
        for (int t = 0; t < length; t++) {
            System.arraycopy(embed, ids[t] * dim, h[t], 0, dim);
        }
        // RoPE 的 cos/sin 只跟位置有关。**预计算并缓存**：原来每次前向都算一遍
        // 三角函数（length × 26 次 Math.cos/Math.sin），在 24 个 token 上就是
        // 六百多次超越函数调用，实测占了前向耗时的三分之一。
        float[][] cos = ropeCos(length);
        float[][] sin = ropeSin(length);

        float[] q = new float[dim];
        float[] v = new float[dim];
        // 前馈中间层是 FFN 维（832），比 dim（208）大，必须单独一块缓冲
        float[] ffnBuf = new float[ffn];
        float[][] attn = new float[length][length];
        for (int l = 0; l < layers; l++) {
            float[][] norm = new float[length][dim];
            for (int t = 0; t < length; t++) {
                layerNorm(h[t], ln1g[l], ln1b[l], norm[t]);
            }
            float[][] qs = projectAll(norm, wq[l]);
            float[][] ks = projectAll(norm, wk[l]);
            float[][] vs = projectAll(norm, wv[l]);
            for (int t = 0; t < length; t++) {
                applyRope(qs[t], cos[t], sin[t]);
                applyRope(ks[t], cos[t], sin[t]);
            }
            // 双向：每个位置都能看到整条有效序列
            //
            // **每个头各自 softmax。** 曾经把四个头的点积先加起来再 softmax 一次，
            // 然后用同一组权重去混各头的 V —— 那不是多头注意力，是把四个头压成
            // 一个头。实测推断结果全错（今天天气 → 嗓饭从）。
            float scale = (float) (1.0 / Math.sqrt(headDim));
            float[][] mixed = new float[length][dim];
            for (int head = 0; head < heads; head++) {
                int base = head * headDim;
                for (int t = 0; t < length; t++) {
                    for (int s = 0; s < length; s++) {
                        float dot = 0f;
                        for (int i = 0; i < headDim; i++) {
                            dot += qs[t][base + i] * ks[s][base + i];
                        }
                        attn[t][s] = dot * scale;
                    }
                    softmax(attn[t], length);
                    for (int i = 0; i < headDim; i++) {
                        float acc = 0f;
                        for (int s = 0; s < length; s++) {
                            acc += attn[t][s] * vs[s][base + i];
                        }
                        mixed[t][base + i] = acc;
                    }
                }
            }
            for (int t = 0; t < length; t++) {
                matVec(wo[l], mixed[t], q, 0, dim);
                for (int i = 0; i < dim; i++) {
                    h[t][i] += q[i];
                }
            }
            // 前馈
            for (int t = 0; t < length; t++) {
                layerNorm(h[t], ln2g[l], ln2b[l], norm[t]);
                matVec(wf1[l], norm[t], ffnBuf, 0, ffn);
                for (int i = 0; i < ffn; i++) {
                    ffnBuf[i] = gelu(ffnBuf[i]);
                }
                matVec(wf2[l], ffnBuf, q, 0, dim);
                for (int i = 0; i < dim; i++) {
                    h[t][i] += q[i];
                }
            }
        }
        for (int t = 0; t < length; t++) {
            layerNorm(h[t], lnfg, lnfb, h[t]);
        }
        return h;
    }

    /** 一次把整条序列投影一遍：out[t] = W · x[t]。 */
    private float[][] projectAll(float[][] x, float[] w) {
        float[][] out = new float[x.length][dim];
        for (int t = 0; t < x.length; t++) {
            matVec(w, x[t], out[t], 0, dim);
        }
        return out;
    }

    /**
     * out[offset + r] = w 的第 r 行 · x，r 取 [0, rows)。
     *
     * 内层长度必须取 {@code x.length}，不能写死 dim：前馈第二层（Wf2）的输入
     * 是 FFN 维（832），写死成 dim 只会乘前 208 个分量，前向整体错掉。
     */
    private void matVec(float[] w, float[] x, float[] out, int offset, int rows) {
        int inner = x.length;
        for (int r = 0; r < rows; r++) {
            int base = r * inner;
            float sum = 0f;
            for (int i = 0; i < inner; i++) {
                sum += w[base + i] * x[i];
            }
            out[offset + r] = sum;
        }
    }

    private void applyRope(float[] vec, float[] cos, float[] sin) {
        for (int head = 0; head < heads; head++) {
            int base = head * headDim;
            for (int i = 0; i < headDim / 2; i++) {
                float x1 = vec[base + i];
                float x2 = vec[base + headDim / 2 + i];
                vec[base + i] = x1 * cos[i] - x2 * sin[i];
                vec[base + headDim / 2 + i] = x1 * sin[i] + x2 * cos[i];
            }
        }
    }

    private static void layerNorm(float[] x, float[] gain, float[] bias, float[] out) {
        int n = x.length;
        float mean = 0f;
        for (float value : x) {
            mean += value;
        }
        mean /= n;
        float var = 0f;
        for (float value : x) {
            float d = value - mean;
            var += d * d;
        }
        var /= n;
        float inv = (float) (1.0 / Math.sqrt(var + 1e-5));
        for (int i = 0; i < n; i++) {
            out[i] = (x[i] - mean) * inv * gain[i] + bias[i];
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
}
