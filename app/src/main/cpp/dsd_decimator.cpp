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

#include "dsd_decimator.h"

#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdint>
#include <cstring>

#include "dsd_decimator_plans.generated.h"

namespace voxmachina {

namespace {

namespace plans = dsd_decimator_plans;

// 0x55 (01010101) is the FIR warm-start seed: its energy sits at DSD-Nyquist, where stage 1 (cutoff far below it) rejects it; the steady output of a
// 0x55 stream is the stage-1 gain at Nyquist, |H1(Nyquist)| < 5e-11 (not exactly 0), on every construction, reset and flush. 0x69 is the canonical DSD *transport* silence byte (architecture.md "DSD Native (TYPE_I_RAW_DATA)", Buffer Ingress Charter B12):
// correct for USB isochronous idle, wrong here (sub-Nyquist energy this filter passes). Do NOT change the USB-transport byte in usb_iso_transport.cpp.
constexpr uint8_t kSeedByte = 0x55;
constexpr int kMaxChannels = 1024;
constexpr int kMaxBytesPerFrame = 16;          // ratio 128
constexpr size_t kRowPadWords = 8;                       // each table row is padded by 64 bytes (see build())

// The multibit FIR stages (2 and later) fuse each tap into its accumulator: the multiply-add is SPELLED (vfma, one rounding), never left to the compiler,
// the same means as resampler_cascade.cpp. Contraction stays off everywhere else (-ffp-contract=off at the CMake flag site, and the pragma
// below travels with the code), so every other operation is the plain IEEE one and a build is deterministic on every host; on arm64 the spelled fma is
// the hardware fmla. The order of accumulation is fixed by the code below. Stage 1 (integer Q58 table sums) is exact and untouched.
// The guard sees what the compiler announces: __FAST_MATH__ (-ffast-math), __FINITE_MATH_ONLY__ (-ffinite-math-only, which clang also defines alone) and, on arm,
// __ARM_FP_FAST (clang defines it under -funsafe-math-optimizations as well as -ffast-math). clang announces NO macro for -fassociative-math, -fno-signed-zeros,
// -freciprocal-math or -fapprox-func given singly (checked on NDK r28 clang 19.0.1): for those the flag site (-fno-fast-math in CMakeLists.txt) is the guard.
#if defined(__FAST_MATH__) || (defined(__FINITE_MATH_ONLY__) && __FINITE_MATH_ONLY__) || defined(__ARM_FP_FAST)
#error "dsd_decimator.cpp is byte-pinned: build with -ffp-contract=off -fno-fast-math, never -ffast-math (or -ffinite-math-only, -funsafe-math-optimizations)"
#endif
#if defined(__clang__)
#pragma clang fp contract(off)
#endif

typedef double v4d __attribute__((vector_size(32), aligned(8), may_alias));
typedef int64_t v4q __attribute__((vector_size(32), aligned(8), may_alias));
typedef int64_t v2q __attribute__((vector_size(16), aligned(8), may_alias));

inline v4d ld4(const double* p) { return *reinterpret_cast<const v4d*>(p); }
// acc + a * b per lane, one rounding (clang: the elementwise vector fma, lowered to fmla on arm64; elsewhere std::fma lane by lane, bit-identical).
inline v4d vfma(v4d a, v4d b, v4d acc) {
#if defined(__clang__)
    return __builtin_elementwise_fma(a, b, acc);
#else
    return v4d{std::fma(a[0], b[0], acc[0]), std::fma(a[1], b[1], acc[1]), std::fma(a[2], b[2], acc[2]), std::fma(a[3], b[3], acc[3])};
#endif
}
inline double hsum(v4d a) { return (a[0] + a[1]) + (a[2] + a[3]); }

// nOut outputs of a direct-form FIR decimating by r. The buffer x holds [n - 1 history][incoming samples]; output m is the dot product of h (np taps,
// a multiple of 8, zero-padded) with the np samples starting at x[(m + 1) r - 1], so its window ends at incoming sample (m + 1) r - 1. Four outputs at
// a time share each coefficient load; two tap-vectors per step keep eight independent accumulators in flight.
void firRun(const double* h, int np, const double* x, int r, int nOut, double* out) {
    int m = 0;
    for (; m + 4 <= nOut; m += 4) {
        const double* x0 = x + static_cast<size_t>(m + 1) * static_cast<size_t>(r) - 1;
        const double* x1 = x0 + r;
        const double* x2 = x1 + r;
        const double* x3 = x2 + r;
        v4d a0 = {0, 0, 0, 0}, a1 = a0, a2 = a0, a3 = a0, b0 = a0, b1 = a0, b2 = a0, b3 = a0;
        for (int t = 0; t < np; t += 8) {
            const v4d ha = ld4(h + t), hb = ld4(h + t + 4);
            a0 = vfma(ha, ld4(x0 + t), a0);
            b0 = vfma(hb, ld4(x0 + t + 4), b0);
            a1 = vfma(ha, ld4(x1 + t), a1);
            b1 = vfma(hb, ld4(x1 + t + 4), b1);
            a2 = vfma(ha, ld4(x2 + t), a2);
            b2 = vfma(hb, ld4(x2 + t + 4), b2);
            a3 = vfma(ha, ld4(x3 + t), a3);
            b3 = vfma(hb, ld4(x3 + t + 4), b3);
        }
        out[m] = hsum(a0 + b0);
        out[m + 1] = hsum(a1 + b1);
        out[m + 2] = hsum(a2 + b2);
        out[m + 3] = hsum(a3 + b3);
    }
    for (; m < nOut; ++m) {
        const double* x0 = x + static_cast<size_t>(m + 1) * static_cast<size_t>(r) - 1;
        v4d a = {0, 0, 0, 0}, b = a;
        for (int t = 0; t < np; t += 8) {
            a = vfma(ld4(h + t), ld4(x0 + t), a);
            b = vfma(ld4(h + t + 4), ld4(x0 + t + 4), b);
        }
        out[m] = hsum(a + b);
    }
}

}  // namespace

// ------------------------------------------------------------------------------------------------------------ the plans, checked at COMPILE time
// A generated plan that disagrees with this core is a BUILD defect, never a runtime condition: every consistency the core relies on is a static_assert over
// the generated header (the figures it declares are recomputed here from the stage ratios and lengths, the same formulas as tools/dsd_filter_design.py).
constexpr int lutGroupsOf(int r, int n) {
    const int p = (r % 8 == 0) ? 1 : 8 / r;
    int G = 0;
    for (;; ++G) {
        bool any = false;
        for (int i = 0; i < p && !any; ++i) {
            for (int b = 0; b < 8 && !any; ++b) {
                const int k = (p == 1) ? 8 * G + 7 - b : r * (i + 1) - 1 + 8 * G - b;
                any = (k >= 0 && k < n);
            }
        }
        if (!any) return G;
    }
}

constexpr bool planConsistent(const plans::DecimatorPlan& p) {
    if (p.stageCount < 2 || p.stageCount > plans::kMaxStages) return false;
    if (p.ratio % 8 != 0 || p.ratio / 8 < 1 || p.ratio / 8 > kMaxBytesPerFrame || plans::kSliceBytes % (p.ratio / 8) != 0) return false;
    const int r1 = p.stageRatio[0];
    if (r1 != 4 && r1 != 8 && r1 != 16) return false;
    int prod = 1;
    for (int s = 0; s < p.stageCount; ++s) {
        if (p.stageRatio[s] < 1 || p.stageTaps[s] < 1 || p.stageTaps[s] % 2 == 0) return false;   // odd lengths: an integer-bit group delay
        if (s >= 1 && p.stageH[s] == nullptr) return false;
        prod *= p.stageRatio[s];
    }
    if (prod != p.ratio) return false;
    // stage 1: exactly unity DC gain in the integers, and every table sum inside int64 with room for the 4-lane row adds
    int64_t sum = 0, l1 = 0;
    for (int k = 0; k < p.stageTaps[0]; ++k) {
        const int64_t q = p.stage1Q[k];
        sum += q;
        l1 += (q < 0 ? -q : q);
        if (l1 > (static_cast<int64_t>(1) << 61)) return false;                // measured: at most 1.62 * 2^58
    }
    if (sum != (static_cast<int64_t>(1) << plans::kStage1FracBits)) return false;
    const int p1 = (r1 % 8 == 0) ? 1 : 8 / r1;
    const int G = lutGroupsOf(r1, p.stageTaps[0]);
    const int rows = (p1 == 1) ? G + 3 * (r1 / 8) : 0;
    if (p.lutGroups != G || p.lutRows != rows || p.lutLanes != p1) return false;
    // the declared memory figures
    const int bpf = p.ratio / 8;
    const long long lanes = rows ? 4 : p1;
    const long long stride = 256 * lanes + static_cast<long long>(kRowPadWords);
    long long table = ((rows ? rows : G) * stride + 8) * 8;
    long long state = G + bpf;
    long long scratch = G + plans::kSliceBytes + (rows ? 3 * (r1 / 8) : 0) + static_cast<long long>(plans::kSliceBytes / bpf) * 8;
    int bits = r1;
    for (int s = 1; s < p.stageCount; ++s) {
        const long long n = p.stageTaps[s];
        table += ((n + 7) / 8 * 8) * 8;
        state += (n - 1) * 8;
        scratch += ((n - 1) + plans::kSliceBytes * 8 / bits + 8) * 8;
        bits *= p.stageRatio[s];
    }
    const long long transient = (rows ? static_cast<long long>(G) * 256 * 8 : 0) + static_cast<long long>(p.stageTaps[0]) * 8;
    return p.tableBytes == table && p.stateBytesPerChannel == state && p.scratchBytes == scratch && p.tableBuildTransientBytes == transient;
}

constexpr bool allPlansConsistent() {
    for (int i = 0; i < plans::kPlanCount; ++i) {
        if (!planConsistent(plans::kPlans[i])) return false;
    }
    return true;
}
static_assert(allPlansConsistent(), "a generated decimator plan disagrees with the core (tools/dsd_filter_design.py and dsd_decimator.cpp must be changed together)");


// ------------------------------------------------------------------------------------------------------------ construction
MultiStageDsdDecimator::MultiStageDsdDecimator(int totalRatio, int numChannels, int filterTaps) {
    init(totalRatio, numChannels, filterTaps);
}

MultiStageDsdDecimator::Refusal MultiStageDsdDecimator::refusalForRates(int dsdRateHz, int outputRateHz, int numChannels) {
    int ratio = 0;
    bool known = false;
    for (int i = 0; i < plans::kRateCount; ++i) {
        const plans::RateRow& r = plans::kRates[i];
        if (r.dsdHz == dsdRateHz && r.outHz == outputRateHz) {
            ratio = r.ratio;
            known = true;
        }
    }
    if (!known) return Refusal::kRatePair;
    if (numChannels < 1 || numChannels > kMaxChannels) return Refusal::kChannels;
    for (int i = 0; i < plans::kPlanCount; ++i) {
        const plans::DecimatorPlan& p = plans::kPlans[i];
        if (p.ratio != ratio) continue;
        const long long resident = static_cast<long long>(p.tableBytes) + static_cast<long long>(numChannels) * p.stateBytesPerChannel + p.scratchBytes;
        const long long peak = static_cast<long long>(p.tableBytes) + p.tableBuildTransientBytes;
        return std::max(resident, peak) > plans::kMemoryCeilingBytes ? Refusal::kMemory : Refusal::kNone;
    }
    return Refusal::kRatio;
}

MultiStageDsdDecimator::MultiStageDsdDecimator(ForRates, int dsdRateHz, int outputRateHz, int numChannels) {
    const Refusal why = refusalForRates(dsdRateHz, outputRateHz, numChannels);
    if (why == Refusal::kRatePair || why == Refusal::kChannels) {
        totalRatio_ = 0;
        numChannels_ = numChannels;
        refusal_ = why;
        return;
    }
    int ratio = 0;
    for (int i = 0; i < plans::kRateCount; ++i) {
        if (plans::kRates[i].dsdHz == dsdRateHz && plans::kRates[i].outHz == outputRateHz) ratio = plans::kRates[i].ratio;
    }
    init(ratio, numChannels, 0);
}

void MultiStageDsdDecimator::init(int totalRatio, int numChannels, int filterTaps) {
    totalRatio_ = totalRatio;
    numChannels_ = numChannels;
    if (filterTaps != 0) {
        refusal_ = Refusal::kFilterTaps;
        return;
    }
    if (numChannels < 1 || numChannels > kMaxChannels) {
        refusal_ = Refusal::kChannels;
        return;
    }
    for (int i = 0; i < plans::kPlanCount; ++i) {
        if (plans::kPlans[i].ratio == totalRatio) plan_ = &plans::kPlans[i];
    }
    if (plan_ == nullptr) {
        refusal_ = Refusal::kRatio;
        return;
    }
    // The ceiling is checked on the DECLARED figures before anything is allocated, against the larger of the resident total and the table-build peak
    // (the finished tables plus the build's temporaries); the build then checks the allocation against them.
    const long long resident = static_cast<long long>(plan_->tableBytes) + static_cast<long long>(numChannels) * plan_->stateBytesPerChannel +
                               plan_->scratchBytes;
    const long long peak = static_cast<long long>(plan_->tableBytes) + plan_->tableBuildTransientBytes;
    if (std::max(resident, peak) > plans::kMemoryCeilingBytes) {
        refusal_ = Refusal::kMemory;
        plan_ = nullptr;
        return;
    }
    build(*plan_);
    reset();
}

MultiStageDsdDecimator::~MultiStageDsdDecimator() = default;

// The plan was proven consistent at compile time (allPlansConsistent); what is asserted here is only that the ALLOCATION equals what it declares.
void MultiStageDsdDecimator::build(const plans::DecimatorPlan& plan) {
    bytesPerFrame_ = plan.ratio / 8;
    sliceFrames_ = plans::kSliceBytes / bytesPerFrame_;

    // ---- stage 1: the byte-LUT tables. The window of an output ends at bit (j + 1) r of the input; with r1 = 8 or 16 it ends on a byte boundary, so one
    // table set T[g][v] (g the byte lag) serves every output, and FOUR consecutive outputs share each table row (a byte contributes to output i with the
    // lag (E0 + i m) - x, m = r1 / 8): one byte load, one 256-bit table load and one add serve four outputs. With r1 = 4 two outputs fall in each byte
    // and read the same bytes, so the tables are interleaved TT[g][v][i]: one byte load and one 128-bit table load serve two outputs.
    Lut& L = lut_;
    L.r = plan.stageRatio[0];
    L.n = plan.stageTaps[0];
    L.p = (L.r % 8 == 0) ? 1 : 8 / L.r;
    L.vec4 = (L.p == 1);
    const int m = L.r / 8;
    auto lag = [&](int g, int i, int b) { return L.p == 1 ? 8 * g + 7 - b : L.r * (i + 1) - 1 + 8 * g - b; };
    int G = 0;
    for (;; ++G) {
        bool any = false;
        for (int i = 0; i < L.p && !any; ++i) {
            for (int b = 0; b < 8 && !any; ++b) {
                const int k = lag(G, i, b);
                any = (k >= 0 && k < L.n);
            }
        }
        if (!any) break;
    }
    L.groups = G;
    L.rows = L.vec4 ? G + 3 * m : 0;
    assert(G == plan.lutGroups && L.rows == plan.lutRows && L.p == plan.lutLanes);
    // Each row is padded by kRowPadWords (64 bytes): a power-of-two row stride (8 KiB for the 4-lane rows, 4 KiB for the 2-lane) maps the lookups of a
    // REPEATED byte (the 0x69 idle, 0x55, silence) onto one L1D set, which cost up to 2.6x on idle input. At a padded stride the rows of one lookup fall in
    // different sets; the values are untouched, so the output is bit-identical.
    const size_t lanes = L.vec4 ? 4 : 2;
    const size_t rowsN = L.vec4 ? static_cast<size_t>(L.rows) : static_cast<size_t>(G);
    L.stride = 256 * lanes + kRowPadWords;
    L.tab.assign(rowsN * L.stride + 8, 0);                                       // + 64 bytes: room to round the start up to a cache line
    L.tabAligned = reinterpret_cast<const int64_t*>((reinterpret_cast<uintptr_t>(L.tab.data()) + 63) & ~static_cast<uintptr_t>(63));
    int64_t* T = const_cast<int64_t*>(L.tabAligned);
    {
        // The temporaries of the build, all freed at the end of this block, before the state and the scratch are allocated: the coefficient copy cq (by
        // lag, 0 = the newest tap) and, for the 4-lane rows, the byte-group table t1 (G x 256 words). Their size is the plan's tableBuildTransientBytes.
        // Rows are written straight into the final table.
        std::vector<int64_t> cq(static_cast<size_t>(L.n));
        for (int k = 0; k < L.n; ++k) cq[static_cast<size_t>(k)] = plan.stage1Q[L.n - 1 - k];
        auto groupSum = [&](int g, int i, int v) {
            int64_t sum = 0;
            for (int b = 0; b < 8; ++b) {
                const int k = lag(g, i, b);
                if (k < 0 || k >= L.n) continue;
                sum += ((v >> (7 - b)) & 1) ? cq[static_cast<size_t>(k)] : -cq[static_cast<size_t>(k)];
            }
            return sum;
        };
        if (L.vec4) {
            std::vector<int64_t> t1(static_cast<size_t>(G) * 256, 0);
            for (int g = 0; g < G; ++g) {
                for (int v = 0; v < 256; ++v) t1[static_cast<size_t>(g) * 256 + static_cast<size_t>(v)] = groupSum(g, 0, v);
            }
            for (int gi = 0; gi < L.rows; ++gi) {
                for (int v = 0; v < 256; ++v) {
                    for (int i = 0; i < 4; ++i) {
                        const int lagi = (gi - 3 * m) + i * m;
                        T[static_cast<size_t>(gi) * L.stride + static_cast<size_t>(v) * 4 + static_cast<size_t>(i)] =
                            (lagi >= 0 && lagi < G) ? t1[static_cast<size_t>(lagi) * 256 + static_cast<size_t>(v)] : 0;
                    }
                }
            }
        } else {
            for (int g = 0; g < G; ++g) {
                for (int v = 0; v < 256; ++v) {
                    for (int i = 0; i < L.p; ++i) {
                        T[static_cast<size_t>(g) * L.stride + static_cast<size_t>(v) * 2 + static_cast<size_t>(i)] = groupSum(g, i, v);
                    }
                }
            }
        }
    }

    // ---- stages 2..: multibit FIRs in double, coefficients exactly as generated.
    fir_.clear();
    std::vector<int> nIn;                                                        // samples entering each fir stage per slice
    int bits = L.r;                                                              // source bits per sample at the input of fir stage k
    firHistOff_.clear();
    firHistPerCh_ = 0;
    for (int s = 1; s < plan.stageCount; ++s) {
        Fir f;
        f.r = plan.stageRatio[s];
        f.n = plan.stageTaps[s];
        f.np = (f.n + 7) / 8 * 8;
        f.h.assign(static_cast<size_t>(f.np), 0.0);
        std::copy(plan.stageH[s], plan.stageH[s] + f.n, f.h.begin());
        firHistOff_.push_back(firHistPerCh_);
        firHistPerCh_ += static_cast<size_t>(f.n - 1);
        nIn.push_back(plans::kSliceBytes * 8 / bits);
        bits *= f.r;
        fir_.push_back(std::move(f));
    }
    assert(bits == plan.ratio);

    // ---- per-channel state and the shared scratch
    const size_t N = static_cast<size_t>(numChannels_);
    hist_.assign(N * static_cast<size_t>(G), kSeedByte);
    firHist_.assign(N * firHistPerCh_, 0.0);
    carry_.assign(N * static_cast<size_t>(bytesPerFrame_), 0);
    work_.assign(static_cast<size_t>(G) + plans::kSliceBytes + (L.vec4 ? 3 * static_cast<size_t>(m) : 0), 0);
    stageBuf_.clear();
    for (size_t k = 0; k < fir_.size(); ++k) {
        stageBuf_.emplace_back(static_cast<size_t>(fir_[k].n - 1) + static_cast<size_t>(nIn[k]) + 8, 0.0);
    }
    y_.assign(static_cast<size_t>(sliceFrames_), 0.0);

    // The allocation must be exactly what the generated header declares (the header is the contract the truth test ties to).
    assert(tableBytes() == static_cast<size_t>(plan.tableBytes));
    assert(stateBytesPerChannel() == static_cast<size_t>(plan.stateBytesPerChannel));
    assert(scratchBytes() == static_cast<size_t>(plan.scratchBytes));
    assert(memoryBytes() <= static_cast<size_t>(plans::kMemoryCeilingBytes));
}

// ------------------------------------------------------------------------------------------------------------ figures
int MultiStageDsdDecimator::stageCount() const { return plan_ ? plan_->stageCount : 0; }
int MultiStageDsdDecimator::filterTaps() const { return plan_ ? plan_->equivalentTaps : 0; }
int MultiStageDsdDecimator::framesFor(size_t dsdBytes) const {
    if (!valid()) return 0;
    return static_cast<int>((carryLen_ + dsdBytes / static_cast<size_t>(numChannels_)) / static_cast<size_t>(bytesPerFrame_));
}
int MultiStageDsdDecimator::groupDelayBits() const { return plan_ ? plan_->delayBits : 0; }
int MultiStageDsdDecimator::leadingTrimFrames() const { return plan_ ? plan_->leadingTrimFrames : 0; }
double MultiStageDsdDecimator::alignResidualFrames() const { return plan_ ? plan_->alignResidualFrames : 0.0; }

size_t MultiStageDsdDecimator::tableBytes() const {
    size_t b = lut_.tab.size() * sizeof(int64_t);
    for (const Fir& f : fir_) b += f.h.size() * sizeof(double);
    return b;
}

size_t MultiStageDsdDecimator::stateBytesPerChannel() const {
    if (numChannels_ < 1) return 0;
    const size_t N = static_cast<size_t>(numChannels_);
    return (hist_.size() + carry_.size()) / N + firHist_.size() * sizeof(double) / N;
}

size_t MultiStageDsdDecimator::scratchBytes() const {
    size_t b = work_.size() + y_.size() * sizeof(double);
    for (const auto& s : stageBuf_) b += s.size() * sizeof(double);
    return b;
}

size_t MultiStageDsdDecimator::memoryBytes() const {
    return tableBytes() + static_cast<size_t>(numChannels_) * stateBytesPerChannel() + scratchBytes();
}

void MultiStageDsdDecimator::reset() {
    if (!valid()) return;
    std::fill(hist_.begin(), hist_.end(), kSeedByte);
    std::fill(firHist_.begin(), firHist_.end(), 0.0);
    std::fill(carry_.begin(), carry_.end(), static_cast<uint8_t>(0));
    carryLen_ = 0;
    started_ = false;
    flushing_ = false;
    flushOwed_ = 0;
}

// ------------------------------------------------------------------------------------------------------------ the hot loop
// Copies `len` bytes of channel `ch`'s virtual stream [carried bytes][planar input, or seed bytes when planar is null] from `pos` to dst.
void MultiStageDsdDecimator::gather(int ch, const uint8_t* planar, size_t perCh, size_t pos, size_t len, uint8_t* dst) const {
    const size_t c0 = carryLen_;
    if (pos < c0 && len > 0) {
        const size_t k = std::min(len, c0 - pos);
        std::memcpy(dst, carry_.data() + static_cast<size_t>(ch) * static_cast<size_t>(bytesPerFrame_) + pos, k);
        dst += k;
        len -= k;
        pos += k;
    }
    if (len > 0) {
        if (planar != nullptr) {
            std::memcpy(dst, planar + static_cast<size_t>(ch) * perCh + (pos - c0), len);
        } else {
            std::memset(dst, kSeedByte, len);
        }
    }
}

// One channel, one slice: nbytes (a whole number of frames) already sit at work_[groups ..). Writes nbytes / bytesPerFrame_ final samples to y.
void MultiStageDsdDecimator::runChannel(int ch, size_t nbytes, double* y) {
    const Lut& L = lut_;
    const int hb = L.groups;
    uint8_t* wk = work_.data();
    std::memcpy(wk, hist_.data() + static_cast<size_t>(ch) * static_cast<size_t>(hb), static_cast<size_t>(hb));
    const int n1 = static_cast<int>(nbytes * 8 / static_cast<size_t>(L.r));       // stage 1 outputs
    for (size_t k = 0; k < fir_.size(); ++k) {                                    // each stage's history to the front of its buffer
        std::memcpy(stageBuf_[k].data(), firHist_.data() + static_cast<size_t>(ch) * firHistPerCh_ + firHistOff_[k],
                    static_cast<size_t>(fir_[k].n - 1) * sizeof(double));
    }
    double* dst = stageBuf_[0].data() + (fir_[0].n - 1);
    {
        const double scale = std::ldexp(1.0, -plans::kStage1FracBits);
        const int64_t* tab = L.tabAligned;
        const size_t stride = L.stride;
        const int G = L.groups;
        if (L.vec4) {                                                             // four outputs per table row
            const long m = L.r / 8;
            const int rows = L.rows;
            std::memset(wk + hb + nbytes, 0, 3 * static_cast<size_t>(m));         // a tail block reads past the slice: zeros, those outputs are discarded
            const uint8_t* w = wk + hb;
            for (int j0 = 0; j0 < n1; j0 += 4) {
                const uint8_t* p = w + static_cast<long>(j0 + 1) * m - 1 + 3 * m;   // the newest byte any of the four windows holds
                v4q a = {0, 0, 0, 0}, b = a;
                int gi = 0;
                for (; gi + 2 <= rows; gi += 2) {
                    a += *reinterpret_cast<const v4q*>(tab + static_cast<size_t>(gi) * stride + static_cast<size_t>(p[-gi]) * 4);
                    b += *reinterpret_cast<const v4q*>(tab + static_cast<size_t>(gi + 1) * stride + static_cast<size_t>(p[-gi - 1]) * 4);
                }
                if (gi < rows) a += *reinterpret_cast<const v4q*>(tab + static_cast<size_t>(gi) * stride + static_cast<size_t>(p[-gi]) * 4);
                a += b;
                const int k = std::min(4, n1 - j0);
                for (int i = 0; i < k; ++i) dst[j0 + i] = static_cast<double>(a[i]) * scale;
            }
        } else {                                                                  // r1 = 4: two outputs per byte
            const uint8_t* w = wk + hb;
            for (size_t q = 0; q < nbytes; ++q) {
                const uint8_t* p = w + q;
                v2q a = {0, 0}, b = a;
                int g = 0;
                for (; g + 2 <= G; g += 2) {
                    a += *reinterpret_cast<const v2q*>(tab + static_cast<size_t>(g) * stride + static_cast<size_t>(p[-g]) * 2);
                    b += *reinterpret_cast<const v2q*>(tab + static_cast<size_t>(g + 1) * stride + static_cast<size_t>(p[-g - 1]) * 2);
                }
                if (g < G) a += *reinterpret_cast<const v2q*>(tab + static_cast<size_t>(g) * stride + static_cast<size_t>(p[-g]) * 2);
                a += b;
                dst[q * 2] = static_cast<double>(a[0]) * scale;
                dst[q * 2 + 1] = static_cast<double>(a[1]) * scale;
            }
        }
        std::memcpy(hist_.data() + static_cast<size_t>(ch) * static_cast<size_t>(hb), wk + nbytes, static_cast<size_t>(hb));   // the last hb bytes of [history][new]
    }
    int nIn = n1;
    for (size_t k = 0; k < fir_.size(); ++k) {
        const Fir& f = fir_[k];
        double* buf = stageBuf_[k].data();
        const int nOut = nIn / f.r;
        double* out = (k + 1 == fir_.size()) ? y : stageBuf_[k + 1].data() + (fir_[k + 1].n - 1);
        firRun(f.h.data(), f.np, buf, f.r, nOut, out);
        std::memcpy(firHist_.data() + static_cast<size_t>(ch) * firHistPerCh_ + firHistOff_[k], buf + nIn,
                    static_cast<size_t>(f.n - 1) * sizeof(double));                // the last n - 1 inputs are the next slice's history
        nIn = nOut;
    }
}

// carry + `perCh` new bytes per channel -> at most `cap` frames into `out` (interleaved), in slices of one production refill.
template <typename T>
int MultiStageDsdDecimator::run(const uint8_t* planar, size_t perCh, int cap, T* out, bool real) {
    const size_t bpf = static_cast<size_t>(bytesPerFrame_);
    const size_t total = carryLen_ + perCh;
    const size_t avail = total / bpf;
    // admit() guarantees cap >= avail (a smaller room was refused with nothing touched; flush asks for exactly the frames it feeds), so every whole frame of
    // carry + input is emitted and what is left in the carry afterwards is only a partial frame, fewer than bpf bytes.
    assert(static_cast<size_t>(cap) >= avail);
    (void)cap;
    const int frames = static_cast<int>(avail);
    if (real && perCh > 0) started_ = true;
    const size_t N = static_cast<size_t>(numChannels_);
    for (int done = 0; done < frames; done += sliceFrames_) {
        const int sf = std::min(sliceFrames_, frames - done);
        const size_t nbytes = static_cast<size_t>(sf) * bpf;
        const size_t pos = static_cast<size_t>(done) * bpf;
        for (int ch = 0; ch < numChannels_; ++ch) {
            gather(ch, planar, perCh, pos, nbytes, work_.data() + lut_.groups);
            runChannel(ch, nbytes, y_.data());
            T* o = out + static_cast<size_t>(done) * N + static_cast<size_t>(ch);
            for (int i = 0; i < sf; ++i) o[static_cast<size_t>(i) * N] = static_cast<T>(y_[static_cast<size_t>(i)]);
        }
    }
    const size_t used = static_cast<size_t>(frames) * bpf;
    {
        const size_t left = total - used;                                         // < bpf: admit() guarantees the room for every whole frame
        uint8_t tmp[kMaxBytesPerFrame];
        for (int ch = 0; ch < numChannels_; ++ch) {
            gather(ch, planar, perCh, used, left, tmp);
            std::memcpy(carry_.data() + static_cast<size_t>(ch) * bpf, tmp, left);
        }
        carryLen_ = left;
    }
    return frames;
}

int MultiStageDsdDecimator::processDouble(const uint8_t* dsdData, size_t dsdBytes, double* pcmOut, int maxOutputFrames) {
    if (const int why = admit(dsdData, dsdBytes, pcmOut != nullptr, maxOutputFrames)) return why;
    return run<double>(dsdData, dsdBytes / static_cast<size_t>(numChannels_), maxOutputFrames, pcmOut, true);
}

int MultiStageDsdDecimator::process(const uint8_t* dsdData, size_t dsdBytes, float* pcmOut, int maxOutputFrames) {
    if (const int why = admit(dsdData, dsdBytes, pcmOut != nullptr, maxOutputFrames)) return why;
    return run<float>(dsdData, dsdBytes / static_cast<size_t>(numChannels_), maxOutputFrames, pcmOut, true);
}

// The refusals of process / processDouble, all BEFORE any state is touched. -1 (kRefused): an unusable handle, a flush already begun (terminal until
// reset()), a negative count, a byte count that is not whole channels, a null input or output. -2 (kRefusedRoom): a room below framesFor(dsdBytes) =
// floor((carry + perCh) / bytesPerFrame): the call would have to leave a whole frame behind, and the core never does (the carry is only ever the < bpf
// bytes of a partial frame). Retry with framesFor().
int MultiStageDsdDecimator::admit(const uint8_t* dsdData, size_t dsdBytes, bool haveOut, int maxOutputFrames) const {
    if (!valid() || flushing_ || maxOutputFrames < 0) return kRefused;
    const size_t N = static_cast<size_t>(numChannels_);
    if (dsdBytes % N != 0) return kRefused;
    const size_t perCh = dsdBytes / N;
    if (perCh > 0 && dsdData == nullptr) return kRefused;
    const size_t needed = (carryLen_ + perCh) / static_cast<size_t>(bytesPerFrame_);
    if (needed > 0 && !haveOut) return kRefused;
    return static_cast<size_t>(maxOutputFrames) >= needed ? 0 : kRefusedRoom;
}

template <typename T>
int MultiStageDsdDecimator::flushImpl(T* out, int maxOutputFrames) {
    if (!valid() || maxOutputFrames <= 0 || out == nullptr) return kRefused;   // no room offered is a refusal, never "finished"
    const size_t bpf = static_cast<size_t>(bytesPerFrame_);
    if (!flushing_) {
        flushing_ = true;
        if (!started_) {
            flushOwed_ = 0;                                                      // nothing real was ever fed: nothing is owed
        } else {
            // owed = the trim, plus one more if a partial frame is completed with the seed (the carry is only ever a partial frame, < bpf bytes)
            flushOwed_ = plan_->leadingTrimFrames + (carryLen_ > 0 ? 1 : 0);
            if (carryLen_ > 0) {
                for (int ch = 0; ch < numChannels_; ++ch) {
                    std::memset(carry_.data() + static_cast<size_t>(ch) * bpf + carryLen_, kSeedByte, bpf - carryLen_);
                }
                carryLen_ = bpf;
            }
        }
    }
    const int want = std::min(maxOutputFrames, flushOwed_);
    if (want <= 0) return 0;
    const size_t perCh = static_cast<size_t>(want) * bpf - carryLen_;             // carryLen_ is 0 or one whole (completed) frame here: it goes first, then seed
    const int got = run<T>(nullptr, perCh, want, out, false);
    flushOwed_ -= got;
    return got;
}

int MultiStageDsdDecimator::flush(float* pcmOut, int maxOutputFrames) { return flushImpl<float>(pcmOut, maxOutputFrames); }
int MultiStageDsdDecimator::flush(double* pcmOut, int maxOutputFrames) { return flushImpl<double>(pcmOut, maxOutputFrames); }

}  // namespace voxmachina
