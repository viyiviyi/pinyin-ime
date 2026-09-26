package com.dsh.pinyin.engine;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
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
 *   键盘敲进来的字母
 *     → {@link PinyinSegmenter} 切成音节（"xian" 可能是 xian，也可能是 xi + an）
 *     → {@link PinyinDict} 按整词 / 前缀 / 首字母三条路捞出候选
 *     → 综合打分：词典词频 + 模型分 + 应用偏好 + 纠错记录
 *     → 候选栏
 *
 * 用户上屏一个词之后，同一个词还会回流到两处学习：
 *   {@link LearningStore} 记硬账（应用内词频、纠错对），
 *   {@link NeuralRanker} 做一次在线更新（把选中的抬高、把同屏落选的压低）。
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
         * 打「shi」的时候，「是」是打完了的，「实行」还差一个 xing —— 前者理应先出现。
         */
        public final boolean complete;
        /**
         * 是不是靠容错才匹配上的（字母打错、多打、少打）。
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
         * 是不是把几段拼起来凑出来的候选，而不是词典里真有的词。
         *
         * 界面可以据此把它和真词区分开；排序上它也单独占一档，排在真词后面。
         */
        public final boolean composed;
        /**
         * 用户**教过**这个输入串就是这个词（同一个输入串下他选过它，或者在这个
         * 上下文里纠正成过它）。
         *
         * 这一档排在所有默认规则之前：默认排序必须先是"正常人打正常拼音"的结果，
         * 只有用户真教过之后，才允许他的习惯覆盖默认。见 {@code ranked.sort}。
         */
        public final boolean learnt;

        Candidate(String word, String pinyin, float score,
                  boolean fromCorrection, boolean appPreferred, boolean complete,
                  boolean fuzzy, int consumed) {
            this(word, pinyin, score, fromCorrection, appPreferred, complete, fuzzy, consumed, false, false);
        }

        Candidate(String word, String pinyin, float score,
                  boolean fromCorrection, boolean appPreferred, boolean complete,
                  boolean fuzzy, int consumed, boolean composed) {
            this(word, pinyin, score, fromCorrection, appPreferred, complete, fuzzy, consumed, composed, false);
        }

        Candidate(String word, String pinyin, float score,
                  boolean fromCorrection, boolean appPreferred, boolean complete,
                  boolean fuzzy, int consumed, boolean composed, boolean learnt) {
            this.word = word;
            this.pinyin = pinyin;
            this.score = score;
            this.fromCorrection = fromCorrection;
            this.appPreferred = appPreferred;
            this.complete = complete;
            this.fuzzy = fuzzy;
            this.consumed = consumed;
            this.composed = composed;
            this.learnt = learnt;
        }

        @Override
        public String toString() {
            return complete ? word : word + "▸";
        }
    }

    /** 各路分数在总分里的权重。调这几个数就是调输入法的手感。 */
    private static final float W_DICT = 1.0f;
    /** 模型分的默认权重。这个值是照着评估报告称出来的，不是拍脑袋。 */
    public static final float DEFAULT_MODEL_WEIGHT = 0.5f;
    private static final float W_APP = 1.2f;
    /**
     * 用户自己词库里的词的加成 —— 给得比别的信号都大。
     *
     * 理由很直接：用户亲手打过这个词，这是最强的一条证据，比任何统计推断都硬。
     *
     * 不给足会怎样：用户词条的词频是个固定值（{@link UserDictionary#freqFor}），
     * 全拼下它本来就排第一（同音的人少），可**简拼下完全出不来** —— 打 `yd` 的时候
     * 光是"y 开头 + d 开头"的内置词就有两百个，用户新造的那个被埋在第一百九十位。
     * 用户看到的就是"我明明打过这个词，下次打首字母还是出不来"，
     * 而"打过一次下次就能用"正是这本用户词库存在的全部意义。
     */
    private static final float W_USER = 8.0f;
    /**
     * 纠错信号的权重给得比别的都高：用户"选了、删掉、又换了一个"是一次
     * 明确无误的表态，比"打过几次"这种统计信号可信得多，理应立刻见效。
     */
    private static final float W_CORRECTION = 2.0f;
    /**
     * "这个输入串以前拼错过、救回的就是它"的权重。
     * 给得比纠错低一点：它只说明"上次这么打是要这个词"，不如"用户明确删了重选"那么硬。
     */
    private static final float W_FIX = 1.5f;
    /** 默认学习率。太大就会因为一次误触把某个词顶到天上去。 */
    private static final float LEARNING_RATE = 0.05f;
    /** 纠错时的学习率倍数：监督信号明确，可以学得狠一点。 */
    private static final float CORRECTION_LR_MULTIPLIER = 2.0f;
    /** 一次在线更新最多带多少个负样本。 */
    private static final int MAX_NEGATIVES = 8;

    // ---- 联想：上屏之后接着猜下一个词 ----

    /**
     * 联想的模型分权重。
     *
     * 比候选排序那边的 0.5 大得多，因为两件事的难度根本不同：候选排序是在
     * 几十个**同音词**里挑，模型能给的区分度本来就有限；联想是在五千个词里挑
     * "下一个" —— 而这恰恰是模型被训练出来要做的唯一一件事，它的判断该有分量。
     */
    public static final float DEFAULT_SUGGEST_MODEL_WEIGHT = 2.0f;

    /** 联想里"词频"这一路的权重。 */
    private static final float W_SUGGEST_DICT = 1.0f;

    /**
     * "用户在这个上文后面打过这个词"的权重。这里的分数是**条件概率**（0~1），
     * 所以这个权重实际是"概率满格时给多少分"。
     */
    private static final float W_PAIR = 10.0f;

    /**
     * 一个词对要被当成"确定证据"、享受置顶待遇，条件概率得到这个数。
     *
     * 置顶不能给所有命中词对表的候选（试过，越用越差），也不能给"次数多"的
     * 那些（高频上文的噪声次数也多）。得看比例：上文是「今天」的时候，
     * 用户有一半以上的时候接着打「天气」，这才是证据。
     */
    private static final float PAIR_CONFIDENCE = 0.4f;

    /**
     * 命中词对表的候选被抬到最前面的那个偏移。
     *
     * 取得很大是有意的：其他所有信号的分数都挤在几十的范围内，加一百等于直接
     * 换一层。这看着粗暴，但它对应的判断一点都不粗暴 —— 用户在上文是「今天」
     * 的时候，确实打过「天气」。
     */
    private static final float PAIR_PRIORITY = 100f;

    /**
     * 最多几个词对能享受"置顶"待遇。
     *
     * 这一条是实测逼出来的，不是拍脑袋。一开始所有命中词对表的候选都置顶，
     * 结果联想**越用越差**：高频上文（「的」「是」这种）用不了多久就攒下几十个
     * 后继，它们全被顶到最前面，真正该出现的那个反而被挤到看不见的地方。
     * 模拟 4000 步的结果是第 1 段 30.0% 一路掉到最后一段 18.5%。
     *
     * 换成按条件概率筛选、并且只放最强的几个上去之后，噪声进不来了。
     */
    private static final int TOP_PAIRS = 3;

    /**
     * 粗排留下多少个再精排。
     *
     * 粗排只算模型分和词频，纯算术；精排还要查应用内词频和用户词库，是哈希查找。
     * 五千个词全查一遍没必要 —— 粗排排到一百名开外的词，靠应用词频也翻不上来。
     */
    private static final int SUGGEST_COARSE = 120;

    /**
     * 联想候选池的大小。
     *
     * 池子开多大是权衡出来的。只放模型的那五千词表不行 —— 词表是按语料词频选的，
     * 「天气」「世界」这种日常词连门都进不去，可它们恰恰是联想最该给的。全放开
     * 也不行 —— 词库两万七千条，尾巴上全是只出现过两三次的长尾词，纯噪声，
     * 实测冷启动的第 1 名命中率会从 5.5% 掉到 1.5%。
     *
     * 一万条覆盖到词频 30 上下，日常词基本都在里面，长尾的噪声还进不来。
     */
    private static final int SUGGEST_POOL = 10000;

    /** 精排时额外并进来的"用户在这个应用里最常打的词"有几个。 */
    private static final int USER_WORD_CANDIDATES = 30;
    /** 候选池的容量上限，防止长输入把候选撑爆。 */
    private static final int MAX_POOL = 1500;
    /** 每一种切法最多取多少个整词命中 / 前缀命中，词库已经按词频排好序。 */
    private static final int EXACT_PER_PATH = 30;
    private static final int PREFIX_PER_PATH = 40;
    /**
     * 音节树匹配一次最多取多少条。
     * 现在它连"只吃了一截输入"的词也收（打 nihao 时的「你」），命中面比以前宽得多。
     */
    private static final int TRIE_LIMIT = 400;
    /**
     * 容许几次拼写错误（打错/多打/少打一个字母）。
     * 给 1 是权衡的结果：绝大多数拼错就是一个字母的事，放到 2 会让候选里
     * 混进大量噪声，搜索量也会跟着涨一个量级。
     */
    private static final int MAX_FUZZY_ERRORS = 1;
    /**
     * 做键盘邻键纠错的最长输入。
     *
     * 每个字母都要换成它旁边的四五个键再试一遍，输入一长组合数就炸了。
     * 而"按错旁边键"本来就是短输入里的手误，三个字母以内够用。
     */
    private static final int NEIGHBOR_EXPAND_MAX_LEN = 3;
    /** 邻键纠错猜出来的候选，匹配质量再打一刀，让它排在直接匹配的后面。 */
    private static final float NEIGHBOR_PENALTY = 0.5f;
    private static final int PARTIAL_LIMIT = 60;
    /** 一次输入最多试这么多条音节切法。 */
    private static final int PATH_LIMIT = 24;

    // ---- 组合候选 ----

    /** 一个词最多几个音节（词库里最长的词是六个字）。 */
    private static final int MAX_COMPOSE_SYLLABLES = 6;
    /**
     * 每一段音节最多取几个同音词去拼。
     *
     * 原来只取 8 个，本意是"别把想找的那个埋到几十名开外"。但它有个硬伤：
     * 「落霞与孤鹜齐飞」里的「落」和「鹜」都是各自音节里的低频字，取前 8 个
     * 根本轮不到 —— 而用户逐字拼一个词库外的短语时，恰恰需要那些低频字。
     * 放宽到 14，让常用字和次常用字都能进组合；真正该压住的是拼接噪声，
     * 那件事由 COMPOSE_PENALTY 的罚分负责，不该靠"少给候选"来解决。
     */
    private static final int COMPOSE_WORDS_PER_STEP = 14;
    /** 每一个音节位置最多留几条链，超了就按分砍。 */
    private static final int COMPOSE_BEAM = 400;
    /**
     * 组合出来的候选最多往候选池里放这么多条。
     *
     * 原来只有 30，用户要的那些组合常常排在三十名开外 —— 打 luoxia 时词频更高的
     * 「咯下」「路下」把名额占满，「落霞」压根进不了池子。
     *
     * 但也不能放开了给：组合候选虽然排在真词后面（见排序里那五档），可它们数量
     * 多起来照样会把"没打完的长词"挤出可见范围 —— 实测给到 150 时，打 nihao
     * 时一整屏都是拼出来的东西。40 是这两头之间的折中。
     */
    private static final int COMPOSE_LIMIT = 40;
    /**
     * 拼接的罚分，按"用了几个词"扣。
     *
     * 这个罚分不是装饰品。不扣的话，「一」+「服」（log 词频 8.4 + 7.0）会把真正的
     * 词「衣服」（约 8.5）挤下去 —— 两个高频字加起来当然比一个词"大"，可
     * 「一服」根本不是词。按词数扣（两个词先扣 20），拼接就永远落在真词后面。
     */
    private static final float COMPOSE_PENALTY = 10.0f;
    /** 组合出来的候选给的匹配质量比词典里的真词低一档。 */
    private static final float COMPOSE_QUALITY = 0.85f;

    private final PinyinDict dict;
    private final Vocabulary vocab;
    private final PinyinSegmenter segmenter;
    private final NeuralRanker ranker;
    private final AppSlots appSlots;
    private final LearningStore learning;
    /** 音节树：负责把"半全拼、半简拼"的输入匹配到词上。 */
    private final PinyinTrie trie = new PinyinTrie();
    /** 用户自己长出来的词条。 */
    private final UserDictionary userDict = new UserDictionary();

    private final EditTracker editTracker = new EditTracker();
    private final Random negativeSampler = new Random(20240202L);

    /** 最近上屏的词（连同规范拼音），用来拼出新词条。 */
    private final Deque<String> recentWords = new ArrayDeque<>();
    private final Deque<String> recentPinyin = new ArrayDeque<>();
    private long lastCommitTime;

    private String packageName = "";
    private String precedingText = "";
    private String lastCommittedWord;

    private List<Candidate> lastCandidates = Collections.emptyList();
    /**
     * 上一次摆在候选栏上的词（不管来自拼音候选还是联想），在线更新时当负样本。
     * "摆出来了却没被选"是模型最容易拿到的监督信号，两种来源该一视同仁。
     */
    private List<String> lastShownWords = Collections.emptyList();
    /**
     * 联想的候选池：词库里词频最高的那些词，按词频降序。
     *
     * 为什么要另开一个池子、而不是直接用模型的字表：字表只有几千个**字**，联想要
     * 给的是**词**。池子按词频取前几万个词，日常词都在里面。
     */
    private final String[] allWords;
    /** 上面每个词的 log(1+词频)，构造时算好，联想时不必反复取对数。 */
    private final float[] allWordLogFreq;
    /**
     * 上面每个词的字下标序列，构造时算好。
     *
     * 字级模型下一个词的分数是"组成它的字的分数均值"，而联想每上屏一次就要把
     * 整个池子扫一遍 —— 现场拆字等于白白多做几万次字符查找。
     */
    private final int[][] allWordChars;
    /** 联想的缓存键和结果。刷新界面会连着问好几次，同一个上文不必重算。 */
    private String suggestCacheKey;
    private List<Suggestion> suggestCache = Collections.emptyList();
    private boolean dirty;
    /** 模型分的权重。调成 0 就是"纯词频"的基线，评估排序时用得上。 */
    private float modelWeight = DEFAULT_MODEL_WEIGHT;
    /** 联想里模型分的权重。同上，调成 0 就是联想的纯词频基线。 */
    private float suggestModelWeight = DEFAULT_SUGGEST_MODEL_WEIGHT;

    public ImeEngine(PinyinDict dict, Vocabulary vocab, NeuralRanker ranker,
                     AppSlots appSlots, LearningStore learning, boolean fuzzy) {
        this.dict = dict;
        this.vocab = vocab;
        this.ranker = ranker;
        this.appSlots = appSlots;
        this.learning = learning;
        this.segmenter = new PinyinSegmenter(fuzzy);
        // 把候选池摊平成三个并排的数组：词、它的 log 词频、它在模型词表里的下标。
        // 联想每上屏一次就要把池子整个扫一遍，逐次查哈希表是不行的。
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
        int poolSize = Math.min(SUGGEST_POOL, ranked.size());
        this.allWords = new String[poolSize];
        this.allWordLogFreq = new float[poolSize];
        this.allWordChars = new int[poolSize][];
        for (int i = 0; i < poolSize; i++) {
            Map.Entry<String, Integer> entry = ranked.get(i);
            allWords[i] = entry.getKey();
            allWordLogFreq[i] = (float) Math.log(1 + Math.max(1, entry.getValue()));
            allWordChars[i] = vocab.charsOf(entry.getKey());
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
    }

    /**
     * 从流里组装一个引擎。
     *
     * @param dictIn  词库，必须有
     * @param modelIn 预训练权重，传 null 就用随机初始化的模型（首次启动就是这个情况）
     */
    public static ImeEngine create(InputStream dictIn, InputStream modelIn, boolean fuzzy)
            throws IOException {
        PinyinDict dict = PinyinDict.load(dictIn);
        Vocabulary vocab = Vocabulary.build(dict, ModelConfig.CHARS);
        NeuralRanker ranker = modelIn == null
                ? new NeuralRanker(vocab.size(), 20240101L)
                : ModelSerializer.load(modelIn, vocab);
        return new ImeEngine(dict, vocab, ranker, new AppSlots(), new LearningStore(), fuzzy);
    }

    // ------------------------------------------------------------ 状态 ----

    /** 告诉引擎现在在哪个应用里，模型的应用偏好是按这个分的。 */
    public void setPackage(String pkg) {
        String next = pkg == null ? "" : pkg;
        if (!next.equals(packageName)) {
            packageName = next;
            // 换了应用，上一个应用里的"刚删掉的词"不该再参与判断
            editTracker.reset();
            lastCommittedWord = null;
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
        suggestCacheKey = null;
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
     *
     * 注意纠错识别不受影响：{@link EditTracker} 自己记着"刚上屏的词"，
     * 用的是它那份状态，不读这里的字段。
     */
    public void forgetPreviousWord() {
        lastCommittedWord = null;
        suggestCacheKey = null;
        suggestCache = Collections.emptyList();
        lastShownWords = Collections.emptyList();
    }

    /** 调模型分的权重。评估时调成 0 就能看出"没有模型"的基线长什么样。 */
    public void setModelWeight(float weight) {
        this.modelWeight = Math.max(0f, weight);
    }

    public float modelWeight() {
        return modelWeight;
    }

    /** 调联想里模型分的权重。评估联想质量时调成 0 就是纯词频的基线。 */
    public void setSuggestModelWeight(float weight) {
        this.suggestModelWeight = Math.max(0f, weight);
        suggestCacheKey = null;
    }

    public float suggestModelWeight() {
        return suggestModelWeight;
    }

    public String precedingText() {
        return precedingText;
    }

    public LearningStore learning() {
        return learning;
    }

    /** 用户自己长出来的词条。 */
    public UserDictionary userDictionary() {
        return userDict;
    }

    /** 导入用户词库并重建音节树，让新词条马上能被混拼命中。 */
    public void importUserDictionary(Reader reader) throws IOException {
        userDict.load(reader);
        rebuildTrie();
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

    public Vocabulary vocabulary() {
        return vocab;
    }

    public PinyinDict dict() {
        return dict;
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

    /**
     * 联想出来的下一个词。
     *
     * 和 {@link Candidate} 不是一回事：它没有拼音、"打完了没有"这些属性，
     * 因为用户压根没敲键盘 —— 这纯粹是照着上一个上屏的词猜的。
     */
    public static final class Suggestion {
        public final String word;
        public final float score;

        Suggestion(String word, float score) {
            this.word = word;
            this.score = score;
        }
    }

    // ------------------------------------------------------------ 查询 ----

    /** 按默认上限取候选。 */
    public List<Candidate> candidates(String input) {
        return candidates(input, 40);
    }

    /** 算候选。input 是用户敲进来的原始字母串。 */
    public List<Candidate> candidates(String input, int limit) {
        if (input == null || input.isEmpty() || limit <= 0) {
            lastCandidates = Collections.emptyList();
            return lastCandidates;
        }
        String normalized = input.toLowerCase(Locale.ROOT);
        Map<String, Match> pool = new LinkedHashMap<>();
        List<List<String>> paths = segmenter.segment(normalized, PATH_LIMIT);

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

        // 混拼 + 容错 + 半截命中。
        // 音节树会在**每个音节边界**把挂着的词收下来，所以打 nihao 的时候
        // 除了完整的「你好」，也会给出只吃了前两个字母的「你」。
        for (PinyinTrie.Match match : trie.match(normalized, TRIE_LIMIT, MAX_FUZZY_ERRORS)) {
            addToPool(pool, match.word, match.pinyin, match.freq, match.quality,
                    match.complete, match.fuzzy(), match.consumed);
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
                            match.quality * NEIGHBOR_PENALTY,
                            false, true, match.consumed);
                }
            }
        }

        // 组合：把几个词接起来凑满整串输入。
        //
        // 这里原来有一道"只有一条精确完整匹配都没有时才组合"的闸门，本意是别让
        // 拼出来的东西搅乱真词的排序。但它有个说不过去的副作用：只要词典里存在
        // **任何一个**精确词，整条路就被掐掉。打 luoxia 时词典里有「落下」，于是
        // 「落霞」这个组合根本不进池子 —— 而用户想逐字拼出「落霞与孤鹜齐飞」时，
        // 每个位置上的组合都必须有候选，这是"任何拼音都能出字"的下限。
        //
        // 所以改成一律参与。噪声由排序去管：真词本来就在池子里且词频更高，
        // 组合候选拿的是扣过罚分的等效词频（见 Chain.effectiveLog），排在后面。
        addComposed(pool, paths, normalized);

        // 一条都没匹配上，说明拼音还没打完（"niha" 这种），
        // 就把所有能从它凑出音节的词按词频兜出来
        if (pool.isEmpty()) {
            List<PinyinDict.Entry> partial = dict.partial(normalized);
            for (int i = 0; i < partial.size() && i < PARTIAL_LIMIT; i++) {
                addToPool(pool, partial.get(i), 0.4f, false, normalized.length());
            }
        }

        if (pool.isEmpty()) {
            lastCandidates = Collections.emptyList();
            return lastCandidates;
        }

        int slot = appSlots.slotFor(packageName);
        int[] prevChars = lastCommittedWord == null ? null : vocab.charsOf(lastCommittedWord);
        NeuralRanker.Context ctx = ranker.context(prevChars, slot);

        List<Match> ordered = new ArrayList<>(pool.values());
        int count = ordered.size();

        // 模型分先算成原始 logits，再**在候选集合内**做一次 softmax 归一化。
        //
        // 这一步很关键。模型训练时学的是"在全部字里下一个是谁"，可这里要在同音
        // 候选那几十个词之间排序 —— 直接把全局 logits 加进总分，等于拿一把按全局
        // 分布刻的尺子去量一小撮候选，会把词频信号搅乱。实测过：不做归一化时，
        // 模型在没有上下文的情况下反而让第 1 名命中率从 72.9% 掉到 65.8%；
        // 归一化之后它才只影响候选之间的相对次序。
        //
        // 字级模型下每个候选都能算出分数，包括词库里没有的词（用户自造的那些）——
        // 它们的字都在字表里。这正是"新词也能被排序"落地的地方。
        float[] logits = new float[count];
        float maxLogit = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < count; i++) {
            logits[i] = ranker.score(ctx, vocab.charsOf(ordered.get(i).word));
            if (logits[i] > maxLogit) {
                maxLogit = logits[i];
            }
        }
        float sumExp = 0f;
        for (float value : logits) {
            sumExp += (float) Math.exp(value - maxLogit);
        }
        boolean usableLogits = sumExp > 0f;
        float logSumExp = usableLogits ? maxLogit + (float) Math.log(sumExp) : 0f;

        // 字级模型学的是"这个词本身像不像常用词"，这件事跟有没有上文无关，
        // 所以不再按上下文的有无来开关它。
        //
        // 词级模型的年代这里必须判空：那时没有上文，模型就退化成粗糙的全局词频
        // 估计，比词典里数出来的次数差得多（实测第 1 名命中率 72.9% → 63%）。
        // 改成字级之后，模型分在有无上文时都是"这个词有多常见"的有效估计。
        float effectiveModelWeight = modelWeight;

        List<Candidate> scored = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            Match match = ordered.get(i);
            float dictScore = W_DICT * (Float.isNaN(match.logScoreOverride)
                    ? (float) Math.log(1 + match.freq) : match.logScoreOverride);
            float modelScore = 0f;
            if (usableLogits) {
                // log-softmax：候选集合内的对数概率，范围大致是 [-log(候选数), 0]
                modelScore = effectiveModelWeight * (logits[i] - logSumExp);
            }
            float appBoost = learning.appBoost(packageName, match.word);
            float corrBoost = learning.correctionBoost(precedingText, normalized, match.word);
            float rejBoost = learning.rejectionBoost(precedingText, normalized, match.word);
            // 这个输入串以前就拼错过、而且救回的就是这个词 —— 直接给一笔加成，
            // 不必再靠容错的折扣价去和精确候选抢位置
            float fixBoost = learning.inputFixBoost(normalized, match.word);
            float userBoost = userDict.contains(match.pinyin, match.word) ? 1f : 0f;

            float total = dictScore + modelScore
                    + W_APP * appBoost
                    + W_USER * userBoost
                    + W_FIX * fixBoost
                    + W_CORRECTION * (corrBoost + rejBoost)
                    + (float) Math.log(match.quality);
            scored.add(new Candidate(match.word, match.pinyin, total,
                    corrBoost > 0f, appBoost > 0.5f, match.complete, match.fuzzy,
                    match.consumed, match.composed, corrBoost > 0f || fixBoost > 0f));
        }

        scored.sort((a, b) -> {
            // 分层，从上到下依次降低可信度：
            //
            //   1. 用户教过的（同一个输入串下他选过、或在这个上下文里纠正成过）
            //   2. 拼音已经打完（打 nihao 时的「你好」）
            //   3. 拼音还没打完（同一次输入里的「你」），逐字选要靠它们
            //
            // 层内先比"读法对不对"，再比"是真词还是拼出来的"，最后才比分数。
            if (a.learnt != b.learnt) {
                return a.learnt ? -1 : 1;
            }
            if (a.complete != b.complete) {
                return a.complete ? -1 : 1;
            }
            // **层内的先后有两股力在拉扯，这里的选择是明确的：真词 > 拼出来的词，
            // 然后才是"读法精确 > 读法靠猜"。**
            //
            // 用户的诉求是"读法正确的应该排前面，而不是把无关内容塞插到前面来"。
            // 但"无关内容"的真正来源是容错规则没有边界（见 PinyinTrie 的说明：
            // 任意差一个字母都算打错、任意多一个字母都算多敲），那才是要修的地方，
            // 已经收窄成"只认真的挨着的键""只认连击"。
            //
            // 剩下的那股力是：**用户把拼音打错时，靠猜救回来的真词要不要排在
            // 字面读法前面？** 「空格」（kong'e 少个 g）、「银行」（yin'han 少个 g）
            // 就属于这一类，它们的字面读法是一串拼出来的词（kong'e →「空哦」
            // 「空额」…）。这里是"先当个正常可用的输入法"：**真词优先**，猜出来的
            // 真词排在字面拼出来的词前面，否则打 konge 时前几十个位置全是
            // 「空哦」「空阿」这种拼出来的东西，「空格」要翻很久才看得到。
            //
            // 字面读法里那些真正的真词（比如 kong'e 的「空额」）不受影响，它们在
            // 上面那一档里，本来就排在这些拼出来的词前面。
            int byComposed = Boolean.compare(a.composed, b.composed);
            if (byComposed != 0) {
                return byComposed;
            }
            int byFuzzy = Boolean.compare(a.fuzzy, b.fuzzy);
            if (byFuzzy != 0) {
                return byFuzzy;
            }
            return Float.compare(b.score, a.score);
        });
        if (scored.size() > limit) {
            scored = new ArrayList<>(scored.subList(0, limit));
        }
        lastCandidates = scored;
        lastShownWords = wordListOfCandidates(scored);
        return scored;
    }

    // ------------------------------------------------------------ 联想 ----

    /**
     * 联想：照着上一个上屏的词，猜接下来要打什么。
     *
     * 模型本来就是个"给定上一个词，预测下一个词"的语言模型。在这之前它只被拿去
     * 给同音候选排序 —— 那其实是委屈它了：几十个同音词之间，模型能说的本来就不多。
     * 这里才是它本来的用武之地：在**全部五千个词**里挑下一个。
     *
     * 分数由三部分合成：
     *   · 模型给的对数概率。在**全词表**上归一化，所以它是真正意义上的
     *     "下一个词是它的概率"的对数，而不是候选集内那种相对分；
     *   · 词频。模型再准也架不住预训练语料没覆盖，词频兜个底；
     *   · 应用内词频。你在微信里老打「收到」，那在这个应用里它就该先冒出来。
     */
    public List<Suggestion> suggestions(int limit) {
        String previous = lastCommittedWord;
        if (limit <= 0 || previous == null || previous.isEmpty()) {
            suggestCache = Collections.emptyList();
            suggestCacheKey = null;
            lastShownWords = Collections.emptyList();
            return suggestCache;
        }
        int slot = appSlots.slotFor(packageName);
        String key = previous + '\u0001' + slot + '\u0001' + modelWeight
                + '\u0001' + suggestModelWeight;
        if (key.equals(suggestCacheKey)) {
            // 缓存命中也要把"摆出来的词"重新指回来 —— 中间可能打过一次拼音，
            // lastShownWords 已经被候选列表覆盖过了。负样本取错了，学到的
            // 就是把不相干的词往下压。
            lastShownWords = wordListOfSuggestions(suggestCache);
            return suggestCache;
        }

        int[] prevChars = vocab.charsOf(previous);
        NeuralRanker.Context ctx = ranker.context(prevChars, slot);

        // 模型分：字级模型下一个词的分数是"组成它的字的分数均值"。整库几万个词
        // 逐个走一遍字向量太贵，所以先把**每个字**的分数一次算出来（六千次），
        // 之后每个词就只是查表求和。
        float[] charScores = ranker.charScores(ctx);

        // 再在这张字表上做 softmax，得到"每个字的对数概率"。
        //
        // 归一化不能省：模型学的是"在全部字里下一个是谁"，直接拿原始分数去比，
        // 等于用一把按全局分布刻的尺子量一小撮候选。归一化之后模型项只管相对次序。
        float maxScore = Float.NEGATIVE_INFINITY;
        for (float value : charScores) {
            if (value > maxScore) {
                maxScore = value;
            }
        }
        double sumExp = 0;
        for (float value : charScores) {
            sumExp += Math.exp(value - maxScore);
        }
        float logSumExp = maxScore + (float) Math.log(sumExp);
        float[] charLogProb = new float[charScores.length];
        for (int i = 0; i < charScores.length; i++) {
            charLogProb[i] = charScores[i] - logSumExp;
        }

        // 拆不出字（上一个词是空的）时上下文嵌入是空的，模型只剩下应用先验 ——
        // 那点信息不值钱，干脆别听它的，退回纯词频。
        float effectiveWeight = prevChars.length > 0 ? suggestModelWeight : 0f;

        // 粗排：模型 + 词频，插入式取前 SUGGEST_COARSE 个。
        // 这一步刻意不查任何哈希表、不取对数 —— 整库几万个词个个都过一遍，
        // 预计算好的东西直接用。填充期之后，绝大多数词在第一次比较就被挡住了。
        int coarse = Math.min(SUGGEST_COARSE, allWords.length);
        float[] bestScore = new float[coarse];
        int[] bestIndex = new int[coarse];
        int size = 0;
        for (int i = 0; i < allWords.length; i++) {
            float modelPart = meanOf(charLogProb, allWordChars[i]);
            float score = W_SUGGEST_DICT * allWordLogFreq[i] + effectiveWeight * modelPart;
            if (size == coarse && score <= bestScore[coarse - 1]) {
                continue;
            }
            int pos = size < coarse ? size : coarse - 1;
            while (pos > 0 && bestScore[pos - 1] < score) {
                bestScore[pos] = bestScore[pos - 1];
                bestIndex[pos] = bestIndex[pos - 1];
                pos--;
            }
            bestScore[pos] = score;
            bestIndex[pos] = i;
            if (size < coarse) {
                size++;
            }
        }

        // 精排：把粗排取出来的这些，和"用户在这个应用里最常打的词"并起来。
        //
        // 后者才是联想真正的长尾价值：用户自造的词（「今天天气」这种）压根不在
        // 内置词库里，粗排那一轮够不着它，可它偏偏最可能是下一个词。它没有词频
        // 可依靠，全靠应用内词频这一路往上抬。
        Map<String, Float> coarseScore = new HashMap<>(size * 2);
        LinkedHashSet<String> pool = new LinkedHashSet<>();
        for (int i = 0; i < size; i++) {
            String word = allWords[bestIndex[i]];
            pool.add(word);
            coarseScore.put(word, bestScore[i]);
        }
        pool.addAll(learning.topWords(packageName, USER_WORD_CANDIDATES));
        // 用户在这个上文后面打过的词，一个都不能漏在池子外面 —— 它们可能压根
        // 不在内置词库里，粗排那一轮够不着
        pool.addAll(learning.nextWords(previous, USER_WORD_CANDIDATES));
        // 哪些词对算"确定证据"。看的是条件概率，不是出现次数 ——
        // 高频上文后面跟过的词每个都出现过，但那不说明什么。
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

        List<Suggestion> ranked = new ArrayList<>(pool.size());
        for (String word : pool) {
            if (word == null || word.equals(previous)) {
                // 不联想它自己 —— 连着打两个同样的词是极少数情况，
                // 让它占一个位置不如让给别的
                continue;
            }
            Float base = coarseScore.get(word);
            if (base == null) {
                // 粗排没够着它：词频太低，或者压根不在内置词库里。字级模型照样
                // 能给它算分 —— 用它的字拼出来就是，不需要"词必须在表里"。
                base = W_SUGGEST_DICT * (float) Math.log(2)
                        + effectiveWeight * meanOf(charLogProb, vocab.charsOf(word));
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
        if (ranked.size() > limit) {
            ranked = new ArrayList<>(ranked.subList(0, limit));
        }
        suggestCache = ranked;
        suggestCacheKey = key;
        lastShownWords = wordListOfSuggestions(ranked);
        return ranked;
    }

    /** 上一次算出来的联想候选。 */
    public List<Suggestion> lastSuggestions() {
        return suggestCache;
    }

    /** 一组字下标上的字分均值 —— 也就是字级模型给这个词打的分。 */
    private static float meanOf(float[] byChar, int[] chars) {
        if (chars == null || chars.length == 0) {
            return 0f;
        }
        float sum = 0f;
        for (int c : chars) {
            sum += byChar[c];
        }
        return sum / chars.length;
    }

    private static List<String> wordListOfCandidates(List<Candidate> list) {
        List<String> out = new ArrayList<>(list.size());
        for (Candidate candidate : list) {
            out.add(candidate.word);
        }
        return out;
    }

    private static List<String> wordListOfSuggestions(List<Suggestion> list) {
        List<String> out = new ArrayList<>(list.size());
        for (Suggestion suggestion : list) {
            out.add(suggestion.word);
        }
        return out;
    }

    private static boolean isAsciiLetters(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 'a' || c > 'z') {
                return false;
            }
        }
        return true;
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

    private static void addToPool(Map<String, Match> pool, String word, String pinyin,
                                  int freq, float quality, boolean complete, boolean fuzzy,
                                  int consumed) {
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
                // 打 luoxygwqf 时「落」的到达顺序是 consumed=4(容错，"luo 后面多了
                // 个 x")、consumed=3(精确的 luo)、…… 先来的容错把它标成 4，
                // 精确的那条必须能把它改回来，否则用户选「落」会连下一段的 x
                // 一起吃掉，剩下的拼音就成了 ygwqf。
                if (existing.fuzzy) {
                    // 旧的是猜的、新的是准的：直接以准的为准，哪怕数字更小
                    existing.consumed = consumed;
                } else if (consumed > existing.consumed) {
                    // 两条都是准的：取吃掉更多的那个。打 luoxygwqf 时「落」
                    // 既靠单字母 l 进来（1），又靠完整的 luo 进来（3）。
                    existing.consumed = consumed;
                }
                existing.fuzzy = false;
            }
            return;
        }
        if (pool.size() >= MAX_POOL) {
            return;
        }
        pool.put(word, new Match(word, pinyin, freq, quality, complete, fuzzy, consumed));
    }

    /** 候选池里的中间结构，quality / complete / fuzzy 会被后续切法抬高。 */
    private static final class Match {
        final String word;
        final String pinyin;
        final int freq;
        /**
         * 组合候选专用的词频项（已经扣掉拼接罚分的 log 值）；普通候选是 NaN。
         *
         * 为什么不直接塞进 freq：打分那一步是 {@code log(1 + freq)}，而组合候选的
         * 等效 log 词频常常是负的（罚分扣下来就没了），负值指数回去再取对数还原不
         * 出来，排序信息会丢掉一大截。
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
         * 打 luoxia 时「咯下」「路下」这些拼出来的东西会盖过「落下」这样的真词
         * —— 实测就是这么把十几个测试打挂的。
         */
        boolean composed;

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

    /**
     * 把一条切法里的音节**串成若干个词**，拼满整串输入。
     *
     * 这是"任何拼音都能出字"的兜底。词库里没有「一抖一抖」这个词，但「一」和「抖」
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
        // 「路哦下」（lu + o + xia 三段，词频和约 29，扣掉 30 的罚分还剩 -1.4）
        // 会排在「落霞」（两段，-3.7）**前面**，前四十个名额全被这种三段垃圾占满，
        // 用户真正想要的二段组合反而进不了池子。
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
            if (pool.containsKey(chain.word)) {
                continue; // 词典里已经有这个词了 —— 真词说了算，别拿拼出来的顶掉它
            }
            if (pool.size() >= MAX_POOL) {
                break;
            }
            Match composedMatch = new Match(chain.word, chain.pinyin, 1, COMPOSE_QUALITY,
                    true, false, input.length(), chain.effectiveLog);
            composedMatch.composed = true;
            pool.put(chain.word, composedMatch);
            added++;
        }
    }

    /**
     * 按"最后一个词"轮着取一遍。
     *
     * 拼接本来就没有可靠的排序依据：纯粹把各部分的词频加起来，最高频的那个音
     * （yidou 里的「都」）会把前面几十个位置全占满。可「一都」是不是比「一抖」
     * 更该排在前面，词典数据根本答不上来。既然排不准，那就不让任何一个音霸榜 ——
     * 按尾字轮着取，每个音都露一面。实测「一抖」因此从第 18 位提到第 6 位。
     *
     * 排第一的那条仍然是分最高的那条（它是第一个分组的队首），只是后面不再
     * 按分一条道走到黑。
     */
    private static List<Chain> spreadByLastPart(List<Chain> chains) {
        Map<String, ArrayDeque<Chain>> byLastPart = new LinkedHashMap<>();
        for (Chain chain : chains) {
            byLastPart.computeIfAbsent(chain.lastPart, key -> new ArrayDeque<>())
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
        best.get(0).add(new Chain("", "", "", 0f, 0));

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
                List<Chain> to = best.get(j);
                for (Chain chain : from) {
                    for (int e = 0; e < entries.size() && e < COMPOSE_WORDS_PER_STEP; e++) {
                        PinyinDict.Entry entry = entries.get(e);
                        to.add(chain.append(entry.word, entry.pinyin, entry.freq));
                    }
                }
                trimBeam(to);
            }
        }

        for (Chain chain : best.get(n)) {
            if (chain.parts < 2) {
                continue; // 整串本来就是一个词，那已经有候选了
            }
            Chain existing = out.get(chain.word);
            if (existing == null || chain.effectiveLog > existing.effectiveLog) {
                out.put(chain.word, chain);
            }
        }
    }

    /** 某个音节位置上的链太多就按分砍尾巴。这是**单点**的闸门，不是全局限额。 */
    private static void trimBeam(List<Chain> chains) {
        if (chains.size() <= COMPOSE_BEAM) {
            return;
        }
        chains.sort((a, b) -> Float.compare(b.effectiveLog, a.effectiveLog));
        chains.subList(COMPOSE_BEAM, chains.size()).clear();
    }

    /** 若干个词首尾相接拼出来的一条候选。 */
    private static final class Chain {
        final String word;
        final String pinyin;
        /** 最后一个词，用来做"每个尾字都露一面"的轮转。 */
        final String lastPart;
        /** 各词 log(1+词频) 之和。 */
        final float logFreq;
        final int parts;
        /** 扣掉拼接罚分之后的等效 log 词频，排序和打分都用它。 */
        final float effectiveLog;

        Chain(String word, String pinyin, String lastPart, float logFreq, int parts) {
            this.word = word;
            this.pinyin = pinyin;
            this.lastPart = lastPart;
            this.logFreq = logFreq;
            this.parts = parts;
            this.effectiveLog = parts <= 1 ? logFreq : logFreq - COMPOSE_PENALTY * parts;
        }

        Chain append(String moreWord, String morePinyin, int moreFreq) {
            return new Chain(word + moreWord,
                    pinyin.isEmpty() ? morePinyin : pinyin + "'" + morePinyin,
                    moreWord,
                    logFreq + (float) Math.log(1 + Math.max(1, moreFreq)),
                    parts + 1);
        }
    }

    // ------------------------------------------------------------ 学习 ----

    /**
     * 用户上屏了一个词。
     *
     * @param input 触发这次选择的拼音串（纠错表就是按它索引的）
     * @param word  上屏的词
     */
    public void commit(String input, String word) {
        if (word == null || word.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        EditTracker.Correction fix = editTracker.commit(input, word, precedingText, now);

        learning.recordCommit(packageName, word);
        if (fix != null) {
            learning.recordCorrection(fix.precedingText, fix.pinyin, fix.rejected, fix.accepted);
        }
        // 这次选中的词是靠容错猜出来的（他少打/多打/打错了一个字母）。
        // 把这个"输入串 → 词"记下来，下次同样的输入就不用再猜一遍了。
        if (isFuzzySelection(word)) {
            learning.recordInputFix(input, word);
        }
        // 连着打的时候记一笔"上一个词 → 这个词"。联想的准确度主要靠它：
        // 内置模型学的是法律语料的词序，用户自己习惯的说法只有这里记得住。
        // 隔得久了就不记 —— 那是新的一句话，两个词之间没有关系。
        if (lastCommittedWord != null && !lastCommittedWord.isEmpty()
                && now - lastCommitTime <= COMPOUND_WINDOW_MS) {
            learning.recordPair(lastCommittedWord, word);
        }
        train(word, fix);
        rememberForCompounding(word);

        precedingText = precedingText + word;
        lastCommittedWord = word;
        dirty = true;
    }

    /**
     * 用户从联想里点了某个词。
     *
     * 和 {@link #commit} 的区别在于没有拼音输入，所以不存在"打错了"这回事：
     * 不去碰纠错账本，也不记"输入串 → 词"的补救表。
     *
     * 但"摆在候选栏上却没被选中的那些联想词"依然是有效的负样本 —— 用户明明
     * 看见「收到」摆在第二个还是选了第一个，这个偏好模型该记住。这就是联想
     * 反过来训练模型、让下一次联想更准的地方。
     */
    public void commitSuggestion(String word) {
        if (word == null || word.isEmpty()) {
            return;
        }
        // 走一遍 tracker 只是为了让它的状态跟着往前走：把「上一个上屏的词」
        // 更新成它，顺带清掉可能挂着的待确认纠错。拼音那一栏故意填词本身
        // （汉字），和任何真实拼音串都不相等 —— 从联想里选词不可能是
        // "对上一个上屏词的纠正"。
        editTracker.commit(word, word, precedingText, System.currentTimeMillis());

        // 这里记词对尤其重要：连续联想就是一路点下去，用户点出来的每一对
        // 都是"他确实想这么打"的直接证据，比什么信号都干净。
        long now = System.currentTimeMillis();
        if (lastCommittedWord != null && !lastCommittedWord.isEmpty()
                && now - lastCommitTime <= COMPOUND_WINDOW_MS) {
            learning.recordPair(lastCommittedWord, word);
        }

        learning.recordCommit(packageName, word);
        train(word, null);
        rememberForCompounding(word);

        precedingText = precedingText + word;
        lastCommittedWord = word;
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
     * 把刚上屏的词和前面几个词拼起来，看看能不能凑出一个内置词库里没有的新词。
     *
     * 用户打「这个是」的时候，词库里没有这个词，他只能先选「这个」再选「是」。
     * 这两次上屏一拼就是「这个是」，连同它的完整拼音 zhe'ge'shi 一起记下来，
     * 下次不管打 zgs、zhegs、zges 还是 zhegeshi，它都会出现在候选里。
     *
     * 三道闸门防止记下一堆没意义的组合：两次上屏之间不能隔太久（跨句不算连着打）、
     * 组合后不能太长、内置词库里已经有的不记。
     */
    private void rememberForCompounding(String word) {
        long now = System.currentTimeMillis();
        if (now - lastCommitTime > COMPOUND_WINDOW_MS) {
            // 隔了一会儿才接着打，多半是新的一句话，不能和前面的拼
            recentWords.clear();
            recentPinyin.clear();
        }
        lastCommitTime = now;

        String pinyin = canonicalPinyin(word);
        if (pinyin == null || pinyin.isEmpty()) {
            // 有字查不到读音，宁可这次不记，也别拿错的拼音去建词条
            recentWords.clear();
            recentPinyin.clear();
            return;
        }
        recentWords.addLast(word);
        recentPinyin.addLast(pinyin);
        while (recentWords.size() > MAX_COMPOUND_WORDS) {
            recentWords.removeFirst();
            recentPinyin.removeFirst();
        }

        List<String> words = new ArrayList<>(recentWords);
        List<String> pinyins = new ArrayList<>(recentPinyin);
        for (int span = words.size(); span >= 2; span--) {
            int from = words.size() - span;
            StringBuilder combinedWord = new StringBuilder();
            StringBuilder combinedPinyin = new StringBuilder();
            for (int i = from; i < words.size(); i++) {
                combinedWord.append(words.get(i));
                if (combinedPinyin.length() > 0) {
                    combinedPinyin.append('\'');
                }
                combinedPinyin.append(pinyins.get(i));
            }
            if (combinedWord.length() > MAX_USER_WORD_CHARS) {
                continue;
            }
            String newWord = combinedWord.toString();
            String newPinyin = combinedPinyin.toString();
            if (dict.hasExact(newPinyin, newWord)) {
                continue;
            }
            int count = userDict.record(newPinyin, newWord);
            if (count == 1) {
                trie.insert(newPinyin, newWord, UserDictionary.freqFor(count));
                dirty = true;
            }
        }
    }

    /**
     * 把汉字翻译回规范拼音（逐字取最常用的读音）。
     * 只要有一个字查不到读音就返回 null —— 拿一个不对的拼音去建词条，
     * 比不建更糟，它会在错误的输入下冒出来。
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
     * 一次在线更新：把用户选中的词抬起来，把同时摆在候选栏上却没被选中的压下去。
     *
     * 如果这次是纠错，被否掉的那个词会被额外当成负样本 —— 这就是"从上下文里
     * 学用户到底想要什么"落地的地方：同样的上文、同样的拼音，他选了 B 而不是 A，
     * 那么下次在这个上文下，B 就该排在 A 前面。
     */
    private void train(String word, EditTracker.Correction fix) {
        int[] positive = vocab.charsOf(word);
        if (positive.length == 0) {
            return;
        }
        int[] prevChars = lastCommittedWord == null ? null : vocab.charsOf(lastCommittedWord);
        int slot = appSlots.slotFor(packageName);
        NeuralRanker.Context ctx = ranker.context(prevChars, slot);

        // 负样本 = 刚才摆在候选栏上、却没被选中的那些词。拼音候选和联想候选
        // 都算：两种情况下"摆出来了却没选"都是同样干净的监督信号。
        //
        // 字级模型下这里不再要求"词必须在词表里" —— 任何词都能拆成字下标，
        // 所以用户自造的「今天天气」也能当正样本学进去。词级模型做不到这一点：
        // 那时表外词的下标是 -1，只能直接返回。
        List<int[]> negatives = new ArrayList<>();
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        seen.add(word);
        if (fix != null && fix.rejected != null && seen.add(fix.rejected)) {
            negatives.add(vocab.charsOf(fix.rejected));
        }
        for (String shown : lastShownWords) {
            if (negatives.size() >= MAX_NEGATIVES) {
                break;
            }
            if (shown == null || !seen.add(shown)) {
                continue;
            }
            negatives.add(vocab.charsOf(shown));
        }
        // 候选不够（比如用户直接上屏了没走候选栏），补几个随机词，
        // 保证正样本总能被抬起来，不然这一步等于没学
        int guard = 0;
        while (negatives.size() < MAX_NEGATIVES / 2 && guard++ < 64) {
            if (allWords.length == 0) {
                break;
            }
            int index = negativeSampler.nextInt(allWords.length);
            if (seen.add(allWords[index])) {
                negatives.add(allWordChars[index]);
            }
        }

        float lr = fix == null ? LEARNING_RATE : LEARNING_RATE * CORRECTION_LR_MULTIPLIER;
        ranker.learn(ctx, positive, negatives.toArray(new int[0][]), lr);
    }

    /**
     * 自动造词时最多往回看几个词。
     *
     * 原来是 3，结果是「落霞与孤鹜齐飞」这种七个字的短语永远建不出来 ——
     * 用户一个字一个字把它选完，回头一看只记下了最后三个字。用户的原话是
     * "选完一次后自动生成新词或短语"，而自动建词正是逐字输入唯一的意义：
     * 第一次靠手选，第二次就该直接出来。所以放到 8，够覆盖常见诗句和短语。
     */
    private static final int MAX_COMPOUND_WORDS = 8;
    /** 自动造出来的词条最长几个字。跟着上面一起放，不然回看得再远也拼不出来。 */
    private static final int MAX_USER_WORD_CHARS = 12;
    /** 两次上屏间隔超过这个时间就不算"连着打"，不再拼词。 */
    private static final long COMPOUND_WINDOW_MS = 8000L;

    /** 清空所有学习成果，回到出厂状态。 */
    public void resetLearning() {
        learning.clear();
        userDict.clear();
        editTracker.reset();
        recentWords.clear();
        recentPinyin.clear();
        lastCommittedWord = null;
        rebuildTrie();
        dirty = true;
    }
}
