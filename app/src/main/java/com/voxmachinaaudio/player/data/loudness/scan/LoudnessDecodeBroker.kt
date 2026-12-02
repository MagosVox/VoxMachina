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

package com.voxmachinaaudio.player.data.loudness.scan

/**
 * Per-file single-flight arbitration between the queue-domain scanner and
 * the Pressing Sheet assay.
 *
 * **Arbitration mechanism.** The scanner SUBSCRIBES to the assay's in-flight
 * state without touching the assay's own gate. The alternative, hoisting a single shared gate
 * ABOVE both [com.voxmachinaaudio.player.audio.assay.AssayDecodeGate]
 * and the scanner, is not used. Reasons:
 *
 * 1. [com.voxmachinaaudio.player.audio.assay.AssayDecodeGate] is
 *    `internal` to the assay and bounds the assay's own decodes. It is
 *    one process-wide instance, [com.voxmachinaaudio.player.audio.assay.AssayDecodeGate.shared],
 *    passed by the Charta's decode and the Share card's alike — still the
 *    assay's gate, never hoisted above this broker. Replacing it with one
 *    gate shared with the scanner would mean either widening its ownership
 *    across the scanner/assay boundary or duplicating its semaphore-based
 *    resource-cap machinery here.
 * 2. The two mechanisms guard DIFFERENT resources in DIFFERENT ways: the
 *    assay's gate is a `Semaphore(1)` bounding concurrent *assay* decode
 *    attempts across the process (the Charta's and the Share card's). This
 *    broker bounds concurrent decode
 *    attempts of the SAME FILE across scanner workers AND flags "an assay is
 *    live" as an input the governor reads — a strictly different shape (N
 *    scanner workers over M queue files vs. 1 assay over 1 now-playing
 *    file). Unifying them into one gate would conflate "at most one decode
 *    of file X" with "at most one assay decode total," which are related but
 *    not identical invariants.
 * 3. **One-way flow is preserved structurally, not just by convention**
 *    (the store never feeds the assay). A shared/hoisted gate that
 *    both sides acquire symmetrically would make it easy for a future
 *    change to accidentally let the store's write influence the assay's
 *    admission; a subscribe-only relationship makes the assay's state an
 *    INPUT the scanner reads, never something the scanner can signal back
 *    into.
 *
 * **What this broker actually is:** an in-process, songId-keyed presence set
 * (per-file "someone is decoding this" marker), PLUS a songId-keyed registry
 * of abandon callbacks the CLAIM HOLDER supplies at claim time, PLUS a
 * live set of assay attempts (song, attempt) whose non-emptiness the governor
 * reads through [ScanGovernor.ScanGovernorInputs.assayInFlight]. That set is
 * opened by two callers, each attempt its own: the Charta's decode
 * ([com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.triggerAssay]) and
 * the Share card's decode (`ShareWitnessCraft.shareAssay`); the third caller is the scanner side ([tryClaimForScan] /
 * [releaseScanClaim]). Each attempt ends only through its own [assayFinished].
 *
 * **Assay-supersession abandon is STRUCTURAL and ATOMIC.**
 * [tryClaimForScan] accepts an `onSuperseded`
 * callback (the scanner registers `decoder::cancel` for its in-flight
 * claim, [QueueDomainScanner.measureOne]); [assayStarted] looks up and
 * invokes any registered callback for the assayed songId. **Claim
 * visibility and callback registration are made atomic with respect to
 * [assayStarted]'s read-and-invoke** (see [lock] KDoc) — no observer can
 * ever witness a claim without its callback already registered, and no
 * `assayStarted` can ever complete without having invoked the callback of
 * every claim that was visible at the instant it ran. This makes
 * the single-flight guarantee a real, race-free call-graph edge: a live scanner decode of
 * the same file an assay summon targets is cancelled at the assay's own
 * call site, deterministically, never racing a window where the claim
 * exists but its callback has not yet been recorded (see [lock] KDoc for the TOCTOU it
 * closes). **Shape choice — the broker stores the callback (registration
 * inversion), not the scanner registering itself as an observable the
 * broker polls** — this keeps the broker minimal (a keyed map + a flag +
 * one lock, no observer-list iteration/backpressure concerns) and keeps the
 * direction of control obvious: the broker's job is "hold state, fire the
 * one relevant callback on the one relevant event," never "manage a live
 * collection of scanner-worker references." The callback is invoked at most
 * once per claim (removed from the registry the moment it fires or the
 * moment the claim is released) — a claim can never be double-cancelled,
 * and a claim released normally (measurement completed or abandoned by its
 * own logic) leaves no dangling callback for a LATER, unrelated assay of
 * the same songId to spuriously re-fire against.
 *
 * **Assay call sites.**
 * [assayStarted]/[assayFinished] are called from
 * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.triggerAssay]
 * and the Share card's decode (`ShareWitnessCraft.shareAssay`,
 * on the consent read at the tap) — both consent-gated: only when acquisition is
 * enabled — and from the assay core's
 * `try`/`finally` ([com.voxmachinaaudio.player.audio.assay.runAssayDecodeCore],
 * which both decodes call; guarantees [assayFinished] fires on every exit path,
 * including a thrown decode exception, so no slot leaks).
 *
 * **[shared] is THE process-wide instance every real work-class caller MUST
 * consume.** The rule that there be no
 * two concurrent decodes of one file, across scanner, backfill, and assay,
 * is unenforceable if the scanner and BACKFILL each construct their own
 * broker — a scanner claim and a BACKFILL claim of the SAME songId would
 * never observe each other, defeating the single-flight guarantee this
 * class exists to provide. [BackfillWorker]'s `runBackfillPass` default-wires
 * [shared]; an activation site assembling
 * [QueueDomainScanner]/[QueueDomainScanner.ScannerController] MUST inject
 * THIS SAME [shared] instance, not a fresh `LoudnessDecodeBroker()` — there
 * is exactly one broker per process, mirroring the house's other
 * process-wide single-flight primitives
 * ([com.voxmachinaaudio.player.audio.assay.AssayDecodeGate.shared], the
 * assay's one process-wide gate). Tests remain free to construct their own
 * `LoudnessDecodeBroker()` instances for isolation — [shared] is a
 * PRODUCTION-wiring convention, not a hard singleton enforced by a private
 * constructor, since the class's own state (a few plain fields under one
 * lock) has no reason to forbid test-local instances.
 */
class LoudnessDecodeBroker(
    /**
     * The monotonic clock stamped at every scan claim taken or released
     * (the `EnrichmentHostRateLimiter` idiom). Monotonic, so a wall-clock step cannot make a stale stamp read recent.
     */
    private val clock: () -> Long = android.os.SystemClock::elapsedRealtime,
) {

    companion object {
        /** The coverage poll's cadence, in ms: the one named interval [scanActiveRecently] counts its window in. */
        const val COVERAGE_POLL_INTERVAL_MS = 10_000L

        /** [scanActiveRecently]'s recency window: two poll intervals, so a fast decode that a poll samples between
         *  still reads as recent. */
        const val SCAN_ACTIVE_WINDOW_MS = 2 * COVERAGE_POLL_INTERVAL_MS

        /** THE process-wide broker instance — see class KDoc. Lazily
         *  initialized (house service-locator idiom, mirrors
         *  [com.voxmachinaaudio.player.data.db.AppDatabase.getInstance]'s
         *  double-checked-locking shape at the size this class actually
         *  needs: a plain `by lazy` suffices here because construction is a
         *  no-arg allocation of three empty collections/a null — there is no
         *  Android [android.content.Context] or I/O to synchronize against,
         *  unlike [com.voxmachinaaudio.player.data.db.AppDatabase]'s
         *  own richer double-checked-locking need). */
        val shared: LoudnessDecodeBroker by lazy { LoudnessDecodeBroker() }
    }

    /**
     * Single monitor guarding every mutation section below — deliberately
     * one plain lock, not per-songId striping, a `ConcurrentHashMap`'s
     * atomic compute methods, or any lock-free CAS-loop cleverness.
     *
     * **The TOCTOU this closes.** Two independent
     * concurrent collections
     * (`ConcurrentHashMap.newKeySet` for claims, `ConcurrentHashMap` for
     * callbacks) with no shared lock would let [tryClaimForScan] perform
     * "add to claim set" and "register callback" as two SEPARATE atomic
     * operations, and [assayStarted] could interleave its own
     * "set assay entry, read-and-invoke callback" between them — landing in
     * the window where the claim was visible (so a second scanner worker's
     * [tryClaimForScan] correctly saw it as taken) but the callback was not
     * yet registered (so [assayStarted]'s `abandonCallbacks.remove(songId)`
     * found nothing and invoked nothing). The scanner's decode then
     * proceeded, uncancelled, concurrently with the assay's own decode of
     * the identical file — the single-flight guarantee violated in exactly the window this
     * broker exists to arbitrate.
     *
     * **Why one plain lock, not something cleverer.** This broker is called
     * per-TRACK (once per scan attempt, once per assay summon) — never
     * per-sample, never on a hot per-frame path. Every guarded operation
     * below is a handful of nanosecond map/reference operations with no I/O,
     * no blocking wait, and (per the [tryClaimForScan] `onSuperseded`
     * contract, reinforced below) no blocking callback invoked while held.
     * At this call frequency and section cost, lock contention is
     * unmeasurable; a single `synchronized` monitor is the simplest
     * construct that is obviously correct, and "obviously correct" is worth
     * more here than any theoretical throughput a finer-grained scheme might
     * buy — this is a deliberate simplicity-over-cleverness choice, not an
     * oversight.
     *
     * **The `onSuperseded` callback is invoked WHILE the lock is held**
     * ([assayStarted]) — this is only safe because [tryClaimForScan]'s own
     * KDoc requires every registered callback to be non-blocking (verified:
     * the real production callback is
     * [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder.cancel],
     * which does nothing but `AtomicBoolean.set` — no I/O, no join, no
     * suspension). A callback that blocked or attempted to re-enter this
     * broker (e.g. calling [releaseScanClaim] synchronously from inside its
     * own [tryClaimForScan.onSuperseded]) would deadlock or stall every
     * other track's claim/assay traffic for its duration — this is a
     * documented caller contract, not a broker-enforced one (enforcing it
     * would require wrapping every callback in a timeout or dispatching it
     * to another thread, machinery not needed
     * given the one real, verified-non-blocking caller).
     */
    private val lock = Any()

    /** songIds currently held by a scanner-side decode attempt. A file
     *  present here can never be claimed by a second scanner worker
     *  ([tryClaimForScan] fails) NOR would a live assay for the same file be
     *  compatible — see [assayStarted] KDoc for the supersession contract.
     *  Mutated only under [lock] (plain `HashSet` — no need for a
     *  concurrent collection once every access is monitor-guarded). */
    private val scannerClaims = HashSet<Long>()

    /** songId -> the claim holder's abandon callback, registered at
     *  [tryClaimForScan] time. Present only while a claim is both held AND
     *  still cancellable; removed on [releaseScanClaim] (normal end of
     *  claim) or on invocation by [assayStarted] (one-shot — see class
     *  KDoc). A songId absent here when [assayStarted] is called for it
     *  means either no scanner claim is in flight, or the claim holder
     *  chose not to register a callback (permitted — see [tryClaimForScan]
     *  KDoc, callback is optional). Mutated only under [lock]. */
    private val abandonCallbacks = HashMap<Long, () -> Unit>()

    /** The live assay attempts, each a (songId, attemptId) pair. A decode of one
     *  song by the Charta and a decode of the same song by the Share card are two
     *  attempts, so each ends alone ([assayFinished] removes only its own). Mutated
     *  only under [lock] — a plain set suffices once every access is
     *  monitor-guarded (no separate atomic needed). */
    private val assayEntries = HashSet<Pair<Long, Long>>()

    /** Source of per-attempt ids, handed out by [assayStarted]. Mutated only under [lock]. */
    private var nextAttemptId = 0L

    /** [clock] reading at the last scan claim taken or released, or null if none ever was. Mutated only under [lock]. */
    private var lastScanClaimStampMs: Long? = null

    /**
     * True when a scan claim is held now, OR the last claim was taken or
     * released within [SCAN_ACTIVE_WINDOW_MS]. The held-now half covers one decode longer than the window; the recent
     * half covers fast decodes that a poll would sample between. Derived beside [assayInFlight], never stored as its
     * own flag. "Measuring" is shown only while this is true.
     */
    val scanActiveRecently: Boolean
        get() = synchronized(lock) {
            if (scannerClaims.isNotEmpty()) return@synchronized true
            val stamp = lastScanClaimStampMs ?: return@synchronized false
            clock() - stamp < SCAN_ACTIVE_WINDOW_MS
        }

    /** True while any assay attempt is live ([assayEntries] is non-empty) — the
     *  governor's [ScanGovernor.ScanGovernorInputs.assayInFlight] input reads this
     *  directly, so "assay in flight" and "this broker holds a live attempt" are the
     *  same fact by construction (single derivation point). The halt therefore holds
     *  until the LAST live decode ends, whichever finish order. A short
     *  `synchronized` read — cheap, matches every other access to the set. */
    val assayInFlight: Boolean
        get() = synchronized(lock) { assayEntries.isNotEmpty() }

    /**
     * Scanner-side claim attempt for [songId] — the entry point every
     * scanner worker MUST call before opening a decode pipeline (no
     * two concurrent decodes of one file, across scanner, backfill, and
     * assay).
     *
     * **Atomicity:** the assay-entry check, the
     * claim-set mutation, and the callback registration all happen inside
     * ONE [lock] acquisition — no [assayStarted] call can observe a
     * half-claimed state (claimed but callback not yet registered), and no
     * [assayStarted] can complete without having invoked the callback of
     * every claim visible at that instant (see [lock] KDoc for the TOCTOU
     * this closes).
     *
     * @param onSuperseded Optional abandon callback, invoked AT MOST ONCE by
     *   a later [assayStarted] call for the SAME [songId] while this claim
     *   is still held (assay-supersedes-speculation). The
     *   scanner's real caller ([QueueDomainScanner.measureOne]) registers
     *   the in-flight [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder.cancel]
     *   reference here — invoking it is exactly the same cancellation path
     *   [ProgressGate]-driven domain-exit abandonment already uses, so an
     *   assay-superseded decode and a domain-exit-abandoned decode both
     *   terminate through the identical decoder contract (whole-file-only,
     *   no partial write). Never invoked for a claim that has
     *   already been released ([releaseScanClaim] deregisters it first).
     *   **MUST be non-blocking** ([lock] KDoc) — it is invoked while [lock]
     *   is held. Default no-op — a caller with nothing cancellable (should
     *   not occur in practice, since every real claim holder is about to
     *   decode, but kept optional rather than required so
     *   [tryClaimForScan]'s single-flight contract does not otherwise change
     *   shape).
     * @return true if the claim succeeded (caller may proceed to decode;
     *   caller MUST call [releaseScanClaim] exactly once, success or
     *   failure, when the attempt ends). False if [songId] is already
     *   claimed by another scanner worker, OR an assay currently holds
     *   [songId] (assay supersedes speculation — a scanner worker must
     *   never contend with a live assay for the SAME file it is also
     *   speculatively measuring; in practice this is the queue-domain
     *   overlap case where the now-playing track N is also in the scanner's
     *   fan-out domain).
     */
    fun tryClaimForScan(songId: Long, onSuperseded: () -> Unit = {}): Boolean = synchronized(lock) {
        if (assayEntries.any { it.first == songId }) return@synchronized false
        val claimed = scannerClaims.add(songId)
        // Registered BEFORE returning, still inside the same lock acquisition
        // as the claim-set mutation above — no window exists where the claim
        // is visible to a concurrent assayStarted without its callback.
        if (claimed) {
            abandonCallbacks[songId] = onSuperseded
            lastScanClaimStampMs = clock()
        }
        claimed
    }

    /** Release a scan claim taken by [tryClaimForScan]. Idempotent — safe to
     *  call even if the claim was never held (a no-op `remove` on a set).
     *  Also deregisters any [tryClaimForScan.onSuperseded] callback for
     *  [songId] — a claim that has ended (measured, abandoned, failed) can
     *  never be "superseded" again; a later, unrelated assay of the same
     *  songId must find no stale callback to fire. Both mutations happen
     *  inside ONE [lock] acquisition — an [assayStarted] racing this call
     *  either observes the claim (and its callback) fully intact and fires
     *  it, or observes both fully removed and finds nothing; it can never
     *  observe the claim without the callback in either direction. */
    fun releaseScanClaim(songId: Long): Unit = synchronized(lock) {
        if (scannerClaims.remove(songId)) lastScanClaimStampMs = clock()
        abandonCallbacks.remove(songId)
        Unit
    }

    /**
     * Assay-side entry point — called by
     * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.triggerAssay]
     * and by the Share card's decode (`ShareWitnessCraft.shareAssay`), both
     * consent-gated (class KDoc). Records that
     * [songId] is now under a new assay attempt, and — **structurally and atomically** —
     * invokes and clears any
     * [tryClaimForScan.onSuperseded] callback registered for [songId] (assay
     * supersedes speculation). If no scanner claim is
     * currently held for [songId], this is simply a no-op beyond flipping
     * [assayInFlight]. Each call opens its own attempt: a Charta decode and a Share
     * decode of the same song are two attempts, neither ending the other.
     *
     * The invoked callback fires SYNCHRONOUSLY on the calling thread (the
     * Charta's `triggerAssay` caller, before its assay thread exists; the
     * Share decode's pooled IO thread), INSIDE [lock] — safe only because [tryClaimForScan]'s
     * `onSuperseded` contract requires a non-blocking callback (verified for
     * the real production caller: a single
     * [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder.cancel]
     * `AtomicBoolean.set` call — see [lock] KDoc). The VM caller does not
     * dispatch this to a background thread on the callback's account alone.
     *
     * @return an opaque token identifying this assay attempt, passed back to
     *   [assayFinished] — guards against a stale finish call from a
     *   superseded assay generation clearing a NEWER assay's entry (mirrors
     *   the VM's own `AssayGeneration` compare-and-clear discipline).
     */
    fun assayStarted(songId: Long): AssayToken = synchronized(lock) {
        val attemptId = nextAttemptId++
        assayEntries.add(songId to attemptId)
        abandonCallbacks.remove(songId)?.invoke()
        AssayToken(songId, attemptId)
    }

    /**
     * Assay-side completion — called from
     * [com.voxmachinaaudio.player.audio.assay.runAssayDecodeCore]'s
     * `try`/`finally` (class KDoc), which the Charta's and the Share
     * card's decodes both run through, guaranteeing this fires on
     * every exit path including a thrown decode exception. Removes ONLY the
     * attempt [token] names; a second live attempt (the same song or another) is
     * never cleared by it, and a token whose attempt is already gone is a no-op.
     */
    fun assayFinished(token: AssayToken): Unit = synchronized(lock) {
        assayEntries.remove(token.songId to token.attemptId)
        Unit
    }

    /** Opaque per-assay-attempt token from [assayStarted]. `@ConsistentCopyVisibility`
     *  keeps the generated `copy()` at the same `internal` visibility as the
     *  primary constructor (Kotlin would otherwise warn that `copy()` stays
     *  publicly exposed despite the constructor itself being internal). */
    @ConsistentCopyVisibility
    data class AssayToken internal constructor(internal val songId: Long, internal val attemptId: Long)
}
