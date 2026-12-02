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

package com.voxmachinaaudio.player.engine.usb

import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * The AC-control thread.
 *
 * Owns the single dedicated **named daemon** thread every Audio Control (AC) interface
 * claim→transfer→release bracket is confined to. The thread itself IS the mutual
 * exclusion — there is no lock object to acquire from an incompatible context, so
 * neither of the two failure modes that killed the earlier lock-based designs
 * (Main-thread ANR from a blocking acquire; `IllegalMonitorStateException` from a
 * cross-thread `unlock()` after a coroutine suspension) can arise.
 *
 * Mirrors the shipped precedent [com.voxmachinaaudio.player.data.saf
 * .MountWitnessCoordinator]'s `probeDispatcher` — a named daemon single-thread executor,
 * so the thread never blocks JVM exit.
 *
 * **Extracted as a standalone, Android-framework-dependency-free component** (only
 * [android.util.Log], which returns defaults harmlessly under unit-test
 * `isReturnDefaultValues = true`) so it is directly JVM-testable without constructing the
 * full [UsbConnectionManager] object graph (which requires a live `Context`/`UsbManager`).
 * [UsbConnectionManager] owns exactly one instance, constructed at init — i.e. before the
 * first scan-time claim ever runs — and forwards [runOnAc] / [acDispatcher] / [shutdown]
 * to it (composition, not duplication).
 */
internal class AcControlThread(
    threadName: String = "vox-ac-control",
) : AcFunnel {

    private companion object {
        private const val TAG = "AcControlThread"
    }

    private val acExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, threadName).apply { isDaemon = true }
    }

    /**
     * Plain, **non-`suspend`** blocking funnel onto [acExecutor] — the session-config
     * family's access surface (SET_CUR, clock selector, clock readback, clock-validity
     * poll, provisional rate probe, descriptor-scan rate-range query, HVC
     * range-classification). `runOnAc` deliberately stays a plain blocking call — NEVER
     * `suspend`, NEVER cooperatively cancellable via `runInterruptible` /
     * `suspendCancellableCoroutine` — because propagating suspension into the session
     * builder call graph re-arms the R8 dexer tripwire
     * (`SessionCreationDispatcher.kt:1531`). The HVC family instead uses
     * [acDispatcher] (`withContext`), which suspends without touching this signature.
     *
     * **tc.Th5** (`Doctrine/threading_charter.md` §IV item 4 — multi-thread surfaces
     * serialize; the tc.Th5 binding itself is declared per §IV item 1): every AC
     * claim→transfer→release bracket funnels through here or
     * [acDispatcher] — no other path may call `claimInterface(force=true)` on the AC
     * interface (sole exception: the AS-interface claim at
     * `PacedStreamingSession.kt:3771`, which is never AC and never routed here).
     *
     * **Misuse guard — NEVER call from a `suspend fun` reachable from Main.** Use
     * [acDispatcher] there instead. Blocking on `future.get()` from a Main-launched
     * suspend context is the exact ANR that killed the earlier naive-blocking-lock
     * design — `runOnAc` does not structurally prevent this
     * misuse; every call site is a
     * plain `fun` already running off Main (IO-pool coroutine, or the pacing thread).
     *
     * **Per-call-site timeout.** [timeoutMs] MUST be pinned to at least the wrapped
     * operation's own worst-case bound (e.g. 1000 ms × selector-count for
     * `ClockSelectorHelper`, 1000 ms for `SetCurHelper`, 250 ms for
     * `ClockReadbackHelper`, ≤500 ms + margin for the clock-validity poll) — never a
     * shorter shared constant. A `get()` shorter than the wrapped op would spuriously
     * fail while the AC thread keeps running the task, queueing the next submission
     * behind it.
     *
     * **Teardown-safe.** On [RejectedExecutionException] (the executor has
     * already been [shutdown]) OR [TimeoutException], returns [onUnavailable] — the SAME
     * claim-failed shape a raw `claimInterface` returns today — rather than propagating.
     * [PlaybackEngine.shutdown] calls `usbConnectionManager.shutdown()` three steps
     * before `cancelSessionCreationJob()` (no join in between), so an in-flight session
     * claim can be submitted after this thread has already been shut down; without this
     * catch it would surface as a user/diagnostic-visible `"Session creation failed"`
     * where today it is a silent benign teardown no-op.
     *
     * On [ExecutionException] (an exception thrown by [block] itself), the cause is
     * unwrapped and rethrown so real errors surface to the caller exactly as if [block]
     * had run inline.
     */
    fun <T> runOnAc(timeoutMs: Long, onUnavailable: () -> T, block: () -> T): T {
        val future = try {
            acExecutor.submit(block)
        } catch (e: RejectedExecutionException) {
            Log.d(TAG, "runOnAc: rejected (executor shut down) — teardown no-op")
            return onUnavailable()
        }
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            Log.w(TAG, "runOnAc: timed out after ${timeoutMs}ms")
            onUnavailable()
        } catch (e: RejectedExecutionException) {
            Log.d(TAG, "runOnAc: rejected during wait (executor shut down) — teardown no-op")
            onUnavailable()
        } catch (e: ExecutionException) {
            throw (e.cause ?: e)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            Log.w(TAG, "runOnAc: interrupted while waiting")
            onUnavailable()
        }
    }

    /** [AcFunnel] conformance — forwards to [runOnAc]. */
    override fun <T> run(timeoutMs: Long, onUnavailable: () -> T, block: () -> T): T =
        runOnAc(timeoutMs, onUnavailable, block)

    /**
     * Coroutine-suspending access surface onto [acExecutor] — the HVC family's entry
     * point (`withContext(acDispatcher) { ... }` around the whole
     * `dispatchHvcSetCurLocked` body, PlaybackService). Suspending here keeps Main live
     * while a contending session-config claim is in flight (no ANR); holding the
     * coroutine [kotlinx.coroutines.sync.Mutex] `hvcDispatchMutex` across this hop is
     * safe (coroutine-Mutex ownership is coroutine-scoped, not thread-owned — no
     * `IllegalMonitorStateException` hazard).
     */
    val acDispatcher: CoroutineDispatcher = acExecutor.asCoroutineDispatcher()

    /** Shuts the AC-control thread down. Any [runOnAc] submitted after this point sees
     *  [RejectedExecutionException] and resolves to [onUnavailable]. */
    fun shutdown() {
        acExecutor.shutdown()
    }
}
