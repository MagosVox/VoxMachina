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

package com.voxmachinaaudio.player.data

import android.content.ContentResolver
import android.net.Uri
import com.voxmachinaaudio.player.audio.decode.FfmpegNativeBridge
import com.voxmachinaaudio.player.audio.decode.FlacNativeBridge
import com.voxmachinaaudio.player.audio.diagnostics.LosslessContainerOracle
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.data.db.SongEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Source fidelity + tag probe. Single demux pass per row: opens the source via
 * native FLAC bridge for FLAC class, FFmpeg bridge for everything else, returns
 * sample rate + bit depth + container envelope name + tags (title/artist/album/year).
 * One probe carries both fidelity and tag information so MediaAnnalist can avoid
 * re-demuxing.
 *
 * `containerFormat` is propagated
 * from the native bridge through [FidelityProbeResult] for persistence by MediaAnnalist
 * into `SongEntity.containerFormat`. Both bridges surface this field across
 * JNI — `FfmpegNativeSourceInfo.containerFormat` and
 * `FlacNativeSourceInfo.containerFormat`. The probe sanitizes at the boundary:
 *  - `probeFfmpeg`: strips C++ `"unknown"` sentinel + blank artifacts.
 *  - `probeFlac`: lowercases the live native value (FLAC wrapper emits `"FLAC"`
 *    uppercase; Oracle mapping table is lowercase).
 *
 * ## Honesty contract
 * - Returns null on PFD-open failure (transient or permission).
 * - Returns null when native open or getSourceInfo fails.
 * - Returns null when sampleRate <= 0 (corrupt header — honest failure).
 * - bitDepth = null when native reports 0. Not a lossy-format guarantee: when FFmpeg has no
 *   bits-per-raw-sample it reports `bytes_per_sample * 8` of the decoder's output format, so a
 *   float decoder (AAC, Vorbis, Opus, MP3) arrives as 32 and is kept. The library drops a lossy
 *   row's depth when it maps the row (`toSong`); the stored
 *   figure is left as the probe gave it.
 * - codecName = the FFmpeg decoder's name (`"aac"`, `"alac"`, `"wmalossless"`...), renamed to the
 *   codec table's name: `"dca"` by its profile through `ffmpegTableCodecName` (`"dts_hd_ma"` or
 *   `"dts"`), then the decoders [sanitizeFfmpegCodecName] maps;
 *   null for a name the codec table does not list, for the native FLAC path and for the
 *   wrapper's `"unknown"` sentinel.
 * - year = null when tag absent or unparseable.
 *
 * ## DSD short-circuit
 * The FFmpeg native bridge can open DSD, but only as a decimated PCM view, not the DSD
 * stream's own rate and depth. Short-circuit on DSD mime types and return null. The caller
 * (MediaAnnalist) routes DSD via dedicated DSF/DFF parsers.
 *
 * ## Threading
 * `probe` always runs on `Dispatchers.IO`. The native error state is
 * `thread_local` so concurrent probes on different
 * IO threads do not collide. No Kotlin-side mutex required.
 *
 * No `withTimeout` — network-mounted libraries are out of scope.
 *
 * @param contentResolver MUST be non-null in production. Null is permitted only for test subclasses that override [probe] entirely. A null resolver in production silently returns null for every non-DSD probe — no diagnostic surface.
 */
open class SourceFidelityProbe(private val contentResolver: ContentResolver?) {

    open suspend fun probe(uri: Uri?, mimeType: String?): FidelityProbeResult? = withContext(Dispatchers.IO) {
        // DSD short-circuit - FFmpeg would open it but report the decoder's PCM view, not the
        // DSD stream's truth; the dedicated DSF/DFF parsers own DSD truth.
        if (mimeType?.lowercase() in SongEntity.DSD_MIME_TYPES) {
            return@withContext null
        }

        val resolver = contentResolver ?: return@withContext null
        // Null URI means construction failed upstream (e.g., MediaAnnalist's
        // probeUriFor caught a JVM-stubbed Uri.fromFile in tests). No openable
        // source — return null. Production callers pass non-null URIs.
        val source = uri ?: return@withContext null

        try {
            resolver.openFileDescriptor(source, "r")?.use { pfd ->
                val fd = pfd.detachFd()
                val isFlac = when (mimeType?.lowercase()) {
                    "audio/flac", "audio/x-flac" -> true
                    else -> false
                }
                if (isFlac) {
                    probeFlac(fd)
                } else {
                    probeFfmpeg(fd)
                }
            }
        } catch (_: FileNotFoundException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun probeFlac(fd: Int): FidelityProbeResult? {
        val handle = FlacNativeBridge.openFromFd(fd)
        if (handle == 0L) return null
        return try {
            val info = FlacNativeBridge.getSourceInfo(handle) ?: return null
            if (info.sampleRate <= 0) return null
            // Duration: total_samples * 1000 / sample_rate (FLAC STREAMINFO is authoritative).
            val durationMs = if (info.totalSamples > 0L) {
                info.totalSamples * 1000L / info.sampleRate.toLong()
            } else 0L
            FidelityProbeResult(
                sampleRateHz = info.sampleRate,
                bitDepth = info.bitDepth.takeIf { it > 0 },
                durationMs = durationMs,
                title = info.title,
                artist = info.artist,
                album = info.album,
                year = info.year,
                // Sanitization extracted to
                // `sanitizeFlacContainerFormat` for direct unit-test coverage.
                containerFormat = sanitizeFlacContainerFormat(info.containerFormat),
            )
        } finally {
            FlacNativeBridge.close(handle)
        }
    }

    private fun probeFfmpeg(fd: Int): FidelityProbeResult? {
        val handle = FfmpegNativeBridge.openFromFd(fd)
        if (handle == 0L) return null
        return try {
            val info = FfmpegNativeBridge.getSourceInfo(handle) ?: return null
            if (info.sampleRate <= 0) return null
            // Duration: container reports microseconds; convert to ms. 0 = unknown.
            val durationMs = if (info.durationUs > 0L) info.durationUs / 1000L else 0L
            FidelityProbeResult(
                sampleRateHz = info.sampleRate,
                bitDepth = info.bitDepth.takeIf { it > 0 },
                durationMs = durationMs,
                title = info.title,
                artist = info.artist,
                album = info.album,
                year = info.year,
                // Sanitization extracted to
                // `sanitizeFfmpegContainerFormat` for direct unit-test coverage.
                containerFormat = sanitizeFfmpegContainerFormat(info.containerFormat),
                // The decoder's name; a name the codec table does not know maps to null.
                // Named with its profile first, so DTS-HD Master
                // Audio is stored `dts_hd_ma` and every other DTS `dts`.
                codecName = sanitizeFfmpegCodecName(
                    com.voxmachinaaudio.player.common.ffmpegTableCodecName(info.codecName, info.profile),
                ),
            )
        } finally {
            FfmpegNativeBridge.close(handle)
        }
    }

    /**
     * The sample count of the TrueHD, MLP or DTS stream at [uri], read without decoding on a file
     * descriptor of its own ([probe] hands its descriptor to the native open, which closes it).
     * Null when the source cannot be opened, is none of the three, or the walk fails: never a
     * partial figure. Its one caller is
     * `MediaAnnalist.extractViaFfmpegUri`, which gates it on the codec and the stated length.
     */
    open suspend fun countRawStreamSamples(uri: Uri): Long? = withContext(Dispatchers.IO) {
        val resolver = contentResolver ?: return@withContext null
        try {
            resolver.openFileDescriptor(uri, "r")?.use { pfd ->
                FfmpegNativeBridge.countRawStreamSamples(pfd.detachFd())
            }
        } catch (_: FileNotFoundException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    companion object {
        /**
         * Sanitize the FFmpeg `iformat->name` value at the probe boundary.
         *
         * Strips:
         *  - The C++ wrapper's `"unknown"` sentinel (emitted by
         *    `ffmpeg_decoder_wrapper.cpp:2162-2163` when `iformat->name` is null).
         *  - Blank/empty strings.
         *
         * Returns the raw value verbatim otherwise — FFmpeg emits canonical lowercase
         * names by convention (`"flac"`, `"ogg"`, `"mov,mp4,m4a"`, `"mp3"`, `"wv"`, etc.),
         * and the Oracle table at [LosslessContainerOracle.envelopeFromContainerFormat]
         * matches case-insensitively via `normalize()`.
         *
         * Extracted for direct unit-test coverage (`FidelityProbeResultPropagationTest`).
         */
        internal fun sanitizeFfmpegContainerFormat(raw: String): String? =
            raw.takeIf { it.isNotBlank() && it != "unknown" }

        /**
         * Sanitize the FFmpeg decoder name (`codec->name`) at the probe boundary: a name the
         * codec table ([LosslessContainerOracle.classifyCodec]) does not know
         * maps to null, so the row classifies by its MIME instead of turning
         * UNKNOWN. That covers the C++ wrapper's literal `"unknown"` (written when the decoder
         * has no name, in both stream-info populations of `ffmpeg_decoder_wrapper.cpp`) and a
         * blank value, neither of which the table lists. A decoder named in
         * [ffmpegDecoderToTableName] is first renamed to the table's name; any other known
         * name is kept verbatim.
         * Not shared with [sanitizeFfmpegContainerFormat]: that one keeps any non-blank,
         * non-`"unknown"` value, which no table bounds.
         */
        internal fun sanitizeFfmpegCodecName(raw: String): String? =
            (ffmpegDecoderToTableName[raw] ?: raw)
                .takeIf { LosslessContainerOracle.classifyCodec(it) != CodecClass.UNKNOWN }

        /**
         * The FFmpeg n7.1 decoders whose `codec->name` (the decoder's `.p.name`) differs from
         * the name the codec table ([LosslessContainerOracle.classifyCodec]) lists for their
         * codec, mapped to the table's name. Decoder names as declared in FFmpeg n7.1
         * `libavcodec/`: `atrac3plusdec.c` (atrac3plus, atrac3plusal),
         * `amrnbdec.c` (amrnb), `amrwbdec.c` (amrwb), `g726.c` (g726, g726le; both G.726),
         * `mpc7.c` (mpc7), `mpc8.c` (mpc8). Without this rename these names would sanitize to
         * null and the row would classify by its MIME. Applied here, so the library's stored
         * codec carries the table's name; the table itself is not changed. Of these renames, only `mpc7`
         * and `mpc8` also reach playback, through
         * [com.voxmachinaaudio.player.common.ffmpegTableCodecName]; the others are applied here only.
         */
        private val ffmpegDecoderToTableName = mapOf(
            "atrac3plus" to "atrac3p",
            "atrac3plusal" to "atrac3pal",
            "amrnb" to "amr_nb",
            "amrwb" to "amr_wb",
            "g726" to "adpcm_g726",
            "g726le" to "adpcm_g726",
            "mpc7" to "musepack7",
            "mpc8" to "musepack8",
        )

        /**
         * Sanitize the FLAC native bridge's `containerFormat` value at the probe boundary.
         *
         * FLAC native wrapper emits `"FLAC"` uppercase by hardcode (see
         * `flac_decoder_wrapper.cpp:704`). The Oracle mapping table is lowercase, so
         * we normalize case at the boundary. Blank fallback (defense-in-depth — the
         * native side never emits blank for a successfully-opened FLAC, but a future
         * regression must not silently propagate `""` to the persisted column).
         *
         * Extracted for direct unit-test coverage (`FidelityProbeResultPropagationTest`).
         */
        internal fun sanitizeFlacContainerFormat(raw: String): String? =
            raw.lowercase().takeIf { it.isNotBlank() }
    }
}

/**
 * Result of a [SourceFidelityProbe.probe] call.
 *
 * @property sampleRateHz strictly > 0 (probe returns null otherwise).
 * @property bitDepth the native depth, null when native reports 0. FFmpeg's fallback
 *   (`bytes_per_sample * 8`) can give a lossy file a depth (32 for float decoders); the
 *   library drops it when it maps a lossy row.
 * @property durationMs container/streaminfo-reported duration in milliseconds; 0 = unknown.
 * @property title empty string = tag absent.
 * @property artist empty string = tag absent.
 * @property album empty string = tag absent.
 * @property year null = absent or unparseable.
 * @property containerFormat sanitized container-envelope name as reported by the
 *   demuxer (FFmpeg `iformat->name` for FFmpeg path; lowercased `"flac"` for
 *   native FLAC path). Null when the native value was blank, the C++ `"unknown"`
 *   sentinel, or absent entirely.
 *   **Append-only field** — future additions append after, no positional
 *   reorder.
 */
data class FidelityProbeResult(
    val sampleRateHz: Int,
    val bitDepth: Int?,
    val durationMs: Long = 0L,
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val year: Int? = null,
    val containerFormat: String? = null,
    /**
     * The FFmpeg decoder's name (`codec->name`) on the FFmpeg path, sanitized by
     * [SourceFidelityProbe.sanitizeFfmpegCodecName] (which renames the decoders it maps to the
     * codec table's name); null on the native FLAC path, for a name the codec table does not
     * list, for the wrapper's `"unknown"` sentinel, or blank. Append-only.
     */
    val codecName: String? = null,
)
