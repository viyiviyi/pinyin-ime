package com.dsh.pinyin.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;

/**
 * 自造词库的生成口径。
 *
 * 用户给的两条口径，这里是唯一钉住它们的地方：
 *   1. **单个字不进自造词库** —— 单字没有"自造"一说，那个字本来就在内置词库里，
 *      记进来只会让用户在自己造的词里看见一堆单字。
 *   2. **连续输入多次的才记** —— 不再是打一次就生效，要累计到
 *      {@link UserDictionary#MIN_COUNT} 次。这是为了挡住用户随手一次输入留下的
 *      字组合（「起去」「看电」这种跨词边界的碎片）。
 *
 * 还有一条是用户说"连续输入 2 到 10 个字"时暴露出来的老毛病：**一次上屏的整串
 * 自己是记不下的**（老的记录循环只记"这一次"和"之前几次"的拼接），所以他连着打
 * 了很多次同一个短语，那个短语始终存不进去。这里也钉住了。
 */
public class UserWordPolicyTest {

    private static final String DICT_PATH = "../app/src/main/assets/pinyin.dict";

    private static ImeEngine newEngine() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", new File(DICT_PATH).exists());
        try (FileInputStream in = new FileInputStream(DICT_PATH)) {
            return ImeEngine.create(in, null, false);
        }
    }

    /** 把同一个短语（一个拼音串一次上屏）打 times 遍。 */
    private static void typePhrase(ImeEngine engine, String pinyin, String word, int times) {
        for (int i = 0; i < times; i++) {
            engine.commit(pinyin, word);
        }
    }

    private static boolean contains(java.util.List<ImeEngine.Candidate> list, String word) {
        for (ImeEngine.Candidate candidate : list) {
            if (candidate.word.equals(word)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 用户的原始场景：一次打出一整串（不选词），连着打好几遍，之后就该能打出来。
     *
     * 老逻辑这条路是断的：记录循环的 span 从 2 起算，单次上屏自己永远进不去，
     * 所以打多少遍都存不下来。
     */
    @Test
    public void 一次上屏的整串打满三次才进候选() throws IOException {
        ImeEngine engine = newEngine();
        String word = "落霞与孤鹜齐飞";
        String input = "luoxiayuguwuqifei";
        assertFalse("前提：词库里本来没有这一串", engine.isDictionaryWord(word));

        typePhrase(engine, input, word, UserDictionary.MIN_COUNT - 1);
        assertFalse("还差一次，还不算记住", engine.isUserWord(word));

        typePhrase(engine, input, word, 1);
        assertTrue("打满三次之后该记为自造词，实际：" + engine.userDictionary().entries(),
                engine.isUserWord(word));
        assertTrue("打满三次之后打首字母该能直接打出来：" + engine.candidates("lxygwqf", 60),
                contains(engine.candidates("lxygwqf", 60), word));
    }

    /** 单字没有"自造"一说：反复上屏多少次都不许进自造词库。 */
    @Test
    public void 单字永远不会成为自造词() throws IOException {
        ImeEngine engine = newEngine();
        String[] pinyins = {"wo", "de", "shi", "zai", "you", "he", "jiu", "bu"};
        String[] chars = {"我", "的", "是", "在", "有", "和", "就", "不"};

        for (int round = 0; round < UserDictionary.MIN_COUNT + 2; round++) {
            for (int i = 0; i < chars.length; i++) {
                engine.commit(pinyins[i], chars[i]);
            }
        }

        for (String ch : chars) {
            assertFalse("单字「" + ch + "」不该进自造词库", engine.isUserWord(ch));
        }
        for (UserDictionary.Entry entry : engine.userDictionary().entries()) {
            assertTrue("自造词库里的条目至少两个字，实际：" + entry, entry.word.length() >= 2);
        }
    }

    /**
     * 连打同一个词，记下的必须是**那个词本身**，不能是"词 + 词"的重复串。
     *
     * 用户连打三次「报单」，拼接那一层会把上一次的「报单」和这一次的拼成
     * 「报单报单」—— 他从来没打过这个词。
     */
    @Test
    public void 连打同一个词记下的是词本身而不是重复串() throws IOException {
        ImeEngine engine = newEngine();
        assertFalse("前提：「报单」不在内置词库里", engine.isDictionaryWord("报单"));

        for (int i = 0; i < 5; i++) {
            engine.commit("baodan", "报单");
        }

        assertTrue("连打五次该记住「报单」本身：" + engine.userDictionary().entries(),
                engine.isUserWord("报单"));
        assertFalse("不该记下重复串「报单报单」",
                engine.isUserWord("报单报单"));
        assertFalse("也不该记下更长的重复串",
                engine.isUserWord("报单报单报单"));
    }

    /** 超过 10 个字的串是整句，没有复用价值，不记。 */
    @Test
    public void 超过十个字的串不记() throws IOException {
        ImeEngine engine = newEngine();
        String longWord = "我的是在有和就不人都一起";
        assertEquals("前提：这串确实是 12 个字", 12, longWord.length());

        typePhrase(engine, "wodeshizaiyouhejiuburenduyiqi", longWord, UserDictionary.MIN_COUNT);

        assertFalse("超过 10 个字的串不该进自造词库：" + engine.userDictionary().entries(),
                engine.isUserWord(longWord));
    }

    /** 只打一遍什么都不该留下 —— 这是挡住"碎片塞满词库"的那道闸门。 */
    @Test
    public void 逐字只打一遍不会留下生效词条() throws IOException {
        ImeEngine engine = newEngine();
        String[] pinyins = {"wo", "men", "yi", "qi", "qu", "kan", "dian", "ying"};
        String[] chars = {"我", "们", "一", "起", "去", "看", "电", "影"};

        for (int i = 0; i < chars.length; i++) {
            engine.commit(pinyins[i], chars[i]);
        }

        assertEquals("只打一遍不该留下任何生效词条：" + engine.userDictionary().entries(),
                0, engine.userDictionary().size());
        assertFalse("跨词边界的碎片「起去」不该生效", engine.isUserWord("起去"));
        assertFalse("碎片「看电」不该生效", engine.isUserWord("看电"));
    }

    /**
     * 没打够次数的计数必须跟着落盘。
     *
     * 不然用户每次开机都从零开始累计，永远到不了门槛，这个门槛就成了"永远记不住"。
     */
    @Test
    public void 没打够次数的计数要跟着落盘() throws IOException {
        UserDictionary dict = new UserDictionary();
        dict.record("bao'dan", "报单");
        assertEquals("打一次还不算记住", 0, dict.size());

        StringWriter out = new StringWriter();
        dict.save(out);

        UserDictionary fresh = new UserDictionary();
        fresh.load(new StringReader(out.toString()));
        assertEquals("重启之后还是不算记住（次数不够）", 0, fresh.size());

        fresh.record("bao'dan", "报单");
        fresh.record("bao'dan", "报单");
        assertEquals("接着打两次就该到门槛生效", 1, fresh.size());
        assertTrue("生效之后查得到", fresh.contains("bao'dan", "报单"));
    }

    /**
     * 用户报的真实场景：打 shawany，先选「啥」（吃掉 sha、还剩 wany），再选
     * 「玩意」（把 wany 也吃掉）。**这一次输入**里选中的内容合起来就是「啥玩意」，
     * 打够门槛之后下次整串就能直接出来。
     *
     * 这一条钉的是聚合的边界：一次拼音从开始选到被选完，才算一个词。
     */
    @Test
    public void 一次输入里分段选出来的词会被记住() throws IOException {
        ImeEngine engine = newEngine();
        for (int round = 0; round < UserDictionary.MIN_COUNT; round++) {
            engine.candidates("shawany", 40);
            engine.commit("sha", "啥", "wany");
            engine.candidates("wany", 40);
            engine.commit("wany", "玩意", "");
        }
        assertTrue("该记下「啥玩意」：" + engine.userDictionary().entries(),
                engine.isUserWord("啥玩意"));
        assertTrue("下次打 shawany 该直接出来：" + engine.candidates("shawany", 60),
                contains(engine.candidates("shawany", 60), "啥玩意"));
    }

    /**
     * 两次不同的输入，选中的字**绝不能**拼成一个词。
     *
     * 用户先打 shawany 选「啥」，然后把剩下的拼音删掉、重新打 wany 选「玩意」——
     * 这是两次输入，不是「啥玩意」。早先按"最近几次上屏"滑动聚合的实现会在这里
     * 造出「啥玩意」，连做几轮还会连带造出「玩意啥」这种他从来没打过的组合。
     */
    @Test
    public void 两次不同输入选的字不会被拼成一个词() throws IOException {
        ImeEngine engine = newEngine();
        for (int round = 0; round < UserDictionary.MIN_COUNT + 2; round++) {
            // 第一次输入：只选「啥」，剩下的 wany 被用户删掉了
            engine.commit("sha", "啥", "wany");
            engine.onComposing("");            // 拼音被清空 = 这次输入到此为止
            // 第二次输入：重新打进来的 wany
            engine.commit("wany", "玩意", "");
        }
        assertFalse("两次不同的输入不该拼成一个词：" + engine.userDictionary().entries(),
                engine.isUserWord("啥玩意"));
        assertFalse("更不该留下倒过来的组合：" + engine.userDictionary().entries(),
                engine.isUserWord("玩意啥"));
    }

    /**
     * 选了字之后**把后面的拼音改一下**再选，还算不算同一次输入。
     *
     * 用户问的正是这个：打完 shawany 选了「啥」，又把剩下一截补成 wanyi 再选
     * 「玩意」，最后选出来的东西到底有没有变成用户词。
     *
     * 答案：**算**。改拼音只要还能接上（`wany` 是 `wanyi` 的前缀），攒着的「啥」
     * 就还在；只有把剩下的拼音**全删掉**才算换了一次输入。
     */
    @Test
    public void 选了一部分之后改拼音再选还算同一次输入() throws IOException {
        ImeEngine engine = newEngine();
        for (int round = 0; round < UserDictionary.MIN_COUNT; round++) {
            engine.candidates("shawany", 40);
            engine.commit("sha", "啥", "wany");
            // 用户把剩下那截补全成 wanyi 再选
            engine.onComposing("wanyi");
            engine.candidates("wanyi", 40);
            engine.commit("wanyi", "玩意", "");
        }
        assertTrue("补一截拼音再接上，该记成「啥玩意」：" + engine.userDictionary().entries(),
                engine.isUserWord("啥玩意"));
    }

    @Test
    public void 把剩下的拼音全删了重打就不算同一次输入() throws IOException {
        ImeEngine engine = newEngine();
        for (int round = 0; round < UserDictionary.MIN_COUNT + 2; round++) {
            engine.candidates("shawany", 40);
            engine.commit("sha", "啥", "wany");
            // 剩下的 wany 被全删掉，改打 dan
            engine.onComposing("");
            engine.candidates("dan", 40);
            engine.commit("dan", "单", "");
        }
        assertFalse("全删重打是两次输入，不该拼成「啥单」：" + engine.userDictionary().entries(),
                engine.isUserWord("啥单"));
    }

    /**
     * 把剩下的拼音整个换成别的之后，**最后选的那个词本身**还是要被记下来。
     *
     * 拼接作废（不该和前面的「啥」凑成一个词），但"这一次上屏的整串"仍然是一次
     * 独立的输入 —— 用户最终选走的东西照样进自造词库。
     */
    @Test
    public void 改拼音之后最后选的那个词本身仍然会被记() throws IOException {
        ImeEngine engine = newEngine();
        assertFalse("前提：「需药」不是词库词", engine.isDictionaryWord("需药"));
        for (int round = 0; round < UserDictionary.MIN_COUNT; round++) {
            engine.candidates("shawany", 40);
            engine.commit("sha", "啥", "wany");
            // 把剩下的拼音整个换掉，最后选一个词库外的两字词
            engine.onComposing("xuyao");
            engine.candidates("xuyao", 40);
            engine.commit("xuyao", "需药", "");
        }
        assertTrue("最后选的那个词本身该被记：" + engine.userDictionary().entries(),
                engine.isUserWord("需药"));
        assertFalse("但不该和前面选的「啥」拼起来",
                engine.isUserWord("啥需药"));
    }
}
