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

package com.voxmachinaaudio.player.audio

import com.voxmachinaaudio.player.audio.AnsweringRig.Ep
import com.voxmachinaaudio.player.audio.AnsweringWitness.CaptureAlt
import com.voxmachinaaudio.player.audio.AnsweringWitness.Source
import com.voxmachinaaudio.player.audio.AnsweringWitness.Unmet
import com.voxmachinaaudio.player.audio.AnsweringRig.ISO_ADAPTIVE_DATA
import com.voxmachinaaudio.player.audio.AnsweringRig.ISO_ASYNC_DATA
import com.voxmachinaaudio.player.audio.AnsweringRig.ISO_ASYNC_DATA_IN
import com.voxmachinaaudio.player.audio.AnsweringRig.ISO_ASYNC_IMPLICIT_IN
import com.voxmachinaaudio.player.audio.AnsweringRig.ISO_FEEDBACK
import com.voxmachinaaudio.player.audio.AnsweringRig.ISO_SYNC_DATA
import com.voxmachinaaudio.player.audio.AnsweringRig.Piece
import com.voxmachinaaudio.player.audio.hvc.ControlPresence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The answering-source rule read from raw descriptors: an asynchronous UAC2 OUT alt with no feedback endpoint of
 * its own is paired with the implicit-feedback IN data endpoint of a separate capture interface in the same
 * function and configuration. Driven end to end through the public [DescriptorScanner.scan] over synthetic
 * descriptors ([AnsweringRig] emits the raw blob and the Android `UsbDevice` graph from one model).
 *
 * TA1 (what tested): the M4 descriptor (implicit-feedback duplex, a stray AC interface outside the IAD) yields a
 *   Source on capture interface 2 / EP 0x81; an explicit-feedback device, a UAC1 device and a synchronous or
 *   adaptive OUT carry no witness; each refused condition (FUNCTION, PARTNER, INTERVAL) names itself; two functions
 *   and two configurations never pair across their boundary; no capture alt becomes a playback profile; a device
 *   with no Source scans field-for-field as it would without the capture interface; the capture interface adds no
 *   control transfer.
 * TA2 (user-observable): nothing on a screen; the diagnostics export names the capture stream or why there is none.
 * TA3 (semantics): the three descriptor conditions and the interval check; no capture alt is a playback alt; a
 *   profile without a witness is unchanged; no device identity is read and no control transfer is added.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [RawDescriptorConnectionShadow::class])
class DescriptorScannerAnsweringWitnessTest {

    // ---- helpers ----

    private fun ScannerResult.playback(iface: Int, alt: Int): DescriptorProfile =
        profiles.singleOrNull { it.interfaceNumber == iface && it.alternateSetting == alt }
            ?: throw AssertionError("no playback profile ($iface, $alt); profiles=${profiles.map { it.interfaceNumber to it.alternateSetting }}\n" +
                logLines.takeLast(15).joinToString("\n"))

    /** G1-I1: nothing on a capture interface, and no IN endpoint, is ever a playback profile. */
    private fun ScannerResult.assertNoCaptureProfile(captureInterfaces: Set<Int>) {
        assertTrue("profiles=${profiles.map { it.interfaceNumber }}", profiles.none { it.interfaceNumber in captureInterfaces })
        assertTrue("an IN endpoint became a playback endpoint", profiles.all { it.endpointAddress and 0x80 == 0 })
    }

    private val out1 = Ep(0x01, ISO_ASYNC_DATA, 400, 1)
    private val in81 = Ep(0x81, ISO_ASYNC_IMPLICIT_IN, 400, 1)

    // ---- the M4 dump (lsusb -v): descriptor order and every length and field the scanner reads; string-index bytes are zeroed ----

    private fun m4Config(withIad: Boolean = true, withCapture: Boolean = true): List<Piece> {
        fun p(vararg v: Int) = Piece(ByteArray(v.size) { v[it].toByte() })
        fun iface(id: Int, alt: Int, cls: Int, sub: Int, proto: Int, eps: List<Ep>, vararg raw: Int) =
            Piece(ByteArray(raw.size) { raw[it].toByte() }, AnsweringRig.AndroidIface(id, alt, cls, sub, proto, eps))
        val int3 = Ep(0x83, 0x03, 6, 1)
        val ac = listOf(
            iface(0, 0, 1, 1, 32, listOf(int3), 9, 4, 0, 0, 1, 1, 1, 32, 3),
            p(9, 0x24, 1, 0x00, 0x02, 8, 0x53, 0x00, 0),
            p(8, 0x24, 10, 1, 3, 0x07, 0, 9),
            p(8, 0x24, 11, 4, 1, 1, 0x03, 8),
            p(17, 0x24, 2, 42, 0x01, 0x01, 0, 4, 4, 0, 0, 0, 0, 12, 0, 0, 6),
            p(12, 0x24, 3, 20, 0x01, 0x03, 0, 42, 4, 0, 0, 0),
            p(17, 0x24, 2, 41, 0x01, 0x02, 0, 4, 4, 0, 0, 0, 0, 16, 0, 0, 0),
            p(12, 0x24, 3, 22, 0x01, 0x01, 0, 41, 4, 0, 0, 7),
            p(7, 5, 0x83, 3, 6, 0, 1),
        )
        val play = AnsweringRig.zeroAlt(1) + AnsweringRig.streamAlt(1, 1, 42, listOf(out1), channels = 4)
        val capture = if (withCapture) {
            AnsweringRig.zeroAlt(2) + AnsweringRig.streamAlt(2, 1, 22, listOf(in81), channels = 4)
        } else {
            emptyList()
        }
        val strayAc = listOf(
            iface(3, 0, 1, 1, 0, emptyList(), 9, 4, 3, 0, 0, 1, 1, 0, 0),
            p(9, 0x24, 1, 0x00, 0x01, 0x09, 0x00, 1, 1),
        )
        val midi = listOf(
            iface(4, 0, 1, 3, 0, listOf(Ep(0x02, 2, 0x200, 0), Ep(0x82, 2, 0x200, 0)), 9, 4, 4, 0, 2, 1, 3, 0, 0),
            p(7, 0x24, 1, 0x00, 0x01, 0x41, 0x00),
            p(6, 0x24, 2, 1, 1, 0), p(6, 0x24, 2, 2, 2, 11),
            p(9, 0x24, 3, 1, 3, 1, 2, 1, 0), p(9, 0x24, 3, 2, 4, 1, 1, 1, 10),
            p(9, 5, 0x02, 2, 0x00, 0x02, 0, 0, 0), p(5, 0x25, 1, 1, 1),
            p(9, 5, 0x82, 2, 0x00, 0x02, 0, 0, 0), p(5, 0x25, 1, 1, 3),
        )
        val vendor = listOf(iface(5, 0, 255, 4, 1, emptyList(), 9, 4, 5, 0, 0, 255, 4, 1, 0))
        return AnsweringRig.config(
            1,
            if (withIad) AnsweringRig.iad(0, 3) else emptyList(),
            ac, play, capture, strayAc, midi, vendor,
        )
    }

    // The scan wants whole config pieces; m4Config already includes the configuration descriptor.

    @Test
    fun `M4 transcription is the dump length 0x147`() {
        val total = m4Config().sumOf { it.bytes.size }
        assertEquals("wTotalLength of the lsusb dump", 0x0147, total)
    }

    @Test
    fun `the M4 enters with its capture interface 2 EP 0x81 and the IAD deciding over the stray AC interface 3`() {
        val result = AnsweringRig.scan(listOf(m4Config()))
        val profile = result.playback(1, 1)
        assertEquals(
            Source(captureInterface = 2, inEndpointAddress = 0x81, bInterval = 1, alts = listOf(CaptureAlt(alt = 1, maxPacketBytes = 400, bytesPerFrame = 16))),
            profile.answering,
        )
        assertEquals(0x01, profile.endpointAddress)
        assertEquals(0, profile.feedbackEndpointAddress)
        assertEquals(SyncType.ASYNCHRONOUS, profile.syncType)
        assertEquals(4, profile.channelCount)
        assertEquals(400, profile.maxPacketSize)
        assertEquals(1, profile.endpointInterval)
        assertEquals(listOf(1 to 1), result.profiles.map { it.interfaceNumber to it.alternateSetting })
        result.assertNoCaptureProfile(setOf(2, 3, 4, 5))
    }

    // A duplex descriptor leaves every existing field unchanged.
    @Test
    fun `the M4 scans field-identical to the M4 without its capture interface, with no added control transfer`() {
        val withCapture = AnsweringRig.scan(listOf(m4Config()))
        val transfersWith = AnsweringRig.lastTransfers
        val without = AnsweringRig.scan(listOf(m4Config(withCapture = false)))
        assertEquals(Unmet(AnsweringCondition.PARTNER), without.playback(1, 1).answering)
        assertTrue(withCapture.playback(1, 1).answering is Source)
        fun ScannerResult.unwitnessed() = copy(logLines = emptyList(), profiles = profiles.map { it.copy(answering = null) })
        assertEquals(without.unwitnessed(), withCapture.unwitnessed())
        assertEquals("the capture interface must add no control transfer", AnsweringRig.lastTransfers, transfersWith)
    }

    @Test
    fun `the M4 without its IAD has two AudioControl interfaces and is unmet FUNCTION`() {
        val result = AnsweringRig.scan(listOf(m4Config(withIad = false)))
        assertEquals(Unmet(AnsweringCondition.FUNCTION), result.playback(1, 1).answering)
    }

    // A UMC204HD-shaped device: explicit feedback IN 0x84 on the playback alt, implicit-usage IN 0x88 on interface 2.
    @Test
    fun `explicit feedback does not enter`() {
        val result = AnsweringRig.scan(
            AnsweringRig.function(
                out = Ep(0x08, ISO_ASYNC_DATA, 400, 1),
                feedback = Ep(0x84, ISO_FEEDBACK, 4, 4),
                captures = listOf(2 to Ep(0x88, ISO_ASYNC_IMPLICIT_IN, 400, 1)),
            ),
        )
        val profile = result.playback(1, 1)
        assertNull(profile.answering)
        assertEquals(0x84, profile.feedbackEndpointAddress)
        assertEquals(0x08, profile.endpointAddress)
        result.assertNoCaptureProfile(setOf(2))
    }

    @Test
    fun `no IAD with two AudioControl interfaces is unmet FUNCTION`() {
        val result = AnsweringRig.scan(
            AnsweringRig.function(withIad = false, captures = listOf(2 to in81)),
            AnsweringRig.ac2(3),
        )
        assertEquals(Unmet(AnsweringCondition.FUNCTION), result.playback(1, 1).answering)
    }

    @Test
    fun `no IAD with exactly one AudioControl interface enters`() {
        val result = AnsweringRig.scan(AnsweringRig.function(withIad = false, captures = listOf(2 to in81)))
        assertEquals(
            Source(2, 0x81, 1, listOf(CaptureAlt(1, 400, 16))),
            result.playback(1, 1).answering,
        )
    }

    @Test
    fun `an IAD that does not cover the playback interface is unmet FUNCTION`() {
        val result = AnsweringRig.scan(
            AnsweringRig.iad(5, 2) + AnsweringRig.function(withIad = false, captures = listOf(2 to in81)),
        )
        assertEquals(Unmet(AnsweringCondition.FUNCTION), result.playback(1, 1).answering)
    }

    @Test
    fun `no implicit-usage IN is unmet PARTNER`() {
        val ordinaryIn = AnsweringRig.scan(
            AnsweringRig.function(captures = listOf(2 to Ep(0x81, ISO_ASYNC_DATA_IN, 400, 1))),
        )
        assertEquals(Unmet(AnsweringCondition.PARTNER), ordinaryIn.playback(1, 1).answering)
        ordinaryIn.assertNoCaptureProfile(setOf(2))

        val noCapture = AnsweringRig.scan(AnsweringRig.function())
        assertEquals(Unmet(AnsweringCondition.PARTNER), noCapture.playback(1, 1).answering)

        // An implicit-usage IN that is adaptive (not asynchronous) is not a partner.
        val adaptiveIn = AnsweringRig.scan(
            AnsweringRig.function(captures = listOf(2 to Ep(0x81, 0x29, 400, 1))),
        )
        assertEquals(Unmet(AnsweringCondition.PARTNER), adaptiveIn.playback(1, 1).answering)
    }

    @Test
    fun `OUT endpoint 3 with IN endpoints 1 and 2 takes the greatest number not above the OUT's, endpoint 2`() {
        val result = AnsweringRig.scan(
            AnsweringRig.function(
                out = Ep(0x03, ISO_ASYNC_DATA, 400, 1),
                captures = listOf(2 to Ep(0x81, ISO_ASYNC_IMPLICIT_IN, 400, 1), 3 to Ep(0x82, ISO_ASYNC_IMPLICIT_IN, 200, 1)),
            ),
        )
        assertEquals(Source(3, 0x82, 1, listOf(CaptureAlt(1, 200, 16))), result.playback(1, 1).answering)
        result.assertNoCaptureProfile(setOf(2, 3))
    }

    @Test
    fun `a sole IN endpoint numbered above the OUT's is unmet PARTNER`() {
        val result = AnsweringRig.scan(
            AnsweringRig.function(captures = listOf(2 to Ep(0x85, ISO_ASYNC_IMPLICIT_IN, 400, 1))),
        )
        assertEquals(Unmet(AnsweringCondition.PARTNER), result.playback(1, 1).answering)
    }

    @Test
    fun `two capture interfaces tied on the winning endpoint number is unmet PARTNER`() {
        val result = AnsweringRig.scan(
            AnsweringRig.function(
                out = Ep(0x03, ISO_ASYNC_DATA, 400, 1),
                captures = listOf(2 to Ep(0x82, ISO_ASYNC_IMPLICIT_IN, 400, 1), 3 to Ep(0x82, ISO_ASYNC_IMPLICIT_IN, 400, 1)),
            ),
        )
        assertEquals(Unmet(AnsweringCondition.PARTNER), result.playback(1, 1).answering)
    }

    @Test
    fun `interval 0 on both sides matches`() {
        val result = AnsweringRig.scan(
            AnsweringRig.function(
                out = Ep(0x01, ISO_ASYNC_DATA, 400, 0),
                captures = listOf(2 to Ep(0x81, ISO_ASYNC_IMPLICIT_IN, 400, 0)),
            ),
        )
        val answering = result.playback(1, 1).answering
        assertTrue(answering.toString(), answering is Source)
        assertEquals(1, (answering as Source).alts.size)
    }

    @Test
    fun `a non-audio IAD is ignored and a lone AudioControl interface still makes the function`() {
        val result = AnsweringRig.scan(
            AnsweringRig.iad(0, 3, functionClass = 0x02) +
                AnsweringRig.function(withIad = false, captures = listOf(2 to in81)),
        )
        assertEquals(Source(2, 0x81, 1, listOf(CaptureAlt(1, 400, 16))), result.playback(1, 1).answering)
    }

    @Test
    fun `a capture alt whose FORMAT_TYPE is not Type I has no frame size and is unmet PARTNER`() {
        val result = AnsweringRig.scan(
            AnsweringRig.iad(0, 3), AnsweringRig.ac2(0),
            AnsweringRig.zeroAlt(1) + AnsweringRig.streamAlt(1, 1, 42, listOf(out1)),
            AnsweringRig.zeroAlt(2) + AnsweringRig.streamAlt(2, 1, 22, listOf(in81), channels = 4, formatType = 2),
        )
        assertEquals(Unmet(AnsweringCondition.PARTNER), result.playback(1, 1).answering)
    }

    @Test
    fun `a capture alt with no AS_GENERAL has no channel count and is unmet PARTNER`() {
        val result = AnsweringRig.scan(
            AnsweringRig.iad(0, 3), AnsweringRig.ac2(0),
            AnsweringRig.zeroAlt(1) + AnsweringRig.streamAlt(1, 1, 42, listOf(out1)),
            AnsweringRig.zeroAlt(2) + AnsweringRig.streamAlt(2, 1, 22, listOf(in81), channels = 4, withGeneral = false),
        )
        assertEquals(Unmet(AnsweringCondition.PARTNER), result.playback(1, 1).answering)
    }

    @Test
    fun `two qualifying capture interfaces with one matching the OUT endpoint number take the matching one, listed second`() {
        val result = AnsweringRig.scan(
            AnsweringRig.function(
                out = Ep(0x02, ISO_ASYNC_DATA, 400, 1),
                captures = listOf(2 to Ep(0x81, ISO_ASYNC_IMPLICIT_IN, 400, 1), 3 to Ep(0x82, ISO_ASYNC_IMPLICIT_IN, 200, 1)),
            ),
        )
        assertEquals(
            Source(captureInterface = 3, inEndpointAddress = 0x82, bInterval = 1, alts = listOf(CaptureAlt(1, 200, 16))),
            result.playback(1, 1).answering,
        )
    }

    @Test
    fun `a bInterval different from the OUT endpoint is unmet INTERVAL`() {
        val result = AnsweringRig.scan(
            AnsweringRig.function(captures = listOf(2 to Ep(0x81, ISO_ASYNC_IMPLICIT_IN, 400, 4))),
        )
        assertEquals(Unmet(AnsweringCondition.INTERVAL), result.playback(1, 1).answering)
    }

    @Test
    fun `a capture interface with several alts lists those at the OUT interval, ascending, with normalized packet sizes`() {
        val capture = AnsweringRig.zeroAlt(2) +
            AnsweringRig.streamAlt(2, 2, 22, listOf(Ep(0x81, ISO_ASYNC_IMPLICIT_IN, (1 shl 11) or 200, 1)), channels = 2) +
            AnsweringRig.streamAlt(2, 1, 22, listOf(Ep(0x81, ISO_ASYNC_IMPLICIT_IN, 400, 1)), channels = 4) +
            AnsweringRig.streamAlt(2, 3, 22, listOf(Ep(0x81, ISO_ASYNC_IMPLICIT_IN, 400, 4)), channels = 4)
        val result = AnsweringRig.scan(
            AnsweringRig.iad(0, 3), AnsweringRig.ac2(0),
            AnsweringRig.zeroAlt(1) + AnsweringRig.streamAlt(1, 1, 42, listOf(out1)),
            capture,
        )
        assertEquals(
            Source(2, 0x81, 1, listOf(CaptureAlt(1, 400, 16), CaptureAlt(2, 400, 8))),
            result.playback(1, 1).answering,
        )
        result.assertNoCaptureProfile(setOf(2))
    }

    @Test
    fun `a two-function composite never pairs across functions`() {
        // Function A: AC 0 + playback 1, no capture of its own. Function B: AC 2 + capture 3 + playback 4.
        val functionA = AnsweringRig.iad(0, 2) + AnsweringRig.ac2(0) +
            AnsweringRig.zeroAlt(1) + AnsweringRig.streamAlt(1, 1, 42, listOf(out1))
        val functionB = AnsweringRig.iad(2, 3) + AnsweringRig.ac2(2) +
            AnsweringRig.zeroAlt(3) + AnsweringRig.streamAlt(3, 1, 22, listOf(in81), channels = 4) +
            AnsweringRig.zeroAlt(4) + AnsweringRig.streamAlt(4, 1, 42, listOf(out1))
        val result = AnsweringRig.scan(functionA, functionB)
        assertEquals(
            "function A's playback must not take function B's capture stream",
            Unmet(AnsweringCondition.PARTNER), result.playback(1, 1).answering,
        )
        assertEquals(
            Source(3, 0x81, 1, listOf(CaptureAlt(1, 400, 16))),
            result.playback(4, 1).answering,
        )
        result.assertNoCaptureProfile(setOf(3))
    }

    private fun playbackOnlyConfig(value: Int) = AnsweringRig.config(
        value, AnsweringRig.iad(0, 2), AnsweringRig.ac2(0),
        AnsweringRig.zeroAlt(1) + AnsweringRig.streamAlt(1, 1, 42, listOf(out1)),
    )

    private fun captureOnlyConfig(value: Int, capture: Ep = in81) = AnsweringRig.config(
        value, AnsweringRig.iad(0, 3), AnsweringRig.ac2(0),
        AnsweringRig.zeroAlt(2) + AnsweringRig.streamAlt(2, 1, 22, listOf(capture), channels = 4),
    )

    private fun duplexConfig(value: Int) = AnsweringRig.config(
        value, AnsweringRig.iad(0, 3), AnsweringRig.ac2(0),
        AnsweringRig.zeroAlt(1) + AnsweringRig.streamAlt(1, 1, 42, listOf(out1)),
        AnsweringRig.zeroAlt(2) + AnsweringRig.streamAlt(2, 1, 22, listOf(in81), channels = 4),
    )

    @Test
    fun `a playback alt declared in one configuration never takes a capture stream of the other`() {
        val forward = AnsweringRig.scan(listOf(playbackOnlyConfig(1), captureOnlyConfig(2)))
        assertEquals(Unmet(AnsweringCondition.PARTNER), forward.playback(1, 1).answering)
        forward.assertNoCaptureProfile(setOf(2))
        val reverse = AnsweringRig.scan(listOf(captureOnlyConfig(1), playbackOnlyConfig(2)))
        assertEquals(Unmet(AnsweringCondition.PARTNER), reverse.playback(1, 1).answering)
    }

    @Test
    fun `a capture interface number reused across configurations does not borrow the other configuration's endpoint`() {
        val first = AnsweringRig.config(
            1, AnsweringRig.iad(0, 3), AnsweringRig.ac2(0),
            AnsweringRig.zeroAlt(1) + AnsweringRig.streamAlt(1, 1, 42, listOf(out1)),
            AnsweringRig.zeroAlt(2) + AnsweringRig.streamAlt(2, 1, 22, listOf(Ep(0x81, ISO_ASYNC_DATA_IN, 400, 1)), channels = 4),
        )
        val result = AnsweringRig.scan(listOf(first, captureOnlyConfig(2)))
        assertEquals(Unmet(AnsweringCondition.PARTNER), result.playback(1, 1).answering)
    }

    @Test
    fun `a playback alt declared in two configurations is unmet FUNCTION, whichever configuration holds the partner`() {
        val partnerFirst = AnsweringRig.scan(listOf(duplexConfig(1), playbackOnlyConfig(2)))
        assertEquals(Unmet(AnsweringCondition.FUNCTION), partnerFirst.playback(1, 1).answering)
        val partnerSecond = AnsweringRig.scan(listOf(playbackOnlyConfig(1), duplexConfig(2)))
        assertEquals(Unmet(AnsweringCondition.FUNCTION), partnerSecond.playback(1, 1).answering)
        val both = AnsweringRig.scan(listOf(duplexConfig(1), duplexConfig(2)))
        assertEquals(Unmet(AnsweringCondition.FUNCTION), both.playback(1, 1).answering)
    }

    @Test
    fun `a duplex alt declared in the second configuration only is read from that configuration`() {
        val result = AnsweringRig.scan(listOf(captureOnlyConfig(1, Ep(0x81, ISO_ASYNC_DATA_IN, 400, 1)), duplexConfig(2)))
        assertEquals(Source(2, 0x81, 1, listOf(CaptureAlt(1, 400, 16))), result.playback(1, 1).answering)
    }

    @Test
    fun `a UAC1 async OUT with no feedback endpoint and a capture interface has no witness`() {
        val result = AnsweringRig.scan(
            AnsweringRig.function(uac2 = false, withIad = false, captures = listOf(2 to in81)),
        )
        val profile = result.playback(1, 1)
        assertTrue(profile.isUac1)
        assertEquals(SyncType.ASYNCHRONOUS, profile.syncType)
        assertEquals(0, profile.feedbackEndpointAddress)
        assertNull(profile.answering)
        result.assertNoCaptureProfile(setOf(2))
    }

    @Test
    fun `a synchronous or adaptive UAC2 OUT has no witness`() {
        for ((name, attr) in listOf("synchronous" to ISO_SYNC_DATA, "adaptive" to ISO_ADAPTIVE_DATA)) {
            val result = AnsweringRig.scan(
                AnsweringRig.function(out = Ep(0x01, attr, 400, 1), captures = listOf(2 to in81)),
            )
            val profile = result.playback(1, 1)
            assertEquals(name, if (name == "synchronous") SyncType.SYNCHRONOUS else SyncType.ADAPTIVE, profile.syncType)
            assertNull("$name OUT must carry no witness", profile.answering)
        }
    }

    // assertNoCaptureProfile runs in every scenario above; this one pins the exact profile set of a duplex function
    // with two capture interfaces.
    @Test
    fun `no capture alt is a playback alt in a duplex function yields exactly the playback alts`() {
        val result = AnsweringRig.scan(AnsweringRig.function(captures = listOf(2 to in81, 3 to Ep(0x82, ISO_ASYNC_IMPLICIT_IN, 400, 1))))
        assertEquals(listOf(1 to 1), result.profiles.map { it.interfaceNumber to it.alternateSetting })
        result.assertNoCaptureProfile(setOf(2, 3))
    }

        @Test
    fun `a device with no Source scans identically with and without the capture interface`() {
        val umcWithCapture = AnsweringRig.scan(
            AnsweringRig.function(
                out = Ep(0x08, ISO_ASYNC_DATA, 400, 1), feedback = Ep(0x84, ISO_FEEDBACK, 4, 4),
                captures = listOf(2 to Ep(0x88, ISO_ASYNC_IMPLICIT_IN, 400, 1)),
            ),
        )
        val umcWithout = AnsweringRig.scan(
            AnsweringRig.function(out = Ep(0x08, ISO_ASYNC_DATA, 400, 1), feedback = Ep(0x84, ISO_FEEDBACK, 4, 4)),
        )
        // The scan log legitimately differs (a capture interface adds parse lines); every other field must not.
        assertEquals(umcWithout.copy(logLines = emptyList()), umcWithCapture.copy(logLines = emptyList()))
        val profile = umcWithCapture.playback(1, 1)
        assertNull(profile.answering)

        assertEquals(0x0200, umcWithCapture.audioSpecVersion)
        assertEquals(0, umcWithCapture.synchOverrideApplied)
        assertEquals(0, umcWithCapture.synchOverrideRejected)
    }

    @Test
    fun `a UAC1 and a synchronous device carry null and the same fields with or without a capture interface`() {
        val uac1With = AnsweringRig.scan(AnsweringRig.function(uac2 = false, withIad = false, captures = listOf(2 to in81)))
        val uac1Without = AnsweringRig.scan(AnsweringRig.function(uac2 = false, withIad = false))
        assertEquals(uac1Without.copy(logLines = emptyList()), uac1With.copy(logLines = emptyList()))

        val syncWith = AnsweringRig.scan(AnsweringRig.function(out = Ep(0x01, ISO_SYNC_DATA, 400, 1), captures = listOf(2 to in81)))
        val syncWithout = AnsweringRig.scan(AnsweringRig.function(out = Ep(0x01, ISO_SYNC_DATA, 400, 1)))
        assertEquals(syncWithout.copy(logLines = emptyList()), syncWith.copy(logLines = emptyList()))
        assertNull(syncWith.playback(1, 1).answering)
    }
}
