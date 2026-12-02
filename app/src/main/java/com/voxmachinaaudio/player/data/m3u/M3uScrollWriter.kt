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

import com.voxmachinaaudio.player.data.PlaylistRepository.Playlist
import com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry
import com.voxmachinaaudio.player.data.db.LoudnessAnchorScanRow
import com.voxmachinaaudio.player.data.scan.joinPath

/**
 * Pure Kotlin playlist writer — the export text. No Android
 * dependencies — JVM-testable.
 *
 * **Format.** Extended M3U, UTF-8 (the caller encodes), `\n` line endings, no BOM:
 * ```
 * #EXTM3U
 * #PLAYLIST:<name>
 * Track record (a song nameable by path):
 *   #EXTINF:<seconds>,<artist> - <title>
 *   <absolute path>
 * Unavailable record:
 *   #EXTINF:-1,<display text>
 *   #VOX-TITLE:<title>        (whenever the field is non-null — blank included)
 *   #VOX-ARTIST:<artist>      (whenever the field is non-null — blank included)
 *   #VOX-UNAVAILABLE:<identity>
 * ```
 * One record per stored entry, in stored order. Songs are read through the **existing**
 * [LoudnessAnchorScanRow] projection (`SongDao.loudnessAnchorScanRows`) — the same
 * `(canonicalLocation, fileName)` pair the `songs` unique index treats as a file's path
 * identity, spelled by [joinPath].
 *
 * **Which songs carry a path.** Only a song [isNameable] by path gets a path line;
 * every other entry becomes an unavailable record, counted by [UnavailableKind]. The
 * `#VOX-UNAVAILABLE:` identity is percent-encoded ([M3uIdentityCodec]) so it survives the
 * parser's `trim()` and backslash rewrite exactly.
 *
 * **Text discipline.** Every written display field passes through [M3uFraming.frame]
 * and nothing else — no trimming, no case or accent folding.
 *
 * The listener-facing wording of each [UnavailableKind] is not this layer's (it is
 * `TransferSummaryTexts`'); this layer only counts truthfully.
 */
object M3uScrollWriter {

    /** Why an entry was written as an unavailable record. */
    enum class UnavailableKind {
        /** The song is present and plays here but cannot be named as a path; its encoded identity returns it on this device. */
        THIS_DEVICE_ONLY,

        /** The song is present and plays here but has a blank `fileName`; the file carries only its title and artist. */
        NOT_CARRIED,

        /** The song has left the library. */
        REMOVED,

        /** The entry was already a Ghost. */
        MISSING,
    }

    /** Records written, by kind. [tracks] counts path lines; the rest count unavailable records. */
    data class Counts(
        val tracks: Int,
        val thisDeviceOnly: Int,
        val notCarried: Int,
        val removed: Int,
        val missing: Int,
    ) {
        /** Every unavailable record, whatever its kind. */
        val unavailable: Int get() = thisDeviceOnly + notCarried + removed + missing
    }

    /** The finished file text and what went into it. */
    data class Scroll(val text: String, val counts: Counts)

    private const val HOME_ROOT = "/storage/home"

    /**
     * Writes [playlist] as the scroll text, resolving each [PlaylistEntry.Resolved] through
     * [rowsBySongId]. A songId absent from the map is a song that left the library and is
     * counted [UnavailableKind.REMOVED], never dropped.
     */
    fun write(playlist: Playlist, rowsBySongId: Map<Long, LoudnessAnchorScanRow>): Scroll {
        var tracks = 0
        var thisDeviceOnly = 0
        var notCarried = 0
        var removed = 0
        var missing = 0
        val text = StringBuilder()
        text.append("#EXTM3U\n")
        text.append("#PLAYLIST:").append(M3uFraming.frame(playlist.name)).append('\n')
        for (entry in playlist.entries) {
            when (entry) {
                is PlaylistEntry.Ghost -> {
                    missing++
                    appendUnavailable(text, entry.originalPath, entry.displayTitle, entry.displayArtist)
                }
                is PlaylistEntry.Resolved -> {
                    val row = rowsBySongId[entry.songId]
                    when {
                        row == null -> {
                            removed++
                            appendUnavailable(text, identity = "", title = null, artist = null)
                        }
                        isNameable(row) -> {
                            tracks++
                            val seconds = (row.durationMs / 1000).toInt()
                            text.append("#EXTINF:").append(seconds).append(',')
                                .append(trackDisplayText(row.artist, row.title)).append('\n')
                            text.append(joinPath(row.canonicalLocation, row.fileName)).append('\n')
                        }
                        row.fileName.isBlank() -> {
                            notCarried++
                            appendUnavailable(text, identity = "", title = row.title, artist = row.artist)
                        }
                        else -> {
                            thisDeviceOnly++
                            appendUnavailable(
                                text,
                                identity = joinPath(row.canonicalLocation, row.fileName),
                                title = row.title,
                                artist = row.artist,
                            )
                        }
                    }
                }
            }
        }
        return Scroll(text.toString(), Counts(tracks, thisDeviceOnly, notCarried, removed, missing))
    }

    /**
     * Whether [path] is rooted at `/` and is not under the false `home:` mapping `/storage/home`
     * (the synthesizer maps that root to a path that does not exist; the bare `/storage/home`
     * directory itself is the same mapping, so it is refused too). The one definition of "a real
     * rooted path" — [isNameable] asks it of a directory, and
     * [M3uScrollResolver.isPathShaped] asks it of a Ghost's identity before the UI displays it.
     */
    internal fun isRealRootedPath(path: String): Boolean =
        path.startsWith("/") && path != HOME_ROOT && !path.startsWith("$HOME_ROOT/")

    /**
     * A present song is nameable by path only when every one of these holds:
     *  - `canonicalLocation` starts with `/`, and is not under the false `home:` mapping
     *    `/storage/home` (the synthesizer maps that root to a path that does not exist; the
     *    bare `/storage/home` directory itself is the same mapping, so it is refused too);
     *  - `fileName` is non-blank;
     *  - neither column holds a framing-class character or `\`;
     *  - `fileName` has no leading or trailing whitespace by [Char.isWhitespace] — the
     *    parser's own `trim()` predicate, so NBSP is included.
     */
    fun isNameable(row: LoudnessAnchorScanRow): Boolean {
        val dir = row.canonicalLocation
        val name = row.fileName
        if (!isRealRootedPath(dir)) return false
        if (name.isBlank()) return false
        if (M3uFraming.containsFramingChar(dir) || M3uFraming.containsFramingChar(name)) return false
        if (dir.contains('\\') || name.contains('\\')) return false
        if (name.first().isWhitespace() || name.last().isWhitespace()) return false
        return true
    }

    /** `<artist> - <title>` when the artist is non-blank, otherwise just `<title>`; framed. */
    private fun trackDisplayText(artist: String, title: String): String =
        if (artist.isNotBlank()) {
            M3uFraming.frame(artist) + " - " + M3uFraming.frame(title)
        } else {
            M3uFraming.frame(title)
        }

    /**
     * One unavailable record. [title] / [artist] are written as `#VOX-*` fields whenever they
     * are non-null — a blank or all-whitespace value too, so the field returns exactly as
     * stored (raw, changed only by framing; the parser reads these values untrimmed). The
     * display line is only for other players: `<artist> - <title>` when both are non-blank,
     * otherwise the title, otherwise the identity's last path segment, otherwise empty.
     */
    private fun appendUnavailable(
        out: StringBuilder,
        identity: String,
        title: String?,
        artist: String?,
    ) {
        val knownTitle = title?.takeIf { it.isNotBlank() }
        val knownArtist = artist?.takeIf { it.isNotBlank() }
        val display = when {
            knownTitle != null && knownArtist != null ->
                M3uFraming.frame(knownArtist) + " - " + M3uFraming.frame(knownTitle)
            knownTitle != null -> M3uFraming.frame(knownTitle)
            identity.isNotBlank() -> M3uFraming.frame(identity.substringAfterLast('/'))
            else -> ""
        }
        out.append("#EXTINF:-1,").append(display).append('\n')
        if (title != null) out.append("#VOX-TITLE:").append(M3uFraming.frame(title)).append('\n')
        if (artist != null) out.append("#VOX-ARTIST:").append(M3uFraming.frame(artist)).append('\n')
        out.append("#VOX-UNAVAILABLE:").append(M3uIdentityCodec.encode(identity)).append('\n')
    }
}
