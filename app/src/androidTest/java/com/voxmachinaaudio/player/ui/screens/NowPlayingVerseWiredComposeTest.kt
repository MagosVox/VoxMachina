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

import android.util.Log
import androidx.room.Room
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot
import com.voxmachinaaudio.player.data.lyrics.LyricCarrier
import com.voxmachinaaudio.player.data.lyrics.LyricLine
import com.voxmachinaaudio.player.data.LibrarySyncManager
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.lyrics.LyricRead
import com.voxmachinaaudio.player.data.lyrics.LyricReadAnswer
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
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
import com.voxmachinaaudio.player.ui.verse.LocalVerseHarnessOptions
import com.voxmachinaaudio.player.ui.verse.SITE_BAND
import com.voxmachinaaudio.player.ui.verse.SITE_CONTENT
import com.voxmachinaaudio.player.ui.verse.SITE_OVERLAY
import com.voxmachinaaudio.player.ui.verse.SITE_SLOT
import com.voxmachinaaudio.player.ui.verse.TAG_BAND
import com.voxmachinaaudio.player.ui.verse.TAG_SWAP
import com.voxmachinaaudio.player.ui.verse.TAG_TOGGLE
import com.voxmachinaaudio.player.ui.verse.VerseFixtures
import com.voxmachinaaudio.player.ui.verse.VerseGeometry
import com.voxmachinaaudio.player.ui.verse.VerseGlyphScale
import com.voxmachinaaudio.player.ui.verse.VerseHarnessOptions
import com.voxmachinaaudio.player.ui.verse.VerseMachine
import com.voxmachinaaudio.player.ui.verse.VersePhase
import com.voxmachinaaudio.player.ui.verse.VerseScrimPreset
import com.voxmachinaaudio.player.ui.verse.VerseSubstrate
import com.voxmachinaaudio.player.ui.verse.VerseTuning
import com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel
import com.voxmachinaaudio.player.ui.viewmodel.PlayerLevel
import java.io.File
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The PRODUCTION verse feed inside the REAL standalone `NowPlayingScreen` (Rite of the Inscribed Verse,
 * G3; campaign sections 4.4, 4.5, 4.7, 4.8): no harness feed is supplied, so the screen builds its own
 * feed from the displayed track, the ViewModel's flags and record, and the lyric reader. Where
 * `NowPlayingVerseHostComposeTest` drives the host with a fixture feed, this class puts a TRACK on the
 * screen (through `seedQueueSnapshotForTest`), answers its lyric read through `bindLyricReaderForTest`
 * (S9: the instrumented rows inject through the ViewModel's seam, not a stub of the feed), and moves the
 * song's clock through `seedPositionForTest`.
 *
 * Disclosure: one emulator (`VoxTablet`, 1280x800 at density 1.0, the Regular 390x844 cell framed in an
 * explicit-size box); no playback service, so a seek is a ViewModel no-op and the engine position is what
 * the test seeds; the pointer is injected (`performTouchInput`), not a hand; a frame is not sampled, so
 * "no frame of X" is witnessed as the settled state one frame after the event plus the JVM logic tests.
 * The Pipeline card needs a USB device diagnostic and the Charta a provenance assay; neither is drivable
 * here, and the Cantor is opened by a metadata gesture the fixture track does not carry: the three
 * overlays are NOT driven (the report names it). Only the Pipeline card is a later sibling of the verse's
 * wrapper Box in source order (`NowPlayingScreen`), and that order alone is asserted structurally
 * (`VerseWiringStructureTest.pipelineCard_isALaterSiblingOfTheVerseWrapper`); the Charta and the Cantor sit in the
 * artwork area, earlier in source order, and nothing here asserts their stacking. Text in every
 * fixture is invented for these tests.
 */
@RunWith(AndroidJUnit4::class)
class NowPlayingVerseWiredComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    /** The lyric reader the ViewModel's seam delegates to: records every call, may be gated per id. */
    private class FakeReader {
        val calls = CopyOnWriteArrayList<Long>()
        val reads = ConcurrentHashMap<Long, LyricRead>()
        val gates = ConcurrentHashMap<Long, CompletableDeferred<Unit>>()

        suspend fun read(id: Long): LyricReadAnswer {
            calls += id
            gates[id]?.await()
            return LyricReadAnswer(reads[id], settled = true)
        }
    }

    /** Harness options a test supplies to observe the band's machine, force instant scrolls, and count recompositions. */
    private class WiredOptions(reduceMotion: Boolean = true) : VerseHarnessOptions {
        override val substrate = VerseSubstrate.AMBIENT
        override val scrimPreset: VerseScrimPreset? = null
        override val glyphScale: VerseGlyphScale? = null
        override val reduceMotionOverride: Boolean? = reduceMotion
        override val minRowsOverride: Int? = null

        /** Every arrival alpha the host reported for the incoming text, in order (G3 fixup X4). */
        val arrivals = CopyOnWriteArrayList<Float>()

        @Volatile
        var machine: VerseMachine? = null

        val recomposed = ConcurrentHashMap<String, AtomicInteger>()

        fun recompositions(site: String): Int = recomposed[site]?.get() ?: 0

        override fun onGeometry(geometry: VerseGeometry) = Unit
        override fun onMachine(machine: VerseMachine?) { this.machine = machine }
        override fun onRecompose(site: String) { recomposed.getOrPut(site) { AtomicInteger() }.incrementAndGet() }
        override fun onBandArrival(alpha: Float) { arrivals += alpha }
    }

    private val cell = HarnessCell.REGULAR
    private val reader = FakeReader()
    private lateinit var vm: PlaybackViewModel

    @Volatile
    private var hostBounds: Rect = Rect.Zero

    private fun launch(
        embedded: Boolean = false,
        collapsed: Boolean = true,
        options: WiredOptions? = null,
    ) {
        vm = composeRule.runOnUiThread { PlaybackViewModel() }
        vm.bindLyricReaderForTest(reader::read)
        vm.setPlayerLevel(if (collapsed) PlayerLevel.COLLAPSED else PlayerLevel.NORMAL)
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(
                    LocalVoxDimensions provides VoxDimensions.from(cell.widthDp, cell.windowHeightDp, cell.orientation),
                    LocalVerseHarnessOptions provides options,
                ) {
                    Box(
                        Modifier
                            .size(cell.widthDp.dp, cell.canvasHeightDp.dp)
                            .onGloballyPositioned { hostBounds = it.boundsInRoot() },
                    ) {
                        NowPlayingScreen(viewModel = vm, embedded = embedded)
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    // ── Fixtures and seams ───────────────────────────────────────────────────────────────

    private fun req(id: Long, uri: String = "$MEDIA/$id") =
        OneFilePlaybackRequest(id = id, uriString = uri, displayName = "Wired track $id", artist = "Wired artist")

    /** Puts [r] on the screen as the current (and only) displayed track; [entry] must differ per track (the rebind key). */
    private fun show(r: OneFilePlaybackRequest, entry: Long) {
        vm.seedQueueSnapshotForTest(
            QueueSnapshot(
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
            ),
        )
        composeRule.waitForIdle()
    }

    private fun unsynced(tag: String) =
        Lyrics.Unsynced(listOf("$tag first line", "$tag second line", "$tag third line").map { LyricLine(null, it) })

    private fun oneSource(tag: String) = LyricRead(unsynced(tag), LyricCarrier.SIDECAR_LRC, null, null)

    private fun twoSources(primaryTag: String, alternateTag: String) =
        LyricRead(unsynced(primaryTag), LyricCarrier.SIDECAR_LRC, unsynced(alternateTag), LyricCarrier.ID3_USLT)

    private val synced get() = VerseFixtures.ALL[0].read

    // ── Probes ───────────────────────────────────────────────────────────────────────────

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

    private fun bandBounds(): Rect = composeRule.onNodeWithTag(TAG_BAND).fetchSemanticsNode().boundsInRoot

    /** True when the (single) text node [text] is centred on the band, within 3px. */
    private fun centred(text: String): Boolean {
        val node = composeRule.onAllNodesWithText(text).fetchSemanticsNodes().firstOrNull() ?: return false
        return count(TAG_BAND) == 1 && abs(node.boundsInRoot.center.y - bandBounds().center.y) <= CENTRE_TOL_PX
    }

    private fun collapsedZone(): Rect {
        val play = (composeRule.onAllNodesWithContentDescription("Play", useUnmergedTree = true).fetchSemanticsNodes() +
            composeRule.onAllNodesWithContentDescription("Pause", useUnmergedTree = true).fetchSemanticsNodes()).first()
        var n: SemanticsNode? = play
        while (n != null) {
            if (n.config.getOrNull(SemanticsProperties.Disabled) != null) return n.boundsInRoot
            n = n.parent
        }
        error("no disabled() transport zone: the screen is not collapsed")
    }

    private fun tapToggle() {
        composeRule.onNodeWithTag(TAG_TOGGLE).performClick()
        composeRule.waitForIdle()
    }

    /** A track with words on the screen, its read released, the verse opened by the listener's tap. */
    private fun openVerseOn(id: Long, entry: Long, read: LyricRead) {
        reader.reads[id] = read
        show(req(id), entry)
        await("control for track $id") { count(TAG_TOGGLE) == 1 }
        tapToggle()
        await("band for track $id") { count(TAG_BAND) == 1 }
    }

    /** One tick of the song's clock per second, [n] times, each followed by idle. */
    private fun ticks(fromMs: Long, n: Int, durationMs: Long = 60_000L) {
        for (i in 1..n) {
            vm.seedPositionForTest(fromMs + i * 1_000L, durationMs)
            composeRule.waitForIdle()
        }
    }

    // ── INV-IV-4b: the composition, with the real feed ───────────────────────────────────

    /**
     * TA1 (what tested): the real screen, collapsed, a library track whose read answers null: after the
     *   reader has been called (exactly once, with the track's id) the toggle, band and swap counts are all 0,
     *   and they were 0 before the answer as well (Undetermined, hidden).
     * TA2 (user-observable): a song with no words shows no lyric control at all, not even a flash while the
     *   Engine looks.
     * TA3 (semantics): INV-IV-4b / section 4.5 composition table with the PRODUCTION feed (S8: the harness
     *   composition table is not evidence for the wired state), bound to `VerseComposition.resolve` (B4: the
     *   control composes for Present, or for a shown verse while Undetermined, never for "not Absent");
     *   INV-IV-4a (absence is invisible). Does NOT attest the pixels (the wired baseline class does).
     */
    @Test
    fun noLyricTrack_composesNothing() {
        launch()
        show(req(1), 1)
        await("the reader is asked") { reader.calls.size >= 1 }
        composeRule.mainClock.advanceTimeBy(600)
        composeRule.waitForIdle()
        assertEquals(listOf(1L), reader.calls.toList())
        assertEquals("no words: no control, no band, no swap", listOf(0, 0, 0), counts())
        assertNotNull("the answer is stored as Absent (B2)", vm.lyricRecord.value)
        assertNull(vm.lyricRecord.value?.read)
    }

    /**
     * TA1 (what tested): track 1 with words and a GATED read: before the answer no control (Undetermined,
     *   hidden); after it the control alone; a tap on it opens the band showing track 1's lines. Then track 2
     *   with a gated read: the chrome holds (the toggle stays), the band is gone for the wait and none of
     *   track 1's text remains; the answer brings track 2's lines. Then a track with no words: control and band
     *   go; the ViewModel's sticky flag stays set; the next track with words opens the band with no tap.
     * TA2 (user-observable): once you have opened the lyrics they stay your choice from song to song, a song
     *   without words simply shows nothing, and the next song with words appears without asking again;
     *   the last song's words never sit under the new title.
     * TA3 (semantics): Q3 "Ah. Sticky then." (S1: `isVerseShown` survives a key change; asserted on the
     *   ViewModel's own flow), INV-IV-1 and INV-IV-4b with the production feed, section 4.5 (Undetermined,
     *   shown: chrome holds, no lines).
     */
    @Test
    fun verse_isSticky_andTheRealFeedGatesItsWords() {
        launch()
        val gate1 = CompletableDeferred<Unit>().also { reader.gates[1L] = it }
        reader.reads[1L] = oneSource("Alpha")
        show(req(1), 1)
        await("read 1 in flight") { reader.calls.size == 1 }
        composeRule.mainClock.advanceTimeBy(300)
        assertEquals("Undetermined and hidden: nothing", listOf(0, 0, 0), counts())
        gate1.complete(Unit)
        await("the control appears with the answer") { count(TAG_TOGGLE) == 1 }
        assertEquals("Present, hidden: the control alone", listOf(1, 0, 0), counts())
        tapToggle()
        await("band 1") { count(TAG_BAND) == 1 }
        assertEquals(1, textCount("Alpha first line"))
        assertTrue(vm.isVerseShown.value)

        val gate2 = CompletableDeferred<Unit>().also { reader.gates[2L] = it }
        reader.reads[2L] = oneSource("Beta")
        show(req(2), 2)
        await("read 2 in flight") { reader.calls.size == 2 }
        composeRule.mainClock.advanceTimeBy(300)
        composeRule.waitForIdle()
        assertEquals("Undetermined, shown: the chrome holds, no band", listOf(1, 0, 0), counts())
        assertEquals("track 1's words are gone the moment track 2 is displayed", 0, textCount("Alpha first line"))
        assertTrue("sticky across the track change", vm.isVerseShown.value)
        gate2.complete(Unit)
        await("band 2") { count(TAG_BAND) == 1 }
        assertEquals(1, textCount("Beta first line"))
        assertEquals(0, textCount("Alpha first line"))

        show(req(3), 3) // reads[3] absent: the reader answers null
        await("track 3 answered") { reader.calls.size == 3 }
        await("no words: chrome and band go") { counts() == listOf(0, 0, 0) }
        assertTrue("a wordless song does not end the sticky choice", vm.isVerseShown.value)

        reader.reads[4L] = oneSource("Delta")
        show(req(4), 4)
        await("band 4 opens with no tap") { count(TAG_BAND) == 1 }
        assertEquals(1, textCount("Delta first line"))
    }

    /**
     * TA1 (what tested): track 1 shown with its words, then a NETWORK track (an https uri, id 0) displayed:
     *   at once no word of track 1 remains, no control, no band, and the reader was never asked for the
     *   network track (its only call is track 1's id). This is the settled-frame witness of S5: the
     *   frame-level proof (Present(A) to Absent(B) in one frame leaves no A text) is the JVM `derive` test and
     *   the host's key-guarded lingering frame; a frame cannot be sampled by this harness.
     * TA2 (user-observable): skipping from a song with lyrics to a streamed one leaves no stale words and no
     *   control, and the Engine does not go to the network for words.
     * TA3 (semantics): S5, INV-IV-1, INV-IV-5 / section 1 (no network reads, ruled), S11 (id 0L: Absent).
     */
    @Test
    fun presentToNetwork_leavesNoPriorText_andNoRead() {
        launch()
        openVerseOn(1, 1, oneSource("Alpha"))
        assertEquals(1, textCount("Alpha first line"))
        show(req(0, uri = "https://music.example.invalid/rest/stream?id=77"), 2)
        await("track 1's words are gone") { textCount("Alpha first line") == 0 }
        assertEquals(listOf(0, 0, 0), counts())
        composeRule.mainClock.advanceTimeBy(600)
        composeRule.waitForIdle()
        assertEquals("the network track was never read", listOf(1L), reader.calls.toList())
    }

    /**
     * TA1 (what tested): the EMBEDDED pane (standalone flag collapsed) with a track whose reader would
     *   answer words: after 2 seconds of clock the reader has been called zero times, no record exists and no
     *   verse chrome exists.
     * TA2 (user-observable): the Library pane never reads a file for lyrics and never shows a lyric control.
     * TA3 (semantics): INV-RT-7 / Q7 (no feed in the pane), S16 (embedded folded into the trigger), brief item (e).
     */
    @Test
    fun embeddedPane_neverReads_neverComposes() {
        launch(embedded = true, collapsed = true)
        reader.reads[1L] = oneSource("Alpha")
        show(req(1), 1)
        composeRule.mainClock.advanceTimeBy(2_000)
        composeRule.waitForIdle()
        assertTrue("no read in the pane", reader.calls.isEmpty())
        assertNull(vm.lyricRecord.value)
        assertEquals(listOf(0, 0, 0), counts())
    }

    // ── Dormancy and seamlessness (the Regent's orders; battery seat B1 to B3) ───────────────

    /**
     * TA1 (what tested): (i) the transport controls are SHOWN and the track changes three times, then the verse
     *   toggle state is touched through the ViewModel: the reader is never invoked, the carrier record stays
     *   empty, and no verse chrome exists.
     * TA2 (user-observable): with the transport controls up the Engine opens no file for words however you skip.
     * TA3 (semantics): the Regent's dormancy items (1) and (2) ("inop until called upon"), witness row (i).
     */
    @Test
    fun controlsShown_trackChanges_neverInvokeTheReader() {
        launch(collapsed = false)
        reader.reads[1L] = oneSource("Alpha")
        for (i in 1L..3L) show(req(i), i)
        composeRule.mainClock.advanceTimeBy(1_000)
        composeRule.waitForIdle()
        assertTrue("the reader was never invoked", reader.calls.isEmpty())
        assertNull(vm.lyricRecord.value)
        assertEquals(listOf(0, 0, 0), counts())
    }

    /**
     * TA1 (what tested): (a) the controls hide on a track that was settled while they were shown: with the frame
     *   clock driven by hand, the reader is called within one frame of the collapse (no settle delay) and the
     *   verse control stands within six frames (96 ms), counted.
     * TA2 (user-observable): going ambient on a song that has words puts the lyric control up straight away,
     *   not a beat after the transport goes.
     * TA3 (semantics): the Regent's standing order (a), battery seat B1 (no settle delay anywhere); campaign
     *   section 4.8 as narrowed ("while the controls are hidden"). Frame counts are on the test's frame clock.
     */
    @Test
    fun settledTrack_controlArrivesWithinFrames_noDelay() {
        launch(collapsed = false)
        reader.reads[1L] = oneSource("Alpha")
        show(req(1), 1)
        composeRule.mainClock.advanceTimeBy(500)
        composeRule.waitForIdle()
        assertTrue(reader.calls.isEmpty())
        composeRule.mainClock.autoAdvance = false
        try {
            vm.setPlayerLevel(PlayerLevel.COLLAPSED)
            var frames = 0
            while (frames < MAX_FRAMES && count(TAG_TOGGLE) == 0) {
                composeRule.mainClock.advanceTimeByFrame()
                Thread.sleep(6)
                frames++
            }
            Log.i(TAG, "settled track: control after $frames frames; reader calls=${reader.calls.toList()}")
            assertEquals(listOf(1L), reader.calls.toList())
            assertTrue("the control stood within 6 frames (took $frames)", frames <= 6 && count(TAG_TOGGLE) == 1)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    /**
     * TA1 (what tested): (b) and (ii). A track is read once while collapsed; the controls come back (the verse
     *   control goes) and hide again: the control stands within three frames with NO second read; the same track
     *   announced again under a new queue entry (same key) reads nothing; navigating to another track then reads
     *   it once more (two reads in all).
     * TA2 (user-observable): going ambient, restoring and going ambient again on the same song brings the
     *   lyric control back at once without a blink, and the Engine does not reopen the file.
     * TA3 (semantics): the Regent's standing order (b), the battery seat's B2 (the VM's one-entry record), witness
     *   row (ii) (one invocation per key, none on a same-key announcement).
     */
    @Test
    fun recollapse_onTheSameTrack_isInstant_andReadsNothingMore() {
        launch()
        reader.reads[1L] = oneSource("Alpha")
        show(req(1), 1)
        await("control") { count(TAG_TOGGLE) == 1 }
        assertEquals(listOf(1L), reader.calls.toList())
        composeRule.runOnIdle { vm.setPlayerLevel(PlayerLevel.NORMAL) }
        await("restored: no chrome") { counts() == listOf(0, 0, 0) }
        composeRule.mainClock.autoAdvance = false
        try {
            vm.setPlayerLevel(PlayerLevel.COLLAPSED)
            var frames = 0
            while (frames < MAX_FRAMES && count(TAG_TOGGLE) == 0) {
                composeRule.mainClock.advanceTimeByFrame()
                Thread.sleep(6)
                frames++
            }
            assertTrue("the control stood within 3 frames (took $frames)", frames <= 3 && count(TAG_TOGGLE) == 1)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        composeRule.waitForIdle()
        assertEquals("no second read", listOf(1L), reader.calls.toList())
        show(req(1), 7) // the same key under a new queue entry
        composeRule.mainClock.advanceTimeBy(500)
        composeRule.waitForIdle()
        assertEquals("a same-key announcement reads nothing", listOf(1L), reader.calls.toList())
        reader.reads[2L] = oneSource("Beta")
        show(req(2), 2)
        await("track 2 read") { reader.calls.size == 2 }
        assertEquals(listOf(1L, 2L), reader.calls.toList())
    }

    /**
     * TA1 (what tested): (iii), INVERTED by X1. The controls are restored while a read is still in flight on a slow
     *   provider: no control exists while they are shown, even after the provider releases; the read FINISHES into
     *   the ViewModel's record (Present for that track) with the controls still shown; going ambient again stands
     *   the control within the wait for idle and the reader has been called exactly once in all (zero further calls).
     * TA2 (user-observable): restoring the transport while the Engine is still opening a file for words does not
     *   waste the work: when you go ambient again the lyric control stands at once and the file is not opened again.
     * TA3 (semantics): witness row (iii) as ruled by the Regent 2026-10-20 (a read begun on the listener's call
     *   finishes into the record; seamlessness before efficiency), the battery seat's B2 (the record carries the
     *   key guard), supersedes "cancelled, one redundant read". Does NOT attest the file read itself (stubbed).
     */
    @Test
    fun uncollapseMidRead_finishesIntoTheRecord_recollapseIsInstant_noFurtherRead() {
        launch()
        val gate = CompletableDeferred<Unit>().also { reader.gates[1L] = it }
        reader.reads[1L] = oneSource("Alpha")
        show(req(1), 1)
        await("read in flight") { reader.calls.size == 1 }
        composeRule.runOnIdle { vm.setPlayerLevel(PlayerLevel.NORMAL) }
        composeRule.waitForIdle()
        assertNull("still in flight: nothing recorded", vm.lyricRecord.value)
        gate.complete(Unit)
        await("the read finished into the record") { vm.lyricRecord.value != null }
        assertEquals(req(1).trackKey, vm.lyricRecord.value?.trackKey)
        assertNotNull(vm.lyricRecord.value?.read)
        assertEquals("the controls are shown: no chrome", listOf(0, 0, 0), counts())
        composeRule.runOnIdle { vm.setPlayerLevel(PlayerLevel.COLLAPSED) }
        await("the control stands with no second read") { count(TAG_TOGGLE) == 1 }
        assertEquals("zero further reader calls", listOf(1L), reader.calls.toList())
    }

    /**
     * TA1 (what tested): B8. 20 position ticks with the controls SHOWN: the overlay shell and the band sites
     *   record zero recompositions across them; then with the verse shown on a synced text, 20 more ticks: the
     *   overlay shell records zero recompositions across them while the band's slot and content recompose. Counted
     *   through the harness options' `onRecompose` hook (null in production).
     * TA2 (user-observable): lyrics following the song cost the screen around them nothing, and a hidden
     *   verse costs the song's clock nothing.
     * TA3 (semantics): the battery seat's B8 and the Regent's dormancy item (3) (position work only while the band
     *   exists); VerseHost KDoc (a position tick recomposes the slot and the leaf, not the host or the screen).
     */
    @Test
    fun positionTicks_reachTheBandAlone() {
        val options = WiredOptions()
        launch(collapsed = false, options = options)
        reader.reads[1L] = synced
        show(req(1), 1)
        composeRule.waitForIdle()
        val shellBefore = options.recompositions(SITE_OVERLAY)
        ticks(0L, 20)
        val shown = listOf(SITE_OVERLAY, SITE_SLOT, SITE_BAND, SITE_CONTENT).associateWith(options::recompositions)
        Log.i(TAG, "RECOMPOSITION controls shown: before overlay=$shellBefore, after 20 ticks $shown")
        assertEquals("controls shown: the overlay shell is untouched by 20 ticks", shellBefore, options.recompositions(SITE_OVERLAY))
        assertEquals("controls shown: no band site ran", 0, options.recompositions(SITE_SLOT) + options.recompositions(SITE_BAND) + options.recompositions(SITE_CONTENT))

        composeRule.runOnIdle { vm.setPlayerLevel(PlayerLevel.COLLAPSED) }
        await("control") { count(TAG_TOGGLE) == 1 }
        tapToggle()
        await("band") { count(TAG_BAND) == 1 }
        composeRule.waitForIdle()
        val overlay0 = options.recompositions(SITE_OVERLAY)
        val slot0 = options.recompositions(SITE_SLOT)
        val content0 = options.recompositions(SITE_CONTENT)
        ticks(20_000L, 20)
        val overlayDelta = options.recompositions(SITE_OVERLAY) - overlay0
        val slotDelta = options.recompositions(SITE_SLOT) - slot0
        val contentDelta = options.recompositions(SITE_CONTENT) - content0
        Log.i(TAG, "RECOMPOSITION verse shown, 20 ticks: overlay +$overlayDelta, slot +$slotDelta, content +$contentDelta")
        assertEquals("verse shown: the overlay shell is untouched by 20 ticks", 0, overlayDelta)
        assertTrue("verse shown: the slot recomposes per tick (+$slotDelta)", slotDelta >= 10)
        assertTrue("verse shown: the content recomposes per tick (+$contentDelta)", contentDelta >= 10)
    }

    // ── The swap and the restore ─────────────────────────────────────────────────────────

    /**
     * TA1 (what tested): a track with two sources: the swap is composed only when the verse is shown
     *   (not before the toggle); its state description changes when tapped; the ViewModel's swap flow holds the
     *   track's key and the band shows the alternate's lines and none of the primary's; a track with one source
     *   composes no swap; the next track shows its own first source and the ViewModel's swap flow is null.
     * TA2 (user-observable): the control to read the other source appears only when there is another source,
     *   says which one is showing, applies to this song only, and the next song opens on its own first source.
     * TA3 (semantics): section 4.5.1 (the swap per track, cleared on a track change; no per-folder memory),
     *   S13 (stored with its track), brief item (d'). Does NOT attest the carriers' wording (Linguistica).
     */
    @Test
    fun swap_composedOnlyWithAnAlternate_perTrack() {
        launch()
        reader.reads[1L] = twoSources("Primary", "Alternate")
        show(req(1), 1)
        await("control") { count(TAG_TOGGLE) == 1 }
        assertEquals("hidden verse: no swap", 0, count(TAG_SWAP))
        tapToggle()
        await("swap and band") { count(TAG_SWAP) == 1 && count(TAG_BAND) == 1 }
        val before = composeRule.onNodeWithTag(TAG_SWAP).fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription)
        assertEquals(1, textCount("Primary first line"))
        composeRule.onNodeWithTag(TAG_SWAP).performClick()
        await("the alternate shows") { textCount("Alternate first line") == 1 }
        val after = composeRule.onNodeWithTag(TAG_SWAP).fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription)
        assertNotNull(before)
        assertTrue("the readout names the shown source ($before, then $after)", before != after)
        assertEquals(0, textCount("Primary first line"))
        assertEquals(req(1).trackKey, vm.lyricAltTrackKey.value)

        reader.reads[2L] = oneSource("Solo")
        show(req(2), 2)
        await("band for the one-source track") { textCount("Solo first line") == 1 }
        assertEquals("one source: no swap", 0, count(TAG_SWAP))
        assertNull("the swap is per track", vm.lyricAltTrackKey.value)

        reader.reads[3L] = twoSources("Primary3", "Alternate3")
        show(req(3), 3)
        await("track 3 opens on its own first source") { textCount("Primary3 first line") == 1 && count(TAG_SWAP) == 1 }
    }

    /**
     * TA1 (what tested): with the verse shown and the swap on, restoring the controls (`setPlayerLevel(PlayerLevel.NORMAL)`)
     *   removes the control, band and swap and leaves the ViewModel's verse flag, swap choice AND carrier record as
     *   they were; collapsing again, with no tap, composes the control as "Hide lyrics", the band and the swap, and
     *   the band shows the alternate's lines again (the swap kept its track).
     * TA2 (user-observable): bringing the transport back hides the lyrics with the zone, and the next time you go
     *   ambient they are already there, on the source you chose, without a tap.
     * TA3 (semantics): POSE-7 (the Regent 2026-10-21: the verse choice ends only with the process; the restore clear
     *   is struck), amending section 4.7's last paragraph; section 4.5.1 (the swap is per track, untouched by a
     *   restore); B2. Does NOT attest the one-frame cut at the restore edge (D42 KEEP, the Regent's eye).
     */
    @Test
    fun restore_leavesTheVerse_nextAmbientShowsItWithoutATap() {
        launch()
        openVerseOn(1, 1, twoSources("Primary", "Alternate"))
        composeRule.onNodeWithTag(TAG_SWAP).performClick()
        composeRule.waitForIdle()
        assertTrue(vm.isVerseShown.value)
        assertEquals(req(1).trackKey, vm.lyricAltTrackKey.value)
        composeRule.runOnIdle { vm.setPlayerLevel(PlayerLevel.NORMAL) }
        await("restored: no verse chrome") { counts() == listOf(0, 0, 0) }
        assertTrue("the restore leaves the verse choice alone (POSE-7)", vm.isVerseShown.value)
        assertEquals("the restore leaves the swap alone", req(1).trackKey, vm.lyricAltTrackKey.value)
        assertNotNull("the record outlives the restore", vm.lyricRecord.value)
        composeRule.runOnIdle { vm.setPlayerLevel(PlayerLevel.COLLAPSED) }
        await("ambient again: the verse is there without a tap") { counts() == listOf(1, 1, 1) }
        assertEquals(1, composeRule.onAllNodesWithContentDescription("Hide lyrics").fetchSemanticsNodes().size)
        await("the alternate shows again") { textCount("Alternate first line") == 1 }
    }

    /**
     * TA1 (what tested): S15. The verse open on the synced text with the machine observed: finger 0 goes down on
     *   the band (TOUCHED); a second finger goes down on the band and the first lifts (still TOUCHED: a finger
     *   remains); the second lifts (TOUCHED ends). Then finger 0 goes down on the band again and, while it is
     *   held, a second pointer taps the collapse chevron ("Expand transport controls"): the controls are restored,
     *   the chrome is gone (counts 0/0/0), the ViewModel's verse flag is STILL set (POSE-7) and the machine disposed
     *   (`onMachine(null)`); finger 0's lift afterwards changes nothing; collapsing again, with no tap, composes the
     *   control as "Hide lyrics" and the band, and a fresh machine is reported for the new leaf.
     * TA2 (user-observable): a second finger on the lyrics, or bringing the transport back with one finger still
     *   resting on them, never leaves the Engine confused: the lyrics go with the zone, cleanly, and are back the
     *   next time the controls hide.
     * TA3 (semantics): the leaf's press tracking (`awaitPointerEventScope`: TOUCHED until EVERY pointer is up,
     *   section 4.7 #16), the restore leaving the sticky state alone (POSE-7, the Regent 2026-10-21, amending section
     *   4.7's last paragraph), and the leaf's disposal with a pointer still down (the machine goes with the leaf).
     *   Docketed as S15 at the G3 Scrutator read; realised here as the multi-touch restore the name describes. Does
     *   NOT attest a hand's timing.
     */
    @Test
    fun multiTouch_restoreUnderAHeldFinger_closesTheBandCleanly() {
        val options = WiredOptions()
        launch(options = options)
        openVerseOn(1, 1, synced)
        val band = bandBounds()
        val machine = checkNotNull(options.machine)
        composeRule.onRoot().performTouchInput { down(0, Offset(band.center.x, band.center.y - 8f)) }
        composeRule.waitForIdle()
        assertEquals(VersePhase.TOUCHED, machine.state.phase)
        composeRule.onRoot().performTouchInput { down(1, Offset(band.center.x, band.center.y + 8f)); up(0) }
        composeRule.waitForIdle()
        assertEquals("a finger remains: still touched", VersePhase.TOUCHED, machine.state.phase)
        composeRule.onRoot().performTouchInput { up(1) }
        composeRule.waitForIdle()
        assertNotEquals("every finger up: the touch ends", VersePhase.TOUCHED, machine.state.phase)

        val chevron = composeRule.onNodeWithContentDescription("Expand transport controls").fetchSemanticsNode().boundsInRoot.center
        composeRule.onRoot().performTouchInput { down(0, Offset(band.center.x, band.center.y)) }
        composeRule.waitForIdle()
        assertEquals(VersePhase.TOUCHED, machine.state.phase)
        composeRule.onRoot().performTouchInput { down(1, chevron); up(1) }
        await("restored under a held finger: no chrome") { counts() == listOf(0, 0, 0) }
        assertTrue("the restore leaves the verse choice alone (POSE-7)", vm.isVerseShown.value)
        assertFalse(vm.isPlayerCollapsed.value)
        assertNull("the leaf is gone and its machine with it", options.machine)
        composeRule.onRoot().performTouchInput { up(0) }
        composeRule.waitForIdle()
        assertEquals("the lift changes nothing", listOf(0, 0, 0), counts())
        assertFalse(vm.isPlayerCollapsed.value)
        assertTrue(vm.isVerseShown.value)
        composeRule.runOnIdle { vm.setPlayerLevel(PlayerLevel.COLLAPSED) }
        await("ambient again: the band is back without a tap") { count(TAG_TOGGLE) == 1 && count(TAG_BAND) == 1 }
        assertEquals(1, composeRule.onAllNodesWithContentDescription("Hide lyrics").fetchSemanticsNodes().size)
        assertNotNull("a fresh leaf, a fresh machine", options.machine)
    }

    // ── Tracking, recentre, the hold and the gestures ────────────────────────────────────

    /**
     * TA1 (what tested): the synced adversarial text, reduce-motion forced: the verse follows a seeded
     *   engine position (12 s: the CJK line centred); the track then changes while the engine still reports
     *   12 s (a Heretical-style separate writer): the new track's verse is on its FIRST line, centred, and the
     *   old track's active line is not.
     * TA2 (user-observable): a new song starts its lyrics at the top, never at the place the last song
     *   had reached.
     * TA3 (semantics): brief item (f) (instant recentre on a track change, realised by the band's
     *   `key(contentKey)`, the strike of `TrackChanged`), S10 (position gated at 0 until the engine reports),
     *   INV-IV-1 sequencing. Does NOT attest the glide animation (reduce-motion forced).
     */
    @Test
    fun trackChange_recentresOnTheFirstLine() {
        launch(options = WiredOptions())
        openVerseOn(1, 1, synced)
        vm.seedPositionForTest(12_000L, 60_000L)
        await("CJK line centred at 12 s") { centred(VerseFixtures.LINE_CJK) }
        reader.reads[2L] = synced
        show(req(2), 2)
        await("track 2's first line centred") { centred(VerseFixtures.LINE_15) }
        assertFalse("not the old place", centred(VerseFixtures.LINE_CJK))
    }

    /**
     * TA1 (what tested): (c) the verse is opened mid-song: the engine reports 12 s before the toggle is tapped;
     *   right after the tap the band is composed with the CJK line (the 12 s line) centred, and the first line is
     *   not; hiding the verse, letting the clock reach 15 s and showing it again opens on the line then being
     *   sung (still the CJK line). A frame is not sampled: this is the settled state one idle after the event, the
     *   frame-level proof being the band's entry positioning before first draw (section 4.7 #16h) and the JVM
     *   resume rows.
     * TA2 (user-observable): lyrics shown halfway through a song open on the line being sung, not at the top with
     *   a jump.
     * TA3 (semantics): the standing order (c); battery seat B3 (the band's first composition sees the live position).
     */
    @Test
    fun showVerseMidSong_opensOnTheActiveLine() {
        launch(options = WiredOptions())
        reader.reads[1L] = synced
        show(req(1), 1)
        await("control") { count(TAG_TOGGLE) == 1 }
        vm.seedPositionForTest(12_000L, 60_000L)
        composeRule.waitForIdle()
        tapToggle()
        assertTrue("opened mid-song on the 12 s line", centred(VerseFixtures.LINE_CJK))
        assertFalse(centred(VerseFixtures.LINE_15))
        tapToggle() // hide
        assertEquals(0, count(TAG_BAND))
        ticks(12_000L, 3)
        tapToggle() // show again
        assertTrue("shown again on the 15 s line (still the CJK line)", centred(VerseFixtures.LINE_CJK))
        assertFalse(centred(VerseFixtures.LINE_15))
    }

    /**
     * TA1 (what tested): after a tap on the seek bar at 20 percent of a 60 s track (found by probing upward from
     *   the zone: the log names the y), the verse is on the 12 s line (CJK centred) while the engine still
     *   reports a stale non-zero 1.5 s (the hold, S4); an engine report of 0 keeps it there; the first non-zero
     *   report that is not the target (3 s) releases it to the engine's line (the 0 s line, centred); a later 17 s
     *   puts the verse on the 16 s line (RTL centred).
     * TA2 (user-observable): tapping the seek bar puts the lyrics on the line you tapped at once, does not
     *   bounce back to the old line while the engine catches up, and waits through the dead second a USB DAC
     *   reports after a skip, then follows the song.
     * TA3 (semantics): S4 (hold armed synchronously from the serial, target stamped in ms at seek time,
     *   released by convergence or a non-zero report after a zero), D-GH-1 (the slider's tap/anchor path
     *   unchanged: `pinAnchor` then `onSeekMs`), D5/D5b. Does NOT attest USB itself (the zero is seeded).
     */
    @Test
    fun seekTap_holdsTheTappedLine_untilTheEngineSpeaks() {
        launch(options = WiredOptions())
        openVerseOn(1, 1, synced)
        vm.seedPositionForTest(1_000L, 60_000L)
        await("0 s line centred") { centred(VerseFixtures.LINE_15) }
        sliderYFor(0.2f)
        assertTrue("CJK line held after the tap", centred(VerseFixtures.LINE_CJK))
        vm.seedPositionForTest(1_500L, 60_000L) // a stale, non-zero snapshot
        composeRule.waitForIdle()
        assertTrue("a stale snapshot does not release the hold", centred(VerseFixtures.LINE_CJK))
        vm.seedPositionForTest(0L, 60_000L) // the zero window
        composeRule.waitForIdle()
        assertTrue("a zero report keeps the hold", centred(VerseFixtures.LINE_CJK))
        vm.seedPositionForTest(3_000L, 60_000L)
        await("the first non-zero report after a zero releases to the engine") { centred(VerseFixtures.LINE_15) }
        vm.seedPositionForTest(17_000L, 60_000L)
        await("follows the engine") { centred(VerseFixtures.LINE_RTL) }
    }

    /**
     * TA1 (what tested): P2-2. The verse is hidden (the control stands), the engine reports 0 (the USB zero
     *   window), a seek is tapped on the bar at 27 percent (the bar found by an earlier probe in this test), and the
     *   verse is then shown while the engine still reports 0: the band's settled first state is the 16 s line (RTL centred),
     *   not the first line; the first non-zero report after the zero releases it to the engine's line.
     * TA2 (user-observable): choosing a place on the bar while the lyrics are hidden and opening them a moment
     *   later shows the line you chose, not the first line.
     * TA3 (semantics): battery seat B3 / P2-2 (the `seekSerial`-derived hold lives at screen level, so a hidden-time
     *   seek is held); X3: the one evidence the resumed hold trusts is the engine reporting 0, so the row no longer
     *   depends on real time (the freshness horizon is struck).
     */
    @Test
    fun seekWhileHidden_thenShown_inTheZeroWindow_holdsTheTarget() {
        launch(options = WiredOptions())
        openVerseOn(1, 1, synced)
        vm.seedPositionForTest(1_000L, 60_000L)
        await("0 s line centred") { centred(VerseFixtures.LINE_15) }
        val y = sliderYFor(0.2f) // warm-up: finds the bar and leaves a hold on the 12 s line
        vm.seedPositionForTest(12_000L, 60_000L) // converged: the warm-up hold releases
        composeRule.waitForIdle()
        vm.seedPositionForTest(13_000L, 60_000L)
        composeRule.waitForIdle()
        tapToggle() // hide the verse
        assertEquals(0, count(TAG_BAND))
        vm.seedPositionForTest(0L, 60_000L) // the zero window
        composeRule.waitForIdle()
        val zone = collapsedZone()
        composeRule.onRoot().performTouchInput { down(Offset(zone.left + zone.width * 0.27f, y)); up() }
        composeRule.waitForIdle()
        tapToggle() // show it again while the engine still reports 0: the zero-window evidence (X3; no horizon)
        assertTrue("shown on the chosen 16 s line, not the first", centred(VerseFixtures.LINE_RTL))
        assertFalse(centred(VerseFixtures.LINE_15))
        vm.seedPositionForTest(3_000L, 60_000L)
        await("released to the engine's line") { centred(VerseFixtures.LINE_15) }
    }

    /**
     * TA1 (what tested): a drag on the seek bar from 80 to 30 percent of a 60 s track: while the finger is still
     *   down the verse shows the 18 s line (RTL centred) with the engine reporting 1 s (D22, follow the thumb); on
     *   lift it stays there (the stamped release target) while the engine still reports a stale 1 s.
     * TA2 (user-observable): scrubbing the bar makes the lyrics glide with the thumb, and letting go leaves
     *   them where the thumb stopped.
     * TA3 (semantics): campaign section 4.4 (1) "one truth", D22 / S19 (follow-the-thumb holds in TRACKING; the
     *   machine's TOUCHED phase is not involved because the finger is on the bar, not the band), S4. Uses the
     *   seek-bar probing of [sliderYFor] to find the bar.
     */
    @Test
    fun scrub_followsTheThumb_thenHoldsOnLift() {
        launch(options = WiredOptions())
        openVerseOn(1, 1, synced)
        vm.seedPositionForTest(1_000L, 60_000L)
        await("0 s line centred") { centred(VerseFixtures.LINE_15) }
        val y = sliderYFor(0.2f) // also leaves the verse held on the 12 s line
        val zone = collapsedZone()
        val x0 = zone.left + zone.width * 0.8f
        val dx = zone.width * -0.5f / SCRUB_STEPS
        composeRule.onRoot().performTouchInput {
            down(Offset(x0, y))
            repeat(SCRUB_STEPS) { moveBy(Offset(dx, 0f)) }
        }
        composeRule.waitForIdle()
        assertTrue("the verse follows the thumb to 18 s", centred(VerseFixtures.LINE_RTL))
        composeRule.onRoot().performTouchInput { up() }
        composeRule.waitForIdle()
        assertTrue("the release target is held", centred(VerseFixtures.LINE_RTL))
    }

    /**
     * TA1 (what tested): with the verse shown on a synced text and the machine observed: a vertical drag on the
     *   band moves the list off the active line while the finger is down AND the machine is in TOUCHED (the
     *   pointer-to-machine-to-list path, Logis F5; the log lines tagged PATH are the artifact), and after lift the
     *   phase is one of SETTLING / DWELL; on a fresh band a tap leaves the phase TRACKING and the active line
     *   centred; a horizontal swipe on the band leaves the phase TRACKING and the active line centred; the seeded
     *   engine position never moves (nothing on the band reaches a seek).
     * TA2 (user-observable): you can read ahead and back by dragging the lyrics, which pauses them following the
     *   song; a tap or a sideways swipe on them changes nothing and never moves the music.
     * TA3 (semantics): INV-IV-6 (no gesture on the verse calls a seek: the engine position is the witness here,
     *   the grep is `VerseWiringStructureTest`), section 4.7 (pointer pauses tracking), the interaction
     *   ownership of brief item (e). Does NOT attest the dwell or ceiling figures (F6, ratified on device); timers
     *   are not lifecycle-gated (B7: nothing gates them, structurally asserted).
     */
    @Test
    fun bandGestures_dragPauses_tapAndHorizontalAreInert() {
        val options = WiredOptions()
        launch(options = options)
        openVerseOn(1, 1, synced)
        vm.seedPositionForTest(12_000L, 60_000L)
        await("CJK line centred") { centred(VerseFixtures.LINE_CJK) }
        val machine = options.machine
        assertNotNull("the leaf reported its machine", machine)
        assertEquals(VersePhase.TRACKING, machine!!.state.phase)

        val band = bandBounds()
        val at = band.center
        composeRule.onRoot().performTouchInput {
            down(at)
            repeat(8) { moveBy(Offset(0f, -40f)) } // far enough that the active line leaves the band (the dwell-entry guard)
        }
        composeRule.waitForIdle()
        val phaseDown = machine.state.phase
        val cjkY = composeRule.onAllNodesWithText(VerseFixtures.LINE_CJK).fetchSemanticsNodes().firstOrNull()?.boundsInRoot?.center?.y
        val offsetMid = if (cjkY == null) Float.MAX_VALUE else abs(cjkY - band.center.y)
        Log.i(TAG, "PATH: pointer drag on the band -> machine=$phaseDown, active line off-centre by ${offsetMid}px")
        assertEquals("a pointer down on the band pauses tracking", VersePhase.TOUCHED, phaseDown)
        assertTrue("the list moved under the finger ($offsetMid px)", offsetMid > CENTRE_TOL_PX)
        composeRule.onRoot().performTouchInput { up() }
        composeRule.waitForIdle()
        val phaseUp = machine.state.phase
        Log.i(TAG, "PATH: lift -> machine=$phaseUp")
        assertTrue("after lift the machine settles or dwells ($phaseUp)", phaseUp == VersePhase.SETTLING || phaseUp == VersePhase.DWELL)

        // Fresh band for the inert gestures (a new track re-keys the band and its machine).
        reader.reads[2L] = synced
        show(req(2), 2)
        await("track 2's first line centred") { centred(VerseFixtures.LINE_15) }
        val machine2 = options.machine!!
        assertEquals(VersePhase.TRACKING, machine2.state.phase)
        val engineBefore = vm.positionMs.value
        composeRule.onRoot().performTouchInput { down(at); up() }
        composeRule.waitForIdle()
        assertEquals("a tap leaves tracking", VersePhase.TRACKING, machine2.state.phase)
        assertTrue(centred(VerseFixtures.LINE_15))
        composeRule.onRoot().performTouchInput {
            down(at)
            repeat(6) { moveBy(Offset(-24f, 0f)) }
            up()
        }
        composeRule.waitForIdle()
        assertEquals("a horizontal swipe is inert", VersePhase.TRACKING, machine2.state.phase)
        assertTrue(centred(VerseFixtures.LINE_15))
        assertEquals("nothing on the band moved the engine", engineBefore, vm.positionMs.value)
    }

    // ── Arrival, the gate and the real facade (the G3 fixup: X4, X5, X9) ─────────────────────

    /**
     * TA1 (what tested): X4. With reduce-motion OFF: the very first show (a tap on the control) reports an arrival
     *   alpha of exactly 1 (the band's own fade already carries it: never squared); then a sticky advance to a track
     *   whose read is gated: the old text is gone and the chrome holds; with the frame clock driven by hand and the
     *   gate released, the first frame that has the new text reports an arrival alpha BELOW 1, and the alpha reaches
     *   1 within a bounded number of frames.
     * TA2 (user-observable): after you skip, the next song's lyrics fade in rather than snapping in, and the very
     *   first time you open the lyrics they do not fade twice.
     * TA3 (semantics): the Geometricus G-F1 (arrival fade for the incoming text) as folded; the lock's fade-only
     *   composition. Witnessed through the harness hook `onBandArrival` (the animated value the band draws at, read
     *   in composition only under harness options), not through pixels; the G1-T stills are the host class's.
     */
    @Test
    fun incomingText_fadesIn_afterAStickyAdvance_theFirstShowIsNotSquared() {
        val options = WiredOptions(reduceMotion = false)
        launch(options = options)
        openVerseOn(1, 1, oneSource("Alpha"))
        assertEquals("the first show already fades through the band's alpha: not squared", 1f, options.arrivals.first())

        val gate = CompletableDeferred<Unit>().also { reader.gates[2L] = it }
        reader.reads[2L] = oneSource("Beta")
        show(req(2), 2)
        await("read 2 in flight") { reader.calls.size == 2 }
        assertEquals("the old text is gone and the chrome holds", listOf(1, 0, 0), counts())
        options.arrivals.clear()
        composeRule.mainClock.autoAdvance = false
        try {
            gate.complete(Unit)
            var frames = 0
            while (frames < MAX_FRAMES && options.arrivals.isEmpty()) {
                composeRule.mainClock.advanceTimeByFrame()
                Thread.sleep(6)
                frames++
            }
            assertFalse("the new text composed", options.arrivals.isEmpty())
            val first = options.arrivals.first()
            Log.i(TAG, "arrival: first alpha $first after $frames frames")
            assertTrue("the first frame with the new text is below full alpha ($first)", first < 1f)
            frames = 0
            while (frames < FADE_FRAMES && options.arrivals.last() < 1f) {
                composeRule.mainClock.advanceTimeByFrame()
                Thread.sleep(6)
                frames++
            }
            assertEquals("the arrival reaches full alpha", 1f, options.arrivals.last())
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        composeRule.waitForIdle()
        assertEquals(1, textCount("Beta first line"))
    }

    /**
     * TA1 (what tested): X4, reduce-motion ON: the same sticky advance reports an arrival alpha of exactly 1 on the
     *   first frame that has the new text (the fade is a snap), and the first show likewise.
     * TA2 (user-observable): with reduce-motion on, lyrics appear whole, with no fade at all.
     * TA3 (semantics): the host's reduce-motion convention (every motion becomes a snap); G-F1.
     */
    @Test
    fun incomingText_isFullAtOnce_underReduceMotion() {
        val options = WiredOptions(reduceMotion = true)
        launch(options = options)
        openVerseOn(1, 1, oneSource("Alpha"))
        val gate = CompletableDeferred<Unit>().also { reader.gates[2L] = it }
        reader.reads[2L] = oneSource("Beta")
        show(req(2), 2)
        await("read 2 in flight") { reader.calls.size == 2 }
        options.arrivals.clear()
        composeRule.mainClock.autoAdvance = false
        try {
            gate.complete(Unit)
            var frames = 0
            while (frames < MAX_FRAMES && options.arrivals.isEmpty()) {
                composeRule.mainClock.advanceTimeByFrame()
                Thread.sleep(6)
                frames++
            }
            assertFalse(options.arrivals.isEmpty())
            assertEquals("full alpha on the first frame", 1f, options.arrivals.first())
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    /**
     * TA1 (what tested): X5. The verse is shown on track 1's synced text; track 2 is displayed while the engine still
     *   reports track 1's position, and its read is slow; the engine ticks on to the 12 s mark while the read is
     *   pending; the read is released and the frame clock is driven by hand: at EVERY frame from the band's first
     *   the first line is not the centred one (no frame of line 0 followed by a slide), and the 12 s line is centred
     *   within a bounded number of frames.
     * TA2 (user-observable): after a skip whose lyrics load slowly, the lyrics open on the line being sung, with no
     *   flash of the first line and no slide.
     * TA3 (semantics): S10 (position gated at 0 until the engine reports) with its arming moved to the key change
     *   (Sc-F5 = G-F2 = E-F3); campaign section 4.7 #16h. Frames are sampled here (the frame clock is stepped), where
     *   the original G3 rows could only witness settled states.
     */
    @Test
    fun slowReadAfterAStickyAdvance_theBandOpensOnTheLiveLine_neverOnLineZero() {
        launch(options = WiredOptions())
        openVerseOn(1, 1, synced)
        vm.seedPositionForTest(1_000L, 60_000L)
        await("0 s line centred") { centred(VerseFixtures.LINE_15) }

        val gate = CompletableDeferred<Unit>().also { reader.gates[2L] = it }
        reader.reads[2L] = synced
        show(req(2), 2)
        await("read 2 in flight") { reader.calls.size == 2 }
        assertEquals("the band waits with the chrome held", listOf(1, 0, 0), counts())
        for (ms in listOf(4_000L, 8_000L, 12_000L)) {
            vm.seedPositionForTest(ms, 60_000L)
            composeRule.waitForIdle()
        }
        composeRule.mainClock.autoAdvance = false
        try {
            gate.complete(Unit)
            var frames = 0
            while (frames < MAX_FRAMES && count(TAG_BAND) == 0) {
                composeRule.mainClock.advanceTimeByFrame()
                Thread.sleep(6)
                frames++
            }
            assertEquals("the band is born", 1, count(TAG_BAND))
            var sawFirstLine = false
            var sawLive = false
            for (i in 1..LANDING_FRAMES) {
                if (centred(VerseFixtures.LINE_15)) sawFirstLine = true
                if (centred(VerseFixtures.LINE_CJK)) sawLive = true
                composeRule.mainClock.advanceTimeByFrame()
                Thread.sleep(6)
            }
            Log.i(TAG, "late band: first line centred at some frame=$sawFirstLine, live line centred=$sawLive")
            assertFalse("no frame of line 0 under a band born late", sawFirstLine)
            assertTrue("the 12 s line is the centred one", sawLive)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    /**
     * TA1 (what tested): G-A1. Reduce-motion OFF, the verse opened on track 1; an advance to a lyricless track
     *   (settled Absent) ends the band (counts 0/0/0, the exit fade run out); then an advance to track 3 whose read
     *   is gated, with the frame clock driven by hand: the chrome returns (the control alone, no text; the band's
     *   own fade starts again from zero), a few frames later (well inside the 200 ms fade) the gate is released,
     *   and the first arrival alpha
     *   reported for the new text is BELOW 1, reaching 1 within a bounded number of frames; the row asserts the text
     *   landed inside the band's fade, so it cannot pass vacuously after the ramp.
     * TA2 (user-observable): after an instrumental interlude, the next song's lyrics fade in rather than snapping
     *   in part-way bright when they land while the strip is still rising.
     * TA3 (semantics): G-A1 (the arrival fade is skipped only for a text born WITH the band, at an outer alpha of
     *   exactly zero, never for one born mid-ramp); G-F1 as folded. Witnessed through `onBandArrival` as the X4 rows
     *   are. Fails with the G3 predicate (`< 1f`: a mid-ramp birth started full, at exactly 1).
     */
    @Test
    fun interludeArrival_midRamp_fadesIn_notBornFull() {
        val options = WiredOptions(reduceMotion = false)
        launch(options = options)
        openVerseOn(1, 1, oneSource("Alpha"))
        show(req(2), 2) // no words: settled Absent
        await("the interlude ends the band") { counts() == listOf(0, 0, 0) }
        composeRule.mainClock.advanceTimeBy(VerseTuning.BAND_FADE_MS * 2L)
        composeRule.waitForIdle()

        val gate = CompletableDeferred<Unit>().also { reader.gates[3L] = it }
        reader.reads[3L] = oneSource("Gamma")
        options.arrivals.clear()
        composeRule.mainClock.autoAdvance = false
        try {
            show(req(3), 3)
            var frames = 0
            while (frames < MAX_FRAMES && !(reader.calls.size == 3 && count(TAG_TOGGLE) == 1)) {
                composeRule.mainClock.advanceTimeByFrame()
                Thread.sleep(6)
                frames++
            }
            assertEquals("read 3 in flight", 3, reader.calls.size)
            assertEquals("the chrome holds through the read (the band's own fade is rising again; no text yet)", listOf(1, 0, 0), counts())
            repeat(MID_RAMP_FRAMES) { composeRule.mainClock.advanceTimeByFrame() }
            gate.complete(Unit)
            frames = 0
            while (frames < MAX_FRAMES && options.arrivals.isEmpty()) {
                composeRule.mainClock.advanceTimeByFrame()
                Thread.sleep(6)
                frames++
            }
            assertFalse("the new text composed", options.arrivals.isEmpty())
            val first = options.arrivals.first()
            Log.i(TAG, "interlude arrival: first alpha $first after $frames frames, mid-ramp lead $MID_RAMP_FRAMES frames")
            assertTrue(
                "premise: the text landed inside the band's fade (lead $MID_RAMP_FRAMES + $frames frames of ${VerseTuning.BAND_FADE_MS / 16})",
                MID_RAMP_FRAMES + frames < VerseTuning.BAND_FADE_MS / 16,
            )
            assertTrue("the text born mid-ramp fades in: first alpha below 1 ($first)", first < 1f)
            frames = 0
            while (frames < FADE_FRAMES && options.arrivals.last() < 1f) {
                composeRule.mainClock.advanceTimeByFrame()
                Thread.sleep(6)
                frames++
            }
            assertEquals("the arrival reaches full alpha", 1f, options.arrivals.last())
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        composeRule.waitForIdle()
        assertEquals(1, textCount("Gamma first line"))
    }

    /**
     * TA1 (what tested): X9(a), the one STUB-FREE wired row. The ViewModel's reader is the REAL
     *   `LibrarySyncManager.readLyricCandidatesForSong` over a real in-memory Room `AppDatabase` holding one
     *   `SongEntity` whose uri is a `file://` fixture FLAC carrying an embedded `LYRICS` Vorbis comment (invented
     *   words): on the real screen the control appears, a tap opens the band and the embedded words are drawn. The
     *   legacy `file://` row has no parent to list, so the sidecar leg could not look and the answer is UNSETTLED
     *   (asserted on the facade directly): the words are shown from the feed's provisional entry and the ViewModel's
     *   record stays EMPTY (X2), and the next collapse reads again and shows them again.
     * TA2 (user-observable): a song whose lyrics live inside the file shows its lyric control and its words end to
     *   end through the real chain, and a folder the Engine could not look in does not hide them.
     * TA3 (semantics): the whole chain at once (facade, ViewModel seam, feed, host, band), with no stand-in for the
     *   reader (Sc-F3 / J-P1-3); X2 (an unsettled answer is shown and not cached). Does NOT attest the SAF listing
     *   (the Robolectric facade rows and the device leg do).
     */
    @Test
    fun realFacade_embeddedTag_controlBandAndTextAppear_unsettledIsNotRecorded() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).allowMainThreadQueries().build()
        val fixture = File(ctx.cacheDir, "g3_real_facade_${System.nanoTime()}.flac")
        try {
            fixture.writeBytes(flacWithLyrics("Wired real first line\nWired real second line"))
            val row = SongEntity(
                id = 7L, title = "T", artist = "A", album = "Al", albumId = 0L, durationMs = 1_000L,
                uri = fixture.toURI().toString(), albumArtUri = null, embeddedArtPath = null, artResolved = false,
                canonicalLocation = "/storage/emulated/0/Music", dateAdded = 1L, bitDepth = null, sampleRate = null,
                fileName = "Song.flac", sourceType = SongEntity.SOURCE_FILESYSTEM,
            )
            runBlocking { db.songDao().upsert(listOf(row)) }
            val lsm = LibrarySyncManager(ctx = ctx, songDao = db.songDao(), upgradeStateStore = LibraryUpgradeStateStore(ctx))
            val direct = runBlocking { lsm.readLyricCandidatesForSong(7L) }
            assertNotNull("the facade reads the embedded tag", direct.read)
            assertFalse("a legacy file:// row cannot list a folder: unsettled", direct.settled)

            launch()
            vm.bindLyricReaderForTest { lsm.readLyricCandidatesForSong(it) } // the real facade, no stub
            show(req(7), 1)
            await("the control stands") { count(TAG_TOGGLE) == 1 }
            tapToggle()
            await("the band shows the embedded words") { count(TAG_BAND) == 1 && textCount("Wired real first line") == 1 }
            assertNull("an unsettled answer is not recorded", vm.lyricRecord.value)

            composeRule.runOnIdle { vm.setPlayerLevel(PlayerLevel.NORMAL) }
            await("restored: no chrome") { counts() == listOf(0, 0, 0) }
            composeRule.runOnIdle { vm.setPlayerLevel(PlayerLevel.COLLAPSED) }
            await("ambient again: the control stands once more") { count(TAG_TOGGLE) == 1 }
        } finally {
            db.close()
            fixture.delete()
        }
    }

    /**
     * TA1 (what tested): R-Q1 over the REAL facade. The verse is open (sticky) on a fake-read track; the reader is
     *   then the real `LibrarySyncManager` over a Room row whose `file://` FLAC carries a title and NO lyric tag:
     *   the facade's answer is asserted unsettled AND empty (a legacy row has no folder to list); the advance to
     *   that track leaves NO chrome (counts 0/0/0: Absent for display, not a held Undetermined band), the
     *   ViewModel's record is still track 1's (nothing cached for the empty, unsettled answer) and the verse flag
     *   is still set; a restore and re-collapse call the facade AGAIN for the same row (the next observation
     *   re-reads), and the chrome stays absent.
     * TA2 (user-observable): a song with no words in a folder the Engine could not look in shows no empty lyric
     *   strip and no stranded lyric control; it is simply wordless, and the Engine looks again next time.
     * TA3 (semantics): R-Q1 (an answer that has RETURNED unsettled with no read is Absent for display, cached
     *   nowhere; only a read in flight is Undetermined); X2 (nothing unsettled is cached; the next observation
     *   re-reads); INV-IV-4a (absence is invisible). Fails with the G3 derivation (the chrome held, 1/1/0).
     */
    @Test
    fun realFacade_noTag_unsettledEmpty_isAbsentForDisplay_notCached_rereadOnReCollapse() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).allowMainThreadQueries().build()
        val fixture = File(ctx.cacheDir, "g4t_no_tag_${System.nanoTime()}.flac")
        try {
            fixture.writeBytes(flacWithLyrics(null))
            val row = SongEntity(
                id = 8L, title = "T", artist = "A", album = "Al", albumId = 0L, durationMs = 1_000L,
                uri = fixture.toURI().toString(), albumArtUri = null, embeddedArtPath = null, artResolved = false,
                canonicalLocation = "/storage/emulated/0/Music", dateAdded = 1L, bitDepth = null, sampleRate = null,
                fileName = "Song.flac", sourceType = SongEntity.SOURCE_FILESYSTEM,
            )
            runBlocking { db.songDao().upsert(listOf(row)) }
            val lsm = LibrarySyncManager(ctx = ctx, songDao = db.songDao(), upgradeStateStore = LibraryUpgradeStateStore(ctx))
            val direct = runBlocking { lsm.readLyricCandidatesForSong(8L) }
            assertNull("no tag: the facade reads nothing", direct.read)
            assertFalse("a legacy file:// row cannot list a folder: unsettled", direct.settled)

            launch()
            openVerseOn(1, 1, oneSource("Alpha"))
            val facadeCalls = AtomicInteger()
            vm.bindLyricReaderForTest { facadeCalls.incrementAndGet(); lsm.readLyricCandidatesForSong(it) } // the real facade, no stub
            show(req(8), 2)
            await("the facade answered") { facadeCalls.get() == 1 }
            composeRule.mainClock.advanceTimeBy(VerseTuning.BAND_FADE_MS * 2L)
            composeRule.waitForIdle()
            assertEquals("unsettled and empty: Absent for display, no held chrome", listOf(0, 0, 0), counts())
            assertEquals("nothing cached: the record is still track 1's", req(1).uriString, vm.lyricRecord.value?.trackKey)
            assertTrue("the listener's choice stands", vm.isVerseShown.value)

            composeRule.runOnIdle { vm.setPlayerLevel(PlayerLevel.NORMAL) }
            composeRule.waitForIdle()
            composeRule.runOnIdle { vm.setPlayerLevel(PlayerLevel.COLLAPSED) }
            await("the re-collapse reads again") { facadeCalls.get() == 2 }
            composeRule.waitForIdle()
            assertEquals("still wordless, still no chrome", listOf(0, 0, 0), counts())
        } finally {
            db.close()
            fixture.delete()
        }
    }

    /**
     * A minimal FLAC (STREAMINFO + one Vorbis comment block) whose comment holds `LYRICS=[lyrics]`, or a title
     * only when [lyrics] is null (the tagless sibling); the words are invented.
     */
    private fun flacWithLyrics(lyrics: String?): ByteArray {
        val streamInfo = ByteArray(34).also { b ->
            val sr = 44_100L; val ch = 1L; val bm1 = 15L; val total = 44_100L
            b[10] = ((sr shr 12) and 0xFF).toByte()
            b[11] = ((sr shr 4) and 0xFF).toByte()
            b[12] = (((sr and 0x0F) shl 4) or (ch shl 1) or (bm1 shr 4)).toByte()
            b[13] = (((bm1 and 0x0F) shl 4) or (total shr 32)).toByte()
            b[14] = ((total shr 24) and 0xFF).toByte()
            b[15] = ((total shr 16) and 0xFF).toByte()
            b[16] = ((total shr 8) and 0xFF).toByte()
            b[17] = (total and 0xFF).toByte()
        }
        fun le32(n: Int) = byteArrayOf(n.toByte(), (n shr 8).toByte(), (n shr 16).toByte(), (n shr 24).toByte())
        fun be24(n: Int) = byteArrayOf((n shr 16).toByte(), (n shr 8).toByte(), n.toByte())
        val comment = ByteArrayOutputStream().also { out ->
            val vendor = "test".toByteArray(Charsets.UTF_8)
            val entries = listOfNotNull("TITLE=T", lyrics?.let { "LYRICS=$it" }).map { it.toByteArray(Charsets.UTF_8) }
            out.write(le32(vendor.size)); out.write(vendor); out.write(le32(entries.size))
            entries.forEach { out.write(le32(it.size)); out.write(it) }
        }.toByteArray()
        return "fLaC".toByteArray(Charsets.US_ASCII) +
            byteArrayOf(0x00) + be24(streamInfo.size) + streamInfo +
            byteArrayOf((0x80 or 4).toByte()) + be24(comment.size) + comment
    }

    // ── Helpers ──────────────────────────────────────────────────────────────────────────

    /**
     * Taps the seek bar at [fraction] of the zone width by probing upward from the collapsed zone until the
     * verse has left its resting line (a seek stamped), and returns the y found. The seek bar carries no
     * semantics; its position is found by effect, and logged.
     */
    private fun sliderYFor(fraction: Float): Float {
        val zone = collapsedZone()
        val x = zone.left + zone.width * fraction
        var y = zone.top - PROBE_STEP_PX
        while (y > zone.top - PROBE_MAX_PX) {
            composeRule.onRoot().performTouchInput { down(Offset(x, y)); up() }
            composeRule.waitForIdle()
            if (centred(VerseFixtures.LINE_CJK)) {
                Log.i(TAG, "seek bar found: tap at y=$y (zone.top=${zone.top})")
                return y
            }
            y -= PROBE_STEP_PX
        }
        fail("the seek bar was not found above the collapsed zone (zone.top=${zone.top})")
        return y
    }

    private companion object {
        const val TAG = "VerseWired"
        const val MEDIA = "content://media/external/audio/media"
        const val AWAIT_MS = 8_000L
        const val CENTRE_TOL_PX = 3f
        const val PROBE_STEP_PX = 6f
        const val PROBE_MAX_PX = 140f
        const val SCRUB_STEPS = 10
        const val MAX_FRAMES = 30
        const val FADE_FRAMES = 60

        /** Frames the G-A1 row lets the band's fade run before it releases the gated read: about 50 ms of 200. */
        const val MID_RAMP_FRAMES = 3
        const val LANDING_FRAMES = 10
    }
}
