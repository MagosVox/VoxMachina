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

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.util.Log
import com.voxmachinaaudio.player.audio.ClockReadbackHelper
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.UsbIsoMath
import com.voxmachinaaudio.player.audio.device.DeviceQuirkProfile
import com.voxmachinaaudio.player.audio.hvc.ControlPresence
import com.voxmachinaaudio.player.engine.usb.AcFunnel

/**
 * Injectable USB IO for the `CS_CLOCK_VALID_CONTROL` poll.
 * Reuses the [com.voxmachinaaudio.player.audio.hvc.HvcClassifier] idiom
 * verbatim: production code wires these five lambdas to the real
 * [UsbDeviceConnection]/[UsbDevice]/[Thread.sleep]/[System.currentTimeMillis] via [from] (a
 * transparent pass-through, no transformation of any argument); tests construct
 * [Uac2ClockPollIo] directly with scripted fakes, driving
 * [Uac2StreamConfigurator.pollClockValidity] on pure JVM without a live USB connection
 * (FR-1). [nowFn] exists so the loop's wall-clock bound ([pollClockValidity]'s primary
 * exit condition) can be driven by a fake clock in tests without burning real time, while
 * still being wall-clock-bounded in production (the loop bound MUST
 * be real elapsed time, not an iteration count, or a slow-answering device can block far
 * past the declared budget).
 */
internal data class Uac2ClockPollIo(
    /** Matches [UsbDeviceConnection.controlTransfer]: (requestType, request, value, index, buffer, length, timeout) -> Int. */
    val controlTransferFn: (Int, Int, Int, Int, ByteArray, Int, Int) -> Int,
    /** Claims the AC interface before polling; receives (interfaceId, force) and returns success. */
    val claimInterfaceFn: (Int, Boolean) -> Boolean,
    /** Releases the AC interface after polling; receives interfaceId. */
    val releaseInterfaceFn: (Int) -> Unit,
    /** The inter-poll settle delay. Prod-wired to [Thread.sleep]; fakes make timeout cells instant. */
    val sleepFn: (Long) -> Unit,
    /** Wall-clock reader for the poll's budget bound. Prod-wired to [System.currentTimeMillis];
     *  fakes drive a synthetic clock so timeout cells terminate deterministically and instantly. */
    val nowFn: () -> Long,
) {
    companion object {
        /**
         * Production factory — wires all five callbacks to the real [connection]/[device],
         * [Thread.sleep], and [System.currentTimeMillis]. Mirrors
         * [com.voxmachinaaudio.player.audio.hvc.HvcClassifier.from] exactly: interface
         * lookup by id, then claim/release on the real connection, no argument
         * transformation anywhere.
         */
        fun from(device: UsbDevice, connection: UsbDeviceConnection): Uac2ClockPollIo = Uac2ClockPollIo(
            controlTransferFn = { rt, req, v, idx, buf, len, to ->
                connection.controlTransfer(rt, req, v, idx, buf, len, to)
            },
            claimInterfaceFn = { ifaceId, force ->
                val iface = (0 until device.interfaceCount)
                    .map { device.getInterface(it) }
                    .firstOrNull { it.id == ifaceId }
                if (iface != null) connection.claimInterface(iface, force) else false
            },
            releaseInterfaceFn = { ifaceId ->
                val iface = (0 until device.interfaceCount)
                    .map { device.getInterface(it) }
                    .firstOrNull { it.id == ifaceId }
                if (iface != null) connection.releaseInterface(iface)
            },
            sleepFn = { ms -> Thread.sleep(ms) },
            nowFn = { System.currentTimeMillis() },
        )
    }
}

/**
 * Version-pure UAC2 Clock Source configurator.
 *
 * Configures the UAC2 clock BEFORE `sink.open()` (the SET_INTERFACE pivot): the
 * `clockSourceId>=0 && acInterfaceNumber>=0` SET_CUR `when` block, the REQUIRED/STALL
 * guards, post-SET_CUR stabilization delay, clock readback, and clock-valid poll.
 * The transfers, throws and order are fixed; T5 proves outcome-identity.
 *
 * The UAC1 arms do NOT live here — they are in [Uac1StreamConfigurator]. There is **zero**
 * version-conditional (`isUac1`) logic in this file (grep-checkable): only [PacedStreamingSession]
 * branches on version, and it calls this configurator only on the `!profile.isUac1` path.
 *
 * Every shared field the session records (setCurSucceeded → succeeded, setCurResultCode →
 * resultCode, clockReadbackRateHz, clockValidPollResult, clockValidPollElapsedMs,
 * selectorControlsIssued, selectorControlsFailed) becomes a field of the returned
 * [Uac2SetCurOutcome]; every input it read becomes a parameter.
 */
object Uac2StreamConfigurator {

    private const val TAG = "PacedSession"

    /** `CS_CLOCK_VALID_CONTROL` poll envelope. */
    private const val CLOCK_VALID_POLL_BUDGET_MS = 500L
    private const val CLOCK_VALID_POLL_INTERVAL_MS = 25L

    /**
     * Contention margin added to EVERY
     * pre-open [AcFunnel.run] timeout in this file, on top of each op's own worst-case
     * execution bound. Derivation: one worst-case HVC bracket ≈ 2×250 ms transfers (L+R)
     * + claim/release ≈ 600 ms, plus ≈300 ms of claim/release/dispatch slack ⇒ 900 ms.
     *
     * Cross-family contention on the AC-control thread is bounded to AT MOST
     * one HVC bracket — `hvcDispatchMutex` (`PlaybackService.kt`) encloses
     * `withContext(acDispatcher)`, so only one HVC task is ever queued at a time. Because the
     * contention is bounded, a timeout of own-worst-case + one bracket + margin ABSORBS the
     * head-of-line wait instead of spuriously timing out — this is what cures the
     * regression: a rate-changing track boundary's HVC volume resync landing on the
     * AC thread ahead of this session's own pre-open submissions would otherwise starve them into
     * `onUnavailable`.
     *
     * **Regression tripwire:** this sizing is sound ONLY while contention stays
     * bounded to ≤1 HVC bracket, which rests on THREE preconditions: (1)
     * `hvcDispatchMutex` enclosing `withContext(acDispatcher)`
     * (`PlaybackService.kt`); (2) cross-session single-flight `join()`
     * (`SessionCreationDispatcher.kt`, ~:1755) — since `runOnAc` is non-cancellable, only the
     * explicit join stops two sessions' pre-open calls from co-queuing; (3) scan/session
     * mutual exclusion (`UsbConnectionManager.kt`, ~:547) — scan awaits teardown, so
     * `HvcClassifier.validateVolumeRange`'s scan-time claim never overlaps a session's
     * pre-open. A change to ANY of the three silently ungrounds this constant — re-verify
     * this bound before touching any of them.
     *
     * `internal` (not `private`): the provisional pre-session SET_CUR probe at
     * `SessionCreationDispatcher.kt:1561` is the FIFTH pre-open AC-funnel site on the same
     * production session-open path and must
     * add the same margin — one shared source of truth, no duplicated literal.
     */
    internal const val AC_FUNNEL_CONTENTION_MARGIN_MS = 900L

    /**
     * Returns true when a failing selector SET_CUR should cause session abort.
     * Mirrors [PacedStreamingSession.Companion.shouldAbortOnSelectorFailure]:
     * REQUIRED → abort. OPTIONAL → continue. SKIP → never reached in production.
     */
    internal fun shouldAbortOnSelectorFailure(
        setCurBehavior: com.voxmachinaaudio.player.audio.device.SetCurBehavior,
    ): Boolean = setCurBehavior == com.voxmachinaaudio.player.audio.device.SetCurBehavior.REQUIRED

    // --- Pure outcome-decision predicates ---
    // T5 (outcome-identity net) asserts these reproduce the exact conditions.

    /** `setCurSucceeded = setCurResultCode >= 0`. */
    internal fun setCurSucceededFor(setCurResultCode: Int): Boolean = setCurResultCode >= 0

    /** REQUIRED behavior + SET_CUR not succeeded → abort. */
    internal fun shouldThrowRequired(
        setCurBehavior: com.voxmachinaaudio.player.audio.device.SetCurBehavior,
        setCurSucceeded: Boolean,
    ): Boolean = setCurBehavior == com.voxmachinaaudio.player.audio.device.SetCurBehavior.REQUIRED &&
        !setCurSucceeded

    /**
     * Fallback-path STALL on a rate change → abort.
     *
     * **Staleness caveat:** the tolerance arm's
     * premise — "session at scan baseline ⟹ device already clocked there" — is FALSE after
     * an intervening cross-rate session (`scanBaselineRateHz` is frozen at scan completion,
     * never updated per-session). Tolerated because the SET_CUR transfer is still issued
     * unconditionally on this path (only STALL-*tolerance* misjudges, never rate selection),
     * and the failure cohort — a fallback-path device that accepts SET_CUR at rate M then
     * STALLs at baseline N — is not field-evidenced. `scanBaselineRateHz` on this path is
     * **STALL-TOLERANCE ONLY, never rate selection**.
     *
     * **Watch condition:** a field report of a UAC2 fallback-path STALL-at-baseline after a
     * cross-rate session triggers the `lastProgrammedRateHz` STALL-tolerance witness build
     * (+ parameter rename + GET_CUR-on-tolerated-STALL tighten).
     */
    internal fun shouldThrowFallbackStall(
        clockRangeQuerySucceeded: Boolean,
        setCurSucceeded: Boolean,
        setCurResultCode: Int,
        requestedRateHz: Int,
        scanBaselineRateHz: Int,
    ): Boolean = !clockRangeQuerySucceeded && !setCurSucceeded && setCurResultCode < 0 &&
        requestedRateHz != scanBaselineRateHz

    /** A non-null clock readback that disagrees with the request → abort. */
    internal fun isClockReadbackMismatch(
        clockReadbackRateHz: Int?,
        requestedRateHz: Int,
    ): Boolean = clockReadbackRateHz != null && clockReadbackRateHz != requestedRateHz

    /**
     * Entry precondition for the clock-valid poll, extracted for testability
     * (`setCurSucceeded && clockSourceId >= 0 &&
     * setCurBehavior != SKIP`). SKIP devices, a failed SET_CUR, or an unresolved clock
     * source id never reach the poll at all — checked BEFORE the descriptor-presence
     * gate inside [pollClockValidity].
     */
    internal fun shouldPollClockValidity(
        setCurSucceeded: Boolean,
        clockSourceId: Int,
        setCurBehavior: com.voxmachinaaudio.player.audio.device.SetCurBehavior,
    ): Boolean = setCurSucceeded && clockSourceId >= 0 &&
        setCurBehavior != com.voxmachinaaudio.player.audio.device.SetCurBehavior.SKIP

    /**
     * The `CS_CLOCK_VALID_CONTROL` poll as a pure
     * function over injected IO ([Uac2ClockPollIo]). Descriptor-gated, bounded,
     * non-fatal; explicit assignment on every exit (no reliance on a caller-supplied
     * default).
     *
     * **Invariant table:**
     * 1. **Explicit assignment on every exit** — every return statement names a
     *    [ClockValidPollResult] value; nothing falls through to a caller-supplied default.
     * 2. **Absent-path zero cost** — [present] `== false` returns [ClockValidPollResult.UNSUPPORTED]
     *    before any `controlTransfer`/claim/release call is made.
     * 3. **Wall-clock bounded** — the present-path poll loop's PRIMARY exit condition is
     *    real elapsed time (`io.nowFn() - start < CLOCK_VALID_POLL_BUDGET_MS`), so the poll
     *    can never block past [CLOCK_VALID_POLL_BUDGET_MS] of wall-clock regardless of how
     *    slowly the device answers each `controlTransfer` (a device parked near its 250 ms
     *    per-call timeout still bounds total blocking time to the budget, not to a fixed
     *    iteration count).
     * 4. **Non-fatal in every branch** — STALL, zero-length, and budget exhaustion are all
     *    ordinary poll outcomes; nothing here throws.
     * 5. **Claim/release paired 1:1** — `releaseInterfaceFn` runs in `finally` on the present
     *    path only (exactly once per successful claim), never on the absent path or a failed
     *    claim (nothing was claimed).
     *
     * **Entry gate:** [present] `== false` returns [ClockValidPollResult.UNSUPPORTED]
     * immediately — BEFORE [Uac2ClockPollIo.claimInterfaceFn] is ever called. An absent
     * descriptor control costs zero `controlTransfer`/claim/release calls.
     *
     * **Present path:** polls within a genuine wall-clock envelope —
     * [CLOCK_VALID_POLL_BUDGET_MS] of real elapsed time (read via [Uac2ClockPollIo.nowFn]),
     * sleeping [CLOCK_VALID_POLL_INTERVAL_MS] between attempts (via [Uac2ClockPollIo.sleepFn]).
     * This is an elapsed wall-clock guard —
     * NOT an iteration count, so a slow-answering device (one that
     * blocks near its 250 ms `controlTransfer` timeout every call) still exits at the
     * declared budget rather than silently growing to budget × (250 ms / interval). A fake
     * clock in tests drives timeout cells to termination deterministically and instantly,
     * without burning real wall-clock. Four exhaustive per-poll response
     * shapes, each a boolean flag (not an early exit, except `sawOne`):
     * - `result >= 1 && bValid bit set` → `sawOne` → break, [ClockValidPollResult.VALID].
     * - `result >= 1 && bValid bit clear` → `sawCleanZero` (a real "not locked" answer) →
     *   keep polling.
     * - `result < 0` (STALL) → `sawStall` → falls through to `sleepFn` (NO early
     *   `continue`, so the busy-spin guard holds even under a STALL-throughout
     *   device).
     * - `result == 0` (zero-length / uninformative, USB 2.0 §8.5.3 — NOT a STALL) →
     *   `sawUninformative` → keep polling.
     *
     * **Derivation on exit:** `VALID` iff `sawOne`; else `NOT_VALID` iff `sawCleanZero`
     * (a real answer outranks STALL/uninformative noise); else
     * [ClockValidPollResult.TIMED_OUT_UNKNOWN] — declared present, budget exhausted,
     * never a usable `bValid` reading. Lock state is genuinely unknown, not confirmed
     * either way.
     *
     * Non-fatal in all branches; `releaseInterfaceFn` runs in `finally` on the present
     * path only (paired 1:1 with the claim), never on the absent path (nothing was
     * claimed).
     */
    internal fun pollClockValidity(
        present: Boolean,
        clockSourceId: Int,
        acInterfaceNumber: Int,
        io: Uac2ClockPollIo,
    ): ClockValidPollResult {
        if (!present) return ClockValidPollResult.UNSUPPORTED

        if (!io.claimInterfaceFn(acInterfaceNumber, true)) {
            Log.w(TAG, "Clock valid poll: AC interface claim failed — not descriptor-absent, " +
                "the interface simply could not be claimed; treated as UNSUPPORTED (non-fatal)")
            return ClockValidPollResult.UNSUPPORTED
        }

        try {
            val data = ByteArray(1)
            val wValue = 0x0200  // CS_CLOCK_VALID_CONTROL=0x02, CN=0x00
            val wIndex = (clockSourceId shl 8) or (acInterfaceNumber and 0xFF)

            var sawOne = false
            var sawCleanZero = false
            var sawStall = false
            var sawUninformative = false

            // PRIMARY bound: real wall-clock, not an iteration count —
            // a device that blocks near its 250 ms controlTransfer timeout every call must
            // still be bounded by real elapsed time, or the worst-case block silently grows
            // from ~500ms to ~5.5s). The bound is an
            // elapsed wall-clock guard.
            val start = io.nowFn()
            // Defensive secondary cap only — guards against a misbehaving nowFn/sleepFn pair
            // (e.g. a fake clock that never advances) turning this into a true busy-spin.
            // Never the primary bound; sized generously above the wall-clock-bound iteration
            // count at today's constants so it never fires before the wall-clock check does.
            val maxIterations = (CLOCK_VALID_POLL_BUDGET_MS / CLOCK_VALID_POLL_INTERVAL_MS).toInt() * 4
            var iterations = 0
            while (io.nowFn() - start < CLOCK_VALID_POLL_BUDGET_MS && iterations < maxIterations) {
                val result = io.controlTransferFn(0xA1, 0x01, wValue, wIndex, data, data.size, 250)
                when {
                    result >= 1 && (data[0].toInt() and 0x01) == 1 -> sawOne = true
                    result >= 1 -> sawCleanZero = true
                    result < 0 -> sawStall = true // STALL — non-fatal, falls through to sleepFn below
                    else -> sawUninformative = true // zero-length: not a STALL, not a usable reading
                }
                if (sawOne) break
                io.sleepFn(CLOCK_VALID_POLL_INTERVAL_MS)
                iterations++
            }

            // Derivation over {sawOne, sawCleanZero, sawStall, sawUninformative}:
            // a real answer (sawOne/sawCleanZero) always outranks no-answer noise
            // (sawStall/sawUninformative). The final branch covers STALL-throughout,
            // uninformative-throughout, and any STALL+uninformative mix — never a dead cell.
            return when {
                sawOne -> ClockValidPollResult.VALID
                sawCleanZero -> ClockValidPollResult.NOT_VALID
                else -> ClockValidPollResult.TIMED_OUT_UNKNOWN // STALL-throughout, uninformative-throughout, or mix
            }
        } finally {
            io.releaseInterfaceFn(acInterfaceNumber)
        }
    }

    /**
     * UAC2 pre-open clock configuration. Runs before `sink.open()`.
     *
     * @throws IllegalStateException on REQUIRED selector failure, REQUIRED SET_CUR failure,
     *   fallback-path STALL on a rate change, or a confirmed clock-readback mismatch.
     */
    fun configurePreOpen(
        device: UsbDevice,
        connection: UsbDeviceConnection,
        profile: DescriptorProfile,
        spec: StreamSpec,
        quirkProfile: DeviceQuirkProfile,
        scanBaselineRateHz: Int,
        clockRangeQuerySucceeded: Boolean,
        postSetCurDelayOverrideMs: Long?,
        /**
         * Funnel every AC-interface claim bracket
         * this call issues (selector, SET_CUR, GET_CUR readback, clock-validity poll)
         * through [com.voxmachinaaudio.player.engine.usb.UsbConnectionManager
         * .runOnAc]. Defaults to [AcFunnel.PASSTHROUGH] (direct execution) so JVM tests
         * that call [configurePreOpen] directly keep compiling; production always
         * threads the real funnel down from [PacedStreamingSession].
         */
        runOnAc: AcFunnel = AcFunnel.PASSTHROUGH,
    ): Uac2SetCurOutcome {
        // Local mirrors of the PSS fields (written once via the outcome).
        var setCurSucceeded = false
        var setCurResultCode = 0
        var selectorControlsIssued = 0
        var selectorControlsFailed = 0
        var clockReadbackRateHz: Int? = null
        var clockValidPollResult: ClockValidPollResult = ClockValidPollResult.UNSUPPORTED
        var clockValidPollElapsedMs = 0L
        // Diagnostic truth — set true ONLY inside the SET_CUR funnel's
        // onUnavailable lambda; read once at the REQUIRED-throw site below to distinguish
        // AC-funnel unavailability from a genuine device reject. Single writer (the funnel
        // call), single reader downstream in the same function body — no cross-thread hazard.
        var setCurFunnelUnavailable = false

        // UAC2 SET_CUR — governed by device quirk profile.
        // Uses shared SetCurHelper (one routine for both session and engine probe).
        if (profile.clockSourceId >= 0 && profile.acInterfaceNumber >= 0) {
            when (quirkProfile.setCurBehavior) {
                com.voxmachinaaudio.player.audio.device.SetCurBehavior.REQUIRED,
                com.voxmachinaaudio.player.audio.device.SetCurBehavior.OPTIONAL -> {
                    // Step 1: Configure selector path before sample-rate SET_CUR.
                    // The selector SET_CUR activates the clock source that the
                    // sample-rate SET_CUR targets. Must run first.
                    if (profile.selectorControls.isNotEmpty()) {
                        val issuedOut = IntArray(1)
                        val failedOut = IntArray(1)
                        // Whole claim→transfer(s)→release
                        // bracket funneled. Timeout = own worst-case
                        // (1000ms × selectorCount) + AC_FUNNEL_CONTENTION_MARGIN_MS (one
                        // bounded HVC bracket + slack), so it covers the worst case under
                        // contention.
                        val selectorTimeoutMs = 1000L * profile.selectorControls.size.coerceAtLeast(1) +
                            AC_FUNNEL_CONTENTION_MARGIN_MS
                        // Diagnostic truth: distinguish AC-funnel
                        // unavailability (contention/timeout/teardown) from a genuine device
                        // reject, WITHOUT changing the shared AcFunnel.run signature (~9 call
                        // sites). onUnavailable fires ONLY when the funnel could not service
                        // the request (RejectedExecutionException / TimeoutException /
                        // InterruptedException — see AcControlThread.runOnAc) — never on a
                        // completed block, so this flag is race-free (single writer, read
                        // after runOnAc.run returns).
                        var selectorFunnelUnavailable = false
                        val selectorOk = runOnAc.run(
                            timeoutMs = selectorTimeoutMs,
                            onUnavailable = { selectorFunnelUnavailable = true; false },
                        ) {
                            com.voxmachinaaudio.player.audio.ClockSelectorHelper
                                .applyPath(
                                    device, connection,
                                    profile.selectorControls,
                                    profile.acInterfaceNumber,
                                    issuedOut, failedOut,
                                )
                        }
                        if (selectorFunnelUnavailable) {
                            // CROSS-THREAD READ: issuedOut/failedOut are written
                            // on the AC thread INSIDE the funneled block. They are safe to read
                            // only after a completed future.get() (happens-before) — on this
                            // branch the task may still be running past the timeout, so they
                            // are NEVER read here (torn-read avoidance without @Volatile).
                            if (shouldAbortOnSelectorFailure(quirkProfile.setCurBehavior)) {
                                throw IllegalStateException(
                                    "SET_CUR(CS_CLOCK_SELECTOR_CONTROL) unavailable — " +
                                    "AC-control-thread contention/timeout, NOT a device " +
                                    "rejection; REQUIRED behavior aborts pre-open"
                                )
                            } else {
                                Log.w(TAG, "SET_CUR(CS_CLOCK_SELECTOR_CONTROL) unavailable — " +
                                    "AC-control-thread contention/timeout, NOT a device " +
                                    "rejection; OPTIONAL behavior, continuing")
                            }
                        } else {
                            // Block completed (future.get() returned) — issuedOut/failedOut
                            // writes happen-before this read; safe.
                            selectorControlsIssued = issuedOut[0]
                            selectorControlsFailed = failedOut[0]
                            if (!selectorOk && shouldAbortOnSelectorFailure(quirkProfile.setCurBehavior)) {
                                throw IllegalStateException(
                                    "SET_CUR(CS_CLOCK_SELECTOR_CONTROL) failed — " +
                                    "REQUIRED behavior, rejected by device " +
                                    "(issued=$selectorControlsIssued failed=$selectorControlsFailed)"
                                )
                            } else if (!selectorOk) {
                                Log.w(TAG, "SET_CUR(CS_CLOCK_SELECTOR_CONTROL) failed — " +
                                    "OPTIONAL behavior, continuing " +
                                    "(issued=$selectorControlsIssued failed=$selectorControlsFailed)")
                            }
                        }
                    }

                    // Step 2: Issue sample-rate SET_CUR on the (now-selected) clock source.
                    // Whole claim→transfer→release
                    // bracket funneled. Timeout = own worst-case
                    // (1000ms) + AC_FUNNEL_CONTENTION_MARGIN_MS. onUnavailable = -1
                    // (setCurSucceededFor(-1) == false, same shape a raw STALL/claim
                    // failure produces today) and marks setCurFunnelUnavailable so the
                    // REQUIRED-throw site below can attribute correctly.
                    setCurResultCode = runOnAc.run(
                        timeoutMs = 1000L + AC_FUNNEL_CONTENTION_MARGIN_MS,
                        onUnavailable = { setCurFunnelUnavailable = true; -1 },
                    ) {
                        com.voxmachinaaudio.player.audio.SetCurHelper
                            .issueSetCurSampleRate(
                                device, connection,
                                profile.clockSourceId,
                                profile.acInterfaceNumber,
                                spec.sampleRateHz,
                            )
                    }
                    setCurSucceeded = setCurSucceededFor(setCurResultCode)
                }
                com.voxmachinaaudio.player.audio.device.SetCurBehavior.SKIP -> {
                    Log.i(TAG, "SET_CUR skipped — " +
                        "device profile: ${quirkProfile.displayName} " +
                        "setCurBehavior=SKIP")
                }
                else -> Log.w(TAG, "Unknown setCurBehavior=${quirkProfile.setCurBehavior} — treating as SKIP")
            }
        } else {
            Log.i(TAG, "SET_CUR skipped: clockSourceId=${profile.clockSourceId} " +
                "acInterfaceNumber=${profile.acInterfaceNumber}")
        }

        // REQUIRED enforcement.
        // Abort before wasting PLL settle time — if the device declared
        // SET_CUR is required and it failed, the session cannot operate.
        if (shouldThrowRequired(quirkProfile.setCurBehavior, setCurSucceeded)) {
            // Diagnostic truth: setCurResultCode itself is safe to read here
            // regardless of branch — it is the direct return value of runOnAc.run (happens-
            // before via future.get(), or the onUnavailable literal -1), not a shared
            // out-param write, so there is no torn-read hazard on this field either way.
            if (setCurFunnelUnavailable) {
                throw IllegalStateException(
                    "SET_CUR unavailable — AC-control-thread contention/timeout, NOT a " +
                    "device rejection; REQUIRED behavior aborts pre-open " +
                    "(rc=$setCurResultCode) at ${spec.sampleRateHz} Hz"
                )
            } else {
                // Kind marker so the humanizers' shared
                // summary names the truth (refused), not a downstream DAC.
                throw IllegalStateException(
                    "SET_CUR failed ${SetCurRefusalKind.TRANSFER_REFUSED.marker} — REQUIRED behavior, " +
                    "rejected by the USB device (rc=$setCurResultCode) at ${spec.sampleRateHz} Hz"
                )
            }
        }

        // Fallback-path STALL guard.
        // UAC2 allows fixed-frequency Clock Sources where SET_CUR is unsupported.
        // If the session is at the scan baseline rate, a STALL is harmless — the
        // device is already clocked there. Only abort when attempting a rate CHANGE
        // on an unverified fallback-path device.
        // CAVEAT: the "already clocked there" premise is
        // stale after an intervening cross-rate session — see shouldThrowFallbackStall KDoc
        // for the waiver, the STALL-tolerance-only role, and the watch condition.
        if (shouldThrowFallbackStall(clockRangeQuerySucceeded, setCurSucceeded, setCurResultCode,
                spec.sampleRateHz, scanBaselineRateHz)) {
            throw IllegalStateException(
                "SET_CUR failed ${SetCurRefusalKind.TRANSFER_REFUSED.marker} on fallback-path USB device " +
                "(rc=$setCurResultCode) — rate ${spec.sampleRateHz} Hz unverified " +
                "(baseline=$scanBaselineRateHz Hz)"
            )
        }

        // Post-SET_CUR stabilization delay — per device, not universal.
        // Rites of the Forge: user override takes precedence over quirk profile.
        val effectiveDelayMs = postSetCurDelayOverrideMs ?: quirkProfile.postSetCurDelayMs
        if (quirkProfile.setCurBehavior != com.voxmachinaaudio.player.audio.device.SetCurBehavior.SKIP &&
            effectiveDelayMs > 0L) {
            val source = if (postSetCurDelayOverrideMs != null) "user override" else quirkProfile.displayName
            Log.i(TAG, "Post-communion stabilization: ${effectiveDelayMs}ms ($source)")
            Thread.sleep(effectiveDelayMs)
        } else {
            Log.i(TAG, "Post-communion stabilization: none " +
                "(setCurBehavior=${quirkProfile.setCurBehavior} " +
                "effectiveDelay=${effectiveDelayMs}ms)")
        }

        // GET_CUR rate readback.
        // After PLL settle delay, read back the actual clock rate to verify
        // the device implemented the SET_CUR. A plausible mismatch = hard abort.
        // ABSENCE (null from a failed transfer, zero or negative, or above the Engine's rate ceiling —
        // UsbIsoMath.isInformativeReadback, the
        // plausibility rule applied on BOTH UAC paths) = device gave no report —
        // non-fatal, proceed; the implausible raw value is logged, never published.
        // DECLARED ASYMMETRY: UAC2 keeps ONE readback,
        // no re-read series — the reason is that no loop runs inside the AC funnel.
        // pollClockValidity, which follows, is a clock-valid signal UAC1 lacks but NOT
        // the series' equivalent: the fatal mismatch below precedes it.
        // ClockReadbackHelper is called exactly once in this file
        // (source-grep pinned). UAC2 does not populate the SetCurWitness record and
        // measures no transfer elapsed time, so its throw sites can mark only
        // `[refused]` or `[reported-different-rate]`; what "refused" covers, and that a UAC2
        // SET_CUR timeout reads as it, is stated once at `SetCurRefusalKind.TRANSFER_REFUSED`.
        if (setCurSucceeded && profile.clockSourceId >= 0
            && quirkProfile.clockReadbackSupport ==
                com.voxmachinaaudio.player.audio.device.ClockReadbackSupport.PROBE) {
            // Whole claim→transfer→release bracket
            // funneled. Timeout = own worst-case (250ms, previously
            // zero-slack — a spurious timeout here silently skips rate verification,
            // a quiet-garble path) + AC_FUNNEL_CONTENTION_MARGIN_MS.
            // onUnavailable = null (same "device does not support GET_CUR" non-fatal shape
            // a raw claim/STALL failure produces today).
            val rawReadbackHz: Int? = runOnAc.run(
                timeoutMs = 250L + AC_FUNNEL_CONTENTION_MARGIN_MS,
                onUnavailable = { null },
            ) {
                ClockReadbackHelper.readCurrentRate(
                    device, connection, profile.clockSourceId, profile.acInterfaceNumber,
                )
            }
            clockReadbackRateHz = rawReadbackHz?.takeIf { UsbIsoMath.isInformativeReadback(it) }
            if (rawReadbackHz != null && clockReadbackRateHz == null) {
                Log.w(TAG, "Clock readback: implausible value $rawReadbackHz Hz (zero, negative, or above " +
                    "${UsbIsoMath.RATE_CEILING_HZ} Hz) — treated as absence, not published")
            }
            if (isClockReadbackMismatch(clockReadbackRateHz, spec.sampleRateHz)) {
                throw IllegalStateException(
                    "SET_CUR failed ${SetCurRefusalKind.REPORTED_DIFFERENT_RATE.marker} — clock readback mismatch: " +
                    "requested ${spec.sampleRateHz} Hz, USB device reports $clockReadbackRateHz Hz"
                )
            }
            if (clockReadbackRateHz != null) {
                Log.i(TAG, "Clock readback verified: $clockReadbackRateHz Hz matches requested ${spec.sampleRateHz} Hz")
            } else {
                Log.i(TAG, "Clock readback: device does not support GET_CUR (non-fatal)")
            }
        }

        // CS_CLOCK_VALID_CONTROL polling.
        // Diagnostic only — non-fatal in all cases. Confirms PLL lock.
        //
        // The decision of WHETHER to poll at all is not STALL-inferred — it is descriptor-gated on
        // profile.clockValidityControl (keyed per resolved clock entity).
        // A device that never declares the control present is UNSUPPORTED at zero cost
        // (no claim, no transfer). A device that DOES declare it present is polled through
        // transient STALLs (the PLL re-lock transient that caused the original garble) —
        // see pollClockValidity KDoc for the full exit-state derivation.
        if (shouldPollClockValidity(setCurSucceeded, profile.clockSourceId, quirkProfile.setCurBehavior)) {
            val pollStartMs = System.currentTimeMillis()
            // Whole claim→poll-loop→release bracket
            // funneled. The timeout MUST be ≥ pollClockValidity's true worst-case
            // wall time: the loop guard admits an iteration at up-to-budget elapsed, then
            // issues one final controlTransfer of up to 250ms BEFORE releaseInterface — so
            // own worst case is CLOCK_VALID_POLL_BUDGET_MS (500ms) + 250ms transfer.
            // The poll is NOT exempt from the contention margin — HVC
            // resyncs are independent async events, so a fresh bracket can arrive at the
            // poll's own submission moment (the "already spent its budget" premise is
            // false). Pinned to own-worst-case + AC_FUNNEL_CONTENTION_MARGIN_MS
            // on top of the pre-existing 250ms transfer margin. A shorter value
            // could spuriously TimeoutException a legitimately slow VALID answer into
            // UNSUPPORTED — reintroducing via the funnel the exact PLL-gate-loss garble.
            // onUnavailable = UNSUPPORTED — genuine unavailability (teardown-race or a
            // starved-past-budget contention case) produces the same already-non-fatal
            // outcome; the poll is diagnostic-only and
            // never gates session open.
            clockValidPollResult = runOnAc.run(
                timeoutMs = CLOCK_VALID_POLL_BUDGET_MS + 250L + AC_FUNNEL_CONTENTION_MARGIN_MS,
                onUnavailable = { ClockValidPollResult.UNSUPPORTED },
            ) {
                pollClockValidity(
                    present = profile.clockValidityControl != ControlPresence.ABSENT,
                    clockSourceId = profile.clockSourceId,
                    acInterfaceNumber = profile.acInterfaceNumber,
                    io = Uac2ClockPollIo.from(device, connection),
                )
            }
            clockValidPollElapsedMs = System.currentTimeMillis() - pollStartMs
            Log.i(TAG, "Clock valid poll: $clockValidPollResult after ${clockValidPollElapsedMs}ms")
        }

        return Uac2SetCurOutcome(
            succeeded = setCurSucceeded,
            resultCode = setCurResultCode,
            clockReadbackRateHz = clockReadbackRateHz,
            clockValidPollResult = clockValidPollResult,
            clockValidPollElapsedMs = clockValidPollElapsedMs,
            selectorControlsIssued = selectorControlsIssued,
            selectorControlsFailed = selectorControlsFailed,
        )
    }
}
