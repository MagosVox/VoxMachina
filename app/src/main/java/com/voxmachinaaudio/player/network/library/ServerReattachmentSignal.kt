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

import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * Transient, process-wide "a corroborated reattachment just re-keyed this
 * `serverId`'s witness rows" event.
 * Mirrors [com.voxmachinaaudio.player.network.trust.TrustChangedRegistry]'s
 * own "write from a facade-adjacent site, read elsewhere" shape — a
 * [SharedFlow], not a callback param threaded through [NetworkSourceCoordinator]'s
 * constructor, because [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]
 * (the writer) has no reference to the live coordinator instance at enroll
 * time (it is an `object`, constructed independently of the Application-scoped
 * [com.voxmachinaaudio.player.network.lifecycle.NetworkApplicationModule]),
 * and threading one through would invert this file's own package's
 * "coordinator never depends on the enrollment facade" boundary
 * ([NetworkSourceCoordinator]'s own class KDoc: "this class deliberately does
 * not import `network.enrollment` itself").
 *
 * **Re-resolution wire.** [NetworkSourceCoordinator]
 * subscribes in [NetworkSourceCoordinator.start] and, on each emission, fires
 * [com.voxmachinaaudio.player.data.identity.NetworkTrackWitnessSweep.sweepAgedOrphans]
 * for the reattached `serverId` — the revived identity's orphan clocks
 * re-evaluate immediately rather than waiting for the next liveness-probe
 * reconnect edge (which a freshly-reattached, presumably-reachable server may
 * not cross for a while).
 *
 * **Replay=0, extra buffer 8 — best-effort, never a durability claim.** A
 * reattachment that fires before any [NetworkSourceCoordinator] has started
 * collecting (process-startup race) is buffered up to 8 deep and delivered
 * once a collector attaches; beyond that, `DROP_OLDEST` — a genuinely missed
 * sweep-kick is not a correctness defect (the row still ghosts on its own
 * grace-window schedule via the ordinary reconnect-edge trigger), only a
 * missed opportunity to re-evaluate slightly earlier.
 */
internal object ServerReattachmentSignal {

    private fun newFlow() = MutableSharedFlow<String>(
        replay = 0,
        extraBufferCapacity = 8,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )

    @Volatile
    private var _reattached = newFlow()

    val reattached: SharedFlow<String> get() = _reattached

    /** Called by [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]
     *  immediately after a reattachment transaction commits. */
    fun markReattached(newServerId: String) {
        _reattached.tryEmit(newServerId)
    }

    /** Test-only — replaces the flow outright rather than merely clearing a
     *  replay cache. `extraBufferCapacity = 8` is genuine STATE (a prior
     *  test's un-collected `markReattached` calls sit buffered until some
     *  collector attaches) — without this, a later test class in the SAME
     *  JVM worker that happens to start collecting [reattached] could
     *  silently replay a stale emission left over from an entirely
     *  unrelated [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacadeTest]
     *  run (whole-suite ordering pressure, same class of gap
     *  [com.voxmachinaaudio.player.network.trust.TrustChangedRegistry]'s
     *  own `resetForTest` guards against). */
    @VisibleForTesting
    fun resetForTest() {
        _reattached = newFlow()
    }
}
