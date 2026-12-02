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

// Source Model per ISO/IEC 14496-3 Subpart 10 §10.7.2.3 and Figure 10.12.
//
// Per-channel state machine that, for one bit at a time, computes:
//   1) Z[n] = Σ_{i=0..N-1} Y[n-1-i] * H[i]         — predictor output
//   2) F[n] = (Z[n] >= 0) ? 1 : 0                   — Q-function (sign)
//   3) P[n] = T[min(|Z|>>3, L-1)]  (half-prob override during boot)
//   4) Caller invokes ArithDecoder::DecodeBit(P) to get E[n]
//   5) X[n] = E[n] XOR F[n]                         — emitted DSD bit
//   6) Y[n] = (X[n] == 1) ? +1 : -1                 — update history
//
// Initialization (§10.7.2.3.1):
//   Y[m] = (-1)^m for -N <= m < 0
// We populate the N most-recent history slots of each channel with this
// alternating-sign pattern at frame start.
//
// History representation: byte-table
// FIR. Per channel a 128-bit shift register of the history (bit i =
// Y[n-1-i], 1 = +1, 0 = -1), and per referenced filter ceil(N/8) (<= 16)
// tables of 256 partial sums built in ResetFrame. Z is the sum of one table
// entry per 8 taps — the same exact int32_t sum as the 128-tap loop.
//
// Invariants:
//   - Predictor state resets cleanly at each frame boundary.
//   - NO allocations per frame / per bit. All storage (history and the
//     kMaxFilters filter tables) is fixed-size member storage.
//   - Mono routing is admitted (caller supplies n_channels = 1); we
//     do not channel-duplicate inside the source model — that is the
//     engine's job at the byte-source layer.
//
// Cross-reference discipline: this code is authored from the spec's
// §10.7.2.3 prose and Figure 10.12 directly. The FIR convolution shape
// is universal; the int8_t/int16_t register sizing tracks Table 10.23
// and §10.6.2.1.2.8's coefficient range.

#pragma once

#include <cstdint>

#include "dst_frame_header.h"
#include "dst_ptable.h"

namespace voxmachina::dsd::dst {

// Per-channel predictor + bit emitter. Stateless across frames once
// ResetFrame() is invoked. All state is fixed-size POD inside the class.
// sizeof ≈ 147 KB (the filter tables): heap-allocated in production (inside
// DstFileEngine); keep it off small-stack threads.
class SourceModel {
public:
    SourceModel() noexcept;

    // Capacity reset; should be called once per decoder lifetime. A
    // defensive zero of the history storage. The filter tables are not
    // touched: correctness never depends on their initial contents, since
    // ResetFrame builds every row ComputeP can read.
    void Init() noexcept;

    // Per-frame reset:
    //   - For each channel up to n_channels: write the alternating-sign
    //     initialization pattern (§10.7.2.3.1) into the whole history.
    //   - Build the tables of every filter the frame's filter map
    //     references, from this frame's coefficients.
    //   - Cache pointers to the parsed header for fast per-bit lookup.
    //
    // No allocation. No I/O.
    void ResetFrame(const ParsedFrameHeader& hdr,
                    const FrameHeaderContext& ctx) noexcept;

    // Compute Z[n] for one channel/bit, return the corresponding
    // probability P[n] in [1, 128] (Half_Prob override applied) plus the
    // F[n] sign in *out_f.
    //
    // `channel_index`   in [0, n_channels)
    // `bit_index_in_ch` in [0, frame_length * 8)   — the bit number n
    //                                                 within the channel.
    //
    // Hot-path inline candidate. Returns 0 if the lookup fails (which
    // can only happen on programmer error, since header parsing has
    // already validated all indices).
    inline uint32_t ComputeP(unsigned channel_index,
                             uint32_t bit_index_in_ch,
                             uint8_t* out_f) noexcept;

    // After ArithDecoder::DecodeBit(P) yields E, complete the cycle:
    //   X = E XOR F
    //   Y = (X==1) ? +1 : -1
    // Append Y to the channel's history.
    //
    // Returns X — the DSD bit to emit.
    inline uint8_t CommitBit(unsigned channel_index,
                             uint8_t E,
                             uint8_t F) noexcept;

private:
    // Per-channel 128-bit history register: bit i of (hist_hi_:hist_lo_) is
    // Y[n-1-i] (bit 0 = newest), 1 for +1 and 0 for -1. hist_lo_ holds taps
    // 0..63, hist_hi_ taps 64..127.
    uint64_t hist_lo_[kMaxChannels] = {};
    uint64_t hist_hi_[kMaxChannels] = {};

    // Filter tables: fir_table_[f][g][v] = Σ_{b=0..7, 8g+b < N} ±H[8g+b],
    // + where bit b of v is 1, - where it is 0 (N = Pred_Order of filter f).
    // |entry| <= 8 * 256 = 2048, so int16_t holds it exactly. Only groups
    // g < ceil(N/8) are built and read. Each 256-entry row is padded by 64
    // bytes, following the decimator's power-of-two-stride lesson
    // (dsd_decimator.cpp, kRowPadWords); its effect on these 512-byte rows
    // is not measured. Correctness never depends on the table's initial
    // contents: every row ComputeP can read is built in ResetFrame first.
    static constexpr unsigned kFirGroups   = kMaxPredOrder / 8u;   // 16
    static constexpr unsigned kFirRowWords = 256u + 32u;           // + 64 B
    int16_t fir_table_[kMaxFilters][kFirGroups][kFirRowWords];

    // Builds groups 0..ceil(N/8)-1 of filter f's tables from taps
    // H[0..N-1]. Called from ResetFrame for each referenced filter.
    void BuildFilterTables(unsigned f, unsigned N, const int16_t* H) noexcept;

    // Cached pointers — borrowed, frame-static.
    const ParsedFrameHeader*    hdr_ = nullptr;
    const FrameHeaderContext*   ctx_ = nullptr;

    // Helper: Filter_N(n) per §10.7.2.3. Given a bit index n in the
    // channel, returns the segment index in [0, nr_of_segments). Uses a
    // linear scan; the maximum segment count is 4 (filters) or 8
    // (ptables) so this is cache-friendly and branch-predictor-friendly.
    inline unsigned SegmentIndexForBit(
        const SegmentationResult& seg,
        unsigned channel_index,
        uint32_t bit_index_in_ch) const noexcept;
};

// ──────────────────────────────────────────────────────────────────────────
// Inline definitions — hot path. Kept in header so the compiler can
// inline through the per-bit loop in dst_frame_decoder.cpp.
// ──────────────────────────────────────────────────────────────────────────

inline unsigned SourceModel::SegmentIndexForBit(
    const SegmentationResult& seg,
    unsigned channel_index,
    uint32_t bit_index_in_ch) const noexcept {
    // §10.7.2.3: Seg is the segment such that
    //   Start[Seg] <= (n >> 3) < Start[Seg+1].
    // n >> 3 is the byte index of bit n. Start[] is in bytes.
    const uint32_t byte_index = bit_index_in_ch >> 3;
    const unsigned ns = seg.nr_of_segments[channel_index];
    // Common case: bit is in the last segment.
    if (ns == 0u) return 0u;
    if (byte_index >= seg.start[channel_index][ns - 1]) return ns - 1;
    // Linear scan; ns <= 8.
    for (unsigned s = 0; s + 1 < ns; ++s) {
        if (byte_index < seg.start[channel_index][s + 1]) return s;
    }
    return ns - 1;  // safety fall-through
}

inline uint32_t SourceModel::ComputeP(unsigned channel_index,
                                      uint32_t bit_index_in_ch,
                                      uint8_t* out_f) noexcept {
    if (hdr_ == nullptr || ctx_ == nullptr) {
        *out_f = 0;
        return 1u;
    }

    // Filter for this segment.
    const unsigned filter_seg = SegmentIndexForBit(
        hdr_->filter_seg, channel_index, bit_index_in_ch);
    const unsigned filter_nr = hdr_->filter_map.element[channel_index][filter_seg];
    const unsigned N = hdr_->filters.pred_order[filter_nr];

    // Z[n] = Σ_{i=0..N-1} Y[n-1-i] * H[i]
    // Y[n-1-i] is bit i of the channel's history register.
    //
    // Accumulator is int32_t to avoid trapping on intermediate overflow,
    // but per Table 10.23 the predictor register is int16_t — we truncate
    // (modulo 2^16, two's-complement) before sign/abs extraction. This is
    // load-bearing: per-tap contributions are ±256 (9-bit signed coef ×
    // ±1 history), and 128 taps can sum to ±32768 — right at the int16_t
    // boundary. Real-content transients DO exceed this. Without the
    // truncation, sign(Z) and |Z| disagree with the encoder on overflow,
    // shifting the ptable index, shifting P, and drifting the arith
    // decoder's wire-bit consumption rate (a 16-bit/channel shortage in
    // the decoded frame length).
    //
    // Cross-reference (read-only, no code derived):
    // FFmpeg `libavcodec/dstdec.c:351-355` writes the sum to
    // `const int16_t predict`, achieving the same truncation as a
    // language-level side-effect of the declared type.
    // Byte-table form of the sum. Split the taps into groups of 8:
    // group g covers taps 8g..8g+7, i.e. history bits 8g..8g+7 of the
    // register, which form the byte v = (reg >> 8g) & 0xFF. The group's
    // contribution Σ_b Y[n-1-(8g+b)] * H[8g+b] is a function of v alone,
    // and fir_table_[f][g][v] holds exactly that value (taps >= N
    // contribute nothing). Summing one entry per group gives the direct
    // 128-tap loop's integer sum term for term regrouped; every partial sum
    // is an exact integer (|Z_acc| <= 128 * 256), so Z_acc is bit-identical
    // to that loop's Z_acc before the truncation below. Groups g >= ceil(N/8) are not summed (their tables are not
    // built for this filter). The filter is re-derived per bit above, so a
    // mid-frame segment switch selects the new filter's tables at once.
    const unsigned n_groups = (N + 7u) >> 3;
    const int16_t (*const T)[kFirRowWords] = fir_table_[filter_nr];
    int32_t Z_acc = 0;
    const unsigned lo_groups = n_groups < 8u ? n_groups : 8u;
    uint64_t w = hist_lo_[channel_index];
    for (unsigned g = 0; g < lo_groups; ++g, w >>= 8) {
        Z_acc += T[g][w & 0xFFu];
    }
    w = hist_hi_[channel_index];
    for (unsigned g = 8u; g < n_groups; ++g, w >>= 8) {
        Z_acc += T[g][w & 0xFFu];
    }
    const int16_t predict = static_cast<int16_t>(Z_acc);
    const int32_t Z = static_cast<int32_t>(predict);

    // F[n] per Q-function — sign of the (truncated int16_t) predictor.
    *out_f = (Z >= 0) ? 1u : 0u;

    // P[n]: half-prob override during the first Pred_Order bits if
    // Half_Prob[ch] == 1.
    if (hdr_->half_prob[channel_index] == 1u && bit_index_in_ch < N) {
        return 128u;  // p = 1/2 → P_one = 128
    }

    const unsigned ptable_seg = SegmentIndexForBit(
        hdr_->ptable_seg, channel_index, bit_index_in_ch);
    const unsigned ptable_nr = hdr_->ptable_map.element[channel_index][ptable_seg];
    const unsigned L = hdr_->ptables->Len(ptable_nr);
    // P[n] = T[ min(|Z|>>3, L-1) ] — abs of int16_t-truncated predictor.
    // INT16_MIN handling: promote to int32_t before negation so -(-32768)
    // yields 32768 (not undefined-behavior wrap). FFmpeg's FFABS macro
    // has the same property by virtue of int promotion on int16_t input.
    uint32_t abs_z = static_cast<uint32_t>(Z < 0 ? -Z : Z);
    uint32_t entry_nr = abs_z >> 3;
    if (entry_nr >= L) entry_nr = L - 1u;
    const int32_t p = hdr_->ptables->POne(ptable_nr, entry_nr);
    // PTableStore guarantees [1, 128]; the cast is safe.
    return static_cast<uint32_t>(p);
}

inline uint8_t SourceModel::CommitBit(unsigned channel_index,
                                      uint8_t E,
                                      uint8_t F) noexcept {
    const uint8_t X = static_cast<uint8_t>(E ^ F);
    // Y = (X==1) ? +1 : -1, stored as bit 1 / 0 at bit 0; the oldest bit
    // (127) falls off.
    const uint64_t y_bit = (X == 1u) ? 1u : 0u;
    uint64_t& lo = hist_lo_[channel_index];
    hist_hi_[channel_index] = (hist_hi_[channel_index] << 1) | (lo >> 63);
    lo = (lo << 1) | y_bit;
    return X;
}

} // namespace voxmachina::dsd::dst
