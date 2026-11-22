package com.dsh.pinyin.engine;

/**
 * 解码器与候选排序共用的"下一个字"打分器。
 *
 * <p>现在有两个实现，用户可以在设置里二选一：
 * <ul>
 *   <li>{@link NeuralPredictor}：3 层注意力模型，看 1~3 句上文，慢但上下文强；</li>
 *   <li>{@link BigramPredictor}：文字链（每个字后面最常接什么字），只记前一个字，
 *       极快、505KB，但语境一长就弱。</li>
 * </ul>
 *
 * <p>解码器（{@code SentenceDecoder}）只依赖这个接口，不关心背后是哪种模型。
 */
public interface Predictor {

    /** 契约：上下文是一个不透明对象，由实现自己决定里面存什么。 */
    interface Ctx {
    }

    /** 词表大小（打分时 token 的合法上界）。 */
    int tokenCount();

    /** 用已经上屏的一段 token 起一个上下文。 */
    Ctx seed(int[] tokens);

    /** 在上下文后面接一个 token，返回新的上下文。 */
    Ctx extend(Ctx ctx, int token);

    /** 给定上下文，下一个 token 的对数概率（越大越好）。 */
    float score(Ctx ctx, int token);
}
