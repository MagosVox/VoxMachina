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
import com.voxmachinaaudio.player.audio.luminous.LuminousContentClock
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
 * Rite of the Luminous Immersion, G3 fix pass -- the stage's per-frame logic (`StageTicker.onFrame`, R-c), RUN.
 * Since the Rite of the Sounding Line G1 the history clear and the reader poll live in `LuminousFeed.poll`
 * (`LuminousFeed.kt`), which `StageTicker.onFrame` delegates to; what is observed here is that delegation end to end.
 *
 * `StageTicker` is a private class of `LuminousStage.kt`; this test reaches it by REFLECTION (constructor, the stored
 * `frameCallback`, `drawLine`, `windowCount`) and hands it a REAL [LuminousRingReader] over a modelled ring and a REAL
 * [LuminousPointHistory], so what is observed is the history the stage would draw from. No Compose UI is involved
 * (the ticker's `mutableIntStateOf` fields are plain snapshot state). The Canvas, the frame loop and the lifecycle are
 * NOT exercised (an emulator matter); `LuminousPointHistoryTest.stageSource_...` pins those structurally.
 *
 * Reflection ties this test to the private class's name and constructor shape; a rename fails loudly here.
 */
class LuminousStageTickerTest {

    private class Pt(
        val stamp: Long,
        val span: Int = 1008,
        val channels: Int = 2,
        val minL: Float = 0f, val maxL: Float = 0f, val minR: Float = 0f, val maxR: Float = 0f,
    )

    private class Ring : LuminousRingSource {
        var epoch = 1
        var owned = true
        var points: List<Pt> = emptyList()
        var heardStamp = 100_000L
        var nowNs = 1_000_000_000L

        override fun copySince(seq: Long, buffer: ByteBuffer): Int {
            buffer.order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until LuminousRingFormat.HEADER_BYTES) buffer.put(i, 0)
            buffer.putInt(LuminousRingFormat.H_VERSION, LuminousRingFormat.FORMAT_VERSION)
            buffer.putInt(LuminousRingFormat.H_ENTRY_COUNT, points.size)
            var flags = LuminousRingFormat.COPY_PRESENTATION_VALID
            if (owned) flags = flags or LuminousRingFormat.COPY_OWNED
            buffer.putInt(LuminousRingFormat.H_FLAGS, flags)
            buffer.putInt(LuminousRingFormat.H_EPOCH, epoch)
            buffer.putLong(LuminousRingFormat.H_NEXT_SEQ, 0)
            buffer.putInt(LuminousRingFormat.H_PRES_EPOCH, epoch)
            buffer.put(LuminousRingFormat.H_PRES_KIND, LuminousRingFormat.PRESENTATION_TIMESTAMP.toByte())
            buffer.put(LuminousRingFormat.H_PRES_PLAYING, 1)
            buffer.put(LuminousRingFormat.H_PRES_VALID, 1)
            buffer.putInt(LuminousRingFormat.H_PRES_SPS, 48_000)
            buffer.putLong(LuminousRingFormat.H_PRES_HEARD_STAMP, heardStamp)
            buffer.putLong(LuminousRingFormat.H_PRES_AT_NS, nowNs)
            points.forEachIndexed { i, p ->
                val base = LuminousRingFormat.HEADER_BYTES + i * LuminousRingFormat.ENTRY_BYTES
                buffer.putInt(base + LuminousRingFormat.E_INFO, (LuminousRingFormat.ROUTE_USB) or (p.channels shl 16))
                buffer.putInt(base + LuminousRingFormat.E_EPOCH, epoch)
                buffer.putLong(base + LuminousRingFormat.E_STAMP, p.stamp)
                buffer.putInt(base + LuminousRingFormat.E_SPAN, p.span)
                buffer.putFloat(base + LuminousRingFormat.E_MIN_L, p.minL)
                buffer.putFloat(base + LuminousRingFormat.E_MAX_L, p.maxL)
                buffer.putFloat(base + LuminousRingFormat.E_MIN_R, p.minR)
                buffer.putFloat(base + LuminousRingFormat.E_MAX_R, p.maxR)
            }
            return points.size
        }
    }

    private class Rig(val ring: Ring = Ring(), playing: Boolean = true) {
        val history = LuminousPointHistory()
        val playingState: State<() -> Boolean> = mutableStateOf({ playing })
        private val reader = LuminousRingReader(source = ring)
        private val ticker: Any
        private val frameCallback: (Long) -> Unit
        private val drawLineGetter: java.lang.reflect.Method
        private val windowGetter: java.lang.reflect.Method

        init {
            val cls = Class.forName("com.voxmachinaaudio.player.ui.components.StageTicker")
            val ctor = cls.declaredConstructors.single { it.parameterCount == 3 }
            ctor.isAccessible = true
            ticker = ctor.newInstance(reader, history, playingState)
            @Suppress("UNCHECKED_CAST")
            frameCallback = cls.getDeclaredMethod("getFrameCallback").also { it.isAccessible = true }.invoke(ticker) as (Long) -> Unit
            drawLineGetter = cls.getDeclaredMethod("getDrawLine").also { it.isAccessible = true }
            windowGetter = cls.getDeclaredMethod("getWindowCount").also { it.isAccessible = true }
        }

        fun frame() = frameCallback(ring.nowNs)
        val drawLine: Boolean get() = drawLineGetter.invoke(ticker) as Boolean
        val windowCount: Int get() = windowGetter.invoke(ticker) as Int
    }

    /**
     * TA1 (what tested): a stereo point (channels = 2) whose signal is on the RIGHT channel only (L = 0, R from -0.5
     *   to +0.5) is appended to the history as min -0.5 and max +0.5, the window holds one point and the picture is not
     *   the flat line (`drawLine == false`, the engine playing); a point loud on the left and quieter on the right
     *   (L -0.2..0.8, R -0.6..0.3) is appended as the ENVELOPE -0.6..0.8; a mono tap (channels = 1) is appended as the
     *   LEFT channel alone (its right fields hold junk 9.0 and are ignored).
     * TA2 (user-observable): a recording with the music hard-panned right, or a bass on one side, is drawn in full, not
     *   as a silent line.
     * TA3 (semantics): R-c (the Regent, 2026-11-12: "min(minL,minR) / max(maxL,maxR) when channels >= 2, else L").
     *   NOT covered: the Canvas drawing of the point, and a tap of three or more channels (the ring publishes two).
     */
    @Test
    fun bothChannelsAreDrawn_aRightOnlySignalIsNotFlat() {
        val right = Rig()
        right.ring.points = listOf(Pt(stamp = 0, channels = 2, minL = 0f, maxL = 0f, minR = -0.5f, maxR = 0.5f))
        right.frame()
        assertEquals(1, right.history.size)
        assertEquals(-0.5f, right.history.minAt(0), 0f)
        assertEquals(0.5f, right.history.maxAt(0), 0f)
        assertEquals(1008L, right.history.endAt(0))
        assertEquals(1, right.windowCount)
        assertFalse("a right-only signal is not the flat line", right.drawLine)

        val mixed = Rig()
        mixed.ring.points = listOf(Pt(0, channels = 2, minL = -0.2f, maxL = 0.8f, minR = -0.6f, maxR = 0.3f))
        mixed.frame()
        assertEquals(-0.6f, mixed.history.minAt(0), 0f)
        assertEquals(0.8f, mixed.history.maxAt(0), 0f)

        val mono = Rig()
        mono.ring.points = listOf(Pt(0, channels = 1, minL = -0.25f, maxL = 0.25f, minR = 9f, maxR = 9f))
        mono.frame()
        assertEquals(-0.25f, mono.history.minAt(0), 0f)
        assertEquals(0.25f, mono.history.maxAt(0), 0f)
    }

    /**
     * TA1 (what tested): with the engine NOT playing the picture is the flat line (`drawLine == true`, window 0) though
     *   the points are still collected; an unowned ring (no producer) appends nothing and clears the history; a
     *   zero-span entry is skipped; an epoch change clears the history before the new epoch's points arrive; and
     *   a frame where the ring is refused (empty, not ok) clears it and draws the flat line.
     * TA2 (user-observable): a paused or stopped song draws a flat line; a new track or a seek never shows the old
     *   one's points; a dead ring never leaves a stale picture.
     * TA3 (semantics): P13 (never draws across an epoch; starvation vs pause derived per tick), L9. NOT covered: the
     *   hold-the-window behaviour under a USB stall (the clock's own, `LuminousContentClockPlacementTest`).
     */
    @Test
    fun theFlatLineAndTheClearingRules() {
        val paused = Rig(playing = false)
        paused.ring.points = listOf(Pt(0, minL = -0.5f, maxL = 0.5f))
        paused.frame()
        assertTrue("paused: the flat line", paused.drawLine)
        assertEquals(0, paused.windowCount)
        assertEquals("the points are still collected", 1, paused.history.size)

        val rig = Rig()
        rig.ring.points = listOf(Pt(0, minL = -0.5f, maxL = 0.5f), Pt(1008, span = 0, minL = -1f, maxL = 1f), Pt(1008, minL = -0.25f, maxL = 0.25f))
        rig.frame()
        assertEquals("the zero-span entry is skipped", 2, rig.history.size)
        assertFalse(rig.drawLine)
        assertEquals(2, rig.windowCount)

        rig.ring.points = emptyList()
        rig.ring.epoch = 2
        rig.frame()
        assertEquals("an epoch change clears the history", 0, rig.history.size)

        rig.ring.points = listOf(Pt(0, minL = -0.5f, maxL = 0.5f))
        rig.frame()
        assertEquals(1, rig.history.size)
        rig.ring.owned = false
        rig.frame()
        assertEquals("an unowned ring clears it", 0, rig.history.size)
        assertTrue(rig.drawLine)
    }
}
