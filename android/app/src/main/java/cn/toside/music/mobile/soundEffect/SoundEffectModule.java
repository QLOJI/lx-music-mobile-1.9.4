package cn.toside.music.mobile.soundEffect;

import android.util.Log;

import com.facebook.react.bridge.Promise;
import com.facebook.react.bridge.ReactApplicationContext;
import com.facebook.react.bridge.ReactContextBaseJavaModule;
import com.facebook.react.bridge.ReactMethod;
import com.facebook.react.bridge.ReadableArray;
import com.facebook.react.bridge.ReadableMap;
import com.guichaguri.trackplayer.service.LXSoundEffectAudioProcessor;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * Android 音效桥接。
 *
 * 全部音效（10 段均衡器、IR 卷积环境混响、3D 环绕）都在 ExoPlayer 音频链里的
 * LXSoundEffectAudioProcessor 用 PCM 软件处理，与桌面端 Web Audio 音效链保持同一口径，
 * 不再依赖系统 Equalizer / EnvironmentalReverb（很多机型上系统 AudioEffect 被忽略或失灵）。
 * 环境混响的 IR 文件放在 android/app/src/main/assets/filters/ 下。
 */
public class SoundEffectModule extends ReactContextBaseJavaModule {
  private static final String TAG = "LXSoundEffect";
  private static final String CONVOLUTION_ASSET_DIR = "filters/";

  private final Map<String, byte[]> wavCache = new HashMap<>();
  private boolean invalidated = false;

  private boolean equalizerEnabled = false;
  private float[] equalizerGains = new float[10];

  private boolean convolutionEnabled = false;
  private String convolutionFileName = "";
  private byte[] convolutionWav = null;
  private float convolutionMainGain = 10f;
  private float convolutionSendGain = 0f;

  private boolean pannerEnabled = false;
  private int pannerSoundR = 5;
  private int pannerSpeed = 25;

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
          pushConfig();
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
    pushConfig();
  }

  private static ReadableMap getMap(ReadableMap map, String key) {
    if (map == null || !map.hasKey(key) || map.isNull(key)) return null;
    return map.getMap(key);
  }

  private void applyEqualizer(ReadableMap config) {
    if (config == null) return;
    equalizerEnabled = !config.hasKey("enabled") || config.getBoolean("enabled");
    float[] gains = new float[10];
    ReadableArray array = config.hasKey("gains") && !config.isNull("gains")
        ? config.getArray("gains")
        : null;
    if (array != null) {
      int count = Math.min(array.size(), gains.length);
      for (int i = 0; i < count; i++) {
        gains[i] = (float) array.getDouble(i);
      }
    }
    equalizerGains = gains;
  }

  private void applyConvolution(ReadableMap config) {
    if (config == null) return;
    boolean enabled = config.hasKey("enabled") && config.getBoolean("enabled");
    String fileName = config.hasKey("fileName") && !config.isNull("fileName")
        ? config.getString("fileName")
        : "";
    if (fileName == null) fileName = "";
    convolutionEnabled = enabled && !fileName.isEmpty();
    convolutionFileName = fileName;
    convolutionMainGain = readFloat(config, "mainGain", 10f);
    convolutionSendGain = readFloat(config, "sendGain", 0f);
    if (convolutionEnabled) {
      convolutionWav = loadWavAsset(fileName);
      if (convolutionWav == null) {
        Log.w(TAG, "Convolution IR asset not found: " + CONVOLUTION_ASSET_DIR + fileName);
      }
    } else {
      convolutionWav = null;
    }
  }

  private void applyPanner(ReadableMap config) {
    if (config == null) return;
    pannerEnabled = config.hasKey("enabled") && config.getBoolean("enabled");
    int soundR = config.hasKey("soundR") && !config.isNull("soundR")
        ? (int) Math.round(config.getDouble("soundR"))
        : 5;
    int speed = config.hasKey("speed") && !config.isNull("speed")
        ? (int) Math.round(config.getDouble("speed"))
        : 25;
    pannerSoundR = Math.max(1, Math.min(soundR, 30));
    pannerSpeed = Math.max(1, Math.min(speed, 50));
  }

  private static float readFloat(ReadableMap map, String key, float defaultValue) {
    if (map == null || !map.hasKey(key) || map.isNull(key)) return defaultValue;
    return (float) map.getDouble(key);
  }

  private byte[] loadWavAsset(String fileName) {
    if (wavCache.containsKey(fileName)) return wavCache.get(fileName);
    byte[] data = null;
    InputStream input = null;
    ByteArrayOutputStream output = null;
    try {
      input = getReactApplicationContext().getAssets().open(CONVOLUTION_ASSET_DIR + fileName);
      output = new ByteArrayOutputStream();
      byte[] buffer = new byte[8192];
      int read;
      while ((read = input.read(buffer)) >= 0) {
        output.write(buffer, 0, read);
      }
      data = output.toByteArray();
    } catch (Throwable err) {
      Log.w(TAG, "Load convolution asset failed: " + err.getMessage());
      data = null;
    } finally {
      try {
        if (input != null) input.close();
      } catch (Throwable ignored) {
        // ignore
      }
      try {
        if (output != null) output.close();
      } catch (Throwable ignored) {
        // ignore
      }
    }
    wavCache.put(fileName, data);
    return data;
  }

  private void pushConfig() {
    try {
      LXSoundEffectAudioProcessor.updateConfig(
          equalizerEnabled,
          equalizerGains,
          convolutionEnabled,
          convolutionFileName,
          convolutionWav,
          convolutionMainGain,
          convolutionSendGain,
          pannerEnabled,
          pannerSoundR,
          pannerSpeed
      );
    } catch (Throwable err) {
      Log.w(TAG, "Software DSP update failed: " + err.getMessage());
    }
  }

  @Override
  public void onCatalystInstanceDestroy() {
    synchronized (this) {
      invalidated = true;
      wavCache.clear();
    }
  }
}
