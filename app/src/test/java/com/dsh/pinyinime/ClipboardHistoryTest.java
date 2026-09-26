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
}
