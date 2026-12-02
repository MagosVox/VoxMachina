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

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import com.voxmachinaaudio.player.VoxLog

/**
 * Thin Android-API shell over [ScanGovernor].
 *
 * **Deliberately minimal.**
 * This class does exactly one thing: read the live system state into a
 * [ScanGovernor.ScanGovernorInputs] snapshot. It contains no admission logic
 * of its own — every branch lives in [ScanGovernor.decide].
 *
 * **Resume-hysteresis dwell tracking.**
 * [ScanGovernor] needs [ScanGovernor.ScanGovernorInputs.msSinceThermalRecovery],
 * a duration, not an instant — this class is the one place that instant is
 * recorded, via [thermalRecoveryAtMs]. **The field records ONLY an observed
 * halting-to-recovered transition** — it stays `null` ("no thermal halt has
 * ever been observed") until [updateDwellTimer] actually witnesses a
 * SEVERE/CRITICAL reading followed by a non-halting one. A fresh shell on a
 * stone-cold device that has never once read as halting therefore reports
 * `null` forever, never a synthetic `~0` dwell (a first-poll seed would
 * masquerade as a just-recovered-from-halt reading, so [ScanGovernor.isThermallyHalted]
 * would read a live THERMAL_CEILING halt on a device that was never hot).
 * Read (as an elapsed duration) on every [snapshot] call. `@Volatile` —
 * polled from whichever thread calls [snapshot], written from the same poll,
 * no concurrent-writer scenario exists (each real caller —
 * [BackfillWorker.doWork], [LoudnessAcquisitionController] — constructs its
 * OWN instance and is the sole poller of that instance), but the field is
 * marked defensively in case a future caller polls from more than one
 * thread.
 *
 * **Callers.** [BackfillWorker.doWork] and
 * [LoudnessAcquisitionController] each construct their own
 * [AndroidScanGovernorInputs] instance and call [snapshot] on their own
 * cadence — this class has no timer and no listener registration
 * lifecycle OF ITS OWN. [PowerManager]'s
 * `addThermalStatusListener` is registered ABOVE this class:
 * [LoudnessAcquisitionController]
 * (not this shell) owns that registration (see that class's own KDoc,
 * "Governor thermal listener registration") and calls [snapshot] on its own
 * poll cadence — the listener is a promptness optimization layered over
 * this shell's poll-only reads, never a replacement for them (this class's
 * own poll-fallback posture, described below, is the
 * sole thermal-freshness mechanism below API 29 or if listener registration
 * fails). [BackfillWorker] never registers a listener at all (its own
 * per-run governor check is already poll-driven by construction — a
 * WorkManager-scheduled one-shot pass has no live callback to attach a
 * listener to). [snapshot] itself POLLS [PowerManager.getCurrentThermalStatus]
 * on demand (the poll fallback, an OEM-variance hedge
 * for the thermal input) — so this class remains constructible and
 * exercisable in isolation (e.g. a diagnostic/manual test) without
 * registering any system callback that would need explicit teardown.
 */
internal class AndroidScanGovernorInputs(
    private val context: Context,
    /** Monotonic clock for the thermal dwell: a wall-clock step must not
     *  shorten or lengthen the cooldown. The dwell is never persisted. */
    private val elapsedRealtime: () -> Long = android.os.SystemClock::elapsedRealtime,
) {
    companion object {
        private const val TAG = "ScanGovernorInputs"
    }

    @Volatile private var thermalRecoveryAtMs: Long? = null
    @Volatile private var wasHaltingLastPoll: Boolean = false

    /**
     * Read the current device state into a [ScanGovernor.ScanGovernorInputs]
     * snapshot. Safe to call from any thread; each call is an independent
     * poll (no caching beyond the resume-hysteresis dwell timestamp
     * described in the class KDoc).
     *
     * @param sessionActive Live playback-session state — not read from a
     *   system API, threaded through from the caller
     *   ([com.voxmachinaaudio.player.engine.PlaybackEngine.sessionActive])
     *   because this shell has no engine reference.
     * @param assayInFlight Live single-flight-broker state — threaded through
     *   from [LoudnessDecodeBroker] by the same reasoning.
     */
    fun snapshot(
        sessionActive: Boolean,
        assayInFlight: Boolean,
    ): ScanGovernor.ScanGovernorInputs {
        val thermalStatus = readThermalStatus()
        updateDwellTimer(thermalStatus)

        return ScanGovernor.ScanGovernorInputs(
            isCharging = readIsCharging(),
            batteryLevelPercent = readBatteryLevelPercent(),
            isPowerSaveMode = readIsPowerSaveMode(),
            coreCount = Runtime.getRuntime().availableProcessors(),
            isLowRamDevice = readIsLowRamDevice(),
            thermalStatus = thermalStatus,
            msSinceThermalRecovery = thermalRecoveryAtMs?.let {
                elapsedRealtime() - it
            },
            sessionActive = sessionActive,
            assayInFlight = assayInFlight,
            isInteractive = readIsInteractive(),
        )
    }

    /**
     * Poll-read [PowerManager.isInteractive], the
     * SAME poll-only idiom as every other read in this class (no listener
     * registration; class KDoc). A device with no readable [PowerManager]
     * (should not occur on a real device, defensive only) degrades to
     * `true` — the CONSERVATIVE direction: [ScanGovernor.decide]'s BACKFILL
     * worker widening applies only while this reads `false`, so "assume
     * interactive" keeps an unreadable signal from widening the worker count,
     * mirroring [readThermalStatus]'s "degrade to safest-for-the-consuming-gate"
     * posture.
     */
    private fun readIsInteractive(): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return true
        return try {
            pm.isInteractive
        } catch (e: Exception) {
            VoxLog.e(TAG, "isInteractive read failed, degrading to true (conservative — keeps the worker widening from applying): ${e.message}", e)
            true
        }
    }

    /**
     * Records the wall-clock instant [thermalStatus] first reads as
     * ≤LIGHT **after an actually-observed halting reading**, so
     * [ScanGovernor]'s resume-hysteresis dwell timer has a start point.
     * Resets to `null` the moment a halting reading recurs — a fresh
     * SEVERE/CRITICAL reading always restarts the cooldown from zero, never
     * "banks" prior dwell time.
     *
     * The dwell timer starts ONLY on a
     * genuine `wasHaltingLastPoll == true` transition (this poll is
     * non-halting AND the immediately-prior poll — tracked across this
     * shell's lifetime, not "unknown at construction" — WAS halting).
     * Seeding whenever [thermalRecoveryAtMs] reads `== null` ALONE would be
     * true on the very first poll of this shell's lifetime regardless of
     * whether any halting reading had ever been observed: on a stone-cold
     * device that has never once read SEVERE/CRITICAL, that first poll
     * would stamp `now`, and [ScanGovernor.isThermallyHalted] would read
     * `msSinceThermalRecovery ≈ 0 < RESUME_COOLDOWN_MS` as a LIVE
     * thermal halt — a fresh shell (one per [BackfillWorker.doWork] run)
     * would halt at its very first governor check, every pass, forever, on a
     * device that was never hot. A first poll ever, or any run of non-halting
     * polls with no halting reading ever observed since construction, leaves
     * [thermalRecoveryAtMs] at its initial `null` — "no thermal halt has
     * ever been observed" — which [ScanGovernor.decide]/[ScanGovernor.isThermallyHalted]
     * already treat as "no active hysteresis window" (see that predicate's
     * own KDoc).
     */
    private fun updateDwellTimer(thermalStatus: ScanGovernor.ThermalStatus) {
        val isHalting = thermalStatus.isHalting()
        if (isHalting) {
            thermalRecoveryAtMs = null
        } else if (wasHaltingLastPoll) {
            // The immediately-prior poll (observed by THIS shell, since
            // construction) was halting — this is a genuine drop to ≤LIGHT.
            // Start the dwell timer now. A first-poll-ever or an
            // already-non-halting run of polls does NOT hit this branch —
            // thermalRecoveryAtMs stays null, correctly meaning "no halt
            // observed to recover from."
            thermalRecoveryAtMs = elapsedRealtime()
        }
        wasHaltingLastPoll = isHalting
    }

    private fun readThermalStatus(): ScanGovernor.ThermalStatus {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return ScanGovernor.ThermalStatus.NONE
        return try {
            when (pm.currentThermalStatus) {
                PowerManager.THERMAL_STATUS_NONE -> ScanGovernor.ThermalStatus.NONE
                PowerManager.THERMAL_STATUS_LIGHT -> ScanGovernor.ThermalStatus.LIGHT
                PowerManager.THERMAL_STATUS_MODERATE -> ScanGovernor.ThermalStatus.MODERATE
                PowerManager.THERMAL_STATUS_SEVERE -> ScanGovernor.ThermalStatus.SEVERE
                PowerManager.THERMAL_STATUS_CRITICAL,
                PowerManager.THERMAL_STATUS_EMERGENCY,
                PowerManager.THERMAL_STATUS_SHUTDOWN,
                -> ScanGovernor.ThermalStatus.CRITICAL
                else -> ScanGovernor.ThermalStatus.NONE
            }
        } catch (e: Exception) {
            // OEM thermal-API divergence hedge. Safe degradation:
            // an unreadable thermal state is treated as NONE, never as a
            // silent crash; this is conservative-permissive rather than
            // conservative-restrictive.
            VoxLog.e(TAG, "Thermal status read failed, degrading to NONE: ${e.message}", e)
            ScanGovernor.ThermalStatus.NONE
        }
    }

    private fun readIsPowerSaveMode(): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return false
        return try {
            pm.isPowerSaveMode
        } catch (e: Exception) {
            VoxLog.e(TAG, "Power-save-mode read failed, degrading to false: ${e.message}", e)
            false
        }
    }

    private fun readIsLowRamDevice(): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return false
        return try {
            am.isLowRamDevice
        } catch (e: Exception) {
            VoxLog.e(TAG, "isLowRamDevice read failed, degrading to false: ${e.message}", e)
            false
        }
    }

    /**
     * Battery charging + level are read via the sticky
     * `ACTION_BATTERY_CHANGED` intent (registerReceiver with a null receiver
     * — the documented sticky-intent poll idiom), not
     * [BatteryManager.isCharging] / [BatteryManager.EXTRA_LEVEL] from a
     * long-lived receiver registration — this class registers no battery
     * receiver of its own (class KDoc: poll-only reads throughout) and a
     * one-shot poll is exactly what the sticky intent is for.
     */
    private fun readIsCharging(): Boolean {
        val status = stickyBatteryIntent()?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }

    private fun readBatteryLevelPercent(): Int {
        val intent = stickyBatteryIntent() ?: return 100
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return 100
        return ((level.toFloat() / scale.toFloat()) * 100f).toInt().coerceIn(0, 100)
    }

    private fun stickyBatteryIntent(): Intent? = try {
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    } catch (e: Exception) {
        VoxLog.e(TAG, "Sticky battery intent read failed: ${e.message}", e)
        null
    }
}
