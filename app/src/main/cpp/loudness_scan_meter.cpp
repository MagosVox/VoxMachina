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

#include "loudness_scan_meter.h"

#include <cmath>
#include <cstdint>
#include <stdexcept>
#include <utility>

// Held bit-for-bit to the Kotlin meter: nothing is fused, reassociated or flushed. The guard sees what the
// compiler announces (dsd_decimator.cpp's guard, the same three macros); the flag site (RESAMPLER_CASCADE_COMPILE_OPTIONS) is the guard for
// the rest.
#if defined(__FAST_MATH__) || (defined(__FINITE_MATH_ONLY__) && __FINITE_MATH_ONLY__) || defined(__ARM_FP_FAST)
#error "loudness_scan_meter.cpp is held bit-for-bit to the Kotlin meter: build with -ffp-contract=off -fno-fast-math, never -ffast-math (or -ffinite-math-only, -funsafe-math-optimizations)"
#endif
#if defined(__clang__)
#pragma clang fp contract(off)
#endif

namespace voxmachina::loudness_scan {

namespace {

// ---- Kotlin's semantics, copied literally (the one helper set; never std::max, std::fmax or std::clamp) ----
//
// kotlin.math.max(Double, Double) is java.lang.Math.max: NaN if either is NaN (the first if both), and +0.0 over -0.0.
inline double kotlinMax(double a, double b) {
    if (a != a) return a;
    if (a == 0.0 && b == 0.0 && std::signbit(a)) return b;
    return (a >= b) ? a : b;
}

// kotlin.math.abs(Double) is java.lang.Math.abs; this clears the sign bit (fabs). The two agree on every value but a NaN, whose sign
// bit java.lang.Math.abs may keep where its library form (a <= 0.0 ? 0.0 - a : a) runs rather than an intrinsic.
inline double kotlinAbs(double a) { return std::fabs(a); }

// Double.coerceIn(min, max) from the Kotlin standard library: below min gives min, above max gives max, anything else (NaN, -0.0
// against a 0.0 minimum) is returned unchanged. min <= max is checked at create.
inline double kotlinCoerceIn(double v, double minimum, double maximum) {
    if (v < minimum) return minimum;
    if (v > maximum) return maximum;
    return v;
}

// One cascade of Direct Form I sections over a lane group (AssayBiquad.process, AssayCascade.process):
// y = b0*x + b1*x1 + b2*x2 - a1*y1 - a2*y2, left to right, every term kept (a zero coefficient times an Inf state is NaN in Kotlin too).
template <int N>
inline typename Lanes<N>::V cascade(const Section* sec, int count, typename Lanes<N>::V* st, typename Lanes<N>::V x) {
    using L = Lanes<N>;
    for (int i = 0; i < count; ++i) {
        const Section& c = sec[i];
        typename L::V* s = st + 4 * i;
        const typename L::V y = L::splat(c.b0) * x + L::splat(c.b1) * s[0] + L::splat(c.b2) * s[1] - L::splat(c.a1) * s[2] - L::splat(c.a2) * s[3];
        s[1] = s[0];
        s[0] = x;
        s[3] = s[2];
        s[2] = y;
        x = y;
    }
    return x;
}

// Adds each lane of t to e in lane (channel) order: frameEnergy[s] += term, channel by channel.
template <int N>
inline void addLanes(double& e, typename Lanes<N>::V t) {
    for (int l = 0; l < N; ++l) e += Lanes<N>::get(t, l);
}

// TruePeakInterpolator.push over a lane group: the history stored twice over, the sample's own magnitude, then each phase's twelve taps
// from 0.0 (acc += phase[tap] * history[newest + tap]); peaks[lane] is the largest magnitude, a NaN never replacing it.
template <int N>
inline void pushTruePeak(const double (&phases)[kPhases][kTapsPerPhase], typename Lanes<N>::V* history, int& newest,
                         typename Lanes<N>::V x, double* peaks) {
    using L = Lanes<N>;
    newest = (newest == 0) ? kTapsPerPhase - 1 : newest - 1;
    history[newest] = x;
    history[newest + kTapsPerPhase] = x;
    for (int l = 0; l < N; ++l) peaks[l] = kotlinAbs(L::get(x, l));
    const typename L::V* h = history + newest;
    for (int p = 0; p < kPhases; ++p) {
        const double* phase = phases[p];
        typename L::V acc = L::splat(0.0);
        for (int tap = 0; tap < kTapsPerPhase; ++tap) acc = acc + L::splat(phase[tap]) * h[tap];
        for (int l = 0; l < N; ++l) {
            const double mag = kotlinAbs(L::get(acc, l));
            if (mag > peaks[l]) peaks[l] = mag;
        }
    }
}

// The running maximum of a peak, lane by lane in channel order: if (p > peak) peak = p.
template <int N>
inline void foldPeak(double& peak, const double* lanes) {
    for (int l = 0; l < N; ++l) {
        if (lanes[l] > peak) peak = lanes[l];
    }
}

void require(bool ok, const char* what) {
    if (!ok) throw std::invalid_argument(what);
}

}  // namespace

LoudnessScanMeter::LoudnessScanMeter(Design design) : design_(std::move(design)) {
    const Design& d = design_;
    require(d.channels >= 1, "channels must be >= 1");
    require(d.maxSliceFrames >= 1, "maxSliceFrames must be >= 1");
    // Every array the bridge moves is a Java array (a jsize length), so each product stays well inside it.
    require(static_cast<int64_t>(d.maxSliceFrames) * d.channels <= (int64_t{1} << 30), "slice too large");
    require(static_cast<int64_t>(d.maxSliceFrames + 1) * d.channels <= (int64_t{1} << 30), "retire room too large");
    require(d.blockFrames >= 1 && d.hopFrames >= 1, "block and hop must be >= 1");
    require(d.ringCapacity == (d.blockFrames + d.hopFrames - 1) / d.hopFrames, "ringCapacity is not ceil(blockFrames / hopFrames)");
    require(d.maxRetiredPerSlice >= d.maxSliceFrames / d.hopFrames + 1, "the retire room is below one slice's retirements");
    require(d.maxRetiredPerSlice <= d.maxSliceFrames + 1, "the retire room is above one per frame");
    require(d.decimation >= 2, "the punch follower must decimate (rate above 6000 Hz)");
    int total = 0;
    for (int f = 0; f < kFilterCount; ++f) {
        require(d.sectionCounts[f] >= 1 && d.sectionCounts[f] <= 64, "every filter has between 1 and 64 sections");
        sectionOffset_[f] = total;
        total += d.sectionCounts[f];
    }
    require(static_cast<int64_t>(d.sections.size()) == total, "the section list does not match the section counts");
    totalSections_ = total;
    int below = 0;
    for (int s = 0; s < kCorners; ++s) {
        require(d.synthesisBandsBelow[s] >= 0 && d.synthesisBandsBelow[s] <= kSynthesisSeries, "synthesis bands out of range");
        below += d.synthesisBandsBelow[s];
    }
    require(below == kSynthesisSeries, "the synthesis bands must number kSynthesisSeries");
    require(d.punch[kDMax] > 0.0, "d_max must be > 0");

    input_.assign(static_cast<size_t>(d.maxSliceFrames) * static_cast<size_t>(d.channels), 0.0f);

    pairs_.resize(static_cast<size_t>(d.channels / 2));
    for (size_t p = 0; p < pairs_.size(); ++p) initGroup(pairs_[p], static_cast<int>(2 * p));
    if (d.channels % 2 == 1) {
        odd_.resize(1);
        initGroup(odd_[0], d.channels - 1);
    }
    punchBandState_.assign(static_cast<size_t>(4 * d.sectionCounts[kPunchBand]), 0.0);
    punchAntiAliasState_.assign(static_cast<size_t>(4 * d.sectionCounts[kPunchAntiAlias]), 0.0);

    slotSumSquares_.assign(static_cast<size_t>(d.ringCapacity) * static_cast<size_t>(d.channels), 0.0);
    slotSeriesSums_.assign(static_cast<size_t>(d.ringCapacity) * kSeries, 0.0);
    slotFramesSeen_.assign(static_cast<size_t>(d.ringCapacity), 0);
    retiredFramesSeen_.assign(static_cast<size_t>(d.maxRetiredPerSlice), 0);
    retiredKSums_.assign(static_cast<size_t>(d.maxRetiredPerSlice) * static_cast<size_t>(d.channels), 0.0);
    retiredSeriesSums_.assign(static_cast<size_t>(d.maxRetiredPerSlice) * kSeries, 0.0);
    openFramesSeen_.assign(static_cast<size_t>(d.ringCapacity), 0);
    openKSums_.assign(static_cast<size_t>(d.ringCapacity) * static_cast<size_t>(d.channels), 0.0);
    openSeriesSums_.assign(static_cast<size_t>(d.ringCapacity) * kSeries, 0.0);
}

template <int N>
void LoudnessScanMeter::initGroup(Group<N>& g, int first) {
    g.first = first;
    g.state.assign(static_cast<size_t>(4 * totalSections_), Lanes<N>::splat(0.0));
    for (int s = 0; s < kCorners; ++s) {
        for (int l = 0; l < N; ++l) {
            g.sign[s][l] = 1.0;
            g.previousQNegative[s][l] = false;
        }
    }
}

int LoudnessScanMeter::process(int frameCount) {
    if (frameCount < 0 || frameCount > design_.maxSliceFrames) throw std::invalid_argument("slice larger than the meter's buffer");
    retiredCount_ = 0;
    const int ch = design_.channels;
    const float* in = input_.data();
    for (int frame = 0; frame < frameCount; ++frame) processFrame(in + static_cast<size_t>(frame) * ch);
    return retiredCount_;
}

void LoudnessScanMeter::openBlock() {
    if (openCount_ >= design_.ringCapacity) throw std::logic_error("gating-block ring overrun");
    const int slot = (ringHead_ + openCount_) % design_.ringCapacity;
    const int ch = design_.channels;
    for (int c = 0; c < ch; ++c) slotSumSquares_[static_cast<size_t>(slot) * ch + c] = 0.0;
    for (int s = 0; s < kSeries; ++s) slotSeriesSums_[static_cast<size_t>(slot) * kSeries + s] = 0.0;
    slotFramesSeen_[slot] = 0;
    ++openCount_;
}

// LoudnessAccumulator.accumulate's frame body, with LowBandScanSeries.process for every channel, finishFrame and the series fold.
void LoudnessScanMeter::processFrame(const float* frame) {
    const int ringCapacity = design_.ringCapacity;
    if (framesUntilOpen_ == 0) {
        openBlock();
        framesUntilOpen_ = design_.hopFrames;
    }
    --framesUntilOpen_;

    for (double& e : frameEnergy_) e = 0.0;
    for (Group<2>& g : pairs_) processGroup(g, frame);
    for (Group<1>& g : odd_) processGroup(g, frame);

    // finishFrame: the follower on the channel mean, then each channel's shaping.
    const double d = punchProcess(frameSum_ / static_cast<double>(design_.channels));
    frameSum_ = 0.0;
    for (Group<2>& g : pairs_) finishGroup(g, d);
    for (Group<1>& g : odd_) finishGroup(g, d);

    int slot = ringHead_;
    for (int i = 0; i < openCount_; ++i) {
        double* sums = slotSeriesSums_.data() + static_cast<size_t>(slot) * kSeries;
        for (int s = 0; s < kSeries; ++s) sums[s] += frameEnergy_[s];
        slot = (slot == ringCapacity - 1) ? 0 : slot + 1;
    }

    slot = ringHead_;
    for (int i = 0; i < openCount_; ++i) {
        slotFramesSeen_[slot]++;
        slot = (slot == ringCapacity - 1) ? 0 : slot + 1;
    }

    // Retire the oldest block once it has a full 400 ms span: its raw state goes out, unscored.
    if (openCount_ > 0 && slotFramesSeen_[ringHead_] >= design_.blockFrames) {
        if (retiredCount_ >= design_.maxRetiredPerSlice) throw std::logic_error("retire room overrun");
        const int ch = design_.channels;
        const size_t r = static_cast<size_t>(retiredCount_);
        retiredFramesSeen_[r] = slotFramesSeen_[ringHead_];
        for (int c = 0; c < ch; ++c) retiredKSums_[r * ch + c] = slotSumSquares_[static_cast<size_t>(ringHead_) * ch + c];
        for (int s = 0; s < kSeries; ++s) retiredSeriesSums_[r * kSeries + s] = slotSeriesSums_[static_cast<size_t>(ringHead_) * kSeries + s];
        ++retiredCount_;
        ringHead_ = (ringHead_ == ringCapacity - 1) ? 0 : ringHead_ + 1;
        --openCount_;
    }
}

// One group's share of the frame: the K-weighting, its block sums, the true peak, and LowBandScanSeries.process for each lane's channel.
template <int N>
void LoudnessScanMeter::processGroup(Group<N>& g, const float* frame) {
    using L = Lanes<N>;
    using V = typename L::V;
    const int ch = design_.channels;
    const int ringCapacity = design_.ringCapacity;
    V* st = g.state.data();
    auto stateOf = [&](int filter) { return st + 4 * sectionOffset_[filter]; };
    auto run = [&](int filter, V x) { return cascade<N>(sections(filter), design_.sectionCounts[filter], stateOf(filter), x); };
    double lanes[N];

    const V x = L::load(frame + g.first);

    // K-weighting -> the sum of squares of every open block.
    const V k = run(kKWeighting, x);
    const V kk = k * k;
    int slot = ringHead_;
    for (int i = 0; i < openCount_; ++i) {
        double* sums = slotSumSquares_.data() + static_cast<size_t>(slot) * ch + g.first;
        for (int l = 0; l < N; ++l) sums[l] += L::get(kk, l);
        slot = (slot == ringCapacity - 1) ? 0 : slot + 1;
    }

    // The true peak of the raw signal.
    pushTruePeak<N>(design_.truePeakPhases, g.rawPeakHistory, g.rawPeakNewest, x, lanes);
    foldPeak<N>(truePeak_, lanes);

    // LowBandScanSeries.process.
    const V low = run(kLevelLowPass, x);
    addLanes<N>(frameEnergy_[0], low * low);
    for (int b = 0; b < kBands; ++b) {
        const V y = run(kBand0 + b, x);
        addLanes<N>(frameEnergy_[1 + b], y * y);
    }
    const V lp1 = run(kOnePole, x);
    g.lp1 = lp1;
    addLanes<N>(frameSum_, x);
    pushTruePeak<N>(design_.truePeakPhases, g.onePolePeakHistory, g.onePolePeakNewest, lp1, lanes);
    foldPeak<N>(onePolePeak_, lanes);
    const V shelfLow = run(kShelfOfLevel, low);
    const V shelfK = run(kShelfOfLoudness, k);
    addLanes<N>(frameEnergy_[kShelfLowCross], low * shelfLow);
    addLanes<N>(frameEnergy_[kShelfLowPower], shelfLow * shelfLow);
    addLanes<N>(frameEnergy_[kShelfLoudnessCross], k * shelfK);
    addLanes<N>(frameEnergy_[kShelfLoudnessPower], shelfK * shelfK);
    g.k = k;
    g.shelfK = shelfK;

    const V upper = run(kUpperPass, x);
    for (int l = 0; l < N; ++l) lanes[l] = kotlinAbs(L::get(upper, l));
    foldPeak<N>(upperPeak_, lanes);
    const V upperK = run(kUpperOfLoudness, k);
    addLanes<N>(frameEnergy_[kUpperLoudnessCross], k * upperK);
    addLanes<N>(frameEnergy_[kUpperShelfLoudnessCross], shelfK * upperK);
    addLanes<N>(frameEnergy_[kUpperLoudnessPower], upperK * upperK);
    g.upperK = upperK;

    // Each admissible corner's synthesiser (source band, I/Q branches, the phase-halving divider, the post-filter) and its bands.
    int series = kSynthesisBase;
    for (int s = 0; s < kCorners; ++s) {
        const V band = run(kSynthSource0 + s, x);
        const V i = run(kSynthBranchI0 + s, band);
        const V q = run(kSynthBranchQ0 + s, band);
        const V power = i * i + q * q;
        double out[N];
        for (int l = 0; l < N; ++l) {
            const double il = L::get(i, l);
            const double ql = L::get(q, l);
            const double a = std::sqrt(L::get(power, l));
            if (a > sourceEnvelopePeak_[s]) sourceEnvelopePeak_[s] = a;
            const bool qNegative = ql < 0.0;
            if (il < 0.0 && qNegative != g.previousQNegative[s][l]) g.sign[s][l] = -g.sign[s][l];
            g.previousQNegative[s][l] = qNegative;
            out[l] = g.sign[s][l] * std::sqrt(kotlinMax(a * (a + il) * 0.5, 0.0));
        }
        const V synth = run(kSynthPost0 + s, L::make(out));
        for (int b = 0; b < design_.synthesisBandsBelow[s]; ++b) {
            const V y = run(kSynthBand0 + (series - kSynthesisBase), synth);
            addLanes<N>(frameEnergy_[series], y * y);
            ++series;
        }
    }
}

// LowBandScanSeries.finishFrame's per-channel body for one group: s = d * LP1(x), its true peak, K(s) and the four products.
template <int N>
void LoudnessScanMeter::finishGroup(Group<N>& g, double d) {
    using L = Lanes<N>;
    using V = typename L::V;
    double lanes[N];
    const V s = L::splat(d) * g.lp1;
    pushTruePeak<N>(design_.truePeakPhases, g.shapingPeakHistory, g.shapingPeakNewest, s, lanes);
    foldPeak<N>(shapingPeak_, lanes);
    const V ks = cascade<N>(sections(kShapingLoudness), design_.sectionCounts[kShapingLoudness],
                            g.state.data() + 4 * sectionOffset_[kShapingLoudness], s);
    addLanes<N>(frameEnergy_[kShapingLoudnessCross], g.k * ks);
    addLanes<N>(frameEnergy_[kShapingShelfLoudnessCross], g.shelfK * ks);
    addLanes<N>(frameEnergy_[kShapingLoudnessPower], ks * ks);
    addLanes<N>(frameEnergy_[kUpperShapingLoudnessCross], ks * g.upperK);
}

// PunchFollower.process at a decimating rate (the anti-alias stage always present above 6000 Hz).
double LoudnessScanMeter::punchProcess(double mean) {
    const double* p = design_.punch;
    double v = cascade<1>(sections(kPunchBand), design_.sectionCounts[kPunchBand], punchBandState_.data(), mean);
    v = cascade<1>(sections(kPunchAntiAlias), design_.sectionCounts[kPunchAntiAlias], punchAntiAliasState_.data(), v);
    if (phase_ == 0) {
        const double a = kotlinAbs(v);
        const double cf = (a > fast_) ? p[kAttackFast] : p[kReleaseFast];
        fast_ = cf * fast_ + (1.0 - cf) * a;
        if (seedSlow_) {
            slow_ = fast_;
            seedSlow_ = false;
        } else {
            const double cs = (a > slow_) ? p[kAttackSlow] : p[kReleaseSlow];
            slow_ = cs * slow_ + (1.0 - cs) * a;
        }
        double dB = 20.0 * std::log10(kotlinMax(fast_, p[kFastFloor]) / kotlinMax(slow_, p[kSlowFloor]));
        dB = kotlinCoerceIn(dB, 0.0, p[kDMax]);
        if (fast_ <= p[kGateLinear]) dB = 0.0;
        smoothed_ = (1.0 - p[kSmoother]) * dB + p[kSmoother] * smoothed_;
        previous_ = current_;
        current_ = smoothed_;
    }
    const double out = previous_ + (current_ - previous_) * (static_cast<double>(phase_) * p[kInverseDecimation]);
    phase_ = (phase_ + 1 == design_.decimation) ? 0 : phase_ + 1;
    return out;
}

int LoudnessScanMeter::finish() {
    const int ch = design_.channels;
    for (int i = 0; i < openCount_; ++i) {
        const int slot = (ringHead_ + i) % design_.ringCapacity;
        openFramesSeen_[static_cast<size_t>(i)] = slotFramesSeen_[slot];
        for (int c = 0; c < ch; ++c) openKSums_[static_cast<size_t>(i) * ch + c] = slotSumSquares_[static_cast<size_t>(slot) * ch + c];
        for (int s = 0; s < kSeries; ++s) openSeriesSums_[static_cast<size_t>(i) * kSeries + s] = slotSeriesSums_[static_cast<size_t>(slot) * kSeries + s];
    }
    peaks_[0] = truePeak_;
    peaks_[1] = onePolePeak_;
    peaks_[2] = shapingPeak_;
    peaks_[3] = upperPeak_;
    for (int s = 0; s < kCorners; ++s) peaks_[4 + s] = sourceEnvelopePeak_[s];
    return openCount_;
}

}  // namespace voxmachina::loudness_scan
