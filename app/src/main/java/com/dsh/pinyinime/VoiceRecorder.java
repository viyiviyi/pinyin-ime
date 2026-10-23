package com.dsh.pinyinime;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import java.io.ByteArrayOutputStream;

/**
 * 录一段话，交出一整块 16k 单声道 16bit 的 PCM。
 *
 * <p>格式是写死的：SenseVoice 要先转成 80 维梅尔谱，那一步在 sherpa-onnx 里按
 * 16kHz 单声道算。换个采样率就得自己重采样，多一层出错的机会，而麦克风本来
 * 就能直接给 16k。
 *
 * <p>录音放在自己的线程里循环读，不停在主线程上 —— 输入法主线程一卡，键盘的
 * 触摸就开始丢。
 *
 * <p>为什么不像识别那样边录边送：SenseVoice 是离线模型，它要看到一整段音频才
 * 能出声学模型那部分（不是流式的），边说边出字得换流式模型。这一版的口径就是
 * "松手上屏"，所以整段录完再识别。
 */
final class VoiceRecorder {

    /** 采样率。16k 是 SenseVoice 训练时的采样率。 */
    static final int SAMPLE_RATE = 16000;
    private static final int CHANNEL = AudioFormat.CHANNEL_IN_MONO;
    private static final int ENCODING = AudioFormat.ENCODING_PCM_16BIT;
    /** 最少录这么久才算一次说话，太短的直接丢掉（多半是误触）。 */
    static final int MIN_SAMPLES = SAMPLE_RATE / 5;
    /**
     * 最多录这么久。
     *
     * 用户可能按着忘了松手，一路录下去会把内存录爆：16k 单声道每秒 32KB，
     * 三分钟就是 5.6MB。60 秒够说很长一段了，到点自动停。
     */
    private static final int MAX_SAMPLES = SAMPLE_RATE * 60;

    private AudioRecord record;
    private Thread thread;
    private volatile boolean recording;
    /** 这一次录到的字节。用 ByteArrayOutputStream 而不是定长数组，长短句都能装。 */
    private final ByteArrayOutputStream sink = new ByteArrayOutputStream();

    /** 开始录音。已经在录的话先停掉上一次。返回 false 表示麦克风打不开。 */
    @SuppressLint("MissingPermission")
    boolean start() {
        discard();
        int min = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING);
        if (min <= 0) {
            min = SAMPLE_RATE / 4;
        }
        // 缓冲区开到最小值的两倍：太小会丢采样，太大松手之后还要等它吐完
        final int buffer = Math.max(min * 2, SAMPLE_RATE / 4);
        try {
            record = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE, CHANNEL, ENCODING, buffer);
        } catch (RuntimeException e) {
            record = null;
            return false;
        }
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            release();
            return false;
        }
        recording = true;
        try {
            record.startRecording();
        } catch (IllegalStateException e) {
            release();
            recording = false;
            return false;
        }
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] chunk = new byte[buffer];
                while (recording && sink.size() < MAX_SAMPLES * 2) {
                    int read = record.read(chunk, 0, chunk.length);
                    if (read < 0) {
                        break;
                    }
                    if (read == 0) {
                        continue;
                    }
                    synchronized (sink) {
                        sink.write(chunk, 0, read);
                    }
                }
            }
        }, "ime-voice-record");
        thread.setDaemon(true);
        thread.start();
        return true;
    }

    /**
     * 停止录音，把录到的采样交出来。
     *
     * @return 16bit 单声道的 PCM；没录到东西、或者短到不像一次说话，都返回 null
     */
    short[] stop() {
        finish();
        byte[] bytes;
        synchronized (sink) {
            bytes = sink.toByteArray();
        }
        if (bytes.length < MIN_SAMPLES * 2) {
            return null;
        }
        short[] samples = new short[bytes.length / 2];
        for (int i = 0; i < samples.length; i++) {
            // 小端：低位字节在前
            samples[i] = (short) ((bytes[i * 2] & 0xff) | ((bytes[i * 2 + 1] & 0xff) << 8));
        }
        return samples;
    }

    /** 放弃这一次录音。 */
    void discard() {
        finish();
        synchronized (sink) {
            sink.reset();
        }
    }

    /** 正在录吗。 */
    boolean isRecording() {
        return recording;
    }

    /**
     * 收尾：先让读取线程看到 recording 变 false 自己退出，再释放麦克风。
     *
     * 顺序不能反。先 release 的话，读取线程下一次 read 会抛 IllegalStateException，
     * 在后台线程上抛出去的异常会让整个进程崩掉。
     */
    private void finish() {
        recording = false;
        if (thread != null) {
            try {
                thread.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            thread = null;
        }
        release();
    }

    private void release() {
        if (record == null) {
            return;
        }
        try {
            if (record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                record.stop();
            }
        } catch (IllegalStateException ignored) {
            // 已经停了
        }
        try {
            record.release();
        } catch (RuntimeException ignored) {
            // 释放失败没有补救办法，后面重建就是了
        }
        record = null;
    }
}
