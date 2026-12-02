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

package com.voxmachinaaudio.player.engine.output

import com.voxmachinaaudio.player.engine.coordinator.ConnectionState
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorSnapshot
import com.voxmachinaaudio.player.engine.coordinator.HardwareState

/**
 * Pure state machine deriving [OutputPathState] from [CoordinatorSnapshot].
 *
 * Consumes coordinator snapshots as input — does NOT duplicate event handling.
 * TRANSITIONING is time-bounded. JVM-testable (charter.§I.6).
 *
 * The controller tracks state. It does not write silence or control the transport.
 * T13 enforcement during actual output-path switching is an engine concern.
 */
class OutputPathController(
    private val transitionTimeoutMs: Long = 2000L,
) {

    private var currentState: OutputPathState = OutputPathState.IDLE
    private var transitionStartMs: Long = 0L

    /** Current derived output path. */
    val state: OutputPathState get() = currentState

    /**
     * Evaluate the output path from the latest coordinator snapshot.
     *
     * @param snapshot Current coordinator state truth.
     * @param nowMs Current wall-clock time (injectable for testing).
     * @return The derived [OutputPathState].
     */
    fun evaluate(
        snapshot: CoordinatorSnapshot,
        nowMs: Long = System.currentTimeMillis(),
    ): OutputPathState {
        val derived = derive(snapshot, nowMs)
        currentState = derived
        return derived
    }

    private fun derive(
        snapshot: CoordinatorSnapshot,
        nowMs: Long,
    ): OutputPathState = when {
        // No device → IDLE
        snapshot.hardwareState == HardwareState.NO_DEVICE ->
            OutputPathState.IDLE

        // Permission denied → IDLE
        snapshot.hardwareState == HardwareState.DEVICE_ATTACHED_PERMISSION_DENIED ->
            OutputPathState.IDLE

        // Awaiting permission → PERMISSION_PENDING
        snapshot.hardwareState == HardwareState.DEVICE_ATTACHED_NO_PERMISSION ->
            OutputPathState.PERMISSION_PENDING

        // Device permitted + session active → USB_DAC
        snapshot.hardwareState == HardwareState.DEVICE_ATTACHED_PERMITTED
            && snapshot.sessionState.isActive ->
            OutputPathState.USB_DAC

        // Device permitted + connection open + no active session → TRANSITIONING
        snapshot.hardwareState == HardwareState.DEVICE_ATTACHED_PERMITTED
            && snapshot.connectionState == ConnectionState.OPEN
            && !snapshot.sessionState.isActive -> {
            if (currentState != OutputPathState.TRANSITIONING) {
                // Just entered TRANSITIONING — start timeout
                transitionStartMs = nowMs
                OutputPathState.TRANSITIONING
            } else if (nowMs - transitionStartMs > transitionTimeoutMs) {
                // Timeout expired — fall back to IDLE (F12)
                OutputPathState.IDLE
            } else {
                OutputPathState.TRANSITIONING
            }
        }

        // Fallback
        else -> OutputPathState.IDLE
    }
}
