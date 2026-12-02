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

package com.voxmachinaaudio.player.ui.util

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay

/**
 * The sleep timer's remaining time, `max(0, fireAt - now)`, ticking once a second while the caller is composed: the ONE
 * wall-clock countdown idiom. `System.currentTimeMillis()` is not
 * Compose-observable, so a 1 s loop drives the recomputation; the loop ends when the caller leaves composition.
 *
 * The tick is read in the CALLER's scope. Call it from the smallest composable that renders the time (a countdown
 * label), never from a screen body, or each tick recomposes everything around it.
 */
@Composable
internal fun rememberSleepTimerRemainingMs(fireAtEpochMs: Long): Long {
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(1000L)
        }
    }
    return maxOf(0L, fireAtEpochMs - nowMs)
}
