package com.dsh.pinyinime;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.io.File;
import java.io.RandomAccessFile;

/**
 * 模型文件的"齐了没有"这件事。
 *
 * <p>看起来只是一句 file.exists() 的事，但真正会出问题的是另一种情况：239MB 下
 * 到一半断网，留下一个半截文件。那个文件**在**，加载它却会在 native 层崩掉，
 * Java 这边连个像样的异常都拿不到。所以判据必须是大小完全对得上。
 */
@RunWith(RobolectricTestRunner.class)
public class VoiceModelStoreTest {

    private static Context app() {
        return RuntimeEnvironment.getApplication();
    }

    @Test
    public void 还没有模型时不算就绪() {
        assertFalse(VoiceModelStore.isReady(app()));
    }

    @Test
    public void 下到一半的模型不能算就绪() throws Exception {
        File model = VoiceModelStore.modelFile(app());
        File tokens = VoiceModelStore.tokensFile(app());
        tokens.getParentFile().mkdirs();
        // 模型只下了一小半
        writeSized(model, 1024);
        writeSized(tokens, VoiceModelStore.TOKENS_BYTES);

        assertFalse("半截文件算就绪的话，加载时会在 native 层崩，Java 这边连异常都看不到",
                VoiceModelStore.isReady(app()));
    }

    @Test
    public void 词表缺了也不能算就绪() throws Exception {
        writeSized(VoiceModelStore.modelFile(app()), VoiceModelStore.MODEL_BYTES);
        // 词表没下
        assertFalse(VoiceModelStore.isReady(app()));
    }

    @Test
    public void 两个文件大小都对才算就绪() throws Exception {
        writeSized(VoiceModelStore.modelFile(app()), VoiceModelStore.MODEL_BYTES);
        writeSized(VoiceModelStore.tokensFile(app()), VoiceModelStore.TOKENS_BYTES);

        assertTrue(VoiceModelStore.isReady(app()));
    }

    @Test
    public void 清空之后重新变成不就绪() throws Exception {
        writeSized(VoiceModelStore.modelFile(app()), VoiceModelStore.MODEL_BYTES);
        writeSized(VoiceModelStore.tokensFile(app()), VoiceModelStore.TOKENS_BYTES);
        assertTrue(VoiceModelStore.isReady(app()));

        VoiceModelStore.clear(app());
        assertFalse("清空之后应该回到没下载的状态", VoiceModelStore.isReady(app()));
    }

    @Test
    public void 模型放在应用私有目录里() {
        File dir = VoiceModelStore.dir(app());
        assertTrue("模型不能放公共存储：239MB 不需要存储权限",
                dir.getAbsolutePath().startsWith(app().getFilesDir().getAbsolutePath()));
    }

    /** 快速造一个指定长度的文件。用 setLength 而不是真写，239MB 真写太慢。 */
    private static void writeSized(File file, long bytes) throws Exception {
        File parent = file.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        RandomAccessFile raf = new RandomAccessFile(file, "rw");
        try {
            raf.setLength(bytes);
        } finally {
            raf.close();
        }
    }
}
