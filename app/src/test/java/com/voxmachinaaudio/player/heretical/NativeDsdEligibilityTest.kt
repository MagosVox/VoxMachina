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

package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.bt.BtProfile
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.heretical.session.NativeDsdEligibility
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Undecimated Voice — Gate A test suite.
 *
 * Tests the pure SELECTING-time native-DSD eligibility predicate
 * ([NativeDsdEligibility]) in isolation. JVM-only — no Android framework, no probe (the probe's
 * [com.voxmachinaaudio.player.heretical.session.HereticalNativeDsdProbe.probe] result is
 * threaded in as a boolean). The Android-coupled probe itself is covered structurally; its
 * runtime behaviour (real `getMinBufferSize`) is device-instrumented and field-verified.
 */
class NativeDsdEligibilityTest {

    private val wired = HereticalRouteSelection.WiredHeadset

    @Test
    fun eligible_allConditionsMet() {
        assertTrue(
            NativeDsdEligibility.shouldAttemptNativeDsd(
                isDsd = true, sourceChannelCount = 2, route = wired, dspActive = false, probeSupported = true,
            ),
        )
    }

    @Test
    fun ineligible_notDsd() {
        assertFalse(
            NativeDsdEligibility.shouldAttemptNativeDsd(
                isDsd = false, sourceChannelCount = 2, route = wired, dspActive = false, probeSupported = true,
            ),
        )
    }

    @Test
    fun ineligible_dspActive() {
        assertFalse(
            NativeDsdEligibility.shouldAttemptNativeDsd(
                isDsd = true, sourceChannelCount = 2, route = wired, dspActive = true, probeSupported = true,
            ),
        )
    }

    @Test
    fun ineligible_probeUnsupported() {
        assertFalse(
            NativeDsdEligibility.shouldAttemptNativeDsd(
                isDsd = true, sourceChannelCount = 2, route = wired, dspActive = false, probeSupported = false,
            ),
        )
    }

    @Test
    fun ineligible_routeBluetooth() {
        val bt = HereticalRouteSelection.Bt(productName = "Buds", profile = BtProfile.A2DP)
        assertFalse(
            NativeDsdEligibility.shouldAttemptNativeDsd(
                isDsd = true, sourceChannelCount = 2, route = bt, dspActive = false, probeSupported = true,
            ),
        )
    }

    @Test
    fun ineligible_routeBuiltInSpeaker() {
        assertFalse(
            NativeDsdEligibility.shouldAttemptNativeDsd(
                isDsd = true, sourceChannelCount = 2, route = HereticalRouteSelection.BuiltInSpeaker,
                dspActive = false, probeSupported = true,
            ),
        )
    }

    @Test
    fun ineligible_routeUsbShared() {
        val usb = HereticalRouteSelection.UsbShared(productName = "Some USB DAC", deviceId = 42)
        assertFalse(
            NativeDsdEligibility.shouldAttemptNativeDsd(
                isDsd = true, sourceChannelCount = 2, route = usb, dspActive = false, probeSupported = true,
            ),
        )
    }

    @Test
    fun routeGate_wiredOnly() {
        assertTrue(NativeDsdEligibility.isRouteEligible(HereticalRouteSelection.WiredHeadset))
        assertFalse(NativeDsdEligibility.isRouteEligible(HereticalRouteSelection.BuiltInSpeaker))
        assertFalse(
            NativeDsdEligibility.isRouteEligible(
                HereticalRouteSelection.UsbShared(productName = "DAC", deviceId = 1),
            ),
        )
        assertFalse(
            NativeDsdEligibility.isRouteEligible(
                HereticalRouteSelection.Bt(productName = "Buds", profile = BtProfile.A2DP),
            ),
        )
    }

    /**
     * ReplayGain is deliberately NOT a parameter of the predicate (Regent ruling: native DSD wins
     * over RG). There is no RG term to flip; eligibility holds for the native-viable case
     * regardless of any RG state in the wider session. This test pins that structural decision —
     * if a future edit adds an `rgActive` disqualifier, the design intent is documented here.
     */
    @Test
    fun replayGainIsNotADisqualifier() {
        assertTrue(
            NativeDsdEligibility.shouldAttemptNativeDsd(
                isDsd = true, sourceChannelCount = 2, route = wired, dspActive = false, probeSupported = true,
            ),
        )
    }

    // ── Channel gate tests (§II stereo-only; Undecimated Voice second-audit finding) ───

    /**
     * Stereo (channelCount == 2) is the ONLY eligible channel count for native DSD.
     * The `ENCODING_DSD` AudioTrack is built with `CHANNEL_OUT_STEREO`; pushing interleaved
     * stereo bytes into a stereo-masked track is correct end-to-end.
     */
    @Test
    fun eligible_stereoChannelCount() {
        assertTrue(
            "Stereo (channelCount=2) must be eligible when all other conditions are met",
            NativeDsdEligibility.shouldAttemptNativeDsd(
                isDsd = true, sourceChannelCount = 2, route = wired, dspActive = false, probeSupported = true,
            ),
        )
    }

    /**
     * Multichannel DSD (e.g. 5.1 = 6 channels) must decline to decimation.
     * Pushing 6-channel-interleaved bytes into a 2-channel-masked AudioTrack produces
     * channel-smeared noise. The channel condition is the sole disqualifier here — all
     * other terms are held eligible to isolate it.
     */
    @Test
    fun ineligible_multichannelDsd_6ch() {
        assertFalse(
            "6-channel DSD must decline native (§II stereo-only) and fall to decimation",
            NativeDsdEligibility.shouldAttemptNativeDsd(
                isDsd = true, sourceChannelCount = 6, route = wired, dspActive = false, probeSupported = true,
            ),
        )
    }

    /**
     * Mono DSD (channelCount == 1) must decline to decimation.
     * Although `HereticalDsdAudioTrackSink.open()` would use `CHANNEL_OUT_MONO` for channelCount=1,
     * campaign §II declares native DSD stereo-only; mono is not a validated end-to-end case and
     * falls to the existing decimation path.
     * The channel condition is the sole disqualifier here — all other terms are held eligible.
     */
    @Test
    fun ineligible_monoDsd_1ch() {
        assertFalse(
            "Mono DSD (channelCount=1) must decline native (§II stereo-only) and fall to decimation",
            NativeDsdEligibility.shouldAttemptNativeDsd(
                isDsd = true, sourceChannelCount = 1, route = wired, dspActive = false, probeSupported = true,
            ),
        )
    }

    /**
     * The channel gate is the sole disqualifier for multichannel when all other terms are met.
     * Varying channel count independently while holding isDsd=true, route=wired, dspActive=false,
     * probeSupported=true confirms only channelCount==2 passes.
     */
    @Test
    fun channelGate_onlyStereoEligible_otherTermsHeld() {
        val otherChannelCounts = listOf(1, 3, 4, 5, 6, 8)
        for (ch in otherChannelCounts) {
            assertFalse(
                "channelCount=$ch must be ineligible (only stereo==2 is admitted)",
                NativeDsdEligibility.shouldAttemptNativeDsd(
                    isDsd = true, sourceChannelCount = ch, route = wired, dspActive = false, probeSupported = true,
                ),
            )
        }
    }
}
