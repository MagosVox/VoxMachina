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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.AnsweringCause
import com.voxmachinaaudio.player.audio.AnsweringWitness.CaptureAlt
import com.voxmachinaaudio.player.audio.AnsweringWitness.Source
import com.voxmachinaaudio.player.audio.TransportDiagnostics
import com.voxmachinaaudio.player.audio.captureAltFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The arming decision of the capture-stream pacing mode: whether the capture interface is claimed, and whether
 * the open is handed the capture geometry. The capacity rule ([captureAltFor]) is a pure function, so its whole
 * truth table runs without a session; the cause codes that explain a mode left off are checked beside it.
 */
class AnsweringArmingTest {

    private fun source(vararg alts: CaptureAlt) =
        Source(captureInterface = 2, inEndpointAddress = 0x81, bInterval = 1, alts = alts.toList())

    // Eight bytes per capture frame (two channels, four-byte slots).
    private val roomy = CaptureAlt(alt = 1, maxPacketBytes = 400, bytesPerFrame = 8)

    // ---- the capacity rule: a window of one interval holds ceil(rate / packet rate) + 1 frames ----

    // TA1 (what tested): at 44 100 Hz and 8000 packets a second a window is ceil(5.5125) + 1 = 7 frames; an alt of
    //   8-byte frames qualifies at 56 bytes and not at 55.
    // TA2 (user-observable): a device whose capture packet is too small for the playback rate is not answered at
    //   that rate and plays on today's sizing.
    // TA3: the capacity condition of the detection rule (one extra frame covers a window straddling two intervals).
    // Fails if: the +1 is dropped (56 -> 48), or the ceiling becomes a floor.
    @Test
    fun `capacity needs ceil of rate over packet rate plus one frame`() {
        assertNull(source(CaptureAlt(1, 55, 8)).captureAltFor(44_100, 8_000))
        assertEquals(1, source(CaptureAlt(1, 56, 8)).captureAltFor(44_100, 8_000)?.alt)
        // 48 000 / 8000 = 6 exactly: 6 + 1 = 7 frames, not 6.
        assertNull(source(CaptureAlt(1, 48, 8)).captureAltFor(48_000, 8_000))
        assertEquals(1, source(CaptureAlt(1, 56, 8)).captureAltFor(48_000, 8_000)?.alt)
        // Full speed: 44 100 / 1000 -> 45 + 1 = 46 frames of 6 bytes.
        assertNull(source(CaptureAlt(1, 275, 6)).captureAltFor(44_100, 1_000))
        assertEquals(1, source(CaptureAlt(1, 276, 6)).captureAltFor(44_100, 1_000)?.alt)
        // 384 kHz high speed: 48 + 1 = 49 frames of 8 bytes.
        assertNull(source(CaptureAlt(1, 391, 8)).captureAltFor(384_000, 8_000))
        assertEquals(1, source(CaptureAlt(1, 392, 8)).captureAltFor(384_000, 8_000)?.alt)
    }

    // The smallest wMaxPacketSize that holds wins; a tie goes to the lowest alt number; alt 0 and an alt of unknown
    // frame size never qualify.
    @Test
    fun `the smallest holding packet wins and a tie goes to the lowest alt`() {
        val wide = CaptureAlt(3, 400, 8)
        val narrow = CaptureAlt(2, 64, 8)
        val tieLow = CaptureAlt(4, 64, 8)
        assertEquals(2, source(wide, narrow, tieLow).captureAltFor(44_100, 8_000)?.alt)
        assertEquals(2, source(tieLow, narrow, wide).captureAltFor(44_100, 8_000)?.alt)
        assertEquals(3, source(wide, CaptureAlt(5, 40, 8)).captureAltFor(44_100, 8_000)?.alt)
        assertNull(source(CaptureAlt(0, 400, 8)).captureAltFor(44_100, 8_000))
        assertNull(source(CaptureAlt(1, 400, 0)).captureAltFor(44_100, 8_000))
        assertNull(source().captureAltFor(44_100, 8_000))
    }

    @Test
    fun `no rate or packet rate means no alt`() {
        assertNull(source(roomy).captureAltFor(0, 8_000))
        assertNull(source(roomy).captureAltFor(44_100, 0))
        assertNull(source(roomy).captureAltFor(-1, -1))
    }

    // ---- the cause code: why the mode is on or off ----

    // TA1 (what tested): native's code at diagnostics index 37 decodes 0 -> OFF, 1 -> ARMED, 2 -> ALT_REFUSED,
    //   3 -> ALLOC_FAILED, 4 -> SUBMIT_REFUSED; any other value fails closed to OFF. The session's own two
    //   causes (CAPACITY_MISS, CLAIM_REFUSED) are never a native code.
    // TA2 (user-observable): the diagnostics name the reason a capture-stream session is not following the device.
    // Fails if: a code is renumbered, or an unknown code reads as ARMED.
    @Test
    fun `native cause codes decode and anything else reads as off`() {
        assertEquals(AnsweringCause.OFF, AnsweringCause.fromNative(0))
        assertEquals(AnsweringCause.ARMED, AnsweringCause.fromNative(1))
        assertEquals(AnsweringCause.ALT_REFUSED, AnsweringCause.fromNative(2))
        assertEquals(AnsweringCause.ALLOC_FAILED, AnsweringCause.fromNative(3))
        assertEquals(AnsweringCause.SUBMIT_REFUSED, AnsweringCause.fromNative(4))
        for (code in listOf(-1, 5, 6, 7, 37, Int.MAX_VALUE, Int.MIN_VALUE)) {
            assertEquals("code $code", AnsweringCause.OFF, AnsweringCause.fromNative(code))
        }
    }

    // TA1 (what tested): the transport diagnostics report the capture stream as the feedback source only for
    //   ARMED; every other cause, the session's own two included, reports false.
    // TA2 (user-observable): the clock verdict and the feedback rows treat a session as capture-sourced only while
    //   it really follows the capture stream.
    // Fails if: a refused or disarmed cause counts as capture-sourced.
    @Test
    fun `feedbackSourceCapture is true only for the armed cause`() {
        for (cause in AnsweringCause.values()) {
            assertEquals(cause.name, cause == AnsweringCause.ARMED, TransportDiagnostics(answeringCause = cause).feedbackSourceCapture)
        }
        assertFalse(TransportDiagnostics().feedbackSourceCapture)
    }
}
