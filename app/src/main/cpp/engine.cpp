// Oboe full-duplex engine + JNI bridge.
#include <android/log.h>
#include <jni.h>
#include <oboe/Oboe.h>
#include <oboe/OboeExtensions.h>

#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "chain.h"
#include "recorder.h"
#include "chords.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "AmpForge", __VA_ARGS__)

namespace {

using namespace oboe;

class Engine : public FullDuplexStream, public AudioStreamErrorCallback {
public:
    af::Chain chain;
    af::Recorder recorder;
    af::ChordDetector chords;

    std::string open(int inputId, int outputId, bool lowLatency) {
        std::lock_guard<std::mutex> lock(mutex_);
        closeStreams();
        lowLatency_ = lowLatency;

        AudioStreamBuilder out;
        out.setDirection(Direction::Output)
            ->setPerformanceMode(PerformanceMode::LowLatency)
            ->setSharingMode(SharingMode::Exclusive)
            ->setFormat(AudioFormat::Float)
            ->setChannelCount(2)
            ->setSampleRate(48000)
            ->setSampleRateConversionQuality(SampleRateConversionQuality::Medium)
            ->setUsage(Usage::Game)
            ->setContentType(ContentType::Music)
            ->setDeviceId(outputId)
            ->setFormatConversionAllowed(true)
            ->setChannelConversionAllowed(true)
            ->setDataCallback(this)
            ->setErrorCallback(this);
        Result r = out.openStream(output_);
        if (r != Result::OK) return std::string("Couldn't open the output: ") + convertToText(r);

        AudioStreamBuilder in;
        in.setDirection(Direction::Input)
            ->setPerformanceMode(PerformanceMode::LowLatency)
            ->setSharingMode(SharingMode::Exclusive)
            ->setFormat(AudioFormat::Float)
            ->setChannelCount(1)
            ->setSampleRate(output_->getSampleRate())
            ->setSampleRateConversionQuality(SampleRateConversionQuality::Medium)
            ->setInputPreset(InputPreset::VoicePerformance)
            ->setDeviceId(inputId)
            ->setFormatConversionAllowed(true)
            ->setChannelConversionAllowed(true)
            ->setBufferCapacityInFrames(output_->getBufferCapacityInFrames() * 2);
        r = in.openStream(input_);
        if (r != Result::OK) {
            closeStreams();
            return std::string("Couldn't open the input: ") + convertToText(r);
        }

        const int burst = output_->getFramesPerBurst();
        output_->setBufferSizeInFrames(burst * (lowLatency ? 2 : 4));
        chain.init(float(output_->getSampleRate()), 2048);
        scratchIn_.assign(8192, 0.0f);

        setSharedInputStream(input_);
        setSharedOutputStream(output_);
        r = FullDuplexStream::start();
        if (r != Result::OK) {
            closeStreams();
            return std::string("Couldn't start audio: ") + convertToText(r);
        }
        running_ = true;
        disconnected_ = false;
        LOGI("started %d Hz burst %d in=%d out=%d mmap=%d/%d", output_->getSampleRate(), burst,
             input_->getDeviceId(), output_->getDeviceId(), int(input_->usesAAudio()), int(output_->usesAAudio()));
        return "";
    }

    void close() {
        std::lock_guard<std::mutex> lock(mutex_);
        closeStreams();
    }

    DataCallbackResult onBothStreamsReady(const void* inData, int numIn, void* outData, int numOut) override {
        auto t0 = std::chrono::steady_clock::now();
        const float* in = static_cast<const float*>(inData);
        float* out = static_cast<float*>(outData);
        if (numOut > int(scratchIn_.size())) numOut = int(scratchIn_.size());
        const int copy = std::min(numIn, numOut);
        for (int i = 0; i < copy; ++i) scratchIn_[i] = in[i];
        for (int i = copy; i < numOut; ++i) scratchIn_[i] = 0;
        chain.process(scratchIn_.data(), out, numOut);
        recorder.push(out, numOut);
        float used = std::chrono::duration<float>(std::chrono::steady_clock::now() - t0).count();
        float budget = numOut / chain.sampleRate();
        float l = used / budget;
        load_.store(std::max(l, load_.load(std::memory_order_relaxed) * 0.97f), std::memory_order_relaxed);
        return DataCallbackResult::Continue;
    }

    void onErrorAfterClose(AudioStream*, Result error) override {
        LOGI("stream closed: %s", convertToText(error));
        running_ = false;
        disconnected_ = true;  // UI restarts us, usually after a device was unplugged
    }

    float latencyMs() {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!output_ || !input_) return 0;
        auto o = output_->calculateLatencyMillis();
        auto i = input_->calculateLatencyMillis();
        double total = (o ? o.value() : 0) + (i ? i.value() : 0);
        if (total <= 0) total = 2.0 * output_->getBufferSizeInFrames() * 1000.0 / output_->getSampleRate();
        return float(total);
    }

    std::string describe() {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!output_ || !input_) return "";
        char buf[160];
        snprintf(buf, sizeof buf, "%d Hz · %d-frame buffer · %s", output_->getSampleRate(),
                 output_->getBufferSizeInFrames(), OboeExtensions::isMMapUsed(output_.get()) ? "fast path" : "standard path");
        return buf;
    }

    bool running() const { return running_; }
    bool takeDisconnected() { return disconnected_.exchange(false); }
    float load() const { return load_.load(std::memory_order_relaxed); }

private:
    void closeStreams() {
        if (input_ || output_) FullDuplexStream::stop();
        if (output_) { output_->close(); output_.reset(); }
        if (input_) { input_->close(); input_.reset(); }
        running_ = false;
    }

    std::mutex mutex_;
    std::shared_ptr<AudioStream> input_, output_;
    std::vector<float> scratchIn_;
    std::atomic<bool> running_{false}, disconnected_{false};
    std::atomic<float> load_{0};
    bool lowLatency_ = true;
};

Engine& engine() {
    static Engine* e = new Engine();
    return *e;
}

std::string str(JNIEnv* env, jstring s) {
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string r(c);
    env->ReleaseStringUTFChars(s, c);
    return r;
}

// Minimal WAV reader for cab IRs: PCM 16/24/32 and float, any channel count (first channel used).
std::string readWav(const std::string& path, float targetRate, std::vector<float>& out) {
    FILE* f = fopen(path.c_str(), "rb");
    if (!f) return "Couldn't open the file.";
    std::vector<uint8_t> d;
    uint8_t chunk[65536];
    size_t n;
    while ((n = fread(chunk, 1, sizeof chunk, f)) > 0 && d.size() < 16 * 1024 * 1024) d.insert(d.end(), chunk, chunk + n);
    fclose(f);
    auto u16 = [&](size_t o) { return uint32_t(d[o] | d[o + 1] << 8); };
    auto u32 = [&](size_t o) { return uint32_t(d[o] | d[o + 1] << 8 | d[o + 2] << 16 | uint32_t(d[o + 3]) << 24); };
    if (d.size() < 44 || memcmp(d.data(), "RIFF", 4) || memcmp(d.data() + 8, "WAVE", 4)) return "That isn't a WAV file.";
    uint32_t fmt = 0, ch = 0, rate = 0, bits = 0;
    size_t dataOff = 0, dataLen = 0;
    for (size_t o = 12; o + 8 <= d.size();) {
        uint32_t len = u32(o + 4);
        if (!memcmp(d.data() + o, "fmt ", 4) && o + 24 <= d.size()) {
            fmt = u16(o + 8); ch = u16(o + 10); rate = u32(o + 12); bits = u16(o + 22);
            if (fmt == 0xFFFE && o + 34 <= d.size()) fmt = u16(o + 32);
        } else if (!memcmp(d.data() + o, "data", 4)) {
            dataOff = o + 8; dataLen = std::min<size_t>(len, d.size() - dataOff);
        }
        o += 8 + len + (len & 1);
    }
    if (!dataOff || !ch || !rate || !(fmt == 1 || fmt == 3)) return "Unsupported WAV format.";
    const uint32_t bps = bits / 8, frame = bps * ch;
    const size_t frames = dataLen / frame;
    std::vector<float> src(frames);
    for (size_t i = 0; i < frames; ++i) {
        const uint8_t* p = d.data() + dataOff + i * frame;
        float v = 0;
        if (fmt == 3 && bits == 32) memcpy(&v, p, 4);
        else if (bits == 16) v = int16_t(p[0] | p[1] << 8) / 32768.0f;
        else if (bits == 24) v = (int32_t(uint32_t(p[0]) << 8 | uint32_t(p[1]) << 16 | uint32_t(p[2]) << 24) >> 8) / 8388608.0f;
        else if (bits == 32) v = int32_t(u32(dataOff + i * frame)) / 2147483648.0f;
        src[i] = v;
    }
    // Linear resample to the engine rate, then trim and normalise.
    const double step = double(rate) / targetRate;
    const size_t outLen = std::min<size_t>(size_t(frames / step), af::Convolver::kMaxLen);
    out.resize(outLen);
    for (size_t i = 0; i < outLen; ++i) {
        double pos = i * step;
        size_t i0 = size_t(pos);
        float fr = float(pos - i0);
        float a = src[std::min(i0, frames - 1)], b = src[std::min(i0 + 1, frames - 1)];
        out[i] = a + fr * (b - a);
    }
    if (out.empty()) return "The IR file is empty.";
    const size_t fade = out.size() / 8;
    for (size_t i = 0; i < fade; ++i) out[out.size() - 1 - i] *= float(i) / fade;
    double energy = 0;
    for (float v : out) energy += double(v) * v;
    if (energy < 1e-12) return "The IR file is silent.";
    const float g = float(0.5 / std::sqrt(energy));
    for (float& v : out) v *= g * 4;
    return "";
}

}  // namespace

extern "C" {

JNIEXPORT jstring JNICALL Java_com_g41us_ampforge_Native_nStart(JNIEnv* env, jclass, jint in, jint out, jboolean low) {
    return env->NewStringUTF(engine().open(in, out, low).c_str());
}
JNIEXPORT void JNICALL Java_com_g41us_ampforge_Native_nStop(JNIEnv*, jclass) { engine().close(); }
JNIEXPORT jboolean JNICALL Java_com_g41us_ampforge_Native_nIsRunning(JNIEnv*, jclass) { return engine().running(); }
JNIEXPORT jboolean JNICALL Java_com_g41us_ampforge_Native_nTakeDisconnected(JNIEnv*, jclass) { return engine().takeDisconnected(); }
JNIEXPORT void JNICALL Java_com_g41us_ampforge_Native_nSetParam(JNIEnv*, jclass, jint id, jfloat v) { engine().chain.setParam(id, v); }

JNIEXPORT jstring JNICALL Java_com_g41us_ampforge_Native_nLoadNam(JNIEnv* env, jclass, jstring path) {
    std::string note;
    std::string err = engine().chain.loadNam(str(env, path), note);
    return env->NewStringUTF((err.empty() ? note : "!" + err).c_str());
}
JNIEXPORT void JNICALL Java_com_g41us_ampforge_Native_nUnloadNam(JNIEnv*, jclass) { engine().chain.unloadNam(); }

JNIEXPORT jstring JNICALL Java_com_g41us_ampforge_Native_nLoadIr(JNIEnv* env, jclass, jstring path) {
    std::vector<float> ir;
    std::string err = readWav(str(env, path), engine().chain.sampleRate(), ir);
    if (err.empty()) engine().chain.setCustomIr(std::move(ir));
    return env->NewStringUTF(err.c_str());
}

// [hz, level, inPeak, outPeak, cpuLoad, latencyMs]
JNIEXPORT void JNICALL Java_com_g41us_ampforge_Native_nPoll(JNIEnv* env, jclass, jfloatArray outArr, jboolean wantPitch) {
    Engine& e = engine();
    e.chain.collectGarbage();
    float level = 0, hz = 0;
    if (wantPitch && e.running()) hz = af::detectPitch(e.chain.tuner(), e.chain.sampleRate(), level);
    float v[6] = {hz, level, e.chain.inPeak.load(), e.chain.outPeak.load(), e.load(), e.running() ? e.latencyMs() : 0};
    env->SetFloatArrayRegion(outArr, 0, 6, v);
}

JNIEXPORT void JNICALL Java_com_g41us_ampforge_Native_nLooper(JNIEnv*, jclass, jint cmd) {
    Engine& e = engine();
    e.chain.looper.allocate(e.chain.sampleRate(), 60);
    e.chain.looper.command(cmd);
}

// [state, position 0..1, length seconds, canUndo]
JNIEXPORT void JNICALL Java_com_g41us_ampforge_Native_nLooperPoll(JNIEnv* env, jclass, jfloatArray outArr) {
    af::Looper& l = engine().chain.looper;
    float v[4] = {float(l.stateOut_.load()), l.position_.load(), l.length_.load() / engine().chain.sampleRate(), l.undoOut_.load() ? 1.0f : 0.0f};
    env->SetFloatArrayRegion(outArr, 0, 4, v);
}

JNIEXPORT void JNICALL Java_com_g41us_ampforge_Native_nLearnNoise(JNIEnv*, jclass) { engine().chain.learnNoise(); }
// Returns 1 while measuring, otherwise the noise floor in dB.
JNIEXPORT jfloat JNICALL Java_com_g41us_ampforge_Native_nLearnedNoise(JNIEnv*, jclass) {
    return engine().chain.learning() ? 1.0f : engine().chain.learnedDb();
}

JNIEXPORT jboolean JNICALL Java_com_g41us_ampforge_Native_nRecStart(JNIEnv* env, jclass, jstring path, jboolean backing) {
    Engine& e = engine();
    const int delay = int(e.latencyMs() * e.chain.sampleRate() / 1000.0f);
    return e.recorder.start(str(env, path), int(e.chain.sampleRate()), backing, delay);
}
JNIEXPORT void JNICALL Java_com_g41us_ampforge_Native_nRecPushBacking(JNIEnv* env, jclass, jfloatArray data, jint frames) {
    jfloat* p = env->GetFloatArrayElements(data, nullptr);
    engine().recorder.pushBacking(p, frames);
    env->ReleaseFloatArrayElements(data, p, JNI_ABORT);
}
JNIEXPORT jfloat JNICALL Java_com_g41us_ampforge_Native_nRecStop(JNIEnv*, jclass) { return engine().recorder.stop(); }
JNIEXPORT jfloat JNICALL Java_com_g41us_ampforge_Native_nRecSeconds(JNIEnv*, jclass) { return engine().recorder.seconds(); }

JNIEXPORT void JNICALL Java_com_g41us_ampforge_Native_nChordPush(JNIEnv* env, jclass, jfloatArray data, jint frames) {
    jfloat* p = env->GetFloatArrayElements(data, nullptr);
    engine().chords.push(p, frames);
    env->ReleaseFloatArrayElements(data, p, JNI_ABORT);
}
JNIEXPORT jint JNICALL Java_com_g41us_ampforge_Native_nChord(JNIEnv*, jclass) { return engine().chords.detect(); }
// Fills [bass, lowMid, mid, treble, presence (dB), flatness]; returns false on silence.
JNIEXPORT jboolean JNICALL Java_com_g41us_ampforge_Native_nToneProfile(JNIEnv* env, jclass, jfloatArray out) {
    float v[6];
    if (!engine().chords.profile(v, v[5])) return false;
    env->SetFloatArrayRegion(out, 0, 6, v);
    return true;
}
JNIEXPORT jint JNICALL Java_com_g41us_ampforge_Native_nDrumBeat(JNIEnv*, jclass) { return engine().chain.drums.beat_.load(); }

JNIEXPORT jstring JNICALL Java_com_g41us_ampforge_Native_nDescribe(JNIEnv* env, jclass) {
    return env->NewStringUTF(engine().describe().c_str());
}

}  // extern "C"
