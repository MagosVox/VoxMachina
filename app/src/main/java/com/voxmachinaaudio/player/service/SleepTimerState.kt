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

package com.voxmachinaaudio.player.service

/**
 * State of the sleep timer hosted in [PlaybackService].
 *
 * **Lifecycle contract:** timer runs in [PlaybackService.serviceScope] (FGS-lifetime),
 * NOT in any composable or ViewModel lifecycle. The timer survives tab navigation AND
 * Activity destruction (back-press, swipe-dismiss from Recents, configuration change).
 * Cross-tab awareness is provided by the dropdown-menu countdown label.
 *
 * **Premature End preserves playback:** only the natural delay completion (state [Active]
 * → [Idle] via coroutine body) invokes `engine.pause()`. Cancellation of the Job
 * via [PlaybackService.cancelSleepTimer], [PlaybackService.setSleepTimer] replacement,
 * or [PlaybackService.extendSleepTimer] never calls pause.
 *
 * **Engine-vs-display clock-skew gap:** [Active.fireAtEpochMs] is a wall-clock epoch used
 * only by the display countdown. The engine's `delay()` uses `SystemClock.elapsedRealtime`
 * (monotonic) under the hood — NTP wall-clock adjustments cannot affect the fire time,
 * but may transiently desynchronize the display countdown.
 */
sealed interface SleepTimerState {
    /** No active sleep timer. */
    data object Idle : SleepTimerState

    /**
     * Sleep timer running.
     *
     * @param durationMs   The originally-set duration in milliseconds.
     * @param fireAtEpochMs Wall-clock epoch (ms) at which the engine will be paused.
     *                      Display countdown = `max(0L, fireAtEpochMs - System.currentTimeMillis())`.
     */
    data class Active(val durationMs: Long, val fireAtEpochMs: Long) : SleepTimerState
}
