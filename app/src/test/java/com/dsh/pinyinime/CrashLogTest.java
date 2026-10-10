package com.dsh.pinyinime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * 崩溃日志的测试。
 *
 * 这套东西的价值全在"真出事的时候它在不在" —— 平时谁也不会去看它，所以只能用
 * 测试把几件硬事实钉住：崩了会落一份文件、文件里有关键信息、能原样读回来导出、
 * 能清空、不会无限增长。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class CrashLogTest {

    private Application app;

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        CrashLog.clear(app);
    }

    @Test
    public void 崩溃会留下一份现场() throws Exception {
        CrashLog.record(app, Thread.currentThread(),
                new IllegalStateException("测试用的崩溃"));

        assertEquals("该留下一份日志", 1, CrashLog.count(app));

        String text = CrashLog.readAll(app);
        assertTrue("要有异常本身：" + text, text.contains("测试用的崩溃"));
        assertTrue("要有异常类型：" + text, text.contains("IllegalStateException"));
        assertTrue("要有线程名：" + text, text.contains("线程:"));
        assertTrue("要有版本号：" + text, text.contains("版本:"));
        assertTrue("要有机型信息：" + text, text.contains("设备:"));
        // 布局诊断那一段是排查"横屏没铺满"这类问题的唯一线索，必须在
        assertTrue("要有屏幕尺寸：" + text, text.contains("屏幕:"));
        assertTrue("要有方向：" + text, text.contains("方向:"));
    }

    @Test
    public void 导出的是能被读回来的文本() throws Exception {
        CrashLog.record(app, Thread.currentThread(), new RuntimeException("第一条"));
        CrashLog.record(app, Thread.currentThread(), new RuntimeException("第二条"));

        String text = CrashLog.readAll(app);
        assertTrue("两条都要在里面：" + text, text.contains("第一条"));
        assertTrue("两条都要在里面：" + text, text.contains("第二条"));
        assertTrue("该有分隔用的文件名：" + text, text.contains("====="));
    }

    @Test
    public void 清空之后就没有了() throws Exception {
        CrashLog.record(app, Thread.currentThread(), new RuntimeException("待会儿删掉"));
        assertEquals(1, CrashLog.count(app));

        CrashLog.clear(app);
        assertEquals(0, CrashLog.count(app));
        assertFalse("读出来也该是空的", CrashLog.readAll(app).contains("待会儿删掉"));
    }

    @Test
    public void 最多只留五份() throws Exception {
        // 同一秒里连着崩七次 —— 时间戳一样，只有序号能避免互相覆盖
        for (int i = 0; i < 7; i++) {
            CrashLog.record(app, Thread.currentThread(), new RuntimeException("第 " + i + " 次"));
        }
        assertEquals("超过上限要淘汰最旧的", 5, CrashLog.count(app));
        String text = CrashLog.readAll(app);
        assertTrue("最近一次必须在：" + text, text.contains("第 6 次"));
        assertFalse("最旧的该被淘汰了", text.contains("第 0 次"));
    }

    @Test
    public void 诊断快照里带上窗口几何() {
        // 没有崩溃时也能导出一份当前状态 —— 布局类的问题是"不崩但不对"
        String snapshot = CrashLog.snapshot(app);
        assertTrue("要有版本：" + snapshot, snapshot.contains("版本:"));
        assertTrue("要有屏幕：" + snapshot, snapshot.contains("屏幕:"));
        assertTrue("要有方向：" + snapshot, snapshot.contains("方向:"));
    }
}
