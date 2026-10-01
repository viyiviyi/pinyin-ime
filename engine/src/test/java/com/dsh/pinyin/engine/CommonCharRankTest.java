package com.dsh.pinyin.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 默认情况下常用字排得够不够靠前。
 *
 * 这是"用户什么都没教过、也没有上下文"时的那条路：敲一个拼音，同音字里
 * **最常用的那个**该在前面。做法是拿 {@link CommonChars} 那份人工常用字表当
 * 标准答案 —— 表里的每一个字，用词库问出它的拼音，敲进去，看它排第几。
 *
 * 为什么要单独量这个：候选集合的质量（"打得出打不出"）已经有覆盖报告盯着，
 * 但"打出来了，排在第 40 位"和"打不出来"对用户是一样的难受。这一条量的是顺序。
 *
 * 它产出报告（engine/build/common-char-rank-report.txt）看趋势，只钉两条不会
 * 因为模型好坏而变的事：样本够不够、整体命中率有没有掉到明显坏掉的水平。
 */
public class CommonCharRankTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    /** 候选池要多大。给足，免得把"名次很靠后"误读成"没有候选"。 */
    private static final int POOL = 400;

    private static final class Result {
        int total;
        int top1;
        int top3;
        int top5;
        int top10;
        int missing;
        long rankSum;
        final List<String> worst = new ArrayList<>();

        double percent(int hit) {
            return total == 0 ? 0 : 100.0 * hit / total;
        }

        double averageRank() {
            return total == 0 ? 0 : (double) rankSum / total;
        }
    }

    @Test
    public void 常用字默认排名() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", new File(DICT).exists());
        Assume.assumeTrue("模型还没生成，跳过", new File(MODEL).exists());

        ImeEngine engine = newEngine();

        Result hot = measure(engine, CommonChars.hotChars(), "高频字表");
        Result spoken = measure(engine, CommonChars.spokenChars(), "口语高频字");
        List<String> spokenAll = ranksOf(engine, CommonChars.spokenChars());

        StringBuilder report = new StringBuilder();
        report.append("常用字的默认排名（没有用户学习、没有上下文，只敲一个完整拼音）\n");
        report.append("================================================================\n\n");
        report.append("标准答案：CommonChars 里的常用字表；做法：用词库问出这个字的拼音，\n");
        report.append("敲进去，看这个字在候选里排第几（候选池 ").append(POOL).append(" 条）。\n\n");
        report.append(describe(hot));
        report.append('\n');
        report.append(describe(spoken));
        report.append("\n排得最靠后的 30 个高频字\n");
        for (String line : hot.worst) {
            report.append("  ").append(line).append('\n');
        }
        // 口语字的每一名都列出来：它们只有二十几个，而平均名次是被最差的那一两个
        // 拉走的，只看平均值看不出是谁掉下去了
        report.append("\n口语高频字逐个名次\n");
        for (String line : spokenAll) {
            report.append("  ").append(line).append('\n');
        }
        report.append("\n样例（前 12 个候选）\n");
        for (String pinyin : new String[]{"shi", "luo", "zhe", "xia", "yi", "fu", "ji",
                "a", "e", "ai", "hei", "chi", "he", "shui", "wan", "lei", "kun", "teng",
                "en", "o", "yo", "ya", "ma", "wei"}) {
            report.append("  ").append(pinyin).append(": ");
            List<ImeEngine.Candidate> list = engine.candidates(pinyin, 12);
            for (ImeEngine.Candidate candidate : list) {
                report.append(candidate.word).append(' ');
            }
            report.append('\n');
        }

        Path out = Paths.get("build", "common-char-rank-report.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 常用字排名报告见 engine/build/common-char-rank-report.txt");

        assertTrue("样本太少，说明常用字表或词库有问题", hot.total > 400);
        // 这两条是"默认顺序有没有坏掉"的底线，不是目标值（当前量出来是
        // 前 3 80.9% / 前 10 96.3%；不叠档位、也没有精确音节分层时是 66.9% / 90.9%）。
        // 写死目标值只会在换模型之后变红，而这两条要拦的是"档位没生效""常用字被
        // 挤到几十名开外"这类真出问题的情形。
        assertTrue("常用字排得太靠后了（前 3 名只占 "
                        + String.format(Locale.US, "%.1f%%", hot.percent(hot.top3)) + "）",
                hot.percent(hot.top3) >= 72.0);
        assertTrue("常用字排得太靠后了（前 10 名只占 "
                        + String.format(Locale.US, "%.1f%%", hot.percent(hot.top10)) + "）",
                hot.percent(hot.top10) >= 92.0);
        // 口语字同理：它们语料里几乎不出现，全靠档位撑着（当前前 10 占 79.2%）
        assertTrue("口语高频字排得太靠后了（前 10 名只占 "
                        + String.format(Locale.US, "%.1f%%", spoken.percent(spoken.top10)) + "）",
                spoken.percent(spoken.top10) >= 65.0);
    }

    /**
     * 常用字要压在**表外**的同音字前面 —— 这一条就是这次改动本身。
     *
     * 「咯」在语料里比「落」「罗」都高频（口语文本里当语气词用，法律文书那种
     * 语料看不到它，但通用词频表里它很高），所以加档位之前它排在它们前面。
     * 进了常用字表的字现在要压过它。
     */
    @Test
    public void 常用字压在表外的同音字前面() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", new File(DICT).exists());
        Assume.assumeTrue("模型还没生成，跳过", new File(MODEL).exists());
        ImeEngine engine = newEngine();

        // 表内的「罗」「落」要排在前几名，而表外的「咯」只能跟在它们后面
        List<ImeEngine.Candidate> luo = engine.candidates("luo", 60);
        int luoChar = rankIn(luo, "罗");
        int geChar = rankIn(luo, "咯");
        assertTrue("打 luo 该有「罗」和「落」，实际：" + wordsOf(luo, 12),
                luoChar >= 0 && rankIn(luo, "落") >= 0);
        assertTrue("「罗」该在前三名，实际第 " + (luoChar + 1) + " 位", luoChar < 3);
        if (geChar >= 0) {
            assertTrue("「咯」在表外，该排在「罗」「落」后面，实际第 " + (geChar + 1) + " 位",
                    geChar > rankIn(luo, "落"));
        }

        // 打 shi：「是」得是第一个
        List<ImeEngine.Candidate> shi = engine.candidates("shi", 60);
        assertEquals("打 shi 第一个该是「是」，实际：" + wordsOf(shi, 12), 0, rankIn(shi, "是"));
        // 「实」「世」「十」这些以前被挤到十几名的，现在该在前十
        for (String ch : new String[]{"实", "世", "十"}) {
            int rank = rankIn(shi, ch);
            assertTrue("「" + ch + "」该在前十，实际第 " + (rank + 1) + " 位：" + wordsOf(shi, 12),
                    rank >= 0 && rank < 10);
        }
    }

    /**
     * 输入本身就是一个完整音节时，拼音**正好**是它的字排在"只拿它当前缀"的字前面。
     *
     * 打 `a`：`a` 既是「啊」的读音，也是「安」（an）的首字母 —— 加这条分层之前，
     * 两边都被标成"打完了"，于是纯比分数，而「安」在语料里比「啊」高频得多，
     * 「啊」被顶到第 10 位（实测见报告）。同理，打 `e` 时「而」「尔」「二」（er）
     * 会排在「饿」前面。
     *
     * 这条规则只认单个汉字，而且排在"组合""字格解码"那两条后面 —— 后两类候选的
     * pinyin 字段存的就是用户敲的那个串，不排掉的话，「你好啊哦」这种拼出来的东西
     * 会被抬到真词「你好」上面（见 candidateOrder 里的说明）。
     */
    @Test
    public void 完整音节时精确同音字排在前缀字前面() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", new File(DICT).exists());
        Assume.assumeTrue("模型还没生成，跳过", new File(MODEL).exists());
        ImeEngine engine = newEngine();

        List<ImeEngine.Candidate> a = engine.candidates("a", 30);
        int a1 = rankIn(a, "阿");
        int a2 = rankIn(a, "啊");
        int an = rankIn(a, "安");
        assertTrue("打 a 该有「阿」「啊」「安」，实际：" + wordsOf(a, 12),
                a1 >= 0 && a2 >= 0 && an >= 0);
        assertTrue("「啊」该排在「安」（an 的首字母）前面，实际：" + wordsOf(a, 12),
                a2 < an);
        assertTrue("拼音就是 a 的两个字该在前三，实际：" + wordsOf(a, 12),
                a2 < 3 && a1 < 3);

        List<ImeEngine.Candidate> o = engine.candidates("o", 30);
        int oh = rankIn(o, "哦");
        int ou = rankIn(o, "欧");
        assertTrue("打 o 该有「哦」「欧」，实际：" + wordsOf(o, 12), oh >= 0 && ou >= 0);
        assertTrue("「哦」该排在「欧」（ou 的首字母）前面，实际：" + wordsOf(o, 12),
                oh < ou);

        // 输入不是完整音节时这条规则不生效：打 w 第一位还是「我」
        List<ImeEngine.Candidate> w = engine.candidates("w", 12);
        assertEquals("打 w 第一位该还是「我」，实际：" + wordsOf(w, 12), "我", w.get(0).word);
    }

    private static ImeEngine newEngine() throws IOException {
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            return ImeEngine.create(dictIn, modelIn, false);
        }
    }

    /** 前 n 个候选的文字，失败信息里用来一眼看出顺序长什么样。 */
    private static String wordsOf(List<ImeEngine.Candidate> list, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size() && i < n; i++) {
            sb.append(list.get(i).word).append(' ');
        }
        return sb.toString();
    }

    private static Result measure(ImeEngine engine, String chars, String label) {
        Result result = new Result();
        for (int i = 0; i < chars.length(); i++) {
            String ch = String.valueOf(chars.charAt(i));
            String pinyin = engine.dict().charPinyin(ch);
            if (pinyin == null) {
                result.missing++;
                continue;
            }
            List<ImeEngine.Candidate> list = engine.candidates(pinyin, POOL);
            int rank = rankIn(list, ch);
            if (rank < 0) {
                result.missing++;
                continue;
            }
            result.total++;
            result.rankSum += rank;
            if (rank == 0) {
                result.top1++;
            }
            if (rank < 3) {
                result.top3++;
            }
            if (rank < 5) {
                result.top5++;
            }
            if (rank < 10) {
                result.top10++;
            }
            if (rank >= 10) {
                // 差多少分才能挤上去：和排在它前面那一个候选的总分差。调档位权重
                // 全看这个数 —— 不知道差多少，就只能瞎猜一个加成。
                float gap = rank > 0
                        ? list.get(rank - 1).score - list.get(rank).score : 0f;
                result.worst.add(String.format(Locale.US,
                        "%s(%s) 第 %d 位（差 %.2f，压着它的是「%s」）",
                        ch, pinyin, rank + 1, gap, list.get(rank - 1).word));
            }
        }
        result.worst.sort((a, b) -> Integer.compare(rankInText(b), rankInText(a)));
        if (result.worst.size() > 30) {
            result.worst.subList(30, result.worst.size()).clear();
        }
        System.out.println("=== " + label + "：" + result.total + " 个，前 10 名 "
                + String.format(Locale.US, "%.1f%%", result.percent(result.top10)));
        return result;
    }

    /** 这一串字逐个的名次，给报告用（"谁掉下去了"要看得见）。 */
    private static List<String> ranksOf(ImeEngine engine, String chars) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < chars.length(); i++) {
            String ch = String.valueOf(chars.charAt(i));
            String pinyin = engine.dict().charPinyin(ch);
            int rank = pinyin == null ? -1 : rankIn(engine.candidates(pinyin, POOL), ch);
            out.add(String.format(Locale.US, "%s(%s) 第 %s 位", ch,
                    pinyin == null ? "?" : pinyin, rank < 0 ? "没进候选" : String.valueOf(rank + 1)));
        }
        return out;
    }

    /** 从"… 第 M 位（差 …"里把 M 抠出来，用来按名次倒排。 */    private static int rankInText(String line) {
        int at = line.indexOf(" 第 ");
        int end = line.indexOf(' ', at + 3);
        try {
            return Integer.parseInt(line.substring(at + 3, end));
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static int rankIn(List<ImeEngine.Candidate> list, String word) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).word.equals(word)) {
                return i;
            }
        }
        return -1;
    }

    private static String describe(Result r) {
        return String.format(Locale.US,
                "%d 个（另有 %d 个查不到拼音或没进候选）%n"
                        + "  第 1 名 %5.1f%%   前 3 %5.1f%%   前 5 %5.1f%%   前 10 %5.1f%%"
                        + "   平均名次 %.2f%n",
                r.total, r.missing,
                r.percent(r.top1), r.percent(r.top3), r.percent(r.top5), r.percent(r.top10),
                r.averageRank());
    }
}
