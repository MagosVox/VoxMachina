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

package com.voxmachinaaudio.player.engine.tempered

import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Basshead's Benediction G5, build list items 3 and 6: what [TemperedPublisher] adds for the surface: the notch STAMPED
 * beside `displayed` (the "applying" readout's comparand), and a notch-parameterised `resolvableHeld` (the heard-track
 * line's DSD-demotion clause at the REMEMBERED notch, toggle off too).
 *
 * Built API: `TemperedPublisher.display?.notch` (TemperedDisplay) (the notch `displayed` was resolved at) and
 * `TemperedPublisher.resolvableHeld(songId, policy, notch)`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TemperedPublisherBenedictionTest {

    private val scheduler = TestScope()
    private val io = StandardTestDispatcher(scheduler.testScheduler)
    private var slider = 5
    private var policy = FidelityPolicy.SOURCE_MATCHING
    private var current: Long? = A

    private fun publisher() = TemperedPublisher(
        scope = scheduler,
        currentTrackId = { current },
        slider = { slider },
        policy = { policy },
        io = io,
        coldReadTimeoutMs = 50L,
    ).also { p -> p.rowResolver = { songId -> if (songId == B) TemperedRowRead(TemperedPublisherTest.SCANNED) else null } }

    private fun settle() = scheduler.testScheduler.advanceUntilIdle()

    /**
     * TA1 (what tested): slider 5; the join publishes B; the slider moves to 8 BEFORE the boundary is reached; at the
     *   boundary `displayed` is the notch-5 resolution and `displayedNotch` is 5 (the notch it was resolved at, not the
     *   live 8). Before any boundary `displayedNotch` is null.
     * TA2 (user-observable): "Applying" compares the dial against what the heard stage was built at; a dial that moved
     *   while the stage was staged reads as behind, until a reset site brings the stage to it.
     * TA3 (semantics): "Have `TemperedPublisher` stamp the notch beside `displayed`"; the stale-rail compare (live notch
     *   against the notch `displayed` was resolved at).
     */
    @Test
    fun `the stamp is the notch the displayed resolution was resolved at`() {
        val p = publisher()
        assertNull(p.display?.notch)
        p.prefetchForSwap(B) { true }
        settle()
        current = B
        val joined = p.publishAtJoin(B)
        slider = 8
        p.onBoundaryReached(joined)
        assertEquals(joined, p.displayed)
        assertEquals(5, p.display?.notch)
    }

    /**
     * TA1 (what tested): a reset after the dial moved restamps: B displayed at 5, slider to 8, `atReset()` published and
     *   shown (`onBoundaryReached`): `displayedNotch` is 8. Identity (slider 0) stamps 0.
     * TA2 (user-observable): Once the rebuild lands the readout goes dark by itself, with no timer.
     * TA3 (semantics): the stamp follows `displayed` at every site that shows (join, T14, reset); derived, never
     *   latched.
     */
    @Test
    fun `a reset restamps the notch and identity stamps zero`() {
        val p = publisher()
        p.prefetchForSwap(B) { true }
        settle()
        current = B
        p.onBoundaryReached(p.publishAtJoin(B))
        slider = 8
        p.atReset()
        assertEquals(8, p.display?.notch)
        slider = 0
        p.atReset()
        assertEquals(0, p.display?.notch)
    }

    /**
     * TA1 (what tested): with the LIVE slider at 0 (toggle off), a row in hand for B resolves `resolvableHeld(B,
     *   SOURCE_MATCHING, notch = 7)` true (the remembered notch would run a stage, so a native-DSD launch would demote);
     *   notch 0 answers false; BIT_PERFECT answers false at any notch; songId 0 answers false; a track with no row in
     *   hand answers null. The two-argument form still reads the live slider (false at 0).
     * TA2 (user-observable): The line can say "a native-DSD track would play as PCM at this setting" with the toggle off,
     *   and the answer moves with the notch and the track.
     * TA3 (semantics): "A notch-parameterised `resolvableHeld` reads it at the remembered notch, so the clause shows
     *   with the toggle off too"; the two-argument form's launch semantics (G2b) are unchanged.
     */
    @Test
    fun `resolvableHeld reads at a given notch with the toggle off`() {
        slider = 0
        val p = publisher()
        p.prefetchForSwap(B) { true }
        settle()
        assertEquals(true, p.resolvableHeld(B, FidelityPolicy.SOURCE_MATCHING, 7))
        assertEquals(true, p.resolvableHeld(B, FidelityPolicy.SOURCE_MATCHING, 10))
        assertEquals(false, p.resolvableHeld(B, FidelityPolicy.SOURCE_MATCHING, 0))
        assertEquals(false, p.resolvableHeld(B, FidelityPolicy.BIT_PERFECT, 7))
        assertEquals(false, p.resolvableHeld(0L, FidelityPolicy.SOURCE_MATCHING, 7))
        assertNull(p.resolvableHeld(C, FidelityPolicy.SOURCE_MATCHING, 7))
        assertEquals(false, p.resolvableHeld(B, FidelityPolicy.SOURCE_MATCHING))
        assertTrue(slider == 0)
        assertFalse(p.resolvableHeld(B, FidelityPolicy.SOURCE_MATCHING) == true)
    }

    /**
     * TA1 (what tested): the notch-parameterised answer agrees with the pure resolver at that notch: for notches
     *   1 ... 10, `resolvableHeld(B, policy, n)` equals `TemperedResolution.resolve(SCANNED, n, policy, TIERS,
     *   sessionRateHz = null) is Tempered`.
     * TA2 (user-observable): The clause's truth moves with the notch exactly as the stage's does (a low notch that
     *   leaves the track untouched shows no demotion clause).
     * TA3 (semantics): "its truth moves with the notch and the heard track"; the resolver is the single source of
     *   truth.
     */
    @Test
    fun `the notch-parameterised answer equals the resolver at every notch`() {
        slider = 0
        val p = publisher()
        p.prefetchForSwap(B) { true }
        settle()
        for (n in 1..10) {
            val expected = TemperedResolution.resolve(TemperedPublisherTest.SCANNED, n, policy, TemperedPublisher.TIERS, sessionRateHz = null) is TemperedResolution.Tempered
            assertEquals("notch $n", expected, p.resolvableHeld(B, policy, n))
        }
    }

    /**
     * TA1 (what tested): the display carries the song it was resolved for, at every site that shows: the join
     *   (`publishAtJoin(B)` then `onBoundaryReached`) stamps songId B even if the pointer has moved on (`current` changed
     *   to C before the boundary); a reset (`atReset()`) stamps the published song (B); a cold start of B stamps B; a cold
     *   start of songId 0 stamps 0. Before any display there is none.
     * TA2 (user-observable): The heard-track line reads the row of the track actually heard, never the next one's, in the
     *   drain window where the two differ.
     * TA3 (semantics): "TemperedPublisher stamps songId at the join, section TR6(b) and reset/cold"; the stale-row line's
     *   `heardSongId` comes from the display.
     */
    @Test
    fun `the display is stamped with its own song at the join, the boundary, a reset and a cold start`() {
        val p = publisher()
        assertNull(p.display)
        p.prefetchForSwap(B) { true }
        settle()
        current = B
        val joined = p.publishAtJoin(B)
        current = C // the pointer moves on before the boundary is reached
        p.onBoundaryReached(joined)
        assertEquals(B, p.display?.songId)
        p.atReset()
        assertEquals(B, p.display?.songId)

        val cold = publisher()
        current = B
        cold.coldStart(B)
        assertEquals(B, cold.display?.songId)
        val zero = publisher()
        zero.coldStart(0L)
        assertEquals(0L, zero.display?.songId)
    }

    private companion object {
        const val A = 1L
        const val B = 2L
        const val C = 3L
    }
}
