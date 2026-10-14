package com.dsh.pinyin.engine;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@link SentenceRules} 的行为测试。
 *
 * 每一条都对着 {@code tools/dict/build_corpus.py} 的 {@code split_sentences()} 写，
 * 两边必须是同一条规则 —— 语料那边改了一处、这边没跟上，症状是"模型好像变笨了"，
 * 不是报错。
 *
 * <p>注意两处容易写错的地方：
 * <ul>
 *   <li>累计门槛（{@code total}）只数字，**不含片段之间的空格**；</li>
 *   <li>收句时的长度判断用的是 {@code String.join(" ", buf)} 的长度，**含空格**。</li>
 * </ul>
 * 这是照搬 Python 那边的写法（{@code total += len(piece)} 与 {@code len(' '.join(buf))}），
 * 不是笔误；改这里会让语料重新生成后与现有文件不再逐字节相同。
 */
public class SentenceRulesTest {

    /** 造 n 个汉字，用来精确控制字数。 */
    private static String han(int n) {
        String base = "甲乙丙丁戊己庚辛壬癸子丑寅卯辰巳午未申酉戌亥";
        StringBuilder sb = new StringBuilder();
        while (sb.length() < n) {
            sb.append(base);
        }
        return sb.substring(0, n);
    }

    @Test
    public void 累计不到十五字时边界不断开() {
        String text = han(8) + " " + han(10);
        List<String> out = SentenceRules.split(text);
        assertEquals("8 字处那个逗号不算边界，整段合成一句：" + out, 1, out.size());
        assertEquals(text, out.get(0));
    }

    @Test
    public void 累计到十五字时边界就断开() {
        String first = han(15);
        List<String> out = SentenceRules.split(first + " " + han(7));
        assertEquals("15 字之后遇到边界要收一句，尾巴 7 字不够格：" + out, 1, out.size());
        assertEquals(first, out.get(0));
    }

    @Test
    public void 没有边界又超过上限的整段丢掉() {
        assertEquals("60 字一个边界都没有 → 整段丢", 0, SentenceRules.split(han(60)).size());
    }

    @Test
    public void 恰好五十字保留五十一字丢掉() {
        assertEquals("恰好 50 保留", 1, SentenceRules.split(han(50)).size());
        assertEquals("51 丢掉", 0, SentenceRules.split(han(51)).size());
    }

    @Test
    public void 末尾不足十五字丢掉恰好十五字收下() {
        assertEquals("末尾 14 字不算一句", 0, SentenceRules.split(han(14)).size());
        assertEquals("末尾 15 字收下", 1, SentenceRules.split(han(15)).size());
    }

    @Test
    public void 换行与空格都算边界也是输入单元的结束() {
        // 两行、每行 15 字 → 两句；行尾终止累计，但够不够格仍由 MIN_LEN 判
        assertEquals(2, SentenceRules.split(han(15) + "\n" + han(15)).size());
        // 两行、每行 14 字 → 都不到 15，都不算一句
        assertEquals(0, SentenceRules.split(han(14) + "\n" + han(14)).size());
        // 制表符和空格一样是边界
        assertEquals(2, SentenceRules.split(han(15) + "\t" + han(15)).size());
    }

    @Test
    public void 行尾只终止累计不降低门槛() {
        // 15 + 空格 + 15：第一段收一句，末尾那段也够 15 → 两句
        List<String> out = SentenceRules.split(han(15) + " " + han(15));
        assertEquals(2, out.size());
        assertEquals(han(15), out.get(0));
        assertEquals(han(15), out.get(1));
    }

    @Test
    public void recent取最后三句且顺序不变() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 5; i += 1) {
            if (i > 0) {
                sb.append(' ');
            }
            sb.append(han(15));
        }
        List<String> all = SentenceRules.split(sb.toString());
        assertEquals("先确认切出 5 句：" + all, 5, all.size());

        List<String> last3 = SentenceRules.recent(sb.toString(), 3);
        assertEquals(3, last3.size());
        assertEquals(all.get(2), last3.get(0));
        assertEquals(all.get(3), last3.get(1));
        assertEquals(all.get(4), last3.get(2));
    }

    @Test
    public void recent的边界情形() {
        assertTrue(SentenceRules.recent(han(15), 0).isEmpty());
        assertTrue(SentenceRules.recent("", 3).isEmpty());
        assertTrue(SentenceRules.recent(null, 3).isEmpty());
        assertEquals(1, SentenceRules.recent(han(15), 3).size());
        assertEquals(1, SentenceRules.recent(han(15), 99).size());
    }

    @Test
    public void 边界字符集与语料侧一致() {
        assertEquals("，。！？；：、…,.!?;:", SentenceRules.BOUNDARY);
        for (char ch : SentenceRules.BOUNDARY.toCharArray()) {
            assertTrue(ch + " 应当是边界", SentenceRules.isBoundary(ch));
        }
        // 这些夹在整体里面，不能当边界
        for (char ch : "()（）《》“”‘’【】".toCharArray()) {
            assertTrue(ch + " 不应当是边界", !SentenceRules.isBoundary(ch));
        }
    }

    @Test
    public void 窗口上下限常量() {
        assertEquals(15, SentenceRules.MIN_LEN);
        assertEquals(50, SentenceRules.MAX_LEN);
    }
}
