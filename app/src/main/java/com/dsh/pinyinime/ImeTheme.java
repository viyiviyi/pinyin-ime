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

    /**
     * 亮色：冷调浅灰蓝底 + 纯白键面 + 明蓝主色。
     *
     * <p>旧配色是照搬 Material 默认灰（#E8EAED / #F6F7F9 / #202124 / #1A73E8），
     * 和面板里系统自带的绿色滑块、蓝色选中块各唱各的调，看着像几套没拼好的主题。
     * 这里统一成一套：底是浅灰蓝、面是纯白、强调色只有一个明蓝，次级文字压到
     * 同一档灰蓝。键盘的键面与位置一点没动，只是底色、按键按下态和强调色跟着统一。
     */
    private static final ImeTheme LIGHT_THEME = new ImeTheme(
            LIGHT,
            0xFFE9EDF4, // 键盘底：冷调浅灰蓝
            0xFFFFFFFF, // 字母键：纯白
            0xFFDCE2EE, // 功能键：比键盘底深一档
            0xFFC7D0DF, // 按下
            0xFFB7CFFF, // 上滑
            0xFF1B2333, // 键上文字
            0xFF7B879B, // 上滑提示 / 角标
            0xFFF5F7FB, // 候选栏 / 修饰键条底
            0xFF1B2333, // 主文字
            0xFF6B7790, // 次文字、工具按钮
            0xFF3366FF, // 主色（唯一强调色）
            0xFFE1EBFF, // 浅主色底（候选高亮、选中态底）
            0xFFEEF2F9, // 面板底
            0xFFFFFFFF, // 面板键 / 卡片
            0xFFD7DEEB, // 面板按下 / 弱描边
            0xFF1B2333, // 面板文字
            0xFFDFE9FF); // 面板选中底色

    /** 暗色：深蓝黑底 + 稍亮的键面 + 亮一档的主色，对照亮色逐项取值。 */
    private static final ImeTheme DARK_THEME = new ImeTheme(
            DARK,
            0xFF0F131B,
            0xFF202736,
            0xFF171D27,
            0xFF313B4D,
            0xFF2B4C8F,
            0xFFF0F3FA,
            0xFF8C99AE,
            0xFF141A24,
            0xFFF0F3FA,
            0xFF8C99AE,
            0xFF8FB0FF,
            0xFF22324F,
            0xFF0F141D,
            0xFF1D2532,
            0xFF2D394C,
            0xFFEFF3FB,
            0xFF223653);

    public static ImeTheme of(boolean dark) {
        return dark ? DARK_THEME : LIGHT_THEME;
    }
}
