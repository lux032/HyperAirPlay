#include <jni.h>
#include <android/log.h>
#include <unistd.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <sys/eventfd.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/resource.h>

#include "hyperairplay_shm.h"
#include "raop_loop.h"
#include "raop_sender.h"
#include "ring_buffer.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstdlib>
#include <ctime>
#include <deque>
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

// Promotes the current native thread to Android THREAD_PRIORITY_URGENT_AUDIO (-19)
// via android.os.Process.setThreadPriority() (which also updates Android's AudioApp
// task profile/uclamp), then immediately detaches from ART so GC never suspends it.
void promoteAudioThreadOnce(const char* name) {
    bool setViaAndroid = false;
    {
        JniAttachment att;
        if (JNIEnv* env = att.env()) {
            jclass procCls = env->FindClass("android/os/Process");
            if (procCls) {
                jmethodID mid = env->GetStaticMethodID(procCls, "setThreadPriority", "(I)V");
                if (mid) {
                    env->CallStaticVoidMethod(procCls, mid, -19 /* THREAD_PRIORITY_URGENT_AUDIO */);
                    if (env->ExceptionCheck()) {
                        env->ExceptionClear();
                    } else {
                        setViaAndroid = true;
                    }
                } else if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                }
                env->DeleteLocalRef(procCls);
            } else if (env->ExceptionCheck()) {
                env->ExceptionClear();
            }
        }
    }
    if (!setViaAndroid) {
        if (::setpriority(PRIO_PROCESS, 0, -19) != 0 && ::setpriority(PRIO_PROCESS, 0, -16) != 0) {
            LOGW("%s setpriority failed: errno=%d", name, errno);
        }
    }
    errno = 0;
    const int niceVal = ::getpriority(PRIO_PROCESS, 0);
    if (errno == 0) {
        LOGI("%s audio priority set (viaAndroid=%d, nice=%d)", name, setViaAndroid ? 1 : 0, niceVal);
    }
}

struct SessionContext {
    struct StateEvent {
        int state = 0;
        std::string mode;
        int latencyMs = 0;
        int errCode = 0;
        std::string msg;
    };
    struct TelemetryEvent {
        bool pending = false;
        int protocolLatencyMs = 0;
        int localPipeLatencyMs = 0;
        int feedbackRttMs = 0;
        int retransmitCount = 0;
        int underrunCount = 0;
        int overrunTrimCount = 0;
    };

    int64_t sessionId = 0;
    std::atomic<bool> stopRequested{false};
    std::atomic<bool> isStreaming{false};
    std::atomic<int> pendingVolumePct{-1};
    std::atomic<bool> producerFlushRequested{false};
    std::atomic<int> loopFlushMode{0}; // 0=none, 1=local drain, 2=local drain + RTSP FLUSH
    std::atomic<int> latestPipeBytes{0};
    int pipeFd = -1;            // owned by session; closed only after producerThread joins
    int producerWakeFd = -1;    // eventfd to wake producerThread poll() immediately on stop
    std::mutex loopPtrMu;
    fxchain::RaopLoop* loopPtr = nullptr;
    std::thread loopThread;
    std::thread producerThread;

    // Dedicated async JNI callback dispatcher so loopThread / producerThread
    // never touch ART JVM, GC safepoints, or Binder IPC during realtime streaming.
    std::mutex cbMu;
    std::condition_variable cbCv;
    bool cbReady = false;
    bool cbAttachedOk = false;
    bool cbStop = false;
    std::deque<StateEvent> stateQueue;
    std::deque<std::string> logQueue;
    TelemetryEvent pendingTelemetry;
    std::thread callbackThread;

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

    void wakeProducer() {
        if (producerWakeFd >= 0) {
            const uint64_t one = 1;
            const auto rc = ::write(producerWakeFd, &one, sizeof(one));
            (void)rc;
        }
    }

    bool startCallbackThread() {
        callbackThread = std::thread([this]() {
            JniAttachment att;
            JNIEnv* env = att.env();
            {
                std::lock_guard<std::mutex> lk(cbMu);
                cbAttachedOk = (env != nullptr);
                cbReady = true;
            }
            cbCv.notify_all();
            if (!env) return;

            for (;;) {
                std::deque<StateEvent> states;
                std::deque<std::string> logs;
                TelemetryEvent tel{};
                bool shouldExit = false;
                {
                    std::unique_lock<std::mutex> lk(cbMu);
                    cbCv.wait(lk, [this]() {
                        return cbStop || !stateQueue.empty() || !logQueue.empty() || pendingTelemetry.pending;
                    });
                    states.swap(stateQueue);
                    logs.swap(logQueue);
                    if (pendingTelemetry.pending) {
                        tel = pendingTelemetry;
                        pendingTelemetry.pending = false;
                    }
                    shouldExit = cbStop;
                }
                // Deliver logs and non-terminal states cleanly; deliver pending telemetry
                // before any terminal IDLE/ERROR state so final metrics aren't dropped.
                bool telemetryDelivered = !tel.pending;
                for (const auto& ev : states) {
                    if (!telemetryDelivered && (ev.state == STATE_IDLE || ev.state == STATE_ERROR)) {
                        deliverTelemetry(env, tel);
                        telemetryDelivered = true;
                    }
                    deliverState(env, ev);
                }
                if (!telemetryDelivered) {
                    deliverTelemetry(env, tel);
                }
                for (const auto& line : logs) {
                    deliverLog(env, line);
                }
                if (shouldExit) break;
            }
        });

        std::unique_lock<std::mutex> lk(cbMu);
        cbCv.wait(lk, [this]() { return cbReady; });
        return cbAttachedOk;
    }

    void signalCallbackStop() {
        {
            std::lock_guard<std::mutex> lk(cbMu);
            cbStop = true;
        }
        cbCv.notify_all();
    }

    void stopCallbackThread() {
        signalCallbackStop();
        if (callbackThread.joinable()) {
            callbackThread.join();
        }
    }

    void emitState(int state, const std::string& mode, int latencyMs, int errCode, const std::string& msg) {
        if (!callbackObj || !onStateMethod) return;
        {
            std::lock_guard<std::mutex> lk(cbMu);
            stateQueue.push_back(StateEvent{state, mode, latencyMs, errCode, msg});
        }
        cbCv.notify_one();
    }

    void emitTelemetry(int protocolLatencyMs, int localPipeLatencyMs, int feedbackRttMs,
                       int retransmitCount, int underrunCount, int overrunTrimCount) {
        if (!callbackObj || !onTelemetryMethod) return;
        {
            std::lock_guard<std::mutex> lk(cbMu);
            pendingTelemetry = TelemetryEvent{
                true, protocolLatencyMs, localPipeLatencyMs, feedbackRttMs,
                retransmitCount, underrunCount, overrunTrimCount
            };
        }
        cbCv.notify_one();
    }

    void emitLog(const std::string& line) {
        if (!callbackObj || !onLogMethod) return;
        {
            std::lock_guard<std::mutex> lk(cbMu);
            if (logQueue.size() >= 128) {
                logQueue.pop_front();
            }
            logQueue.push_back(line);
        }
        cbCv.notify_one();
    }

private:
    void deliverState(JNIEnv* env, const StateEvent& ev) {
        if (!callbackObj || !onStateMethod) return;
        jstring jMode = env->NewStringUTF(ev.mode.c_str());
        jstring jMsg = env->NewStringUTF(ev.msg.c_str());
        env->CallVoidMethod(callbackObj, onStateMethod, static_cast<jlong>(sessionId),
                            ev.state, jMode, ev.latencyMs, ev.errCode, jMsg);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        env->DeleteLocalRef(jMode);
        env->DeleteLocalRef(jMsg);
    }

    void deliverTelemetry(JNIEnv* env, const TelemetryEvent& tel) {
        if (!callbackObj || !onTelemetryMethod) return;
        env->CallVoidMethod(callbackObj, onTelemetryMethod, static_cast<jlong>(sessionId),
                            tel.protocolLatencyMs, tel.localPipeLatencyMs,
                            tel.feedbackRttMs, tel.retransmitCount,
                            tel.underrunCount, tel.overrunTrimCount);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
    }

    void deliverLog(JNIEnv* env, const std::string& line) {
        if (!callbackObj || !onLogMethod) return;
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

// g_lifecycleMu serializes start/stop/replace end-to-end so concurrent Binder/UI
// calls never observe a half-initialized SessionContext or orphan worker threads.
std::mutex g_lifecycleMu;
std::mutex g_ctxMu;
std::shared_ptr<SessionContext> g_session;

// Optional Zygisk native shared-memory bridge (memfd + flush eventfd passed via env vars).
std::mutex g_shmMu;
hyperairplay::SyncShmState* g_syncShm = nullptr;
bool g_shmInitAttempted = false;
std::atomic<bool> g_flushListenerStarted{false};

int parseEnvFd(const char* name) {
    const char* v = ::getenv(name);
    if (!v || !*v) return -1;
    char* end = nullptr;
    const long fd = std::strtol(v, &end, 10);
    if (!end || *end != '\0' || fd < 3 || fd > 65535) return -1;
    return static_cast<int>(fd);
}

int64_t monotonicNowNs() {
    timespec ts{};
    ::clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + static_cast<int64_t>(ts.tv_nsec);
}

hyperairplay::SyncShmState* getOrMapSyncShmLocked() {
    if (g_shmInitAttempted) return g_syncShm;
    g_shmInitAttempted = true;
    const char* addrStr = ::getenv(hyperairplay::kEnvShmAddr);
    if (!addrStr || !*addrStr) return nullptr;
    char* end = nullptr;
    const unsigned long long addr = std::strtoull(addrStr, &end, 16);
    if (!end || *end != '\0' || addr == 0ULL) return nullptr;
    g_syncShm = reinterpret_cast<hyperairplay::SyncShmState*>(static_cast<uintptr_t>(addr));
    LOGI("Attached pre-mapped Zygisk A/V sync shared memory (%p)", static_cast<void*>(g_syncShm));
    return g_syncShm;
}

void stopSessionLocked(std::shared_ptr<SessionContext>& ctx) {
    if (!ctx) return;
    ctx->stopRequested.store(true, std::memory_order_release);
    ctx->isStreaming.store(false, std::memory_order_release);
    ctx->wakeLoop();
    ctx->wakeProducer();

    if (ctx->producerThread.joinable()) {
        ctx->producerThread.join();
    }
    if (ctx->loopThread.joinable()) {
        ctx->loopThread.join();
    }
    ctx->stopCallbackThread();

    // Close FDs strictly AFTER producerThread/loopThread have exited so we never
    // race Linux close(2) against an active read/poll on another thread.
    if (ctx->pipeFd >= 0) {
        ::close(ctx->pipeFd);
        ctx->pipeFd = -1;
    }
    if (ctx->producerWakeFd >= 0) {
        ::close(ctx->producerWakeFd);
        ctx->producerWakeFd = -1;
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
    return env->NewStringUTF("hyperairplay-0.3.0-ap2-native-sync");
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_hyperairplay_engine_AirPlayNativeEngine_nativePublishSyncState(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jboolean active,
    jlong timestampOffsetMs,
    jlong outputLatencyMs
) {
    std::lock_guard<std::mutex> lk(g_shmMu);
    auto* shm = getOrMapSyncShmLocked();
    if (!shm) return JNI_FALSE;
    hyperairplay::writeSyncShm(
        shm,
        active == JNI_TRUE,
        static_cast<int64_t>(timestampOffsetMs),
        static_cast<int64_t>(outputLatencyMs),
        monotonicNowNs()
    );
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_hyperairplay_engine_AirPlayNativeEngine_nativeStartFlushListener(
    JNIEnv* env,
    jobject thiz
) {
    const int flushFd = parseEnvFd(hyperairplay::kEnvFlushFd);
    if (flushFd < 0) return;
    if (g_flushListenerStarted.exchange(true, std::memory_order_acq_rel)) return;

    jobject cbRef = env->NewGlobalRef(thiz);
    jclass cls = env->GetObjectClass(thiz);
    jmethodID onFlushMid = env->GetMethodID(cls, "onNativeFlushRequested", "()V");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        onFlushMid = nullptr;
    }
    env->DeleteLocalRef(cls);
    if (!cbRef || !onFlushMid) {
        if (cbRef) env->DeleteGlobalRef(cbRef);
        g_flushListenerStarted.store(false, std::memory_order_release);
        return;
    }

    LOGI("Starting Zygisk native FLUSH eventfd listener (fd=%d)", flushFd);
    std::thread([flushFd, cbRef, onFlushMid]() {
        JniAttachment att;
        JNIEnv* tEnv = att.env();
        if (!tEnv) return;
        pollfd pfd{};
        pfd.fd = flushFd;
        pfd.events = POLLIN;
        for (;;) {
            const int rc = ::poll(&pfd, 1, -1);
            if (rc < 0) {
                if (errno == EINTR) continue;
                break;
            }
            if (pfd.revents & (POLLERR | POLLNVAL | POLLHUP)) break;
            if (pfd.revents & POLLIN) {
                uint64_t count = 0;
                const ssize_t n = ::read(flushFd, &count, sizeof(count));
                if (n > 0 && count > 0) {
                    tEnv->CallVoidMethod(cbRef, onFlushMid);
                    if (tEnv->ExceptionCheck()) {
                        tEnv->ExceptionClear();
                    }
                }
            }
        }
    }).detach();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_hyperairplay_engine_AirPlayNativeEngine_nativeStartSession(
    JNIEnv* env,
    jobject thiz,
    jlong sessionId,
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

    std::lock_guard<std::mutex> lifecycleLk(g_lifecycleMu);

    std::shared_ptr<SessionContext> oldCtx;
    {
        std::lock_guard<std::mutex> lk(g_ctxMu);
        oldCtx = g_session;
        g_session.reset();
    }
    stopSessionLocked(oldCtx);

    auto ctx = std::make_shared<SessionContext>();
    ctx->sessionId = static_cast<int64_t>(sessionId);
    ctx->callbackObj = env->NewGlobalRef(thiz);
    jclass cls = env->GetObjectClass(thiz);
    ctx->onStateMethod = env->GetMethodID(
        cls, "onNativeStateChanged", "(JILjava/lang/String;IILjava/lang/String;)V");
    ctx->onLogMethod = env->GetMethodID(cls, "onNativeLog", "(Ljava/lang/String;)V");
    ctx->onTelemetryMethod = env->GetMethodID(cls, "onNativeTelemetry", "(JIIIIII)V");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        ctx->onTelemetryMethod = nullptr;
    }
    env->DeleteLocalRef(cls);

    ctx->producerWakeFd = ::eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (ctx->producerWakeFd < 0) {
        LOGE("eventfd() failed: errno=%d", errno);
        stopSessionLocked(ctx);
        return JNI_FALSE;
    }

    // Duplicate fd so Java side can close its ParcelFileDescriptor cleanly without racing native read().
    int ownedFd = -1;
    if (pcmFd >= 0) {
        ownedFd = ::dup(pcmFd);
        if (ownedFd < 0) {
            LOGE("dup(pcmFd=%d) failed: errno=%d", pcmFd, errno);
            stopSessionLocked(ctx);
            return JNI_FALSE;
        }
        const int curFlags = ::fcntl(ownedFd, F_GETFL, 0);
        if (curFlags < 0 || ::fcntl(ownedFd, F_SETFL, curFlags | O_NONBLOCK) < 0) {
            LOGE("fcntl(O_NONBLOCK) failed on pcmFd: errno=%d", errno);
            ::close(ownedFd);
            stopSessionLocked(ctx);
            return JNI_FALSE;
        }
#ifdef F_SETPIPE_SZ
        const long pageSize = ::sysconf(_SC_PAGESIZE);
        const int targetPipeSz = static_cast<int>(std::max<long>(16384L, pageSize > 0 ? pageSize : 4096L));
        if (::fcntl(ownedFd, F_SETPIPE_SZ, targetPipeSz) < 0) {
            LOGW("F_SETPIPE_SZ(%d) failed: errno=%d (non-fatal)", targetPipeSz, errno);
        } else {
            LOGI("PCM pipe buffer sized to %d bytes", targetPipeSz);
        }
#endif
    }
    ctx->pipeFd = ownedFd;

    const uint32_t clampedLatencyMs = static_cast<uint32_t>(
        targetLatencyMs < 150 ? 150 : (targetLatencyMs > 2000 ? 2000 : targetLatencyMs));
    const uint32_t latencyFrames = (clampedLatencyMs * 44100u) / 1000u;
    const int wakeFd = ctx->producerWakeFd;

    // Roll back all partially initialized resources (FDs, global ref, callbackThread,
    // ring, worker threads) cleanly if any startup step fails or throws.
    bool startupCommitted = false;
    struct StartupRollbackGuard {
        std::shared_ptr<SessionContext>& ctxRef;
        bool& committed;
        ~StartupRollbackGuard() {
            if (!committed) {
                stopSessionLocked(ctxRef);
            }
        }
    } rollbackGuard{ctx, startupCommitted};

    try {
    if (!ctx->startCallbackThread()) {
        LOGE("callbackThread failed to attach to JVM");
        return JNI_FALSE;
    }

    auto ring = std::make_shared<fxchain::RingBuffer<int16_t>>(1u << 14); // 16384 int16 = 8192 stereo frames (~185ms)

    // Producer thread: reads 352-frame (1408-byte) PCM chunks via non-blocking poll+read,
    // or generates steady_clock-paced 440Hz test tone if fd < 0.
    ctx->producerThread = std::thread([ctx, ring, ownedFd, wakeFd]() {
        promoteAudioThreadOnce("producerThread");
        constexpr size_t kChunkFrames = 352;
        constexpr size_t kChunkSamples = kChunkFrames * 2;
        constexpr size_t kChunkBytes = kChunkSamples * sizeof(int16_t);
        std::vector<int16_t> samples(kChunkSamples);

        auto waitWakeableMs = [&](int timeoutMs) -> bool {
            pollfd pfd{};
            pfd.fd = wakeFd;
            pfd.events = POLLIN;
            const int rc = ::poll(&pfd, 1, timeoutMs);
            if (rc > 0 && (pfd.revents & POLLIN)) {
                uint64_t val = 0;
                while (::read(wakeFd, &val, sizeof(val)) > 0) {}
            }
            return !ctx->stopRequested.load(std::memory_order_acquire);
        };

        if (ownedFd < 0) {
            // Built-in 440Hz stereo test tone paced strictly to 352/44100 s per chunk
            // (exact 4-chunk ~32ms lead inside the 1:1 deadband, capped catch-up, phase
            // committed only on successful push).
            double phase = 0.0;
            const double step = 2.0 * 3.14159265358979323846 * 440.0 / 44100.0;
            bool paced = false;
            std::chrono::steady_clock::time_point paceOrigin{};
            uint64_t framesProduced = 0;
            constexpr uint64_t kLeadFrames = kChunkFrames * 4;
            constexpr uint64_t kMaxBurstFrames = kChunkFrames * 6;

            while (!ctx->stopRequested.load(std::memory_order_acquire)) {
                if (!ctx->isStreaming.load(std::memory_order_acquire)) {
                    paced = false;
                    if (!waitWakeableMs(8)) break;
                    continue;
                }
                const auto now = std::chrono::steady_clock::now();
                if (!paced) {
                    paceOrigin = now;
                    framesProduced = 0;
                    paced = true;
                }
                const int64_t elapsedNsRaw = std::chrono::duration_cast<std::chrono::nanoseconds>(
                    now - paceOrigin).count();
                const uint64_t elapsedNs = elapsedNsRaw > 0 ? uint64_t(elapsedNsRaw) : 0ULL;
                uint64_t allowedFrames = ((elapsedNs * 44100ULL) / 1000000000ULL) + kLeadFrames;
                if (allowedFrames > framesProduced + kMaxBurstFrames) {
                    // Cap accumulated catch-up after an OS stall so test tone never overflows trim threshold.
                    paceOrigin = now;
                    framesProduced = 0;
                    allowedFrames = kLeadFrames;
                }
                if (framesProduced + kChunkFrames > allowedFrames) {
                    const uint64_t waitFrames = (framesProduced + kChunkFrames) - allowedFrames;
                    const int waitMs = std::clamp<int>(
                        static_cast<int>((waitFrames * 1000ULL + 44099ULL) / 44100ULL), 1, 8);
                    if (!waitWakeableMs(waitMs)) break;
                    continue;
                }
                double nextPhase = phase;
                for (size_t i = 0; i < kChunkFrames; ++i) {
                    const auto v = static_cast<int16_t>(8000.0 * std::sin(nextPhase));
                    nextPhase += step;
                    if (nextPhase > 6.28318530717958647692) nextPhase -= 6.28318530717958647692;
                    samples[i * 2] = v;
                    samples[i * 2 + 1] = v;
                }
                if (ring->tryPush(std::span<const int16_t>(samples.data(), kChunkSamples))) {
                    phase = nextPhase;
                    framesProduced += kChunkFrames;
                } else {
                    if (!waitWakeableMs(2)) break;
                }
            }
            return;
        }

        // Live PCM pipe reader: discard chunks during AP2 handshake so ring never pre-fills;
        // consumer (loopThread) enforces SPSC-safe 14-chunk trigger / 5-chunk crossfade trim.
        std::vector<uint8_t> raw(kChunkBytes);
        uint64_t chunksRead = 0;
        uint64_t chunksDropped = 0;
        uint64_t chunksFlushed = 0;
        int32_t peakAbs = 0;
        auto lastStat = std::chrono::steady_clock::now();

        // Returns 1 on complete chunk, 0 on stop/EOF/error, 2 if woken for FLUSH at chunk boundary.
        auto readExactChunk = [&](std::vector<uint8_t>& dst) -> int {
            size_t got = 0;
            while (got < kChunkBytes && !ctx->stopRequested.load(std::memory_order_acquire)) {
                const ssize_t n = ::read(ownedFd, dst.data() + got, kChunkBytes - got);
                if (n > 0) {
                    got += static_cast<size_t>(n);
                    continue;
                }
                if (n == 0) {
                    LOGI("PCM pipe EOF reached");
                    ctx->stopRequested.store(true, std::memory_order_release);
                    ctx->wakeLoop();
                    return 0;
                }
                if (errno == EINTR) continue;
                if (errno == EAGAIN || errno == EWOULDBLOCK) {
                    ctx->latestPipeBytes.store(0, std::memory_order_relaxed);
                    // If woken at a clean chunk boundary (got == 0) for FLUSH, handle
                    // immediately so stale flush flag never discards future post-FLUSH audio.
                    if (got == 0 && ctx->producerFlushRequested.load(std::memory_order_acquire)) {
                        return 2;
                    }
                    pollfd pfds[2]{};
                    pfds[0].fd = ownedFd;
                    pfds[0].events = POLLIN;
                    pfds[1].fd = wakeFd;
                    pfds[1].events = POLLIN;
                    const int prc = ::poll(pfds, 2, -1);
                    if (prc < 0) {
                        if (errno == EINTR) continue;
                        LOGW("PCM pipe poll error errno=%d", errno);
                        ctx->stopRequested.store(true, std::memory_order_release);
                        ctx->wakeLoop();
                        return 0;
                    }
                    if (pfds[1].revents & POLLIN) {
                        uint64_t val = 0;
                        while (::read(wakeFd, &val, sizeof(val)) > 0) {}
                        if (ctx->stopRequested.load(std::memory_order_acquire)) {
                            return 0;
                        }
                        if (got == 0 && ctx->producerFlushRequested.load(std::memory_order_acquire)) {
                            return 2;
                        }
                    }
                    if (pfds[0].revents & (POLLERR | POLLNVAL)) {
                        LOGW("PCM pipe POLLERR/POLLNVAL");
                        ctx->stopRequested.store(true, std::memory_order_release);
                        ctx->wakeLoop();
                        return 0;
                    }
                    continue;
                }
                if (!ctx->stopRequested.load(std::memory_order_acquire)) {
                    LOGW("PCM pipe read error errno=%d", errno);
                }
                ctx->stopRequested.store(true, std::memory_order_release);
                ctx->wakeLoop();
                return 0;
            }
            return (got == kChunkBytes && !ctx->stopRequested.load(std::memory_order_acquire)) ? 1 : 0;
        };

        auto drainPipeWholeChunks = [&]() {
            int avail = 0;
            if (::ioctl(ownedFd, FIONREAD, &avail) != 0 || avail < int(kChunkBytes)) return;
            const int toDrain = std::min(avail / int(kChunkBytes), 16);
            for (int i = 0; i < toDrain && !ctx->stopRequested.load(std::memory_order_acquire); ++i) {
                if (readExactChunk(raw) != 1) break;
                ++chunksFlushed;
            }
        };

        while (!ctx->stopRequested.load(std::memory_order_acquire)) {
            if (ctx->producerFlushRequested.exchange(false, std::memory_order_acq_rel)) {
                drainPipeWholeChunks();
                if (ctx->stopRequested.load(std::memory_order_acquire)) break;
            }
            const int rr = readExactChunk(raw);
            if (rr == 0) break;
            if (rr == 2) {
                // Woken on empty pipe at chunk boundary: clear flag and drain only what's already queued.
                if (ctx->producerFlushRequested.exchange(false, std::memory_order_acq_rel)) {
                    drainPipeWholeChunks();
                }
                continue;
            }

            int availAfter = 0;
            if (::ioctl(ownedFd, FIONREAD, &availAfter) == 0 && availAfter >= 0) {
                ctx->latestPipeBytes.store(availAfter, std::memory_order_relaxed);
            }

            // Discard pre-handshake PCM so ring starts empty when RECORD+FLUSH completes.
            if (!ctx->isStreaming.load(std::memory_order_acquire)) {
                continue;
            }

            // If RTSP flush arrived while waiting in read(), discard this chunk + queued chunks.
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
        promoteAudioThreadOnce("loopThread");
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
                const int estMs = senderPtr ? static_cast<int>(senderPtr->estimatedLatencyMs()) : 350;
                LOGI("AirPlay 2 session launched! mode=%s estLatencyMs=%d", modeStr.c_str(), estMs);
                ctx->emitState(STATE_STREAMING, modeStr, estMs, 0, "Streaming");
            } else {
                ctx->isStreaming.store(false, std::memory_order_release);
                LOGE("AirPlay 2 launch failed: %s", err.c_str());
                ctx->emitState(STATE_ERROR, modeStr, 0, -1, err);
                sessionEnded.store(true);
            }
        };
        events.closed = [ctx, &senderPtr, &sessionEnded]() {
            ctx->isStreaming.store(false, std::memory_order_release);
            if (!ctx->stopRequested.load(std::memory_order_acquire) && !sessionEnded.load()) {
                const std::string reason = (senderPtr && !senderPtr->lastError().empty())
                    ? senderPtr->lastError()
                    : std::string("Receiver closed session");
                LOGW("AirPlay 2 session closed: %s", reason.c_str());
                ctx->emitState(STATE_ERROR, "IDLE", 0, -2, reason);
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

        while (!ctx->stopRequested.load(std::memory_order_acquire) && !sessionEnded.load()) {
            const int vol = ctx->pendingVolumePct.exchange(-1);
            if (vol >= 0 && vol <= 100) {
                sender.setVolume(static_cast<double>(vol));
            }
            const int flushMode = ctx->loopFlushMode.exchange(0, std::memory_order_acq_rel);
            if (flushMode > 0 && sender.isStreaming()) {
                const bool sendRtsp = (flushMode == 2);
                const bool accepted = sender.flushStream(sendRtsp);
                // Only signal producer pipe drain AFTER sender actually accepted
                // the mid-stream RTSP FLUSH (so a skipped busy-channel flush drops 0 PCM).
                if (accepted && sendRtsp) {
                    ctx->producerFlushRequested.store(true, std::memory_order_release);
                    ctx->wakeProducer();
                }
            }
            loop.pump(sender, std::chrono::milliseconds(10));

            if (sender.isStreaming()) {
                const auto now = std::chrono::steady_clock::now();
                const int protoMs = static_cast<int>(sender.estimatedLatencyMs());
                const bool stepChanged = (lastReportedProtoMs > 0 && protoMs != lastReportedProtoMs);
                if (stepChanged || (now - lastTelemetryAt) >= std::chrono::seconds(1)) {
                    const double bufferedFrames = sender.smoothedBufferedFrames();
                    const double ringMs = (bufferedFrames * 1000.0) / 44100.0;
                    const int pipeBytes = ownedFd >= 0 ? ctx->latestPipeBytes.load(std::memory_order_relaxed) : 0;
                    const double pipeMs = (pipeBytes > 0)
                        ? (static_cast<double>(pipeBytes) * 1000.0) / (44100.0 * 4.0)
                        : 0.0;
                    // ~14ms average r_submix HAL burst + AudioRecord read residual (ringMs already
                    // includes staged frames sampled prior to immediate UDP TX).
                    const double captureResidualMs = (ownedFd >= 0) ? 14.0 : 0.0;
                    const int localMs = std::clamp<int>(
                        static_cast<int>(std::lround(captureResidualMs + pipeMs + ringMs)),
                        ownedFd >= 0 ? 10 : 0,
                        250);
                    const int rttMs = static_cast<int>(sender.feedbackRttMs());
                    const int retxCount = static_cast<int>(
                        std::min<uint64_t>(sender.retransmitReqCount(), 2147483647ULL));
                    const int underrunCount = static_cast<int>(
                        std::min<uint64_t>(sender.underrunCount(), 2147483647ULL));
                    const int trimCount = static_cast<int>(
                        std::min<uint64_t>(sender.overrunTrimCount(), 2147483647ULL));
                    ctx->emitTelemetry(protoMs, localMs, rttMs, retxCount, underrunCount, trimCount);
                    lastReportedProtoMs = protoMs;
                    lastTelemetryAt = now;
                }
            }
        }

        sender.stop();
        ctx->isStreaming.store(false, std::memory_order_release);
        ctx->stopRequested.store(true, std::memory_order_release);
        ctx->wakeProducer();
        if (!sessionEnded.load()) {
            ctx->emitState(STATE_IDLE, "IDLE", 0, 0, "Stopped");
        }
        // Let callbackThread drain final events and exit cleanly on natural termination.
        ctx->signalCallbackStop();
    });
    } catch (const std::exception& ex) {
        LOGE("Failed to start native session resources: %s", ex.what());
        return JNI_FALSE;
    } catch (...) {
        LOGE("Failed to start native session resources (unknown exception)");
        return JNI_FALSE;
    }

    // Publish strictly AFTER all threads and FDs are initialized.
    {
        std::lock_guard<std::mutex> lk(g_ctxMu);
        g_session = ctx;
    }
    startupCommitted = true;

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
        // Hand flush request exclusively to loopThread first; loopThread signals
        // producerFlushRequested only if sender.flushStream(true) accepts the FLUSH.
        ctx->loopFlushMode.store(sendRtspFlush ? 2 : 1, std::memory_order_release);
        ctx->wakeLoop();
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_hyperairplay_engine_AirPlayNativeEngine_nativeReclaimEndedSession(JNIEnv* /* env */, jobject /* thiz */, jlong sessionId) {
    std::lock_guard<std::mutex> lifecycleLk(g_lifecycleMu);
    std::shared_ptr<SessionContext> ctx;
    {
        std::lock_guard<std::mutex> lk(g_ctxMu);
        if (g_session && g_session->sessionId == static_cast<int64_t>(sessionId)) {
            ctx = g_session;
            g_session.reset();
        }
    }
    stopSessionLocked(ctx);
}

extern "C" JNIEXPORT void JNICALL
Java_com_hyperairplay_engine_AirPlayNativeEngine_nativeStopSession(JNIEnv* /* env */, jobject /* thiz */) {
    std::lock_guard<std::mutex> lifecycleLk(g_lifecycleMu);
    std::shared_ptr<SessionContext> ctx;
    {
        std::lock_guard<std::mutex> lk(g_ctxMu);
        ctx = g_session;
        g_session.reset();
    }
    stopSessionLocked(ctx);
}
