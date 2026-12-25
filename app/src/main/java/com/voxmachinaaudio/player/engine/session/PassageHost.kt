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

package com.voxmachinaaudio.player.engine.session

import android.util.Log
import com.voxmachinaaudio.player.audio.PcmUnpacker
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.diagnostics.CrossfadeStretch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

/** The states of the [PassageHost]. */
internal enum class PassageState {
    /** Nothing held; every chunk passes through. */
    IDLE,

    /** A's last frames are being held at the packer's input (fill, then FIFO). */
    HOLD,

    /** B's frames are mixed 1:1 with the held tail, oldest first. */
    MIX,

    /** The held tail is served unmixed, as A's own, before the source is read; a deferred placement waits behind it. */
    RELEASE,
}

/**
 * The Passage's host: the natural fade's hold at the packer's input, as a
 * state machine owned by the pacing thread alone (`tc.Th4`, `arch.DSP.1(b)`). **No lock, no read-modify-write
 * atomic and no allocation per chunk**: every member is read and written on the pacing thread, and the
 * bridge's placement runs on it too (inside the committing read). The ring is allocated at engagement
 * (reused when large enough); the scratch array once, with the host.
 *
 * `IDLE -> HOLD -> MIX -> IDLE`, with `RELEASE` reachable from HOLD (a late B, a failed validation).
 * - **HOLD.** From engagement, A's post-chain frames all enter the ring until [lfArmed] are held (nothing is
 *   packed), then the ring is a FIFO: each chunk's frames are appended and the same count of the oldest are
 *   packed. At A's end the ring holds exactly A's last frames.
 * - **MIX.** Armed by `placeBoundary` once B commits: B's frames are mixed 1:1 with the oldest held frames
 *   through [PassageMix] (charter.C1(a)), continuing into C under a short B; at the end of the queue the
 *   remainder fades out alone. Under a stretch plan the mix pulls the held frames through [TempoStretch] instead:
 *   h held frames come out as span frames, mixed 1:1 with B's first span. Nothing is stretched before the arm, and
 *   B is never stretched.
 * - **RELEASE.** The held frames are served first, unmixed and unchained (the HWSS `serveTail` idiom); a
 *   placement body deferred by a failed validation runs at the top of the next [serveRelease] once the lead is
 *   served, when the write cursor is exact; B's frames read meanwhile wait behind the lead in the ring.
 *
 * The host never touches the sink, the queue or the gain path. It moves float frames and, for the skip fade,
 * holds a byte segment of A's withdrawn wire bytes and hands out raw prefix bytes from it. The one thing it calls out to is the skip's level
 * callback ([loadSkip]), a closure the bridge builds; the host reads only the law it returns.
 *
 * **The skip fade is the host's second filler.** The same `MIX` state, with A's side read from a byte
 * segment the T14 cut withdrew from the transport ring (unpacked per chunk by [PcmUnpacker]) instead of the
 * float ring: [loadSkip] enters `MIX` directly, the segment's first frames may go out raw as an A-alone prefix
 * ([takePrefix], while B is starved), and [mixIn] reads A from the segment for the next [mixSpan] frames. The
 * segment is allocated once per session by a background task OFF the pacing thread ([allocateSkipSegment]) and
 * adopted here ([adoptSkipSegment]); never at the cut, never mid-play.
 *
 * **A matched skip** ([planSkip]) is planned at the cut: the segment's first frames go out raw as a counted wait, less
 * than one outgoing beat, before B is read ([skipWaitPending]), and the mix then pulls its A side from the frames after
 * them through the stretcher. A wait not served exactly, a changed or changing chain or a late B drops the plan, and
 * the unmatched skip goes on.
 *
 * **The stretch plan.** When the published config carries both tracks' beats, the engagement may latch a plan
 * ([LatchedStretchPlan]): h held frames stretched to a span so that the beats the two ends carry coincide in the mix.
 * The plan is decided a second before the longer of h and the unmatched length; a refusal there leaves the unmatched
 * test of the same call, or, when h is longer than the unmatched fade, of a later one (that call returns false). A plan
 * no longer true at the arm ([planHolds]) is dropped there ([dropStalePlan]) and the held frames take the unmatched
 * crossfade.
 *
 * @param channels the session's channel count.
 * @param framesPerChunk the session's chunk size in frames (the most any one [process] call carries).
 * @param outputRateHz the session's output rate, the frame domain of every figure here.
 */
internal class PassageHost(
    private val channels: Int,
    private val framesPerChunk: Int,
    private val outputRateHz: Int,
) : TempoSource {
    companion object {
        private const val TAG = "PassageHost"

        // Held while a larger ring is being allocated: a refused allocation leaves this, never a short ring.
        private val NO_RING = FloatArray(0)

        /**
         * G: the late-B release guard, 500 ms of ring depth. Engagement needs a ring of at least G + the prewarm
         * threshold; the Held-branch backstop releases the held tail unmixed when the ring falls to G.
         */
        const val RELEASE_GUARD_MS = 500L

        /** The fade is forfeited below this length ("Shorten the fade", the 20 ms floor). */
        const val FLOOR_MS = 20L

        /** The host engages once A's declared remaining source is at most Lf (or a longer stretch plan's h) + this margin. */
        const val ENGAGE_MARGIN_MS = 1_000L

        /**
         * Kept off the remaining bound of a stretch plan, so that a track ending slightly short of its declared length
         * still holds the planned h. At a normal engagement the bound does not bind.
         */
        const val PLAN_END_SLACK_MS = 250L

        /** The hold's memory cap: 32 MiB of float samples. */
        const val HOLD_CAP_BYTES = 32L * 1024L * 1024L

        /**
         * The skip fade's guard G: 200 ms of the outgoing ring kept ahead of the cut, under A's factor. PROVISIONAL:
         * a figure pending the G8 measurement (the worst first chunk after the cut). Also the fill gate of the
         * A-alone prefix for a late B: A's raw bytes are appended only while the ring holds at most this (a matched
         * skip's wait is appended whatever the ring holds).
         */
        const val SKIP_GUARD_MS = 200L

        /**
         * The skip fade's prefix budget M: 1 s of A's bytes beyond the mix, the most the A-alone prefix may cover
         * while B starts. PROVISIONAL: a figure pending the G8 measurement. The withdrawal asks
         * for the mix span + M.
         */
        const val SKIP_PREFIX_BUDGET_MS = 1_000L

        /** The skip segment's admission ceiling: 32 MiB of packed bytes; a format whose (S + M) does not fit takes S = 0. */
        const val SKIP_SEGMENT_CAP_BYTES = 32L * 1024L * 1024L

        /**
         * The arm's validation, pure (called by `QueueEventBridge`'s `placeBoundary` wrapper with live facts). It
         * re-checks only the NON-slider facts (arch.DSP.1(b): a held tail keeps its length): the session's own
         * classified policy is Wide, the payload is float, the transport is RESERVOIR; the committed entry is the
         * armed next entry; B declares at least twice the mix's span;
         * and B's probed source is inside [PassageAdmission] at the live output rate.
         */
        fun armValid(
            policyClassifiedUnder: com.voxmachinaaudio.player.common.FidelityPolicy?,
            floatPayloadDomain: Boolean,
            reservoirTransportLive: Boolean,
            outputRateHz: Int,
            committedEntryId: Long?,
            armedNextEntryId: Long?,
            declaredFramesB: Long,
            heldFrames: Int,
            sourceKindB: PassageSourceKind,
            sourceRateHzB: Int,
            spanFrames: Int = heldFrames,
        ): Boolean =
            policyClassifiedUnder == com.voxmachinaaudio.player.common.FidelityPolicy.WIDE &&
                floatPayloadDomain && reservoirTransportLive &&
                committedEntryId != null && committedEntryId == armedNextEntryId &&
                declaredFramesB >= 2L * spanFrames &&
                PassageAdmission.admits(sourceKindB, sourceRateHzB, outputRateHz)
    }

    /** The current state. Written on the pacing thread only; read by the bridge's placement on that same thread. */
    var state: PassageState = PassageState.IDLE
        private set

    /**
     * Frames held in the ring (in RELEASE: the lead plus any stashed B frames). In MIX the held frames not yet mixed;
     * a stretched mix leaves its figure here until it ends (h; a matched skip's span), and a loaded skip counts its segment's.
     */
    var heldFrames: Int = 0
        private set

    /** The queue entry id of the next track this hold was armed for at engagement; null while IDLE. */
    var armedNextEntryId: Long? = null
        private set

    /** Lf: the hold length fixed at engagement, in frames. */
    var lfArmed: Int = 0
        private set

    // The ring: interleaved floats, circular; [head] is the oldest held frame.
    private var ring = NO_RING
    private var head = 0

    // The next-entry id of a pair not to be engaged again: latched when the fade is forfeited (the floor, a release, an
    // empty arm) and when a mix completes (the published config still names that next entry until the audible boundary
    // republishes it). Cleared when a Passage arms, by [dispose], and by [wantsEngagement] once the config no longer
    // names that entry while IDLE, so it never outlives its pair: a repeat-all queue returning to the same entry, or L
    // toggled to 0 and back, engages afresh, while a stale config naming the same next entry still cannot re-engage.
    private var lastEngagedEntryId: Long? = null

    // FIFO scratch, one chunk, allocated with the host (never per chunk).
    private val scratch = FloatArray(framesPerChunk * channels)

    // MIX
    private var mixSpan = 0
    private var mixIndex = 0
    // The crossfade's heard law, latched at the arm (and held through [holdWireThroughFade]); the skip's load resets it to unity and its
    // level callback ([mixLevelCallback]) sets it at the mix's first chunk.
    var law: PassageLaw = PassageLaw.UNITY
        private set

    // The stretch: the latched plan, the stretcher (built at the first plan, kept for the session) and the next entry
    // whose plan could not be allocated.
    private val plan = LatchedStretchPlan()
    private var stretcher: TempoStretch? = null
    private var planRefusedEntryId: Long? = null

    /** The live DSP chain's delay in output frames, written by the assembler each chunk (pacing thread). */
    var chainDelayFrames: Int = 0

    /**
     * True while a DSP stage is changing, written with [chainDelayFrames], and until the first write, so that no plan
     * latches an unread delay. No plan engages or survives the arm meanwhile; the unmatched crossfade does not read it.
     */
    var chainBusy: Boolean = true

    /**
     * Frames the chain has produced since [chainDelayFrames] last changed or [chainBusy] was last true. A skip's cut
     * discards buffered frames; only those this count covers are known to carry the current delay. The chain's reset at a
     * cut or a seek keeps the delay, so neither resets the count. Pacing thread only.
     */
    var chainSteadyFrames: Long = 0L

    /** The chain's figures for one chunk of [frames] frames, from the assembler. */
    fun noteChain(delayFrames: Int, busy: Boolean, frames: Int) {
        chainSteadyFrames = if (busy || delayFrames != chainDelayFrames) 0L else chainSteadyFrames + frames
        chainDelayFrames = delayFrames
        chainBusy = busy
    }

    /** The held frames the current mix consumes: h under a plan, the span without one. Read after [armMix]. */
    val mixSourceFrames: Int get() = if (plan.active) plan.heldFrames else mixSpan

    /** MIX: the output frames still owed. */
    private val mixOwed: Int get() = mixSpan - mixIndex

    /** The latched plan's figures for the diagnostics, null with none. Allocates: read once, at the placement. */
    val plannedStretch: CrossfadeStretch? get() = if (plan.active) CrossfadeStretch(plan.stretch, plan.heldFrames) else null

    /** The mix's length were it armed now: the plan's span, else the held frames. */
    val spanForArm: Int get() = if (plan.active) plan.spanFrames else heldFrames

    /** Whether the hold about to be mixed is still the one planned; true with no plan. */
    fun planHolds(): Boolean = plan.holds(heldFrames, chainDelayFrames, chainBusy)

    /**
     * At the arm (HOLD): a latched plan that no longer holds is cleared, so that [spanForArm], [armMix], [mixSourceFrames]
     * and [plannedStretch] all read as an unmatched crossfade over the held frames.
     */
    fun dropStalePlan() {
        if (planHolds()) return
        Log.i(TAG, "beat plan dropped at the arm: entry=$armedNextEntryId held=$heldFrames h=${plan.heldFrames} " +
            "D=$chainDelayFrames plannedD=${plan.chainDelayFrames} busy=$chainBusy ringOut=${plan.ringOutHeld}")
        plan.clear()
    }

    /** The assembler is about to feed the chain's end-of-stream ring-out: held, it would move A's beats against the plan. */
    fun noteRingOut() = plan.noteRingOut()

    // RELEASE
    private var leadFrames = 0
    private var deferredBody: (() -> Unit)? = null

    // SKIP: the withdrawn segment of A's packed bytes, a direct buffer the native withdrawal fills. It is
    // allocated once ([ensureSkipSegment]) and reused; the rest is per skip, reset by [dispose].
    private var skipSegment: ByteBuffer? = null
    private var skipSpec: StreamSpec? = null
    private var skipBytesPerFrame = 0
    private var skipPrefixBuf = ByteArray(0)
    // Frames consumed from the segment: the raw prefix, then the mix. Under a matched skip's plan it stops at the wait
    // (the stretcher reads the segment through [read]).
    private var segPos = 0
    private var prefixBudget = 0 // frames the raw prefix may cover (whole chunks), fixed at the load
    private var skipLoaded = false // pacing thread only; the session publishes the cross-thread view
    // The skip's level callback held by [loadSkip]: taken and nulled by [mixIn] at the mix's first chunk, dropped by [dispose].
    private var mixLevelCallback: ((spanFrames: Int) -> PassageLaw)? = null
    // A matched skip's publication, held by [planSkip] until the mix starts with the plan.
    private var skipMatched: ((CrossfadeStretch) -> Unit)? = null

    /** The mix span in frames (the natural fade's span, the skip's Sf); fixed at the arm or the load. */
    val mixSpanFrames: Int get() = mixSpan

    /** The segment's capacity in bytes (what the withdrawal may copy out), 0 when there is none. */
    val skipSegmentCapacityBytes: Int get() = skipSegment?.capacity() ?: 0

    /** The segment's direct buffer, filled by the native withdrawal; null when the skip fade is not admitted here. */
    val skipSegmentBuffer: ByteBuffer? get() = skipSegment

    /** True when a skip fade may be taken now: the host is IDLE (no hold, no mix) and the segment exists. The tap reads it. */
    val skipReady: Boolean get() = state == PassageState.IDLE && skipSegment != null

    /** True from [loadSkip] until the skip's mix completes or the host is disposed: the gain route's "a skip-loaded host is active". */
    val skipActive: Boolean get() = skipLoaded

    /** True while the raw A-alone prefix may take another chunk: loaded, B not yet mixed, and the budget not spent. */
    val skipPrefixPending: Boolean get() = skipLoaded && mixIndex == 0 && segPos + framesPerChunk <= prefixBudget

    /** True while a matched skip's wait has chunks left: they go out whatever the ring holds. */
    val skipWaitPending: Boolean get() = skipLoaded && plan.active && mixIndex == 0 && segPos < plan.waitFrames

    /** True while a release is owed: held frames to serve, or a deferred placement not yet run. Gates Phase 1's exit. */
    val owesRelease: Boolean get() = state == PassageState.RELEASE && (heldFrames > 0 || deferredBody != null)

    /** The frames the pacing snapshot subtracts from the target: Lf from engagement until the placement, else 0. */
    fun snapshotTargetTerm(): Long = if (state == PassageState.HOLD) lfArmed.toLong() else 0L

    /** True while the host holds A's tail with no placement yet (the only state a late-B release or a validation can act on). */
    val holding: Boolean get() = state == PassageState.HOLD && heldFrames > 0

    /**
     * Whether the engagement test should read the ring's depth now: IDLE, an eligible config naming a next entry not
     * already tried, and A's declared remaining source within max(Lf, a stretch plan's h) + 1 s. Arithmetic only (no JNI): the session calls
     * this every chunk once a host exists, ineligible configs included (the latch fold below relies on that), and [engage] only when it answers true.
     *
     * @param remainingDeclaredFrames `currentTargetFrames - framesEmitted`, clamped at 0 by the caller (never negative), read by the session before the chunk's read.
     */
    fun wantsEngagement(config: PassageConfig, remainingDeclaredFrames: Long): Boolean {
        // The latch lives only while the config still names its pair: an intervening ineligible config, L = 0 or a
        // different next entry clears it (level-triggered, as the coordinator's stay-latch reset is).
        if (state == PassageState.IDLE && config.nextEntryId != lastEngagedEntryId) lastEngagedEntryId = null
        if (state == PassageState.IDLE && config.nextEntryId != planRefusedEntryId) planRefusedEntryId = null
        if (state != PassageState.IDLE || !config.naturalEligible) return false
        val id = config.nextEntryId ?: return false
        if (id == lastEngagedEntryId) return false
        val fade = fadeFramesBound(config)
        if (fade < minFrames()) return false
        val margin = ENGAGE_MARGIN_MS * outputRateHz / 1000L
        // A plan longer than the unmatched hold opens the window earlier; a shorter one is decided at today's.
        return remainingDeclaredFrames <= max(fade, plannedHeld(config, fade, Long.MAX_VALUE)) + margin
    }

    /** The plan's h for [config] with [remainingDeclaredFrames] of the outgoing track left, or 0. Allocates nothing. */
    private fun plannedHeld(config: PassageConfig, fade: Long, remainingDeclaredFrames: Long): Long {
        val beats = config.beats ?: return 0L
        if (chainBusy || config.nextEntryId == planRefusedEntryId) return 0L
        val dA = config.outgoingDurationFrames ?: return 0L
        val dB = config.nextDurationFrames ?: return 0L
        val capFrames = holdCapFrames()
        return PassageStretchPlan.heldFrames(
            beats, outputRateHz, chainDelayFrames,
            todayFrames = min(min(fade, capFrames), remainingDeclaredFrames),
            maxHeldFrames = min(min(min(dA, dB) / 2, capFrames), remainingDeclaredFrames - PLAN_END_SLACK_MS * outputRateHz / 1000L),
            minFrames = minFrames(),
        )
    }

    private fun holdCapFrames(): Long = HOLD_CAP_BYTES / (4L * channels) - framesPerChunk

    /**
     * Engage: fix Lf = min(L*R, dA/2, dB/2, the hold's capacity, A's declared remaining), "Shorten the fade".
     *
     * Two refusals. A ring shallower than G + threshold is TRANSIENT (a seek, a slow decode): false, not latched, and
     * [wantsEngagement] answers again next chunk. That test is what stops the fade at G + threshold before the end
     * (2.5 s local, 8.5 s network): HOLD's FIFO fills at decode speed from a ring of at least G + threshold, and the
     * Held-branch backstop releases the tail unmixed at G if the decode is too slow. The remaining cap keeps
     * [snapshotTargetTerm] non-negative. Lf below the 20 ms floor once past the transient test is STRUCTURAL: the fade
     * is forfeited, the host stays IDLE and this next entry is not tried again while the config still names it.
     *
     * With beats in [config] the stretch plan is tried first: it needs a ring of G + threshold + h, its h must fit the
     * same bounds (the remaining one less [PLAN_END_SLACK_MS]), and its ring and stretcher must allocate. Refused, the
     * unmatched test below runs in this same call; before the unmatched fade's own time (a plan longer than Lf opens the
     * window early) the call returns false and a later one runs it. A failed plan allocation latches the plan alone.
     *
     * @param sourceDepthBytes the sink's live source depth, read by the session for this call: each chunk
     *   while the refusal is transient (inside the window only), once otherwise.
     * @param bytesPerFrame the wire's bytes per frame.
     * @param remainingDeclaredFrames `currentTargetFrames - framesEmitted` clamped at 0 by the caller (never negative), the value passed to [wantsEngagement].
     * @return true when the host is now in HOLD.
     */
    fun engage(config: PassageConfig, sourceDepthBytes: Int, bytesPerFrame: Int, remainingDeclaredFrames: Long): Boolean {
        val fade = fadeFramesBound(config)
        if (fade < 0L) return false
        val capFrames = holdCapFrames()
        val guardFrames = RELEASE_GUARD_MS * outputRateHz / 1000L
        val thresholdFrames = config.prewarmThresholdMs * outputRateHz / 1000L
        val depthFrames = sourceDepthBytes.toLong() / max(1, bytesPerFrame)
        // Transient: a ring too shallow to hold G + threshold at all is not a verdict on the pair; retry next chunk.
        if (depthFrames < guardFrames + thresholdFrames) return false
        val held = plannedHeld(config, fade, remainingDeclaredFrames)
        if (held > 0L && depthFrames >= guardFrames + thresholdFrames + held && allocatePlan(config)) {
            plan.latch(held, config.beats!!, outputRateHz, chainDelayFrames)
            hold(config, held.toInt())
            Log.i(TAG, "beat plan latched: entry=${config.nextEntryId} h=${plan.heldFrames} span=${plan.spanFrames} " +
                "s=${plan.stretch} D=${plan.chainDelayFrames} remaining=$remainingDeclaredFrames depth=$depthFrames")
            return true
        }
        // With beats the window may have opened for a longer plan: the unmatched hold still starts at its own time.
        if (config.beats != null && remainingDeclaredFrames > fade + ENGAGE_MARGIN_MS * outputRateHz / 1000L) return false
        val lf = min(min(fade, capFrames), remainingDeclaredFrames)
        // Below the floor the fade is forfeited; below one chunk it is too (fifo's n <= Lf precondition, structural).
        if (lf < minFrames()) {
            config.beats?.let { logRefusal(config.nextEntryId, it, held, depthFrames) }
            lastEngagedEntryId = config.nextEntryId
            return false
        }
        val needed = (lf.toInt() + framesPerChunk) * channels
        if (ring.size < needed) {
            // Allocated on the pacing thread (up to HOLD_CAP_BYTES), as a plan's ring and stretcher are. An OOM declines
            // the engagement for this pair, as the floor does: the host stays IDLE, the ring keeps its size (empty, if a
            // plan's refused allocation dropped it), and the drain swap is today's.
            try {
                ring = FloatArray(needed)
            } catch (e: OutOfMemoryError) {
                lastEngagedEntryId = config.nextEntryId
                return false
            }
        }
        config.beats?.let { logRefusal(config.nextEntryId, it, held, depthFrames) }
        plan.clear()
        hold(config, lf.toInt())
        return true
    }

    // Called only where a refusal is final: the unmatched hold is taken, or the fade is forfeited.
    private fun logRefusal(entryId: Long?, beats: PassageBeats, held: Long, depthFrames: Long) {
        val reason = when {
            chainBusy -> "a DSP stage is changing"
            entryId == planRefusedEntryId -> "allocation failed"
            !PassageAdmission.admitsStretch(beats.outgoing.periodSec, beats.incoming.periodSec, outputRateHz) ->
                "tempo or output rate outside the limit"
            held > 0L -> "ring too shallow for h=$held (depth=$depthFrames)"
            else -> "no held length fits"
        }
        Log.i(TAG, "beat plan refused: entry=$entryId $reason")
    }

    private fun hold(config: PassageConfig, frames: Int) {
        head = 0
        heldFrames = 0
        lfArmed = frames
        armedNextEntryId = config.nextEntryId
        state = PassageState.HOLD
    }

    // The longest h this slider length can plan, within the hold's capacity: a ring of this size does not grow with each
    // pair's h.
    private fun longestPlanFrames(config: PassageConfig): Long {
        val longest = (config.transitionSeconds.toLong() * config.outputRateHz / (1.0 - PassageAdmission.TEMPO_LIMIT)).toLong() + 1L
        return min(longest, holdCapFrames())
    }

    // The ring and, once a session, the stretcher. An OOM refuses the plan alone for this next entry.
    private fun allocatePlan(config: PassageConfig): Boolean {
        return try {
            val needed = (longestPlanFrames(config).toInt() + framesPerChunk) * channels
            if (ring.size < needed) {
                ring = NO_RING // nothing is held: the old array goes before the larger one is asked for
                ring = FloatArray(needed)
            }
            buildStretcher()
            true
        } catch (e: OutOfMemoryError) {
            planRefusedEntryId = config.nextEntryId
            false
        }
    }

    private fun buildStretcher() {
        if (stretcher == null) stretcher = TempoStretch(channels, outputRateHz)
    }

    // A skip needs the stretcher alone: its source is the segment, not the ring.
    private fun stretcherReady(): Boolean = try {
        buildStretcher()
        true
    } catch (e: OutOfMemoryError) {
        false
    }

    // The stretcher's source: the held ring, or a skip's withdrawn segment from the end of its wait.
    override fun read(fromFrame: Int, frames: Int, into: FloatArray) {
        if (skipLoaded) {
            val at = (plan.waitFrames + fromFrame) * skipBytesPerFrame
            PcmUnpacker.unpackInto(skipSegment!!, at, frames, skipSpec!!, into)
            return
        }
        val ringFrames = ring.size / channels
        var start = head + fromFrame
        if (start >= ringFrames) start -= ringFrames
        val first = min(frames, ringFrames - start)
        System.arraycopy(ring, start * channels, into, 0, first * channels)
        if (frames > first) System.arraycopy(ring, 0, into, first * channels, (frames - first) * channels)
    }

    /** min(L*R, dA/2, dB/2) in frames, or -1 when a duration is unknown (a primitive: no boxing per chunk). */
    private fun fadeFramesBound(config: PassageConfig): Long {
        val dA = config.outgoingDurationFrames ?: return -1L
        val dB = config.nextDurationFrames ?: return -1L
        return min(config.transitionSeconds.toLong() * config.outputRateHz, min(dA / 2, dB / 2))
    }

    /** The shortest fade held: the 20 ms floor, and never less than one chunk. */
    private fun minFrames(): Long = max(FLOOR_MS * outputRateHz / 1000L, framesPerChunk.toLong())

    /**
     * One chunk of post-chain frames, in [buf] from frame 0. Returns the frames to pack, which are then at
     * the start of [buf] (in place): [frames] when IDLE, 0 while the hold fills (the caller returns `Held`), the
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

    // HOLD: pack the oldest max(0, held + n - Lf), keep the newest Lf. Pop before push, so the ring never exceeds Lf.
    private fun fifo(buf: FloatArray, n: Int): Int {
        val m = max(0, heldFrames + n - lfArmed)
        if (m > 0) pop(scratch, m)
        push(buf, n)
        if (m > 0) System.arraycopy(scratch, 0, buf, 0, m * channels)
        return m
    }

    /**
     * Arm MIX at the placement (HOLD only): the held frames are mixed with B's first frames from the next chunk.
     * Returns the mix's span (0 when nothing was held, and the host is IDLE): the held frames h themselves, or under a
     * plan the frames h is stretched to. [mixSourceFrames] is h.
     *
     * @param levelA the outgoing track's level (linear), read before the boundary's normalization is staged.
     * @param levelB the incoming track's level (linear), read after. They latch the [law]: into a quieter track the wire is B's from
     *   the cut until [holdWireThroughFade] holds it at A's; into a louder or an equal one the wire is B's, and B's scale rises.
     */
    fun armMix(levelA: Float, levelB: Float): Int {
        check(state == PassageState.HOLD) { "armMix outside HOLD: $state" }
        dropStalePlan()
        val h = heldFrames
        if (h == 0) {
            mixSpan = 0
            plan.clear()
            state = PassageState.IDLE
            lastEngagedEntryId = armedNextEntryId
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
        lastEngagedEntryId = null
        law = PassageLaw.of(levelA, levelB)
        state = PassageState.MIX
        return span
    }

    /**
     * The sink moved the wire factor's change to the crossfade's end (the native threshold move returned the span): the wire is
     * held at the louder level, so the law glides A down to B across the fade ([PassageLaw.held]). MIX only, right after
     * [armMix] and before any frame is mixed; the placement runs it on the pacing thread, with no chunk between.
     */
    fun holdWireThroughFade() {
        check(state == PassageState.MIX && !skipLoaded) { "holdWireThroughFade outside a natural MIX: $state" }
        law = law.withWireHeld()
    }

    // MIX: the first k frames of buf are B's; mix them with the k oldest held frames (under a plan, the next k stretched
    // frames), in place; the rest pass through.
    // A skip-loaded host reads A's side from the withdrawn segment, unpacked into the FIFO scratch; under a matched skip's
    // plan the stretcher reads it through [read] instead.
    private fun mixIn(buf: FloatArray, n: Int): Int {
        // The skip's level callback runs once, at the mix's first chunk and before any frame of it is mixed (the take-and-null of [runDeferred]);
        // a prefix chunk never reaches here, and [drainTail] enters through this function. It returns the heard law, from floats alone.
        if (skipLoaded && mixIndex == 0) {
            val cb = mixLevelCallback
            mixLevelCallback = null
            if (cb != null) law = cb(mixSpan)
            if (plan.active) startSkipStretch()
        }
        val k = min(n, mixOwed)
        if (k > 0) {
            if (plan.active) {
                stretcher!!.render(scratch, k)
                PassageMix.mix(scratch, 0, buf, 0, buf, 0, k, channels, mixIndex, mixSpan, law)
            } else if (skipLoaded) {
                PcmUnpacker.unpackInto(skipSegment!!, segPos * skipBytesPerFrame, k, skipSpec!!, scratch)
                segPos += k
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
            lastEngagedEntryId = armedNextEntryId
            skipLoaded = false
            plan.clear()
        }
        return n
    }


    /**
     * Plan the beat match of the skip just loaded (MIX, nothing served yet): the withdrawn frames play on alone until
     * the beats coincide, and the mix then pulls them through the stretcher. A refusal leaves the unmatched skip.
     * [chainDelayFrames] and [chainBusy] are read here as the last chunk before the cut wrote them, and the delay must
     * have held over all the frames the cut discarded ([chainSteadyFrames]).
     *
     * @param cutFrames the cut in the session's frame count.
     * @param discardedFrames the buffered frames the cut discarded.
     * @param positionFrames the cut in frames from the outgoing track's start.
     * @param positionExact false when a seek has put the position in doubt and the source does not seek exactly.
     * @param mixEndFrames where the last mix marked before this skip ends, in the session's frame count; -1 with none.
     *   A cut before it still hears the earlier mix.
     */
    fun planSkip(
        match: SkipMatch,
        cutFrames: Long,
        discardedFrames: Long,
        positionFrames: Long,
        positionExact: Boolean,
        withdrawnBytes: Int,
        mixEndFrames: Long,
    ) {
        check(skipLoaded && mixIndex == 0 && segPos == 0) { "planSkip outside a fresh skip load: $state" }
        val withdrawn = (withdrawnBytes / skipBytesPerFrame).toLong()
        val delay = chainDelayFrames
        val timeSec = (positionFrames - delay).toDouble() / outputRateHz
        val beats = PassageBeats(PassageStretchPlan.beatAt(match.outgoing, timeSec), match.incoming)
        var wait = -1L
        val reason = when {
            cutFrames < mixEndFrames -> "an earlier mix is still sounding at the cut"
            !positionExact -> "the position after a seek is not exact"
            chainBusy -> "a DSP stage is changing"
            chainSteadyFrames < discardedFrames -> "the chain's delay changed within the buffered audio"
            !PassageAdmission.admitsStretch(beats.outgoing.periodSec, beats.incoming.periodSec, outputRateHz) ->
                "no beat at the cut, or tempo or output rate outside the limit"
            else -> {
                wait = PassageStretchPlan.skipWait(beats, outputRateHz, delay, positionFrames, mixSpan.toLong(), withdrawn, framesPerChunk)
                when {
                    wait < 0L -> "the wait and the mix do not fit the withdrawn frames"
                    !stretcherReady() -> "allocation failed"
                    else -> null
                }
            }
        }
        if (reason != null) {
            Log.i(TAG, "skip beat plan refused: P=$positionFrames cut=$cutFrames withdrawn=$withdrawn $reason")
            return
        }
        plan.latchSkip(mixSpan.toLong(), beats, outputRateHz, delay, positionFrames, wait)
        skipMatched = match.onMatched
        Log.i(TAG, "skip beat plan latched: P=$positionFrames cut=$cutFrames w=$wait h=${plan.heldFrames} " +
            "span=${plan.spanFrames} s=${plan.stretch} D=$delay withdrawn=$withdrawn")
    }

    // The one check, at the mix's first chunk: exactly the wait went out alone and the chain is as planned.
    private fun startSkipStretch() {
        if (segPos != plan.waitFrames || chainDelayFrames != plan.chainDelayFrames || chainBusy) {
            // More than the wait served: the incoming track was late, and the prefix went on past the wait.
            val late = if (segPos > plan.waitFrames) " (served past w: the incoming track was late)" else ""
            dropSkipPlan("served=$segPos w=${plan.waitFrames}$late D=$chainDelayFrames plannedD=${plan.chainDelayFrames} busy=$chainBusy")
            return
        }
        stretcher!!.begin(this, plan.heldFrames, plan.spanFrames, plan.beatFrame, plan.beatPeriodFrames)
        skipMatched?.invoke(CrossfadeStretch(plan.stretch, plan.heldFrames))
        skipMatched = null
    }

    // The unmatched skip goes on from here: its mix reads the segment from the frames served.
    private fun dropSkipPlan(why: String) {
        Log.i(TAG, "skip beat plan dropped: $why")
        plan.clear()
        skipMatched = null
    }

    /**
     * Adopt the skip segment the session's one-shot background task allocated ([allocateSkipSegment]); pacing thread,
     * IDLE only, once. Nothing is allocated here. A segment built for another spec (the cache is keyed on the WHOLE
     * [StreamSpec]) is refused; until one is adopted [skipReady] is false and the skip takes S = 0.
     */
    fun adoptSkipSegment(segment: SkipSegment, spec: StreamSpec) {
        if (state != PassageState.IDLE || skipSegment != null || segment.spec != spec) return
        skipPrefixBuf = segment.prefixBuf
        skipSpec = segment.spec
        skipBytesPerFrame = segment.bytesPerFrame
        skipSegment = segment.buffer
    }

    /** The fade floor in frames: the 20 ms floor and never less than one chunk. The tap's Sf and the withdrawal share it. */
    val skipFloorFrames: Long get() = minFrames()

    /**
     * Load the skip fade after the withdrawal ([withdrawnBytes] now lie in [skipSegmentBuffer] from byte 0) and enter
     * MIX directly: the span is min([sfFrames], the withdrawn frames); the raw prefix may cover the whole chunks of the
     * rest. Returns the span, or 0 when it falls below the fade floor (nothing is loaded, the segment is discarded). The native
     * withdrawal enforces the same floor ([skipFloorFrames]) under its locks, so a positive withdrawal always loads; a caller that
     * still sees 0 must open the gain route itself and settle the hold's queue entry and native entry, never leaving a hold stranded.
     *
     * The law starts at unity: with no [onMix] (the flush fallback, a sink that carries no normalization) A is attenuated by nothing
     * (cA = cB = 1) and the mixed bytes play under the target's factor, staged at the cut. A loaded skip with [onMix], the bridge's level
     * callback, holds it: [mixIn] takes and nulls it at the mix's first chunk, before mixing, and calls it with the span; its return
     * becomes [law], the heard law with A's and B's per-frame scales (levels are floats; the host never sees the sink). Nothing is
     * held for a load that returns 0 or when [onMix] is null.
     */
    fun loadSkip(withdrawnBytes: Int, sfFrames: Long, onMix: ((spanFrames: Int) -> PassageLaw)? = null): Int {
        if (state != PassageState.IDLE || skipSegment == null || skipBytesPerFrame <= 0) return 0
        val withdrawn = withdrawnBytes / skipBytesPerFrame
        val span = min(sfFrames, withdrawn.toLong()).toInt()
        if (span.toLong() < minFrames()) return 0
        segPos = 0
        prefixBudget = (withdrawn - span) / framesPerChunk * framesPerChunk
        mixSpan = span
        mixIndex = 0
        heldFrames = span
        law = PassageLaw.UNITY
        mixLevelCallback = onMix
        skipLoaded = true
        state = PassageState.MIX
        return span
    }

    /**
     * The next A-alone prefix chunk: exactly one chunk of the segment's next PACKED bytes, raw (no unpack, no chain, no
     * second dither), in a host-owned buffer valid until the next call; null when no prefix is pending. The caller appends it
     * to the ring, advances the frame count and the target by [framesPerChunk], and credits nothing.
     */
    fun takePrefix(): ByteArray? {
        val seg = skipSegment
        if (seg == null || !skipPrefixPending) return null
        val bytes = framesPerChunk * skipBytesPerFrame
        seg.position(segPos * skipBytesPerFrame)
        seg.get(skipPrefixBuf, 0, bytes)
        segPos += framesPerChunk
        return skipPrefixBuf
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
        lastEngagedEntryId = armedNextEntryId
        leadFrames = heldFrames
        deferredBody = body
        plan.clear()
        if (leadFrames == 0) settleRelease()
    }

    /**
     * Serve up to [maxFrames] of the released tail into [buf], without reading the source. A's lead first; when
     * it is served, the deferred placement body runs once (the cursor is then exact), and any B frames stashed
     * behind the lead follow. Returns the frames served, 0 when none are owed (the host is then IDLE or not in RELEASE).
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

    /**
     * Run the deferred placement body now, once, if one is waiting (RELEASE only; null otherwise). Besides
     * [serveRelease] and [settleRelease], the seek gates call it just before [dispose], so a body the seek would
     * drop is run, not lost: the bridge's ledger count (raised at the commit) is then pushed, exactly as a body run
     * normally leaves it, except for the offset: the session flags the seek gate's run
     * ([PacedStreamingSession.deferredRunsAtSeek]) and the body then records the unchanged current track offset as the
     * transition's, not the pre-seek cursor (the seek's target is that offset plus p). The host itself passes the body
     * nothing and changes nothing by it. The body's own epoch check still voids it when a cancel got there first.
     */
    fun runDeferred() {
        val body = deferredBody ?: return
        deferredBody = null
        body()
    }

    /**
     * True when the ring's depth has fallen to a guard: the natural fade's G ([RELEASE_GUARD_MS]) says B is late and the
     * held tail is released (no swap pending). The skip passes its own guard ([SKIP_GUARD_MS]) and reads the ring's fill:
     * at or below it the A-alone prefix may take another chunk.
     */
    fun releaseDue(sourceDepthBytes: Int, bytesPerFrame: Int, guardMs: Long = RELEASE_GUARD_MS): Boolean =
        sourceDepthBytes.toLong() <= guardMs * outputRateHz / 1000L * bytesPerFrame

    /**
     * Drop everything held, and a still-waiting deferred placement with it (a T14, a stop: the event discards the
     * content the frames belong to, and the body's own epoch check would void it anyway). The seek gates do NOT reach
     * this with a body waiting: they run it first ([runDeferred], via the session's `disposePassageAtSeek`). The ring is kept.
     */
    fun dispose() {
        state = PassageState.IDLE
        heldFrames = 0
        head = 0
        leadFrames = 0
        mixSpan = 0
        mixIndex = 0
        deferredBody = null
        armedNextEntryId = null
        lastEngagedEntryId = null
        planRefusedEntryId = null
        plan.clear()
        skipLoaded = false
        mixLevelCallback = null
        skipMatched = null
        segPos = 0
        prefixBudget = 0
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

/**
 * The skip fade's segment, allocated once per session OFF the pacing thread: the
 * direct buffer the native withdrawal fills, the raw-prefix chunk buffer, and the spec they were built for. Immutable;
 * every field exists or the segment does not.
 */
internal class SkipSegment(
    val buffer: java.nio.ByteBuffer,
    val prefixBuf: ByteArray,
    val spec: StreamSpec,
    val bytesPerFrame: Int,
)

/**
 * Allocate the skip segment for [spec]: (MAX_SKIP_SECONDS + M) * R * c * bytes-per-sample, so no slider value needs a
 * reallocation. Returns null over [PassageHost.SKIP_SEGMENT_CAP_BYTES] or when the allocator refuses (the skip then
 * takes S = 0 for the session). Both allocations succeed before the object exists. Run it on a background thread.
 */
internal fun allocateSkipSegment(spec: StreamSpec, framesPerChunk: Int): SkipSegment? {
    val bpf = spec.channelCount * spec.subslotSize
    val bytes = (PassageConfig.MAX_SKIP_SECONDS * 1000L + PassageHost.SKIP_PREFIX_BUDGET_MS) * spec.sampleRateHz / 1000L * bpf
    if (bytes > PassageHost.SKIP_SEGMENT_CAP_BYTES) return null
    return try {
        val buffer = ByteBuffer.allocateDirect(bytes.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        val prefix = ByteArray(framesPerChunk * bpf)
        SkipSegment(buffer, prefix, spec, bpf)
    } catch (_: OutOfMemoryError) {
        null
    }
}
