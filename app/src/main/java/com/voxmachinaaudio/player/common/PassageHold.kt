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

package com.voxmachinaaudio.player.common

import android.util.Log
import kotlin.math.max
import kotlin.math.min

/** The states of a [PassageHold]. */
internal enum class PassageState {
    /** Nothing held; every chunk passes through. */
    IDLE,

    /** A's last frames are being held (fill, then FIFO). */
    HOLD,

    /** B's frames are mixed 1:1 with the held tail, oldest first. */
    MIX,

    /** The held tail is served unmixed, as A's own, before the source is read; a deferred placement waits behind it. */
    RELEASE,
}

/**
 * The held tail of one crossfade, shared by the two lanes that run it: a float ring with its FIFO, the mix, the release
 * and the stretch plan. One thread owns it (the pacing thread): **no lock, no read-modify-write atomic and no allocation
 * per chunk**. The ring is allocated at engagement (reused when large enough) or handed in; the scratch array once, with
 * the hold.
 *
 * `IDLE -> HOLD -> MIX -> IDLE`, with `RELEASE` reachable from HOLD (a late B, a failed validation).
 * - **HOLD.** The chain's frames are appended to the ring and the oldest beyond [holdTarget] are passed out: all enter
 *   until the target is held, then the ring is a FIFO. At A's end the ring holds exactly A's last frames.
 * - **MIX.** Armed by [armMix] once B commits: B's frames are mixed 1:1 with the oldest held frames through [PassageMix]
 *   (charter.C1(a)), continuing into C under a short B; at the end of the queue the remainder fades out alone. Under a
 *   stretch plan the mix pulls the held frames through [TempoStretch] instead: h held frames come out as span frames,
 *   mixed 1:1 with B's first span. Nothing is stretched before the arm, and B is never stretched.
 * - **RELEASE.** The held frames are served first, unmixed and unchained (the HWSS `serveTail` idiom); a placement body
 *   deferred by a failed validation runs at the top of the next [serveRelease] once the lead is served, when the write
 *   cursor is exact; B's frames read meanwhile wait behind the lead in the ring.
 *
 * The outgoing side of a mix can instead come from an outside source ([load]), read through [TempoSource] as the
 * stretcher reads.
 *
 * **The stretch plan.** With both tracks' beats a plan may be latched ([LatchedStretchPlan]): h held frames stretched to
 * a span so that the beats the two ends carry coincide in the mix. A plan no longer true at the arm ([planHolds]) is
 * dropped there ([dropStalePlan]) and the held frames take the unmatched crossfade.
 *
 * @param channels the channel count.
 * @param framesPerChunk the chunk size in frames (the most any one [process] call carries).
 * @param outputRateHz the output rate, the frame domain of every figure here.
 */
internal class PassageHold(
    private val channels: Int,
    private val framesPerChunk: Int,
    private val outputRateHz: Int,
) : TempoSource {
    companion object {
        private const val TAG = "PassageHold"

        // Held while a larger ring is being allocated: a refused allocation leaves this, never a short ring.
        private val NO_RING = FloatArray(0)

        /** The fade is forfeited below this length ("Shorten the fade", the 20 ms floor). */
        const val FLOOR_MS = 20L

        /**
         * Kept off the remaining bound of a stretch plan, so that a track ending slightly short of its declared length
         * still holds the planned h. At a normal engagement the bound does not bind.
         */
        const val PLAN_END_SLACK_MS = 250L

        /** The hold's memory cap: 32 MiB of float samples. */
        const val HOLD_CAP_BYTES = 32L * 1024L * 1024L

        /** The longest hold the memory cap admits, in frames. */
        fun capFrames(channels: Int, framesPerChunk: Int): Long = HOLD_CAP_BYTES / (4L * channels) - framesPerChunk

        /** The longest h a transition of [transitionFrames] can plan, within the cap. */
        fun longestPlanFrames(transitionFrames: Long, channels: Int, framesPerChunk: Int): Long =
            min((transitionFrames / (1.0 - PassageAdmission.TEMPO_LIMIT)).toLong() + 1L, capFrames(channels, framesPerChunk))

        /** The samples of a ring that holds [frames] and one chunk. */
        fun ringSize(frames: Int, channels: Int, framesPerChunk: Int): Int = (frames + framesPerChunk) * channels
    }

    /** The current state. */
    var state: PassageState = PassageState.IDLE
        private set

    /**
     * Frames held in the ring (in RELEASE: the lead plus any stashed B frames). In MIX the held frames not yet mixed;
     * a stretched mix leaves its figure here until it ends (h; an outside source's span), and a loaded source counts its span.
     */
    var heldFrames: Int = 0
        private set

    /** Lf: the hold length fixed at engagement, in frames. */
    var lfArmed: Int = 0
        private set

    /** The frames the FIFO keeps; [lfArmed] from engagement unless the owner raises it step by step. */
    var holdTarget: Int = 0

    // The ring: interleaved floats, circular; [head] is the oldest held frame.
    private var ring = NO_RING
    private var head = 0

    // One chunk, allocated with the hold (never per chunk).
    private val scratch = FloatArray(framesPerChunk * channels)

    // MIX
    private var mixSpan = 0

    /** Frames of the current mix already mixed. */
    var mixIndex = 0
        private set

    /**
     * The crossfade's heard law, latched at the arm (and held through [holdWireThroughFade]). A loaded source starts at
     * unity, and its first-chunk hook sets it.
     */
    var law: PassageLaw = PassageLaw.UNITY

    /** The latched stretch plan. */
    val plan = LatchedStretchPlan()
    private var stretcher: TempoStretch? = null

    /** The chain's delay in output frames, as last told. */
    var chainDelayFrames: Int = 0

    /**
     * True while a DSP stage is changing, and until first told otherwise, so that no plan latches an unread delay. No plan
     * engages or survives the arm meanwhile; the unmatched crossfade does not read it.
     */
    var chainBusy: Boolean = true

    // RELEASE
    private var leadFrames = 0
    private var deferredBody: (() -> Unit)? = null

    // An outside source of the outgoing side, and the hook run once before its first mixed chunk.
    private var outside: TempoSource? = null
    private var firstChunk: (() -> Unit)? = null

    /** True while the outgoing side of the mix is a loaded source. */
    val loadedOutside: Boolean get() = outside != null

    /** The mix span in frames; fixed at the arm or the load. */
    val mixSpanFrames: Int get() = mixSpan

    /** The held frames the current mix consumes: h under a plan, the span without one. Read after [armMix]. */
    val mixSourceFrames: Int get() = if (plan.active) plan.heldFrames else mixSpan

    /** MIX: the output frames still owed. */
    val mixOwed: Int get() = mixSpan - mixIndex

    /** The mix's length were it armed now: the plan's span, else the held frames. */
    val spanForArm: Int get() = if (plan.active) plan.spanFrames else heldFrames

    /** True while a deferred placement waits behind the lead. */
    val bodyWaiting: Boolean get() = deferredBody != null

    /** The shortest fade held: the 20 ms floor, and never less than one chunk. */
    val minFrames: Long get() = max(FLOOR_MS * outputRateHz / 1000L, framesPerChunk.toLong())

    /** The longest hold the memory cap admits, in frames. */
    val capFrames: Long get() = capFrames(channels, framesPerChunk)

    /** The longest hold the ring now allocated takes, in frames. */
    val ringCapacityFrames: Int get() = max(0, ring.size / channels - framesPerChunk)

    /** Whether the hold about to be mixed is still the one planned; true with no plan. */
    fun planHolds(): Boolean = plan.holds(heldFrames, chainDelayFrames, chainBusy)

    /**
     * At the arm (HOLD): a latched plan that no longer holds is cleared, so that [spanForArm], [armMix] and
     * [mixSourceFrames] all read as an unmatched crossfade over the held frames. [entryId] only names the pair in the log.
     */
    fun dropStalePlan(entryId: Long? = null) {
        if (planHolds()) return
        Log.i(TAG, "beat plan dropped at the arm: entry=$entryId held=$heldFrames h=${plan.heldFrames} " +
            "D=$chainDelayFrames plannedD=${plan.chainDelayFrames} busy=$chainBusy ringOut=${plan.ringOutHeld}")
        plan.clear()
    }

    /** The chain's end-of-stream ring-out is about to be fed: held, it would move A's beats against the plan. */
    fun noteRingOut() = plan.noteRingOut()

    /** The plan's h for [beats] within the bounds given, or 0. Allocates nothing. */
    fun plannedFrames(beats: PassageBeats, todayFrames: Long, maxHeldFrames: Long): Long = PassageStretchPlan.heldFrames(
        beats, outputRateHz, chainDelayFrames,
        todayFrames = todayFrames,
        maxHeldFrames = maxHeldFrames,
        minFrames = minFrames,
    )

    /**
     * Engage an unmatched hold of [frames]: allocate the ring if the one held is too small, and enter HOLD. False on an
     * OOM, with the state unchanged and the ring as it was.
     */
    fun engage(frames: Int): Boolean {
        val needed = ringSize(frames, channels, framesPerChunk)
        if (ring.size < needed) {
            // Up to HOLD_CAP_BYTES, on the calling thread.
            try {
                ring = FloatArray(needed)
            } catch (e: OutOfMemoryError) {
                return false
            }
        }
        plan.clear()
        begin(frames)
        return true
    }

    /**
     * Engage a matched hold of [held] frames, a figure [plannedFrames] returned for [beats] at [chainDelay]. The ring and
     * stretcher are already there ([allocatePlan] or [adopt]).
     */
    fun engagePlanned(held: Long, beats: PassageBeats, chainDelay: Int) {
        chainDelayFrames = chainDelay
        plan.latch(held, beats, outputRateHz, chainDelay)
        begin(held.toInt())
    }

    private fun begin(frames: Int) {
        if (heldFrames == 0) head = 0
        lfArmed = frames
        holdTarget = frames
        state = PassageState.HOLD
    }

    /**
     * Change the length held in HOLD without dropping a frame, latching a matched plan of [frames] held when [beats] is
     * given. A target above the length is the caller's to lower.
     */
    fun retarget(frames: Int, beats: PassageBeats? = null) {
        check(state == PassageState.HOLD) { "retarget outside HOLD: $state" }
        if (beats == null) plan.clear() else plan.latch(frames.toLong(), beats, outputRateHz, chainDelayFrames)
        lfArmed = frames
    }

    /** Latch a skip's plan over the held frames: [wait] of them play on alone, then [span] output frames of mix. */
    fun latchSkip(span: Long, beats: PassageBeats, positionFrames: Long, wait: Long) {
        check(state == PassageState.HOLD) { "latchSkip outside HOLD: $state" }
        plan.latchSkip(span, beats, outputRateHz, chainDelayFrames, positionFrames, wait)
    }

    /** Drop the newest held frames beyond the oldest [frames]; they are never passed on. */
    fun keepOldest(frames: Int) {
        check(state == PassageState.HOLD) { "keepOldest outside HOLD: $state" }
        if (heldFrames > frames) heldFrames = max(0, frames)
    }

    /** A ring for plans up to [longestFrames] and the stretcher. False on an OOM. */
    fun allocatePlan(longestFrames: Long): Boolean {
        return try {
            val needed = ringSize(longestFrames.toInt(), channels, framesPerChunk)
            if (ring.size < needed) {
                ring = NO_RING // nothing is held: the old array goes before the larger one is asked for
                ring = FloatArray(needed)
            }
            buildStretcher()
            true
        } catch (e: OutOfMemoryError) {
            false
        }
    }

    /** Take a ring and a stretcher allocated elsewhere, while nothing is held. A smaller ring than the one here is not taken. */
    fun adopt(newRing: FloatArray?, newStretcher: TempoStretch?) {
        check(state == PassageState.IDLE) { "adopt outside IDLE: $state" }
        if (newRing != null && newRing.size > ring.size) {
            ring = newRing
            head = 0
        }
        if (stretcher == null) stretcher = newStretcher
    }

    private fun buildStretcher() {
        if (stretcher == null) stretcher = TempoStretch(channels, outputRateHz)
    }

    /** The stretcher alone (a loaded source needs no ring). False on an OOM. */
    fun stretcherReady(): Boolean = try {
        buildStretcher()
        true
    } catch (e: OutOfMemoryError) {
        false
    }

    /** True when the stretcher exists. */
    val hasStretcher: Boolean get() = stretcher != null

    /** Start the latched plan's stretch over the outgoing side (the ring, or the loaded source). */
    fun beginStretch() {
        stretcher!!.begin(this, plan.heldFrames, plan.spanFrames, plan.beatFrame, plan.beatPeriodFrames)
    }

    // The stretcher's source: the held ring, or the loaded source.
    override fun read(fromFrame: Int, frames: Int, into: FloatArray) {
        outside?.let {
            it.read(fromFrame, frames, into)
            return
        }
        val ringFrames = ring.size / channels
        var start = head + fromFrame
        if (start >= ringFrames) start -= ringFrames
        val first = min(frames, ringFrames - start)
        System.arraycopy(ring, start * channels, into, 0, first * channels)
        if (frames > first) System.arraycopy(ring, 0, into, first * channels, (frames - first) * channels)
    }

    /**
     * One chunk of chain frames, in [buf] from frame 0. Returns the frames to pass on, which are then at
     * the start of [buf] (in place): [frames] when IDLE, 0 while the hold fills, the
     * oldest frames in HOLD's FIFO, the mixed frames in MIX, A's lead in RELEASE.
     */
    fun process(buf: FloatArray, frames: Int): Int = when (state) {
        PassageState.IDLE -> frames
        PassageState.HOLD -> fifo(buf, frames)
        PassageState.MIX -> mixIn(buf, frames)
        PassageState.RELEASE -> {
            // A placement deferred inside this very read: B's frames wait behind A's lead.
            push(buf, frames)
            serveRelease(buf, framesPerChunk)
        }
    }

    // HOLD: push, then pop the oldest max(0, held - target) into the same array, so a read larger than the target loses nothing.
    private fun fifo(buf: FloatArray, n: Int): Int {
        push(buf, n)
        val m = max(0, heldFrames - holdTarget)
        if (m > 0) pop(buf, m)
        return m
    }

    /**
     * Arm MIX (HOLD only): the held frames are mixed with B's first frames from the next chunk. Returns the mix's span
     * (0 when nothing was held, and the hold is IDLE): the held frames h themselves, or under a plan the frames h is
     * stretched to. [mixSourceFrames] is h. [entryId] only names the pair in the log.
     *
     * @param levelA the outgoing track's level (linear).
     * @param levelB the incoming track's level (linear). They latch the [law]: into a quieter track the wire is B's from
     *   the cut until [holdWireThroughFade] holds it at A's; into a louder or an equal one the wire is B's, and B's scale rises.
     */
    fun armMix(levelA: Float, levelB: Float, entryId: Long? = null): Int {
        check(state == PassageState.HOLD) { "armMix outside HOLD: $state" }
        dropStalePlan(entryId)
        val h = heldFrames
        if (h == 0) {
            mixSpan = 0
            plan.clear()
            state = PassageState.IDLE
            return 0
        }
        var span = h
        if (plan.active) {
            span = plan.spanFrames
            // [head] and [heldFrames] stay on the h held frames: the stretcher reads them through the whole mix.
            stretcher!!.begin(this, h, span, plan.beatFrame, plan.beatPeriodFrames)
        }
        mixSpan = span
        mixIndex = 0
        law = PassageLaw.of(levelA, levelB)
        state = PassageState.MIX
        return span
    }

    /**
     * Enter MIX directly (IDLE only) with the outgoing side read from [source], frame 0 being the mix's first: [span]
     * frames from unity. [atFirstChunk] runs once, before any frame is mixed.
     */
    fun load(span: Int, source: TempoSource, atFirstChunk: () -> Unit) {
        check(state == PassageState.IDLE) { "load outside IDLE: $state" }
        mixSpan = span
        mixIndex = 0
        heldFrames = span
        law = PassageLaw.UNITY
        outside = source
        firstChunk = atFirstChunk
        state = PassageState.MIX
    }

    /**
     * The wire is held at the louder level across the fade, so the law glides A down to B ([PassageLaw.held]). A natural
     * MIX only, right after [armMix] and before any frame is mixed.
     */
    fun holdWireThroughFade() {
        check(state == PassageState.MIX && outside == null) { "holdWireThroughFade outside a natural MIX: $state" }
        law = law.withWireHeld()
    }

    // MIX: the first k frames of buf are B's; mix them with the k oldest held frames (under a plan, the next k stretched
    // frames), in place; the rest pass through. A loaded source gives A's side into the scratch; under a matched plan
    // the stretcher reads it through [read] instead.
    private fun mixIn(buf: FloatArray, n: Int): Int {
        // The loaded source's hook runs once, before any frame of its mix is mixed; [drainTail] enters through here too.
        if (outside != null && mixIndex == 0) {
            val hook = firstChunk
            firstChunk = null
            hook?.invoke()
        }
        val k = min(n, mixOwed)
        if (k > 0) {
            val source = outside
            if (plan.active) {
                stretcher!!.render(scratch, k)
                PassageMix.mix(scratch, 0, buf, 0, buf, 0, k, channels, mixIndex, mixSpan, law)
            } else if (source != null) {
                source.read(mixIndex, k, scratch)
                PassageMix.mix(scratch, 0, buf, 0, buf, 0, k, channels, mixIndex, mixSpan, law)
            } else {
                val ringFrames = ring.size / channels
                val first = min(k, ringFrames - head)
                PassageMix.mix(ring, head, buf, 0, buf, 0, first, channels, mixIndex, mixSpan, law)
                if (k > first) PassageMix.mix(ring, 0, buf, first, buf, first, k - first, channels, mixIndex + first, mixSpan, law)
                head = (head + k) % ringFrames
            }
            if (!plan.active) heldFrames -= k
            mixIndex += k
        }
        if (mixOwed == 0) {
            heldFrames = 0
            state = PassageState.IDLE
            outside = null
            firstChunk = null
            plan.clear()
        }
        return n
    }

    /**
     * The source has ended inside the span (the end of the queue): fade the remainder out alone (B = 0), up to
     * [maxFrames] frames into [buf]. Returns the frames produced, 0 when nothing is owed.
     */
    fun drainTail(buf: FloatArray, maxFrames: Int): Int {
        if (state != PassageState.MIX) return 0
        // The stretcher renders into the one-chunk scratch.
        val k = min(mixOwed, if (plan.active) min(maxFrames, framesPerChunk) else maxFrames)
        java.util.Arrays.fill(buf, 0, k * channels, 0f)
        return mixIn(buf, k)
    }

    /**
     * Release: serve the held frames unmixed, as A's own (a late B, a failed validation). With a [body], the
     * placement waits until the lead is served ([serveRelease]); with nothing held it runs at once.
     */
    fun release(body: (() -> Unit)?) {
        check(state == PassageState.HOLD) { "release outside HOLD: $state" }
        state = PassageState.RELEASE
        leadFrames = heldFrames
        deferredBody = body
        plan.clear()
        if (leadFrames == 0) settleRelease()
    }

    /**
     * Serve up to [maxFrames] of the released tail into [buf], without reading the source. A's lead first; when
     * it is served, the deferred placement body runs once (the cursor is then exact), and any B frames stashed
     * behind the lead follow. Returns the frames served, 0 when none are owed (the hold is then IDLE or not in RELEASE).
     */
    fun serveRelease(buf: FloatArray, maxFrames: Int): Int {
        if (state != PassageState.RELEASE) return 0
        if (leadFrames == 0) {
            runDeferred()
            if (heldFrames == 0) {
                state = PassageState.IDLE
                return 0
            }
        }
        val k = min(if (leadFrames > 0) leadFrames else heldFrames, maxFrames)
        pop(buf, k)
        if (leadFrames > 0) leadFrames -= k
        if (heldFrames == 0 && deferredBody == null) state = PassageState.IDLE
        return k
    }

    private fun settleRelease() {
        runDeferred()
        if (heldFrames == 0) state = PassageState.IDLE
    }

    /** Run the deferred placement body now, once, if one is waiting (RELEASE only; null otherwise). */
    fun runDeferred() {
        val body = deferredBody ?: return
        deferredBody = null
        body()
    }

    /** Drop everything held, and a still-waiting deferred placement with it. The ring is kept. */
    fun dispose() {
        state = PassageState.IDLE
        heldFrames = 0
        head = 0
        leadFrames = 0
        mixSpan = 0
        mixIndex = 0
        deferredBody = null
        outside = null
        firstChunk = null
        plan.clear()
    }

    private fun push(src: FloatArray, frames: Int) {
        val ringFrames = ring.size / channels
        check(heldFrames + frames <= ringFrames) { "hold overflow: $heldFrames + $frames > $ringFrames" }
        var tail = head + heldFrames
        if (tail >= ringFrames) tail -= ringFrames
        val first = min(frames, ringFrames - tail)
        System.arraycopy(src, 0, ring, tail * channels, first * channels)
        if (frames > first) System.arraycopy(src, first * channels, ring, 0, (frames - first) * channels)
        heldFrames += frames
    }

    private fun pop(dst: FloatArray, frames: Int) {
        val ringFrames = ring.size / channels
        val first = min(frames, ringFrames - head)
        System.arraycopy(ring, head * channels, dst, 0, first * channels)
        if (frames > first) System.arraycopy(ring, 0, dst, first * channels, (frames - first) * channels)
        head = (head + frames) % ringFrames
        heldFrames -= frames
    }
}
