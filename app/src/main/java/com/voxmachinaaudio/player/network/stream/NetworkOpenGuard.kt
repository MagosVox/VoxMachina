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

package com.voxmachinaaudio.player.network.stream

/**
 * Supersession cancellation hook for blocking [NetworkInputStream.open] calls.
 *
 * **Problem:** `NetworkInputStream.open()` blocks in `OkHttp.Call.execute()`.
 * `Job.cancel()` never interrupts a blocking `execute()` — the builder trees that
 * call open() have no Kotlin suspension points, so a superseding skip could not
 * stop an in-flight network open; the superseded lane held its connection slot
 * (and, where lanes serialized, the user's own wait) for the full connect/read
 * timeout.
 *
 * **Mechanism:** the lane that launches a supersedable job creates one guard per
 * launch, closure-captures it, and threads it BY PARAMETER to every open in that
 * launch's body ([NetworkInputStream.open] registers the `Call` here immediately
 * before `execute()`). The lane's supersede/teardown site retains the guard in a
 * field and calls [cancel], which cancels every registered in-flight call
 * (unblocking `execute()` with an `IOException`) and latches, so a call
 * registered after a racing cancel is cancelled on registration — the same
 * assign-then-recheck idiom as `NetworkInputStream.pendingCall` and the same
 * retained-Call supersession pattern as `PlaybackService.artFetchCall`
 * now available to every open lane.
 *
 * **Threading discipline:** the guard MUST reach the open sites as a
 * closure-captured local / explicit parameter, never via a shared mutable field
 * read inside the launch body — a supersede reassigns lane fields while the
 * superseded body (uncancellable, mid-block) is still running, so a field read
 * hands the OLD body the NEW launch's guard. The QEB start-track lane
 * (`startTrackGuard`) is the template.
 *
 * **Multi-call registry:** registrations accumulate in a
 * set and [disarm] removes only the specific call it is given. A single-slot
 * holder let one body's registration/disarm silently erase another's (stranding
 * the survivor uncancellable); the set makes any residual cross-body
 * registration harmless — the stray call simply gets cancelled with the guard
 * it landed on.
 *
 * **Covered phases:** `Call.cancel()`
 * closes the underlying socket, which unblocks TCP connect, TLS handshake,
 * request write, and header wait. It does NOT unblock DNS resolution — neither
 * the SSRF guard's `InetAddress.getByName` (which runs BEFORE registration) nor
 * OkHttp's internal route-selection lookup (registered but not
 * cancel-interruptible; square/okhttp #2278/#95). Accepted residual: the
 * primary cohort's stream URLs are IP-literal from the SSDP LOCATION header,
 * where getByName is a synchronous parse, not a network round-trip.
 *
 * **Scope:** the guard covers ONLY in-flight `execute()` windows.
 * [NetworkInputStream.open] disarms each call the moment its `execute()`
 * returns, so a later [cancel] never reaches an adopted stream's call —
 * post-open lifecycle belongs exclusively to [NetworkInputStream.close] (which
 * cancels its own `pendingCall`). This keeps supersession from injecting
 * reconnect churn into an already-adopted session's teardown.
 *
 * **Quiet-supersede contract:** [isCancelled] is the lane's signal
 * that a failed open was ITS OWN supersession, not a real network fault. Wired
 * failure arms MUST check it before dispatching any user-visible error — a skip
 * the user chose must never mint an error-inbox entry.
 *
 * **Reuse rule:** one guard per launched job. [cancel] latches permanently —
 * a superseded lane must create a fresh guard for its next launch. Sequential
 * opens within the same job share the job's guard (each registers, executes,
 * disarms in turn).
 *
 * **Post-open closeable extension.**
 * [onCallCreated]/[disarm] cover ONLY the in-flight `execute()` window, by design
 * (see "Scope" above) — [NetworkInputStream.open] disarms the instant `execute()`
 * returns, handing post-open lifecycle to [NetworkInputStream.close]. But a caller
 * that does MORE blocking I/O against the opened stream immediately after `open()`
 * returns (e.g. [com.voxmachinaaudio.player.audio.dsd.HttpDsdByteSource.openAndPosition]'s
 * forward self-witness read) has a second blocking phase this guard's `Call`
 * registry does not reach: a stalled server + a user skip during that phase would
 * find nothing to cancel, `Job.cancel()` cannot interrupt a blocking
 * `InputStream.read()`, and no production call site closed the stream during that
 * window — reintroducing the exact connection-slot-held pathology [onCallCreated]/
 * [cancel] were built to eliminate for `open()` itself, just one phase later.
 * [registerCloseable]/[unregisterCloseable] extend this SAME guard's supersede
 * signal past `open()` return, for exactly that one bounded phase: a caller
 * registers the opened [java.io.Closeable] (a `NetworkInputStream` IS one — it
 * extends [java.io.InputStream]) immediately after `open()` succeeds, does its
 * extra blocking read, then unregisters (mirrors [disarm]'s "done, stop watching
 * me" discipline). [cancel] closes every registered closeable exactly as it
 * cancels every registered `Call` — same lock, same latch, same one-shot registry
 * shape — so a supersede reaches BOTH phases of a caller that opts into this
 * extension, with no new mechanism invented.
 */
class NetworkOpenGuard {

    @Volatile
    private var cancelled = false

    private val lock = Any()
    private val calls = mutableListOf<okhttp3.Call>()
    private val closeables = mutableListOf<AutoCloseable>()

    /**
     * True once [cancel] has run. Doubles as the quiet-supersede signal: a wired
     * lane whose open fails while this is true was superseded by its own user's
     * action and must not surface an error.
     */
    val isCancelled: Boolean
        get() = cancelled

    /**
     * Register an in-flight call. Called by [NetworkInputStream.open] between
     * `newCall` and `execute()`. If a supersede already latched this guard, the
     * call is cancelled immediately so the imminent `execute()` aborts fast.
     */
    fun onCallCreated(call: okhttp3.Call) {
        val cancelNow = synchronized(lock) {
            if (!cancelled) calls.add(call)
            cancelled
        }
        if (cancelNow) {
            call.cancel()
        }
    }

    /**
     * Supersede/teardown entry: latch, and cancel every registered in-flight
     * call. Idempotent. Never called from an opening thread — supersede sites only.
     */
    fun cancel() {
        val toCancel: List<okhttp3.Call>
        val toClose: List<AutoCloseable>
        synchronized(lock) {
            cancelled = true
            toCancel = calls.toList()
            calls.clear()
            toClose = closeables.toList()
            closeables.clear()
        }
        toCancel.forEach { call -> runCatching { call.cancel() } }
        toClose.forEach { closeable -> runCatching { closeable.close() } }
    }

    /**
     * Drop ONE registered call WITHOUT latching — identity-checked, so one
     * body's disarm can never erase another body's registration. Called by
     * [NetworkInputStream.open] once that call's `execute()` returns (success
     * or failure) — from that point the response lifecycle is owned by the
     * returned stream (or already released on failure), and a late supersede
     * [cancel] must not reach it.
     */
    fun disarm(call: okhttp3.Call) {
        synchronized(lock) {
            calls.remove(call)
        }
    }

    /**
     * Register a post-open [AutoCloseable] whose [AutoCloseable.close] should run
     * if this guard latches WHILE the resource is in a second blocking phase this
     * guard's `Call` registry does not otherwise cover — see class KDoc "Post-open
     * closeable extension." If a supersede already latched this guard before
     * registration, the closeable is closed immediately (mirrors [onCallCreated]'s
     * "already cancelled — abort fast" race handling).
     */
    fun registerCloseable(closeable: AutoCloseable) {
        val closeNow = synchronized(lock) {
            if (!cancelled) closeables.add(closeable)
            cancelled
        }
        if (closeNow) {
            runCatching { closeable.close() }
        }
    }

    /**
     * Drop ONE registered closeable WITHOUT latching — identity-checked sibling of
     * [disarm]. Called once the caller's extra post-open blocking phase completes
     * (success, typed failure, or witnessed refusal) — from that point the
     * resource's lifecycle is owned by its normal caller-side close path, and a
     * later supersede [cancel] must not reach it a second time.
     */
    fun unregisterCloseable(closeable: AutoCloseable) {
        synchronized(lock) {
            closeables.remove(closeable)
        }
    }
}
