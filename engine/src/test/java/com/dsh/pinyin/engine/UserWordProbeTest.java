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

    /** 逐字打一串字，一个字一次上屏。 */
    private static void typeCharByChar(ImeEngine engine, String[] pinyins, String[] chars) {
        for (int i = 0; i < chars.length; i++) {
            engine.commit(pinyins[i], chars[i]);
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

            // 场景一：逐字打 8 个字，每次都单独上屏
            ImeEngine a = newEngine();
            typeCharByChar(a, new String[]{
                    "jin", "tian", "tian", "qi", "zhen", "hao", "ya", "a"
            }, new String[]{"今", "天", "天", "气", "真", "好", "呀", "啊"});
            dump(out, "场景一：逐字打「今天天气真好呀啊」8 个字", a);

            // 场景二：逐字打 10 个字
            ImeEngine b = newEngine();
            typeCharByChar(b, new String[]{
                    "wo", "men", "yi", "qi", "qu", "kan", "dian", "ying", "hao", "ma"
            }, new String[]{"我", "们", "一", "起", "去", "看", "电", "影", "好", "吗"});
            dump(out, "场景二：逐字打「我们一起去看电影好吗」10 个字", b);

            // 场景三：同一个两字词反复打 5 次
            ImeEngine c = newEngine();
            for (int i = 0; i < 5; i++) {
                c.commit("baodan", "报单");
            }
            dump(out, "场景三：同一个两字词「报单」连打 5 次", c);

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
            out.println("=== 模拟连续 6 轮：打 shawany 选「啥」，再打 wany 选「玩意」 ===");
            for (int i = 0; i < 6; i++) {
                e.candidates("shawany", 40);
                e.commit("shawany", "啥");
                e.candidates("wany", 40);
                e.commit("wany", "玩意");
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

            // 对照：用户敲完整拼音 sha / wanyi
            ImeEngine f = newEngine();
            for (int i = 0; i < 6; i++) {
                f.candidates("sha", 40);
                f.commit("sha", "啥");
                f.candidates("wanyi", 40);
                f.commit("wanyi", "玩意");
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

            // 对照：两次选词之间隔得久（超过 8 秒的拼接窗口）
            ImeEngine g = newEngine();
            for (int i = 0; i < 3; i++) {
                g.candidates("shawany", 40);
                g.commit("shawany", "啥");
                try {
                    Thread.sleep(9000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                g.candidates("wany", 40);
                g.commit("wany", "玩意");
            }
            out.println();
            out.println("=== 对照：每轮中间停 9 秒（超过 8 秒拼接窗口），只做 3 轮 ===");
            out.println("生效词条数：" + g.userDictionary().size());
            for (UserDictionary.Entry en : g.userDictionary().entries()) {
                out.println("  " + en);
            }
            out.println("「啥玩意」=" + (g.isUserWord("啥玩意") ? "记下了" : "没记住"));

            // 对照：逐字选「啥」「玩」「意」
            ImeEngine h = newEngine();
            for (int i = 0; i < 6; i++) {
                h.candidates("sha", 40);
                h.commit("sha", "啥");
                h.candidates("wan", 40);
                h.commit("wan", "玩");
                h.candidates("yi", 40);
                h.commit("yi", "意");
            }
            out.println();
            out.println("=== 对照：逐字选「啥」「玩」「意」，6 轮 ===");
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
