package cn.toside.music.mobile.soundEffect;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.audiofx.EnvironmentalReverb;
import android.media.audiofx.Equalizer;
import android.media.audiofx.PresetReverb;
import android.media.audiofx.Virtualizer;
import android.os.Build;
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
 * AudioEffect 优先挂到 ExoPlayer 的真实 AudioTrack session（由 TrackPlayer 的
 * LXAudioSession 广播过来），拿不到时才退回全局输出 mix。
 * 需要 MODIFY_AUDIO_SETTINGS 权限；部分车机不开放音效时静默跳过，不影响播放。
 */
public class SoundEffectModule extends ReactContextBaseJavaModule {
  private static final String TAG = "LXSoundEffect";
  private static final String ACTION_SESSION_CHANGED = "com.guichaguri.trackplayer.LX_AUDIO_SESSION_CHANGED";
  private static final String EXTRA_SESSION_ID = "session_id";
  private static final int FALLBACK_SESSION_ID = 0;
  private static final float[] EQ_FREQUENCIES = {
      31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f,
  };

  private Equalizer equalizer;
  private PresetReverb reverb;
  private EnvironmentalReverb environmentalReverb;
  private Virtualizer virtualizer;
  private boolean invalidated = false;
  private int sessionId = FALLBACK_SESSION_ID;
  private ReadableMap currentConfig;
  private boolean softwareReverbEnabled = false;
  private int softwareReverbPreset = 0;
  private boolean softwarePannerEnabled = false;
  private int softwarePannerSoundR = 5;
  private boolean softwareDspWarned = false;

  private final BroadcastReceiver sessionReceiver = new BroadcastReceiver() {
    @Override
    public void onReceive(Context context, Intent intent) {
      int nextSessionId = intent.getIntExtra(EXTRA_SESSION_ID, 0);
      if (nextSessionId <= 0) return;
      synchronized (SoundEffectModule.this) {
        if (invalidated || nextSessionId == sessionId) return;
        sessionId = nextSessionId;
        releaseEffects();
        if (currentConfig != null) applyConfig(currentConfig);
      }
    }
  };

  public SoundEffectModule(ReactApplicationContext reactContext) {
    super(reactContext);
    registerSessionReceiver(reactContext);
  }

  private void registerSessionReceiver(ReactApplicationContext context) {
    try {
      IntentFilter filter = new IntentFilter(ACTION_SESSION_CHANGED);
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        context.registerReceiver(sessionReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
      } else {
        context.registerReceiver(sessionReceiver, filter);
      }
    } catch (Throwable err) {
      Log.w(TAG, "register session receiver failed: " + err.getMessage());
    }
  }

  @Override
  public String getName() {
    return "SoundEffectModule";
  }

  @ReactMethod
  public void updateConfig(ReadableMap config, Promise promise) {
    synchronized (this) {
      if (!invalidated) {
        currentConfig = config;
        try {
          applyConfig(config);
        } catch (Throwable err) {
          // 车机/部分 ROM 不允许音效，不要因此阻断播放。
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

  private void applyConfig(ReadableMap config) {
    ReadableMap equalizerConfig = getMap(config, "equalizer");
    ReadableMap convolutionConfig = getMap(config, "convolution");
    ReadableMap pannerConfig = getMap(config, "panner");

    applyEqualizer(equalizerConfig);
    applyConvolution(convolutionConfig);
    applyPanner(pannerConfig);
    // pitchShifter 在 Android AudioEffect 中没有等价实现，忽略。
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

  private int getEffectSessionId() {
    return sessionId > 0 ? sessionId : FALLBACK_SESSION_ID;
  }

  private void ensureEqualizer() {
    if (equalizer != null) return;
    try {
      equalizer = new Equalizer(0, getEffectSessionId());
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
    softwareReverbEnabled = enabled && fileName != null && !fileName.isEmpty();
    softwareReverbPreset = softwareReverbEnabled ? mapReverbPreset(fileName) : 0;
    // 系统混响在部分车机上会被静默忽略，统一交给 PCM 处理器，避免双重混响。
    if (reverb != null) {
      try {
        reverb.setEnabled(false);
      } catch (Throwable ignored) {
        // ignore
      }
    }
    if (environmentalReverb != null) {
      try {
        environmentalReverb.setEnabled(false);
      } catch (Throwable ignored) {
        // ignore
      }
    }
    updateSoftwareDsp();
  }

  private void configureEnvironmentalReverb(String fileName) {
    String name = fileName.toLowerCase();
    long decayMs = 1800;
    short roomLevel = -1600;
    short reverbLevel = -500;
    if (name.contains("church") || name.contains("largehall")) {
      decayMs = 5200;
      roomLevel = -900;
      reverbLevel = -250;
    } else if (name.contains("hall") || name.contains("matrix")) {
      decayMs = 3600;
      roomLevel = -1200;
      reverbLevel = -350;
    } else if (name.contains("cinema") || name.contains("dining") || name.contains("spring")) {
      decayMs = 2800;
      roomLevel = -1400;
      reverbLevel = -450;
    } else if (name.contains("restaurant") || name.contains("living")) {
      decayMs = 2100;
      roomLevel = -1700;
      reverbLevel = -600;
    } else if (name.contains("telephone")) {
      decayMs = 650;
      roomLevel = -2400;
      reverbLevel = -900;
    }
    environmentalReverb.setDecayTime(decayMs);
    environmentalReverb.setRoomLevel(roomLevel);
    environmentalReverb.setReverbLevel(reverbLevel);
    environmentalReverb.setDensity((short) 1000);
    environmentalReverb.setDiffusion((short) 1000);
    environmentalReverb.setDecayHFRatio((short) 850);
    environmentalReverb.setDecayLFRatio((short) 950);
    environmentalReverb.setReflectionsLevel((short) -1200);
    environmentalReverb.setReflectionsDelay(20);
  }

  private void ensureReverb() {
    if (environmentalReverb != null || reverb != null) return;
    try {
      environmentalReverb = new EnvironmentalReverb(0, getEffectSessionId());
      return;
    } catch (Throwable err) {
      Log.w(TAG, "EnvironmentalReverb unavailable: " + err.getMessage());
      environmentalReverb = null;
    }
    try {
      reverb = new PresetReverb(0, getEffectSessionId());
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

    softwarePannerEnabled = config.hasKey("enabled") && config.getBoolean("enabled");
    softwarePannerSoundR = config.hasKey("soundR") ? config.getInt("soundR") : 5;
    // 系统 Virtualizer 已废弃且车机经常不支持，统一走 PCM 立体声扩展。
    if (virtualizer != null) {
      try {
        virtualizer.setEnabled(false);
      } catch (Throwable ignored) {
        // ignore
      }
    }
    updateSoftwareDsp();
  }

  private void updateSoftwareDsp() {
    try {
      Class<?> processor = Class.forName("com.guichaguri.trackplayer.service.LXSoundEffectAudioProcessor");
      processor.getMethod("updateConfig", boolean.class, int.class, boolean.class, int.class)
          .invoke(null, softwareReverbEnabled, softwareReverbPreset, softwarePannerEnabled, softwarePannerSoundR);
    } catch (Throwable err) {
      if (!softwareDspWarned) {
        softwareDspWarned = true;
        Log.w(TAG, "Software DSP unavailable: " + err.getMessage());
      }
    }
  }

  @SuppressWarnings("deprecation")
  private void ensureVirtualizer() {
    if (virtualizer != null) return;
    try {
      virtualizer = new Virtualizer(0, getEffectSessionId());
    } catch (Throwable err) {
      Log.w(TAG, "Virtualizer unavailable: " + err.getMessage());
      virtualizer = null;
    }
  }

  @Override
  public void onCatalystInstanceDestroy() {
    synchronized (this) {
      invalidated = true;
      try {
        getReactApplicationContext().unregisterReceiver(sessionReceiver);
      } catch (Throwable ignored) {
        // ignore
      }
      releaseEffects();
    }
  }

  private void releaseEffects() {
    release(equalizer);
    release(reverb);
    release(environmentalReverb);
    release(virtualizer);
    equalizer = null;
    reverb = null;
    environmentalReverb = null;
    virtualizer = null;
  }

  private static void release(Object effect) {
    if (effect == null) return;
    try {
      if (effect instanceof Equalizer) ((Equalizer) effect).release();
      else if (effect instanceof PresetReverb) ((PresetReverb) effect).release();
      else if (effect instanceof EnvironmentalReverb) ((EnvironmentalReverb) effect).release();
      else if (effect instanceof Virtualizer) ((Virtualizer) effect).release();
    } catch (Throwable ignored) {
      // ignore
    }
  }
}
