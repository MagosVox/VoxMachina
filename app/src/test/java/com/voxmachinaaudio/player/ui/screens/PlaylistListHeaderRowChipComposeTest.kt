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

package com.voxmachinaaudio.player.ui.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.FolderTreeBuilder
import com.voxmachinaaudio.player.data.PlaylistRepository
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.rooted.FromFolderGate
import com.voxmachinaaudio.player.data.rooted.RootedScrolls
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.viewmodel.RootedScrollTexts
import com.voxmachinaaudio.player.ui.viewmodel.TransferState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The Playlists header row's four actions (New, From Folder, Import, Export) are action chips.
 *
 * Pins: (a) each exists, an enabled one is enabled and a click calls its callback (New opens the create dialog, which is
 * not asserted: its border animates without end, so the compose clock never goes idle behind it); (b) a gated one is not enabled and
 * a click calls nothing; (c) each chip's touch bounds are at least 48 x 48 dp; (d) at 300, 320 and 360 dp (one test each) the row
 * wraps 2 + 2 at 300 and 320 dp and stays one line at 360 dp, every chip's edges lie inside the class's horizontal
 * padding, and every chip's width equals its width at 411 dp within 0.5 dp (no chip is squeezed); each width is printed; (e) in the export selection header, Export and Cancel are buttons, not chips.
 * NOT covered: the label colour and the chip's outline (pinned by the screenshot references).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlaylistListHeaderRowChipComposeTest {

    @get:Rule
    val rule = createComposeRule()

    private class Calls {
        var fromFolder = 0
        var import = 0
        var export = 0
        var exportConfirm = 0
        var exportCancel = 0
    }

    private companion object {
        const val REFERENCE_WIDTH_DP = 411
    }

    private val labels = listOf("New", RootedScrollTexts.FROM_FOLDER_LABEL, "Import", "Export")

    private fun song(id: Long) = Song(
        id = id,
        title = "Track $id",
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 180_000L,
        uri = "content://media/audio/$id",
        albumArtUri = null,
        folderPath = "/storage/emulated/0/Music/Rock",
        dateAdded = 1_700_000_000L + id,
        bitDepth = 24,
        sampleRate = 96_000,
        trackNumber = id.toInt(),
    )

    private val songs = (1L..3L).map(::song)

    private val manual = listOf(
        PlaylistRepository.Playlist(
            "m1", "Evening Listening", listOf(1L, 2L).map { PlaylistRepository.PlaylistEntry.Resolved(it) },
        ),
    )

    private fun show(
        calls: Calls,
        width: MutableState<Int> = mutableStateOf(REFERENCE_WIDTH_DP),
        gate: FromFolderGate = FromFolderGate.AVAILABLE,
        transfer: TransferState = TransferState.Idle,
        exportSelection: List<String>? = null,
    ) {
        rule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(width.value, 891)) {
                    Box(Modifier.width(width.value.dp).fillMaxHeight()) {
                        PlaylistListScreen(
                            hasDac = false,
                            deviceName = null,
                            bitPerfectTracks = emptyList(),
                            scanProgress = null,
                            manualPlaylists = manual,
                            allSongs = songs,
                            onPopulateBitPerfect = {},
                            onClearBitPerfect = {},
                            onBitPerfectTap = {},
                            onManualPlaylistTap = {},
                            onCreatePlaylist = {},
                            onImport = { calls.import++ },
                            onFromFolder = { calls.fromFolder++ },
                            fromFolderGate = gate,
                            onExport = { calls.export++ },
                            exportSelection = exportSelection,
                            transfer = transfer,
                            onExportConfirm = { calls.exportConfirm++ },
                            onExportCancel = { calls.exportCancel++ },
                            rootedRules = emptyList(),
                            rootedScrolls = RootedScrolls.Ready(emptyList()),
                            rootedLoaded = true,
                            folderTree = FolderTreeBuilder.build(songs),
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    private val isChip = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox)
    private val isButton = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)

    private fun chip(label: String): SemanticsNodeInteraction = rule.onNode(hasText(label) and isChip)

    private fun total(calls: Calls) = calls.fromFolder + calls.import + calls.export

    @Test
    fun `idle - the four actions are enabled chips and each click calls its callback`() {
        val calls = Calls()
        show(calls)

        labels.forEach { chip(it).assertExists().assertIsEnabled() }

        chip(RootedScrollTexts.FROM_FOLDER_LABEL).performClick()
        chip("Import").performClick()
        chip("Export").performClick()
        assertEquals(1, calls.fromFolder)
        assertEquals(1, calls.import)
        assertEquals(1, calls.export)

        // New opens the create dialog, whose border animates without end: the compose clock never reports idle
        // behind it, so its opening is not asserted here. The click must not reach any other callback.
        chip("New").performClick()
        assertEquals(3, total(calls))
    }

    @Test
    fun `a gated From Folder is a disabled chip and a click calls nothing`() {
        val calls = Calls()
        show(calls, gate = FromFolderGate.EMPTY_TREE)

        chip(RootedScrollTexts.FROM_FOLDER_LABEL).assertExists().assertIsNotEnabled().performClick()
        assertEquals(0, calls.fromFolder)
        chip("New").assertIsEnabled()
        chip("Import").assertIsEnabled()
        chip("Export").assertIsEnabled()
    }

    @Test
    fun `a transfer working - every header chip is disabled and a click calls nothing`() {
        val calls = Calls()
        show(calls, transfer = TransferState.Working(1, 3))

        labels.forEach { chip(it).assertExists().assertIsNotEnabled().performClick() }
        assertEquals(0, total(calls))
    }

    @Test
    fun `each header chip's touch bounds are at least 48 x 48 dp`() {
        show(Calls())
        labels.forEach { label ->
            val touch = chip(label).fetchSemanticsNode().touchBoundsInRoot
            val w = touch.width / rule.density.density
            val h = touch.height / rule.density.density
            println("touch $label: ${"%.1f".format(w)} x ${"%.1f".format(h)} dp")
            assertTrue("$label touch width $w", w >= 47.99f)
            assertTrue("$label touch height $h", h >= 47.99f)
        }
    }

    @Test
    fun `at 300 dp the row wraps 2 + 2 and no chip is clipped`() = assertUnclippedAt(300, expectWrapped = true)

    @Test
    fun `at 320 dp the row wraps 2 + 2 and no chip is clipped`() = assertUnclippedAt(320, expectWrapped = true)

    @Test
    fun `at 360 dp the row is one line and no chip is clipped`() = assertUnclippedAt(360, expectWrapped = false)

    private fun assertUnclippedAt(widthDp: Int, expectWrapped: Boolean) {
        run {
            val density = rule.density.density
            // The same composition is measured at the wide reference width, then narrowed: a chip squeezed by the row
            // would be narrower than it is there (boundsInRoot is clipped to the root, so edges alone cannot show it).
            val width = mutableStateOf(REFERENCE_WIDTH_DP)
            show(Calls(), width = width)
            val reference = labels.associateWith { chip(it).assertExists().fetchSemanticsNode().boundsInRoot.width }
            width.value = widthDp
            rule.waitForIdle()
            val bounds = labels.associateWith { chip(it).assertExists().fetchSemanticsNode().boundsInRoot }
            val figures = labels.joinToString(", ") { "$it=${"%.1f".format(bounds.getValue(it).width / density)}" }
            val wrapped = bounds.getValue("Import").top > bounds.getValue("New").top
            val left = bounds.values.minOf { it.left } / density
            val right = bounds.values.maxOf { it.right } / density
            println("HEADER ROW $widthDp dp: chip widths dp [$figures]; wrapped=$wrapped; extent ${"%.1f".format(left)}..${"%.1f".format(right)} dp")
            assertEquals("wrapped at $widthDp dp", expectWrapped, wrapped)
            val padding = VoxDimensions.from(widthDp, 891).horizontalPadding.value
            bounds.forEach { (label, b) ->
                assertTrue("$label left ${b.left / density} < padding $padding at $widthDp", b.left >= padding * density - 0.5f)
                assertTrue(
                    "$label right ${b.right / density} > ${widthDp - padding} at $widthDp",
                    b.right <= (widthDp - padding) * density + 0.5f,
                )
                assertTrue("$label is not zero-size", b.width > 0f && b.height > 0f)
                assertEquals(
                    "$label width at $widthDp dp against $REFERENCE_WIDTH_DP dp",
                    reference.getValue(label) / density, b.width / density, 0.5f,
                )
            }
        }
    }

    @Test
    fun `export selection header - Export and Cancel are buttons, not chips`() {
        val calls = Calls()
        show(calls, exportSelection = listOf("m1"))

        labels.forEach { chip(it).assertDoesNotExist() }
        rule.onNode(hasText("Export") and isButton).assertExists().assertIsEnabled().performClick()
        rule.onNode(hasText("Cancel") and isButton).assertExists().assertIsEnabled().performClick()
        assertEquals(1, calls.exportConfirm)
        assertEquals(1, calls.exportCancel)
    }
}
