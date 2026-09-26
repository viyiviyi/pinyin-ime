package com.dsh.pinyinime;

/**
 * 输入法界面的配色。
 *
 * 只有亮色和暗色两套，而且是**写死的常量**，不走 Android 的 theme 体系。
 * 输入法的窗口不是普通 Activity 的窗口，它上面挂了候选栏、自绘键盘、面板
 * 三套自己画的东西，用 theme 属性反而要到处传 Context、还要处理夜间模式的
 * 资源限定符，最后多半是"系统切了夜间模式但键盘还是白的"。这里直接把两套
 * 颜色摆在一起，切主题就是换一个实例，重新画一遍就完事。
 *
 * 名字里的 bar 指候选栏和底部修饰键条，panel 指设置/光标/剪贴板那几块面板。
 */
public final class ImeTheme {

    /** 主题只分这两种，存进偏好设置的是一个布尔值。 */
    public static final boolean DARK = true;
    public static final boolean LIGHT = false;

    public final boolean dark;

    public final int keyboardBackground;
    /** 普通字母键。 */
    public final int key;
    /** 功能键（shift、退格、空格这一路）。 */
    public final int specialKey;
    public final int keyPressed;
    /** 上滑生效时的高亮。 */
    public final int keySwipe;
    public final int keyText;
    /** 键位右上角那个小字符。 */
    public final int keySubText;

    public final int barBackground;
    public final int barText;
    public final int barSubText;
    /** 候选词里"这是纠错学来的"那种强调色。 */
    public final int accent;
    /** 当前应用偏好的候选底色。 */
    public final int candidateHighlight;

    public final int panelBackground;
    public final int panelKey;
    public final int panelKeyPressed;
    public final int panelText;
    /** 面板里被选中的那项（比如当前主题）。 */
    public final int panelSelected;

    private ImeTheme(boolean dark, int keyboardBackground, int key, int specialKey, int keyPressed,
                     int keySwipe, int keyText, int keySubText, int barBackground, int barText,
                     int barSubText, int accent, int candidateHighlight, int panelBackground,
                     int panelKey, int panelKeyPressed, int panelText, int panelSelected) {
        this.dark = dark;
        this.keyboardBackground = keyboardBackground;
        this.key = key;
        this.specialKey = specialKey;
        this.keyPressed = keyPressed;
        this.keySwipe = keySwipe;
        this.keyText = keyText;
        this.keySubText = keySubText;
        this.barBackground = barBackground;
        this.barText = barText;
        this.barSubText = barSubText;
        this.accent = accent;
        this.candidateHighlight = candidateHighlight;
        this.panelBackground = panelBackground;
        this.panelKey = panelKey;
        this.panelKeyPressed = panelKeyPressed;
        this.panelText = panelText;
        this.panelSelected = panelSelected;
    }

    private static final ImeTheme LIGHT_THEME = new ImeTheme(
            LIGHT,
            0xFFE8EAED, // 键盘底
            0xFFFFFFFF, // 字母键
            0xFFD6D9DE, // 功能键
            0xFFC6CBD1, // 按下
            0xFFAFD0FE, // 上滑
            0xFF202124, // 键上文字
            0xFF80868B, // 上滑提示
            0xFFF6F7F9, // 候选栏 / 修饰键条
            0xFF202124,
            0xFF5F6368,
            0xFF1A73E8,
            0xFFEEF3FE,
            0xFFF1F3F4, // 面板底
            0xFFFFFFFF,
            0xFFDADCE0,
            0xFF202124,
            0xFFD2E3FC);

    private static final ImeTheme DARK_THEME = new ImeTheme(
            DARK,
            0xFF17181A,
            0xFF3C4043,
            0xFF2D2E31,
            0xFF5F6368,
            0xFF3B5B8C,
            0xFFE8EAED,
            0xFF9AA0A6,
            0xFF202124,
            0xFFE8EAED,
            0xFF9AA0A6,
            0xFF8AB4F8,
            0xFF2A3B57,
            0xFF1F2023,
            0xFF3C4043,
            0xFF53565A,
            0xFFE8EAED,
            0xFF2A3B57);

    public static ImeTheme of(boolean dark) {
        return dark ? DARK_THEME : LIGHT_THEME;
    }
}
