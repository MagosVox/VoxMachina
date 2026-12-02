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

// luminous_ring_placement_tests.cpp -- the Luminous ring's placement chain, re-arm, epoch-per-copy, partial path,
// takeover, origin-depth full scale and lease CAS, proved directly on LOCAL Ring instances.
//
// Every test builds its own Ring (never the global one) with the injectable lease clock, so tests are independent, virtual-time
// and order-free. Expected values are arithmetic on the inputs the test itself chooses; the header is decoded at the byte
// offsets luminous_ring.h publishes in copy_off:: / entry::.
#include <gtest/gtest.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <memory>
#include <thread>
#include <vector>

#include "luminous_ring.h"

namespace L = voxmachina::luminous;

namespace {

std::atomic<int64_t> g_nowNs{1'000'000'000};
int64_t Clock() { return g_nowNs.load(std::memory_order_relaxed); }

constexpr size_t kBufEntries = 8192;

struct Poll {
    int32_t n = 0;
    uint32_t flags = 0, epoch = 0, presEpoch = 0, presSps = 0;
    uint64_t next = 0, head = 0, heard = 0, atNs = 0;
    uint8_t kind = 0, playing = 0, route = 0, valid = 0;
    std::vector<uint8_t> buf;

    uint32_t W(int i, uint32_t word) const {
        uint32_t v;
        std::memcpy(&v, &buf[L::kCopyHeaderBytes + size_t(i) * L::kEntryBytes + 4 * word], 4);
        return v;
    }
    float F(int i, uint32_t word) const { uint32_t v = W(i, word); float f; std::memcpy(&f, &v, 4); return f; }
    int64_t Stamp(int i) const { return int64_t(uint64_t(W(i, L::entry::kStampLo)) | (uint64_t(W(i, L::entry::kStampHi)) << 32)); }
    uint8_t EFlags(int i) const { return uint8_t((W(i, L::entry::kInfo) >> 8) & 0xFF); }
    uint32_t Epoch(int i) const { return W(i, L::entry::kEpoch); }
    uint32_t Span(int i) const { return W(i, L::entry::kSpanFrames); }
};

Poll DoPoll(L::Ring& ring, uint64_t seq) {
    Poll p;
    p.buf.assign(L::kCopyHeaderBytes + kBufEntries * L::kEntryBytes, 0);
    p.n = ring.CopySince(seq, p.buf.data(), p.buf.size(), Clock());
    const uint8_t* b = p.buf.data();
    auto u32 = [&](uint32_t o) { uint32_t v; std::memcpy(&v, b + o, 4); return v; };
    auto u64 = [&](uint32_t o) { uint64_t v; std::memcpy(&v, b + o, 8); return v; };
    p.flags = u32(L::copy_off::kFlags);
    p.epoch = u32(L::copy_off::kEpoch);
    p.next = u64(L::copy_off::kNextSeq);
    p.head = u64(L::copy_off::kHeadSeq);
    p.presEpoch = u32(L::copy_off::kPresEpoch);
    p.kind = b[L::copy_off::kPresKind];
    p.playing = b[L::copy_off::kPresPlaying];
    p.route = b[L::copy_off::kPresRoute];
    p.valid = b[L::copy_off::kPresValid];
    p.presSps = u32(L::copy_off::kPresSps);
    p.heard = u64(L::copy_off::kPresHeardStamp);
    p.atNs = u64(L::copy_off::kPresAtNs);
    return p;
}

struct World {
    std::unique_ptr<L::Ring> ring{new L::Ring()};
    std::unique_ptr<L::Producer> prod;
    uint64_t seq = 0;

    World() { g_nowNs = 1'000'000'000; ring->SetClockForTest(&Clock); }

    L::TapFormat Fmt(L::SampleKind k = L::kS16, uint8_t depth = 16, uint8_t origin = 0) {
        L::TapFormat f; f.route = L::kRouteAudioTrack; f.kind = k; f.depthBits = depth; f.originDepthBits = origin;
        f.channels = 2; f.sampleRate = 48000; return f;
    }
    void Open(L::TapFormat f) { prod.reset(new L::Producer(*ring)); ASSERT_TRUE(prod->Open(f)); }
    // The arming copy (copies nothing); afterwards seq tracks the stream.
    Poll Arm() { Poll p = DoPoll(*ring, 0); seq = p.next; return p; }
    Poll Next() { Poll p = DoPoll(*ring, seq); seq = p.next; return p; }
};

constexpr int64_t kSec = 1'000'000'000;

std::vector<int16_t> Dc(int frames, int16_t v) { return std::vector<int16_t>(size_t(frames) * 2, v); }

}  // namespace

/**
 * TA1 (what tested): opens an S16 48 kHz producer, publishes a timestamp placement (frame 4800 at t = 2 s, playing, now = 2.1 s,
 *   written 10000, play-start 1 s). The FIRST copy (the arming call) reports ARMED_BY_THIS_CALL, OWNED and presentation NOT
 *   valid with zeroed presentation fields and no entries. The second copy reports OWNED, no ARMED_BY_THIS_CALL, PRES_VALID,
 *   and the decoded header fields (offsets 40-71): presentation epoch = header epoch, kind TIMESTAMP, playing 1, route
 *   AudioTrack, 48000 stamps/s, heard 4800, at 2e9 ns.
 * TA2 (user-observable): the stage is placed by the true presentation position the sink read, and never from a record that
 *   predates the reader (the arming call).
 * TA3 (semantics): Placement; the copy-out layout of luminous_ring.h; the arming call copies nothing.
 */
TEST(LuminousPlacement, TimestampPublishesAValidRecord_AndTheArmingCopyDoesNot) {
    World w; w.Open(w.Fmt());
    L::Producer::PlacementSample s; s.haveTimestamp = true; s.tsFrame = 4800; s.tsTimeNs = 2 * kSec;
    w.prod->PublishPlacement(s, true, 2 * kSec + kSec / 10, 10000, 1 * kSec);
    Poll a = w.Arm();
    EXPECT_NE(a.flags & L::kCopyArmedByThisCall, 0u);
    EXPECT_NE(a.flags & L::kCopyOwned, 0u);
    EXPECT_EQ(a.flags & L::kCopyPresentationValid, 0u);
    EXPECT_EQ(a.valid, 0);
    EXPECT_EQ(a.n, 0);
    EXPECT_EQ(a.heard, 0u);
    Poll b = w.Next();
    EXPECT_EQ(b.flags & L::kCopyArmedByThisCall, 0u);
    EXPECT_NE(b.flags & L::kCopyOwned, 0u);
    EXPECT_NE(b.flags & L::kCopyPresentationValid, 0u);
    EXPECT_EQ(b.valid, 1);
    EXPECT_EQ(b.presEpoch, b.epoch);
    EXPECT_EQ(b.kind, L::kPresentationTimestamp);
    EXPECT_EQ(b.playing, 1);
    EXPECT_EQ(b.route, L::kRouteAudioTrack);
    EXPECT_EQ(b.presSps, 48000u);
    EXPECT_EQ(b.heard, 4800u);
    EXPECT_EQ(b.atNs, uint64_t(2 * kSec));
}

/**
 * TA1 (what tested): after a valid placement, the epoch is bumped (a seek, a recreate). The next copy reports the presentation
 *   NOT valid (PRES_VALID clear, valid byte 0) while the raw presentation epoch field still names the OLD epoch (header epoch
 *   is newer); a placement published after the bump is valid again with the new epoch.
 * TA2 (user-observable): after a seek the stage never places the new content by the old position.
 * TA3 (semantics): Epoch + Placement (a presentation whose epoch differs from the ring's is ignored).
 */
TEST(LuminousPlacement, AStaleEpochRecordIsInvalid_AFreshOneIsValid) {
    World w; w.Open(w.Fmt()); w.Arm();
    L::Producer::PlacementSample s; s.haveTimestamp = true; s.tsFrame = 4800; s.tsTimeNs = 2 * kSec;
    w.prod->PublishPlacement(s, true, 2 * kSec, 10000, 1 * kSec);
    Poll ok = w.Next();
    ASSERT_EQ(ok.valid, 1);
    const uint32_t oldEpoch = ok.epoch;
    w.prod->BumpEpoch();
    Poll stale = w.Next();
    EXPECT_GT(stale.epoch, oldEpoch);
    EXPECT_EQ(stale.flags & L::kCopyPresentationValid, 0u);
    EXPECT_EQ(stale.valid, 0);
    EXPECT_EQ(stale.presEpoch, oldEpoch) << "the record is stamped with the epoch it was published in";
    s.tsFrame = 10; s.tsTimeNs = 3 * kSec;
    w.prod->PublishPlacement(s, true, 3 * kSec, 10000, 1 * kSec);
    Poll fresh = w.Next();
    EXPECT_EQ(fresh.valid, 1);
    EXPECT_EQ(fresh.presEpoch, fresh.epoch);
    EXPECT_EQ(fresh.heard, 10u);
}

/**
 * TA1 (what tested): the latch. (1) With only a fallback clock (head frame 1000) and no timestamp, the published kind is HEAD
 *   at heard 1000, at = now. (2) The first valid timestamp publishes kind TIMESTAMP and latches. (3) After the latch a sample
 *   with NO timestamp but a fallback (head 9999) published while playing publishes NOTHING: the record still reads the last
 *   timestamp (kind TIMESTAMP, its frame and time), never HEAD.
 * TA2 (user-observable): on a route whose timestamps work, the waveform is never briefly re-placed by the (latency-leading)
 *   playback head when one timestamp read fails.
 * TA3 (semantics): the existing clocks serve only until the first timestamp arrives; Producer::PublishPlacement
 *   latch contract.
 */
TEST(LuminousPlacement, HeadBeforeTheFirstTimestamp_TimestampAfter_AndNeverHeadAfterTheLatch) {
    World w; w.Open(w.Fmt()); w.Arm();
    L::Producer::PlacementSample s; s.haveFallback = true; s.fallbackFrame = 1000;
    w.prod->PublishPlacement(s, true, 1'500'000'000, 5000, 1 * kSec);
    Poll p1 = w.Next();
    ASSERT_EQ(p1.valid, 1);
    EXPECT_EQ(p1.kind, L::kPresentationHead);
    EXPECT_EQ(p1.heard, 1000u);
    EXPECT_EQ(p1.atNs, 1'500'000'000u);

    s.haveTimestamp = true; s.tsFrame = 960; s.tsTimeNs = 1'600'000'000;
    w.prod->PublishPlacement(s, true, 1'620'000'000, 5000, 1 * kSec);
    Poll p2 = w.Next();
    EXPECT_EQ(p2.kind, L::kPresentationTimestamp);
    EXPECT_EQ(p2.heard, 960u);

    L::Producer::PlacementSample failed; failed.haveFallback = true; failed.fallbackFrame = 9999;   // timestamp read failed
    w.prod->PublishPlacement(failed, true, 1'700'000'000, 5000, 1 * kSec);
    Poll p3 = w.Next();
    EXPECT_EQ(p3.kind, L::kPresentationTimestamp) << "after the latch the head must never be published";
    EXPECT_EQ(p3.heard, 960u);
    EXPECT_EQ(p3.atNs, 1'600'000'000u);
}

/**
 * TA1 (what tested): rejections. (1) A timestamp whose time predates the play start (stale from before play()) is rejected: with
 *   a fallback offered the record is HEAD (the stale timestamp did not latch), a later valid timestamp then latches. (2) After
 *   accepting frame 5000, a timestamp at frame 4000 with a later time is rejected: the record still reads 5000.
 * TA2 (user-observable): a stale timestamp from the previous play or a backward one never drags the waveform to a position the
 *   audio has already passed.
 * TA3 (semantics): Producer::PublishPlacement ("rejected if it predates the play start, or its frame is below the last
 *   published frame in the epoch").
 */
TEST(LuminousPlacement, AStaleOrBackwardTimestampIsRejected) {
    World w; w.Open(w.Fmt()); w.Arm();
    const int64_t playStart = 5 * kSec;
    L::Producer::PlacementSample stale; stale.haveTimestamp = true; stale.tsFrame = 100; stale.tsTimeNs = 4 * kSec;
    stale.haveFallback = true; stale.fallbackFrame = 700;
    w.prod->PublishPlacement(stale, true, 5'100'000'000, 100000, playStart);
    Poll a = w.Next();
    EXPECT_EQ(a.kind, L::kPresentationHead) << "the pre-play timestamp must not have been accepted";
    EXPECT_EQ(a.heard, 700u);

    L::Producer::PlacementSample good; good.haveTimestamp = true; good.tsFrame = 5000; good.tsTimeNs = 5'200'000'000;
    w.prod->PublishPlacement(good, true, 5'210'000'000, 100000, playStart);
    Poll b = w.Next();
    EXPECT_EQ(b.kind, L::kPresentationTimestamp);
    EXPECT_EQ(b.heard, 5000u);

    L::Producer::PlacementSample back; back.haveTimestamp = true; back.tsFrame = 4000; back.tsTimeNs = 5'300'000'000;
    w.prod->PublishPlacement(back, true, 5'310'000'000, 100000, playStart);
    Poll c = w.Next();
    EXPECT_EQ(c.heard, 5000u) << "a backward frame must be rejected";
    EXPECT_EQ(c.atNs, 5'200'000'000u);
}

/**
 * TA1 (what tested): the pause path. After a latch at frame 48000 at t = 10 s (48 kHz), a pause at now = 11 s with no timestamp:
 *   (1) written = 70000: the extrapolated position 48000 + 1 s * 48000 = 96000 is CLAMPED to 70000; (2) written = 200000:
 *   not clamped, 96000. Both publish kind TIMESTAMP, playing = 0, at = now.
 * TA2 (user-observable): when the music is paused, the waveform stops at the true paused position and never beyond the audio
 *   that was actually written.
 * TA3 (semantics): Producer::PublishPlacement pause contract; Placement (what is heard cannot exceed what was
 *   written). Hand values: 48000 + 48000 = 96000.
 */
TEST(LuminousPlacement, PauseExtrapolatesTheLastTimestamp_ClampedToFramesWritten) {
    for (int64_t written : {int64_t(70000), int64_t(200000)}) {
        SCOPED_TRACE(written);
        World w; w.Open(w.Fmt()); w.Arm();
        L::Producer::PlacementSample s; s.haveTimestamp = true; s.tsFrame = 48000; s.tsTimeNs = 10 * kSec;
        w.prod->PublishPlacement(s, true, 10 * kSec, written, 9 * kSec);
        w.Next();
        L::Producer::PlacementSample none;   // the pause read: nothing offered
        w.prod->PublishPlacement(none, false, 11 * kSec, written, 9 * kSec);
        Poll p = w.Next();
        EXPECT_EQ(p.kind, L::kPresentationTimestamp);
        EXPECT_EQ(p.playing, 0);
        EXPECT_EQ(p.heard, uint64_t(std::min<int64_t>(written, 96000)));
        EXPECT_EQ(p.atNs, uint64_t(11 * kSec));
    }
}

/**
 * TA1 (what tested): the latch resets at an epoch bump. After a latch and a bump, a sample with only a fallback publishes HEAD
 *   again (not suppressed), and a timestamp with a frame LOWER than the previous epoch's last (100 < 5000) is accepted.
 * TA2 (user-observable): after a seek or a track change, a route whose timestamps restart from a lower position is placed
 *   correctly at once.
 * TA3 (semantics): Producer::PublishPlacement ("the latch resets at every epoch bump").
 */
TEST(LuminousPlacement, TheLatchAndTheBackwardFloorResetAtAnEpochBump) {
    World w; w.Open(w.Fmt()); w.Arm();
    L::Producer::PlacementSample s; s.haveTimestamp = true; s.tsFrame = 5000; s.tsTimeNs = 2 * kSec;
    w.prod->PublishPlacement(s, true, 2 * kSec, 100000, 1 * kSec);
    w.Next();
    w.prod->BumpEpoch();
    L::Producer::PlacementSample fb; fb.haveFallback = true; fb.fallbackFrame = 300;
    w.prod->PublishPlacement(fb, true, 3 * kSec, 100000, 1 * kSec);
    Poll p = w.Next();
    EXPECT_EQ(p.valid, 1);
    EXPECT_EQ(p.kind, L::kPresentationHead) << "a new epoch starts un-latched";
    EXPECT_EQ(p.heard, 300u);
    s.tsFrame = 100; s.tsTimeNs = 3'100'000'000;
    w.prod->PublishPlacement(s, true, 3'100'000'000, 100000, 1 * kSec);
    Poll q = w.Next();
    EXPECT_EQ(q.kind, L::kPresentationTimestamp);
    EXPECT_EQ(q.heard, 100u);
}

/**
 * TA1 (what tested): arm, tap 4000+ points (24,100 frames at 48 kHz = 4016 points of 6 frames), then let the lease lapse (virtual
 *   +600 ms) and tap once more (the producer disarms and writes nothing). The next poll is an arming call: it returns 0 entries,
 *   ARMED_BY_THIS_CALL set, the presentation not valid, and next-seq = head (the 4000 stale points are not delivered). The next
 *   tap then bumps the epoch; the poll after returns only entries of the new epoch (none of the old epoch), which number
 *   floor(3000/6) = 500.
 * TA2 (user-observable): when the stage returns after a gap it does not flash seconds-old points, and it starts from a fresh
 *   trace.
 * TA3 (semantics): Arm by lease and Epoch (a re-arm after a lease lapse bumps the epoch); CopySince's arming-call contract.
 */
TEST(LuminousRearm, TheArmingPollCopiesNothing_TheNextTapOpensANewEpoch_OnlyNewEntriesFollow) {
    World w; w.Open(w.Fmt()); w.Arm();
    const uint64_t staleSeq = w.seq;                      // a reader cursor that will fall far behind
    auto a = Dc(24100, 8192);
    w.prod->Tap(a.data(), 24100, 0);
    Poll before = w.Next();
    ASSERT_GE(before.n, 4000);
    const uint32_t oldEpoch = before.epoch;

    g_nowNs += 600'000'000;                               // the lease lapses
    auto one = Dc(6, 8192);
    w.prod->Tap(one.data(), 6, 24100);                    // disarms itself, writes nothing
    EXPECT_FALSE(w.ring->Armed());
    const uint64_t headBefore = w.ring->Head();

    Poll arming = DoPoll(*w.ring, staleSeq);              // the arming call, from a cursor 4000 entries behind
    EXPECT_NE(arming.flags & L::kCopyArmedByThisCall, 0u);
    EXPECT_EQ(arming.n, 0);
    EXPECT_EQ(arming.valid, 0);
    EXPECT_EQ(arming.next, arming.head);
    EXPECT_EQ(arming.head, headBefore);
    w.seq = arming.next;

    auto b = Dc(3000, 4096);
    w.prod->Tap(b.data(), 3000, 24106);
    Poll after = w.Next();
    EXPECT_GT(after.epoch, oldEpoch) << "the re-arm opens a new epoch";
    EXPECT_EQ(after.n, 500);
    for (int i = 0; i < after.n; ++i) EXPECT_EQ(after.Epoch(i), after.epoch) << "entry " << i;
}

/**
 * TA1 (what tested): the ring holds 5 entries of epoch E followed by 5 of epoch E+1 while the header snapshot epoch is E (the
 *   epoch bump landed between the reader's snapshot and its read: entries are published with an epoch the snapshot predates).
 *   The first copy returns exactly the 5 entries of E and stops; after the ring's epoch becomes E+1 the next poll delivers the
 *   5 entries under header epoch E+1. No copy ever mixes epochs.
 * TA2 (user-observable): a seek landing mid-frame never paints a point of the old position next to a point of the new one.
 * TA3 (semantics): Epoch ("a reader never draws across an epoch"): the copy-out holds exactly one epoch.
 */
TEST(LuminousEpochPerCopy, ACopyStopsAtTheFirstEntryNewerThanItsSnapshot) {
    World w; w.Arm();
    const uint32_t e = w.ring->Epoch();
    for (uint32_t k = 0; k < 10; ++k) {
        uint32_t words[L::kEntryWords] = {};
        words[L::entry::kEpoch] = k < 5 ? e : e + 1;
        words[L::entry::kStampLo] = k;
        words[L::entry::kSpanFrames] = 6;
        w.ring->Publish(words);
    }
    Poll one = w.Next();
    EXPECT_EQ(one.epoch, e);
    ASSERT_EQ(one.n, 5);
    for (int i = 0; i < 5; ++i) EXPECT_EQ(one.Epoch(i), e);
    EXPECT_EQ(one.next, 5u);
    w.ring->BumpEpoch();
    Poll two = w.Next();
    EXPECT_EQ(two.epoch, e + 1);
    ASSERT_EQ(two.n, 5);
    for (int i = 0; i < 5; ++i) { EXPECT_EQ(two.Epoch(i), e + 1); EXPECT_EQ(two.Stamp(i), 5 + i); }
}

/**
 * TA1 (what tested): at 48 kHz (6-frame points, grid edges at multiples of 6) taps 12 frames at cursor 0, then 3 frames at
 *   cursor 100 (a forward gap), then 6 frames at cursor 200 (another forward gap). Asserts: the two contiguous points
 *   (stamps 0 and 6, span 6) are NOT partial; every slice that began mid-grid or was cut by a gap is emitted with the PARTIAL
 *   flag and its TRUE span: stamp 100 span 2 (frames 100,101 end at the grid edge 102), stamp 102 span 1 (cut by the gap to
 *   200), stamp 200 span 4 (frames 200..203, grid edge 204).
 * TA2 (user-observable): after a gap in the audio the stage draws a short point for exactly the music that was there, never a
 *   full-width point stretched over silence.
 * TA3 (semantics): Producer::Tap gap contract ("a forward gap emits the open partial slice ... carries its true span"); the
 *   grid boundary floor(k*rate*125/1e6).
 */
TEST(LuminousPartial, AForwardGapEmitsTheOpenSliceWithItsTrueSpan) {
    World w; w.Open(w.Fmt()); w.Arm();
    auto a = Dc(12, 1000), b = Dc(3, 1000), c = Dc(6, 1000);
    w.prod->Tap(a.data(), 12, 0);
    w.prod->Tap(b.data(), 3, 100);
    w.prod->Tap(c.data(), 6, 200);
    Poll p = w.Next();
    ASSERT_EQ(p.n, 5);
    EXPECT_EQ(p.Stamp(0), 0);   EXPECT_EQ(p.Span(0), 6u); EXPECT_EQ(p.EFlags(0) & L::kEntryPartial, 0);
    EXPECT_EQ(p.Stamp(1), 6);   EXPECT_EQ(p.Span(1), 6u); EXPECT_EQ(p.EFlags(1) & L::kEntryPartial, 0);
    EXPECT_EQ(p.Stamp(2), 100); EXPECT_EQ(p.Span(2), 2u); EXPECT_NE(p.EFlags(2) & L::kEntryPartial, 0);   // frames 100,101 fill grid point [96,102)
    EXPECT_EQ(p.Stamp(3), 102); EXPECT_EQ(p.Span(3), 1u); EXPECT_NE(p.EFlags(3) & L::kEntryPartial, 0);   // frame 102 opened [102,108), cut by the next gap
    EXPECT_EQ(p.Stamp(4), 200); EXPECT_EQ(p.Span(4), 4u); EXPECT_NE(p.EFlags(4) & L::kEntryPartial, 0);   // frames 200..203 of [198,204)
}

/**
 * TA1 (what tested): taps 3 frames at cursor 5000, then 6 frames at cursor 4000 (a BACKWARD cursor without an epoch). Asserts the
 *   slice that began at 5000 is dropped (no entry with stamp 5000 or any content of it is ever published) and the new run
 *   begins at 4000 (a PARTIAL point, stamp 4000, span 2 up to the grid edge 4002).
 * TA2 (user-observable): content whose position cannot be attributed is not drawn.
 * TA3 (semantics): Producer::Tap ("a backward cursor drops it").
 */
TEST(LuminousPartial, ABackwardCursorDropsTheOpenSlice) {
    World w; w.Open(w.Fmt()); w.Arm();
    auto a = Dc(3, 20000), b = Dc(6, 1000);
    w.prod->Tap(a.data(), 3, 5000);
    w.prod->Tap(b.data(), 6, 4000);
    Poll p = w.Next();
    for (int i = 0; i < p.n; ++i) EXPECT_NE(p.Stamp(i), 5000) << "the dropped slice leaked";
    ASSERT_GE(p.n, 1);
    EXPECT_EQ(p.Stamp(0), 4000);
    EXPECT_EQ(p.Span(0), 2u);
    EXPECT_NE(p.EFlags(0) & L::kEntryPartial, 0);
    EXPECT_NEAR(p.F(0, L::entry::kMaxL), 1000 / 32768.0, 1e-6) << "no content of the dropped slice";
}

/**
 * TA1 (what tested): the AAudio underrun exactly as production models it (the callback taps ONLY the consumed leading frames,
 *   and its stream cursor advances by the WHOLE burst, zero-fill included: lumCursor_ += numFrames). 4000 bursts of 4 frames of
 *   DC +0.5 float; every 5th burst underruns (1 real frame, 3 zero-filled). Asserts no point contains a zero (min = max = 0.5),
 *   the gaps appear as PARTIAL points, every point's span is at most the 6-frame grid point, and the spans sum to exactly the
 *   real frames handed over (13,600), less at most one open slice.
 * TA2 (user-observable): an underrun on the speaker path never draws silence into the music, and the points around it are
 *   short, true ones.
 * TA3 (semantics): AAudio tap contract (zero-filled frames excluded; they surface as a cursor gap).
 */
TEST(LuminousPartial, AnAAudioUnderrunSurfacesAsPartialPoints_AndNeverAsSilence) {
    World w; L::TapFormat f = w.Fmt(L::kF32, 32); w.Open(f); w.Arm();
    std::vector<float> burst(4 * 2, 0.5f);
    int64_t cursor = 0, real = 0;
    int64_t spanSum = 0, partials = 0, points = 0, bad = 0;
    for (int b = 0; b < 4000; ++b) {
        const int consumed = (b % 5 == 4) ? 1 : 4;
        real += consumed;
        w.prod->Tap(burst.data(), consumed, cursor);
        cursor += 4;
        if (b % 100 == 99) {
            Poll p = w.Next();
            for (int i = 0; i < p.n; ++i) {
                ++points; spanSum += p.Span(i);
                if (p.EFlags(i) & L::kEntryPartial) ++partials;
                if (p.F(i, L::entry::kMinL) != 0.5f || p.F(i, L::entry::kMaxL) != 0.5f) ++bad;
                if (p.Span(i) > 6u) ++bad;
            }
        }
    }
    EXPECT_GT(points, 1000);
    EXPECT_EQ(bad, 0);
    EXPECT_GT(partials, 100) << "gaps must surface as partial points";
    EXPECT_EQ(real, 13600);
    EXPECT_LE(spanSum, real);
    EXPECT_GE(spanSum, real - 6);
}

/**
 * TA1 (what tested): 150 times: a producer A taps DC +0.5 from its own thread as fast as it can (one point per call); once it
 *   has published, the main thread opens producer B on the same ring (TakeOwnership) and, after Open returns, records the ring
 *   head and epoch, then taps DC -0.5 itself. After A's thread is stopped, every entry published at or after the recorded head
 *   must belong to B: epoch not older than the take's epoch, value -0.5 on both channels, min = max (a whole, untorn entry),
 *   and none carries A's value. A bounded number of iterations, well under a second.
 * TA2 (user-observable): when a new session takes over the audio route, no point of the displaced session appears after the
 *   switch, and no half-written point is drawn.
 * TA3 (semantics): Ownership (single producer; lifecycle order not trusted); Ring takeover invariant (the taker waits out a
 *   stale in-flight tap, then the stale tap stands down). The bounded wait is ~2 ms of yields: on a heavily loaded host a
 *   descheduled stale tap could in principle outlive it, so this asserts the bounded-wait contract, not an unbounded one.
 */
TEST(LuminousTakeover, NoEntryAfterTheTakeCarriesTheDisplacedProducer) {
    for (int iter = 0; iter < 150; ++iter) {
        World w; w.Arm();
        L::Producer a(*w.ring);
        ASSERT_TRUE(a.Open(w.Fmt(L::kF32, 32)));
        std::atomic<bool> stop{false};
        std::atomic<int> tapped{0};
        std::thread t([&] {
            std::vector<float> dc(6 * 2, 0.5f);
            int64_t cursor = 0;
            while (!stop.load(std::memory_order_relaxed)) {
                a.Tap(dc.data(), 6, cursor); cursor += 6;
                tapped.fetch_add(1, std::memory_order_relaxed);
                std::this_thread::yield();
            }
        });
        while (tapped.load() < 50) std::this_thread::yield();
        L::Producer b(*w.ring);
        ASSERT_TRUE(b.Open(w.Fmt(L::kF32, 32)));
        const uint64_t headAtTake = w.ring->Head();
        const uint32_t epochAtTake = w.ring->Epoch();
        std::vector<float> neg(6 * 2, -0.5f);
        for (int k = 0; k < 20; ++k) { b.Tap(neg.data(), 6, int64_t(k) * 6); std::this_thread::yield(); }
        stop = true; t.join();
        Poll p = DoPoll(*w.ring, headAtTake);
        ASSERT_FALSE(p.flags & L::kCopyLapped);
        for (int i = 0; i < p.n; ++i) {
            ASSERT_GE(int32_t(p.Epoch(i) - epochAtTake), 0) << "iter " << iter << " entry " << i << ": the displaced producer's epoch";
            ASSERT_EQ(p.F(i, L::entry::kMinL), -0.5f) << "iter " << iter << " entry " << i;
            ASSERT_EQ(p.F(i, L::entry::kMaxL), -0.5f);
            ASSERT_EQ(p.F(i, L::entry::kMinR), -0.5f);
            ASSERT_EQ(p.F(i, L::entry::kMaxR), -0.5f);
        }
        a.Close();
    }
}

namespace {

uint8_t FlagsFor(uint8_t origin, float l, float r) {
    World w; w.Open(w.Fmt(L::kF32, 32, origin)); w.Arm();
    std::vector<float> fr(24 * 2, 0.0f);
    fr[2] = l; fr[3] = r;                     // frame 1
    w.prod->Tap(fr.data(), 24, 0);
    Poll p = w.Next();
    uint8_t f = 0;
    for (int i = 0; i < p.n; ++i) f |= p.EFlags(i);
    return f & 0x0F;
}

constexpr uint8_t kPosL = L::kFsPosL, kNegL = L::kFsNegL, kPosR = L::kFsPosR, kNegR = L::kFsNegR;

}  // namespace

/**
 * TA1 (what tested): a float stream that ORIGINATED as n-bit integers (n = 16, then 24). The float image of the positive
 *   full-scale code is 1 - 2^-(n-1) (n=16: 0.999969482421875; n=24: 0.9999998807907104); one code below is 1 - 2^-(n-2); the
 *   negative full-scale code is -1.0. Asserts the positive image flags POS (L and R), one code below flags nothing, -1.0 flags
 *   NEG, and the NEGATIVE image of the positive code (-(1 - 2^-(n-1))) flags nothing.
 * TA2 (user-observable): a 16- or 24-bit file decoded to float lights the full-scale ring exactly when the original integer
 *   code reached full scale (a float 0.99997 is the 16-bit ceiling), not only at a float 1.0 it can never reach.
 * TA3 (semantics): Full scale (a code at full scale, exactly; integer origin: x >= 1 - 2^-(n-1)
 *   or x <= -1). Values are exact binary fractions, hand-derived.
 */
TEST(LuminousFullScaleOrigin, IntegerOriginFloat_FlagsThePositiveCodeImage_NotOneBelow) {
    for (int n : {16, 24}) {
        SCOPED_TRACE(n);
        const float posFs = float(1.0 - std::ldexp(1.0, -(n - 1)));
        const float below = float(1.0 - std::ldexp(1.0, -(n - 2)));
        EXPECT_EQ(FlagsFor(uint8_t(n), posFs, posFs), kPosL | kPosR);
        EXPECT_EQ(FlagsFor(uint8_t(n), below, below), 0);
        EXPECT_EQ(FlagsFor(uint8_t(n), -1.0f, -1.0f), kNegL | kNegR);
        EXPECT_EQ(FlagsFor(uint8_t(n), -posFs, -posFs), 0) << "the negative image of the positive code is not negative full scale";
        EXPECT_EQ(FlagsFor(uint8_t(n), 1.0f, 0.0f), kPosL) << "1.0 is at or above the ceiling";
    }
    EXPECT_FLOAT_EQ(float(1.0 - std::ldexp(1.0, -15)), 0.999969482421875f);
}

/**
 * TA1 (what tested): origin depth 0 (a float origin, or unknown). Only |x| >= 1.0 flags: 1.0 flags POS, -1.0 NEG, 1.25 POS; the
 *   largest float below 1.0 (nextafterf(1, 0)) and 0.9999 do not.
 * TA2 (user-observable): a native float master lights the ring only at or beyond digital full scale.
 * TA3 (semantics): "Float: |x| >= 1.0"; TapFormat::originDepthBits = 0.
 */
TEST(LuminousFullScaleOrigin, FloatOrigin_FlagsOnlyAtOrAboveOne) {
    EXPECT_EQ(FlagsFor(0, 1.0f, 0.0f), kPosL);
    EXPECT_EQ(FlagsFor(0, 0.0f, -1.0f), kNegR);
    EXPECT_EQ(FlagsFor(0, 1.25f, 0.0f), kPosL);
    EXPECT_EQ(FlagsFor(0, std::nextafterf(1.0f, 0.0f), 0.9999f), 0);
    EXPECT_EQ(FlagsFor(0, float(1.0 - std::ldexp(1.0, -15)), 0.0f), 0) << "an n=16 image is NOT full scale for a float origin";
}

/**
 * TA1 (what tested): single-threaded edges of the lease, on the INJECTED clock (`Armed()` is judged against
 *   the ring's clock, so these edges are read on it, not on the real one): a lease refreshed at t = 1 s is armed and held at 1 s; at
 *   1.4 s TryDisarmExpired is false and it is still armed and held; at exactly 1.5 s (the lease itself) it is still armed; at 1.6 s
 *   `Armed()` is FALSE (the clock judges it lapsed) while `LeaseHeld()` (the raw word) is still TRUE until a compare-exchange clears it;
 *   TryDisarmExpired(1.6 s) is then true and the word is clear (neither Armed nor LeaseHeld); a disarmed ring refuses
 *   TryDisarmExpired; the raw-word assertions use `LeaseHeld()`.
 * TA2 (user-observable): the audio thread never disarms a stage that is reading, and an expired lease is disarmed to every gate that asks.
 * TA3 (semantics): lease (500 ms); Ring::TryDisarmExpired, Ring::Armed (clock-judged), Ring::LeaseHeld (raw).
 */
TEST(LuminousLeaseCas, ExpiryEdges) {
    auto ringp = std::unique_ptr<L::Ring>(new L::Ring()); L::Ring& ring = *ringp; uint8_t b[L::kCopyHeaderBytes];
    ring.SetClockForTest(&Clock);
    g_nowNs = 1 * kSec;
    ring.CopySince(0, b, sizeof b, 1 * kSec);
    EXPECT_TRUE(ring.Armed());
    EXPECT_TRUE(ring.LeaseHeld());
    g_nowNs = 1 * kSec + 400'000'000;
    EXPECT_FALSE(ring.TryDisarmExpired(g_nowNs));
    EXPECT_TRUE(ring.Armed());
    EXPECT_TRUE(ring.LeaseHeld());
    g_nowNs = 1 * kSec + 500'000'000;
    EXPECT_TRUE(ring.Armed()) << "exactly the lease is not yet lapsed";
    g_nowNs = 1 * kSec + 600'000'000;
    EXPECT_FALSE(ring.Armed()) << "the clock judges the lease lapsed";
    EXPECT_TRUE(ring.LeaseHeld()) << "the raw word stays set until a compare-exchange clears it";
    EXPECT_TRUE(ring.TryDisarmExpired(g_nowNs));
    EXPECT_FALSE(ring.Armed());
    EXPECT_FALSE(ring.LeaseHeld());
    EXPECT_FALSE(ring.TryDisarmExpired(9 * kSec));
}

/**
 * TA1 (what tested): the race. 100,000 trials, each: the ring is armed with a lease at t = 1 s; then, started together from two
 *   threads, a reader refreshes the lease (CopySince at t = 9 s) while the producer side calls TryDisarmExpired(9.4 s) (a time at
 *   which the OLD lease is expired and the REFRESHED one is not). Whatever the interleaving, after both finish the ring must be
 *   armed: either the disarm won first and the refresh re-armed, or the refresh won and the disarm refused. A disarm that
 *   decided "expired" from the old lease and then stored 0 AFTER the refresh would leave the ring disarmed; the
 *   compare-exchange makes that impossible. The final state is read with `LeaseHeld()`, the raw word the CAS
 *   protects; `Armed()` also judges the real clock, against which these virtual lease times are long expired.
 * TA2 (user-observable): a stage that comes back at the very instant the audio thread gives up on it is never left with a dead
 *   waveform until the next poll.
 * TA3 (semantics): Ring::TryDisarmExpired ("fails if a reader renewed it meanwhile"); lease. The trial count is large
 *   because the window is narrow; this is a statistical witness, backed by the single-threaded contract test above.
 */
TEST(LuminousLeaseCas, ARefreshRacingADisarmLeavesTheRingArmed) {
    auto ringp = std::unique_ptr<L::Ring>(new L::Ring()); L::Ring& ring = *ringp; std::vector<uint8_t> buf(L::kCopyHeaderBytes);
    constexpr int kTrials = 100000;
    std::atomic<int> go{-1}, done{-1};
    std::atomic<bool> quit{false};
    std::thread disarmer([&] {
        int seen = -1;
        while (!quit.load(std::memory_order_acquire)) {
            const int g = go.load(std::memory_order_acquire);
            if (g == seen || g < 0) continue;
            seen = g;
            ring.TryDisarmExpired(9 * kSec + 400'000'000);
            done.store(g, std::memory_order_release);
        }
    });
    int failures = 0;
    for (int i = 0; i < kTrials; ++i) {
        ring.CopySince(0, buf.data(), buf.size(), 1 * kSec);          // armed, lease 1 s
        go.store(i, std::memory_order_release);
        ring.CopySince(0, buf.data(), buf.size(), 9 * kSec);          // the refresh, racing the disarm
        while (done.load(std::memory_order_acquire) != i) {}
        if (!ring.LeaseHeld()) ++failures;     // the raw word: `Armed()` is clock-judged and this ring has the real clock
    }
    quit = true; disarmer.join();
    EXPECT_EQ(failures, 0) << "a refresh was lost to a racing disarm";
}

/**
 * TA1 (what tested): a PAUSED producer. A producer is opened, armed by a reader's copy and taps 24100 frames (an epoch E, ~4000 points
 *   read). It then stops tapping (a paused session never reaches Tap) while the ring's clock runs 600 ms past the lease with no reader
 *   copy. Asserts: before the pause `WantsTap()` is true; at +600 ms the raw word is still set (`LeaseHeld()` true) and `Armed()` is
 *   FALSE (clock-judged); `WantsTap()` returns FALSE and, by the compare-exchange it makes, CLEARS the word (`LeaseHeld()` false, `Armed()`
 *   false). Then a reader's copy (the arming call, which copies nothing and reports ARMED_BY_THIS_CALL) and a Tap of 3000 contiguous frames
 *   open a FRESH epoch: the next poll's epoch is greater than E, holds exactly the 500 new points, and none of epoch E.
 * TA2 (user-observable): a paused song stops costing the audio thread a publish; when the stage comes back, it starts from a fresh trace
 *   and never flashes the seconds-old points the paused producer was holding.
 * TA3 (semantics): lease and Epoch ("a fresh epoch on re-arm after a lease lapse", exactly as Tap's own expiry path does):
 *   Producer::WantsTap clears an expired lease and marks the producer's held state stale; Tap's arm path consumes the mark. Without the
 *   mark this test fails at the epoch assertion (the producer, never having seen its own disarm, would continue epoch E).
 */
TEST(LuminousWantsTap, APausedProducer_IsDisarmedByWantsTap_AndTheNextArmOpensAFreshEpoch) {
    World w; w.Open(w.Fmt()); w.Arm();
    auto a = Dc(24100, 8192);
    w.prod->Tap(a.data(), 24100, 0);
    Poll before = w.Next();
    ASSERT_GE(before.n, 4000);
    const uint32_t oldEpoch = before.epoch;
    EXPECT_TRUE(w.prod->WantsTap()) << "a live lease";

    g_nowNs += 600'000'000;                               // paused: no Tap, no reader copy, the lease lapses
    EXPECT_TRUE(w.ring->LeaseHeld()) << "the raw word is still set";
    EXPECT_FALSE(w.ring->Armed()) << "but the clock judges it lapsed";
    EXPECT_FALSE(w.prod->WantsTap());
    EXPECT_FALSE(w.ring->LeaseHeld()) << "WantsTap cleared the expired word";
    EXPECT_FALSE(w.ring->Armed());
    EXPECT_FALSE(w.prod->WantsTap()) << "and stays false";

    Poll arming = DoPoll(*w.ring, w.seq);                 // the next arm: a reader's copy
    EXPECT_NE(arming.flags & L::kCopyArmedByThisCall, 0u);
    EXPECT_EQ(arming.n, 0);
    w.seq = arming.next;
    EXPECT_TRUE(w.ring->Armed());
    auto b = Dc(3000, 4096);
    w.prod->Tap(b.data(), 3000, 24100);
    Poll after = w.Next();
    EXPECT_GT(after.epoch, oldEpoch) << "the re-arm after a WantsTap-observed lapse opens a new epoch";
    EXPECT_EQ(after.n, 500);
    for (int i = 0; i < after.n; ++i) EXPECT_EQ(after.Epoch(i), after.epoch) << "entry " << i;
}

/**
 * TA1 (what tested): a LIVE lease. With a reader's copy at t, `WantsTap()` is true at t, at t + 250 ms, and at exactly t + 500 ms
 *   (the lease is "expired" only when strictly older), however often it is asked (1000 calls); it never clears the word (`LeaseHeld()` stays
 *   true) and never marks the producer stale: a Tap afterwards CONTINUES the same epoch (the epoch is unchanged and the points are
 *   contiguous, 500 for 3000 frames). After a renewing poll, 500 ms later it is still true and one nanosecond more makes it false. A producer that is not open (no token) and one
 *   that was closed answer false without touching the lease.
 * TA2 (user-observable): while the stage reads, the audio thread keeps publishing and the trace is never reset.
 * TA3 (semantics): Producer::WantsTap ("two relaxed loads" on the live path: it returns before TryDisarmExpired, so a live lease
 *   costs no compare-exchange). LIMIT: the absence of the CAS itself is not counted (the CAS is an inline atomic with no hook); what is
 *   asserted is its two observable effects, the word left set and no fresh epoch, and the code path is the early `return true`.
 */
TEST(LuminousWantsTap, ALiveLeaseStaysTrue_CostsNoDisarm_AndMarksNothingStale) {
    World w; w.Open(w.Fmt()); w.Arm();
    auto a = Dc(24100, 8192);
    w.prod->Tap(a.data(), 24100, 0);
    Poll before = w.Next();
    const uint32_t epoch = before.epoch;
    ASSERT_GE(before.n, 4000);

    EXPECT_TRUE(w.prod->WantsTap());
    g_nowNs += 250'000'000;
    for (int i = 0; i < 1000; ++i) ASSERT_TRUE(w.prod->WantsTap());
    g_nowNs += 250'000'000;                               // exactly the lease
    EXPECT_TRUE(w.prod->WantsTap()) << "exactly the lease is not expired";
    EXPECT_TRUE(w.ring->LeaseHeld());
    EXPECT_TRUE(w.ring->Armed());

    auto b = Dc(3000, 4096);
    w.prod->Tap(b.data(), 3000, 24100);                   // a Tap on the exact-edge lease continues
    Poll after = w.Next();
    EXPECT_EQ(after.epoch, epoch) << "a live lease marked nothing stale: no new epoch";
    EXPECT_EQ(after.n, 500);

    // The poll above renewed the lease at this instant: 500 ms still holds, one nanosecond more does not.
    g_nowNs += 500'000'000;
    EXPECT_TRUE(w.prod->WantsTap());
    g_nowNs += 1;
    EXPECT_FALSE(w.prod->WantsTap()) << "one nanosecond past the lease";

    World closed; closed.Open(closed.Fmt()); closed.Arm();
    closed.prod->Close();
    EXPECT_FALSE(closed.prod->WantsTap()) << "a closed producer wants no tap";
    EXPECT_TRUE(closed.ring->LeaseHeld()) << "and does not touch the lease";
    World unopened;
    unopened.prod.reset(new L::Producer(*unopened.ring));
    unopened.Arm();
    EXPECT_FALSE(unopened.prod->WantsTap()) << "an unopened producer wants no tap";
}

/**
 * TA1 (what tested): (staged, deterministic) a reader renews the lease AFTER WantsTap has read the clock and BEFORE it judges the expiry.
 *   The ring's injected clock function performs the renewal itself on its Nth call: the lease is set at t = 1 s, the clock reads 1.6 s (the
 *   lease would be lapsed at that reading), and inside that very read a reader's copy renews the word to 1.6 s. `WantsTap()` then finds the
 *   word live: true; the word is kept (`LeaseHeld()`), and no stale mark is set: a Tap afterwards continues the same epoch. (statistical)
 *   The race to the compare-exchange itself: 100,000 trials, each a lease set at 1 s, a clock at 9.4 s, and, started together from two
 *   threads, a reader's renewing copy (at 9 s) against `WantsTap()`; whichever wins, the word is set afterwards (the disarm won and the
 *   reader re-armed, or the reader won and the disarm refused).
 * TA2 (user-observable): a stage that comes back at the very instant the producer gives up on it is not left dead.
 * TA3 (semantics): WantsTap's "a reader that renewed meanwhile wins" (the compare-exchange in Ring::TryDisarmExpired). LIMIT, stated: the
 *   exact window between WantsTap's `LeaseExpired` load and the compare-exchange has no hook (both are inline atomics), so that window
 *   cannot be staged deterministically; it is covered by the statistical trial and by the existing `LuminousLeaseCas` race on
 *   TryDisarmExpired itself. The staged part proves the ordering the clock read allows. The statistical part cannot prove the "no stale
 *   flag" half (that mark is private); the staged part proves it for the ordering it can reach.
 */
namespace {
std::atomic<int> g_clockCalls{0};
std::atomic<L::Ring*> g_renewRing{nullptr};
int64_t RenewingClock() {
    // The first call returns the true time and renews nothing; the call WantsTap makes (the second) renews, then returns the old reading.
    if (g_clockCalls.fetch_add(1) == 1) {
        uint8_t b[L::kCopyHeaderBytes];
        g_renewRing.load()->CopySince(0, b, sizeof b, 1 * kSec + 600'000'000);
    }
    return 1 * kSec + 600'000'000;
}
}  // namespace

TEST(LuminousWantsTap, AReaderRenewingBeforeTheExpiryJudgement_KeepsTheLease_AndMarksNothingStale) {
    World w; w.Open(w.Fmt()); w.Arm();                    // the lease is set at 1 s
    auto a = Dc(24100, 8192);
    w.prod->Tap(a.data(), 24100, 0);
    Poll before = w.Next();
    ASSERT_GE(before.n, 4000);
    const uint32_t epoch = before.epoch;

    g_clockCalls = 0;
    g_renewRing = w.ring.get();
    w.ring->SetClockForTest(&RenewingClock);
    EXPECT_EQ(w.ring->NowNs(), 1 * kSec + 600'000'000) << "call 0: the plain reading";
    EXPECT_TRUE(w.prod->WantsTap()) << "the reader renewed inside the clock read: the lease is live";
    EXPECT_GE(g_clockCalls.load(), 2) << "the staged renewal actually ran";
    EXPECT_TRUE(w.ring->LeaseHeld());
    w.ring->SetClockForTest(&Clock);
    g_nowNs = 1 * kSec + 700'000'000;
    auto b = Dc(3000, 4096);
    w.prod->Tap(b.data(), 3000, 24100);
    Poll after = w.Next();
    EXPECT_EQ(after.epoch, epoch) << "no stale mark was set: the producer continued its epoch";
    EXPECT_EQ(after.n, 500);
}

TEST(LuminousWantsTap, ARenewingCopyRacingWantsTap_NeverLeavesTheWordClear) {
    World w; w.Open(w.Fmt());
    std::vector<uint8_t> buf(L::kCopyHeaderBytes);
    constexpr int kTrials = 100000;
    std::atomic<int> go{-1}, done{-1};
    std::atomic<bool> quit{false};
    std::thread waiter([&] {
        int seen = -1;
        while (!quit.load(std::memory_order_acquire)) {
            const int g = go.load(std::memory_order_acquire);
            if (g == seen || g < 0) continue;
            seen = g;
            w.prod->WantsTap();
            done.store(g, std::memory_order_release);
        }
    });
    int failures = 0;
    for (int i = 0; i < kTrials; ++i) {
        g_nowNs = 9 * kSec + 400'000'000;                  // the producer's clock: the OLD lease (1 s) is lapsed, the renewed (9 s) is not
        w.ring->CopySince(0, buf.data(), buf.size(), 1 * kSec);   // armed, lease 1 s
        go.store(i, std::memory_order_release);
        w.ring->CopySince(0, buf.data(), buf.size(), 9 * kSec);   // the renewal, racing WantsTap
        while (done.load(std::memory_order_acquire) != i) {}
        if (!w.ring->LeaseHeld()) ++failures;
    }
    quit = true; waiter.join();
    EXPECT_EQ(failures, 0) << "a renewal was lost to a racing WantsTap";
}

/**
 * TA1 (what tested): a latched timestamp stream across the 32-bit boundary of the audio clock. Timestamps every 20 ms at 48 kHz (960 frames) start
 *   2000 frames below 2^32 and run 12 steps. (1) UNWRAPPED (what the sinks publish): every sample is accepted, the record's heard frame is
 *   strictly increasing and equals the true position at every step, ending at 2^32 - 2000 + 11*960 = 4,294,975,856. (2) RAW low 32 bits (what the
 *   sinks would publish without the unwrap): after the wrap the low word is small (< the last published frame), so the backward floor rejects every
 *   later sample and the record FREEZES at the last pre-wrap value, 4,294,967,296 - 2000 + 2*960 = 4,294,967,216 (steps 0..2 are below 2^32).
 * TA2 (user-observable): the waveform keeps moving past the 32-bit wrap of the audio clock instead of freezing for the rest of the session.
 * TA3 (semantics): Producer::PublishPlacement ("rejected if ... its frame is below the last published frame"); the sinks' unwrap.
 */
TEST(LuminousPlacement, AnUnwrappedTimestampStreamAdvancesAcrossA32BitBoundary_ARawOneFreezes) {
    const int64_t two32 = int64_t(1) << 32;
    for (int unwrapped = 1; unwrapped >= 0; --unwrapped) {
        SCOPED_TRACE(unwrapped ? "unwrapped" : "raw low word");
        World w; w.Open(w.Fmt()); w.Arm();
        int64_t prev = -1, last = 0;
        for (int i = 0; i < 12; ++i) {
            const int64_t pos = two32 - 2000 + int64_t(i) * 960;
            L::Producer::PlacementSample s; s.haveTimestamp = true; s.tsTimeNs = 2 * kSec + int64_t(i) * 20'000'000;
            s.tsFrame = unwrapped ? pos : (pos & 0xFFFFFFFFLL);
            w.prod->PublishPlacement(s, true, s.tsTimeNs, -1, 1 * kSec);
            Poll p = w.Next();
            last = int64_t(p.heard);
            if (unwrapped) { EXPECT_EQ(last, pos); EXPECT_GT(last, prev); }
            prev = last;
        }
        if (unwrapped) EXPECT_EQ(last, 4'294'975'856LL);
        else EXPECT_EQ(last, 4'294'967'216LL) << "the raw low word froze the latch at the wrap";
    }
}
