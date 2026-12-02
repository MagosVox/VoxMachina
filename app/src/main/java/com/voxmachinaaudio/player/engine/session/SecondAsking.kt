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

import com.voxmachinaaudio.player.audio.SetInterfaceRefusal

/**
 * When the DAC refuses the interface select at transport open with a
 * transient errno, ask again by re-walking the open sequence, at most twice, after plain waits.
 *
 * Pure and JVM-testable: the walk, the sleep and the stop probe are injected. A first-try success calls
 * [openWithRewalk]'s walk exactly once and never sleeps. A refusal that is not transient (device gone,
 * timeout, other), a refusal that saw any ETIMEDOUT (`timeoutSeen`, whatever its kind), a throw that is not a refusal, an effective attempt cap of 1 (Communion Attempts = 1),
 * or both re-walks spent, ends in [Outcome.Failed] carrying the throw that ended it. A stop seen after a
 * wait ends in [Outcome.Cancelled] before any further transfer.
 */
internal object SecondAsking {

    /** The plain wait before each re-walk: the first, then the second. Their count is the bound. */
    val REWALK_WAITS_MS: List<Long> = listOf(100L, 300L)

    sealed interface Outcome {
        /** A walk completed; the sink is open. */
        data object Opened : Outcome

        /** A stop was requested during a wait; no further walk was made. */
        data object Cancelled : Outcome

        /** The open ended in [error]: the throw of the last walk. */
        data class Failed(val error: Throwable) : Outcome
    }

    /**
     * Runs [walk]; on a transient SET_INTERFACE refusal, re-walks up to [REWALK_WAITS_MS].size times.
     * [effectiveAttemptCap] is the Communion Attempts count in force (override or default): at 1 there is no
     * re-walk. [log] receives the first refusal's errno and attempts once.
     */
    fun openWithRewalk(
        effectiveAttemptCap: Int,
        walk: () -> Unit,
        sleepMs: (Long) -> Unit,
        isStopRequested: () -> Boolean,
        log: (String) -> Unit = {},
    ): Outcome {
        var rewalks = 0
        while (true) {
            try {
                walk()
                return Outcome.Opened
            } catch (e: Exception) {
                val refusal = SetInterfaceRefusal.parse(e.message)
                if (refusal == null ||
                    refusal.kind != SetInterfaceRefusal.Kind.TRANSIENT ||
                    refusal.timeoutSeen ||
                    effectiveAttemptCap <= 1 ||
                    rewalks >= REWALK_WAITS_MS.size
                ) {
                    return Outcome.Failed(e)
                }
                if (rewalks == 0) {
                    log("set_interface refused: errno=${refusal.errno} attempts=${refusal.attempts}; re-walking the open")
                }
                sleepMs(REWALK_WAITS_MS[rewalks])
                rewalks++
                if (isStopRequested()) return Outcome.Cancelled
            }
        }
    }
}
