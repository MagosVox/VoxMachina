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

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.UsbIsoMath
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.coordinator.PlaybackCoordinator
import com.voxmachinaaudio.player.engine.regime.TrackRejectionReason
import com.voxmachinaaudio.player.ui.components.ModulatedDsdCopy
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit G0 - the two new error codes and both humanizer tables.
 *
 *  - E17 (runtime): the stalled-stream marker (cause-neutral), decoded by `contains` in BOTH tables
 *    ([SessionCreationDispatcher.humanizeSessionError] and the coordinator's raw humanizer),
 *    checked BEFORE the E02 "starvation" arm.
 *  - E36 (track rejection): [TrackRejectionReason.MODULATED_DSD_UNDELIVERABLE] ->
 *    [SessionCreationDispatcher.humanizeRejection] -> coordinator skip-code inference.
 *
 * The copy is final at Gate 3 (elevated register); these tests pin CODES and routing, and of the wording only
 * the one substring the skip inference keys on, the recourse and why of the halt recap, and the absence of blame.
 */
class ModulatedDsdErrorCopyTest {

    private fun meta(): SourceMetadata = SourceMetadata(
        codec = "FLAC",
        codecClass = CodecClass.LOSSLESS,
        sampleRateHz = 48000,
        bitDepth = 24,
        channelCount = 2,
        durationMs = 60_000L,
        decoderPath = DecoderPath.SOFTWARE_FLAC,
        bitrateKbps = null,
    )

    /**
     * TA1 (what tested): a session error whose message contains the modulator-stall marker AND the
     *   word "starvation" maps to E17 (not E02) through [SessionCreationDispatcher.humanizeSessionError];
     *   a plain "Decoder starvation" message still maps to E02 (FILE_UNREADABLE).
     *
     * TA2 (user-observable): a stalled modulator is reported as a modulator stall, never as an
     *   unreadable file; the file-starvation report for ordinary playback is unchanged.
     *
     * TA3 (semantics): `charter.B2` (errors named by code, never substring luck) and invariant I9
     *   (the existing E02 arm is behaviourally unmoved).
     */
    @Test
    fun `session table - stall marker routes to E17 ahead of starvation, plain starvation stays E02`() {
        val stall = IllegalStateException("${ErrorCode.MODULATED_STALL_MARKER}: block starvation for 2.0s")
        val e17 = SessionCreationDispatcher.humanizeSessionError(stall)
        assertEquals(ErrorCode.MODULATED_STALL, e17.code)
        assertTrue(e17.summary.contains("[E17]") || e17.summary.contains(ErrorCode.MODULATED_STALL))
        // CAUSE-NEUTRAL: the stall voice says the stream stalled, never that the modulator is why.
        assertFalse(e17.summary.contains("modulator", ignoreCase = true))

        val plain = SessionCreationDispatcher.humanizeSessionError(
            IllegalStateException("Decoder starvation: no frames for 5.0s"),
        )
        assertEquals(ErrorCode.FILE_UNREADABLE, plain.code)
    }

    /**
     * TA1 (what tested): the coordinator's raw-string humanizer (driven through the public
     *   `addError`) assigns E17 to a production-shaped raw string behind the exception-class prefix
     *   that also contains "starvation", and E02 to the plain starvation string.
     *
     * TA2 (user-observable): the error banner for a stalled modulator carries [E17] on the
     *   session-terminated route exactly as on the dispatcher route; no divergence between the two
     *   routes.
     *
     * TA3 (semantics): `charter.B2`; the two-table parity law of the Reported Rate (one fact, both
     *   humanizers).
     */
    @Test
    fun `coordinator table - stall marker routes to E17 ahead of starvation, plain starvation stays E02`() {
        val c1 = PlaybackCoordinator().apply {
            addError("IllegalStateException: ${ErrorCode.MODULATED_STALL_MARKER}: block starvation for 2.0s")
        }
        val e17 = c1.snapshot().errors.first()
        assertEquals(ErrorCode.MODULATED_STALL, e17.code)
        assertTrue(e17.summary.contains("[E17]"))
        assertFalse(e17.summary.contains("modulator", ignoreCase = true))

        val c2 = PlaybackCoordinator().apply { addError("IllegalStateException: Decoder starvation: no frames for 5.0s") }
        assertEquals(ErrorCode.FILE_UNREADABLE, c2.snapshot().errors.first().code)
    }

    /**
     * TA1 (what tested): the transport's under-one-frame refusal ("Native transport open failed:
     *   max_packet_size_below_one_frame", the raw text `NativeUsbByteSink` throws) is typed E03 with the summary
     *   "Transport error - the DAC's packet capacity, as the Engine reads it, is smaller than one audio frame of
     *   this format" through BOTH humanizer tables (the dispatcher's `humanizeSessionError` and the coordinator's
     *   `addError`), the raw text kept as the detail on the coordinator route; an ordinary open failure
     *   ("Native transport open failed: usb_claim") still reads "Connection to DAC lost" (E01) on both; and the
     *   shared marker constant is the exact string the C++ transport sets as its `g_last_error` (source pin).
     * TA2 (user-observable): a DAC whose endpoint cannot carry one frame of the track's format is told as a
     *   transport capacity limit, not as a lost connection (which reads as a cable or power fault).
     * TA3 (semantics): `charter.B2` (errors named by code, never substring luck) and the two-table parity law of
     *   the Reported Rate (one fact, both humanizers); the arm is checked AHEAD of the open-failed arm.
     *   Mutation mf7 (the new arm moved below the open-failed arm) -> this test fails.
     */
    @Test
    fun `both tables type the under-one-frame refusal E03 ahead of the connection-lost arm`() {
        val raw = "Native transport open failed: ${ErrorCode.TRANSPORT_PACKET_BELOW_FRAME_MARKER}"
        val summary = "Transport error \u2014 the DAC's packet capacity, as the Engine reads it, is smaller than one audio frame of this format"

        val session = SessionCreationDispatcher.humanizeSessionError(IllegalStateException(raw))
        assertEquals(ErrorCode.TRANSPORT_ERROR, session.code)
        assertEquals("E03", session.code)
        assertEquals(summary, ErrorCode.TRANSPORT_PACKET_BELOW_FRAME_SUMMARY)
        assertTrue(session.summary, session.summary.startsWith(summary))
        assertTrue(session.detail, session.detail.orEmpty().contains(ErrorCode.TRANSPORT_PACKET_BELOW_FRAME_MARKER))

        val coordinated = PlaybackCoordinator().apply { addError("IllegalStateException: $raw") }.snapshot().errors.first()
        assertEquals(ErrorCode.TRANSPORT_ERROR, coordinated.code)
        assertTrue(coordinated.summary, coordinated.summary.startsWith(summary))
        assertTrue(coordinated.detail, coordinated.detail.orEmpty().contains(ErrorCode.TRANSPORT_PACKET_BELOW_FRAME_MARKER))

        val other = "Native transport open failed: usb_claim"
        assertEquals(
            ErrorCode.DAC_DISCONNECTED,
            SessionCreationDispatcher.humanizeSessionError(IllegalStateException(other)).code,
        )
        assertEquals(
            ErrorCode.DAC_DISCONNECTED,
            PlaybackCoordinator().apply { addError("IllegalStateException: $other") }.snapshot().errors.first().code,
        )

        val transport = com.voxmachinaaudio.player.doctrine.ShapedBitSources.native("usb_iso_transport.cpp")
        assertTrue(
            "the C++ refusal text and the Kotlin marker are the same string",
            transport.contains("g_last_error = \"${ErrorCode.TRANSPORT_PACKET_BELOW_FRAME_MARKER}\""),
        )
    }

    /** The four creed refusals (G0's undeliverable + Gate 2-A's three admission reasons): all are E36. */
    private val modulatedReasons = setOf(
        TrackRejectionReason.MODULATED_DSD_UNDELIVERABLE,
        TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT,
        TrackRejectionReason.MODULATED_DSD_SOURCE_RATE_FAMILY,
        TrackRejectionReason.MODULATED_DSD_OVERSAMPLING_FLOOR,
    )

    /** The refusals a different DSD rate can cure: only these two details carry the rate pointer. */
    private val rateCuredReasons = setOf(
        TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT,
        TrackRejectionReason.MODULATED_DSD_OVERSAMPLING_FLOOR,
    )

    /**
     * TA1 (what tested): [SessionCreationDispatcher.humanizeRejection] for EACH of the four creed
     *   refusals returns a "Track skipped" message carrying the "DSD Modulated policy" key phrase
     *   ([ErrorCode.MODULATED_POLICY_PHRASE], final wording at Gate 3);
     *   fed to the coordinator via `addError` each is assigned E36 ([ErrorCode.SKIP_MODULATED_DSD]),
     *   which is inside the track-rejection range; and no OTHER rejection message is claimed by E36.
     *   Updated at Gate 2-A (was: only MODULATED_DSD_UNDELIVERABLE; the three new reasons are the
     *   real admission's named causes and share the code).
     *
     * TA2 (user-observable): a source the creed cannot carry is skipped by name with its own code,
     *   whichever of the four causes applies, and no other skipped track is relabelled by the new code.
     *
     * TA3 (semantics): `charter.B2` / `charter.VI.1` (typed refusal, no silent fallback); the
     *   register range E20-E39 for track rejections.
     */
    @Test
    fun `rejection - undeliverable source is skipped as E36 and no sibling is claimed`() {
        for (reason in modulatedReasons) {
            val msg = SessionCreationDispatcher.humanizeRejection(reason, meta(), "pcm.flac")
            assertTrue("$reason: Track skipped", msg.contains("Track skipped"))
            assertTrue("$reason: key phrase", msg.contains(ErrorCode.MODULATED_POLICY_PHRASE))
            val e = PlaybackCoordinator().apply { addError(msg) }.snapshot().errors.first()
            assertEquals("$reason", ErrorCode.SKIP_MODULATED_DSD, e.code)
        }
        assertTrue(ErrorCode.isTrackRejection(ErrorCode.SKIP_MODULATED_DSD))

        for (reason in TrackRejectionReason.values()) {
            if (reason in modulatedReasons) continue
            val other = SessionCreationDispatcher.humanizeRejection(reason, meta(), "x.flac")
            assertFalse(
                "reason $reason must not be claimed by E36",
                PlaybackCoordinator().apply { addError(other) }.snapshot().errors.first().code ==
                    ErrorCode.SKIP_MODULATED_DSD,
            )
        }
    }

    /**
     * TA1 (what tested): The TYPED door [SessionCreationDispatcher.rejectionErrorCode] returns
     *   E36 for exactly the four creed reasons and null for every other [TrackRejectionReason];
     *   [SessionCreationDispatcher.rejectionEngineError] returns an [EngineError] with code E36,
     *   a summary ending in " [E36]" and, as detail, one full sentence (it contains a space, ends with a
     *   full stop, is not the enum name, and carries none of the internal words "regime", "alt",
     *   "OSR", "family" or the policy's identifier) for each creed reason, and null for a non-creed
     *   reason. The SOURCE-RATE-FAMILY copy names the source rate in the format line's kHz convention
     *   (32 kHz), and the OSR-floor copy is worded over the rate IN USE (the store may be unset).
     * TA2 (user-observable): The skip banner names the creed refusal by code and, for a rate the unit
     *   cannot convert, by the rate; the expanded detail the listener opens reads as a sentence, never
     *   as a raw identifier; the code never depends on the English of the copy (the typed door is
     *   keyed on the reason, so a copy edit cannot change the code).
     * TA3 (semantics): `charter.B2` (errors named by code, never substring luck); the typed-door
     *   precedent `QueueEventBridge.dsdRefusalErrorCode` (E35 keyed on the reason) and the typed-door
     *   law of the sibling doors (`userVisibleCopy()`, never an enum name, at `QueueEventBridge`
     *   :2021-2024 / :2124-2127).
     */
    @Test
    fun `typed door - the four creed reasons are E36 by reason and no other reason is`() {
        for (reason in TrackRejectionReason.values()) {
            val code = SessionCreationDispatcher.rejectionErrorCode(reason)
            val engineError = SessionCreationDispatcher.rejectionEngineError(reason, meta(), "x.flac", id = 7L)
            if (reason in modulatedReasons) {
                assertEquals("$reason", ErrorCode.SKIP_MODULATED_DSD, code)
                assertNotNull(engineError)
                assertEquals(ErrorCode.SKIP_MODULATED_DSD, engineError!!.code)
                assertTrue(engineError.summary.endsWith("[${ErrorCode.SKIP_MODULATED_DSD}]"))
                val detail = engineError.detail!!
                assertNotEquals("$reason", reason.name, detail)
                assertFalse("$reason: detail must not contain the enum name: $detail", detail.contains(reason.name))
                assertTrue("$reason: detail is a sentence: $detail", detail.contains(' ') && detail.endsWith("."))
                for (internalWord in listOf("regime", " alt ", "osr", "family", "modulated_dsd")) {
                    assertFalse("$reason: internal word '$internalWord' in: $detail", detail.lowercase().contains(internalWord))
                }
            } else if (reason.name.startsWith("WIDE_")) {
                // G2: the three Wide refusals have their own typed codes (E37-E39), proved in WideTypedRefusalsTest; none is E36.
                assertNotEquals("$reason", ErrorCode.SKIP_MODULATED_DSD, code)
            } else {
                assertNull("$reason", code)
                assertNull("$reason", engineError)
            }
        }
        val rate = SessionCreationDispatcher.humanizeRejection(
            TrackRejectionReason.MODULATED_DSD_SOURCE_RATE_FAMILY, meta().copy(sampleRateHz = 32_000), "x.flac",
        )
        assertTrue("the source rate in the format line's kHz convention: $rate", rate.contains("32 kHz"))
        assertFalse("no raw Hz in the sentence: $rate", rate.contains("32000"))
        val floor = SessionCreationDispatcher.humanizeRejection(
            TrackRejectionReason.MODULATED_DSD_OVERSAMPLING_FLOOR, meta().copy(sampleRateHz = 44_100), "x.flac",
        )
        assertTrue("kHz spelled as the format line spells it (three decimals, trailing zeros trimmed): $floor", floor.contains("44.1 kHz"))
        assertTrue("worded over the rate IN USE, never 'chosen' (the store may be unset): $floor", floor.contains("The DSD rate in use"))
        assertFalse(floor.contains("chosen"))
    }


    /**
     * TA1 (what tested): every creed refusal line from [SessionCreationDispatcher.humanizeRejection] carries
     *   [ErrorCode.MODULATED_POLICY_PHRASE] (composed from the creed's one name; the single-spelling pin is
     *   `ModulatedDsdCopyTest`); the untyped fallback string the dispatcher raises when a launch's
     *   metadata is gone ("Track skipped - name - The <phrase> cannot carry this source") is assigned E36 by
     *   the coordinator's substring arm - the arm is LIVE, which is why it is not retired; no creed line or
     *   detail blames the device or the phone, claims an audible effect, or asks the listener for anything;
     *   and the four detail sentences name the policy (three by its phrase, the floor sentence by the chosen
     *   rate) and the recourse where one exists.
     * TA2 (user-observable): The skip names the policy by the same words the picker uses; a listener reading
     *   the card is told what the policy does and what rate or policy would let the track play, and is never
     *   told the DAC or the phone is at fault. The rate pointer, where one is given, reads literally "The rate
     *   is set under the Sacred Paths in Settings." - the heading the Settings list actually carries.
     * TA3 (semantics): ITEM 8 (final copy in elevated register, `registry.V`), the standing rules against
     *   hardware blame and audibility claims, and the two-table parity law (one phrase, both routes); the
     *   pointer wording follows the Rite of the Parted Ways (`campaign_rite_of_the_parted_ways.md`, §B1: the
     *   Wide / Source Matching / Bit Perfect / Modulated rows sit under "The Sacred Paths"; the pointer is
     *   spelled as a literal here, never read from `SessionCreationDispatcher.RATE_SET_POINTER`).
     */
    @Test
    fun `final copy - one phrase on every route, the untyped arm is live, nothing blames or claims`() {
        // The rate pointer closes only the two details a different DSD rate can cure (the DAC arm and the
        // oversampling-floor arm); the stereo-only and source-rate-family refusals are cured by no rate.
        assertEquals("DSD Modulated policy", ErrorCode.MODULATED_POLICY_PHRASE)
        for (reason in modulatedReasons) {
            val line = SessionCreationDispatcher.humanizeRejection(reason, meta(), "pcm.flac")
            assertTrue("$reason: phrase in $line", line.contains(ErrorCode.MODULATED_POLICY_PHRASE))
            val detail = SessionCreationDispatcher.rejectionDetail(reason)
            for (banned in listOf("phone", "faulty", "broken", "defect", "audible", "sounds", "hear", "please", "you must")) {
                assertFalse("$reason line says '$banned'", line.lowercase().contains(banned))
                assertFalse("$reason detail says '$banned'", detail.lowercase().contains(banned))
            }
            assertFalse("$reason detail names the device as at fault", detail.lowercase().contains("your dac"))
            val pointer = "The rate is set under the Sacred Paths in Settings."
            if (reason in rateCuredReasons) {
                assertTrue("$reason detail ends with where the rate is set (a pointer, not an ask): $detail", detail.endsWith(pointer))
            } else {
                assertFalse("$reason: a rate pointer on a refusal no rate cures: $detail", detail.contains("The rate is set"))
            }
        }
        val fallback = "Track skipped \u2014 pcm.flac \u2014 The ${ErrorCode.MODULATED_POLICY_PHRASE} cannot carry this source"
        assertEquals(
            ErrorCode.SKIP_MODULATED_DSD,
            PlaybackCoordinator().apply { addError(fallback) }.snapshot().errors.first().code,
        )
        val noNative = SessionCreationDispatcher.rejectionDetail(TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT)
        assertTrue(noNative.contains("at or below the chosen DSD rate"))
        assertTrue(noNative.contains("never falls back to DoP or to PCM"))
        val floor = SessionCreationDispatcher.rejectionDetail(TrackRejectionReason.MODULATED_DSD_OVERSAMPLING_FLOOR)
        assertTrue(floor.contains("higher DSD rate"))
        assertTrue("worded over the rate in use: $floor", floor.contains("The DSD rate in use"))
        assertFalse(floor.contains("chosen"))
        val family = SessionCreationDispatcher.rejectionDetail(TrackRejectionReason.MODULATED_DSD_SOURCE_RATE_FAMILY)
        assertTrue(family.contains("44.1 kHz or 48 kHz"))
    }

    /**
     * TA1 (what tested): [SessionCreationDispatcher.sourceRateKhzLabel] prints three decimals with trailing
     *   zeros and the point trimmed: 44 100 -> "44.1 kHz", 22 050 -> "22.05 kHz", 11 025 -> "11.025 kHz",
     *   88 200 -> "88.2 kHz", 176 400 -> "176.4 kHz", 48 000 -> "48 kHz", 96 000 -> "96 kHz", 192 000 ->
     *   "192 kHz", 32 000 -> "32 kHz"; the source-rate-family sentence for a 22 050 Hz track names "22.05 kHz".
     *   (The Now Playing format line reads the same label; its pin is `ModulationStageDerivationTest`.)
     * TA2 (user-observable): A listener's 22.05 kHz or 11.025 kHz source is named by its true rate in the
     *   refusal sentence and in the format line, never rounded to "22.1" or "11.0".
     * TA3 (semantics): G3 coda (Linguistica P2-5: one decimal misprinted the half-rate families); the one
     *   spelling shared by the sentence and the readout.
     */
    @Test
    fun `source rates print as the format line spells them with no rounding`() {
        val expected = mapOf(
            44_100 to "44.1 kHz", 22_050 to "22.05 kHz", 11_025 to "11.025 kHz", 88_200 to "88.2 kHz",
            176_400 to "176.4 kHz", 48_000 to "48 kHz", 96_000 to "96 kHz", 192_000 to "192 kHz", 32_000 to "32 kHz",
        )
        for ((hz, label) in expected) assertEquals("$hz", label, SessionCreationDispatcher.sourceRateKhzLabel(hz))
        val family = SessionCreationDispatcher.humanizeRejection(
            TrackRejectionReason.MODULATED_DSD_SOURCE_RATE_FAMILY, meta().copy(sampleRateHz = 22_050), "x.flac",
        )
        assertTrue(family, family.contains("22.05 kHz"))
    }

    /**
     * TA1 (what tested): [com.voxmachinaaudio.player.engine.queue.MODULATED_DSD_HALT_RECAP] keeps the
     *   phrase "No compatible tracks" (the coordinator's E30 inference key), names the policy by
     *   [ErrorCode.MODULATED_POLICY_PHRASE], states WHY (each track was refused by the policy's own rules)
     *   and a RECOURSE (another policy lets playback proceed, as may a DSD rate the DAC and the tracks admit),
     *   ends "Playback halted.",
     *   and blames neither the device nor the phone; fed to the coordinator it is filed E30, not E36.
     * TA2 (user-observable): When every track is refused the halt tells the listener why it halted and what
     *   would let playback proceed.
     * TA3 (semantics): Linguistica P2-4 from Gate 2-B (why + recourse) and ITEM 8.
     */
    @Test
    fun `the halt recap states why and recourse and files as the exhausted halt`() {
        val recap = com.voxmachinaaudio.player.engine.queue.MODULATED_DSD_HALT_RECAP
        assertTrue(recap.contains("No compatible tracks"))
        assertTrue(recap.contains(ErrorCode.MODULATED_POLICY_PHRASE))
        assertTrue("why", recap.contains("refused by the policy's own rules"))
        assertTrue(
            "recourse (another policy lets playback proceed, as may a rate the DAC and tracks admit)",
            recap.contains("Another policy lets playback proceed, as may a DSD rate the DAC and the tracks admit"),
        )
        assertTrue(recap.endsWith("Playback halted."))
        for (banned in listOf("phone", "faulty", "broken", "please")) assertFalse(recap.lowercase().contains(banned))
        assertEquals(ErrorCode.SKIP_ALL_EXHAUSTED, PlaybackCoordinator().apply { addError(recap) }.snapshot().errors.first().code)
    }

    /**
     * TA1 (what tested): The admission floor [ModulatorUnsustainableAtAdmission] is discriminated by CLASS
     *   in the dispatcher's table and by its text in the coordinator's raw table, ahead of any marker
     *   match: both file it as E17 with the SAME floor summary ("Playback could not start: DSD128 cannot
     *   be sustained and no lower DSD rate is available."), naming the launched rate, carrying no
     *   telemetry (no load figure) and no device blame. The typed E18 / E19 errors carry no humanizer arm
     *   (they are confessed as `EngineError`s directly): a raw text shaped like their old markers is NOT
     *   claimed by either table.
     * TA2 (user-observable): A rate that cannot be sustained at the lowest step halts with one plain
     *   sentence naming the rate, whichever route reported it; the step-down and overload bubbles reach
     *   the listener only as the typed errors the Engine raises.
     * TA3 (semantics): The two-table parity law (one fact, both humanizers); `charter.B2`; Gate 2-B
     *   item 5 (b) and (e).
     */
    @Test
    fun `the admission floor is keyed by class in both tables and the old E18-E19 arms are gone`() {
        val rate = com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD128
        val admission = ModulatorUnsustainableAtAdmission(rate, 44_100, 1.23)

        val viaDispatcher = SessionCreationDispatcher.humanizeSessionError(admission)
        assertEquals(ErrorCode.MODULATED_STALL, viaDispatcher.code)
        assertEquals(
            com.voxmachinaaudio.player.engine.regime.modulatedAdmissionFloorSummary("DSD128") + " [E17]",
            viaDispatcher.summary,
        )
        assertFalse("no telemetry in the text", admission.message!!.contains("1.23"))
        assertFalse("no device blame", viaDispatcher.summary.contains("device", ignoreCase = true))

        val viaCoordinator = PlaybackCoordinator().apply {
            addError("ModulatorUnsustainableAtAdmission: ${admission.message}")
        }.snapshot().errors.first()
        assertEquals(ErrorCode.MODULATED_STALL, viaCoordinator.code)
        assertEquals(viaDispatcher.summary, viaCoordinator.summary)

        // The two typed confessions are never humanized from text: a string shaped like an old marker is no E18/E19.
        val stepped = com.voxmachinaaudio.player.engine.regime
            .modulatorSteppedDownError(com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD256, rate)
        val overload = com.voxmachinaaudio.player.engine.regime.modulatorOverloadError()
        assertEquals(ErrorCode.MODULATOR_STEPPED_DOWN, stepped.code)
        assertEquals(ErrorCode.MODULATOR_OVERLOAD, overload.code)
        for (detail in listOf(stepped.detail, overload.detail)) {
            val code = SessionCreationDispatcher.humanizeSessionError(IllegalStateException(detail)).code
            assertNotEquals(ErrorCode.MODULATOR_STEPPED_DOWN, code)
            assertNotEquals(ErrorCode.MODULATOR_OVERLOAD, code)
        }
        assertEquals(
            ErrorCode.MODULATED_STALL,
            PlaybackCoordinator().apply {
                addError("IllegalStateException: ${ErrorCode.MODULATED_STALL_MARKER}: no modulated DSD for 5.0s")
            }.snapshot().errors.first().code,
        )
    }

    /**
     * TA1 (what tested): the Gate 2-B runtime confessions in their final words. E18 states that the rate the
     *   listener selected is KEPT (the cap is the Engine's, never a rewrite), carries the code last, and its
     *   detail reads "from DSD256 to DSD128" (no ASCII arrow); E19 says the modulator "exceeded its stable
     *   range" and was reset (no "loop", no "|v|"); all THREE E40 arms say playback "ran short of audio" (never
     *   "starv-"), the uncertain arm names the policy and names no cause and says the rate is unchanged, the
     *   floor arm names the rate, and the policy-left arm (seal fixup: a certain cost starvation on a session whose
     *   creed has since been left) names the rate and the policy, says the policy has since been changed and the
     *   rate is unchanged for the rest of this track, and claims neither that the cause is unknown nor that no
     *   lower rate exists; none blames the device or the phone and none asks anything.
     * TA2 (user-observable): The bubble that follows a step-down tells the listener their selection stands;
     *   the overload and short-of-audio bubbles speak plainly, without the modulator's internals; a listener who
     *   changed policy mid-track and then meets a short-of-audio bubble is told the policy change takes effect at the
     *   next track, not that the cause is a mystery.
     * TA3 (semantics): G3 Veritas R5 (Linguistica P1-2 / P1-3 replacements are law); the standing law that
     *   the Engine never lowers a persisted listener value, said where the listener first reads it.
     */
    @Test
    fun `the runtime confessions carry their final words`() {
        val from = com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD256
        val to = com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD128
        val stepped = com.voxmachinaaudio.player.engine.regime.modulatorSteppedDownError(from, to)
        assertTrue(stepped.summary, stepped.summary.contains("The rate you selected is kept [E18]"))
        assertTrue(stepped.summary.contains("lowered the DSD rate to DSD128"))
        assertEquals("from DSD256 to DSD128", stepped.detail)

        val overload = com.voxmachinaaudio.player.engine.regime.modulatorOverloadError()
        assertEquals("The DSD modulator exceeded its stable range and was reset [E19]", overload.summary)
        assertEquals("The modulator's state left its stable range and was reset.", overload.detail)

        val uncertain = com.voxmachinaaudio.player.engine.regime.modulatorUncertainStarvationError()
        assertEquals(
            "Playback ran short of audio under the DSD Modulated policy; the cause could not be determined with certainty, so the rate is unchanged [E40]",
            uncertain.summary,
        )
        assertEquals("Audio ran short; cause not determined; rate unchanged.", uncertain.detail)
        val atFloor = com.voxmachinaaudio.player.engine.regime.modulatorStarvationAtFloorError(from)
        assertEquals(
            "Playback ran short of audio at DSD256 and no lower DSD rate is available; the rate is unchanged [E40]",
            atFloor.summary,
        )
        assertEquals("Audio ran short at DSD256; no lower DSD rate is available.", atFloor.detail)
        val policyLeft = com.voxmachinaaudio.player.engine.regime.modulatorStarvationPolicyLeftError(from)
        assertEquals(
            "Playback ran short of audio at DSD256 under the DSD Modulated policy; the policy has since been changed, so the rate is unchanged for the rest of this track [E40]",
            policyLeft.summary,
        )
        assertEquals(
            "Audio ran short at DSD256; the policy was changed; the rate is unchanged until the next track.",
            policyLeft.detail,
        )
        assertEquals(ErrorCode.MODULATED_STARVATION, policyLeft.code)
        assertFalse("the policy-left arm claims no unknown cause", policyLeft.summary.contains("could not be determined"))
        assertFalse("the policy-left arm claims no floor", policyLeft.summary.contains("no lower DSD rate"))

        for (e in listOf(stepped, overload, uncertain, atFloor, policyLeft)) {
            val text = (e.summary + " " + e.detail).lowercase()
            for (banned in listOf("starv", "loop", "|v|", "->", "phone", "faulty", "broken", "please", "eligible", "placeholder")) {
                assertFalse("${e.code}: '$banned' in $text", text.contains(banned))
            }
            assertTrue(e.summary.endsWith("[${e.code}]"))
        }
        assertFalse("the uncertain arm names no cause", uncertain.summary.lowercase().contains("modulator"))
    }

    /**
     * TA1 (what tested): Raising the same step-down error twice (different ids) yields ONE inbox
     *   entry with count 2 (it folds); a step-down followed by an overload yields two entries; neither
     *   code is a track rejection (so neither is fold-exempt).
     * TA2 (user-observable): A repeated step-down is one tallied bubble, not a stack; two different
     *   modulator confessions stay distinct.
     * TA3 (semantics): The Tallied Voice fold law (non-rejection codes fold by count); the reason E18 and
     *   E19 sit below E20 (E37/E38 would be inside the never-folding rejection range); the sibling
     *   E40 confession sits above it and folds too (see ModulatedRateCapTest).
     */
    @Test
    fun `step-down and overload confessions fold by count`() {
        val c = PlaybackCoordinator()
        val from = com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD256
        val to = com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD128
        c.addError(com.voxmachinaaudio.player.engine.regime.modulatorSteppedDownError(from, to, id = 10L))
        c.addError(com.voxmachinaaudio.player.engine.regime.modulatorSteppedDownError(from, to, id = 11L))
        val folded = c.snapshot().errors
        assertEquals(1, folded.size)
        assertEquals(2, folded.first().count)

        c.addError(com.voxmachinaaudio.player.engine.regime.modulatorOverloadError(id = 12L))
        assertEquals(2, c.snapshot().errors.size)
        assertFalse(ErrorCode.isTrackRejection(ErrorCode.MODULATOR_STEPPED_DOWN))
        assertFalse(ErrorCode.isTrackRejection(ErrorCode.MODULATOR_OVERLOAD))
    }

    /**
     * TA1 (what tested): the E41 confession (the non-finite arm, the only arm left; the clip arm was removed
     *   from the listener's surface by the Coda of the Shaped Bit, 2026-10-25) in its final words
     *   (Linguistica's recommended text, ruled "A, B, whatever" by the Regent, 2026-10-24). It says some
     *   values reaching the DSD modulator "were not finite numbers and were replaced with zero", its detail
     *   says each is counted in the diagnostics export; it carries code E41 last, and it contains no count,
     *   audibility word, device or file blame, request or internals ("loop", "|v|", "->").
     * TA2 (user-observable): The listener is told, plainly and without a claim about how it sounds, that
     *   the engine replaced non-finite values with zero (an upstream fault in the content), and where the
     *   count is kept.
     * TA3 (semantics): The laws: never hide truth (the replacement is confessed), no audibility claim, never
     *   blame the device, never ask the listener; F-AD (a) as narrowed by the Coda of the Shaped Bit, the
     *   Counted Clamp (the clip arm is counted in the diagnostics, not confessed).
     */
    @Test
    fun `the E41 non-finite confession carries its final words and makes no claim it cannot prove`() {
        val nonFinite = com.voxmachinaaudio.player.engine.regime.modulatorNonFiniteError()
        assertEquals(
            "Some values reaching the DSD modulator were not finite numbers and were replaced with zero [E41]",
            nonFinite.summary,
        )
        assertEquals(
            "Samples that were not finite numbers were replaced with zero; each is counted in the diagnostics export.",
            nonFinite.detail,
        )
        assertEquals(ErrorCode.MODULATOR_INPUT_ALTERED, nonFinite.code)
        assertEquals("E41", ErrorCode.MODULATOR_INPUT_ALTERED)
        val text = (nonFinite.summary + " " + nonFinite.detail).lowercase()
        for (banned in listOf(
            "starv", "loop", "|v|", "->", "phone", "your dac", "your file", "faulty", "broken", "please",
            "audible", "hear", "sound", "distort", "click", "harsh",
        )) {
            assertFalse("${nonFinite.code}: '$banned' in $text", text.contains(banned))
        }
        assertFalse("no count in the text", Regex("""\d""").containsMatchIn(nonFinite.summary.replace("[E41]", "")))
        assertTrue(nonFinite.summary.endsWith("[${nonFinite.code}]"))
    }

    /**
     * TA1 (what tested): Raising the non-finite confession twice (different ids) yields ONE inbox entry with
     *   count 2; a different typed confession (the overload) after it yields a second, distinct entry; E41 is
     *   not a track rejection (so it folds).
     * TA2 (user-observable): A track that carries non-finite values repeatedly is one tallied bubble, not a
     *   stack, and it stays distinct from the other modulator confessions.
     * TA3 (semantics): The Tallied Voice fold law; E41 sits above the fold-exempt E20-E39 band, like E40.
     */
    @Test
    fun `E41 non-finite confessions fold by count and stay distinct from the overload`() {
        val c = PlaybackCoordinator()
        c.addError(com.voxmachinaaudio.player.engine.regime.modulatorNonFiniteError(id = 20L))
        c.addError(com.voxmachinaaudio.player.engine.regime.modulatorNonFiniteError(id = 21L))
        val folded = c.snapshot().errors
        assertEquals(1, folded.size)
        assertEquals(2, folded.first().count)
        c.addError(com.voxmachinaaudio.player.engine.regime.modulatorOverloadError(id = 22L))
        assertEquals(2, c.snapshot().errors.size)
        assertFalse(ErrorCode.isTrackRejection(ErrorCode.MODULATOR_INPUT_ALTERED))
    }

    /** A DAC whose clock-range query failed: its one native alternate carries the Engine's own probe list. */
    private val unreadDac = DsdCapabilityScanner.scan(
        listOf(
            DescriptorProfile(
                interfaceNumber = 2, alternateSetting = 3, endpointAddress = 0x07,
                feedbackEndpointAddress = 0x87, syncType = SyncType.ASYNCHRONOUS,
                channelCount = 2, subslotSize = 4, bitResolution = 32,
                maxPacketSize = 2048, sampleRates = UsbIsoMath.FALLBACK_PROBE_RATES.toSet(), endpointInterval = 1,
                formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
                sampleRatesFromFallback = true,
            ),
        ),
    )

    /**
     * TA1 (what tested): the creed's DAC refusal for a DAC whose rates were never READ (F-SL-4 / F-SL-5), through the
     *   three copy sites it reaches: [SessionCreationDispatcher.humanizeRejection] says the policy "is waiting: the
     *   attached DAC's sample rates could not be read" (the Engine reads the rates; the policy waits) and does NOT say the DAC has no native DSD input; the coordinator files that line
     *   as E36 (the policy phrase keys the substring arm); [SessionCreationDispatcher.rejectionDetail] says the
     *   rates could not be read, that the policy never falls back to DoP or to PCM, and that it waits until the rates
     *   are read - with no rate pointer (no rate cures it); [SessionCreationDispatcher.rejectionEngineError] carries both
     *   under E36. With no profile, or a profile whose rates were read, the old wording is unchanged. The new lines
     *   carry none of the banned words (phone, faulty, broken, defect, audible, sounds, hear, please, you must) and
     *   do not blame the DAC.
     * TA2 (user-observable): A listener whose DAC could not be read is told that the Engine could not read its sample
     *   rates and that the policy waits; they are not told the DAC lacks native DSD, which would be false, and they are
     *   not asked to do anything.
     * TA3 (semantics): F-SL-5 (Regent 2026-10-25, "Hold, don't consume": the Engine does not condemn what it has not
     *   read); the standing voice rules (`ui_canonical_registry.md` section V: elevated explanatory register, the
     *   policy spelled only through its one name); `charter.B2` (a named cause only when witnessed).
     */
    @Test
    fun `an unread DAC is refused in words that claim nothing of the DAC`() {
        val reason = TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT
        val line = SessionCreationDispatcher.humanizeRejection(reason, meta(), "pcm.flac", null, unreadDac)
        assertTrue(line, line.contains("Track skipped"))
        assertTrue(line, line.contains("The ${ErrorCode.MODULATED_POLICY_PHRASE} is waiting: the attached DAC's sample rates could not be read"))
        assertFalse(line, line.contains("found no native DSD input"))
        assertEquals(
            ErrorCode.SKIP_MODULATED_DSD,
            PlaybackCoordinator().apply { addError(line) }.snapshot().errors.first().code,
        )

        val detail = SessionCreationDispatcher.rejectionDetail(reason, unreadDac)
        assertEquals(
            "The attached DAC's sample rates could not be read, so the Engine cannot tell which DSD rates it accepts, and the " +
                "DSD Modulated policy delivers to nothing else: it never falls back to DoP or to PCM. The policy waits until the rates are read.",
            detail,
        )
        assertFalse("no rate pointer: no rate cures an unread DAC", detail.contains("The rate is set"))
        assertFalse(detail.contains("found no native DSD input"))

        val typed = SessionCreationDispatcher.rejectionEngineError(reason, meta(), "pcm.flac", null, unreadDac, id = 5L)!!
        assertEquals(ErrorCode.SKIP_MODULATED_DSD, typed.code)
        assertTrue(typed.summary.endsWith("[${ErrorCode.SKIP_MODULATED_DSD}]"))
        assertEquals(detail, typed.detail)

        for (text in listOf(line, detail)) {
            for (banned in listOf("phone", "faulty", "broken", "defect", "audible", "sounds", "hear", "please", "you must", "your dac")) {
                assertFalse("'$banned' in: $text", text.lowercase().contains(banned))
            }
        }

        val old = SessionCreationDispatcher.humanizeRejection(reason, meta(), "pcm.flac", null, null)
        assertTrue(old, old.contains("found no native DSD input on the DAC at or below the chosen rate"))
        assertTrue(SessionCreationDispatcher.rejectionDetail(reason, null).contains("found no native DSD input"))
    }
}
