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

package com.voxmachinaaudio.player.audio.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Tests for [PcmFloatBuffer.flush] — F11 seek invariants.
 *
 * Law A3: empty-for-now ≠ exhausted. Flush must not trigger EOS.
 */
class PcmFloatBufferFlushTest {

    @Test
    fun `flush resets available frames to zero`() {
        val buf = PcmFloatBuffer(channelCount = 2, capacityFrames = 100)
        val data = FloatArray(20) { 1.0f }
        buf.write(data, 0, 10) // 10 frames
        assertEquals(10, buf.availableFrames)

        buf.flush()
        assertEquals(0, buf.availableFrames)
    }

    @Test
    fun `flush does not set endOfStream`() {
        val buf = PcmFloatBuffer(channelCount = 2, capacityFrames = 100)
        val data = FloatArray(20) { 1.0f }
        buf.write(data, 0, 10)

        buf.flush()
        assertFalse("flush must not trigger EOS (Law A3)", buf.isEndOfStream)
    }

    @Test
    fun `flush does not set closed`() {
        val buf = PcmFloatBuffer(channelCount = 2, capacityFrames = 100)
        val data = FloatArray(20) { 1.0f }
        buf.write(data, 0, 10)

        buf.flush()
        assertFalse("flush must not close buffer", buf.isClosed)
    }

    @Test
    fun `flush allows continued write and read`() {
        val buf = PcmFloatBuffer(channelCount = 2, capacityFrames = 100)
        val data = FloatArray(20) { 1.0f }
        buf.write(data, 0, 10)

        buf.flush()

        // Should be able to write after flush
        val newData = FloatArray(10) { 0.5f }
        val writeResult = buf.write(newData, 0, 5)
        assert(writeResult is PcmIngressResult.Wrote)
        assertEquals(5, (writeResult as PcmIngressResult.Wrote).frames)

        // Should be able to read after flush + write
        val target = FloatArray(10)
        val readResult = buf.read(target, 0, 5)
        assert(readResult is PcmIngressResult.Read)
        assertEquals(5, (readResult as PcmIngressResult.Read).frames)
    }

    @Test
    fun `flush on empty buffer is safe`() {
        val buf = PcmFloatBuffer(channelCount = 2, capacityFrames = 100)
        buf.flush() // Should not throw
        assertEquals(0, buf.availableFrames)
        assertFalse(buf.isEndOfStream)
        assertFalse(buf.isClosed)
    }

    @Test
    fun `flush preserves EOS flag if already signalled`() {
        val buf = PcmFloatBuffer(channelCount = 2, capacityFrames = 100)
        val data = FloatArray(20) { 1.0f }
        buf.write(data, 0, 10)
        buf.signalEndOfStream()

        buf.flush()

        // EOS flag should survive flush — it was signalled before flush.
        // This is correct: the producer signalled EOS, then a seek happened.
        // The producer will need to clear EOS if it seeks and resumes writing.
        assert(buf.isEndOfStream)
        assertEquals(0, buf.availableFrames)
    }
}
