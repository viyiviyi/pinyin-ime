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
    /**
     * 一处手误的代价，折算成"少一次前向"。
     *
     * 切分的好坏不能只看"有没有手误"：`woomen` 既能切成 wo+o+men（零手误，
     * 但多出一个音节），也能切成 woo→wo + men（一处手误，两个音节）。前者是
     * 合法切分，可它解出来是「我我们」—— 真实用户不会这么打。
     * 所以每个音节也给一点代价，让"音节少、但有手误"和"音节多、零手误"能比。
     */
    private static final float COST_TYPO = 2.0f;
    private static final float COST_SYLLABLE = 1.0f;
    /**
     * 一个只打了首字母的音节要多少代价。
     *
     * <p>定成和完整音节一样贵：简拼不是打错，它只是少给了几个字母，
     * 不该按手误罚（那样 {@code jtwcsm} 这种整串简拼会因为"手误超过 2 处"
     * 直接切不出来，实测切法 0 种）。但它也不该比完整音节更便宜，
     * 否则任何输入都会被拆成一串单字母。
     */
    private static final float COST_ABBREV = 1.0f;
    /** 相邻音节成词能抵掉多少代价。要够大才能分辨 `fang'an` 和 `fan'gan`。 */
    private static final float COST_WORD_HIT = 1.2f;
    /** 最多容忍几处手误：再多就不是打字问题了。 */
    private static final int MAX_TYPOS = 2;
    /** 一条输入最多切几个音节。 */
    private static final int MAX_SYLLABLES = 14;
    /** 最多保留几种切法给模型去比。 */
    private static final int MAX_SPLITS = 4;

    /** 一条解出来的候选。 */
    public static final class Result {
        public final String text;
        /** 模型的平均对数概率（每音节一份），越高越像话。 */
        public final float average;
        public final float score;
        /**
         * 这条候选吃掉了输入里的多少个字符。
         *
         * <p>逐字拼接（{@link #decodeChain}）会在概率不够时提前断开，于是它只
         * 解释了输入的一段。取候选上屏时要用这个长度把剩下的字母留住。
         * 整串解（{@link #decode}）永远是整串，记 -1 表示"吃完了"。
         */
        public final int consumed;

        Result(String text, float average, float score) {
            this(text, average, score, -1);
        }

        Result(String text, float average, float score, int consumed) {
            this.text = text;
            this.average = average;
            this.score = score;
            this.consumed = consumed;
        }
    }

    /**
     * 逐字拼接时，下一个字的最低概率。
     *
     * <p>用户的口径：「当模型推测的下一个字概率高到一定程度时才选中拼进候选，
     * 如果概率不够长句中断在前一个」。比起"整串解出来再排序"，这样做的好处是
     * 不会把一串概率都很低的猜测硬拼成一句看着像话的长句 —— 那种候选上屏一次
     * 就要整段删掉，比只给半句更难受。
     *
     * <p>取值在 0.3 附近：常见字的 top1 一般 0.5~0.9，输错的音节会掉到 0.2 以下。
     */
    public static final float CHAIN_MIN_PROB = 0.30f;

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
    /** 末尾半截音节的前缀 → 候选字。和 allowedCache 分开，键的含义不一样。 */
    private final Map<String, int[]> prefixCache = new LinkedHashMap<>();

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

    /**
     * 让模型学一步：喂"这次敲的那串字母"，把上屏的每个字推上去。
     *
     * <p>字母按**上屏字的读音长度**分段，而不是重新切分：这次输入最终被用户
     * 认可成了这几个字，那几个字就是这串字母的正确切分，不需要再猜一遍。
     * 长度对不上（用户是拼起来选的、或者字数比音节多）就整步跳过 —— 有一次
     * 对齐错了，会把错的东西教给模型。
     *
     * <p>敲错的字母**照原样喂**。这正是要学的东西：训练时手误是输入的一部分，
     * 不能在这里先抹平。
     *
     * @param typed    用户敲的原始字母串（可能带错，可能带撇号）
     * @param tokens   上屏的每个字的 token
     * @param context  已上屏的上文 token（不含这次的字）
     * @param rate     步长
     * @return 学了几步；对齐失败返回 0
     */
    public int learn(String typed, int[] tokens, int[] context, float rate) {
        if (typed == null || tokens == null || tokens.length == 0) {
            return 0;
        }
        String cleaned = typed.replace("'", "").toLowerCase(java.util.Locale.ROOT);
        if (cleaned.isEmpty()) {
            return 0;
        }
        // 每个字的读音
        String[] readings = new String[tokens.length];
        int total = 0;
        for (int i = 0; i < tokens.length; i++) {
            String reading = this.reading[tokens[i]];
            if (reading == null || reading.isEmpty()) {
                return 0;
            }
            readings[i] = reading;
            total += reading.length();
        }
        // 长度**不必相等**：用户多敲一个字母（woomen）、少敲一个（womn）都是要学
        // 的样本 —— 那正是"越用越会纠错"的来源。允许每个音节上下浮动一个字符。
        int[] lengths = alignLengths(cleaned, readings);
        if (lengths == null) {
            return 0;
        }
        int[][] ids = new int[tokens.length][];
        int at = 0;
        for (int i = 0; i < tokens.length; i++) {
            ids[i] = vocab.charsOf(cleaned.substring(at, at + lengths[i]));
            at += lengths[i];
        }
        float[][] hidden = model.forwardHidden(context == null ? new int[0] : context, ids);
        for (int i = 0; i < tokens.length; i++) {
            model.learn(hidden[i], tokens[i], rate);
        }
        return tokens.length;
    }

    /**
     * 把敲出来的字母串对齐到每个字的读音上，返回每段该吃几个字符。
     *
     * <p>允许每段比读音**多或少一个**字符（多敲、少敲、敲错一个键都是这样），
     * 优先取"正好相等"的切法。整体长度差超过音节数就不认 —— 那已经不是手误，
     * 是别的输入（组合候选、整句解码），硬学只会教错。
     *
     * @return 每段长度；对不齐返回 null
     */
    private static int[] alignLengths(String typed, String[] readings) {
        int syllables = readings.length;
        int diff = typed.length();
        for (String reading : readings) {
            diff -= reading.length();
        }
        if (Math.abs(diff) > syllables) {
            return null;
        }
        int[] lengths = new int[syllables];
        // 先按"正好相等"分，多出来的/不够的份额留给最长的那个音节 ——
        // 手误大多落在长音节上（zhong、chuang），短的（a、e）没什么可错的。
        for (int i = 0; i < syllables; i++) {
            lengths[i] = readings[i].length();
        }
        int extra = diff;
        while (extra > 0) {
            int best = -1;
            for (int i = 0; i < syllables; i++) {
                if (lengths[i] < readings[i].length() + 1
                        && (best < 0 || lengths[i] - readings[i].length()
                            < lengths[best] - readings[best].length())) {
                    best = i;
                }
            }
            if (best < 0) {
                return null;
            }
            lengths[best]++;
            extra--;
        }
        while (extra < 0) {
            int best = -1;
            for (int i = 0; i < syllables; i++) {
                if (lengths[i] > 1 && lengths[i] > readings[i].length() - 1
                        && (best < 0 || lengths[i] - readings[i].length()
                            > lengths[best] - readings[best].length())) {
                    best = i;
                }
            }
            if (best < 0) {
                return null;
            }
            lengths[best]--;
            extra++;
        }
        for (int i = 0; i < syllables; i++) {
            if (lengths[i] <= 0) {
                return null;
            }
        }
        return lengths;
    }

    /**
     * 在线学习用的步长。
     *
     * <p>比老模型的 0.05 小：这里是**字级**更新，一个字在字表里只有一行，
     * 用同样的步长会让刚上屏的字立刻压过所有同音字，打一次就"学了就忘"。
     */
    public static final float LEARN_RATE = 0.02f;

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
        int tries = cleaned.length() <= 10 ? MAX_SPLITS : 1;
        List<Split> segmentations = splits(cleaned, tries);
        if (segmentations.isEmpty()) {
            return new ArrayList<>();
        }

        Map<String, Result> merged = new LinkedHashMap<>();
        for (Split split : segmentations) {
            List<String> typed = split.typed;
            if (typed.isEmpty()) {
                continue;
            }
            int[][] ids = new int[typed.size()][];
            int[][] allowed = new int[typed.size()][];
            for (int i = 0; i < typed.size(); i++) {
                // 喂给模型的是**用户实际敲的字母**（可能带错）：训练时就是这么喂的，
                // 手误是输入的一部分，不是要提前抹平的噪声。
                ids[i] = vocab.charsOf(typed.get(i));
                // 候选字却要按**他想打的那个音节**去取：`woo` 该给「我」这批字。
                // 末尾那一段还没打完时，按"以它开头的所有音节"取。
                boolean partial = split.partialTail && i == split.syllables.size() - 1;
                if (partial || split.isAbbrev(i)) {
                    // 首字母和"末尾还没打完"是同一种取字口径：以这段字母开头的
                    // 所有音节底下的字。差别只在代价怎么算，不在候选空间。
                    allowed[i] = allowedForPrefix(typed.get(i));
                } else {
                    allowed[i] = allowedFor(split.syllables.get(i));
                }
            }
            float[][] raw = model.forward(contextTokens, ids, allowed);

            // 每个位置：模型给的高分字里，读音和敲的音节够接近的那些
            final int count = typed.size();
            List<int[]> charTokens = new ArrayList<>(count);
            List<float[]> charScores = new ArrayList<>(count);
            for (int s = 0; s < count; s++) {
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
            for (int s = 0; s < count; s++) {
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
                float average = sums.get(i) / count;
                // 切分本身的手误要扣分：模型分是"这样切之后每个字像不像话"，
                // 而"这串字母本来该怎么切"是另一件事，不能让带两处手误的切法
                // 仅凭模型分就压过干净的切法。
                float score = average + W_WORD * wordScore(text) - split.penalty;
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

    /**
     * 长句的逐字拼接：一次前向，然后从头往下走，每一位只取模型最看好的那个字。
     *
     * <p>和 {@link #decode} 的差别是**不要一串候选**。整串 beam 会给出几十条
     * "看着都像话"的长句，把它们全摆进候选栏，用户反而更挑不出来；而长句一旦
     * 上屏选错，代价是整段删掉。所以这里只在**每个位置都足够有把握**时继续往下
     * 拼，第一个没把握的位置就断开，只交出一条候选。
     *
     * <p>断开之后 {@link Result#consumed} 记的是已经吃掉的字符数：界面上选中它
     * 上屏，剩下的字母要留在输入框里接着打，不能一起吞掉。
     *
     * @param input         用户敲的字母串（可以带撇号）
     * @param contextTokens 已经上屏的汉字
     * @return 一条拼接结果；连第一个字都没把握时返回 {@code null}
     */
    public Result decodeChain(String input, int[] contextTokens) {
        if (input == null || input.isEmpty()) {
            return null;
        }
        String cleaned = input.replace("'", "").toLowerCase(java.util.Locale.ROOT);
        if (cleaned.isEmpty()) {
            return null;
        }
        List<Split> segmentations = splits(cleaned, 1);
        if (segmentations.isEmpty()) {
            return null;
        }
        Split split = segmentations.get(0);
        int count = split.typed.size();
        if (count == 0) {
            return null;
        }
        int[][] ids = new int[count][];
        int[][] allowed = new int[count][];
        for (int i = 0; i < count; i++) {
            ids[i] = vocab.charsOf(split.typed.get(i));
            boolean partial = split.partialTail && i == count - 1;
            allowed[i] = (partial || split.isAbbrev(i))
                    ? allowedForPrefix(split.typed.get(i))
                    : allowedFor(split.syllables.get(i));
        }
        float[][] raw = model.forward(contextTokens, ids, allowed);

        StringBuilder text = new StringBuilder();
        float sum = 0f;
        int used = 0;
        int consumed = 0;
        for (int s = 0; s < count; s++) {
            float[] row = raw[s];
            if (row == null || row.length == 0) {
                break;
            }
            int best = 0;
            for (int i = 1; i < row.length; i++) {
                if (row[i] > row[best]) {
                    best = i;
                }
            }
            // softmax 只在这一位允许的字里做：模型输出的就是这批字上的 logits，
            // 直接 exp(best) / Σexp 才是"这个位置有把握到什么程度"。
            double sumExp = 0.0;
            for (float value : row) {
                sumExp += Math.exp(value - row[best]);
            }
            float probability = (float) (1.0 / sumExp);
            String character = vocab.tokenOf(allowed[s][best]);
            // 概率不够，或者这一位给不出单个汉字（标点、占位符），就断在前一个字。
            if (probability < CHAIN_MIN_PROB || character == null || character.length() != 1) {
                break;
            }
            text.append(character);
            sum += row[best];
            used++;
            consumed += split.typed.get(s).length();
        }
        if (used == 0) {
            return null;
        }
        return new Result(text.toString(), sum / used, sum, consumed);
    }

    /** 诊断用：拿到某个音节允许的字 token。 */
    int[] allowedForTest(String syllable) {
        return allowedFor(syllable);
    }

    /** 这个音节允许出现哪些字：读音和它差不超过一个字母的那些。 */
    /**
     * 一种切法：用户敲的那段字母，以及**他本来想打什么**。
     *
     * <p>两个都要留着。喂模型要用敲的（手误是输入的一部分），取候选字要用
     * 想打的（`woo` 要落到「我」上，不能按字母 o 去找字）。
     */
    static final class Split {
        final List<String> typed;
        final List<String> syllables;
        /** 手误处数与音节数折算出来的代价，越低越好。 */
        final float penalty;
        /**
         * 最后一个音节**没打完**（`mingtianw` 的那个 w）。
         *
         * <p>这种输入不该没有候选：用户打字是逐个字母来的，每敲一下都该看到
         * "整句可能是什么"。老的字格解码器有这条路，换成拼音模型之后漏了，
         * 实测打 `mingtianw` 只出半截单字，一个整句预测都没有。
         */
        final boolean partialTail;

        /** 每一位是不是只有首字母。和 typed / syllables 对齐，可能为 null。 */
        final boolean[] abbrev;

        Split(List<String> typed, List<String> syllables, float penalty) {
            this(typed, syllables, penalty, false, null);
        }

        Split(List<String> typed, List<String> syllables, float penalty,
              boolean partialTail) {
            this(typed, syllables, penalty, partialTail, null);
        }

        Split(List<String> typed, List<String> syllables, float penalty,
              boolean partialTail, boolean[] abbrev) {
            this.typed = typed;
            this.syllables = syllables;
            this.penalty = penalty;
            this.partialTail = partialTail;
            this.abbrev = abbrev;
        }

        /** 第 i 位是不是只打了首字母。 */
        boolean isAbbrev(int i) {
            return abbrev != null && i < abbrev.length && abbrev[i];
        }
    }

    /** 在 DFS 里累积的一条切法。 */
    private static final class Walk {
        final List<String> typed = new ArrayList<>();
        final List<String> syllables = new ArrayList<>();
        /**
         * 每一位是不是「只有首字母」。和 {@link #syllables} 一一对齐。
         *
         * <p>必须单独标出来，不能靠"syllables 里那段不是合法音节"去推断：
         * 末尾没打完的半截音节（{@code mingtianw} 的 w）同样不是合法音节，
         * 但它要按"以 w 开头的所有音节"取字，和首字母是两条不同的路。
         */
        final List<Boolean> abbrev = new ArrayList<>();
        int abbrevs;
        int typos;
        boolean partialTail;
    }

    /**
     * 切分输入串，**允许一个音节带一处手误**。
     *
     * <p>为什么必须容错切分：`woomen` 在纯合法音节表下是能切开的 ——
     * wo + o + men，"o" 本身是个合法音节。切得开不代表切得对，模型照着
     * 三个音节解，出来就是「我我们」。同理 `keeyi` 会被切成 ke+e+yi。
     * 所以切分要给"多一个字母 / 少一个字母 / 敲错一个相邻键"留出路。
     *
     * <p>也不能一有手误就优先：`xian` 既能是 xian 也能是 xi+an，都是零手误，
     * 那是真的歧义，要靠上下文定。所以按"手误数 + 音节数"排序，取前几种
     * 交给模型去比，模型分再减去这里的代价。
     */
    List<Split> splits(String cleaned, int limit) {
        int n = cleaned.length();
        // 按位置做动态规划，每个位置只留最省的几条。
        //
        // 这里踩过一个坑：最早写的是深度优先、长度从小到大试，结果长度 1 的
        // 垃圾切法先把"最多收 64 条"的预算占满（`jintian...` 会先攒出
        // ji+n+tian+... 这类），真正的干净切法根本轮不到生成。
        // DP 不会有这个问题：每步都从"到目前最省"的那几条继续。
        int keepPerPos = 8;
        List<List<Walk>> states = new ArrayList<>(n + 1);
        for (int i = 0; i <= n; i++) {
            states.add(new ArrayList<>());
        }
        Walk start = new Walk();
        states.get(0).add(start);

        for (int pos = 0; pos < n; pos++) {
            List<Walk> here = states.get(pos);
            if (here.isEmpty()) {
                continue;
            }
            int maxLen = Math.min(MAX_SEGMENT, n - pos);
            for (Walk walk : here) {
                if (walk.typed.size() >= MAX_SYLLABLES) {
                    continue;
                }
                for (int len = 1; len <= maxLen; len++) {
                    String segment = cleaned.substring(pos, pos + len);
                    String syllable = segment;
                    int typos = 0;
                    if (!PinyinSyllables.isValid(segment)) {
                        // **首字母（简拼）优先于手误修复。**
                        //
                        // `m` 不是合法音节，以前一律走"少打一个字母"这条路修成
                        // `ma`，于是可预测的字被锁死在 ma 那一批里 —— 打 `mt`
                        // 只会出「米特」，打 `jtwcsm` 连切法都凑不出来（每个
                        // 单字母都记一处手误，超过 MAX_TYPOS 就被砍掉）。
                        // 拇指打字打首字母是常态，所以非末尾的单字母段先按
                        // 首字母处理：不记手误，取"以它开头的所有音节"的字。
                        //
                        // 末尾那个单字母不在这里管：它走下面的"还没打完"，
                        // 取字的口径一样，少算一次前向。
                        if (len == 1 && pos + len < n) {
                            Walk abbrev = copyOf(walk);
                            abbrev.abbrevs = walk.abbrevs + 1;
                            abbrev.typed.add(segment);
                            abbrev.syllables.add(segment);
                            abbrev.abbrev.add(true);
                            List<Walk> abucket = states.get(pos + len);
                            abucket.add(abbrev);
                            abucket.sort((a, b) -> Float.compare(penaltyOf(a), penaltyOf(b)));
                            while (abucket.size() > keepPerPos) {
                                abucket.remove(abucket.size() - 1);
                            }
                        }
                        // **末尾优先按"还没打完"处理。** 先试容错会被它抢先：
                        // `mingtianw` 里的 `tianw` 会被当成"少打一个字母"修回
                        // `tian`，于是最后那个 w 凭空消失，整句预测也就没了。
                        // 半截音节是"正在打字"的正常状态，不是手误，所以它优先。
                        if (pos + len == n && hasReadingPrefix(segment)) {
                            Walk partial = copyOf(walk);
                            partial.partialTail = true;
                            partial.typed.add(segment);
                            partial.syllables.add(segment);
                            partial.abbrev.add(false);
                            List<Walk> pbucket = states.get(n);
                            pbucket.add(partial);
                            pbucket.sort((a, b) -> Float.compare(penaltyOf(a), penaltyOf(b)));
                            while (pbucket.size() > keepPerPos) {
                                pbucket.remove(pbucket.size() - 1);
                            }
                        }
                        if (walk.typos >= MAX_TYPOS) {
                            continue;
                        }
                        syllable = oneDeletionToSyllable(segment);
                        if (syllable == null) {
                            syllable = oneInsertionToSyllable(segment);
                        }
                        if (syllable == null) {
                            syllable = oneNeighborToSyllable(segment);
                        }
                        if (syllable == null) {
                            // 最后一个音节还没打完（`mingtianw` 的 w）：按"以它开头
                            // 的所有音节"取字，给出一条整句预测。不按手误罚 ——
                            // 它不是打错，是还没打完。
                            if (pos + len == n && hasReadingPrefix(segment)) {
                                syllable = segment;
                                Walk partial = copyOf(walk);
                                partial.partialTail = true;
                                partial.typed.add(segment);
                                partial.syllables.add(syllable);
                                partial.abbrev.add(false);
                                List<Walk> pbucket = states.get(n);
                                pbucket.add(partial);
                                pbucket.sort((a, b) -> Float.compare(penaltyOf(a), penaltyOf(b)));
                                while (pbucket.size() > keepPerPos) {
                                    pbucket.remove(pbucket.size() - 1);
                                }
                            }
                            continue;
                        }
                        typos = 1;
                    }
                    Walk next = copyOf(walk);
                    next.typos = walk.typos + typos;
                    next.typed.add(segment);
                    next.syllables.add(syllable);
                    next.abbrev.add(false);
                    List<Walk> bucket = states.get(pos + len);
                    bucket.add(next);
                    bucket.sort((a, b) -> Float.compare(penaltyOf(a), penaltyOf(b)));
                    while (bucket.size() > keepPerPos) {
                        bucket.remove(bucket.size() - 1);
                    }
                }
            }
        }

        List<Walk> complete = new ArrayList<>(states.get(n));
        complete.sort((a, b) -> Float.compare(penaltyOf(a), penaltyOf(b)));
        List<Split> out = new ArrayList<>(complete.size());
        if (complete.isEmpty()) {
            return out;
        }
        // 只保留代价和最省那条**接近**的切法。
        //
        // 每种切法要跑一次完整前向（长句一次 50 ms），全跑一遍手机上就是几百
        // 毫秒。实测多出来的那些切法代价都差 2 以上，模型分翻不了盘 —— 留 1.5
        // 的余量刚好够"少一个音节但多一处手误"这种真正会打平的情况。
        float best = penaltyOf(complete.get(0));
        for (Walk walk : complete) {
            float penalty = penaltyOf(walk);
            if (penalty > best + 1.5f) {
                break;
            }
            boolean[] marks = new boolean[walk.abbrev.size()];
            for (int k = 0; k < marks.length; k++) {
                marks[k] = walk.abbrev.get(k);
            }
            out.add(new Split(new ArrayList<>(walk.typed), new ArrayList<>(walk.syllables),
                    penalty, walk.partialTail, marks));
            if (out.size() >= limit) {
                break;
            }
        }
        return out;
    }

    /**
     * 一条切法的总代价：手误越多越贵，音节越多也越贵（见 COST_TYPO 的说明），
     * 能拼出词库里的词就便宜一点。
     *
     * <p>最后那一项是必需的：`fangan` 既能切 `fang+an`（方案），也能切
     * `fan+gan`（反感），两种都是零手误、都是两个音节，纯按手误和音节数
     * 分不出高低。实测按原来的口径，长输入只试一种切法，挑中的是 `fan+gan`，
     * 于是「这个方案我觉得不行」永远出不来，出来的是「这个反感我觉得不行」。
     * 用"相邻两个音节在词库里成不成词"来分：`fang'an` 命中「方案」，
     * `fan'gan` 命中「反感」—— 两个都成词，那就再看词频（见 hitWeight）。
     */
    private float penaltyOf(Walk walk) {
        float cost = walk.typos * COST_TYPO + walk.syllables.size() * COST_SYLLABLE
                + walk.abbrevs * COST_ABBREV;
        return cost - wordHitBonus(walk.syllables) * COST_WORD_HIT;
    }

    /**
     * 这条切法里相邻音节成词的程度：命中几个词、有多常见。
     *
     * <p>返回 0~1 的比例，不随长度膨胀 —— 一旦会随长度增长，"音节更多"
     * 的切法就会占便宜，那是另一个已经踩过的坑。
     */
    private float wordHitBonus(List<String> syllables) {
        if (syllables.size() < 2) {
            return 0f;
        }
        int hits = 0;
        float best = 0f;
        for (int i = 0; i + 1 < syllables.size(); i++) {
            String key = syllables.get(i) + "'" + syllables.get(i + 1);
            List<PinyinDict.Entry> word = dict.exact(key);
            if (word.isEmpty()) {
                continue;
            }
            hits++;
            // 同一串拼音下按词频降序，第一条就是最常见的那个词
            if (word.get(0).freq > best) {
                best = word.get(0).freq;
            }
        }
        if (hits == 0) {
            return 0f;
        }
        float ratio = (float) hits / (syllables.size() - 1);
        float common = (float) (Math.log(1 + best) / Math.log(1 + 200000));
        return ratio * (0.5f + 0.5f * Math.min(1f, common));
    }

    private static final int MAX_SEGMENT = 6;

    private static void push(Walk walk, String typed, String syllable, int typos) {
        walk.typed.add(typed);
        walk.syllables.add(syllable);
        walk.typos += typos;
    }

    /** 退回一步。手误数要按**压进去时的那一档**还回去，不能靠比较字符串猜。 */
    private static void pop(Walk walk, int typos) {
        walk.typed.remove(walk.typed.size() - 1);
        walk.syllables.remove(walk.syllables.size() - 1);
        walk.typos -= typos;
    }

    private static Walk copyOf(Walk walk) {
        Walk copy = new Walk();
        copy.typed.addAll(walk.typed);
        copy.syllables.addAll(walk.syllables);
        copy.abbrev.addAll(walk.abbrev);
        copy.abbrevs = walk.abbrevs;
        copy.typos = walk.typos;
        copy.partialTail = walk.partialTail;
        return copy;
    }

    /** 去掉一个字母之后是不是合法音节；返回那个音节。 */
    private static String oneDeletionToSyllable(String segment) {
        if (segment.length() < 2) {
            return null;
        }
        for (int k = 0; k < segment.length(); k++) {
            String candidate = segment.substring(0, k) + segment.substring(k + 1);
            if (PinyinSyllables.isValid(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    /** 补一个字母之后是不是合法音节。只试合法声母打头的补法，省一半时间。 */
    private static String oneInsertionToSyllable(String segment) {
        if (segment.length() > MAX_SEGMENT) {
            return null;
        }
        for (int k = 0; k <= segment.length(); k++) {
            for (int c = 'a'; c <= 'z'; c++) {
                String candidate = segment.substring(0, k) + (char) c + segment.substring(k);
                if (PinyinSyllables.isValid(candidate)) {
                    return candidate;
                }
            }
        }
        return null;
    }

    /** 把一位换成键盘上相邻的键之后是不是合法音节。 */
    private static String oneNeighborToSyllable(String segment) {
        if (segment.length() < 2) {
            return null;
        }
        for (int k = 0; k < segment.length(); k++) {
            String neighbors = QwertyNeighbors.of(segment.charAt(k));
            for (int i = 0; i < neighbors.length(); i++) {
                String candidate = segment.substring(0, k) + neighbors.charAt(i)
                        + segment.substring(k + 1);
                if (PinyinSyllables.isValid(candidate)) {
                    return candidate;
                }
            }
        }
        return null;
    }

    /** 有没有哪个音节的拼写以 {@code prefix} 开头（判断末尾是不是"还没打完"）。 */
    private boolean hasReadingPrefix(String prefix) {
        if (prefix == null || prefix.isEmpty()) {
            return false;
        }
        for (String reading : allReadings) {
            if (reading.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** 以这个前缀开头的所有音节底下的字。用在"末尾还没打完"那一段。 */
    private int[] allowedForPrefix(String prefix) {
        int[] cached = prefixCache.get(prefix);
        if (cached != null) {
            return cached;
        }
        java.util.LinkedHashSet<Integer> set = new java.util.LinkedHashSet<>();
        for (String reading : allReadings) {
            if (!reading.startsWith(prefix)) {
                continue;
            }
            List<Integer> list = tokensByReading.get(reading);
            if (list != null) {
                set.addAll(list);
            }
        }
        int[] out = new int[set.size()];
        int at = 0;
        for (int token : set) {
            out[at++] = token;
        }
        prefixCache.put(prefix, out);
        return out;
    }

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
