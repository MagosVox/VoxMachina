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

import com.voxmachinaaudio.player.audio.PcmUnpacker
import com.voxmachinaaudio.player.audio.StreamSpec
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
 * bridge's placement runs on it too (inside the committing read). The ring is allocated once per engagement
 * (reused when large enough); the scratch array once, with the host.
 *
 * `IDLE -> HOLD -> MIX -> IDLE`, with `RELEASE` reachable from HOLD (a late B, a failed validation).
 * - **HOLD.** From engagement, A's post-chain frames all enter the ring until [lfArmed] are held (nothing is
 *   packed), then the ring is a FIFO: each chunk's frames are appended and the same count of the oldest are
 *   packed. At A's end the ring holds exactly A's last frames.
 * - **MIX.** Armed by `placeBoundary` once B commits: B's frames are mixed 1:1 with the oldest held frames
 *   through [PassageMix] (charter.C1(a)), continuing into C under a short B; at the end of the queue the
 *   remainder fades out alone.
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
 * @param channels the session's channel count.
 * @param framesPerChunk the session's chunk size in frames (the most any one [process] call carries).
 * @param outputRateHz the session's output rate, the frame domain of every figure here.
 */
internal class PassageHost(
    private val channels: Int,
    private val framesPerChunk: Int,
    private val outputRateHz: Int,
) {
    companion object {
        /**
         * G: the late-B release guard, 500 ms of ring depth. Engagement needs a ring of at least G + the prewarm
         * threshold; the Held-branch backstop releases the held tail unmixed when the ring falls to G.
         */
        const val RELEASE_GUARD_MS = 500L

        /** The fade is forfeited below this length ("Shorten the fade", the 20 ms floor). */
        const val FLOOR_MS = 20L

        /** The host engages once A's declared remaining source is at most Lf + this margin. */
        const val ENGAGE_MARGIN_MS = 1_000L

        /** The hold's memory cap: 32 MiB of float samples. */
        const val HOLD_CAP_BYTES = 32L * 1024L * 1024L

        /**
         * The skip fade's guard G: 200 ms of the outgoing ring kept ahead of the cut, under A's factor. PROVISIONAL:
         * a figure pending the G8 measurement (the worst first chunk after the cut). Also the fill gate of the
         * A-alone prefix: A's raw bytes are appended only while the ring holds at most this.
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
         * armed next entry; B declares at least 2h frames;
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
        ): Boolean =
            policyClassifiedUnder == com.voxmachinaaudio.player.common.FidelityPolicy.WIDE &&
                floatPayloadDomain && reservoirTransportLive &&
                committedEntryId != null && committedEntryId == armedNextEntryId &&
                declaredFramesB >= 2L * heldFrames &&
                PassageAdmission.admits(sourceKindB, sourceRateHzB, outputRateHz)
    }

    /** The current state. Written on the pacing thread only; read by the bridge's placement on that same thread. */
    var state: PassageState = PassageState.IDLE
        private set

    /** Frames held in the ring (in RELEASE: the lead plus any stashed B frames). */
    var heldFrames: Int = 0
        private set

    /** The queue entry id of the next track this hold was armed for at engagement; null while IDLE. */
    var armedNextEntryId: Long? = null
        private set

    /** Lf: the hold length fixed at engagement, in frames. */
    var lfArmed: Int = 0
        private set

    // The ring: interleaved floats, circular; [head] is the oldest held frame.
    private var ring = FloatArray(0)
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

    // RELEASE
    private var leadFrames = 0
    private var deferredBody: (() -> Unit)? = null

    // SKIP: the withdrawn segment of A's packed bytes, a direct buffer the native withdrawal fills. It is
    // allocated once ([ensureSkipSegment]) and reused; the rest is per skip, reset by [dispose].
    private var skipSegment: ByteBuffer? = null
    private var skipSpec: StreamSpec? = null
    private var skipBytesPerFrame = 0
    private var skipPrefixBuf = ByteArray(0)
    private var segPos = 0 // frames consumed from the segment: the raw prefix, then the mix
    private var prefixBudget = 0 // frames the raw prefix may cover (whole chunks), fixed at the load
    private var skipLoaded = false // pacing thread only; the session publishes the cross-thread view
    // The skip's level callback held by [loadSkip]: taken and nulled by [mixIn] at the mix's first chunk, dropped by [dispose].
    private var mixLevelCallback: ((spanFrames: Int) -> PassageLaw)? = null

    /** The mix span in frames (the natural fade's h, the skip's Sf); fixed at the arm or the load. */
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

    /** True while a release is owed: held frames to serve, or a deferred placement not yet run. Gates Phase 1's exit. */
    val owesRelease: Boolean get() = state == PassageState.RELEASE && (heldFrames > 0 || deferredBody != null)

    /** The frames the pacing snapshot subtracts from the target: Lf from engagement until the placement, else 0. */
    fun snapshotTargetTerm(): Long = if (state == PassageState.HOLD) lfArmed.toLong() else 0L

    /** True while the host holds A's tail with no placement yet (the only state a late-B release or a validation can act on). */
    val holding: Boolean get() = state == PassageState.HOLD && heldFrames > 0

    /**
     * Whether the engagement test should read the ring's depth now: IDLE, an eligible config naming a next entry not
     * already tried, and A's declared remaining source within Lf + 1 s. Arithmetic only (no JNI): the session calls
     * this every chunk once a host exists, ineligible configs included (the latch fold below relies on that), and [engage] only when it answers true.
     *
     * @param remainingDeclaredFrames `currentTargetFrames - framesEmitted`, clamped at 0 by the caller (never negative), read by the session before the chunk's read.
     */
    fun wantsEngagement(config: PassageConfig, remainingDeclaredFrames: Long): Boolean {
        // The latch lives only while the config still names its pair: an intervening ineligible config, L = 0 or a
        // different next entry clears it (level-triggered, as the coordinator's stay-latch reset is).
        if (state == PassageState.IDLE && config.nextEntryId != lastEngagedEntryId) lastEngagedEntryId = null
        if (state != PassageState.IDLE || !config.naturalEligible) return false
        val id = config.nextEntryId ?: return false
        if (id == lastEngagedEntryId) return false
        val fade = fadeFramesBound(config)
        if (fade < minFrames()) return false
        return remainingDeclaredFrames <= fade + ENGAGE_MARGIN_MS * outputRateHz / 1000L
    }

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
     * @param sourceDepthBytes the sink's live source depth, read by the session for this call: each chunk
     *   while the refusal is transient (inside the window only), once otherwise.
     * @param bytesPerFrame the wire's bytes per frame.
     * @param remainingDeclaredFrames `currentTargetFrames - framesEmitted` clamped at 0 by the caller (never negative), the value passed to [wantsEngagement].
     * @return true when the host is now in HOLD.
     */
    fun engage(config: PassageConfig, sourceDepthBytes: Int, bytesPerFrame: Int, remainingDeclaredFrames: Long): Boolean {
        val fade = fadeFramesBound(config)
        if (fade < 0L) return false
        val capFrames = HOLD_CAP_BYTES / (4L * channels) - framesPerChunk
        val guardFrames = RELEASE_GUARD_MS * outputRateHz / 1000L
        val thresholdFrames = config.prewarmThresholdMs * outputRateHz / 1000L
        val depthFrames = sourceDepthBytes.toLong() / max(1, bytesPerFrame)
        // Transient: a ring too shallow to hold G + threshold at all is not a verdict on the pair; retry next chunk.
        if (depthFrames < guardFrames + thresholdFrames) return false
        val lf = min(min(fade, capFrames), remainingDeclaredFrames)
        // Below the floor the fade is forfeited; below one chunk it is too (fifo's n <= Lf precondition, structural).
        if (lf < minFrames()) {
            lastEngagedEntryId = config.nextEntryId
            return false
        }
        val needed = (lf.toInt() + framesPerChunk) * channels
        if (ring.size < needed) {
            // The one allocation on the pacing thread (up to HOLD_CAP_BYTES). An OOM declines the engagement for this
            // pair, as the floor does: the host stays IDLE, the ring keeps its old size, and the drain swap is today's.
            try {
                ring = FloatArray(needed)
            } catch (e: OutOfMemoryError) {
                lastEngagedEntryId = config.nextEntryId
                return false
            }
        }
        head = 0
        heldFrames = 0
        lfArmed = lf.toInt()
        armedNextEntryId = config.nextEntryId
        state = PassageState.HOLD
        return true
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
     * Arm MIX at the placement (HOLD only): the held frames are the span, B's first frames are mixed with them
     * from the next chunk. Returns the span h (0 when nothing was held, and the host is IDLE).
     *
     * @param levelA the outgoing track's level (linear), read before the boundary's normalization is staged.
     * @param levelB the incoming track's level (linear), read after. They latch the [law]: into a quieter track the wire is B's from
     *   the cut until [holdWireThroughFade] holds it at A's; into a louder or an equal one the wire is B's, and B's scale rises.
     */
    fun armMix(levelA: Float, levelB: Float): Int {
        check(state == PassageState.HOLD) { "armMix outside HOLD: $state" }
        val h = heldFrames
        if (h == 0) {
            state = PassageState.IDLE
            lastEngagedEntryId = armedNextEntryId
            return 0
        }
        mixSpan = h
        mixIndex = 0
        lastEngagedEntryId = null
        law = PassageLaw.of(levelA, levelB)
        state = PassageState.MIX
        return h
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

    // MIX: the first k frames of buf are B's; mix them with the k oldest held frames, in place; the rest pass through.
    // A skip-loaded host reads A's side from the withdrawn segment, unpacked into the FIFO scratch (the one seam).
    private fun mixIn(buf: FloatArray, n: Int): Int {
        // The skip's level callback runs once, at the mix's first chunk and before any frame of it is mixed (the take-and-null of [runDeferred]);
        // a prefix chunk never reaches here, and [drainTail] enters through this function. It returns the heard law, from floats alone.
        if (skipLoaded && mixIndex == 0) {
            val cb = mixLevelCallback
            mixLevelCallback = null
            if (cb != null) law = cb(mixSpan)
        }
        val k = min(n, heldFrames)
        if (k > 0) {
            if (skipLoaded) {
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
            heldFrames -= k
            mixIndex += k
        }
        if (heldFrames == 0) {
            state = PassageState.IDLE
            lastEngagedEntryId = armedNextEntryId
            skipLoaded = false
        }
        return n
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
        val k = min(heldFrames, maxFrames)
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
        skipLoaded = false
        mixLevelCallback = null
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
