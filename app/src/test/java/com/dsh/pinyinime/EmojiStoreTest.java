package com.dsh.pinyinime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.List;

/**
 * 表情面板的数据层：颜文字能存能读、内置的删不掉。
 *
 * <p>单独一个类而不是并进 PinyinImeAndroidTest：这些断言不需要起输入法服务（那要
 * 加载整套引擎、每条测试几十秒），直接拿 Application 当 Context 就够了。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30)
public class EmojiStoreTest {

    private Application app() {
        return RuntimeEnvironment.getApplication();
    }

    @Test
    public void 自己加的颜文字能存能读() {
        Application app = app();
        int before = EmojiStore.kaomoji(app).size();

        EmojiStore.addKaomoji(app, "(=^･ω･^=)");
        List<String> after = EmojiStore.kaomoji(app);
        assertEquals("加一条该多一个", before + 1, after.size());
        assertTrue("新加的该在列表里", after.contains("(=^･ω･^=)"));
        assertFalse("自己加的不会被当成内置的", EmojiStore.isBuiltinKaomoji("(=^･ω･^=)"));

        // 再加一遍不该重复
        EmojiStore.addKaomoji(app, "(=^･ω･^=)");
        assertEquals("重复添加不新增", before + 1, EmojiStore.kaomoji(app).size());

        // 空白不算一条
        EmojiStore.addKaomoji(app, "   ");
        assertEquals("空白不新增", before + 1, EmojiStore.kaomoji(app).size());

        EmojiStore.removeKaomoji(app, "(=^･ω･^=)");
        assertEquals("删掉之后回到原数", before, EmojiStore.kaomoji(app).size());
    }

    @Test
    public void 内置颜文字不跟着自定义一起删() {
        Application app = app();
        String builtin = EmojiStore.kaomoji(app).get(0);
        assertTrue(EmojiStore.isBuiltinKaomoji(builtin));

        EmojiStore.removeKaomoji(app, builtin);
        assertTrue("内置的不该被删掉", EmojiStore.kaomoji(app).contains(builtin));
    }
}
