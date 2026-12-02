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

import android.content.Context
import android.os.PowerManager

/**
 * The processor hold of a High-Speed library-measurement pass: a partial wake lock. [BackfillPass.run] takes or
 * renews it at each track claim while the battery is at or above the floor ([MeasurementCpuHoldPolicy.mayHold]),
 * releases it at a claim below the floor, and releases it when the pass returns by any exit. Injected into
 * [BackfillPass.run] with a do-nothing default ([NoOpMeasurementCpuHold]), the shape of the discovery lock's provider,
 * so the JVM tests reach it without a framework. The holder alone knows whether it is held; one holder, and so one
 * lock object, serves one pass.
 */
internal interface MeasurementCpuHold {
    /** Takes the hold, or renews it when already held (not reference-counted), for [timeoutMs] from now. */
    fun acquire(timeoutMs: Long)

    /** Releases the hold if it is held; does nothing otherwise. */
    fun release()
}

/** The default: holds nothing. */
internal object NoOpMeasurementCpuHold : MeasurementCpuHold {
    override fun acquire(timeoutMs: Long) = Unit
    override fun release() = Unit
}

/**
 * Production holder: one [PowerManager.PARTIAL_WAKE_LOCK], not reference-counted, created by the first [acquire], so a
 * [release] before any acquire creates nothing. Both calls are synchronized (several workers call them at once).
 * Logs when the lock goes from not held to held and when a release frees a held lock; a renewal logs nothing.
 */
internal class AndroidMeasurementCpuHold(private val context: Context) : MeasurementCpuHold {
    private var wakeLock: PowerManager.WakeLock? = null

    @Synchronized
    override fun acquire(timeoutMs: Long) {
        val lock = wakeLock ?: run {
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, MeasurementCpuHoldPolicy.WAKE_LOCK_TAG)
                .apply { setReferenceCounted(false) }
                .also { wakeLock = it }
        }
        val wasHeld = lock.isHeld
        lock.acquire(timeoutMs)
        if (!wasHeld) android.util.Log.i(LOG_TAG, "BACKFILL measurement CPU hold taken")
    }

    @Synchronized
    override fun release() {
        val lock = wakeLock ?: return
        if (lock.isHeld) {
            lock.release()
            android.util.Log.i(LOG_TAG, "BACKFILL measurement CPU hold released")
        }
    }

    private companion object {
        const val LOG_TAG = "MeasurementCpuHold"
    }
}

/** When the hold may be held, and for how long. */
internal object MeasurementCpuHoldPolicy {
    /** The wake lock's tag, as `dumpsys power` lists it. */
    const val WAKE_LOCK_TAG: String = "VoxMachina::LibraryMeasurement"

    /**
     * The timeout of every acquire and renewal: a backstop, not the control. Ten minutes is the figure Android
     * guarantees a job, and the longest decode on record with four at once is about four minutes. A single decode
     * longer than this outlives the lock and continues without it.
     */
    const val TIMEOUT_MS: Long = 10 * 60 * 1000L

    /** The hold is held only at or above [ScanGovernor.LOW_BATTERY_FLOOR_PERCENT], charging or not. */
    fun mayHold(batteryLevelPercent: Int): Boolean = batteryLevelPercent >= ScanGovernor.LOW_BATTERY_FLOOR_PERCENT
}
