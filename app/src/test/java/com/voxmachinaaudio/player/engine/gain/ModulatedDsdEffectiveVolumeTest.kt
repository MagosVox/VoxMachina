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

import com.voxmachinaaudio.player.audio.hvc.HvcRockerRouter
import com.voxmachinaaudio.player.audio.hvc.HvcRockerRouter.HvcSink
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.isHeretical
import com.voxmachinaaudio.player.common.refusesProcessorChain
import com.voxmachinaaudio.player.common.refusesSoftwareVolume
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit G0 - the posture predicate and the ONE effective derivation of the
 * software volume ([GainController.digitalVolumeEffective]), with its rocker and UI projections.
 *
 * Pure JVM: [GainController] is constructed with no-op lambdas and a mutable policy cell standing
 * in for the policy of the session the derivation is evaluated for (F-M: the engine evaluates it
 * for the current session's policy, so a policy change takes effect at the next track).
 */
class ModulatedDsdEffectiveVolumeTest {

    private var sessionPolicy: FidelityPolicy = FidelityPolicy.WIDE
    private var structuralDvc: Boolean = false

    private fun controller(): GainController = GainController(
        dvcEnabled = { structuralDvc },
        onGainChanged = { _, _ -> },
    )

    /**
     * TA1 (what tested): [refusesSoftwareVolume] is true for MODULATED_DSD alone and false for the
     *   other five values; [refusesProcessorChain] is true for BIT_PERFECT and MODULATED_DSD only;
     *   MODULATED_DSD.isHeretical() is false.
     *
     * TA2 (user-observable): only the creed holds the software volume and the live processors
     *   off; Wide and Source Matching keep every control; Bit-Perfect keeps its own lockout; the
     *   creed is still a USB-engine policy, never the Android route.
     *
     * TA3 (semantics): campaign invariant I9 (sacred three unmoved), ruling F-H (the posture is
     *   read through the two sibling predicates, never a hand-written disjunction), `charter.I.2`.
     */
    @Test
    fun `posture predicates - creed alone refuses software volume, the chain is refused by BP and the creed`() {
        for (p in FidelityPolicy.values()) {
            assertEquals("refusesSoftwareVolume($p)", p == FidelityPolicy.MODULATED_DSD, p.refusesSoftwareVolume())
            assertEquals(
                "refusesProcessorChain($p)",
                p == FidelityPolicy.BIT_PERFECT || p == FidelityPolicy.MODULATED_DSD,
                p.refusesProcessorChain(),
            )
        }
        assertFalse(FidelityPolicy.MODULATED_DSD.isHeretical())
    }

    /**
     * TA1 (what tested): with the STORED flag on, [GainController.digitalVolumeEffective] is true
     *   under every policy except MODULATED_DSD (false there); with the stored flag off it is false
     *   under every policy.
     *
     * TA2 (user-observable): a listener who keeps the software volume on hears it exactly as
     *   before under every ordinary policy; a track played under the creed has the volume held off.
     *
     * TA3 (semantics): ruling F-H (the one effective derivation); invariant I9 (BIT_PERFECT keeps
     *   its permission for DVC: it is not a refusing posture).
     */
    @Test
    fun `effective volume - stored on is effective except under the creed, stored off never effective`() {
        val gc = controller()
        gc.setDigitalVolumeEnabled(true)
        for (p in FidelityPolicy.values()) {
            sessionPolicy = p
            assertEquals("stored on, policy=$p", p != FidelityPolicy.MODULATED_DSD, gc.digitalVolumeEffective(sessionPolicy))
        }
        gc.setDigitalVolumeEnabled(false)
        for (p in FidelityPolicy.values()) {
            sessionPolicy = p
            assertFalse("stored off, policy=$p", gc.digitalVolumeEffective(sessionPolicy))
        }
    }

    /**
     * TA1 (what tested): the I3 sequence at the controller / router level - stored DVC on, slider
     *   at -12 dB, balance set; the SESSION's policy moves WIDE -> MODULATED_DSD -> SOURCE_MATCHING (one track each).
     *   Throughout, the stored flag, slider and balance are identical; the effective flag goes
     *   true -> false -> true; the rocker router chooses DIGITAL -> HARDWARE -> DIGITAL on an
     *   HVC-present DAC; and the PCM scalar resolves to unity while the structural flag is false.
     *
     * TA2 (user-observable): a track that plays under the creed has its rockers on the DAC's own
     *   hardware volume and leaves the software volume setting, slider and balance exactly as the
     *   listener left them; the next track after leaving the creed returns them without re-entry.
     *   (A policy change takes effect at the next track: the sequence models the sessions' policies.)
     *
     * TA3 (semantics): campaign invariant I3 (stored preserved, effective derived), the
     *   `DsdTransportOverride` collapse precedent, `charter.I.2`.
     */
    @Test
    fun `I3 sequence - stored preferences untouched, effective and rocker sink follow the posture`() {
        val gc = controller()
        gc.setDigitalVolumeEnabled(true)
        gc.setDigitalVolumeDb(-12f)
        gc.setChannelBalanceDb(-3f, 0f)
        val storedBefore = Triple(gc.digitalVolumeEnabledLive, gc.digitalVolumeDb, gc.channelBalanceLeftDb)

        sessionPolicy = FidelityPolicy.WIDE
        assertTrue(gc.digitalVolumeEffective(sessionPolicy))
        assertEquals(HvcSink.DIGITAL, HvcRockerRouter.chooseSink(hvcPresent = true, dvcEnabled = gc.digitalVolumeEffective(sessionPolicy)))

        sessionPolicy = FidelityPolicy.MODULATED_DSD
        assertFalse(gc.digitalVolumeEffective(sessionPolicy))
        assertEquals(HvcSink.HARDWARE, HvcRockerRouter.chooseSink(hvcPresent = true, dvcEnabled = gc.digitalVolumeEffective(sessionPolicy)))
        assertEquals(
            "stored preferences untouched while inside the creed",
            storedBefore,
            Triple(gc.digitalVolumeEnabledLive, gc.digitalVolumeDb, gc.channelBalanceLeftDb),
        )
        // The creed's session is built with the structural flag false: the scalar is unity.
        structuralDvc = false
        assertEquals(1.0f to 1.0f, gc.computeLinearGain())

        sessionPolicy = FidelityPolicy.SOURCE_MATCHING
        assertTrue(gc.digitalVolumeEffective(sessionPolicy))
        assertEquals(HvcSink.DIGITAL, HvcRockerRouter.chooseSink(hvcPresent = true, dvcEnabled = gc.digitalVolumeEffective(sessionPolicy)))
        assertEquals(
            "stored preferences untouched after leaving the creed",
            storedBefore,
            Triple(gc.digitalVolumeEnabledLive, gc.digitalVolumeDb, gc.channelBalanceLeftDb),
        )
    }

    /**
     * TA1 (what tested): the DIGITAL ReplayGain avenue falls to unity with the structural flag
     *   false (the creed's session), and the sink selection is not rewritten by the posture.
     *
     * TA2 (user-observable): a listener's normalization setting is not applied in software under
     *   the creed and their stored choice is not changed (the chosen sink is not silently rewritten).
     *
     * TA3 (semantics): ruling F-H (derives ONLY the DVC flag) and the Ceded Gain I-NO-DOUBLE-RG
     *   law (`computeLinearGain` gating).
     */
    @Test
    fun `digital replay gain is unity with the structural flag false and the sink is not rewritten`() {
        val gc = controller()
        gc.setDigitalVolumeEnabled(true)
        gc.setRgSink(RgSink.DIGITAL)
        gc.setReplayGain(0.5f)
        sessionPolicy = FidelityPolicy.MODULATED_DSD
        structuralDvc = false
        assertEquals(1.0f to 1.0f, gc.computeLinearGain())
        assertEquals(RgSink.DIGITAL, gc.rgSink.value)
    }
}
