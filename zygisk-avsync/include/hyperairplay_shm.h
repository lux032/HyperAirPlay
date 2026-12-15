#pragma once

#include <atomic>
#include <cstdint>

namespace hyperairplay {

constexpr uint32_t kSyncShmMagic = 0x48415053u; // "HAPS"
constexpr uint32_t kSyncShmVersion = 1u;

// Env var names set by zygisk-avsync inside com.hyperairplay (pre-mapped rw shm pointer + flush eventfd)
// and marker env var set inside hooked app processes so Java AvSyncHook skips double-shifting.
constexpr const char* kEnvShmAddr = "HYPERAIRPLAY_SHM_ADDR";
constexpr const char* kEnvFlushFd = "HYPERAIRPLAY_FLUSH_FD";
constexpr const char* kEnvNativeAvSyncActive = "HYPERAIRPLAY_NATIVE_AVSYNC";

// Lock-free seqlock shared memory page (mapped PROT_READ|PROT_WRITE in com.hyperairplay,
// PROT_READ in every other app process via zygiskd companion memfd).
struct alignas(64) SyncShmState {
    uint32_t magic;
    uint32_t version;
    std::atomic<uint32_t> seq; // even = stable, odd = writer in progress
    uint32_t active;           // 0 = idle, 1 = streaming
    int64_t timestampOffsetMs; // offset added to AudioTrack/AAudio getTimestamp nanoTime
    int64_t outputLatencyMs;   // total E2E output latency (for AudioTrack::latency / OpenSL)
    int64_t updatedMonoNs;     // CLOCK_MONOTONIC timestamp of last publish
};

struct SyncSnapshot {
    bool active = false;
    int64_t timestampOffsetMs = 0;
    int64_t outputLatencyMs = 0;
};

inline void writeSyncShm(SyncShmState* shm, bool active, int64_t tsOffsetMs, int64_t outLatMs, int64_t monoNs) {
    if (!shm) return;
    const uint32_t s = shm->seq.load(std::memory_order_relaxed);
    shm->seq.store(s + 1u, std::memory_order_release);
    shm->magic = kSyncShmMagic;
    shm->version = kSyncShmVersion;
    shm->active = active ? 1u : 0u;
    shm->timestampOffsetMs = active && tsOffsetMs > 0 ? tsOffsetMs : 0;
    shm->outputLatencyMs = active && outLatMs > 0 ? outLatMs : 0;
    shm->updatedMonoNs = monoNs;
    shm->seq.store(s + 2u, std::memory_order_release);
}

inline SyncSnapshot readSyncShm(const SyncShmState* shm) {
    SyncSnapshot out{};
    if (!shm) return out;
    for (int attempt = 0; attempt < 4; ++attempt) {
        const uint32_t s1 = shm->seq.load(std::memory_order_acquire);
        if ((s1 & 1u) != 0u) continue;
        const uint32_t magic = shm->magic;
        const uint32_t ver = shm->version;
        const uint32_t active = shm->active;
        const int64_t tsMs = shm->timestampOffsetMs;
        const int64_t outMs = shm->outputLatencyMs;
        std::atomic_thread_fence(std::memory_order_acquire);
        const uint32_t s2 = shm->seq.load(std::memory_order_relaxed);
        if (s1 == s2) {
            if (magic == kSyncShmMagic && ver == kSyncShmVersion && active != 0u) {
                out.active = true;
                out.timestampOffsetMs = tsMs > 0 ? tsMs : 0;
                out.outputLatencyMs = outMs > 0 ? outMs : out.timestampOffsetMs;
            }
            return out;
        }
    }
    return out;
}

} // namespace hyperairplay
