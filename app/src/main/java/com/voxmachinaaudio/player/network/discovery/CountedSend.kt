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

import kotlinx.coroutines.delay

/**
 * Result of [sendCounted] — [sent] is how many of the attempted copies
 * actually reached [sendCounted]'s `send` lambda without throwing;
 * [lastFailure] is the most recent attempt's failure (or `null` if every
 * attempt succeeded, or if [sent] is `0` because every attempt was skipped
 * past a supplied deadline before it ever ran).
 */
internal data class SendCount(val sent: Int, val lastFailure: Throwable?)

/**
 * Shared count-and-accumulate send loop (send a fixed number of copies,
 * space repeats apart, count successes, remember the last failure).
 * Used by three sites: [com.voxmachinaaudio.player.network.discovery.SsdpClient.sendMSearch],
 * [com.voxmachinaaudio.player.network.plex.GdmClient.sendMSearch], and
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinDiscoveryProbe.probe]'s
 * own send loop. This is the ONE place that loop lives; each of the
 * three call sites keeps its own boundary choice for what `sent == 0` MEANS
 * (SSDP/GDM throw a caught exception; the Jellyfin probe returns a typed
 * [DiscoveryPrefillOutcome.CouldNotSearch]) — this helper only counts, it
 * never decides that boundary itself.
 *
 * **Spacing.** The FIRST copy is sent immediately (no leading delay);
 * subsequent copies are spaced [spacingMs] apart via [delay] — a suspending
 * wait, never a thread-blocking one, matching every one of the three sites'
 * own pre-existing discipline. `spacingMs = 0L` (the default) sends every
 * copy back-to-back with no spacing at all — the shape [com.voxmachinaaudio.player.network.plex.GdmClient]'s
 * own single-copy probe needs (`attempts = 1`, spacing is moot for one copy).
 *
 * **Deadline.** When [deadlineNanos] is supplied (compared against
 * [System.nanoTime]), an attempt whose turn arrives at or past that instant
 * is skipped entirely — never sent, never counted, never a `send` failure to
 * report — mirroring [com.voxmachinaaudio.player.network.jellyfin.JellyfinDiscoveryProbe]'s
 * own bounded-window discipline. `null` (the default) means no deadline: all
 * [attempts] copies are always attempted, matching SSDP's and GDM's own
 * pre-existing unbounded-by-deadline burst shape.
 *
 * **Failure handling.** Each [send] invocation is wrapped in `runCatching` —
 * one failed copy never aborts the remaining attempts (surviving a single
 * lost copy is the whole reason a burst exists). [onAttemptFailure] is
 * invoked synchronously for each failure, `(attemptIndex, error)` — the
 * three call sites keep logging at THEIR OWN site, with their own `TAG` and
 * their own message shape (SSDP's "copy N/M" phrasing, GDM's own, the
 * Jellyfin probe's own), rather than this shared helper adopting one
 * generic log line for all three (the loop is shared, the logging
 * voice per site is not).
 *
 * **Cancellation.** NEVER swallows [kotlin.coroutines.cancellation.CancellationException] —
 * `runCatching` only wraps [send] itself, never the surrounding [delay] or
 * the deadline check, so a caller cancelled while suspended in the
 * inter-copy [delay] propagates that cancellation immediately and
 * unconverted, exactly as ordinary structured-concurrency teardown demands
 * (mirrors [SsdpClient.sendMSearchNow]'s own cure one call-frame up
 * — that cure rethrows a [kotlin.coroutines.cancellation.CancellationException]
 * caught around THIS function's own call, which only works because this
 * function itself never catches one first).
 */
internal suspend fun sendCounted(
    attempts: Int,
    spacingMs: Long = 0L,
    deadlineNanos: Long? = null,
    onAttemptFailure: (attempt: Int, error: Throwable) -> Unit = { _, _ -> },
    send: () -> Unit,
): SendCount {
    var sent = 0
    var lastFailure: Throwable? = null
    repeat(attempts) { i ->
        if (i > 0 && spacingMs > 0L) delay(spacingMs)
        if (deadlineNanos != null && System.nanoTime() >= deadlineNanos) return@repeat
        runCatching { send() }
            .onSuccess { sent++ }
            .onFailure { e ->
                lastFailure = e
                onAttemptFailure(i, e)
            }
    }
    return SendCount(sent, lastFailure)
}
