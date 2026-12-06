package com.guichaguri.trackplayer.service;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;
import androidx.media3.common.util.UnstableApi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;

/**
 * ExoPlayer 软件音效处理器。
 *
 * 系统 AudioEffect 在部分车机/耳机上不可用，或者 Virtualizer 已被废弃，所以混响和 3D
 * 环绕在 AudioTrack 前通过 PCM 处理兜底；均衡器仍走系统 Equalizer，升降调走
 * PlaybackParameters。
 */
@UnstableApi
public final class LXSoundEffectAudioProcessor extends BaseAudioProcessor {
  private static volatile boolean reverbEnabled = false;
  private static volatile int reverbPreset = 0;
  private static volatile boolean pannerEnabled = false;
  private static volatile int pannerSoundR = 5;

  public static void updateConfig(boolean reverb, int preset, boolean panner, int soundR) {
    reverbEnabled = reverb;
    reverbPreset = preset;
    pannerEnabled = panner;
    pannerSoundR = soundR;
  }

  private int sampleRate = 44100;
  private int encoding = C.ENCODING_INVALID;
  private int channelCount = 0;

  private final float[][][] combBuffers = new float[2][4][];
  private final int[][] combPositions = new int[2][4];
  private final float[][][] allpassBuffers = new float[2][2][];
  private final int[][] allpassPositions = new int[2][2];
  private int[] combDelays = new int[4];
  private int[] allpassDelays = new int[2];
  private float processedLeft = 0f;
  private float processedRight = 0f;

  @Override
  protected AudioFormat onConfigure(AudioFormat inputAudioFormat) throws UnhandledAudioFormatException {
    if (inputAudioFormat.channelCount != 2) return AudioFormat.NOT_SET;
    if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
        inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) return AudioFormat.NOT_SET;

    sampleRate = inputAudioFormat.sampleRate;
    encoding = inputAudioFormat.encoding;
    channelCount = inputAudioFormat.channelCount;
    configureBuffers();
    return inputAudioFormat;
  }

  private void configureBuffers() {
    int scale = sampleRate > 0 ? sampleRate : 44100;
    int[] baseComb = {1557, 1617, 1491, 1425};
    int[] baseAllpass = {225, 556};
    for (int i = 0; i < 4; i++) {
      combDelays[i] = Math.max(1, baseComb[i] * scale / 44100);
    }
    for (int i = 0; i < 2; i++) {
      allpassDelays[i] = Math.max(1, baseAllpass[i] * scale / 44100);
    }
    for (int ch = 0; ch < 2; ch++) {
      for (int i = 0; i < 4; i++) {
        combBuffers[ch][i] = new float[combDelays[i]];
        combPositions[ch][i] = 0;
      }
      for (int i = 0; i < 2; i++) {
        allpassBuffers[ch][i] = new float[allpassDelays[i]];
        allpassPositions[ch][i] = 0;
      }
    }
  }

  @Override
  protected void onFlush() {
    for (int ch = 0; ch < 2; ch++) {
      for (int i = 0; i < 4; i++) {
        if (combBuffers[ch][i] != null) {
          java.util.Arrays.fill(combBuffers[ch][i], 0f);
          combPositions[ch][i] = 0;
        }
      }
      for (int i = 0; i < 2; i++) {
        if (allpassBuffers[ch][i] != null) {
          java.util.Arrays.fill(allpassBuffers[ch][i], 0f);
          allpassPositions[ch][i] = 0;
        }
      }
    }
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

    inputBuffer.order(ByteOrder.nativeOrder());
    output.order(ByteOrder.nativeOrder());
    if (encoding == C.ENCODING_PCM_FLOAT) {
      FloatBuffer in = inputBuffer.asFloatBuffer();
      FloatBuffer out = output.asFloatBuffer();
      for (int i = 0; i < frames; i++) {
        processSample(in.get(), in.get());
        out.put(processedLeft);
        out.put(processedRight);
      }
    } else {
      ShortBuffer in = inputBuffer.asShortBuffer();
      ShortBuffer out = output.asShortBuffer();
      for (int i = 0; i < frames; i++) {
        float left = in.get() / 32768f;
        float right = in.get() / 32768f;
        processSample(left, right);
        out.put((short) Math.max(-32768, Math.min(32767, Math.round(processedLeft * 32767f))));
        out.put((short) Math.max(-32768, Math.min(32767, Math.round(processedRight * 32767f))));
      }
    }
    inputBuffer.position(inputBuffer.limit());
    output.position(frames * frameSize);
    output.flip();
  }

  private void processSample(float left, float right) {
    if (reverbEnabled) {
      left = processReverb(0, left);
      right = processReverb(1, right);
    }
    if (pannerEnabled) {
      float mid = (left + right) * 0.5f;
      float side = (left - right) * 0.5f;
      float width = 1.0f + Math.max(1, Math.min(30, pannerSoundR)) * 0.035f;
      left = mid + side * width;
      right = mid - side * width;
    }
    processedLeft = Math.max(-1f, Math.min(1f, left));
    processedRight = Math.max(-1f, Math.min(1f, right));
  }

  private float processReverb(int channel, float input) {
    float preset = Math.max(0, Math.min(6, reverbPreset));
    float feedback = 0.62f + preset * 0.028f;
    float wetMix = 0.22f + preset * 0.022f;
    float wet = 0f;
    for (int i = 0; i < 4; i++) {
      float[] delay = combBuffers[channel][i];
      if (delay == null || delay.length == 0) continue;
      int pos = combPositions[channel][i];
      float value = delay[pos];
      delay[pos] = input + value * feedback;
      combPositions[channel][i] = (pos + 1) % delay.length;
      wet += value;
    }
    wet *= 0.25f;
    for (int i = 0; i < 2; i++) {
      float[] delay = allpassBuffers[channel][i];
      if (delay == null || delay.length == 0) continue;
      int pos = allpassPositions[channel][i];
      float delayed = delay[pos];
      float output = -wet + delayed;
      delay[pos] = wet + delayed * 0.5f;
      allpassPositions[channel][i] = (pos + 1) % delay.length;
      wet = output;
    }
    return input * (1f - wetMix * 0.5f) + wet * wetMix;
  }
}
