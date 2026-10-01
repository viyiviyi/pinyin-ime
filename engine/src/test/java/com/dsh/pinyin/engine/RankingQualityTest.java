package com.dsh.pinyin.engine;

import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 解码质量的客观评估。
 *
 * 这一版测的东西和上一版不一样了。上一版模型是"给已经匹配到的同音词重排顺序"，
 * 所以评估的是"正确那个词排在同音候选的第几位"。这一版模型是**逐位选字**：
 * 给定一串拼音，它把整句解出来。真正要回答的问题于是变成 ——
 *
 *   把一句真话的拼音敲进去，输入法第一行摆出来的是不是那句话？
 *
 * 所以主指标是**整句命中率**：从语料里取真实句子，用词库把每个字翻译回规范
 * 拼音（多音字按最常用的读音，这一点下面有说明），敲进去，看解码结果。
 *
 * 这么做有两个已知的乐观偏差，都写在这儿，免得把报告里的数字当真：
 *   · 多音字按单字最常用读音翻译。真实用户打的是他**想说的那句话**的读音，
 *     而「银行」的「行」会被译成 xing —— 这类样本天然打不出来，不是解码器的错。
 *   · 语料是维基和 Tatoeba，句子偏长、书面语多，口语短句的代表性不足。
 *
 * 它不做断言式验收（那种断言太脆），主要产出报告用来看趋势和回归。
 */
public class RankingQualityTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final String CORPUS = "../../tools/dict/data/corpus-mixed.txt";

    /** 最多读多少行语料。 */
    private static final int CORPUS_LINES = 20000;
    /** 最多评估多少句。每句都要跑一次完整解码，5M 模型下单句 10ms 上下。 */
    private static final int MAX_SAMPLES = 600;
    /** 只评估这个长度区间的句子：太短的测不出长句能力，太长的解码慢且噪声大。 */
    private static final int MIN_CHARS = 4;
    private static final int MAX_CHARS = 12;
    /** 候选里找多少个位置。 */
    private static final int CANDIDATES = 120;

    /** 一组评估结果。 */
    private static final class Report {
        int total;
        int top1;
        int top3;
        int top5;
        int top10;
        int notInCandidates;
        double averageRank;
        final List<String> misses = new ArrayList<>();

        double percent(int hit) {
            return total == 0 ? 0 : 100.0 * hit / total;
        }
    }

    private static int rankOf(List<ImeEngine.Candidate> list, String word) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).word.equals(word)) {
                return i;
            }
        }
        return -1;
    }

    @Test
    public void 整句解码质量() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", new File(DICT).exists());
        Assume.assumeTrue("模型还没生成，跳过", new File(MODEL).exists());
        Assume.assumeTrue("没有语料，跳过（先跑 tools/dict/build_corpus.py）",
                new File(CORPUS).exists());

        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }

        List<String> sentences = readSentences();
        Assume.assumeTrue("语料里没有可用句子，跳过", !sentences.isEmpty());

        // 主指标：整句解码。上下文留空 —— 评估的是"单独打这一句"的能力，
        // 带上文会把前一句的答案漏给模型，数字会虚高。
        Report full = evaluate(engine, sentences, false);

        // 对照：喂上真实的上文。这个数字比主指标高是正常的（模型确实看得见上文），
        // 两个一起看才知道"上下文到底帮了多少"。
        Report withContext = evaluate(engine, sentences, true);

        StringBuilder report = new StringBuilder();
        report.append("整句解码质量\n");
        report.append("============\n\n");
        report.append("语料：").append(CORPUS).append('\n');
        report.append("做法：取语料里的真实句子，逐字翻译成规范拼音后敲进去，看真句子排第几。\n");
        report.append("注意多音字按单字最常用读音翻译，这类样本本身就打不出来。\n\n");
        report.append(describe("主指标：不给上文", full));
        report.append('\n');
        report.append(describe("对照：喂上真实的上文", withContext));
        report.append('\n');
        report.append("没解出来的前 20 句（输入 → 真句子 / 解码给出的第一名）\n");
        for (int i = 0; i < full.misses.size() && i < 20; i++) {
            report.append("  ").append(full.misses.get(i)).append('\n');
        }

        Path out = Paths.get("build", "decode-report.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 整句解码评估报告见 engine/build/decode-report.txt");

        // 只钉两件不会因为模型好坏而变的事：样本够不够、解码器有没有整个坏掉。
        // 具体的命中率是模型质量的函数，写死一个数字只会在每次重训之后变红。
        assertTrue("评估样本太少，说明语料或词表有问题", full.total > 100);
        assertTrue("整句解码几乎全错，解码器多半坏了（第 1 名 "
                        + String.format(Locale.US, "%.1f%%", full.percent(full.top1)) + "）",
                full.percent(full.top1) > 1.0);
    }

    /** 读语料，挑出长度合适的纯中文句子。 */
    private List<String> readSentences() throws IOException {
        List<String> out = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(CORPUS), StandardCharsets.UTF_8))) {
            String line;
            int lines = 0;
            while ((line = reader.readLine()) != null && lines++ < CORPUS_LINES) {
                String trimmed = line.trim();
                if (trimmed.length() < MIN_CHARS || trimmed.length() > MAX_CHARS) {
                    continue;
                }
                if (!isAllHanzi(trimmed)) {
                    // 中英混排的样本留到"中英混排"那条测试里去，这里只看纯中文，
                    // 免得英文词的分摊把整句准确率搅浑
                    continue;
                }
                out.add(trimmed);
                if (out.size() >= MAX_SAMPLES * 3) {
                    break;
                }
            }
        }
        return out;
    }

    private static boolean isAllHanzi(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '\u4e00' || c > '\u9fff') {
                return false;
            }
        }
        return true;
    }

    private Report evaluate(ImeEngine engine, List<String> sentences, boolean useContext) {
        Report report = new Report();
        for (int i = 0; i < sentences.size() && report.total < MAX_SAMPLES; i++) {
            String target = sentences.get(i);
            String pinyin = canonicalPinyin(engine.dict(), target);
            if (pinyin == null) {
                continue;
            }
            engine.setPreviousWord(useContext && i > 0 ? sentences.get(i - 1) : null);
            List<ImeEngine.Candidate> list = engine.candidates(pinyin, CANDIDATES);
            int rank = rankOf(list, target);
            if (rank < 0) {
                report.notInCandidates++;
                if (!useContext && report.misses.size() < 40) {
                    report.misses.add(pinyin + " → " + target
                            + " / " + (list.isEmpty() ? "（没有候选）" : list.get(0).word));
                }
                continue;
            }
            report.total++;
            if (rank == 0) {
                report.top1++;
            } else if (!useContext && report.misses.size() < 40) {
                report.misses.add(pinyin + " → " + target + " / " + list.get(0).word);
            }
            if (rank < 3) {
                report.top3++;
            }
            if (rank < 5) {
                report.top5++;
            }
            if (rank < 10) {
                report.top10++;
            }
        }
        return report;
    }

    private static String describe(String title, Report r) {
        if (r.total == 0) {
            return title + "：没有样本\n";
        }
        return String.format(Locale.US,
                "%s%n  样本 %d（另有 %d 句压根不在候选里）%n"
                        + "  第 1 名 %5.1f%%   前 3 %5.1f%%   前 5 %5.1f%%   前 10 %5.1f%%%n",
                title, r.total, r.notInCandidates,
                r.percent(r.top1), r.percent(r.top3), r.percent(r.top5), r.percent(r.top10));
    }

    /** 把句子翻译回规范拼音；有字查不到读音就返回 null。 */
    private static String canonicalPinyin(PinyinDict dict, String word) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < word.length(); i++) {
            String pinyin = dict.charPinyin(String.valueOf(word.charAt(i)));
            if (pinyin == null) {
                return null;
            }
            if (sb.length() > 0) {
                sb.append('\'');
            }
            sb.append(pinyin);
        }
        return sb.toString();
    }
}
