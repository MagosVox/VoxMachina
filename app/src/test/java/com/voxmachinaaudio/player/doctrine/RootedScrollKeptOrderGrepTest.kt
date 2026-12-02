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

package com.voxmachinaaudio.player.doctrine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level pins on the Rite of the Kept Order's wires, which no JVM test can run (there is no JVM Compose
 * harness; the house substitute is a structural grep, as [RootedScrollG2SurfacesGrepTest]). The pure decisions are
 * attested by `PlaylistOpeningSortTest`; the store key and the holder by `PlaylistSortMemoryTest`. Attestation
 * charter: `Doctrine/test_attestation_charter.md`. Rite document: `memory/completed/campaign_rite_of_the_kept_order.md`
 * section 5.
 */
class RootedScrollKeptOrderGrepTest {

    private val projectRoot: File by lazy { File(System.getProperty("user.dir") ?: ".").parentFile ?: File(".") }
    private val mainRoot get() = File(projectRoot, "app/src/main/java/com/voxmachinaaudio/player")

    /** Comments stripped and every run of whitespace folded to one space, so a pin survives re-wrapping. */
    private fun source(relative: String): String =
        stripComments(File(mainRoot, relative).readText().replace("\r\n", "\n")).replace(Regex("\\s+"), " ")

    private fun count(haystack: String, needle: String): Int = Regex(Regex.escape(needle)).findAll(haystack).count()

    /** [source] with every `//` and block comment removed; strings and char literals are copied whole. */
    private fun stripComments(source: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < source.length) {
            val c = source[i]
            when {
                source.startsWith("//", i) -> i = source.indexOf('\n', i).let { if (it < 0) source.length else it }
                source.startsWith("/*", i) -> i = source.indexOf("*/", i).let { if (it < 0) source.length else it + 2 }
                source.startsWith("\"\"\"", i) -> {
                    val end = source.indexOf("\"\"\"", i + 3).let { if (it < 0) source.length else it + 3 }
                    out.append(source, i, end)
                    i = end
                }
                c == '"' || c == '\'' -> {
                    val begin = i
                    i++
                    while (i < source.length && source[i] != c) { if (source[i] == '\\') i++; i++ }
                    i = minOf(i + 1, source.length)
                    out.append(source, begin, i)
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }

    /** Comments stripped, whitespace kept, for the pins that slice a function or a lambda. */
    private fun stripped(relative: String): String =
        stripComments(File(mainRoot, relative).readText().replace("\r\n", "\n"))

    private fun fold(text: String): String = text.replace(Regex("\\s+"), " ")

    /** The text of the composable that starts at [signature], up to the next top-level declaration. */
    private fun routeBody(text: String, signature: String): String {
        val start = text.indexOf(signature)
        assertTrue("$signature must exist", start >= 0)
        val end = Regex("\n(@Composable|private fun |internal fun |fun )").find(text, start + signature.length)?.range?.first
        return text.substring(start, end ?: text.length)
    }

    /** The brace-balanced lambda that opens at [header], braces included; [header] must be unique in [text]. */
    private fun lambdaBody(text: String, header: String): String {
        val start = text.indexOf(header)
        assertTrue("$header must exist", start >= 0)
        assertEquals("$header must be unique in its scope", start, text.lastIndexOf(header))
        var i = text.indexOf('{', start)
        val begin = i
        var depth = 0
        while (i < text.length) {
            when (text[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return text.substring(begin, i + 1) }
            }
            i++
        }
        error("$header has no closing brace")
    }

    private val vmPath = "ui/viewmodel/PlaybackViewModel.kt"
    private val storePath = "persistence/PlaybackStateStore.kt"
    private val mainPath = "MainActivity.kt"
    private val screenPath = "ui/screens/PlaylistDetailScreen.kt"

    /**
     * TA1: Reads the main sources (comments stripped, whitespace folded) and counts the names of the remembered chip's
     *   setter and the store's setter; asserts `onSortChosen = viewModel::setPlaylistSortMode` appears exactly twice in
     *   `MainActivity.kt` (once per route) and the view-model setter's name nowhere else in it; that the screen calls
     *   `onSortChosen?.invoke(` exactly once; and that the store's setter `setPlaylistDetailSortMode` is named only in
     *   the store and the view-model.
     * TA2: The wiring that reports a chip tap is one callback per route into one setter, and the store is written
     *   from that setter alone.
     * TA3: Preserves I-KO-3 of the Rite of the Kept Order (the stored value changes only on a chip tap). Catches the
     *   mutation that calls the setter from a collect or an effect, a third caller, or a second writer of the store.
     */
    @Test
    fun the_remembered_chip_is_written_only_from_a_chip_tap() {
        val main = source(mainPath)
        assertEquals(2, count(main, "onSortChosen = viewModel::setPlaylistSortMode"))
        assertEquals("no other use of the setter in MainActivity", 2, count(main, "setPlaylistSortMode"))
        assertEquals(1, count(source(screenPath), "onSortChosen?.invoke("))

        val named = mainRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .map { it.relativeTo(mainRoot).path.replace('\\', '/') }
            .filter { count(source(it), "setPlaylistDetailSortMode") > 0 }.toSet()
        assertEquals(setOf(vmPath, storePath), named)
    }

    /**
     * TA1: Reads `MainActivity.kt`, the screen and the view-model (comments stripped, whitespace folded) and asserts
     *   the seed is called exactly once in `MainActivity.kt`, both routes pass `initialSortMode = rememberedSortMode`
     *   (exactly twice), the screen's selection seed calls `openingSortMode(`, and the view-model's seed parses the
     *   stored name with `parsePlaylistSortMode(`.
     * TA2: These are wiring pins only: the holder is seeded once from the root, both routes hand it to the page, the
     *   page resolves its opening chip through the one resolver, and a stored name is read through the total parser.
     *   What the wiring does when run is attested by `PlaylistOpeningSortTest` and `PlaylistSortMemoryTest`.
     * TA3: Preserves the ruled single lane of the Rite of the Kept Order. Catches the mutation that drops the seed,
     *   leaves a route passing no remembered chip, reverts the selection seed to `initialSortMode ?: ...`, or reads
     *   the stored name with `valueOf`.
     */
    @Test
    fun the_seed_the_routes_the_resolver_and_the_parser_are_wired() {
        val main = source(mainPath)
        assertEquals(1, count(main, "seedPlaylistSortMode("))
        assertEquals(2, count(main, "initialSortMode = rememberedSortMode"))
        assertTrue(source(screenPath).contains("mutableStateOf(openingSortMode(initialSortMode,"))
        assertTrue(source(vmPath).contains("parsePlaylistSortMode("))
    }

    /**
     * TA1: Reads `PlaylistDetailScreen.kt` and `MainActivity.kt` (comments stripped, whitespace folded) and asserts the
     *   screen declares exactly one `val sorted =`, its Play All button calls `onPlayAll(sorted)` once and its row tap
     *   calls `onSongTap(song, sorted)` once; and that the `onPlayAll` lambda of `RootedDetailRoute` and of
     *   `PlaylistDetailRoute` each contains `playlistSongs.map { it.toPlaybackRequest() }`, names no `playOrder`,
     *   `resolvedSongs` or `members`, and starts the queue on exactly `tracks` (`startQueuePlayback(tracks)`; the
     *   manual route also `startBitPerfectPlayback(tracks)`).
     * TA2: Play All hands the queue the list the page is showing, the same one a row tap hands it, whichever chip is
     *   selected, on the folder, manual and Bit-Perfect pages. (A grep proves the wiring only; no test runs the
     *   click.)
     * TA3: Preserves I-KO-6 of the Rite of the Kept Order (G2). Catches the mutation that points a route's Play All
     *   back at `playOrder` or `resolvedSongs`, makes the button pass another list (`songs`), adds a second `sorted`,
     *   transforms the list before the map, or starts the queue on anything but the mapped `tracks`.
     *   Its limit: a transform appended to the map line itself (for example `.reversed()` after the `map { ... }`) is
     *   outside what this pin catches; the Regent's device look under a non-MANUAL chip is what would show it.
     */
    @Test
    fun play_all_queues_the_list_a_row_tap_queues() {
        val screen = source(screenPath)
        assertEquals(1, count(screen, "val sorted ="))
        assertEquals(1, count(screen, "onPlayAll(sorted)"))
        assertEquals(1, count(screen, "onSongTap(song, sorted)"))

        val main = stripped(mainPath)
        val starts = mapOf(
            "private fun RootedDetailRoute(" to listOf("startQueuePlayback(tracks)"),
            "private fun PlaylistDetailRoute(" to listOf("startBitPerfectPlayback(tracks)", "startQueuePlayback(tracks)"),
        )
        starts.forEach { (signature, startCalls) ->
            val playAll = fold(lambdaBody(routeBody(main, signature), "onPlayAll = {"))
            assertTrue("$signature Play All maps the list it is handed", playAll.contains("playlistSongs.map { it.toPlaybackRequest() }"))
            startCalls.forEach { assertTrue("$signature Play All must call $it", playAll.contains(it)) }
            listOf("playOrder", "resolvedSongs", "members").forEach {
                assertTrue("$signature Play All must not name $it", !Regex("\\b$it\\b").containsMatchIn(playAll))
            }
        }
    }

    /**
     * TA1: Reads `MainActivity.kt` (comments stripped) and asserts the manual route's `onShuffleAll` reads
     *   `resolvedSongs.shuffled()` and the manual playlist card's `onPlayPlaylist` reads `playlist.songIds.mapNotNull`.
     * TA2: Shuffle on a playlist's page and Play on its card in the list still start from the authored order, as they
     *   did before Play All followed the page.
     * TA3: Preserves I-KO-7 of the Rite of the Kept Order (G2) and L7 (Shuffle All and the cards are outside the
     *   Regent's word). Catches the mutation that points either wire at the page's shown list or another derivation.
     */
    @Test
    fun shuffle_and_the_manual_card_keep_the_authored_order() {
        val main = stripped(mainPath)
        val manual = routeBody(main, "private fun PlaylistDetailRoute(")
        assertTrue(fold(lambdaBody(manual, "onShuffleAll = {")).contains("resolvedSongs.shuffled()"))
        val playlists = routeBody(main, "private fun PlaylistsRoute(")
        assertTrue(fold(lambdaBody(playlists, "onPlayPlaylist = { playlist ->")).contains("playlist.songIds.mapNotNull"))
    }
}
