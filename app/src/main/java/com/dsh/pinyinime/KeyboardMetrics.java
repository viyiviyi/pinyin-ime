package com.dsh.pinyinime;

/**
 * 键盘高度。
 *
 * 两个要求是同时提的："能拖"和"分五档"。只做拖动的话，用户没法两次拖到
 * 同一个高度，手感是飘的；只做五档的话，会觉得不够自由。所以这里做的是
 * **拖动时连续变、松手吸附到最近的档**：
 *
 *   拖动中  progress → scale 连续映射，键盘跟着手指长高长矮；
 *   松手后  snap() 把它吸到五档里的某一档，显示的文字也跟着定下来。
 *
 * 存进偏好设置的是那个 float（scale），不是档位序号 —— 万一以后档位调整了，
 * 用户存下来的高度不会被解释成另一个意思。
 */
public final class KeyboardMetrics {

    /** 五档的缩放系数，1.0 是原来键盘的高度。 */
    private static final float[] STEPS = {0.80f, 0.90f, 1.00f, 1.15f, 1.30f};
    private static final String[] LABELS = {"很矮", "矮", "标准", "高", "很高"};

    /** 可拖动的范围比五档本身稍宽一点，两头留出余量。 */
    public static final float MIN_SCALE = 0.70f;
    public static final float MAX_SCALE = 1.40f;

    /** 默认落在"标准"这一档上。 */
    public static final int DEFAULT_STEP = 2;

    /** 拖动的进度刻度数，够细就行，不需要真的连续。 */
    public static final int PROGRESS_MAX = 100;

    private KeyboardMetrics() {
    }

    public static int stepCount() {
        return STEPS.length;
    }

    public static float scaleForStep(int step) {
        return STEPS[clampStep(step)];
    }

    public static String labelForStep(int step) {
        return LABELS[clampStep(step)];
    }

    /** 离这个缩放系数最近的档位。 */
    public static int nearestStep(float scale) {
        int best = 0;
        float bestDistance = Float.MAX_VALUE;
        for (int i = 0; i < STEPS.length; i++) {
            float distance = Math.abs(STEPS[i] - scale);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = i;
            }
        }
        return best;
    }

    /** 松手时调用：把连续值吸附到最近的档。 */
    public static float snap(float scale) {
        return scaleForStep(nearestStep(scale));
    }

    public static float scaleFromProgress(int progress) {
        int bounded = Math.max(0, Math.min(PROGRESS_MAX, progress));
        return MIN_SCALE + (MAX_SCALE - MIN_SCALE) * bounded / PROGRESS_MAX;
    }

    public static int progressFromScale(float scale) {
        float bounded = Math.max(MIN_SCALE, Math.min(MAX_SCALE, scale));
        return Math.round((bounded - MIN_SCALE) / (MAX_SCALE - MIN_SCALE) * PROGRESS_MAX);
    }

    /** 显示给用户看的文字，比如"标准（100%）"。 */
    public static String describe(float scale) {
        return labelForStep(nearestStep(scale)) + "（" + Math.round(scale * 100) + "%）";
    }

    /** 读偏好设置时用：存坏了、超范围了，都拉回合法区间。 */
    public static float sanitize(float scale) {
        if (Float.isNaN(scale) || scale <= 0f) {
            return scaleForStep(DEFAULT_STEP);
        }
        return Math.max(MIN_SCALE, Math.min(MAX_SCALE, scale));
    }

    private static int clampStep(int step) {
        return Math.max(0, Math.min(STEPS.length - 1, step));
    }
}
