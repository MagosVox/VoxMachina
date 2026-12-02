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

import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Encapsulates sleep timer coroutine logic for [PlaybackService].
 *
 * Extracted as a testable unit because [PlaybackService] extends [android.app.Service]
 * and cannot be constructed standalone on the JVM test runner — its `engine` field is
 * `lateinit` and would throw on any direct timer call in test. This controller holds the
 * coroutine scope, state, and hook; [PlaybackService] instantiates it with a pause
 * callback that calls `engine.pause()` directly.
 *
 * **Test harness:** construct with a [CoroutineScope] backed by [kotlinx.coroutines.test.StandardTestDispatcher],
 * pass a callback that increments a counter instead of calling the engine, and control
 * virtual time via `advanceTimeBy`. The [sleepTimerFireHook] seam provides structural
 * proof that the post-delay block was reached without requiring MockK.
 *
 * @param scope      Coroutine scope for timer jobs. In production: [PlaybackService.serviceScope]
 *                   (FGS-lifetime). In tests: a [CoroutineScope] backed by [StandardTestDispatcher].
 * @param onPause    Callback invoked when the timer fires naturally (after `delay()`).
 *                   In production: `{ engine.pause() }`. In tests: a counter lambda.
 */
internal class SleepTimerController(
    private val scope: CoroutineScope,
    private val onPause: () -> Unit,
) {

    private val _state = MutableStateFlow<SleepTimerState>(SleepTimerState.Idle)

    /** Current timer state. Exposed as [StateFlow] for [PlaybackService.sleepTimerState]. */
    val state: StateFlow<SleepTimerState> = _state.asStateFlow()

    private var timerJob: Job? = null

    /**
     * Test-only hook called immediately after [onPause] in the sleep timer coroutine.
     * Because the call sits on the line AFTER [onPause] inside the same coroutine body,
     * the hook fires if and only if the post-`delay()` block was reached — i.e., the
     * timer fired naturally rather than being cancelled. Tests count timer-fire events
     * as the structurally-equivalent observation of the Premature End invariant.
     *
     * Production value is always null; `internal` visibility makes it reachable from the
     * same-module test source root. Set via direct assignment in test `@Before`; cleared
     * in `@After`.
     */
    @VisibleForTesting
    internal var fireHook: (() -> Unit)? = null

    /**
     * Starts or replaces the sleep timer for [minutes] minutes.
     *
     * @throws IllegalArgumentException if [minutes] is outside
     *   `[PlaybackService.SLEEP_TIMER_MIN_MINUTES, PlaybackService.SLEEP_TIMER_MAX_MINUTES]`.
     */
    fun setSleepTimer(minutes: Int) {
        require(minutes in PlaybackService.SLEEP_TIMER_MIN_MINUTES..PlaybackService.SLEEP_TIMER_MAX_MINUTES) {
            "Sleep timer duration must be in ${PlaybackService.SLEEP_TIMER_MIN_MINUTES}..${PlaybackService.SLEEP_TIMER_MAX_MINUTES} minutes"
        }
        timerJob?.cancel()
        val durationMs = minutes * 60_000L
        val fireAt = System.currentTimeMillis() + durationMs
        _state.value = SleepTimerState.Active(durationMs, fireAt)
        timerJob = scope.launch {
            delay(durationMs)
            onPause()
            fireHook?.invoke()  // service-tier internal hook invoked alongside `engine.pause()` in the sleep timer coroutine on PlaybackService
            _state.value = SleepTimerState.Idle
            timerJob = null
        }
    }

    /**
     * Adds [addMinutes] to the remaining time of an active timer.
     * No-op if state is [SleepTimerState.Idle].
     *
     * **Clamped:** the resulting duration is clamped to
     * `[PlaybackService.SLEEP_TIMER_MIN_MINUTES, PlaybackService.SLEEP_TIMER_MAX_MINUTES]`
     * via `coerceIn`. Callers that pass an [addMinutes] that would push remaining time
     * past the ceiling land exactly at the ceiling — no error, no warning. The clamp is
     * the defense; callers should not rely on linear arithmetic past the boundary.
     *
     * @throws IllegalArgumentException if [addMinutes] is not positive.
     */
    fun extendSleepTimer(addMinutes: Int) {
        val current = _state.value
        if (current !is SleepTimerState.Active) return
        require(addMinutes > 0) { "Extend duration must be positive" }
        val remainingMs = (current.fireAtEpochMs - System.currentTimeMillis()).coerceAtLeast(0L)
        val newDurationMs = remainingMs + addMinutes * 60_000L
        val newMinutes = (newDurationMs / 60_000L)
            .toInt()
            .coerceIn(PlaybackService.SLEEP_TIMER_MIN_MINUTES, PlaybackService.SLEEP_TIMER_MAX_MINUTES)
        setSleepTimer(newMinutes)
    }

    /**
     * Cancels the running sleep timer without affecting playback.
     * Playback continues — pause is never called outside the coroutine body (invariant).
     */
    fun cancelSleepTimer() {
        timerJob?.cancel()
        timerJob = null
        _state.value = SleepTimerState.Idle
    }
}
