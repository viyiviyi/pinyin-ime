package com.dsh.pinyinime;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.widget.TextView;

/**
 * 底部条上的修饰键（Ctrl / Alt / Shift）。
 *
 * 它和别的键只差一样东西：**右上角那个小圆点**。
 *
 * 那个点是用来分开两种"按着"的：点一下是点亮（发完一个组合键就灭），上滑是持续长按
 * （一直有效，直到再上滑一次或者点一下取消）。两种状态用的是同一个强调色底，光看
 * 底色分不出来 —— 可它们的手感完全不同，必须有个东西能一眼分开。
 *
 * 圆点原来画在**键底下**（TextView 的 bottom compound drawable）。这样有两个毛病：
 *
 *   1. 位置摆不正。compound drawable 只能按 gravity 摆在文字上下左右，"右下角往里
 *      一点"这种位置它表达不了，那条点状的分隔和键底边几乎贴在一起，看着像按键
 *      没画完的一截。
 *   2. 它跟着文字走。文字一长（"剪贴板"），点就被挤到别处去。
 *
 * 所以改成自己画：{@link #onDraw} 里在右上角落一个圆，位置按**键自己的宽高**算，
 * 和键面上的文字、和这个键有多宽都没关系。
 */
public class ModifierKeyView extends TextView {

    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** 圆点半径；0 表示这个键不画点（剪贴板、粘贴那两个普通键）。 */
    private float dotRadius;
    /** 圆心离键的右边、上边各多远。 */
    private float dotMargin;
    private boolean locked;
    private int idleColor = 0x66FFFFFF;
    private int lockedColor = 0xFFFFFFFF;

    public ModifierKeyView(Context context) {
        super(context);
    }

    /**
     * 圆点的大小和离键角的距离（像素）。
     *
     * 半径传 0 就什么都不画 —— 剪贴板和粘贴是这一排里的普通键，不该有"按着"这个
     * 状态可标记。
     */
    void setDotMetrics(float radius, float margin) {
        this.dotRadius = radius;
        this.dotMargin = margin;
        invalidate();
    }

    /** 平时那个点的颜色（留着形，但压得很淡）和持续长按时那个点的颜色。 */
    void setDotColors(int idle, int locked) {
        this.idleColor = idle;
        this.lockedColor = locked;
        invalidate();
    }

    /** 这个键此刻是不是"持续长按"；圆点的深浅跟着它走。 */
    void setDotLocked(boolean locked) {
        if (this.locked != locked) {
            this.locked = locked;
            invalidate();
        }
    }

    boolean isDotLocked() {
        return locked;
    }

    /** 圆点画在哪儿、多大：{左, 上, 右, 下}。给"真的画在右上角"那条测试用。 */
    float[] dotBounds() {
        if (dotRadius <= 0f) {
            return null;
        }
        float cx = getWidth() - dotMargin - dotRadius;
        float cy = dotMargin + dotRadius;
        return new float[]{cx - dotRadius, cy - dotRadius, cx + dotRadius, cy + dotRadius};
    }

    /** 圆点此刻实际用的颜色。给测试按颜色数像素用。 */
    int dotColor() {
        return locked ? lockedColor : idleColor;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (dotRadius <= 0f) {
            return;
        }
        // 画在 super.onDraw 之后：底色和文字都已经落下去了，这个点永远在最上面
        dotPaint.setColor(dotColor());
        canvas.drawCircle(getWidth() - dotMargin - dotRadius, dotMargin + dotRadius,
                dotRadius, dotPaint);
    }
}
