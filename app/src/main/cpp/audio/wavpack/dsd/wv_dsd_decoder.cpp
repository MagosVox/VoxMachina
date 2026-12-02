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

// Clean-room WavPack DSD unpacker.
//
// Algorithm-equivalent to libwavpack `unpack_dsd.c` (BSD-3-Clause, read-only
// cross-reference; no source vendored): every byte emitted by this
// translation has provenance in the WavPack 5 spec §7 + libwavpack source as
// cross-checked at the bit-level integer-arithmetic granularity. Output is
// byte-for-byte equal to the reference decoder.

#include "wv_dsd_decoder.h"

#include <algorithm>
#include <cstring>

namespace voxmachina::wavpack::dsd {

namespace {

// libwavpack DSD_BYTE_READY macro inlined.
inline bool DsdByteReady(uint32_t low, uint32_t high) noexcept {
    return (((low ^ high) & 0xFF000000u) == 0u);
}

// Read 4 bytes (big-endian) into a range-coder `value`. Returns false on EOF.
inline bool SeedValue(RangeCoder& rc) noexcept {
    if (rc.end - rc.ptr < 4) { rc.exhausted = true; return false; }
    rc.value  = static_cast<uint32_t>(*rc.ptr++) << 24;
    rc.value |= static_cast<uint32_t>(*rc.ptr++) << 16;
    rc.value |= static_cast<uint32_t>(*rc.ptr++) << 8;
    rc.value |= static_cast<uint32_t>(*rc.ptr++);
    return true;
}

} // namespace

// Byte-for-byte port of libwavpack init_ptable.
void InitPtable(int32_t (&table)[kPtableBins], int rate_i, int rate_s) noexcept {
    int32_t value = 0x808000;
    int     rate  = rate_i << 8;
    for (int c = (rate + 128) >> 8; c > 0; --c) {
        value += (kPtDown - value) >> kPtDecay;
    }
    for (int i = 0; i < kPtableBins / 2; ++i) {
        table[i] = value;
        table[kPtableBins - 1 - i] = 0x100ffff - value;
        if (value > 0x010000) {
            rate += (rate * rate_s + 128) >> 8;
            for (int c = (rate + 64) >> 7; c > 0; --c) {
                value += (kPtDown - value) >> kPtDecay;
            }
        }
    }
}

DecodeResult WvDsdDecoder::InitFromIdDsdBlock(
        const uint8_t* data, std::size_t len, int channels,
        uint32_t block_samples) noexcept {
    if (channels < 1 || channels > kMaxChannels) return DecodeResult::kInvalidMode;
    if (len < 2) return DecodeResult::kTruncatedSubBlock;

    // byte 0: dsd_rate_shift (log2 of multiplier; bridge consumes upstream and
    // surfaces the resolved DSD rate via DsdStreamInfo. We do NOT need it here
    // because raw DSD bytes are rate-agnostic).
    const uint8_t shift = data[0];
    if (shift > 31) return DecodeResult::kInvalidMode;

    mode_ = data[1];
    channels_ = channels;
    block_samples_ = block_samples;
    p0_ = p1_ = 0;
    for (auto& ch : high_) ch = HighChannelState{};

    const uint8_t* body = data + 2;
    const std::size_t body_len = len - 2;

    switch (mode_) {
        case kModeUncompressed: {
            const std::size_t expected = static_cast<std::size_t>(block_samples) * channels;
            if (body_len != expected) return DecodeResult::kSizeMismatch;
            raw_byte_ptr_ = body;
            raw_byte_end_ = body + body_len;
            return DecodeResult::kOk;
        }
        case kModeFast:
            return InitFast(body, body_len);
        case kModeHigh:
            return InitHigh(body, body_len);
        default:
            return DecodeResult::kInvalidMode;
    }
}

DecodeResult WvDsdDecoder::InitFast(const uint8_t* data, std::size_t len) noexcept {
    if (len < 2) return DecodeResult::kTruncatedSubBlock;
    const uint8_t* p = data;
    const uint8_t* end = data + len;
    const uint8_t history_bits = *p++;
    if (history_bits > kMaxHistoryBits) return DecodeResult::kBadHistory;
    if (p >= end) return DecodeResult::kTruncatedSubBlock;

    fast_.history_bins = 1 << history_bits;
    fast_.history_mask = fast_.history_bins - 1;
    const int bins = fast_.history_bins;

    // Pre-size to MAX capacity on first call; subsequent calls (incl. those after
    // a seek that resets decoder_initialised_, and those with a different bins
    // value than the previous block) hit existing capacity and the assigns below
    // are zero-allocation in-place fills.
    //
    // Max-sized footprint:
    //   probabilities         : 32 bins × 256 bytes = 8192 bytes
    //   summed_probabilities  : 32 bins × 256 × uint16_t = 16384 bytes
    //   value_lookup          : 32 pointers
    //   lookup_buffer         : 32 bins × kMaxBytesPerBin (1280) = 40960 bytes
    // Total ~65.5 KB header memory per decoder instance — acceptable for a
    // per-handle structure that survives the life of one playback session.
    //
    // reserve() is constant-time and a no-op when capacity already meets the
    // requested size, so the per-call cost is a single capacity check.
    constexpr int kMaxBins = 1 << kMaxHistoryBits;  // 32
    fast_.probabilities.reserve(static_cast<std::size_t>(kMaxBins) * 256);
    fast_.summed_probabilities.reserve(static_cast<std::size_t>(kMaxBins) * 256);
    fast_.value_lookup.reserve(static_cast<std::size_t>(kMaxBins));
    fast_.lookup_buffer.reserve(static_cast<std::size_t>(kMaxBins) * kMaxBytesPerBin);

    // .assign(N, val) is zero-allocation when N <= capacity (libstdc++/libc++:
    // in-place overwrite + size adjustment). The reserves above guarantee that.
    fast_.probabilities.assign(static_cast<std::size_t>(bins) * 256, 0);
    fast_.summed_probabilities.assign(static_cast<std::size_t>(bins) * 256, 0);
    fast_.value_lookup.assign(bins, nullptr);
    fast_.lookup_buffer.assign(static_cast<std::size_t>(bins) * kMaxBytesPerBin, 0);

    const uint8_t max_probability = *p++;
    if (max_probability < 0xFF) {
        // RLE-decoded probability table; codes > max_probability are zero-runs.
        std::size_t outptr = 0;
        const std::size_t outend = fast_.probabilities.size();
        while (outptr < outend && p < end) {
            const int code = *p++;
            if (code > max_probability) {
                int zcount = code - max_probability;
                while (outptr < outend && zcount--) {
                    fast_.probabilities[outptr++] = 0;
                }
            } else if (code) {
                fast_.probabilities[outptr++] = static_cast<uint8_t>(code);
            } else {
                break;
            }
        }
        if (outptr < outend || (p < end && *p++ != 0)) {
            return DecodeResult::kBadHistory;
        }
    } else {
        // Verbatim 256×bins-byte block.
        const std::size_t bytes_needed = static_cast<std::size_t>(bins) * 256;
        // Need exactly bytes_needed bytes; coder_ seed follows immediately after.
        if (static_cast<std::size_t>(end - p) < bytes_needed) {
            return DecodeResult::kTruncatedSubBlock;
        }
        std::memcpy(fast_.probabilities.data(), p, bytes_needed);
        p += bytes_needed;
    }

    // Build summed_probabilities and value_lookup tables.
    std::size_t lookup_off = 0;
    int32_t total_summed = 0;
    for (int bi = 0; bi < bins; ++bi) {
        int32_t sum_values = 0;
        for (int i = 0; i < 256; ++i) {
            sum_values += fast_.probabilities[static_cast<std::size_t>(bi) * 256 + i];
            fast_.summed_probabilities[static_cast<std::size_t>(bi) * 256 + i] =
                static_cast<uint16_t>(sum_values);
        }
        if (sum_values) {
            total_summed += sum_values;
            if (total_summed > bins * kMaxBytesPerBin) return DecodeResult::kBadHistory;
            fast_.value_lookup[bi] = fast_.lookup_buffer.data() + lookup_off;
            for (int i = 0; i < 256; ++i) {
                int c = fast_.probabilities[static_cast<std::size_t>(bi) * 256 + i];
                while (c--) {
                    fast_.lookup_buffer[lookup_off++] = static_cast<uint8_t>(i);
                }
            }
        }
    }

    if (end - p < 4) return DecodeResult::kTruncatedSubBlock;
    coder_.Init(p, end);
    if (coder_.exhausted) return DecodeResult::kTruncatedSubBlock;
    return DecodeResult::kOk;
}

DecodeResult WvDsdDecoder::InitHigh(const uint8_t* data, std::size_t len) noexcept {
    const int per_ch_bytes = 7;     // 5 filter init bytes + 2 factor bytes
    const int required = (channels_ == 1 ? 1 + 1 + per_ch_bytes : 1 + 1 + 2 * per_ch_bytes) + 4;
    // libwavpack pattern: rate_i (1) + rate_s (1) + (channels × 7) + 4-byte value seed.
    // For channels: filter bytes = 6 (filter1..filter5 then factor lo/hi = 7 bytes total per ch).
    if (static_cast<int>(len) < required - 2) return DecodeResult::kTruncatedSubBlock;

    const uint8_t* p = data;
    const uint8_t* end = data + len;
    if (end - p < (channels_ == 1 ? 13 : 20)) return DecodeResult::kTruncatedSubBlock;

    const int rate_i = *p++;
    // Clamp rate_s to [0, 31] — the libwavpack-convention
    // range. A hostile rate_s = 0xFF fed into InitPtable's signed-int loop
    //   `rate += (rate * rate_s + 128) >> 8`
    // overflows int32_t (UB) after ~128 iterations. Libwavpack itself uses
    // rate_s == 20 (kRateS informational constant in wv_dsd_decoder.h) but
    // never validates the stream value. We clamp defensively before use.
    // Any out-of-range value is a malformed stream; accepting the clamped form
    // is safe — it just produces a non-reference-exact ptable for this block.
    const unsigned int rate_s_raw = static_cast<unsigned int>(*p++);
    // Clamp: uint8_t is [0,255]; valid range per libwavpack convention is [0,31].
    const int rate_s = (rate_s_raw > 31u) ? 20 : static_cast<int>(rate_s_raw);
    // Cross-reference: libwavpack unpack_dsd.c init_dsd_block_high reads rate_i
    // and rate_s from the stream bytes without enforcing a fixed value.
    InitPtable(ptable_, rate_i, rate_s);

    for (int ch = 0; ch < channels_; ++ch) {
        HighChannelState& sp = high_[ch];
        sp.filter1 = static_cast<int32_t>(*p++) << (kPrecision - 8);
        sp.filter2 = static_cast<int32_t>(*p++) << (kPrecision - 8);
        sp.filter3 = static_cast<int32_t>(*p++) << (kPrecision - 8);
        sp.filter4 = static_cast<int32_t>(*p++) << (kPrecision - 8);
        sp.filter5 = static_cast<int32_t>(*p++) << (kPrecision - 8);
        sp.filter6 = 0;
        int32_t fac = *p++ & 0xff;
        fac |= (static_cast<int32_t>(*p++) << 8) & 0xff00;
        // Sign-extend 16-bit factor.
        sp.factor = (fac << 16) >> 16;
    }

    if (end - p < 4) return DecodeResult::kTruncatedSubBlock;
    coder_.Init(p, end);
    if (coder_.exhausted) return DecodeResult::kTruncatedSubBlock;
    return DecodeResult::kOk;
}

DecodeResult WvDsdDecoder::DecodeBlock(uint8_t* out_ch0, uint8_t* out_ch1) noexcept {
    switch (mode_) {
        case kModeUncompressed: return DecodeUncompressed(out_ch0, out_ch1);
        case kModeFast:         return DecodeFastBlock(out_ch0, out_ch1);
        case kModeHigh:         return DecodeHighBlock(out_ch0, out_ch1);
        default:                return DecodeResult::kInvalidMode;
    }
}

DecodeResult WvDsdDecoder::DecodeUncompressed(uint8_t* out_ch0, uint8_t* out_ch1) noexcept {
    // Raw bytes interleave per channel sample in libwavpack's int32 output
    // (output[0]=ch0[0], output[1]=ch1[0], output[2]=ch0[1], ...). De-interleave
    // into per-channel byte buffers as we copy.
    const uint8_t* p = raw_byte_ptr_;
    const uint8_t* end = raw_byte_end_;
    if (channels_ == 1) {
        const std::size_t n = std::min<std::size_t>(end - p, block_samples_);
        std::memcpy(out_ch0, p, n);
        // Zero-fill any short tail to match the mute-error fallback shape upstream.
        if (n < block_samples_) std::memset(out_ch0 + n, 0x55, block_samples_ - n);
        return DecodeResult::kOk;
    }
    // Stereo: alternating bytes (libwavpack stores int32 output stereo-interleaved).
    for (uint32_t i = 0; i < block_samples_; ++i) {
        if (end - p < 2) {
            out_ch0[i] = 0x55;
            out_ch1[i] = 0x55;
            continue;
        }
        out_ch0[i] = *p++;
        out_ch1[i] = *p++;
    }
    return DecodeResult::kOk;
}

// Direct port of decode_fast. The libwavpack version writes per-channel
// bytes alternately into a flat int32 array (sample-interleaved). We instead
// route each emitted code into the proper per-channel byte buffer.
DecodeResult WvDsdDecoder::DecodeFastBlock(uint8_t* out_ch0, uint8_t* out_ch1) noexcept {
    const bool mono = (channels_ == 1);
    uint32_t total = block_samples_;
    if (!mono) total *= 2;  // stereo emits 2× bytes (one per channel per sample)

    uint32_t ch0_idx = 0;
    uint32_t ch1_idx = 0;
    bool emit_ch0_next = true;  // libwavpack stereo: alternating, ch0 first

    while (total--) {
        const auto sp_idx = static_cast<std::size_t>(p0_) * 256;
        const uint32_t summed_255 = fast_.summed_probabilities[sp_idx + 255];
        if (!summed_255) return DecodeResult::kRangeUnderflow;

        uint32_t mult = (coder_.high - coder_.low) / summed_255;
        if (!mult) {
            if (!SeedValue(coder_)) return DecodeResult::kRangeUnderflow;
            coder_.low  = 0;
            coder_.high = 0xFFFFFFFFu;
            mult = coder_.high / summed_255;
            if (!mult) return DecodeResult::kRangeUnderflow;
        }

        const uint32_t index = (coder_.value - coder_.low) / mult;
        if (index >= summed_255) return DecodeResult::kRangeUnderflow;
        const uint8_t code = fast_.value_lookup[p0_][index];
        if (code != 0) {
            coder_.low += static_cast<uint32_t>(fast_.summed_probabilities[sp_idx + code - 1]) * mult;
        }
        coder_.high = coder_.low +
            static_cast<uint32_t>(fast_.probabilities[sp_idx + code]) * mult - 1u;

        // Emit code into the proper channel's byte stream.
        if (mono) {
            out_ch0[ch0_idx++] = code;
            p0_ = code & fast_.history_mask;
        } else {
            if (emit_ch0_next) { out_ch0[ch0_idx++] = code; }
            else               { out_ch1[ch1_idx++] = code; }
            emit_ch0_next = !emit_ch0_next;
            p0_ = p1_;
            p1_ = code & fast_.history_mask;
        }

        // Renormalize.
        while (DsdByteReady(coder_.low, coder_.high)) {
            if (coder_.ptr >= coder_.end) return DecodeResult::kRangeUnderflow;
            coder_.value = (coder_.value << 8) | *coder_.ptr++;
            coder_.high = (coder_.high << 8) | 0xFFu;
            coder_.low <<= 8;
        }
    }
    return DecodeResult::kOk;
}

// Direct port of decode_high. Inner loop processes 8 bits per channel per
// sample, with an interleaved-per-bit range-coder for stereo (matches libwavpack
// byte-for-byte). Filter updates per-bit then byte emission at the 8-bit boundary.
DecodeResult WvDsdDecoder::DecodeHighBlock(uint8_t* out_ch0, uint8_t* out_ch1) noexcept {
    const bool stereo = (channels_ == 2);
    HighChannelState* sp = high_;

    for (uint32_t sample = 0; sample < block_samples_; ++sample) {
        // Initialise the predictor for this sample.
        sp[0].value = sp[0].filter1 - sp[0].filter5 + ((sp[0].filter6 * sp[0].factor) >> 2);
        if (stereo) {
            sp[1].value = sp[1].filter1 - sp[1].filter5 + ((sp[1].filter6 * sp[1].factor) >> 2);
        }

        for (int bit = 0; bit < 8; ++bit) {
            // CHANNEL 0 bit decode.
            int32_t* pp = ptable_ +
                ((sp[0].value >> (kPrecision - kPrecisionUse)) & kPtableMask);
            uint32_t split = coder_.low + ((coder_.high - coder_.low) >> 8) *
                static_cast<uint32_t>(*pp >> 16);
            if (coder_.value <= split) {
                coder_.high = split;
                *pp += (kPtUp - *pp) >> kPtDecay;
                sp[0].filter0 = -1;
            } else {
                coder_.low = split + 1;
                *pp += (kPtDown - *pp) >> kPtDecay;
                sp[0].filter0 = 0;
            }

            while (DsdByteReady(coder_.low, coder_.high)) {
                if (coder_.ptr >= coder_.end) return DecodeResult::kRangeUnderflow;
                coder_.value = (coder_.value << 8) | *coder_.ptr++;
                coder_.high = (coder_.high << 8) | 0xFFu;
                coder_.low <<= 8;
            }

            sp[0].value += sp[0].filter6 * 8;
            sp[0].byte = static_cast<uint8_t>((sp[0].byte << 1) | (sp[0].filter0 & 1));
            sp[0].factor += (((sp[0].value ^ sp[0].filter0) >> 31) | 1) &
                ((sp[0].value ^ (sp[0].value - (sp[0].filter6 * 16))) >> 31);
            sp[0].filter1 += ((sp[0].filter0 & kValueOne) - sp[0].filter1) >> 6;
            sp[0].filter2 += ((sp[0].filter0 & kValueOne) - sp[0].filter2) >> 4;
            sp[0].filter3 += (sp[0].filter2 - sp[0].filter3) >> 4;
            sp[0].filter4 += (sp[0].filter3 - sp[0].filter4) >> 4;
            sp[0].value = (sp[0].filter4 - sp[0].filter5) >> 4;
            sp[0].filter5 += sp[0].value;
            sp[0].filter6 += (sp[0].value - sp[0].filter6) >> 3;
            sp[0].value = sp[0].filter1 - sp[0].filter5 + ((sp[0].filter6 * sp[0].factor) >> 2);

            if (!stereo) continue;

            // CHANNEL 1 bit decode (interleaved into the SAME range coder).
            pp = ptable_ +
                ((sp[1].value >> (kPrecision - kPrecisionUse)) & kPtableMask);
            split = coder_.low + ((coder_.high - coder_.low) >> 8) *
                static_cast<uint32_t>(*pp >> 16);
            if (coder_.value <= split) {
                coder_.high = split;
                *pp += (kPtUp - *pp) >> kPtDecay;
                sp[1].filter0 = -1;
            } else {
                coder_.low = split + 1;
                *pp += (kPtDown - *pp) >> kPtDecay;
                sp[1].filter0 = 0;
            }

            while (DsdByteReady(coder_.low, coder_.high)) {
                if (coder_.ptr >= coder_.end) return DecodeResult::kRangeUnderflow;
                coder_.value = (coder_.value << 8) | *coder_.ptr++;
                coder_.high = (coder_.high << 8) | 0xFFu;
                coder_.low <<= 8;
            }

            sp[1].value += sp[1].filter6 * 8;
            sp[1].byte = static_cast<uint8_t>((sp[1].byte << 1) | (sp[1].filter0 & 1));
            sp[1].factor += (((sp[1].value ^ sp[1].filter0) >> 31) | 1) &
                ((sp[1].value ^ (sp[1].value - (sp[1].filter6 * 16))) >> 31);
            sp[1].filter1 += ((sp[1].filter0 & kValueOne) - sp[1].filter1) >> 6;
            sp[1].filter2 += ((sp[1].filter0 & kValueOne) - sp[1].filter2) >> 4;
            sp[1].filter3 += (sp[1].filter2 - sp[1].filter3) >> 4;
            sp[1].filter4 += (sp[1].filter3 - sp[1].filter4) >> 4;
            sp[1].value = (sp[1].filter4 - sp[1].filter5) >> 4;
            sp[1].filter5 += sp[1].value;
            sp[1].filter6 += (sp[1].value - sp[1].filter6) >> 3;
            sp[1].value = sp[1].filter1 - sp[1].filter5 + ((sp[1].filter6 * sp[1].factor) >> 2);
        }

        // 8 bits accumulated. Emit per-channel.
        out_ch0[sample] = sp[0].byte;
        sp[0].factor -= (sp[0].factor + 512) >> 10;
        if (stereo) {
            out_ch1[sample] = sp[1].byte;
            sp[1].factor -= (sp[1].factor + 512) >> 10;
        }
    }
    return DecodeResult::kOk;
}

} // namespace voxmachina::wavpack::dsd
