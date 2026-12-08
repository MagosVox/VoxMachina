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

package com.voxmachinaaudio.player.ui.components

import android.media.AudioFormat
import com.voxmachinaaudio.player.heretical.diagnostics.AAudioRefusalReason
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.diagnostics.RefusalPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Disclosed Endpoint — UI gate + reconnect-suppression tests.
 *
 * The Endpoint Rate row's render decision is the single pure predicate [endpointDisclosureLabel]
 * (apiLevel + value-present + recognized-format), and the STREAM CHARACTERISTICS block (which holds
 * both the Stream Rate and Endpoint Rate rows) renders ONLY for the two penitent postures. These
 * tests assert against those real derivation points so the UI selection and the tests agree.
 *
 * Contracts pinned (§VIII):
 *  - pre-34 → no endpoint label → caller renders the single bare "Rate" row.
 *  - API 34+ with values present → endpoint label present → caller renders the Stream/Endpoint pair.
 *  - API 34+ with values absent (0) → falls back to the bare row (defensive).
 *  - PenitentDenied (route gone) → STREAM CHARACTERISTICS block suppressed → no Endpoint row.
 */
class EndpointDisclosureGateTest {

    // ---- UI gate: endpointDisclosureLabel ----

    @Test
    fun preApi34_suppresses_bareRowOnly() {
        // Below 34 getHardware* never binds; even with would-be values the row must not appear.
        assertNull(
            "pre-34 must suppress the Endpoint Rate row",
            endpointDisclosureLabel(
                apiLevel = 31,
                hardwareSampleRate = 44_100,
                hardwareFormat = AudioFormat.ENCODING_PCM_32BIT,
            ),
        )
    }

    @Test
    fun api34_valuesPresent_disclosesPair() {
        val label = endpointDisclosureLabel(
            apiLevel = 34,
            hardwareSampleRate = 44_100,
            hardwareFormat = AudioFormat.ENCODING_PCM_32BIT,
        )
        assertNotNull("API 34+ with values present must disclose the Endpoint Rate row", label)
        assertEquals("32-bit integer", label)
    }

    @Test
    fun api34_valuesAbsent_fallsBackToBareRow() {
        // Inert defaults (0 rate, 0 format) → no endpoint witness → bare row fallback.
        assertNull(
            "API 34+ with absent values must fall back to the bare Rate row",
            endpointDisclosureLabel(
                apiLevel = 34,
                hardwareSampleRate = 0,
                hardwareFormat = 0,
            ),
        )
    }

    @Test
    fun api34_rateAbsentButFormatPresent_fallsBack() {
        // value-present is conjunctive: a recognized format alone (rate 0) is not enough.
        assertNull(
            endpointDisclosureLabel(
                apiLevel = 34,
                hardwareSampleRate = 0,
                hardwareFormat = AudioFormat.ENCODING_PCM_FLOAT,
            ),
        )
    }

    @Test
    fun api34_unrecognizedFormat_failsClosed() {
        // [A4] fail-closed: rate present but exotic/unrecognized format → suppress.
        assertNull(
            endpointDisclosureLabel(
                apiLevel = 34,
                hardwareSampleRate = 48_000,
                hardwareFormat = 0x7FFF,
            ),
        )
    }

    @Test
    fun matchedAndDiverged_bothRenderDistinctStrings_noVerdict() {
        // Matched pair: equal stream/endpoint render an identical-looking pair (no crash, no verdict).
        val streamMatched = encodingDisplayLabel(AudioFormat.ENCODING_PCM_32BIT)
        val endpointMatched = endpointDisclosureLabel(34, 48_000, AudioFormat.ENCODING_PCM_32BIT)
        assertEquals(streamMatched, endpointMatched)
        // Diverged pair: distinct format strings render distinctly.
        val streamFloat = encodingDisplayLabel(AudioFormat.ENCODING_PCM_FLOAT)
        val endpointInt = endpointDisclosureLabel(34, 44_100, AudioFormat.ENCODING_PCM_16BIT)
        assert(streamFloat != endpointInt) { "diverged format pair must render distinct strings" }
    }

    // ---- Reconnect-suppression: STREAM CHARACTERISTICS block posture gate ----

    // Calls the SHARED predicate [isPenitentStreamPosture] that the composable's STREAM
    // CHARACTERISTICS block guard also uses — so the test and the UI can never drift (Law XXV). The
    // block (which holds the Endpoint Rate row) renders ONLY for the two penitent postures.
    // PenitentDenied (the posture a route-gone reconnect short-circuits to via the wired-disconnect
    // wedge) is NOT one of them → the whole block, and the Endpoint row, vanish.

    @Test
    fun penitentDenied_suppressesStreamCharacteristicsBlock() {
        // The wired-disconnect wedge short-circuits a route-gone reconnect to PenitentDenied
        // (DEVICE_NOT_CONNECTED, MID_SESSION) with no re-open — see WiredDisconnectWedgeFixTest.
        val denied = HereticalPosture.PenitentDenied(
            reason = AAudioRefusalReason.DEVICE_NOT_CONNECTED,
            phase = RefusalPhase.MID_SESSION,
        )
        assertEquals(
            "PenitentDenied (route gone) must suppress the STREAM CHARACTERISTICS block → no Endpoint row",
            false,
            isPenitentStreamPosture(denied),
        )
    }

    @Test
    fun penitentGrantedAndNative_renderTheBlock() {
        assertEquals(true, isPenitentStreamPosture(HereticalPosture.PenitentGranted(transformation = null)))
        assertEquals(true, isPenitentStreamPosture(HereticalPosture.PenitentNative(transformation = null)))
    }
}
