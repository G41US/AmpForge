#include "chain.h"

#include <cmath>
#include <exception>

#include "NAM/dsp.h"
#include "NAM/get_dsp.h"

namespace af {

static const float kDefaults[kParamCount] = {
    6,            // input gain dB
    1, -62,       // gate
    0, 4, 5, 6,   // drive
    1, kCrunch, 5, 5, 5, 6, 5, 6,  // amp
    1, 2,         // cab
    0, 380, 3, 3, // delay
    1, 5, 4, 2,   // reverb
    -6,           // master dB
    0,            // mute
    0, 3, 5, 5,   // chorus
    7,            // loop level
    1,            // hum cut 50 Hz
    6,            // de-hiss
    0, 1, 100, 6, // drums: off, rock, 100 BPM, level
    0, 0.5f, 0,   // wah
    0, 6, 0, 5,   // octave fuzz
    0, 5, 5,      // compressor
    0, 3, 6,      // phaser
    0, 4, 5,      // tremolo
    0, 0, 5, 1, 5, // dual amp: off, clean, gain 5, stereo split, blend
};

Chain::Chain() {
    for (int i = 0; i < kParamCount; ++i) { params_[i].store(kDefaults[i]); applied_[i] = 0; }
}

Chain::~Chain() {
    delete nam_;
    delete namNext_.exchange(nullptr);
    delete namTrash_.exchange(nullptr);
    delete custom_;
    delete irNext_.exchange(nullptr);
    delete irTrash_.exchange(nullptr);
}

void Chain::init(float fs, int maxBlock) {
    fs_ = fs;
    maxBlock_ = std::max(256, maxBlock);
    mono_.assign(maxBlock_, 0.0f);
    const float hi = fs * Oversampler4x::kFactor;
    gate_.init(fs);
    hum_.init(fs);
    dehiss_.init(fs);
    fizz_.init(fs);
    gateGain_.assign(maxBlock_, 1.0f);
    gateKey_.assign(maxBlock_, 1.0f);
    os_.reset();
    drive_.init(hi);
    pre_.init(hi);
    power_.init(fs);
    delay_.init(fs);
    reverb_.init(fs);
    chorus_.init(fs);
    comp_.init(fs); wah_.init(fs); oct_.init(fs); phaserL_.init(fs); phaserR_.init(fs); trem_.init(fs);
    osB_.reset(); preB_.init(hi); powerB_.init(fs); fizzB_.init(fs);
    ampVolB_.init(fs, 20, 1);
    monoB_.assign(maxBlock_, 0.0f);
    drums.init(fs);
    stereo_.assign(size_t(maxBlock_) * 2, 0.0f);
    inGain_.init(fs, 20, dbToGain(param(kInputGain)));
    master_.init(fs, 20, dbToGain(param(kMaster)));
    ampVol_.init(fs, 20, 1);
    revMix_.init(fs, 30, 0);
    for (int t = 0; t < 3; ++t) builtInIr_[t] = makeCabIr(t, fs);
    dirty_ = true;
    cabLoaded_ = -1;
    if (nam_) nam_->Reset(fs, maxBlock_);
}

std::string Chain::loadNam(const std::string& path, std::string& nameOut) {
    collectGarbage();
    std::unique_ptr<nam::DSP> model;
    try {
        model = nam::get_dsp(std::filesystem::path(path));
    } catch (const std::exception& e) {
        return std::string("This file isn't a model AmpForge can open (") + e.what() + ").";
    } catch (...) {
        return "This file isn't a model AmpForge can open.";
    }
    if (!model) return "This file isn't a model AmpForge can open.";
    const double expected = model->GetExpectedSampleRate();
    if (expected > 0 && std::fabs(expected - fs_) > 1 && !model->SupportsArbitrarySampleRate())
        nameOut = "Recorded at " + std::to_string(int(expected)) + " Hz; may sound slightly off.";
    model->Reset(fs_, maxBlock_);
    // Match loudness to the built-in amps.
    float out = 1;
    {
        // Loudness tags vary between capture tools, so measure with a burst of noise at guitar level.
        uint32_t seed = 12345;
        std::vector<float> buf(maxBlock_);
        double sum = 0;
        int count = 0;
        for (int done = 0; done < int(fs_); done += maxBlock_) {
            for (float& v : buf) { seed = seed * 1664525u + 1013904223u; v = (int32_t(seed) / 2147483648.0f) * 0.1f; }
            float* io[1] = {buf.data()};
            model->process(io, io, maxBlock_);
            if (done > fs_ / 4) for (float v : buf) { sum += double(v) * v; ++count; }
        }
        const float rms = count ? float(std::sqrt(sum / count)) : 0.0f;
        if (rms > 1e-6f) out = clampf(0.35f / rms, 0.03f, 30.0f);
        model->Reset(fs_, maxBlock_);
    }
    namOutGainNext_.store(out);
    namUnload_.store(false);
    delete namNext_.exchange(model.release());
    return "";
}

void Chain::unloadNam() { delete namNext_.exchange(nullptr); namUnload_.store(true); }

void Chain::setCustomIr(std::vector<float> ir) {
    collectGarbage();
    delete irNext_.exchange(new std::vector<float>(std::move(ir)));
}

void Chain::collectGarbage() {
    delete namTrash_.exchange(nullptr);
    delete irTrash_.exchange(nullptr);
}

void Chain::applyParams() {
    // Hand-offs from the loader thread.
    // Never free memory here: old objects go to a trash slot the UI thread empties.
    if (namTrash_.load() == nullptr) {
        if (nam::DSP* next = namNext_.exchange(nullptr)) {
            namTrash_.store(nam_);
            nam_ = next;
            namOutGain_ = namOutGainNext_.load();
        } else if (namUnload_.exchange(false) && nam_) {
            namTrash_.store(nam_);
            nam_ = nullptr;
        }
    }
    if (irTrash_.load() == nullptr) {
        if (std::vector<float>* ir = irNext_.exchange(nullptr)) {
            irTrash_.store(custom_);
            custom_ = ir;
            if (int(param(kCabType)) == 3) cabLoaded_ = -1;
        }
    }

    float p[kParamCount];
    for (int i = 0; i < kParamCount; ++i) p[i] = param(i);
    auto changed = [&](std::initializer_list<int> ids) {
        bool c = false;
        for (int id : ids) if (dirty_ || p[id] != applied_[id]) c = true;
        return c;
    };
    if (changed({kGateThreshold})) gate_.setThreshold(p[kGateThreshold]);
    if (changed({kDehiss})) { dehiss_.setAmount(p[kDehiss]); fizz_.setAmount(p[kDehiss]); }
    if (changed({kHumCut}) && p[kHumCut] > 0.5f) { hum_.set(p[kHumCut] > 1.5f ? 60 : 50); hum_.reset(); }
    if (changed({kDriveGain})) drive_.setDrive(p[kDriveGain]);
    if (changed({kDriveTone})) drive_.setTone(p[kDriveTone]);
    if (changed({kDriveLevel})) drive_.setLevel(p[kDriveLevel]);
    if (changed({kAmpModel})) {
        int v = int(p[kAmpModel]);
        if (v != kNam) { pre_.setVoice(v); pre_.reset(); }
    }
    if (changed({kAmpGain, kAmpModel})) pre_.setGain(p[kAmpGain]);
    if (changed({kBass, kMid, kTreble, kPresence})) {
        power_.set(p[kBass], p[kMid], p[kTreble], p[kPresence]);
        powerB_.set(p[kBass], p[kMid], p[kTreble], p[kPresence]);
    }
    if (changed({kAmpB})) { preB_.setVoice(int(clampf(p[kAmpB], 0, 3))); preB_.reset(); }
    if (changed({kAmpBGain, kAmpB})) preB_.setGain(p[kAmpBGain]);
    if (changed({kCompSustain, kCompLevel})) comp_.set(p[kCompSustain], p[kCompLevel]);
    if (changed({kReverbSize, kReverbDamp})) reverb_.set(p[kReverbSize] / 10, p[kReverbDamp] / 10);
    int cab = int(p[kCabType]);
    if (cab != cabLoaded_) {
        if (cab >= 0 && cab < 3) cab_.setIr(builtInIr_[cab]);
        else if (cab == 3 && custom_) cab_.setIr(*custom_);
        else cab_.setIr(builtInIr_[2]);
        cabB_.setIr(cab >= 0 && cab < 3 ? builtInIr_[cab] : (cab == 3 && custom_ ? *custom_ : builtInIr_[2]));
        cabLoaded_ = cab;
    }
    for (int i = 0; i < kParamCount; ++i) applied_[i] = p[i];
    dirty_ = false;
}

void Chain::process(const float* in, float* out, int frames) {
    applyParams();
    for (int off = 0; off < frames; off += maxBlock_) {
        int n = std::min(maxBlock_, frames - off);
        processChunk(in + off, out + off * 2, n);
    }
}

void Chain::processChunk(const float* in, float* out, int n) {
    const float* p = applied_;
    const bool gateOn = p[kGateOn] > 0.5f, driveOn = p[kDriveOn] > 0.5f, ampOn = p[kAmpOn] > 0.5f;
    const int model = int(p[kAmpModel]);
    const bool useNam = ampOn && model == kNam && nam_ != nullptr;
    const bool builtIn = ampOn && model != kNam;
    const float inGainT = dbToGain(p[kInputGain]);
    float peakIn = 0, peakOut = 0;

    // Stage 1: input, gate, pedals, oversampled clipping.
    float hi[Oversampler4x::kFactor];
    const bool compOn = p[kCompOn] > 0.5f, wahOn = p[kWahOn] > 0.5f, octOn = p[kOctOn] > 0.5f;
    const bool dual = ampOn && p[kDualOn] > 0.5f;
    const bool humOn = p[kHumCut] > 0.5f;
    int learn = learnLeft_.load(std::memory_order_relaxed);
    float learnMax = learn > 0 ? learnMax_.load(std::memory_order_relaxed) : 0;
    for (int i = 0; i < n; ++i) {
        float x = in[i] * inGain_.next(inGainT);
        if (humOn) x = hum_.process(x);
        peakIn = std::max(peakIn, std::fabs(x));
        tuner_.push(x);
        if (learn > 0) { learnMax = std::max(learnMax, std::fabs(x)); --learn; }
        x = dehiss_.process(x);
        if (gateOn) {
            x = gate_.process(x);
            gateGain_[i] = gate_.gain();
            gateKey_[i] = gate_.keyLevel();
        } else {
            gateGain_[i] = 1.0f;
            gateKey_[i] = 1.0f;
        }
        if (compOn) x = comp_.process(x);
        if (wahOn) x = wah_.process(x, p[kWahPos]);
        if (octOn) x = oct_.process(x, p[kOctSub], p[kOctUp], p[kOctFuzz]);
        if (driveOn || builtIn || dual) {
            os_.up(x, hi);
            if (driveOn) for (float& s : hi) s = drive_.process(s);
            if (dual) {
                float hiB[Oversampler4x::kFactor];
                for (int k = 0; k < Oversampler4x::kFactor; ++k) hiB[k] = preB_.process(hi[k]);
                monoB_[i] = osB_.down(hiB);
            }
            if (builtIn) for (float& s : hi) s = pre_.process(s);
            x = os_.down(hi);
        }
        mono_[i] = x;
    }
    if (learnLeft_.load(std::memory_order_relaxed) > 0) {
        learnMax_.store(learnMax, std::memory_order_relaxed);
        learnLeft_.store(std::max(learn, 0), std::memory_order_relaxed);
    }

    // Stage 2: neural amp model, block-based.
    if (useNam) {
        const float g = dbToGain((p[kAmpGain] - 5) * 2.4f);  // knob 5 = unity, +/-12 dB
        for (int i = 0; i < n; ++i) mono_[i] *= g;
        float* ioIn[1] = {mono_.data()};
        float* ioOut[1] = {mono_.data()};
        nam_->process(ioIn, ioOut, n);
        for (int i = 0; i < n; ++i) mono_[i] *= namOutGain_;
    }

    // Stage 3: tone stack, cab, time effects, output.
    const bool cabOn = p[kCabOn] > 0.5f, delayOn = p[kDelayOn] > 0.5f, revOn = p[kReverbOn] > 0.5f;
    const float volT = ampOn ? dbToGain(-24 + p[kAmpVolume] * 3) * 2.0f : 1.0f;
    const float masterT = p[kMute] > 0.5f ? 0.0f : dbToGain(p[kMaster]);
    const float fb = clampf(p[kDelayFeedback] / 10.0f * 0.9f, 0, 0.9f), dMix = p[kDelayMix] / 10.0f;
    const float rMixT = revOn ? p[kReverbMix] / 10.0f : 0.0f;
    const float powerDrive = model == kClean ? 0.8f : 1.4f;
    const bool chorusOn = p[kChorusOn] > 0.5f;
    for (int i = 0; i < n; ++i) {
        float x = mono_[i];
        if (ampOn) {
            x = useNam ? power_.toneOnly(x) : (builtIn ? power_.process(x, powerDrive) : x);
            x *= ampVol_.next(volT);
        }
        if (cabOn) x = cab_.process(x);
        // Gate again after the amp: amp compression would otherwise hold the hissy tail up.
        const float post = std::max(gateGain_[i], 0.28f);
        x *= post;
        const bool fizzOn = p[kDehiss] > 0.05f && (driveOn || model != kClean || useNam);
        if (fizzOn) x = fizz_.process(x, gateKey_[i]);
        float l = x, r = x;
        if (dual) {
            float xb = powerB_.process(monoB_[i], int(p[kAmpB]) == kClean ? 0.8f : 1.4f) * ampVolB_.next(volT);
            if (cabOn) xb = cabB_.process(xb);
            xb *= post;
            if (fizzOn) xb = fizzB_.process(xb, gateKey_[i]);
            if (p[kDualMode] > 0.5f) { l = x; r = xb; }  // amp A left, amp B right
            else { const float b = p[kDualBlend] / 10.0f; l = r = x * (1 - b) + xb * b; }
        }
        if (p[kPhaserOn] > 0.5f) { l = phaserL_.process(l, p[kPhaserRate], p[kPhaserDepth], 0); r = phaserR_.process(r, p[kPhaserRate], p[kPhaserDepth], 0.25f); }
        if (p[kTremOn] > 0.5f) { const float g = trem_.gain(p[kTremRate], p[kTremDepth]); l *= g; r *= g; }
        if (chorusOn) {
            const float m = 0.5f * (l + r);
            float cl, cr;
            chorus_.process(m, 0.2f + p[kChorusRate] * 0.5f, p[kChorusDepth] / 10.0f, p[kChorusMix] / 10.0f, cl, cr);
            l += cl - m;
            r += cr - m;
        }
        if (delayOn) {
            float m = 0.5f * (l + r);
            float wet = delay_.process(m, p[kDelayTime], fb, dMix) - m;
            l += wet;
            r += wet;
        }
        float rm = revMix_.next(rMixT);
        if (rm > 0.0005f) {
            float rl, rr;
            reverb_.process(0.5f * (l + r), rl, rr);
            l += rl * rm * 3;
            r += rr * rm * 3;
        }
        stereo_[2 * i] = l;
        stereo_[2 * i + 1] = r;
    }
    looper.process(stereo_.data(), stereo_.data(), n, p[kLoopLevel] / 7.0f);
    // After the looper so loops don't capture the drums; before master so it sets the overall level.
    if (p[kDrumsOn] > 0.5f) drums.process(stereo_.data(), n, int(p[kDrumStyle]), p[kTempo], p[kDrumLevel] / 10.0f * 0.6f);
    else if (applied_[kDrumsOn] != p[kDrumsOn]) drums.reset();
    for (int i = 0; i < n; ++i) {
        float m = master_.next(masterT);
        float l = safetyLimit(stereo_[2 * i] * m);
        float r = safetyLimit(stereo_[2 * i + 1] * m);
        if (!std::isfinite(l) || !std::isfinite(r)) { l = r = 0; }
        peakOut = std::max(peakOut, std::max(std::fabs(l), std::fabs(r)));
        out[2 * i] = l;
        out[2 * i + 1] = r;
    }
    inPeak.store(std::max(peakIn, inPeak.load(std::memory_order_relaxed) * 0.9f), std::memory_order_relaxed);
    outPeak.store(std::max(peakOut, outPeak.load(std::memory_order_relaxed) * 0.9f), std::memory_order_relaxed);
}

}  // namespace af
