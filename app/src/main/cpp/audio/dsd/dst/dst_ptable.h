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

// Probability-table parser per ISO/IEC 14496-3 Subpart 10 §10.6.2.1.2.9 +
// Table 10.14. Parses the Probability_Tables() section of a DST
// Audio_Frame header into pre-allocated storage.
//
// Per spec §10.7.2.3:
//   P-tables are parsed ONCE per Audio_Frame from the bitstream header,
//   and remain STATIC for the duration of that frame. There is no
//   Huffman-style mid-frame adaptive update.
//
// Storage discipline: all P-table state is pre-allocated at
// construction. The Reset() / Parse() pair operate in-place — no malloc,
// no realloc, no heap touch on the hot path.
//
// Bounds (from spec):
//   - Ptable_Len[i] ∈ [1, 64]                        (§10.6.2.1.2.9, Table 10.14)
//   - P_one[i][j]   ∈ [1, 128]                        (§10.6.2.1.2.9)
//   - Nr_Of_Ptables ≤ kMaxPtables                     (engine-imposed cap; spec
//                                                       does not explicitly cap
//                                                       but the source-model
//                                                       cap is the per-channel
//                                                       Element[][] count from
//                                                       Mapping, bounded in
//                                                       practice by N_Channels.
//                                                       64 is a conservative
//                                                       ceiling well above any
//                                                       conformant DST stream.)
//   - PCPO ∈ {1, 2, 3} (PC_Method `00`/`01`/`10`)    (Table 10.21)
//   - PCM  ∈ [0, 4]                                   (§10.6.2.1.2.9.5)
//
// PC_Method `11` is "Not used" per Table 10.21 — encountering it is a
// stream-corruption signal; we reject the parse.
//
// Cross-reference doctrine: structure is the pseudocode of Table 10.14
// transcribed into typed C++. Variable names track the spec.

#pragma once

#include <cstdint>

#include "dst_bitstream.h"

namespace voxmachina::dsd::dst {

inline constexpr unsigned kMaxPtableLen = 64;
inline constexpr unsigned kMaxPtables   = 64;

enum class PTableParseStatus : uint8_t {
    kOk = 0,
    kUnderRead,          // bitstream ran out mid-parse
    kPCMethodReserved,   // PC_Method == `11` (Table 10.21: Not used)
    kPCMOutOfRange,      // PCM > 4
    kTooManyPtables,     // Nr_Of_Ptables exceeds compile-time bound
    kPCPOOutOfRange,     // PCPO >= Ptable_Len (§10.6.2.1.2.9 narrative).
                         // Structurally distinct from kPCMethodReserved
                         // — split out so the
                         // engine can distinguish "header named an
                         // unimplemented PC_Method" from "named a valid
                         // method whose taps overrun the table length".
    kPOneOutOfRange,     // Reconstructed P_one[ptable_nr][i] fell outside
                         // the spec range [1, 128]. Per §10.6.2.1.2.9 the
                         // final P_one entries MUST be in [1, 128]; a
                         // Rice-delta sequence that drives the predicted
                         // value out of bound is a stream-corruption
                         // signal. Detected at decode time, before the
                         // out-of-range value can feed Q = K*P in the
                         // arithmetic decoder where it would overflow.
};

// Pre-allocated probability-table storage. Constructed once per decoder;
// Reset() between frames, Parse() reads the header into it in place.
class PTableStore {
public:
    PTableStore() noexcept = default;

    // Wipes lengths to 0 and entry storage to a deterministic 0 fill.
    // Called once per Audio_Frame at the start of P-table re-parse.
    void Reset() noexcept;

    // Parse Probability_Tables() per Table 10.14. Returns kOk on success
    // and populates `len[]` + `p_one[][]` for indices 0..nr_of_ptables-1.
    //
    // Caller supplies `nr_of_ptables` — that value is computed from the
    // preceding Mapping() syntax (§10.6.2.1.2.6) and the caller is
    // responsible for that derivation; this parser owns only the table parse.
    PTableParseStatus Parse(BitReader& reader, unsigned nr_of_ptables) noexcept;

    inline unsigned NrOfPtables() const noexcept { return nr_of_ptables_; }

    // Length of P-table `ptable_nr`, in [1, 64].
    inline unsigned Len(unsigned ptable_nr) const noexcept {
        return len_[ptable_nr];
    }

    // P_one[ptable_nr][entry_nr]; in [1, 128].
    inline int32_t POne(unsigned ptable_nr, unsigned entry_nr) const noexcept {
        return p_one_[ptable_nr][entry_nr];
    }

private:
    // Per Table 10.21: PCPO and PCPC lookup, indexed by PC_Method (0..2).
    // PC_Method == 3 is rejected before we reach here.
    static constexpr unsigned kPcpoByMethod[3] = {1u, 2u, 3u};
    // PCPC is signed.
    static constexpr int kPcpcByMethod[3][3] = {
        { -1,  0,  0 },   // PC_Method 00: PCPC = { -1 }
        { -2,  1,  0 },   // PC_Method 01: PCPC = { -2,  1 }
        { -3,  3, -1 },   // PC_Method 10: PCPC = { -3,  3, -1 }
    };

    unsigned nr_of_ptables_ = 0;
    uint8_t  len_[kMaxPtables] = {};
    // Spec says final entries are in [1,128] but the intermediate Delta
    // computation produces signed values that get accumulated into the
    // tail entries before being checked. Per the spec text, post-parse
    // P_one values are in [1, 128] regardless of representation; we use
    // int32_t internally to avoid overflow in the running prediction.
    int32_t  p_one_[kMaxPtables][kMaxPtableLen] = {};
};

} // namespace voxmachina::dsd::dst
