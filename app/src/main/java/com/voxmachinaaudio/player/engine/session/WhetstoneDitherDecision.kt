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

package com.voxmachinaaudio.player.engine.session

/**
 * Pure dither-gate decision for The Wright's Whetstone
 *
 * Extracted from the inline logic in [SessionFactory.createSession] so it can be unit-tested
 * independently.
 *
 * **Decision table:**
 *
 * | bitPerfect | output < 32 | whetstoneRawTruncation | result (dither?) |
 * |------------|-------------|------------------------|-----------------|
 * | true       | any         | any                    | false  (I-BP)   |
 * | false      | false (=32) | any                    | false  (S32 — packer never dithers; §PK1) |
 * | false      | true        | true  (Burr)           | false  (Burr suppresses TPDF) |
 * | false      | true        | false (Honed)          | true   (TPDF injected) |
 *
 * **I-BP (PARAMOUNT):** `if (bitPerfect) return false` is the FIRST statement and is NEVER
 * reordered below the `<32` gate or the Burr branch.  A BIT_PERFECT session returns `false`
 * unconditionally regardless of [whetstoneRawTruncation], [outputBitDepthBits], or any persisted
 * Burr state.  The Burr broadening lives strictly below the BP guard and cannot reach a BP
 * session under any combination of arguments.
 *
 * **S32:** 32-bit output is excluded because [PcmPacker.packS32_LE] takes no
 * `ditherMode` / `ditherSource` parameter — float32→int32 is lossless for practical amplitudes
 * (§PK1, comment at `PcmPacker.kt:210`).  The dither dispatch (`packInto`, `:104-116`) routes
 * `S24_IN_32` and friends by their **effective** `bitResolution` (S24_IN_32 → 24, not 32),
 * so the discriminator "the packer actually dithers" ⟺ `outputBitDepthBits < 32`.
 *
 * Two in-tree witnesses already encode this discriminator — the gate converges the engine
 * truth onto what both already trust:
 * - `dspChain` composition in `SessionFactory.kt` (~:374–378):
 *   `if (spec.bitResolution == 32) PCM_PACKER_S32_LE else PCM_PACKER_DITHERED`
 * - `packerDitherActive` in `SessionFactory.kt` (~:510):
 *   `!bitPerfect && spec.bitResolution < 32`
 *
 * **Native ApplyGain boundary:** the Burr governs the **PcmPacker TPDF only** — it has no
 * effect on the native `ApplyGain` dither (`sessionGainDitherActive`, `SessionFactory.kt:326`).
 * That stage uses the identical `<32` discriminator but is settled double-dither policy and
 * is NOT controlled by [whetstoneRawTruncation].
 *
 * **arch.DSP.5:** this function is a pure predicate only — it does NOT construct
 * a [com.voxmachinaaudio.player.audio.dither.RandomDitherSource].  The caller
 * ([SessionFactory.createSession]) constructs a fresh instance per session-build.
 */
internal fun shouldDitherProgramAudio(
    bitPerfect: Boolean,
    whetstoneRawTruncation: Boolean,
    outputBitDepthBits: Int,
): Boolean {
    // I-BP (PARAMOUNT): bit-perfect sessions never dither. FIRST statement — never reorder below.
    if (bitPerfect) return false

    // The PcmPacker dithers only sub-32-bit output; packS32_LE never dithers (§PK1).
    // So dither is "actually applied" iff output < 32. At 32-bit there is nothing to honor or suppress.
    val packerDithers = outputBitDepthBits < 32
    if (!packerDithers) return false

    // Wherever dither IS applied, the Burr (raw round-without-dither) suppresses it.
    val useBurr = whetstoneRawTruncation
    return !useBurr
}
