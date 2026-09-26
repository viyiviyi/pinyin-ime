package com.dsh.pinyin.engine;

/**
 * 端侧模型的形状。所有尺寸集中在这里，参数量一眼可见，也便于 Python 预训练
 * 脚本和 Java 推理代码保持同一套数字。
 *
 * 模型是**字级**的：一个词不再占输出层的一行，而是由组成它的字拼出来。
 *
 *   字输入嵌入  CHARS × EMBED           = 6000 × 32 = 192,000
 *   字输出向量  CHARS × HIDDEN          = 6000 × 48 = 288,000
 *   隐层        INPUT × HIDDEN + HIDDEN = 48 × 48 + 48 = 2,352
 *   应用嵌入    APP_SLOTS × APP_EMBED   = 64 × 16  =   1,024
 *   ------------------------------------------------------------
 *   合计                                            483,376 ≈ 0.5M
 *
 * 为什么要改成字级：词级输出层是"一个词一行"，词表一旦定死，表外的词就永远
 * 拿不到分数 —— 而用户恰恰会造出「今天天气」这种词表里根本没有的词。字级没有
 * 这个问题：新词的每个字都在字表里，拼出来就是有意义的向量，也能跟着在线学习
 * 一起更新。
 */
public final class ModelConfig {

    /** 参与建模的汉字数量，最后一个槽位固定留给"字表里没有的字"。 */
    public static final int CHARS = 6000;

    /** 字嵌入维度。 */
    public static final int EMBED = 32;

    /** 应用槽位总数，第 0 个固定留给"通用"。 */
    public static final int APP_SLOTS = 64;

    /** 应用嵌入维度。 */
    public static final int APP_EMBED = 16;

    /** 隐层宽度。 */
    public static final int HIDDEN = 48;

    /** 隐层输入维度：上一个词的字嵌入均值 + 当前应用的嵌入。 */
    public static final int INPUT = EMBED + APP_EMBED;

    /** 未知字的槽位下标。 */
    public static final int UNKNOWN = CHARS - 1;

    private ModelConfig() {
    }

    /** 参数总量。 */
    public static long paramCount() {
        long embed = (long) CHARS * EMBED;
        long out = (long) CHARS * HIDDEN;
        long app = (long) APP_SLOTS * APP_EMBED;
        long hidden = (long) INPUT * HIDDEN + HIDDEN;
        return embed + out + app + hidden;
    }
}
