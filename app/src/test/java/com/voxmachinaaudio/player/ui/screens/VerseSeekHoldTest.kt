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

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The verse's position truth (Rite of the Inscribed Verse, G3; campaign section 4.4 (1)(2)):
 * the live scrub, the hold through a seek (D5 Heretical, D5b USB zero window), and the guards
 * against a stale drag record and a stale position at a track change (S4, S6, S10).
 *
 * The record is a plain fake of [SeekDisplayReader] (and the real [SeekDisplayState] in the rows that name
 * it); each step calls [VerseSeekHold.advance] the way one composition does. The hold reads no clock. Track length 200_000 ms throughout; the seek target is 150_000 ms
 * (fraction 0.75) unless stated.
 *
 * Attestations are per test (`Doctrine/test_attestation_charter.md`, TA1 / TA2 / TA3).
 */
class VerseSeekHoldTest {

    private class FakeRecord : SeekDisplayReader {
        override var isDragging = false
        override var dragProgress = 0f
        override var lastSeekTargetProgress = -1f
        override var seekSerial = 0
        override var lastSeekTargetMs = -1L
        override var dragSerial = 0

        fun seek(targetMs: Long, durationMs: Long) {
            lastSeekTargetMs = targetMs
            lastSeekTargetProgress = targetMs.toFloat() / durationMs
            seekSerial += 1
        }

        fun beginDrag(fraction: Float) {
            dragSerial += 1
            isDragging = true
            dragProgress = fraction
        }
    }

    private val key = "content://media/1"
    private val duration = 200_000L
    private val target = 150_000L

    private fun VerseSeekHold.at(rec: FakeRecord, engine: Long, trackKey: String = key, durationMs: Long = duration) =
        advance(trackKey, engine, durationMs, rec)

    /** A hold at steady state on track [key]: first sight consumed, the engine moving normally. */
    private fun steady(rec: FakeRecord = FakeRecord()): Pair<VerseSeekHold, FakeRecord> {
        val hold = VerseSeekHold()
        assertEquals(40_000L, hold.at(rec, 40_000L))
        return hold to rec
    }

    /**
     * TA1 (what tested): with no seek and no drag the position is the engine's, and calling
     *   `advance` twice with the same inputs returns the same value.
     * TA2 (user-observable): an untouched verse follows the song and nothing else.
     * TA3 (semantics preserved): campaign section 4.4 (the verse's position is the displayed truth,
     *   the engine's when nothing overrides it); purity of the position function.
     */
    @Test
    fun untouched_followsEngine_idempotently() {
        val (hold, rec) = steady()
        assertEquals(41_000L, hold.at(rec, 41_000L))
        assertEquals(41_000L, hold.at(rec, 41_000L))
    }

    /**
     * TA1 (what tested): while `isDragging`, the position is `dragProgress * duration` whatever the
     *   engine reports; at drag release (serial armed, drag off) it is the stamped target.
     * TA2 (user-observable): scrubbing the seek bar makes the verse glide with the thumb (D22), and on
     *   release it stays where the thumb let go instead of jumping back to the old line.
     * TA3 (semantics preserved): campaign section 4.4 (1), "one truth": the verse shows what the bar shows.
     */
    @Test
    fun liveScrub_followsThumb_thenHoldsRelease() {
        val (hold, rec) = steady()
        rec.beginDrag(0.25f)
        assertEquals(50_000L, hold.at(rec, 41_000L))
        rec.dragProgress = 0.5f
        assertEquals(100_000L, hold.at(rec, 41_500L))
        // Release: pinAnchor (serial++, target stamped) then endDrag, in one gesture handler.
        rec.seek(100_000L, duration)
        rec.isDragging = false
        assertEquals(100_000L, hold.at(rec, 42_000L))
    }

    /**
     * TA1 (what tested): D5b. A seek tapped inside the USB zero window: the engine reports 0 on the
     *   composition that first sees the new serial and for several reports after; each returns the
     *   stamped target ms (never 0, never the old line); the first non-zero report after the zeros
     *   releases the hold and the verse follows the engine.
     * TA2 (user-observable): tapping the seek bar right after a skip on a USB DAC does not send the
     *   verse to the first line and back; it waits on the line you chose until the engine speaks.
     * TA3 (semantics preserved): campaign section 4.4 (2): hold until the first non-zero report after
     *   the seek; the slider's `progress < 0.005f` release is not inherited (S4a: no frame of 0).
     */
    @Test
    fun usbZeroWindow_holdsTargetThroughZeros_releasesOnFirstNonZeroAfterZero() {
        val rec = FakeRecord()
        val hold = VerseSeekHold()
        assertEquals(0L, hold.at(rec, 0L)) // first sight, in the window
        rec.seek(target, duration)
        assertEquals("the very composition that sees the serial already holds", target, hold.at(rec, 0L))
        assertEquals(target, hold.at(rec, 0L))
        assertEquals(target, hold.at(rec, 0L))
        // The gate opens: a non-zero report far from the target (the window lasted a while) releases.
        assertEquals(3_000L, hold.at(rec, 3_000L))
        assertEquals(3_100L, hold.at(rec, 3_100L))
    }

    /**
     * TA1 (what tested): a seek in the normal lane: the engine first reports a stale pre-seek position
     *   (non-zero, far from the target), the hold keeps the target; reports converging on the target
     *   (within 0.005 of the track) release it.
     * TA2 (user-observable): after a tap on the seek bar the verse does not flash back to the old line
     *   for the ~100 ms the engine still reports the old position.
     * TA3 (semantics preserved): campaign section 4.4 (2) and the slider's own anchor (the race
     *   `ElegantSlider` documents: seek dispatch to pacing-loop processing); "first non-zero report"
     *   read literally would end the hold on the stale snapshot, so a zero must precede it.
     */
    @Test
    fun normalLane_staleSnapshotDoesNotRelease_convergenceDoes() {
        val (hold, rec) = steady()
        rec.seek(target, duration)
        assertEquals(target, hold.at(rec, 40_100L))
        assertEquals(target, hold.at(rec, 40_200L))
        // 0.7475 against the 0.75 target: |diff| = 0.0025 < 0.005, converged, the engine leads.
        assertEquals(149_500L, hold.at(rec, 149_500L))
        assertEquals(150_100L, hold.at(rec, 150_100L))
    }

    /**
     * TA1 (what tested): T14. The track changes and a seek is tapped while the reported duration is
     *   still the previous track's (here 100_000 ms against the real 200_000): the held value is the
     *   ms stamped at seek time, unchanged when the duration then corrects.
     * TA2 (user-observable): a seek just after a skip lands on the line you tapped, not on a line scaled
     *   by the wrong track's length.
     * TA3 (semantics preserved): S4(b): the target is held in milliseconds, never recomputed from
     *   `lastSeekTargetProgress x durationMs`.
     */
    @Test
    fun heldTarget_isStampedMs_notRecomputedFromStaleDuration() {
        val rec = FakeRecord()
        val hold = VerseSeekHold()
        hold.advance("A", 90_000L, 100_000L, rec)
        // Track B begins; the duration is stale; the engine is pinned at 0 (USB zero window).
        hold.advance("B", 0L, 100_000L, rec)
        rec.seek(150_000L, 200_000L)
        assertEquals(150_000L, hold.advance("B", 0L, 100_000L, rec))
        assertEquals(150_000L, hold.advance("B", 0L, 200_000L, rec)) // duration corrects: still the stamped ms
    }

    /**
     * TA1 (what tested): a track change drops a live hold at once, and while the engine still reports
     *   the old track's last position the verse reads 0 (S10); it follows as soon as the engine
     *   reports a different position.
     * TA2 (user-observable): on the Heretical lane, where the new track and its position arrive
     *   separately, the new song's verse starts at its first line and never glides from the old song's tail.
     * TA3 (semantics preserved): INV-IV-1 sequencing; S10 (trackKey and position have separate writers).
     */
    @Test
    fun trackChange_dropsHold_gatesPositionUntilEngineReports() {
        val (hold, rec) = steady()
        rec.seek(target, duration)
        assertEquals(target, hold.at(rec, 0L))
        // Track B displayed while the engine still shows A's tail.
        assertEquals(0L, hold.at(rec, 190_000L, trackKey = "content://media/2"))
        assertEquals(0L, hold.at(rec, 190_000L, trackKey = "content://media/2"))
        // B's first report.
        assertEquals(500L, hold.at(rec, 500L, trackKey = "content://media/2"))
        assertEquals(700L, hold.at(rec, 700L, trackKey = "content://media/2"))
    }

    /**
     * TA1 (what tested): the position gate is lifted by a seek (the listener named a place) and by a scrub.
     * TA2 (user-observable): choosing a place right after a skip is honoured at once.
     * TA3 (semantics preserved): S10 gate bounded; section 4.4 (2).
     */
    @Test
    fun positionGate_liftedBySeekAndScrub() {
        val (hold, rec) = steady()
        assertEquals(0L, hold.at(rec, 190_000L, trackKey = "B"))
        rec.seek(60_000L, duration)
        assertEquals(60_000L, hold.at(rec, 190_000L, trackKey = "B"))

        val (hold2, rec2) = steady()
        assertEquals(0L, hold2.at(rec2, 190_000L, trackKey = "B"))
        rec2.beginDrag(0.1f)
        assertEquals(20_000L, hold2.at(rec2, 190_000L, trackKey = "B"))
    }

    /**
     * TA1 (what tested): a scrub beginning while a seek is held supersedes it (the slider drops its
     *   anchor at drag start); a scrub cancelled without a release returns to the engine, not to the old target.
     * TA2 (user-observable): grabbing the bar again abandons the earlier tap, and letting go without
     *   moving does not resurrect it.
     * TA3 (semantics preserved): `SeekDisplayState.beginDrag` clears the anchor; S4(c) "or isDragging becoming true".
     */
    @Test
    fun scrubBeginning_supersedesHold() {
        val (hold, rec) = steady()
        rec.seek(target, duration)
        assertEquals(target, hold.at(rec, 0L)) // sawZero, held
        rec.beginDrag(0.1f)
        assertEquals(20_000L, hold.at(rec, 0L))
        rec.isDragging = false // cancel: no pinAnchor, no serial change
        assertEquals(41_000L, hold.at(rec, 41_000L))
    }

    /**
     * TA1 (what tested): S6. `isDragging` is left standing across a track change (the slider's
     *   `pointerInput(durationMs)` restarted mid-scrub): the position is the engine's (gated at 0 until it reports),
     *   not the phantom thumb, until `dragSerial` moves; the next real scrub is followed at once, and a plain
     *   `isDragging = false` also clears the distrust.
     * TA2 (user-observable): letting a song change under your finger on the seek bar does not leave the
     *   verse stuck at a line the new song never asked for.
     * TA3 (semantics preserved): D-GH-3 narrow read-only consumer; the slider is untouched (feed-side guard).
     */
    @Test
    fun staleDrag_ignoredAcrossTrackChange_untilNextScrub() {
        val (hold, rec) = steady()
        rec.beginDrag(0.9f)
        assertEquals(180_000L, hold.at(rec, 40_000L))
        // The song changes under the finger; no onDragCancel arrives; isDragging stays true.
        assertEquals(0L, hold.at(rec, 190_000L, trackKey = "B"))
        assertEquals(300L, hold.at(rec, 300L, trackKey = "B"))
        assertEquals(400L, hold.at(rec, 400L, trackKey = "B"))
        rec.beginDrag(0.5f) // a genuine new scrub
        assertEquals(100_000L, hold.at(rec, 500L, trackKey = "B"))
        rec.isDragging = false
        assertEquals(600L, hold.at(rec, 600L, trackKey = "B"))

        val (hold2, rec2) = steady()
        rec2.beginDrag(0.9f)
        hold2.at(rec2, 40_000L)
        hold2.at(rec2, 190_000L, trackKey = "B")
        rec2.isDragging = false // the stale flag finally clears
        rec2.beginDrag(0.5f)    // and a later scrub is followed
        assertEquals(100_000L, hold2.at(rec2, 500L, trackKey = "B"))
    }

    /**
     * TA1 (what tested): X3 (replaces the freshness-horizon row). The band is gone (`reset`), a seek is made on the
     *   bar, and the band returns with the engine in its USB zero window: the very first value is the stamped
     *   target (no frame of 0) and the first non-zero report after the zero releases it. The SAME hidden seek
     *   returned to with a NON-zero engine is not held at all: C-1, `engine = 151_500` against a 150_000 target
     *   follows the engine at once and keeps following it, and a far stale engine follows too.
     * TA2 (user-observable): lyrics shown again inside the dead second after you seeked while they were hidden are on
     *   the line you chose; lyrics shown once the song is playing are where the song is, never pinned for the rest
     *   of the track by an old tap.
     * TA3 (semantics preserved): B3 / P2-2 (the `seekSerial`-derived hold lives at screen level, not in the band);
     *   X3: the ONE evidence a resumed hold trusts is `engineMs == 0` (the USB zero window); a non-zero engine means
     *   follow the engine. This corrects the earlier claim that a hold's "age is judged on resume": no clock exists.
     */
    @Test
    fun resume_unseenSeek_isHeldOnlyWhileTheEngineIsZero() {
        val (hold, rec) = steady()
        hold.reset()
        rec.seek(target, duration)
        assertEquals(target, hold.at(rec, 0L))
        assertEquals(target, hold.at(rec, 0L))
        assertEquals(3_000L, hold.at(rec, 3_000L))

        val (hold2, rec2) = steady()
        hold2.reset()
        rec2.seek(target, duration)
        assertEquals("C-1: a speaking engine is followed, no pin", 151_500L, hold2.at(rec2, 151_500L))
        assertEquals(152_000L, hold2.at(rec2, 152_000L))
        assertEquals(40_000L, hold2.at(rec2, 40_000L))

        val (hold3, rec3) = steady()
        hold3.reset()
        rec3.seek(target, duration)
        assertEquals("a far, stale, non-zero engine is followed too", 41_000L, hold3.at(rec3, 41_000L))
    }

    /**
     * TA1 (what tested): a seek hold still in force when the band goes (`reset`) survives the absence only while the
     *   engine still reports 0 at the return; once the engine reports a non-zero position at the return the hold is
     *   dropped and the verse follows the engine.
     * TA2 (user-observable): hiding and re-showing the lyrics in the USB window keeps the line you chose; doing so
     *   after the song has started moving does not pin them.
     * TA3 (semantics preserved): B3; X3 (the zero window is the one evidence the resumed hold trusts; the horizon
     *   is struck).
     */
    @Test
    fun resume_aHoldInForce_survivesWhileZero_droppedOnceTheEngineSpeaks() {
        val (hold, rec) = steady()
        rec.seek(target, duration)
        assertEquals(target, hold.at(rec, 0L))
        hold.reset()
        assertEquals(target, hold.at(rec, 0L))

        val (hold2, rec2) = steady()
        rec2.seek(target, duration)
        assertEquals(target, hold2.at(rec2, 0L))
        hold2.reset()
        assertEquals("the engine spoke while the band was gone", 2_000L, hold2.at(rec2, 2_000L))
        assertEquals(2_100L, hold2.at(rec2, 2_100L))
    }

    /**
     * TA1 (what tested): X5. The gate is armed by [VerseSeekHold.noteKey] at the key change: a band that first
     *   calls `advance` later, after the engine has moved, gets the live position at once (not 0); with no
     *   `noteKey` the same sequence opens on 0 (the old birth-time arming), proving the call is what arms it. A
     *   second `noteKey` for a known key does not even sample the engine.
     * TA2 (user-observable): after a skip whose lyrics load slowly, the verse opens on the line being sung.
     * TA3 (semantics preserved): S10 (position gated at 0 until the engine reports) with its arming point moved to
     *   the change (Sc-F5 = G-F2 = E-F3); the gate stays armed for a band born with the engine unmoved.
     */
    @Test
    fun noteKey_armsTheGateAtTheChange_aLaterBandFollowsTheEngine() {
        val (hold, rec) = steady()
        var samples = 0
        hold.noteKey("B", { samples++; 40_000L }, rec) // the change, engine still at A's tail
        assertEquals(1, samples)
        hold.noteKey("B", { samples++; 40_000L }, rec)
        assertEquals("a known key samples nothing", 1, samples)
        assertEquals("the late band follows the moved engine", 42_000L, hold.at(rec, 42_000L, trackKey = "B"))

        val (hold2, rec2) = steady()
        hold2.noteKey("B", { 40_000L }, rec2)
        assertEquals("an unmoved engine is still gated", 0L, hold2.at(rec2, 40_000L, trackKey = "B"))
        assertEquals(500L, hold2.at(rec2, 500L, trackKey = "B"))

        val (hold3, rec3) = steady()
        assertEquals("no noteKey: armed at the band's birth, opens on 0", 0L, hold3.at(rec3, 42_000L, trackKey = "B"))
    }

    /**
     * TA1 (what tested): Logis P2-1. `noteKey` at a key change consumes the pending seek serial, so a seek made
     *   afterwards on the new track (the band still gone) carries a newer serial and is held when the band
     *   returns in the zero window; the same seek is dropped if the key is first noted only at the band's return.
     * TA2 (user-observable): choosing a place right after a skip, with the lyrics hidden, then showing them in the
     *   dead second, lands on the chosen line.
     * TA3 (semantics preserved): campaign section 4.4 (2) / D5b; X5.
     */
    @Test
    fun noteKey_consumesThePendingSerial_soALaterSeekIsNew() {
        val (hold, rec) = steady()
        hold.noteKey("B", { 40_000L }, rec)
        rec.seek(target, duration)
        hold.reset()
        assertEquals(target, hold.at(rec, 0L, trackKey = "B"))
        assertEquals(3_000L, hold.at(rec, 3_000L, trackKey = "B"))

        val (hold2, rec2) = steady()
        rec2.seek(target, duration) // no noteKey: the change is first seen at the band's return, after the seek
        hold2.reset()
        assertEquals("the seek was consumed by the late change", 0L, hold2.at(rec2, 0L, trackKey = "B"))
    }

    /**
     * TA1 (what tested): X10 (Logis P1-1). The key is noted (`noteKey("B")`, the feed's arming at the change) and
     *   a seek is stamped on the record BEFORE the band's first `advance` on B, with NO `reset` between (a band
     *   born late after a sticky advance, not a toggle): the first `advance`, with a non-zero engine past the
     *   target's tolerance, follows the engine, and so do the next two; the seek pins nothing.
     * TA2 (user-observable): after a skip whose lyrics load slowly, tapping the seek bar before they appear does
     *   not leave the lyrics stuck on the tapped line for the rest of the song once the song has moved on.
     * TA3 (semantics preserved): X10: "a seek the band never saw" is one made between an arming event (a key note
     *   or a reset) and the band's first advance after it, not only one made across a `reset`; X3 (the one
     *   evidence an unseen hold trusts is `engineMs == 0`); the host's `key(displayed)` builds a fresh band on
     *   every key (`VerseWiringStructureTest.bandIsRekeyed_onTrackSwapAndReadIdentity`).
     */
    @Test
    fun lateBornBand_noReset_unseenSeekWithANonZeroEngine_followsTheEngine() {
        val (hold, rec) = steady()
        hold.noteKey("B", { 40_000L }, rec) // the change, noted by the feed; no band is born yet
        rec.seek(100_000L, duration)         // the listener taps the bar while the chrome holds with no band
        assertEquals("the late band's first frame follows the engine", 102_500L, hold.at(rec, 102_500L, trackKey = "B"))
        assertEquals(103_000L, hold.at(rec, 103_000L, trackKey = "B"))
        assertEquals(110_000L, hold.at(rec, 110_000L, trackKey = "B"))
    }

    /**
     * TA1 (what tested): X10, the zero window. The same arming (`noteKey("B")`, a seek, no `reset`) with the engine
     *   reporting 0 on the band's first `advance`: the stamped target is held through the zeros (no frame of 0) and
     *   the first non-zero report after them releases it. (A guard on the cure's other edge: it passes with or
     *   without X10, since inside the zero window a seen and an unseen seek are held alike.)
     * TA2 (user-observable): tapping the bar in the dead second after a skip, before slow lyrics appear, opens them
     *   on the line you chose and lets them follow the song once it speaks.
     * TA3 (semantics preserved): X10 with X3: an unseen seek is held on the zero-window evidence alone; D5b.
     */
    @Test
    fun lateBornBand_noReset_unseenSeekInTheZeroWindow_isHeldThenReleased() {
        val (hold, rec) = steady()
        hold.noteKey("B", { 40_000L }, rec)
        rec.seek(100_000L, duration)
        assertEquals(100_000L, hold.at(rec, 0L, trackKey = "B"))
        assertEquals(100_000L, hold.at(rec, 0L, trackKey = "B"))
        assertEquals("the first non-zero report after the zeros releases", 2_000L, hold.at(rec, 2_000L, trackKey = "B"))
    }

    /**
     * TA1 (what tested): X10 does not widen the rule. The key is noted, the band advances ONCE on B (it is alive),
     *   and only THEN a seek is made: the next `advance`, with a non-zero, unconverged engine, holds the target (the
     *   seen-seek rule is unchanged). This row fails if "unseen" were read as "every seek after a key note".
     * TA2 (user-observable): tapping the seek bar with the lyrics open still moves them to the tapped line at once
     *   and keeps them there while the engine catches up.
     * TA3 (semantics preserved): campaign section 4.4 (2) (a seek the band is present for is held until the engine
     *   speaks); X10's boundary is the band's FIRST advance after the arming event, no later.
     */
    @Test
    fun liveSeek_afterTheBandHasAdvancedOnce_isStillHeldOffTheZeroWindow() {
        val (hold, rec) = steady()
        hold.noteKey("B", { 40_000L }, rec)
        assertEquals(50_000L, hold.at(rec, 50_000L, trackKey = "B")) // the band is alive on B
        rec.seek(100_000L, duration)
        assertEquals("a seen seek is held whatever the engine says", 100_000L, hold.at(rec, 50_500L, trackKey = "B"))
        assertEquals(100_000L, hold.at(rec, 51_000L, trackKey = "B"))
    }

    /**
     * TA1 (what tested): the drag-frame ordering. The key is noted (`noteKey("B")`), a drag begins, and the band's
     *   first `advance` on B is a DRAG frame (the position is the thumb's, the engine non-zero and unconverged):
     *   that frame counts as the band's first advance after the arming. The drag ends, a seek is stamped, and the
     *   next `advance` with a non-zero engine HOLDS the stamped target (a seen seek), not the engine.
     * TA2 (user-observable): scrubbing the bar as the next song's lyrics appear and then tapping it keeps the
     *   lyrics on the tapped line until the song catches up, instead of letting them run off with the engine.
     * TA3 (semantics preserved): X10's boundary (the band's FIRST advance after the arming event, whatever kind
     *   of frame it is) and campaign section 4.4 (1)(2) (a seek the band was present for is held). Fails if
     *   `advancedSinceArm` were marked only after the drag's early return (the first seek after the drag would
     *   then read as unseen and follow the engine).
     */
    @Test
    fun dragFrame_isTheBandsFirstAdvanceAfterArming_soTheNextSeekIsSeen() {
        val (hold, rec) = steady()
        hold.noteKey("B", { 40_000L }, rec)
        rec.beginDrag(0.3f)
        assertEquals("the drag frame shows the thumb", 60_000L, hold.at(rec, 50_000L, trackKey = "B"))
        rec.isDragging = false
        rec.seek(100_000L, duration)
        assertEquals("the seek after the drag frame is a seen seek: held", 100_000L, hold.at(rec, 50_500L, trackKey = "B"))
        assertEquals(100_000L, hold.at(rec, 51_000L, trackKey = "B"))
    }

    /**
     * TA1 (what tested): X9(b), over the REAL [SeekDisplayState] (not the fake): `beginDrag` increments `dragSerial`
     *   and sets `isDragging`; `stampSeekTargetMs` sets `lastSeekTargetMs` and nothing else; a seek pinned and
     *   stamped like the screen does is held by the hold at the stamped ms; and a drag left standing across a key
     *   change (no `endDrag`) is ignored by the hold until the next `beginDrag` moves `dragSerial`.
     * TA2 (user-observable): letting a song change under your finger on the seek bar does not leave the verse
     *   stuck, and a tap on the bar is held at the second you tapped.
     * TA3 (semantics preserved): G-H's record is read through its read-only face (D-GH-3); S6 (stale drag) and S4(b)
     *   (target in ms) against the real record that the screen writes, not a stand-in.
     */
    @Test
    fun realRecord_serialsAndStamp_driveTheHold() {
        val rec = SeekDisplayState()
        assertEquals(0, rec.dragSerial)
        rec.beginDrag(0.9f)
        assertEquals(1, rec.dragSerial)
        assertEquals(true, rec.isDragging)
        val hold = VerseSeekHold()
        assertEquals(180_000L, hold.advance(key, 40_000L, duration, rec))
        // The song changes under the finger; the slider's pointerInput restarted; no endDrag arrives.
        assertEquals(0L, hold.advance("B", 190_000L, duration, rec))
        assertEquals("the stale drag is ignored", 300L, hold.advance("B", 300L, duration, rec))
        rec.beginDrag(0.5f)
        assertEquals(2, rec.dragSerial)
        assertEquals("a genuine new scrub is followed", 100_000L, hold.advance("B", 400L, duration, rec))
        rec.endDrag()
        rec.stampSeekTargetMs(150_000L)
        assertEquals(150_000L, rec.lastSeekTargetMs)
        rec.pinAnchor(0.75f)
        assertEquals(1, rec.seekSerial)
        assertEquals("the stamped ms is held", 150_000L, hold.advance("B", 500L, duration, rec))
    }

    /**
     * TA1 (what tested): a band that resumes after a track change that happened while it was gone opens on the
     *   engine's position at once, with no zero gate (a normal change, inside a live band, still gates).
     * TA2 (user-observable): lyrics shown again halfway through a song open on the line being sung, never on the
     *   first line followed by a jump.
     * TA3 (semantics preserved): campaign section 4.7 #16h (the first frame at the active line), the standing order (c).
     */
    @Test
    fun resume_afterTrackChangeInTheGap_isNeverGatedAtZero() {
        val (hold, rec) = steady()
        hold.reset()
        assertEquals(90_000L, hold.at(rec, 90_000L, trackKey = "content://media/2"))
        assertEquals(90_100L, hold.at(rec, 90_100L, trackKey = "content://media/2"))
    }

    /**
     * TA1 (what tested): POSE-7's restore edge at hold level. A band at steady state (one advance made); the controls
     *   are restored and the band goes while the choice stays, so the feed calls `reset`; a seek is made on the bar
     *   while the controls show (new serial, target 150_000 stamped); the next collapse's first `advance` finds the
     *   engine non-zero and already past the target (152_500): the position is the ENGINE's, and follows it after.
     * TA2 (user-observable): lyrics left on, controls shown, a tap on the seek bar, controls hidden again: the lyrics
     *   open on the line being sung, never pinned on the tapped line for the rest of the song.
     * TA3 (semantics preserved): X10 (a seek first observed on the first advance after an arming event is UNSEEN) and
     *   X3 (an unseen seek is trusted only in the zero window), applied to the restore edge that POSE-7 made a
     *   reachable state (the choice survives the restore, so the band resumes without a toggle). The feed's call at
     *   the edge is `NowPlayingVerseFeedTest`; the screen's effect is pinned by `VerseWiringStructureTest`. The
     *   sibling row below is the defect's witness.
     */
    @Test
    fun restoreEdge_reset_thenASeekWhileTheControlsShow_followsTheEngineOnTheNextCollapse() {
        val (hold, rec) = steady()
        hold.reset()
        rec.seek(target, duration)
        assertEquals("the engine has passed the target: followed, not pinned", 152_500L, hold.at(rec, 152_500L))
        assertEquals(153_000L, hold.at(rec, 153_000L))
        assertEquals("a far engine is followed too", 40_000L, hold.at(rec, 40_000L))
    }

    /**
     * TA1 (what tested): WITNESS OF THE P0, not of a desired outcome. The same sequence WITHOUT the `reset` at the
     *   restore edge: the seek is first observed on an advance that is neither a resume nor the first after an arming
     *   event, so it counts as SEEN and is held; the engine at 152_500 is 0.0125 of the track from the target, outside
     *   the 0.005 convergence, no zero is ever observed, so `advance` keeps returning 150_000 as the engine moves on.
     * TA2 (user-observable): what the coda's first cut would have done: lyrics left on across a controls round trip
     *   with a seek in between stay pinned on the tapped line until the track changes.
     * TA3 (semantics preserved): documents the shape the `reset` at the restore edge exists to prevent (the fresh
     *   Logis on the coda, 2026-10-21, P0); the hold's own rules are unchanged (a seen seek is held until convergence,
     *   a zero-then-non-zero report, a track change or a scrub).
     */
    @Test
    fun restoreEdge_withoutTheReset_aSeekWhileTheControlsShow_pinsTheVerse_defectWitness() {
        val (hold, rec) = steady()
        rec.seek(target, duration)
        assertEquals(target, hold.at(rec, 152_500L))
        assertEquals("pinned: the engine moves on, the hold does not release", target, hold.at(rec, 160_000L))
        assertEquals(target, hold.at(rec, 190_000L))
    }
}
