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

package com.voxmachinaaudio.player.data.rooted

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-grep doctrine pins for the Rite of the Rooted Scroll, G1 (pure JVM, no Android Context; the
 * idiom of `FullRescanFiresEnrichmentSourceGrepTest`). Each pins a wiring fact that no behavioural test
 * on the data layer can see, because the fact is WHICH store a distant function clears or WHICH feed a
 * ViewModel property reads.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each
 * test carries its own block.
 */
class RootedScrollDoctrineGrepTest {

    /**
     * TA1: Reads `VoxMachinaApplication.kt` and asserts the granted-tree reconcile's clear is applied to
     *   `playlistDataStore` and that the file names no Rooted Scroll type, store or DataStore file; reads
     *   every main source file and asserts the string `rooted_scrolls` appears only in
     *   `RootedScrollStore.kt`.
     * TA2: After a library-root change (or a restore) that wipes the playlists, the listener's scrolls
     *   are still there: a folder rule carries no song ids, so there is nothing stale to clear, and the
     *   Engine never discards it.
     * TA3: Preserves Rooted Scroll §5.2 ("the granted-tree reconcile clears `playlistDataStore` only",
     *   `VoxMachinaApplication.kt:298`), the benefit recorded in §1 (a path-keyed rule survives a re-key), and
     *   `library_charter.md` §II.3 (the Engine never silently removes the listener's playlist data).
     */
    @Test
    fun the_granted_tree_reconcile_clears_playlistDataStore_only_and_never_the_scrolls() {
        val crashLogger = source("VoxMachinaApplication.kt")
        assertTrue(
            "the reconcile must clear the playlists store",
            crashLogger.contains("appCtx.playlistDataStore.edit { it.clear() }"),
        )
        for (forbidden in listOf("rooted_scrolls", "RootedScroll", "rootedScroll")) {
            assertFalse(
                "VoxMachinaApplication.kt must never name the scrolls' store (`$forbidden`): the reconcile clears playlistDataStore only",
                crashLogger.contains(forbidden),
            )
        }

        val naming = mainSources().filter { it.readText().contains("rooted_scrolls") }.map { it.name }
        assertEquals("only the store may name the scrolls' DataStore file", listOf("RootedScrollStore.kt"), naming)
    }

    /**
     * TA1: Reads the four `data/rooted` sources and asserts none names the playlists store, the playlist
     *   repository or its stored key; asserts the store file names its own DataStore.
     * TA2: Adding a Rooted Scroll can never damage or rewrite a listener's manual playlists, on this build
     *   or an older one.
     * TA3: Preserves I3 (the `playlists` DataStore, its parser and its writer are byte-for-byte unchanged)
     *   and I7 (a build without this rite never opens `rooted_scrolls`; this rite never opens `playlists`).
     */
    @Test
    fun the_rooted_package_never_touches_the_playlists_store() {
        val rooted = File(sourceRoot(), "data/rooted").listFiles { f -> f.extension == "kt" }!!
        assertTrue(rooted.size >= 4)
        for (file in rooted) {
            val code = codeOf(file)
            for (forbidden in listOf("playlistDataStore", "PlaylistRepository", "manual_playlists", "\"playlists\"")) {
                assertFalse("${file.name} must not reference `$forbidden` in code (I3)", code.contains(forbidden))
            }
        }
        assertTrue(File(sourceRoot(), "data/rooted/RootedScrollStore.kt").readText().contains("name = \"rooted_scrolls\""))
    }

    /**
     * TA1: Extracts the `rootedScrolls` property declaration from `PlaybackViewModel.kt` (up to its
     *   `stateIn`) and asserts it reads `allSongsUnfiltered` and names neither `libraryFeed` nor the
     *   hide-filtered `_filteredSongs`; asserts the `data/rooted` sources name neither.
     * TA2: Turning the duplicate-collapsing toggle on, or unplugging a drive, never removes a track from a
     *   scroll: the folder's contents are what is on disk, and an absent drive's tracks are listed, not lost.
     * TA3: Preserves Rooted Scroll §5.3 and I11 ("Feed: `allSongsUnfiltered`. Never `libraryFeed`"): a
     *   scroll's members are PHYSICAL files, so the logical-view toggle and the unreachable-root hide filter
     *   (LR6) cannot change what a scroll holds.
     */
    @Test
    fun the_rooted_derivation_reads_allSongsUnfiltered_never_libraryFeed() {
        val viewModel = source("ui/viewmodel/PlaybackViewModel.kt")
        val start = viewModel.indexOf("val rootedScrolls: StateFlow<RootedScrolls>")
        check(start >= 0) { "`rootedScrolls` declaration not found in PlaybackViewModel.kt — renamed or removed." }
        val end = viewModel.indexOf(".stateIn(", start)
        check(end > start) { "`rootedScrolls` has no stateIn — shape changed." }
        val declaration = viewModel.substring(start, end)

        assertTrue("the derivation must read allSongsUnfiltered", declaration.contains("allSongsUnfiltered"))
        for (forbidden in listOf("libraryFeed", "_filteredSongs", "filteredSongs")) {
            assertFalse("the derivation must not read `$forbidden`", declaration.contains(forbidden))
        }

        for (file in File(sourceRoot(), "data/rooted").listFiles { f -> f.extension == "kt" }!!) {
            assertFalse("${file.name} must not read libraryFeed in code", codeOf(file).contains("libraryFeed"))
        }
    }

    /**
     * TA1: Extracts the transform of the `rootedScrolls` declaration (the lambda after the combine's
     *   inputs, trailing comments stripped) and asserts the order of its reads: `_librarySongsReady.value`
     *   first, then `allSongsUnfiltered.value`, then `_librarySongsReady.value` again.
     * TA2: During a Force Rescan a scroll never shows the half-rebuilt library as its members: a card that
     *   reads Pending stays Pending until the library is whole, and never flashes a short member list.
     * TA3: Preserves the consumer read order of Rooted Scroll §5.8 and the library collector's write order (`startLibraryCollector` drops
     *   `ready` BEFORE writing an in-window list and writes a trusted list BEFORE raising `ready`): only the
     *   opposite read order (trust, then list, then trust) can never pair a trusted `ready` with an older
     *   in-window list. The pin is the cure's wiring, which no behavioural test can order deterministically.
     */
    @Test
    fun the_rooted_transform_reads_the_trust_flag_before_the_list_and_again_after_it() {
        val viewModel = source("ui/viewmodel/PlaybackViewModel.kt")
        val start = viewModel.indexOf("val rootedScrolls: StateFlow<RootedScrolls>")
        check(start >= 0) { "`rootedScrolls` declaration not found in PlaybackViewModel.kt — renamed or removed." }
        val end = viewModel.indexOf(".stateIn(", start)
        check(end > start) { "`rootedScrolls` has no stateIn — shape changed." }
        val declaration = viewModel.substring(start, end)
        val arrow = declaration.indexOf("rules, _, _, _, _ ->")
        check(arrow >= 0) { "the `rootedScrolls` transform lambda was not found — shape changed." }
        val transform = declaration.substring(arrow).lines().joinToString("\n") { it.substringBefore("//") }

        val trustFirst = transform.indexOf("_librarySongsReady.value")
        val listRead = transform.indexOf("allSongsUnfiltered.value")
        val trustLast = transform.lastIndexOf("_librarySongsReady.value")
        assertTrue("the transform must read the list from `.value`", listRead >= 0)
        assertTrue("the trust flag must be read before the list", trustFirst in 0 until listRead)
        assertTrue("the trust flag must be read again after the list", trustLast > listRead)
    }

    /**
     * TA1: Reads `PlaybackViewModel.kt` and asserts: the field `rootedScrollStore` is assigned exactly once,
     *   in the binder `bindRootedScrollStore`; the collector `observeRootedScrolls` is started only from that
     *   binder; `bindService` hands the binder a production `RootedScrollStore(context)`; and the test seam
     *   `bindRootedScrollStoreForTest` reaches the same binder.
     * TA2: On a real phone the scrolls come from their own store the moment the Engine starts; a refactor
     *   that bound the store only in tests, or in a second place that could drift, would leave the Playlists
     *   tab permanently pending.
     * TA3: Preserves Rooted Scroll §5.8 (the rule collector is started once in the service-bind init: one
     *   binder, called by `bindService` and the test seam alike; the "bindService wire" of the §9 G1-close
     *   mutation ledger).
     */
    @Test
    fun bindService_hands_a_production_store_to_the_one_binder() {
        val viewModel = source("ui/viewmodel/PlaybackViewModel.kt")

        assertEquals("the store field is assigned in one place", 1, Regex("""rootedScrollStore = """).findAll(viewModel).count())
        val binder = functionBody(viewModel, "private fun bindRootedScrollStore(")
        assertTrue("the one assignment is inside the binder", binder.contains("rootedScrollStore = store"))
        assertTrue("the binder starts the collector", binder.contains("observeRootedScrolls(store)"))
        assertEquals(
            "the collector is defined once and started once (from the binder)",
            2,
            Regex("""observeRootedScrolls\(""").findAll(viewModel).count(),
        )

        val bindServiceAt = viewModel.indexOf("fun bindService(")
        val callAt = viewModel.indexOf("bindRootedScrollStore(RootedScrollStore(context))")
        check(bindServiceAt >= 0) { "`bindService` not found in PlaybackViewModel.kt — renamed or removed." }
        assertTrue("bindService must call the binder with a production store", callAt > bindServiceAt)
        val between = viewModel.substring(bindServiceAt + 1, callAt)
        assertFalse(
            "the call must sit inside bindService, not in a later member",
            Regex("""\r?\n    (?:internal |private |public )?(?:suspend )?fun """).containsMatchIn(between),
        )

        assertTrue(
            "the test seam reaches the same binder",
            functionBody(viewModel, "internal fun bindRootedScrollStoreForTest(").contains("bindRootedScrollStore(store)"),
        )
    }

    // ---- helpers: the source-file walk of the other grep tests ----

    private fun sourceRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (rel in listOf(
                "app/src/main/java/com/voxmachinaaudio/player",
                "src/main/java/com/voxmachinaaudio/player",
            )) {
                val candidate = File(dir, rel)
                if (candidate.isDirectory) return candidate
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("main source root not found from CWD=${System.getProperty("user.dir")}")
    }

    private fun source(relative: String): String = File(sourceRoot(), relative).readText()

    /** The body of the function whose declaration starts with [anchor], by brace counting from its first brace. */
    private fun functionBody(source: String, anchor: String): String {
        val at = source.indexOf(anchor)
        check(at >= 0) { "`$anchor` not found in PlaybackViewModel.kt — renamed or removed." }
        val open = source.indexOf('{', at)
        var depth = 0
        for (i in open until source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return source.substring(open, i + 1)
            }
        }
        throw IllegalStateException("unbalanced braces after `$anchor`")
    }

    /** The file's text with its comment and KDoc lines removed: what the compiler sees, roughly. */
    private fun codeOf(file: File): String =
        file.readLines()
            .filterNot { line -> line.trimStart().let { it.startsWith("*") || it.startsWith("//") || it.startsWith("/*") } }
            .joinToString("\n")

    private fun mainSources(): List<File> = sourceRoot().walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
}
