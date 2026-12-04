// Records the final stereo output to a 16-bit WAV. The audio thread only copies into a ring;
// a writer thread does the file I/O.
#pragma once
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <string>
#include <thread>
#include <vector>

namespace af {

class Recorder {
public:
    ~Recorder() { stop(); }

    // Control thread only.
    // withBacking: wait for pushBacking() audio and mix it in. delayFrames shifts the backing
    // later to cover output+input latency, since you play to what you hear, not what was captured.
    bool start(const std::string& path, int rate, bool withBacking = false, int delayFrames = 0) {
        stop();
        file_ = fopen(path.c_str(), "wb");
        if (!file_) return false;
        rate_ = rate;
        ring_.assign(size_t(rate) * 2 * 4, 0.0f);  // 4 s of stereo headroom for slow storage
        bring_.assign(size_t(rate) * 2 * 4, 0.0f);
        w_.store(0); r_.store(0); bw_.store(0); br_.store(0); frames_ = 0; dropped_.store(0);
        backingOn_ = withBacking; delay_ = delayFrames; backingStart_.store(-1);
        writeHeader();
        on_.store(true, std::memory_order_release);
        writer_ = std::thread([this] { loop(); });
        return true;
    }

    // Returns the recorded length in seconds (0 if nothing was recording).
    float stop() {
        if (!writer_.joinable()) return 0;
        on_.store(false, std::memory_order_release);
        writer_.join();
        writeHeader();  // now with the real sizes
        fclose(file_);
        file_ = nullptr;
        return float(frames_) / rate_;
    }

    float seconds() const { return on_.load() ? float(w_.load() / 2) / rate_ : 0; }

    // Audio thread: never blocks; drops samples if the writer falls 4 s behind.
    void push(const float* stereo, int frames) {
        if (!on_.load(std::memory_order_acquire)) return;
        const uint64_t cap = ring_.size(), n = uint64_t(frames) * 2;
        uint64_t w = w_.load(std::memory_order_relaxed);
        if (w + n - r_.load(std::memory_order_acquire) > cap) { dropped_.fetch_add(frames); return; }
        for (uint64_t i = 0; i < n; ++i) ring_[(w + i) % cap] = stereo[i];
        w_.store(w + n, std::memory_order_release);
    }

    // Capture thread: backing-track audio (interleaved stereo float).
    void pushBacking(const float* stereo, int frames) {
        if (!on_.load(std::memory_order_acquire) || !backingOn_) return;
        if (backingStart_.load() < 0) backingStart_.store(int64_t(w_.load() / 2) + delay_);
        const uint64_t cap = bring_.size(), n = uint64_t(frames) * 2;
        uint64_t w = bw_.load(std::memory_order_relaxed);
        if (w + n - br_.load(std::memory_order_acquire) > cap) return;
        for (uint64_t i = 0; i < n; ++i) bring_[(w + i) % cap] = stereo[i];
        bw_.store(w + n, std::memory_order_release);
    }

private:
    // How many of the available guitar frames can be written now without outrunning the backing.
    uint64_t writable(uint64_t g0, uint64_t avail, bool running) const {
        if (!backingOn_ || !running) return avail;
        const int64_t start = backingStart_.load();
        const uint64_t slack = uint64_t(rate_) / 2;  // give up waiting after 0.5 s (backing paused or stopped)
        if (start < 0) return avail > slack ? avail : 0;
        const int64_t until = start + int64_t(bw_.load(std::memory_order_acquire) / 2);
        uint64_t n = until > int64_t(g0) ? std::min<uint64_t>(avail, uint64_t(until - int64_t(g0))) : 0;
        return avail - n > slack ? avail : n;
    }

    void loop() {
        std::vector<int16_t> buf;
        for (;;) {
            const bool running = on_.load(std::memory_order_acquire);
            const uint64_t r = r_.load(std::memory_order_relaxed), cap = ring_.size();
            const uint64_t g0 = r / 2, n = writable(g0, (w_.load(std::memory_order_acquire) - r) / 2, running);
            if (n > 0) {
                const int64_t start = backingStart_.load();
                const uint64_t bcap = bring_.size(), bw = bw_.load(std::memory_order_acquire);
                uint64_t br = br_.load(std::memory_order_relaxed);
                buf.resize(size_t(n * 2));
                for (uint64_t f = 0; f < n; ++f) {
                    float l = ring_[(r + 2 * f) % cap], rr = ring_[(r + 2 * f + 1) % cap];
                    if (start >= 0) {
                        const int64_t bi = int64_t(g0 + f) - start;  // backing frame for this guitar frame
                        if (bi >= 0 && uint64_t(bi) * 2 >= br && uint64_t(bi) * 2 + 1 < bw) {
                            l += bring_[(uint64_t(bi) * 2) % bcap];
                            rr += bring_[(uint64_t(bi) * 2 + 1) % bcap];
                            br = uint64_t(bi) * 2 + 2;
                        }
                    }
                    buf[size_t(2 * f)] = int16_t(std::clamp(l, -1.0f, 1.0f) * 32767.0f);
                    buf[size_t(2 * f + 1)] = int16_t(std::clamp(rr, -1.0f, 1.0f) * 32767.0f);
                }
                br_.store(br, std::memory_order_release);
                fwrite(buf.data(), sizeof(int16_t), buf.size(), file_);
                frames_ += uint32_t(n);
                r_.store(r + n * 2, std::memory_order_release);
            } else if (!running) {
                break;
            }
            if (running) std::this_thread::sleep_for(std::chrono::milliseconds(20));
        }
    }

    void writeHeader() {
        auto u32 = [this](uint32_t v) { fwrite(&v, 4, 1, file_); };
        auto u16 = [this](uint16_t v) { fwrite(&v, 2, 1, file_); };
        const uint32_t data = frames_ * 4;
        fseek(file_, 0, SEEK_SET);
        fwrite("RIFF", 1, 4, file_); u32(36 + data); fwrite("WAVEfmt ", 1, 8, file_);
        u32(16); u16(1); u16(2); u32(uint32_t(rate_)); u32(uint32_t(rate_) * 4); u16(4); u16(16);
        fwrite("data", 1, 4, file_); u32(data);
        fseek(file_, 0, SEEK_END);
    }

    FILE* file_ = nullptr;
    int rate_ = 48000;
    uint32_t frames_ = 0;
    std::vector<float> ring_, bring_;
    std::atomic<uint64_t> w_{0}, r_{0}, bw_{0}, br_{0};
    std::atomic<int64_t> backingStart_{-1};
    bool backingOn_ = false;
    int delay_ = 0;
    std::atomic<int> dropped_{0};
    std::atomic<bool> on_{false};
    std::thread writer_;
};

}  // namespace af
