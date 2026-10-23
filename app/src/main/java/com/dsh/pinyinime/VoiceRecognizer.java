package com.dsh.pinyinime;

import android.content.res.AssetManager;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult;
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig;
import com.k2fsa.sherpa.onnx.OfflineStream;

/**
 * 把一段 PCM 变成文字，全部在设备上算。
 *
 * <p>模型是 SenseVoice（阿里的多语言语音模型），选它的理由只有一条：它对噪声和
 * 低信噪比的音频更稳，而"气声"（压着嗓子说、声带不怎么振动）恰恰是低信噪比里
 * 最难的一档。<b>它不是专门为气声训练的</b> —— 公开的中文离线模型里没有这种专门
 * 版本，这一点在 README 的已知限制里写清楚了，不让用户以为买了什么特别的模型。
 *
 * <p>上下文是 {@link OfflineRecognizer}：模型只加载一次，之后每次识别新建一个
 * stream 喂音频。加载本身很贵（要读 239MB 的 onnx），所以不能每次都说"重新加载"。
 */
final class VoiceRecognizer {

    /** 采样率必须和 {@link VoiceRecorder#SAMPLE_RATE} 一致。 */
    private static final int SAMPLE_RATE = VoiceRecorder.SAMPLE_RATE;
    /**
     * 模型要的特征维度。SenseVoice 吃 80 维梅尔谱，这是它导出时就定死的，
     * 填错了会在 native 层直接崩，不是抛 Java 异常。
     */
    private static final int FEATURE_DIM = 80;

    private OfflineRecognizer recognizer;

    /** 模型加载好了吗。 */
    boolean isReady() {
        return recognizer != null;
    }

    /**
     * 加载模型。
     *
     * @param modelPath  onnx 的绝对路径
     * @param tokensPath tokens.txt 的绝对路径
     * @throws RuntimeException native 层加载失败时抛出（文件损坏、架构不对等）
     */
    void load(String modelPath, String tokensPath) {
        release();
        OfflineSenseVoiceModelConfig senseVoice = new OfflineSenseVoiceModelConfig();
        senseVoice.setModel(modelPath);
        // 语言固定中文。留 auto 让模型自己判也能用，但每一次都多一层不确定：
        // 一段很短的气声，模型有可能判成日语，出来就是一串假名。
        senseVoice.setLanguage("zh");
        // 阿拉伯数字转成中文数字（"2024" → "二零二四"）。输入法上屏的是正文，
        // 保留阿拉伯数字会让"两千零二十四"这种读法变成 "2024"，反而不像写出来的话
        senseVoice.setUseInverseTextNormalization(false);

        OfflineModelConfig model = new OfflineModelConfig();
        model.setSenseVoice(senseVoice);
        model.setTokens(tokensPath);
        // 两个线程：再多在手机上收益很小，还要和键盘抢 CPU
        model.setNumThreads(2);
        model.setDebug(false);
        model.setProvider("cpu");

        OfflineRecognizerConfig config = new OfflineRecognizerConfig();
        config.setFeatConfig(new FeatureConfig(SAMPLE_RATE, FEATURE_DIM, 0f));
        config.setModelConfig(model);

        // **assetManager 必须传 null**：模型在应用私有目录里、用的是绝对路径。
        //
        // 这里最初照官方示例传了 getAssets()，理由是"加载器先试 assets、读不到再按
        // 绝对路径 fopen"。实测恰恰相反：带着非 null 的 assetManager 去读绝对路径，
        // sherpa-onnx 只打两条警告（"You are using an absolute path ... but
        // assetManager is NOT set to null"）然后 `Read binary file: Load ... failed`
        // 在 native 层直接 abort —— Java 这边连异常都接不到，整个输入法进程被
        // SIGABRT 杀掉，用户看到的就是按住空格说完话、键盘没了。
        recognizer = new OfflineRecognizer(null, config);
    }

    /**
     * 识别一段 16bit 单声道 PCM。
     *
     * <p>这个方法会阻塞（decode 是同步的），不能在主线程上调用。一段 5 秒的话
     * 在手机上大约要几百毫秒到一秒。
     *
     * @return 识别出来的文本；没有模型或者识别不出东西时返回空串
     */
    String recognize(short[] pcm) {
        if (recognizer == null || pcm == null || pcm.length == 0) {
            return "";
        }
        float[] samples = new float[pcm.length];
        for (int i = 0; i < pcm.length; i++) {
            // sherpa-onnx 吃的是 [-1, 1] 的浮点，不是 16bit 整数
            samples[i] = pcm[i] / 32768f;
        }
        OfflineStream stream = recognizer.createStream();
        try {
            stream.acceptWaveform(samples, SAMPLE_RATE);
            recognizer.decode(stream);
            OfflineRecognizerResult result = recognizer.getResult(stream);
            String text = result == null ? "" : result.getText();
            return text == null ? "" : text.trim();
        } finally {
            // stream 持有 native 内存，不释放的话每识别一次漏一块
            stream.release();
        }
    }

    /** 释放模型占的内存。退出语音模式、或者下次换模型时调用。 */
    void release() {
        if (recognizer != null) {
            try {
                recognizer.release();
            } catch (RuntimeException ignored) {
                // native 那边已经没了
            }
            recognizer = null;
        }
    }

    /** 给测试和诊断用：确认 AssetManager 那条路也能走通。 */
    void loadFromAssets(AssetManager assets, String modelName, String tokensName) {
        release();
        OfflineSenseVoiceModelConfig senseVoice = new OfflineSenseVoiceModelConfig();
        senseVoice.setModel(modelName);
        senseVoice.setLanguage("zh");
        senseVoice.setUseInverseTextNormalization(false);

        OfflineModelConfig model = new OfflineModelConfig();
        model.setSenseVoice(senseVoice);
        model.setTokens(tokensName);
        model.setNumThreads(1);
        model.setProvider("cpu");

        OfflineRecognizerConfig config = new OfflineRecognizerConfig();
        config.setFeatConfig(new FeatureConfig(SAMPLE_RATE, FEATURE_DIM, 0f));
        config.setModelConfig(model);
        recognizer = new OfflineRecognizer(assets, config);
    }
}
