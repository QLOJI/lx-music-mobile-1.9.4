package cn.toside.music.mobile.visualizer;

import androidx.annotation.Nullable;

import com.facebook.react.uimanager.SimpleViewManager;
import com.facebook.react.uimanager.ThemedReactContext;
import com.facebook.react.uimanager.annotations.ReactProp;

public class VisualizerViewManager extends SimpleViewManager<VisualizerView> {
  @Override
  public String getName() {
    return "LXAudioVisualizerView";
  }

  @Override
  protected VisualizerView createViewInstance(ThemedReactContext reactContext) {
    return new VisualizerView(reactContext);
  }

  @ReactProp(name = "color")
  public void setColorProp(VisualizerView view, @Nullable String color) {
    view.setVisualizerColor(color);
  }

  @ReactProp(name = "active", defaultBoolean = false)
  public void setActiveProp(VisualizerView view, boolean active) {
    view.setActive(active);
  }
}
