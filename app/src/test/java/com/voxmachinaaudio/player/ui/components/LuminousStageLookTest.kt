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

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import com.voxmachinaaudio.player.audio.luminous.LuminousRingFormat
import com.voxmachinaaudio.player.audio.luminous.LuminousRingReader
import com.voxmachinaaudio.player.audio.luminous.LuminousRingSource
import com.voxmachinaaudio.player.data.lyrics.MainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.random.Random

/**
 * Rite of the Luminous Immersion, G4a (K2, K3, K7, K8, K10) -- the stage's per-frame LOOK, RUN: the real
 * `StageTicker` (a private class, reached by reflection as `LuminousStageTickerTest` does) over a REAL
 * [LuminousRingReader] on a modelled ring that now writes the flags, the mode, the side energy and the zero crossings,
 * with the caller's own [LuminousLight], [LuminousPointHistory] (its additive fields folded in at G4b) and [LuminousStageSignals], so
 * every figure is read where the Canvas would read it. No Compose UI, no Canvas, no clock: the test hands the frame
 * times.
 *
 * Reflection ties this test to the private class's name, its seven-parameter constructor (reader, history,
 * enginePlaying, light, signals, geometry, spark thrower) and its `useLook(StageLook, LuminousVariant)`; a rename fails loudly here.
 *
 * TA2: a full-scale code lights the ring through the ring's FLAG and nothing else; the rings turn on the frame clock and
 * only while playing; a track change, natural or skipped, surges and a refused skip does not; the points and their
 * folded fields are trimmed together and an epoch leaves no trail behind. TA3: K2, K3, K7, K8, K10. NOT covered: the Canvas,
 * the frame loop under a real clock, the painter (a device matter).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LuminousStageLookTest {

    @After
    fun releaseRings() = TrailRingTestSupport.releaseAll()

    private class Pt(
        val stamp: Long,
        val span: Int = 6,
        val channels: Int = 2,
        val minL: Float = 0f, val maxL: Float = 0f, val minR: Float = 0f, val maxR: Float = 0f,
        val flags: Int = 0,
        val mode: Int = LuminousRingFormat.MODE_PCM,
        val sideSq: Float = 0f,
        val zeroCross: Int = 0,
    )

    private class Ring : LuminousRingSource {
        var epoch = 1
        var owned = true
        var lapped = false
        var points: List<Pt> = emptyList()
        var heardStamp = 100_000_000L
        var nowNs = 1_000_000_000L

        override fun copySince(seq: Long, buffer: ByteBuffer): Int {
            buffer.order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until LuminousRingFormat.HEADER_BYTES) buffer.put(i, 0)
            buffer.putInt(LuminousRingFormat.H_VERSION, LuminousRingFormat.FORMAT_VERSION)
            buffer.putInt(LuminousRingFormat.H_ENTRY_COUNT, points.size)
            var flags = LuminousRingFormat.COPY_PRESENTATION_VALID
            if (owned) flags = flags or LuminousRingFormat.COPY_OWNED
            if (lapped) flags = flags or LuminousRingFormat.COPY_LAPPED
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
                buffer.putInt(
                    base + LuminousRingFormat.E_INFO,
                    LuminousRingFormat.ROUTE_USB or (p.flags shl 8) or (p.channels shl 16) or (p.mode shl 24),
                )
                buffer.putInt(base + LuminousRingFormat.E_EPOCH, epoch)
                buffer.putLong(base + LuminousRingFormat.E_STAMP, p.stamp)
                buffer.putInt(base + LuminousRingFormat.E_SPAN, p.span)
                buffer.putFloat(base + LuminousRingFormat.E_MIN_L, p.minL)
                buffer.putFloat(base + LuminousRingFormat.E_MAX_L, p.maxL)
                buffer.putFloat(base + LuminousRingFormat.E_MIN_R, p.minR)
                buffer.putFloat(base + LuminousRingFormat.E_MAX_R, p.maxR)
                buffer.putFloat(base + LuminousRingFormat.E_SUMSQ_SIDE, p.sideSq)
                buffer.putInt(base + LuminousRingFormat.E_ZERO_CROSS, p.zeroCross)
            }
            return points.size
        }
    }

    private class Rig(playing: Boolean = true) {
        val ring = Ring()
        val history = LuminousPointHistory()
        val light = LuminousLight()
        val signals = LuminousStageSignals()
        val playingState: MutableState<() -> Boolean> = mutableStateOf({ playing })
        private val frameCallback: (Long) -> Unit
        private val ticker: Any
        private val tickerClass: Class<*>
        private var next = 0L

        init {
            val reader = LuminousRingReader(source = ring, maxEntriesPerPoll = 4096)
            val cls = Class.forName("com.voxmachinaaudio.player.ui.components.StageTicker")
            val ctor = cls.declaredConstructors.single { it.parameterCount == 6 }
            ctor.isAccessible = true
            tickerClass = cls
            // The look carries a ring (and with it three worker lanes): the class's @After releases it.
            val look = StageLook(EmblemGeometry(), EmblemSparkThrower(Random(5)), TrailRingTestSupport.ring())
            ticker = ctor.newInstance(reader, history, playingState, light, signals, look)
            frameCallback = cls.getDeclaredMethod("getFrameCallback").also { it.isAccessible = true }.invoke(ticker) as (Long) -> Unit
        }

        var playing: Boolean
            get() = playingState.value()
            set(v) { playingState.value = { v } }

        /** One frame [ms] after the last (the first frame is at 1 s). Points given are consumed by this one poll. */
        fun frame(ms: Float = 16.667f, points: List<Pt>? = null) {
            if (points != null) ring.points = points
            ring.nowNs += (ms * 1_000_000f).toLong()
            frameCallback(ring.nowNs)
            ring.points = emptyList()
        }

        fun frames(n: Int, ms: Float = 16.667f) = repeat(n) { frame(ms) }

        fun resetPicture() {
            tickerClass.getDeclaredMethod("resetPicture").also { it.isAccessible = true }.invoke(ticker)
        }

        /** The stage's swap (G4b): install [look] of [variant] on the SAME ticker, as `LaunchedEffect(renderer)` does. */
        fun useLook(look: StageLook<*>, variant: LuminousVariant) {
            tickerClass.getDeclaredMethod("useLook", StageLook::class.java, LuminousVariant::class.java)
                .also { it.isAccessible = true }.invoke(ticker, look, variant)
        }

        /** The Emblem's look, laid out on a 1000 x 800 stage (what the stage installs on a swap back). */
        fun emblemLook(): StageLook<*> = StageLook(EmblemGeometry().also { it.layout(1000f, 800f, 1f, 10f) }, EmblemSparkThrower(Random(5)), TrailRingTestSupport.ring())

        /** The Filament and Cog's look, laid out on a 1000 x 800 stage. */
        fun cogLook(seed: Int = 7): StageLook<*> = StageLook(FilamentGeometry().also { it.layout(1000f, 800f, 1f) }, CogSparkThrower(Random(seed)), TrailRingTestSupport.ring())

        /** [n] points of one shape, stamped one after another from [from]. */
        fun pts(n: Int, from: Int = 0, make: (Int) -> Pt = { Pt(it * 6L, minL = -0.5f, maxL = 0.5f, minR = -0.5f, maxR = 0.5f) }) = List(n) { make(from + it) }
    }

    private val full = { i: Int -> Pt(i * 6L, minL = -1f, maxL = 1f, minR = -1f, maxR = 1f) }

    // ---- K7: full scale from the flags only ----

    /**
     * TA1 (K7): through the real ticker: an entry with the positive flag on L, or on R, lights the ring (flash, sign +1);
     *   the negative flag on L or on R lights it with sign -1; both signs read +1; a float at exactly 1.0 and -1.0 on both
     *   channels with NO flag, however many, does not (flash 0, hold 0) though the thread reaches the top (the level is
     *   up and the present strand sits at full height); a flag on a point older than the 168-point window does not light
     *   it; the flagged point lands at its window index.
     */
    @Test
    fun fullScaleLightsFromTheRingsFlagsAndNeverFromTheFloat() {
        val loud = Rig()
        loud.frame(points = loud.pts(300, make = full))
        loud.frames(20)
        assertEquals(0f, loud.light.fullScale.flash, 0f)
        assertEquals(0f, loud.light.fullScale.hold, 0f)
        assertTrue("the thread reached full height: ${loud.light.ballistics.level}", loud.light.ballistics.level > 0.9f)

        val cases = listOf(
            LuminousRingFormat.FLAG_FS_POS_L to 1,
            LuminousRingFormat.FLAG_FS_POS_R to 1,
            LuminousRingFormat.FLAG_FS_NEG_L to -1,
            LuminousRingFormat.FLAG_FS_NEG_R to -1,
            (LuminousRingFormat.FLAG_FS_NEG_L or LuminousRingFormat.FLAG_FS_POS_R) to 1,
        )
        for ((flag, sign) in cases) {
            val r = Rig()
            val points = r.pts(300) { i -> Pt(i * 6L, minL = -0.2f, maxL = 0.2f, minR = -0.2f, maxR = 0.2f, flags = if (i == 299) flag else 0) }
            r.frame()   // prime: the first frame has no dt
            r.frame(points = points)
            assertTrue("flag $flag lights the ring: ${r.light.fullScale.flash}", r.light.fullScale.flash > 0.9f)
            assertEquals("flag $flag", sign, r.light.fullScale.flashSign)
            assertEquals("the newest point is the window's last", 167, r.light.fullScale.flashPoint)
            r.frames(5)
            assertTrue("and it burns on: ${r.light.fullScale.hold}", r.light.fullScale.hold > 0f)
        }

        val old = Rig()
        old.frame(points = old.pts(400) { i -> Pt(i * 6L, minL = -0.2f, maxL = 0.2f, flags = if (i == 100) LuminousRingFormat.FLAG_FS_POS_L else 0) })
        old.frames(10)
        assertEquals(0f, old.light.fullScale.flash, 0f)
        assertEquals(0f, old.light.fullScale.hold, 0f)
    }

    /**
     * TA1 (K7, R76, E8): DSD carries no full-scale ring: DSD-mode entries (DoP) whose density reaches 1.0 and whose flags are 0
     *   (the producer never sets one: luminous_ring.h I11) light nothing, the thread still draws the density, and the points are
     *   DSD (never PCM). Since R76 their zero-crossing field DOES drive the colour: 500 crossings over 6 stamps a point read as a
     *   rate far above the top of the centroid's range (2 MHz at the rig's 48 kHz stamp rate), so the warmth climbs from its 0.2
     *   start toward 1.0 (it is no longer pinned at 0.2); and a DSD stream with no crossings leaves the warmth at its 0.2 start.
     */
    @Test
    fun dsdLightsNoFullScaleRingDrawsDensityAndItsCrossingsDriveTheColour() {
        val r = Rig()
        r.frame(points = r.pts(300) { i ->
            Pt(i * 6L, minL = -1f, maxL = 1f, minR = -1f, maxR = 1f, mode = LuminousRingFormat.MODE_DSD_DOP, zeroCross = 500)
        })
        r.frames(60)
        assertEquals(0f, r.light.fullScale.flash, 0f)
        assertEquals(0f, r.light.fullScale.hold, 0f)
        assertTrue(r.light.strands.points > 0 && r.light.trailGain == 1f)
        assertTrue("it draws the density: ${r.light.ballistics.level}", r.light.ballistics.level > 0.9f)
        assertTrue("DSD crossings drive the warmth off its 0.2 start: ${r.light.ballistics.warmth}", r.light.ballistics.warmth > 0.5f)
        for (i in 0 until r.history.size) assertFalse(r.history.isPcmAt(i))

        val still = Rig()
        still.frame(points = still.pts(300) { i ->
            Pt(i * 6L, minL = -1f, maxL = 1f, minR = -1f, maxR = 1f, mode = LuminousRingFormat.MODE_DSD_DOP, zeroCross = 0)
        })
        still.frames(60)
        assertEquals("no crossings: the colour holds its start", 0.2f, still.light.ballistics.warmth, 0.001f)
    }

    // ---- K2: the frame clock, and only while playing ----

    /**
     * TA1 (K2): the stage's rings advance by the FRAME'S dt (irregular gaps of 10, 25, 7, 16, 120 and 33 ms; the 120 ms
     *   hitch is capped at 50 ms): the ticker's holder equals, to 1e-5, a standalone holder with the stage's rates
     *   stepped with exactly those capped dts; and with the engine not playing the rings stay at rest.
     */
    @Test
    fun theStageTurnsOnTheFrameClockAndOnlyWhilePlaying() {
        val r = Rig()
        val ref = TurningKinematics(floatArrayOf(3f, -2.2f, 3.8f), 0f, { 1f })
        var last = 0L
        val gaps = floatArrayOf(16.667f, 10f, 25f, 7f, 16f, 120f, 33f, 16.667f, 16.667f, 40f)
        for (g in gaps) {
            r.frame(g)
            val ns = r.ring.nowNs
            val dt = if (last == 0L) 0f else min(0.05f, (ns - last) / 1_000_000_000f)
            last = ns
            ref.stepPlaying(dt)
            assertEquals(ref.angle, r.light.kin.angle, 1e-5f)
            assertEquals(ref.extraAngles[0], r.light.kin.extraAngles[0], 1e-5f)
            assertEquals(ref.extraAngles[1], r.light.kin.extraAngles[1], 1e-5f)
            assertEquals(ref.velocity, r.light.kin.velocity, 1e-6f)
        }
        assertTrue(r.light.kin.angle > 0f)

        val paused = Rig(playing = false)
        paused.frames(120)
        assertEquals(0f, paused.light.kin.angle, 0f)
        assertEquals(0f, paused.light.kin.extraAngles[0], 0f)
        assertEquals(0f, paused.light.kin.velocity, 0f)
    }

    /** TA1 (K2, K11): pausing a wound-up stage brakes the rings on the frame clock within 0.3 s and they then stay still; resuming winds up again. */
    @Test
    fun pausingBrakesTheRingsAndPlayWindsThemUpAgain() {
        val r = Rig()
        r.frames(60)
        assertEquals(1f, r.light.kin.velocity, 0f)
        r.playing = false
        r.frames(30)
        assertEquals(0f, r.light.kin.velocity, 0f)
        val a = r.light.kin.angle
        r.frames(30)
        assertEquals(a, r.light.kin.angle, 0f)
        r.playing = true
        r.frames(10)
        assertTrue(r.light.kin.velocity in 0.1f..0.99f)
        assertTrue(r.light.kin.angle > a)
    }

    // ---- K3: the surge wiring ----

    /**
     * TA1 (K3): the prewarm opening kicks the surge on that frame; after 0.3 s of frames the rings run at about 4.1x and
     *   `speedNow` agrees; an idle stage never surges.
     */
    @Test
    fun theSurgeFollowsThePrewarmEdge() {
        val r = Rig()
        r.signals.displayIndex = 3
        r.signals.queueSize = 10
        r.frames(60)
        assertEquals(0f, r.light.surge.value, 0f)
        r.signals.prewarmActive = true
        r.frame()
        assertTrue("kicked: ${r.light.surge.value}", r.light.surge.value > 0.3f)
        r.frames(20)
        assertEquals(3.09f, r.light.surge.value, 0.1f)
        assertEquals(1f + r.light.surge.value, r.light.kin.speedNow(true), 1e-4f)
        assertTrue("the rings run faster: ${r.light.kin.speedNow(true)}", r.light.kin.speedNow(true) in 4.0f..4.3f)
    }

    /**
     * TA1 (K3): a skip (the display index moves with no marker): forward surges positive, a skip BACK surges negative and
     *   the outer ring then turns backward; a REFUSED skip (no index moves) never surges; a skip made inside the prewarm
     *   tail is the same single surge as the one the control rig makes without the skip (no double).
     */
    @Test
    fun aSkipSurgesByDirection_aRefusedSkipDoesNot_andNoDoubleInTheTail() {
        fun rig(index: Int): Rig = Rig().also { it.signals.entryId = 100L + index; it.signals.displayIndex = index; it.signals.queueSize = 10; it.frames(60) }

        val fwd = rig(3)
        fwd.signals.entryId = 104L; fwd.signals.displayIndex = 4
        fwd.frames(20)
        assertTrue("forward: ${fwd.light.surge.value}", fwd.light.surge.value > 2.5f)

        val back = rig(3)
        back.signals.entryId = 102L; back.signals.displayIndex = 2
        back.frames(20)
        assertTrue("backward: ${back.light.surge.value}", back.light.surge.value < -2.5f)
        val a0 = back.light.kin.angle
        back.frames(3)
        assertTrue("the ring turns backward", back.light.kin.angle < a0)

        val refused = rig(9)
        repeat(120) { refused.frame() }
        assertEquals("a refused skip never surges", 0f, refused.light.surge.value, 0f)

        val control = rig(3)
        control.signals.prewarmActive = true
        control.frames(50)
        val tail = rig(3)
        tail.signals.prewarmActive = true
        tail.frames(25)
        tail.signals.entryId = 104L; tail.signals.displayIndex = 4
        tail.frames(25)
        assertEquals("one surge, not two", control.light.surge.value, tail.light.surge.value, 1e-4f)
    }

    /**
     * TA1 (K3, K11): a paused stage does not surge (the kick is dropped, the pause brake holds), and a cold start
     *   (a session start in flight) HOLDS the surge for the sound: with the start in flight and the engine silent the value
     *   stays 0 for a second; when the start resolves and the engine plays, the kick lands (about 3.09 after 0.3 s).
     */
    @Test
    fun aPausedStageDoesNotSurge_andAColdStartWaitsForTheSound() {
        val paused = Rig(playing = false)
        paused.signals.displayIndex = 3
        paused.signals.queueSize = 10
        paused.frames(30)
        paused.signals.entryId = 104L
        paused.signals.displayIndex = 4
        paused.signals.prewarmActive = true
        paused.frames(90)
        assertEquals(0f, paused.light.surge.value, 0.001f)
        paused.playing = true
        paused.frames(60)
        assertEquals("a paused skip that stays paused never surges on a later resume", 0f, paused.light.surge.value, 0f)

        val cold = Rig(playing = false)
        cold.signals.displayIndex = 3
        cold.signals.queueSize = 10
        cold.frames(10)
        cold.signals.sessionStarting = true
        cold.frames(60)
        assertEquals("held while the start is in flight", 0f, cold.light.surge.value, 0f)
        cold.playing = true
        cold.signals.sessionStarting = false
        cold.frames(20)
        assertEquals("the cold-start kick landed with the sound", 3.09f, cold.light.surge.value, 0.1f)
    }

    /**
     * TA1 (cure D1, HERETICAL gap): a skip whose identity change lands inside a not-live gap (the heretical stop /
     *   advance / play: the engine reads not playing for a few frames) still surges: the kick is held and lands when the
     *   engine plays again within a second; a paused change that resumes after 1.5 s does not.
     */
    @Test
    fun aKickInsideANotLiveGapStillSurgesWhenPlayResumesWithinASecond() {
        val r = Rig()
        r.signals.entryId = 103L; r.signals.displayIndex = 3; r.signals.queueSize = 10
        r.frames(60)
        r.playing = false
        r.frames(5)
        r.signals.entryId = 104L; r.signals.displayIndex = 4
        r.frames(10)
        assertEquals("held, not surging while silent", 0f, r.light.surge.value, 0.001f)
        r.playing = true
        r.frames(20)
        assertTrue("landed on the first live tick: ${r.light.surge.value}", r.light.surge.value > 2.5f)

        val late = Rig()
        late.signals.entryId = 103L; late.signals.displayIndex = 3; late.signals.queueSize = 10
        late.frames(60)
        late.playing = false
        late.signals.entryId = 104L; late.signals.displayIndex = 4
        late.frames(90)
        late.playing = true
        late.frames(30)
        assertEquals(0f, late.light.surge.value, 0f)
    }

    /** TA1 (R9, through the ticker): a prewarm followed by its crossfade surges ONCE: the surge value matches a control that never sees the crossfade. */
    @Test
    fun aPrewarmThenItsCrossfadeSurgesOnce() {
        fun run(crossfade: Boolean): Float {
            val r = Rig()
            r.signals.entryId = 103L; r.signals.displayIndex = 3; r.signals.queueSize = 10
            r.frames(60)
            r.signals.prewarmActive = true
            r.frames(30)
            r.signals.crossfading = crossfade
            r.frames(30)
            return r.light.surge.value
        }
        assertEquals(run(false), run(true), 1e-5f)
    }

    /**
     * TA1 (R10, through the ticker): a restart (a backward dispatch no identity change answers within 0.8 s) whips each
     *   ring backward 180 degrees relative to a control and never surges; a tap-seek forward whips +180 on the outer
     *   ring and the full-scale ring and -180 on the band.
     */
    @Test
    fun aRestartAndATapSeekWhipTheRingsThroughTheStage() {
        fun rig(): Rig = Rig().also { it.signals.entryId = 103L; it.signals.displayIndex = 3; it.signals.queueSize = 10; it.frames(60) }
        val control = rig()
        control.frames(90)
        val restart = rig()
        restart.signals.skipDispatchDir = -1
        restart.signals.skipDispatchCount++
        restart.frames(90)
        assertEquals("a restart never surges", 0f, restart.light.surge.value, 0f)
        assertEquals(-180f, restart.light.kin.angle - control.light.kin.angle, 0.1f)
        assertEquals(180f, restart.light.kin.extraAngles[0] - control.light.kin.extraAngles[0], 0.1f)

        val tap = rig()
        tap.signals.tapSeekDir = 1f
        tap.signals.tapSeekCount++
        tap.frames(30)
        val ctl = rig()
        ctl.frames(30)
        assertEquals(180f, tap.light.kin.angle - ctl.light.kin.angle, 0.1f)
        assertEquals(-180f, tap.light.kin.extraAngles[0] - ctl.light.kin.extraAngles[0], 0.1f)
        assertEquals(180f, tap.light.kin.extraAngles[1] - ctl.light.kin.extraAngles[1], 0.1f)
        assertEquals(0f, tap.light.surge.value, 0f)
    }

    /** TA1 (cure): pausing mid-brake and resuming throws no sparks at the resume (the speed jump from v to v squared is no shed). */
    @Test
    fun resumingMidBrakeThrowsNoSparks() {
        val r = Rig()
        r.frames(60)
        r.playing = false
        r.frames(6)                       // v about 0.67: the brake threw sparks
        assertTrue("the brake threw sparks: ${r.light.kin.sparks.size}", r.light.kin.sparks.size > 0)
        r.light.kin.sparks.clear()
        r.playing = true
        r.frame()
        assertEquals("no spark at the resume instant", 0, r.light.kin.sparks.size)
    }

    /** TA1 (cure): a DSD entry carrying a full-scale flag bit lights nothing (the hit requires PCM), through the real ticker. */
    @Test
    fun aFlaggedDsdPointLightsNothing() {
        val r = Rig()
        r.frame()
        r.frame(points = r.pts(300) { i ->
            Pt(i * 6L, minL = -0.5f, maxL = 0.5f, mode = LuminousRingFormat.MODE_DSD_DOP, flags = LuminousRingFormat.FLAG_FS_POS_L)
        })
        r.frames(5)
        assertEquals(0f, r.light.fullScale.flash, 0f)
    }

    /** TA1 (cure): `resetPicture` on the real ticker seeds the hush from the engine: paused with a track loaded starts hushed (1.0), playing starts lifted. */
    @Test
    fun resetPictureSeedsTheHushFromThePlayingTruth() {
        for ((playing, want) in listOf(false to 1f, true to 0f)) {
            val r = Rig(playing = playing)
            r.signals.displayIndex = 3
            r.resetPicture()
            assertEquals("playing=$playing", want, r.light.hush, 0f)
            r.frame()
            r.frame()
            if (!playing) assertTrue(r.light.hush > 0.98f) else assertEquals(0f, r.light.hush, 0.001f)
        }
    }

    /**
     * TA1 (Errant cure, through the ticker): a repeat-one forward skip (`restartCount` bump) whips each ring backward 180
     *   degrees at once and never surges; the HERETICAL cold start (`sessionActive` rising with no `starting`) surges once
     *   when the engine plays; a tap-seek that re-opens the prewarm window inside its 1.5 s hold surges nothing, while
     *   the same prewarm with no seek does.
     */
    @Test
    fun repeatOneColdStartAndSeekReentryThroughTheStage() {
        fun rig(): Rig = Rig().also { it.signals.entryId = 103L; it.signals.displayIndex = 3; it.signals.queueSize = 10; it.signals.sessionActive = true; it.frames(60) }
        val control = rig()
        control.frames(30)
        val repeat1 = rig()
        repeat1.signals.restartCount++
        repeat1.frames(30)
        assertEquals(0f, repeat1.light.surge.value, 0f)
        assertEquals(-180f, repeat1.light.kin.angle - control.light.kin.angle, 0.1f)

        val cold = Rig(playing = false)
        cold.signals.entryId = 103L; cold.signals.displayIndex = 3; cold.signals.queueSize = 10
        cold.frames(30)
        cold.signals.sessionActive = true
        cold.playing = true
        cold.frames(20)
        assertTrue("the heretical cold start surged: ${cold.light.surge.value}", cold.light.surge.value > 2.5f)

        val seek = rig()
        seek.signals.tapSeekDir = 1f
        seek.signals.tapSeekCount++
        seek.frames(5)
        seek.signals.prewarmActive = true
        seek.frames(30)
        assertEquals("a seek re-opened the prewarm: no surge", 0f, seek.light.surge.value, 0f)
        val noSeek = rig()
        noSeek.signals.prewarmActive = true
        noSeek.frames(30)
        assertTrue(noSeek.light.surge.value > 1f)
    }

    // ---- K8: the points, their folded fields, and the epoch ----

    /**
     * TA1 (K8): after 30 frames of 500 points (15 000 heard points; the history keeps 13 368) the history and its
     *   folded fields are index for index the same point (the side energy encodes the point: sideSq = i,
     *   end = 6 (i + 1)); all trimmed together. An EPOCH change then clears them and is a NEW STREAM for the trails (R53:
     *   the light's `streamEpoch` follows the history's clear count, so every stamp of the old stream fades; nothing is
     *   drawn across an epoch), and the audio clock restarts with it. A lap clears them too, and an unowned ring.
     */
    @Test
    fun theFoldedFieldsTrimWithThePoints_andAnEpochLeavesNoTrail() {
        val r = Rig()
        for (f in 0 until 30) {
            r.frame(points = r.pts(500, from = f * 500) { i -> Pt(i * 6L, minL = -0.5f, maxL = 0.5f, sideSq = i.toFloat()) })
        }
        assertEquals(LuminousStrands.RETAIN_POINTS, r.history.size)
        for (k in 0 until r.history.size) {
            val i = (r.history.endAt(k) / 6L).toInt() - 1
            assertEquals("point $k", i.toFloat(), r.history.sideSqAt(k), 0f)
            assertEquals(6, r.history.framesAt(k))
        }
        assertEquals(15_000 - LuminousStrands.RETAIN_POINTS, (r.history.endAt(0) / 6L).toInt() - 1)
        val stream = r.light.streamEpoch
        assertEquals(r.history.clears, stream)
        assertTrue("15 000 heard points are 1.875 s of audio: ${r.light.audioSeconds}", r.light.audioSeconds > 1.8)

        r.ring.epoch = 2
        r.frame(points = r.pts(10))
        assertEquals(10, r.history.size)
        assertNotEquals("the epoch is a new stream", stream, r.light.streamEpoch)
        assertTrue("and the audio clock restarted: ${r.light.audioSeconds}", r.light.audioSeconds < 0.01)
        r.frames(10)
        assertEquals(r.history.clears, r.light.streamEpoch)

        r.ring.lapped = true
        r.frame(points = r.pts(5))
        assertEquals("a lap clears the history, then the 5 new points", 5, r.history.size)
        r.ring.lapped = false
        r.ring.owned = false
        r.frame()
        assertEquals(0, r.history.size)
    }

    // ---- G4b: the variant swap and the cog's turning, through the real ticker ----

    private fun cogRig(playing: Boolean = true): Rig = Rig(playing).also {
        it.useLook(it.cogLook(), LuminousVariant.FILAMENT_COG)
        it.signals.entryId = 103L; it.signals.displayIndex = 3; it.signals.queueSize = 10; it.signals.sessionActive = true
        it.frames(60)
    }

    /** The frame's capped dt as the ticker takes it, for a reference holder stepped beside the stage's. */
    private class DtTape(private val ring: Ring) {
        private var last = 0L
        fun next(): Float {
            val ns = ring.nowNs
            val dt = if (last == 0L) 0f else min(0.05f, (ns - last) / 1_000_000_000f)
            last = ns
            return dt
        }
    }

    /**
     * TA1 (V2, V1): a swap of the renderer mid-stream, through the real ticker, changes the renderer only. With 2000
     *   points heard (the history keeps the retained window), a settled thread, palette and trails, `useLook` from the Emblem to the Filament and Cog and back:
     *   the history holds the same points (size, and every end stamp, min, side energy), the ballistics level, the trail
     *   gain, the stream and the audio clock, the hush and the thread's colours are exactly as they were; the next frame polls on
     *   (ten more points are appended to the same history, none lost); and the surge MARKERS survive: a skip made after
     *   the swap surges (a reset marker would see its first index and surge nothing) while a refused skip still does not.
     */
    @Test
    fun aVariantSwapKeepsTheHistoryTheTrailsTheColoursAndTheMarkers() {
        val r = Rig()
        r.signals.entryId = 103L; r.signals.displayIndex = 3; r.signals.queueSize = 10; r.signals.sessionActive = true
        r.light.colours.setTargets(intArrayOf(10, 20, 30, 200, 210, 220))
        repeat(600) { r.light.colours.step(1f / 60f) }
        r.frame(points = r.pts(2000) { i -> Pt(i * 6L, minL = -0.5f, maxL = 0.5f, minR = -0.4f, maxR = 0.4f, sideSq = i.toFloat(), zeroCross = 2) })
        r.frames(60)
        val n = r.history.size
        assertEquals("the history keeps the window the stage retains (R53)", LuminousStrands.RETAIN_POINTS, n)
        val ends = LongArray(n) { r.history.endAt(it) }
        val mins = FloatArray(n) { r.history.minAt(it) }
        val sides = FloatArray(n) { r.history.sideSqAt(it) }
        val level = r.light.ballistics.level
        val trailGain = r.light.trailGain
        val stream = r.light.streamEpoch
        val audio = r.light.audioSeconds
        val hush = r.light.hush
        val dark = r.light.colours.mix(0f, 1f)
        val bright = r.light.colours.mix(1f, 1f)
        assertTrue("settled: $level", level > 0.3f && trailGain == 1f && audio > 0.0)
        assertEquals(LuminousExposure.CEILING, r.light.exposure.ceiling, 0f)

        for ((look, variant) in listOf(r.cogLook() to LuminousVariant.FILAMENT_COG, r.emblemLook() to LuminousVariant.EMBLEM, r.cogLook() to LuminousVariant.FILAMENT_COG)) {
            r.useLook(look, variant)
            assertEquals("$variant: the same points", n, r.history.size)
            for (k in 0 until n) {
                assertEquals(ends[k], r.history.endAt(k))
                assertEquals(mins[k], r.history.minAt(k), 0f)
                assertEquals(sides[k], r.history.sideSqAt(k), 0f)
            }
            assertEquals(level, r.light.ballistics.level, 0f)
            assertEquals(trailGain, r.light.trailGain, 0f)
            assertEquals("$variant: the same stream", stream, r.light.streamEpoch)
            assertEquals("$variant: the same audio clock", audio, r.light.audioSeconds, 0.0)
            assertEquals(hush, r.light.hush, 0f)
            assertEquals(dark, r.light.colours.mix(0f, 1f))
            assertEquals(bright, r.light.colours.mix(1f, 1f))
            assertEquals(variant, r.light.variant)
            assertEquals(variant.exposureCeiling, r.light.exposure.ceiling, 0f)
        }
        // The stream carries on across the swap: ten more points join the same history.
        r.frame(points = r.pts(10, from = 2000) { i -> Pt(i * 6L, minL = -0.5f, maxL = 0.5f) })
        assertEquals("the retained window, with the newest point at its end", n, r.history.size)
        assertEquals(2010 * 6L, r.history.endAt(r.history.size - 1))
        assertEquals("the stream is the same one", stream, r.light.streamEpoch)
        assertTrue("and the clock carried on: ${r.light.audioSeconds}", r.light.audioSeconds > audio)

        // The markers kept their last index: a skip after the swaps surges; a refused one does not.
        r.signals.entryId = 104L; r.signals.displayIndex = 4
        r.frames(20)
        assertTrue("a skip after a swap still surges: ${r.light.surge.value}", r.light.surge.value > 2.5f)
        val refused = Rig().also { it.signals.entryId = 109L; it.signals.displayIndex = 9; it.signals.queueSize = 10; it.frames(10) }
        refused.useLook(refused.cogLook(), LuminousVariant.FILAMENT_COG)
        refused.frames(60)
        assertEquals(0f, refused.light.surge.value, 0f)
    }

    /**
     * TA1 (V2, V5): the swap rests the turning and drops the surge (the Light's `selectVariant`): in the middle of a surge
     *   (the prewarm edge, 3.09 after 0.3 s) the swap to the cog zeroes the surge and the active holder's velocity, and
     *   within 0.3 s of frames the cog is wound up again; a swap to the SAME variant touches nothing. The ceiling follows
     *   the variant: 0.2 over the Emblem's bore, 0.12 over the whole stage, and back.
     */
    @Test
    fun aSwapRestsTheTurningAndTheSurge_andTheCeilingFollowsTheVariant() {
        val r = Rig()
        r.signals.displayIndex = 3; r.signals.queueSize = 10
        r.frames(60)
        r.signals.prewarmActive = true
        r.frames(20)
        assertEquals(3.09f, r.light.surge.value, 0.1f)
        assertEquals(0.2f, r.light.exposure.ceiling, 0f)
        r.useLook(r.emblemLook(), LuminousVariant.EMBLEM)   // the same variant: no reset
        assertEquals("the same variant changes nothing", 3.09f, r.light.surge.value, 0.1f)
        r.useLook(r.cogLook(), LuminousVariant.FILAMENT_COG)
        assertEquals(0f, r.light.surge.value, 0f)
        assertEquals(0f, r.light.kin.velocity, 0f)
        assertEquals(0.12f, r.light.exposure.ceiling, 0f)
        assertEquals("the cog's holder carries its far cogs' angles (R69), never the Emblem's rings", FarCogs.COUNT, r.light.kin.extraAngles.size)
        r.frames(20)
        assertEquals("wound up again within 0.3 s", 1f, r.light.kin.velocity, 0f)
        assertEquals("the prewarm edge was seen once: no second surge", 0f, r.light.surge.value, 0.001f)
        r.useLook(r.emblemLook(), LuminousVariant.EMBLEM)
        assertEquals(0.2f, r.light.exposure.ceiling, 0f)
        assertEquals(2, r.light.kin.extraAngles.size)
        assertEquals(0f, r.light.kin.velocity, 0f)
    }

    /**
     * TA1 (V5, K2): the cog's instance turns at ONE degree a second at cruise, winds up and coasts by the foundation's own
     *   law, on the frame's dt (irregular gaps, the 120 ms hitch capped at 50): its angle and velocity equal a standalone
     *   `TurningKinematics(1 deg/s)` stepped with the same capped dts, through the wind-up, over a second of cruise (1.00
     *   degree) and through a pause's coast (stepBraking); and it is at rest while the engine does not play.
     */
    @Test
    fun theCogTurnsAtOneDegreePerSecond_windsUpAndCoastsByTheFoundationsLaw() {
        val r = Rig()
        r.useLook(r.cogLook(), LuminousVariant.FILAMENT_COG)
        val ref = TurningKinematics(floatArrayOf(1f), 0f, { 1f })
        val tape = DtTape(r.ring)
        val gaps = floatArrayOf(16.667f, 10f, 25f, 7f, 16f, 120f, 33f, 16.667f, 16.667f, 40f)
        for (g in gaps) {
            r.frame(g)
            ref.stepPlaying(tape.next())
            assertEquals(ref.angle, r.light.kin.angle, 1e-5f)
            assertEquals(ref.velocity, r.light.kin.velocity, 1e-6f)
        }
        repeat(30) { r.frame(); ref.stepPlaying(tape.next()) }
        assertEquals(1f, r.light.kin.velocity, 0f)
        val a0 = r.light.kin.angle
        repeat(60) { r.frame(); ref.stepPlaying(tape.next()) }
        assertEquals("one degree a second at cruise", 1.0f, r.light.kin.angle - a0, 0.01f)
        assertEquals(ref.angle, r.light.kin.angle, 1e-4f)

        r.playing = false
        repeat(12) { r.frame(); ref.stepBraking(tape.next()) }
        assertEquals("coasting follows velocity linearly: ${ref.velocity}", ref.angle, r.light.kin.angle, 1e-5f)
        assertEquals(ref.velocity, r.light.kin.velocity, 1e-6f)
        r.frames(30)
        assertEquals(0f, r.light.kin.velocity, 0f)

        val paused = Rig(playing = false)
        paused.useLook(paused.cogLook(), LuminousVariant.FILAMENT_COG)
        paused.frames(120)
        assertEquals(0f, paused.light.kin.angle, 0f)
    }

    /**
     * TA1 (V5): the cog's instance shares no state with the Emblem's (nor the player cog's: a separate holder built in
     *   the light): turn the Emblem a second, swap to the cog and turn it for two, swap back: the Emblem's three angles
     *   are EXACTLY what they were, and the cog's holder was the one that moved.
     */
    @Test
    fun theCogInstanceSharesNoStateWithTheEmblemInstance() {
        val r = Rig()
        r.frames(60)
        val angle = r.light.kin.angle
        val ex0 = r.light.kin.extraAngles[0]
        val ex1 = r.light.kin.extraAngles[1]
        assertTrue(angle > 2f && ex0 < -1f && ex1 > 3f)
        r.useLook(r.cogLook(), LuminousVariant.FILAMENT_COG)
        r.frames(120)
        assertTrue("the cog turned: ${r.light.kin.angle}", r.light.kin.angle > 1.5f && r.light.kin.angle < 2.2f)
        assertNotEquals(angle, r.light.kin.angle)
        r.useLook(r.emblemLook(), LuminousVariant.EMBLEM)
        assertEquals(angle, r.light.kin.angle, 0f)
        assertEquals(ex0, r.light.kin.extraAngles[0], 0f)
        assertEquals(ex1, r.light.kin.extraAngles[1], 0f)
    }

    /** TA1 (V5, L7): the Emblem at cruise turns 3, -2.2 and 3.8 degrees a second, the cog 1 (the rates the swap selects). */
    @Test
    fun theSwapSelectsTheRatesOfEachRenderer() {
        val r = Rig()
        r.frames(60)
        val a = r.light.kin.angle; val b = r.light.kin.extraAngles[0]; val c = r.light.kin.extraAngles[1]
        r.frames(60)
        assertEquals(3.0f, r.light.kin.angle - a, 0.02f)
        assertEquals(-2.2f, r.light.kin.extraAngles[0] - b, 0.02f)
        assertEquals(3.8f, r.light.kin.extraAngles[1] - c, 0.02f)
        r.useLook(r.cogLook(), LuminousVariant.FILAMENT_COG)
        r.frames(30)
        val d = r.light.kin.angle
        r.frames(60)
        assertEquals(1.0f, r.light.kin.angle - d, 0.01f)
    }

    /**
     * TA1 (V5, R10, L7): the surge and the gestures turn the cog too, on the frame clock: after the prewarm edge the
     *   cog's step per frame is exactly `dt * 1 deg/s * (1 + surge)` (cruise, v = 1); a tap-seek forward whips it +180
     *   degrees relative to a control, one back -180, a restart -180 and surges nothing; the embers it sheds under the
     *   surge are the cog's (each lives 0.9 to 1.95 s), at most 160.
     */
    @Test
    fun theSurgeAndTheGesturesTurnTheCogToo_andItsEmbersAreTheCogs() {
        val r = cogRig()
        r.signals.prewarmActive = true
        r.frames(20)
        val s = r.light.surge.value
        assertEquals(3.09f, s, 0.1f)
        assertTrue("the cog runs faster: ${r.light.kin.speedNow(true)}", r.light.kin.speedNow(true) in 4.0f..4.3f)
        val a0 = r.light.kin.angle
        r.frame()
        assertEquals(0.016667f * (1f + r.light.surge.value), r.light.kin.angle - a0, 2e-4f)
        assertTrue("embers fly under the surge: ${r.light.kin.sparks.size}", r.light.kin.sparks.size in 1..CogSparkThrower.MAX_SPARKS)
        for (i in 0 until r.light.kin.sparks.size) {
            val life = r.light.kin.sparks[i].maxLife
            assertTrue("an ember lives 0.9 to 1.95 s: $life", life in 0.9f..1.95f)
        }

        val control = cogRig()
        control.frames(30)
        val tap = cogRig()
        tap.signals.tapSeekDir = 1f
        tap.signals.tapSeekCount++
        tap.frames(30)
        assertEquals("a tap-seek forward whips the cog +180", 180f, tap.light.kin.angle - control.light.kin.angle, 0.1f)
        assertEquals(0f, tap.light.surge.value, 0f)
        val back = cogRig()
        back.signals.tapSeekDir = -1f
        back.signals.tapSeekCount++
        back.frames(30)
        assertEquals("a tap-seek back whips it -180", -180f, back.light.kin.angle - control.light.kin.angle, 0.1f)
        val restart = cogRig()
        restart.signals.skipDispatchDir = -1
        restart.signals.skipDispatchCount++
        restart.frames(90)
        val ctl = cogRig()
        ctl.frames(90)
        assertEquals("a restart whips the cog backward", -180f, restart.light.kin.angle - ctl.light.kin.angle, 0.1f)
        assertEquals(0f, restart.light.surge.value, 0f)
        assertEquals("the cog's holder carries its far cogs' angles (R69), never the Emblem's rings", FarCogs.COUNT, restart.light.kin.extraAngles.size)
    }

    /**
     * TA1 (V6, K7): full scale still steps on the cog's stage: a point with the ring's positive full-scale FLAG lights
     *   `LuminousFullScale` (flash, sign, hold) though this renderer draws no ring; a flag-free float at 1.0 does not.
     */
    @Test
    fun fullScaleStillStepsUnderTheCogRenderer() {
        val r = Rig()
        r.useLook(r.cogLook(), LuminousVariant.FILAMENT_COG)
        r.frame()
        r.frame(points = r.pts(300) { i -> Pt(i * 6L, minL = -0.2f, maxL = 0.2f, minR = -0.2f, maxR = 0.2f, flags = if (i == 299) LuminousRingFormat.FLAG_FS_POS_L else 0) })
        assertTrue("the flag lit it: ${r.light.fullScale.flash}", r.light.fullScale.flash > 0.9f)
        assertEquals(1, r.light.fullScale.flashSign)
        r.frames(5)
        assertTrue(r.light.fullScale.hold > 0f)
        val loud = Rig()
        loud.useLook(loud.cogLook(), LuminousVariant.FILAMENT_COG)
        loud.frame(points = loud.pts(300, make = full))
        loud.frames(20)
        assertEquals(0f, loud.light.fullScale.flash, 0f)
    }

    /**
     * TA1 (V2 / V8, D1 regression, cured): swapping BACK to the Emblem must not throw a burst of embers. The stage keeps
     *   ONE `EmblemRenderer` (its thrower holds `lastV` and `debt`) while the cog's renderer is rebuilt on every swap; `useLook`
     *   resets neither the thrower of the look it installs nor its `lastV`, so the Emblem thrower resumes with the speed
     *   it had when it was swapped out (1.0 at cruise) against a holder the swap has just rested (about 0.003): the
     *   thrower reads that as a brake shed of (1.0 - 0.003) / dt and throws about 41 embers on the first frame back (up to
     *   the 160 cap if the swap was mid-surge).
     *   CURED at the G4b fix pass: `useLook` calls `next.resetSparks()`. Asserts no embers on the first frame back, at
     *   cruise and in the middle of a surge (the cap's worth would have flown).
     */
    @Test
    fun swappingBackToTheEmblemThrowsNoBurstOfEmbers() {
        val r = Rig()
        val emblem = r.emblemLook()
        r.useLook(emblem, LuminousVariant.EMBLEM)
        r.frames(60)
        assertEquals(1f, r.light.kin.speedNow(true), 0f)
        r.useLook(r.cogLook(), LuminousVariant.FILAMENT_COG)
        r.frames(30)
        r.useLook(emblem, LuminousVariant.EMBLEM)
        r.frame()
        assertEquals("no brake shed was ever seen: no embers", 0, r.light.kin.sparks.size)

        // Mid-surge: the Emblem's thrower last saw about 4x; the swap rests the holder; the first frame back throws nothing.
        val s = Rig()
        val e2 = s.emblemLook()
        s.useLook(e2, LuminousVariant.EMBLEM)
        s.signals.displayIndex = 3; s.signals.queueSize = 10
        s.frames(60)
        s.signals.prewarmActive = true
        s.frames(20)
        assertTrue("surging: ${s.light.surge.value}", s.light.surge.value > 2.5f)
        s.useLook(s.cogLook(), LuminousVariant.FILAMENT_COG)
        s.frames(5)
        s.useLook(e2, LuminousVariant.EMBLEM)
        s.frame()
        assertEquals("mid-surge swap back: no burst", 0, s.light.kin.sparks.size)
        // And the cog's: a fresh look each time, but a re-installed one is reset too.
        val c = s.cogLook()
        s.useLook(c, LuminousVariant.FILAMENT_COG)
        s.frames(30)
        s.useLook(s.emblemLook(), LuminousVariant.EMBLEM)
        s.useLook(c, LuminousVariant.FILAMENT_COG)
        s.frame()
        assertEquals("the cog re-installed: no burst", 0, s.light.kin.sparks.size)
    }

    // ---- structural pins that do not belong to the G3 pin ----

    private fun String.code() = replace("\r\n", "\n").lines().filter { !it.trim().startsWith("//") && !it.trim().startsWith("*") && !it.trim().startsWith("/*") }.joinToString("\n")

    /**
     * TA1 (structural; K2, K12): the stage's own code (`LuminousStage`, `LuminousLight`, the Emblem, the effects) never
     *   calls the cog's clocked loops (`runTurning`, `runScrubJerk`, `runWhip`, `runSparkPhysics`, `runHeatDecayAndWisps`,
     *   `runHeatFlips`), never waits on `delay(`, `withInfiniteAnimationFrameNanos` or reads the wall clock
     *   (`currentTimeMillis`, `nanoTime`): the frame clock ONLY; and nothing in them draws or names text (`drawText`,
     *   `TextPaint`, `Text(`, a track title): LUMINOUS names no track (R3).
     */
    @Test
    fun theStageUsesTheFrameClockOnlyAndNamesNoTrack() {
        val files = listOf(
            "LuminousStage.kt", "LuminousLight.kt", "LuminousEmblem.kt", "LuminousEffects.kt", "LuminousSurgeMarkers.kt", "LuminousGestures.kt",
            "LuminousFilamentCog.kt", "LuminousThread.kt", "LuminousVariant.kt",
        )
        for (f in files) {
            // C4: the stage's one `delay` is the floor effect's settle (a collectLatest wait on a layout figure, not a frame loop).
            val code = MainSource.read("ui/components/$f").code().replace("if (!metal.floorPx.isInfinite()) delay(FLOOR_SETTLE_MS)", "")
            for (banned in listOf("runTurning(", "runScrubJerk(", "runWhip(", "runSparkPhysics(", "runHeatDecayAndWisps(", "runHeatFlips(", "delay(", "withInfiniteAnimationFrameNanos", "currentTimeMillis", "nanoTime", "Thread.sleep")) {
                assertFalse("$f must not use $banned", code.contains(banned))
            }
            for (banned in listOf("drawText(", "TextPaint", "Text(", "BasicText", ".title", "drawTextRun", "StaticLayout")) {
                assertFalse("$f must not name the track: $banned", code.contains(banned))
            }
        }
    }

    /**
     * TA1 (structural; K6; R55 re-pin): the lit background is ONE plain draw per cover: ONE `DST_IN` (the paint's
     *   `ComposeShader` of the cover and the worker's light field), ONE `drawRect`, and NO offscreen layer, `dstInLayer`
     *   or live blur (`blurredAlphaLayer`); the mask's blur is a fraction of the box's short side, handed to the worker
     *   as `maskSigmaPx`; on the screen the lit background has exactly one call site, gated on the light, and the light
     *   exists only when not embedded and while the fade or LUMINOUS is live (NORMAL, COLLAPSED and the embedded pane
     *   carry nothing of it).
     */
    @Test
    fun theLitMaskIsOneDstInShaderAndLivesOnlyInLuminous() {
        val fx = MainSource.read("ui/components/LuminousEffects.kt").code()
        assertEquals(1, Regex("""BlendMode\.DST_IN""").findAll(fx).count())
        assertEquals(1, Regex("""\bComposeShader\(""").findAll(fx).count())
        assertEquals("one plain draw per cover", 1, Regex("""canvas\.drawRect\(""").findAll(fx).count())
        assertEquals(0, Regex("""CompositingStrategy\.Offscreen""").findAll(fx).count())
        assertEquals(0, Regex("""dstInLayer""").findAll(fx).count())
        assertEquals(0, Regex("""blurredAlphaLayer""").findAll(fx).count())
        assertTrue(fx.contains("light.maskSigmaPx = "))
        assertTrue(fx.contains("MASK_BLUR_FRACTION"))
        val screen = MainSource.read("ui/screens/NowPlayingScreen.kt").code()
        assertEquals(1, Regex("""\bLuminousLitBackground\(""").findAll(screen).count())
        assertTrue(screen.contains("val luminousLight = if (!embedded && luminousFading) remember { LuminousLight() } else null"))
        val lit = screen.substringBefore("LuminousLitBackground(").takeLast(120)
        assertTrue("gated on the light: $lit", lit.contains("if (luminousLight != null) {"))
    }
}
