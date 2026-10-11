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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 用户自己长出来的词条。
 *
 * 内置词库再全，也装不下「张三」「我们组的项目代号」这类东西。所以除了内置词库，
 * 还有这一本：当用户把几个词连着打出来、而它们连起来正好是词库里没有的一个词时
 * （比如先打「这个」再打「是」），就把「这个是」连同它的完整拼音一起记下来。
 * 记下来之后，它就和内置词条一样能被 zgs、zhegs、zhegeshi 这些写法命中。
 *
 * 词频给的是一个中等偏上的固定区间而不是真实次数，目的是：在它自己的拼音下
 * 能排到前面（那里通常没有竞争者），但不要去和内置的高频词抢别的位置。
 */
public final class UserDictionary {

    /** 最多记多少条，超了就淘汰最不常用的。 */
    private static final int MAX_WORDS = 5000;
    /** 用户词的基础词频。 */
    private static final int BASE_FREQ = 150;
    /** 每多打一次加多少。 */
    private static final int FREQ_STEP = 80;
    /** 计数封顶，避免反复打同一个词把它顶到不合理的高度。 */
    private static final int MAX_COUNT = 20;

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
     */
    private final Map<String, Map<String, Integer>> byPinyin = new ConcurrentHashMap<>();

    /**
     * 全部词的集合，只为了 O(1) 回答"这个词是不是用户造过的"。
     *
     * 这个查询在每一次算候选时都要对几百条候选各问一遍（用户词条有一笔很重的
     * 加成），逐条去遍历 byPinyin 是 O(词条数) —— 那是每次按键都要付的代价。
     */
    private final Set<String> words = ConcurrentHashMap.newKeySet();

    /**
     * 词 → 它在任何拼音下最高的那个次数。
     *
     * 解码器的成词加成按"这个词有多常用"给分，用户词条也要参与 —— 不然用户
     * 刚打完的短语，回头打首字母时在字格里拿不到任何加成，就还是出不来。
     * 同一个词可能挂在多个拼音下（多音字），取次数最高的那个。
     */
    private final Map<String, Integer> bestCount = new ConcurrentHashMap<>();

    /** 次数换算成参与排序的词频。 */
    public static int freqFor(int count) {
        return BASE_FREQ + FREQ_STEP * Math.min(Math.max(count, 1), MAX_COUNT);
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
        words.add(word);
        Integer old = bestCount.get(word);
        if (old == null || count > old) {
            bestCount.put(word, count);
        }
        if (totalWords() > MAX_WORDS) {
            trim();
        }
        return count;
    }

    private int totalWords() {
        int total = 0;
        for (Map<String, Integer> words : byPinyin.values()) {
            total += words.size();
        }
        return total;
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
        rebuildWordSet();
    }

    /** 淘汰之后重建"全部词"的索引。 */
    private void rebuildWordSet() {
        words.clear();
        bestCount.clear();
        for (Map<String, Integer> bucket : byPinyin.values()) {
            for (Map.Entry<String, Integer> entry : bucket.entrySet()) {
                words.add(entry.getKey());
                Integer old = bestCount.get(entry.getKey());
                if (old == null || entry.getValue() > old) {
                    bestCount.put(entry.getKey(), entry.getValue());
                }
            }
        }
    }

    /**
     * 用户造过的这个词该按多少词频参与排序；没造过返回 null。
     *
     * 返回的是次数换算出来的**等效词频**，和内置词库的词频放在同一个尺度上比 ——
     * 解码器的成词加成就是拿它去加分的。
     */
    public Integer freqOf(String word) {
        Integer count = word == null ? null : bestCount.get(word);
        return count == null ? null : freqFor(count);
    }

    /** 这个拼音下学到的词，按次数降序。 */
    public List<Entry> lookup(String pinyin) {
        Map<String, Integer> words = byPinyin.get(pinyin);
        if (words == null || words.isEmpty()) {
            return new ArrayList<>();
        }
        List<Entry> out = new ArrayList<>(words.size());
        for (Map.Entry<String, Integer> entry : words.entrySet()) {
            out.add(new Entry(pinyin, entry.getKey(), entry.getValue()));
        }
        out.sort((a, b) -> Integer.compare(b.count, a.count));
        return out;
    }

    public boolean contains(String pinyin, String word) {
        Map<String, Integer> words = byPinyin.get(pinyin);
        return words != null && words.containsKey(word);
    }

    /** 全部词条，按次数降序。 */
    public List<Entry> entries() {
        List<Entry> out = new ArrayList<>();
        for (Map.Entry<String, Map<String, Integer>> entry : byPinyin.entrySet()) {
            for (Map.Entry<String, Integer> word : entry.getValue().entrySet()) {
                out.add(new Entry(entry.getKey(), word.getKey(), word.getValue()));
            }
        }
        out.sort((a, b) -> Integer.compare(b.count, a.count));
        return out;
    }

    public int size() {
        return totalWords();
    }

    public boolean isEmpty() {
        return byPinyin.isEmpty();
    }

    /**
     * 删掉用户造过的这个词 —— 它在**所有拼音下**的记录都删。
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
        words.remove(word);
        bestCount.remove(word);
        return removed;
    }

    public void clear() {
        byPinyin.clear();
        words.clear();
        bestCount.clear();
    }

    /** 这个词是不是用户自己造过的（不关心它挂在哪个拼音下）。 */
    public boolean containsWord(String word) {
        return word != null && !word.isEmpty() && words.contains(word);
    }

    // ------------------------------------------------------------ 落盘 ----

    /** 文本格式，一行一条：拼音&lt;TAB&gt;词&lt;TAB&gt;次数。字段做 URL 编码。 */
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
            words.add(word);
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
