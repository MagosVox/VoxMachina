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

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot
import com.voxmachinaaudio.player.data.lyrics.LyricCarrier
import com.voxmachinaaudio.player.data.lyrics.LyricLine
import com.voxmachinaaudio.player.data.lyrics.LyricRead
import com.voxmachinaaudio.player.data.lyrics.LyricReadAnswer
import com.voxmachinaaudio.player.data.lyrics.Lyrics
import com.voxmachinaaudio.player.engine.queue.QueueDisplayEntry
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.engine.queue.TransitionPolicy
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.verse.HarnessCell
import com.voxmachinaaudio.player.ui.verse.TAG_BAND
import com.voxmachinaaudio.player.ui.verse.TAG_SWAP
import com.voxmachinaaudio.player.ui.verse.TAG_TOGGLE
import com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel
import com.voxmachinaaudio.player.ui.viewmodel.PlayerLevel
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * S18, the recreation witness (Rite of the Inscribed Verse, G4-T; docketed at the G3 Scrutator read). A uiMode
 * change (dark to light and back) RECREATES `MainActivity`: its manifest `configChanges` names orientation, the
 * screen sizes and layout and the keyboard, not `uiMode`. The verse's two choices and its one-entry record live
 * in the ViewModel (`isVerseShown`, `lyricRecord`), which the Activity's `ViewModelStore` retains across a
 * configuration recreation (`viewModel()` in `MainActivity`), so an open verse must stand again at once after the
 * recreation, from the record, with no second read. This class drives `ActivityScenario.recreate()` on a
 * `ComponentActivity` whose content is the real standalone `NowPlayingScreen` over ONE `PlaybackViewModel`
 * instance the test holds as the store would hold it. The uiMode change itself is not driven (the emulator's
 * night mode is not toggled); the recreation it causes is what is witnessed. Lyric text is invented.
 */
@RunWith(AndroidJUnit4::class)
class NowPlayingVerseRecreationComposeTest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private val cell = HarnessCell.REGULAR
    private val calls = CopyOnWriteArrayList<Long>()
    private lateinit var vm: PlaybackViewModel

    private fun setContent(activity: ComponentActivity) {
        activity.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(
                    LocalVoxDimensions provides VoxDimensions.from(cell.widthDp, cell.windowHeightDp, cell.orientation),
                ) {
                    Box(Modifier.size(cell.widthDp.dp, cell.canvasHeightDp.dp)) {
                        NowPlayingScreen(viewModel = vm, embedded = false)
                    }
                }
            }
        }
    }

    private fun req(id: Long) =
        OneFilePlaybackRequest(id = id, uriString = "$MEDIA/$id", displayName = "Recreated track $id", artist = "Recreated artist")

    private fun snapshot(r: OneFilePlaybackRequest, entry: Long) = QueueSnapshot(
        currentIndex = 0,
        queueSize = 1,
        currentTrack = r,
        nextTrack = null,
        previousTrack = null,
        repeatMode = RepeatMode.OFF,
        shuffleMode = ShuffleMode.OFF,
        transitionPolicy = TransitionPolicy.PREWARMED_HARD_CUT,
        prewarmState = "IDLE",
        transitionFeasibility = null,
        lastCommitPath = null,
        currentGeneration = 0L,
        displayOrder = listOf(QueueDisplayEntry(0, 0, entry, r)),
        currentDisplayIndex = 0,
    )

    private fun count(tag: String) = composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().size

    private fun counts() = listOf(TAG_TOGGLE, TAG_BAND, TAG_SWAP).map(::count)

    private fun textCount(text: String) = composeRule.onAllNodesWithText(text).fetchSemanticsNodes().size

    private fun await(what: String, cond: () -> Boolean) {
        try {
            composeRule.waitUntil(AWAIT_MS) { cond() }
        } catch (e: ComposeTimeoutException) {
            fail("timed out waiting for: $what (counts toggle/band/swap=${counts()})")
        }
        composeRule.waitForIdle()
    }

    /**
     * TA1 (what tested): the real standalone screen in a `ComponentActivity`, collapsed, a track whose read answers
     *   settled words through the ViewModel's seam: the control stands, a tap opens the band with the words (one
     *   read). `ActivityScenario.recreate()` destroys and recreates the Activity; the same ViewModel is composed
     *   again: the control and band stand with the same words at once, the counts are 1/1/0, the reader was NOT
     *   called a second time, and the ViewModel's verse flag and collapsed flag still read true.
     * TA2 (user-observable): switching the phone between dark and light with the lyrics open brings the screen
     *   back with the lyrics still open, without a flash of a lyricless screen or a second look at the file.
     * TA3 (semantics): S18 (the uiMode recreation: `MainActivity` is recreated because `uiMode` is not in its
     *   `configChanges`); Q3 (`isVerseShown` is the ViewModel's, sticky); section 4.8 and B2 (the one-entry record
     *   answers a re-collapse on the same track with no read). Does NOT attest the night-mode switch itself nor
     *   `MainActivity`'s own `viewModel()` retention (the framework's; the test holds the instance as the store would).
     */
    @Test
    fun recreation_underAnOpenVerse_restoresItFromTheViewModel_withoutASecondRead() {
        val read = LyricRead(
            Lyrics.Unsynced(listOf("Recreated first line", "Recreated second line").map { LyricLine(null, it) }),
            LyricCarrier.SIDECAR_LRC, null, null,
        )
        val scenario = ActivityScenario.launch(ComponentActivity::class.java)
        try {
            scenario.onActivity { activity ->
                vm = PlaybackViewModel()
                vm.bindLyricReaderForTest { id -> calls += id; LyricReadAnswer(read, settled = true) }
                vm.setPlayerLevel(PlayerLevel.COLLAPSED)
                setContent(activity)
            }
            composeRule.waitForIdle()
            vm.seedQueueSnapshotForTest(snapshot(req(1), 1))
            await("the control stands") { count(TAG_TOGGLE) == 1 }
            composeRule.onNodeWithTag(TAG_TOGGLE).performClick()
            await("the band shows the words") { count(TAG_BAND) == 1 && textCount("Recreated first line") == 1 }
            assertEquals(listOf(1L), calls.toList())
            assertTrue(vm.isVerseShown.value)

            scenario.recreate()
            scenario.onActivity { activity -> setContent(activity) } // the same ViewModel: what the store retains
            composeRule.waitForIdle()
            await("after the recreation the verse stands at once") { count(TAG_BAND) == 1 && textCount("Recreated first line") == 1 }
            assertEquals("control and band, no swap", listOf(1, 1, 0), counts())
            assertEquals("no second read: the record outlived the recreation", listOf(1L), calls.toList())
            assertTrue(vm.isVerseShown.value)
            assertTrue(vm.isPlayerCollapsed.value)
        } finally {
            scenario.close()
        }
    }

    private companion object {
        const val MEDIA = "content://media/external/audio/media"
        const val AWAIT_MS = 8_000L
    }
}
