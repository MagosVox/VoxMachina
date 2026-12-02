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

package com.voxmachinaaudio.player.ui.verse

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * What the machine asks the list to do. The leaf implements it over a `LazyListState`; the JVM
 * test implements it as a recorder. The machine never touches a list.
 */
internal interface VerseEffects {
    /** Keep the active group centred (tracking). */
    fun follow(animated: Boolean)

    /** Glide back to the active group, retargeting if one is already running. When it ends normally, report [VerseMachine.onGlideCompleted]. */
    fun glide(animated: Boolean)

    /** Cancel a running glide. */
    fun cancelGlide()
}

/**
 * The stateful shell around [VerseReducer]: it holds the current [VerseState], runs the two
 * timers the reducer's effects ask for (dwell and ceiling) on [scope] with `delay`, so virtual
 * time drives them in tests, and forwards the rest to [effects].
 *
 * Dwell and ceiling are carried in the context, defaulted from [VerseTuning]; neither is
 * ratified here; both are ratified on device. The machine also publishes when each running timer will fire
 * ([dwellDeadlineMs], [ceilingDeadlineMs], on [clockMs]'s clock) so the debug harness can show a
 * countdown; nothing in production reads them.
 *
 * Single-threaded: events are dispatched from the main thread (or the test's single thread).
 * The glide runs in the leaf's own child scope, so a drag that interrupts `animateScrollToItem`
 * (`MutationInterruptedException`) never reaches this scope.
 */
internal class VerseMachine(
    private val scope: CoroutineScope,
    private val contextProvider: () -> VerseContext,
    private val effects: VerseEffects,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    var state: VerseState by mutableStateOf(VerseState())
        private set

    /** When the running dwell fires, on [clockMs]'s clock; [NO_DEADLINE] when none runs. */
    var dwellDeadlineMs: Long by mutableLongStateOf(NO_DEADLINE)
        private set

    /** When the running ceiling fires, on [clockMs]'s clock; [NO_DEADLINE] when none runs. */
    var ceilingDeadlineMs: Long by mutableLongStateOf(NO_DEADLINE)
        private set

    /** The machine's clock, for a readout that counts down to the deadlines. */
    fun nowMs(): Long = clockMs()

    private var dwellJob: Job? = null
    private var ceilingJob: Job? = null

    fun dispatch(event: VerseEvent) {
        val transition = VerseReducer.reduce(state, event, contextProvider())
        state = transition.state
        transition.effects.forEach(::run)
    }

    /** The leaf calls this when a glide ran to its end. */
    fun onGlideCompleted() = dispatch(VerseEvent.GlideCompleted)

    private fun run(effect: VerseEffect) {
        when (effect) {
            is VerseEffect.StartDwell -> {
                dwellJob?.cancel()
                dwellDeadlineMs = clockMs() + effect.ms
                dwellJob = scope.launch {
                    delay(effect.ms)
                    dwellDeadlineMs = NO_DEADLINE
                    dispatch(VerseEvent.DwellElapsed)
                }
            }
            is VerseEffect.StartCeiling -> {
                ceilingJob?.cancel()
                ceilingDeadlineMs = clockMs() + effect.ms
                ceilingJob = scope.launch {
                    delay(effect.ms)
                    ceilingDeadlineMs = NO_DEADLINE
                    dispatch(VerseEvent.CeilingElapsed)
                }
            }
            VerseEffect.CancelTimers -> {
                dwellJob?.cancel()
                ceilingJob?.cancel()
                dwellJob = null
                ceilingJob = null
                dwellDeadlineMs = NO_DEADLINE
                ceilingDeadlineMs = NO_DEADLINE
            }
            VerseEffect.CancelGlide -> effects.cancelGlide()
            is VerseEffect.Glide -> effects.glide(effect.animated)
            is VerseEffect.Follow -> effects.follow(effect.animated)
        }
    }

    companion object {
        const val NO_DEADLINE = Long.MIN_VALUE
    }
}
