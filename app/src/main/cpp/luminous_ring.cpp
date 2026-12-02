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
 * luminous_ring.cpp -- the Luminous ring. See luminous_ring.h for the
 * invariants. Host-compilable: no Android header is included here.
 */
#include "luminous_ring.h"

#include <cfloat>
#include <thread>

namespace voxmachina {
namespace luminous {

namespace {

inline uint32_t FloatBits(float f) noexcept {
    uint32_t u;
    std::memcpy(&u, &f, sizeof(u));
    return u;
}

/** One rounding of a double sum to float32, clamped so an over-range float input cannot become inf. */
inline float SumToFloat(double v) noexcept {
    return v > static_cast<double>(FLT_MAX) ? FLT_MAX : static_cast<float>(v);
}

/** Sign-extended load of one container word (2, 3 or 4 bytes, little-endian). */
template <int kContainerBytes>
inline int32_t LoadRaw(const uint8_t* p) noexcept {
    if constexpr (kContainerBytes == 2) {
        return static_cast<int16_t>(static_cast<uint16_t>(p[0] | (p[1] << 8)));
    } else if constexpr (kContainerBytes == 3) {
        const uint32_t v = static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8) |
                           (static_cast<uint32_t>(p[2]) << 16);
        return static_cast<int32_t>(v << 8) >> 8;
    } else {
        uint32_t v;
        std::memcpy(&v, p, sizeof(v));
        return static_cast<int32_t>(v);
    }
}

}  // namespace

// ===========================================================================
// Ring
// ===========================================================================

Ring& Ring::Global() noexcept {
    // Leaked on purpose: never destroyed, so a late reader or producer can never touch freed memory.
    static Ring* const ring = new Ring();
    return *ring;
}

uint32_t Ring::TakeOwnership(uint8_t route) noexcept {
    uint32_t t = tokenCounter_.fetch_add(1, std::memory_order_relaxed) + 1;
    if (t == 0) t = tokenCounter_.fetch_add(1, std::memory_order_relaxed) + 1;  // skip 0 on wrap
    // Dekker with Tap(): the new token is visible (seq_cst) before we look at inTap_, and a tap raises inTap_
    // (seq_cst) before it looks at the token. Either the stale tap sees the new token and stands down, or we
    // see its inTap_ and wait for it to leave.
    // The route is stored BEFORE the token is published, so OwnerRoute() (derived under the token) is never NONE
    // while owned.
    ownerRoute_.store(route, std::memory_order_relaxed);
    token_.store(t, std::memory_order_seq_cst);
    for (int i = 0; i < kTakeoverSpinMaxIterations && inTap_.load(std::memory_order_seq_cst) != 0; ++i) {
        std::this_thread::yield();
    }
    BumpEpoch();
    return t;
}

void Ring::ReleaseOwnership(uint32_t token) noexcept {
    if (token == 0) return;
    uint32_t expected = token;
    if (!token_.compare_exchange_strong(expected, 0u, std::memory_order_seq_cst)) return;  // displaced already
    for (int i = 0; i < kTakeoverSpinMaxIterations && inTap_.load(std::memory_order_seq_cst) != 0; ++i) {
        std::this_thread::yield();
    }
    // The epoch bump voids the presentation record (a reader requires presEpoch == epoch) and tells every
    // reader that the content it holds belongs to a session that no longer exists.
    BumpEpoch();
}

void Ring::Publish(const uint32_t (&words)[kEntryWords]) noexcept {
    const uint64_t idx = head_.load(std::memory_order_relaxed);
    Slot& s = slots_[idx & kRingMask];
    s.gen.store(0, std::memory_order_relaxed);
    std::atomic_thread_fence(std::memory_order_release);
    for (uint32_t i = 0; i < kEntryWords; ++i) s.w[i].store(words[i], std::memory_order_relaxed);
    s.gen.store(idx + 1, std::memory_order_release);
    head_.store(idx + 1, std::memory_order_release);
}

void Ring::PublishPresentation(uint32_t epoch, uint8_t route, uint8_t kind, bool playing,
                               uint32_t stampsPerSecond, uint64_t heardStamp, uint64_t atNs) noexcept {
    const uint32_t s = pres_.seq.load(std::memory_order_relaxed);
    pres_.seq.store(s + 1, std::memory_order_relaxed);   // odd: being written
    std::atomic_thread_fence(std::memory_order_release);
    pres_.w[0].store(epoch, std::memory_order_relaxed);
    pres_.w[1].store(static_cast<uint32_t>(route) | (static_cast<uint32_t>(kind) << 8) |
                         (static_cast<uint32_t>(playing ? 1 : 0) << 16),
                     std::memory_order_relaxed);
    pres_.w[2].store(stampsPerSecond, std::memory_order_relaxed);
    pres_.w[3].store(static_cast<uint32_t>(heardStamp & 0xFFFFFFFFu), std::memory_order_relaxed);
    pres_.w[4].store(static_cast<uint32_t>(heardStamp >> 32), std::memory_order_relaxed);
    pres_.w[5].store(static_cast<uint32_t>(atNs & 0xFFFFFFFFu), std::memory_order_relaxed);
    pres_.w[6].store(static_cast<uint32_t>(atNs >> 32), std::memory_order_relaxed);
    pres_.seq.store(s + 2, std::memory_order_release);
}

int32_t Ring::CopySince(uint64_t seq, void* dst, size_t capBytes, int64_t nowNs) noexcept {
    if (dst == nullptr || capBytes < kCopyHeaderBytes) return -1;

    // Renew the lease and arm the producer.
    const bool wasArmed = lease_.load(std::memory_order_relaxed) != 0;
    lease_.store(nowNs < 1 ? 1 : nowNs, std::memory_order_relaxed);

    uint8_t* out = static_cast<uint8_t*>(dst);
    std::memset(out, 0, kCopyHeaderBytes);

    const uint64_t head = head_.load(std::memory_order_acquire);
    const uint32_t epoch = epoch_.load(std::memory_order_acquire);
    const uint32_t maxEntries = static_cast<uint32_t>((capBytes - kCopyHeaderBytes) / kEntryBytes);

    uint32_t flags = 0;
    if (!wasArmed) {
        // The call that ARMS the ring copies nothing: whatever the ring holds predates this reader (a stale
        // backlog), and the producer's next tap opens a new epoch anyway. Resume at the head.
        seq = head;
    } else if (seq > head) {                                   // the reader is ahead of the ring: resume at the head
        flags |= kCopyLapped;
        seq = head;
    } else if (head - seq > kRingCapacity - 16) {       // the reader fell a whole ring behind
        flags |= kCopyLapped;
        seq = head > maxEntries ? head - maxEntries : 0;
    }

    uint32_t count = 0;
    bool retried = false;
    uint64_t i = seq;
    const uint32_t copyMax = wasArmed ? maxEntries : 0;
    while (count < copyMax && i < head) {
        Slot& s = slots_[i & kRingMask];
        const uint64_t g1 = s.gen.load(std::memory_order_acquire);
        uint32_t w[kEntryWords];
        bool ok = (g1 == i + 1);
        if (ok) {
            for (uint32_t k = 0; k < kEntryWords; ++k) w[k] = s.w[k].load(std::memory_order_relaxed);
            std::atomic_thread_fence(std::memory_order_acquire);
            ok = (s.gen.load(std::memory_order_relaxed) == g1);
        }
        if (!ok) {
            // Overwritten (lapped) or mid-write: drop what we cannot read whole. Once per call, resume near the
            // head so the reader sees the freshest content rather than stalling on a lost entry.
            if (!retried) {
                retried = true;
                flags |= kCopyLapped;
                const uint64_t h2 = head_.load(std::memory_order_acquire);
                const uint64_t resume = h2 > copyMax ? h2 - copyMax : 0;
                if (resume > i) {
                    // Entries before `resume` are abandoned; anything already copied belongs to the old window.
                    count = 0;
                    i = resume;
                    seq = resume;
                    continue;
                }
            }
            break;
        }
        // One copy holds exactly one epoch: stop at the first entry newer than the header snapshot; it is
        // delivered by the next poll, under the new header epoch.
        if (static_cast<int32_t>(w[entry::kEpoch] - epoch) > 0) break;
        std::memcpy(out + kCopyHeaderBytes + static_cast<size_t>(count) * kEntryBytes, w, kEntryBytes);
        ++count;
        ++i;
    }

    // The presentation record (seqlock), up to a few attempts.
    uint32_t pw[8] = {0, 0, 0, 0, 0, 0, 0, 0};
    bool presOk = false;
    for (int attempt = 0; attempt < 4 && !presOk; ++attempt) {
        const uint32_t s1 = pres_.seq.load(std::memory_order_acquire);
        if (s1 & 1u) continue;
        for (int k = 0; k < 8; ++k) pw[k] = pres_.w[k].load(std::memory_order_relaxed);
        std::atomic_thread_fence(std::memory_order_acquire);
        presOk = (pres_.seq.load(std::memory_order_relaxed) == s1);
    }
    const uint32_t token = token_.load(std::memory_order_acquire);
    const bool presValid = wasArmed && presOk && (pw[0] == epoch) && ((pw[1] >> 8) & 0xFFu) != kPresentationNone;

    if (token != 0) flags |= kCopyOwned;
    if (presValid) flags |= kCopyPresentationValid;
    if (!wasArmed) flags |= kCopyArmedByThisCall;

    auto put32 = [out](uint32_t off, uint32_t v) { std::memcpy(out + off, &v, 4); };
    auto put64 = [out](uint32_t off, uint64_t v) { std::memcpy(out + off, &v, 8); };
    put32(copy_off::kVersion, kFormatVersion);
    put32(copy_off::kEntryCount, count);
    put32(copy_off::kFlags, flags);
    put32(copy_off::kEpoch, epoch);
    put64(copy_off::kNextSeq, seq + count);
    put64(copy_off::kHeadSeq, head);
    put32(copy_off::kOwnerToken, token);
    put32(copy_off::kOwnerRoute, ownerRoute_.load(std::memory_order_relaxed));
    if (presOk && wasArmed) {
        put32(copy_off::kPresEpoch, pw[0]);
        out[copy_off::kPresRoute] = static_cast<uint8_t>(pw[1] & 0xFFu);
        out[copy_off::kPresKind] = static_cast<uint8_t>((pw[1] >> 8) & 0xFFu);
        out[copy_off::kPresPlaying] = static_cast<uint8_t>((pw[1] >> 16) & 0xFFu);
        out[copy_off::kPresValid] = presValid ? 1 : 0;
        put32(copy_off::kPresSps, pw[2]);
        put64(copy_off::kPresHeardStamp, (static_cast<uint64_t>(pw[4]) << 32) | pw[3]);
        put64(copy_off::kPresAtNs, (static_cast<uint64_t>(pw[6]) << 32) | pw[5]);
    }
    put64(copy_off::kCopiedAtNs, static_cast<uint64_t>(nowNs));
    return static_cast<int32_t>(count);
}

// ===========================================================================
// Producer
// ===========================================================================

bool Producer::Open(const TapFormat& fmt) noexcept {
    Close();
    if (!fmt.valid()) return false;
    winWords_ = 0;
    if (fmt.isDsd()) {
        winWords_ = DsdWindowWords(fmt);
        if (winWords_ <= 0) return false;   // not a power-of-two multiple of a family DSD64 rate: refuse, never approximate
    }
    fmt_ = fmt;
    dsdFramingMismatches_.store(0, std::memory_order_relaxed);
    // kF32 of integer origin: the float image of the positive full-scale code 2^(n-1)-1 is 1 - 2^-(n-1)
    // (rounded to the nearest float, so n > 24 degenerates to 1.0). Float origin / unknown: 1.0.
    fsPosThreshold_ = (fmt.originDepthBits >= 2)
        ? static_cast<float>(1.0 - std::ldexp(1.0, -(static_cast<int>(fmt.originDepthBits) - 1)))
        : 1.0f;
    ResetState();
    wasArmed_ = false;
    staleLease_.store(false, std::memory_order_relaxed);
    const uint32_t t = ring_.TakeOwnership(fmt.route);
    epoch_ = ring_.Epoch();
    token_.store(t, std::memory_order_release);
    return true;
}

void Producer::Close() noexcept {
    const uint32_t t = token_.exchange(0, std::memory_order_acq_rel);
    if (t != 0) ring_.ReleaseOwnership(t);
}

void Producer::BumpEpoch() noexcept {
    const uint32_t t = token_.load(std::memory_order_relaxed);
    if (t == 0) return;
    ring_.EnterTap();
    if (ring_.IsOwner(t)) ring_.BumpEpoch();
    ring_.LeaveTap();
}

void Producer::PublishPresentation(PresentationKind kind, bool playing, uint64_t heardStamp,
                                   uint64_t atNs) noexcept {
    PublishRaw(kind, playing, heardStamp, atNs);
}

void Producer::PublishRaw(PresentationKind kind, bool playing, uint64_t heardStamp,
                          uint64_t atNs) noexcept {
    const uint32_t t = token_.load(std::memory_order_relaxed);
    if (t == 0) return;
    ring_.EnterTap();
    if (ring_.IsOwner(t)) {
        ring_.PublishPresentation(ring_.Epoch(), fmt_.route, kind, playing, fmt_.sampleRate, heardStamp, atNs);
    }
    ring_.LeaveTap();
}

void Producer::PublishPlacement(const PlacementSample& s, bool playing, int64_t nowNs, int64_t writtenFrames,
                                int64_t playStartNs) noexcept {
    if (token_.load(std::memory_order_relaxed) == 0) return;
    std::lock_guard<std::mutex> lock(placementMutex_);
    const uint32_t e = ring_.Epoch();
    if (e != latchEpoch_) {            // the latch (and the staleness floor) reset at every epoch bump
        latchEpoch_ = e;
        sawTimestamp_ = false;
        lastPubFrame_ = -1;
    }

    const bool tsOk = s.haveTimestamp && s.tsFrame >= 0 && s.tsTimeNs > 0 && s.tsTimeNs >= playStartNs &&
                      s.tsFrame >= lastPubFrame_;
    if (tsOk) {
        sawTimestamp_ = true;
        lastPubFrame_ = s.tsFrame;
        lastTsFrame_ = s.tsFrame;
        lastTsTimeNs_ = s.tsTimeNs;
        PublishRaw(kPresentationTimestamp, playing, static_cast<uint64_t>(s.tsFrame),
                   static_cast<uint64_t>(s.tsTimeNs));
        return;
    }
    if (sawTimestamp_) {
        if (playing) return;           // the reader extrapolates within its cap; never fall back after the latch
        // Paused/stopped: the last timestamp, extrapolated to the pause moment and clamped to what was written.
        double f = static_cast<double>(lastTsFrame_) +
                   static_cast<double>(nowNs - lastTsTimeNs_) * static_cast<double>(fmt_.sampleRate) / 1e9;
        if (writtenFrames >= 0 && f > static_cast<double>(writtenFrames)) f = static_cast<double>(writtenFrames);
        int64_t fr = static_cast<int64_t>(f);
        if (fr < lastPubFrame_) fr = lastPubFrame_;
        lastPubFrame_ = fr;
        PublishRaw(kPresentationTimestamp, false, static_cast<uint64_t>(fr), static_cast<uint64_t>(nowNs));
        return;
    }
    if (s.haveFallback && s.fallbackFrame >= 0) {
        PublishRaw(kPresentationHead, playing, static_cast<uint64_t>(s.fallbackFrame),
                   static_cast<uint64_t>(nowNs));
        return;
    }
    if (!playing && lastPubFrame_ >= 0) {   // paused with nothing new to read: hold the last position
        PublishRaw(kPresentationHead, false, static_cast<uint64_t>(lastPubFrame_), static_cast<uint64_t>(nowNs));
    }
}

void Producer::ResetState() noexcept {
    haveCursor_ = false;
    nextCursor_ = 0;
    sliceOpen_ = false;
    sliceFrames_ = 0;
    ClearDsdHistory();   // includes prevMidSign_
    dsdAccepted_ = 0;
    dsdWindows_ = 0;
    sliceVoided_ = false;
    winFilled_ = 0;
    winPopL_ = winPopR_ = 0;
    winVoid_ = false;
    dopSynced_ = false;
    dopExpectEven_ = true;
}

void Producer::Tap(const void* data, int32_t frames, int64_t cursorFrames) noexcept {
    if (!ring_.LeaseHeld()) {      // disarmed: one relaxed load and a predicted branch
        if (wasArmed_) wasArmed_ = false;
        return;
    }
    const uint32_t t = token_.load(std::memory_order_relaxed);
    if (t == 0 || frames <= 0 || data == nullptr) return;
    ring_.EnterTap();
    if (!ring_.IsOwner(t)) {       // displaced: stand down
        ring_.LeaveTap();
        return;
    }
    const int64_t now = ring_.NowNs();
    if (ring_.LeaseExpired(now)) { // no reader for kLeaseNs: disarm ourselves
        ring_.TryDisarmExpired(now);   // compare-exchange: a reader that refreshed meanwhile wins
        wasArmed_ = false;
        ring_.LeaveTap();
        return;
    }
    if (!wasArmed_ || (staleLease_.load(std::memory_order_relaxed) && staleLease_.exchange(false, std::memory_order_relaxed))) {
        // (re)armed: whatever we held is stale (including after a lease WantsTap saw lapse); a fresh epoch
        ResetState();
        epoch_ = ring_.BumpEpoch();
        wasArmed_ = true;
    } else {
        const uint32_t e = ring_.Epoch();
        if (e != epoch_) {         // an epoch moved: the open partial slice was never heard; drop it
            ResetState();
            epoch_ = e;
        }
    }
    Feed(static_cast<const uint8_t*>(data), frames, cursorFrames);
    ring_.LeaveTap();
}

void Producer::Feed(const uint8_t* p, int32_t frames, int64_t cursor) noexcept {
    if (haveCursor_ && cursor != nextCursor_) {
        if (cursor > nextCursor_) {
            if (sliceOpen_) EmitSlice();   // a forward gap: the partial slice is real content
        } else {
            DropSlice();                   // a backward cursor without an epoch: unattributable
        }
    }
    if (fmt_.isDsd() && (!haveCursor_ || cursor != nextCursor_)) AlignWindow(cursor);
    const size_t stride = static_cast<size_t>(fmt_.containerBytes()) * fmt_.channels;
    int64_t c = cursor;
    while (frames > 0) {
        if (!sliceOpen_) OpenSliceAt(c);
        const int64_t room = sliceEnd_ - c;
        const int32_t n = frames < room ? frames : static_cast<int32_t>(room);
        ReduceRun(p, n);
        sliceFrames_ += n;
        c += n;
        frames -= n;
        p += static_cast<size_t>(n) * stride;
        if (c >= sliceEnd_) EmitSlice();
    }
    haveCursor_ = true;
    nextCursor_ = c;
}

void Producer::OpenSliceAt(int64_t cursor) noexcept {
    const int64_t rate = fmt_.sampleRate;
    const int64_t k = SliceGrid::IndexOf(cursor, rate);
    sliceStart_ = SliceGrid::Boundary(k, rate);
    sliceEnd_ = SliceGrid::Boundary(k + 1, rate);
    sliceFirst_ = cursor;
    sliceFrames_ = 0;
    minL_ = minR_ = INFINITY;
    maxL_ = maxR_ = -INFINITY;
    sumL_ = sumR_ = sumSide_ = 0.0;
    zeroCross_ = 0;
    fsCount_ = 0;
    flags_ = 0;
    dsdAccepted_ = 0;
    dsdWindows_ = 0;
    sliceVoided_ = false;
    sliceOpen_ = true;
}

void Producer::DropSlice() noexcept {
    sliceOpen_ = false;
    sliceFrames_ = 0;
}

void Producer::EmitSlice() noexcept {
    if (!sliceOpen_) return;
    sliceOpen_ = false;
    if (sliceFrames_ <= 0) return;
    if (fmt_.isDsd() && dsdWindows_ <= 0) return;   // no good window closed inside this point: nothing to draw

    uint8_t flags = flags_;
    if (fmt_.channels == 1) {   // mono: the right channel is the left by definition; mirror the flags
        if (flags & kFsPosL) flags |= kFsPosR;
        if (flags & kFsNegL) flags |= kFsNegR;
    }
    if (sliceFirst_ != sliceStart_ || static_cast<int64_t>(sliceFrames_) != (sliceEnd_ - sliceStart_)) {
        flags |= kEntryPartial;
    }
    const uint32_t tapped = fmt_.channels >= 2 ? 2u : 1u;
    uint32_t mode = kModePcm;
    uint32_t dsdMeta = 0;
    if (fmt_.isDsd()) {
        mode = fmt_.kind == kDsdNative ? kModeDsdNative : (fmt_.kind == kDsdDop ? kModeDsdDop : kModeDsdByte);
        dsdMeta = static_cast<uint32_t>(dsdWindows_ > 255 ? 255 : dsdWindows_) |
                  (static_cast<uint32_t>(fmt_.dsdWordBytes()) << 8);
        flags = static_cast<uint8_t>(flags & kEntryPartial);   // no full-scale flag for DSD, ever
        // The span (the additive denominator) is the frames of the GOOD windows that closed inside this point, and
        // the sums are weighted by window words to match. A window voided by a DoP fault is not accumulated and the
        // point is PARTIAL. The stamp stays the grid start.
        if (sliceVoided_) flags |= kEntryPartial;
    }

    uint32_t w[kEntryWords] = {};
    w[entry::kInfo] = static_cast<uint32_t>(fmt_.route) | (static_cast<uint32_t>(flags) << 8) |
                      (tapped << 16) | (mode << 24);
    w[entry::kEpoch] = epoch_;
    w[entry::kStampLo] = static_cast<uint32_t>(static_cast<uint64_t>(sliceFirst_) & 0xFFFFFFFFu);
    w[entry::kStampHi] = static_cast<uint32_t>(static_cast<uint64_t>(sliceFirst_) >> 32);
    w[entry::kSpanFrames] = static_cast<uint32_t>(fmt_.isDsd() ? dsdAccepted_ : sliceFrames_);
    w[entry::kMinL] = FloatBits(minL_);
    w[entry::kMaxL] = FloatBits(maxL_);
    w[entry::kMinR] = FloatBits(minR_);
    w[entry::kMaxR] = FloatBits(maxR_);
    w[entry::kSumSqL] = FloatBits(SumToFloat(sumL_));
    w[entry::kSumSqR] = FloatBits(SumToFloat(sumR_));
    w[entry::kSumSqSide] = FloatBits(SumToFloat(sumSide_));
    w[entry::kZeroCross] = zeroCross_;
    w[entry::kFullScaleCount] = fmt_.isDsd() ? 0u : fsCount_;
    w[entry::kDsdMeta] = dsdMeta;
    w[entry::kReserved] = 0;
    ring_.Publish(w);
}

void Producer::Accumulate(float l, float r, double weight) noexcept {
    if (l < minL_) minL_ = l;
    if (l > maxL_) maxL_ = l;
    if (r < minR_) minR_ = r;
    if (r > maxR_) maxR_ = r;
    sumL_ += weight * static_cast<double>(l) * static_cast<double>(l);
    sumR_ += weight * static_cast<double>(r) * static_cast<double>(r);
    const float side = (l - r) * 0.5f;
    sumSide_ += weight * static_cast<double>(side) * static_cast<double>(side);
    const float mid = (l + r) * 0.5f;
    const int8_t sign = mid > 0.0f ? 1 : (mid < 0.0f ? -1 : 0);
    if (sign != 0) {
        if (prevMidSign_ != 0 && sign != prevMidSign_) ++zeroCross_;
        prevMidSign_ = sign;
    }
}

void Producer::ReduceRun(const uint8_t* p, int32_t n) noexcept {
    switch (fmt_.kind) {
        case kS16:       ReduceIntRun<2>(p, n); break;
        case kS24Packed: ReduceIntRun<3>(p, n); break;
        case kS32:       ReduceIntRun<4>(p, n); break;
        case kF32:       ReduceFloatRun(p, n);  break;
        case kDsdNative: ReduceDsdRun<4>(p, n); break;
        case kDsdByte:   ReduceDsdRun<1>(p, n); break;
        case kDsdDop:    ReduceDopRun(p, n);    break;
        default: break;
    }
}

template <int kContainerBytes>
void Producer::ReduceIntRun(const uint8_t* p, int32_t n) noexcept {
    const int ch = fmt_.channels;
    const size_t stride = static_cast<size_t>(kContainerBytes) * static_cast<size_t>(ch);
    const unsigned depth = fmt_.depthBits;                       // the EFFECTIVE depth n
    const unsigned shl = fmt_.msbJustified ? 0u : 32u - depth;
    const unsigned shr = fmt_.msbJustified ? (kContainerBytes * 8u - depth) : 32u - depth;
    const int32_t fsPos = static_cast<int32_t>((int64_t{1} << (depth - 1)) - 1);
    const int32_t fsNeg = static_cast<int32_t>(-(int64_t{1} << (depth - 1)));
    const float inv = static_cast<float>(1.0 / static_cast<double>(int64_t{1} << (depth - 1)));

    for (int32_t f = 0; f < n; ++f, p += stride) {
        const int32_t rawL = LoadRaw<kContainerBytes>(p);
        const int32_t vL = static_cast<int32_t>(static_cast<uint32_t>(rawL) << shl) >> shr;
        int32_t vR = vL;
        if (ch >= 2) {
            const int32_t rawR = LoadRaw<kContainerBytes>(p + kContainerBytes);
            vR = static_cast<int32_t>(static_cast<uint32_t>(rawR) << shl) >> shr;
            if (vR == fsPos)      { flags_ |= kFsPosR; ++fsCount_; }
            else if (vR == fsNeg) { flags_ |= kFsNegR; ++fsCount_; }
        }
        if (vL == fsPos)      { flags_ |= kFsPosL; ++fsCount_; }
        else if (vL == fsNeg) { flags_ |= kFsNegL; ++fsCount_; }
        Accumulate(static_cast<float>(vL) * inv, static_cast<float>(vR) * inv);
    }
}

int Producer::DsdWindowWords(const TapFormat& fmt) noexcept {
    if (!fmt.isDsd() || fmt.sampleRate == 0) return 0;
    const int bits = fmt.dsdBitsPerWord();
    const int64_t bitRate = static_cast<int64_t>(fmt.sampleRate) * bits;
    static const int64_t kFamilies[2] = {2822400, 3072000};   // DSD64 in the 44.1k and 48k families
    for (const int64_t fam : kFamilies) {
        if (bitRate < fam || bitRate % fam != 0) continue;
        const int64_t q = bitRate / fam;
        if ((q & (q - 1)) != 0) continue;                      // not a power-of-two multiple
        const int64_t num = 32 * q;                            // 32 bit-periods at DSD64, scaled to the stream
        if (num % bits != 0) continue;
        const int64_t w = num / bits;
        return (w >= 1 && w <= 4096) ? static_cast<int>(w) : 0;
    }
    return 0;
}

void Producer::AlignWindow(int64_t cursor) noexcept {
    // Windows tile the stamp domain from 0. A start (or a gap) that lands mid-window leaves that window
    // incomplete: it is voided, never drawn.
    winFilled_ = static_cast<int32_t>(cursor % winWords_);
    winPopL_ = winPopR_ = 0;
    winVoid_ = (winFilled_ != 0);
    ClearDsdHistory();   // a start or a gap: nothing is weighted or counted across it
}

/** Forget the DSD weighting history and the carried mid sign (DSD only: AlignWindow, a voided close, ResetState). */
void Producer::ClearDsdHistory() noexcept {
    dsdHaveHist_ = false;
    dsdPrev2L_ = dsdPrev1L_ = dsdPrev2R_ = dsdPrev1R_ = 0.0;
    prevMidSign_ = 0;
}

/**
 * One channel word per call. Words fill a FIXED-TIME window (winWords_ words); when it closes good, its density
 * p = pop / (bits * words) is x = 2p - 1, and the value DRAWN is the 1-2-1 weighting (w[n-2] + 2 w[n-1] + w[n]) / 4
 * of that window and its two predecessors (a fixed 96 bit-periods at DSD64, every rate and framing). The drawn
 * value enters the open point once, weighted by the window's words so the additive sums divide by the point's span
 * (the accepted frames of its windows); the window, its words and the span are not changed by the weighting. The
 * history is cleared at ResetState, AlignWindow and a voided close, so nothing is weighted across a void, a gap or
 * an epoch; after a clear a missing predecessor takes the earliest available window (the first window draws itself).
 * A voided window is not drawn.
 */
void Producer::DsdFrame(int popL, int popR, bool good) noexcept {
    if (good) { winPopL_ += static_cast<uint32_t>(popL); winPopR_ += static_cast<uint32_t>(popR); }
    else winVoid_ = true;
    if (++winFilled_ < winWords_) return;
    if (winVoid_) {
        sliceVoided_ = true;
        ClearDsdHistory();   // never weight across a void
    } else {
        const double denom = static_cast<double>(fmt_.dsdBitsPerWord()) * static_cast<double>(winWords_);
        const double xL = 2.0 * static_cast<double>(winPopL_) / denom - 1.0;
        const double xR = 2.0 * static_cast<double>(winPopR_) / denom - 1.0;
        if (!dsdHaveHist_) {   // edge clamp: a missing predecessor takes the earliest available window
            dsdPrev2L_ = dsdPrev1L_ = xL;
            dsdPrev2R_ = dsdPrev1R_ = xR;
            dsdHaveHist_ = true;
        }
        // 1-2-1 over this window and its two predecessors; equal values weigh to themselves exactly.
        const float l = static_cast<float>((dsdPrev2L_ + xL + 2.0 * dsdPrev1L_) * 0.25);
        const float r = static_cast<float>((dsdPrev2R_ + xR + 2.0 * dsdPrev1R_) * 0.25);
        dsdPrev2L_ = dsdPrev1L_; dsdPrev1L_ = xL;
        dsdPrev2R_ = dsdPrev1R_; dsdPrev1R_ = xR;
        Accumulate(l, r, static_cast<double>(winWords_));
        dsdAccepted_ += winWords_;
        ++dsdWindows_;
    }
    winFilled_ = 0;
    winPopL_ = winPopR_ = 0;
    winVoid_ = false;
}

/** Native (C = 4, 32 bits per channel word) and ENCODING_DSD (C = 1, 8 bits). One sub-slice per channel word. */
template <int kContainerBytes>
void Producer::ReduceDsdRun(const uint8_t* p, int32_t n) noexcept {
    const int ch = fmt_.channels;
    const size_t stride = static_cast<size_t>(kContainerBytes) * static_cast<size_t>(ch);
    for (int32_t f = 0; f < n; ++f, p += stride) {
        uint32_t wl = 0, wr = 0;
        if constexpr (kContainerBytes == 1) {
            wl = p[0];
            wr = ch >= 2 ? p[1] : wl;
        } else {
            std::memcpy(&wl, p, sizeof(wl));
            if (ch >= 2) std::memcpy(&wr, p + kContainerBytes, sizeof(wr)); else wr = wl;
        }
        DsdFrame(__builtin_popcount(wl), __builtin_popcount(wr), true);
    }
}

/** DoP DOP_24: per channel [low, high, marker]. 16 data bits per channel word; the marker is stripped, not counted. */
void Producer::ReduceDopRun(const uint8_t* p, int32_t n) noexcept {
    const int ch = fmt_.channels;
    const size_t stride = 3u * static_cast<size_t>(ch);
    for (int32_t f = 0; f < n; ++f, p += stride) {
        const uint8_t m = p[2];
        bool ok = (m == 0x05 || m == 0xFA);
        for (int c = 1; ok && c < ch; ++c) ok = (p[3 * c + 2] == m);
        if (ok && dopSynced_) ok = ((m == 0x05) == dopExpectEven_);
        if (!ok) {
            dsdFramingMismatches_.fetch_add(1, std::memory_order_relaxed);
            // Re-sync to the observed phase when it is at least a valid marker; the frame itself is skipped (its
            // window position still passes: the window is voided, never drawn).
            if (m == 0x05 || m == 0xFA) { dopExpectEven_ = (m == 0xFA); dopSynced_ = true; }
            DsdFrame(0, 0, false);
            continue;
        }
        dopSynced_ = true;
        dopExpectEven_ = (m == 0xFA);   // the next marker alternates
        const int popL = __builtin_popcount(p[0]) + __builtin_popcount(p[1]);
        const int popR = ch >= 2 ? __builtin_popcount(p[3]) + __builtin_popcount(p[4]) : popL;
        DsdFrame(popL, popR, true);
    }
}

void Producer::ReduceFloatRun(const uint8_t* p, int32_t n) noexcept {
    const int ch = fmt_.channels;
    const size_t stride = sizeof(float) * static_cast<size_t>(ch);
    for (int32_t f = 0; f < n; ++f, p += stride) {
        float l, r;
        std::memcpy(&l, p, sizeof(float));
        r = l;
        if (ch >= 2) std::memcpy(&r, p + sizeof(float), sizeof(float));
        // |x| >= 1.0: heretical writes can exceed 1.0 before Android clamps. NaN compares false.
        if (ch >= 2) {
            if (r >= fsPosThreshold_) { flags_ |= kFsPosR; ++fsCount_; }
            else if (r <= -1.0f) { flags_ |= kFsNegR; ++fsCount_; }
        }
        if (l >= fsPosThreshold_) { flags_ |= kFsPosL; ++fsCount_; }
        else if (l <= -1.0f) { flags_ |= kFsNegL; ++fsCount_; }
        // A non-finite sample must not poison the reduction: it counts as silence for the ring.
        if (!(std::fabs(l) <= FLT_MAX)) l = 0.0f;
        if (!(std::fabs(r) <= FLT_MAX)) r = 0.0f;
        Accumulate(l, r);
    }
}

}  // namespace luminous
}  // namespace voxmachina
