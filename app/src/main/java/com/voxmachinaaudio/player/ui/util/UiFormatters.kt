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

package com.voxmachinaaudio.player.ui.util

import com.voxmachinaaudio.player.common.normalizeMime

/**
 * Formats a duration in milliseconds as `H:MM` for the Sanctum Long Vigil
 * "longest session" display.
 *
 * Uses `H:MM` (no seconds) — §1 line 5 spec. Minimum `"0:00"`.
 */
fun formatLongVigilDuration(ms: Long): String {
    val totalSeconds = maxOf(0L, ms) / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    return "%d:%02d".format(hours, minutes)
}

/**
 * Formats an integer with thousands-separator commas, e.g. `1234567 → "1,234,567"`.
 * Locale-stable (uses `Locale.US`) so the visual cadence is consistent across
 * device locales. Two callers, each on its own rationale: Sanctum (a manuscript
 * register, not a localized surface) and the Library Management coverage line
 * (app-wide numeric-cadence consistency).
 */
fun formatThousands(value: Long): String {
    return "%,d".format(java.util.Locale.US, value)
}

/**
 * Formats a duration in milliseconds as `"N hours M minutes"` (with proper
 * singular/plural handling) for prominent Sanctum display. Companion to the
 * compact `formatLongVigilDuration` (which returns `"H:MM"`). Used for the
 * §1 Long Vigil "longest unbroken vigil" line.
 *
 * Examples:
 *   0 ms       → "0 minutes"
 *   45_000 ms  → "0 minutes"  (sub-minute rounds down to 0)
 *   60_000 ms  → "1 minute"
 *   3_660_000  → "1 hour 1 minute"
 *   15_420_000 → "4 hours 17 minutes"
 */
fun formatLongVigilDurationLong(ms: Long): String {
    val totalSeconds = maxOf(0L, ms) / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val hourPart = when {
        hours == 0L -> ""
        hours == 1L -> "1 hour"
        else -> "$hours hours"
    }
    val minutePart = when {
        minutes == 1L -> "1 minute"
        else -> "$minutes minutes"
    }
    return if (hourPart.isEmpty()) minutePart else "$hourPart $minutePart"
}

/** `m:ss` or `h:mm:ss`. Used for individual track duration display. */
fun formatTrackDuration(ms: Long): String {
    val totalSeconds = ms / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds)
    else "%d:%02d".format(minutes, seconds)
}

/** `Xh Ym` or `Xm Ys`. Used for album total duration in headers. */
fun formatAlbumDuration(ms: Long): String {
    val totalSeconds = ms / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) "${hours}h ${minutes}m" else "${minutes}m ${seconds}s"
}

/** `Xh Ym` or `Xm`. Used for artist total duration in headers. */
fun formatArtistDuration(ms: Long): String {
    val totalSeconds = ms / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    return if (hours > 0) "${hours}h ${minutes}m" else "${minutes}m"
}

/**
 * Human-readable display label for an audio MIME type.
 *
 * Module-scoped helper; UI-side only — do NOT use from engine code.
 * (Engine diagnostics route through `SourceMetadataFactory.codecNameFromMime`,
 * which has a different label audience: codec-name not chip-glyph. The two
 * tables are intentionally separate.)
 *
 * [mimeType] is normalized via `common.normalizeMime` — the same MIME-canonicalization
 * derivation point `classifyMime`'s table lookup consults — before matching, so a
 * case-variant MIME (`"Audio/MPEG"`) resolves its declared label ("MP3") instead of
 * falling through to the generic `else` branch ("MPEG"). A blank/empty [mimeType]
 * normalizes to `null` and falls back to the raw (still-blank) string, the documented
 * empty-string `else`-branch fallback ([FidelityStamp.kt]).
 */
internal fun formatLabel(mimeType: String): String {
    val normalized = normalizeMime(mimeType) ?: mimeType
    return when (normalized) {
        "audio/flac" -> "FLAC"
        "audio/alac", "audio/x-alac" -> "ALAC"
        "audio/mpeg" -> "MP3"
        "audio/aac", "audio/mp4", "audio/mp4a-latm" -> "AAC"
        "audio/ogg", "audio/vorbis" -> "OGG"
        "audio/opus" -> "OPUS"
        "audio/wav", "audio/x-wav" -> "WAV"
        "audio/aiff", "audio/x-aiff" -> "AIFF"
        "audio/x-wavpack", "audio/wavpack" -> "WavPack"
        "audio/x-ape", "audio/ape" -> "APE"
        "audio/x-wsd", "audio/wsd" -> "WSD"
        // The album stamp and the Library Format filter rows both read these. Keyed on
        // [normalizeMime]'s form (lowercase, trimmed), as every arm here is.
        "audio/x-ms-wma" -> "WMA"
        // The Format filter's key for a stored `wmalossless` codec (`formatKeyOf`); no file
        // carries this MIME.
        "audio/x-ms-wma-lossless" -> "WMA Lossless"
        "audio/x-matroska" -> "MKA"
        // The raw-stream MIMEs and the Format keys `formatKeyOf` gives these codecs whatever
        // their container. `audio/x-mlp` is reached only through a stored `mlp` codec; no file
        // is stored with it as its MIME.
        "audio/ac3" -> "AC-3"
        "audio/eac3" -> "E-AC-3"
        "audio/vnd.dts" -> "DTS"
        // The Format key of a stored `dts_hd_ma` codec; no file carries this MIME. Android's
        // `audio/vnd.dts.hd` also names DTS-HD High Resolution.
        "audio/x-dts-hd-ma" -> "DTS-HD MA"
        "audio/vnd.dts.hd" -> "DTS-HD"
        "audio/true-hd" -> "TrueHD"
        "audio/x-mlp" -> "MLP"
        // The MIMEs FilesystemScanPolicy stores, and the bare forms the network library stores
        // for `.tak` and `.mpc`.
        "audio/x-tta", "audio/tta" -> "TTA"
        "audio/x-tak", "audio/tak" -> "TAK"
        "audio/x-musepack", "audio/musepack" -> "Musepack"
        // All 8 entries of SongEntity.DSD_MIME_TYPES — single DSD MIME doctrine
        // ingress→playback (Charter B3). Tracks with `application/dsf`, `audio/x-dsf`,
        // `application/dff`, `audio/x-dff` display as "DSD", not "DSF" / "X-DSF" / "X-DFF".
        "audio/x-dsd", "audio/dsd",
        "audio/dsf", "audio/x-dsf", "application/dsf",
        "audio/dff", "audio/x-dff", "application/dff" -> "DSD"
        else -> normalized.substringAfter('/').uppercase()
    }
}
