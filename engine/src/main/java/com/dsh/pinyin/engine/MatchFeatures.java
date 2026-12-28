package com.dsh.pinyin.engine;

/**
 * "用户敲的拼音和这个候选差多少"的那 8 个数。
 *
 * <p>这是打分器最核心的依据。旧版重排器（2026-11）输入里没有拼音，实测是负收益：
 * 完整输入时把首位准确率从 96.5% 压到 92.0%。模型看不到用户敲了什么，就只能
 * 按词频排，反而把词库 + 主模型 + 学习已经算好的首位压掉。
 *
 * <p>这 8 个数**不学**，直接算。它们是几何关系（同音、模糊音、编辑距离），
 * 算得比学得准，而且手机上几乎不花时间。
 *
 * <p>顺序必须和训练脚本 {@code match_features()} 完全一致。
 */
final class MatchFeatures {

    static final int DIM = 8;

    private MatchFeatures() {
    }

    /**
     * @param typed     用户敲的拼音串（可能带错），可空
     * @param wordPinyin 候选词自己的注音（带撇号），可空
     * @return 长度 {@link #DIM} 的特征
     */
    static float[] of(String typed, String wordPinyin) {
        float[] f = new float[DIM];
        if (typed == null || typed.isEmpty() || wordPinyin == null || wordPinyin.isEmpty()) {
            return f;
        }
        String[] typedSyl = split(typed);
        String[] wordSyl = split(wordPinyin);
        String t = typed.replace("'", "");
        String w = wordPinyin.replace("'", "");

        if (t.equals(w)) {
            f[0] = 1f;
        }
        if (fuzzyEquals(typedSyl, wordSyl)) {
            f[2] = 1f;
        }
        if (typedSyl.length == wordSyl.length && !t.equals(w)) {
            f[3] = 1f;
        }
        if (typedSyl.length != wordSyl.length) {
            f[4] = 1f;
        }
        // 全简拼：敲的每个字母都是候选拼音对应音节的首字母
        boolean allSingle = typedSyl.length > 0;
        for (String s : typedSyl) {
            if (s.length() != 1) {
                allSingle = false;
                break;
            }
        }
        if (allSingle) {
            StringBuilder initials = new StringBuilder();
            for (String s : wordSyl) {
                if (!s.isEmpty()) {
                    initials.append(s.charAt(0));
                }
            }
            if (initials.toString().startsWith(t)) {
                f[5] = 1f;
            }
        }
        int dist = levenshtein(t, w);
        f[6] = 1f - dist / (float) Math.max(1, Math.max(t.length(), w.length()));
        return f;
    }

    private static String[] split(String pinyin) {
        if (pinyin.isEmpty()) {
            return new String[0];
        }
        return pinyin.split("'");
    }

    /**
     * 模糊音等价：zh/z、ch/c、sh/s、n/l、前后鼻音。
     *
     * <p>这几种是方言口音里最常见的混淆，等价判断要在这儿就做掉，
     * 不要指望模型从数据里学 —— 十个字的差别模型看不出来。
     */
    private static boolean fuzzyEquals(String[] a, String[] b) {
        if (a.length != b.length) {
            return false;
        }
        for (int i = 0; i < a.length; i++) {
            if (!key(a[i]).equals(key(b[i]))) {
                return false;
            }
        }
        return true;
    }

    static String key(String syllable) {
        String k = syllable;
        k = k.replace("zh", "z").replace("ch", "c").replace("sh", "s");
        k = k.replace("l", "n");
        k = k.replace("ang", "an").replace("eng", "en").replace("ing", "in");
        return k;
    }

    static int levenshtein(String a, String b) {
        if (a.equals(b)) {
            return 0;
        }
        if (a.isEmpty()) {
            return b.length();
        }
        if (b.isEmpty()) {
            return a.length();
        }
        int[] prev = new int[b.length() + 1];
        int[] cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            prev[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(prev[j] + 1, cur[j - 1] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev;
            prev = cur;
            cur = tmp;
        }
        return prev[b.length()];
    }
}
