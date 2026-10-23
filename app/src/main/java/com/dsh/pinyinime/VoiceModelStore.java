package com.dsh.pinyinime;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 语音模型在设备上的存放与下载。
 *
 * <p>模型 239MB，不进 APK：打进包里会让每次拷贝 APK、每次升级都多传 239MB，
 * 而绝大多数人根本不用语音。所以改成首次使用时下到应用私有目录，之后完全离线。
 *
 * <p>下载地址是 hf-mirror（HuggingFace 的国内镜像）。官方源在境外，这台机器和
 * 用户的手机上都直连不通 —— 这不是缓存地址，是唯一能通的地址。
 *
 * <p>支持断点续传：239MB 在手机网络上下载一半断了很常见，从头再来一遍会让用户
 * 以为这个功能坏了。已经下到的部分留在 .part 文件里，下次带 Range 头接着要。
 */
final class VoiceModelStore {

    /** SenseVoice 的中英文混合 int8 模型，239,233,841 字节。 */
    static final long MODEL_BYTES = 239_233_841L;
    /** 词表，315,894 字节。少了它模型能加载但出不了字。 */
    static final long TOKENS_BYTES = 315_894L;

    private static final String BASE =
            "https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/";
    private static final String MODEL_FILE = "model.int8.onnx";
    private static final String TOKENS_FILE = "tokens.txt";

    /** 进度回调。在后台线程上调用，不要在里面碰 View。 */
    interface Progress {
        /**
         * @param done  已经下到的字节（含上一次续传的部分）；total 是总字节
         * @return false 表示调用方不要了（用户关了界面），下载会停下来
         */
        boolean onProgress(long done, long total);
    }

    private VoiceModelStore() {
    }

    /** 模型目录。放私有目录，不需要存储权限。 */
    static File dir(Context context) {
        File dir = new File(context.getFilesDir(), "voice");
        if (!dir.exists() && !dir.mkdirs()) {
            return dir;
        }
        return dir;
    }

    static File modelFile(Context context) {
        return new File(dir(context), MODEL_FILE);
    }

    static File tokensFile(Context context) {
        return new File(dir(context), TOKENS_FILE);
    }

    /**
     * 模型齐了吗。
     *
     * 只看文件在不在不够 —— 下一个 239MB 的东西中途断掉，留下一个半截文件是常事，
     * 那种文件也在，但加载时会在 native 层崩。所以要连大小一起比。
     */
    static boolean isReady(Context context) {
        return sizeOf(modelFile(context), MODEL_BYTES)
                && sizeOf(tokensFile(context), TOKENS_BYTES);
    }

    private static boolean sizeOf(File file, long expected) {
        return file.isFile() && file.length() == expected;
    }

    /**
     * 把缺的部分下下来。阻塞，必须放在后台线程调用。
     *
     * @param progress 进度回调，可以为 null
     * @throws IOException 网络或磁盘出错
     */
    static void download(Context context, Progress progress) throws IOException {
        File dir = dir(context);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("建不了模型目录");
        }
        fetch(MODEL_FILE, modelFile(context), MODEL_BYTES, progress, 0);
        fetch(TOKENS_FILE, tokensFile(context), TOKENS_BYTES, progress, MODEL_BYTES);
    }

    /**
     * 下载一个文件，支持从 .part 续传。
     *
     * @param offset 这个文件之前已经下完的总字节数（只用于把进度显示成全局进度）
     */
    private static void fetch(String name, File target, long expected, Progress progress,
                              long offset) throws IOException {
        if (sizeOf(target, expected)) {
            return;
        }
        File part = new File(target.getParentFile(), target.getName() + ".part");
        long have = part.isFile() ? part.length() : 0;
        // 已经下够了但还没改名：上次在改名之前断了
        if (have > expected) {
            have = 0;
            if (!part.delete()) {
                throw new IOException("清不掉过大的临时文件");
            }
        }
        HttpURLConnection connection = (HttpURLConnection) new URL(BASE + name).openConnection();
        try {
            connection.setConnectTimeout(20_000);
            connection.setReadTimeout(60_000);
            connection.setInstanceFollowRedirects(true);
            if (have > 0) {
                connection.setRequestProperty("Range", "bytes=" + have + "-");
            }
            int code = connection.getResponseCode();
            if (code == 416) {
                // 范围不合法：.part 已经到头了，直接改名
                commit(part, target);
                return;
            }
            if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                throw new IOException("HTTP " + code);
            }
            if (code == HttpURLConnection.HTTP_OK) {
                // 服务器不认 Range，只能从头来
                have = 0;
            }
            long total = expected;
            String contentLength = connection.getHeaderField("Content-Length");
            if (contentLength != null) {
                total = have + Long.parseLong(contentLength);
            }
            FileOutputStream out = new FileOutputStream(part, have > 0);
            try {
                InputStream in = connection.getInputStream();
                byte[] buffer = new byte[64 * 1024];
                long done = have;
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                    done += read;
                    if (progress != null && !progress.onProgress(offset + done,
                            MODEL_BYTES + TOKENS_BYTES)) {
                        // 用户把界面关了。已经下到的部分留在 .part 里，下次接着下
                        throw new IOException("已取消");
                    }
                }
            } finally {
                out.flush();
                out.close();
            }
            long size = part.length();
            if (size != expected) {
                throw new IOException("下到 " + size + " 字节，应该是 " + expected + " 字节");
            }
            commit(part, target);
            if (progress != null) {
                progress.onProgress(offset + expected, MODEL_BYTES + TOKENS_BYTES);
            }
        } finally {
            connection.disconnect();
        }
    }

    /** .part 改名成正式文件。改名失败时把临时文件删掉，别留下一个认不出的残片。 */
    private static void commit(File part, File target) throws IOException {
        if (!part.renameTo(target)) {
            // renameTo 在目标已存在时会失败，先删了再试一次
            if (target.exists() && !target.delete()) {
                throw new IOException("删不掉旧文件");
            }
            if (!part.renameTo(target)) {
                throw new IOException("改名失败");
            }
        }
    }

    /** 删掉已经下好的模型，给设置页的"重新下载"用。 */
    static void clear(Context context) {
        File[] files = dir(context).listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            if (!file.delete()) {
                // 删不掉就算了，下次 isReady 会按大小判断
            }
        }
    }
}
