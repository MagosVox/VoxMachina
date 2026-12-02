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

package com.voxmachinaaudio.player.engine.session

import kotlinx.coroutines.flow.StateFlow

/**
 * Contract for a single playback session.
 *
 * No UI logic. No Compose dependency. No ViewModel dependency.
 * No descriptor scanning. No policy selection.
 *
 * The session receives already-settled truth and drives the
 * source → packer → sink → pacing chain for a defined duration.
 *
 * ## Hardware surprise removal
 *
 * If the USB device is physically disconnected during streaming,
 * the sink write will throw and the session will transition to
 * [SessionState.ERROR] with [SessionOutcome.ERROR]. The session
 * is **not reusable** after reaching any terminal state.
 *
 * The session does not attempt reconnection, re-scanning, or
 * connection recreation. The caller (ViewModel or future
 * coordinator) is responsible for:
 * 1. Detecting the terminal ERROR state
 * 2. Closing the now-dead [android.hardware.usb.UsbDeviceConnection]
 * 3. Re-scanning for available devices once hardware state is restored
 * 4. Opening a new connection and creating a new session
 */
interface StreamingSession {

    /** Current lifecycle state. */
    val state: StateFlow<SessionState>

    /** Live composite diagnostics. Null until streaming begins. */
    val snapshots: StateFlow<SessionSnapshot?>

    /**
     * Run the pacing loop. Blocks the calling thread until completion,
     * cancellation, or error.
     *
     * Must be called from [SessionState.IDLE]. Throws [IllegalStateException]
     * if called from any other state.
     *
     * On return, [state] will be one of the terminal states
     * (COMPLETED, CANCELLED, ERROR).
     */
    fun start()

    /**
     * Signal the session to stop. Idempotent — safe to call multiple times
     * or from any state.
     *
     * The pacing loop will exit on its next iteration check, then close
     * source and sink before transitioning to a terminal state.
     */
    fun stop()

    /**
     * Pause the pacing loop. Transport continues receiving silence frames
     * to maintain DAC lock (Law T13). Position ([framesEmitted]) freezes.
     *
     * Idempotent. Only effective when [state] is [SessionState.STREAMING].
     * If called before STREAMING (e.g. during pre-roll), the pause takes
     * effect at the first pacing iteration after pre-roll completes.
     */
    fun pause()

    /**
     * Resume from [SessionState.PAUSED]. Pacing clock is recalibrated
     * to eliminate accumulated pause duration from drift calculations.
     *
     * Idempotent. Only effective when paused.
     */
    fun resume()

    /**
     * Seek to the given frame position. The pacing loop will jump
     * [framesEmitted] atomically, signal the producer to flush
     * and seek, and recalibrate the pacing clock.
     *
     * If called while paused, the seek executes on resume.
     * Completion detection uses [PcmFloatSource.isExhausted] (Law D3),
     * not frame count comparison.
     */
    fun seekTo(framePosition: Long)

    /**
     * [seekTo] carrying the join host's seek-veto stamp ([com.voxmachinaaudio.player.audio.dsd.DsdJoinHost.vetoForSeek])
     * together with the target, as one pair. A session with no join machinery ignores the stamp.
     */
    fun seekTo(framePosition: Long, vetoStamp: Long) = seekTo(framePosition)

    /** Non-null only when [state] is terminal. */
    fun terminalOutcome(): SessionOutcome?

    /** Error message if outcome is [SessionOutcome.ERROR], null otherwise. */
    fun lastError(): String?
}
