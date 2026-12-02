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

// luminous_ring_seqlock_tests.cpp -- the Luminous ring's seqlock, proved directly on a Ring instance.
//
// A local Ring (not the global one) is driven through its public Publish / CopySince / Head API with self-validating entries:
// entry number i carries i in its stamp words and a pure function of (i, word index) in every other word. A reader can
// therefore decide, from the entry alone, whether all sixteen words belong to one publication. Expected values come from that
// function and from index arithmetic, never from the ring's internals.
#include <gtest/gtest.h>

#include <atomic>
#include <cstdint>
#include <cstring>
#include <memory>
#include <random>
#include <string>
#include <thread>
#include <vector>

#include "luminous_ring.h"

namespace L = voxmachina::luminous;

namespace {

constexpr uint32_t kCapEntries = L::kRingCapacity;     // read here only to size the laps
constexpr uint32_t kBufEntries = 64;                   // the Kotlin reader's per-poll buffer

uint32_t Mix(uint64_t idx, uint32_t k) {
    return uint32_t((idx * 0x9E3779B1ull + k * 0x85EBCA6Bull) ^ (idx >> 3)) | 1u;
}

void MakeWords(uint64_t idx, uint32_t (&w)[L::kEntryWords]) {
    for (uint32_t k = 0; k < L::kEntryWords; ++k) w[k] = Mix(idx, k);
    w[L::entry::kEpoch] = 1;
    w[L::entry::kStampLo] = uint32_t(idx & 0xFFFFFFFFu);
    w[L::entry::kStampHi] = uint32_t(idx >> 32);
}

// Returns the entry's index if all sixteen words belong to one publication, else -1.
int64_t Validate(const uint8_t* e) {
    uint32_t w[L::kEntryWords];
    std::memcpy(w, e, L::kEntryBytes);
    const uint64_t idx = uint64_t(w[L::entry::kStampLo]) | (uint64_t(w[L::entry::kStampHi]) << 32);
    uint32_t want[L::kEntryWords];
    MakeWords(idx, want);
    return std::memcmp(w, want, L::kEntryBytes) == 0 ? int64_t(idx) : -1;
}

struct Copy {
    int32_t n;
    uint32_t flags;
    uint64_t next, head;
    std::vector<uint8_t> buf;
};

Copy Read(L::Ring& ring, uint64_t seq) {
    Copy c;
    c.buf.assign(L::kCopyHeaderBytes + kBufEntries * L::kEntryBytes, 0);
    c.n = ring.CopySince(seq, c.buf.data(), c.buf.size(), 1'000'000'000);
    std::memcpy(&c.flags, &c.buf[L::copy_off::kFlags], 4);
    std::memcpy(&c.next, &c.buf[L::copy_off::kNextSeq], 8);
    std::memcpy(&c.head, &c.buf[L::copy_off::kHeadSeq], 8);
    return c;
}

const uint8_t* EntryAt(const Copy& c, int32_t i) { return &c.buf[L::kCopyHeaderBytes + size_t(i) * L::kEntryBytes]; }

std::unique_ptr<L::Ring> NewRing() { return std::unique_ptr<L::Ring>(new L::Ring()); }

}  // namespace

/**
 * TA1 (what tested): a publisher thread publishes 3,000,000 self-validating entries into a local Ring as fast as it can
 *   (nothing between publications, so it laps a slow reader within microseconds) while two reader threads copy continuously:
 *   one from the head, one from the overwrite frontier (seq = head - capacity + 16..19, the oldest entries the ring still
 *   claims to hold, which the publisher is about to overwrite). Every copied entry is validated word by word against the
 *   entry's own index; consecutive entries in one copy must have consecutive indices. Asserts zero torn or stale entries and
 *   that the readers copied a large number of entries and that at least one copy reported a lap.
 * TA2 (user-observable): the live waveform never shows a spike or a level that belongs to no moment of the music, even when the
 *   audio thread laps the screen thread; a half-written point would draw as a flicker.
 * TA3 (semantics): the reader is a native copySince that does the seqlock read in C++; an overrun reports
 *   loss rather than returning stale data. Ring invariant I10 (per-entry seqlock; a lapped or torn entry is dropped, never
 *   half-read). The race is real: publication costs about 20 ns, a 64-entry copy about 1 microsecond.
 */
TEST(LuminousSeqlock, NoTornEntry_WhenThePublisherLapsTheReader) {
    auto ring = NewRing();
    constexpr uint64_t kN = 3'000'000;
    std::atomic<bool> done{false};
    std::atomic<int64_t> checked{0}, laps{0}, bad{0};
    std::string firstBad; std::atomic<bool> haveBad{false};
    auto reportBad = [&](const std::string& m) {
        bad++;
        if (!haveBad.exchange(true)) firstBad = m;
    };
    std::thread pub([&] {
        uint32_t w[L::kEntryWords];
        for (uint64_t i = 0; i < kN; ++i) { MakeWords(i, w); ring->Publish(w); }
        done = true;
    });
    auto reader = [&](bool frontier, uint32_t seed) {
        std::mt19937 rng(seed);
        uint64_t seq = 0;
        while (!done.load()) {
            if (frontier) {
                const uint64_t head = ring->Head();
                if (head < kCapEntries) continue;
                seq = head - kCapEntries + 16 + rng() % 4;   // inside the lap margin: the oldest claimed entries
            }
            Copy c = Read(*ring, seq);
            if (c.n < 0) { reportBad("copy refused"); return; }
            if (c.flags & L::kCopyLapped) laps++;
            int64_t prev = -1;
            for (int32_t i = 0; i < c.n; ++i) {
                const int64_t idx = Validate(EntryAt(c, i));
                if (idx < 0) { reportBad("torn entry (words from two publications)"); continue; }
                if (prev >= 0 && idx != prev + 1) reportBad("indices not consecutive: " + std::to_string(prev) + " then " + std::to_string(idx));
                prev = idx;
                ++checked;
            }
            if (!frontier) seq = c.next;
        }
    };
    std::thread r1(reader, false, 1), r2(reader, true, 2);
    pub.join(); r1.join(); r2.join();
    EXPECT_EQ(bad.load(), 0) << firstBad;
    EXPECT_GT(checked.load(), 100000) << "the readers must have copied a real volume of entries";
    EXPECT_GT(laps.load(), 0) << "the publisher must have lapped a reader at least once, or the race was never provoked";
}

/**
 * TA1 (what tested): publishes 3 ring-capacities + 904 entries, then reads from seq 0 (a reader that fell the whole
 *   ring behind). Asserts the copy reports a lap, returns only entries whose index is within the last `capacity` published
 *   (no stale entry), consecutive, ending at the newest (index head-1), with next-seq = head; an immediate second read from
 *   next-seq returns no entries and no lap; a read from a seq beyond the head reports a lap and returns no entries from the
 *   future.
 * TA2 (user-observable): after the screen thread stalls for a long time, the waveform resumes with the music being heard now
 *   and never replays seconds-old audio as if live.
 * TA3 (semantics): an overrun reports loss rather than returning stale data (Ring invariant I10).
 */
TEST(LuminousSeqlock, Overrun_ReportsLoss_AndReturnsOnlyFreshEntries) {
    auto ring = NewRing();
    Read(*ring, 0);   // the arming copy (copies nothing)
    constexpr uint64_t kN = 3 * uint64_t(kCapEntries) + 904;   // more than three rings
    uint32_t w[L::kEntryWords];
    for (uint64_t i = 0; i < kN; ++i) { MakeWords(i, w); ring->Publish(w); }
    Copy c = Read(*ring, 0);
    ASSERT_GT(c.n, 0);
    EXPECT_NE(c.flags & L::kCopyLapped, 0u);
    EXPECT_EQ(c.head, kN);
    int64_t prev = -1;
    for (int32_t i = 0; i < c.n; ++i) {
        const int64_t idx = Validate(EntryAt(c, i));
        ASSERT_GE(idx, 0) << "torn";
        EXPECT_GE(uint64_t(idx), kN - kCapEntries) << "stale entry (older than the ring holds)";
        if (prev >= 0) EXPECT_EQ(idx, prev + 1);
        prev = idx;
    }
    EXPECT_EQ(uint64_t(prev), kN - 1) << "the copy must end at the newest entry";
    EXPECT_EQ(c.next, kN);

    Copy again = Read(*ring, c.next);
    EXPECT_EQ(again.n, 0);
    EXPECT_EQ(again.flags & L::kCopyLapped, 0u);

    Copy ahead = Read(*ring, kN + 100);
    EXPECT_NE(ahead.flags & L::kCopyLapped, 0u);
    EXPECT_EQ(ahead.n, 0);
}

/**
 * TA1 (what tested): ordinary in-order reading with a reader that keeps up: publishes 300 entries, reads in 64-entry copies
 *   from seq 0 and asserts it receives indices 0..299 exactly once, in order, with no lap flag and next-seq tracking.
 * TA2 (user-observable): when the screen keeps pace, every slice of the music is drawn once, none repeated, none skipped.
 * TA3 (semantics): copySince(seq) returns the entries since seq.
 */
TEST(LuminousSeqlock, KeepingUp_DeliversEveryEntryExactlyOnceInOrder) {
    auto ring = NewRing();
    Read(*ring, 0);   // the arming copy (copies nothing)
    uint32_t w[L::kEntryWords];
    for (uint64_t i = 0; i < 300; ++i) { MakeWords(i, w); ring->Publish(w); }
    uint64_t seq = 0; int64_t expect = 0;
    while (true) {
        Copy c = Read(*ring, seq);
        EXPECT_EQ(c.flags & L::kCopyLapped, 0u);
        if (c.n == 0) break;
        for (int32_t i = 0; i < c.n; ++i) EXPECT_EQ(Validate(EntryAt(c, i)), expect++);
        seq = c.next;
    }
    EXPECT_EQ(expect, 300);
}
