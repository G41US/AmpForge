// The full signal chain: input -> gate -> drive -> amp -> cab -> delay -> reverb -> master.
// Independent of Oboe so it can be tested on a desktop.
#pragma once
#include <atomic>
#include <memory>
#include <string>
#include <vector>

#include "dsp.h"
#include "tuner.h"
#include "drums.h"
#include "fx.h"
#include <cmath>

namespace nam { class DSP; }

namespace af {

enum Param {
    kInputGain = 0,   // dB -12..24
    kGateOn, kGateThreshold,              // dB -90..-20
    kDriveOn, kDriveGain, kDriveTone, kDriveLevel,
    kAmpOn, kAmpModel, kAmpGain, kBass, kMid, kTreble, kPresence, kAmpVolume,
    kCabOn, kCabType,                     // 0..2 built-in, 3 custom IR
    kDelayOn, kDelayTime, kDelayFeedback, kDelayMix,  // ms, 0..10, 0..10
    kReverbOn, kReverbSize, kReverbDamp, kReverbMix,
    kMaster,                              // dB -40..6
    kMute,
    kChorusOn, kChorusRate, kChorusDepth, kChorusMix,  // 0..10
    kLoopLevel,                           // 0..10
    kHumCut,                              // 0 off, 1 = 50 Hz, 2 = 60 Hz
    kDehiss,                              // 0..10
    kDrumsOn, kDrumStyle, kTempo, kDrumLevel,  // style index, BPM, 0..10
    kWahOn, kWahPos, kWahTilt,                 // pos 0..1, tilt = phone drives pos
    kOctOn, kOctSub, kOctUp, kOctFuzz,         // 0..10
    kCompOn, kCompSustain, kCompLevel,         // 0..10
    kPhaserOn, kPhaserRate, kPhaserDepth,      // 0..10
    kTremOn, kTremRate, kTremDepth,            // 0..10
    kDualOn, kAmpB, kAmpBGain, kDualMode, kDualBlend,  // model 0..3, gain 0..10, 0 blend / 1 stereo split, blend 0..10
    kParamCount
};

class Chain {
public:
    Chain();
    ~Chain();
    void init(float fs, int maxBlock);
    void setParam(int id, float v) { if (id >= 0 && id < kParamCount) params_[id].store(v, std::memory_order_relaxed); }
    float param(int id) const { return params_[id].load(std::memory_order_relaxed); }

    // in: mono, out: interleaved stereo.
    void process(const float* in, float* out, int frames);

    // Called off the audio thread. Return "" on success, else a readable error.
    std::string loadNam(const std::string& path, std::string& nameOut);
    void unloadNam();
    void setCustomIr(std::vector<float> ir);
    void collectGarbage();

    const TunerRing& tuner() const { return tuner_; }
    float sampleRate() const { return fs_; }
    std::atomic<float> inPeak{0}, outPeak{0};

private:
    void applyParams();
    void processChunk(const float* in, float* out, int frames);

    float fs_ = 48000;
    int maxBlock_ = 4096;
    std::atomic<float> params_[kParamCount];
    float applied_[kParamCount];
    bool dirty_ = true;

    NoiseGate gate_;
    HumCut hum_;
    Dehiss dehiss_;
    FizzControl fizz_;
    std::vector<float> gateGain_, gateKey_;
public:
    // Noise learning: UI starts it, audio thread measures the loudest idle input.
    void learnNoise() { learnMax_.store(0); learnLeft_.store(int(fs_ * 2)); }
    bool learning() const { return learnLeft_.load() > 0; }
    float learnedDb() const { float m = learnMax_.load(); return m > 0 ? 20 * std::log10(m) : -96; }
private:
    std::atomic<int> learnLeft_{0};
    std::atomic<float> learnMax_{0};
    Oversampler4x os_;
    Overdrive drive_;
    Preamp pre_;
    PowerSection power_;
    Convolver cab_;
    Delay delay_;
    Reverb reverb_;
    Chorus chorus_;
    Compressor comp_;
    Wah wah_;
    OctaveFuzz oct_;
    Phaser phaserL_, phaserR_;
    Tremolo trem_;
    Oversampler4x osB_;
    Preamp preB_;
    PowerSection powerB_;
    Convolver cabB_;
    FizzControl fizzB_;
    Smoother ampVolB_;
    std::vector<float> monoB_;
    std::vector<float> stereo_;
public:
    Looper looper;
    Drummer drums;
private:
    Smoother inGain_, master_, ampVol_, revMix_;
    TunerRing tuner_;

    std::vector<float> mono_;
    nam::DSP* nam_ = nullptr;             // owned by the audio thread
    std::atomic<nam::DSP*> namNext_{nullptr};
    std::atomic<nam::DSP*> namTrash_{nullptr};
    std::atomic<bool> namUnload_{false};
    float namOutGain_ = 1;
    std::atomic<float> namOutGainNext_{1};

    std::vector<float> builtInIr_[3];
    std::vector<float>* custom_ = nullptr;  // owned by the audio thread
    std::atomic<std::vector<float>*> irNext_{nullptr};
    std::atomic<std::vector<float>*> irTrash_{nullptr};
    int cabLoaded_ = -1;
};

}  // namespace af
