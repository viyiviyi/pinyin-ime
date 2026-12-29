package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import static org.junit.Assert.assertEquals;


import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 打错一个字母时，引擎还给不给得出正确的词？
 *
 * <p>（名字不带 Probe：那是构建里默认排除的测量类，这条要跟着常规测试一起跑。）
 *
 * <p>用户反馈"纠错能力还差了一些"。纠错其实是两段：
 * <ol>
 *   <li><b>算法</b>先把错误输入变成候选 —— 这一步不灵，模型再强也没用；</li>
 *   <li>模型再在这些候选里挑。</li>
 * </ol>
 * 这条测试只管第一段：给常用词注入一处手误，看正确词还在不在候选里、
 * 排第几。**不在候选里的话，后面怎么排序都是白搭。**
 *
 * <p>走的是 {@link ImeEngine#candidates} 这条真实路径，不是自己再写一套
 * 匹配规则 —— 那样测的是测试代码，不是产品。
 */
public class TypoRecallCheckTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";

    /** QWERTY 键盘上每个字母的邻居。 */
    private static final java.util.Map<String, String> NEIGHBORS = new java.util.HashMap<>();
    static {
        String[] rows = {
            "q:wa", "w:qes", "e:wrd", "r:etf", "t:ryg", "y:tuh", "u:yij",
            "i:uok", "o:ipl", "p:ol",
            "a:qsz", "s:awedxz", "d:sefrxc", "f:drgtcv", "g:fthvb",
            "h:gybjn", "j:hunkm", "k:jiml", "l:kop",
            "z:asx", "x:zsdc", "c:xf dv".replace(" ", ""), "v:cfgb",
            "b:vghn", "n:bhjm", "m:njk",
        };
        for (String r : rows) {
            String[] kv = r.split(":");
            NEIGHBORS.put(kv[0], kv[1]);
        }
    }

    @Test
    public void 打错一个字母还能不能出正确的词() throws Exception {
        File dictFile = new File(DICT);
        Assume.assumeTrue(dictFile.exists());

        PinyinDict dict;
        try (FileInputStream in = new FileInputStream(DICT)) {
            dict = PinyinDict.load(in);
        }
        // 模型用随机初始化：这里只测"算法能不能把词捞出来"，
        // 不关心它排得好不好
        Vocabulary vocab = Vocabulary.build(dict);
        ImeEngine engine = new ImeEngine(dict, vocab, new NeuralRanker(vocab.size(), 11L),
                new AppSlots(), new LearningStore(), false);
        // 挂上错误拼音索引（有就用）。索引是不可变的，多个引擎共用一份。
        java.io.File idxFile = new java.io.File("../app/src/main/assets/typo-index.bin");
        TypoIndex typoIdx = null;
        if (idxFile.exists()) {
            try (FileInputStream in = new FileInputStream(idxFile)) {
                typoIdx = TypoIndex.load(in, dict);
                engine.attachTypoIndex(typoIdx);
                System.out.println("（已挂错误拼音索引，" + typoIdx.keyCount() + " 个键）\n");
            }
        }

        List<PinyinDict.Entry> samples = new ArrayList<>();
        for (PinyinDict.Entry e : dict.entries()) {
            if (e.word.length() == 2 && e.pinyin.contains("'") && e.freq > 0
                    && samples.size() < 300) {
                samples.add(e);
            }
        }
        Assume.assumeTrue("词库里没有可用样本", samples.size() >= 50);

        // 先单独验一个最明确的案例：yg（一个）错成 yf
        {
            List<ImeEngine.Candidate> probe = engine.candidates("yf", 50);
            StringBuilder pb = new StringBuilder("单例 yf 前12: ");
            for (int i = 0; i < Math.min(12, probe.size()); i++) pb.append(probe.get(i).word).append(" ");
            System.out.println(pb);
        }

        String[] names = {"少打一个", "多打一个", "敲错相邻键", "一个都没错",
                          "全简拼全对", "简拼错一个字", "简拼多打一个"};
        StringBuilder report = new StringBuilder();
        report.append("打错一个字母后，正确词还在不在候选里（样本 ").append(samples.size()).append(" 个）\n\n");
        report.append(String.format("%-12s %8s %8s %8s%n", "形态", "不在候选", "在前10", "首位"));

        for (int kind = 0; kind < 7; kind++) {
            int miss = 0, top10 = 0, top1 = 0, total = 0;
            for (PinyinDict.Entry e : samples) {
                String input;
                if (kind == 3) {
                    input = e.pinyin.replace("'", "");
                } else if (kind == 4) {
                    input = initialsOf(e.pinyin);
                } else if (kind == 5) {
                    input = breakInitial(initialsOf(e.pinyin), e.pinyin);
                } else if (kind == 6) {
                    // 简拼多打一个字母
                    String ini = initialsOf(e.pinyin);
                    input = ini.isEmpty() ? ini : ini + ini.charAt(ini.length() - 1);
                } else {
                    input = breakOne(e.pinyin, kind).replace("'", "");
                }
                List<ImeEngine.Candidate> list = engine.candidates(input, 50);
                int rank = -1;
                for (int i = 0; i < list.size(); i++) {
                    if (list.get(i).word.equals(e.word)) {
                        rank = i;
                        break;
                    }
                }
                total++;
                if (rank < 0) {
                    miss++;
                    if (kind == 5 && miss <= 8) {
                        System.out.println("  找不到: " + e.word + " 正确拼音 " + e.pinyin
                                + "  简拼 " + initialsOf(e.pinyin) + "  敲成 " + input
                                + "  索引直查命中 " + (typoIdx == null ? -1 : typoIdx.lookup(input).size())
                                + "  含该词 " + (typoIdx != null && typoIdx.lookup(input).contains(e.word)));
                    }
                } else {
                    if (rank < 10) {
                        top10++;
                    }
                    if (rank == 0) {
                        top1++;
                    }
                }
            }
            report.append(String.format("%-12s %6d/%d %6d/%d %6d/%d%n",
                    names[kind], miss, total, top10, total, top1, total));
        }
        System.out.println(report);
    }

    /** 取全拼的首字母串：ni'hao → nh。 */
    private static String initialsOf(String pinyin) {
        StringBuilder b = new StringBuilder();
        for (String syl : pinyin.split("'")) {
            if (!syl.isEmpty()) {
                b.append(syl.charAt(0));
            }
        }
        return b.toString();
    }

    /**
     * 把简拼里的一个字母换成键盘邻居，模拟"打首字母时也敲错了"。
     *
     * <p>这是用户直接问的场景：只打首字母时还纠不纠得了错。
     */
    private static String breakInitial(String initials, String pinyin) {
        if (initials.length() < 2) {
            return initials;
        }
        int pos = initials.length() - 1;      // 改最后一个，更像打完才手滑
        String nb = NEIGHBORS.get(String.valueOf(initials.charAt(pos)));
        if (nb == null || nb.isEmpty()) {
            return initials;
        }
        return initials.substring(0, pos) + nb.charAt(0);
    }

    /** 把拼音弄错一个字母。kind: 0 删一个、1 加一个、2 换相邻键。 */
    private static String breakOne(String pinyin, int kind) {
        String[] syl = pinyin.split("'");
        if (syl.length == 0) {
            return pinyin;
        }
        int idx = Math.min(syl.length - 1, 1);
        String s = syl[idx];
        if (s.length() < 2) {
            return pinyin;
        }
        int pos = s.length() / 2;
        String out;
        if (kind == 0) {
            out = s.substring(0, pos) + s.substring(pos + 1);
        } else if (kind == 1) {
            out = s.substring(0, pos) + s.charAt(pos) + s.substring(pos);
        } else {
            // **必须换成键盘上真的挨着的键**：产品只认这种"手滑"。
            // 之前用 a→b 这种"+1"来模拟，根本不是邻居键，测出来 58% 找不到
            // 是测试自己不合实际，不是产品的问题。
            String nb = NEIGHBORS.get(String.valueOf(s.charAt(pos)));
            if (nb == null || nb.isEmpty()) {
                return pinyin;
            }
            char rep = nb.charAt(0);
            out = s.substring(0, pos) + rep + s.substring(pos + 1);
        }
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < syl.length; i++) {
            if (i > 0) {
                b.append('\'');
            }
            b.append(i == idx ? out : syl[i]);
        }
        return b.toString();
    }

    /**
     * 索引捞回来的词与普通候选同台，按分数排位置（R21 的口径）。
     *
     * <p>打错成 ug（想打 yg=一个），索引把「一个」捞出来；它与普通候选
     * 同质量、无单独档位，词频与模型分说话 —— 实测它排第一。
     * 不许再出现"有精确匹配就不查索引"之类的准入。
     */
    @Test
    public void 索引词与他词同台按分数排() throws Exception {
        File dictFile = new File(DICT);
        Assume.assumeTrue(dictFile.exists());
        PinyinDict dict;
        try (FileInputStream in = new FileInputStream(DICT)) {
            dict = PinyinDict.load(in);
        }
        Vocabulary vocab = Vocabulary.build(dict);
        ImeEngine engine = new ImeEngine(dict, vocab, new NeuralRanker(vocab.size(), 11L),
                new AppSlots(), new LearningStore(), false);
        try (FileInputStream in = new FileInputStream("../app/src/main/assets/typo-index.bin")) {
            engine.attachTypoIndex(TypoIndex.load(in, dict));
        }
        List<ImeEngine.Candidate> list = engine.candidates("ug", 12);
        Assume.assumeFalse(list.isEmpty());
        assertEquals("打 ug 时首位应当是索引捞回来的「一个」：" + list, "一个", list.get(0).word);
    }
}
