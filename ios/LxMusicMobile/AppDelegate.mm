#import "AppDelegate.h"
#import <ReactNativeNavigation/ReactNativeNavigation.h>
#import <React/RCTBridgeModule.h>
#import <AVFoundation/AVFoundation.h>
#import <Accelerate/Accelerate.h>
#import <math.h>
#include <algorithm>
#include <atomic>
#include <memory>
#include <vector>
#include "LXSharedIRConvolutionKernel.hpp"

#import <React/RCTBundleURLProvider.h>

@implementation AppDelegate

- (BOOL)application:(UIApplication *)application didFinishLaunchingWithOptions:(NSDictionary *)launchOptions
{
  RCTBridge *bridge = [[RCTBridge alloc] initWithDelegate:self launchOptions:launchOptions];
  [ReactNativeNavigation bootstrapWithBridge:bridge];
  // You can add your custom initial props in the dictionary below.
  // They will be passed down to the ViewController used by React Native.
  self.initialProps = @{};

  return YES;
}

- (NSArray<id<RCTBridgeModule>> *)extraModulesForBridge:(RCTBridge *)bridge {
  return [ReactNativeNavigation extraModulesForBridge:bridge];
}

- (NSURL *)sourceURLForBridge:(RCTBridge *)bridge
{
  return [self getBundleURL];
}
- (NSURL *)getBundleURL
{
#if DEBUG
  return [[RCTBundleURLProvider sharedSettings] jsBundleURLForBundleRoot:@"index"];
#else
  return [[NSBundle mainBundle] URLForResource:@"main" withExtension:@"jsbundle"];
#endif
}

@end

static NSString * const LXSoundEffectConfigDidChangeNotification = @"LXSoundEffectConfigDidChangeNotification";

static NSArray<NSNumber *> *LXSoundEffectEqualizerFrequencies(void) {
  static NSArray<NSNumber *> *frequencies = nil;
  static dispatch_once_t onceToken;
  dispatch_once(&onceToken, ^{
    frequencies = @[ @31, @62, @125, @250, @500, @1000, @2000, @4000, @8000, @16000 ];
  });
  return frequencies;
}

static NSArray<NSNumber *> *LXSoundEffectDefaultEqualizerGains(void) {
  static NSArray<NSNumber *> *gains = nil;
  static dispatch_once_t onceToken;
  dispatch_once(&onceToken, ^{
    gains = @[ @0, @0, @0, @0, @0, @0, @0, @0, @0, @0 ];
  });
  return gains;
}

static BOOL LXSoundEffectEqualizerEnabled = NO;
static NSArray<NSNumber *> *LXSoundEffectEqualizerGains = nil;
static NSString *LXSoundEffectConvolutionFileName = @"";
static NSString *LXSoundEffectConvolutionAssetUri = @"";
static float LXSoundEffectConvolutionMainGain = 10.0f;
static float LXSoundEffectConvolutionSendGain = 0.0f;
static BOOL LXSoundEffectPannerEnabled = NO;
static float LXSoundEffectPannerSoundR = 5.0f;
static float LXSoundEffectPannerSpeed = 25.0f;
static float LXSoundEffectPitchShifterPlaybackRate = 1.0f;

static float LXSoundEffectClampFloatValue(id value, float defaultValue, float minValue, float maxValue) {
  float result = [value respondsToSelector:@selector(floatValue)] ? [value floatValue] : defaultValue;
  if (result < minValue) return minValue;
  if (result > maxValue) return maxValue;
  return result;
}

static uint16_t LXReadLE16(const uint8_t *bytes) {
  return (uint16_t)bytes[0] | ((uint16_t)bytes[1] << 8);
}

static uint32_t LXReadLE32(const uint8_t *bytes) {
  return (uint32_t)bytes[0] |
    ((uint32_t)bytes[1] << 8) |
    ((uint32_t)bytes[2] << 16) |
    ((uint32_t)bytes[3] << 24);
}

static NSURL *LXSoundEffectResolveAssetURL(NSString *assetUri, NSString *fileName) {
  if ([assetUri isKindOfClass:[NSString class]] && assetUri.length) {
    NSURL *url = [NSURL URLWithString:assetUri];
    if (url != nil && url.scheme.length) return url;
    if ([assetUri hasPrefix:@"/"]) return [NSURL fileURLWithPath:assetUri];
  }

  if (![fileName isKindOfClass:[NSString class]] || !fileName.length) return nil;
  NSString *resource = [fileName stringByDeletingPathExtension];
  NSString *ext = [fileName pathExtension];
  return [NSBundle.mainBundle URLForResource:resource withExtension:ext.length ? ext : nil];
}

struct LXImpulseResponseData {
  double sampleRate = 0;
  std::vector<std::vector<float>> channels;
};

static std::vector<float> LXResampleLinear(const std::vector<float> &input, double inputSampleRate, double outputSampleRate) {
  if (input.empty() || inputSampleRate <= 0 || outputSampleRate <= 0 || fabs(inputSampleRate - outputSampleRate) <= 0.5) return input;

  double ratio = outputSampleRate / inputSampleRate;
  size_t outputLength = std::max<size_t>(1, (size_t)llround((double)input.size() * ratio));
  if (outputLength == input.size()) return input;

  std::vector<float> output(outputLength, 0);
  size_t maxIndex = input.size() - 1;
  for (size_t index = 0; index < outputLength; index++) {
    double position = (double)index / ratio;
    size_t lower = std::min<size_t>((size_t)floor(position), maxIndex);
    size_t upper = std::min<size_t>(lower + 1, maxIndex);
    float fraction = (float)(position - (double)lower);
    output[index] = lower == upper
      ? input[lower]
      : input[lower] * (1.0f - fraction) + input[upper] * fraction;
  }
  return output;
}

static float LXCalculateImpulseNormalizationScale(const std::vector<std::vector<float>> &channels, double sampleRate) {
  const float gainCalibration = 0.00125f;
  const float gainCalibrationSampleRate = 44100.0f;
  const float minPower = 0.000125f;
  if (channels.empty()) return 1.0f;

  size_t channelCount = channels.size();
  size_t length = 0;
  for (const auto &channel : channels) {
    length = std::max(length, channel.size());
  }
  if (!length) return 1.0f;

  double power = 0;
  for (const auto &channel : channels) {
    for (float sample : channel) power += sample * sample;
  }
  power = sqrt(power / (double)(channelCount * length));
  if (!isfinite(power) || power < minPower) power = minPower;

  float scale = (float)((1.0 / power) * gainCalibration);
  scale *= gainCalibrationSampleRate / (float)sampleRate;
  if (channelCount == 4) scale *= 0.5f;
  return scale;
}

static LXImpulseResponseData LXLoadImpulseResponse(NSURL *url, double targetSampleRate) {
  LXImpulseResponseData result;
  if (url == nil) return result;

  NSData *data = [NSData dataWithContentsOfURL:url];
  if (data.length < 44) return result;

  const uint8_t *bytes = (const uint8_t *)data.bytes;
  if (memcmp(bytes, "RIFF", 4) != 0 || memcmp(bytes + 8, "WAVE", 4) != 0) return result;

  uint16_t audioFormat = 0;
  uint16_t channelCount = 0;
  uint32_t sampleRate = 0;
  uint16_t bitsPerSample = 0;
  const uint8_t *pcmData = NULL;
  uint32_t pcmDataSize = 0;

  NSUInteger offset = 12;
  while (offset + 8 <= data.length) {
    const uint8_t *chunk = bytes + offset;
    uint32_t chunkSize = LXReadLE32(chunk + 4);
    NSUInteger nextOffset = offset + 8 + chunkSize + (chunkSize & 1u);
    if (nextOffset > data.length) break;

    if (memcmp(chunk, "fmt ", 4) == 0 && chunkSize >= 16) {
      audioFormat = LXReadLE16(chunk + 8);
      channelCount = LXReadLE16(chunk + 10);
      sampleRate = LXReadLE32(chunk + 12);
      bitsPerSample = LXReadLE16(chunk + 22);
    } else if (memcmp(chunk, "data", 4) == 0) {
      pcmData = chunk + 8;
      pcmDataSize = chunkSize;
    }
    offset = nextOffset;
  }

  if (audioFormat != 1 || channelCount == 0 || sampleRate == 0 || bitsPerSample != 16 || pcmData == NULL || pcmDataSize == 0) {
    return result;
  }

  size_t frameCount = pcmDataSize / (channelCount * sizeof(int16_t));
  if (!frameCount) return result;

  result.sampleRate = (double)sampleRate;
  result.channels.assign(channelCount, std::vector<float>(frameCount, 0));
  const int16_t *samples = (const int16_t *)pcmData;
  const float scale = (float)INT16_MAX;
  for (size_t frame = 0; frame < frameCount; frame++) {
    for (uint16_t channel = 0; channel < channelCount; channel++) {
      result.channels[channel][frame] = (float)samples[frame * channelCount + channel] / scale;
    }
  }

  if (fabs(result.sampleRate - targetSampleRate) > 0.5) {
    for (auto &channel : result.channels) channel = LXResampleLinear(channel, result.sampleRate, targetSampleRate);
    result.sampleRate = targetSampleRate;
  }

  float normalizationScale = LXCalculateImpulseNormalizationScale(result.channels, result.sampleRate);
  if (normalizationScale != 1.0f) {
    for (auto &channel : result.channels) {
      for (float &sample : channel) sample *= normalizationScale;
    }
  }

  return result;
}

class LXStreamingPlanarPCMBuffer {
public:
  void reset(size_t channelCount, size_t frameCapacity) {
    channelCount_ = std::max<size_t>(1, channelCount);
    frameCapacity_ = std::max<size_t>(1, frameCapacity);
    channels_.assign(channelCount_, std::vector<float>(frameCapacity_, 0));
    readCursor_.store(0, std::memory_order_release);
    writeCursor_.store(0, std::memory_order_release);
  }

  size_t availableToRead() const {
    uint64_t writeCursor = writeCursor_.load(std::memory_order_acquire);
    uint64_t readCursor = readCursor_.load(std::memory_order_acquire);
    return (size_t)std::min<uint64_t>(writeCursor - readCursor, frameCapacity_);
  }

  size_t availableToWrite() const {
    return frameCapacity_ - availableToRead();
  }

  void clear() {
    uint64_t writeCursor = writeCursor_.load(std::memory_order_acquire);
    readCursor_.store(writeCursor, std::memory_order_release);
  }

  size_t write(float *const *inputChannels, size_t frameCount, size_t activeChannels) {
    if (channels_.empty() || frameCount == 0) return 0;

    uint64_t writeCursor = writeCursor_.load(std::memory_order_relaxed);
    uint64_t readCursor = readCursor_.load(std::memory_order_acquire);
    size_t writableFrames = (size_t)std::min<uint64_t>(frameCount, frameCapacity_ - std::min<uint64_t>(writeCursor - readCursor, frameCapacity_));
    if (!writableFrames) return 0;

    size_t activeCount = std::min(activeChannels, channelCount_);
    size_t startIndex = (size_t)(writeCursor % frameCapacity_);
    size_t firstPart = std::min(writableFrames, frameCapacity_ - startIndex);
    size_t secondPart = writableFrames - firstPart;

    for (size_t channel = 0; channel < channelCount_; channel++) {
      std::vector<float> &buffer = channels_[channel];
      if (channel < activeCount && inputChannels != NULL && inputChannels[channel] != NULL) {
        memcpy(buffer.data() + startIndex, inputChannels[channel], firstPart * sizeof(float));
        if (secondPart) memcpy(buffer.data(), inputChannels[channel] + firstPart, secondPart * sizeof(float));
      } else {
        memset(buffer.data() + startIndex, 0, firstPart * sizeof(float));
        if (secondPart) memset(buffer.data(), 0, secondPart * sizeof(float));
      }
    }

    writeCursor_.store(writeCursor + writableFrames, std::memory_order_release);
    return writableFrames;
  }

  size_t read(float *const *outputChannels, size_t frameCount, size_t activeChannels) {
    if (channels_.empty() || frameCount == 0 || outputChannels == NULL) return 0;

    uint64_t readCursor = readCursor_.load(std::memory_order_relaxed);
    uint64_t writeCursor = writeCursor_.load(std::memory_order_acquire);
    size_t readableFrames = (size_t)std::min<uint64_t>(frameCount, writeCursor - readCursor);
    if (!readableFrames) return 0;

    size_t activeCount = std::min(activeChannels, channelCount_);
    size_t startIndex = (size_t)(readCursor % frameCapacity_);
    size_t firstPart = std::min(readableFrames, frameCapacity_ - startIndex);
    size_t secondPart = readableFrames - firstPart;

    for (size_t channel = 0; channel < activeCount; channel++) {
      const std::vector<float> &buffer = channels_[channel];
      memcpy(outputChannels[channel], buffer.data() + startIndex, firstPart * sizeof(float));
      if (secondPart) memcpy(outputChannels[channel] + firstPart, buffer.data(), secondPart * sizeof(float));
    }

    readCursor_.store(readCursor + readableFrames, std::memory_order_release);
    return readableFrames;
  }

private:
  size_t channelCount_ = 0;
  size_t frameCapacity_ = 0;
  std::vector<std::vector<float>> channels_;
  std::atomic<uint64_t> readCursor_ { 0 };
  std::atomic<uint64_t> writeCursor_ { 0 };
};

struct LXRealtimePannerDelayLine {
  std::vector<float> buffer;
  NSUInteger writeIndex = 0;

  LXRealtimePannerDelayLine() : buffer(1, 0), writeIndex(0) {}
  explicit LXRealtimePannerDelayLine(NSUInteger size) : buffer(MAX(size, (NSUInteger)1), 0), writeIndex(0) {}

  float pushAndRead(float input, NSUInteger delaySamples) {
    NSUInteger bufferCount = (NSUInteger)buffer.size();
    NSUInteger clampedDelay = MIN(delaySamples, bufferCount > 0 ? bufferCount - 1 : 0);
    buffer[writeIndex] = input;
    NSUInteger readIndex = (writeIndex + bufferCount - clampedDelay) % bufferCount;
    float output = buffer[readIndex];
    writeIndex += 1;
    if (writeIndex >= bufferCount) writeIndex = 0;
    return output;
  }
};

struct LXRealtimePhaseVocoderChannelState {
  std::vector<float> inputBuffer;
  std::vector<float> outputBuffer;
  std::vector<float> hopInput;
  std::vector<float> outputQueue;
};

class LXRealtimeConvolutionProcessor {
public:
  LXRealtimeConvolutionProcessor(const LXImpulseResponseData &impulse, NSUInteger inputChannels, NSUInteger outputChannels, float dryGain, float wetGain) {
    _kernel = std::make_unique<LXSharedDSP::IRConvolutionKernel>(impulse.channels, inputChannels, outputChannels, dryGain, wetGain);
  }

  bool isReady() const {
    return _kernel != nullptr && _kernel->isReady();
  }

  void updateDryGain(float dryGain, float wetGain) {
    if (_kernel == nullptr) return;
    _kernel->updateGains(dryGain, wetGain);
  }

  void processPCMChannels(float *const *channels, NSUInteger frameCount, NSUInteger activeChannels) {
    if (_kernel == nullptr) return;
    _kernel->processPCMChannels(channels, frameCount, activeChannels);
  }

private:
  std::unique_ptr<LXSharedDSP::IRConvolutionKernel> _kernel;
};

class LXRealtimeSpatialPannerProcessor {
public:
  LXRealtimeSpatialPannerProcessor(double sampleRate, float soundR, float speed) {
    _sampleRate = sampleRate;
    _processedSamples = 0;
    _maxDelaySamples = std::max((NSUInteger)llround(sampleRate * 0.00075), (NSUInteger)1);
    _leftDelay = LXRealtimePannerDelayLine(_maxDelaySamples + 2);
    _rightDelay = LXRealtimePannerDelayLine(_maxDelaySamples + 2);
    updateSoundR(soundR, speed);
  }

  void updateSoundR(float soundR, float speed) {
    _soundR.store(fmaxf(0.1f, fminf(soundR / 10.0f, 3.0f)), std::memory_order_release);
    _speed.store(fmaxf(1.0f, fminf(speed, 50.0f)), std::memory_order_release);
  }

  void processPCMChannels(float *const *channels, NSUInteger frameCount, NSUInteger activeChannels) {
    if (channels == NULL || activeChannels < 2 || _sampleRate <= 0) return;

    float soundR = _soundR.load(std::memory_order_acquire);
    float speed = _speed.load(std::memory_order_acquire);
    for (NSUInteger frame = 0; frame < frameCount; frame++) {
      double phaseStep = (M_PI / 180.0) / (MAX((double)speed * 0.01, 0.1) * _sampleRate);
      float angle = (float)(_processedSamples * phaseStep);
      float x = sinf(angle) * soundR;
      float y = cosf(angle) * soundR;
      float z = cosf(angle) * soundR;
      float distance = sqrtf(x * x + y * y + z * z);
      float attenuation = 1.0f / (1.0f + 0.18f * distance);
      float normalizedX = fmaxf(-1.0f, fminf(1.0f, x / fmaxf(soundR, 0.0001f)));
      float leftGain = attenuation * sqrtf(0.5f * (1.0f - normalizedX));
      float rightGain = attenuation * sqrtf(0.5f * (1.0f + normalizedX));
      float backFactor = z > 0 ? fmaxf(0.72f, 1.0f - 0.12f * z) : 1.0f;
      float sidePreserve = 0.28f * attenuation;
      NSUInteger itdSamples = (NSUInteger)llroundf(fabsf(normalizedX) * (float)_maxDelaySamples);

      float inputLeft = channels[0][frame];
      float inputRight = channels[1][frame];
      float mid = 0.5f * (inputLeft + inputRight);
      float side = 0.5f * (inputLeft - inputRight);

      float delayedLeft = _leftDelay.pushAndRead(mid * leftGain * backFactor, normalizedX > 0 ? itdSamples : 0);
      float delayedRight = _rightDelay.pushAndRead(mid * rightGain * backFactor, normalizedX < 0 ? itdSamples : 0);

      channels[0][frame] = fmaxf(fminf(delayedLeft + side * sidePreserve, 1.0f), -1.0f);
      channels[1][frame] = fmaxf(fminf(delayedRight - side * sidePreserve, 1.0f), -1.0f);
      _processedSamples += 1.0;
    }
  }

private:
  double _sampleRate = 0;
  double _processedSamples = 0;
  NSUInteger _maxDelaySamples = 0;
  LXRealtimePannerDelayLine _leftDelay;
  LXRealtimePannerDelayLine _rightDelay;
  std::atomic<float> _soundR { 0.5f };
  std::atomic<float> _speed { 25.0f };
};

class LXRealtimePhaseVocoderPitchShifter {
public:
  explicit LXRealtimePhaseVocoderPitchShifter(NSUInteger channelCount) {
    _blockSize = 4096;
    _hopSize = 128;
    _overlapCount = (float)(_blockSize / _hopSize);
    _channelCount = std::max((NSUInteger)1, channelCount);

    NSUInteger log2Value = (NSUInteger)llround(log2((double)_blockSize));
    if (((NSUInteger)1 << log2Value) != _blockSize) return;
    _log2n = (vDSP_Length)log2Value;
    _fftSetup = vDSP_create_fftsetup(_log2n, FFTRadix(kFFTRadix2));
    if (_fftSetup == NULL) return;

    _hannWindow.resize(_blockSize);
    for (NSUInteger index = 0; index < _blockSize; index++) {
      _hannWindow[index] = (float)(0.8 * (1.0 - cos(2.0 * M_PI * (double)index / (double)_blockSize)));
    }

    _channels.resize(_channelCount);
    for (NSUInteger channel = 0; channel < _channelCount; channel++) {
      _channels[channel].inputBuffer.assign(_blockSize, 0);
      _channels[channel].outputBuffer.assign(_blockSize, 0);
      _channels[channel].hopInput.assign(_hopSize, 0);
      _channels[channel].outputQueue.assign(_hopSize, 0);
    }
    _isReady = true;
  }

  ~LXRealtimePhaseVocoderPitchShifter() {
    if (_fftSetup != NULL) vDSP_destroy_fftsetup(_fftSetup);
  }

  bool isReady() const {
    return _isReady;
  }

  void processPCMChannels(float *const *channels, NSUInteger frameCount, NSUInteger activeChannels, float pitchFactor) {
    if (!_isReady) return;
    NSUInteger usedChannels = MIN(activeChannels, _channelCount);
    if (!channels || usedChannels == 0) return;
    if (fabsf(pitchFactor - 1.0f) < 0.01f) return;

    for (NSUInteger frame = 0; frame < frameCount; frame++) {
      for (NSUInteger channel = 0; channel < usedChannels; channel++) {
        _channels[channel].hopInput[_hopFill] = channels[channel][frame];
      }
      _hopFill += 1;

      if (_outputReadIndex < _hopSize) {
        for (NSUInteger channel = 0; channel < usedChannels; channel++) {
          channels[channel][frame] = _channels[channel].outputQueue[_outputReadIndex];
        }
        _outputReadIndex += 1;
      } else {
        for (NSUInteger channel = 0; channel < usedChannels; channel++) channels[channel][frame] = 0;
      }

      if (_hopFill >= _hopSize) {
        processHopWithPitchFactor(pitchFactor, usedChannels);
        _hopFill = 0;
        _outputReadIndex = 0;
        _timeCursor += _hopSize;
      }
    }
  }

private:
  void applyWindow(std::vector<float> &values) {
    for (NSUInteger index = 0; index < MIN(values.size(), _hannWindow.size()); index++) {
      values[index] *= _hannWindow[index];
    }
  }

  void performFFT(std::vector<float> &real, std::vector<float> &imag, FFTDirection direction) {
    DSPSplitComplex split = {
      .realp = real.data(),
      .imagp = imag.data(),
    };
    vDSP_fft_zip(_fftSetup, &split, 1, _log2n, direction);
  }

  std::vector<float> computeMagnitudes(const std::vector<float> &real, const std::vector<float> &imag, NSUInteger count) {
    std::vector<float> magnitudes(count, 0);
    for (NSUInteger index = 0; index < count; index++) {
      magnitudes[index] = real[index] * real[index] + imag[index] * imag[index];
    }
    return magnitudes;
  }

  std::vector<NSUInteger> findPeaks(const std::vector<float> &magnitudes) {
    std::vector<NSUInteger> peaks;
    if (magnitudes.size() <= 4) return peaks;

    NSUInteger index = 2;
    NSUInteger end = (NSUInteger)magnitudes.size() - 2;
    while (index < end) {
      float magnitude = magnitudes[index];
      if (magnitudes[index - 1] >= magnitude || magnitudes[index - 2] >= magnitude) {
        index += 1;
        continue;
      }
      if (magnitudes[index + 1] >= magnitude || magnitudes[index + 2] >= magnitude) {
        index += 1;
        continue;
      }
      peaks.push_back(index);
      index += 2;
    }
    return peaks;
  }

  void completeSpectrum(std::vector<float> &real, std::vector<float> &imag) {
    NSUInteger half = _blockSize / 2;
    if (half <= 1) return;
    for (NSUInteger index = 1; index < half; index++) {
      real[_blockSize - index] = real[index];
      imag[_blockSize - index] = -imag[index];
    }
  }

  void shiftSpectrum(const std::vector<float> &real, const std::vector<float> &imag, std::vector<float> &shiftedReal, std::vector<float> &shiftedImag, float pitchFactor) {
    NSUInteger halfCount = _blockSize / 2;
    if (halfCount <= 2) return;

    std::vector<float> magnitudes = computeMagnitudes(real, imag, halfCount + 1);
    std::vector<NSUInteger> peaks = findPeaks(magnitudes);

    for (NSUInteger peakIndex = 0; peakIndex < peaks.size(); peakIndex++) {
      NSInteger currentPeak = (NSInteger)peaks[peakIndex];
      NSInteger shiftedPeak = (NSInteger)llround((double)currentPeak * pitchFactor);
      if (shiftedPeak > (NSInteger)halfCount) break;

      NSInteger startIndex = peakIndex > 0
        ? currentPeak - (NSInteger)floor((double)(currentPeak - (NSInteger)peaks[peakIndex - 1]) / 2.0)
        : 0;
      NSInteger endIndex = peakIndex < peaks.size() - 1
        ? currentPeak + (NSInteger)ceil((double)((NSInteger)peaks[peakIndex + 1] - currentPeak) / 2.0)
        : (NSInteger)halfCount + 1;

      for (NSInteger offset = startIndex - currentPeak; offset < endIndex - currentPeak; offset++) {
        NSInteger binIndex = currentPeak + offset;
        NSInteger shiftedIndex = shiftedPeak + offset;
        if (shiftedIndex < 0 || shiftedIndex > (NSInteger)halfCount || binIndex < 0 || binIndex > (NSInteger)halfCount) continue;

        float omegaDelta = 2.0f * (float)M_PI * (float)(shiftedIndex - binIndex) / (float)_blockSize;
        float phase = omegaDelta * (float)_timeCursor;
        float phaseShiftReal = cosf(phase);
        float phaseShiftImag = sinf(phase);
        float valueReal = real[(NSUInteger)binIndex];
        float valueImag = imag[(NSUInteger)binIndex];

        float shiftedValueReal = valueReal * phaseShiftReal - valueImag * phaseShiftImag;
        float shiftedValueImag = valueReal * phaseShiftImag + valueImag * phaseShiftReal;
        shiftedReal[(NSUInteger)shiftedIndex] += shiftedValueReal;
        shiftedImag[(NSUInteger)shiftedIndex] += shiftedValueImag;
      }
    }
  }

  void processHopWithPitchFactor(float pitchFactor, NSUInteger usedChannels) {
    for (NSUInteger channel = 0; channel < usedChannels; channel++) {
      LXRealtimePhaseVocoderChannelState &state = _channels[channel];
      std::copy(state.inputBuffer.begin() + _hopSize, state.inputBuffer.end(), state.inputBuffer.begin());
      std::copy(state.hopInput.begin(), state.hopInput.end(), state.inputBuffer.begin() + (_blockSize - _hopSize));

      std::vector<float> windowedInput = state.inputBuffer;
      applyWindow(windowedInput);

      std::vector<float> spectrumReal = windowedInput;
      std::vector<float> spectrumImag(_blockSize, 0);
      performFFT(spectrumReal, spectrumImag, FFTDirection(FFT_FORWARD));

      std::vector<float> shiftedReal(_blockSize, 0);
      std::vector<float> shiftedImag(_blockSize, 0);
      shiftSpectrum(spectrumReal, spectrumImag, shiftedReal, shiftedImag, pitchFactor);
      completeSpectrum(shiftedReal, shiftedImag);

      performFFT(shiftedReal, shiftedImag, FFTDirection(FFT_INVERSE));
      std::vector<float> timeDomain(_blockSize, 0);
      for (NSUInteger index = 0; index < _blockSize; index++) timeDomain[index] = shiftedReal[index] / (float)_blockSize;
      applyWindow(timeDomain);

      for (NSUInteger index = 0; index < _blockSize; index++) {
        state.outputBuffer[index] += timeDomain[index] / _overlapCount;
      }

      std::copy(state.outputBuffer.begin(), state.outputBuffer.begin() + _hopSize, state.outputQueue.begin());
      std::copy(state.outputBuffer.begin() + _hopSize, state.outputBuffer.end(), state.outputBuffer.begin());
      std::fill(state.outputBuffer.begin() + (_blockSize - _hopSize), state.outputBuffer.end(), 0.0f);
    }
  }

  NSUInteger _blockSize = 0;
  NSUInteger _hopSize = 0;
  float _overlapCount = 0;
  NSUInteger _channelCount = 0;
  FFTSetup _fftSetup = NULL;
  vDSP_Length _log2n = 0;
  std::vector<float> _hannWindow;
  std::vector<LXRealtimePhaseVocoderChannelState> _channels;
  NSUInteger _hopFill = 0;
  NSUInteger _outputReadIndex = 0;
  NSUInteger _timeCursor = 0;
  bool _isReady = false;
};

struct LXBiquadCoefficients {
  float b0 = 1.0f;
  float b1 = 0.0f;
  float b2 = 0.0f;
  float a1 = 0.0f;
  float a2 = 0.0f;

  bool isBypass() const {
    return b0 == 1.0f && b1 == 0.0f && b2 == 0.0f && a1 == 0.0f && a2 == 0.0f;
  }
};

struct LXBiquadState {
  float z1 = 0.0f;
  float z2 = 0.0f;
};

class LXRealtimeEqualizerProcessor {
public:
  LXRealtimeEqualizerProcessor(double sampleRate, NSUInteger channelCount, const std::vector<float> &gains) {
    _sampleRate = sampleRate;
    _channelCount = std::max((NSUInteger)1, channelCount);
    _coefficients = makeCoefficients(sampleRate, gains);
    _headroomGain = makeHeadroomGain(gains);
    _states.assign(_channelCount, std::vector<LXBiquadState>(_coefficients.size()));
    _isReady = !_coefficients.empty();
  }

  bool isReady() const {
    return _isReady;
  }

  void processPCMChannels(float *const *channels, NSUInteger frameCount, NSUInteger activeChannels) {
    if (!_isReady || channels == NULL) return;
    NSUInteger usedChannels = MIN(activeChannels, _channelCount);
    if (usedChannels == 0) return;

    for (NSUInteger frame = 0; frame < frameCount; frame++) {
      for (NSUInteger channel = 0; channel < usedChannels; channel++) {
        float output = channels[channel][frame];
        for (NSUInteger bandIndex = 0; bandIndex < _coefficients.size(); bandIndex++) {
          const LXBiquadCoefficients &coeff = _coefficients[bandIndex];
          if (coeff.isBypass()) continue;

          LXBiquadState &state = _states[channel][bandIndex];
          float filtered = coeff.b0 * output + state.z1;
          state.z1 = coeff.b1 * output - coeff.a1 * filtered + state.z2;
          state.z2 = coeff.b2 * output - coeff.a2 * filtered;
          output = filtered;
        }
        channels[channel][frame] = output * _headroomGain;
      }
    }
  }

private:
  static std::vector<LXBiquadCoefficients> makeCoefficients(double sampleRate, const std::vector<float> &gains) {
    static const std::vector<float> frequencies = { 31.0f, 62.0f, 125.0f, 250.0f, 500.0f, 1000.0f, 2000.0f, 4000.0f, 8000.0f, 16000.0f };
    std::vector<LXBiquadCoefficients> coefficients(frequencies.size());
    if (sampleRate <= 0) return coefficients;

    const float q = 1.41f;
    for (NSUInteger index = 0; index < frequencies.size(); index++) {
      float gain = index < gains.size() ? gains[index] : 0.0f;
      if (fabsf(gain) < 0.01f) continue;

      float amplitude = powf(10.0f, gain / 40.0f);
      float omega = 2.0f * (float)M_PI * frequencies[index] / (float)sampleRate;
      float cosOmega = cosf(omega);
      float sinOmega = sinf(omega);
      float alpha = sinOmega / (2.0f * q);

      float b0 = 1.0f + alpha * amplitude;
      float b1 = -2.0f * cosOmega;
      float b2 = 1.0f - alpha * amplitude;
      float a0 = 1.0f + alpha / amplitude;
      float a1 = -2.0f * cosOmega;
      float a2 = 1.0f - alpha / amplitude;

      LXBiquadCoefficients coeff;
      coeff.b0 = b0 / a0;
      coeff.b1 = b1 / a0;
      coeff.b2 = b2 / a0;
      coeff.a1 = a1 / a0;
      coeff.a2 = a2 / a0;
      coefficients[index] = coeff;
    }
    return coefficients;
  }

  static float makeHeadroomGain(const std::vector<float> &gains) {
    (void)gains;
    return 1.0f;
  }

  double _sampleRate = 0;
  NSUInteger _channelCount = 0;
  std::vector<LXBiquadCoefficients> _coefficients;
  std::vector<std::vector<LXBiquadState>> _states;
  float _headroomGain = 1.0f;
  bool _isReady = false;
};

class LXRealtimeDynamicsProcessor {
public:
  explicit LXRealtimeDynamicsProcessor(double sampleRate) {
    if (sampleRate <= 0) return;
    _attackCoeff = expf(-1.0f / (0.001f * (float)sampleRate));
    _releaseCoeff = expf(-1.0f / (0.08f * (float)sampleRate));
    _isReady = true;
  }

  bool isReady() const {
    return _isReady;
  }

  void processPCMChannels(float *const *channels, NSUInteger frameCount, NSUInteger activeChannels) {
    if (!_isReady || channels == NULL || activeChannels == 0) return;

    for (NSUInteger frame = 0; frame < frameCount; frame++) {
      float peak = 0.0f;
      for (NSUInteger channel = 0; channel < activeChannels; channel++) {
        peak = fmaxf(peak, fabsf(channels[channel][frame]));
      }

      float targetGain = 1.0f;
      if (peak > _limiterThreshold) {
        targetGain = _limiterThreshold / peak;
      }

      float coeff = targetGain < _currentGain ? _attackCoeff : _releaseCoeff;
      _currentGain = coeff * _currentGain + (1.0f - coeff) * targetGain;
      _currentGain = fmaxf(0.0f, fminf(_currentGain, 1.0f));

      for (NSUInteger channel = 0; channel < activeChannels; channel++) {
        channels[channel][frame] *= _currentGain;
      }
    }
  }

private:
  float _attackCoeff = 0.0f;
  float _releaseCoeff = 0.0f;
  float _limiterThreshold = 0.98f;
  float _currentGain = 1.0f;
  bool _isReady = false;
};

@interface LXStreamingConvolutionEngine : NSObject
- (instancetype)initWithAssetURL:(NSURL *)assetURL
                       sampleRate:(double)sampleRate
                    inputChannels:(NSUInteger)inputChannels
                   outputChannels:(NSUInteger)outputChannels
                          dryGain:(float)dryGain
                          wetGain:(float)wetGain;
- (void)updateDryGain:(float)dryGain wetGain:(float)wetGain;
- (void)processPCMChannels:(float *const *)channels frameCount:(NSUInteger)frameCount activeChannels:(NSUInteger)activeChannels;
@end

@interface LXStreamingPhaseVocoderPitchShifter : NSObject
- (instancetype)initWithChannelCount:(NSUInteger)channelCount;
- (void)processPCMChannels:(float *const *)channels frameCount:(NSUInteger)frameCount activeChannels:(NSUInteger)activeChannels pitchFactor:(float)pitchFactor;
@end

@interface LXStreamingSpatialPannerEngine : NSObject
- (instancetype)initWithSampleRate:(double)sampleRate soundR:(float)soundR speed:(float)speed;
- (void)updateSoundR:(float)soundR speed:(float)speed;
- (void)processPCMChannels:(float *const *)channels frameCount:(NSUInteger)frameCount activeChannels:(NSUInteger)activeChannels;
@end

@implementation LXStreamingConvolutionEngine {
  NSUInteger _blockSize;
  NSUInteger _fftSize;
  NSUInteger _partitionCount;
  NSUInteger _inputChannels;
  NSUInteger _outputChannels;
  vDSP_Length _log2n;
  FFTSetup _fftSetup;
  std::vector<std::vector<std::vector<float>>> _filterReal;
  std::vector<std::vector<std::vector<float>>> _filterImag;
  std::vector<std::vector<std::vector<float>>> _historyReal;
  std::vector<std::vector<std::vector<float>>> _historyImag;
  std::vector<std::vector<float>> _overlaps;
  std::vector<std::vector<float>> _inputBuffer;
  std::vector<std::vector<float>> _outputQueue;
  NSUInteger _inputFill;
  NSUInteger _outputReadIndex;
  float _dryGain;
  float _wetGain;
}

+ (std::vector<std::pair<NSUInteger, NSUInteger>>)routeMappingWithIRChannelCount:(NSUInteger)irChannelCount inputChannels:(NSUInteger)inputChannels outputChannels:(NSUInteger)outputChannels {
  if (inputChannels >= 2 && outputChannels >= 2 && irChannelCount >= 4) {
    return {
      { 0 * inputChannels + 0, 0 },
      { 0 * inputChannels + 1, 2 },
      { 1 * inputChannels + 0, 1 },
      { 1 * inputChannels + 1, 3 },
    };
  }
  if (outputChannels >= 2 && irChannelCount >= 2 && inputChannels == 1) {
    return { { 0, 0 }, { 1, 1 } };
  }
  if (inputChannels >= 2 && outputChannels >= 2 && irChannelCount >= 2) {
    return {
      { 0 * inputChannels + 0, 0 },
      { 1 * inputChannels + 1, 1 },
    };
  }
  if (inputChannels >= 2 && outputChannels >= 2) {
    return {
      { 0 * inputChannels + 0, 0 },
      { 1 * inputChannels + 1, 0 },
    };
  }
  return { { 0, 0 } };
}

+ (void)performFFTWithSetup:(FFTSetup)setup log2n:(vDSP_Length)log2n real:(std::vector<float> &)real imag:(std::vector<float> &)imag direction:(FFTDirection)direction {
  DSPSplitComplex split = {
    .realp = real.data(),
    .imagp = imag.data(),
  };
  vDSP_fft_zip(setup, &split, 1, log2n, direction);
}

- (instancetype)initWithAssetURL:(NSURL *)assetURL
                       sampleRate:(double)sampleRate
                    inputChannels:(NSUInteger)inputChannels
                   outputChannels:(NSUInteger)outputChannels
                          dryGain:(float)dryGain
                          wetGain:(float)wetGain {
  self = [super init];
  if (self == nil) return nil;

  LXImpulseResponseData impulse = LXLoadImpulseResponse(assetURL, sampleRate);
  if (impulse.channels.empty()) return nil;

  _blockSize = 512;
  _fftSize = _blockSize * 2;
  _inputChannels = MAX((NSUInteger)1, inputChannels);
  _outputChannels = MAX((NSUInteger)1, outputChannels);
  _dryGain = dryGain;
  _wetGain = wetGain;
  _inputFill = 0;
  _outputReadIndex = 0;

  size_t impulseLength = 0;
  for (const auto &channel : impulse.channels) impulseLength = std::max(impulseLength, channel.size());
  _partitionCount = MAX((NSUInteger)1, (NSUInteger)ceil((double)impulseLength / (double)_blockSize));

  NSUInteger log2Value = (NSUInteger)llround(log2((double)_fftSize));
  if (((NSUInteger)1 << log2Value) != _fftSize) return nil;
  _log2n = (vDSP_Length)log2Value;
  _fftSetup = vDSP_create_fftsetup(_log2n, FFTRadix(kFFTRadix2));
  if (_fftSetup == NULL) return nil;

  NSUInteger routeCount = _inputChannels * _outputChannels;
  _filterReal.assign(routeCount, std::vector<std::vector<float>>(_partitionCount, std::vector<float>(_fftSize, 0)));
  _filterImag.assign(routeCount, std::vector<std::vector<float>>(_partitionCount, std::vector<float>(_fftSize, 0)));
  _historyReal.assign(_inputChannels, std::vector<std::vector<float>>(_partitionCount, std::vector<float>(_fftSize, 0)));
  _historyImag.assign(_inputChannels, std::vector<std::vector<float>>(_partitionCount, std::vector<float>(_fftSize, 0)));
  _overlaps.assign(_outputChannels, std::vector<float>(_blockSize, 0));
  _inputBuffer.assign(_inputChannels, std::vector<float>(_blockSize, 0));
  _outputQueue.assign(_outputChannels, std::vector<float>());

  auto routeMapping = [LXStreamingConvolutionEngine routeMappingWithIRChannelCount:impulse.channels.size() inputChannels:_inputChannels outputChannels:_outputChannels];
  for (const auto &route : routeMapping) {
    const auto &impulseChannel = impulse.channels[std::min((size_t)route.second, impulse.channels.size() - 1)];
    for (NSUInteger partition = 0; partition < _partitionCount; partition++) {
      NSUInteger start = partition * _blockSize;
      NSUInteger end = MIN(start + _blockSize, (NSUInteger)impulseChannel.size());
      std::vector<float> real(_fftSize, 0);
      if (start < end) std::copy(impulseChannel.begin() + start, impulseChannel.begin() + end, real.begin());
      std::vector<float> imag(_fftSize, 0);
      [LXStreamingConvolutionEngine performFFTWithSetup:_fftSetup log2n:_log2n real:real imag:imag direction:FFTDirection(FFT_FORWARD)];
      _filterReal[route.first][partition] = std::move(real);
      _filterImag[route.first][partition] = std::move(imag);
    }
  }

  return self;
}

- (void)dealloc {
  if (_fftSetup != NULL) vDSP_destroy_fftsetup(_fftSetup);
}

- (void)updateDryGain:(float)dryGain wetGain:(float)wetGain {
  _dryGain = dryGain;
  _wetGain = wetGain;
}

- (void)processBufferedBlock {
  std::vector<std::vector<float>> wetOutputs(_outputChannels, std::vector<float>(_blockSize, 0));

  for (NSUInteger inputChannel = 0; inputChannel < _inputChannels; inputChannel++) {
    std::vector<float> real(_fftSize, 0);
    std::copy(_inputBuffer[inputChannel].begin(), _inputBuffer[inputChannel].end(), real.begin());
    std::vector<float> imag(_fftSize, 0);
    [LXStreamingConvolutionEngine performFFTWithSetup:_fftSetup log2n:_log2n real:real imag:imag direction:FFTDirection(FFT_FORWARD)];
    _historyReal[inputChannel].insert(_historyReal[inputChannel].begin(), real);
    _historyImag[inputChannel].insert(_historyImag[inputChannel].begin(), imag);
    if (_historyReal[inputChannel].size() > _partitionCount) {
      _historyReal[inputChannel].pop_back();
      _historyImag[inputChannel].pop_back();
    }
  }

  for (NSUInteger outputChannel = 0; outputChannel < _outputChannels; outputChannel++) {
    std::vector<float> sumReal(_fftSize, 0);
    std::vector<float> sumImag(_fftSize, 0);

    for (NSUInteger inputChannel = 0; inputChannel < _inputChannels; inputChannel++) {
      NSUInteger routeIndex = outputChannel * _inputChannels + inputChannel;
      for (NSUInteger partition = 0; partition < _partitionCount; partition++) {
        const auto &inputReal = _historyReal[inputChannel][partition];
        const auto &inputImag = _historyImag[inputChannel][partition];
        const auto &filterReal = _filterReal[routeIndex][partition];
        const auto &filterImag = _filterImag[routeIndex][partition];
        for (NSUInteger index = 0; index < _fftSize; index++) {
          float real = filterReal[index] * inputReal[index] - filterImag[index] * inputImag[index];
          float imag = filterReal[index] * inputImag[index] + filterImag[index] * inputReal[index];
          sumReal[index] += real;
          sumImag[index] += imag;
        }
      }
    }

    [LXStreamingConvolutionEngine performFFTWithSetup:_fftSetup log2n:_log2n real:sumReal imag:sumImag direction:FFTDirection(FFT_INVERSE)];
    float scale = 1.0f / (float)_fftSize;
    for (NSUInteger index = 0; index < _fftSize; index++) sumReal[index] *= scale;

    for (NSUInteger index = 0; index < _blockSize; index++) {
      wetOutputs[outputChannel][index] = sumReal[index] + _overlaps[outputChannel][index];
    }
    _overlaps[outputChannel].assign(sumReal.begin() + _blockSize, sumReal.end());
  }

  _outputQueue.assign(_outputChannels, std::vector<float>(_blockSize, 0));
  _outputReadIndex = 0;
  for (NSUInteger outputChannel = 0; outputChannel < _outputChannels; outputChannel++) {
    for (NSUInteger index = 0; index < _blockSize; index++) {
      float dry = outputChannel < _inputBuffer.size() ? _inputBuffer[outputChannel][index] * _dryGain : 0;
      float wet = wetOutputs[outputChannel][index] * _wetGain;
      _outputQueue[outputChannel][index] = dry + wet;
    }
  }
}

- (void)processPCMChannels:(float *const *)channels frameCount:(NSUInteger)frameCount activeChannels:(NSUInteger)activeChannels {
  NSUInteger usedChannels = MIN(activeChannels, _inputChannels);
  if (usedChannels == 0 || channels == NULL) return;

  for (NSUInteger frame = 0; frame < frameCount; frame++) {
    for (NSUInteger channel = 0; channel < usedChannels; channel++) {
      _inputBuffer[channel][_inputFill] = channels[channel][frame];
    }
    _inputFill += 1;
    if (_inputFill >= _blockSize) {
      [self processBufferedBlock];
      _inputFill = 0;
    }

    if (!_outputQueue.empty() && _outputReadIndex < _outputQueue[0].size()) {
      for (NSUInteger channel = 0; channel < usedChannels; channel++) {
        channels[channel][frame] = channel < _outputChannels ? _outputQueue[channel][_outputReadIndex] : 0;
      }
      _outputReadIndex += 1;
      if (_outputReadIndex >= _outputQueue[0].size()) {
        _outputQueue.assign(_outputChannels, std::vector<float>());
        _outputReadIndex = 0;
      }
    } else {
      for (NSUInteger channel = 0; channel < usedChannels; channel++) channels[channel][frame] = 0;
    }
  }
}
@end

struct LXStreamingPannerDelayLine {
  std::vector<float> buffer;
  NSUInteger writeIndex = 0;

  LXStreamingPannerDelayLine() : buffer(1, 0), writeIndex(0) {}
  explicit LXStreamingPannerDelayLine(NSUInteger size) : buffer(MAX(size, (NSUInteger)1), 0), writeIndex(0) {}

  float pushAndRead(float input, NSUInteger delaySamples) {
    NSUInteger bufferCount = (NSUInteger)buffer.size();
    NSUInteger clampedDelay = MIN(delaySamples, bufferCount > 0 ? bufferCount - 1 : 0);
    buffer[writeIndex] = input;
    NSUInteger readIndex = (writeIndex + bufferCount - clampedDelay) % bufferCount;
    float output = buffer[readIndex];
    writeIndex += 1;
    if (writeIndex >= bufferCount) writeIndex = 0;
    return output;
  }
};

@implementation LXStreamingSpatialPannerEngine {
  double _sampleRate;
  double _processedSamples;
  NSUInteger _maxDelaySamples;
  LXStreamingPannerDelayLine _leftDelay;
  LXStreamingPannerDelayLine _rightDelay;
  float _soundR;
  float _speed;
}

- (instancetype)initWithSampleRate:(double)sampleRate soundR:(float)soundR speed:(float)speed {
  self = [super init];
  if (self == nil) return nil;
  _sampleRate = sampleRate;
  _processedSamples = 0;
  _maxDelaySamples = MAX((NSUInteger)llround(sampleRate * 0.00075), (NSUInteger)1);
  _leftDelay = LXStreamingPannerDelayLine(_maxDelaySamples + 2);
  _rightDelay = LXStreamingPannerDelayLine(_maxDelaySamples + 2);
  [self updateSoundR:soundR speed:speed];
  return self;
}

- (void)updateSoundR:(float)soundR speed:(float)speed {
  _soundR = fmaxf(0.1f, fminf(soundR / 10.0f, 3.0f));
  _speed = fmaxf(1.0f, fminf(speed, 50.0f));
}

- (void)processPCMChannels:(float *const *)channels frameCount:(NSUInteger)frameCount activeChannels:(NSUInteger)activeChannels {
  if (channels == NULL || activeChannels < 2 || _sampleRate <= 0) return;

  for (NSUInteger frame = 0; frame < frameCount; frame++) {
    double phaseStep = (M_PI / 180.0) / (MAX((double)_speed * 0.01, 0.1) * _sampleRate);
    float angle = (float)(_processedSamples * phaseStep);
    float x = sinf(angle) * _soundR;
    float y = cosf(angle) * _soundR;
    float z = cosf(angle) * _soundR;
    float attenuation = 1.0f;
    float normalizedX = fmaxf(-1.0f, fminf(1.0f, x / fmaxf(_soundR, 0.0001f)));
    float leftGain = attenuation * sqrtf(0.5f * (1.0f - normalizedX));
    float rightGain = attenuation * sqrtf(0.5f * (1.0f + normalizedX));
    float backFactor = z > 0 ? fmaxf(0.72f, 1.0f - 0.12f * z) : 1.0f;
    float sidePreserve = 0.28f * attenuation;
    NSUInteger itdSamples = (NSUInteger)llroundf(fabsf(normalizedX) * (float)_maxDelaySamples);

    float inputLeft = channels[0][frame];
    float inputRight = channels[1][frame];
    float mid = 0.5f * (inputLeft + inputRight);
    float side = 0.5f * (inputLeft - inputRight);

    float delayedLeft = _leftDelay.pushAndRead(mid * leftGain * backFactor, normalizedX > 0 ? itdSamples : 0);
    float delayedRight = _rightDelay.pushAndRead(mid * rightGain * backFactor, normalizedX < 0 ? itdSamples : 0);

    channels[0][frame] = fmaxf(fminf(delayedLeft + side * sidePreserve, 1.0f), -1.0f);
    channels[1][frame] = fmaxf(fminf(delayedRight - side * sidePreserve, 1.0f), -1.0f);
    _processedSamples += 1.0;
  }
}
@end

struct LXPhaseVocoderChannelState {
  std::vector<float> inputBuffer;
  std::vector<float> outputBuffer;
  std::vector<float> hopInput;
  std::vector<float> outputQueue;
};

@implementation LXStreamingPhaseVocoderPitchShifter {
  NSUInteger _blockSize;
  NSUInteger _hopSize;
  float _overlapCount;
  NSUInteger _channelCount;
  FFTSetup _fftSetup;
  vDSP_Length _log2n;
  std::vector<float> _hannWindow;
  std::vector<LXPhaseVocoderChannelState> _channels;
  NSUInteger _hopFill;
  NSUInteger _outputReadIndex;
  NSUInteger _timeCursor;
}

- (instancetype)initWithChannelCount:(NSUInteger)channelCount {
  self = [super init];
  if (self == nil) return nil;

  _blockSize = 4096;
  _hopSize = 128;
  _overlapCount = (float)(_blockSize / _hopSize);
  _channelCount = MAX((NSUInteger)1, channelCount);

  NSUInteger log2Value = (NSUInteger)llround(log2((double)_blockSize));
  if (((NSUInteger)1 << log2Value) != _blockSize) return nil;
  _log2n = (vDSP_Length)log2Value;
  _fftSetup = vDSP_create_fftsetup(_log2n, FFTRadix(kFFTRadix2));
  if (_fftSetup == NULL) return nil;

  _hannWindow.resize(_blockSize);
  for (NSUInteger index = 0; index < _blockSize; index++) {
    _hannWindow[index] = (float)(0.8 * (1.0 - cos(2.0 * M_PI * (double)index / (double)_blockSize)));
  }

  _channels.resize(_channelCount);
  for (NSUInteger channel = 0; channel < _channelCount; channel++) {
    _channels[channel].inputBuffer.assign(_blockSize, 0);
    _channels[channel].outputBuffer.assign(_blockSize, 0);
    _channels[channel].hopInput.assign(_hopSize, 0);
    _channels[channel].outputQueue.assign(_hopSize, 0);
  }

  _hopFill = 0;
  _outputReadIndex = 0;
  _timeCursor = 0;
  return self;
}

- (void)dealloc {
  if (_fftSetup != NULL) vDSP_destroy_fftsetup(_fftSetup);
}

- (void)applyWindow:(std::vector<float> &)values {
  for (NSUInteger index = 0; index < MIN(values.size(), _hannWindow.size()); index++) {
    values[index] *= _hannWindow[index];
  }
}

- (void)performFFTWithReal:(std::vector<float> &)real imag:(std::vector<float> &)imag direction:(FFTDirection)direction {
  DSPSplitComplex split = {
    .realp = real.data(),
    .imagp = imag.data(),
  };
  vDSP_fft_zip(_fftSetup, &split, 1, _log2n, direction);
}

- (std::vector<float>)computeMagnitudesWithReal:(const std::vector<float> &)real imag:(const std::vector<float> &)imag count:(NSUInteger)count {
  std::vector<float> magnitudes(count, 0);
  for (NSUInteger index = 0; index < count; index++) {
    magnitudes[index] = real[index] * real[index] + imag[index] * imag[index];
  }
  return magnitudes;
}

- (std::vector<NSUInteger>)findPeaksInMagnitudes:(const std::vector<float> &)magnitudes {
  std::vector<NSUInteger> peaks;
  if (magnitudes.size() <= 4) return peaks;

  NSUInteger index = 2;
  NSUInteger end = (NSUInteger)magnitudes.size() - 2;
  while (index < end) {
    float magnitude = magnitudes[index];
    if (magnitudes[index - 1] >= magnitude || magnitudes[index - 2] >= magnitude) {
      index += 1;
      continue;
    }
    if (magnitudes[index + 1] >= magnitude || magnitudes[index + 2] >= magnitude) {
      index += 1;
      continue;
    }
    peaks.push_back(index);
    index += 2;
  }
  return peaks;
}

- (void)completeSpectrumWithReal:(std::vector<float> &)real imag:(std::vector<float> &)imag {
  NSUInteger half = _blockSize / 2;
  if (half <= 1) return;
  for (NSUInteger index = 1; index < half; index++) {
    real[_blockSize - index] = real[index];
    imag[_blockSize - index] = -imag[index];
  }
}

- (void)shiftSpectrumWithReal:(const std::vector<float> &)real
                         imag:(const std::vector<float> &)imag
                     outReal:(std::vector<float> &)shiftedReal
                     outImag:(std::vector<float> &)shiftedImag
                 pitchFactor:(float)pitchFactor {
  NSUInteger halfCount = _blockSize / 2;
  if (halfCount <= 2) return;

  std::vector<float> magnitudes = [self computeMagnitudesWithReal:real imag:imag count:halfCount + 1];
  std::vector<NSUInteger> peaks = [self findPeaksInMagnitudes:magnitudes];

  for (NSUInteger peakIndex = 0; peakIndex < peaks.size(); peakIndex++) {
    NSInteger currentPeak = (NSInteger)peaks[peakIndex];
    NSInteger shiftedPeak = (NSInteger)llround((double)currentPeak * pitchFactor);
    if (shiftedPeak > (NSInteger)halfCount) break;

    NSInteger startIndex = peakIndex > 0
      ? currentPeak - (NSInteger)floor((double)(currentPeak - (NSInteger)peaks[peakIndex - 1]) / 2.0)
      : 0;
    NSInteger endIndex = peakIndex < peaks.size() - 1
      ? currentPeak + (NSInteger)ceil((double)((NSInteger)peaks[peakIndex + 1] - currentPeak) / 2.0)
      : (NSInteger)halfCount + 1;

    for (NSInteger offset = startIndex - currentPeak; offset < endIndex - currentPeak; offset++) {
      NSInteger binIndex = currentPeak + offset;
      NSInteger shiftedIndex = shiftedPeak + offset;
      if (shiftedIndex < 0 || shiftedIndex > (NSInteger)halfCount || binIndex < 0 || binIndex > (NSInteger)halfCount) continue;

      float omegaDelta = 2.0f * (float)M_PI * (float)(shiftedIndex - binIndex) / (float)_blockSize;
      float phase = omegaDelta * (float)_timeCursor;
      float phaseShiftReal = cosf(phase);
      float phaseShiftImag = sinf(phase);
      float valueReal = real[(NSUInteger)binIndex];
      float valueImag = imag[(NSUInteger)binIndex];

      float shiftedValueReal = valueReal * phaseShiftReal - valueImag * phaseShiftImag;
      float shiftedValueImag = valueReal * phaseShiftImag + valueImag * phaseShiftReal;
      shiftedReal[(NSUInteger)shiftedIndex] += shiftedValueReal;
      shiftedImag[(NSUInteger)shiftedIndex] += shiftedValueImag;
    }
  }
}

- (void)processHopWithPitchFactor:(float)pitchFactor usedChannels:(NSUInteger)usedChannels {
  for (NSUInteger channel = 0; channel < usedChannels; channel++) {
    LXPhaseVocoderChannelState &state = _channels[channel];
    std::copy(state.inputBuffer.begin() + _hopSize, state.inputBuffer.end(), state.inputBuffer.begin());
    std::copy(state.hopInput.begin(), state.hopInput.end(), state.inputBuffer.begin() + (_blockSize - _hopSize));

    std::vector<float> windowedInput = state.inputBuffer;
    [self applyWindow:windowedInput];

    std::vector<float> spectrumReal = windowedInput;
    std::vector<float> spectrumImag(_blockSize, 0);
    [self performFFTWithReal:spectrumReal imag:spectrumImag direction:FFTDirection(FFT_FORWARD)];

    std::vector<float> shiftedReal(_blockSize, 0);
    std::vector<float> shiftedImag(_blockSize, 0);
    [self shiftSpectrumWithReal:spectrumReal imag:spectrumImag outReal:shiftedReal outImag:shiftedImag pitchFactor:pitchFactor];
    [self completeSpectrumWithReal:shiftedReal imag:shiftedImag];

    [self performFFTWithReal:shiftedReal imag:shiftedImag direction:FFTDirection(FFT_INVERSE)];
    std::vector<float> timeDomain(_blockSize, 0);
    for (NSUInteger index = 0; index < _blockSize; index++) timeDomain[index] = shiftedReal[index] / (float)_blockSize;
    [self applyWindow:timeDomain];

    for (NSUInteger index = 0; index < _blockSize; index++) {
      state.outputBuffer[index] += timeDomain[index] / _overlapCount;
    }

    std::copy(state.outputBuffer.begin(), state.outputBuffer.begin() + _hopSize, state.outputQueue.begin());
    std::copy(state.outputBuffer.begin() + _hopSize, state.outputBuffer.end(), state.outputBuffer.begin());
    std::fill(state.outputBuffer.begin() + (_blockSize - _hopSize), state.outputBuffer.end(), 0.0f);
  }
}

- (void)processPCMChannels:(float *const *)channels frameCount:(NSUInteger)frameCount activeChannels:(NSUInteger)activeChannels pitchFactor:(float)pitchFactor {
  NSUInteger usedChannels = MIN(activeChannels, _channelCount);
  if (!channels || usedChannels == 0) return;
  if (fabsf(pitchFactor - 1.0f) < 0.01f) return;

  for (NSUInteger frame = 0; frame < frameCount; frame++) {
    for (NSUInteger channel = 0; channel < usedChannels; channel++) {
      _channels[channel].hopInput[_hopFill] = channels[channel][frame];
    }
    _hopFill += 1;

    if (_outputReadIndex < _hopSize) {
      for (NSUInteger channel = 0; channel < usedChannels; channel++) {
        channels[channel][frame] = _channels[channel].outputQueue[_outputReadIndex];
      }
      _outputReadIndex += 1;
    } else {
      for (NSUInteger channel = 0; channel < usedChannels; channel++) channels[channel][frame] = 0;
    }

    if (_hopFill >= _hopSize) {
      [self processHopWithPitchFactor:pitchFactor usedChannels:usedChannels];
      _hopFill = 0;
      _outputReadIndex = 0;
      _timeCursor += _hopSize;
    }
  }
}
@end

static AVAudioUnitReverbPreset LXSoundEffectReverbPresetForFileName(NSString *fileName) {
  if ([fileName isEqualToString:@"filter-telephone.wav"]) return AVAudioUnitReverbPresetSmallRoom;
  if ([fileName isEqualToString:@"s2_r4_bd.wav"]) return AVAudioUnitReverbPresetCathedral;
  if ([fileName isEqualToString:@"bright-hall.wav"]) return AVAudioUnitReverbPresetLargeHall;
  if ([fileName isEqualToString:@"cinema-diningroom.wav"]) return AVAudioUnitReverbPresetLargeRoom;
  if ([fileName isEqualToString:@"dining-living-true-stereo.wav"]) return AVAudioUnitReverbPresetMediumRoom;
  if ([fileName isEqualToString:@"living-bedroom-leveled.wav"]) return AVAudioUnitReverbPresetSmallRoom;
  if ([fileName isEqualToString:@"spreader50-65ms.wav"]) return AVAudioUnitReverbPresetMediumChamber;
  if ([fileName isEqualToString:@"s3_r1_bd.wav"]) return AVAudioUnitReverbPresetPlate;
  if ([fileName isEqualToString:@"matrix-reverb1.wav"]) return AVAudioUnitReverbPresetMediumHall;
  if ([fileName isEqualToString:@"matrix-reverb2.wav"]) return AVAudioUnitReverbPresetMediumHall2;
  if ([fileName isEqualToString:@"cardiod-35-10-spread.wav"]) return AVAudioUnitReverbPresetLargeChamber;
  if ([fileName isEqualToString:@"tim-omni-35-10-magnetic.wav"]) return AVAudioUnitReverbPresetMediumHall3;
  if ([fileName isEqualToString:@"feedback-spring.wav"]) return AVAudioUnitReverbPresetPlate;
  return AVAudioUnitReverbPresetMediumRoom;
}

static NSDictionary *LXCurrentSoundEffectConfig(void) {
  NSArray<NSNumber *> *gains = LXSoundEffectEqualizerGains;
  if (gains == nil || gains.count != LXSoundEffectEqualizerFrequencies().count) gains = LXSoundEffectDefaultEqualizerGains();
  return @{
    @"enabled": @(LXSoundEffectEqualizerEnabled),
    @"gains": gains,
    @"equalizer": @{
      @"enabled": @(LXSoundEffectEqualizerEnabled),
      @"gains": gains,
    },
    @"convolution": @{
      @"fileName": LXSoundEffectConvolutionFileName ?: @"",
      @"assetUri": LXSoundEffectConvolutionAssetUri ?: @"",
      @"mainGain": @(LXSoundEffectConvolutionMainGain),
      @"sendGain": @(LXSoundEffectConvolutionSendGain),
    },
    @"panner": @{
      @"enabled": @(LXSoundEffectPannerEnabled),
      @"soundR": @(LXSoundEffectPannerSoundR),
      @"speed": @(LXSoundEffectPannerSpeed),
    },
    @"pitchShifter": @{
      @"playbackRate": @(LXSoundEffectPitchShifterPlaybackRate),
    },
  };
}

static void LXUpdateSoundEffectConfig(NSDictionary *config) {
  NSDictionary *equalizerConfig = [config[@"equalizer"] isKindOfClass:[NSDictionary class]] ? config[@"equalizer"] : config;
  NSDictionary *convolutionConfig = [config[@"convolution"] isKindOfClass:[NSDictionary class]] ? config[@"convolution"] : nil;
  NSDictionary *pannerConfig = [config[@"panner"] isKindOfClass:[NSDictionary class]] ? config[@"panner"] : nil;
  NSDictionary *pitchShifterConfig = [config[@"pitchShifter"] isKindOfClass:[NSDictionary class]] ? config[@"pitchShifter"] : nil;

  BOOL enabled = [equalizerConfig[@"enabled"] boolValue];
  NSMutableArray<NSNumber *> *nextGains = [NSMutableArray arrayWithCapacity:LXSoundEffectEqualizerFrequencies().count];
  NSArray *inputGains = [equalizerConfig[@"gains"] isKindOfClass:[NSArray class]] ? equalizerConfig[@"gains"] : nil;
  for (NSUInteger index = 0; index < LXSoundEffectEqualizerFrequencies().count; index += 1) {
    id value = index < inputGains.count ? inputGains[index] : nil;
    [nextGains addObject:@([value respondsToSelector:@selector(floatValue)] ? [value floatValue] : 0.0f)];
  }

  LXSoundEffectEqualizerEnabled = enabled;
  LXSoundEffectEqualizerGains = nextGains.copy;
  LXSoundEffectConvolutionFileName = [convolutionConfig[@"fileName"] isKindOfClass:[NSString class]] ? [convolutionConfig[@"fileName"] copy] : @"";
  LXSoundEffectConvolutionAssetUri = [convolutionConfig[@"assetUri"] isKindOfClass:[NSString class]] ? [convolutionConfig[@"assetUri"] copy] : @"";
  LXSoundEffectConvolutionMainGain = LXSoundEffectClampFloatValue(convolutionConfig[@"mainGain"], 10.0f, 0.0f, 50.0f);
  LXSoundEffectConvolutionSendGain = LXSoundEffectClampFloatValue(convolutionConfig[@"sendGain"], 0.0f, 0.0f, 50.0f);
  LXSoundEffectPannerEnabled = [pannerConfig[@"enabled"] boolValue];
  LXSoundEffectPannerSoundR = LXSoundEffectClampFloatValue(pannerConfig[@"soundR"], 5.0f, 1.0f, 30.0f);
  LXSoundEffectPannerSpeed = LXSoundEffectClampFloatValue(pannerConfig[@"speed"], 25.0f, 1.0f, 50.0f);
  LXSoundEffectPitchShifterPlaybackRate = LXSoundEffectClampFloatValue(pitchShifterConfig[@"playbackRate"], 1.0f, 0.5f, 1.5f);
  [[NSNotificationCenter defaultCenter] postNotificationName:LXSoundEffectConfigDidChangeNotification
                                                      object:nil
                                                    userInfo:LXCurrentSoundEffectConfig()];
}

@interface SoundEffectModule : NSObject<RCTBridgeModule>
@end

@implementation SoundEffectModule

RCT_EXPORT_MODULE();

+ (BOOL)requiresMainQueueSetup {
  return YES;
}

RCT_REMAP_METHOD(updateConfig, updateConfig:(NSDictionary *)config resolver:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject) {
  LXUpdateSoundEffectConfig(config ?: @{});
  resolve(nil);
}

RCT_REMAP_METHOD(updateEqualizerConfig, updateEqualizerConfig:(NSDictionary *)config resolver:(RCTPromiseResolveBlock)resolve rejecter:(RCTPromiseRejectBlock)reject) {
  LXUpdateSoundEffectConfig(config ?: @{});
  resolve(nil);
}

@end
