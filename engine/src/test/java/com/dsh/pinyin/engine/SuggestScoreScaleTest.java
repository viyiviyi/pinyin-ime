package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.util.Locale;

/** 量首字 logit 与整词平均 logit 的量级，确认两者能不能放进同一个 softmax。 */
public class SuggestScoreScaleTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    @Test
    public void 两种分的量级() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }
        engine.setPreviousWord("今天");

        NeuralRanker ranker = engine.ranker();
        Vocabulary vocab = engine.vocabulary();
        NeuralRanker.Context base = ranker.context(engine.contextTokensForTest());
        System.out.println("base=" + (base == null ? "null" : "ok"));
        if (base == null) {
            return;
        }
        float[] charScores = new float[ranker.tokenCount()];
        ranker.scoresAll(base, charScores);

        String[] words = {"天气", "天赋", "天天", "天下", "天才", "天然", "天生", "天涯", "天津", "今天"};
        for (String word : words) {
            int[] tokens = vocab.charsOf(word);
            if (tokens.length == 0) {
                continue;
            }
            float first = charScores[tokens[0]];
            float whole = averageLogit(ranker, base, tokens, 3);
            System.out.println(String.format(Locale.US, "%s  首字 logit=%8.3f  整词平均=%8.3f",
                    word, first, whole));
        }
        base.clearChildren();
    }

    private static float averageLogit(NeuralRanker ranker, NeuralRanker.Context base,
                                      int[] tokens, int maxChars) {
        int n = Math.min(tokens.length, maxChars);
        NeuralRanker.Context ctx = base;
        float sum = 0f;
        int counted = 0;
        for (int i = 0; i < n; i++) {
            if (ctx != null) {
                sum += ranker.score(ctx, tokens[i]);
                counted++;
            }
            if (i + 1 < n) {
                ctx = ranker.extend(ctx, tokens[i]);
            }
        }
        return counted == 0 ? 0f : sum / counted;
    }
}
