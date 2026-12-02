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

// The EXACT REFERENCE and the shared cell/input tables of the parametric-EQ measurement.
//
// Header-only and free of every production SYMBOL but the dd_math.h arithmetic kit, so that the SAME bytes are compiled into (a) equal_depth_tests.cpp and (b) the one-shot
// freezer (equal_depth_freezer.cpp), which links the original float32 eq_processor.cpp from a `git archive` snapshot. The reference
// therefore cannot drift between the frozen float32 reading and the live double reading without the fixture's refRms cross-check noticing.
//
// WHAT IS HERE
//   * (the double-double kit -- TwoSum / Dekker TwoProd, dd exp, sincos on a versine, sqrt, division -- is production code in dd_math.h, used here via using-declarations);
//   * the Audio EQ Cookbook design in dd, mirroring eq_processor.cpp compute_coefficients() step for step (same clamps of f0 and Q);
//   * the DF-II-T recursion in dd, with the unit's pre-gain (auto-attenuation by the largest positive enabled band gain) applied first;
//   * the 10 cells (7 base cells + 3 per-type guard cells) and the 3 inputs, generated deterministically (the sine through the dd sincos, never libm).
//
// The reference is DEFINED by the float32 band parameters (frequency, gain, Q) the unit receives, widened exactly; no rounding of the
// design is part of it. The unit's coefficients carry their own rounding (float32 in the original unit, float64 in the current one): that rounding IS
// the error being measured.
#pragma once

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <vector>

#include "../dd_math.h"  // resolved from this header's own directory, so the freezer (whose -I points at a snapshot) finds it too

#if defined(__clang__)
#pragma clang fp contract(off)
#endif

namespace equal_depth {

// ------------------------------------------------------------------------------------------------------------------------------
// double-double: the kit lives in production (dd_math.h); the names are brought in so every use below is unchanged.
// ------------------------------------------------------------------------------------------------------------------------------
using voxmachina::dd_math::DD;
using voxmachina::dd_math::quickTwoSum;
using voxmachina::dd_math::twoSum;
using voxmachina::dd_math::dekkerSplit;
using voxmachina::dd_math::twoProd;
using voxmachina::dd_math::ddOf;
using voxmachina::dd_math::ddNeg;
using voxmachina::dd_math::ddAdd;
using voxmachina::dd_math::ddSub;
using voxmachina::dd_math::ddMul;
using voxmachina::dd_math::ddMulD;
using voxmachina::dd_math::ddScale;
using voxmachina::dd_math::ddDiv;
using voxmachina::dd_math::ddSqrt;
using voxmachina::dd_math::kPi;
using voxmachina::dd_math::kLn2;
using voxmachina::dd_math::kLn10;
using voxmachina::dd_math::ddExp;
using voxmachina::dd_math::ddSinVers;

// ------------------------------------------------------------------------------------------------------------------------------
// The cells
// ------------------------------------------------------------------------------------------------------------------------------
// Filter type ordinals mirror eq_processor.h (EqFilterType); this header deliberately includes no production header.
constexpr int kPeak = 0;
constexpr int kLowShelf = 1;
constexpr int kHighShelf = 2;
constexpr int kHighPass = 3;
constexpr int kLowPass = 4;

constexpr int kMaxBands = 31;
constexpr int kFrames = 8192;     // frames per input
constexpr int kChannels = 2;
constexpr int kCellCount = 10;
constexpr int kInputCount = 3;

struct Band {
    float freq;
    float gainDb;
    float q;
    int type;
};

struct Cell {
    const char* name;
    int sampleRate;
    int bandCount;
    Band bands[kMaxBands];
};

constexpr float kQButterworth = 0.70710677f;  // float32 nearest 1/sqrt 2: shelves and the high-pass

inline const std::vector<Cell>& cells() {
    static const std::vector<Cell> table = [] {
        std::vector<Cell> t;
        auto single = [&t](const char* name, int fs, float f, float g, float q, int type) {
            Cell c{};
            c.name = name;
            c.sampleRate = fs;
            c.bandCount = 1;
            c.bands[0] = {f, g, q, type};
            t.push_back(c);
        };
        single("peak20Hz_Q20_+20dB_768k", 768000, 20.0f, 20.0f, 20.0f, kPeak);
        single("peak20Hz_Q20_-20dB_768k", 768000, 20.0f, -20.0f, 20.0f, kPeak);
        single("lowshelf30Hz_+12dB_384k", 384000, 30.0f, 12.0f, kQButterworth, kLowShelf);
        single("lowshelf30Hz_-12dB_384k", 384000, 30.0f, -12.0f, kQButterworth, kLowShelf);
        single("highpass20Hz_768k", 768000, 20.0f, 0.0f, kQButterworth, kHighPass);
        single("control_peak1kHz_Q4_+6dB_44k1", 44100, 1000.0f, 6.0f, 4.0f, kPeak);

        // The 31-band cascade at 192 kHz: the ISO third-octave centres 20 Hz .. 20 kHz (all exactly representable in float32);
        // band 0 a low shelf, band 30 a high shelf (Q 1/sqrt 2), the 29 between peaks of Q 4.318 (about one third octave);
        // gain of band i = ((7 i) mod 13) - 6 dB, a deterministic spread over -6 .. +6 dB (largest +6 dB: the pre-gain attenuates 6 dB).
        static const float centres[kMaxBands] = {
            20.0f,   25.0f,   31.5f,   40.0f,   50.0f,   63.0f,   80.0f,   100.0f,  125.0f,  160.0f,  200.0f,
            250.0f,  315.0f,  400.0f,  500.0f,  630.0f,  800.0f,  1000.0f, 1250.0f, 1600.0f, 2000.0f, 2500.0f,
            3150.0f, 4000.0f, 5000.0f, 6300.0f, 8000.0f, 10000.0f, 12500.0f, 16000.0f, 20000.0f};
        Cell c{};
        c.name = "cascade31_192k";
        c.sampleRate = 192000;
        c.bandCount = kMaxBands;
        for (int i = 0; i < kMaxBands; ++i) {
            const float g = static_cast<float>(((7 * i) % 13) - 6);
            if (i == 0) c.bands[i] = {centres[i], g, kQButterworth, kLowShelf};
            else if (i == kMaxBands - 1) c.bands[i] = {centres[i], g, kQButterworth, kHighShelf};
            else c.bands[i] = {centres[i], g, 4.318f, kPeak};
        }
        t.push_back(c);

        // The guard cells, APPENDED so the first seven cells keep their indices. 44.1 kHz is not commensurate with the test sine,
        // so its phase does not lock. They guard the per-type kernel spellings: K3 (high-pass), K2 (low-pass), Q2 (peak, b1 == a1).
        single("guard_highpass200Hz_Q0.7071_44k1", 44100, 200.0f, 0.0f, 0.7071f, kHighPass);
        single("guard_lowpass17640Hz_Q0.5_44k1", 44100, 17640.0f, 0.0f, 0.5f, kLowPass);
        single("guard_peak17640Hz_Q0.5_-20dB_44k1", 44100, 17640.0f, -20.0f, 0.5f, kPeak);
        return t;
    }();
    return table;
}

inline const char* inputName(int input) {
    static const char* const names[kInputCount] = {"sine", "noise", "impulse"};
    return names[input];
}

// ------------------------------------------------------------------------------------------------------------------------------
// The inputs: interleaved stereo float32, L and R DIFFERENT, full-scale safe.
//   sine    L: 0.5 sin(2 pi 1000 n / fs)             R: 0.4 sin(2 pi 1237 n / fs + 0.7)
//   noise   seeded xorshift64*, uniform, RMS 0.1 (-20 dBFS), L and R from different seeds
//   impulse L: +0.5 at frame 0                       R: -0.25 at frame 5
// The sine goes through the dd sincos on an EXACT integer phase (f n mod fs), never libm, so the input bytes are platform-independent.
// ------------------------------------------------------------------------------------------------------------------------------
inline double sineAt(int fs, int hz, int n, double amp, double phaseRad) {
    const long long m = (static_cast<long long>(hz) * n) % fs;
    DD ang = ddDiv(ddMulD(ddMulD(kPi, 2.0), static_cast<double>(m)), ddOf(static_cast<double>(fs)));
    if (phaseRad != 0.0) ang = ddAdd(ang, ddOf(phaseRad));
    DD s, v;
    ddSinVers(ang, &s, &v);
    return amp * s.hi;
}

struct XorShift {
    uint64_t s;
    uint64_t next() {
        s ^= s >> 12;
        s ^= s << 25;
        s ^= s >> 27;
        return s * 0x2545F4914F6CDD1DULL;
    }
    double uniform() { return static_cast<double>(next() >> 11) * (1.0 / 4503599627370496.0) - 1.0; }  // [-1, 1), 52 bits of 53 used
};

inline std::vector<float> makeInput(int input, int sampleRate) {
    std::vector<float> x(static_cast<size_t>(kFrames) * kChannels, 0.0f);
    if (input == 0) {
        for (int n = 0; n < kFrames; ++n) {
            x[2 * n] = static_cast<float>(sineAt(sampleRate, 1000, n, 0.5, 0.0));
            x[2 * n + 1] = static_cast<float>(sineAt(sampleRate, 1237, n, 0.4, 0.7));
        }
    } else if (input == 1) {
        XorShift l{0x9E3779B97F4A7C15ULL};
        XorShift r{0xD1B54A32D192ED03ULL};
        const double a = 0.1 * std::sqrt(3.0);  // uniform [-a, a) has RMS a / sqrt 3 = 0.1
        for (int n = 0; n < kFrames; ++n) {
            x[2 * n] = static_cast<float>(a * l.uniform());
            x[2 * n + 1] = static_cast<float>(a * r.uniform());
        }
    } else {
        x[0] = 0.5f;
        x[2 * 5 + 1] = -0.25f;
    }
    return x;
}

// ------------------------------------------------------------------------------------------------------------------------------
// The ensemble: kRealizations deterministic realizations of each input kind. Realization 0 IS the
// single-realization input above, bit for bit.
//   sine     L phase = r * 0.39269908169872414 rad (a sixteenth of a half turn), R phase = 0.7 + 0.6 r rad; frequencies unchanged
//   noise    xorshift64* seeds XOR-ed with r * 0xD6E8FEB86659FD93 (distinct, non-zero states), same RMS 0.1
//   impulse  L: +0.5 (1 - r/32) at frame 3 r; R: -0.25 (1 - r/32) at frame 3 r + 5
// ------------------------------------------------------------------------------------------------------------------------------
constexpr int kRealizations = 16;

inline std::vector<float> makeInputRealization(int input, int sampleRate, int r) {
    if (r == 0) return makeInput(input, sampleRate);
    std::vector<float> x(static_cast<size_t>(kFrames) * kChannels, 0.0f);
    if (input == 0) {
        for (int n = 0; n < kFrames; ++n) {
            x[2 * n] = static_cast<float>(sineAt(sampleRate, 1000, n, 0.5, 0.39269908169872414 * r));
            x[2 * n + 1] = static_cast<float>(sineAt(sampleRate, 1237, n, 0.4, 0.7 + 0.6 * r));
        }
    } else if (input == 1) {
        const uint64_t mix = static_cast<uint64_t>(r) * 0xD6E8FEB86659FD93ULL;
        XorShift l{0x9E3779B97F4A7C15ULL ^ mix};
        XorShift rr{0xD1B54A32D192ED03ULL ^ mix};
        const double a = 0.1 * std::sqrt(3.0);
        for (int n = 0; n < kFrames; ++n) {
            x[2 * n] = static_cast<float>(a * l.uniform());
            x[2 * n + 1] = static_cast<float>(a * rr.uniform());
        }
    } else {
        const double amp = 1.0 - r / 32.0;
        x[static_cast<size_t>(2 * 3 * r)] = static_cast<float>(0.5 * amp);
        x[static_cast<size_t>(2 * (3 * r + 5) + 1)] = static_cast<float>(-0.25 * amp);
    }
    return x;
}

// ------------------------------------------------------------------------------------------------------------------------------
// The exact reference
// ------------------------------------------------------------------------------------------------------------------------------
struct DDCoeffs {
    DD b0, b1, b2, a1, a2;
};

/** compute_coefficients() of eq_processor.cpp in double-double: same unity shortcut, same f0 / Q clamps, same formulas. */
inline DDCoeffs designDD(const Band& band, int sampleRate) {
    const DDCoeffs unity = {ddOf(1.0), ddOf(0.0), ddOf(0.0), ddOf(0.0), ddOf(0.0)};
    if (band.gainDb == 0.0f && band.type == kPeak) return unity;

    const double fs = sampleRate;
    const double f0 = std::max(1.0, std::min(static_cast<double>(band.freq), fs / 2.0 - 1.0));
    const double g = band.gainDb;
    const double qv = std::max(0.01, static_cast<double>(band.q));

    const DD w0 = ddDiv(ddMulD(ddMulD(kPi, 2.0), f0), ddOf(fs));
    DD sin_w0, vers;
    ddSinVers(w0, &sin_w0, &vers);
    const DD one = ddOf(1.0);
    const DD cos_w0 = ddSub(one, vers);
    const DD alpha = ddDiv(sin_w0, ddOf(2.0 * qv));
    const DD A = ddExp(ddDiv(ddMulD(kLn10, g), ddOf(40.0)));

    DD b0, b1, b2, a0, a1, a2;
    switch (band.type) {
        case kPeak: {
            const DD aA = ddMul(alpha, A);
            const DD aOverA = ddDiv(alpha, A);
            b0 = ddAdd(one, aA);
            b1 = ddMulD(cos_w0, -2.0);
            b2 = ddSub(one, aA);
            a0 = ddAdd(one, aOverA);
            a1 = b1;
            a2 = ddSub(one, aOverA);
            break;
        }
        case kLowShelf:
        case kHighShelf: {
            const DD sqrtA = ddSqrt(A);
            const DD tsa = ddMul(ddMulD(sqrtA, 2.0), alpha);
            const DD Ap1 = ddAdd(A, one), Am1 = ddSub(A, one);
            const DD Am1c = ddMul(Am1, cos_w0), Ap1c = ddMul(Ap1, cos_w0);
            if (band.type == kLowShelf) {
                b0 = ddMul(A, ddAdd(ddSub(Ap1, Am1c), tsa));
                b1 = ddMul(ddMulD(A, 2.0), ddSub(Am1, Ap1c));
                b2 = ddMul(A, ddSub(ddSub(Ap1, Am1c), tsa));
                a0 = ddAdd(ddAdd(Ap1, Am1c), tsa);
                a1 = ddMulD(ddAdd(Am1, Ap1c), -2.0);
                a2 = ddSub(ddAdd(Ap1, Am1c), tsa);
            } else {
                b0 = ddMul(A, ddAdd(ddAdd(Ap1, Am1c), tsa));
                b1 = ddMul(ddMulD(A, -2.0), ddAdd(Am1, Ap1c));
                b2 = ddMul(A, ddSub(ddAdd(Ap1, Am1c), tsa));
                a0 = ddAdd(ddSub(Ap1, Am1c), tsa);
                a1 = ddMulD(ddSub(Am1, Ap1c), 2.0);
                a2 = ddSub(ddSub(Ap1, Am1c), tsa);
            }
            break;
        }
        case kHighPass: {
            const DD opc = ddAdd(one, cos_w0);
            b0 = ddScale(opc, 0.5);
            b1 = ddNeg(opc);
            b2 = b0;
            a0 = ddAdd(one, alpha);
            a1 = ddMulD(cos_w0, -2.0);
            a2 = ddSub(one, alpha);
            break;
        }
        case kLowPass: {
            const DD omc = ddSub(one, cos_w0);
            b0 = ddScale(omc, 0.5);
            b1 = omc;
            b2 = b0;
            a0 = ddAdd(one, alpha);
            a1 = ddMulD(cos_w0, -2.0);
            a2 = ddSub(one, alpha);
            break;
        }
        default:
            return unity;
    }
    return {ddDiv(b0, a0), ddDiv(b1, a0), ddDiv(b2, a0), ddDiv(a1, a0), ddDiv(a2, a0)};
}

/** The pre-gain the unit derives: auto-attenuation by the largest positive ENABLED band gain (preamp = headroom = 0 in every cell). 10^(-peak/20) in dd. */
inline DD preGainDD(const Cell& cell) {
    float peak = 0.0f;
    for (int i = 0; i < cell.bandCount; ++i)
        if (cell.bands[i].gainDb > peak) peak = cell.bands[i].gainDb;
    if (peak <= 0.0f) return ddOf(1.0);
    return ddExp(ddDiv(ddMulD(kLn10, -static_cast<double>(peak)), ddOf(20.0)));
}

struct Reference {
    std::vector<double> hi;  // interleaved stereo, kFrames frames
    std::vector<double> lo;
};

/** Pre-gain, then every band in order, DF-II-T in dd, per channel, from zero state. `in` is interleaved stereo float32. */
inline Reference referenceRun(const Cell& cell, const std::vector<float>& in) {
    const int frames = static_cast<int>(in.size() / kChannels);
    Reference ref;
    ref.hi.assign(in.size(), 0.0);
    ref.lo.assign(in.size(), 0.0);
    std::vector<DDCoeffs> co;
    for (int i = 0; i < cell.bandCount; ++i) co.push_back(designDD(cell.bands[i], cell.sampleRate));
    const DD pre = preGainDD(cell);
    for (int ch = 0; ch < kChannels; ++ch) {
        std::vector<DD> w1(co.size(), ddOf(0.0)), w2(co.size(), ddOf(0.0));
        for (int n = 0; n < frames; ++n) {
            DD x = ddMulD(pre, static_cast<double>(in[static_cast<size_t>(n) * kChannels + ch]));
            for (size_t b = 0; b < co.size(); ++b) {
                const DD y = ddAdd(ddMul(co[b].b0, x), w1[b]);
                w1[b] = ddAdd(ddSub(ddMul(co[b].b1, x), ddMul(co[b].a1, y)), w2[b]);
                w2[b] = ddSub(ddMul(co[b].b2, x), ddMul(co[b].a2, y));
                x = y;
            }
            ref.hi[static_cast<size_t>(n) * kChannels + ch] = x.hi;
            ref.lo[static_cast<size_t>(n) * kChannels + ch] = x.lo;
        }
    }
    return ref;
}

// ------------------------------------------------------------------------------------------------------------------------------
// The metric: per channel, RMS and peak of (unit output - reference), in dB relative to the reference RMS. 0 error reads -400 dB.
// ------------------------------------------------------------------------------------------------------------------------------
struct Err {
    double refRms[2];
    double rmsDb[2];
    double peakDb[2];
};

inline double dbOf(double err, double refRms) {
    if (err <= 0.0) return -400.0;
    return std::max(-400.0, 20.0 * std::log10(err / refRms));
}

/** `out` is interleaved stereo (float or double): err_i = (out_i - ref.hi_i) - ref.lo_i, taken in double (out and ref.hi are within an ulp of each other). */
template <typename T>
Err measure(const T* out, const Reference& ref) {
    const size_t frames = ref.hi.size() / kChannels;
    Err e{};
    for (int ch = 0; ch < kChannels; ++ch) {
        double sr = 0.0, se = 0.0, pk = 0.0;
        for (size_t n = 0; n < frames; ++n) {
            const size_t i = n * kChannels + ch;
            const double d = (static_cast<double>(out[i]) - ref.hi[i]) - ref.lo[i];
            sr += ref.hi[i] * ref.hi[i];
            se += d * d;
            pk = std::max(pk, std::fabs(d));
        }
        e.refRms[ch] = std::sqrt(sr / static_cast<double>(frames));
        e.rmsDb[ch] = dbOf(std::sqrt(se / static_cast<double>(frames)), e.refRms[ch]);
        e.peakDb[ch] = dbOf(pk, e.refRms[ch]);
    }
    return e;
}

/** The float32 output WORD's own rounding: the reference rounded to float32 (the best any float32-output unit can do). */
inline Err roundingFloor(const Reference& ref) {
    std::vector<float> r(ref.hi.size());
    for (size_t i = 0; i < r.size(); ++i) r[i] = static_cast<float>(ref.hi[i]);
    return measure(r.data(), ref);
}

inline uint64_t fnv1a64(const void* data, size_t bytes, uint64_t h = 0xcbf29ce484222325ULL) {
    const unsigned char* p = static_cast<const unsigned char*>(data);
    for (size_t i = 0; i < bytes; ++i) {
        h ^= p[i];
        h *= 0x100000001b3ULL;
    }
    return h;
}

}  // namespace equal_depth
