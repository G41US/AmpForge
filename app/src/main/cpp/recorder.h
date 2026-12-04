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
    bool start(const std::string& path, int rate) {
        stop();
        file_ = fopen(path.c_str(), "wb");
        if (!file_) return false;
        rate_ = rate;
        ring_.assign(size_t(rate) * 2 * 4, 0.0f);  // 4 s of stereo headroom for slow storage
        w_.store(0); r_.store(0); frames_ = 0; dropped_.store(0);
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

private:
    void loop() {
        std::vector<int16_t> buf;
        for (;;) {
            const bool running = on_.load(std::memory_order_acquire);
            const uint64_t w = w_.load(std::memory_order_acquire), r = r_.load(std::memory_order_relaxed), cap = ring_.size();
            if (w > r) {
                buf.resize(size_t(w - r));
                for (uint64_t i = r; i < w; ++i) {
                    float v = std::clamp(ring_[i % cap], -1.0f, 1.0f);
                    buf[size_t(i - r)] = int16_t(v * 32767.0f);
                }
                fwrite(buf.data(), sizeof(int16_t), buf.size(), file_);
                frames_ += uint32_t((w - r) / 2);
                r_.store(w, std::memory_order_release);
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
    std::vector<float> ring_;
    std::atomic<uint64_t> w_{0}, r_{0};
    std::atomic<int> dropped_{0};
    std::atomic<bool> on_{false};
    std::thread writer_;
};

}  // namespace af
