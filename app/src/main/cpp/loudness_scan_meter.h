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

#pragma once

#include <cstdint>
#include <vector>

#include "deep_simd.h"

#if defined(__FAST_MATH__) || (defined(__FINITE_MATH_ONLY__) && __FINITE_MATH_ONLY__) || defined(__ARM_FP_FAST)
#error "loudness_scan_meter.h is held bit-for-bit to the Kotlin meter: build with -ffp-contract=off -fno-fast-math, never -ffast-math (or -ffinite-math-only, -funsafe-math-optimizations)"
#endif

/**
 * The loudness scan's per-frame accumulation, native.
 *
 * A port, in the same expression order, of the per-frame work of the Kotlin meter the scan runs with the low band on
 * (LoudnessAccumulator.accumulate; LowBandScanSeries.process, finishFrame and frameEnergy; SubOctaveSynthesiser with its
 * PhaseHalvingDivider; PunchFollower; the Direct Form I section and the BS.1770-5 Annex 2 true-peak interpolator of AssayFilters.kt).
 * It produces RAW LINEAR STATE only: per retired gating block its frames seen, its per-channel K-weighted sums of squares and its
 * channel-summed series sums, as accumulated; at end of stream the still-open blocks, oldest first; and the linear peaks. The Kotlin
 * meter scores, gates and finishes that state through its own code (every log10 but PunchFollower's, the divisions by framesSeen,
 * the sort and the corner choice stay in Kotlin). It is held to a permanent bit-for-bit equality with the Kotlin meter.
 *
 * NUMERIC CONTRACT: compiled with RESAMPLER_CASCADE_COMPILE_OPTIONS (-ffp-contract=off -fno-fast-math) and `#pragma clang fp
 * contract(off)`. Arithmetic is + - * /, sqrt and abs, and the one log10 of PunchFollower's `d`. Channel pairs run in the v2d of
 * deep_simd.h with lane-wise + - * only (never vfma, cmulRe/cmulIm or std::fma); an odd remaining channel runs scalar; every
 * cross-channel sum adds channel by channel, in channel order, from 0.0. Every value is designed in Kotlin and handed over at
 * create; nothing here designs a filter. Nothing allocates after construction.
 *
 * Only rates above 6000 Hz reach this meter (the upper band exists and the punch follower decimates); the Kotlin meter covers the
 * rest, so a design without the upper band or the anti-alias stage is refused at create.
 */
namespace voxmachina::loudness_scan {

/** One Direct Form I section, a0 normalised to 1 (AssayBiquadCoefficients). */
struct Section {
    double b0, b1, b2, a1, a2;
};

/** The filters, in the order the design hands their section lists over (each the same design on every channel). */
enum Filter : int {
    kKWeighting = 0,        // the high shelf then the high-pass (LoudnessAccumulator)
    kLevelLowPass = 1,      // B_t's low-pass
    kBand0 = 2,             // the nine third-octave bands, kBand0 + b
    kOnePole = 11,          // LP1
    kShelfOfLevel = 12,     // LP1 on LP2(x)
    kShelfOfLoudness = 13,  // LP1 on K(x)
    kUpperPass = 14,        // HP1 on x
    kUpperOfLoudness = 15,  // HP1 on K(x)
    kSynthSource0 = 16,     // per admissible corner: the source band-pass,
    kSynthBranchI0 = 20,    //   the I all-pass branch,
    kSynthBranchQ0 = 24,    //   the Q all-pass branch,
    kSynthPost0 = 28,       //   the post-filter
    kSynthBand0 = 32,       // the ten synthesis bands, in series order
    kShapingLoudness = 42,  // K(s)
    kPunchBand = 43,        // the follower's band-pass (on the channel mean)
    kPunchAntiAlias = 44,   // the follower's anti-alias low-pass
    kFilterCount = 45,
};

constexpr int kBands = 9;
constexpr int kCorners = 4;           // TemperedConstants.ADMISSIBLE_CORNERS_HZ
constexpr int kSynthesisSeries = 10;  // LowBandScanSeries.SYNTHESIS_SERIES
constexpr int kSeries = 31;           // LowBandScanSeries.SERIES
constexpr int kPhases = 4;
constexpr int kTapsPerPhase = 12;
constexpr int kPeaks = 1 + 3 + kCorners;  // the true peak, then LowBandScanSeries.ownPeaks()' layout
constexpr int kPunchValues = 10;

// The frame-energy indices of LowBandScanSeries.
constexpr int kShelfLowCross = 10;
constexpr int kShelfLowPower = 11;
constexpr int kShelfLoudnessCross = 12;
constexpr int kShelfLoudnessPower = 13;
constexpr int kSynthesisBase = 14;
constexpr int kShapingLoudnessCross = 24;
constexpr int kShapingShelfLoudnessCross = 25;
constexpr int kShapingLoudnessPower = 26;
constexpr int kUpperLoudnessCross = 27;
constexpr int kUpperShelfLoudnessCross = 28;
constexpr int kUpperShapingLoudnessCross = 29;
constexpr int kUpperLoudnessPower = 30;

// The punch values' order in Design::punch (PunchFollower's).
constexpr int kInverseDecimation = 0;
constexpr int kAttackFast = 1;
constexpr int kReleaseFast = 2;
constexpr int kAttackSlow = 3;
constexpr int kReleaseSlow = 4;
constexpr int kSmoother = 5;
constexpr int kGateLinear = 6;
constexpr int kFastFloor = 7;
constexpr int kSlowFloor = 8;
constexpr int kDMax = 9;

/** Everything the meter runs on, designed in Kotlin. Validated by the constructor (std::invalid_argument). */
struct Design {
    int channels = 0;
    int maxSliceFrames = 0;
    int blockFrames = 0;
    int hopFrames = 0;
    int ringCapacity = 0;
    int maxRetiredPerSlice = 0;
    int decimation = 0;
    int sectionCounts[kFilterCount] = {};
    std::vector<Section> sections;  // every filter's sections, in Filter order
    double truePeakPhases[kPhases][kTapsPerPhase] = {};
    int synthesisBandsBelow[kCorners] = {};
    double punch[kPunchValues] = {};
};

/** Lane traits: N = 2 is a channel pair in one v2d, N = 1 a scalar channel. */
template <int N> struct Lanes;
template <> struct Lanes<1> {
    using V = double;
    static double get(V v, int) { return v; }
    static V splat(double d) { return d; }
    static V load(const float* p) { return static_cast<double>(p[0]); }
    static V make(const double* p) { return p[0]; }
};
template <> struct Lanes<2> {
    using V = voxmachina::deep_simd::v2d;
    static double get(V v, int lane) { return v[lane]; }
    static V splat(double d) { return V{d, d}; }
    static V load(const float* p) { return V{static_cast<double>(p[0]), static_cast<double>(p[1])}; }
    static V make(const double* p) { return V{p[0], p[1]}; }
};

/** One group's per-channel state (N channels), every filter's in its own lanes. */
template <int N> struct Group {
    using V = typename Lanes<N>::V;
    int first = 0;                                 // the group's first channel
    std::vector<V> state;                          // x1, x2, y1, y2 per section, sections in Filter order
    V rawPeakHistory[2 * kTapsPerPhase] = {};      // the three true-peak interpolators' twice-stored histories
    V onePolePeakHistory[2 * kTapsPerPhase] = {};
    V shapingPeakHistory[2 * kTapsPerPhase] = {};
    int rawPeakNewest = 0, onePolePeakNewest = 0, shapingPeakNewest = 0;
    double sign[kCorners][N] = {};                 // the dividers' s, per corner and lane
    bool previousQNegative[kCorners][N] = {};
    V k = {}, lp1 = {}, shelfK = {}, upperK = {};  // the frame's K(x), LP1(x), K(LP1 x), K(HP1 x)
};

class LoudnessScanMeter {
public:
    explicit LoudnessScanMeter(Design design);

    LoudnessScanMeter(const LoudnessScanMeter&) = delete;
    LoudnessScanMeter& operator=(const LoudnessScanMeter&) = delete;

    const Design& design() const { return design_; }

    /** The handle-owned input buffer, maxSliceFrames x channels floats: the slice is copied here, then process() reads it. */
    float* input() { return input_.data(); }

    /**
     * Fold the first frameCount interleaved frames of input() in. Returns how many blocks retired, their state in
     * retiredFramesSeen(), retiredKSums() (x channels) and retiredSeriesSums() (x kSeries), in retire order. Throws
     * std::invalid_argument for a slice over maxSliceFrames, std::logic_error if the ring or the retire room would be overrun.
     */
    int process(int frameCount);

    const int* retiredFramesSeen() const { return retiredFramesSeen_.data(); }
    const double* retiredKSums() const { return retiredKSums_.data(); }
    const double* retiredSeriesSums() const { return retiredSeriesSums_.data(); }

    /**
     * The end-of-stream state, the accumulation unchanged by the call: the open blocks oldest first into openFramesSeen()
     * (ringCapacity), openKSums() (ringCapacity x channels) and openSeriesSums() (ringCapacity x kSeries), and the linear peaks
     * into peaks() (kPeaks). Returns the open count.
     */
    int finish();

    const int* openFramesSeen() const { return openFramesSeen_.data(); }
    const double* openKSums() const { return openKSums_.data(); }
    const double* openSeriesSums() const { return openSeriesSums_.data(); }
    const double* peaks() const { return peaks_; }

private:
    template <int N> void processGroup(Group<N>& g, const float* frame);
    template <int N> void finishGroup(Group<N>& g, double d);
    template <int N> void initGroup(Group<N>& g, int first);
    void processFrame(const float* frame);
    double punchProcess(double mean);
    void openBlock();

    const Section* sections(int filter) const { return design_.sections.data() + sectionOffset_[filter]; }

    Design design_;
    int sectionOffset_[kFilterCount] = {};
    int totalSections_ = 0;
    std::vector<float> input_;

    std::vector<Group<2>> pairs_;
    std::vector<Group<1>> odd_;  // empty, or the one odd channel

    // The punch follower (on the channel mean, scalar).
    std::vector<double> punchBandState_;
    std::vector<double> punchAntiAliasState_;
    double fast_ = 0.0, slow_ = 0.0, smoothed_ = 0.0, previous_ = 0.0, current_ = 0.0;
    bool seedSlow_ = true;
    int phase_ = 0;

    // The frame's energies and channel sum.
    double frameEnergy_[kSeries] = {};
    double frameSum_ = 0.0;

    // The gating-block ring.
    std::vector<double> slotSumSquares_;
    std::vector<double> slotSeriesSums_;
    std::vector<int> slotFramesSeen_;
    int ringHead_ = 0;
    int openCount_ = 0;
    int framesUntilOpen_ = 0;

    // This slice's retired blocks.
    std::vector<int> retiredFramesSeen_;
    std::vector<double> retiredKSums_;
    std::vector<double> retiredSeriesSums_;
    int retiredCount_ = 0;

    // The linear peaks.
    double truePeak_ = 0.0;
    double onePolePeak_ = 0.0;
    double shapingPeak_ = 0.0;
    double upperPeak_ = 0.0;
    double sourceEnvelopePeak_[kCorners] = {};

    // finish()'s output room.
    std::vector<int> openFramesSeen_;
    std::vector<double> openKSums_;
    std::vector<double> openSeriesSums_;
    double peaks_[kPeaks] = {};
};

}  // namespace voxmachina::loudness_scan
