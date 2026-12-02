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

// Audio_Frame header parser implementation. Authored from
// ISO/IEC 14496-3 Subpart 10 Tables 10.4 / 10.5 / 10.6 / 10.7 / 10.8 /
// 10.9 / 10.10 / 10.11 / 10.13 / 10.14 and §10.6.2.1.2.x semantics.
//
// Discipline (clean-room): variable names and control-flow shape follow
// the spec syntax tables, not libdstdec or FFmpeg dstdec.c. Where the
// spec uses 1-based Channel_Nr / Seg_Nr indexing, this code uses 0-based
// internally; the mapping is documented inline at each loop.

#include "dst_frame_header.h"

#include <algorithm>  // std::min

namespace voxmachina::dsd::dst {

namespace {

// Table 10.16 — bits used to encode Scaled_Length given Range.
// 1 if 2^(n-1) <= Range < 2^n; or n=1 for Range==1.
inline unsigned BitsForRange(uint32_t range) noexcept {
    if (range <= 1u) return 1u;
    unsigned n = 0;
    uint32_t v = range;
    while (v > 0u) { ++n; v >>= 1; }
    return n;  // ⌈log2(range+1)⌉
}

// Table 10.17 — bits used to encode Element given Nr_Of_Elements. Zero
// when Nr_Of_Elements == 0 (the first element of channel 1 is implicit
// zero per §10.6.2.1.2.6.2.2.1).
inline unsigned BitsForElement(unsigned nr_of_elements) noexcept {
    if (nr_of_elements == 0u) return 0u;
    unsigned n = 0;
    unsigned v = nr_of_elements;
    while (v > 0u) { ++n; v >>= 1; }
    return n;
}

// Sign-extend a 9-bit two's-complement field read MSB-first.
inline int16_t SignExtend9(uint32_t v) noexcept {
    const uint32_t sign = (v >> 8) & 0x1u;
    if (sign == 0u) return static_cast<int16_t>(v & 0xFFu);
    return static_cast<int16_t>(static_cast<int32_t>(v) - 512);
}

// MINSEGLEN per §10.6.2.1.2.5.2.2.2:
//   Filter_Segmentation:            128 bytes
//   Ptable_Segmentation:              4 bytes
//   Filter_And_Ptable_Segmentation: 128 bytes
// Call sites pass these as literal constants to ParseChannelSegmentation.

// CC_Method → CCPO (Table 10.19).
constexpr unsigned kCcpoByCcMethod[3] = {1u, 2u, 3u};
// CC_Method → CCPC (Table 10.20). Encoded as fixed-point eighths so the
// rounding step in Table 10.13 (Delta8/8 with trunc) is exact integer
// arithmetic. Row 2 (`10`): CCPC = {-9/8, -5/8, 6/8} → eighths {-9,-5,6}.
//
// FFmpeg's `fsets_code_pred_coeff` in `libavcodec/dstdec.c:46-48` carries
// numerically identical values — this is forced by the spec's ×8
// fractional-eighths derivation (Table 10.20). Clean-room: independent
// derivation; no code derived from FFmpeg.
constexpr int kCcpcEighthsByCcMethod[3][3] = {
    { -8,  0, 0 },   // CC_Method 00: CCPC = {-1}        → eighths -8
    { -16, 8, 0 },   // CC_Method 01: CCPC = {-2, 1}     → eighths {-16, 8}
    { -9, -5, 6 },   // CC_Method 10: CCPC = {-9/8, -5/8, 6/8} (eighths)
};

}  // namespace

// ──────────────────────────────────────────────────────────────────────────
// Channel_Segmentation (§10.6.2.1.2.5.2.2 / Table 10.7)
// ──────────────────────────────────────────────────────────────────────────

FrameHeaderStatus FrameHeaderParser::ParseChannelSegmentation(
    BitReader& r,
    uint32_t frame_length,
    unsigned channel_index,
    unsigned role_max_segs,
    unsigned min_seg_len,
    bool* resolution_read,
    uint32_t* resolution,
    SegmentationResult& seg) const noexcept {
    unsigned nr_of_segments = 1u;
    uint32_t start_pos = 0u;
    seg.start[channel_index][0] = 0u;

    while (true) {
        // End_Of_Channel_Segm: 1 bit, BsMsbf. (Spec Table 10.7 shows this
        // bit consumed at top of loop; if it is 1, loop terminates.)
        const uint32_t eos = r.ReadBits(1);
        if (r.exhausted()) return FrameHeaderStatus::kUnderRead;
        if (eos == 1u) break;

        // Resolution: read once across all channels of this role, on the
        // first channel that has >1 segment.
        if (!*resolution_read) {
            const uint32_t res = r.ReadBits(13);  // 13 bits per Table 10.7
            if (r.exhausted()) return FrameHeaderStatus::kUnderRead;
            // Spec §10.6.2.1.2.5.2.2.2: 1 ≤ Resolution ≤ Frame_Length - MINSEGLEN.
            if (res < 1u || res > frame_length - min_seg_len) {
                return FrameHeaderStatus::kSegmentationCorrupt;
            }
            *resolution = res;
            *resolution_read = true;
        }

        // Compute Range per §10.6.2.1.2.5.2.2.3 to know how many bits
        // Scaled_Length occupies.
        const uint32_t remaining = frame_length - start_pos;
        if (remaining < min_seg_len) {
            return FrameHeaderStatus::kSegmentationCorrupt;
        }
        const uint32_t range_raw = (remaining - min_seg_len) / *resolution;
        // Range minimum is 1 per spec.
        const uint32_t range = (range_raw == 0u) ? 1u : range_raw;
        const unsigned scaled_bits = BitsForRange(range);

        const uint32_t scaled_length = r.ReadBits(scaled_bits);
        if (r.exhausted()) return FrameHeaderStatus::kUnderRead;
        if (scaled_length == 0u) {
            // Spec implies Scaled_Length ≥ 1 because Segment_Length must
            // ≥ MINSEGLEN > 0.
            return FrameHeaderStatus::kSegmentationCorrupt;
        }

        const uint64_t seg_len64 = static_cast<uint64_t>(*resolution)
                                   * static_cast<uint64_t>(scaled_length);
        if (seg_len64 < min_seg_len || seg_len64 > remaining - min_seg_len) {
            // Segment must leave at least MINSEGLEN for the remainder.
            return FrameHeaderStatus::kSegmentationCorrupt;
        }
        const uint32_t seg_len = static_cast<uint32_t>(seg_len64);
        if (nr_of_segments > role_max_segs) {
            return FrameHeaderStatus::kSegmentationCorrupt;
        }
        seg.segment_length[channel_index][nr_of_segments - 1] = seg_len;
        start_pos += seg_len;
        seg.start[channel_index][nr_of_segments] = start_pos;

        if (++nr_of_segments > role_max_segs) {
            return FrameHeaderStatus::kSegmentationCorrupt;
        }
    }

    // Final segment fills the remainder per §10.6.2.1.2.5.2.2.3.
    if (start_pos > frame_length) {
        return FrameHeaderStatus::kSegmentationCorrupt;
    }
    seg.segment_length[channel_index][nr_of_segments - 1] = frame_length - start_pos;
    seg.start[channel_index][nr_of_segments] = frame_length;
    seg.nr_of_segments[channel_index] = static_cast<uint8_t>(nr_of_segments);
    return FrameHeaderStatus::kOk;
}

// ──────────────────────────────────────────────────────────────────────────
// Segmentation (Tables 10.5 / 10.6 / 10.7)
// ──────────────────────────────────────────────────────────────────────────

FrameHeaderStatus FrameHeaderParser::ParseSegmentation(
    BitReader& r,
    const FrameHeaderContext& ctx,
    ParsedFrameHeader& out) const noexcept {
    // §10.6.2.1.2.5.1 Same_Segmentation: 1 bit, BsMsbf.
    const uint32_t same_seg = r.ReadBits(1);
    if (r.exhausted()) return FrameHeaderStatus::kUnderRead;
    out.same_segmentation = (same_seg == 1u);

    // ── Filter segmentation (always present) ───────────────────────────
    // Same_Segm_For_All_Channels: 1 bit. (Table 10.6.)
    {
        const uint32_t same_all = r.ReadBits(1);
        if (r.exhausted()) return FrameHeaderStatus::kUnderRead;
        bool resolution_read = false;
        uint32_t resolution = 0;
        const unsigned channels_to_parse = (same_all == 1u) ? 1u : ctx.n_channels;
        for (unsigned ch = 0; ch < channels_to_parse; ++ch) {
            // Filter MAXNRSEGS = 4; MINSEGLEN = 128.
            const auto st = ParseChannelSegmentation(
                r, ctx.frame_length, ch,
                kMaxFilterSegments, 128u,
                &resolution_read, &resolution,
                out.filter_seg);
            if (st != FrameHeaderStatus::kOk) return st;
        }
        if (same_all == 1u) {
            // Replicate channel-0 across all channels.
            for (unsigned ch = 1; ch < ctx.n_channels; ++ch) {
                out.filter_seg.nr_of_segments[ch] = out.filter_seg.nr_of_segments[0];
                for (unsigned s = 0; s <= out.filter_seg.nr_of_segments[0]; ++s) {
                    out.filter_seg.start[ch][s] = out.filter_seg.start[0][s];
                }
                for (unsigned s = 0; s < out.filter_seg.nr_of_segments[0]; ++s) {
                    out.filter_seg.segment_length[ch][s] =
                        out.filter_seg.segment_length[0][s];
                }
            }
        }
    }

    // ── Ptable segmentation ────────────────────────────────────────────
    if (out.same_segmentation) {
        // Spec §10.6.2.1.2.5: when Same_Segmentation == 1, Filter and
        // Ptable share segmentation. Mirror filter_seg → ptable_seg.
        for (unsigned ch = 0; ch < ctx.n_channels; ++ch) {
            out.ptable_seg.nr_of_segments[ch] = out.filter_seg.nr_of_segments[ch];
            const unsigned ns = out.filter_seg.nr_of_segments[ch];
            for (unsigned s = 0; s <= ns; ++s) {
                out.ptable_seg.start[ch][s] = out.filter_seg.start[ch][s];
            }
            for (unsigned s = 0; s < ns; ++s) {
                out.ptable_seg.segment_length[ch][s] =
                    out.filter_seg.segment_length[ch][s];
            }
        }
    } else {
        const uint32_t same_all = r.ReadBits(1);
        if (r.exhausted()) return FrameHeaderStatus::kUnderRead;
        bool resolution_read = false;
        uint32_t resolution = 0;
        const unsigned channels_to_parse = (same_all == 1u) ? 1u : ctx.n_channels;
        for (unsigned ch = 0; ch < channels_to_parse; ++ch) {
            // Ptable MAXNRSEGS = 8; MINSEGLEN = 4.
            const auto st = ParseChannelSegmentation(
                r, ctx.frame_length, ch,
                kMaxPtableSegments, 4u,
                &resolution_read, &resolution,
                out.ptable_seg);
            if (st != FrameHeaderStatus::kOk) return st;
        }
        if (same_all == 1u) {
            for (unsigned ch = 1; ch < ctx.n_channels; ++ch) {
                out.ptable_seg.nr_of_segments[ch] = out.ptable_seg.nr_of_segments[0];
                for (unsigned s = 0; s <= out.ptable_seg.nr_of_segments[0]; ++s) {
                    out.ptable_seg.start[ch][s] = out.ptable_seg.start[0][s];
                }
                for (unsigned s = 0; s < out.ptable_seg.nr_of_segments[0]; ++s) {
                    out.ptable_seg.segment_length[ch][s] =
                        out.ptable_seg.segment_length[0][s];
                }
            }
        }
    }
    return FrameHeaderStatus::kOk;
}

// ──────────────────────────────────────────────────────────────────────────
// Mapping (Tables 10.8 / 10.9 / 10.10)
// ──────────────────────────────────────────────────────────────────────────

FrameHeaderStatus FrameHeaderParser::ParseMapping(
    BitReader& r,
    const FrameHeaderContext& ctx,
    ParsedFrameHeader& out) const noexcept {
    // Same_Mapping: 1 bit.
    const uint32_t same_mapping = r.ReadBits(1);
    if (r.exhausted()) return FrameHeaderStatus::kUnderRead;

    auto parse_maps = [&](MappingResult& dst,
                          const SegmentationResult& seg) -> FrameHeaderStatus {
        // Same_Maps_For_All_Channels: 1 bit (Table 10.9).
        const uint32_t same_all = r.ReadBits(1);
        if (r.exhausted()) return FrameHeaderStatus::kUnderRead;
        dst.nr_of_elements = 0u;
        // Iterate channels; for same_all==1 only ch 0 contains stream data.
        const unsigned channels_to_parse = (same_all == 1u) ? 1u : ctx.n_channels;
        for (unsigned ch = 0; ch < channels_to_parse; ++ch) {
            const unsigned ns = seg.nr_of_segments[ch];
            for (unsigned s = 0; s < ns; ++s) {
                // Per §10.6.2.1.2.6.2.2.1, Element[0][0] is implicitly
                // zero and 0 bits are read for it.
                const unsigned bits = BitsForElement(dst.nr_of_elements);
                uint32_t element = 0u;
                if (bits > 0u) {
                    element = r.ReadBits(bits);
                    if (r.exhausted()) return FrameHeaderStatus::kUnderRead;
                }
                if (element > dst.nr_of_elements) {
                    return FrameHeaderStatus::kMappingCorrupt;
                }
                if (element == dst.nr_of_elements) {
                    ++dst.nr_of_elements;
                    if (dst.nr_of_elements > kMaxFilters) {
                        return FrameHeaderStatus::kMappingCorrupt;
                    }
                }
                dst.element[ch][s] = static_cast<uint8_t>(element);
            }
        }
        if (same_all == 1u) {
            for (unsigned ch = 1; ch < ctx.n_channels; ++ch) {
                const unsigned ns = seg.nr_of_segments[ch];
                // Per §10.6.2.1.2.6.2.1: if Nr_Of_Segments differs across
                // channels, Same_Maps_For_All_Channels must be zero.
                if (ns != seg.nr_of_segments[0]) {
                    return FrameHeaderStatus::kMappingCorrupt;
                }
                for (unsigned s = 0; s < ns; ++s) {
                    dst.element[ch][s] = dst.element[0][s];
                }
            }
        }
        // §10.6.2.1.2.6.2: Nr_Of_Elements ∈ [1, 2*N_Channels].
        if (dst.nr_of_elements == 0u || dst.nr_of_elements > 2u * ctx.n_channels) {
            return FrameHeaderStatus::kMappingCorrupt;
        }
        return FrameHeaderStatus::kOk;
    };

    if (same_mapping == 1u) {
        // §10.6.2.1.2.6.1: same Mapping for filters and ptables. Parse one
        // Maps() and clone.
        //
        // same_mapping=1 with same_segmentation=0 is structurally inconsistent — the cloned
        // filter_map is indexed by filter-segment counts (≤ 4 per channel),
        // while later lookups into ptable_map can index up to ptable-segment
        // counts (≤ 8 per channel). Reading element[ch][seg] for seg ≥
        // filter_seg.nr_of_segments[ch] would touch uninitialized slots and
        // route to a junk filter/ptable index. Reject crisply.
        if (!out.same_segmentation) {
            return FrameHeaderStatus::kMappingCorrupt;
        }
        auto st = parse_maps(out.filter_map, out.filter_seg);
        if (st != FrameHeaderStatus::kOk) return st;
        out.ptable_map = out.filter_map;
    } else {
        auto st = parse_maps(out.filter_map, out.filter_seg);
        if (st != FrameHeaderStatus::kOk) return st;
        st = parse_maps(out.ptable_map, out.ptable_seg);
        if (st != FrameHeaderStatus::kOk) return st;
    }
    return FrameHeaderStatus::kOk;
}

// ──────────────────────────────────────────────────────────────────────────
// Half_Probability (Table 10.11)
// ──────────────────────────────────────────────────────────────────────────

FrameHeaderStatus FrameHeaderParser::ParseHalfProbability(
    BitReader& r,
    const FrameHeaderContext& ctx,
    ParsedFrameHeader& out) const noexcept {
    for (unsigned ch = 0; ch < ctx.n_channels; ++ch) {
        const uint32_t b = r.ReadBits(1);
        if (r.exhausted()) return FrameHeaderStatus::kUnderRead;
        out.half_prob[ch] = static_cast<uint8_t>(b);
    }
    return FrameHeaderStatus::kOk;
}

// ──────────────────────────────────────────────────────────────────────────
// Filter_Coef_Sets (Table 10.13)
// ──────────────────────────────────────────────────────────────────────────

FrameHeaderStatus FrameHeaderParser::ParseFilterCoefSets(
    BitReader& r,
    unsigned nr_of_filters,
    FilterCoefSets& out) const noexcept {
    out.nr_of_filters = nr_of_filters;
    for (unsigned filter_nr = 0; filter_nr < nr_of_filters; ++filter_nr) {
        // Coded_Pred_Order: 7 bits, UiMsbf.
        const uint32_t coded_pred_order = r.ReadBits(7);
        if (r.exhausted()) return FrameHeaderStatus::kUnderRead;
        const unsigned pred_order = coded_pred_order + 1u;
        // §10.6.2.1.2.8: Pred_Order ∈ [1, 128]. coded_pred_order is 7-bit
        // unsigned so pred_order is at most 128 by construction. Lower
        // bound rejected explicitly.
        if (pred_order < 1u || pred_order > kMaxPredOrder) {
            return FrameHeaderStatus::kPredOrderOutOfRange;
        }
        out.pred_order[filter_nr] = static_cast<uint8_t>(pred_order);

        // Coded_Filter_Coef_Set: 1 bit, BsMsbf.
        const uint32_t coded_set = r.ReadBits(1);
        if (r.exhausted()) return FrameHeaderStatus::kUnderRead;

        if (coded_set == 0u) {
            // Plain: each coefficient 9 bits, SiMsbf.
            for (unsigned k = 0; k < pred_order; ++k) {
                const uint32_t raw = r.ReadBits(9);
                if (r.exhausted()) return FrameHeaderStatus::kUnderRead;
                const int16_t c = SignExtend9(raw);
                if (c < -256 || c > 255) {
                    return FrameHeaderStatus::kFilterCoefOutOfRange;
                }
                out.coef[filter_nr][k] = c;
            }
        } else {
            // Predictive + Rice. CC_Method 2 bits.
            const uint32_t cc_method = r.ReadBits(2);
            if (r.exhausted()) return FrameHeaderStatus::kUnderRead;
            if (cc_method == 0x3u) return FrameHeaderStatus::kCCMethodReserved;
            const unsigned ccpo = kCcpoByCcMethod[cc_method];
            // §10.6.2.1.2.8 CCPO < Pred_Order restriction.
            if (ccpo >= pred_order) {
                return FrameHeaderStatus::kFilterCoefOutOfRange;
            }
            const int* ccpc_eighths = kCcpcEighthsByCcMethod[cc_method];

            // First CCPO coefficients are stored directly as 9-bit SiMsbf.
            for (unsigned k = 0; k < ccpo; ++k) {
                const uint32_t raw = r.ReadBits(9);
                if (r.exhausted()) return FrameHeaderStatus::kUnderRead;
                const int16_t c = SignExtend9(raw);
                if (c < -256 || c > 255) {
                    return FrameHeaderStatus::kFilterCoefOutOfRange;
                }
                out.coef[filter_nr][k] = c;
            }
            // CCM: 3 bits, UiMsbf. §10.6.2.1.2.8.5: max 6.
            const uint32_t ccm = r.ReadBits(3);
            if (r.exhausted()) return FrameHeaderStatus::kUnderRead;
            if (ccm > 6u) return FrameHeaderStatus::kCCMOutOfRange;

            for (unsigned k = ccpo; k < pred_order; ++k) {
                // Rice: run-length of zeros + terminator '1'.
                unsigned run_length = 0;
                while (true) {
                    const uint32_t b = r.ReadBits(1);
                    if (r.exhausted()) return FrameHeaderStatus::kUnderRead;
                    if (b == 1u) break;
                    ++run_length;
                }
                uint32_t lsbs = 0;
                if (ccm > 0u) {
                    lsbs = r.ReadBits(ccm);
                    if (r.exhausted()) return FrameHeaderStatus::kUnderRead;
                }
                int32_t delta = static_cast<int32_t>((run_length << ccm) + lsbs);
                if (delta != 0) {
                    const uint32_t sign = r.ReadBits(1);
                    if (r.exhausted()) return FrameHeaderStatus::kUnderRead;
                    if (sign == 1u) delta = -delta;
                }

                // §10.6.2.1.2.8 (Table 10.13): Coef = Delta minus
                // round(Sum_t CCPC[t] * Coef[k-t-1]). CCPC are stored as
                // eighths so the formula becomes:
                //   Delta8 = Σ 8*CCPC[t]*Coef[k-t-1]  (units: 8ths * coef)
                //   if Delta8 >= 0: Coef[k] = Delta - trunc((Delta8+4)/8)
                //   else:           Coef[k] = Delta + trunc((-Delta8+3)/8)
                int32_t delta8 = 0;
                for (unsigned tap = 0; tap < ccpo; ++tap) {
                    delta8 += ccpc_eighths[tap]
                              * static_cast<int32_t>(out.coef[filter_nr][k - tap - 1]);
                }
                int32_t coef_val = delta;
                if (delta8 >= 0) {
                    coef_val -= (delta8 + 4) / 8;
                } else {
                    coef_val += (-delta8 + 3) / 8;
                }
                if (coef_val < -256 || coef_val > 255) {
                    return FrameHeaderStatus::kFilterCoefOutOfRange;
                }
                out.coef[filter_nr][k] = static_cast<int16_t>(coef_val);
            }
        }
    }
    return FrameHeaderStatus::kOk;
}

// ──────────────────────────────────────────────────────────────────────────
// Top-level Parse
// ──────────────────────────────────────────────────────────────────────────

FrameHeaderStatus FrameHeaderParser::Parse(
    BitReader& reader,
    const FrameHeaderContext& ctx,
    ParsedFrameHeader& out) const noexcept {
    if (ctx.n_channels == 0u || ctx.n_channels > kMaxChannels) {
        return FrameHeaderStatus::kTooManyChannels;
    }
    // Zero-frame-length guard at the direct-API entry.
    // FrameDecoder::Decode already rejects ctx.frame_length==0
    // upstream, but a future test or white-box harness invoking the parser
    // directly with frame_length==0 would underflow `frame_length - min_seg_len`
    // in ParseChannelSegmentation. Reject crisply here.
    if (ctx.frame_length == 0u) {
        return FrameHeaderStatus::kSegmentationCorrupt;
    }

    // Per ISO/IEC 14496-3 Subpart 10 Table 10.4 the DST() body opens
    // with Processing_Mode (1 bit). No per-frame DSDDST_Coded
    // discriminator exists on the wire — that bit is a config-level
    // field in DSTSpecificConfig (Table 10.1), set once per stream.
    // The caller (FrameDecoder::Decode) sets out.dst_coded=true on
    // entry because all frames reaching this parser come from DSDIFF
    // DSTF sub-chunks where the form-type pins config-level
    // DSDDST_Coded == 1. FFmpeg `libavcodec/dstdec.c:269-275` checked
    // read-only (no code derived): first wire bit IS
    // Processing_Mode.
    out.dst_coded = true;
    const uint32_t processing_mode = reader.ReadBits(1);
    if (reader.exhausted()) return FrameHeaderStatus::kUnderRead;
    out.processing_mode = (processing_mode == 1u);

    if (!out.processing_mode) {
        // Uncoded body: DST_X_Bit (1) + Reserved (6) + DSD().
        const uint32_t dst_x = reader.ReadBits(1);
        if (reader.exhausted()) return FrameHeaderStatus::kUnderRead;
        out.dst_x_bit = static_cast<uint8_t>(dst_x);
        const uint32_t reserved = reader.ReadBits(6);
        if (reader.exhausted()) return FrameHeaderStatus::kUnderRead;
        // Reserved must be zero per §10.6.2.1.2.3.
        if (reserved != 0u) return FrameHeaderStatus::kReservedBitsNonZero;
        // Body is plain DSD; caller decodes the bytes directly. Zero out
        // header sub-tables for safety.
        out.filter_seg.nr_of_segments[0] = 0;
        out.ptable_seg.nr_of_segments[0] = 0;
        out.filter_map.nr_of_elements = 0;
        out.ptable_map.nr_of_elements = 0;
        out.filters.nr_of_filters = 0;
        return FrameHeaderStatus::kOk;
    }

    // Coded body: Segmentation → Mapping → Half_Prob → Filter_Coef_Sets
    // → Probability_Tables.
    auto st = ParseSegmentation(reader, ctx, out);
    if (st != FrameHeaderStatus::kOk) return st;
    st = ParseMapping(reader, ctx, out);
    if (st != FrameHeaderStatus::kOk) return st;
    st = ParseHalfProbability(reader, ctx, out);
    if (st != FrameHeaderStatus::kOk) return st;
    st = ParseFilterCoefSets(reader, out.filter_map.nr_of_elements, out.filters);
    if (st != FrameHeaderStatus::kOk) return st;
    if (out.ptables == nullptr) {
        // Cannot parse P-tables without a caller-supplied store; caller
        // contract violation.
        return FrameHeaderStatus::kPTableForwarded;
    }
    out.ptables->Reset();
    const auto pts = out.ptables->Parse(reader, out.ptable_map.nr_of_elements);
    if (pts != PTableParseStatus::kOk) {
        out.ptable_status = pts;
        return FrameHeaderStatus::kPTableForwarded;
    }
    return FrameHeaderStatus::kOk;
}

} // namespace voxmachina::dsd::dst
