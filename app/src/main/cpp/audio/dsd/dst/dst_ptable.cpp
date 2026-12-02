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

// Probability_Tables() parser. Direct transcription of Table 10.14
// (ISO/IEC 14496-3 Subpart 10), augmented with the field-bound checks
// from §10.6.2.1.2.9 and the PC_Method/PCPO/PCPC lookups from
// Tables 10.21 and 10.22.

#include "dst_ptable.h"

namespace voxmachina::dsd::dst {

void PTableStore::Reset() noexcept {
    nr_of_ptables_ = 0;
    for (unsigned i = 0; i < kMaxPtables; ++i) {
        len_[i] = 0;
        for (unsigned j = 0; j < kMaxPtableLen; ++j) p_one_[i][j] = 0;
    }
}

PTableParseStatus PTableStore::Parse(BitReader& reader,
                                     unsigned nr_of_ptables) noexcept {
    if (nr_of_ptables > kMaxPtables) {
        return PTableParseStatus::kTooManyPtables;
    }
    nr_of_ptables_ = nr_of_ptables;

    for (unsigned ptable_nr = 0; ptable_nr < nr_of_ptables; ++ptable_nr) {
        // Coded_Ptable_Len : 6 bits, UiMsbf. Ptable_Len = +1.
        const uint32_t coded_ptable_len = reader.ReadBits(6);
        if (reader.exhausted()) return PTableParseStatus::kUnderRead;
        const unsigned ptable_len = coded_ptable_len + 1u;  // ∈ [1, 64]
        len_[ptable_nr] = static_cast<uint8_t>(ptable_len);

        if (ptable_len == 1u) {
            // Spec: P_one[ptable_nr][0] = 128.
            p_one_[ptable_nr][0] = 128;
            continue;
        }

        // Coded_Ptable : 1 bit, BsMsbf.
        const uint32_t coded_ptable = reader.ReadBits(1);
        if (reader.exhausted()) return PTableParseStatus::kUnderRead;

        if (coded_ptable == 0u) {
            // Plain encoding: each entry is Coded_P_one (7 bits) + 1.
            // Coded_P_one ∈ [0, 127] → P_one ∈ [1, 128] by construction;
            // no further range check needed on this path.
            for (unsigned i = 0; i < ptable_len; ++i) {
                const uint32_t coded_p_one = reader.ReadBits(7);
                if (reader.exhausted()) return PTableParseStatus::kUnderRead;
                p_one_[ptable_nr][i] = static_cast<int32_t>(coded_p_one + 1u);
            }
        } else {
            // Predictive + Rice encoding.
            //
            // PC_Method : 2 bits. PCPO determined from Table 10.21.
            const uint32_t pc_method = reader.ReadBits(2);
            if (reader.exhausted()) return PTableParseStatus::kUnderRead;
            if (pc_method == 0x3u) return PTableParseStatus::kPCMethodReserved;

            const unsigned pcpo = kPcpoByMethod[pc_method];
            const int* const pcpc = kPcpcByMethod[pc_method];

            if (pcpo >= ptable_len) {
                // Spec: PCPO < Ptable_Len[ptable_nr] (§10.6.2.1.2.9 narrative).
                // Structurally distinct from PC_Method==`11` reservation,
                // so we report a dedicated status.
                return PTableParseStatus::kPCPOOutOfRange;
            }

            // First PCPO entries: stored directly as Coded_P_one+1.
            // Coded_P_one ∈ [0,127] → P_one ∈ [1,128] by construction.
            for (unsigned i = 0; i < pcpo; ++i) {
                const uint32_t coded_p_one = reader.ReadBits(7);
                if (reader.exhausted()) return PTableParseStatus::kUnderRead;
                p_one_[ptable_nr][i] = static_cast<int32_t>(coded_p_one + 1u);
            }

            // PCM : 3 bits. Range [0, 4].
            const uint32_t pcm = reader.ReadBits(3);
            if (reader.exhausted()) return PTableParseStatus::kUnderRead;
            if (pcm > 4u) return PTableParseStatus::kPCMOutOfRange;

            // Remaining entries: Rice-coded delta from linear prediction.
            for (unsigned i = pcpo; i < ptable_len; ++i) {
                // Run-length: count zeros until a terminating one.
                unsigned run_length = 0;
                while (true) {
                    const uint32_t rl_bit = reader.ReadBits(1);
                    if (reader.exhausted()) return PTableParseStatus::kUnderRead;
                    if (rl_bit == 1u) break;
                    ++run_length;
                    // Bounded by remaining bits; BitReader will exhaust before
                    // run_length can grow without bound, so no further cap.
                }

                // LSBs : PCM bits (0..4). Read zero bits when PCM == 0.
                uint32_t lsbs = 0;
                if (pcm > 0) {
                    lsbs = reader.ReadBits(pcm);
                    if (reader.exhausted()) return PTableParseStatus::kUnderRead;
                }

                int32_t delta = static_cast<int32_t>((run_length << pcm) + lsbs);
                if (delta != 0) {
                    const uint32_t sign = reader.ReadBits(1);
                    if (reader.exhausted()) return PTableParseStatus::kUnderRead;
                    if (sign == 1u) delta = -delta;
                }

                // Linear-prediction reconstruction:
                //   P_one[i] = Delta - Σ PCPC[k] * P_one[i - k - 1]
                int32_t value = delta;
                for (unsigned tap = 0; tap < pcpo; ++tap) {
                    value -= pcpc[tap] * p_one_[ptable_nr][i - tap - 1];
                }
                // Spec §10.6.2.1.2.9: P_one[ptable_nr][i] ∈ [1, 128].
                // A predicted value outside that range is a stream
                // corruption signal. We MUST detect it here — Q = K * P
                // in the arithmetic decoder would otherwise overflow
                // (P=200 with K=15 → Q=3000, exceeding the 12-bit A
                // register, producing a nonsense AmQ and silent
                // mis-decode).
                if (value < 1 || value > 128) {
                    return PTableParseStatus::kPOneOutOfRange;
                }
                p_one_[ptable_nr][i] = value;
            }
        }
    }
    return PTableParseStatus::kOk;
}

} // namespace voxmachina::dsd::dst
