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
 * Side-effect-free fan-out order computation for the queue-domain
 * work-stealing scanner.
 *
 * No coroutines, no I/O — a plain function from (queue shape, anchor) to an
 * ordered work list, so the fan-out/work-stealing shape is unit-testable
 * without any scanner machinery running.
 */
internal object QueueFanOut {

    /**
     * One position in the fan-out order.
     *
     * @param displayIndex Index into the play-order list this entry targets.
     * @param direction Which side of the anchor this position fanned out
     *   from — carried for tests/diagnostics only, not consulted by the
     *   scanner's decode logic.
     */
    data class Position(val displayIndex: Int, val direction: Direction)

    enum class Direction { CURRENT, FORWARD, BACKWARD }

    /**
     * Compute the priority-ordered list of display indices a scanner should
     * measure, given a play order of size [size] and current anchor
     * [anchorIndex].
     *
     * **Order: N+1, N-1, N+2, N-2, ... outward, with the
     * current track N queued LAST (behind all near-future/near-past
     * neighbors) — its gain is already latched for the present play,
     * so measuring it only benefits a FUTURE play, never this one.**
     * Workers steal across the anchor when one direction is exhausted
     * (handled implicitly here: if forward or backward runs out of indices
     * first, this function simply stops emitting for that direction and
     * continues the other — a caller draining this list in order
     * automatically "steals" into whichever direction still has entries).
     *
     * @param anchorIndex Current play-order position, or -1 for an empty
     *   queue (returns an empty list).
     * @param size Play-order length. `size <= 0` or [anchorIndex] outside
     *   `0 until size` returns an empty list (no anchor to fan out from).
     */
    fun computeOrder(anchorIndex: Int, size: Int): List<Position> {
        if (size <= 0 || anchorIndex !in 0 until size) return emptyList()

        val ordered = mutableListOf<Position>()
        var forwardOffset = 1
        var backwardOffset = 1
        var forwardExhausted = false
        var backwardExhausted = false

        while (!forwardExhausted || !backwardExhausted) {
            if (!forwardExhausted) {
                val idx = anchorIndex + forwardOffset
                if (idx < size) {
                    ordered.add(Position(idx, Direction.FORWARD))
                    forwardOffset++
                } else {
                    forwardExhausted = true
                }
            }
            if (!backwardExhausted) {
                val idx = anchorIndex - backwardOffset
                if (idx >= 0) {
                    ordered.add(Position(idx, Direction.BACKWARD))
                    backwardOffset++
                } else {
                    backwardExhausted = true
                }
            }
        }

        // Current track queued last — its measurement cannot help
        // the play already in progress, only a future one.
        ordered.add(Position(anchorIndex, Direction.CURRENT))
        return ordered
    }
}
