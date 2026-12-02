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

import android.hardware.usb.UsbDeviceConnection
import android.util.Log
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.Uac1ControlTransferFn
import com.voxmachinaaudio.player.audio.Uac1EndpointSetCurHelper
import com.voxmachinaaudio.player.audio.device.DeviceQuirkProfile

/**
 * Injectable USB IO for the UAC1 endpoint SET_CUR + GET_CUR read series.
 * A declared STRICT SUBSET of [Uac2ClockPollIo] — no claim/release,
 * because the endpoint is already claimed by the SET_INTERFACE that selected its alt — on
 * a MONOTONIC clock ([nowMs] is prod-wired to `System.nanoTime() / 1_000_000`) where the
 * UAC2 seam reads wall-clock millis; both differences are deliberate and there is no
 * shared base (it would be speculative). Production wires the three lambdas straight
 * through via [from] with no argument transformation; tests construct the seam with
 * scripted fakes and drive [Uac1StreamConfigurator.configurePostOpen] on pure JVM.
 */
internal data class Uac1EndpointIo(
    /**
     * Matches [UsbDeviceConnection.controlTransfer]:
     * (requestType, request, value, index, buffer, length, timeout) -> Int.
     */
    val controlTransferFn: Uac1ControlTransferFn,
    /** The settle and the inter-read interval. Prod-wired to [Thread.sleep]; fakes make them instant. */
    val sleepFn: (Long) -> Unit,
    /** Monotonic ms reader for the series' wall-clock deadline and per-transfer elapsed. */
    val nowMs: () -> Long,
) {
    companion object {
        fun from(connection: UsbDeviceConnection): Uac1EndpointIo = Uac1EndpointIo(
            controlTransferFn = { rt, req, v, idx, buf, len, to ->
                connection.controlTransfer(rt, req, v, idx, buf, len, to)
            },
            sleepFn = { ms -> Thread.sleep(ms) },
            nowMs = { System.nanoTime() / 1_000_000L },
        )
    }
}

/**
 * Version-pure UAC1 endpoint configurator built around the SetCurWitness.
 *
 * Configures the UAC1 endpoint sampling frequency AFTER `sink.open()` (the SET_INTERFACE
 * pivot). USB Audio 1.0 §5.2.3.2.3.1 (Table 5-58, p.96; the request itself is Table 5-56,
 * p.95 — `wIndex` = endpoint) addresses the Sampling Frequency
 * Control to the isochronous ENDPOINT, which exists only in an operating alt (a
 * zero-bandwidth alt, where the device implements one, must be alt 0 — §3.7.2 p.31).
 * Ordering the SET_CUR after the SET_INTERFACE that selects the alt is therefore INFERRED
 * from endpoint addressing — the specification states no ordering — and matches mainline
 * (`sound/usb/endpoint.c` @ v7.3-rc7 :1504-1522, `iface_first` for UAC1: SET_INTERFACE before
 * `init_sample_rate`). The opposite control
 * flow from UAC2.
 *
 * The decision is keyed on the bound alt's **`bmAttributes` bit D0**
 * (`profile.endpointSamplingFreqControl`, USB Audio 1.0 §4.6.1.2 Table 4-21 p.62), NOT on
 * `sampleRates.size`:
 *
 *  - **D0-clear** → endpoint runs at its alt's fixed rate; SET_INTERFACE alone selected it.
 *    No SET_CUR. `succeeded=true, acceptedRateHz=0, witness=null`.
 *  - **D0-set** → **ALWAYS** endpoint SET_CUR (valid for both discrete and in-range
 *    continuous rates; the engine never assumes the endpoint remembers a prior rate —
 *    Then the WITNESS:
 *      - rc != 3 → `REFUSED`: kind NO_RESPONSE when the transfer blocked to about its
 *        timeout, otherwise TRANSFER_REFUSED. No series.
 *      - settle `postSetCurDelayOverrideMs ?: quirkProfile.postSetCurDelayMs` (no floor —
 *        USB Audio 1.0 specifies no post-SET_CUR settle; `wLockDelay` §4.6.1.2 pp.62-63 is
 *        clock-recovery lock time, not commit latency), THEN a GET_CUR read series: the FIRST read is
 *        unconditional, further reads recur every [SetCurWitness.READ_SERIES_INTERVAL_MS]
 *        until the deadline anchored at settle end + [SetCurWitness.READ_SERIES_BUDGET_MS];
 *        no read is issued at or after the deadline. Each read is judged by the series
 *        verdict table ([seriesStep] / [deadlineVerdict]): a plausible
 *        mismatch before any match waits (the slow-commit cure); a mismatch after a match,
 *        or as the last report at the deadline, is `REFUSED(reported a different rate)`;
 *        two consecutive informative matches end the series `VERIFIED`; no plausible
 *        value at all is `UNVERIFIED_ACCEPT` — the Engine proceeds and SAYS SO.
 *
 * The configurator THROWS NOTHING on a refusal. It returns the REFUSED outcome in-band so
 * `PacedStreamingSession` can write the record once (no lie window on the error-path
 * snapshot) and only then throw with the kind-marked raw message
 * (`SetCurRefusalCopy.rawMessage`) both humanizers decode. There is **zero**
 * clock-source / selector / UAC2 concept in this file (pinned by a
 * comment-stripped source grep — the comments name UAC2 as the contrast).
 *
 * Bounded blocking (nominal, app-side - the derivation is at
 * [SetCurWitness.READ_SERIES_BUDGET_MS]): SET_CUR (≤ 1000 ms) + settle + 500 ms budget + one
 * straddling GET_CUR (≤ 1000 ms) + one 25 ms tail sleep. Exactly one SET_CUR per open.
 */
object Uac1StreamConfigurator {

    private const val TAG = "PacedSession"

    /** A Sampling Frequency Control transfer carries exactly 3 bytes (3-byte little-endian Hz (§5.2.3.2.3.1, Table 5-58)). */
    private const val EXPECTED_BYTES = 3

    /**
     * The decision encoded purely (no Android types) — what the configurator must do given
     * the bound alt's D0.
     */
    sealed class Plan {
        /** No SET_CUR is issued. acceptedRateHz is 0. Arises ONLY from a D0-clear endpoint
         *  (the alt's fixed rate; SET_INTERFACE selected it). */
        object NoSetCur : Plan()
        /** A SET_CUR must be issued for [requestedRateHz]; the witness judges the result. */
        data class IssueSetCur(val requestedRateHz: Int) : Plan()
    }

    /**
     * Pure: does this bound alt require a SET_CUR for [requestedRateHz]?
     * D0-clear → never. D0-set → always.
     */
    internal fun planFor(
        endpointSamplingFreqControl: Boolean,
        requestedRateHz: Int,
    ): Plan = when {
        !endpointSamplingFreqControl -> Plan.NoSetCur   // D0-clear: alt's fixed rate; SET_INTERFACE selected it
        else -> Plan.IssueSetCur(requestedRateHz)       // D0-set: ALWAYS issue — the engine never
                                                        // assumes the endpoint remembers a prior rate
    }

    /**
     * UAC1 post-open endpoint configuration. Runs after `sink.open()`; the caller has already
     * set `sinkOpened = true` so the session's `finally` tears the native worker
     * down when the caller throws on a REFUSED outcome.
     *
     * Never throws on a device refusal — see the class KDoc.
     */
    fun configurePostOpen(
        connection: UsbDeviceConnection,
        profile: DescriptorProfile,
        spec: StreamSpec,
        quirkProfile: DeviceQuirkProfile,
        postSetCurDelayOverrideMs: Long?,
    ): Uac1SetCurOutcome = configurePostOpen(
        io = Uac1EndpointIo.from(connection),
        endpointAddress = profile.endpointAddress,
        endpointSamplingFreqControl = profile.endpointSamplingFreqControl,
        requestedRateHz = spec.sampleRateHz,
        settleMs = postSetCurDelayOverrideMs ?: quirkProfile.postSetCurDelayMs,
        settleSource = if (postSetCurDelayOverrideMs != null) "user override" else quirkProfile.displayName,
    )

    /**
     * The JVM-testable body: plan → SET_CUR → settle → read series → outcome, over [io].
     * `internal` so `Uac1StreamConfiguratorTest` drives every verdict-table ordering with
     * scripted fakes (FR-1: no mock framework in the module).
     */
    internal fun configurePostOpen(
        io: Uac1EndpointIo,
        endpointAddress: Int,
        endpointSamplingFreqControl: Boolean,
        requestedRateHz: Int,
        settleMs: Long,
        settleSource: String,
    ): Uac1SetCurOutcome {
        val ep = "0x${endpointAddress.toString(16)}"
        val plan = planFor(endpointSamplingFreqControl, requestedRateHz)
        if (plan is Plan.NoSetCur) {
            Log.i(TAG, "UAC1 SET_CUR skipped: endpoint D0-clear (fixed-rate alt) (endpoint=$ep)")
            return Uac1SetCurOutcome(succeeded = true, resultCode = 0, acceptedRateHz = 0, witness = null)
        }

        Log.i(TAG, "UAC1 SET_CUR issuing: endpoint=$ep rate=$requestedRateHz Hz (D0-set, always-issue)")
        val setCurStart = io.nowMs()
        val rc = Uac1EndpointSetCurHelper
            .issueSetCurSamplingFrequency(io.controlTransferFn, endpointAddress, requestedRateHz)
        val setCurElapsedMs = io.nowMs() - setCurStart

        if (rc != EXPECTED_BYTES) {
            val kind = transferRefusalKind(setCurElapsedMs)
            val witness = SetCurWitness(
                requestedRateHz = requestedRateHz,
                setCurRc = rc,
                setCurElapsedMs = setCurElapsedMs,
                settleMs = 0L,   // NOT slept — the record carries served time only
                budgetMs = SetCurWitness.READ_SERIES_BUDGET_MS,
                intervalMs = SetCurWitness.READ_SERIES_INTERVAL_MS,
                reads = emptyList(),
                verdict = SetCurWitnessVerdict.Refused(kind, reportedHz = null),
            )
            Log.e(
                TAG,
                "UAC1 SET_CUR ${kind.marker}: rc=$rc after ${setCurElapsedMs}ms " +
                    "for $requestedRateHz Hz (endpoint=$ep)",
            )
            return Uac1SetCurOutcome(succeeded = false, resultCode = rc, acceptedRateHz = 0, witness = witness)
        }

        // Settle BEFORE the first read — the specification defines none; the value is
        // device-quirk / user only, no floor. The deadline is anchored at settle END.
        if (settleMs > 0L) {
            Log.i(TAG, "UAC1 post-SET_CUR settle: ${settleMs}ms ($settleSource)")
            io.sleepFn(settleMs)
        }

        val reads = readSeries(io, endpointAddress, requestedRateHz)
        val verdict = reads.second
        val witness = SetCurWitness(
            requestedRateHz = requestedRateHz,
            setCurRc = rc,
            setCurElapsedMs = setCurElapsedMs,
            settleMs = settleMs,
            budgetMs = SetCurWitness.READ_SERIES_BUDGET_MS,
            intervalMs = SetCurWitness.READ_SERIES_INTERVAL_MS,
            reads = reads.first,
            verdict = verdict,
        )
        Log.i(TAG, "UAC1 SET_CUR witness: $verdict after ${witness.reads.size} read(s) in " +
            "${witness.seriesElapsedMs}ms (settle ${settleMs}ms, budget ${SetCurWitness.READ_SERIES_BUDGET_MS}ms) " +
            "for $requestedRateHz Hz; final report=${witness.finalInformativeHz ?: "none"} (endpoint=$ep)")
        return when (verdict) {
            is SetCurWitnessVerdict.Refused ->
                Uac1SetCurOutcome(succeeded = false, resultCode = rc, acceptedRateHz = 0, witness = witness)
            // VERIFIED and UNVERIFIED_ACCEPT both proceed at the requested rate; the record
            // names which (acceptedRateHz stays `requested` so UAC1_SWITCHED is not lost).
            else ->
                Uac1SetCurOutcome(
                    succeeded = true,
                    resultCode = rc,
                    acceptedRateHz = requestedRateHz,
                    witness = witness,
                )
        }
    }

    /**
     * The GET_CUR read series: first read unconditional; then at
     * [SetCurWitness.READ_SERIES_INTERVAL_MS] while `now < deadline`, deadline =
     * series start + [SetCurWitness.READ_SERIES_BUDGET_MS]. Wall-clock-primary; the
     * iteration cap is defensive only and exits exactly as the deadline does.
     */
    private fun readSeries(
        io: Uac1EndpointIo,
        endpointAddress: Int,
        requestedRateHz: Int,
    ): Pair<List<SetCurWitnessRead>, SetCurWitnessVerdict> {
        val reads = mutableListOf<SetCurWitnessRead>()
        val seriesStart = io.nowMs()
        val deadline = seriesStart + SetCurWitness.READ_SERIES_BUDGET_MS
        while (true) {
            val issuedAt = io.nowMs()
            val raw = Uac1EndpointSetCurHelper.issueGetCurSamplingFrequency(io.controlTransferFn, endpointAddress)
            reads += SetCurWitnessRead(rawHz = raw, elapsedMs = io.nowMs() - issuedAt, atMs = issuedAt - seriesStart)
            when (val step = seriesStep(requestedRateHz, reads)) {
                is SeriesStep.Stop -> return reads to step.verdict
                SeriesStep.Continue -> Unit
            }
            if (reads.size >= SetCurWitness.READ_SERIES_MAX_READS) break   // defensive cap ≡ deadline
            io.sleepFn(SetCurWitness.READ_SERIES_INTERVAL_MS)
            if (io.nowMs() >= deadline) break                              // no read at/after the deadline
        }
        return reads to deadlineVerdict(requestedRateHz, reads)
    }
}
