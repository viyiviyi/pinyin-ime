package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Locale;

/**
 * 「打过一次，下次几个字母还能不能打出来」。
 *
 * <p>场景照用户的真实操作：词库里没有的词，用户先逐字选出来上屏，
 * 然后下次只敲首字母。量三件事：
 * <ol>
 *   <li>逐字上屏之后，自造词有没有记下；</li>
 *   <li>下次打全拼（jiche）排第几；</li>
 *   <li>下次打首字母简拼（jc）排第几。</li>
 * </ol>
 */
public class RememberedWordProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";
    private static final int LIMIT = 300;
    private static final int SCREEN = 12;

    @Test
    public void 逐字上屏后简拼能不能出() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }
        PinyinDict dict = engine.dict();
        UserDictionary user = engine.userDictionary();

        StringBuilder report = new StringBuilder();
        report.append("逐字上屏后的自造词，下次能不能用几个字母打出来\n");
        report.append("================================================\n\n");

        // 词库里确实没有的三个专业词，拼音都是合法的
        String[][] cases = {
                {"机班", "ji'ban", "jiban", "jb"},
                {"附挂", "fu'gua", "fugua", "fg"},
                {"报单", "bao'dan", "baodan", "bd"},
                {"径路", "jing'lu", "jinglu", "jl"},
                {"无人值守", "wu'ren'zhi'shou", "wurenzhishou", "wrzs"},
        };

        for (String[] item : cases) {
            String word = item[0];
            String pinyin = item[1];
            String full = item[2];
            String shortKey = item[3];

            report.append(String.format(Locale.US, "== %s（%s）%n", word, pinyin));

            // 逐字打一遍：按字切拼音，每个字独立上屏
            String[] parts = pinyin.split("'");
            // 用户逐字选：第一次吃掉第一个字的字母，rest 是剩下的
            StringBuilder remaining = new StringBuilder();
            for (int i = 1; i < parts.length; i++) {
                remaining.append(parts[i]);
            }
            for (int i = 0; i < word.length(); i++) {
                String one = String.valueOf(word.charAt(i));
                String consumed = parts[i];
                String rest = remaining.toString();
                engine.commit(consumed, one, rest);
                // 下一次的 rest 再削掉一个音节的字母
                if (i + 1 < parts.length) {
                    StringBuilder next = new StringBuilder();
                    for (int j = i + 2; j < parts.length; j++) {
                        next.append(parts[j]);
                    }
                    remaining = next;
                } else {
                    remaining = new StringBuilder();
                }
            }
            report.append(String.format(Locale.US, "  第一次逐字上屏后：用户词条 %d 条%n",
                    user.size()));

            // 词条要累计 3 次才生效，再重复两轮（整词直接上屏）
            for (int round = 0; round < 2; round++) {
                engine.commit(pinyin, word, "");
            }
            boolean stored = user.contains(pinyin, word);
            report.append(String.format(Locale.US, "  重复三轮后：条目录入=%s%n", stored));

            int fullRank = rankOf(engine, full, word);
            int shortRank = rankOf(engine, shortKey, word);
            report.append(String.format(Locale.US,
                    "  下次全拼 %-14s 第 %s 位%n", full,
                    fullRank < 0 ? "不在" : String.valueOf(fullRank + 1)));
            report.append(String.format(Locale.US,
                    "  下次简拼 %-14s 第 %s 位%s%n", shortKey,
                    shortRank < 0 ? "不在" : String.valueOf(shortRank + 1),
                    shortRank >= 0 && shortRank < SCREEN ? "（首屏）" : ""));
            report.append('\n');
        }

        Path out = Paths.get("build", "remembered-word-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/remembered-word-probe.txt");
    }

    private static int rankOf(ImeEngine engine, String input, String word) {
        List<ImeEngine.Candidate> list = engine.candidates(input, LIMIT);
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).word.equals(word)) {
                return i;
            }
        }
        return -1;
    }
}
