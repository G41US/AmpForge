// Recognises the chord playing in the backing track: chroma (12 pitch classes) from an FFT,
// matched against major and minor triad templates.
#pragma once
#include <atomic>
#include <cmath>
#include <complex>
#include <cstdint>
#include <vector>

namespace af {

class ChordDetector {
public:
    static constexpr int kN = 4096;      // FFT size at the decimated rate
    static constexpr int kDecimate = 4;  // 48 kHz -> 12 kHz: plenty for chord tones

    void init(float fs) { fs_ = fs / kDecimate; }

    // Capture thread: interleaved stereo at the engine rate.
    void push(const float* stereo, int frames) {
        for (int i = 0; i < frames; ++i) {
            acc_ += 0.5f * (stereo[2 * i] + stereo[2 * i + 1]);
            if (++accN_ == kDecimate) {
                uint32_t w = w_.load(std::memory_order_relaxed);
                ring_[w & (kRing - 1)] = acc_ / kDecimate;
                w_.store(w + 1, std::memory_order_release);
                acc_ = 0; accN_ = 0;
            }
        }
    }

    // UI thread. Returns -1 for no clear chord, 0..11 = C..B major, 12..23 = C..B minor.
    int detect() {
        const uint32_t w = w_.load(std::memory_order_acquire);
        if (w < uint32_t(kN)) return -1;
        std::vector<std::complex<float>> x(kN);
        double energy = 0;
        for (int i = 0; i < kN; ++i) {
            float v = ring_[(w - kN + i) & (kRing - 1)];
            energy += double(v) * v;
            float win = 0.5f - 0.5f * std::cos(2 * 3.14159265f * i / (kN - 1));
            x[i] = v * win;
        }
        if (energy / kN < 1e-6) return -1;  // silence
        fft(x);
        float chroma[12] = {};
        for (int b = 1; b < kN / 2; ++b) {
            float f = b * fs_ / kN;
            if (f < 65 || f > 2100) continue;
            int pc = (int(std::lround(12 * std::log2(f / 440.0f))) % 12 + 12 + 9) % 12;  // 0 = C
            chroma[pc] += std::abs(x[b]);
        }
        float total = 0;
        for (float c : chroma) total += c;
        if (total <= 0) return -1;
        int best = -1;
        float bestScore = 0, second = 0;
        for (int root = 0; root < 12; ++root) {
            for (int minor = 0; minor < 2; ++minor) {
                const int third = (root + (minor ? 3 : 4)) % 12, fifth = (root + 7) % 12;
                float s = (chroma[root] * 1.0f + chroma[third] * 0.9f + chroma[fifth] * 0.8f) / total;
                if (s > bestScore) { second = bestScore; bestScore = s; best = root + minor * 12; }
                else if (s > second) second = s;
            }
        }
        // Weak or ambiguous frames (drums, speech) report nothing rather than a wrong chord.
        return bestScore > 0.42f && bestScore - second > 0.015f ? best : -1;
    }

    // For tone matching: energy in bass/low-mid/mid/treble/presence bands (dB) and how noise-like
    // (distorted) the 1-5 kHz range is, 0 = pure tones, 1 = flat noise. Returns false on silence.
    bool profile(float bandsDb[5], float& flatness) {
        const uint32_t w = w_.load(std::memory_order_acquire);
        if (w < uint32_t(kN)) return false;
        std::vector<std::complex<float>> x(kN);
        double energy = 0;
        for (int i = 0; i < kN; ++i) {
            float v = ring_[(w - kN + i) & (kRing - 1)];
            energy += double(v) * v;
            x[i] = v * (0.5f - 0.5f * std::cos(2 * 3.14159265f * i / (kN - 1)));
        }
        if (energy / kN < 1e-6) return false;
        fft(x);
        static const float edges[6] = {80, 250, 800, 2000, 4000, 5900};
        double band[5] = {}, logSum = 0, linSum = 0;
        int flatN = 0;
        for (int b = 1; b < kN / 2; ++b) {
            float f = b * fs_ / kN, p = std::norm(x[b]);
            for (int k = 0; k < 5; ++k) if (f >= edges[k] && f < edges[k + 1]) band[k] += p;
            if (f >= 1000 && f <= 5000) { logSum += std::log(p + 1e-12); linSum += p; ++flatN; }
        }
        for (int k = 0; k < 5; ++k) bandsDb[k] = float(10 * std::log10(band[k] + 1e-12));
        flatness = flatN ? float(std::exp(logSum / flatN) / (linSum / flatN + 1e-12)) : 0;
        return true;
    }

    void clear() { w_.store(0); }

private:
    static constexpr uint32_t kRing = 16384;

    static void fft(std::vector<std::complex<float>>& a) {
        const int n = int(a.size());
        for (int i = 1, j = 0; i < n; ++i) {
            int bit = n >> 1;
            for (; j & bit; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) std::swap(a[i], a[j]);
        }
        for (int len = 2; len <= n; len <<= 1) {
            const float ang = -2 * 3.14159265f / len;
            const std::complex<float> wl(std::cos(ang), std::sin(ang));
            for (int i = 0; i < n; i += len) {
                std::complex<float> w(1);
                for (int k = 0; k < len / 2; ++k) {
                    auto u = a[i + k], v = a[i + k + len / 2] * w;
                    a[i + k] = u + v;
                    a[i + k + len / 2] = u - v;
                    w *= wl;
                }
            }
        }
    }

    float fs_ = 12000, acc_ = 0;
    int accN_ = 0;
    float ring_[kRing] = {};
    std::atomic<uint32_t> w_{0};
};

}  // namespace af
