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

import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import com.voxmachinaaudio.player.audio.luminous.LuminousRingFormat
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * The Luminous EFFECT STACK, the pure part. Everything here
 * is plain Kotlin state and arithmetic with preallocated arrays: no android.graphics, no allocation per frame, runnable
 * under the JVM. The renderers (the Emblem, and the Filament and Cog) read it; none owns a second copy.
 *
 * Ported from the mock: the meter ballistics, the colour
 * drift, the exposure, the full-scale hold and flash, the strand with its stereo ribbon, the trails. What changed is the
 * SOURCE: the mock read a Web Audio analyser; this reads the Engine's own points (true min and max, side energy,
 * zero crossings, full-scale flags).
 */

/**
 * Meter ballistics (the mock's `analyse`): 12 ms attack and 450 ms release over the point stream's level, a slower
 * [glow] following it (350 ms), and the tone's [warmth] following the brightness (600 ms).
 */
internal class LuminousBallistics {
    var level = 0f
        private set
    var glow = 0f
        private set
    var warmth = 0.2f
        private set

    fun step(dt: Float, peak: Float, centroid: Float) {
        val att = 1f - exp(-dt / ATTACK_S)
        val rel = 1f - exp(-dt / RELEASE_S)
        level += (peak - level) * (if (peak > level) att else rel)
        glow += (level - glow) * (1f - exp(-dt / 0.35f))
        warmth += (centroid - warmth) * (1f - exp(-dt / 0.6f))
    }

    fun reset() {
        level = 0f; glow = 0f; warmth = 0.2f
    }

    /** The level as the look reads it: 0..1 with headroom (the mock's `min(1, level * 1.6)`). */
    val lv: Float get() = min(1f, level * 1.6f)

    companion object {
        const val ATTACK_S = 0.012f
        const val RELEASE_S = 0.45f
    }
}

/**
 * The thread's two colours: the cover's main colour for dark tone and a paler one for bright, drifting toward the
 * cover's palette over about 0.9 s, blended by brightness. [mix] allocates nothing.
 */
internal class LuminousThreadColours {
    private val lo = floatArrayOf(DEFAULT_LO[0], DEFAULT_LO[1], DEFAULT_LO[2])
    private val hi = floatArrayOf(DEFAULT_HI[0], DEFAULT_HI[1], DEFAULT_HI[2])
    private val tgtLo = floatArrayOf(DEFAULT_LO[0], DEFAULT_LO[1], DEFAULT_LO[2])
    private val tgtHi = floatArrayOf(DEFAULT_HI[0], DEFAULT_HI[1], DEFAULT_HI[2])

    /** [palette] is the six bytes of lo and hi (r, g, b each) from [LuminousPalette.fromPixels], or null for the default. */
    fun setTargets(palette: IntArray?) {
        for (i in 0 until 3) {
            tgtLo[i] = palette?.get(i)?.toFloat() ?: DEFAULT_LO[i]
            tgtHi[i] = palette?.get(i + 3)?.toFloat() ?: DEFAULT_HI[i]
        }
    }

    fun step(dt: Float) {
        val pk = 1f - exp(-dt / 0.9f)
        for (i in 0 until 3) {
            lo[i] += (tgtLo[i] - lo[i]) * pk
            hi[i] += (tgtHi[i] - hi[i]) * pk
        }
    }

    /** The thread colour at brightness [t] (0 dark .. 1 bright) with [alpha], as a non-premultiplied ARGB int. */
    fun mix(t: Float, alpha: Float): Int {
        val r = (lo[0] + (hi[0] - lo[0]) * t).roundToInt()
        val g = (lo[1] + (hi[1] - lo[1]) * t).roundToInt()
        val b = (lo[2] + (hi[2] - lo[2]) * t).roundToInt()
        val a = (alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        return (a shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
    }

    companion object {
        val DEFAULT_LO = floatArrayOf(232f, 160f, 74f)
        val DEFAULT_HI = floatArrayOf(226f, 234f, 246f)
    }
}

/** The cover's two thread colours from its hue histogram (the mock's `extractPalette`), once per cover. */
internal object LuminousPalette {
    /**
     * A hue histogram of twelve bins weighted toward vivid mid-tones. The strongest hue becomes the dark-tone colour; a
     * clearly different second hue (or a pale form of the first) becomes the bright-tone colour. Both are lifted in
     * lightness so the thread glows on the dark ground.
     *
     * @param pixels opaque ARGB pixels of a small copy of the cover.
     * @return [loR, loG, loB, hiR, hiG, hiB], or null when the cover has no vivid hue (the default colours then serve).
     */
    fun fromPixels(pixels: IntArray): IntArray? {
        if (pixels.isEmpty()) return null
        val binW = DoubleArray(12)
        val binS = DoubleArray(12)
        val binX = DoubleArray(12)
        val binY = DoubleArray(12)
        val hsl = DoubleArray(3)
        for (p in pixels) {
            rgbToHsl((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF, hsl)
            val h = hsl[0]
            val s = hsl[1]
            val l = hsl[2]
            if (l < 0.07 || l > 0.96) continue
            val w = s * s * (1.0 - min(1.0, abs(l - 0.5) * 1.4))
            if (w < 0.01) continue
            val bin = floor(h * 12).toInt() % 12
            binW[bin] += w
            binS[bin] += s * w
            binX[bin] += cos(h * 2 * PI) * w
            binY[bin] += sin(h * 2 * PI) * w
        }
        val ranked = (0 until 12).sortedByDescending { binW[it] }
        val top = ranked[0]
        if (binW[top] < 0.02 * pixels.size) return null
        fun hueOf(b: Int) = ((atan2(binY[b], binX[b]) / (2 * PI)) + 1.0) % 1.0
        fun satOf(b: Int) = (binS[b] / binW[b]).coerceIn(0.4, 0.85)
        val second = ranked.drop(1).firstOrNull { b ->
            val dd = abs(b - top)
            min(dd, 12 - dd) >= 2 && binW[b] > binW[top] * 0.12
        }
        val lo = hslToRgb(hueOf(top), satOf(top), 0.62)
        val hi = if (second != null) {
            hslToRgb(hueOf(second), satOf(second) * 0.55, 0.84)
        } else {
            hslToRgb(hueOf(top), satOf(top) * 0.35, 0.88)
        }
        return intArrayOf(lo[0], lo[1], lo[2], hi[0], hi[1], hi[2])
    }

    internal fun rgbToHsl(r8: Int, g8: Int, b8: Int, out: DoubleArray) {
        val r = r8 / 255.0
        val g = g8 / 255.0
        val b = b8 / 255.0
        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        val l = (mx + mn) / 2
        if (mx == mn) {
            out[0] = 0.0; out[1] = 0.0; out[2] = l
            return
        }
        val d = mx - mn
        val s = if (l > 0.5) d / (2 - mx - mn) else d / (mx + mn)
        val h = when (mx) {
            r -> (g - b) / d + (if (g < b) 6 else 0)
            g -> (b - r) / d + 2
            else -> (r - g) / d + 4
        }
        out[0] = h / 6; out[1] = s; out[2] = l
    }

    internal fun hslToRgb(h: Double, s: Double, l: Double): IntArray {
        fun f(n: Int): Int {
            val k = (n + h * 12) % 12
            val a = s * min(l, 1 - l)
            return (255 * (l - a * max(-1.0, min(min(k - 3, 9 - k), 1.0)))).roundToInt()
        }
        return intArrayOf(f(0), f(8), f(4))
    }
}

/**
 * Exposure (the mock's `meterExposure`): the light is additive, so a dense loud passage stacks to white and buries
 * the thread. Like a camera the picture stops down when its light grows too bright (it never brightens what is dim),
 * easing over about a second (0.5 s down, 1.2 s up), so quiet material is untouched.
 *
 * The mock read the bloom image back over the full-scale ring's bore. The Engine's light is not an image the CPU can
 * read, so the meter is ANALYTIC over the same region: the ribbon and stroke coverage the strands lay over the bore,
 * in the units the mock's mean used (max channel times alpha, per pixel of the bore).
 */
internal class LuminousExposure {
    var value = 1f
        private set

    /**
     * The ceiling this stage meters against: [CEILING] over the Emblem's bore; the Filament and Cog lowers it (its
     * renderer's own, [LuminousVariant.exposureCeiling]) because its light is metered over the whole stage.
     */
    var ceiling = CEILING

    fun reset() {
        value = 1f
    }

    /** @param meanNoExposure the metered light over the bore at exposure 1. */
    fun step(dt: Float, meanNoExposure: Float) {
        val want = min(1f, ceiling / max(1e-4f, meanNoExposure))
        value += (want - value) * (1f - exp(-dt / (if (want < value) 0.5f else 1.2f)))
    }

    companion object {
        /** Just above the nocturne's loudest section on the emblem's stage (the mock's EXPO_CEIL; the cog stage's is lower). */
        const val CEILING = 0.2f
    }
}

/**
 * Full scale on the inner ring (the mock's `fsHold`, `clipFlash`): a lone point at full scale sparks where the
 * waveform meets the ring; a passage that keeps reaching it makes the whole ring burn steadily instead (an EMA, rising
 * with tau 0.4 s, falling with tau 1.5 s), so the ring tells the truth without strobing.
 */
internal class LuminousFullScale {
    var hold = 0f
        private set
    var flash = 0f
        private set
    var flashPoint = 0
        private set
    var flashSign = 1
        private set

    /** @param hit a full-scale FLAG is set on a point of the window; [point] its window index, [sign] +1 or -1. */
    fun step(dt: Float, hit: Boolean, point: Int, sign: Int) {
        if (hit) {
            flash = 1f
            flashPoint = point
            flashSign = sign
        }
        hold += ((if (hit) 1f else 0f) - hold) * (1f - exp(-dt / (if (hit) 0.4f else 1.5f)))
        flash *= exp(-dt / 0.35f)
    }

    fun reset() {
        hold = 0f; flash = 0f
    }
}

/** What a renderer's strand looks like: where the thread runs and how tall full scale is, per position `u` in 0..1. */
internal interface StrandShape {
    fun x(u: Float): Float
    fun centreY(u: Float): Float

    /** Full scale's height above the centre line at [u] (the emblem: the full-scale circle's own height). */
    fun half(u: Float): Float

    /** The least ribbon half-thickness at half-height [h], so a mono signal keeps a visible line. */
    fun ribbonFloor(h: Float): Float

    /**
     * The most the ribbon's half-thickness may reach at half-height [h]: half of it (the Emblem, whose ribbon lies inside
     * the full-scale circle). The free filament's ribbon has no cap (the mock's `T`), so it overrides this.
     */
    fun ribbonCap(h: Float): Float = 0.5f * h
}

/**
 * What the stage's renderer lends the shared light: its strand shape, the area its exposure is
 * metered over, and where the receding trails vanish. The Emblem meters the bore of its full-scale ring and its trails
 * recede into the centre; the Filament and Cog meters the whole stage and recedes up into the cog's bore.
 */
internal interface StageGeometry : StrandShape {
    /** The metered region's area in px squared (the exposure's divisor). */
    val boreArea: Float

    /** The point the trails shrink toward as they age, in the stage's coordinates. */
    val vanishX: Float
    val vanishY: Float

    /** Pixels per dp: the strokes' unit. */
    val density: Float

    /** The thread's light fades out over this many px at each side of the stage (0: it does not), baked into its sprites and fields. */
    val edgeFadePx: Float get() = 0f

    /** The stage's width in px, for [edgeFadePx]'s right side. */
    val stageWidthPx: Float get() = 0f

}

/**
 * The present strand, as flat preallocated arrays a renderer reads, and the tables of what an AGE does to a trail.
 * The strand holds the thread's y and the ribbon's half-thickness per point; x is the shape's. Only the present is computed
 * here, once per tick; a trail is a STAMP of the present ([LuminousTrailRing]) that ages by these tables: it fades
 * (0.958 per 60th of a second) and shrinks toward the vanishing point (0.9915 per 60th). The tables are indexed by slot
 * (slot j is the age [AGE_STEP_S] x j seconds); [alphaAt] and [scaleAt] read them at any age, between the slots linearly.
 */
internal class LuminousStrands(val points: Int = LuminousRingFormat.SCREEN_POINTS.toInt()) {
    val x = FloatArray(points)
    val y = FloatArray(points)
    val t = FloatArray(points)

    /** The present's level 0..1 (the ballistics' own, set by the caller). */
    var lv = 0f

    /** Per slot: the exact fade alpha and the shrink scale of its age. */
    val alpha = FloatArray(SLOTS) { a -> 0.958f.pow60(a * AGE_STEP_S) }
    val scale = FloatArray(SLOTS) { a -> 0.9915f.pow60(a * AGE_STEP_S) }

    /** The fade alpha of a trail [ageSeconds] old. */
    fun alphaAt(ageSeconds: Float): Float = tableAt(alpha, ageSeconds)

    /** The shrink scale of a trail [ageSeconds] old. */
    fun scaleAt(ageSeconds: Float): Float = tableAt(scale, ageSeconds)

    private fun tableAt(table: FloatArray, ageSeconds: Float): Float {
        val f = (ageSeconds / AGE_STEP_S).coerceIn(0f, (SLOTS - 1).toFloat())
        val i = min(f.toInt(), SLOTS - 2)
        return table[i] + (table[i + 1] - table[i]) * (f - i)
    }

    /** The present's ribbon area and the stroke path length, in px (for the exposure meter). */
    var ribbonArea = 0f
        private set
    var pathLength = 0f
        private set

    /**
     * The present strand's ENVELOPE: per point, y of the true maximum ([hi], the top of
     * the band) and of the true minimum ([lo], the bottom), and the band's area in px squared. The thread's centre line
     * ([y]) runs through the band's middle, so where min equals max the band collapses to the line. Only the present
     * strand carries it. One computation feeds the crisp layer, the bloom and the mask.
     */
    val hi = FloatArray(points)
    val lo = FloatArray(points)
    var bandArea = 0f
        private set

    // The present strand's own values (kept so a pause can settle them flat).
    private val presentMin = FloatArray(points)
    private val presentMax = FloatArray(points)
    private val presentSd = FloatArray(points)

    /** Load the present window ending at history index [endIdx] and compute the strand. Returns the window's peak. */
    fun loadPresent(history: LuminousPointHistory, endIdx: Int, shape: StrandShape): Float {
        val peak = loadWindow(history, endIdx)
        compute(shape)
        return peak
    }

    /** Settle the present strand toward flat by [factor] (the mock's `exp(-dt / 0.2)`) and recompute it. */
    fun settlePresent(factor: Float, shape: StrandShape) {
        for (k in 0 until points) {
            presentMin[k] *= factor
            presentMax[k] *= factor
            presentSd[k] *= factor
        }
        compute(shape)
    }

    /** Flat: forget the present strand's values (the stage was rebuilt). */
    fun clearPresent() {
        presentMin.fill(0f)
        presentMax.fill(0f)
        presentSd.fill(0f)
    }

    private fun loadWindow(history: LuminousPointHistory, endIdx: Int): Float {
        var peak = 0f
        for (k in 0 until points) {
            val idx = endIdx - (points - 1) + k
            if (idx < 0 || idx >= history.size) {
                presentMin[k] = 0f
                presentMax[k] = 0f
                presentSd[k] = 0f
                continue
            }
            // A NaN is read as silence (0), as the native reducer does: `coerceIn` passes NaN, and `exposure.step` cannot recover from
            // one, so the picture would hold dark until the stage is re-entered. This is the one door where the ring's values enter the look.
            // A DSD point is drawn at [DSD_DISPLAY_GAIN] (PCM at 1, unchanged); the gain comes before the clamp, so ±1 still bounds every value.
            val gain = if (history.isPcmAt(idx)) 1f else DSD_DISPLAY_GAIN
            val rawMin = history.minAt(idx)
            val rawMax = history.maxAt(idx)
            val mn = if (rawMin.isNaN()) 0f else (rawMin * gain).coerceIn(-1f, 1f)
            val mx = if (rawMax.isNaN()) 0f else (rawMax * gain).coerceIn(-1f, 1f)
            presentMin[k] = mn
            presentMax[k] = mx
            peak = max(peak, max(abs(mn), abs(mx)))
            val fr = history.framesAt(idx)
            val sideSq = history.sideSqAt(idx)
            // The side RMS is sqrt(sideSq / frames), linear in the values, so the same gain scales it (after the root). It is NOT clamped to ±1 as
            // min/max are: on DSD it can reach about 1.41 (the √2 display gain on a full-scale side: fully opposed channels give |side| = 1), and its bound is `shape.ribbonCap(h)`
            // in `compute`, not the clamp.
            presentSd[k] = if (fr > 0 && sideSq > 0f) sqrt(sideSq / fr) * gain else 0f   // NaN and negative read as 0
        }
        return peak
    }

    private fun compute(shape: StrandShape) {
        val n = points
        var area = 0f
        var band = 0f
        var len = 0f
        var dx = 0f
        for (k in 0 until n) {
            val u = k / (n - 1).toFloat()
            val h = shape.half(u)
            x[k] = shape.x(u)
            val c = shape.centreY(u)
            y[k] = c - 0.5f * (presentMin[k] + presentMax[k]) * h
            hi[k] = c - presentMax[k] * h
            lo[k] = c - presentMin[k] * h
            band += lo[k] - hi[k]
            val sm = (presentSd[max(0, k - 2)] + 2f * presentSd[max(0, k - 1)] + 3f * presentSd[k] +
                2f * presentSd[min(n - 1, k + 1)] + presentSd[min(n - 1, k + 2)]) / 9f
            t[k] = min(shape.ribbonCap(h), sm * h * 2.2f + shape.ribbonFloor(h))
            area += 2f * t[k]
        }
        if (n > 1) {
            dx = abs(x[1] - x[0])
            for (k in 0 until n - 1) {
                val dy = y[k + 1] - y[k]
                len += sqrt(dx * dx + dy * dy)
            }
        }
        ribbonArea = area * dx
        bandArea = band * dx
        pathLength = len
    }

    companion object {
        /** Trails are stamped every 50 ms of AUDIO time, a 21 ms window each (they never overlap: the receding look). */
        const val AGE_STEP_S = 0.05f

        /** The age tables' length: ages 0 to 1.6 s (the fade 0.958 per 60th of a second falls below 0.015 at about 1.63 s). */
        const val SLOTS = 33

        /**
         * The display gain of a DSD point, the square root of two. SACD's reference level is half modulation, so music
         * peaks at 0.4 to 0.5 of the ring's scale and would draw at half the height of a full-scale PCM track; the format's
         * permitted maximum (0.71 of scale, +3 dB) reaches full height at this gain, so nothing draws flat. Applied at
         * [loadWindow] only, to min, max, peak and side RMS together; the ring keeps what the route handed over.
         */
        const val DSD_DISPLAY_GAIN = 1.41421356f

        /** One point is 125 microseconds. */
        const val POINTS_PER_SECOND = 1_000_000f / LuminousRingFormat.SLICE_MICROS

        /** How many heard points the history retains behind the clock: the present window (the trails are stamps, not history). */
        const val RETAIN_POINTS = LuminousRingFormat.SCREEN_POINTS.toInt()
    }
}

private fun Float.pow60(ageSeconds: Float): Float = exp(ln(this) * 60f * ageSeconds)

/**
 * The power-of-two reduction the GPU blur applies before it blurs (sigma halved until it is at most 4): the grid its
 * samples lie on. It counts in the pad of a light field ([cropPadPx]).
 */
internal fun blurGridPx(sigmaPx: Float): Int {
    var grid = 1
    var s = sigmaPx
    while (s > 4f) {
        s *= 0.5f
        grid *= 2
    }
    return grid
}

/**
 * The margin a light field keeps beyond the thread's reach: the half stroke, the blur's kernel (three sigma: the
 * kernel is truncated there, so beyond it a blurred pixel is exactly clear), two grid cells for the reduction's own
 * footprint, and a pixel for antialiasing. With no blur ([sigmaPx] under half a pixel) only the stroke and the pixel.
 */
internal fun cropPadPx(sigmaPx: Float, grid: Int, halfStrokePx: Float): Float =
    halfStrokePx + 1f + (if (sigmaPx >= 0.5f) kotlin.math.ceil(3f * sigmaPx) + 2f * grid else 0f)

/**
 * The shared state of the Luminous light: everything a renderer (and the lit background) reads, advanced once per frame
 * by the stage's ticker. The turning, the surge and the sparks are the SAME holder as the player cog's
 * ([TurningKinematics]), with the stage's own values: three rings at 3, -2.2 and 3.8 degrees per second, the surge as
 * the multiplier, the frame clock only.
 */
internal class LuminousLight {
    val ballistics = LuminousBallistics()
    val colours = LuminousThreadColours()
    val exposure = LuminousExposure()
    val fullScale = LuminousFullScale()
    val surge = SurgeEnvelope()

    // One turning value set per renderer, each its OWN instance of the foundation and sharing no state with the player
    // cog or with the other (K2). The surge is the shared multiplier; only the active renderer's is stepped.
    private val emblemKin = TurningKinematics(
        ratesDegPerSec = floatArrayOf(RATE_OUTER, RATE_BAND, RATE_FULL_SCALE),
        initialVelocity = 0f,
        speedMultiplier = FloatSource { 1f + surge.value },
    )
    private val cogKin = TurningKinematics(
        // Ring 0 the near cog, then one ring per far cog (`RATE_COG * FAR_DEPTH * rNear / r`, signed), nudged by its rate's weight.
        ratesDegPerSec = FarCogs.ringRates(),
        initialVelocity = 0f,
        speedMultiplier = FloatSource { 1f + surge.value },
        nudgeWeights = FarCogs.nudgeWeights(),
    )

    /** The renderer this light serves (the exposure's ceiling and the turning are its). Switch with [selectVariant]. */
    var variant = LuminousVariant.EMBLEM
        private set

    /** The active renderer's turning: the Emblem's three rings, or the near cog's one. */
    val kin: TurningKinematics get() = if (variant == LuminousVariant.FILAMENT_COG) cogKin else emblemKin

    /**
     * Swap the renderer this light serves. Both turnings come to rest with their sparks, the surge is dropped and the
     * exposure takes the new stage's ceiling; the ballistics, colours and hush carry on (they read the point history,
     * which a swap never touches). The trails do NOT carry: each renderer owns its own ring, and the two geometries differ
     * (the Emblem's strand lies across its full-scale circle, the cog's thread across the stage), so the outgoing sprites
     * could not be drawn by the incoming renderer. The incoming ring is empty and its present line arrives within a frame
     * or two of the swap.
     */
    fun selectVariant(next: LuminousVariant) {
        if (next == variant) return
        variant = next
        exposure.ceiling = next.exposureCeiling
        emblemKin.resetToRest()
        cogKin.resetToRest()
        surge.reset()
    }
    val strands = LuminousStrands()

    /** Bumped once per frame: read inside a draw scope to redraw (never recompose). */
    val tick = mutableIntStateOf(0)

    /** The trail light's gain: 1 live, easing to 0 over about a second after a pause (the old trails recede out). */
    var trailGain = 0f
        private set

    /**
     * The audio clock the trails age by, in seconds: the heard points since the history was last cleared, at 125
     * microseconds a point. It advances only while the strand is live and holds across a pause; never wall time.
     */
    var audioSeconds = 0.0
        private set

    /**
     * Bumped by the stage when its geometry changes (a rotation or a resize): the trails' stamps were rasterised in the
     * old geometry. Folded into [streamEpoch], so they take the existing fade; never a latch.
     */
    var layoutGeneration = 0

    /**
     * The stream's identity, the history's clear count (plus the [layoutGeneration]); a trail stamped under
     * another value belongs to a stream that is gone (a seek, a new track, a new layout). Both terms only grow, so the sum
     * never returns to a value it left.
     */
    var streamEpoch = 0
        private set

    /** The present window's level 0..1 and tone 0..1, for the renderers. */
    val lv: Float get() = ballistics.lv

    /** Where the stage and the lit background sit in the root (set from layout callbacks; read at draw). */
    var stageRootX = 0f
    private val stageRootYState = mutableFloatStateOf(0f)

    /** The stage's root top: a snapshot value, so the Emblem's floor (the controls' top less this) is observed as ONE figure. */
    var stageRootY: Float
        get() = stageRootYState.floatValue
        set(value) {
            stageRootYState.floatValue = value
        }
    var litRootX = 0f
    var litRootY = 0f

    /** The root top of the control/lyrics area (the transport wrapper, where the controls and the verse band begin), set from its placement and live through the descent; the Emblem's reflection fades out above it. */
    var controlsRootTop = Float.POSITIVE_INFINITY

    private val controlsRestTopState = mutableFloatStateOf(Float.POSITIVE_INFINITY)

    /**
     * The top of the CONTROL/LYRICS area (the transport wrapper: the transport and the verse band) at FULL LUMINOUS
     * descent, its drop included: its measured top with the live descents taken out, plus the full ones (where the controls rest
     * once LUMINOUS has arrived). The transport keeps its layout space whether shown or faded and the full descent is constant,
     * so it does not move while the controls summon, hide or glide; it does move with real layout changes (a rotation, the
     * system inset, the Vigil countdown row, a taller verse band), which the stage settles before it re-fits the Emblem (a ring
     * resize re-prerenders its metal). A snapshot state; infinite until measured.
     */
    var controlsRestTop: Float
        get() = controlsRestTopState.floatValue
        set(value) {
            controlsRestTopState.floatValue = value
        }

    /**
     * The active renderer's lit-mask field (the worker's newest, in the stage's pixels), or null; set by the stage while
     * it is composed. The lit background draws its cover through it.
     */
    var maskField: (() -> Sprite?)? = null

    /** The lit mask's blur sigma in px, set by the lit background while it draws a cover; 0 and the worker builds no mask. */
    var maskSigmaPx = 0f

    /**
     * "Paused: the thread lies flat, the turning comes to rest, and the whole picture sinks to a hush; play lifts it
     * again from where it stood" (the mock). 0 lifted .. 1 hushed; the renderer darkens by `0.5 * hush`.
     */
    var hush = 0f
        private set

    /**
     * Advance the look one frame.
     *
     * @param live the engine is playing AND the ring is placed: the strand draws the music; otherwise it settles flat.
     * @param playing the engine's playing truth (the hush follows it, not the ring's placement).
     * @param hasStarted a track is loaded or has played in this stay: before that nothing is hushed (the mock's first look).
     * @param heard the heard points in the history, or 0.
     * @param stampsPerSecond the route's stamp rate: frames per second on the Android routes and USB PCM; on the DSD routes the channel-word
     * rate (the ring's stamp unit there, as `sampleRate` is words per second per channel), so it agrees with `framesAt`, which counts words.
     * @param boreArea the full-scale circle's area in px squared, the exposure's metered region.
     * @param trails the displayed renderer's ring of trail stamps: stepped here, once per tick, after the present is known.
     */
    fun update(
        dt: Float,
        live: Boolean,
        playing: Boolean,
        hasStarted: Boolean,
        history: LuminousPointHistory,
        heard: Int,
        stampsPerSecond: Long,
        shape: StageGeometry,
        boreArea: Float,
        trails: LuminousTrailRing,
    ) {
        val n = strands.points
        var peak = 0f
        var centroid = ballistics.warmth
        var hit = false
        var hitPoint = 0
        var hitSign = 1
        if (live && heard > 0) {
            val end = heard - 1
            audioSeconds = (history.evicted + heard) / LuminousStrands.POINTS_PER_SECOND.toDouble()
            peak = strands.loadPresent(history, end, shape)
            // Brightness from the zero-crossing rate: a sine of f crosses zero 2f per second. PCM and DSD alike:
            // a point's crossings are counted over its frames, in the route's stamp unit (words for DSD, where
            // stampsPerSecond is the word rate), so crossings per frame times stamps per second is a rate on both.
            var zc = 0L
            var fr = 0L
            val first = max(0, end - (n - 1))
            for (idx in first..end) {
                zc += history.zeroCrossAt(idx)
                fr += history.framesAt(idx)
                val bits = history.fullScaleAt(idx)
                // DSD never carries a flag; the PCM test is defence in depth.
                if (bits != 0 && history.isPcmAt(idx)) {
                    hit = true
                    hitPoint = idx - (end - (n - 1))
                    hitSign = if (bits and 1 != 0) 1 else -1
                }
            }
            if (zc > 0 && fr > 0 && stampsPerSecond > 0) {
                val f = 0.5f * (zc.toFloat() / fr.toFloat()) * stampsPerSecond.toFloat()
                centroid = ((ln(max(f, 1f)) - LN_250) / (LN_5000 - LN_250)).coerceIn(0f, 1f)
            }
            trailGain = 1f
        } else {
            // Nothing playing: the thread settles flat over a fifth of a second; the trails recede out.
            strands.settlePresent(exp(-dt / SETTLE_TAU_S), shape)
            trailGain *= exp(-dt / 0.3f)
            if (trailGain < 0.01f) trailGain = 0f
        }
        val paused = hasStarted && !playing
        hush += ((if (paused) 1f else 0f) - hush) * (1f - exp(-dt / (if (paused) 0.9f else 0.35f)))
        ballistics.step(dt, peak, centroid)
        fullScale.step(dt, hit, hitPoint, hitSign)
        colours.step(dt)
        strands.lv = ballistics.lv
        streamEpoch = history.clears + layoutGeneration

        // The exposure meter, analytic over the bore, at exposure 1 (the units of the mock's mean): the present, then the
        // trails the ring holds (each by its own age and its stamp-time level).
        val l = strands.lv
        var meanLight = (0.035f + 0.13f * l) * strands.ribbonArea +
            (0.11f + 0.24f * l) * (1.0f + 1.2f * l) * strokeUnit * strands.pathLength + BAND_ALPHA * strands.bandArea
        meanLight += trails.step(this, shape, dt, live && heard > 0)
        exposure.step(dt, 0.9f * meanLight / max(1f, boreArea))
        tick.intValue = tick.intValue + 1
    }

    /** The stroke's px per dp for the meter; set by the stage from the density. */
    var strokeUnit = 1f

    /**
     * Forget the picture (the stage was torn down and rebuilt).
     * @param hushed the engine is paused with a track loaded: the picture starts hushed, not lit.
     */
    fun resetPicture(hushed: Boolean) {
        trailGain = 0f
        // A paused stage returning from the background must not flash lit: the hush is seeded from the playing truth.
        hush = if (hushed) 1f else 0f
        fullScale.reset()
        ballistics.reset()
        exposure.reset()
        strands.clearPresent()
    }

    companion object {
        /** The present envelope band's alpha as the exposure meter counts it (the renderer's band alpha at its mean). */
        const val BAND_ALPHA = 0.3f

        /** The settle's time constant in seconds: the thread lies flat over about a fifth of a second (the Player Visualizer's fade uses it too). */
        const val SETTLE_TAU_S = 0.2f

        /** The rings' cruise rates (stub): the outer ring once per two minutes, the band counter-turning. */
        const val RATE_OUTER = 3f
        const val RATE_BAND = -2.2f
        const val RATE_FULL_SCALE = 3.8f

        /** The near cog's rate (the mock's `dt * 1.0 * v`): one degree per second at cruise, a turn in six minutes. */
        const val RATE_COG = 1f
        private val LN_250 = ln(250f)
        private val LN_5000 = ln(5000f)
    }
}
