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
 * 早先是 int8 量化着存的，0.5M 个参数压到 519 KB。但那个体积是用不着的：
 * 参数量的意义在于"手机上前向和反向够快"，跟磁盘占用没关系 —— 加载之后不管
 * 存的是什么，内存里都是 float32。省下的那 1.3 MB 磁盘，换来的是一个很难发现的
 * bug：量化每行 127 级，一行的动态范围越大、一个量化格就越粗，而在线学习每次
 * 挪动的幅度并不随行缩放。实测超高频字（比如「一」）那一行，一次梯度下降只挪
 * 了 0.27 个量化格 —— 训练照常跑，存盘一四舍五入全抹掉，模型看起来在学，其实
 * 什么也没留下。改成 float32 之后这个洞彻底没有了。
 *
 * 代价是模型文件从 519 KB 变成约 1.8 MB。这是划算的：在线学习是这版输入法
 * 的核心功能之一，让它静默失效不能接受。
 */
public final class ModelSerializer {

    private static final byte[] MAGIC = {'P', 'Y', 'M', '1'};
    /** 4：权重改为 float32 直存（3 及以前是按行 int8 量化）。 */
    private static final int VERSION = 4;

    private ModelSerializer() {
    }

    /**
     * 字表的校验和。
     *
     * 模型的输出层是按字表下标排的：第 0 号字占第 0 行，第 1 号字占第 1 行……
     * 字表是从词库按字频推导出来的，所以**词库一改，字表就可能跟着变**，
     * 而权重文件不会自己知道这件事。少了这道校验，改完词库忘了重训模型，
     * 每个字都会拿到别人的权重，而且不报错 —— 那种 bug 最难查。
     */
    public static long vocabHash(Vocabulary vocab) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String ch : vocab.chars()) {
                digest.update(ch.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) '\n');
            }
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
        out.writeInt(model.charCount());
        out.writeLong(vocabHash(vocab));

        writeFloats(out, model.charEmbed());
        writeFloats(out, model.outputVectors());
        writeFloats(out, model.appEmbed());
        writeFloats(out, model.hiddenWeights());
        writeFloats(out, model.hiddenBias());

        out.flush();
    }

    /** 读回模型；词表对不上就报错，免得权重错位还一声不吭。 */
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
        int charCount = in.readInt();
        if (charCount != ModelConfig.CHARS) {
            throw new IOException("模型字表大小与当前版本不一致：文件 " + charCount
                    + "，程序 " + ModelConfig.CHARS);
        }
        long storedHash = in.readLong();
        long expectedHash = vocabHash(vocab);
        if (storedHash != expectedHash) {
            throw new IOException("模型权重和当前字表对不上（大概改过词库但没重训模型）：文件 "
                    + storedHash + "，当前 " + expectedHash);
        }

        NeuralRanker model = new NeuralRanker(charCount, 1L);
        readFloats(in, model.charEmbed());
        readFloats(in, model.outputVectors());
        readFloats(in, model.appEmbed());
        readFloats(in, model.hiddenWeights());
        readFloats(in, model.hiddenBias());
        return model;
    }

    // ------------------------------------------------------------ 读写 ----

    /**
     * 整块写 float32，大端。
     *
     * 走 ByteBuffer 而不是逐个 writeFloat：四十多万次调用虽然也能跑，但没道理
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
    public static long estimatedSizeBytes(int charCount) {
        long params = (long) charCount * ModelConfig.EMBED
                + (long) charCount * ModelConfig.HIDDEN
                + (long) ModelConfig.APP_SLOTS * ModelConfig.APP_EMBED
                + (long) ModelConfig.HIDDEN * ModelConfig.INPUT
                + ModelConfig.HIDDEN;
        long header = MAGIC.length + 2 + 4 + 8;
        return header + params * 4;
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
