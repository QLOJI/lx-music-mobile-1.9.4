package cn.toside.music.mobile.soundEffect;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.audiofx.Equalizer;
import android.os.Build;
import android.util.Log;

import com.facebook.react.bridge.Promise;
import com.facebook.react.bridge.ReactApplicationContext;
import com.facebook.react.bridge.ReactContextBaseJavaModule;
import com.facebook.react.bridge.ReactMethod;
import com.facebook.react.bridge.ReadableArray;
import com.facebook.react.bridge.ReadableMap;

/**
 * Android 音效桥接。
 *
 * 均衡器走系统 Equalizer，挂到 ExoPlayer 的真实 AudioTrack session；
 * 环境混响与 3D 环绕交给 TrackPlayer 音频链里的 LXSoundEffectAudioProcessor
 * 做 PCM 处理，避免部分车机/ROM 直接忽略 AudioEffect。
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
    applyEqualizer(getMap(config, "equalizer"));
    applyConvolution(getMap(config, "convolution"));
    applyPanner(getMap(config, "panner"));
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
    updateSoftwareDsp();
  }

  private static int mapReverbPreset(String fileName) {
    String name = fileName.toLowerCase();
    if (name.contains("telephone")) return 0;
    if (name.contains("church") || name.contains("largehall")) return 6;
    if (name.contains("hall") || name.contains("matrix")) return 4;
    if (name.contains("cinema") || name.contains("dining") || name.contains("spring")) return 3;
    if (name.contains("restaurant") || name.contains("living")) return 2;
    if (name.contains("s3_r1") || name.contains("stereo")) return 5;
    return 1;
  }

  private void applyPanner(ReadableMap config) {
    if (config == null) return;
    softwarePannerEnabled = config.hasKey("enabled") && config.getBoolean("enabled");
    softwarePannerSoundR = config.hasKey("soundR") ? config.getInt("soundR") : 5;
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
    if (equalizer == null) return;
    try {
      equalizer.release();
    } catch (Throwable ignored) {
      // ignore
    }
    equalizer = null;
  }
}
