// Lock-free capture ring for the tuner plus a YIN pitch detector that runs off the audio thread.
#pragma once
#include <atomic>
#include <cmath>
#include <cstdint>
#include <vector>

namespace af {

class TunerRing {
public:
    static constexpr uint32_t kSize = 16384;  // power of two
    inline void push(float x) {
        uint32_t w = write_.load(std::memory_order_relaxed);
        buf_[w & (kSize - 1)] = x;
        write_.store(w + 1, std::memory_order_release);
    }
    // Copies the newest n samples (oldest first).
    void latest(float* out, uint32_t n) const {
        uint32_t w = write_.load(std::memory_order_acquire);
        for (uint32_t i = 0; i < n; ++i) out[i] = buf_[(w - n + i) & (kSize - 1)];
    }

private:
    float buf_[kSize] = {};
    std::atomic<uint32_t> write_{0};
};

// Returns frequency in Hz, or 0 when no clear pitch. level gets the RMS of the window.
inline float detectPitch(const TunerRing& ring, float fs, float& level) {
    // Work at ~24 kHz: plenty for 40 Hz - 1.3 kHz and four times cheaper.
    const int dec = fs > 60000 ? 4 : 2;
    const float rate = fs / dec;
    const int win = 1024, maxTau = int(rate / 38), minTau = int(rate / 1400);
    const int need = (win + maxTau + 2) * dec;
    static thread_local std::vector<float> raw, x, d;
    raw.resize(need);
    ring.latest(raw.data(), need);
    const int n = need / dec;
    x.resize(n);
    double sumSq = 0;
    for (int i = 0; i < n; ++i) {
        float acc = 0;
        for (int k = 0; k < dec; ++k) acc += raw[i * dec + k];
        x[i] = acc / dec;
        sumSq += double(x[i]) * x[i];
    }
    level = float(std::sqrt(sumSq / n));
    if (level < 0.0015f) return 0;

    d.assign(maxTau + 2, 0.0f);
    for (int tau = 1; tau <= maxTau + 1; ++tau) {
        float s = 0;
        const float* a = x.data();
        const float* b = x.data() + tau;
        for (int i = 0; i < win; ++i) { float diff = a[i] - b[i]; s += diff * diff; }
        d[tau] = s;
    }
    // Cumulative mean normalised difference.
    float running = 0;
    d[0] = 1;
    for (int tau = 1; tau <= maxTau + 1; ++tau) {
        running += d[tau];
        d[tau] = running > 0 ? d[tau] * tau / running : 1;
    }
    int best = -1;
    for (int tau = minTau; tau <= maxTau; ++tau) {
        if (d[tau] < 0.15f) {
            while (tau + 1 <= maxTau && d[tau + 1] < d[tau]) ++tau;
            best = tau;
            break;
        }
    }
    if (best < 0) return 0;
    float a = d[best - 1], b = d[best], c = d[best + 1];
    float denom = a - 2 * b + c;
    float shift = std::fabs(denom) > 1e-9f ? 0.5f * (a - c) / denom : 0;
    return rate / (best + shift);
}

}  // namespace af
