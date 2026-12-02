/*
 * Vox Machina
 * Copyright (C) 2026 MagosVox
 *
 * This file is part of Vox Machina. Vox Machina is free software: you can
 * redistribute it and/or modify it under the terms of the GNU General
 * Public License, version 3 only, as published by the Free Software
 * Foundation, with the additional terms and the additional permission in
 * ADDITIONAL-TERMS.md.
 *
 * Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

/**
 * aaudio_sink.cpp — Vox Machina Penitent native AAudio sink implementation.
 *
 * Namespace: voxmachina::heretical::aaudio
 *
 * FIDELITY DISCLAIMER: see aaudio_sink.h.  Every comment in this
 * file that describes what the Engine delivers has been audited against what
 * the code can actually witness.  No fidelity claim in comments exceeds what
 * the implementation proves.
 */

#include "aaudio_sink.h"

#include <cerrno>
#include <chrono>
#include <cstring>      // memset, memcpy
#include <ctime>        // clock_gettime
#include <mutex>        // route-outcome cache guard
#include <pthread.h>    // pthread_setname_np (thread naming)

#ifndef VOX_AAUDIO_HOST_TEST
#  include <android/log.h>
#  include <dlfcn.h>   // dlsym(RTLD_DEFAULT, …) — runtime resolve of API-34 getHardware* witnesses
#  define LOG_TAG "AAudioSink"
#  define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#  define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#  define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#else
// Host-GTest build: logging is a no-op.
#  include <cstdio>
#  define LOGI(...) static_cast<void>(0)
#  define LOGW(...) static_cast<void>(0)
#  define LOGE(...) static_cast<void>(0)
#endif

namespace voxmachina {
namespace heretical {
namespace aaudio {

// ---------------------------------------------------------------------------
// Thread-local error channel (own thread_local error channel).
// One slot per thread; survives across open/close cycles on the same thread.
// ---------------------------------------------------------------------------
thread_local aaudio_result_t tls_lastError = AAUDIO_OK;

// ---------------------------------------------------------------------------
// Thread-local discovered-rate channel.
//
// WHY handle-INDEPENDENT: on a total-miss (every mode declined on format OR rate),
// the AAudioSink object is deleted and the handle is 0 before Kotlin reads back.
// A handle-keyed SinkRegistry().Acquire(0) returns nullptr → getter returns 0 →
// the rate vanishes → blind CODEC_FALLBACK.  Using thread_local avoids this: the
// value lives on the calling thread's TLS slot, independent of the sink lifetime.
// This mirrors the existing `tls_lastError` / `nativeGetSynchronousOpenError()`
// idiom (aaudio_sink_jni.cpp:427-439) exactly.
//
// SEMANTICS:
//   0  = no rate was declined OR a hard open/builder failure (CODEC_FALLBACK sentinel).
//   >0 = the realized sample rate of the last mode that was declined on rate-mismatch.
//        Non-zero IS the "rate was declined" flag; Kotlin maps it to RATE_NOT_HONORED
//        + discoveredRealizedRateHz.
//
// SET: at open() entry reset to 0; written when the in-loop rate gate fires (AFTER
//      format-match, BEFORE break) with `realizedSampleRate_` of that mode.
// READ: by nativeGetLastDeclinedRealizedRate() (handle-independent JNI getter) after
//       nativeOpen() returns 0 — the sink is gone, the TLS value survives.
// ---------------------------------------------------------------------------
thread_local int32_t tls_lastDeclinedRealizedRate = 0;

void AAudioSink::setLastError(aaudio_result_t code) noexcept {
    tls_lastError = code;
}

aaudio_result_t AAudioSink::getLastError() noexcept {
    return tls_lastError;
}

int32_t AAudioSink::getLastDeclinedRealizedRate() noexcept {
    return tls_lastDeclinedRealizedRate;
}

// ---------------------------------------------------------------------------
// Route-outcome cache.
//
// WHY: the sequenced [EXCLUSIVE, SHARED] petition costs up to two native
// open/close pairs per track-start on a non-bypassing device (EXCLUSIVE
// open → mismatch → close → SHARED open).  This codebase carries a prior
// AudioTrack-leak / NO_MEMORY lineage, so paying
// that open/close tax on every track-start of a stable route is exactly the
// churn that lineage warns against.  Once a route's winning mode is known for
// the session, track 2+ skips straight to it.
//
// KEY: (deviceId, sourceRate, sourceFormat) — the petition inputs that decide
// the outcome.  channelCount is fixed (stereo) on this path; rate/format/device
// fully determine which sharing mode the HAL will grant.
//
// SCOPE: process-static, process-lifetime.  The cache persists across sessions
// for the life of the process; it is cleared by resetRouteCache() (the
// mid-session-route-change demotion path) OR automatically by the last-seen-deviceId guard below
// whenever the petitioned deviceId changes.
//
// MIS-ROUTE GUARD (deviceId is NOT stable across re-plug — AudioDeviceInfo.getId()
// is reassigned per attach; the codebase already knows this, HereticalSessionFactory
// pins by productName not id).  A reused id could otherwise return a stale entry for
// a DIFFERENT physical device.  guardDeviceIdRouteCache() flushes the WHOLE table the
// moment a different deviceId is petitioned, so an id-changed re-plug can never return
// a stale-device hit.  The narrow residual — a re-plug that reuses the SAME numeric id
// for a different physical device — does not change deviceId, so this guard cannot see
// it; that case is structurally the session-boundary's to clear (resetRouteCache
// on route change).  A stable productName-hash key is not used:
// productName is not plumbed into the native sink (only deviceId is), so threading it
// would widen the JNI/constructor/factory signatures beyond the C++-side scope of the native sink.
//
// CACHED OUTCOME: which sharing mode (if any) realized the requested format.
// "Neither" records that NO mode realized the requested format+rate — the petition
// will decline to heretical without re-paying the open/close tax.  The cached
// winner is a mode that passed BOTH format AND rate (native gates rate per-mode), so a
// cached Exclusive/Shared is a TRUE winner — not a format-only candidate Kotlin later kills.
// ---------------------------------------------------------------------------
namespace {

enum class RouteMode : int8_t {
    Unknown   = -1,  // not yet probed this session
    Neither   =  0,  // no mode realized the requested format → decline to heretical
    Exclusive =  1,  // EXCLUSIVE realized the requested format
    Shared    =  2,  // SHARED realized the requested format
};

struct RouteKey {
    int32_t         deviceId;
    int32_t         sourceRate;
    aaudio_format_t sourceFormat;
    bool operator==(const RouteKey& o) const noexcept {
        return deviceId == o.deviceId
            && sourceRate == o.sourceRate
            && sourceFormat == o.sourceFormat;
    }
};

struct RouteEntry {
    RouteKey  key;
    RouteMode mode;
};

// Small fixed table — a session touches a handful of (rate, format) tuples per
// device.  Linear scan is trivially cheap and allocation-free (no churn under
// the prior-leak lineage's discipline).
constexpr size_t kRouteCacheCap = 16;
std::mutex   g_routeCacheMutex;
RouteEntry   g_routeCache[kRouteCacheCap];
size_t       g_routeCacheCount = 0;
// Sentinel below any valid AudioDeviceInfo.getId() (ids are > 0; PE2 forbids 0).
constexpr int32_t kNoDeviceId = -1;
int32_t      g_lastSeenDeviceId = kNoDeviceId;

// Mis-route guard: flush the WHOLE table whenever the petitioned deviceId differs
// from the last one seen.  An id-changed re-plug therefore cannot return a stale
// entry that belonged to a different physical device.  Must be called under the
// route-cache mutex (it is, via the public guard wrapper below).
void guardDeviceIdRouteCacheLocked(int32_t deviceId) noexcept {
    if (deviceId != g_lastSeenDeviceId) {
        g_routeCacheCount  = 0;
        g_lastSeenDeviceId = deviceId;
    }
}

// [[maybe_unused]]: these three are called ONLY from the device-gated open() body
// (#ifndef VOX_AAUDIO_HOST_TEST).  In the host-GTest stub build open() returns early,
// so the anon-namespace helpers are unreferenced there — the attribute silences
// -Wunused-function under the host harness's -Werror without weakening the device build.
[[maybe_unused]] void guardDeviceIdRouteCache(int32_t deviceId) noexcept {
    std::lock_guard<std::mutex> lk(g_routeCacheMutex);
    guardDeviceIdRouteCacheLocked(deviceId);
}

[[maybe_unused]] RouteMode lookupRouteMode(const RouteKey& key) noexcept {
    std::lock_guard<std::mutex> lk(g_routeCacheMutex);
    for (size_t i = 0; i < g_routeCacheCount; ++i) {
        if (g_routeCache[i].key == key) return g_routeCache[i].mode;
    }
    return RouteMode::Unknown;
}

[[maybe_unused]] void storeRouteMode(const RouteKey& key, RouteMode mode) noexcept {
    std::lock_guard<std::mutex> lk(g_routeCacheMutex);
    for (size_t i = 0; i < g_routeCacheCount; ++i) {
        if (g_routeCache[i].key == key) { g_routeCache[i].mode = mode; return; }
    }
    if (g_routeCacheCount < kRouteCacheCap) {
        g_routeCache[g_routeCacheCount++] = RouteEntry{key, mode};
    }
    // Table full (>16 distinct route tuples in one session — not expected):
    // silently skip caching this tuple.  Correctness is unaffected (a cache
    // miss simply re-pays the open/close tax); no eviction churn is introduced.
}

}  // namespace

void AAudioSink::resetRouteCache() noexcept {
    std::lock_guard<std::mutex> lk(g_routeCacheMutex);
    g_routeCacheCount  = 0;
    g_lastSeenDeviceId = kNoDeviceId;  // next petition re-arms the deviceId guard
}

// ---------------------------------------------------------------------------
// Construction
// ---------------------------------------------------------------------------

AAudioSink::AAudioSink(int32_t sampleRate,
                       aaudio_format_t format,
                       int32_t channelCount,
                       int32_t deviceId,
                       int32_t originDepthBits) noexcept
    : requestedSampleRate_(sampleRate)
    , requestedFormat_(format)
    , channelCount_(channelCount)
    , deviceId_(deviceId)
    , lumOriginDepthBits_(originDepthBits >= 2 && originDepthBits <= 32 ? originDepthBits : 0)
{}

AAudioSink::~AAudioSink() {
    // Ensure close() has run before destruction (HandleRegistry::Destroy
    // acquires the entry mutex and deletes us — close() should have been
    // called first by the session layer, but guard defensively).
    if (!closing_.load(std::memory_order_acquire)) {
        close();
    }
}

int64_t AAudioSink::nowMs() noexcept {
    struct timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000
         + static_cast<int64_t>(ts.tv_nsec) / 1000000;
}

// ---------------------------------------------------------------------------
// open()
// ---------------------------------------------------------------------------

aaudio_result_t AAudioSink::open() {
#ifdef VOX_AAUDIO_HOST_TEST
    // Host-GTest: open() is not called in host tests (only device-independent
    // logic is exercised).  Return OK to satisfy any stub caller.
    return AAUDIO_OK;
#else
    if (streamOpen_.load(std::memory_order_acquire)) {
        LOGW("open() called on already-open sink — ignoring");
        return AAUDIO_OK;
    }
    if (closing_.load(std::memory_order_acquire)) {
        LOGE("open() called on closing sink");
        return -1;  // AAUDIO_ERROR_INVALID_STATE not defined in all NDK revisions
    }

    // Reset TLS discovered-rate at open() entry (before any mode attempt).
    // A fresh open() must not carry a stale rate from a previous call on this thread.
    tls_lastDeclinedRealizedRate = 0;

    // Reset realized members to construction defaults BEFORE the cache lookup / retry loop.
    // A reopened sink whose route cached 'Neither' early-returns without entering the retry
    // loop; without this reset it would expose realized* left over from a prior probe (the
    // hard-decline contract requires realizedSampleRate_ == 0 so the heretical fallback uses
    // CODEC_FALLBACK, not a stale rate). Values mirror the header initializers exactly.
    realizedSharingMode_ = AAUDIO_SHARING_MODE_SHARED;   // header default
    realizedSampleRate_  = 0;                            // header default (hard-decline sentinel)
    realizedFormat_      = AAUDIO_FORMAT_INVALID;        // header default

    // --- Sequenced [EXCLUSIVE, SHARED] native petition ---
    //
    // Penitent presents the source rate + concrete format and petitions the output to accept
    // it untouched, trying the STRONGEST acceptance first: EXCLUSIVE (native rate PLUS provable
    // mixer-bypass where the firmware grants it), then SHARED (native rate, mixer in path but
    // firmware-carried on a DTA/DAPS device).  SEQUENCE — do not drop
    // EXCLUSIVE; where it succeeds it is the strongest path.
    //
    // NATIVE owns BOTH the FORMAT and the RATE half of the witness gate, per-mode (accept iff rate AND
    // format per mode).  An
    // attempt is a MISS when the open fails, the realized format diverges from requestedFormat_,
    // OR (the rate gate just below the format gate) the realized rate diverges from
    // requestedSampleRate_ — close it and try the next mode.  The posture/tier decision is KOTLIN's
    // (Granted vs Native from the winning sharing mode).  framesPerBurst<32-style constraints are
    // an EXCLUSIVE/MMAP property, not SHARED — LOW_LATENCY is retained on BOTH tiers (matches the
    // Flick reference).
    //
    // CACHE: consult the process-lifetime per-route outcome first (avoids relatch churn).
    // Once a route's winning mode is known, skip straight to it instead of re-paying the full
    // EXCLUSIVE open/close tax every track-start.
    // Mis-route guard FIRST: if the petitioned deviceId differs from the last one seen, the whole
    // table is flushed before any lookup — a reused/changed id cannot return a stale-device hit.
    guardDeviceIdRouteCache(deviceId_);
    const RouteKey routeKey{deviceId_, requestedSampleRate_, requestedFormat_};
    const RouteMode cachedMode = lookupRouteMode(routeKey);

    // Build the [EXCLUSIVE, SHARED] attempt order, honouring any cached winning mode.
    //
    // A cached Exclusive/Shared hit puts the CACHED mode FIRST but still appends the OTHER mode as a
    // fallback — so a stale hit (the cached mode now misses, e.g. the HAL's grant changed) degrades
    // to a full sequenced probe rather than declining to heretical AND poisoning the cache 'Neither'.
    // (storeRouteMode below overwrites the entry with whatever actually wins this open.)
    // A cached Neither still early-returns: no mode realized the format last time on this exact route.
    aaudio_sharing_mode_t attempts[2];
    int                   attemptCount = 0;
    if (cachedMode == RouteMode::Exclusive) {
        attempts[attemptCount++] = AAUDIO_SHARING_MODE_EXCLUSIVE;
        attempts[attemptCount++] = AAUDIO_SHARING_MODE_SHARED;
    } else if (cachedMode == RouteMode::Shared) {
        attempts[attemptCount++] = AAUDIO_SHARING_MODE_SHARED;
        attempts[attemptCount++] = AAUDIO_SHARING_MODE_EXCLUSIVE;
    } else if (cachedMode == RouteMode::Neither) {
        // No mode realized the requested format last time on this exact route.  Decline straight
        // to heretical without re-probing — `realizedSampleRate_` stays 0 (hard-decline sentinel,
        // realizedSampleRate_ field, aaudio_sink.h:972) so the fallback uses CODEC_FALLBACK.
        LOGI("AAudioSink open: route cache HIT 'neither' — deviceId=%d rate=%d fmt=%d; declining",
             deviceId_, requestedSampleRate_, requestedFormat_);
        setLastError(-1);
        return -1;
    } else {
        // Unknown — full sequenced probe.
        attempts[attemptCount++] = AAUDIO_SHARING_MODE_EXCLUSIVE;
        attempts[attemptCount++] = AAUDIO_SHARING_MODE_SHARED;
    }

    aaudio_result_t result   = -1;
    RouteMode       wonMode  = RouteMode::Neither;
    for (int i = 0; i < attemptCount; ++i) {
        const aaudio_sharing_mode_t mode = attempts[i];

        // --- Build the AAudio stream for this attempt ---
        result = AAudio_createStreamBuilder(&builder_);
        if (result != AAUDIO_OK || !builder_) {
            LOGE("AAudio_createStreamBuilder failed: %d", result);
            setLastError(result);
            builder_ = nullptr;
            // Builder creation failure is not mode-specific — abandon the sequence.
            break;
        }

        // charter.PE2: device must be pinned — never setDeviceId(0).
        AAudioStreamBuilder_setDeviceId(builder_, deviceId_);
        AAudioStreamBuilder_setSampleRate(builder_, requestedSampleRate_);
        AAudioStreamBuilder_setFormat(builder_, requestedFormat_);
        AAudioStreamBuilder_setChannelCount(builder_, channelCount_);
        AAudioStreamBuilder_setSharingMode(builder_, mode);
        AAudioStreamBuilder_setPerformanceMode(builder_, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
        AAudioStreamBuilder_setSessionId(builder_, AAUDIO_SESSION_ID_NONE);
        AAudioStreamBuilder_setDataCallback(builder_, dataCallback, this);
        AAudioStreamBuilder_setErrorCallback(builder_, errorCallback, this);

        result = AAudioStreamBuilder_openStream(builder_, &stream_);
        // The builder is no longer needed once the stream is open (or open failed) — delete it
        // immediately so the retry path cannot leak a builder across the next attempt.
        AAudioStreamBuilder_delete(builder_);
        builder_ = nullptr;

        if (result != AAUDIO_OK || !stream_) {
            LOGW("openStream sharing=%s failed: %d — trying next mode",
                 mode == AAUDIO_SHARING_MODE_EXCLUSIVE ? "EXCLUSIVE" : "SHARED", result);
            setLastError(result);
            stream_ = nullptr;
            continue;  // try next mode
        }

        // Read realized params — these may differ from request.
        realizedSharingMode_ = AAudioStream_getSharingMode(stream_);
        realizedSampleRate_  = AAudioStream_getSampleRate(stream_);
        realizedFormat_      = AAudioStream_getFormat(stream_);

        // NATIVE format-equality gate: a realized format != requestedFormat_ is a MISS.  Close the
        // stream cleanly and try the next mode.  This stream was OPENED but NEVER STARTED (no
        // requestStart on the petition path), so AAudioStream_close ALONE is the correct teardown —
        // AAudioStream_requestStop on an OPEN-state (never-STARTED) stream is a state-machine misuse
        // and is NOT issued here.  No ring/wake/watchdog has been allocated yet, so this is a pure
        // stream teardown — it cannot leak a handle across the retry.
        if (realizedFormat_ != requestedFormat_) {
            LOGW("petition sharing=%s realized format %d != requested %d — miss; closing, next mode",
                 mode == AAUDIO_SHARING_MODE_EXCLUSIVE ? "EXCLUSIVE" : "SHARED",
                 realizedFormat_, requestedFormat_);
            AAudioStream_close(stream_);
            stream_ = nullptr;
            continue;  // try next mode
        }

        // Native per-mode RATE gate.
        //
        // The rate gate must live IN the native loop so a rate-miss on one
        // mode (e.g. EXCLUSIVE snaps to 48k on the HAL clock) retries the NEXT mode
        // (e.g. SHARED rides the firmware SRC-bypass at the source rate) instead of
        // breaking out and leaving Kotlin's rate check (:306) to decline too late —
        // after the loop has already committed a winner and poisoned the route cache.
        //
        // The stream is OPENED but NEVER STARTED (no AAudioStream_requestStart on the
        // petition path), so AAudioStream_close ALONE is correct teardown — identical
        // to the format-miss path immediately above.  No requestStop is issued.
        //
        // TLS capture: record the declined realized rate so the handle-independent
        // getter nativeGetLastDeclinedRealizedRate() can surface it to Kotlin after
        // the total-miss return (when the sink is deleted and the handle is 0).
        if (realizedSampleRate_ != requestedSampleRate_) {
            LOGW("petition sharing=%s realized rate %d != requested %d — rate miss; closing, next mode",
                 mode == AAUDIO_SHARING_MODE_EXCLUSIVE ? "EXCLUSIVE" : "SHARED",
                 realizedSampleRate_, requestedSampleRate_);
            tls_lastDeclinedRealizedRate = realizedSampleRate_;
            AAudioStream_close(stream_);
            stream_ = nullptr;
            continue;  // try next mode
        }

        // Format AND rate granted at this mode — accept the attempt.
        wonMode = (realizedSharingMode_ == AAUDIO_SHARING_MODE_EXCLUSIVE)
                      ? RouteMode::Exclusive
                      : RouteMode::Shared;
        break;
    }

    if (!stream_) {
        // Every attempted mode missed (open failure, realized-format divergence, OR realized-rate
        // divergence on all).  Record the route outcome so track 2+ declines straight to
        // heretical without re-probing.
        storeRouteMode(routeKey, RouteMode::Neither);
        LOGE("AAudioSink open: no sharing mode realized requested format %d AND rate — declining (last result=%d)",
             requestedFormat_, result);
        // `realizedSampleRate_` stays 0 here only if no stream ever opened; a mode that opened but
        // diverged on format already wrote a realized rate, which the heretical fallback may reuse.
        setLastError(result != AAUDIO_OK ? result : -1);
        return result != AAUDIO_OK ? result : -1;
    }

    // Cache the winning mode for this route so subsequent track-starts skip the probe.
    // The cached mode is the TRUE winner (rate AND format matched) — the
    // loop only breaks on a mode that satisfied both gates, so the cache cannot be poisoned
    // with a rate-mismatched EXCLUSIVE win.
    storeRouteMode(routeKey, wonMode);

    framesPerBurst_      = AAudioStream_getFramesPerBurst(stream_);
    if (framesPerBurst_ <= 0) framesPerBurst_ = 256;  // defensive floor
    // Ceiling clamp: defend against a pathological HAL reporting an absurd burst.
    // Without this, computeRingCapacityFrames's burst-derived path (framesPerBurst_ × 4) = 4×huge
    // → tens-of-MB alloc. (The rate-based time-floor is the
    // OTHER sizing path, bounded by the realized rate — ~423 KB at 352.8 kHz × 150 ms.)
    // 16384 frames at 352.8 kHz = ~46 ms; 4× = ~184 ms ring — generous but bounded.
    // ring ≥ framesPerBurst_ still holds (4×16384 = 65536 ≥ 16384).
    if (framesPerBurst_ > 16384) framesPerBurst_ = 16384;

    // Performance mode is an ASSERTED-register witness
    // for the GRANTED Pipeline Card — realized LOW_LATENCY may still be FastMixer-served, so it
    // never proves mixer bypass. API 26+, unconditionally available at minSdk 29.
    realizedPerformanceMode_ = AAudioStream_getPerformanceMode(stream_);
    // Framework-conversion disqualifier (WITNESSED-NEGATIVE). getHardware* are __INTRODUCED_IN(34) and
    // the NDK marks them HARD-unavailable at our minSdk-29 build target, so neither `#if __ANDROID_API__`
    // (compiles the block out everywhere) nor __builtin_available (clang rejects the hard-unavailable
    // symbol) works. We resolve them at runtime via dlsym: the lookups return non-null only on devices
    // that actually ship API 34+, and stay null otherwise → frameworkConversion_ remains 0 (unknown).
    // Divergence between the hardware endpoint params and the realized stream params proves the
    // framework is converting → the mixer is in the path. Agreement is "matched", NOT "bypassed" — it
    // does not rule out mixing/effects.
    // The hardware endpoint rate/format are also RETAINED (hardwareSampleRate_ / hardwareFormat_)
    // for disclosure on the Pipeline Card; the same queried values feed the divergence verdict.
    // Channel count stays block-local.
#ifndef VOX_AAUDIO_HOST_TEST
    {
        using GetI32Fn = int32_t (*)(AAudioStream*);
        using GetFmtFn = aaudio_format_t (*)(AAudioStream*);
        static auto* pHwRate = reinterpret_cast<GetI32Fn>(dlsym(RTLD_DEFAULT, "AAudioStream_getHardwareSampleRate"));
        static auto* pHwFmt  = reinterpret_cast<GetFmtFn>(dlsym(RTLD_DEFAULT, "AAudioStream_getHardwareFormat"));
        static auto* pHwCh   = reinterpret_cast<GetI32Fn>(dlsym(RTLD_DEFAULT, "AAudioStream_getHardwareChannelCount"));
        if (pHwRate && pHwFmt && pHwCh) {
            const int32_t         hwRate = pHwRate(stream_);
            const aaudio_format_t hwFmt  = pHwFmt(stream_);
            const int32_t         hwCh   = pHwCh(stream_);
            if (hwRate > 0 && hwCh > 0 && hwFmt != AAUDIO_FORMAT_INVALID) {
                // Retain the endpoint witness for disclosure.
                hardwareSampleRate_ = hwRate;
                hardwareFormat_     = hwFmt;
                const bool diverged = (hwRate != realizedSampleRate_)
                                   || (hwFmt  != realizedFormat_)
                                   || (hwCh   != channelCount_);
                frameworkConversion_ = diverged ? 2 : 1;
            }
        }
    }
#endif

    int32_t bps = bytesPerSampleForFormat(realizedFormat_);
    if (bps <= 0) {
        // Unknown format; default to 4 (float) to prevent zero-size ring.
        LOGW("Unknown realized format %d — defaulting bytesPerSample=4", realizedFormat_);
        bps = 4;
    }
    bytesPerFrame_ = channelCount_ * bps;

    // --- Allocate SPSC ring ---
    // The ring is floored at 150 ms of audio at the realized sample rate so the
    // producer can bank a deep reservoir; the time-floor lives INSIDE the pure function
    // (computeRingCapacityFrames) so estimatedRingLatencyMs and all diagnostic surfaces stay honest.
    static constexpr int kFedRingFloorMs = 150;
    ringCapacityFrames_ = computeRingCapacityFrames(framesPerBurst_, realizedSampleRate_, kFedRingFloorMs);
    ringCapacityBytes_  = ringCapacityFrames_ * bytesPerFrame_;
    ringBuffer_         = std::make_unique<uint8_t[]>(static_cast<size_t>(ringCapacityBytes_));
    std::memset(ringBuffer_.get(), 0, static_cast<size_t>(ringCapacityBytes_));
    ringHead_.store(0, std::memory_order_relaxed);
    ringTail_.store(0, std::memory_order_relaxed);

    // --- Initialise wake primitive ---
#ifdef VOX_AAUDIO_WAKE_EVENTFD
    wakeEventfd_ = eventfd(0, EFD_NONBLOCK | EFD_SEMAPHORE);
    if (wakeEventfd_ < 0) {
        LOGE("eventfd() failed: %s", strerror(errno));
        setLastError(-1);
        AAudioStream_close(stream_);
        stream_ = nullptr;
        AAudioStreamBuilder_delete(builder_);
        builder_ = nullptr;
        return -1;
    }
#else
    if (sem_init(&wakeSem_, 0, 0) != 0) {
        LOGE("sem_init failed: %s", strerror(errno));
        setLastError(-1);
        AAudioStream_close(stream_);
        stream_ = nullptr;
        AAudioStreamBuilder_delete(builder_);
        builder_ = nullptr;
        return -1;
    }
    wakeSemInitialized_ = true;
#endif

    streamOpen_.store(true, std::memory_order_release);

    LOGI("AAudioSink open: deviceId=%d sampleRate=%d format=%d burst=%d "
         "sharing=%s ringFrames=%d ringBytes=%d",
         deviceId_, realizedSampleRate_, realizedFormat_, framesPerBurst_,
         realizedSharingMode_ == AAUDIO_SHARING_MODE_EXCLUSIVE ? "EXCLUSIVE" : "SHARED",
         ringCapacityFrames_, ringCapacityBytes_);

    return AAUDIO_OK;
#endif  // VOX_AAUDIO_HOST_TEST
}

// ---------------------------------------------------------------------------
// start()
// ---------------------------------------------------------------------------

aaudio_result_t AAudioSink::start() {
#ifdef VOX_AAUDIO_HOST_TEST
    return AAUDIO_OK;
#else
    if (!stream_) {
        LOGE("start() called with no open stream");
        return -1;
    }

    // The Luminous tap takes the ring BEFORE the stream can call back (first start() only; a resume keeps it).
    lumAcquire();
    // A presentation timestamp older than this predates the start and is stale.
    lumPlayStartNs_.store(luminous::MonotonicNowNs(), std::memory_order_relaxed);

    aaudio_result_t result = AAudioStream_requestStart(stream_);
    if (result != AAUDIO_OK) {
        LOGE("AAudioStream_requestStart failed: %d", result);
        setLastError(result);
        return result;
    }

    // Wait for confirmed STARTED transition.
    // 500 ms timeout.  Cold-USB DMA init can run up to ~400 ms;
    // 500 ms clears it with margin; sits inside the 700 ms reconnect window.
    // AAudio blocks on a kernel state-change event — no busy-wait.
    //
    // FROM-state rationale: requestStart() moves the stream to STARTING (transient).
    // waitForStateChange blocks until the stream is NO LONGER in the FROM state.
    // Passing STARTING means: "block until we leave STARTING."
    //   Success path: stream lands in STARTED → currentState == AAUDIO_STREAM_STATE_STARTED.
    //   Fast path: if the HAL already reached STARTED before this call,
    //     waitForStateChange(STARTING) returns immediately because the stream is
    //     no longer in STARTING, and currentState is STARTED — also a success.
    //   Failure paths: timeout, or state lands in STOPPED/DISCONNECTED.
    // Passing STARTED would return immediately because
    // the stream is in STARTING (not STARTED), making the call vacuous and causing
    // every healthy start to appear as a failure.
    aaudio_stream_state_t currentState = AAUDIO_STREAM_STATE_UNINITIALIZED;
    result = AAudioStream_waitForStateChange(
            stream_,
            AAUDIO_STREAM_STATE_STARTING,  // FROM: block until we leave STARTING
            &currentState,
            /* timeoutNanoseconds = */ 500LL * 1000000LL);  // 500 ms in ns

    if (result != AAUDIO_OK || currentState != AAUDIO_STREAM_STATE_STARTED) {
        LOGE("STARTED transition not confirmed: result=%d state=%d",
             result, currentState);
        setLastError(result != AAUDIO_OK ? result : -1);
        return result != AAUDIO_OK ? result : -1;
    }

    // Record STARTED timestamp for watchdog startup deadline.
    startedTimestampMs_.store(nowMs(), std::memory_order_release);

    // The Luminous presentation clock: playing, and the first heard-position sample.
    lumPlaying_.store(true, std::memory_order_relaxed);
    lumPublish(true);

    // -----------------------------------------------------------------------
    // Reap-and-rearm the watchdog.
    //
    // A second start() (resume-from-pause, HereticalAAudioStreamingSession resume
    // branch) re-enters here with the COMMIT-spawned watchdog STILL joinable
    // (it is joined only in close()). Move-assigning a std::thread onto a joinable
    // one calls std::terminate() DIRECTLY (not via an exception) — the JNI firewall
    // (catch std::exception) cannot intercept it → SIGABRT. Reaping the prior
    // watchdog before re-arming (a) makes the move-assign target non-joinable so the
    // assignment is well-defined, and (b) gives the resumed start a FRESH Startup-
    // phase watchdog with the re-stamped deadline above. The welded-Running prior
    // watchdog could never catch a never-produces resume: its only trip is the
    // Running delta check, starved to no-trip once the ring saturates (offeredDelta
    // → 0); the framesRead==0-past-deadline catch lives only in Startup/Absolute.
    // -----------------------------------------------------------------------

    // Race discharge (1/2): if close() has begun, do NOT reap-and-rearm. Returning
    // here prevents close() and this (pacing) thread from both join()ing the same
    // std::thread — concurrent join on one object is UB. The pacing loop will see
    // closing_ and exit via Closed.
    //
    // Caller-contract note: start() and close()
    // are NOT concurrent in the normal lifecycle — stopActiveSession() (Kotlin) joins
    // aaudioJob (the pacing loop that calls start()) under sessionMutex BEFORE calling
    // close(). These two closing_ guards are therefore belt-and-suspenders against
    // pathological concurrent callers; the native code does not rely on them alone for
    // its single-strand correctness, but they keep it self-defending if that contract
    // ever changes.
    if (closing_.load(std::memory_order_acquire)) {
        LOGI("start(): close() in progress — skipping watchdog rearm");
        return AAUDIO_OK;
    }

    if (watchdogThread_.joinable()) {
        // Retire the prior watchdog via watchdogRetire_ (NOT closing_; see header).
        // The watchdog checks watchdogRetire_ on its loop condition and immediately
        // after its nanosleep, so the join is bounded by (one poll interval +
        // at most one in-flight getFramesRead). Neither blocks indefinitely:
        // nanosleep is the poll cadence (~2-10 ms); AAudioStream_getFramesRead is a
        // hardware-position counter read (MMAP: shared memory; legacy: a binder call
        // with its own timeout) — it returns, it does not hang on a dead HAL (a dead
        // stream surfaces as a negative frames count → ExitStreamGone, not a hang).
        watchdogRetire_.store(true, std::memory_order_release);
        watchdogThread_.join();
        watchdogRetire_.store(false, std::memory_order_release);
    }

    // Reset the offered-frames baseline so the fresh watchdog's Startup predicate
    // (absolute: framesOfferedToRing > framesPerBurst*8 && framesRead==0) starts
    // clean. This counter is cumulative-since-construction and is NOT reset across
    // pause/resume (close() resets ringHead_/ringTail_ but not this). Without the
    // reset the fresh Startup baseline is already breached, and the predicate's
    // correctness would rest only on getFramesRead happening to stay non-zero —
    // which a stop()+start() restart-in-place (requestStop zeroes getFramesRead)
    // would defeat → spurious trip on a healthy stream. Safe here: the producer is
    // paused (no concurrent writer) and the prior watchdog is joined (no concurrent
    // reader); this is a heuristic/diagnostic counter, not a ring-sync primitive
    // (ringHead_/ringTail_ own the SPSC invariant).
    framesOfferedToRing_.store(0, std::memory_order_relaxed);

    // Race discharge (2/2): re-check closing_ after the (possibly blocking) join —
    // close() may have raced in while we were joining. Do not spawn a fresh watchdog
    // into a dying sink.
    if (closing_.load(std::memory_order_acquire)) {
        LOGI("start(): close() arrived during watchdog reap — skipping rearm");
        return AAUDIO_OK;
    }

    // Arm the (fresh) watchdog (Vox-owned, named). The move-assign is
    // well-defined: the target is non-joinable (first start: default-constructed;
    // resume: just joined above).
    watchdogThread_ = std::thread([this]() { runWatchdog(); });

    LOGI("AAudioSink started (STARTED confirmed)");
    return AAUDIO_OK;
#endif  // VOX_AAUDIO_HOST_TEST
}

// ---------------------------------------------------------------------------
// pause() / stop()
// ---------------------------------------------------------------------------

aaudio_result_t AAudioSink::pause() {
#ifndef VOX_AAUDIO_HOST_TEST
    if (!stream_) return -1;
    const aaudio_result_t r = AAudioStream_requestPause(stream_);
    lumPlaying_.store(false, std::memory_order_relaxed);   // the Luminous reader holds its clock while paused
    lumPublish(true);
    return r;
#else
    return AAUDIO_OK;
#endif
}

aaudio_result_t AAudioSink::stop() {
#ifndef VOX_AAUDIO_HOST_TEST
    if (!stream_) return -1;
    const aaudio_result_t r = AAudioStream_requestStop(stream_);
    lumPlaying_.store(false, std::memory_order_relaxed);
    lumPublish(true);
    return r;
#else
    return AAUDIO_OK;
#endif
}

// ---------------------------------------------------------------------------
// drainToEmpty().
//
// Waits for the HAL to consume all buffered frames before the caller issues stop().
// Called by the Kotlin pacing layer on genuine EOF so the last ~150 ms of the deep
// ring reaches the DAC instead of being truncated.
//
// DOES NOT FEED SILENCE — feeding silence would advance framesOfferedToRing_ and
// trip the Running-phase watchdog.  The producer is already stopped
// (pacing loop has exited) so framesOfferedToRing_ is frozen — we wait only.
//
// DONE-CONDITION (tier-split):
//   EXCLUSIVE: ring empty = (ringTail_ - ringHead_) == 0.  MMAP ring; the HAL
//              consumes directly into the MMAP buffer; tail==head is exact truth.
//   SHARED:    getFramesRead() >= framesOfferedToRing_.  AAudio's FIFO truth;
//              ~20–40 ms AudioFlinger mixer residual remains — accepted by the spec.
//
// BOUNDED TIMEOUT: exits when done OR timeoutMs elapses.  A disconnected HAL must
// not hang teardown.  Polls at the burst cadence (framesPerBurst×1000/rate, floor 1ms).
//
// DRAIN FLAG: draining_ is set true at entry, false at exit.  The data callback reads
// it (relaxed atomic) to route any zero-fills to drainZeroFillCount_.
// ---------------------------------------------------------------------------

void AAudioSink::drainToEmpty(int32_t timeoutMs) noexcept {
#ifndef VOX_AAUDIO_HOST_TEST
    if (!stream_ || closing_.load(std::memory_order_acquire)) {
        return;  // nothing to drain
    }

    // Runtime floor.
    // The KDoc states timeoutMs MUST be >= 250, and this clamp enforces it.
    // A caller passing < 250 ms risks a truncated drain on slow sinks; clamp here as
    // defense-in-depth so the invariant holds regardless of call-site discipline.
    if (timeoutMs < 250) timeoutMs = 250;

    // Arm the drain flag so the data callback routes any zero-fills to drainZeroFillCount_.
    draining_.store(true, std::memory_order_release);

    // Poll cadence: match the watchdog's burst-rate cadence.
    const int32_t rate  = realizedSampleRate_ > 0 ? realizedSampleRate_ : 48000;
    const int32_t burst = framesPerBurst_     > 0 ? framesPerBurst_     : 256;
    int64_t pollMs = static_cast<int64_t>(burst) * 1000 / rate;
    if (pollMs < 1) pollMs = 1;

    const bool exclusive = (realizedSharingMode_ == AAUDIO_SHARING_MODE_EXCLUSIVE);
    const int64_t offered = framesOfferedToRing_.load(std::memory_order_acquire);

    // Content-aware timeout cap.
    // Read ring fill BEFORE the loop (producer stopped; tail is frozen).
    // effectiveDrainTimeoutMs caps the wait at (contentDuration + kDrainMarginMs) so
    // a SHARED drain cannot over-wait past the point the tail already finished.
    // EXCLUSIVE is exact (tail==head); the cap still applies but can never cut the tail
    // because kDrainMarginMs provides headroom above content time.
    const int64_t ringFillAtEntry =
        ringTail_.load(std::memory_order_acquire) -
        ringHead_.load(std::memory_order_acquire);
    const int32_t effectiveTimeoutMs = effectiveDrainTimeoutMs(
        ringFillAtEntry, rate, timeoutMs, kDrainMarginMs);

    const int64_t deadlineMs = nowMs() + static_cast<int64_t>(effectiveTimeoutMs);

    // SHARED stall-detection state.
    // prevFramesRead tracks the last observed framesRead value; stallPolls counts
    // consecutive polls where framesRead did not advance (plateau = tail done).
    // Reset on any advance.  EXCLUSIVE never uses these (its done-condition is exact).
    int64_t prevFramesRead = 0LL;
    int32_t stallPolls     = 0;

    LOGI("drainToEmpty: tier=%s offered=%lld ringFill=%lld passedTimeout=%d effectiveTimeout=%d pollMs=%lld",
         exclusive ? "EXCLUSIVE" : "SHARED",
         static_cast<long long>(offered),
         static_cast<long long>(ringFillAtEntry),
         timeoutMs,
         effectiveTimeoutMs,
         static_cast<long long>(pollMs));

    while (!closing_.load(std::memory_order_acquire)) {
        // Call drainDoneOrStalled() (not drainDone()) so host-GTests
        // exercise the shipped stall-detection logic.  EXCLUSIVE path is exact
        // (drainDoneOrStalled delegates to the exact tail==head check for EXCLUSIVE).
        const int64_t t          = ringTail_.load(std::memory_order_acquire);
        const int64_t h          = ringHead_.load(std::memory_order_acquire);
        const int64_t framesRead = exclusive ? 0LL : getFramesRead();  // EXCLUSIVE path ignores framesRead

        // Update stall-detection state for SHARED tier.
        // Increment stallPolls if framesRead did not advance since the last poll;
        // reset to 0 on any advance.  EXCLUSIVE: framesRead is always 0 (the bypass
        // above), so the stall counter is inert — drainDoneOrStalled ignores it on EXCLUSIVE.
        if (!exclusive) {
            if (framesRead == prevFramesRead) {
                ++stallPolls;
            } else {
                stallPolls     = 0;
                prevFramesRead = framesRead;
            }
        }

        const bool done = drainDoneOrStalled(exclusive, t, h, framesRead, offered,
                                             stallPolls, kDrainStallPolls);

        if (done) {
            LOGI("drainToEmpty: ring drained (or stall-plateau reached) — exiting");
            break;
        }

        if (nowMs() >= deadlineMs) {
            LOGW("drainToEmpty: timeout after %d ms (effective) — exiting (dead HAL or slow sink accepted)",
                 effectiveTimeoutMs);
            break;
        }

        struct timespec req{};
        req.tv_sec  = pollMs / 1000;
        req.tv_nsec = (pollMs % 1000) * 1000000L;
        nanosleep(&req, nullptr);
    }

    // Clear drain flag — subsequent zero-fills route to starvation counter.
    draining_.store(false, std::memory_order_release);
#else
    // Host build: no-op.
    (void)timeoutMs;
#endif
}

// ---------------------------------------------------------------------------
// close()
// ---------------------------------------------------------------------------

void AAudioSink::close() {
    // Step 1: Set closing_ so writes return Closed immediately.
    if (closing_.exchange(true, std::memory_order_seq_cst)) {
        // Already closing from a concurrent call — idempotent.
        return;
    }

    // Step 1b (Luminous): closing_ is now visible (seq_cst). Wait, bounded, for any lumPublish that passed its
    // closing_ re-check before this point to leave the stream, BEFORE the stream is closed below (a publish
    // calling AAudioStream_getTimestamp on a closed stream is a use-after-free). Control thread only.
    for (int i = 0; i < 5000 && lumInPublish_.load(std::memory_order_seq_cst) != 0; ++i) {
        std::this_thread::yield();
    }

    // Step 2: Wake the pacing thread if it is blocked in sem_wait (or
    // eventfd_read).  Without this, close() deadlocks when the pacing thread
    // is mid-sem_wait and the data callback has stopped firing (silent-MMAP
    // scenario: watchdog trip → close() → pacing thread already blocked on
    // the sem that will never be posted from the dead stream).
    wakeProducer();

    // Step 3: Join watchdog thread (watchdog observes closing_ and exits).
    if (watchdogThread_.joinable()) {
        watchdogThread_.join();
    }

    // Step 4: Flush ring (reset indices to 0 so a future reopen starts clean).
    // Also reset reconnectInFlight_ so a future open+start cycle can signal.
    ringHead_.store(0, std::memory_order_relaxed);
    ringTail_.store(0, std::memory_order_relaxed);
    reconnectInFlight_.store(false, std::memory_order_relaxed);
    if (ringBuffer_) {
        std::memset(ringBuffer_.get(), 0, static_cast<size_t>(ringCapacityBytes_));
    }

    // Step 5: Stop + close AAudio stream.
#ifndef VOX_AAUDIO_HOST_TEST
    if (stream_) {
        AAudioStream_requestStop(stream_);
        AAudioStream_close(stream_);
        stream_ = nullptr;
    }
    if (builder_) {
        AAudioStreamBuilder_delete(builder_);
        builder_ = nullptr;
    }
#endif

    // Step 5b: release the Luminous ring (the stream is closed, so no callback can tap any more).
    lumPlaying_.store(false, std::memory_order_relaxed);
    lumProducer_.Close();

    // Step 6: Destroy wake primitive.
#ifdef VOX_AAUDIO_WAKE_EVENTFD
    if (wakeEventfd_ >= 0) {
        ::close(wakeEventfd_);
        wakeEventfd_ = -1;
    }
#else
    if (wakeSemInitialized_) {
        sem_destroy(&wakeSem_);
        wakeSemInitialized_ = false;
    }
#endif

    streamOpen_.store(false, std::memory_order_release);
    LOGI("AAudioSink closed");
}

// ---------------------------------------------------------------------------
// Wake primitive helpers
// ---------------------------------------------------------------------------

void AAudioSink::wakeProducer() noexcept {
    // Called from: (a) data callback after ring drain (hot path — must be RT-safe);
    //              (b) close() to unblock a waiting producer.
    // For the data callback call-site: see dataCallback() below.
#ifdef VOX_AAUDIO_WAKE_EVENTFD
    if (wakeEventfd_ >= 0) {
        // Non-blocking write — if the eventfd counter is already at max, this
        // write fails silently (EFD_SEMAPHORE semantics bound the counter; the
        // producer will drain it on the next eventfd_read).
        uint64_t val = 1;
        ::eventfd_write(wakeEventfd_, val);
    }
#else
    if (wakeSemInitialized_) {
        sem_post(&wakeSem_);
    }
#endif
}

void AAudioSink::waitForConsumer() noexcept {
    // Called from pacing thread when ring is full.
#ifdef VOX_AAUDIO_WAKE_EVENTFD
    if (wakeEventfd_ >= 0) {
        uint64_t val = 0;
        // Blocking read; returns when data callback posts.
        ::eventfd_read(wakeEventfd_, &val);
    }
#else
    if (wakeSemInitialized_) {
        sem_wait(&wakeSem_);
    }
#endif
}

// ---------------------------------------------------------------------------
// writeFloat() — pacing thread producer path.
// ---------------------------------------------------------------------------

WriteResult AAudioSink::writeFloat(const float* frames, int32_t frameCount) {
    if (closing_.load(std::memory_order_acquire)) {
        return WriteResult::Closed;
    }

    const int32_t capacity = ringCapacityFrames_;
    const int32_t bpf      = bytesPerFrame_;

    int32_t written = 0;
    while (written < frameCount) {
        if (closing_.load(std::memory_order_acquire)) {
            return WriteResult::Closed;
        }

        // Read head with acquire to compute available space.
        // int64 counters: used = tail - head, always in [0, capacity] under SPSC.
        int64_t head  = ringHead_.load(std::memory_order_acquire);
        int64_t tail  = ringTail_.load(std::memory_order_relaxed);
        int64_t used  = tail - head;
        int64_t free  = static_cast<int64_t>(capacity) - used;

        if (free <= 0) {
            // Ring full — block until data callback posts.
            waitForConsumer();
            // A disconnect/watchdog trip
            // wakes us here, but the data callback is dead so the ring will never
            // drain — re-parking would silently re-wedge. Observe the trip and
            // return Reconnecting directly so the Kotlin pacing layer drives the
            // reconnect. Both writers store these atomics with release; acquire-load
            // to synchronise. Placement is load-bearing: the check sits AFTER
            // waitForConsumer() and BEFORE continue, so a single wake exits cleanly
            // instead of looping back and re-parking. The exit is zero-bytes-
            // committed (no memcpy ran, ringTail_/written untouched), so the Kotlin
            // frame accounting is not corrupted. Waking, returning Consumed and letting
            // Kotlin poll cannot break a FULL ring: writeFloat does not return
            // until the whole chunk is written, so a chunk larger than one freed
            // burst re-parks before Kotlin can poll.
            if (reconnectInFlight_.load(std::memory_order_acquire) ||
                watchdogTripped_.load(std::memory_order_acquire)) {
                return WriteResult::Reconnecting;
            }
            continue;
        }

        // Write as many frames as fit.
        int32_t toWrite = frameCount - written;
        if (toWrite > static_cast<int32_t>(free)) toWrite = static_cast<int32_t>(free);

        int32_t slot = static_cast<int32_t>(tail % capacity);
        int32_t runLen = capacity - slot;
        if (runLen > toWrite) runLen = toWrite;

        std::memcpy(ringBuffer_.get() + static_cast<size_t>(slot) * bpf,
                    frames + static_cast<size_t>(written) * channelCount_,
                    static_cast<size_t>(runLen) * bpf);

        if (runLen < toWrite) {
            std::memcpy(ringBuffer_.get(),
                        frames + static_cast<size_t>(written + runLen) * channelCount_,
                        static_cast<size_t>(toWrite - runLen) * bpf);
        }

        written += toWrite;
        // Publish tail advance with release.
        ringTail_.store(tail + toWrite, std::memory_order_release);
        // Track total frames offered to ring (heuristic counter, relaxed ordering).
        framesOfferedToRing_.fetch_add(toWrite, std::memory_order_relaxed);
    }

    lumPublish(false);   // Luminous: the route's heard position, throttled (control thread, never the callback)
    return WriteResult::Consumed;
}

// ---------------------------------------------------------------------------
// writeBytes() — pacing thread producer path (packed integer bytes).
// ---------------------------------------------------------------------------

WriteResult AAudioSink::writeBytes(const uint8_t* bytes, int32_t byteCount) {
    if (closing_.load(std::memory_order_acquire)) {
        return WriteResult::Closed;
    }

    if (bytesPerFrame_ <= 0) {
        return WriteResult::Error;
    }
    int32_t frameCount = byteCount / bytesPerFrame_;
    if (frameCount <= 0) {
        return WriteResult::Consumed;  // nothing to write
    }

    const int32_t capacity = ringCapacityFrames_;
    const int32_t bpf      = bytesPerFrame_;

    int32_t written = 0;
    while (written < frameCount) {
        if (closing_.load(std::memory_order_acquire)) {
            return WriteResult::Closed;
        }

        // int64 counters: no wrap-correction needed.
        int64_t head  = ringHead_.load(std::memory_order_acquire);
        int64_t tail  = ringTail_.load(std::memory_order_relaxed);
        int64_t used  = tail - head;
        int64_t free  = static_cast<int64_t>(capacity) - used;

        if (free <= 0) {
            waitForConsumer();
            // Identical re-park guard to
            // writeFloat — the DSD/byte producer path is exposed to the same
            // full-ring permanent-park on disconnect. Clean zero-bytes-committed
            // exit (memcpy below has not run). See writeFloat for the full rationale.
            if (reconnectInFlight_.load(std::memory_order_acquire) ||
                watchdogTripped_.load(std::memory_order_acquire)) {
                return WriteResult::Reconnecting;
            }
            continue;
        }

        int32_t toWrite = frameCount - written;
        if (toWrite > static_cast<int32_t>(free)) toWrite = static_cast<int32_t>(free);

        int32_t slot   = static_cast<int32_t>(tail % capacity);
        int32_t runLen = capacity - slot;
        if (runLen > toWrite) runLen = toWrite;

        std::memcpy(ringBuffer_.get() + static_cast<size_t>(slot) * bpf,
                    bytes + static_cast<size_t>(written) * bpf,
                    static_cast<size_t>(runLen) * bpf);

        if (runLen < toWrite) {
            std::memcpy(ringBuffer_.get(),
                        bytes + static_cast<size_t>(written + runLen) * bpf,
                        static_cast<size_t>(toWrite - runLen) * bpf);
        }

        written += toWrite;
        ringTail_.store(tail + toWrite, std::memory_order_release);
        framesOfferedToRing_.fetch_add(toWrite, std::memory_order_relaxed);
    }

    lumPublish(false);   // Luminous: the route's heard position, throttled (control thread, never the callback)
    return WriteResult::Consumed;
}

// ---------------------------------------------------------------------------
// The Luminous tap -- control-thread half (see luminous_ring.h).
// The RT half is three lines in dataCallback. Nothing here runs on the callback thread.
// ---------------------------------------------------------------------------

void AAudioSink::lumAcquire() noexcept {
    if (lumAcquired_.exchange(true, std::memory_order_acq_rel)) return;   // first start() only

    luminous::TapFormat fmt;
    fmt.route = luminous::kRouteAAudio;
    fmt.channels = static_cast<uint8_t>(channelCount_ < 1 ? 1 : (channelCount_ > 255 ? 255 : channelCount_));
    fmt.sampleRate = realizedSampleRate_ > 0 ? static_cast<uint32_t>(realizedSampleRate_) : 0u;
    fmt.msbJustified = false;   // AAudio integer formats carry their full container depth
    if (realizedFormat_ == AAUDIO_FORMAT_PCM_FLOAT) {
        fmt.kind = luminous::kF32;
        fmt.originDepthBits = static_cast<uint8_t>(lumOriginDepthBits_);
    } else if (realizedFormat_ == AAUDIO_FORMAT_PCM_I16) {
        fmt.kind = luminous::kS16;
        fmt.depthBits = 16;
    } else if (realizedFormat_ == AAUDIO_FORMAT_PCM_I24_PACKED) {
        fmt.kind = luminous::kS24Packed;
        fmt.depthBits = 24;
    } else if (realizedFormat_ == AAUDIO_FORMAT_PCM_I32) {
        fmt.kind = luminous::kS32;
        fmt.depthBits = 32;
    }
    lumCursor_.store(0, std::memory_order_relaxed);   // the stream's frame domain restarts with the stream;
                                                       // no callback has fired yet (we run before requestStart)
    if (!lumProducer_.Open(fmt)) {
        LOGW("Luminous tap: unsupported realized format %d — tap disabled for this sink", realizedFormat_);
    }
}

void AAudioSink::lumPublish(bool force) noexcept {
#ifndef VOX_AAUDIO_HOST_TEST
    if (!lumProducer_.IsOpen()) return;
    const bool playing = lumPlaying_.load(std::memory_order_relaxed);
    const bool armed = lumProducer_.WantsTap();
    // Publishing is gated on the lease: unwatched, the stream is never asked for a timestamp. Only a pause/stop
    // edge is still published (from the placement latch, no stream call) so a stale "playing" never survives a
    // re-arm.
    if (!armed && !(force && !playing)) return;
    const int64_t now = luminous::MonotonicNowNs();
    if (!force && now - lumLastPubNs_.load(std::memory_order_relaxed) < 20'000'000LL) return;  // <= 50 Hz
    lumLastPubNs_.store(now, std::memory_order_relaxed);

    luminous::Producer::PlacementSample s;
    if (armed) {
        // Dekker with close(): raise the in-publish count, THEN re-check closing_, THEN touch the stream.
        lumInPublish_.fetch_add(1, std::memory_order_seq_cst);
        if (!closing_.load(std::memory_order_seq_cst)) {
            AAudioStream* st = stream_;
            if (st != nullptr) {
                int64_t framePos = 0;
                int64_t timeNs = 0;
                // The true presentation timestamp where the device returns one (only while playing: a
                // paused position is the latch's extrapolation, never a stream read).
                if (playing && AAudioStream_getTimestamp(st, CLOCK_MONOTONIC, &framePos, &timeNs) == AAUDIO_OK) {
                    s.haveTimestamp = true;
                    s.tsFrame = framePos;
                    s.tsTimeNs = timeNs;
                }
                // The existing clock: used only until the first timestamp of the epoch (the Producer latches).
                const int64_t read = AAudioStream_getFramesRead(st);
                if (read >= 0) {
                    s.haveFallback = true;
                    s.fallbackFrame = read;
                }
            }
        }
        lumInPublish_.fetch_sub(1, std::memory_order_release);
    }
    lumProducer_.PublishPlacement(s, playing, now, lumCursor_.load(std::memory_order_relaxed),
                                  lumPlayStartNs_.load(std::memory_order_relaxed));
#else
    (void)force;
#endif
}


int64_t AAudioSink::getFramesRead() const noexcept {
#ifndef VOX_AAUDIO_HOST_TEST
    if (!stream_) return -1;
    return AAudioStream_getFramesRead(stream_);
#else
    return 0;
#endif
}

// ---------------------------------------------------------------------------
// Data callback — RT hot path.
//
// CONTRACT (non-negotiable):
//   - Zero heap allocation
//   - Zero mutex acquisition
//   - Zero condition variable wait
//   - Zero blocking syscall (sem_post is lock-free on bionic when no waiter)
//   - Zero JNI / JVM call
//   - Always delivers exactly framesPerBurst frames to audioData.
//   - Explicit memset zero-fill on short ring: the callback must
//     always supply a full burst; a short delivery starves the HAL.  On an
//     EXCLUSIVE/MMAP NOIRQ binding a partial read can revoke the binding
//     (Qualcomm), and on a SHARED stream it underruns the mixer — zero-fill is the
//     correct, mode-neutral remedy in both cases.
//   - Increments zeroFillCount_ when zero-fill path fires.
//   - Single sem_post (or eventfd_write) to unblock pacing thread after drain.
// ---------------------------------------------------------------------------

#ifndef VOX_AAUDIO_HOST_TEST

aaudio_data_callback_result_t AAudioSink::dataCallback(
        AAudioStream* /* stream */,
        void*         userData,
        void*         audioData,
        int32_t       numFrames) {
    auto* sink = static_cast<AAudioSink*>(userData);

    // INVARIANT CHECK: if sink is closing, deliver silence and stop.
    // Must check closing_ before any ring access — prevents use-after-free
    // during close() sequence.
    if (sink->closing_.load(std::memory_order_acquire)) {
        std::memset(audioData, 0,
                    static_cast<size_t>(numFrames) * sink->bytesPerFrame_);
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }

    // Delegate all consume + zero-fill logic to the extracted pure function.
    // consumeFramesWithZeroFill is header-inline and zero-alloc; it is exercised
    // by host-GTest so the shipped logic has a proof artifact.
    // Pass drainZeroFillCount_ and draining_ so deliberate EOF-drain silence
    // is counted separately from starvation events (real-time contract preserved — relaxed
    // atomic read of draining_ inside the function, no mutex/JVM/syscall).
    const int32_t consumedFrames = consumeFramesWithZeroFill(
        sink->ringBuffer_.get(),
        sink->ringHead_,
        sink->ringTail_,
        sink->ringCapacityFrames_,
        numFrames,
        sink->bytesPerFrame_,
        audioData,
        sink->zeroFillCount_,
        sink->drainZeroFillCount_,
        sink->draining_);

    // The Luminous tap. Reduces the CONSUMED frames only (the leading
    // consumedFrames of audioData; zero-filled frames are excluded and surface as a cursor gap), read-only,
    // zero allocation / lock / JVM (luminous_ring.h). Disarmed, it costs one relaxed load.
    const int64_t lumCur = sink->lumCursor_.load(std::memory_order_relaxed);
    sink->lumProducer_.Tap(audioData, consumedFrames, lumCur);
    sink->lumCursor_.store(lumCur + numFrames, std::memory_order_relaxed);

    // Wake the pacing thread (single sem_post per callback).
    // On bionic this is lock-free when no waiter is present.
    sink->wakeProducer();

    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

// ---------------------------------------------------------------------------
// Error callback — fires on AAUDIO_ERROR_DISCONNECTED or other stream faults.
//
// Contract (error-callback re-entrancy):
//   (a) Atomic-read closing_; if true, return early.
//   (b) No JVM allocations, no JNI calls back into Kotlin, no shared-state
//       mutation beyond the named atomics.
//   (c) The reconnect signal is surfaced via watchdogTripped_ / reconnectInFlight_,
//       which the NATIVE producer (writeFloat/writeBytes free<=0 branch) reads to
//       return WriteResult::Reconnecting directly.
//       The Kotlin pacing layer then drives the reconnect off that Reconnecting
//       return — it does NOT poll isWatchdogTripped().
// ---------------------------------------------------------------------------

void AAudioSink::errorCallback(
        AAudioStream* /* stream */,
        void*         userData,
        aaudio_result_t error) {
    auto* sink = static_cast<AAudioSink*>(userData);

    if (sink->closing_.load(std::memory_order_acquire)) {
        return;  // Already closing — skip reconnect signalling.
    }

    LOGE("AAudio error callback: %d", error);

    // Write error code to BOTH channels:
    //   (a) thread_local tls_lastError — same-thread synchronous callers.
    //   (b) member atomic lastErrorCode_ — cross-thread (JNI getLastErrorCode).
    setLastError(error);
    sink->lastErrorCode_.store(error, std::memory_order_release);

    // Dedup CAS: only the FIRST of (watchdog-trip, errorCallback) to
    // exchange reconnectInFlight_ false→true wins the signal slot.
    // This prevents double-increment of watchdogTripCount_ on a single disconnect.
    bool expected = false;
    if (sink->reconnectInFlight_.compare_exchange_strong(
            expected, true,
            std::memory_order_acq_rel,
            std::memory_order_relaxed)) {
        // Won the CAS — surface the disconnect on the trip atomics. The native
        // producer reads these in its free<=0 branch and returns Reconnecting;
        // the wakeProducer() below unblocks a parked producer so it gets there.
        sink->watchdogTripped_.store(true, std::memory_order_release);
        sink->watchdogTripCount_.fetch_add(1, std::memory_order_relaxed);
    }
    // If CAS lost: watchdog already won the slot; no double-increment.

    // Wake the parked producer. Without this
    // the pacing thread stays blocked in waitForConsumer() forever (the data
    // callback has stopped on disconnect, so nothing else posts the wake) and every
    // command wedges on aaudioJob.join() under sessionMutex until a force-kill.
    // Unconditional (independent of the CAS outcome) — a stray extra token is
    // drained harmlessly. Safe from the error-callback thread: sem_post /
    // eventfd_write are async-signal-safe and lock-free, and the closing_ guard
    // above ensures the wake primitive is still alive (close() sets closing_ before
    // destroying it). The data-callback wake (above)
    // is the in-codebase precedent.
    sink->wakeProducer();
}

#endif  // VOX_AAUDIO_HOST_TEST

// ---------------------------------------------------------------------------
// runWatchdog() — dedicated non-RT helper thread.
//
// Thread lifecycle: started in start(); joined in close().
//
// Thread enumeration:
//   - Data callback thread: system-owned (AAudio runtime spawns it; we do not).
//   - Watchdog thread: Vox-owned (we construct and join it).
//   - Disconnect-recovery dispatcher: Kotlin coroutine, session-owned.
//
// Detection path if watchdog thread is killed externally:
//   The poll loop tests closing_ on every iteration.  External SIGKILL of this
//   thread is not detectable in-process; if it dies silently, watchdogTripped_
//   stays false (no false-DENIED — conservative in the safe direction).  The
//   session layer may implement its own liveness check by comparing
//   framesOfferedToRing vs framesRead if desired.
//
// Zero-allocation poll loop:
//   - All getters return int64_t primitives (no boxing).
//   - No per-iteration heap allocation.
//   - No STL container manipulation per iteration.
//   - The loop itself creates no temporaries that escape to the heap.
// ---------------------------------------------------------------------------

void AAudioSink::runWatchdog() {
#ifndef VOX_AAUDIO_HOST_TEST
    // Name the thread per KDoc claim (Vox-owned, named).
    pthread_setname_np(pthread_self(), "vox_wd_penitent");

    // Poll cadence: pollIntervalMs = max(framesPerBurst × 1000 / sampleRate, 1).
    // Derived from burst parameters — not a magic constant.
    // At 48k/256 burst: ~5 ms.  At 48k/96 burst: ~2 ms.  At 48k/512: ~10 ms.
    // Floor at 1 ms to bound CPU on degenerate HALs with framesPerBurst < 48.
    const int32_t sampleRate     = realizedSampleRate_ > 0 ? realizedSampleRate_ : 48000;
    const int32_t burst          = framesPerBurst_     > 0 ? framesPerBurst_     : 256;
    int64_t pollIntervalMs = static_cast<int64_t>(burst) * 1000 / sampleRate;
    if (pollIntervalMs < 1) pollIntervalMs = 1;

    WatchdogPhase phase       = WatchdogPhase::Startup;
    int64_t prevOffered       = 0;
    int64_t prevFramesRead    = 0;
    int32_t consecutiveStallPolls = 0;  // Running-phase consecutive-stall streak (time-normalised trip)

    // The loop exits on EITHER closing_ (session
    // teardown) OR watchdogRetire_ (reap-and-rearm on a resume re-start). A retire
    // exit is a clean handover — it falls through to watchdog_exit WITHOUT setting
    // watchdogTripped_/reconnectInFlight_ (those are set only in the Trip case).
    while (!closing_.load(std::memory_order_acquire) &&
           !watchdogRetire_.load(std::memory_order_acquire)) {
        struct timespec req{};
        req.tv_sec  = pollIntervalMs / 1000;
        req.tv_nsec = (pollIntervalMs % 1000) * 1000000L;
        nanosleep(&req, nullptr);

        if (closing_.load(std::memory_order_acquire) ||
            watchdogRetire_.load(std::memory_order_acquire)) break;

        // Primitive reads — zero allocation per iteration.
        const int64_t offered     = framesOfferedToRing_.load(std::memory_order_acquire);
        const int64_t framesRead  = getFramesRead();

        const int64_t startedTs = startedTimestampMs_.load(std::memory_order_acquire);
        const int64_t now       = nowMs();

        WatchdogSnapshot snap{
            .framesOfferedToRing = offered,
            .framesRead          = framesRead,
            .startedTimestampMs  = startedTs,
            .nowMs               = now,
            .prevOffered         = prevOffered,
            .prevFramesRead      = prevFramesRead,
            .framesPerBurst      = burst,
            .consecutiveStallPolls = consecutiveStallPolls,
        };

        // Branch on the unified per-poll decision (ExitStreamGone
        // has a real artifact path exercised by host tests).
        switch (watchdogDecision(phase, snap)) {
            case WatchdogDecision::ExitStreamGone:
                // getFramesRead returned a negative value — stream handle invalid/closed.
                // Treat as "stream gone" and exit WITHOUT tripping: the error callback
                // or close() path owns the reconnect signal.  Do NOT interpret this as
                // "framesRead did not advance."
                LOGI("Watchdog: getFramesRead returned error (%lld) — stream gone; exiting",
                     static_cast<long long>(framesRead));
                // CORRECTNESS BOUNDARY (do not refactor to break+fallthrough): this goto
                // skips the `prevFramesRead = framesRead` update below ON PURPOSE. On this
                // path framesRead is NEGATIVE (an error code); storing it into prevFramesRead
                // would corrupt the Running-phase delta check (framesReadDelta would compute
                // against a negative baseline and suppress a legitimate stall trip) if the
                // poll loop were ever resumed. The exit MUST bypass the prev-snapshot update.
                goto watchdog_exit;  // break would only exit the switch

            case WatchdogDecision::Trip: {
                LOGW("Watchdog TRIP: phase=%d offered=%lld framesRead=%lld elapsed=%lld ms",
                     static_cast<int>(phase),
                     static_cast<long long>(offered),
                     static_cast<long long>(framesRead),
                     static_cast<long long>(now - startedTs));

                // Dedup CAS: only the first of (watchdog-trip, errorCallback)
                // to CAS reconnectInFlight_ false→true wins the signal slot, preventing
                // double-increment of watchdogTripCount_ on a single disconnect event.
                bool expected = false;
                if (reconnectInFlight_.compare_exchange_strong(
                        expected, true,
                        std::memory_order_acq_rel,
                        std::memory_order_relaxed)) {
                    watchdogTripped_.store(true, std::memory_order_release);
                    watchdogTripCount_.fetch_add(1, std::memory_order_relaxed);
                }
                // The native producer reads these trip atomics in its free<=0 branch
                // and returns Reconnecting, off which the Kotlin session layer drives the reconnect.
                // This path does not call back into Kotlin.

                // Wake the parked producer
                // (same rationale as errorCallback). A silent-MMAP trip strands the
                // pacing thread in waitForConsumer() identically — the data callback
                // has stopped firing, which is exactly what tripped the watchdog.
                wakeProducer();
                goto watchdog_exit;
            }

            case WatchdogDecision::Continue:
                break;  // fall through to phase advance + prev-snapshot update
        }

        phase = nextWatchdogPhase(phase, snap);

        // Update the Running-phase stall streak BEFORE advancing prev* (watchdogStallThisPoll
        // reads the deltas against the still-current prev*). A pause (offeredDelta == 0) or any
        // poll where the HAL advanced resets the streak to 0 → only CONSECUTIVE stalls accumulate.
        consecutiveStallPolls = watchdogStallThisPoll(snap) ? consecutiveStallPolls + 1 : 0;
        prevOffered    = offered;
        prevFramesRead = framesRead;
    }

watchdog_exit:
    LOGI("Watchdog thread exiting");
#else
    // Host build: watchdog thread is not started (host tests exercise the FSM
    // logic via watchdogDecision / shouldWatchdogTrip / nextWatchdogPhase directly).
    (void)this;
#endif
}

}  // namespace aaudio
}  // namespace heretical
}  // namespace voxmachina
