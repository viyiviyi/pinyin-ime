package com.dsh.pinyin.engine;

/**
 * 文字链版的打分器：上下文就是"上一个字"。
 *
 * <p>比神经模型少得多 —— 它不知道两三个字之前是什么。但快（一次查表）而且
 * 恰好能治字格解码最常犯的错：把「苹果」拆成「平过」。语料里 P(果|苹)=0.945、
 * P(过|平)≈0，一条链就分开了。
 */
public final class BigramPredictor implements Predictor {

    private final BigramModel bigram;

    public BigramPredictor(BigramModel bigram) {
        this.bigram = bigram;
    }

    /** 上下文只有一个"上一个字"；{@code last < 0} 表示句首。 */
    private static final class State implements Predictor.Ctx {
        final int last;

        State(int last) {
            this.last = last;
        }
    }

    @Override
    public int tokenCount() {
        return bigram.chars();
    }

    @Override
    public Ctx seed(int[] tokens) {
        return new State(tokens == null || tokens.length == 0 ? -1 : tokens[tokens.length - 1]);
    }

    @Override
    public Ctx extend(Ctx ctx, int token) {
        return new State(token);
    }

    @Override
    public float score(Ctx ctx, int token) {
        // ctx 可能为 null：解码器的空路径（没有任何上文）就带着 null，
        // 神经模型那边把 null 当"没有上文"，这里同样按句首处理。
        int last = ctx == null ? -1 : ((State) ctx).last;
        return bigram.score(last, token);
    }
}
