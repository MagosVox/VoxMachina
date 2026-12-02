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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Hoist-equivalence witness for [SeekDisplayState] (Rite of the Inscribed Verse, G-H -- Fork E,
 * E2). No Compose runtime or composition is needed: the record's members are plain functions
 * over snapshot state, and the slider calls them in a fixed per-frame order that [frame]
 * reproduces.
 *
 * The strongest test here is [hoisted record matches the pre-hoist slider locals on every
 * frame of a scripted session]: it keeps a verbatim copy of the pre-hoist slider logic
 * ([LegacySliderLocals], transcribed from `ElegantSlider` at `087ed6c2d`) and drives both it and
 * the record through the same event script, asserting identical values on every frame.
 * Every other test pins one named row of the contract.
 *
 * Each test carries the TA1/TA2/TA3 attestations required by `Doctrine/test_attestation_charter.md`.
 */
class SeekDisplayStateTest {

    /** One frame of the slider, in the slider's composition order. */
    private data class Frame(val displayProgress: Float, val displayMs: Long)

    private fun SeekDisplayState.frame(
        positionMs: Long,
        durationMs: Long,
        hasCoherenceGateZero: Boolean,
    ): Frame {
        val progress = if (durationMs > 0) positionMs.toFloat() / durationMs else 0f
        val displayProgress = displayProgress(progress)          // read FIRST ...
        releaseAnchorIfSettled(progress, hasCoherenceGateZero)   // ... then the in-composition write ...
        val displayMs = displayMs(positionMs, durationMs)        // ... then read AFTER it.
        return Frame(displayProgress, displayMs)
    }

    /** The pre-hoist `ElegantSlider` locals and clauses, transcribed verbatim (plain fields). */
    private class LegacySliderLocals {
        var isDragging = false
        var dragProgress = 0f
        var seekAnchorProgress = -1f

        fun frame(positionMs: Long, durationMs: Long, hasCoherenceGateZero: Boolean): Frame {
            val progress = if (durationMs > 0) positionMs.toFloat() / durationMs else 0f
            val displayProgress = when {
                isDragging -> dragProgress
                seekAnchorProgress >= 0f -> seekAnchorProgress
                else -> progress
            }
            if (seekAnchorProgress >= 0f &&
                shouldReleaseAnchor(progress, seekAnchorProgress, hasCoherenceGateZero)) {
                seekAnchorProgress = -1f
            }
            val displayMs = when {
                isDragging -> (dragProgress * durationMs).toLong()
                seekAnchorProgress >= 0f -> (seekAnchorProgress * durationMs).toLong()
                else -> positionMs
            }
            return Frame(displayProgress, displayMs)
        }

        fun dragStart(f: Float) { isDragging = true; seekAnchorProgress = -1f; dragProgress = f }
        fun dragMove(f: Float): Float {
            val prev = dragProgress
            dragProgress = f
            return (dragProgress - prev).let {
                when { it > 0.001f -> 1f; it < -0.001f -> -1f; else -> 0f }
            }
        }
        fun dragEnd() { seekAnchorProgress = dragProgress; isDragging = false }
        fun dragCancel() { isDragging = false }
        fun tap(f: Float) { seekAnchorProgress = f }
    }

    private val duration = 200_000L

    // -- (a) the section TR6(b) coherence-zero window ----------------------------------------------

    /**
     * TA1 (what tested): a tap pins the anchor at 0.5; the engine then reports progress pinned at
     *   0 (the USB generation-coherence gate's sustained zero) with `hasCoherenceGateZero = true`.
     *   On the release frame displayProgress still shows the anchor (it is read before the
     *   release clause) and shows live on the next; displayMs is live already on the release
     *   frame (it is read after the clause). A later non-zero report then shows live on both.
     * TA2 (user-observable): 0:00 shows only inside the USB incoherence window, and the seek bar
     *   never stays pinned at the tapped spot forever when the gate holds the position at zero.
     * TA3 (semantics): preserves Rite of the Held Position I2 (USB coherence-gate escape
     *   preserved, byte-identical) and Inscribed Verse section 4.4 (slider unchanged by E2).
     */
    @Test
    fun `usb coherence zero window releases the anchor on the same frame the old clause did`() {
        val s = SeekDisplayState()
        s.pinAnchor(0.5f)

        val f1 = s.frame(positionMs = 0L, durationMs = duration, hasCoherenceGateZero = true)
        // Frame order: displayProgress was read before the release; displayMs after it.
        assertEquals(0.5f, f1.displayProgress, 0f)
        assertEquals(0L, f1.displayMs)
        assertEquals(SeekDisplayState.ANCHOR_UNSET, s.seekAnchorProgress, 0f)

        val f2 = s.frame(positionMs = 0L, durationMs = duration, hasCoherenceGateZero = true)
        assertEquals(0f, f2.displayProgress, 0f)
        assertEquals(0L, f2.displayMs)

        // The gate opens: a non-zero report is shown live on both outputs.
        val f3 = s.frame(positionMs = 10_000L, durationMs = duration, hasCoherenceGateZero = true)
        assertEquals(0.05f, f3.displayProgress, 0f)
        assertEquals(10_000L, f3.displayMs)
    }

    /**
     * TA1 (what tested): same pinned anchor and zero progress as above, but
     *   `hasCoherenceGateZero = false` (Heretical/Penitent): the anchor survives every zero frame.
     * TA2 (user-observable): after a seek on the Heretical road the bar holds at the seeked
     *   position and never flashes 0:00 while the restarted session rebuilds.
     * TA3 (semantics): preserves Rite of the Held Position I1 (Heretical transient zero
     *   suppressed) and Inscribed Verse section 4.4 (slider unchanged by E2).
     */
    @Test
    fun `heretical transient zero holds the anchor frame after frame`() {
        val s = SeekDisplayState()
        s.pinAnchor(0.5f)
        repeat(5) {
            val f = s.frame(positionMs = 0L, durationMs = duration, hasCoherenceGateZero = false)
            assertEquals(0.5f, f.displayProgress, 0f)
            assertEquals(100_000L, f.displayMs)
        }
        assertEquals(0.5f, s.seekAnchorProgress, 0f)
    }

    // -- (b) convergence ---------------------------------------------------------------------------

    /**
     * TA1 (what tested): with the anchor at 0.5, progress 0.504 (inside the 0.005f tolerance)
     *   releases on either path; progress 0.506 (outside) holds on both.
     * TA2 (user-observable): once the engine catches up to a seek the bar hands back to the
     *   live position without a jump; until it does, the bar does not flash the stale position.
     * TA3 (semantics): preserves the primary `|progress - anchor| < 0.005f` term of
     *   [shouldReleaseAnchor], the same predicate the slider used before the hoist.
     */
    @Test
    fun `convergence within tolerance releases and outside tolerance holds`() {
        for (gate in listOf(true, false)) {
            val near = SeekDisplayState().apply { pinAnchor(0.5f) }
            near.frame(positionMs = 100_800L, durationMs = duration, hasCoherenceGateZero = gate)
            assertEquals(SeekDisplayState.ANCHOR_UNSET, near.seekAnchorProgress, 0f)

            val far = SeekDisplayState().apply { pinAnchor(0.5f) }
            far.frame(positionMs = 101_200L, durationMs = duration, hasCoherenceGateZero = gate)
            assertEquals(0.5f, far.seekAnchorProgress, 0f)
        }
    }

    // -- (c) display precedence --------------------------------------------------------------------

    /**
     * TA1 (what tested): with a drag in progress AND an anchor present, the display is the drag
     *   fraction; with the drag ended and the anchor present, the anchor; with neither, the live
     *   value -- for both [SeekDisplayState.displayProgress] and [SeekDisplayState.displayMs].
     * TA2 (user-observable): the seek bar and the left timestamp follow the finger while
     *   scrubbing, hold the seeked position after release, and show the live position otherwise;
     *   the two never disagree about which of the three they are showing.
     * TA3 (semantics): preserves the shipped `when` order isDragging -> anchor -> live, which
     *   Inscribed Verse section 4.4 (1) requires the hoisted record to keep byte-identical.
     */
    @Test
    fun `display precedence is drag then anchor then live`() {
        val s = SeekDisplayState()
        // live
        assertEquals(0.25f, s.displayProgress(0.25f), 0f)
        assertEquals(50_000L, s.displayMs(50_000L, duration))
        // anchor beats live
        s.pinAnchor(0.75f)
        assertEquals(0.75f, s.displayProgress(0.25f), 0f)
        assertEquals(150_000L, s.displayMs(50_000L, duration))
        // drag beats anchor (a drag start clears the anchor, so the overlap is forced
        // synthetically; the holder's precedence must not depend on how it arose)
        s.beginDrag(0.1f)
        s.pinAnchor(0.75f)
        assertEquals(0.1f, s.displayProgress(0.25f), 0f)
        assertEquals(20_000L, s.displayMs(50_000L, duration))
    }

    // -- (d) gesture writers -----------------------------------------------------------------------

    /**
     * TA1 (what tested): a drag cancelled mid-scrub clears `isDragging` and leaves the anchor and
     *   the last drag fraction untouched; a drag-end pins the anchor at the released fraction
     *   BEFORE it clears `isDragging` (the shipped handler order); drag start drops any anchor.
     * TA2 (user-observable): on the display side, cancelling a scrub (e.g. the system steals
     *   the gesture) lets the bar fall back to the live position with no pinned seek target;
     *   releasing a scrub holds the bar at the release point until the engine catches up, with
     *   no flash of the old position.
     * TA3 (semantics): preserves the `ElegantSlider` gesture-handler contract moved verbatim
     *   behind [SeekDisplayState] by Inscribed Verse G-H (campaign section 5, G-H).
     */
    @Test
    fun `drag cancel clears drag only and drag end pins the released fraction`() {
        val s = SeekDisplayState()
        s.pinAnchor(0.9f)
        s.beginDrag(0.3f)
        assertTrue(s.isDragging)
        assertEquals(SeekDisplayState.ANCHOR_UNSET, s.seekAnchorProgress, 0f) // drag start dropped the anchor

        s.dragTo(0.4f)
        s.endDrag() // cancel
        assertFalse(s.isDragging)
        assertEquals(SeekDisplayState.ANCHOR_UNSET, s.seekAnchorProgress, 0f)
        assertEquals(0.4f, s.dragProgress, 0f)

        s.beginDrag(0.2f)
        s.dragTo(0.6f)
        val released = s.dragProgress
        s.pinAnchor(released) // the drag-end handler's first write ...
        assertTrue(s.isDragging) // ... lands while still dragging ...
        s.endDrag() // ... and the clear comes after (haptic and seek dispatch sit between).
        assertFalse(s.isDragging)
        assertEquals(0.6f, s.seekAnchorProgress, 0f)
    }

    /**
     * TA1 (what tested): [SeekDisplayState.dragTo] returns +1f / -1f / 0f for moves beyond,
     *   beyond-negative, and within the 0.001f threshold.
     * TA2 (user-observable): the transport cog spins in the scrub's direction and rests when the
     *   finger is still.
     * TA3 (semantics): preserves the direction thresholds `ElegantSlider` fed to
     *   `onScrubStateChanged` before the hoist (G-H: callbacks byte-identical).
     */
    @Test
    fun `drag direction thresholds are unchanged`() {
        val s = SeekDisplayState()
        s.beginDrag(0.5f)
        assertEquals(1f, s.dragTo(0.51f), 0f)
        assertEquals(-1f, s.dragTo(0.40f), 0f)
        assertEquals(0f, s.dragTo(0.4005f), 0f)
    }

    // -- release-independent seek facts (read-only forward seam for the verse) ---------------------

    /**
     * TA1 (what tested): a tap and a drag-end (the two [SeekDisplayState.pinAnchor] callers)
     *   each stamp `lastSeekTargetProgress` with their fraction and increment `seekSerial` by
     *   exactly one; the serial is monotone across a tap, a drag-end and a second tap, even
     *   when the second tap repeats the first fraction.
     * TA2 (user-observable): a seek made inside the USB incoherence window is remembered, so
     *   the lyrics can hold at the seek target instead of gliding to line 0.
     * TA3 (semantics): Inscribed Verse campaign section 4.4 (2) -- the verse holds its own
     *   anchor through the coherence-zero window; this record supplies the stamp without a
     *   second anchor mechanism.
     */
    @Test
    fun `tap and drag end each stamp the last seek target and increment the serial`() {
        val s = SeekDisplayState()
        assertEquals(SeekDisplayState.ANCHOR_UNSET, s.lastSeekTargetProgress, 0f)
        assertEquals(0, s.seekSerial)

        s.pinAnchor(0.4f) // tap
        assertEquals(0.4f, s.lastSeekTargetProgress, 0f)
        assertEquals(1, s.seekSerial)

        s.beginDrag(0.1f)
        s.dragTo(0.7f)
        s.pinAnchor(s.dragProgress) // drag-end handler's stamp
        s.endDrag()
        assertEquals(0.7f, s.lastSeekTargetProgress, 0f)
        assertEquals(2, s.seekSerial)

        s.pinAnchor(0.7f) // a tap at the same fraction is still a new seek
        assertEquals(0.7f, s.lastSeekTargetProgress, 0f)
        assertEquals(3, s.seekSerial)
    }

    /**
     * TA1 (what tested): after a tap, a USB coherence-zero frame releases the anchor
     *   (`hasAnchor` false, `seekAnchorProgress` unset) but leaves `lastSeekTargetProgress` and
     *   `seekSerial` as stamped; `beginDrag` clears a pinned anchor and likewise leaves both
     *   facts, and `dragTo` / `endDrag` never touch them.
     * TA2 (user-observable): a seek made inside the USB incoherence window is remembered after
     *   the slider's own 0:00 release, so the lyrics can hold at the seek target instead of
     *   gliding to line 0.
     * TA3 (semantics): Inscribed Verse campaign section 4.4 (2): the zero-release stays the
     *   slider's (G-H byte-identical) while the seek target outlives it for a read-only consumer.
     */
    @Test
    fun `release and drag writers leave the seek facts untouched`() {
        val s = SeekDisplayState()
        s.pinAnchor(0.5f)
        assertTrue(s.hasAnchor)

        s.frame(positionMs = 0L, durationMs = duration, hasCoherenceGateZero = true)
        assertFalse(s.hasAnchor)
        assertEquals(SeekDisplayState.ANCHOR_UNSET, s.seekAnchorProgress, 0f)
        assertEquals(0.5f, s.lastSeekTargetProgress, 0f)
        assertEquals(1, s.seekSerial)

        s.pinAnchor(0.6f)
        s.beginDrag(0.2f)
        assertFalse(s.hasAnchor)
        s.dragTo(0.3f)
        s.endDrag()
        assertEquals(0.6f, s.lastSeekTargetProgress, 0f)
        assertEquals(2, s.seekSerial)
    }

    // -- the real slider's call order (source-structural; the repo's own grep idiom) ---------------

    /**
     * TA1 (what tested): in `NowPlayingScreen.kt`, inside `ElegantSlider`, the calls occur in the
     *   order displayProgress, releaseAnchorIfSettled, displayMs; and inside the drag-end
     *   handler the order is read `dragProgress`, `pinAnchor`, `onSeekMs`, haptic, `endDrag`,
     *   `onScrubStateChanged(false, 0f)`.
     * TA2 (user-observable): the bar and timestamp keep their shipped one-frame sequencing after
     *   a seek, and a drag release still seeks and ticks before the scrub visibly ends.
     * TA3 (semantics): campaign section 5 G-H ("frame order preserved") and the class KDoc's
     *   frame-order contract; the pure-record tests above cannot see the slider's own call order.
     */
    @Test
    fun `elegant slider keeps the shipped call order`() {
        val src = readScreenSource()
        val slider = src.indexOf("private fun ElegantSlider(")
        assertTrue("ElegantSlider not found", slider >= 0)
        val body = src.substring(slider)

        val dp = body.indexOf("seekDisplay.displayProgress(progress)")
        val release = body.indexOf("seekDisplay.releaseAnchorIfSettled(progress, hasCoherenceGateZero)")
        val dms = body.indexOf("seekDisplay.displayMs(positionMs, durationMs)")
        assertTrue("calls must all be present", dp >= 0 && release >= 0 && dms >= 0)
        assertTrue("displayProgress must precede the release clause", dp < release)
        assertTrue("the release clause must precede displayMs", release < dms)

        val dragEnd = body.indexOf("onDragEnd = {")
        assertTrue("onDragEnd not found", dragEnd >= 0)
        val tail = body.substring(dragEnd)
        val order = listOf(
            "val seekFraction = seekDisplay.dragProgress",
            "seekDisplay.pinAnchor(seekFraction)",
            "onSeekMs((seekFraction * durationMs).toLong())",
            "performHapticFeedback",
            "seekDisplay.endDrag()",
            "onScrubStateChanged(false, 0f)",
        ).map { it to tail.indexOf(it) }
        order.forEach { (what, at) -> assertTrue("missing in drag-end: $what", at >= 0) }
        order.zipWithNext().forEach { (a, b) ->
            assertTrue("drag-end order: `${a.first}` must precede `${b.first}`", a.second < b.second)
        }
    }

    private fun readScreenSource(): String {
        val rel = "src/main/java/com/voxmachinaaudio/player/ui/screens/NowPlayingScreen.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("$rel not found")
    }

    // -- hoist equivalence over a scripted session -------------------------------------------------

    /**
     * TA1 (what tested): the same scripted session -- tap, converge, drag with moves, cancel,
     *   drag-end, a Heretical transient zero, a USB coherence zero, a seek-to-start -- is applied
     *   to a verbatim copy of the pre-hoist slider locals and to [SeekDisplayState]; every
     *   frame's displayProgress and displayMs, every direction, and the anchor after every
     *   frame are asserted equal.
     * TA2 (user-observable): the seek bar and timestamp show the same values on the same frames
     *   as before the verse rite touched them -- the bar never flashes a stale position after a
     *   seek, and 0:00 shows only inside the USB incoherence window.
     * TA3 (semantics): Inscribed Verse INV-IV-4a (pixel identity off the verse) and campaign
     *   section 5 G-H ("the slider's behaviour is byte-identical, frame order preserved").
     */
    @Test
    fun `hoisted record matches the pre-hoist slider locals on every frame of a scripted session`() {
        val old = LegacySliderLocals()
        val new = SeekDisplayState()
        var gate = true
        var position = 20_000L

        fun check(label: String) {
            val a = old.frame(position, duration, gate)
            val b = new.frame(position, duration, gate)
            assertEquals("$label displayProgress", a.displayProgress, b.displayProgress, 0f)
            assertEquals("$label displayMs", a.displayMs, b.displayMs)
            assertEquals("$label anchor", old.seekAnchorProgress, new.seekAnchorProgress, 0f)
            assertEquals("$label isDragging", old.isDragging, new.isDragging)
            assertEquals("$label dragProgress", old.dragProgress, new.dragProgress, 0f)
        }

        check("idle")
        // tap at 0.5, engine still stale for two frames, then converges
        old.tap(0.5f); new.pinAnchor(0.5f)
        check("tap"); check("tap stale"); position = 100_400L; check("tap converged"); check("after")
        // drag with moves, then cancel
        old.dragStart(0.2f); new.beginDrag(0.2f); check("drag start")
        for (f in listOf(0.25f, 0.2501f, 0.1f, 0.6f)) {
            assertEquals(old.dragMove(f), new.dragTo(f), 0f)
            check("drag $f")
        }
        old.dragCancel(); new.endDrag(); check("cancel")
        // drag and release at 0.6; engine reports a transient zero on the Heretical road
        old.dragStart(0.55f); new.beginDrag(0.55f)
        assertEquals(old.dragMove(0.6f), new.dragTo(0.6f), 0f)
        old.dragEnd(); new.pinAnchor(new.dragProgress); new.endDrag()
        gate = false; position = 0L
        check("release heretical zero 1"); check("release heretical zero 2")
        position = 120_100L; check("heretical converged")
        // USB: tap inside the coherence window releases on the zero report
        gate = true; position = 0L
        old.tap(0.8f); new.pinAnchor(0.8f)
        check("usb tap zero"); check("usb after zero")
        // seek to start converges on the heretical road
        gate = false; old.tap(0.001f); new.pinAnchor(0.001f); position = 100L
        check("seek to start"); check("seek to start after")
        // zero duration: progress is 0 and the display must not divide
        old.tap(0.5f); new.pinAnchor(0.5f)
        val a = old.frame(0L, 0L, false); val b = new.frame(0L, 0L, false)
        assertEquals(a, b)
    }
}
