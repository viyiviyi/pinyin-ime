package com.dsh.pinyin.engine;

/**
 * 神经模型版的打分器：直接转发给 {@link NeuralRanker}。
 *
 * <p>它保留原来的上下文链（每个 token 一个节点、共享前缀），所以解码器的
 * beam 里几十条路径共享同一段上文时，前缀只算一次 —— 这一点不能被适配层吃掉。
 */
public final class NeuralPredictor implements Predictor {

    private final NeuralRanker ranker;

    public NeuralPredictor(NeuralRanker ranker) {
        this.ranker = ranker;
    }

    public NeuralRanker ranker() {
        return ranker;
    }

    @Override
    public int tokenCount() {
        return ranker.tokenCount();
    }

    @Override
    public Ctx seed(int[] tokens) {
        return ranker.context(tokens);
    }

    @Override
    public Ctx extend(Ctx ctx, int token) {
        return ranker.extend((NeuralRanker.Context) ctx, token);
    }

    @Override
    public float score(Ctx ctx, int token) {
        return ranker.score((NeuralRanker.Context) ctx, token);
    }
}
