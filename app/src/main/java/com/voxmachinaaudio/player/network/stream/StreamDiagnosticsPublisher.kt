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

package com.voxmachinaaudio.player.network.stream

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Application-scoped publisher for [StreamDiagnosticEvent] instances.
 *
 * Parallel to
 * [com.voxmachinaaudio.player.network.stream.StreamHandleRegistry] in structural role:
 * a singleton registered on
 * [com.voxmachinaaudio.player.network.lifecycle.NetworkApplicationModule] that lives
 * for the application's lifetime and is reached by emitters via the same safe-cast pattern
 * the resolver already uses for the registry.
 *
 * **Non-blocking semantics:**
 * Emitters call [tryEmit], which returns immediately without suspending. If the shared flow's
 * buffer is full, the oldest event is dropped — capacity is 16 and `onBufferOverflow` is
 * explicitly `BufferOverflow.DROP_OLDEST`. Kotlin's `MutableSharedFlow` default is
 * `BufferOverflow.SUSPEND`, which with `tryEmit` silently drops newest; this publisher
 * explicitly overrides that to ensure seek events (which may fire rapidly) evict oldest
 * history rather than discarding current observations.
 *
 * **Thread safety:**
 * [MutableSharedFlow] is lock-free and thread-safe for concurrent `tryEmit` calls from
 * different threads. No external synchronisation is required. The decoder thread and the
 * session-build coroutine may both call [tryEmit] without coordination.
 *
 * **Capacity rationale:**
 * 16 slots covers a rapid-seek burst (5–10 [StreamDiagnosticEvent.SeekRangeRequest] events +
 * up to 1 [StreamDiagnosticEvent.SeekUnsupported] + 2 transcoding events) with headroom to
 * spare. There is no persistent consumer; the capacity provides a short observation window
 * for [SourceMigrationOrchestrator] to register before any seek events
 * are lost.
 *
 * **Singleton lifetime:**
 * One instance lives on [com.voxmachinaaudio.player.network.lifecycle.NetworkApplicationModule.streamDiagnosticsPublisher],
 * which is Application-scoped. A single [SharedFlow] serves all network sessions for
 * the app's lifetime; there is no per-session flow.
 *
 * **Consumer contract:**
 * [events] is the SharedFlow that `SourceMigrationOrchestrator` collects.
 * [charter.§I.6] prohibits collection in `PlaybackViewModel`.
 */
internal class StreamDiagnosticsPublisher {

    private val _events = MutableSharedFlow<StreamDiagnosticEvent>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * Shared flow of [StreamDiagnosticEvent] instances emitted by network streaming components.
     *
     * Collectors receive events in emission order. No replay: a collector that subscribes
     * after an event is emitted will not see that event (capacity-limited; see KDoc above).
     */
    val events: SharedFlow<StreamDiagnosticEvent> = _events.asSharedFlow()

    /**
     * Emit [event] to all active collectors without blocking or suspending.
     *
     * @return `true` if the event was successfully queued; `false` if the buffer was full
     *   and the oldest event was dropped to make room (overflow policy is DROP_OLDEST, so
     *   the new event is always accepted and this method always returns `true` when
     *   `extraBufferCapacity > 0`). Callers may safely ignore the return value for
     *   diagnostic telemetry use cases.
     */
    fun tryEmit(event: StreamDiagnosticEvent): Boolean = _events.tryEmit(event)
}
