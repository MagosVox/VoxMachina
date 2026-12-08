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

package com.voxmachinaaudio.player.ui.components

/**
 * Pure SOURCE → DECODE display-copy seams for the heretical Pipeline Card.
 *
 * Extracted so the DSD truth-rows (which must not read a false "DSD64 · 16-bit · 352.8 kHz" or a
 * mis-named "DSD Decimator → float32") are
 * exercised directly by unit tests against the REAL functions the composable calls (no
 * re-modelled predicate). Parity target: the standard path's SOURCE → DECODE rows
 * (RenderPipelineCard.kt ~line 1353-1394).
 */

/**
 * DSD source Format-row label: `"<format> · 1-bit · <rate>"`.
 *
 * DSD is a 1-bit sigma-delta format at its bit-frequency — NOT the realized-sink PCM depth (the old
 * row printed the decimated 16/24-bit sink depth + the post-decimation rate, a double falsehood).
 * The rate is the DSD bit-frequency in MHz (e.g. 2.82 MHz for DSD64); when it is unknown it falls
 * back to [dsdRateLabel], then to "—" — NEVER a duplicated "DSD" token (the degenerate
 * "DSD · 1-bit · DSD" double-fallback).
 */
internal fun dsdSourceFormatLabel(
    sourceFormatLabel: String?,
    dsdFrequencyHz: Long,
    dsdRateLabel: String?,
): String {
    val rate = if (dsdFrequencyHz > 0L) {
        "${"%.2f".format(dsdFrequencyHz / 1_000_000.0)} MHz"
    } else {
        dsdRateLabel ?: "—"
    }
    return "${sourceFormatLabel ?: "DSD"} · 1-bit · $rate"
}

/**
 * The DECODE-domain suffix for the Decoder row. For DSD the decimator is a DOMAIN step
 * ("decimator → 32-bit float"), matching the standard path — NOT the decoder identity (the decoder is the
 * container parser, set by the factory). Non-DSD float → "32-bit float"; integer → "<depth>-bit integer".
 */
internal fun hereticalDecodeDomainLabel(
    isDsdSource: Boolean,
    outputEncodingIsFloat: Boolean,
    outputBitDepth: Int,
): String = when {
    isDsdSource && outputEncodingIsFloat -> "decimator → 32-bit float"
    outputEncodingIsFloat -> "32-bit float"
    else -> "$outputBitDepth-bit integer"
}

/**
 * Decoder-label fallback when the factory did not stamp a concrete decoder identity. DSD → a
 * generic container parser ("DSD Parser"), NEVER "DSD Decimator" (the decimator is the domain step).
 * Non-DSD → "—" (honest unknown; never a fabricated "MediaCodec" claim).
 */
internal fun hereticalDecoderFallback(isDsdSource: Boolean): String =
    if (isDsdSource) "DSD Parser" else "—"
