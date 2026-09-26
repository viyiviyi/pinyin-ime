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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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

    /** 拼音 → 词 → 次数。 */
    private final Map<String, Map<String, Integer>> byPinyin = new HashMap<>();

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
        Map<String, Integer> words = byPinyin.computeIfAbsent(pinyin, k -> new HashMap<>());
        int count = words.merge(word, 1, Integer::sum);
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

    public void clear() {
        byPinyin.clear();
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
            byPinyin.computeIfAbsent(pinyin, k -> new HashMap<>()).merge(word, count, Integer::sum);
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
