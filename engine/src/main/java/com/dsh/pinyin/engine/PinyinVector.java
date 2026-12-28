package com.dsh.pinyin.engine;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 拼音那一段的向量（{@link ModelConfig#WORD_PINYIN_DIM} 维），**训练时冻结**。
 *
 * <p>为什么单独拎出来：词的 64 维 token 里，前面 {@link ModelConfig#WORD_SENSE_DIM}
 * 维是"字义"，从语料里学；后面 {@link ModelConfig#WORD_PINYIN_DIM} 维是"怎么念"。
 * 念法不该被训练改掉 —— 改掉了，打错拼音时模型就跟着错。所以这一段**不参与
 * 梯度更新**，每步训练完原样钉回去。
 *
 * <p>构造方式：一个音节拆成声母 + 韵母，各查一张小表，拼成 32 维。
 * <ul>
 *   <li>声母 {@code INITIAL_COUNT} 种（含零声母）× {@link ModelConfig#PINYIN_INITIAL_DIM} 维</li>
 *   <li>韵母 {@code FINAL_COUNT} 种 × {@link ModelConfig#PINYIN_FINAL_DIM} 维</li>
 * </ul>
 *
 * <p>为什么要拆开而不是一个音节一整条：拆开之后，"zh" 和 "z"、"an" 和 "ang"
 * 共用同样的分量，天然的模糊音关系就落在向量距离上，不需要额外教。
 */
public final class PinyinVector {

    /**
     * 声母表，顺序固定 —— 表的下标就是这一段向量里的行号。
     *
     * 第 0 行固定留给**零声母**（a / an / e / ou 这类），其余 23 个按常见的
     * 拼音教学顺序排，方便人看。
     */
    static final String[] INITIALS = {
            "",                                        // 零声母
            "b", "p", "m", "f",                        // 唇音
            "d", "t", "n", "l",                        // 舌尖中
            "g", "k", "h",                             // 舌根
            "j", "q", "x",                             // 舌面
            "zh", "ch", "sh", "r",                     // 翘舌
            "z", "c", "s",                             // 平舌
            "y", "w"                                   // 半元音
    };

    /**
     * 韵母表，顺序固定。
     *
     * 和 {@link PinyinSyllables#finalOf} 的输出逐字对应 —— 那边返回 34 种，
     * 这里就列 34 个。
     */
    static final String[] FINALS = {
            "a", "o", "e", "i", "u", "v", "er",
            "ai", "ei", "ao", "ou",
            "an", "en", "ang", "eng", "ong",
            "ia", "ie", "iao", "iu", "ian", "in", "iang", "ing", "iong",
            "ua", "uo", "uai", "ui", "uan", "un", "uang",
            "ue", "ve"
    };

    private static final Map<String, Integer> INITIAL_INDEX = new HashMap<>();
    private static final Map<String, Integer> FINAL_INDEX = new HashMap<>();

    static {
        for (int i = 0; i < INITIALS.length; i++) {
            INITIAL_INDEX.put(INITIALS[i], i);
        }
        for (int i = 0; i < FINALS.length; i++) {
            FINAL_INDEX.put(FINALS[i], i);
        }
    }

    /** 一个音节对应的 32 维向量（按声母行 + 韵母行拼起来）。 */
    private final float[] table;

    private PinyinVector(float[] table) {
        this.table = table;
    }

    /**
     * 造一份拼音向量表。
     *
     * <p>初始化是**确定性的**（同样的种子出同样的表），这样训练脚本和 Java
     * 应用各造一次就能对上，不用把这个只有 928 个数的表塞进模型文件。
     *
     * @param seed 初始化种子
     */
    public static PinyinVector create(long seed) {
        int ini = ModelConfig.PINYIN_INITIAL_DIM;
        int fin = ModelConfig.PINYIN_FINAL_DIM;
        float[] t = new float[ModelConfig.INITIAL_COUNT * ini + ModelConfig.FINAL_COUNT * fin];
        // 简单的线性同余，和 python 那边保持同一套数
        long state = seed;
        for (int i = 0; i < t.length; i++) {
            state = state * 6364136223846793005L + 1442695040888963407L;
            // 取高 24 位映射到 [-0.5, 0.5)
            int bits = (int) ((state >>> 40) & 0xFFFFFF);
            t[i] = bits / (float) 0x1000000 - 0.5f;
        }
        return new PinyinVector(t);
    }

    /** 从已有的一串数还原（训练脚本导出时用）。 */
    public static PinyinVector of(float[] table) {
        return new PinyinVector(table.clone());
    }

    /** 拷一份表，给训练脚本读。 */
    public float[] table() {
        return table.clone();
    }

    /**
     * 一个音节的声母下标。
     *
     * @return 0 表示零声母
     */
    Integer initialIndex(String syllable) {
        return INITIAL_INDEX.get(PinyinSyllables.initialOf(syllable));
    }

    /**
     * 一个音节的韵母下标。
     *
     * <p>表外的韵母（理论上不该有）返回 null，调用方走全零。
     */
    Integer finalIndex(String syllable) {
        return FINAL_INDEX.get(PinyinSyllables.finalOf(syllable));
    }

    /**
     * 一个音节拼成 32 维。
     *
     * <p>声母那 16 维填前半，韵母那 16 维填后半；表里没有的写 0。
     */
    float[] vectorOf(String syllable) {
        float[] out = new float[ModelConfig.WORD_PINYIN_DIM];
        Integer si = initialIndex(syllable);
        Integer fi = finalIndex(syllable);
        int iniDim = ModelConfig.PINYIN_INITIAL_DIM;
        if (si != null) {
            System.arraycopy(table, si * iniDim, out, 0, iniDim);
        }
        if (fi != null) {
            int base = ModelConfig.INITIAL_COUNT * iniDim;
            System.arraycopy(table, base + fi * ModelConfig.PINYIN_FINAL_DIM,
                    out, iniDim, ModelConfig.PINYIN_FINAL_DIM);
        }
        return out;
    }

    /** 表里认得的韵母。测试拿它对一遍 {@link PinyinSyllables} 的输出。 */
    static Set<String> knownFinals() {
        return new HashSet<>(Arrays.asList(FINALS));
    }

    /** 表里认得的声母。 */
    static Set<String> knownInitials() {
        return new HashSet<>(Arrays.asList(INITIALS));
    }
}
