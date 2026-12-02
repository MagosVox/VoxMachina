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

import androidx.compose.animation.core.EaseInOut
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.audio.diagnostics.TransitionActivityState
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/**
 * The ONE turning foundation, hoisted out of the Now Playing `TransportControls`.
 *
 * It holds what turns: the velocity ramp (a 300 ms wind-up whose angle follows velocity SQUARED; a linear brake that
 * follows velocity), the angle integration (one or more rings, each with its own cruise rate), the heat that scrubbing
 * accumulates, the spark field and the wisps. Two callers feed it their own VALUES, never a second engine:
 *
 *  - the player cog ([rememberCogKinematics]): one ring at 15 deg/s, the transition multiplier of the Steady Flame, the
 *    scrub jerk, the tap-seek whip, on the cog's two clocks (the frame clock while playing, a fixed `delay(16)` /
 *    0.016 s step while pausing);
 *  - the Luminous stage (`LuminousStage.kt`): three rings (3, -2.2 and 3.8 deg/s), the surge ([SurgeEnvelope]) as its
 *    multiplier, driven on the frame clock only through [stepPlaying] / [stepBraking].
 *
 * The cog's arithmetic is carried float for float and in the original order of operations; the characterization pin
 * (`CogTrajectoryPinTest`) holds it.
 *
 * Randomness: [rng] defaults to [Random.Default]; the cog's draws are uniform on it.
 * A test may seed [rng] and [nowMs] to pin sparks and the scrub jerk exactly.
 *
 * Who uses what: the player cog alone uses the heat, the wisps, the spark trigger and frame, the scrub lambdas, the
 * `run*` effect bodies and `cogRadiusPx` with its wisp radii. The stage uses the rings (`stepPlaying`, `stepBraking`,
 * `speedNow`, `extraAngles`), the spark field, and, for its own seek gestures, [nudgeRings]; it drives the whip
 * and the scrub jerk on its own frame clock (`LuminousGestures`), never the cog's `delay` loops.
 *
 * @param ratesDegPerSec cruise rate of each ring; index 0 is [angle], the rest are [extraAngles].
 * @param initialVelocity 1 for a cog that starts playing, 0 at rest.
 * @param speedMultiplier read once per integration step (the cog's transition multiplier; the stage's surge).
 * @param scrubDirection the scrub direction, read by the scrub effects (the cog's seekbar drag).
 * @param isScrubbing whether a scrub is in progress.
 */
internal class TurningKinematics(
    private val ratesDegPerSec: FloatArray,
    initialVelocity: Float,
    private val speedMultiplier: FloatSource,
    private val scrubDirection: () -> Float = { 0f },
    private val isScrubbing: () -> Boolean = { false },
    private val rng: Random = Random.Default,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    /** Each ring's share of a seek nudge (ring 0 first), magnitudes; null = every ring turns the same degrees (the Emblem's). */
    private val nudgeWeights: FloatArray? = null,
) {
    /** The remembered states behind [angle], [velocity] and [heat]: internal so a characterization rig can sample them. */
    internal val angleState = mutableFloatStateOf(0f)
    internal val velocityState = mutableFloatStateOf(initialVelocity)
    internal val heatState = mutableFloatStateOf(0f)

    /** The angle of ring 0 in degrees (a Kotlin remainder: it goes negative for a backward turn; never wrapped to +). */
    val angle: Float get() = angleState.floatValue

    /** The wind-up / brake velocity, 0..1. */
    val velocity: Float get() = velocityState.floatValue

    /** The scrub heat, 0..1 (the cog's easter egg). */
    val heat: Float get() = heatState.floatValue

    /** The angles of rings 1.. (empty for a one-ring cog; the stage cog's are its far cogs). Plain floats: the stage redraws on its own tick. */
    val extraAngles = FloatArray(maxOf(0, ratesDegPerSec.size - 1))

    /** The live sparks. */
    val sparks = SparkField()

    /** Bumped on every spark emit (the physics effect keys on it) and read for the emission's own extra burst. */
    val sparkTrigger = mutableStateOf(0)

    /** Bumped every spark physics tick: read inside a draw scope to invalidate the spark overlay. */
    val sparkFrame = mutableStateOf(0L)

    /** The live smoke wisps. */
    val wisps = ArrayList<Wisp>()

    /** Bumped every wisp tick: read inside a draw scope to invalidate the wisp overlay. */
    val wispFrame = mutableStateOf(0)

    /** The cog's tooth radius and the wisp motion, in pixels (the caller's density); set by the host each composition. */
    var cogRadiusPx: Float = 0f
    var wispRiseSpeedPx: Float = 0f
    var wispLateralAmpPx: Float = 0f

    private fun rnd(): Float = rng.nextDouble().toFloat()


    /**
     * One playing step: ramp the velocity up to 1 at 1/0.3 per second, then advance every ring by `dt * rate * v^2 *
     * multiplier` (the angle follows velocity squared while winding up). [dtSeconds] is the frame clock's.
     */
    fun stepPlaying(dtSeconds: Float) {
        if (velocityState.floatValue < 1f) {
            velocityState.floatValue = (velocityState.floatValue + RATE_PER_SEC * dtSeconds).coerceAtMost(1f)
        }
        val eased = velocityState.floatValue * velocityState.floatValue
        val mult = speedMultiplier.get()
        angleState.floatValue = (angleState.floatValue + dtSeconds * ratesDegPerSec[0] * eased * mult) % 360f
        for (i in extraAngles.indices) {
            extraAngles[i] = (extraAngles[i] + dtSeconds * ratesDegPerSec[i + 1] * eased * mult) % 360f
        }
    }

    /**
     * One braking step: velocity down at 1/0.3 per second, then the rings advance by `dt * rate * v * multiplier` (the
     * angle follows velocity LINEARLY while braking). The cog calls it on its fixed 0.016 s step; the stage on the frame.
     */
    fun stepBraking(dtSeconds: Float) {
        velocityState.floatValue = (velocityState.floatValue - RATE_PER_SEC * dtSeconds).coerceAtLeast(0f)
        val mult = speedMultiplier.get()
        angleState.floatValue = (angleState.floatValue + dtSeconds * ratesDegPerSec[0] * velocityState.floatValue * mult) % 360f
        for (i in extraAngles.indices) {
            extraAngles[i] = (extraAngles[i] + dtSeconds * ratesDegPerSec[i + 1] * velocityState.floatValue * mult) % 360f
        }
    }

    /** The ring speed in multiples of cruise right now: v^2 winding up, v coasting, times the multiplier. */
    fun speedNow(playing: Boolean): Float =
        (if (playing) velocityState.floatValue * velocityState.floatValue else velocityState.floatValue) * speedMultiplier.get()

    /**
     * Turn every ring by [degrees] in its OWN turning sense (the stage's seek gestures: a whip or a jerk that follows
     * each ring's own direction of turn, as the surge does). Ring 0 is [angle]. Each ring's turn is scaled by its
     * [weights] entry (default the constructor's [nudgeWeights], else 1), so a far cog, which cruises at a multiple of the
     * near cog's rate, keeps its arc proportion.
     */
    fun nudgeRings(degrees: Float, weights: FloatArray? = nudgeWeights) {
        angleState.floatValue = (angleState.floatValue + degrees * sense(0) * (weights?.get(0) ?: 1f)) % 360f
        for (i in extraAngles.indices) {
            extraAngles[i] = (extraAngles[i] + degrees * sense(i + 1) * (weights?.get(i + 1) ?: 1f)) % 360f
        }
    }

    /** +1 or -1: the direction ring [i] turns at cruise. */
    fun sense(i: Int): Float = if (ratesDegPerSec[i] >= 0f) 1f else -1f

    /** Rest the stage's rings (the stage resets its picture when it is torn down and rebuilt). */
    fun resetToRest() {
        velocityState.floatValue = 0f
        sparks.clear()
    }

    // ---- the cog's effects, as suspend bodies (host: rememberCogKinematics keeps the keys and the order) ----

    /**
     * The cog frame loop, keyed on isPlaying. Playing: accelerate from the current velocity to 1, then spin, on the
     * frame clock. Paused: emit sparks on the pause edge (only if the cog was spinning and visible), then decelerate
     * on a fixed `delay(16)` / 0.016 s step (the animation clock may not deliver frames once the playing branch that
     * kept its subscription alive is cancelled). A rapid toggle cancels mid-ramp and the new branch picks up from the
     * current velocity: no discontinuity.
     */
    suspend fun runTurning(isPlaying: Boolean, isCollapsed: Boolean) {
        var lastNanos = 0L
        if (isPlaying) {
            while (true) {
                withInfiniteAnimationFrameNanos { nanos ->
                    if (lastNanos != 0L) {
                        val dt = (nanos - lastNanos) / 1_000_000_000f
                        stepPlaying(dt)
                    }
                    lastNanos = nanos
                }
            }
        } else {
            if (velocityState.floatValue > 0.01f && !isCollapsed) {
                sparkTrigger.value++
            }
            val dtFixed = 0.016f
            while (velocityState.floatValue > 0.001f) {
                delay(16L)
                stepBraking(dtFixed)
            }
            velocityState.floatValue = 0f
        }
    }

    /**
     * TurningSpark physics, keyed on the trigger. Fully independent of playback state: it uses coroutine `delay`, not the
     * animation clock, so sparks keep animating whatever else is active. It emits its OWN 3-7 sparks on every trigger
     * bump (a quirk the pin keeps: a whip or scrub burst is followed by this one), then steps the field until empty.
     */
    suspend fun runSparkPhysics() {
        if (sparkTrigger.value == 0) return
        val count = (3..7).random(rng)
        val angleRad = Math.toRadians(angleState.floatValue.toDouble()).toFloat()
        for (i in 0 until count) {
            val toothAngle = angleRad + (rnd() * Math.PI.toFloat() * 2f)
            val px = cos(toothAngle) * cogRadiusPx
            val py = sin(toothAngle) * cogRadiusPx
            val speed = 120f + (rnd() * 180f)
            val tangentAngle = toothAngle + Math.PI.toFloat() / 2f + (rnd() - 0.5f) * 0.8f
            val vx = cos(tangentAngle) * speed
            val vy = sin(tangentAngle) * speed - 60f
            // TurningSpark inherits the cog's rotational momentum: a subtle bias, not dominant.
            val rotationalOffsetX = -sin(toothAngle) * velocityState.floatValue * 25f
            val rotationalOffsetY = cos(toothAngle) * velocityState.floatValue * 25f
            val maxLife = 0.4f + rnd() * 0.4f
            val size = 2f + rnd() * 2.5f
            sparks.emit(px, py, vx + rotationalOffsetX, vy + rotationalOffsetY, 1f, maxLife, size)
        }
        val dtFixed = 0.016f
        while (sparks.size > 0) {
            delay(16L)
            sparks.step(dtFixed, SPARK_GRAVITY, 1f)
            sparkFrame.value++
        }
    }

    /** Heat accumulation: each scrub direction flip adds heat (it requires sustained abuse). */
    suspend fun runHeatFlips() {
        var lastDir = 0f
        snapshotFlow { scrubDirection() to isScrubbing() }
            .collect { (dir, scrubbing) ->
                if (scrubbing && dir != 0f && lastDir != 0f && (dir > 0f) != (lastDir > 0f)) {
                    heatState.floatValue = (heatState.floatValue + 0.22f).coerceAtMost(1f)
                }
                lastDir = when {
                    !scrubbing -> 0f
                    dir != 0f -> dir
                    else -> lastDir
                }
            }
    }

    /** Heat decay (about 8 s from full to cold) and wisp physics; delay based, always running; wisps spawn above 60%. */
    suspend fun runHeatDecayAndWisps() {
        var wispSpawnTimer = 0f
        val dtFixed = 0.016f
        while (true) {
            delay(16L)
            if (heatState.floatValue > 0f) {
                heatState.floatValue = (heatState.floatValue - 0.125f * dtFixed).coerceAtLeast(0f)
            }
            if (heatState.floatValue > 0.6f) {
                wispSpawnTimer += dtFixed
                if (wispSpawnTimer >= 0.45f) {
                    wispSpawnTimer = 0f
                    val angle = (rng.nextDouble() * Math.PI * 2).toFloat()
                    val r = cogRadiusPx * 0.85f
                    wisps.add(
                        Wisp(
                            x = cos(angle) * r,
                            y = sin(angle) * r,
                            age = 0f,
                            maxAge = 1.0f + (rng.nextDouble() * 0.8f).toFloat(),
                            phase = (rng.nextDouble() * Math.PI * 2).toFloat(),
                        ),
                    )
                }
            } else {
                wispSpawnTimer = 0f
            }
            val dtRise = wispRiseSpeedPx * dtFixed
            val wispIter = wisps.iterator()
            while (wispIter.hasNext()) {
                val w = wispIter.next()
                w.age += dtFixed
                w.y -= dtRise
                if (w.age >= w.maxAge) wispIter.remove()
            }
            if (wisps.isNotEmpty() || heatState.floatValue > 0f) wispFrame.value++
        }
    }

    /**
     * The scrub: jerky cog rotation (about 30 fps, deliberately choppy) and a spark burst about every 200 ms while the
     * seekbar is dragged. Direction from the slider drives the sign. Runs on its own `delay` loop.
     */
    suspend fun runScrubJerk(isCollapsed: Boolean) {
        var lastSparkMs = 0L
        val jerkAmplitude = 4f   // degrees per tick
        while (isScrubbing()) {
            delay(32L)
            val dir = scrubDirection()
            if (dir != 0f) {
                // Jerky rotation: base jerk plus random noise.
                val jerk = dir * (jerkAmplitude + (rnd() - 0.5f) * 3f)
                angleState.floatValue = (angleState.floatValue + jerk) % 360f
            }
            val now = nowMs()
            if (now - lastSparkMs > 200L && dir != 0f && !isCollapsed) {
                lastSparkMs = now
                val count = (2..4).random(rng)   // fewer sparks per burst than a pause
                val angleRad = Math.toRadians(angleState.floatValue.toDouble()).toFloat()
                for (i in 0 until count) {
                    val toothAngle = angleRad + (rnd() * Math.PI.toFloat() * 2f)
                    val px = cos(toothAngle) * cogRadiusPx
                    val py = sin(toothAngle) * cogRadiusPx
                    val speed = 80f + (rnd() * 120f)   // slower than pause sparks
                    val tangentAngle = toothAngle + Math.PI.toFloat() / 2f + (rnd() - 0.5f) * 1.0f
                    val vx = cos(tangentAngle) * speed
                    val vy = sin(tangentAngle) * speed - 40f
                    val rotationalOffsetX = -sin(toothAngle) * dir * 20f
                    val rotationalOffsetY = cos(toothAngle) * dir * 20f
                    val maxLife = 0.3f + rnd() * 0.3f   // shorter lived
                    val size = 1.5f + rnd() * 2f        // slightly smaller
                    sparks.emit(px, py, vx + rotationalOffsetX, vy + rotationalOffsetY, 1f, maxLife, size)
                }
                // Kick the spark physics loop if it is not already running.
                sparkTrigger.value++
            }
        }
    }

    /**
     * The tap-seek whip: a brief angular flick in the seek direction plus a spark burst (suppressed while collapsed: no
     * sparks from nowhere on expand). 180 degrees over 200 ms with a quadratic ease-out, then it settles. It works
     * playing or paused: the whip adds rotation on top of whatever the cog is doing, writing the one angle that the
     * main loop (playing or braking) then sees seamlessly.
     */
    suspend fun runWhip(dir: Float, isCollapsed: Boolean) {
        if (!isCollapsed) {
            val count = (3..5).random(rng)
            val angleRad = Math.toRadians(angleState.floatValue.toDouble()).toFloat()
            for (i in 0 until count) {
                val toothAngle = angleRad + (rnd() * Math.PI.toFloat() * 2f)
                val px = cos(toothAngle) * cogRadiusPx
                val py = sin(toothAngle) * cogRadiusPx
                val speed = 150f + (rnd() * 200f)
                val tangentAngle = toothAngle + (dir * Math.PI.toFloat() / 2f) + (rnd() - 0.5f) * 0.6f
                val vx = cos(tangentAngle) * speed
                val vy = sin(tangentAngle) * speed - 50f
                val rotationalOffsetX = -sin(toothAngle) * dir * 22f
                val rotationalOffsetY = cos(toothAngle) * dir * 22f
                val maxLife = 0.3f + rnd() * 0.3f
                val size = 2f + rnd() * 2f
                sparks.emit(px, py, vx + rotationalOffsetX, vy + rotationalOffsetY, 1f, maxLife, size)
            }
            sparkTrigger.value++
        }
        val totalDeg = 180f * dir
        val durationMs = 200L
        val steps = (durationMs / 16L).toInt()
        for (step in 0 until steps) {
            delay(16L)
            val t = (step + 1).toFloat() / steps   // 0 to 1
            val eased = 1f - (1f - t) * (1f - t)   // quadratic ease-out
            val prevEased = if (step == 0) 0f else {
                val pt = step.toFloat() / steps
                1f - (1f - pt) * (1f - pt)
            }
            val deltaDeg = totalDeg * (eased - prevEased)
            angleState.floatValue = (angleState.floatValue + deltaDeg) % 360f
        }
    }

    companion object {
        /** The 300 ms ramp: velocity moves 1 per 0.3 s. */
        const val RATE_PER_SEC = 1f / 0.3f

        /** The cog's spark gravity, px/s^2. */
        const val SPARK_GRAVITY = 800f

        /** The player cog: 12 teeth, a full rotation every 24 s. */
        const val COG_DEG_PER_SEC = 15f
    }
}

/** A float read without boxing (a `() -> Float` boxes on every call, and the stage's multiplier is read per frame). */
internal fun interface FloatSource {
    fun get(): Float
}

/** One spark: its position and velocity, `life` falling from 1 to 0 over `maxLife` seconds, and its radius (cog) or width. */
internal class TurningSpark(
    var x: Float,
    var y: Float,
    var vx: Float,
    var vy: Float,
    var life: Float,
    var maxLife: Float,
    var size: Float,
)

/** A smoke wisp of the heat easter egg. */
internal class Wisp(var x: Float, var y: Float, var age: Float, val maxAge: Float, val phase: Float)

/**
 * The spark field: live sparks in emit order, stepped in place. Spent sparks are returned to a spare list and reused, so
 * a steady stream allocates nothing after warm-up. [maxCount] bounds the field (the cog's is unbounded, as it was).
 */
internal class SparkField(private val maxCount: Int = Int.MAX_VALUE) {
    /** The live sparks in emit order (internal: the characterization rig counts them; no caller mutates it). */
    internal val live = ArrayList<TurningSpark>()
    private val spare = ArrayList<TurningSpark>()

    val size: Int get() = live.size

    operator fun get(index: Int): TurningSpark = live[index]

    fun emit(x: Float, y: Float, vx: Float, vy: Float, life: Float, maxLife: Float, size: Float) {
        if (live.size >= maxCount) return
        val s = if (spare.isEmpty()) {
            TurningSpark(x, y, vx, vy, life, maxLife, size)
        } else {
            spare.removeAt(spare.size - 1).also {
                it.x = x; it.y = y; it.vx = vx; it.vy = vy; it.life = life; it.maxLife = maxLife; it.size = size
            }
        }
        live.add(s)
    }

    /**
     * Advance every spark by [dt]: gravity into vy, then the position by the velocity, life down by `dt / maxLife`; a
     * spark whose life reaches 0 is dropped. [drag] (a per-step multiplier, 1 = none) is applied to the velocity first;
     * the cog passes 1 and so keeps its arithmetic exactly.
     */
    fun step(dt: Float, gravity: Float, drag: Float) {
        var w = 0
        for (r in 0 until live.size) {
            val s = live[r]
            if (drag != 1f) {
                s.vx *= drag
                s.vy *= drag
            }
            s.vy += gravity * dt
            s.x += s.vx * dt
            s.y += s.vy * dt
            s.life -= dt / s.maxLife
            if (s.life <= 0f) spare.add(s) else live[w++] = s
        }
        while (live.size > w) live.removeAt(live.size - 1)
    }

    fun clear() {
        for (i in 0 until live.size) spare.add(live[i])
        live.clear()
    }
}

/**
 * The surge, in multiples of cruise ABOVE cruise: the stage's turning multiplier is `1 + value`.
 *
 * A kick sets a 0.3 s attack toward a peak of [PEAK] (about 4.2x cruise); kicks in quick succession stack up to the
 * redline [CAP] (about 5.6x); a backward kick (a skip back) drives the value negative, so the rings spin backward. Then a
 * 4 s cosine release ("engine braking") from wherever it stood, so the speed bleeds off evenly across the whole release.
 * Paused, the brakes shed what remains in a fraction of a second.
 */
internal class SurgeEnvelope {
    /** Extra turning above cruise, signed. */
    var value = 0f
        private set
    private var peak = 0f
    private var attack = 0f
    private var from = 0f
    private var releaseT = 0f
    private var pendingDir = 0
    private var pendingAge = 0f

    /**
     * Kick the surge. A kick that arrives while the engine is not live (a stop/advance/play gap, the cold start's split
     * between the start clearing and the sound rising) is HELD for [PENDING_SECONDS] and applied on the first live tick,
     * never erased by the brakes; a kick whose bound expires dies, so a paused skip that stays paused does not surge on a
     * later resume.
     */
    fun kick(direction: Int, live: Boolean) {
        if (live) {
            apply(direction)
        } else {
            pendingDir = direction
            pendingAge = 0f
        }
    }

    private fun apply(direction: Int) {
        peak = (value + direction * PEAK).coerceIn(-CAP, CAP)
        attack = ATTACK_SECONDS
    }

    /**
     * @param live the engine is playing.
     * @param held a session start is in flight: the envelope waits, so a cold-start kick survives until the sound does.
     */
    fun step(dt: Float, live: Boolean, held: Boolean) {
        if (held) return
        if (pendingDir != 0) {
            if (live) {
                apply(pendingDir)
                pendingDir = 0
            } else {
                pendingAge += dt
                if (pendingAge > PENDING_SECONDS) pendingDir = 0
            }
        }
        if (attack > 0f && live) {
            attack -= dt
            value += (peak - value) * (1f - exp(-dt / ATTACK_TAU))
            from = value
            releaseT = 0f
        } else if (live) {
            attack = 0f
            releaseT = minOf(RELEASE_SECONDS, releaseT + dt)
            value = from * 0.5f * (1f + cos(Math.PI.toFloat() * releaseT / RELEASE_SECONDS))
        } else {
            attack = 0f
            value *= exp(-dt / BRAKE_TAU)
            from = value
            releaseT = 0f
        }
        if (abs(value) < 0.003f) {
            value = 0f
            from = 0f
        }
    }

    fun reset() {
        value = 0f; peak = 0f; attack = 0f; from = 0f; releaseT = 0f; pendingDir = 0; pendingAge = 0f
    }

    companion object {
        /** Extra turning above cruise at one kick's peak: 1 + 3.2 = about 4.2x. */
        const val PEAK = 3.2f

        /** The redline, extra above cruise: 1 + 4.6 = about 5.6x. */
        const val CAP = 4.6f
        const val ATTACK_SECONDS = 0.3f

        /** How long a kick waits for the engine to go live. */
        const val PENDING_SECONDS = 1f
        private const val ATTACK_TAU = 0.09f
        const val RELEASE_SECONDS = 4f
        private const val BRAKE_TAU = 0.22f
    }
}

/**
 * Hosts the cog's turning effects: the Steady Flame's transition multiplier, the holder, and every effect that
 * drives it, in a fixed order under fixed keys. `TransportControls` draws from the returned holder.
 *
 * The speed multiplier is read through `rememberUpdatedState`: the frame loop sees the latest value every frame without
 * the effect restarting (no clock discontinuity).
 */
@Composable
internal fun rememberCogKinematics(
    isPlaying: Boolean,
    transitionActivity: TransitionActivityState,
    isScrubbing: Boolean,
    scrubDirection: Float,
    tapSeekDirection: Float,
    tapSeekTrigger: Int,
    isCollapsed: Boolean,
    rng: Random = Random.Default,
): TurningKinematics {
    // The Steady Flame: cog rotation speed driven by transition state. No Lissajous halo: transition glow is the sole
    // radiant signal (that glow stays at the call site).
    val speedMultiplier by animateFloatAsState(
        targetValue = when (transitionActivity) {
            TransitionActivityState.INACTIVE -> 1.0f              // 24s/rotation (base)
            TransitionActivityState.PREWARMING -> 1.5f            // 16s/rotation
            TransitionActivityState.SWAP_ARMED -> 1.5f            // holds at speed
            TransitionActivityState.TRANSPORT_CYCLE_PENDING -> 1.25f // ~19s/rotation
        },
        animationSpec = tween(800, easing = EaseInOut),
        label = "cogSpeed",
    )
    val currentSpeedMultiplier by rememberUpdatedState(speedMultiplier)
    val currentScrubDirection by rememberUpdatedState(scrubDirection)
    val currentIsScrubbing by rememberUpdatedState(isScrubbing)
    val cog = remember {
        TurningKinematics(
            ratesDegPerSec = floatArrayOf(TurningKinematics.COG_DEG_PER_SEC),
            initialVelocity = if (isPlaying) 1f else 0f,
            speedMultiplier = FloatSource { currentSpeedMultiplier },
            scrubDirection = { currentScrubDirection },
            isScrubbing = { currentIsScrubbing },
            rng = rng,
        )
    }
    with(LocalDensity.current) {
        cog.cogRadiusPx = 48.dp.toPx()
        cog.wispRiseSpeedPx = 22.dp.toPx()
        cog.wispLateralAmpPx = 5.dp.toPx()
    }

    // Keyed on isPlaying: it restarts on a state change.
    LaunchedEffect(isPlaying) { cog.runTurning(isPlaying, isCollapsed) }
    // TurningSpark physics, keyed on the trigger.
    LaunchedEffect(cog.sparkTrigger.value) { cog.runSparkPhysics() }
    LaunchedEffect(Unit) { cog.runHeatFlips() }
    LaunchedEffect(Unit) { cog.runHeatDecayAndWisps() }
    LaunchedEffect(isScrubbing) {
        if (!isScrubbing) return@LaunchedEffect
        cog.runScrubJerk(isCollapsed)
    }
    LaunchedEffect(tapSeekTrigger) {
        if (tapSeekTrigger == 0) return@LaunchedEffect
        val dir = tapSeekDirection
        if (dir == 0f) return@LaunchedEffect
        cog.runWhip(dir, isCollapsed)
    }
    return cog
}
