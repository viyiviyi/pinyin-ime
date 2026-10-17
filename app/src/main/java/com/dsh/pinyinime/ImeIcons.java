package com.dsh.pinyinime;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

/**
 * 界面上那些图标，自己画。
 *
 * 为什么不用现成的 Unicode 符号（⚙ 之类）：这些符号在不同厂商的字体里有的有、
 * 有的没有，缺一个就是个方框 —— 而且各家画出来的粗细、大小都不一样，一排摆开
 * 参差不齐。自己画反而省事，还能跟着主题换颜色。
 *
 * 两个入口：
 *   {@link #of}   做成 Drawable，给 ImageView 用（候选栏那一排工具按钮）；
 *   {@link #draw} 直接画到画布上，给自绘的键盘按键用。
 *
 * 画法一律**描边**，不用实心。这一排旁边挨着的是 "Tab"、← → 这种细笔画的文字，
 * 一两个实心黑块夹在中间会显得特别沉，整排看起来就不匀了。
 */
public final class ImeIcons {

    /** 设置。 */
    public static final int GEAR = 0;
    /** 光标控制。 */
    public static final int CURSOR = 1;
    /** 收起键盘。 */
    public static final int HIDE_KEYBOARD = 2;
    /** 空格：一条居中的横线。 */
    public static final int SPACE = 3;
    /** 回到键盘：画的就是个键盘。和"收起键盘"的区别是它没有那个收起的箭头。 */
    public static final int KEYBOARD = 4;
    /**
     * 悬浮键盘：一块小面板压在一条底线上。
     *
     * 画法就是"窗口浮起来"那个惯例：底线代表屏幕底边，小方框比它大一圈、
     * 往右上角错开一点，看上去是浮在上面的。
     */
    public static final int FLOAT = 5;
    /**
     * 粘贴：一块剪贴板，板上压着夹子、里面写着刚粘进来的内容。
     *
     * 光标面板里原来那个「粘贴」键搬到了顶栏上（一个图标位置放不下三个字），
     * 所以得有个图形能一眼认出是粘贴 —— 画的就是"板子里有东西"。
     */
    public static final int PASTE = 6;
    /** 撤回：一条向左弯的弧，末尾带箭头。 */
    public static final int UNDO = 7;
    /** 退格：左边一个尖角、右边一个方框，框里一个叉 —— "把字擦掉"的通行画法。 */
    public static final int BACKSPACE = 8;
    /** 回车：一条自右向左的横线，左端向上拐一小截。 */
    public static final int ENTER = 9;
    /** 替换：两个首尾相反、绕成一圈的箭头。 */
    public static final int REPLACE = 10;
    /** 剪贴板：一块板子，顶上压着夹子。 */
    public static final int CLIPBOARD = 11;

    private ImeIcons() {
    }

    public static Drawable of(int kind, int color, int size) {
        return new IconDrawable(kind, color, size);
    }

    /**
     * 直接把图标画到画布上。
     *
     * 键盘是自绘的，按键上没有 ImageView 可用，所以除了做成 Drawable 之外
     * 还得留这么一个入口。
     *
     * @param unit 图标的边长。空格那条横线的长度就是它。
     */
    public static void draw(Canvas canvas, int kind, float cx, float cy, float unit, int color) {
        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setColor(color);
        fill.setStyle(Paint.Style.FILL);

        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setColor(color);
        stroke.setStyle(Paint.Style.STROKE);
        // 描边细一点。粗了就不是"图标"，是一块墨
        stroke.setStrokeWidth(Math.max(1f, unit * 0.075f));
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);

        switch (kind) {
            case GEAR:
                drawGear(canvas, cx, cy, unit, stroke);
                break;
            case CURSOR:
                drawCursor(canvas, cx, cy, unit, stroke);
                break;
            case SPACE:
                drawSpace(canvas, cx, cy, unit, fill);
                break;
            case KEYBOARD:
                drawKeyboard(canvas, cx, cy, unit, fill, stroke);
                break;
            case FLOAT:
                drawFloat(canvas, cx, cy, unit, stroke);
                break;
            case PASTE:
                drawPaste(canvas, cx, cy, unit, stroke);
                break;
            case UNDO:
                drawUndo(canvas, cx, cy, unit, stroke);
                break;
            case BACKSPACE:
                drawBackspace(canvas, cx, cy, unit, stroke);
                break;
            case ENTER:
                drawEnter(canvas, cx, cy, unit, stroke);
                break;
            case REPLACE:
                drawReplace(canvas, cx, cy, unit, stroke);
                break;
            case CLIPBOARD:
                drawClipboard(canvas, cx, cy, unit, stroke);
                break;
            default:
                drawHideKeyboard(canvas, cx, cy, unit, fill, stroke);
                break;
        }
    }

    /** 八齿的齿轮轮廓，中间再套一个小圆当轴孔。 */
    private static void drawGear(Canvas canvas, float cx, float cy, float unit, Paint stroke) {
        float outer = unit * 0.47f;
        float inner = unit * 0.32f;
        int teeth = 8;
        Path path = new Path();
        for (int i = 0; i < teeth * 2; i++) {
            double angle = Math.PI * 2 * i / (teeth * 2) - Math.PI / 2;
            float radius = (i % 2 == 0) ? outer : inner;
            float x = cx + (float) (radius * Math.cos(angle));
            float y = cy + (float) (radius * Math.sin(angle));
            if (i == 0) {
                path.moveTo(x, y);
            } else {
                path.lineTo(x, y);
            }
        }
        path.close();
        canvas.drawPath(path, stroke);
        canvas.drawCircle(cx, cy, inner * 0.40f, stroke);
    }

    /** 四向箭头：十字加四个箭头尖，都是描边。 */
    private static void drawCursor(Canvas canvas, float cx, float cy, float unit, Paint stroke) {
        // 十字要够长。短了的话四个箭尖的脚会连成一圈，整个图标看着像个菱形，
        // 认不出是"四向移动"
        float arm = unit * 0.36f;
        float head = unit * 0.11f;
        canvas.drawLine(cx - arm, cy, cx + arm, cy, stroke);
        canvas.drawLine(cx, cy - arm, cx, cy + arm, stroke);

        for (int i = 0; i < 4; i++) {
            canvas.save();
            canvas.rotate(i * 90f, cx, cy);
            Path arrow = new Path();
            arrow.moveTo(cx - head, cy - arm + head);
            arrow.lineTo(cx, cy - arm);
            arrow.lineTo(cx + head, cy - arm + head);
            canvas.drawPath(arrow, stroke);
            canvas.restore();
        }
    }

    /**
     * 空格：一条横线加上两端向上翘的短边，像个托槽。
     *
     * 早先只画一条横线，可它和减号、下划线长得没区别 —— 单看那个图形认不出是
     * 空格，得靠它在底排的位置去猜。加了这两条翘边之后，"装东西的槽"这个形状
     * 一眼就对得上键盘上那个长条。
     */
    private static void drawSpace(Canvas canvas, float cx, float cy, float unit, Paint fill) {
        float thickness = Math.max(2f, unit * 0.12f);
        float halfW = unit / 2f;
        float top = cy - unit * 0.13f;
        float bottom = cy + unit * 0.17f;

        canvas.drawRoundRect(new RectF(cx - halfW, bottom - thickness, cx + halfW, bottom),
                thickness / 2f, thickness / 2f, fill);
        canvas.drawRoundRect(new RectF(cx - halfW, top, cx - halfW + thickness, bottom),
                thickness / 2f, thickness / 2f, fill);
        canvas.drawRoundRect(new RectF(cx + halfW - thickness, top, cx + halfW, bottom),
                thickness / 2f, thickness / 2f, fill);
    }

    /**
     * 悬浮键盘：一条底线（屏幕底边）+ 一块浮在它上面的面板。
     *
     * 面板里横着一条短线当"候选栏"，让人认出它是个输入法面板而不是个空方框。
     */
    private static void drawFloat(Canvas canvas, float cx, float cy, float unit, Paint stroke) {
        float half = unit * 0.46f;
        // 底线：屏幕底边
        canvas.drawLine(cx - half, cy + half * 0.72f, cx + half, cy + half * 0.72f, stroke);

        // 浮起来的面板：比底线窄一圈，整体往上抬
        float left = cx - half * 0.78f;
        float right = cx + half * 0.78f;
        float bottom = cy + half * 0.36f;
        float top = cy - half * 0.86f;
        canvas.drawRoundRect(new RectF(left, top, right, bottom),
                unit * 0.08f, unit * 0.08f, stroke);

        // 里面横一条，代表候选栏
        canvas.drawLine(left + unit * 0.12f, top + unit * 0.17f,
                right - unit * 0.12f, top + unit * 0.17f, stroke);
    }

    /**
     * 粘贴：一块剪贴板，顶上带夹子，板子里写着刚粘进来的内容。
     *
     * 和"复制"要能分开：复制是两张一样的纸，粘贴是纸落进板子里 ——
     * 所以这里画的是板子本身（夹子 + 板面），不是两张纸。
     */
    private static void drawPaste(Canvas canvas, float cx, float cy, float unit, Paint stroke) {
        float left = cx - unit * 0.33f;
        float right = cx + unit * 0.33f;
        float top = cy - unit * 0.34f;
        float bottom = cy + unit * 0.44f;
        canvas.drawRoundRect(new RectF(left, top, right, bottom),
                unit * 0.10f, unit * 0.10f, stroke);

        // 板子顶上那个夹子：横着的一小块，略宽于板子
        RectF clip = new RectF(cx - unit * 0.17f, top - unit * 0.09f,
                cx + unit * 0.17f, top + unit * 0.07f);
        canvas.drawRoundRect(clip, unit * 0.06f, unit * 0.06f, stroke);

        // 板子里那两行字，说明"里面有内容"
        canvas.drawLine(left + unit * 0.13f, cy + unit * 0.05f,
                right - unit * 0.13f, cy + unit * 0.05f, stroke);
        canvas.drawLine(left + unit * 0.13f, cy + unit * 0.24f,
                right - unit * 0.13f, cy + unit * 0.24f, stroke);
    }

    /** 回到键盘：一个键盘轮廓，上面一排键点，下面一条空格键。 */
    private static void drawKeyboard(Canvas canvas, float cx, float cy, float unit,
                                     Paint fill, Paint stroke) {
        float left = cx - unit * 0.46f;
        float right = cx + unit * 0.46f;
        float top = cy - unit * 0.36f;
        float bottom = cy + unit * 0.36f;
        canvas.drawRoundRect(new RectF(left, top, right, bottom),
                unit * 0.10f, unit * 0.10f, stroke);

        float dot = unit * 0.055f;
        float keyRow = top + unit * 0.22f;
        canvas.drawCircle(cx - unit * 0.22f, keyRow, dot, stroke);
        canvas.drawCircle(cx, keyRow, dot, stroke);
        canvas.drawCircle(cx + unit * 0.22f, keyRow, dot, stroke);

        // 下面那条长键，一眼就认出是空格
        RectF space = new RectF(cx - unit * 0.17f, top + unit * 0.46f,
                cx + unit * 0.17f, top + unit * 0.58f);
        canvas.drawRoundRect(space, unit * 0.03f, unit * 0.03f, stroke);
    }

    /** 一个键盘轮廓加一个向下收起的 V 形箭头：收起键盘。 */
    private static void drawHideKeyboard(Canvas canvas, float cx, float cy, float unit,
                                         Paint fill, Paint stroke) {
        float left = cx - unit * 0.46f;
        float right = cx + unit * 0.46f;
        float top = cy - unit * 0.46f;
        RectF keyboard = new RectF(left, top, right, top + unit * 0.34f);
        canvas.drawRoundRect(keyboard, unit * 0.08f, unit * 0.08f, stroke);

        // 三个小点，让人一眼认出这是个键盘而不是个盒子
        float dot = unit * 0.045f;
        float dotY = keyboard.centerY();
        canvas.drawCircle(cx - unit * 0.20f, dotY, dot, fill);
        canvas.drawCircle(cx, dotY, dot, fill);
        canvas.drawCircle(cx + unit * 0.20f, dotY, dot, fill);

        // 下面的 V 形。用描边不用实心三角 —— 实心的太重，一排图标里会显得
        // 只有它在使劲，而且看着像"播放"而不是"收起来"。
        float headY = cy + unit * 0.10f;
        Path chevron = new Path();
        chevron.moveTo(cx - unit * 0.24f, headY);
        chevron.lineTo(cx, headY + unit * 0.28f);
        chevron.lineTo(cx + unit * 0.24f, headY);
        canvas.drawPath(chevron, stroke);
    }

    /**
     * 撤回：一条向左弯的弧，末尾带一个小箭头。
     *
     * 弧不闭合，只画左上到右下那一段，看上去像"往回拐"。
     */
    private static void drawUndo(Canvas canvas, float cx, float cy, float unit, Paint stroke) {
        float r = unit * 0.31f;
        RectF oval = new RectF(cx - r, cy - r * 0.72f, cx + r, cy + r * 0.92f);
        canvas.drawArc(oval, 200, 220, false, stroke);
        float ax = cx - r * 0.94f;
        float ay = cy - r * 0.32f;
        float arm = unit * 0.15f;
        canvas.drawLine(ax, ay, ax + arm, ay - arm * 0.55f, stroke);
        canvas.drawLine(ax, ay, ax + arm * 0.45f, ay + arm, stroke);
    }

    /** 退格：左边一个尖角、右边一个方框，框里一个叉。 */
    private static void drawBackspace(Canvas canvas, float cx, float cy, float unit, Paint stroke) {
        float half = unit * 0.36f;
        float tip = unit * 0.15f;
        float right = cx + half;
        float left = cx - half;
        float top = cy - half * 0.76f;
        float bottom = cy + half * 0.76f;
        Path path = new Path();
        path.moveTo(left + tip, top);
        path.lineTo(right, top);
        path.lineTo(right, bottom);
        path.lineTo(left + tip, bottom);
        path.lineTo(left, cy);
        path.close();
        canvas.drawPath(path, stroke);
        float x = cx + half * 0.36f;
        float arm = unit * 0.11f;
        canvas.drawLine(x - arm, cy - arm, x + arm, cy + arm, stroke);
        canvas.drawLine(x + arm, cy - arm, x - arm, cy + arm, stroke);
    }

    /** 回车：一条自右向左的横线，左端向上拐一小截。 */
    private static void drawEnter(Canvas canvas, float cx, float cy, float unit, Paint stroke) {
        float half = unit * 0.36f;
        float y = cy + unit * 0.12f;
        float turnX = cx - half + unit * 0.12f;
        float upY = cy - unit * 0.24f;
        canvas.drawLine(cx + half, y, turnX, y, stroke);
        canvas.drawLine(turnX, y, turnX, upY, stroke);
        float arm = unit * 0.11f;
        canvas.drawLine(turnX, upY, turnX - arm, upY + arm, stroke);
        canvas.drawLine(turnX, upY, turnX + arm, upY + arm, stroke);
    }

    /** 替换：两个首尾相反、绕成一圈的箭头。 */
    private static void drawReplace(Canvas canvas, float cx, float cy, float unit, Paint stroke) {
        float r = unit * 0.31f;
        RectF oval = new RectF(cx - r, cy - r * 0.66f, cx + r, cy + r * 0.66f);
        canvas.drawArc(oval, 20, 160, false, stroke);
        canvas.drawArc(oval, 200, 160, false, stroke);
        float arm = unit * 0.12f;
        float ax = cx + r * 0.62f;
        float ay = cy - r * 0.42f;
        canvas.drawLine(ax, ay, ax - arm, ay - arm * 0.25f, stroke);
        canvas.drawLine(ax, ay, ax + arm * 0.25f, ay - arm, stroke);
        float bx = cx - r * 0.62f;
        float by = cy + r * 0.42f;
        canvas.drawLine(bx, by, bx + arm, by + arm * 0.25f, stroke);
        canvas.drawLine(bx, by, bx - arm * 0.25f, by - arm, stroke);
    }

    /** 剪贴板：一块板子，顶上压着夹子，板上两行"字"。 */
    private static void drawClipboard(Canvas canvas, float cx, float cy, float unit, Paint stroke) {
        float half = unit * 0.29f;
        float top = cy - half * 1.05f;
        RectF board = new RectF(cx - half, top, cx + half, cy + half * 1.15f);
        canvas.drawRoundRect(board, unit * 0.06f, unit * 0.06f, stroke);
        float clipHalf = unit * 0.13f;
        RectF clip = new RectF(cx - clipHalf, top - unit * 0.05f,
                cx + clipHalf, top + unit * 0.10f);
        canvas.drawRoundRect(clip, unit * 0.04f, unit * 0.04f, stroke);
        float lineHalf = half * 0.54f;
        canvas.drawLine(cx - lineHalf, cy - half * 0.16f, cx + lineHalf, cy - half * 0.16f, stroke);
        canvas.drawLine(cx - lineHalf, cy + half * 0.34f, cx + lineHalf * 0.66f, cy + half * 0.34f,
                stroke);
    }

    private static final class IconDrawable extends Drawable {
        private final int kind;
        private final int size;
        private final int color;
        private int alpha = 255;

        IconDrawable(int kind, int color, int size) {
            this.kind = kind;
            this.color = color;
            this.size = size;
            setBounds(0, 0, size, size);
        }

        /**
         * 固有尺寸必须报出来。
         *
         * 不写这两个方法的话，{@code getIntrinsicWidth()} 返回 -1，而 ImageView
         * 一旦发现 drawable 没有固有尺寸，就会在 configureBounds 里把它的 bounds
         * 直接撑成**整个 View** —— 传进来的 size 等于白传，图标永远是"占满按钮"
         * 的样子，怎么调都没反应。
         */
        @Override
        public int getIntrinsicWidth() {
            return size;
        }

        @Override
        public int getIntrinsicHeight() {
            return size;
        }

        @Override
        public void draw(Canvas canvas) {
            Rect bounds = getBounds();
            float unit = Math.min(bounds.width(), bounds.height());
            int tinted = (color & 0x00FFFFFF) | (alpha << 24);
            ImeIcons.draw(canvas, kind, bounds.exactCenterX(), bounds.exactCenterY(),
                    unit, tinted);
        }

        @Override
        public void setAlpha(int alpha) {
            this.alpha = alpha;
            invalidateSelf();
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            // 图标只有一个颜色，滤镜没什么可做的
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
