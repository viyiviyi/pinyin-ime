package com.dsh.pinyin.engine;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 文字链：每个字后面最常接哪几个字，从语料里数出来的。
 *
 * <p>用户的原话：「从数据集里面取一个每个字可能出现的下一个字记录下来，有标点
 * 符号隔开的不记」。所以这里只有"相邻的两个汉字"这一种统计：按标点切段，段内
 * 数 (前字, 后字) 的次数，再折算成 log 概率。它是最小号的语言模型 —— 比字频多
 * 一点词序，比神经模型少很多上下文。
 *
 * <p>它要解决的问题很具体：字格解码按字选，长句里会把「苹果」拆成「平过」。
 * 而语料里 P(果|苹) = 0.945、P(过|平) ≈ 0 —— 一条文字链就能把这类错分开。
 *
 * <p>数据 505KB，全读进内存（7200 个 int16 后继表），不占什么。
 */
public final class BigramModel {

    // 'B' 'G' 'R' 'M' 按小端读成一个 int
    private static final int MAGIC = 0x4D524742;
    private static final int VERSION = 1;

    /** 查不到后继时给的对数概率。比任何真实链条都低，但不至于把路径一棍子打死。 */
    public static final float LOG_FLOOR = -12f;

    private final int chars;
    private final short[] next;
    private final float[] logP;
    private final int[] offset;
    /** 前 16 个后继走顺序扫描；表都很短，不做二分。 */
    private final int[] count;

    private BigramModel(int chars, short[] next, float[] logP, int[] offset, int[] count) {
        this.chars = chars;
        this.next = next;
        this.logP = logP;
        this.offset = offset;
        this.count = count;
    }

    public static BigramModel load(InputStream in) throws IOException {
        byte[] data = readAll(in);
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        if (buf.getInt() != MAGIC) {
            throw new IOException("不是 BGRM 文件");
        }
        int version = buf.getShort() & 0xFFFF;
        if (version != VERSION) {
            throw new IOException("不认识的文字链版本 " + version);
        }
        int chars = buf.getInt();
        int[] count = new int[chars];
        int[] offset = new int[chars];
        short[] next = new short[chars * 32];
        float[] logP = new float[chars * 32];
        int at = 0;
        for (int i = 0; i < chars; i++) {
            int n = buf.getShort() & 0xFFFF;
            if (n > 32) {
                throw new IOException("后继数异常：" + n);
            }
            count[i] = n;
            offset[i] = at;
            for (int k = 0; k < n; k++) {
                if (buf.remaining() < 4) {
                    throw new EOFException("文字链文件被截断");
                }
                next[at] = buf.getShort();
                logP[at] = buf.getShort() / 1000f;
                at++;
            }
        }
        return new BigramModel(chars, next, logP, offset, count);
    }

    /** log P(next | prev)；没有这条链就给 {@link #LOG_FLOOR}。 */
    public float score(int prev, int nextToken) {
        if (prev < 0 || prev >= chars) {
            return LOG_FLOOR;
        }
        int base = offset[prev];
        int n = count[prev];
        for (int i = 0; i < n; i++) {
            if (next[base + i] == nextToken) {
                return logP[base + i];
            }
        }
        return LOG_FLOOR;
    }

    public int chars() {
        return chars;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(600 << 10);
        byte[] buf = new byte[1 << 16];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
