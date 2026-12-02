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

package com.voxmachinaaudio.player.data.m3u

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

/**
 * [M3uLimits.readBounded] — the pure bounded read behind the import's size cap (G1). The same cap on
 * the real `ContentResolver` edge is [com.voxmachinaaudio.player.data.m3u.edge.M3uEdgesTest].
 * `memory/completed/campaign_rite_of_the_borne_scroll.md` §5.3 "Bounded read".
 */
class M3uLimitsTest {

    /**
     * TA1: Reads streams of limit-1, limit and limit+1 bytes with a small limit.
     * TA2: A playlist file up to the cap imports; one byte over is refused as too large, rather than
     *   exhausting memory on an unrelated huge file chosen by mistake.
     * TA3: Preserves §5.3 "At most 16 MiB + 1 byte is read. A longer file is a typed TOO_LARGE failure".
     */
    @Test
    fun `at the cap reads, at cap plus one is too large`() {
        val limit = 1000
        for (size in listOf(0, 1, limit - 1, limit)) {
            val data = ByteArray(size) { (it % 251).toByte() }
            val r = M3uLimits.readBounded(ByteArrayInputStream(data), limit)
            assertArrayEquals("size $size", data, (r as BoundedRead.Bytes).bytes)
        }
        assertEquals(BoundedRead.TooLarge, M3uLimits.readBounded(ByteArrayInputStream(ByteArray(limit + 1)), limit))
        assertEquals(BoundedRead.TooLarge, M3uLimits.readBounded(ByteArrayInputStream(ByteArray(limit * 5)), limit))
    }

    /**
     * TA1: Reads from a stream that is far larger than the cap and counts how many bytes were pulled.
     * TA2: Choosing a multi-gigabyte file by mistake costs a moment, not the app's memory.
     * TA3: Preserves §5.3 (never more than cap + 1 bytes read; `OpenableColumns.SIZE` is not relied upon).
     */
    @Test
    fun `no more than cap plus one byte is ever pulled from the stream`() {
        var pulled = 0L
        val endless = object : InputStream() {
            override fun read(): Int { pulled++; return 0 }
            override fun read(b: ByteArray, off: Int, len: Int): Int { pulled += len; return len }
        }
        assertEquals(BoundedRead.TooLarge, M3uLimits.readBounded(endless, 5000))
        assertTrue("pulled $pulled", pulled <= 5001)
    }

    /**
     * TA1: Reads a stream that throws mid-read.
     * TA2: A failing provider surfaces as an error the edge reports as unreadable, not as a half-read
     *   playlist.
     * TA3: Preserves §5.3 / §VI.4 (no partial result presented as whole): the exception propagates to
     *   the adapter, which maps it to the typed failure.
     */
    @Test
    fun `an I-O failure propagates to the caller`() {
        val failing = object : InputStream() {
            override fun read(): Int = throw IOException("boom")
        }
        var thrown = false
        try {
            M3uLimits.readBounded(failing, 100)
        } catch (_: IOException) {
            thrown = true
        }
        assertTrue(thrown)
    }

    /**
     * TA1: Reads the production cap constant.
     * TA2: The documented limit (16 MiB) is the one in force.
     * TA3: Preserves §5.3 "16 MiB".
     */
    @Test
    fun `the cap is sixteen MiB`() {
        assertEquals(16 * 1024 * 1024, M3uLimits.MAX_BYTES)
    }
}
