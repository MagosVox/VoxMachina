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
import com.voxmachinaaudio.player.data.loudness.IdentityReason
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.persistence.TemperedPreferenceStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Gated Print, I1: with the gate closed and the stored toggle ON at a non-zero level, everything that decides the stage
 * behaves as it does with the toggle OFF. The slider each reader sees is derived through the production predicate and
 * `effectiveNotch`, never written as a bare 0 (a bare 0 would make the comparison vacuous), and a gate-OPEN control proves the same
 * inputs DO resolve, read and demote.
 *
 * Built API: `TemperedPreferenceStore.gateOpen(source, penitent)`; `TemperedPreferenceStore.effectiveNotch(enabled, notch, gateOpen)`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TemperedGateReadersTest {

    private val scheduler = TestScope()
    private val io = StandardTestDispatcher(scheduler.testScheduler)
    private var slider = 0
    private val policy = FidelityPolicy.SOURCE_MATCHING
    private val reads = mutableListOf<Long>()

    private fun feed(enabled: Boolean, notch: Int, source: NormalizationSource, penitent: Boolean = false) =
        TemperedPreferenceStore.effectiveNotch(enabled, notch, TemperedPreferenceStore.gateOpen(source, penitent))

    private fun publisher() = TemperedPublisher(
        scope = scheduler, currentTrackId = { B }, slider = { slider }, policy = { policy }, io = io, coldReadTimeoutMs = 50L,
    ).also { p -> p.rowResolver = { songId -> reads += songId; TemperedRowRead(TemperedPublisherTest.SCANNED) } }

    private fun reasonOf(r: TemperedResolution) = (r as TemperedResolution.Identity).reason

    private fun settle() = scheduler.testScheduler.advanceUntilIdle()

    private data class Readings(val held: Boolean?, val needsRead: Boolean, val prewarm: Boolean, val resolved: String)

    private fun readingsAt(sliderValue: Int, rowInHand: Boolean): Readings {
        slider = sliderValue
        reads.clear()
        val p = publisher()
        if (rowInHand) { p.readForLaunch(B) {}; settle(); reads.clear() }
        return Readings(
            held = p.resolvableHeld(B, policy),
            needsRead = p.launchNeedsRead(B, policy),
            prewarm = p.resolvableForPrewarm(B),
            resolved = TemperedResolution.resolve(TemperedPublisherTest.SCANNED, sliderValue, policy, TemperedPublisher.TIERS, null).let { r -> (r as? TemperedResolution.Identity)?.reason?.name ?: "TEMPERED" },
        )
    }

    /**
     * TA1 (what tested): slider derived for (toggle ON, notch 7) under every gate-closing input (REPLAYGAIN, NONE, LOUDNESS on Penitent)
     *   is compared, reading by reading, with the slider derived for toggle OFF (gate open): with a row in hand `resolvableHeld` is false,
     *   and with none in hand `launchNeedsRead` is false, `resolvableForPrewarm` is false and the resolver is never asked; the resolver
     *   gives Identity(SLIDER_AT_ZERO). The control (LOUDNESS, off Penitent, ON, 7) resolves true, needs a read, prewarms true, and the
     *   resolver gives a Tempered stage.
     * TA2 (user-observable): a native-DSD track is not converted to PCM, no row is read at its launch and no successor is staged for a
     *   BassPrint that is withheld; the track plays exactly as with BassPrint off.
     * TA3 (semantics): campaign lock L1 ("no track is lifted, no level is taken, and native DSD is not demoted for it"); I1.
     */
    @Test
    fun `a closed gate reads as the toggle off in every stage-deciding reader`() {
        val off = feed(enabled = false, notch = 7, source = NormalizationSource.LOUDNESS)
        assertEquals(0, off)
        val offHeld = readingsAt(off, rowInHand = true)
        val offCold = readingsAt(off, rowInHand = false)
        assertEquals(false, offHeld.held)
        assertFalse(offCold.needsRead)
        assertFalse(offCold.prewarm)

        val closing = listOf(
            NormalizationSource.REPLAYGAIN to false, NormalizationSource.NONE to false, NormalizationSource.LOUDNESS to true,
            NormalizationSource.REPLAYGAIN to true, NormalizationSource.NONE to true,
        )
        for ((source, penitent) in closing) {
            val gated = feed(enabled = true, notch = 7, source = source, penitent = penitent)
            assertEquals("$source penitent=$penitent", off, gated)
            assertEquals("$source $penitent held", offHeld, readingsAt(gated, rowInHand = true))
            val cold = readingsAt(gated, rowInHand = false)
            assertEquals("$source $penitent cold", offCold, cold)
            assertTrue("no row was read for a withheld BassPrint: $reads", reads.isEmpty())
            assertEquals(IdentityReason.SLIDER_AT_ZERO.name, cold.resolved)
        }

        val open = feed(enabled = true, notch = 7, source = NormalizationSource.LOUDNESS)
        assertEquals(7, open)
        assertEquals("control: the open gate demotes", true, readingsAt(open, rowInHand = true).held)
        val coldOpen = readingsAt(open, rowInHand = false)
        assertTrue("control: a read is needed", coldOpen.needsRead)
        assertTrue("control: a successor prewarm resolves", coldOpen.prewarm)
        assertEquals("control: the resolver lifts", "TEMPERED", coldOpen.resolved)
    }

    /**
     * TA1 (what tested): at the gated slider the publisher's cold start, reset and join publish Identity(SLIDER_AT_ZERO) for a measured
     *   row, and at the open slider the same row publishes a Tempered stage (the control).
     * TA2 (user-observable): no track is lifted and no level is taken while BassPrint is withheld; the Pipeline Card shows no stage.
     * TA3 (semantics): I1 ("no stage, no `H_t`, no credit"); lock L1.
     */
    @Test
    fun `a closed gate publishes no stage at the cold start, the reset and the join`() {
        slider = feed(enabled = true, notch = 7, source = NormalizationSource.REPLAYGAIN)
        val gated = publisher()
        gated.readForLaunch(B) {}; settle()
        assertEquals(IdentityReason.SLIDER_AT_ZERO, reasonOf(gated.coldStart(B)))
        assertEquals(IdentityReason.SLIDER_AT_ZERO, reasonOf(gated.atReset()))
        assertEquals(IdentityReason.SLIDER_AT_ZERO, reasonOf(gated.publishAtJoin(B)))
        slider = feed(enabled = true, notch = 7, source = NormalizationSource.LOUDNESS)
        val open = publisher()
        open.readForLaunch(B) {}; settle()
        assertTrue(open.coldStart(B) is TemperedResolution.Tempered)
    }

    private companion object {
        const val B = 2L
    }
}
