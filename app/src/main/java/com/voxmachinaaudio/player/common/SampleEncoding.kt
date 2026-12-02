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

package com.voxmachinaaudio.player.common

/**
 * How a source's samples are encoded before decode: integer or floating point.
 *
 * Witness only, wherever it is carried (source metadata, source truth, diagnostics snapshot):
 * the Pipeline Peek shows it; no decision reads it.
 */
enum class SampleEncoding {
    /** Floating-point samples (for example 32-bit float WAV). */
    FLOAT,

    /** Integer samples (for example 24-bit integer WAV). */
    INTEGER,
}

/**
 * Classifies the sample encoding of a live decode, from FFmpeg's own container
 * and codec names. Returns null whenever the encoding is not witnessed; it never
 * defaults to integer or float.
 *
 * Keys are FFmpeg's `iformat->name` ([containerFormat]) and decoder `codec->name`
 * ([codecName]). Containers and the WavPack codec are matched exactly; PCM codec
 * names by prefix (`pcm_f`, `pcm_s`) plus exact `pcm_u8`:
 * - Container "wav" or "aiff": classed from the codec name alone. `pcm_f*` is
 *   [SampleEncoding.FLOAT]; `pcm_s*` and `pcm_u8` are [SampleEncoding.INTEGER];
 *   any other codec (mu-law, A-law, ADPCM, MP3-in-WAV) is null. [integerEligible]
 *   is not consulted.
 * - Container "wv" with codec "wavpack": [integerEligible] true is INTEGER, false
 *   is FLOAT, null is null. The caller must pass null unless the decoder's
 *   integer-eligibility was read from a live, successfully opened FFmpeg source;
 *   a raw false from a missing source would read as float.
 * - Every other container ("w64", "caf", ...) is null.
 */
fun stateEncoding(
    containerFormat: String?,
    codecName: String?,
    integerEligible: Boolean?,
): SampleEncoding? = when (containerFormat) {
    "wav", "aiff" -> when {
        codecName == null -> null
        codecName.startsWith("pcm_f") -> SampleEncoding.FLOAT
        codecName.startsWith("pcm_s") || codecName == "pcm_u8" -> SampleEncoding.INTEGER
        else -> null
    }
    "wv" -> if (codecName == "wavpack") {
        when (integerEligible) {
            true -> SampleEncoding.INTEGER
            false -> SampleEncoding.FLOAT
            null -> null
        }
    } else {
        null
    }
    else -> null
}
