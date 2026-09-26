package com.dsh.pinyin.engine;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 模型权重的落盘格式。
 *
 * 参数是 int8 量化后存的：0.5M 个参数压到 0.5MB 左右，正好是"内置模型"
 * 能接受的体积。量化按行做 —— 每行单独算自己的缩放系数，而不是整个矩阵
 * 共用一个。词嵌入不同行的数值范围差得很远，共用一个系数会让幅度小的那些行
 * 被压成一片零。
 *
 * 训练仍然在 float 上做，存盘时才量化；下次加载反量化回来。
 * 反复存取的量化误差是有的，所以只在有必要时才写盘（见 LearningStore 的说明）。
 */
public final class ModelSerializer {

    private static final byte[] MAGIC = {'P', 'Y', 'M', '1'};
    private static final int VERSION = 3;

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

        int charCount = model.charCount();
        writeRows(out, model.charEmbed(), charCount, ModelConfig.EMBED);
        writeRows(out, model.outputVectors(), charCount, ModelConfig.HIDDEN);
        writeFlat(out, model.appEmbed());
        writeFlat(out, model.hiddenWeights());
        writeFlat(out, model.hiddenBias());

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
        readRows(in, model.charEmbed(), charCount, ModelConfig.EMBED);
        readRows(in, model.outputVectors(), charCount, ModelConfig.HIDDEN);
        readFlat(in, model.appEmbed());
        readFlat(in, model.hiddenWeights());
        readFlat(in, model.hiddenBias());
        return model;
    }

    // ------------------------------------------------------------ 写 ----

    /** 按行写：每行一个缩放系数，随后是这一行的 int8。 */
    private static void writeRows(DataOutputStream out, float[] data, int rows, int rowLen)
            throws IOException {
        for (int r = 0; r < rows; r++) {
            int offset = r * rowLen;
            float scale = scaleOf(data, offset, rowLen);
            out.writeFloat(scale);
            float inv = scale > 0f ? 1f / scale : 0f;
            for (int i = 0; i < rowLen; i++) {
                out.writeByte(quantize(data[offset + i] * inv));
            }
        }
    }

    /** 整块写：共用一个缩放系数。 */
    private static void writeFlat(DataOutputStream out, float[] data) throws IOException {
        float scale = scaleOf(data, 0, data.length);
        out.writeFloat(scale);
        float inv = scale > 0f ? 1f / scale : 0f;
        for (float value : data) {
            out.writeByte(quantize(value * inv));
        }
    }

    private static float scaleOf(float[] data, int offset, int len) {
        float max = 0f;
        for (int i = 0; i < len; i++) {
            float v = Math.abs(data[offset + i]);
            if (v > max) {
                max = v;
            }
        }
        return max / 127f;
    }

    private static byte quantize(float normalized) {
        int q = Math.round(normalized);
        if (q > 127) {
            q = 127;
        } else if (q < -127) {
            q = -127;
        }
        return (byte) q;
    }

    // ------------------------------------------------------------ 读 ----

    private static void readRows(DataInputStream in, float[] data, int rows, int rowLen)
            throws IOException {
        for (int r = 0; r < rows; r++) {
            int offset = r * rowLen;
            float scale = in.readFloat();
            for (int i = 0; i < rowLen; i++) {
                data[offset + i] = in.readByte() * scale;
            }
        }
    }

    private static void readFlat(DataInputStream in, float[] data) throws IOException {
        float scale = in.readFloat();
        for (int i = 0; i < data.length; i++) {
            data[i] = in.readByte() * scale;
        }
    }

    /** 估算存盘体积，便于确认"0.5M 参数 ≈ 0.5MB"这个口径。 */
    public static long estimatedSizeBytes(int charCount) {
        long embed = (long) charCount * (4 + ModelConfig.EMBED);
        long out = (long) charCount * (4 + ModelConfig.HIDDEN);
        long app = 4L + (long) ModelConfig.APP_SLOTS * ModelConfig.APP_EMBED;
        long w1 = 4L + (long) ModelConfig.HIDDEN * ModelConfig.INPUT;
        long b1 = 4L + ModelConfig.HIDDEN;
        long header = MAGIC.length + 2 + 4 + 8;
        return header + embed + out + app + w1 + b1;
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
