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

import com.voxmachinaaudio.player.audio.UsbIsoMath

/**
 * The SetCurWitness: what the Engine OBSERVED after it
 * asked a UAC1 endpoint for a sampling frequency, and the verdict those observations yield.
 *
 * USB Audio 1.0 §5.2.3.2.3.1 (Table 5-58, p.96): a device that cannot honour the requested
 * sampling frequency rounds it to the closest value it supports and "will report the
 * rounded setting when queried during a Get Control request" — the GET_CUR readback is the
 * device's REPORTED RATE, the only report of the accepted VALUE the specification defines
 * for this control; a successful SET_CUR transfer (rc == 3) carries no report of the
 * resulting setting: the Status stage of a control transfer reports an OUTCOME only
 * (success / failure / busy), never a value (USB 2.0 §8.5.3.1 p.227; §9.2.6 p.245). §5.2
 * (p.65): a device that supports Set on a control must support Get on it.
 *
 * One mechanism in four declared parts (data, rule, delivery,
 * plus the Carriage), kept apart so data, rule and delivery are never one object:
 *  - **Data** — [SetCurWitness]: observations only. It rides on [Uac1SetCurOutcome.witness].
 *  - **Rule** — [seriesStep] / [deadlineVerdict] / [transferRefusalKind], pure functions over
 *    the observations implementing the series verdict table, with
 *    [UsbIsoMath.isInformativeReadback] as the plausibility predicate.
 *  - **Delivery** — `PacedStreamingSession` writes the record once, then throws on a
 *    [SetCurWitnessVerdict.Refused] (never on `succeeded == false`, which UAC2 OPTIONAL
 *    also produces).
 *  - **Carriage** — the record outlives its session:
 *    `SessionLifecycleManager` appends it from the session's terminal snapshot to
 *    `PlaybackDiagnostics.setCurWitnessHistory` (bounded, preserved by `resetSession()`,
 *    exported as `[SETCUR_WITNESS_HISTORY]`), because the dossier is exported AFTER an
 *    E06 has ended the session and the live `pacing` record is cleared with it.
 *
 * The verdict is the record's OWN type, not a new `ClockProofEvidence` value:
 * `evaluateClockProof` returns UNPROVEN for same-rate sessions, so it cannot carry an
 * accepted-unverified state, and a new evidence value would render raw through the
 * existing Advanced Diagnostics "Proof Evidence" row. UAC2 does NOT populate this record
 * (a declared asymmetry: see the DECLARED ASYMMETRY note beside the single
 * `ClockReadbackHelper.readCurrentRate(` call in `Uac2StreamConfigurator.configurePreOpen`).
 */

/** One GET_CUR observation in the read series. */
data class SetCurWitnessRead(
    /** Decoded 3-byte value, or null when the transfer returned fewer than 3 bytes. */
    val rawHz: Int?,
    /** Monotonic ms the GET_CUR transfer blocked the pacing thread. */
    val elapsedMs: Long,
    /** Monotonic ms after the series start (settle end) at which the read was issued. */
    val atMs: Long,
) {
    /** The plausibility rule applied to this read — a REPORT, or absence. */
    val informative: Boolean get() = UsbIsoMath.isInformativeReadback(rawHz)
}

/** How the SET_CUR + read series ended. The record's own verdict type. */
sealed class SetCurWitnessVerdict {
    /** Two consecutive informative reads matched, or the last informative read matched. */
    object Verified : SetCurWitnessVerdict() { override fun toString() = "VERIFIED" }

    /**
     * SET_CUR accepted (rc == 3) and NO plausible value was ever read. The Engine proceeds
     * at the requested rate because nothing contradicts it — and names the state so the
     * readout never claims a verification it did not witness. Never fatal. Never latched.
     */
    object UnverifiedAccept : SetCurWitnessVerdict() { override fun toString() = "UNVERIFIED_ACCEPT" }

    /** The session must not proceed. [reportedHz] is the device's reported rate when the kind
     *  is [SetCurRefusalKind.REPORTED_DIFFERENT_RATE], else null. */
    data class Refused(val kind: SetCurRefusalKind, val reportedHz: Int?) : SetCurWitnessVerdict() {
        override fun toString() = "REFUSED_${kind.name}"
    }
}

/**
 * The three truthful refusal kinds — the ONLY three user-visible summaries
 * on BOTH UAC paths. None names a downstream DAC. The [marker] rides inside
 * the raw exception message (prefix protocol) so the two humanizers
 * can decode the kind across the string-only boundary; see `SetCurRefusalCopy`.
 */
enum class SetCurRefusalKind(val marker: String) {
    /** The SET_CUR transfer failed AND blocked for approximately its full timeout: the
     *  device did not answer. An INFERENCE from elapsed time, labelled so in the dossier. */
    NO_RESPONSE("[no-response]"),
    /** The SET_CUR transfer failed promptly (STALL / short transfer / a cable pulled mid-request):
     *  the request was refused. "Refused" is a deliberately coarse word: it covers every prompt
     *  failure on the UAC1 path, not a diagnosis of which; the UAC2 sites mark `[refused]` without
     *  an elapsed measure, so a UAC2 timeout also reads "refused". */
    TRANSFER_REFUSED("[refused]"),
    /** The device REPORTED a plausible rate other than the one requested — at the deadline,
     *  or after it had first reported a match. */
    REPORTED_DIFFERENT_RATE("[reported-different-rate]"),
}

/**
 * Everything the Engine observed, and the verdict. Observations only — no rule lives
 * here beyond the derived accessors.
 */
data class SetCurWitness(
    val requestedRateHz: Int,
    /** SET_CUR controlTransfer return: 3 = success. */
    val setCurRc: Int,
    /** Monotonic ms the SET_CUR transfer blocked. */
    val setCurElapsedMs: Long,
    /** The blind settle actually SLEPT before the first read (device quirk default or user
     *  override); 0 when the SET_CUR transfer itself failed and no settle ran — the record
     *  carries SERVED time only (the configured value is `[DEVICE]` postSetCurDelay). */
    val settleMs: Long,
    /** Wall-clock budget of the read series, from settle end. */
    val budgetMs: Long,
    /** Interval slept between reads. */
    val intervalMs: Long,
    /** The read series, in order. Empty when the SET_CUR transfer itself failed. */
    val reads: List<SetCurWitnessRead>,
    val verdict: SetCurWitnessVerdict,
) {
    /** The last plausible value read, or null when every read was absence (or none ran).
     *  The ONLY value this record ever feeds into the flat `clockReadbackRateHz`. */
    val finalInformativeHz: Int?
        get() = reads.lastOrNull { it.informative }?.rawHz

    /** Total ms the series itself occupied (last read's issue time + its own transfer). */
    val seriesElapsedMs: Long
        get() = reads.lastOrNull()?.let { it.atMs + it.elapsedMs } ?: 0L

    companion object {
        /**
         * Mirrors `Uac2StreamConfigurator.CLOCK_VALID_POLL_BUDGET_MS`.
         *
         * Rate-request block bound: 1 000 (SET_CUR,
         * `Uac1EndpointSetCurHelper.TRANSFER_TIMEOUT_MS`) + 500 (this budget) + 1 000 (one GET_CUR
         * that may straddle the deadline; a read starts only while `now < deadline`) + 25
         * ([READ_SERIES_INTERVAL_MS]) = 2 525 ms, plus the settle (`postSetCurDelayMs`:
         * default 50 -> 2 575, maximum 500 -> 3 025).
         * App-side at nominal timeouts: kernel URB unlink latency (`devio.c` :1156 -> `urb.c`
         * :714-717) and the `USB_QUIRK_DELAY_CTRL_MSG` linger (`devio.c` :1225-1227, :1251-1253;
         * `msleep(200)`) lie outside it, at v7.3-rc7. It bounds only this block: sink open
         * precedes it, the silent pre-roll and the first periodic snapshot follow it.
         */
        const val READ_SERIES_BUDGET_MS = 500L
        /** Mirrors `Uac2StreamConfigurator.CLOCK_VALID_POLL_INTERVAL_MS`; a term of the bound derived at [READ_SERIES_BUDGET_MS]. */
        const val READ_SERIES_INTERVAL_MS = 25L
        /**
         * Defensive iteration cap. NEVER the primary bound:
         * sized so it cannot fire before the wall-clock deadline at today's constants; an
         * exit through it is treated exactly as the deadline.
         */
        const val READ_SERIES_MAX_READS = ((READ_SERIES_BUDGET_MS / READ_SERIES_INTERVAL_MS) * 4).toInt()
        /**
         * A failed SET_CUR that blocked at least this long (within 100 ms of
         * `Uac1EndpointSetCurHelper.TRANSFER_TIMEOUT_MS`, 1000 ms) is labelled
         * [SetCurRefusalKind.NO_RESPONSE]: an INFERENCE from elapsed time, never a witnessed
         * silence. Linux usbfs (mainline v7.3-rc7; Android kernel branches may differ) returns
         * -ETIMEDOUT only after the full interval (`drivers/usb/core/devio.c`
         * `usbfs_start_wait_urb` :1139-1167, `wait_for_completion_killable_timeout`). The wait
         * itself ends early only with -EINTR, when the calling task is killed. Two other early
         * returns exist: a submit-time failure (:1166-1168, e.g. -ENODEV) and a transfer that
         * completes early with its own error (-EPIPE for a STALL, `Documentation/driver-api/usb/
         * error-codes.rst` :136; -ESHUTDOWN for a disconnect, same file :171; Linux v7.3-rc7 as
         * fetched 2026-10-13; the transfer's own error is returned at `devio.c` :1166); both are
         * the prompt-failure case below. The 100 ms margin is a chosen allowance, pinned below
         * the timeout.
         * A transfer that FAILED PROMPTLY (a STALL, USB 2.0 §8.5.3.4 p.228; a short transfer; or
         * a prompt host-side error such as a disconnect) is [SetCurRefusalKind.TRANSFER_REFUSED].
         * Android surfaces STALL, timeout and disconnect alike as -1: AOSP
         * `system/core/libusbhost/usbhost.c` passes the `ioctl(USBDEVFS_CONTROL)` result through
         * as the control transfer's return (blob `d8f15cd6c58c652125f7fa94a8c61c55e77c0400`,
         * `main` at a3b721a3, fetched 2026-10-13; earlier branches not fetched), so elapsed time
         * is the only discriminant.
         *
         * USB 2.0 bounds the processing of a request WITH an OUT data stage — the SET_CUR — at
         * 5 s (§9.2.6.1/.4/.5 pp.246-247; audio10 exempts none). That bound is NOT the
         * Engine's 1000 ms window and must not be conflated with it: the mislabel case is a
         * device that NAKs past the floor and then STALLs inside the remaining 900-1000 ms,
         * which reads as no-response. A second declared mislabel: a device carrying the Linux
         * quirk flag `USB_QUIRK_DELAY_CTRL_MSG` makes the kernel sleep 200 ms inside every
         * control transfer (`drivers/usb/core/devio.c` :1226-1227 / :1252-1253 @ v7.3-rc7), so a
         * STALL arriving at least 700 ms after submission reads as NO_RESPONSE. Hence the
         * summary says "did not answer", never more than was witnessed.
         * The app-side bound on the rate-request block does not include kernel URB
         * unlink latency (`devio.c` :1156 -> `urb.c` :714-717) or the `USB_QUIRK_DELAY_CTRL_MSG`
         * linger (`devio.c` :1225-1227, :1251-1253; v7.3-rc7); both lie outside it.
         */
        const val NO_RESPONSE_ELAPSED_FLOOR_MS = 900L
    }
}

/** What the series loop does after each read. */
sealed class SeriesStep {
    object Continue : SeriesStep()
    data class Stop(val verdict: SetCurWitnessVerdict) : SeriesStep()
}

/**
 * Pure: the ONLINE half of the verdict table, applied after each read over the
 * whole series so far ([reads] ends with the read just taken).
 *
 *  1. Absence (null / 0 / above the ceiling) never forms a verdict and never revokes one.
 *  2. A plausible mismatch BEFORE any match is "not yet committed" — continue (the
 *     stale / slow-commit cure).
 *  3. A plausible mismatch AFTER a match → REFUSED(reported a different rate), immediately.
 *  4. Early stop: two consecutive INFORMATIVE reads that both match → VERIFIED; absence
 *     between them does not break the run (M·A·M early-stops).
 *
 * Rule 5 (the deadline) lives in [deadlineVerdict].
 */
fun seriesStep(requestedRateHz: Int, reads: List<SetCurWitnessRead>): SeriesStep {
    val latest = reads.lastOrNull() ?: return SeriesStep.Continue
    if (!latest.informative) return SeriesStep.Continue          // rule 1: absence changes nothing
    val informative = reads.filter { it.informative }           // latest is its last element
    val latestMatches = latest.rawHz == requestedRateHz
    val anyEarlierMatch = informative.dropLast(1).any { it.rawHz == requestedRateHz }
    return when {
        !latestMatches && anyEarlierMatch ->                    // rule 3
            SeriesStep.Stop(SetCurWitnessVerdict.Refused(SetCurRefusalKind.REPORTED_DIFFERENT_RATE, latest.rawHz))
        latestMatches && informative.size >= 2 &&
            informative[informative.size - 2].rawHz == requestedRateHz ->   // rule 4
            SeriesStep.Stop(SetCurWitnessVerdict.Verified)
        else -> SeriesStep.Continue                             // rule 2, or a first match
    }
}

/**
 * Pure: at the deadline (or a defensive-cap exit, treated the
 * same) the LAST INFORMATIVE read decides: match → VERIFIED; mismatch → REFUSED(reported
 * a different rate); no informative read at all → UNVERIFIED_ACCEPT.
 */
fun deadlineVerdict(requestedRateHz: Int, reads: List<SetCurWitnessRead>): SetCurWitnessVerdict {
    val last = reads.lastOrNull { it.informative }
        ?: return SetCurWitnessVerdict.UnverifiedAccept
    return if (last.rawHz == requestedRateHz) SetCurWitnessVerdict.Verified
    else SetCurWitnessVerdict.Refused(SetCurRefusalKind.REPORTED_DIFFERENT_RATE, last.rawHz)
}

/** Pure: classify a failed SET_CUR transfer by how long it blocked (the
 *  "no response" INFERENCE). */
fun transferRefusalKind(setCurElapsedMs: Long): SetCurRefusalKind =
    if (setCurElapsedMs >= SetCurWitness.NO_RESPONSE_ELAPSED_FLOOR_MS) SetCurRefusalKind.NO_RESPONSE
    else SetCurRefusalKind.TRANSFER_REFUSED
