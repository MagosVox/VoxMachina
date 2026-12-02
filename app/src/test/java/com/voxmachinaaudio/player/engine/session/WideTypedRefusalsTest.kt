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

import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.coordinator.PlaybackCoordinator
import com.voxmachinaaudio.player.engine.regime.TrackRejectionReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chosen Measure Campaign I, G2 (U1): the three Wide refusals are typed at both doors. The TYPED door
 * (`SessionCreationDispatcher.rejectionErrorCode` / `rejectionEngineError`, keyed on the reason) is the door the
 * dispatcher's baseline re-classify and the queue bridge's engine-error classify take; the STRING door
 * (`PlaybackCoordinator.addError` -> `inferSkipCode`, keyed on the shared phrase) is the door the bridge's probe
 * `wideRefusalCopy` and `rejectedProbeException` take, because they hand the coordinator the humanised sentence.
 * Both doors read the one sentence from `humanizeRejection`, so driving that sentence through the real coordinator
 * proves the string doors. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class WideTypedRefusalsTest {

    private fun meta(channels: Int = 2) = SourceMetadata(
        codec = "FLAC", codecClass = CodecClass.LOSSLESS, sampleRateHz = 44_100, bitDepth = 24, channelCount = channels,
        durationMs = 60_000L, decoderPath = DecoderPath.SOFTWARE_FLAC, bitrateKbps = null,
    )

    private val wideReasons = mapOf(
        TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT to ErrorCode.SKIP_WIDE_OUTPUT_TARGET,
        TrackRejectionReason.WIDE_NO_PCM_OUTPUT to ErrorCode.SKIP_WIDE_NO_PCM_OUTPUT,
        TrackRejectionReason.WIDE_NO_STEREO_MIXDOWN to ErrorCode.SKIP_WIDE_NO_STEREO_MIXDOWN,
    )

    private val creedReasons = listOf(
        TrackRejectionReason.MODULATED_DSD_UNDELIVERABLE,
        TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT,
        TrackRejectionReason.MODULATED_DSD_SOURCE_RATE_FAMILY,
        TrackRejectionReason.MODULATED_DSD_OVERSAMPLING_FLOOR,
    )

    private fun codeOf(sentence: String): String =
        PlaybackCoordinator().apply { addError(sentence) }.snapshot().errors.first().code

    /**
     * TA1 (what tested): For each of the three Wide reasons, builds the humanised skip sentence with
     *   `humanizeRejection` (a 6-channel source for the mixdown reason) and feeds it to a real `PlaybackCoordinator.addError`
     *   (the untyped string door that runs `inferSkipCode`); requires the card code E37 / E38 / E39 respectively, that the
     *   sentence carries the reason's shared phrase, and that the codes are the fold-exempt track-rejection range.
     * TA2 (user-observable): A Wide listener whose track is skipped for the output choice, a DAC with no PCM output, or a
     *   channel layout with no stereo mixdown sees three different codes on the skipped-track card (and in the exported
     *   log), each matching its sentence, never the generic "unsupported format" E23.
     * TA3 (semantics): `charter.B2` (errors named by code); the E36/E37 two-door pattern (shared phrase constant binds
     *   sentence and arm); E20-E39 track-rejection range is fold-exempt (`ErrorCode.isTrackRejection`).
     */
    @Test
    fun `the string door types each wide refusal by its shared phrase`() {
        val phrases = mapOf(
            TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT to ErrorCode.WIDE_OUTPUT_TARGET_PHRASE,
            TrackRejectionReason.WIDE_NO_PCM_OUTPUT to ErrorCode.WIDE_NO_PCM_OUTPUT_PHRASE,
            TrackRejectionReason.WIDE_NO_STEREO_MIXDOWN to ErrorCode.WIDE_NO_STEREO_MIXDOWN_PHRASE,
        )
        for ((reason, expected) in wideReasons) {
            val text = SessionCreationDispatcher.humanizeRejection(reason, meta(6), "album track.flac", "Artist")
            assertTrue("$reason carries its phrase: $text", text.contains(phrases.getValue(reason)))
            assertEquals("$reason: $text", expected, codeOf(text))
            assertNotEquals(ErrorCode.SKIP_UNSUPPORTED, codeOf(text))
            assertTrue("$expected is fold-exempt by range", ErrorCode.isTrackRejection(expected))
        }
        assertEquals("E37", ErrorCode.SKIP_WIDE_OUTPUT_TARGET)
        assertEquals("E38", ErrorCode.SKIP_WIDE_NO_PCM_OUTPUT)
        assertEquals("E39", ErrorCode.SKIP_WIDE_NO_STEREO_MIXDOWN)
    }

    /**
     * TA1 (what tested): Feeds the E38 and E39 sentences for sources whose wording could tempt a generic arm (a
     *   2-channel and a 6-channel layout; "DSD" and "ch" appear in the copy) through the coordinator, then feeds sibling
     *   sentences (an unsupported-channel sentence "DAC does not support 6ch", a native-DSD sentence, a multichannel
     *   sentence) and requires each to keep its own code and none to be claimed by E38/E39.
     * TA2 (user-observable): A skipped track for a plain channel-count or native-DSD reason keeps the code that names
     *   it; the new codes appear only on the two Wide refusals they were made for.
     * TA3 (semantics): `PlaybackCoordinator.inferSkipCode` arm ordering - the Wide phrases precede the generic
     *   `does not support && ch` and `native DSD` arms, and claim nothing outside their phrase.
     */
    @Test
    fun `the generic arms do not capture the wide phrases and the wide arms capture no sibling`() {
        for (channels in listOf(2, 6)) {
            val pcm = SessionCreationDispatcher.humanizeRejection(TrackRejectionReason.WIDE_NO_PCM_OUTPUT, meta(channels), "a.dsf")
            assertEquals(ErrorCode.SKIP_WIDE_NO_PCM_OUTPUT, codeOf(pcm))
            val mix = SessionCreationDispatcher.humanizeRejection(TrackRejectionReason.WIDE_NO_STEREO_MIXDOWN, meta(channels), "a.flac")
            assertEquals(ErrorCode.SKIP_WIDE_NO_STEREO_MIXDOWN, codeOf(mix))
        }
        assertEquals(ErrorCode.SKIP_NO_CHANNEL, codeOf("Track skipped — DAC does not support 6ch (x)"))
        assertEquals(ErrorCode.SKIP_NO_NATIVE_DSD, codeOf("Track skipped — x — a — DAC has no native DSD support"))
        for (reason in TrackRejectionReason.values()) {
            if (reason in wideReasons.keys) continue
            val code = codeOf(SessionCreationDispatcher.humanizeRejection(reason, meta(), "x.flac"))
            assertFalse("$reason must not be claimed by a Wide code: $code", code in wideReasons.values)
        }
    }

    /**
     * TA1 (what tested): The typed door - `rejectionErrorCode` and `rejectionEngineError` - for every
     *   `TrackRejectionReason`: the three Wide reasons yield E37 / E38 / E39 with a summary ending " [E3x]" and a detail
     *   that is one full sentence naming no device, no enum name and no internal word; the four creed reasons still yield
     *   E36 with their detail unchanged in kind; every other reason yields null (no typed door).
     * TA2 (user-observable): The skipped-track card for a Wide refusal opens to a teaching sentence that says what the
     *   policy does and where to go next, never a raw identifier and never blaming the DAC or phone; the creed's cards are
     *   as before.
     * TA3 (semantics): `charter.B2` / typed-door law (code keyed on the reason, never the copy); the creed's behaviour is
     *   byte-identical (Rite of the Shaped Bit E36); never-blame-hardware.
     */
    @Test
    fun `the typed door covers the three wide reasons and the creed and nothing else`() {
        for (reason in TrackRejectionReason.values()) {
            val code = SessionCreationDispatcher.rejectionErrorCode(reason)
            val error = SessionCreationDispatcher.rejectionEngineError(reason, meta(6), "x.flac", id = 9L)
            when (reason) {
                in wideReasons.keys -> {
                    assertEquals("$reason", wideReasons.getValue(reason), code)
                    assertNotNull(error)
                    assertEquals(code, error!!.code)
                    assertTrue(error.summary, error.summary.endsWith("[$code]"))
                    val detail = error.detail!!
                    assertTrue("$reason detail is a sentence: $detail", detail.contains(' ') && detail.endsWith("."))
                    assertFalse("no enum name: $detail", detail.contains(reason.name))
                    assertFalse("no device named in the summary: ${error.summary}", error.summary.contains("DAC's", ignoreCase = true))
                    for (banned in listOf("faulty", "broken", "defect", "your dac", "please", "regime")) {
                        assertFalse("$reason detail says '$banned': $detail", detail.lowercase().contains(banned))
                    }
                }
                in creedReasons -> {
                    assertEquals("$reason", ErrorCode.SKIP_MODULATED_DSD, code)
                    assertEquals(ErrorCode.SKIP_MODULATED_DSD, error!!.code)
                }
                else -> {
                    assertNull("$reason", code)
                    assertNull("$reason", error)
                }
            }
        }
        // The creed's copy is byte-identical in kind: still carries its own phrase through the typed summary.
        val creed = SessionCreationDispatcher.rejectionEngineError(
            TrackRejectionReason.MODULATED_DSD_UNDELIVERABLE, meta(), "pcm.flac",
        )!!
        assertTrue(creed.summary, creed.summary.contains(ErrorCode.MODULATED_POLICY_PHRASE))
    }

    /**
     * TA1 (what tested): The E38 and E39 sentences are read for the words a Wide listener sees: E38 states Wide plays DSD
     *   as PCM and that the DAC offers no PCM output; E39 states there is no stereo mixdown for the N-channel layout (N
     *   from the source); neither names a device model nor asks for hardware to be checked.
     * TA2 (user-observable): The skip tells the listener the true cause (the policy's creed meeting the DAC's offer / the
     *   layout), with the actual channel count, without sending them to inspect hardware.
     * TA3 (semantics): the user-facing voice law (Engine voice, `registry.V`) and never-blame-hardware; names the facts
     *   the classifier witnessed (channel count) rather than a template.
     */
    @Test
    fun `the no pcm and no mixdown sentences state the cause and the layout without blaming hardware`() {
        val noPcm = SessionCreationDispatcher.humanizeRejection(TrackRejectionReason.WIDE_NO_PCM_OUTPUT, meta(), "d.dsf", "Art")
        assertTrue(noPcm, noPcm.contains("Wide plays DSD as PCM"))
        assertTrue(noPcm, noPcm.contains("no PCM output"))
        val noMix = SessionCreationDispatcher.humanizeRejection(TrackRejectionReason.WIDE_NO_STEREO_MIXDOWN, meta(4), "q.flac", "Art")
        assertTrue(noMix, noMix.contains("4-channel layout"))
        for (text in listOf(noPcm, noMix)) {
            assertTrue(text, text.contains("Art"))
            assertFalse("no hardware advice: $text", text.contains("hardware", ignoreCase = true))
            assertFalse("no check-your-DAC advice: $text", text.contains("check", ignoreCase = true))
        }
    }
}
