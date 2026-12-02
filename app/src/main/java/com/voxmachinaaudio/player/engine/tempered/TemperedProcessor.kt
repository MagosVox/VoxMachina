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

package com.voxmachinaaudio.player.engine.tempered

import com.voxmachinaaudio.player.audio.assay.ButterworthDesign
import com.voxmachinaaudio.player.audio.assay.ZeroInputDecay
import com.voxmachinaaudio.player.audio.tempered.PunchFollower
import com.voxmachinaaudio.player.audio.tempered.SubOctaveSynthesiser
import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import com.voxmachinaaudio.player.common.CrossfadeRamp
import com.voxmachinaaudio.player.common.CrossfadeWindow
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * The Basshead's Benediction's stage, first in the
 * float chain, ahead of the headroom block, in double, per channel, frame-outer:
 *
 * `y = H_t·(x + σ·post(halve(I(src(x)), Q(src(x)))) + (g₁·a + g₃·k·d(t))·LP1(x) + g₁·g·HP1(x))`
 *
 * - **Tier 1**, `a·LP1(x)`: `LP1` is the scan's own first-order low-pass at `f_c`, designed by the same
 *   [ButterworthDesign.lowPass] call at the session's rate, so the stage and the scan share one coefficient source.
 * - **Tier 2**, `σ·synth(x)`: one [SubOctaveSynthesiser] per admissible corner per channel, built at construction for
 *   the session rate (the scan's construction-time bank, `LowBandScanSeries`); [reset] selects the row's corner by
 *   index. The phase-halving divider takes the source band twice, a quarter-cycle apart (`I`, `Q`), and its
 *   output is `|out| ≤ A = √(I² + Q²)` at every sample for any state of its sign; the post-filter is linear, so
 *   `|synth| ≤ ‖h‖₁·max A`. From rest (a join) `A` is the scan's own at the file's rate and samples, `≤ P_A·(1 + ε_A)`, and when the session's
 *   rate differs from the scan's it is that plus `D·P_full` (`D`, the benched absolute rate term, keyed by the pair of rates). After a MID-TRACK reset the two
 *   cold composite fronts (the source band, then each branch) are NOT the scan's until their missing history has decayed
 *   (the cold band-pass overshot by up to 0.9 dB mid-tone), so **the divider is gated**: fed zeros for [synthesisGateFrames] frames, the first `g` at which BOTH fronts'
 *   impulse-response ℓ1 tails `R_X(g) = Σ_{k>g}|h_X(k)|` fall to [TemperedConstants.DIVIDER_GATE_TAIL_L1] (computed at
 *   construction per corner from the fronts themselves), while the source and both branches keep running on the signal.
 *   From the gate's end `A ≤ A_true + √2·P_full·R(gate)`, and that margin is in tier 2's term
 *   `T2 = σ·‖h‖₁·(P_A·(1 + ε_A) + D·P_full + √2·P_full·R(gate))` (`TemperedResolution`; `D` the absolute rate term, keyed by the file's rate); until it, the synthesis is exactly 0 (the
 *   post-filter never left rest). So tier 2 is bounded by its own term in `B` from any state, and takes no fade.
 * - **Tier 3**, `k·d(t)·LP1(x)`: one [PunchFollower] on the channel mean gives `d(t)`, shared by the channels, its
 *   slow envelope seeded from the fast one at a reset; `d` is
 *   clamped at `d_max` inside the follower, a cap on the depth and never on the output. At every reset the
 *   follower's decimation phase is aligned to the track's absolute frame ([reset]'s `trackFrame`), so its updates
 *   fall on the scan's own grid.
 * - **The fourth term (arch.DSP.1(d))**, `g·HP1(x)`: `HP1` is the first-order high-pass at
 *   [TemperedConstants.UPPER_CORNER_HZ] from [ButterworthDesign.highPass] at the session's rate (the scan's own `HP1`), per channel, in double, and `g ≥ 0` the resolver's
 *   `upperGain`, a function of the lift's modelled loudness alone, clamped only downward ([TemperedResolution]'s fourth-term paragraph: the law, its bound
 *   `T4 = 2g·P_full` in `B`, and its withheld cases). It shares `H_t` and is never in `base`, so a cold `HP1` can never reach the dry leg of tier 1's pair. A session
 *   rate whose Nyquist is at or below the corner builds no `HP1` (the constructor never throws) and runs the term as 0, whatever `g` it is handed. With `g = 0` no
 *   arithmetic is added to the sample path, so today's output is bit-identical. At a from-rest reset `HP1`'s input history is seeded with the first sample it sees (a prehistory
 *   held at `x[0]`, whose steady high-pass output is 0), so the term enters without a step and `‖h‖₁·sup|x|` holds; a mid-track reset is covered by the fade. Its state is flushed under
 *   [SUBNORMAL_FLUSH] at the end of every chunk it ran in (a held constant input decays it into subnormals with no all-zero chunk). Its tail at a pole at or within rounding of 0 (a 12 kHz
 *   session) owes the one frame `b₁·x₁ − a₁·y₁` when that reaches an LSB, which [ZeroInputDecay.decayFrames] would read as 0 for a radius ≤ 0.
 * - **`H_t`, `a`, `σ`, `k`, `g`, the corner and the peaks** come from the published [TemperedResolution]. They change only
 *   at [reset]; an identity resolution (or none) leaves every sample untouched, so at slider 0 the output is
 *   bit-identical.
 * - **The fades and the settle window** (`g₁`, `g₃`), after a mid-track reset only (`fromRest` false):
 *   - tier 1 fades in over [CrossfadeWindow.MIN_MS] from the reset by [CrossfadeRamp]'s law, the pair dry =
 *     `H_t·(x + σ·synth)`, wet = `H_t·(x + σ·synth + a·LP1 + g·HP1)` (the fourth term fades in with the lift), mixed by the ramp itself in the two buffers sized once
 *     at construction;
 *   - tier 3 is held at `d = 0` for the follower's **settle window** ([PunchFollower.settleFrames]: the band-pass's
 *     60 dB of decay, then the follower's memory gap from its ℓ1 ceiling down to 1 % of the slow floor at the slow
 *     release, 2.21 s at every family rate; the derivation is the follower's KDoc) while the follower runs on from
 *     rest, and then fades in over the same [CrossfadeWindow.MIN_MS] by the same ramp, the pair dry =
 *     `H_t·(x + σ·synth + a·LP1 + g·HP1)` (the fourth term is in both legs: it never waits on the settle window), wet = the full form. Without the window the slow envelope's seed on a near-silent
 *     first band sample sends `d` to `d_max` within 13 ms of any seek into bass, and a shorter one
 *     closes the seed gap but not the MEMORY gap: a loud bass that stopped just before the seek still weighs on the
 *     scan's slow envelope where the stage's holds nothing. What
 *     remains after the window, `Δd` ≤ 0.0864 dB, is a margin term in `B` (`TemperedResolution`).
 *   Both are functions of time since the reset only, so neither is a limiter. `H_t` applies from the first
 *   sample. A from-rest reset (a join, a T14 cut, a cold start) applies the full form at once: the stage's follower
 *   then runs the scan's exact trajectory, which is what `P_shape` was measured from.
 * - **A reset** clears every filter, the divider's phase and the follower: every track starts from rest at its join
 *   (the outgoing track's ring-out is dropped, arch.DSP.1's named exception for
 *   this stage).
 * - **[tailFrames] is sized from the LIVE state** (flushed,
 *   never dropped): the frames the stage still owes once its input stops, down to one 24-bit LSB (the class's
 *   `LSB`), from what its filters hold at that moment and never from a worst-case bound. Per channel:
 *   - the `LP1` path (tiers 1 and 3): its zero-input response is exactly `y(0)·(−a₁)ⁿ` with `y(0) = b₁·x₁ − a₁·y₁`
 *     from the live state; its weight is at most `(|a| + k·d_max)·H_t` whatever the follower does;
 *   - the `HP1` path (the fourth term): the same form on its own pole, `y(0)·(−a₁)ⁿ` with `y(0) = b₁·x₁ − a₁·y₁` from its own live state and weight `g·H_t`, so a track
 *     ending on highs with no low-band weight still owes its ring-out;
 *   - the synthesis path, in CLOSED FORM from the live state, no frame walked (the pacing thread owes none): the frames
 *     until both composite fronts' modal bounds ([ZeroInputDecay] over the source band then each branch) stay under
 *     the level at which `‖h‖₁·|out|` ≤ half an LSB for any divider phase (`|out| ≤ A = √(I² + Q²)`; the divider is not
 *     linear, so nothing after it is read linearly while the fronts still move), then the post-filter's own ring from
 *     its live state plus its response to what the divider emitted meanwhile, bounded by the fronts' initial envelope
 *     times the post-filter's impulse-response ℓ1 tail (`synthesisTail`'s KDoc carries the argument). Conservative by
 *     construction, never under; a coincident pole pair takes a bounded walk instead (never, for these designs).
 *     Inside the divider's gate the closed form ignores the gate (it only zeroes outputs), except a post-filter at
 *     rest that the gate outlasts the fronts' quiet point, which owes nothing.
 *   Proven against the actual ring-out walked from live states captured at many points of stress signals
 *   (`TemperedStageTailsTest` against the actual ring-out, `TemperedStageMemoAndTailTest` against the brute-force walk).
 *   Never the native EQ's zero-biquad-tail shape.
 *
 * Nothing allocates in [process] or [tailFrames]: the bank, the shadows, the follower, the fade buffers, the modal
 * scratch and the per-frame scratch are built once.
 *
 * Threads: the session build seeds it once ([reset] from rest, and [isActive] read for the chain list) on the build
 * coroutine BEFORE the session starts; from then on [reset], [process] and [tailFrames] run on the pacing thread only.
 */
class TemperedProcessor(
    private val channelCount: Int,
    private val sampleRateHz: Int,
) {

    private val b0: Double
    private val b1: Double
    private val a1: Double

    /** The fourth term's `HP1` coefficients (the class KDoc); built only when the session rate's Nyquist lies above [TemperedConstants.UPPER_CORNER_HZ]. */
    private val hasUpper: Boolean
    private val hb0: Double
    private val hb1: Double
    private val ha1: Double

    init {
        require(channelCount > 0) { "channelCount must be > 0" }
        val section = ButterworthDesign.lowPass(1, TemperedConstants.SHELF_CORNER_HZ, sampleRateHz).single()
        b0 = section.b0
        b1 = section.b1
        a1 = section.a1
        hasUpper = sampleRateHz / 2.0 > TemperedConstants.UPPER_CORNER_HZ
        if (hasUpper) {
            val high = ButterworthDesign.highPass(1, TemperedConstants.UPPER_CORNER_HZ, sampleRateHz).single()
            hb0 = high.b0
            hb1 = high.b1
            ha1 = high.a1
        } else {
            hb0 = 0.0
            hb1 = 0.0
            ha1 = 0.0
        }
    }

    /** The fade's length in frames: [CrossfadeWindow.MIN_MS] of output time. */
    private val fadeLength: Int = CrossfadeWindow.clampFrames(0L, sampleRateHz)

    private val x1 = DoubleArray(channelCount)
    private val y1 = DoubleArray(channelCount)
    private val xh1 = DoubleArray(channelCount)
    private val yh1 = DoubleArray(channelCount)

    // Tier 2's bank, [corner][channel], its shadows for the tail, and tier 3's follower, built once for the session rate.
    private val synthesisers: Array<Array<SubOctaveSynthesiser>> = Array(TemperedConstants.ADMISSIBLE_CORNERS_HZ.size) { s ->
        Array(channelCount) { SubOctaveSynthesiser(TemperedConstants.ADMISSIBLE_CORNERS_HZ[s], sampleRateHz) }
    }
    private val shadows: Array<Array<SubOctaveSynthesiser>> = Array(TemperedConstants.ADMISSIBLE_CORNERS_HZ.size) { s ->
        Array(channelCount) { SubOctaveSynthesiser(TemperedConstants.ADMISSIBLE_CORNERS_HZ[s], sampleRateHz) }
    }
    private val follower = PunchFollower(sampleRateHz)
    private val inverseChannelCount = 1.0 / channelCount

    /** Tier 3's settle window after a mid-track reset, frames ([PunchFollower.settleFrames]). */
    val settleFrames: Int = follower.settleFrames

    /**
     * The divider's gate after a mid-track reset, frames, per admissible corner (the class KDoc;
     * [SubOctaveSynthesiser.gateFrames] at [TemperedConstants.DIVIDER_GATE_TAIL_L1]).
     */
    val synthesisGateFrames: IntArray = IntArray(TemperedConstants.ADMISSIBLE_CORNERS_HZ.size) { s ->
        SubOctaveSynthesiser.gateFrames(synthesisers[s][0], TemperedConstants.DIVIDER_GATE_TAIL_L1)
    }

    private val decay = ZeroInputDecay(
        synthesisers.maxOf { bank -> max(bank[0].frontI.size, bank[0].postSections.size) },
    )

    /**
     * The post-filter's impulse-response modes per corner (`|h(k)| ≤ Σ g_j·ρ_j^(k−1)`, k ≥ 1), read once from a unit impulse
     * through the shadow's post-filter: the closed-form tail's bound on how long the post-filter rings from the divider's
     * output before the fronts went quiet ([synthesisTail]). Null for a corner whose poles are not distinct, which the
     * tail then walks instead.
     */
    private val postImpulseAmplitude: Array<DoubleArray?>
    private val postImpulseRadius: Array<DoubleArray?>

    init {
        check(settleFrames >= fadeLength) { "the settle window must outlast tier 1's fade" }
        val corners = TemperedConstants.ADMISSIBLE_CORNERS_HZ.size
        postImpulseAmplitude = arrayOfNulls(corners)
        postImpulseRadius = arrayOfNulls(corners)
        for (s in 0 until corners) {
            val post = shadows[s][0].post
            post.reset()
            post.process(1.0)
            val count = decay.modes(post)
            if (count > 0) {
                postImpulseAmplitude[s] = decay.amplitude.copyOf(count)
                postImpulseRadius[s] = decay.radius.copyOf(count)
            }
            post.reset()
        }
    }

    // Per-frame scratch, so the frame's LP1 and synthesis are at hand once d(t) is known.
    private val lpOfFrame = DoubleArray(channelCount)
    private val synthOfFrame = DoubleArray(channelCount)
    private val hpOfFrame = DoubleArray(channelCount)

    private var shelfGain = 0.0
    private var headroom = 1.0
    private var sigma = 0.0
    private var shapingGain = 0.0
    /** The fourth term's `g`, 0 when withheld or when this session rate has no `HP1`; [upperActive] is `upperGain > 0`. */
    private var upperGain = 0.0
    private var upperActive = false
    /** Set at a from-rest reset with the term running: the next frame seeds `HP1`'s input history with its first sample. */
    private var upperSeed = false
    private var cornerIndex = -1
    /** The selected corner's row of the bank, cached at [reset]; null with no corner. */
    private var activeRow: Array<SubOctaveSynthesiser>? = null
    /** Tier 1's fade position, frames; [fadeLength] once in. */
    private var liftFadePos = fadeLength
    /** Frames since the reset, saturating at the end of tier 3's fade ([settleFrames] + [fadeLength]). */
    private var sinceReset = 0
    /** Frames the divider's gate still holds (zeros into the divider); 0 from rest and once the gate has lifted. */
    private var gateRemaining = 0
    private var tailDirty = true
    private var tailCache = 0

    /** The fronts' modes (both of `I` and `Q`) in hand for [synthesisTail]'s closed form; sized once. */
    private val frontAmplitude = DoubleArray(4 * synthesisers.maxOf { it[0].frontI.size })
    private val frontRadius = DoubleArray(4 * synthesisers.maxOf { it[0].frontI.size })

    /** The resolution the stage now runs, as last [reset]. Null before the first reset. */
    var resolution: TemperedResolution? = null
        private set

    /** Whether the stage changes the signal: a tempered resolution is in force. */
    val isActive: Boolean get() = resolution is TemperedResolution.Tempered

    // Sized once for the whole fade, so the pacing thread never allocates.
    private val dry = FloatArray(fadeLength * channelCount)
    private val wet = FloatArray(fadeLength * channelCount)

    /**
     * A reset site: run [next] from rest at the track's frame [trackFrame] (the frame the next [process]
     * carries, in this stage's own frames; 0 at a track's start). [fromRest] true (a join, a T14 cut, a cold start
     * at 0) applies the full form at once; false (a seek, the Apply Now rewind, a restart mid-track) fades tier 1
     * in, gates the divider for the corner's [synthesisGateFrames] and holds tier 3 for the settle window before its
     * own fade. [trackFrame] sets the follower's decimation phase to the scan's grid at every reset
     * ([PunchFollower.reset]).
     */
    fun reset(next: TemperedResolution?, fromRest: Boolean, trackFrame: Long) {
        resolution = next
        val tempered = next as? TemperedResolution.Tempered
        shelfGain = tempered?.shelfGain ?: 0.0
        headroom = tempered?.headroomLinear ?: 1.0
        shapingGain = tempered?.shapingGain ?: 0.0
        // A session with no HP1 (Nyquist at or below the corner) treats any g as 0; a non-finite or negative g is no term.
        val upper = tempered?.upperGain ?: 0.0
        upperGain = if (hasUpper && upper.isFinite() && upper > 0.0) upper else 0.0
        upperActive = upperGain > 0.0
        upperSeed = upperActive && fromRest
        val corner = tempered?.synthesisCornerHz
        cornerIndex = -1
        if (corner != null) {
            val corners = TemperedConstants.ADMISSIBLE_CORNERS_HZ
            for (i in corners.indices) if (corners[i] == corner) { cornerIndex = i; break }
        }
        activeRow = if (cornerIndex >= 0) synthesisers[cornerIndex] else null
        // No corner, no synthesis: the resolver hands a corner with every σ > 0, so this only guards a hand-built resolution.
        sigma = if (cornerIndex >= 0) tempered?.sigma ?: 0.0 else 0.0
        x1.fill(0.0)
        y1.fill(0.0)
        xh1.fill(0.0)
        yh1.fill(0.0)
        for (bank in synthesisers) for (s in bank) s.reset()
        follower.reset(trackFrame)
        liftFadePos = if (fromRest) fadeLength else 0
        sinceReset = if (fromRest) settleFrames + fadeLength else 0
        gateRemaining = if (fromRest || cornerIndex < 0) 0 else synthesisGateFrames[cornerIndex]
        tailDirty = true
    }

    /**
     * The frames of ring-out the stage still owes once its input stops, from its LIVE state (the class KDoc), below one
     * 24-bit LSB. Zero while the stage is identity or at rest. Computed on demand and cached until the state changes.
     */
    val tailFrames: Int
        get() {
            if (tailDirty) {
                tailCache = liveTail()
                tailDirty = false
            }
            return tailCache
        }

    /**
     * Process [frames] interleaved frames of [buf] in place. Identity: untouched. A chunk whose input is all exact zeros
     * ends with [flushSubnormals]: Direct Form I with zero input settles on subnormal fixed points (after 5 to 15 s)
     * that cost real time per sample and never reach 0. The check is one early-exit scan at the chunk's start (a
     * sounding chunk exits at its first non-zero sample); a flush touches only values under [SUBNORMAL_FLUSH], so
     * nothing a sounding stage holds changes. A non-zero chunk that follows a flushed silent chunk can differ from an
     * unflushed chain by under 1e-30 in zero-valued samples (the flush zeroes values that small); identity is
     * unaffected, since an identity stage returns before the flush.
     */
    fun process(buf: FloatArray, frames: Int) {
        if (!isActive || frames <= 0) return
        val silent = isSilent(buf, frames * channelCount)
        processChunk(buf, frames)
        if (silent) flushSubnormals()
        if (upperActive) flushUpperState()
    }

    /** Zero the fourth term's `HP1` state under [SUBNORMAL_FLUSH] in magnitude (nothing at or above it changes); runs only where the term ran. */
    private fun flushUpperState() {
        for (c in 0 until channelCount) {
            if (abs(xh1[c]) < SUBNORMAL_FLUSH) xh1[c] = 0.0
            if (abs(yh1[c]) < SUBNORMAL_FLUSH) yh1[c] = 0.0
        }
    }

    private fun isSilent(buf: FloatArray, count: Int): Boolean {
        for (i in 0 until count) if (buf[i] != 0.0f) return false
        return true
    }

    /**
     * Set to 0 every filter state under [SUBNORMAL_FLUSH] in magnitude: tier 1's `LP1`, the fourth term's `HP1`, the selected corner's synthesiser
     * (source band, both branches, post-filter) and tier 3's follower. The other corners' rows are at rest (a reset
     * clears every bank and only the selected row runs), and the tail's shadows take the live state at each query.
     */
    private fun flushSubnormals() {
        for (c in 0 until channelCount) {
            if (abs(x1[c]) < SUBNORMAL_FLUSH) x1[c] = 0.0
            if (abs(y1[c]) < SUBNORMAL_FLUSH) y1[c] = 0.0
            if (abs(xh1[c]) < SUBNORMAL_FLUSH) xh1[c] = 0.0
            if (abs(yh1[c]) < SUBNORMAL_FLUSH) yh1[c] = 0.0
        }
        activeRow?.let { row -> for (s in row) s.flushBelow(SUBNORMAL_FLUSH) }
        follower.flushBelow(SUBNORMAL_FLUSH)
    }

    /**
     * Every filter state the stage holds, for the flush test (read-only; allocates): tier 1's `LP1` (`x1`, `y1` per channel),
     * every synthesiser of every corner and channel (source band, both branches, post-filter: four values per section) and
     * tier 3's follower (band-pass and anti-alias sections, the envelopes, the smoother, the interpolation pair), then the fourth term's `HP1` (`xh1`, `yh1` per channel, last). The shadows
     * take the live state at each tail query and hold none of their own.
     */
    internal fun filterStatesForTest(): DoubleArray {
        val out = ArrayList<Double>()
        for (c in 0 until channelCount) { out += x1[c]; out += y1[c] }
        for (bank in synthesisers) for (sy in bank) sy.appendStatesTo(out)
        follower.appendStatesTo(out)
        for (c in 0 until channelCount) { out += xh1[c]; out += yh1[c] }
        return out.toDoubleArray()
    }

    private fun processChunk(buf: FloatArray, frames: Int) {
        tailDirty = true
        var done = 0
        // Tier 1's fade, d masked (the window outlasts it: the init check).
        if (liftFadePos < fadeLength) {
            val n = minOf(frames, fadeLength - liftFadePos)
            fillPair(buf, 0, n, shapingPair = false)
            CrossfadeRamp.mix(dry, 0, wet, 0, buf, 0, n, channelCount, liftFadePos, fadeLength)
            liftFadePos += n
            advance(n)
            done = n
        }
        if (shapingGain > 0.0) {
            // The settle window: the full lift, the follower running, d held at 0.
            if (done < frames && sinceReset < settleFrames) {
                val n = minOf(frames - done, settleFrames - sinceReset)
                processFull(buf, done, done + n, shaping = false)
                advance(n)
                done += n
            }
            // Tier 3's fade at the window's end.
            if (done < frames && sinceReset < settleFrames + fadeLength) {
                val n = minOf(frames - done, settleFrames + fadeLength - sinceReset)
                fillPair(buf, done, n, shapingPair = true)
                CrossfadeRamp.mix(dry, 0, wet, 0, buf, done * channelCount, n, channelCount, sinceReset - settleFrames, fadeLength)
                advance(n)
                done += n
            }
        }
        if (done < frames) processFull(buf, done, frames, shaping = shapingGain > 0.0)
    }

    private fun advance(frames: Int) {
        val limit = settleFrames + fadeLength
        sinceReset = if (sinceReset >= limit - frames) limit else sinceReset + frames
    }

    /**
     * Fill [dry] and [wet] for [n] frames from frame [fromFrame]: tier 1's pair (dry = `H·base`, wet = `H·(base +
     * a·LP1)`, `d` masked) or tier 3's (dry = `H·(base + a·LP1)`, wet = the full form), `base = x + σ·synth`; with the fourth term running, `+ g·HP1` is in tier 1's wet leg and in both of tier 3's.
     */
    private fun fillPair(buf: FloatArray, fromFrame: Int, n: Int, shapingPair: Boolean) {
        var i = fromFrame * channelCount
        var o = 0
        for (frame in 0 until n) {
            val d = frameState(buf, i)
            val dryCoefficient = if (shapingPair) shelfGain else 0.0
            val wetCoefficient = if (shapingPair) shelfGain + shapingGain * d else shelfGain
            for (c in 0 until channelCount) {
                val base = buf[i + c].toDouble() + sigma * synthOfFrame[c]
                if (upperActive) {
                    // The fourth term rides the wet leg of tier 1's pair and both legs of tier 3's (never in base).
                    val upperTerm = upperGain * hpOfFrame[c]
                    val dryUpper = if (shapingPair) upperTerm else 0.0
                    dry[o + c] = (headroom * (base + dryCoefficient * lpOfFrame[c] + dryUpper)).toFloat()
                    wet[o + c] = (headroom * (base + wetCoefficient * lpOfFrame[c] + upperTerm)).toFloat()
                } else {
                    dry[o + c] = (headroom * (base + dryCoefficient * lpOfFrame[c])).toFloat()
                    wet[o + c] = (headroom * (base + wetCoefficient * lpOfFrame[c])).toFloat()
                }
            }
            i += channelCount
            o += channelCount
        }
    }

    private fun processFull(buf: FloatArray, fromFrame: Int, toFrame: Int, shaping: Boolean) {
        var i = fromFrame * channelCount
        val end = toFrame * channelCount
        while (i < end) {
            val d = frameState(buf, i)
            val coefficient = if (shaping) shelfGain + shapingGain * d else shelfGain
            for (c in 0 until channelCount) {
                val base = buf[i + c].toDouble() + sigma * synthOfFrame[c]
                buf[i + c] = if (upperActive) {
                    (headroom * (base + coefficient * lpOfFrame[c] + upperGain * hpOfFrame[c])).toFloat()
                } else {
                    (headroom * (base + coefficient * lpOfFrame[c])).toFloat()
                }
            }
            i += channelCount
        }
    }

    /**
     * Advance every per-channel filter one frame from the frame at [at]: `LP1` into [lpOfFrame], `HP1` into [hpOfFrame] when the fourth term runs, the selected
     * corner's synthesis into [synthOfFrame]; then the follower on the channel mean, returning this frame's `d(t)`
     * (0 with tier 3 at k = 0, when the follower is not run). The caller masks `d` through the settle window.
     */
    private fun frameState(buf: FloatArray, at: Int): Double {
        val row = if (sigma > 0.0) activeRow else null
        val gated = gateRemaining > 0
        if (gated) gateRemaining--
        var sum = 0.0
        for (c in 0 until channelCount) {
            val x = buf[at + c].toDouble()
            val lp = b0 * x + b1 * x1[c] - a1 * y1[c]
            x1[c] = x
            y1[c] = lp
            lpOfFrame[c] = lp
            if (upperActive) {
                if (upperSeed) xh1[c] = x
                val hp = hb0 * x + hb1 * xh1[c] - ha1 * yh1[c]
                xh1[c] = x
                yh1[c] = hp
                hpOfFrame[c] = hp
            }
            synthOfFrame[c] = when {
                row == null -> 0.0
                gated -> row[c].processGated(x)
                else -> row[c].process(x)
            }
            sum += x
        }
        upperSeed = false
        return if (shapingGain > 0.0) follower.process(sum * inverseChannelCount) else 0.0
    }


    private fun liveTail(): Int {
        if (!isActive) return 0
        var tail = 0
        val lowWeight = (abs(shelfGain) + shapingGain * TemperedConstants.D_MAX_DB) * headroom
        if (lowWeight > 0.0) {
            for (c in 0 until channelCount) {
                val first = abs(b1 * x1[c] - a1 * y1[c])
                tail = max(tail, ZeroInputDecay.decayFrames(lowWeight * first, abs(a1), LSB))
            }
        }
        if (upperActive) {
            // The fourth term's own pole and weight: a track ending on highs with no low-band weight still owes its ring-out.
            val upperWeight = upperGain * headroom
            for (c in 0 until channelCount) {
                val first = abs(hb1 * xh1[c] - ha1 * yh1[c])
                // decayFrames reads a radius <= 0 as 0; a pole at 0 (a 12 kHz session) still owes the one frame b1*x1 - a1*y1.
                val owed = if (abs(ha1) > 0.0) ZeroInputDecay.decayFrames(upperWeight * first, abs(ha1), LSB) else if (upperWeight * first > LSB) 1 else 0
                tail = max(tail, owed)
            }
        }
        if (sigma > 0.0 && cornerIndex >= 0) {
            for (c in 0 until channelCount) tail = max(tail, synthesisTail(c))
        }
        return tail
    }

    /**
     * The synthesis path's ring-out for channel [c] from its live state, in closed form (the class KDoc): no frame is
     * walked on the pacing thread. With `gain = σ·H_t` and `ε = LSB / (2·gain)`:
     * - **The fronts.** `I` and `Q` of the future are the composite fronts' zero-input responses from the live state, each
     *   `≤ Σγ·r^s` at its `s`-th next frame ([ZeroInputDecay], exact per mode). The divider's output obeys `|out| ≤ A`,
     *   `A = √(I² + Q²) ≤ |I| + |Q| ≤ S(s) = Σ_modes(I and Q) γ·r^s`. `n` is the first frame from which both fronts' modal
     *   bounds stay under `quiet/√2` (`quiet = ε/‖h‖₁` at the corner's pinned supremum), so `A(s) < quiet` for every
     *   `s ≥ n`, and every divider output from `n` on moves the post-filter's output by under `‖h‖₁·quiet = ε`.
     * - **The post-filter.** At frame `t ≥ n` its output is its own zero-input ring from the live state (modal, `≤ Σg·ρ^t`),
     *   plus its response to the divider's outputs before `n`, `≤ Σ_{s<n} S(s)·|h(t − s)|` with `|h(k)| ≤ Σγ_h·ρ^(k−1)` from the
     *   impulse response's own modes (read once per corner), a finite geometric sum per pair of modes
     *   (`Σ_{s<n} r^s·ρ^(t−1−s)`), plus the response to the outputs from `n` (`< ε`). The tail is the first `t ≥ n` at
     *   which the first two sum to under `ε` and, both falling, stay under.
     * It never reads under the actual ring-out: every step above is an upper bound, the divider's gate (which only
     * zeroes outputs) is ignored, and the one case that returns less than `n` is a post-filter at rest through a gate
     * that outlasts `n` (the live unit then outputs exactly 0 until it lifts and the fronts are quiet by then). It reads
     * longer than the walk by what the modal sums (which cannot see cancellation between modes) add; a coincident pole
     * pair (never, for these designs) takes [synthesisTailWalk].
     */
    private fun synthesisTail(c: Int): Int {
        val unit = synthesisers[cornerIndex][c]
        val impAmp = postImpulseAmplitude[cornerIndex]
        val impRad = postImpulseRadius[cornerIndex]
        if (impAmp == null || impRad == null) return synthesisTailWalk(c)
        val gain = sigma * headroom
        val epsilon = LSB / (2.0 * gain)
        val threshold = epsilon / (TemperedConstants.POST_FILTER_L1_SUPREMUM[cornerIndex] * SQRT2)
        if (decay.modes(unit.frontI) < 0) return synthesisTailWalk(c)
        var fronts = 0
        for (k in 0 until decay.count) { frontAmplitude[fronts] = decay.amplitude[k]; frontRadius[fronts] = decay.radius[k]; fronts++ }
        val framesI = decay.framesUntilBelow(threshold)
        if (decay.modes(unit.frontQ) < 0) return synthesisTailWalk(c)
        for (k in 0 until decay.count) { frontAmplitude[fronts] = decay.amplitude[k]; frontRadius[fronts] = decay.radius[k]; fronts++ }
        val n = max(framesI, decay.framesUntilBelow(threshold))
        if (decay.modes(unit.post) < 0) return synthesisTailWalk(c)
        // A post-filter at rest, still gated past the fronts' quiet point, owes nothing.
        if (decay.sum == 0.0 && gateRemaining >= n) return 0
        val limit = WALK_LIMIT_S * sampleRateHz
        var hi = max(n, 1)
        while (hi < limit && ringBound(hi, n, fronts, impAmp, impRad) >= epsilon) hi = if (hi > limit / 2) limit else hi * 2
        if (hi >= limit && ringBound(hi, n, fronts, impAmp, impRad) >= epsilon) return synthesisTailWalk(c)
        var lo = n
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (ringBound(mid, n, fronts, impAmp, impRad) < epsilon) hi = mid else lo = mid + 1
        }
        return lo
    }

    /**
     * The bound [synthesisTail] drives under `ε`, at frame [t] ≥ [n]: the post-filter's own ring (the modes in [decay]),
     * `Σg·ρ^t`, plus `Σ_{i,j} α_i·γ_j·Σ_{s<n} r_i^s·ρ_j^(t−1−s)` over the [fronts] stored front modes `(α, r)` and the
     * post-filter's impulse-response modes `(γ, ρ)`.
     */
    private fun ringBound(t: Int, n: Int, fronts: Int, impAmp: DoubleArray, impRad: DoubleArray): Double {
        var live = 0.0
        for (k in 0 until decay.count) live += decay.amplitude[k] * Math.pow(decay.radius[k], t.toDouble())
        var driven = 0.0
        for (j in impAmp.indices) {
            val rho = impRad[j]
            val rhoT = Math.pow(rho, (t - 1).toDouble())
            var perPost = 0.0
            for (i in 0 until fronts) {
                val r = frontRadius[i]
                // Σ_{s<n} r^s·ρ^(t−1−s), exactly, with x = r/ρ and lx = ln x (expm1 keeps x ≈ 1 free of cancellation):
                // x < 1: ρ^(t−1)·(1 − x^n)/(1 − x); x > 1: r^n·ρ^(t−1−n)·(1 − x^−n)/(x − 1); x = 1: n·ρ^(t−1).
                val lx = Math.log(r / rho)
                val geometric = when {
                    lx == 0.0 -> n * rhoT
                    lx < 0.0 -> rhoT * (-Math.expm1(n * lx)) / (-Math.expm1(lx))
                    else -> Math.pow(r, n.toDouble()) * Math.pow(rho, (t - 1 - n).toDouble()) * (-Math.expm1(-n * lx)) / Math.expm1(lx)
                }
                perPost += frontAmplitude[i] * geometric
            }
            driven += impAmp[j] * perPost
        }
        return live + driven
    }

    /**
     * The walking read of the synthesis tail, the closed form's fallback for a pole pair that coincides: a shadow takes
     * the live state and walks zeros in blocks until the fronts' modal bound is under half an LSB through `‖h‖₁`, then
     * reads the post-filter modally (or walks it, bounded). Allocation-free, but it costs frames on the pacing thread.
     */
    private fun synthesisTailWalk(c: Int): Int {
        val shadow = shadows[cornerIndex][c]
        shadow.copyStateFrom(synthesisers[cornerIndex][c])
        val gain = sigma * headroom
        // Below this envelope, the fronts' whole future, halved however the divider's phase falls (|out| ≤ A), moves the
        // post-filter's output by under half an LSB (the ℓ1 argument with the supremum norm).
        val quiet = LSB / (2.0 * gain * TemperedConstants.POST_FILTER_L1_SUPREMUM[cornerIndex])
        val limit = WALK_LIMIT_S * sampleRateHz
        var walked = 0
        var lastAbove = 0
        var modal = true
        // The divider's gate, as the live unit will run it: zeros into the divider for the frames it still holds.
        var gateLeft = gateRemaining
        while (true) {
            if (decay.modes(shadow.frontI) < 0) {
                modal = false
                break
            }
            val inPhase = decay.sum
            if (decay.modes(shadow.frontQ) < 0) {
                modal = false
                break
            }
            val quadrature = decay.sum
            if (sqrt(inPhase * inPhase + quadrature * quadrature) < quiet) break
            if (walked >= limit) {
                // The source has not gone quiet within the walk limit (never, for these designs): the walk below governs.
                modal = false
                break
            }
            for (i in 0 until WALK_BLOCK) {
                val y = if (gateLeft > 0) { gateLeft--; shadow.processGated(0.0) } else shadow.process(0.0)
                walked++
                if (abs(gain * y) > LSB) lastAbove = walked
            }
        }
        if (modal && decay.modes(shadow.post) >= 0) {
            // The post-filter is read modally from here: `walked` frames already taken, plus the frames its own ring
            // needs to fall below half an LSB. `lastAbove` ≤ `walked` by construction, so it adds nothing here. A
            // post-filter still at rest (the fronts went quiet inside the gate) owes nothing beyond what was heard.
            return if (decay.sum > 0.0) walked + decay.framesUntilBelow(LSB / (2.0 * gain)) else lastAbove
        }
        // A coincident pole (never, for these designs): walk the whole ring-out until half a second stays below one LSB.
        var quietRun = 0
        val halfSecond = max(1, sampleRateHz / 2)
        while (quietRun < halfSecond && walked < limit) {
            val y = if (gateLeft > 0) { gateLeft--; shadow.processGated(0.0) } else shadow.process(0.0)
            walked++
            if (abs(gain * y) > LSB) {
                lastAbove = walked
                quietRun = 0
            } else quietRun++
        }
        return lastAbove
    }

    private companion object {
        /** One LSB of a 24-bit word, the finest container the packer fills short of S32. */
        const val LSB = 1.0 / (1 shl 23)

        const val SQRT2 = 1.4142135623730951

        /** A filter state under this magnitude is zeroed at the end of an all-zero chunk ([TemperedProcessor.process]). */
        const val SUBNORMAL_FLUSH = 1.0e-30

        /** The shadow walks this many frames between modal reads of the source band. */
        const val WALK_BLOCK = 1024

        /** The shadow never walks longer than this many seconds of frames (the designs ring for far less). */
        const val WALK_LIMIT_S = 12
    }
}
