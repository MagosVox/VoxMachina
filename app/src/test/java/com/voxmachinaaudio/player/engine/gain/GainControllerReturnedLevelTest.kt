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

package com.voxmachinaaudio.player.engine.gain

import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.pow

/**
 * Rite of the Returned Level, L1 / L2 / I2 / I6, through the PRODUCTION [GainController] (its real push, bracket and
 * derivation; nothing mirrored).
 *
 * TA1:
 * - I6: a level seeded under HARDWARE, uncapped by any file ceiling, is pushed capped the moment the sink flips to DIGITAL, and
 *   a source flip likewise; no uncapped factor is ever pushed on the way;
 * - the credit is taken inside the controller's lock, only for a creditable level, never negative;
 * - [GainController.setLoudnessCredit] re-credits the held track LIVE and refuses another track, a non-creditable level and an
 *   unchanged credit; inside a pending window it routes UPDATE_PENDING and leaves the display alone;
 * - a gapless commit stages the CREDITED factor once (STAGE_AT_BOUNDARY), and the display takes it at the boundary.
 * TA2: a sink toggle never lets a quiet track clip, a seek re-credit lands before the post-reset bytes, and the level the
 *   listener is told is the level of the track they hear.
 * TA3: L1, L2, L5; invariants I2, I6.
 */
class GainControllerReturnedLevelTest {

    private data class Push(val linear: Float, val write: NormalizationWrite, val ceiling: Float = NO_CEILING_DB)

    private val pushes = java.util.Collections.synchronizedList(mutableListOf<Push>())
    private val pending = AtomicInteger(0)

    private fun controller() = GainController(
        dvcEnabled = { true },
        onGainChanged = { _, _ -> },
        onNormalizationChanged = { l, w -> pushes.add(Push(l.factor, w, l.ceiling)) },
        pendingBoundaries = { pending.get() },
    )

    private fun lin(db: Double): Float = 10.0.pow(db / 20.0).toFloat()

    // want +8 dB with the file's peak ceiling at +3 dB: a loud boost the cap must hold
    private fun quietTrack(creditable: Boolean = false, songId: Long = 7L, want: Float = 8f, ceiling: Float = 3f) =
        LoudnessLevel(songId, want, 0f, ceiling, true, creditable)

    // ---- I6 ----

    @Test
    fun `I6 seed under HARDWARE uncapped, flip the sink to DIGITAL - the pushed factor is the capped one`() {
        val gc = controller()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setRgSink(RgSink.HARDWARE)
        gc.setLoudnessLevel(quietTrack())
        assertEquals("HARDWARE rides no PCM factor", 1.0f, pushes.last().linear, 0f)
        assertEquals("the controller holds the UNCAPPED want for the hardware arm", 8f, gc.loudnessDb, 0f)
        pushes.clear()

        gc.setRgSink(RgSink.DIGITAL)

        assertEquals("exactly the derived write", 1, pushes.size)
        assertEquals("the pair carries the UNBOUNDED want (+8 dB)", lin(8.0), pushes.last().linear, 0f)
        assertEquals("and the file's ceiling (+3 dB) travels with it", lin(3.0), pushes.last().ceiling, 0f)
        assertEquals("the APPLIED scalar (lever 1) is the capped one", lin(3.0), gc.effectiveNormalization(), 0f)
        assertTrue("never a DIGITAL factor above its ceiling without the ceiling riding it", pushes.all { it.ceiling <= lin(3.0) })
    }

    @Test
    fun `I6 a source flip to LOUDNESS under DIGITAL pushes the capped factor, never the uncapped one`() {
        val gc = controller()
        gc.setRgSink(RgSink.DIGITAL)
        gc.setReplayGain(lin(-2.0))                      // REPLAYGAIN selected: the loudness level is held but unread
        gc.setLoudnessLevel(quietTrack())
        assertEquals(lin(-2.0), pushes.last().linear, 0f)
        pushes.clear()

        gc.setNormalizationSource(NormalizationSource.LOUDNESS)

        assertEquals(lin(8.0), pushes.last().linear, 0f)
        assertEquals("never the uncapped factor without its ceiling", lin(3.0), pushes.last().ceiling, 0f)
        assertTrue(pushes.none { it.linear > lin(3.0) + 1e-6f && it.ceiling > lin(3.0) })
    }

    @Test
    fun `I6 the flip back away from DIGITAL pushes unity and the source flip to NONE pushes unity`() {
        val gc = controller()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setLoudnessLevel(quietTrack())
        assertEquals(lin(8.0), pushes.last().linear, 0f)
        assertEquals(lin(3.0), pushes.last().ceiling, 0f)
        gc.setRgSink(RgSink.HARDWARE)
        assertEquals(NormalizationPair.UNITY, NormalizationPair(pushes.last().linear, pushes.last().ceiling))
        gc.setRgSink(RgSink.DIGITAL)
        gc.setNormalizationSource(NormalizationSource.NONE)
        assertEquals(NormalizationPair.UNITY, NormalizationPair(pushes.last().linear, pushes.last().ceiling))
    }

    @Test
    fun `I3 a cut stays unbounded through a sink flip`() {
        val gc = controller()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setRgSink(RgSink.HARDWARE)
        gc.setLoudnessLevel(LoudnessLevel(1L, -14f, 0f, 0f, false, false))
        gc.setRgSink(RgSink.DIGITAL)
        assertEquals(lin(-14.0), pushes.last().linear, 0f)
    }

    // ---- the credit ----

    @Test
    fun `a creditable level takes its credit inside the lock, added to the want and capped on DIGITAL`() {
        val gc = controller()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        var evaluations = 0
        gc.setLoudnessLevel(quietTrack(creditable = true, want = -2f, ceiling = 3f)) { evaluations++; 4f }
        assertEquals(1, evaluations)
        assertEquals("sink-neutral: want + credit, uncapped", 2f, gc.loudnessDb, 1e-6f)
        assertEquals(lin(2.0), gc.effectiveNormalization(), 1e-6f)
        // a bigger credit than the ceiling allows is held at the ceiling on DIGITAL, and stays whole for the HARDWARE arm
        gc.setLoudnessLevel(quietTrack(creditable = true, want = 1f, ceiling = 3f)) { 6f }
        assertEquals(lin(3.0), gc.effectiveNormalization(), 0f)
        assertEquals(7f, gc.loudnessDb, 1e-6f)
        assertEquals(7f, gc.liveAppliedNormalization(RgSink.HARDWARE, null).appliedDb, 1e-6f)
    }

    @Test
    fun `a non-creditable level never evaluates the credit supplier and carries credit 0`() {
        val gc = controller()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        var evaluations = 0
        gc.setLoudnessLevel(quietTrack(creditable = false, want = -5f)) { evaluations++; 9f }
        assertEquals("a SafeDuck / tag-bootstrap / REPLAYGAIN selection takes no credit", 0, evaluations)
        assertEquals(-5f, gc.loudnessDb, 0f)
    }

    @Test
    fun `a negative credit is no credit`() {
        val gc = controller()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setLoudnessLevel(quietTrack(creditable = true, want = -5f)) { -3f }
        assertEquals(-5f, gc.loudnessDb, 0f)
    }

    // ---- the seek / reset re-credit ----

    @Test
    fun `setLoudnessCredit re-credits the held track LIVE and returns true`() {
        val gc = controller()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setLoudnessLevel(quietTrack(creditable = true, want = -6f, ceiling = 3f)) { 0f }
        pushes.clear()

        assertTrue(gc.setLoudnessCredit(songId = 7L, creditDb = 5f))

        assertEquals(listOf(Push(lin(-1.0), NormalizationWrite.LIVE)), pushes)
        assertEquals(-1f, gc.loudnessDb, 1e-6f)
    }

    @Test
    fun `setLoudnessCredit is a no-op for another track, a non-creditable level and an unchanged credit`() {
        val gc = controller()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setLoudnessLevel(quietTrack(creditable = true, want = -6f)) { 2f }
        pushes.clear()
        assertFalse("another track's reset never credits this one", gc.setLoudnessCredit(songId = 8L, creditDb = 5f))
        assertFalse("an unchanged credit writes nothing", gc.setLoudnessCredit(songId = 7L, creditDb = 2f))
        assertTrue(pushes.isEmpty())
        assertEquals(-4f, gc.loudnessDb, 1e-6f)

        gc.setLoudnessLevel(quietTrack(creditable = false, want = -6f, songId = 9L))
        pushes.clear()
        assertFalse(gc.setLoudnessCredit(songId = 9L, creditDb = 5f))
        assertTrue(pushes.isEmpty())
        assertEquals(-6f, gc.loudnessDb, 0f)
    }

    @Test
    fun `setLoudnessCredit clamps a negative credit to zero (a reset to identity removes the credit)`() {
        val gc = controller()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setLoudnessLevel(quietTrack(creditable = true, want = -6f)) { 3f }
        assertTrue(gc.setLoudnessCredit(7L, -1f))
        assertEquals(-6f, gc.loudnessDb, 0f)
    }

    @Test
    fun `inside a pending window the re-credit is UPDATE_PENDING and the display keeps the outgoing level`() {
        val gc = controller()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setLoudnessLevel(quietTrack(creditable = true, want = -6f)) { 0f }
        val shownBefore = gc.displayedLoudnessApplied(null).appliedDb
        pending.set(1)                                   // a gapless commit is pending
        pushes.clear()

        assertTrue(gc.setLoudnessCredit(7L, 4f))

        assertEquals(NormalizationWrite.UPDATE_PENDING, pushes.single().write)
        assertEquals(shownBefore, gc.displayedLoudnessApplied(null).appliedDb, 0f)
    }

    // ---- the gapless commit ----

    @Test
    fun `a gapless commit stages the credited factor once and the display takes it at the boundary (I2)`() {
        val gc = controller()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setLoudnessLevel(quietTrack(creditable = true, songId = 1L, want = -3f, ceiling = 3f)) { 0f }   // A, no credit
        pushes.clear()

        val captured = gc.stageBoundaryAround {
            gc.setLoudnessLevel(quietTrack(creditable = true, songId = 2L, want = -3f, ceiling = 3f)) { 4f }  // B: +4 dB credit
        }
        pending.incrementAndGet()
        gc.boundaryPushed()

        assertEquals("one staged entry, carrying B's CREDITED factor and its ceiling", listOf(Push(lin(1.0), NormalizationWrite.STAGE_AT_BOUNDARY, lin(3.0))), pushes)
        assertEquals("the captured display state is the OUTGOING track's", -3f, gc.displayedLoudnessApplied(null).appliedDb, 0f)
        assertEquals("the captured value is the incoming level: want, credit, song", 2L, captured.loudness.songId)
        assertEquals(4f, captured.loudness.creditDb, 0f)

        pending.decrementAndGet()
        gc.onBoundaryReached(captured)
        assertEquals("at the boundary the display is the credited level", 1f, gc.displayedLoudnessApplied(null).appliedDb, 1e-6f)
        assertEquals(4f, gc.displayedLoudnessApplied(null).returnedDb, 1e-6f)
    }

    @Test
    fun `a stale credit for track B is never written onto track C after A to B to C (I2)`() {
        val gc = controller()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setLoudnessLevel(quietTrack(creditable = true, songId = 2L, want = -3f)) { 5f }       // B with its credit
        gc.setLoudnessLevel(quietTrack(creditable = true, songId = 3L, want = -3f)) { 0f }       // C, no credit
        // B's reset-site re-credit (an async/late one) names B; the controller holds C: refused
        assertFalse(gc.setLoudnessCredit(songId = 2L, creditDb = 5f))
        assertEquals("C is never credited with B's level", -3f, gc.loudnessDb, 0f)
    }

    // ---- the displayed (applied) level, per sink ----

    @Test
    fun `displayedLoudnessApplied reads the displayed state through the one law, per sink, and nothing for another source`() {
        val gc = controller()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setHvcVolumeDb(-5f)
        gc.setLoudnessLevel(quietTrack(creditable = true, want = 4f, ceiling = 6f)) { 3f }          // total 7
        val digital = gc.displayedLoudnessApplied(null)
        assertEquals(6f, digital.appliedDb, 0f)
        assertEquals(NormalizationLimit.PEAK_CEILING, digital.limit)
        assertEquals(2f, digital.returnedDb, 1e-6f)

        gc.setRgSink(RgSink.HARDWARE)
        val hw = gc.displayedLoudnessApplied(HvcVolumeRange(-60f, 0f, 0.5f))          // setpoint -5: headroom 5
        assertEquals(5f, hw.appliedDb, 0f)
        assertEquals(NormalizationLimit.HARDWARE_BOUND, hw.limit)
        assertEquals(1f, hw.returnedDb, 1e-6f)

        gc.setNormalizationSource(NormalizationSource.REPLAYGAIN)
        assertEquals(0f, gc.displayedLoudnessApplied(null).appliedDb, 0f)
    }

    // ---- C1: the DIGITAL sink rides the structural DVC gate; the displayed applied level states what reaches the listener ----

    @Test
    fun `C1 DIGITAL with DVC off displays applied 0, returned 0 and limit NONE, and HARDWARE does not ride the gate`() {
        var dvc = false
        val gc = GainController(dvcEnabled = { dvc }, onGainChanged = { _, _ -> }, onNormalizationChanged = { _, _ -> })
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setHvcVolumeDb(-40f)
        gc.setLoudnessLevel(quietTrack(creditable = true, want = 2f, ceiling = 3f)) { 4f }        // total 6, held at +3 on DIGITAL
        val off = gc.displayedLoudnessApplied(null)
        assertEquals(AppliedNormalization(0f, 0f, NormalizationLimit.NONE), off)

        dvc = true
        val on = gc.displayedLoudnessApplied(null)
        assertEquals(3f, on.appliedDb, 0f)
        assertEquals(NormalizationLimit.PEAK_CEILING, on.limit)

        dvc = false
        gc.setRgSink(RgSink.HARDWARE)
        val hw = gc.displayedLoudnessApplied(HvcVolumeRange(-60f, 0f, 0.5f))
        assertEquals("HARDWARE carries the credited want whatever the DVC gate says", 6f, hw.appliedDb, 1e-6f)
        assertEquals(4f, hw.returnedDb, 1e-6f)
    }
}
