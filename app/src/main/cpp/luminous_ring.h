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
 * luminous_ring.h -- the Luminous ring: the Engine's first native-to-UI sample channel.
 *
 * One library, shared by every producer
 * (the AAudio data callback, the AudioTrack pacing thread via JNI, and the USB ISO worker).
 *
 * WHAT IT IS. A process-lifetime static ring of fixed-format 64-byte reduced entries (one per 0.125 ms
 * point of content), a presentation record (the route's heard-position estimate), an owner token, an epoch counter and
 * a reader lease. A reader (the Kotlin facade, once per UI frame) calls Ring::CopySince, which does the
 * seqlock read in C++ and copies into a Kotlin-owned direct buffer.
 *
 * INVARIANTS (the canon the next tap copies; see Doctrine/architecture.md, "The Luminous Ring"):
 *   I1  Never freed. Ring::Global() is a leaked singleton, so no reader can hold a dangling buffer.
 *   I2  Read-only on the audio. A tap never writes the audio buffer; it reads the bytes the route is
 *       handing over and reduces them.
 *   I3  Real-time safe. Tap() performs no allocation, takes no lock, makes no syscall (the monotonic clock
 *       is a vDSO read) and makes no JVM call. Disarmed, a producer pays one relaxed load and a predicted
 *       branch (the wasArmed_ store is conditional). This guarantee is Tap()'s, and so the AAudio and USB producers',
 *       which call it directly on their own threads. The Heretical JNI bridge (luminous_ring_jni.cpp, tapFloats_impl
 *       and tapBytes_impl) is NOT under it: it runs on the AudioTrack pacing thread, off the bit-perfect path and armed
 *       only while the stage is viewed (or the Player Visualizer, when its toggle is on, outside LUMINOUS and the embedded
 *       pane), and it takes HandleRegistry::Acquire (a brief registry mutex for the lookup, then the entry's mutex held
 *       across the reduction) and a GetPrimitiveArrayCritical region, both bounded to one chunk's reduction.
 *   I4  Single producer, enforced by the owner token (TakeOwnership). A new owner displaces the old; the old
 *       owner's taps become no-ops, and the taker waits (bounded) for an in-flight stale tap to leave.
 *   I5  The entry format is fixed whole (kFormatVersion). The DSD fields are part of the layout, which is
 *       never reopened.
 *   I6  Epochs. An epoch marks a STAMP-DOMAIN DISCONTINUITY or DISCARDED CONTENT. It is bumped at ownership
 *       take-over (transport open / sink swap), at release, at AudioTrack recreate (the new track's frame
 *       domain restarts at 0) and on (re)arm after a lease lapse and at the USB reservoir flush. A
 *       reader never draws across an epoch (one copy holds exactly one epoch); a producer drops its open
 *       partial slice when the epoch moves (content discarded is never shown).
 *   I7  One entry is one drawn POINT: a fixed time span (kSliceMicros = 0.125 ms = 21 ms / 168 points) at
 *       every rate; a fractional accumulator (the grid boundary of point k is
 *       floor(k * rate * kSliceMicros / 1e6)) keeps it exact at every rate. A point folds ~6 frames at 48k
 *       and 48 at 384k. A point shortened by a gap or an epoch is emitted marked kEntryPartial and carries
 *       its true frame count. Entries carry ADDITIVE sums (sum x^2 per channel, sum side^2, zero-crossing
 *       count, frame count), so a consumer forms exact RMS / side RMS / zero-crossing rate over any window
 *       by summing entries. Sums are accumulated in double within the point and rounded once to float32
 *       (relative error ~6e-8 for <= 96 frames at |x| <= 1; clamped at FLT_MAX for over-range float input).
 *   I8  Full scale is exact: an integer code at +(2^(n-1)-1) or -2^(n-1), n the EFFECTIVE depth (not the
 *       container width); a float sample at |x| >= 1.0 -- or, for a float that originated as an n-bit
 *       integer (TapFormat::originDepthBits), x >= 1 - 2^-(n-1) (the float image of the positive full-scale
 *       code) or x <= -1.0.
 *   I9  Lease. A reader's copy renews a kLeaseNs lease; with no read for that long the producer disarms
 *       itself (covers an activity death while the service lives). The disarm is a compare-exchange on the
 *       lease word, so a reader that refreshed or re-armed meanwhile wins. The CALL that re-arms returns
 *       zero entries (no stale backlog) and an invalid presentation; the producer's next tap opens a new
 *       epoch. Presentation publishing is gated on the ring being armed.
 *       Displacement (I4) is for DISPLAY channels only: an audio-path buffer must never copy it, because a
 *       stale tap that outlasts the ~2 ms takeover wait can tear one display entry.
 *   I10 The reader is lock-free and never blocks a producer: per-entry seqlock; a lapped or torn entry is
 *       dropped, never half-read.
 *   I11 DSD density. One reducer for all three framings (kDsdNative / kDsdDop / kDsdByte). Words fill a
 *       density WINDOW that is a FIXED TIME: 32 bit-periods at the DSD64 rate of the stream's family (2.8224 MHz /
 *       3.072 MHz) = 32 * (bitRate / dsd64Rate) / bitsPerWord words (native 2^k, DoP 2*2^k, byte 4*2^k at DSD64*2^k),
 *       an exact integer that never splits a word; a bit rate that is not a power-of-two multiple of a family DSD64
 *       rate REFUSES the tap. Windows tile the stamp domain from 0, are continuous across Tap calls and reset at an
 *       epoch. A window's density p = popcount / (bits * words) is x = 2p-1 in [-1, 1] (popcount is bit-order
 *       invariant); the value DRAWN for a good closed window is the 1-2-1 weighting (x[n-2] + 2 x[n-1] + x[n]) / 4 of
 *       it and its two predecessors (equal values weigh to themselves: constant density p draws exactly 2p-1). The
 *       history is cleared at an epoch (ResetState), at AlignWindow (a start or a gap) and at a voided close, so
 *       nothing is weighted or counted (zero crossings) across a void, a gap or an epoch; after a clear a missing
 *       predecessor takes the earliest available window (the first draws itself, the second (x0 + 2 x0 + x1) / 4).
 *       The weighting spans a fixed time too, so "no hi-res looks finer": the envelope is the same at every DSD rate
 *       and framing. A point's min/max (the min/max drawn values) and sums run over the windows that CLOSE inside it,
 *       each weighted by its words so sum x^2 / spanFrames is the mean; its span is the accepted frames of those
 *       windows (the window, its words and span are not changed by the weighting). A DoP
 *       frame whose marker (byte 2) is not 0x05/0xFA, differs across channels or is out of alternation is a framing
 *       mismatch: counted (DsdFramingMismatches), the phase re-synced, and its window VOIDED (never drawn, the point
 *       marked kEntryPartial); nothing is invented. The point grid is 0.125 ms in the channel-WORD domain (stamp unit =
 *       the word; sampleRate = words per second per channel). kDsdMeta = windows closed in the point | data bytes per
 *       word << 8 (native 4, DoP 2, byte 1). There is NO full-scale flag for DSD, ever. Read-only and off the
 *       bit-perfect path, like every tap.
 *
 * FIDELITY. The ring carries what a route handed over, reduced for display. It makes no fidelity claim.
 */
#ifndef VOX_LUMINOUS_RING_H
#define VOX_LUMINOUS_RING_H

#include <atomic>
#include <chrono>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <mutex>

static_assert(__BYTE_ORDER__ == __ORDER_LITTLE_ENDIAN__,
              "the Luminous copy-out layout is little-endian (the Kotlin reader sets LITTLE_ENDIAN)");

namespace voxmachina {
namespace luminous {

// ---------------------------------------------------------------------------
// Constants
// ---------------------------------------------------------------------------
constexpr uint32_t kFormatVersion   = 2;
constexpr uint32_t kEntryWords      = 16;
constexpr uint32_t kEntryBytes      = kEntryWords * 4;   // 64
constexpr uint32_t kRingCapacity    = 16384;             // entries, power of two (2.048 s of points at 8000/s)
constexpr uint32_t kRingMask        = kRingCapacity - 1;
constexpr int64_t  kScreenMillis    = 21;                // the fixed time span ACROSS THE SCREEN
constexpr int64_t  kScreenPoints    = 168;               // ... drawn as 168 points
constexpr int64_t  kSliceMicros     = kScreenMillis * 1000 / kScreenPoints;   // one entry = one point = 125 us
constexpr int64_t  kLeaseNs         = 500'000'000;       // 500 ms
constexpr uint32_t kCopyHeaderBytes = 128;               // copy-out header; entries follow at this offset
constexpr int      kTakeoverSpinMaxIterations = 4000;    // ~2 ms bound on waiting for a stale in-flight tap

static_assert((kRingCapacity & (kRingCapacity - 1)) == 0, "kRingCapacity must be a power of two");

/** Route that produced an entry. Mirrored in the Kotlin facade. */
enum Route : uint8_t {
    kRouteNone       = 0,
    kRouteUsb        = 1,
    kRouteAAudio     = 2,
    kRouteAudioTrack = 3,
};

/** Entry mode (info word, bits 24-31). */
enum Mode : uint8_t {
    kModePcm        = 0,
    kModeDsdNative  = 1,   // raw DSD, 4 bytes per channel word (USB native)
    kModeDsdDop     = 2,   // DoP, USB only (DOP_24, marker in byte 2)
    kModeDsdByte    = 3,   // ENCODING_DSD, 1 byte per channel word
};

/** Entry flags (info word, bits 8-15). */
enum EntryFlags : uint8_t {
    kFsPosL         = 0x01,   // a code at +(2^(n-1)-1) (or float >= 1.0) on the left channel
    kFsNegL         = 0x02,   // a code at -2^(n-1) (or float <= -1.0) on the left channel
    kFsPosR         = 0x04,
    kFsNegR         = 0x08,
    kEntryPartial   = 0x10,   // the slice is shorter than the grid slice (gap or epoch cut), or (DSD) frames were skipped
};

/** Presentation kind. */
enum PresentationKind : uint8_t {
    kPresentationNone      = 0,
    kPresentationTimestamp = 1,   // AudioTrack.getTimestamp / AAudioStream_getTimestamp
    kPresentationHead      = 2,   // fallback: playback head (AudioTrack) / getFramesRead (AAudio)
    kPresentationWire      = 3,   // USB: the content frames whose ISO URBs have COMPLETED on the wire; it
                                  // leads the heard sound by the DAC's internal latency, which no descriptor declares
};

/** Copy-out header flags. */
enum CopyFlags : uint32_t {
    kCopyLapped              = 0x01,   // the caller's seq was behind the ring by a whole ring, ahead of its head, or
                                       // an entry was overwritten mid-copy; it was resumed near the head
    kCopyPresentationValid   = 0x02,
    kCopyOwned               = 0x04,   // a producer currently owns the ring
    kCopyArmedByThisCall     = 0x08,   // this call re-armed a disarmed producer
};

/** Entry word indices. The layout is fixed whole (I5). */
namespace entry {
enum : uint32_t {
    kInfo = 0,        // route (bits 0-7) | flags (8-15) | tapped channels (16-23) | mode (24-31)
    kEpoch,           // u32
    kStampLo,         // u64 content stamp (the producer's own domain): cursor of the slice's first unit
    kStampHi,
    kSpanFrames,      // u32 frames accumulated into the sums (DSD: the words of the GOOD windows that closed inside the
                      // point; a voided window is not counted and sets kEntryPartial); the additive denominator
    kMinL,            // f32 (PCM: normalised to the effective depth, full scale = 1.0; DSD: density as 2p-1, min over the point's windows)
    kMaxL,            // f32 (DSD: density as 2p-1, max)
    kMinR,            // f32 (as kMinL, right channel)
    kMaxR,            // f32 (as kMaxL, right channel)
    kSumSqL,          // f32 sum of x^2, left (additive: sum entries, divide by total frames, sqrt)
    kSumSqR,          // f32 sum of x^2, right
    kSumSqSide,       // f32 sum of ((L-R)/2)^2: the stereo width that sets the ribbon's thickness
    kZeroCross,       // u32 sign changes of the mid (L+R)/2 within the point: the brightness proxy
    kFullScaleCount,  // u32 count of full-scale samples (both channels)
    kDsdMeta,         // u32 DSD: sub-slice count (bits 0-7) | word bytes (bits 8-15); PCM: 0
    kReserved,        // u32 zero
};
}  // namespace entry

/**
 * Sample container of a tapped payload. PCM kinds (kS16..kF32) are reduced to sample amplitudes. The DSD kinds
 * are reduced to PULSE DENSITY (see the DSD density rule on Producer): one implementation, three framings.
 */
enum SampleKind : uint8_t {
    kSampleInvalid = 0,
    kS16           = 1,   // 2-byte container
    kS24Packed     = 2,   // 3-byte container
    kS32           = 3,   // 4-byte container
    kF32           = 4,   // IEEE float
    kDsdNative     = 5,   // raw DSD, 4 bytes (32 bits) per channel word (USB native); stamp unit = the word
    kDsdDop        = 6,   // DoP DOP_24: 3 bytes per channel, data in bytes 0-1 (16 bits), marker in byte 2
    kDsdByte       = 7,   // ENCODING_DSD (Android): 1 byte (8 bits) per channel; stamp unit = the byte frame
};

/** What the producer taps: the payload as the route hands it over. */
struct TapFormat {
    uint8_t    route       = kRouteNone;
    SampleKind kind        = kSampleInvalid;
    uint8_t    depthBits   = 0;       // EFFECTIVE depth n (<= container bits); ignored for kF32
    uint8_t    originDepthBits = 0;   // kF32 only: the integer depth the float ORIGINATED at (0 = float origin/unknown)
    bool       msbJustified = false;  // true: the n bits sit at the top of the container
    uint8_t    channels    = 2;
    uint32_t   sampleRate  = 0;

    bool isDsd() const noexcept { return kind == kDsdNative || kind == kDsdDop || kind == kDsdByte; }
    /** DSD data bits per channel word (the density denominator): native 32, DoP 16 (marker excluded), byte 8. */
    int dsdBitsPerWord() const noexcept {
        return kind == kDsdNative ? 32 : (kind == kDsdDop ? 16 : (kind == kDsdByte ? 8 : 0));
    }
    /** DSD data bytes per channel word, as the entry's word-width field reports it. */
    int dsdWordBytes() const noexcept { return dsdBitsPerWord() / 8; }

    int containerBytes() const noexcept {
        switch (kind) {
            case kS16:       return 2;
            case kS24Packed: return 3;
            case kS32:       return 4;
            case kF32:       return 4;
            case kDsdNative: return 4;
            case kDsdDop:    return 3;
            case kDsdByte:   return 1;
            default:         return 0;
        }
    }
    bool valid() const noexcept {
        if (kind == kSampleInvalid || sampleRate < 1000 || channels < 1) return false;
        if (kind == kF32) return originDepthBits <= 32;
        if (isDsd()) return true;   // depth / justification do not apply to a 1-bit stream
        return depthBits >= 1 && depthBits <= containerBytes() * 8;
    }
};

// ---------------------------------------------------------------------------
// Monotonic clock (CLOCK_MONOTONIC on bionic == System.nanoTime's base)
// ---------------------------------------------------------------------------
inline int64_t MonotonicNowNs() noexcept {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(
               std::chrono::steady_clock::now().time_since_epoch()).count();
}

// ---------------------------------------------------------------------------
// The slice grid (I7): pure arithmetic, host-testable.
// ---------------------------------------------------------------------------
struct SliceGrid {
    /** First unit of grid point k: floor(k * rate * kSliceMicros / 1e6). */
    static int64_t Boundary(int64_t k, int64_t rate) noexcept {
        return (k * rate * kSliceMicros) / 1000000;
    }
    /** The grid slice containing unit `c`: index k with Boundary(k) <= c < Boundary(k+1). */
    static int64_t IndexOf(int64_t c, int64_t rate) noexcept {
        const int64_t rs = rate * kSliceMicros;
        int64_t k = (c * 1000000) / rs;
        while (Boundary(k + 1, rate) <= c) ++k;
        return k;
    }
};

// ---------------------------------------------------------------------------
// The ring
// ---------------------------------------------------------------------------
class Ring {
public:
    Ring() noexcept = default;
    Ring(const Ring&) = delete;
    Ring& operator=(const Ring&) = delete;

    /** The process-lifetime ring (I1): allocated once, never freed. */
    static Ring& Global() noexcept;

    // ---- ownership (I4) ------------------------------------------------
    /** Take the ring for a new session. Displaces any prior owner; bumps the epoch. Returns a nonzero token. */
    uint32_t TakeOwnership(uint8_t route) noexcept;
    /** Release if `token` still owns; bumps the epoch (which voids the presentation). No-op otherwise. */
    void ReleaseOwnership(uint32_t token) noexcept;
    bool IsOwner(uint32_t token) const noexcept {
        return token != 0 && token_.load(std::memory_order_seq_cst) == token;
    }
    /** A producer brackets every write in Enter/Leave so a taker can wait out a stale in-flight tap. */
    void EnterTap() noexcept { inTap_.fetch_add(1, std::memory_order_seq_cst); }
    void LeaveTap() noexcept { inTap_.fetch_sub(1, std::memory_order_release); }

    // ---- epochs (I6) ---------------------------------------------------
    uint32_t BumpEpoch() noexcept { return epoch_.fetch_add(1, std::memory_order_acq_rel) + 1; }
    uint32_t Epoch() const noexcept { return epoch_.load(std::memory_order_acquire); }

    // ---- clock (the one the lease is judged by) -------------------------
    /** Production: the monotonic clock. A host test may inject its own with SetClockForTest (nullptr restores). */
    using ClockFn = int64_t (*)();
    void SetClockForTest(ClockFn fn) noexcept { clock_.store(fn, std::memory_order_relaxed); }
    int64_t NowNs() const noexcept {
        const ClockFn f = clock_.load(std::memory_order_relaxed);
        return f != nullptr ? f() : MonotonicNowNs();
    }

    // ---- lease (I9) ----------------------------------------------------
    /** One relaxed load: the whole price of a disarmed producer. (The lease word is 0 when disarmed, else the
     *  time of the last read, so arm state and lease are one atomic and a disarm can be a compare-exchange.)
     *  This is the RAW word: it stays true after the lease has lapsed until a CAS-clear. Tap's own entry test. */
    bool LeaseHeld() const noexcept { return lease_.load(std::memory_order_relaxed) != 0; }
    /** Armed AND live: the word is set and the lease has not lapsed against the monotonic clock. An expired lease is
     *  disarmed to every gate that asks (a paused session no longer publishes unwatched). Disarmed it is still one
     *  relaxed load (the clock is read only when the word is set). */
    bool Armed() const noexcept {
        const int64_t v = lease_.load(std::memory_order_relaxed);
        return v != 0 && NowNs() - v <= kLeaseNs;
    }
    bool LeaseExpired(int64_t nowNs) const noexcept {
        const int64_t v = lease_.load(std::memory_order_relaxed);
        return v != 0 && nowNs - v > kLeaseNs;
    }
    /** Force-disarm (tests, teardown). */
    void Disarm() noexcept { lease_.store(0, std::memory_order_relaxed); }
    /** Disarm only if the lease is STILL expired and unrefreshed: fails if a reader renewed it meanwhile. */
    bool TryDisarmExpired(int64_t nowNs) noexcept {
        int64_t v = lease_.load(std::memory_order_relaxed);
        if (v == 0 || nowNs - v <= kLeaseNs) return false;
        return lease_.compare_exchange_strong(v, 0, std::memory_order_relaxed);
    }

    // ---- writer (the owner only) --------------------------------------
    /** Publish one 16-word entry. Single writer (I4). */
    void Publish(const uint32_t (&words)[kEntryWords]) noexcept;
    /** Publish the route's heard-position estimate. Single writer (the owner's control thread). */
    void PublishPresentation(uint32_t epoch, uint8_t route, uint8_t kind, bool playing,
                             uint32_t stampsPerSecond, uint64_t heardStamp, uint64_t atNs) noexcept;

    // ---- reader ---------------------------------------------------------
    /**
     * The seqlock read, in C++ (Kotlin has no acquire semantics on a ByteBuffer at minSdk 29).
     * Renews the lease (and arms the producer). Writes into `dst` (little-endian):
     *   [0, kCopyHeaderBytes)             header -- see kCopyOff* below
     *   [kCopyHeaderBytes + i*64, ...)    entry i, 16 words, same layout as entry::*
     * Returns the number of entries copied, or -1 when `capBytes` cannot hold the header.
     */
    int32_t CopySince(uint64_t seq, void* dst, size_t capBytes, int64_t nowNs) noexcept;

    uint64_t Head() const noexcept { return head_.load(std::memory_order_acquire); }
    uint32_t OwnerToken() const noexcept { return token_.load(std::memory_order_acquire); }
    /** Derived under the token: never NONE while owned, never a stale route once released. */
    uint8_t  OwnerRoute() const noexcept {
        return token_.load(std::memory_order_acquire) != 0 ? ownerRoute_.load(std::memory_order_relaxed)
                                                            : static_cast<uint8_t>(kRouteNone);
    }

private:
    struct Slot {
        std::atomic<uint64_t> gen{0};              // 0 = being written; i+1 = holds entry i
        std::atomic<uint32_t> w[kEntryWords];
    };
    struct Presentation {
        std::atomic<uint32_t> seq{0};              // odd = being written
        std::atomic<uint32_t> w[8];
    };

    Slot slots_[kRingCapacity];
    std::atomic<uint64_t> head_{0};                // entries published so far
    std::atomic<uint32_t> token_{0};
    std::atomic<uint32_t> tokenCounter_{0};
    std::atomic<uint32_t> inTap_{0};
    std::atomic<uint32_t> epoch_{1};
    std::atomic<uint8_t>  ownerRoute_{kRouteNone};
    std::atomic<int64_t>  lease_{0};               // 0 = disarmed, else the time of the last read (ns, >= 1)
    std::atomic<ClockFn>  clock_{nullptr};
    Presentation          pres_;
};

// Copy-out header offsets (little-endian). Kept next to Ring so the Kotlin facade has one place to mirror.
namespace copy_off {
enum : uint32_t {
    kVersion        = 0,    // u32 kFormatVersion
    kEntryCount     = 4,    // u32
    kFlags          = 8,    // u32 CopyFlags
    kEpoch          = 12,   // u32 current ring epoch
    kNextSeq        = 16,   // u64 pass this to the next call
    kHeadSeq        = 24,   // u64 entries published so far
    kOwnerToken     = 32,   // u32
    kOwnerRoute     = 36,   // u32
    kPresEpoch      = 40,   // u32 epoch the presentation belongs to
    kPresKind       = 44,   // u8  PresentationKind
    kPresPlaying    = 45,   // u8
    kPresRoute      = 46,   // u8
    kPresValid      = 47,   // u8
    kPresSps        = 48,   // u32 stamps per second, in the ring's stamp unit (= fmt_.sampleRate): frames/s on PCM routes; on DSD routes the channel-word rate (words/s per channel; the byte-frame rate on the ENCODING_DSD byte route), as kSpanFrames
    kPresHeardStamp = 56,   // u64 heard position, in entry-stamp units
    kPresAtNs       = 64,   // u64 CLOCK_MONOTONIC ns at which kPresHeardStamp holds
    kCopiedAtNs     = 72,   // u64 CLOCK_MONOTONIC ns of this copy
    // 80..127 reserved, zero
};
}  // namespace copy_off

// ---------------------------------------------------------------------------
// The producer: per-session reducer state + the owner token. One per tapped route/session.
// ---------------------------------------------------------------------------
class Producer {
public:
    explicit Producer(Ring& ring) noexcept : ring_(ring) {}
    Producer(const Producer&) = delete;
    Producer& operator=(const Producer&) = delete;
    ~Producer() { Close(); }

    /** Take ownership and configure the tap. Non-RT. Returns false on an invalid format. */
    bool Open(const TapFormat& fmt) noexcept;
    /** Release ownership if still held. Non-RT. Idempotent. */
    void Close() noexcept;
    bool IsOpen() const noexcept { return token_.load(std::memory_order_relaxed) != 0; }

    /** Cheap pre-check for a caller that must pin memory first: two relaxed loads. */
    bool WantsTap() const noexcept {
        if (token_.load(std::memory_order_relaxed) == 0 || !ring_.LeaseHeld()) return false;
        const int64_t now = ring_.NowNs();
        if (!ring_.LeaseExpired(now)) return true;
        // The lease has lapsed (a paused or idle session: Tap is never reached to notice). Disarm to every gate:
        // clear the word (compare-exchange; a reader that renewed meanwhile wins) and note that whatever this
        // producer holds is stale, so the next arm opens a fresh epoch exactly as Tap's own expiry path does.
        if (ring_.TryDisarmExpired(now)) staleLease_.store(true, std::memory_order_relaxed);
        return false;
    }

    /**
     * Tap `frames` PCM frames starting at `data`, whose first frame sits at stream position `cursorFrames`
     * (the producer's own domain: frames since the stream/track began). RT-safe (I3). Never writes `data`.
     * A cursor that does not continue the previous call is a gap (zero-filled frames, a disarmed stretch):
     * the open partial slice is emitted and the grid resumes at the new cursor. A backward cursor drops it.
     */
    void Tap(const void* data, int32_t frames, int64_t cursorFrames) noexcept;

    /** What a route could observe of its own presentation position at one instant (control thread). */
    struct PlacementSample {
        bool    haveTimestamp = false;   // AudioTrack.getTimestamp / AAudioStream_getTimestamp succeeded
        int64_t tsFrame = 0;
        int64_t tsTimeNs = 0;            // CLOCK_MONOTONIC
        bool    haveFallback = false;    // playback head / getFramesRead() was read
        int64_t fallbackFrame = 0;
    };
    /**
     * The latched publish of the route's heard position from [s]:
     *  - a timestamp is accepted unless it predates [playStartNs] (stale from before play()/start()) or its
     *    frame is below the last published frame of this epoch; the first accepted timestamp of an epoch
     *    LATCHES the route on timestamps;
     *  - until then (no timestamp yet, or the route returns none) the fallback clock is published;
     *  - after the latch a failed read while playing publishes NOTHING (the reader extrapolates within its
     *    cap); at pause/stop the last timestamp is extrapolated to [nowNs], clamped to [writtenFrames], and
     *    published as a TIMESTAMP-kind position with playing=false -- never getFramesRead / the head.
     * The latch resets at every epoch bump. Control threads only; serialised by an internal mutex.
     */
    void PublishPlacement(const PlacementSample& s, bool playing, int64_t nowNs, int64_t writtenFrames,
                          int64_t playStartNs) noexcept;

    /** Bump the epoch at a stamp-domain discontinuity or discarded content (sink swap, track recreate, USB flush). */
    void BumpEpoch() noexcept;

    /** Publish the route's heard-position estimate (control thread). */
    void PublishPresentation(PresentationKind kind, bool playing,
                             uint64_t heardStamp, uint64_t atNs) noexcept;

    /**
     * The DSD density window, in whole channel words: 32 bit-periods at the DSD64 rate of the stream's family
     * (44.1k family 2.8224 MHz, 48k family 3.072 MHz) = 32 * (bitRate / dsd64Rate) / bitsPerWord. bitRate = words/s
     * * bitsPerWord must be a power-of-two multiple of a family DSD64 rate; the result is then an exact integer
     * (native 2^k, DoP 2*2^k, byte 4*2^k at DSD64*2^k). Returns 0 (refuse the tap) otherwise: never approximated.
     */
    static int DsdWindowWords(const TapFormat& fmt) noexcept;

    /** DoP frames skipped because their marker did not match (cumulative for this Open). Diagnostic. */
    uint64_t DsdFramingMismatches() const noexcept { return dsdFramingMismatches_.load(std::memory_order_relaxed); }

    uint32_t token() const noexcept { return token_.load(std::memory_order_relaxed); }
    const TapFormat& format() const noexcept { return fmt_; }

private:
    void ResetState() noexcept;
    void Feed(const uint8_t* p, int32_t frames, int64_t cursor) noexcept;
    void OpenSliceAt(int64_t cursor) noexcept;
    void EmitSlice() noexcept;
    void DropSlice() noexcept;
    void ReduceRun(const uint8_t* p, int32_t n) noexcept;
    template <int kContainerBytes> void ReduceIntRun(const uint8_t* p, int32_t n) noexcept;
    void ReduceFloatRun(const uint8_t* p, int32_t n) noexcept;
    template <int kContainerBytes> void ReduceDsdRun(const uint8_t* p, int32_t n) noexcept;
    void ReduceDopRun(const uint8_t* p, int32_t n) noexcept;
    void DsdFrame(int popL, int popR, bool good) noexcept;
    void AlignWindow(int64_t cursor) noexcept;
    void ClearDsdHistory() noexcept;
    void Accumulate(float l, float r, double weight = 1.0) noexcept;
    void PublishRaw(PresentationKind kind, bool playing, uint64_t heardStamp, uint64_t atNs) noexcept;

    Ring&     ring_;
    TapFormat fmt_{};
    std::atomic<uint32_t> token_{0};   // written by Open/Close (control thread), read by Tap (tap thread)
    uint32_t  epoch_ = 0;
    bool      wasArmed_ = false;
    mutable std::atomic<bool> staleLease_{false};   // set by WantsTap on an observed expiry; consumed by Tap at the next arm

    // Stream cursor continuity.
    bool    haveCursor_ = false;
    int64_t nextCursor_ = 0;

    // The open slice.
    bool    sliceOpen_ = false;
    int64_t sliceStart_ = 0;     // grid start
    int64_t sliceEnd_   = 0;     // grid end (exclusive)
    int64_t sliceFirst_ = 0;     // first captured cursor
    int32_t sliceFrames_ = 0;    // frames captured

    // Accumulators.
    float    minL_ = 0, maxL_ = 0, minR_ = 0, maxR_ = 0;
    double   sumL_ = 0, sumR_ = 0, sumSide_ = 0;
    uint32_t zeroCross_ = 0;
    uint32_t fsCount_ = 0;
    uint8_t  flags_ = 0;
    int8_t   prevMidSign_ = 0;   // carried across slices within an epoch; reset with the state (DSD: and with its history)
    int32_t  dsdAccepted_ = 0;   // DSD: frames of the good windows that CLOSED inside the open point (its span)
    int32_t  dsdWindows_ = 0;    // DSD: windows closed good inside the open point (kDsdMeta's count)
    bool     sliceVoided_ = false;   // DSD: a window closing inside the open point was voided by a DoP fault
    int32_t  winWords_ = 0;      // DSD: words per density window (a FIXED TIME; see DsdWindowWords)
    int32_t  winFilled_ = 0;     // DSD: words consumed in the current window (tiles the stamp domain from 0)
    uint32_t winPopL_ = 0, winPopR_ = 0;
    bool     winVoid_ = false;   // DSD: the current window is incomplete (mid-window start) or had a bad DoP frame
    bool     dsdHaveHist_ = false;   // DSD: the 1-2-1 history holds a window (cleared with the window state and at a void)
    double   dsdPrev1L_ = 0, dsdPrev2L_ = 0, dsdPrev1R_ = 0, dsdPrev2R_ = 0;   // the two previous windows' 2p-1 (n-1, n-2)
    bool     dopSynced_ = false; // DoP: the marker phase is known
    bool     dopExpectEven_ = true;   // DoP: the next frame's marker is 0x05 (true) or 0xFA (false)
    std::atomic<uint64_t> dsdFramingMismatches_{0};   // DoP frames skipped for a bad / out-of-phase marker
    float    fsPosThreshold_ = 1.0f;   // kF32: the float image of the positive full-scale code

    // Placement latch (control threads; serialised by placementMutex_, never taken by Tap).
    std::mutex placementMutex_;
    uint32_t   latchEpoch_ = 0;
    bool       sawTimestamp_ = false;
    int64_t    lastPubFrame_ = -1;
    int64_t    lastTsFrame_ = 0;
    int64_t    lastTsTimeNs_ = 0;
};

}  // namespace luminous
}  // namespace voxmachina

#endif  // VOX_LUMINOUS_RING_H
