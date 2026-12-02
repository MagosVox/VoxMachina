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

#include "dsd_modulator.h"

#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <stdexcept>

#include "dsd_modulator_tables.h"

// The arithmetic contract travels with the code (CMakeLists.txt, VOX_DSD_MODULATOR_COMPILE_OPTIONS, is the other
// half): the loop and the non-finite guard are specified WITHOUT fast-math licence and WITHOUT fused multiply-add.
// A build that loses the flags must fail here, not play different bytes.
#if defined(__FAST_MATH__) || (defined(__FINITE_MATH_ONLY__) && __FINITE_MATH_ONLY__)
#error "dsd_modulator.cpp: built with -ffast-math or -ffinite-math-only. The loop assumes no reassociation, no reciprocal substitution and honoured NaN/infinity; see VOX_DSD_MODULATOR_COMPILE_OPTIONS."
#endif
#if defined(__clang__)
// Clang's default (-ffp-contract=on) fuses a*b+c inside one expression; aarch64 always has the instruction. Off in
// source, so the default cannot fuse even if the flag is lost. (Under an explicit -ffp-contract=fast the backend
// fuses regardless of this pragma: the golden digests, built on an FMA host, are the witness for that case.)
#pragma STDC FP_CONTRACT OFF
#endif

namespace voxmachina {

namespace {

/**
 * The kernel is instantiated for orders 3..8 only (one explicit case per order in both dispatch switches of
 * runChunk(): no order reaches a neighbour's instantiation by fall-through); a table outside that range must not
 * compile.
 */
constexpr bool LoopOrdersInRange() {
    for (const auto& d : dsdtables::kLoops) {
        if (d.order < 3 || d.order > 8) return false;
    }
    return true;
}
static_assert(LoopOrdersInRange(), "dsd_modulator_tables.h: every loop order must lie in 3..8 (modulateLanes instantiations)");

/**
 * Two lanes in one 16-byte vector (GCC/Clang vector extension: NEON on arm64, SSE2 on x86-64). Every operator is
 * an element-wise IEEE-754 binary64 operation; nothing here reassociates, fuses or reorders a lane's arithmetic.
 */
using V2d = double __attribute__((vector_size(16)));
using V2l = long long __attribute__((vector_size(16)));
using V2u = unsigned long long __attribute__((vector_size(16)));

const dsdtables::LoopDesign* FindLoop(uint32_t targetRateHz) {
    for (const auto& d : dsdtables::kLoops) {
        if (d.bitRateHz == static_cast<long long>(targetRateHz)) return &d;
    }
    return nullptr;
}

/** The ONE plan build of a (source, target) construction. */
std::shared_ptr<const DsdInterpolationPlan> BuildPlan(uint32_t sourceRateHz, uint32_t targetRateHz, int channels) {
    if (DsdModulator::Supports(sourceRateHz, targetRateHz, channels) != DsdModulatorStatus::kOk) {
        throw std::invalid_argument("DsdModulator: unsupported source/target/channel combination");
    }
    return DsdInterpolationPlan::Create(sourceRateHz, targetRateHz);
}

const DsdInterpolationPlan& RequirePlan(const std::shared_ptr<const DsdInterpolationPlan>& plan) {
    if (!plan) throw std::invalid_argument("DsdModulator: null interpolation plan");
    return *plan;
}

}  // namespace

DsdModulatorStatus DsdModulator::Supports(uint32_t sourceRateHz, uint32_t targetRateHz, int channels) {
    if (channels < 1 || channels > kMaxChannels) return DsdModulatorStatus::kUnsupportedChannelCount;
    if (FindLoop(targetRateHz) == nullptr) return DsdModulatorStatus::kUnsupportedTargetRate;
    if (!DsdInterpolationPlan::Supports(sourceRateHz, targetRateHz)) return DsdModulatorStatus::kUnsupportedSourceRate;
    if (static_cast<uint64_t>(targetRateHz) < static_cast<uint64_t>(kMinOversamplingRatio) * sourceRateHz) {
        return DsdModulatorStatus::kOsrBelowMinimum;
    }
    return DsdModulatorStatus::kOk;
}

DsdModulatorStatus DsdModulator::Describe(uint32_t sourceRateHz, uint32_t targetRateHz, DsdModulatorDescription* out) {
    const DsdModulatorStatus status = Supports(sourceRateHz, targetRateHz, 1);
    if (status != DsdModulatorStatus::kOk || out == nullptr) return status;
    DsdInterpolationPlan::Shape shape;
    DsdInterpolationPlan::Inspect(sourceRateHz, targetRateHz, &shape);
    out->headroomDb = 20.0 * std::log10(kHeadroomLinear);
    out->loopOrder = FindLoop(targetRateHz)->order;
    out->rationalFrontEnd = shape.rational;
    out->rationalP = shape.rational ? dsdtables::kRationalP : 0;
    out->rationalQ = shape.rational ? dsdtables::kRationalQ : 0;
    out->stageCount = shape.halfbandStages;
    out->groupDelayFrames = shape.groupDelaySeconds * static_cast<double>(sourceRateHz);
    out->groupDelayMs = shape.groupDelaySeconds * 1e3;
    out->leadingDelayTrimmed = true;
    out->tailFlushFrames = static_cast<int>(shape.tailFlushFrames);
    return DsdModulatorStatus::kOk;
}

DsdModulator::DsdModulator(uint32_t sourceRateHz, uint32_t targetRateHz, int channels)
    : DsdModulator(BuildPlan(sourceRateHz, targetRateHz, channels), channels) {}

DsdModulator::DsdModulator(std::shared_ptr<const DsdInterpolationPlan> plan, int channels)
    : sourceRateHz_(RequirePlan(plan).sourceRateHz()),
      targetRateHz_(plan->targetRateHz()),
      channels_(channels),
      plan_(std::move(plan)) {
    if (Supports(sourceRateHz_, targetRateHz_, channels) != DsdModulatorStatus::kOk) {
        throw std::invalid_argument("DsdModulator: unsupported source/target/channel combination");
    }
    const dsdtables::LoopDesign* loop = FindLoop(targetRateHz_);
    order_ = loop->order;
    for (int i = 0; i < 8; ++i) {
        b_[i] = loop->b[i];
        a_[i] = loop->a[i];
    }
    // Leading-delay trim: the whole number of bytes nearest to (group delay x target rate), see the header.
    trimBytes_ = static_cast<size_t>(std::llround(plan_->groupDelaySeconds() * static_cast<double>(targetRateHz_) / 8.0));
    trimRemaining_ = trimBytes_;

    const size_t fifoBytes = plan_->maxOutputSamples() / 8 + 2;
    ch_.reserve(static_cast<size_t>(channels));
    for (int c = 0; c < channels; ++c) {
        ch_.emplace_back(plan_);
        ch_.back().fifo.assign(fifoBytes, 0);
        ch_.back().bits.assign(plan_->maxOutputSamples(), 0.0);
    }
    inScratch_.assign(plan_->chunkFrames(), 0.0);
}

void DsdModulator::reset() {
    for (auto& ch : ch_) {
        ch.oversampler.reset();
        std::fill(std::begin(ch.state), std::end(ch.state), 0.0);
        ch.acc = 0;
        ch.accBits = 0;
    }
    fifoLen_ = 0;
    fifoPos_ = 0;
    trimRemaining_ = trimBytes_;   // the leading group delay is discarded again
    finishing_ = false;
    flushRemaining_ = 0;
}

/**
 * The delta-sigma kernel: N = loop order, LANES = channels advanced in lockstep (1 or 2).
 *
 * The lanes are independent dependency chains (each step's compare depends on its own state only). The stereo
 * kernel holds BOTH lanes in one 2-wide vector and advances them with element-wise operations in exactly the order
 * the scalar kernel performs them for one lane: v = u + w, the +-1 level by a mask select, e = y - v, and
 * s[k] = (s[k+1] - a[k]*w) + b[k]*e. Each lane's results are therefore bit-for-bit those of the scalar
 * kernel, so a mono stream equals channel 0 of a stereo pair exactly (DsdModulatorLanes pins this, and the golden
 * digests pin the arithmetic itself). The vector form roughly halves the FP micro-ops per channel-step.
 *
 * Arithmetic is spelled out (no reliance on contraction): the part of each state update
 * that depends only on w is formed before the quantiser decision, leaving one multiply and
 * one add behind the compare. An overload resets the overloaded lane's state to zero and counts once per lane per
 * step; it is rare, so the vector path tests both lanes with one branch and fixes up per lane.
 */
template <int N, int LANES>
void DsdModulator::modulateLanes(size_t count) {
    static_assert(LANES == 1 || LANES == 2, "modulateLanes: mono or stereo");
    uint8_t* fifo[LANES];
    const double* u[LANES];
    for (int l = 0; l < LANES; ++l) {
        fifo[l] = ch_[static_cast<size_t>(l)].fifo.data();
        u[l] = ch_[static_cast<size_t>(l)].bits.data();
    }
    int accBits = ch_[0].accBits;
    size_t len = 0;
    uint64_t overloads = 0;

    if constexpr (LANES == 2) {
        V2d S[N];
        V2d A[N];
        V2d B[N];
        for (int k = 0; k < N; ++k) {
            S[k] = V2d{ch_[0].state[k], ch_[1].state[k]};
            A[k] = V2d{a_[k], a_[k]};
            B[k] = V2d{b_[k], b_[k]};
        }
        const V2d zero = {0.0, 0.0};
        const V2d one = {1.0, 1.0};
        const V2d minusOne = {-1.0, -1.0};
        const V2d limit = {kOverloadThreshold, kOverloadThreshold};
        const V2u absMask = {0x7FFFFFFFFFFFFFFFull, 0x7FFFFFFFFFFFFFFFull};
        V2u accv = {ch_[0].acc, ch_[1].acc};
        const double* const u0 = u[0];
        const double* const u1 = u[1];
        uint8_t* const f0 = fifo[0];
        uint8_t* const f1 = fifo[1];

        for (size_t i = 0; i < count; ++i) {
            const V2d w = S[0];
            const V2d v = V2d{u0[i], u1[i]} + w;
            const V2l positive = v >= zero;   // all-ones where v >= 0 (false for NaN, like the scalar compare)
            const V2d y = reinterpret_cast<V2d>((reinterpret_cast<V2l>(one) & positive) | (reinterpret_cast<V2l>(minusOne) & ~positive));
            const V2d e = y - v;
            // !(fabs(v) <= threshold) in the scalar kernel: also true for NaN. fabs by clearing the sign bit.
            const V2l inRange = reinterpret_cast<V2d>(reinterpret_cast<V2u>(v) & absMask) <= limit;
            V2d t[N];
            for (int k = 0; k < N - 1; ++k) t[k] = (S[k + 1] - A[k] * w) + B[k] * e;
            t[N - 1] = (zero - A[N - 1] * w) + B[N - 1] * e;
            if (inRange[0] == 0 || inRange[1] == 0) [[unlikely]] {
                for (int l = 0; l < 2; ++l) {
                    if (inRange[l] == 0) {
                        ++overloads;
                        for (int k = 0; k < N; ++k) t[k][l] = 0.0;
                    }
                }
            }
            for (int k = 0; k < N; ++k) S[k] = t[k];
            accv = (accv << 1) | (reinterpret_cast<V2u>(positive) & 1ull);
            if (++accBits == 8) {
                f0[len] = static_cast<uint8_t>(accv[0]);
                f1[len] = static_cast<uint8_t>(accv[1]);
                accv = V2u{0, 0};
                ++len;
                accBits = 0;
            }
        }

        for (int k = 0; k < N; ++k) {
            ch_[0].state[k] = S[k][0];
            ch_[1].state[k] = S[k][1];
        }
        ch_[0].acc = static_cast<uint8_t>(accv[0]);
        ch_[1].acc = static_cast<uint8_t>(accv[1]);
    } else {
        double s[N];
        for (int k = 0; k < N; ++k) s[k] = ch_[0].state[k];
        uint8_t acc = ch_[0].acc;
        double b[N];
        double a[N];
        for (int k = 0; k < N; ++k) {
            b[k] = b_[k];
            a[k] = a_[k];
        }
        const double* const u0 = u[0];
        uint8_t* const f0 = fifo[0];

        for (size_t i = 0; i < count; ++i) {
            const double w = s[0];
            const double v = u0[i] + w;
            const bool positive = v >= 0.0;
            const double e = (positive ? 1.0 : -1.0) - v;
            if (!(std::fabs(v) <= kOverloadThreshold)) [[unlikely]] {
                ++overloads;
                for (int k = 0; k < N; ++k) s[k] = 0.0;
            } else {
                for (int k = 0; k < N - 1; ++k) s[k] = (s[k + 1] - a[k] * w) + b[k] * e;
                s[N - 1] = (0.0 - a[N - 1] * w) + b[N - 1] * e;
            }
            acc = static_cast<uint8_t>((acc << 1) | (positive ? 1u : 0u));
            if (++accBits == 8) {
                f0[len] = acc;
                acc = 0;
                ++len;
                accBits = 0;
            }
        }

        for (int k = 0; k < N; ++k) ch_[0].state[k] = s[k];
        ch_[0].acc = acc;
    }

    for (int l = 0; l < LANES; ++l) ch_[static_cast<size_t>(l)].accBits = accBits;
    overloads_ += overloads;
    fifoLen_ = len;
}

void DsdModulator::runChunk(const float* pcm, size_t n) {
    fifoLen_ = 0;
    fifoPos_ = 0;
    size_t bits = 0;
    const size_t channelCount = static_cast<size_t>(channels_);
    for (size_t c = 0; c < channelCount; ++c) {
        Channel& ch = ch_[c];
        for (size_t i = 0; i < n; ++i) {
            double x = (pcm == nullptr) ? 0.0 : static_cast<double>(pcm[i * channelCount + c]);
            if (!std::isfinite(x)) {
                x = 0.0;
                ++nonFinite_;
            }
            inScratch_[i] = x * kHeadroomLinear;
        }
        bits = ch.oversampler.process(inScratch_.data(), n, ch.bits.data());
        double* u = ch.bits.data();

        // The input clamp: ONE branchless pass over the chunk (min/max, no data-dependent branch), counting every
        // step whose value the clamp changed. A step is counted exactly when |u| exceeds the clamp, at any
        // magnitude: nothing is clamped before this point and nothing goes uncounted.
        const double lim = inputClamp_;
        uint64_t clipped = 0;
        for (size_t k = 0; k < bits; ++k) {
            const double v = u[k];
            const double c = std::min(std::max(v, -lim), lim);
            clipped += (c != v) ? 1u : 0u;
            u[k] = c;
        }
        clipSteps_ += clipped;
    }

    if (channels_ == 2) {
        switch (order_) {
            case 3: modulateLanes<3, 2>(bits); break;
            case 4: modulateLanes<4, 2>(bits); break;
            case 5: modulateLanes<5, 2>(bits); break;
            case 6: modulateLanes<6, 2>(bits); break;
            case 7: modulateLanes<7, 2>(bits); break;
            case 8: modulateLanes<8, 2>(bits); break;
            default: std::abort();   // unreachable: LoopOrdersInRange() pins every table order to 3..8
        }
    } else {
        switch (order_) {
            case 3: modulateLanes<3, 1>(bits); break;
            case 4: modulateLanes<4, 1>(bits); break;
            case 5: modulateLanes<5, 1>(bits); break;
            case 6: modulateLanes<6, 1>(bits); break;
            case 7: modulateLanes<7, 1>(bits); break;
            case 8: modulateLanes<8, 1>(bits); break;
            default: std::abort();   // unreachable: LoopOrdersInRange() pins every table order to 3..8
        }
    }
    // Leading-delay trim: the steps of the chain's start-up response are modulated (the loop state
    // evolves through them) but not delivered; the first real sample then leaves at position 0.
    if (trimRemaining_ > 0) {
        const size_t skip = std::min(trimRemaining_, fifoLen_);
        fifoPos_ = skip;
        trimRemaining_ -= skip;
    }
}

DsdModulator::ProcessResult DsdModulator::pump(const float* pcm, bool zeroFeed, size_t frames, uint8_t* out,
                                               size_t outBytesPerChannel) {
    const size_t channelCount = static_cast<size_t>(channels_);
    size_t consumed = 0;
    size_t produced = 0;
    for (;;) {
        if (fifoPos_ < fifoLen_) {
            const size_t n = std::min(fifoLen_ - fifoPos_, outBytesPerChannel - produced);
            if (n > 0) {
                for (size_t c = 0; c < channelCount; ++c) {
                    std::memcpy(out + c * outBytesPerChannel + produced, ch_[c].fifo.data() + fifoPos_, n);
                }
                fifoPos_ += n;
                produced += n;
            }
            if (fifoPos_ < fifoLen_) break;
        }
        if (produced == outBytesPerChannel || consumed == frames) break;
        const size_t n = std::min(frames - consumed, plan_->chunkFrames());
        runChunk(zeroFeed ? nullptr : pcm + consumed * channelCount, n);
        consumed += n;
    }

    // Planar compaction: the stride of the result is the number of bytes produced.
    if (produced < outBytesPerChannel) {
        for (size_t c = 1; c < channelCount; ++c) {
            std::memmove(out + c * produced, out + c * outBytesPerChannel, produced);
        }
    }
    return ProcessResult{consumed, produced};
}

DsdModulator::ProcessResult DsdModulator::process(const float* pcm, size_t frames, uint8_t* out,
                                                  size_t outBytesPerChannel) {
    if (frames > 0 && pcm == nullptr) return ProcessResult{0, 0};   // rejected, see the header
    const ProcessResult result = pump(pcm, /*zeroFeed=*/false, frames, out, outBytesPerChannel);
    if (result.framesConsumed > 0) {
        // New music after a finish(): the flush is abandoned and the next finish() flushes afresh.
        finishing_ = false;
        flushRemaining_ = 0;
    }
    return result;
}

DsdModulator::FinishResult DsdModulator::finish(uint8_t* out, size_t outBytesPerChannel) {
    if (!finishing_) {
        finishing_ = true;
        flushRemaining_ = plan_->tailFlushFrames();
    }
    // Flush only: zeros through the private feed path; no sample is altered.
    const ProcessResult r = pump(nullptr, /*zeroFeed=*/true, flushRemaining_, out, outBytesPerChannel);
    flushRemaining_ -= r.framesConsumed;
    return FinishResult{r.bytesPerChannel, flushRemaining_ == 0 && fifoPos_ == fifoLen_};
}

}  // namespace voxmachina
