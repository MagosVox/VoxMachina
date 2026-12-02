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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe

/**
 * Rite of the Unfolded Descent, G2-B cure: `QueueEventBridge.inOutputDomain` (the one conversion the join form and the decimator payload share) equals the OLD inline conversions it replaced, on a table of rates and
 * lengths. The old form, in both arms: `outputRate = (activeSpec ?: currentSpec)?.sampleRateHz ?: format.sampleRateHz; if (sourceRate != outputRate && sourceRate > 0) frames * outputRate / sourceRate else frames`.
 * The private function is reached by reflection over an Unsafe shell whose two spec providers are the only fields read. Each test carries TA1, TA2, TA3 per Doctrine/test_attestation_charter.md.
 */
class QueueEventBridgeOutputDomainTest {

    private val unsafe: Unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").let { it.isAccessible = true; it.get(null) as Unsafe }

    private fun spec(rate: Int) = StreamSpec(
        sampleRateHz = rate, channelCount = 2, subslotSize = 4, bitResolution = 32, payloadFormat = PayloadFormat.S32_LE,
        endpointAddress = 7, feedbackEndpointAddress = 0x81, feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 1024,
    )

    private fun convert(active: Int?, current: Int?, frames: Long, sourceRate: Int): Long {
        val b = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        fun set(name: String, v: Any?) = QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(b, v)
        set("getActiveSessionSpec", { active?.let { spec(it) } })
        set("getCurrentSpec", { current?.let { spec(it) } })
        val m = QueueEventBridge::class.java.getDeclaredMethod("inOutputDomain", Long::class.javaPrimitiveType, Int::class.javaPrimitiveType).also { it.isAccessible = true }
        return m.invoke(b, frames, sourceRate) as Long
    }

    private fun oldInline(active: Int?, current: Int?, frames: Long, sourceRate: Int): Long {
        val outputRate = ((active ?: current) ?: sourceRate).toLong()
        return if (sourceRate.toLong() != outputRate && sourceRate > 0) frames * outputRate / sourceRate else frames
    }

    // TA1: for a table of (frames, source rate, active spec rate, current spec rate) - identity (equal rates), up and down conversions between 44.1 and 705.6 kHz, lengths that are NOT multiples of the rate ratio (so the
    //      floor of the integer division matters), lengths above Int range, a zero source rate, an active spec absent with the current spec present, an active spec that outranks the current one, and both absent (the
    //      source rate stands in) - inOutputDomain returns EXACTLY the old inline expression. POSITIVE CONTROLS: at least 8 rows are real conversions (result differs from the input frames), a non-multiple row differs
    //      from the rounded (non-floor) value, and the zero-rate row is the identity.
    // TA2: the length of the next track in the seek bar and for the end of the queue is the same number it was before the conversion was shared by the join form and the decimator payload.
    // TA3: cure contract 11.11 item 5 / the Scrutator and Juris docket (inOutputDomain equals the old inline targetFrames conversions); queue.PS5 duration truth.
    @Test
    fun `inOutputDomain equals the old inline conversions on a table`() {
        data class Row(val frames: Long, val src: Int, val active: Int?, val current: Int?)
        val rows = listOf(
            Row(10_000_001L, 352_800, 352_800, null), Row(123_456_789L, 352_800, 384_000, null), Row(999_999L, 176_400, 192_000, null),
            Row(7L, 352_800, 44_100, null), Row(5_000_000_001L, 705_600, 352_800, null), Row(1L, 44_100, 48_000, null),
            Row(3_333_333L, 88_200, 96_000, null), Row(3_333_333L, 96_000, 88_200, null), Row(1_000_003L, 192_000, 44_100, null),
            Row(2_822_401L, 352_800, null, 384_000), Row(2_822_401L, 352_800, 352_800, 384_000), Row(555L, 352_800, null, null),
            Row(777L, 0, 48_000, null), Row(0L, 352_800, 48_000, null), Row(9_999_999_999L, 384_000, 352_800, null),
        )
        var conversions = 0
        for (r in rows) {
            val expected = oldInline(r.active, r.current, r.frames, r.src)
            assertEquals("$r", expected, convert(r.active, r.current, r.frames, r.src))
            if (expected != r.frames) conversions++
        }
        assertTrue("control: the table holds real conversions ($conversions)", conversions >= 8)
        val floorValue = convert(44_100, null, 1_000_005L, 192_000)
        val roundedValue = Math.round(1_000_005.0 * 44_100 / 192_000)
        assertNotEquals("control: a non-multiple row distinguishes floor from rounding", roundedValue, floorValue)
        assertEquals("control: a zero source rate is the identity", 777L, convert(48_000, null, 777L, 0))
    }
}
