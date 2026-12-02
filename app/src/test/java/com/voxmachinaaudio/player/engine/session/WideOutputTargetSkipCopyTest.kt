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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Second Coda of the Wide Measure, W10: the Wide skip is voiced by the Engine (it names the choice meeting the track,
 * never the DAC) and carries its own typed code (E37) through `PlaybackCoordinator.inferSkipCode`.
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class WideOutputTargetSkipCopyTest {

    private fun meta() = SourceMetadata(
        codec = "FLAC", codecClass = CodecClass.LOSSLESS, sampleRateHz = 44_100, bitDepth = 24, channelCount = 2,
        durationMs = 60_000L, decoderPath = DecoderPath.SOFTWARE_FLAC, bitrateKbps = null,
    )

    private fun skipText() = SessionCreationDispatcher.humanizeRejection(
        TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT, meta(), "album track.flac", "Artist",
    )

    /**
     * TA1 (what tested): Feeds the real humanised sentence for `WIDE_OUTPUT_TARGET_CONFLICT` to a real
     *   `PlaybackCoordinator.addError` (the untyped skip door, which runs `inferSkipCode`) and reads the code on the
     *   resulting card; also feeds two sibling skip sentences (an unsupported-rate sentence and an unrelated one) through
     *   the same door to prove the new arm claims only its own phrase.
     * TA2 (user-observable): When the listener's chosen Wide output (a rate, a bit depth or both) cannot carry a track, the skipped-track card
     *   carries the Wide code E37 (the code in the card, the exported log and the register agree), not the generic
     *   "unsupported format" E23; other skip cards keep their own codes.
     * TA3 (semantics): Second Coda W10 / `ERROR_CODES.md` E37, bound to the sentence by the shared constant
     *   `ErrorCode.WIDE_OUTPUT_TARGET_PHRASE` (the same binding as E28 and E36); the code sits in the E20-E39
     *   track-rejection range, so it is fold-exempt.
     */
    @Test
    fun the_wide_output_skip_keeps_its_own_code_and_no_sibling_is_claimed() {
        val text = skipText()
        assertTrue("the sentence carries the shared phrase: $text", text.contains(ErrorCode.WIDE_OUTPUT_TARGET_PHRASE))
        val card = PlaybackCoordinator().apply { addError(text) }.snapshot().errors.first()
        assertEquals(ErrorCode.SKIP_WIDE_OUTPUT_TARGET, card.code)
        assertEquals("E37", card.code)
        assertNotEquals("not the generic fallback", ErrorCode.SKIP_UNSUPPORTED, card.code)
        assertTrue("E37 is a track rejection (fold-exempt by range)", ErrorCode.isTrackRejection(ErrorCode.SKIP_WIDE_OUTPUT_TARGET))

        val rate = PlaybackCoordinator().apply { addError("Track skipped — x — DAC does not support 352 kHz") }.snapshot().errors.first()
        assertEquals(ErrorCode.SKIP_NO_RATE, rate.code)
        val plain = PlaybackCoordinator().apply { addError("Track skipped — y — unsupported format") }.snapshot().errors.first()
        assertEquals(ErrorCode.SKIP_UNSUPPORTED, plain.code)
    }

    /**
     * TA1 (what tested): Reads the humanised sentence for the Wide conflict and checks it names the track and artist,
     *   the choice ("matching the Wide output choice"), and the missing carriage of this track's rate and channels, and that it
     *   never names the DAC or asks for its hardware to be checked.
     * TA2 (user-observable): The skip card tells the listener the truth: their Wide output choice (rate, depth or both) does not fit this track. It
     *   does not blame the DAC or send them to inspect their hardware, which is what the previous wording did.
     * TA3 (semantics): Second Coda W10 and the project law "never blame hardware"; the user-facing voice law (engine-voice
     *   sentence, no device named for a condition of the choice and the track).
     */
    @Test
    fun the_wide_output_skip_blames_the_choice_not_the_dac() {
        val text = skipText()
        assertTrue(text, text.contains("album track"))
        assertTrue(text, text.contains("Artist"))
        assertTrue(text, text.contains("matching the Wide output choice"))
        assertTrue(text, text.contains("sample rate and channel count"))
        assertFalse("no device is blamed: $text", text.contains("DAC", ignoreCase = true))
        assertFalse("no hardware advice: $text", text.contains("hardware", ignoreCase = true))
    }
}
