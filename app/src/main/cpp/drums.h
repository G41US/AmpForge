// Practice drummer: a synthesised kit playing step patterns, plus a metronome click.
#pragma once
#include <atomic>
#include <cmath>
#include <cstdint>

namespace af {

class Drummer {
public:
    enum Style { kMetronome = 0, kRock, kPop, kAfrobeats, kHighlife, kShuffle, kMetal, kStyleCount };

    void init(float fs) { fs_ = fs; reset(); }
    void reset() { samplePos_ = 0; step_ = -1; kick_.t = snare_.t = hat_.t = click_.t = 1e9f; }

    // Adds the drums into interleaved stereo.
    void process(float* stereo, int n, int style, float bpm, float level) {
        style = style < 0 || style >= kStyleCount ? 0 : style;
        const Pattern& p = kPatterns[style];
        const double stepLen = fs_ * 60.0 / (bpm < 30 ? 30 : bpm) / p.stepsPerBeat;
        for (int i = 0; i < n; ++i) {
            if (samplePos_ >= stepLen * (step_ + 1) || step_ < 0) {
                step_ = (step_ + 1) % p.steps;
                if (step_ == 0) samplePos_ = 0;
                trigger(p, step_);
                beat_.store(step_ / p.stepsPerBeat);
            }
            samplePos_ += 1;
            float l, r;
            voice(l, r);
            stereo[2 * i] += l * level;
            stereo[2 * i + 1] += r * level;
        }
    }

    std::atomic<int> beat_{0};

private:
    struct Pattern { int steps, stepsPerBeat; const char *kick, *snare, *hat, *click; };
    // x = hit, a = accent (click lane only). 16 steps = 4/4 in 16ths, 12 steps = 4 beats of triplets.
    static constexpr Pattern kPatterns[kStyleCount] = {
        {16, 4, "................", "................", "................", "a...x...x...x..."},
        {16, 4, "x.......x.x.....", "....x.......x...", "x.x.x.x.x.x.x.x.", "................"},
        {16, 4, "x...x...x...x...", "....x.......x...", "..x...x...x...x.", "................"},
        {16, 4, "x.....x.x.......", "...x...x...x..x.", "xxx.xxx.xxx.xxx.", "................"},
        {12, 3, "x.....x.....", "...x.....x..", "xxxxxxxxxxxx", "x.x.xx.x.x.x"},
        {12, 3, "x.....x.....", "...x.....x..", "x.xx.xx.xx.x", "............"},
        {16, 4, "xxxxxxxxxxxxxxxx", "....x.......x...", "x...x...x...x...", "................"},
    };

    struct Hit { float t = 1e9f, vel = 1; };

    void trigger(const Pattern& p, int s) {
        if (p.kick[s] == 'x') kick_ = {0, 1};
        if (p.snare[s] == 'x') snare_ = {0, 1};
        if (p.hat[s] == 'x') hat_ = {0, (s % p.stepsPerBeat) == 0 ? 1.0f : 0.6f};
        if (p.click[s] == 'a') { click_ = {0, 1}; clickHz_ = 1600; }
        else if (p.click[s] == 'x') { click_ = {0, 0.7f}; clickHz_ = p.stepsPerBeat == 3 ? 900 : 1100; }
    }

    inline float noise() { seed_ = seed_ * 1664525u + 1013904223u; return int32_t(seed_) / 2147483648.0f; }

    void voice(float& l, float& r) {
        const float dt = 1.0f / fs_;
        float k = 0, s = 0, h = 0, c = 0;
        if (kick_.t < 0.5f) {
            float f = 48 + 110 * std::exp(-kick_.t / 0.03f);
            kickPhase_ += 2 * 3.14159265f * f * dt;
            k = std::sin(kickPhase_) * std::exp(-kick_.t / 0.22f) * 0.9f * kick_.vel;
            kick_.t += dt;
        } else kickPhase_ = 0;
        if (snare_.t < 0.4f) {
            float nz = noise();
            snareHp_ = nz - snareLp_; snareLp_ += 0.25f * (nz - snareLp_);
            s = (snareHp_ * std::exp(-snare_.t / 0.12f) * 0.45f + std::sin(2 * 3.14159265f * 185 * snare_.t) * std::exp(-snare_.t / 0.07f) * 0.35f) * snare_.vel;
            snare_.t += dt;
        }
        if (hat_.t < 0.1f) {
            float nz = noise();
            float hp = nz - hatLp_; hatLp_ += 0.6f * (nz - hatLp_);
            h = hp * std::exp(-hat_.t / 0.025f) * 0.22f * hat_.vel;
            hat_.t += dt;
        }
        if (click_.t < 0.08f) {
            c = std::sin(2 * 3.14159265f * clickHz_ * click_.t) * std::exp(-click_.t / 0.018f) * 0.5f * click_.vel;
            click_.t += dt;
        }
        const float mid = k + s + c;
        l = mid + h * 0.7f;
        r = mid + h;
    }

    float fs_ = 48000;
    double samplePos_ = 0;
    int step_ = -1;
    Hit kick_, snare_, hat_, click_;
    float kickPhase_ = 0, clickHz_ = 1000, snareLp_ = 0, snareHp_ = 0, hatLp_ = 0;
    uint32_t seed_ = 22222;
};

}  // namespace af
