package com.dsh.pinyin.engine;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模型用的字表：把汉字映射成 0 开始的下标。
 *
 * 字表是从内置词库里按字频取前 N 个**单字**。最后一个槽位固定留给"表里没有的
 * 字"，所以任何词都能被表示成字下标序列 —— 哪怕它含有生僻字，或者整个词都是
 * 用户自己造的。这是"新词也能被模型打分"的前提。
 *
 * 构建规则必须是确定性的：先按词频降序，词频相同按字典序，否则同一个词库在
 * 不同设备上会得到不同的下标，模型权重就对不上了。
 */
public final class Vocabulary {

    private final List<String> chars;
    private final Map<String, Integer> ids;

    private Vocabulary(List<String> chars) {
        this.chars = Collections.unmodifiableList(chars);
        this.ids = new HashMap<>(chars.size() * 2);
        for (int i = 0; i < chars.size(); i++) {
            ids.put(chars.get(i), i);
        }
    }

    /**
     * 从词库里挑出前 size-1 个高频**单字**建表，最后一个槽位留给未知字。
     *
     * 同一个字可能有多条（多音字），词频取其中最高的那条。
     */
    public static Vocabulary build(PinyinDict dict, int size) {
        Map<String, Integer> best = new LinkedHashMap<>();
        for (PinyinDict.Entry entry : dict.entries()) {
            if (entry.word.length() != 1) {
                continue;
            }
            Integer old = best.get(entry.word);
            if (old == null || entry.freq > old) {
                best.put(entry.word, entry.freq);
            }
        }

        List<Map.Entry<String, Integer>> ranked = new ArrayList<>(best.entrySet());
        ranked.sort((a, b) -> {
            int byFreq = Integer.compare(b.getValue(), a.getValue());
            return byFreq != 0 ? byFreq : a.getKey().compareTo(b.getKey());
        });

        int keep = Math.max(1, size - 1);
        List<String> top = new ArrayList<>(keep);
        for (Map.Entry<String, Integer> entry : ranked) {
            if (top.size() >= keep) {
                break;
            }
            top.add(entry.getKey());
        }
        return new Vocabulary(top);
    }

    /** 从一串字直接建表（主要给测试用）。 */
    public static Vocabulary of(List<String> chars) {
        return new Vocabulary(new ArrayList<>(chars));
    }

    /** 含未知字槽位在内的字表大小，也就是模型输出层的行数。 */
    public int size() {
        return chars.size() + 1;
    }

    /** 未知字的槽位下标。 */
    public int unknownId() {
        return chars.size();
    }

    /** 查下标；字不在表里就落到未知槽位。 */
    public int idOf(String ch) {
        Integer id = ids.get(ch);
        return id == null ? chars.size() : id;
    }

    /** 下标对应的字；未知槽位或越界返回 null。 */
    public String charOf(int id) {
        return id >= 0 && id < chars.size() ? chars.get(id) : null;
    }

    public List<String> chars() {
        return chars;
    }

    /**
     * 把一个词拆成字下标序列。
     *
     * 表里没有的字落到未知槽位 —— 这正是"新词也能打分"的关键：不管这个词多
     * 陌生，只要它是汉字组成的，就一定能转成下标序列，模型也就一定能给它算分。
     */
    public int[] charsOf(String word) {
        if (word == null || word.isEmpty()) {
            return new int[0];
        }
        int[] out = new int[word.length()];
        for (int i = 0; i < word.length(); i++) {
            out[i] = idOf(String.valueOf(word.charAt(i)));
        }
        return out;
    }

    /** 词里的字是不是全都在表里（不在的话模型只能靠未知槽位猜）。 */
    public boolean covers(String word) {
        if (word == null || word.isEmpty()) {
            return false;
        }
        for (int i = 0; i < word.length(); i++) {
            if (!ids.containsKey(String.valueOf(word.charAt(i)))) {
                return false;
            }
        }
        return true;
    }
}
