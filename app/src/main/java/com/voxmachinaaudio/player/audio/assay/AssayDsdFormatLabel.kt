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

package com.voxmachinaaudio.player.audio.assay

import android.content.Context
import android.net.Uri
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.audio.dsd.parseDsdHeader
import com.voxmachinaaudio.player.data.Song

/**
 * Derives the DSD format/rate label for [AssayResult.dsdFormatLabel] via a
 * cheap **header-only** probe — no PCM decode, no DSD byte-source
 * construction, no native DSD/DST/WavPack-DSD bridge involvement.
 *
 * **Scope decision:** full DSD Tier-1 decode is deliberately
 * out of scope for this gate. The design requires reuse of "the
 * standard path (`BufferedSourcePipeline` + extractor family)" and
 * explicitly forbids new native code; DSD decode instead requires the
 * `heretical`/DSD byte-source stack (DSF/DFF/DST/WavPack-DSD dispatch,
 * DoP/decimation transport) — a materially larger and differently-shaped
 * surface than the FLAC/FFmpeg `BufferedSourcePipeline` reuse this gate is
 * scoped around. Per the DSD entry requirement:
 * "for DSD sources, WITHHOLD the PCM-idiom effective-bit-depth conclusion
 * ... instead record the DSD format/rate." This helper satisfies exactly
 * that withheld form — [AssayDecodeDriver] never attempts a DSD PCM decode;
 * a future extension may widen this to full DSD-domain
 * level metrics ([AssayResult.postDecimation]).
 *
 * Reuses [parseDsdHeader] — the same pure-Kotlin header parser
 * [com.voxmachinaaudio.player.data.BitPerfectScanner] already uses for
 * its DSD witness ladder — rather than hand-rolling a second parse.
 */
internal object AssayDsdFormatLabel {

    /**
     * @return A human-legible format/rate label (e.g. "DSD64 / 2.8224 MHz /
     *   1-bit"), or null if the header could not be parsed (corrupt file,
     *   unrecognized DSD variant, or the song is not actually DSD despite
     *   [Song.isDsd]).
     */
    fun derive(context: Context, song: Song): String? {
        val info = runCatching {
            parseDsdHeader(
                uriString = song.uri,
                displayName = song.fileName,
                mimeType = song.mimeType,
                openStream = { raw -> context.contentResolver.openInputStream(Uri.parse(raw)) },
                openSize = { raw ->
                    runCatching {
                        context.contentResolver.openFileDescriptor(Uri.parse(raw), "r")
                            ?.use { it.statSize } ?: -1L
                    }.getOrDefault(-1L)
                },
                ensureActive = {},
            )
        }.getOrNull() ?: return null

        return format(info)
    }

    /** Pure formatting — testable without Android. */
    internal fun format(info: DsdStreamInfo): String {
        val rateLabel = info.dsdRate?.displayName ?: "DSD (unrecognized rate)"
        val mhz = info.sampleRateHz / 1_000_000.0
        return "$rateLabel / ${"%.4f".format(mhz)} MHz / 1-bit"
    }
}
