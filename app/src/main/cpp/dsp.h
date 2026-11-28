// Real-time guitar DSP building blocks. Everything here is allocation-free after init().
#pragma once
#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstring>
#include <vector>

namespace af {

constexpr float kPi = 3.14159265358979323846f;

inline float dbToGain(float db) { return std::pow(10.0f, db / 20.0f); }
inline float clampf(float v, float lo, float hi) { return std::min(hi, std::max(lo, v)); }

// ---------------------------------------------------------------- Biquad (RBJ cookbook)
struct Biquad {
    float b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0;
    float z1 = 0, z2 = 0;

    inline float process(float x) {
        float y = b0 * x + z1;
        z1 = b1 * x - a1 * y + z2;
        z2 = b2 * x - a2 * y;
        return y;
    }
    void reset() { z1 = z2 = 0; }

    void set(float nb0, float nb1, float nb2, float na0, float na1, float na2) {
        b0 = nb0 / na0; b1 = nb1 / na0; b2 = nb2 / na0; a1 = na1 / na0; a2 = na2 / na0;
    }
    void lowpass(float fs, float f, float q) {
        float w = 2 * kPi * clampf(f, 10, fs * 0.45f) / fs, c = std::cos(w), a = std::sin(w) / (2 * q);
        set((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + a, -2 * c, 1 - a);
    }
    void highpass(float fs, float f, float q) {
        float w = 2 * kPi * clampf(f, 10, fs * 0.45f) / fs, c = std::cos(w), a = std::sin(w) / (2 * q);
        set((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + a, -2 * c, 1 - a);
    }
    void peak(float fs, float f, float q, float db) {
        float A = std::pow(10.0f, db / 40), w = 2 * kPi * clampf(f, 10, fs * 0.45f) / fs;
        float c = std::cos(w), a = std::sin(w) / (2 * q);
        set(1 + a * A, -2 * c, 1 - a * A, 1 + a / A, -2 * c, 1 - a / A);
    }
    void notch(float fs, float f, float q) {
        float w = 2 * kPi * clampf(f, 10, fs * 0.45f) / fs, c = std::cos(w), a = std::sin(w) / (2 * q);
        set(1, -2 * c, 1, 1 + a, -2 * c, 1 - a);
    }
    void lowShelf(float fs, float f, float db) {
        float A = std::pow(10.0f, db / 40), w = 2 * kPi * clampf(f, 10, fs * 0.45f) / fs;
        float c = std::cos(w), a = std::sin(w) / 2 * std::sqrt(2.0f), s = 2 * std::sqrt(A) * a;
        set(A * ((A + 1) - (A - 1) * c + s), 2 * A * ((A - 1) - (A + 1) * c), A * ((A + 1) - (A - 1) * c - s),
            (A + 1) + (A - 1) * c + s, -2 * ((A - 1) + (A + 1) * c), (A + 1) + (A - 1) * c - s);
    }
    void highShelf(float fs, float f, float db) {
        float A = std::pow(10.0f, db / 40), w = 2 * kPi * clampf(f, 10, fs * 0.45f) / fs;
        float c = std::cos(w), a = std::sin(w) / 2 * std::sqrt(2.0f), s = 2 * std::sqrt(A) * a;
        set(A * ((A + 1) + (A - 1) * c + s), -2 * A * ((A - 1) + (A + 1) * c), A * ((A + 1) + (A - 1) * c - s),
            (A + 1) - (A - 1) * c + s, 2 * ((A - 1) - (A + 1) * c), (A + 1) - (A - 1) * c - s);
    }
};

// One-pole filters, cheap and click-free.
struct OnePole {
    float a = 0, z = 0;
    void lowpass(float fs, float f) { a = std::exp(-2 * kPi * f / fs); }
    inline float lp(float x) { z = x + a * (z - x); return z; }
    inline float hp(float x) { return x - lp(x); }
    void reset() { z = 0; }
};

// Smooths a control value per sample to avoid zipper noise.
struct Smoother {
    float cur = 0, coef = 0.999f;
    void init(float fs, float ms, float v) { coef = std::exp(-1.0f / (fs * ms / 1000.0f)); cur = v; }
    inline float next(float target) { cur = target + coef * (cur - target); return cur; }
};

// ---------------------------------------------------------------- 4x oversampler
// Polyphase windowed-sinc FIR. Used around the clipping stages so harmonics don't alias.
class Oversampler4x {
public:
    static constexpr int kFactor = 4;
    static constexpr int kTaps = 64;  // total taps at the high rate (16 per phase)
    static constexpr int kPhaseTaps = kTaps / kFactor;

    Oversampler4x() {
        const float fc = 0.5f / kFactor * 0.9f;  // normalised to the high rate
        float sum = 0;
        for (int i = 0; i < kTaps; ++i) {
            float n = i - (kTaps - 1) / 2.0f;
            float sinc = n == 0 ? 2 * fc : std::sin(2 * kPi * fc * n) / (kPi * n);
            float win = 0.42f - 0.5f * std::cos(2 * kPi * i / (kTaps - 1)) + 0.08f * std::cos(4 * kPi * i / (kTaps - 1));
            h_[i] = sinc * win;
            sum += h_[i];
        }
        for (float& v : h_) v /= sum;
        for (int p = 0; p < kFactor; ++p)
            for (int j = 0; j < kPhaseTaps; ++j) poly_[p][j] = h_[j * kFactor + p] * kFactor;
        reset();
    }
    void reset() {
        std::memset(upHist_, 0, sizeof(upHist_));
        std::memset(downHist_, 0, sizeof(downHist_));
        upPos_ = downPos_ = 0;
    }
    // One input sample -> 4 samples at the high rate.
    inline void up(float x, float* out) {
        upPos_ = (upPos_ + kPhaseTaps - 1) % kPhaseTaps;
        upHist_[upPos_] = x;
        upHist_[upPos_ + kPhaseTaps] = x;
        const float* hst = upHist_ + upPos_;
        for (int p = 0; p < kFactor; ++p) {
            float acc = 0;
            for (int j = 0; j < kPhaseTaps; ++j) acc += poly_[p][j] * hst[j];
            out[p] = acc;
        }
    }
    // 4 high-rate samples -> one output sample.
    inline float down(const float* in) {
        for (int p = 0; p < kFactor; ++p) {
            downPos_ = (downPos_ + kTaps - 1) % kTaps;
            downHist_[downPos_] = in[p];
            downHist_[downPos_ + kTaps] = in[p];
        }
        const float* hst = downHist_ + downPos_;
        float acc = 0;
        for (int i = 0; i < kTaps; ++i) acc += h_[i] * hst[i];
        return acc;
    }

private:
    float h_[kTaps];
    float poly_[kFactor][kPhaseTaps];
    float upHist_[kPhaseTaps * 2];
    float downHist_[kTaps * 2];
    int upPos_ = 0, downPos_ = 0;
};

// ---------------------------------------------------------------- Hum filter
// Mains hum is a fundamental plus a ladder of harmonics; notch the first ten and roll off below the low strings.
class HumCut {
public:
    static constexpr int kNotches = 10;
    void init(float fs) { fs_ = fs; set(50); }
    void set(float mains) {
        for (int k = 0; k < kNotches; ++k) notch_[k].notch(fs_, mains * (k + 1), k == 0 ? 8.0f : 14.0f + k * 3);
        hp_.highpass(fs_, mains < 55 ? 45 : 52, 0.6f);
    }
    inline float process(float x) {
        x = hp_.process(x);
        for (auto& n : notch_) x = n.process(x);
        return x;
    }
    void reset() { hp_.reset(); for (auto& n : notch_) n.reset(); }

private:
    float fs_ = 48000;
    Biquad notch_[kNotches], hp_;
};

// ---------------------------------------------------------------- De-hiss
// Runs on the dry guitar before the amp. Splits off a mid band (700 Hz - 2.5 kHz) and a high band
// (above 2.5 kHz) and turns each down whenever it sits near its own noise floor, so hiss under a
// ringing note or a light string touch is pushed down while the note's body stays untouched.
// Floors are tracked automatically (slow-rising minimum), capped so bright playing never counts as hiss.
class Dehiss {
public:
    void init(float fs) {
        fs_ = fs;
        a1_.lowpass(fs, 700, 0.5f); a2_.lowpass(fs, 700, 0.5f);
        b1_.lowpass(fs, 2500, 0.5f); b2_.lowpass(fs, 2500, 0.5f);
        band_[0].init(fs, 0.00251f);  // mid cap -52 dBFS
        band_[1].init(fs, 0.00178f);  // high cap -55 dBFS
    }
    void setAmount(float a) {
        amount_ = clampf(a / 10.0f, 0, 1);
        band_[0].maxCut = dbToGain(-16 * amount_);
        band_[1].maxCut = dbToGain(-26 * amount_);
        band_[0].k = band_[1].k = 3.0f + 8.0f * amount_;
    }
    inline float process(float x) {
        if (amount_ <= 0) return x;
        float low = a2_.process(a1_.process(x));
        float rest = x - low;
        float mid = b2_.process(b1_.process(rest));
        float high = rest - mid;
        return low + band_[0].process(mid) + band_[1].process(high);
    }
    void reset() { a1_.reset(); a2_.reset(); b1_.reset(); b2_.reset(); band_[0].reset(); band_[1].reset(); }

private:
    struct Band {
        float att = 0, rel = 0, gAtt = 0, gRel = 0, rise = 1, msCoef = 0.99f, cap = 0.002f;
        float env = 0, ms = 1e-4f, floor = 1e-2f, gain = 1, maxCut = 0.3f, k = 8;
        void init(float fs, float capLevel) {
            cap = capLevel;
            att = std::exp(-1.0f / (fs * 0.002f));
            rel = std::exp(-1.0f / (fs * 0.06f));
            gAtt = std::exp(-1.0f / (fs * 0.003f));
            gRel = std::exp(-1.0f / (fs * 0.05f));
            rise = std::pow(10.0f, 3.0f / 20.0f / fs);
            msCoef = std::exp(-1.0f / (fs * 0.1f));
            reset();
        }
        void reset() { env = 0; ms = 1e-4f; floor = 1e-2f; gain = 1; }
        inline float process(float x) {
            float a = std::fabs(x);
            env = a > env ? a + att * (env - a) : a + rel * (env - a);
            ms = x * x + msCoef * (ms - x * x);
            floor = std::max(1e-6f, std::min({floor * rise, std::sqrt(ms), cap}));
            float thr = floor * k;
            float target = 1.0f;
            if (env < thr) { float r = env / thr; target = std::max(r * r * r, maxCut); }
            gain = target < gain ? target + gAtt * (gain - target) : target + gRel * (gain - target);
            return x * gain;
        }
    };
    float fs_ = 48000, amount_ = 0.6f;
    Biquad a1_, a2_, b1_, b2_;
    Band band_[2];
};

// ---------------------------------------------------------------- Fizz control (after the amp)
// High gain turns the input's hiss into fizz that grows as a note dies away. The real harmonics fade
// with the note, so the highs are turned down as the input level falls, guided by the gate's key level.
class FizzControl {
public:
    void init(float fs) {
        l1_.lowpass(fs, 3200, 0.5f); l2_.lowpass(fs, 3200, 0.5f);
        smooth_.init(fs, 15, 1);
    }
    void setAmount(float a) { maxCut_ = dbToGain(-24 * clampf(a / 10.0f, 0, 1)); }
    inline float process(float x, float key) {
        float low = l2_.process(l1_.process(x));
        float high = x - low;
        // key 1 = loud attack (keep all highs), key 0 = tail at the gate (cut fully)
        float k = 0.35f + 0.65f * std::sqrt(clampf(key, 0, 1));
        float g = smooth_.next(maxCut_ + (1 - maxCut_) * k);
        return low + high * g;
    }
    void reset() { l1_.reset(); l2_.reset(); }

private:
    Biquad l1_, l2_;
    Smoother smooth_;
    float maxCut_ = 0.1f;
};

// ---------------------------------------------------------------- Noise gate
class NoiseGate {
public:
    void init(float fs) {
        fs_ = fs;
        envAtt_ = std::exp(-1.0f / (fs * 0.0005f));
        envRel_ = std::exp(-1.0f / (fs * 0.12f));
        gainAtt_ = std::exp(-1.0f / (fs * 0.001f));
        gainRel_ = std::exp(-1.0f / (fs * 0.22f));
        holdSamples_ = int(fs * 0.09f);
        msCoef_ = std::exp(-1.0f / (fs * 0.1f));
        rise_ = std::pow(10.0f, 3.0f / 20.0f / fs);
    }
    void setThreshold(float db) { userOpen_ = dbToGain(db); }
    // Auto: the gate never opens for the rig's own noise, whatever the knob says.
    inline float process(float x) {
        float a = std::fabs(x);
        env_ = a > env_ ? a + envAtt_ * (env_ - a) : a + envRel_ * (env_ - a);
        ms_ = x * x + msCoef_ * (ms_ - x * x);
        // Capped at -50 dBFS so long ringing chords are never mistaken for noise.
        floor_ = std::max(1e-7f, std::min({floor_ * rise_, std::sqrt(ms_), 0.00316f}));
        open_ = std::max(userOpen_, floor_ * 4.0f);   // ~12 dB above the noise
        close_ = open_ * 0.5f;
        // Soft knee: full level above the threshold, then a steep fade (1:4) as a note dies away,
        // so ringing tails and light touches sink into silence instead of switching on the hiss.
        float target;
        if (env_ >= open_) { target = 1.0f; hold_ = holdSamples_; }
        else if (hold_ > 0) { --hold_; target = gain_; }
        else if (env_ <= close_) target = 0.0f;
        else { float r = (env_ - close_) / (open_ - close_); target = r * r * r; }
        gain_ = target > gain_ ? target + gainAtt_ * (gain_ - target) : target + gainRel_ * (gain_ - target);
        return x * gain_;
    }
    float gain() const { return gain_; }
    // How far the input sits above the gate, 0 at the threshold, 1 at 20 dB above it.
    float keyLevel() const {
        if (env_ <= open_) return 0.0f;
        return clampf(std::log10(env_ / open_) / 1.0f, 0.0f, 1.0f);
    }
    void reset() { env_ = 0; gain_ = 0; isOpen_ = false; hold_ = 0; ms_ = 1e-4f; floor_ = 1e-2f; }
    float floorDb() const { return 20 * std::log10(floor_); }

private:
    float fs_ = 48000, env_ = 0, gain_ = 0, open_ = 0.001f, close_ = 0.0005f, userOpen_ = 0.001f;
    float ms_ = 1e-4f, msCoef_ = 0.99f, floor_ = 1e-2f, rise_ = 1;
    float envAtt_ = 0, envRel_ = 0, gainAtt_ = 0, gainRel_ = 0;
    int hold_ = 0, holdSamples_ = 0;
    bool isOpen_ = false;
};

// ---------------------------------------------------------------- Overdrive pedal (runs at 4x)
// Mid-hump overdrive: low end bypasses the clipper, the clipped path is tone-filtered.
class Overdrive {
public:
    void init(float fsHigh) { fs_ = fsHigh; hp_.highpass(fs_, 720, 0.6f); lowPass_.lowpass(fs_, 250); setTone(5); }
    void setDrive(float knob) { gain_ = dbToGain(6 + knob * 4.2f); }  // 6..48 dB
    void setTone(float knob) { tone_.lowpass(fs_, 1200 + knob * 520, 0.7f); }
    void setLevel(float knob) { level_ = dbToGain(-18 + knob * 2.4f); }  // -18..+6 dB
    inline float process(float x) {
        float clip = hp_.process(x) * gain_;
        clip = clip / std::sqrt(1 + clip * clip);  // smooth symmetric diode-like curve
        float body = lowPass_.lp(x) * 0.6f;
        return (tone_.process(clip) * 0.5f + body) * level_;
    }
    void reset() { hp_.reset(); tone_.reset(); lowPass_.reset(); }

private:
    float fs_ = 192000, gain_ = 1, level_ = 1;
    Biquad hp_, tone_;
    OnePole lowPass_;
};

// ---------------------------------------------------------------- Built-in amp preamp (runs at 4x)
enum AmpVoice { kClean = 0, kCrunch = 1, kLead = 2, kMetal = 3, kNam = 4 };

class Preamp {
public:
    void init(float fsHigh) { fs_ = fsHigh; setVoice(kCrunch); }
    void setVoice(int v) {
        voice_ = v;
        switch (v) {
            case kClean:  stages_ = 1; inHp_.highpass(fs_, 60, 0.7f);  pre_.peak(fs_, 900, 0.7f, 0);  bias_ = 0.05f; minDb_ = -6; maxDb_ = 18; break;
            case kCrunch: stages_ = 2; inHp_.highpass(fs_, 90, 0.7f);  pre_.peak(fs_, 800, 0.7f, 2);  bias_ = 0.15f; minDb_ = 0;  maxDb_ = 32; break;
            case kLead:   stages_ = 3; inHp_.highpass(fs_, 120, 0.7f); pre_.peak(fs_, 750, 0.8f, 4);  bias_ = 0.20f; minDb_ = 6;  maxDb_ = 44; break;
            default:      stages_ = 3; inHp_.highpass(fs_, 190, 0.8f); pre_.peak(fs_, 1100, 0.9f, 5); bias_ = 0.25f; minDb_ = 12; maxDb_ = 54; break;
        }
        for (int i = 0; i < 3; ++i) {
            couple_[i].highpass(fs_, voice_ == kMetal ? 140 : 40, 0.7f);
            smooth_[i].lowpass(fs_, voice_ == kClean ? 14000 : 9000 - i * 1500, 0.7f);
        }
        setGain(gainKnob_);
    }
    void setGain(float knob) { gainKnob_ = knob; gain_ = dbToGain(minDb_ + (maxDb_ - minDb_) * knob / 10.0f); }
    inline float tube(float x) const { return std::tanh(x + bias_) - std::tanh(bias_); }
    inline float process(float x) {
        x = pre_.process(inHp_.process(x)) * gain_;
        for (int i = 0; i < stages_; ++i) {
            x = tube(x);
            x = smooth_[i].process(couple_[i].process(x));
            if (i + 1 < stages_) x *= 3.5f;
        }
        return x * (voice_ == kClean ? 3.6f : 0.8f);
    }
    void reset() {
        inHp_.reset(); pre_.reset();
        for (int i = 0; i < 3; ++i) { couple_[i].reset(); smooth_[i].reset(); }
    }

private:
    float fs_ = 192000, gain_ = 1, gainKnob_ = 5, bias_ = 0.1f, minDb_ = 0, maxDb_ = 30;
    int voice_ = kCrunch, stages_ = 2;
    Biquad inHp_, pre_, couple_[3], smooth_[3];
};

// ---------------------------------------------------------------- Tone stack + power amp (1x)
class PowerSection {
public:
    void init(float fs) { fs_ = fs; set(5, 5, 5, 5); }
    void set(float bass, float mid, float treble, float presence) {
        bass_.lowShelf(fs_, 120, (bass - 5) * 2.4f);
        mid_.peak(fs_, 650, 0.8f, (mid - 5) * 2.0f);
        treble_.highShelf(fs_, 2800, (treble - 5) * 2.4f);
        presence_.highShelf(fs_, 5000, (presence - 5) * 1.6f);
    }
    inline float process(float x, float drive) {
        x = treble_.process(mid_.process(bass_.process(x)));
        x *= drive;
        x = x / (1 + std::fabs(x));  // soft power-tube saturation
        return presence_.process(x) * 1.6f;
    }
    // Neural models already contain the power amp; only shape the tone.
    inline float toneOnly(float x) { return presence_.process(treble_.process(mid_.process(bass_.process(x)))); }
    void reset() { bass_.reset(); mid_.reset(); treble_.reset(); presence_.reset(); }

private:
    float fs_ = 48000;
    Biquad bass_, mid_, treble_, presence_;
};

// ---------------------------------------------------------------- Cabinet convolver
// Direct-form FIR with a doubled history buffer so the inner loop is contiguous (auto-vectorised).
class Convolver {
public:
    static constexpr int kMaxLen = 2048;
    void setIr(const std::vector<float>& ir) {
        len_ = std::min<int>(int(ir.size()), kMaxLen);
        for (int j = 0; j < len_; ++j) rev_[j] = ir[len_ - 1 - j];
        std::memset(hist_, 0, sizeof(hist_));
        pos_ = 0;
    }
    inline float process(float x) {
        if (len_ == 0) return x;
        hist_[pos_] = x;
        hist_[pos_ + len_] = x;
        const float* h = hist_ + pos_ + 1;
        float acc = 0;
        for (int j = 0; j < len_; ++j) acc += rev_[j] * h[j];
        if (++pos_ >= len_) pos_ = 0;
        return acc;
    }

private:
    int len_ = 0, pos_ = 0;
    float rev_[kMaxLen] = {};
    float hist_[kMaxLen * 2 + 1] = {};
};

// Synthetic speaker cabinets, built from filter responses so we ship no third-party IRs.
inline std::vector<float> makeCabIr(int type, float fs) {
    const int n = 1024;
    std::vector<float> ir(n, 0.0f);
    ir[0] = 1.0f;
    std::vector<Biquad> chain;
    auto add = [&](auto fn) { Biquad b; fn(b); chain.push_back(b); };
    switch (type) {
        case 0:  // 1x12 open back: airy, loose low end
            add([&](Biquad& b) { b.highpass(fs, 70, 0.8f); });
            add([&](Biquad& b) { b.peak(fs, 120, 1.2f, 2.5f); });
            add([&](Biquad& b) { b.peak(fs, 500, 1.0f, -2.0f); });
            add([&](Biquad& b) { b.peak(fs, 2300, 1.4f, 4.0f); });
            add([&](Biquad& b) { b.lowpass(fs, 6200, 0.6f); });
            add([&](Biquad& b) { b.lowpass(fs, 6800, 1.1f); });
            break;
        case 1:  // 2x12 British: chimey upper mids
            add([&](Biquad& b) { b.highpass(fs, 80, 0.9f); });
            add([&](Biquad& b) { b.peak(fs, 110, 1.4f, 3.0f); });
            add([&](Biquad& b) { b.peak(fs, 700, 0.9f, -2.5f); });
            add([&](Biquad& b) { b.peak(fs, 2800, 1.2f, 5.0f); });
            add([&](Biquad& b) { b.peak(fs, 4200, 2.0f, -3.0f); });
            add([&](Biquad& b) { b.lowpass(fs, 5600, 0.55f); });
            add([&](Biquad& b) { b.lowpass(fs, 6000, 1.3f); });
            break;
        default:  // 4x12 closed back: tight thump, aggressive mids
            add([&](Biquad& b) { b.highpass(fs, 75, 1.1f); });
            add([&](Biquad& b) { b.peak(fs, 100, 1.5f, 4.5f); });
            add([&](Biquad& b) { b.peak(fs, 400, 1.0f, -3.0f); });
            add([&](Biquad& b) { b.peak(fs, 1600, 1.0f, 2.0f); });
            add([&](Biquad& b) { b.peak(fs, 3200, 1.5f, 4.5f); });
            add([&](Biquad& b) { b.lowpass(fs, 5000, 0.55f); });
            add([&](Biquad& b) { b.lowpass(fs, 5400, 1.3f); });
            break;
    }
    for (int i = 0; i < n; ++i) {
        float x = ir[i];
        for (auto& b : chain) x = b.process(x);
        ir[i] = x;
    }
    // Close-mic reflection off the baffle gives the cone "honk".
    const int d = int(fs * 0.00045f);
    for (int i = n - 1; i >= d; --i) ir[i] += 0.25f * ir[i - d];
    for (int i = n * 3 / 4; i < n; ++i) ir[i] *= float(n - i) / (n / 4);
    // Normalise so the loudest frequency sits at unity.
    float peak = 1e-9f;
    for (int k = 1; k < 128; ++k) {
        float f = 40.0f * std::pow(250.0f, k / 128.0f), re = 0, im = 0;
        for (int i = 0; i < n; ++i) { float w = 2 * kPi * f * i / fs; re += ir[i] * std::cos(w); im -= ir[i] * std::sin(w); }
        peak = std::max(peak, std::sqrt(re * re + im * im));
    }
    for (float& v : ir) v /= peak;
    return ir;
}

// ---------------------------------------------------------------- Delay
class Delay {
public:
    void init(float fs) {
        fs_ = fs;
        buf_.assign(size_t(fs * 2.1f), 0.0f);
        fbLp_.lowpass(fs, 4200);
        time_.init(fs, 120, 0.35f * fs);
    }
    inline float process(float x, float timeMs, float feedback, float mix) {
        float d = time_.next(clampf(timeMs, 20, 2000) * fs_ / 1000.0f);
        int sz = int(buf_.size());
        float rp = float(w_) - d;
        while (rp < 0) rp += sz;
        int i0 = int(rp), i1 = (i0 + 1) % sz;
        float fr = rp - i0;
        float wet = buf_[i0] + fr * (buf_[i1] - buf_[i0]);
        buf_[w_] = x + fbLp_.lp(wet) * feedback;
        if (++w_ >= sz) w_ = 0;
        return x + wet * mix;
    }
    void reset() { std::fill(buf_.begin(), buf_.end(), 0.0f); fbLp_.reset(); }

private:
    float fs_ = 48000;
    std::vector<float> buf_;
    int w_ = 0;
    OnePole fbLp_;
    Smoother time_;
};

// ---------------------------------------------------------------- Reverb (Freeverb topology, stereo)
class Reverb {
public:
    void init(float fs) {
        static const int combs[8] = {1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617};
        static const int aps[4] = {556, 441, 341, 225};
        float s = fs / 44100.0f;
        for (int c = 0; c < 2; ++c) {
            int spread = c ? 23 : 0;
            for (int i = 0; i < 8; ++i) comb_[c][i].init(int((combs[i] + spread) * s));
            for (int i = 0; i < 4; ++i) ap_[c][i].init(int((aps[i] + spread) * s));
        }
        inHp_.highpass(fs, 200, 0.7f);
    }
    void set(float size, float damp) { fb_ = 0.7f + 0.28f * size; damp_ = 0.05f + 0.6f * damp; }
    inline void process(float x, float& l, float& r) {
        float in = inHp_.process(x) * 0.03f;
        float out[2];
        for (int c = 0; c < 2; ++c) {
            float acc = 0;
            for (int i = 0; i < 8; ++i) acc += comb_[c][i].process(in, fb_, damp_);
            for (int i = 0; i < 4; ++i) acc = ap_[c][i].process(acc);
            out[c] = acc;
        }
        l = out[0];
        r = out[1];
    }
    void reset() {
        for (auto& ch : comb_) for (auto& c : ch) c.clear();
        for (auto& ch : ap_) for (auto& a : ch) a.clear();
    }

private:
    struct Comb {
        std::vector<float> b; int i = 0; float store = 0;
        void init(int n) { b.assign(n, 0.0f); }
        void clear() { std::fill(b.begin(), b.end(), 0.0f); store = 0; }
        inline float process(float x, float fb, float damp) {
            float y = b[i];
            store = y * (1 - damp) + store * damp;
            b[i] = x + store * fb;
            if (++i >= int(b.size())) i = 0;
            return y;
        }
    };
    struct Allpass {
        std::vector<float> b; int i = 0;
        void init(int n) { b.assign(n, 0.0f); }
        void clear() { std::fill(b.begin(), b.end(), 0.0f); }
        inline float process(float x) {
            float bo = b[i];
            float y = bo - x;
            b[i] = x + bo * 0.5f;
            if (++i >= int(b.size())) i = 0;
            return y;
        }
    };
    Comb comb_[2][8];
    Allpass ap_[2][4];
    Biquad inHp_;
    float fb_ = 0.84f, damp_ = 0.2f;
};


// ---------------------------------------------------------------- Chorus (mono in, stereo out)
class Chorus {
public:
    void init(float fs) { fs_ = fs; buf_.assign(size_t(fs * 0.05f), 0.0f); }
    inline void process(float x, float rate, float depth, float mix, float& l, float& r) {
        const int sz = int(buf_.size());
        buf_[w_] = x;
        phase_ += rate / fs_;
        if (phase_ >= 1) phase_ -= 1;
        float base = 0.007f * fs_, dev = depth * 0.004f * fs_;
        float wl = tap(base + dev * std::sin(2 * kPi * phase_), sz);
        float wr = tap(base + dev * std::sin(2 * kPi * (phase_ + 0.25f)), sz);
        if (++w_ >= sz) w_ = 0;
        l = x * (1 - mix * 0.5f) + wl * mix;
        r = x * (1 - mix * 0.5f) + wr * mix;
    }
    void reset() { std::fill(buf_.begin(), buf_.end(), 0.0f); }

private:
    inline float tap(float d, int sz) {
        float rp = float(w_) - d;
        while (rp < 0) rp += sz;
        int i0 = int(rp), i1 = (i0 + 1) % sz;
        float fr = rp - i0;
        return buf_[i0] + fr * (buf_[i1] - buf_[i0]);
    }
    float fs_ = 48000, phase_ = 0;
    std::vector<float> buf_;
    int w_ = 0;
};

// ---------------------------------------------------------------- Looper (stereo)
// Overdubs write into a second buffer; when the playhead comes back round, the buffers swap.
// Undo is then just swapping back, so nothing heavy ever runs on the audio thread.
class Looper {
public:
    enum State { kEmpty = 0, kRecording, kPlaying, kOverdubbing, kStopped };
    enum Cmd { kNone = 0, kPress, kStop, kUndo, kClear };

    // Allocate off the audio thread.
    void allocate(float fs, float seconds) {
        if (ready_.load()) return;
        cap_ = size_t(fs * seconds);
        a_.assign(cap_ * 2, 0.0f);
        b_.assign(cap_ * 2, 0.0f);
        cur_ = a_.data(); alt_ = b_.data();
        ready_.store(true, std::memory_order_release);
    }
    bool allocated() const { return ready_.load(); }

    void command(int c) { cmd_.store(c, std::memory_order_release); }

    // in/out: interleaved stereo. Input is recorded, loop is added to out.
    void process(const float* in, float* out, int n, float level) {
        if (!ready_.load(std::memory_order_acquire)) return;
        handle(cmd_.exchange(kNone, std::memory_order_acq_rel));
        for (int i = 0; i < n; ++i) {
            float l = in[2 * i], r = in[2 * i + 1];
            switch (state_) {
                case kRecording:
                    cur_[2 * pos_] = l; cur_[2 * pos_ + 1] = r;
                    if (++pos_ >= cap_) { len_ = cap_; pos_ = 0; state_ = kPlaying; }
                    break;
                case kPlaying:
                case kOverdubbing: {
                    float pl = cur_[2 * pos_], pr = cur_[2 * pos_ + 1];
                    out[2 * i] += pl * level;
                    out[2 * i + 1] += pr * level;
                    if (syncing_) {
                        bool dub = state_ == kOverdubbing;
                        alt_[2 * pos_] = pl + (dub ? l : 0);
                        alt_[2 * pos_ + 1] = pr + (dub ? r : 0);
                    }
                    if (++pos_ >= len_) pos_ = 0;
                    if (syncing_ && pos_ == syncStart_) {
                        std::swap(cur_, alt_);
                        canUndo_ = true;
                        syncing_ = state_ == kOverdubbing;  // keep layering while still dubbing
                    }
                    break;
                }
                default: break;
            }
        }
        position_.store(len_ ? float(pos_) / len_ : (state_ == kRecording ? float(pos_) / cap_ : 0));
        length_.store(float(state_ == kRecording ? pos_ : len_));
        stateOut_.store(state_);
        undoOut_.store(canUndo_ || syncing_);
    }

    std::atomic<int> stateOut_{kEmpty};
    std::atomic<float> position_{0}, length_{0};
    std::atomic<bool> undoOut_{false};

private:
    void handle(int c) {
        switch (c) {
            case kPress:
                if (state_ == kEmpty) { pos_ = 0; len_ = 0; canUndo_ = false; syncing_ = false; state_ = kRecording; }
                else if (state_ == kRecording) { len_ = std::max<size_t>(pos_, 1); pos_ = 0; state_ = kPlaying; }
                else if (state_ == kPlaying) { state_ = kOverdubbing; if (!syncing_) { syncing_ = true; syncStart_ = pos_; } }
                else if (state_ == kOverdubbing) state_ = kPlaying;
                else if (state_ == kStopped) { pos_ = 0; state_ = kPlaying; }
                break;
            case kStop:
                if (state_ == kRecording) { len_ = std::max<size_t>(pos_, 1); pos_ = 0; state_ = kStopped; }
                else if (state_ == kPlaying || state_ == kOverdubbing) { syncing_ = false; state_ = kStopped; }
                else if (state_ == kStopped) { pos_ = 0; state_ = kPlaying; }
                break;
            case kUndo:
                if (syncing_) { syncing_ = false; if (state_ == kOverdubbing) state_ = kPlaying; }
                else if (canUndo_) { std::swap(cur_, alt_); canUndo_ = false; }
                break;
            case kClear:
                state_ = kEmpty; pos_ = 0; len_ = 0; syncing_ = false; canUndo_ = false;
                break;
            default: break;
        }
    }

    std::vector<float> a_, b_;
    float* cur_ = nullptr;
    float* alt_ = nullptr;
    size_t cap_ = 0, len_ = 0, pos_ = 0, syncStart_ = 0;
    int state_ = kEmpty;
    bool syncing_ = false, canUndo_ = false;
    std::atomic<int> cmd_{kNone};
    std::atomic<bool> ready_{false};
};

// Keeps the output below 0 dBFS without a hard clip.
inline float safetyLimit(float x) {
    float a = std::fabs(x);
    if (a <= 0.8f) return x;
    float y = 0.8f + 0.2f * std::tanh((a - 0.8f) / 0.2f);
    return x < 0 ? -y : y;
}

}  // namespace af
