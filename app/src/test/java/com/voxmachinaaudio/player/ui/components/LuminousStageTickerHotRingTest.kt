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

package com.voxmachinaaudio.player.ui.components

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import com.voxmachinaaudio.player.audio.luminous.LuminousRingFormat
import com.voxmachinaaudio.player.audio.luminous.LuminousRingReader
import com.voxmachinaaudio.player.audio.luminous.LuminousRingSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Rite of the Sounding Line G1 -- the stage's entry sequence over a PRE-ARMED (hot) ring with a backlog, RUN through the
 * real `StageTicker` (by reflection, as [LuminousStageTickerTest] does), a REAL reader and a REAL history.
 *
 * The ring is modelled with the native CopySince semantics (an armed call copies from the requested seq, header
 * head-seq = head, OWNED set, a presentation of the ring's epoch). NOT modelled: the epoch-stop inside a copy, the
 * overwrite-retry lap, lease expiry. Entry n has stamp n*1008 and ends at (n+1)*1008; every expected count below is
 * derived from those inputs.
 */
class LuminousStageTickerHotRingTest {

    private companion object {
        const val SPAN = 1008
        const val BACKLOG = 100
        const val NOW_NS = 1_000_000_000L
    }

    private class HotRing : LuminousRingSource {
        var head = 0L
        var armed = true                         // hot: the bar's earlier poll armed it
        var heardStamp = 0L
        override fun copySince(seq: Long, buffer: ByteBuffer): Int {
            buffer.order(ByteOrder.LITTLE_ENDIAN)
            val maxEntries = (buffer.capacity() - LuminousRingFormat.HEADER_BYTES) / LuminousRingFormat.ENTRY_BYTES
            for (i in 0 until LuminousRingFormat.HEADER_BYTES) buffer.put(i, 0)
            val wasArmed = armed
            armed = true
            val s = if (!wasArmed) head else if (seq > head) head else seq
            val copyMax = if (wasArmed) maxEntries else 0
            var count = 0
            var i = s
            while (count < copyMax && i < head) {
                val base = LuminousRingFormat.HEADER_BYTES + count * LuminousRingFormat.ENTRY_BYTES
                buffer.putInt(base + LuminousRingFormat.E_INFO, LuminousRingFormat.ROUTE_USB or (2 shl 16))
                buffer.putInt(base + LuminousRingFormat.E_EPOCH, 1)
                buffer.putLong(base + LuminousRingFormat.E_STAMP, i * SPAN)
                buffer.putInt(base + LuminousRingFormat.E_SPAN, SPAN)
                buffer.putFloat(base + LuminousRingFormat.E_MAX_L, 0.5f)
                count++; i++
            }
            var flags = LuminousRingFormat.COPY_OWNED
            if (wasArmed) flags = flags or LuminousRingFormat.COPY_PRESENTATION_VALID
            buffer.putInt(LuminousRingFormat.H_VERSION, LuminousRingFormat.FORMAT_VERSION)
            buffer.putInt(LuminousRingFormat.H_ENTRY_COUNT, count)
            buffer.putInt(LuminousRingFormat.H_FLAGS, flags)
            buffer.putInt(LuminousRingFormat.H_EPOCH, 1)
            buffer.putLong(LuminousRingFormat.H_NEXT_SEQ, s + count)
            buffer.putLong(LuminousRingFormat.H_HEAD_SEQ, head)
            if (wasArmed) {
                buffer.putInt(LuminousRingFormat.H_PRES_EPOCH, 1)
                buffer.put(LuminousRingFormat.H_PRES_KIND, LuminousRingFormat.PRESENTATION_TIMESTAMP.toByte())
                buffer.put(LuminousRingFormat.H_PRES_PLAYING, 1)
                buffer.put(LuminousRingFormat.H_PRES_VALID, 1)
                buffer.putInt(LuminousRingFormat.H_PRES_SPS, 48_000)
                buffer.putLong(LuminousRingFormat.H_PRES_HEARD_STAMP, heardStamp)
                buffer.putLong(LuminousRingFormat.H_PRES_AT_NS, NOW_NS)
            }
            return count
        }
    }

    private class Rig(val ring: HotRing) {
        val history = LuminousPointHistory()
        val reader = LuminousRingReader(source = ring)
        private val playing: State<() -> Boolean> = mutableStateOf({ true })
        private val ticker: Any
        private val frameCallback: (Long) -> Unit
        private val methods = HashMap<String, java.lang.reflect.Method>()

        init {
            val cls = Class.forName("com.voxmachinaaudio.player.ui.components.StageTicker")
            val ctor = cls.declaredConstructors.single { it.parameterCount == 3 }
            ctor.isAccessible = true
            ticker = ctor.newInstance(reader, history, playing)
            @Suppress("UNCHECKED_CAST")
            frameCallback = cls.getDeclaredMethod("getFrameCallback").also { it.isAccessible = true }.invoke(ticker) as (Long) -> Unit
            for (n in listOf("getDrawLine", "getWindowCount", "resetPicture")) methods[n] = cls.getDeclaredMethod(n).also { it.isAccessible = true }
        }

        /** The stage's entry: the picture is reset, then the reader (the polling effect in LuminousStage.kt). */
        fun enter() { methods["resetPicture"]!!.invoke(ticker); reader.reset() }
        fun frame() = frameCallback(NOW_NS)
        val drawLine: Boolean get() = methods["getDrawLine"]!!.invoke(ticker) as Boolean
        val windowCount: Int get() = methods["getWindowCount"]!!.invoke(ticker) as Int
    }

    private fun hot(): HotRing = HotRing().apply { head = BACKLOG.toLong() }

    /**
     * TA1 (what tested): CONTROL, a stage entered WITHOUT the discard (the reader not reset, as before this rite) over a hot
     *   ring with a 100-entry backlog. Asserts its first frame DOES put the 100 backlog points in the history, so the test
     *   below can fail for the right reason.
     * TA2 (user-observable): documents what the bar-to-stage switch would have drawn.
     * TA3 (semantics): the pre-rite behaviour, the expected count is the model's published backlog.
     */
    @Test
    fun control_without_the_discard_the_backlog_reaches_the_history() {
        val rig = Rig(hot())
        rig.frame()
        assertEquals(BACKLOG, rig.history.size)
    }

    /**
     * TA1 (what tested): the stage's entry sequence (resetPicture, reader.reset(), a frame) over the hot ring with a
     *   100-entry backlog. Asserts after frame 1: history empty, the flat line, window 0. Then 5 entries (seq 100..104) are
     *   published and the heard position is 103*1008: frame 2 holds exactly those 5 in the history (first ends at 101*1008,
     *   last at 105*1008, none of the backlog); the heard count is DERIVED from the model (entries ending at or before
     *   103*1008 are 100, 101, 102: 3) and the window is that 3, not the flat line. Frame 3, 2 more published, same heard
     *   position: history holds exactly 7, window still 3.
     * TA2 (user-observable): switching from the bar to the stage draws the live thread from the moment of the switch,
     *   never a flash of the last moments of the past.
     * TA3 (semantics): lock L3 hot-lease entry and G1's proof list; counts come from the model's inputs, not the code
     *   under test.
     */
    @Test
    fun the_stage_entry_over_a_hot_ring_keeps_only_what_is_published_after_the_discard() {
        val ring = hot()
        val rig = Rig(ring)
        rig.enter()
        rig.frame()
        assertEquals("the discard frame appends nothing", 0, rig.history.size)
        assertTrue("and draws the flat line", rig.drawLine)
        assertEquals(0, rig.windowCount)

        ring.head += 5
        ring.heardStamp = 103L * SPAN
        rig.frame()
        assertEquals("only the 5 post-discard entries, none of the 100 backlog", 5, rig.history.size)
        assertEquals(101L * SPAN, rig.history.endAt(0))
        assertEquals(105L * SPAN, rig.history.endAt(4))
        val heard = (100 until 105).count { (it + 1L) * SPAN <= 103L * SPAN }
        assertEquals(3, heard)
        assertEquals(heard, rig.windowCount)
        assertFalse(rig.drawLine)

        ring.head += 2
        rig.frame()
        assertEquals(7, rig.history.size)
        assertEquals(101L * SPAN, rig.history.endAt(0))
        assertEquals(107L * SPAN, rig.history.endAt(6))
        assertEquals(heard, rig.windowCount)
    }
}
