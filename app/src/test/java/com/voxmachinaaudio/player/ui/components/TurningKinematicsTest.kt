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

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Rite of the Luminous Immersion, G4a (K1, K2, K4) -- the ONE turning foundation as the STAGE uses it: three rings on
 * the cog's law, the surge as the multiplier, the frame clock only; the spark field; the cog's sparks under a seeded
 * `Random`; the Emblem's spark thrower. All virtual time; no Compose, no Android.
 *
 * The player cog's own trajectory is pinned elsewhere to 1e-4 (`CogTrajectoryPinTest`); here only what is NEW is proved.
 *
 * TA2: the stage's rings turn at 3, -2.2 and 3.8 degrees a second only while it plays, wind up and coast as the cog
 * does, and a skip back spins them backward. TA3: K1, K2, K4, L7, F3. NOT covered: the cog's draw reads and the Canvas.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class TurningKinematicsTest {

    private val dt = 1f / 60f

    /**
     * TA1: a fresh stage holder is at rest with its three rings' rates (3, -2.2, 3.8); wound up (0.5 s) and then run
     *   for 10 s at cruise (surge 0), ring 0 turns +30 deg, ring 1 -22 deg, ring 2 +38 deg (+/-0.05).
     */
    @Test
    fun theThreeRingsTurnAtTheirCruiseRates() {
        assertEquals(3f, LuminousLight.RATE_OUTER, 0f)
        assertEquals(-2.2f, LuminousLight.RATE_BAND, 0f)
        assertEquals(3.8f, LuminousLight.RATE_FULL_SCALE, 0f)
        val k = LuminousLight().kin
        assertEquals(0f, k.velocity, 0f)
        assertEquals(0f, k.angle, 0f)
        assertEquals(2, k.extraAngles.size)
        repeat(30) { k.stepPlaying(dt) }
        assertEquals("wound up", 1f, k.velocity, 0f)
        val a0 = k.angle
        val b0 = k.extraAngles[0]
        val c0 = k.extraAngles[1]
        repeat(600) { k.stepPlaying(dt) }
        assertEquals(30f, k.angle - a0, 0.05f)
        assertEquals(-22f, k.extraAngles[0] - b0, 0.05f)
        assertEquals(38f, k.extraAngles[1] - c0, 0.05f)
    }

    /**
     * TA1: the rings turn only while PLAYING: a holder at rest stepped on the braking law for 2 s does not move (every
     *   angle exactly 0, velocity 0); a wound-up holder that stops coasts to rest and then stays still.
     */
    @Test
    fun theRingsTurnOnlyWhilePlaying() {
        val k = LuminousLight().kin
        repeat(120) { k.stepBraking(dt) }
        assertEquals(0f, k.angle, 0f)
        assertEquals(0f, k.extraAngles[0], 0f)
        assertEquals(0f, k.extraAngles[1], 0f)
        assertEquals(0f, k.velocity, 0f)

        repeat(60) { k.stepPlaying(dt) }
        repeat(60) { k.stepBraking(dt) }
        assertEquals("rest after the coast", 0f, k.velocity, 0f)
        val a = k.angle
        val b = k.extraAngles[0]
        repeat(120) { k.stepBraking(dt) }
        assertEquals(a, k.angle, 0f)
        assertEquals(b, k.extraAngles[0], 0f)
    }

    /**
     * TA1: wind-up and coast on the COG's law (angle follows v squared winding up, v braking; velocity at 1/0.3 per
     *   second). Hand figures at rate 3: wind-up over 18 steps of 1/60 s is 3 * dt * sum((k/18)^2, k=1..18) = 3 *
     *   (1/60) * 2109/324 = 0.3254 deg; the coast from cruise over 18 steps is 3 * dt * sum(1 - k/18) = 3 * (1/60) *
     *   8.5 = 0.425 deg. And against a holder with the cog's own rate (15), step for step the stage's ring is exactly a
     *   fifth of the cog's angle and the velocity is identical: one law, two values.
     */
    @Test
    fun windUpAndCoastFollowTheCogsLaw() {
        val stage = TurningKinematics(floatArrayOf(3f), 0f, FloatSource { 1f })
        repeat(18) { stage.stepPlaying(dt) }
        assertEquals(0.3254f, stage.angle, 0.003f)
        stage.stepPlaying(dt)
        val atCruise = stage.angle
        repeat(18) { stage.stepBraking(dt) }
        assertEquals("coast 18 steps from v = 1 (the step above added one cruise step)", 0.425f, stage.angle - atCruise, 0.006f)

        val a = LuminousLight().kin
        val cog = TurningKinematics(floatArrayOf(TurningKinematics.COG_DEG_PER_SEC), 0f, FloatSource { 1f })
        for (i in 0 until 60) {
            if (i < 40) { a.stepPlaying(dt); cog.stepPlaying(dt) } else { a.stepBraking(dt); cog.stepBraking(dt) }
            assertEquals(cog.velocity, a.velocity, 0f)
            assertEquals("step $i", cog.angle / 5f, a.angle, 1e-4f)
        }
    }

    /**
     * TA1: the surge is the multiplier: with the stage's `1 + surge.value`, a step's advance is dt * rate * (1 + value)
     *   at cruise; a forward kick makes `speedNow(true)` about 4.1; a backward kick makes it negative and the next step
     *   turns the ring BACKWARD.
     */
    @Test
    fun theSurgeMultipliesTheTurning() {
        val l = LuminousLight()
        repeat(30) { l.kin.stepPlaying(dt) }
        l.surge.kick(1, true)
        repeat(18) { l.surge.step(dt, true, false); l.kin.stepPlaying(dt) }
        assertEquals(1f + l.surge.value, l.kin.speedNow(true), 1e-5f)
        assertTrue("about 4.1x: ${l.kin.speedNow(true)}", l.kin.speedNow(true) in 4.0f..4.2f)
        val before = l.kin.angle
        l.surge.step(dt, true, false)
        l.kin.stepPlaying(dt)
        assertEquals(dt * 3f * (1f + l.surge.value), l.kin.angle - before, 1e-4f)

        val back = LuminousLight()
        repeat(30) { back.kin.stepPlaying(dt) }
        back.surge.kick(-1, true)
        repeat(18) { back.surge.step(dt, true, false); back.kin.stepPlaying(dt) }
        assertTrue("negative multiplier: ${back.kin.speedNow(true)}", back.kin.speedNow(true) < 0f)
        val b0 = back.kin.angle
        back.surge.step(dt, true, false)
        back.kin.stepPlaying(dt)
        assertTrue("the ring turns backward", back.kin.angle < b0)
    }

    /**
     * TA1 (K2): the stage's holder and the cog's share no state: two lights step independently; a holder built for the
     *   cog and one for the stage are separate objects with separate angle states; and the holder class carries NO
     *   mutable static field (nothing global to share).
     */
    @Test
    fun theStageAndTheCogShareNoState() {
        val one = LuminousLight()
        val two = LuminousLight()
        val cog = TurningKinematics(floatArrayOf(TurningKinematics.COG_DEG_PER_SEC), 1f, FloatSource { 1f })
        repeat(120) { one.kin.stepPlaying(dt) }
        assertTrue(one.kin.angle > 0f)
        assertEquals(0f, two.kin.angle, 0f)
        assertEquals(0f, two.kin.velocity, 0f)
        assertEquals(0f, cog.angle, 0f)
        assertEquals(1f, cog.velocity, 0f)
        assertTrue(one.kin.sparks !== two.kin.sparks && one.kin.angleState !== two.kin.angleState)
        val mutableStatics = TurningKinematics::class.java.declaredFields.filter { Modifier.isStatic(it.modifiers) && !Modifier.isFinal(it.modifiers) }
        assertTrue("no mutable static: $mutableStatics", mutableStatics.isEmpty())
    }

    // ---- the spark field ----

    /**
     * TA1: sparks fall under gravity (vy += g dt, then y += vy dt), age by `dt / maxLife` and are dropped at life 0;
     *   drag multiplies the velocity first; `maxCount` bounds the field (an emit past it is refused); after a field has
     *   emptied, a new burst REUSES the same spark objects (no allocation after warm-up); `clear` empties it.
     */
    @Test
    fun theSparkFieldStepsDragsBoundsAndRecycles() {
        val f = SparkField()
        f.emit(0f, 0f, 10f, 0f, 1f, 0.1f, 2f)
        f.step(0.06f, 800f, 1f)
        assertEquals(1, f.size)
        assertEquals(0.6f, f[0].x, 1e-5f)
        assertEquals(800f * 0.06f, f[0].vy, 1e-4f)
        assertEquals(800f * 0.06f * 0.06f, f[0].y, 1e-4f)
        assertEquals(0.4f, f[0].life, 1e-5f)
        f.step(0.06f, 800f, 1f)
        assertEquals("spent at life 0", 0, f.size)

        val d = SparkField()
        d.emit(0f, 0f, 100f, 0f, 1f, 5f, 1f)
        d.step(0.1f, 0f, 0.5f)
        assertEquals(100f * 0.5f * 0.1f, d[0].x, 1e-4f)

        val bounded = SparkField(maxCount = 2)
        repeat(5) { bounded.emit(0f, 0f, 0f, 0f, 1f, 1f, 1f) }
        assertEquals(2, bounded.size)

        val r = SparkField()
        repeat(3) { r.emit(it.toFloat(), 0f, 0f, 0f, 1f, 0.05f, 1f) }
        val first = (0 until 3).map { r[it] }.toSet()
        r.step(0.1f, 0f, 1f)
        assertEquals(0, r.size)
        repeat(3) { r.emit(9f, 0f, 0f, 0f, 1f, 1f, 1f) }
        assertEquals("the same objects are reused", first, (0 until 3).map { r[it] }.toSet())
        r.clear()
        assertEquals(0, r.size)
    }

    // ---- the cog's sparks under a seeded Random ----

    private fun seededCog(seed: Int) = TurningKinematics(
        ratesDegPerSec = floatArrayOf(TurningKinematics.COG_DEG_PER_SEC),
        initialVelocity = 1f,
        speedMultiplier = FloatSource { 1f },
        rng = Random(seed),
        nowMs = { 0L },
    ).also { it.cogRadiusPx = 100f }

    private fun TurningKinematics.snapshot(): List<List<Float>> =
        sparks.live.map { listOf(it.x, it.y, it.vx, it.vy, it.life, it.maxLife, it.size) }

    /**
     * TA1 (K1, K4): with a seeded `Random` the cog's spark burst is REPRODUCIBLE: two holders with seed 42 emit the same
     *   3..7 sparks (identical position, velocity, life, size), each born on the tooth circle (radius 100 px); seed 43
     *   differs; the field then empties on the fixed 16 ms physics step within the longest life (0.8 s).
     */
    @Test
    fun theCogsSparksAreReproducibleUnderASeed() = runTest {
        suspend fun burst(seed: Int): Pair<List<List<Float>>, TurningKinematics> {
            val k = seededCog(seed)
            k.sparkTrigger.value = 1
            val job = launch { k.runSparkPhysics() }
            runCurrent()
            val born = k.snapshot()
            advanceTimeBy(1000)
            runCurrent()
            assertTrue("the physics loop ended", job.isCompleted)
            assertEquals("every spark died", 0, k.sparks.size)
            return born to k
        }
        val (a, ka) = burst(42)
        val (b, _) = burst(42)
        val (c, _) = burst(43)
        assertTrue("3..7 sparks: ${a.size}", a.size in 3..7)
        assertEquals(a, b)
        assertNotEquals(a, c)
        for (s in a) assertEquals("born on the tooth circle", 100f, sqrt(s[0] * s[0] + s[1] * s[1]), 0.01f)
        assertTrue("the overlay was invalidated as the field stepped", ka.sparkFrame.value > 0L)
    }

    /**
     * TA1 (K1): the tap-seek whip under a seed: it turns exactly 180 deg in the seek direction over 12 steps of 16 ms
     *   (forward +180, backward -180), emits 3..5 sparks and bumps the spark trigger once; collapsed it turns the same
     *   and emits nothing and does not bump the trigger. The same seed gives the same sparks.
     */
    @Test
    fun theWhipTurnsHalfARevolutionAndThrowsSeededSparks() = runTest {
        suspend fun whip(dir: Float, collapsed: Boolean, seed: Int): TurningKinematics {
            val k = seededCog(seed)
            val job = launch { k.runWhip(dir, collapsed) }
            runCurrent()
            advanceTimeBy(300)
            runCurrent()
            assertTrue(job.isCompleted)
            return k
        }
        val fwd = whip(1f, false, 7)
        assertEquals(180f, fwd.angle, 0.01f)
        assertTrue("3..5 sparks: ${fwd.sparks.size}", fwd.sparks.size in 3..5)
        assertEquals(1, fwd.sparkTrigger.value)
        assertEquals("the same seed, the same sparks", fwd.snapshot(), whip(1f, false, 7).snapshot())
        assertEquals(-180f, whip(-1f, false, 7).angle, 0.01f)
        val collapsed = whip(1f, true, 7)
        assertEquals(180f, collapsed.angle, 0.01f)
        assertEquals(0, collapsed.sparks.size)
        assertEquals(0, collapsed.sparkTrigger.value)
        assertFalse(collapsed.sparkTrigger.value > 0)
    }

    // ---- the Emblem's spark thrower ----

    private fun geometry() = EmblemGeometry().also { it.layout(1000f, 1600f, 3f, 30f) }

    /**
     * TA1 (K4): the thrower throws nothing at steady cruise (no speed shed, none above cruise); while the rings BRAKE (v
     *   1 to 0 over 18 frames) it throws in proportion to the speed shed (40 to 160 sparks, never past the cap of 160);
     *   while a surge keeps the speed above cruise it keeps throwing until the field is full (160).
     */
    @Test
    fun theThrowerThrowsOnBrakingAndOnSurgeOnly() {
        val g = geometry()
        val cruise = SparkField()
        val t1 = EmblemSparkThrower(Random(1))
        repeat(120) { t1.step(dt, 1f, g, cruise) }
        assertEquals(0, cruise.size)

        val brake = SparkField()
        val t2 = EmblemSparkThrower(Random(1))
        t2.step(dt, 1f, g, brake)
        for (i in 1..18) t2.step(dt, 1f - i / 18f, g, brake)
        assertTrue("sparks on the brake: ${brake.size}", brake.size in 40..EmblemSparkThrower.MAX_SPARKS)

        val surge = SparkField()
        val t3 = EmblemSparkThrower(Random(1))
        t3.step(dt, 4.1f, g, surge)
        repeat(240) { t3.step(dt, 4.1f, g, surge) }
        assertEquals(EmblemSparkThrower.MAX_SPARKS, surge.size)
        assertEquals(160, EmblemSparkThrower.MAX_SPARKS)
    }

    /**
     * TA1 (K4): the sparks are born at the EARS (x at the stage centre plus or minus 1.04 ro, within 0.11 ro of the
     *   axis) or at RANDOM SPOTS along a turning ring's rim (distance from the centre 1.03, 0.897, 0.722 or 0.626 ro):
     *   all 160 of a full field are one or the other, both kinds occur, and both ears are used. A forward surge throws
     *   the right ear's sparks downward (clockwise), a skip back (negative speed) upward: the sparks turn with the rings.
     */
    @Test
    fun theSparksComeFromTheEarsAndFromAlongTheRings() {
        val g = geometry()
        val radii = floatArrayOf(1.03f, 0.897f, 0.722f, 0.626f)
        for (v in floatArrayOf(4.1f, -4.1f)) {
            val field = SparkField()
            val t = EmblemSparkThrower(Random(11))
            repeat(300) { t.step(dt, v, g, field) }
            assertEquals(160, field.size)
            var ears = 0
            var rings = 0
            var left = 0
            var right = 0
            for (i in 0 until field.size) {
                val s = field[i]
                val dx = s.x - g.cx
                val dy = s.y - g.cy
                val dist = sqrt(dx * dx + dy * dy) / g.ro
                val isEar = abs(abs(dx) - g.ro * 1.04f) < 1e-2f * g.ro && abs(dy) <= 0.11f * g.ro + 1e-3f
                val isRing = radii.any { abs(dist - it) < 1e-3f }
                assertTrue("spark $i at ($dx, $dy) is neither ear nor ring", isEar || isRing)
                if (isEar) {
                    ears++
                    if (dx > 0) {
                        right++
                        assertEquals("the right ear's sparks go with the turn (v=$v)", if (v > 0f) 1f else -1f, Math.signum(s.vy), 0f)
                    } else left++
                } else rings++
            }
            assertTrue("ears $ears rings $rings", ears > 20 && rings > 20)
            assertTrue("both ears: $left $right", left > 5 && right > 5)
        }
    }

    /** TA1: the thrower is reproducible under a seeded `Random` (the same fields) and `reset()` forgets the shed history. */
    @Test
    fun theThrowerIsReproducibleUnderASeed() {
        val g = geometry()
        fun run(seed: Int): List<List<Float>> {
            val f = SparkField()
            val t = EmblemSparkThrower(Random(seed))
            repeat(60) { t.step(dt, 3f, g, f) }
            return (0 until f.size).map { listOf(f[it].x, f[it].y, f[it].vx, f[it].vy, f[it].maxLife) }
        }
        assertEquals(run(5), run(5))
        assertNotEquals(run(5), run(6))
        val t = EmblemSparkThrower(Random(1))
        val f = SparkField()
        t.step(dt, 1f, g, f)
        t.reset()
        t.step(dt, 0f, g, f)
        assertEquals("after a reset a stop sheds nothing", 0, f.size)
    }

    /**
     * TA1 (cure): resuming mid-brake throws no sparks. Braking at v = 0.5 then playing again turns the ring speed from v
     *   (braking) into v squared (winding up), 0.5 to 0.25, which is no shed: with `rebase` the tick only records the
     *   speed and throws nothing; without it (the control) the same step reads a shed and throws.
     */
    @Test
    fun resumingMidBrakeThrowsNoSparks() {
        val g = geometry()
        val withRebase = SparkField()
        val a = EmblemSparkThrower(Random(1))
        a.step(dt, 0.5f, g, withRebase)
        a.step(dt, 0.25f, g, withRebase, rebase = true)
        assertEquals(0, withRebase.size)
        val control = SparkField()
        val b = EmblemSparkThrower(Random(1))
        b.step(dt, 0.5f, g, control)
        b.step(dt, 0.25f, g, control)
        assertTrue("the control reads a shed: ${control.size}", control.size > 0)
    }

    /**
     * TA1 (R10): `burst(count, dir)` throws exactly `count` sparks (bounded by the cap) from the ears or the rings, along
     *   each ring's own turn in the gesture's direction: a forward burst throws the right ear's sparks downward, a
     *   backward one upward.
     */
    @Test
    fun aBurstThrowsItsCountAlongTheGesturesDirection() {
        val g = geometry()
        for (dir in floatArrayOf(1f, -1f)) {
            val f = SparkField()
            val t = EmblemSparkThrower(Random(3))
            repeat(40) { t.burst(4, dir, g, f) }
            assertEquals(EmblemSparkThrower.MAX_SPARKS, f.size)
            val small = SparkField()
            t.burst(4, dir, g, small)
            assertEquals(4, small.size)
            for (i in 0 until f.size) {
                val s = f[i]
                val dx = s.x - g.cx
                val isEar = abs(abs(dx) - g.ro * 1.04f) < 1e-2f * g.ro
                if (isEar && dx > 0) assertEquals(dir, Math.signum(s.vy), 0f)
            }
        }
    }
}
