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

// SourceModel out-of-line definitions. The hot-path methods ComputeP /
// CommitBit live in the header for inlinability; this TU owns Init(),
// ResetFrame() and BuildFilterTables(), the per-frame work.

#include "dst_source_model.h"

namespace voxmachina::dsd::dst {

SourceModel::SourceModel() noexcept {
    Init();
}

void SourceModel::Init() noexcept {
    for (unsigned c = 0; c < kMaxChannels; ++c) {
        hist_lo_[c] = 0u;
        hist_hi_[c] = 0u;
    }
    hdr_ = nullptr;
    ctx_ = nullptr;
}

void SourceModel::ResetFrame(const ParsedFrameHeader& hdr,
                             const FrameHeaderContext& ctx) noexcept {
    hdr_ = &hdr;
    ctx_ = &ctx;

    uint32_t built = 0u;  // bit f set once filter f's tables are built
    for (unsigned ch = 0; ch < ctx.n_channels && ch < kMaxChannels; ++ch) {
        // Build the tables of every filter the frame references, from this
        // frame's coefficients (the header is overwritten per frame; nothing
        // is kept across frames). These are exactly the filters ComputeP can
        // select: the parser gives every channel >= 1 segment and every
        // element < kMaxFilters. A filter shared by segments or channels is
        // built once.
        const unsigned ns = hdr.filter_seg.nr_of_segments[ch];
        for (unsigned s = 0; s < ns; ++s) {
            const unsigned filter_nr = hdr.filter_map.element[ch][s];
            if (filter_nr < kMaxFilters && (built & (1u << filter_nr)) == 0u) {
                built |= 1u << filter_nr;
                BuildFilterTables(filter_nr, hdr.filters.pred_order[filter_nr],
                                  hdr.filters.coef[filter_nr]);
            }
        }

        // §10.7.2.3.1: Y[m] = (-1)^m for -N <= m < 0.
        // i.e. the N most-recent slots are alternating +1 / -1, with
        // Y[-1] = -1 (since (-1)^(-1) = -1), Y[-2] = +1, Y[-3] = -1, ...
        // Walking backwards from most-recent (i = 0 → Y[-1]):
        //   Y[-1-i] = (-1)^(1+i): i even → -1, i odd → +1.
        // Register bit i = Y[-1-i]: 0 (-1) at even i, 1 (+1) at odd i,
        // i.e. 0xAA in every byte. The pattern fills all 128 bits, so it
        // holds for every filter's N; each table ignores the bits of taps
        // >= N.
        hist_lo_[ch] = 0xAAAAAAAAAAAAAAAAull;
        hist_hi_[ch] = 0xAAAAAAAAAAAAAAAAull;
    }
    for (unsigned ch = ctx.n_channels; ch < kMaxChannels; ++ch) {
        hist_lo_[ch] = 0u;
        hist_hi_[ch] = 0u;
    }
}

void SourceModel::BuildFilterTables(unsigned f, unsigned N,
                                    const int16_t* H) noexcept {
    // Group g covers taps 8g..8g+7; only taps < N exist (coef[f][k >= N]
    // may hold an earlier frame's values and is never read). For each
    // built group: T[0] = -Σ H over the group's taps (every bit -1), and
    // setting bit b of v flips tap 8g+b from -1 to +1, adding 2*H[8g+b]:
    //   T[v | (1 << b)] = T[v] + 2*H[8g+b]   for v < (1 << b),
    // or + 0 when 8g+b >= N, so the bits of absent taps never matter.
    if (N > kMaxPredOrder) N = kMaxPredOrder;  // parser guarantees [1, 128]
    const unsigned n_groups = (N + 7u) >> 3;
    for (unsigned g = 0; g < n_groups; ++g) {
        int16_t* const T = fir_table_[f][g];
        int32_t d[8];
        int32_t base = 0;
        for (unsigned b = 0; b < 8u; ++b) {
            const unsigned k = 8u * g + b;
            const int32_t h = (k < N) ? static_cast<int32_t>(H[k]) : 0;
            base -= h;
            d[b] = 2 * h;
        }
        T[0] = static_cast<int16_t>(base);
        for (unsigned b = 0; b < 8u; ++b) {
            const unsigned half = 1u << b;
            for (unsigned v = 0; v < half; ++v) {
                T[v + half] = static_cast<int16_t>(T[v] + d[b]);
            }
        }
    }
}

} // namespace voxmachina::dsd::dst
