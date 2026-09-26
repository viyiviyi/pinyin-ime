package com.dsh.pinyin.engine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * 内置词库。
 *
 * 词库由 tools/dict/build_assets.py 离线生成（Unihan 注音 + 语料统计），
 * 打包在 assets/pinyin.dict 里。单字和词放在同一张表 —— 单字就是长度为 1 的词，
 * 没有必要为它单独开一套索引。
 *
 * 查词有三条路：
 *   1. {@link #exact}    整串拼音精确命中（"ni'hao" → 你好）
 *   2. {@link #prefix}   拼音前缀命中（"ni'hao" → 你好吗）
 *   3. {@link #initials} 首字母缩写命中（"nh" → 你好）
 */
public final class PinyinDict {

    private static final byte[] MAGIC = {'P', 'Y', 'D', '1'};
    private static final int SUPPORTED_VERSION = 1;

    /** 词库里的一个条目。 */
    public static final class Entry {
        /** 拼音，音节之间用撇号分隔，例如 "ni'hao"。 */
        public final String pinyin;
        /** 汉字，例如 "你好"。 */
        public final String word;
        /** 语料里的出现次数。 */
        public final int freq;
        /** 首字母缩写，例如 "nh"。加载时算好，查询时不用再算。 */
        public final String initials;

        Entry(String pinyin, String word, int freq) {
            this.pinyin = pinyin;
            this.word = word;
            this.freq = freq;
            this.initials = initialsOf(pinyin);
        }

        /** 是不是单字。 */
        public boolean isChar() {
            return word.length() == 1;
        }

        @Override
        public String toString() {
            return word + "(" + pinyin + "," + freq + ")";
        }
    }

    private static final Comparator<Entry> BY_FREQ_DESC =
            (a, b) -> Integer.compare(b.freq, a.freq);

    private final List<Entry> entries;
    private final Map<String, List<Entry>> byPinyin = new HashMap<>();
    private final Map<String, List<Entry>> byInitials = new HashMap<>();
    private final NavigableMap<String, List<Entry>> prefixIndex = new TreeMap<>();
    /** 单字 → 它最常用的那个读音。造新词条时要靠它把汉字翻译回规范拼音。 */
    private final Map<String, String> charPinyin = new HashMap<>();
    private final Map<String, Integer> charPinyinFreq = new HashMap<>();

    private PinyinDict(List<Entry> entries) {
        this.entries = Collections.unmodifiableList(entries);
        for (Entry entry : entries) {
            byPinyin.computeIfAbsent(entry.pinyin, k -> new ArrayList<>()).add(entry);
            if (!entry.initials.isEmpty()) {
                byInitials.computeIfAbsent(entry.initials, k -> new ArrayList<>()).add(entry);
            }
            if (entry.word.length() == 1) {
                Integer best = charPinyinFreq.get(entry.word);
                if (best == null || entry.freq > best) {
                    charPinyin.put(entry.word, entry.pinyin);
                    charPinyinFreq.put(entry.word, entry.freq);
                }
            }
        }
        // 每个键下面按词频降序，查询时可以直接用
        for (List<Entry> list : byPinyin.values()) {
            list.sort(BY_FREQ_DESC);
        }
        for (List<Entry> list : byInitials.values()) {
            list.sort(BY_FREQ_DESC);
        }
        prefixIndex.putAll(byPinyin);
    }

    /** 取拼音串的首字母缩写："ni'hao" → "nh"。 */
    static String initialsOf(String pinyin) {
        StringBuilder sb = new StringBuilder();
        boolean atStart = true;
        for (int i = 0; i < pinyin.length(); i++) {
            char c = pinyin.charAt(i);
            if (c == '\'') {
                atStart = true;
            } else if (atStart) {
                sb.append(c);
                atStart = false;
            }
        }
        return sb.toString();
    }

    /** 从流里读一份词库。流不会被关闭，由调用方负责。 */
    public static PinyinDict load(InputStream in) throws IOException {
        byte[] data = readAll(in);
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        if (data.length < 10) {
            throw new IOException("词库文件太小，不像是有效文件");
        }
        for (byte b : MAGIC) {
            if (buf.get() != b) {
                throw new IOException("词库文件标识不符，期望 PYD1");
            }
        }
        int version = buf.getShort() & 0xFFFF;
        if (version != SUPPORTED_VERSION) {
            throw new IOException("词库版本不支持：" + version);
        }
        int count = buf.getInt();
        if (count < 0 || count > 4_000_000) {
            throw new IOException("词库条目数异常：" + count);
        }

        List<Entry> list = new ArrayList<>(count);
        byte[] pinyinBuf = new byte[256];
        byte[] hanziBuf = new byte[64];
        for (int i = 0; i < count; i++) {
            int pinyinLen = buf.getShort() & 0xFFFF;
            if (pinyinLen <= 0 || pinyinLen > pinyinBuf.length) {
                throw new IOException("第 " + i + " 条拼音长度异常：" + pinyinLen);
            }
            buf.get(pinyinBuf, 0, pinyinLen);
            String pinyin = new String(pinyinBuf, 0, pinyinLen, StandardCharsets.US_ASCII);

            int hanziLen = buf.get() & 0xFF;
            if (hanziLen <= 0 || hanziLen > hanziBuf.length) {
                throw new IOException("第 " + i + " 条汉字长度异常：" + hanziLen);
            }
            buf.get(hanziBuf, 0, hanziLen);
            String hanzi = new String(hanziBuf, 0, hanziLen, StandardCharsets.UTF_8);

            int freq = buf.getInt();
            list.add(new Entry(pinyin, hanzi, freq < 0 ? 0 : freq));
        }
        return new PinyinDict(list);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 20);
        byte[] chunk = new byte[64 * 1024];
        int n;
        while ((n = in.read(chunk)) > 0) {
            out.write(chunk, 0, n);
        }
        return out.toByteArray();
    }

    /** 词条总数。 */
    public int size() {
        return entries.size();
    }

    /** 全部词条（只读）。 */
    public List<Entry> entries() {
        return entries;
    }

    /**
     * 单字最常用的读音；字不在词库里（生僻字、标点、字母）返回 null。
     * 自动造词条时要靠它把"这个是"翻译成 zhe'ge'shi。
     */
    public String charPinyin(String hanzi) {
        return charPinyin.get(hanzi);
    }

    /** 词库里是否已经有这一条（拼音与汉字都对得上）。 */
    public boolean hasExact(String pinyinKey, String word) {
        List<Entry> list = byPinyin.get(pinyinKey);
        if (list == null) {
            return false;
        }
        for (Entry entry : list) {
            if (entry.word.equals(word)) {
                return true;
            }
        }
        return false;
    }

    /** 整串拼音精确命中，结果按词频降序。 */
    public List<Entry> exact(String pinyinKey) {
        List<Entry> list = byPinyin.get(pinyinKey);
        return list == null ? Collections.emptyList() : list;
    }

    /**
     * 拼音前缀命中："ni'hao" 能查到 "ni'hao'ma"。
     * 前缀匹配按音节边界对齐，不会出现 "ni'hao" 命中 "ni'hao'xiao" 之外
     * 那种跨音节的脏匹配。
     */
    public List<Entry> prefix(String pinyinKey) {
        if (pinyinKey.isEmpty()) {
            return Collections.emptyList();
        }
        String from = pinyinKey + "'";
        String to = from + '\uffff';
        List<Entry> out = new ArrayList<>();
        for (List<Entry> list : prefixIndex.subMap(from, to).values()) {
            out.addAll(list);
        }
        out.sort(BY_FREQ_DESC);
        return out;
    }

    /** 首字母缩写命中："nh" → 你好。要求整个缩写完整匹配。 */
    public List<Entry> initials(String initials) {
        List<Entry> list = byInitials.get(initials);
        return list == null ? Collections.emptyList() : list;
    }

    /**
     * 输入还没打完时的兜底：拿输入串所有"能凑成完整音节的前缀"去查更长的词。
     *
     * 例如 "niha"：它本身不是完整拼音，但它有个前缀 "ni" 是，
     * 于是把 "ni'" 开头的词全捞出来（ni'hao、ni'he…），用户就能看到「你好」
     * 并在上面直接选，不用把剩下的字母补完。
     *
     * 注意不能简单地按 "niha" 做字符串前缀匹配：词典里的键是带撇号的
     * "ni'hao"，而撇号（0x27）比字母小，区间会整个错位。
     */
    public List<Entry> partial(String input) {
        if (input == null || input.isEmpty()) {
            return Collections.emptyList();
        }
        Map<String, Entry> deduped = new LinkedHashMap<>();
        int maxPrefix = Math.min(input.length(), 6);
        for (int i = 1; i <= maxPrefix; i++) {
            String prefix = input.substring(0, i);
            if (!PinyinSyllables.isValid(prefix)) {
                continue;
            }
            String from = prefix + "'";
            String to = from + '\uffff';
            for (List<Entry> list : prefixIndex.subMap(from, to).values()) {
                for (Entry entry : list) {
                    deduped.putIfAbsent(entry.word, entry);
                }
            }
        }
        List<Entry> out = new ArrayList<>(deduped.values());
        out.sort(BY_FREQ_DESC);
        return out;
    }
}
