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

// Audio_Frame header parser per ISO/IEC 14496-3 Subpart 10.
//
// Spec landscape (read these first; this file paraphrases sparingly):
//   §10.6.1.3  Audio_Frame             (Table 10.1)
//   §10.6.2.1  DSDDST_Coded discriminator
//   §10.6.2.1.2 DST                    (Table 10.4)
//     §10.6.2.1.2.1 Processing_Mode
//     §10.6.2.1.2.2 DST_X_Bit
//     §10.6.2.1.2.3 Reserved (must be zero)
//     §10.6.2.1.2.4 DSD (Table 10.3) — covered by uncoded path
//     §10.6.2.1.2.5 Segmentation       (Tables 10.5–10.7, 10.16)
//     §10.6.2.1.2.6 Mapping            (Tables 10.8–10.10, 10.17)
//     §10.6.2.1.2.7 Half_Probability   (Tables 10.11, 10.18)
//     §10.6.2.1.2.8 Filter_Coef_Sets   (Table 10.13, 10.19, 10.20)
//     §10.6.2.1.2.9 Probability_Tables (Table 10.14, 10.21, 10.22)
//   §10.6.1.3.1 Frame_Length / Table 10.15
//
// Architectural note — what the spec calls the "Audio_Frame header"
// ──────────────────────────────────────────────────────────────────
// Per Table 10.1 / Table 10.4 the per-Audio_Frame on-the-wire prelude is:
//   - DSDDST_Coded     (1 bit) — coded-vs-plain discriminator
//   - Processing_Mode  (1 bit, DST only)
// followed by either DSD() or the DST() body. N_Channels and the Sampling
// Frequency live in the DSDIFF *container* (parsed via the PROP/SND
// chunk plus FRTE), NOT in the Audio_Frame itself. The caller supplies
// those via FrameHeaderContext below.
//
// What we parse here is everything from Processing_Mode
// down to (but not including) Arithmetic_Coded_Data(). That envelope
// includes:
//   - Segmentation     → filter/ptable segment counts + lengths per channel
//   - Mapping          → which filter / which ptable is in force per segment
//   - Half_Probability → per-channel boot probability override
//   - Filter_Coef_Sets → FIR coefficients per declared filter
//   - Probability_Tables → delegated to PTableStore
//
// Invariants this file owns:
//   - On success, ParsedFrameHeader exposes spec-validated N_Channels,
//     FS, Pred_Order[k], and the per-channel filter/ptable mapping;
//     malformed input returns a typed status with the failed section.
//   - Reserved bits within the DST() body parsed here → typed
//     reject. Specifically §10.6.2.1.2.3's 6-bit Reserved field in
//     the uncoded DST() body (the only Reserved-bit site in the
//     per-frame syntax per §10.6.2.1.2.3) MUST be zero (crash-loud).
//     The frame decoder must NOT assume this parser covers any Reserved
//     fields outside this site (e.g. FRTE container reserved fields,
//     A_Data leading bit) — those are the caller's responsibility.
//   - NO allocations during Parse(). All capacity is sized at
//     construction or in Reset(maxN_Channels, maxFrameBytes).
//   - N_Channels == 1 (mono) is admitted with no inline channel-dup;
//     the byte-source layer handles channel routing for the engine.
//
// Cross-reference discipline (clean-room): this code was authored from
// the ISO PDF Tables 10.4–10.14 directly. libdstdec/FFmpeg dstdec.c were
// not consulted for the structural shape of this file; where the spec is
// dense (e.g. §10.6.2.1.2.5.2.2 Channel_Segmentation), the variable names
// in this file track the spec, not the reference implementations.

#pragma once

#include <cstdint>

#include "dst_bitstream.h"
#include "dst_ptable.h"

namespace voxmachina::dsd::dst {

// Hard caps wired into the spec.
// §10.6.2.1.2.5.2.2 Channel_Segmentation: MAXNRSEGS = 8 for Ptables,
//   4 for Filters and Filter_And_Ptable.
inline constexpr unsigned kMaxFilterSegments      = 4;
inline constexpr unsigned kMaxPtableSegments      = 8;
inline constexpr unsigned kMaxFilterPtableSegments = 4;
// §10.6.2.1.2.8 Pred_Order ∈ [1, 128].
inline constexpr unsigned kMaxPredOrder = 128;
// §10.6.2.1.2.6.2 Nr_Of_Elements ∈ [1, 2*N_Channels]. We bound channels at
// 8 (front L/R, surround L/R, center, LFE, rear L/R per common 7.1) for
// the per-frame storage; SACD multi-channel maxes at 6 (5.1). A higher
// bound costs only stack memory in caller-allocated frame storage.
inline constexpr unsigned kMaxChannels = 8;
inline constexpr unsigned kMaxFilters = 2u * kMaxChannels;  // = 16
inline constexpr unsigned kMaxMappingPtables = 2u * kMaxChannels;  // = 16

// Spec-derived parse status. The frame-decoder uses these to surface a
// truth-bearing reject without exposing where in the §10.6 nest the
// defect was found beyond what's necessary for diagnostics.
enum class FrameHeaderStatus : uint8_t {
    kOk = 0,
    kUnderRead,                // bitstream EOF before parse completed
    kReservedBitsNonZero,      // §10.6.2.1.2.3 Reserved != 0
    kTooManyChannels,          // N_Channels exceeds compile-time kMaxChannels
    kSegmentationCorrupt,      // §10.6.2.1.2.5 invariants violated (e.g.
                               //   segment lengths overrun Frame_Length,
                               //   Nr_Of_Segments > MAXNRSEGS, Resolution
                               //   out of range)
    kMappingCorrupt,           // §10.6.2.1.2.6 invariants violated (e.g.
                               //   Element > Nr_Of_Elements during parse)
    kPredOrderOutOfRange,      // §10.6.2.1.2.8 Pred_Order outside [1, 128]
    kFilterCoefOutOfRange,     // Coef[][] outside [-256, +255]
    kCCMOutOfRange,            // §10.6.2.1.2.8.5 CCM > 6
    kCCMethodReserved,         // CC_Method == `11`
    kPTableForwarded,          // PTableStore parse failed; see ptable_status
                               // for the specific PTableParseStatus code.
};

// What the FRTE container hands to the frame parser. These come from the
// DSDIFF container, not from the Audio_Frame stream. Kept const for
// the duration of the decode session.
struct FrameHeaderContext {
    unsigned n_channels;     // [1, kMaxChannels]
    uint32_t frame_length;   // bytes per Audio Channel; Table 10.15 values
                             // are 4704 / 9408 / 18816 for DSD64/128/256.
};

// Segmentation result for one role (Filter or Ptable).
struct SegmentationResult {
    // Per-channel segment count and segment lengths in bytes-per-channel.
    // §10.6.2.1.2.5.2: 1 <= Nr_Of_Segments <= MAXNRSEGS for the role.
    uint8_t  nr_of_segments[kMaxChannels];
    uint32_t segment_length[kMaxChannels][kMaxPtableSegments];  // 8 = max
    uint32_t start[kMaxChannels][kMaxPtableSegments + 1];       // +1 for
                                                                // Start[N+1]
                                                                // sentinel
};

// Mapping result for one role (Filter or Ptable). Element[ch][seg] is the
// filter-or-ptable index in [0, nr_of_elements).
struct MappingResult {
    uint8_t  element[kMaxChannels][kMaxPtableSegments];
    unsigned nr_of_elements;
};

// Parsed Filter_Coef_Sets — pred_order and coefficients per filter.
// Coefficients are signed 9-bit per §10.6.2.1.2.8 (range [-256, +255]),
// stored sign-extended into int16_t for cache-friendly access.
struct FilterCoefSets {
    unsigned nr_of_filters;
    uint8_t  pred_order[kMaxFilters];
    int16_t  coef[kMaxFilters][kMaxPredOrder];
};

// Full parsed-header view, populated by FrameHeaderParser::Parse().
//
// All arrays are dimensioned at compile time; the parser writes prefixes
// according to the live counts. Zero per-frame allocation.
struct ParsedFrameHeader {
    bool       dst_coded;         // §10.6.2.1: false → DSD passthrough
    bool       processing_mode;   // §10.6.2.1.2.1: false → uncoded body
    uint8_t    dst_x_bit;         // §10.6.2.1.2.2: ignored on decode
    bool       same_segmentation; // §10.6.2.1.2.5.1: if true, Filters and
                                  //   Ptables share Segmentation+Mapping
    SegmentationResult filter_seg;
    SegmentationResult ptable_seg;
    MappingResult      filter_map;   // size = nr_of_elements = Nr_Of_Filters
    MappingResult      ptable_map;
    uint8_t            half_prob[kMaxChannels];  // 0 or 1 per channel
    FilterCoefSets     filters;
    // Probability tables are kept in their own store, owned by the
    // SourceModel; the parser writes through a non-owning pointer
    // supplied by the caller.
    PTableStore*       ptables = nullptr;
    // Detail status set when status==kPTableForwarded.
    PTableParseStatus  ptable_status = PTableParseStatus::kOk;
};

// Parser. Constructed once per decoder, Reset() between frames is
// implicit (parser is stateless apart from the supplied output and
// reader).
class FrameHeaderParser {
public:
    constexpr FrameHeaderParser() noexcept = default;

    // Parses the DST() body starting at the first bit after the leading
    // DSDDST_Coded bit. The caller (FrameDecoder) handles that bit. On
    // success the entire body up to (but not including) Arithmetic_-
    // Coded_Data is consumed from `reader` and `out` is populated.
    //
    // `ctx` carries N_Channels and Frame_Length from the container.
    // `out.ptables` must point to a Reset()-ed PTableStore owned by the
    // caller; the parser invokes Parse() on it as the final step.
    FrameHeaderStatus Parse(BitReader& reader,
                            const FrameHeaderContext& ctx,
                            ParsedFrameHeader& out) const noexcept;

private:
    // Inner parsers — each consumes a contiguous spec section and
    // surfaces a typed status. Inlined for code-locality; declared here
    // for testability via white-box headers (not exposed beyond the parser).
    FrameHeaderStatus ParseSegmentation(BitReader& r,
                                        const FrameHeaderContext& ctx,
                                        ParsedFrameHeader& out) const noexcept;
    FrameHeaderStatus ParseMapping(BitReader& r,
                                   const FrameHeaderContext& ctx,
                                   ParsedFrameHeader& out) const noexcept;
    FrameHeaderStatus ParseHalfProbability(BitReader& r,
                                           const FrameHeaderContext& ctx,
                                           ParsedFrameHeader& out) const noexcept;
    FrameHeaderStatus ParseFilterCoefSets(BitReader& r,
                                          unsigned nr_of_filters,
                                          FilterCoefSets& out) const noexcept;

    // Helper for a single Channel_Segmentation block (§10.6.2.1.2.5.2.2).
    // `role_max_segs` is MAXNRSEGS for the role (4 or 8).
    // `min_seg_len` is MINSEGLEN for the role (128 or 4).
    // On success populates seg[Channel_Nr] with nr_of_segments + lengths
    // + start positions, and consumes Resolution from the stream on the
    // first call when *resolution_read is false.
    FrameHeaderStatus ParseChannelSegmentation(
        BitReader& r,
        uint32_t frame_length,
        unsigned channel_index,
        unsigned role_max_segs,
        unsigned min_seg_len,
        bool* resolution_read,
        uint32_t* resolution,
        SegmentationResult& seg) const noexcept;
};

} // namespace voxmachina::dsd::dst
