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

import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.coordinator.PlaybackCoordinator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Second Asking: a refusal of the interface select reaches the listener truthfully through BOTH humanizer tables
 * ([SessionCreationDispatcher.humanizeSessionError] and the coordinator's raw humanizer, driven through the public `addError`,
 * the pattern of ModulatedDsdErrorCopyTest). Each test carries TA1, TA2, TA3 per Doctrine/test_attestation_charter.md.
 * Errno numbers are the Linux values written out here, never read from the parser.
 */
class SetInterfaceRefusedHumanizeTest {

    private fun open(text: String) = "Native transport open failed: $text"
    private fun refusal(errno: Int) = open("setinterface_failed_errno=${errno}_attempts=5")

    private fun viaDispatcher(text: String): EngineError =
        SessionCreationDispatcher.humanizeSessionError(IllegalStateException(text))

    private fun viaCoordinator(text: String): EngineError =
        PlaybackCoordinator().apply { addError("IllegalStateException: $text") }.snapshot().errors.first()

    private val lost = "Connection to DAC lost"

    // TA1: for one TRANSIENT (71 EPROTO), one TIMEOUT (110) and one OTHER (22 EINVAL) refusal, BOTH tables return code TRANSPORT_ERROR ("E03") with a summary that starts with
    //      ErrorCode.SET_INTERFACE_REFUSED_SUMMARY, does not read "Connection to DAC lost", and keeps the raw refusal text in the detail.
    // TA2: a DAC that refused the stream is told "The Engine could not open the stream — playback stopped.", not that its cable or power was lost (which sends the listener hunting a fault that is not there).
    // TA3: Rite of the Second Asking I6 ("Connection to DAC lost" shown only for a device-gone errno); section 2 "Truthful message" (arm ahead of the generic open-failed arm, both tables);
    //      charter.B2 (errors named by code); the two-table parity law.
    @Test
    fun `a non-device-gone refusal is E03 in both tables`() {
        assertEquals("E03", ErrorCode.TRANSPORT_ERROR)
        for (errno in listOf(71, 110, 22)) {
            val raw = refusal(errno)
            val session = viaDispatcher(raw)
            assertEquals("dispatcher, errno $errno", ErrorCode.TRANSPORT_ERROR, session.code)
            assertTrue(session.summary, session.summary.startsWith(ErrorCode.SET_INTERFACE_REFUSED_SUMMARY))
            assertFalse(session.summary, session.summary.contains(lost))
            assertTrue(session.detail, session.detail.orEmpty().contains("setinterface_failed_errno=$errno"))

            val coordinated = viaCoordinator(raw)
            assertEquals("coordinator, errno $errno", ErrorCode.TRANSPORT_ERROR, coordinated.code)
            assertTrue(coordinated.summary, coordinated.summary.startsWith(ErrorCode.SET_INTERFACE_REFUSED_SUMMARY))
            assertFalse(coordinated.summary, coordinated.summary.contains(lost))
            assertTrue(coordinated.detail, coordinated.detail.orEmpty().contains("setinterface_failed_errno=$errno"))
        }
        assertFalse("the refusal summary is its own sentence, not the connection-lost one", ErrorCode.SET_INTERFACE_REFUSED_SUMMARY.contains(lost))
    }

    // TA1: for the bandwidth refusals ENOSPC 28 and ENOMEM 12 (now transient) and for EINVAL 22, BOTH tables return TRANSPORT_ERROR with a summary that starts with the literal
    //      "The Engine could not open the stream — playback stopped." (em dash U+2014), and ErrorCode.SET_INTERFACE_REFUSED_SUMMARY equals that literal; neither the old wording nor "Connection to DAC lost" appears.
    // TA2: a listener whose DAC refused the stream is told, in these words, that the Engine could not open it; the sentence blames neither the DAC nor the cable.
    // TA3: Rite of the Second Asking Amendment A2 (the new summary text, written out here, never read from the constant); A1; section 12 Proof; the two-table parity law.
    @Test
    fun `the refusal summary is the ruled sentence in both tables`() {
        val ruled = "The Engine could not open the stream — playback stopped."
        assertEquals(ruled, ErrorCode.SET_INTERFACE_REFUSED_SUMMARY)
        for (errno in listOf(28, 12, 22)) {
            val raw = refusal(errno)
            for ((table, e) in listOf("dispatcher" to viaDispatcher(raw), "coordinator" to viaCoordinator(raw))) {
                assertEquals("$table, errno $errno", ErrorCode.TRANSPORT_ERROR, e.code)
                assertTrue("$table, errno $errno: ${e.summary}", e.summary.startsWith(ruled))
                assertFalse("$table, errno $errno: ${e.summary}", e.summary.contains("did not accept"))
                assertFalse("$table, errno $errno: ${e.summary}", e.summary.contains(lost))
            }
        }
    }

    // TA1: for the device-gone refusals ENODEV 19, ENOENT 2, ESHUTDOWN 108, BOTH tables still return DAC_DISCONNECTED ("E01") with a summary that starts "Connection to DAC lost".
    // TA2: a DAC that was truly unplugged is still reported as lost; the new wording never hides a real disconnect.
    // TA3: Rite of the Second Asking I2 and I6 (device-gone stays E01 / DAC_DISCONNECTED).
    @Test
    fun `a device-gone refusal stays E01 connection lost in both tables`() {
        for (errno in listOf(19, 2, 108)) {
            val raw = refusal(errno)
            val session = viaDispatcher(raw)
            assertEquals("dispatcher, errno $errno", ErrorCode.DAC_DISCONNECTED, session.code)
            assertTrue(session.summary, session.summary.startsWith(lost))
            val coordinated = viaCoordinator(raw)
            assertEquals("coordinator, errno $errno", ErrorCode.DAC_DISCONNECTED, coordinated.code)
            assertTrue(coordinated.summary, coordinated.summary.startsWith(lost))
        }
    }

    // TA1: the other native open failures (reservoir_oom_capacity, dup_failed, worker_thread_failed, usb_claim) and a transport write failure still return DAC_DISCONNECTED with
    //      "Connection to DAC lost" in BOTH tables; a malformed refusal ("setinterface_failed_errno=abc_attempts=5") is not a refusal and also stays DAC_DISCONNECTED.
    // TA2: memory exhaustion and a real firmware drop are reported exactly as before this rite; only an interface-select refusal gained the new wording.
    // TA3: Rite of the Second Asking section 7 residuals (other open failures untouched, E01) and I6.
    @Test
    fun `other open failures are unchanged E01 in both tables`() {
        val others = listOf(
            open("reservoir_oom_capacity"),
            open("dup_failed"),
            open("worker_thread_failed"),
            open("usb_claim"),
            open("setinterface_failed_errno=abc_attempts=5"),
            "Native transport write failed: EPIPE",
        )
        for (raw in others) {
            val session = viaDispatcher(raw)
            assertEquals("dispatcher: $raw", ErrorCode.DAC_DISCONNECTED, session.code)
            assertTrue(session.summary, session.summary.startsWith(lost))
            val coordinated = viaCoordinator(raw)
            assertEquals("coordinator: $raw", ErrorCode.DAC_DISCONNECTED, coordinated.code)
            assertTrue(coordinated.summary, coordinated.summary.startsWith(lost))
        }
    }

    // TA1: the under-one-frame refusal ("Native transport open failed: max_packet_size_below_one_frame") is still TRANSPORT_ERROR with the TRANSPORT_PACKET_BELOW_FRAME_SUMMARY in both
    //      tables, and a text carrying BOTH that marker and a device-gone refusal still takes the packet-capacity arm (the new arm did not move above it).
    // TA2: a DAC whose endpoint cannot carry one frame is still told so, not that it refused the stream.
    // TA3: Rite of the Shaped Bit native fixup (TRANSPORT_PACKET_BELOW_FRAME_MARKER arm unchanged); I6.
    @Test
    fun `the packet-below-frame arm is unchanged`() {
        val raw = open(ErrorCode.TRANSPORT_PACKET_BELOW_FRAME_MARKER)
        for (e in listOf(viaDispatcher(raw), viaCoordinator(raw))) {
            assertEquals(ErrorCode.TRANSPORT_ERROR, e.code)
            assertTrue(e.summary, e.summary.startsWith(ErrorCode.TRANSPORT_PACKET_BELOW_FRAME_SUMMARY))
            assertFalse(e.summary, e.summary.startsWith(ErrorCode.SET_INTERFACE_REFUSED_SUMMARY))
        }
        val both = open("${ErrorCode.TRANSPORT_PACKET_BELOW_FRAME_MARKER} setinterface_failed_errno=19_attempts=1")
        for (e in listOf(viaDispatcher(both), viaCoordinator(both))) {
            assertEquals(ErrorCode.TRANSPORT_ERROR, e.code)
            assertTrue(e.summary, e.summary.startsWith(ErrorCode.TRANSPORT_PACKET_BELOW_FRAME_SUMMARY))
        }
    }

    // TA1: the refusal arm sits ahead of the generic open-failed arm: an ordinary open failure without a refusal ("usb_claim") reads connection-lost while the same wrapper with a refusal
    //      reads E03, so the two outcomes differ on the refusal alone; and the summary the refusal arm produces differs from the one the generic arm produces.
    // TA2: the only thing that changes the wording is the DAC's own refusal; nothing else about the failure text moves the listener's message.
    // TA3: Rite of the Second Asking section 2 ("AHEAD of the generic open-failed arm"); the Shaped Bit mutation mf7 precedent (arm order).
    @Test
    fun `the refusal alone moves the wording`() {
        val plain = open("usb_claim")
        val refused = open("usb_claim setinterface_failed_errno=71_attempts=5")
        assertEquals(ErrorCode.DAC_DISCONNECTED, viaDispatcher(plain).code)
        assertEquals(ErrorCode.TRANSPORT_ERROR, viaDispatcher(refused).code)
        assertEquals(ErrorCode.DAC_DISCONNECTED, viaCoordinator(plain).code)
        assertEquals(ErrorCode.TRANSPORT_ERROR, viaCoordinator(refused).code)
        assertTrue(viaDispatcher(plain).summary != viaDispatcher(refused).summary)
    }
}
