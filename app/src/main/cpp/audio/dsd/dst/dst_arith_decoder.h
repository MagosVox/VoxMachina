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

// Arithmetic decoder, reference model per ISO/IEC 14496-3 Subpart 10
// §10.7.2.2, Figures 10.8 / 10.9 / 10.10 / 10.11, Table 10.23.
//
// Registers (Table 10.23):
//   - A : 12-bit unsigned interval size
//   - C : 12-bit unsigned partial code value
//   - K : 4-bit derived approximation of A,  K = (A>>8) | ((A>>7) & 1)
//   - P : 8-bit probability supplied by source model (1..128)
//   - Q : 12-bit, Q = K * P
//
// Decode one bit E (§10.7.2.2 normative prose):
//   if (C >= A - Q) { E = 1; C -= (A - Q); A = Q;     }
//   else            { E = 0; A -= Q;                  }
//
// Note on the >= vs > boundary
// ------------------------------
// Figure 10.10's ASCII flow-chart depicts the decision as `C > A - Q`, but the
// normative prose of §10.7.2.2 immediately below the figure states:
//   "If C is greater than or equal to A-Q, then the arithmetic code lies in
//    the upper part of the interval which means that the original bit
//    encoded, E, was a `1' bit"
// Per ISO drafting convention the prose is normative and the figure is
// illustrative; when they disagree the prose governs. The libdstdec
// reference implementation likewise uses `>=` (read-only consultation; no
// code derived). Mirroring the figure (`>`) would mis-decode real
// libdstdec-encoded streams at every `C == A-Q` instant, a silent bit-flip
// of roughly 24 Hz at DSD64, and a test encoder that made the same misreading
// would hide it from round-trip tests. The boundary is `>=` here and in the
// encoder in dst_tests.cpp; a hand-traced oracle vector there exercises the
// `C == A-Q` boundary directly, so the tests do not share the misreading.
//
// Renormalize (Figure 10.11):
//   while (A < 0x800) { A <<= 1; C = (C << 1) | D; } // D = next bit
//
// Initialization (Figure 10.9):
//   A = 0xFFF, C = 0
//   for i in 0..12 : D = next bit; C = (C << 1) | D
//   (The leading bit is overwritten by shift-left propagation; the spec
//    notes this is intentional, since the first stream bit is always 0.)
//
// EOF handling: after A_Data is exhausted, "Input next bit D" returns 0
// (spec §10.7.2.2 paragraph 4). We honour that by letting BitReader return
// 0 on under-read.
//
// Invariants:
//   - bit-exact reproduction of reference outputs on test vectors.
//   - zero allocation per decoded bit; state is fixed POD.
//
// Clean-room: authored from the spec figures listed above; no libdstdec or
// FFmpeg source was lifted. The 12-bit register shape is mandated by
// Table 10.23 directly.

#pragma once

#include <cstdint>

#include "dst_bitstream.h"

namespace voxmachina::dsd::dst {

class ArithDecoder {
public:
    constexpr ArithDecoder() noexcept = default;

    // Bind the decoder to a bit reader and run the initialization sequence
    // (Figure 10.9). The reader must already be positioned at the first
    // bit of A_Data. After Init returns, DecodeBit() may be called.
    //
    // If the buffer is too small to seed the 13 initial bits the reader
    // will go exhausted; the decoder still becomes usable (all subsequent
    // bits are treated as zero per the spec's EOF rule), so the caller can
    // rely on a deterministic decode rather than UB.
    void Init(BitReader* reader) noexcept;

    // Decode one bit E ∈ {0,1} given the probability P ∈ [1, 128].
    // Returns 0 on under-read after the buffer is fully consumed.
    //
    // Hot path: no branches besides the C>=A-Q comparison and the
    // renormalize loop; no allocation; no virtual dispatch.
    //
    // Boundary is `>=` per §10.7.2.2 normative prose; see file-header
    // doctrinal note. Figure 10.10's `>` is illustrative and inaccurate.
    inline uint32_t DecodeBit(uint32_t P) noexcept {
        // K = (A>>8) | ((A>>7) & 1)   — spec Figure 10.10
        const uint32_t K = (A_ >> 8) | ((A_ >> 7) & 0x1u);
        const uint32_t Q = K * P;
        const uint32_t AmQ = A_ - Q;

        uint32_t E;
        if (C_ >= AmQ) {
            E = 1;
            C_ -= AmQ;
            A_ = Q;
        } else {
            E = 0;
            A_ = AmQ;
        }

        // Renormalize (Figure 10.11): while A < 0x800, shift left.
        while (A_ < 0x800u) {
            A_ <<= 1;
            C_ = (C_ << 1) | reader_->ReadBit();
            // 12-bit registers — high bits naturally fall off via the
            // 0xFFF mask we apply when comparing. Since A starts at 0xFFF
            // and never exceeds it (A = Q ≤ K*128 ≤ 16*128 = 2048; or
            // A -= Q stays ≤ original A), A remains within 12 bits.
            // C grows by one shift per renorm step but we only ever
            // compare C against A on the next round; per spec the
            // implicit modulo-2^12 is fine because (A-Q) bounds C from
            // below at each step.
            C_ &= 0xFFFu;
            A_ &= 0xFFFu;  // defensive; see analysis above.
        }
        return E;
    }

    // Accessors for tests / spec-trace assertions.
    inline uint32_t A() const noexcept { return A_; }
    inline uint32_t C() const noexcept { return C_; }

    // Reserved-leading-bit validity flag. Set true by Init() when the
    // leading A_Data bit was non-zero — i.e. the stream violates the
    // §10.7.2.2 Figure 10.9 convention that the first transmitted bit is
    // always zero. Callers MUST consult this after Init() and reject the
    // frame with a typed status on true. FFmpeg `libavcodec/dstdec.c:312-
    // 315` treats this exact condition as AVERROR_INVALIDDATA (read-only
    // consultation; no code derived).
    inline bool reserved_nonzero() const noexcept { return reserved_nonzero_; }

private:
    BitReader* reader_ = nullptr;
    uint32_t A_ = 0;
    uint32_t C_ = 0;
    bool reserved_nonzero_ = false;
};

} // namespace voxmachina::dsd::dst
