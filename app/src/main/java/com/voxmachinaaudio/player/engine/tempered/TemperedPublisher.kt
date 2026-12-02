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

import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.refusesProcessorChain
import com.voxmachinaaudio.player.data.loudness.TemperedDisplay
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.data.loudness.TemperedRow
import com.voxmachinaaudio.player.data.loudness.TemperedTier
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One read of a track's loudness row through the injected resolver: [row] is null when the track has no measurement.
 * The resolver returns a null [TemperedRowRead] only when the read itself failed.
 */
internal data class TemperedRowRead(val row: TemperedRow?)

/**
 * The publication of the Tempered Foundation's resolution. It holds the playing track's
 * row and resolves it, through [TemperedResolution.resolve], at the live slider and policy. It never latches a
 * resolution, so a slider release reaches every successor not yet joined: none holds a slider value. A successor
 * already joined has its first frames processed at the slider of its join, and its carried display says so; a release
 * reaches it through a reset site (Apply Now's rewind, a seek).
 *
 * **Threads.** [publishAtJoin] and [atReset] run on the pacing thread and do no I/O. [coldStart] runs on the build
 * coroutine (never main). The reads run on [io]. One leaf lock guards the held state. No other lock is taken under it;
 * the current-track read, which takes the queue lock, is done before it. [display] is written from those threads and from
 * the bridge coroutine at a T14 cut; a second private lock, [displayLock], serializes its compare, write and edge delivery
 * (see [display]).
 *
 * **Routes.**
 * - **A drain-swap or T14 join** consumes the row [prefetchForSwap] carried from PREPARE. A row that lands after its
 *   join goes to the pending slot.
 * - **A cold start** waits a bounded [coldReadTimeoutMs] for its read, and only when the resolution could be
 *   non-identity (slider above 0, a policy that admits the chain). Otherwise, or on timeout, the stage starts at
 *   identity and the read lands in the pending slot, guarded by generation and current track (the
 *   `prefetchAndSeedLoudnessGain` guards).
 * - **A reset site** ([atReset]) promotes the pending slot when it is the playing track's, then resolves. A late row
 *   never changes the stage mid-track; the next reset site applies it. Publication leads hearing from the join to
 *   §TR6(b), and no in-place reset runs in that window: a seek with a join pending cancels it and restarts the
 *   audible track cold (`PlaybackEngine.seekTo`, §SC16), which republishes it here.
 * - **A same-track relaunch** (a restart at position, a rate step-down, a regime rebuild) keeps the row already held
 *   for that song, with no read and no wait.
 * - **A fixed DSD regime**: a cold start whose session carries native DSD or DoP publishes identity
 *   ([IdentityReason.FIXED_DSD_REGIME]) at every join and reset site until the next cold start.
 * - **A session whose stage could not be built** ([stageUnavailable]): the readout follows the stage, never the
 *   row. The session builder's catch withdraws the publication: identity ([IdentityReason.STAGE_UNAVAILABLE]) at
 *   every join, reset site and boundary until the next cold start.
 * - **The DSD launch**: [resolvableHeld] answers from rows already in hand, with
 *   no I/O; with none in hand, [readForLaunch] reads off-thread, bounded, keeps the row for the launch's [coldStart],
 *   and re-enters the launch.
 */
internal class TemperedPublisher(
    private val scope: CoroutineScope,
    private val currentTrackId: () -> Long?,
    private val slider: () -> Int,
    private val policy: () -> FidelityPolicy,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val coldReadTimeoutMs: Long = COLD_READ_TIMEOUT_MS,
) {
    /** The injected row read (PlaybackService; no DAO in `engine/`). Null until wired: every track is then unresolved. */
    @Volatile var rowResolver: (suspend (songId: Long) -> TemperedRowRead?)? = null

    /** The playing track's row. [resolved] false: its read has not landed (the stage is identity, NOT_MEASURED). */
    private data class Held(val songId: Long, val resolved: Boolean, val row: TemperedRow?)

    private val lock = Any()
    private val cache = TemperedRowPendingCache()
    private var published: Held? = null
    private var pending: Held? = null
    private var generation = 0L
    /** The row [readForLaunch] read for a DSD launch, consumed by that launch's [coldStart]. */
    private var launchRead: Held? = null
    /** The session's regime is fixed native DSD or DoP (set at each [coldStart]). */
    @Volatile private var fixedDsdRegime = false

    /** The session's stage failed to build ([stageUnavailable]); cleared by each [coldStart]. */
    @Volatile private var stageUnavailable = false

    /**
     * The rate the playing session's stage was built at (set at each [coldStart]; a rate step-down or any rebuild cold-starts
     * again): the second key of tier 2's rate term. Null before the first cold start, which resolves at `D`'s worst case.
     * It is held once for the publisher, not once per session. That is sound because a resolve that reaches a stage runs
     * on that session's own pacing thread (the seek binder, the join) or is handed to it through its command queue (the T14
     * cut), and a successor's cold start runs only after the prior session creation and the prior trial job (the pacing loop)
     * have been joined (`SessionCreationDispatcher`, ahead of `runLaunch`): no outgoing stage resolves after a successor's cold
     * start.
     */
    @Volatile private var sessionRateHz: Int? = null

    /**
     * The fidelity policy the playing session was ASSEMBLED under: set at each [coldStart] beside [fixedDsdRegime] and [sessionRateHz], null before the first cold start (the live policy then
     * governs; no session reaches a stage without a cold start). [resolve] and the cold start's wait gate read it, so a session assembled under
     * a policy that refuses the chain resolves [IdentityReason.POLICY_REFUSES] at every join and reset site, and its credit is 0, whatever the
     * live policy has become. The converse is a named behaviour change: a session assembled under SOURCE_MATCHING and switched live to
     * BIT_PERFECT keeps its stage until the next track (the session's policy governs, `PlaybackEngine.kt:1369`).
     */
    @Volatile private var assemblyPolicy: FidelityPolicy? = null

    /** The policy a resolve reads: the one the session was assembled under, or the live policy before any cold start and after the session ends ([endAssembly]). */
    private fun sessionPolicy(): FidelityPolicy = assemblyPolicy ?: policy()

    /** Counts the cold starts: the identity of the assembly [assemblyPolicy] belongs to ([endAssembly] clears only the one it was recorded for). */
    @Volatile private var assemblyEpoch = 0L

    /** The epoch of the latest cold start: what the engine records when a session becomes active. */
    fun assemblyEpoch(): Long = assemblyEpoch

    /**
     * The session assembled at [epoch] has ended: its assembly policy is dropped, so an idle resolve reads the live policy as before. A no-op when
     * a later cold start has since assembled another session (its policy governs that one).
     */
    fun endAssembly(epoch: Long) {
        if (assemblyEpoch == epoch) assemblyPolicy = null
    }

    /**
     * Called when the stage the listener hears turns on or off (its displayed resolution enters or leaves
     * [TemperedResolution.Tempered]), so the live fidelity readout follows it. Any thread; must not block and must take
     * no lock, for it is delivered under [displayLock].
     */
    @Volatile var onDisplayedActiveChanged: ((Boolean) -> Unit)? = null

    /**
     * The resolution shown for what is heard: set at §TR6(b) from the `PendingTransition`, and directly where the
     * stage changes as it is heard (a cold start, a T14 cut, a reset site).
     */
    @Volatile var display: TemperedDisplay? = null
        private set(value) {
            // The compare, the write and the edge delivery are one critical section, so the order of edges equals the
            // order of writes and the last edge always equals the final display. Reads stay lock-free (volatile).
            synchronized(displayLock) {
                val was = field?.resolution is TemperedResolution.Tempered
                field = value
                val now = value?.resolution is TemperedResolution.Tempered
                if (was != now) runCatching { onDisplayedActiveChanged?.invoke(now) }
            }
        }

    /**
     * Guards only [display]: the computation of a shown value ([resolveAndShow], [onBoundaryReached]), its compare, its
     * write and its edge delivery are one critical section, so the order of edges equals the order of writes and the last
     * write is the latest computation. Every input that computation reads takes no lock but [lock]: [slider] and
     * [policy] are volatile reads (`temperedSlider`; the regime selection and `activeFidelityPolicy`),
     * [TemperedResolution.resolve] is pure, and the stage flags and join stamps are volatile. Lock order, one direction
     * only: this lock, then [lock] ([resolveAndShow] reads `published` under it). Nothing takes this lock while holding
     * [lock] (no display writer holds [lock]). The [onDisplayedActiveChanged] callback is delivered under it and takes
     * no lock: the engine's is a volatile write and a `scope.launch`.
     */
    private val displayLock = Any()

    /** The resolution shown for what is heard. */
    val displayed: TemperedResolution? get() = display?.resolution

    /**
     * The notch the last join's resolution was resolved at, which the carried resolution takes to its §TR6(b)
     * display (the carry holds the resolution alone). Written by [publishAtJoin] and read at [onBoundaryReached]: both run on
     * the pacing thread at a drain-swap join, but a T14 cut runs on the command context, so the field is volatile and
     * the two calls are not assumed to share a thread.
     */
    @Volatile private var joinNotch = 0

    /** The song the last join resolved for, which the carried resolution takes to its §TR6(b) display with [joinNotch]. */
    @Volatile private var joinSongId = 0L

    /** The resolution the stage was last handed, with its song: the pair an async normalisation seed reads ([carriedResolution]). */
    private data class Carried(val songId: Long, val resolution: TemperedResolution?)

    /**
     * ONE (songId, resolution) pair, written at every [publishAtJoin], [coldStart], [atReset]
     * and [stageUnavailable] (the value each returned to its placement), so the async normalisation seeds
     * (the cold-start prefetch, the drain-swap backstop, the source-flip reseed) can read the credit's resolution without a
     * second computation. A join writes `(songId, null)` first, so a [publishAtJoin] that throws leaves credit 0 for that song,
     * never an earlier resolution of it. Lock-free (volatile): a normalisation write reads it while holding the controller's lock.
     */
    @Volatile private var carried: Carried? = null

    /**
     * The resolution last handed to the stage for [songId], or null when the pair is for another song (or none was written, or
     * a join failed): the credit is then 0. Read only by the async normalisation seeds; a placement's own seed is handed its
     * returned resolution directly.
     */
    fun carriedResolution(songId: Long): TemperedResolution? = carried?.takeIf { it.songId == songId }?.resolution

    /** Swap PREPARE: read [songId]'s row ahead of its join, in every normalisation mode. */
    fun prefetchForSwap(songId: Long, swapLive: () -> Boolean) {
        if (songId == 0L) return
        val token = cache.mintToken()
        val resolver = rowResolver ?: return
        scope.launch(io) {
            val read = resolver(songId)
            if (read == null) {
                cache.discardSupersededBy(songId, token)
                return@launch
            }
            cache.insertWithEviction(songId, TemperedRowPendingCache.PendingEntry(token, read.row))
            val current = currentTrackId()
            val live = swapLive()
            synchronized(lock) {
                if (!cache.isLive(songId, token)) return@launch
                val held = published
                if (held != null && held.songId == songId && !held.resolved) {
                    // The join ran before the row landed: the next reset site applies it.
                    cache.remove(songId, token)
                    pending = Held(songId, true, read.row)
                } else if (current != songId && !live) {
                    cache.remove(songId, token)
                }
            }
        }
    }

    /**
     * The join (the entry of `placeBoundary`, or the T14 cut): publish [songId] as the playing track and return its
     * resolution. No I/O. The row is the prepared one, or the one already held for the same song.
     */
    fun publishAtJoin(songId: Long): TemperedResolution {
        carried = Carried(songId, null)
        val held = synchronized(lock) {
            val entry = cache.consumeOnJoin(songId)
            val prior = published
            val parked = pending
            val next = when {
                entry != null -> Held(songId, true, entry.row)
                songId == 0L -> Held(songId, true, null)
                parked != null && parked.songId == songId -> parked
                prior != null && prior.songId == songId && prior.resolved -> prior
                else -> Held(songId, false, null)
            }
            generation++
            published = next
            pending = null
            next
        }
        val notch = liveNotch()
        joinNotch = notch
        joinSongId = songId
        return resolve(held, notch).also { carried = Carried(songId, it) }
    }

    /** §TR6(b): B is heard. A null [resolution] (no carriage) leaves the display as it is. */
    fun onBoundaryReached(resolution: TemperedResolution?) {
        if (resolution == null) return
        // The shown value is computed and written in one critical section, so a later writer never stores an older computation.
        synchronized(displayLock) {
            // A resolution carried from before the stage failed to build must not show a stage that is not there.
            val shown = if (stageUnavailable && resolution is TemperedResolution.Tempered) STAGE_UNAVAILABLE_IDENTITY else resolution
            display = TemperedDisplay(shown, joinNotch, joinSongId)
        }
    }

    /**
     * The session's tempered stage could not be built (the session builder's catch): withdraw for this session. The
     * display turns to identity now ([onDisplayedActiveChanged] fires if it was Tempered), and every later join, reset
     * site and resolve keeps [IdentityReason.STAGE_UNAVAILABLE] until the next [coldStart].
     */
    fun stageUnavailable(): TemperedResolution {
        stageUnavailable = true
        return resolveAndShow()
    }

    /**
     * Cold start, on the build coroutine, before the session is built. Returns the resolution the stage starts with.
     * [fixedDsdRegime] true: the session carries native DSD or DoP, and identity is published until the next cold start.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun coldStart(
        songId: Long,
        fixedDsdRegime: Boolean = false,
        sessionRateHz: Int? = null,
        assemblyPolicy: FidelityPolicy? = null,
    ): TemperedResolution {
        this.fixedDsdRegime = fixedDsdRegime
        this.sessionRateHz = sessionRateHz
        this.assemblyPolicy = assemblyPolicy
        assemblyEpoch++
        this.stageUnavailable = false
        var keptHeld = false
        val myGeneration = synchronized(lock) {
            // An abandoned prepare for this song is dropped: a held row, the DSD launch's read or the fresh read below
            // is the truth.
            cache.consumeOnJoin(songId)
            generation++
            val prior = published
            val parked = pending
            val launched = launchRead
            launchRead = null
            published = when {
                launched != null && launched.songId == songId -> launched.also { keptHeld = true }
                prior != null && prior.songId == songId && prior.resolved -> prior.also { keptHeld = true }
                parked != null && parked.songId == songId -> parked.also { keptHeld = true }
                else -> Held(songId, songId == 0L, null)
            }
            pending = null
            generation
        }
        val resolver = rowResolver
        if (keptHeld || songId == 0L || resolver == null) return resolveAndShow()
        val read = scope.async(io) { resolver(songId) }
        // A fixed native or DoP regime publishes identity whatever the row says, so it never waits (the row lands late).
        if (!fixedDsdRegime && slider() > 0 && !sessionPolicy().refusesProcessorChain()) {
            val landed = try {
                runBlocking { withTimeoutOrNull(coldReadTimeoutMs) { read.await() } }
            } catch (_: Exception) {
                // A cancelled or failed read counts as a timeout (a late row, if any, lands below).
                null
            }
            if (landed != null) {
                synchronized(lock) {
                    if (generation == myGeneration) published = Held(songId, true, landed.row)
                }
                return resolveAndShow()
            }
        }
        read.invokeOnCompletion { cause ->
            if (cause == null) runCatching { read.getCompleted() }.getOrNull()?.let { landLate(myGeneration, songId, it.row) }
        }
        return resolveAndShow()
    }

    /** A reset site (pacing thread, no I/O): promote the pending slot when it is the playing track's, then resolve. */
    fun atReset(): TemperedResolution {
        synchronized(lock) {
            val parked = pending
            if (parked != null && published?.songId == parked.songId) {
                published = parked
                pending = null
            }
        }
        return resolveAndShow()
    }

    /** The playing track's songId, or null before any publication. */
    fun publishedSongId(): Long? = synchronized(lock) { published?.songId }

    /**
     * The DSD launch (no I/O, any thread): whether [songId] resolves to a running stage under [policy] at the live
     * slider, from a row already in hand (the launch's read, the held or parked row, or a prepared one); null when no
     * row is in hand. Never consults [fixedDsdRegime]: this decides the regime. [notch] reads it at that notch in place
     * of the live slider, so the surface can state what a native-DSD track would do at the remembered notch with the
     * toggle off.
     */
    fun resolvableHeld(songId: Long, policy: FidelityPolicy, notch: Int? = null): Boolean? {
        if (songId == 0L) return false
        val row = synchronized(lock) {
            val held = listOfNotNull(launchRead, published, pending).firstOrNull { it.songId == songId && it.resolved }
            when {
                held != null -> TemperedRowRead(held.row)
                else -> cache.peek(songId)?.let { TemperedRowRead(it.row) }
            }
        } ?: return null
        // No session exists yet at the DSD launch: the rate is null (D's worst case), and the Tempered/not answer does not read D.
        return TemperedResolution.resolve(row.row, (notch ?: slider()).coerceIn(0, TemperedConstants.NOTCHES), policy, TIERS, sessionRateHz = null) is TemperedResolution.Tempered
    }

    /**
     * The DSD launch: whether a launch of [songId] must first read its row ([readForLaunch]). True only when the
     * resolution could be non-identity (slider above 0, a policy that admits the chain) and no row is in hand.
     */
    fun launchNeedsRead(songId: Long, policy: FidelityPolicy): Boolean =
        songId != 0L && rowResolver != null && slider() > 0 && !policy.refusesProcessorChain() &&
            resolvableHeld(songId, policy) == null

    /**
     * The DSD launch: read [songId]'s row off-thread, bounded by [coldReadTimeoutMs], keep it for that launch's
     * [coldStart], then run [then] on the read's IO coroutine (a timed-out or failed read runs it with no row in hand,
     * and the launch proceeds untempered). With no resolver or no song id nothing is read, and [then] runs at once on
     * the caller's thread. A cancelled read (its scope torn down) never runs [then]. A row that lands after the bound
     * is dropped; the next build reads it again.
     */
    fun readForLaunch(songId: Long, then: () -> Unit) {
        val resolver = rowResolver
        if (resolver == null || songId == 0L) { then(); return }
        scope.launch(io) {
            try {
                val landed = withTimeoutOrNull(coldReadTimeoutMs) { resolver(songId) }
                if (landed != null) synchronized(lock) { launchRead = Held(songId, true, landed.row) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // A failed read leaves no row in hand: the launch proceeds untempered.
            } finally {
                if (isActive) then()
            }
        }
    }

    /**
     * A DSD successor's prewarm (its build thread, which may block): whether [songId] resolves to a running stage
     * at the live slider and policy. A bounded read when no row is in hand; a timeout counts as not resolvable.
     */
    fun resolvableForPrewarm(songId: Long): Boolean {
        val policy = policy()
        resolvableHeld(songId, policy)?.let { return it }
        if (!launchNeedsRead(songId, policy)) return false
        val resolver = rowResolver ?: return false
        val read = try {
            runBlocking { withTimeoutOrNull(coldReadTimeoutMs) { resolver(songId) } }
        } catch (_: Exception) {
            null
        } ?: return false
        // A successor's prewarm: its session rate is not the playing one's and not yet known here; null, as above.
        return TemperedResolution.resolve(read.row, slider().coerceIn(0, TemperedConstants.NOTCHES), policy, TIERS, sessionRateHz = null) is TemperedResolution.Tempered
    }

    private fun landLate(myGeneration: Long, songId: Long, row: TemperedRow?) {
        val current = currentTrackId()
        if (current != null && current != songId) return
        synchronized(lock) {
            if (generation != myGeneration) return
            if (published?.resolved == true) return
            pending = Held(songId, true, row)
        }
    }

    private fun liveNotch(): Int = slider().coerceIn(0, TemperedConstants.NOTCHES)

    private fun resolveAndShow(): TemperedResolution = synchronized(displayLock) {
        // The inputs are read, resolved and written in one critical section, so the last write is the latest computation.
        // One read of the slider serves the resolution and its stamp, so they cannot disagree.
        val notch = liveNotch()
        val held = synchronized(lock) { published }
        resolve(held, notch).also {
            display = TemperedDisplay(it, notch, held?.songId ?: 0L)
            carried = Carried(held?.songId ?: 0L, it)
        }
    }

    private fun resolve(held: Held?, notch: Int): TemperedResolution {
        // The join, a reset site and the cold start resolve at the stage's own rate, the one it was built at.
        if (stageUnavailable) return STAGE_UNAVAILABLE_IDENTITY
        val resolution = TemperedResolution.resolve(held?.row, notch, sessionPolicy(), TIERS, sessionRateHz)
        return if (fixedDsdRegime && resolution is TemperedResolution.Tempered) {
            TemperedResolution.Identity(com.voxmachinaaudio.player.data.loudness.IdentityReason.FIXED_DSD_REGIME)
        } else resolution
    }

    companion object {
        /** The cold start's bounded wait for one indexed row read. Provisional until the device figure. */
        const val COLD_READ_TIMEOUT_MS = 100L
        private val STAGE_UNAVAILABLE_IDENTITY = TemperedResolution.Identity(com.voxmachinaaudio.player.data.loudness.IdentityReason.STAGE_UNAVAILABLE)
        /** The tiers the engine resolves with: all three. Notch 0 resolves `SLIDER_AT_ZERO` before any tier is read. */
        internal val TIERS: Set<TemperedTier> = setOf(TemperedTier.LIFT, TemperedTier.SYNTHESIS, TemperedTier.SHAPING)
    }
}
