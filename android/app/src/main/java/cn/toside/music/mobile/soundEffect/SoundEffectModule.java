package cn.toside.music.mobile.soundEffect;

import android.media.audiofx.Equalizer;
import android.media.audiofx.PresetReverb;
import android.media.audiofx.Virtualizer;
import android.util.Log;

import com.facebook.react.bridge.Promise;
import com.facebook.react.bridge.ReactApplicationContext;
import com.facebook.react.bridge.ReactContextBaseJavaModule;
import com.facebook.react.bridge.ReactMethod;
import com.facebook.react.bridge.ReadableArray;
import com.facebook.react.bridge.ReadableMap;

/**
 * Android 端音效桥接。
 *
 * Android 没有与 iOS AVAudioMix 等价的逐样本处理入口，这里使用系统的
 * AudioEffect 链路做可用范围内的等价实现：
 * - 10 段 EQ -> android.media.audiofx.Equalizer（按设备实际频段自动映射）
 * - 环境音效 -> PresetReverb（按 IR 名称映射到系统混响预设）
 * - 3D 环绕 -> Virtualizer
 * - 升降调 Android 系统 AudioEffect 不提供，保留设置但不处理
 *
 * AudioEffect 使用 session 0（全局输出混音），需要 MODIFY_AUDIO_SETTINGS 权限。
 * 部分设备/车机不开放全局效果，此时会静默跳过，不影响播放。
 */
public class SoundEffectModule extends ReactContextBaseJavaModule {
  private static final String TAG = "LXSoundEffect";
  private static final int GLOBAL_SESSION_ID = 0;
  private static final float[] EQ_FREQUENCIES = {
      31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f,
  };

  private Equalizer equalizer;
  private PresetReverb reverb;
  private Virtualizer virtualizer;
  private boolean invalidated = false;

  public SoundEffectModule(ReactApplicationContext reactContext) {
    super(reactContext);
  }

  @Override
  public String getName() {
    return "SoundEffectModule";
  }

  @ReactMethod
  public void updateConfig(ReadableMap config, Promise promise) {
    synchronized (this) {
      if (!invalidated) {
        try {
          ReadableMap equalizerConfig = getMap(config, "equalizer");
          ReadableMap convolutionConfig = getMap(config, "convolution");
          ReadableMap pannerConfig = getMap(config, "panner");

          applyEqualizer(equalizerConfig);
          applyConvolution(convolutionConfig);
          applyPanner(pannerConfig);
          // pitchShifter 在 Android AudioEffect 中没有等价实现，忽略。
        } catch (Throwable err) {
          // 车机/部分 ROM 不允许全局音效，不要因此阻断播放。
          Log.w(TAG, "updateConfig failed: " + err.getMessage());
        }
      }
      promise.resolve(null);
    }
  }

  @ReactMethod
  public void updateEqualizerConfig(ReadableMap config, Promise promise) {
    synchronized (this) {
      if (!invalidated) {
        try {
          applyEqualizer(config);
        } catch (Throwable err) {
          Log.w(TAG, "updateEqualizerConfig failed: " + err.getMessage());
        }
      }
      promise.resolve(null);
    }
  }

  private static ReadableMap getMap(ReadableMap map, String key) {
    if (map == null || !map.hasKey(key) || map.isNull(key)) return null;
    return map.getMap(key);
  }

  private void applyEqualizer(ReadableMap config) {
    if (config == null) return;

    boolean enabled = !config.hasKey("enabled") || config.getBoolean("enabled");
    if (!enabled) {
      if (equalizer != null) {
        try {
          equalizer.setEnabled(false);
        } catch (Throwable ignored) {
          // ignore
        }
      }
      return;
    }

    ensureEqualizer();
    if (equalizer == null) return;

    ReadableArray gains = config.hasKey("gains") && !config.isNull("gains")
        ? config.getArray("gains")
        : null;

    short[] levelRange = equalizer.getBandLevelRange();
    int bandCount = equalizer.getNumberOfBands();
    for (short band = 0; band < bandCount; band++) {
      int centerHz = equalizer.getCenterFreq(band) / 1000;
      float gainDb = nearestGain(centerHz, gains);
      int levelMb = Math.round(gainDb * 100f);
      levelMb = Math.max(levelRange[0], Math.min(levelRange[1], levelMb));
      equalizer.setBandLevel(band, (short) levelMb);
    }
    equalizer.setEnabled(true);
  }

  private void ensureEqualizer() {
    if (equalizer != null) return;
    try {
      equalizer = new Equalizer(0, GLOBAL_SESSION_ID);
    } catch (Throwable err) {
      Log.w(TAG, "Equalizer unavailable: " + err.getMessage());
      equalizer = null;
    }
  }

  private static float nearestGain(int centerHz, ReadableArray gains) {
    if (gains == null || gains.size() == 0) return 0f;
    int nearestIndex = 0;
    float nearestDistance = Float.MAX_VALUE;
    for (int i = 0; i < EQ_FREQUENCIES.length; i++) {
      float distance = Math.abs(EQ_FREQUENCIES[i] - centerHz);
      if (distance < nearestDistance) {
        nearestDistance = distance;
        nearestIndex = i;
      }
    }
    if (nearestIndex >= gains.size()) return 0f;
    return (float) gains.getDouble(nearestIndex);
  }

  private void applyConvolution(ReadableMap config) {
    if (config == null) return;

    boolean enabled = config.hasKey("enabled") && config.getBoolean("enabled");
    String fileName = config.hasKey("fileName") && !config.isNull("fileName")
        ? config.getString("fileName")
        : "";
    if (!enabled || fileName == null || fileName.isEmpty()) {
      if (reverb != null) {
        try {
          reverb.setEnabled(false);
        } catch (Throwable ignored) {
          // ignore
        }
      }
      return;
    }

    ensureReverb();
    if (reverb == null) return;

    try {
      reverb.setPreset(mapReverbPreset(fileName));
      reverb.setEnabled(true);
    } catch (Throwable err) {
      Log.w(TAG, "PresetReverb failed: " + err.getMessage());
    }
  }

  private void ensureReverb() {
    if (reverb != null) return;
    try {
      reverb = new PresetReverb(0, GLOBAL_SESSION_ID);
    } catch (Throwable err) {
      Log.w(TAG, "PresetReverb unavailable: " + err.getMessage());
      reverb = null;
    }
  }

  private static short mapReverbPreset(String fileName) {
    String name = fileName.toLowerCase();
    if (name.contains("telephone")) return PresetReverb.PRESET_NONE;
    if (name.contains("church") || name.contains("largehall")) return PresetReverb.PRESET_LARGEHALL;
    if (name.contains("hall") || name.contains("matrix")) return PresetReverb.PRESET_MEDIUMHALL;
    if (name.contains("cinema") || name.contains("dining") || name.contains("spring")) {
      return PresetReverb.PRESET_LARGEROOM;
    }
    if (name.contains("restaurant") || name.contains("living")) return PresetReverb.PRESET_MEDIUMROOM;
    if (name.contains("s3_r1") || name.contains("stereo")) return PresetReverb.PRESET_PLATE;
    return PresetReverb.PRESET_SMALLROOM;
  }

  private void applyPanner(ReadableMap config) {
    if (config == null) return;

    boolean enabled = config.hasKey("enabled") && config.getBoolean("enabled");
    if (!enabled) {
      if (virtualizer != null) {
        try {
          virtualizer.setEnabled(false);
        } catch (Throwable ignored) {
          // ignore
        }
      }
      return;
    }

    ensureVirtualizer();
    if (virtualizer == null) return;

    try {
      int soundR = config.hasKey("soundR") ? config.getInt("soundR") : 5;
      short strength = (short) Math.max(0, Math.min(1000, soundR * 33));
      virtualizer.setStrength(strength);
      virtualizer.setEnabled(true);
    } catch (Throwable err) {
      Log.w(TAG, "Virtualizer failed: " + err.getMessage());
    }
  }

  @SuppressWarnings("deprecation")
  private void ensureVirtualizer() {
    if (virtualizer != null) return;
    try {
      virtualizer = new Virtualizer(0, GLOBAL_SESSION_ID);
    } catch (Throwable err) {
      Log.w(TAG, "Virtualizer unavailable: " + err.getMessage());
      virtualizer = null;
    }
  }

  @Override
  public void onCatalystInstanceDestroy() {
    synchronized (this) {
      invalidated = true;
      release(equalizer);
      release(reverb);
      release(virtualizer);
      equalizer = null;
      reverb = null;
      virtualizer = null;
    }
  }

  private static void release(Object effect) {
    if (effect == null) return;
    try {
      if (effect instanceof Equalizer) ((Equalizer) effect).release();
      else if (effect instanceof PresetReverb) ((PresetReverb) effect).release();
      else if (effect instanceof Virtualizer) ((Virtualizer) effect).release();
    } catch (Throwable ignored) {
      // ignore
    }
  }
}
