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

// luminous_ring_adapter.h -- the seam between luminous_ring_tests.cpp and the production ring.
//
// The tests are written against THIS surface, in the vocabulary of the ring (slice, epoch, lease, owner token,
// seqlock reader), never against production names. Exactly one binding
// translation unit implements it: luminous_ring_binding.cpp binds the real ring. The binding does translation only
// (units, normalisation, naming); it holds no expectation. Every expected value lives in the tests, derived from the
// ring's contract and from arithmetic.
//
// Conventions fixed here, so the tests may state them once:
//   * Sample values in Pt are NORMALISED to [-1, 1) as code / 2^(n-1), n = the EFFECTIVE depth of the open's format
//     (16 for S16 and S16-in-wider, 24 for S24 in 24/32, float is taken as-is).
//   * Pt::stamp is the content stamp in the producer's OWN domain, in frames accepted since the open or the last epoch bump (the domain
//     restarts at an epoch; no test assumes continuity across one), of the FIRST frame
//     of the slice.
//   * Side RMS is the RMS of (L - R) / 2 (mono gives 0, anti-phase gives side == RMS).
//   * Time: virtual. The binding installs a test clock (Ring::SetClockForTest) and passes the same clock to every copy-out;
//     AdvanceMs() moves it. No test sleeps.
//   * ReadResult::pts holds EVERY entry the copy-out returned, including entries of epochs older than the current one: the
//     ring does not filter by epoch, the reader facade does (Kotlin LuminousRingReader, proved on the JVM). Tests that
//     need the reader's view apply the same documented rule with Current().
#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

namespace lt {

enum class Fmt {
    S16,              // int16 LE, depth 16
    S24_3LE,          // 3-byte LE, depth 24
    S24_IN_32_MSB,    // code << 8 in an int32 LE (+FS 0x7FFFFF00), depth 24
    S24_IN_32_LSB,    // sign-extended code in an int32 LE (+FS 0x007FFFFF), depth 24
    S16_IN_S24_3LE,   // code << 8 in 3 bytes LE (MSB-justified), depth 16
    S16_IN_32,        // code << 16 in an int32 LE (MSB-justified), depth 16
    F32,              // IEEE float32 LE
};

struct Pt {
    uint32_t epoch = 0;
    int64_t stamp = 0;
    double mn[2] = {0, 0};
    double mx[2] = {0, 0};
    double rms[2] = {0, 0};
    double side = 0;
    double zcr = 0;
    double sumSq[2] = {0, 0};   // sum of x^2 per channel over the point's frames (additive)
    double sumSqSide = 0;       // sum of ((L-R)/2)^2
    uint32_t span = 0;          // frames the point covers (the RMS denominator)
    bool fs[2] = {false, false};   // a code at full scale (either polarity) seen in the slice, per channel
};

struct ReadResult {
    std::vector<Pt> pts;           // every entry copied, oldest first (see the epoch note above)
    bool lost = false;             // the copy reported a lap: entries between the reader's cursor and the first returned were lost
    bool epochChanged = false;     // the ring's epoch differs from the epoch of this reader's previous Read
    uint32_t epoch = 0;            // the ring's CURRENT epoch (the copy-out header's)
};

// A fresh world for one test: no owner, a quiet ring as far as the readers constructed after it are concerned.
void ResetWorld();
// Advances the virtual clock the lease is judged against.
void AdvanceMs(int64_t ms);

// The slice's span in seconds (a fixed time span at every rate).
double SliceSeconds();
// True while the producer side is armed (lease live).
bool Armed();

class Producer {
public:
    Producer();
    ~Producer();
    // Takes the owner token and bumps the epoch (transport open). A producer that opens while another holds the token
    // DISPLACES it (lifecycle order is not trusted: a late close of the old session must not kill the new one); the displaced
    // producer's taps become no-ops. Returns false only for an invalid format.
    bool Open(int sampleRate, int channels, Fmt fmt);
    // Releases the owner token if this producer still holds it (idempotent; a no-op for a displaced producer).
    void Close();
    // Hands `frames` interleaved frames to the tap. A producer that does not hold the token writes nothing.
    void Feed(const void* bytes, size_t frames);
    // The epoch bump of a discard site (reservoir flush, drain swap, sink swap, track recreate, restart-seek). The adapter
    // restarts this producer's frame cursor at 0 after the bump, as a re-opened stream's would.
    void BumpEpoch();
    // True while this producer is the ring's owner.
    bool Holds() const;
private:
    void* impl_;
};

class Reader {
public:
    Reader();
    ~Reader();
    // One per-frame copy-out. Renews the lease. Starts at the ring's head as of construction.
    ReadResult Read();
private:
    void* impl_;
};

}  // namespace lt
