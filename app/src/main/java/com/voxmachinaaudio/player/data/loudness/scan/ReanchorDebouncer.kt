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

package com.voxmachinaaudio.player.data.loudness.scan

/**
 * Side-effect-free skip-burst debounce decision: a burst of M skips causes <= 1
 * re-anchor and bounded decode-starts.
 *
 * **Note:** [observe] answers "has the debounce window
 * elapsed since the last distinct snapshot," a question whose answer can
 * flip purely with the passage of time. A caller driving this class from a
 * live [kotlinx.coroutines.flow.Flow] MUST re-invoke [observe] periodically
 * (not only on new upstream emissions) or a queue that settles once and
 * never mutates again will never have its post-settle window elapse
 * observed — see [QueueDomainScanner]'s `observeReanchor` KDoc.
 *
 * **The rule:** "re-anchoring is deferred until the playhead has been
 * stable for a short settle window (~2-3 s, tuned constant). A burst of ten
 * skips causes one re-anchor, not ten cancelled decodes."**
 *
 * Not a coroutine — a plain stateful decision object driven by
 * [observe] calls, each carrying an explicit timestamp (never
 * [System.currentTimeMillis] read internally) so the exact debounce timing
 * — including a rapid burst of M distinct snapshots followed by settling —
 * is deterministically unit-testable with a fake clock, no real `delay()`
 * or wall-clock sleep required.
 */
internal class ReanchorDebouncer(
    private val debounceMs: Long,
) {
    private var lastSeen: QueueOrderSnapshot? = null
    private var stableSinceMs: Long = 0L
    private var committed: QueueOrderSnapshot? = null

    /**
     * Observe [snapshot] at [nowMs]. Returns the snapshot that should become
     * the new live anchor, or null if no re-anchor should fire yet (either
     * the debounce window has not elapsed since the last distinct snapshot,
     * or [snapshot] is identical to what is already committed).
     *
     * Every distinct [snapshot] resets the stability clock — a burst of M
     * rapid distinct snapshots inside [debounceMs] of each other therefore
     * never commits any of them until the LAST one in the burst has itself
     * been stable for [debounceMs] (one re-anchor, not ten).
     */
    fun observe(snapshot: QueueOrderSnapshot, nowMs: Long): QueueOrderSnapshot? {
        if (snapshot != lastSeen) {
            lastSeen = snapshot
            stableSinceMs = nowMs
        }
        if (nowMs - stableSinceMs >= debounceMs && committed != snapshot) {
            committed = snapshot
            return snapshot
        }
        return null
    }
}
