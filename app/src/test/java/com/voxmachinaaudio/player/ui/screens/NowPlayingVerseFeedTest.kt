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

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.voxmachinaaudio.player.data.lyrics.LyricCarrier
import com.voxmachinaaudio.player.data.lyrics.LyricLine
import com.voxmachinaaudio.player.data.lyrics.LyricRead
import com.voxmachinaaudio.player.data.lyrics.LyricReadAnswer
import com.voxmachinaaudio.player.data.lyrics.Lyrics
import com.voxmachinaaudio.player.ui.verse.VerseAnswer
import com.voxmachinaaudio.player.ui.verse.VerseCarrierState
import com.voxmachinaaudio.player.ui.verse.VerseComposition
import com.voxmachinaaudio.player.ui.verse.VerseFixtures
import com.voxmachinaaudio.player.ui.verse.VerseTrackRef
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The production verse feed with every source injected (Rite of the Inscribed Verse, G3; S9): the
 * displayed track, the engine position and track key, the flag/record store and the lyric reader are
 * fakes; the `SeekDisplayState` record, the hold and the carrier derivation are the real ones. The
 * carrier read is the feed's `ensureRead`, which the screen launches per (displayed key, collapsed) and
 * which the tests call as the effect would. Lyric lines are [VerseFixtures] (invented), never real text.
 *
 * Attestations are per test (`Doctrine/test_attestation_charter.md`, TA1 / TA2 / TA3).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NowPlayingVerseFeedTest {

    private val a = VerseTrackRef("content://media/1", 1L)
    private val b = VerseTrackRef("content://media/2", 2L)
    private val network = VerseTrackRef("https://music.example.invalid/s?id=1", 0L)

    private fun readOf(tag: String) =
        LyricRead(Lyrics.Unsynced(listOf(LyricLine(null, VerseFixtures.LINE_15 + tag))), LyricCarrier.ID3_USLT, null, null)

    private val readA = readOf("A")
    private val readB = readOf("B")

    /** A store with the ViewModel's semantics, minus the flows: the flags, the swap and the one-entry record. */
    private class FakeStore : VerseFlagStore {
        override var isVerseShown by mutableStateOf(false)
        override var lyricAltTrackKey by mutableStateOf<String?>(null)
        override var record by mutableStateOf<VerseAnswer?>(null)
        override fun toggleVerse() { isVerseShown = !isVerseShown }
        override fun toggleAlt(trackKey: String) { lyricAltTrackKey = if (lyricAltTrackKey == trackKey) null else trackKey }
        override fun retainAltFor(trackKey: String?) { if (lyricAltTrackKey != trackKey) lyricAltTrackKey = null }
        override fun writeRecord(answer: VerseAnswer) { record = answer }
    }

    private class Rig(
        val reads: MutableList<Long> = mutableListOf(),
        var answer: (Long) -> LyricRead? = { null },
        /** Whether the facade's answer for an id is a fact (true) or only the best read now (false), X2. */
        var settled: (Long) -> Boolean = { true },
        val store: FakeStore = FakeStore(),
    ) {
        val track = mutableStateOf<VerseTrackRef?>(null)
        var engine by mutableLongStateOf(0L)

        /** The standalone screen's collapsed state: the feed is awake only while it is true. */
        val awake = mutableStateOf(true)

        /** Whether a queue exists (X7). */
        var queuePresent = true

        /** The track key the ENGINE speaks of, when it is not the displayed one (a manual skip, X6). */
        var engineKeyOverride: String? = null

        /** The screen-owned seek-display record the slider would write. */
        val seekDisplay = SeekDisplayState()

        /** How many times the feed asked for the engine's position / the duration. */
        var engineReads = 0
        var durationReads = 0

        /** Per-track gates: a read on a gated id suspends until its gate completes (a slow provider). */
        val gates = mutableMapOf<Long, CompletableDeferred<Unit>>()

        val feed = NowPlayingVerseFeed(
            displayedTrack = track,
            hasQueue = { queuePresent },
            engineTrackKey = { engineKeyOverride ?: track.value?.trackKey },
            isAwake = { awake.value },
            engineMs = { engineReads++; engine },
            durationMs = { durationReads++; 200_000L },
            flags = store,
            seekDisplay = seekDisplay,
            readLyrics = { id -> reads += id; gates[id]?.await(); LyricReadAnswer(answer(id), settled(id)) },
        )

        fun show(ref: VerseTrackRef?) {
            track.value = ref
        }

        fun stampSeek(targetMs: Long, fraction: Float) {
            seekDisplay.pinAnchor(fraction)
            seekDisplay.stampSeekTargetMs(targetMs)
        }

        /** The controls come back, as the screen sees it: the collapsed flag falls and the effect keyed on it resets the hold (POSE-7). */
        fun restore() {
            awake.value = false
            feed.onRestoreEdge()
        }
    }

    private fun TestScope.launchRead(rig: Rig, ref: VerseTrackRef?): Job {
        val job = backgroundScope.launch { rig.feed.ensureRead(ref) }
        runCurrent()
        return job
    }

    /**
     * TA1 (what tested): a displayed track appears: before its read is run the carrier is Undetermined; once
     *   it has run the reader was called once with that track's id and the carrier is Present with exactly the
     *   reader's record; a second call for the same key (a seek, a repaint, a re-collapse) reads nothing.
     * TA2 (user-observable): a lyric track gets its verse control without any tap, and the Engine reads the
     *   file once, not again each time you go ambient.
     * TA3 (semantics preserved): campaign section 4.8 (one read per track, while the controls are hidden) and
     *   the single-entry record (B2).
     */
    @Test
    fun newTrack_readsOnce_thenPresent() = runTest {
        val rig = Rig(answer = { readA })
        rig.show(a)
        assertEquals(VerseCarrierState.Undetermined, rig.feed.carrier)
        launchRead(rig, a)
        assertEquals(listOf(1L), rig.reads)
        assertEquals(VerseCarrierState.Present, rig.feed.carrier)
        assertSame(readA, rig.feed.read)
        launchRead(rig, a)
        launchRead(rig, VerseTrackRef(a.trackKey, 99L)) // same key, an unequal observation
        assertEquals(listOf(1L), rig.reads)
    }

    /**
     * TA1 (what tested): S3. Track A is Present; the displayed track becomes B before B's read has run:
     *   `carrier` is Undetermined and `read` is null IMMEDIATELY, with A's record still stored; B's own read then
     *   lands as B's.
     * TA2 (user-observable): skipping to the next song never shows the previous song's words under the
     *   new song's title, for a single frame.
     * TA3 (semantics preserved): INV-IV-1, the render-time key guard (never key-sharing alone); B2 (the
     *   record's key test is the one guard).
     */
    @Test
    fun keyChange_isUndeterminedAtOnce_neverTheOldRead() = runTest {
        val rig = Rig(answer = { if (it == 1L) readA else readB })
        rig.show(a)
        launchRead(rig, a)
        assertSame(readA, rig.feed.read)
        rig.show(b)
        assertEquals(VerseCarrierState.Undetermined, rig.feed.carrier)
        assertNull(rig.feed.read)
        assertEquals(b.trackKey, rig.feed.trackKey)
        assertEquals("A's record is still stored", a.trackKey, rig.store.record?.trackKey)
        launchRead(rig, b)
        assertEquals(VerseCarrierState.Present, rig.feed.carrier)
        assertSame(readB, rig.feed.read)
    }

    /**
     * TA1 (what tested): B1/S3. A burst of five key changes whose reads are all in flight (the reader's blocking
     *   file walk has no cancellation point, so every read runs to its end): they finish out of order, the last
     *   key's among them; each result is written only if its key is still the displayed one, so the stored record
     *   is the LAST key's answer, whatever the finishing order, and the carrier is Present with that track's record.
     * TA2 (user-observable): skipping through a run of songs shows the words of the song you stopped on and no
     *   other, however long the earlier files took to read.
     * TA3 (semantics preserved): B1 (no settle delay; the key-guarded write replaces it), B2, INV-IV-1.
     */
    @Test
    fun burstOfKeyChanges_finalStateIsTheLastKeysAnswer() = runTest {
        val refs = (1L..5L).map { VerseTrackRef("content://media/$it", it) }
        val rig = Rig(answer = { readOf("T$it") })
        refs.forEach { rig.gates[it.songId] = CompletableDeferred() }
        refs.forEach { ref ->
            rig.show(ref)
            launchRead(rig, ref) // not cancelled: the blocking walk runs on
        }
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), rig.reads)
        assertEquals(VerseCarrierState.Undetermined, rig.feed.carrier)
        for (id in listOf(3L, 1L, 5L, 2L, 4L)) {
            rig.gates.getValue(id).complete(Unit)
            runCurrent()
        }
        assertEquals(refs.last().trackKey, rig.store.record?.trackKey)
        assertEquals(VerseCarrierState.Present, rig.feed.carrier)
        assertEquals(readOf("T5"), rig.feed.read)
    }

    /**
     * TA1 (what tested): a streamed track (id 0L and an http uri) is Absent at the frame it is shown, no read is
     *   ever made and nothing is stored; a library track shown after it is read normally.
     * TA2 (user-observable): a Navidrome or DLNA track shows no lyric control and costs no traffic.
     * TA3 (semantics preserved): INV-IV-5 and section 1 (no network, ruled); S11 (the id-0L narrowing is stated).
     */
    @Test
    fun networkTrack_absentWithoutARead() = runTest {
        val rig = Rig(answer = { readA })
        rig.show(network)
        assertEquals(VerseCarrierState.Absent, rig.feed.carrier)
        launchRead(rig, network)
        assertTrue(rig.reads.isEmpty())
        assertNull(rig.store.record)
        rig.show(a)
        launchRead(rig, a)
        assertEquals(listOf(1L), rig.reads)
        assertEquals(VerseCarrierState.Present, rig.feed.carrier)
    }

    /**
     * TA1 (what tested): a reader that THROWS is not a fact: the track reads Absent for display (the failed read
     *   RETURNED, unsettled and empty, R-Q1), nothing is recorded, no crash, and the next call for it reads once
     *   more; a settled `null` answer is Absent and IS recorded; the next track is read normally in both cases.
     * TA2 (user-observable): a file that failed to open shows a quiet bare ambient with no crash, no spinner and
     *   no stranded lyric control, and is tried again the next time you go ambient, instead of being written off
     *   for the whole song.
     * TA3 (semantics preserved): section 4.8 (fails closed, as F8) as amended by X2 (nothing unsettled is cached;
     *   a guess is not a fact) and R-Q1 (a returned empty answer never holds the chrome; only a read in flight is
     *   Undetermined); S11 (a settled null maps to Absent); B2 (only a fact is cached).
     */
    @Test
    fun readerThrow_isNotCached_settledNullIsAbsent_nextTrackStillRead() = runTest {
        val rig = Rig(answer = { if (it == 1L) error("provider died") else null })
        rig.show(a)
        launchRead(rig, a)
        assertEquals("returned by failing: Absent for display, not a held Undetermined", VerseCarrierState.Absent, rig.feed.carrier)
        assertNull("a failed read is not a fact", rig.store.record)
        launchRead(rig, a)
        assertEquals("a failed read is tried again", listOf(1L, 1L), rig.reads)
        rig.show(b)
        launchRead(rig, b)
        assertEquals(listOf(1L, 1L, 2L), rig.reads)
        assertEquals(VerseCarrierState.Absent, rig.feed.carrier)
        assertEquals(b.trackKey, rig.store.record?.trackKey)
    }

    /**
     * TA1 (what tested): S20. The displayed track blinks to null: the feed keeps the previous key and its Present
     *   carrier; a read for the null observation is nothing; a REAL new key is Undetermined at once.
     * TA2 (user-observable): a momentary empty queue does not make the verse vanish and reload.
     * TA3 (semantics preserved): S20 (hold through null; Absent only on a real new key).
     */
    @Test
    fun nullObservation_holdsPreviousKey() = runTest {
        val rig = Rig(answer = { readA })
        rig.show(a)
        launchRead(rig, a)
        rig.show(null)
        launchRead(rig, null)
        assertEquals(a.trackKey, rig.feed.trackKey)
        assertEquals(VerseCarrierState.Present, rig.feed.carrier)
        rig.show(a)
        launchRead(rig, a)
        assertEquals(listOf(1L), rig.reads)
        rig.show(b)
        assertEquals(VerseCarrierState.Undetermined, rig.feed.carrier)
    }

    /**
     * TA1 (what tested): (b) a completed read for A; the controls come back (the feed is asleep and gives quiet
     *   values; nothing is called on the way, the feed has no restore hook, POSE-7) and hide again on A: the carrier
     *   is Present at the very first read of the awake feed, and no second read is made; and a NEW feed over the same
     *   store (a recreated Activity, a navigation back) answers Present for A at once, with no read.
     * TA2 (user-observable): going ambient, restoring the controls and going ambient again on the same song
     *   brings the lyric control back at once, with no blink, and so does coming back to the app.
     * TA3 (semantics preserved): the Regent's standing order (b) and the battery seat's B2 (the one-entry record
     *   outlives the controls and the screen).
     */
    @Test
    fun recollapseOrRecreate_onTheSameTrack_reusesTheRecord_noBlink() = runTest {
        val rig = Rig(answer = { readA })
        rig.show(a)
        launchRead(rig, a)
        rig.awake.value = false
        assertEquals("asleep: the quiet value", VerseCarrierState.Undetermined, rig.feed.carrier)
        assertNull(rig.feed.read)
        rig.awake.value = true
        assertEquals("awake again: valid at the first read", VerseCarrierState.Present, rig.feed.carrier)
        assertSame(readA, rig.feed.read)
        launchRead(rig, a)
        assertEquals("no second read", listOf(1L), rig.reads)

        val reborn = Rig(answer = { readA }, store = rig.store)
        reborn.show(a)
        assertEquals(VerseCarrierState.Present, reborn.feed.carrier)
        launchRead(reborn, a)
        assertTrue("the recreated feed reads nothing", reborn.reads.isEmpty())
    }

    /**
     * TA1 (what tested): the controls are restored, the listener skips to B with them shown (nothing is
     *   launched), and goes ambient again: the carrier is Undetermined at once (A's record is not B's), B's read
     *   then lands as Present; the reader's calls are exactly A then B.
     * TA2 (user-observable): after changing song with the transport up, the lyric control for the new song is
     *   never shown from the old one, and appears when you go ambient.
     * TA3 (semantics preserved): INV-IV-1 across a dormancy; the standing order (a) (no delay on a settled track).
     */
    @Test
    fun recollapseOnAnotherTrack_isUndeterminedThenRead() = runTest {
        val rig = Rig(answer = { if (it == 1L) readA else readB })
        rig.show(a)
        launchRead(rig, a)
        rig.awake.value = false
        rig.show(b)
        rig.awake.value = true
        assertEquals(VerseCarrierState.Undetermined, rig.feed.carrier)
        assertNull(rig.feed.read)
        launchRead(rig, b)
        assertEquals(listOf(1L, 2L), rig.reads)
        assertSame(readB, rig.feed.read)
    }

    /**
     * TA1 (what tested): X1 (INVERTS the former cancel row). A read is in flight on a slow provider when the
     *   effect that called it is cancelled by an un-collapse: the read still finishes ONCE into the record
     *   (Present for that track), and the re-collapse is instant: the next call for the track returns at once
     *   with ZERO further reader calls.
     * TA2 (user-observable): restoring the transport while the Engine is still opening a file for words does
     *   not waste the work: when you go ambient again the lyric control stands at once, and the file is not
     *   opened a second time.
     * TA3 (semantics preserved): the Regent's ruling 2026-10-20 (a read begun on the listener's call finishes
     *   into the record; seamlessness before efficiency); the battery seat's B2 (the record carries the guard);
     *   supersedes the earlier "cancel, one redundant read" shape.
     */
    @Test
    fun uncollapseMidRead_finishesIntoTheRecord_recollapseIsInstant() = runTest {
        val rig = Rig(answer = { readA })
        rig.gates[1L] = CompletableDeferred()
        rig.show(a)
        val job = launchRead(rig, a)
        assertEquals(listOf(1L), rig.reads)
        assertEquals(VerseCarrierState.Undetermined, rig.feed.carrier)
        rig.awake.value = false // the controls come back
        job.cancel() // the effect that called the read ends
        runCurrent()
        assertNull("not yet answered", rig.store.record)
        rig.gates.getValue(1L).complete(Unit)
        runCurrent()
        assertEquals("the read finished into the record", a.trackKey, rig.store.record?.trackKey)
        rig.awake.value = true // the controls hide again
        assertEquals("the re-collapse is instant", VerseCarrierState.Present, rig.feed.carrier)
        assertSame(readA, rig.feed.read)
        launchRead(rig, a)
        assertEquals("zero further reader calls", listOf(1L), rig.reads)
    }

    /**
     * TA1 (what tested): X1. A read for A is in flight when the displayed track becomes B and A's effect is
     *   cancelled: A's read still finishes, but its write is refused by the key guard (A is no longer the
     *   displayed key), and B's own read lands as B's; the record is B's.
     * TA2 (user-observable): skipping on while the Engine is still reading the last song's file never puts that
     *   song's words under the new song, and never loses the new song's own words.
     * TA3 (semantics preserved): INV-IV-1 (the key guard at write time, reading the CURRENT displayed key);
     *   B1/B2.
     */
    @Test
    fun keyChangeMidRead_supersededReadFinishes_butItsWriteIsRefused() = runTest {
        val rig = Rig(answer = { if (it == 1L) readA else readB })
        rig.gates[1L] = CompletableDeferred()
        rig.show(a)
        val jobA = launchRead(rig, a)
        rig.show(b)
        jobA.cancel()
        runCurrent()
        launchRead(rig, b)
        assertEquals(b.trackKey, rig.store.record?.trackKey)
        rig.gates.getValue(1L).complete(Unit)
        runCurrent()
        assertEquals("A's superseded answer is refused", b.trackKey, rig.store.record?.trackKey)
        assertSame(readB, rig.feed.read)
        assertEquals(listOf(1L, 2L), rig.reads)
    }

    /**
     * TA1 (what tested): X2. The sidecar leg timed out (unsettled) but the file has embedded words: the words
     *   are shown NOW (Present, the embedded read), nothing is written to the record, and the next call for the
     *   track reads again; once the answer is settled the record is written and the next call reads nothing.
     * TA2 (user-observable): a slow or unreachable folder does not hide the words the file itself carries, and
     *   the Engine looks again the next time you go ambient until it has an answer it can trust.
     * TA3 (semantics preserved): section 4.8 as amended (X2): "Undetermined is never cached", a timed-out
     *   sidecar is not a fact about the track; seamlessness before efficiency (embedded text stands in at once).
     */
    @Test
    fun timedOutSidecar_withEmbedded_shownNow_notRecorded_nextCallReadsAgain() = runTest {
        val rig = Rig(answer = { readA }, settled = { false })
        rig.show(a)
        launchRead(rig, a)
        assertEquals(VerseCarrierState.Present, rig.feed.carrier)
        assertSame(readA, rig.feed.read)
        assertNull("an unsettled answer is not recorded", rig.store.record)
        launchRead(rig, a)
        assertEquals("the next call reads again", listOf(1L, 1L), rig.reads)
        rig.settled = { true }
        launchRead(rig, a)
        assertEquals(listOf(1L, 1L, 1L), rig.reads)
        assertEquals("the settled answer is recorded", a.trackKey, rig.store.record?.trackKey)
        launchRead(rig, a)
        assertEquals("and then it is answered", listOf(1L, 1L, 1L), rig.reads)
        rig.show(b)
        assertEquals("the provisional text never leaks to another track", VerseCarrierState.Undetermined, rig.feed.carrier)
        assertNull(rig.feed.read)
    }

    /**
     * TA1 (what tested): X2 as amended by R-Q1. The sidecar leg could not look and the file has no words: WHILE
     *   the read is in flight (gated) the carrier is Undetermined and, with the verse shown, the chrome holds (the
     *   section 4.5 table composes the control); once the unsettled, empty answer RETURNS the carrier is Absent
     *   (no control), nothing is recorded, and a re-collapse reads again, Absent again. A SETTLED empty answer is
     *   Absent as well, recorded as a null read, and not read again.
     * TA2 (user-observable): when the Engine could not look in the folder and the file holds no words, no lyric
     *   control stands over an empty strip for the rest of the song: the song is simply wordless, and the Engine
     *   looks again next time. When it looked and there is nothing, it goes and stays gone.
     * TA3 (semantics preserved): section 4.5 composition table (`Present or (isVerseShown and Undetermined)`);
     *   R-Q1 (an answer returned unsettled with no read is Absent for display; only a read in flight is
     *   Undetermined); X2 (nothing unsettled is cached); B2 (Absent is a cached fact). Fails under the G3
     *   derivation (the returned unsettled empty answer held the chrome as Undetermined).
     */
    @Test
    fun timedOutSidecar_withNothing_isUndeterminedInFlight_thenAbsentForDisplay_uncached_settledEmptyIsAbsentCached() = runTest {
        val rig = Rig(answer = { null }, settled = { false })
        rig.show(a)
        rig.store.isVerseShown = true
        val gate = CompletableDeferred<Unit>().also { rig.gates[1L] = it }
        launchRead(rig, a)
        assertEquals("in flight: Undetermined", VerseCarrierState.Undetermined, rig.feed.carrier)
        val held = VerseComposition.resolve(true, rig.feed.carrier, rig.feed.isVerseShown, subLegible = false, alternatePresent = false)
        assertTrue("the chrome holds while the read is in flight", held.control)
        gate.complete(Unit)
        runCurrent()
        assertEquals("returned unsettled and empty: Absent for display", VerseCarrierState.Absent, rig.feed.carrier)
        assertNull(rig.feed.read)
        assertNull("nothing unsettled is recorded", rig.store.record)
        val gone = VerseComposition.resolve(true, rig.feed.carrier, rig.feed.isVerseShown, subLegible = false, alternatePresent = false)
        assertFalse("no control over an empty strip", gone.control)
        rig.gates.remove(1L)
        launchRead(rig, a)
        assertEquals("a re-collapse reads again", listOf(1L, 1L), rig.reads)
        assertEquals(VerseCarrierState.Absent, rig.feed.carrier)
        assertNull(rig.store.record)

        rig.settled = { true }
        launchRead(rig, a)
        assertEquals(listOf(1L, 1L, 1L), rig.reads)
        assertEquals(VerseCarrierState.Absent, rig.feed.carrier)
        assertEquals("a fact of absence is recorded", a.trackKey, rig.store.record?.trackKey)
        assertNull(rig.store.record?.read)
        launchRead(rig, a)
        assertEquals("and not read again", listOf(1L, 1L, 1L), rig.reads)
    }

    /**
     * TA1 (what tested): P2-1. A's read returns unsettled and empty (Absent for display, held in the feed's
     *   provisional entry); the displayed key moves to a REFUSED track (a network uri with id 0: no read fires,
     *   nothing is written) and back to A with A's re-read gated: on the return A is Undetermined (the stale
     *   returned answer was dropped when the feed turned to the other key; the chrome holds, per the section 4.5
     *   table), not Absent; the gate opens with words: Present, those words; the record is null throughout and the
     *   reader was called exactly twice for A.
     * TA2 (user-observable): skipping through a stream track and back to a song the Engine could not fully look at
     *   does not flash the song as wordless and then blink its lyric control back in; the control holds through the
     *   second look, as on a fresh track.
     * TA3 (semantics preserved): R-Q1 (a returned unsettled answer is Absent for display, for ITS key); INV-IV-1
     *   (the key guard in `derive` stays as it is); X2 (nothing unsettled is cached); P2-1 (the provisional entry is
     *   dropped when the feed turns to another key). Fails without the clear: A reads Absent while its re-read is
     *   gated, and blinks to Present when it lands.
     */
    @Test
    fun skipToARefusedTrackAndBack_staleReturnedAnswerIsCleared_theReturnIsInFlightUndetermined_notAbsent() = runTest {
        val rig = Rig(answer = { null }, settled = { false })
        rig.show(a)
        rig.store.isVerseShown = true
        launchRead(rig, a)
        assertEquals("A returned unsettled and empty: Absent for display", VerseCarrierState.Absent, rig.feed.carrier)
        assertNull(rig.store.record)
        rig.show(network)
        launchRead(rig, network)
        assertEquals("the refused track reads nothing", listOf(1L), rig.reads)
        assertEquals(VerseCarrierState.Absent, rig.feed.carrier)
        rig.answer = { readA }
        val gate = CompletableDeferred<Unit>().also { rig.gates[1L] = it }
        rig.show(a)
        launchRead(rig, a)
        assertEquals("back on A with its re-read in flight: Undetermined, not the stale Absent", VerseCarrierState.Undetermined, rig.feed.carrier)
        assertNull(rig.feed.read)
        val held = VerseComposition.resolve(true, rig.feed.carrier, rig.feed.isVerseShown, subLegible = false, alternatePresent = false)
        assertTrue("the chrome holds through the re-read", held.control)
        assertEquals(listOf(1L, 1L), rig.reads)
        gate.complete(Unit)
        runCurrent()
        assertEquals("the re-read landed: Present", VerseCarrierState.Present, rig.feed.carrier)
        assertSame(readA, rig.feed.read)
        assertNull("nothing unsettled was ever recorded", rig.store.record)
    }

    /**
     * TA1 (what tested): INV-IV-1 bound through the FEED's provisional entry (P2-B). A's read returns UNSETTLED with
     *   embedded words, so the provisional entry holds Present for A; the displayed key moves to B. Read BEFORE the
     *   screen's effect has run for B (the composition-before-effect window): Undetermined, no words, never A's
     *   lines. Then B's read is launched and gated: still Undetermined; the gate opens with B's words: Present, B's.
     * TA2 (user-observable): on a skip, the previous song's lyrics are never shown under the next song's name, not
     *   even for the frame before the Engine starts looking at the next file.
     * TA3 (semantics preserved): INV-IV-1 (the synchronous key guard in `derive`: an answer for another key is no
     *   answer), witnessed here on the provisional entry rather than the record; X2; P2-1 (the entry is also
     *   dropped once the feed turns, a second guard that this row's first assertion deliberately precedes). Fails
     *   if the key test in `derive` is removed: the first read on B shows A's lines as Present.
     */
    @Test
    fun unsettledPresentForA_thenB_readsUndeterminedBeforeAndDuringItsRead_neverAsLines() = runTest {
        val rig = Rig(answer = { if (it == 1L) readA else readB }, settled = { it != 1L })
        rig.show(a)
        launchRead(rig, a)
        assertEquals(VerseCarrierState.Present, rig.feed.carrier)
        assertSame(readA, rig.feed.read)
        assertNull("A's answer is provisional, not recorded", rig.store.record)
        val gate = CompletableDeferred<Unit>().also { rig.gates[2L] = it }
        rig.show(b)
        assertEquals("B before its effect: Undetermined, by the key guard alone", VerseCarrierState.Undetermined, rig.feed.carrier)
        assertNull("never A's lines under B", rig.feed.read)
        launchRead(rig, b)
        assertEquals("B's read in flight: Undetermined", VerseCarrierState.Undetermined, rig.feed.carrier)
        assertNull(rig.feed.read)
        gate.complete(Unit)
        runCurrent()
        assertEquals(VerseCarrierState.Present, rig.feed.carrier)
        assertSame(readB, rig.feed.read)
        assertEquals(b.trackKey, rig.store.record?.trackKey)
    }

    /**
     * TA1 (what tested): X7 / X11. The queue empties: the displayed track goes null and `hasQueue` reads false
     *   (the screen's `queuePresent`, false for a NULL snapshot and for a non-null one with NO tracks alike, X11);
     *   the feed holds nothing (no key, Absent, no words, no control), where the same null observation WITH a
     *   queue of tracks (the S20 blink) still holds the previous key.
     * TA2 (user-observable): when the queue is cleared, on either lane, the last song's lyrics and lyric control
     *   do not stay up under a blank cover.
     * TA3 (semantics preserved): S20 (hold through a transient null) bounded by Sc-F8 / J-P2-2: the hold lives
     *   only while a queue with tracks exists; "a queue exists" means at least one track (X11), and the screen's
     *   predicate is witnessed in `VerseWiringStructureTest.queuePresent_meansAtLeastOneTrack_notANonNullSnapshot`.
     */
    @Test
    fun clearedQueue_holdsNothing_aBlinkWithAQueueStillHolds() = runTest {
        val rig = Rig(answer = { readA })
        rig.show(a)
        launchRead(rig, a)
        rig.show(null)
        assertEquals("a blink with a queue holds", a.trackKey, rig.feed.trackKey)
        assertEquals(VerseCarrierState.Present, rig.feed.carrier)
        rig.queuePresent = false
        assertEquals("", rig.feed.trackKey)
        assertEquals(VerseCarrierState.Absent, rig.feed.carrier)
        assertNull(rig.feed.read)
        val composed = VerseComposition.resolve(true, rig.feed.carrier, rig.feed.isVerseShown, subLegible = false, alternatePresent = false)
        assertFalse("no control under blank art", composed.control)
    }

    /**
     * TA1 (what tested): X6. A manual skip: the displayed track is still A but the engine already speaks of B and
     *   publishes B's coerced-0 position: the feed's position stays at the last value seen for A (no glide toward
     *   line 0), through repeated zero and non-zero engine reports; once the displayed track is B the position
     *   follows B's engine under the gate as usual.
     * TA2 (user-observable): while you swipe to the next song the old song's lyrics stand still instead of
     *   sliding back toward the top for a few frames.
     * TA3 (semantics preserved): INV-IV-1 sequencing (the displayed key leads the verse; the engine's snapshot
     *   can lead the pager during a manual-skip settle); Sc-F4 / J-P2-1.
     */
    @Test
    fun engineLeadsTheDisplayedTrack_positionFreezes() = runTest {
        val rig = Rig(answer = { readA })
        rig.show(a)
        launchRead(rig, a)
        rig.engine = 40_000L
        assertEquals(40_000L, rig.feed.positionMs)
        rig.engineKeyOverride = b.trackKey // the engine moved on; the pager has not rebound
        rig.engine = 0L
        assertEquals("frozen at A's last position", 40_000L, rig.feed.positionMs)
        rig.engine = 700L
        assertEquals(40_000L, rig.feed.positionMs)
        rig.show(b)
        rig.engineKeyOverride = null
        launchRead(rig, b)
        rig.engine = 0L
        assertEquals("B starts at its own first line", 0L, rig.feed.positionMs)
        rig.engine = 900L
        assertEquals(900L, rig.feed.positionMs)
    }

    /**
     * TA1 (what tested): X5. The gate arms at the key change, not at the band's birth: track B is displayed while
     *   the engine still shows A's tail; B's read is slow; the engine ticks on meanwhile; when the read lands and
     *   the band first asks for the position, it is the engine's live value, not 0.
     * TA2 (user-observable): after a skip whose lyrics load slowly, the lyrics open on the line being sung, not on
     *   the first line followed by a slide.
     * TA3 (semantics preserved): S10 (position gated at 0 until the engine reports) with its arming point moved
     *   to the change itself (Sc-F5 = G-F2 = E-F3); campaign section 4.7 #16h.
     */
    @Test
    fun gateArmsAtTheKeyChange_aLateBandFollowsTheEngine() = runTest {
        val rig = Rig(answer = { if (it == 1L) readA else readB })
        rig.show(a)
        launchRead(rig, a)
        rig.engine = 40_000L
        assertEquals(40_000L, rig.feed.positionMs)
        rig.show(b)
        rig.gates[2L] = CompletableDeferred()
        launchRead(rig, b) // notes the key while the engine still shows 40_000, then waits on the provider
        rig.engine = 41_000L
        rig.engine = 42_000L
        rig.gates.getValue(2L).complete(Unit)
        runCurrent()
        assertSame(readB, rig.feed.read)
        assertEquals("the late band opens on the live position, not on 0", 42_000L, rig.feed.positionMs)
    }

    /**
     * TA1 (what tested): Logis P2-1. The track changes while the band is gone and its key is noted at the change;
     *   a seek is then made on the NEW track while it is hidden, inside the USB zero window, and the verse is
     *   shown: the first position is the seek's target (the serial is newer than the one consumed at the change),
     *   and the first non-zero report releases it.
     * TA2 (user-observable): choosing a place right after a skip, while the lyrics are hidden, and then opening
     *   them inside the dead second a USB DAC reports shows the line you chose, not the first line.
     * TA3 (semantics preserved): campaign section 4.4 (2) / D5b; the key change consumes the pending serial at
     *   the real change time (X5), so a seek made after it is a new one.
     */
    @Test
    fun seekOnTheNewTrackWhileHidden_isNotConsumedByTheChange() = runTest {
        val rig = Rig(answer = { readA })
        rig.show(a)
        launchRead(rig, a)
        rig.engine = 30_000L
        assertEquals(30_000L, rig.feed.positionMs)
        rig.show(b)
        launchRead(rig, b)
        rig.engine = 0L
        rig.stampSeek(150_000L, 0.75f)
        rig.feed.onToggleVerse()
        assertEquals("held through the zero", 150_000L, rig.feed.positionMs)
        rig.engine = 3_000L
        assertEquals("the first non-zero report after the zero releases", 3_000L, rig.feed.positionMs)
    }

    /**
     * TA1 (what tested): X10 through the feed, the no-toggle route. The verse stays shown across a sticky advance to
     *   B; `ensureRead(b)` notes the key while the engine still shows A's tail and then waits on a slow provider;
     *   with no band yet (no `positionMs` call) a seek is stamped on the REAL record; the engine moves past the
     *   target's tolerance; the read lands and the first `positionMs` (the late band's birth) is the engine's value,
     *   not the stamped target, and the next report is followed too. A second rig does the same with the engine in
     *   the zero window at the band's birth: the target is held and the first non-zero report releases it.
     * TA2 (user-observable): after a skip whose lyrics load slowly, a tap on the seek bar before they appear does not
     *   pin them to the tapped line for the rest of the song; made in the dead second after the skip, it opens them
     *   on the chosen line until the song speaks.
     * TA3 (semantics preserved): X10 composed with X5 (the key is armed at the change by `ensureRead`, not at the
     *   band's birth) over the real `SeekDisplayState`; X3 (the zero-window evidence); campaign section 4.4 (2) / D5b.
     */
    @Test
    fun lateBornBandAfterASlowRead_aSeekMadeBeforeItsBirth_followsASpeakingEngine() = runTest {
        val rig = Rig(answer = { if (it == 1L) readA else readB })
        rig.show(a)
        launchRead(rig, a)
        rig.engine = 40_000L
        assertEquals(40_000L, rig.feed.positionMs)
        rig.show(b)
        rig.gates[2L] = CompletableDeferred()
        launchRead(rig, b) // notes B at 40_000 and waits on the provider; no band, so no positionMs call
        rig.stampSeek(100_000L, 0.5f) // the listener taps the bar while the chrome holds with no band
        rig.engine = 102_500L // past the target's tolerance by the time the read lands
        rig.gates.getValue(2L).complete(Unit)
        runCurrent()
        assertSame(readB, rig.feed.read)
        assertEquals("the late band follows the engine, not the tap", 102_500L, rig.feed.positionMs)
        rig.engine = 110_000L
        assertEquals(110_000L, rig.feed.positionMs)

        val zero = Rig(answer = { if (it == 1L) readA else readB })
        zero.show(a)
        launchRead(zero, a)
        zero.engine = 40_000L
        assertEquals(40_000L, zero.feed.positionMs)
        zero.show(b)
        zero.gates[2L] = CompletableDeferred()
        launchRead(zero, b)
        zero.engine = 0L // the USB zero window
        zero.stampSeek(100_000L, 0.5f)
        zero.gates.getValue(2L).complete(Unit)
        runCurrent()
        assertEquals("in the zero window the tap is held", 100_000L, zero.feed.positionMs)
        zero.engine = 2_000L
        assertEquals("the first non-zero report after the zero releases", 2_000L, zero.feed.positionMs)
    }

    /**
     * TA1 (what tested): (iv) the feed asleep: every getter answers its quiet value and the engine's position
     *   and the duration are never asked for (the counters stay zero), however the getters are read; a read asks
     *   for the engine's position once per NEW key (the gate's arming sample, X5) and never for the duration;
     *   awake, the position getter asks.
     * TA2 (user-observable): with the transport controls up the verse costs the Engine nothing: no position
     *   work is done on its behalf.
     * TA3 (semantics preserved): the Regent's dormancy items (1) and (3); S9 (the sources are injected so the
     *   no-subscription claim can be counted).
     */
    @Test
    fun asleepFeed_doesNoPositionWork() = runTest {
        val rig = Rig(answer = { readA })
        rig.show(a)
        launchRead(rig, a)
        assertEquals("the read samples the engine once, for the new key's gate (X5), and never the duration", 1, rig.engineReads)
        launchRead(rig, a)
        assertEquals("a repeat call for a known key samples nothing", 1, rig.engineReads)
        assertEquals(0, rig.durationReads)
        rig.engineReads = 0
        rig.store.isVerseShown = true
        rig.awake.value = false
        assertEquals("", rig.feed.trackKey)
        assertEquals(VerseCarrierState.Undetermined, rig.feed.carrier)
        assertNull(rig.feed.read)
        assertFalse(rig.feed.isVerseShown)
        assertFalse(rig.feed.lyricAltShown)
        assertEquals(0L, rig.feed.positionMs)
        assertEquals(0, rig.engineReads)
        assertEquals(0, rig.durationReads)
        rig.awake.value = true
        assertTrue(rig.feed.isVerseShown)
        rig.engine = 7_000L
        assertEquals(7_000L, rig.feed.positionMs)
        assertTrue(rig.engineReads > 0)
    }

    /**
     * TA1 (what tested): S1, S13 and POSE-7 through the feed. The verse is shown; the track changes to B (no words):
     *   the verse is STILL shown (sticky) while the swap choice made on A is gone for B and does not return when A
     *   comes back; the controls come back and go again (`awake` false, then true: the screen's collapsed flag, the
     *   feed's only sight of a restore, and the feed has no restore hook): the verse is still shown, the swap for A is
     *   still on, the carrier record is still A's and A's read is served from it; the same round trip on B, a track
     *   WITHOUT words (Absent), leaves the verse choice on; toggling the swap with no displayed track does nothing.
     * TA2 (user-observable): once the lyric view is open it stays open through the songs, and showing the transport
     *   controls and hiding them again finds it still open, without a tap, even on a song that has no words; each
     *   song opens on its own first source; only the lyric control closes the view.
     * TA3 (semantics preserved): Q3 ("Ah. Sticky then.") and POSE-7 (the Regent 2026-10-21: the choice ends only with
     *   the process), amending section 4.7's last paragraph; section 4.5.1 (the swap is cleared on every track change,
     *   untouched by a restore; no per-folder memory); B2 (the record is not session state). NOT covered: that the
     *   BAND is composed again from the retained record on the next collapse, which is the host's business
     *   (`NowPlayingVerseHostComposeTest.band_scrollsOnDrag_tapIsInert_chevronStillRestores`); the rig has no host.
     */
    @Test
    fun verseSticky_altPerTrack_bothSurviveAControlsRoundTrip() = runTest {
        val rig = Rig(answer = { if (it == 1L) readA else null })
        rig.feed.onToggleAlt()
        assertFalse(rig.feed.lyricAltShown)
        rig.show(a)
        launchRead(rig, a)
        rig.feed.onToggleVerse()
        rig.feed.onToggleAlt()
        assertTrue(rig.feed.isVerseShown)
        assertTrue(rig.feed.lyricAltShown)
        rig.show(b)
        launchRead(rig, b)
        assertTrue("the verse is sticky across tracks", rig.feed.isVerseShown)
        assertFalse(rig.feed.lyricAltShown)
        rig.show(a)
        launchRead(rig, a)
        assertFalse("A does not get its swap back", rig.feed.lyricAltShown)
        rig.feed.onToggleAlt()
        assertTrue(rig.feed.lyricAltShown)
        rig.awake.value = false
        rig.awake.value = true
        assertTrue("the verse choice survives a controls round trip (POSE-7)", rig.feed.isVerseShown)
        assertTrue("the swap for A survives a controls round trip", rig.feed.lyricAltShown)
        assertEquals("the record is not session state", a.trackKey, rig.store.record?.trackKey)
        assertSame("A's words are served from the retained record", readA, rig.feed.read)
        rig.show(b)
        launchRead(rig, b)
        assertEquals("B has no words", VerseCarrierState.Absent, rig.feed.carrier)
        rig.awake.value = false
        rig.awake.value = true
        assertTrue("the choice is kept even on a track without words", rig.feed.isVerseShown)
        assertEquals(VerseCarrierState.Absent, rig.feed.carrier)
    }

    /**
     * TA1 (what tested): POSE-7's restore edge through the feed. The verse is on and the band has advanced once with
     *   the engine at 40_000; the controls come back (`Rig.restore`: `awake` false and the feed's `onRestoreEdge`, as
     *   the screen's `LaunchedEffect(collapsed)` calls it on the falling edge); a seek is made on the bar while they
     *   show (the real `SeekDisplayState`: `pinAnchor` bumps the serial, the target 150_000 is stamped); the controls
     *   hide again (`awake` true) and the band's first `positionMs` finds the engine at 152_500: it answers the
     *   ENGINE's position and follows it, with the verse choice still on.
     * TA2 (user-observable): lyrics left on, a tap on the seek bar with the controls showing, controls hidden again:
     *   the lyrics open on the line being sung and move with it, never pinned on the tapped line for the rest of
     *   the song.
     * TA3 (semantics preserved): POSE-7 (the choice survives the restore, so the band RESUMES without a toggle) with
     *   X10/X3 (a seek the band never saw is trusted only in the zero window); the hold's own rule is
     *   `VerseSeekHoldTest` (with the defect witness); the screen's effect that calls `onRestoreEdge` on the falling
     *   edge is pinned by `VerseWiringStructureTest`, not run here (the rig has no composition).
     */
    @Test
    fun restoreEdge_resetsTheHold_aSeekWhileTheControlsShow_isFollowedNotPinned() = runTest {
        val rig = Rig(answer = { readA })
        rig.show(a)
        launchRead(rig, a)
        rig.feed.onToggleVerse()
        rig.engine = 40_000L
        assertEquals(40_000L, rig.feed.positionMs)
        rig.restore()
        assertEquals("asleep: the quiet value", 0L, rig.feed.positionMs)
        rig.stampSeek(150_000L, 0.75f)
        rig.awake.value = true
        rig.engine = 152_500L
        assertTrue("the choice is still on (POSE-7)", rig.feed.isVerseShown)
        assertEquals("the engine has passed the target: followed, not pinned", 152_500L, rig.feed.positionMs)
        rig.engine = 153_000L
        assertEquals(153_000L, rig.feed.positionMs)
    }

    /**
     * TA1 (what tested): the feed's position composes the REAL record and hold: a seek stamped on the record
     *   while the engine reports 0 reads as the stamped target; `seekReleaseCount` increments once per seek; a
     *   first non-zero report then releases it.
     * TA2 (user-observable): a tap on the seek bar moves the verse to that place at once and the count the band
     *   uses to cancel its pause moves exactly once.
     * TA3 (semantics preserved): campaign section 4.4 (2) / D5b; S4 (target ms stamped at seek time).
     */
    @Test
    fun position_holdsStampedSeekTarget_andCountsReleases() = runTest {
        val rig = Rig(answer = { readA })
        rig.show(a)
        launchRead(rig, a)
        rig.engine = 0L
        assertEquals(0L, rig.feed.positionMs)
        assertEquals(0, rig.feed.seekReleaseCount)
        rig.stampSeek(150_000L, 0.75f)
        assertEquals(1, rig.feed.seekReleaseCount)
        assertEquals(150_000L, rig.feed.positionMs)
        assertEquals(150_000L, rig.feed.positionMs)
        rig.engine = 2_000L
        assertEquals(2_000L, rig.feed.positionMs)
        assertEquals(1, rig.feed.seekReleaseCount)
    }

    /**
     * TA1 (what tested): P2-2 / (c) under X3. A seek made while the band does not exist: when the band returns
     *   with the engine in the USB zero window the seek is held (no frame of line 0) and the first non-zero report
     *   releases it; when the band returns with a NON-zero engine (the engine has spoken) the verse follows the
     *   engine and the hidden seek pins nothing, however long ago it was; and a band that returns mid-song opens
     *   on the engine's position, never on 0, even if the track changed while it was gone.
     * TA2 (user-observable): lyrics shown again inside the dead second after you seeked while they were hidden are
     *   on the line you chose; lyrics shown once the song is playing are where the song is, never pinned by an old
     *   tap; and they never open on the first line of a song that is halfway through.
     * TA3 (semantics preserved): B3/P2-2 (the `seekSerial`-derived hold lives at screen level, not in the band);
     *   campaign section 4.7 #16h (the first frame at the active line); X3 (the one evidence a resumed hold trusts
     *   is `engineMs == 0`; no clock, no horizon).
     */
    @Test
    fun seekWhileTheBandIsGone_heldOnlyInTheZeroWindow_resumeIsNeverZero() = runTest {
        val rig = Rig(answer = { readA })
        rig.show(a)
        launchRead(rig, a)
        rig.engine = 30_000L
        assertEquals(30_000L, rig.feed.positionMs)
        rig.feed.onToggleVerse() // the band goes
        rig.stampSeek(150_000L, 0.75f)
        rig.engine = 0L // the USB zero window
        rig.feed.onToggleVerse() // the band returns
        assertEquals("the hidden seek is held through the zero", 150_000L, rig.feed.positionMs)
        rig.engine = 5_000L
        assertEquals("the first non-zero report after a zero releases", 5_000L, rig.feed.positionMs)

        val late = Rig(answer = { readA })
        late.show(a)
        launchRead(late, a)
        late.engine = 30_000L
        assertEquals(30_000L, late.feed.positionMs)
        late.feed.onToggleVerse()
        late.stampSeek(150_000L, 0.75f)
        late.engine = 151_500L // the engine has spoken (near, but not within, the target's tolerance)
        late.feed.onToggleVerse()
        assertEquals("a hidden seek never pins a speaking engine", 151_500L, late.feed.positionMs)

        val mid = Rig(answer = { readA })
        mid.show(a)
        launchRead(mid, a)
        mid.engine = 20_000L
        assertEquals(20_000L, mid.feed.positionMs)
        mid.show(b) // the track changes while the band is gone
        mid.feed.onToggleVerse()
        mid.engine = 90_000L
        assertEquals("a resumed band opens on the engine, not on 0", 90_000L, mid.feed.positionMs)
    }
}
