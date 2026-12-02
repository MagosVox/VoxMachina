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

// Frame decoder implementation. Glues:
//   - FrameHeaderParser    (this file's sibling)
//   - ArithDecoder
//   - SourceModel          (this file's sibling)
//   - BitReader
// into the per-frame decode loop diagrammed in §10.7.2 Figures 10.7 +
// 10.8.

#include "dst_frame_decoder.h"

namespace voxmachina::dsd::dst {

DecodeStatus FrameDecoder::Decode(const uint8_t* compressed,
                                  std::size_t compressed_size,
                                  const FrameHeaderContext& ctx,
                                  uint8_t* out,
                                  std::size_t out_size) noexcept {
    // Argument validation: n_channels and frame_length checks form a single
    // symmetric block — spec
    // §10.6.1.3.1 / Table 10.15 lists Frame_Length values for DSD64/128/256
    // (4704 / 9408 / 18816); engine policy may extrapolate, but zero is
    // never spec-legal at either axis.
    if (ctx.n_channels == 0u || ctx.n_channels > kMaxChannels ||
        ctx.frame_length == 0u) {
        return DecodeStatus::kContextOutOfRange;
    }
    expected_frame_length_ = ctx.frame_length;
    observed_frame_length_ = 0;
    const std::size_t required_out = static_cast<std::size_t>(ctx.frame_length)
                                     * static_cast<std::size_t>(ctx.n_channels);
    if (out == nullptr || out_size < required_out) {
        return DecodeStatus::kOutputBufferTooSmall;
    }

    BitReader reader(compressed, compressed_size);

    // There is no leading `DSDDST_Coded` bit in the per-frame bitstream.
    // DSDDST_Coded is a
    // configuration-level field defined in ISO/IEC 14496-3 Subpart 10
    // Table 10.1 (DSTSpecificConfig), set once per stream — NOT per
    // frame. Table 10.2 (Audio_Frame) dispatches on the config-level
    // DSDDST_Coded value at compile-time/once-per-stream, not via a
    // wire bit. Table 10.4 (DST()) shows the per-frame DST payload
    // opens with Processing_Mode (1 bit) on the wire.
    //
    // Cross-reference (read-only consultation; no code derived):
    // FFmpeg `libavcodec/dstdec.c:269-275` reads the first wire bit as
    // Processing_Mode. There is no separate DSDDST_Coded read; the
    // dispatch on Processing_Mode==0 (uncoded body — skip DST_X_Bit,
    // validate 6 Reserved zero, memcpy DSD bytes) vs Processing_Mode==1
    // (coded body — Segmentation/Mapping/.../A_Data) IS the first wire
    // decision.
    //
    // Consuming such a bit would shift every subsequent header field by 1
    // bit: Coded_Pred_Order (7 bits) would read a garbage value that can
    // pass the [1, 128] range gate, and the Coef bits would land in
    // random positions, producing out-of-range coefficient values
    // (kFilterCoefOutOfRange) on every real DST bitstream.
    //
    // Dispatch: All frames reaching this function come from
    // DSDIFF DSTF sub-chunks via `dst_file_engine.cpp` (which only
    // routes DSTF sub-chunks to FrameDecoder; DSDF raw-DSD chunks take
    // a separate codepath outside FrameDecoder). For DSTF, the form-type
    // already pins config-level DSDDST_Coded == 1; the per-frame wire
    // opens with Processing_Mode (1 bit) per Table 10.4. We delegate
    // entirely to `header_parser_.Parse()`, which reads Processing_Mode
    // as its first wire-bit operation (see dst_frame_header.cpp:510).
    header_.dst_coded = true;
    header_.ptables = &ptables_;
    const auto hst = header_parser_.Parse(reader, ctx, header_);
    if (hst != FrameHeaderStatus::kOk) {
        last_header_status_ = hst;
        last_ptable_status_ = header_.ptable_status;
        return DecodeStatus::kHeaderRejected;
    }
    if (!header_.processing_mode) {
        // Uncoded body inside the DST() envelope per Table 10.4:
        //   Processing_Mode(1) + DST_X_Bit(1) + Reserved(6) + DSD()
        // = exactly 8 wire bits (one byte) before the DSD payload.
        // The DSD payload is byte-aligned by construction; the
        // AlignToByte() call below is a no-op on a spec-conforming
        // stream and a defensive recovery on a malformed one.
        //
        // AlignToByte cross-reference (read-only consultation of
        // FFmpeg `libavcodec/dstdec.c:269-275`, no code derived):
        //   FFmpeg's Processing_Mode==0 path reads bit-0=Processing_Mode,
        //   skip_bits1() (DST_X_Bit), get_bits(gb, 6) validated zero
        //   (Reserved), then memcpy the DSD body. Net: same 8 wire bits
        //   before DSD payload, payload byte-aligned — equivalent
        //   landing position to our AlignToByte().
        reader.AlignToByte();
        return DecodePlainDsd(reader, ctx, out);
    }
    return DecodeCodedBody(reader, ctx, out);
}

DecodeStatus FrameDecoder::DecodePlainDsd(BitReader& reader,
                                          const FrameHeaderContext& ctx,
                                          uint8_t* out) noexcept {
    // Table 10.3: for byte_nr in [0, Frame_Length): for ch: DSD_Byte.
    // This is *already* the engine's BYTE_INTERLEAVED layout.
    const uint32_t frame_length = ctx.frame_length;
    const unsigned n_ch = ctx.n_channels;
    std::size_t out_idx = 0;
    for (uint32_t byte_nr = 0; byte_nr < frame_length; ++byte_nr) {
        for (unsigned ch = 0; ch < n_ch; ++ch) {
            const uint32_t b = reader.ReadBits(8);
            if (reader.exhausted()) {
                observed_frame_length_ = out_idx;
                return DecodeStatus::kFrameLengthMismatch;
            }
            out[out_idx++] = static_cast<uint8_t>(b);
        }
    }
    observed_frame_length_ = out_idx;
    // Per spec, the remaining bits of the Audio_Frame are stuffing-to-
    // byte-boundary; we don't need them.
    return DecodeStatus::kOk;
}

DecodeStatus FrameDecoder::DecodeCodedBody(BitReader& reader,
                                           const FrameHeaderContext& ctx,
                                           uint8_t* out) noexcept {
    // Arithmetic decoder consumes A_Data per §10.6.2.1.2.10. The current
    // reader position is at the start of A_Data; the spec EOF rule
    // (§10.6.2.1.2.10 + §10.7.2.2 para 4) makes A_Data[0]==0 mandatory
    // when nonzero-length, then "Input next bit D" returns 0 past EOF.
    arith_.Init(&reader);
    if (arith_.reserved_nonzero()) {
        // FFmpeg `dstdec.c:312-315`
        // (read-only consultation, no code derived) treats a non-zero
        // leading A_Data bit as AVERROR_INVALIDDATA. Spec §10.7.2.2
        // Figure 10.9 mandates the first transmitted bit is always 0.
        observed_frame_length_ = 0;
        return DecodeStatus::kArithReservedNonZero;
    }

    // Source-model state: alternate-sign initialization per §10.7.2.3.1.
    source_model_.ResetFrame(header_, ctx);

    const uint32_t frame_length = ctx.frame_length;
    const unsigned n_ch = ctx.n_channels;
    const uint32_t bits_per_channel = frame_length * 8u;

    // Per §10.7.2.4: bit interleave is across channels per sample. For
    // n in [0, bits_per_channel): for i in [1, C]: Ei[n] = E[C*n + i].
    // We track per-channel bit_index and emit into BYTE_INTERLEAVED
    // layout (one channel-byte at a time).
    //
    // Accumulator per channel: shift-in MSB-first. When 8 bits collect,
    // write the byte to its BYTE_INTERLEAVED slot.
    uint8_t  accum[kMaxChannels] = {};
    unsigned accum_bits[kMaxChannels] = {};

    // DST_X_Bit handling per §10.7.2.4:
    //   E[0] = DST_X_Bit; P[0] is derived from Coef[0][0].
    // We decode this one extra leading bit before entering the main
    // bit-interleaved loop. The spec defines P(DST_X_Bit) via
    //   Coef[0][0] = c8 c7 c6 c5 c4 c3 c2 c1 c0  (9 bits, signed)
    //   P(DST_X_Bit) = (0 c0 c1 c2 c3 c4 c5 c6) + 1
    // which is bit-reverse of the low 7 bits of Coef[0][0], +1.
    {
        uint32_t coef00 = 0;
        if (header_.filters.nr_of_filters > 0u) {
            // Store Coef[0][0] as int16_t internally; we need its low 7
            // bits in transmitted (UiMsbf, c0..c6 = bits 0..6) order,
            // then bit-reverse to (c6..c0) per spec.
            const int16_t c = header_.filters.coef[0][0];
            coef00 = static_cast<uint32_t>(c & 0x7Fu);
        }
        // Bit-reverse low 7 bits of coef00.
        uint32_t reversed = 0u;
        for (unsigned i = 0; i < 7u; ++i) {
            reversed |= ((coef00 >> i) & 0x1u) << (6u - i);
        }
        const uint32_t p_xbit = reversed + 1u;  // in [1, 128]
        // Decode the DST_X_Bit — discarded per §10.6.2.1.2.2.
        (void)arith_.DecodeBit(p_xbit);
    }

    // Main loop: for each bit n in the channel, for each channel ch,
    // compute P[n][ch], decode E, derive X, append to accum, write
    // byte when 8 bits collect.
    std::size_t out_idx_by_channel[kMaxChannels] = {};
    // BYTE_INTERLEAVED slot for ch's byte_nr is:
    //   out[byte_nr * n_ch + ch]
    // We track a per-channel byte_nr counter via accum-flush.

    for (uint32_t n = 0; n < bits_per_channel; ++n) {
        for (unsigned ch = 0; ch < n_ch; ++ch) {
            uint8_t F = 0;
            const uint32_t P = source_model_.ComputeP(ch, n, &F);
            // Probability is constrained to [1, 128]; under any path
            // where it isn't (malformed P-table not previously caught),
            // we still feed the arith decoder which tolerates any P
            // numerically. The PTableStore validation is the true
            // guard.
            const uint8_t E = static_cast<uint8_t>(arith_.DecodeBit(P));
            // No per-bit EOF guard: spec §10.7.2.2 ¶4 mandates "Input
            // next bit D returns 0 past EOF" — A_Data's tail is allowed
            // to be implicit zero-fill, and the arith decoder reaches a
            // terminating state on the strength of the encoder's
            // calibration without needing the wire to physically supply
            // every bit. BitReader honors this by returning 0 once
            // exhausted_. A loud-reject here would convert the
            // spec-mandated zero-fill tail into kFrameLengthMismatch on
            // conformant streams.
            // The post-loop per-channel length identity check below
            // remains as the canonical malformed-stream detector.
            const uint8_t X = source_model_.CommitBit(ch, E, F);
            // MSB-first packing.
            accum[ch] = static_cast<uint8_t>(
                (accum[ch] << 1) | (X & 0x1u));
            if (++accum_bits[ch] == 8u) {
                const std::size_t byte_nr = out_idx_by_channel[ch];
                out[byte_nr * n_ch + ch] = accum[ch];
                accum[ch] = 0;
                accum_bits[ch] = 0;
                ++out_idx_by_channel[ch];
            }
        }
    }

    // Sanity: each channel should have produced exactly Frame_Length bytes.
    for (unsigned ch = 0; ch < n_ch; ++ch) {
        if (out_idx_by_channel[ch] != frame_length) {
            observed_frame_length_ = out_idx_by_channel[ch];
            return DecodeStatus::kFrameLengthMismatch;
        }
    }
    observed_frame_length_ = frame_length;
    return DecodeStatus::kOk;
}

} // namespace voxmachina::dsd::dst
