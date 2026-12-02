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

import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.heretical.session.SinkDecision
import com.voxmachinaaudio.player.heretical.session.SinkSelector
import com.voxmachinaaudio.player.heretical.session.SourceFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Rite of the Native Petition — Gate C: the API-31-guarded concrete-format mapping
 * ([SinkSelector] Case 1 → `concreteRequestFormatFor`).
 *
 * TA1 (what tested): drives the REAL [SinkSelector.decide] (Case 1: integer source, DSP off, no RG,
 *   unity gain) for 16 / 24 / 32-bit stereo integer sources under two Android API levels controlled
 *   by Robolectric [@Config(sdk)]: API < 31 (sdk=30) and API ≥ 31 (sdk=34). Asserts the realized
 *   [SinkDecision.TryAAudio.request.encoding]:
 *     - ≤16-bit  → AAUDIO_FORMAT_PCM_I16 on BOTH API levels.
 *     - 17..24   → I24_PACKED on API≥31; FLOAT (lossless carriage) on API<31.
 *     - >24      → I32        on API≥31; FLOAT (lossless carriage) on API<31.
 *   And the NON-VACUOUS-gate proof: Case 1 never requests AAUDIO_FORMAT_UNSPECIFIED on any API level
 *   or bit depth. `concreteRequestFormatFor` is private, so it is exercised through its sole public
 *   caller [SinkSelector.decide] (Law XXV — no re-modelled predicate).
 *
 * TA2 (user-observable behavior protected): a 24-bit hi-res source petitioning the output for native
 *   playback must carry its TRUE depth so the witness gate can tell a genuine 24-bit native grant from
 *   the HAL silently realizing 16-bit — i.e. the listener's "PENITENT · NATIVE" badge means the bits
 *   the file held, not a downconverted echo. On a pre-Android-12 device, where the wide integer AAudio
 *   formats do not exist, the source is carried losslessly as FLOAT rather than silently truncated.
 *
 * TA3 (semantics preserved): Native Petition campaign §III Gate A [P0] (concrete requested format —
 *   the realized-format equality gate is vacuous against UNSPECIFIED) and §IV claim discipline (never
 *   claim past the witness). Holds the line that the format half of the petition's witness is genuine.
 *
 * Robolectric is required ONLY to set [android.os.Build.VERSION.SDK_INT] (the branch variable inside
 * `concreteRequestFormatFor`); no Android framework object is instantiated and no JNI is loaded.
 */
@RunWith(RobolectricTestRunner::class)
class SinkSelectorConcreteFormatTest {

    private val speakerRoute = HereticalRouteSelection.BuiltInSpeaker

    private fun intSource(bitDepth: Int) =
        SourceFormat(sampleRateHz = 96_000, bitDepth = bitDepth, isFloat = false, channelCount = 2)

    private fun requestEncodingFor(bitDepth: Int): Int {
        val decision = SinkSelector.decide(
            policy = FidelityPolicy.PENITENT,
            route = speakerRoute,
            format = intSource(bitDepth),
            dspActive = false,
            rgActive = false,
            gainOffsetLinear = 1.0f,
        )
        assertTrue("$bitDepth-bit integer, DSP off → Case 1 TryAAudio", decision is SinkDecision.TryAAudio)
        return (decision as SinkDecision.TryAAudio).request.encoding
    }

    // ── API ≥ 31: the wide-integer native path (I24_PACKED / I32) ──────────────────────────────

    @Test
    @Config(sdk = [34])
    fun api31Plus_16bit_requestsI16() {
        assertEquals(
            "16-bit source must request the concrete I16 format on API≥31",
            SinkSelector.AAUDIO_FORMAT_PCM_I16,
            requestEncodingFor(16),
        )
    }

    @Test
    @Config(sdk = [34])
    fun api31Plus_24bit_requestsI24Packed() {
        assertEquals(
            "24-bit source must request the concrete I24_PACKED format on API≥31 (not FLOAT, not UNSPECIFIED)",
            SinkSelector.AAUDIO_FORMAT_PCM_I24_PACKED,
            requestEncodingFor(24),
        )
    }

    @Test
    @Config(sdk = [34])
    fun api31Plus_32bit_requestsI32() {
        assertEquals(
            "32-bit source must request the concrete I32 format on API≥31 (not FLOAT, not UNSPECIFIED)",
            SinkSelector.AAUDIO_FORMAT_PCM_I32,
            requestEncodingFor(32),
        )
    }

    // ── API < 31: the FLOAT-carriage fallback for >16-bit integer (lossless carriage) ──────────

    @Test
    @Config(sdk = [30])
    fun apiBelow31_16bit_requestsI16() {
        assertEquals(
            "16-bit source must request I16 on API<31 too (I16 is API 21+, always available)",
            SinkSelector.AAUDIO_FORMAT_PCM_I16,
            requestEncodingFor(16),
        )
    }

    @Test
    @Config(sdk = [30])
    fun apiBelow31_24bit_fallsBackToFloatCarriage() {
        assertEquals(
            "24-bit source must FALL BACK to FLOAT carriage on API<31 (I24_PACKED is API 31+); " +
                "float carries ≤24-bit integer content losslessly",
            SinkSelector.AAUDIO_FORMAT_PCM_FLOAT,
            requestEncodingFor(24),
        )
    }

    @Test
    @Config(sdk = [30])
    fun apiBelow31_32bit_fallsBackToFloatCarriage() {
        assertEquals(
            "32-bit source must FALL BACK to FLOAT carriage on API<31 (I32 is API 31+)",
            SinkSelector.AAUDIO_FORMAT_PCM_FLOAT,
            requestEncodingFor(32),
        )
    }

    // ── NON-VACUOUS-gate proof: Case 1 never requests UNSPECIFIED on any API level / depth ─────

    @Test
    @Config(sdk = [34])
    fun api31Plus_neverRequestsUnspecified() {
        for (bitDepth in listOf(16, 24, 32)) {
            assertNotEquals(
                "Native Petition Gate A [P0]: Case 1 ($bitDepth-bit, DSP off) must NEVER request " +
                    "AAUDIO_FORMAT_UNSPECIFIED on API≥31 — the format-equality gate would be vacuous",
                SinkSelector.AAUDIO_FORMAT_UNSPECIFIED.toLong(),
                requestEncodingFor(bitDepth).toLong(),
            )
        }
    }

    @Test
    @Config(sdk = [30])
    fun apiBelow31_neverRequestsUnspecified() {
        for (bitDepth in listOf(16, 24, 32)) {
            assertNotEquals(
                "Native Petition Gate A [P0]: Case 1 ($bitDepth-bit, DSP off) must NEVER request " +
                    "AAUDIO_FORMAT_UNSPECIFIED on API<31 — the format-equality gate would be vacuous",
                SinkSelector.AAUDIO_FORMAT_UNSPECIFIED.toLong(),
                requestEncodingFor(bitDepth).toLong(),
            )
        }
    }
}
