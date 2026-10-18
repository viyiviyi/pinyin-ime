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
    // 3 层注意力、d = 208、4 头、RoPE，嵌入与输出解绑。
    //
    // **为什么从 1 层加到 3 层**：1 层且 85% 参数在两张查找表时，模型只能做出
    // "最近几个字的加权搭配"，做不了句子级组合。实测证据是 40 万步训练把语料过了
    // 9.6 遍，验证损失从第 7 万步起一直在 3.07~3.2 之间震荡 —— 训练量不是瓶颈，
    // 是形状到顶了。一句话通不通顺需要跨字组合，一层做不到。
    //
    // **多层下 K/V 缓存的代价**：1 层时每个 token 的 K/V 只由它自己的嵌入算出，
    // 与上文无关，所以滑窗时丢掉最旧那句的 K/V 就行，不用重算。多层时第 L 层的
    // K/V 依赖第 L-1 层混过上文的输出，丢掉开头就必须把剩下那几层整段重算。
    // 这个代价收得下：重算只在"第 4 句进来、删掉第 1 句"那一刻发生（约每 23~50 字
    // 一次），而且重算范围恒定为剩下的 MAX_SENTENCES 句，不随使用时间增长。
    //
    // 为什么 RoPE：不占参数，而且是**相对位置** —— 丢掉最旧那句时，剩下几句
    // 的位置含义不会漂移。绝对位置编码在这里会出问题。
    //
    // 1.0.84 起**嵌入与输出解绑**：多一份 CHARS × DIM 的输出矩阵，为了让模型能
    // 在线学习 —— 只更新输出矩阵里被选中的那一行，嵌入和注意力层保持出厂状态。

    /** 注意力维度 d。 */
    public static final int DIM = 208;

    /** 注意力头数。 */
    public static final int HEADS = 4;

    /** 每头维度。写成字面量，Python 侧是从本文件里解析数字的，不接受表达式。 */
    public static final int HEAD_DIM = 52;

    /**
     * 层数。
     *
     * 2 层就能让第 2 层看到"字的组合"，3 层开始具备跨句的部分组合能力。
     * 再加层收益递减而端侧耗时线性增长，先定 3。
     */
    public static final int LAYERS = 3;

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
     *   token 嵌入                       CHARS × DIM              = 1,456,000
     *   输出矩阵                          CHARS × DIM              = 1,456,000
     *   每层：Q/K/V/O 四个投影            4 × DIM × DIM            =   173,056
     *         前馈两个矩阵（无偏置）       2 × DIM × FFN            =   346,112
     *         注意力前、前馈前各一组 LN      2 × 2 × DIM              =       832
     *   三层合计                                                   = 1,560,000
     *   输出前那一组 LN                   2 × DIM                  =       416
     *   ------------------------------------------------------------------
     *   合计                                                        = 4,472,416 ≈ 4.47M
     *
     * 前向（pre-norm，L 层）：
     *   h = E[t]
     *   对每一层：
     *     a = Attention(Wq·LN1(h), Wk·LN1(h), Wv·LN1(h))      q/k 施加 RoPE
     *     h = h + Wo·a
     *     h = h + Wf2 · gelu(Wf1 · LN2(h))
     *   out = O · LNF(h)                                        ← 输出矩阵独立
     */
    public static long paramCount() {
        long embed = (long) CHARS * DIM;
        long out = (long) CHARS * DIM;
        long perLayer = 4L * DIM * DIM + 2L * DIM * FFN + 2L * 2L * DIM;
        long finalNorm = 2L * DIM;
        return embed + out + perLayer * LAYERS + finalNorm;
    }
}
