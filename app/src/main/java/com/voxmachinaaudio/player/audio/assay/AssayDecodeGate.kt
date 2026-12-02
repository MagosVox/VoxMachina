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

package com.voxmachinaaudio.player.audio.assay

import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger

/**
 * Resource-bound concurrent-decode cap.
 *
 * **What this actually guarantees:** at most **one** assay decode is ever
 * *active* — where "active" means holding an open FD / native decoder
 * handle / doing decode work — among the decodes that share one gate. In
 * production that is [shared], the one process-wide instance the Charta's
 * decode ([com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel]) and
 * the Share card's decode ([com.voxmachinaaudio.player.share.ShareWitnessCraft])
 * both pass, so the bound holds across
 * view models and across the Share craft that outlives them. A
 * superseded decode attempt (one whose generation is no longer the live one
 * by the time it would become active) bails at [acquire] **before** any FD
 * is opened, consuming nothing beyond the parked stack of the thread that
 * called [acquire].
 *
 * **What this does NOT guarantee (a correction of the prior "single-
 * flight cap" framing):** the prior generation-counter machinery in
 * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel] bounds
 * which generation's *result* is ever published — it does not bound how many
 * decode *threads* can be transiently alive, each holding an open FD and
 * native decoder handle, during the ~80ms slice + up to 500ms
 * `stopAndJoin` teardown window of a rapid dismiss/skip/re-summon sequence.
 * This gate closes that gap: it bounds the **resource** (FD + native
 * handle), not merely the **result**.
 *
 * **Mechanism — single-permit semaphore, not a dedicated worker thread.**
 * A `Semaphore(1)` guards entry to the resource-holding section of
 * [AssayDecodeDriver.run]. The Charta's decode still spawns one thread per
 * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.triggerAssay]
 * call (unchanged from the prior design — cheap, stack-only, no FD/handle
 * until the permit is held), and the Share card's decode runs on a pooled IO
 * thread of its own coroutine; either way only the permit-holder ever opens a
 * pipeline. This was chosen over a single dedicated worker thread /
 * single-thread-executor because it required no restructuring of
 * [AssayDecodeDriver]'s cancel-and-quiesce lifecycle or
 * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel]'s existing
 * per-generation `Thread` + `cancel()` plumbing — the semaphore drops in at
 * exactly the one call site ([AssayDecodeDriver.openPipeline]'s call point)
 * that actually needs bounding.
 *
 * **The main thread never blocks on this gate.** [acquire] is only ever
 * called from a background thread inside [AssayDecodeDriver.run] (the
 * Charta's own assay thread, or the Share decode's pooled IO thread) — never
 * from [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.triggerAssay]
 * itself, which only starts the thread and returns. A parked permit-waiter
 * blocks its own background thread, not the caller of `triggerAssay()`.
 *
 * **Stub-free test surface.** [activePermits] is a real counter incremented
 * exactly when a permit is acquired and decremented exactly when released —
 * production code increments/decrements it at the same call sites that
 * guard the FD-opening section, so a test driving real [acquire]/[release]
 * calls (no mirror, no mock) observes the true resource bound directly.
 */
internal class AssayDecodeGate {

    companion object {
        /**
         * THE process-wide production gate (as [com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker.shared]):
         * every production [AssayDecodeDriver] is handed this one instance, so at most one assay decode is active in the
         * process. Lazily built; tests remain free to construct their own gate for isolation.
         */
        val shared: AssayDecodeGate by lazy { AssayDecodeGate() }
    }

    private val semaphore = Semaphore(1)

    private val active = AtomicInteger(0)

    /** Number of decode attempts currently holding the single permit — 0 or
     *  1 by construction, exposed for stub-free assertion in tests that
     *  drive this real gate (not a mirror). */
    val activePermits: Int
        get() = active.get()

    /**
     * Acquire the single decode permit, blocking the calling (background
     * decode) thread until it is available. Returns an [AssayDecodePermit]
     * that MUST be released via [AssayDecodePermit.release] in a `finally`
     * block by the caller — see [AssayDecodeDriver.run] for the only call
     * site.
     *
     * Never call this from the main thread — it can block for as long as
     * the previous decode's cancel-and-quiesce teardown takes (bounded by
     * [com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline.Pipeline.stopAndJoin]'s
     * own 500ms internal bound), which would risk an ANR.
     */
    fun acquire(): AssayDecodePermit {
        semaphore.acquire()
        active.incrementAndGet()
        return AssayDecodePermit(this)
    }

    internal fun release() {
        active.decrementAndGet()
        semaphore.release()
    }
}

/**
 * A held permit from [AssayDecodeGate.acquire]. Release exactly once, from
 * a `finally` block, regardless of whether the guarded section opened an FD,
 * bailed early as superseded, or threw.
 */
internal class AssayDecodePermit internal constructor(private val gate: AssayDecodeGate) {
    private val released = java.util.concurrent.atomic.AtomicBoolean(false)

    fun release() {
        if (released.compareAndSet(false, true)) {
            gate.release()
        }
    }
}
