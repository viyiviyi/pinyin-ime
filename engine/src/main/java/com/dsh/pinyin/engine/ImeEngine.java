package com.dsh.pinyin.engine;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

/**
 * 输入法引擎的门面。Android 那边只跟这个类打交道。
 *
 * 一次输入的完整路径：
 *
 *   键盘敲进来的字母
 *     → {@link SentenceDecoder} 切成音节位置，每个位置给出候选字集合，
 *       模型按上文逐位挑字，走成整句 / 词 / 单字
 *     → 加上学习账本里的几笔加成（用户教过的、在这个应用里常用的、纠错记下的）
 *     → 候选栏
 *
 * 用户上屏一个词之后，同一个词还会回流到两处学习：
 *   {@link LearningStore} 记硬账（应用内词频、纠错对、词对），
 *   {@link NeuralRanker} 做一次在线更新（把选中的抬起来、把同屏落选的压下去）。
 *
 * 和上一版最大的不同是**候选从哪来**。上一版是"词库匹配 + 模型给匹配到的词
 * 重排"，模型只在一个已经定死的候选集合里调顺序。这一版是模型逐位选字：候选
 * 集合由拼音约束（这个位置只可能是这些字），顺序由模型按上文决定。所以词库里
 * 没有的词、用户自造的短语、中英混排，都不再需要专门的通路 —— 它们本来就在
 * 字格里。
 */
public final class ImeEngine {

    /** 候选词。 */
    public static final class Candidate {
        public final String word;
        public final String pinyin;
        public final float score;
        /** 是不是靠"用户以前在这个上下文里纠正过"排上来的。 */
        public final boolean fromCorrection;
        /** 是不是靠"用户在这个应用里特别常用"排上来的。 */
        public final boolean appPreferred;
        /**
         * 输入是否已经把这个词打完。
         * 打「nihao」的时候，「你好」是打完了的，「你」只吃掉了前面的 ni ——
         * 前者理应先出现。
         */
        public final boolean complete;
        /**
         * 是不是靠容错才匹配上的（字母打错、多打）。
         * 打 konge 打出「空格」就属于这一种。
         */
        public final boolean fuzzy;
        /**
         * 这个词吃掉了输入串的前多少个字符。
         *
         * 打 nihao 时选「你好」，吃掉 5 个；选「你」，只吃掉 2 个 —— 剩下的
         * "hao" 要留在输入框里接着拼。这个字段就是给那一步用的。
         */
        public final int consumed;
        /**
         * 这个候选是"把几段拼起来"凑出来的，而不是词库里真有的词。
         *
         * 两条路都会给它置位：字格解码解出来的整句（{@link #decoded} 同时为真）、
         * 以及 {@code addComposed} 那条按词接龙的兜底路。它们都要排在真词后面 ——
         * 逐段拼出来的东西不该盖过词典里确实存在的词。
         */
        public final boolean composed;
        /**
         * 是不是**字格解码**解出来的整句（而不是按词接龙的组合候选）。
         *
         * 两条"拼出来的"路要分个先后。字格解码看见的是完整上下文，模型逐位选字，
         * 而且它对每一段都做了拼音约束；按词接龙看见的只是"这一段有哪些同音词"，
         * 把字切得越碎越占便宜。所以同一档里字格解要排在接龙解前面。
         *
         * 接龙解留着不是为了排序，是为了**可达性**：打 `yidou` 时「一抖」两个字
         * 都常见、但都不是词，字格解会因为「一逗」「一都」的上下文分更高而把它
         * 挤出候选名额。用户要的是"能选到"，不是"排第一"。
         */
        public final boolean decoded;
        /**
         * 用户**教过**这个输入串就是这个词（同一个输入串下他选过它，或者在这个
         * 上下文里纠正成过它）。
         *
         * 这一档排在所有默认规则之前：默认排序必须先是"正常人打正常拼音"的结果，
         * 只有用户真教过之后，才允许他的习惯覆盖默认。
         */
        public final boolean learnt;
        /**
         * 是不是**错误拼音索引**查回来的候选。
         *
         * 排在精确匹配之后、容错猜测之前：索引覆盖的是"打错一个键"，
         * 它比逐字母猜的容错可信（查表命中的是词库里确有其词的条目），
         * 但不如"用户确实打对了"的精确匹配。
         */
        public final boolean indexed;
        /** 模型对这句话的平均对数概率（每字一份，越高越像话）；非解码候选为 0。 */
        public final float modelAverage;

        Candidate(String word, String pinyin, float score,
                  boolean fromCorrection, boolean appPreferred, boolean complete,
                  boolean fuzzy, int consumed, boolean composed, boolean decoded,
                  boolean learnt, float modelAverage) {
            this(word, pinyin, score, fromCorrection, appPreferred, complete, fuzzy,
                    consumed, composed, decoded, learnt, modelAverage, false);
        }

        Candidate(String word, String pinyin, float score,
                  boolean fromCorrection, boolean appPreferred, boolean complete,
                  boolean fuzzy, int consumed, boolean composed, boolean decoded,
                  boolean learnt, float modelAverage, boolean indexed) {
            this.word = word;
            this.pinyin = pinyin;
            this.score = score;
            this.fromCorrection = fromCorrection;
            this.appPreferred = appPreferred;
            this.complete = complete;
            this.fuzzy = fuzzy;
            this.consumed = consumed;
            this.composed = composed;
            this.decoded = decoded;
            this.learnt = learnt;
            this.indexed = indexed;
            this.modelAverage = modelAverage;
        }

        @Override
        public String toString() {
            return complete ? word : word + "▸";
        }
    }

    /** 联想出来的下一个词。用户没敲键盘，所以它没有拼音、没有"打完了没有"。 */
    public static final class Suggestion {
        public final String word;
        public final float score;

        Suggestion(String word, float score) {
            this.word = word;
            this.score = score;
        }
    }

    // ------------------------------------------------------------ 权重 ----

    /** 应用内词频的权重。 */
    private static final float W_APP = 1.2f;
    /**
     * 每上屏一次，"用出来的分"加多少词频。
     *
     * 它和 {@link UserDictionary#BASE_FREQ} 配着看：用户词出生的基础词频是 10 万，
     * 而内置词里 p99 才 4.4 万 —— 所以刚造出来的词先站在前面。但一个内置词只要
     * 被反复用，每用一次就加 5000，用二十来次就能把 10 万这个门槛迈过去，把自己
     * 挣回前排。位置是挣的，不是谁出生就占住的。
     */
    private static final int USE_STEP = 5000;

    /**
     * 在线学习的步长（只作用于模型的输出矩阵，见 {@link NeuralRanker#learn}）。
     *
     * 这个数要小心：大了会把出厂训练学到的东西一课一课擦掉（"学了就忘"），
     * 小了用户看不见任何变化。配着"更新后把那一行的长度缩回去"，实测打几次
     * 就能把一个词的位置提上来，同时常用字、词序那些出厂指标不动。
     */
    private static final float ONLINE_LEARNING_RATE = 0.05f;
    /**
     * 纠错信号的权重给得比别的都高：用户"选了、删掉、又换了一个"是一次
     * 明确无误的表态，比"打过几次"这种统计信号可信得多，理应立刻见效。
     */
    private static final float W_CORRECTION = 2.0f;
    /** "这个输入串以前拼错过、救回的就是它"的权重。 */
    private static final float W_FIX = 1.5f;

    /**
     * "已经说过的话"最多留多少个字。
     *
     * <p>模型最多回看 3 句（语料中位 23 字一句，约 69 字），纠错账本更是只看末尾
     * 两个字，这里留到 400 字是很宽的余量。限制它的目的只是别让它无限长下去 ——
     * 每上屏一个词都要重新拼一次整段历史。
     */
    private static final int MAX_PRECEDING_CHARS = 400;

    /** 一次解码最多产出多少条候选。界面最多摆 250 个，这里留点富余。 */
    private static final int DECODE_LIMIT = 3000;

    /** 音节树一次最多取多少条词候选。 */
    private static final int TRIE_LIMIT = 400;
    /** 容许几次拼写错误（打错/多打一个字母）。 */
    private static final int MAX_FUZZY_ERRORS = 1;
    /** 词级补充候选里，靠容错猜出来的额外扣多少分。 */
    private static final float FUZZY_WORD_PENALTY = 3.0f;
    /** 网络简称额外加多少分：它是人工挑进去的，明确表示"这个词要能打出来"。 */
    private static final float SHORTCUT_BONUS = 3.0f;
    /** 英文候选的基准代价，和中文两段路径的代价取同一个量级。 */
    private static final float ENGLISH_COST = 10.0f;
    /** 成词加成的权重，和解码器里的 W_WORD 取同一个值，两条路才对得齐。 */
    private static final float W_WORD_BONUS = 0.6f;
    /** 词级补充候选的整体覆盖率奖励，和解码器的 W_COVER 对齐。 */
    private static final float WORD_COVER_BONUS = 8.0f;

    // ------------------------------------------------------------ 联想 ----

    /** 联想里"词频"这一路的权重。 */
    private static final float W_SUGGEST_DICT = 1.0f;
    /**
     * "用户在这个上文后面打过这个词"的权重。分数是**条件概率**（0~1），
     * 所以这个权重实际是"概率满格时给多少分"。
     */
    private static final float W_PAIR = 10.0f;
    /**
     * 一个词对要被当成"确定证据"、享受置顶待遇，条件概率得到这个数。
     *
     * 看的是比例不是次数：高频上文后面跟过的词每个都出现过，但那不说明什么。
     */
    private static final float PAIR_CONFIDENCE = 0.4f;
    /** 命中确定词对的候选被抬到最前面的那个偏移。 */
    private static final float PAIR_PRIORITY = 100f;
    /** 最多几个词对能享受"置顶"待遇。 */
    private static final int TOP_PAIRS = 3;
    /** 精排时额外并进来的"用户在这个应用里最常打的词"有几个。 */
    private static final int USER_WORD_CANDIDATES = 30;

    private final PinyinDict dict;
    private final Vocabulary vocab;
    private final NeuralRanker ranker;
    private final AppSlots appSlots;
    private final LearningStore learning;
    /** 英文候选词表，可以为 null（没有它只是打不出英文词）。 */
    private final EnglishDictionary english;
    /** 字格解码器：这一版候选的唯一来源。 */
    private final SentenceDecoder decoder;
    /**
     * 音节树：负责"半全拼、半简拼"的词级匹配。
     *
     * 字格解码负责"整串输入的最优解释"，但它在一两个字母的**首字母串**上信噪比
     * 很差：一个字母对应几百个字，逐位选字很容易选出「哇哇」而不是「往往」——
     * 后者要求「往」字在 w 那一格里排进前几名，beam 早就把它剪掉了。可词库里
     * 直接写着有「往往」这个词，绕那个弯干什么。
     *
     * 所以两条路并排跑：字格给整句，音节树给词（含半截、容错、邻键），最后在
     * 同一个候选池里按同一套分数比高低。
     */
    private final PinyinTrie trie = new PinyinTrie();
    /** 音节切分：全拼查词和组合候选要靠它拿到全部合法切法。 */
    private final PinyinSegmenter segmenter;
    /** 用户自己长出来的词条。 */
    private final UserDictionary userDict = new UserDictionary();
    /**
     * 带拼音输入的模型；为 null 时退回原来的字格解码器。
     *
     * <p>它和 {@link SentenceDecoder} 的区别是**看得到拼音、而且是双向的**：
     * 整串拼音一次前向，每个音节同时出分布，所以后面的音节能纠正前面的字。
     * 老模型只吃已上屏的汉字、只往左看，做不到这件事。
     */
    private PinyinDecoder pinyinDecoder;
    /** 保存时要用它把权重写出去。 */
    private PinyinModel pinyinDecoderForSave;
    /** 候选重排器：只排第 6 位之后，没挂就是 null。 */
    private CandidateReranker candidateReranker;
    /** 错误拼音索引，没挂就是 null（功能缺失，不影响正常打字）。 */
    private TypoIndex typoIndex;

    /** 一次最多从索引里取几个词。 */
    private static final int TYPO_INDEX_LIMIT = 5;
    /**
     * 索引命中的匹配质量折扣。
     *
     * <p>**它不再负责"让索引别插队"** —— 那件事交给档位（见 {@code Match.indexed}）。
     * 早先靠把它压到 0.45 来降权，既没解决问题（档位没动，索引词照样挤占同档），
     * 又在真的打错时把正确答案压到分数很低、抢不到候选名额。
     *
     * <p>现在它只表示"这不是用户原样打出来的"，给一个和容错切分同量级的折扣。
     */
    private static final float TYPO_INDEX_QUALITY = 0.75f;
    /** 文字链（每个字后面最常接什么字），没挂就是 null。 */
    private BigramModel bigram;
    /**
     * 排序用哪套打分：false = 神经模型（{@link NeuralRanker}），true = 文字链。
     *
     * <p>用户要的是"在模型方案上加一个文字链方案，做个开关任选一个"。它只切换
     * **候选排序**的打分来源；候选怎么产生（词库、组合、字格解码）两边一样。
     */
    private boolean bigramRanking;
    /**
     * 运行时注入的领域词条，每项是 {拼音, 词, 词频}。
     *
     * <p>见 {@link #importDomainWords}：它们不进内置词库（那会让 vocabHash
     * 对不上、模型拒绝加载），只插进音节树。
     */
    private final List<String[]> domainWords = new ArrayList<>();

    private final EditTracker editTracker = new EditTracker();

    /** 最近上屏的词（连同规范拼音），用来拼出新词条。 */
    /** 连着上屏的字与它们的拼音；凑成多字词条时合成一条自造词。 */
    private final List<String> compositionWords = new ArrayList<>();
    private final List<String> compositionPinyins = new ArrayList<>();
    /** 上一次上屏的时间。累积的边界是它和"拼音被删光"。 */
    private long compositionLastTime;
    /** 上一次上屏的字。同一个字连着上屏说明是在重复打同一个词，累积要从头算。 */
    private String compositionLastWord;
    /** 刚刚上屏过。紧接其后的空拼音是"选完了"，不是"删光了"。 */
    private boolean compositionJustCommitted;
    /** 上一次上屏把整串拼音吃完了（rest 为空）。 */
    private boolean compositionComplete;
    private long lastCommitTime;

    private String packageName = "";
    private String precedingText = "";
    private String lastCommittedWord;

    private List<Candidate> lastCandidates = Collections.emptyList();

    /**
     * 模型总开关。关掉之后所有候选入口都只走词库查表和组合拼接。
     *
     * <p>这是给用户的退路：模型效果不如预期时可以退回纯词库，而不是被一个
     * 不好用的模型绑住。开关放在引擎里是因为"取候选"有好几条入口，界面各自
     * 判断一定会漏掉一条（第一次做的时候就是这样，关了模型照样出整句候选）。
     */
    private boolean modelEnabled = true;

    /**
     * 上一次候选里第一个的校准置信度（见 {@link DecisionHead}）。
     *
     * <p>它和候选分数是两套东西：候选分数只用于排序，这个数是"第一个候选有多大概率
     * 是对的"，可以拿去决定自动上屏。
     */
    private float lastConfidence;

    /**
     * 用户长按删过的词。
     *
     * <p>兜底位（{@link #FALLBACK_SLOT}）是从被过滤的候选里捡回来的，绕过了准入
     * 规则 —— 不排除这些词的话，删掉的自造词下一轮又从第 6 位冒出来。只在内存里
     * 记着：重启之后那条词本来就已经不在词库里了，兜底也捡不回它。
     */
    private final Set<String> forgottenWords = new HashSet<>();

    /** 联想的候选池：词库里词频最高的那些词，按词频降序。 */
    private final String[] allWords;
    /** 上面每个词的 log(1+词频)，构造时算好，联想时不必反复取对数。 */
    private final float[] allWordLogFreq;
    /** 联想的缓存键和结果。刷新界面会连着问好几次，同一个上文不必重算。 */
    private String suggestCacheKey;
    private List<Suggestion> suggestCache = Collections.emptyList();
    private boolean dirty;

    /**
     * 一次 {@link #candidates} 各阶段的耗时（纳秒），给性能诊断用。
     *
     * 划分：0 音节切分、1 全拼查词、2 音节树、3 组合、4 字格解码、5 打分、
     * 6 排序与截断、7 组合里扩展链、8 组合里剪枝（7 和 8 是 3 的内部拆分）。
     * 默认关闭 —— 关着的时候只有一个布尔判断的开销。
     */
    final long[] phaseNanos = new long[9];
    boolean profiling;
    private long phaseMark;

    /** 打开 / 关闭分阶段计时。诊断测试用。关闭时**保留**已累计的数据，别擦掉。 */
    void setProfiling(boolean on) {
        profiling = on;
        if (on) {
            java.util.Arrays.fill(phaseNanos, 0L);
        }
    }

    /** 一段跑完，把用时记到第 phase 段上。 */
    private void tick(int phase) {
        if (!profiling) {
            return;
        }
        long now = System.nanoTime();
        phaseNanos[phase] += now - phaseMark;
        phaseMark = now;
    }

    public ImeEngine(PinyinDict dict, Vocabulary vocab, NeuralRanker ranker,
                     AppSlots appSlots, LearningStore learning, boolean fuzzy) {
        this(dict, vocab, ranker, appSlots, learning, null, fuzzy);
    }

    /**
     * 挂上带拼音输入的模型。{@code null} 表示不启用（退回字格解码）。
     *
     * <p>单独一个方法而不是塞进构造函数：模型文件是可选资源，读不出来时
     * 输入法照常可用，只是少了"后面的拼音纠正前面的字"这一层。
     */
    public void attachPinyinModel(PinyinModel model) {
        this.pinyinDecoder = model == null ? null : new PinyinDecoder(model, dict, vocab);
        this.pinyinDecoderForSave = model;
        decoder.invalidate();
    }

    /** 当前挂着的带拼音模型，没挂就是 null。 */
    public PinyinModel pinyinModel() {
        return pinyinDecoderForSave;
    }

    /**
     * 挂上候选重排器。{@code null} 表示不启用。
     *
     * <p>它**只排第 6 位之后**（见 {@link #RERANK_HEAD_KEEP}）：前五个由词库、
     * 词频、用户学习和现有模型分定，一条都不动。所以就算重排器判断错了，用户
     * 首选的那几个词也不会被它挤下去 —— 这是接入它的前提。
     */
    private ScorerReranker scorerReranker;

    /** 挂上新的打分器（SCORER_* 结构）。它和 {@link #attachCandidateReranker} 二选一。 */
    public void attachScorerReranker(ScorerReranker scorer) {
        this.scorerReranker = scorer;
    }

    /** 挂上错误拼音索引。{@code null} 表示没有这份数据。 */
    public void attachTypoIndex(TypoIndex index) {
        this.typoIndex = index;
    }

    public TypoIndex typoIndex() {
        return typoIndex;
    }

    public ScorerReranker scorerReranker() {
        return scorerReranker;
    }

    /** 当前挂着哪个重排器（新的优先）。 */
    private Object activeReranker() {
        return scorerReranker != null ? scorerReranker : candidateReranker;
    }

    public void attachCandidateReranker(CandidateReranker reranker) {
        this.candidateReranker = reranker;
    }

    public CandidateReranker candidateReranker() {
        return candidateReranker;
    }

    /** 挂上文字链。{@code null} 表示没这份数据。 */
    public void attachBigram(BigramModel model) {
        this.bigram = model;
    }

    public BigramModel bigram() {
        return bigram;
    }

    /**
     * 排序方案：{@code true} 用文字链，{@code false} 用神经模型。
     *
     * <p>它同时切换两处：候选排序的打分（{@link #bigramScoreWord}）与字格解码
     * 里逐字打分用的打分器。两边必须一起换 —— 只换排序的话，长句候选本身
     * 还是神经模型解出来的，文字链等于没上桌。
     */
    public void setBigramRanking(boolean enabled) {
        this.bigramRanking = enabled;
        if (decoder != null) {
            decoder.setPredictor(enabled && bigram != null
                    ? new BigramPredictor(bigram)
                    : new NeuralPredictor(ranker));
        }
    }

    public boolean isBigramRanking() {
        return bigramRanking && bigram != null;
    }

    public ImeEngine(PinyinDict dict, Vocabulary vocab, NeuralRanker ranker,
                     AppSlots appSlots, LearningStore learning,
                     EnglishDictionary english, boolean fuzzy) {
        this.dict = dict;
        this.vocab = vocab;
        this.ranker = ranker;
        this.appSlots = appSlots;
        this.learning = learning;
        this.english = english;
        this.segmenter = new PinyinSegmenter(fuzzy);
        this.decoder = new SentenceDecoder(dict, vocab, new NeuralPredictor(ranker), trie, english);
        this.decoder.setUserDictionary(userDict);
        // 把候选池摊平成两个并排的数组：词、它的 log 词频。联想每上屏一次
        // 就要把池子整个扫一遍，逐次查哈希表是不行的。
        Map<String, Integer> freqByWord = new HashMap<>();
        for (PinyinDict.Entry entry : dict.entries()) {
            Integer old = freqByWord.get(entry.word);
            if (old == null || entry.freq > old) {
                freqByWord.put(entry.word, entry.freq);
            }
        }
        List<Map.Entry<String, Integer>> ranked = new ArrayList<>(freqByWord.entrySet());
        ranked.sort((a, b) -> {
            int byFreq = Integer.compare(b.getValue(), a.getValue());
            return byFreq != 0 ? byFreq : a.getKey().compareTo(b.getKey());
        });
        // **全部词库词都进联想的池子**，不再只取词频最高的那一万个。
        //
        // 只取一万个的代价实测过：拿语料里真实的"上一个词 → 下一个词"当标准答案，
        // 正确答案有 68.8% 根本不在池子里（engine/build/suggestion-cold-report.txt），
        // 「学校 → 校长」「英超 → 比赛」这种最自然的联想都出不来 —— 它们的词频排在
        // 一万名之后，可是"该被联想"和"词频高"本来就是两件事。
        int poolSize = ranked.size();
        this.allWords = new String[poolSize];
        this.allWordLogFreq = new float[poolSize];
        for (int i = 0; i < poolSize; i++) {
            Map.Entry<String, Integer> entry = ranked.get(i);
            allWords[i] = entry.getKey();
            allWordLogFreq[i] = (float) Math.log(1 + Math.max(1, entry.getValue()));
        }
        rebuildTrie();
    }

    /**
     * 重建音节树：内置词条全部插进去，再用用户自己造的词条覆盖一遍。
     * 内置词库是只读的，所以这一步只在构造和清空学习数据时做。
     */
    private void rebuildTrie() {
        trie.clear();
        for (PinyinDict.Entry entry : dict.entries()) {
            trie.insert(entry.pinyin, entry.word, entry.freq);
        }
        for (UserDictionary.Entry entry : userDict.entries()) {
            trie.insert(entry.pinyin, entry.word, entry.freq());
        }
        // 领域词最后插，同词条时它的词频更高，覆盖内置词条的那一份。
        for (String[] row : domainWords) {
            trie.insert(row[0], row[1], Integer.parseInt(row[2]));
        }
    }

    /**
     * 从流里组装一个引擎。
     *
     * @param dictIn  词库，必须有
     * @param modelIn 预训练权重，传 null 就用随机初始化的模型
     */
    public static ImeEngine create(InputStream dictIn, InputStream modelIn, boolean fuzzy)
            throws IOException {
        return create(dictIn, modelIn, null, fuzzy);
    }

    /**
     * 从流里组装一个引擎。
     *
     * @param dictIn    词库，必须有
     * @param modelIn   预训练权重，传 null 就用随机初始化的模型
     * @param englishIn 英文词表，传 null 就打不出英文候选
     */
    public static ImeEngine create(InputStream dictIn, InputStream modelIn,
                                   InputStream englishIn, boolean fuzzy)
            throws IOException {
        PinyinDict dict = PinyinDict.load(dictIn);
        Vocabulary vocab = Vocabulary.build(dict);
        NeuralRanker ranker = modelIn == null
                ? new NeuralRanker(ModelConfig.CHARS, 20240101L)
                : ModelSerializer.load(modelIn, vocab);
        EnglishDictionary english = englishIn == null ? null : EnglishDictionary.load(englishIn);
        return new ImeEngine(dict, vocab, ranker, new AppSlots(), new LearningStore(),
                english, fuzzy);
    }

    // ------------------------------------------------------------ 状态 ----

    /** 告诉引擎现在在哪个应用里，应用偏好的账是按这个分的。 */
    public void setPackage(String pkg) {
        String next = pkg == null ? "" : pkg;
        if (!next.equals(packageName)) {
            packageName = next;
            // 换了应用，上一个应用里的"刚删掉的词"不该再参与判断
            editTracker.reset();
            lastCommittedWord = null;
            decoder.invalidate();
        }
    }

    public String packageName() {
        return packageName;
    }

    /** 更新光标之前的已上屏文本，纠错学习要用它当上下文。 */
    public void setPrecedingText(String text) {
        precedingText = text == null ? "" : text;
    }

    /**
     * 只设置"上一个词"这个上下文，不触发任何学习。
     *
     * 输入法正常工作时这个位置是由 {@link #commit} 维护的；单独开这个口子是为了
     * 评估排序质量 —— 拿语料里的真实词序列当标准答案时，得能跳过学习、纯粹看排序。
     */
    public void setPreviousWord(String word) {
        lastCommittedWord = word;
        // 模型看的上文是"已经上屏的文本"（precedingText），不是 lastCommittedWord
        // （那个只服务联想）。这里不把它接上，模型就完全看不到这个上下文 ——
        // 排序评估会得出"喂不喂上文一个样"的假结论（实测：两行数字一模一样）。
        setPrecedingText(word);
        suggestCacheKey = null;
        decoder.invalidate();
    }

    /** 当前的上文词，也就是上一个上屏的词。联想就是照着它猜的。 */
    public String previousWord() {
        return lastCommittedWord;
    }

    /**
     * 忘掉上文。
     *
     * 用户把刚上屏的那个词删掉了，它就不再是"上一个词" —— 联想该跟着收起来，
     * 不然会对着一个已经被删掉的词继续往下猜。
     */
    public void forgetPreviousWord() {
        lastCommittedWord = null;
        suggestCacheKey = null;
        suggestCache = Collections.emptyList();
        decoder.invalidate();
    }

    public LearningStore learning() {
        return learning;
    }

    /**
     * 把刚上屏的词接到"已经说过的话"后面。
     *
     * <p>只留尾部一段，理由见 {@link #MAX_PRECEDING_CHARS}。裁在哪儿不影响
     * 用它的两处：模型那边本来就会按句重新取最后几句，纠错账本只看末尾两字。
     */
    private void rememberPreceding(String word) {
        precedingText = precedingText + word;
        if (precedingText.length() > MAX_PRECEDING_CHARS) {
            precedingText = precedingText.substring(precedingText.length() - MAX_PRECEDING_CHARS);
        }
    }

    /**
     * 喂给语言模型的上文 token。
     *
     * <p>取"已经说过的话"里最后 {@link ModelConfig#MAX_SENTENCES} 句，句间补一个
     * 空格 —— 这就是训练语料里样本的样子（同一篇文档里连续的句子，句间一个空格）。
     *
     * <p>切句用的是 {@link SentenceRules}，和语料构建共用同一份规则。两边不一致
     * 的症状不是报错，是"模型好像变笨了"，那是最难查的一类。
     */
    /** 当前上文词序列。测试用。 */
    int[] contextTokensForTest() {
        return contextTokens();
    }

    private int[] contextTokens() {
        List<String> sentences = SentenceRules.window(precedingText, ModelConfig.MAX_SENTENCES);
        if (sentences.isEmpty()) {
            // 前面一个字都没有（刚点进输入框，或者光标停在行首）。
            //
            // 这里**不**塞一个空格当起点：语料里空格只出现在句与句之间，"开头就是
            // 空格"是模型没见过的输入，它给出的分不可靠 —— 实测会让打 w 的第一名
            // 从「我」变成「为」，也会把无上下文时的排序质量从纯词频的 86.4% 拉低到
            // 79.0%。没有上文就让它不表态，顺序完全交给词频。
            return new int[0];
        }
        StringBuilder joined = new StringBuilder();
        for (String sentence : sentences) {
            if (joined.length() > 0) {
                joined.append(' ');
            }
            joined.append(sentence);
        }
        return vocab.charsOf(joined.toString());
    }

    /** 用户自己长出来的词条。 */
    public UserDictionary userDictionary() {
        return userDict;
    }

    /** 导入用户词库并重建音节树，让新词条马上能被混拼命中。 */
    public void importUserDictionary(Reader reader) throws IOException {
        userDict.load(reader);
        rebuildTrie();
        decoder.invalidate();
    }

    /**
     * 注入一份领域词表（每行 `拼音<TAB>词<TAB>词频`）。
     *
     * <p>为什么不直接并进 {@code pinyin.dict}：模型的 {@code vocabHash} 是按
     * **单字**词频算的，而重建词库会重新截断六万条，单字表跟着变，模型当场拒绝
     * 加载（实测报错 "模型权重和当前 token 表对不上"）。领域词全是多字词条，
     * 不该碰单字表，所以走这条运行时通道：词进了音节树，简拼和全拼都能查到，
     * 模型一个权重都不用重训。
     *
     * <p>词条插进音节树之后，{@code dict.exact} 查不到它们，但候选池是靠
     * 音节树命中收进来的（见 {@code addToPool}），所以照常参与排序。
     * 词频由调用方给，必须高于通用词的常见量级，否则两个字母的简拼底下
     * 有几百个词，它排不进去。
     *
     * @param reader 词表，每行 `拼音<TAB>词<TAB>词频`；行首 # 是注释
     * @return 实际插进去多少条
     */
    public int importDomainWords(Reader reader) throws IOException {
        List<String[]> rows = new ArrayList<>();
        BufferedReader in = new BufferedReader(reader);
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isEmpty() || line.charAt(0) == '#') {
                continue;
            }
            String[] parts = line.split("\t", -1);
            if (parts.length < 3) {
                continue;
            }
            String pinyin = parts[0].trim();
            String word = parts[1].trim();
            if (pinyin.isEmpty() || word.isEmpty()) {
                continue;
            }
            int freq;
            try {
                freq = Integer.parseInt(parts[2].trim());
            } catch (NumberFormatException e) {
                continue;
            }
            if (freq <= 0) {
                continue;
            }
            rows.add(new String[]{pinyin, word, String.valueOf(freq)});
        }
        domainWords.clear();
        domainWords.addAll(rows);
        rebuildTrie();
        decoder.invalidate();
        return rows.size();
    }

    /** 注入过的领域词条数（测试和诊断用）。 */
    public int domainWordCount() {
        return domainWords.size();
    }

    /**
     * 把在线学到的改动**增量**写出去，写完清空"改过的行"标记。
     *
     * <p>只写改动过的输出矩阵行：一次上屏通常只碰一行（208 个浮点 = 832 字节），
     * 而整份模型有 17.9 MB。这是"收键盘时才存"能成立的前提 —— 量小，写一次
     * 不心疼；量大的话只能靠防抖，又会丢数据。
     *
     * @return 写了多少行
     */
    public int saveOnlineDelta(OutputStream rawOut) throws IOException {
        Set<Integer> rows = ranker.changedRows();
        if (rows.isEmpty()) {
            return 0;
        }
        int written = OnlineModelStore.save(ranker, rows, rawOut);
        ranker.clearChangedRows();
        return written;
    }

    /**
     * 新模型（带拼音的那个）的增量保存。
     *
     * <p>和老模型分开存：两者改动的是各自的输出层，行号含义不一样（一个按词级
     * 字表，一个按拼音模型字表），混在一个文件里读回来会互相覆盖。
     *
     * @return 写了多少行；没学到东西返回 0（调用方据此决定不落盘）
     */
    public int savePinyinDelta(OutputStream rawOut) throws IOException {
        if (pinyinDecoderForSave == null || pinyinDecoderForSave.changedRows().isEmpty()) {
            return 0;
        }
        int written = pinyinDecoderForSave.saveDelta(rawOut);
        pinyinDecoderForSave.clearChangedRows();
        return written;
    }

    /** 新模型学到的增量，启动时覆盖到出厂权重上。 */
    public int loadPinyinDelta(InputStream in) throws IOException {
        if (pinyinDecoderForSave == null) {
            return 0;
        }
        int applied = pinyinDecoderForSave.loadDelta(in);
        pinyinDecoderForSave.clearChangedRows();
        return applied;
    }

    /** 音节树，给测试和诊断用。 */
    public PinyinTrie trie() {
        return trie;
    }

    public NeuralRanker ranker() {
        return ranker;
    }

    public AppSlots appSlots() {
        return appSlots;
    }

    /** 带拼音的解码器，给测试和诊断用；没挂模型时是 null。 */
    public PinyinDecoder pinyinDecoderForTest() {
        return pinyinDecoder;
    }

    public Vocabulary vocabulary() {
        return vocab;
    }

    public PinyinDict dict() {
        return dict;
    }

    /** 字格解码器，给测试和诊断用。 */
    public SentenceDecoder decoder() {
        return decoder;
    }

    /** 模型分的默认权重。评估排序质量时用它当基准。 */
    public static final float DEFAULT_MODEL_WEIGHT = SentenceDecoder.DEFAULT_MODEL_WEIGHT;

    /** 调模型分的权重。调成 0 就是"纯词频"的基线，评估排序时用得上。 */
    public void setModelWeight(float weight) {
        decoder.setModelWeight(weight);
    }

    public float modelWeight() {
        return decoder.modelWeight();
    }

    /** 自上次落盘以来有没有学到新东西。 */
    public boolean isDirty() {
        return dirty;
    }

    public void markClean() {
        dirty = false;
    }

    /** 上一次算出来的候选，负样本从这里取。 */
    public List<Candidate> lastCandidates() {
        return lastCandidates;
    }

    // ------------------------------------------------------------ 查询 ----

    /** 按默认上限取候选。 */
    public List<Candidate> candidates(String input) {
        return candidates(input, 200);
    }

    /** 算候选。input 是用户敲进来的原始字母串。 */
    public List<Candidate> candidates(String input, int limit) {
        return candidates(input, limit, false);
    }

    /**
     * 先出一版**不含模型**的候选，让界面立刻有事可显示。
     *
     * <p>完整候选要走拼音模型解码、旧模型打分、顺序精排，一次几十毫秒；这些
     * 东西只影响"排得准不准"，不影响"有没有得选"。词库命中和组合拼接都是纯
     * 查表，几毫秒就能给出第一批。所以界面先画这一版，模型算完再整批替换。
     *
     * <p>跳过的三块：字格解码（旧）、拼音模型整句解码（新）、以及两次模型打分。
     * 留下的都是词库本地的路：精确、前缀、音节树（含容错）、邻键、组合。
     *
     * @param input 用户敲进来的原始字母串
     * @param limit 最多给几条
     */
    public List<Candidate> candidatesFast(String input, int limit) {
        return candidates(input, limit, true);
    }

    /**
     * 开关模型。关掉之后所有候选入口都只走词库查表和组合拼接，
     * 不再跑字格解码和拼音模型前向。
     */
    public void setModelEnabled(boolean enabled) {
        this.modelEnabled = enabled;
    }

    public boolean isModelEnabled() {
        return modelEnabled;
    }

    private List<Candidate> candidates(String input, int limit, boolean skipModel) {
        // 总开关关掉时一律按 fast 版算：两条解码路径（旧的字格 beam、新的拼音
        // 模型整串前向）都不跑。放在引擎里而不是界面里，是因为"取候选"有好几条
        // 入口，界面各自判断一定会漏掉一条。
        if (!modelEnabled) {
            skipModel = true;
        }
        if (input == null || input.isEmpty() || limit <= 0) {
            lastCandidates = Collections.emptyList();
            return lastCandidates;
        }
        String normalized = input.toLowerCase(Locale.ROOT);
        // 解码器和后面那一步打分用的是同一段上文：已经上屏的文本里最后几句。
        // 原来这里只拿"上一个词"（最多几个 token），那是 6 字窗口时代的做法 ——
        // 新模型的窗口是按句算的，最多三句。
        int[] seed = contextTokens();

        Map<String, Match> pool = new LinkedHashMap<>();
        if (profiling) {
            phaseMark = System.nanoTime();
        }
        List<List<String>> paths = segmenter.segment(normalized, PATH_LIMIT);
        tick(0);

        // 英文候选**最先入池**，顺序不能挪到后面去。
        //
        // 它曾经摆在拼音那几条路之后，结果打 `dsh` 一个候选都看不见：dsh 作为
        // 首字母简拼（d-s-h）能匹配到上千个中文词，池子先被它们填满到 MAX_POOL，
        // 轮到英文时 `pool.size() >= MAX_POOL` 直接返回，dsh 根本没进去。
        // 而 `yyds` 一直是好的 —— 它切不出合法音节，拼音那条路一个候选都没有，
        // 池子是空的，英文自然进得去。同一段代码两种表现，差别全在池满不满。
        //
        // 英文命中最多 ENGLISH_LIMIT 条，先占位对拼音候选的影响可以忽略。
        if (english != null && isAsciiLetters(normalized)) {
            addEnglish(pool, normalized);
        }

        // 全拼：每一种切法都试一遍。同一个词被多种切法命中时留匹配质量高的那个。
        for (List<String> way : paths) {
            String key = String.join("'", way);
            List<PinyinDict.Entry> exact = dict.exact(key);
            for (int i = 0; i < exact.size() && i < EXACT_PER_PATH; i++) {
                addToPool(pool, exact.get(i), 1.0f, true, normalized.length());
            }
            List<PinyinDict.Entry> longer = dict.prefix(key);
            for (int i = 0; i < longer.size() && i < PREFIX_PER_PATH; i++) {
                addToPool(pool, longer.get(i), 0.9f, false, normalized.length());
            }
        }
        tick(1);

        // 超长输入：按最大音节数从长到短查词。
        //
        // 用户的口径：「输入很长的内容不是要输入法把所有输入都计算成词，而是最大
        // 音节数量查词，从多到少查到有词，而不是输入很多查不到就只剩单子」。
        //
        // 原来的路是"把整串输入切成几种音节序列，再拿每一种去查词库"——整串必须
        // 被解释完才轮到候选，一旦最后几个音节没有词，前面那些明明命中的词也
        // 跟着被当成"没对上整串"。这里单独补一条：从开头按音节往下走，先试能
        // 取到的最长词（最多六个音节），取不到再退一个音节，第一个查到词的
        // 长度就是答案。它和词级路径共用同一个候选池，不会重复。
        List<String> longestPrefixWords = addLongestPrefixWords(pool, normalized);

        // 混拼 + 容错 + 半截命中。
        // 音节树会在**每个音节边界**把挂着的词收下来，所以打 nihao 的时候
        // 除了完整的「你好」，也会给出只吃了前两个字母的「你」。
        for (PinyinTrie.Match match : trie.match(normalized, TRIE_LIMIT, MAX_FUZZY_ERRORS)) {
            addToPool(pool, match.word, match.pinyin, match.freq, match.quality,
                    match.complete, match.fuzzy(), match.consumed);
        }

        // **错误拼音索引**：直接查表，把"打错了的输入"对应的词捞回来。
        //
        // 为什么单开这一条：上面音节树那条路是"搜索"，受 search 预算限制，
        // 简拼错一个键的召回实测是 0；邻键纠错那条虽然也是纠错，但它是把整串
        // 逐字母替换后再走一遍搜索，代价高、收得也少。
        //
        // 索引是 O(1) 哈希查表（实测一次 10 微秒），专门覆盖两种最常见的手滑：
        // 全打首字母时错一个键（yg → ug）、两字母音节内错一个键（bi'ru → gi'ru）。
        // 范围是用户定的，别自己扩大：不收多打、不收少打、不收长音节替换。
        if (typoIndex != null && isAsciiLetters(normalized) && !hasExactInPool(pool)) {
            List<String> hits = typoIndex.lookup(normalized);

            List<String> hitPinyin = typoIndex.lookupPinyin(normalized);
            for (int i = 0; i < hits.size() && i < TYPO_INDEX_LIMIT; i++) {
                String word = hits.get(i);
                String py = i < hitPinyin.size() ? hitPinyin.get(i) : "";
                int freq = dict.freqOf(py, word);
                // **complete 给 true、fuzzy 给 false**，两条都踩过坑。
                //
                // complete 是排序的**第一关键字**（complete 的排在没打完的前面），
                // 比分数还靠前。一开始给 false，结果「一个」算出来的分数 5.886 是
                // 全场最高，却排在 673 个"打完了"的候选后面，最后被截掉 ——
                // 索引等于白建。它本来就是打完了的：yf 正是「一个」的完整简拼。
                //
                // fuzzy 给 false：那会让 putMadeBehind 把它挪出第一屏，
                // 而 13 位之后又被段位规则限制成"只有 13~25 能出词"，几十个
                // 词抢不过来。查表命中的是词库里确有其词的条目，不是"猜"；
                // 真正"猜"的是容错切分那种。
                //
                // quality 仍打折，让它排在人**打对了**的候选之后（档位上见
                // Match.indexed 与 candidateOrder）。
                addToPool(pool, word, py, freq, TYPO_INDEX_QUALITY, true, false,
                        normalized.length(), /*indexed=*/true);
            }
        }

        // 键盘邻键纠错：短输入时，把每个字母依次换成键盘上挨着的键再试一遍。
        //
        // 打 ww 很可能是想打 we（w 和 e 紧挨着），而 we 能出「为」「位」这一批。
        // 只做"换一个字母"，而且换的是真正相邻的键 —— 隔一个键的误触概率低得多，
        // 都算上候选会被似是而非的东西淹掉。
        if (normalized.length() <= NEIGHBOR_EXPAND_MAX_LEN && isAsciiLetters(normalized)) {
            for (String variant : neighborVariants(normalized)) {
                for (PinyinTrie.Match match
                        : trie.match(variant, TRIE_LIMIT, MAX_FUZZY_ERRORS)) {
                    // 注意这里 complete 一律给 false：变体自己可能打完了，但对
                    // 用户真正敲的那串输入来说并没有。标成 true 的话，打 ww 时
                    // 猜出来的「为」会排到直接匹配的「我」前面去。
                    addToPool(pool, match.word, match.pinyin, match.freq,
                            match.quality * NEIGHBOR_PENALTY, false, true, match.consumed);
                }
            }
        }
        tick(2);

        // 组合：把几个词接起来凑满整串输入 —— **只作为可达性兜底**。
        //
        // 它和字格解码解释的是同一串输入，但两条路的分数不是一把尺子：组合那套是
        // "各段词频之和减罚分"，落在 +6 上下；字格的是对数概率，落在 -20 上下。
        // 摆在同一个池子里按分数比大小，"名天我要去公司"会压住解码器辛苦挑出来的
        // 「明天我要去公司」—— 这正是上一版实测到的现象，当时的选择是把组合整个
        // 关掉，但那又走到另一个极端：打 `yidou` 时「一抖」两个字都常见、都不是词，
        // 字格解会因为「一逗」「一都」的上下文分更高而把它挤出候选名额，用户
        // 想要的那条就此消失。
        //
        // 现在的分工：字格解码负责"排得对不对"（decoded 标记，同档里排在前面），
        // 组合负责"有没有"（排在字格解之后，但仍然在半截候选之前）。
        addComposed(pool, paths, normalized);
        tick(3);

        // 字格整句解码：把整串输入解释成一个字序列。
        //
        // 这是长句的来源 —— `wysdshzge` 这种情况词级路径给不出一整句，只能给一串
        // 半截候选，用户得逐字选；字格直接把「我要说的是这个」摆出来。
        //
        // **单音节全拼不跑。** 一次解码前向是这条路上唯一贵的部分（桌面 30~94
        // 毫秒，还要按切法数乘），而打一个音节时词库已经把这个音节底下所有字
        // 都摆出来了，解码只在重复它们。半个字的差别：切不出来的串（简拼、
        // 末尾半截、带错）照旧要跑 —— 那些正是词库给不出一整句的情况。
        if (!skipModel) {
            boolean fullPinyin = !paths.isEmpty();
            int syllables = fullPinyin ? paths.get(0).size() : 0;
            // 两个音节且词库已经整条盖住时也不跑：这时解码能给的只有"被准入
            // 规则挡掉的那个模型首选"（mingtian → 命天），而用户要的是别让
            // 常见词等一次前向。词库没盖住的两个音节照跑（yidou 这种）。
            boolean covered = exactCovered(pool, normalized);
            if (fullPinyin && syllables >= LONG_CHAIN_SYLLABLES) {
                // 长句只走逐字拼接，而且只出一条候选：整串 beam 会给几十条
                // "看着都像话"的长句，摆满候选栏反而更挑不出来，选错一次还要
                // 整段删掉。拼接遇到没把握的字就断在前一个字（见 decodeChain）。
                addChainDecoded(pool, normalized, input, seed);
            } else if (!fullPinyin || syllables >= DECODE_MIN_SYLLABLES
                    || (syllables == 2 && !covered)) {
                if (pinyinDecoder != null) {
                    addPinyinDecoded(pool, normalized, input, seed);
                } else {
                    addDecoded(pool, normalized, seed);
                }
            }
        }
        tick(4);

        // 一条都没匹配上，说明拼音还没打完（"niha" 这种），
        // 就把所有能从它凑出音节的词按词频兜出来
        if (pool.isEmpty()) {
            List<PinyinDict.Entry> partial = dict.partial(normalized);
            for (int i = 0; i < partial.size() && i < PARTIAL_LIMIT; i++) {
                addToPool(pool, partial.get(i), 0.4f, false, normalized.length());
            }
        }

        // 英文候选已经在最前面入过池了（见上面的说明）。

        if (pool.isEmpty()) {
            lastCandidates = Collections.emptyList();
            return lastCandidates;
        }

        int slot = appSlots.slotFor(packageName);
        NeuralRanker.Context ctx = ranker.context(seed);

        List<Match> ordered = new ArrayList<>(pool.values());
        int count = ordered.size();
        // 打分时要问账本"这个词最近有多常用"，顺便让它把久不用该扣的扣掉
        long now = System.currentTimeMillis();

        // 池里有没有"整条精确命中词库"的候选。解码器给的短串只在**没有**的时候
        // 才允许出现（见下面那段准入说明）。
        boolean anyExactForInput = false;
        boolean exactLearned = false;
        int strongestExactFreq = 0;
        for (Match match : ordered) {
            if (!match.composed && !match.decoded && !match.fuzzy
                    && match.consumed == normalized.length()) {
                anyExactForInput = true;
                strongestExactFreq = Math.max(strongestExactFreq, match.freq);
                if (learning.decayedUse(match.word, now) > 0) {
                    exactLearned = true;
                }
            }
        }
        int decodedShortUsed = 0;

        // 模型分先算成原始 logits，再**在候选集合内**做一次 softmax 归一化。
        //
        // 这一步很关键。模型训练时学的是"在全部 token 里下一个是谁"，可这里要在
        // 候选那几十个词之间排序 —— 直接把全局 logits 加进总分，等于拿一把按全局
        // 分布刻的尺子去量一小撮候选，会把词频信号搅乱。归一化之后它才只影响
        // 候选之间的相对次序。
        float[] logits = new float[count];
        float maxLogit = Float.NEGATIVE_INFINITY;
        if (!skipModel) {
            int prevToken = seed.length == 0 ? -1 : seed[seed.length - 1];
            boolean useBigram = isBigramRanking();
            for (int i = 0; i < count; i++) {
                logits[i] = useBigram
                        ? bigramScoreWord(prevToken, ordered.get(i).word)
                        : scoreWord(ctx, ordered.get(i).word);
                if (logits[i] > maxLogit) {
                    maxLogit = logits[i];
                }
            }
        }
        float sumExp = 0f;
        for (float value : logits) {
            sumExp += (float) Math.exp(value - maxLogit);
        }
        boolean usableLogits = !skipModel && sumExp > 0f;
        float logSumExp = usableLogits ? maxLogit + (float) Math.log(sumExp) : 0f;
        float effectiveModelWeight = decoder.modelWeight() * singleSyllableBoost(normalized);

        List<Candidate> scored = new ArrayList<>(count);
        // 模型最可能、但被准入规则挡掉的那个解码候选。
        //
        // 用户的要求：「把 AI 输出的最可能的那个、但不在可能出现的候选里面的那个字
        // 放到大概第 6 个候选」。留一个兜底位置，是为了不让"过滤规则"把模型最想
        // 给的那个答案彻底吞掉 —— 它可能不对，但至少让用户看得到。
        Match fallbackMatch = null;
        float fallbackTotal = Float.NEGATIVE_INFINITY;        // 旧版模型分记在这里。精排时会把它换掉，得知道原来加了多少。
        Map<String, Float> oldModelScores = new HashMap<>(count * 2);
        for (int i = 0; i < count; i++) {
            Match match = ordered.get(i);
            // 每个词的分都由同一件事决定：**基础词频 + 用出来的分**。
            //
            // 基础词频：内置词来自词库；用户词出生就带一个高于绝大多数内置词的
            // 基础值（见 UserDictionary.BASE_FREQ），所以刚造出来的词一眼可见，
            // 不用去几百个候选后面翻。
            //
            // 用出来的分：每上屏一次加 USE_STEP，久不用的按天减档（衰减在
            // LearningStore.decayedUse 里惰性做，只减这部分，基础词频一分不动）。
            // 于是用户反复用的内置词会自己涨上去、把自造词超过去 —— 位置是挣来的，
            // 不是靠一笔固定的加成占住的。
            //
            // 组合候选和整句候选的"词频"不是查出来的次数，而是等效 log 值，由各自
            // 那条路算好塞在 logScoreOverride 里，它们不适用上面这一套。
            float dictScore;
            if (Float.isNaN(match.logScoreOverride)) {
                float effectiveFreq = match.freq
                        + USE_STEP * learning.decayedUse(match.word, now);
                dictScore = W_DICT * (float) Math.log(1 + effectiveFreq);
            } else {
                dictScore = W_DICT * match.logScoreOverride;
            }
            float modelScore = 0f;
            if (usableLogits && !match.english && !match.decoded) {
                // log-softmax：候选集合内的对数概率，范围大致是 [-log(候选数), 0]
                //
                // 英文候选跳过这一项：模型对 dsh 这种字母序列没有可靠估计，
                // 硬加进去会把它的分数拉低十几分、直接掉出候选栏
                // （见 Match.english 的说明）。
                //
                // **字格解码候选也跳过。** 它的分数（logScoreOverride）已经是解码器
                // 按字逐位算出来的对数概率，里面含着一份模型分；这里再用整词打分
                // 等于把模型算了两次，而整词打分是在问"给定上文，下一个 token 是
                // 这个词吗" —— 模型训练时从没见过一整句作为一个 token，这个量对
                // 长句没有意义。实测双重计分时 `mingtianwoyaoqugongsi` 的第一位是
                // 「鸣天我要去公司」，原句被顶到第 14 位；跳过之后原句回到第 1 位。
                modelScore = effectiveModelWeight * (logits[i] - logSumExp);
                // 只有真的加过模型分的候选才登记。英文候选不进这张表 ——
                // 精排看到它不在表里就知道"这条不该动"。
                oldModelScores.put(match.word, modelScore);
            }
            float appBoost = learning.appBoost(packageName, match.word);            float corrBoost = learning.correctionBoost(precedingText, normalized, match.word);
            float rejBoost = learning.rejectionBoost(precedingText, normalized, match.word);
            // 这个输入串以前就拼错过、而且救回的就是这个词 —— 直接给一笔加成，
            // 不必再靠容错的折扣价去和精确候选抢位置
            float fixBoost = learning.inputFixBoost(normalized, match.word);
            // 常用字档位：只给**单字**候选加（词有整词匹配和词频那一套，不该被
            // 单字的档位搅和），也只给进了常用字表的字加。
            float commonBoost = match.word.length() == 1
                    ? W_COMMON * CommonChars.tierOf(match.word.charAt(0)) : 0f;

            float total = dictScore + modelScore
                    + commonBoost
                    + W_APP * appBoost
                    + W_FIX * fixBoost
                    + W_CORRECTION * (corrBoost + rejBoost)
                    + (float) Math.log(match.quality);
            boolean learntCandidate = corrBoost > 0f || fixBoost > 0f;
            // ---- 短候选的准入 ----
            //
            // 用户的口径（两次说过，第一次是条件句，第二次是它没生效）：
            // **"4 个字以内的不在词库的不能作为候选。"** 上一版把它放宽成"每一段
            // 是词库的词就行"，放行的正是「美股安息」「吃饭爱你」「以及那个」这类
            // 组合 —— 每一段确实都是词，整条却不成话。用户看到的就是"很多不存在的
            // 词或短语被当成候选打出来"。
            //
            // 现在照字面做：2 到 4 个字，**整条**必须是词库里的一条（或者用户自己
            // 教过的词），而且要**在它自己那个读音下**是词条 —— 只问"认不认识这个
            // 词"是不够的：用户造的「报单」记在 bao'dan 下，打 baoshan 时按字拼一遍
            // 也会得到「报单」，那种串必须被挡住，否则用户会以为自己的词记错了。
            //
            // 只管"拼出来的"和"解出来的"两类：词库精确命中的本来就是词；容错候选
            // （konge 的「空格」）是"打错了一个字母，去词库里找最近的词"，它天生
            // 不在输入的读音下，套这条会把它一起砍掉。
            //
            // 单字不在这里管 —— 单字候选本来就来自词库，逐字选的时候需要它。
            //
            // 代价：「今天天气」这种"由两个真词拼出来的四字短句"也不再出现在候选里。
            // 这是用户明确要的取舍，不是漏掉 —— 想要它，分开打两个字就是了。
            if (match.composed && !match.decoded && !learntCandidate
                    && match.word.length() >= 2
                    && match.word.length() <= SHORT_MADE_MAX_LEN
                    && !isDictionaryEntryFor(match)) {
                continue;
            }
            // ---- 汉字-字母-汉字交替的候选 ----
            //
            // 逐字母解码在长输入上会产出「之后oong股oo」这种串：几个字母解得出字、
            // 中间几个解不出，就原样留在汉字中间。它不是词，用户看到的是一行乱码。
            // 真机实测：打 zhoongguoo，候选栏第 2、3 位就是「之后oong股oo」「最后oong股oo」。
            //
            // 只砍"字母夹在**两个汉字之间**"这一种形态：「你好dsh」这种字母在末尾的
            // 中英混排要留着（1.0.95 起就有这条通路），纯英文候选也不受影响。
            if (match.decoded && hasLettersBetweenHanzi(match.word)) {
                if (total > fallbackTotal) {
                    fallbackMatch = match;
                    fallbackTotal = total;
                }
                continue;
            }
            // ---- 解码器给的短串 ----
            //
            // 用户报的是「打 zhuanguoqu 想要转过去，候选里却几乎只有 zhuang 的字」。
            // 「转过去」词库里没有，也不是三个词拼出来的，它只可能来自整句解码 ——
            // 可上面那条"4 个字以内必须整条在词库"连解码候选一起砍了，用户于是
            // 永远看不到它。
            //
            // 解码候选和"把单字摞起来"是两回事：它是模型按顺序逐位选出来的，
            // 和 1.0.65 要挡的「副股阿」不是一条路。但也不能无条件放：实测放开之后
            // `mingtian` 会冒出「名田」「命天」、`xianzai` 冒出「见在」、`zhege`
            // 冒出「这歌」—— 这些输入本来就有精确的词库词（明天／现在／这个），
            // 解码器那条"猜"的路根本不该来抢位置。
            //
            // 所以判据是：**池里没有整条精确命中词库的候选时，才让解码器说话**，
            // 而且最多给 {@link #DECODED_SHORT_QUOTA} 条。
            if (match.decoded && match.word.length() >= 2
                    && match.word.length() <= SHORT_MADE_MAX_LEN) {
                // **词库能拼出来的短串不给解码器兜底。**
                // 「今天天气」= 今天 + 天气，两段都是词库真词，它本该走组合那条路；
                // 而组合在四字以内必须整条在词库（上面那条铁律），所以它本来就不该
                // 成为候选，解码器也不该给它开后门。这条是剪枝修好之后暴露出来的：
                // 长输入开始稳定解出完整解，「今天天气」「今天天启」就跟着涌进来。
                //
                // 「转过去」不会受影响：转、过、去 三个都是单字，isAllDictionaryWords
                // 要求每一段至少两个字，它切不动 —— 而那正是用户点名要的那条候选。
                // 不进兜底位：兜底是留给"模型最想给、被别的规则误伤"的候选，
                // 而「今天天气」是用户明确点名要挡的一类（四字以内整条不在词库）。
                if (isAllDictionaryWords(match.word)) {
                    continue;
                }
                if (anyExactForInput || decodedShortUsed >= DECODED_SHORT_QUOTA) {
                    // 被挡掉的里面，分数最高的那个留作兜底（见 fallbackMatch）
                    if (total > fallbackTotal) {
                        fallbackMatch = match;
                        fallbackTotal = total;
                    }
                    continue;
                }
                decodedShortUsed++;
            }
            // 超过四个字的**拼出来的**串（按词接龙那条路）：每一段都得是词库里的词，
            // 不能拿单字摞成长串。「名提按我要去公司」这种就是这么被挡掉的。
            //
            // **整句解码必须排除在外**：解码候选身上 composed 和 decoded 两个旗标
            // 都是真的（见字格解码那一段），不排除的话中文长句会被这条判据一起砍掉,
            // 用户打 mingtianwoyaoqugongsi 就再也拿不到「明天我要去公司」了。
            if (match.composed && !match.decoded && !learntCandidate
                    && match.word.length() > SHORT_MADE_MAX_LEN
                    && !isAllDictionaryWords(match.word)) {
                continue;
            }
            scored.add(new Candidate(match.word, match.pinyin, total,
                    corrBoost > 0f, appBoost > 0.5f, match.complete, match.fuzzy,
                    match.consumed, match.composed, match.decoded,
                    learntCandidate, match.modelAverage, match.indexed));
        }

        tick(5);
        scored.sort(candidateOrder(normalized));
        if (!skipModel) {
            scored = refineWithSequentialModel(ctx, scored, normalized,
                    effectiveModelWeight, oldModelScores);
        }
        if (isShortSpelledOut(paths)) {
            scored = putMadeBehind(scored, normalized, hasExactCandidate(scored));
        } else {
            scored = putLongDecodedBehind(scored);
        }
        // 两个音节、词库里没有整串精确词时，把第一个音节的单字提前。
        //
        // 用户的现场：打「jinwu」想要「金乌」，词库里没有这个词，得先选「金」；
        // 可「金」排在「进屋」「进」这些词和字后面，要翻。而单打「jin」时它就在
        // 第二。差别不是词频对不对 —— 「进」本来就比「金」常用 —— 而是"逐字选"
        // 这个动作在最前面被整串词挡了一道。
        //
        // 所以这里只动两音节、且没有整串精确词的输入：把第一音节的两个字提到最前，
        // 后面的词与纠错词一个不丢，只是让位。有整串精确词时（nihao → 你好）
        // 一律不动 —— 那种输入用户要的是词，不是字。
        // 已经排在前三、又是用户学过（选过）的词，一律不让位 —— 用户教过一次的
        // 结果必须站得住，不能因为出厂词频低又被首音节的字挤下去。
        boolean learnedNearTop = false;
        for (int i = 0; i < Math.min(3, scored.size()); i++) {
            if (learning.decayedUse(scored.get(i).word, now) > 0) {
                learnedNearTop = true;
                break;
            }
        }
        if (paths.size() == 1 && paths.get(0).size() == 2 && !exactLearned && !learnedNearTop
                && (!anyExactForInput || strongestExactFreq < WEAK_EXACT_FREQ)) {
            scored = putFirstSyllableAhead(scored, normalized);
        }
        // 最长音节数命中的词排到前面。
        //
        // 用户的口径：「最大音节数量查词，从多到少查到有词」。打 zhegela 时，
        // 最长能对上的词是「这个」（吃了 zhe'ge 两段）。可排序规则里有一条
        // "半截候选按吃掉的长度离开头那一段越近越靠前" —— 那条是为逐字挑字
        // 准备的，多字词套上它就被一堆只吃 zhe 的简拼词压到四十名开外。
        // 词覆盖的段数越多说明越该先看到，所以这里把这类词直接提到最前
        // （已经整句解出来的长输入不动，见下面 longSentenceCovered）。
        boolean longSentenceCovered = false;
        for (Candidate candidate : scored) {
            // 整条打完的候选（整句解码、词库/自造词整条命中）本来就该站第一，
            // 这时把"打到一半"的词提到前面是抢位置：打 mingtianwo 要的是
            // 「明天我」，不是第一段「明天」。
            if (candidate.complete
                    || (candidate.decoded && candidate.consumed == normalized.length())) {
                longSentenceCovered = true;
            }
        }
        if (!longestPrefixWords.isEmpty() && !longSentenceCovered) {
            List<Candidate> promoted = new ArrayList<>();
            List<Candidate> rest = new ArrayList<>(scored.size());
            for (Candidate candidate : scored) {
                if (!candidate.complete && longestPrefixWords.contains(candidate.word)) {
                    promoted.add(candidate);
                } else {
                    rest.add(candidate);
                }
            }
            if (!promoted.isEmpty()) {
                promoted.addAll(rest);
                scored = promoted;
            }
        }
        // 兜底位置：模型最可能但被准入规则挡掉的那个解码候选，放到第 6 位。
        //
        // 只放一个，而且只在它确实不在候选里时放。位置固定在第 6 位（下标 5）：
        // 太前会抢掉真正对的候选，太后用户又翻不到。候选不够长时就追加到末尾。
        if (fallbackMatch != null) {
            boolean present = false;
            for (Candidate existing : scored) {
                if (existing.word.equals(fallbackMatch.word)) {
                    present = true;
                    break;
                }
            }
            // 兜底候选绕过了所有准入规则，所以这里必须自己把两道关：
            //
            //   1. 读音要对得上。解码候选的 pinyin 字段存的是"用户敲的那一串"，
            //      拿它和输入比永远相等 —— 曾因此把「报单」放进了 baoshan 的候选
            //      （报单读 bao'dan）。按字反推拼音再比才拦得住。
            //   2. 不能是用户自己造的词条。用户长按移除过它，兜底不该又把它放回来。
            if (!present && readingMatchesInput(fallbackMatch.word, normalized)
                    && !userDict.contains(fallbackMatch.pinyin, fallbackMatch.word)
                    && !forgottenWords.contains(fallbackMatch.word)) {
                Candidate fallback = new Candidate(fallbackMatch.word, fallbackMatch.pinyin,
                        fallbackTotal, false, false, fallbackMatch.complete, fallbackMatch.fuzzy,
                        fallbackMatch.consumed, fallbackMatch.composed, fallbackMatch.decoded,
                        false, fallbackMatch.modelAverage);
                int fallbackSlot = Math.min(FALLBACK_SLOT, scored.size());
                scored.add(fallbackSlot, fallback);
            }
        }
        // 模型关掉时只留词库里真有的词。两种都要去掉：
        //   · decoded —— 模型/字格解码出来的整句；
        //   · composed —— 把几个词接起来拼的长串（实测关掉模型后
        //     「明天我要去公司」就是靠"明天+我要+去+公司"拼出来的，
        //     它不是词库里的词，却排在第一位，纯词库不该有这种东西）。
        if (!modelEnabled && !scored.isEmpty()) {
            List<Candidate> kept = new ArrayList<>(scored.size());
            for (Candidate candidate : scored) {
                if (!candidate.decoded && !candidate.composed) {
                    kept.add(candidate);
                }
            }
            scored = kept;
        }
        // 单个字母不进候选栏。
        //
        // 用户的原话是"把单个字母从候选里面移除去"。英文词表里有 a / i 这类
        // 单字母词，它们作为"候选"没有任何选择价值 —— 用户要打的就是一个字母时
        // 会直接按字母键上屏，不会翻候选栏找一个 "a"。留着只会占掉候选位、
        // 还要在排序里跟汉字抢位置。多字母的英文词（dsh / python）保留。
        scored = dropSingleLetters(scored);
        // 第 6 位之后交给候选重排器。前五个（词库、词频、用户学习、现有模型分
        // 一起定出来的）一条都不动 —— 它只负责"后面那些谁更靠前"。
        // 重排器只在"有够长上文"时才生效。
        //
        // 实测（1992 个字、无上下文）：让它排序会把前 20 覆盖率从 98.9% 拖到
        // 69.1% —— 没有上文时它没有任何判断依据，只能按词的常见程度瞎排。
        // 用户的口径是「只在前 5 或 8 个字的上文下重排」，这里取 5 个字。
        if (candidateReranker != null && scored.size() > 2
                && seed.length >= RERANK_MIN_CONTEXT) {
            scored = rerankTail(scored, seed, normalized);
        }
        // 候选按段位整形：前 5 是模型/算法给的最佳候选，5~15 只放单字，
        // 15~25 可以出词，25 之后又只剩单字。
        //
        // 用户的口径是「前5是模型需要处理出来的最佳候选，后面的按常用字词频率
        // 来，5到15必须是单字，15到25可以有词，25以后只能是单字」。这么分的
        // 理由是想打字的人：前五个是"一次就选"的位置，需要词；接下来要逐字挑
        // 的时候，候选栏里混着词反而把字挡住；再往后翻的人又是在找词。
        // 长句候选只留一条。
        //
        // 用户的口径：「长句候选只需要一个」。整串解出来的句子常常有好几条
        // 只差一个字（明天我要去公司 / 明天我要去工时），摆两三条一模一样长的
        // 句子，用户反而不知道该点哪个；选错一次还要删一整段。第一条就是模型
        // 最看好的那条，后面的同长整句一律不留。
        if (!scored.isEmpty()) {
            boolean keptSentence = false;
            List<Candidate> filtered = new ArrayList<>(scored.size());
            for (Candidate candidate : scored) {
                boolean fullSentence = (candidate.decoded || candidate.composed)
                        && candidate.consumed == normalized.length()
                        && candidate.word.length() > 4;
                if (fullSentence) {
                    if (keptSentence) {
                        continue;
                    }
                    keptSentence = true;
                }
                filtered.add(candidate);
            }
            scored = filtered;
        }
        scored = applySegmentRules(scored);
        if (scored.size() > limit) {
            scored = new ArrayList<>(scored.subList(0, limit));
        }
        lastConfidence = computeConfidence(scored);
        tick(6);
        lastCandidates = scored;
        return scored;
    }

    /**
     * 输入只有一个完整的音节时，把模型分放大到两倍。
     *
     * <p>这是 1.0.103 扫权重扫出来的结论（engine/build/model-weight-scan.txt、
     * engine/build/char-context-report.txt）：单音节输入（`shi`、`tie`、`qu`）的
     * 候选全是同音字，"该选哪个"几乎只能靠上文判断，模型权重从 1 加到 2 让
     * 「第一候选就对」从 55.4% 提到 61.6%。
     *
     * <p>但同一个权重加到多音节输入上是有害的：词序报告里二字词第一名的比例
     * 从 88.6% 掉到 84.8% —— 词库里的真词被模型偏爱的组合挤下去了。所以只在
     * **单音节**上放大，多音节一个字节都不改。
     */
    private static float singleSyllableBoost(String input) {
        if (input == null || input.isEmpty() || input.indexOf('\'') >= 0) {
            return 1f;
        }
        return PinyinSyllables.isValid(input) ? 2f : 1f;
    }

    /**
     * 这一串汉字，按字反推出来的拼音能不能对上下面的输入。
     *
     * <p>兜底候选是从候选池里被过滤掉的那些捡回来的，它们身上的 pinyin 字段存的是
     * "用户敲的那一串"（解码候选就是这样），拿它和输入比永远相等。所以要按字反推：
     * 「报单」反推是 bao'dan，打 baoshan 时就对不上，不该兜底。
     *
     * <p>多音字会误判（charPinyin 只给最常用的那个读音），这是故意保守的 ——
     * 兜底本来就是个可有可无的位置，宁可少放一个，不能放一个读音都不对的。
     */
    private boolean readingMatchesInput(String word, String input) {
        if (word == null || word.isEmpty()) {
            return false;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < word.length(); i++) {
            String pinyin = dict.charPinyin(String.valueOf(word.charAt(i)));
            if (pinyin == null) {
                return false;
            }
            sb.append(pinyin);
        }
        return sb.toString().equals(input.replace("'", ""));
    }

    /**
     * 这一串里有没有"汉字 → **不是英文词**的字母段 → 汉字"的交替。
     *
     * <p>逐字母解码的产物就是这样：「之后oong股oo」里的 oong、oo 是解不出字的拼音
     * 碎片。而「我用python写程序」里的 python 是完整的英文词，那是正常的中英混排，
     * 必须留着 —— 第一次把规则写成"出现汉字-字母-汉字就砍"，当场把
     * 「中英混排的长句能解出整句」这条测试砍红了。
     *
     * <p>字母在末尾（「你好dsh」）或者开头（「dsh你好」）都不算，那是正常形态。
     */
    private boolean hasLettersBetweenHanzi(String word) {
        StringBuilder letters = new StringBuilder();
        boolean sawHanzi = false;
        for (int i = 0; i < word.length(); i++) {
            char c = word.charAt(i);
            if (c >= '\u4e00' && c <= '\u9fa5') {
                if (letters.length() > 0) {
                    // 字母段结束了，判断它是不是一个真正的英文词
                    if (!isKnownEnglishWord(letters.toString())) {
                        return true;
                    }
                    letters.setLength(0);
                }
                sawHanzi = true;
            } else if (sawHanzi && ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'))) {
                letters.append(c);
            }
        }
        return false;
    }

    /**
     * 这个字母段在不在内置英文词表里，且足够长到可信。
     *
     * <p>**长度必须至少 3 个字母。** 真机实测：打 `zhoongguoo`，候选第 2 位是
     * 「重on个股oo」—— 里面的 `on` 在英文词表里，于是被当成了正常的英文词放过去。
     * 可它其实是"oong"里解不出字的碎片。两三个字母的英文词（on / in / an / a）
     * 在逐字母解码的碎片里到处都是，拿词表判断反而放行了最典型的垃圾。
     *
     * <p>`python`、`dsh` 这种三个字母以上的是真英文词，保留。
     */
    private boolean isKnownEnglishWord(String letters) {
        return letters.length() >= MIN_ENGLISH_WORD_LEN
                && english != null
                && english.contains(letters.toLowerCase(Locale.ROOT));
    }

    /** 夹在汉字中间的字母段，至少这么长才当成英文词（见 isKnownEnglishWord）。 */
    private static final int MIN_ENGLISH_WORD_LEN = 3;

    /**
     * 用候选重排器把第 6 位之后按上下文重排。
     *
     * <p>只动到这个范围：前 {@link #RERANK_HEAD_KEEP} 个是"算法已经确定的"，
     * 再往后看到 {@link #RERANK_TAIL_LIMIT} 个为止。再往后的候选本来就要翻页，
     * 重排它们既慢又没人看。
     *
     * <p>含非汉字（英文词、中英混排）的候选跳过：重排器的词表里只有汉字和
     * 标点，硬塞进去只会得到没有意义的分数，还把字母当成了别的东西。
     */
    private List<Candidate> rerankTail(List<Candidate> list, int[] seed, String pinyin) {
        int from = Math.max(0, seed.length - RERANK_CONTEXT_LEN);
        StringBuilder context = new StringBuilder();
        for (int i = from; i < seed.length; i++) {
            String token = vocab.tokenOf(seed[i]);
            if (token != null && token.length() == 1) {
                context.append(token);
            }
        }
        // **模型直接给全序**，包括前五个 —— 不再"前 5 固定、第 6 位后重复一遍"。
        //
        // 用户后来的口径是：「这个不是在模型快了后就取消了，而是模型直接算顺序了
        // 吗」。模型（原生前向）现在一次 20 个候选只要几十毫秒，确实没必要再保留
        // "算法定前五"的妥协：候选顺序整条由模型给。
        //
        // 但"全部"受一次前向的代价限制：这个模型 3 层 208 维，序列长度是候选数的
        // 三倍左右，注意力按长度平方涨。实测（engine/build/rerank-cost.txt）桌面
        // 40 个候选 178 毫秒、100 个 474 毫秒，手机再乘 2~3。所以按 token 预算
        // 截断，超出的候选**不丢**，按原顺序接在后面。
        int budget = RERANK_TOKEN_BUDGET - context.length() - 1;
        int used = 0;
        List<String> words = new ArrayList<>();
        List<Integer> slots = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            String word = list.get(i).word;
            if (!isAllHanzi(word)) {
                continue;
            }
            int cost = word.length() + 1;
            if (!words.isEmpty() && used + cost > budget) {
                break;
            }
            used += cost;
            words.add(word);
            slots.add(i);
        }
        if (words.size() < 2) {
            return list;
        }
        // 拼音 + 引擎原分一起喂进去：
        //   · 拼音让它判断"这个候选和敲的字母对不对得上"；
        //   · 原分是"这个词有多常见"，词频表最清楚，不该让模型从零学。
        float[] engineScores = new float[words.size()];
        for (int i = 0; i < words.size(); i++) {
            engineScores[i] = list.get(slots.get(i)).score;
        }
        // 新的打分器优先；没挂就退回旧的（旧的是负收益，只留作回退）
        final float[] scores = scorerReranker != null
                ? scorerReranker.score(context.toString(), pinyin, words, engineScores)
                : candidateReranker.score(context.toString(), pinyin, words, engineScores);
        Integer[] order = new Integer[words.size()];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        // 稳定排序：分数一样时保持原来的次序，不制造"每次打同一个字顺序都不一样"
        java.util.Arrays.sort(order, (a, b) -> Float.compare(scores[b], scores[a]));

        boolean[] reranked = new boolean[list.size()];
        for (int slot : slots) {
            reranked[slot] = true;
        }
        List<Candidate> out = new ArrayList<>(list.size());
        for (int idx : order) {
            out.add(list.get(slots.get(idx)));
        }
        // 没参与排序的候选（英文、超出预算的）按原顺序接在最后：重排只改顺序，
        // 不能把任何一条候选弄丢。
        for (int i = 0; i < list.size(); i++) {
            if (!reranked[i]) {
                out.add(list.get(i));
            }
        }
        return out;
    }

    /**
     * 把第一个音节的单字提到最前（最多两个）。
     *
     * <p>只对"两音节、词库没有整串精确词"的输入生效，见调用处的说明。
     */
    private List<Candidate> putFirstSyllableAhead(List<Candidate> list, String input) {
        int first = PinyinSyllables.firstSegmentLength(input);
        if (first <= 0 || first >= input.length()) {
            return list;
        }
        List<Candidate> ahead = new ArrayList<>(2);
        List<Candidate> rest = new ArrayList<>(list.size());
        for (Candidate candidate : list) {
            boolean firstChar = !candidate.composed && !candidate.decoded
                    && candidate.consumed == first && candidate.word.length() == 1;
            if (firstChar && ahead.size() < 2) {
                ahead.add(candidate);
            } else {
                rest.add(candidate);
            }
        }
        if (ahead.isEmpty()) {
            return list;
        }
        List<Candidate> out = new ArrayList<>(list.size());
        out.addAll(ahead);
        out.addAll(rest);
        return out;
    }

    /** 前段位：这几条是"一次就选"的位置，允许是词。 */
    private static final int MODEL_HEAD = 5;
    /** 单字段位的结束下标（不含）：5~15 只放单字。 */
    private static final int CHAR_SEGMENT_END = 15;
    /** 可出词段位的结束下标（不含）：15~25 可以出词。 */
    private static final int WORD_SEGMENT_END = 25;

    /**
     * 候选按段位整形：前 5 条不动，5~15 只留单字，15~25 可以出词，25 之后
     * 又只剩单字。
     *
     * <p>段位内保持原来的先后次序 —— 排序本身（词频、用户使用、模型）已经定好
     * 了谁更靠前，这里只负责"这个位置能不能放词"。被单字段位挤出来的词顺延到
     * 15~25；那里也放不下的词就丢掉，因为用户明确要求 25 之后不许出词。
     */
    private static List<Candidate> applySegmentRules(List<Candidate> list) {
        if (list.size() <= MODEL_HEAD) {
            return list;
        }
        int n = list.size();
        boolean[] used = new boolean[n];
        List<Candidate> out = new ArrayList<>(n);
        for (int i = 0; i < MODEL_HEAD && i < n; i++) {
            out.add(list.get(i));
            used[i] = true;
        }
        // 5~15：只收单字。
        for (int i = MODEL_HEAD; i < n && out.size() < CHAR_SEGMENT_END; i++) {
            Candidate candidate = list.get(i);
            if (candidate.word.length() == 1) {
                out.add(candidate);
                used[i] = true;
            }
        }
        // 15~25：词和字都行，按原来的次序。单字区没填满时不许把词塞进去 ——
        // 宁可这一版候选少几条，也不能让词占到 5~15 的位置（用户口径是硬性的）。
        for (int i = MODEL_HEAD; i < n && out.size() < WORD_SEGMENT_END; i++) {
            if (!used[i]) {
                if (list.get(i).word.length() > 1 && out.size() < CHAR_SEGMENT_END) {
                    continue;
                }
                out.add(list.get(i));
                used[i] = true;
            }
        }
        // 25 之后：只收单字。
        for (int i = MODEL_HEAD; i < n; i++) {
            if (!used[i] && list.get(i).word.length() == 1) {
                out.add(list.get(i));
            }
        }
        return out;
    }

    /** 去掉"长度为 1 的 ASCII 字母"候选（a / i / o 这类），其余原样保留。 */
    private static List<Candidate> dropSingleLetters(List<Candidate> list) {
        List<Candidate> out = null;
        for (int i = 0; i < list.size(); i++) {
            String word = list.get(i).word;
            boolean singleLetter = word.length() == 1
                    && ((word.charAt(0) >= 'a' && word.charAt(0) <= 'z')
                    || (word.charAt(0) >= 'A' && word.charAt(0) <= 'Z'));
            if (singleLetter) {
                if (out == null) {
                    out = new ArrayList<>(list.subList(0, i));
                }
            } else if (out != null) {
                out.add(list.get(i));
            }
        }
        return out == null ? list : out;
    }

    private static boolean isAllHanzi(String word) {
        if (word == null || word.isEmpty()) {
            return false;
        }
        for (int i = 0; i < word.length(); i++) {
            char c = word.charAt(i);
            if (c < '\u4e00' || c > '\u9fa5') {
                return false;
            }
        }
        return true;
    }

    /**
     * 整串精确词的词频低于这个数，就当"它只是个凑巧同音的冷词"。
     *
     * <p>用户的现场：打 `jinwu` 想要「金乌」，词库里 jin'wu 只有「进屋」（词频 966），
     * 于是「金」被这个冷词挡在后面。低于三千的词就当没盖住这一串，让首音节的字
     * 先出来、冷词跟在后面 —— 它不丢，只是让位。高频词（`nihao` 的「你好」）不受
     * 影响，用户要的仍然是词。
     *
     * <p>**用户教过的词不在此列**：`konge` 打出「空格」并选过之后，它就该排第一，
     * 不能因为出厂词频低又被「空」挤下去。
     */
    private static final int WEAK_EXACT_FREQ = 3000;

    /** 重排器至少要看到这么多字的上文才启用（否则它没有判断依据）。 */
    private static final int RERANK_MIN_CONTEXT = 5;

    /** 前五个候选由算法定，重排器一条都不碰。 */
    private static final int RERANK_HEAD_KEEP = 5;

    /**
     * 一次重排最多吃多少 token（含上文与分隔符）。
     *
     * <p>120 大约对应 35 个二字词。按实测的耗时曲线定的：再往上，手机上的一次
     * 前向会超过 200 毫秒，而用户要的是"打一个音节就出候选"。超出的候选不丢，
     * 按原顺序接在重排结果后面。
     */
    private static final int RERANK_TOKEN_BUDGET = 120;

    /** 给重排器的上文最多几个字（训练时用的是 12 个字的真实上文）。 */
    private static final int RERANK_CONTEXT_LEN = 12;

    /**
     * 给"列表第 0 个候选"算一个校准过的概率。
     *
     * <p>这是借鉴 Jev 的第二件事：现有排序分不携带"我对不对"的信息（ECE 0.2030，
     * 分差对错对的 AUC 0.5147），而 {@link DecisionHead} 把 ECE 压到 0.0356。
     * 有这个数才能做高置信度自动上屏。
     *
     * <p><b>只算不改排序。</b> 候选顺序一个字不动，用户看到的第一屏完全不变。
     */
    private float computeConfidence(List<Candidate> candidates) {
        if (candidates.isEmpty()) {
            return 0f;
        }
        if (candidates.size() == 1) {
            // 只有一条候选时 softmax 恒为 1，但"只有一个候选"不等于"一定对"
            // （逐字选生僻字时经常只有一个）。按 0 报，让上层不要自动上屏。
            return 0f;
        }
        int n = Math.min(candidates.size(), DecisionHead.TOP);
        float maxScore = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < n; i++) {
            maxScore = Math.max(maxScore, candidates.get(i).score);
        }
        float[] probability = new float[n];
        int[] freqs = new int[n];
        int[] lengths = new int[n];
        float sum = 0f;
        for (int i = 0; i < n; i++) {
            Candidate candidate = candidates.get(i);
            probability[i] = (float) Math.exp(candidate.score - maxScore);
            sum += probability[i];
            Integer freq = dict.wordFreq(candidate.word);
            freqs[i] = freq == null ? -1 : freq;
            lengths[i] = candidate.word.length();
        }
        if (sum <= 0f) {
            return 0f;
        }
        for (int i = 0; i < n; i++) {
            probability[i] /= sum;
        }
        float[] out = DecisionHead.probabilities(probability, freqs, lengths,
                precedingText.length());
        return out.length == 0 ? 0f : out[0];
    }

    /**
     * 上一次 {@link #candidates} 里第一个候选的校准置信度，范围 0 到 1。
     *
     * <p>它回答的是"用户看到的第一个候选有多大概率是对的"，可以直接拿来决定
     * 要不要自动上屏。
     */
    public float lastConfidence() {
        return lastConfidence;
    }

    /**
     * 短到这个音节数以内，"拼出来的"候选要让位。
     *
     * 三个音节（`duibuqi`、`meiguanxi`）是日常打词的长度上限。再长（`chifanlema`
     * 四个音节）就进入"打一句话"的地界了 —— 那种输入词库里多半没有对应的词，
     * 能一次上屏的整句候选恰恰是最该排第一的东西，这时候把拼出来的往后挪就是
     * 把它往死里坑。
     */
    private static final int SHORT_INPUT_SYLLABLES = 3;

    /** 候选栏第一屏大概摆得下几个。 */
    private static final int SCREEN_SLOTS = 12;
    /**
     * 第一屏里最多允许出现几条"拼出来的"候选。
     *
     * 留两条不是为了好看，是为了**可达性**：词库里没有的词、拼出来的短语
     * （`yidou` 的「一抖」、`luoxia` 的「落下」）只有这条路给得出来，全挡掉
     * 就等于把"任何拼音都打得出字"这条底线废了。
     *
     * 名额只在"已经有一条精确又完整的候选"时才启用（见 {@link #hasExactCandidate}），
     * 所以像 `yidou` 这种词库里根本没有对应词的输入，整条规则不生效，`yidou` 的
     * 「一抖」还是稳稳地在候选栏前几名。
     */
    private static final int MADE_QUOTA = 2;

    /**
     * 池子里有没有"精确命中、拼音打完、而且没有猜"的候选。
     *
     * 它是第一屏让位规则的**前提**：只有用户已经打出了一个板上钉钉的答案，
     * 才有资格说"其余位置先让给更可信的东西"。反过来，`konge` 这种整串拼不出
     * 现成词的输入，容错猜出来的「空格」就是最好的那个 —— 这时候再把猜出来的
     * 往后挪，等于把用户唯一想要的那个字藏起来。
     */
    private static boolean hasExactCandidate(List<Candidate> scored) {
        for (Candidate candidate : scored) {
            if (!candidate.composed && candidate.complete && !candidate.fuzzy) {
                return true;
            }
        }
        return false;
    }

    /**
     * 把"拼出来的"和"猜出来的"候选从候选栏第一屏里挪出去。
     *
     * 用户报的是："两个字三个字拼完，排在前面的很多时候都是字的组合，而不是
     * 词库里面的词。" 实测确实如此（engine/build/candidate-screen-report.txt）：
     * 打 `mingtian`，第 1 位是「明天」，第 2 到第 8 位全是「明天你」「明天看」
     * 「民国天」「名天」；打 `duibuqi`，第 2 位起是「对不齐」「的一不起」。
     * 前 636 个候选位置里 58% 是拼出来的东西。
     *
     * 把拼出来的挪走之后，第一屏并没有立刻变干净 —— 空位被**猜出来的**占了。
     * 打 `nihao`，第 2 到第 6 位是「你要」「你还」「你还要」「您好」「内耗」，
     * 全是"少打一个字母、多打一个字母"猜出来的同音近似词。它们确实是词库里的
     * 词，但用户明明把 `nihao` 整个打对了，摆在他眼前的却是一屏错词。
     *
     * 但**"少打了尾巴上的一个字母"这一类要留下**（见 {@link #isTailShort}）。
     * 打 `yinhan` 想要的往往是「银行」（少打一个 g），这类"打一半就回车"的习惯
     * 极其普遍，中文输入法把它当正常输入而不是手误。一刀切地让位会让「银行」
     * 掉到第 13 位之后 —— 而 `yinhan` 的精确命中「隐含」本来就不是用户要的。
     * 区分标准是能算出来的：候选拼音去掉撇号之后，正好比输入长一个字符、且以
     * 输入开头。「你要」（ni'yao）对 `nihao` 不满足（h≠y），让位；「银行」
     * （yin'hang）对 `yinhan` 满足，留下。
     *
     * 两类候选不是没价值 —— 词库里没有的词、以及真打错了的那一下，都只能靠它们
     * 打出来 —— 但它们不该占满候选栏第一屏：一屏就摆得下十来个，被它们占住，
     * 词库里真有的词和单字反而要翻页才看得到。
     *
     * 做法是给第一屏里的"拼出来的"定个名额（{@link #MADE_QUOTA}），超出的往后
     * 顺延，**第 {@link #SCREEN_SLOTS} 位之后完全恢复原来的顺序**。所以：
     *   · 一条候选都不会丢，只是换了个位置；
     *   · `mingtian` → 前面是「明天」和词库里的字词，「明天你」这类退到一屏之外；
     *   · `nihao` → 第 1 位「你好」，第 2 位起就是「你」「好」这些单字。
     *
     * 只对"整串拼音都打全了的短输入"这么做。首字母串（`lxygwqf`）和长输入
     * （`mingtianwoyaoqugongsi`）都不适用：它们靠拼出来的那条路给出唯一的整句
     * 候选，挤到一屏之外就再也看不见了。
     *
     * @param exactAvailable 池子里有没有"精确命中、打完、而且没猜"的候选。
     *     有（打 `nihao`）—— 拼出来的和猜出来的都让位，用户已经有板上钉钉的答案了；
     *     没有（打 `fugua`，词库里根本没有 fu'gua 这个词）—— **只让拼出来的让位**，
     *     容错猜出来的真词留在原地。
     *
     *     第二条是补出来的：原来这条规则以"有精确答案"为前提，于是 `fugua` 这种
     *     "整串拼不出任何真词"的输入完全不受约束 —— 实测它的第 5 到第 51 位全是
     *     硬凑的「复古阿」「副股阿」「副挂」，而逐字选要用的「夫」「福」「副」
     *     被顶到第 52 位，候选栏翻页都找不到。用户的话是："打 fugua 出来很多和
     *     fu'gua 没关系的组合……这个能不能优化？"
     */
    private static List<Candidate> putMadeBehind(List<Candidate> scored, String input,
                                                 boolean exactAvailable) {
        if (scored.size() <= SCREEN_SLOTS) {
            return scored;
        }
        List<Candidate> kept = new ArrayList<>(scored.size());
        List<Candidate> deferred = new ArrayList<>();
        int made = 0;
        for (Candidate candidate : scored) {
            // "猜出来的"（容错命中的真词）也一并让位，名额 0：但这话只在已经有精确
            // 答案时才成立（见 exactAvailable），那时候一屏错词比空着更糟。唯一的
            // 例外是少打了一个字母。
            //
            // 没有精确答案时**不动它们**：用户打 `fugua` 而词库里根本没有 fu'gua
            // 这个词，容错出来的「浮华」「腐化」是全场最有价值的东西，挪走等于把
            // 唯一的答案藏起来。
            boolean inScreen = kept.size() < SCREEN_SLOTS;
            if (inScreen && ((candidate.composed && made >= MADE_QUOTA)
                    || (exactAvailable && !candidate.composed && candidate.fuzzy
                        && !isTailShort(candidate, input)))) {
                deferred.add(candidate);
                continue;
            }
            kept.add(candidate);
            if (candidate.composed) {
                made++;
            }
            // 第一屏排满了，把攒下的补回去 —— 从第 SCREEN_SLOTS + 1 位开始，
            // 一切回到原来的顺序。
            if (kept.size() >= SCREEN_SLOTS && !deferred.isEmpty()) {
                kept.addAll(deferred);
                deferred.clear();
            }
        }
        kept.addAll(deferred);
        return kept;
    }

    /**
     * 第一屏里最多留几条**长整句**解码候选。
     *
     * <p>剪枝修好之后（见 SentenceDecoder.shrink），长输入一次能解出几十条完整解：
     * 实测 {@code mingtianwoyaoqugongsi} 有 16 条解码候选进池，第一屏 12 个位置
     * 被「鸣天我要去公司」「溟田我要去公司」「铭天我要去公司」这类**只差第一个字**
     * 的变体占满，词库里的词和逐字选要用的单字全被推到十几位之后。
     *
     * <p>这些变体对用户没有区分价值：他要的是那一句，不是同音字的排列组合。
     * 留 3 条（正确的一条大概率就在其中），其余顺延到第一屏之外 —— 一条都不丢，
     * 只是不占着最前面的位置。
     */
    private static final int LONG_SENTENCE_QUOTA = 3;

    /**
     * 把第一屏里多出来的长整句候选顺延到 {@link #SCREEN_SLOTS} 之后。
     *
     * <p>只挪"解码出来的整句"（{@code decoded} 且四个字以上）。短解码候选、
     * 词库词、单字都留在原地：前者是打 zhuanguoqu 想要的「转过去」，后两者
     * 是逐字选和正常词输入的本体。
     */
    private static List<Candidate> putLongDecodedBehind(List<Candidate> scored) {
        if (scored.size() <= SCREEN_SLOTS) {
            return scored;
        }
        List<Candidate> kept = new ArrayList<>(scored.size());
        List<Candidate> deferred = new ArrayList<>();
        int sentences = 0;
        for (Candidate candidate : scored) {
            boolean inScreen = kept.size() < SCREEN_SLOTS;
            if (inScreen && candidate.decoded && candidate.word.length() >= 4
                    && sentences >= LONG_SENTENCE_QUOTA) {
                deferred.add(candidate);
                continue;
            }
            kept.add(candidate);
            if (candidate.decoded && candidate.word.length() >= 4) {
                sentences++;
            }
            if (kept.size() >= SCREEN_SLOTS && !deferred.isEmpty()) {
                kept.addAll(deferred);
                deferred.clear();
            }
        }
        kept.addAll(deferred);
        return kept;
    }

    /**
     * 这个容错候选是不是"用户少打了尾巴上的一个字母"。
     *
     * 判据是候选自己的拼音去掉撇号之后，正好比输入长一个字符、而且以输入开头：
     * `yinhan` → 「银行」（yin'hang）。这类不算手误，是"打一半就回车"的习惯，
     * 所以第一屏给它留着位置。
     *
     * 只认差**一个**字符：差两个以上就不再是"少打一下"，而是用户根本没打算打
     * 那个词，让它和别的容错候选一样往后排。
     */
    private static boolean isTailShort(Candidate candidate, String input) {
        String flat = candidate.pinyin.replace("'", "");
        return flat.length() == input.length() + 1 && flat.startsWith(input);
    }

    /** 输入是不是"整串拼音都打全了，而且只有几个音节"（`mingtian` 是）。 */
    private boolean isShortSpelledOut(List<List<String>> paths) {
        int fewest = Integer.MAX_VALUE;
        boolean spelledOut = false;
        for (List<String> way : paths) {
            if (way.isEmpty()) {
                continue;
            }
            boolean all = true;
            for (String syllable : way) {
                if (!dict.isFullSyllable(syllable)) {
                    all = false;
                    break;
                }
            }
            if (all) {
                spelledOut = true;
                fewest = Math.min(fewest, way.size());
            }
        }
        return spelledOut && fewest <= SHORT_INPUT_SYLLABLES;
    }

    /**
     * 候选的分层。从上到下依次降低可信度：
     *
     *   1. 用户教过的（同一个输入串下他选过、或在这个上下文里纠正成过）
     *   2. 拼音已经打完（打 nihao 时的「你好」）
     *   3. 拼音还没打完（同一次输入里的「你」），逐字选要靠它们
     *
     * 层内先比"读法对不对"（全拼 > 半截），最后才比分数。
     *
     * 第 1 层是唯一允许"越层"的东西，因为它是用户真的教出来的，不是猜的 ——
     * 这正是"默认状态下先当一个正常可用的拼音输入法，用户用过之后才变成一个
     * 会学的输入法"里的后半句。
     */
    /**
     * 候选的分层。从上到下依次降低可信度：
     *
     *   1. 用户教过的（同一个输入串下他选过、或在这个上下文里纠正成过）
     *   2. 拼音已经打完（打 nihao 时的「你好」）
     *   3. 拼音还没打完（同一次输入里的「你」），逐字选要靠它们
     *
     * 层内先比"是真词还是拼出来的"，再比"读法精确 > 读法靠猜"，最后才比分数。
     *
     * 后两条**曾经被换成"用分数惩罚代替分层"**（靠 FUZZY_WORD_PENALTY 之类的
     * 扣分把猜出来的压下去），实测证明不行：词频的差距能轻松盖过那点折扣。
     * 打 `a` 的时候「吧」（把 ba 少打个 b 猜出来的，词频比「啊」高得多）直接
     * 窜到第一位；打 `e` 的时候第一位变成「的」。用户打对了拼音却拿到别的音节，
     * 这是最不能忍的一类错。分数只能表达"多可信"，表达不了"是不是一类东西"。
     */
    /**
     * @param input 用户敲的那个串（已经归一化，没有撇号）。
     *              两件事要用它：半截候选判断"第一个字该吃掉几个字母"，以及
     *              判断"用户敲的正好是一个完整音节"（见下面那条分层）。
     */
    private static Comparator<Candidate> candidateOrder(String input) {
        final int firstSegment = PinyinSyllables.firstSegmentLength(input);
        return (a, b) -> {
        if (a.learnt != b.learnt) {
            return a.learnt ? -1 : 1;
        }
        if (a.complete != b.complete) {
            return a.complete ? -1 : 1;
        }
        // 拼音**就是**这一串的候选，排在"只拿它当首字母"的候选前面。
        //
        // 只对"输入本身就是一个完整音节"的串有区别（`a`、`shi`、`hei`）：那会儿
        // `a` 既是「啊」的读音，也是「安」（an）的首字母，两边都被标成"打完了"，
        // 于是纯比分数 —— 而「安」在语料里比「啊」高频得多，「啊」就被顶到第 10 位
        // （实测见 engine/build/common-char-rank-report.txt）。用户把 `a` 这个音节
        // 整个敲出来了，想要的显然是「啊」「阿」这类同音字，不是别的音节的第一个字母。
        //
        // 输入不是完整音节时（`w`、`ni`）两边都是假的，这一条不生效，
        // 打 `w` 出「我」的行为一点没变。
        //
        // **位置必须排在"组合""字格解码"那两条后面。** 那两类候选的 pinyin 字段
        // 存的就是用户敲的那个串（见 addDecoded 和组合那两处），拿它和输入比永远
        // 相等 —— 放在前面的话，「你好啊哦」这种拼出来的东西会被整条规则抬到真词
        // 「你好」上面去（实测：五条断言当场变红，包括"整串就是个真词时不走组合"）。
        // 英文候选同理（它的 pinyin 也是输入串本身，见 英文前缀那条），所以这条
        // 只认**单个汉字**。
        boolean exactA = isExactSyllableChar(a, input);
        boolean exactB = isExactSyllableChar(b, input);
        if (exactA != exactB) {
            return exactA ? -1 : 1;
        }
        // **索引候选排在精确匹配之后。**
        //
        // 位置在"单个汉字的同音精确匹配"之后、任何"拼出来的/猜的"之前。
        // 索引覆盖的是"打错一个键"，查表命中的是词库里确有其词的条目 ——
        // 比逐字母猜的容错可信，但用户**确实打对了**的时候，精确匹配一律先行。
        // 原来这里没有这一档，索引词和精确匹配同标 complete 只比分数，
        // 实测把「全简拼全对」的首位从 185/300 拖到 47/300。
        int byIndexed = Boolean.compare(a.indexed, b.indexed);
        if (byIndexed != 0) {
            return byIndexed;
        }
        int byComposed = Boolean.compare(a.composed, b.composed);
        if (byComposed != 0) {
            return byComposed;
        }
        // 同一档"拼出来的"里，字格解排在按词接龙的组合解前面：它看得见完整上下文，
        // 而且每一段都受过拼音约束。接龙解只是保证"能选到"。
        int byDecoded = Boolean.compare(b.decoded, a.decoded);
        if (byDecoded != 0) {
            return byDecoded;
        }
        int byFuzzy = Boolean.compare(a.fuzzy, b.fuzzy);
        if (byFuzzy != 0) {
            return byFuzzy;
        }
        // 半截候选之间，**吃掉的长度离"开头那一段"越近越靠前**。
        //
        // 逐字输入总是从第一个字开始，而"第一个字该吃掉几个字母"是能算出来的
        // （PinyinSyllables.firstSegmentLength）：`xygwqf` 的 `xy` 不是任何音节的
        // 开头，所以第一段只能是 `x`，想吃「霞」就该看吃掉 1 个字母的候选；
        // `luoxygwqf` 的 `luo` 本身就是音节，想吃「落」就该看吃掉 3 个字母的。
        //
        // 这条判断的两种错法都实测过，各错一头：
        //   · 不管它，全按分数排 —— `xygwqf` 里吃两三个字母的简拼（`xyg` → 「下一个」）
        //     把只吃一个字母的字整体压下去，「霞」掉到第 327 位，候选栏只显示
        //     250 个，用户在第一个字上就选不到它，逐字输入当场断掉。
        //   · 一律"吃得少的排前面" —— 反过来把 `luoxygwqf` 的「落」挤出去，
        //     `l` 开头的单字有一千多个，全排在吃掉 3 个字母的「落」前面。
        // 按"离第一段有多远"排，两头都顾上：两种情况下的正确答案都是距离 0。
        // 只对**单字**按"吃掉的长度"排。多字词不吃这一条：打 zhegela 时
        // 「这个」靠 zhe'ge 两段精确命中进来（consumed=5），按旧规则它离第一段
        // （zhe，3 个字母）差 2，直接被一堆只吃 3 个字母的简拼词压到 40 名开外，
        // 用户就永远看不到它 —— 而"打到哪一段为止"是逐字挑字的判断依据，
        // 选词看的是词本身常不常用。实测「这个」从榜外回到第 4 位。
        if (!a.complete && !b.complete && a.consumed != b.consumed) {
            int da = Math.abs(a.consumed - firstSegment);
            int db = Math.abs(b.consumed - firstSegment);
            if (da != db) {
                return Integer.compare(da, db);
            }
        }
        return Float.compare(b.score, a.score);
        };
    }

    /**
     * 这个候选是不是"拼音正好就是用户敲的那一串"的**单个汉字**。
     *
     * 只有输入本身是一个完整音节时才可能为真（`a`、`shi`、`hei`）：多字词的拼音在
     * 词库里带撇号（`ni'hao`），跟输入串本来就不会相等。英文候选和"拼出来的"候选
     * 的 pinyin 字段存的就是输入串（见 addDecoded），必须排掉，否则它们会被当成
     * 精确同音字抬到最前面。
     */
    private static boolean isExactSyllableChar(Candidate candidate, String input) {
        return !candidate.composed && !candidate.decoded
                && candidate.word.length() == 1 && !isAsciiLetters(candidate.word)
                && input.equals(candidate.pinyin);
    }

    /** 一次最多给几条英文候选。 */
    private static final int ENGLISH_LIMIT = 20;

    private static boolean isAsciiLetters(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 'a' || c > 'z') {
                return false;
            }
        }
        return !s.isEmpty();
    }

    // ------------------------------------------------------------ 候选生成 ----

    /** 词典词频这一路的权重。 */
    private static final float W_DICT = 1.0f;
    /**
     * "常用字"档位分的权重。
     *
     * 词库里单字的分数来自 rime 的通用词频，那是**语料**的统计值：语料里高频的
     * 未必是打字时最想要的那个（打 ji，语料把「给」「及」「机」排在「己」前面；
     * 打 ba，「爸」被「霸」压着）。所以再叠一层人工的常用字档位
     * （{@link CommonChars}），把"常用"这件事从语料手里拿回来一部分。
     *
     * 权重 4.0 是量出来的（engine/build/common-char-rank-report.txt，519 个常用字）：
     * 不叠档位时第 1 名 35.3%、前 3 66.9%、前 10 90.9%，平均名次 3.11；
     * 叠上之后是 42.0% / 80.9% / 96.3%，平均 1.81（口语那 24 个字前 10 从 50% 到 79%）。
     * 档位分本身的关系是 1.0（表头）~ 0.6（表尾），乘 4.0 之后摊到 4.0 ~ 2.4 分，
     * 和词频项（log(1+freq)，常见字 8 ~ 11）是同一个量级 —— 提得动表尾那些字，
     * 又盖不过词频和模型的分量。
     *
     * 再往上调（试过 5.0）收益就很小了（前 3 只多 0.4 个百分点），而代价是表外的
     * 字被压得更狠，不值。
     *
     * 为什么不在词库里改单字的分数：词库的单字分决定模型词表的顺序
     * （{@code Vocabulary.build} 按单字分排序），改一个分数，{@code pinyin.model}
     * 里存的 vocabHash 就对不上、整个模型拒绝加载。
     */
    private static final float W_COMMON = 4.0f;
    /** 每一种切法最多取多少个整词命中 / 前缀命中，词库已经按词频排好序。 */
    private static final int EXACT_PER_PATH = 30;
    private static final int PREFIX_PER_PATH = 40;
    /** 候选池的容量上限，防止长输入把候选撑爆。 */
    private static final int MAX_POOL = 1500;
    /** 一次输入最多试这么多条音节切法。 */
    private static final int PATH_LIMIT = 24;
    private static final int PARTIAL_LIMIT = 60;
    /**
     * 做键盘邻键纠错的最长输入。
     *
     * 每个字母都要换成它旁边的四五个键再试一遍，输入一长组合数就炸了。
     * 而"按错旁边键"本来就是短输入里的手误，三个字母以内够用。
     */
    private static final int NEIGHBOR_EXPAND_MAX_LEN = 3;
    /** 邻键纠错猜出来的候选，匹配质量再打一刀，让它排在直接匹配的后面。 */
    private static final float NEIGHBOR_PENALTY = 0.5f;

    /**
     * 输入短到这个长度以下就不跑字格解码。
     *
     * 一个字母上字格和词级解释的是同一批单字（打 `a` 就是「啊」那一族），
     * 而字格在这么点信息上的信噪比明显更差。
     */
    private static final int DECODE_MIN_LEN = 2;
    /**
     * 能切成完整音节时，至少这么多音节才跑解码。
     *
     * <p>一个音节（`ni`、`hao`、`a`）时词库已经把这个音节底下所有字都摆出来了，
     * 解码只是在重复它，却要一次整串前向。两个音节也一样：日常词（nihao、
     * mingtian、fugua）词库都有，解码要多花 30~150 毫秒（按切法数乘）却只多给
     * 几条被准入规则挡掉的短串。三个音节往上，词级路径才越来越凑不出一整句。
     *
     * <p>切不出完整音节的串（简拼、末尾半截、带错）不受这条限制：那正是词库
     * 给不出一整句、只能靠解码猜的情况。
     */
    private static final int DECODE_MIN_SYLLABLES = 3;
    /**
     * 音节数到这里的输入算"长句"，解码改成逐字拼接、只出一条候选。
     *
     * <p>六个音节往上，整串 beam 给出的几十条完整解里，用户真正想要的那条常常
     * 不在第一屏，而每一条都是一整句 —— 选错一次就要删一大段。逐字拼接在第一个
     * 没把握的位置就停，宁可只给半句。见 {@link PinyinDecoder#decodeChain}。
     */
    private static final int LONG_CHAIN_SYLLABLES = 6;
    /**
     * 一次最多收几条字格整句。
     *
     * 不能放开：整句候选虽然排在真词后面（见 addDecoded），可它们数量一多，
     * 照样会把"半截候选"（打 nihao 时那个只吃了 ni 的「你」）挤到候选栏的
     * 250 名之外 —— 逐字选就是靠那些半截候选走通的，挤掉它们等于把逐字输入废了。
     */
    private static final int DECODED_LIMIT = 16;
    /** 字格整句里查不到字频的字按这个算，只为了让平均下来有个数。 */
    private static final int DECODED_FALLBACK_FREQ = 1;

    // ---- 组合候选 ----

    /** 一个词最多几个音节（词库里最长的词是六个字）。 */
    private static final int MAX_COMPOSE_SYLLABLES = 6;
    /**
     * 每一段音节最多取几个同音词去拼。
     *
     * 取前 8 个时「落霞与孤鹜齐飞」里的「落」「鹜」根本轮不到 —— 它们都是各自
     * 音节里的低频字，而用户逐字拼词库外的短语时恰恰需要那些字。真正该压住的
     * 是拼接噪声，那件事由 COMPOSE_PENALTY 负责，不该靠"少给候选"来解决。
     */
    private static final int COMPOSE_WORDS_PER_STEP = 14;
    /** 每一个音节位置最多留几条链，超了就按分砍。 */
    private static final int COMPOSE_BEAM = 100;
    /** 组合出来的候选最多往候选池里放这么多条。放开了会把"没打完的长词"挤出可见范围。 */
    private static final int COMPOSE_LIMIT = 40;
    /**
     * 到了这个段数，组合里**必须**至少有一段本身是词库里的多字词。
     *
     * 用户报的是："我打 fugua，出来很多和 fu'gua 没关系的组合……组合出来很多不是词的
     * 三字组合，虽然 fu'gu'a 这样分段也是可以的，但是出现的 3 字候选又几乎都是
     * 无意义组合。"（engine/build/probe-report.txt 里有复现。）
     *
     * 实测那批垃圾长一个样：`fu'gu'a` 被切成三段，每一段都各自选了个高频单字
     * （副/股/阿、福/股/阿、富/股/阿……），按词频加起来再扣罚分，分数居然和真词
     * 差不多 —— 于是四十条候选里三十九条是这种东西，逐字选要用的单字被挤到
     * 第五十名往后。
     *
     * 区分"硬凑"和"真的拼出了一个短语"靠的不是分数，而是**每一段是什么**：
     * 「名天我要去公司」里"公司"是词库里的词，「我们的给啊想」里"我们"是；
     * 而垃圾三段全是单字。所以这个判断只能在拼接的那一刻做 —— 事后拿整串汉字
     * 去查词库是不行的："复古啊"能切出"复古"来，可它是 fu+gu+a 三段各自选字
     * 凑出来的，跟"复古"这个词没有半点关系。
     *
     * 为什么是 3 而不是 2：两个字拼出来的东西（`yidou` 的「一抖」、`fugua` 的
     * 「副挂」）是双字词的常见形态，词库里没有也不代表错，这条底线得留；
     * 而三个字全是临时摞起来的单字，在中文里几乎总是错的。
     */
    private static final int MIN_PARTS_NEEDING_WORD = 3;

    /**
     * 短到这个字数以内，"拼出来的"候选必须**完全由词库里的词拼成**，不许出现单字段。
     *
     * 这是用户对上面那条规则的进一步要求，原话："我是让你不要在把字组成词的时候用
     * 排列组合，而不是词库；如果做不到就 4 个字以内的不在词库的不能作为候选。"
     *
     * 上一版只要求"三段以上至少含一个真词"，不够：`zhangsan` 的第 2 名「中行三」、
     * `yidou` 的第 4 名「一点欧」、`luoxia` 的第 2 名「落下卡」，都含真词
     * （"中行""一点""落下"），可它们整体仍然是拿单字凑的，用户照样不要。
     *
     * 判据于是收紧成"**每一段都得是词库里的词**"：
     *   · `jintiantianqi`（4 字）的「今天天气」= 今天 + 天气，两段都是词 → 留；
     *   · 「今天天其」= 今天 + 天 + 其，尾巴是单字 → 不留；
     *   · 「中行三」「一点欧」「落下卡」「复古阿」「副股阿」「一抖」→ 都有单字段，不留。
     *
     * 为什么以 4 字为界、而不是一律要求：五个字以上的输入本来就该由解码器给出整句
     * （`mingtianwoyaoqugongsi` 的「明天我要去公司」= 明天+我+要+去+公司，中间那三个
     * 单字是句子里的虚词，不能因为"不是词"就把整句砍掉）。四字以内本来就是"打一个词"
     * 的场景，这时候除了词库，没有别的可靠依据说这几个字该连在一起。
     *
     * 用户给的另一条路是"4 个字以内不在词库的不能作为候选"（也就是要求整条在词库里）。
     * 没有照字面做，是因为那会把「今天天气」这种**由词组成**的短句一起砍掉 ——
     * 用户反对的是"拿单字排列"，不是"拿词造句"。所以判据落在"每一段是不是词"，
     * 而不是"整条在不在词库"。两段以上都切成真词的短句，本质上就是词库在组词。
     */
    private static final int SHORT_MADE_MAX_LEN = 4;

    /**
     * 没有精确词库候选时，最多让解码器给几条短串。
     *
     * <p>两条而不是一条：`zhuanguoqu` 实测解出的是「赚过去」在前、「转过去」在后 ——
     * 解码器按字频选了「赚」。只留一条的话用户连「转」都看不到，留两条他能自己挑。
     */
    private static final int DECODED_SHORT_QUOTA = 2;

    /**
     * 兜底候选放在第几个位置（0 起）。
     *
     * <p>用户的要求是「大概第 6 个」：太前会抢掉本来对的候选，太后用户翻不到。
     */
    private static final int FALLBACK_SLOT = 5;
    /**
     * 拼接的罚分，按"用了几个词"扣。
     *
     * 不扣的话，「一」+「服」（log 词频 8.4 + 7.0）会把真正的词「衣服」（约 8.5）
     * 挤下去 —— 两个高频字加起来当然比一个词"大"，可「一服」根本不是词。
     */

    private static final float COMPOSE_PENALTY = 10.0f;
    /** 组合出来的候选给的匹配质量比词典里的真词低一档。 */
    private static final float COMPOSE_QUALITY = 0.85f;

    /**
     * 这个候选是不是"它自己那个读音下的一条词条"—— 词库里的，或者用户教过的。
     *
     * 短候选的准入靠它（用户的硬口径："4 个字以内的不在词库的不能作为候选"）。
     *
     * **必须带上读音**，不能只问"认不认识这个词"：用户造的「报单」记在 bao'dan
     * 下面，打 baoshan 时按字拼一遍同样能得到「报单」这条串，只问词面的话它会
     * 被放行，用户就会看到自己的词跑到别的读音下面去了。
     */
    private boolean isDictionaryEntryFor(Match match) {
        String pinyin = match.pinyin;
        if (pinyin == null || pinyin.isEmpty()) {
            return false;
        }
        return dict.hasExact(pinyin, match.word) || userDict.contains(pinyin, match.word);
    }

    /**
     * 这一串汉字能不能**完全**切成词库里的词（每一段都是长度 ≥ 2 的真词条）。
     *
     * 从左到右贪心取最长的那个词，切不动就返回 false —— 单字不算，
     * 因为这里要回答的正是"有没有靠单字凑数"。
     *
     * 贪心是保守的（只看一种切法），偶尔会把一个本来切得开的串判成切不开。
     * 这是有意选的：判错的代价是少一条候选，而放宽成"搜所有切法"会让
     * 每个短候选都做一次小规模动态规划，为一条本来就可有可无的候选不值得。
     * 词库最长的词是六个字（见 tools/dict/build_assets.py 的 MAX_WORD_LEN）。
     */
    private boolean isAllDictionaryWords(String text) {
        int i = 0;
        while (i < text.length()) {
            int matched = 0;
            for (int len = Math.min(MAX_DICT_WORD_LEN, text.length() - i); len >= 2; len--) {
                if (dict.wordFreq(text.substring(i, i + len)) != null) {
                    matched = len;
                    break;
                }
            }
            if (matched == 0) {
                return false;
            }
            i += matched;
        }
        return true;
    }

    /** 词库里最长的词有几个字（与 tools/dict/build_assets.py 的 MAX_WORD_LEN 一致）。 */
    private static final int MAX_DICT_WORD_LEN = 6;

    /**
     * 给一个词打模型分。
     *
     * 模型是 token 级的（回答"下一个 token 是谁"），所以一个词的分取它各个 token
     * 分数的**均值** —— 取和的话长词天然占便宜，跟"这个词好不好"没关系。
     *
     * **词里每个字都用同一个 ctx（上文）打分。** 这在条件概率上是近似的：严格说
     * 第二个字应该看到"上文 + 第一个字"。曾经按严格版改过一次，结果灾难 ——
     * 候选池里两百个词、每个词两三个字，每个字都要新开一条链、算一次完整的
     * 三层前向，打分从"一次前向"变成"几百次前向"，单次输入直接从 130ms 涨到
     * 400ms。候选打分这个场合负担不起严格版：它只需要知道"这个词在这个上文
     * 之后像不像话"，不需要逐字精确。真正逐字精确的地方是字格解码，那条路本来
     * 就在按位置推进上下文。
     */
    /**
     * 用文字链给一个候选词打分：词内逐字 log P(下一个字 | 上一个字)，第一个字
     * 从上文的最后一个字接过来。
     *
     * <p>返回的是"每字平均对数概率"，和 {@link #scoreWord} 同一口径 —— 调用方
     * 会把它在候选集合内做 softmax，平均之后长度不同的候选才可比。
     */
    private float bigramScoreWord(int prevToken, String word) {
        int[] tokens = vocab.charsOf(word);
        if (tokens.length == 0) {
            return BigramModel.LOG_FLOOR;
        }
        float sum = 0f;
        int prev = prevToken;
        for (int token : tokens) {
            sum += bigram.score(prev, token);
            prev = token;
        }
        return sum / tokens.length;
    }

    private float scoreWord(NeuralRanker.Context ctx, String word) {
        int[] tokens = vocab.charsOf(word);
        if (tokens.length == 0) {
            return 0f;
        }
        float sum = 0f;
        for (int token : tokens) {
            sum += ranker.score(ctx, token);
        }
        return sum / tokens.length;
    }

    /**
     * 顺序模型精排最多重算几条候选。
     *
     * <p>每推进一个字要一次完整前向（实测 0.9ms），而普通一起打分只要 0.011ms。
     * 十条、每条最多三个字，大约 27ms —— 这是能接受的预算上限。再多就不是
     * "精排"而是把整个候选池重新算一遍了。
     */
    private static final int SEQUENTIAL_RANK_LIMIT = 10;

    /**
     * 顺序模型精排时每条候选最多看几个字。
     *
     * <p>同音词的区分几乎全落在头一两个字上：「已经／意境」「时期／实习」。
     * 第三个字往后，词本身已经定了，再算一遍只是在重复确认。
     */
    private static final int SEQUENTIAL_MAX_CHARS = 3;

    /**
     * 用**顺序模型分**把顶部这批候选重排一遍。
     *
     * <p>为什么只能排顶部：{@link #modelScoreSequential} 每推进一个字都要做一次
     * 完整前向，比 {@link #scoreWord} 那种"同一个上文上的点积"贵八十倍。给全池
     * 两百个词都按顺序算，一次输入要付半秒以上。
     *
     * <p>为什么够用：用户看的就是第一屏那十个位置。排在第一屏之外的候选，换成
     * 谁也救不回来 —— 那本来就要翻页。
     */
    private List<Candidate> refineWithSequentialModel(NeuralRanker.Context base,
                                                      List<Candidate> scored, String input,
                                                      float modelWeight,
                                                      Map<String, Float> oldModelScores) {
        int n = Math.min(SEQUENTIAL_RANK_LIMIT, scored.size());
        if (n < 2) {
            return scored;
        }
        // **输入切不成完整音节（首字母串、半截、打错音节）时不精排。**
        //
        // 模型是在完整句子上训的，对 `dsh` 这种只剩声母的串没有可靠的估计：
        // 它会把「的时候」的「的」抬得很高，于是「的时候」压掉用户真正想要的
        // 英文词 dsh。1.0.95 已经在字格解码那条路上踩过同一个坑（见 addDecoded
        // 里关于 "宁海县的新" 分更高的说明），这里是同一条口径。
        //
        // 判断前**去掉分隔符**：调用方常常按音节给输入加撇号（`yi'zhong`），
        // 撇号本身不是音节，不先摘掉的话整串永远"切不开"，精排就全部失效了
        // （实测：同音字命中率会从 41.5% 退回 37.6%）。
        if (!PinyinSyllables.canSplitIntoFullSyllables(plainOf(input))) {
            return scored;
        }
        float[] seq = new float[n];
        float max = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < n; i++) {
            seq[i] = modelScoreSequential(base, scored.get(i).word, SEQUENTIAL_MAX_CHARS);
            if (seq[i] > max) {
                max = seq[i];
            }
        }
        // 和全池那一次一样，在候选集合内做 softmax：模型学的是"全部 token 里下一个
        // 是谁"，直接拿全局 logit 去比会把词频信号搅乱。
        float sum = 0f;
        for (float value : seq) {
            sum += (float) Math.exp(value - max);
        }
        if (!(sum > 0f)) {
            return scored;
        }
        float logSum = max + (float) Math.log(sum);

        List<Candidate> head = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            Candidate c = scored.get(i);
            Float old = oldModelScores.get(c.word);
            // 没走过模型分的候选（英文）精排也不该动它：模型对 dsh 这种字母序列
            // 没有可靠估计，硬加进去会把它的分数拉低十几分、直接掉出候选栏
            // （见 Match.english 的说明）。
            float fresh = old == null ? 0f : modelWeight * (seq[i] - logSum);
            head.add(new Candidate(c.word, c.pinyin, c.score - (old == null ? 0f : old) + fresh,
                    c.fromCorrection, c.appPreferred, c.complete, c.fuzzy,
                    c.consumed, c.composed, c.decoded, c.learnt, c.modelAverage));
        }
        // 用**同一个**比较器重排，档位规则（学过＞打完＞真词＞组合＞解码＞容错＞
        // 半截距离）一条都没变，变的只是同档内的先后。
        head.sort(candidateOrder(input));

        List<Candidate> out = new ArrayList<>(scored.size());
        out.addAll(head);
        out.addAll(scored.subList(n, scored.size()));
        // 精排时往这个上文节点上挂了一批子节点，丢掉它们，否则每打一个字都攒一层。
        if (base != null) {
            base.clearChildren();
        }
        return out;
    }

    /**
     * 顺序模型分：第 k 个字看到**它前面那 k-1 个字**，而不是全部用同一个上文。
     *
     * <p>这是 {@link #scoreWord} 的严格版。差别在哪儿，可以用两个同音词说明：
     * 「已经」和「意境」对 `yijing` 是同一串拼音。旧版把「已」「经」各自拿去和
     * 上文「他」算分，再把两字取均值 —— 两个字的打分依据完全是同一个上文，于是
     * 模型给出的其实是"首字常见不常见"，和词频重复，第二个字白白参与不进决策。
     * 顺序版让「经」看到「他已」，「境」看到「他意」，这才是在判断"这个词像不像话"。
     *
     * <p>代价很直接：每推进一个字就要做一次完整前向（实测 0.9ms），而
     * {@link #scoreWord} 只是同一个上文上的点积（0.011ms），差八十倍。所以它
     * **只能用在极少数候选上** —— 精排顶部那一小撮，不是给全池两百个词打分用的。
     *
     * @param base     上文；null 表示句首
     * @param maxChars 最多看到第几个字。同音词的区分几乎全在头一两个字上，
     *                 再往后看只是在为"重复确认"多付钱
     */
    private float modelScoreSequential(NeuralRanker.Context base, String text, int maxChars) {
        int[] tokens = vocab.charsOf(text);
        if (tokens.length == 0) {
            return 0f;
        }
        int n = Math.min(tokens.length, maxChars);
        NeuralRanker.Context ctx = base;
        float sum = 0f;
        int counted = 0;
        for (int i = 0; i < n; i++) {
            // 句首没有上文时第一个字不表态（模型对"没有前文"给的是 0 分），
            // 把它算进均值会把整段的分往零拉，所以跳过、只数真正有依据的那些字。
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

    /**
     * 把输入里每个字母依次换成键盘上挨着的键，得到一组"可能打错了"的输入。
     * 同一个变体可能由不同位置换出来，去重。
     */
    private static List<String> neighborVariants(String input) {
        LinkedHashSet<String> variants = new LinkedHashSet<>();
        char[] chars = input.toCharArray();
        for (int i = 0; i < chars.length; i++) {
            char original = chars[i];
            String neighbors = QwertyNeighbors.of(original);
            for (int j = 0; j < neighbors.length(); j++) {
                chars[i] = neighbors.charAt(j);
                variants.add(new String(chars));
            }
            chars[i] = original;
        }
        return new ArrayList<>(variants);
    }

    private static void addToPool(Map<String, Match> pool, PinyinDict.Entry entry,
                                  float quality, boolean complete, int consumed) {
        addToPool(pool, entry.word, entry.pinyin, entry.freq, quality, complete, false, consumed);
    }

    /**
     * 候选池里有没有"打完了的精确匹配"。
     *
     * <p>这是索引该不该插手的**唯一判据**。实测（engine 探针
     * TypoRankCheckTest.打对与打错时精确匹配的条数）：
     * <ul>
     *   <li>打对（yg / nh / zs）：第一屏 5 条精确匹配，全池 15 条；</li>
     *   <li>打错（nja / zsa / ug）：第一屏 0 条，全池 0 条。</li>
     * </ul>
     * 界线干净。打对的时候用户已经有正确答案了，索引再多塞 40 个词进来，
     * 只会把后排堵死（实测「通过、一般、用户」把「应该、有个、有关」挤走）。
     *
     * <p>不算 {@code fuzzy}（那是猜的）、不算 {@code composed}（拼出来的）。
     */
    private static boolean hasExactInPool(Map<String, Match> pool) {
        for (Match match : pool.values()) {
            if (match.complete && !match.fuzzy && !match.composed && !match.indexed) {
                return true;
            }
        }
        return false;
    }

    private static void addToPool(Map<String, Match> pool, String word, String pinyin,
                                  int freq, float quality, boolean complete, boolean fuzzy,
                                  int consumed) {
        addToPool(pool, word, pinyin, freq, quality, complete, fuzzy, consumed, false);
    }

    /**
     * 带"是不是索引查回来的"标记的那一版。
     *
     * <p>索引候选单独占一档（见 {@link Match#indexed}）。**合并规则要特别当心**：
     * 同一个词如果也有正常路径命中它，那就以正常路径为准，索引这一条不该把
     * 它的 indexed 标记粘上去 —— 否则一个本来打对了的词会被自己拖到索引档里。
     */
    private static void addToPool(Map<String, Match> pool, String word, String pinyin,
                                  int freq, float quality, boolean complete, boolean fuzzy,
                                  int consumed, boolean indexed) {
        Match existing = pool.get(word);
        if (existing != null) {
            if (quality > existing.quality) {
                existing.quality = quality;
            }
            if (complete && !existing.complete) {
                // 新来的这条路把词打完了，而原来那条没有 —— 以它为准，
                // 连"是不是猜的"也照它说。实测过的坑：打 zhonggui 时，
                // 「中国」先是靠"zhong + g（guo 的首字母）"进来（半截、没猜），
                // 后来又靠"zhong + guo 打错一个字母"完整命中。要是让先来的
                // 那条把标记压住，它就会被当成精确匹配，界面上也就标不出"猜"。
                existing.complete = true;
                // 但**消耗长度**得留个心眼：容错匹配会把"多打的那个字母"也算进
                // consumed。用户补全成 luoxygwqf 之后，「落」既有精确的 luo
                // （consumed=3），又有"luo 后面多了个 x"的容错匹配（consumed=4）。
                // 后者盖掉前者，用户选「落」就会看到剩下的拼音是 ygwqf ——
                // 那个 x 被吃掉了，可它明明是下一段（「霞」）的首字母。
                // 所以精确匹配的 consumed 不让容错覆盖。
                if (!(fuzzy && !existing.fuzzy)) {
                    existing.consumed = consumed;
                }
                existing.fuzzy = fuzzy;
            } else if (complete == existing.complete && !fuzzy) {
                // 同样是精确路径 —— 它说了算。注意这里要分两种情况，因为音节树
                // 把半截候选按"吃掉多少字母"从大到小排，**容错的那条会先到**：
                // 打 luoxygwqf 时「落」的到达顺序是 consumed=4(容错)、consumed=3
                // (精确的 luo)、…… 先来的容错把它标成 4，精确的那条必须能把它
                // 改回来，否则用户选「落」会连下一段的 x 一起吃掉。
                if (existing.fuzzy) {
                    // 旧的是猜的、新的是准的：直接以准的为准，哪怕数字更小
                    existing.consumed = consumed;
                } else if (consumed > existing.consumed) {
                    // 两条都是准的：取吃掉更多的那个。
                    existing.consumed = consumed;
                }
                existing.fuzzy = false;
            }
            // **正常路径命中过这个词，就不再算索引候选。**
            // 索引是兜底：同一个词如果音节树/词库本来就能给出来，它是"打对了"
            // 的那一批，不该被拖进索引档里排在别人后面。
            if (!indexed) {
                existing.indexed = false;
            }
            return;
        }
        if (pool.size() >= MAX_POOL) {
            return;
        }
        Match fresh = new Match(word, pinyin, freq, quality, complete, fuzzy, consumed);
        fresh.indexed = indexed;
        pool.put(word, fresh);
    }

    /** 候选池里的中间结构，quality / complete / fuzzy 会被后续切法抬高。 */
    private static final class Match {
        final String word;
        final String pinyin;
        final int freq;
        /**
         * 那几条"词频不是查出来的"通路专用的等效 log 词频；普通候选是 NaN。
         *
         * 为什么不直接塞进 freq：打分那一步是 {@code log(1 + freq)}，而组合候选、
         * 整句候选的等效 log 值常常是负的或非整数的，塞进 freq 再取一次对数
         * 会把排序信息丢掉一大截。
         */
        final float logScoreOverride;
        float quality;
        boolean complete;
        boolean fuzzy;
        int consumed;
        /**
         * 是不是"把几段拼起来"凑出来的候选，而不是词典里真有这个词。
         *
         * 它必须单独占一档：组合候选虽然也把整串输入消化完了（complete = true），
         * 但它是**拼**出来的，可信度低于词典里真实存在的词。不分开的话，
         * 打 luoxia 时「咯下」「路下」这些拼出来的东西会盖过「落下」这样的真词。
         */
        boolean composed;
        /** 是不是字格解码解出来的整句（区别于按词接龙的组合候选）。 */
        boolean decoded;
        /**
         * 是不是英文候选（来自 {@link EnglishDictionary}）。
         *
         * 它要单独标出来，是因为**模型分对它不适用**。模型是在中英混合语料上
         * 按字/词预测下一个 token 训出来的，对"dsh 三个字母"这种序列没有可靠
         * 估计 —— 实测把模型分加进去，dsh 的分数会被拉低十几分，直接掉出候选栏，
         * 用户打 dsh 一个候选都看不见。英文这一路本来就是纯查表的算法路线，
         * 不欠模型什么，所以打分时把模型项跳过。
         */
        boolean english;
        /**
         * 是不是**错误拼音索引**查回来的（见 {@link TypoIndex}）。
         *
         * <p>它必须单独占一档，排在"打对了的精确匹配"之后：索引的定位是兜底，
         * 不是插队。原来它和精确匹配同标 complete=true，同档里只比分数，
         * 结果 40 个索引词把本来对的候选挤掉 —— 实测「全简拼全对」的首位
         * 从 185/300 掉到 47/300。单独一档之后，打对时精确匹配一律在它前面，
         * 打错时又没有精确匹配，它自然顶上来。
         */
        boolean indexed;
        /**
         * 模型对这条候选的**平均**对数概率（每字一份；非解码候选为 0）。
         *
         * 这是"这句话通不通"的纯模型判断，字频那部分被拆掉了。用户报的正是
         * "字母多、有错音节、或全首字母时出现莫名其妙的组合" —— 那些组合的
         * 这个值明显偏低（-2 以下），而正常句子在 0 附近或更高。
         */
        float modelAverage;

        Match(String word, String pinyin, int freq, float quality,
              boolean complete, boolean fuzzy, int consumed) {
            this(word, pinyin, freq, quality, complete, fuzzy, consumed, Float.NaN);
        }

        Match(String word, String pinyin, int freq, float quality,
              boolean complete, boolean fuzzy, int consumed, float logScoreOverride) {
            this.word = word;
            this.pinyin = pinyin;
            this.freq = freq;
            this.quality = quality;
            this.complete = complete;
            this.fuzzy = fuzzy;
            this.consumed = consumed;
            this.logScoreOverride = logScoreOverride;
        }
    }

    // ------------------------------------------------------------ 组合 ----

    /** 按"最长音节数"查词时，最多看几个音节（词库最长的词六个字）。 */
    private static final int LONGEST_LOOKUP_SYLLABLES = 6;
    /** 最长匹配一次最多收几条词，免得一个常见前缀把池子填满。 */
    private static final int LONGEST_LOOKUP_LIMIT = 8;
    /** 枚举音节前缀时的总条数上限，防"xi+an"这种歧义把组合数炸开。 */
    private static final int LONGEST_LOOKUP_PREFIXES = 200;

    /**
     * 从输入开头按音节往下走，用**能取到的最长词**填候选。
     *
     * <p>只认完整音节：超长输入基本都是全拼，简拼有音节树那条路。走到一个长度
     * 查到词就收工 —— 更短的前缀多半已经被词级路径收过，这里再补一遍只会重复。
     */
    private List<String> addLongestPrefixWords(Map<String, Match> pool, String input) {
        List<String> added = new ArrayList<>();
        if (input.length() < 4) {
            return added;
        }
        List<List<String>> prefixes = new ArrayList<>();
        collectSyllablePrefixes(input, 0, new ArrayList<>(), prefixes);
        if (prefixes.isEmpty()) {
            return added;
        }
        // 覆盖的字母多的先试：音节数一样时，"ming'tian"（7 个字母）比
        // "ming'ti"（6 个）走得远，先试它才轮到「明天」而不是「命题」。
        prefixes.sort((a, b) -> {
            int la = 0;
            for (String syllable : a) {
                la += syllable.length();
            }
            int lb = 0;
            for (String syllable : b) {
                lb += syllable.length();
            }
            if (la != lb) {
                return Integer.compare(lb, la);
            }
            return Integer.compare(b.size(), a.size());
        });
        for (List<String> syllables : prefixes) {
            if (syllables.size() < 2) {
                continue;
            }
            List<PinyinDict.Entry> exact = dict.exact(String.join("'", syllables));
            if (exact.isEmpty()) {
                continue;
            }
            int consumed = 0;
            for (String syllable : syllables) {
                consumed += syllable.length();
            }
            for (int i = 0; i < exact.size() && i < LONGEST_LOOKUP_LIMIT; i++) {
                addToPool(pool, exact.get(i), 1.0f, consumed >= input.length(), consumed);
                added.add(exact.get(i).word);
            }
            return added;
        }
        return added;
    }

    /**
     * 从 {@code pos} 起枚举"每一段都是完整音节"的前缀，按音节列表交出来。
     *
     * <p>只往下走最多 {@link #LONGEST_LOOKUP_SYLLABLES} 个音节，总条数也有上限：
     * {@code xian} 既能切 xian 也能切 xi+an，长输入里这种歧义是乘起来的。
     */
    private static void collectSyllablePrefixes(String s, int pos, List<String> syllables,
                                                List<List<String>> out) {
        if (out.size() >= LONGEST_LOOKUP_PREFIXES) {
            return;
        }
        if (!syllables.isEmpty()) {
            out.add(new ArrayList<>(syllables));
        }
        if (syllables.size() >= LONGEST_LOOKUP_SYLLABLES || pos >= s.length()) {
            return;
        }
        int maxLen = Math.min(6, s.length() - pos);
        for (int len = 1; len <= maxLen; len++) {
            String segment = s.substring(pos, pos + len);
            if (!PinyinSyllables.isValid(segment)) {
                continue;
            }
            syllables.add(segment);
            collectSyllablePrefixes(s, pos + len, syllables, out);
            syllables.remove(syllables.size() - 1);
        }
    }


    /**
     * 把一条切法里的音节**串成若干个词**，拼满整串输入。
     *
     * 这是"任何拼音都能出字"的兜底。词库里没有「一抖」这个词，但「一」和「抖」
     * 都在，那就把它们接起来当候选 —— 用户打的很多是词组、口语、临时搭配，词典里
     * 不可能都有，而"打得出字"是输入法的底线。
     *
     * 只在**音节边界**上切，不重新切音节：那边已经把「xian = xian / xi+an」这类
     * 歧义穷举过了（{@code paths} 就是那些切法），这里再切一遍是把同一件事做两遍。
     */
    private void addComposed(Map<String, Match> pool, List<List<String>> paths, String input) {
        Map<String, Chain> best = new LinkedHashMap<>();
        for (List<String> way : paths) {
            collectComposed(best, way);
        }
        if (best.isEmpty()) {
            return;
        }
        List<Chain> chains = new ArrayList<>(best.values());
        chains.sort((a, b) -> Float.compare(b.effectiveLog, a.effectiveLog));

        // 先按"用了几段"分层，层内再按尾字轮转，最后各层轮流取。
        //
        // 分层这一步是必须的。拼接的分数就是把各部分的词频加起来再扣罚分，而罚分
        // 按段数扣 —— 可段数一多，多出来的那个高频词往往比罚分还值钱。打 luoxia：
        // 「路哦下」（三段，词频和约 29，扣掉 30 的罚分还剩 -1.4）会排在「落霞」
        // （两段，-3.7）**前面**，前四十个名额全被这种三段垃圾占满。
        //
        // 各层的先后不再比大小：段数少不代表更该排在前面（打七个字的短语时，
        // 恰恰是段数多的那个才是正解），所以让每种段数轮流露一面。
        Map<Integer, List<Chain>> byParts = new TreeMap<>();
        for (Chain chain : chains) {
            byParts.computeIfAbsent(chain.parts, key -> new ArrayList<>()).add(chain);
        }
        List<List<Chain>> layers = new ArrayList<>(byParts.size());
        for (List<Chain> layer : byParts.values()) {
            layers.add(spreadByLastPart(layer));
        }
        List<Chain> spread = new ArrayList<>(chains.size());
        for (int rank = 0; ; rank++) {
            boolean any = false;
            for (List<Chain> layer : layers) {
                if (rank < layer.size()) {
                    spread.add(layer.get(rank));
                    any = true;
                }
            }
            if (!any) {
                break;
            }
        }

        int added = 0;
        for (Chain chain : spread) {
            if (added >= COMPOSE_LIMIT) {
                break;
            }
            if (chain.parts >= MIN_PARTS_NEEDING_WORD && chain.wordParts == 0) {
                // 三段的词全是单字摞出来的，一条都不收（理由见常量说明）。
                continue;
            }
            if (pool.containsKey(chain.word())) {
                continue; // 词典里已经有这个词了 —— 真词说了算，别拿拼出来的顶掉它
            }
            if (pool.size() >= MAX_POOL) {
                break;
            }
            Match composedMatch = new Match(chain.word(), chain.pinyin(), 1, COMPOSE_QUALITY,
                    true, false, input.length(), chain.effectiveLog);
            composedMatch.composed = true;
            pool.put(chain.word(), composedMatch);
            added++;
        }
    }

    /**
     * 按"最后一个词"轮着取一遍。
     *
     * 拼接本来就没有可靠的排序依据：纯粹把各部分的词频加起来，最高频的那个音
     * （yidou 里的「都」）会把前面几十个位置全占满。可「一都」是不是比「一抖」
     * 更该排在前面，词典数据根本答不上来。既然排不准，那就不让任何一个音霸榜 ——
     * 按尾字轮着取，每个音都露一面。
     */
    private static List<Chain> spreadByLastPart(List<Chain> chains) {
        Map<String, ArrayDeque<Chain>> byLastPart = new LinkedHashMap<>();
        for (Chain chain : chains) {
            byLastPart.computeIfAbsent(chain.part, key -> new ArrayDeque<>())
                    .addLast(chain);
        }
        List<Chain> spread = new ArrayList<>(chains.size());
        boolean progressed = true;
        while (progressed) {
            progressed = false;
            for (ArrayDeque<Chain> group : byLastPart.values()) {
                Chain next = group.pollFirst();
                if (next != null) {
                    spread.add(next);
                    progressed = true;
                }
            }
        }
        return spread;
    }

    /** 一条切法上的动态规划：把音节序列切成若干个词，凑满整串。 */
    private void collectComposed(Map<String, Chain> out, List<String> syllables) {
        int n = syllables.size();
        if (n < 2) {
            return; // 单个音节不用拼，词典里本来就有单字
        }
        List<List<Chain>> best = new ArrayList<>(n + 1);
        for (int i = 0; i <= n; i++) {
            best.add(new ArrayList<>());
        }
        best.get(0).add(Chain.root());

        for (int i = 0; i < n; i++) {
            List<Chain> from = best.get(i);
            if (from.isEmpty()) {
                continue;
            }
            for (int j = i + 1; j <= n && j - i <= MAX_COMPOSE_SYLLABLES; j++) {
                List<PinyinDict.Entry> entries =
                        dict.exact(String.join("'", syllables.subList(i, j)));
                if (entries.isEmpty()) {
                    continue;
                }
                int take = Math.min(entries.size(), COMPOSE_WORDS_PER_STEP);
                // 每个词的 log(1+词频) 在这里算一次。以前是每生成一条链都算一遍
                // （append 里现算 Math.log），八音节的输入会算二十多万次 —— 而真正
                // 不同的词总共就那几十个。
                float[] logFreqs = new float[take];
                for (int e = 0; e < take; e++) {
                    logFreqs[e] = logFreqOf(entries.get(e).freq);
                }
                List<Chain> to = best.get(j);
                // 这个位置已经攒满 beam 了，就先把门槛算出来：后面新链的分数
                // 到不了这道门槛的，**连对象都不用建**。
                //
                // 这是长输入卡顿的根子。beam 400 × 每段 14 个词 = 每段要造 5600
                // 条链，而其中能留下来的只有 400 条 —— 也就是说 93% 的对象刚造出来
                // 就被排序扔掉。八音节的输入有三十多段这样的操作，实测造链本身
                // 只要 1.7ms，为它们排序要 12.8ms（见 engine/build/phase-profile-report.txt）。
                // 门槛是"当前第 400 名的分数"，而 to 只会越攒越好，所以拿它当过滤
                // 条件是保守的：被跳过的链确实进不了最终的前 400。
                float cutoff = Float.NEGATIVE_INFINITY;
                if (to.size() >= COMPOSE_BEAM) {
                    to.sort(BY_EFFECTIVE_LOG_DESC);
                    if (to.size() > COMPOSE_BEAM) {
                        to.subList(COMPOSE_BEAM, to.size()).clear();
                    }
                    cutoff = to.get(COMPOSE_BEAM - 1).effectiveLog;
                }
                for (Chain chain : from) {
                    for (int e = 0; e < take; e++) {
                        int newParts = chain.parts + 1;
                        float newLogFreq = chain.logFreq + logFreqs[e];
                        // 用 < 而不是 <=：并列的链留在里面，免得因为浮点相等的巧合
                        // 丢掉本可以进前 400 的候选。
                        if (to.size() >= COMPOSE_BEAM
                                && Chain.effectiveLogOf(newLogFreq, newParts) < cutoff) {
                            continue;
                        }
                        PinyinDict.Entry entry = entries.get(e);
                        to.add(chain.append(entry.word, entry.pinyin, logFreqs[e]));
                    }
                }
                tick(7);
                trimBeam(to);
                tick(8);
            }
        }

        for (Chain chain : best.get(n)) {
            if (chain.parts < 2) {
                continue; // 整串本来就是一个词，那已经有候选了
            }
            String word = chain.word();
            Chain existing = out.get(word);
            if (existing == null || chain.effectiveLog > existing.effectiveLog) {
                out.put(word, chain);
            }
        }
    }

    /** log(1+词频)，下限按 1 次算（词库里有 0 次的词条）。 */
    private static float logFreqOf(int freq) {
        return (float) Math.log(1 + Math.max(1, freq));
    }

    /** 链按等效 log 词频降序。 */
    private static final Comparator<Chain> BY_EFFECTIVE_LOG_DESC =
            (a, b) -> Float.compare(b.effectiveLog, a.effectiveLog);

    /** 某个音节位置上的链太多就按分砍尾巴。这是**单点**的闸门，不是全局限额。 */
    private static void trimBeam(List<Chain> chains) {
        if (chains.size() <= COMPOSE_BEAM) {
            return;
        }
        chains.sort(BY_EFFECTIVE_LOG_DESC);
        chains.subList(COMPOSE_BEAM, chains.size()).clear();
    }

    /**
     * 若干个词首尾相接拼出来的一条链。
     *
     * 链**不在生成的时候拼字符串**，只把"自己这一段"记下来、指回父链，整串等到
     * 真正要当候选时才拼（{@link #word()} / {@link #pinyin()}）。
     *
     * 这是量出来的：八音节的输入要生成二十多万条中间链，而其中只有四百条能留在
     * beam 里、最后只有四十条进候选栏。原来每生成一条就拼一次字符串（词串和拼音串
     * 各一次），等于为了四十条候选做了二十万次没人看的字符串拼接 —— 长输入卡顿
     * 的绝大部分就在这里。现在字符串拼接只发生在留下来的那些链上。
     */
    private static final class Chain {
        /** 父链；根链为 null。 */
        private final Chain parent;
        /** 本段那个词。 */
        final String part;
        /** 本段那个词的拼音。 */
        final String partPinyin;
        /** 各词 log(1+词频) 之和。 */
        final float logFreq;
        final int parts;
        /**
         * 这条链里有几段本身就是词库里的**多字词**（不是单字）。
         *
         * 它是"这条链到底是拼出了一个词，还是只把几个常见单字摞在一起"的唯一
         * 可靠依据 —— 判断必须在**拼接的当下**做，因为只有那会儿才知道每一段
         * 对应的是词库里的哪个词条：事后拿整串汉字去做分词，"复古啊"能切出
         * 「复古」，而它其实是 fu + gu + a 三段各自选字凑出来的，跟"复古"这个
         * 词没有关系。见 {@link #MIN_PARTS_NEEDING_WORD}。
         */
        final int wordParts;
        /** 扣掉拼接罚分之后的等效 log 词频，排序和打分都用它。 */
        final float effectiveLog;
        /** 整串（惰性拼好之后缓存下来）。 */
        private String word;
        private String pinyin;

        private Chain(Chain parent, String part, String partPinyin, float logFreq, int parts,
                      int wordParts) {
            this.parent = parent;
            this.part = part;
            this.partPinyin = partPinyin;
            this.logFreq = logFreq;
            this.parts = parts;
            this.wordParts = wordParts;
            this.effectiveLog = effectiveLogOf(logFreq, parts);
        }

        /**
         * 扣掉拼接罚分之后的等效 log 词频。
         *
         * 单独抽出来是为了让"生成链"和"判断这条链还有没有戏"用**同一个**算法 ——
         * 两处各写一遍，改了罚分规则就会一边改一边忘，门槛和实际分数对不上，
         * 被过滤掉的链有可能是本该留下的。
         */
        static float effectiveLogOf(float logFreq, int parts) {
            return parts <= 1 ? logFreq : logFreq - COMPOSE_PENALTY * parts;
        }

        /** 空链，DP 的起点。 */
        static Chain root() {
            return new Chain(null, "", "", 0f, 0, 0);
        }

        Chain append(String moreWord, String morePinyin, float moreLogFreq) {
            // 这一段是词库里的多字词吗？只有 DP 走到这一步才知道，所以要在这儿记账。
            int moreWordParts = moreWord.length() >= 2 ? 1 : 0;
            return new Chain(this, moreWord, morePinyin, logFreq + moreLogFreq, parts + 1,
                    wordParts + moreWordParts);
        }

        /** 整串汉字。 */
        String word() {
            if (word == null) {
                word = parent == null ? part : parent.word() + part;
            }
            return word;
        }

        /** 整串拼音（音节之间用撇号连）。 */
        String pinyin() {
            if (pinyin == null) {
                if (parent == null || parent.parts == 0) {
                    pinyin = partPinyin;
                } else {
                    pinyin = parent.pinyin() + "'" + partPinyin;
                }
            }
            return pinyin;
        }
    }

    // ------------------------------------------------------------ 字格整句 ----

    /**
     * 把整串输入解释成一个**字序列**，作为候选放进来。
     *
     * 这是长句的来源。`wysdshzge` 这种输入词级路径给不出一整句（音节都切不出来），
     * 只能给一串半截候选让用户逐字选；字格按"每个拼音位置出一批候选字、模型按
     * 上文逐位选"解出「我要说的是这个」，用户一次就能上屏。
     *
     * **已经在池子里的词一律跳过。** 词级路径能给出这个词，说明它是词库里真实
     * 存在的条目，那它的词频比字格估出来的等效词频可信得多 —— 这条规则同时保证了
     * 「打 nihao 仍然出你好」这类老行为一点没变。
     *
     * 整句的"等效词频"取组成它的每个字在词库里的次数，按字平均。这样它和词级
     * 候选的 {@code log(1+词频)} 落在同一把尺子上：整句不会因为字多就在求和上
     * 占便宜（旧版的组合候选正是栽在这个求和上）。
     */
    private void addDecoded(Map<String, Match> pool, String input, int[] seed) {
        if (input.length() < DECODE_MIN_LEN) {
            return;
        }
        int added = 0;
        // 输入**切不成完整音节**（全首字母、或者打了错音节）时，解码器给出的整句
        // 只能靠猜：每个字母有几十个声母字可选，组合爆炸，模型也没见过这种残缺
        // 上文。实测两条的分不开 —— `nimenzaiganma` 的正确解「你们在干吗」模型
        // 平均 -1.97，而 `nhxddx` 的垃圾「宁海县的新」是 -1.86，垃圾反而更高。
        //
        // 所以这类输入**不按模型分筛，按总分筛**：解出来的整句如果连自己算出来的
        // 总分都是负的，说明既没词库支撑、模型也不看好，那就别摆出来恶心人 ——
        // 这种输入正确的用法本来就是逐字选（单字候选全是正分，排在后面等着）。
        //
        // **但"正打到最后一个音节"不算这类**（见 isTypedToTheLastSyllable）：
        // 打 mingtianw 的 `w` 是 wang/wo/wei 的头，前面 mingtian 已经完整，
        // 用户的意图清楚得不能再清楚。整串解的分是负的因为长句的对数概率本来就
        // 一路累加，跟"模型不看好"是两回事 —— 按分数一律丢掉，用户就永远看不到
        // "边打边猜"的整句，只剩「名」「敏感」这类半截字。
        boolean splittable = PinyinSyllables.canSplitIntoFullSyllables(plainOf(input))
                || isTypedToTheLastSyllable(plainOf(input));
        for (SentenceDecoder.Candidate item : decoder.decode(input, seed, DECODE_LIMIT)) {
            // 只收**完整解**。部分解（吃到一半的）对候选没有价值 —— 那个位置上的
            // 单字，词级路径已经用"只吃一个字母"的方式给出来了，而且给出的
            // consumed 才是对的。放进来只会把单字的 consumed 带偏。
            if (!item.complete || item.text.isEmpty()) {
                continue;
            }
            // **含英文字母的解码豁免**：中英混排（`woyongpythonxiechengxu`）本来
            // 就切不成完整音节，它的整句分也常常是负的，可它是唯一能打出这句话的
            // 路 —— 拼音那一路压根认不出 python。凡是解出来的文本里带 ASCII 字母的，
            // 说明它靠"句中认英文词"才成立，那是功能不是噪声。
            if (!splittable && item.score < 0f && !hasAsciiLetter(item.text)) {
                continue;
            }
            Match existing = pool.get(item.text);
            if (existing != null && !existing.composed) {
                // 词库里真有这个词（整词/前缀/音节树命中）—— 那条路说了算，
                // 「打 nihao 出你好」不受影响。
                //
                // 但**组合候选要让位**：它和解码器解释的是同一串输入，而组合的
                // 分数是"各段词频之和减罚分"，看不见字序、也看不见上下文。
                // 不让位会怎样：`mingtianwoyaoqugongsi` 里，「名天我要去公司」先被
                // 组合路径收下（「名」的字频比「明」高），解码器算出的
                // 「明天我要去公司」因为重名被整个跳过 —— 解码器白算一场。
                continue;
            }
            if (added >= DECODED_LIMIT || pool.size() >= MAX_POOL) {
                return;
            }
            // **整句是拼出来的，不是词典里真有的词。** 它必须和组合候选同一档，
            // 排在真词后面 —— 不这么做，打 nihao 时字格会给出「你好哦」（三个都是
            // 高频字，按字平均的等效词频比「你好」还高），把真词挤到后面去；
            // 打 konge 时会给出「空虐」压掉「空格」。字序列"每个字都常见"和
            // "这几个字连起来是个词"是两回事，前者撑不起一条候选。
            // **分数用解码器自己算出来的那个。** 这里曾经拿"各字的平均词频"重算
            // 一遍，想让它和词级候选落在同一把尺子上 —— 结果是解码器辛苦选出来的
            // 字序被整条抹掉：解码器说「明天我要去公司」优于「名天我要去公司」，
            // 而按平均字频算，「名」比「明」常见，于是「名天…」又反超回去。
            // 字格解出来的东西，好坏只有它自己的分数知道。
            Match match = new Match(item.text, input, 1, COMPOSE_QUALITY,
                    true, false, item.consumed, item.score);
            match.composed = true;
            match.decoded = true;
            match.modelAverage = item.modelAverage;
            pool.put(item.text, match);
            added++;
        }
    }

    /**
     * 这一串是不是"整句全拼，只有最后一个音节还没打完"。
     *
     * <p>打 {@code mingtianw} 时，前面的 {@code mingtian} 是完整音节，末尾的
     * {@code w} 是 wang / wo / wei 这些音节的共同开头。用户明摆着在打一句全拼，
     * 只是最后一个字还没打完 —— 这时解码器给出的「明天我」就是他要的，不该因为
     * 长句对数概率累加成负数而被丢掉。
     *
     * <p>判据要求末尾那一段**必须是音节前缀、且不是完整音节**，前面一段必须
     * 能切成完整音节。所以 {@code nhxddx} 这种首字母串仍然不满足：它的
     * {@code nhxdd} 切不开，正确的用法是逐字选。
     */
    private static boolean isTypedToTheLastSyllable(String flat) {
        if (flat.length() < 2) {
            return false;
        }
        for (int cut = flat.length() - 1; cut >= 1; cut--) {
            String tail = flat.substring(cut);
            if (!PinyinSyllables.isSyllablePrefix(tail)
                    || PinyinSyllables.isValid(tail)) {
                continue;
            }
            if (PinyinSyllables.canSplitIntoFullSyllables(flat.substring(0, cut))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 长句：逐字拼接出一条候选，遇到没把握的字就断在前一个字。
     *
     * <p>这是用户明确要的口径 —— 长句不要给一堆"可能对"的完整句，而是给一条
     * 有把握的前缀。候选只收一条，剩下那半句用户可以接着打。
     *
     * <p>{@code consumed} 必须是断点处的字符数，不能用整串长度：选中它上屏之后，
     * 后面没解出来的字母要留在输入框里继续拼。
     */
    private void addChainDecoded(Map<String, Match> pool, String input, String rawInput,
                                 int[] seed) {
        String text;
        int consumed;
        float score;
        float average;
        boolean complete;
        if (pinyinDecoder != null) {
            // 带拼音输入的模型：一次前向拿到每位分布，逐位往下拼。
            PinyinDecoder.Result item = pinyinDecoder.decodeChain(input, seed);
            if (item == null || item.text.isEmpty()) {
                return;
            }
            text = item.text;
            consumed = item.consumed > 0
                    ? Math.min(item.consumed, input.length()) : input.length();
            score = item.score;
            average = item.average;
            complete = consumed == input.length();
        } else {
            // 主语言模型这条路（生产环境走的就是它）：逐位打分，逐位往下拼。
            SentenceDecoder.Candidate item =
                    decoder.decodeChain(input, seed, SentenceDecoder.CHAIN_MAX_MODEL_GAP);
            if (item == null || item.text.isEmpty()) {
                return;
            }
            text = item.text;
            consumed = Math.min(item.consumed, input.length());
            score = item.score;
            average = item.modelAverage;
            complete = item.complete;
        }
        Match existing = pool.get(text);
        if (existing != null && !existing.composed) {
            // 词库里真有这个词，词库那条路说了算。
            return;
        }
        // 拼接出来的整句是"拼的"，不是词库词，和组合候选同一档。
        Match match = new Match(text, rawInput, 1, COMPOSE_QUALITY,
                complete, false, consumed, score);
        match.composed = true;
        match.decoded = true;
        match.modelAverage = average;
        pool.put(text, match);
    }

    /**
     * 用带拼音输入的模型出整句候选。
     *
     * <p>和 {@link #addDecoded} 的差别：那个是逐音节 beam + 只往左看；这里是
     * 整串拼音一次前向，每个音节拿到分布时已经看过后面所有音节，所以
     * 「penyou」能出「朋友」（用户敲的是 pen，正确的字读 peng）。
     *
     * <p>准入沿用同一条口径：只收"整串都被吃完"的解；词库里已经有这个词时
     * 让词库那条路说了算；分数用模型自己算的，不再拿字频重算。
     */
    /** 池里有没有"整条精确命中词库"的候选（用来判断解码还有没有必要跑）。 */
    private static boolean exactCovered(Map<String, Match> pool, String input) {
        for (Match match : pool.values()) {
            if (!match.composed && !match.decoded && !match.fuzzy
                    && match.consumed == input.length()) {
                return true;
            }
        }
        return false;
    }

    private void addPinyinDecoded(Map<String, Match> pool, String input, String rawInput,
                                  int[] seed) {
        if (input.length() < DECODE_MIN_LEN) {
            return;
        }
        boolean splittable = PinyinSyllables.canSplitIntoFullSyllables(plainOf(input));
        int added = 0;
        for (PinyinDecoder.Result item : pinyinDecoder.decode(input, seed, DECODED_LIMIT)) {
            if (item.text.isEmpty()) {
                continue;
            }
            if (!splittable && item.score < 0f && !hasAsciiLetter(item.text)) {
                continue;
            }
            Match existing = pool.get(item.text);
            if (existing != null && !existing.composed) {
                continue;
            }
            if (added >= DECODED_LIMIT || pool.size() >= MAX_POOL) {
                return;
            }
            Match match = new Match(item.text, rawInput, 1, COMPOSE_QUALITY,
                    true, false, input.length(), item.score);
            match.composed = true;
            match.decoded = true;
            match.modelAverage = item.average;
            pool.put(item.text, match);
            added++;
        }
    }

    /** 这段文本里有没有 ASCII 字母（中英混排的解码候选靠它认出来）。 */
    private static boolean hasAsciiLetter(String text) {        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')) {
                return true;
            }
        }
        return false;
    }

    /** 去掉调用方可能加进来的音节分隔符，得到真正的字母串。 */
    private static String plainOf(String input) {
        return input.replace("'", "").replace(" ", "");
    }

    /** 一个字符串里各字在词库中的 log(1+词频) 的平均值。 */
    private float averageCharLogFreq(String text) {
        float sum = 0f;
        for (int i = 0; i < text.length(); i++) {
            String ch = String.valueOf(text.charAt(i));
            int freq = DECODED_FALLBACK_FREQ;
            String pinyin = dict.charPinyin(ch);
            if (pinyin != null) {
                for (PinyinDict.Entry entry : dict.exact(pinyin)) {
                    if (entry.word.equals(ch)) {
                        freq = entry.freq;
                        break;
                    }
                }
            }
            sum += (float) Math.log(1 + Math.max(1, freq));
        }
        return text.isEmpty() ? 0f : sum / text.length();
    }

    // ------------------------------------------------------------ 英文 ----

    /**
     * 英文候选的分数怎么折算。
     *
     * 英文词表的频次（google-10000 的排名换算，2~10001）和中文词频（1~几十万）
     * 根本不是一个口径上的数，直接拿来比就是比谁的表大。所以折算成"等效 log 词频"
     * 时要乘一个折扣，**把"以中文为准"写进规则里** —— 而不是让英文词顶着一个固定
     * 的高分常年霸在候选栏最前面。
     *
     * 三档折扣，对应三种匹配程度：
     *
     *   整串正好是一个英文词       × 0.85   正常参与排序，但比同频的中文词低一档
     *   整串还读得出拼音           × 0.12   让位给中文（he / an / me 这些两栖串）
     *   只是英文词的前缀、没打全   × 0.15   往后排
     *
     * 后两档给得这么低是实测出来的，不是拍脑袋。英文词频是 google-10000 的**排名
     * 换算**（the 约 10000），而中文词频是 rime-essay 的**真实计数**，两张表的
     * 尺度根本不一样 —— 一个常见英文词折算下来 log 有 9.2，而中文常用单字
     * （「安」「河」这些）反而只有 1~2。第一版后两档给的是 0.45 / 0.35，
     * 结果打 `an` / `me` / `no` 时英文词稳稳压着中文单字排第 0。
     *
     * 早先还有三个固定值（25 / 9 / 6.5）。25 那个是专门给 `dsh` 的：它既是英文词，
     * 又是「的时候」的简拼，不给高一点就会被压到候选栏外面、用户一个候选都看不见。
     * 代价是**所有**切不出音节的串都拿 25，压过一切中文，英文候选于是常年占着第 0 位。
     *
     * 现在不这么干了：dsh 在词表里的频次本来就是人工给的高值（30000），按词频折算
     * 下来 log ≈ 8.8，够排进候选栏，但不再是无条件置顶 —— 它要和「的时候」这些
     * 简拼词真刀真枪比一比。
     */
    private static final float ENGLISH_EXACT_FACTOR = 0.85f;
    /** 整串读得出拼音时的英文词：让位给中文。 */
    private static final float ENGLISH_PINYIN_EXACT_FACTOR = 0.12f;
    // 原来还有一个 ENGLISH_PREFIX_FACTOR = 0.15f，给"只是英文词前缀、没打全"的那批
    // 用的。用户要求"打完整才出现英语单词选项"，前缀展开整条路已经删掉，这个常量
    // 也就没有引用点了 —— 留着只会让人以为那条路还在。

    /**
     * 英文候选。
     *
     * 打长句时中英混排是常态（「我用python写的」），而拼音那套音节切分对 `python`
     * 这种串本来就无能为力 —— `py` 不是普通话音节。所以这一路不参与解码，它就是
     * 在输入串里找"以它开头的英文词"，直接作为候选摆出来。
     *
     * 词频折成一个固定的等效 log 值，而不是拿英文词表的频次去和中文词频比 ——
     * 两个来源的计数口径完全不同，直接比就是比谁的表大。整串正好是一个英文词
     * 时给高一点，让它压过"只是前缀"的那些。
     */
    private void addEnglish(Map<String, Match> pool, String input) {
        // **只有整串正好就是一个英文词时，才给英文候选。**
        //
        // 用户的口径："打完整才出现英语单词选项。" 之前有两种放宽：不像拼音的串
        // 展开整批前缀词，像拼音的串只收整词。
        //
        // 上一次修（1.0.64）只是补了"像拼音就不展开"：打 shi 不再冒出 shipping /
        // ship / shirts 压住「时」「使」「事」。可只要输入的串不像拼音（py、js、
        // go、c），一整批前缀词照样涌进来 —— 用户看到的正是"打一两个字母时英文
        // 单词都在前面"。
        //
        // 现在没有前缀这条路了：打几个字母就是几个字母，英文词只在打全时出现。
        // 同时读得出拼音的那些（an / he / she）仍然让位给中文，见下面两档折扣。
        boolean looksLikePinyin = PinyinSyllables.isSyllablePrefix(input);
        for (EnglishDictionary.Entry entry : english.matching(input, ENGLISH_LIMIT)) {
            if (!entry.word.equals(input)) {
                continue;
            }
            float factor = looksLikePinyin
                    ? ENGLISH_PINYIN_EXACT_FACTOR : ENGLISH_EXACT_FACTOR;
            float logFreq = (float) Math.log(1 + entry.freq) * factor;
            Match existing = pool.get(entry.word);
            if (existing != null) {
                if (Float.isNaN(existing.logScoreOverride)
                        || existing.logScoreOverride >= logFreq) {
                    continue;
                }
                Match better = new Match(entry.word, input, 1,
                        1.0f, true, false, input.length(), logFreq);
                better.english = true;
                pool.put(entry.word, better);
                continue;
            }
            if (pool.size() >= MAX_POOL) {
                return;
            }
            Match fresh = new Match(entry.word, input, 1,
                    1.0f, true, false, input.length(), logFreq);
            fresh.english = true;
            pool.put(entry.word, fresh);
        }
    }

    // ------------------------------------------------------------ 联想 ----

    /**
     * 联想：照着上文，猜接下来要打什么。
     *
     * <p><b>模型参与，但只参与一半：</b>先用词频、应用内词频、词对条件概率选出
     * 候选池，再用模型按"下一个词从哪个字起头"重排一遍（见
     * {@link #refineSuggestionsWithModel}）。模型不参与筛池子，因为它的输出是
     * 字表上的分数，不是词表 —— 反过来"只让模型选、不管词频"，冷启动时会退化成
     * 一个随机词表。两层合起来才是完整的一路。
     *
     * <p>词频那一层：用户自己打过一次「今天 → 天气」，词对加成让这件事立刻生效，
     * 不必等模型泛化。这一层是"用得越多越准"的保证。
     */
    public List<Suggestion> suggestions(int limit) {
        String previous = lastCommittedWord;
        if (limit <= 0 || previous == null || previous.isEmpty()) {
            suggestCache = Collections.emptyList();
            suggestCacheKey = null;
            return suggestCache;
        }
        int slot = appSlots.slotFor(packageName);
        String key = previous + '\u0001' + slot + '\u0001' + limit;
        if (key.equals(suggestCacheKey)) {
            return suggestCache;
        }

        LinkedHashSet<String> pool = new LinkedHashSet<>();
        for (String word : allWords) {
            pool.add(word);
        }
        // 用户在这个应用里最常打的词，以及在这个上文后面打过的词 —— 后者可能
        // 压根不在内置词库里，可它偏偏最可能是下一个词
        pool.addAll(learning.topWords(packageName, USER_WORD_CANDIDATES));
        pool.addAll(learning.nextWords(previous, USER_WORD_CANDIDATES));

        List<String> decisive = new ArrayList<>();
        for (String word : learning.nextWords(previous, USER_WORD_CANDIDATES)) {
            if (learning.pairBoost(previous, word) >= PAIR_CONFIDENCE) {
                decisive.add(word);
            }
        }
        decisive.sort((a, b) -> Float.compare(
                learning.pairBoost(previous, b), learning.pairBoost(previous, a)));
        if (decisive.size() > TOP_PAIRS) {
            decisive = new ArrayList<>(decisive.subList(0, TOP_PAIRS));
        }
        Set<String> topPairs = new LinkedHashSet<>(decisive);

        Map<String, Float> baseScore = new HashMap<>(pool.size() * 2);
        for (int i = 0; i < allWords.length; i++) {
            baseScore.put(allWords[i], W_SUGGEST_DICT * allWordLogFreq[i]);
        }

        List<Suggestion> ranked = new ArrayList<>(pool.size());
        for (String word : pool) {
            if (word == null || word.equals(previous) || word.isEmpty()) {
                // 不联想它自己 —— 连着打两个同样的词是极少数情况
                continue;
            }
            Float base = baseScore.get(word);
            if (base == null) {
                base = W_SUGGEST_DICT * (float) Math.log(2);
            }
            float score = base + W_APP * learning.appBoost(packageName, word);
            float pair = learning.pairBoost(previous, word);
            if (pair > 0f) {
                score += W_PAIR * pair;
                if (topPairs.contains(word)) {
                    score += PAIR_PRIORITY;
                }
            }
            ranked.add(new Suggestion(word, score));
        }
        ranked.sort((a, b) -> Float.compare(b.score, a.score));
        // 用户自己打过这个词对（"今天 → 天气"）时，模型不许再改次序。
        //
        // 精排的做法是"组内按模型名次重新发分"，那会把词对账本挣来的分吃掉 ——
        // 实测：刚打过一次的词对，被模型挤到 15 名开外。用户亲手打过的顺序比
        // 模型的猜测可信得多，所以这种场合整条精排跳过。
        if (topPairs.isEmpty()) {
            ranked = refineSuggestionsWithModel(ranked);
        }
        if (ranked.size() > limit) {
            ranked = new ArrayList<>(ranked.subList(0, limit));
        }
        suggestCache = ranked;
        suggestCacheKey = key;
        return ranked;
    }

    /** 上一次算出来的联想候选。 */
    public List<Suggestion> lastSuggestions() {
        return suggestCache;
    }

    /**
     * 联想里模型分的权重。
     *
     * <p>模型给的是"下一个字是谁"的对数概率（经过候选内归一化后大致落在
     * [-log(候选数), 0]），词频给的是 log(1+次数)（0 到 15 上下）。两样都在
     * 对数空间，但模型这一侧的动态范围小得多，所以给一个放大系数，让它真的
     * 能改变次序，而不是被词频淹掉。具体倍数靠
     * engine/build/suggestion-cold-report.txt 去调。
     */
    private static final float W_SUGGEST_MODEL = 3.0f;

    /**
     * 按整词精算的候选个数。
     *
     * <p>首字分只用来粗筛：它回答"下一个词从哪个字起头"，同一个首字底下有多少词
     * 它一律给同分，剩下的全靠词频。所以「今天」后面排的是「天 / 天天 / 天赋 /
     * 天下 / 天才」这一整串天字词，「天气」反而排到第九。
     *
     * <p>粗筛之后对这几十个词做**整词逐字**的打分：`天气` 的分数来自
     * P(天|今天) · P(气|今天 天)，`天赋` 来自 P(天|今天) · P(赋|今天 天)，
     * 两者在第二个字上就能分开。一次前向约 0.9ms，60 个词平均两字就是一百多次，
     * 一百毫秒上下 —— 联想是上屏之后才刷新的，这个代价可以接受。
     *
     * <p>只对粗筛出来的这一批算，是因为整池（几万词）逐字算要几百毫秒，而上屏
     * 之后每次都要算一遍。粗筛限定了"模型认为下一个字可能是谁"，精算只在这批
     * 里比高低，两层合起来才既有分辨率又不卡。
     */
    private static final int SUGGEST_REFINE_POOL = 60;

    /** 整词精算时最多看几个字。再往后算，越往后越容易被词长本身惩罚。 */
    private static final int SUGGEST_REFINE_MAX_CHARS = 3;

    /**
     * 用模型把联想候选重排一遍。
     *
     * <p>这条路原来**一步都不走模型**：分数 = 词库词频 + 应用内词频 + 用户打过的
     * 词对。冷启动时账本全空，它就退化成"给你最常用的那十个词"，和一个真正的
     * 联想毫无关系（实测前 10 命中 0.4%）。
     *
     * <p>模型恰好是为这件事训练的：它回答的就是"在这个上文之后，下一个 token 是
     * 谁"。先用 {@link NeuralRanker#scoresAll} 把整个字表打一遍分（几毫秒），每个词
     * 取**首字**的分做粗筛；再对粗筛出来的前 {@link #SUGGEST_REFINE_POOL} 个词
     * 按整词逐字重算一次（见那里的说明）。同一首字底下的词，"天气"和"天赋"就是
     * 靠这第二层分开的。
     */
    private List<Suggestion> refineSuggestionsWithModel(List<Suggestion> ranked) {
        if (ranked.size() < 2) {
            return ranked;
        }
        NeuralRanker.Context base = ranker.context(contextTokens());
        if (base == null) {
            // 没有上文（刚点进输入框、或者光标停在行首）。模型没有可看的东西，
            // 让它不表态，顺序完全交给词频 —— 这和候选排序里那条口径一致。
            return ranked;
        }
        float[] charScores = new float[ranker.tokenCount()];
        ranker.scoresAll(base, charScores);

        int n = ranked.size();
        float[] logits = new float[n];
        // 首字相同的候选归成一组，组内再用整词分定先后。
        Map<Integer, List<Integer>> byFirst = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            int[] tokens = vocab.charsOf(ranked.get(i).word);
            int first = tokens.length == 0 ? -1 : tokens[0];
            logits[i] = first < 0 ? 0f : charScores[first];
            if (first >= 0) {
                byFirst.computeIfAbsent(first, k -> new ArrayList<>()).add(i);
            }
        }
        // **按首字分从高到低处理组**，预算用完就停。
        //
        // 这个顺序不能省。第一版用 HashMap 迭代（顺序不确定），预算一上来就被
        // 某个无关首字的组吃光，"天"字组根本没轮到 —— 输出和改之前一字不差，
        // 白跑了两轮评测。首字分高的组才是模型认为"下一个字可能是它"的那些，
        // 精算的预算当然该先给他们。
        List<Integer> groupOrder = new ArrayList<>(byFirst.keySet());
        groupOrder.sort((a, b) -> Float.compare(charScores[b], charScores[a]));

        // **组内**按整词逐字平均分重新排名，然后把**组内原有的分数**按新名次
        // 重新发放。分数集合不变，所以跨组的先后一点不受影响，变的只是同首字
        // 那些词彼此的位置。
        //
        // 为什么不能直接把整词分加进去：两者的量级根本不是一把尺子（首字 logit
        // 实测 -7 上下，整词平均 -5 到 +1）。直接相加会把整批精算过的候选抬高或
        // 压低，跨组次序全乱 —— 试过，语料前 10 命中从 6.0% 掉到 3.6%，
        // 「今天」后面出来的是一串「的 了 我 是 在」。
        //
        // 为什么不能用一个小偏移：偏移必须远小于组内分数差才不影响原有的词频
        // 信号，那样它又小到改变不了任何次序（试过 0.05，输出和改之前一模一样）。
        // 置换没有这个矛盾：名次完全由模型定，分数区间完全由词频定。
        float[] finalScore = new float[n];
        for (int i = 0; i < n; i++) {
            finalScore[i] = ranked.get(i).score;
        }
        int refined = 0;
        for (int first : groupOrder) {
            List<Integer> group = byFirst.get(first);
            if (group.size() < 2 || refined >= SUGGEST_REFINE_POOL) {
                continue;
            }
            int take = Math.min(group.size(), SUGGEST_REFINE_POOL - refined);
            float[] whole = new float[take];
            for (int k = 0; k < take; k++) {
                whole[k] = modelScoreSequential(base, ranked.get(group.get(k)).word,
                        SUGGEST_REFINE_MAX_CHARS);
                refined++;
            }
            Integer[] order = new Integer[take];
            for (int k = 0; k < take; k++) {
                order[k] = k;
            }
            Arrays.sort(order, (a, b) -> Float.compare(whole[b], whole[a]));
            // 组内原有的那些分数，降序摆好，按新名次依次发放。
            float[] slots = new float[take];
            for (int k = 0; k < take; k++) {
                slots[k] = ranked.get(group.get(k)).score;
            }
            Arrays.sort(slots);
            for (int rank = 0; rank < take; rank++) {
                finalScore[group.get(order[rank])] = slots[take - 1 - rank];
            }
        }
        // 打分时在 base 上派生了子节点，丢掉，别让它们随每次上屏累积。
        base.clearChildren();

        float max = Float.NEGATIVE_INFINITY;
        for (float value : logits) {
            if (value > max) {
                max = value;
            }
        }
        // 在候选集合内做一次 softmax：模型学的是"全部 token 里下一个是谁"，
        // 直接拿全局 logit 去和词频相加，等于拿全局分布去量一小撮候选。
        float sum = 0f;
        for (float value : logits) {
            sum += (float) Math.exp(value - max);
        }
        if (!(sum > 0f)) {
            return ranked;
        }
        float logSum = max + (float) Math.log(sum);
        List<Suggestion> rescore = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            Suggestion s = ranked.get(i);
            float fresh = W_SUGGEST_MODEL * (logits[i] - logSum);
            rescore.add(new Suggestion(s.word, finalScore[i] + fresh));
        }
        rescore.sort((a, b) -> Float.compare(b.score, a.score));
        return rescore;
    }
    // ------------------------------------------------------------ 学习 ----

    /**
     * 用户上屏了一个词。
     *
     * @param input 触发这次选择的拼音串（纠错表就是按它索引的）
     * @param word  上屏的词
     */
    /**
     * Android 层同步过来的"当前还剩多少拼音"。
     *
     * <p>自造词的累积**不看"这一串拼音有没有被选完"**（见
     * {@link #rememberComposition}），但要用它来分辨两件不同的事：
     *
     *   · 上屏一个词之后 Android 层报上来的空拼音 —— 那是"这一次输入选完了"，
     *     攒下的字要留着（用户选「机」之后还要选「班」）；
     *   · 用户把拼音删光了 —— 那是一次输入放弃，攒下的作废，否则重打一遍会和
     *     上一次的字拼成一个他没打过的词。
     *
     * 两者靠 {@link #compositionJustCommitted} 区分。
     *
     * @param composing 当前的拼音串；空串表示这一次输入告一段落
     */
    public void onComposing(String composing) {
        if (composing != null && !composing.isEmpty()) {
            return;
        }
        if (compositionJustCommitted) {
            compositionJustCommitted = false;
            return;
        }
        compositionWords.clear();
        compositionPinyins.clear();
        compositionLastWord = null;
    }

    /**
     * 当前攒到一半的自造词里有几个字。测试用。
     *
     * 自造词要累计到门槛才生效（见 UserDictionary.MIN_COUNT），在那之前从外部
     * 什么也看不出来 —— 只有这个数能回答"攒的东西还在不在"。
     */
    public int compositionCountForTest() {
        return compositionWords.size();
    }

    public void commit(String input, String word) {
        commit(input, word, "");
    }

    /**
     * 用户上屏了一个词。
     *
     * @param input 触发这次选择的拼音串（被这个词吃掉的那一段）；纠错表按它索引
     * @param word  上屏的词
     * @param rest  选择之后**还剩多少拼音没被吃掉**；空串表示这次输入已经选完了。
     *              自造词靠它划边界，见 {@link #rememberComposition}。
     */
    public void commit(String input, String word, String rest) {
        if (word == null || word.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        EditTracker.Correction fix = editTracker.commit(input, word, precedingText, now);

        learning.recordCommit(packageName, word);
        // 词里的每个字也各记一次：用户选「天气」，说明他认可「天」和「气」，
        // 下次打 tian 时「天」该排得更前。只记整词的话，**选词永远不会动单字的
        // 频率** —— 用户报的正是这个（"输入词选字的时候是不是没有改变字的使用
        // 频率"）。这些补记只进排序用的使用分，不进按应用的统计。
        if (word.length() > 1) {
            for (int i = 0; i < word.length(); i++) {
                learning.recordWordPart(String.valueOf(word.charAt(i)));
            }
        }
        if (fix != null) {
            learning.recordCorrection(fix.precedingText, fix.pinyin, fix.rejected, fix.accepted);
        }
        // 这次选中的词是靠容错猜出来的（他多打/打错了一个字母）。
        // 把这个"输入串 → 词"记下来，下次同样的输入就不用再猜一遍了。
        if (isFuzzySelection(word)) {
            learning.recordInputFix(input, word);
        }
        // 连着打的时候记一笔"上一个词 → 这个词"。联想的准确度主要靠它。
        // 隔得久了就不记 —— 那是新的一句话，两个词之间没有关系。
        if (lastCommittedWord != null && !lastCommittedWord.isEmpty()
                && now - lastCommitTime <= COMPOUND_WINDOW_MS) {
            learning.recordPair(lastCommittedWord, word);
        }
        lastCommitTime = now;
        // 在线学习要在"把这个词接到上文后面"**之前**做：学的那一刻，上文里
        // 不能已经有它自己，否则模型是在抄答案。
        learnFromCommit(word);
        // 新模型也学一步：它看到的是"上文 + 刚敲的那串拼音"，学的是同一件事。
        // 老模型学的是"这两个词连起来顺不顺"，新模型学的是"这串拼音该出什么字"，
        // 纠错能力在后者身上，所以要分别喂。
        learnPinyinFromCommit(input, word);
        // 这次上屏把整串拼音吃完了，Android 层会立刻报一个空 composing。那表示
        // "这一次输入选完了"，不是"用户把拼音删光了" —— 攒下的字要留着，等下一个字。
        // 反之，如果还有剩下的拼音（rest 非空），之后来的空串就是真删光，要作废。
        compositionJustCommitted = rest == null || rest.isEmpty();
        rememberComposition(input, rest, word, phoneticPinyin(word, selectedPinyinOf(word)));
        rememberPreceding(word);
        lastCommittedWord = word;
        decoder.invalidate();
        dirty = true;
    }

    /**
     * 用户从联想里点了某个词。
     *
     * 和 {@link #commit} 的区别在于没有拼音输入，所以不存在"打错了"这回事：
     * 不去碰纠错账本，也不记"输入串 → 词"的补救表。
     */
    public void commitSuggestion(String word) {
        if (word == null || word.isEmpty()) {
            return;
        }
        editTracker.commit(word, word, precedingText, System.currentTimeMillis());

        long now = System.currentTimeMillis();
        if (lastCommittedWord != null && !lastCommittedWord.isEmpty()
                && now - lastCommitTime <= COMPOUND_WINDOW_MS) {
            learning.recordPair(lastCommittedWord, word);
        }

        learning.recordCommit(packageName, word);
        // 同上：联想里点出来的词也说明它里面的字被用过
        if (word.length() > 1) {
            for (int i = 0; i < word.length(); i++) {
                learning.recordWordPart(String.valueOf(word.charAt(i)));
            }
        }
        lastCommitTime = now;
        // 联想里点出来的词没有拼音输入，也就没有"这一次输入"可言：它自己就是一个
        // 完整的词，按整串单独记一条就行（词库里通常本来就有它）。**不能往上面那次
        // 输入的累积里塞** —— 那会把"上一串拼音里选的内容"和它拼成一个不相干的词。
        rememberWholeWord(word, canonicalPinyin(word));

        rememberPreceding(word);
        lastCommittedWord = word;
        decoder.invalidate();
        dirty = true;
    }

    /** 刚上屏的这个词，是不是从"容错猜出来"的候选里选走的。 */
    private boolean isFuzzySelection(String word) {
        for (Candidate candidate : lastCandidates) {
            if (candidate.word.equals(word)) {
                return candidate.fuzzy;
            }
        }
        return false;
    }

    /**
     * 把"这一次输入"里选中的内容攒起来，拼音被选完时合成一条自造词。
     *
     * **口径（用户定的）**：从拼音打完开始选字，一直选到这串拼音被消耗完，中间
     * 选中的内容按顺序合起来就是用户打的词。所以聚合的边界是**一次输入**，不是
     * "最近几次上屏" —— 后者会把上一次输入的尾巴和这一次输入的开头合在一起，
     * 造出「玩意啥」「啥玩意啥」这类用户从来没打过的组合（实测连打六轮会落下
     * 六条这种垃圾，而且每轮的跨轮组合和真词出现次数一样多，门槛挡不住）。
     *
     * 例：打 shawany，先选「啥」（吃掉 sha）、再选「玩意」（吃掉 wany），拼音
     * 被选完，于是记下一条「啥玩意」(`sha'wan'yi`)。
     *
     * 「一次输入」怎么认：Android 层每次上屏都会把"还剩多少拼音"一起送过来
     * （{@code rest}）。上一次剩下的那段，必须正是这一次被吃掉的那段的前身；
     * 对不上就说明中间换过一次输入（用户把拼音删了重打），攒下的作废。
     *
     * @param input  这一次被吃掉的拼音
     * @param rest   吃掉之后还剩多少拼音；空串 = 这次输入选完了
     * @param word   这次上屏的内容
     * @param pinyin word 的拼音（多字时是逐字的规范拼音，用 ' 连着）
     */
    private void rememberComposition(String input, String rest, String word, String pinyin) {
        if (pinyin == null || pinyin.isEmpty()) {
            // 这个字查不到读音，建不了带读音的词条。只跳过这一次上屏，前面攒下的不动。
            return;
        }
        long now = System.currentTimeMillis();
        // **累积的边界不看"拼音有没有被选完"。** 用户的原话是：「不要校验拼音是否
        // 输完整！……我连着选了就是词。」他打 jiban、jb、jiba、jban、jib 之后连着
        // 选「机」「班」，都该是同一个词；选「机」时候选还可能把整串 jiban 都吃掉，
        // rest 当场变空，那时候丢掉「机」就永远凑不成「机班」。
        //
        // 边界只剩两条：停顿超过 8 秒，或者用户把拼音删光了（见 onComposing）。
        if (now - compositionLastTime > COMPOUND_WINDOW_MS) {
            compositionWords.clear();
            compositionPinyins.clear();
            compositionLastWord = null;
        }
        compositionLastTime = now;
        // **新的一段从"开始拼一个新词"算起。** 上一次把拼音吃完了（rest 空），这次
        // 又带着剩下的拼音进来（rest 非空），说明用户删掉重打、开始拼下一个词了；
        // 上一次留下等合并的单字要扔掉，否则会攒成「单啥」这种跨输入的组合。
        //
        // 单字分两次打（「机」一次、「班」一次，两次 rest 都是空）不受这条影响 ——
        // 那种情况下 rest 一直是空的，正是用户说的"连着选了就是词"。
        if (!flatPinyin(rest).isEmpty() && compositionComplete) {
            compositionWords.clear();
            compositionPinyins.clear();
            compositionLastWord = null;
        }
        compositionComplete = flatPinyin(rest).isEmpty();
        // **重新开始攒的两种信号：**
        //
        //   1. 同一个字连着上屏（「报单」整词连打两遍）；
        //   2. 这次选的正是攒下的第一个字（「机班」打完紧接着又选「机」）。
        //
        // 两种都是"用户又开始打一遍这个词"。不重置就会攒成「报单报单」
        // 「机班机班」，而「报单」「机班」本身反而永远到不了三次门槛。
        boolean restart = word.equals(compositionLastWord)
                || (compositionWords.size() >= 2 && word.equals(compositionWords.get(0)));
        if (restart) {
            compositionWords.clear();
            compositionPinyins.clear();
        }
        compositionWords.add(word);
        compositionPinyins.add(pinyin);
        compositionLastWord = word;
        if (compositionWords.size() > MAX_USER_WORD_CHARS) {
            compositionWords.clear();
            compositionPinyins.clear();
            compositionLastWord = null;
            return;
        }
        String combined = String.join("", compositionWords);
        String combinedPinyin = String.join("'", compositionPinyins);
        if (combined.length() > MAX_USER_WORD_CHARS) {
            compositionWords.clear();
            compositionPinyins.clear();
            compositionLastWord = null;
            return;   // 超过 10 个字就是整句，不记
        }
        if (combined.length() < MIN_PHRASE_CHARS) {
            return;   // 只有一个字，等下一个字来合并
        }
        // **只在两种情况下记：这一次输入到此为止，或者这一串短到像个词。**
        //
        // 不设后一道闸的话，用户一个字一个字打一整句时，每多选一个字就记一条
        // 「我的是」「我的是在」「我的是在有」…… 全是跨词边界的碎片，词库很快
        // 被塞满（实测连打 6 轮就落下 6 条这种）。4 个字以内才是"词"的量级。
        boolean ended = flatPinyin(rest).isEmpty();
        if (!ended && combined.length() > MAX_PHRASE_CHARS) {
            return;
        }
        if (!dict.hasExact(combinedPinyin, combined)) {
            rememberPhrase(combinedPinyin, combined);
        }
        // 记完不清空：用户可能接着选「车」，「机班车」是另一条词条。清空会让
        // 连着选的第 3 个字丢掉前半截。但**这一次输入已经结束**时清空 —— 那一段
        // 已经完整记下来了，下一个字属于新的一个词。
        if (ended || combined.length() >= MAX_USER_WORD_CHARS) {
            compositionWords.clear();
            compositionPinyins.clear();
            compositionLastWord = null;
        }
    }

    /**
     * 去掉拼音串里的分隔符，只留字母（记录累积用的"还剩多少拼音"）。
     *
     * <p>累积已经不看"还剩多少拼音"了（见 {@link #rememberComposition}），这里留着
     * 是因为别的调用方还要把带撇号的拼音拉平成纯字母。
     */
    private static String flatPinyin(String pinyin) {
        if (pinyin == null || pinyin.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(pinyin.length());
        for (int i = 0; i < pinyin.length(); i++) {
            char ch = pinyin.charAt(i);
            if (ch != '\'') {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    /**
     * 一整个词直接上屏时（比如从联想里点的词）按整串记一条。
     *
     * 这种上屏没有拼音输入，也就没有"这一次输入"可言，所以**不能**往那串拼音的
     * 累积里塞 —— 那会把"上一串拼音里选的内容"和它拼成一个不相干的词。
     */
    private void rememberWholeWord(String word, String pinyin) {
        if (pinyin == null || pinyin.isEmpty() || !isPhraseLength(word)) {
            return;
        }
        if (dict.hasExact(pinyin, word)) {
            return;
        }
        rememberPhrase(pinyin, word);
    }

    /**
     * 这个串的长度够不够当一个短语来记：2 到 {@link #MAX_USER_WORD_CHARS} 个汉字。
     *
     * 下限挡的是单字（见 {@link #MIN_PHRASE_CHARS}），上限挡的是整句。
     */
    private static boolean isPhraseLength(String word) {
        return word.length() >= MIN_PHRASE_CHARS && word.length() <= MAX_USER_WORD_CHARS;
    }

    /**
     * 记一次短语。
     *
     * 累计到 {@link UserDictionary#MIN_COUNT} 次才插进音节树生效，之前只计数：
     * 用户随手一次输入留下的字组合不该被当成词（他给的口径是"连续输入多次的才记"）。
     * 插树那一步必须**当场**做：解码器的成词加成是查用户词库的，这一步不做，
     * 用户会看到"刚打完的词，回头打首字母还是出不来"。
     */
    /**
     * 在线学习一步：把刚上屏的内容教给模型的输出矩阵。
     *
     * 逐字来：第一个字拿当前的已上屏文本当上文，第二个字拿"上文 + 第一个字"
     * 当上文，依次类推 —— 这正是模型推理时看到的东西，学的是同一件事。
     *
     * **只动输出矩阵**（见 {@link NeuralRanker#learn}），嵌入和注意力层保持出厂
     * 状态。1.0.78 把在线训练整个砍掉，是因为当时嵌入和输出绑在一起、动输出
     * 等于动整张嵌入表；1.0.84 解绑之后这件事才重新变得便宜。
     */
    /**
     * 让带拼音的模型学一步：喂进"上文 + 这次敲的拼音"，把上屏的字推上去。
     *
     * <p>和 {@link #learnFromCommit} 的区别是它带拼音。用户敲错了也照样喂 ——
     * 训练时手误就是输入的一部分，语音模型要学的正是"这串带错的字母该出什么字"。
     *
     * <p>没有拼音输入（从联想里点的词）就不学：那时不存在"拼音到字"的对应关系，
     * 硬塞一个空拼音进去等于教模型"空字符串对应这个词"。
     */
    private void learnPinyinFromCommit(String input, String word) {
        if (pinyinDecoderForSave == null || input == null || input.isEmpty()
                || word == null || word.isEmpty()) {
            return;
        }
        // 只学"这次上屏吃掉的"那部分拼音，和候选里显示的一致
        String typed = input;
        int[] tokens = vocab.charsOf(word);
        if (tokens.length == 0) {
            return;
        }
        if (pinyinDecoder != null) {
            pinyinDecoder.learn(typed, tokens, contextTokens(), PinyinDecoder.LEARN_RATE);
        }
    }

    private void learnFromCommit(String word) {
        if (word == null || word.isEmpty()) {
            return;
        }
        int[] tokens = vocab.charsOf(word);
        if (tokens.length == 0) {
            return;
        }
        NeuralRanker.Context ctx = ranker.context(contextTokens());
        for (int token : tokens) {
            if (token < 0 || token >= ModelConfig.CHARS) {
                continue;
            }
            ranker.learn(ctx, token, null, ONLINE_LEARNING_RATE);
            ctx = ranker.extend(ctx, token);
        }
    }

    private void rememberPhrase(String pinyin, String word) {
        int count = userDict.record(pinyin, word);
        if (count == UserDictionary.MIN_COUNT) {
            trie.insert(pinyin, word, UserDictionary.freqFor(count));
            decoder.invalidate();
            dirty = true;
        }
    }

    /**
     * 建词条时到底该用哪个拼音。
     *
     * **优先用用户实际敲出来的那个**（{@code selectedPinyin}，从上次算的候选里带过来），
     * 因为按字反推会错，而且是错得很隐蔽的那一种：词库里「单」的 shan 那条词频更高，
     * 于是 {@code charPinyin("单")} 返回 shan —— 用户打 `bao` + `dan` 想造「报单」，
     * 词条却被记到了 **`bao'shan`** 下面：回头打 baodan 永远出不来，打 baoshan 反而
     * 会冒出「报单」。所有多音字（行、重、长、了、都……）都中这一枪，而用户根本
     * 没办法知道自己的词被记到哪儿去了。
     *
     * 只在带过来的拼音"对得上"时才用它：**音节数要等于字数**，而且每一段都是合法
     * 音节。对不上就说明它来自组合候选或整句解码候选（那两种候选的 pinyin 字段存的是
     * 整个输入串，只有一个音节的样子），这时候退回按字反推。
     */
    private String phoneticPinyin(String word, String selectedPinyin) {
        if (selectedPinyin != null && !selectedPinyin.isEmpty()
                && !word.isEmpty() && word.length() > 0) {
            String[] parts = selectedPinyin.split("'");
            if (parts.length == word.length()) {
                boolean allValid = true;
                for (String part : parts) {
                    if (!PinyinSyllables.isValid(part)) {
                        allValid = false;
                        break;
                    }
                }
                if (allValid) {
                    return selectedPinyin;
                }
            }
        }
        return canonicalPinyin(word);
    }

    /**
     * 上一次算候选时，这个词对应的是哪个拼音；不在上次的候选里就返回 null。
     *
     * 这是 {@link #phoneticPinyin} 的取数处：用户是从候选栏里选的词，所以"他敲的是
     * 哪个拼音"这件事，候选自己记得最准 —— 比事后拿汉字去查读音可靠得多。
     */
    private String selectedPinyinOf(String word) {
        for (Candidate candidate : lastCandidates) {
            if (candidate.word.equals(word)) {
                return candidate.pinyin;
            }
        }
        return null;
    }

    /**
     * 把汉字翻译回规范拼音（逐字取最常用的读音）。
     * 只要有一个字查不到读音就返回 null —— 拿一个不对的拼音去建词条，
     * 比不建更糟，它会在错误的输入下冒出来。
     *
     * **注意这是兜底手段，不是首选。** 它取的是"单字最常用的读音"，用户敲的可能是
     * 另一个读音，见 {@link #phoneticPinyin}。只在拿不到用户实际拼音时才用它。
     */
    private String canonicalPinyin(String word) {
        if (word == null || word.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < word.length(); i++) {
            String pinyin = dict.charPinyin(String.valueOf(word.charAt(i)));
            if (pinyin == null) {
                return null;
            }
            if (sb.length() > 0) {
                sb.append('\'');
            }
            sb.append(pinyin);
        }
        return sb.toString();
    }

    /**
     * 用户在没有拼写的情况下按了退格，说明他可能否掉了刚上屏的词。
     * 这时候先记下来，等下一次上屏才能确定是不是一次纠错。
     */
    public void backspaceOnCommitted() {
        editTracker.backspaceOnCommitted(System.currentTimeMillis());
    }

    /** 当前是否有一个等着被后续动作确认的纠错。 */
    public boolean hasPendingCorrection() {
        return editTracker.hasPending();
    }

    /**
     * 一句话的长度上限（到这儿就是词条的上限了）。
     */
    private static final int MAX_USER_WORD_CHARS = 10;
    /**
     * "短到像个词"的门槛：输入还没选完时，累积到这么长就不再记。
     *
     * <p>用户一个字一个字打一整句时，每多一个字都会形成一条更长的组合。不在这里
     * 截住，词库会被「我的是」「我的是在」「我的是在有」这类跨词碎片塞满
     * （实测连打 6 轮落下 6 条）。一次输入**结束**（拼音被选完）时不受这条限制，
     * 那样「落霞与孤鹜齐飞」这种整句短语才记得下来。
     */
    private static final int MAX_PHRASE_CHARS = 4;
    /**
     * 自动造出来的短语最少几个汉字。
     *
     * 单字没有"自造"一说：那个字本来就在内置词库里，记进来只会让用户在自己造的词
     * 里看见一堆单字（他报的正是这个）。所以下限是 2。
     */
    private static final int MIN_PHRASE_CHARS = 2;
    /**
     * 两次上屏间隔超过这个时间，就不再记"上一个词 → 这个词"的联想关系。
     *
     * 这里只管**联想账本**。自造词**不按时间判**，也不按"这一串拼音有没有被选完"
     * 判：用户连着选出来的几个字就是那个词（见 {@link #rememberComposition}）。
     * 早先这个常量还兼职管自造词的拼接，那套按"最近几次上屏"聚合的做法会把两次
     * 输入的尾巴和头拼起来造出假词，已经整个去掉了。
     */
    private static final long COMPOUND_WINDOW_MS = 8000L;

    /** 清空所有学习成果，回到出厂状态。 */
    public void resetLearning() {
        learning.clear();
        userDict.clear();
        editTracker.reset();
        compositionWords.clear();
        compositionPinyins.clear();
        compositionLastTime = 0L;
        compositionLastWord = null;
        compositionJustCommitted = false;
        lastCommittedWord = null;
        rebuildTrie();
        decoder.invalidate();
        dirty = true;
    }

    /**
     * 把这个词"当没教过"：删掉用户自造的词条、清掉学习账本里跟它有关的痕迹。
     *
     * 用户长按候选词选"移除"时走这里。**内置词库的词条本身一个字节都不动** ——
     * 那是词库的事，这里只是把它头上那些"你教过它"的加成抹掉，让它回到词库本来的
     * 分数。所以同一个操作在两种情况下含义不同：自造词是"删掉"，词库词是"还原"。
     *
     * 自动建词那个"最近几个词"的窗口也要清：不清的话下一次上屏又会把它重新组合
     * 出来，用户会觉得"明明删了它怎么又回来了"。
     *
     * @return 是不是真的删掉了一条自造词条（界面靠它决定提示文案）
     */
    public boolean forget(String word) {
        if (word == null || word.isEmpty()) {
            return false;
        }
        boolean removedUserWord = userDict.forget(word);
        learning.forget(word);
        // 记一笔"用户删过它"。兜底位（见 FALLBACK_SLOT）是从被过滤的候选里捡回来的，
        // 它绕过了准入规则 —— 不记这一笔的话，用户长按删掉的自造词下一轮又从第 6 位
        // 冒出来，用户会觉得"删了怎么还在"。
        forgottenWords.add(word);
        if (removedUserWord) {
            // 用户词条也是 trie 里的一批枝，删完得重建（rebuildTrie 会把词库和
            // 剩下的用户词条一起重新插进去，所以顺带就把它清掉了）
            rebuildTrie();
        }
        // 两个列表是并行的（同一个下标是同一个词的两半），必须一起删：
        // 不清的话，这次输入选完时又会把它合回去，用户会觉得"明明删了它怎么又回来了"
        for (int i = compositionWords.size() - 1; i >= 0; i--) {
            if (compositionWords.get(i).equals(word)) {
                compositionWords.remove(i);
                compositionPinyins.remove(i);
            }
        }
        decoder.invalidate();
        dirty = true;
        return removedUserWord;
    }

    /** 这个词是不是用户自己造的（在用户词库里）。 */
    public boolean isUserWord(String word) {
        return userDict.containsWord(word);
    }

    /** 这个词在不在内置词库里（含单字）。 */
    public boolean isDictionaryWord(String word) {
        return dict.hasWord(word);
    }
}
