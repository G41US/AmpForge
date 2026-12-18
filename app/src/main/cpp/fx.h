// Extra pedals: compressor, wah, octave fuzz (before the amp); phaser, tremolo (after the cab).
#pragma once
#include <cmath>

#include "dsp.h"

namespace af {

class Compressor {
public:
    void init(float fs) {
        att_ = std::exp(-1.0f / (fs * 0.003f));
        rel_ = std::exp(-1.0f / (fs * 0.15f));
    }
    // sustain 0..10 lowers the threshold from -10 to -40 dB; level 0..10 is -12..+12 dB after makeup.
    void set(float sustain, float level) {
        thrDb_ = -10 - sustain * 3;
        makeup_ = dbToGain(-thrDb_ * (1 - 1 / kRatio) * 0.6f + (level - 5) * 2.4f);
    }
    inline float process(float x) {
        float a = std::fabs(x);
        env_ = a > env_ ? a + att_ * (env_ - a) : a + rel_ * (env_ - a);
        float db = 20 * std::log10(env_ + 1e-9f);
        float gainDb = db > thrDb_ ? (thrDb_ + (db - thrDb_) / kRatio) - db : 0;
        return x * dbToGain(gainDb) * makeup_;
    }
    void reset() { env_ = 0; }

private:
    static constexpr float kRatio = 4;
    float att_ = 0, rel_ = 0, env_ = 0, thrDb_ = -20, makeup_ = 1;
};

// Resonant band-pass swept from heel (dark) to toe (bright); position comes from a knob or phone tilt.
class Wah {
public:
    void init(float fs) { fs_ = fs; pos_.init(fs, 15, 0.5f); }
    inline float process(float x, float pos) {
        float p = pos_.next(clampf(pos, 0, 1));
        float f = 350.0f * std::pow(6.3f, p);  // 350 Hz .. 2.2 kHz
        float g = std::tan(kPi * f / fs_), k = 1 / 3.5f;  // Q 3.5
        // Zavalishin state-variable filter (trapezoidal, stable when swept).
        float a1 = 1 / (1 + g * (g + k)), a2 = g * a1;
        float v1 = a1 * ic1_ + a2 * (x - ic2_);
        float v2 = ic2_ + g * v1;
        ic1_ = 2 * v1 - ic1_;
        ic2_ = 2 * v2 - ic2_;
        return v1 * 2.6f + x * 0.12f;
    }
    void reset() { ic1_ = ic2_ = 0; }

private:
    float fs_ = 48000, ic1_ = 0, ic2_ = 0;
    Smoother pos_;
};

// Analog-style octave: a flip-flop on the zero crossings gives the octave below (single notes),
// full-wave rectifying gives the octave above, then a fuzz stage.
class OctaveFuzz {
public:
    void init(float fs) {
        lp_.lowpass(fs, 400, 0.7f);
        subLp_.lowpass(fs, 700, 0.7f);
        upHp_.highpass(fs, 120, 0.7f);
        envAtt_ = std::exp(-1.0f / (fs * 0.002f));
        envRel_ = std::exp(-1.0f / (fs * 0.08f));
    }
    // sub, up, fuzz: 0..10
    inline float process(float x, float sub, float up, float fuzz) {
        float a = std::fabs(x);
        env_ = a > env_ ? a + envAtt_ * (env_ - a) : a + envRel_ * (env_ - a);
        float f = lp_.process(x);
        bool pos = f > 0;
        if (pos && !wasPos_) flip_ = !flip_;  // toggles every cycle -> half the frequency
        wasPos_ = pos;
        float subSig = subLp_.process((flip_ ? 1.0f : -1.0f) * env_);
        float upSig = upHp_.process(a);
        float mix = x + subSig * (sub / 10.0f) * 1.5f + upSig * (up / 10.0f) * 2.0f;
        // shortcut: the fuzz runs at the base rate (some aliasing, part of the fuzz sound); move into the 4x section if it sounds harsh.
        float g = dbToGain(fuzz * 4.0f);
        return std::tanh(mix * g) * 0.4f;
    }
    void reset() { lp_.reset(); subLp_.reset(); upHp_.reset(); env_ = 0; }

private:
    Biquad lp_, subLp_, upHp_;
    float envAtt_ = 0, envRel_ = 0, env_ = 0;
    bool flip_ = false, wasPos_ = false;
};

class Phaser {
public:
    void init(float fs) { fs_ = fs; }
    inline float process(float x, float rate, float depth, float phaseOffset) {
        phase_ += (0.1f + rate * 0.5f) / fs_;
        if (phase_ >= 1) phase_ -= 1;
        float lfo = 0.5f + 0.5f * std::sin(2 * kPi * (phase_ + phaseOffset));
        float f = 200.0f * std::pow(8.0f, lfo * clampf(depth / 10.0f, 0, 1));
        float t = std::tan(kPi * f / fs_), c = (t - 1) / (t + 1);
        float y = x + fb_ * 0.5f;
        for (float& z : z_) { float out = c * y + z; z = y - c * out; y = out; }
        fb_ = y;
        return 0.5f * (x + y);
    }
    void reset() { for (float& z : z_) z = 0; fb_ = 0; }

private:
    float fs_ = 48000, phase_ = 0, fb_ = 0;
    float z_[4] = {};
};

class Tremolo {
public:
    void init(float fs) { fs_ = fs; }
    inline float gain(float rate, float depth) {
        phase_ += (1.0f + rate * 0.9f) / fs_;
        if (phase_ >= 1) phase_ -= 1;
        float lfo = 0.5f + 0.5f * std::sin(2 * kPi * phase_);
        return 1 - clampf(depth / 10.0f, 0, 1) * lfo;
    }

private:
    float fs_ = 48000, phase_ = 0;
};

}  // namespace af
