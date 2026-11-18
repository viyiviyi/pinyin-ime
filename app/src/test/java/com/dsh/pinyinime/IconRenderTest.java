package com.dsh.pinyinime;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.View;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;

/**
 * 把自绘的图标渲染成图片，好拿眼睛过一遍。
 *
 * 图标是代码画出来的，光靠单元测试只能证明"画了"，证明不了"像"。这个测试
 * 用 Robolectric 的原生渲染模式（真的走 Skia）把图存到 build 下，改完图标
 * 翻出来看一眼就行，不用装到手机上。
 */
@RunWith(RobolectricTestRunner.class)
// 按真机的密度渲染。默认是 mdpi（1dp = 1px），画出来所有东西都挤成一团，
// 拿那种图判断"好不好看"会得出完全错误的结论。
@Config(sdk = 34, qualifiers = "xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class IconRenderTest {

    @Test
    public void 渲染三个图标() throws Exception {
        int size = 140;
        int gap = 40;
        int width = size * 3 + gap * 4;
        int height = size + gap * 2;

        for (int dark = 0; dark <= 1; dark++) {
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            canvas.drawColor(dark == 1 ? 0xFF202124 : 0xFFF6F7F9);
            for (int i = 0; i < 3; i++) {
                Drawable icon = ImeIcons.of(i, dark == 1 ? 0xFFE8EAED : 0xFF202124, size);
                int left = gap + i * (size + gap);
                icon.setBounds(left, gap, left + size, gap + size);
                icon.draw(canvas);
            }
            write(bitmap, dark == 1 ? "build/icons-dark.png" : "build/icons-light.png");
        }
    }

    @Test
    public void 渲染整条候选栏() throws Exception {
        ImeTheme theme = ImeTheme.of(ImeTheme.LIGHT);
        PinyinInputMethod service =
                Robolectric.buildService(PinyinInputMethod.class).create().get();
        View top = service.onCreateInputView();
        // 等引擎就绪：加载完之后左边那条状态提示会收起来，这一排才是它平时的样子
        waitForEngine(service);
        renderTopBar(top, theme, "build/topbar-light.png");
    }

    @Test
    public void 渲染带联想词的候选栏() throws Exception {
        ImeTheme theme = ImeTheme.of(ImeTheme.LIGHT);
        PinyinInputMethod service =
                Robolectric.buildService(PinyinInputMethod.class).create().get();
        View top = service.onCreateInputView();
        waitForEngine(service);
        service.setPreviousWordForTest("今天");
        renderTopBar(top, theme, "build/topbar-suggestions.png");
    }

    @Test
    public void 渲染带拼音候选的候选栏() throws Exception {
        ImeTheme theme = ImeTheme.of(ImeTheme.LIGHT);
        PinyinInputMethod service =
                Robolectric.buildService(PinyinInputMethod.class).create().get();
        View top = service.onCreateInputView();
        waitForEngine(service);
        for (char c : "nihao".toCharArray()) {
            service.onLetter(c);
        }
        renderTopBar(top, theme, "build/topbar-candidates.png");
    }

    @Test
    public void 渲染键盘的各个页面() throws Exception {
        KeyboardView keyboard = new KeyboardView(
                org.robolectric.RuntimeEnvironment.getApplication());

        renderKeyboard(keyboard, "build/keyboard-letters.png");

        // 英文模式也要看一眼：两层的全半角正好是反过来的（中文上全下半、英文上半下全），
        // 提示的位置也换了一批（下滑提示只在"换了另一个字符"的键上）
        keyboard.setEnglish(true);
        renderKeyboard(keyboard, "build/keyboard-letters-english.png");
        keyboard.setEnglish(false);

        keyboard.setPage(KeyboardView.PAGE_GRID);
        renderKeyboard(keyboard, "build/keyboard-grid-numbers.png");

        // tab 一列只摆得下四个（数字/最近/常用/中文），后面的得先把这一列往上滚 ——
        // 不然渲染出来是"选中了一个看不见的 tab"那种莫名其妙的样子
        tap(keyboard, keyboard.centerXForTest("常用"), keyboard.centerYForTest("常用"));
        renderKeyboard(keyboard, "build/keyboard-grid-common.png");

        tap(keyboard, keyboard.centerXForTest("中文"), keyboard.centerYForTest("中文"));
        renderKeyboard(keyboard, "build/keyboard-grid-chinese.png");

        dragVertical(keyboard, keyboard.centerXForTest("数字"), 400, 230);
        tap(keyboard, keyboard.centerXForTest("英文"), keyboard.centerYForTest("英文"));
        renderKeyboard(keyboard, "build/keyboard-grid-english.png");

        dragVertical(keyboard, keyboard.centerXForTest("数字"), 400, 230);
        tap(keyboard, keyboard.centerXForTest("括号"), keyboard.centerYForTest("括号"));
        renderKeyboard(keyboard, "build/keyboard-grid-bracket.png");
    }

    /** 在 tab 那一列上往下拖，把它滚上来。 */
    private static void dragVertical(View view, float x, float fromY, float toY) {
        long t = android.os.SystemClock.uptimeMillis();
        view.dispatchTouchEvent(android.view.MotionEvent.obtain(
                t, t, android.view.MotionEvent.ACTION_DOWN, x, fromY, 0));
        view.dispatchTouchEvent(android.view.MotionEvent.obtain(
                t, t + 30, android.view.MotionEvent.ACTION_MOVE, x, (fromY + toY) / 2f, 0));
        view.dispatchTouchEvent(android.view.MotionEvent.obtain(
                t, t + 60, android.view.MotionEvent.ACTION_MOVE, x, toY, 0));
        view.dispatchTouchEvent(android.view.MotionEvent.obtain(
                t, t + 90, android.view.MotionEvent.ACTION_UP, x, toY, 0));
    }

    /**
     * 把不同尺寸的图标放进同样大小的"按钮"里排一排，看哪个比例顺眼。
     *
     * 按钮按真机的样子来：候选栏 46dp 高、上下各留 5dp，所以按钮本身 36dp 高。
     */
    @Test
    public void 渲染不同尺寸的图标做对比() throws Exception {
        int[] sizes = {10, 14, 18, 22, 26};
        int buttonWidth = 54;
        int buttonHeight = 36;
        int gap = 10;
        int scale = 4;

        int width = (buttonWidth + gap) * sizes.length + gap;
        int height = buttonHeight + gap * 2 + 16;

        Bitmap bitmap = Bitmap.createBitmap(width * scale, height * scale,
                Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.drawColor(0xFFF6F7F9);
        canvas.scale(scale, scale);

        Paint box = new Paint(Paint.ANTI_ALIAS_FLAG);
        box.setColor(0xFFFFFFFF);
        Paint caption = new Paint(Paint.ANTI_ALIAS_FLAG);
        caption.setColor(0xFF202124);
        caption.setTextSize(9);
        caption.setTextAlign(Paint.Align.CENTER);

        for (int i = 0; i < sizes.length; i++) {
            float left = gap + i * (buttonWidth + gap);
            float top = gap;
            canvas.drawRoundRect(new RectF(left, top, left + buttonWidth, top + buttonHeight),
                    8, 8, box);

            Drawable icon = ImeIcons.of(ImeIcons.GEAR, 0xFF5F6368, sizes[i]);
            icon.setBounds(0, 0, sizes[i], sizes[i]);
            canvas.save();
            canvas.translate(left + (buttonWidth - sizes[i]) / 2f,
                    top + (buttonHeight - sizes[i]) / 2f);
            icon.draw(canvas);
            canvas.restore();

            canvas.drawText(sizes[i] + "dp", left + buttonWidth / 2f,
                    top + buttonHeight + 11, caption);
        }
        write(bitmap, "build/icon-sizes.png");
    }

    @Test
    public void 渲染各个面板() throws Exception {
        ImeTheme theme = ImeTheme.of(ImeTheme.LIGHT);
        PinyinInputMethod service =
                Robolectric.buildService(PinyinInputMethod.class).create().get();
        service.onCreateInputView();

        service.clickToolForTest("光标");
        renderPanel(service, theme, "build/panel-cursor.png");

        service.clickToolForTest("返回键盘");
        service.clickToolForTest("设置");
        renderPanel(service, theme, "build/panel-settings.png");
    }

    private static void renderPanel(PinyinInputMethod service, ImeTheme theme, String path)
            throws Exception {
        View area = service.keyboardAreaForTest();
        int width = 1080;
        area.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int height = Math.max(area.getMeasuredHeight(), 1);
        area.layout(0, 0, width, height);

        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.drawColor(theme.panelBackground);
        area.draw(canvas);
        write(bitmap, path);
    }

    /**
     * 把光标面板每个键量出来的 dp 写进报告。
     *
     * 渲染图只能看个大概，具体是 54dp 还是 38dp 得量。这份报告就是"没有真机时
     * 怎么判断大小合理"的答案。
     */
    @Test
    public void 导出光标面板的键尺寸() throws Exception {
        PinyinInputMethod service =
                Robolectric.buildService(PinyinInputMethod.class).create().get();
        service.onCreateInputView();
        service.clickToolForTest("光标");

        View area = service.keyboardAreaForTest();
        int width = 1080;
        area.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int height = area.getMeasuredHeight();
        area.layout(0, 0, width, height);

        java.util.Map<String, int[]> sizes = service.keyboardAreaSizesForTest();
        StringBuilder sb = new StringBuilder();
        sb.append("光标面板 @ 360dp 宽（xxhdpi，1080px）\n");
        sb.append("整页高度 ").append(height / 3).append("dp");
        sb.append("（字母键盘 4 行约 ").append(4 * 46).append("dp 作参照）\n\n");
        sb.append("键        宽 x 高 (dp)\n");
        for (java.util.Map.Entry<String, int[]> entry : sizes.entrySet()) {
            sb.append(String.format("%-8s %3d x %3d%n",
                    entry.getKey(), entry.getValue()[0], entry.getValue()[1]));
        }

        File file = new File("build/cursor-panel-sizes.txt");
        try (java.io.Writer out = new java.io.OutputStreamWriter(
                new FileOutputStream(file), java.nio.charset.StandardCharsets.UTF_8)) {
            out.write(sb.toString());
        }
        System.out.println("=== 尺寸报告：" + file.getAbsolutePath());
        System.out.println(sb);
    }

    private static void tap(View view, float x, float y) {
        long t = android.os.SystemClock.uptimeMillis();
        view.dispatchTouchEvent(
                android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, x, y, 0));
        view.dispatchTouchEvent(
                android.view.MotionEvent.obtain(t, t + 40, android.view.MotionEvent.ACTION_UP, x, y, 0));
    }

    @Test
    public void 渲染面板打开时的候选栏() throws Exception {
        PinyinInputMethod service =
                Robolectric.buildService(PinyinInputMethod.class).create().get();
        View top = service.onCreateInputView();
        service.clickToolForTest("光标");
        renderTopBar(top, ImeTheme.of(ImeTheme.LIGHT), "build/topbar-panel.png");
    }

    @Test
    public void 渲染中英两种模式() throws Exception {
        KeyboardView chinese = new KeyboardView(
                org.robolectric.RuntimeEnvironment.getApplication());
        renderKeyboard(chinese, "build/keyboard-chinese.png");

        KeyboardView english = new KeyboardView(
                org.robolectric.RuntimeEnvironment.getApplication());
        english.setEnglish(true);
        renderKeyboard(english, "build/keyboard-english.png");
    }

    private static void renderKeyboard(KeyboardView keyboard, String path) throws Exception {
        int width = 1080;
        keyboard.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int height = keyboard.getMeasuredHeight();
        keyboard.layout(0, 0, width, height);
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.drawColor(0xFFE8EAED);
        keyboard.draw(canvas);
        write(bitmap, path);
    }

    private static void waitForEngine(PinyinInputMethod service) throws Exception {
        // 60 秒，不是 10 秒。模型换成 13.6M 之后，Robolectric 里从 assets 读进来
        // 要几秒；全量跑测试时机器还被其它用例占着 CPU，10 秒会偶发不够，
        // 30 秒在 282 个用例连着跑时也会偶发不够（实测同一个用例单独跑必过、
        // 全量跑偶发「引擎加载超时」）。这里等的是"加载完成"这个事件，放宽上限
        // 不会掩盖真正的加载失败：加载失败会走 loadErrorForTest() 那条分支立刻返回。
        for (int i = 0; i < 2400; i++) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
            if (service.isEngineReadyForTest() || service.loadErrorForTest() != null) {
                return;
            }
            Thread.sleep(25);
        }
        throw new IllegalStateException("引擎加载超时：" + service.loadErrorForTest());
    }

    private static void renderTopBar(View top, ImeTheme theme, String path) throws Exception {
        int width = 1080;
        int height = dp(46);
        top.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        top.layout(0, 0, width, height);
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.drawColor(theme.barBackground);
        top.draw(canvas);
        write(bitmap, path);
    }

    private static int dp(int value) {
        return value * 3;
    }

    private static void write(Bitmap bitmap, String path) throws Exception {
        File file = new File(path);
        File parent = file.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        try (OutputStream out = new FileOutputStream(file)) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
        System.out.println("=== 渲染图：" + file.getAbsolutePath());
    }
}
