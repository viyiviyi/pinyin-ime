package com.dsh.pinyin.engine;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 英文候选词表。
 *
 * 打长句的时候中英混排是常态（「我用python写的」），所以英文词要能像中文词一样
 * 出现在候选栏里。这一路**不参与拼音解码** —— 它就是在用户敲进来的字母串里
 * 找"以它开头的英文词"，拼音那套音节切分对 `python` 这种串本来也无能为力
 * （`py` 根本不是普通话音节）。
 *
 * 表里有两批词，来源不同、维护方式也不同：
 *
 *   · 英文高频词 —— google-10000-english，按频次排序，一万个
 *   · 网络简称 —— **人工维护**的一小批：dsh、yyds、xswl 这些公开词表里
 *     根本没有，但中文互联网上天天见。它们和英文词放在同一张表里，
 *     频率给一个较高的固定值，好让它们在候选里靠前
 *
 * 词表按**字母序**存成一个数组，查前缀用二分查找。不用"前缀 → 词表"的哈希表：
 * 一万个词平均八个字母，每个词的所有前缀铺开就是八万条，而二分一次只要
 * 十四次比较。
 */
public final class EnglishDictionary {

    /** 一个英文候选词。 */
    public static final class Entry {
        public final String word;
        public final int freq;

        Entry(String word, int freq) {
            this.word = word;
            this.freq = freq;
        }

        @Override
        public String toString() {
            return word + "(" + freq + ")";
        }
    }

    /**
     * 一次最多收集多少个匹配。
     *
     * 打一个 `p` 开头能匹配一千多个词，全收下来排序是白花钱 —— 真正会被选中的
     * 只可能是最常用的那几十个。
     */
    private static final int MATCH_LIMIT = 200;
    /** 最长接受几个字母。再长的串不像英文词，也挡一下病态的输入。 */
    private static final int MAX_WORD_LEN = 32;

    private final String[] words;
    private final int[] freqs;

    private EnglishDictionary(String[] words, int[] freqs) {
        this.words = words;
        this.freqs = freqs;
    }

    /** 从流里读一份词表。格式：每行 `词<TAB>频率`，`#` 开头是注释。 */
    public static EnglishDictionary load(InputStream in) throws IOException {
        List<String> list = new ArrayList<>();
        List<Integer> values = new ArrayList<>();
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8), 1 << 15);
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.isEmpty() || line.charAt(0) == '#') {
                continue;
            }
            int tab = line.indexOf('\t');
            if (tab <= 0) {
                continue;
            }
            String word = line.substring(0, tab).trim().toLowerCase();
            if (word.isEmpty() || word.length() > MAX_WORD_LEN) {
                continue;
            }
            int freq;
            try {
                freq = Integer.parseInt(line.substring(tab + 1).trim());
            } catch (NumberFormatException e) {
                continue;
            }
            list.add(word);
            values.add(Math.max(1, freq));
        }
        // 按字母序排，前缀查询靠它二分；同一个词出现两次取高的那个频率
        Integer[] order = new Integer[list.size()];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        Arrays.sort(order, (a, b) -> list.get(a).compareTo(list.get(b)));
        List<String> merged = new ArrayList<>(order.length);
        List<Integer> mergedFreq = new ArrayList<>(order.length);
        for (int index : order) {
            String word = list.get(index);
            int freq = values.get(index);
            int last = merged.size() - 1;
            if (last >= 0 && merged.get(last).equals(word)) {
                if (freq > mergedFreq.get(last)) {
                    mergedFreq.set(last, freq);
                }
                continue;
            }
            merged.add(word);
            mergedFreq.add(freq);
        }
        String[] wordArray = merged.toArray(new String[0]);
        int[] freqArray = new int[mergedFreq.size()];
        for (int i = 0; i < freqArray.length; i++) {
            freqArray[i] = mergedFreq.get(i);
        }
        return new EnglishDictionary(wordArray, freqArray);
    }

    public int size() {
        return words.length;
    }

    /** 表里有没有这个**完整**的词（用户打全了）。 */
    public boolean contains(String word) {
        return word != null && indexOf(word) >= 0;
    }

    /** 查一个完整的词；不在表里返回 null。 */
    public Entry entry(String word) {
        if (word == null) {
            return null;
        }
        int index = indexOf(word);
        return index < 0 ? null : new Entry(words[index], freqs[index]);
    }

    /** 一个英文词最长按多少字符去认。够覆盖 circumstance 这种长词。 */
    private static final int MAX_LOOKUP_LEN = 24;

    /**
     * 从 text 的 {@code pos} 处开始，能匹配上的**最长**英文词。
     *
     * 这是中英混排的入口。`matching` 回答的是"以这串开头的词有哪些"，
     * 用在整串输入上——用户敲 `woyongpythonxiechengxu` 时，它以 `woyong…`
     * 开头，一个英文词都匹配不到，于是句中的 `python` 永远认不出来。
     * 这里换个问法：**从第 pos 个字符起，能不能正好读出一个英文词**。
     */
    public Entry longestAt(String text, int pos) {
        if (text == null || pos < 0 || pos >= text.length()) {
            return null;
        }
        int max = Math.min(MAX_LOOKUP_LEN, text.length() - pos);
        for (int len = max; len >= 2; len--) {
            Entry hit = entry(text.substring(pos, pos + len));
            if (hit != null) {
                return hit;
            }
        }
        return null;
    }

    private int indexOf(String word) {
        int lo = 0;
        int hi = words.length - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int cmp = words[mid].compareTo(word);
            if (cmp == 0) {
                return mid;
            }
            if (cmp < 0) {
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return -1;
    }

    /**
     * 以这个前缀开头的英文词，按频率降序。
     *
     * 前缀**没有**按长短设门槛：打一个字母也照样给候选（`d` 底下就有 `dsh`），
     * 输入法不该要求用户必须先打够几个字母才肯说话。
     */
    public List<Entry> matching(String prefix, int limit) {
        if (prefix == null || prefix.isEmpty() || limit <= 0) {
            return Collections.emptyList();
        }
        String key = prefix.toLowerCase();
        int lo = lowerBound(key);
        List<Entry> out = new ArrayList<>();
        for (int i = lo; i < words.length && out.size() < MATCH_LIMIT; i++) {
            if (!words[i].startsWith(key)) {
                break;
            }
            out.add(new Entry(words[i], freqs[i]));
        }
        if (out.isEmpty()) {
            return out;
        }
        out.sort((a, b) -> {
            int byFreq = Integer.compare(b.freq, a.freq);
            // 频率一样时短的排前面：用户打 `ap` 时 `app` 比 `apple` 更像是想打的那个
            return byFreq != 0 ? byFreq : Integer.compare(a.word.length(), b.word.length());
        });
        return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
    }

    /** 第一个不小于 key 的下标。 */
    private int lowerBound(String key) {
        int lo = 0;
        int hi = words.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (words[mid].compareTo(key) < 0) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }
}
