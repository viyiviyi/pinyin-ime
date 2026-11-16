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
    /**
     * "这里没有拼音，请按上文直接猜下一个字"的标记（v11 起）。
     *
     * <p>有了它，同一个模型既解拼音串，也做纯上文预测 —— 候选排序和联想用的
     * 就是后者。原来那是另一个模型，多占 17 MB。
     */
    private final int nopinyinId;

    private final float[] embed;      // CHARS × DIM
    /**
     * 输出矩阵，和字嵌入**分开**。
     *
     * <p>v9 是权重绑定的（输出投影直接用 {@code embed}），那让在线学习没法只动
     * 输出侧：改一个字的输出分数会连带改掉它作为上文被读进来的表示。v10 把它拆开，
     * 导出时把 E 复制一份，数值上和解绑前完全等价。
     */
    private final float[] output;
    /**
     * "纯上文猜下一个字"那一侧的独立输出头（v12 起）。
     *
     * <p>{@code output} 给解拼音用，这一份给候选排序和联想用。分开的理由
     * 见训练脚本：一条解拼音样本带 8 个标签、一条纯上文样本只有 1 个，
     * 共用一个头的话后者会被饿着（实测联想命中 5.8% → 3.9%）。
     */
    private final float[] output2;     // CHARS × DIM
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
                        int sepId, int sylId, int nopinyinId) {
        this.chars = chars;
        this.dim = dim;
        this.heads = heads;
        this.headDim = headDim;
        this.ffn = ffn;
        this.layers = layers;
        this.sepId = sepId;
        this.sylId = sylId;
        this.nopinyinId = nopinyinId;
        this.embed = new float[chars * dim];
        this.output = new float[chars * dim];
        this.output2 = new float[chars * dim];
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
        // 两个维度（精度、结构）不能挤在一个号码里：
        //   12 = fp32 单序列双头，13 = fp16 单序列单头，14 = fp16 单序列双头，
        //   15 = fp32 双塔交叉注意力双头（208 维），16 = 它的 fp16 版本，
        //   17 = 双塔 + 320 维 / 4 层 / 前馈 2048 的放大版，18 = 它的 fp16 版本。
        //
        // 单序列是"上文汉字和拼音字母拼成一条序列过同一组自注意力"，实测
        // [SYL] 位置到上文隔几十个 token，RoPE 下注意力只剩百分之一二，模型
        // 根本不看上文。双塔把上文和拼音分开编码，拼音位置交叉读上文。
        // 17 起放大容量：纠错要在几十个同音字里挑对，5.9M 参数不够。
        if (version < 9 || version > 18) {
            throw new IOException("模型版本 " + version + "，这个代码只认 9 到 18");
        }
        boolean fp16 = version == 13 || version == 14 || version == 16 || version == 18;
        boolean dualTower = version >= 15;
        boolean hasO2 = version == 12 || version == 14 || dualTower;
        boolean wide = version >= 17;
        int modelDim = wide ? ModelConfig.PINYIN_DIM : ModelConfig.DIM;
        int modelHeads = wide ? ModelConfig.PINYIN_HEADS : ModelConfig.HEADS;
        int modelHeadDim = wide ? ModelConfig.PINYIN_HEAD_DIM : ModelConfig.HEAD_DIM;
        int modelFfn = wide ? ModelConfig.PINYIN_FFN : ModelConfig.FFN;
        int chars = in.readInt();
        long hash = in.readLong();
        int maxSentences = in.readInt();
        int layers = in.readInt();
        int sepId = in.readInt();
        int sylId = in.readInt();
        // v11 才有：纯上文预测用的标记。旧文件没有这一段，给 -1 表示不可用。
        int nopinyinId = version >= 11 ? in.readInt() : -1;
        if (chars != ModelConfig.CHARS) {
            throw new IOException("字表大小对不上：" + chars);
        }
        // 拼音模型用自己那一套形状（PINYIN_*），不跟字级模型共用。
        // 版本 17 起是放大版（320 维 / 前馈 2048），16 及以前是 208 维。
        PinyinModel model = new PinyinModel(chars, modelDim,
                modelHeads, modelHeadDim, modelFfn, layers, sepId, sylId, nopinyinId);
        model.modelHash = hash;
        model.maxSentences = maxSentences;
        model.dualTower = dualTower;
        readFloats(in, model.embed, fp16);
        if (version >= 10) {
            readFloats(in, model.output, fp16);
        } else {
            // v9 是权重绑定：输出矩阵就是 E 的一份副本
            System.arraycopy(model.embed, 0, model.output, 0, model.embed.length);
        }
        if (hasO2) {
            readFloats(in, model.output2, fp16);
        } else {
            // 旧文件只有一个头，纯上文预测就共用它
            System.arraycopy(model.output, 0, model.output2, 0, model.output.length);
        }
        for (int l = 0; l < layers; l++) {
            readFloats(in, model.wq[l], fp16);
            readFloats(in, model.wk[l], fp16);
            readFloats(in, model.wv[l], fp16);
            readFloats(in, model.wo[l], fp16);
            readFloats(in, model.wf1[l], fp16);
            readFloats(in, model.wf2[l], fp16);
            readFloats(in, model.ln1g[l], fp16);
            readFloats(in, model.ln1b[l], fp16);
            readFloats(in, model.ln2g[l], fp16);
            readFloats(in, model.ln2b[l], fp16);
        }
        readFloats(in, model.lnfg, fp16);
        readFloats(in, model.lnfb, fp16);
        return model;
    }

    private long modelHash;
    private int maxSentences;
    /**
     * true = 双塔结构（版本 15/16）：上文和拼音分开编码，拼音位置交叉读上文。
     * false = 旧单序列结构（版本 9 到 14）。
     */
    private boolean dualTower;

    /** 训练时算出来的 token 表校验和，和词库对不上就说明两边不同源。 */
    public long hash() {
        return modelHash;
    }

    public int maxSentences() {
        return maxSentences;
    }

    /** fp16 转 fp32（JDK 17 没有现成的转换函数）。 */
    private static float halfToFloat(short half) {
        int h = half & 0xFFFF;
        int sign = (h >>> 15) & 1;
        int exp = (h >>> 10) & 0x1F;
        int mant = h & 0x3FF;
        float value;
        if (exp == 0) {
            value = (float) (mant * Math.pow(2, -24));
        } else if (exp == 0x1F) {
            value = mant == 0 ? Float.POSITIVE_INFINITY : Float.NaN;
        } else {
            value = (float) ((1 + mant / 1024.0) * Math.pow(2, exp - 15));
        }
        return sign == 1 ? -value : value;
    }

    private static void readFloats(DataInputStream in, float[] into, boolean fp16)
            throws IOException {
        if (!fp16) {
            readFloats(in, into);
            return;
        }
        byte[] buffer = new byte[2 * 4096];
        int done = 0;
        while (done < into.length) {
            int batch = Math.min(4096, into.length - done);
            in.readFully(buffer, 0, batch * 2);
            for (int i = 0; i < batch; i++) {
                // 小端，和 numpy 的 astype('<f2').tobytes() 对齐
                int lo = buffer[i * 2] & 0xFF;
                int hi = buffer[i * 2 + 1] & 0xFF;
                into[done + i] = halfToFloat((short) ((hi << 8) | lo));
            }
            done += batch;
        }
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
        int[] labelAt = new int[syllableIds.length];
        float[][] hidden = hiddenFor(contextTokens, syllableIds, labelAt);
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

    /** v11 起才有的"纯上文预测下一个字"是否可用。 */
    public boolean supportsNextChar() {
        return nopinyinId >= 0;
    }

    /**
     * 纯看上文，整张字表的下一个字的 logits。
     *
     * <p>输入是 `上文汉字 ... [SEP] [无拼音]`，取最后那个标记位置的隐状态投影回
     * 字表。它和"解拼音"走的是同一次前向、同一套权重，区别只在分隔符后面放什么：
     * 放字母就是解拼音，放这个标记就是"按上文猜下一个字"。
     *
     * @param contextTokens 已上屏的汉字 id，可以为空
     * @return 长度 {@link #chars()} 的 logits；模型不支持时返回 null
     */
    public float[] nextScores(int[] contextTokens) {
        float[] out = new float[chars];
        if (!nextScores(contextTokens, out)) {
            return null;
        }
        return out;
    }

    /**
     * 同上，但把结果写进调用方给的数组，省掉每次几百 KB 的分配。
     *
     * @return 模型不支持"纯上文预测"时返回 false，调用方应当当作"模型不表态"
     */
    public boolean nextScores(int[] contextTokens, float[] into) {
        if (nopinyinId < 0 || into == null || into.length < chars) {
            return false;
        }
        int[] ids = new int[contextTokens.length + 2];
        System.arraycopy(contextTokens, 0, ids, 0, contextTokens.length);
        ids[contextTokens.length] = sepId;
        ids[contextTokens.length + 1] = nopinyinId;
        float[][] hidden = runLayers(ids);
        project2(hidden[ids.length - 1], into);
        return true;
    }

    /**
     * 给"上文之后出现的这个字"打分。
     *
     * <p>候选排序里要问的就是这件事：这个词的第一个字接在上文后像不像话。
     */
    public float scoreNext(int[] contextTokens, int token) {
        if (nopinyinId < 0 || token < 0 || token >= chars) {
            return 0f;
        }
        int[] ids = new int[contextTokens.length + 2];
        System.arraycopy(contextTokens, 0, ids, 0, contextTokens.length);
        ids[contextTokens.length] = sepId;
        ids[contextTokens.length + 1] = nopinyinId;
        float[][] hidden = runLayers(ids);
        float[] row = hidden[ids.length - 1];
        int base = token * dim;
        float sum = 0f;
        for (int i = 0; i < dim; i++) {
            sum += output2[base + i] * row[i];
        }
        return sum;
    }

    /**
     * 一个词接在上文之后有多像话：逐字推进，取平均分。
     *
     * <p>第一个字只看上文，第二个字看上文加第一个字……所以每个字都要重新做一次
     * 前向。这比分一次便宜不了，但它换来的是"同一个首字底下不同词能分开"，
     * 联想排序要的正是这个（见 ImeEngine.refineSuggestionsWithModel）。
     *
     * @param maxChars 最多看前几个字
     */
    public float scoreWord(int[] contextTokens, int[] wordTokens, int maxChars) {
        if (nopinyinId < 0 || wordTokens == null || wordTokens.length == 0) {
            return 0f;
        }
        int n = Math.min(wordTokens.length, Math.max(1, maxChars));
        int[] ctx = new int[contextTokens.length + n];
        System.arraycopy(contextTokens, 0, ctx, 0, contextTokens.length);
        int len = contextTokens.length;
        float sum = 0f;
        int counted = 0;
        for (int i = 0; i < n; i++) {
            sum += scoreNext(java.util.Arrays.copyOf(ctx, len), wordTokens[i]);
            counted++;
            ctx[len++] = wordTokens[i];
        }
        return counted == 0 ? 0f : sum / counted;
    }

    /**
     * 在线学习一步（纯上文预测那一侧）：把这个字在输出矩阵里的那一行往上推。
     *
     * <p>只动 O，不动 E 和注意力层 —— 理由见 {@link #learn}。
     */
    public void learnNext(int[] contextTokens, int token, float rate) {
        if (nopinyinId < 0 || token < 0 || token >= chars || rate <= 0f) {
            return;
        }
        int[] ids = new int[contextTokens.length + 2];
        System.arraycopy(contextTokens, 0, ids, 0, contextTokens.length);
        ids[contextTokens.length] = sepId;
        ids[contextTokens.length + 1] = nopinyinId;
        float[][] hidden = runLayers(ids);
        learnOn(output2, hidden[ids.length - 1], token, rate);
    }

    /**
     * 在指定的输出头上走一步学习。
     *
     * <p>这里**不登记**"改过的行"：那份增量文件只存解拼音头的行号
     * （{@link #saveDelta} 的格式没变），把纯上文的行也记进去，读回来会覆盖
     * 到错的矩阵上。代价是这一侧的在线学习只在本次会话内有效。
     */
    private void learnOn(float[] head, float[] hidden, int token, float rate) {
        int base = token * dim;
        double before = 0;
        for (int i = 0; i < dim; i++) {
            double v = head[base + i];
            before += v * v;
        }
        before = Math.sqrt(before);
        for (int i = 0; i < dim; i++) {
            head[base + i] += rate * hidden[i];
        }
        double after = 0;
        for (int i = 0; i < dim; i++) {
            double v = head[base + i];
            after += v * v;
        }
        after = Math.sqrt(after);
        if (before > 1e-6 && after > 1e-6) {
            float scale = (float) (before / after);
            for (int i = 0; i < dim; i++) {
                head[base + i] *= scale;
            }
        }
    }

    /** 把一行隐状态投影到整张字表（解拼音那个头）。 */
    private void project(float[] row, float[] into) {
        for (int v = 0; v < chars; v++) {
            int base = v * dim;
            float sum = 0f;
            for (int i = 0; i < dim; i++) {
                sum += output[base + i] * row[i];
            }
            into[v] = sum;
        }
    }

    /** 投影到"纯上文猜字"那个头。 */
    private void project2(float[] row, float[] into) {
        for (int v = 0; v < chars; v++) {
            int base = v * dim;
            float sum = 0f;
            for (int i = 0; i < dim; i++) {
                sum += output2[base + i] * row[i];
            }
            into[v] = sum;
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
        int[] labelAt = new int[syllables];
        float[][] hidden = hiddenFor(contextTokens, syllableIds, labelAt);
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
     * 按模型结构算隐状态。
     *
     * <p>双塔：上文和拼音分开编码，拼音每个位置交叉读上文；
     * 单序列：两者拼成一条过同一组自注意力。两种结构返回的隐状态都按
     * {@code labelAt} 索引，调用方不用区分。
     */
    private float[][] hiddenFor(int[] contextTokens, int[][] syllableIds, int[] labelAt) {
        if (dualTower) {
            int pinLen = 0;
            for (int[] letters : syllableIds) {
                pinLen += letters.length + 1;
            }
            int[] pinIds = new int[pinLen];
            int at = 0;
            for (int s = 0; s < syllableIds.length; s++) {
                for (int letter : syllableIds[s]) {
                    pinIds[at++] = letter;
                }
                pinIds[at++] = sylId;
                labelAt[s] = at - 1;
            }
            // 空上文要放一个占位：交叉注意力没有可看的 key 时 softmax 会出 nan。
            int[] ctxIds = contextTokens.length > 0 ? contextTokens : new int[]{sepId};
            return runDual(ctxIds, pinIds);
        }
        int syllables = syllableIds.length;
        int length = contextTokens.length + 1;
        for (int[] letters : syllableIds) {
            length += letters.length + 1;
        }
        int[] ids = new int[length];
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
        return runLayers(ids);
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
        int[] labelAt = new int[syllables];
        float[][] hidden = hiddenFor(contextTokens, syllableIds, labelAt);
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
    // ---------------------------------------------------------------- 双塔 ----

    /**
     * 双塔前向：上文一路、拼音一路，拼音每个位置交叉读上文。
     *
     * <p>为什么不是一条序列：实测单序列结构里 [SYL] 位置到上文隔几十个
     * token，RoPE 下注意力只剩百分之一二，同一串拼音配 20 条完全不同的上文，
     * 答案几乎不变。交叉注意力让这一步只需一跳。
     */
    private float[][] runDual(int[] ctxIds, int[] pinIds) {
        float[][] c = embedAll(ctxIds);
        float[][] p = embedAll(pinIds);
        float[][] cc = ropeCos(ctxIds.length);
        float[][] cs = ropeSin(ctxIds.length);
        float[][] pc = ropeCos(pinIds.length);
        float[][] ps = ropeSin(pinIds.length);
        for (int l = 0; l < layers; l++) {
            c = addInPlace(c, attend(c, c, l, cc, cs, cc, cs));
            p = addInPlace(p, attend(p, p, l, pc, ps, pc, ps));
            // 交叉：拼音查上文。**每层做两次**，和训练脚本一致：
            // 参数一个没加，但上文对结果的影响权重更高。
            p = addInPlace(p, attend(p, c, l, pc, ps, cc, cs));
            p = addInPlace(p, attend(p, c, l, pc, ps, cc, cs));
            c = forwardBlock(c, l);
            p = forwardBlock(p, l);
        }
        for (float[] row : p) {
            layerNorm(row, lnfg, lnfb, row);
        }
        return p;
    }

    private float[][] embedAll(int[] ids) {
        float[][] out = new float[ids.length][dim];
        for (int t = 0; t < ids.length; t++) {
            System.arraycopy(embed, ids[t] * dim, out[t], 0, dim);
        }
        return out;
    }

    private static float[][] addInPlace(float[][] a, float[][] b) {
        for (int t = 0; t < a.length; t++) {
            for (int i = 0; i < a[t].length; i++) {
                a[t][i] += b[t][i];
            }
        }
        return a;
    }

    /** 多头注意力：query 来自 qSeq，key/value 来自 kSeq。返回已乘 Wo、未加残差。 */
    private float[][] attend(float[][] qSeq, float[][] kSeq, int l,
                             float[][] cosQ, float[][] sinQ,
                             float[][] cosK, float[][] sinK) {
        int lq = qSeq.length;
        int lk = kSeq.length;
        float[][] nq = new float[lq][dim];
        float[][] nk = new float[lk][dim];
        for (int t = 0; t < lq; t++) {
            layerNorm(qSeq[t], ln1g[l], ln1b[l], nq[t]);
        }
        for (int t = 0; t < lk; t++) {
            layerNorm(kSeq[t], ln1g[l], ln1b[l], nk[t]);
        }
        float[][] qs = projectAll(nq, wq[l]);
        float[][] ks = projectAll(nk, wk[l]);
        float[][] vs = projectAll(nk, wv[l]);
        for (int t = 0; t < lq; t++) {
            applyRope(qs[t], cosQ[t], sinQ[t]);
        }
        for (int t = 0; t < lk; t++) {
            applyRope(ks[t], cosK[t], sinK[t]);
        }
        float scale = (float) (1.0 / Math.sqrt(headDim));
        float[][] mixed = new float[lq][dim];
        float[] row = new float[Math.max(1, lk)];
        for (int head = 0; head < heads; head++) {
            int base = head * headDim;
            for (int t = 0; t < lq; t++) {
                for (int s = 0; s < lk; s++) {
                    float dot = 0f;
                    for (int i = 0; i < headDim; i++) {
                        dot += qs[t][base + i] * ks[s][base + i];
                    }
                    row[s] = dot * scale;
                }
                softmax(row, lk);
                for (int i = 0; i < headDim; i++) {
                    float acc = 0f;
                    for (int s = 0; s < lk; s++) {
                        acc += row[s] * vs[s][base + i];
                    }
                    mixed[t][base + i] = acc;
                }
            }
        }
        float[][] out = new float[lq][dim];
        for (int t = 0; t < lq; t++) {
            matVec(wo[l], mixed[t], out[t], 0, dim);
        }
        return out;
    }

    /** 前馈块，带残差。 */
    private float[][] forwardBlock(float[][] seq, int l) {
        float[][] out = new float[seq.length][dim];
        float[] norm = new float[dim];
        float[] ffnBuf = new float[ffn];
        for (int t = 0; t < seq.length; t++) {
            layerNorm(seq[t], ln2g[l], ln2b[l], norm);
            matVec(wf1[l], norm, ffnBuf, 0, ffn);
            for (int i = 0; i < ffn; i++) {
                ffnBuf[i] = gelu(ffnBuf[i]);
            }
            matVec(wf2[l], ffnBuf, out[t], 0, dim);
            for (int i = 0; i < dim; i++) {
                out[t][i] += seq[t][i];
            }
        }
        return out;
    }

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
