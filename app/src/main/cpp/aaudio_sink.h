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
 * aaudio_sink.h — Vox Machina Penitent native AAudio sink.
 *
 * Namespace: voxmachina::heretical::aaudio
 *
 * FIDELITY DISCLAIMER:
 * This sink does NOT deliver bit-perfect audio.  Three reasons, each independently
 * sufficient:
 *   1. Android applies its volume curve at a site this Engine cannot witness.
 *   2. getSharingMode() == EXCLUSIVE is platform testimony, not Engine witness.
 *   3. "Probably bit-perfect" is the weasel qualifier this Engine refuses.
 * The strongest correct claim depends on the realized tier:
 *   - EXCLUSIVE tier: bits the Engine wrote reached the MMAP buffer; the platform
 *     reports an exclusive binding past it.  That is all.
 *   - SHARED tier (native rate accepted, mixer in path but firmware-carried): the
 *     Engine added no resampling at its negotiation layer; the path beyond is
 *     unwitnessed.  No exclusive/MMAP claim applies on this tier.
 *
 * ARCHITECTURE OVERVIEW:
 * - AAudioSink petitions ONE AAudio stream via a sequenced [EXCLUSIVE, SHARED] open
 *   at the source rate + concrete format (LOW_LATENCY on both tiers); accepts the
 *   first mode whose realized format AND rate both match the request (native
 *   gates rate per-mode), else declines to heretical.
 * - SPSC ring (single-producer: pacing thread via JNI; single-consumer: data callback).
 * - Data callback: zero-alloc, zero-mutex, zero-JVM; explicit memset zero-fill on
 *   short ring; always delivers exactly framesPerBurst frames.
 * - Wake primitive: POSIX sem_t — sem_wait on producer; sem_post from callback.
 *   eventfd fallback compiled-ready behind VOX_AAUDIO_WAKE_EVENTFD.
 * - Silent-MMAP watchdog: dedicated non-RT helper thread, time-based startup
 *   deadline (absolute check at t >= 500 ms), mid-session delta check.
 * - HandleRegistry: idempotent concurrent close via voxmachina::HandleRegistry<AAudioSink>.
 *
 * DESIGN INVARIANTS (answered in this file and aaudio_sink.cpp):
 *  - sem_post lock-freedom; eventfd fallback ready.
 *  - Ring sizing: tight-burst (< 128) × 8 / floor 512; standard (≥ 128) × 4 NO CAP
 *    (no 2048 cap: a cap starves the ring at high sample rates).
 *  - Zero-fill → mode-neutral burst integrity: protects the EXCLUSIVE/MMAP NOIRQ
 *    binding (Qualcomm) AND prevents SHARED-stream mixer underrun.
 *  - Watchdog no false-trip within 500 ms of first callback.
 *  - CPU envelope: no per-burst alloc; all hot-path work O(framesPerBurst).
 *  - Thread enumeration: data callback (system-owned), watchdog (Vox-owned, named).
 *  - Watchdog poll: zero allocation per iteration; primitive jlong getters.
 *  - Intentional-pause non-fire: both framesOfferedToRing and framesRead stationary.
 *  - 500 ms STARTED timeout (see start()).
 */

#pragma once

#ifndef VOX_AAUDIO_SINK_H
#define VOX_AAUDIO_SINK_H

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <cstring>       // memset, memcpy
#include <memory>
#include <thread>
#include "luminous_ring.h"   // the AAudio tap (read-only, RT-safe)
#include <semaphore.h>   // POSIX sem_t — bionic provides this unconditionally

// Eventfd fallback: compiled-ready, inactive by default.
// To enable: add -DVOX_AAUDIO_WAKE_EVENTFD to the compile options.
#ifdef VOX_AAUDIO_WAKE_EVENTFD
#  include <sys/eventfd.h>  // eventfd_write / eventfd_read
#endif

// AAudio is unconditionally available on minSdk 29 (Android 10+).
// During host-GTest builds the AAudio header is absent; we gate the
// real AAudio types behind VOX_AAUDIO_HOST_TEST so the device-independent
// logic (ring, watchdog FSM, sizing table) compiles on the host without
// the NDK.
#ifndef VOX_AAUDIO_HOST_TEST
#  include <aaudio/AAudio.h>
#else
// ---- Minimal stubs for host-GTest compilation -------------------------
// Only the types / constants referenced by device-independent logic are
// stubbed; AAudio API functions are NOT stubbed (host tests don't call them).
using AAudioStream         = void;
using AAudioStreamBuilder  = void;
using aaudio_result_t      = int32_t;
using aaudio_format_t      = int32_t;
using aaudio_sharing_mode_t = int32_t;
using aaudio_performance_mode_t = int32_t;
using aaudio_stream_state_t = int32_t;

static constexpr aaudio_result_t      AAUDIO_OK                 = 0;
static constexpr aaudio_sharing_mode_t AAUDIO_SHARING_MODE_EXCLUSIVE = 0;
static constexpr aaudio_sharing_mode_t AAUDIO_SHARING_MODE_SHARED   = 1;
// NDK aaudio.h truth: AAUDIO_FORMAT_PCM_I16 = 1, AAUDIO_FORMAT_PCM_FLOAT = 2.
static constexpr aaudio_format_t      AAUDIO_FORMAT_PCM_I16          = 1;
static constexpr aaudio_format_t      AAUDIO_FORMAT_PCM_FLOAT        = 2;
// AAUDIO_FORMAT_PCM_I24_PACKED and AAUDIO_FORMAT_PCM_I32 are API 31+ constants.
// Integer values match the AAudio.h enum: I24_PACKED = 3, I32 = 4.
// Declared here so host-GTest builds compile without the NDK header.
static constexpr aaudio_format_t      AAUDIO_FORMAT_PCM_I24_PACKED   = 3;
static constexpr aaudio_format_t      AAUDIO_FORMAT_PCM_I32          = 4;
static constexpr aaudio_format_t      AAUDIO_FORMAT_INVALID          = -1;
// Real AAudio.h enum values (NONE=10, POWER_SAVING=11, LOW_LATENCY=12) so host-GTest fidelity
// matches the device + the Kotlin card mapping (12/11/10).
static constexpr aaudio_performance_mode_t AAUDIO_PERFORMANCE_MODE_NONE         = 10;
static constexpr aaudio_performance_mode_t AAUDIO_PERFORMANCE_MODE_POWER_SAVING = 11;
static constexpr aaudio_performance_mode_t AAUDIO_PERFORMANCE_MODE_LOW_LATENCY  = 12;
// Real NDK AAudio.h aaudio_stream_state_t values (declaration order): UNINITIALIZED=0, UNKNOWN=1,
// OPEN=2, STARTING=3, STARTED=4, PAUSING=5, PAUSED=6, FLUSHING=7, FLUSHED=8, STOPPING=9, STOPPED=10,
// CLOSING=11, CLOSED=12, DISCONNECTED=13. Stub MUST match device reality (pinned by
// TruthfulTierSharingModeAbiTest) — a stub that lies is the trap that hid the sharing-mode inversion.
static constexpr aaudio_stream_state_t AAUDIO_STREAM_STATE_UNINITIALIZED = 0;
static constexpr aaudio_stream_state_t AAUDIO_STREAM_STATE_STARTING   = 3;
static constexpr aaudio_stream_state_t AAUDIO_STREAM_STATE_STARTED    = 4;
static constexpr aaudio_stream_state_t AAUDIO_STREAM_STATE_PAUSED     = 6;
static constexpr aaudio_stream_state_t AAUDIO_STREAM_STATE_STOPPED    = 10;
static constexpr int32_t              AAUDIO_SESSION_ID_NONE      = -1;
// -----------------------------------------------------------------------
#endif  // VOX_AAUDIO_HOST_TEST

namespace voxmachina {
namespace heretical {
namespace aaudio {

// ---------------------------------------------------------------------------
// WriteResult — returned by writeFloat() / writeBytes() to the JNI / pacing layer.
//
// ORDINAL CONTRACT (no compile-time cross-language
// enforcement exists between C++ and Kotlin sealed classes):
//   0 = Consumed     — frames accepted into ring
//   1 = Closed       — sink is closing; caller drops frames and exits
//   2 = Reconnecting — mid-session error; caller drops frames and resyncs
//   3 = Error        — hard error; session should abort
//
// The Kotlin sealed class MUST preserve this exact ordinal assignment.
// The JNI bridge (aaudio_sink_jni.cpp) maps these values to jint constants
// kWriteConsumed/kWriteClosed/kWriteReconnecting/kWriteError — if this enum
// changes, the JNI bridge AND the Kotlin sealed class must be updated atomically.
//
// NOTE: Reconnecting signals a mid-session disconnect.  It is normally a
// Kotlin-session-owned state, synthesised by the Kotlin pacing layer when it
// detects isWatchdogTripped().
//
// EXCEPTION: the native producer (writeFloat / writeBytes)
// ALSO emits Reconnecting directly when it is parked on a FULL ring and observes
// the disconnect/watchdog trip atomics in its free<=0 branch.  This is required,
// not optional: on disconnect the data callback dies, so the ring never drains;
// the producer would re-park forever, and the Kotlin pacing layer cannot poll
// isWatchdogTripped() while the producer is blocked mid-chunk inside the native
// write (writeFloat does not return until the whole chunk is consumed).  The
// Kotlin Reconnecting handling is idempotent w.r.t. the dedup CAS, so a
// native-emitted Reconnecting and a Kotlin-synthesised one cannot double-drive
// the reconnect.
// ---------------------------------------------------------------------------
enum class WriteResult : int32_t {
    Consumed     = 0,  // frames accepted into ring
    Closed       = 1,  // sink is closing; caller drops frames and exits
    Reconnecting = 2,  // mid-session disconnect; normally Kotlin-synthesised, ALSO emitted
                       // natively from the writeFloat/writeBytes free<=0 branch — see block above
    Error        = 3,  // hard error; session should abort
};

// ---------------------------------------------------------------------------
// Ring sizing helper — exposed in header for host-GTest verification.
//
// Table:
//   framesPerBurst < 128  → multiplier = ×8, floor = 512  (tight-burst branch)
//   framesPerBurst ≥ 128  → multiplier = ×4, NO CAP        (no 2048 cap)
//
// The ≥128 branch has no `min(…, 2048)` cap, which prevents ring starvation at
// high sample rates (e.g. 352.8 kHz with a 20 ms legacy burst → framesPerBurst = 7056 →
// ring = 7056×4 = 28224 frames).  With a cap of 2048, framesPerBurst > 512 would cause
// `available < framesPerBurst` on every callback → 100% zero-fill → stuttery playback.
// There is no cap; `ring ≥ framesPerBurst` holds automatically (4×burst ≥ burst).
// Memory at N=4: ~221 KB @ 352.8k, ~480 KB @ hypothetical 768k — both trivial; allocation is
// one-shot in open(), OFF the RT callback path.
//
// Rate-based time-floor:
// A second sizing path: timeFloor = realizedSampleRateHz × floorMs / 1000.
// The function returns max(burstDerived, timeFloor).  This guarantees the ring is deep enough
// to absorb a pathological scheduler stall on the music path (not interactive-latency-critical).
// Memory ceiling: max realistic rate 352.8 kHz × 150 ms × 8 bytes (float32 stereo) ≈ 423 KB —
// bounded.  Both sizing paths are rate-bounded; the 16384 burst ceiling in open() caps the
// burst-derived path; the rate-based path is inherently bounded by realizedSampleRateHz.
//
// framesPerBurst_ is additionally clamped at read-back (aaudio_sink.cpp) to ≤16384 to defend
// against a pathological HAL reporting an absurd burst (else 4×huge → tens-of-MB alloc from the
// burst-derived path).  The rate-based time-floor path is separately bounded by the realized rate.
// See open() for the ceiling clamp.
//
// Table rows (burst-derived values, exact, verified by aaudio_sink_tests.cpp):
//   burst  96 → max(96×8,  512) = 768        (tight branch)
//   burst 127 → max(127×8, 512) = 1016       (tight branch)
//   burst 128 → 128×4 = 512                  (step-down at threshold, documented not a bug)
//   burst 256 → 1024
//   burst 480 → 1920
//   burst 768 → 768×4 = 3072                 (uncapped)
//   burst 882 → 882×4 = 3528                 (44.1k@20ms)
//   burst 3528 → 3528×4 = 14112              (176.4k@20ms)
//   burst 7056 → 7056×4 = 28224              (352.8k@20ms, field-defect burst)
//   burst 15360 → 15360×4 = 61440            (768k@20ms)
// Time-floor examples at floorMs=150 (call site):
//   44100 Hz → 6615 frames; 48000 Hz → 7200; 96000 Hz → 14400; 176400 Hz → 26460;
//   352800 Hz → 52920 — all dominate a small burst; a large burst dominates the floor.
// ---------------------------------------------------------------------------
inline int32_t computeRingCapacityFrames(int32_t framesPerBurst,
                                         int32_t realizedSampleRateHz,
                                         int32_t floorMs) noexcept {
    // Burst-derived sizing (no cap; ring ≥ framesPerBurst automatically).
    int32_t burstDerived;
    if (framesPerBurst <= 0) {
        burstDerived = 512;   // defensive floor
    } else if (framesPerBurst < 128) {
        // Tight-burst HAL floor: × 8, minimum 512 frames.
        int32_t candidate = framesPerBurst * 8;
        burstDerived = candidate < 512 ? 512 : candidate;
    } else {
        // Standard formula: × 4, no cap.
        burstDerived = framesPerBurst * 4;
    }

    // Rate-based time-floor: guarantees the ring holds at least floorMs of
    // audio at the realized sample rate.  int64 multiply avoids overflow at high rates/floors.
    int32_t timeFloor = 0;
    if (realizedSampleRateHz > 0 && floorMs > 0) {
        timeFloor = static_cast<int32_t>(
            static_cast<int64_t>(realizedSampleRateHz) * floorMs / 1000);
    }

    return burstDerived > timeFloor ? burstDerived : timeFloor;
}

// ---------------------------------------------------------------------------
// bytesPerSample — for AAudio format codes.
// Returns 0 on unknown format (caller should treat as error).
// ---------------------------------------------------------------------------
inline int32_t bytesPerSampleForFormat(aaudio_format_t fmt) noexcept {
    if (fmt == AAUDIO_FORMAT_PCM_FLOAT)      return 4;  // float32 — 4 bytes
    if (fmt == AAUDIO_FORMAT_PCM_I16)        return 2;  // signed 16-bit LE — 2 bytes
    if (fmt == AAUDIO_FORMAT_PCM_I24_PACKED) return 3;  // packed 24-bit LE (S24_3LE) — 3 bytes; matches libFLAC S24_3LE stride
    if (fmt == AAUDIO_FORMAT_PCM_I32)        return 4;  // signed 32-bit LE (S32_LE) — 4 bytes; matches libFLAC S32_LE stride
    // Unknown format — returns 0. Callers check for 0 and treat as error / fall back to float.
    return 0;
}

// ---------------------------------------------------------------------------
// estimatedRingLatencyMs — format-independent (the ring unit is frames).
// The time the ring buffers is ringCapacityFrames / sampleRate; bytesPerFrame
// does not enter this computation.
// ---------------------------------------------------------------------------
inline int64_t estimatedRingLatencyMs(int32_t ringCapacityFrames,
                                      int32_t sampleRate) noexcept {
    if (sampleRate <= 0) return 0;
    return static_cast<int64_t>(ringCapacityFrames) * 1000 / sampleRate;
}

// ---------------------------------------------------------------------------
// consumeFramesWithZeroFill — extracted RT data-callback consume+zero-fill logic.
//
// Pure free function: called by BOTH the production dataCallback (device build)
// AND the host-GTest harness.  Tests therefore exercise the SHIPPED logic
// rather than a manually maintained transcription.
//
// CONTRACT (inherited from dataCallback Invariant 1):
//   - Zero heap allocation (all parameters are caller-provided storage).
//   - Zero mutex / lock / syscall.
//   - Zero JNI / JVM call.
//   - Always writes exactly framesPerBurst * bytesPerFrame bytes to `out`.
//   - Explicit memset zero-fill on short ring.
//   - Increments the appropriate zeroFill counter atomically when zero-fill fires:
//       draining==true  → drainZeroFillCount (deliberate EOF-drain silence)
//       draining==false → zeroFillCount       (starvation event, diagnostic)
//   - Publishes head advance with release ordering.
//   - RETURNS the number of frames actually consumed from the ring (the leading frames of `out`); the
//     remaining framesPerBurst - consumed frames are zero-fill. The Luminous tap reduces ONLY
//     the consumed frames, so zero-filled silence is never drawn as content.
//
// Parameters:
//   ringBuffer         — raw ring byte buffer (size >= ringCapacityFrames * bytesPerFrame)
//   head               — atomic head counter (int64, consumer-advances)
//   tail               — atomic tail counter (int64, producer-advances)
//   ringCapacityFrames — logical capacity in frames
//   framesPerBurst     — number of frames to deliver to `out`
//   bytesPerFrame      — bytes per frame (channelCount × bytesPerSample)
//   out                — destination buffer (exactly framesPerBurst * bytesPerFrame bytes)
//   zeroFillCount      — starvation diagnostic counter (incremented when zero-fill fires and
//                        draining==false)
//   drainZeroFillCount — deliberate-drain silence counter (incremented when draining==true)
//   draining           — RT-safe atomic flag: true during drainToEmpty(), false otherwise.
//                        Set by the producer control path; read here with relaxed ordering
//                        (no JVM, no mutex — Invariant 1 preserved).
// ---------------------------------------------------------------------------
inline int32_t consumeFramesWithZeroFill(
        const uint8_t*              ringBuffer,
        std::atomic<int64_t>&       head,
        const std::atomic<int64_t>& tail,
        int32_t                     ringCapacityFrames,
        int32_t                     framesPerBurst,
        int32_t                     bytesPerFrame,
        void*                       out,
        std::atomic<int64_t>&       zeroFillCount,
        std::atomic<int64_t>&       drainZeroFillCount,
        const std::atomic<bool>&    draining) noexcept {

    int64_t t     = tail.load(std::memory_order_acquire);
    int64_t h     = head.load(std::memory_order_relaxed);
    int64_t avail = t - h;
    // Clamp: under normal SPSC operation avail <= ringCapacityFrames.
    if (avail > static_cast<int64_t>(ringCapacityFrames)) {
        avail = static_cast<int64_t>(ringCapacityFrames);
    }
    int32_t available = static_cast<int32_t>(avail < 0 ? 0 : avail);

    uint8_t* dst = static_cast<uint8_t*>(out);

    if (available >= framesPerBurst) {
        // Happy path: copy framesPerBurst frames from the ring with wraparound.
        int64_t h_cur     = h;
        int32_t remaining = framesPerBurst;
        while (remaining > 0) {
            int32_t slot   = static_cast<int32_t>(h_cur % ringCapacityFrames);
            int32_t runLen = ringCapacityFrames - slot;
            if (runLen > remaining) runLen = remaining;
            std::memcpy(dst,
                        ringBuffer + static_cast<size_t>(slot) * bytesPerFrame,
                        static_cast<size_t>(runLen) * bytesPerFrame);
            dst   += static_cast<size_t>(runLen) * bytesPerFrame;
            h_cur += runLen;
            remaining -= runLen;
        }
        head.store(h_cur, std::memory_order_release);
        return framesPerBurst;
    } else {
        // Short ring (Qualcomm EXCLUSIVE MMAP NOIRQ): copy what
        // is available, then explicit memset zero-fill of the shortfall.
        // ALWAYS deliver exactly framesPerBurst frames; stale-buffer reliance forbidden.
        if (available > 0) {
            int64_t h_cur     = h;
            int32_t remaining = available;
            while (remaining > 0) {
                int32_t slot   = static_cast<int32_t>(h_cur % ringCapacityFrames);
                int32_t runLen = ringCapacityFrames - slot;
                if (runLen > remaining) runLen = remaining;
                std::memcpy(dst,
                            ringBuffer + static_cast<size_t>(slot) * bytesPerFrame,
                            static_cast<size_t>(runLen) * bytesPerFrame);
                dst   += static_cast<size_t>(runLen) * bytesPerFrame;
                h_cur += runLen;
                remaining -= runLen;
            }
            head.store(h_cur, std::memory_order_release);
        }
        // Zero-fill shortfall.
        // Route to the appropriate diagnostic counter depending on whether
        // we are in a deliberate EOF drain (draining_==true) or a genuine starvation
        // event.  RT-safe: atomic bool read with relaxed ordering — no JVM, no mutex,
        // no syscall.  Invariant 1 is fully preserved.
        int32_t shortfall = framesPerBurst - available;
        std::memset(static_cast<uint8_t*>(out)
                        + static_cast<size_t>(available) * bytesPerFrame,
                    0,
                    static_cast<size_t>(shortfall) * bytesPerFrame);
        if (draining.load(std::memory_order_relaxed)) {
            drainZeroFillCount.fetch_add(1, std::memory_order_relaxed);
        } else {
            zeroFillCount.fetch_add(1, std::memory_order_relaxed);
        }
        return available;
    }
}

// ---------------------------------------------------------------------------
// drainDone — pure, host-callable drain done-condition building block.
//
// The BASE tier-split done-condition as a pure free function so host-GTest can call the SHIPPED
// logic directly rather than reconstructing the arithmetic. NOTE: drainToEmpty()'s live loop
// calls drainDoneOrStalled() (below), NOT this function directly —
// drainDoneOrStalled delegates to this exact EXCLUSIVE condition and extends the SHARED condition
// with stall-plateau detection. drainDone is retained as the underlying base-condition building
// block and for its own GTest coverage; it is not the loop's direct decision site.
//
// EXCLUSIVE tier: ring is empty — (ringTail - ringHead) == 0.
// SHARED tier:    framesRead >= framesOffered (and framesRead >= 0 so a stream-gone error
//                 return is not misinterpreted as done).
//
// Does NOT include the timeout check, the closing_ guard, or the nanosleep — those are
// device-only sequencing and belong in drainToEmpty().  The decision whether the drain is
// finished is the host-testable portion.
//
// Parameters:
//   exclusive  — true if the realized sharing mode is AAUDIO_SHARING_MODE_EXCLUSIVE.
//   ringTail   — current ring tail (producer side).
//   ringHead   — current ring head (consumer side).
//   framesRead — raw return from AAudioStream_getFramesRead (negative = stream gone).
//   offered    — framesOfferedToRing_ snapshot taken at drain entry (frozen; producer stopped).
// ---------------------------------------------------------------------------
inline bool drainDone(bool    exclusive,
                      int64_t ringTail,
                      int64_t ringHead,
                      int64_t framesRead,
                      int64_t offered) noexcept {
    if (exclusive) {
        return (ringTail - ringHead) == 0;
    } else {
        return (framesRead >= 0) && (framesRead >= offered);
    }
}

// ---------------------------------------------------------------------------
// (A) effectiveDrainTimeoutMs — content-aware timeout cap.
//
// Pure, host-testable free function.  Caps the flat passedTimeoutMs at a value
// derived from actual ring fill so the drain wait cannot exceed the real content
// duration + a margin.
//
// Formula: min(passedTimeoutMs, (int32)(ringFillFrames * 1000 / realizedSampleRateHz) + marginMs)
// Floor: result is always >= marginMs (prevents cutting a tail whose content time
//        is shorter than the margin).
// Rate guard: if realizedSampleRateHz <= 0, returns passedTimeoutMs unchanged
//             (cannot compute content time — fall back to the flat timeout).
// Overflow guard: multiply uses int64 to avoid overflow at high rates/fills.
//
// Parameters:
//   ringFillFrames      — frames in the ring at drain entry (ringTail_ - ringHead_,
//                         read before the loop; frozen because producer has stopped).
//   realizedSampleRateHz — stream sample rate from open().  Must be > 0 for the cap
//                          to be applied (guard: returns passedTimeoutMs if <= 0).
//   passedTimeoutMs     — the flat timeout passed by the caller (e.g. kEofDrainTimeoutMs).
//   marginMs            — headroom added above content time (kDrainMarginMs).
//
// Example: 150 ms-full ring @ 48 kHz → content = ~150 ms → cap = 200 ms (< 300 ms flat).
// ---------------------------------------------------------------------------
static constexpr int32_t kDrainMarginMs = 50;

inline int32_t effectiveDrainTimeoutMs(int64_t ringFillFrames,
                                       int32_t realizedSampleRateHz,
                                       int32_t passedTimeoutMs,
                                       int32_t marginMs) noexcept {
    if (realizedSampleRateHz <= 0) {
        return passedTimeoutMs;  // cannot compute content time — keep flat timeout
    }
    // int64 multiply to avoid overflow at high sample rates or large fill counts.
    int32_t contentMs = static_cast<int32_t>(
        static_cast<int64_t>(ringFillFrames) * 1000 / realizedSampleRateHz);
    int32_t cap = contentMs + marginMs;
    // Floor: cap is always >= marginMs (never cut a still-valid tail shorter than the margin).
    if (cap < marginMs) cap = marginMs;
    // Return whichever is smaller: the content-derived cap OR the passed flat timeout.
    return cap < passedTimeoutMs ? cap : passedTimeoutMs;
}

// ---------------------------------------------------------------------------
// (B) drainDoneOrStalled — extended DONE-OR-STALL condition (SHARED tier only).
//
// Pure, host-testable free function.  Extends drainDone() with a SHARED-tier
// stall-detection exit: if getFramesRead() has plateaued for kDrainStallPolls
// consecutive polls (AudioFlinger mixer residual has drained and the counter is
// not advancing), the drain is considered finished even if framesRead < offered.
//
// EXCLUSIVE: identical to drainDone(exclusive=true) — stall detection is NEVER
//            applied on the EXCLUSIVE tier.  tail==head is exact and sufficient;
//            adding stall logic would obscure the exact condition.
// SHARED:    (framesRead >= offered) || (stallPolls >= stallLimit)
//            The OR allows either the normal completion or the stall exit to fire.
//
// Parameters:
//   exclusive  — true iff AAUDIO_SHARING_MODE_EXCLUSIVE.
//   ringTail   — ring tail counter (used for EXCLUSIVE done-check only).
//   ringHead   — ring head counter (used for EXCLUSIVE done-check only).
//   framesRead — raw return from AAudioStream_getFramesRead (negative = stream gone).
//   offered    — framesOfferedToRing_ snapshot at drain entry.
//   stallPolls — count of consecutive polls where framesRead did not advance
//                (maintained by the drainToEmpty loop; reset to 0 on any advance).
//   stallLimit — trip threshold (kDrainStallPolls).
//
// The real drainToEmpty loop CALLS this function (not inline arithmetic) so host
// GTests exercise the shipped decision.
// ---------------------------------------------------------------------------
static constexpr int32_t kDrainStallPolls = 4;

inline bool drainDoneOrStalled(bool    exclusive,
                               int64_t ringTail,
                               int64_t ringHead,
                               int64_t framesRead,
                               int64_t offered,
                               int32_t stallPolls,
                               int32_t stallLimit) noexcept {
    if (exclusive) {
        // EXCLUSIVE: exact condition only — stall detection NOT applied.
        return (ringTail - ringHead) == 0;
    } else {
        // SHARED: normal completion OR stall-plateau exit.
        // The framesRead >= 0 guard is preserved from drainDone() to prevent
        // a stream-gone error return from being misinterpreted as "done".
        const bool normalDone = (framesRead >= 0) && (framesRead >= offered);
        const bool stalledDone = (stallPolls >= stallLimit);
        return normalDone || stalledDone;
    }
}

// ---------------------------------------------------------------------------
// WatchdogState — FSM for the silent-MMAP watchdog.
// Exposed in the header so aaudio_sink_tests.cpp can exercise the state
// transitions without an AAudio device.
//
// Startup phase:  t < 500 ms after STARTED
//   Trip only if framesOfferedToRing > framesPerBurst × 8 AND framesRead == 0.
// Absolute phase: t >= 500 ms after STARTED
//   Trip if framesRead == 0 at ANY poll (the pathology IS callback-never-fires).
// Running phase:  framesRead > 0 first observed
//   Trip after kWatchdogRunningStallTripPolls CONSECUTIVE stall polls (offered advances while
//   framesRead does not) — time-normalised / rate-independent; a single stale getFramesRead
//   read cannot false-trip.
//
// No false-trip within 500 ms — startup phase is relaxed.
// Intentional pause — BOTH counters stationary → delta = 0 → no trip.
// ---------------------------------------------------------------------------
enum class WatchdogPhase {
    Startup,   // t < 500 ms after STARTED
    Absolute,  // t >= 500 ms after STARTED; framesRead still == 0
    Running,   // framesRead > 0 first observed
};

struct WatchdogSnapshot {
    int64_t framesOfferedToRing;  // producer-side atomic, read by watchdog
    int64_t framesRead;           // AAudioStream_getFramesRead result
    int64_t startedTimestampMs;   // wallclock ms at STARTED confirmation
    int64_t nowMs;                // wallclock ms at poll time
    int64_t prevOffered;          // offered at previous poll (for delta)
    int64_t prevFramesRead;       // framesRead at previous poll (for delta)
    int32_t framesPerBurst;
    int32_t consecutiveStallPolls; // Running phase: count of consecutive PRIOR polls that
                                   // stalled (offered advanced, framesRead did not); excludes
                                   // this poll. Maintained by runWatchdog. Default 0.
};

// Running-phase wedge trip requires this many CONSECUTIVE stalled polls (each poll ≈ one
// burst period) — a time-normalised threshold, rate-independent (a single-poll
// `offeredDelta > burst×4` magnitude could false-trip on a single stale
// getFramesRead read and slow-trip at high sample rates).
static constexpr int32_t kWatchdogRunningStallTripPolls = 4;

// A "stall" this poll: the producer offered new frames but the HAL consumed none.
// An intentional pause is NOT a stall (offeredDelta == 0).
inline bool watchdogStallThisPoll(const WatchdogSnapshot& s) noexcept {
    return (s.framesOfferedToRing - s.prevOffered > 0) &&
           (s.framesRead - s.prevFramesRead == 0);
}

// Returns true if the watchdog should TRIP given the snapshot.
// Pure function — testable without AAudio.
//
// Error-return discipline: if framesRead is returned as a
// negative value, the caller MUST detect this BEFORE calling shouldWatchdogTrip
// and skip the call (exit the poll loop — stream-gone, not a trip).
inline bool shouldWatchdogTrip(WatchdogPhase phase,
                                const WatchdogSnapshot& s) noexcept {
    int64_t elapsedMs = s.nowMs - s.startedTimestampMs;
    switch (phase) {
        case WatchdogPhase::Startup:
            // Relaxed: only trip on extreme producer imbalance while callback silent.
            // t < 500 ms; absorbs cold-start DMA init window.
            if (elapsedMs < 500) {
                return (s.framesOfferedToRing > static_cast<int64_t>(s.framesPerBurst) * 8)
                       && (s.framesRead == 0);
            }
            // t >= 500 ms: transition to Absolute check (caller updates phase).
            // Fall through to Absolute logic for the same snapshot.
            [[fallthrough]];
        case WatchdogPhase::Absolute:
            // Absolute: any poll after deadline with framesRead == 0 is a trip.
            // (The startup phase prevents this before 500 ms elapses.)
            return (s.framesRead == 0);
        case WatchdogPhase::Running:
            // Mid-session wedge: producer offering, HAL consuming nothing. TRIP only after
            // kWatchdogRunningStallTripPolls CONSECUTIVE stalled polls (time-normalised; each
            // poll ≈ one burst period) — a single stale getFramesRead read can no longer
            // false-trip a healthy stream, and trip latency no longer scales with sample rate.
            // A pause has offeredDelta == 0 → not a stall → streak resets → no trip.
            return watchdogStallThisPoll(s)
                   && (s.consecutiveStallPolls + 1 >= kWatchdogRunningStallTripPolls);
    }
    return false;  // unreachable; silence -Wreturn-type
}

// Determine the next watchdog phase given current phase and snapshot.
// Called after shouldWatchdogTrip to advance the FSM.
inline WatchdogPhase nextWatchdogPhase(WatchdogPhase current,
                                       const WatchdogSnapshot& s) noexcept {
    int64_t elapsedMs = s.nowMs - s.startedTimestampMs;
    switch (current) {
        case WatchdogPhase::Startup:
            if (s.framesRead > 0)  return WatchdogPhase::Running;
            if (elapsedMs >= 500)  return WatchdogPhase::Absolute;
            return WatchdogPhase::Startup;
        case WatchdogPhase::Absolute:
            if (s.framesRead > 0)  return WatchdogPhase::Running;
            return WatchdogPhase::Absolute;
        case WatchdogPhase::Running:
            return WatchdogPhase::Running;
    }
    return current;  // unreachable
}

// ---------------------------------------------------------------------------
// WatchdogDecision — per-poll outcome returned by watchdogDecision().
//
// Extracted as a pure, host-visible function so the error-exit branch
// (ExitStreamGone) is covered by host-GTest alongside Trip and Continue.
// The runWatchdog() loop switches on this enum; no inline decision logic
// lives in the loop body.
// ---------------------------------------------------------------------------
enum class WatchdogDecision {
    Continue,       // keep polling — no anomaly detected
    Trip,           // silent-MMAP detected — set flags and exit
    ExitStreamGone, // getFramesRead() returned error (<0) — stream already gone;
                    // exit WITHOUT setting watchdogTripped_ (error/close path owns it)
};

// Pure function — testable without an AAudio device or a live sink.
//
// Precondition: s.framesRead is the raw return value of getFramesRead().
// A negative value means the stream handle is invalid / closed; that is
// ExitStreamGone, not a watchdog trip.
inline WatchdogDecision watchdogDecision(WatchdogPhase phase,
                                         const WatchdogSnapshot& s) noexcept {
    if (s.framesRead < 0) return WatchdogDecision::ExitStreamGone;
    return shouldWatchdogTrip(phase, s)
               ? WatchdogDecision::Trip
               : WatchdogDecision::Continue;
}

// ---------------------------------------------------------------------------
// AAudioSink — the main sink class.
//
// CPU envelope: No dynamic allocation on the hot path.
// The ring buffer is a single heap allocation at open() time; the data
// callback is a fixed-work O(framesPerBurst) memcpy + optional memset.
// ---------------------------------------------------------------------------
class AAudioSink {
public:
    // -----------------------------------------------------------------------
    // Construction / destruction
    // -----------------------------------------------------------------------

    /**
     * Construct a sink configured for the requested (sampleRate, format,
     * channelCount, deviceId).  No AAudio stream is opened yet — call open().
     *
     * deviceId must be non-zero (charter.PE2: never setDeviceId(0)).
     */
    explicit AAudioSink(int32_t sampleRate,
                        aaudio_format_t format,
                        int32_t channelCount,
                        int32_t deviceId,
                        int32_t originDepthBits = 0) noexcept;   // Luminous: kF32 origin depth (0 = float/unknown)

    // Non-copyable, non-movable (owned by HandleRegistry).
    AAudioSink(const AAudioSink&) = delete;
    AAudioSink& operator=(const AAudioSink&) = delete;

    ~AAudioSink();

    // -----------------------------------------------------------------------
    // Lifecycle
    // -----------------------------------------------------------------------

    /**
     * Open an AAudio stream via the sequenced [EXCLUSIVE, SHARED] native petition
     * (LOW_LATENCY on both tiers), at the source rate + concrete requested format.
     * The first mode whose REALIZED format AND rate both match the request wins; if no
     * mode matches, the petition declines (returns an error) to heretical.
     * (Native owns rate AND format equality per-mode; the posture decision is Kotlin's.)
     *
     * On success: ring is allocated, watchdog thread started, realized params
     * (sharingMode, sampleRate, format, framesPerBurst) are readable via getters.
     *
     * Returns AAUDIO_OK on success; negative AAudio error code on failure.
     */
    aaudio_result_t open();

    /**
     * Start the stream.  Issues AAudioStream_requestStart, then
     * AAudioStream_waitForStateChange(STARTING→STARTED, 500 ms).
     *
     * 500 ms timeout: 200 ms produces deterministic
     * false-DENIED on cold-USB DMA init (observed latency up to ~400 ms).
     * 500 ms sits inside the 700 ms reconnect window.
     * AAudio waitForStateChange blocks on kernel event; no busy-wait cost.
     *
     * Records the STARTED timestamp used by the watchdog startup deadline.
     *
     * Returns AAUDIO_OK only on confirmed STARTED; returns error otherwise.
     */
    aaudio_result_t start();

    /** Pause the stream.  Pacing thread should stop offering frames first. */
    aaudio_result_t pause();

    aaudio_result_t stop();

    /**
     * EOF-drain — wait for the HAL to consume all buffered frames before stopping.
     *
     * Called by the Kotlin pacing layer on genuine EOF
     * BEFORE sink.stop(), so the last ~150 ms of audio (deep ring fill) reaches the DAC
     * instead of being truncated.
     *
     * DONE-CONDITION (tier-split):
     *   EXCLUSIVE (realizedSharingMode_ == AAUDIO_SHARING_MODE_EXCLUSIVE):
     *     ring is empty: (ringTail_ - ringHead_) == 0.
     *   SHARED:
     *     AAudioStream_getFramesRead() >= framesOfferedToRing_ (AAudio FIFO truth;
     *     ~20–40 ms AudioFlinger mixer residual remains, accepted).
     *
     * SILENCE CONTRACT: does NOT feed silence — feeding silence would advance
     * framesOfferedToRing_ and trip the Running-phase watchdog.
     * The producer is already stopped when this is called (pacing loop has exited its
     * while-guard), so framesOfferedToRing_ is frozen — drain by WAITING only.
     *
     * BOUNDED TIMEOUT: exits when the ring is drained OR timeoutMs elapses.
     * A disconnected / dead HAL at EOF must NOT hang teardown.
     * The wait loop polls at the burst cadence (pollIntervalMs = framesPerBurst×1000/rate,
     * floor 1ms) — same cadence as the watchdog.
     *
     * DRAIN FLAG: sets draining_ = true at entry, false at exit.  The data callback reads
     * draining_ via relaxed atomic load to route zero-fills to drainZeroFillCount_ instead
     * of zeroFillCount_ (deliberate silence vs. starvation split).
     *
     * @param timeoutMs Maximum time to wait in milliseconds. Must be >= 250.
     *                  kEofDrainTimeoutMs (300 ms) is the recommended value.
     */
    void drainToEmpty(int32_t timeoutMs) noexcept;

    /**
     * Close the sink.  Sequence:
     *   1. Set closing_ atomic (subsequent writes return Closed without touching ring).
     *   2. Explicit sem_post() — wakes pacing thread if blocked in sem_wait.
     *      Without this: close deadlocks when the pacing thread is mid-sem_wait
     *      (silent-MMAP scenario: watchdog trip → close → pacing thread blocked
     *      on sem that will never be posted from the dead stream).
     *   3. Join watchdog thread (exits when closing_ is observed).
     *   4. Flush ring (reset head/tail to 0).
     *   5. Stop + close AAudio stream idempotently.
     *
     * Idempotent: calling close() twice is safe (second call is a no-op once
     * closing_ is set; HandleRegistry::Destroy handles the external lifetime).
     */
    void close();

    // -----------------------------------------------------------------------
    // Producer write API — called from the pacing thread via JNI.
    //
    // sem_post: on bionic, sem_post is lock-free when no
    // waiter is present (atomic increment, no syscall).  When a waiter is
    // present, a single FUTEX_WAKE is issued (~1–2 µs on ARM big-core).
    // Steady-state at 48k/256-frame bursts: ~200 posts/sec = sub-ms/sec total.
    //
    // The pacing thread blocks on sem_wait when the ring is full.  It unblocks
    // when the data callback calls sem_post after draining a burst.
    //
    // eventfd fallback (compiled-ready, default build uses sem):
    //   #ifdef VOX_AAUDIO_WAKE_EVENTFD
    //     data callback → non-blocking eventfd_write(&wakeEventfd_, 1)
    //     pacing thread → blocking eventfd_read(&wakeEventfd_, &val)
    //   #endif
    // -----------------------------------------------------------------------

    /**
     * Write float frames into the SPSC ring.  Blocks on sem_wait if ring full.
     * Returns Closed if sink is closing; Error on internal fault.
     *
     * NOTE: Reconnecting is normally a Kotlin-session-owned state synthesised by the
     * Kotlin pacing layer.  EXCEPTION: this
     * function ALSO returns Reconnecting directly when it is parked on a full ring and
     * observes the disconnect/watchdog trip atomics in its free<=0 branch — otherwise the
     * dead-data-callback ring would never drain and the producer would re-park forever.
     * See the WriteResult enum block for the full rationale.
     */
    WriteResult writeFloat(const float* frames, int32_t frameCount);

    /**
     * Write packed-byte frames into the SPSC ring.  Blocks on sem_wait if full.
     * Returns Closed if sink is closing; Error on internal fault.
     *
     * NOTE: same Reconnecting contract as writeFloat — it ALSO returns Reconnecting from
     * its own free<=0 branch on a disconnect/watchdog trip.
     * See the WriteResult enum block for the rationale.
     */
    WriteResult writeBytes(const uint8_t* bytes, int32_t byteCount);

    // -----------------------------------------------------------------------
    // Getters — consumed by JNI layer for Kotlin readback.
    // All return primitives (int32_t / int64_t) — no boxing, zero GC pressure.
    // -----------------------------------------------------------------------

    /** Channel count (set at construction, unchanged through open/close). */
    int32_t               getChannelCount()    const noexcept { return channelCount_; }
    /** Realized sharing mode after open().  EXCLUSIVE = 0, SHARED = 1 (NDK AAudio.h). */
    aaudio_sharing_mode_t getSharingMode()     const noexcept { return realizedSharingMode_; }
    /** Realized sample rate after open(). */
    int32_t               getSampleRate()      const noexcept { return realizedSampleRate_; }
    /** Realized AAudio format after open(). */
    aaudio_format_t       getFormat()          const noexcept { return realizedFormat_; }
    /** Realized framesPerBurst after open(). */
    int32_t               getFramesPerBurst()  const noexcept { return framesPerBurst_; }
    /** Realized performance mode after open(). LOW_LATENCY=12, POWER_SAVING=11, NONE=10.
     *  ASSERTED-register signal only: a realized LOW_LATENCY stream may still be FastMixer-served,
     *  so this is NOT proof of mixer bypass. */
    aaudio_performance_mode_t getPerformanceMode() const noexcept { return realizedPerformanceMode_; }
    /** Framework-conversion disqualifier (API 34+): 0=unknown(pre-34) 1=matched 2=diverged.
     *  Value 2 is a WITNESSED-NEGATIVE — the framework is converting format/rate/channels, so the
     *  mixer is definitively in the path. Value 1 does NOT prove the absence of mixing/effects. */
    int32_t               getFrameworkConversion() const noexcept { return frameworkConversion_; }
    /** Hardware-endpoint sample rate after open() (API 34+; 0 = unknown / pre-34).
     *  A REPORTED lower-layer witness (AAudio testimony, NOT a wire
     *  measurement) — disclosed in the Endpoint Rate row alongside the realized stream rate. */
    int32_t               getHardwareSampleRate() const noexcept { return hardwareSampleRate_; }
    /** Hardware-endpoint format after open() (API 34+; raw aaudio_format_t; 0 = unknown / pre-34).
     *  The raw aaudio_format_t is carried THROUGH HereticalAAudioSink
     *  (in RealizedFormat) and translated ONCE at COMMIT in HereticalSessionFactory (the
     *  aaudioFormatToEncoding call), reusing the same translation as the realized format — no native
     *  mapping here. */
    aaudio_format_t       getHardwareFormat()     const noexcept { return hardwareFormat_; }

    /**
     * framesRead — number of frames AAudio has consumed from the MMAP buffer
     * since stream open.  Used by the watchdog and exposed to JNI.
     * Returns negative on error (handle invalid / stream closed).
     */
    int64_t  getFramesRead()       const noexcept;

    /**
     * framesOfferedToRing — monotonically increasing count of frames the
     * producer has written into the SPSC ring since open().  Incremented
     * by the producer (pacing thread) with relaxed ordering on each
     * successful ring advance (the ring's tail store with release provides
     * the true synchronisation point for ring data).  Read by the watchdog
     * and JNI getters as a heuristic / approximate monotone counter; the
     * watchdog uses it for delta comparison only, not to guard ring data
     * access.  Acquire read here ensures the counter value is at least as
     * recent as the last relaxed write visible on this CPU.
     */
    int64_t  getFramesOfferedToRing() const noexcept {
        return framesOfferedToRing_.load(std::memory_order_acquire);
    }

    /** Number of data-callback invocations that hit the zero-fill path (starvation events only). */
    int64_t  getZeroFillCount()    const noexcept {
        return zeroFillCount_.load(std::memory_order_acquire);
    }

    /**
     * Number of data-callback zero-fills that occurred during deliberate EOF drain
     * (draining_==true).  Distinct from starvation zeroFillCount_ so the
     * diagnostic surface can distinguish "track is draining cleanly" from "starvation."
     */
    int64_t  getDrainZeroFillCount() const noexcept {
        return drainZeroFillCount_.load(std::memory_order_acquire);
    }

    /**
     * Bounded-timeout constant.
     * 150 ms ring + 2 AudioFlinger periods (~40 ms) + dead-HAL safety = 300 ms.
     * Minimum: ≥ 250 ms.
     */
    static constexpr int32_t kEofDrainTimeoutMs = 300;

    /** True if the watchdog has tripped and has not been cleared by close(). */
    bool     isWatchdogTripped()   const noexcept {
        return watchdogTripped_.load(std::memory_order_acquire);
    }

    /**
     * tryAcquireReconnect() — dedup CAS.
     *
     * CAS-acquires reconnectInFlight_ (false → true).  Returns true to EXACTLY
     * ONE caller across the watchdog-trip and errorCallback race; all subsequent
     * callers get false until close() resets the flag at session boundary.
     *
     * NOT USED ON THE RECONNECT PATH:
     * the Kotlin reconnect worker does not call this. The errorCallback / watchdog
     * already CAS reconnectInFlight_ false→true to win the signal slot AND to wake the
     * producer, so a worker-side acquire would always fail and silently abort
     * the reconnect. Reconnect dedup is owned by the Kotlin signal layer
     * (signalReconnectOnce + capacity-1 reconnectSignal + single reconnectLaunchJob).
     * This primitive remains a correct, side-effecting CAS but currently has no caller;
     * excise in a hygiene pass if none re-emerges. (Mirrors the Kotlin-side KDoc note.)
     */
    bool     tryAcquireReconnect() noexcept {
        bool expected = false;
        return reconnectInFlight_.compare_exchange_strong(
            expected, true,
            std::memory_order_acq_rel,
            std::memory_order_relaxed);
    }

    /**
     * getLastErrorCode() — cross-thread error channel.
     *
     * Returns the last AAudio error code written by errorCallback() to the
     * member atomic (visible to all threads).  Distinct from getLastError()
     * (thread_local, same-thread synchronous errors only).
     * Returns AAUDIO_OK (0) if no error has been signalled on this sink.
     */
    int32_t  getLastErrorCode() const noexcept {
        return lastErrorCode_.load(std::memory_order_acquire);
    }

    // -----------------------------------------------------------------------
    // Thread-local error channel — last AAudio error code per thread.
    // Mirrors the project's existing per-.so per-thread error idiom.
    // -----------------------------------------------------------------------
    static void           setLastError(aaudio_result_t code) noexcept;
    static aaudio_result_t getLastError() noexcept;

    // -----------------------------------------------------------------------
    // Thread-local discovered-rate channel.
    //
    // Exposes tls_lastDeclinedRealizedRate — the realized sample rate of the last
    // per-mode rate-miss in open().  Handle-INDEPENDENT: the sink is deleted on
    // total-miss before Kotlin reads back; TLS survives the deletion on the same
    // thread.  0 = no rate-miss (hard open/builder failure or format-only miss).
    // Non-zero = realized rate that triggered the rate gate; IS the RATE_NOT_HONORED
    // flag.  See aaudio_sink.cpp for full semantics comment.
    // -----------------------------------------------------------------------
    static int32_t        getLastDeclinedRealizedRate() noexcept;

    // -----------------------------------------------------------------------
    // Route-outcome cache reset.
    //
    // Clears the process-static, process-lifetime per-route outcome cache keyed on
    // (deviceId, sourceRate, sourceFormat).  The cache lets track 2+ on a stable
    // route skip the EXCLUSIVE→SHARED open/close probe and go straight to the
    // winning mode.  It is cleared by this call OR automatically by the last-seen-
    // deviceId guard whenever the petitioned deviceId changes.  The mid-session
    // route-change demotion path calls this to force a fresh petition when the
    // route may have changed (e.g. a re-plug that reused the same deviceId); it is
    // called at the session boundary.
    // -----------------------------------------------------------------------
    static void           resetRouteCache() noexcept;

private:
    // -----------------------------------------------------------------------
    // AAudio stream fields
    // -----------------------------------------------------------------------
#ifndef VOX_AAUDIO_HOST_TEST
    AAudioStreamBuilder* builder_  = nullptr;
    AAudioStream*        stream_   = nullptr;
#endif

    // Requested params (set at construction)
    int32_t        requestedSampleRate_;
    aaudio_format_t requestedFormat_;
    int32_t        channelCount_;
    int32_t        deviceId_;

    // Realized params (set after open())
    aaudio_sharing_mode_t    realizedSharingMode_ = AAUDIO_SHARING_MODE_SHARED;
    int32_t                  realizedSampleRate_  = 0;
    aaudio_format_t          realizedFormat_      = AAUDIO_FORMAT_INVALID;
    int32_t                  framesPerBurst_      = 0;
    int32_t                  bytesPerFrame_       = 0;  // channelCount × bytesPerSample
    // Witness fields for the GRANTED Pipeline Card.
    // realizedPerformanceMode_ is an ASSERTED-register signal — a realized LOW_LATENCY stream may
    // still be FastMixer-served inside AudioFlinger, so it is NOT proof of mixer bypass.
    // frameworkConversion_ is a WITNESSED-NEGATIVE disqualifier on API 34+:
    //   0 = unknown (pre-34: getHardware* not available — not queryable),
    //   1 = hardware params match realized (no format/rate/channel conversion at the framework→HAL
    //       interface — still does NOT prove the absence of mixing/limiters/effects),
    //   2 = hardware params diverge (framework IS converting → the mixer is definitively in the path).
    aaudio_performance_mode_t realizedPerformanceMode_ = AAUDIO_PERFORMANCE_MODE_NONE;
    int32_t                   frameworkConversion_     = 0;  // 0=unknown 1=matched 2=diverged
    // The hardware-endpoint rate/format (API 34+, resolved via dlsym) are retained
    // (beyond computing frameworkConversion_) so the Pipeline Card can disclose
    // the concrete endpoint figures behind the divergence verdict (Stream Rate / Endpoint Rate rows).
    // Inert default 0 — written ONLY inside the validity-guarded dlsym query block (so pre-34 / host
    // builds keep 0). Note: 0 here (NOT realizedFormat_'s -1 / AAUDIO_FORMAT_INVALID); the member is
    // never read except after a successful query, so either sentinel is safe.
    int32_t                   hardwareSampleRate_      = 0;  // endpoint rate (API 34+); 0 = unknown
    aaudio_format_t           hardwareFormat_          = static_cast<aaudio_format_t>(0);  // raw aaudio_format_t; 0 = unknown

    // -----------------------------------------------------------------------
    // SPSC ring — byte-backed, frame-unit logical capacity.
    //
    // Ring unit: frames-of-target-format.  The ring is allocated as
    // ringCapacityFrames_ × bytesPerFrame_ bytes.  Logical capacity stays in
    // frames; the data callback advances by frames (not bytes).
    //
    // Memory ordering (SPSC ring):
    //   Producer (pacing thread) reads head_ with acquire; writes tail_ with release.
    //   Consumer (data callback) reads tail_ with acquire; writes head_ with release.
    // -----------------------------------------------------------------------
    std::unique_ptr<uint8_t[]> ringBuffer_;
    int32_t ringCapacityFrames_ = 0;
    int32_t ringCapacityBytes_  = 0;

    // Logical frame indices — mod ringCapacityFrames_ gives slot.
    // Unbounded int64 counters; slot = counter % ringCapacityFrames_.
    // int64 eliminates the signed-overflow UB present in int32 at ~3-12h
    // continuous play; the producer-waits-when-full invariant guarantees
    // tail - head is always in [0, ringCapacityFrames_] during normal
    // operation, so no wrap-correction arithmetic is needed.
    std::atomic<int64_t> ringHead_{0};  // consumer advances (data callback)
    std::atomic<int64_t> ringTail_{0};  // producer advances (pacing thread)

    // -----------------------------------------------------------------------
    // Wake primitive.
    //
    // DEFAULT (sem_t): sem_wait blocks producer on full ring; sem_post (called
    // from data callback) unblocks exactly one waiter.  On bionic sem_post is
    // lock-free under no-waiter case (atomic increment only).
    //
    // FALLBACK (eventfd): compiled in when VOX_AAUDIO_WAKE_EVENTFD is defined.
    // Data callback: non-blocking eventfd_write(wakeEventfd_, 1).
    // Pacing thread: blocking eventfd_read(wakeEventfd_, &val).
    // Both architectures satisfy the RT contract identically.
    // -----------------------------------------------------------------------
#ifdef VOX_AAUDIO_WAKE_EVENTFD
    int wakeEventfd_ = -1;
#else
    sem_t wakeSem_{};
    bool  wakeSemInitialized_ = false;
#endif

    // -----------------------------------------------------------------------
    // Lifecycle / close coordination
    // -----------------------------------------------------------------------
    std::atomic<bool> closing_{false};    // set at close() entry
    std::atomic<bool> streamOpen_{false}; // set after successful open()

    // -----------------------------------------------------------------------
    // Diagnostics counters — all atomic for cross-thread visibility.
    //
    // framesOfferedToRing_: producer increments (relaxed write + release on
    //   tail write).  Watchdog / JNI reads with acquire.
    // zeroFillCount_: incremented by data callback (relaxed; ordering via
    //   existing tail/head acquire-release pair).
    // reconnectInFlight_: dedup CAS.  The FIRST of (watchdog-trip,
    //   errorCallback) to CAS true→true wins the signal slot; the second is
    //   a no-op.  Reset to false at close() / session boundary so a future
    //   open+start cycle can signal again.  tryAcquireReconnect() is the CAS
    //   primitive (currently without a caller).
    // lastErrorCode_: cross-thread error channel.  errorCallback writes here
    //   (member atomic, visible to all threads); JNI getter reads it.
    //   tls_lastError (thread_local) carries synchronous same-thread errors;
    //   the callback's error code additionally writes this member.
    // -----------------------------------------------------------------------
    std::atomic<int64_t> framesOfferedToRing_{0};
    std::atomic<int64_t> zeroFillCount_{0};
    // Deliberate-drain silence counter — incremented by the data callback ONLY when
    // draining_==true.  Keeps EOF-drain silence separate from starvation events so the diagnostic
    // surface can distinguish the two.  Set/cleared exclusively by drainToEmpty() (producer
    // control path — not the RT callback).
    std::atomic<int64_t> drainZeroFillCount_{0};
    // Drain-in-progress flag.  Set true at drainToEmpty() entry; cleared at exit.
    // Read by the data callback via relaxed atomic load to route zero-fills to the correct
    // counter.  RT-safe: no mutex, no JVM, no syscall (Invariant 1 preserved).
    std::atomic<bool>    draining_{false};
    std::atomic<int32_t> watchdogTripCount_{0};
    std::atomic<bool>    watchdogTripped_{false};
    std::atomic<bool>    reconnectInFlight_{false};  // dedup CAS
    std::atomic<int32_t> lastErrorCode_{AAUDIO_OK};  // cross-thread error channel

    // -----------------------------------------------------------------------
    // Watchdog — dedicated non-RT helper thread.
    //
    // Thread ownership: Vox-owned (constructed and joined by AAudioSink).
    // Detection path if externally killed: the watchdog's loop condition
    // checks closing_ on each iteration; a SIGKILL of the thread cannot be
    // detected in-process.  The JNI layer optionally calls
    // nativeIsWatchdogTripped() at its own cadence as a liveness check;
    // if the watchdog thread dies silently the trip flag stays false (no
    // false-DENIED from a dead watchdog — conservative in the safe direction).
    // -----------------------------------------------------------------------
    std::thread watchdogThread_;
    // Retire signal for reap-and-rearm.
    //
    // DISTINCT from closing_ on purpose. A second start() (resume-from-pause)
    // must retire the prior watchdog before re-arming, so the move-assign onto
    // watchdogThread_ never lands on a joinable thread (which would call
    // std::terminate() directly). closing_ cannot be reused: it is the session-
    // teardown flag close() and the producer-wake path key on — setting it on a
    // resume would mark the sink dying and scatter false-Closed to the producer.
    // watchdogRetire_ retires ONLY the watchdog thread; the watchdog observes it
    // on its loop condition + post-nanosleep recheck and exits WITHOUT tripping.
    std::atomic<bool> watchdogRetire_{false};
    // Timestamp (ms) at which start() confirmed STARTED.  Written once by
    // start(); read by watchdog thread.  std::atomic for safe cross-thread read.
    std::atomic<int64_t> startedTimestampMs_{0};

    void runWatchdog();  // watchdog thread body

    // -----------------------------------------------------------------------
    // The Luminous tap (see luminous_ring.h).
    //
    // lumProducer_ owns the reducer state and the ring's owner token. It is taken at the FIRST start()
    // (never at open(): a sink opened for the petition and dropped must not displace a live session) and
    // released at close(). The tap reduces what dataCallback just consumed, reading the callback's OWN
    // output buffer (never writing it), after the consume and before the wake. Stamp domain: stream frames
    // handed to the callback (lumCursor_), the same domain as AAudioStream_getFramesRead and the
    // getTimestamp frame position, so the reader can place content against what was heard.
    //
    // lumCursor_ is written by lumAcquire() before requestStart (no callback can fire yet), and thereafter by
    // the data callback alone (relaxed; the control thread only READS it, as the frames-delivered clamp for a
    // pause position). lumPlaying_ / lumLastPubNs_ / lumPlayStartNs_ are control-thread state.
    //
    // lumInPublish_ pairs (Dekker, seq_cst) with closing_: lumPublish raises it, re-checks closing_, and only
    // then touches stream_; close() raises closing_, then waits (bounded) for the counter to drain BEFORE
    // AAudioStream_close. A publish therefore never calls into a closed stream. Control threads only; the
    // callback never touches it.
    // -----------------------------------------------------------------------
    luminous::Producer   lumProducer_{luminous::Ring::Global()};
    const int32_t        lumOriginDepthBits_;   // the integer depth a FLOAT payload originated at (full scale)
    std::atomic<int64_t> lumCursor_{0};
    std::atomic<int32_t> lumInPublish_{0};
    std::atomic<int64_t> lumPlayStartNs_{0};
    std::atomic<bool>    lumAcquired_{false};
    std::atomic<bool>    lumPlaying_{false};
    std::atomic<int64_t> lumLastPubNs_{0};
    void lumAcquire() noexcept;                  // first start(): take the ring, fix the tap format
    void lumPublish(bool force) noexcept;        // control thread: the route's heard position

    // -----------------------------------------------------------------------
    // AAudio data callback (static, passed to AAudioStreamBuilder).
    // Zero-alloc, zero-mutex, zero-JVM (Invariant 1).
    // -----------------------------------------------------------------------
#ifndef VOX_AAUDIO_HOST_TEST
    static aaudio_data_callback_result_t dataCallback(
            AAudioStream* stream,
            void*         userData,
            void*         audioData,
            int32_t       numFrames);

    static void errorCallback(
            AAudioStream* stream,
            void*         userData,
            aaudio_result_t error);
#endif

    // Wake helpers — dispatch to sem or eventfd depending on compile flag.
    void wakeProducer() noexcept;      // called from data callback
    void waitForConsumer() noexcept;   // called from producer (pacing thread)

    // Utility: get wall-clock milliseconds.
    static int64_t nowMs() noexcept;
};

}  // namespace aaudio
}  // namespace heretical
}  // namespace voxmachina

// ---------------------------------------------------------------------------
// Thread-local error channel — namespace-scope definition (storage in .cpp).
// Declared extern here so multiple TUs can call get/setLastError without
// including the .cpp; the definitions live in aaudio_sink.cpp.
// ---------------------------------------------------------------------------

#endif  // VOX_AAUDIO_SINK_H
