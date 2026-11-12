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

/** 现代口语词、网络词在词库里有没有、排第几。 */
public class HotWordProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin.model";

    private static final String[][] WORDS = {
            {"离谱", "lipu"},
            {"内卷", "nijuan"},
            {"破防", "pofang"},
            {"干饭", "ganfan"},
            {"躺平", "tangping"},
            {"打工人", "dagongren"},
            {"显眼包", "xianyanbao"},
            {"社死", "shesi"},
            {"摆烂", "bailan"},
            {"摸鱼", "moyu"},
            {"划水", "huashui"},
            {"上分", "shangfen"},
            {"氪金", "kejin"},
            {"点赞", "dianzan"},
            {"发帖", "fatie"},
            {"刷屏", "shuaping"},
            {"热搜", "resou"},
            {"爆款", "baokuan"},
            {"带货", "daihuo"},
            {"直播", "zhibo"},
            {"打车", "dache"},
            {"外卖", "waimai"},
            {"快递", "kuaidi"},
            {"扫码", "saoma"},
            {"充电宝", "chongdianbao"},
            {"表情包", "biaoqingbao"},
            {"朋友圈", "pengyouquan"},
            {"公众号", "gongzhonghao"},
            {"小程序", "xiaochengxu"},
            {"二维码", "erweima"},
            {"备忘录", "beiwanglu"},
            {"截图", "jietu"},
            {"备份", "beifen"},
            {"报单", "baodan"},
            {"机班", "jiban"},
            {"机车", "jiche"},
            {"附挂", "fugua"},
            {"重联", "chonglian"},
            {"联挂", "liangua"},
            {"径路", "jinglu"},
    };

    @Test
    public void 热词在词库里的位置() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        Assume.assumeTrue(new File(MODEL).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT);
             FileInputStream modelIn = new FileInputStream(MODEL)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }
        PinyinDict dict = engine.dict();

        StringBuilder report = new StringBuilder();
        report.append("现代口语词在词库里的位置\n");
        report.append("=======================\n\n");
        report.append(String.format(Locale.US, "%-10s %-14s %-10s %-8s %s%n",
                "词", "全拼", "词库有没有", "词频", "打全拼后第几位"));

        int inDict = 0;
        int firstPlace = 0;
        for (String[] item : WORDS) {
            String word = item[0];
            String pinyin = item[1];
            // 词库里这个词在它自己的读音下有没有
            String key = pinyinKeyOf(dict, word);
            List<PinyinDict.Entry> entries = key == null ? null : dict.exact(key);
            PinyinDict.Entry self = null;
            if (entries != null) {
                for (PinyinDict.Entry e : entries) {
                    if (e.word.equals(word)) {
                        self = e;
                        break;
                    }
                }
            }
            if (self != null) {
                inDict++;
            }
            List<ImeEngine.Candidate> list = engine.candidates(pinyin, 100);
            int rank = -1;
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).word.equals(word)) {
                    rank = i;
                    break;
                }
            }
            if (rank == 0) {
                firstPlace++;
            }
            report.append(String.format(Locale.US, "%-10s %-14s %-10s %-8s %s%n",
                    word, pinyin,
                    self != null ? "有" : "没有",
                    self != null ? String.valueOf(self.freq) : "-",
                    rank < 0 ? "不在候选" : "第 " + (rank + 1)));
        }
        report.append('\n');
        report.append(String.format(Locale.US,
                "词库里有 %d / %d 个；打全拼第一候选就是它的 %d / %d 个%n",
                inDict, WORDS.length, firstPlace, WORDS.length));

        Path out = Paths.get("build", "hot-word-probe.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("=== 见 engine/build/hot-word-probe.txt  在词库 " + inDict
                + " 第一 " + firstPlace + " / " + WORDS.length);
    }

    private static String pinyinKeyOf(PinyinDict dict, String word) {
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
