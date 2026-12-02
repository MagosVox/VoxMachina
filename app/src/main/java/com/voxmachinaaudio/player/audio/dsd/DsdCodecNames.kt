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

package com.voxmachinaaudio.player.audio.dsd

/**
 * The FFmpeg codec names that mean "this decode is DSD" - the single home of the set, the
 * decoded-codec sibling of [DsdMimeTypes] (which names DSD by what a server ADVERTISES).
 *
 * Under Charter section XI.1, the
 * received bytes are witnessed before any fidelity claim, and a DSD stream decoded by FFmpeg
 * is a conversion in fact - FFmpeg's DSD decoders emit float PCM, and the Engine never hands
 * DSD to a decoder that would convert it. The network resolver, the two integer-bypass
 * assemblers, the transcoding detector's expectation table, the lossless container oracle and,
 * the local probe, the local build arm and the bit-perfect scanner
 * all read this one set, so the name list cannot drift between them.
 *
 * What is deliberately NOT in the set:
 * - `dsd_u8` - a fictional name; FFmpeg has no such codec (see the oracle KDocs).
 * - `wvdsd` - FFmpeg never emits it. WavPack-DSD decodes under the codec `wavpack`,
 *   identical to float WavPack PCM, so no decoded-codec test can tell them apart. That case
 *   rests on the header sniff and the prewarm witness, and is a DECLARED LIMIT of this
 *   backstop.
 *
 * `HereticalCodecOracle` cannot import this object (the heretical wall, `HereticalSegregationTest`
 * Rule 2) and keeps a literal twin; `HereticalSourceTruthParityTest` pins the twin equal to
 * [ALL_DSD_CODECS].
 */
internal object DsdCodecNames {

    /** The four real FFmpeg DSD codec names (libavcodec/codec_desc.c). */
    internal val FFMPEG_DSD_CODECS: Set<String> = setOf(
        "dsd_lsbf",
        "dsd_msbf",
        "dsd_lsbf_planar",
        "dsd_msbf_planar",
    )

    /** DST-compressed DSDIFF - FFmpeg codec `dst`. Mathematically lossless DSD compression; still DSD. */
    internal const val FFMPEG_DST_CODEC: String = "dst"

    /** Every decoded-codec name that means DSD: the four raw names plus `dst`. */
    internal val ALL_DSD_CODECS: Set<String> = FFMPEG_DSD_CODECS + FFMPEG_DST_CODEC

    /**
     * Decoded-codec DSD test: trimmed, lowercased exact membership of [ALL_DSD_CODECS].
     * Null or blank is not DSD.
     */
    internal fun isDsdCodec(codecName: String?): Boolean {
        val normalized = codecName?.trim()?.lowercase() ?: return false
        return normalized in ALL_DSD_CODECS
    }
}
