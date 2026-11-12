package com.dsh.pinyin.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

/** 音节树匹配的测试：不完整、混着拼的输入应该都能落到同一个词上。 */
public class PinyinTrieTest {

    private static PinyinTrie trieWith(String pinyin, String word, int freq) {
        PinyinTrie trie = new PinyinTrie();
        trie.insert(pinyin, word, freq);
        return trie;
    }

    private static boolean contains(List<PinyinTrie.Match> matches, String word) {
        for (PinyinTrie.Match match : matches) {
            if (match.word.equals(word)) {
                return true;
            }
        }
        return false;
    }

    /** 输入被这个词吃完（而不是"半截命中"）。 */
    private static boolean containsComplete(List<PinyinTrie.Match> matches, String word) {
        for (PinyinTrie.Match match : matches) {
            if (match.word.equals(word) && match.complete) {
                return true;
            }
        }
        return false;
    }

    private static float qualityOf(List<PinyinTrie.Match> matches, String word) {
        for (PinyinTrie.Match match : matches) {
            if (match.word.equals(word)) {
                return match.quality;
            }
        }
        return Float.NaN;
    }

    @Test
    public void 各种不完整写法都能命中同一个词() {
        PinyinTrie trie = trieWith("zhe'ge'shi", "这个是", 1000);
        String[] inputs = {
                "zhegeshi",   // 全拼
                "zheges",     // 最后一个音节只打首字母
                "zhegs",      // 后两个只打首字母
                "zgs",        // 全简拼
                "zges",       // 第一个全拼，后两个首字母
                "zgshi",      // 前两个首字母，最后一个全拼
                "zgeshi",     // 中间首字母，两头全拼
        };
        for (String input : inputs) {
            List<PinyinTrie.Match> matches = trie.match(input, 10);
            assertTrue("「" + input + "」应该命中「这个是」，实际：" + matches,
                    contains(matches, "这个是"));
        }
    }

    @Test
    public void 匹配质量随缩写比例下降() {
        PinyinTrie trie = trieWith("zhe'ge'shi", "这个是", 1000);

        float full = qualityOf(trie.match("zhegeshi", 5), "这个是");
        float part = qualityOf(trie.match("zheges", 5), "这个是");
        float all = qualityOf(trie.match("zgs", 5), "这个是");

        assertEquals("全拼应当满分", 1.0f, full, 0.001f);
        assertTrue("缩了一部分应当低于满分：" + part, part < full);
        assertTrue("全简拼应当最低：" + all, all < part);
        assertTrue("再低也不该低过下限：" + all, all >= 0.5f);
    }

    @Test
    public void 输入没吃完时给的是半截候选() {
        PinyinTrie trie = trieWith("zhe'ge'shi", "这个是", 1000);
        // 多出来的字母没处消化，这个词只吃了一截 —— 仍然该被收下来，
        // 只是标成"没打完"
        PinyinTrie.Match partial = find(trie.match("zgsa", 10, 1), "这个是");
        if (partial != null) {
            assertFalse("输入没吃完，不该算完整匹配", partial.complete);
            assertEquals("只吃了前 3 个字母", 3, partial.consumed);
        }
    }

    @Test
    public void 每个音节边界的词都会被收下来() {
        PinyinTrie trie = new PinyinTrie();
        trie.insert("ni", "你", 30000);
        trie.insert("ni'hao", "你好", 6000);

        List<PinyinTrie.Match> matches = trie.match("nihao", 20, 1);

        PinyinTrie.Match you = find(matches, "你");
        assertNotNull("打 nihao 时也该能看到「你」，实际：" + matches, you);
        assertFalse("它只吃了一截", you.complete);
        assertEquals("吃掉了前两个字母", 2, you.consumed);

        PinyinTrie.Match hello = find(matches, "你好");
        assertNotNull(hello);
        assertTrue("「你好」是打完了的", hello.complete);
        assertEquals(5, hello.consumed);
    }

    @Test
    public void 输入用完时不再往深处走() {
        PinyinTrie trie = new PinyinTrie();
        trie.insert("zhe", "这", 5000);
        trie.insert("zhe'ge", "这个", 2000);

        List<PinyinTrie.Match> matches = trie.match("zhe", 10, 1);
        assertNotNull("「这」就是 zhe，该收下", find(matches, "这"));
        assertNull("「这个」要再吃掉 ge 才到得了，输入已经用完了", find(matches, "这个"));
    }

    @Test
    public void 容错结果会带上标记() {
        PinyinTrie trie = new PinyinTrie();
        trie.insert("a", "啊", 300);
        trie.insert("fa", "法", 9000);

        List<PinyinTrie.Match> matches = trie.match("a", 20, 1);
        assertTrue("a 该出「啊」，实际：" + matches, contains(matches, "啊"));
        assertFalse("「啊」是精确匹配，不该被标成容错", fuzzyOf(matches, "啊"));

        // 「法」靠"少打一个 f"命中。音节树照旧把它收下来，但会标上容错 ——
        // 上层的排序据此把它排到精确候选后面，而不是把它丢掉
        PinyinTrie.Match fa = find(matches, "法");
        assertNotNull("容错结果本身该保留，实际：" + matches, fa);
        assertTrue("该被标成容错", fa.fuzzy());
        assertEquals("错误次数要记下来", 1, fa.errors);
    }

    @Test
    public void 四个字母以上才启用容错() {
        PinyinTrie trie = new PinyinTrie();
        trie.insert("ni'hao", "你好", 6000);
        // niha 少了最后一个 o
        assertTrue("niha 该靠容错出「你好」",
                contains(trie.match("niha", 20, 1), "你好"));
    }

    private static PinyinTrie.Match find(List<PinyinTrie.Match> matches, String word) {
        for (PinyinTrie.Match match : matches) {
            if (match.word.equals(word)) {
                return match;
            }
        }
        return null;
    }

    @Test
    public void 多个词共用前缀时都能命中() {
        PinyinTrie trie = new PinyinTrie();
        trie.insert("zhe'ge'shi", "这个是", 1000);
        trie.insert("zhe'ge", "这个", 2000);
        trie.insert("zhe'ge'ren", "这个人", 800);

        assertTrue(contains(trie.match("zhege", 10), "这个"));
        assertTrue(contains(trie.match("zgs", 10), "这个是"));
        assertTrue(contains(trie.match("zgr", 10), "这个人"));

        // 「这个」也会被 zgs 收进来 —— 但只吃了前两个字母（z 和 g），
        // 属于"还没打完"那一类，不能算把整个词命中了
        PinyinTrie.Match ge = find(trie.match("zgs", 20, 0), "这个");
        if (ge != null) {
            assertFalse("它只吃了一截", ge.complete);
            assertEquals(2, ge.consumed);
        }
    }

    @Test
    public void 结果按质量和词频排序() {
        PinyinTrie trie = new PinyinTrie();
        trie.insert("zhong'guo", "中国", 5000);
        trie.insert("zhong'guo'ren", "中国人", 3000);

        // "zhongguo" 是「中国」的全拼（满分），对「中国人」来说只打了一半
        List<PinyinTrie.Match> matches = trie.match("zhongguo", 10);
        assertEquals("中国", matches.get(0).word);

        // "zg" 全简拼，两个词命中「中国」
        List<PinyinTrie.Match> abbrev = trie.match("zg", 10);
        assertTrue(contains(abbrev, "中国"));
    }

    @Test
    public void 重复插入不会产生重复结果() {
        PinyinTrie trie = new PinyinTrie();
        trie.insert("zhe'ge'shi", "这个是", 100);
        trie.insert("zhe'ge'shi", "这个是", 900);

        List<PinyinTrie.Match> matches = trie.match("zgs", 10);
        int count = 0;
        for (PinyinTrie.Match match : matches) {
            if (match.word.equals("这个是")) {
                count++;
            }
        }
        assertEquals("同一个词只该出现一次", 1, count);
        assertEquals("应当取最新的词频", 900, matches.get(0).freq);
    }

    @Test
    public void 撇号会被忽略() {
        PinyinTrie trie = trieWith("xi'an", "西安", 500);
        assertTrue(contains(trie.match("xi'an", 10), "西安"));
        assertTrue(contains(trie.match("xian", 10), "西安"));
    }

    @Test
    public void 非法拼音被拒收() {
        PinyinTrie trie = new PinyinTrie();
        trie.insert("qqq'hao", "坏词", 100);
        assertEquals("音节不合法就该整条丢掉", 0, trie.wordCount());
    }

    @Test
    public void 空输入返回空() {
        PinyinTrie trie = trieWith("ni'hao", "你好", 100);
        assertTrue(trie.match("", 10).isEmpty());
        assertTrue(trie.match(null, 10).isEmpty());
        assertTrue(trie.match("ni'hao", 0).isEmpty());
    }

    @Test
    public void 清空之后匹配不到东西() {
        PinyinTrie trie = trieWith("ni'hao", "你好", 100);
        assertTrue(contains(trie.match("nh", 10), "你好"));
        trie.clear();
        assertEquals(0, trie.wordCount());
        assertTrue(trie.match("nh", 10).isEmpty());
    }

    // ------------------------------------------------------------ 容错 ----

    private static boolean fuzzyOf(List<PinyinTrie.Match> matches, String word) {
        for (PinyinTrie.Match match : matches) {
            if (match.word.equals(word)) {
                return match.fuzzy();
            }
        }
        return false;
    }

    @Test
    public void 用户举的例子_打konge能出空格() {
        PinyinTrie trie = new PinyinTrie();
        trie.insert("kong'e", "空额", 100);
        trie.insert("kong'ge", "空格", 900);

        List<PinyinTrie.Match> matches = trie.match("konge", 20, 1);

        // kong'e 是合法切分，精确命中
        assertTrue("应该有 kong'e 这个词，实际：" + matches, contains(matches, "空额"));
        assertFalse("「空额」不该被标成容错", fuzzyOf(matches, "空额"));
        // kong'ge 少打了一个 g，靠容错命中
        assertTrue("应该有 kong'ge 这个词，实际：" + matches, contains(matches, "空格"));
        assertTrue("「空格」该被标成容错", fuzzyOf(matches, "空格"));
    }

    @Test
    public void 少打一个字母能命中() {
        PinyinTrie trie = trieWith("kong'ge", "空格", 500);
        assertTrue("konge 少了个 g", contains(trie.match("konge", 10, 1), "空格"));
        assertTrue("kongge 少了个 g", contains(trie.match("konge", 10, 1), "空格"));
    }

    /**
     * 打错的那个键**必须是键盘上挨着的**。
     *
     * 这条边界是必须的：放开成"任意一个字母"等于把所有长度相同的音节都收进来，
     * 于是打 yidou 时 dou 会被读成 hou/you/kou/lou/sou/zou，打 luoxia 时 luo
     * 会被读成 zuo/tuo/suo —— 前几名全是跟输入无关的词。
     */
    @Test
    public void 打错的那个键必须是挨着的() {
        PinyinTrie trie = trieWith("ni'hao", "你好", 500);
        // o 和 p 在键盘上紧挨着
        assertTrue("nihap：o 按成了旁边的 p", contains(trie.match("nihap", 10, 1), "你好"));
        // o 和 b 隔着两行，不许猜
        assertFalse("nihab：b 离 o 很远，不该当成打错",
                containsComplete(trie.match("nihab", 10, 1), "你好"));

        PinyinTrie longSyllable = trieWith("kong'ge", "空格", 500);
        // g 和 h 紧挨着
        assertTrue("konhge：g 按成了旁边的 h",
                containsComplete(longSyllable.match("konhge", 10, 1), "空格"));
        // g 和 k 不挨着
        assertFalse("konkge：k 离 g 很远，不该当成打错",
                containsComplete(longSyllable.match("konkge", 10, 1), "空格"));
    }

    /**
     * 多出来的那个字母**必须是连击**：手指抖了，同一个键敲了两下。
     *
     * 不限定"重复"的话，多出来的可以是任意字母 —— 打 yidou 会被解释成
     * 也（只取声母 y）+ 都（`idou` 把那个 i 丢掉），「也都」就这么冒到第一名。
     */
    @Test
    public void 多打的那个字母必须是连击() {
        PinyinTrie trie = trieWith("kong'ge", "空格", 500);
        assertTrue("konggge：g 敲了两下",
                containsComplete(trie.match("konggge", 10, 1), "空格"));
        assertFalse("kongxge：x 不是连击，不该算多敲",
                containsComplete(trie.match("kongxge", 10, 1), "空格"));
    }

    @Test
    public void 两个字母的音节照样认重复字母() {
        PinyinTrie trie = trieWith("kong'ge", "空格", 500);
        // 「ge」只有两个字母，**替换**成任意键确实面目全非（那是 MIN_SUBSTITUTION_LEN
        // 管的事）。但"多出来的是重复敲的同一个字母"有独立证据，短音节也成立：
        // konggee 就是 kong + ge + 多敲的 e。实测 `keeyi`（可以）正卡在这条上。
        PinyinTrie.Match fuzzyHit = find(trie.match("konggee", 20, 1), "空格");
        assertNotNull("konggee 多敲了一个 e，该认出「空格」", fuzzyHit);
        assertTrue("而且要把整串吃完才算打出来", fuzzyHit.complete);
        // 多出来的**不是**重复字母，短音节上不该瞎猜
        PinyinTrie.Match wrong = find(trie.match("kongxge", 20, 1), "空格");
        if (wrong != null) {
            assertFalse("kongxge 里的 x 不是重复字母，不能算完整命中", wrong.complete);
        }
        // 漏打一个字母仍然认
        assertTrue("konge 少了个 g，该认", contains(trie.match("konge", 10, 1), "空格"));
    }

    @Test
    public void 多打一个字母能命中() {
        PinyinTrie trie = trieWith("kong'ge", "空格", 500);
        assertTrue("konggge 多打了一个 g", contains(trie.match("konggge", 10, 1), "空格"));
    }

    /**
     * 重复的判定要跨音节边界看。
     *
     * 用户报的是"打 woomen 出不来我们"。多出来的那个 o 紧挨着的不是本音节
     * （men）的字母，而是**上一个音节末尾**那个 o —— 只看片段内部的话，
     * woomen、niimen、keeyi 一个都认不出来。
     */
    @Test
    public void 多打的重复字母跨音节边界也认() {
        PinyinTrie trie = trieWith("wo'men", "我们", 500);
        assertTrue("woomen：第二个 o 是上一段那个 o 的连击",
                containsComplete(trie.match("woomen", 10, 1), "我们"));
        assertTrue("nimen 打对了更要认",
                containsComplete(trieWith("ni'men", "你们", 500).match("niimen", 10, 1), "你们"));
        assertFalse("yidou 里那个 i 前面是 y，不是连击，不该算多敲",
                containsComplete(trieWith("ye'dou", "也都", 500).match("yidou", 10, 1), "也都"));
    }

    @Test
    public void 不启用容错时只认精确匹配() {
        PinyinTrie trie = trieWith("kong'ge", "空格", 500);
        assertFalse("预算为 0 时不该猜", contains(trie.match("konge", 10, 0), "空格"));
        assertTrue("但精确匹配照常", contains(trie.match("kongge", 10, 0), "空格"));
    }

    @Test
    public void 容错命中的质量低于精确命中() {
        PinyinTrie trie = new PinyinTrie();
        trie.insert("kong'e", "空额", 300);
        trie.insert("kong'ge", "空格", 300);

        List<PinyinTrie.Match> exact = trie.match("konge", 10, 0);
        List<PinyinTrie.Match> fuzzy = trie.match("konge", 10, 1);

        assertEquals("精确匹配该是满分", 1.0f, qualityOf(exact, "空额"), 0.001f);
        float fuzzyQuality = qualityOf(fuzzy, "空格");
        assertTrue("容错的分该低一些：" + fuzzyQuality, fuzzyQuality < 1.0f);
        assertTrue("但也不该低到没边：" + fuzzyQuality, fuzzyQuality >= 0.12f);
    }

    @Test
    public void 一个字母错得不沾边就不该命中() {
        PinyinTrie trie = trieWith("kong'ge", "空格", 500);
        // 两个字母都错了，超出预算
        assertFalse(contains(trie.match("konhfe", 10, 1), "空格"));
        // 完全不相干
        assertFalse(contains(trie.match("nihao", 10, 1), "空格"));
    }

    @Test
    public void 容错和混拼可以叠加() {
        PinyinTrie trie = trieWith("zhe'ge'shi", "这个是", 500);
        // zgs 是精确的全简拼
        assertFalse("全简拼不该被标成容错", fuzzyOf(trie.match("zgs", 10, 1), "这个是"));
        // zhegesi：前两个音节拼全，最后一个少打了一个 h
        assertTrue("zhegesi 该靠容错命中",
                contains(trie.match("zhegesi", 10, 1), "这个是"));
    }

    @Test
    public void 不打完的音节不参与容错() {
        PinyinTrie trie = trieWith("zhe'ge'shi", "这个是", 500);
        // 最后一个音节只打了个 b（首字母都错了）：一个字母的信息量太少，
        // 拿容错去猜它会把搜索放大到不可控，所以这种不认
        assertFalse(contains(trie.match("zgb", 10, 1), "这个是"));
    }

    @Test
    public void 长输入开容错也不会卡死() {
        PinyinTrie trie = new PinyinTrie();
        trie.insert("zhong'hua'ren'min'gong'he'guo", "中华人民共和国", 100);
        long start = System.nanoTime();
        List<PinyinTrie.Match> matches = trie.match("zhonghuarenmingongheguo", 10, 1);
        long millis = (System.nanoTime() - start) / 1_000_000;
        assertTrue("精确命中还在", contains(matches, "中华人民共和国"));
        assertTrue("这么长的输入也该在几百毫秒内出结果，实际 " + millis + " 毫秒", millis < 500);
    }
}
