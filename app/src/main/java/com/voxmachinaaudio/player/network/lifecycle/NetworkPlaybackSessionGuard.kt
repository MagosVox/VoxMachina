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

package com.voxmachinaaudio.player.network.lifecycle

import java.util.concurrent.atomic.AtomicReference

/**
 * Exactly-once acquire/release adapter that makes active network playback a
 * [NetworkBrowseSession] consumer.
 *
 * **Why playback must hold a browse session.** Server-departure detection
 * (ssdp:byebye / cache-control max-age expiry →
 * `PlaybackViewModel._serverDepartedEvent` → the "Lost connection to {name}"
 * notice) lives in the SSDP receive loop, and the loop runs only while at
 * least one consumer holds a browse session. The UI consumers (Streaming
 * sub-tab, ContentDirectoryBrowse route) release their sessions the moment the
 * user navigates away — which would otherwise silently kill departure
 * detection for a stream that is still PLAYING. The guard restores the
 * contract: while a network-sourced engine session is active, the playback
 * host itself is a consumer, so byebye/expiry stay live for the playing
 * server regardless of which screen the user is on.
 *
 * **Owner and granularity.** Production owner is [com.voxmachinaaudio.player.service.PlaybackService]
 * (the owner of engine-session lifecycle — the hold must survive ViewModel
 * recreation, so it cannot live in `viewModelScope`). The service feeds
 * [onNetworkPlaybackActiveChanged] from a distinct-until-changed combine of
 * the current queue track's `sourceServerId` and the two pipelines' session
 * liveness (see [isNetworkPlaybackActive]). Because the engine session is
 * stable across gapless track changes (prewarm swaps sources without tearing
 * the session down), consecutive network tracks produce NO release/acquire
 * churn; only a genuine session boundary (stop, failure, format-change
 * rebuild, policy flip) toggles the hold. Across a rebuild boundary the
 * release/acquire pair is coalesced by the browse-session worker when both
 * land before it wakes; the residual worst case is one socket cycle, which
 * [NetworkBrowseSession] documents as self-healing.
 *
 * **Lane-aware discovery hold.** The hold is
 * still exactly one browse-session consumer, but its DISCOVERY tier is
 * conditional on the playing lane. A DLNA track needs SSDP discovery live
 * (server-departure detection is the whole reason this guard exists), so it
 * holds `acquire(needsDiscovery = true)`; a NATIVE track (Subsonic/Jellyfin/
 * Plex) has no SSDP presence to track, so it holds the session tier ALONE via
 * `acquire(needsDiscovery = false)` — never pinning the multicast lock for a
 * server discovery cannot see. The caller ([PlaybackService]) resolves the
 * playing track's lane from its `sourceServerId` and passes the resolved
 * `needsDiscovery` in; this guard owns only the exactly-once bookkeeping.
 *
 * **Exactly-once pairing across a lane transition.** [heldDiscovery] holds the
 * `needsDiscovery` value of the LIVE acquire (`null` when nothing is held), so
 * every [release] can mirror the exact `needsDiscovery` its paired [acquire]
 * used even though the value varies per lane. Repeated equal signals
 * are inert (no re-acquire / no re-release). A DLNA↔native transition
 * mid-playback (same engine session, `needsDiscovery` flips) is handled
 * ACQUIRE-BEFORE-RELEASE: the new tier is acquired before the old is released,
 * so the SESSION tier never observably drops to zero across the swap — no
 * spurious session stop/start, no leaked or double-released discovery refcount.
 * [releaseIfHeld] is the teardown backstop for `PlaybackService.onDestroy`
 * (called after `serviceScope.cancel()`, so the dead collector cannot
 * re-acquire behind it); it releases with the held `needsDiscovery` and is
 * idempotent.
 */
public class NetworkPlaybackSessionGuard(
    private val browseSession: NetworkBrowseSession,
) {

    /**
     * `needsDiscovery` of the single live acquire, or `null` when this guard
     * holds nothing. The state is three-valued (`null` / `false` / `true`) so
     * a [release] always mirrors its paired [acquire]'s tier exactly.
     */
    private val heldDiscovery = AtomicReference<Boolean?>(null)

    /**
     * Edge-filtered, lane-aware acquire/release. When `active`, ensures exactly
     * one hold at the [needsDiscovery] tier — acquiring on the 0→held edge and,
     * on a lane transition (held at a DIFFERENT tier), acquiring the new tier
     * BEFORE releasing the old so the session tier never drops to zero. When
     * not `active`, releases the single hold (if any) with the tier it was
     * acquired at. Safe to call with repeated equal values.
     *
     * @param needsDiscovery whether the currently-playing source needs SSDP
     *   discovery live — `true` for DLNA, `false` for a native lane. Ignored
     *   when `active` is false (the release uses the stored tier). See the
     *   class KDoc "Lane-aware discovery hold".
     */
    public fun onNetworkPlaybackActiveChanged(active: Boolean, needsDiscovery: Boolean = true) {
        if (active) {
            val current = heldDiscovery.get()
            when {
                current == null ->
                    if (heldDiscovery.compareAndSet(null, needsDiscovery)) {
                        browseSession.acquire(needsDiscovery = needsDiscovery)
                    }
                current != needsDiscovery ->
                    // Lane transition mid-playback: acquire the NEW tier before
                    // releasing the OLD one so the session tier never reaches
                    // zero (no spurious stop/start). release() mirrors `current`
                    // — the exact tier the matching acquire used.
                    if (heldDiscovery.compareAndSet(current, needsDiscovery)) {
                        browseSession.acquire(needsDiscovery = needsDiscovery)
                        browseSession.release(needsDiscovery = current)
                    }
                // current == needsDiscovery: already held at the right tier — inert.
            }
        } else {
            val current = heldDiscovery.getAndSet(null)
            if (current != null) browseSession.release(needsDiscovery = current)
        }
    }

    /**
     * Teardown backstop: release the hold if (and only if) one is held, with
     * the [needsDiscovery] tier it was acquired at. Idempotent — a second call,
     * or a call when nothing is held, is a no-op.
     */
    public fun releaseIfHeld() {
        val current = heldDiscovery.getAndSet(null)
        if (current != null) browseSession.release(needsDiscovery = current)
    }

    /** Current hold state — test visibility only. */
    internal fun isHeldForTest(): Boolean = heldDiscovery.get() != null

    /** `needsDiscovery` of the live hold, or `null` when nothing is held — test visibility only. */
    internal fun heldDiscoveryForTest(): Boolean? = heldDiscovery.get()

    public companion object {
        /**
         * The network-playback-active predicate the service collector feeds
         * through. True iff the current queue track is network-sourced AND a
         * playback session is live on either pipeline arm. Extracted here so
         * the truth table is unit-testable without a service.
         *
         * @param sourceServerId `queue.currentTrack.sourceServerId` from
         *   [com.voxmachinaaudio.player.engine.PlaybackEngine.playbackDiagnostics] —
         *   non-null only for network-sourced tracks. NOTE: the queue persists
         *   across sessions, so this alone does NOT mean playing;
         *   the session-liveness conjunction below is what bounds the hold.
         * @param usbSessionActive `engine.sessionActive` (USB arm).
         * @param hereticalSessionActive heretical controller not Idle/Stopped
         *   (heretical arm).
         */
        public fun isNetworkPlaybackActive(
            sourceServerId: String?,
            usbSessionActive: Boolean,
            hereticalSessionActive: Boolean,
        ): Boolean = sourceServerId != null && (usbSessionActive || hereticalSessionActive)
    }
}
