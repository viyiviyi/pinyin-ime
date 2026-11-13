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
        if (version != 9) {
            throw new IOException("模型版本 " + version + "，这个代码只认 9");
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
                    sum += embed[base + i] * hidden[row][i];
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
                    sum += embed[base + i] * h[i];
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
