#include <jni.h>
#include <android/log.h>
#include <unistd.h>
#include <errno.h>
#include <fcntl.h>
#include <sys/ioctl.h>
#include <sys/resource.h>

#include "raop_loop.h"
#include "raop_sender.h"
#include "ring_buffer.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#define LOG_TAG "HyperAirPlayJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr int STATE_IDLE = 0;
constexpr int STATE_CONNECTING = 1;
constexpr int STATE_STREAMING = 2;
constexpr int STATE_ERROR = 3;

JavaVM* g_vm = nullptr;

class JniAttachment {
public:
    JniAttachment() {
        if (!g_vm) return;
        const jint r = g_vm->GetEnv(reinterpret_cast<void**>(&env_), JNI_VERSION_1_6);
        if (r == JNI_EDETACHED) {
            if (g_vm->AttachCurrentThread(&env_, nullptr) == JNI_OK) {
                attached_ = true;
            }
        }
    }
    ~JniAttachment() {
        if (attached_ && g_vm) {
            g_vm->DetachCurrentThread();
        }
    }
    JNIEnv* env() const { return env_; }
private:
    JNIEnv* env_ = nullptr;
    bool attached_ = false;
};

struct SessionContext {
    std::mutex lifecycleMu;
    std::atomic<bool> stopRequested{false};
    std::atomic<bool> isStreaming{false};
    std::atomic<int> pendingVolumePct{-1};
    std::atomic<bool> producerFlushRequested{false};
    std::atomic<int> loopFlushMode{0}; // 0=none, 1=local drain, 2=local drain + RTSP FLUSH
    std::atomic<int> latestPipeBytes{0};
    std::atomic<int> pipeFd{-1};
    std::mutex loopPtrMu;
    fxchain::RaopLoop* loopPtr = nullptr;
    std::thread loopThread;
    std::thread producerThread;

    jobject callbackObj = nullptr;
    jmethodID onStateMethod = nullptr;
    jmethodID onLogMethod = nullptr;
    jmethodID onTelemetryMethod = nullptr;

    void wakeLoop() {
        std::lock_guard<std::mutex> lk(loopPtrMu);
        if (loopPtr) {
            loopPtr->wake();
        }
    }

    void emitState(int state, const std::string& mode, int latencyMs, int errCode, const std::string& msg) {
        if (!callbackObj || !onStateMethod) return;
        JniAttachment att;
        JNIEnv* env = att.env();
        if (!env) return;
        jstring jMode = env->NewStringUTF(mode.c_str());
        jstring jMsg = env->NewStringUTF(msg.c_str());
        env->CallVoidMethod(callbackObj, onStateMethod, state, jMode, latencyMs, errCode, jMsg);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        env->DeleteLocalRef(jMode);
        env->DeleteLocalRef(jMsg);
    }

    void emitTelemetry(int protocolLatencyMs, int localPipeLatencyMs, int feedbackRttMs, int retransmitCount) {
        if (!callbackObj || !onTelemetryMethod) return;
        JniAttachment att;
        JNIEnv* env = att.env();
        if (!env) return;
        env->CallVoidMethod(callbackObj, onTelemetryMethod,
                            protocolLatencyMs, localPipeLatencyMs, feedbackRttMs, retransmitCount);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
    }

    void emitLog(const std::string& line) {
        if (!callbackObj || !onLogMethod) return;
        JniAttachment att;
        JNIEnv* env = att.env();
        if (!env) return;
        // Sanitize to valid ASCII/UTF-8 so CheckJNI NewStringUTF never aborts on raw plist bytes.
        std::string safe;
        safe.reserve(line.size());
        for (unsigned char c : line) {
            if (c >= 0x20 && c < 0x7F) {
                safe.push_back(static_cast<char>(c));
            } else if (c == '\t' || c == '\n') {
                safe.push_back(' ');
            } else {
                safe.push_back('?');
            }
        }
        jstring jLine = env->NewStringUTF(safe.c_str());
        env->CallVoidMethod(callbackObj, onLogMethod, jLine);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        env->DeleteLocalRef(jLine);
    }
};

std::mutex g_ctxMu;
std::shared_ptr<SessionContext> g_session;

void stopSessionLocked(std::shared_ptr<SessionContext>& ctx) {
    if (!ctx) return;
    ctx->stopRequested.store(true);
    ctx->isStreaming.store(false);
    ctx->wakeLoop();
    int fd = ctx->pipeFd.exchange(-1);
    if (fd >= 0) {
        ::close(fd);
    }
    if (ctx->producerThread.joinable()) {
        ctx->producerThread.join();
    }
    if (ctx->loopThread.joinable()) {
        ctx->loopThread.join();
    }
    if (ctx->callbackObj) {
        JniAttachment att;
        if (JNIEnv* env = att.env()) {
            env->DeleteGlobalRef(ctx->callbackObj);
        }
        ctx->callbackObj = nullptr;
    }
    ctx.reset();
}

std::string jstringToStd(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string out(c ? c : "");
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

} // namespace

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* /* reserved */) {
    g_vm = vm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_hyperairplay_engine_AirPlayNativeEngine_nativeGetVersion(JNIEnv* env, jobject /* thiz */) {
    return env->NewStringUTF("hyperairplay-0.1.0-ap2-realtime");
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_hyperairplay_engine_AirPlayNativeEngine_nativeStartSession(
    JNIEnv* env,
    jobject thiz,
    jstring jHost,
    jint port,
    jstring jName,
    jstring jDeviceId,
    jint pcmFd,
    jboolean preferRealtime,
    jint targetLatencyMs,
    jint initialVolumePct
) {
    const std::string host = jstringToStd(env, jHost);
    const std::string name = jstringToStd(env, jName);
    const std::string deviceId = jstringToStd(env, jDeviceId);

    std::shared_ptr<SessionContext> oldCtx;
    {
        std::lock_guard<std::mutex> lk(g_ctxMu);
        oldCtx = g_session;
        g_session.reset();
    }
    stopSessionLocked(oldCtx);

    auto ctx = std::make_shared<SessionContext>();
    ctx->callbackObj = env->NewGlobalRef(thiz);
    jclass cls = env->GetObjectClass(thiz);
    ctx->onStateMethod = env->GetMethodID(
        cls, "onNativeStateChanged", "(ILjava/lang/String;IILjava/lang/String;)V");
    ctx->onLogMethod = env->GetMethodID(cls, "onNativeLog", "(Ljava/lang/String;)V");
    ctx->onTelemetryMethod = env->GetMethodID(cls, "onNativeTelemetry", "(IIII)V");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        ctx->onTelemetryMethod = nullptr;
    }
    env->DeleteLocalRef(cls);

    // Duplicate fd so Java side can close its ParcelFileDescriptor cleanly without racing native read().
    int ownedFd = -1;
    if (pcmFd >= 0) {
        ownedFd = ::dup(pcmFd);
        if (ownedFd < 0) {
            LOGE("dup(pcmFd=%d) failed: errno=%d", pcmFd, errno);
            stopSessionLocked(ctx);
            return JNI_FALSE;
        }
#ifdef F_SETPIPE_SZ
        const long pageSize = ::sysconf(_SC_PAGESIZE);
        const int targetPipeSz = static_cast<int>(std::max<long>(8192L, pageSize > 0 ? pageSize : 4096L));
        if (::fcntl(ownedFd, F_SETPIPE_SZ, targetPipeSz) < 0) {
            LOGW("F_SETPIPE_SZ(%d) failed: errno=%d (non-fatal)", targetPipeSz, errno);
        } else {
            LOGI("PCM pipe buffer sized to %d bytes", targetPipeSz);
        }
#endif
    }
    ctx->pipeFd.store(ownedFd);

    const uint32_t clampedLatencyMs = static_cast<uint32_t>(
        targetLatencyMs < 150 ? 150 : (targetLatencyMs > 2000 ? 2000 : targetLatencyMs));
    const uint32_t latencyFrames = (clampedLatencyMs * 44100u) / 1000u;

    {
        std::lock_guard<std::mutex> lk(g_ctxMu);
        g_session = ctx;
    }

    auto ring = std::make_shared<fxchain::RingBuffer<int16_t>>(1u << 14); // 16384 int16 = 8192 stereo frames (~185ms)

    // Producer thread: reads 352-frame (1408-byte) PCM chunks from pipe, or generates 440Hz test tone if fd < 0.
    ctx->producerThread = std::thread([ctx, ring, ownedFd]() {
        if (::setpriority(PRIO_PROCESS, 0, -16) != 0) {
            LOGW("producerThread setpriority(-16) failed: errno=%d", errno);
        }
        constexpr size_t kChunkFrames = 352;
        constexpr size_t kChunkSamples = kChunkFrames * 2;
        constexpr size_t kChunkBytes = kChunkSamples * sizeof(int16_t);
        std::vector<int16_t> samples(kChunkSamples);

        if (ownedFd < 0) {
            // Built-in 440Hz stereo test tone paced to ~8ms per chunk
            double phase = 0.0;
            const double step = 2.0 * 3.14159265358979323846 * 440.0 / 44100.0;
            while (!ctx->stopRequested.load()) {
                if (!ctx->isStreaming.load(std::memory_order_acquire)) {
                    std::this_thread::sleep_for(std::chrono::milliseconds(4));
                    continue;
                }
                for (size_t i = 0; i < kChunkFrames; ++i) {
                    const auto v = static_cast<int16_t>(8000.0 * std::sin(phase));
                    phase += step;
                    if (phase > 6.28318530717958647692) phase -= 6.28318530717958647692;
                    samples[i * 2] = v;
                    samples[i * 2 + 1] = v;
                }
                while (!ctx->stopRequested.load() && ring->availableWrite() < kChunkSamples) {
                    std::this_thread::sleep_for(std::chrono::milliseconds(2));
                }
                if (!ctx->stopRequested.load()) {
                    ring->tryPush(std::span<const int16_t>(samples.data(), kChunkSamples));
                }
            }
            return;
        }

        // Live PCM pipe reader: discard chunks during AP2 handshake so ring never pre-fills;
        // consumer (loopThread) enforces SPSC-safe 4-chunk cap and oldest-trim once streaming.
        std::vector<uint8_t> raw(kChunkBytes);
        uint64_t chunksRead = 0;
        uint64_t chunksDropped = 0;
        uint64_t chunksFlushed = 0;
        int32_t peakAbs = 0;
        auto lastStat = std::chrono::steady_clock::now();

        auto readExactChunk = [&](std::vector<uint8_t>& dst) -> bool {
            size_t got = 0;
            while (got < kChunkBytes && !ctx->stopRequested.load()) {
                const ssize_t n = ::read(ownedFd, dst.data() + got, kChunkBytes - got);
                if (n > 0) {
                    got += static_cast<size_t>(n);
                } else if (n == 0) {
                    LOGI("PCM pipe EOF reached");
                    ctx->stopRequested.store(true);
                    return false;
                } else if (errno == EINTR) {
                    continue;
                } else {
                    if (!ctx->stopRequested.load()) {
                        LOGW("PCM pipe read error errno=%d", errno);
                    }
                    ctx->stopRequested.store(true);
                    return false;
                }
            }
            return got == kChunkBytes && !ctx->stopRequested.load();
        };

        auto drainPipeWholeChunks = [&]() {
            int avail = 0;
            if (::ioctl(ownedFd, FIONREAD, &avail) != 0 || avail < int(kChunkBytes)) return;
            const int toDrain = std::min(avail / int(kChunkBytes), 16);
            for (int i = 0; i < toDrain && !ctx->stopRequested.load(); ++i) {
                if (!readExactChunk(raw)) break;
                ++chunksFlushed;
            }
        };

        while (!ctx->stopRequested.load()) {
            if (ctx->producerFlushRequested.exchange(false, std::memory_order_acq_rel)) {
                drainPipeWholeChunks();
                if (ctx->stopRequested.load()) break;
            }
            if (!readExactChunk(raw)) break;

            int availAfter = 0;
            if (::ioctl(ownedFd, FIONREAD, &availAfter) == 0 && availAfter >= 0) {
                ctx->latestPipeBytes.store(availAfter, std::memory_order_relaxed);
            }

            // Discard pre-handshake PCM so ring starts empty when RECORD+FLUSH completes.
            if (!ctx->isStreaming.load(std::memory_order_acquire)) {
                continue;
            }

            // If flush arrived while blocked in read(), discard this chunk + any queued whole chunks.
            if (ctx->producerFlushRequested.exchange(false, std::memory_order_acq_rel)) {
                ++chunksFlushed;
                drainPipeWholeChunks();
                continue;
            }

            std::memcpy(samples.data(), raw.data(), kChunkBytes);
            ++chunksRead;
            for (size_t i = 0; i < kChunkSamples; i += 8) {
                const int32_t a = std::abs(static_cast<int32_t>(samples[i]));
                if (a > peakAbs) peakAbs = a;
            }
            if (!ring->tryPush(std::span<const int16_t>(samples.data(), kChunkSamples))) {
                ++chunksDropped;
            }

            const auto now = std::chrono::steady_clock::now();
            if (now - lastStat >= std::chrono::seconds(10)) {
                char buf[192];
                std::snprintf(buf, sizeof(buf),
                              "[JNI] PCM pipe stats: chunks=%llu dropped=%llu flushed=%llu peak=%d ringAvail=%zu pipeBytes=%d",
                              static_cast<unsigned long long>(chunksRead),
                              static_cast<unsigned long long>(chunksDropped),
                              static_cast<unsigned long long>(chunksFlushed),
                              peakAbs,
                              ring->availableRead(),
                              ctx->latestPipeBytes.load(std::memory_order_relaxed));
                LOGI("%s", buf);
                ctx->emitLog(buf);
                peakAbs = 0;
                lastStat = now;
            }
        }
    });

    // Main AirPlay 2 RaopLoop thread
    ctx->loopThread = std::thread([ctx, ring, ownedFd, host, port, name, deviceId, preferRealtime, latencyFrames, initialVolumePct]() {
        if (::setpriority(PRIO_PROCESS, 0, -16) != 0) {
            LOGW("loopThread setpriority(-16) failed: errno=%d", errno);
        }
        const std::string modeStr = preferRealtime ? "REALTIME_96" : "BUFFERED_103";
        ctx->emitState(STATE_CONNECTING, modeStr, static_cast<int>((latencyFrames * 1000u) / 44100u), 0, "Connecting to " + name);

        fxchain::RaopLoop loop;
        {
            std::lock_guard<std::mutex> lk(ctx->loopPtrMu);
            ctx->loopPtr = &loop;
        }
        struct LoopPtrGuard {
            std::shared_ptr<SessionContext> c;
            ~LoopPtrGuard() {
                std::lock_guard<std::mutex> lk(c->loopPtrMu);
                c->loopPtr = nullptr;
            }
        } loopGuard{ctx};

        fxchain::RaopLogSink logSink = [ctx](fxchain::RaopLogLevel level, const std::string& line) {
            if (level == fxchain::RaopLogLevel::Warn) {
                LOGW("[AP2] %s", line.c_str());
            } else {
                LOGI("[AP2] %s", line.c_str());
            }
            ctx->emitLog("[AP2] " + line);
        };

        std::atomic<bool> sessionEnded{false};
        fxchain::RaopSender* senderPtr = nullptr;

        fxchain::RaopEvents events;
        events.launched = [ctx, modeStr, &senderPtr, &sessionEnded](bool ok, const std::string& err) {
            if (ok) {
                ctx->isStreaming.store(true, std::memory_order_release);
                const int estMs = senderPtr ? static_cast<int>(senderPtr->estimatedLatencyMs()) : 280;
                LOGI("AirPlay 2 session launched! mode=%s estLatencyMs=%d", modeStr.c_str(), estMs);
                ctx->emitState(STATE_STREAMING, modeStr, estMs, 0, "Streaming");
            } else {
                ctx->isStreaming.store(false, std::memory_order_release);
                LOGE("AirPlay 2 launch failed: %s", err.c_str());
                ctx->emitState(STATE_ERROR, modeStr, 0, -1, err);
                sessionEnded.store(true);
            }
        };
        events.closed = [ctx, &sessionEnded]() {
            ctx->isStreaming.store(false, std::memory_order_release);
            if (!ctx->stopRequested.load()) {
                LOGW("AirPlay 2 session closed remotely");
                ctx->emitState(STATE_ERROR, "IDLE", 0, -2, "Receiver closed session");
            }
            sessionEnded.store(true);
        };

        fxchain::RaopSender sender(loop, std::move(events), std::move(logSink));
        senderPtr = &sender;
        sender.setInputFormat(44100);
        sender.attachRing(ring.get());
        sender.setTargetLatencyFrames(latencyFrames);

        fxchain::RaopIdentity identity;
        identity.name = "Xiaomi 15";
        identity.deviceId = "D4:A3:3D:15:AA:01";
        identity.model = "iPhone16,1";
        sender.setIdentity(identity);

        // AirPlay 2 HAP Transient pairing (Sonos Five & HomePod open access)
        sender.setAuth(
            fxchain::RaopDeviceInfo::Auth::HapTransient,
            /* airplay2 = */ true,
            deviceId,
            /* credsJson = */ "",
            /* password = */ ""
        );
        // IMPORTANT: call start() FIRST because RaopSender::start() resets pendingVolumeDb_!
        sender.start(host, static_cast<uint16_t>(port), name);
        const int safeVol = (initialVolumePct >= 0 && initialVolumePct <= 100) ? initialVolumePct : 35;
        sender.setVolume(static_cast<double>(safeVol));

        auto lastTelemetryAt = std::chrono::steady_clock::now();
        int lastReportedProtoMs = -1;

        while (!ctx->stopRequested.load() && !sessionEnded.load()) {
            const int vol = ctx->pendingVolumePct.exchange(-1);
            if (vol >= 0 && vol <= 100) {
                sender.setVolume(static_cast<double>(vol));
            }
            const int flushMode = ctx->loopFlushMode.exchange(0, std::memory_order_acq_rel);
            if (flushMode > 0 && sender.isStreaming()) {
                sender.flushStream(flushMode == 2);
            }
            loop.pump(sender, std::chrono::milliseconds(10));

            if (sender.isStreaming()) {
                const auto now = std::chrono::steady_clock::now();
                const int protoMs = static_cast<int>(sender.estimatedLatencyMs());
                const bool stepChanged = (lastReportedProtoMs > 0 && protoMs != lastReportedProtoMs);
                if (stepChanged || (now - lastTelemetryAt) >= std::chrono::seconds(1)) {
                    const double ringMs = (static_cast<double>(ring->availableRead() / 2) * 1000.0) / 44100.0;
                    const int pipeBytes = ownedFd >= 0 ? ctx->latestPipeBytes.load(std::memory_order_relaxed) : 0;
                    const double pipeMs = (pipeBytes > 0)
                        ? (static_cast<double>(pipeBytes) * 1000.0) / (44100.0 * 4.0)
                        : 0.0;
                    const double captureResidualMs = (ownedFd >= 0) ? 12.0 : 0.0;
                    const int localMs = std::clamp<int>(
                        static_cast<int>(std::lround(captureResidualMs + pipeMs + ringMs)),
                        ownedFd >= 0 ? 8 : 0,
                        250);
                    const int rttMs = static_cast<int>(sender.feedbackRttMs());
                    const int retxCount = static_cast<int>(
                        std::min<uint64_t>(sender.retransmitReqCount(), 2147483647ULL));
                    ctx->emitTelemetry(protoMs, localMs, rttMs, retxCount);
                    lastReportedProtoMs = protoMs;
                    lastTelemetryAt = now;
                }
            }
        }

        sender.stop();
        ctx->isStreaming.store(false, std::memory_order_release);
        ctx->stopRequested.store(true);
        int fd = ctx->pipeFd.exchange(-1);
        if (fd >= 0) ::close(fd);
        if (!sessionEnded.load()) {
            ctx->emitState(STATE_IDLE, "IDLE", 0, 0, "Stopped");
        }
    });

    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_hyperairplay_engine_AirPlayNativeEngine_nativeSetVolume(JNIEnv* /* env */, jobject /* thiz */, jint percent) {
    std::shared_ptr<SessionContext> ctx;
    {
        std::lock_guard<std::mutex> lk(g_ctxMu);
        ctx = g_session;
    }
    if (ctx) {
        const int clamped = percent < 0 ? 0 : (percent > 100 ? 100 : percent);
        ctx->pendingVolumePct.store(clamped);
        ctx->wakeLoop();
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_hyperairplay_engine_AirPlayNativeEngine_nativeFlush(JNIEnv* /* env */, jobject /* thiz */, jboolean sendRtspFlush) {
    std::shared_ptr<SessionContext> ctx;
    {
        std::lock_guard<std::mutex> lk(g_ctxMu);
        ctx = g_session;
    }
    if (ctx && ctx->isStreaming.load(std::memory_order_acquire)) {
        ctx->producerFlushRequested.store(true, std::memory_order_release);
        ctx->loopFlushMode.store(sendRtspFlush ? 2 : 1, std::memory_order_release);
        ctx->wakeLoop();
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_hyperairplay_engine_AirPlayNativeEngine_nativeStopSession(JNIEnv* /* env */, jobject /* thiz */) {
    std::shared_ptr<SessionContext> ctx;
    {
        std::lock_guard<std::mutex> lk(g_ctxMu);
        ctx = g_session;
        g_session.reset();
    }
    stopSessionLocked(ctx);
}
