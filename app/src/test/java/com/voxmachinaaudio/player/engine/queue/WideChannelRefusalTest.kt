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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.policy.AdmissionReason
import com.voxmachinaaudio.player.engine.policy.SourceAdmissionPolicy
import com.voxmachinaaudio.player.engine.policy.SourceAdmissionResult
import com.voxmachinaaudio.player.engine.regime.TrackRejectionReason
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.engine.workflow.ProbeOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe

/**
 * Chosen Measure Campaign I, G1 fold 2 (Scrutator P1): the typed Wide refusal at the PCM probe doors. The cold probe and
 * the prewarm door run source admission against the stereo pair first and reject a 4/5/7/8-channel source as a bare
 * "Rejected"; under Wide the listener must instead see the classifier's typed WIDE_NO_STEREO_MIXDOWN. Driven through the
 * REAL admission (`SourceAdmissionPolicy.evaluate`), the real pure decision (`wideChannelRefusalReason`) and the real
 * door exception builder (`rejectedProbeException`, reflected on an Unsafe-allocated bridge). Attestation:
 * `Doctrine/test_attestation_charter.md`.
 *
 * Not provable on the JVM (declared): the Android orchestrator probe that produces the `ProbeOutcome.Rejected` and its
 * `sourceChannelCount` from a real file, and the cold-start coroutine that turns the typed reason into the skip toast; the
 * rejection is built here from the real admission verdict, which is what the orchestrator wraps.
 */
class WideChannelRefusalTest {

    private fun admissionReasons(channels: Int): List<AdmissionReason> {
        val result = SourceAdmissionPolicy.evaluate(SourceFormat(48_000, channels, 24), 48_000, 2)
        return (result as SourceAdmissionResult.Rejected).reasons
    }

    /**
     * TA1 (what tested): For 4, 5, 7 and 8 channels the real stereo-pair admission rejects with UNSUPPORTED_CHANNEL_LAYOUT;
     *   `wideChannelRefusalReason` then returns WIDE_NO_STEREO_MIXDOWN under WIDE and null under every other policy.
     *   Controls under WIDE: 1, 2, 3 and 6 channels, an empty reason list, and an unknown (null) channel count all return null.
     * TA2 (user-observable): A Wide listener whose queue holds a 4- or 8-channel file is told the layout has no stereo mixdown
     *   under Wide, not a bare "Rejected"; other policies hear exactly what they heard before.
     * TA3 (semantics): Chosen Measure G-1 (typed refusal, never a silent degradation; charter fidelity truth) and CI-8 (other
     *   policies unchanged).
     */
    @Test
    fun `wide names the layout refusal for 4 5 7 and 8 channels and no other policy does`() {
        for (ch in listOf(4, 5, 7, 8)) {
            val reasons = admissionReasons(ch)
            assertTrue("$ch: admission rejects the layout", AdmissionReason.UNSUPPORTED_CHANNEL_LAYOUT in reasons)
            assertEquals("$ch wide", TrackRejectionReason.WIDE_NO_STEREO_MIXDOWN, wideChannelRefusalReason(FidelityPolicy.WIDE, reasons, ch))
            for (other in FidelityPolicy.values().filter { it != FidelityPolicy.WIDE }) {
                assertNull("$ch $other", wideChannelRefusalReason(other, reasons, ch))
            }
        }
        val layoutReasons = admissionReasons(4)
        for (ch in listOf(1, 2, 3, 6)) assertNull("$ch wide control", wideChannelRefusalReason(FidelityPolicy.WIDE, layoutReasons, ch))
        assertNull(wideChannelRefusalReason(FidelityPolicy.WIDE, emptyList(), 4))
        assertNull(wideChannelRefusalReason(FidelityPolicy.WIDE, layoutReasons, null))
    }

    private fun bridgeUnder(policy: FidelityPolicy): QueueEventBridge {
        val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe
        val b = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        QueueEventBridge::class.java.getDeclaredField("getActiveFidelityPolicy").also { it.isAccessible = true }
            .set(b, { policy })
        QueueEventBridge::class.java.getDeclaredField("passagePublishLock").also { it.isAccessible = true }.set(b, Any())
        return b
    }

    private fun doorMessage(policy: FidelityPolicy, channels: Int): String? {
        val probe = ProbeOutcome.Rejected(admissionReasons(channels), sourceChannelCount = channels)
        val m = QueueEventBridge::class.java.declaredMethods.single { it.name == "rejectedProbeException" }
            .also { it.isAccessible = true }
        val request = OneFilePlaybackRequest(id = 1, uriString = "file:///a.flac", displayName = "Eight")
        return try {
            (m.invoke(bridgeUnder(policy), probe, request) as Exception).message
        } catch (e: java.lang.reflect.InvocationTargetException) { throw e.targetException }
    }

    /**
     * TA1 (what tested): The door exception builder shared by the prewarm door and the T14 build lane
     *   (`rejectedProbeException`) given a Rejected probe for an 8-channel and a 4-channel source: under WIDE the message is
     *   the classifier's humanized WIDE_NO_STEREO_MIXDOWN line (names the channel count, "no stereo mixdown for a N-channel layout", and
     *   the track); under SOURCE_MATCHING it is the unchanged bare "Source rejected".
     * TA2 (user-observable): The skip message a Wide listener sees for an unplayable surround layout says why, at the
     *   prewarm door as at the cold probe; Source Matching listeners see what they always saw.
     * TA3 (semantics): fold 2 P1 (the typed reason reaches both doors through one builder) and CI-8.
     */
    @Test
    fun `the prewarm door message is the typed wide refusal under wide and bare elsewhere`() {
        for (ch in listOf(8, 4)) {
            val wide = doorMessage(FidelityPolicy.WIDE, ch)!!
            assertTrue("$ch: $wide", wide.contains("no stereo mixdown for a $ch-channel layout"))
            assertTrue(wide.contains("Eight"))
            assertEquals("Source rejected", doorMessage(FidelityPolicy.SOURCE_MATCHING, ch))
        }
    }
}
