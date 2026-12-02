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

package com.voxmachinaaudio.player.audio.report

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Process-wide registry of live [PlaySessionReporter] instances.
 * Registered by the facade at enroll/unenroll and rehydrated by ensureWired. Mirrors
 * [com.voxmachinaaudio.player.audio.scrobble.ScrobbleOrchestrator]'s own
 * `liveTargets` shape (`CopyOnWriteArrayList` — snapshot-at-iteration-start
 * semantics so a register/unregister racing an in-flight dispatch never
 * mutates the collection a dispatch call is iterating) rather than
 * introducing a second registration idiom for a structurally identical
 * problem.
 *
 * **A process-wide `object` singleton.**
 * [resetForTest] clears every
 * registration; every test touching this registry must call it in both
 * `@Before` and `@After`, mirroring
 * [com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry]'s
 * own test-hygiene idiom — only a WHOLE-suite run catches a leaked
 * registration bleeding from one test class into another.
 *
 * **Registration/unregistration is [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]'s
 * job** — this registry
 * itself is a dumb, lane-agnostic collection with no enrollment-lifecycle
 * knowledge of its own, exactly the same division of labour
 * [PlaySessionReporter]'s own class KDoc describes for
 * [com.voxmachinaaudio.player.audio.scrobble.ScrobbleOrchestrator.registerTarget]/`unregisterTarget`.
 *
 * **Dispatch methods are the [PlaySessionDispatchListener]'s sole entry
 * point into this registry** — every method here is a plain, non-`suspend`,
 * non-blocking call: it does no I/O itself, it only iterates
 * [reporters] and invokes the matching [PlaySessionReporter] method, whose
 * own contract (see [PlaySessionReporter] class KDoc "Fire-and-forget,
 * best-effort") guarantees the actual hand-off happens inside the
 * implementation, never on this call's thread. A caller on the audio/
 * playback dispatch path may invoke [dispatchProgress] et al. with zero risk
 * of a dropped audio frame.
 */
object PlaySessionReporterRegistry {

    private val reporters = CopyOnWriteArrayList<PlaySessionReporter>()

    /** Registers [reporter] for live dispatch. A caller re-registering the
     *  same [PlaySessionReporter.serverId] (e.g. a credential-edit
     *  re-enrollment) must [unregister] the stale instance FIRST — mirrors
     *  [com.voxmachinaaudio.player.audio.scrobble.ScrobbleOrchestrator.registerTarget]'s
     *  own "plain list append, not map-keyed replace" posture. */
    fun register(reporter: PlaySessionReporter) {
        reporters.add(reporter)
    }

    /** Removes every registered instance whose [PlaySessionReporter.serverId]
     *  equals [serverId] — a no-op if none match. */
    fun unregister(serverId: String) {
        reporters.removeAll { it.serverId == serverId }
    }

    /** Dispatches [context] to [PlaySessionReporter.playing] on every
     *  registered instance whose [PlaySessionReporter.isInterested] returns
     *  `true` for it. A snapshot of [reporters] at call time — see class
     *  KDoc. */
    fun dispatchPlaying(context: PlaySessionContext) {
        for (reporter in reporters) if (reporter.isInterested(context)) reporter.playing(context)
    }

    /** [dispatchPlaying]'s [PlaySessionReporter.progress] sibling. */
    fun dispatchProgress(context: PlaySessionContext) {
        for (reporter in reporters) if (reporter.isInterested(context)) reporter.progress(context)
    }

    /** [dispatchPlaying]'s [PlaySessionReporter.stopped] sibling. */
    fun dispatchStopped(context: PlaySessionContext) {
        for (reporter in reporters) if (reporter.isInterested(context)) reporter.stopped(context)
    }

    /** True iff at least one reporter is currently registered — a cheap
     *  short-circuit test seam (production callers may use this to skip
     *  building a [PlaySessionContext] entirely when nothing is listening,
     *  though [dispatchPlaying]/[dispatchProgress]/[dispatchStopped] are
     *  already safe zero-cost no-ops when [reporters] is empty). */
    fun hasReporters(): Boolean = reporters.isNotEmpty()

    /** Test-only reset — see class KDoc "process-wide `object` singleton". */
    @androidx.annotation.VisibleForTesting
    fun resetForTest() {
        reporters.clear()
    }
}
