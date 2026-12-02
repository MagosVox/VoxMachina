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

package com.voxmachinaaudio.player.service

/**
 * Pure sequencing rule for MediaSession/notification updates versus album-art
 * resolution.
 *
 * **The hazard this sequences away.** `PlaybackService.syncMediaSessionAndNotification`
 * must not await `loadAlbumArtIfNeeded` BEFORE `MediaSessionManager.updateMetadata`
 * — so a slow or dead HTTP art URL (the description client's connect + read
 * timeouts stack to ~10 s) would delay title/artist/duration on the lockscreen and
 * notification by that whole window, and — because the media-sync collector is
 * a single serial consumer — would queue every later state emission behind the
 * stalled fetch. Local art decodes in milliseconds and so hides the hazard.
 *
 * **The rule:** metadata never waits for art. When the art bitmap is already
 * memoized (or there is no art URI), one combined update ships as before. When
 * it is not, the metadata ships immediately WITHOUT art and the fetch runs off
 * the collector; when the bitmap lands, exactly one follow-up update patches
 * the art in — one extra update per track, only on the not-yet-memoized path,
 * and only if the track's art URI is still current when the fetch lands.
 *
 * Extracted as a pure object because [PlaybackService] cannot be constructed
 * on the JVM test runner (Android Service + native engine dependencies) —
 * mirrors the [ArtBitmapMemo] extraction rationale. Holds no state; the
 * service owns the in-flight bookkeeping and passes it in.
 */
internal object MediaSyncArtSequencer {

    /** What the sync pass must do for one state emission. */
    enum class Plan {
        /**
         * Art is in hand (memo hit) or the state has no art URI: one combined
         * metadata+notification update, art included — the pre-cure shape.
         */
        SINGLE_UPDATE,

        /**
         * Art not yet resolved and no fetch is in flight for this URI:
         * publish metadata WITHOUT art now, then start the fetch whose landing
         * patches the art in.
         */
        METADATA_FIRST_START_FETCH,

        /**
         * Art not yet resolved but a fetch for this SAME URI is already in
         * flight: publish metadata WITHOUT art now and let the standing
         * fetch's patch land — starting a second fetch would double-GET.
         */
        METADATA_FIRST_JOIN_PENDING,
    }

    /**
     * Decide the sync shape for one emission.
     *
     * @param artUri The emission's album-art URI (null = track has no art).
     * @param memoized Whether the decoded bitmap for [artUri] is already in
     *   the service's [ArtBitmapMemo] (freshness-token-checked).
     * @param fetchInFlightUri The URI an already-launched art fetch is
     *   resolving, or null when none is in flight.
     */
    fun plan(artUri: String?, memoized: Boolean, fetchInFlightUri: String?): Plan = when {
        artUri == null || memoized -> Plan.SINGLE_UPDATE
        fetchInFlightUri == artUri -> Plan.METADATA_FIRST_JOIN_PENDING
        else -> Plan.METADATA_FIRST_START_FETCH
    }

    /**
     * Whether a landed art fetch may publish its patch update.
     *
     * The patch is suppressed when the track (art URI) has moved on while the
     * fetch was in flight — patching then would stamp a PRIOR track's art onto
     * the CURRENT track's metadata — and when the decode produced no bitmap
     * (nothing to patch; the memo's null-decode retry law already governs the
     * next attempt).
     *
     * @param fetchedUri The URI this fetch resolved.
     * @param currentArtUri The most recently synced emission's art URI.
     * @param bitmapDecoded Whether the fetch produced a non-null bitmap.
     */
    fun shouldApplyPatch(fetchedUri: String, currentArtUri: String?, bitmapDecoded: Boolean): Boolean =
        bitmapDecoded && fetchedUri == currentArtUri
}
