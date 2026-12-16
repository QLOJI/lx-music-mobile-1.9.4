package com.guichaguri.trackplayer.service;

import android.util.Log;

import androidx.media3.common.C;
import androidx.media3.common.audio.BaseAudioProcessor;
import androidx.media3.common.util.UnstableApi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicReference;

/**
 * ExoPlayer 软件音效处理器。
 *
 * 与桌面端 lx-music-desktop 的 Web Audio 音效链保持同一口径：
 *   均衡器（10 段 peaking biquad，Q=1.41） -> 卷积混响（真实 IR 文件 + 干/湿增益 + 限幅器）
 *   -> 3D 环绕声场（圆形轨迹 + 等功率声像 + 双耳时差）。
 * 升降调仍由 ExoPlayer 的 PlaybackParameters 处理。
 */
@UnstableApi
public final class LXSoundEffectAudioProcessor extends BaseAudioProcessor {
  private static final String TAG = "LXSoundEffect";

  // ---------------------------------------------------------------------------
  // 共享配置（JS -> SoundEffectModule -> 这里）
  // ---------------------------------------------------------------------------
  private static final Object CONFIG_LOCK = new Object();
  private static volatile boolean equalizerEnabled = false;
  private static volatile float[] equalizerGains = new float[10];
  private static volatile long equalizerRevision = 0;

  private static volatile boolean convolutionEnabled = false;
  private static volatile String convolutionFileName = "";
  private static volatile byte[] convolutionWavData = null;
  private static volatile long convolutionFileRevision = 0;
  // 设置原值 0~50，实际使用 /10 作为干/湿增益
  private static volatile float convolutionMainGain = 10f;
  private static volatile float convolutionSendGain = 0f;

  private static volatile boolean pannerEnabled = false;
  private static volatile int pannerSoundR = 5;
  private static volatile int pannerSpeed = 25;

  public static void updateConfig(
      boolean eqEnabled,
      float[] eqGains,
      boolean convEnabled,
      String convFileName,
      byte[] convWavData,
      float convMainGain,
      float convSendGain,
      boolean pannerOn,
      int soundR,
      int speed
  ) {
    synchronized (CONFIG_LOCK) {
      float[] nextGains = eqGains != null ? eqGains.clone() : new float[10];
      if (equalizerEnabled != eqEnabled || !Arrays.equals(equalizerGains, nextGains)) {
        equalizerEnabled = eqEnabled;
        equalizerGains = nextGains;
        equalizerRevision++;
      }

      String nextFileName = convFileName != null ? convFileName : "";
      boolean fileChanged = !nextFileName.equals(convolutionFileName)
          || convWavData != convolutionWavData;
      convolutionEnabled = convEnabled;
      convolutionFileName = nextFileName;
      convolutionWavData = convWavData;
      if (fileChanged) convolutionFileRevision++;
      convolutionMainGain = convMainGain;
      convolutionSendGain = convSendGain;

      pannerEnabled = pannerOn;
      pannerSoundR = soundR;
      pannerSpeed = speed;
    }
  }

  // ---------------------------------------------------------------------------
  // 音频可视化频谱（FFT 256）
  // ---------------------------------------------------------------------------
  private static final int VISUALIZER_FFT_SIZE = 256;
  private static final int VISUALIZER_BIN_COUNT = VISUALIZER_FFT_SIZE / 2;
  private static final int VISUALIZER_FRAME_RATE = 60;
  private static final float VISUALIZER_SMOOTHING = 0.8f;
  private static final float VISUALIZER_MIN_DB = -100f;
  private static final float VISUALIZER_MAX_DB = -30f;
  private static final float[] VISUALIZER_WINDOW = createVisualizerWindow();
  private static final float VISUALIZER_WINDOW_SUM = sumVisualizerWindow();

  private static volatile boolean visualizerEnabled = false;
  private static volatile float[] visualizerSpectrum = new float[VISUALIZER_BIN_COUNT];

  /**
   * 打开/关闭音频可视化频谱计算，由播放详情页的可视化 View 在可见且播放时开启。
   */
  public static void setVisualizerEnabled(boolean enabled) {
    visualizerEnabled = enabled;
  }

  /**
   * 返回最近一帧频谱数据（128 个频段，值域 0~255，对应 Web Audio getByteFrequencyData）。
   */
  public static float[] getVisualizerSpectrum() {
    return visualizerSpectrum;
  }

  private static float[] createVisualizerWindow() {
    float[] window = new float[VISUALIZER_FFT_SIZE];
    double step = 2.0 * Math.PI / (VISUALIZER_FFT_SIZE - 1);
    for (int i = 0; i < VISUALIZER_FFT_SIZE; i++) {
      // Web Audio AnalyserNode 使用的 Blackman 窗
      window[i] = (float) (0.42 - 0.5 * Math.cos(step * i) + 0.08 * Math.cos(2 * step * i));
    }
    return window;
  }

  private static float sumVisualizerWindow() {
    float sum = 0f;
    for (float value : VISUALIZER_WINDOW) sum += value;
    return sum;
  }

  // ---------------------------------------------------------------------------
  // 处理器实例状态
  // ---------------------------------------------------------------------------
  private int sampleRate = 44100;
  private int encoding = C.ENCODING_INVALID;
  private int channelCount = 0;

  private final float[] visualizerRing = new float[VISUALIZER_FFT_SIZE];
  private final float[] visualizerPrevMagnitude = new float[VISUALIZER_BIN_COUNT];
  private final float[] visualizerRe = new float[VISUALIZER_FFT_SIZE];
  private final float[] visualizerIm = new float[VISUALIZER_FFT_SIZE];
  private int visualizerRingPos = 0;
  private int visualizerSampleCount = 0;

  // 均衡器（10 段 peaking biquad，参数与 iOS/桌面端一致）
  private static final float[] EQ_FREQUENCIES = {31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f};
  private static final float EQ_Q = 1.41f;
  private final float[] eqB0 = new float[10];
  private final float[] eqB1 = new float[10];
  private final float[] eqB2 = new float[10];
  private final float[] eqA1 = new float[10];
  private final float[] eqA2 = new float[10];
  private final boolean[] eqBandActive = new boolean[10];
  private final float[][] eqZ1 = new float[2][10];
  private final float[][] eqZ2 = new float[2][10];
  private long appliedEqRevision = -1;
  private int appliedEqSampleRate = -1;
  private boolean appliedEqEnabled = false;
  private boolean eqFilterActive = false;

  // 卷积混响引擎（异步构建，避免在音频线程做重活）
  private static final int CONV_BLOCK_SIZE = 2048;
  private static final int CONV_FFT_SIZE = CONV_BLOCK_SIZE * 2;
  private static final int CONV_HALF_BINS = CONV_BLOCK_SIZE + 1;
  private static final ExecutorService CONV_EXECUTOR = Executors.newSingleThreadExecutor(new ThreadFactory() {
    @Override
    public Thread newThread(Runnable runnable) {
      Thread thread = new Thread(runnable, "LXConvolutionBuilder");
      thread.setDaemon(true);
      return thread;
    }
  });

  private final AtomicReference<ConvolutionBuildResult> convolutionBuildResult = new AtomicReference<>();
  private ConvolutionEngine convolutionEngine;
  private long convolutionEngineFileRevision = Long.MIN_VALUE;
  private int convolutionEngineSampleRate = -1;
  private long convolutionRequestFileRevision = Long.MIN_VALUE;
  private int convolutionRequestSampleRate = -1;
  private long convolutionRequestBuildId = 0;
  private long convolutionNextBuildId = 0;

  private boolean currentConvolutionActive = false;
  private float currentConvolutionDryGain = 1f;
  private float currentConvolutionWetGain = 0f;

  // 限幅器（卷积后，对应桌面端 DynamicsCompressor 的防削波角色）
  private static final float LIMITER_THRESHOLD = 0.98f;
  private float limiterGain = 1f;
  private float limiterAttackCoeff = 0.977f;
  private float limiterReleaseCoeff = 0.9997f;
  private boolean limiterActive = false;

  // 3D 环绕声场
  private float[] pannerLeftDelay = new float[2];
  private float[] pannerRightDelay = new float[2];
  private int pannerLeftWriteIndex = 0;
  private int pannerRightWriteIndex = 0;
  private int pannerMaxDelaySamples = 1;
  private double pannerPhase = 0;
  private boolean pannerWasActive = false;
  private boolean currentPannerActive = false;
  private float currentPannerSoundR = 0.5f;
  private int currentPannerSpeed = 25;

  private final float[] convolutionWet = new float[2];
  private float processedLeft = 0f;
  private float processedRight = 0f;

  @Override
  protected AudioFormat onConfigure(AudioFormat inputAudioFormat) throws UnhandledAudioFormatException {
    if (inputAudioFormat.channelCount != 2) return AudioFormat.NOT_SET;
    if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
        inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) return AudioFormat.NOT_SET;

    sampleRate = inputAudioFormat.sampleRate > 0 ? inputAudioFormat.sampleRate : 44100;
    encoding = inputAudioFormat.encoding;
    channelCount = inputAudioFormat.channelCount;
    configureEffectState();
    return inputAudioFormat;
  }

  private void configureEffectState() {
    appliedEqRevision = -1;
    appliedEqSampleRate = -1;
    appliedEqEnabled = false;
    eqFilterActive = false;
    for (int ch = 0; ch < 2; ch++) {
      Arrays.fill(eqZ1[ch], 0f);
      Arrays.fill(eqZ2[ch], 0f);
    }

    limiterAttackCoeff = (float) Math.exp(-1.0 / (0.001 * sampleRate));
    limiterReleaseCoeff = (float) Math.exp(-1.0 / (0.08 * sampleRate));
    limiterGain = 1f;

    pannerMaxDelaySamples = Math.max((int) Math.round(sampleRate * 0.00075), 1);
    pannerLeftDelay = new float[pannerMaxDelaySamples + 2];
    pannerRightDelay = new float[pannerMaxDelaySamples + 2];
    resetPannerState();

    convolutionEngine = null;
    convolutionEngineFileRevision = Long.MIN_VALUE;
    convolutionEngineSampleRate = -1;
    convolutionRequestFileRevision = Long.MIN_VALUE;
    convolutionRequestSampleRate = -1;
    convolutionBuildResult.set(null);
    convolutionRequestBuildId = ++convolutionNextBuildId;
  }

  private void resetPannerState() {
    pannerLeftWriteIndex = 0;
    pannerRightWriteIndex = 0;
    pannerPhase = 0.0;
    pannerWasActive = false;
    Arrays.fill(pannerLeftDelay, 0f);
    Arrays.fill(pannerRightDelay, 0f);
  }

  @Override
  protected void onFlush() {
    for (int ch = 0; ch < 2; ch++) {
      Arrays.fill(eqZ1[ch], 0f);
      Arrays.fill(eqZ2[ch], 0f);
    }
    limiterGain = 1f;
    resetPannerState();
    if (convolutionEngine != null) convolutionEngine.reset();
    Arrays.fill(visualizerRing, 0f);
    Arrays.fill(visualizerPrevMagnitude, 0f);
    visualizerRingPos = 0;
    visualizerSampleCount = 0;
    visualizerSpectrum = new float[VISUALIZER_BIN_COUNT];
  }

  private void updateConvolutionEngineState() {
    ConvolutionBuildResult result = convolutionBuildResult.getAndSet(null);
    if (result != null && result.buildId == convolutionRequestBuildId) {
      convolutionEngine = result.engine;
      convolutionEngineFileRevision = result.fileRevision;
      convolutionEngineSampleRate = result.sampleRate;
    }

    boolean hasConvolution = convolutionEnabled && !convolutionFileName.isEmpty();
    if (!hasConvolution || sampleRate <= 0) {
      convolutionEngine = null;
      convolutionEngineFileRevision = Long.MIN_VALUE;
      convolutionEngineSampleRate = -1;
      convolutionRequestFileRevision = Long.MIN_VALUE;
      convolutionRequestSampleRate = -1;
      return;
    }

    long fileRevision = convolutionFileRevision;
    if (convolutionEngine != null &&
        convolutionEngineFileRevision == fileRevision &&
        convolutionEngineSampleRate == sampleRate) {
      return;
    }
    if (convolutionEngine != null) {
      convolutionEngine = null;
    }
    if (convolutionRequestFileRevision == fileRevision &&
        convolutionRequestSampleRate == sampleRate) {
      return;
    }

    convolutionRequestFileRevision = fileRevision;
    convolutionRequestSampleRate = sampleRate;
    final long buildId = ++convolutionNextBuildId;
    convolutionRequestBuildId = buildId;
    final byte[] wavData = convolutionWavData;
    final int targetSampleRate = sampleRate;
    final long requestFileRevision = fileRevision;
    CONV_EXECUTOR.execute(new Runnable() {
      @Override
      public void run() {
        ConvolutionEngine engine = null;
        try {
          engine = buildConvolutionEngine(wavData, targetSampleRate);
        } catch (Throwable err) {
          Log.w(TAG, "Build convolution engine failed: " + err.getMessage());
        }
        convolutionBuildResult.set(new ConvolutionBuildResult(buildId, requestFileRevision, targetSampleRate, engine));
      }
    });
  }

  private void refreshEqualizerIfNeeded() {
    long revision = equalizerRevision;
    if (revision == appliedEqRevision && sampleRate == appliedEqSampleRate) return;

    boolean enabled = equalizerEnabled;
    float[] gains = equalizerGains;
    boolean hasBand = false;
    if (enabled && gains != null) {
      for (float gain : gains) {
        if (Math.abs(gain) >= 0.01f) {
          hasBand = true;
          break;
        }
      }
    }
    boolean nextActive = enabled && hasBand;
    boolean resetStates = appliedEqRevision < 0 || appliedEqSampleRate != sampleRate || appliedEqEnabled != nextActive;

    for (int band = 0; band < EQ_FREQUENCIES.length; band++) {
      float gain = gains != null && band < gains.length ? gains[band] : 0f;
      if (!nextActive || Math.abs(gain) < 0.01f) {
        eqBandActive[band] = false;
        eqB0[band] = 1f;
        eqB1[band] = 0f;
        eqB2[band] = 0f;
        eqA1[band] = 0f;
        eqA2[band] = 0f;
        continue;
      }
      double amplitude = Math.pow(10.0, gain / 40.0);
      double omega = 2.0 * Math.PI * EQ_FREQUENCIES[band] / sampleRate;
      double cosOmega = Math.cos(omega);
      double sinOmega = Math.sin(omega);
      double alpha = sinOmega / (2.0 * EQ_Q);
      double b0 = 1.0 + alpha * amplitude;
      double b1 = -2.0 * cosOmega;
      double b2 = 1.0 - alpha * amplitude;
      double a0 = 1.0 + alpha / amplitude;
      double a1 = -2.0 * cosOmega;
      double a2 = 1.0 - alpha / amplitude;
      eqB0[band] = (float) (b0 / a0);
      eqB1[band] = (float) (b1 / a0);
      eqB2[band] = (float) (b2 / a0);
      eqA1[band] = (float) (a1 / a0);
      eqA2[band] = (float) (a2 / a0);
      eqBandActive[band] = true;
    }

    if (resetStates) {
      for (int ch = 0; ch < 2; ch++) {
        Arrays.fill(eqZ1[ch], 0f);
        Arrays.fill(eqZ2[ch], 0f);
      }
    }
    eqFilterActive = nextActive;
    appliedEqEnabled = nextActive;
    appliedEqRevision = revision;
    appliedEqSampleRate = sampleRate;
  }

  @Override
  public void queueInput(ByteBuffer inputBuffer) {
    if (channelCount != 2 || encoding == C.ENCODING_INVALID) {
      replaceOutputBuffer(inputBuffer.remaining()).put(inputBuffer).flip();
      return;
    }

    int frameSize = encoding == C.ENCODING_PCM_FLOAT ? 8 : 4;
    int frames = inputBuffer.remaining() / frameSize;
    ByteBuffer output = replaceOutputBuffer(inputBuffer.remaining());
    if (frames <= 0) {
      inputBuffer.position(inputBuffer.limit());
      output.flip();
      return;
    }

    updateConvolutionEngineState();
    refreshEqualizerIfNeeded();

    boolean hasConvolution = convolutionEnabled && !convolutionFileName.isEmpty();
    currentConvolutionActive = hasConvolution;
    currentConvolutionDryGain = hasConvolution ? (convolutionMainGain / 10f) : 1f;
    currentConvolutionWetGain = hasConvolution ? (convolutionSendGain / 10f) : 0f;

    refreshPannerConfig();
    limiterActive = eqFilterActive || hasConvolution || currentPannerActive || pannerEnabled;

    inputBuffer.order(ByteOrder.nativeOrder());
    output.order(ByteOrder.nativeOrder());
    if (encoding == C.ENCODING_PCM_FLOAT) {
      FloatBuffer in = inputBuffer.asFloatBuffer();
      FloatBuffer out = output.asFloatBuffer();
      for (int i = 0; i < frames; i++) {
        float left = in.get();
        float right = in.get();
        feedVisualizerSample((left + right) * 0.5f);
        processSample(left, right);
        out.put(processedLeft);
        out.put(processedRight);
      }
    } else {
      ShortBuffer in = inputBuffer.asShortBuffer();
      ShortBuffer out = output.asShortBuffer();
      for (int i = 0; i < frames; i++) {
        float left = in.get() / 32768f;
        float right = in.get() / 32768f;
        feedVisualizerSample((left + right) * 0.5f);
        processSample(left, right);
        out.put((short) Math.max(-32768, Math.min(32767, Math.round(processedLeft * 32767f))));
        out.put((short) Math.max(-32768, Math.min(32767, Math.round(processedRight * 32767f))));
      }
    }
    inputBuffer.position(inputBuffer.limit());
    output.position(frames * frameSize);
    output.flip();
  }

  private void refreshPannerConfig() {
    currentPannerActive = pannerEnabled;
    float rawR = Math.max(0.1f, Math.min(pannerSoundR, 30));
    currentPannerSoundR = Math.max(0.1f, Math.min(rawR / 10f, 3f));
    currentPannerSpeed = Math.max(1, Math.min(pannerSpeed, 50));
    if (currentPannerActive && !pannerWasActive) {
      resetPannerState();
      pannerWasActive = true;
    } else if (!currentPannerActive && pannerWasActive) {
      pannerWasActive = false;
    }
  }

  private void processSample(float inputLeft, float inputRight) {
    float left = inputLeft;
    float right = inputRight;

    // 1) 均衡器
    if (eqFilterActive) {
      left = processEqualizer(left, 0);
      right = processEqualizer(right, 1);
    }

    // 2) 卷积混响（真实 IR；与桌面端一致：干声 mainGain/10，湿声 sendGain/10）
    if (currentConvolutionActive) {
      ConvolutionEngine engine = convolutionEngine;
      if (engine != null) {
        convolutionWet[0] = 0f;
        convolutionWet[1] = 0f;
        engine.processFrame(left, right, convolutionWet);
        left = left * currentConvolutionDryGain + convolutionWet[0] * currentConvolutionWetGain;
        right = right * currentConvolutionDryGain + convolutionWet[1] * currentConvolutionWetGain;
      } else {
        left *= currentConvolutionDryGain;
        right *= currentConvolutionDryGain;
      }
    }

    // 3) 限幅器
    if (limiterActive) {
      float peak = Math.max(Math.abs(left), Math.abs(right));
      float targetGain = peak > LIMITER_THRESHOLD ? LIMITER_THRESHOLD / peak : 1f;
      float coeff = targetGain < limiterGain ? limiterAttackCoeff : limiterReleaseCoeff;
      limiterGain = coeff * limiterGain + (1f - coeff) * targetGain;
      if (limiterGain < 0f) limiterGain = 0f;
      else if (limiterGain > 1f) limiterGain = 1f;
      left *= limiterGain;
      right *= limiterGain;
    }

    // 4) 3D 环绕声场
    if (currentPannerActive) {
      processPannerSample(left, right);
      left = processedLeft;
      right = processedRight;
    }

    processedLeft = Math.max(-1f, Math.min(1f, left));
    processedRight = Math.max(-1f, Math.min(1f, right));
  }

  private float processEqualizer(float sample, int channel) {
    float output = sample;
    for (int band = 0; band < EQ_FREQUENCIES.length; band++) {
      if (!eqBandActive[band]) continue;
      float z1 = eqZ1[channel][band];
      float z2 = eqZ2[channel][band];
      float filtered = eqB0[band] * output + z1;
      z1 = eqB1[band] * output - eqA1[band] * filtered + z2;
      z2 = eqB2[band] * output - eqA2[band] * filtered;
      eqZ1[channel][band] = z1;
      eqZ2[channel][band] = z2;
      output = filtered;
    }
    return output;
  }

  private void processPannerSample(float inputLeft, float inputRight) {
    // 对应桌面端 PannerNode：rad 每 speed*2ms 转 1°（默认 speed=25 时 20°/s）
    double phaseStep = (Math.PI / 180.0) * (500.0 / (double) currentPannerSpeed) / (double) sampleRate;
    double angle = pannerPhase;
    pannerPhase += phaseStep;
    if (pannerPhase >= Math.PI * 2.0) pannerPhase -= Math.PI * 2.0;

    double sinAngle = Math.sin(angle);
    double cosAngle = Math.cos(angle);
    double radius = currentPannerSoundR;
    double x = sinAngle * radius;
    double y = cosAngle * radius;
    double z = cosAngle * radius;
    double distance = Math.sqrt(x * x + y * y + z * z);
    // Web Audio PannerNode 默认 inverse 距离模型：refDistance=1, rolloffFactor=1
    float attenuation = distance <= 1.0 ? 1f : (float) (1.0 / distance);
    float normalizedX = (float) Math.max(-1.0, Math.min(1.0, sinAngle));
    float leftGain = attenuation * (float) Math.sqrt(0.5 * (1.0 - normalizedX));
    float rightGain = attenuation * (float) Math.sqrt(0.5 * (1.0 + normalizedX));
    float backFactor = z > 0 ? Math.max(0.72f, 1f - 0.12f * (float) z) : 1f;
    float sidePreserve = 0.28f * attenuation;
    int itdSamples = Math.round(Math.abs(normalizedX) * pannerMaxDelaySamples);

    float mid = 0.5f * (inputLeft + inputRight);
    float side = 0.5f * (inputLeft - inputRight);
    float delayedLeft = pushAndReadPannerDelay(
        pannerLeftDelay, true,
        mid * leftGain * backFactor,
        normalizedX > 0f ? itdSamples : 0
    );
    float delayedRight = pushAndReadPannerDelay(
        pannerRightDelay, false,
        mid * rightGain * backFactor,
        normalizedX < 0f ? itdSamples : 0
    );
    processedLeft = Math.max(-1f, Math.min(1f, delayedLeft + side * sidePreserve));
    processedRight = Math.max(-1f, Math.min(1f, delayedRight - side * sidePreserve));
  }

  private float pushAndReadPannerDelay(float[] buffer, boolean left, float input, int delaySamples) {
    int bufferCount = buffer.length;
    int delay = Math.max(0, Math.min(delaySamples, bufferCount - 1));
    int writeIndex = left ? pannerLeftWriteIndex : pannerRightWriteIndex;
    buffer[writeIndex] = input;
    int readIndex = writeIndex - delay;
    while (readIndex < 0) readIndex += bufferCount;
    float output = buffer[readIndex];
    writeIndex++;
    if (writeIndex >= bufferCount) writeIndex = 0;
    if (left) pannerLeftWriteIndex = writeIndex;
    else pannerRightWriteIndex = writeIndex;
    return output;
  }

  // ---------------------------------------------------------------------------
  // 音频可视化
  // ---------------------------------------------------------------------------
  private void feedVisualizerSample(float sample) {
    if (!visualizerEnabled) return;
    visualizerRing[visualizerRingPos] = sample;
    visualizerRingPos = (visualizerRingPos + 1) % VISUALIZER_FFT_SIZE;
    visualizerSampleCount++;
    int interval = sampleRate > 0 ? Math.max(1, sampleRate / VISUALIZER_FRAME_RATE) : 735;
    if (visualizerSampleCount < interval) return;
    visualizerSampleCount = 0;
    computeVisualizerSpectrum();
  }

  private void computeVisualizerSpectrum() {
    int start = visualizerRingPos;
    for (int i = 0; i < VISUALIZER_FFT_SIZE; i++) {
      visualizerRe[i] = visualizerRing[(start + i) % VISUALIZER_FFT_SIZE] * VISUALIZER_WINDOW[i];
      visualizerIm[i] = 0f;
    }
    fft(visualizerRe, visualizerIm, false);

    float[] spectrum = new float[VISUALIZER_BIN_COUNT];
    float dbRange = VISUALIZER_MAX_DB - VISUALIZER_MIN_DB;
    for (int i = 0; i < VISUALIZER_BIN_COUNT; i++) {
      double magnitude = 2.0 * Math.sqrt(
          (double) visualizerRe[i] * visualizerRe[i] + (double) visualizerIm[i] * visualizerIm[i]
      ) / VISUALIZER_WINDOW_SUM;
      float smoothed = visualizerPrevMagnitude[i] * VISUALIZER_SMOOTHING
          + (float) magnitude * (1f - VISUALIZER_SMOOTHING);
      visualizerPrevMagnitude[i] = smoothed;

      double db = 20.0 * Math.log10(Math.max(smoothed, 1e-7f));
      float value = (float) ((db - VISUALIZER_MIN_DB) / dbRange * 255.0);
      if (value < 0f) value = 0f;
      else if (value > 255f) value = 255f;
      spectrum[i] = value;
    }
    visualizerSpectrum = spectrum;
  }

  private static void fft(float[] re, float[] im, boolean inverse) {
    int n = re.length;
    int j = 0;
    for (int i = 0; i < n; i++) {
      if (i < j) {
        float tempRe = re[i];
        re[i] = re[j];
        re[j] = tempRe;
        float tempIm = im[i];
        im[i] = im[j];
        im[j] = tempIm;
      }
      int bit = n >> 1;
      while ((j & bit) != 0 && bit > 0) {
        j ^= bit;
        bit >>= 1;
      }
      j ^= bit;
    }

    double direction = inverse ? 2.0 : -2.0;
    for (int len = 2; len <= n; len <<= 1) {
      double angle = direction * Math.PI / len;
      float wRe = (float) Math.cos(angle);
      float wIm = (float) Math.sin(angle);
      for (int i = 0; i < n; i += len) {
        float curRe = 1f;
        float curIm = 0f;
        int half = len >> 1;
        for (int k = 0; k < half; k++) {
          int u = i + k;
          int v = u + half;
          float vr = re[v] * curRe - im[v] * curIm;
          float vi = re[v] * curIm + im[v] * curRe;
          re[v] = re[u] - vr;
          im[v] = im[u] - vi;
          re[u] += vr;
          im[u] += vi;
          float nextRe = curRe * wRe - curIm * wIm;
          curIm = curRe * wIm + curIm * wRe;
          curRe = nextRe;
        }
      }
    }
    if (inverse) {
      float scale = 1f / n;
      for (int i = 0; i < n; i++) {
        re[i] *= scale;
        im[i] *= scale;
      }
    }
  }

  // ---------------------------------------------------------------------------
  // 卷积混响引擎（分区 FFT 卷积，等价于 iOS/桌面端 Web Audio ConvolverNode）
  // ---------------------------------------------------------------------------
  private static final class ConvolutionBuildResult {
    final long buildId;
    final long fileRevision;
    final int sampleRate;
    final ConvolutionEngine engine;

    ConvolutionBuildResult(long buildId, long fileRevision, int sampleRate, ConvolutionEngine engine) {
      this.buildId = buildId;
      this.fileRevision = fileRevision;
      this.sampleRate = sampleRate;
      this.engine = engine;
    }
  }

  private static final class WavFileData {
    final int sampleRate;
    final float[][] channels;

    WavFileData(int sampleRate, float[][] channels) {
      this.sampleRate = sampleRate;
      this.channels = channels;
    }
  }

  private static ConvolutionEngine buildConvolutionEngine(byte[] wavData, int targetSampleRate) {
    if (wavData == null || wavData.length < 44 || targetSampleRate <= 0) return null;
    WavFileData wav = parseWav(wavData);
    if (wav == null) return null;
    float[][] channels = new float[wav.channels.length][];
    for (int ch = 0; ch < wav.channels.length; ch++) {
      float[] channel = wav.channels[ch];
      if (Math.abs(wav.sampleRate - targetSampleRate) > 1) {
        channel = resample(channel, wav.sampleRate, targetSampleRate);
      }
      channels[ch] = channel;
    }
    normalizeImpulseResponse(channels, targetSampleRate);
    return new ConvolutionEngine(channels);
  }

  private static WavFileData parseWav(byte[] data) {
    try {
      ByteBuffer buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
      int length = data.length;
      int position = 12;
      int audioFormat = 0;
      int channels = 0;
      int sampleRate = 0;
      int bitsPerSample = 0;
      int dataOffset = -1;
      int dataSize = 0;
      while (position + 8 <= length) {
        buffer.position(position);
        char[] idChars = new char[4];
        for (int i = 0; i < 4; i++) idChars[i] = (char) (buffer.get() & 0xFF);
        String chunkId = new String(idChars);
        long chunkSize = buffer.getInt() & 0xFFFFFFFFL;
        int chunkStart = position + 8;
        if ("fmt ".equals(chunkId) && chunkSize >= 16 && chunkStart + 16 <= length) {
          buffer.position(chunkStart);
          audioFormat = buffer.getShort() & 0xFFFF;
          channels = buffer.getShort() & 0xFFFF;
          sampleRate = buffer.getInt();
          buffer.getInt(); // byteRate
          buffer.getShort(); // blockAlign
          bitsPerSample = buffer.getShort() & 0xFFFF;
        } else if ("data".equals(chunkId)) {
          dataOffset = chunkStart;
          dataSize = (int) Math.min(chunkSize, length - chunkStart);
        }
        long next = (long) chunkStart + chunkSize + (chunkSize & 1L);
        if (next <= position) break;
        if (next > Integer.MAX_VALUE) break;
        position = (int) next;
      }
      if (audioFormat != 1 || channels <= 0 || channels > 4 || sampleRate <= 0 ||
          bitsPerSample != 16 || dataOffset < 0 || dataSize <= 0) {
        return null;
      }
      int frames = dataSize / (channels * 2);
      if (frames <= 0) return null;
      float[][] result = new float[channels][frames];
      buffer.position(dataOffset);
      for (int frame = 0; frame < frames; frame++) {
        for (int ch = 0; ch < channels; ch++) {
          short value = buffer.getShort();
          result[ch][frame] = value / 32768f;
        }
      }
      return new WavFileData(sampleRate, result);
    } catch (Throwable err) {
      Log.w(TAG, "Parse WAV failed: " + err.getMessage());
      return null;
    }
  }

  private static float[] resample(float[] input, int inputSampleRate, int outputSampleRate) {
    if (input.length == 0 || inputSampleRate <= 0 || outputSampleRate <= 0 ||
        Math.abs(inputSampleRate - outputSampleRate) <= 0.5) {
      return input;
    }
    double ratio = (double) outputSampleRate / (double) inputSampleRate;
    int outputLength = Math.max(1, (int) Math.round(input.length * ratio));
    if (outputLength == input.length) return input;
    float[] output = new float[outputLength];
    int maxIndex = input.length - 1;
    for (int index = 0; index < outputLength; index++) {
      double position = index / ratio;
      int lower = Math.max(0, Math.min((int) Math.floor(position), maxIndex));
      int upper = Math.max(0, Math.min(lower + 1, maxIndex));
      float fraction = (float) (position - lower);
      if (lower == upper) {
        output[index] = input[lower];
      } else {
        output[index] = input[lower] * (1f - fraction) + input[upper] * fraction;
      }
    }
    return output;
  }

  /**
   * Web Audio ConvolverNode 的 IR 归一化（与 iOS 实现一致）。
   */
  private static void normalizeImpulseResponse(float[][] channels, int sampleRate) {
    int channelCount = channels.length;
    if (channelCount == 0) return;
    int length = 0;
    for (float[] channel : channels) length = Math.max(length, channel.length);
    if (length <= 0) return;

    double totalPower = 0.0;
    for (float[] channel : channels) {
      double channelPower = 0.0;
      for (float sample : channel) channelPower += sample * sample;
      totalPower += channelPower;
    }
    float power = (float) Math.sqrt(totalPower / (double) (channelCount * length));
    final float minPower = 0.000125f;
    if (Float.isNaN(power) || Float.isInfinite(power) || power < minPower) power = minPower;
    float scale = (1f / power) * 0.00125f;
    scale *= 44100f / (float) sampleRate;
    if (channelCount == 4) scale *= 0.5f;
    if (scale == 1f) return;
    for (float[] channel : channels) {
      for (int i = 0; i < channel.length; i++) channel[i] *= scale;
    }
  }

  private static final class ConvolutionEngine {
    private final int blockSize = CONV_BLOCK_SIZE;
    private final int fftSize = CONV_FFT_SIZE;
    private final int halfBins = CONV_HALF_BINS;
    private final int outputChannels = 2;
    private final int inputChannels = 2;
    private final int partitionCount;
    private final int[][] routeIrChannel = new int[2][2];

    // filterRe[out][in][partition][bin]
    private final float[][][][] filterRe;
    private final float[][][][] filterIm;
    private final float[][][] historyRe;
    private final float[][][] historyIm;
    private final float[][] overlaps = new float[2][];
    private final float[][] inputBuffer = new float[2][];
    private final float[][] outputBuffer = new float[2][];
    private final float[] fftRe = new float[CONV_FFT_SIZE];
    private final float[] fftIm = new float[CONV_FFT_SIZE];
    private final float[] sumHalfRe = new float[CONV_HALF_BINS];
    private final float[] sumHalfIm = new float[CONV_HALF_BINS];

    private int inputFill = 0;
    private int outputReadIndex = 0;
    private boolean hasOutput = false;
    private int historyWriteIndex = 0;

    ConvolutionEngine(float[][] irChannels) {
      int irChannelCount = irChannels.length;
      for (int out = 0; out < 2; out++) Arrays.fill(routeIrChannel[out], -1);
      if (irChannelCount >= 4) {
        routeIrChannel[0][0] = 0;
        routeIrChannel[0][1] = 2;
        routeIrChannel[1][0] = 1;
        routeIrChannel[1][1] = 3;
      } else if (irChannelCount >= 2) {
        routeIrChannel[0][0] = 0;
        routeIrChannel[1][1] = 1;
      } else if (irChannelCount == 1) {
        routeIrChannel[0][0] = 0;
      }

      int impulseLength = 0;
      for (float[] channel : irChannels) impulseLength = Math.max(impulseLength, channel.length);
      partitionCount = Math.max(1, (int) Math.ceil((double) impulseLength / (double) blockSize));

      filterRe = new float[outputChannels][inputChannels][][];
      filterIm = new float[outputChannels][inputChannels][][];
      for (int out = 0; out < outputChannels; out++) {
        for (int in = 0; in < inputChannels; in++) {
          int irChannel = routeIrChannel[out][in];
          if (irChannel < 0) continue;
          float[] impulse = irChannels[Math.min(irChannel, irChannelCount - 1)];
          float[][] routeRe = new float[partitionCount][];
          float[][] routeIm = new float[partitionCount][];
          for (int partition = 0; partition < partitionCount; partition++) {
            int start = partition * blockSize;
            int end = Math.min(start + blockSize, impulse.length);
            Arrays.fill(fftRe, 0f);
            Arrays.fill(fftIm, 0f);
            if (start < end) {
              System.arraycopy(impulse, start, fftRe, 0, end - start);
            }
            fft(fftRe, fftIm, false);
            routeRe[partition] = Arrays.copyOf(fftRe, halfBins);
            routeIm[partition] = Arrays.copyOf(fftIm, halfBins);
          }
          filterRe[out][in] = routeRe;
          filterIm[out][in] = routeIm;
        }
      }

      historyRe = new float[inputChannels][partitionCount][];
      historyIm = new float[inputChannels][partitionCount][];
      for (int in = 0; in < inputChannels; in++) {
        for (int partition = 0; partition < partitionCount; partition++) {
          historyRe[in][partition] = new float[halfBins];
          historyIm[in][partition] = new float[halfBins];
        }
      }
      for (int ch = 0; ch < 2; ch++) {
        overlaps[ch] = new float[blockSize];
        inputBuffer[ch] = new float[blockSize];
        outputBuffer[ch] = new float[blockSize];
      }
    }

    void reset() {
      inputFill = 0;
      outputReadIndex = 0;
      hasOutput = false;
      historyWriteIndex = 0;
      for (int ch = 0; ch < 2; ch++) {
        Arrays.fill(overlaps[ch], 0f);
        Arrays.fill(inputBuffer[ch], 0f);
        Arrays.fill(outputBuffer[ch], 0f);
      }
      for (int in = 0; in < inputChannels; in++) {
        for (int partition = 0; partition < partitionCount; partition++) {
          Arrays.fill(historyRe[in][partition], 0f);
          Arrays.fill(historyIm[in][partition], 0f);
        }
      }
    }

    /**
     * 输入当前一帧立体声，输出上一块的卷积湿声（无湿声时输出 0）。
     * 干声由调用方即时混入，避免整块缓冲带来的干声延迟。
     */
    void processFrame(float left, float right, float[] wetOut) {
      if (hasOutput && outputReadIndex < blockSize) {
        wetOut[0] = outputBuffer[0][outputReadIndex];
        wetOut[1] = outputBuffer[1][outputReadIndex];
        outputReadIndex++;
        if (outputReadIndex >= blockSize) {
          hasOutput = false;
          outputReadIndex = 0;
        }
      } else {
        wetOut[0] = 0f;
        wetOut[1] = 0f;
      }

      inputBuffer[0][inputFill] = left;
      inputBuffer[1][inputFill] = right;
      inputFill++;
      if (inputFill >= blockSize) {
        processBlock();
        inputFill = 0;
        outputReadIndex = 0;
        hasOutput = true;
      }
    }

    private void processBlock() {
      int currentHistoryIndex = historyWriteIndex;

      for (int in = 0; in < inputChannels; in++) {
        Arrays.fill(fftRe, 0f);
        Arrays.fill(fftIm, 0f);
        System.arraycopy(inputBuffer[in], 0, fftRe, 0, blockSize);
        fft(fftRe, fftIm, false);
        float[] historyReSlot = historyRe[in][currentHistoryIndex];
        float[] historyImSlot = historyIm[in][currentHistoryIndex];
        System.arraycopy(fftRe, 0, historyReSlot, 0, halfBins);
        System.arraycopy(fftIm, 0, historyImSlot, 0, halfBins);
      }

      for (int out = 0; out < outputChannels; out++) {
        Arrays.fill(sumHalfRe, 0f);
        Arrays.fill(sumHalfIm, 0f);
        for (int in = 0; in < inputChannels; in++) {
          float[][] routeRe = filterRe[out][in];
          if (routeRe == null) continue;
          float[][] routeIm = filterIm[out][in];
          float[][] historyReForInput = historyRe[in];
          float[][] historyImForInput = historyIm[in];
          for (int partition = 0; partition < partitionCount; partition++) {
            int historyIndex = currentHistoryIndex + partitionCount - partition;
            if (historyIndex >= partitionCount) historyIndex -= partitionCount;
            float[] hRe = historyReForInput[historyIndex];
            float[] hIm = historyImForInput[historyIndex];
            float[] fRe = routeRe[partition];
            float[] fIm = routeIm[partition];
            for (int i = 0; i < halfBins; i++) {
              float fr = fRe[i];
              float fi = fIm[i];
              float hr = hRe[i];
              float hi = hIm[i];
              sumHalfRe[i] += fr * hr - fi * hi;
              sumHalfIm[i] += fr * hi + fi * hr;
            }
          }
        }

        // 半谱还原为共轭对称全谱后逆变换
        for (int i = 0; i < halfBins; i++) {
          fftRe[i] = sumHalfRe[i];
          fftIm[i] = sumHalfIm[i];
        }
        for (int i = 1; i < blockSize; i++) {
          int mirror = fftSize - i;
          fftRe[mirror] = sumHalfRe[i];
          fftIm[mirror] = -sumHalfIm[i];
        }
        fft(fftRe, fftIm, true);

        float[] overlap = overlaps[out];
        float[] output = outputBuffer[out];
        for (int i = 0; i < blockSize; i++) {
          output[i] = fftRe[i] + overlap[i];
        }
        System.arraycopy(fftRe, blockSize, overlap, 0, blockSize);
      }

      historyWriteIndex = currentHistoryIndex + 1;
      if (historyWriteIndex >= partitionCount) historyWriteIndex = 0;
    }
  }
}
