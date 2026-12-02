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

package com.voxmachinaaudio.player.data.m3u

/**
 * Pure Kotlin M3U/M3U8 parser. No Android dependencies — JVM-testable.
 *
 * Handles:
 * - `#EXTM3U` header (skipped)
 * - `#EXTINF:duration,Artist - Title` metadata
 * - `#PLAYLIST:<name>` — the playlist's own name ([ParseResult.playlistName]), TRIMMED: the
 *   Engine's playlist names never carry edge whitespace (the creation UI trims them), so a
 *   foreign `#PLAYLIST: My List` imports as "My List"; a blank name counts as absent
 * - The values of `#VOX-TITLE:` and `#VOX-ARTIST:` are RAW (text fields are changed only
 *   by framing): everything after the prefix on that line, never trimmed, so edge whitespace
 *   the exporter wrote comes back exactly. The directive itself is still recognized past
 *   leading whitespace, as before; `#EXTINF` and path lines are trimmed as ever
 * - Absolute and relative file paths
 * - Windows backslash normalization (path lines only)
 * - UTF-8 BOM
 * - Blank lines and whitespace
 * - Dangling EXTINF without following path (dropped)
 * - The Engine's own unavailable record, in file order ([ParseResult.entries]):
 *   `#EXTINF` (display only, never read back for an unavailable record), optional
 *   `#VOX-TITLE:` / `#VOX-ARTIST:`, then `#VOX-UNAVAILABLE:<identity>`. The identity is
 *   percent-encoded ([M3uIdentityCodec]) and decoded here; an empty value is an empty
 *   identity, not a skipped line. `#VOX-TITLE` / `#VOX-ARTIST` bind only to the next
 *   `#VOX-UNAVAILABLE`, which closes the record and clears any pending `#EXTINF`; a track
 *   path line clears pending `#VOX-*` fields, so they never leak into a track
 * - The legacy `# UNAVAILABLE: <path> (<label>)` line (written by an earlier
 *   exporter), read back as an unavailable entry. The path ends at the last match of
 *   `\.[A-Za-z0-9]{1,5} \(` so a name such as "Song (Live)" survives; the remainder, minus
 *   its closing `)`, is the title. With no such match the whole text is the path — a declared
 *   best-effort parse. The legacy form is never encoded. It does NOT close a record: as the
 *   comment it once was, it leaves a pending `#EXTINF` (and any pending `#VOX-*`)
 *   untouched, so a preceding `#EXTINF` still reaches the next track path line
 * - Every other `#` line (comments, directives) is skipped
 *
 * [ParseResult.tracks] stays the track projection of [ParseResult.entries].
 */
object M3uParser {

    data class M3uTrack(
        val path: String,
        val title: String?,
        val artist: String?,
        val durationSeconds: Int?,
    )

    /**
     * One record of the file, in file order: a path line ([Track]) or one of the Engine's own
     * unavailable records ([Unavailable]).
     */
    sealed interface M3uEntry {
        /** A track path line with its `#EXTINF` metadata as parsed. */
        data class Track(val track: M3uTrack) : M3uEntry

        /**
         * An unavailable record. [identity] is the decoded `#VOX-UNAVAILABLE:` value (or the
         * legacy line's path); it is empty when the exporter could not name the track.
         * [title] / [artist] are exactly the record's `#VOX-*` fields (the legacy label for
         * [title]); `#EXTINF` is never read for an unavailable record.
         */
        data class Unavailable(
            val identity: String,
            val title: String?,
            val artist: String?,
        ) : M3uEntry
    }

    /**
     * [tracks] is the [M3uEntry.Track] projection of [entries]; [entries] keeps every record
     * in file order; [playlistName] is the first non-blank `#PLAYLIST:` value, if any.
     * Both fields default, so `ParseResult(tracks)` still
     * means what it did.
     */
    data class ParseResult(
        val tracks: List<M3uTrack>,
        val entries: List<M3uEntry> = tracks.map { M3uEntry.Track(it) },
        val playlistName: String? = null,
    )

    private const val PLAYLIST_PREFIX = "#PLAYLIST:"
    private const val VOX_TITLE_PREFIX = "#VOX-TITLE:"
    private const val VOX_ARTIST_PREFIX = "#VOX-ARTIST:"
    private const val VOX_UNAVAILABLE_PREFIX = "#VOX-UNAVAILABLE:"
    private const val LEGACY_UNAVAILABLE_PREFIX = "# UNAVAILABLE:"

    /** The legacy line's path ends at its last `.ext (` — the label opener the old writer emitted. */
    private val LEGACY_LABEL_OPENER = Regex("""\.[A-Za-z0-9]{1,5} \(""")

    /**
     * Parse M3U/M3U8 text content into structured entries.
     * Returns null only when there is no entry and no non-blank `#PLAYLIST:` — header-only
     * input stays null, while an exported empty playlist (`#EXTM3U` + `#PLAYLIST:<name>`)
     * parses to a [ParseResult] with no entries and its name.
     */
    fun parse(text: String): ParseResult? {
        // Raw lines (nothing trimmed): the trimmed form recognizes a line, the raw form is where a
        // text directive's value is read from. `lines()` already splits on CR, LF and CRLF, so the
        // `removeSuffix("\r")` is defensive: removing it changes no output (an equivalent mutant).
        val rawLines = text
            .removePrefix("\uFEFF")
            .lines()
            .map { it.removeSuffix("\r") }

        val entries = mutableListOf<M3uEntry>()
        var playlistName: String? = null
        var pendingDuration: Int? = null
        var pendingTitle: String? = null
        var pendingArtist: String? = null
        var pendingVoxTitle: String? = null
        var pendingVoxArtist: String? = null

        // A record is closed: nothing pending carries past it. The one place the "a stray
        // #VOX-* never leaks past the next record" rule lives — `#VOX-UNAVAILABLE` and a track
        // path line close a record through here. The legacy line does not (see the KDoc).
        fun closeRecord() {
            pendingDuration = null
            pendingTitle = null
            pendingArtist = null
            pendingVoxTitle = null
            pendingVoxArtist = null
        }

        for (rawLine in rawLines) {
            val line = rawLine.trim()
            when {
                line.isEmpty() -> continue
                line.equals("#EXTM3U", ignoreCase = true) -> continue
                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    // Parse: #EXTINF:duration,Artist - Title
                    // Case-insensitive prefix strip — find the colon after #EXTINF
                    val afterPrefix = line.substring(8)  // "#EXTINF:" is always 8 chars
                    val commaIndex = afterPrefix.indexOf(',')
                    if (commaIndex >= 0) {
                        pendingDuration = afterPrefix.substring(0, commaIndex).trim().toIntOrNull()
                        val metadata = afterPrefix.substring(commaIndex + 1).trim()
                        val dashIndex = metadata.indexOf(" - ")
                        if (dashIndex >= 0) {
                            pendingArtist = metadata.substring(0, dashIndex).trim().ifEmpty { null }
                            pendingTitle = metadata.substring(dashIndex + 3).trim().ifEmpty { null }
                        } else {
                            pendingTitle = metadata.ifEmpty { null }
                            pendingArtist = null
                        }
                    } else {
                        pendingDuration = afterPrefix.trim().toIntOrNull()
                        pendingTitle = null
                        pendingArtist = null
                    }
                }
                line.startsWith(PLAYLIST_PREFIX, ignoreCase = true) -> {
                    val name = rawValue(rawLine, PLAYLIST_PREFIX).trim()
                    if (playlistName == null && name.isNotBlank()) playlistName = name
                }
                line.startsWith(VOX_TITLE_PREFIX, ignoreCase = true) ->
                    pendingVoxTitle = rawValue(rawLine, VOX_TITLE_PREFIX)
                line.startsWith(VOX_ARTIST_PREFIX, ignoreCase = true) ->
                    pendingVoxArtist = rawValue(rawLine, VOX_ARTIST_PREFIX)
                line.startsWith(VOX_UNAVAILABLE_PREFIX, ignoreCase = true) -> {
                    entries.add(
                        M3uEntry.Unavailable(
                            identity = M3uIdentityCodec.decode(line.substring(VOX_UNAVAILABLE_PREFIX.length)),
                            title = pendingVoxTitle,
                            artist = pendingVoxArtist,
                        ),
                    )
                    closeRecord()
                }
                line.startsWith(LEGACY_UNAVAILABLE_PREFIX, ignoreCase = true) -> {
                    entries.add(parseLegacyUnavailable(line.substring(LEGACY_UNAVAILABLE_PREFIX.length).trim()))
                }
                line.startsWith("#") -> continue
                else -> {
                    val normalizedPath = line.replace('\\', '/')
                    entries.add(
                        M3uEntry.Track(
                            M3uTrack(
                                path = normalizedPath,
                                title = pendingTitle,
                                artist = pendingArtist,
                                durationSeconds = pendingDuration,
                            ),
                        ),
                    )
                    closeRecord()
                }
            }
        }

        if (entries.isEmpty() && playlistName == null) return null
        return ParseResult(
            tracks = entries.filterIsInstance<M3uEntry.Track>().map { it.track },
            entries = entries,
            playlistName = playlistName,
        )
    }

    /**
     * The value of the text directive on [rawLine]: everything after [prefix], with nothing
     * trimmed (a caller that wants it trimmed does so itself). The directive was recognized on the trimmed line, so [prefix] starts after the
     * raw line's leading whitespace; that whitespace is skipped, the value's own is kept.
     */
    private fun rawValue(rawLine: String, prefix: String): String {
        val leading = rawLine.length - rawLine.trimStart().length
        return rawLine.substring(leading + prefix.length)
    }

    /**
     * Best-effort read of `<path> (<label>)` (the text after `# UNAVAILABLE:`, trimmed). The
     * path ends at the last [LEGACY_LABEL_OPENER] match; the remainder minus its closing `)` is
     * the title. No match: the whole text is the path and there is no title.
     */
    private fun parseLegacyUnavailable(text: String): M3uEntry.Unavailable {
        val opener = LEGACY_LABEL_OPENER.findAll(text).lastOrNull()
            ?: return M3uEntry.Unavailable(identity = text, title = null, artist = null)
        // The match is ".ext (" — the path keeps ".ext"; the label starts after the "(".
        val path = text.substring(0, opener.range.last - 1)
        val label = text.substring(opener.range.last + 1).removeSuffix(")").trim()
        return M3uEntry.Unavailable(identity = path, title = label.ifEmpty { null }, artist = null)
    }

    /**
     * Extract a display-friendly filename from a path.
     * Strips directory and extension.
     * "/storage/Music/Artist/01 - Track.flac" → "01 - Track"
     */
    fun extractFilename(path: String): String {
        val name = path.substringAfterLast('/').substringAfterLast('\\')
        val dotIndex = name.lastIndexOf('.')
        return if (dotIndex > 0) name.substring(0, dotIndex) else name
    }
}
