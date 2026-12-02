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

import kotlinx.coroutines.flow.StateFlow

/**
 * Process-wide, `WorkManager`-reachable window onto the engine's OWN
 * session-liveness truth.
 *
 * **The producer: [com.voxmachinaaudio.player.engine.PlaybackEngine.sessionActive]
 * — no parallel flag is ever created.** This object
 * holds a live REFERENCE to that exact [StateFlow] (never copies its value
 * into a second variable that could drift) — [current] always reads
 * `.value` off the SAME `StateFlow` instance
 * [com.voxmachinaaudio.player.service.PlaybackService] constructs its
 * [com.voxmachinaaudio.player.engine.PlaybackEngine] with. There is
 * exactly one derivation point for "is a playback session alive right now";
 * this class only makes that point reachable from a call site
 * ([BackfillWorker.doWork]) that has no engine reference of its own
 * ([androidx.work.CoroutineWorker] is constructed by `WorkManager` from a
 * bare `(Context, WorkerParameters)` pair — see [BackfillWorker]'s own class
 * KDoc for why it must resolve its dependencies inside `doWork` rather than
 * receiving them by injection).
 *
 * Mirrors [com.voxmachinaaudio.player.widget.LesserWitnessController]'s
 * own `instance: LesserWitnessController?` companion-object holder exactly —
 * a nullable static reference, SET at service construction (`onCreate`) and
 * CLEARED at service teardown (`onDestroy`), so a reader querying while no
 * service is alive gets a well-defined absent state rather than a stale
 * reference into a dead object graph. This class does the same for one
 * narrower fact (session liveness) rather than the widget controller's whole
 * surface, because [BackfillWorker] has no use for anything else on
 * [com.voxmachinaaudio.player.service.PlaybackService].
 *
 * **The correct degenerate value is `false`: no service alive ⇒ no playback
 * session can possibly be active.**
 * [current] returning `false` is not a fallback approximation, it is the
 * literally true answer. This is why [current] never throws or requires a
 * caller null-check — the absent case has an unambiguous correct answer.
 */
public object EngineSessionLivenessWitness {

    /**
     * Live reference to the engine's session-liveness [StateFlow], or `null`
     * when no [com.voxmachinaaudio.player.service.PlaybackService]
     * instance currently holds a constructed engine. Set exactly once per
     * service lifetime (service `onCreate`, after engine construction) and
     * cleared exactly once (service `onDestroy`) — mirrors
     * [com.voxmachinaaudio.player.widget.LesserWitnessController.instance]'s
     * own set/clear discipline.
     */
    @Volatile
    private var sessionActiveFlow: StateFlow<Boolean>? = null

    /**
     * Register the live [StateFlow] — called once from
     * [com.voxmachinaaudio.player.service.PlaybackService.onCreate]
     * immediately after its [com.voxmachinaaudio.player.engine.PlaybackEngine]
     * is constructed. Never wraps, copies, or samples the flow into a second
     * value — the reference itself is retained so [current] always reads the
     * engine's live, still-updating state.
     */
    public fun attach(flow: StateFlow<Boolean>) {
        sessionActiveFlow = flow
    }

    /**
     * Clear the reference — called once from
     * [com.voxmachinaaudio.player.service.PlaybackService.onDestroy], so
     * a [BackfillWorker] pass running after the service has died reads the
     * correct degenerate `false` (class KDoc) rather than a stale flow
     * reference into a torn-down engine.
     */
    public fun detach() {
        sessionActiveFlow = null
    }

    /**
     * The engine's current session-liveness truth, or `false` if no service
     * is alive (class KDoc — the literally-correct degenerate value, not an
     * approximation). Safe to call from any thread — a plain volatile
     * reference read followed by a [StateFlow.value] read, both cheap,
     * non-blocking, non-suspending (required: [BackfillWorker]'s governor
     * snapshot read is itself a plain synchronous function, per
     * [com.voxmachinaaudio.player.data.loudness.scan.AndroidScanGovernorInputs.snapshot]'s
     * own "safe to call from any thread" contract, which this call joins).
     */
    public val current: Boolean
        get() = sessionActiveFlow?.value ?: false
}
