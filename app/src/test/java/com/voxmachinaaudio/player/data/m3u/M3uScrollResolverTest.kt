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

import com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry
import com.voxmachinaaudio.player.data.db.LoudnessAnchorScanRow
import com.voxmachinaaudio.player.data.m3u.M3uParser.M3uEntry
import com.voxmachinaaudio.player.data.m3u.M3uParser.M3uTrack
import com.voxmachinaaudio.player.data.m3u.M3uScrollResolver.Counts
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [M3uScrollResolver] truth table — the import's path resolution over the library's own identity
 * (G1; cures D2 and D6). `memory/completed/campaign_rite_of_the_borne_scroll.md` §5.3, §7 G1 Tests
 * "Resolver truth table".
 */
class M3uScrollResolverTest {

    private val rock = "/storage/emulated/0/Music/Rock"
    private val music = "/storage/emulated/0/Music"

    private val library: List<LoudnessAnchorScanRow> = listOf(
        anchorRow(1, dir = rock, name = "a.flac"),
        anchorRow(2, dir = "/storage/1234-5678/Albums/Jazz", name = "b.flac"),
        anchorRow(3, dir = rock, name = "Unique Name.flac"),
    )

    private fun track(path: String, title: String? = null, artist: String? = null): M3uEntry =
        M3uEntry.Track(M3uTrack(path, title, artist, null))

    private fun unavailable(identity: String, title: String? = null, artist: String? = null): M3uEntry =
        M3uEntry.Unavailable(identity, title, artist)

    private fun resolveOne(
        entry: M3uEntry,
        rows: List<LoudnessAnchorScanRow> = library,
        mapped: String? = null,
    ) = M3uScrollResolver.resolve(rows, mapped, listOf(entry))

    private fun id(n: Long): PlaylistEntry = PlaylistEntry.Resolved(n)

    // ---- Track entries: each step ----

    /**
     * TA1: Resolves an absolute path equal to row 1's joined path, and to a granted-folder row's path.
     * TA2: A track in the library — including one from a granted folder on an SD card — comes back as
     *   that very song, not as a missing entry.
     * TA3: Preserves §5.3 step 1 (exact) and §3 D2 (granted-folder tracks resolve on the library's
     *   own identity, not MediaStore alone).
     */
    @Test
    fun `step 1 exact path resolves, granted-folder rows included`() {
        assertEquals(listOf(id(1)), resolveOne(track("$rock/a.flac")).entries)
        assertEquals(listOf(id(2)), resolveOne(track("/storage/1234-5678/Albums/Jazz/b.flac")).entries)
    }

    /**
     * TA1: Resolves a path differing from row 1's only in case.
     * TA2: A playlist from a case-insensitive system still finds the song.
     * TA3: Preserves §5.3 step 2 (case-folded map, `lowercase(Locale.ROOT)`).
     */
    @Test
    fun `step 2 case-folded path resolves`() {
        assertEquals(listOf(id(1)), resolveOne(track("/STORAGE/emulated/0/music/ROCK/A.FLAC")).entries)
    }

    /**
     * TA1: Resolves `/sdcard/…`, `/mnt/sdcard/…` and an upper-case `/SDCARD/…` spelling of row 1.
     * TA2: Lists made by other Android players, which spell internal storage as /sdcard, import cleanly.
     * TA3: Preserves §5.3 step 3 (path aliases on both maps).
     */
    @Test
    fun `step 3 sdcard aliases resolve`() {
        assertEquals(listOf(id(1)), resolveOne(track("/sdcard/Music/Rock/a.flac")).entries)
        assertEquals(listOf(id(1)), resolveOne(track("/mnt/sdcard/Music/Rock/a.flac")).entries)
        assertEquals(listOf(id(1)), resolveOne(track("/SDCARD/music/rock/A.flac")).entries)
    }

    /**
     * TA1: Two rows whose paths differ only in case; resolves the exact spelling of each, then a third
     *   spelling.
     * TA2: When two files could both be meant, the Engine picks neither — it never guesses which song
     *   the listener wanted.
     * TA3: Preserves I7 (resolution never guesses; an ambiguous key ends as a Ghost) and §5.3
     *   "an ambiguous hit ends resolution as a Ghost".
     */
    @Test
    fun `case ambiguity ends as a Ghost, exact spellings still resolve`() {
        val rows = listOf(
            anchorRow(1, dir = "/storage/emulated/0/M", name = "Song.flac"),
            anchorRow(2, dir = "/storage/emulated/0/M", name = "song.flac"),
        )
        assertEquals(listOf(id(1)), resolveOne(track("/storage/emulated/0/M/Song.flac"), rows).entries)
        assertEquals(listOf(id(2)), resolveOne(track("/storage/emulated/0/M/song.flac"), rows).entries)
        val out = resolveOne(track("/storage/emulated/0/M/SONG.flac", "T", "A"), rows)
        assertEquals(
            listOf<PlaylistEntry>(PlaylistEntry.Ghost("/storage/emulated/0/M/SONG.flac", "T", "A")),
            out.entries,
        )
        assertEquals(Counts(resolved = 0, ghosts = 1, healed = 0, relativeUnmapped = 0), out.counts)
    }

    /**
     * TA1: Two library rows whose directories are NFC and NFD forms of "Café", same file name; resolves
     *   a path to each.
     * TA2: Two files the library treats as distinct but that the same text names are both left as
     *   missing entries carrying their paths, rather than one being silently chosen.
     * TA3: Preserves I2's NFC-twin carve-out and I7 (the exact map is keyed after NFC; a collision is
     *   ambiguous).
     */
    @Test
    fun `an NFC twin collision is ambiguous and both return as Ghosts`() {
        val nfc = "/storage/emulated/0/Music/Caf\u00E9"
        val nfd = "/storage/emulated/0/Music/Cafe\u0301"
        val rows = listOf(anchorRow(1, dir = nfc, name = "t.flac"), anchorRow(2, dir = nfd, name = "t.flac"))
        val out = M3uScrollResolver.resolve(
            rows,
            null,
            listOf(track("$nfc/t.flac", "Twin1", "T"), track("$nfd/t.flac", "Twin2", "T")),
        )
        assertEquals(
            listOf<PlaylistEntry>(
                PlaylistEntry.Ghost("$nfc/t.flac", "Twin1", "T"),
                PlaylistEntry.Ghost("$nfd/t.flac", "Twin2", "T"),
            ),
            out.entries,
        )
    }

    /**
     * TA1: Resolves an NFD-spelled path against a library row whose directory is NFC.
     * TA2: A playlist written on macOS (decomposed accents) finds the song on this device.
     * TA3: Preserves §5.3 "The input path is NFC-normalized" (and the declared NFD limit is on
     *   write only).
     */
    @Test
    fun `an NFD input resolves against an NFC library row`() {
        val rows = listOf(anchorRow(1, dir = "/storage/emulated/0/Music/Caf\u00E9", name = "t.flac"))
        val out = resolveOne(track("/storage/emulated/0/Music/Cafe\u0301/t.flac"), rows)
        assertEquals(listOf(id(1)), out.entries)
    }

    // ---- Step 4: relative ----

    /**
     * TA1: Resolves `../Rock/a.flac` and `./../Rock/a.flac` against the mapped directory `…/Music/Lists`.
     * TA2: A playlist saved beside its music, with relative paths, imports with the tracks found.
     * TA3: Preserves §5.3 step 4 (relative to the picked file's directory, `.` and `..` normalized);
     *   cures D6.
     */
    @Test
    fun `step 4 relative paths resolve against the mapped directory`() {
        assertEquals(listOf(id(1)), resolveOne(track("../Rock/a.flac"), mapped = "$music/Lists").entries)
        assertEquals(listOf(id(1)), resolveOne(track("./../Rock/a.flac"), mapped = "$music/Lists").entries)
        assertEquals(listOf(id(3)), resolveOne(track("Rock/Unique Name.flac"), mapped = music).entries)
    }

    /**
     * TA1: A relative path climbs past the primary volume root (`/storage/emulated/0`) and past an SD
     *   volume root (`/storage/<uuid>`), with a library file that an unbounded climb would have found
     *   and an ambiguous file name so step 5 cannot rescue it; two controls climb once and stay on the
     *   volume — one on the primary volume, one on the SD volume (`../Rock/a.flac` from
     *   `/storage/1234-5678/Music` must land on `/storage/1234-5678/Rock/a.flac`).
     * TA2: A playlist cannot reach files outside the volume it sits on; the Engine refuses rather than
     *   clamping to a wrong place — yet a playlist beside its music on an SD card still finds a sibling
     *   folder on that card.
     * TA3: Preserves §5.3 "A path escaping that root is refused" for both root forms, and that the
     *   volume root (`/storage/<uuid>`, two segments) bounds the climb exactly; I7.
     */
    @Test
    fun `a path escaping the volume root is refused for both root forms`() {
        val rows = listOf(
            anchorRow(1, dir = "/storage/emulated/0/Rock", name = "a.flac"),
            anchorRow(2, dir = "/storage/emulated/0/Other", name = "a.flac"),
            anchorRow(3, dir = "/storage/1234-5678/Rock", name = "a.flac"),
            anchorRow(4, dir = "/storage/1234-5678/Other", name = "a.flac"),
        )
        val primary = resolveOne(track("../../Rock/a.flac"), rows, mapped = "/storage/emulated/0/Music")
        assertEquals(1, primary.counts.ghosts)
        val sd = resolveOne(track("../../1234-5678/Rock/a.flac"), rows, mapped = "/storage/1234-5678/Music")
        assertEquals(1, sd.counts.ghosts)
        // Controls: one climb stays on the volume and resolves — on the primary volume and on an SD card.
        assertEquals(listOf(id(1)), resolveOne(track("../Rock/a.flac"), rows, mapped = "/storage/emulated/0/Music").entries)
        assertEquals(listOf(id(3)), resolveOne(track("../Rock/a.flac"), rows, mapped = "/storage/1234-5678/Music").entries)
    }

    /**
     * TA1: Resolves relative lines with no mapped directory — one that step 5 then finds by a unique file
     *   name, one that stays a Ghost — and counts them; also an absolute line and a drive-letter line.
     * TA2: When the Engine could not read the file's folder, it says relative paths were not followed,
     *   but only when the file really had such lines.
     * TA3: Preserves §5.3 "When not mappable, the step is skipped. The outcome says so only when the
     *   file had relative lines".
     */
    @Test
    fun `unmappable relative lines are counted, absolute and drive-letter lines are not`() {
        val rel = M3uScrollResolver.resolve(
            library,
            null,
            listOf(track("Rock/Unique Name.flac"), track("nowhere/zzz.flac"), track("$rock/a.flac"), track("C:/Music/zzz.flac")),
        )
        assertEquals(2, rel.counts.relativeUnmapped)
        assertEquals(listOf(id(3)), rel.entries.take(1))
        assertEquals(Counts(resolved = 2, ghosts = 2, healed = 0, relativeUnmapped = 2), rel.counts)
    }

    /**
     * TA1: Resolves, with no mapped directory and through the real `resolve` entry point, a URL line whose file
     *   name is unique in the library (`http://nas/Music/Jazz/b.flac`), a URL line that names nothing
     *   (`https://nas/zzz.mp3`), a `file:///` URL, and — as controls — a true relative line (`nowhere/zzz.flac`) and a
     *   relative line whose first segment holds a colon (`Rock: Live/zzz.flac`); then the unique-name URL with a
     *   mapped directory; then a discriminating case — `http://../Rock/a.flac` with the mapped directory
     *   `/storage/emulated/0/Music`, over a library holding TWO `a.flac` files (one in `Music/Rock`), so the
     *   file-name step is ambiguous and cannot rescue a missed join. (Joined, the line's `..` pops its own
     *   `http:` segment and lands exactly on `/storage/emulated/0/Music/Rock/a.flac`, row 1.)
     * TA2: A URL a listener's other player wrote is never reported as "a relative path that could not be followed";
     *   only a line that really was relative is. The URL still finds its song by file name when that is unique, and
     *   the one that names nothing stays a missing entry carrying its spelling. A URL whose text happens to climb
     *   (`http://../Rock/a.flac`) is never read as a folder path to a song beside the playlist: with two same-named
     *   files the Engine picks neither and the line stays a missing entry.
     * TA3: Preserves charter §VI.4 (the summary's relative-path count states only what is true) and §5.3 steps 4–5
     *   as amended 2026-10-28 ("a URL line ... is also foreign-absolute ... not joined to the directory and is not
     *   counted as relative, but it still passes steps 1–3 and 5"): a URL is neither joined with the file's folder
     *   nor counted as relative, yet reaches the file-name step; a scheme-less colon path stays relative. The
     *   "not joined" half is witnessed by the two-`a.flac` case: only a skipped join leaves a Ghost there (I7: an ambiguous name never resolves).
     */
    @Test
    fun `a URL line is not a relative path - neither counted nor joined`() {
        val urlHit = "http://nas/Music/Jazz/b.flac"
        val urlMiss = "https://nas/zzz.mp3"
        val out = M3uScrollResolver.resolve(
            library,
            null,
            listOf(
                track(urlHit),
                track(urlMiss),
                track("file:///storage/emulated/0/Music/Rock/a.flac"),
                track("nowhere/zzz.flac"),
                track("Rock: Live/zzz.flac"),
            ),
        )
        assertEquals(
            listOf(
                id(2),
                PlaylistEntry.Ghost(urlMiss, "zzz", null),
                id(1),
                PlaylistEntry.Ghost("nowhere/zzz.flac", "zzz", null),
                PlaylistEntry.Ghost("Rock: Live/zzz.flac", "zzz", null),
            ),
            out.entries,
        )
        // Only the two true relative lines are counted; the three URLs are not.
        assertEquals(Counts(resolved = 2, ghosts = 3, healed = 0, relativeUnmapped = 2), out.counts)
        // With a mapped directory a URL is not a relative path to join, and still resolves by its unique file name.
        val mapped = resolveOne(track(urlHit), mapped = music)
        assertEquals(listOf(id(2)), mapped.entries)
        assertEquals(0, mapped.counts.relativeUnmapped)
        // Not joined: `..` would pop the URL's own "http:" segment and land on row 1 (Music/Rock/a.flac); the
        // second a.flac makes the file-name step ambiguous, so only a skipped join ends as a Ghost.
        val twinNames = library + anchorRow(9, dir = "/storage/emulated/0/Dup", name = "a.flac")
        val climbing = resolveOne(track("http://../Rock/a.flac"), twinNames, mapped = music)
        assertEquals(listOf<PlaylistEntry>(PlaylistEntry.Ghost("http://../Rock/a.flac", "a", null)), climbing.entries)
        assertEquals(Counts(resolved = 0, ghosts = 1, healed = 0, relativeUnmapped = 0), climbing.counts)
    }

    /**
     * TA1: Resolves, with no mapped directory, an upper-case-scheme line `HTTP://nas/a.flac` (its file name is
     *   unique in the library) through the real `resolve` entry point.
     * TA2: A URL spelled in capitals by a listener's other player is still not reported as "a relative path that
     *   could not be followed"; it still finds its song by file name.
     * TA3: Preserves §5.3 step 4 as amended 2026-10-28 ("a URL line (`^[A-Za-z][A-Za-z0-9+.-]*://`) is also
     *   foreign-absolute") — the scheme test admits upper-case letters, per its `[A-Za-z]` class.
     */
    @Test
    fun `an upper-case URL scheme is still not a relative path`() {
        val out = resolveOne(track("HTTP://nas/a.flac"))
        assertEquals(listOf(id(1)), out.entries)
        assertEquals(Counts(resolved = 1, ghosts = 0, healed = 0, relativeUnmapped = 0), out.counts)
    }

    /**
     * TA1: Resolves, with no mapped directory, the single-slash scheme line `file:/storage/x.flac` (a name no
     *   library row has) through the real `resolve` entry point.
     * TA2: A line the Engine cannot tell from a relative path — `file:/…` written by another player — is, as
     *   declared, still counted among the relative paths that were not followed; the summary may call it so. It
     *   stays a missing entry carrying its spelling.
     * TA3: Pins a DECLARED LIMIT, campaign §10.8 ("a single-slash `scheme:/…`. For counting, under the §5.3 step-4
     *   amendment, `file:/…` is still treated as relative ... declared, not cured, because widening the scheme
     *   test to `:/` would capture `Rock:/x`"). If the scheme test is ever widened this test must change with the
     *   ruling.
     */
    @Test
    fun `declared limit - a single-slash scheme line stays relative and is counted`() {
        val out = resolveOne(track("file:/storage/x.flac"))
        assertEquals(listOf<PlaylistEntry>(PlaylistEntry.Ghost("file:/storage/x.flac", "x", null)), out.entries)
        assertEquals(Counts(resolved = 0, ghosts = 1, healed = 0, relativeUnmapped = 1), out.counts)
    }

    /**
     * TA1: Resolves a drive-letter line `C:/Music/b.flac` with a mapped directory present.
     * TA2: A playlist from Windows still finds the song by its file name; it is not treated as a path
     *   relative to the folder.
     * TA3: Preserves §5.3 "A drive-letter line is foreign-absolute: it skips this step and goes to step 5".
     */
    @Test
    fun `a drive-letter line skips step 4 and goes to the filename step`() {
        val out = resolveOne(track("C:/Music/Jazz/b.flac"), mapped = music)
        assertEquals(listOf(id(2)), out.entries)
        assertEquals(0, out.counts.relativeUnmapped)
    }

    // ---- Step 5: filename ----

    /**
     * TA1: Resolves a foreign absolute path by its unique file name, then by a duplicated file name,
     *   then a path ending in `/` (with a blank-`fileName` row in the library).
     * TA2: A playlist from another device finds songs whose file name is unique in the library, never a
     *   wrong one when two share the name, and a folder line never lands on a track.
     * TA3: Preserves §5.3 step 5 and I7 (ambiguous filename → Ghost; an input ending in `/` skips it).
     */
    @Test
    fun `step 5 unique filename resolves, ambiguous and trailing-slash inputs do not`() {
        assertEquals(listOf(id(2)), resolveOne(track("/other/device/b.FLAC")).entries)
        val rows = library + anchorRow(9, dir = "/storage/emulated/0/Dup", name = "a.flac") +
            anchorRow(10, dir = rock, name = "")
        assertEquals(1, resolveOne(track("/foreign/a.flac"), rows).counts.ghosts)
        assertEquals(1, resolveOne(track("$rock/"), rows).counts.ghosts)
        assertEquals(1, resolveOne(track("$rock/folder/"), library).counts.ghosts)
    }

    /**
     * TA1: Resolves a path that misses every step, carrying a title and artist; one with neither (its
     *   title falls back to the file name); and one ending in `/` (no file name to fall back to, so the
     *   Ghost's title is null, never the empty string).
     * TA2: A track the library lacks stays in the list as a missing entry showing what it was called;
     *   a line that names only a folder shows no title rather than a blank one.
     * TA3: Preserves §5.3 step 6 ("a Ghost, carrying #EXTINF's title and artist as parsed today"; the
     *   shipped file-name display fallback is kept) and §5.5.6 (a Ghost with no title takes the
     *   removed-track wording, never a blank row).
     */
    @Test
    fun `step 6 an unresolved track is a Ghost with its EXTINF fields`() {
        val out = M3uScrollResolver.resolve(
            library,
            null,
            listOf(track("/nowhere/q.flac", "Quux", "Quuz"), track("/nowhere/Plain Name.flac"), track("/nowhere/dir/")),
        )
        assertEquals(
            listOf<PlaylistEntry>(
                PlaylistEntry.Ghost("/nowhere/q.flac", "Quux", "Quuz"),
                PlaylistEntry.Ghost("/nowhere/Plain Name.flac", "Plain Name", null),
                PlaylistEntry.Ghost("/nowhere/dir/", null, null),
            ),
            out.entries,
        )
    }

    // ---- Unavailable entries ----

    /**
     * TA1: Resolves unavailable entries: one naming a non-nameable song by its exact identity (a
     *   trailing-space file name), one a Ghost path that now names a nameable track by alias (a heal),
     *   and one empty identity.
     * TA2: A track that could not be written as a path returns as itself on this device; a missing
     *   track returns if its file has reappeared; a removed one stays an empty missing entry.
     * TA3: Preserves I2 (same-device return; heal) and §5.3 ("A hit is Resolved … heals are counted");
     *   the heal is told from a same-device return by the nameability of the row hit.
     */
    @Test
    fun `unavailable entries return on this device, heal when a Ghost's file reappears`() {
        val rows = library + anchorRow(5, dir = rock, name = "d.flac ")
        val out = M3uScrollResolver.resolve(
            rows,
            null,
            listOf(
                unavailable("$rock/d.flac ", "T", "A"),
                unavailable("/sdcard/Music/Rock/a.flac", "Old", null),
                unavailable("", "Removed", null),
            ),
        )
        assertEquals(
            listOf(id(5), id(1), PlaylistEntry.Ghost("", "Removed", null)),
            out.entries,
        )
        assertEquals(Counts(resolved = 2, ghosts = 1, healed = 1, relativeUnmapped = 0), out.counts)
    }

    /**
     * TA1: Resolves an unavailable entry whose identity names a missing path but whose file NAME is
     *   unique in the library (`/gone/a.flac`, while `a.flac` exists once); and, over a library holding
     *   an NFC-twin pair, an unavailable entry whose identity is the twins' shared NFC key.
     * TA2: A missing track is never "guessed" onto a same-named file elsewhere, and two files the text
     *   cannot tell apart are never resolved to either of them; it stays missing with its path and
     *   exactly the title and artist it carried.
     * TA3: Preserves I7 ("an Unavailable entry never takes the filename step"; "an ambiguous key ends as
     *   a Ghost") and §5.3 "Otherwise it is a Ghost with exactly its #VOX-* fields".
     */
    @Test
    fun `an unavailable entry is denied the filename step`() {
        val out = resolveOne(unavailable("/gone/a.flac", "Title", "Artist"))
        assertEquals(
            listOf<PlaylistEntry>(PlaylistEntry.Ghost("/gone/a.flac", "Title", "Artist")),
            out.entries,
        )
        assertEquals(Counts(0, 1, 0, 0), out.counts)

        // An NFC-twin ambiguous identity never resolves for an Unavailable entry: a Ghost, with its path.
        val nfc = "/storage/emulated/0/Music/Caf\u00E9"
        val nfd = "/storage/emulated/0/Music/Cafe\u0301"
        val twins = listOf(anchorRow(1, dir = nfc, name = "t.flac"), anchorRow(2, dir = nfd, name = "t.flac"))
        val twin = resolveOne(unavailable("$nfc/t.flac", "Twin", "T"), twins)
        assertEquals(
            listOf<PlaylistEntry>(PlaylistEntry.Ghost("$nfc/t.flac", "Twin", "T")),
            twin.entries,
        )
        assertEquals(Counts(0, 1, 0, 0), twin.counts)
    }

    /**
     * TA1: Builds one [M3uScrollResolver.LibraryIndex] and resolves two different files' entries
     *   through it (one with a mapped directory, one without), then compares each with the rows-overload
     *   result for the same input.
     * TA2: Importing several files in one run gives each file exactly the result it would have had
     *   alone — the one library index is not consumed or skewed by the files before it.
     * TA3: Preserves §5.3 "The resolver map … is built once" (once per import run) without changing any
     *   file's resolution (I2, I7).
     */
    @Test
    fun `one prebuilt index serves several files with the same results as separate calls`() {
        val index = M3uScrollResolver.LibraryIndex(library)
        val first = listOf(track("../Rock/a.flac"), track("/foreign/b.flac"))
        val second = listOf(unavailable("/sdcard/Music/Rock/a.flac", "Old", null), track("/nowhere/q.flac", "Q", null))
        assertEquals(
            M3uScrollResolver.resolve(library, "$music/Lists", first),
            M3uScrollResolver.resolve(index, "$music/Lists", first),
        )
        assertEquals(
            M3uScrollResolver.resolve(library, null, second),
            M3uScrollResolver.resolve(index, null, second),
        )
        // The first resolve did not disturb the index: the same input resolves identically again.
        assertEquals(
            M3uScrollResolver.resolve(library, "$music/Lists", first),
            M3uScrollResolver.resolve(index, "$music/Lists", first),
        )
        assertEquals(listOf(id(1), id(2)), M3uScrollResolver.resolve(index, "$music/Lists", first).entries)
    }

    /**
     * TA1: Resolves a mixed list in file order and checks the counts partition the entries.
     * TA2: The imported playlist has the same length and order as the file.
     * TA3: Preserves I2 (entry list keeps its length and order).
     */
    @Test
    fun `output keeps one entry per input in file order`() {
        val out = M3uScrollResolver.resolve(
            library,
            null,
            listOf(track("$rock/a.flac"), unavailable("", null, null), track("/x/y.flac"), track("/storage/1234-5678/Albums/Jazz/b.flac")),
        )
        assertEquals(4, out.entries.size)
        assertEquals(out.entries.size, out.counts.resolved + out.counts.ghosts)
        assertEquals(id(1), out.entries[0])
        assertEquals(id(2), out.entries[3])
    }
}
