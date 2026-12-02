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

package com.voxmachinaaudio.player.ui.viewmodel

/**
 * Pure codec-token → display-string mapping for the Memoriae Sacrae codec lineage list.
 *
 * Returns the user-facing display string for a recognized codec token, or `null` to
 * OMIT the codec from the lineage list entirely (unknown tokens silently
 * absent, not exposed). The "omit on unmapped" posture is intentional: publishing an
 * internal codec token name to the Memoriae Sacrae surface would be a vocabulary leak.
 *
 * **The display wording is final.** Do NOT paraphrase, re-order, or alter the display
 * strings. Any future addition requires an editorial review before the new entry ships.
 *
 * DSD family: any token matching `^DSD\d*$` (i.e. `DSD`, `DSD64`, `DSD128`,
 * `DSD256`, `DSD512`, `DSD1024`, `DSD2048`) maps to `"$codec bitstream"` — the
 * rate numeral is load-bearing vocabulary that must survive verbatim into the display.
 *
 * Pure/testable — no Android imports. May be called from any context.
 */
public fun memoriaeCodecDisplayName(codec: String): String? = when (codec) {
    "FLAC"     -> "FLAC bitstream"
    "ALAC"     -> "ALAC bitstream"
    "MP3"      -> "MP3 bitstream"
    "AAC"      -> "AAC bitstream"
    "Opus"     -> "Opus bitstream"
    "Vorbis"   -> "Vorbis bitstream"
    "OGG"      -> "Ogg Vorbis bitstream"
    "WavPack"  -> "WavPack bitstream"
    "APE"      -> "Monkey's Audio bitstream"
    "WMA"      -> "WMA bitstream"
    "AIFF"     -> "AIFF stream"
    "WAV"      -> "WAV stream"
    "PCM"      -> "PCM stream"
    else       -> {
        // DSD family: DSD, DSD64, DSD128, DSD256, DSD512, DSD1024, DSD2048
        if (codec.matches(Regex("^DSD\\d*$"))) "$codec bitstream" else null
    }
}
