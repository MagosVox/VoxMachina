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

package com.voxmachinaaudio.player.ui.screens

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How long an awaited submit waits before its button label gives way to an indicator. The ONE definition. */
internal const val INDICATOR_AFTER_MS = 400L

/**
 * The wait machine behind a dialog that submits and then WAITS for a typed answer: the folder playlist's create and its rename. One holder for the three facts a waiting dialog
 * needs, so the two cannot drift:
 * - [busy]: a submit is in flight; every control of the dialog is inert and it does not close on its own;
 * - [indicator]: the wait has passed [INDICATOR_AFTER_MS], so the label may give way to an indicator (a quick
 *   answer never flashes one); [showIndicator] is `busy && indicator`;
 * - [refusal]: the typed refusal the last submit was answered with, shown inline; cleared when the listener
 *   edits ([clearRefusal]) or submits again.
 *
 * The submit runs in the [scope] it is given. A caller whose dialog must survive a host swap hands a scope
 * that outlives the swap (the create flow's, beside its state); the rename dialog hands its own.
 */
@Stable
internal class AwaitedSubmit(
    private val scope: CoroutineScope,
    private val indicatorAfterMs: Long = INDICATOR_AFTER_MS,
) {
    var busy: Boolean by mutableStateOf(false)
        private set
    var indicator: Boolean by mutableStateOf(false)
        private set
    var refusal: String? by mutableStateOf(null)
        private set

    val showIndicator: Boolean get() = busy && indicator

    /**
     * Runs [action]; it returns null when it succeeded (then [onSuccess] runs, still [busy], so the dialog
     * never re-enables before it is closed) or the refusal text to show. A submit while one is in flight is
     * ignored. [busy] and [indicator] fall when the action ends, however it ends.
     */
    fun submit(action: suspend () -> String?, onSuccess: () -> Unit = {}) {
        if (busy) return
        busy = true
        indicator = false
        refusal = null
        scope.launch {
            val timer = launch {
                delay(indicatorAfterMs)
                indicator = true
            }
            try {
                val refused = action()
                if (refused == null) onSuccess() else refusal = refused
            } finally {
                timer.cancel()
                indicator = false
                busy = false
            }
        }
    }

    /** The listener edited the name: a shown refusal no longer describes what they have typed. */
    fun clearRefusal() {
        refusal = null
    }
}
