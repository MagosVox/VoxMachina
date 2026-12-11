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

import android.content.pm.ServiceInfo

/**
 * Runtime narrowing of the foreground service type bitmask.
 *
 * The manifest declares the SUPERSET (`mediaPlayback|dataSync` on
 * [PlaybackService]); the runtime declares only what is actually in play at
 * each promotion:
 *
 *  - `dataSync` is declared iff network work is genuinely in play — a
 *    network-sourced engine session is active (the
 *    [com.voxmachinaaudio.player.network.lifecycle.NetworkPlaybackSessionGuard]
 *    predicate, single derivation point), OR download work is in flight or
 *    pending at the [DownloadCoordinator] (dormant today; the predicate is
 *    cheap and future-true), OR a
 *    [com.voxmachinaaudio.player.network.lifecycle.NetworkBrowseSession]
 *    is live (SSDP discovery loop + ContentDirectory browse traffic — genuine
 *    network-transfer work the declaration must not omit;
 *    the browse session is app-scoped and independent of
 *    playback, so playback predicates alone under-declared it), OR
 *    [com.voxmachinaaudio.player.network.lifecycle.NetworkBrowseSession.transferActive]
 *    is live (single-request-scoped
 *    native-lane network I/O — a `browseTracks` page fetch or enrollment/
 *    capability probe — independent of the discovery/browse-session tiers;
 *    **This predicate is LIVE in production** — the
 *    native lanes (Subsonic/Jellyfin/Plex) drive [NetworkBrowseSession.transferActive]
 *    via `withTransferWork` whenever an enrolled native server has a browse
 *    request in flight — see that flow's own KDoc).
 *  - Pure local playback with no browse session live and no transfer work in
 *    flight promotes with `mediaPlayback` alone.
 *
 * When the network tiers change, [PlaybackService] re-promotes with the
 * recomputed bitmask at once on every edge: a widening (work began) and a
 * narrowing (work ended) both re-promote, so `dataSync` is held only while its
 * work is live (Android 15+ bounds `dataSync` to six hours per day and stops a
 * service that holds it past the bound). On API 29+ a repeat `startForeground(id, notification, types)`
 * call on an already-foregrounded service REPLACES the running type set — the
 * documented mechanism for changing types after promotion.
 *
 * Pure function of four booleans — bitmask pinned in
 * `ForegroundServiceTypePolicyTest`. [ServiceInfo] type constants are
 * compile-time `static final int`s, so this object carries no runtime Android
 * dependency.
 */
internal object ForegroundServiceTypePolicy {

    /**
     * Computes the foreground service type bitmask for one promotion.
     *
     * @param networkPlaybackActive [com.voxmachinaaudio.player.network.lifecycle.NetworkPlaybackSessionGuard.isNetworkPlaybackActive]
     *   truth at promotion time — current queue track is network-sourced AND a
     *   playback session is live on either pipeline arm.
     * @param downloadWorkActive [DownloadCoordinator] has a download in flight
     *   or requests pending behind it.
     * @param browseSessionActive [com.voxmachinaaudio.player.network.lifecycle.NetworkBrowseSession.discoveryActive]
     *   truth (the discovery
     *   sub-tier; see that
     *   class's KDoc) — the SSDP/browse worker is running (discovery
     *   multicast + ContentDirectory HTTP traffic).
     * @param transferWorkActive [com.voxmachinaaudio.player.network.lifecycle.NetworkBrowseSession.transferActive]
     *   truth: a single-request-
     *   scoped native-lane network I/O op (e.g. a `browseTracks` page fetch
     *   or enrollment/capability probe) is in flight. Independent of
     *   [browseSessionActive] — see that flow's own KDoc. LIVE in production:
     *   the native lanes (Subsonic/Jellyfin/Plex) drive it via `withTransferWork`.
     */
    fun computeTypes(
        networkPlaybackActive: Boolean,
        downloadWorkActive: Boolean,
        browseSessionActive: Boolean,
        transferWorkActive: Boolean,
    ): Int =
        if (networkPlaybackActive || downloadWorkActive || browseSessionActive || transferWorkActive) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        }

    /**
     * True iff the declared bitmask differs from the desired one in either
     * direction. A widening (work began) and a narrowing (work ended) both
     * re-promote at once: `dataSync` is declared only while its work is live,
     * because the platform bounds the time a service may hold it.
     */
    fun typesDiffer(current: Int, desired: Int): Boolean = current != desired

    /** [mask] without the `dataSync` type bit. */
    fun withoutDataSync(mask: Int): Int =
        mask and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC.inv()

    /**
     * Promotes with [mask] through [promote] and returns the mask that was
     * accepted. When the platform refuses a mask that carries `dataSync` (its
     * time budget is spent), retries once with [withoutDataSync] and returns
     * that mask; a second refusal propagates. A mask without `dataSync` that is
     * refused propagates at once. The caller compares the returned mask with
     * [mask] to learn that `dataSync` was dropped; [onFallback] receives the
     * first refusal.
     */
    fun promoteWithDataSyncFallback(
        mask: Int,
        onFallback: (Exception) -> Unit = {},
        promote: (Int) -> Unit,
    ): Int {
        try {
            promote(mask)
            return mask
        } catch (e: Exception) {
            if (mask and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC == 0) throw e
            onFallback(e)
        }
        val narrowed = withoutDataSync(mask)
        promote(narrowed)
        return narrowed
    }
}
