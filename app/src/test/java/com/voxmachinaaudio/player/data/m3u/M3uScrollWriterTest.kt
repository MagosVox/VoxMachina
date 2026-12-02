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

import com.voxmachinaaudio.player.data.db.LoudnessAnchorScanRow
import com.voxmachinaaudio.player.data.m3u.M3uScrollWriter.Counts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [M3uScrollWriter] — the Rite of the Borne Scroll's export text (G1). Every expectation is the
 * hand-written file text, never a call back into the writer or the parser.
 * `memory/completed/campaign_rite_of_the_borne_scroll.md` §5.1–5.2, §7 G1 Tests "Writer".
 */
class M3uScrollWriterTest {

    private fun scroll(vararg lines: String) = lines.joinToString("\n", postfix = "\n")

    private fun write(
        name: String,
        entries: List<com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry>,
        vararg rows: LoudnessAnchorScanRow,
    ) = M3uScrollWriter.write(
        com.voxmachinaaudio.player.data.PlaylistRepository.Playlist("pl", name, entries),
        rows.associateBy { it.songId },
    )

    /**
     * TA1: Writes a one-entry playlist whose song is nameable (absolute `/storage/…` directory, plain
     *   file name) and compares the whole text with the hand-written file.
     * TA2: A track exported to a file is named by its real path, so another player — or this Engine
     *   on re-import — finds the very file the listener had in the list, with its duration and name
     *   shown on the line above.
     * TA3: Preserves I4 (a path line is written for a nameable song) and I1 (one record per entry);
     *   §5.1 file layout.
     */
    @Test
    fun `a nameable song is written as an EXTINF line over its absolute path`() {
        val out = write("Mix", listOf(resolvedEntry(1)), anchorRow(1, durationMs = 180_999L))
        assertEquals(
            scroll(
                "#EXTM3U",
                "#PLAYLIST:Mix",
                "#EXTINF:180,Artist - Title",
                "/storage/emulated/0/Music/a.flac",
            ),
            out.text,
        )
        assertEquals(Counts(tracks = 1, thisDeviceOnly = 0, notCarried = 0, removed = 0, missing = 0), out.counts)
    }

    /**
     * TA1: Writes a nameable song with an empty artist and a title that itself begins "01 - ".
     * TA2: A track with no known artist reads as just its title in another player's list; it is never
     *   shown as ", - Title" or " - 01 - Track".
     * TA3: Preserves §5.1 "Track display text" (a blank artist never writes `, - Title`) and I5 (the
     *   title is written raw).
     */
    @Test
    fun `no artist writes just the title, with a title that itself holds a dash`() {
        val out = write("Mix", listOf(resolvedEntry(1)), anchorRow(1, title = "01 - Track", artist = ""))
        assertEquals(
            scroll("#EXTM3U", "#PLAYLIST:Mix", "#EXTINF:180,01 - Track", "/storage/emulated/0/Music/a.flac"),
            out.text,
        )
    }

    /**
     * TA1: Writes a nameable song whose artist is whitespace only.
     * TA2: A track whose artist is blank in the library shows only its title in another player.
     * TA3: Preserves §5.1 "A blank artist never writes `, - Title`".
     */
    @Test
    fun `a whitespace-only artist is a blank artist`() {
        val out = write("Mix", listOf(resolvedEntry(1)), anchorRow(1, artist = "   "))
        assertEquals(
            scroll("#EXTM3U", "#PLAYLIST:Mix", "#EXTINF:180,Title", "/storage/emulated/0/Music/a.flac"),
            out.text,
        )
    }

    /**
     * TA1: Writes a playlist name and a title carrying CR, LF, DEL, a C1 control (U+0085) and U+2028.
     * TA2: A title or playlist name with a line break in its tag can never end its line early in the
     *   file, so the next track and the playlist name stay intact in every player.
     * TA3: Preserves I5 (display fields change only by framing) and §5.1 "Framing" — each framing
     *   character becomes one space, nothing is trimmed or folded.
     */
    @Test
    fun `framing characters in a title and a name each become one space`() {
        val out = write(
            "Mix\nTape",
            listOf(resolvedEntry(1)),
            anchorRow(1, title = "A\r\nB\u007F\u0085\u2028C", artist = "Ar"),
        )
        assertEquals(
            scroll(
                "#EXTM3U",
                "#PLAYLIST:Mix Tape",
                "#EXTINF:180,Ar - A  B   C",
                "/storage/emulated/0/Music/a.flac",
            ),
            out.text,
        )
    }

    /**
     * TA1: Writes an accented, mixed-case title and artist.
     * TA2: The listener's titles come back exactly as tagged — accents and capitals are never
     *   "normalized" in the exported file.
     * TA3: Preserves I5 and the `IdentityFold` contract (`IdentityFold.kt:57`): the fold keys
     *   grouping only and never reaches an exported string.
     */
    @Test
    fun `an accented mixed-case title is written unfolded`() {
        val out = write("Mix", listOf(resolvedEntry(1)), anchorRow(1, title = "Étude NO.2 Ça", artist = "bjÖrk"))
        assertTrue(out.text.contains("#EXTINF:180,bjÖrk - Étude NO.2 Ça\n"))
    }

    /**
     * TA1: Writes a song whose `fileName` holds a backslash.
     * TA2: A track whose file name has a backslash is never written as a path another player could
     *   misread as a different file; it travels as an opaque record that this device returns as the
     *   very same song.
     * TA3: Preserves I4 (no path line for a non-nameable song) and §5.2 `THIS_DEVICE_ONLY` with its
     *   percent-encoded identity (§5.1).
     */
    @Test
    fun `a backslash in the file name makes an encoded THIS_DEVICE_ONLY record`() {
        val out = write("Mix", listOf(resolvedEntry(1)), anchorRow(1, name = "a\\b.flac"))
        assertEquals(
            scroll(
                "#EXTM3U",
                "#PLAYLIST:Mix",
                "#EXTINF:-1,Artist - Title",
                "#VOX-TITLE:Title",
                "#VOX-ARTIST:Artist",
                "#VOX-UNAVAILABLE:/storage/emulated/0/Music/a%5Cb.flac",
            ),
            out.text,
        )
        assertEquals(1, out.counts.thisDeviceOnly)
        assertEquals(0, out.counts.tracks)
    }

    /**
     * TA1: Writes songs whose `fileName` has a trailing space, a leading NBSP, and a framing control.
     * TA2: A file whose name ends in a space — which a line-trimming reader would silently change —
     *   still returns as itself on this device.
     * TA3: Preserves I2 (identity is lossless) and §5.2 (edge whitespace by `Char.isWhitespace`,
     *   NBSP included, and framing characters make a song non-nameable).
     */
    @Test
    fun `edge whitespace, NBSP and a control in the file name are encoded, not pathed`() {
        val out = write(
            "Mix",
            listOf(resolvedEntry(1), resolvedEntry(2), resolvedEntry(3)),
            anchorRow(1, name = "a.flac "),
            anchorRow(2, name = "\u00A0b.flac"),
            anchorRow(3, name = "c\n.flac"),
        )
        val idLines = out.text.lines().filter { it.startsWith("#VOX-UNAVAILABLE:") }
        assertEquals(
            listOf(
                "#VOX-UNAVAILABLE:/storage/emulated/0/Music/a.flac%20",
                "#VOX-UNAVAILABLE:/storage/emulated/0/Music/%C2%A0b.flac",
                "#VOX-UNAVAILABLE:/storage/emulated/0/Music/c%0A.flac",
            ),
            idLines,
        )
        assertEquals(3, out.counts.thisDeviceOnly)
    }

    /**
     * TA1: Writes songs under `/storage/home/…`, bare `/storage/home`, and an opaque `saf:` directory.
     * TA2: A track from the "home" root, whose path does not exist on the device, is never exported
     *   as a path that points nowhere; it returns here as itself.
     * TA3: Preserves I4 and §5.2 (`canonicalLocation` starts with `/`, not under `/storage/home`);
     *   Law XXVI trace — the synthesizer's false `home:` mapping.
     */
    @Test
    fun `home root and opaque saf directories are not nameable`() {
        val out = write(
            "Mix",
            listOf(resolvedEntry(1), resolvedEntry(2), resolvedEntry(3)),
            anchorRow(1, dir = "/storage/home/Docs"),
            anchorRow(2, dir = "/storage/home"),
            anchorRow(3, dir = "saf:com.vendor.docs:root/Music", name = "c.flac"),
        )
        assertEquals(
            listOf(
                "#VOX-UNAVAILABLE:/storage/home/Docs/a.flac",
                "#VOX-UNAVAILABLE:/storage/home/a.flac",
                "#VOX-UNAVAILABLE:saf:com.vendor.docs:root/Music/c.flac",
            ),
            out.text.lines().filter { it.startsWith("#VOX-UNAVAILABLE:") },
        )
        assertEquals(3, out.counts.thisDeviceOnly)
        assertFalse(out.text.lines().any { it.startsWith("/") })
    }

    /**
     * TA1: Writes a Ghost titled " Lead" with an empty artist, a Ghost whose title is a lone control
     *   character and whose artist is spaces, and a blank-`fileName` song titled "Foo " with an empty
     *   artist, under a playlist name with a trailing space; compares the whole text.
     * TA2: A track's title and artist travel in the file exactly as stored — a trailing space, a
     *   leading space, an empty artist — so re-importing the file gives the same text back, not a
     *   quietly trimmed or dropped one (only a control character, which could break the file, becomes
     *   a space).
     * TA3: Preserves I5 (text fields are raw, changed only by framing: a non-null field is written,
     *   blank included) and I2 (a Ghost returns with the same display fields). The playlist name is
     *   also written as stored; it is the importer that trims it (§5.3 "Naming"), since an Engine name
     *   never carries edge spaces.
     */
    @Test
    fun `blank and edge-spaced fields are written as stored, framing aside`() {
        val out = write(
            "Edge ",
            listOf(ghostEntry("/g.flac", " Lead", ""), ghostEntry("/h.flac", "\u0001", "  "), resolvedEntry(4)),
            anchorRow(4, name = "", title = "Foo ", artist = ""),
        )
        assertEquals(
            scroll(
                "#EXTM3U",
                "#PLAYLIST:Edge ",
                "#EXTINF:-1, Lead",
                "#VOX-TITLE: Lead",
                "#VOX-ARTIST:",
                "#VOX-UNAVAILABLE:/g.flac",
                "#EXTINF:-1, ",
                "#VOX-TITLE: ",
                "#VOX-ARTIST:  ",
                "#VOX-UNAVAILABLE:/h.flac",
                "#EXTINF:-1,Foo ",
                "#VOX-TITLE:Foo ",
                "#VOX-ARTIST:",
                "#VOX-UNAVAILABLE:",
            ),
            out.text,
        )
    }

    /**
     * TA1: Writes a song with a blank `fileName`.
     * TA2: A track the library cannot name as a file is exported honestly as unavailable with only its
     *   title and artist; it is not labelled missing, since it plays on this device.
     * TA3: Preserves I1 and §5.2 `NOT_CARRIED` (empty identity, title and artist kept).
     */
    @Test
    fun `a blank file name is NOT_CARRIED with an empty identity`() {
        val out = write("Mix", listOf(resolvedEntry(1)), anchorRow(1, name = ""))
        assertEquals(
            scroll(
                "#EXTM3U",
                "#PLAYLIST:Mix",
                "#EXTINF:-1,Artist - Title",
                "#VOX-TITLE:Title",
                "#VOX-ARTIST:Artist",
                "#VOX-UNAVAILABLE:",
            ),
            out.text,
        )
        assertEquals(Counts(0, 0, 1, 0, 0), out.counts)
    }

    /**
     * TA1: Writes a Resolved entry whose song is absent from the row map.
     * TA2: A track deleted from the library still holds its place in the exported list, so positions
     *   after it do not shift (it is never silently dropped).
     * TA3: Preserves I1 and §3 D8 (a Resolved entry whose song left the library is counted, not
     *   dropped); §5.2 `REMOVED`.
     */
    @Test
    fun `a song that left the library is a REMOVED record in its place`() {
        val out = write("Mix", listOf(resolvedEntry(99)))
        assertEquals(scroll("#EXTM3U", "#PLAYLIST:Mix", "#EXTINF:-1,", "#VOX-UNAVAILABLE:"), out.text)
        assertEquals(Counts(0, 0, 0, 1, 0), out.counts)
    }

    /**
     * TA1: Writes Ghosts with title+artist, title only, artist only, neither, and a path with a space
     *   and a percent sign.
     * TA2: A missing track keeps what the listener can recognise it by — its name on the display line,
     *   its path in the identity — and nothing is invented for a field that was never known.
     * TA3: Preserves §5.1 display-line rule and I2 (a Ghost returns with the same path and fields); I5.
     */
    @Test
    fun `ghost records choose their display line by what is known`() {
        val out = write(
            "Mix",
            listOf(
                ghostEntry("/old/x.flac", "Zed", "Zeta"),
                ghostEntry("/old/y.flac", "Why", null),
                ghostEntry("/old/z.flac", null, "Ar"),
                ghostEntry("/old/n.flac"),
                ghostEntry("/old/a b%.flac", "T", null),
            ),
        )
        assertEquals(
            scroll(
                "#EXTM3U",
                "#PLAYLIST:Mix",
                "#EXTINF:-1,Zeta - Zed",
                "#VOX-TITLE:Zed",
                "#VOX-ARTIST:Zeta",
                "#VOX-UNAVAILABLE:/old/x.flac",
                "#EXTINF:-1,Why",
                "#VOX-TITLE:Why",
                "#VOX-UNAVAILABLE:/old/y.flac",
                "#EXTINF:-1,z.flac",
                "#VOX-ARTIST:Ar",
                "#VOX-UNAVAILABLE:/old/z.flac",
                "#EXTINF:-1,n.flac",
                "#VOX-UNAVAILABLE:/old/n.flac",
                "#EXTINF:-1,T",
                "#VOX-TITLE:T",
                "#VOX-UNAVAILABLE:/old/a%20b%25.flac",
            ),
            out.text,
        )
        assertEquals(Counts(0, 0, 0, 0, 5), out.counts)
    }

    /**
     * TA1: Writes the same Resolved id three times, with a Ghost between.
     * TA2: A track the listener added twice appears twice in the exported file, at its two positions.
     * TA3: Preserves I1 (exactly one record per stored entry, in stored order, duplicates included).
     */
    @Test
    fun `duplicates and mixed kinds keep one record each in stored order`() {
        val out = write(
            "Mix",
            listOf(resolvedEntry(1), ghostEntry("/g.flac"), resolvedEntry(99), resolvedEntry(1)),
            anchorRow(1),
        )
        assertEquals(
            scroll(
                "#EXTM3U",
                "#PLAYLIST:Mix",
                "#EXTINF:180,Artist - Title",
                "/storage/emulated/0/Music/a.flac",
                "#EXTINF:-1,g.flac",
                "#VOX-UNAVAILABLE:/g.flac",
                "#EXTINF:-1,",
                "#VOX-UNAVAILABLE:",
                "#EXTINF:180,Artist - Title",
                "/storage/emulated/0/Music/a.flac",
            ),
            out.text,
        )
        assertEquals(Counts(tracks = 2, thisDeviceOnly = 0, notCarried = 0, removed = 1, missing = 1), out.counts)
    }

    /**
     * TA1: Writes an empty playlist, and a playlist of only unavailable entries.
     * TA2: An empty playlist exports as a file that re-imports as an empty playlist of the same name;
     *   an all-missing playlist keeps every entry.
     * TA3: Preserves I1 and §5.3 "Empty files" (header + `#PLAYLIST:` only).
     */
    @Test
    fun `an empty playlist is a header and a name, an all-unavailable one keeps every record`() {
        val empty = write("Empty", emptyList())
        assertEquals(scroll("#EXTM3U", "#PLAYLIST:Empty"), empty.text)
        assertEquals(Counts(0, 0, 0, 0, 0), empty.counts)
        assertEquals(0, empty.counts.unavailable)

        val all = write("Gone", listOf(ghostEntry("/a.flac"), resolvedEntry(7), ghostEntry("/b.flac")))
        assertEquals(3, all.counts.unavailable)
        assertEquals(3, all.text.lines().count { it.startsWith("#VOX-UNAVAILABLE:") })
    }

    /**
     * TA1: Asks [M3uScrollWriter.isNameable] about rows with a non-`/` directory, a blank name, a
     *   backslash directory, an NBSP-trailing name, and an ordinary row.
     * TA2: Only a file this device can truly point to by path is exported as a path.
     * TA3: Preserves I4 and §5.2's full nameable predicate.
     */
    @Test
    fun `isNameable follows the five-part predicate`() {
        assertTrue(M3uScrollWriter.isNameable(anchorRow(1)))
        assertFalse(M3uScrollWriter.isNameable(anchorRow(1, dir = "primary:Music")))
        assertFalse(M3uScrollWriter.isNameable(anchorRow(1, name = "  ")))
        assertFalse(M3uScrollWriter.isNameable(anchorRow(1, dir = "/storage/x\\y")))
        assertFalse(M3uScrollWriter.isNameable(anchorRow(1, name = "a.flac\u00A0")))
        assertTrue(M3uScrollWriter.isNameable(anchorRow(1, dir = "/storage/homework")))
    }

    /**
     * TA1: Writes duration values at a sub-second and a rounded-down boundary.
     * TA2: The duration other players show is the track's own whole seconds.
     * TA3: Preserves §5.1 `#EXTINF:<seconds>` (floor, as the shipped exporter did).
     */
    @Test
    fun `duration is whole seconds, floored`() {
        val out = write("Mix", listOf(resolvedEntry(1)), anchorRow(1, durationMs = 59_999L))
        assertTrue(out.text.contains("#EXTINF:59,Artist - Title\n"))
    }
}
