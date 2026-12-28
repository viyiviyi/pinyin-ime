package com.dsh.pinyin.engine;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 错误拼音索引：把"打错了的输入"直接查回词，**查表代替搜索**。
 *
 * <p>解决的问题：用户只打首字母时（{@code yg} 想要「一个」），把 y 敲成 u
 * 得到 {@code ug}。原来的匹配是逐个首字母严格比对，错一个就彻底找不到 ——
 * 实测召回 0/300，简拼这一路等于完全没有纠错。
 *
 * <p>为什么用索引而不是让模型学：查询是 O(1) 哈希查表，没有任何矩阵运算；
 * 68.7 万个键压完十几 MB，和打分器模型（3.3MB）一个量级。用户的原话就是这个
 * 意思 —— "比一个模型的参数数据量更少、计算量也更少"。
 *
 * <p><b>只收两种变体</b>（用户圈定的范围）：
 * <ol>
 *   <li>全打首字母错一个键 —— {@code yg → ug}；</li>
 *   <li>两字母音节内错一个键 —— {@code bi'ru → mi'ru}。</li>
 * </ol>
 * 不收多打（人不会多打）、不收少打（模糊查找已经在做）、不收三字母以上音节的
 * 替换（仍走原来的容错切分）、不收平翘舌与前后鼻音（已有单独的模糊音纠错）。
 *
 * <p>文件格式见 {@code tools/dict/build_typo_index.py} 的文件头。
 */
public final class TypoIndex {

    private static final byte[] MAGIC = {'T', 'Y', 'P', '1'};
    private static final int VERSION = 1;

    /** 错误串 → 词下标数组。 */
    private final Map<String, int[]> index;
    /** 下标 → 词。就是词库的顺序（按词频降序）。 */
    private final List<String> words;
    /** 下标 → 拼音，查询时给候选带上注音。 */
    private final List<String> pinyins;

    private TypoIndex(Map<String, int[]> index, List<String> words, List<String> pinyins) {
        this.index = index;
        this.words = words;
        this.pinyins = pinyins;
    }

    /**
     * 从文件读一份索引。
     *
     * @param dict 词库，用来把下标还原成词和注音
     */
    public static TypoIndex load(InputStream raw, PinyinDict dict) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(raw, 1 << 16));
        byte[] magic = new byte[4];
        in.readFully(magic);
        for (int i = 0; i < 4; i++) {
            if (magic[i] != MAGIC[i]) {
                throw new IOException("不是错误拼音索引文件（期望 TYP1）");
            }
        }
        int version = in.readShort();
        if (version != VERSION) {
            throw new IOException("索引版本不支持：" + version);
        }
        int keys = in.readInt();
        int wordCount = in.readInt();

        // 建下标 → 词/注音。文件里的下标是"按词频降序"的位置，
        // 这里要用同样的顺序重建一份，否则还原出来的词全错位。
        List<PinyinDict.Entry> sorted = new ArrayList<>(dict.entries());
        sorted.sort((a, b) -> Integer.compare(b.freq, a.freq));
        List<String> wordList = new ArrayList<>(wordCount);
        List<String> pyList = new ArrayList<>(wordCount);
        for (int i = 0; i < wordCount && i < sorted.size(); i++) {
            wordList.add(sorted.get(i).word);
            pyList.add(sorted.get(i).pinyin);
        }

        Map<String, int[]> map = new HashMap<>(keys * 2);
        byte[] buf = new byte[256];
        int[] wordMap = new int[wordCount];
        for (int i = 0; i < wordCount; i++) {
            wordMap[i] = in.readInt();
        }
        for (int k = 0; k < keys; k++) {
            int len = in.readUnsignedByte();
            in.readFully(buf, 0, len);
            String key = new String(buf, 0, len, java.nio.charset.StandardCharsets.US_ASCII);
            int n = in.readInt();
            int[] members = new int[n];
            for (int i = 0; i < n; i++) {
                members[i] = in.readInt();
            }
            map.put(key, members);
        }
        return new TypoIndex(map, wordList, pyList);
    }

    /** 索引里有多少个键（测试和诊断用）。 */
    public int keyCount() {
        return index.size();
    }

    /**
     * 查这个（可能打错的）输入对应的词。
     *
     * @param input 用户敲的字母串，会去掉撇号
     * @return 命中的词，按索引里存的顺序（也就是词频降序）；没命中返回空表
     */
    public List<String> lookup(String input) {
        if (input == null || input.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        String key = input.replace("'", "");
        // 先按原样查；再试带撇号的写法（两字母音节那条按音节存过一份）
        int[] hit = index.get(key);
        if (hit == null) {
            hit = index.get(input);
        }
        if (hit == null) {
            return java.util.Collections.emptyList();
        }
        List<String> out = new ArrayList<>(hit.length);
        for (int idx : hit) {
            if (idx >= 0 && idx < words.size()) {
                out.add(words.get(idx));
            }
        }
        return out;
    }

    /** 查命中的词各自的注音，和 {@link #lookup} 一一对应。 */
    public List<String> lookupPinyin(String input) {
        String key = input == null ? "" : input.replace("'", "");
        int[] hit = index.get(key);
        if (hit == null && input != null) {
            hit = index.get(input);
        }
        if (hit == null) {
            return java.util.Collections.emptyList();
        }
        List<String> out = new ArrayList<>(hit.length);
        for (int idx : hit) {
            out.add(idx >= 0 && idx < pinyins.size() ? pinyins.get(idx) : "");
        }
        return out;
    }
}
