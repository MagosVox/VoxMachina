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
 * Minimal shuffle-resolved play-order projection for the queue-domain
 * scanner.
 *
 * Narrower than [com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot]:
 * carries only the two fields [QueueDomainScanner] actually fans out over
 * (songId play order + current position), so the scanner's re-anchor check
 * (generation-guard idiom, [QueueOrderPublisher] KDoc) is a cheap list/index
 * comparison rather than a comparison over the full diagnostic snapshot
 * (which also carries prewarm state, transition activity, etc. — churn the
 * scanner has no interest in and should not re-anchor on).
 */
data class QueueOrderSnapshot(
    /** Play-order songIds — shuffle-resolved when shuffle is active, raw
     *  order otherwise. Mirrors [com.voxmachinaaudio.player.engine.queue.QueueDisplayEntry.request]'s
     *  `id` field, one entry per [com.voxmachinaaudio.player.engine.queue.QueueDisplayEntry]
     *  in [com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot.displayOrder]
     *  order. */
    val playOrderSongIds: List<Long>,
    /** This queue's generation of [playOrderSongIds] — see
     *  [com.voxmachinaaudio.player.engine.queue.PlaybackQueueCoordinator.currentGeneration].
     *  Not itself used by the scanner's cancellation logic (progress-gated
     *  cancellation reads [QueueDomainScanner] state, not this generation),
     *  but carried so a future consumer can detect a
     *  generation bump independent of an order-list change (e.g. a same-shape
     *  reload). */
    val generation: Long,
    /** Index into [playOrderSongIds] of the currently-playing track, or -1
     *  if the queue is empty. Mirrors
     *  [com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot.currentDisplayIndex]. */
    val currentDisplayIndex: Int,
) {
    companion object {
        val EMPTY = QueueOrderSnapshot(playOrderSongIds = emptyList(), generation = -1L, currentDisplayIndex = -1)
    }
}
