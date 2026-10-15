package com.dsh.pinyin.engine;

/**
 * 端侧模型的形状。所有尺寸集中在这里，参数量一眼可见，也便于 Python 预训练
 * 脚本和 Java 推理代码保持同一套数字。
 *
 * 模型是**字级语言模型**：给定前面若干 token，给当前位置每一个可能 token 打分。
 *
 *   token 嵌入                       CHARS × DIM        = 1,456,000
 *   输出矩阵（1.0.84 起与嵌入解绑）    CHARS × DIM        = 1,456,000
 *   Q/K/V/O 四个投影                 4 × DIM × DIM      =   173,056
 *   前馈两个矩阵（无偏置）            2 × DIM × FFN      =   346,112
 *   LayerNorm                        3 × 2 × DIM        =     1,248
 *   ------------------------------------------------------------------
 *   合计                                                 3,432,416 ≈ 3.43M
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
 * 上下文是**按句滑动**的：最多看前 {@link #MAX_SENTENCES} 句，只有新收一句时
 * 最旧那句才滑走，句内打字一次都不重算。形状与文件布局的完整说明见
 * {@code MODEL-REFACTOR.md} 第 3 节。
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

    // ------------------------------------------------ 现行：按句滑动的注意力 ----
    //
    // 1 层注意力、d = 208、4 头、RoPE，嵌入与输出**绑定共用一份**。
    //
    // 为什么是 1 层：单层下 K/V 只由各 token 自己的嵌入算出，滑窗时直接丢掉
    // 最旧那句的 K/V 行即可，**不必重算**。两层及以上，第 2 层的 K/V 依赖第 1
    // 层的输出、而第 1 层已经混了上文，删掉前面就必须把后面整段重算；按
    // "每 15~25 字滑一次"的频率，多层会把代价放大。
    //
    // 为什么 RoPE：不占参数，而且是**相对位置** —— 丢掉最旧那句时，剩下几句
    // 的位置含义不会漂移。绝对位置编码在这里会出问题。
    //
    // 1.0.84 起**嵌入与输出解绑**：多一份 CHARS × DIM 的输出矩阵，参数量从
    // 1.98M 涨到 3.43M。解绑是为了让模型能**在线学习** —— 只更新输出矩阵里
    // 被选中的那一行，嵌入和注意力层保持出厂状态。原来绑定是为了"压到 2M 以内"，
    // 那条约束已经不需要了（用户明确说 3M 以内没问题）。

    /** 注意力维度 d。 */
    public static final int DIM = 208;

    /** 注意力头数。 */
    public static final int HEADS = 4;

    /** 每头维度。写成字面量，Python 侧是从本文件里解析数字的，不接受表达式。 */
    public static final int HEAD_DIM = 52;

    /** 层数。见上面「为什么是 1 层」。 */
    public static final int LAYERS = 1;

    /** 前馈隐层宽度。 */
    public static final int FFN = 832;

    /**
     * 上下文最多包含几句。
     *
     * 这是模型的窗口边界：只有**新收一句**时最旧那句才滑走，也只有那一刻才动
     * K/V 缓存；句内打字一次都不重算。语料中位 23 字/句，三句约 69 字。
     */
    public static final int MAX_SENTENCES = 3;

    /** RoPE 的基频。训练与推理必须是同一个数。 */
    public static final int ROPE_BASE = 10000;

    /**
     * LayerNorm 的 eps。训练与推理必须是同一个数。
     *
     * <p>预训练脚本从本文件里解析这个值，不自己写一份 —— 差了就是"模型好像
     * 变笨了"这类不报错的错。
     */
    public static final float LAYER_NORM_EPS = 1e-6f;

    /** gelu 用 tanh 近似时的两个常数，同样必须和训练侧一致。 */
    public static final float SQRT_2_OVER_PI = 0.7978845608028654f;
    public static final float GELU_CUBIC = 0.044715f;

    /** 未知 token 的槽位下标。 */
    public static final int UNKNOWN = CHARS - 1;

    /** 应用槽位总数，第 0 个固定留给"通用"。这是学习账本用的，不参与模型。 */
    public static final int APP_SLOTS = 64;

    private ModelConfig() {
    }

    /**
     * 模型的参数总量。
     *
     *   token 嵌入                       CHARS × DIM        = 1,456,000
     *   输出矩阵                          CHARS × DIM        = 1,456,000
     *   Q/K/V/O 四个投影                 4 × DIM × DIM      =   173,056
     *   前馈两个矩阵（无偏置）            2 × DIM × FFN      =   346,112
     *   LayerNorm：注意力前、前馈前、输出前，各带 gain 与 bias
     *                                    3 × 2 × DIM        =     1,248
     *   ------------------------------------------------------------------
     *   合计                                                 3,432,416 ≈ 3.43M
     *
     * 前向（pre-norm，1 层）：
     *   h = E[t]
     *   a = Attention(Wq·LN1(h), Wk·LN1(h), Wv·LN1(h))      q/k 施加 RoPE
     *   h = h + Wo·a
     *   h = h + Wf2 · gelu(Wf1 · LN2(h))
     *   out = O · LNF(h)                                     ← 输出矩阵独立
     */
    public static long paramCount() {
        long embed = (long) CHARS * DIM;
        long out = (long) CHARS * DIM;
        long attn = 4L * DIM * DIM;
        long ffn = 2L * DIM * FFN;
        long norm = 3L * 2L * DIM;
        return embed + out + attn + ffn + norm;
    }
}
