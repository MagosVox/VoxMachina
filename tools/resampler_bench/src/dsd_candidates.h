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

// resampler_bench: PROTOTYPE kernels for the Sovereign Decimator's candidate shapes.
// BENCH ONLY: nothing here is production source; the production core (app/src/main/cpp/dsd_decimator.*) is not touched, and no coefficient
// is designed here: a candidate is a PLAN FILE written by the Python design tools (tools/dsd_filter_design.py, first principles), and
// this engine only runs it.
//
// THE SHAPE UNDER TEST (textbook multirate decimation by the noble identity, never a peer's plan):
//   stage 1   `lut`  a byte-LUT FIR on the 1-bit stream, decimating by r1 into MULTIBIT samples (int64 table, Q-scaled, exact integer sums);
//   stage k>1 `fir`  a multibit FIR in double, direct form, decimating by r_k (polyphase: only the kept outputs are computed).
// Nothing is ever re-quantized to one bit between stages (stage 1's output is a multibit double and every later stage is double).
//
// The plan file (text):
//     ratio <R>                      total decimation ratio, bits per output frame
//     qlut <bits> / qfir <bits|-1>   optional, the PRECISION STUDY: stage-1 table fractional bits (default 58); the multibit stages' coefficients
//                                    rounded to that many fractional bits (default 0 = double), or to float32 (-1)
//     stage lut <r> <N>              then N coefficients, one per line, oldest tap first (time order); unity DC gain
//     stage fir <r> <N>              likewise
// The product of the stage ratios must equal R.
//
// Convention of every stage: the output after a block of r input samples is  y = sum_j h[j] * x[end - (N-1) + j]  (a causal FIR whose window
// ends at the last sample of the block); the stage's group delay is (N-1)/2 input samples (linear phase).
#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace voxmachina::cand {

struct StagePlan {
    bool lut = false;                 // stage 1 only: the byte-LUT FIR on the bit stream
    int r = 1;                        // decimation of this stage
    std::vector<double> h;            // taps, oldest first
};

struct Plan {
    int ratio = 0;
    int qLut = 58;                    // fractional bits of the stage-1 integer tables (the precision study turns this down; production-grade: 58)
    int qFir = 0;                     // 0: the later stages' coefficients stay double; > 0: rounded to that many fractional bits; -1: to float32
    std::vector<StagePlan> stages;
};

// -> true on success; err explains a failure
bool loadPlan(const char* path, Plan& plan, std::string& err);

class Cascade {
public:
    Cascade(const Plan& plan, int channels);

    // The DOUBLE face. Input planar ([ch0 bytes][ch1 bytes]...), output interleaved. Whole output frames only (bytesPerChannel / (R/8), at most
    // maxFrames); returns the frames produced.
    int processDouble(const uint8_t* planar, size_t bytesTotal, double* out, int maxFrames);
    // The SHIPPING face: the float32 cast of the double result of the SAME hot loop (a scratch of doubles, one cast pass).
    int process(const uint8_t* planar, size_t bytesTotal, float* out, int maxFrames);
    void reset();

    int ratio() const { return ratio_; }
    int channels() const { return channels_; }
    // Group delay of the whole cascade, in output frames, and in input bits.
    double delayFrames() const;
    double delayBits() const;
    // Memory (bytes): tables = everything built once per handle (LUTs + coefficient arrays); state = what one channel retains between calls;
    // scratch = the working buffers of ONE refill of `refillBytes` per channel (shared by the channels in a shared-scratch design).
    struct Memory { size_t tables = 0, statePerChannel = 0, scratch = 0; };
    Memory memory(size_t refillBytes = 4096) const;
    // Counts per output frame, per channel (for the cost model): byte-LUT lookups and multibit multiply-accumulates.
    struct Work { double lookups = 0, macs = 0; };
    Work work() const;
    std::string describe() const;

private:
    struct Lut {
        int r = 0, n = 0, p = 1, groups = 0, hb = 0;   // p: outputs per byte (r < 8) or 1
        bool vec4 = false;                         // r a multiple of 8, at least two stages: four consecutive outputs per table row (TT below)
        int rows = 0;                              // vec4: table rows = groups + 3 (r / 8)
        std::vector<int64_t> tab;                  // [group][256][p] (scalar), or [row][256][4] (vec4); Q kQ
        const int64_t* tabAligned = nullptr;       // tab's first entry rounded up to 64 bytes
    };
    struct Fir {
        int r = 0, n = 0, np = 0;
        std::vector<double> h;                     // padded to np (multiple of 4) with zeros
    };
    struct Chan {
        std::vector<uint8_t> hist;                 // stage 1: the last hb bytes
        std::vector<std::vector<double>> buf;      // stage k>1: [N-1 history][incoming][pad]
    };
    int kQ = 58;

    int ratio_ = 0, channels_ = 0;
    Lut lut_;
    std::vector<Fir> fir_;
    std::vector<Chan> ch_;
    std::vector<uint8_t> work_;
    std::vector<double> y_;
    std::vector<double> yf_;
    std::vector<int> bitsPer_;                     // bits per sample at the input of stage k

    void runChannel(int c, const uint8_t* bytes, size_t nbytes, int frames, double* y);
};

}  // namespace voxmachina::cand
