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

import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The published view of the Android path's queue: [snapshot] is built in [scope] on each signal, and is null while that
 * path does not own the output.
 */
internal fun publishQueueView(
    signals: Flow<Unit>,
    scope: CoroutineScope,
    snapshot: () -> QueueSnapshot?,
): StateFlow<QueueSnapshot?> {
    val view = MutableStateFlow<QueueSnapshot?>(null)
    scope.launch { signals.collect { view.value = snapshot() } }
    return view.asStateFlow()
}

/** [engine]'s diagnostics with the queue of whichever path owns the output: [lane] when it is published. */
internal fun diagnosticsWithLaneQueue(engine: PlaybackDiagnostics, lane: QueueSnapshot?): PlaybackDiagnostics =
    if (lane == null) engine else engine.copy(queue = lane)
