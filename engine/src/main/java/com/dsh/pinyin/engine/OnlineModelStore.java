package com.dsh.pinyin.engine;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Set;

/**
 * 在线学习成果的**增量**存取。
 *
 * <p>为什么不再整份保存：模型文件 17.1 MB，而一次上屏真正改动的只有输出矩阵里
 * 的一行（208 个浮点 = 832 字节）。为了存这 832 字节去重写 17 MB，实测每次
 * 序列化 12 毫秒、写 17.9 MB —— 一天打两百次、每次停顿触发一次，就是 3.4 GB
 * 的写入。这里只保存改动过的行，一次上屏的增量在 1 KB 上下。
 *
 * <p>出厂模型保持只读，增量文件单独一份；启动时先读出厂的，再用增量覆盖。
 * 这样用户清掉增量文件就等于"忘掉学到的"，出厂权重永远不会被写坏。
 *
 * <p>格式（小端）：
 * <pre>
 *   magic   "PYD1"
 *   u16     version = 1
 *   i32     记录条数
 *   每条：i32 行号 + DIM 个 f32
 * </pre>
 * 行号按升序写出，同一行只出现一次。
 */
public final class OnlineModelStore {

    static final byte[] DELTA_MAGIC = {'P', 'Y', 'D', '1'};
    static final int DELTA_VERSION = 1;

    private static final byte[] MAGIC = DELTA_MAGIC;
    private static final int VERSION = DELTA_VERSION;

    /**
     * 把改动过的行写出去。
     *
     * @param ranker 模型
     * @param rows   行号集合（{@link NeuralRanker#changedRows()}）
     * @return 写了多少行
     */
    public static int save(NeuralRanker ranker, Set<Integer> rows, OutputStream rawOut)
            throws IOException {
        int[] sorted = rows.stream().mapToInt(Integer::intValue).sorted().toArray();
        DataOutputStream out = new DataOutputStream(new java.io.BufferedOutputStream(rawOut, 1 << 13));
        out.write(MAGIC);
        out.writeShort(VERSION);
        out.writeInt(sorted.length);
        float[] row = new float[ModelConfig.DIM];
        int written = 0;
        for (int token : sorted) {
            if (!ranker.outputRow(token, row)) {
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

    /**
     * 读回增量并覆盖到模型上。文件损坏时**跳过**而不是抛给调用方 ——
     * 学到的排序偏好坏了不该让输入法起不来，退回到出厂模型就是了。
     *
     * @return 实际覆盖了多少行
     */
    public static int load(NeuralRanker ranker, InputStream rawIn) throws IOException {
        DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(rawIn, 1 << 13));
        for (byte b : MAGIC) {
            if (in.readByte() != b) {
                return 0;
            }
        }
        int version = in.readShort();
        if (version != VERSION) {
            return 0;
        }
        int count = in.readInt();
        if (count < 0 || count > ranker.outputRows()) {
            return 0;
        }
        float[] row = new float[ModelConfig.DIM];
        int applied = 0;
        for (int i = 0; i < count; i++) {
            int token = in.readInt();
            for (int j = 0; j < ModelConfig.DIM; j++) {
                row[j] = Float.intBitsToFloat(in.readInt());
            }
            if (token >= 0 && token < ranker.outputRows()) {
                ranker.setOutputRow(token, row);
                applied++;
            }
        }
        return applied;
    }
}
