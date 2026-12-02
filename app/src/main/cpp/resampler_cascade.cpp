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
 * The cascade resampler, all four modes. See resampler_cascade.h for the contract.
 *
 * Layout of this file:
 *   1. the design constants (resampler_design_constants.generated.h is their one source) and the mode policy
 *   2. the closed-form PLACEMENT RULE (buildStages) -- a line-for-line mirror of tools/resampler_filter_design.py plan()
 *   3. INSPECT: engine, delay, table bytes, build transient of a stage (closed form, no allocation); sizing and describe()
 *   4. DESIGN: coefficient synthesis (Kaiser-windowed sinc, Kaiser halfband), the minimum-phase policy, StageDesign
 *   5. the stage engines, which consume a StageDesign: DftStage (overlap-save on resampler_fft, L = 1, 2, 2^k), PolyStage (the
 *      generic rational direct polyphase, the DSD oversampler's shape; also the DENSE halfband of the minimum-phase modes),
 *      HalfbandStage (the symmetric fast path of the linear modes)
 *   6. the wrapper (Resampler): slicing, queued output, maxOutputFrames, flush, reset
 */

#include "resampler_cascade.h"

#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <new>
#include <numeric>
#include <type_traits>

#include <android/log.h>

#include "resampler_declared_figures.generated.h"
#include "resampler_design_constants.generated.h"
#include "resampler_fft.h"
#include "resampler_minphase.h"
#include "resampler_trig.h"

#if defined(__FAST_MATH__)
#error "resampler_cascade.cpp is byte-pinned (F-RS-I): build with -ffp-contract=off -fno-fast-math, never -ffast-math"
#endif
#if defined(__clang__)
#pragma clang fp contract(off)
#endif


#define LOG_TAG "ResamplerCascade"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace voxmachina::resampler_cascade {

namespace {

// Two-lane double vectors (GCC/clang vector extension: float64x2 NEON on arm64, SSE2 on the host). Every operation is
// elementwise, so a vector loop and its scalar spelling are bit-identical under -ffp-contract=off.
typedef double v2d __attribute__((vector_size(16)));
// Never contracted; host == device == scalar == vector. The means: fused multiply-adds are spelled -- vfma is std::fma lane by lane (a * b + c, one
// rounding), so a kernel written with std::fma in the scalar build and vfma in the vector build keeps the two bit-identical.
inline v2d vfma(v2d a, v2d b, v2d c) {
#if defined(__clang__)
    return __builtin_elementwise_fma(a, b, c);
#else
    return v2d{std::fma(a[0], b[0], c[0]), std::fma(a[1], b[1], c[1])};
#endif
}
// The complex product (ar + i ai)(br + i bi), each part one fused multiply-add on the rounded first product:
// re = fma(-ai, bi, ar br), im = fma(ai, br, ar bi). ONE spelling for the vector lanes and the scalar bins.
inline double cmulRe(double ar, double ai, double br, double bi) { return std::fma(-ai, bi, ar * br); }
inline double cmulIm(double ar, double ai, double br, double bi) { return std::fma(ai, br, ar * bi); }
inline v2d cmulRe(v2d ar, v2d ai, v2d br, v2d bi) { return vfma(-ai, bi, ar * br); }
inline v2d cmulIm(v2d ar, v2d ai, v2d br, v2d bi) { return vfma(ai, br, ar * bi); }

inline v2d ld2(const double* p) {
    v2d v;
    std::memcpy(&v, p, sizeof v);
    return v;
}
inline void st2(double* p, v2d v) { std::memcpy(p, &v, sizeof v); }
inline v2d splat(double x) { return v2d{x, x}; }
#if defined(__clang__)
inline v2d rev2(v2d a) { return __builtin_shufflevector(a, a, 1, 0); }   // {a1, a0}
#else
typedef long long v2i __attribute__((vector_size(16)));
inline v2d rev2(v2d a) { return __builtin_shuffle(a, v2i{1, 0}); }
#endif

// ---------------------------------------------------------------------------------------------------------------------
// 1. Design constants: the generated header is their ONE source (the generator's plan() and this file's buildStages() are the
//    two spellings of one rule, row-pinned by ResamplerPlanRows); nothing below restates a figure.
// ---------------------------------------------------------------------------------------------------------------------
namespace rd = voxmachina::resampler_design;

constexpr double kPi = 3.14159265358979323846;
/** Stopband attenuation of the dft stages (dB): A = 250. A is the Kaiser INPUT, not a measured
 *  figure (Kaiser's length rule is optimistic at this beta): at A = 250 (MATHEMATICAL, MINIMUM_PHASE, BRICKWALL) the built dft stopband
 *  measured 232-235 dB over S. APODIZING designs its dft stages to the block-bounded attenuation (dftLengthAndAtten: up to
 *  kDftAttenCapApodizing, never above what their power-of-two block admits), and the built figure there is not restated. */
constexpr double kDesignAttenDb = rd::kDesignAttenDb;
constexpr double kKaiserBetaSlope = rd::kKaiserBetaSlope;
constexpr double kKaiserBetaOffset = rd::kKaiserBetaOffset;
constexpr double kKaiserLenOffset = rd::kKaiserLenOffset;
constexpr double kKaiserLenSlope = rd::kKaiserLenSlope;
/** The polyphase prototype's OWN design attenuation and beta (the poly alone is raised above A). */
constexpr double kPolyAttenDb = rd::kPolyAttenDb;
constexpr double kPolyBeta = kKaiserBetaSlope * (kPolyAttenDb - kKaiserBetaOffset);
/** Halfbands are designed to Ah = A + this margin (generated: -10, so Ah = 240; see the generator's HALFBAND_MARGIN_DB).
 *  Kaiser's rule is optimistic for a windowed halfband: the built stage measured
 *  Ah - 12.4 ... Ah - 2.2 dB over S at Ah = 220 (not re-measured at 240). */
constexpr double kHalfbandMarginDb = rd::kHalfbandMarginDb;
constexpr double kHalfbandAttenDb = kDesignAttenDb + kHalfbandMarginDb;
constexpr double kHalfbandBeta = kKaiserBetaSlope * (kHalfbandAttenDb - kKaiserBetaOffset);
/** The dft block rule: block = factor x the next power of two >= taps, at least the minimum (derived in the generator). */
constexpr int kDftBlockFactor = rd::kDftBlockFactor;
constexpr int kDftBlockMin = rd::kDftBlockMin;
/** The polyphase's input rate is at least this multiple of min(src, tgt). */
constexpr int kPolyMinRateRatio = rd::kPolyMinRateRatio;
/** The poly's stopband placement: its first image may fall this fraction of the way into the dft stage's transition band
 *  [edge nl, nl] (provisional; see the generator). */
constexpr double kPolyImageIntoTransition = rd::kPolyImageIntoTransition;
/** The poly is flat to min(the mode's dft edge, kAudioEdge) x nl: the audio band is the flatness claim, and a Kaiser prototype at
 *  kPolyAttenDb needs no passband allowance. */
constexpr double kAudioEdge = rd::kAudioEdge;
/** In APODIZING the dft stages are designed to the deepest attenuation up to this that their power-of-two block admits. */
constexpr double kDftAttenCapApodizing = rd::kDftAttenCapApodizing;
/** A halfband is used only where nl / (its low rate) <= this (derived in the generator). */
constexpr double kHalfbandMaxRho = rd::kHalfbandMaxRho;
/** kDftUpN: an up pair of at least this many octaves runs ONE post-dft x2^k stage in place of its halfbands. */
constexpr int kDftUpNMinOctaves = rd::kDftUpNMinOctaves;
constexpr double kDftUpNPassEdge = rd::kDftUpNPassEdge;
/** The input-side FFT of an overlap-save stage is at least resampler_fft's smallest transform (the production constraint). */
constexpr int kDftInputFftMin = rd::kDftInputFftMin;
static_assert(kDftInputFftMin == resampler_fft::kMinSize, "the generated input-FFT minimum is resampler_fft::kMinSize");

/** The mode's DESIGN POLICY: the dft stage's passband edge (the poly and the post stage follow it) and the phase of every stage. */
struct Policy {
    double passEdge;
    bool minPhase;
    bool blockBounded;   ///< the dft stages' attenuation is block-bounded (dftLengthAndAtten)
};

bool policyFor(int mode, Policy* p) {
    switch (mode) {
        case kModeMathematical: *p = Policy{rd::kDftPassEdgeMathematical, false, false}; return true;
        case kModeMinimumPhase: *p = Policy{rd::kDftPassEdgeMinimumPhase, true, false}; return true;
        case kModeApodizing: *p = Policy{rd::kDftPassEdgeApodizing, true, true}; return true;
        case kModeBrickwall: *p = Policy{rd::kDftPassEdgeBrickwall, false, false}; return true;
        default: return false;
    }
}

/** Output ring: one burst (a whole FFT block's worth of final frames) plus a SLACK of queued, not yet drained output. The slack is
 *  per pair (ringSlackFrames): at least this many frames, and at least the production caller's room for one 1024-frame call plus the
 *  last FFT stage's block (see ringSlackFrames). */
constexpr size_t kRingSlackFrames = 16384;
/** The input-call length the slack is sized for (the production shape: the Kotlin seat feeds 1024-frame calls) and the room margin
 *  the caller adds to ceil(call x ratio). */
constexpr uint64_t kSlackCallFrames = 1024;
constexpr uint64_t kSlackCallRoomMargin = 64;
constexpr uint64_t kFixedOverheadBytes = 4096;
constexpr double kHuge = 4.0e18;   // saturating sentinel for figures of a pair far beyond the ceiling

/** The poly's edge as a fraction of nl for the dft stage's passband edge `passEdge` (mirrors the generator's poly_edge()). */
double polyEdgeFor(double passEdge) { return passEdge + kPolyImageIntoTransition * (1.0 - passEdge); }

bool isDft(StageKind k) { return k == StageKind::kDftLowpass || k == StageKind::kDftUp2 || k == StageKind::kDftUpN; }
bool isHalfband(StageKind k) { return k == StageKind::kHalfbandUp || k == StageKind::kHalfbandDown; }

// ---------------------------------------------------------------------------------------------------------------------
// 2. The placement rule
// ---------------------------------------------------------------------------------------------------------------------
double kaiserLengthD(double transitionRad, double attenDb) {
    return std::ceil((attenDb - kKaiserLenOffset) / (kKaiserLenSlope * transitionRad)) + 1.0;
}

int64_t pow2Ceil(int64_t n) {
    int64_t p = 1;
    while (p < n) p <<= 1;
    return p;
}

/** The dft stage's odd FIR length and design attenuation for a transition `width` (rad/sample). Not blockBounded: Kaiser at kDesignAttenDb.
 *  blockBounded (APODIZING; the block-bounded attenuation): the stage's block is max(blockMin, kDftBlockFactor x pow2Ceil(taps)), blockMin
 *  being the stage's OWN block floor (kDftBlockMin for the lowpass / up2 stages, kDftInputFftMin x nn for kDftUpN). B = the room that block
 *  leaves the FIR = max(pow2Ceil(N(A)), blockMin / kDftBlockFactor): the power of two kDesignAttenDb asks, or the floor's own room where the
 *  floor binds (the kDftUpN floor, 1024 nn, leaves room for 256 nn taps, far above N(A)). The stage is designed to
 *  kDftAttenCapApodizing if Kaiser's odd length for it fits under B (N <= B - 1), else to the attenuation Kaiser's rule grants the length
 *  B - 1, A' = 8 + 2.285 w (B - 2); `capped` is set exactly when the BLOCK (this room) binds. N > B / 2 where the room is pow2Ceil(N(A)); the
 *  block is max(blockMin, kDftBlockFactor pow2Ceil(N)) = that of A at every stage (the generator asserts it), so no block moves. */
bool dftLengthAndAtten(double width, bool blockBounded, int64_t blockMin, int64_t* taps, double* atten, bool* capped) {
    auto oddLen = [width](double a, int64_t* n) {
        const double d = kaiserLengthD(width, a);
        if (!(d < 1.0e8)) return false;
        *n = static_cast<int64_t>(d);
        if ((*n & 1) == 0) ++*n;
        return true;
    };
    int64_t n0 = 0;
    if (!oddLen(kDesignAttenDb, &n0)) return false;
    *capped = false;
    if (!blockBounded) { *taps = n0; *atten = kDesignAttenDb; return true; }
    const int64_t b = std::max(pow2Ceil(n0), blockMin / kDftBlockFactor);
    int64_t n = 0;
    if (!oddLen(kDftAttenCapApodizing, &n)) return false;
    if (n <= b - 1) { *taps = n; *atten = kDftAttenCapApodizing; return true; }
    *capped = true;   // the block, not the cap, limits the attenuation
    *taps = b - 1;
    *atten = kKaiserLenOffset + kKaiserLenSlope * width * static_cast<double>(b - 2);
    return true;
}
double dftBetaOf(double attenDb) { return kKaiserBetaSlope * (attenDb - kKaiserBetaOffset); }

/** The sharp FFT overlap-save lowpass: passband passEdge x nl, stopband from nl, at the stage's output rate. */
bool dftStage(StageKind kind, int rateIn, double nl, double passEdge, bool blockBounded, StageInfo* out) {
    const int L = kind == StageKind::kDftUp2 ? 2 : 1;
    const int rateF = L * rateIn;
    const double width = 2.0 * kPi * (1.0 - passEdge) * nl / static_cast<double>(rateF);
    int64_t taps = 0;
    double atten = 0.0;
    bool capped = false;
    const int64_t blockMin = kDftBlockMin;
    if (!dftLengthAndAtten(width, blockBounded, blockMin, &taps, &atten, &capped)) return false;
    const int64_t block = std::max<int64_t>(blockMin, kDftBlockFactor * pow2Ceil(taps));
    if (block > std::numeric_limits<int>::max()) return false;
    StageInfo s;
    s.kind = kind;
    s.p = L;
    s.q = 1;
    s.rateIn = rateIn;
    s.rateOut = rateF;
    s.lp = 0;
    s.cut = (1.0 + passEdge) * nl / static_cast<double>(rateIn);
    s.beta = dftBetaOf(atten);
    s.attenDb = atten;
    s.capped = capped;
    s.stopEdge = nl / static_cast<double>(rateF);   // the stopband starts at nl, at the stage's output rate (cycles / sample)
    s.taps = static_cast<int>(taps);
    s.block = static_cast<int>(block);
    *out = s;
    return true;
}

/** kDftUpN: the post-dft x nn interpolator (nn = 2^k) at rateIn -> nn rateIn = tgt. Flat to kDftUpNPassEdge x nl, stopband from
 *  rateIn - nl (the first image of the carried band), at A; the sinc argument is pi * cut * x / nn with cut = (pass + stop) /
 *  rateIn (= 1: the stage's input Nyquist is its -6 dB point). Its input-side FFT is at least kDftInputFftMin points. */
bool dftUpNStage(int rateIn, int nn, double nl, bool blockBounded, StageInfo* out) {
    const int64_t rateF64 = static_cast<int64_t>(rateIn) * nn;
    if (rateF64 > std::numeric_limits<int>::max()) return false;
    const int rateF = static_cast<int>(rateF64);
    const double fStop = static_cast<double>(rateIn) - nl;
    const double width = 2.0 * kPi * (fStop - kDftUpNPassEdge * nl) / static_cast<double>(rateF);
    int64_t taps = 0;
    double atten = 0.0;
    bool capped = false;
    const int64_t blockMin = static_cast<int64_t>(kDftInputFftMin) * nn;
    if (!dftLengthAndAtten(width, blockBounded, blockMin, &taps, &atten, &capped)) return false;
    const int64_t block = std::max<int64_t>(blockMin, kDftBlockFactor * pow2Ceil(taps));
    if (block > std::numeric_limits<int>::max()) return false;
    StageInfo s;
    s.kind = StageKind::kDftUpN;
    s.p = nn;
    s.q = 1;
    s.rateIn = rateIn;
    s.rateOut = rateF;
    s.lp = 0;
    s.cut = (kDftUpNPassEdge * nl + fStop) / static_cast<double>(rateIn);
    s.beta = dftBetaOf(atten);
    s.attenDb = atten;
    s.capped = capped;
    s.stopEdge = fStop / static_cast<double>(rateF);   // the stopband starts at rateIn - nl (the first image of the carried band)
    s.taps = static_cast<int>(taps);
    s.block = static_cast<int>(block);
    *out = s;
    return true;
}

/** The exact p/q polyphase at the oversampled rate. p == 1 is a PURE DECIMATOR (the dft stage carries the filter). */
bool polyStage(int64_t p, int64_t q, int rateIn, int rateOut, int low, double passEdge, StageInfo* out) {
    StageInfo s;
    s.kind = StageKind::kPoly;
    if (p > std::numeric_limits<int>::max() || q > std::numeric_limits<int>::max()) return false;
    s.p = static_cast<int>(p);
    s.q = static_cast<int>(q);
    s.rateIn = rateIn;
    s.rateOut = rateOut;
    if (p == 1) {
        s.lp = 1;
        s.cut = 0.0;
        s.beta = 0.0;
        s.taps = 1;
        s.block = 0;
        *out = s;
        return true;
    }
    const double nl = static_cast<double>(low) / 2.0;
    const double fs = static_cast<double>(rateIn) - polyEdgeFor(passEdge) * nl;   // the stopband edge (Hz)
    const double fp = std::min(passEdge, kAudioEdge) * nl;                        // the poly's flat edge: the audio band, or the mode's dft edge if lower
    const double wHz = fs - fp;                                                   // the design transition (Hz)
    const double centre = fs - wHz / 2.0;
    const double width = 2.0 * kPi * (wHz / static_cast<double>(rateIn)) / static_cast<double>(p);
    const double n = kaiserLengthD(width, kPolyAttenDb);
    if (!(n < 4.0e9)) return false;
    const double lp = std::ceil(n / static_cast<double>(p));
    if (!(lp * static_cast<double>(p) < 2.0e9)) return false;
    s.lp = static_cast<int>(lp);
    s.cut = 2.0 * centre / static_cast<double>(std::min(rateIn, rateOut));   // -6 dB at the design transition's centre
    s.stopEdge = fs / (static_cast<double>(p) * static_cast<double>(rateIn));  // the stopband starts at fs, at the prototype's rate p x rateIn
    s.beta = kPolyBeta;
    s.taps = static_cast<int>(lp * static_cast<double>(p));
    s.block = 0;
    *out = s;
    return true;
}

/** Kaiser halfband: odd offsets 1, 3, .., 2K+1, length 4K+3, centre tap 1; K from Kaiser's length at A + the margin. */
StageInfo halfbandStage(StageKind kind, int rateIn, double nl) {
    const int rateOut = kind == StageKind::kHalfbandUp ? rateIn * 2 : rateIn / 2;
    const int r = std::min(rateIn, rateOut);
    const double rho = nl / static_cast<double>(r);
    const double width = kPi * (1.0 - 2.0 * rho);
    const double nMinus1 = (kHalfbandAttenDb - kKaiserLenOffset) / (kKaiserLenSlope * width);
    const int k = static_cast<int>(std::ceil((nMinus1 - 2.0) / 4.0));
    const double hi = static_cast<double>(std::max(rateIn, rateOut));   // the prototype's rate
    StageInfo s;
    s.kind = kind;
    s.p = kind == StageKind::kHalfbandUp ? 2 : 1;
    s.q = kind == StageKind::kHalfbandUp ? 1 : 2;
    s.rateIn = rateIn;
    s.rateOut = rateOut;
    s.lp = k;
    s.cut = 2.0 * rho;
    s.stopEdge = (hi / 2.0 - nl) / hi;   // the stopband starts at (1 - rho) x the low rate = hi / 2 - nl
    s.beta = kHalfbandBeta;
    s.taps = 4 * k + 3;
    s.block = 0;
    return s;
}

/** The LINEAR-phase stage's own causal delay, in its input samples (the symmetric prototype's centre; what its engine trims). */
double linearDelayIn(const StageInfo& s) {
    switch (s.kind) {
        case StageKind::kDftLowpass:
        case StageKind::kDftUp2:
        case StageKind::kDftUpN:
            return static_cast<double>((s.taps - 1) / 2) / static_cast<double>(s.p);
        case StageKind::kPoly: {
            if (s.p == 1 && s.lp == 1) return 0.0;
            const int n = (s.taps & 1) ? s.taps : s.taps - 1;
            return static_cast<double>((n - 1) / 2) / static_cast<double>(s.p);
        }
        case StageKind::kHalfbandUp:
            return static_cast<double>(s.lp) + 0.5;
        case StageKind::kHalfbandDown:
            return 2.0 * static_cast<double>(s.lp) + 1.0;
    }
    return 0.0;
}

/**
 * The stage list of a pair (src != tgt). Up (tgt > src): kDftUp2 at src; then tgt / (2 src) is split as poly x 2^k, k the
 * largest k with tgt / 2^k integral and >= 2 min(src, tgt) (else 0); the poly 2 src -> tgt / 2^k (omitted at 1/1); then k
 * kHalfbandUp, or ONE kDftUpN of 2^k when k >= kDftUpNMinOctaves. Down: kHalfbandDown while rateIn / 2 >= 2 min(src, tgt) (and integral); then kDftLowpass if rateIn >= 2 min
 * else kDftUp2; then the poly to tgt (p == 1: the pure decimator). No stage boundary rate falls below min(src, tgt).
 * Returns false on an unrepresentable stage (a pair astronomically beyond the ceiling).
 */
bool buildStages(int src, int tgt, double passEdge, bool blockBounded, std::vector<StageInfo>* stages) {
    const int low = std::min(src, tgt);
    const double nl = static_cast<double>(low) / 2.0;
    StageInfo st;
    if (tgt > src) {
        if (!dftStage(StageKind::kDftUp2, src, nl, passEdge, blockBounded, &st)) return false;
        stages->push_back(st);
        const int R = 2 * src;
        int k = 0;
        while (k < 30 && (static_cast<int64_t>(tgt) % (int64_t{2} << k)) == 0 && static_cast<int64_t>(tgt) / (int64_t{2} << k) >= 2LL * low) ++k;
        const int rp = static_cast<int>(static_cast<int64_t>(tgt) >> k);
        if (rp != R) {
            const int64_t g = std::gcd(static_cast<int64_t>(rp), static_cast<int64_t>(R));
            if (!polyStage(rp / g, R / g, R, rp, low, passEdge, &st)) return false;
            stages->push_back(st);
        }
        if (k >= kDftUpNMinOctaves) {
            if (!dftUpNStage(rp, 1 << k, nl, blockBounded, &st)) return false;
            stages->push_back(st);
        } else {
            int rate = rp;
            for (int i = 0; i < k; ++i) {
                stages->push_back(halfbandStage(StageKind::kHalfbandUp, rate, nl));
                rate *= 2;
            }
        }
    } else {
        int R = src;
        while (R % 2 == 0 && R / 2 >= kPolyMinRateRatio * low) {
            stages->push_back(halfbandStage(StageKind::kHalfbandDown, R, nl));
            R /= 2;
        }
        if (R >= kPolyMinRateRatio * low) {
            if (!dftStage(StageKind::kDftLowpass, R, nl, passEdge, blockBounded, &st)) return false;
            stages->push_back(st);
        } else {
            if (!dftStage(StageKind::kDftUp2, R, nl, passEdge, blockBounded, &st)) return false;
            stages->push_back(st);
            R *= 2;
        }
        const int64_t g = std::gcd(static_cast<int64_t>(tgt), static_cast<int64_t>(R));
        if (!polyStage(tgt / g, R / g, R, tgt, low, passEdge, &st)) return false;
        stages->push_back(st);
    }
    for (const StageInfo& s : *stages) {
        if (std::min(s.rateIn, s.rateOut) < low) return false;   // the placement invariant; unreachable by the rule
        if (isHalfband(s.kind) && s.cut / 2.0 > kHalfbandMaxRho + 1e-12) return false;   // h12 class only; unreachable by the rule
    }
    return true;
}

// ---------------------------------------------------------------------------------------------------------------------
// 3. Inspect and sizing (closed form: no allocation)
// ---------------------------------------------------------------------------------------------------------------------
struct DftGeometry {
    int ni;   // input-side FFT size block / L
    int bo;   // valid outputs per block (a multiple of L)
    int bi;   // input samples consumed per block
};

DftGeometry dftGeometry(const StageInfo& s) {
    DftGeometry g;
    g.ni = s.block / s.p;
    g.bo = ((s.block - s.taps + 1) / s.p) * s.p;
    g.bi = g.bo / s.p;
    return g;
}

bool dftGeometryValid(const StageInfo& s) {
    if (!resampler_fft::RealFft::validSize(s.block) || !resampler_fft::RealFft::validSize(s.block / s.p)) return false;
    const DftGeometry g = dftGeometry(s);
    return g.bo >= s.p && g.bi >= 1 && s.taps < s.block;
}

bool isPureDecimator(const StageInfo& s) { return s.kind == StageKind::kPoly && s.p == 1 && s.lp == 1; }

/** The minimum-phase floor's design inputs, facts of the pair and mode
 *  (the generator's plan() is the twin, operation for operation, pinned by ResamplerPlanRows). aliasWidth = 2 fa / Rp (fa = kAudioEdge x nl, Rp the prototype's rate:
 *  p x rateIn for a poly, the higher of the stage's two rates otherwise; 0 for a pure decimator). outNoise = sqrt(sum_k u^2 m_k min(1, 2 fa / R_k)): the Engine's own
 *  double-precision arithmetic noise in the audio band at the cascade output, a LOWER bound (aliased out-of-band noise is not counted), relative to full scale; m_k is the
 *  stage's accumulations per output (poly lp, halfband lp + 1, dft 2 log2 block: a forward and an inverse transform). Libm-free: multiplies, divides, one sqrt. */
void assignFloorInputs(int src, int tgt, std::vector<StageInfo>* stages) {
    const double nl = static_cast<double>(std::min(src, tgt)) / 2.0;
    const double fa = rd::kAudioEdge * static_cast<double>(std::min(src, tgt)) / 2.0;
    double l2 = 0.0;
    for (StageInfo& s : *stages) {
        const double rp = s.kind == StageKind::kPoly ? static_cast<double>(s.p) * static_cast<double>(s.rateIn) : static_cast<double>(std::max(s.rateIn, s.rateOut));
        s.aliasWidth = isPureDecimator(s) ? 0.0 : 2.0 * rd::kAudioEdge * nl / rp;
        double m;
        if (isDft(s.kind)) {
            int lg = 0;
            for (int b = s.block; b > 1; b >>= 1) ++lg;
            m = 2.0 * static_cast<double>(lg);
        } else if (s.kind == StageKind::kPoly) {
            m = static_cast<double>(s.lp);
        } else {
            m = static_cast<double>(s.lp) + 1.0;
        }
        l2 += rd::kRoundoffUnitSquared * m * std::min(1.0, 2.0 * fa / static_cast<double>(s.rateOut));
    }
    const double out = std::sqrt(l2);
    for (StageInfo& s : *stages) s.outNoise = out;
}

/** Per-channel state of each engine, declared HERE (the engines use them as their Chan) so that INSPECT can size the std::vector<Chan>
 *  array each engine allocates at create (channels x sizeof): heap the per-channel vectors' capacities do not include. */
struct PolyChan {
    std::vector<double> hist;
    int r = 0;
    int toDrop = 0;
};
struct HalfbandChan {
    std::vector<double> hist;       // Up: the last 2K+1 inputs, then the new ones
    std::vector<double> eb, ob;     // Down: even / odd planes: K+1 / 2K+1 retained samples, then the new ones
    std::vector<double> mir;        // the mirrored plane: Up's hist / Down's odd plane in REVERSE order, newest first
    bool first = true;
    uint64_t consumed = 0;
    int toDrop = 0;
};
struct DftChan {
    std::vector<double> in;   // the sliding window: [old Ni - Bi | newest Bi]
    int count = 0;
    int toDrop = 0;
};

/** Taps per phase as stored: lp rounded up to a multiple of 4 with zero taps at the OLDEST end, so the four accumulators
 *  cover every row with no scalar remainder (a zero tap adds an exact zero). */
int paddedLp(int lp) { return (lp + 3) & ~3; }

/** The engine that runs the stage under the mode's phase: halfbands are symmetric in linear phase and DENSE polyphase in minimum
 *  phase; a pure-decimator poly has no filter; the dft kinds are overlap-save. Mirrors the generator's engine_of(). */
EngineKind engineOf(const StageInfo& s, bool minPhase) {
    if (isDft(s.kind)) return EngineKind::kOverlapSave;
    if (s.kind == StageKind::kPoly) return isPureDecimator(s) ? EngineKind::kPureDecimator : EngineKind::kDensePolyphase;
    return minPhase ? EngineKind::kDensePolyphase : EngineKind::kSymmetricHalfband;
}

/** Length of the stage's design prototype (the taps vector the design hands its engine). */
int protoLength(const StageInfo& s) {
    if (s.kind == StageKind::kPoly) return isPureDecimator(s) ? 1 : ((s.taps & 1) ? s.taps : s.taps - 1);   // odd: an even lp * p loses its last tap
    return s.taps;
}

/** Taps per phase of the polyphase engine's table (unpadded): the poly's lp, or the dense halfband's ceil(taps / p). */
int phaseTapsOf(const StageInfo& s) { return s.kind == StageKind::kPoly ? s.lp : (s.taps + s.p - 1) / s.p; }

bool needsMinPhase(const StageInfo& s) { return !isPureDecimator(s); }

/** The cepstral transform's FFT size for the stage: the next power of two >= the kind's multiple (kMinPhaseNfftMultipleDft for the dft
 *  kinds, kMinPhaseNfftMultiplePoly for a polyphase prototype, kMinPhaseNfftMultiple otherwise) x the prototype length, at least kMinPhaseNfftMin. Returned as 64 bits so a
 *  size beyond resampler_fft::kMaxSize is a ceiling refusal, not an overflow. */
int64_t minPhaseNfftOf(const StageInfo& s) {
    const int64_t n = protoLength(s);
    int64_t nfft = pow2Ceil(static_cast<int64_t>(isDft(s.kind) ? kMinPhaseNfftMultipleDft : kMinPhaseNfftMultiple) * n);
    if (s.kind == StageKind::kPoly) {
        const int64_t deep = pow2Ceil(static_cast<int64_t>(kMinPhaseNfftMultiplePoly) * n);
        if (deep <= kMinPhaseNfftPolySoftMax) nfft = deep;   // the deeper polyphase prototype wants 32x while that stays modest
    }
    return std::max<int64_t>(nfft, kMinPhaseNfftMin);
}

// The cepstral transform's magnitude floor is NOT designed here (F_hi): the transform reads the stage's OWN stopband energy off
// the very FFT it takes (windows of StageInfo::aliasWidth over the bins from StageInfo::stopEdge, each judged on top of StageInfo::outNoise) and floors
// the spectrum at kMinPhaseFloorBelowStopband (M = 23 dB, the generator's emitted constant) under the lowest window, so no per-kind coefficient,
// optimism figure or peak reference remains (resampler_minphase.h has the rule; the first, peak-referenced form filled nulls above the band RMS).

/** The stage's causal delay in its input samples as the engine will be given it: the linear prototype's centre, or 0 for a
 *  minimum-phase stage (causal, minimum delay: there is no centre to trim). */
double delayInOf(const StageInfo& s, bool minPhase) { return (minPhase && needsMinPhase(s)) ? 0.0 : linearDelayIn(s); }

/** The FIR span in the stage's own input samples (input older than this no longer reaches an output). */
double spanInOf(const StageInfo& s) { return isPureDecimator(s) ? 0.0 : static_cast<double>(protoLength(s) - 1) / static_cast<double>(s.p); }

uint64_t stageTableBytes(const StageInfo& s) {
    switch (s.engine) {
        case EngineKind::kOverlapSave:
            return 2ull * (static_cast<uint64_t>(s.block) / 2 + 1) * sizeof(double);
        case EngineKind::kPureDecimator:
            return 0;
        case EngineKind::kDensePolyphase:
            return static_cast<uint64_t>(s.p) * static_cast<uint64_t>(paddedLp(phaseTapsOf(s))) * sizeof(double);
        case EngineKind::kSymmetricHalfband:
            return (static_cast<uint64_t>(s.lp) + 1) * sizeof(double);
    }
    return 0;
}

/** Scratch the stage shares across channels (the FFT objects and the spectra of one block). */
uint64_t stageSharedBytes(const StageInfo& s) {
    if (!isDft(s.kind)) return 0;
    const uint64_t n = static_cast<uint64_t>(s.block), ni = n / static_cast<uint64_t>(s.p);
    return (2 * (ni / 2 + 1) + 2 * (n / 2 + 1)) * sizeof(double) + resampler_fft::RealFft::bytesFor(s.block / s.p) +
           resampler_fft::RealFft::bytesFor(s.block);
}

/** Heap per channel of the engine's Chan struct itself (the array create allocates is channels x this). */
uint64_t stageChanStructBytes(const StageInfo& s) {
    switch (s.engine) {
        case EngineKind::kOverlapSave: return sizeof(DftChan);
        case EngineKind::kDensePolyphase:
        case EngineKind::kPureDecimator: return sizeof(PolyChan);
        case EngineKind::kSymmetricHalfband: return sizeof(HalfbandChan);
    }
    return 0;
}

uint64_t stagePerChannelBytes(const StageInfo& s) {
    switch (s.engine) {
        case EngineKind::kOverlapSave:
            return static_cast<uint64_t>(s.block / s.p) * sizeof(double);
        case EngineKind::kPureDecimator:
            return 0;
        case EngineKind::kDensePolyphase:
            return (static_cast<uint64_t>(paddedLp(phaseTapsOf(s))) - 1 + kCoreFrames) * sizeof(double);
        case EngineKind::kSymmetricHalfband:
            // the history and its mirrored plane
            if (s.kind == StageKind::kHalfbandUp) return 2 * (static_cast<uint64_t>(2 * s.lp + 1) + kCoreFrames) * sizeof(double);
            // the even plane, the odd plane and the odd plane's mirror
            return (static_cast<uint64_t>(s.lp + 1) + kCoreFrames / 2 + 1 + 2 * (static_cast<uint64_t>(2 * s.lp + 1) + kCoreFrames / 2 + 1)) * sizeof(double);
    }
    return 0;
}

/** Allocator granularity: a page-granular allocator (bionic's scudo maps a large block in whole pages) holds each live large
 *  block rounded up to this. The host heap is exact (the margin of every minimum-phase cell is positive there); the device is not. */
constexpr uint64_t kAllocGranuleBytes = 4096;
/** Large blocks alive at the cepstral transform's peak: the FFT object's eight arrays (passes_, tw_, wr_, wi_, ar_, ai_, br_, bi_), the
 *  transform's x / re / im, the caller's prototype and the transform's output vector. Counted, not estimated: 13 blocks x one granule
 *  (53 KiB) is the device's rounding on the transient; it joins kBuildOverheadBytes (16 KiB) for the ~70 KB the minimum-phase peak
 *  measured above the exact figure. */
constexpr uint64_t kMinPhaseTransformAllocs = 13;

/** What the DESIGN phase of a stage holds while it runs, before its engine exists: the prototype (linear) or, in minimum phase, the
 *  prototype, the transform's workspace and its output together. */
uint64_t stageDesignBytes(const StageInfo& s, bool minPhase) {
    if (s.engine == EngineKind::kPureDecimator) return 0;
    const uint64_t n = static_cast<uint64_t>(protoLength(s)) * sizeof(double);
    if (!minPhase || !needsMinPhase(s)) return n;
    return 2 * n + resampler_minphase::workBytes(static_cast<int>(minPhaseNfftOf(s))) + kMinPhaseTransformAllocs * kAllocGranuleBytes;
}

/** What the ENGINE's construction holds ABOVE the stage's retained tables: the design's taps, and for the overlap-save engine the
 *  zero-padded copy of the FIR that lives beside them while its spectrum is formed. */
uint64_t stageEngineBytes(const StageInfo& s) {
    if (s.engine == EngineKind::kPureDecimator) return 0;
    const uint64_t n = static_cast<uint64_t>(protoLength(s)) * sizeof(double);
    return s.engine == EngineKind::kOverlapSave ? n + static_cast<uint64_t>(s.block) * sizeof(double) : n;
}

/** The stage's build transient ABOVE its retained tables: the larger of its design phase and its engine phase. */
uint64_t stageTransientBytes(const StageInfo& s, bool minPhase) { return std::max(stageDesignBytes(s, minPhase), stageEngineBytes(s)); }

/** Slack for the small objects create allocates beside the tables (the handle, the stage objects, the description copy). */
constexpr uint64_t kBuildOverheadBytes = 16384;

/** Upper bound on the outputs of one call with nIn input frames. */
size_t stageMaxOut(const StageInfo& s, size_t nIn) {
    switch (s.kind) {
        case StageKind::kDftLowpass:
        case StageKind::kDftUp2:
        case StageKind::kDftUpN: {
            const DftGeometry g = dftGeometry(s);
            return ((nIn + static_cast<size_t>(g.bi) - 1) / static_cast<size_t>(g.bi)) * static_cast<size_t>(g.bo);
        }
        case StageKind::kPoly:
            return (nIn * static_cast<size_t>(s.p) + static_cast<size_t>(s.q) - 1) / static_cast<size_t>(s.q) + 2;
        case StageKind::kHalfbandUp:
            return 2 * nIn;
        case StageKind::kHalfbandDown:
            return nIn / 2 + 2;
    }
    return nIn;
}

/** Index of the FIRST FFT stage, or -1 (the identity cascade of src == tgt). A kDftUpN stage is a second one, after the first. */
int dftIndex(const std::vector<StageInfo>& stages) {
    for (size_t i = 0; i < stages.size(); ++i) {
        if (isDft(stages[i].kind)) return static_cast<int>(i);
    }
    return -1;
}

/** The burst beyond which the output ring ALONE exceeds the working-set ceiling (a float ring of this many frames is over
 *  kWorkingSetCeilingBytes at one channel), so no larger figure is ever needed to refuse the pair. */
constexpr size_t kBurstCapFrames = static_cast<size_t>(kWorkingSetCeilingBytes / sizeof(float)) + 1;

/** Total output frames of feeding n samples into stage i, every stage taking its input in calls of at most kCoreFrames, up to (not
 *  including) stage `end`: the count that ARRIVES at `end`. The enumeration stops once the running total reaches `limit` (the result
 *  is then >= limit, not exact): an absurd pair's 128-chunk recursion over the polyphase output would otherwise run for seconds
 *  to size a ring that is refused anyway. */
size_t boundTotal(const std::vector<StageInfo>& stages, size_t i, size_t end, size_t n, size_t limit) {
    if (i >= end) return n;
    size_t total = 0;
    for (size_t off = 0; off < n; off += kCoreFrames) {
        const size_t c = std::min<size_t>(kCoreFrames, n - off);
        total += boundTotal(stages, i + 1, end, stageMaxOut(stages[i], c), limit);
        if (total >= limit) break;
    }
    return total;
}

/**
 * The most output frames one input slice can release. Every stage but the FFT stages is causal and prompt (outputs track
 * inputs within a few samples), so a slice yields output only when the FIRST FFT stage completes a block (a later FFT stage
 * receives input only when the first emits); then the whole block (Bo samples) flows downstream. A later FFT stage fed m samples
 * in all completes at most ceil(m / Bi) blocks (it holds fewer than Bi), each releasing Bo. That is the burst the ring must hold.
 */
size_t burstFrames(const std::vector<StageInfo>& stages) {
    const int d = dftIndex(stages);
    if (d < 0) return kCoreFrames;
    const size_t n = stages.size();
    size_t m = stageMaxOut(stages[static_cast<size_t>(d)], kCoreFrames);
    size_t i = static_cast<size_t>(d) + 1;
    for (;;) {
        size_t j = i;
        while (j < n && !isDft(stages[j].kind)) ++j;
        m = boundTotal(stages, i, j, m, kBurstCapFrames);   // the prompt stages up to the next FFT stage (or the end)
        if (j >= n || m >= kBurstCapFrames) return m;
        const DftGeometry g = dftGeometry(stages[j]);
        m = ((m + static_cast<size_t>(g.bi) - 1) / static_cast<size_t>(g.bi)) * static_cast<size_t>(g.bo);
        i = j + 1;
    }
}

/**
 * The ring's slack beyond one burst, per pair: max(kRingSlackFrames, callerRoom + lastBo), where callerRoom = ceil(1024 P / Q) + 64 is
 * the room the production caller passes for a 1024-frame call at the pair's reduced ratio P / Q, and lastBo is the Bo of the LAST FFT
 * stage (the unit in which the final stage releases output).
 *
 * Why this bound. Output is released in whole blocks (a burst) while the caller drains callerRoom per call, which exceeds the
 * pair's average yield per call (1024 P / Q) by 64 frames; so the queued backlog does not grow over time. At any block-completing
 * slice it is the unreclaimed remainder of the previous burst: at most (a) one call's room, the credit lost because a burst lands
 * part-way through a call (the room left in the call it lands in goes to the burst, and the next call's drain is the first
 * to start the backlog down), plus (b) one last-stage block, the quantum by which the stage's release leads or lags the ideal
 * ratio line. A fixed 16,384 would be smaller than one UpN block at the high ratios (Bo 31,680 at r = 64): such pairs
 * (11025 -> 705600 among them) would refuse block-completing slices and lose input. Hand-figure, 11025 -> 705600:
 * r = 64, callerRoom = 65,600, DftUp2 -> kDftUpN with Bo 31,680, slack = 97,280 frames (the pair's ring: burst 221,760 + 97,280 =
 * 319,040 frames = 1.22 MiB per float channel). Capped at the burst cap (a ring that large is over the
 * ceiling by itself, so no larger figure is needed to refuse the pair).
 */
size_t ringSlackFrames(const std::vector<StageInfo>& stages, int64_t ratioP, int64_t ratioQ) {
    const uint64_t P = static_cast<uint64_t>(std::max<int64_t>(ratioP, 1)), Q = static_cast<uint64_t>(std::max<int64_t>(ratioQ, 1));
    const uint64_t room = (kSlackCallFrames * P + Q - 1) / Q + kSlackCallRoomMargin;   // P <= 1e8: no overflow
    uint64_t lastBo = 0;
    for (const StageInfo& s : stages) {
        if (isDft(s.kind)) lastBo = static_cast<uint64_t>(dftGeometry(s).bo);
    }
    const uint64_t slack = std::max<uint64_t>(kRingSlackFrames, room + lastBo);
    return static_cast<size_t>(std::min<uint64_t>(slack, kBurstCapFrames));
}

size_t ringFramesFor(size_t burst, size_t slack) { return burst + slack; }

/** Scratch: the 128-frame input slice plus, per stage, its output for one call of kCoreFrames input samples. */
uint64_t scratchBytes(const std::vector<StageInfo>& stages) {
    uint64_t b = static_cast<uint64_t>(kCoreFrames) * sizeof(double);
    for (const StageInfo& s : stages) b += static_cast<uint64_t>(stageMaxOut(s, kCoreFrames)) * sizeof(double);
    return b;
}

uint64_t satAdd(uint64_t a, uint64_t b) {
    return a > std::numeric_limits<uint64_t>::max() - b ? std::numeric_limits<uint64_t>::max() : a + b;
}

}  // namespace

// ---------------------------------------------------------------------------------------------------------------------
// describe()
// ---------------------------------------------------------------------------------------------------------------------
Status describe(int src, int tgt, int mode, int channels, Description* out, bool doubleFace) {
    Description d;
    d.src = src;
    d.tgt = tgt;
    d.mode = mode;
    d.channels = channels;
    auto finish = [&](Status s) {
        d.status = s;
        if (out) *out = std::move(d);
        return s;
    };
    auto beyondAnyCeiling = [&]() {   // a stage unrepresentable in 32-bit sizes, or an FFT beyond resampler_fft's range: beyond any ceiling
        d.stages.clear();
        d.tableBytes = d.workingSetBytes = d.peakBuildBytes = static_cast<uint64_t>(kHuge);
        return finish(Status::kMemoryCeiling);
    };
    if (src <= 0 || tgt <= 0 || src > kMaxRateHz || tgt > kMaxRateHz || channels < 1 || channels > kMaxChannels) return finish(Status::kInvalidArgument);
    Policy pol;
    if (!policyFor(mode, &pol)) return finish(Status::kInvalidArgument);
    d.minimumPhase = pol.minPhase;
    for (const resampler_declared::PairFigures& pf : resampler_declared::kDeclared) {   // a pair of S carries its DECLARED figures; any other pair none (NaN)
        if (pf.src == src && pf.tgt == tgt) {
            const resampler_declared::Figures& f = pf.mode[mode];
            d.passbandRippleDb = f.rippleDb;
            d.minus3dBHz = f.minus3dBHz;
            d.phaseDeviationDeg = f.phaseDeg;
            break;
        }
    }
    const int64_t g = std::gcd(static_cast<int64_t>(src), static_cast<int64_t>(tgt));
    d.ratioP = static_cast<int>(tgt / g);
    d.ratioQ = static_cast<int>(src / g);
    d.passbandEdge = pol.passEdge;
    if (src != tgt && !buildStages(src, tgt, pol.passEdge, pol.blockBounded, &d.stages)) return beyondAnyCeiling();
    assignFloorInputs(src, tgt, &d.stages);
    double groupDelay = 0.0, blockLatency = 0.0, span = 0.0;
    uint64_t table = 0, shared = 0, perChannel = 0, retained = 0, buildPeak = 0, chanStructs = 0;
    for (StageInfo& s : d.stages) {
        if (isDft(s.kind) && (s.block > resampler_fft::kMaxSize || !dftGeometryValid(s))) return beyondAnyCeiling();   // before any allocation
        s.engine = engineOf(s, pol.minPhase);
        if (pol.minPhase && needsMinPhase(s)) {
            if (minPhaseNfftOf(s) > resampler_fft::kMaxSize) return beyondAnyCeiling();
            s.minPhaseNfft = static_cast<int>(minPhaseNfftOf(s));
        }
        s.delayIn = delayInOf(s, pol.minPhase);
        s.tableBytes = stageTableBytes(s);
        s.peakBuildBytes = stageTransientBytes(s, pol.minPhase);
        const double toSource = static_cast<double>(src) / static_cast<double>(s.rateIn);
        groupDelay += s.delayIn * toSource;
        span += spanInOf(s) * toSource;
        if (isDft(s.kind)) blockLatency += static_cast<double>(dftGeometry(s).bi) * toSource;
        const uint64_t own = satAdd(satAdd(s.tableBytes, stageSharedBytes(s)), stagePerChannelBytes(s) * static_cast<uint64_t>(channels));
        // the engine's per-channel struct array (channels x sizeof(Chan)): heap the working-set figure (capacities of the vectors) omits
        const uint64_t structs = stageChanStructBytes(s) * static_cast<uint64_t>(channels);
        // what is held while THIS stage is designed (its engine does not exist yet) and while its engine is built (design taps beside the tables)
        buildPeak = std::max({buildPeak, satAdd(retained, stageDesignBytes(s, pol.minPhase)), satAdd(satAdd(satAdd(retained, own), structs), stageEngineBytes(s))});
        retained = satAdd(satAdd(retained, own), structs);
        chanStructs = satAdd(chanStructs, structs);
        table = satAdd(table, s.tableBytes);
        shared = satAdd(shared, stageSharedBytes(s));
        perChannel = satAdd(perChannel, stagePerChannelBytes(s));
    }
    const uint64_t scratch = scratchBytes(d.stages);
    const uint64_t ringPerChannel = static_cast<uint64_t>(ringFramesFor(burstFrames(d.stages), ringSlackFrames(d.stages, d.ratioP, d.ratioQ))) *
                                    (doubleFace ? sizeof(double) : sizeof(float));
    d.groupDelaySourceFrames = groupDelay;
    d.blockLatencySourceFrames = blockLatency;
    d.spanSourceFrames = span;
    d.tableBytes = table;
    d.perChannelBytes = satAdd(perChannel, ringPerChannel);
    uint64_t total = satAdd(satAdd(table, shared), satAdd(scratch, kFixedOverheadBytes));
    total = satAdd(total, d.perChannelBytes * static_cast<uint64_t>(channels));
    d.workingSetBytes = total;
    d.peakBuildBytes = satAdd(std::max(satAdd(total, chanStructs), buildPeak), kBuildOverheadBytes);   // the end state, with the Chan arrays, or the build's high-water mark
    const bool over = total > kWorkingSetCeilingBytes || (pol.minPhase && d.peakBuildBytes > kBuildPeakCeilingBytes);
    return finish(over ? Status::kMemoryCeiling : Status::kOk);
}

size_t describeEncodedLength(const Description& d) {
    return static_cast<size_t>(kDescribeHeaderLen) + d.stages.size() * static_cast<size_t>(kDescribeStageStride);
}

void encodeDescription(const Description& d, double* o) {
    o[0] = static_cast<double>(kDescribeLayoutVersion);
    o[1] = static_cast<double>(static_cast<int>(d.status));
    o[2] = static_cast<double>(d.stages.size());
    o[3] = static_cast<double>(kDescribeStageStride);
    o[4] = d.groupDelaySourceFrames;
    o[5] = d.blockLatencySourceFrames;
    o[6] = static_cast<double>(d.tableBytes);
    o[7] = static_cast<double>(d.workingSetBytes);
    o[8] = static_cast<double>(d.perChannelBytes);
    o[9] = static_cast<double>(kWorkingSetCeilingBytes);
    o[10] = static_cast<double>(d.ratioP);
    o[11] = static_cast<double>(d.ratioQ);
    o[12] = static_cast<double>(d.peakBuildBytes);
    o[13] = static_cast<double>(d.channels);
    o[14] = d.spanSourceFrames;
    o[15] = d.passbandRippleDb;
    o[16] = d.minus3dBHz;
    o[17] = d.phaseDeviationDeg;
    double* r = o + kDescribeHeaderLen;
    for (const StageInfo& s : d.stages) {
        r[0] = static_cast<double>(static_cast<int>(s.kind));
        r[1] = static_cast<double>(s.p);
        r[2] = static_cast<double>(s.q);
        r[3] = static_cast<double>(s.rateIn);
        r[4] = static_cast<double>(s.rateOut);
        r[5] = static_cast<double>(s.taps);
        r[6] = static_cast<double>(s.block);
        r[7] = static_cast<double>(s.lp);
        r[8] = s.cut;
        r[9] = s.beta;
        r[10] = s.delayIn;
        r[11] = static_cast<double>(s.tableBytes);
        r[12] = static_cast<double>(static_cast<int>(s.engine));
        r += kDescribeStageStride;
    }
}

namespace {

// ---------------------------------------------------------------------------------------------------------------------
// 4. Design: coefficient synthesis and the per-mode policy
// ---------------------------------------------------------------------------------------------------------------------
/** Modified Bessel function of the first kind, order 0 (power series). */
double besselI0(double x) {
    double total = 1.0, term = 1.0;
    const double qx = x * x / 4.0;
    for (int k = 1; k < 500; ++k) {
        term *= qx / (static_cast<double>(k) * static_cast<double>(k));
        total += term;
        if (term < 1e-17 * total) break;
    }
    return total;
}

/** Thrown by table synthesis when a table is not finite (create maps it to Status::kNonFiniteTable). */
struct NonFiniteTable {};

/** Kaiser-windowed sinc of n (odd) taps, sinc argument pi * cut * x / over, summing to `gain`; symmetric by construction.
 *  Throws NonFiniteTable if the sum or the normalising scale is not finite (unreachable by the rule: the sinc argument peaks
 *  near 2.6e3 against the 1e6 range of the deterministic sin); the guard is two comparisons on values already computed. */
std::vector<double> kaiserSinc(int n, double cut, double over, double beta, double gain) {
    std::vector<double> h(static_cast<size_t>(n), 0.0);
    const int c = (n - 1) / 2;
    const double i0b = besselI0(beta);
    for (int i = 0; i <= c; ++i) {
        const double x = static_cast<double>(i - c);
        const double arg = kPi * cut * x / over;
        const double sinc = (i == c) ? 1.0 : resampler_trig::sin(arg) / arg;
        const double r = c > 0 ? x / static_cast<double>(c) : 0.0;
        const double win = besselI0(beta * std::sqrt(std::max(0.0, 1.0 - r * r))) / i0b;
        const double v = sinc * win;
        h[static_cast<size_t>(i)] = v;
        h[static_cast<size_t>(n - 1 - i)] = v;
    }
    double total = 0.0;
    for (int i = 0; i < n; ++i) total += h[static_cast<size_t>(i)];
    if (!std::isfinite(total) || total == 0.0) throw NonFiniteTable{};   // NaN / inf propagate into the sum
    const double scale = gain / total;
    if (!std::isfinite(scale)) throw NonFiniteTable{};
    for (double& v : h) v *= scale;
    return h;
}

/** Odd-offset halfband taps c[0..K] (offsets 1, 3, .., 2K+1), normalised to sum 0.5 (tools/dsd_filter_design.py halfband_taps). */
std::vector<double> halfbandCoefficients(int k, double beta) {
    const int mid = 2 * k + 1;
    const double i0b = besselI0(beta);
    std::vector<double> c(static_cast<size_t>(k) + 1);
    double total = 0.0;
    for (int j = 0; j <= k; ++j) {
        const int i = 2 * j + 1;
        const double sinc = ((j & 1) ? -1.0 : 1.0) / (kPi * static_cast<double>(i) / 2.0);
        const double arg = static_cast<double>(i) / static_cast<double>(mid);
        const double win = besselI0(beta * std::sqrt(std::max(0.0, 1.0 - arg * arg))) / i0b;
        c[static_cast<size_t>(j)] = sinc * win;
        total += sinc * win;
    }
    if (!std::isfinite(total) || total == 0.0) throw NonFiniteTable{};
    for (double& v : c) v *= 0.5 / total;
    return c;
}

/** One stage as the DESIGN POLICY builds it, and as its engine consumes it (the DsdInterpolationPlan::Create half of the
 *  Inspect / Create split). taps are in TIME order: dft stages the FIR at the stage's high rate; poly the prototype; halfbands the
 *  full 4K + 3 taps at the high rate. The facts (engine, delayIn, tableBytes, peakBuildBytes) are describe()'s own, copied from the
 *  StageInfo, so inspect and create cannot disagree. */
struct StageDesign {
    StageKind kind = StageKind::kPoly;
    EngineKind engine = EngineKind::kPureDecimator;
    std::vector<double> taps;
    double delayIn = 0.0;
    uint64_t tableBytes = 0;
    uint64_t peakBuildBytes = 0;
    int phaseTaps = 0;   // polyphase engines: taps per phase, unpadded
};

/** The stage's LINEAR-phase prototype: the kaiserSinc path (the linear policy), and the minimum-phase policy's input. */
std::vector<double> linearPrototype(const StageInfo& s) {
    switch (s.kind) {
        case StageKind::kDftLowpass:
        case StageKind::kDftUp2:
        case StageKind::kDftUpN:
            return kaiserSinc(s.taps, s.cut, static_cast<double>(s.p), s.beta, static_cast<double>(s.p));
        case StageKind::kPoly: {
            if (isPureDecimator(s)) return std::vector<double>(1, 1.0);
            // odd prototype length: an even lp * p loses its last tap (a zero pad); the centre is then integral
            return kaiserSinc(protoLength(s), s.cut, static_cast<double>(std::max(s.p, s.q)), s.beta, static_cast<double>(s.p));
        }
        case StageKind::kHalfbandUp:
        case StageKind::kHalfbandDown: {
            const bool up = s.kind == StageKind::kHalfbandUp;
            const std::vector<double> c = halfbandCoefficients(s.lp, s.beta);
            const int mid = 2 * s.lp + 1;
            std::vector<double> h(static_cast<size_t>(4 * s.lp + 3), 0.0);
            h[static_cast<size_t>(mid)] = up ? 1.0 : 0.5;   // centre tap; the decimator has DC gain 1 (centre 0.5, the rest sums to 0.5)
            for (int j = 0; j <= s.lp; ++j) {
                const double v = up ? c[static_cast<size_t>(j)] : c[static_cast<size_t>(j)] * 0.5;
                h[static_cast<size_t>(mid + 2 * j + 1)] = v;
                h[static_cast<size_t>(mid - 2 * j - 1)] = v;
            }
            return h;
        }
    }
    return std::vector<double>();
}

/** The mode's design policy for one stage: linear phase = the prototype as designed; minimum phase = the same prototype through the
 *  cepstral transform at its kind's multiple x its length and the floor F_hi set from its own stopband energy (a pure decimator has no filter and is untouched).
 *  linearTwin forces the linear prototype (the per-stage figure's reference). Throws NonFiniteTable if the transform's result is not finite. */
StageDesign designStage(const StageInfo& s, const Policy& pol, bool linearTwin) {
    StageDesign d;
    d.kind = s.kind;
    d.engine = s.engine;
    d.delayIn = s.delayIn;
    d.tableBytes = s.tableBytes;
    d.peakBuildBytes = s.peakBuildBytes;
    d.phaseTaps = d.engine == EngineKind::kDensePolyphase ? phaseTapsOf(s) : 0;
    d.taps = linearPrototype(s);
    if (pol.minPhase && !linearTwin && needsMinPhase(s)) {
        std::vector<double> mp;
        if (!resampler_minphase::minimumPhase(d.taps, static_cast<int>(minPhaseNfftOf(s)), &mp, nullptr, s.stopEdge, s.aliasWidth, rd::kMinPhaseFloorBelowStopband, s.outNoise)) throw NonFiniteTable{};
        d.taps = std::move(mp);
    }
    return d;
}

/** The engine's integer offset on the stage's high-rate grid from the design's delayIn (stage-input samples). */
int centreFor(double delayIn, int p) { return static_cast<int>(std::llround(delayIn * static_cast<double>(p))); }

// ---------------------------------------------------------------------------------------------------------------------
// 5. The stage engines
// ---------------------------------------------------------------------------------------------------------------------
class StageEngine {
public:
    virtual ~StageEngine() = default;
    /** n <= kCoreFrames input samples of channel ch -> outputs written to out (capacity stageMaxOut); returns the count. */
    virtual size_t process(int ch, const double* in, size_t n, double* out) = 0;
    virtual void reset() = 0;
    virtual uint64_t allocatedBytes() const = 0;
    /** Input samples the stage still needs before its next block completes (channel 0; all channels advance in step);
     *  -1 for a stage that is not block-structured. */
    virtual int blockInputRemaining() const { return -1; }
};

/** The generic rational p/q stage: integer phase accumulator, prototype rows oldest -> newest, linear history + memmove,
 *  four fixed-order accumulators, double accumulation (the DSD oversampler's shape, dsd_oversampler.cpp :109-139, :382-413).
 *  Each tap is FUSED into its accumulator (std::fma; the DSD oversampler multiplies then adds). The accumulators are two
 *  float64x2 lanes (NEON on arm64, SSE2 on the host): lane-wise vfma in the scalar order exactly, so the vector and scalar
 *  spellings are bit-identical. */
class PolyStage final : public StageEngine {
public:
    PolyStage(const StageInfo& s, StageDesign&& d, int channels)
        : p_(s.p), q_(s.q), lp_(paddedLp(d.phaseTaps)), decimator_(d.engine == EngineKind::kPureDecimator), shared2_(s.p == 2 && s.q == 1) {
        int c = 0;
        if (!decimator_) {
            c = centreFor(d.delayIn, p_);   // the prototype's centre on the high-rate grid, as the design says (0 in minimum phase)
            const std::vector<double> h = std::move(d.taps);
            const int lpe = d.phaseTaps;
            rows_.assign(static_cast<size_t>(p_) * static_cast<size_t>(lp_), 0.0);
            // phase r, tap j (oldest -> newest) of the padded row: tap jj = j - (lpPad - lp) of the design, h[(lp-1-jj) * p + r]
            const int pad = lp_ - lpe;
            for (int r = 0; r < p_; ++r) {
                for (int jj = 0; jj < lpe; ++jj) {
                    const size_t idx = static_cast<size_t>(lpe - 1 - jj) * static_cast<size_t>(p_) + static_cast<size_t>(r);
                    rows_[static_cast<size_t>(r) * static_cast<size_t>(lp_) + static_cast<size_t>(pad + jj)] = idx < h.size() ? h[idx] : 0.0;
                }
            }
        }
        r0_ = c % q_;
        trim_ = (c - r0_) / q_;
        chan_.resize(static_cast<size_t>(channels));
        for (Chan& ch : chan_) {
            if (!decimator_) ch.hist.assign(static_cast<size_t>(lp_ - 1) + kCoreFrames, 0.0);
        }
        reset();
    }
    void reset() override {
        for (Chan& ch : chan_) {
            std::fill(ch.hist.begin(), ch.hist.end(), 0.0);
            ch.r = r0_;
            ch.toDrop = trim_;
        }
    }
    uint64_t allocatedBytes() const override {
        uint64_t b = rows_.capacity() * sizeof(double);
        for (const Chan& ch : chan_) b += ch.hist.capacity() * sizeof(double);
        return b;
    }
    size_t process(int chIdx, const double* in, size_t n, double* out) override {
        Chan& st = chan_[static_cast<size_t>(chIdx)];
        size_t no = 0;
        int r = st.r;
        const int p = p_, q = q_;
        if (decimator_) {
            for (size_t i = 0; i < n; ++i) {
                if (r < 1) {
                    if (st.toDrop > 0) --st.toDrop;
                    else out[no++] = in[i];
                    r += q;
                }
                r -= 1;
            }
            st.r = r;
            return no;
        }
        const int lp = lp_;
        double* rb = st.hist.data();
        std::memcpy(rb + (lp - 1), in, n * sizeof(double));
        const double* rows = rows_.data();
        for (size_t i = 0; i < n; ++i) {
            const double* win = rb + i;
#if !defined(RESAMPLER_CASCADE_SCALAR)
            if (shared2_) {
                // x2 integer interpolation (q == 1, p == 2): both phases of this input in ONE pass over the window (r is 0 at every
                // input, the rows are phase 0 then phase 1). Each row keeps the generic path's four accumulators and sum order, so the
                // result is bit-identical to the loop below; the window is loaded once instead of twice.
                const double* g0 = rows;
                const double* g1 = rows + lp;
                v2d a01 = splat(0.0), a23 = splat(0.0), b01 = splat(0.0), b23 = splat(0.0);
                for (int j = 0; j + 4 <= lp; j += 4) {
                    const v2d w0 = ld2(win + j), w1 = ld2(win + j + 2);
                    a01 = vfma(ld2(g0 + j), w0, a01);
                    a23 = vfma(ld2(g0 + j + 2), w1, a23);
                    b01 = vfma(ld2(g1 + j), w0, b01);
                    b23 = vfma(ld2(g1 + j + 2), w1, b23);
                }
                const double y0 = (a01[0] + a01[1]) + (a23[0] + a23[1]);
                const double y1 = (b01[0] + b01[1]) + (b23[0] + b23[1]);
                if (st.toDrop > 0) --st.toDrop;
                else out[no++] = y0;
                if (st.toDrop > 0) --st.toDrop;
                else out[no++] = y1;
                continue;
            }
#endif
            while (r < p) {
                const double* g = rows + static_cast<size_t>(r) * static_cast<size_t>(lp);
                double a0 = 0.0, a1 = 0.0, a2 = 0.0, a3 = 0.0;
                int j = 0;
#if defined(RESAMPLER_CASCADE_SCALAR)
                for (; j + 4 <= lp; j += 4) {
                    a0 = std::fma(g[j], win[j], a0);
                    a1 = std::fma(g[j + 1], win[j + 1], a1);
                    a2 = std::fma(g[j + 2], win[j + 2], a2);
                    a3 = std::fma(g[j + 3], win[j + 3], a3);
                }
#else
                {
                    v2d v01 = splat(0.0), v23 = splat(0.0);
                    for (; j + 4 <= lp; j += 4) {
                        v01 = vfma(ld2(g + j), ld2(win + j), v01);
                        v23 = vfma(ld2(g + j + 2), ld2(win + j + 2), v23);
                    }
                    a0 = v01[0];
                    a1 = v01[1];
                    a2 = v23[0];
                    a3 = v23[1];
                }
#endif
                for (; j < lp; ++j) a0 = std::fma(g[j], win[j], a0);
                const double y = (a0 + a1) + (a2 + a3);
                if (st.toDrop > 0) --st.toDrop;
                else out[no++] = y;
                r += q;
            }
            r -= p;
        }
        st.r = r;
        std::memmove(rb, rb + n, static_cast<size_t>(lp - 1) * sizeof(double));
        return no;
    }

private:
    using Chan = PolyChan;
    int p_, q_, lp_;
    bool decimator_;
    [[maybe_unused]] bool shared2_;   // p == 2, q == 1: the two-phase pass (vector build only)
    int r0_ = 0, trim_ = 0;
    std::vector<double> rows_;
    std::vector<Chan> chan_;
};

/** The symmetric pair sum of a halfband, both directions: init + sum_{j=0..K} c[j] * (P[-(K+1+j)] + P[-(K-j)]), P the stage's history at the output's position,
 *  four fixed-order accumulators (j mod 4) added (a0 + a1) + (a2 + a3), a0 starting from `init`; each pair term is pre-added, then
 *  fused into its accumulator (std::fma / vfma, one rounding). Both sides are FORWARD reads: asc[j] = P[-(K-j)] (asc = p - K) and
 *  desc[j] = P[-(K+1+j)], read from the stage's mirrored plane (the history in reverse order), so no lane reversal is needed. */
inline double symPairSum(const double* c, const double* asc, const double* desc, int K, double init) {
    double a0 = init, a1 = 0.0, a2 = 0.0, a3 = 0.0;
    int j = 0;
#if defined(RESAMPLER_CASCADE_SCALAR)
    for (; j + 4 <= K + 1; j += 4) {
        a0 = std::fma(c[j], desc[j] + asc[j], a0);
        a1 = std::fma(c[j + 1], desc[j + 1] + asc[j + 1], a1);
        a2 = std::fma(c[j + 2], desc[j + 2] + asc[j + 2], a2);
        a3 = std::fma(c[j + 3], desc[j + 3] + asc[j + 3], a3);
    }
#else
    {
        v2d v01 = v2d{init, 0.0}, v23 = splat(0.0);
        for (; j + 4 <= K + 1; j += 4) {
            v01 = vfma(ld2(c + j), ld2(desc + j) + ld2(asc + j), v01);
            v23 = vfma(ld2(c + j + 2), ld2(desc + j + 2) + ld2(asc + j + 2), v23);
        }
        a0 = v01[0];
        a1 = v01[1];
        a2 = v23[0];
        a3 = v23[1];
    }
#endif
    for (; j <= K; ++j) a0 = std::fma(c[j], desc[j] + asc[j], a0);
    return (a0 + a1) + (a2 + a3);
}

/** The mirrored plane's update for a call of n new samples: mir holds the plane's last H samples newest first; after it holds
 *  the n new ones (reversed) then those H, so the sample at linear index q of [H history | n new] sits at mir[H + n - 1 - q]. */
inline void mirrorPush(double* mir, const double* fresh, size_t n, int H) {
    std::memmove(mir + n, mir, static_cast<size_t>(H) * sizeof(double));
    for (size_t i = 0; i < n; ++i) mir[n - 1 - i] = fresh[i];
}

/** The symmetric halfband, the fast path of the generic stage at 2/1 (up) and 1/2 (down): odd-offset taps with the
 *  centre tap implicit, a symmetric pre-add, four fixed-order accumulators. Up: x2, y[2t] = filter of x around t, y[2t-1] =
 *  x[t-K-1] exactly. Down: the input is split into its even and odd samples; the odd plane carries the symmetric pairs
 *  (the same kernel as Up on that plane) and the even plane the centre tap. The pair-term's older half is read from a
 *  MIRRORED plane (Up's history / Down's odd plane kept a second time in reverse order, linear plus memmove like the first), so
 *  both halves are forward loads; the operands and their order are unchanged, so no output bit moves. The plane is counted in
 *  stagePerChannelBytes. */
class HalfbandStage final : public StageEngine {
public:
    HalfbandStage(const StageInfo& s, StageDesign&& d, int channels) : up_(s.kind == StageKind::kHalfbandUp), k_(s.lp) {
        c_.resize(static_cast<size_t>(k_) + 1);
        const size_t mid = static_cast<size_t>(2 * k_ + 1);
        for (int j = 0; j <= k_; ++j) c_[static_cast<size_t>(j)] = d.taps[mid + static_cast<size_t>(2 * j + 1)];   // the odd-offset taps of the design
        trim_ = static_cast<int>(std::floor(d.delayIn * static_cast<double>(s.p) / static_cast<double>(s.q)));   // the delay in OUTPUT samples
        chan_.resize(static_cast<size_t>(channels));
        for (Chan& ch : chan_) {
            if (up_) {
                ch.hist.assign(static_cast<size_t>(2 * k_ + 1) + kCoreFrames, 0.0);
                ch.mir.assign(ch.hist.size(), 0.0);
            } else {
                ch.eb.assign(static_cast<size_t>(k_ + 1) + kCoreFrames / 2 + 1, 0.0);
                ch.ob.assign(static_cast<size_t>(2 * k_ + 1) + kCoreFrames / 2 + 1, 0.0);
                ch.mir.assign(ch.ob.size(), 0.0);
            }
        }
        reset();
    }
    void reset() override {
        for (Chan& ch : chan_) {
            std::fill(ch.hist.begin(), ch.hist.end(), 0.0);
            std::fill(ch.eb.begin(), ch.eb.end(), 0.0);
            std::fill(ch.ob.begin(), ch.ob.end(), 0.0);
            std::fill(ch.mir.begin(), ch.mir.end(), 0.0);
            ch.first = true;
            ch.consumed = 0;
            ch.toDrop = trim_;
        }
    }
    uint64_t allocatedBytes() const override {
        uint64_t b = c_.capacity() * sizeof(double);
        for (const Chan& ch : chan_) b += (ch.hist.capacity() + ch.eb.capacity() + ch.ob.capacity() + ch.mir.capacity()) * sizeof(double);
        return b;
    }
    size_t process(int chIdx, const double* in, size_t n, double* out) override {
        Chan& st = chan_[static_cast<size_t>(chIdx)];
        return up_ ? processUp(st, in, n, out) : processDown(st, in, n, out);
    }

private:
    using Chan = HalfbandChan;

    size_t processUp(Chan& st, const double* in, size_t n, double* out) {
        const int K = k_, H = 2 * k_ + 1;
        double* b = st.hist.data();
        std::memcpy(b + H, in, n * sizeof(double));
        double* m = st.mir.data();
        mirrorPush(m, in, n, H);
        const double* c = c_.data();
        size_t no = 0;
        for (size_t i = 0; i < n; ++i) {
            const double* p = b + H + i;   // x[t]
            if (!st.first) {               // y[2t-1] = x[t-K-1]
                if (st.toDrop > 0) --st.toDrop;
                else out[no++] = p[-(K + 1)];
            }
            st.first = false;
            const double y = symPairSum(c, p - K, m + (n - i) + K, K, 0.0);   // y[2t]; x[t-K-1-j] = m[n - i + K + j]
            if (st.toDrop > 0) --st.toDrop;
            else out[no++] = y;
        }
        std::memmove(b, b + n, static_cast<size_t>(H) * sizeof(double));
        return no;
    }

    size_t processDown(Chan& st, const double* in, size_t n, double* out) {
        const int K = k_;
        const int par = static_cast<int>(st.consumed & 1);   // parity of the global index of in[0]
        double* eb = st.eb.data() + (K + 1);
        double* ob = st.ob.data() + (2 * K + 1);
        size_t ne = 0, no2 = 0, i = 0;
        if (par) ob[no2++] = in[i++];                         // an odd-indexed sample first
        for (; i + 1 < n; i += 2) {
            eb[ne++] = in[i];
            ob[no2++] = in[i + 1];
        }
        if (i < n) eb[ne++] = in[i];
        double* m = st.mir.data();
        mirrorPush(m, ob, no2, 2 * K + 1);
        const double* c = c_.data();
        const double* e0 = st.eb.data();
        const double* o0 = ob;
        size_t no = 0;
        for (size_t u = 0; u < no2; ++u) {                    // an output per odd global index t = 2m + 1
            const double centre = 0.5 * e0[1 + u - static_cast<size_t>(par)];   // 0.5 * x[2(m-K)]
            const double y = symPairSum(c, o0 + u - K, m + (no2 - u) + K, K, centre);
            if (st.toDrop > 0) --st.toDrop;
            else out[no++] = y;
        }
        std::memmove(st.ob.data(), st.ob.data() + no2, static_cast<size_t>(2 * K + 1) * sizeof(double));
        std::memmove(st.eb.data(), st.eb.data() + ne, static_cast<size_t>(K + 1) * sizeof(double));
        st.consumed += n;
        return no;
    }

    bool up_;
    int k_, trim_ = 0;
    std::vector<double> c_;
    std::vector<Chan> chan_;
};

/** The sharp stage: uniformly partitioned (one partition: the FIR is shorter than the block) overlap-save, L in {1, 2}.
 *  The input block's real FFT (Ni = N / L points) is read as the zero-stuffed signal's N-point spectrum (replicated L
 *  times), multiplied by the FIR's N-point response, and inverted once at the high rate; the last Bo outputs are valid. */
class DftStage final : public StageEngine {
public:
    DftStage(const StageInfo& s, StageDesign&& d, int channels)
        : L_(s.p), N_(s.block), geo_(dftGeometry(s)), fin_(s.block / s.p), fout_(s.block) {
        Ni_ = geo_.ni;
        Bo_ = geo_.bo;
        Bi_ = geo_.bi;
        trim_ = centreFor(d.delayIn, s.p);   // the FIR's centre on the high-rate grid, as the design says (integral; 0 in minimum phase)
        const size_t half = static_cast<size_t>(N_) / 2 + 1;
        Hr_.assign(half, 0.0);
        Hi_.assign(half, 0.0);
        Xr_.assign(static_cast<size_t>(Ni_) / 2 + 1, 0.0);
        Xi_.assign(static_cast<size_t>(Ni_) / 2 + 1, 0.0);
        Yr_.assign(half, 0.0);
        Yi_.assign(half, 0.0);
        {
            std::vector<double> h = std::move(d.taps);
            h.resize(static_cast<size_t>(N_), 0.0);
            fout_.forward(h.data(), Hr_.data(), Hi_.data());
        }
        chan_.resize(static_cast<size_t>(channels));
        for (Chan& ch : chan_) ch.in.assign(static_cast<size_t>(Ni_), 0.0);
        reset();
    }
    void reset() override {
        for (Chan& ch : chan_) {
            std::fill(ch.in.begin(), ch.in.end(), 0.0);
            ch.count = 0;
            ch.toDrop = trim_;
        }
    }
    uint64_t allocatedBytes() const override {
        uint64_t b = (Hr_.capacity() + Hi_.capacity() + Xr_.capacity() + Xi_.capacity() + Yr_.capacity() + Yi_.capacity()) * sizeof(double);
        for (const Chan& ch : chan_) b += ch.in.capacity() * sizeof(double);
        return b + fin_.bytes() + fout_.bytes();
    }
    int blockInputRemaining() const override { return Bi_ - chan_[0].count; }
    size_t process(int chIdx, const double* in, size_t n, double* out) override {
        Chan& st = chan_[static_cast<size_t>(chIdx)];
        size_t no = 0;
        while (n > 0) {
            const size_t take = std::min(n, static_cast<size_t>(Bi_ - st.count));
            std::memcpy(st.in.data() + (Ni_ - Bi_ + st.count), in, take * sizeof(double));
            st.count += static_cast<int>(take);
            in += take;
            n -= take;
            if (st.count == Bi_) {
                no += block(st, out + no);
                st.count = 0;
            }
        }
        return no;
    }

private:
    using Chan = DftChan;

    size_t block(Chan& st, double* out) {
        fin_.forward(st.in.data(), Xr_.data(), Xi_.data());
        const double* xr = Xr_.data();
        const double* xi = Xi_.data();
        const double* hr = Hr_.data();
        const double* hi = Hi_.data();
        double* yr = Yr_.data();
        double* yi = Yi_.data();
        auto cmul = [&](int k, v2d ar, v2d ai) {
            const v2d h_r = ld2(hr + k), h_i = ld2(hi + k);
            st2(yr + k, cmulRe(ar, ai, h_r, h_i));
            st2(yi + k, cmulIm(ar, ai, h_r, h_i));
        };
        if (L_ == 1) {
            int k = 0;
            for (; k + 2 <= N_ / 2 + 1; k += 2) cmul(k, ld2(xr + k), ld2(xi + k));
            for (; k <= N_ / 2; ++k) {
                yr[k] = cmulRe(xr[k], xi[k], hr[k], hi[k]);
                yi[k] = cmulIm(xr[k], xi[k], hr[k], hi[k]);
            }
        } else {
            // N = L Ni: the zero-stuffed block's spectrum is the Ni-point spectrum replicated L times. Replica b covers bins
            // [b Ni, (b + 1) Ni) of the half spectrum 0 .. N/2 (L / 2 replicas), each: direct up to Ni/2, the conjugate mirror above
            // it; then bin N/2 = X[0]. Every bin is the same elementwise expression whatever the replica (L = 2 is one replica).
            const int half = Ni_ / 2;
            const v2d zero = splat(0.0);
            for (int base = 0; base < N_ / 2; base += Ni_) {
                int k = 0;
                for (; k + 2 <= half + 1; k += 2) cmul(base + k, ld2(xr + k), ld2(xi + k));
                for (; k <= half; ++k) {
                    yr[base + k] = cmulRe(xr[k], xi[k], hr[base + k], hi[base + k]);
                    yi[base + k] = cmulIm(xr[k], xi[k], hr[base + k], hi[base + k]);
                }
                for (k = half + 1; k + 2 <= Ni_; k += 2)   // X[Ni-k], X[Ni-k-1] by a reversed load; conjugated
                    cmul(base + k, rev2(ld2(xr + Ni_ - k - 1)), zero - rev2(ld2(xi + Ni_ - k - 1)));
                for (; k < Ni_; ++k) {
                    const double ar = xr[Ni_ - k], ai = -xi[Ni_ - k];
                    yr[base + k] = cmulRe(ar, ai, hr[base + k], hi[base + k]);
                    yi[base + k] = cmulIm(ar, ai, hr[base + k], hi[base + k]);
                }
            }
            yr[N_ / 2] = cmulRe(xr[0], xi[0], hr[N_ / 2], hi[N_ / 2]);
            yi[N_ / 2] = cmulIm(xr[0], xi[0], hr[N_ / 2], hi[N_ / 2]);
        }
        const int skip = std::min(st.toDrop, Bo_);   // the leading-delay trim, in bulk
        st.toDrop -= skip;
        const int no = Bo_ - skip;
        fout_.inverseRange(Yr_.data(), Yi_.data(), out, N_ - Bo_ + skip, no);
        std::memmove(st.in.data(), st.in.data() + Bi_, static_cast<size_t>(Ni_ - Bi_) * sizeof(double));
        return static_cast<size_t>(no);
    }

    int L_, N_;
    DftGeometry geo_;
    resampler_fft::RealFft fin_, fout_;
    int Ni_ = 0, Bo_ = 0, Bi_ = 0, trim_ = 0;
    std::vector<double> Hr_, Hi_, Xr_, Xi_, Yr_, Yi_;
    std::vector<Chan> chan_;
};

std::unique_ptr<StageEngine> makeStage(const StageInfo& s, StageDesign&& d, int channels) {
    switch (d.engine) {
        case EngineKind::kOverlapSave:
            return std::make_unique<DftStage>(s, std::move(d), channels);
        case EngineKind::kDensePolyphase:
        case EngineKind::kPureDecimator:
            return std::make_unique<PolyStage>(s, std::move(d), channels);
        case EngineKind::kSymmetricHalfband:
            return std::make_unique<HalfbandStage>(s, std::move(d), channels);
    }
    return nullptr;
}

}  // namespace


// ---------------------------------------------------------------------------------------------------------------------
// 6. The wrapper
// ---------------------------------------------------------------------------------------------------------------------
struct Resampler::Impl {
    Description desc;
    int channels = 1;
    int64_t ratioP = 1, ratioQ = 1;
    std::vector<std::unique_ptr<StageEngine>> stages;
    std::vector<double> inbuf;               // the input slice (kCoreFrames samples)
    std::vector<std::vector<double>> bufs;   // bufs[i]: stage i's output for one call of <= kCoreFrames input samples
    int dftIdx = -1;                         // the FFT stage
    size_t burst = 0;                        // the most final frames one slice can release (a whole FFT block's worth)

    std::vector<float> ringF;                // interleaved queued output of a production (float-ring) handle: the memory a production handle pays
    std::vector<double> ring;                // the same for a handle created with the double face (the core's own precision)
    bool wide = false;                       // true: `ring` is the queue (double face enabled at create); false: `ringF`
    size_t ringFrames = 0, ringHead = 0, ringCount = 0;

    int64_t inTotal = 0;       // frames accepted by process()
    int64_t outProduced = 0;   // post-trim frames produced (delivered + queued), capped at outTarget once flushing
    int64_t outTarget = -1;    // ceil(inTotal * P / Q), fixed by the first flush
    bool flushing = false;     // the FORCER: process() returns 0 while set; only reset() clears it
    int64_t flushSlices = 0;
    int64_t flushSliceBound = 0;
    int64_t dropped = 0;       // INPUT frames: refused for want of ring space, or whose slice lost output (one unit); exported by nativeDroppedFrames
    bool droppedLogged = false;
    int widest = 0;

    template <class Out>
    struct Delivery {
        Out* out;
        int room;      // caller frames still free
        int written;   // caller frames written
    };

    /** Where one channel's final frames of one slice go: the caller's buffer first, then the ring; nothing is ever written
     *  past either, nor past the flush target. */
    template <class Out, class R>
    struct Sink {
        Out* caller;          // first frame of this slice in the caller's buffer, offset to this channel
        R* ring;              // ring base offset to this channel
        size_t stride;        // channels
        size_t callerRoom;    // frames the caller can still take (0 while output is queued ahead of it)
        size_t ringStart;     // ring frame index where this slice's queued frames begin
        size_t ringFrames;
        size_t limit;         // frames this slice may place: min(flush target, callerRoom + ring free)
        size_t cap;           // frames the flush target allows
        size_t j = 0;         // frames placed so far
        size_t lost = 0;      // output frames refused for want of ring space (unreachable under the burst pre-check)

        void append(const double* y, size_t k) {
            const size_t take = j < limit ? std::min(k, limit - j) : 0;
            if (limit < cap && take < k) lost += k - take;
            size_t i = 0;
            if (j < callerRoom) {
                const size_t a = std::min(take, callerRoom - j);
                for (; i < a; ++i) caller[(j + i) * stride] = static_cast<Out>(y[i]);
            }
            for (; i < take; ++i) {
                size_t pos = ringStart + (j + i - callerRoom);
                if (pos >= ringFrames) pos -= ringFrames;
                ring[pos * stride] = static_cast<R>(y[i]);
            }
            j += take;
        }
    };

    size_t ringFree() const { return ringFrames - ringCount; }

    template <class R>
    R* ringData() {
        if constexpr (std::is_same_v<R, double>) return ring.data();
        else return ringF.data();
    }

    /** Moves queued frames to the caller while it has room (narrowing to the caller's sample type exactly as the sink does). */
    template <class Out, class R>
    void drainRing(Delivery<Out>& d) {
        const size_t C = static_cast<size_t>(channels);
        while (ringCount > 0 && d.room > 0) {
            const size_t k = std::min({ringCount, static_cast<size_t>(d.room), ringFrames - ringHead});
            Out* dst = d.out + static_cast<size_t>(d.written) * C;
            const R* src = ringData<R>() + ringHead * C;
            if constexpr (std::is_same_v<Out, R>) {
                std::memcpy(dst, src, k * C * sizeof(Out));
            } else {
                for (size_t i = 0; i < k * C; ++i) dst[i] = static_cast<Out>(src[i]);
            }
            ringHead += k;
            if (ringHead == ringFrames) ringHead = 0;
            ringCount -= k;
            d.room -= static_cast<int>(k);
            d.written += static_cast<int>(k);
        }
    }

    /** The most final frames the next slice of n input frames can release: a whole block's worth when the FFT stage may
     *  complete a block in it, else none (every other stage is prompt). Conservative where stages precede the FFT stage. */
    size_t sliceBound(int n) const {
        if (dftIdx < 0) return static_cast<size_t>(n);
        size_t into = static_cast<size_t>(n);
        for (int i = 0; i < dftIdx; ++i) into = stageMaxOut(desc.stages[static_cast<size_t>(i)], into);
        return into >= static_cast<size_t>(stages[static_cast<size_t>(dftIdx)]->blockInputRemaining()) ? burst : 0;
    }

    /** Feeds n samples to stage si of channel c in calls of at most kCoreFrames, forwarding each call's output downstream. */
    template <class Out, class R>
    void feed(int c, size_t si, const double* in, size_t n, Sink<Out, R>& sink) {
        if (si >= stages.size()) {
            sink.append(in, n);
            return;
        }
        for (size_t off = 0; off < n; off += kCoreFrames) {
            const size_t cnt = std::min<size_t>(kCoreFrames, n - off);
            if (static_cast<int>(cnt) > widest) widest = static_cast<int>(cnt);
            const size_t m = stages[si]->process(c, in + off, cnt, bufs[si].data());
            if (m > 0) feed(c, si + 1, bufs[si].data(), m, sink);
        }
    }

    /** One slice of n <= kCoreFrames frames (zeros when `in` is null) through every channel's chain. The caller guarantees
     *  ringFree() >= sliceBound(n). */
    template <class In, class Out, class R>
    void runSlice(const In* in, int n, Delivery<Out>& d) {
        const size_t C = static_cast<size_t>(channels);
        const size_t cap = outTarget >= 0 ? static_cast<size_t>(std::max<int64_t>(outTarget - outProduced, 0)) : std::numeric_limits<size_t>::max();
        const size_t callerRoom = ringCount == 0 ? static_cast<size_t>(d.room) : 0;
        const size_t ringStart = (ringHead + ringCount) % ringFrames;
        const size_t limit = std::min(cap, callerRoom + ringFree());
        size_t m = 0;
        bool lostOutput = false;
        for (size_t c = 0; c < C; ++c) {
            double* x = inbuf.data();
            if (in) {
                for (int i = 0; i < n; ++i) x[i] = static_cast<double>(in[static_cast<size_t>(i) * C + c]);
            } else {
                std::fill(x, x + n, 0.0);
            }
            Sink<Out, R> sink{d.out + static_cast<size_t>(d.written) * C + c, ringData<R>() + c, C, callerRoom, ringStart, ringFrames, limit, cap};
            feed(static_cast<int>(c), 0, x, static_cast<size_t>(n), sink);
            if (c == 0) m = sink.j;
            if (sink.lost > 0) lostOutput = true;
        }
        if (lostOutput) dropped += n;   // the slice's n input frames, once (not per channel, not in output frames)
        const size_t toCaller = std::min(m, callerRoom);
        ringCount += m - toCaller;
        d.written += static_cast<int>(toCaller);
        d.room -= static_cast<int>(toCaller);
        outProduced += static_cast<int64_t>(m);
    }

    /** The one core path behind both faces (float process / double processDouble): widens In to double on input, narrows the
     *  core's double output to Out on delivery. */
    template <class In, class Out, class R>
    int processT(const In* input, int inputFrames, Out* output, int maxOutputFrames);
    template <class Out, class R>
    int flushT(Out* output, int maxOutputFrames);
};

Resampler::Resampler(std::unique_ptr<Impl> impl) : impl_(std::move(impl)) {}
Resampler::~Resampler() = default;

// The whole of create is guarded (a function-try-block): describe, the stage constructors and every vector growth may throw, and
// nothing may leave this frame (it is called from extern "C" JNI entries). A non-finite table is typed; anything else, including
// bad_alloc, is kOutOfMemory.
Resampler* Resampler::create(int src, int tgt, int channels, int mode, Status* status, bool doubleFace) try {
    Status local = Status::kOk;
    Status& st = status ? *status : local;
    auto impl = std::unique_ptr<Impl>(new (std::nothrow) Impl());
    if (!impl) {
        st = Status::kOutOfMemory;
        return nullptr;
    }
    st = describe(src, tgt, mode, channels, &impl->desc, doubleFace);
    if (st != Status::kOk) {
        LOGE("Refused: %d -> %d Hz, %d ch, mode %d: status %d (working set %llu of %llu bytes; build peak %llu of %llu bytes)", src, tgt, channels, mode,
             static_cast<int>(st), static_cast<unsigned long long>(impl->desc.workingSetBytes),
             static_cast<unsigned long long>(kWorkingSetCeilingBytes), static_cast<unsigned long long>(impl->desc.peakBuildBytes),
             static_cast<unsigned long long>(kBuildPeakCeilingBytes));
        return nullptr;
    }
    {
        Impl& m = *impl;
        m.channels = channels;
        m.ratioP = m.desc.ratioP;
        m.ratioQ = m.desc.ratioQ;
        Policy pol;
        policyFor(mode, &pol);   // describe() accepted the mode
        for (const StageInfo& s : m.desc.stages) m.stages.push_back(makeStage(s, designStage(s, pol, false), channels));
        m.inbuf.assign(kCoreFrames, 0.0);
        for (const StageInfo& s : m.desc.stages) m.bufs.emplace_back(stageMaxOut(s, kCoreFrames), 0.0);
        m.dftIdx = dftIndex(m.desc.stages);
        m.burst = burstFrames(m.desc.stages);
        m.ringFrames = ringFramesFor(m.burst, ringSlackFrames(m.desc.stages, m.ratioP, m.ratioQ));
        m.wide = doubleFace;
        if (doubleFace) m.ring.assign(m.ringFrames * static_cast<size_t>(channels), 0.0);
        else m.ringF.assign(m.ringFrames * static_cast<size_t>(channels), 0.0f);
        const double latency = m.desc.groupDelaySourceFrames + m.desc.blockLatencySourceFrames;
        m.flushSliceBound = static_cast<int64_t>(std::ceil((latency + 4.0 * kCoreFrames) / kCoreFrames)) + 8;
    }
    LOGI("Created: %d -> %d Hz, %d ch, mode %d, %zu stages, %llu table bytes, %llu working-set bytes", src, tgt, channels, mode,
         impl->desc.stages.size(), static_cast<unsigned long long>(impl->desc.tableBytes),
         static_cast<unsigned long long>(impl->desc.workingSetBytes));
    Resampler* r = new (std::nothrow) Resampler(std::move(impl));
    if (!r) st = Status::kOutOfMemory;
    return r;
} catch (const NonFiniteTable&) {
    if (status) *status = Status::kNonFiniteTable;
    LOGE("Refused: %d -> %d Hz, %d ch, mode %d: a synthesised table is not finite", src, tgt, channels, mode);
    return nullptr;
} catch (...) {
    if (status) *status = Status::kOutOfMemory;
    return nullptr;
}

template <class In, class Out, class R>
int Resampler::Impl::processT(const In* input, int inputFrames, Out* output, int maxOutputFrames) {
    Impl& m = *this;
    if (m.flushing || inputFrames < 0 || maxOutputFrames < 0) return 0;
    if (inputFrames > 0 && input == nullptr) return 0;
    if (maxOutputFrames > 0 && output == nullptr) return 0;
    Delivery<Out> d{output, maxOutputFrames, 0};
    m.drainRing<Out, R>(d);
    const size_t C = static_cast<size_t>(m.channels);
    for (int64_t pos = 0; pos < inputFrames; pos += kCoreFrames) {   // 64-bit: pos + kCoreFrames must not overflow near INT_MAX
        const int n = static_cast<int>(std::min<int64_t>(kCoreFrames, inputFrames - pos));
        const size_t bound = m.sliceBound(n);
        if (m.ringFree() < bound) {
            m.drainRing<Out, R>(d);
            if (m.ringFree() < bound) {   // a caller that never drains: refuse the rest rather than overrun or allocate
                m.dropped += inputFrames - pos;
                if (!m.droppedLogged) {
                    m.droppedLogged = true;
                    LOGE("Output ring full: %lld input frames refused (the undelivered output exceeded the ring's slack)", static_cast<long long>(inputFrames - pos));
                }
                break;
            }
        }
        m.runSlice<In, Out, R>(input + static_cast<size_t>(pos) * C, n, d);
        m.inTotal += n;
    }
    return d.written;
}

template <class Out, class R>
int Resampler::Impl::flushT(Out* output, int maxOutputFrames) {
    Impl& m = *this;
    if (!m.flushing) {
        m.flushing = true;
        // ceil(inTotal * P / Q) without a 128-bit intermediate: (rem * P) < Q * P <= 1e16
        const int64_t whole = m.inTotal / m.ratioQ, rem = m.inTotal % m.ratioQ;
        m.outTarget = whole * m.ratioP + (rem * m.ratioP + m.ratioQ - 1) / m.ratioQ;
    }
    if (maxOutputFrames <= 0 || output == nullptr) return 0;
    Delivery<Out> d{output, maxOutputFrames, 0};
    m.drainRing<Out, R>(d);
    while (d.room > 0 && m.outProduced < m.outTarget) {
        if (m.flushSlices >= m.flushSliceBound) {   // finite by construction: a stage that never reaches the target is cut here
            m.outTarget = m.outProduced;
            break;
        }
        if (m.ringFree() < m.sliceBound(kCoreFrames)) break;
        m.runSlice<double, Out, R>(static_cast<const double*>(nullptr), kCoreFrames, d);
        ++m.flushSlices;
    }
    return d.written;
}

int Resampler::process(const float* input, int inputFrames, float* output, int maxOutputFrames) {
    return impl_->wide ? impl_->processT<float, float, double>(input, inputFrames, output, maxOutputFrames)
                       : impl_->processT<float, float, float>(input, inputFrames, output, maxOutputFrames);
}

int Resampler::processDouble(const double* input, int inputFrames, double* output, int maxOutputFrames) {
    if (!impl_->wide) return kDoubleFaceNotEnabled;   // a float-ring handle: loud, never a silent narrowing
    return impl_->processT<double, double, double>(input, inputFrames, output, maxOutputFrames);
}

int Resampler::flush(float* output, int maxOutputFrames) {
    return impl_->wide ? impl_->flushT<float, double>(output, maxOutputFrames) : impl_->flushT<float, float>(output, maxOutputFrames);
}

int Resampler::flushDouble(double* output, int maxOutputFrames) {
    if (!impl_->wide) return kDoubleFaceNotEnabled;
    return impl_->flushT<double, double>(output, maxOutputFrames);
}

void Resampler::reset() {
    Impl& m = *impl_;
    for (auto& s : m.stages) s->reset();
    std::fill(m.inbuf.begin(), m.inbuf.end(), 0.0);
    for (auto& b : m.bufs) std::fill(b.begin(), b.end(), 0.0);
    std::fill(m.ring.begin(), m.ring.end(), 0.0);
    std::fill(m.ringF.begin(), m.ringF.end(), 0.0f);
    m.ringHead = m.ringCount = 0;
    m.inTotal = m.outProduced = 0;
    m.outTarget = -1;
    m.flushing = false;
    m.flushSlices = 0;
    m.dropped = 0;
    m.droppedLogged = false;
    m.widest = 0;
}

namespace {
/** One stage's taps by the mode's design policy, from a finished description (designTaps' body). */
Status stageTapsOf(const Description& d, int stageIndex, bool linearTwin, std::vector<double>* taps) try {
    if (!taps || stageIndex < 0 || static_cast<size_t>(stageIndex) >= d.stages.size()) return Status::kInvalidArgument;
    Policy pol;
    if (!policyFor(d.mode, &pol)) return Status::kInvalidArgument;
    const StageInfo& si = d.stages[static_cast<size_t>(stageIndex)];
    *taps = designStage(si, pol, linearTwin).taps;
    // ONE TRUTH: exactly describe's `taps`. The engine's odd prototype drops the last tap of an even lp * p; that tap is a zero pad
    // there, so restoring it here changes no response.
    if (taps->size() < static_cast<size_t>(si.taps)) taps->resize(static_cast<size_t>(si.taps), 0.0);
    return Status::kOk;
} catch (const NonFiniteTable&) {
    return Status::kNonFiniteTable;
} catch (...) {
    return Status::kOutOfMemory;
}
}  // namespace

Status designTaps(int src, int tgt, int mode, int stageIndex, bool linearTwin, std::vector<double>* taps) {
    Description d;
    const Status st = describe(src, tgt, mode, 1, &d);
    if (st != Status::kOk) return st;
    return stageTapsOf(d, stageIndex, linearTwin, taps);
}

int Resampler::channels() const { return impl_->channels; }
int Resampler::sourceRate() const { return impl_->desc.src; }
int Resampler::targetRate() const { return impl_->desc.tgt; }
int Resampler::mode() const { return impl_->desc.mode; }
const Description& Resampler::description() const { return impl_->desc; }
double Resampler::passbandEdge() const { return impl_->desc.passbandEdge; }
int Resampler::widestCoreCall() const { return impl_->widest; }
int64_t Resampler::droppedFrames() const { return impl_->dropped; }
bool Resampler::flushing() const { return impl_->flushing; }

uint64_t Resampler::measuredWorkingSetBytes() const {
    const Impl& m = *impl_;
    uint64_t b = kFixedOverheadBytes + m.ring.capacity() * sizeof(double) + m.ringF.capacity() * sizeof(float) + m.inbuf.capacity() * sizeof(double);
    for (const auto& s : m.stages) b += s->allocatedBytes();
    for (const auto& v : m.bufs) b += v.capacity() * sizeof(double);
    return b;
}

}  // namespace voxmachina::resampler_cascade
