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

package com.voxmachinaaudio.player.network.library

import com.voxmachinaaudio.player.data.db.ServerLane

/**
 * Tri-state reachability axis for a [NetworkServerRow].
 * SSDP/DLNA discovery has no concept of "discovered but
 * dead," a departed DLNA server is simply absent from the reconciled list.
 *
 * An enrolled server is NEVER pruned
 * by scan windows or absence; instead of disappearing, it carries
 * one of the two ENROLLED_* states, driven by [NetworkSourceCoordinator]'s
 * on-demand liveness probe ([NetworkSourceCoordinator.probeLiveness]).
 */
public enum class ServerAvailability {
    /** Enrolled AND the most recent liveness probe (or the absence of one —
     *  see [NetworkSourceCoordinator.probeLiveness] KDoc "optimistic default")
     *  did not prove otherwise. */
    ENROLLED_REACHABLE,

    /** Enrolled, but the most recent liveness probe failed. NEVER causes
     *  unenrollment: the row stays present, marked unavailable. */
    ENROLLED_UNREACHABLE,

    /** SSDP/DLNA-discovered, not enrolled in `enrolled_server`. The entire
     *  DLNA lane's rows carry this state — SSDP has no liveness concept
     *  beyond presence/absence in the reconciled device list. */
    DISCOVERED_UNENROLLED,
}

/**
 * One row of [NetworkSourceCoordinator.serverRows], the two-lifetime
 * aggregation output: SSDP-discovered DLNA servers and
 * user-enrolled native-tongue servers, reconciled by stable serverId into a
 * single [LibrarySource]-typed list the browse surface renders and the
 * playback layer routes against uniformly ([source] is the exact object
 * `PlaybackViewModel.onNetworkTrackTap`/`bindNetworkCoordinator` already
 * select by `serverId`; the coordinator/session layer picks the LibrarySource
 * implementation, and downstream browse code stays LibrarySource-typed).
 *
 * @property source The protocol-agnostic browse handle — a concrete
 *   [NetworkLibrarySource] for a DLNA row, a concrete
 *   [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]
 *   for an enrolled Subsonic row. Selecting this row for browse/playback
 *   routing is exactly assigning [source] into a `LibrarySource`-typed slot.
 * @property availability The tri-state axis — see [ServerAvailability].
 * @property lane `null` for a DLNA-discovered row (DLNA carries no
 *   [ServerLane] concept — [ServerLane] enumerates only enrolled
 *   native-tongue protocols); the enrolled row's [ServerLane] otherwise.
 * @property dualMouthAmbiguous Functional-floor disambiguation signal
 *   : true when this row's
 *   [LibrarySource.friendlyName] collides with a row of a DIFFERENT origin
 *   (a DLNA row and an enrolled row sharing the same friendly name — the
 *   dual-mouth case, which is deliberately not coalesced). The browse surface shows a
 *   minimal lane tag ONLY when this is true; this field intentionally
 *   does no more than the floor requires.
 * @property ghostCount Count of
 *   [com.voxmachinaaudio.player.data.db.NetworkTrackWitnessEntity] rows
 *   for this row's `serverId` currently marked
 *   [com.voxmachinaaudio.player.data.db.NetworkTrackWitnessEntity.ghost]
 *   (see [com.voxmachinaaudio.player.data.identity.NetworkTrackWitnessSweep]).
 *   Always `0` for a DLNA row (no witness rows are ever stamped for a DLNA
 *   source) and for every row while [NetworkSourceCoordinator]'s
 *   `witnessDao` is `null`. Presentation is deliberately
 *   minimal (a surfaced count): no dedicated
 *   ghost-management UI is built; a settings-row consumer reads this `Int`
 *   directly.
 */
public data class NetworkServerRow(
    public val source: LibrarySource,
    public val availability: ServerAvailability,
    public val lane: ServerLane?,
    public val dualMouthAmbiguous: Boolean,
    public val ghostCount: Int = 0,
)
