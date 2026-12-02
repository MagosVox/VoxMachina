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

package com.voxmachinaaudio.player.widget

import android.content.SharedPreferences
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Liveness debounce, extracted for testability.
 *
 * Owns [LesserWitnessRemoteViewsBuilder.PREF_KEY_SESSION_ACTIVE] writes and the
 * [pendingInactiveJob] debounce. Extracted from [LesserWitnessController.onLivenessChanged]
 * so the debounce logic is testable without constructing the full controller (which requires
 * [android.content.Context] + [com.voxmachinaaudio.player.engine.PlaybackEngine]).
 *
 * [LesserWitnessController.onLivenessChanged] delegates here; all other production code
 * goes through the controller's method, not this class directly.
 *
 * @param prefs Widget shared-preferences bag — the same instance held by [LesserWitnessController].
 * @param scope Coroutine scope for the debounce job (serviceScope in production).
 * @param debounceMs Debounce window for inactive transitions. Defaults to
 *   [LesserWitnessController.SESSION_INACTIVE_DEBOUNCE_MS]; injectable for tests.
 * @param onCancelFlicker Suspend callback called when the inactive debounce elapses and the
 *   flicker should stop. In production this is [LesserWitnessController.cancelFlicker]
 *   (a suspend fun); in tests it is a suspend lambda.
 * @param onTriggerUpdate Called when a pref write completes and a full RemoteViews update
 *   should be dispatched. In production this is [LesserWitnessController.triggerFullUpdate].
 */
internal class LesserWitnessLivenessDebounce(
    private val prefs: SharedPreferences,
    private val scope: CoroutineScope,
    private val debounceMs: Long = 600L,
    private val onCancelFlicker: suspend (String) -> Unit = {},
    private val onTriggerUpdate: () -> Unit,
) {
    private companion object {
        private const val TAG = "LesserWitness"
    }

    /** Pending inactive-flip debounce job. Mirrors the pendingInactiveJob in the controller. */
    @Volatile
    var pendingInactiveJob: Job? = null

    /**
     * Apply a liveness change.
     *
     * Live=true: cancel any pending inactive job and immediately write true.
     * Live=false: cancel any pending inactive job, then schedule a deferred write after
     * [debounceMs]. The deferred write picks an aphorism and writes false.
     * If live=true arrives before the delay elapses, the deferred write is cancelled.
     */
    fun onLivenessChanged(live: Boolean) {
        Log.d(TAG, "LivenessDebounce.onLivenessChanged -> $live")
        if (live) {
            pendingInactiveJob?.cancel()
            pendingInactiveJob = null
            prefs.edit()
                .putBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_SESSION_ACTIVE, true)
                .apply()
            onTriggerUpdate()
        } else {
            pendingInactiveJob?.cancel()
            pendingInactiveJob = scope.launch {
                delay(debounceMs)
                onCancelFlicker("liveness inactive (deferred)")
                val aphorism = LesserWitnessAphorismPool.pick(prefs)
                prefs.edit()
                    .putBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_SESSION_ACTIVE, false)
                    .putString(LesserWitnessRemoteViewsBuilder.PREF_KEY_CURRENT_APHORISM, aphorism)
                    .apply()
                onTriggerUpdate()
            }
        }
    }
}
