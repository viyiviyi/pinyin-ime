package com.dsh.pinyinime;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.Layout;
import android.view.Gravity;
import android.widget.EditText;

/**
 * 浮层里用的输入框：**自己画一个会闪的光标**。
 *
 * 系统为什么不给画：这两个浮层（内容替换、剪贴板编辑）里的输入框是
 * {@code TYPE_NULL} + keyListener 置空的。输入法自己的窗口里放一个真的可编辑
 * EditText，系统会把它当成输入目标，而输入目标恰恰是输入法自己 —— 轻则当前那个
 * 应用的连接被顶掉，重则绕成一个圈（见 {@code PinyinInputMethod.newReplaceBox}
 * 的说明）。可这么一来 TextView 就认为自己"不可编辑"，而系统画光标的前提正是
 * 可编辑 **加上** 有焦点。
 *
 * 焦点那一条是死结：输入法窗口本身是 FLAG_NOT_FOCUSABLE，窗口里的 View 永远拿不到
 * 真焦点，所以哪怕把输入框改回可编辑，光标照样画不出来。结论是光标只能自己画。
 *
 * 位置取 selection（没有就用文本末尾 —— 那两个浮层的插入逻辑就是把字追加到
 * selection 上的，见 insertIntoReplaceBox），闪烁靠 postDelayed 自己转。只在挂到
 * 窗口上之后才闪，摘下就停，免得浮层关了还在后台重绘。
 */
final class PopupEditText extends EditText {

    /** 闪烁半周期，和系统光标一样是 500ms。 */
    private static final long BLINK_MS = 500;

    /**
     * 光标上下各留一点，不贴到框的描边上。
     *
     * 原来是 5dp，比一行字矮掉一截，看着像个短竖杠。现在只留 2dp：基本等于
     * 一整行的高度，和系统光标那种"一条顶到行顶行底"的样子对得上。
     */
    private static final float CURSOR_INSET_DP = 2f;

    private final Paint cursorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private boolean cursorOn = true;

    private final Runnable blink = new Runnable() {
        @Override
        public void run() {
            cursorOn = !cursorOn;
            invalidate();
            postDelayed(this, BLINK_MS);
        }
    };

    PopupEditText(Context context) {
        super(context);
        // 1dp 比原来的 1.5dp 细。描边线在 1dp 宽度下才不像一根粗杠，
        // 尤其配上刚加高的长度，太粗会显得很笨重
        cursorPaint.setStrokeWidth(dp(1f));
        cursorPaint.setStrokeCap(Paint.Cap.BUTT);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        cursorOn = true;
        postDelayed(blink, BLINK_MS);
    }

    @Override
    protected void onDetachedFromWindow() {
        // 浮层销毁之后还留着这个回调，就是在给一个看不见的 View 白刷帧
        removeCallbacks(blink);
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (!cursorOn) {
            return;
        }
        Layout layout = getLayout();
        if (layout == null) {
            return;
        }
        int length = getText() == null ? 0 : getText().length();
        int cursor = getSelectionStart();
        if (cursor < 0 || cursor > length) {
            cursor = length;
        }
        int line = layout.getLineForOffset(cursor);
        int voffset = verticalOffset(layout);
        float x = layout.getPrimaryHorizontal(cursor)
                + getCompoundPaddingLeft() - getScrollX();
        float top = layout.getLineTop(line) + getCompoundPaddingTop() + voffset;
        float bottom = layout.getLineBottom(line) + getCompoundPaddingTop() + voffset;
        cursorPaint.setColor(getCurrentTextColor());
        canvas.drawLine(x, top + dp(CURSOR_INSET_DP), x, bottom - dp(CURSOR_INSET_DP),
                cursorPaint);
    }

    /**
     * 文本在框里垂直方向的偏移，按 TextView 自己的 gravity 算。
     *
     * 不能直接假设"文本从 compoundPaddingTop 开始画"：那个只在 gravity 是 TOP 时
     * 成立，居中或者靠底时整块文字会往下挪，光标就会飘在字的上面或下面。这里照
     * gravity 复算一遍 —— 比去改输入框的 gravity 稳，现有外观一点不动。
     */
    private int verticalOffset(Layout layout) {
        int available = getHeight() - getCompoundPaddingTop() - getCompoundPaddingBottom();
        int diff = available - layout.getHeight();
        if (diff <= 0) {
            return 0;
        }
        switch (getGravity() & Gravity.VERTICAL_GRAVITY_MASK) {
            case Gravity.CENTER_VERTICAL:
                return diff / 2;
            case Gravity.BOTTOM:
                return diff;
            default:
                return 0;
        }
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }
}
