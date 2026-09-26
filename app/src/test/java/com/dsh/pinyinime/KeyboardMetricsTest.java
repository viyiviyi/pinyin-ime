package com.dsh.pinyinime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 键盘高度的换算。这块是纯算术，不碰 Android，所以单独测。
 *
 * 要盯住的是"拖动"和"五档"这两件事同时在：拖动时进度和缩放要能来回换算，
 * 松手时又要稳稳落到某一档上。
 */
public class KeyboardMetricsTest {

    @Test
    public void 五档按高度递增排列() {
        assertEquals(5, KeyboardMetrics.stepCount());
        float previous = 0f;
        for (int i = 0; i < KeyboardMetrics.stepCount(); i++) {
            float scale = KeyboardMetrics.scaleForStep(i);
            assertTrue("第 " + i + " 档该比上一档高", scale > previous);
            previous = scale;
        }
    }

    @Test
    public void 默认档是标准() {
        assertEquals("标准", KeyboardMetrics.labelForStep(KeyboardMetrics.DEFAULT_STEP));
        assertEquals(1.0f,
                KeyboardMetrics.scaleForStep(KeyboardMetrics.DEFAULT_STEP), 0.001f);
    }

    @Test
    public void 拖动松手会吸附到最近的档() {
        // 只比标准高一点点，该吸回标准
        assertEquals(KeyboardMetrics.scaleForStep(2), KeyboardMetrics.snap(1.02f), 0.001f);
        // 明显更大，吸到"高"
        assertEquals(KeyboardMetrics.scaleForStep(3), KeyboardMetrics.snap(1.20f), 0.001f);
        // 贴着下限，吸到"很矮"
        assertEquals(KeyboardMetrics.scaleForStep(0), KeyboardMetrics.snap(0.71f), 0.001f);
    }

    @Test
    public void 吸附之后一定落在某个档位上() {
        for (int progress = 0; progress <= KeyboardMetrics.PROGRESS_MAX; progress++) {
            float snapped = KeyboardMetrics.snap(KeyboardMetrics.scaleFromProgress(progress));
            assertEquals("进度 " + progress + " 吸附之后该正好是某一档",
                    0f, snapped - KeyboardMetrics.scaleForStep(KeyboardMetrics.nearestStep(snapped)),
                    0.0001f);
        }
    }

    @Test
    public void 进度和缩放能来回换算() {
        for (int progress = 0; progress <= KeyboardMetrics.PROGRESS_MAX; progress += 5) {
            float scale = KeyboardMetrics.scaleFromProgress(progress);
            assertEquals("进度 " + progress + " 换算回来该是它自己",
                    progress, KeyboardMetrics.progressFromScale(scale));
        }
    }

    @Test
    public void 拖动范围盖得住全部五档() {
        float min = KeyboardMetrics.scaleFromProgress(0);
        float max = KeyboardMetrics.scaleFromProgress(KeyboardMetrics.PROGRESS_MAX);
        assertTrue("下限该不高于最矮那档", min <= KeyboardMetrics.scaleForStep(0));
        assertTrue("上限该不低于最高那档",
                max >= KeyboardMetrics.scaleForStep(KeyboardMetrics.stepCount() - 1));
    }

    @Test
    public void 存坏的高度会被拉回合法范围() {
        float standard = KeyboardMetrics.scaleForStep(KeyboardMetrics.DEFAULT_STEP);
        assertEquals("NaN 该退回默认", standard, KeyboardMetrics.sanitize(Float.NaN), 0.001f);
        assertEquals("0 该退回默认", standard, KeyboardMetrics.sanitize(0f), 0.001f);
        assertEquals("过大该削到上限",
                KeyboardMetrics.MAX_SCALE, KeyboardMetrics.sanitize(99f), 0.001f);
        assertEquals("过小该抬到下限",
                KeyboardMetrics.MIN_SCALE, KeyboardMetrics.sanitize(0.01f), 0.001f);
    }

    @Test
    public void 描述文字带档位名和百分比() {
        String text = KeyboardMetrics.describe(1.0f);
        assertTrue(text, text.contains("标准"));
        assertTrue(text, text.contains("100%"));
    }
}
