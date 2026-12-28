package com.dsh.pinyin.engine;

import org.junit.Test;

import java.io.FileInputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 拼音向量表要和现有的音节表严丝合缝对得上。
 *
 * <p>对不上的后果很隐蔽：某个韵母查不到就会写全零，模型看到的是"这个词没有
 * 读音"，排序会莫名其妙地错，而且不报错。
 */
public class PinyinVectorTest {

    /** 声母表的行数必须正好等于 ModelConfig 里声明的种数。 */
    @Test
    public void 声母表数量对得上() {
        assertEquals(ModelConfig.INITIAL_COUNT, PinyinVector.INITIALS.length);
        assertEquals("第一行必须是零声母", "", PinyinVector.INITIALS[0]);
    }

    /** 韵母表的行数必须正好等于 ModelConfig 里声明的种数。 */
    @Test
    public void 韵母表数量对得上() {
        assertEquals(ModelConfig.FINAL_COUNT, PinyinVector.FINALS.length);
    }

    /**
     * 词典里出现的每一个音节，声母和韵母都得查得到。
     *
     * <p>这条是整个改动的底线：漏一个就等于那个音节的词全部失去读音信息。
     */
    @Test
    public void 所有音节的声母韵母都查得到() throws Exception {
        PinyinVector vector = PinyinVector.create(20261227L);
        Set<String> initials = new HashSet<>();
        Set<String> finals = new HashSet<>();
        PinyinDict dict;
        try (FileInputStream in = new FileInputStream("../app/src/main/assets/pinyin.dict")) {
            dict = PinyinDict.load(in);
        }
        int count = 0;
        for (PinyinDict.Entry entry : dict.entries()) {
            for (String syllable : entry.pinyin.split("'")) {
                if (syllable.isEmpty()) {
                    continue;
                }
                count++;
                initials.add(PinyinSyllables.initialOf(syllable));
                finals.add(PinyinSyllables.finalOf(syllable));
                assertNotNull("声母查不到：" + syllable, vector.initialIndex(syllable));
                assertNotNull("韵母查不到：" + syllable + "（韵母 "
                        + PinyinSyllables.finalOf(syllable) + "）", vector.finalIndex(syllable));
            }
        }
        assertTrue("词典没读到音节", count > 1000);
        assertTrue("声母种类不该超过 " + ModelConfig.INITIAL_COUNT,
                initials.size() <= ModelConfig.INITIAL_COUNT);
        assertTrue("韵母种类不该超过 " + ModelConfig.FINAL_COUNT,
                finals.size() <= ModelConfig.FINAL_COUNT);
    }

    /** 零声母音节（a / an / e）落到第 0 行。 */
    @Test
    public void 零声母落到第一行() {
        PinyinVector vector = PinyinVector.create(1L);
        for (String syllable : new String[]{"a", "an", "e", "ou", "er"}) {
            assertEquals("零声母该是第 0 行：" + syllable,
                    Integer.valueOf(0), vector.initialIndex(syllable));
        }
    }

    /** 同一个音节两次取出来的向量完全一样。 */
    @Test
    public void 同一音节向量稳定() {
        PinyinVector vector = PinyinVector.create(7L);
        float[] a = vector.vectorOf("zhong");
        float[] b = vector.vectorOf("zhong");
        assertEquals(ModelConfig.WORD_PINYIN_DIM, a.length);
        for (int i = 0; i < a.length; i++) {
            assertEquals("第 " + i + " 维不该变", a[i], b[i], 0f);
        }
    }

    /**
     * 模糊音在向量上要离得近：z 与 zh 共用同一套韵母分量。
     *
     * <p>这就是"拆声母韵母"的好处 —— 只要韵母相同，32 维里就有 16 维完全一致。
     */
    @Test
    public void 平翘舌共用韵母分量() {
        PinyinVector vector = PinyinVector.create(7L);
        float[] z = vector.vectorOf("zang");
        float[] zh = vector.vectorOf("zhang");
        int iniDim = ModelConfig.PINYIN_INITIAL_DIM;
        for (int i = iniDim; i < ModelConfig.WORD_PINYIN_DIM; i++) {
            assertEquals("韵母那段该完全一样（第 " + i + " 维）", z[i], zh[i], 0f);
        }
    }

    /** 种子固定时表是确定的（训练脚本与 Java 侧靠这个对齐）。 */
    @Test
    public void 同种子出同一张表() {
        float[] a = PinyinVector.create(42L).table();
        float[] b = PinyinVector.create(42L).table();
        assertEquals(a.length, b.length);
        for (int i = 0; i < a.length; i++) {
            assertEquals(a[i], b[i], 0f);
        }
    }
}
