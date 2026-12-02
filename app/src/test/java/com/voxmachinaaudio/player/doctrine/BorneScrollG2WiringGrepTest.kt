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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level pins on the Rite of the Borne Scroll's G2 switch-over — the seams no JVM test can run, because
 * the screens and the route are Compose and there is no JVM Compose harness (the house substitute is a
 * structural grep, as [AddSongsAcceptanceGrepTest]). Each assertion names a wire that, if cut, leaves every
 * pure suite green and the feature dead or wrong on the device: the deleted symbols are really gone, the host
 * threads the one saveable selection through BOTH hosts, the route prunes, locks Back and wraps the pickers, and
 * the Ghost swipe goes through the by-position removal.
 * Attestation charter: `Doctrine/test_attestation_charter.md`.
 * `memory/completed/campaign_rite_of_the_borne_scroll.md` §4, §5.4–5.6, §7 G2.
 */
class BorneScrollG2WiringGrepTest {

    private val projectRoot: File by lazy { File(System.getProperty("user.dir") ?: ".").parentFile ?: File(".") }
    private val appSrc: File by lazy { File(projectRoot, "app/src") }
    private val pkg = "app/src/main/java/com/voxmachinaaudio/player"

    private fun source(relative: String): String =
        File(projectRoot, "$pkg/$relative").readText().replace("\r\n", "\n")

    private fun count(haystack: String, needle: String): Int = Regex(Regex.escape(needle)).findAll(haystack).count()

    /** The text of the top-level function that starts at [signature], up to the next line that is a lone `}`. */
    private fun functionBody(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("$signature must exist", start >= 0)
        val end = source.indexOf("\n}\n", start)
        assertTrue("$signature must end", end > start)
        return source.substring(start, end)
    }

    /**
     * TA1: Walks every `.kt` file under `app/src` (main, test, androidTest, screenshotTest) and matches the
     *   symbols §4 deletes — the old path resolver, the old writer, the old ViewModel import/export and its
     *   result type, the name dialog, the first-match Ghost removal and the detail screen's export menu item.
     * TA2: The retired export-one-playlist-as-a-lossy-file path and the retired name prompt cannot come back
     *   through a stray caller: the listener has exactly one export and one import, the Playlists tab's.
     * TA3: Preserves §4 (Disposition) and §7 G2 Deletion; `Doctrine/laws_compendium.md` no-sprawl discipline.
     */
    @Test
    fun `no source names a symbol the rite deleted`() {
        assertTrue("app/src must exist", appSrc.isDirectory)
        val deleted = listOf(
            "M3uPath" + "Resolver",
            "M3u" + "Writer",
            "importM3u" + "Playlist",
            "PlaybackViewModel.Import" + "Result",
            "ImportPlaylist" + "NameDialog",
            "Export as " + "M3U",
        ).map { Regex("\\b" + Regex.escape(it) + "\\b") } +
            Regex("\\bremove" + "Ghost\\b") +
            Regex("\\.export" + "Playlist\\(") +
            Regex("fun export" + "Playlist\\(")
        val violations = appSrc.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file ->
                file.readLines().mapIndexedNotNull { i, line ->
                    if (deleted.any { it.containsMatchIn(line) }) "${file.relativeTo(projectRoot)}:${i + 1}: ${line.trim()}" else null
                }
            }.toList()
        assertEquals("deleted symbols still referenced:\n" + violations.joinToString("\n"), emptyList<String>(), violations)
    }

    /**
     * TA1: Reads `MainActivity.kt` and counts the threading of the one saveable selection: the host declares it
     *   once, and each of the THREE call sites (two single-pane `PlaylistsNarrowNav` calls and the two-pane
     *   `PlaylistsRoute`) passes both the value and its writer.
     * TA2: Rotating, backgrounding or switching between the phone and tablet layouts keeps the chosen playlists,
     *   in whichever host is showing — never a host that silently forgot the mode.
     * TA3: Preserves §5.4.2 / I10 ("passed into `PlaylistsRoute` in both hosts and threaded through
     *   `PlaylistsNarrowNav` at both of its call sites"; replaced, never mutated).
     */
    @Test
    fun `the host threads the export selection through both hosts and both narrow call sites`() {
        val main = source("MainActivity.kt")
        assertEquals(1, count(main, "var exportSelection by rememberSaveable"))
        // The three host call sites each write the saveable value back; the value itself is passed at those
        // three plus the NarrowNav -> Route hop and the Route -> list screen hop.
        assertEquals(3, count(main, "onExportSelectionChange = { exportSelection = it },"))
        assertEquals(5, count(main, "exportSelection = exportSelection,"))
        assertTrue(main.contains("androidx.compose.runtime.mutableStateOf<ArrayList<String>?>(null)"))
    }

    /**
     * TA1: Reads the `PlaylistsRoute` source for each wire: the prune effect keyed on the load flag, the Back
     *   handler enabled by the export mode ALONE (not by a Working transfer) and a no-op while Working, the two
     *   pickers, the `ActivityNotFoundException` wrap, the cancelled-picker branch, the summary-dismiss reducer call,
     *   the single-pane navigation that also records the selection, and - inside the route's own body - the
     *   composition of `TransferSummaryDialog` from `TransferSummaryTexts.of` over the ViewModel's Done summary.
     * TA2: Restoring after process death does not wipe a selection before the list loads; Back cannot exit the mode
     *   mid-write, yet an import running with the mode off does not capture Back; a finished transfer's summary is
     *   actually shown; a missing system picker tells the listener instead of failing silently; a cancelled folder
     *   pick changes nothing; a retry after a partial failure finds exactly the failed playlists selected; opening
     *   the one imported playlist survives a rotation. Amended in the Rite of the Rooted Scroll G2 (§5.6, FG-2): the
     *   prune is fed the EXPORTABLE ids (manual playlists and the folder playlists that have members) and the PRUNE
     *   gate (manual, folder rules and library each read, and the folder playlists' views derived over a trusted, settled
     *   library; Fixup A), so a restored folder-playlist id survives until all of them speak.
     * TA3: Preserves I10, I11, §5.4.2 (Back, amended by the Regent 2026-10-28: `enabled = exportSelection != null`),
     *   §5.4.3 (cancelled picker), §5.4.5 (retention), §5.5.5 (navigation and the `onRecordSelection` gap), §5.6
     *   (the summary is rendered from `transferState`), S16.
     */
    @Test
    fun `the route prunes, locks Back in export mode only, wraps the pickers and shows and closes the summary`() {
        val main = source("MainActivity.kt")
        assertTrue(main.contains("ExportSelection.prune(exportSelection, exportableIds, pruneGateOpen, working)"))
        assertTrue(
            "the prune gate is the amended gate over the derived views",
            main.contains("RootedExport.pruneGateOpen(manualLoaded, rootedLoaded, rootedUnreadable, songsLoaded, rootedScrolls)"),
        )
        assertTrue(main.contains("BackHandler(enabled = exportSelection != null) {"))
        assertFalse("an import with the mode off must not capture Back", main.contains("BackHandler(enabled = exportSelection != null || working)"))
        assertTrue(main.contains("if (!working) onExportSelectionChange(ExportSelection.cancel(exportSelection, working = false))"))
        val route = functionBody(main, "private fun PlaylistsRoute(")
        assertTrue("the summary dialog is composed in PlaylistsRoute", route.contains("TransferSummaryDialog("))
        assertTrue("from the pure text of the Done summary", route.contains("TransferSummaryTexts.of(summary)"))
        assertTrue(main.contains("ActivityResultContracts.OpenDocumentTree()"))
        assertTrue(main.contains("ActivityResultContracts.OpenMultipleDocuments()"))
        assertTrue(main.contains("catch (_: android.content.ActivityNotFoundException) {"))
        assertTrue(main.contains("viewModel.reportPickerUnavailable(kind)"))
        assertTrue(main.contains("onExportSelectionChange(ExportSelection.pickerCancelled(exportSelection))"))
        assertTrue(main.contains("viewModel.exportPlaylists(tree, chosen)"))
        assertTrue(main.contains("viewModel.importPlaylists(uris)"))
        assertTrue(main.contains("onExportSelectionChange(ExportSelection.afterSummaryDismissed(exportSelection, summary, working = false))"))
        assertTrue(main.contains("onRecordSelection(PlaylistPaneSelection.Manual(id).encode())"))
        assertTrue(main.contains("viewModel.dismissTransferSummary()"))
        // Both launchers go through the guarded wrapper.
        assertEquals(2, count(main, "launchPicker(TransferKind."))
    }

    /**
     * TA1: Reads the detail route: the ghost rows come from the pure builder (reached through `derivePlaylistDetail`,
     *   whose own call of `ghostDisplayInfos(playlist.entries)` is read in `PlaylistGhostRows.kt`), and the swipe is routed through
     *   `ghostRemovalOf` to `removeGhostAt` with the stored Ghost AND the row's `onRefused`; the explicit-Ghost
     *   display no longer calls `extractFilename` inline. Reads the detail screen: the lazy item key and the row's
     *   remembered state are both taken from `ghostRowIdentities` (the state inside a `key(...)` of the row's state
     *   key), and the refusal callback un-collapses the row AND resets the dismiss state.
     * TA2: Swiping one of several identical imported "unknown" tracks removes that one and the rows that remain are
     *   neither hidden nor stuck collapsed; a refused removal brings the row back instead of pretending it went; a
     *   nameless track is never shown blank.
     * TA3: Preserves §5.5.7 / S5 (by-position compare-and-remove against the stored Ghost), S11 (the fallback in
     *   the explicit-Ghost branch) and the G2 Veritas P1s (Logis P1-1 / Juris P1-C: the ghost-row key; Scrutator,
     *   Juris, Ergonomicus: the refused removal that still collapsed the row).
     */
    @Test
    fun `the ghost swipe removes by position, keys its row state, restores on refusal and uses the fallback`() {
        val main = source("MainActivity.kt")
        // D-RESTORED-GHOST-FLASH: the route reaches the pure builder through derivePlaylistDetail (which holds the
        // ready gate); the builder call itself now lives beside it in PlaylistGhostRows.kt.
        assertTrue(main.contains("derivePlaylistDetail("))
        assertTrue(source("ui/screens/PlaylistGhostRows.kt").contains("ghostDisplayInfos(playlist.entries)"))
        assertTrue(main.contains("when (val removal = ghostRemovalOf(ghost))"))
        assertTrue(main.contains("viewModel.removeGhostAt(playlist.id, removal.index, removal.stored, onRefused)"))
        assertTrue(main.contains("GhostRemoval.None -> onRefused()"))
        assertTrue(main.contains("viewModel.removeSongFromPlaylist(playlist.id, removal.songId)"))
        assertFalse("the explicit-Ghost title is built by the pure fallback, not inline", main.contains("M3uParser.extractFilename"))

        val detail = source("ui/screens/PlaylistDetailScreen.kt")
        assertTrue("the lazy key is the content key", detail.contains("is PlaylistItem.GhostTrack -> ghostIdentities[item.index].lazyKey"))
        assertFalse("no ordinal ghost key may return", detail.contains("\"ghost_\${item.index}\""))
        assertTrue("the row's state is keyed", detail.contains("key(ghostIdentities[item.index].stateKey) {"))
        assertTrue(
            "a refused removal un-collapses the row",
            Regex("""onRemove \{[^}]*isCollapsing = false""").containsMatchIn(detail),
        )
        assertTrue(
            "a refused removal also returns the swiped-open dismiss state to rest",
            Regex("""onRemove \{[^}]*dismissState\.reset\(\)""").containsMatchIn(detail),
        )
    }

    /**
     * TA1: Reads `TransferSummaryDialog.kt` and compares the positions of the headline, the headline note, the
     *   destination, the entries and the foot notes in its body.
     * TA2: The line that says failed playlists stay selected for a retry is on screen, directly beneath the
     *   headline and above the destination and the rows - not at the foot of a scrolling list where the listener
     *   would have to scroll past every row to find it.
     * TA3: Preserves the G2 Veritas Ergonomicus P1-1 (the retry note beside the headline) and §5.6 (the dialog
     *   renders the pure `TransferSummaryText` and holds no copy of its own).
     */
    @Test
    fun `the summary dialog renders the headline note directly beneath the headline`() {
        val dialog = source("ui/components/TransferSummaryDialog.kt")
        val headline = dialog.indexOf("text = text.headline,")
        val note = dialog.indexOf("text.headlineNote?.let {")
        val destination = dialog.indexOf("text.destination?.let {")
        val entries = dialog.indexOf("text.entries.forEach")
        val notes = dialog.indexOf("text.notes.forEach")
        assertTrue("every part is rendered", listOf(headline, note, destination, entries, notes).all { it >= 0 })
        assertTrue("headline, then its note, then destination, rows, foot notes", headline < note && note < destination && destination < entries && entries < notes)
    }

    /**
     * TA1: Reads `PlaylistListScreen.kt` for the predicate calls, the sticky header, the opaque background, the
     *   absence of any swallowing `onClick = {}`, and the Augury `enabled` plumbing; and the detail screen for the
     *   removed Export item, the guarded path line and the `ViewUnavailableDialog` body's lack of any `maxLines`;
     *   `VoxSelectionHeader.kt` for its lack of horizontal padding and its use of the shared disabled dim; and the
     *   Working text's presence (twice) and its 48dp height. Amended in the Rite of the Rooted Scroll G2: the card
     *   predicate call carries the card's `selectable` flag (a folder playlist with no members is not selectable).
     * TA2: In the export mode a suspended control is never given a swallowing `onClick = {}` (the card's own
     *   tap and long-press are `enabled`-gated by the role, and swallow the tap only while a transfer is Working,
     *   by design, I10; the Play, Shuffle and warning-triangle controls, which would swallow a tap even when
     *   merely disabled, render with no pointer node and are pinned in `BorneScrollGhostWarningWiringGrepTest`),
     *   the header stays reachable at the foot of a long list and cards never show through it, the header
     *   keeps its height when a transfer starts and ends, the Working status is on screen while a transfer runs, an
     *   opaque identity is never printed in the Unavailable Tracks dialog, and no title or path there is cut off.
     * TA3: Preserves §5.4.2 (the card's tap is suspended by `enabled`, never by `onClick = {}`; opaque sticky
     *   header; no horizontal padding of the shared header; the working state), S15, "any content cut-off is a
     *   no-go", the G2 Veritas Geometricus R3 / R4, and "the UI MUST consult the two predicates".
     */
    @Test
    fun `the list screen consults the predicates, suspends by enabled, and the header is opaque and unpadded`() {
        val list = source("ui/screens/PlaylistListScreen.kt")
        assertTrue(list.contains("PlaylistTransferMode.cardControl(kind, control, selectionMode, transfer, selectable)"))
        assertTrue(list.contains("PlaylistTransferMode.headerControl("))
        assertTrue(list.contains("stickyHeader(key = \"export_selection_header\")"))
        assertTrue(list.contains("Modifier.fillMaxWidth().background(MatteBlack)"))
        assertFalse("a suspended control must be disabled, never swallowed", list.contains("onClick = {}"))
        assertTrue(list.contains("PlaylistCardKind.AUGURY, PlaylistCardControl.DISCLOSURE_TOGGLE"))
        assertTrue(list.contains("cardsEnabled = listOf("))
        assertTrue(list.contains("enabled = tapRole != ControlRole.SUSPENDED"))
        assertEquals(
            "the Working text is rendered twice: under the disabled row (import) and in the sticky header (export)",
            2,
            count(list, "TransferSummaryTexts.working(workingKind, working)"),
        )
        assertTrue(
            "the Working text holds the action row's 48dp height",
            list.contains("modifier = Modifier.heightIn(min = 48.dp).wrapContentHeight(Alignment.CenterVertically)"),
        )
        assertTrue("one shared disabled dim", list.contains("DisabledDimWhite"))
        assertFalse("no private copy of the disabled dim", list.contains("SuspendedTint"))

        val detail = source("ui/screens/PlaylistDetailScreen.kt")
        assertFalse(detail.contains("onExport"))
        assertTrue(detail.contains("ghostPathLine(ghost.originalPath)"))
        assertFalse(detail.contains("text = ghost.originalPath"))
        val unavailableDialog = functionBody(detail, "private fun ViewUnavailableDialog(")
        assertFalse("the Unavailable Tracks dialog never ellipsizes", unavailableDialog.contains("maxLines"))
        assertFalse(unavailableDialog.contains("TextOverflow"))

        val header = source("ui/components/VoxSelectionHeader.kt")
        assertFalse("the shared selection header carries no horizontal padding of its own", header.contains("padding(horizontal"))
        assertFalse(header.contains("horizontalPadding"))
        assertTrue("the header wears the one shared disabled dim", header.contains("DisabledDimWhite"))
        assertFalse(header.contains("DimWhite.copy(alpha = 0.3f)"))
    }
}
