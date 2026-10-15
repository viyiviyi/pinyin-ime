package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 探针：连续输入到底会在用户词库里落下什么条目。
 *
 * 只产报告，不做断言 —— 这是"先度量"那一步用的尺子，跑 gradle :engine:test
 * 就会重新生成 engine/build/user-word-probe.txt。
 */
public class UserWordProbeTest {

    private static final String DICT_PATH = "../app/src/main/assets/pinyin.dict";

    private static ImeEngine newEngine() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", new File(DICT_PATH).exists());
        try (FileInputStream in = new FileInputStream(DICT_PATH)) {
            return ImeEngine.create(in, null, false);
        }
    }

    /**
     * 打一整串拼音，再一段一段选出来 —— 用户真正的打法。
     *
     * 每选掉一段，剩下的拼音还留在输入框里，所以要把"还剩多少"一路传下去；
     * 全部选完这次输入才算结束（见 {@code ImeEngine.rememberComposition}）。
     */
    private static void typeBySelecting(ImeEngine engine, String[] pinyins, String[] words) {
        for (int i = 0; i < words.length; i++) {
            StringBuilder rest = new StringBuilder();
            for (int k = i + 1; k < pinyins.length; k++) {
                rest.append(pinyins[k]);
            }
            engine.commit(pinyins[i], words[i], rest.toString());
        }
    }

    private static Map<Integer, List<String>> byLength(ImeEngine engine) {
        Map<Integer, List<String>> out = new LinkedHashMap<>();
        for (UserDictionary.Entry entry : engine.userDictionary().entries()) {
            out.computeIfAbsent(entry.word.length(), k -> new ArrayList<>()).add(entry.toString());
        }
        return out;
    }

    private static void dump(PrintWriter out, String title, ImeEngine engine) {
        out.println("=== " + title + " ===");
        out.println("词条总数：" + engine.userDictionary().size());
        Map<Integer, List<String>> groups = byLength(engine);
        List<Integer> lens = new ArrayList<>(groups.keySet());
        lens.sort(Integer::compareTo);
        for (Integer len : lens) {
            List<String> items = groups.get(len);
            out.println("  " + len + " 字条目：" + items.size() + " 条");
            for (String item : items) {
                out.println("      " + item);
            }
        }
        out.println();
    }

    @Test
    public void 探针_连续逐字输入落下了什么() throws IOException {
        File report = new File("build/user-word-probe.txt");
        report.getParentFile().mkdirs();
        try (PrintWriter out = new PrintWriter(report, StandardCharsets.UTF_8.name())) {

            // 场景一：一次打完 8 个字的拼音，再一个个选出来（打满门槛次数）
            ImeEngine a = newEngine();
            for (int round = 0; round < UserDictionary.MIN_COUNT; round++) {
                typeBySelecting(a, new String[]{
                        "jin", "tian", "tian", "qi", "zhen", "hao", "ya", "a"
                }, new String[]{"今", "天", "天", "气", "真", "好", "呀", "啊"});
            }
            dump(out, "场景一：一次输入里选出「今天天气真好呀啊」8 个字，连做 3 遍", a);

            // 场景二：一次打完 10 个字的拼音，再一个个选出来
            ImeEngine b = newEngine();
            for (int round = 0; round < UserDictionary.MIN_COUNT; round++) {
                typeBySelecting(b, new String[]{
                        "wo", "men", "yi", "qi", "qu", "kan", "dian", "ying", "hao", "ma"
                }, new String[]{"我", "们", "一", "起", "去", "看", "电", "影", "好", "吗"});
            }
            dump(out, "场景二：一次输入里选出「我们一起去看电影好吗」10 个字，连做 3 遍", b);

            // 场景三：一次打 baodan，先选「报」再选「单」，连着做 5 遍
            ImeEngine c = newEngine();
            for (int i = 0; i < 5; i++) {
                c.candidates("baodan", 60);
                c.commit("bao", "报", "dan");
                // 选完「报」之后候选栏会按剩下的 dan 重算 —— 这一步不能省：
                // 「单」的拼音是从候选里取的，不重算就取不到，会被按字反推成 shan
                c.candidates("dan", 60);
                c.commit("dan", "单", "");
            }
            dump(out, "场景三：一次输入里选出「报单」，连做 5 遍", c);

            // 场景四：一个字反复打 10 次
            ImeEngine d = newEngine();
            for (int i = 0; i < 10; i++) {
                d.commit("wo", "我");
            }
            dump(out, "场景四：同一个单字「我」连打 10 次", d);

            // 场景五：打一个词再打一个字，看会不会留下"单字"条目
            ImeEngine e = newEngine();
            e.commit("women", "我们");
            e.commit("de", "的");
            e.commit("jia", "家");
            dump(out, "场景五：打「我们」「的」「家」", e);

            // 场景六：较长的连续输入（每个词两个字的常见短语）
            ImeEngine f = newEngine();
            f.commit("jintian", "今天");
            f.commit("tianqi", "天气");
            f.commit("zhenhao", "真好");
            f.commit("women", "我们");
            f.commit("chuqu", "出去");
            f.commit("wanba", "玩吧");
            dump(out, "场景六：连打 6 个两字词", f);
        }
    }

    /** 单字到底会不会被记成自造词：直接问引擎。 */
    @Test
    public void 探针_单字是不是自造词() throws IOException {
        File report = new File("build/user-word-probe-single.txt");
        report.getParentFile().mkdirs();
        try (PrintWriter out = new PrintWriter(report, StandardCharsets.UTF_8.name())) {
            ImeEngine engine = newEngine();
            String[] chars = {"我", "的", "是", "在", "有", "和", "就", "不", "人", "都"};
            for (String ch : chars) {
                engine.commit("xx", ch);
            }
            out.println("=== 连续单字上屏 10 次之后 ===");
            out.println("词条总数：" + engine.userDictionary().size());
            for (String ch : chars) {
                out.println("  isUserWord(" + ch + ") = " + engine.isUserWord(ch));
            }
            out.println();
            out.println("全部词条：");
            for (UserDictionary.Entry entry : engine.userDictionary().entries()) {
                out.println("  " + entry);
            }
        }
    }

    private static void dumpList(PrintWriter out, List<ImeEngine.Candidate> list, int max) {
        if (list.isEmpty()) {
            out.println("  （空）");
            return;
        }
        for (int i = 0; i < Math.min(max, list.size()); i++) {
            ImeEngine.Candidate c = list.get(i);
            out.println(String.format("  %2d. %-10s pinyin=%-14s score=%7.3f%s",
                    i + 1, c.word, c.pinyin, c.score, c.complete ? "" : " 半截"));
        }
    }

    private static boolean containsWord(List<ImeEngine.Candidate> list, String word) {
        for (ImeEngine.Candidate c : list) {
            if (c.word.equals(word)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 用户报的第二个现象：连着打 shawany 之后，「啥」这个单字在候选里越来越靠后。
     *
     * 头几轮还没记住整词，只能分段选（选「啥」再选「玩意」）；等「啥玩意」生效
     * 之后，用户会直接一次选走整词。这里把这个过程连着做十几轮，每轮记下
     * 「啥」和「啥玩意」各自排到第几、多少分。
     */
    @Test
    public void 探针_连着打shawany之后啥排到第几() throws IOException {
        File report = new File("build/shawany-rank-probe.txt");
        report.getParentFile().mkdirs();
        try (PrintWriter out = new PrintWriter(report, StandardCharsets.UTF_8.name())) {
            ImeEngine engine = newEngine();
            out.println("轮次  操作                 「啥」                「啥玩意」");
            for (int round = 1; round <= 15; round++) {
                String action;
                if (round <= 4) {
                    // 头几轮：整词还没生效（门槛 3 次），只能分段选
                    engine.candidates("shawany", 60);
                    engine.commit("sha", "啥", "wany");
                    engine.candidates("wany", 60);
                    engine.commit("wany", "玩意", "");
                    action = "分段选 啥+玩意";
                } else {
                    // 之后候选里已经有整词了，一次选走
                    engine.candidates("shawany", 60);
                    engine.commit("shawany", "啥玩意", "");
                    action = "一次选 啥玩意";
                }
                List<ImeEngine.Candidate> list = engine.candidates("shawany", 400);
                out.println(String.format("%2d    %-18s %s", round, action, describe(list)));
            }
            out.println();
            out.println("生效词条：" + engine.userDictionary().entries());
        }
    }

    /**
     * 诊断：短输入里冒出来的怪候选是哪条路进来的。
     *
     * 用户报"完整或不完整的拼音都很难准确地打出需要的词"。实测里最扎眼的是短输入：
     * 打 zhe 冒出「乙」排第 5，打 we 时「玩儿」压着「为」。这里把候选连它的来路
     * （半截 / 容错 / 组合 / 解码）一起打出来，好定位是哪条路在乱入。
     */
    @Test
    public void 诊断_短输入里冒出来的怪候选() throws IOException {
        File report = new File("build/short-input-diag.txt");
        report.getParentFile().mkdirs();
        try (PrintWriter out = new PrintWriter(report, StandardCharsets.UTF_8.name())) {
            ImeEngine engine = newEngine();
            for (String input : new String[]{"zhe", "we", "sha", "ni", "nihao"}) {
                dumpFull(out, engine, input, 25);
                out.println();
            }
        }
    }

    private static void dumpFull(PrintWriter out, ImeEngine engine, String input, int max) {
        List<ImeEngine.Candidate> list = engine.candidates(input, 400);
        out.println("=== " + input + " 共 " + list.size() + " 个候选 ===");
        for (int i = 0; i < Math.min(max, list.size()); i++) {
            ImeEngine.Candidate c = list.get(i);
            out.println(String.format("  %2d. %-8s %-14s 分 %7.3f  %s%s%s%s consumed=%d",
                    i + 1, c.word, c.pinyin, c.score,
                    c.complete ? "" : "半截 ",
                    c.fuzzy ? "容错 " : "",
                    c.composed ? "组合 " : "",
                    c.decoded ? "解码 " : "",
                    c.consumed));
        }
    }

    /** 「啥」和「啥玩意」在第几、多少分。 */
    private static String describe(List<ImeEngine.Candidate> list) {
        StringBuilder sb = new StringBuilder();
        for (String word : new String[]{"啥", "啥玩意"}) {
            int rank = -1;
            float score = Float.NaN;
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).word.equals(word)) {
                    rank = i + 1;
                    score = list.get(i).score;
                    break;
                }
            }
            sb.append(String.format("%-9s 第 %-4s 分 %7.3f     ",
                    word, rank < 0 ? "没有" : String.valueOf(rank), score));
        }
        return sb.toString();
    }

    /**
     * 用户词条的加成改成"按次数递增"之后，两头都要看：
     * 一是全拼下它还会不会把常用字挤下去，二是简拼下它还够不够显眼
     * （简拼的候选池有几百个，加成太小会被埋掉，那又是另一个毛病）。
     */
    @Test
    public void 探针_用户词条的加成够不够与过不过头() throws IOException {
        File report = new File("build/user-word-rank-probe.txt");
        report.getParentFile().mkdirs();
        try (PrintWriter out = new PrintWriter(report, StandardCharsets.UTF_8.name())) {
            out.println("=== 一、全拼 shawany：「啥」和「啥玩意」各排第几 ===");
            ImeEngine engine = newEngine();
            for (int round = 1; round <= 15; round++) {
                String action;
                if (round <= 4) {
                    engine.candidates("shawany", 60);
                    engine.commit("sha", "啥", "wany");
                    engine.candidates("wany", 60);
                    engine.commit("wany", "玩意", "");
                    action = "分段选 啥+玩意";
                } else {
                    engine.candidates("shawany", 60);
                    engine.commit("shawany", "啥玩意", "");
                    action = "一次选 啥玩意";
                }
                out.println(String.format("%2d  %-18s %s", round, action,
                        describe(engine.candidates("shawany", 400))));
            }

            out.println();
            out.println("=== 二、简拼 yd：「一抖」排第几（候选池几百个，加成太小会被埋）===");
            ImeEngine brief = newEngine();
            for (int round = 1; round <= 15; round++) {
                brief.candidates("yidou", 60);
                brief.commit("yi", "一", "dou");
                brief.candidates("dou", 60);
                brief.commit("dou", "抖", "");
                List<ImeEngine.Candidate> list = brief.candidates("yd", 400);
                int rank = -1;
                for (int i = 0; i < list.size(); i++) {
                    if (list.get(i).word.equals("一抖")) {
                        rank = i + 1;
                        break;
                    }
                }
                out.println(String.format("%2d 打 yidou → 简拼 yd 里「一抖」第 %-4s（共 %d 个候选）",
                        round, rank < 0 ? "没有" : String.valueOf(rank), list.size()));
            }
        }
    }

    /** 用户报的场景：打 shawany 打不出「啥玩意」。 */
    @Test
    public void 探针_shawany为什么记不住啥玩意() throws IOException {
        File report = new File("build/shawany-probe.txt");
        report.getParentFile().mkdirs();
        try (PrintWriter out = new PrintWriter(report, StandardCharsets.UTF_8.name())) {

            ImeEngine e = newEngine();
            out.println("=== 造词之前，打 shawany ===");
            dumpList(out, e.candidates("shawany", 40), 20);
            out.println("=== 造词之前，打 wany ===");
            dumpList(out, e.candidates("wany", 40), 10);
            out.println("=== 造词之前，打 wanyi ===");
            dumpList(out, e.candidates("wanyi", 40), 10);

            out.println();
            out.println("=== 模拟连续 6 轮：打 shawany，选「啥」再选「玩意」 ===");
            for (int i = 0; i < 6; i++) {
                e.candidates("shawany", 40);
                e.commit("sha", "啥", "wany");
                e.candidates("wany", 40);
                e.commit("wany", "玩意", "");
            }
            out.println("生效词条数：" + e.userDictionary().size());
            for (UserDictionary.Entry en : e.userDictionary().entries()) {
                out.println("  " + en);
            }

            out.println();
            out.println("=== 造完词之后 ===");
            for (String q : new String[]{"shawany", "shawanyi", "wany"}) {
                List<ImeEngine.Candidate> list = e.candidates(q, 60);
                out.println("--- candidates(\"" + q + "\") 共 " + list.size()
                        + " 个；「啥玩意」=" + (containsWord(list, "啥玩意") ? "在里面" : "没有"));
                dumpList(out, list, 12);
            }

            // 对照：用户敲的是完整拼音 sha / wanyi
            ImeEngine f = newEngine();
            for (int i = 0; i < 6; i++) {
                f.candidates("sha", 40);
                f.commit("sha", "啥", "wanyi");
                f.candidates("wanyi", 40);
                f.commit("wanyi", "玩意", "");
            }
            out.println();
            out.println("=== 对照：敲完整拼音 sha / wanyi，连做 6 轮 ===");
            out.println("生效词条数：" + f.userDictionary().size());
            for (UserDictionary.Entry en : f.userDictionary().entries()) {
                out.println("  " + en);
            }
            for (String q : new String[]{"shawany", "shawanyi"}) {
                List<ImeEngine.Candidate> list = f.candidates(q, 60);
                out.println("--- candidates(\"" + q + "\") 共 " + list.size()
                        + " 个；「啥玩意」=" + (containsWord(list, "啥玩意") ? "在里面" : "没有"));
                dumpList(out, list, 12);
            }

            // 对照：选了「啥」之后把剩下的拼音删掉，重新打 wany 选「玩意」
            ImeEngine g = newEngine();
            for (int i = 0; i < 6; i++) {
                g.commit("sha", "啥", "wany");
                g.onComposing("");            // 拼音被清空 = 这次输入到此为止
                g.commit("wany", "玩意", "");
            }
            out.println();
            out.println("=== 对照：两次不同的输入（选「啥」后删掉拼音，重打 wany）===");
            out.println("生效词条数：" + g.userDictionary().size());
            for (UserDictionary.Entry en : g.userDictionary().entries()) {
                out.println("  " + en);
            }
            out.println("「啥玩意」=" + (g.isUserWord("啥玩意") ? "记下了（不该）" : "没记住（对）"));

            // 对照：一次输入里逐字选「啥」「玩」「意」
            ImeEngine h = newEngine();
            for (int i = 0; i < 6; i++) {
                h.candidates("shawany", 40);
                h.commit("sha", "啥", "wanyi");
                h.commit("wan", "玩", "yi");
                h.commit("yi", "意", "");
            }
            out.println();
            out.println("=== 对照：一次输入里逐字选「啥」「玩」「意」，6 轮 ===");
            out.println("生效词条数：" + h.userDictionary().size());
            for (UserDictionary.Entry en : h.userDictionary().entries()) {
                out.println("  " + en);
            }
            for (String q : new String[]{"shawany", "shawanyi"}) {
                List<ImeEngine.Candidate> list = h.candidates(q, 60);
                out.println("--- candidates(\"" + q + "\") 共 " + list.size()
                        + " 个；「啥玩意」=" + (containsWord(list, "啥玩意") ? "在里面" : "没有"));
            }
        }
    }
}
