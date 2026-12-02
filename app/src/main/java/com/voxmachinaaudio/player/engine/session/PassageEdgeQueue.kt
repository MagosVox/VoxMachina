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

/**
 * One deployed edge: the emitted frame at which a crossfade's single normalization change reaches
 * the wire. Immutable, so the published pair can carry it to other threads.
 *
 * [snapshot] (HARDWARE only) is the outgoing track's normalization state, the `displayed` value class and never a dB; it travels with
 * its entry and is read only by the resolver ([PassageEdgeQueue.heldSnapshot]). Null for an entry created under DIGITAL.
 * [moved] is true when the edge lies past its crossfade's start, into a quieter track: the skip's withdrawal is capped there
 * ([PassageEdgeQueue.firstMovedHeldEdgeFrames]). It mirrors the native entry's flag only for a placed distance above 0: natively a
 * Delta = 0 skip move also sets the bit, the Kotlin copy does not. That difference has no effect, for two reasons. The Kotlin `moved` steers
 * the cap only for snapshot-bearing entries, which exist only under HARDWARE, where no native entry is moved, so no native flag is mirrored
 * there. And a later cut is at least W, so a Delta = 0 entry (edge W) lies at or behind it, taken by [PassageEdgeQueue.takeAtOrBehind],
 * and is never the first moved entry beyond it.
 */
internal class PassageEdge(
    val edgeFrames: Long,
    val snapshot: com.voxmachinaaudio.player.engine.gain.DisplayedNormalization? = null,
    val moved: Boolean = false,
)

/**
 * What other threads read of the [PassageEdgeQueue]: the front entry (null when the queue is empty) and whether it is pending,
 * i.e. the queue is not empty and the deployed position has not reached the front edge. Immutable; replaced whole, as
 * `skipFadeActive` is published.
 */
internal class PassageEdgeState(val front: PassageEdge?, val pending: Boolean) {
    companion object {
        val NONE = PassageEdgeState(null, false)
    }
}

/**
 * The session's queue of deployed edges, oldest first: one entry per crossfade with unequal levels when the sink carries
 * normalization. **Owned by the pacing thread alone**; every other thread reads [published], one `@Volatile` immutable pair.
 *
 * Admission caps each fade at half its track, so edges arrive in wire order: the queue appends at the back and pops from the
 * front. The pacing thread republishes at every [append], [replaceNewest], [takeAtOrBehind], pop and [clear], and on each [settle]; a pop republishes before
 * [settle] hands the entry to its `fire`. The per-chunk compare allocates nothing while the queue is unchanged: the pair is replaced only
 * when it changes, and [settle]'s `fire` is not inline, so the caller passes one held in a field rather than a lambda built at each call.
 * [takeAtOrBehind] allocates its result list; it runs once per skip, not per chunk.
 */
internal class PassageEdgeQueue {
    private val entries = ArrayDeque<PassageEdge>()

    /** The pair other threads read. Written on the pacing thread only. */
    @Volatile var published: PassageEdgeState = PassageEdgeState.NONE
        private set

    /** True when no edge is queued. Pacing thread only. */
    fun isEmpty(): Boolean = entries.isEmpty()

    /** Queue [edge] behind the others and republish. The three figures are [edgeCrossed]'s, read by the caller at this instant. */
    fun append(edge: PassageEdge, emittedFrames: Long, sourceDepthBytes: Int, bytesPerFrame: Int) {
        entries.addLast(edge)
        publish(emittedFrames, sourceDepthBytes, bytesPerFrame)
    }

    /**
     * Set the newest entry's edge to [edge]'s frame and republish; nothing when the queue is empty. **The entry keeps its snapshot**:
     * only the frame is replaced. The skip's entry is armed at `Long.MAX_VALUE` by the cut's hand-over and set to its frame by
     * the level callback at the mix's first byte. The three figures are [edgeCrossed]'s, read by the caller at this instant.
     */
    fun replaceNewest(edge: PassageEdge, emittedFrames: Long, sourceDepthBytes: Int, bytesPerFrame: Int) {
        if (entries.isEmpty()) return
        val old = entries[entries.lastIndex]
        entries[entries.lastIndex] = PassageEdge(edge.edgeFrames, old.snapshot, edge.moved)
        publish(emittedFrames, sourceDepthBytes, bytesPerFrame)
    }

    /**
     * The snapshot the HARDWARE resolver answers: the front entry's, while the published front is pending; null otherwise, and the resolver then
     * reads `displayed`. Any thread; reads only [published].
     */
    fun heldSnapshot(): com.voxmachinaaudio.player.engine.gain.DisplayedNormalization? {
        val state = published
        if (!state.pending) return null
        return state.front?.snapshot
    }

    /**
     * The edge of the first queued entry that holds a snapshot and is moved (into a quieter track), in the emitted-frame domain; null when none,
     * and for an armed edge (`Long.MAX_VALUE`). The skip's withdrawal caps its copy there. Pacing thread only.
     */
    fun firstMovedHeldEdgeFrames(): Long? =
        entries.firstOrNull { it.moved && it.snapshot != null && it.edgeFrames != Long.MAX_VALUE }?.edgeFrames

    /**
     * The skip's withdrawal mirror (HARDWARE): removes and returns, oldest first, every entry whose edge lies at or behind [cutFrames], the
     * emitted frame of the withdrawal's cut. The native FIFO keeps such an entry and pops only those beyond the cut; the cut keeps it
     * the same way, handing it back to [append] re-based to the new domain. The queue then holds only the entries beyond the cut, so the
     * heard-state resolver answers the first of them, or `displayed` when none. Edges are in wire order, so the removed entries are a prefix.
     * Republishes with the three figures [edgeCrossed] takes, read BEFORE the withdrawal. Pacing thread only.
     */
    fun takeAtOrBehind(cutFrames: Long, emittedFrames: Long, sourceDepthBytes: Int, bytesPerFrame: Int): List<PassageEdge> {
        val kept = ArrayList<PassageEdge>()
        while (entries.isNotEmpty() && entries.first().edgeFrames <= cutFrames) kept.add(entries.removeFirst())
        if (kept.isNotEmpty()) publish(emittedFrames, sourceDepthBytes, bytesPerFrame)
        return kept
    }

    /** Drop every edge without firing any, and republish the empty pair. The disposal's clear. */
    fun clear() {
        entries.clear()
        published = PassageEdgeState.NONE
    }

    /**
     * The per-chunk compare: pops every front entry whose edge the deployed position has crossed, once each, handing it to [fire]
     * after the pair has been republished without it; then republishes the pair for the entries that remain.
     */
    fun settle(emittedFrames: Long, sourceDepthBytes: Int, bytesPerFrame: Int, fire: (PassageEdge) -> Unit) {
        while (true) {
            val front = entries.firstOrNull() ?: break
            if (!edgeCrossed(emittedFrames, sourceDepthBytes, bytesPerFrame, front.edgeFrames)) break
            entries.removeFirst()
            publish(emittedFrames, sourceDepthBytes, bytesPerFrame)
            fire(front)
        }
        publish(emittedFrames, sourceDepthBytes, bytesPerFrame)
    }

    private fun publish(emittedFrames: Long, sourceDepthBytes: Int, bytesPerFrame: Int) {
        val front = entries.firstOrNull()
        val pending = front != null && !edgeCrossed(emittedFrames, sourceDepthBytes, bytesPerFrame, front.edgeFrames)
        val current = published
        if (current.front !== front || current.pending != pending) published = PassageEdgeState(front, pending)
    }

    companion object {
        /**
         * The edge test, pure: the deployed position (emitted frames less the sink's source depth in frames, the cursor the
         * boundary marker pops against) has reached [edgeFrames]. An edge of `Long.MAX_VALUE` is never crossed.
         */
        fun edgeCrossed(emittedFrames: Long, sourceDepthBytes: Int, bytesPerFrame: Int, edgeFrames: Long): Boolean =
            emittedFrames - sourceDepthBytes.toLong() / maxOf(1, bytesPerFrame) >= edgeFrames
    }
}
