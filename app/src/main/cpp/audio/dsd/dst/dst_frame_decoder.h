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

// DST per-frame decoder.
//
// Per-frame decoder orchestrator. Consumes one Audio_Frame's bytes,
// parses the DST header, runs the arithmetic-decode + source-model loop
// per §10.7.2 Figures 10.7 / 10.8 / 10.12, and emits raw DSD bytes in
// the channel-interleaved, MSB-first layout that matches the existing
// engine convention (DsdInterleaveMode.BYTE_INTERLEAVED +
// DsdBitOrder.MSB_FIRST per DsdStreamInfo.kt:71).
//
// Byte-layout handoff contract:
//   - Each frame contains exactly samplesPerFrame × channels / 8 bytes
//     where samplesPerFrame == Frame_Length × 8.
//   - Total output bytes = Frame_Length × N_Channels.
//   - Byte interleave: for byte_nr in [0, Frame_Length):
//                        for ch in [0, N_Channels):
//                          emit DSD_Byte[ch][byte_nr]
//   - Bit order inside each byte: MSB = first sampled bit of the byte.
//
// Invariants this file owns:
//   - Reserved bits → typed reject (delegated to FrameHeaderParser).
//   - Frame_Length mismatch → typed reject naming expected vs.
//     observed length.
//   - All allocation happens at FrameDecoder construction. Per-frame
//     and per-bit operations touch only fixed storage.
//   - Mono (N_Channels == 1) decodes correctly; channel duplication
//     is the engine's responsibility.

#pragma once

#include <cstddef>
#include <cstdint>

#include "dst_arith_decoder.h"
#include "dst_bitstream.h"
#include "dst_frame_header.h"
#include "dst_ptable.h"
#include "dst_source_model.h"

namespace voxmachina::dsd::dst {

// Top-level decode status. Surfaces the load-bearing failure modes for
// engine wiring (the file engine maps these to typed JNI errors).
enum class DecodeStatus : uint8_t {
    kOk = 0,
    kHeaderRejected,                  // forwarded from FrameHeaderParser;
                                      // see last_header_status() for the
                                      // specific FrameHeaderStatus.
    kFrameLengthMismatch,             // observed frame size disagrees
                                      // with context Frame_Length × N_Ch.
    kOutputBufferTooSmall,            // caller-supplied buffer cannot hold
                                      // Frame_Length × N_Channels bytes.
    kContextOutOfRange,               // n_channels / frame_length outside
                                      // spec-allowed bounds.
    kArithReservedNonZero,            // ArithDecoder::Init detected a
                                      // non-zero leading A_Data bit; spec
                                      // §10.7.2.2 Figure 10.9 mandates 0.
                                      // FFmpeg dstdec.c:312-315 treats as
                                      // AVERROR_INVALIDDATA (read-only
                                      // consultation; no code
                                      // derived).
};

class FrameDecoder {
public:
    FrameDecoder() noexcept = default;

    // Decode one Audio_Frame's body and emit raw DSD bytes.
    //
    // `compressed`/`compressed_size` — the bytes of one Audio_Frame as
    //   delivered by the DSDIFF DSTF sub-chunk walker. Starts at
    //   the first wire bit of DST() per ISO Table 10.4 — that bit is
    //   Processing_Mode (NOT DSDDST_Coded; DSDDST_Coded is a
    //   config-level field in DSTSpecificConfig / Table 10.1, fixed
    //   once per stream). On Processing_Mode==0 the body is uncoded
    //   DSD (DST_X_Bit + 6 Reserved + DSD bytes); on Processing_Mode==1
    //   the body is fully coded (Segmentation/Mapping/.../A_Data).
    // `ctx`             — N_Channels + Frame_Length, from container.
    // `out`/`out_size`  — destination for Frame_Length × N_Channels bytes.
    //   On success, exactly that many bytes are written; remaining buffer
    //   is left untouched. The byte layout matches the engine's
    //   BYTE_INTERLEAVED + MSB_FIRST convention.
    //
    // On any non-kOk return, `out` contents are unspecified.
    DecodeStatus Decode(const uint8_t* compressed,
                        std::size_t compressed_size,
                        const FrameHeaderContext& ctx,
                        uint8_t* out,
                        std::size_t out_size) noexcept;

    // Surface for diagnostics — populated on kHeaderRejected return.
    FrameHeaderStatus last_header_status() const noexcept {
        return last_header_status_;
    }
    PTableParseStatus last_ptable_status() const noexcept {
        return last_ptable_status_;
    }
    // Frame-length diagnostics for frame-length reject messages.
    uint32_t expected_frame_length() const noexcept { return expected_frame_length_; }
    std::size_t observed_frame_length() const noexcept { return observed_frame_length_; }

private:
    // Fixed-size storage.
    FrameHeaderParser   header_parser_;
    PTableStore         ptables_;
    ParsedFrameHeader   header_;
    SourceModel         source_model_;
    ArithDecoder        arith_;

    FrameHeaderStatus   last_header_status_ = FrameHeaderStatus::kOk;
    PTableParseStatus   last_ptable_status_ = PTableParseStatus::kOk;
    uint32_t            expected_frame_length_ = 0;
    std::size_t         observed_frame_length_ = 0;

    // Plain-DSD passthrough (Processing_Mode == 0). The body is the
    // DSD() syntax from Table 10.3, which is already in the engine's
    // BYTE_INTERLEAVED + MSB_FIRST layout — we just copy bytes.
    DecodeStatus DecodePlainDsd(BitReader& reader,
                                const FrameHeaderContext& ctx,
                                uint8_t* out) noexcept;

    // DST-coded path: post-header arithmetic-decode loop.
    DecodeStatus DecodeCodedBody(BitReader& reader,
                                 const FrameHeaderContext& ctx,
                                 uint8_t* out) noexcept;
};

} // namespace voxmachina::dsd::dst
