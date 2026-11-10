package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 联想池里那些碎片词条有多少：们的、们就、的博客、的基础上。 */
public class SuggestJunkProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";

    private static final String[] JUNK = {
            "们的", "们就", "们来", "的博客", "的基础上", "的帮助下", "的时候",
            "都觉得", "都知道", "都可以", "的用法", "个女人", "个理由", "子长",
            "机上", "机电", "饭饭", "机子", "饭前", "饭堂", "子宫内",
    };
    private static final String[] GOOD = {
            "天气", "明天", "早上", "下午", "同事", "领导", "项目", "问题", "方案",
            "号码", "电池", "屏幕", "学校", "教育", "学习", "时间", "开始", "下班",
    };

    @Test
    public void 碎片词条在词库里的词频() throws Exception {
        Assume.assumeTrue(new File(DICT).exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT)) {
            engine = ImeEngine.create(dictIn, null, false);
        }
        PinyinDict dict = engine.dict();

        System.out.println("=== 碎片类");
        for (String word : JUNK) {
            report(dict, word);
        }
        System.out.println("=== 正常词");
        for (String word : GOOD) {
            report(dict, word);
        }
    }

    private static void report(PinyinDict dict, String word) {
        List<PinyinDict.Entry> exact = new ArrayList<>();
        for (PinyinDict.Entry entry : dict.entries()) {
            if (entry.word.equals(word)) {
                exact.add(entry);
            }
        }
        if (exact.isEmpty()) {
            System.out.println(String.format(Locale.US, "  %-8s 不在词库", word));
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (PinyinDict.Entry entry : exact) {
            sb.append(String.format(Locale.US, " freq=%d(%s)", entry.freq, entry.pinyin));
        }
        System.out.println(String.format(Locale.US, "  %-8s%s", word, sb));
    }
}
