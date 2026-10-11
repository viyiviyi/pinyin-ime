package com.dsh.pinyinime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.StringReader;
import java.io.StringWriter;

/**
 * 剪贴板历史。也是纯逻辑，单独测。
 *
 * 最要紧的一条是"一条记录不能变成两行" —— 复制的文本里带换行太常见了
 * （复制一段代码、一段聊天记录都会带上），落盘格式要是没转义，
 * 再读回来就会被拆成好几条，粘出去的东西是残缺的。
 */
public class ClipboardHistoryTest {

    @Test
    public void 最新复制的排在最前面() {
        ClipboardHistory history = new ClipboardHistory();
        history.add("第一段");
        history.add("第二段");
        assertEquals("第二段", history.get(0));
        assertEquals("第一段", history.get(1));
    }

    @Test
    public void 重复内容会被提到最前而不是留两份() {
        ClipboardHistory history = new ClipboardHistory();
        history.add("甲");
        history.add("乙");
        history.add("甲");
        assertEquals("重复的不该占两个位置", 2, history.size());
        assertEquals("甲", history.get(0));
    }

    @Test
    public void 空白内容不进历史() {
        ClipboardHistory history = new ClipboardHistory();
        history.add(null);
        history.add("");
        history.add("   ");
        assertTrue("复制个空白不该占地方", history.isEmpty());
    }

    @Test
    public void 超过上限会丢掉最旧的() {
        ClipboardHistory history = new ClipboardHistory();
        for (int i = 0; i < ClipboardHistory.MAX_ENTRIES + 10; i++) {
            history.add("第" + i + "条");
        }
        assertEquals(ClipboardHistory.MAX_ENTRIES, history.size());
        assertEquals("最新的还在", "第" + (ClipboardHistory.MAX_ENTRIES + 9) + "条",
                history.get(0));
    }

    @Test
    public void 换行不会把一条记录拆成两条() throws Exception {
        ClipboardHistory history = new ClipboardHistory();
        history.add("第一行\n第二行\t带制表符\\和反斜杠");

        StringWriter writer = new StringWriter();
        history.save(writer);
        assertFalse("存下来该只有一行，实际：" + writer,
                writer.toString().trim().contains("\n"));

        ClipboardHistory restored = new ClipboardHistory();
        restored.load(new StringReader(writer.toString()));
        assertEquals("读回来该还是一条", 1, restored.size());
        assertEquals("第一行\n第二行\t带制表符\\和反斜杠", restored.get(0));
    }

    @Test
    public void 存盘读回顺序不变() throws Exception {
        ClipboardHistory history = new ClipboardHistory();
        history.add("早");
        history.add("晚");
        StringWriter writer = new StringWriter();
        history.save(writer);

        ClipboardHistory restored = new ClipboardHistory();
        restored.load(new StringReader(writer.toString()));
        assertEquals(2, restored.size());
        assertEquals("晚", restored.get(0));
        assertEquals("早", restored.get(1));
    }

    @Test
    public void 清空之后是干净的() {
        ClipboardHistory history = new ClipboardHistory();
        history.add("甲");
        history.clear();
        assertTrue(history.isEmpty());
        assertEquals(0, history.size());
    }

    // --------------------------------------------------------------- 收藏 ----

    @Test
    public void 收藏按收藏的先后排在最前() {
        ClipboardHistory history = new ClipboardHistory();
        history.add("甲");
        history.add("乙");
        history.add("丙");

        history.favorite("甲");
        history.favorite("丙");

        // 后收藏的在前 —— 和"最新复制在最前"是同一个直觉
        assertEquals(java.util.Arrays.asList("丙", "甲"), history.favorites());
        assertTrue(history.isFavorite("甲"));
        assertFalse("没收藏的不该混进来", history.isFavorite("乙"));
        // 收藏不动历史：历史还是按复制时间倒序
        assertEquals("丙", history.get(0));
        assertEquals(3, history.size());
    }

    @Test
    public void 收藏不重复加() {
        ClipboardHistory history = new ClipboardHistory();
        history.favorite("甲");
        history.favorite("甲");
        assertEquals("同一条收藏两次还是一条", 1, history.favoriteCount());
    }

    @Test
    public void 历史满了也不会把收藏挤掉() {
        ClipboardHistory history = new ClipboardHistory();
        history.add("要被收藏的那条");
        history.favorite("要被收藏的那条");

        // 再复制一大堆，把历史撑爆
        for (int i = 0; i < ClipboardHistory.MAX_ENTRIES + 5; i++) {
            history.add("后来说的第" + i + "条");
        }
        assertFalse("历史里确实已经没有它了",
                history.entries().contains("要被收藏的那条"));
        assertTrue("收藏是用户主动挑的，不能被历史淘汰连带清掉",
                history.isFavorite("要被收藏的那条"));
    }

    @Test
    public void 取消收藏只从收藏里拿掉历史不动() {
        ClipboardHistory history = new ClipboardHistory();
        history.add("甲");
        history.favorite("甲");
        assertTrue(history.unfavorite("甲"));
        assertFalse(history.isFavorite("甲"));
        assertTrue("历史里那条还在", history.entries().contains("甲"));
        assertFalse("没收藏过的取消不掉", history.unfavorite("从没收藏过"));
    }

    @Test
    public void 置顶是把条目挪到最前面而不是打标记() {
        ClipboardHistory history = new ClipboardHistory();
        history.add("甲");
        history.add("乙");
        history.add("丙");
        history.favorite("甲");
        history.favorite("乙");
        history.favorite("丙");
        assertEquals(java.util.Arrays.asList("丙", "乙", "甲"), history.favorites());

        // 收藏里把最后一条置顶
        assertTrue(history.moveFavoriteToTop("甲"));
        assertEquals("置顶之后它排第一", "甲", history.favorites().get(0));
        assertEquals(java.util.Arrays.asList("甲", "丙", "乙"), history.favorites());

        // 历史里也一样
        assertTrue(history.moveEntryToTop("甲"));
        assertEquals("甲", history.get(0));
    }

    // --------------------------------------------------------------- 编辑 ----

    @Test
    public void 编辑一条时两个名单一起改() {
        ClipboardHistory history = new ClipboardHistory();
        history.add("甲");
        history.add("乙");
        history.favorite("甲");

        assertTrue(history.edit("甲", "甲改过"));
        assertTrue("历史里改了", history.entries().contains("甲改过"));
        assertTrue("收藏里也改了（同一条内容不该留下两个版本）",
                history.isFavorite("甲改过"));
        assertFalse(history.isFavorite("甲"));
    }

    @Test
    public void 编辑保持原来的位置不跳到最前() {
        ClipboardHistory history = new ClipboardHistory();
        history.add("早");
        history.add("中");
        history.add("晚");
        history.edit("早", "早改过");
        // 编辑是改内容，不是"又用了一次"
        assertEquals("晚", history.get(0));
        assertEquals("早改过", history.get(2));
    }

    @Test
    public void 编辑成空白会被拒绝() {
        ClipboardHistory history = new ClipboardHistory();
        history.add("甲");
        assertFalse(history.edit("甲", "   "));
        assertFalse(history.edit("甲", null));
        assertTrue("原内容不该被改坏", history.entries().contains("甲"));
    }

    @Test
    public void 编辑成已经存在的内容会并成一条() {
        ClipboardHistory history = new ClipboardHistory();
        history.add("甲");
        history.add("乙");
        history.edit("甲", "乙");
        assertEquals("并成一条，不留两个一样的", 1, history.size());
        assertEquals("乙", history.get(0));
    }

    /**
     * 落盘被放在后台线程（见 {@code PinyinInputMethod.saveNow}），而主线程随时
     * 可能因为用户又复制了一段东西往名单里写。遍历的过程中被改写不许抛异常 ——
     * 1.0.73 的崩溃日志就是同一个毛病（那次炸在用户词库上）。
     */
    @Test
    public void 落盘途中剪贴板还在加内容不许抛异常() throws Exception {
        ClipboardHistory history = new ClipboardHistory();
        history.add("甲");
        history.add("乙");

        int[] calls = {0};
        java.io.Writer mutating = new java.io.Writer() {
            @Override
            public void write(char[] cbuf, int off, int len) {
                if (calls[0]++ == 0) {
                    history.add("落盘期间新复制的一段");
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };

        history.save(mutating);
        assertTrue("回调没被调用过，这条测试没盖住目标路径", calls[0] >= 2);
        assertEquals("落盘期间新复制的那条应当照常记下", 3, history.size());
    }

    @Test
    public void 收藏落盘途中被改动不许抛异常() throws Exception {
        ClipboardHistory history = new ClipboardHistory();
        history.favorite("甲");
        history.favorite("乙");

        int[] calls = {0};
        java.io.Writer mutating = new java.io.Writer() {
            @Override
            public void write(char[] cbuf, int off, int len) {
                if (calls[0]++ == 0) {
                    history.favorite("落盘期间新收藏的一条");
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };

        history.saveFavorites(mutating);
        assertTrue("回调没被调用过，这条测试没盖住目标路径", calls[0] >= 2);
        assertEquals("落盘期间新收藏的那条应当照常记下", 3, history.favoriteCount());
    }

    @Test
    public void 收藏能存盘读回且顺序不变() throws Exception {
        ClipboardHistory history = new ClipboardHistory();
        history.favorite("第一");
        history.favorite("带\n换行的");
        StringWriter writer = new StringWriter();
        history.saveFavorites(writer);

        ClipboardHistory restored = new ClipboardHistory();
        restored.loadFavorites(new StringReader(writer.toString()));
        assertEquals(2, restored.favoriteCount());
        assertEquals("带\n换行的", restored.favorites().get(0));
        assertEquals("第一", restored.favorites().get(1));
    }
}
