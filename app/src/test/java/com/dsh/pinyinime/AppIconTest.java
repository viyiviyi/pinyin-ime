package com.dsh.pinyinime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * 应用图标的硬指标。
 *
 * 图标好不好看测不了，但它的几条硬指标能测，而且值得测：尺寸、放大倍数、
 * 边角是不是真的透明。这些正是手改图片、或者换设计时最容易弄坏、又最难立刻
 * 发现的东西 —— 手机上图标有缓存，不卸载重装根本看不到变化。
 *
 * 直接读 res 目录下的 PNG 文件，不走 Android 资源系统：资源系统只会按当前密度
 * 挑一份解析，而这里要把五个密度挨个看一遍。走 Robolectric 是因为解码 PNG 得用
 * Android 的 BitmapFactory（Android 模块的编译环境里没有 java.awt / javax.imageio），
 * 而 Native 图形模式下它是真的在解码像素。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class AppIconTest {

    /**
     * 像素网格边长。必须和 tools/gen-icon/MakeIcon.java 里的 GRID 一致 ——
     * 生成器按 GRID 把字符画放大，测试在这里按同一个数检查"是不是整数倍"，
     * 两边一旦对不上，第一条断言就会炸。
     */
    private static final int GRID = 24;

    private static final String[] DENSITIES = {"mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi"};

    /** 传统 launcher 图标边长（dp）。 */
    private static final int[] LAUNCHER_DP = {48, 72, 96, 144, 192};

    /** 自适应图标画布边长（dp），固定 108。 */
    private static final int[] ADAPTIVE_DP = {108, 162, 216, 324, 432};

    /** 从测试的工作目录往上找 res 目录（Gradle 有时以 app/ 为工作目录，有时以项目根为工作目录）。 */
    private static File resDir() {
        File dir = new File(System.getProperty("user.dir")).getAbsoluteFile();
        for (int i = 0; i < 4 && dir != null; i++) {
            File direct = new File(dir, "src/main/res");
            if (direct.isDirectory()) return direct;
            File nested = new File(dir, "app/src/main/res");
            if (nested.isDirectory()) return nested;
            dir = dir.getParentFile();
        }
        throw new IllegalStateException("找不到 app 的 res 目录，工作目录是 " + System.getProperty("user.dir"));
    }

    private static Bitmap read(String density, String name) {
        File f = new File(new File(resDir(), "mipmap-" + density), name);
        assertTrue("图标文件不存在：" + f.getPath(), f.isFile());
        Bitmap bmp = BitmapFactory.decodeFile(f.getPath());
        assertNotNull("图标解不出来（NATIVE 图形模式没生效？）：" + f.getPath(), bmp);
        return bmp;
    }

    private static boolean opaque(Bitmap img, int x, int y) {
        return Color.alpha(img.getPixel(x, y)) != 0;
    }

    /** 边角必须透明 —— 这就是"有圆角"在文件层面的样子。 */
    private static void assertCornersTransparent(Bitmap img, String what) {
        int last = img.getWidth() - 1;
        String[] corners = {"左上", "右上", "左下", "右下"};
        int[][] points = {{0, 0}, {last, 0}, {0, last}, {last, last}};
        for (int i = 0; i < points.length; i++) {
            assertTrue(what + " 的" + corners[i] + "角不是透明的，圆角被吃掉了",
                    !opaque(img, points[i][0], points[i][1]));
        }
    }

    private static String readText(File f) throws Exception {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    @Test
    public void 五个密度的launcher图标尺寸正确且是网格的整数倍() {
        for (int i = 0; i < DENSITIES.length; i++) {
            int side = LAUNCHER_DP[i];
            assertEquals("边长不是 " + GRID + " 的整数倍，放大后格子会宽窄不一："
                            + DENSITIES[i] + " " + side,
                    0, side % GRID);

            for (String name : new String[]{"ic_launcher.png", "ic_launcher_round.png"}) {
                Bitmap img = read(DENSITIES[i], name);
                assertEquals(name + "（" + DENSITIES[i] + "）不是正方形", img.getWidth(), img.getHeight());
                assertEquals(name + "（" + DENSITIES[i] + "）边长不对", side, img.getWidth());
            }
        }
    }

    @Test
    public void 方形图标和圆形图标都有圆角() {
        for (String density : DENSITIES) {
            assertCornersTransparent(read(density, "ic_launcher.png"), "方形图标（" + density + "）");
            assertCornersTransparent(read(density, "ic_launcher_round.png"), "圆形图标（" + density + "）");

            // 反过来也要成立：中间必须是实心的，否则"四角透明"靠把整张图清空就能骗过去。
            Bitmap square = read(density, "ic_launcher.png");
            int mid = square.getWidth() / 2;
            assertTrue("方形图标（" + density + "）中心是透明的", opaque(square, mid, mid));
        }
    }

    @Test
    public void 自适应图标的前景层留了遮罩要用的边() {
        for (int i = 0; i < DENSITIES.length; i++) {
            Bitmap fg = read(DENSITIES[i], "ic_launcher_foreground.png");
            assertEquals("前景层（" + DENSITIES[i] + "）不是正方形", fg.getWidth(), fg.getHeight());
            assertEquals("前景层（" + DENSITIES[i] + "）画布不是 108dp", ADAPTIVE_DP[i], fg.getWidth());

            // 四周必须留空：前景画满 108dp 的话，圆形遮罩一套上去四角就没了。
            assertCornersTransparent(fg, "前景层（" + DENSITIES[i] + "）");

            // 而且留白不能只在四个角 —— 上边中点也得是空的，说明内容确实缩在中央。
            assertTrue("前景层（" + DENSITIES[i] + "）上边中点不是透明的，内容顶到画布边上了",
                    !opaque(fg, fg.getWidth() / 2, 0));
        }
    }

    @Test
    public void 自适应图标的声明文件和底色都在() throws Exception {
        File res = resDir();
        File xml = new File(new File(res, "mipmap-anydpi-v26"), "ic_launcher.xml");
        assertTrue("没有自适应图标声明，Android 8+ 会给图标垫一圈系统配的白底：" + xml.getPath(), xml.isFile());

        File colors = new File(new File(res, "values"), "colors.xml");
        assertTrue("缺少 colors.xml", colors.isFile());
        // 前景层是透明的，图标四周那圈深棕完全来自这里，值必须和生成器里的 'B' 是同一个。
        assertTrue("colors.xml 里没有深棕底色 #FF33200F", readText(colors).contains("#FF33200F"));
    }
}
