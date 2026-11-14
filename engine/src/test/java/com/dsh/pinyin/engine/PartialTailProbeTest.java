package com.dsh.pinyin.engine;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.util.List;

/** 末尾半截音节（`mingtianw`）到底能不能切出来、解出整句。 */
public class PartialTailProbeTest {

    private static final String DICT = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL = "../app/src/main/assets/pinyin-py.model";

    @Test
    public void 末尾半截音节() throws Exception {
        Assume.assumeTrue(new File(MODEL).exists());
        PinyinDict dict;
        try (FileInputStream in = new FileInputStream(DICT)) {
            dict = PinyinDict.load(in);
        }
        Vocabulary vocab = Vocabulary.build(dict);
        PinyinModel model;
        try (FileInputStream in = new FileInputStream(MODEL)) {
            model = PinyinModel.load(in);
        }
        PinyinDecoder decoder = new PinyinDecoder(model, dict, vocab);

        for (String input : new String[]{"mingtianw", "mingtianwo", "wo", "buhuih"}) {
            List<PinyinDecoder.Split> splits = decoder.splits(input, 4);
            System.out.println("== " + input + " 切法 " + splits.size());
            for (PinyinDecoder.Split split : splits) {
                System.out.println("   音节=" + split.syllables
                        + " 末尾半截=" + split.partialTail + " 代价=" + split.penalty);
            }
            List<PinyinDecoder.Result> results = decoder.decode(input, new int[0], 10);
            System.out.println("   解出 " + results.size() + " 条");
            for (int i = 0; i < Math.min(5, results.size()); i++) {
                System.out.println("     " + results.get(i).text
                        + " 分=" + results.get(i).score);
            }
        }
    }
}
