package com.dsh.pinyinime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.net.Uri;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.FileOutputStream;
import java.util.List;

/**
 * 表情面板的数据层：颜文字能存能读、表情包文件能列能删、content URI 拼得对。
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

    @Test
    public void 表情包文件列得出来也删得掉() throws Exception {
        Application app = app();
        File dir = EmojiStore.stickerDir(app);
        File file = new File(dir, "test_sticker.png");
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(new byte[]{(byte) 0x89, 'P', 'N', 'G'});
        }

        EmojiStore.addSticker(app, file.getName());
        List<File> files = EmojiStore.stickers(app);
        assertTrue("该列出来", files.contains(file));

        // 文件被删掉之后，列表里也不该再留着这条死记录
        EmojiStore.removeSticker(app, file);
        assertFalse("删掉之后不该还在", EmojiStore.stickers(app).contains(file));
        assertFalse("文件本身也该没了", file.exists());
    }

    @Test
    public void 表情包的content地址拼得对() {
        File file = new File("/tmp/中文.png");
        Uri uri = StickerProvider.uriFor(file);
        assertEquals(StickerProvider.AUTHORITY, uri.getAuthority());
        assertEquals("最后一段该是文件名", "中文.png", uri.getLastPathSegment());
    }
}
