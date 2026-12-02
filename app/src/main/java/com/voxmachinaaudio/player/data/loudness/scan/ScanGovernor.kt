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
 * Side-effect-free device-state admission core for speculative loudness
 * acquisition.
 *
 * **Allocation-free, logic-only, testable core; the Android-API shell is
 * [AndroidScanGovernorInputs] only** (decisions must be
 * a side-effect-free, testable core so the decision table gets exhaustive
 * unit tests while the shell stays minimal). No Android framework type
 * appears anywhere in this file — every input is a plain
 * [ScanGovernorInputs] value, so the full charging × level × saver × cores
 * × memory × thermal × session × assay-in-flight decision table is driven
 * from plain JVM tests with zero device dependency.
 *
 * **Simplification.**
 * Sub-SEVERE thermal tiering is not used: [ThermalStatus] only
 * distinguishes NONE/LIGHT/MODERATE (full budget) from SEVERE/CRITICAL (halt).
 * The MODERATE reading is preserved SOLELY as a passthrough read for a
 * full-speed session-demotion consumer — [decide] itself treats MODERATE
 * identically to NONE/LIGHT for admission purposes; it never drives a third
 * admission tier. The primary, reliable gates remain charging / battery level
 * / Battery Saver.
 *
 * **Resume-hysteresis.** A SEVERE/CRITICAL halt does not lift the
 * instant the thermal reading drops — [decide] requires the reading to have
 * been at or below LIGHT for at least [RESUME_COOLDOWN_MS] before re-admitting
 * speculative work. This is why [ScanGovernorInputs] carries
 * [ScanGovernorInputs.msSinceThermalRecovery] rather than only the
 * instantaneous [ThermalStatus] — the caller (the Android shell) is
 * responsible for tracking the wall-clock moment the reading last crossed
 * down to LIGHT-or-below and supplying the elapsed duration at each
 * re-evaluation. A caller with no such moment recorded yet (never dropped
 * below MODERATE since the halt, or never halted at all) passes `null`,
 * which [decide] treats as "cooldown not yet started" — i.e. still gated
 * while a halt is active, unconstrained while none is.
 *
 * **Halt action is uniformly ABANDON, never park.**
 * This object does not model "paused-but-resumable" state — a [Verdict.Halt]
 * verdict tells the caller to cancel and tear down in-flight work outright;
 * resumption is a fresh [decide] call re-deriving from scratch (no
 * persisted cursor, so re-deriving is free).
 */
object ScanGovernor {

    /** Minimum dwell time at ≤LIGHT thermal before a SEVERE/CRITICAL halt
     *  lifts (resume-hysteresis: a slow sawtooth, never flapping).
     *  Chosen conservatively — long enough that a single transient thermal
     *  blip crossing back over SEVERE cannot produce halt/resume flapping
     *  inside one throttle cycle. Tunable; no on-device fleet data yet
     *  contradicts this value. */
    const val RESUME_COOLDOWN_MS: Long = 60_000L

    /** Battery percentage floor below which ALL speculative work is denied,
     *  independent of charging state. Expressed as an integer percentage, 0-100. */
    const val LOW_BATTERY_FLOOR_PERCENT: Int = 20

    /** Core-count boundary below which the worker ceiling drops to 1 for
     *  BOTH work classes (≤4-core or low-RAM → 1). */
    const val LOW_CORE_COUNT_CEILING: Int = 4

    /** Core-count boundary for the BACKFILL "mid-tier" ceiling (6-core →
     *  2-3). Devices at or below this core count (but above
     *  [LOW_CORE_COUNT_CEILING]) get [BACKFILL_MID_CORE_WORKER_CEILING]. */
    const val BACKFILL_MID_CORE_CEILING: Int = 6

    /** BACKFILL worker ceiling for mid-tier core counts — the conservative
     *  (floor) end of the stated "2-3" range. A governor ceiling
     *  is a MAXIMUM the caller may spawn; choosing the range's floor is
     *  always a lawful subset of what is admitted, never an
     *  over-admission — no field data yet justifies spending the extra
     *  worker. */
    const val BACKFILL_MID_CORE_WORKER_CEILING: Int = 2

    /** BACKFILL worker ceiling for 8-core-and-above devices (8-core →
     *  up to 4 workers; performance-cluster saturation; littles left to the
     *  system). */
    const val BACKFILL_HIGH_CORE_WORKER_CEILING: Int = 4

    /** Safe-state (charging+idle+cool+not-playing) BACKFILL ceiling for high-core
     *  (8+) devices. "Big cluster + 2 littles"; a
     *  deliberately fixed, topology-agnostic cap (never coreCount-scaled) that leaves >= 2 cores free on every 8-core device. Only
     *  the high-core tier widens; mid/low/low-RAM tiers are untouched, since the
     *  topology and thermal risk lives in the weak-device tiers. */
    const val BACKFILL_GO_WIDE_HIGH_CORE_WORKER_CEILING: Int = 6

    /**
     * Coarse device thermal reading — mirrors [android.os.PowerManager]'s
     * `THERMAL_STATUS_*` ladder but only the two admission-relevant buckets
     * are distinguished at the [decide] boundary (see class KDoc).
     * NONE/LIGHT/MODERATE all read as
     * "thermally clear" for admission; SEVERE/CRITICAL both halt.
     */
    enum class ThermalStatus {
        NONE,
        LIGHT,
        MODERATE,
        SEVERE,
        CRITICAL,
        ;

        /** True for the two statuses that halt all speculative work
         *  (SEVERE → all speculative work paused; CRITICAL →
         *  everything paused, including full-speed). */
        fun isHalting(): Boolean = this == SEVERE || this == CRITICAL

        /** True for the three statuses that count as "cooled down" for the
         *  resume-hysteresis dwell timer (resume only at ≤LIGHT). */
        fun isAtOrBelowLight(): Boolean = this == NONE || this == LIGHT
    }

    /**
     * All device-state inputs [decide] reads, captured at one evaluation
     * instant. Plain data — the Android shell ([AndroidScanGovernorInputs])
     * is the only place any of these is actually sourced from a system API.
     *
     * [decide]'s tests assert disclosure parity: every factor named in the
     * consent dialog resolves to a field on this class.
     */
    data class ScanGovernorInputs(
        /** [android.os.BatteryManager] charging/connected state. */
        val isCharging: Boolean,
        /** Battery level, 0-100. */
        val batteryLevelPercent: Int,
        /** [android.os.PowerManager.isPowerSaveMode]. */
        val isPowerSaveMode: Boolean,
        /** [Runtime.availableProcessors]. */
        val coreCount: Int,
        /** [android.app.ActivityManager.isLowRamDevice]. */
        val isLowRamDevice: Boolean,
        /** Coarse thermal reading — see [ThermalStatus] KDoc for the
         *  simplification. */
        val thermalStatus: ThermalStatus,
        /** Milliseconds since [thermalStatus] last transitioned to (or has
         *  continuously held) [ThermalStatus.isAtOrBelowLight], or `null` if
         *  no such moment has been recorded (never dropped that low since a
         *  halt began, or no halt has ever occurred). See class KDoc
         *  resume-hysteresis section. Irrelevant when [thermalStatus] is
         *  itself halting — the dwell timer only matters for LIFTING a halt,
         *  never for entering one (a fresh SEVERE reading halts immediately,
         *  regardless of this value). */
        val msSinceThermalRecovery: Long?,
        /** Playback session alive — including paused (pause
         *  still feeds silence; the audio thread is live). Mirrors
         *  [com.voxmachinaaudio.player.engine.PlaybackEngine.sessionActive]. */
        val sessionActive: Boolean,
        /** True while any Pressing Sheet assay decode holds the resource
         *  gate (while an assay is in flight, all speculative work
         *  pauses). Sourced from the single-flight broker
         *  ([LoudnessDecodeBroker]), not read directly from
         *  [com.voxmachinaaudio.player.audio.assay.AssayDecodeGate] —
         *  see [LoudnessDecodeBroker] KDoc for why the broker is the single
         *  derivation point both here and at the scanner's per-file gate. */
        val assayInFlight: Boolean,
        /**
         * Device-interactivity poll-read.
         * Mirrors [android.os.PowerManager.isInteractive] (screen-on-and-
         * unlocked-or-dreaming, the platform's own "is the user plausibly
         * looking at this device" signal) — read in the SAME poll-only idiom
         * as every other [AndroidScanGovernorInputs] field (no listener
         * registration for this input; class KDoc there).
         *
         * **Read only by [decide]'s BACKFILL worker widening** (the go-wide
         * arm): a full-speed pass widens only
         * while the device is non-interactive. It is not part of the halt
         * ladder, and no DSD-specific check reads it (DSD is measured under the same
         * rules as every other track).
         */
        val isInteractive: Boolean,
    )

    /** Outcome of [decide] for one [ScanWorkClass] at one evaluation instant. */
    sealed class Verdict {
        /**
         * Work of this class may proceed, sized to [workerCeiling] concurrent
         * workers (never zero — an [Admitted] verdict always carries
         * `workerCeiling >= 1`; a fully denied class returns [Halt] instead).
         */
        data class Admitted(val workerCeiling: Int) : Verdict()

        /**
         * No work of this class may proceed right now. Carries [reason] for
         * diagnostics/logging only — callers must not branch on [reason]'s
         * string content, only on the [Halt] type itself (mirrors the
         * codebase's enum-not-string doctrine; [reason] exists purely so a
         * read-only witness surface has something human-legible to show
         * without re-deriving the cause).
         *
         * **The caller's sole lawful response to [Halt] is ABANDON — cancel
         * any in-flight work of this class at the next slice boundary and
         * tear down. There is no "paused" state to hold open (class KDoc).**
         */
        data class Halt(val reason: HaltReason) : Verdict()
    }

    /** Named cause of a [Verdict.Halt] — enum, not a raw string (house
     *  doctrine). One value per governor input that can independently halt
     *  a work class; see [decide] for the exact precedence order. */
    enum class HaltReason {
        THERMAL_CEILING,
        BATTERY_SAVER,
        LOW_BATTERY,
        NOT_CHARGING,
        ASSAY_IN_FLIGHT,
    }

    /**
     * Evaluate admission for [workClass] given [inputs] at one instant.
     *
     * **Precedence (checked in this exact order — the first matching halt
     * wins; callers should not depend on any halt being "more severe" than
     * another beyond this ordering):**
     * 1. Thermal ceiling (SEVERE/CRITICAL, gated by resume-hysteresis) —
     *    applies to BOTH classes: the ceiling alone governs.
     * 2. Battery Saver active — denies ALL speculative work (< 20%
     *    or Battery Saver active → all speculative work denied). **EXCEPT
     *    [ScanWorkClass.ENRICHMENT_FETCH] (bounded_egress_paths.md Path III): a lightweight,
     *    rate-limited HTTP drip is not the heavy whole-file-decode risk
     *    profile this halt exists for; the exemption is unconditional
     *    (no `fullSpeed` flag needed) and scoped to ENRICHMENT_FETCH ALONE —
     *    BACKFILL/QUEUE_SCAN/ENRICHMENT_FINGERPRINT admission is unchanged.**
     * 3. Low battery floor (< [LOW_BATTERY_FLOOR_PERCENT]%) — same rule,
     *    battery-level half, same ENRICHMENT_FETCH exemption.
     * 4. Assay in flight — denies ALL speculative work (while an
     *    assay is in flight, all speculative work pauses). Checked after
     *    the device-health gates because an assay-in-flight halt is a
     *    contention rule, not a device-health rule.
     * 5. Class-specific gate: [ScanWorkClass.BACKFILL] additionally requires
     *    [ScanGovernorInputs.isCharging] (on-battery → BACKFILL
     *    denied). [ScanWorkClass.QUEUE_SCAN] has no charging requirement.
     *    [ScanWorkClass.ENRICHMENT_FINGERPRINT] also has NO charging
     *    requirement: the charging gate was removed
     *    because Samsung "Protect Battery" reports [ScanGovernorInputs.isCharging]
     *    = false even while plugged in, which would wrongly starve fingerprint
     *    work. Fingerprint remains fully gated on thermal-ceiling, battery-saver,
     *    low-battery, and assay-in-flight (a hot / power-constrained device is
     *    still protected) — only the CHARGING requirement is lifted.
     *
     * If none of the above halts, [Verdict.Admitted] is returned with a
     * worker ceiling derived from core count and RAM tier, PER work class:
     *
     * - [ScanWorkClass.QUEUE_SCAN]: low-RAM device → 1 (checked first,
     *   independent of core count); otherwise ≤[LOW_CORE_COUNT_CEILING]
     *   cores → 1; otherwise 2.
     * - [ScanWorkClass.BACKFILL]: low-RAM device → 1; otherwise
     *   ≤[LOW_CORE_COUNT_CEILING] cores → 1; [BACKFILL_MID_CORE_CEILING]
     *   cores (6) → [BACKFILL_MID_CORE_WORKER_CEILING] (2, the conservative
     *   end of the "2–3" range — a governor ceiling is a MAXIMUM, and
     *   picking the floor of a stated range is always a lawful subset of the
     *   admitted ceiling, never an over-admission); otherwise (8-core and
     *   above) [BACKFILL_HIGH_CORE_WORKER_CEILING] (4: performance-cluster saturation).
     *
     * [inputs.sessionActive] does not appear in the halt ladder above — a
     * live playback session does not, by itself, halt speculative work
     * (audio protection is worker-priority/count, already
     * expressed via the +5-nice contract enforced at every scan decode call
     * site, not an admission halt). It IS consulted by [fullSpeed]'s own
     * session-demotion clause below.
     *
     * **Full-speed — [fullSpeed] parameter, default `false`.** When `true`:
     * - [HaltReason.LOW_BATTERY] and [HaltReason.BATTERY_SAVER] are LIFTED
     *   for both work classes (drops the politeness gates:
     *   charging/idle/battery-level). **[HaltReason.THERMAL_CEILING] and
     *   [HaltReason.ASSAY_IN_FLIGHT] are NEVER lifted** — never
     *   the audio-protection worker cap, never the thermal ceiling.
     * - [ScanWorkClass.BACKFILL]'s [HaltReason.NOT_CHARGING] gate is ALSO
     *   lifted — full-speed is the explicit listener-initiated exception to
     *   "BACKFILL only runs while charging".
     * - **Session-demotion:** while [ScanGovernorInputs.sessionActive]
     *   is true, full-speed's worker-ceiling boost is capped: at
     *   [ScanGovernor.ThermalStatus.MODERATE] or worse (but below the
     *   halting SEVERE/CRITICAL ceiling, which already halts everything
     *   above), the ceiling sheds to exactly 1 worker regardless of core
     *   count — the demoted full-speed sheds to one worker. Below
     *   MODERATE (NONE/LIGHT) with a session active, the ordinary
     *   [workerCeiling] table still applies — full-speed's session-demotion
     *   is a THERMAL-conditional cap, not an unconditional worker-count
     *   floor whenever a session merely exists.
     * - **Go-wide widen:** the symmetric
     *   opposite of session-demotion, drawn from the same input set. Where
     *   session-demotion SHEDS the ceiling to 1 under proven contention
     *   (full-speed + live session + MODERATE-or-worse thermal), the go-wide
     *   arm WIDENS the [ScanWorkClass.BACKFILL] ceiling under proven
     *   un-contention: full-speed, charging, screen-off
     *   ([ScanGovernorInputs.isInteractive] false), no live session, thermal
     *   at or below LIGHT (stricter than session-demotion's MODERATE — see
     *   [ThermalStatus.isAtOrBelowLight]), and not a low-RAM device. When
     *   every one of those holds, the ceiling is
     *   [goWideBackfillCeiling] instead of the ordinary [workerCeiling]
     *   table (high-core devices widen 4 → [BACKFILL_GO_WIDE_HIGH_CORE_WORKER_CEILING];
     *   every other tier is unchanged — see [goWideBackfillCeiling] KDoc).
     *   Any single one of those predicates being false falls through to the
     *   ordinary table (or the shed arm above, if that one still applies).
     *   Go-wide can only ever RAISE the admitted ceiling
     *   ([goWideBackfillCeiling] >= [backfillWorkerCeiling] for every input)
     *   and is only reachable after the halt ladder above has
     *   already passed, so it can never lift a halt.
     *
     *   **This arm is inert unless its [Verdict.Admitted.workerCeiling] is
     *   actually read by the caller** — the production consumer is
     *   [BackfillWorker]'s `BackfillPass.run`'s `workerCount` default, which
     *   resolves via [backfillWorkerCountFromState] (the named, testable
     *   extraction point for exactly this [decide] call, mirroring the
     *   shipping [ScanWorkClass.QUEUE_SCAN] `workerCount` supplier at
     *   [LoudnessAcquisitionController]) rather than the bare
     *   [backfillWorkerCeiling] table — the wiring both this arm and the
     *   session-demotion shed arm depend on to reach a real worker loop.
     */
    fun decide(workClass: ScanWorkClass, inputs: ScanGovernorInputs, fullSpeed: Boolean = false): Verdict {
        if (isThermallyHalted(inputs)) {
            return Verdict.Halt(HaltReason.THERMAL_CEILING)
        }
        // ENRICHMENT_FETCH battery carve-out (bounded_egress_paths.md Path III).
        // ENRICHMENT_FETCH is a lightweight, rate-
        // limited HTTP drip (never a heavy whole-file decode — contrast
        // BACKFILL/ENRICHMENT_FINGERPRINT, which remain UNCHANGED by this
        // carve-out) — BATTERY_SAVER and LOW_BATTERY are lifted for this
        // work class ONLY, unconditionally (no fullSpeed flag needed to
        // reach the exemption). THERMAL_CEILING (above) and ASSAY_IN_FLIGHT
        // (below) remain UNCONDITIONAL for ENRICHMENT_FETCH — this carve-out
        // touches ONLY the two politeness-toward-battery halts, never the
        // device-protection or contention halts. Scoped to ENRICHMENT_FETCH
        // alone: BACKFILL, QUEUE_SCAN, and ENRICHMENT_FINGERPRINT admission
        // is completely untouched by this branch.
        val enrichmentFetchBatteryExempt = workClass == ScanWorkClass.ENRICHMENT_FETCH
        if (!fullSpeed && !enrichmentFetchBatteryExempt && inputs.isPowerSaveMode) {
            return Verdict.Halt(HaltReason.BATTERY_SAVER)
        }
        if (!fullSpeed && !enrichmentFetchBatteryExempt && inputs.batteryLevelPercent < LOW_BATTERY_FLOOR_PERCENT) {
            return Verdict.Halt(HaltReason.LOW_BATTERY)
        }
        if (inputs.assayInFlight) {
            return Verdict.Halt(HaltReason.ASSAY_IN_FLIGHT)
        }
        if (!fullSpeed && workClass == ScanWorkClass.BACKFILL && !inputs.isCharging) {
            return Verdict.Halt(HaltReason.NOT_CHARGING)
        }
        // ENRICHMENT_FINGERPRINT has NO charging gate.
        // Rationale: fingerprint compute is an
        // EXPLICITLY opted-in, one-time-per-song backlog that drains
        // once and never repeats — unlike BACKFILL, which the charging gate is
        // retained for. The genuinely harmful cases are already covered by the
        // halts ABOVE that DO apply to this class: THERMAL_CEILING (never cook
        // the phone), LOW_BATTERY (never drain below the floor), BATTERY_SAVER
        // (honor the user's own power-save intent). Charging uniquely added only
        // "refuse even while healthy and cool," which — combined with
        // readIsCharging()'s CHARGING/FULL-only test — silently killed the whole
        // feature on any phone sitting plugged-in-but-battery-protected
        // (Samsung Protect Battery et al. report status=NOT_CHARGING). BACKFILL's
        // own charging gate is deliberately UNCHANGED (separate shipped surface).
        val ceiling = when {
            // Shed arm: full-speed + live session +
            // MODERATE thermal sheds to exactly one worker, regardless of core count.
            fullSpeed && inputs.sessionActive && inputs.thermalStatus == ThermalStatus.MODERATE -> 1

            // Widen arm: provably uncontended,
            // charging, cool -> go wide. Gated on fullSpeed exactly like the shed
            // arm; BACKFILL only; thermal strictly <= LIGHT (stricter than the
            // shed arm's MODERATE); low-RAM excluded here so it never reaches the
            // high-core widen. This arm can only RAISE the ceiling
            // (goWideBackfillCeiling >= backfillWorkerCeiling for all inputs),
            // never lift a halt (the halt ladder above has already returned).
            fullSpeed &&
                workClass == ScanWorkClass.BACKFILL &&
                inputs.isCharging &&
                !inputs.isInteractive &&
                !inputs.sessionActive &&
                inputs.thermalStatus.isAtOrBelowLight() &&
                !inputs.isLowRamDevice ->
                goWideBackfillCeiling(inputs)

            else -> workerCeiling(workClass, inputs)
        }
        return Verdict.Admitted(workerCeiling = ceiling)
    }

    /**
     * True when speculative work must halt on thermal grounds — a SEVERE or
     * CRITICAL reading, OR a still-cooling-down halt whose dwell at
     * ≤LIGHT has not yet reached [RESUME_COOLDOWN_MS] (resume-hysteresis).
     *
     * Exposed `internal` rather than `private` purely so the decision-table
     * test suite can assert this sub-predicate in isolation from the full
     * [decide] ladder (the hysteresis timing edge cases are numerous enough
     * to deserve focused tests).
     */
    internal fun isThermallyHalted(inputs: ScanGovernorInputs): Boolean {
        if (inputs.thermalStatus.isHalting()) return true
        // Not currently a halting reading. A resume-hysteresis window is
        // only in effect if the caller is tracking a not-yet-elapsed
        // cooldown — a null here means either no halt has ever occurred or
        // the dwell has never been recorded, either of which is "no active
        // hysteresis window" from this predicate's point of view.
        val dwellMs = inputs.msSinceThermalRecovery ?: return false
        return dwellMs < RESUME_COOLDOWN_MS
    }

    /** Worker-ceiling table for [ScanWorkClass.QUEUE_SCAN] — see [decide]
     *  KDoc for the BACKFILL arm ([backfillWorkerCeiling]), and
     *  [ScanWorkClass.ENRICHMENT_FETCH]'s own KDoc for the network-fetch arm
     *  below. */
    private fun workerCeiling(workClass: ScanWorkClass, inputs: ScanGovernorInputs): Int =
        when (workClass) {
            ScanWorkClass.QUEUE_SCAN -> when {
                inputs.isLowRamDevice -> 1
                inputs.coreCount <= LOW_CORE_COUNT_CEILING -> 1
                else -> 2
            }
            ScanWorkClass.BACKFILL -> backfillWorkerCeiling(inputs)
            // Admission-shape-only: no live producer requests this verdict
            // (ScanWorkClass.ENRICHMENT_FETCH KDoc). Mirrors QUEUE_SCAN's own
            // conservative table rather than BACKFILL's wider one: network-fetch
            // work is further throttled by its own per-host serialization primitive
            // independent of this ceiling, so a modest worker count here
            // is the safe placeholder.
            ScanWorkClass.ENRICHMENT_FETCH -> when {
                inputs.isLowRamDevice -> 1
                inputs.coreCount <= LOW_CORE_COUNT_CEILING -> 1
                else -> 2
            }
            // Reuses backfillWorkerCeiling(inputs) verbatim rather than a
            // separately-tuned table (ScanWorkClass.ENRICHMENT_FINGERPRINT KDoc).
            // Justification: a fingerprint pass decodes the WHOLE
            // file to feed ChromaprintFingerprinter — the same heavy, serial,
            // thermally-significant per-file decode cost BACKFILL's own tiered ceiling was
            // sized for, not QUEUE_SCAN's lighter modest table. No field
            // data yet suggests a distinct tuning is warranted; reusing BACKFILL's proven
            // table is the conservative choice.
            ScanWorkClass.ENRICHMENT_FINGERPRINT -> backfillWorkerCeiling(inputs)
        }

    /** BACKFILL worker-ceiling table:
     *  low-RAM/≤[LOW_CORE_COUNT_CEILING]-core → 1;
     *  [BACKFILL_MID_CORE_CEILING]-core (6) →
     *  [BACKFILL_MID_CORE_WORKER_CEILING] (2, conservative end of the
     *  "2-3" range); else (8-core+)
     *  [BACKFILL_HIGH_CORE_WORKER_CEILING] (4). Exposed `internal` (test
     *  seam) for the same reason [isThermallyHalted] is — the tier
     *  boundaries deserve focused tests independent of the full [decide]
     *  ladder. */
    internal fun backfillWorkerCeiling(inputs: ScanGovernorInputs): Int = when {
        inputs.isLowRamDevice -> 1
        inputs.coreCount <= LOW_CORE_COUNT_CEILING -> 1
        inputs.coreCount <= BACKFILL_MID_CORE_CEILING -> BACKFILL_MID_CORE_WORKER_CEILING
        else -> BACKFILL_HIGH_CORE_WORKER_CEILING
    }

    /** The widen target when decide()'s safe-state
     *  predicate holds. Only high-core (8+) devices widen (4 -> 6); every other
     *  tier returns its ordinary table value unchanged. Always >= backfillWorkerCeiling
     *  (widen only, never narrow). Exposed `internal` (test seam) for
     *  the same reason [backfillWorkerCeiling] is. */
    internal fun goWideBackfillCeiling(inputs: ScanGovernorInputs): Int = when {
        inputs.coreCount <= BACKFILL_MID_CORE_CEILING -> backfillWorkerCeiling(inputs)
        else -> BACKFILL_GO_WIDE_HIGH_CORE_WORKER_CEILING
    }

    /** Single derivation point for BACKFILL's pass-start worker count from live
     *  device state — routes through [decide] so it honors the go-wide widen arm,
     *  the session-demotion shed arm, AND a Halt-at-pass-start (which falls back to
     *  1: a doomed pass spins one worker that abandons on its first per-slice
     *  [decide] check — see [BackfillWorker]). Extracted so the Halt→1 fallback is
     *  unit-testable in isolation. */
    internal fun backfillWorkerCountFromState(inputs: ScanGovernorInputs, fullSpeed: Boolean): Int =
        decide(ScanWorkClass.BACKFILL, inputs, fullSpeed)
            .let { (it as? Verdict.Admitted)?.workerCeiling ?: 1 }
}
