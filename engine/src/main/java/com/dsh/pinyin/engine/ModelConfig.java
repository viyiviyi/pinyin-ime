package com.dsh.pinyin.engine;

/**
 * 端侧模型的形状。所有尺寸集中在这里，参数量一眼可见，也便于 Python 预训练
 * 脚本和 Java 推理代码保持同一套数字。
 *
 * 模型是**字级语言模型**：给定前面几个 token，给当前位置每一个可能 token 打分。
 *
 *   token 嵌入     CHARS × EMBED           = 7000 × 192 = 1,344,000
 *   token 输出向量  CHARS × HIDDEN          = 7000 × 448 = 3,136,000
 *   隐层           INPUT × HIDDEN + HIDDEN = 1152 × 448 + 448 = 516,544
 *   ------------------------------------------------------------
 *   合计                                           4,996,544 ≈ 5.0M
 *
 * 它**不产生候选**。候选是解码器算出来的：把拼音串切成一串音节位置，每个位置
 * 给出"这个拼音可能是哪些字"（打 zhong 就是 zhong 底下那几十个字，打首字母 z
 * 就是全部 z 声母的字），模型只在那个集合里挑最合上文的一个。所以模型的本职
 * 是"读过成句的文本，知道字与字怎么接"，而不是"记住某些词"。
 *
 * 为什么是字级而不是词级：输入法要处理词库里没有的词（用户自造的「张三」
 * 「我们组的项目代号」），词级模型对表外词只能返回 0 分。字级没有这个问题 ——
 * 任何汉字都能映射到字表里的一个槽位，拼出来就是有意义的向量。
 *
 * 和上一版（0.5M）的区别，一是变大，二是**看得到语序**。上一版的输入是
 * "上一个词的字嵌入均值"，均值对词序不敏感，README 里如实记着「天气」和
 * 「气天」拿到同样的分数；这一版把前 WINDOW 个 token 的嵌入按位置拼起来，
 * 顺序不同就是不同的输入。
 */
public final class ModelConfig {

    /**
     * token 表的大小，最后一个槽位固定留给"表里没有的字符"。
     *
     * 构成：词库覆盖的 6870 个汉字（按字频降序）+ 26 个小写字母 + 10 个数字
     * + 31 个常用中英标点 = 6937，剩下 62 个是占位槽位。占位槽位不映射任何
     * 真实字符，永远进不了候选集合，只是为了让表长是一个整齐的定值。
     */
    public static final int CHARS = 7000;

    /** token 嵌入维度。 */
    public static final int EMBED = 192;

    /** 隐层宽度。 */
    public static final int HIDDEN = 448;

    /**
     * 上下文窗口：看前面几个 token。
     *
     * 6 是被两件事共同定下来的：短了学不到成句的接法（中文里"因为…所以"
     * 这类搭配能跨四五个字），长了参数就得从字表那边挪过来。窗口每加一格，
     * 隐层的输入维度就多 EMBED 维，W1 跟着涨。
     */
    public static final int WINDOW = 6;

    /** 隐层输入维度：前 WINDOW 个 token 的嵌入按位置拼接。 */
    public static final int INPUT = WINDOW * EMBED;

    /** 未知 token 的槽位下标。 */
    public static final int UNKNOWN = CHARS - 1;

    /** 应用槽位总数，第 0 个固定留给"通用"。这是学习账本用的，不参与模型。 */
    public static final int APP_SLOTS = 64;

    private ModelConfig() {
    }

    /** 参数总量。 */
    public static long paramCount() {
        long embed = (long) CHARS * EMBED;
        long out = (long) CHARS * HIDDEN;
        long hidden = (long) INPUT * HIDDEN + HIDDEN;
        return embed + out + hidden;
    }
}
