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
 * 早先是 int8 量化着存的。但那个体积是用不着的 —— 参数量的意义在于"手机上前向
 * 和反向够快"，跟磁盘占用没关系：加载之后不管存的是什么，内存里都是 float32。
 * 省下的那点磁盘，换来的是一个很难发现的 bug：量化每行 127 级，一行的动态范围
 * 越大、一个量化格就越粗，而在线学习每次挪动的幅度并不随行缩放。实测超高频字
 * （比如「一」）那一行，一次梯度下降只挪了 0.27 个量化格 —— 训练照常跑，存盘
 * 一四舍五入全抹掉，模型看起来在学，其实什么也没留下。改成 float32 之后这个洞
 * 彻底没有了。代价是 5M 个参数就是 19 MB，这是划算的：在线学习是这版输入法的
 * 核心功能之一，让它静默失效不能接受。
 */
public final class ModelSerializer {

    private static final byte[] MAGIC = {'P', 'Y', 'M', '1'};
    /**
     * 版本历史：
     *   3 及以前  按行 int8 量化
     *   4         float32 直存，字级模型（一个词由它的字拼出来）
     *   5         改成本版：token 级语言模型，多了字母数字标点 token，
     *             权重里不再有应用嵌入，改成"前 WINDOW 个 token 的窗口"
     *
     * 版本对不上就直接拒绝加载，让输入法降级到纯词频，而不是让一批权重错位
     * 之后还一声不吭地跑起来。
     */
    private static final int VERSION = 5;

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
            digest.update((byte) (ModelConfig.WINDOW & 0xFF));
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

        writeFloats(out, model.tokenEmbed());
        writeFloats(out, model.outputVectors());
        writeFloats(out, model.hiddenWeights());
        writeFloats(out, model.hiddenBias());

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
        if (version != VERSION) {
            throw new IOException("模型版本不支持：" + version
                    + "（这个版本改了文件格式，删掉本地模型让它重新生成即可）");
        }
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

        NeuralRanker model = new NeuralRanker(tokenCount, 1L);
        readFloats(in, model.tokenEmbed());
        readFloats(in, model.outputVectors());
        readFloats(in, model.hiddenWeights());
        readFloats(in, model.hiddenBias());
        return model;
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
