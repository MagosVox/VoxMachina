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

package com.voxmachinaaudio.player.audio.metadata

import com.voxmachinaaudio.player.common.asValidYear
import com.voxmachinaaudio.player.data.PlaceholderSentinels
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/**
 * Parsed CUE sheet — a flat structural model of the FILE/TRACK/INDEX hierarchy
 * plus album-level REM hints (GENRE / DATE / DISCID).
 *
 * The CUE format is sidecar metadata used by SACD-rip / EAC / dBpoweramp / XLD
 * conventions to describe per-track titles, performers, and index points within
 * a single audio file or across a folder of per-track files.
 */
data class CueSheet(
    val albumTitle: String?,
    val albumArtist: String?,
    val albumYear: Int?,
    val genre: String?,
    val discId: String?,
    val files: List<CueFile>,
) {
    /**
     * Locate the [CueTrackEnrichment] for the audio file with the given bare
     * [displayName]. Match is case-insensitive on bare basename; the FILE
     * directive's `filename` has already been path-stripped at parse time.
     *
     * For the Folder Witnesses shape (N FILEs × 1 track), this returns the
     * matched file's only track. For the Concordat shape (1 FILE × N tracks),
     * this returns the FIRST track of the matched file — multi-track-per-FILE
     * decomposition is Concordat's territory, not Folder Witnesses'.
     *
     * Returns null if no FILE matches or the matched FILE has no AUDIO tracks.
     */
    fun findTrackForFile(displayName: String): CueTrackEnrichment? {
        val target = displayName.lowercase()
        val file = files.firstOrNull { it.filename.lowercase() == target } ?: return null
        val track = file.tracks.firstOrNull() ?: return null
        // Single shared construction
        // site for both identity legs the CUE inflow emits — guard BOTH here so an
        // unguarded placeholder (e.g. a "PERFORMER \"Unknown Artist\"" CUE line) never
        // reaches the album-identity key. `guardedAlbumArtist` is resolved once;
        // `trackArtist`'s fallback leg is wrapped as a whole (performer-or-albumArtist)
        // rather than guarding only the albumArtist fallback half, so a placeholder
        // arriving via PERFORMER itself is caught too, not just the album-level fallback.
        val guardedAlbumArtist = PlaceholderSentinels.albumArtistOrNull(albumArtist)
        val guardedTrackArtist = PlaceholderSentinels.albumArtistOrNull(track.performer ?: albumArtist)
        return CueTrackEnrichment(
            trackTitle = track.title,
            trackArtist = guardedTrackArtist,
            albumTitle = albumTitle,
            albumArtist = guardedAlbumArtist,
            year = albumYear,
            trackNumber = track.trackNumber,
            genre = genre,
        )
    }
}

/** One FILE directive's worth of tracks. */
data class CueFile(
    val filename: String,
    val fileType: String,
    val tracks: List<CueTrack>,
)

/** One AUDIO TRACK directive. Non-AUDIO tracks (MODE1/2048 etc.) are dropped at parse. */
data class CueTrack(
    val trackNumber: Int,
    val title: String?,
    val performer: String?,
    /** INDEX 01 position in CD frames (75 frames/sec). 0L if INDEX 01 absent. */
    val indexStartFrames: Long,
)

/** Flattened track-level overlay for a single audio file's enrichment slot. */
data class CueTrackEnrichment(
    val trackTitle: String?,
    val trackArtist: String?,
    val albumTitle: String?,
    val albumArtist: String?,
    val year: Int?,
    val trackNumber: Int,
    val genre: String?,
)

/**
 * Pure-JVM CUE sheet parser.
 *
 * Callers pass a [ByteArray] of the sidecar `.cue` file. This object does no I/O.
 * Returns null on any truncated, corrupt, or undecodable input — never throws.
 *
 * Charset detection precedence:
 *   BOM (UTF-8 / UTF-16 LE / UTF-16 BE) → heuristic UTF-8 validation → Windows-1252.
 *
 * Grammar (subset; sufficient for EAC / dBpoweramp / XLD / SACD-rip CUEs):
 *   FILE "name" type            — bare basename extracted
 *     TRACK nn AUDIO            — non-AUDIO tracks parsed but dropped
 *       TITLE "..."             — track title; quotes optional
 *       PERFORMER "..."         — track performer
 *       INDEX 00 mm:ss:ff       — pre-gap (parsed but not surfaced)
 *       INDEX 01 mm:ss:ff       — canonical track start
 *   REM GENRE / DATE / DISCID / COMMENT — album-level hints
 *   TITLE / PERFORMER at top    — album-level title / artist
 */
object CueSheetParser {

    internal val WINDOWS_1252: Charset = Charset.forName("windows-1252")

    /**
     * Parse a CUE sheet from raw bytes. Returns null on empty, malformed,
     * undecodable, or otherwise unrecognizable input. Never throws.
     */
    fun parse(bytes: ByteArray): CueSheet? = try {
        parseInternal(bytes)
    } catch (_: Throwable) {
        null
    }

    private fun parseInternal(bytes: ByteArray): CueSheet? {
        if (bytes.isEmpty()) return null

        val text = decodeWithCharsetDetection(bytes) ?: return null
        if (text.isBlank()) return null

        var albumTitle: String? = null
        var albumArtist: String? = null
        var albumYear: Int? = null
        var genre: String? = null
        var discId: String? = null

        val files = mutableListOf<CueFile>()

        var curFilename: String? = null
        var curFileType: String? = null
        val curTracks = mutableListOf<CueTrack>()

        var inTrack = false
        var trackIsAudio = false
        var trackNumber = 0
        var trackTitle: String? = null
        var trackPerformer: String? = null
        var trackIndex01Frames: Long = -1L

        fun flushTrack() {
            if (inTrack && trackIsAudio) {
                val frames = if (trackIndex01Frames >= 0) trackIndex01Frames else 0L
                curTracks += CueTrack(
                    trackNumber = trackNumber,
                    title = trackTitle,
                    performer = trackPerformer,
                    indexStartFrames = frames,
                )
            }
            inTrack = false
            trackIsAudio = false
            trackNumber = 0
            trackTitle = null
            trackPerformer = null
            trackIndex01Frames = -1L
        }

        fun flushFile() {
            flushTrack()
            val name = curFilename
            if (name != null) {
                files += CueFile(
                    filename = name,
                    fileType = curFileType ?: "",
                    tracks = curTracks.toList(),
                )
            }
            curFilename = null
            curFileType = null
            curTracks.clear()
        }

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            // Tokenize the leading command. Commands are case-insensitive ASCII keywords.
            val cmdEnd = line.indexOf(' ').let { if (it < 0) line.length else it }
            val cmd = line.substring(0, cmdEnd).uppercase()
            val rest = if (cmdEnd >= line.length) "" else line.substring(cmdEnd + 1).trim()

            when (cmd) {
                "FILE" -> {
                    flushFile()
                    val (rawName, type) = splitFileDirective(rest)
                    curFilename = normalizeFilename(rawName)
                    curFileType = type
                }
                "TRACK" -> {
                    flushTrack()
                    val parts = rest.split(Regex("\\s+"), limit = 2)
                    if (parts.size >= 1) {
                        val num = parts[0].toIntOrNull() ?: 0
                        val kind = if (parts.size >= 2) parts[1].uppercase() else ""
                        trackNumber = num
                        trackIsAudio = kind == "AUDIO"
                        inTrack = true
                    }
                }
                "INDEX" -> {
                    if (!inTrack || !trackIsAudio) continue
                    val parts = rest.split(Regex("\\s+"), limit = 2)
                    if (parts.size < 2) continue
                    val indexNum = parts[0].toIntOrNull() ?: continue
                    val frames = parseMsfFrames(parts[1]) ?: continue
                    if (indexNum == 1) trackIndex01Frames = frames
                    // INDEX 00 (pre-gap) intentionally not surfaced (I5).
                }
                "TITLE" -> {
                    val v = unquote(rest)
                    if (inTrack) trackTitle = v else albumTitle = v
                }
                "PERFORMER" -> {
                    val v = unquote(rest)
                    if (inTrack) trackPerformer = v else albumArtist = v
                }
                "REM" -> {
                    val subEnd = rest.indexOf(' ').let { if (it < 0) rest.length else it }
                    val sub = rest.substring(0, subEnd).uppercase()
                    val subRest = if (subEnd >= rest.length) "" else rest.substring(subEnd + 1).trim()
                    when (sub) {
                        "GENRE" -> genre = unquote(subRest)
                        "DATE" -> albumYear = subRest.take(4).toIntOrNull().asValidYear()
                        "DISCID" -> discId = unquote(subRest)
                        // COMMENT and unknown sub-keys are ignored by design.
                    }
                }
                // CATALOG, ISRC, FLAGS, CDTEXTFILE, POSTGAP, PREGAP — silently ignored.
            }
        }

        flushFile()

        if (files.isEmpty() && albumTitle == null && albumArtist == null) return null

        return CueSheet(
            albumTitle = albumTitle,
            albumArtist = albumArtist,
            albumYear = albumYear,
            genre = genre,
            discId = discId,
            files = files.toList(),
        )
    }


    /**
     * Decode CUE bytes through the same charset-detection precedence the parser uses:
     * BOM (UTF-8 / UTF-16 LE / UTF-16 BE) → heuristic UTF-8 validation → Windows-1252.
     *
     * Exposed `internal` so [com.voxmachinaaudio.player.data.FolderCueFinder]'s raw-passthrough
     * site uses the same decode as the parsed-sheet site, preventing charset divergence when
     * windows-1252 sidecars feed `WitnessOverlayMerger.Inputs.cueSheetRaw` for downstream
     * consumers (Concordat). Never returns `null`: empty input decodes to the empty string (it
     * is [parse] that refuses empty and blank input). This is the `.cue` chain — BOM → strict
     * UTF-8 → Windows-1252 — and the lyric sidecar's legacy-CJK sniff (`LegacyCjkSniff`) is NOT
     * part of it.
     */
    internal fun decodeBytes(bytes: ByteArray): String? = decodeWithCharsetDetection(bytes)

    private fun decodeWithCharsetDetection(bytes: ByteArray): String? =
        decodeUnicodeOrNull(bytes) ?: String(bytes, WINDOWS_1252)

    /**
     * The Unicode half of the chain: BOM (UTF-8 / UTF-16 LE / UTF-16 BE), then strict UTF-8;
     * `null` when the bytes are neither, so a caller chooses its own fallback. The `.cue` chain
     * ([decodeBytes], [parse]) takes Windows-1252 at once; the lyric sidecar (`SidecarLrcReader`)
     * first offers the bounded legacy-CJK sniff (`LegacyCjkSniff`).
     * That sniff is NOT given to the `.cue` chain.
     */
    internal fun decodeUnicodeOrNull(bytes: ByteArray): String? {
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
        }
        // Heuristic UTF-8: if every byte sequence decodes as valid UTF-8, accept.
        if (isValidUtf8(bytes)) {
            return String(bytes, StandardCharsets.UTF_8)
        }
        // Neither: the caller's fallback (Windows-1252 cannot fail — every byte maps to a character).
        return null
    }

    /** Strict UTF-8 validator — any structurally invalid sequence returns false. */
    private fun isValidUtf8(bytes: ByteArray): Boolean {
        var i = 0
        while (i < bytes.size) {
            val b = bytes[i].toInt() and 0xFF
            val needed = when {
                b and 0x80 == 0x00 -> 0       // 0xxxxxxx
                b and 0xE0 == 0xC0 -> 1       // 110xxxxx — 2-byte
                b and 0xF0 == 0xE0 -> 2       // 1110xxxx — 3-byte
                b and 0xF8 == 0xF0 -> 3       // 11110xxx — 4-byte
                else -> return false           // 10xxxxxx (stray cont) or 11111xxx (invalid)
            }
            if (needed == 1 && b < 0xC2) return false  // overlong 2-byte
            if (i + needed >= bytes.size) return false
            for (k in 1..needed) {
                val c = bytes[i + k].toInt() and 0xFF
                if (c and 0xC0 != 0x80) return false
            }
            i += needed + 1
        }
        return true
    }


    /**
     * Split a FILE directive body into (raw-name, type). Filename may be quoted
     * (containing spaces) or bare. Type follows the closing quote / first space.
     */
    private fun splitFileDirective(rest: String): Pair<String, String> {
        if (rest.isEmpty()) return "" to ""
        return if (rest.startsWith('"')) {
            val close = rest.indexOf('"', startIndex = 1)
            if (close < 0) rest.substring(1) to "" else {
                val name = rest.substring(1, close)
                val type = rest.substring(close + 1).trim()
                name to type
            }
        } else {
            val sp = rest.indexOf(' ')
            if (sp < 0) rest to "" else rest.substring(0, sp) to rest.substring(sp + 1).trim()
        }
    }

    /** Strip leading dir/ or dir\ components and surrounding whitespace (I4). */
    private fun normalizeFilename(raw: String): String {
        val trimmed = raw.trim()
        val lastSlash = maxOf(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'))
        return if (lastSlash >= 0) trimmed.substring(lastSlash + 1) else trimmed
    }

    /** Remove a matched pair of surrounding double-quotes, if present. */
    private fun unquote(s: String): String? {
        val t = s.trim()
        if (t.isEmpty()) return null
        val out = if (t.length >= 2 && t.startsWith('"') && t.endsWith('"')) {
            t.substring(1, t.length - 1)
        } else t
        return out.ifBlank { null }
    }

    /**
     * Parse a CD-MSF position `mm:ss:ff` into total frames. 75 frames/sec.
     * Returns null on malformed input.
     */
    private fun parseMsfFrames(token: String): Long? {
        val parts = token.split(':')
        if (parts.size != 3) return null
        val mm = parts[0].toLongOrNull() ?: return null
        val ss = parts[1].toLongOrNull() ?: return null
        val ff = parts[2].toLongOrNull() ?: return null
        if (mm < 0 || ss < 0 || ss >= 60 || ff < 0 || ff >= 75) return null
        return (mm * 60L + ss) * 75L + ff
    }
}
