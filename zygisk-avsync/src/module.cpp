#include "hyperairplay_shm.h"
#include "zygisk.hpp"

#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/memfd.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/sysmacros.h>
#include <time.h>
#include <unistd.h>

#include <atomic>
#include <cinttypes>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#define LOG_TAG "HyperAirPlay-Zygisk"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

using hyperairplay::SyncShmState;
using hyperairplay::SyncSnapshot;

constexpr uint8_t kRoleCompanionWriter = 1;
constexpr uint8_t kRoleAppReader = 2;

constexpr int32_t kAudioStreamDefault = -1;
constexpr int32_t kAudioStreamMusic = 3;
constexpr int64_t kMinPlayDurationForFlushNs = 500LL * 1000000LL;
constexpr int64_t kFlushDebounceNs = 400LL * 1000000LL;

// Exact AOSP ABI structs (verified against Android 13-17 libaudioclient.so)
struct AndroidAudioTimestamp {
    uint32_t mPosition;
    struct timespec mTime;
};

struct AndroidExtendedTimestamp {
    static constexpr int kLocationMax = 5; // CLIENT=0, SERVER=1, KERNEL=2, SERVER_LASTKERNEL=3, KERNEL_LASTKERNEL=4
    int64_t mPosition[kLocationMax];
    int64_t mTimeNs[kLocationMax];
    int64_t mTimebaseOffset[2];
    int64_t mFlushed;
};

// Companion (root in zygiskd) shared FDs
std::mutex g_companionMu;
int g_companionShmFd = -1;
int g_companionFlushFd = -1;

bool sendFds(int sock, int fd0, int fd1) {
    uint8_t tag = 0x5A;
    iovec iov{&tag, 1};
    alignas(cmsghdr) char cbuf[CMSG_SPACE(sizeof(int) * 2)]{};
    msghdr msg{};
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cbuf;
    msg.msg_controllen = sizeof(cbuf);
    cmsghdr* cmsg = CMSG_FIRSTHDR(&msg);
    cmsg->cmsg_level = SOL_SOCKET;
    cmsg->cmsg_type = SCM_RIGHTS;
    cmsg->cmsg_len = CMSG_LEN(sizeof(int) * 2);
    int fds[2] = {fd0, fd1};
    std::memcpy(CMSG_DATA(cmsg), fds, sizeof(fds));
    return ::sendmsg(sock, &msg, MSG_NOSIGNAL) == 1;
}

bool recvFds(int sock, int& fd0, int& fd1) {
    fd0 = -1;
    fd1 = -1;
    uint8_t tag = 0;
    iovec iov{&tag, 1};
    alignas(cmsghdr) char cbuf[CMSG_SPACE(sizeof(int) * 2)]{};
    msghdr msg{};
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cbuf;
    msg.msg_controllen = sizeof(cbuf);
    if (::recvmsg(sock, &msg, 0) != 1 || tag != 0x5A) return false;
    for (cmsghdr* cmsg = CMSG_FIRSTHDR(&msg); cmsg != nullptr; cmsg = CMSG_NXTHDR(&msg, cmsg)) {
        if (cmsg->cmsg_level == SOL_SOCKET && cmsg->cmsg_type == SCM_RIGHTS &&
            cmsg->cmsg_len >= CMSG_LEN(sizeof(int) * 2)) {
            int fds[2] = {-1, -1};
            std::memcpy(fds, CMSG_DATA(cmsg), sizeof(fds));
            fd0 = fds[0];
            fd1 = fds[1];
            return fd0 >= 0 && fd1 >= 0;
        }
    }
    return false;
}

void ensureCompanionResourcesLocked() {
    if (g_companionShmFd < 0) {
        const int fd = static_cast<int>(::syscall(__NR_memfd_create, "hyperairplay_sync", MFD_CLOEXEC));
        if (fd >= 0) {
            if (::ftruncate(fd, 4096) == 0) {
                g_companionShmFd = fd;
            } else {
                ::close(fd);
            }
        }
    }
    if (g_companionFlushFd < 0) {
        g_companionFlushFd = ::eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    }
}

void companionHandler(int clientFd) {
    uint8_t role = 0;
    if (::read(clientFd, &role, 1) != 1) return;
    std::lock_guard<std::mutex> lk(g_companionMu);
    ensureCompanionResourcesLocked();
    if (g_companionShmFd < 0 || g_companionFlushFd < 0) return;
    if (role == kRoleCompanionWriter || role == kRoleAppReader) {
        sendFds(clientFd, g_companionShmFd, g_companionFlushFd);
    }
}

// Per-app process state
const SyncShmState* g_appShm = nullptr;
int g_appFlushFd = -1;
std::string g_appProcessName;
std::atomic<bool> g_loggedFirstTsHit{false};
std::atomic<bool> g_loggedFirstExtTsHit{false};
std::atomic<bool> g_loggedFirstLatHit{false};
std::atomic<bool> g_loggedFirstPosHit{false};
std::atomic<int64_t> g_lastFlushSentNs{0};

// Resolved AudioTrack helpers & Android 17+ vtable symbols from libaudioclient.so (in preAppSpecialize)
using FnStreamType = int32_t (*)(const void*);
using FnGetSampleRate = uint32_t (*)(const void*);
using FnGetBufferSizeInFrames = size_t (*)(void*);

FnStreamType g_fnStreamType = nullptr;
FnGetSampleRate g_fnGetSampleRate = nullptr;
FnGetBufferSizeInFrames g_fnGetBufferSizeInFrames = nullptr;

void** g_audioTrackVtable = nullptr;
void* g_symGetTimestamp = nullptr;
void* g_symLatency = nullptr;
void* g_symStart = nullptr;
void* g_symPause = nullptr;
void* g_symFlush = nullptr;
void* g_symStop = nullptr;

// Original PLT pointers
using FnGetTimestamp = int32_t (*)(void*, AndroidAudioTimestamp*);
using FnGetExtTimestamp = int32_t (*)(void*, AndroidExtendedTimestamp*);
using FnLatency = uint32_t (*)(void*);
using FnGetOutputLatency = int32_t (*)(uint32_t*, int32_t);
using FnGetPosition = int32_t (*)(void*, uint32_t*);
using FnTrackVoid = void (*)(void*);
using FnTrackStart = int32_t (*)(void*);

FnGetTimestamp g_origRuntimeGetTimestamp = nullptr;
FnGetExtTimestamp g_origAaudioGetExtTimestamp = nullptr;
FnLatency g_origRuntimeLatency = nullptr;
FnGetOutputLatency g_origRuntimeGetOutputLatency = nullptr;
FnGetPosition g_origWilhelmGetPosition = nullptr;

FnTrackStart g_origRuntimeStart = nullptr;
FnTrackVoid g_origRuntimePause = nullptr;
FnTrackVoid g_origRuntimeFlush = nullptr;
FnTrackVoid g_origRuntimeStop = nullptr;

FnTrackStart g_origAaudioStart = nullptr;
FnTrackVoid g_origAaudioPause = nullptr;
FnTrackVoid g_origAaudioFlush = nullptr;
FnTrackVoid g_origAaudioStop = nullptr;

FnTrackStart g_origWilhelmStart = nullptr;
FnTrackVoid g_origWilhelmFlush = nullptr;
FnTrackVoid g_origWilhelmStop = nullptr;

// Track active media AudioTrack lifetimes in this process (zero heap allocs on hot path)
struct TrackEntry {
    void* track = nullptr;
    int64_t startedMonoNs = 0;
};
constexpr size_t kMaxTracked = 32;
std::mutex g_trackMu;
TrackEntry g_playingTracks[kMaxTracked]{};

int64_t monoNowNs() {
    timespec ts{};
    ::clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + static_cast<int64_t>(ts.tv_nsec);
}

bool isMediaAudioTrack(void* track) {
    if (!track) return false;
    if (!g_fnStreamType) return true;
    const int32_t st = g_fnStreamType(track);
    return st == kAudioStreamMusic || st == kAudioStreamDefault;
}

void addTimespecNs(timespec& ts, int64_t addNs) {
    if (addNs <= 0) return;
    int64_t totalNsec = static_cast<int64_t>(ts.tv_nsec) + addNs;
    ts.tv_sec += static_cast<time_t>(totalNsec / 1000000000LL);
    ts.tv_nsec = static_cast<long>(totalNsec % 1000000000LL);
}

void recordTrackStarted(void* track) {
    if (!isMediaAudioTrack(track)) return;
    const int64_t now = monoNowNs();
    std::lock_guard<std::mutex> lk(g_trackMu);
    int freeIdx = -1;
    for (size_t i = 0; i < kMaxTracked; ++i) {
        if (g_playingTracks[i].track == track) {
            g_playingTracks[i].startedMonoNs = now;
            return;
        }
        if (freeIdx < 0 && g_playingTracks[i].track == nullptr) {
            freeIdx = static_cast<int>(i);
        }
    }
    if (freeIdx >= 0) {
        g_playingTracks[freeIdx] = TrackEntry{track, now};
    }
}

void removeTrack(void* track) {
    if (!track) return;
    std::lock_guard<std::mutex> lk(g_trackMu);
    for (size_t i = 0; i < kMaxTracked; ++i) {
        if (g_playingTracks[i].track == track) {
            g_playingTracks[i].track = nullptr;
            g_playingTracks[i].startedMonoNs = 0;
            return;
        }
    }
}

void maybeTriggerNativeFlush(void* track, bool removeEntry, const char* reason) {
    const SyncSnapshot sync = hyperairplay::readSyncShm(g_appShm);
    if (!sync.active || sync.timestampOffsetMs <= 0) {
        if (removeEntry) removeTrack(track);
        return;
    }
    if (!isMediaAudioTrack(track)) return;

    int64_t startedAt = 0;
    int otherCount = 0;
    const int64_t now = monoNowNs();
    {
        std::lock_guard<std::mutex> lk(g_trackMu);
        for (size_t i = 0; i < kMaxTracked; ++i) {
            if (g_playingTracks[i].track == track) {
                startedAt = g_playingTracks[i].startedMonoNs;
                if (removeEntry) {
                    g_playingTracks[i].track = nullptr;
                    g_playingTracks[i].startedMonoNs = 0;
                } else {
                    g_playingTracks[i].startedMonoNs = now;
                }
            } else if (g_playingTracks[i].track != nullptr) {
                ++otherCount;
            }
        }
    }
    if (startedAt <= 0 || otherCount > 0) return;
    if ((now - startedAt) < kMinPlayDurationForFlushNs) return;

    int64_t prev = g_lastFlushSentNs.load(std::memory_order_relaxed);
    if ((now - prev) < kFlushDebounceNs) return;
    if (!g_lastFlushSentNs.compare_exchange_strong(prev, now, std::memory_order_acq_rel)) return;

    if (g_appFlushFd >= 0) {
        const uint64_t one = 1;
        const ssize_t w = ::write(g_appFlushFd, &one, sizeof(one));
        if (w < 0 && errno != EAGAIN) {
            LOGW("[%s] native flush eventfd write failed (%s): errno=%d",
                 g_appProcessName.c_str(), reason, errno);
        }
    }
}

// ── Hook implementations ────────────────────────────────────────────

int32_t hookRuntimeGetTimestamp(void* self, AndroidAudioTimestamp* ts) {
    const int32_t rc = g_origRuntimeGetTimestamp(self, ts);
    if (rc != 0 || !ts) return rc;
    const SyncSnapshot sync = hyperairplay::readSyncShm(g_appShm);
    if (!sync.active || sync.timestampOffsetMs <= 0) return rc;
    if (!isMediaAudioTrack(self)) return rc;
    addTimespecNs(ts->mTime, sync.timestampOffsetMs * 1000000LL);
    if (!g_loggedFirstTsHit.exchange(true, std::memory_order_relaxed)) {
        LOGI("[%s] AudioTrack::getTimestamp(AudioTimestamp&) shifted +%lldms",
             g_appProcessName.c_str(), static_cast<long long>(sync.timestampOffsetMs));
    }
    return rc;
}

int32_t hookAaudioGetExtTimestamp(void* self, AndroidExtendedTimestamp* ts) {
    const int32_t rc = g_origAaudioGetExtTimestamp(self, ts);
    if (rc != 0 || !ts) return rc;
    const SyncSnapshot sync = hyperairplay::readSyncShm(g_appShm);
    if (!sync.active || sync.timestampOffsetMs <= 0) return rc;
    if (!isMediaAudioTrack(self)) return rc;
    const int64_t offsetNs = sync.timestampOffsetMs * 1000000LL;
    // Shift SERVER(1), KERNEL(2), SERVER_LASTKERNEL(3), KERNEL_LASTKERNEL(4) when valid (> 0).
    for (int loc = 1; loc < AndroidExtendedTimestamp::kLocationMax; ++loc) {
        if (ts->mTimeNs[loc] > 0) {
            ts->mTimeNs[loc] += offsetNs;
        }
    }
    if (!g_loggedFirstExtTsHit.exchange(true, std::memory_order_relaxed)) {
        LOGI("[%s] AudioTrack::getTimestamp(ExtendedTimestamp*) [AAudio] shifted +%lldms",
             g_appProcessName.c_str(), static_cast<long long>(sync.timestampOffsetMs));
    }
    return rc;
}

uint32_t hookRuntimeLatency(void* self) {
    const uint32_t orig = g_origRuntimeLatency(self);
    const SyncSnapshot sync = hyperairplay::readSyncShm(g_appShm);
    if (!sync.active || (sync.outputLatencyMs <= 0 && sync.timestampOffsetMs <= 0)) return orig;
    if (!isMediaAudioTrack(self)) return orig;
    const int64_t outLat = sync.outputLatencyMs > 0 ? sync.outputLatencyMs : sync.timestampOffsetMs;
    uint32_t compensated = orig;
    if (g_fnGetBufferSizeInFrames && g_fnGetSampleRate) {
        const size_t bufFrames = g_fnGetBufferSizeInFrames(self);
        const uint32_t sr = g_fnGetSampleRate(self);
        if (bufFrames > 0 && sr > 0) {
            const uint64_t trackBufMs = (static_cast<uint64_t>(bufFrames) * 1000ULL) / static_cast<uint64_t>(sr);
            compensated = static_cast<uint32_t>(trackBufMs + static_cast<uint64_t>(outLat));
        } else {
            compensated = orig + static_cast<uint32_t>(sync.timestampOffsetMs);
        }
    } else {
        compensated = orig + static_cast<uint32_t>(sync.timestampOffsetMs);
    }
    if (!g_loggedFirstLatHit.exchange(true, std::memory_order_relaxed)) {
        LOGI("[%s] AudioTrack::latency() hooked (%u -> %ums)",
             g_appProcessName.c_str(), orig, compensated);
    }
    return compensated;
}

int32_t hookRuntimeGetOutputLatency(uint32_t* latency, int32_t streamType) {
    const int32_t rc = g_origRuntimeGetOutputLatency(latency, streamType);
    if (rc != 0 || !latency) return rc;
    if (streamType != kAudioStreamMusic && streamType != kAudioStreamDefault) return rc;
    const SyncSnapshot sync = hyperairplay::readSyncShm(g_appShm);
    if (!sync.active || sync.outputLatencyMs <= 0) return rc;
    *latency = static_cast<uint32_t>(sync.outputLatencyMs);
    return rc;
}

int32_t hookWilhelmGetPosition(void* self, uint32_t* position) {
    const int32_t rc = g_origWilhelmGetPosition(self, position);
    if (rc != 0 || !position) return rc;
    const SyncSnapshot sync = hyperairplay::readSyncShm(g_appShm);
    if (!sync.active || sync.outputLatencyMs <= 0) return rc;
    if (!isMediaAudioTrack(self)) return rc;
    const uint32_t sr = g_fnGetSampleRate ? g_fnGetSampleRate(self) : 44100u;
    if (sr == 0) return rc;
    const uint64_t lagFrames = (static_cast<uint64_t>(sync.outputLatencyMs) * static_cast<uint64_t>(sr)) / 1000ULL;
    const uint32_t rawPos = *position;
    *position = (static_cast<uint64_t>(rawPos) > lagFrames) ? static_cast<uint32_t>(rawPos - lagFrames) : 0u;
    if (!g_loggedFirstPosHit.exchange(true, std::memory_order_relaxed)) {
        LOGI("[%s] AudioTrack::getPosition() [OpenSL ES] shifted -%lldms (-%llu frames @%uHz)",
             g_appProcessName.c_str(), static_cast<long long>(sync.outputLatencyMs),
             static_cast<unsigned long long>(lagFrames), sr);
    }
    return rc;
}

int32_t hookRuntimeStart(void* self) {
    const int32_t rc = g_origRuntimeStart(self);
    if (rc == 0) recordTrackStarted(self);
    return rc;
}
void hookRuntimePause(void* self) {
    maybeTriggerNativeFlush(self, true, "java_pause");
    g_origRuntimePause(self);
}
void hookRuntimeFlush(void* self) {
    maybeTriggerNativeFlush(self, false, "java_flush");
    g_origRuntimeFlush(self);
}
void hookRuntimeStop(void* self) {
    removeTrack(self);
    g_origRuntimeStop(self);
}

int32_t hookAaudioStart(void* self) {
    const int32_t rc = g_origAaudioStart(self);
    if (rc == 0) recordTrackStarted(self);
    return rc;
}
void hookAaudioPause(void* self) {
    maybeTriggerNativeFlush(self, true, "aaudio_pause");
    g_origAaudioPause(self);
}
void hookAaudioFlush(void* self) {
    maybeTriggerNativeFlush(self, false, "aaudio_flush");
    g_origAaudioFlush(self);
}
void hookAaudioStop(void* self) {
    removeTrack(self);
    g_origAaudioStop(self);
}

int32_t hookWilhelmStart(void* self) {
    const int32_t rc = g_origWilhelmStart(self);
    if (rc == 0) recordTrackStarted(self);
    return rc;
}
void hookWilhelmFlush(void* self) {
    maybeTriggerNativeFlush(self, false, "opensl_flush");
    g_origWilhelmFlush(self);
}
void hookWilhelmStop(void* self) {
    maybeTriggerNativeFlush(self, true, "opensl_stop");
    g_origWilhelmStop(self);
}

struct MappedLib {
    dev_t dev = 0;
    ino_t inode = 0;
    bool found = false;
};

bool endsWith(const std::string& s, const char* suffix) {
    const size_t slen = std::strlen(suffix);
    return s.size() >= slen && s.compare(s.size() - slen, slen, suffix) == 0;
}

void findMappedLibs(MappedLib& runtimeLib, MappedLib& aaudioLib, MappedLib& wilhelmLib) {
    FILE* f = std::fopen("/proc/self/maps", "r");
    if (!f) return;
    char line[512];
    while (std::fgets(line, sizeof(line), f)) {
        unsigned long start = 0, end = 0, offset = 0, inode = 0;
        unsigned int devMajor = 0, devMinor = 0;
        char perms[8]{};
        int pathIdx = 0;
        if (std::sscanf(line, "%lx-%lx %7s %lx %x:%x %lu %n",
                        &start, &end, perms, &offset, &devMajor, &devMinor, &inode, &pathIdx) < 7) {
            continue;
        }
        if (pathIdx <= 0) continue;
        std::string path(line + pathIdx);
        while (!path.empty() && (path.back() == '\n' || path.back() == '\r')) path.pop_back();
        const dev_t dev = makedev(devMajor, devMinor);
        if (!runtimeLib.found && endsWith(path, "/libandroid_runtime.so")) {
            runtimeLib = {dev, static_cast<ino_t>(inode), true};
        } else if (!aaudioLib.found &&
                   (endsWith(path, "/libaaudio_internal.so") ||
                    endsWith(path, "/libaaudio_internal_legacy.so"))) {
            aaudioLib = {dev, static_cast<ino_t>(inode), true};
        } else if (!wilhelmLib.found && endsWith(path, "/libwilhelm.so")) {
            wilhelmLib = {dev, static_cast<ino_t>(inode), true};
        }
    }
    std::fclose(f);
}

// Android 17+ (API 37): AudioTrack became polymorphic (AudioTrack / AudioTrackMmap), so
// libandroid_runtime.so dispatches getTimestamp/latency/start/pause/flush/stop via
// _ZTVN7android10AudioTrackE instead of PLT. Patch matched vtable slots in-place (PAC & CFI-vcall safe).
int patchAudioTrackVtableIfNeeded() {
    if (g_origRuntimeGetTimestamp != nullptr || !g_audioTrackVtable || !g_symGetTimestamp) {
        return 0;
    }
    struct SlotPatch {
        void* target;
        void* replacement;
        void** origOut;
        int matchedIdx;
    };
    SlotPatch patches[] = {
        {g_symGetTimestamp, reinterpret_cast<void*>(hookRuntimeGetTimestamp), reinterpret_cast<void**>(&g_origRuntimeGetTimestamp), -1},
        {g_symLatency, reinterpret_cast<void*>(hookRuntimeLatency), reinterpret_cast<void**>(&g_origRuntimeLatency), -1},
        {g_symStart, reinterpret_cast<void*>(hookRuntimeStart), reinterpret_cast<void**>(&g_origRuntimeStart), -1},
        {g_symPause, reinterpret_cast<void*>(hookRuntimePause), reinterpret_cast<void**>(&g_origRuntimePause), -1},
        {g_symFlush, reinterpret_cast<void*>(hookRuntimeFlush), reinterpret_cast<void**>(&g_origRuntimeFlush), -1},
        {g_symStop, reinterpret_cast<void*>(hookRuntimeStop), reinterpret_cast<void**>(&g_origRuntimeStop), -1},
    };
    constexpr int kScanEntries = 72; // 576 bytes covers _ZTVN7android10AudioTrackE (544 bytes on API 37)
    int foundCount = 0;
    for (int i = 0; i < kScanEntries; ++i) {
        void* entry = g_audioTrackVtable[i];
        for (auto& p : patches) {
            if (p.target && p.matchedIdx < 0 && entry == p.target) {
                p.matchedIdx = i;
                ++foundCount;
            }
        }
    }
    if (foundCount == 0) return 0;

    const long pageSize = ::sysconf(_SC_PAGESIZE);
    if (pageSize <= 0) return 0;
    const uintptr_t startAddr = reinterpret_cast<uintptr_t>(g_audioTrackVtable);
    const uintptr_t endAddr = startAddr + sizeof(void*) * kScanEntries;
    const uintptr_t pageStart = startAddr & ~static_cast<uintptr_t>(pageSize - 1);
    const size_t pageSpan = ((endAddr - pageStart + static_cast<size_t>(pageSize) - 1) / static_cast<size_t>(pageSize))
        * static_cast<size_t>(pageSize);

    if (::mprotect(reinterpret_cast<void*>(pageStart), pageSpan, PROT_READ | PROT_WRITE) != 0) {
        LOGW("[%s] mprotect AudioTrack vtable RW failed: errno=%d", g_appProcessName.c_str(), errno);
        return 0;
    }
    int patched = 0;
    for (auto& p : patches) {
        if (p.matchedIdx >= 0) {
            *p.origOut = g_audioTrackVtable[p.matchedIdx];
            g_audioTrackVtable[p.matchedIdx] = p.replacement;
            ++patched;
        }
    }
    ::mprotect(reinterpret_cast<void*>(pageStart), pageSpan, PROT_READ);
    return patched;
}

class HyperAirPlayZygiskModule : public zygisk::ModuleBase {
public:
    void onLoad(zygisk::Api* api, JNIEnv* env) override {
        api_ = api;
        env_ = env;
    }

    void preServerSpecialize(zygisk::ServerSpecializeArgs* /* args */) override {
        api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
    }

    void preAppSpecialize(zygisk::AppSpecializeArgs* args) override {
        const uint32_t uid = static_cast<uint32_t>(args->uid);
        std::string proc;
        if (args->nice_name && env_) {
            const char* s = env_->GetStringUTFChars(args->nice_name, nullptr);
            if (s) {
                proc = s;
                env_->ReleaseStringUTFChars(args->nice_name, s);
            }
        }
        g_appProcessName = proc;

        // Skip core system services (UID < 10000), com.milink.service, denylist apps, and GMS Play Integrity.
        const uint32_t appId = uid % 100000u;
        const bool onDenyList = (api_->getFlags() & zygisk::StateFlag::PROCESS_ON_DENYLIST) != 0;
        if (appId < 10000u || onDenyList ||
            proc == "com.milink.service" || proc.rfind("com.milink.", 0) == 0 ||
            proc == "com.google.android.gms.unstable") {
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }

        const bool isCompanion = (proc == "com.hyperairplay" || proc.rfind("com.hyperairplay:", 0) == 0);
        const int sock = api_->connectCompanion();
        if (sock < 0) {
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }

        const uint8_t role = isCompanion ? kRoleCompanionWriter : kRoleAppReader;
        int shmFd = -1;
        int flushFd = -1;
        const bool ok = (::write(sock, &role, 1) == 1) && recvFds(sock, shmFd, flushFd);
        ::close(sock);

        if (!ok || shmFd < 0 || flushFd < 0) {
            if (shmFd >= 0) ::close(shmFd);
            if (flushFd >= 0) ::close(flushFd);
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }

        if (isCompanion) {
            // Map shared state RW here in preAppSpecialize (privileged zygote context) and
            // close shmFd immediately so SELinux Enforcing never denies mmap() in untrusted_app.
            void* mappedRw = ::mmap(nullptr, 4096, PROT_READ | PROT_WRITE, MAP_SHARED, shmFd, 0);
            ::close(shmFd);
            if (mappedRw == MAP_FAILED) {
                ::close(flushFd);
                api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
                return;
            }
            isCompanionApp_ = true;
            companionShmPtr_ = mappedRw;
            companionFlushFd_ = flushFd;
            api_->exemptFd(flushFd);
            return;
        }

        // Map shared state read-only right here in preAppSpecialize (while still in zygote
        // context) and close shmFd immediately so no shm FD leaks into the app sandbox.
        void* mapped = ::mmap(nullptr, 4096, PROT_READ, MAP_SHARED, shmFd, 0);
        ::close(shmFd);
        if (mapped == MAP_FAILED) {
            ::close(flushFd);
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }
        g_appShm = reinterpret_cast<const SyncShmState*>(mapped);
        g_appFlushFd = flushFd;
        api_->exemptFd(flushFd);

        // Resolve libaudioclient.so helper & vtable symbols here in preAppSpecialize (zygote's
        // default linker namespace) before app namespace isolation blocks private libs.
        void* audioClient = ::dlopen("libaudioclient.so", RTLD_NOW | RTLD_NOLOAD);
        if (audioClient) {
            g_fnStreamType = reinterpret_cast<FnStreamType>(
                ::dlsym(audioClient, "_ZNK7android10AudioTrack10streamTypeEv"));
            g_fnGetSampleRate = reinterpret_cast<FnGetSampleRate>(
                ::dlsym(audioClient, "_ZNK7android10AudioTrack13getSampleRateEv"));
            g_fnGetBufferSizeInFrames = reinterpret_cast<FnGetBufferSizeInFrames>(
                ::dlsym(audioClient, "_ZN7android10AudioTrack21getBufferSizeInFramesEv"));
            g_audioTrackVtable = reinterpret_cast<void**>(
                ::dlsym(audioClient, "_ZTVN7android10AudioTrackE"));
            g_symGetTimestamp = ::dlsym(audioClient, "_ZN7android10AudioTrack12getTimestampERNS_14AudioTimestampE");
            g_symLatency = ::dlsym(audioClient, "_ZN7android10AudioTrack7latencyEv");
            g_symStart = ::dlsym(audioClient, "_ZN7android10AudioTrack5startEv");
            g_symPause = ::dlsym(audioClient, "_ZN7android10AudioTrack5pauseEv");
            g_symFlush = ::dlsym(audioClient, "_ZN7android10AudioTrack5flushEv");
            g_symStop = ::dlsym(audioClient, "_ZN7android10AudioTrack4stopEv");
        }
        shouldHookApp_ = true;
    }

    void postAppSpecialize(const zygisk::AppSpecializeArgs* /* args */) override {
        if (isCompanionApp_) {
            char buf[32];
            std::snprintf(buf, sizeof(buf), "%" PRIxPTR, reinterpret_cast<uintptr_t>(companionShmPtr_));
            ::setenv(hyperairplay::kEnvShmAddr, buf, 1);
            std::snprintf(buf, sizeof(buf), "%d", companionFlushFd_);
            ::setenv(hyperairplay::kEnvFlushFd, buf, 1);
            LOGI("Exported pre-mapped Zygisk shm (%p) & flush FD (%d) into com.hyperairplay",
                 companionShmPtr_, companionFlushFd_);
            // No hooks needed in com.hyperairplay itself (keeps calibrator & clap test unhooked).
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }

        if (!shouldHookApp_) return;

        // Load public NDK audio facades so their DT_NEEDED system backends
        // (libaaudio_internal.so, libwilhelm.so) are mapped before PLT hooking.
        ::dlopen("libaaudio.so", RTLD_NOW);
        ::dlopen("libOpenSLES.so", RTLD_NOW);

        MappedLib runtimeLib{}, aaudioLib{}, wilhelmLib{};
        findMappedLibs(runtimeLib, aaudioLib, wilhelmLib);

        int regCount = 0;
        if (runtimeLib.found) {
            api_->pltHookRegister(runtimeLib.dev, runtimeLib.inode,
                                  "_ZN7android10AudioTrack12getTimestampERNS_14AudioTimestampE",
                                  reinterpret_cast<void*>(hookRuntimeGetTimestamp),
                                  reinterpret_cast<void**>(&g_origRuntimeGetTimestamp));
            api_->pltHookRegister(runtimeLib.dev, runtimeLib.inode,
                                  "_ZN7android10AudioTrack7latencyEv",
                                  reinterpret_cast<void*>(hookRuntimeLatency),
                                  reinterpret_cast<void**>(&g_origRuntimeLatency));
            api_->pltHookRegister(runtimeLib.dev, runtimeLib.inode,
                                  "_ZN7android11AudioSystem16getOutputLatencyEPj19audio_stream_type_t",
                                  reinterpret_cast<void*>(hookRuntimeGetOutputLatency),
                                  reinterpret_cast<void**>(&g_origRuntimeGetOutputLatency));
            api_->pltHookRegister(runtimeLib.dev, runtimeLib.inode,
                                  "_ZN7android10AudioTrack5startEv",
                                  reinterpret_cast<void*>(hookRuntimeStart),
                                  reinterpret_cast<void**>(&g_origRuntimeStart));
            api_->pltHookRegister(runtimeLib.dev, runtimeLib.inode,
                                  "_ZN7android10AudioTrack5pauseEv",
                                  reinterpret_cast<void*>(hookRuntimePause),
                                  reinterpret_cast<void**>(&g_origRuntimePause));
            api_->pltHookRegister(runtimeLib.dev, runtimeLib.inode,
                                  "_ZN7android10AudioTrack5flushEv",
                                  reinterpret_cast<void*>(hookRuntimeFlush),
                                  reinterpret_cast<void**>(&g_origRuntimeFlush));
            api_->pltHookRegister(runtimeLib.dev, runtimeLib.inode,
                                  "_ZN7android10AudioTrack4stopEv",
                                  reinterpret_cast<void*>(hookRuntimeStop),
                                  reinterpret_cast<void**>(&g_origRuntimeStop));
            ++regCount;
        }
        if (aaudioLib.found) {
            api_->pltHookRegister(aaudioLib.dev, aaudioLib.inode,
                                  "_ZN7android10AudioTrack12getTimestampEPNS_17ExtendedTimestampE",
                                  reinterpret_cast<void*>(hookAaudioGetExtTimestamp),
                                  reinterpret_cast<void**>(&g_origAaudioGetExtTimestamp));
            api_->pltHookRegister(aaudioLib.dev, aaudioLib.inode,
                                  "_ZN7android10AudioTrack5startEv",
                                  reinterpret_cast<void*>(hookAaudioStart),
                                  reinterpret_cast<void**>(&g_origAaudioStart));
            api_->pltHookRegister(aaudioLib.dev, aaudioLib.inode,
                                  "_ZN7android10AudioTrack5pauseEv",
                                  reinterpret_cast<void*>(hookAaudioPause),
                                  reinterpret_cast<void**>(&g_origAaudioPause));
            api_->pltHookRegister(aaudioLib.dev, aaudioLib.inode,
                                  "_ZN7android10AudioTrack5flushEv",
                                  reinterpret_cast<void*>(hookAaudioFlush),
                                  reinterpret_cast<void**>(&g_origAaudioFlush));
            api_->pltHookRegister(aaudioLib.dev, aaudioLib.inode,
                                  "_ZN7android10AudioTrack4stopEv",
                                  reinterpret_cast<void*>(hookAaudioStop),
                                  reinterpret_cast<void**>(&g_origAaudioStop));
            ++regCount;
        }
        if (wilhelmLib.found) {
            api_->pltHookRegister(wilhelmLib.dev, wilhelmLib.inode,
                                  "_ZN7android10AudioTrack11getPositionEPj",
                                  reinterpret_cast<void*>(hookWilhelmGetPosition),
                                  reinterpret_cast<void**>(&g_origWilhelmGetPosition));
            api_->pltHookRegister(wilhelmLib.dev, wilhelmLib.inode,
                                  "_ZN7android10AudioTrack5startEv",
                                  reinterpret_cast<void*>(hookWilhelmStart),
                                  reinterpret_cast<void**>(&g_origWilhelmStart));
            api_->pltHookRegister(wilhelmLib.dev, wilhelmLib.inode,
                                  "_ZN7android10AudioTrack5flushEv",
                                  reinterpret_cast<void*>(hookWilhelmFlush),
                                  reinterpret_cast<void**>(&g_origWilhelmFlush));
            api_->pltHookRegister(wilhelmLib.dev, wilhelmLib.inode,
                                  "_ZN7android10AudioTrack4stopEv",
                                  reinterpret_cast<void*>(hookWilhelmStop),
                                  reinterpret_cast<void**>(&g_origWilhelmStop));
            ++regCount;
        }

        const bool pltOk = (regCount > 0) && api_->pltHookCommit();
        const int vtablePatched = patchAudioTrackVtableIfNeeded();
        if (pltOk || vtablePatched > 0) {
            // Signal Java AvSyncHook (if loaded in this process) to yield so we never double-shift.
            ::setenv(hyperairplay::kEnvNativeAvSyncActive, "1", 1);
            LOGI("[%s] Native A/V sync hooks active (runtime=%d aaudio=%d opensl=%d vtable=%d)",
                 g_appProcessName.c_str(),
                 runtimeLib.found ? 1 : 0,
                 aaudioLib.found ? 1 : 0,
                 wilhelmLib.found ? 1 : 0,
                 vtablePatched);
        } else {
            LOGW("[%s] Hook install failed (regCount=%d vtable=%d), unloading",
                 g_appProcessName.c_str(), regCount, vtablePatched);
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
        }
    }

private:
    zygisk::Api* api_ = nullptr;
    JNIEnv* env_ = nullptr;
    bool isCompanionApp_ = false;
    bool shouldHookApp_ = false;
    void* companionShmPtr_ = nullptr;
    int companionFlushFd_ = -1;
};

} // namespace

REGISTER_ZYGISK_MODULE(HyperAirPlayZygiskModule)
REGISTER_ZYGISK_COMPANION(companionHandler)
