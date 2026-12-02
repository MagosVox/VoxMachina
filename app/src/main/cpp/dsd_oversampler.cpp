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

#include "dsd_oversampler.h"

#include <algorithm>
#include <cmath>
#include <cstring>

#include "dsd_modulator_tables.h"

// The arithmetic contract travels with the code (see dsd_modulator.cpp and VOX_DSD_MODULATOR_COMPILE_OPTIONS): the
// interpolation chain's summation orders are part of the bytes, so neither re-association nor fused multiply-add
// is licensed. A build that loses the flags must fail here, not play different bytes.
#if defined(__FAST_MATH__) || (defined(__FINITE_MATH_ONLY__) && __FINITE_MATH_ONLY__)
#error "dsd_oversampler.cpp: built with -ffast-math or -ffinite-math-only. The chain's summation orders are part of the bytes; see VOX_DSD_MODULATOR_COMPILE_OPTIONS."
#endif
#if defined(__clang__)
#pragma STDC FP_CONTRACT OFF
#endif

namespace voxmachina {

namespace {

constexpr double kPi = 3.14159265358979323846;

/** The two supported source families (44.1 kHz and 48 kHz bases). */
constexpr uint32_t kBase44 = 44100;
constexpr uint32_t kBase48 = 48000;
constexpr int kMinPow = -2;
constexpr int kMaxPow = 4;

/** Target size, in output samples, of one internal chunk (cache-resident). */
constexpr size_t kChunkOutputTarget = 4096;
constexpr size_t kChunkFramesMax = 128;

bool ClassifySource(uint32_t sourceHz, bool* family48) {
    for (uint32_t base : {kBase44, kBase48}) {
        for (int i = kMinPow; i <= kMaxPow; ++i) {
            uint64_t rate;
            if (i >= 0) {
                rate = static_cast<uint64_t>(base) << i;
            } else {
                const uint32_t div = 1u << (-i);
                if (base % div != 0) continue;
                rate = base / div;
            }
            if (rate == sourceHz) {
                *family48 = (base == kBase48);
                return true;
            }
        }
    }
    return false;
}

/**
 * Interpolating halfband, see header. b[-H..-1] is history, b[0..n) the new samples.
 * Fixed-K instantiations (the high-rate stages, where nearly all the work is) fully
 * unroll the tap loop; the summation order is the same in every instantiation.
 */
template <int K>
void HalfbandFixed(const double* __restrict b, size_t n, const double* __restrict c, double* __restrict out) {
    for (size_t i = 0; i < n; ++i) {
        const double* lo = b + static_cast<std::ptrdiff_t>(i) - K - 1;
        const double* hi = b + static_cast<std::ptrdiff_t>(i) - K;
        double acc = 0.0;
        for (int j = 0; j <= K; ++j) {
            acc += c[j] * (lo[-j] + hi[j]);
        }
        out[2 * i] = acc;
        out[2 * i + 1] = hi[0];
    }
}

void HalfbandGeneric(const double* __restrict b, size_t n, int k, const double* __restrict c, double* __restrict out) {
    for (size_t i = 0; i < n; ++i) {
        const double* lo = b + static_cast<std::ptrdiff_t>(i) - k - 1;
        const double* hi = b + static_cast<std::ptrdiff_t>(i) - k;
        double acc = 0.0;
        for (int j = 0; j <= k; ++j) {
            acc += c[j] * (lo[-j] + hi[j]);
        }
        out[2 * i] = acc;
        out[2 * i + 1] = hi[0];
    }
}

/**
 * General linear-phase x2 interpolation FIR, N = 2M+1 taps (symmetric, DC gain 2), polyphase with the symmetric
 * pre-add: y[2n+p] = sum_k h[p+2k] x[n-k]; b[-M..-1] is history, b[0..n) the new samples; four accumulators per
 * branch, summed (a0 + a1) + (a2 + a3), the remainder taps into a0 -- a fixed order, part of the unit's bytes.
 */
void GeneralFir2(const double* __restrict b, size_t n, int M, int P0, const double* __restrict c0, double ctr0, bool has0,
                 int P1, const double* __restrict c1, double ctr1, bool has1, double* __restrict out) {
    const int Mx0 = M, Mx1 = M - 1;
    for (size_t i = 0; i < n; ++i) {
        const double* x = b + static_cast<std::ptrdiff_t>(i);
        double a0 = 0.0, a1 = 0.0, a2 = 0.0, a3 = 0.0;
        int k = 0;
        for (; k + 4 <= P0; k += 4) {
            a0 += c0[k] * (x[-k] + x[-(Mx0 - k)]);
            a1 += c0[k + 1] * (x[-k - 1] + x[-(Mx0 - k - 1)]);
            a2 += c0[k + 2] * (x[-k - 2] + x[-(Mx0 - k - 2)]);
            a3 += c0[k + 3] * (x[-k - 3] + x[-(Mx0 - k - 3)]);
        }
        for (; k < P0; ++k) a0 += c0[k] * (x[-k] + x[-(Mx0 - k)]);
        double r0 = (a0 + a1) + (a2 + a3);
        if (has0) r0 += ctr0 * x[-(M / 2)];
        double d0 = 0.0, d1 = 0.0, d2 = 0.0, d3 = 0.0;
        k = 0;
        for (; k + 4 <= P1; k += 4) {
            d0 += c1[k] * (x[-k] + x[-(Mx1 - k)]);
            d1 += c1[k + 1] * (x[-k - 1] + x[-(Mx1 - k - 1)]);
            d2 += c1[k + 2] * (x[-k - 2] + x[-(Mx1 - k - 2)]);
            d3 += c1[k + 3] * (x[-k - 3] + x[-(Mx1 - k - 3)]);
        }
        for (; k < P1; ++k) d0 += c1[k] * (x[-k] + x[-(Mx1 - k)]);
        double r1 = (d0 + d1) + (d2 + d3);
        if (has1) r1 += ctr1 * x[-((M - 1) / 2)];
        out[2 * i] = r0;
        out[2 * i + 1] = r1;
    }
}

void Halfband(const double* b, size_t n, int k, const double* c, double* out) {
    switch (k) {
        case 0: HalfbandFixed<0>(b, n, c, out); break;
        case 1: HalfbandFixed<1>(b, n, c, out); break;
        case 2: HalfbandFixed<2>(b, n, c, out); break;
        case 3: HalfbandFixed<3>(b, n, c, out); break;
        case 4: HalfbandFixed<4>(b, n, c, out); break;
        case 5: HalfbandFixed<5>(b, n, c, out); break;
        case 6: HalfbandFixed<6>(b, n, c, out); break;
        case 7: HalfbandFixed<7>(b, n, c, out); break;
        case 8: HalfbandFixed<8>(b, n, c, out); break;
        case 9: HalfbandFixed<9>(b, n, c, out); break;
        case 10: HalfbandFixed<10>(b, n, c, out); break;
        case 11: HalfbandFixed<11>(b, n, c, out); break;
        case 12: HalfbandFixed<12>(b, n, c, out); break;
        case 13: HalfbandFixed<13>(b, n, c, out); break;
        case 14: HalfbandFixed<14>(b, n, c, out); break;
        case 15: HalfbandFixed<15>(b, n, c, out); break;
        default: HalfbandGeneric(b, n, k, c, out); break;
    }
}

}  // namespace

double DsdInterpolationPlan::BesselI0(double x) {
    double total = 1.0;
    double term = 1.0;
    for (int k = 1; k < 200; ++k) {
        term *= (x * x) / (4.0 * k * k);
        total += term;
        if (term < 1e-17 * total) break;
    }
    return total;
}

bool DsdInterpolationPlan::Inspect(uint32_t sourceRateHz, uint32_t targetRateHz, Shape* shape) {
    bool family48 = false;
    if (!ClassifySource(sourceRateHz, &family48)) return false;

    uint64_t stageInputHz = sourceRateHz;
    if (family48) {
        const uint64_t scaled = stageInputHz * dsdtables::kRationalP;
        if (scaled % dsdtables::kRationalQ != 0) return false;
        stageInputHz = scaled / dsdtables::kRationalQ;
    }
    int m = 0;
    while (stageInputHz < targetRateHz && m < static_cast<int>(dsdtables::kHalfbandStages)) {
        stageInputHz <<= 1;
        ++m;
    }
    if (stageInputHz != targetRateHz) return false;
    if (shape == nullptr) return true;

    // Group delay: the one formula (Create() reads it from here).
    double delay = 0.0;
    uint64_t rateHz = sourceRateHz;
    if (family48) {
        const double n = static_cast<double>(dsdtables::kRationalTapsPerPhase) * dsdtables::kRationalP;
        delay += ((n - 1.0) / 2.0) / (static_cast<double>(dsdtables::kRationalP) * sourceRateHz);
        rateHz = stageInputHz >> m;  // = source * 147 / 80
    }
    const dsdtables::HalfbandRow* rows = family48 ? dsdtables::kHalfband48 : dsdtables::kHalfband44;
    for (int s = 0; s < m; ++s) {
        // 44.1 kHz family: stage 0 is the general FIR (delay M output samples), the halfband rows start at stage 1.
        const bool fir = !family48 && s == 0;
        const double numer = fir ? static_cast<double>(dsdtables::kStage0TapsM44) : 2.0 * rows[family48 ? s : s - 1].k + 1.0;
        delay += numer / (2.0 * static_cast<double>(rateHz));
        rateHz *= 2;
    }
    shape->rational = family48;
    shape->halfbandStages = m;
    shape->groupDelaySeconds = delay;
    shape->tailFlushFrames = static_cast<size_t>(std::ceil(2.0 * delay * static_cast<double>(sourceRateHz))) + 2;
    return true;
}

std::shared_ptr<const DsdInterpolationPlan> DsdInterpolationPlan::Create(uint32_t sourceRateHz,
                                                                         uint32_t targetRateHz) {
    Shape shape;
    if (!Inspect(sourceRateHz, targetRateHz, &shape)) return nullptr;
    const bool family48 = shape.rational;
    const int m = shape.halfbandStages;

    std::shared_ptr<DsdInterpolationPlan> plan(new DsdInterpolationPlan());
    plan->sourceRateHz_ = sourceRateHz;
    plan->targetRateHz_ = targetRateHz;
    plan->rational_ = family48;

    const size_t ratio = (static_cast<uint64_t>(targetRateHz) + sourceRateHz - 1) / sourceRateHz;
    plan->chunkFrames_ = std::clamp<size_t>(kChunkOutputTarget / ratio, 1, kChunkFramesMax);
    const size_t chunk = plan->chunkFrames_;

    size_t stageInputMax = chunk;
    if (family48) {
        plan->rationalLp_ = dsdtables::kRationalTapsPerPhase;
        plan->rationalBeta_ = dsdtables::kRationalBeta;
        const int p = dsdtables::kRationalP;
        const int lp = plan->rationalLp_;
        const size_t n = static_cast<size_t>(lp) * p;
        const double center = (static_cast<double>(n) - 1.0) / 2.0;
        const double i0b = BesselI0(plan->rationalBeta_);
        std::vector<double> h(n);
        double total = 0.0;
        for (size_t i = 0; i < n; ++i) {
            const double x = static_cast<double>(i) - center;
            const double t = x / p;
            const double sinc = (std::fabs(t) < 1e-12) ? 1.0 : std::sin(kPi * dsdtables::kRationalCut * t) / (kPi * dsdtables::kRationalCut * t);
            const double arg = x / center;
            const double win = BesselI0(plan->rationalBeta_ * std::sqrt(std::max(0.0, 1.0 - arg * arg))) / i0b;
            h[i] = sinc * win;
            total += h[i];
        }
        const double scale = static_cast<double>(p) / total;
        // Phase r, tap j (oldest -> newest): h[(Lp-1-j) * P + r].
        plan->rationalPhases_.assign(n, 0.0);
        for (int r = 0; r < p; ++r) {
            for (int j = 0; j < lp; ++j) {
                plan->rationalPhases_[static_cast<size_t>(r) * lp + j] =
                    h[static_cast<size_t>(lp - 1 - j) * p + r] * scale;
            }
        }
        const size_t qmax = (chunk * static_cast<size_t>(p) + dsdtables::kRationalQ - 1) / dsdtables::kRationalQ + 1;
        stageInputMax = qmax;
    }

    const dsdtables::HalfbandRow* rows = family48 ? dsdtables::kHalfband48 : dsdtables::kHalfband44;
    for (int s = 0; s < m; ++s) {
        Stage st;
        if (!family48 && s == 0) {
            // 44.1 kHz family stage 0: the stored general FIR (centre tap, then the right half), mirrored here.
            const int M = dsdtables::kStage0TapsM44;
            std::vector<double> h(static_cast<size_t>(2 * M + 1));
            for (int j = 0; j <= M; ++j) {
                h[static_cast<size_t>(M + j)] = dsdtables::kStage0Fir44[j];
                h[static_cast<size_t>(M - j)] = dsdtables::kStage0Fir44[j];
            }
            st.kind = 1;
            st.m = M;
            st.hasCtr0 = (M % 2 == 0);
            st.hasCtr1 = (M % 2 == 1);
            st.p0 = st.hasCtr0 ? M / 2 : (M + 1) / 2;
            st.p1 = st.hasCtr1 ? (M - 1) / 2 : M / 2;
            for (int k = 0; k < st.p0; ++k) st.c0.push_back(h[static_cast<size_t>(2 * k)]);
            for (int k = 0; k < st.p1; ++k) st.c1.push_back(h[static_cast<size_t>(2 * k + 1)]);
            if (st.hasCtr0) st.ctr0 = h[static_cast<size_t>(M)];
            if (st.hasCtr1) st.ctr1 = h[static_cast<size_t>(M)];
            st.history = static_cast<size_t>(M) + 1;
            st.maxInput = stageInputMax;
            plan->stages_.push_back(std::move(st));
            stageInputMax *= 2;
            continue;
        }
        const dsdtables::HalfbandRow& row = rows[family48 ? s : s - 1];
        st.k = row.k;
        const double beta = row.beta;
        const int mid = 2 * st.k + 1;
        const double i0b = BesselI0(beta);
        st.c.resize(static_cast<size_t>(st.k) + 1);
        double total = 0.0;
        for (int j = 0; j <= st.k; ++j) {
            const int i = 2 * j + 1;
            const double sinc = ((j & 1) ? -1.0 : 1.0) / (kPi * i / 2.0);
            const double arg = static_cast<double>(i) / mid;
            const double win = BesselI0(beta * std::sqrt(std::max(0.0, 1.0 - arg * arg))) / i0b;
            st.c[static_cast<size_t>(j)] = sinc * win;
            total += st.c[static_cast<size_t>(j)];
        }
        for (double& v : st.c) v *= 0.5 / total;
        st.history = static_cast<size_t>(mid);
        st.maxInput = stageInputMax;
        plan->stages_.push_back(std::move(st));
        stageInputMax *= 2;
    }
    plan->maxOutputSamples_ = stageInputMax;  // chunk samples after the last stage
    plan->groupDelaySeconds_ = shape.groupDelaySeconds;
    plan->tailFlushFrames_ = shape.tailFlushFrames;
    return plan;
}

size_t DsdInterpolationPlan::tailFlushFrames() const { return tailFlushFrames_; }

size_t DsdInterpolationPlan::outputBound(size_t n) const {
    size_t perStage = n;
    if (rational_) {
        perStage = (n * static_cast<size_t>(dsdtables::kRationalP) + dsdtables::kRationalQ - 1) /
                       dsdtables::kRationalQ + 1;
    }
    return perStage << stages_.size();
}

std::vector<double> DsdInterpolationPlan::generalFirTaps(int stage) const {
    const Stage& st = stages_[static_cast<size_t>(stage)];
    if (st.kind != 1) return {};
    const size_t n = static_cast<size_t>(2 * st.m + 1);
    std::vector<double> h(n, 0.0);
    for (int k = 0; k < st.p0; ++k) h[static_cast<size_t>(2 * k)] = st.c0[static_cast<size_t>(k)];
    for (int k = 0; k < st.p1; ++k) h[static_cast<size_t>(2 * k + 1)] = st.c1[static_cast<size_t>(k)];
    h[static_cast<size_t>(st.m)] = st.hasCtr0 ? st.ctr0 : st.ctr1;
    for (size_t i = 0; i < static_cast<size_t>(st.m); ++i) h[n - 1 - i] = h[i];
    return h;
}

std::vector<double> DsdInterpolationPlan::rationalPrototype() const {
    if (!rational_) return {};
    const int p = dsdtables::kRationalP;
    const int lp = rationalLp_;
    std::vector<double> h(static_cast<size_t>(lp) * p);
    for (int r = 0; r < p; ++r) {
        for (int j = 0; j < lp; ++j) {
            h[static_cast<size_t>(lp - 1 - j) * p + r] = rationalPhases_[static_cast<size_t>(r) * lp + j];
        }
    }
    return h;
}

DsdOversampler::DsdOversampler(std::shared_ptr<const DsdInterpolationPlan> plan) : plan_(std::move(plan)) {
    if (plan_->rational_) {
        ratBuf_.assign(static_cast<size_t>(plan_->rationalLp_ - 1) + plan_->chunkFrames_, 0.0);
    }
    stageBuf_.reserve(plan_->stages_.size());
    for (const auto& st : plan_->stages_) {
        stageBuf_.emplace_back(st.history + st.maxInput, 0.0);
    }
}

void DsdOversampler::reset() {
    std::fill(ratBuf_.begin(), ratBuf_.end(), 0.0);
    ratPhase_ = 0;
    for (auto& b : stageBuf_) std::fill(b.begin(), b.end(), 0.0);
}

size_t DsdOversampler::process(const double* in, size_t n, double* out) {
    const DsdInterpolationPlan& plan = *plan_;
    const size_t stageCount = plan.stages_.size();
    size_t cn = n;

    if (plan.rational_) {
        const int p = dsdtables::kRationalP;
        const int q = dsdtables::kRationalQ;
        const int lp = plan.rationalLp_;
        double* rb = ratBuf_.data();
        std::memcpy(rb + (lp - 1), in, n * sizeof(double));
        double* dst = (stageCount == 0) ? out : stageBuf_[0].data() + plan.stages_[0].history;
        const double* phases = plan.rationalPhases_.data();
        size_t no = 0;
        int r = ratPhase_;
        for (size_t i = 0; i < n; ++i) {
            const double* win = rb + i;
            while (r < p) {
                const double* g = phases + static_cast<size_t>(r) * lp;
                // Four independent accumulators break the serial add chain of a single running sum
                // (latency-bound at 94 taps); the fixed summation order (a0 + a1) + (a2 + a3), the
                // remainder taps into a0, is part of the unit's bytes for the 48 kHz family. No
                // reassociation is left to the compiler: no fast-math, -ffp-contract=off.
                double a0 = 0.0;
                double a1 = 0.0;
                double a2 = 0.0;
                double a3 = 0.0;
                int j = 0;
                for (; j + 4 <= lp; j += 4) {
                    a0 += g[j] * win[j];
                    a1 += g[j + 1] * win[j + 1];
                    a2 += g[j + 2] * win[j + 2];
                    a3 += g[j + 3] * win[j + 3];
                }
                for (; j < lp; ++j) a0 += g[j] * win[j];
                dst[no++] = (a0 + a1) + (a2 + a3);
                r += q;
            }
            r -= p;
        }
        ratPhase_ = r;
        std::memmove(rb, rb + n, static_cast<size_t>(lp - 1) * sizeof(double));
        cn = no;
    } else if (stageCount > 0) {
        std::memcpy(stageBuf_[0].data() + plan.stages_[0].history, in, n * sizeof(double));
    }

    for (size_t s = 0; s < stageCount; ++s) {
        const auto& st = plan.stages_[s];
        double* buf = stageBuf_[s].data();
        double* dst = (s + 1 < stageCount) ? stageBuf_[s + 1].data() + plan.stages_[s + 1].history : out;
        if (st.kind == 1) {
            GeneralFir2(buf + st.history, cn, st.m, st.p0, st.c0.data(), st.ctr0, st.hasCtr0, st.p1, st.c1.data(), st.ctr1,
                        st.hasCtr1, dst);
        } else {
            Halfband(buf + st.history, cn, st.k, st.c.data(), dst);
        }
        std::memmove(buf, buf + cn, st.history * sizeof(double));
        cn *= 2;
    }
    return cn;
}

}  // namespace voxmachina
