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

package com.voxmachinaaudio.player.ui.screens.dsp

import com.voxmachinaaudio.player.engine.dsp.ConvolverIrLoader.FailureReason
import com.voxmachinaaudio.player.engine.dsp.ConvolverIrLoader.LoadResult.Failure
import com.voxmachinaaudio.player.engine.dsp.IrFrameRefusal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Remembered Room, build 6: the failed launch restore is ONE sentence, lead + ": " + the cause (the existing sentence with its first letter lowered).
 * Pure functions: no seam is needed. The picker's sentences are pinned verbatim (RR-I5: unchanged).
 */
class RememberedRoomSentenceTest {

    private val lead = "“Cathedral”, the impulse response last loaded, could not be restored: "
    private val nameless = "The impulse response last loaded could not be restored: "
    private val frameRefusal = IrFrameRefusal(300_000, 48_000)

    private fun failure(reason: FailureReason, restore: Boolean, name: String? = "Cathedral") =
        Failure(reason, "detail", frameRefusal = if (reason == FailureReason.TOO_MANY_FRAMES) frameRefusal else null, restore = restore, name = if (restore) name else null)

    // The picker's sentences, verbatim, as they stood before the rite (the unavailable one is new and never raised by a pick).
    private val picker = mapOf(
        FailureReason.UNREADABLE to "The file could not be read as an impulse response, and nothing was loaded.",
        FailureReason.BAD_RIFF_MAGIC to "The file is not a WAV file, and nothing was loaded.",
        FailureReason.TRUNCATED to "The file ends before its audio data does, and nothing was loaded.",
        FailureReason.MISSING_FMT_CHUNK to "The WAV file does not describe its own format, and nothing was loaded.",
        FailureReason.MISSING_DATA_CHUNK to "The WAV file holds no audio data, and nothing was loaded.",
        FailureReason.UNSUPPORTED_FORMAT to "The WAV file uses a sample format the convolver does not read, and nothing was loaded.",
        FailureReason.BAD_CHANNEL_COUNT to "The convolver reads mono or stereo impulse responses only, and this file has another channel count; nothing was loaded.",
        FailureReason.BAD_SAMPLE_RATE to "The file states a sample rate the convolver cannot use, and nothing was loaded.",
        FailureReason.TOO_MANY_FRAMES to "The impulse response is 300,000 frames long, 6.25 s at its 48 kHz rate; the convolver reads at most 262,144 frames, 5.46 s at that rate, and nothing was loaded.",
        FailureReason.TOO_MANY_BYTES to "The file is larger than the 16 MiB the convolver reads; an impulse response it accepts is at most 262,144 frames long, and nothing was loaded.",
        FailureReason.EMPTY_IR to "The file holds no impulse response to convolve, and nothing was loaded.",
        FailureReason.RESAMPLE_FAILED to "The impulse response could not be fitted to the session's sample rate, and nothing was loaded.",
        FailureReason.STEREO_IR_MONO_SIGNAL to "A stereo impulse response does not apply to a mono signal, and nothing was loaded.",
        FailureReason.UNAVAILABLE to "The file could not be opened or read (it may have been moved or deleted, its storage may be unavailable, or the Engine's access to it may be gone), and nothing was loaded.",
        // Rite of the Founded Chain: the second restore-only cause (never raised by a pick). Its meaning has three parts: not opened in time, still saved, picking it again loads it.
        FailureReason.NOT_OPENED_IN_TIME to "The file could not be opened in time when playback started, and nothing was loaded; the impulse response is still saved, and loading the file again restores it.",
    )

    // TA1: exact strings. Unavailable with the name; with a null name; with the picker's fallback name "Impulse Response" (treated as no name); and a loader refusal (BAD_RIFF_MAGIC) with the name.
    //   Hand check of the frame figure: 262,144 / 48,000 = 5.4613 -> 5.46 s; 300,000 / 48,000 = 6.25 s.
    @Test
    fun `the restore sentence is the lead, a colon and the lowered cause, in exact words`() {
        val unavailableLowered = "the file could not be opened or read (it may have been moved or deleted, its storage may be unavailable, or the Engine's access to it may be gone), and nothing was loaded."
        assertEquals(lead + unavailableLowered, irLoadFailureMessage(failure(FailureReason.UNAVAILABLE, restore = true)))
        assertEquals(nameless + unavailableLowered, irLoadFailureMessage(failure(FailureReason.UNAVAILABLE, restore = true, name = null)))
        assertEquals("the fallback name is no name", nameless + unavailableLowered, irLoadFailureMessage(failure(FailureReason.UNAVAILABLE, restore = true, name = "Impulse Response")))
        assertEquals(lead + "the file is not a WAV file, and nothing was loaded.", irLoadFailureMessage(failure(FailureReason.BAD_RIFF_MAGIC, restore = true)))
    }

    // TA1: the picker's sentences are unchanged, for EVERY reason (the table above), and the pick never carries a lead.
    @Test
    fun `the picker's sentences are unchanged`() {
        assertEquals("every reason is in the table", FailureReason.values().toSet(), picker.keys)
        for ((reason, sentence) in picker) assertEquals("$reason", sentence, irLoadFailureMessage(failure(reason, restore = false)))
    }

    // TA1: every FailureReason sentence, the frame refusal (with its figures) included, run through the restore join: starts with the lead, the character after ": " is lowercase, ends "and nothing was loaded." (or the
    //   channel-count sentence's own "nothing was loaded."). The spec's frame refusal is TOO_MANY_FRAMES with a refusal; its null-refusal fallback is covered too.
    @Test
    fun `every sentence through the restore join keeps the lead, a lowercase cause and its ending`() {
        val all = FailureReason.values().map { failure(it, restore = true) } + Failure(FailureReason.TOO_MANY_FRAMES, "d", frameRefusal = null, restore = true, name = "Cathedral")
        for (f in all) {
            val s = irLoadFailureMessage(f)
            assertTrue("${f.reason}: $s", s.startsWith(lead))
            val after = s.substring(lead.length)
            assertTrue("${f.reason}: the character after the colon is lowercase: $s", after[0].isLowerCase())
            if (f.reason == FailureReason.NOT_OPENED_IN_TIME) { assertTrue(s, s.endsWith("loading the file again restores it.")); continue }
            assertTrue("${f.reason}: $s", s.endsWith("nothing was loaded."))
            assertTrue("${f.reason}: and nothing was loaded / ; nothing was loaded: $s", s.endsWith("and nothing was loaded.") || f.reason == FailureReason.BAD_CHANNEL_COUNT)
        }
    }

    // TA1: no word of the machinery reaches the listener: none of "URI", "grant", "permission", "persist" (any case) in any sentence, picker or restore.
    @Test
    fun `no sentence names a URI, a grant, a permission or persistence`() {
        for (reason in FailureReason.values()) for (restore in listOf(false, true)) for (name in listOf<String?>("Cathedral", null)) {
            val s = irLoadFailureMessage(failure(reason, restore, name))
            for (word in listOf("uri", "grant", "permission", "persist")) assertFalse("$reason/$restore: $s", s.contains(word, ignoreCase = true))
        }
    }
}
