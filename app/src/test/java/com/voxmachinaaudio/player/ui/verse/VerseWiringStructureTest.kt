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

package com.voxmachinaaudio.player.ui.verse

import com.voxmachinaaudio.player.data.lyrics.MainSource
import com.voxmachinaaudio.player.engine.session.GlidingSeam
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source-structural witnesses for the G3 wiring (Rite of the Inscribed Verse): what cannot be
 * proved by running a pure function, namely which files may name which things and in what order the
 * screen performs two adjacent statements. Source-grep witnesses in the repo's house idiom
 * (`PlaybackViewModelHasCoherenceGateZeroTest`); they do not run the app.
 *
 * Attestations are per test (`Doctrine/test_attestation_charter.md`, TA1 / TA2 / TA3).
 */
class VerseWiringStructureTest {

    private fun String.lf() = replace("\r\n", "\n")

    /**
     * TA1 (what tested): no Kotlin file under `ui/verse/` mentions `seekToMs`, `onSeekMs`, `.seekTo(` or the
     *   `PlaybackViewModel` / `viewmodel` package, and neither does the feed (`NowPlayingVerseFeed.kt`) or the
     *   hold (`VerseSeekHold.kt`) call a seek.
     * TA2 (user-observable): touching the lyrics can never move playback: a tap, a drag, a fling or a long
     *   press on the verse changes what you read and nothing you hear.
     * TA3 (semantics preserved): INV-IV-6 (no gesture on the verse calls a seek; the live horizontal pager swipe
     *   changes track, which is not a seek).
     */
    @Test
    fun invIv6_noPathFromTheVerseToASeek() {
        val verseFiles = MainSource.all().filter { it.first.startsWith("ui/verse/") }
        assertTrue("the verse package is found", verseFiles.size >= 10)
        for ((path, text) in verseFiles) {
            for (needle in listOf("seekToMs", "onSeekMs", ".seekTo(", "PlaybackViewModel", ".viewmodel.")) {
                assertFalse("$path must not name $needle", text.contains(needle))
            }
        }
        for (path in listOf("ui/screens/NowPlayingVerseFeed.kt", "ui/screens/VerseSeekHold.kt")) {
            val text = MainSource.read(path)
            assertFalse("$path calls no seek", Regex("""seekToMs|\.seekTo\(|requestSeek""").containsMatchIn(text))
        }
    }

    /**
     * TA1 (what tested): in `NowPlayingScreen.kt` the production feed is built only under `verse == null &&
     *   !embedded`, the effective feed is `null` when embedded, the overlay is composed only for a non-null feed
     *   on a non-embedded screen, and the only composer of `VerseOverlay` outside `ui/verse/` is that file.
     * TA2 (user-observable): the Library's embedded Now Playing pane never shows a lyric control or a lyric band,
     *   and never reads a file for lyrics, whatever the shared collapse flag says.
     * TA3 (semantics preserved): INV-RT-7 / Q7 (the embedded pane is byte-identical); S2 (a harness feed wins;
     *   else the real feed when not embedded; else none); S16.
     */
    @Test
    fun embeddedPane_neverHasAFeed() {
        val screen = MainSource.read("ui/screens/NowPlayingScreen.kt").lf()
        assertTrue(screen.contains("val ownVerseFeed = if (verse == null && !embedded) {"))
        assertTrue(screen.contains("val verseFeed: VerseFeed? = if (embedded) null else (verse ?: ownVerseFeed)"))
        assertTrue(screen.contains("if (verseFeed != null && !embedded) {\n                VerseOverlay("))
        val referrers = MainSource.all()
            .filter { !it.first.startsWith("ui/verse/") && it.second.contains("VerseOverlay(") }.map { it.first }
        assertEquals(listOf("ui/screens/NowPlayingScreen.kt"), referrers)
        val main = MainSource.read("MainActivity.kt")
        assertFalse("MainActivity builds no feed", main.contains("rememberNowPlayingVerseFeed") || main.contains("NowPlayingVerseFeed"))
    }

    /**
     * TA1 (what tested): the feed is keyed on the DISPLAYED track: `TrackDisplay` carries `trackKey`, the
     *   derived track handed to the feed is built from `displayedCurrent` (`VerseTrackRef(it.trackKey, it.id)`),
     *   and the block that builds the feed names no `queueSnapshot`.
     * TA2 (user-observable): during a manual skip, when the engine's track runs ahead of the art on screen,
     *   the lyrics wait with the art instead of racing it.
     * TA3 (semantics preserved): INV-IV-1 sequencing premise (Logis #19: the verse keys on the displayed track,
     *   the pager rebind can lag `queueSnapshot.currentTrack`); S7.
     */
    @Test
    fun feed_isKeyedOnTheDisplayedTrack_notTheEngineSnapshot() {
        val screen = MainSource.read("ui/screens/NowPlayingScreen.kt").lf()
        assertTrue(screen.contains("    val trackKey: String,\n)"))
        assertTrue(screen.contains("trackKey = trackKey)"))
        val block = screen.substringAfter("val ownVerseFeed = if (verse == null && !embedded) {").substringBefore("val verseFeed: VerseFeed?")
        assertTrue(block.contains("displayedCurrent?.let { VerseTrackRef(it.trackKey, it.id) }"))
        assertFalse(block.contains("queueSnapshot"))
    }

    /**
     * TA1 (what tested): in `NowPlayingScreen.kt` the `onSeekMs` lambda stamps the target ms on the seek-display
     *   record BEFORE it calls `viewModel.seekToMs`, and the SCREEN owns the one record (`remember { SeekDisplayState() }`,
     *   X8), which it hands to the feed as its read-only face and to the slider as its own.
     * TA2 (user-observable): a seek tapped on the bar is held by the verse at exactly the tapped second, with no
     *   moment in which the verse knows a seek happened but not where to.
     * TA3 (semantics preserved): S4(b) (target ms stamped at seek time); the `pinAnchor`-before-seek order of the
     *   slider (G-H) is untouched (the stamp is the screen's, not the slider's).
     */
    @Test
    fun seekTarget_isStampedBeforeTheSeekIsSent() {
        val screen = MainSource.read("ui/screens/NowPlayingScreen.kt").lf()
        assertTrue(Regex("""onSeekMs = \{(?:\s*//[^\n]*)*\s*seekDisplay\.stampSeekTargetMs\(it\)\s*viewModel\.seekToMs\(it\)""").containsMatchIn(screen))
        assertTrue(screen.contains("val seekDisplay = remember { SeekDisplayState() }"))
        assertEquals("the screen owns exactly one record", 1, Regex("""SeekDisplayState\(\)""").findAll(screen).count())
        assertTrue(screen.contains("seekDisplay = seekDisplay,"))
    }

    /**
     * TA1 (what tested): X11, grep-level. In `NowPlayingScreen.kt` the fact handed to the feed as `hasQueue` is
     *   `queuePresent`, and `queuePresent` is derived from the snapshot's track COUNT (`queueSize > 0`, over the
     *   screen's own `val queueSize = queueSnapshot?.queueSize ?: 0`), not from the snapshot being non-null. A source
     *   witness only: it does not run the screen; the feed's behaviour under `hasQueue = false` is
     *   `NowPlayingVerseFeedTest.clearedQueue_holdsNothing_aBlinkWithAQueueStillHolds`.
     * TA2 (user-observable): when the queue is emptied on the Heretical lane, whose snapshot stays non-null with no
     *   track in it, the last song's lyrics and lyric control do not stay up under a blank cover.
     * TA3 (semantics preserved): X7 bounded the S20 null-hold to "while a queue exists"; X11 defines "a queue exists"
     *   as at least one track, for the null snapshot and the emptied one alike (`PlaybackService.currentSharedQueueSnapshot`
     *   publishes a non-null snapshot with `currentTrack = null`, `queueSize = 0` on an emptied queue).
     */
    @Test
    fun queuePresent_meansAtLeastOneTrack_notANonNullSnapshot() {
        val screen = MainSource.read("ui/screens/NowPlayingScreen.kt").lf()
        assertTrue(screen.contains("val queueSize = queueSnapshot?.queueSize ?: 0"))
        assertTrue("queuePresent reads the track count", screen.contains("val queuePresent = queueSize > 0"))
        assertTrue(screen.contains("hasQueue = { queuePresent },"))
        assertFalse("a non-null snapshot is not a queue", screen.contains("val queuePresent = queueSnapshot != null"))
    }

    /**
     * TA1 (what tested): X9(c). In `NowPlayingScreen.kt`, source order: the verse wrapper's close, which holds the
     *   `VerseOverlay(` call, comes BEFORE the Pipeline card's `PipelineCard(` call, so the full-screen Pipeline
     *   overlay draws over the verse band and takes its touches first.
     * TA2 (user-observable): opening the pipeline card (press and hold on the metadata) covers the lyric band like
     *   everything else; the band never sits on top of it.
     * TA3 (semantics preserved): the lock's section 4.5.2 stacking (the band is a later sibling of the swallow Box
     *   and an earlier sibling of the overlays); the Pipeline card is the only full-screen overlay that is a later
     *   sibling of the wrapper in source order. The Charta and Cantor live in the artwork area, earlier in source
     *   order, and are not claimed here.
     */
    @Test
    fun pipelineCard_isALaterSiblingOfTheVerseWrapper() {
        val screen = MainSource.read("ui/screens/NowPlayingScreen.kt").lf()
        val overlay = screen.indexOf("VerseOverlay(" + "\n")
        val verseIf = "if (verseFeed != null && !embedded) {"
        val ifClose = GlidingSeam.closeOf(screen, screen.indexOf(verseIf) + verseIf.length - 1)
        // the verse wrapper Box closes with the first brace after the overlay's own `if` block
        val wrapperClose = screen.indexOf('}', ifClose + 1)
        val pipeline = Regex("""\n\s+PipelineCard\(""").find(screen)?.range?.first ?: -1
        assertTrue("the overlay call is found", overlay > 0)
        assertTrue("the wrapper close is found after the overlay call", wrapperClose > overlay)
        assertTrue("the Pipeline card call is found", pipeline > 0)
        assertTrue("the Pipeline card comes after the verse wrapper", pipeline > wrapperClose)
    }

    /**
     * TA1 (what tested): the band is re-created under `key(contentKey)` whose content key begins with the track
     *   key, and the host additionally re-keys on the displayed `Lyrics` (F8), drops a lingering frame's lines
     *   when its captured key is not the current one (S5), and the reducer has no track-change event (S14).
     * TA2 (user-observable): a new song, a swapped source, or a re-read that yields different lines all start the
     *   verse afresh at the right line, and no word of the last song outlives the frame the new song appears in.
     * TA3 (semantics preserved): section 4.7 "any / track change" realised by structure; INV-IV-1; Reductor G1-S P2-1.
     */
    @Test
    fun bandIsRekeyed_onTrackSwapAndReadIdentity() {
        val band = MainSource.read("ui/verse/VerseBand.kt").lf()
        assertTrue(band.contains("key(contentKey) {"))
        val host = MainSource.read("ui/verse/VerseHost.kt").lf()
        assertTrue(host.contains("contentKey = feed.trackKey + if (frame.altActive) \"#alt\" else \"\""))
        assertTrue(host.contains("key(displayed) {"))
        assertTrue(host.contains("it.trackKey == feed.trackKey"))
        assertFalse(MainSource.read("ui/verse/VerseReducer.kt").contains("data class TrackChanged"))
    }

    /**
     * TA1 (what tested): the ViewModel source names no `clearVerseSession` (the restore clear is struck, POSE-7);
     *   the body of `setPlayerLevel` is exactly `_playerLevel.value = level` and `_isPlayerCollapsed.value = level >= PlayerLevel.COLLAPSED`, nothing
     *   else; and `retainLyricAltFor` does not touch `_isVerseShown`.
     * TA2 (user-observable): see `PlaybackViewModelVerseStateTest`; this pins that the one write site of the collapse
     *   flag has no side door onto the verse choice, so no path that restores the controls can end the verse.
     * TA3 (semantics preserved): POSE-7 (the Regent 2026-10-21: the verse choice survives a controls round trip and
     *   ends only with the process); `setPlayerLevel` is the sole write site of the collapse flag (Gate E5, amended at Luminous Immersion G3: the Boolean writer is retired).
     *   NOT covered, what a string test cannot see: a write to `_isVerseShown` from another method, another file or
     *   a flow operator deriving it; the behaviour is `PlaybackViewModelVerseStateTest`.
     */
    @Test
    fun viewModelLeavesTheVerse_atTheCollapseWriteSite() {
        val vm = MainSource.read("ui/viewmodel/PlaybackViewModel.kt").lf()
        assertFalse("the restore clear is struck (POSE-7)", vm.contains("clearVerseSession"))
        val body = vm.substringAfter("fun setPlayerLevel(level: PlayerLevel) {").substringBefore("\n    }")
        assertEquals("the level write site writes the level and the derived collapse flag and nothing else",
            listOf("_playerLevel.value = level", "_isPlayerCollapsed.value = level >= PlayerLevel.COLLAPSED"),
            body.trim().lines().map { it.trim() })
        assertFalse("the Boolean writer is retired", vm.contains("fun setPlayerCollapsed("))
        val retain = vm.substringAfter("fun retainLyricAltFor(").substringBefore("private var lyricReaderOverride")
        assertFalse(retain.contains("_isVerseShown"))
    }

    /**
     * TA1 (what tested): in `rememberNowPlayingVerseFeed` an effect keyed on the collapse flag alone,
     *   `LaunchedEffect(collapsed) { if (!collapsed) feed.onRestoreEdge() }`, and the feed's `onRestoreEdge` body is
     *   exactly `hold.reset()`: no flag is touched at the restore edge; and `VerseModel.kt` (the `VerseFeed`
     *   interface) names neither the struck `onControlsRestored` nor the feed-local `onRestoreEdge`.
     * TA2 (user-observable): see `NowPlayingVerseFeedTest` and `VerseSeekHoldTest`: lyrics left on across a controls
     *   round trip with a seek in between open on the line being sung; the choice itself is untouched by the restore.
     * TA3 (semantics preserved): POSE-7 (the restore leaves the verse choice alone) with the X10 rule (the band's next
     *   advance is a RESUME; a seek it never saw is trusted only in the zero window); the fresh Logis's P0 on the coda
     *   (2026-10-21). NOT covered: that the effect runs before a later collapse's first advance (Compose ordering, a
     *   device matter); the behaviour is the two named rows.
     */
    @Test
    fun restoreEdge_resetsTheHoldOnly_inTheFeedComposable() {
        val feedSrc = MainSource.read("ui/screens/NowPlayingVerseFeed.kt").lf()
        val composable = feedSrc.substringAfter("internal fun rememberNowPlayingVerseFeed(")
        assertTrue(composable.contains("LaunchedEffect(collapsed) {\n        if (!collapsed) feed.onRestoreEdge()\n    }"))
        val body = feedSrc.substringAfter("fun onRestoreEdge() {").substringBefore("\n    }")
        assertEquals("the restore edge resets the hold and nothing else", "hold.reset()", body.trim())
        val model = MainSource.read("ui/verse/VerseModel.kt").lf()
        assertFalse(model.contains("onControlsRestored"))
        assertFalse(model.contains("onRestoreEdge"))
    }

    /**
     * TA1 (what tested): in `NowPlayingVerseFeed.kt` the three VM flows (verse flag, swap key, carrier record) are
     *   collected only under `if (collapsed)`; the read effect is `LaunchedEffect(track?.trackKey, collapsed)` whose
     *   body reads only `if (collapsed)`; the file has no `snapshotFlow`, no settle `delay`, collects no position or
     *   duration, and owns no scope (`CoroutineScope(`, `GlobalScope`, `rememberCoroutineScope`, `produceState`);
     *   and in `NowPlayingScreen.kt` the feed is handed `collapsed = embeddedAwareCollapsed` and the screen's own
     *   position and duration states as lazy lambdas, with no `positionMs.collect` on the verse's behalf.
     * TA2 (user-observable): with the transport controls up the verse does nothing at all: no file is read for
     *   words, nothing listens to the song's clock.
     * TA3 (semantics preserved): the Regent's dormancy order (2026-10-20, "inop until called upon") items 1
     *   to 4 (their code); section 4.8 as narrowed; battery seat B1 (no settle), B2
     *   (effect shape), B3 (no flow for the position). The behavioural witnesses are `NowPlayingVerseFeedTest` (JVM)
     *   and `NowPlayingVerseWiredComposeTest` (device).
     */
    @Test
    fun dormancy_nothingRunsWhileTheControlsAreShown() {
        val feedSrc = MainSource.read("ui/screens/NowPlayingVerseFeed.kt").lf()
        val composable = feedSrc.substringAfter("internal fun rememberNowPlayingVerseFeed(")
        assertTrue(composable.contains("val shown = if (collapsed) viewModel.isVerseShown.collectAsStateWithLifecycle() else null"))
        assertTrue(composable.contains("val altKey = if (collapsed) viewModel.lyricAltTrackKey.collectAsStateWithLifecycle() else null"))
        assertTrue(composable.contains("val record = if (collapsed) viewModel.lyricRecord.collectAsStateWithLifecycle() else null"))
        assertTrue(composable.contains("LaunchedEffect(track?.trackKey, collapsed) {\n        if (collapsed) feed.ensureRead(track)\n    }"))
        assertEquals("exactly three collectors, all guarded", 3, Regex("collectAsStateWithLifecycle[(]").findAll(feedSrc).count())
        for (needle in listOf("viewModel.positionMs", "viewModel.durationMs", "CoroutineScope(", "GlobalScope", "rememberCoroutineScope", "produceState", "snapshotFlow {", "delay(", "collectLatest")) {
            assertFalse("the feed file must not contain $needle", feedSrc.contains(needle))
        }
        val screen = MainSource.read("ui/screens/NowPlayingScreen.kt").lf()
        val block = screen.substringAfter("val ownVerseFeed = if (verse == null && !embedded) {").substringBefore("val verseFeed: VerseFeed?")
        assertTrue(block.contains("collapsed = embeddedAwareCollapsed,"))
        assertTrue(block.contains("engineMs = { positionMs },"))
        assertTrue(block.contains("durationMs = { durationMs },"))
        assertFalse(block.contains(".collect"))
    }

    /**
     * TA1 (what tested): the ViewModel's verse additions (`toggleVerseShown`, `toggleLyricAlt`,
     *   `retainLyricAltFor`, `readLyrics`) start no coroutine: none of them names `launch`
     *   or `viewModelScope` between the first and the last.
     * TA2 (user-observable): the lyric choice costs nothing to hold; nothing runs on its behalf.
     * TA3 (semantics preserved): the Regent's dormancy order item 4 ("the only VM additions are the flags, the
     *   injectable reader seam and the restore clear"; the restore clear is since struck by POSE-7, 2026-10-21,
     *   leaving the flags and the seam).
     */
    @Test
    fun viewModelVerseAdditions_startNoCoroutine() {
        val vm = MainSource.read("ui/viewmodel/PlaybackViewModel.kt").lf()
        val from = vm.indexOf("fun toggleVerseShown(")
        val reader = vm.indexOf("suspend fun readLyrics(")
        val to = vm.indexOf("\n    }\n", reader)
        assertTrue(from in 0 until reader && reader < to)
        val body = vm.substring(from, to)
        assertFalse(body.contains("launch"))
        assertFalse(body.contains("viewModelScope"))
    }

    /**
     * TA1 (what tested): no file under `ui/verse/` and neither the feed nor the hold names a lifecycle gate
     *   (`Lifecycle`, `RESUMED`, `repeatOnLifecycle`, `LifecycleEventObserver`), and the feed's only
     *   lifecycle-aware collection is `collectAsStateWithLifecycle` (the STARTED-gated State, as the Charta trio).
     * TA2 (user-observable): the lyric view's pause-and-return timers keep running through screen-off, so the
     *   return to the sung line is already due when the screen wakes; and a split-screen window, which is STARTED
     *   but not RESUMED, keeps its lyric control.
     * TA3 (semantics preserved): battery seat B6 (no `RESUMED` gate on the key source) and B7 (the machine's dwell
     *   and ceiling timers are not lifecycle-gated).
     */
    @Test
    fun noLifecycleGate_onTheMachineTimersOrTheKeySource() {
        val files = MainSource.all().filter { it.first.startsWith("ui/verse/") } +
            listOf("ui/screens/NowPlayingVerseFeed.kt", "ui/screens/VerseSeekHold.kt").map { it to MainSource.read(it) }
        for ((path, text) in files) {
            for (needle in listOf("RESUMED", "repeatOnLifecycle", "LifecycleEventObserver", "LocalLifecycleOwner", "lifecycle.currentState")) {
                assertFalse("$path must not name $needle", text.contains(needle))
            }
        }
        for ((path, text) in files.filter { it.first.startsWith("ui/verse/") }) {
            assertFalse("$path must not name Lifecycle", text.contains("Lifecycle"))
        }
    }
}
