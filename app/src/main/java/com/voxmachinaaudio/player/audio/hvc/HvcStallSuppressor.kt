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

package com.voxmachinaaudio.player.audio.hvc

/**
 * Per-attach STALL suppressor for HVC SET_CUR transfers.
 *
 * Pathological UAC1 Feature Units may advertise Volume Control in bmaControls but
 * STALL every SET_CUR transfer (returning -1 from
 * [com.voxmachinaaudio.player.audio.hvc.HvcVolumeWriter.setVolumeDb]). Without
 * suppression, Vox would WARN-flood on every rocker press for the session lifetime.
 *
 * This class tracks consecutive failures and suppresses further issuances once
 * [threshold] consecutive failures are observed. Matches Linux `sound/usb/mixer.c`
 * convention of marking a control inactive after repeated failure, applied
 * conservatively (threshold = 3 by default).
 *
 * **Per-attach scope:** [reset] is invoked by [PlaybackService] on
 * EVERY `onDeviceAttached`, regardless of whether a detach was observed first. The
 * earlier "reset only on detach" lifecycle was discovered to latch the suppressor
 * across reattach-without-detach (USB hub re-enumeration that omits a DETACHED
 * broadcast, or device-removed-and-replaced fast enough that Android coalesces the
 * pair). Cross-attach state must not carry.
 *
 * **Thread safety:** [consecutiveFailures] and [isSuppressed] are
 * `@Volatile` because [recordOutcome] runs on `Dispatchers.IO` (writer dispatch),
 * [reset] runs on the broadcast/main thread (attach/detach receivers), and
 * [isSuppressed] is also read from the serviceScope dispatch coroutine. Worst-case
 * race is one extra suppressed SET_CUR — acceptable; the reset-on-attach contract
 * guarantees no permanent latch.
 *
 * **Dead-channel detection:**
 * [recordPerChannelOutcome] maintains independent per-channel consecutive-failure
 * counters for the left (ch 0x01) and right (ch 0x02) channels written by the
 * PER_CHANNEL and BOTH dispatch arms. When one channel reaches [threshold] consecutive
 * failures while its sibling is currently succeeding (sibling counter == 0), a
 * diagnostic signal is returned ONCE per session (one-shot guard per channel). The
 * session suppressor ([isSuppressed] / [recordOutcome]) is untouched by this path —
 * a dead single channel never suppresses a working DAC.
 *
 * **Doctrinal posture:** suppression is runtime-defensive only. The
 * [com.voxmachinaaudio.player.audio.hvc.HvcQuirksStore] entry is NOT rewritten.
 * On the next fresh attach, issuance is attempted again; if it STALLs again, it
 * suppresses again. Listener self-routes via DVC as fallback.
 *
 * @param threshold Number of consecutive failures before suppression activates.
 *                  Default [DEFAULT_THRESHOLD].
 */
internal class HvcStallSuppressor(
    private val threshold: Int = DEFAULT_THRESHOLD,
) {

    companion object {
        /** Default consecutive-failure threshold before suppression activates. */
        const val DEFAULT_THRESHOLD: Int = 3
    }

    // -----------------------------------------------------------------------
    // Session-suppressor state
    // -----------------------------------------------------------------------

    @Volatile
    private var consecutiveFailures: Int = 0

    /** True when issuance is suppressed for this attach. */
    @Volatile
    var isSuppressed: Boolean = false
        private set

    // -----------------------------------------------------------------------
    // Per-channel dead-channel detection state
    // -----------------------------------------------------------------------

    @Volatile
    private var leftConsecutiveFailures: Int = 0

    @Volatile
    private var rightConsecutiveFailures: Int = 0

    /** One-shot guard: true once the left-dead diagnostic has been emitted this session. */
    @Volatile
    private var leftDeadLogged: Boolean = false

    /** One-shot guard: true once the right-dead diagnostic has been emitted this session. */
    @Volatile
    private var rightDeadLogged: Boolean = false

    /**
     * Signals returned by [recordPerChannelOutcome] when a channel latches dead.
     * Null is returned when no new dead-channel condition is detected this call.
     */
    internal enum class DeadChannelSignal {
        /** Left channel (0x01) has reached [threshold] consecutive failures while right succeeds. */
        LEFT_DEAD,
        /** Right channel (0x02) has reached [threshold] consecutive failures while left succeeds. */
        RIGHT_DEAD,
    }

    /**
     * Record the outcome of a per-channel SET_CUR pair (PER_CHANNEL and BOTH arms only).
     *
     * Maintains independent consecutive-failure counters for left and right. When one
     * channel's counter reaches [threshold] AND its sibling counter is 0 (currently
     * succeeding), returns a [DeadChannelSignal] the FIRST time that condition is detected
     * this session (one-shot per channel via [leftDeadLogged] / [rightDeadLogged]).
     * Subsequent calls with the same dead channel return null (no re-flood).
     *
     * Does NOT touch [isSuppressed], [consecutiveFailures], or [recordOutcome]. The
     * session latch is unchanged: a dead single channel never suppresses a working DAC.
     *
     * @param okL True when the left-channel (0x01) SET_CUR transfer succeeded.
     * @param okR True when the right-channel (0x02) SET_CUR transfer succeeded.
     * @return [DeadChannelSignal] if a new dead-channel latch is detected; null otherwise.
     */
    fun recordPerChannelOutcome(okL: Boolean, okR: Boolean): DeadChannelSignal? {
        // Left channel bookkeeping
        if (okL) {
            leftConsecutiveFailures = 0
            leftDeadLogged = false
        } else {
            leftConsecutiveFailures++
        }

        // Right channel bookkeeping
        if (okR) {
            rightConsecutiveFailures = 0
            rightDeadLogged = false
        } else {
            rightConsecutiveFailures++
        }

        // Dead-channel latch detection: threshold reached on one side, sibling is clean,
        // and we have not already emitted the one-shot diagnostic this session.
        if (leftConsecutiveFailures >= threshold && rightConsecutiveFailures == 0 && !leftDeadLogged) {
            leftDeadLogged = true
            return DeadChannelSignal.LEFT_DEAD
        }
        if (rightConsecutiveFailures >= threshold && leftConsecutiveFailures == 0 && !rightDeadLogged) {
            rightDeadLogged = true
            return DeadChannelSignal.RIGHT_DEAD
        }

        return null
    }

    /**
     * Record the outcome of a SET_CUR attempt.
     *
     * - On success ([succeeded] = true): consecutive failure counter resets to 0.
     * - On failure ([succeeded] = false): consecutive failure counter increments;
     *   if [threshold] is reached, [isSuppressed] is set to true.
     *
     * Has no effect if [isSuppressed] is already true.
     *
     * @param succeeded Return value from [HvcVolumeWriter.setVolumeDb] interpreted
     *                  as a boolean: true = non-negative result, false = negative result.
     */
    fun recordOutcome(succeeded: Boolean) {
        if (isSuppressed) return
        if (succeeded) {
            consecutiveFailures = 0
        } else {
            consecutiveFailures++
            if (consecutiveFailures >= threshold) {
                isSuppressed = true
            }
        }
    }

    /**
     * Reset all state. Invoked on every USB attach AND on every detach so the next
     * dispatch window starts clean. Cross-attach state never carries
     */
    fun reset() {
        consecutiveFailures = 0
        isSuppressed = false
        leftConsecutiveFailures = 0
        rightConsecutiveFailures = 0
        leftDeadLogged = false
        rightDeadLogged = false
    }
}
