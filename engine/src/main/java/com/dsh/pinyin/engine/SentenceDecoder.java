package com.dsh.pinyin.engine;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 字格解码器：把一串拼音解成"每个位置最可能是什么字"。
 *
 * 它在做什么
 * ----------
 * 输入是用户敲的字母串，输出是一条条候选。整个过程分两步：
 *
 *   1. **切位置。** 从字符位置 i 出发，可以消费一段 [i, j) 当成一个音节的输入。
 *      这一段可能是一个完整音节（`zhong`），也可能只是半个（`zho`）甚至一个
 *      声母（`z`）。有多少种切法就有多少种对输入的解释 —— `xian` 既可以是
 *      `xian`，也可以是 `xi` + `an`。
 *   2. **每位选字。** 每一段对应一批候选字（{@link PinyinDict#charactersFor}），
 *      模型按上文给这批字打分，走出一条最优的字序列。
 *
 * 这就是"模型逐位选字"落地的地方。模型不认识拼音，它只回答"读了这几个字之后，
 * 下一个字最可能是谁"；"这个位置只可能是这些字"是解码器用拼音约束住的。
 * 两者合起来才是"根据前面的内容，从拼音可能出现的字里选出最可能的"。
 *
 * 为什么切分和选字要一起算
 * ------------------------
 * 分开算会错。`xian` 这个词，走 `xi`+`an` 得到「西安」，走 `xian` 得到「先」——
 * 哪条对取决于**上下文**（前面说了什么），不取决于拼音本身。所以只能把两种
 * 切法都铺开，让模型在完整路径上比高低。
 *
 * 半截拼音怎么办
 * --------------
 * 不需要特殊处理。`zho` 不是完整音节，但它是 zhong/zhou 的头，{@code charactersFor}
 * 照样给出这批音节底下的全部字，只是匹配质量打折。**"打全了"和"没打全"是同一件
 * 事的两个程度，不是两套流程** —— 上一版把它们做成两条路（整词匹配 + 半截候选），
 * 于是"一部分音节拼全、一部分只打首字母"这种最常见的打法反而谁都不管。
 *
 * 词频放在哪
 * ----------
 * 模型分是"在候选集合里的相对概率"，它懂搭配但不懂"这个词有多常用"。所以
 * 解码时另外加两项：字本身的词频，以及**成词加成** —— 一条路径的字如果正好
 * 拼成词库里的词，就按那个词的词频加分。没有这一项，打 `nihao` 很容易出
 * 「你号」：「你」「号」两个字都常见，而模型对"你好"这个词没有直接的记忆。
 */
public final class SentenceDecoder {

    /** 一条解码出来的候选。 */
    public static final class Candidate {
        /** 候选的文字。 */
        public final String text;
        /** 吃掉了输入串的前多少个字符。 */
        public final int consumed;
        public final float score;
        /** 是不是把整串输入都吃完了。 */
        public final boolean complete;
        /** 构成它的每一段都是完整音节（不是首字母、不是半截拼音）。 */
        public final boolean fullPinyin;

        Candidate(String text, int consumed, float score, boolean complete, boolean fullPinyin) {
            this.text = text;
            this.consumed = consumed;
            this.score = score;
            this.complete = complete;
            this.fullPinyin = fullPinyin;
        }

        @Override
        public String toString() {
            return complete ? text : text + "▸" + consumed;
        }
    }

    /** 最长音节是 zhuang / chuang，六个字母。 */
    private static final int MAX_SEGMENT = 6;

    /**
     * 每个位置保留几条路径。
     *
     * 给 8 是权衡的结果。中文里真正需要分叉的地方不多（`xian` 这种切分歧义
     * 每个词也就一两个），但**每个位置上的候选字**是几十个，而候选栏里那些
     * 逐字可选的单字就是从各层路径里来的 —— 给得太小，位置靠后的低频字
     * （「落霞与孤鹜齐飞」的「鹜」）就轮不到。每多一条路径，下一个位置就要
     * 多算一遍隐层，那是解码里最贵的一步，所以也不能放开给。
     */
    private static final int BEAM = 8;

    /**
     * 模型分的权重。归一化之后是候选集合内的对数概率，范围大致 [-log(候选数), 0]。
     *
     * 做成可调的，是为了评估排序质量时能把它调成 0 —— 那就是"没有模型、纯词频"
     * 的基线。真正的手感靠对比这两条曲线来定，不靠拍脑袋。
     */
    private float modelWeight = DEFAULT_MODEL_WEIGHT;

    /** 模型分的默认权重。 */
    public static final float DEFAULT_MODEL_WEIGHT = 1.0f;
    /**
     * 字频的权重。
     *
     * 给得比模型低是有原因的：字频能提供的信息，模型读过语料之后本来就学到了
     * （「的」「是」在语料里到处都是）。再按原始词频加一遍等于把同一个信号算两次，
     * 会把模型真正想说的东西压下去。这一项在这里是**保底**用的 —— 模型没加载
     * 成功时（降级成纯词频），它就是唯一依据。
     */
    private static final float W_FREQ = 0.5f;
    /**
     * 成词加成的权重。
     *
     * 逐段打分看不见"这个字和前面几个字连起来是不是词"，这一项补的就是它：
     * 打 `nihao` 时「你好」的「好」和「你要」的「要」字频差不了多少，但前者的
     * **词**频是后者的成千上万倍。少了这一项，beam 会一路挑字频最高的字走，
     * 于是「你要」压过「你好」。
     */
    /**
     * 词频的归一化基准。
     *
     * 词频项算成 `log(1+freq) - FREQ_NORM`，于是它和模型分一样是**对数概率**（≤ 0）。
     * 这一点是解码能不能成立的关键：只要有一项是正的，路径分数就会随长度膨胀，
     * "能拼出更多词"的垃圾路径就会盖过正确答案 —— 实测把成词加成从 0 加到 5，
     * `jintian` 的解从「今天／进天」退化成「给你听爱你」这种字堆，`zhongguo`
     * 从「中国」退化成「之后能够国区」。
     *
     * 取 14 是因为词库里最高频的单字在五十万次上下（log ≈ 13.1），减掉 14 之后
     * 连它也是负数。
     */
    private static final float FREQ_NORM = 14.0f;

    /** 一个位置上最多取多少条词候选（音节树那一轮的限额）。 */
    private static final int WORD_LIMIT = 60;
    /** 词单元最多吃掉多少个字符：词库里最长的词是六个音节，不会超过这个数。 */
    private static final int MAX_WORD_CHARS = 18;
    /**
     * 英文单元的补偿分。
     *
     * 英文词表的频次和中文词库的词频不是一套口径（一个是英文语料的排名，一个是
     * 中文语料的出现次数），直接摆在一起比是比谁的表大。所以英文那一路先按同样
     * 的公式折成对数概率，这里目前补 0 —— 不多给也不少给，让它凭模型分去争。
     */
    private static final float ENGLISH_UNIT_BONUS = 0f;
    /**
     * "整条路径能被词库覆盖多少"的权重。
     *
     * 这一项补的是成词加成的另一半问题：它**会叠加**。打 `zhongguo` 时，
     * 落下「国」命中「中国」，落下「区」又命中「中国区」，一个词被算了两遍。
     * 所以成词加成改成"新词覆盖旧词时替换"（见 {@link #wordBonusFor}），
     * 而整个解释有多完整，由这一项按覆盖率给分兜底。
     */
    private static float W_COVER = 4.0f;

    /** 覆盖率权重的运行期覆盖，评估用。 */
    public static void setCoverWeight(float weight) {
        W_COVER = Math.max(0f, weight);
    }
    /**
     * 命中**用户自己造的词**时，成词加成给得更重。
     *
     * 用户亲手把这个短语一个字一个字打出来过一次，那是比词频统计硬得多的证据。
     * 给不够会怎样：打 `yidou` 想要刚造的「一抖」，而「一都」的「都」字频高得多，
     * 逐段算下来「一抖」排在第 9、10 名，正好被 beam 剪掉 —— 用户看到的就是
     * "我刚打完的词，回头打拼音还是出不来"。
     */
    private static final float W_USER_WORD = 1.6f;
    /** 只看末尾几个字能不能成词。词库里最长的词是六个字，但回溯四位已经够用。 */
    private static final int WORD_LOOKBACK = 4;

    /** 完整音节的匹配质量。 */
    private static final float QUALITY_FULL = 1.0f;
    /** 半截拼音（声母、或者没拼完的音节）的匹配质量。 */
    private static final float QUALITY_PARTIAL = 0.5f;
    /** 靠容错猜出来的匹配质量，比半截还要低一档。 */
    private static final float QUALITY_FUZZY = 0.45f;

    /**
     * 这一段打错了，猜它本来是什么。
     *
     * 两条规则都对应一个**真实的手指动作**，边界就按这个动作划：
     *
     *   · 多敲了一下 —— 多出来的那个字母必须是**连击**（`kongg` 的 `gg`）。
     *     不限定重复的话，任何字母都能被"删掉"，`nihao` 会被解释成 `ni`+`hao`
     *     之外的一堆东西，候选里全是噪声。
     *   · 敲错了键 —— 只认键盘上真正挨着的键（{@link QwertyNeighbors}）。
     *     隔一个键的误触概率低得多。
     *
     * 而且只接受**修成完整音节**的结果：修成半个音节（声母、前缀）会让一个
     * 字符段的解释数暴涨，"猜出来的半截"是最没用的那种候选。
     *
     * 只返回第一个修复结果，不是全部。容错是补救不是主路 —— 把每一种可能的
     * 错法都铺开，收益远赶不上它带来的噪声和计算量。
     */
    private String repair(String segment) {
        if (segment.length() < 2) {
            return null;
        }
        for (int i = segment.length() - 1; i >= 1; i--) {
            if (segment.charAt(i) == segment.charAt(i - 1)) {
                String variant = segment.substring(0, i) + segment.substring(i + 1);
                if (dict.isFullSyllable(variant)) {
                    return variant;
                }
            }
        }
        for (int i = segment.length() - 1; i >= 0; i--) {
            String neighbors = QwertyNeighbors.of(segment.charAt(i));
            for (int k = 0; k < neighbors.length(); k++) {
                char replacement = neighbors.charAt(k);
                if (replacement == segment.charAt(i)) {
                    continue;
                }
                String variant = segment.substring(0, i) + replacement + segment.substring(i + 1);
                if (dict.isFullSyllable(variant)) {
                    return variant;
                }
            }
        }
        return null;
    }

    private final PinyinDict dict;
    private final Vocabulary vocab;
    private final NeuralRanker ranker;
    /**
     * 用户自己造的词条。它们和内置词条一样参与成词加成 —— 这一条不做，
     * 用户刚一个字一个字打完的短语，回头打首字母时在字格里拿不到任何加成，
     * 就还是出不来，而那正是这本用户词库存在的全部意义。
     */
    private UserDictionary userDict;

    /** 分段结果的缓存。同一个输入串在一次输入里会被解好几遍（每次刷新界面）。 */
    private String cacheKey;
    private List<Candidate> cache = Collections.emptyList();

    /**
     * 诊断用：一次解码里看了多少条路径、真正算了多少次分数、有多少次被缓存挡下。
     *
     * 默认关着。它存在的理由是这个类的搜索成本有个看不见的乘数 —— "路径数 ×
     * 候选 token 数"，而路径之间大量共享历史，共享多少只有量了才知道。
     */
    static boolean debugTiming;
    static long debugPathVisits;
    static long debugScoreCalls;
    static long debugScoreNanos;
    static long debugScoreHits;

    /**
     * 音节树：**词单元**的来源。
     *
     * 解码的搜索单元不只是单字，还有词库里的词 —— 这是"打 `jintian` 出「今天」
     * 而不是「金提案」"的关键。单字路径拿不到词的词频优势，纯靠模型分和字频，
     * 「金」+「提」+「案」三个高频字会盖过「今天」这一个词。
     *
     * 词单元走音节树而不是 `dict.exact`，是因为它还要支持半全拼混合：
     * 用户打的 `zgs` 要能命中词条「这个是」（拼音 zhe'ge'shi）。
     */
    private final PinyinTrie trie;

    /**
     * 英文词表。句中认英文词要靠它（见 {@link EnglishDictionary#longestAt}）；
     * 传 null 就只解中文。
     */
    private final EnglishDictionary english;

    public SentenceDecoder(PinyinDict dict, Vocabulary vocab, NeuralRanker ranker,
                           PinyinTrie trie, EnglishDictionary english) {
        this.dict = dict;
        this.vocab = vocab;
        this.ranker = ranker;
        this.trie = trie;
        this.english = english;
    }

    /**
     * 解码，最多返回 limit 条候选。
     *
     * @param seed 这次输入之前的上下文（上一个上屏的词的 token），可以为 null。
     *             它是**跨输入串**的：用户刚打完「今天」，现在敲 `tianqi`，
     *             模型该看得见前面那个「今天」。
     */
    public List<Candidate> decode(String input, int[] seed, int limit) {
        if (input == null || input.isEmpty() || limit <= 0) {
            return Collections.emptyList();
        }
        String key = input + '\u0001' + limit + '\u0001' + Arrays.hashCode(seed);
        if (key.equals(cacheKey)) {
            return cache;
        }
        List<Candidate> result = run(input.toLowerCase(Locale.ROOT), seed, limit);
        cacheKey = key;
        cache = result;
        return result;
    }

    /** 上下文变了（上屏了新词），缓存作废。 */
    public void invalidate() {
        cacheKey = null;
        cache = Collections.emptyList();
    }

    /** 调模型分的权重。评估时调成 0 就能看出"没有模型"的基线长什么样。 */
    public void setModelWeight(float weight) {
        this.modelWeight = Math.max(0f, weight);
        invalidate();
    }

    public float modelWeight() {
        return modelWeight;
    }

    /** 接上用户词库。它变了之后要调 {@link #invalidate()}。 */
    public void setUserDictionary(UserDictionary userDict) {
        this.userDict = userDict;
        invalidate();
    }

    /**
     * 一条路径：已经选出来的字、吃了多少输入、以及最近几个字（模型要用）。
     *
     * 整串文本**不在扩展的时候拼**，只记"这一段接了什么"、指回父路径，要用的
     * 时候才拼（{@link #text()}）。一个位置上每扩展一次就是一条新路径，而 beam
     * 只留得下 8 条 —— 八音节的输入会造出几万条路径，其中 99% 连分数都没人看就
     * 被砍掉了。原来每造一条都拼一次整串（路径越长拼得越贵），这些拼接全是白做的。
     */
    private static final class Path {
        /** 父路径；根路径为 null。 */
        private final Path parent;
        /** 本段接上去的文本（一个字、一个词，或者空）。 */
        private final String segment;
        /** 惰性拼好之后缓存下来。 */
        private String text;
        final float score;
        final int[] history;
        final int historySize;
        final boolean allFull;
        /**
         * 当前"正踩着的那个词"的起点（字符下标），没有就是 -1。
         * 下一个字如果又形成一个词、而且起点不比这个晚，说明新词包住了旧词，
         * 那次加成要**替换**掉而不是叠加。
         */
        final int activeStart;
        /** 上面那个词已经加过多少分。 */
        final float activeBonus;

        Path(Path parent, String segment, float score, int[] history, int historySize,
             boolean allFull, int activeStart, float activeBonus) {
            this.parent = parent;
            this.segment = segment;
            this.score = score;
            this.history = history;
            this.historySize = historySize;
            this.allFull = allFull;
            this.activeStart = activeStart;
            this.activeBonus = activeBonus;
        }

        /** 整串已经选出来的字。 */
        String text() {
            if (text == null) {
                text = parent == null ? segment : parent.text() + segment;
            }
            return text;
        }

        static Path empty() {
            return new Path(null, "", 0f, new int[ModelConfig.WINDOW], 0, true, -1, 0f);
        }

        /** 带上"这次输入之前说过的话"作为起手上下文。 */
        static Path seeded(int[] seed) {
            Path path = empty();
            if (seed != null) {
                for (int token : seed) {
                    path = path.append("", token, 0f, true, -1, 0f);
                }
            }
            return path;
        }

        Path append(String ch, int tokenId, float add, boolean full,
                    int wordStart, float wordBonus) {
            int[] next = new int[ModelConfig.WINDOW];
            int size = historySize;
            if (size < ModelConfig.WINDOW) {
                System.arraycopy(history, 0, next, 0, size);
                next[size] = tokenId;
                size++;
            } else {
                // 窗口满了：整体左移一格，丢掉最老的那个
                System.arraycopy(history, 1, next, 0, ModelConfig.WINDOW - 1);
                next[ModelConfig.WINDOW - 1] = tokenId;
            }
            int start = wordStart >= 0 ? wordStart : activeStart;
            float bonus = wordStart >= 0 ? wordBonus : activeBonus;
            return new Path(this, ch, score + add, next, size, allFull && full, start, bonus);
        }

        /**
         * 接上一个**单元**（一个字或者一个词）。
         *
         * 一个词是多个 token，得逐个推进窗口；这是"词作为搜索单元"落地的地方。
         */
        Path append(String text, int[] tokens, float add, boolean full) {
            int[] next = new int[ModelConfig.WINDOW];
            int size = historySize;
            System.arraycopy(history, 0, next, 0, size);
            for (int token : tokens) {
                if (size < ModelConfig.WINDOW) {
                    next[size++] = token;
                } else {
                    System.arraycopy(next, 1, next, 0, ModelConfig.WINDOW - 1);
                    next[ModelConfig.WINDOW - 1] = token;
                }
            }
            return new Path(this, text, score + add, next, size, allFull && full,
                    activeStart, activeBonus);
        }
    }

    private List<Candidate> run(String s, int[] seed, int limit) {
        int n = s.length();
        List<List<Path>> beams = new ArrayList<>(n + 1);
        // 每个位置上"以某个字结尾"的最佳分数 —— 候选栏里的单字就是从这儿来的
        List<Map<String, float[]>> charPool = new ArrayList<>(n + 1);
        for (int i = 0; i <= n; i++) {
            beams.add(new ArrayList<>());
            charPool.add(new LinkedHashMap<>());
        }
        beams.get(0).add(Path.seeded(seed));

        // 同一个位置上，beam 里那几条路径经常共享同一段历史（它们本来就是从
        // 共同的前缀扩出来的），隐层只依赖历史，算过就别再算。
        //
        // 这是长输入卡顿的大头：一次八音节输入要算 169 次隐层，其中只有 102 段
        // 历史是不同的（见 engine/build/decoder-profile-report.txt），而每次隐层
        // 是 448×1152 的矩阵乘、占了整个解码七成的时间。
        Map<HistoryKey, NeuralRanker.Context> contextCache = new HashMap<>();
        HistoryKey probe = new HistoryKey();

        for (int pos = 0; pos < n; pos++) {
            List<Path> from = beams.get(pos);
            if (from.isEmpty()) {
                continue;
            }
            // 撇号是硬分隔符：它自己不成字，跳过它但不许跨过它去拼音节
            if (s.charAt(pos) == '\'') {
                for (Path base : from) {
                    beams.get(pos + 1).add(base);
                }
                continue;
            }

            // 这个位置上所有可能的解释：单字、词、以及各自吃掉多少输入。
            List<Unit> units = collectUnits(s, pos, n);
            if (units.isEmpty()) {
                continue;
            }
            int[] candidateTokens = distinctTokens(units);

            // 每条路径算一次隐层，再在这批候选 token 上做一次 log-softmax。
            //
            // **归一化必须在同一个集合里做，字和词才能比。** 打 `jintian` 时
            // 「今天」（一个词）和「金」（一个字）是同一个位置上的两种解释，
            // 分开归一化就变成两把尺子。合在一起之后，「今天」凭词频直接胜出。
            //
            // **打分也要缓存，而且比前向更值钱。** 隐层只依赖历史，打分只在
            // "这个位置上能填哪些 token"这个集合上做 —— 而同一个位置上的候选集合
            // 是同一份（candidateTokens），所以两条路径只要历史相同，拿到的
            // 对数概率就一模一样。一次打分是"候选 token 数 × 448"次点积，比一次
            // 前向（448 × 1152）便宜，但前向只算一次就能复用整批候选，打分是每条
            // 路径各来一遍 —— 长输入里它反而占得更多。
            //
            // 缓存按位置分开：candidateTokens 换了位置就变，跨位置复用是错的。
            Map<HistoryKey, float[]> scoreCache = new HashMap<>();
            int deepest = pos + 1;
            for (int b = 0; b < from.size(); b++) {
                Path path = from.get(b);
                int[] history = recent(path);
                HistoryKey key = probe.with(history);
                NeuralRanker.Context ctx = contextCache.get(key);
                if (ctx == null) {
                    ctx = ranker.context(history);
                    contextCache.put(new HistoryKey(history), ctx);
                }
                if (debugTiming) {
                    debugPathVisits++;
                }
                float[] logProb = scoreCache.get(key);
                if (logProb != null) {
                    if (debugTiming) {
                        debugScoreHits++;
                    }
                } else {
                    // 这份数组会留在缓存里被后面的路径共享，所以它必须是自己的一份，
                    // 不能是"每次算完就覆写"的复用缓冲。
                    logProb = new float[ranker.tokenCount()];
                    long scoreStarted = debugTiming ? System.nanoTime() : 0L;
                    scoreCandidates(ctx, candidateTokens, logProb);
                    if (debugTiming) {
                        debugScoreCalls++;
                        debugScoreNanos += System.nanoTime() - scoreStarted;
                    }
                    scoreCache.put(new HistoryKey(history), logProb);
                }
                Path base = path;
                for (Unit unit : units) {
                    float add = modelWeight * unit.meanLogProb(logProb) + unit.baseScore;
                    Path next = base.append(unit.text, unit.tokens, add, unit.full);
                    beams.get(pos + unit.chars).add(next);
                    if (!unit.word) {
                        recordChar(charPool.get(pos + unit.chars), unit, next.score);
                    }
                    if (unit.chars > deepest) {
                        deepest = unit.chars;
                    }
                }
            }
            // 单元能吃到往后好几层，写入过的层都要剪一遍，不能只剪 pos+1
            for (int j = pos + 1; j <= Math.min(n, pos + deepest); j++) {
                shrink(beams.get(j));
            }
        }

        return collect(s, beams, charPool, limit);
    }

    /**
     * 收集这个位置上**所有可能的解释**：单字和词。
     *
     * 单字按 (pos, j) 段展开 —— 每个 j 是一种"这一段读成什么音节"的假设，
     * 半截拼音、容错都在这里落地。词走音节树，顺带解决半全拼混合
     * （`zgs` → 「这个是」）。
     *
     * 每个单元自带 baseScore（词频 + 匹配质量），解码时只再叠加模型分。
     */
    private List<Unit> collectUnits(String s, int pos, int n) {
        List<Unit> units = new ArrayList<>();
        int maxJ = Math.min(n, pos + MAX_SEGMENT);
        for (int j = pos + 1; j <= maxJ; j++) {
            String segment = s.substring(pos, j);
            if (segment.indexOf('\'') >= 0) {
                break;
            }
            boolean full = dict.isFullSyllable(segment);
            List<PinyinDict.Entry> candidates = dict.charactersFor(segment);
            if (!candidates.isEmpty()) {
                float quality = full ? QUALITY_FULL : QUALITY_PARTIAL;
                for (PinyinDict.Entry entry : candidates) {
                    units.add(charUnit(entry, j - pos, quality, full));
                }
            } else {
                // 这一段按原样谁都对不上，试试是不是手滑：多敲了一下、或者敲错了键。
                String repaired = repair(segment);
                if (repaired != null) {
                    List<PinyinDict.Entry> fixed = dict.charactersFor(repaired);
                    if (!fixed.isEmpty()) {
                        boolean fixedFull = dict.isFullSyllable(repaired);
                        float quality = (fixedFull ? QUALITY_FULL : QUALITY_PARTIAL)
                                * QUALITY_FUZZY;
                        for (PinyinDict.Entry entry : fixed) {
                            // 容错路径：惩罚按吃掉的字符数加倍
                            units.add(charUnit(entry, j - pos, quality, fixedFull, j - pos));
                        }
                    }
                }
            }
            // 少打一个字母：这一段本身就是个完整音节，但用户想打的可能是以它
            // 为前缀的更长音节 —— `yinhan` 里的 `han` 打全了是 han，可他要的是
            // `hang`（「银行」的行）。只在段已经是完整音节时才走这一路：段还没
            // 打全的时候，前缀表本来就把更长音节的字都算进去了，再走一遍是重复。
            if (full) {
                List<PinyinDict.Entry> longer = dict.charactersForLongerSyllable(segment);
                if (!longer.isEmpty()) {
                    float quality = QUALITY_PARTIAL * QUALITY_FUZZY;
                    for (PinyinDict.Entry entry : longer) {
                        // "少打一个字母"也是容错，同样按字符数加倍
                        units.add(charUnit(entry, j - pos, quality, false, j - pos));
                    }
                }
            }
        }

        // 词单元。音节树给出的 consumed 是**字符数**，对半全拼混合的输入
        // （`zgs`、`zhegs`、`zges`）都成立。
        if (trie != null && pos < n) {
            for (PinyinTrie.Match match : trie.match(s.substring(pos), WORD_LIMIT, 0)) {
                if (match.word == null || match.word.length() < 2) {
                    continue;   // 单字已经在上面那一轮里了
                }
                int chars = match.consumed;
                if (chars <= 0 || pos + chars > n || chars > MAX_WORD_CHARS) {
                    continue;
                }
                units.add(wordUnit(match, chars));
            }
        }

        // 英文单元：句中认出一个英文词。
        //
        // 中英混排（「我用python写程序」）靠的就是这一条。拼音的音节切分对
        // `python` 无能为力（`py` 不是普通话音节），所以它只能作为**一个独立
        // 单元**进来，不能指望音节表拼出它。
        //
        // 之所以放在解码器里、而不是像原来那样在池子外面另加一批候选：那样
        // 英文只能整串命中（输入开头就是英文词），句中出现的 `python` 永远
        // 认不出来 —— 实测打 `woyongpythonxiechengxu` 出的是「我要区那个仆他…」。
        if (english != null && pos < n) {
            EnglishDictionary.Entry hit = english.longestAt(s, pos);
            if (hit != null && hit.word.length() >= 2) {
                String lower = hit.word.toLowerCase(Locale.ROOT);
                int chars = lower.length();
                float freqScore = W_FREQ
                        * ((float) Math.log(1 + Math.max(1, hit.freq)) - FREQ_NORM);
                units.add(new Unit(lower, vocab.charsOf(lower), chars, true, true,
                        freqScore + ENGLISH_UNIT_BONUS, hit.freq));
            }
        }
        return units;
    }

    private Unit charUnit(PinyinDict.Entry entry, int chars, float quality, boolean full) {
        return charUnit(entry, chars, quality, full, 1);
    }

    /**
     * @param penaltyTimes 质量惩罚乘几倍。正常路径是 1；**容错路径要乘上它吃掉的
     *                     字符数**。
     *
     *                     理由是容错会把两个字符并成一个音节：`jttqbc` 里的 `tq`
     *                     被"打错一个键"修成 `ta`，于是「吉他」+「他」+「不」+「差」
     *                     五个字吃掉六个字母。按 1 倍罚（log 0.45 ≈ -0.8），它比
     *                     老老实实走两个半截字（2 × log 0.5 ≈ -1.4）还省，于是这条
     *                     少了一个字的路径反而排第一。
     *
     *                     完整音节的质量是 1.0，log 之后是 0，乘多少倍都不受影响 ——
     *                     所以正常全拼不会被这一条误伤。
     */
    private Unit charUnit(PinyinDict.Entry entry, int chars, float quality, boolean full,
                          int penaltyTimes) {
        float freqScore = W_FREQ * ((float) Math.log(1 + Math.max(1, entry.freq)) - FREQ_NORM);
        // **整项都乘**，不只是质量那一半。容错少产出一个字，就少算一次词频分，
        // 而词频分是负数 —— 只罚质量的话，省下来的那一整份词频分还是净赚，
        // 路径照样会挑"少一个字"的解释。实测只罚质量时，「吉他他不成」依旧第一。
        float base = penaltyTimes
                * (freqScore + (float) Math.log(Math.max(quality, 0.05f)));
        return new Unit(entry.word, vocab.charsOf(entry.word), chars, full, false, base,
                entry.freq);
    }

    private Unit wordUnit(PinyinTrie.Match match, int chars) {
        float freqScore = W_FREQ * ((float) Math.log(1 + Math.max(1, match.freq)) - FREQ_NORM);
        float base = freqScore + (float) Math.log(Math.max(match.quality, 0.05f));
        if (userDict != null && userDict.contains(match.pinyin, match.word)) {
            // 用户亲手打过的词条给一笔固定加成。**不按长度累积** —— 累积的话
            // 一条长词凭空多拿好几份，分数又会随路径长度膨胀，回到老问题上。
            base += W_USER_WORD;
        }
        return new Unit(match.word, vocab.charsOf(match.word), chars,
                match.complete && !match.fuzzy(), true, base, match.freq);
    }

    /** 这批单元涉及到的全部 token（去重）；归一化就在这个集合上做。 */
    private static int[] distinctTokens(List<Unit> units) {
        LinkedHashSet<Integer> set = new LinkedHashSet<>();
        for (Unit unit : units) {
            for (int token : unit.tokens) {
                set.add(token);
            }
        }
        int[] out = new int[set.size()];
        int i = 0;
        for (int token : set) {
            out[i++] = token;
        }
        return out;
    }

    /** 在候选集合上做一次 log-softmax，结果写进 out（只写 tokens 里那些位置）。 */
    private void scoreCandidates(NeuralRanker.Context ctx, int[] tokens, float[] out) {
        float max = Float.NEGATIVE_INFINITY;
        for (int token : tokens) {
            float value = ranker.score(ctx, token);
            out[token] = value;
            if (value > max) {
                max = value;
            }
        }
        double sum = 0;
        for (int token : tokens) {
            sum += Math.exp(out[token] - max);
        }
        float logSum = max + (float) Math.log(sum);
        for (int token : tokens) {
            out[token] -= logSum;
        }
    }

    /** 把单字的成绩记进字池；候选栏里那些"只吃一段"的单字就是从这儿来的。 */
    private static void recordChar(Map<String, float[]> pool, Unit unit, float score) {
        float[] held = pool.get(unit.text);
        if (held == null || score > held[0]) {
            // 第四个格子记的是**这个字自己那一段**有多长。候选栏把它当 consumed：
            // 用户选「房」时该被消掉的是它对应的那个 f，不是整条路径吃掉的六个字母。
            pool.put(unit.text, new float[]{score, unit.freq, unit.full ? 1f : 0f, unit.chars});
        }
    }

    /** 一个候选单元：一个字或者一个词，连同它吃掉的输入长度。 */
    private static final class Unit {
        final String text;
        final int[] tokens;
        /** 吃掉了输入串里的多少个字符。 */
        final int chars;
        /** 这一段是不是完整音节。 */
        final boolean full;
        /** 是不是词库里的词（而不是单字）。 */
        final boolean word;
        /**
         * 词频项 + 匹配质量项（+ 用户词条加成），进解码前就算好。
         * 全都是**对数概率**（≤ 0），所以路径分数逐单元累加不会随长度虚高。
         */
        final float baseScore;
        final int freq;

        Unit(String text, int[] tokens, int chars, boolean full, boolean word,
             float baseScore, int freq) {
            this.text = text;
            this.tokens = tokens;
            this.chars = chars;
            this.full = full;
            this.word = word;
            this.baseScore = baseScore;
            this.freq = freq;
        }

        /**
         * 模型给这个单元的分：单元内各 token 的对数概率**均值**。
         *
         * 取均值让"每个字有多合理"成为同一个尺度上的量，词和字才能混在一起比。
         * 取和（也就是严格的联合对数概率）会让字数多的路径整体负得更狠，
         * 实测把 `jintiantianqizenmeyang` 的解从「今天天气怎么样」打回
         * 「经看他看起怎么样」—— 字数多反而成了负担，而正确的解释恰恰更长。
         */
        float meanLogProb(float[] logProb) {
            if (tokens.length == 0) {
                return 0f;
            }
            float sum = 0f;
            for (int token : tokens) {
                sum += logProb[token];
            }
            return sum / tokens.length;
        }
    }

    /** 路径只保留最近 WINDOW 个 token，模型只看这么多。 */
    private static int[] recent(Path path) {
        int[] out = new int[path.historySize];
        System.arraycopy(path.history, 0, out, 0, path.historySize);
        return out;
    }

    /**
     * 一段历史（最多 WINDOW 个 token）的查询键。
     *
     * 查询时复用同一个实例（{@link #with}）省掉一次分配：命中缓存就不必再造 key，
     * 一次解码里这种事有几百回。命中之后才复制一份留下来 —— 缓存里存的那份
     * 必须和调用方那个临时数组分开，否则会被下一次查询覆写。
     */
    private static final class HistoryKey {
        private int[] history = new int[0];

        HistoryKey with(int[] value) {
            history = value;
            return this;
        }

        HistoryKey() {
        }

        HistoryKey(int[] value) {
            this.history = value;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof HistoryKey
                    && Arrays.equals(history, ((HistoryKey) other).history);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(history);
        }
    }

    /** 某一层路径太多就按分砍尾巴。 */
    private static void shrink(List<Path> paths) {
        if (paths.size() <= BEAM) {
            return;
        }
        paths.sort((a, b) -> Float.compare(b.score, a.score));
        paths.subList(BEAM, paths.size()).clear();
    }

    /**
     * 把跑完的 beam 和字池整理成候选列表。
     *
     * 两类东西合在一起：
     *   · **走完整串输入的路径** —— 整句、词。它们排在前面。
     *   · **每个位置上得分最高的那些单字** —— 用户想逐字选的时候要用的。
     *     它们只吃掉了输入的一段，界面上显示成"半个拼音"，选完剩下的接着拼。
     */
    private List<Candidate> collect(String input, List<List<Path>> beams,
                                    List<Map<String, float[]>> charPool, int limit) {
        int n = input.length();
        Map<String, Candidate> merged = new LinkedHashMap<>();

        // 完整路径：整句和词
        for (Path path : beams.get(n)) {
            if (path.text().isEmpty()) {
                continue;
            }
            // 覆盖加成：这条解释有多少比例能被词库里的词盖住。
            //
            // 这是"逐段打分"补不上的一块。逐段看，`明天我要去公司` 和
            // `名天我要去公司` 只差一个字，字频还可能是「名」更高；但从词的
            // 层面看，前者由「明天／我／要／去／公司」拼成，后者开头那个
            // 「名天」根本不是词。算成**比例**（0~1）而不是累加，是为了不让
            // 它随路径长度膨胀 —— 一旦有一项会随长度增长，"能拼出更多词"的
            // 垃圾路径就会盖过正确答案，这个坑在成词加成上已经踩过一次。
            float score = path.score + W_COVER * coverageOf(path.text());
            put(merged, new Candidate(path.text(), n, score, true, path.allFull));
        }

        // 每个位置上的单字。前面的位置多留一些 —— 用户是"从前往后"逐字选的，
        // 第一个字选不出来，后面全都白搭。
        for (int pos = 1; pos <= n; pos++) {
            Map<String, float[]> pool = charPool.get(pos);
            if (pool.isEmpty()) {
                continue;
            }
            List<Map.Entry<String, float[]>> ranked = new ArrayList<>(pool.entrySet());
            ranked.sort((a, b) -> Float.compare(b.getValue()[0], a.getValue()[0]));
            int take = pos <= PER_CHAR_POOL_FRONT ? FRONT_CHARS : PER_CHAR_POOL;
            for (int i = 0; i < ranked.size() && i < take; i++) {
                Map.Entry<String, float[]> item = ranked.get(i);
                float[] meta = item.getValue();
                int consumed = meta.length > 3 ? (int) meta[3] : pos;
                put(merged, new Candidate(item.getKey(), consumed, meta[0], false,
                        meta[2] > 0.5f));
            }
        }

        List<Candidate> out = new ArrayList<>(merged.values());
        out.sort((a, b) -> {
            // 先把"把整串吃完了的"放前面：打 nihao 时「你好」该在「你」前面。
            if (a.complete != b.complete) {
                return a.complete ? -1 : 1;
            }
            // 然后是全拼优先于半截：打 zhong 时「中」该在靠首字母猜的字前面。
            if (a.fullPinyin != b.fullPinyin) {
                return a.fullPinyin ? -1 : 1;
            }
            // 最后比分数，同分时短的（吃得少的）排后面，让更完整的解释先露脸
            int byScore = Float.compare(b.score, a.score);
            return byScore != 0 ? byScore : Integer.compare(a.consumed, b.consumed);
        });
        if (out.size() > limit) {
            out = new ArrayList<>(out.subList(0, limit));
        }
        return out;
    }

    private static void put(Map<String, Candidate> merged, Candidate candidate) {
        Candidate old = merged.get(candidate.text);
        if (old == null || candidate.score > old.score) {
            merged.put(candidate.text, candidate);
        }
    }

    /**
     * 前面几个位置每个留多少个单字。
     *
     * 这个数决定"逐字输入能不能走通"，给少了会断在第一个字上。一个声母底下
     * 有一千多个字（`x` 开头的就有一千），按分数排的话中低频字全在后面 ——
     * 而用户一个字一个字打「落霞与孤鹜齐飞」时，要的恰恰是「霞」「鹜」这些。
     *
     * 所以前两个位置各留 700 个，和上一版音节树的 {@code PARTIAL_PER_DEPTH}
     * 取齐。**"一个字选不出来"和"这个字排在几百名开外"是同一个问题**：
     * 候选栏一次只显示得下 250 个，进不了池子就等于不存在。
     */
    private static final int FRONT_CHARS = 700;
    /** 更靠后的位置只留最重要的那些：那里的字是给"选完前面之后接着选"用的。 */
    private static final int PER_CHAR_POOL = 200;
    /** 到第几个位置为止算"前面"。 */
    private static final int PER_CHAR_POOL_FRONT = 2;

    /**
     * 这条路径有多少字能被词库（或用户词库）里的词覆盖。
     *
     * 用正向最长匹配扫一遍，够到一个多字词就整段算作"被覆盖"。这不是严格分词，
     * 但要回答的问题很粗："这个解释是几个词拼起来的，还是一堆散字凑的" —— 那件事
     * 最长匹配答得准。
     */
    private float coverageOf(String text) {
        if (text.isEmpty()) {
            return 0f;
        }
        if (text.length() == 1) {
            // 一个字就是最小的解释单位，谈不上"没被词覆盖"
            return 1f;
        }
        int i = 0;
        int covered = 0;
        while (i < text.length()) {
            int matched = 0;
            for (int len = Math.min(WORD_LOOKBACK, text.length() - i); len >= 2; len--) {
                String piece = text.substring(i, i + len);
                if (dict.wordFreq(piece) != null
                        || (userDict != null && userDict.freqOf(piece) != null)) {
                    matched = len;
                    break;
                }
            }
            if (matched > 0) {
                covered += matched;
                i += matched;
            } else {
                i++;
            }
        }
        return (float) covered / text.length();
    }
}
