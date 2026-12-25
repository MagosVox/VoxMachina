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

// Replaces direct import of engine.queue.QueueManager. The service will
// adapt QueueManager to this interface at the injection site.
// Zero engine.* or audio.* imports.
package com.voxmachinaaudio.player.heretical

/**
 * Queue access interface for the heretical pipeline.
 *
 * Replaces direct [engine.queue.QueueManager] import (complete segregation). The pipeline consumes track identity and advances
 * the queue position exclusively through this interface typed with primitive / common types.
 *
 * The [com.voxmachinaaudio.player.service.PlaybackService] feeds this from
 * `QueueManager`.
 *
 * ## Contract
 * All methods may be called from any thread. Implementations must be thread-safe.
 * [currentTrackUri] returning null signals "no track loaded"; the pipeline must treat
 * this as a stop condition for the pacing loop.
 */
public interface HereticalQueueSource {

    /**
     * URI string of the currently loaded track, or null if no track is queued.
     * The URI is opaque at this interface — the pipeline passes it directly to
     * [android.media.MediaExtractor.setDataSource].
     */
    public val currentTrackUri: String?

    /**
     * Display title of the currently loaded track. Used by [HereticalMediaSyncProjection]
     * for MediaSession metadata. Null when unknown.
     */
    public val currentTrackTitle: String?

    /**
     * Display artist for the currently loaded track. Null when unknown.
     */
    public val currentTrackArtist: String?

    /**
     * Content URI of the album art for the currently loaded track. Null when unknown.
     */
    public val currentTrackAlbumArtUri: String?

    /**
     * The queue's duration of the currently loaded track in milliseconds; -1 if unknown, and always -1 in production
     * (the service adapter). [HereticalMediaSyncProjection] reads it as the display's last fallback;
     * [HereticalQueueWorker]'s content target is the unknown ceiling whatever it returns. The display's stored length
     * is the other accessor, [currentTrackStoredDurationMs].
     */
    public val currentTrackDurationMs: Long

    /**
     * A local library row's stored length of the currently loaded track in milliseconds, for DISPLAY only; -1 if
     * none. [HereticalMediaSyncProjection] shows it only when neither the probe nor the opened source states a length
     * (a raw TrueHD or MLP stream). It never reaches the content target.
     */
    public val currentTrackStoredDurationMs: Long
        get() = -1L

    /**
     * Library song ID of the currently loaded track, or null if not backed by a library
     * entry (e.g. a stream, a freshly-added file not yet scanned). Used by
     * [com.voxmachinaaudio.player.data.sanctum.SanctumWriter.recordHereticalCompletion]
     * to populate `songId` on `axis='heretical_completion'` rows, enabling the
     * `cantorsAnchor` reducer to attribute repeat plays of the same song across pipelines.
     *
     * Default implementation returns null — existing implementations that do not carry a
     * library ID are unaffected by this addition.
     *
     * **Sentinel-vs-sign:** implementers must distinguish the
     * `0L` no-library sentinel from a negative synthetic library id. Every
     * scanned song's id is a NEGATIVE `FilesystemScanPolicy.syntheticId` value; `0L` is the
     * unset/no-library sentinel. A `> 0L` guard would wrongly null valid SAF/library ids —
     * use `!= 0L` (keep the negative synthetic id, null only the `0L` sentinel).
     */
    public val currentTrackSongId: Long?
        get() = null

    /**
     * Returns true if there is a track to advance to on natural completion.
     *
     * - [RepeatMode.OFF] at end-of-queue → false (stop).
     * - [RepeatMode.ONE]                 → true (current track will replay).
     * - [RepeatMode.ALL] at end-of-queue → true (wraps to first).
     * - Mid-queue (any mode)             → true.
     *
     * Callers **must** consult [hasNext] before calling [advance]. Do NOT advance
     * and then test [currentTrackUri] for null — the backing [QueueManager.advance]
     * is a no-op at OFF-end (the index stays on the last track), so [currentTrackUri]
     * remains non-null after a no-op advance, making the null check unreliable.
     *
     * Crosses the segregation seam as a **primitive only** (Boolean — no engine.*
     * type leak). Backed host-side by the host-side QueueManager.nextTrack() oracle != null.
     *
     * Default implementation returns true — existing implementations that do not
     * model end-of-queue are conservative (they advance, even if wrong).
     */
    public fun hasNext(): Boolean = true

    /**
     * Advance the queue to the next track. Called by [HereticalQueueWorker] on natural
     * track completion (source exhausted) to begin the next track.
     *
     * **Callers must consult [hasNext] before calling this method.**
     * At [RepeatMode.OFF]-end, advance() is a **no-op** — [currentTrackUri] stays on
     * the last track (non-null). Testing [currentTrackUri] after advance() cannot
     * distinguish "advanced to next" from "couldn't move".
     *
     * The implementation is expected to be idempotent when called within bounds.
     */
    public fun advance()

    /**
     * Retreat the queue to the previous track. Called by [HereticalQueueWorker] on a
     * skip-previous request.
     *
     * The implementation is expected to be idempotent — retreating before the first track
     * leaves [currentTrackUri] pointing at the first track (no underflow).
     */
    public fun previous()

    /** The stable id of the entry the queue points at; null when unknown. */
    public val currentEntryId: Long?
        get() = null

    /**
     * The stable id of the entry that plays next, as the queue last published it; null when nothing follows or one
     * track repeats. Read without the queue's lock.
     */
    public val publishedNextEntryId: Long?
        get() = null

    /** Move the pointer from [from] to [to], only while it rests on [from] and [to] is still the next entry. */
    public fun advanceIfNext(from: Long, to: Long): Boolean = false
}
