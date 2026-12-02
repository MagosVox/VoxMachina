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

package com.voxmachinaaudio.player.audio.scrobble

/**
 * A scrobble submission target (Last.fm, ListenBrainz, etc.).
 *
 * Real-time interface used by [ScrobbleOrchestrator] for Now Playing
 * updates. Batch submission for the offline queue is handled separately by
 * [com.voxmachinaaudio.player.audio.scrobble.ScrobbleSubmissionWorker]
 * via the service API clients directly — this interface does not expose
 * submitPending.
 *
 * Implementations must be safe to call from a coroutine on Dispatchers.IO.
 *
 * [isEnabled] is the contract surface for the orchestrator's pre-filter.
 * Each target binds an [enabledProvider] lambda at construction; the
 * interface exposes the result so [ScrobbleOrchestrator] can filter without
 * coupling to the provider lambda.
 *
 * [isInterested] sits alongside [isEnabled] — a SEPARATE per-CALL gate
 * (payload shape), not a user-toggle gate (device state). The Subsonic
 * target is the first implementation to override it.
 */
interface ScrobbleTarget {
    val serviceId: String

    /**
     * Returns true when this target is currently enabled by the user.
     * The orchestrator pre-filters [ScrobbleOrchestrator.dispatchThresholdReached] against
     * this value — disabled targets receive neither a DAO row nor a nowPlaying call.
     * Defaults to false so targets that do not override are safely silent.
     */
    fun isEnabled(): Boolean = false

    /**
     * Returns true iff this target can act on [meta] AT ALL — distinct from
     * [isEnabled] (a user toggle, device-level) — evaluated per dispatched
     * event against the payload itself. [ScrobbleOrchestrator.dispatchThresholdReached]
     * pre-filters on `isEnabled() && isInterested(meta)` before BOTH the DAO
     * insert and the [nowPlaying] call, identically to the [isEnabled] gate.
     *
     * Defaults to true: Last.fm/ListenBrainz accept any admitted metadata
     * unconditionally and never override this. The Subsonic target
     * overrides it to false when
     * [ScrobbleMetadata.nativeSongId] is null — `scrobble.view` REQUIRES the
     * catalog song id and can never submit without it; a track from a
     * non-native source (or a native track whose id failed to propagate) is
     * not this target's business to enqueue at all, not a failure to retry.
     */
    fun isInterested(meta: ScrobbleMetadata): Boolean = true

    suspend fun nowPlaying(meta: ScrobbleMetadata)
}
