package com.dsh.pinyinime;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.util.DisplayMetrics;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 崩溃日志：输入法崩了之后留一份现场，用户能导出来发给开发者。
 *
 * 为什么要做这件事：输入法是常驻的，崩了之后系统会**立刻把它拉起来**，
 * 用户看到的只是"闪了一下又好了"，没有任何办法说清当时发生了什么 ——
 * 开发者这边连"崩在哪个方法"都不知道，只能靠猜。
 *
 * 记的东西分两段：环境（版本、机型、系统、屏幕、方向）和现场（线程名、异常堆栈、
 * 输入法自己的窗口几何）。窗口几何这一段看着多余，其实是最要紧的 —— 布局类的
 * 问题（比如横屏时键盘没铺满屏幕）在开发机上复现不出来，只有真机的这些数字能说明
 * 那台设备到底给了输入法多大的窗口。
 *
 * 只保留最近 {@link #MAX_FILES} 份：崩溃可能连着来，不设上限会把用户的空间塞满。
 */
public final class CrashLog {

    /** 崩溃日志放在应用私有目录下的哪个子目录。 */
    private static final String DIR = "crash";

    /** 最多留几份。超了就把最旧的删掉。 */
    private static final int MAX_FILES = 5;

    /**
     * 文件名里的序号。
     *
     * 时间戳只精确到秒，而崩溃有可能连着来（比如同一个输入事件反复触发），没有序号
     * 的话后一条会把前一条覆盖掉 —— 偏偏那正是最需要看清的一串。补零是为了让文件名
     * 的字符串排序和实际发生顺序一致（不然 "-10" 会排在 "-9" 前面）。
     */
    private static final java.util.concurrent.atomic.AtomicInteger SEQUENCE =
            new java.util.concurrent.atomic.AtomicInteger();

    private static boolean installed;

    private CrashLog() {
    }

    /**
     * 装上全局的崩溃捕获。**要在 Application.onCreate 里调**，不能只在输入法服务里
     * 装 —— 那样 Activity、后台线程的崩溃就漏掉了。
     *
     * 记完照样把异常交给原来的处理器，不吞掉：系统的崩溃处理（杀进程、有时候弹个
     * "应用已停止"）该怎么走还怎么走，我们只是边上抄一份。
     */
    static void install(Context context) {
        if (installed) {
            return;
        }
        installed = true;
        final Context app = context.getApplicationContext();
        final Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                record(app, thread, throwable);
            } catch (Throwable ignored) {
                // 记录现场本身失败了也不能再抛 —— 那会把真正的崩溃盖掉
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable);
            }
        });
    }

    /** 崩溃目录；没有就建一个。 */
    private static File dir(Context context) {
        File dir = new File(context.getFilesDir(), DIR);
        if (!dir.exists() && !dir.mkdirs()) {
            return null;
        }
        return dir;
    }

    /** 现有日志，**新的排在前面**。 */
    static List<File> files(Context context) {
        File dir = dir(context);
        if (dir == null) {
            return new ArrayList<>();
        }
        File[] all = dir.listFiles((d, name) -> name.startsWith("crash-") && name.endsWith(".txt"));
        if (all == null || all.length == 0) {
            return new ArrayList<>();
        }
        List<File> list = new ArrayList<>(Arrays.asList(all));
        // 文件名里带时间戳（yyyyMMdd-HHmmss），倒序就是新的在前
        list.sort((a, b) -> b.getName().compareTo(a.getName()));
        return list;
    }

    static int count(Context context) {
        return files(context).size();
    }

    /** 把所有日志拼成一份文本，用来分享出去。 */
    static String readAll(Context context) {
        StringBuilder sb = new StringBuilder();
        for (File file : files(context)) {
            sb.append("===== ").append(file.getName()).append(" =====\n");
            try {
                sb.append(read(file)).append('\n');
            } catch (IOException e) {
                sb.append("（读不出来：").append(e).append("）\n");
            }
        }
        return sb.toString();
    }

    static void clear(Context context) {
        for (File file : files(context)) {
            // 删不掉就算了，不值得为它再抛一次
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }

    /** 立刻记一份当前状态（没有崩溃）。设置页的"导出诊断信息"走这里。 */
    static String snapshot(Context context) {
        return environment(context) + diagnostics(context);
    }

    // ------------------------------------------------------------ 内部 ----

    /**
     * 记一份崩溃现场。
     *
     * 包内可见是为了让测试能直接调 —— 走全局 handler 的话会把异常交给原来的处理器
     * （进程被终止），测试没法接着往下跑。
     */
    static void record(Context context, Thread thread, Throwable throwable) throws IOException {
        File dir = dir(context);
        if (dir == null) {
            return;
        }
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        File file = new File(dir, "crash-" + stamp + "-"
                + String.format(Locale.US, "%03d", SEQUENCE.incrementAndGet()) + ".txt");

        StringBuilder sb = new StringBuilder();
        sb.append(environment(context));
        sb.append("线程: ").append(thread == null ? "?" : thread.getName()).append('\n');
        sb.append(diagnostics(context));
        sb.append("\n异常:\n");
        StringWriter stack = new StringWriter();
        if (throwable != null) {
            throwable.printStackTrace(new PrintWriter(stack));
        }
        sb.append(stack);

        try (Writer writer = new OutputStreamWriter(
                new FileOutputStream(file), StandardCharsets.UTF_8)) {
            writer.write(sb.toString());
        }
        trim(dir);
    }

    private static String environment(Context context) {
        StringBuilder sb = new StringBuilder();
        sb.append("时间: ").append(new Date().toString()).append('\n');
        sb.append("版本: ").append(versionName(context)).append('\n');
        sb.append("设备: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" / Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        return sb.toString();
    }

    /**
     * 输入法自己的现场：屏幕、方向、以及**窗口究竟占了多大**。
     *
     * 后面那几个数字是布局类问题的唯一线索 —— 「横屏时键盘没铺满屏幕」这种事在
     * 开发机（模拟器）上复现不出来，只有真机的这几个数能说明系统到底给了多大窗口。
     */
    private static String diagnostics(Context context) {
        StringBuilder sb = new StringBuilder();
        DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        sb.append("屏幕: ").append(metrics.widthPixels).append('x').append(metrics.heightPixels)
                .append(" density=").append(metrics.density).append('\n');
        sb.append("方向: ").append(metrics.widthPixels > metrics.heightPixels ? "横屏" : "竖屏")
                .append('\n');
        PinyinInputMethod ime = PinyinInputMethod.activeService();
        if (ime != null) {
            sb.append(ime.layoutDiagnostics());
        } else {
            sb.append("（输入法当前没在运行）\n");
        }
        return sb.toString();
    }

    private static String versionName(Context context) {
        try {
            PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            return info.versionName == null ? "?" : info.versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    private static String read(File file) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(
                        new java.io.FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    /** 只留最近 MAX_FILES 份。 */
    private static void trim(File dir) {
        File[] all = dir.listFiles((d, name) -> name.startsWith("crash-") && name.endsWith(".txt"));
        if (all == null || all.length <= MAX_FILES) {
            return;
        }
        Arrays.sort(all, (a, b) -> b.getName().compareTo(a.getName()));
        for (int i = MAX_FILES; i < all.length; i++) {
            //noinspection ResultOfMethodCallIgnored
            all[i].delete();
        }
    }
}
