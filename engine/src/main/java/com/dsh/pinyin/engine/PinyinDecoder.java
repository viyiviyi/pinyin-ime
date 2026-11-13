package com.dsh.pinyin.engine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用带拼音输入的模型解句子：一次前向看完整串拼音，每个音节出一个汉字分布。
 *
 * <p>和旧的 {@link SentenceDecoder} 的本质区别是**后面的拼音能纠正前面的字**。
 * 旧模型只吃已上屏的汉字、只往左看，`jintian` 的第一个字只能由 `jin` 决定；
 * 这里整串拼音一起进注意力，算第一个音节的隐状态时已经看到了后面所有音节。
 * 实测 `pen` + `you` 在上文「他是我最好的」之后能给出「朋友」—— 用户敲的是 pen，
 * 正确的字读 peng，单看第一个音节永远选不到它。
 *
 * <p>做法：
 * <ol>
 *   <li>分词器把输入切成若干种音节序列；每种跑一次前向；</li>
 *   <li>每个音节上按模型的分布取前若干字，且要求这个字的读音和敲的音节
 *       差不超过一个字母（保证模型不会借着上下文说出一个读音完全无关的字）；</li>
 *   <li>各位置之间用 beam 连起来，同时叠加"这几个字拼起来是不是词库里的词"
 *       这一项 —— 模型懂搭配，不懂"这个词有多常用"。</li>
 * </ol>
 */
public final class PinyinDecoder {

    /** 每个 token 是不是汉字，以及它最常见的读音；只算一次。 */
    private final boolean[] isHanzi;
    private final String[] reading;

    /** 每个音节从模型里取多少个字。 */
    private static final int PER_SYLLABLE = 8;
    /** 每个音节位置保留多少条路径。 */
    private static final int BEAM = 24;
    /** 一次最多试几种音节切法。 */
    private static final int MAX_SEGMENTATIONS = 3;
    /** "是不是词库里的词"这一项的权重。 */
    private static final float W_WORD = 1.0f;
    /** 词频分档的中心：log(1+词频) 减掉它之后，常见词为正、冷僻词接近 0。 */
    private static final float WORD_CENTER = 8.0f;
    /** 检查末尾几个字能不能成词：词库里最长的词六个音节。 */
    private static final int MAX_WORD_CHARS = 6;

    /** 一条解出来的候选。 */
    public static final class Result {
        public final String text;
        /** 模型的平均对数概率（每音节一份），越高越像话。 */
        public final float average;
        public final float score;

        Result(String text, float average, float score) {
            this.text = text;
            this.average = average;
            this.score = score;
        }
    }

    private final PinyinModel model;
    private final PinyinDict dict;
    private final Vocabulary vocab;
    private final PinyinSegmenter segmenter;

    /** 读音 → 字 token。启动时建一次，解码时只查表。 */
    private final Map<String, List<Integer>> tokensByReading = new LinkedHashMap<>();
    /** 所有出现过的读音。 */
    private final List<String> allReadings = new ArrayList<>();
    /** 音节 → 允许的字 token（读音差不超过一个字母）。 */
    private final Map<String, int[]> allowedCache = new LinkedHashMap<>();

    /** 词库里每个词的最高词频，用来算成词加成。 */
    private final Map<String, Integer> wordFreq = new LinkedHashMap<>();

    public PinyinDecoder(PinyinModel model, PinyinDict dict, Vocabulary vocab) {
        this.model = model;
        this.dict = dict;
        this.vocab = vocab;
        this.segmenter = new PinyinSegmenter();
        // 长度要按**模型字表**（7000）算，不能用 vocab.tokens()（6999）：
        // 模型输出那一维是 CHARS，最后一个槽位在 Vocabulary 里没有对应 token。
        int tokenCount = model.chars();
        isHanzi = new boolean[tokenCount];
        reading = new String[tokenCount];
        for (int t = 0; t < tokenCount; t++) {
            String token = vocab.tokenOf(t);
            if (token == null || token.length() != 1) {
                continue;
            }
            char c = token.charAt(0);
            if (c >= 0x4e00 && c <= 0x9fa5) {
                isHanzi[t] = true;
                reading[t] = dict.charPinyin(token);
            }
        }
        // 读音反查表：给一个音节，立刻能拿到读音够近的那批字
        for (int t = 0; t < tokenCount; t++) {
            String r = reading[t];
            if (r == null) {
                continue;
            }
            tokensByReading.computeIfAbsent(r, k -> new ArrayList<>()).add(t);
            if (!allReadings.contains(r)) {
                allReadings.add(r);
            }
        }
        for (PinyinDict.Entry entry : dict.entries()) {
            if (entry.word.length() < 2) {
                continue;
            }
            Integer old = wordFreq.get(entry.word);
            if (old == null || entry.freq > old) {
                wordFreq.put(entry.word, entry.freq);
            }
        }
    }

    public PinyinModel model() {
        return model;
    }

    /**
     * 把一串拼音解成若干条候选句子。
     *
     * @param input         用户敲的原始字母串
     * @param contextTokens 已经上屏的汉字（作为上文）
     * @param limit         最多返回几条
     */
    public List<Result> decode(String input, int[] contextTokens, int limit) {
        if (input == null || input.isEmpty() || limit <= 0) {
            return new ArrayList<>();
        }
        String cleaned = input.replace("'", "").toLowerCase(java.util.Locale.ROOT);
        if (cleaned.isEmpty()) {
            return new ArrayList<>();
        }
        // 切法只在短输入上多试几种：`xian` 可能是 xian 也可能是 xi+an，两种都得算。
        // 长输入（5 个音节以上）切分歧义少，而每多试一种就多一次完整前向 ——
        // 实测 7 个音节一次前向 43 ms，试三种就是 130 ms，手机上按一次键要等半秒。
        int tries = cleaned.length() <= 10 ? MAX_SEGMENTATIONS : 1;
        List<List<String>> segmentations = segmenter.segment(cleaned, tries);
        if (segmentations.isEmpty()) {
            return new ArrayList<>();
        }

        Map<String, Result> merged = new LinkedHashMap<>();
        for (List<String> syllables : segmentations) {
            if (syllables.isEmpty()) {
                continue;
            }
            int[][] ids = new int[syllables.size()][];
            int[][] allowed = new int[syllables.size()][];
            for (int i = 0; i < syllables.size(); i++) {
                ids[i] = vocab.charsOf(syllables.get(i));
                allowed[i] = allowedFor(syllables.get(i));
            }
            float[][] raw = model.forward(contextTokens, ids, allowed);

            // 每个位置：模型给的高分字里，读音和敲的音节够接近的那些
            List<int[]> charTokens = new ArrayList<>(syllables.size());
            List<float[]> charScores = new ArrayList<>(syllables.size());
            for (int s = 0; s < syllables.size(); s++) {
                int[] picked = topTokens(raw[s], allowed[s], PER_SYLLABLE);
                charTokens.add(picked);
                float[] scores = new float[picked.length];
                for (int i = 0; i < picked.length; i++) {
                    scores[i] = raw[s][indexOf(allowed[s], picked[i])];
                }
                charScores.add(scores);
            }

            // beam：逐音节把字连起来
            List<String> texts = new ArrayList<>();
            List<Float> sums = new ArrayList<>();
            texts.add("");
            sums.add(0f);
            for (int s = 0; s < syllables.size(); s++) {
                List<String> nextTexts = new ArrayList<>();
                List<Float> nextSums = new ArrayList<>();
                int[] tokens = charTokens.get(s);
                float[] scores = charScores.get(s);
                for (int i = 0; i < texts.size(); i++) {
                    String prefix = texts.get(i);
                    float base = sums.get(i);
                    for (int k = 0; k < tokens.length; k++) {
                        String ch = vocab.tokenOf(tokens[k]);
                        if (ch == null || ch.length() != 1) {
                            continue;
                        }
                        nextTexts.add(prefix + ch);
                        nextSums.add(base + scores[k]);
                    }
                }
                if (nextTexts.isEmpty()) {
                    texts.clear();
                    sums.clear();
                    break;
                }
                int[] keep = keepBest(nextSums, BEAM);
                List<String> keptTexts = new ArrayList<>(keep.length);
                List<Float> keptSums = new ArrayList<>(keep.length);
                for (int idx : keep) {
                    keptTexts.add(nextTexts.get(idx));
                    keptSums.add(nextSums.get(idx));
                }
                texts = keptTexts;
                sums = keptSums;
            }
            for (int i = 0; i < texts.size(); i++) {
                String text = texts.get(i);
                if (text.isEmpty()) {
                    continue;
                }
                float average = sums.get(i) / syllables.size();
                float score = average + W_WORD * wordScore(text);
                Result old = merged.get(text);
                if (old == null || score > old.score) {
                    merged.put(text, new Result(text, average, score));
                }
            }
        }

        List<Result> out = new ArrayList<>(merged.values());
        out.sort((a, b) -> Float.compare(b.score, a.score));
        if (out.size() > limit) {
            out = new ArrayList<>(out.subList(0, limit));
        }
        return out;
    }

    /** 诊断用：拿到某个音节允许的字 token。 */
    int[] allowedForTest(String syllable) {
        return allowedFor(syllable);
    }

    /** 这个音节允许出现哪些字：读音和它差不超过一个字母的那些。 */
    private int[] allowedFor(String syllable) {
        int[] cached = allowedCache.get(syllable);
        if (cached != null) {
            return cached;
        }
        List<Integer> tokens = new ArrayList<>();
        for (String r : allReadings) {
            if (!nearReading(r, syllable)) {
                continue;
            }
            List<Integer> list = tokensByReading.get(r);
            if (list != null) {
                tokens.addAll(list);
            }
        }
        int[] out = new int[tokens.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = tokens.get(i);
        }
        allowedCache.put(syllable, out);
        return out;
    }

    /** 从裁剪过的 logits 里取分数最高的若干个字。 */
    private int[] topTokens(float[] logits, int[] allowed, int k) {
        int n = logits.length;
        int[] best = new int[k];
        float[] bestScore = new float[k];
        java.util.Arrays.fill(bestScore, Float.NEGATIVE_INFINITY);
        int count = 0;
        for (int i = 0; i < n; i++) {
            float v = logits[i];
            for (int slot = 0; slot < k; slot++) {
                if (v > bestScore[slot]) {
                    System.arraycopy(best, slot, best, slot + 1, k - slot - 1);
                    System.arraycopy(bestScore, slot, bestScore, slot + 1, k - slot - 1);
                    best[slot] = allowed[i];
                    bestScore[slot] = v;
                    if (best[slot] >= 0) {
                        count = Math.max(count, slot + 1);
                    }
                    break;
                }
            }
        }
        int[] out = new int[count];
        System.arraycopy(best, 0, out, 0, count);
        return out;
    }

    /**
     * 这个读音和用户敲的音节够不够近。
     *
     * <p>允许一个字母的差（增/删/换）：用户敲 `pen` 想要「朋」（peng）正是这一类。
     * 再放宽就会让模型借着上下文说出读音完全无关的字 —— 那不是纠错，是换词。
     */
    private static boolean nearReading(String reading, String typed) {
        if (reading.equals(typed)) {
            return true;
        }
        int a = reading.length();
        int b = typed.length();
        if (Math.abs(a - b) > 1) {
            return false;
        }
        if (a == b) {
            int diff = 0;
            for (int i = 0; i < a; i++) {
                if (reading.charAt(i) != typed.charAt(i)) {
                    if (++diff > 1) {
                        return false;
                    }
                }
            }
            return true;
        }
        // 一长一短：短的是长的删掉一个字符
        String longer = a > b ? reading : typed;
        String shorter = a > b ? typed : reading;
        int i = 0;
        int j = 0;
        boolean skipped = false;
        while (i < longer.length() && j < shorter.length()) {
            if (longer.charAt(i) == shorter.charAt(j)) {
                i++;
                j++;
            } else if (!skipped) {
                skipped = true;
                i++;
            } else {
                return false;
            }
        }
        return true;
    }

    /**
     * 这条文本按词库切分能有多高的词频。
     *
     * <p>模型懂"字与字怎么接"，不懂"这几个字连起来是不是一个词"。打 `jinian`
     * 时「今年」和「几念」在模型眼里都通顺，是词频把它们分开的。
     *
     * <p>做法是**整句最优分词**（从后往前的动态规划），不是只看末尾两个字：
     * 只扫末尾的话，「明天件」和「明天见」都命中「明天」，分数一样，帮不上忙。
     * 整句 DP 至少能把「今年」这种整词命中挑出来。
     *
     * <p>每一项取 `log(1+词频) - FREQ_NORM`，和旧的解码器同一把尺子；单字不给分，
     * 于是"能切成词"永远优于"切不成词"。
     */
    private float wordScore(String text) {
        int n = text.length();
        float[] best = new float[n + 1];
        java.util.Arrays.fill(best, Float.NEGATIVE_INFINITY);
        best[0] = 0f;
        for (int i = 1; i <= n; i++) {
            int longest = Math.min(MAX_WORD_CHARS, i);
            for (int len = 1; len <= longest; len++) {
                int j = i - len;
                if (best[j] == Float.NEGATIVE_INFINITY) {
                    continue;
                }
                float part;
                if (len == 1) {
                    // 单字给 0，让"能切成词"永远优于"切不成词"
                    part = 0f;
                } else {
                    Integer freq = wordFreq.get(text.substring(j, i));
                    if (freq == null) {
                        continue;
                    }
                    // **必须是正分。** 第一版这里写的是 log(1+freq) - 14，那是负数，
                    // 等于"能切成词"反而被罚，实测「盆友」压住「朋友」、「几念」
                    // 压住「今年」—— 正好反了。减 8 是把分档居中：常见词拿正分，
                    // 冷僻词接近 0，切不成词的单字是 0。
                    part = (float) Math.log(1 + freq) - WORD_CENTER;
                }
                float candidate = best[j] + part;
                if (candidate > best[i]) {
                    best[i] = candidate;
                }
            }
        }
        // 按字数平均：不平均的话长句会因为"能凑出更多词"白占便宜
        return best[n] == Float.NEGATIVE_INFINITY ? -8f : best[n] / Math.max(1, n / 2);
    }

    /** 按分数取前 beam 个，返回它们的下标。 */
    private static int[] keepBest(List<Float> sums, int beam) {
        Integer[] order = new Integer[sums.size()];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        java.util.Arrays.sort(order, (a, b) -> Float.compare(sums.get(b), sums.get(a)));
        int n = Math.min(beam, order.length);
        int[] out = new int[n];
        for (int i = 0; i < n; i++) {
            out[i] = order[i];
        }
        return out;
    }

    private static int indexOf(int[] array, int value) {
        for (int i = 0; i < array.length; i++) {
            if (array[i] == value) {
                return i;
            }
        }
        return 0;
    }
}
