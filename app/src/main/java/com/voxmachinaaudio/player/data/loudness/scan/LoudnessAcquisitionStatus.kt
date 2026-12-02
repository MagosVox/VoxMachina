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
 * Listener-vocabulary translation of the governor's real verdict: a
 * side-effect-free translation from [ScanGovernor.Verdict] /
 * [ScanGovernor.HaltReason] into ONE listener-vocabulary word/phrase —
 * never "governor," "thermal ceiling," "assay," or "worker". A halted
 * scanner must say WHY, including the assay-halt state, in words a listener
 * already understands from elsewhere in the Engine's own copy (a track is
 * "playing"; the device needs to "charge"; it can get "warm").
 */
public enum class LoudnessAcquisitionStatus(public val listenerLabel: String) {
    /** [ScanGovernor.Verdict.Admitted] — acquisition is actively running. */
    MEASURING("Measuring"),

    /** [ScanGovernor.HaltReason.THERMAL_CEILING]. */
    PAUSED_FOR_HEAT("Paused — device is warm"),

    /** [ScanGovernor.HaltReason.NOT_CHARGING]. */
    WAITING_FOR_CHARGER("Waiting for charger"),

    /** [ScanGovernor.HaltReason.ASSAY_IN_FLIGHT] — the Pressing Sheet summon
     *  holds the single-flight decode resource; from the listener's seat
     *  this is simply "a track is being examined while you're looking at
     *  it," which reads most plainly as deferring to what's on screen. */
    PAUSED_DURING_PLAYBACK("Paused — track examination in progress"),

    /** [ScanGovernor.HaltReason.BATTERY_SAVER] / [ScanGovernor.HaltReason.LOW_BATTERY] —
     *  folded into one listener-facing state; the distinction between
     *  "Battery Saver is on" and "battery is below the floor" is a
     *  device-state internal, not a listener-meaningful difference (both
     *  resolve to the same instruction: charge the device). */
    PAUSED_TO_SAVE_BATTERY("Paused to save battery"),

    /**
     * The re-measure (BACKFILL) work is admitted by the device's state but is not running
     * at this moment: it waits for the system to start Backfill's next run (an idle-and-charging window, or the next pass
     * under High-Speed Measurement). Never
     * produced by [fromVerdict]; [forBackfill] returns it. Plain words, no cause the device state does not name.
     */
    WAITING_TO_RESUME("Waiting to resume"),
    ;

    public companion object {
        /**
         * Translate a live [ScanGovernor.Verdict] into a listener-vocabulary
         * status. Side-effect-free — no I/O, no state.
         */
        public fun fromVerdict(verdict: ScanGovernor.Verdict): LoudnessAcquisitionStatus = when (verdict) {
            is ScanGovernor.Verdict.Admitted -> MEASURING
            is ScanGovernor.Verdict.Halt -> when (verdict.reason) {
                ScanGovernor.HaltReason.THERMAL_CEILING -> PAUSED_FOR_HEAT
                ScanGovernor.HaltReason.NOT_CHARGING -> WAITING_FOR_CHARGER
                ScanGovernor.HaltReason.ASSAY_IN_FLIGHT -> PAUSED_DURING_PLAYBACK
                ScanGovernor.HaltReason.BATTERY_SAVER, ScanGovernor.HaltReason.LOW_BATTERY -> PAUSED_TO_SAVE_BATTERY
            }
        }

        /**
         * The ONE status when only stale re-measure work remains: the BACKFILL governor's own
         * verdict (as `BackfillWorker` consults it), read with whether the Backfill work is RUNNING in WorkManager. A halt
         * is its reason; an admitted verdict is [MEASURING] only while the work runs, else [WAITING_TO_RESUME].
         * The queue
         * scan's verdict ([fromVerdict] of QUEUE_SCAN) is never read here: it does not speak for this work.
         */
        public fun forBackfill(verdict: ScanGovernor.Verdict, backfillRunning: Boolean): LoudnessAcquisitionStatus =
            when (verdict) {
                is ScanGovernor.Verdict.Halt -> fromVerdict(verdict)
                is ScanGovernor.Verdict.Admitted -> if (backfillRunning) MEASURING else WAITING_TO_RESUME
            }
    }
}
