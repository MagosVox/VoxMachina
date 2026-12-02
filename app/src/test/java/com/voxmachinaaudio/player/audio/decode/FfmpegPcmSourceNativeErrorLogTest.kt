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

package com.voxmachinaaudio.player.audio.decode

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.atomic.AtomicLong

/**
 * Rite of the Released Measure, G1 — the scanner FFmpeg source's native-error witness
 * (`memory/proposed/campaign_rite_of_the_released_measure.md` §4.5).
 *
 * On a plain JVM the native library cannot load, so [FfmpegNativeBridge.readFrames] answers null for any non-zero
 * handle: exactly the shape of a persistent native read error (the D1 diagnosis). The test plants a non-zero handle
 * into the source by reflection (there is no JVM path through `open()`), then reads it the way the producer thread
 * does, once per millisecond, and counts the source's own log lines.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FfmpegPcmSourceNativeErrorLogTest {

    private val tag = "FfmpegPcmSource"

    @Before
    fun clearLogs() {
        ShadowLog.clear()
    }

    private fun sourceWithPersistentNativeError(description: String): FfmpegPcmSource {
        val source = FfmpegPcmSource(
            context = RuntimeEnvironment.getApplication(),
            uri = Uri.parse("content://com.example.nonexistent/$description"),
            sourceDescription = description,
        )
        val handle = FfmpegPcmSource::class.java.getDeclaredField("nativeHandle").apply { isAccessible = true }.get(source) as AtomicLong
        handle.set(1L)
        return source
    }

    private fun linesOf(description: String) =
        ShadowLog.getLogs().filter { it.tag == tag && it.msg.contains(description) }

    // TA1: one source with a persistent native read error (readFrames -> null on every call) is read 500 times, the
    //      producer's retry cadence; asserts every read returns 0 frames with the source not exhausted, and that
    //      exactly ONE log line naming the source carries the bridge's last-error text.
    // TA2: the Regent's logcat names the culprit file once, instead of the producer thread writing a line a
    //      millisecond for the life of the process (a log flood, a battery cost, and a buried culprit).
    // TA3: campaign section 4.5 — a per-source one-shot latch; "log only", the read result and exhaustion semantics
    //      unchanged (D1: zero frames, not exhausted).
    @Test
    fun `a persistent native error logs exactly one line per source instance`() {
        val source = sourceWithPersistentNativeError("culprit-one.flac")
        val buf = FloatArray(1_024)

        repeat(500) {
            assertEquals("a native error is still a zero-frame read", 0, source.readInterleaved(buf, 512))
            assertTrue("a native error does not by itself exhaust the source (the stall fuse is the consumer's)", !source.isExhausted)
        }

        val lines = linesOf("culprit-one.flac")
        assertEquals("exactly one native-error line per source instance: $lines", 1, lines.size)
        val lastError = FfmpegNativeBridge.lastError()
        assertTrue("the line carries the native error text", lastError.isBlank() || lines.single().msg.contains(lastError))
    }

    // TA1: two sources with the same persistent error, each read repeatedly; asserts each logs its own single line
    //      (the latch is per instance, not process-wide), naming its own description.
    // TA2: when two different files both fail, both culprits are named in the logcat.
    // TA3: campaign section 4.5 — "one line per source instance".
    @Test
    fun `the latch is per instance, so a second source logs its own line`() {
        val first = sourceWithPersistentNativeError("culprit-a.flac")
        val second = sourceWithPersistentNativeError("culprit-b.flac")
        val buf = FloatArray(1_024)

        repeat(50) {
            first.readInterleaved(buf, 512)
            second.readInterleaved(buf, 512)
        }

        assertEquals(1, linesOf("culprit-a.flac").size)
        assertEquals(1, linesOf("culprit-b.flac").size)
    }
}
