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

package com.voxmachinaaudio.player.network.discovery

/**
 * The outcome of one bounded-window LAN discovery prefill probe.
 * One shared shape for BOTH prefill
 * probes ([com.voxmachinaaudio.player.network.jellyfin.JellyfinDiscoveryProbe.probe]
 * and Plex's GDM probe, `onPlexDiscoverGdm` in `MainActivity.kt`), rather
 * than two lane-specific outcome types (one typed outcome, not
 * two).
 *
 * **Both probes keep their documented never-throws contract to the UI, with
 * the one carve-out both their own KDocs name: [kotlin.coroutines.cancellation.CancellationException].**
 * [com.voxmachinaaudio.player.network.plex.GdmClient.discover] throws
 * when its probe never left the device
 * ([com.voxmachinaaudio.player.network.plex.GdmClient.sendMSearch]); its
 * caller (`onPlexDiscoverGdm`) catches that throw and converts it into
 * [CouldNotSearch] — see [com.voxmachinaaudio.player.network.plex.GdmClient.collectReplies]'s
 * own KDoc for the receive-phase half of that contract (a post-send fault
 * there is logged and answered from replies collected so far, never
 * thrown). [com.voxmachinaaudio.player.network.jellyfin.JellyfinDiscoveryProbe.probe]
 * never throws for an ordinary failure at any stage (its two catch regions —
 * see that function's own KDoc — swallow every non-cancellation exception) —
 * it returns [CouldNotSearch] directly on a send failure, never degrading
 * silently to an empty list. In BOTH cases,
 * [kotlin.coroutines.cancellation.CancellationException] is rethrown rather
 * than converted into any outcome value — ordinary structured-concurrency
 * teardown (the enroll dialog closing or its lane switching mid-probe) is
 * never reported as a failed search.
 *
 * **Distinguishing [NoneAnswered] from [CouldNotSearch] matters to the
 * listener.** [NoneAnswered] means the search LEFT THE DEVICE (the
 * kernel accepted at least one copy of the burst at `send()` — `sendCounted`'s
 * `sent > 0`) and nothing replied within the
 * window — an entirely ordinary LAN condition (server offline, GDM/broadcast
 * disabled server-side). "Left the device" here means left the app's hands:
 * the kernel accepted it at `send()`; it may still be dropped on-device (a
 * VPN tunnel, a full queue, failed neighbour resolution) before any frame
 * leaves the radio. [CouldNotSearch] means the search never left the
 * device AT ALL — a local fault (no WiFi, permission denial, interface
 * enumeration failure) — and the Servers surface says so, distinctly, so a
 * listener troubleshoots their own device rather than assuming their server
 * is simply unreachable. Manual entry is never blocked by either outcome.
 *
 * **"Left the device" is not "reached the server".** `send()` returning normally proves only
 * that the kernel accepted the datagram on the pinned interface, not that
 * any router/AP/server ever saw it. On WiFi + an always-on VPN, Android's
 * per-UID policy routing can steer even a source-bound limited-broadcast
 * datagram into the VPN's tunnel interface, where it dies — `send()` still
 * succeeds, [NoneAnswered] still renders, and the listener's server was
 * never actually asked. That failure mode is not detected here, a known limit; see
 * `ServersSectionSettings.kt`'s private `JellyfinDiscoveryArea`
 * composable's own `else` arm (the `NoneAnswered` render — "Servers in some
 * container setups do not announce themselves…") for the specific
 * user-facing string that would need to change if it is detected: on a VPN's
 * DROP path the server's container setup is not the cause.
 */
internal sealed class DiscoveryPrefillOutcome<out T> {

    /** At least one reply was collected within the probe's bounded window. */
    data class Found<T>(val candidates: List<T>) : DiscoveryPrefillOutcome<T>()

    /** The search left the device (at least one copy was accepted at
     *  `send()`); the
     *  window elapsed with no reply. See this class's own KDoc section on
     *  why "left the device" is not "reached the server". */
    data object NoneAnswered : DiscoveryPrefillOutcome<Nothing>()

    /**
     * The search never left the device — a local fault, not network silence.
     * [reason] is diagnostic (log-facing), never surfaced to the user
     * verbatim; the Servers surface renders its own fixed copy for this arm
     * (registry §V voice).
     */
    data class CouldNotSearch(val reason: String?) : DiscoveryPrefillOutcome<Nothing>()
}
