package com.dsh.pinyin.engine;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 拼音切分器：把用户连续敲出来的字母串切成若干个合法音节。
 *
 * 一次输入往往有多种切法，例如 "xian" 既可以是「xian（先／现／县）」，
 * 也可以是「xi + an（西安）」。所以这里不做"选一个最好的"这种一锤定音的事，
 * 而是把所有合法切法都交给上层，由词典和语言模型来打分决定谁排前面。
 *
 * 约定：
 *   - 结果按「音节数从少到多」再按「最长匹配优先」的顺序给出，
 *     一般前若干条就够用，调用方用 maxPaths 控制上限。
 *   - 撇号 ' 是硬分隔符，"xi'an" 只会在 xi 与 an 之间断开。
 *   - 模糊音（zh↔z、ch↔c、sh↔s、ang↔an、eng↔en、ing↔in）可选开启。
 */
public final class PinyinSegmenter {

    /** 最长的音节是 zhuang / chuang，6 个字母。 */
    private static final int MAX_SYLLABLE_LEN = 6;

    /** 单次输入的长度上限，纯粹是防御性的，正常人不会敲这么多字母。 */
    private static final int MAX_INPUT_LEN = 128;

    /** 默认最多返回多少种切法。 */
    public static final int DEFAULT_MAX_PATHS = 32;

    /** 归一化键 → 该等价类下的全部合法音节（已排序）。 */
    private static final Map<String, List<String>> FUZZY_INDEX;

    static {
        Map<String, List<String>> index = new HashMap<>();
        for (String syllable : PinyinSyllables.ALL) {
            index.computeIfAbsent(PinyinSyllables.fuzzyKey(syllable), key -> new ArrayList<>())
                    .add(syllable);
        }
        for (List<String> group : index.values()) {
            Collections.sort(group);
        }
        FUZZY_INDEX = index;
    }

    private final boolean fuzzy;

    /** 精确拼音切分。 */
    public PinyinSegmenter() {
        this(false);
    }

    /**
     * @param fuzzy 是否开启模糊音。开启后 "zong" 也会匹配到 zhong 等音节，
     *              代价是候选变多、排序压力变大。
     */
    public PinyinSegmenter(boolean fuzzy) {
        this.fuzzy = fuzzy;
    }

    public boolean isFuzzy() {
        return fuzzy;
    }

    /** 用默认上限切分。 */
    public List<List<String>> segment(String input) {
        return segment(input, DEFAULT_MAX_PATHS);
    }

    /**
     * 切分输入串。
     *
     * @return 每一种切法是一个音节列表；没有合法切法时返回空列表。
     */
    public List<List<String>> segment(String input, int maxPaths) {
        if (input == null || maxPaths <= 0) {
            return Collections.emptyList();
        }
        String lowered = input.toLowerCase(Locale.ROOT).replace(" ", "");
        if (lowered.isEmpty() || lowered.length() > MAX_INPUT_LEN) {
            return Collections.emptyList();
        }

        // 撇号分段：每段必须各自能切分，段与段之间做笛卡尔积。
        List<List<List<String>>> perChunk = new ArrayList<>();
        for (String chunk : lowered.split("'", -1)) {
            if (chunk.isEmpty()) {
                continue; // 连续的 ' 或者首尾的 '，忽略
            }
            List<List<String>> ways = segmentChunk(chunk, maxPaths);
            if (ways.isEmpty()) {
                return Collections.emptyList();
            }
            perChunk.add(ways);
        }
        if (perChunk.isEmpty()) {
            return Collections.emptyList();
        }

        List<List<String>> result = new ArrayList<>();
        combine(perChunk, 0, new ArrayList<>(), result, maxPaths);
        return result;
    }

    /** 把一段（不含撇号的）字母串切成音节的组合。 */
    private List<List<String>> segmentChunk(String chunk, int maxPaths) {
        int n = chunk.length();
        // reach[i]：从下标 i 起到结尾能否切完。先自右向左算一遍，
        // 没有这个剪枝，DFS 遇到 "aaaaaaaa" 这类输入会直接爆掉。
        boolean[] reach = new boolean[n + 1];
        reach[n] = true;
        for (int i = n - 1; i >= 0; i--) {
            for (int j = Math.min(n, i + MAX_SYLLABLE_LEN); j > i; j--) {
                if (reach[j] && !candidates(chunk.substring(i, j)).isEmpty()) {
                    reach[i] = true;
                    break;
                }
            }
        }
        if (!reach[0]) {
            return Collections.emptyList();
        }
        List<List<String>> out = new ArrayList<>();
        dfs(chunk, 0, reach, new ArrayDeque<>(), out, maxPaths);
        return out;
    }

    private void dfs(String s, int from, boolean[] reach, Deque<String> acc,
                     List<List<String>> out, int maxPaths) {
        if (out.size() >= maxPaths) {
            return;
        }
        int n = s.length();
        if (from == n) {
            out.add(new ArrayList<>(acc));
            return;
        }
        if (!reach[from]) {
            return;
        }
        // 从长到短：长音节（也就是更长的词）先出现
        for (int j = Math.min(n, from + MAX_SYLLABLE_LEN); j > from; j--) {
            if (!reach[j]) {
                continue;
            }
            for (String syllable : candidates(s.substring(from, j))) {
                acc.addLast(syllable);
                dfs(s, j, reach, acc, out, maxPaths);
                acc.removeLast();
                if (out.size() >= maxPaths) {
                    return;
                }
            }
        }
    }

    /** 段与段的笛卡尔积。 */
    private void combine(List<List<List<String>>> perChunk, int index, List<String> acc,
                         List<List<String>> out, int maxPaths) {
        if (out.size() >= maxPaths) {
            return;
        }
        if (index == perChunk.size()) {
            out.add(new ArrayList<>(acc));
            return;
        }
        for (List<String> way : perChunk.get(index)) {
            acc.addAll(way);
            combine(perChunk, index + 1, acc, out, maxPaths);
            for (int k = 0; k < way.size(); k++) {
                acc.remove(acc.size() - 1);
            }
            if (out.size() >= maxPaths) {
                return;
            }
        }
    }

    /**
     * 一个字母片段可能对应的全部音节。
     *
     * 精确模式下最多一个；模糊模式下是整组等价音节，并且把"写法完全一致"
     * 的那个排在第一个 —— 用户老老实实敲对了拼音时，它应该先被看到。
     */
    private List<String> candidates(String piece) {
        String canonical = PinyinSyllables.canonicalize(piece);
        if (canonical == null) {
            return Collections.emptyList();
        }
        if (!fuzzy) {
            return Collections.singletonList(canonical);
        }
        List<String> group = FUZZY_INDEX.get(PinyinSyllables.fuzzyKey(canonical));
        if (group == null || group.size() <= 1) {
            return Collections.singletonList(canonical);
        }
        List<String> ordered = new ArrayList<>(group.size());
        ordered.add(canonical);
        for (String syllable : group) {
            if (!syllable.equals(canonical)) {
                ordered.add(syllable);
            }
        }
        return ordered;
    }

    /**
     * 取输入串的声母串，用于简拼（"nh" → "nh"，"nihao" → "nh"）。
     * 切不出合法音节时返回空串。
     */
    public String initialsOf(String input) {
        List<List<String>> ways = segment(input, 1);
        if (ways.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String syllable : ways.get(0)) {
            sb.append(PinyinSyllables.initialOf(syllable));
        }
        return sb.toString();
    }
}
