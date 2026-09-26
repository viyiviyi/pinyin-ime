// 生成应用图标的像素图，并放大成各密度的 launcher PNG。
//
// 为什么不用图片生成模型、也不用 SVG：像素风要的是"每个格子都是硬的"。
// 生成模型给的是"像像素风的插画"，边缘是糊的；矢量图缩放时 Android 会开抗锯齿，
// 边缘也会软。所以这里把 24x24 的网格直接写死成字符画，再用最近邻整数倍放大，
// 每个格子都是干净的方块。
//
// 24 这个数是挑出来的：48/72/96/144/192 除以 24 正好是 2/3/4/6/8，全是整数倍，
// 于是五个密度里没有一个格子会被拉成 1.5 个像素宽。
//
// 用法：java MakeIcon.java <res 目录> <预览输出目录>

import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import javax.imageio.ImageIO;

public class MakeIcon {

    // 网格边长。图标画布是 24x24 个"像素"。
    private static final int GRID = 24;

    // 字符画本身。'.' 透明，其余见 palette()。
    //
    // 画的是一个键盘小人：深棕圆角方块里放一块键盘面板，
    // 面板上两只豆豆眼、一张笑脸、两团腮红，底下三个键帽。
    // 全部按 24 网格的坐标手排，左右严格对称（对称轴在 x=11.5）。
    private static final String[] ART = {
            ".....BBBBBBBBBBBBBB.....", //  0  圆角顶边
            "..BBBBBBBBBBBBBBBBBBBB..", //  1
            ".BBBBBBBBBBBBBBBBBBBBBB.", //  2
            ".BBBBPPPPPPPPPPPPPPBBBB.", //  3  面板顶边
            "BBBBPPPPPPPPPPPPPPPPBBBB", //  4
            "BBBPPPPPPPPPPPPPPPPPPBBB", //  5
            "BBBPPPPPPPPPPPPPPPPPPBBB", //  6
            "BBBPPPPCCPPPPPPCCPPPPBBB", //  7  眼睛
            "BBBPPPPCCPPPPPPCCPPPPBBB", //  8
            "BBBPPPPPPPPPPPPPPPPPPBBB", //  9
            "BBBPRRPPPPPPPPPPPPRRPBBB", // 10  腮红
            "BBBPRRPPPPCCPPCCPPRRPBBB", // 11  嘴角两端
            "BBBPPPPPPPPPCCPPPPPPPBBB", // 12  嘴
            "BBBPPPPPPPPPPPPPPPPPPBBB", // 13
            "BBBPPPPPPPPPPPPPPPPPPBBB", // 14
            "BBBPPPPPPPPPPPPPPPPPPBBB", // 15
            "BBBPKKKKPPKKKKPPKKKKPBBB", // 16  键帽（故意矮、故意暗，别抢脸的戏）
            "BBBPKKKKPPKKKKPPKKKKPBBB", // 17
            "BBBPKKKKPPKKKKPPKKKKPBBB", // 18
            "BBBBPPPPPPPPPPPPPPPPBBBB", // 19
            ".BBBBPPPPPPPPPPPPPPBBBB.", // 20  面板底边
            ".BBBBBBBBBBBBBBBBBBBBBB.", // 21
            "..BBBBBBBBBBBBBBBBBBBB..", // 22
            ".....BBBBBBBBBBBBBB.....", // 23  圆角底边
    };

    // 深棕背景、中棕面板、奶油五官、暖橙腮红。
    // 面板和背景的明度差是刻意拉开的：48px 下两者只差几个像素，
    // 对比不够就会糊成一坨深色。
    private static int colorOf(char c) {
        switch (c) {
            case 'B': return 0xFF33200F; // 深棕（背景）
            case 'P': return 0xFF7A4E2E; // 中棕（键盘面板）
            case 'C': return 0xFFF7E4C3; // 奶油（眼睛、嘴）
            case 'K': return 0xFFD8B98C; // 暗一档的奶油（键帽：要看得见，但不能比脸亮）
            case 'R': return 0xFFD98A5C; // 暖橙（腮红）
            default:  return 0x00000000; // 透明
        }
    }

    /** 方形版：圆角由字符画本身给出。 */
    private static int[] renderSquare() {
        int[] px = new int[GRID * GRID];
        for (int y = 0; y < GRID; y++) {
            for (int x = 0; x < GRID; x++) {
                px[y * GRID + x] = colorOf(ART[y].charAt(x));
            }
        }
        return px;
    }

    /**
     * 圆形版：在方形版之上再套一个圆。
     * 圆外的所有格子一律透明——背景、面板、键帽都一样，
     * 否则面板的四个角会像小方块一样支棱在圆外面。
     */
    private static int[] renderRound() {
        int[] px = new int[GRID * GRID];
        double r = GRID / 2.0;
        for (int y = 0; y < GRID; y++) {
            for (int x = 0; x < GRID; x++) {
                double dx = x + 0.5 - r;
                double dy = y + 0.5 - r;
                boolean inside = dx * dx + dy * dy <= r * r;
                px[y * GRID + x] = inside ? colorOf(ART[y].charAt(x)) : 0;
            }
        }
        return px;
    }

    /**
     * 最近邻放大。side 必须是 GRID 的整数倍，否则格子会被拉成宽窄不一的长条——
     * 那种"像素风"一眼就能看出是缩放糊掉的。
     */
    private static BufferedImage upscale(int[] src, int side) {
        if (side % GRID != 0) {
            throw new IllegalArgumentException("边长必须是 " + GRID + " 的整数倍：" + side);
        }
        BufferedImage img = new BufferedImage(side, side, BufferedImage.TYPE_INT_ARGB);
        int scale = side / GRID;
        for (int y = 0; y < side; y++) {
            for (int x = 0; x < side; x++) {
                img.setRGB(x, y, src[(y / scale) * GRID + (x / scale)]);
            }
        }
        return img;
    }

    private static void write(BufferedImage img, File dir, String name) throws IOException {
        dir.mkdirs();
        File out = new File(dir, name);
        ImageIO.write(img, "png", out);
        System.out.println("  " + out.getPath());
    }

    /**
     * 自适应图标（Android 8+）的前景层。
     *
     * 这一层里没有背景——深棕底由 background 那一层给，前景只留键盘面板和那张脸。
     * 内容画布 108dp 里的中央 2/3，是因为系统的各种遮罩（圆、圆角方、方）最狠会把
     * 外面那一圈切掉；画满 108 的话，圆形遮罩下四角就没了。
     *
     * 每个密度单独按像素算偏移和格子大小，不做"生成一张大的再缩小"——
     * 缩放会引入插值，像素风最怕的就是插值。
     */
    private static BufferedImage foreground(int canvasSide, int contentSide) {
        BufferedImage img = new BufferedImage(canvasSide, canvasSide, BufferedImage.TYPE_INT_ARGB);
        int off = (canvasSide - contentSide) / 2;
        for (int ty = 0; ty < canvasSide; ty++) {
            int gy = (ty - off) * GRID / contentSide;
            for (int tx = 0; tx < canvasSide; tx++) {
                if (tx < off || ty < off || gy < 0 || gy >= GRID) continue;
                int gx = (tx - off) * GRID / contentSide;
                if (gx < 0 || gx >= GRID) continue;
                char c = ART[gy].charAt(gx);
                // 背景色在这一层是透明的
                if (c == 'B' || c == '.') continue;
                img.setRGB(tx, ty, colorOf(c));
            }
        }
        return img;
    }

    /** 预览图：把两张图并排拼起来，黑格棋盘底，方便看透明区。 */
    private static BufferedImage sideBySide(BufferedImage left, BufferedImage right, int pad) {
        int w = left.getWidth() + pad * 3 + right.getWidth();
        int h = Math.max(left.getHeight(), right.getHeight()) + pad * 2;
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                boolean dark = ((x / 12) + (y / 12)) % 2 == 0;
                img.setRGB(x, y, dark ? 0xFF202020 : 0xFF303030);
            }
        }
        for (int y = 0; y < left.getHeight(); y++) {
            for (int x = 0; x < left.getWidth(); x++) {
                int argb = left.getRGB(x, y);
                if ((argb >>> 24) != 0) img.setRGB(x + pad, y + pad, argb);
            }
        }
        int ox = pad * 2 + left.getWidth();
        for (int y = 0; y < right.getHeight(); y++) {
            for (int x = 0; x < right.getWidth(); x++) {
                int argb = right.getRGB(x, y);
                if ((argb >>> 24) != 0) img.setRGB(x + ox, y + pad, argb);
            }
        }
        return img;
    }

    /** 把带透明的图层压到纯色底上，用来看"装进遮罩之后"的实际效果。 */
    private static BufferedImage onBackground(BufferedImage fg, int bgColor) {
        BufferedImage img = new BufferedImage(fg.getWidth(), fg.getHeight(), BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < fg.getHeight(); y++) {
            for (int x = 0; x < fg.getWidth(); x++) {
                int argb = fg.getRGB(x, y);
                img.setRGB(x, y, (argb >>> 24) == 0 ? bgColor : argb);
            }
        }
        return img;
    }

    public static void main(String[] args) throws IOException {
        File res = new File(args.length > 0 ? args[0] : "app/src/main/res");
        File preview = new File(args.length > 1 ? args[1] : "app/build/icon-preview");

        // 手写字符画最容易犯的错就是某一行多一个或少一个字符，
        // 那种错在放大之后才看得出来，不如在这里直接拦住。
        if (ART.length != GRID) {
            throw new IllegalStateException("字符画应该有 " + GRID + " 行，实际 " + ART.length);
        }
        for (int y = 0; y < GRID; y++) {
            if (ART[y].length() != GRID) {
                throw new IllegalStateException(
                        "第 " + y + " 行应该是 " + GRID + " 个字符，实际 " + ART[y].length() + "：" + ART[y]);
            }
        }

        int[] square = renderSquare();
        int[] round = renderRound();

        // 各密度 launcher 尺寸（dp）。与 GRID=24 成整数倍。
        String[] dirs = {"mipmap-mdpi", "mipmap-hdpi", "mipmap-xhdpi", "mipmap-xxhdpi", "mipmap-xxxhdpi"};
        int[] sides = {48, 72, 96, 144, 192};
        // 自适应图标画布固定 108dp；前景内容占中央 72dp（即 108 的 2/3）。
        int[] canvas = {108, 162, 216, 324, 432};
        int[] content = {72, 108, 144, 216, 288};

        System.out.println("生成 launcher 图标：");
        for (int i = 0; i < dirs.length; i++) {
            File d = new File(res, dirs[i]);
            write(upscale(square, sides[i]), d, "ic_launcher.png");
            write(upscale(round, sides[i]), d, "ic_launcher_round.png");
            write(foreground(canvas[i], content[i]), d, "ic_launcher_foreground.png");
        }

        System.out.println("生成预览：");
        preview.mkdirs();
        // 576 = 24 * 24，整数倍，看得最清楚。
        write(sideBySide(upscale(square, 576), upscale(round, 576), 24), preview, "preview-large.png");
        // 192 / 48 是真实交付尺寸，用来确认小尺寸下还认不认得出。
        write(sideBySide(upscale(square, 192), upscale(round, 192), 12), preview, "preview-192.png");
        write(sideBySide(upscale(square, 48), upscale(round, 48), 6), preview, "preview-48.png");
        // 自适应图标的前景层：棋盘底上应该只看得到面板和五官，四周一圈透明。
        // 右边那张是压到背景色上的样子，也就是它装进圆形遮罩后的大致观感。
        BufferedImage fg = foreground(432, 288);
        write(sideBySide(fg, onBackground(fg, 0xFF33200F), 24), preview, "preview-foreground.png");
    }
}
