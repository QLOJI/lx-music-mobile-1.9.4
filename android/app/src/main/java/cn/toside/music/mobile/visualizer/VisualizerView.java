package cn.toside.music.mobile.visualizer;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

import com.guichaguri.trackplayer.service.LXSoundEffectAudioProcessor;

/**
 * 播放详情页底部的音频频谱可视化 View。
 *
 * 频谱数据来自 TrackPlayer 音频链里 LXSoundEffectAudioProcessor 计算的 FFT 结果，
 * 绘制算法（柱宽、频率平均、柱高、底部对齐）与桌面端 AudioVisualizer.vue 保持一致。
 */
public class VisualizerView extends View {
  private static final int DEFAULT_COLOR = 0x338DCCAB;

  private final Paint paint = new Paint();
  private final float[] dataArray = new float[128];

  private boolean active = false;
  private boolean running = false;
  private boolean attached = false;

  private int canvasWidth = 0;
  private int canvasHeight = 0;
  private float maxHeight = 0f;
  private float barWidth = 0f;

  private final Runnable frameRunnable = new Runnable() {
    @Override
    public void run() {
      if (!running) return;
      invalidate();
      postOnAnimation(this);
    }
  };

  public VisualizerView(Context context) {
    super(context);
    init();
  }

  public VisualizerView(Context context, AttributeSet attrs) {
    super(context, attrs);
    init();
  }

  private void init() {
    paint.setAntiAlias(false);
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(DEFAULT_COLOR);
    setWillNotDraw(false);
  }

  public void setVisualizerColor(String color) {
    paint.setColor(parseColor(color));
    invalidate();
  }

  public void setActive(boolean active) {
    this.active = active;
    updateRunningState();
  }

  @Override
  protected void onAttachedToWindow() {
    super.onAttachedToWindow();
    attached = true;
    updateRunningState();
  }

  @Override
  protected void onDetachedFromWindow() {
    attached = false;
    updateRunningState();
    super.onDetachedFromWindow();
  }

  private void updateRunningState() {
    boolean shouldRun = attached && active;
    if (shouldRun == running) return;
    running = shouldRun;
    LXSoundEffectAudioProcessor.setVisualizerEnabled(shouldRun);
    removeCallbacks(frameRunnable);
    if (shouldRun) postOnAnimation(frameRunnable);
  }

  @Override
  protected void onSizeChanged(int w, int h, int oldw, int oldh) {
    super.onSizeChanged(w, h, oldw, oldh);
    canvasWidth = w;
    canvasHeight = h;
    // 与桌面端一致：最大高度为可视区域的 40%
    maxHeight = Math.round(h * 0.4f / 255f * 10000f) / 10000f;
    barWidth = getBarWidth(w);
    invalidate();
  }

  private static float getBarWidth(float width) {
    float barWidth = (width / 128f) * 2.5f;
    float singleWidth = width / 86f;
    float diffWidth = barWidth - singleWidth;
    if (diffWidth > 32f) return width / 128f;
    if (diffWidth > 12f) return singleWidth;
    return barWidth;
  }

  @Override
  protected void onDraw(Canvas canvas) {
    super.onDraw(canvas);
    if (canvasWidth <= 0 || canvasHeight <= 0 || barWidth <= 0f) return;

    float[] spectrum = LXSoundEffectAudioProcessor.getVisualizerSpectrum();
    if (spectrum == null) return;
    int length = Math.min(spectrum.length, dataArray.length);
    System.arraycopy(spectrum, 0, dataArray, 0, length);
    for (int i = length; i < dataArray.length; i++) dataArray[i] = 0f;

    final int maxNum = 255;
    float frequencyAvg = 0f;
    for (int i = 0; i < dataArray.length; i++) {
      int mult = i / maxNum;
      int num = (mult % 2 == 0) ? (i - maxNum * mult) : (maxNum - (i - maxNum * mult));
      float value = num > 90 ? 0f : dataArray[num + 20];
      frequencyAvg += value * 1.2f;
    }
    frequencyAvg /= dataArray.length;
    frequencyAvg *= 1.4f;
    frequencyAvg /= maxNum;

    float x = 0f;
    for (int i = 0; i < dataArray.length; i++) {
      if (x > canvasWidth) break;
      float barHeight = (dataArray[i] * frequencyAvg + dataArray[i] * 0.42f) * maxHeight;
      if (barHeight > 0f) {
        // 底部边界固定对齐 View 底部（即屏幕底部），宽度铺满
        canvas.drawRect(x, canvasHeight - barHeight, x + barWidth, canvasHeight, paint);
      }
      x += barWidth;
    }
  }

  private static int parseColor(String color) {
    if (color == null) return DEFAULT_COLOR;
    String value = color.trim().toLowerCase();
    if (value.isEmpty()) return DEFAULT_COLOR;
    try {
      if (value.startsWith("rgb")) {
        int open = value.indexOf('(');
        int close = value.lastIndexOf(')');
        if (open < 0 || close <= open) return DEFAULT_COLOR;
        String[] parts = value.substring(open + 1, close).split(",");
        if (parts.length < 3) return DEFAULT_COLOR;
        int r = clamp255(Float.parseFloat(parts[0].trim()));
        int g = clamp255(Float.parseFloat(parts[1].trim()));
        int b = clamp255(Float.parseFloat(parts[2].trim()));
        float alpha = parts.length >= 4 ? Float.parseFloat(parts[3].trim()) : 1f;
        if (alpha <= 1f) alpha = Math.max(0f, alpha) * 255f;
        return Color.argb(clamp255(alpha), r, g, b);
      }
      if (value.startsWith("#")) {
        if (value.length() == 7) return Color.parseColor("#FF" + value.substring(1));
        return Color.parseColor(value);
      }
      return Color.parseColor(value);
    } catch (Throwable ignored) {
      return DEFAULT_COLOR;
    }
  }

  private static int clamp255(float value) {
    if (value < 0f) return 0;
    if (value > 255f) return 255;
    return Math.round(value);
  }
}
