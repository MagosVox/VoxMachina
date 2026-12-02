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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared bridge rig of the Rite of the Heard Level's tests ([HeardLevelBoundaryTest], and the G2 window chain in
 * `HeardLevelWindowTest`): the Unsafe bridge shell's Phase B wiring as [ModulatedTrackRepublishTest] declares it, the
 * boundary's ledger and guards, and a §TR6(a) commit as the ledger holds it. Support only; it asserts nothing.
 */
internal fun heardLevelTrack(name: String) = OneFilePlaybackRequest(uriString = "content://test/$name", displayName = name)

internal fun wireHeardLevelBoundary(b: QueueEventBridge, coordinator: PlaybackQueueCoordinator) {
    fun field(name: String, value: Any?) =
        QueueEventBridge::class.java.getDeclaredField(name).let { it.isAccessible = true; it.set(b, value) }
    field("diagnosticsPublisher", EngineDiagnosticsPublisher())
    field("passagePublishLock", Any())
    field("getActiveFidelityPolicy", { com.voxmachinaaudio.player.common.FidelityPolicy.BIT_PERFECT })
    field("queueSessionGeneration", AtomicLong(-1L))
    field("setTrackOffsetFrames", { _: Long -> })
    field("setCurrentTrackDurationFrames", { _: Long -> })
    field("getActiveSession", { null })
    field("getScrobbleListener", { null })
    field("setScrobbleEndedViaTransition", { _: Boolean -> })
    field("setActiveScrobbleMetadata", { _: com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata? -> })
    field("queueLock", Any())
    field("pendingTransitionCount", AtomicInteger(0))
    field("pendingTransitions", ConcurrentLinkedDeque<QueueEventBridge.PendingTransition>())
    field("cancellationEpoch", AtomicInteger(0))
    field("queueCoordinator", coordinator)
}

/**
 * A §TR6(a) commit as the ledger holds it: pushed and counted, with no captured display state (no bracket hook is wired on the
 * bare bridge rig). Since the Rite of the Heard Level G2 a transition carries no hardware level: the dispatch reads the heard one.
 */
internal fun commitHeardLevelTransition(
    b: QueueEventBridge,
    coordinator: PlaybackQueueCoordinator,
    to: String,
    generation: Long = coordinator.currentGeneration.get(),
    displayCommands: List<QueueCommand> = emptyList(),
) {
    b.pendingTransitions.addLast(heardLevelTransition(b, to, generation, displayed = null, displayCommands))
    b.pendingTransitionCount.incrementAndGet()
}

/**
 * A §TR6(a) commit in the production ORDER of `QueueEventBridge`'s commit callback and its placement body, through the bridge's
 * REAL normalization hooks (as `PlaybackEngine.installNormalizationBoundaryHooks` wires them to a real `GainController`):
 * 1. the count is raised at the commit (the commit hold's `pendingTransitionCount.incrementAndGet()`), which opens the
 *    controller's window;
 * 2. [beforeBracket] runs in the span between the commit and the placement (a writer landing there);
 * 3. the placement's bracket `stageNormalizationAround { seed }` (arm, [seed], close; it returns the incoming track's display
 *    state);
 * 4. the push carries that state;
 * 5. `onNormalizationBoundaryPushed` runs in a `finally`, as the placement's own does.
 * A hand-mirror of the order only: the commit callback runs on the pacing thread inside a real session and cannot be driven on
 * the JVM. The production order is pinned by source in `PlaybackEngineTrueBoundaryStagingTest`'s structural section.
 */
internal fun commitHeardLevelThroughBracket(
    b: QueueEventBridge,
    coordinator: PlaybackQueueCoordinator,
    to: String,
    seed: () -> Unit,
    beforeBracket: () -> Unit = {},
    generation: Long = coordinator.currentGeneration.get(),
) {
    b.pendingTransitionCount.incrementAndGet()
    beforeBracket()
    try {
        val captured = b.stageNormalizationAround!!.invoke(seed)
        b.pendingTransitions.addLast(heardLevelTransition(b, to, generation, captured))
    } finally {
        b.onNormalizationBoundaryPushed!!.invoke()
    }
}

private fun heardLevelTransition(
    b: QueueEventBridge,
    to: String,
    generation: Long,
    displayed: com.voxmachinaaudio.player.engine.gain.DisplayedNormalization?,
    displayCommands: List<QueueCommand> = emptyList(),
) = QueueEventBridge.PendingTransition(
    generation = generation, newTrackOffsetFrames = 0L, newDurationFrames = 1L, trackName = to,
    request = heardLevelTrack(to), sourceMetadata = null, fileDurationMs = null, fromTrack = null,
    epoch = b.cancellationEpoch.get(), displayCommands = displayCommands, displayedNormalization = displayed,
)
