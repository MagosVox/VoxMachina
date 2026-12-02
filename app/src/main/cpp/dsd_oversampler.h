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

#include <cstddef>
#include <cstdint>
#include <memory>
#include <vector>

/**
 * Multistage interpolation chain from a PCM source rate to a DSD bit rate.
 * float64 throughout.
 *
 * The chain is ONE designed object (the existing 64-phase polyphase resampler
 * is not used: it truncates to the nearest phase, which is not acceptable in
 * front of a modulator):
 *
 *   44.1 kHz family  S = 44100 * 2^i   (i = -2..4)   ->  m x2 stages: stage 0 a general
 *                                                         linear-phase FIR (stored taps),
 *                                                         stages 1..m-1 halfbands
 *   48   kHz family  S = 48000 * 2^i   (i = -2..4)   ->  exact 147/80 polyphase
 *                                                         (48000 -> 88200 -> ...)
 *                                                         then m halfband x2 stages
 *
 * There are no 48 kHz-based DSD rates: every target is 44100 * 64 * 2^j.
 * The 48 kHz family therefore needs a rational conversion; it is exact (integer
 * phase accumulator, 147 phases, no phase truncation, no drift).
 *
 * Filters (Kaiser-windowed, designed by tools/dsd_filter_design.py
 * --emit-tables into dsd_modulator_tables.h; the 147/80 prototype and the
 * halfband taps are rebuilt at create() from the generated rows with the same
 * formulas, the stage-0 FIR is stored as %.17g literals):
 *   - 44.1 kHz family stage 0: a 681-tap linear-phase x2 FIR at the
 *     88.2 kHz output rate, its transition placed where libsoxr VHQ's lies
 *     (carried top octave at or above soxr's gain, mirror images at or below
 *     soxr's); the taps are stored, so this family needs no libm at create();
 *   - the 147/80 prototype (48 kHz family): 330 taps per phase, cutoff
 *     kRationalCut x the source Nyquist, the same placement logic;
 *   - every later halfband stage is sized to the ABSOLUTE stopband start of
 *     the stage in front of it (kStage0StopEdgeHz44 / kRationalStopEdgeHz): stopband
 *     >= kTailStopAttenDb and passband deviation <= kTailPassRippleDb over the stage's
 *     own content band, measured on the bench from the as-built taps (never sized
 *     to the content edge alone: that left whole-chain images at -100 dB).
 * No stage is cheaper than its figures allow: the length of each stage is the
 * smallest that meets them, never shorter (a shorter filter would ring or
 * leak images into the band).
 *
 * Streaming contract: process() takes up to chunkFrames() source samples of ONE
 * channel and returns the interpolated samples for them. All buffers are
 * allocated at construction; process() performs no allocation.
 */

namespace voxmachina {

/** Immutable coefficient set, shared by every channel of one modulator. */
class DsdInterpolationPlan {
public:
    /** What a (source, target) pair resolves to; computed without building any filter. */
    struct Shape {
        bool rational = false;           // exact 147/80 front end present (48 kHz family)
        int halfbandStages = 0;          // halfband x2 stages after the optional front end
        double groupDelaySeconds = 0.0;  // sum of the stage group delays
        size_t tailFlushFrames = 0;      // zero source frames that flush the chain (2 x group delay + 2)
    };

    /**
     * Pure and allocation-free: true when sourceRateHz is 44100/48000 * 2^i (i in -2..4) AND
     * targetRateHz is reachable from it by the optional 147/80 stage plus x2 stages. Fills
     * `shape` (when non-null) with what Create() would build. Create() is built on this
     * same function, so admission and construction cannot disagree.
     */
    static bool Inspect(uint32_t sourceRateHz, uint32_t targetRateHz, Shape* shape);
    static bool Supports(uint32_t sourceRateHz, uint32_t targetRateHz) { return Inspect(sourceRateHz, targetRateHz, nullptr); }

    /** Null exactly when Supports() is false. Builds the coefficient set (allocates). */
    static std::shared_ptr<const DsdInterpolationPlan> Create(uint32_t sourceRateHz, uint32_t targetRateHz);

    uint32_t sourceRateHz() const { return sourceRateHz_; }
    uint32_t targetRateHz() const { return targetRateHz_; }
    bool hasRationalFrontEnd() const { return rational_; }
    /** Number of x2 stages after the (optional) rational front end (in the 44.1 kHz family stage 0 is the general FIR). */
    int halfbandStageCount() const { return static_cast<int>(stages_.size()); }
    /** Taps per x2 stage (halfband 4K+3; the 44.1 kHz family's general FIR stage 0: 2M+1); index = stage position. */
    int halfbandLength(int stage) const {
        const Stage& st = stages_[static_cast<size_t>(stage)];
        return st.kind == 1 ? 2 * st.m + 1 : 4 * st.k + 3;
    }
    /** Taps per polyphase phase of the 147/80 front end (0 when absent). */
    int rationalTapsPerPhase() const { return rationalLp_; }

    /** Maximum source frames per process() call. */
    size_t chunkFrames() const { return chunkFrames_; }
    /** Upper bound on output samples process() can write for one chunk. */
    size_t maxOutputSamples() const { return maxOutputSamples_; }
    /** Upper bound on output samples for n source frames (n <= chunkFrames()). */
    size_t outputBound(size_t n) const;

    /** Sum of the stage group delays, in seconds. */
    double groupDelaySeconds() const { return groupDelaySeconds_; }
    /** Zero source frames that flush the chain's whole memory (2 x group delay + 2). */
    size_t tailFlushFrames() const;

    /** Test/design hook: the as-built 147/80 prototype (length 147 * taps/phase, sum 147). Empty when absent. */
    std::vector<double> rationalPrototype() const;
    /** Test/design hook: the as-built odd-offset halfband taps c_j of a stage (1 + 2*sum(c) == 2). Empty for a general FIR stage. */
    std::vector<double> halfbandTaps(int stage) const { return stages_[static_cast<size_t>(stage)].c; }
    /** True when stage `stage` is the general linear-phase FIR (44.1 kHz family stage 0), not a halfband. */
    bool stageIsGeneralFir(int stage) const { return stages_[static_cast<size_t>(stage)].kind == 1; }
    /** Test/design hook: the as-built FULL symmetric taps (2M+1, DC gain 2) of a general FIR stage; empty for a halfband. */
    std::vector<double> generalFirTaps(int stage) const;

    /** Kaiser I0 (series), shared with the filter design. */
    static double BesselI0(double x);

private:
    friend class DsdOversampler;
    struct Stage {
        int kind = 0;              // 0 halfband (taps at odd offsets), 1 general linear-phase x2 FIR (44.1 kHz family stage 0)
        int k = 0;                 // halfband: taps at odd offsets 1,3,..,2k+1
        std::vector<double> c;     // halfband: k+1 coefficients
        int m = 0;                 // general FIR: N = 2m+1 taps, DC gain 2
        int p0 = 0, p1 = 0;        // general FIR: symmetric pairs in the even / odd polyphase branch
        bool hasCtr0 = false, hasCtr1 = false;
        double ctr0 = 0.0, ctr1 = 0.0;
        std::vector<double> c0, c1;  // general FIR: branch taps h[2k] / h[2k+1] (left half, mirrored by the pre-add)
        size_t history = 0;        // halfband 2k+1 ; general FIR m+1
        size_t maxInput = 0;       // samples entering this stage per chunk
    };

    DsdInterpolationPlan() = default;

    uint32_t sourceRateHz_ = 0;
    uint32_t targetRateHz_ = 0;
    bool rational_ = false;
    int rationalLp_ = 0;
    double rationalBeta_ = 0.0;
    std::vector<double> rationalPhases_;   // [phase r][j], j oldest->newest; kRationalP * Lp
    std::vector<Stage> stages_;
    size_t chunkFrames_ = 1;
    size_t maxOutputSamples_ = 0;
    double groupDelaySeconds_ = 0.0;
    size_t tailFlushFrames_ = 0;
};

/** One channel's streaming state over a shared plan. */
class DsdOversampler {
public:
    explicit DsdOversampler(std::shared_ptr<const DsdInterpolationPlan> plan);

    /**
     * Interpolate n (<= plan.chunkFrames()) source samples into out.
     * @return number of samples written (<= plan.outputBound(n)).
     */
    size_t process(const double* in, size_t n, double* out);

    /** Restore the settled zero state: empty histories, rational phase 0. */
    void reset();

private:
    std::shared_ptr<const DsdInterpolationPlan> plan_;
    std::vector<double> ratBuf_;                 // (Lp-1) history + chunk
    int ratPhase_ = 0;
    std::vector<std::vector<double>> stageBuf_;  // per stage: history + input
};

}  // namespace voxmachina
