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

// The EXACT REFERENCE and the shared cell/input tables of the convolver / graphic-EQ measurement.
//
// Header-only and free of every production SYMBOL but the dd_math.h arithmetic kit (through equal_depth_reference.h), so that the SAME bytes are compiled into (a)
// equal_depth_tests.cpp and (b) the one-shot freezer (equal_depth_freezer.cpp, `g2` mode), which links the float32 convolver / fir_synthesis /
// eq_processor from a `git archive` snapshot. The cells, the IRs, the graphic band tables and the reference therefore cannot drift between the frozen float32
// reading and the live double reading.
//
// WHAT IS HERE
//   * the 6 cells: the graphic EQ (4,096 taps at 44.1 kHz block 256, 65,536 taps at 768 kHz block 1,024) through the real eq path; the room IR (4,096 / 65,536 taps, block 1,024) through the
//     convolver directly; the private convolver at block 256 (4,096 / 65,536 taps) through the convolver directly (the 65,536 one is not a production EQ tier);
//   * the graphic band tables (one realistic table per tier, stated at graphicTable());
//   * the room IRs: seeded decaying noise, unit L2 norm, float32 values (so the IR is exact in double);
//   * the exact reference: DIRECT time-domain convolution in double-double (dd_math.h twoProd / ddAdd), no libm, deterministic. It is multithreaded over output groups;
//     every output is computed by one thread in one fixed order, so the bytes do not depend on the thread count.
//
// The reference is DEFINED by the taps it is handed. For the room and private cells those are the float32 IR widened exactly. For the graphic cells they are the UNIT'S OWN
// published taps (the arithmetic yardstick): the design shift of the taps is reported separately by the tests.
#pragma once

#include "equal_depth_reference.h"

#include <atomic>
#include <thread>

namespace equal_depth {

enum ConvKind { kGraphicEq = 0, kRoomConvolver = 1, kPrivateConvolver = 2 };

constexpr int kConvCellCount = 7;
// The EQ's private graphic convolver block, mirrored from eq_processor.h (this header includes no production header; a test asserts the mirror equals eq_fir_block_for_rate):
// 1024 at >= 705,600 Hz (the 65,536-tap tier), 256 below (352.8 / 384 kHz included). The frozen float32 fixture ran 256 at every rate (kEqFirBlockStandard is
// also the latency it carries).
constexpr int kEqFirBlockStandard = 256;
constexpr int kEqFirBlockTop = 1024;
constexpr int kEqFirTopTierAboveHz = 480000;  // every rate ABOVE 480 kHz has the 65,536-tap top tier (compute_fir_tap_count)
constexpr int eqFirBlockForRate(int sampleRate) { return sampleRate > kEqFirTopTierAboveHz ? kEqFirBlockTop : kEqFirBlockStandard; }

struct ConvCell {
    const char* name;
    ConvKind kind;
    int sampleRate;
    int taps;        // per channel
    int block;       // the convolver's block (the graphic cells run the EQ's tier block: 256 below 352.8 kHz, 1,024 at and above)
    int irChannels;  // direct cells: 1 or 2 (the graphic taps are mono)
    int callFrames;  // graphic cells: frames per eq_process call (sample rate / 100, the USB-iso chunk the EQ's output ring is sized for)
};

inline const std::vector<ConvCell>& convCells() {
    static const std::vector<ConvCell> table = {
        {"graphicEq_4096taps_44k1_block256", kGraphicEq, 44100, 4096, eqFirBlockForRate(44100), 1, 441},
        {"graphicEq_65536taps_768k_block1024", kGraphicEq, 768000, 65536, eqFirBlockForRate(768000), 1, 7680},
        {"roomIR_4096taps_block1024", kRoomConvolver, 48000, 4096, 1024, 2, 1024},
        {"roomIR_65536taps_block1024", kRoomConvolver, 48000, 65536, 1024, 2, 1024},
        {"privateConv_4096taps_block256", kPrivateConvolver, 44100, 4096, kEqFirBlockStandard, 1, kEqFirBlockStandard},
        // NOT a production EQ configuration: the EQ runs block 1,024 at 768 kHz. Kept as a convolver cell at block 256, the small-block / many-partition geometry (P = 86).
        {"privateConv_65536taps_block256", kPrivateConvolver, 768000, 65536, kEqFirBlockStandard, 1, kEqFirBlockStandard},
        // The 352.8 kHz graphic tier (32,768 taps): block 256. Cell 6 so the first six cells keep their indices.
        {"graphicEq_32768taps_352k8_block256", kGraphicEq, 352800, 32768, eqFirBlockForRate(352800), 1, 3528},
    };
    return table;
}

// ------------------------------------------------------------------------------------------------------------------------------
// The graphic band tables (stated). Both are flat-extended by the synthesis outside their outermost bands.
//   cell 0 (44.1 kHz): a classic ten-band graphic equaliser, the "consumer V curve": 31.5 Hz .. 16 kHz octave centres,
//                      +5 +4 +2 0 -1 -2 0 +2 +3 +1 dB (largest +5 dB: the unit's pre-gain attenuates 5 dB).
//   cell 1 (768 kHz):  the 31-band ISO third-octave graphic equaliser, 20 Hz .. 20 kHz, a gentle "loudness contour": bass lift, a mid scoop, an upper-presence lift and a treble
//                      roll-off, -3 .. +4 dB (largest +4 dB: the pre-gain attenuates 4 dB).
// ------------------------------------------------------------------------------------------------------------------------------
struct GraphicBandSpec {
    float freq;
    float gainDb;
};

inline const std::vector<GraphicBandSpec>& graphicTable(int cell) {
    static const std::vector<GraphicBandSpec> tenBand = {{31.5f, 5.0f}, {63.0f, 4.0f},   {125.0f, 2.0f},  {250.0f, 0.0f},  {500.0f, -1.0f},
                                                          {1000.0f, -2.0f}, {2000.0f, 0.0f}, {4000.0f, 2.0f}, {8000.0f, 3.0f}, {16000.0f, 1.0f}};
    static const std::vector<GraphicBandSpec> iso31 = {
        {20.0f, 4.0f},   {25.0f, 4.0f},   {31.5f, 4.0f},   {40.0f, 3.0f},    {50.0f, 3.0f},    {63.0f, 2.0f},    {80.0f, 2.0f},    {100.0f, 1.0f},
        {125.0f, 1.0f},  {160.0f, 0.0f},  {200.0f, 0.0f},  {250.0f, 0.0f},   {315.0f, -1.0f},  {400.0f, -1.0f},  {500.0f, -1.0f},  {630.0f, -2.0f},
        {800.0f, -2.0f}, {1000.0f, -2.0f}, {1250.0f, -1.0f}, {1600.0f, -1.0f}, {2000.0f, 0.0f},  {2500.0f, 1.0f},  {3150.0f, 2.0f},  {4000.0f, 3.0f},
        {5000.0f, 3.0f}, {6300.0f, 2.0f}, {8000.0f, 1.0f}, {10000.0f, 0.0f}, {12500.0f, -1.0f}, {16000.0f, -2.0f}, {20000.0f, -3.0f}};
    return cell == 0 ? tenBand : iso31;
}

// ------------------------------------------------------------------------------------------------------------------------------
// The room / private IRs: seeded decaying noise. Per channel: xorshift64* uniform noise times a geometric envelope that falls 60 dB over the IR (the ratio is
// exp(-3 ln10 / taps) from the dd kit, then plain double products: deterministic, no libm), normalised to unit L2 norm in double, cast to float32. INTERLEAVED when
// channels == 2 (the convolver's IR layout).
// ------------------------------------------------------------------------------------------------------------------------------
inline std::vector<float> makeSeededDecayingNoiseIr(int taps, int channels) {
    std::vector<float> ir(static_cast<size_t>(taps) * channels);
    const double ratio = ddExp(ddDiv(ddMulD(kLn10, -3.0), ddOf(static_cast<double>(taps)))).hi;
    for (int ch = 0; ch < channels; ++ch) {
        XorShift rng{0xA24BAED4963EE407ULL ^ (static_cast<uint64_t>(ch + 1) * 0x9FB21C651E98DF25ULL) ^ (static_cast<uint64_t>(taps) << 17)};
        std::vector<double> h(static_cast<size_t>(taps));
        double env = 1.0, energy = 0.0;
        for (int k = 0; k < taps; ++k) {
            h[static_cast<size_t>(k)] = rng.uniform() * env;
            energy += h[static_cast<size_t>(k)] * h[static_cast<size_t>(k)];
            env *= ratio;
        }
        const double norm = 1.0 / std::sqrt(energy);
        for (int k = 0; k < taps; ++k) ir[static_cast<size_t>(k) * channels + ch] = static_cast<float>(h[static_cast<size_t>(k)] * norm);
    }
    return ir;
}

/** One channel of an interleaved float IR, widened exactly. */
inline std::vector<double> irChannelOf(const std::vector<float>& ir, int channels, int ch) {
    std::vector<double> h(ir.size() / static_cast<size_t>(channels));
    for (size_t k = 0; k < h.size(); ++k) h[k] = ir[k * channels + static_cast<size_t>(ch)];
    return h;
}

// ------------------------------------------------------------------------------------------------------------------------------
// The exact reference: direct convolution in double-double.
//   y[n] = gain * sum_{k=0}^{taps-1} h[k] x[n - delay - k]   for n >= delay, 0 for n < delay;  x[t] = 0 for t < 0.
// `delay` is the graphic cells' 256-frame latency (one pre-rolled block); `gain` is the unit's published pre-gain.
// ------------------------------------------------------------------------------------------------------------------------------
template <typename F>
void parallelFor(int n, int grain, F&& body) {
    const unsigned hw = std::thread::hardware_concurrency();
    const int threads = static_cast<int>(std::max(1u, std::min(hw > 2 ? hw - 2 : 1u, 30u)));
    std::atomic<int> next{0};
    auto worker = [&] {
        for (;;) {
            const int s = next.fetch_add(grain);
            if (s >= n) return;
            const int e = std::min(n, s + grain);
            for (int i = s; i < e; ++i) body(i);
        }
    };
    std::vector<std::thread> pool;
    for (int t = 1; t < threads; ++t) pool.emplace_back(worker);
    worker();
    for (std::thread& t : pool) t.join();
}

/** One channel: writes y[delay + m] (m = 0 .. x.size() - delay - 1) into hi[(delay + m) * stride], lo[...] (the caller zeroes the n < delay region). */
inline void convolveChannelDD(const double* h, int nh, const std::vector<double>& x, int delay, double gain, double* hi, double* lo, size_t stride) {
    const int nx = static_cast<int>(x.size());
    const int nOut = nx - delay;
    if (nOut <= 0) return;
    auto store = [&](int m, DD acc) {
        const DD y = gain == 1.0 ? acc : ddMulD(acc, gain);
        hi[static_cast<size_t>(delay + m) * stride] = y.hi;
        lo[static_cast<size_t>(delay + m) * stride] = y.lo;
    };
    std::vector<int> nz;  // a sparse input (the impulse) takes the sparse path: the same sum with the zero terms dropped
    for (int t = 0; t < nx && nz.size() <= 64; ++t)
        if (x[static_cast<size_t>(t)] != 0.0) nz.push_back(t);
    if (nz.size() <= 64) {
        for (int m = 0; m < nOut; ++m) {
            DD acc = ddOf(0.0);
            for (int t : nz) {
                const int k = m - t;
                if (k >= 0 && k < nh) acc = ddAdd(acc, twoProd(h[k], x[static_cast<size_t>(t)]));
            }
            store(m, acc);
        }
        return;
    }
    constexpr int G = 8;  // outputs per group: independent accumulator chains, so the dd adds pipeline
    std::vector<double> xp(static_cast<size_t>(nh - 1) + static_cast<size_t>(nx) + G, 0.0);
    std::copy(x.begin(), x.end(), xp.begin() + (nh - 1));
    const int groups = (nOut + G - 1) / G;
    parallelFor(groups, 8, [&](int g) {
        const int m0 = g * G;
        DD acc[G];
        for (int j = 0; j < G; ++j) acc[j] = ddOf(0.0);
        const int kmax = std::min(nh - 1, m0 + G - 1);  // beyond it x[m - k] < 0 for every output of the group: exact zeros
        for (int k = 0; k <= kmax; ++k) {
            const double hk = h[k];
            const double* p = xp.data() + (nh - 1) + m0 - k;
            for (int j = 0; j < G; ++j) acc[j] = ddAdd(acc[j], twoProd(hk, p[j]));
        }
        for (int j = 0; j < G && m0 + j < nOut; ++j) store(m0 + j, acc[j]);
    });
}

/** Stereo: the signal's channel `ch` (interleaved float32 `in`) is convolved with `irPerChannel[ch]` (nh taps), delayed and scaled. */
inline Reference convolveReferenceDD(const std::vector<std::vector<double>>& irPerChannel, int nh, const std::vector<float>& in, int delay, double gain) {
    Reference ref;
    ref.hi.assign(in.size(), 0.0);
    ref.lo.assign(in.size(), 0.0);
    const int frames = static_cast<int>(in.size() / kChannels);
    for (int ch = 0; ch < kChannels; ++ch) {
        std::vector<double> x(static_cast<size_t>(frames));
        for (int n = 0; n < frames; ++n) x[static_cast<size_t>(n)] = in[static_cast<size_t>(n) * kChannels + ch];
        convolveChannelDD(irPerChannel[static_cast<size_t>(ch)].data(), nh, x, delay, gain, ref.hi.data() + ch, ref.lo.data() + ch, kChannels);
    }
    return ref;
}

/** The reference of one convolver-direct cell (room / private): the float32 IR widened exactly, no delay, no gain. */
inline Reference directCellReference(const ConvCell& cell, const std::vector<float>& ir, const std::vector<float>& in) {
    std::vector<std::vector<double>> per(2);
    for (int ch = 0; ch < 2; ++ch) per[static_cast<size_t>(ch)] = irChannelOf(ir, cell.irChannels, cell.irChannels == 2 ? ch : 0);
    return convolveReferenceDD(per, cell.taps, in, 0, 1.0);
}

}  // namespace equal_depth
