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

// Translates WavPack DSD sub-blocks (mode 0 = uncompressed, mode 1 = FAST,
// mode 3 = HIGH) into raw 1-bit DSD bytes, MSB-first. Clean-room from
// libwavpack unpack_dsd.c (BSD-3-Clause, read-only). No
// vendored source; the shipped translation is byte-equivalent by spec.
//
// Output contract:
//  - DSD bytes are MSB-first (bit 7 = earliest DSD sample in time).
//  - DecodeBlock writes `block_samples` bytes per channel into the caller's
//    per-channel output buffers. No interleaving — the bridge assembles the
//    4096-byte BLOCK_PER_CHANNEL emission cycles consumed by the existing
//    DSD pipeline (DsdByteSource expects DSF de-interleave shape).

#pragma once

#include <cstdint>
#include <cstddef>
#include <vector>

#include "../wv_bitstream.h"

namespace voxmachina::wavpack::dsd {

// DSD compression mode byte (second byte of ID_DSD_BLOCK sub-block payload).
constexpr uint8_t kModeUncompressed = 0;
constexpr uint8_t kModeFast         = 1;
constexpr uint8_t kModeHigh         = 3;

constexpr int kMaxChannels   = 2;
constexpr int kMaxHistoryBits = 5;        // libwavpack MAX_HISTORY_BITS
constexpr int kMaxBytesPerBin = 1280;     // libwavpack MAX_BYTES_PER_BIN

// HIGH mode constants — verbatim from libwavpack unpack_dsd.c.
constexpr int      kPtableBits     = 8;
constexpr int      kPtableBins     = 1 << kPtableBits;
constexpr uint32_t kPtableMask     = static_cast<uint32_t>(kPtableBins - 1);
constexpr int32_t  kPtUp           = 0x010000fe;
constexpr int32_t  kPtDown         = 0x00010000;
constexpr int      kPtDecay        = 8;
constexpr int      kPrecision      = 20;
constexpr int32_t  kValueOne       = 1 << kPrecision;
constexpr int      kPrecisionUse   = 12;
// kRateS informational: libwavpack convention for the rate_s stream parameter
// in HIGH mode is 20. Not enforced — see the clamp in wv_dsd_decoder.cpp
// InitHigh(), which accepts any stream value in [0,31] and falls back to 20
// for out-of-range values. No code should depend on this constant directly.

enum class DecodeResult : int32_t {
    kOk                 = 0,
    kInvalidMode        = 1,
    kTruncatedSubBlock  = 2,
    kBadHistory         = 3,
    kRangeUnderflow     = 4,
    kSizeMismatch       = 5,
    kInternalError      = 6,
};

// FAST-mode per-context probability table state. Allocated at init from the
// sub-block payload; survives unchanged across all decode_fast() calls within
// the same WavPack block.
struct FastTables {
    // probabilities[bin*256 + code] (flat, row-major)
    std::vector<uint8_t>  probabilities;
    // summed_probabilities[bin*256 + i] = Σ probabilities[bin][0..i] (row-major)
    std::vector<uint16_t> summed_probabilities;
    // value_lookup[bin] = pointer into lookup_buffer (nullptr when bin has zero total)
    std::vector<uint8_t*> value_lookup;
    std::vector<uint8_t>  lookup_buffer;
    int history_bins = 0;
    int history_mask = 0;
};

// HIGH-mode per-channel IIR filter + 256-entry shared probability table.
struct HighChannelState {
    int32_t filter1 = 0;
    int32_t filter2 = 0;
    int32_t filter3 = 0;
    int32_t filter4 = 0;
    int32_t filter5 = 0;
    int32_t filter6 = 0;
    int32_t factor  = 0;
    int32_t value   = 0;
    int32_t filter0 = 0;     // per-bit decision (-1 or 0)
    uint8_t byte    = 0;     // accumulator across 8 bits of one DSD sample
};

// Decoder owned by the bridge across a play session; state-reset on seek is
// in-place (allocation-free).
class WvDsdDecoder {
public:
    WvDsdDecoder() = default;

    // (Re)initialise from the ID_DSD_BLOCK sub-block payload. The payload is
    // structured as:
    //   byte 0: dsd_rate_shift   (log2 of DSD multiplier; bridge consumes upstream)
    //   byte 1: mode             (0, 1, or 3)
    //   bytes 2..N-1: mode-specific init bytes + arithmetic-coder body
    //
    // `data` MUST remain valid until DecodeBlock returns — the decoder reads
    // bytes from the original buffer (no copy).
    //
    // `block_samples` is the number of DSD bytes per channel that this WavPack
    // block decodes to (from BlockHeader.block_samples).
    DecodeResult InitFromIdDsdBlock(const uint8_t* data, std::size_t len,
                                    int channels, uint32_t block_samples) noexcept;

    // Decode the entire WavPack block. `out_ch0` / `out_ch1` must each be at
    // least `block_samples` bytes; `out_ch1` is unused when channels == 1.
    // Returns kOk on byte-for-byte correct decode; otherwise the caller treats
    // the block as mute (per libwavpack precedent: emit 0x55 for the duration).
    DecodeResult DecodeBlock(uint8_t* out_ch0, uint8_t* out_ch1) noexcept;

    int Channels()       const noexcept { return channels_; }
    uint8_t Mode()       const noexcept { return mode_; }
    uint32_t BlockSamples() const noexcept { return block_samples_; }

private:
    DecodeResult InitFast(const uint8_t* data, std::size_t len) noexcept;
    DecodeResult InitHigh(const uint8_t* data, std::size_t len) noexcept;
    DecodeResult DecodeUncompressed(uint8_t* out_ch0, uint8_t* out_ch1) noexcept;
    DecodeResult DecodeFastBlock(uint8_t* out_ch0, uint8_t* out_ch1) noexcept;
    DecodeResult DecodeHighBlock(uint8_t* out_ch0, uint8_t* out_ch1) noexcept;

    RangeCoder       coder_{};
    FastTables       fast_{};
    int32_t          ptable_[kPtableBins] = {};
    HighChannelState high_[kMaxChannels];
    int      channels_      = 0;
    uint8_t  mode_          = kModeUncompressed;
    uint32_t block_samples_ = 0;
    int      p0_            = 0;       // FAST mode current context
    int      p1_            = 0;       // FAST mode alt context (stereo)
    const uint8_t* raw_byte_ptr_ = nullptr; // mode-0 raw byte cursor
    const uint8_t* raw_byte_end_ = nullptr;
};

// Initialise the HIGH-mode probability table in-place (no allocation).
// Matches libwavpack init_ptable byte-for-byte.
void InitPtable(int32_t (&table)[kPtableBins], int rate_i, int rate_s) noexcept;

} // namespace voxmachina::wavpack::dsd
