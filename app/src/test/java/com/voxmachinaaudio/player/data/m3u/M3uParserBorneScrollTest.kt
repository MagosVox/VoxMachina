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

import com.voxmachinaaudio.player.data.m3u.M3uParser.M3uEntry
import com.voxmachinaaudio.player.data.m3u.M3uParser.M3uTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The additive Borne Scroll extension of [M3uParser] (G1): `#PLAYLIST:`, the `#VOX-*` unavailable
 * record, the legacy `# UNAVAILABLE:` read-back, the null rule and the [M3uParser.ParseResult]
 * defaults. The 15 pre-existing cases stay in [M3uParserTest], unchanged.
 * `memory/completed/campaign_rite_of_the_borne_scroll.md` §5.1, §5.3, §7 G1 Tests "Parser".
 */
class M3uParserBorneScrollTest {

    private fun parse(vararg lines: String) = M3uParser.parse(lines.joinToString("\n"))!!

    /**
     * TA1: Parses `#PLAYLIST:My Mix` after the header, with one path line.
     * TA2: An exported playlist comes back under its own name, not under the file's name.
     * TA3: Preserves §5.3 "Naming" (`#PLAYLIST:` is the first source of a name); D9's cure begins
     *   with a name the file itself carries.
     */
    @Test
    fun `PLAYLIST names the playlist`() {
        val r = parse("#EXTM3U", "#PLAYLIST:My Mix", "/a.flac")
        assertEquals("My Mix", r.playlistName)
        assertEquals(1, r.entries.size)
    }

    /**
     * TA1: Parses blank `#PLAYLIST:` lines, one alone and one ahead of a real name.
     * TA2: A file with a blank name line falls back to its file name rather than creating a playlist
     *   with an empty name.
     * TA3: Preserves §5.3 "A blank #PLAYLIST: counts as absent" and the null rule.
     */
    @Test
    fun `a blank PLAYLIST counts as absent`() {
        assertNull(M3uParser.parse("#EXTM3U\n#PLAYLIST:   "))
        val r = parse("#PLAYLIST:", "#PLAYLIST:Second", "/a.flac")
        assertEquals("Second", r.playlistName)
        assertNull(parse("/a.flac").playlistName)
    }

    /**
     * TA1: Parses `#EXTM3U` plus `#PLAYLIST:Empty` with no entry; and header-only input.
     * TA2: An exported empty playlist re-imports as an empty playlist; a truly blank file is still
     *   refused as having nothing to import.
     * TA3: Preserves §5.3 "parse returns null only when there is no entry and no non-blank #PLAYLIST:"
     *   and "Header-only input stays null, as pinned today".
     */
    @Test
    fun `null only when there is no entry and no name`() {
        val r = M3uParser.parse("#EXTM3U\n#PLAYLIST:Empty\n")
        assertNotNull(r)
        assertEquals("Empty", r!!.playlistName)
        assertEquals(emptyList<M3uEntry>(), r.entries)
        assertEquals(emptyList<M3uTrack>(), r.tracks)
        assertNull(M3uParser.parse("#EXTM3U\n"))
    }

    /**
     * TA1: Parses a full unavailable record: `#EXTINF`, `#VOX-TITLE`, `#VOX-ARTIST`, `#VOX-UNAVAILABLE`
     *   (with an encoded space and percent).
     * TA2: A missing track returns as missing with the title and artist the listener last saw, and the
     *   path it was last known under, exactly.
     * TA3: Preserves §5.1 "Binding of #VOX-* fields" and I2 (a Ghost returns with the same path,
     *   title and artist); the `#EXTINF` is display-only and never read for a Ghost.
     */
    @Test
    fun `a VOX record binds its fields, ignoring the EXTINF above it`() {
        val r = parse(
            "#EXTINF:-1,Display - Only",
            "#VOX-TITLE:Real Title",
            "#VOX-ARTIST:Real Artist",
            "#VOX-UNAVAILABLE:/old/a%20b%25.flac",
        )
        assertEquals(
            listOf<M3uEntry>(M3uEntry.Unavailable("/old/a b%.flac", "Real Title", "Real Artist")),
            r.entries,
        )
        assertEquals(emptyList<M3uTrack>(), r.tracks)
    }

    /**
     * TA1: Parses a `#VOX-UNAVAILABLE:` with no `#EXTINF` and no `#VOX-TITLE`/`#VOX-ARTIST`.
     * TA2: A record carrying only a path still returns as a missing entry under that path.
     * TA3: Preserves §5.1 (`#VOX-TITLE`/`#VOX-ARTIST` "only when known").
     */
    @Test
    fun `a VOX record without EXTINF or fields still closes`() {
        val r = parse("#VOX-UNAVAILABLE:/old/a.flac")
        assertEquals(listOf<M3uEntry>(M3uEntry.Unavailable("/old/a.flac", null, null)), r.entries)
    }

    /**
     * TA1: Parses a stray `#VOX-TITLE`/`#VOX-ARTIST` ahead of a track path line, then an unavailable
     *   record, and a pending `#EXTINF` ahead of an unavailable record then a track.
     * TA2: A stray title never renames a real track, and a closed record never donates its fields to
     *   the next one.
     * TA3: Preserves §5.1 "A Track path line clears pending #VOX-* fields, so they never leak" and
     *   "#VOX-UNAVAILABLE closes the record and clears any pending #EXTINF".
     */
    @Test
    fun `stray VOX fields never leak into a track and a closed record clears the EXTINF`() {
        val r = parse(
            "#VOX-TITLE:Stray",
            "#VOX-ARTIST:Stray Artist",
            "/a.flac",
            "#VOX-UNAVAILABLE:/gone.flac",
            "#EXTINF:100,Pending - Pair",
            "#VOX-UNAVAILABLE:",
            "/b.flac",
        )
        assertEquals(
            listOf<M3uEntry>(
                M3uEntry.Track(M3uTrack("/a.flac", null, null, null)),
                M3uEntry.Unavailable("/gone.flac", null, null),
                M3uEntry.Unavailable("", null, null),
                M3uEntry.Track(M3uTrack("/b.flac", null, null, null)),
            ),
            r.entries,
        )
    }

    /**
     * TA1: Parses an empty `#VOX-UNAVAILABLE:` value (a removed song) between two tracks.
     * TA2: A track the library lost keeps its slot in the imported list instead of vanishing.
     * TA3: Preserves §5.1 "An empty #VOX-UNAVAILABLE: value is an empty identity, not a skipped line"
     *   (I1/I2 positions).
     */
    @Test
    fun `an empty VOX-UNAVAILABLE is an empty identity, kept in place`() {
        val r = parse("/a.flac", "#VOX-UNAVAILABLE:", "/b.flac")
        assertEquals(3, r.entries.size)
        assertEquals(M3uEntry.Unavailable("", null, null), r.entries[1])
        assertEquals(listOf("/a.flac", "/b.flac"), r.tracks.map { it.path })
    }

    /**
     * TA1: Parses the legacy `# UNAVAILABLE: <path> (<label>)` line, including a name "Song (Live)"
     *   in both the path and the label, a line with no extension-and-paren opener, and a label with
     *   no closing parenthesis.
     * TA2: A playlist exported by an older Engine keeps its unavailable entries on re-import — they no
     *   longer vanish — and a title with parentheses stays whole.
     * TA3: Preserves §5.3 "Legacy # UNAVAILABLE: lines are read back" (last match of
     *   `\.[A-Za-z0-9]{1,5} \(`; best-effort when there is none); the legacy form is never decoded.
     */
    @Test
    fun `the legacy unavailable line is read back, keeping Song (Live) whole`() {
        val r = parse(
            "# UNAVAILABLE: /music/Song (Live).flac (Song (Live))",
            "# UNAVAILABLE: /music/plain.flac (plain)",
            "# UNAVAILABLE: /music/no opener here",
            "# UNAVAILABLE: /music/x.mp3 (cut off",
        )
        assertEquals(
            listOf<M3uEntry>(
                M3uEntry.Unavailable("/music/Song (Live).flac", "Song (Live)", null),
                M3uEntry.Unavailable("/music/plain.flac", "plain", null),
                M3uEntry.Unavailable("/music/no opener here", null, null),
                M3uEntry.Unavailable("/music/x.mp3", "cut off", null),
            ),
            r.entries,
        )
    }

    /**
     * TA1: Parses a legacy line whose path holds a literal `%20`, beside a VOX line with the same text.
     * TA2: A legacy path is taken exactly as written, so an old export's path is not altered on
     *   re-import.
     * TA3: Preserves §5.1 "The legacy # UNAVAILABLE: form is never encoded".
     */
    @Test
    fun `only the VOX form is percent-decoded`() {
        val r = parse("# UNAVAILABLE: /a%20b.flac (x)", "#VOX-UNAVAILABLE:/a%20b.flac")
        assertEquals("/a%20b.flac", (r.entries[0] as M3uEntry.Unavailable).identity)
        assertEquals("/a b.flac", (r.entries[1] as M3uEntry.Unavailable).identity)
    }

    /**
     * TA1: Parses tracks and unavailable records interleaved.
     * TA2: The imported list is in the same order as the exported list.
     * TA3: Preserves §5.3 (`entries` in file order; `tracks` the Track projection) and I1/I2 order.
     */
    @Test
    fun `entries keep file order and tracks is their Track projection`() {
        val r = parse(
            "#EXTINF:10,A - One", "/1.flac",
            "#VOX-UNAVAILABLE:/gone.flac",
            "#EXTINF:20,B - Two", "/2.flac",
        )
        assertEquals(3, r.entries.size)
        assertEquals(M3uEntry.Unavailable("/gone.flac", null, null), r.entries[1])
        assertEquals(
            r.entries.filterIsInstance<M3uEntry.Track>().map { it.track },
            r.tracks,
        )
        assertEquals(listOf("One", "Two"), r.tracks.map { it.title })
    }

    /**
     * TA1: Constructs `ParseResult(tracks)` the pre-rite way and reads the two new fields.
     * TA2: Code written before the rite that builds or reads a parse result keeps working unchanged.
     * TA3: Preserves §5.3 "Both have defaults. tracks remains the Track projection" (additive
     *   extension; the 15 `M3uParserTest` cases pass unchanged).
     */
    @Test
    fun `ParseResult defaults mean what they did`() {
        val t = M3uTrack("/a.flac", "T", "A", 5)
        val r = M3uParser.ParseResult(listOf(t))
        assertEquals(listOf<M3uEntry>(M3uEntry.Track(t)), r.entries)
        assertNull(r.playlistName)
    }

    /**
     * TA1: Parses `#VOX-TITLE:` and `#VOX-ARTIST:` lines whose values carry edge spaces, an NBSP, a
     *   lone space, nothing at all and (for the CRLF file) a trailing carriage return — one directive
     *   written past leading whitespace — beside a `#PLAYLIST:` line with edge spaces, and reads the
     *   values back.
     * TA2: A title that ends in a space, a title that begins with one and a blank artist come back
     *   exactly as they were exported — the listener's own text is never quietly trimmed into a
     *   different title. (The playlist's name is the one value that is trimmed; it is pinned in
     *   `a PLAYLIST name is trimmed, as the Engine naming rule trims it`.)
     * TA3: Preserves I5 (§5.7 "Text fields are raw, changed only by framing") and the §5.1 v5
     *   "Raw display values" rule for the display
     *   fields: everything after the prefix, only a trailing CR removed; an empty `#VOX-ARTIST:` is an
     *   empty value, not an absent one.
     */
    @Test
    fun `the values of VOX-TITLE and VOX-ARTIST are raw, never trimmed`() {
        val r = parse(
            "#PLAYLIST:  Edge Name ",
            "#VOX-TITLE: Lead ",
            "#VOX-ARTIST:",
            "#VOX-UNAVAILABLE:/a.flac",
            "   #VOX-TITLE:  Indented",
            "#VOX-ARTIST: ",
            "#VOX-UNAVAILABLE:/b.flac",
            "#VOX-TITLE:\u00A0nb\u00A0",
            "#VOX-ARTIST:   ",
            "#VOX-UNAVAILABLE:/c.flac",
        )
        assertEquals(
            listOf<M3uEntry>(
                M3uEntry.Unavailable("/a.flac", " Lead ", ""),
                M3uEntry.Unavailable("/b.flac", "  Indented", " "),
                M3uEntry.Unavailable("/c.flac", "\u00A0nb\u00A0", "   "),
            ),
            r.entries,
        )
        // A CRLF file: the carriage return is the line ending, never part of the value.
        val crlf = M3uParser.parse("#VOX-TITLE:Foo \r\n#VOX-ARTIST: \r\n#VOX-UNAVAILABLE:\r\n")!!
        assertEquals(listOf<M3uEntry>(M3uEntry.Unavailable("", "Foo ", " ")), crlf.entries)
    }

    /**
     * TA1: Parses `#PLAYLIST:` lines whose values carry leading and trailing spaces (one written past
     *   leading whitespace, one in a CRLF file), and a `#PLAYLIST:` whose value is only spaces ahead
     *   of an edge-spaced one.
     * TA2: A playlist exported by another program as `#PLAYLIST: My List` imports as "My List", with no
     *   stray spaces around its name; a name line of nothing but spaces never names the playlist (the
     *   file's own name is used), and the next real name line still does.
     * TA3: Preserves §5.1 v5 "`#PLAYLIST:` names follow the Engine's naming rule" (the
     *   playlist-creation UI trims names, so an Engine name never carries edge whitespace; I5's raw
     *   rule governs the `#VOX-*` display fields, not the name) and §5.3 "A blank #PLAYLIST: counts as absent".
     */
    @Test
    fun `a PLAYLIST name is trimmed, as the Engine naming rule trims it`() {
        assertEquals("My List", parse("#PLAYLIST: My List", "/a.flac").playlistName)
        assertEquals("Edge Name", parse("#PLAYLIST:  Edge Name ", "/a.flac").playlistName)
        assertEquals("Indented", parse("   #PLAYLIST:  Indented ", "/a.flac").playlistName)
        assertEquals("Crlf", M3uParser.parse("#PLAYLIST:Crlf \r\n/a.flac\r\n")!!.playlistName)
        val r = parse("#PLAYLIST:     ", "#PLAYLIST: Real ", "/a.flac")
        assertEquals("Real", r.playlistName)
        assertNull(parse("#PLAYLIST:  ", "/a.flac").playlistName)
    }

    /**
     * TA1: Parses `#EXTINF:100,A - B`, a legacy `# UNAVAILABLE: /x/y.flac (Gone)` line, then a track
     *   path line.
     * TA2: A file whose track line has its own title and artist keeps them when an old-style
     *   unavailable line sits between the title line and the path — the missing entry still comes
     *   back, and the track is not stripped of its title and artist as a side effect.
     * TA3: Preserves "disturb nothing that works": before the rite the legacy line was a skipped
     *   comment, so the shipping import kept a preceding `#EXTINF` for the next track; the legacy
     *   branch adds its Unavailable entry and does not close the record.
     */
    @Test
    fun `a legacy unavailable line leaves a pending EXTINF for the next track`() {
        val r = parse("#EXTINF:100,A - B", "# UNAVAILABLE: /x/y.flac (Gone)", "/music/missing.flac")
        assertEquals(
            listOf<M3uEntry>(
                M3uEntry.Unavailable("/x/y.flac", "Gone", null),
                M3uEntry.Track(M3uTrack("/music/missing.flac", "B", "A", 100)),
            ),
            r.entries,
        )
    }

    /**
     * TA1: Parses a stray `#VOX-TITLE`/`#VOX-ARTIST` ahead of a legacy unavailable line, a track path
     *   line, and then a `#VOX-UNAVAILABLE:` record with no fields of its own.
     * TA2: A stray title line never ends up on a later missing entry, even when an old-style
     *   unavailable line sits between it and the track — the track line still discards it.
     * TA3: Preserves §5.1 "A Track path line clears pending #VOX-* fields, so they never leak", on the
     *   path where the legacy line (which does not close the record) is in between.
     */
    @Test
    fun `a stray VOX field before a legacy line never leaks past the next track line`() {
        val r = parse(
            "#VOX-TITLE:Stray",
            "#VOX-ARTIST:Stray Artist",
            "# UNAVAILABLE: /x/y.flac (Gone)",
            "/a.flac",
            "#VOX-UNAVAILABLE:/g.flac",
        )
        assertEquals(
            listOf<M3uEntry>(
                M3uEntry.Unavailable("/x/y.flac", "Gone", null),
                M3uEntry.Track(M3uTrack("/a.flac", null, null, null)),
                M3uEntry.Unavailable("/g.flac", null, null),
            ),
            r.entries,
        )
    }

    /**
     * TA1: Parses an unavailable identity whose encoded form ends in `%20` (trailing space).
     * TA2: A file name ending in a space returns exactly, not trimmed to a different file.
     * TA3: Preserves §5.1 "Identity encoding (lossless)" against the parser's line `trim()`.
     */
    @Test
    fun `a trailing encoded space survives the line trim`() {
        val r = parse("#VOX-UNAVAILABLE:/m/a.flac%20")
        assertEquals("/m/a.flac ", (r.entries[0] as M3uEntry.Unavailable).identity)
    }
}
