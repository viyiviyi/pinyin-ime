package com.dsh.pinyin.engine;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 用户行为的显式统计：应用内词频 + 输错纠正表。
 *
 * 它和 {@link NeuralRanker} 是两条互补的路子：
 *   - 神经网络学的是"模糊的倾向"，优点是能泛化，缺点是慢、且说不清为什么；
 *   - 这里记的是"硬账本"，用户在这个应用里打过几次这个词、这个上下文下
 *     他最后纠正成了哪个词，都是精确的计数，立刻生效。
 *
 * 排序时两者一起用。硬账本负责"立竿见影"，模型负责"举一反三"。
 */
public final class LearningStore {

    /** 每个应用最多记多少个词，超出后淘汰计数最小的。 */
    private static final int MAX_WORDS_PER_APP = 2000;
    /** 纠错表最多多少条。 */
    private static final int MAX_CORRECTIONS = 5000;
    /** 上下文取前文末尾几个字。 */
    private static final int CONTEXT_CHARS = 2;
    /** 拉普拉斯平滑系数，避免新词的概率被算成 0。 */
    private static final float SMOOTHING = 0.5f;
    /** 同一个上文后面最多记多少个不同的后继词。 */
    private static final int MAX_PAIRS_PER_WORD = 32;
    /** 词对表最多记多少个不同的上文。 */
    private static final int MAX_PAIR_CONTEXTS = 6000;

    /**
     * 这几张表都用并发容器，理由和 {@link UserDictionary} 完全一样：落盘发生在
     * 后台线程（{@code PinyinInputMethod.saveNow}），它要遍历这些表，而主线程
     * 随时在往里记新的一笔。普通 HashMap 会当场抛 ConcurrentModificationException。
     *
     * 写入方只有输入法主线程一个，所以需要的是"一边写一边读不许炸"，不是多写方
     * 之间的原子性；weakly consistent 的迭代器正好够用。
     */
    private final Map<String, Map<String, Integer>> appCounts = new ConcurrentHashMap<>();
    private final Map<String, Integer> appTotals = new ConcurrentHashMap<>();
    private final Map<String, Integer> globalCounts = new ConcurrentHashMap<>();
    private long globalTotal;

    /**
     * 词 → 使用分，以及它上次更新的时刻。
     *
     * 这两张表专供**排序**，和上面那些统计表各管各的：排序要的是"这个词最近有多
     * 常用"，所以得能随时间长掉；而 appCounts 是"在这个应用里打过多少次"的原始
     * 统计，设置页显示的就是它，不该被衰减动到。
     *
     * 为什么不复用 globalCounts：它在 load() 里是从 appCounts 汇总出来的，
     * 把衰减写进它、下次读盘又会被汇总回来，白减。
     *
     * 衰减是**惰性**的：不遍历任何表，只在算某个词的分数时看它一眼，按它距上次
     * 更新多久减一档，减完写回并更新时间戳 —— 所以同一段空闲只会被扣一次。
     */
    private final Map<String, Integer> useScore = new ConcurrentHashMap<>();
    private final Map<String, Long> useUpdated = new ConcurrentHashMap<>();

    /** 上下文键 → 最终被选中的词 → 次数。 */
    private final Map<String, Map<String, Integer>> corrections = new ConcurrentHashMap<>();
    /** 上下文键 → 被用户否掉的词 → 次数。 */
    private final Map<String, Map<String, Integer>> rejections = new ConcurrentHashMap<>();
    /**
     * 输入串 → 词 → 次数。
     *
     * 用户把拼音打错了（少打、多打、打错一个字母），输入法靠容错把正确的词
     * 猜了出来，他选走了。这件事值得记下来：同一个输入串下次再出现，
     * 就不用再"猜"一遍了，直接把它顶上去。
     */
    private final Map<String, Map<String, Integer>> inputFixes = new ConcurrentHashMap<>();

    /**
     * 上一个词 → 下一个词 → 次数。
     *
     * 这是联想的命根子。内置模型是在法律语料上训出来的，学的是法律文书的词序；
     * 用户日常打完「今天」想接「天气」，模型压根没有这个知识，指望不上。但用户
     * 自己打过一次「今天 → 天气」，这件事就该被记住，而且**立刻**生效。
     *
     * 它也是"连续联想"能越用越准的原因：每点一次联想词，就往这张表里记一笔。
     */
    private final Map<String, Map<String, Integer>> pairs = new ConcurrentHashMap<>();

    // ------------------------------------------------------------ 记录 ----

    /**
     * 把某个词的学习痕迹全部清掉，让它回到"没被教过"的状态。
     *
     * 用户长按一个候选词选"移除"时走这里（见 {@code ImeEngine.forget}）：自造的词条
     * 由 {@link UserDictionary} 那边删，而"这个词在我这儿特别常用""这个词是纠错学来的"
     * "这个词是容错救回来的"这些加成记在本类里，必须一起清 —— 只清一半的话，用户会
     * 觉得"明明移除了它怎么还排在前面"。
     *
     * **各处的总数要跟着减。** {@link #appBoost} 算的是"实际次数 对比 按全局比例得出的
     * 期望次数"，只删词的次数而不减总数，比例就偏了，受影响的会是**别的词**：
     * 分母变小，其他词会显得比实际更常用。所以 appTotals 和 globalTotal 都要同步减。
     */
    public void forget(String word) {
        if (word == null || word.isEmpty()) {
            return;
        }
        Integer globalGone = globalCounts.remove(word);
        if (globalGone != null) {
            globalTotal = Math.max(0, globalTotal - globalGone);
        }
        useScore.remove(word);
        useUpdated.remove(word);
        for (Map.Entry<String, Map<String, Integer>> entry : appCounts.entrySet()) {
            Integer gone = entry.getValue().remove(word);
            if (gone != null) {
                appTotals.merge(entry.getKey(), -gone, Integer::sum);
            }
        }
        forgetIn(corrections, word);
        forgetIn(rejections, word);
        forgetIn(inputFixes, word);
        forgetIn(pairs, word);
        // 它作为"上一个词"的那一份也清掉：那份记的是"这个词后面接过谁"，
        // 词本身都移除了，再拿它去联想没有意义。
        pairs.remove(word);
    }

    /** 把 word 从"上下文 → 词 → 次数"这张表的每个内层里删掉。 */
    private static void forgetIn(Map<String, Map<String, Integer>> table, String word) {
        for (Map<String, Integer> inner : table.values()) {
            inner.remove(word);
        }
    }

    /** 记一次上屏。 */
    public void recordCommit(String packageName, String word) {
        if (word == null || word.isEmpty()) {
            return;
        }
        String pkg = packageName == null ? "" : packageName;
        Map<String, Integer> counts = appCounts.computeIfAbsent(pkg, k -> new ConcurrentHashMap<>());
        counts.merge(word, 1, Integer::sum);
        appTotals.merge(pkg, 1, Integer::sum);
        globalCounts.merge(word, 1, Integer::sum);
        globalTotal++;
        // 排序用的那一份：每上屏一次加一分，并记下这次是什么时候
        useScore.merge(word, 1, Integer::sum);
        useUpdated.put(word, System.currentTimeMillis());
        if (counts.size() > MAX_WORDS_PER_APP) {
            trimSmallest(counts, MAX_WORDS_PER_APP);
        }
    }

    /**
     * 为**词里的一个字**补记一次：用户选「天气」，说明他认可「天」和「气」，
     * 下次打 tian 时「天」该排得更前。
     *
     * **只动排序用的那张使用分表**，不碰按应用的统计（`appCounts` / `appTotals`）
     * 和总数（`globalTotal`）。理由是那几张表算的是"占比"：{@link #appBoost} 拿
     * "这个词在这个应用里出现几次" 除以总数，把组成字的补记也算进分母，会让所有词
     * 的偏好一起变低。而且补记只记排序就够了 —— 它就是为排序加的。
     */
    public void recordWordPart(String word) {
        if (word == null || word.isEmpty()) {
            return;
        }
        useScore.merge(word, 1, Integer::sum);
        useUpdated.put(word, System.currentTimeMillis());
    }

    /** 3 天以内不算"久不用"。 */
    private static final long IDLE_QUIET_MS = 3L * 24 * 3600 * 1000;
    /** 3 到 7 天：用出来的分留六成。 */
    private static final long IDLE_WEEK_MS = 7L * 24 * 3600 * 1000;
    /** 7 到 30 天：留三成。 */
    private static final long IDLE_MONTH_MS = 30L * 24 * 3600 * 1000;

    /**
     * 这个词现在的"使用分"，顺手把久不用该扣的扣掉。
     *
     * **只扣用出来的分，基础词频一分不动**（基础词频在候选那边，见 ImeEngine 的
     * 打分）。所以一个词无论多久不用，分都不会掉到它的原始值以下：内置词回落到
     * 词库给它的词频，用户词回落到它出生时那个高基础分。
     *
     * 不做任何遍历 —— 只在算到某个词的时候看它一眼，减完写回并更新时间，同一段
     * 空闲只会被扣一次。
     *
     * @param now 当前时刻（毫秒）。由调用方传进来，好让测试能模拟"过了十天"。
     */
    public int decayedUse(String word, long now) {
        if (word == null || word.isEmpty()) {
            return 0;
        }
        Integer score = useScore.get(word);
        if (score == null || score <= 0) {
            return 0;
        }
        Long updated = useUpdated.get(word);
        if (updated == null) {
            useUpdated.put(word, now);
            return score;
        }
        long idle = now - updated;
        if (idle <= IDLE_QUIET_MS) {
            return score;
        }
        float keep = idle <= IDLE_WEEK_MS ? 0.6f : (idle <= IDLE_MONTH_MS ? 0.3f : 0f);
        int decayed = (int) (score * keep);
        useScore.put(word, decayed);
        useUpdated.put(word, now);
        return decayed;
    }

    /**
     * 记一次输错纠正。
     *
     * @param precedingText 出错位置之前的已上屏文本
     * @param pinyin        触发这次选择的拼音串
     * @param rejected      用户先选了、随后又删掉的那个词
     * @param accepted      用户最终真正想要的词
     */
    public void recordCorrection(String precedingText, String pinyin,
                                 String rejected, String accepted) {
        if (accepted == null || accepted.isEmpty()) {
            return;
        }
        String key = contextKey(precedingText, pinyin);
        if (rejected != null && !rejected.isEmpty() && !rejected.equals(accepted)) {
            Map<String, Integer> rej = rejections.computeIfAbsent(key, k -> new ConcurrentHashMap<>());
            rej.merge(rejected, 1, Integer::sum);
            trimSmallest(rej, MAX_CORRECTIONS);
        }
        Map<String, Integer> acc = corrections.computeIfAbsent(key, k -> new ConcurrentHashMap<>());
        acc.merge(accepted, 1, Integer::sum);
        trimSmallest(acc, MAX_CORRECTIONS);
    }

    /**
     * 记一次"输入拼错了但被容错救回来"。
     *
     * @param input 用户实际敲出来的字母（可能是少打/多打/打错的）
     * @param word  他最终选走的词
     */
    public void recordInputFix(String input, String word) {
        if (input == null || input.isEmpty() || word == null || word.isEmpty()) {
            return;
        }
        Map<String, Integer> words = inputFixes.computeIfAbsent(normalizeInput(input),
                k -> new ConcurrentHashMap<>());
        words.merge(word, 1, Integer::sum);
        trimSmallest(words, MAX_CORRECTIONS);
    }

    /**
     * 记一次"上一个词后面接了这个词"。
     *
     * 只在用户确实是连着打的时候记（调用方负责判断时间窗口和换句），
     * 隔了很久或者换了输入框的都不算。
     */
    public void recordPair(String previous, String word) {
        if (previous == null || previous.isEmpty() || word == null || word.isEmpty()
                || previous.equals(word)) {
            return;
        }
        Map<String, Integer> next = pairs.computeIfAbsent(previous, k -> new ConcurrentHashMap<>());
        next.merge(word, 1, Integer::sum);
        trimSmallest(next, MAX_PAIRS_PER_WORD);
        if (pairs.size() > MAX_PAIR_CONTEXTS) {
            // 极少走到这里（要到六千个不同的上文）。真走到了就砍掉一半，
            // 砍的是后继最少的那些上文 —— 它们本来也提供不了什么信息。
            trimSmallestKeys(pairs, MAX_PAIR_CONTEXTS / 2);
        }
    }

    /**
     * 在"上文是 previous"的条件下，下一个词是 word 的可能性，0 到 1。
     *
     * 分母是**这个上文一共出现过几次**，不是"这个词对出现过几次"。这一点是
     * 实测逼出来的：一开始按次数给分，结果联想越用越差 —— 「的」「是」这种
     * 高频上文用不了多久就跟过成千上万个不同的词，每个都"出现过一两次"，
     * 全被当成证据往前顶，真正该出现的那个反而被埋了。模拟 4000 步，命中率
     * 从 29% 一路掉到 18%。
     *
     * 换成比例之后，这些噪声自然就没了：跟过一千次的「的」，某个后继只出现过
     * 一次，比例是千分之一，一点也不像证据。
     *
     * 注意这是近似值：同一个上文的后续词表有上限（{@link #MAX_PAIRS_PER_WORD}），
     * 超出就只留最高频的那些，所以分母会偏小、比例会偏大。对高频上文来说这个
     * 偏差可以忽略（留下的那些加起来还是很大）。
     */
    public float pairBoost(String previous, String word) {
        if (previous == null || previous.isEmpty() || word == null || word.isEmpty()) {
            return 0f;
        }
        Map<String, Integer> next = pairs.get(previous);
        if (next == null) {
            return 0f;
        }
        Integer count = next.get(word);
        if (count == null || count <= 0) {
            return 0f;
        }
        int total = 0;
        for (int value : next.values()) {
            total += value;
        }
        if (total <= 0) {
            return 0f;
        }
        return (float) count / total;
    }

    /** 词对表里一共记了多少条"上文 → 后继"。 */
    public int pairEntries() {
        int total = 0;
        for (Map<String, Integer> next : pairs.values()) {
            total += next.size();
        }
        return total;
    }

    /**
     * 在上文 previous 之后，用户打过哪些词，按打过的次数从多到少。
     *
     * 联想要用它把候选池补齐：用户打过的词对里那些后继词，可能压根不在内置
     * 词库里（用户自造的词），粗排那一轮根本够不着它们。
     */
    public List<String> nextWords(String previous, int limit) {
        Map<String, Integer> next = pairs.get(previous);
        if (next == null || next.isEmpty() || limit <= 0) {
            return Collections.emptyList();
        }
        List<Map.Entry<String, Integer>> all = new ArrayList<>(next.entrySet());
        all.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        List<String> out = new ArrayList<>(Math.min(limit, all.size()));
        for (int i = 0; i < all.size() && i < limit; i++) {
            out.add(all.get(i).getKey());
        }
        return out;
    }

    /** 按值的总和丢掉最小的那些键，直到只剩 keep 个。 */
    private static void trimSmallestKeys(Map<String, Map<String, Integer>> map, int keep) {
        List<Map.Entry<String, Map<String, Integer>>> all = new ArrayList<>(map.entrySet());
        all.sort(Comparator.comparingInt(entry -> -sumOf(entry.getValue())));
        for (int i = keep; i < all.size(); i++) {
            map.remove(all.get(i).getKey());
        }
    }

    private static int sumOf(Map<String, Integer> counts) {
        int total = 0;
        for (int value : counts.values()) {
            total += value;
        }
        return total;
    }

    /** 这个输入串以前被救回过这个词 —— 那就别再猜了，直接给分。 */
    public float inputFixBoost(String input, String word) {
        if (input == null || input.isEmpty() || word == null || word.isEmpty()) {
            return 0f;
        }
        Map<String, Integer> words = inputFixes.get(normalizeInput(input));
        if (words == null) {
            return 0f;
        }
        Integer count = words.get(word);
        if (count == null || count <= 0) {
            return 0f;
        }
        return Math.min(3.5f, (float) Math.log(1 + count) * 1.5f);
    }

    /** 输入串在比较和索引时统一小写、去掉撇号，和音节树的处理保持一致。 */
    private static String normalizeInput(String input) {
        return input.toLowerCase(Locale.ROOT).replace("'", "");
    }

    private static void trimSmallest(Map<String, Integer> counts, int limit) {        if (counts.size() <= limit) {
            return;
        }
        List<Map.Entry<String, Integer>> entries = new ArrayList<>(counts.entrySet());
        entries.sort(Comparator.comparingInt(Map.Entry::getValue));
        int remove = counts.size() - limit;
        for (int i = 0; i < remove; i++) {
            counts.remove(entries.get(i).getKey());
        }
    }

    /** 上下文键：前文末尾两字 + 拼音。用不可见字符分隔，避免和汉字内容撞车。 */
    static String contextKey(String precedingText, String pinyin) {
        String tail = precedingText == null ? "" : precedingText;
        if (tail.length() > CONTEXT_CHARS) {
            tail = tail.substring(tail.length() - CONTEXT_CHARS);
        }
        return tail + '\u0001' + (pinyin == null ? "" : pinyin);
    }

    // ------------------------------------------------------------ 打分 ----

    /**
     * 应用偏好加成。
     *
     * 算法是"实际次数 对比 期望次数"：先按全局分布算出这个词在这个应用里
     * **本该**出现多少次，再看实际出现了多少。多出来的部分就是偏好。
     *
     * 为什么不能直接比占比：如果用户只在一个应用里打过字，那么"这个应用的分布"
     * 就等于"全局分布"，占比一比永远是 1，什么也学不到。用期望次数就不会 ——
     * 参照物是全局，不是自己。
     */
    public float appBoost(String packageName, String word) {
        if (word == null || word.isEmpty()) {
            return 0f;
        }
        String pkg = packageName == null ? "" : packageName;
        int appTotal = appTotals.getOrDefault(pkg, 0);
        if (appTotal <= 0 || globalTotal <= 0) {
            return 0f;
        }
        Map<String, Integer> counts = appCounts.get(pkg);
        int appCount = counts == null ? 0 : counts.getOrDefault(word, 0);
        int globalCount = globalCounts.getOrDefault(word, 0);

        // 按全局比例，这个词在这个应用里"本该"出现多少次
        float expected = globalCount * ((float) appTotal / (float) globalTotal);
        float boost = (float) Math.log((appCount + SMOOTHING) / (expected + SMOOTHING));
        // 夹一下，避免早期数据量小的时候冒出特别夸张的值
        if (boost > 4f) {
            return 4f;
        }
        return Math.max(boost, -4f);
    }

    /** 纠错加成：这个上下文里，用户以前最终选的就是这个词。 */
    public float correctionBoost(String precedingText, String pinyin, String word) {
        return boostOf(corrections, precedingText, pinyin, word, 1.5f);
    }

    /** 纠错惩罚：这个上下文里，用户以前明确否掉过这个词。 */
    public float rejectionBoost(String precedingText, String pinyin, String word) {
        return -boostOf(rejections, precedingText, pinyin, word, 1.2f);
    }

    private static float boostOf(Map<String, Map<String, Integer>> table,
                                 String precedingText, String pinyin, String word, float scale) {
        if (word == null || word.isEmpty()) {
            return 0f;
        }
        Map<String, Integer> counts = table.get(contextKey(precedingText, pinyin));
        if (counts == null) {
            return 0f;
        }
        Integer count = counts.get(word);
        if (count == null || count <= 0) {
            return 0f;
        }
        // 1 次就到 1.04，5 次 2.7，10 次封顶 3.5 左右：见得越多越可信，但不要压死模型
        return Math.min(3.5f, (float) Math.log(1 + count) * scale);
    }

    // ------------------------------------------------------------ 查询 ----

    /** 某个应用下学到的词数。 */
    public int wordsFor(String packageName) {
        Map<String, Integer> counts = appCounts.get(packageName == null ? "" : packageName);
        return counts == null ? 0 : counts.size();
    }

    /** 某个应用下最常用的若干词，用于设置页展示。 */
    public List<String> topWords(String packageName, int limit) {
        Map<String, Integer> counts = appCounts.get(packageName == null ? "" : packageName);
        if (counts == null) {
            return Collections.emptyList();
        }
        List<Map.Entry<String, Integer>> entries = new ArrayList<>(counts.entrySet());
        entries.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : entries) {
            if (out.size() >= limit) {
                break;
            }
            out.add(entry.getKey());
        }
        return out;
    }

    /** 学到的应用数量。 */
    public int trackedApps() {
        return appCounts.size();
    }

    /** 纠错表里的上下文条目数。 */
    public int correctionEntries() {
        return corrections.size();
    }

    public long totalCommits() {
        return globalTotal;
    }

    /** 清空全部学习数据。 */
    public void clear() {
        appCounts.clear();
        appTotals.clear();
        globalCounts.clear();
        useScore.clear();
        useUpdated.clear();
        corrections.clear();
        rejections.clear();
        inputFixes.clear();
        pairs.clear();
        globalTotal = 0;
    }

    /** 靠容错救回来的输入串有多少个。 */
    public int inputFixEntries() {
        return inputFixes.size();
    }

    // ------------------------------------------------------------ 落盘 ----

    /**
     * 文本格式，一行一条：
     *   A&lt;TAB&gt;包名&lt;TAB&gt;词&lt;TAB&gt;次数
     *   C&lt;TAB&gt;上下文键&lt;TAB&gt;词&lt;TAB&gt;次数
     *   R&lt;TAB&gt;上下文键&lt;TAB&gt;词&lt;TAB&gt;次数
     *   F&lt;TAB&gt;输入串&lt;TAB&gt;词&lt;TAB&gt;次数
     *   P&lt;TAB&gt;上一个词&lt;TAB&gt;下一个词&lt;TAB&gt;次数
     * 字段做 URL 编码，这样汉字、制表符、换行都能安全通过。
     */
    public void save(Writer rawOut) throws IOException {
        BufferedWriter out = new BufferedWriter(rawOut, 1 << 16);
        out.write("# pinyin-ime learning data v1");
        out.newLine();
        for (Map.Entry<String, Map<String, Integer>> app : appCounts.entrySet()) {
            for (Map.Entry<String, Integer> word : app.getValue().entrySet()) {
                writeRow(out, "A", app.getKey(), word.getKey(), word.getValue());
            }
        }
        for (Map.Entry<String, Map<String, Integer>> entry : corrections.entrySet()) {
            for (Map.Entry<String, Integer> word : entry.getValue().entrySet()) {
                writeRow(out, "C", entry.getKey(), word.getKey(), word.getValue());
            }
        }
        for (Map.Entry<String, Map<String, Integer>> entry : rejections.entrySet()) {
            for (Map.Entry<String, Integer> word : entry.getValue().entrySet()) {
                writeRow(out, "R", entry.getKey(), word.getKey(), word.getValue());
            }
        }
        for (Map.Entry<String, Map<String, Integer>> entry : inputFixes.entrySet()) {
            for (Map.Entry<String, Integer> word : entry.getValue().entrySet()) {
                writeRow(out, "F", entry.getKey(), word.getKey(), word.getValue());
            }
        }
        for (Map.Entry<String, Map<String, Integer>> entry : pairs.entrySet()) {
            for (Map.Entry<String, Integer> word : entry.getValue().entrySet()) {
                writeRow(out, "P", entry.getKey(), word.getKey(), word.getValue());
            }
        }
        // 使用分单独一行：S<TAB>词<TAB>分<TAB>上次更新时刻（毫秒）
        for (Map.Entry<String, Integer> entry : useScore.entrySet()) {
            Long at = useUpdated.get(entry.getKey());
            writeScoreRow(out, entry.getKey(), entry.getValue(), at == null ? 0L : at);
        }
        out.flush();
    }

    private static void writeScoreRow(BufferedWriter out, String word, int score, long updated)
            throws IOException {
        out.write('S');
        out.write('\t');
        out.write(encode(word));
        out.write('\t');
        out.write(Integer.toString(score));
        out.write('\t');
        out.write(Long.toString(updated));
        out.newLine();
    }

    private static void writeRow(BufferedWriter out, String kind, String key, String word, int count)
            throws IOException {
        out.write(kind);
        out.write('\t');
        out.write(encode(key));
        out.write('\t');
        out.write(encode(word));
        out.write('\t');
        out.write(Integer.toString(count));
        out.newLine();
    }

    private static String encode(String value) {
        try {
            return URLEncoder.encode(value == null ? "" : value, "UTF-8");
        } catch (IOException e) {
            return "";
        }
    }

    private static String decode(String value) {
        try {
            return URLDecoder.decode(value, "UTF-8");
        } catch (IOException e) {
            return value;
        }
    }

    /** 读回学习数据。格式不对的行直接跳过，不因为一行脏数据丢掉全部历史。 */
    public void load(Reader rawIn) throws IOException {
        BufferedReader in = new BufferedReader(rawIn, 1 << 16);
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isEmpty() || line.charAt(0) == '#') {
                continue;
            }
            String[] parts = line.split("\t", -1);
            if (parts.length < 4) {
                continue;
            }
            if ("S".equals(parts[0])) {
                // S<TAB>词<TAB>分<TAB>上次更新时刻 —— 排序用的使用分，格式和别的行不同
                String scored = decode(parts[1]);
                int score;
                long updated;
                try {
                    score = Integer.parseInt(parts[2]);
                    updated = Long.parseLong(parts[3]);
                } catch (NumberFormatException e) {
                    continue;
                }
                if (scored.isEmpty() || score <= 0) {
                    continue;
                }
                useScore.merge(scored, score, Integer::sum);
                Long old = useUpdated.get(scored);
                if (old == null || updated > old) {
                    useUpdated.put(scored, updated);
                }
                continue;
            }
            int count;
            try {
                count = Integer.parseInt(parts[3]);
            } catch (NumberFormatException e) {
                continue;
            }
            if (count <= 0) {
                continue;
            }
            String key = decode(parts[1]);
            String word = decode(parts[2]);
            if (word.isEmpty()) {
                continue;
            }
            switch (parts[0]) {
                case "A":
                    appCounts.computeIfAbsent(key, k -> new ConcurrentHashMap<>()).merge(word, count, Integer::sum);
                    appTotals.merge(key, count, Integer::sum);
                    globalCounts.merge(word, count, Integer::sum);
                    globalTotal += count;
                    break;
                case "C":
                    corrections.computeIfAbsent(key, k -> new ConcurrentHashMap<>()).merge(word, count, Integer::sum);
                    break;
                case "R":
                    rejections.computeIfAbsent(key, k -> new ConcurrentHashMap<>()).merge(word, count, Integer::sum);
                    break;
                case "F":
                    inputFixes.computeIfAbsent(key, k -> new ConcurrentHashMap<>()).merge(word, count, Integer::sum);
                    break;
                case "P":
                    pairs.computeIfAbsent(key, k -> new ConcurrentHashMap<>()).merge(word, count, Integer::sum);
                    break;
                default:
                    break;
            }
        }
    }
}
