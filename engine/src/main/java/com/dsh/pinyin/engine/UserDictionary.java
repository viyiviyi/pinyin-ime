package com.dsh.pinyin.engine;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 用户自己长出来的词条。
 *
 * 内置词库再全，也装不下「张三」「我们组的项目代号」这类东西。所以除了内置词库，
 * 还有这一本：当用户把几个词连着打出来、连起来正好是词库里没有的一个词时，
 * 就把这个词连同它的完整拼音一起记下来，累计到 {@link #MIN_COUNT} 次才生效。
 * 生效之后，它就和内置词条一样能被 zgs、zhegs、zhegeshi 这些写法命中。
 *
 * 词频给的是一个中等偏上的固定区间而不是真实次数，目的是：在它自己的拼音下
 * 能排到前面（那里通常没有竞争者），但不要去和内置的高频词抢别的位置。
 */
public final class UserDictionary {

    /** 最多记多少条，超了就淘汰最不常用的。 */
    private static final int MAX_WORDS = 5000;
    /**
     * 用户词出生时的基础词频。
     *
     * 定得比绝大多数内置词都高（词库的 p99 是 44371、中位才 1094），这样刚造出来
     * 的词出生就在候选前排，不必藏在几百个候选后面等用户去翻。
     *
     * 但**只高过"出生分"**：内置词被用得多会涨上去（每上屏一次加一档，见
     * LearningStore.decayedUse 与 ImeEngine 的打分），用户反复用的常用字照样能把
     * 它超过去。所以这个数不再随造词次数变 —— "用得多"统一由账本那张使用分表
     * 负责，两处各加一次就成了重复计分。
     */
    public static final int BASE_FREQ = 100_000;

    /**
     * 累计到这个次数才算"记住了"，之前只计数、不出现在候选里。
     *
     * 原来是打一次就插进音节树、立刻生效，于是用户随手一次输入留下的字组合
     * （「起去」「看电」这种跨词边界的碎片）也变成了自造词，自造词库很快被
     * 垃圾塞满。用户给的口径是"连续输入多次的才记"：前两次只累计，第三次起
     * 才真正进候选，也只有到那时它才是一个"用户确实常打"的词。
     */
    public static final int MIN_COUNT = 3;

    /**
     * 刚到 {@link #MIN_COUNT} 时，用户词条在排序里只能拿到这么多加成（占满额的比例）。
     *
     * 原来是"打够次数就满额"，于是刚造出来的词立刻顶到第一位，把同拼音下用户
     * 真正在用的常用字挤下去 —— 而且永远退不回来（用户报的正是这个：打了几次
     * shawany 之后「啥」就再也没回到第一位）。改成从一小笔起步、越用越大：
     * 偶尔凑出来的词排在常用字附近但不挡路，真正常用的词才顶上去。
     */
    private static final float MIN_STRENGTH = 0.35f;

    /**
     * 打到这个次数拿满额加成。
     *
     * 比 {@link #MIN_COUNT} 高一截是有意的：从"记住"到"顶到最前"之间要留一段
     * 观察期，不然那个门槛就等于"造词的瞬间抢占第一位"。
     */
    private static final int FULL_STRENGTH_COUNT = 12;

    /**
     * 这个词条在排序里该拿多少加成（0 到 1）。
     *
     * 没到门槛、或者压根不是用户词条时返回 0。
     */
    public float strengthOf(String word) {
        Integer count = word == null ? null : bestCount.get(word);
        if (!active(count)) {
            return 0f;
        }
        int c = Math.min(count, FULL_STRENGTH_COUNT);
        int span = Math.max(1, FULL_STRENGTH_COUNT - MIN_COUNT);
        return MIN_STRENGTH + (1f - MIN_STRENGTH) * (c - MIN_COUNT) / (float) span;
    }

    /** 累计次数够不够"记住"。 */
    private static boolean active(Integer count) {
        return count != null && count >= MIN_COUNT;
    }

    /** 一个用户词条。 */
    public static final class Entry {
        public final String pinyin;
        public final String word;
        public final int count;

        Entry(String pinyin, String word, int count) {
            this.pinyin = pinyin;
            this.word = word;
            this.count = count;
        }

        /** 换算成参与排序用的词频。 */
        public int freq() {
            return freqFor(count);
        }

        @Override
        public String toString() {
            return word + "(" + pinyin + "×" + count + ")";
        }
    }

    /**
     * 拼音 → 词 → 次数。
     *
     * 这里用并发容器，是为了**落盘**：输入法把存盘放在后台线程
     * （{@code PinyinInputMethod.saveNow}），那条线程会遍历这本词库，而主线程
     * 随时可能又造出一个新词。普通 HashMap 的迭代器要求"遍历期间结构不许变"，
     * 一变就抛 ConcurrentModificationException —— 1.0.73 的真机崩溃就是这么来的
     * （堆栈落在本类的 save 上）。
     *
     * 写入方其实只有一个（输入法主线程），所以这里要的不是多写方之间的原子性，
     * 而是"一边写一边读不许炸"：迭代器弱一致、读到的是某一刻的近似全貌，足矣。
     *
     * 注意这里存的是**全部计数**，包含还没到 {@link #MIN_COUNT} 的那些：
     * 它们要留着继续累计，也要跟着落盘，只是对外不算"记住"。
     */
    private final Map<String, Map<String, Integer>> byPinyin = new ConcurrentHashMap<>();

    /**
     * 词 → 它在任何拼音下最高的那个次数。
     *
     * 解码器的成词加成按"这个词有多常用"给分，用户词条也要参与 —— 不然用户
     * 刚打完的短语，回头打首字母时在字格里拿不到任何加成，就还是出不来。
     * 同一个词可能挂在多个拼音下（多音字），取次数最高的那个。
     *
     * 它同时是本类判断"记没记住"的唯一依据（{@link #active}）。
     */
    private final Map<String, Integer> bestCount = new ConcurrentHashMap<>();

    /**
     * 用户词条参与排序用的词频。
     *
     * 现在只返回出生基础分，**不再随造词次数变**："用得多就该排得前"这件事由
     * LearningStore 那张使用分表统一负责（理由见 {@link #BASE_FREQ}）。
     */
    public static int freqFor(int count) {
        return BASE_FREQ;
    }

    /**
     * 记一次用户造词。
     *
     * @return 记录之后这个词条的总次数；拼音或词为空时返回 0
     */
    public int record(String pinyin, String word) {
        if (pinyin == null || pinyin.isEmpty() || word == null || word.isEmpty()) {
            return 0;
        }
        Map<String, Integer> bucket = byPinyin.computeIfAbsent(pinyin,
                k -> new ConcurrentHashMap<>());
        int count = bucket.merge(word, 1, Integer::sum);
        Integer old = bestCount.get(word);
        if (old == null || count > old) {
            bestCount.put(word, count);
        }
        if (totalWords() > MAX_WORDS) {
            trim();
        }
        return count;
    }

    /** 全部条目数（含还没到门槛的），只在淘汰和统计内部用。 */
    private int totalWords() {
        int total = 0;
        for (Map<String, Integer> words : byPinyin.values()) {
            total += words.size();
        }
        return total;
    }

    /**
     * 真正"记住"的条目数。
     *
     * 设置页显示的「自动建立的词条」用的就是这个数：只计到了门槛、会出现在
     * 候选里的那些，没到门槛的半成品不算。
     */
    public int size() {
        int total = 0;
        for (Map<String, Integer> bucket : byPinyin.values()) {
            for (Integer count : bucket.values()) {
                if (active(count)) {
                    total++;
                }
            }
        }
        return total;
    }

    public boolean isEmpty() {
        return size() == 0;
    }

    private void trim() {
        List<Map.Entry<String, Map.Entry<String, Integer>>> flat = new ArrayList<>();
        for (Map.Entry<String, Map<String, Integer>> entry : byPinyin.entrySet()) {
            for (Map.Entry<String, Integer> word : entry.getValue().entrySet()) {
                flat.add(new java.util.AbstractMap.SimpleEntry<>(entry.getKey(), word));
            }
        }
        flat.sort(Comparator.comparingInt(e -> e.getValue().getValue()));
        int remove = flat.size() - MAX_WORDS;
        for (int i = 0; i < remove; i++) {
            Map.Entry<String, Map.Entry<String, Integer>> victim = flat.get(i);
            Map<String, Integer> words = byPinyin.get(victim.getKey());
            if (words != null) {
                words.remove(victim.getValue().getKey());
                if (words.isEmpty()) {
                    byPinyin.remove(victim.getKey());
                }
            }
        }
        rebuildBestCount();
    }

    /** 淘汰之后重建"词 → 最高次数"的索引。 */
    private void rebuildBestCount() {
        bestCount.clear();
        for (Map<String, Integer> bucket : byPinyin.values()) {
            for (Map.Entry<String, Integer> entry : bucket.entrySet()) {
                Integer old = bestCount.get(entry.getKey());
                if (old == null || entry.getValue() > old) {
                    bestCount.put(entry.getKey(), entry.getValue());
                }
            }
        }
    }

    /**
     * 用户造过的这个词该按多少词频参与排序；没造过、或者还没打够次数，返回 null。
     *
     * 返回的是次数换算出来的**等效词频**，和内置词库的词频放在同一个尺度上比 ——
     * 解码器的成词加成就是拿它去加分的。
     */
    public Integer freqOf(String word) {
        Integer count = word == null ? null : bestCount.get(word);
        return active(count) ? freqFor(count) : null;
    }

    /** 这个拼音下学到的词，按次数降序；没到门槛的不列。 */
    public List<Entry> lookup(String pinyin) {
        Map<String, Integer> words = byPinyin.get(pinyin);
        if (words == null || words.isEmpty()) {
            return new ArrayList<>();
        }
        List<Entry> out = new ArrayList<>(words.size());
        for (Map.Entry<String, Integer> entry : words.entrySet()) {
            if (active(entry.getValue())) {
                out.add(new Entry(pinyin, entry.getKey(), entry.getValue()));
            }
        }
        out.sort((a, b) -> Integer.compare(b.count, a.count));
        return out;
    }

    public boolean contains(String pinyin, String word) {
        Map<String, Integer> words = byPinyin.get(pinyin);
        return words != null && active(words.get(word));
    }

    /** 全部生效词条，按次数降序。 */
    public List<Entry> entries() {
        List<Entry> out = new ArrayList<>();
        for (Map.Entry<String, Map<String, Integer>> entry : byPinyin.entrySet()) {
            for (Map.Entry<String, Integer> word : entry.getValue().entrySet()) {
                if (active(word.getValue())) {
                    out.add(new Entry(entry.getKey(), word.getKey(), word.getValue()));
                }
            }
        }
        out.sort((a, b) -> Integer.compare(b.count, a.count));
        return out;
    }

    /**
     * 删掉用户造过的这个词 —— 它在**所有拼音下**的记录都删，没到门槛的半成品也一并删。
     *
     * 长按候选词"移除自造词"走这里。只删用户自己造的这一份；内置词库里本来有没有
     * 这个词跟这件事无关（那是词库的事，见 {@code ImeEngine.forget} 的说明）。
     *
     * 每个拼音下留一个空桶不清理：查的时候拿到空表就等于没这个词，而桶的数量
     * 上限是用户造过的拼音种类，清不清都不影响正确性。
     *
     * @return 真的删掉了什么返回 true（界面用它区分"移除了自造词"和"只是还原了词频"）
     */
    public boolean forget(String word) {
        if (word == null || word.isEmpty()) {
            return false;
        }
        boolean removed = false;
        for (Map<String, Integer> bucket : byPinyin.values()) {
            if (bucket.remove(word) != null) {
                removed = true;
            }
        }
        bestCount.remove(word);
        return removed;
    }

    public void clear() {
        byPinyin.clear();
        bestCount.clear();
    }

    /** 这个词是不是用户自己造过、并且已经打够次数了。 */
    public boolean containsWord(String word) {
        return word != null && !word.isEmpty() && active(bestCount.get(word));
    }

    // ------------------------------------------------------------ 落盘 ----

    /**
     * 文本格式，一行一条：拼音&lt;TAB&gt;词&lt;TAB&gt;次数。字段做 URL 编码。
     *
     * **没到门槛的条目也要写出去**：次数得跨重启接着累计，不然用户每次开机都
     * 从零开始，永远到不了 {@link #MIN_COUNT}。
     */
    public void save(Writer rawOut) throws IOException {
        BufferedWriter out = new BufferedWriter(rawOut, 1 << 15);
        out.write("# pinyin-ime user dictionary v1");
        out.newLine();
        for (Map.Entry<String, Map<String, Integer>> entry : byPinyin.entrySet()) {
            for (Map.Entry<String, Integer> word : entry.getValue().entrySet()) {
                out.write(encode(entry.getKey()));
                out.write('\t');
                out.write(encode(word.getKey()));
                out.write('\t');
                out.write(Integer.toString(word.getValue()));
                out.newLine();
            }
        }
        out.flush();
    }

    /** 一行脏数据只丢那一行，不牵连整个词库。 */
    public void load(Reader rawIn) throws IOException {
        BufferedReader in = new BufferedReader(rawIn, 1 << 15);
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isEmpty() || line.charAt(0) == '#') {
                continue;
            }
            String[] parts = line.split("\t", -1);
            if (parts.length < 3) {
                continue;
            }
            int count;
            try {
                count = Integer.parseInt(parts[2]);
            } catch (NumberFormatException e) {
                continue;
            }
            if (count <= 0) {
                continue;
            }
            String pinyin = decode(parts[0]);
            String word = decode(parts[1]);
            if (pinyin.isEmpty() || word.isEmpty()) {
                continue;
            }
            byPinyin.computeIfAbsent(pinyin, k -> new ConcurrentHashMap<>())
                    .merge(word, count, Integer::sum);
            Integer merged = byPinyin.get(pinyin).get(word);
            Integer old = bestCount.get(word);
            if (old == null || merged > old) {
                bestCount.put(word, merged);
            }
        }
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
}
