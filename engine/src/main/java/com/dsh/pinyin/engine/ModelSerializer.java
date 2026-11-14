package com.dsh.pinyin.engine;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 模型权重的落盘格式。
 *
 * 权重按 float32 原样存，**不做量化**。
 *
 * 早先是 int8 量化着存的。这个版本改成 float32 之后就没再动过 —— 参数量的意义
 * 在于"手机上前向够快"，跟磁盘占用没关系：加载之后不管存的是什么，内存里都是
 * float32。而量化每行 127 级，一行的动态范围越大、一个量化格就越粗：早先的版本
 * 会在设备上在线训练并写回权重，一次梯度下降挪动的幅度并不随行缩放，超高频字
 * （比如「一」）那一行实测一次只挪 0.27 个量化格 —— 训练照常跑，存盘一四舍五入
 * 全抹掉，模型看起来在学，其实什么也没留下。在线训练现在已经砍掉（模型只做推理、
 * 不再写回），那个具体的洞没有了；但 2M 个参数就是 8 MB，没有必要为了这点磁盘
 * 去换一个"精度悄悄变差"的可能性。
 */
public final class ModelSerializer {

    private static final byte[] MAGIC = {'P', 'Y', 'M', '1'};
    /**
     * 版本历史：
     *   3 及以前  按行 int8 量化
     *   4         float32 直存，字级模型（一个词由它的字拼出来）
     *   5         token 级语言模型，多了字母数字标点 token，
     *             权重里不再有应用嵌入，改成"前 WINDOW 个 token 的窗口"
     *   6         1 层注意力（d=208、4 头、RoPE），嵌入与输出绑定共用一份
     *   7         改成本版：嵌入与输出**解绑**，多一块 CHARS × DIM 的输出矩阵 O，
     *             参数量 1.98M → 3.43M。解绑是为了让模型能在线学习 —— 只更新 O
     *             里被选中的那一行，嵌入和注意力层保持出厂状态。
     *   8         从 1 层改成 3 层。每层的权重按层号依次写出（Wq0/Wk0/…/ln2_b2），
     *             最后才是只有一份的输出前归一化 lnf。参数量 3.43M → 4.47M。
     *
     * 从 6 升到 7 **不需要重训**：把 O 写成 E 的副本，前向结果和 v6 逐位相同。
     * 从 7 升到 8 **必须重训**：层数变了，权重布局完全不同，旧文件的 3.43M 个
     * 浮点里没有任何一块能继续用。
     *
     * 版本对不上就直接拒绝加载，让输入法降级到纯词频，而不是让一批权重错位
     * 之后还一声不吭地跑起来。
     */
    private static final int VERSION = 8;
    /**
     * 同样的权重，但每个浮点存成 fp16（2 字节）。体积正好减半（17.9 → 8.9 MB）。
     *
     * <p>为什么值得单独加一版：手机上这 8.9 MB 是白拿的。fp16 的有效位数只有
     * 10 位，而这里存的是已经训练好的权重，前向仍然用 fp32 算 —— 精度损失只
     * 发生在"存/读"这一步，实测排序结果和 fp32 一致（见 ModelFp16Test）。
     */
    private static final int VERSION_FP16 = 9;

    private ModelSerializer() {
    }

    /**
     * token 表的校验和。
     *
     * 模型的嵌入和输出层都是按 token 表下标排的：第 0 号 token 占第 0 行，
     * 第 1 号占第 1 行…… token 表是从词库推导出来的（汉字部分），所以**词库
     * 一改，表就可能跟着变**，而权重文件不会自己知道这件事。少了这道校验，
     * 改完词库忘了重训模型，每个 token 都会拿到别人的权重，而且不报错 ——
     * 那种 bug 最难查。
     */
    public static long vocabHash(Vocabulary vocab) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String token : vocab.tokens()) {
                digest.update(token.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) '\n');
            }
            digest.update((byte) (ModelConfig.MAX_SENTENCES & 0xFF));
            byte[] hash = digest.digest();
            long value = 0;
            for (int i = 0; i < 8; i++) {
                value = (value << 8) | (hash[i] & 0xFFL);
            }
            return value;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("这个 JDK 没有 SHA-256", e);
        }
    }

    /** 把模型写出去。流不会被关闭。 */
    public static void save(NeuralRanker model, Vocabulary vocab, OutputStream rawOut)
            throws IOException {
        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(rawOut, 1 << 16));
        out.write(MAGIC);
        out.writeShort(VERSION);
        out.writeInt(model.tokenCount());
        out.writeLong(vocabHash(vocab));

        // 顺序必须和预训练脚本的 weight_order() 一模一样（见 MODEL-REFACTOR.md
        // §3.2）。错一个就全体错位，而且不报错，只是所有分数都变成乱的。
        writeFloats(out, model.tokenEmbed());
        writeFloats(out, model.outputWeights());
        for (int layer = 0; layer < ModelConfig.LAYERS; layer++) {
            writeFloats(out, model.queryWeights()[layer]);
            writeFloats(out, model.keyWeights()[layer]);
            writeFloats(out, model.valueWeights()[layer]);
            writeFloats(out, model.attnOutputWeights()[layer]);
            writeFloats(out, model.attnNormGain()[layer]);
            writeFloats(out, model.attnNormBias()[layer]);
            writeFloats(out, model.ffnFirstWeights()[layer]);
            writeFloats(out, model.ffnSecondWeights()[layer]);
            writeFloats(out, model.ffnNormGain()[layer]);
            writeFloats(out, model.ffnNormBias()[layer]);
        }
        writeFloats(out, model.finalNormGain());
        writeFloats(out, model.finalNormBias());

        out.flush();
    }

    /** 读回模型；token 表对不上就报错，免得权重错位还一声不吭。 */
    public static NeuralRanker load(InputStream rawIn, Vocabulary vocab) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(rawIn, 1 << 16));
        for (byte expected : MAGIC) {
            if (in.readByte() != expected) {
                throw new IOException("模型文件标识不符，期望 PYM1");
            }
        }
        int version = in.readShort();
        if (version != VERSION && version != VERSION_FP16) {
            throw new IOException("模型版本不支持：" + version
                    + "（这个版本改了文件格式，删掉本地模型让它重新生成即可）");
        }
        boolean fp16 = version == VERSION_FP16;
        int tokenCount = in.readInt();
        if (tokenCount != ModelConfig.CHARS) {
            throw new IOException("模型 token 表大小与当前版本不一致：文件 " + tokenCount
                    + "，程序 " + ModelConfig.CHARS);
        }
        long storedHash = in.readLong();
        long expectedHash = vocabHash(vocab);
        if (storedHash != expectedHash) {
            throw new IOException("模型权重和当前 token 表对不上（大概改过词库但没重训模型）：文件 "
                    + storedHash + "，当前 " + expectedHash);
        }

        int dim = ModelConfig.DIM;
        int layers = ModelConfig.LAYERS;
        float[] embed = new float[ModelConfig.CHARS * dim];
        float[] output = new float[ModelConfig.CHARS * dim];
        float[][] wq = new float[layers][];
        float[][] wk = new float[layers][];
        float[][] wv = new float[layers][];
        float[][] wo = new float[layers][];
        float[][] ln1g = new float[layers][];
        float[][] ln1b = new float[layers][];
        float[][] wf1 = new float[layers][];
        float[][] wf2 = new float[layers][];
        float[][] ln2g = new float[layers][];
        float[][] ln2b = new float[layers][];
        for (int layer = 0; layer < layers; layer++) {
            wq[layer] = new float[dim * dim];
            wk[layer] = new float[dim * dim];
            wv[layer] = new float[dim * dim];
            wo[layer] = new float[dim * dim];
            ln1g[layer] = new float[dim];
            ln1b[layer] = new float[dim];
            wf1[layer] = new float[ModelConfig.FFN * dim];
            wf2[layer] = new float[dim * ModelConfig.FFN];
            ln2g[layer] = new float[dim];
            ln2b[layer] = new float[dim];
        }
        float[] lnfg = new float[dim];
        float[] lnfb = new float[dim];

        readFloats(in, embed, fp16);
        readFloats(in, output, fp16);
        for (int layer = 0; layer < layers; layer++) {
            readFloats(in, wq[layer], fp16);
            readFloats(in, wk[layer], fp16);
            readFloats(in, wv[layer], fp16);
            readFloats(in, wo[layer], fp16);
            readFloats(in, ln1g[layer], fp16);
            readFloats(in, ln1b[layer], fp16);
            readFloats(in, wf1[layer], fp16);
            readFloats(in, wf2[layer], fp16);
            readFloats(in, ln2g[layer], fp16);
            readFloats(in, ln2b[layer], fp16);
        }
        readFloats(in, lnfg, fp16);
        readFloats(in, lnfb, fp16);

        return new NeuralRanker(tokenCount, embed, output, wq, wk, wv, wo,
                ln1g, ln1b, wf1, wf2, ln2g, ln2b, lnfg, lnfb);
    }

    // ------------------------------------------------------------ 读写 ----

    /**
     * 整块写 float32，大端。
     *
     * 走 ByteBuffer 而不是逐个 writeFloat：几十万次调用虽然也能跑，但没道理
     * 白花那个时间。大端是为了和 Python 侧的 struct '&gt;f' 对得上。
     */
    private static void writeFloats(DataOutputStream out, float[] data) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(data.length * 4).order(ByteOrder.BIG_ENDIAN);
        buffer.asFloatBuffer().put(data);
        out.write(buffer.array());
    }

    private static void readFloats(DataInputStream in, float[] data) throws IOException {
        byte[] raw = new byte[data.length * 4];
        in.readFully(raw);
        ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN).asFloatBuffer().get(data);
    }

    /** fp16 转 fp32。JDK 17 没有 Float.float16ToFloat，手写一份。 */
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

    private static void readFloats(DataInputStream in, float[] data, boolean fp16)
            throws IOException {
        if (!fp16) {
            readFloats(in, data);
            return;
        }
        for (int i = 0; i < data.length; i++) {
            data[i] = halfToFloat(in.readShort());
        }
    }

    /** 存盘体积：每个参数 4 字节，外加文件头。 */
    public static long estimatedSizeBytes() {
        long header = MAGIC.length + 2 + 4 + 8;
        return header + ModelConfig.paramCount() * 4L;
    }

    /** 供测试判断文件是否被截断。 */
    static boolean looksComplete(byte[] data) {
        if (data == null || data.length < 16) {
            return false;
        }
        for (int i = 0; i < MAGIC.length; i++) {
            if (data[i] != MAGIC[i]) {
                return false;
            }
        }
        return true;
    }

    /** 捕获读到一半就断掉的文件。 */
    static IOException truncated(long expected, long actual) {
        return new EOFException("模型文件不完整：期望 " + expected + " 字节，实际 " + actual);
    }
}
