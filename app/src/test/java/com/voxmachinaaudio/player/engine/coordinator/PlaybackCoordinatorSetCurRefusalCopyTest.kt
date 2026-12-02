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

package com.voxmachinaaudio.player.engine.coordinator

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.boundProfileDisagreement
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.SetCurRefusalCopy
import com.voxmachinaaudio.player.engine.session.SetCurRefusalKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Reported Rate (G1), proof artifact (iii) — the SLM→Coordinator chain fed the
 * production-shaped raw string: `PacedStreamingSession`'s catch site renders
 * `"${e.javaClass.simpleName}: ${e.message}"`, so every raw string here begins
 * `"IllegalStateException: "` and the kind marker sits BEHIND that prefix. The decode must
 * be `contains` (INV-RR-1.4); a `startsWith` decode fails every cell below.
 *
 * Campaign document: `memory/completed/campaign_rite_of_the_reported_rate.md` (the INV-RR ids
 * cited in the TA3 lines are its §6 invariants).
 *
 * Driven through the public `addError(raw)` entry so the humanizer runs exactly as the
 * session-terminated route runs it (private `humanizeRawError` is not called directly).
 */
class PlaybackCoordinatorSetCurRefusalCopyTest {

    private fun humanize(raw: String) =
        PlaybackCoordinator().apply { addError(raw) }.snapshot().errors.first()

    private fun production(message: String) = "IllegalStateException: $message"

    /**
     * TA1: feeds the humanizer (via `addError`) the production-shaped raw string for a UAC1
     *   NO_RESPONSE refusal; asserts the summary is SUMMARY_NO_RESPONSE + " [E06]", the code is
     *   SET_CUR_REJECTED and the detail is the raw string.
     * TA2: when a USB DAC (or the bridge in front of it) never answers the sample rate request,
     *   the error banner reads "The USB device did not answer the sample rate request [E06]" and
     *   the expanded detail carries the full raw message.
     * TA3: INV-RR-1.4 (three summaries, none naming a downstream DAC; E06 unchanged; decode by
     *   `contains` behind the exception-class prefix).
     */
    @Test
    fun `UAC1 no-response raw - the device did not answer, E06, detail is the raw`() {
        val raw = production(SetCurRefusalCopy.rawMessage(SetCurRefusalKind.NO_RESPONSE, 44_100, null, "endpoint=0x1 rc=0"))
        val e = humanize(raw)
        assertEquals("${SetCurRefusalCopy.SUMMARY_NO_RESPONSE} [E06]", e.summary)
        assertEquals(ErrorCode.SET_CUR_REJECTED, e.code)
        assertEquals(raw, e.detail)
    }

    /**
     * TA1: feeds the humanizer the production-shaped raw string for a UAC1 TRANSFER_REFUSED refusal;
     *   asserts SUMMARY_REFUSED + " [E06]" and the SET_CUR_REJECTED code.
     * TA2: when the USB device fails the rate request promptly, the banner reads "The USB
     *   device refused the sample rate request [E06]".
     * TA3: INV-RR-1.4 (copy truth; E06 unchanged).
     */
    @Test
    fun `UAC1 refused raw - the device refused, E06`() {
        val raw = production(SetCurRefusalCopy.rawMessage(SetCurRefusalKind.TRANSFER_REFUSED, 44_100, null, "endpoint=0x1 rc=-1"))
        val e = humanize(raw)
        assertEquals("${SetCurRefusalCopy.SUMMARY_REFUSED} [E06]", e.summary)
        assertEquals(ErrorCode.SET_CUR_REJECTED, e.code)
    }

    /**
     * TA1: feeds the humanizer the production-shaped raw string for a UAC1 REPORTED_DIFFERENT_RATE
     *   refusal (requested 44100, reported 48000); asserts SUMMARY_REPORTED_DIFFERENT_RATE +
     *   " [E06]" and that the detail contains both rates.
     * TA2: when the USB device answers with another sample rate, the banner reads "The USB
     *   device reported a different sample rate than requested [E06]" and the expanded detail
     *   states the rate requested and the rate reported.
     * TA3: INV-RR-1.4 and INV-RR-1.1 (a plausible mismatch stays a refusal, never a warning).
     */
    @Test
    fun `UAC1 reported-different-rate raw - the device reported a different rate, E06 - detail carries both rates`() {
        val raw = production(SetCurRefusalCopy.rawMessage(SetCurRefusalKind.REPORTED_DIFFERENT_RATE, 44_100, 48_000, "endpoint=0x1 rc=3"))
        val e = humanize(raw)
        assertEquals("${SetCurRefusalCopy.SUMMARY_REPORTED_DIFFERENT_RATE} [E06]", e.summary)
        assertTrue(e.detail!!.contains("requested 44100 Hz"))
        assertTrue(e.detail!!.contains("USB device reports 48000 Hz"))
    }

    /**
     * TA1: feeds the humanizer the three UAC2 throw-site raw shapes (REQUIRED rejected, fallback
     *   STALL, readback mismatch), each carrying a kind marker behind the exception prefix;
     *   asserts the REFUSED, REFUSED and REPORTED_DIFFERENT_RATE summaries. The fallback fixture
     *   mirrors the production wording ("on fallback-path USB device").
     * TA2: a UAC2 DAC's refusal reaches the listener as the same truthful sentence as a UAC1
     *   DAC's, never a fourth wording.
     * TA3: INV-RR-1.4 (reached from the UAC1 sites AND the three UAC2 throw sites).
     */
    @Test
    fun `UAC2 throw sites - the three kind-marked raw shapes reach the same three summaries`() {
        val required = production("SET_CUR failed ${SetCurRefusalKind.TRANSFER_REFUSED.marker} — REQUIRED behavior, rejected by the USB device (rc=-1) at 96000 Hz")
        val fallback = production("SET_CUR failed ${SetCurRefusalKind.TRANSFER_REFUSED.marker} on fallback-path USB device (rc=-1) — rate 96000 Hz unverified (baseline=48000 Hz)")
        val mismatch = production("SET_CUR failed ${SetCurRefusalKind.REPORTED_DIFFERENT_RATE.marker} — clock readback mismatch: requested 192000 Hz, USB device reports 48000 Hz")
        assertEquals("${SetCurRefusalCopy.SUMMARY_REFUSED} [E06]", humanize(required).summary)
        assertEquals("${SetCurRefusalCopy.SUMMARY_REFUSED} [E06]", humanize(fallback).summary)
        assertEquals("${SetCurRefusalCopy.SUMMARY_REPORTED_DIFFERENT_RATE} [E06]", humanize(mismatch).summary)
    }

    /**
     * TA1: feeds the humanizer a raw string containing "SET_CUR failed" but no kind marker;
     *   asserts SUMMARY_LEGACY + " [E06]" and the SET_CUR_REJECTED code.
     * TA2: a refusal text without its bracketed reason still shows the listener the pre-rite
     *   banner ("DAC rejected the sample rate configuration [E06]") -- no new string appears.
     * TA3: INV-RR-1.4 (no fourth user-visible string; the retained pre-rite summary answers a
     *   marker-less raw).
     */
    @Test
    fun `legacy kind-less raw keeps the pre-rite summary verbatim - no fourth string`() {
        val e = humanize(production("SET_CUR failed — readback mismatch: requested=96000 readback=48000 (endpoint=0x1)"))
        assertEquals("${SetCurRefusalCopy.SUMMARY_LEGACY} [E06]", e.summary)
        assertEquals(ErrorCode.SET_CUR_REJECTED, e.code)
    }

    /**
     * TA1: asserts none of the three new summaries contains "DAC" and each contains "sample rate".
     * TA2: the listener is never told that "the DAC" refused when the Engine addressed a bridge
     *   (USB-to-optical) in front of it, and always told which request failed.
     * TA3: INV-RR-1.4 (none names a downstream DAC).
     */
    @Test
    fun `none of the three summaries names a downstream DAC`() {
        for (s in listOf(SetCurRefusalCopy.SUMMARY_NO_RESPONSE, SetCurRefusalCopy.SUMMARY_REFUSED, SetCurRefusalCopy.SUMMARY_REPORTED_DIFFERENT_RATE)) {
            assertFalse("summary must not blame a DAC the Engine did not address: '$s'", s.contains("DAC"))
            assertTrue("the summary must still name the sample rate", s.contains("sample rate"))
        }
    }

    /**
     * TA1: composes `rawMessage` for each refusal kind and asserts it contains the RAW_FRAGMENT
     *   and the kind marker and is accepted by `matches`.
     * TA2: every refusal reaches the E06 banner on every route; none is silently dropped to
     *   the generic "Playback error".
     * TA3: INV-RR-1.4 (raw strings still contain "SET_CUR failed"; both humanizers key on it).
     */
    @Test
    fun `every raw message still contains the SET_CUR failed fragment both humanizers key on`() {
        for (k in SetCurRefusalKind.values()) {
            val raw = SetCurRefusalCopy.rawMessage(k, 44_100, 48_000, "x")
            assertTrue(raw.contains(SetCurRefusalCopy.RAW_FRAGMENT))
            assertTrue(raw.contains(k.marker))
            assertTrue(SetCurRefusalCopy.matches(raw))
        }
    }

    /**
     * TA1: builds the raw string the session's bound-versus-selected check throws
     *   (`boundProfileDisagreement` over a profile on interface 2, alt 1, endpoint 0x01 and a spec
     *   naming alt 1, endpoint 0x02) behind the production `"IllegalStateException: "` prefix; it
     *   carries neither the "SET_CUR failed" fragment nor a kind marker. Feeds it to the humanizer
     *   and asserts the PLAYBACK_ERROR code, the summary "Playback error [E07]" and the raw as detail.
     * TA2: when the Engine binds a stream interface other than the one it selected, the listener sees the generic
     *   "Playback error" banner with its detail, never an E06 sample-rate banner.
     * TA3: INV-RR-1.4 (no new user-visible string; a raw string the shared summary does not
     *   match falls to the existing E07 with `detail = raw`) and INV-RR-3.2
     *   (`memory/completed/campaign_rite_of_the_reported_rate.md:153`): the G3 assertion's message
     *   takes this fallthrough, which `PacedStreamingSessionRefusedChainTest` drives from the
     *   session end.
     */
    @Test
    fun `a raw string with neither the SET_CUR fragment nor a kind marker falls to the generic E07 with its detail`() {
        val bound = DescriptorProfile(
            interfaceNumber = 2, alternateSetting = 1, endpointAddress = 0x01, feedbackEndpointAddress = 0,
            syncType = SyncType.ASYNCHRONOUS, channelCount = 2, subslotSize = 3, bitResolution = 24,
            maxPacketSize = 294, sampleRates = setOf(44_100),
        )
        val selected = StreamSpec(
            sampleRateHz = 44_100, channelCount = 2, subslotSize = 3, bitResolution = 24,
            payloadFormat = PayloadFormat.S24_3LE, endpointAddress = 0x02, feedbackEndpointAddress = 0,
            syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 294, alternateSetting = 1,
        )
        val raw = production(checkNotNull(boundProfileDisagreement(bound, selected)))
        assertEquals(
            "IllegalStateException: Bound profile is not the selected one: " +
                "bound iface 2 alt 1 endpoint 0x01, selected alt 1 endpoint 0x02",
            raw,
        )
        val e = humanize(raw)
        assertEquals(ErrorCode.PLAYBACK_ERROR, e.code)
        assertEquals("Playback error [E07]", e.summary)
        assertEquals(raw, e.detail)
    }

    /**
     * TA1: asserts each of the three summary constants EQUALS a string literal written out here,
     *   byte for byte.
     * TA2: every refusal that carries its bracketed reason reads, in the E06 banner, as exactly one of three fixed sentences --
     *   "The USB device did not answer the sample rate request", "...refused the sample rate
     *   request", "...reported a different sample rate than requested" -- word for word.
     * TA3: INV-RR-1.4 (three summaries only) and the voice-by-text-role law for user-facing copy
     *   (`registry.V1`, the role rule; `registry.V2`, the legibility guard).
     */
    @Test
    fun `the three summaries are pinned as literals - locked copy cannot drift silently`() {
        assertEquals("The USB device did not answer the sample rate request", SetCurRefusalCopy.SUMMARY_NO_RESPONSE)
        assertEquals("The USB device refused the sample rate request", SetCurRefusalCopy.SUMMARY_REFUSED)
        assertEquals(
            "The USB device reported a different sample rate than requested",
            SetCurRefusalCopy.SUMMARY_REPORTED_DIFFERENT_RATE,
        )
    }
}
