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

import android.graphics.Bitmap
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/**
 * Rite of the Luminous Immersion, R53 -- the ring of trail stamps, RUN under Robolectric's native graphics (the worker bakes ALPHA_8 fields, which the legacy shadows cannot read back) with its real worker. Audio time is
 * virtual: a tick appends the points of its milliseconds (8 a millisecond) to the history and steps the light; the bench
 * then waits out the worker (a no-op task on its single-thread executor), so what the ring took in is deterministic.
 * Pixels are not asserted: the ring's bookkeeping and its bitmaps' lifecycle are.
 *
 * TA1: (a) one stamp per 50 ms of audio time; (b) never more than 24 live, none older than 1.15 s; (c) a retired bitmap is
 *   recycled at once (no quarantine), and nothing live is ever recycled; (d) after a stream change (the
 *   history cleared) the old stamps' fade falls by dt / 150 ms a tick, derived from the epoch mismatch; (e) `release`
 *   stops the worker, frees every bitmap, and a restart begins empty.
 * TA3: R53 (B + C). NOT covered: any pixel; the draw (`LuminousThreadPainter`).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33])
class LuminousTrailRingTest {

    @After
    fun releaseRings() = TrailRingTestSupport.releaseAll()

    private companion object {
        val LANES = listOf("crispLane", "fieldLane", "stampLane")
    }

    private class Geo : StageGeometry {
        override val boreArea = 10_000f
        override val vanishX = 50f
        override val vanishY = 20f
        override val density = 2f
        override fun x(u: Float) = u * 100f
        override fun centreY(u: Float) = 50f
        override fun half(u: Float) = 40f
        override fun ribbonFloor(h: Float) = 0.5f
    }

    private inner class Bench {
        val ring = TrailRingTestSupport.ring()
        val history = LuminousPointHistory()
        val light = LuminousLight()
        private val geo = Geo()
        private var points = 0L

        init { append(400) }

        private fun append(n: Int) = repeat(n) {
            points++
            history.append(points * 6L, -0.4f, 0.4f, 0f, 6, 0, 0, true)
        }

        /** One tick of [ms] audio milliseconds and [dt] frame seconds; the worker is waited out afterwards (unless [wait] is false). */
        fun tick(ms: Int = 10, dt: Float = ms / 1000f, wait: Boolean = true) {
            append(ms * 8)
            light.update(dt, true, true, true, history, history.size, 48_000L, geo, 10_000f, ring)
            if (wait) settle()
        }

        fun settle() {
            for (name in LANES) laneExecutor(ring, name)?.submit {}?.get(10, TimeUnit.SECONDS)
        }

        fun live(): List<TrailStamp> = List(ring.stampCount) { ring.stampAt(it) }
    }

    private fun stampBitmaps(s: TrailStamp): List<Bitmap> = ArrayList<Bitmap>().also { out -> s.bitmaps { out.add(it) } }

    private fun presentBitmaps(p: PresentSprites): List<Bitmap> = ArrayList<Bitmap>().also { out ->
        p.crisp?.let { out.add(it.bitmap) }
        p.fields?.bitmaps { out.add(it) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(target: Any, name: String): T =
        target.javaClass.getDeclaredField(name).also { it.isAccessible = true }.get(target) as T

    /** The executor of one of the ring's three lanes (null until the lane's first post, and after the lane is stopped). */
    private fun laneExecutor(ring: LuminousTrailRing, lane: String): ExecutorService? = field<ExecutorService?>(field<Any>(ring, lane), "executor")

    @Test
    fun theConstantsHoldTheirValues() {
        assertEquals(0.05f * 23, LuminousTrailRing.STALE_STAMP_S, 1e-6f)
        assertEquals(0.15f, LuminousTrailRing.FADE_S, 0f)
        assertEquals(0.05f, LuminousStrands.AGE_STEP_S, 0f)
        assertEquals(24, LuminousTrailRing.RING_MAX)
        assertEquals(22, LuminousTrailRing.LAST_SLOT)
        assertEquals(4, LuminousTrailRing.FILL_SLOTS)
        assertEquals(18, LuminousTrailRing.TAPER_FROM_SLOT)
        assertEquals(6, MASK_EVERY)
        assertEquals(3, BLOOM_EVERY)
    }

    /**
     * TA1 (a, b): over 3 s of audio in 10 ms ticks, the stamps' births are one per 50 ms (each gap between 50 and 60 ms:
     *   the audio clock is sampled by the tick, and the float step sits a hair above the double 0.05), about 60 in all;
     *   at every tick at most 24 are live and none is 1.15 s old or more, and in steady state 22 to 24 are live.
     */
    @Test
    fun aStampIsTakenEvery50msOfAudioTimeAndTheRingIsBoundedAndAged() {
        val b = Bench()
        val births = sortedSetOf<Double>()
        repeat(300) {
            b.tick()
            val audio = b.light.audioSeconds
            assertTrue("live ${b.ring.stampCount}", b.ring.stampCount <= 24)
            for (s in b.live()) {
                births.add(s.birth)
                assertTrue("age ${audio - s.birth}", audio - s.birth < 1.15 + 1e-9)
            }
        }
        assertTrue("steady state: ${b.ring.stampCount}", b.ring.stampCount in 22..24)
        val sorted = births.toList()
        assertTrue("about 60 stamps in 3 s: ${sorted.size}", sorted.size in 57..61)
        for (i in 1 until sorted.size) {
            val gap = sorted[i] - sorted[i - 1]
            assertTrue("gap $gap", gap >= 0.05 - 1e-6 && gap <= 0.061)
        }
    }

    /**
     * TA1 (c): every stamp, every present crisp sprite and every light-field set is watched. While live, none of its bitmaps is
     *   recycled; the tick it leaves the ring (or is replaced) it is recycled AT ONCE (R68: no quarantine on minSdk 29).
     */
    @Test
    fun aRetiredBitmapIsRecycledAtOnceAndALiveOneIsNeverRecycled() {
        val b = Bench()
        class Watched(val bitmaps: List<Bitmap>, var left: Boolean = false)
        val stamps = HashMap<TrailStamp, Watched>()
        val crisps = HashMap<Sprite, Watched>()
        val fields = HashMap<LightFields, Watched>()
        for (t in 0 until 220) {
            b.tick()
            val live = b.live().toSet()
            for (s in live) stamps.getOrPut(s) { Watched(listOf(s.stroke.bitmap)) }
            b.ring.present?.crisp?.let { crisps.getOrPut(it) { Watched(listOf(it.bitmap)) } }
            b.ring.present?.fields?.let { f -> fields.getOrPut(f) { Watched(ArrayList<Bitmap>().also { out -> f.bitmaps { out.add(it) } }) } }
            for ((s, w) in stamps) if (s !in live) w.left = true
            for ((c, w) in crisps) if (c !== b.ring.present?.crisp) w.left = true
            for ((f, w) in fields) if (f !== b.ring.present?.fields) w.left = true
            for (w in stamps.values + crisps.values + fields.values) for (bm in w.bitmaps) assertEquals("tick $t", w.left, bm.isRecycled)
        }
        assertTrue("stamps aged out", stamps.values.count { it.left } > 20)
        assertTrue("sprites were replaced", crisps.values.count { it.left } > 20 && fields.values.count { it.left } > 20)
    }

    /**
     * TA1 (d): the history is cleared (a seek, a new track). Each old stamp's `fade` then falls by exactly dt / 150 ms a
     *   tick, whatever dt is (derived from the epoch mismatch each tick, not a timer started at the seek), never rises,
     *   reaches 0 and the stamp is gone; the stamps of the new stream stay at fade 1.
     */
    @Test
    fun anOldStreamsStampsFadeOverAbout150msWithoutAStep() {
        for (dtMs in intArrayOf(10, 20)) {
            val b = Bench()
            repeat(150) { b.tick() }
            val old = b.live()
            assertTrue("old stamps: ${old.size}", old.size >= 20)
            val dt = dtMs / 1000f
            b.history.clear()
            var fadeOf = old.associateWith { 1f }
            var ticks = 0
            while (old.any { it in b.live() } && ticks < 40) {
                b.tick(ms = dtMs, dt = dt)
                ticks++
                val now = b.live()
                for (s in old) {
                    if (s !in now) continue
                    assertTrue("dt $dtMs: fade rose", s.fade <= fadeOf.getValue(s) + 1e-6f)
                    assertEquals("dt $dtMs: fade falls by dt / 150 ms", 1f - ticks * dt / 0.15f, s.fade, 1e-4f)
                }
                fadeOf = old.filter { it in now }.associateWith { it.fade }
                for (s in now) if (s !in old) assertEquals("a new stream's stamp is whole", 1f, s.fade, 0f)
            }
            assertTrue("dt $dtMs: the old stamps are gone after $ticks ticks", old.none { it in b.live() })
            assertTrue("dt $dtMs: in about 150 ms: $ticks ticks", ticks * dt <= 0.15f + dt + 1e-4f)
        }
    }

    /**
     * TA1 (d): no pop. A bright young stamp, the history cleared: over the next 150 ms its alpha (`level`, what the draw and
     *   the light fields use) must not step by more than a fifth of what it had in one 10 ms tick; it must be falling
     *   smoothly with the fade, not gone at once. (R53 "seek and track change fade the ring over 150 ms".)
     */
    @Test
    fun aYoungStampsAlphaDoesNotStepWhenTheStreamChanges() {
        val b = Bench()
        repeat(150) { b.tick() }
        val young = b.live().last()
        val before = young.level
        assertTrue("a young stamp is bright: $before", before > 0.5f)
        b.history.clear()
        var prev = before
        for (tick in 1..10) {
            b.tick()
            assertTrue("tick $tick: alpha stepped from $prev to ${young.level} (fade ${young.fade}, birth ${young.birth}, bornAt ${young.bornAt}, audio ${b.light.audioSeconds})", prev - young.level <= 0.2f * before)
            prev = young.level
        }
    }

    /**
     * TA1 (C3): a stamp whose age is NEGATIVE (the audio clock went back: a seek or a new track; the stamp's `birth` is on the old
     *   clock) is not re-aged (it would clamp to slot 0, the brightest). It keeps its fill and scale and its level is multiplied by
     *   the fade's own step, so over the 150 ms it never shows brighter than its previous frame and reaches 0 with the fade.
     */
    @Test
    fun aStampWithANegativeAge_neverBrightens_andFadesToZeroOverTheDerivedFade() {
        val b = Bench()
        repeat(150) { b.tick() }
        val old = b.live()
        assertTrue(old.size >= 20)
        val fill = old.associateWith { it.fill }
        val scale = old.associateWith { it.scale }
        val last = old.associateWith { it.level }
        b.history.clear()
        var prev = last
        var ticks = 0
        while (old.any { it in b.live() } && ticks < 40) {
            b.tick()
            ticks++
            val now = b.live()
            for (s in old) {
                if (s !in now) continue
                assertTrue("tick $ticks: the clock went back (negative age)", b.light.audioSeconds < s.birth)
                assertTrue("tick $ticks: level ${s.level} never above its previous frame ${prev.getValue(s)}", s.level <= prev.getValue(s) + 1e-6f)
                assertEquals("fill is kept", fill.getValue(s), s.fill, 0f)
                assertEquals("scale is kept", scale.getValue(s), s.scale, 0f)
            }
            prev = old.filter { it in now }.associateWith { it.level }
        }
        assertTrue("the old stamps fade out: gone after $ticks ticks", old.none { it in b.live() })
        assertTrue("within about 150 ms of ticks ($ticks x 10 ms)", ticks * 0.01f <= 0.15f + 0.01f + 1e-4f)
    }

    /** TA1 (C3): the non-negative own stamp is as it was: whole fade, re-aged each tick, older not brighter than younger. */
    @Test
    fun aNonNegativeOwnStamp_isReAgedEveryTick() {
        val b = Bench()
        repeat(150) { b.tick() }
        val before = b.live().associateWith { it.level }
        b.tick()
        val now = b.live()
        var moved = 0
        for (s in now) {
            assertEquals("own: whole", 1f, s.fade, 0f)
            val was = before[s] ?: continue
            if (s.level != was) moved++
        }
        assertTrue("own stamps are re-aged each tick (their level moves with the age): $moved of ${now.size}", moved > now.size / 2)
        for (i in 0 until now.size - 2) assertTrue("older is not brighter than younger (except the ramping newest)", now[i].level <= now[i + 1].level + 1e-4f || now[i].level < 0.05f)
    }

    /**
     * TA1 (e): `release` frees every bitmap the ring holds (stamps, present), shuts all three lanes down, leaves nothing
     *   queued, and the ring takes no stamp of the old epoch afterwards.
     * TA1 (R68 B2, pin 2): after `release` a tick starts no executor and publishes nothing (the latch), until `arm()`;
     *   then the ring regrows from empty.
     */
    @Test
    fun releaseStopsTheLanesAndFreesEverything_andTheLatchHoldsUntilArm() {
        val b = Bench()
        repeat(100) { b.tick() }
        val bitmaps = b.live().flatMap { stampBitmaps(it) } + presentBitmaps(checkNotNull(b.ring.present))
        assertTrue(bitmaps.isNotEmpty() && bitmaps.none { it.isRecycled })
        val execs = LANES.map { checkNotNull(laneExecutor(b.ring, it)) }
        // A tick left in flight at the release: its result must be dropped and freed, never queued.
        b.light.update(0.01f, true, true, true, b.history, b.history.size, 48_000L, Geo(), 10_000f, b.ring)

        b.ring.release(1)
        assertEquals(0, b.ring.stampCount)
        assertNull(b.ring.present)
        assertTrue("every bitmap freed", bitmaps.all { it.isRecycled })
        for (e in execs) {
            assertTrue(e.isShutdown)
            assertTrue("a lane ended", e.awaitTermination(5, TimeUnit.SECONDS))
        }
        for (lane in LANES) assertNull(laneExecutor(b.ring, lane))
        assertTrue("nothing queued", field<ConcurrentLinkedQueue<*>>(b.ring, "results").isEmpty())

        // Latched: steps after the release recreate no executor and publish nothing.
        repeat(30) { b.tick() }
        for (lane in LANES) assertNull("$lane stays down while latched", laneExecutor(b.ring, lane))
        assertTrue("nothing published while latched", field<ConcurrentLinkedQueue<*>>(b.ring, "results").isEmpty())
        assertEquals(0, b.ring.stampCount)
        assertNull(b.ring.present)

        b.ring.arm()
        val restartAt = b.light.audioSeconds
        repeat(30) { b.tick() }
        for (lane in LANES) assertNotNull("$lane restarts after arm", laneExecutor(b.ring, lane))
        assertNotNull(b.ring.present)
        assertTrue("it regrows: ${b.ring.stampCount}", b.ring.stampCount >= 4)
        for (s in b.live()) assertTrue("no stamp of the old run: ${s.birth}", s.birth >= restartAt)
        assertFalse(b.live().any { stampBitmaps(it).any { bm -> bm.isRecycled } })
    }

    /**
     * TA1 (R68 D5, pin 3): with the stamp lane held busy, about 2 s of audio posts some 40 stamp snapshots; when the lane is let
     *   go, the ones already older than STALE_STAMP_S by their turn are skipped, so the frames it queued are only the fresh
     *   ones (and fewer than were posted).
     */
    @Test
    fun theStampLaneSkipsASnapshotOlderThanTheWindow() {
        val b = Bench()
        repeat(5) { b.tick() }
        val stampExec = checkNotNull(laneExecutor(b.ring, "stampLane"))
        val gate = java.util.concurrent.CountDownLatch(1)
        stampExec.execute { gate.await(20, TimeUnit.SECONDS) }
        fun queuedStamps() = field<ConcurrentLinkedQueue<TrailFrame>>(b.ring, "results").toList().filter { it.stamp != null }
        val before = queuedStamps().size
        repeat(200) { b.tick(wait = false) }
        val nowAudio = b.light.audioSeconds
        gate.countDown()
        stampExec.submit {}.get(20, TimeUnit.SECONDS)
        val stamps = queuedStamps()
        assertTrue("some fresh stamps were taken: ${stamps.size}", stamps.size > before)
        assertTrue("the stale ones were skipped: ${stamps.size} of about 40", stamps.size <= 24)
        for (f in stamps) {
            val birth = f.stamp!!.birth
            assertTrue("stamp born $birth at audio $nowAudio is within the window", nowAudio - birth <= LuminousTrailRing.STALE_STAMP_S + 0.07)
        }
    }
}
