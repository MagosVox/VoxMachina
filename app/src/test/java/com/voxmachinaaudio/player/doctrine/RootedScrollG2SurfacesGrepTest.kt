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

import com.voxmachinaaudio.player.ui.viewmodel.RootedScrollTexts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level pins on the Rite of the Rooted Scroll's G2 surfaces: the wires no JVM test can run, because there
 * is no JVM Compose harness (the house substitute is a structural grep, as [BorneScrollG2WiringGrepTest]). The
 * pure decisions behind them are attested by `RootedPickerModelTest`, `RootedRouteTest`, `RootedExportTest`,
 * `RootedCreateFlowTest` and `RootedScrollTextsTest`; the looks by the screenshot previews. What none of those see
 * is whether the REAL host wires them: the BIT-PERFECT detail untouched (I12), the picker hoisted once and shared by
 * both hosts (FG-4), the one export input (FG-2), the one write path for Keep (I8), and the copy kept in one object.
 * Attestation charter: `Doctrine/test_attestation_charter.md`. Rite document:
 * `memory/completed/campaign_rite_of_the_rooted_scroll.md` section 5, section 7 G2.
 */
class RootedScrollG2SurfacesGrepTest {

    private val projectRoot: File by lazy { File(System.getProperty("user.dir") ?: ".").parentFile ?: File(".") }
    private val pkg = "app/src/main/java/com/voxmachinaaudio/player"

    private fun source(relative: String): String =
        File(projectRoot, "$pkg/$relative").readText().replace("\r\n", "\n")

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

    /** The text of the first CALL (not a `fun` declaration) of [needle], through its balanced closing parenthesis. */
    private fun callBlock(source: String, needle: String): String {
        var start = source.indexOf(needle)
        while (start >= 0 && source.substring(0, start).endsWith("fun ")) start = source.indexOf(needle, start + 1)
        assertTrue("$needle must be called", start >= 0)
        var i = source.indexOf('(', start)
        var depth = 0
        while (i < source.length) {
            val c = source[i]
            when {
                source.startsWith("\"\"\"", i) -> i = source.indexOf("\"\"\"", i + 3).let { if (it < 0) source.length else it + 3 }
                c == '"' || c == '\'' -> {
                    i++
                    while (i < source.length && source[i] != c) { if (source[i] == '\\') i++; i++ }
                    i++
                }
                c == '(' -> { depth++; i++ }
                c == ')' -> { depth--; if (depth == 0) return source.substring(start, i + 1); i++ }
                else -> i++
            }
        }
        error("$needle has no closing parenthesis")
    }

    /** The text of the brace-balanced lambda that opens at [header] (for example `onPlayAll = {`), braces included. */
    private fun lambdaBody(source: String, header: String): String {
        val start = source.indexOf(header)
        assertTrue("$header must exist", start >= 0)
        assertEquals("$header must be unique in its scope", start, source.lastIndexOf(header))
        var i = source.indexOf('{', start)
        val begin = i
        var depth = 0
        while (i < source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return source.substring(begin, i + 1) }
            }
            i++
        }
        error("$header has no closing brace")
    }

    /**
     * The body of the function that starts at [signature], up to the first line after it that closes at the
     * signature's own indentation (a lone `}` at the column the `fun` stands in).
     */
    private fun functionBody(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("$signature must exist", start >= 0)
        val lineStart = source.lastIndexOf('\n', start) + 1
        val indent = source.substring(lineStart, start).takeWhile { it == ' ' }
        val end = source.indexOf("\n$indent}\n", start)
        assertTrue("$signature must end", end > start)
        return source.substring(start, end)
    }

    /**
     * TA1: Reads `MainActivity.kt` and takes the BIT-PERFECT/manual `PlaylistDetailRoute`'s one `PlaylistDetailScreen(`
     *   call; asserts it names none of the folder playlist's additive parameters (`overflowItems`, `onOrderSettled`,
     *   `reorderBusy`, `folderOrder`, `emptyText`, `emptyActionLabel`, `onEmptyAction`,
     *   `statusNotice`, `unavailableMembers`, `onRenameAwaited`, `deviceInfoMarquee`);
     *   and that the folder playlist's own route is a separate function whose call passes `isBitPerfect = false`
     *   and `deviceInfoMarquee = true`.
     * TA2: The Bit-Perfect playlist's page is exactly what it was: a folder playlist's features reach it by no
     *   argument, so no folder-playlist change can alter the page the fidelity-minded listener opens. A folder
     *   playlist's long folder path runs on one line that scrolls sideways, and never stacks above the list. The one
     *   exception is the opening chip: this page now opens on the chip the listener last tapped (Rite of the Kept
     *   Order, F-KO-2 and F-KO-3 (a)), so `initialSortMode` is no longer forbidden here, and its Play All queues
     *   the order the page shows (F-KO-4); `RootedScrollKeptOrderGrepTest` pins both wires.
     * TA3: Preserves I12 as amended by the Rite of the Kept Order (the BIT-PERFECT detail is unchanged but for its
     *   opening chip and the order its Play All queues; proven by the pre-change golden `PlaylistDetailBitPerfectReferencePreviews`, which passes no
     *   remembered chip) and "disturb nothing that works"; and the Rooted Scroll
     *   device-leg amendment of 2026-10-29 (§9.x: the rule line marquees, never cut).
     */
    @Test
    fun `the bit-perfect and manual detail route passes none of the folder playlist's parameters`() {
        val main = stripComments(source("MainActivity.kt"))
        val route = functionBody(main, "private fun PlaylistDetailRoute(")
        val call = callBlock(route, "PlaylistDetailScreen(")
        val additive = listOf(
            "overflowItems", "onOrderSettled", "reorderBusy", "folderOrder", "emptyText", "emptyActionLabel",
            "onEmptyAction",
            "statusNotice", "unavailableMembers", "onRenameAwaited", "deviceInfoMarquee",
        )
        additive.forEach { assertFalse("the manual/BIT-PERFECT call must not pass `$it`", Regex("""\b$it\b""").containsMatchIn(call)) }
        assertEquals("one detail screen call in the manual route", 1, count(route, "PlaylistDetailScreen("))

        val rooted = functionBody(main, "private fun RootedDetailRoute(")
        assertTrue(callBlock(rooted, "PlaylistDetailScreen(").contains("isBitPerfect = false,"))
        assertTrue("the folder playlist's rule line marquees", callBlock(rooted, "PlaylistDetailScreen(").contains("deviceInfoMarquee = true,"))
        assertTrue("the folder playlist's route is its own function", rooted != route)
    }

    /**
     * TA1: Reads `MainActivity.kt` and asserts `rememberRootedFlowState()` is called exactly once, in the host that
     *   holds the export selection; that `PlaylistsRoute`, `PlaylistsNarrowNav` and `PlaylistPaneDetailRoute` take a
     *   `rootedFlow: RootedFlowState` parameter and no second state is made; that the picker and the create dialog are
     *   composed in `PlaylistsRoute` only, the picker behind `rootedFlow.pickerOpen` and the dialog behind
     *   `rootedFlow.chosenFolder`.
     * TA2: The folder picker is one layer shared by the one-pane and the two-pane layouts; rotating the phone or
     *   switching layout keeps the listener where they were, and there is never a second picker or dialog.
     * TA3: Preserves FG-4 (the picker is a host-hoisted layer, state hoisted beside the export selection) and
     *   Ergonomicus ruling 2.
     */
    @Test
    fun `the make-a-folder-playlist flow is hoisted once and composed in the Playlists route only`() {
        val main = stripComments(source("MainActivity.kt"))
        assertEquals("one saved flow state", 1, count(main, "rememberRootedFlowState()"))
        for (sig in listOf("private fun PlaylistsRoute(", "private fun PlaylistsNarrowNav(", "private fun PlaylistPaneDetailRoute(")) {
            val head = main.substring(main.indexOf(sig), main.indexOf(")", main.indexOf("rootedFlow", main.indexOf(sig))))
            assertTrue("$sig takes the shared flow state", head.contains("rootedFlow: RootedFlowState"))
        }
        assertEquals("one picker composition", 1, count(main, "RootedFolderPickerScreen("))
        assertEquals("one create dialog composition", 1, count(main, "RootedCreateDialog("))
        val route = functionBody(main, "private fun PlaylistsRoute(")
        assertTrue(Regex("""if \(rootedFlow\.pickerOpen\) \{\s*RootedFolderPickerScreen\(""").containsMatchIn(route))
        assertTrue(Regex("""rootedFlow\.chosenFolder\?\.let \{ folder ->\s*RootedCreateDialog\(""").containsMatchIn(route))
    }

    /**
     * TA1: Reads `MainActivity.kt` and `PlaylistListScreen.kt` and asserts the host's selectable ids come from
     *   `RootedExport.exportable(...)`, the prune is gated by `RootedExport.pruneGateOpen(...)` (the export gate plus the
     *   current views; the export itself stays behind `exportGateOpen()`), the list screen builds its
     *   selectable set from the same `RootedExport.exportable(...)`, and `PlaybackViewModel.exportPlaylists` takes its
     *   input from `exportablePlaylists()` behind `exportGateOpen()`.
     * TA2: What the listener can choose to export is exactly what an export writes, folder playlists with tracks
     *   included, and a chosen folder playlist that has since lost its tracks is counted as no longer existing.
     * TA3: Preserves FG-2 (the amended export gate, and the prune gate that adds the current views; Senioris ruling on
     *   the prune race) and section 5.6 (one export input).
     */
    @Test
    fun `the host, the list and the view model build the export input through one function`() {
        val main = source("MainActivity.kt")
        assertTrue(main.contains("RootedExport.exportable(manualPlaylists, rootedScrolls, rootedUnreadable).map { it.id }"))
        assertTrue(main.contains("RootedExport.pruneGateOpen(manualLoaded, rootedLoaded, rootedUnreadable, songsLoaded, rootedScrolls)"))
        assertFalse("the host no longer prunes behind the bare export gate", main.contains("RootedExport.gateOpen("))
        val list = source("ui/screens/PlaylistListScreen.kt")
        assertTrue(list.contains("RootedExport.exportable(manualPlaylists, rootedScrolls, rootedUnreadable)"))
        val vm = stripComments(source("ui/viewmodel/PlaybackViewModel.kt"))
        assertTrue(vm.contains("RootedExport.exportable(_manualPlaylists.value, rootedScrolls.value, _rootedScrollsUnreadable.value)"))
        val export = functionBody(vm, "fun exportPlaylists(")
        assertTrue(export.contains("!exportGateOpen()"))
        assertTrue(export.contains("exportablePlaylists().filter { it.id in wanted }"))
        assertFalse("the manual list alone is no longer the export input", export.contains("_manualPlaylists.value.filter"))
    }

    /**
     * TA1: Reads `PlaybackViewModel.kt` and asserts `keepRootedScroll` writes through `repo.importPlaylist(` and no
     *   other repository write (`createPlaylist`, `addSongs`, `renamePlaylist`), and that nothing in `data/rooted`
     *   or the new screens calls `importPlaylist`.
     * TA2: "Keep a copy as a playlist" makes an ordinary playlist through the one path every imported playlist takes,
     *   so it is named, numbered and stored like any other, and the folder playlist itself is never changed by it.
     * TA3: Preserves I8 (Keep only via `importPlaylist`) and I3 (the rooted package never opens the playlists store).
     */
    @Test
    fun `keeping a copy writes through importPlaylist alone`() {
        val vm = stripComments(source("ui/viewmodel/PlaybackViewModel.kt"))
        val keep = functionBody(vm, "fun keepRootedScroll(")
        assertTrue(keep.contains("repo.importPlaylist("))
        listOf("createPlaylist(", "addSongs(", "renamePlaylist(", "deletePlaylist(").forEach {
            assertFalse("keepRootedScroll must not call `$it`", keep.contains(it))
        }
        val screens = listOf(
            "ui/screens/RootedFolderPickerScreen.kt", "ui/screens/RootedCreateDialog.kt", "ui/screens/RootedFlowState.kt",
            "data/rooted/RootedPickerModel.kt", "data/rooted/RootedRoute.kt", "data/rooted/RootedDisplayPath.kt",
        )
        screens.forEach { assertFalse("$it must not write a playlist", stripComments(source(it)).contains("importPlaylist(")) }
    }

    /**
     * TA1: Reflects over EVERY string constant of `RootedScrollTexts` and reads the folder playlist's own screens
     *   (`RootedFolderPickerScreen.kt`, `RootedCreateDialog.kt`) and the places that show a folder playlist
     *   (`PlaylistListScreen.kt`, `PlaylistDetailScreen.kt`, `MainActivity.kt`); asserts that none of those files writes
     *   any of those constants' values as a string literal, and that the picker and the dialog name `RootedScrollTexts`.
     *   The two generic one-word values (`Folder`, `Navigate up`) are scanned in the picker and the dialog only, where
     *   they were moved from; elsewhere the same words are other controls' own labels.
     * TA2: A ruled constant cannot be re-typed (and then drift) in the picker, the dialog, the card, the page or the
     *   host: the words the listener reads for a label, a heading or a fixed sentence are the object's. This test does
     *   NOT prove that every sentence of the folder playlists' copy is in the object: a TEMPLATE (a sentence with a
     *   name or a count in it) is not a constant and is not scanned here; the object itself is pinned word for word by
     *   `RootedScrollTextsTest`.
     * TA3: Preserves Linguistica section 0 ("the Compose layer carries no copy of its own") after the
     *   `TransferSummaryTexts` precedent, for the constants. Catches the mutation that types a ruled constant into a
     *   screen as a literal.
     */
    @Test
    fun `no ruled constant of RootedScrollTexts is retyped as a literal in the screens or the host`() {
        val generic = setOf(RootedScrollTexts.FOLDER_A11Y, RootedScrollTexts.NAVIGATE_UP)
        val constants = RootedScrollTexts::class.java.fields
            .filter { java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == String::class.java }
            .map { it.get(null) as String }
        assertTrue("the object has its constants", constants.size >= 30)
        listOf("ui/screens/RootedFolderPickerScreen.kt", "ui/screens/RootedCreateDialog.kt").forEach { file ->
            val code = stripComments(source(file))
            assertTrue("$file reads its copy from RootedScrollTexts", code.contains("RootedScrollTexts."))
            constants.forEach { assertFalse("$file holds the literal \"$it\"", code.contains("\"$it\"")) }
        }
        listOf("ui/screens/PlaylistListScreen.kt", "ui/screens/PlaylistDetailScreen.kt", "MainActivity.kt").forEach { file ->
            val code = stripComments(source(file))
            (constants - generic).forEach { assertFalse("$file holds the literal \"$it\"", code.contains("\"$it\"")) }
        }
    }

    /**
     * TA1: Reads `FolderListRow.kt`, `FingerprintScopeScreen.kt` and `RootedFolderPickerScreen.kt`; asserts the shared
     *   row is declared once, both screens compose it, and neither re-declares a private folder row of its own.
     * TA2: The Elected Ground's folder rows and the picker's look and act alike because they are one row; a fix to
     *   one is a fix to both.
     * TA3: Preserves the Reliquary's reuse rule ("mirror X" means reuse the forged mechanism) and the Elected Ground's
     *   unchanged look (its tablet golden `FingerprintScopeTablet` is byte-identical).
     */
    @Test
    fun `the picker and the Elected Ground share one folder row`() {
        val row = stripComments(source("ui/components/FolderListRow.kt"))
        assertEquals(1, count(row, "fun FolderListRow("))
        listOf("ui/screens/enrichment/FingerprintScopeScreen.kt", "ui/screens/RootedFolderPickerScreen.kt").forEach { file ->
            val code = stripComments(source(file))
            assertTrue("$file composes the shared row", code.contains("FolderListRow("))
            assertFalse("$file declares its own FolderListRow", code.contains("fun FolderListRow("))
        }
    }

    /**
     * TA1: Reads `FolderNavRow.kt`, `FingerprintScopeScreen.kt` and `RootedFolderPickerScreen.kt`; asserts the shared
     *   navigation row is declared once, both screens compose it, and neither re-builds the row (neither calls
     *   `FolderBreadcrumb(` itself, nor draws the up chevron).
     * TA2: The Elected Ground's up chevron, breadcrumb and divider and the picker's look and act alike because they
     *   are one row; a fix to one is a fix to both.
     * TA3: Preserves the Reliquary's reuse rule ("mirror X" means reuse the forged mechanism) and the Elected Ground's
     *   unchanged look (its goldens do not move). Catches the mutation that inlines the row back into either screen.
     */
    @Test
    fun `the picker and the Elected Ground share one navigation row`() {
        val row = stripComments(source("ui/components/FolderNavRow.kt"))
        assertEquals(1, count(row, "fun FolderNavRow("))
        listOf("ui/screens/enrichment/FingerprintScopeScreen.kt", "ui/screens/RootedFolderPickerScreen.kt").forEach { file ->
            val code = stripComments(source(file))
            assertTrue("$file composes the shared row", code.contains("FolderNavRow("))
            assertFalse("$file builds the breadcrumb itself", code.contains("FolderBreadcrumb("))
            assertFalse("$file draws its own up chevron", code.contains("NavigateBefore"))
        }
    }

    /**
     * TA1: Reads every app source; asserts the public `unreachableSongIds` flow and the surfaces' own
     *   `unreachableSongIds` parameters exist nowhere, that the Playlists tab's list screen and the rooted detail route
     *   read `.unavailable` off the view, that the one `settled` producer (`RootedPickerModel.settled(`) is called by
     *   the ViewModel's views transform and by the host, and that no screen or host maps a typed store result to its
     *   text by hand (`RootedScrollTexts.refusalOf(` serves the host's edit, delete and rename, and the create dialog).
     * TA2: A folder playlist's card ("N unavailable"), its page (the unavailable rows) and the amber glyph read one
     *   marker, derived with the views; a switch change, a rename, a delete and a create each say the one sentence for a
     *   given result; "settled" means one thing to the views and to the picker.
     * TA3: Preserves the close wave's Reductor rulings (P2-4, P2-7 a and c) and Linguistica section 0. Catches the
     *   mutation that re-adds a second unreachable flow for Compose to intersect, hand-writes a result's text in the
     *   host, or gives the views' transform a settled expression of its own.
     */
    @Test
    fun `one marker, one settled producer and one result mapping serve the surfaces`() {
        val sources = mainSources().associate { it.name to stripComments(it.readText().replace("\r\n", "\n")) }
        sources.forEach { (name, code) ->
            assertFalse("$name names the retired public flow", Regex("""(?<!_)\bunreachableSongIds\b""").containsMatchIn(code))
        }
        assertTrue(sources.getValue("PlaylistListScreen.kt").contains("view?.unavailable"))
        val detail = functionBody(sources.getValue("MainActivity.kt"), "private fun RootedDetailRoute(")
        assertTrue(detail.contains("view?.unavailable"))
        val vm = sources.getValue("PlaybackViewModel.kt")
        assertTrue(vm.contains("RootedPickerModel.settled(trusted, _libraryScanCompleted.value, _isScanning.value)"))
        assertTrue(sources.getValue("MainActivity.kt").contains("RootedPickerModel.settled(songsLoaded, scanCompleted, isScanning)"))
        assertEquals("the one boolean expression lives in the pure producer", 1, count(sources.getValue("RootedPickerModel.kt"), "librarySongsReady && scanCompleted && !isScanning"))
        val main = sources.getValue("MainActivity.kt")
        assertTrue("host maps results through the one mapping", count(main, "RootedScrollTexts.refusalOf(") >= 3)
        assertTrue(sources.getValue("RootedCreateDialog.kt").contains("RootedScrollTexts.refusalOf(result, forCreate = true)"))
        listOf("STORE_FAILED_CHANGE", "NOT_FOUND", "STORE_FAILED_CREATE").forEach { constant ->
            sources.forEach { (name, code) ->
                if (name != "RootedScrollTexts.kt") assertFalse("$name hand-maps a result to $constant", code.contains("RootedScrollTexts.$constant"))
            }
        }
    }

    private fun mainSources(): List<File> =
        File(projectRoot, pkg).walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    /**
     * TA1: Reads the rooted detail route of `MainActivity.kt` and asserts it reads `rootedFlow.justCreated` and hands that
     *   very value to `RootedRouteResolution.resolve(...)` in the position the function names `justCreated`.
     * TA2: A playlist the listener has just made opens on its own page even before the rule list shows it, instead of
     *   bouncing them back to the list; the pure resolution is attested in `RootedRouteTest`, and this pin is the wire
     *   that gives it the carried rule.
     * TA3: Preserves Ergonomicus ruling 1 (the missing-rule rule) and FG-4 (the carried copy). Catches the mutation that
     *   passes null (or any other value) for `justCreated`.
     */
    @Test
    fun `the rooted detail route hands the carried rule to the resolution`() {
        val main = stripComments(source("MainActivity.kt"))
        val route = functionBody(main, "private fun RootedDetailRoute(")
        assertTrue(route.contains("val justCreated = rootedFlow.justCreated"))
        assertTrue(
            route.contains("RootedRouteResolution.resolve(scrollId, rules, loaded, unreadable, justCreated, scrolls)"),
        )
    }

    /**
     * TA1: Reads every call of `AddToPlaylistPickerWithPrompt(` in `MainActivity.kt` (five sites: the Library pane in
     *   the two-pane shell and four route-level pickers) and asserts each passes `playlists =` a list that is the view
     *   model's `manualPlaylists` (named `manualPlaylists` or `libraryPaneManualPlaylists`, each collected from
     *   `playbackVm.manualPlaylists` or `viewModel.manualPlaylists`), that no call block and not the picker's own body
     *   mentions a folder playlist, and that the `PlaylistRepository` playlists are the only list type it takes.
     * TA2: "Add to playlist" still offers the listener's own playlists only; a folder playlist (which follows its folder
     *   and cannot be added to) never appears in that picker, and nothing the folder playlists add can reach it.
     * TA3: Preserves Rooted Scroll G-j (the add-to-playlist pickers are untouched) and I3 (the rooted package never
     *   touches the playlists store). Catches the mutation that feeds a picker the export list or a rooted token.
     */
    @Test
    fun `the add-to-playlist pickers still take the manual playlists and carry no folder playlist`() {
        val main = stripComments(source("MainActivity.kt"))
        val calls = Regex("""AddToPlaylistPickerWithPrompt\(""").findAll(main).map { it.range.first }
            .filter { !main.substring(0, it).endsWith("fun ") }.toList()
        assertEquals("five call sites", 5, calls.size)
        calls.forEach { start ->
            val block = callBlock(main.substring(start), "AddToPlaylistPickerWithPrompt(")
            assertTrue(
                "a picker passes the manual playlists: $block",
                Regex("""playlists = (manualPlaylists|libraryPaneManualPlaylists),""").containsMatchIn(block),
            )
            assertFalse("a picker call names a folder playlist: $block", block.contains("ooted", ignoreCase = false))
        }
        val declaration = functionBody(main, "private fun AddToPlaylistPickerWithPrompt(")
        assertFalse("the picker's own body names a folder playlist", declaration.contains("ooted"))
        assertTrue(declaration.contains("playlists: List<PlaylistRepository.Playlist>,"))
        assertEquals(
            "each manualPlaylists is the view model's",
            Regex("""val (manualPlaylists|libraryPaneManualPlaylists) by (playbackVm|viewModel)\.manualPlaylists\.collectAsStateWithLifecycle\(\)""")
                .findAll(main).count(),
            Regex("""val (manualPlaylists|libraryPaneManualPlaylists) by """).findAll(main).count(),
        )
    }

    /**
     * TA1: Reads `RootedCreateDialog.kt` and `RootedFlowState.kt`; asserts the dialog takes its initial name from
     *   `rootedCreateInitialName(folder, removableCount, existingNames)` and shows `flow.createName ?: initialName`,
     *   reads the switch from `flow.includeSubfolders`, submits through `flow.submitCreate(`, and holds NO state, scope or
     *   timer of its own (`mutableStateOf`, `rememberSaveable`, `rememberCoroutineScope`, `delay(`); asserts the flow's
     *   switch defaults to `DEFAULT_INCLUDE_SUBFOLDERS`, which is `true`.
     * TA2: The create dialog opens with the folder's free name and the switch ON, and a portrait/landscape swap cannot
     *   reset what the listener typed or cancel the create, because the dialog has nowhere of its own to keep either.
     * TA3: Preserves lock sections 5.1 and 5.4.3 (default ON, the free default name) and the Ergonomicus ruling on the
     *   host swap (Fixup A, C3). Catches the mutation that reverts the prefill to the bare leaf name, gives the dialog
     *   back its own switch (default false) or its own scope.
     */
    @Test
    fun `the create dialog renders the hoisted state and starts on the free name with the switch on`() {
        val dialog = stripComments(source("ui/screens/RootedCreateDialog.kt"))
        assertTrue(dialog.contains("rootedCreateInitialName(folder, removableCount, existingNames)"))
        assertTrue(dialog.contains("controlledName = flow.createName ?: initialName,"))
        assertTrue(dialog.contains("val includeSubfolders = flow.includeSubfolders"))
        assertTrue(dialog.contains("onConfirm = { name -> flow.submitCreate(name, folder, onCreate) },"))
        listOf("mutableStateOf(", "rememberSaveable", "rememberCoroutineScope", "delay(").forEach {
            assertFalse("the dialog keeps no state, scope or timer of its own: `$it`", dialog.contains(it))
        }
        val flow = stripComments(source("ui/screens/RootedFlowState.kt"))
        assertTrue(flow.contains("includeSubfolders: Boolean = DEFAULT_INCLUDE_SUBFOLDERS,"))
        assertTrue(flow.contains("const val DEFAULT_INCLUDE_SUBFOLDERS = true"))
    }

    /**
     * TA1: Reads every Kotlin source of the app; asserts `INDICATOR_AFTER_MS` is declared once, `delay(400)` appears in
     *   neither `RootedCreateDialog.kt` nor `PlaylistDetailScreen.kt`, and both the rename dialog and the flow state build
     *   an `AwaitedSubmit(`.
     * TA2: The create and the rename wait the same length of time before they show an indicator and share one holder for
     *   busy, indicator and refusal, so the two dialogs cannot drift apart.
     * TA3: Preserves the Reductor ruling on one wait machine (Fixup A, C5). Catches the mutation that re-types the
     *   threshold or the holder in either dialog.
     */
    @Test
    fun `the create and the rename share one wait machine and one threshold`() {
        val all = mainSources().map { stripComments(it.readText().replace("\r\n", "\n")) }
        assertEquals(1, all.sumOf { count(it, "const val INDICATOR_AFTER_MS") })
        assertFalse(stripComments(source("ui/screens/RootedCreateDialog.kt")).contains("delay(400)"))
        val detail = stripComments(source("ui/screens/PlaylistDetailScreen.kt"))
        assertFalse(detail.contains("delay(400)"))
        assertTrue(functionBody(detail, "private fun RenamePlaylistDialog(").contains("AwaitedSubmit("))
        assertTrue(stripComments(source("ui/screens/RootedFlowState.kt")).contains("val create = AwaitedSubmit(scope)"))
    }

    /**
     * TA1: Reads `RootedDisplayPath.removableCountOfRoots(` in every app source; asserts it is called nowhere but
     *   `RootedDisplayPath.kt`; asserts the host computes `RootedDisplayPath.removableCountOf(` in both the Playlists
     *   route and the rooted detail route (over the tree and the rules), passes `removableCount = removableCount` to the
     *   picker, the dialog and the list screen, and that the page takes its rule line from
     *   `RootedScrollTexts.ruleLineOf(` while `ruleLine(` is called nowhere outside the object and the Playlists tab's
     *   list screen builds no rule line at all (the Regent's close-wave ruling: the card shows no folder path).
     * TA2: A volume is named the same way on the picker, the dialog, the list card (in its NoTracks line) and the
     *   playlist's own page, because there is one count and one rule line for all of them; the card carries no path.
     * TA3: Preserves Linguistica section 0 (a path never reads two ways), the Reductor ruling on one recipe (Fixup A,
     *   C4) and the Regent's ruling of 2026-10-29 (the path lives on the detail page only). Catches the mutation that
     *   gives any surface a count or a rule line of its own, or puts the rule line back on the card.
     */
    @Test
    fun `one removable count and one rule line serve every surface`() {
        val sources = mainSources().filter { it.name != "RootedDisplayPath.kt" }.associate { it.name to stripComments(it.readText().replace("\r\n", "\n")) }
        sources.forEach { (name, code) -> assertFalse("$name computes its own count", code.contains("removableCountOfRoots(")) }
        val main = sources.getValue("MainActivity.kt")
        assertEquals(2, count(main, "RootedDisplayPath.removableCountOf("))
        val playlists = functionBody(main, "private fun PlaylistsRoute(")
        assertTrue(playlists.contains("RootedDisplayPath.removableCountOf(rootedTree.orEmpty(), rootedRules.orEmpty())"))
        assertEquals(3, count(playlists, "removableCount = removableCount,"))
        val detail = functionBody(main, "private fun RootedDetailRoute(")
        assertTrue(detail.contains("RootedDisplayPath.removableCountOf(rootedTree.orEmpty(), rules.orEmpty())"))
        assertTrue(detail.contains("RootedScrollTexts.ruleLineOf(it, removableCount)"))
        val listScreen = sources.getValue("PlaylistListScreen.kt")
        assertFalse("the card carries no rule line", listScreen.contains("ruleLineOf("))
        assertFalse("the card has no footer of its own", listScreen.contains("RootedCardFooter") || listScreen.contains("footer ="))
        sources.forEach { (name, code) ->
            if (name != "RootedScrollTexts.kt") assertFalse("$name builds its own rule line", code.contains("RootedScrollTexts.ruleLine("))
        }
    }

    /**
     * TA1: Reads the Playlists route and the rooted detail route of `MainActivity.kt`; asserts both collect
     *   `viewModel.rootedFolderTree` and neither collects `viewModel.folderTree`; asserts the From Folder gate is fed
     *   `treeEmpty = rootedTree?.isEmpty()`, the picker `librarySongsReady = songsLoaded && rootedTree != null`, the
     *   dialog `settled = librarySettled && rootedTree != null`, and the NoTracks variant
     *   `noTracksVariant(view.rule, rootedTree)` (the tree; the rule is the view's, see the pin on the one derivation).
     * TA2: Until the folder tree has really spoken, From Folder is dim with no line, the picker waits, the dialog's count
     *   stays blank and a folder playlist's NoTracks text makes no claim about the tree: an empty seed is never read as
     *   an empty library.
     * TA3: Preserves I4 and the Veritas G2 Fixup A ruling C2 (rooted consumers only; the Library keeps `folderTree`).
     *   Catches the mutation that reads the plain `folderTree` in any of the four places.
     */
    @Test
    fun `the rooted consumers read the folder tree only once it has spoken`() {
        val main = stripComments(source("MainActivity.kt"))
        val playlists = functionBody(main, "private fun PlaylistsRoute(")
        val detail = functionBody(main, "private fun RootedDetailRoute(")
        listOf(playlists, detail).forEach {
            assertTrue(it.contains("viewModel.rootedFolderTree.collectAsStateWithLifecycle()"))
            assertFalse(it.contains("viewModel.folderTree"))
        }
        assertTrue(playlists.contains("treeEmpty = rootedTree?.isEmpty(),"))
        assertTrue(playlists.contains("librarySongsReady = songsLoaded && rootedTree != null,"))
        assertTrue(playlists.contains("settled = librarySettled && rootedTree != null,"))
        assertTrue(detail.contains("RootedPickerModel.noTracksVariant(view.rule, rootedTree)"))
        assertTrue(source("ui/viewmodel/PlaybackViewModel.kt").contains("val folderTree: StateFlow<List<FolderNode>> ="))
    }

    /**
     * TA1: Reads the rooted detail route and the Playlists route of `MainActivity.kt` (comments stripped) and asserts
     *   the detail route declares `val playOrder = remember(view, pending?.ids) {` reading `RootedScrollViews::playOrder`
     *   and, only while a settled order is pending, `RootedOrderSettle.pendingPlayOrder(`,
     *   derives `entryOrder` from it through `RootedScrollViews.orderIds(playOrder)` and hands the page
     *   `entryOrder = entryOrder,`; that its `onShuffleAll` reads `playOrder.shuffled()`, naming no `members` and no
     *   `sortedBy`; and that the card's `onPlayRooted` and `onShuffleRooted` read `RootedScrollViews.playOrder(view)`,
     *   naming no `view.members` and no `sortedBy`.
     * TA2: What Shuffle and the playlist's card in the list hand the queue is the MANUAL order, the listener's own,
     *   through the one funnel. The page's Play All takes the order the page is showing instead; it is pinned in
     *   `RootedScrollKeptOrderGrepTest` (Rite of the Kept Order, G2), not here.
     * TA3: Preserves what stands of I6 (the ONE authored order; Fixup B, the wire the pure seam test cannot see).
     *   Catches the mutation that changes any of the four reads to `members.sortedBy { it.title }`, or the card back
     *   to `view.members`: the expected text is then absent, or the forbidden text present, and the pin fails.
     */
    @Test
    fun `the play and shuffle wires of the page and the card read the one play order`() {
        val main = stripComments(source("MainActivity.kt"))
        val rooted = functionBody(main, "private fun RootedDetailRoute(")
        val playOrderDecl = rooted.substring(rooted.indexOf("val playOrder = remember(view, pending?.ids) {"))
            .substringBefore("val entryOrder")
        assertTrue(playOrderDecl.contains("view?.let(RootedScrollViews::playOrder).orEmpty()"))
        assertTrue(playOrderDecl.contains("if (pending == null) derived else RootedOrderSettle.pendingPlayOrder(derived, pending.ids)"))
        assertTrue(rooted.contains("val entryOrder = remember(playOrder) { RootedScrollViews.orderIds(playOrder) }"))
        assertTrue(callBlock(rooted, "PlaylistDetailScreen(").contains("entryOrder = entryOrder,"))
        val shuffleAll = lambdaBody(rooted, "onShuffleAll = {")
        assertTrue(shuffleAll.contains("playOrder.shuffled()"))

        val playlists = functionBody(main, "private fun PlaylistsRoute(")
        val playCard = lambdaBody(playlists, "onPlayRooted = { view ->")
        val shuffleCard = lambdaBody(playlists, "onShuffleRooted = { view ->")
        assertTrue(playCard.contains("RootedScrollViews.playOrder(view).map {"))
        assertTrue(shuffleCard.contains("RootedScrollViews.playOrder(view).shuffled()"))

        mapOf("page Shuffle" to shuffleAll, "card Play" to playCard, "card Shuffle" to shuffleCard)
            .forEach { (name, body) ->
                assertFalse("$name reads members directly", body.contains("members"))
                assertFalse("$name sorts", body.contains("sortedBy") || body.contains("sorted"))
            }
    }

    /**
     * TA1: Reads the rooted detail route of `MainActivity.kt` (comments stripped); asserts the NoTracks `variant` is
     *   guarded by `view != null` and computed as `RootedPickerModel.noTracksVariant(view.rule, rootedTree)`, never from the
     *   list's `rule`; and that `keepCopy` names the copy from `named.name` where `val named = rule ?: return`, takes its
     *   member ids from `playOrder` (the MANUAL order, the pending order included), and no
     *   longer reads `kept.rule.name`.
     * TA2: A folder playlist that has just been switched to include or exclude its subfolders never shows an empty-page
     *   line (and its Include subfolders action) that belongs to the other setting: the line and the state come from
     *   one derivation. A copy kept from the page is named as the title above it reads.
     * TA3: Preserves Fixup B (the mixed frame; the Keep name) and E8 (the title, rule line and switch read the list's
     *   rule). Catches the mutation that computes the variant from `rule` again, or names the copy from `kept.rule.name`.
     */
    @Test
    fun `the rooted detail route takes the empty-page variant from its view and the Keep name from its list rule`() {
        val main = stripComments(source("MainActivity.kt"))
        val rooted = functionBody(main, "private fun RootedDetailRoute(")
        assertTrue(rooted.contains("val variant = if (view != null && state == RootedDisplayState.NO_TRACKS) {"))
        assertTrue(rooted.contains("RootedPickerModel.noTracksVariant(view.rule, rootedTree)"))
        assertFalse("the variant must not read the list's rule", rooted.contains("noTracksVariant(rule,"))
        val keep = functionBody(rooted, "fun keepCopy() {")
        assertTrue(keep.contains("val named = rule ?: return"))
        assertTrue(keep.contains("name = named.name,"))
        assertTrue(keep.contains("memberIds = playOrder.map { it.id },"))
        assertFalse("the copy is not named from the view's rule", keep.contains("kept.rule.name"))
    }

    /**
     * TA1: Reads the header of the Playlists list screen; asserts it holds exactly one `FlowRow(` whose block holds
     *   exactly two direct pair `Row(`s, the first holding New and From Folder and the second Import and Export, and that
     *   the FlowRow centres its items with the `voxDims.spacerSm` gap.
     * TA2: The four header buttons wrap as two pairs (2 + 2) when the width is too small for one row and are never cut
     *   off; the look at 300 dp is the `HeaderRowNarrow` preview.
     * TA3: Preserves registry.L2 "Header action row: pair-wrap" (the Regent's blessing, re-affirmed 2026-10-29) and "any
     *   content cut-off is a no-go". Catches the mutation that puts the buttons back in one plain Row or regroups the pairs.
     */
    @Test
    fun `the header row is one FlowRow of two fixed pairs`() {
        val list = stripComments(source("ui/screens/PlaylistListScreen.kt"))
        assertEquals("one FlowRow in the list screen", 1, count(list, "FlowRow("))
        val arguments = callBlock(list, "FlowRow(")
        assertTrue(arguments.contains("horizontalArrangement = Arrangement.spacedBy(voxDims.spacerSm, Alignment.CenterHorizontally),"))
        // The FlowRow's content: the trailing lambda that follows its argument list, through its balanced brace.
        val bodyStart = list.indexOf("{", list.indexOf(arguments) + arguments.length)
        var depth = 0
        var bodyEnd = bodyStart
        while (bodyEnd < list.length) {
            if (list[bodyEnd] == '{') depth++
            if (list[bodyEnd] == '}') { depth--; if (depth == 0) break }
            bodyEnd++
        }
        val flow = list.substring(bodyStart, bodyEnd + 1)
        val rows = Regex("""\n {20}(?:if \([^\n]*\) \{\n {24})?Row\(""").findAll(flow).count()
        assertEquals("exactly two pair rows", 2, rows)
        val firstRow = flow.substringBefore("if (onImport != null || onExport != null) {")
        assertTrue(firstRow.contains("HeaderRowButton(\"New\""))
        assertTrue(firstRow.contains("RootedScrollTexts.FROM_FOLDER_LABEL"))
        assertFalse(firstRow.contains("\"Import\""))
        val secondRow = flow.substringAfter("if (onImport != null || onExport != null) {")
        assertTrue(secondRow.contains("HeaderRowButton(\"Import\""))
        assertTrue(secondRow.contains("HeaderRowButton(\"Export\""))
    }

    /**
     * TA1: Reads `PlaylistListScreen.kt` and asserts the manual delete dialog's default body is the shipped sentence,
     *   byte for byte, that the manual call passes no `body =`, and that the folder playlist's call passes
     *   `RootedScrollTexts.deleteBody(rule.name)`. Amended in the Rite of the Arrayed Shelf G3 (the long-press Delete
     *   became a swipe): the manual call is still the one `DeletePlaylistDialog(` after `playlistName = playlist.name,`,
     *   its Confirm is the only place `onDeletePlaylist(playlist)` is called (and `onDeleteRooted(rule)` for the folder
     *   playlist), reached through `confirmDelete`, and the swipe's `onSwiped` only raises the dialog by setting
     *   `playlistToDelete` / `rootedToDelete`.
     * TA2: Deleting a listener's own playlist asks exactly what it always asked ("This cannot be undone."), while deleting
     *   a folder playlist asks the new question that says the folder and its files are not touched; and a swipe alone
     *   deletes nothing: only the dialog's Confirm does.
     * TA3: Preserves "disturb nothing that works" (the shipped manual delete body), Linguistica section 7 and Arrayed
     *   Shelf I-AS-4 ("No gesture deletes a playlist without the dialog's Confirm"). Catches the mutation that edits
     *   the manual body or hands the folder body to the manual call, that calls a delete from the swipe, or that deletes
     *   from the dialog's dismiss.
     */
    @Test
    fun `the manual delete body is the shipped one and the folder playlist passes its own`() {
        val list = source("ui/screens/PlaylistListScreen.kt")
        assertTrue(list.contains("""body: String = "Strike \"${'$'}playlistName\" from the register? This cannot be undone.","""))
        val manualCall = list.substringAfter("DeletePlaylistDialog(\n            playlistName = playlist.name,").substringBefore("onDismiss = { playlistToDelete = null },")
        assertFalse(manualCall.contains("body ="))
        assertTrue(list.contains("body = RootedScrollTexts.deleteBody(rule.name),"))
        assertTrue(manualCall.contains("confirmDelete(shelfKey(ShelfGroup.MANUAL, playlist.id)) { onDeletePlaylist(playlist) }"))
        assertTrue(list.contains("confirmDelete(shelfKey(ShelfGroup.FOLDER, rule.id)) { onDeleteRooted(rule) }"))
        assertEquals("the manual delete is called from the dialog's Confirm alone", 1, count(list, "onDeletePlaylist(playlist)"))
        assertEquals("the folder delete is called from the dialog's Confirm alone", 1, count(list, "onDeleteRooted(rule)"))
        assertTrue(list.contains("onSwiped = { playlistToDelete = playlist },"))
        assertTrue(list.contains("onSwiped = { rootedToDelete = rule },"))
    }

    /**
     * TA1: Reads the rooted detail route; asserts the Keep result opens the copy only through `keptMayOpen(askedId,
     *   currentScrollId, composed)`, the rule is read from `rules?.firstOrNull { it.id == scrollId }`, the sigil is
     *   raised by `rebuildPending || isScanning`, the rename passes `renameDuplicateText = RootedScrollTexts.NAME_TAKEN`,
     *   and every NotFound path tells it through the one mapping `RootedScrollTexts.refusalOf(` (the edit's
     *   `settleEdit` toasts it and leaves the page, the rename routes its NotFound through `settleEdit`, and the
     *   delete in the Playlists route toasts `refusalOf(` of its result).
     * TA2: A Keep answered after the listener has gone elsewhere does not pull them back; the page's title, rule line
     *   and switch follow the rule list, not a derive pass behind it; the cogitating sign shows while a scan runs;
     *   renaming into a taken name says so in the folder playlist's words; a playlist that vanished is told, not
     *   silently left.
     * TA3: Preserves the Veritas G2 Fixup A rulings E1, E3, E4, E7 and E8. Catches the mutation that drops any one of the
     *   five wires. (Keep has no NotFound result in the view model, so its NotFound-equivalent is the guard in E7.)
     */
    @Test
    fun `the rooted detail route guards Keep, reads its rule from the list and tells every NotFound`() {
        val main = stripComments(source("MainActivity.kt"))
        val detail = functionBody(main, "private fun RootedDetailRoute(")
        assertTrue(detail.contains("RootedRouteResolution.keptMayOpen(askedId, currentScrollId, composed)"))
        assertTrue(detail.contains("val rule = rules?.firstOrNull { it.id == scrollId }"))
        assertTrue(detail.contains("rebuildPending = rebuildPending || isScanning,"))
        assertTrue(detail.contains("renameDuplicateText = RootedScrollTexts.NAME_TAKEN,"))
        val settle = functionBody(detail, "fun settleEdit(")
        assertTrue("the edit toasts the mapped text", settle.contains("RootedScrollTexts.refusalOf(result)?.let(::toast)"))
        assertTrue("the edit leaves the page on NotFound", settle.contains("if (result == RootedScrollResult.NotFound) onMissing()"))
        assertTrue(
            "the rename tells NotFound through the same function",
            Regex("""if \(result == RootedScrollResult\.NotFound\) \{\s*settleEdit\(result\)\s*null""").containsMatchIn(detail),
        )
        val playlists = functionBody(main, "private fun PlaylistsRoute(")
        assertTrue(playlists.contains("RootedScrollTexts.refusalOf(viewModel.deleteRootedScroll(rule.id))"))
    }

    // ---- G3: the listener's order (Rite of the Rooted Scroll, section 5.9) ----

    /**
     * TA1: Reads `PlaylistDetailScreen.kt`, `MainActivity.kt` and `PlaybackViewModel.kt` (comments stripped) and asserts:
     *   in the screen's drag-state collect, `settleTracker.onDragState(` stands BEFORE `isDragInProgress = dragging`, is
     *   reached only inside `currentOnOrderSettled?.let {` (so a page with no settle callback builds no id list), and
     *   the settle callback is called only there (the `onMove` lambda never answers the settle, and names
     *   the settle callback exactly once, by any spelling, as `currentOnOrderSettled` in the `!= null` gate, whose whole block is the start
     *   `settleTracker.onMove { localEntryOrder.map { it.songId } }`, `isDragInProgress = true` and `moveTick++`,
     *   standing BEFORE the mirror moves; the tick is written nowhere else); inside the settle callback's block the
     *   collect counts a drag end, `if (!dragging) dragEnds++`, after the settle and before the flag falls, nowhere
     *   else, and the reconcile is `LaunchedEffect(entryOrder, isDragInProgress, dragEnds)`; the handle is `draggableHandle(enabled = !reorderBusy)`, tinted `DisabledDimWhite`
     *   while `reorderBusy`, and `handleEnabled` still requires MANUAL; the rooted route hands the page
     *   `onOrderSettled = ::settleOrder,`, `reorderBusy = RootedOrderSettle.reorderBusy(pending, scrolls, scrollId,
     *   unreadable),` and `folderOrder = folderOrderIds,` and no `onMoveTrack`; `settleOrder` calls the reducer's
     *   `RootedOrderSettle.settle(` and assigns `pendingOrder = step.window` SYNCHRONOUSLY, both BEFORE `scope.launch`,
     *   and only inside the launch hands `viewModel.reorderRootedScroll(scrollId, keys)` to the reducer's
     *   `RootedOrderSettle.answered(pendingOrder, ...)`, assigns its window and tells `answer.told` through `settleEdit`;
     *   a keyless settle tells `if (step.refused) toast(RootedScrollTexts.ORDER_NOT_SAVED)` and returns BEFORE the
     *   pending order is set, and `RootedScrollTexts.ORDER_NOT_SAVED` is named once in all main sources; the window
     *   closes through `RootedOrderSettle.viewTicked(pendingOrder, view, gone = false)` (and `gone = true` on the
     *   missing branch), and the route holds no clock (`delay(` and `ROOTED_VISIBILITY_WAIT_MS` are absent from it);
     *   the view model's `reorderRootedScroll` is `rootedEdit { setOrder(id, visibleKeys) }`, and the route never
     *   touches the store.
     * TA2: Dragging a track in a folder playlist saves once, when the finger lifts, never while it moves; a drag that
     *   cannot be saved is refused in the one typed way and the rows go back; the page holds the order the listener
     *   made from the instant they let go, and the dimmed handles do nothing while a drag could not be saved; and the
     *   playlist can only be saved while the library is settled.
     * TA3: Preserves section 5.9 B.5 (the settle edge is read in the drag-state collect; the guard at settle time;
     *   one awaited, typed write; `settleEdit` reused), F12, F13, I15 and I16, and the coda's E-3a (the start is
     *   taken in `onMove`, under the settle callback, before the mirror moves; the collect watches the move counter
     *   beside the drag state and every move ticks it; the first move raises the drag flag, and every drag end re-runs
     *   the reconcile, so a refused drag's rows go back whatever the frame timing) and E-3b (a refusal at the settle is told). Catches the mutation that moves the settle read out of the collect or into `onMove`,
     *   calls the write from `onMove` (a write per move), builds the id list for a page with no settle callback (the
     *   start capture outside its gate), takes the start after the mirror moves, drops the reducer's guard call, sets the pending order inside
     *   the launch (a frame of the old order between the settle and the pending order), writes without telling a
     *   failure, drops or inverts the refusal's telling, drops the move tick (a conflated drag is lost), drops the
     *   first move's drag flag or the drag-end count, or unkeys the reconcile from it (a refused drag whose flag rose
     *   and fell between compositions keeps its rows under a toast saying it did not), empties the
     *   gate or calls the callback from `onMove` by any spelling, brings back a
     *   timer in the route, or loses the `gone = false` tick. The textual order of the
     *   collect's two statements is pinned as the shape the code states, not as an observable difference: both run
     *   in one uninterrupted step of the collect, so swapping them is an equivalent mutant at runtime and this pin
     *   makes no claim to catch it as a behavioural snap-back. The behaviour itself is attested by
     *   `PlaylistDetailScreenReorderComposeTest` (instrumented) and the pure reducer tests in `RootedOrderSettleTest`;
     *   this pin is the wire the JVM suite cannot run.
     */
    @Test
    fun `the folder playlist reorder is wired from the settle edge to one guarded typed write`() {
        val screen = stripComments(source("ui/screens/PlaylistDetailScreen.kt"))
        val collect = screen.substring(screen.indexOf("snapshotFlow { reorderableState.isAnyItemDragging to moveTick }"))
            .substringBefore("val handleEnabled")
        val letBlock = collect.indexOf("currentOnOrderSettled?.let")
        val track = collect.indexOf("settleTracker.onDragState(")
        assertTrue("the id list is built only when a settle callback exists", letBlock in 0 until track)
        assertTrue(track in 0 until collect.indexOf("isDragInProgress = dragging"))
        assertTrue(collect.contains("?.let(onSettled)"))
        val ends = collect.indexOf("if (!dragging) dragEnds++")
        assertTrue("a folder-page drag end is counted after the settle, before the flag falls", collect.indexOf("?.let(onSettled)") in 0 until ends && ends in 0 until collect.indexOf("isDragInProgress = dragging"))
        assertTrue("the count is inside the settle callback's block", letBlock in 0 until ends && collect.substring(ends, collect.indexOf("isDragInProgress = dragging")).contains("}"))
        assertEquals("the drag ends are counted only there", 1, count(screen, "dragEnds++"))
        assertTrue("the reconcile re-runs at every counted drag end", screen.contains("LaunchedEffect(entryOrder, isDragInProgress, dragEnds) {"))
        val onMove = lambdaBody(screen, "rememberReorderableLazyListState(playlistListState) { from, to ->")
        assertFalse("onMove never answers the settle", onMove.contains("onDragState(") || onMove.contains("?.let(onSettled)"))
        assertFalse("onMove never calls the settle callback", onMove.contains("onOrderSettled("))
        assertEquals("onMove names the settle callback, by any spelling, only in its gate", 1, count(onMove, "OrderSettled"))
        assertTrue(onMove.contains("if (currentOnOrderSettled != null) {"))
        val gate = Regex(
            """if \(currentOnOrderSettled != null\) \{\s*settleTracker\.onMove \{ localEntryOrder\.map \{ it\.songId \} \}\s*""" +
                """isDragInProgress = true\s*moveTick\+\+\s*\}""",
        ).find(onMove)
        assertTrue("the gate's whole block: the start, the drag flag, the tick (E-3a)", gate != null)
        assertTrue("all before the mirror moves", gate!!.range.last < onMove.indexOf("localEntryOrder.removeAt(fromTrack)"))
        assertEquals("the tick is written only in onMove", 1, count(screen, "moveTick++"))
        assertTrue(screen.contains(".draggableHandle(enabled = !reorderBusy)"))
        assertTrue(screen.contains("tint = if (reorderBusy) DisabledDimWhite else DimWhite,"))
        assertTrue(
            Regex("""val handleEnabled = sortMode == PlaylistSortMode\.MANUAL &&\s*!isBitPerfect &&\s*\(onMoveTrack != null \|\| onOrderSettled != null\) &&\s*!inSelectionMode""")
                .containsMatchIn(screen),
        )

        val main = stripComments(source("MainActivity.kt"))
        val rooted = functionBody(main, "private fun RootedDetailRoute(")
        val call = callBlock(rooted, "PlaylistDetailScreen(")
        assertTrue(call.contains("onOrderSettled = ::settleOrder,"))
        assertTrue(call.contains("reorderBusy = RootedOrderSettle.reorderBusy(pending, scrolls, scrollId, unreadable),"))
        assertTrue(call.contains("folderOrder = folderOrderIds,"))
        assertFalse("the per-move callback would mean a write per move", call.contains("onMoveTrack"))
        val settle = functionBody(rooted, "fun settleOrder(")
        val reduce = settle.indexOf("RootedOrderSettle.settle(")
        val pend = settle.indexOf("pendingOrder = step.window")
        val launch = settle.indexOf("scope.launch")
        val answer = settle.indexOf("RootedOrderSettle.answered(pendingOrder, viewModel.reorderRootedScroll(scrollId, keys))")
        assertTrue("reducer, then pending (synchronously), then launch", reduce in 0 until pend && pend in 0 until launch)
        assertTrue("the write, answered by the reducer, is inside the launch", answer > launch)
        val refusal = settle.indexOf("val keys = step.keys ?: run {")
        val toldRefusal = settle.indexOf("if (step.refused) toast(RootedScrollTexts.ORDER_NOT_SAVED)")
        assertTrue("a refusal at the settle is told, then nothing is held (E-3b)", reduce in 0 until refusal && refusal in 0 until toldRefusal && toldRefusal in 0 until pend)
        assertEquals("the refusal's words are named only at the settle", 1, mainSources().sumOf { count(stripComments(it.readText()), "RootedScrollTexts.ORDER_NOT_SAVED") })
        val told = settle.substring(answer)
        assertTrue(told.contains("pendingOrder = answer.window") && told.contains("answer.told?.let(::settleEdit)"))
        assertTrue(rooted.contains("RootedOrderSettle.viewTicked(pendingOrder, view, gone = false)"))
        assertTrue(rooted.contains("RootedOrderSettle.viewTicked(pendingOrder, view = null, gone = true)"))
        assertFalse("F13: no clock after the answer", rooted.contains("delay(") || rooted.contains("ROOTED_VISIBILITY_WAIT_MS"))
        assertFalse("the route never writes the store itself", rooted.contains("setOrder(") || rooted.contains("rootedScrollStore"))

        val vm = stripComments(source("ui/viewmodel/PlaybackViewModel.kt"))
        assertTrue(vm.contains("suspend fun reorderRootedScroll(id: String, visibleKeys: List<String>): RootedScrollResult =\n        rootedEdit { setOrder(id, visibleKeys) }"))
    }

    /**
     * TA1: Reads `MainActivity.kt` (comments stripped), takes `RootedDetailRoute`, and finds the `LaunchedEffect(...)`
     *   whose body is the `pendingOrder = RootedOrderSettle.viewTicked(pendingOrder, view, gone = false)` tick; asserts
     *   there is exactly one, and that its keys are exactly `pending, view?.rule?.order, state` in that order.
     * TA2: After a drag, the folder page holds the listener's order only until the playlist itself shows it. If the
     *   tick did not run again when the stored order reaches the playlist, or when the playlist leaves its track list,
     *   the held order would stay for ever: the handles would stay dimmed and inert and the page would keep following a
     *   held order instead of the playlist.
     * TA3: Preserves F13 (the window closes on the derived view, with no clock) and I15/I16. Catches the mutation that
     *   deletes `view?.rule?.order` from the keys (the stored order lands over a stale view and nothing re-runs the
     *   tick), and the mutation that deletes `state` from the keys (the view leaves the track list and nothing re-runs
     *   the tick); the exact-keys assertion fails under either, and under any key added or reordered. It reads the
     *   keys as text: that the effect then re-runs is Compose's contract, attested on the device and by the reducer
     *   tests in `RootedOrderSettleTest`, which this pin does not run.
     */
    @Test
    fun `the window tick of the rooted detail route is keyed on the pending window, the view's order and its state`() {
        val main = stripComments(source("MainActivity.kt"))
        val rooted = functionBody(main, "private fun RootedDetailRoute(")
        val ticks = Regex(
            """LaunchedEffect\(([^)]*)\)\s*\{\s*pendingOrder = RootedOrderSettle\.viewTicked\(pendingOrder, view, gone = false\)\s*\}""",
        ).findAll(rooted).toList()
        assertEquals("exactly one effect carries the view tick", 1, ticks.size)
        assertEquals("pending, view?.rule?.order, state", ticks.single().groupValues[1].trim())
    }

    /**
     * TA1: Reads every main source and every screenshot-preview source (comments stripped) and asserts the words
     *   `orderChipLabel`, `ORDER_CHIP_LABEL` and `"Play order"` appear nowhere.
     * TA2: A folder playlist has no worded order chip and no hidden Folder chip: its page offers the same icon chip and
     *   four text chips as a normal playlist.
     * TA3: Preserves section 5.9 A.7 and B.7 ("G2's orderChipLabel, RootedScrollTexts.ORDER_CHIP_LABEL and the hide-Folder
     *   clause ... are removed"; F9/F10). Catches the mutation that reintroduces the label, its parameter or the constant.
     */
    @Test
    fun `the worded order chip of the earlier gate is gone from every source`() {
        val roots = listOf(File(projectRoot, pkg), File(projectRoot, "app/src/screenshotTest/kotlin"))
        val code = roots.flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
            .associate { it.name to stripComments(it.readText().replace("\r\n", "\n")) }
        listOf("orderChipLabel", "ORDER_CHIP_LABEL", "\"Play order\"").forEach { word ->
            code.forEach { (name, text) -> assertFalse("$name still names $word", text.contains(word)) }
        }
    }

    /**
     * TA1: Reads every main source (comments stripped) and asserts `RootedScrollOrder.apply(` is called once, in
     *   `RootedScrollViews.kt`, and `RootedScrollOrder.writtenOrder(` once, in `RootedScrollStore.kt`; and that
     *   `RootedExport.kt` builds the export input from `view.members`.
     * TA2: What the page's MANUAL chip shows, Shuffle plays, the export writes and a kept copy holds is one order,
     *   because the arrangement is applied in one place and every surface reads its result.
     * TA3: Preserves section 5.9 B.8 (all consumers read `view.members`, the merged order) and the Antecessor's reuse of the one
     *   order funnel. Catches the mutation that applies the order again (or differently) in a surface, or makes the export
     *   read the folder order.
     */
    @Test
    fun `the stored order is applied in the one funnel and written in the one store edit`() {
        val code = mainSources().associate { it.name to stripComments(it.readText().replace("\r\n", "\n")) }
        assertEquals(listOf("RootedScrollViews.kt"), code.filter { (_, text) -> text.contains("RootedScrollOrder.apply(") }.keys.toList())
        assertEquals(listOf("RootedScrollStore.kt"), code.filter { (_, text) -> text.contains("RootedScrollOrder.writtenOrder(") }.keys.toList())
        assertTrue(code.getValue("RootedExport.kt").contains("entries = view.members.map { PlaylistEntry.Resolved(it.id) },"))
        assertFalse(code.getValue("RootedExport.kt").contains("folderOrder"))
    }
}
