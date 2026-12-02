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

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Application-scoped registry mapping opaque numeric handles to [NetworkInputStream] instances.
 *
 * **Purpose:** The FFmpeg AVIO layer calls back into Kotlin via the inverted-callback
 * pattern — native holds a numeric [jlong] handle; Kotlin owns the [NetworkInputStream]
 * object reference. This registry mediates the numeric ↔ object mapping.
 * No JNI global ref is ever held by native code.
 *
 * **Lifecycle:**
 * - [register] is called by [HttpPcmStreamSource.open] immediately before calling
 *   `FfmpegNativeBridge.openFromStream(handle)`.
 * - [unregister] is called by [HttpPcmStreamSource.close] AFTER `nativeClose` completes —
 *   so that any late AVIO callback arriving during decoder shutdown still finds a valid entry.
 * - A leaked registration (open without close) causes the [NetworkInputStream] to be retained
 *   in the map indefinitely — the unit test verifies open+close returns the map to baseline.
 *
 * **Thread safety:** [ConcurrentHashMap] provides thread-safe reads and writes.
 * No external synchronisation is required for the three operations.
 *
 * **Singleton:** one instance lives on [NetworkApplicationModule.streamHandleRegistry],
 * which is Application-scoped.
 */
internal open class StreamHandleRegistry {

    private val counter = AtomicLong(0L)
    private val map = ConcurrentHashMap<Long, NetworkInputStream>()

    /**
     * Register [stream] and return an opaque numeric handle.
     *
     * The handle is a monotonically increasing [Long] produced by [AtomicLong.incrementAndGet].
     * Zero is never issued as a handle — native treats 0 as the null/invalid sentinel.
     */
    fun register(stream: NetworkInputStream): Long {
        val handle = counter.incrementAndGet()
        map[handle] = stream
        return handle
    }

    /**
     * Look up [handle] and return the associated [NetworkInputStream], or null if the
     * handle is not present (unregistered or never registered).
     */
    open fun lookup(handle: Long): NetworkInputStream? = map[handle]

    /**
     * Remove the entry for [handle]. No-op if the handle is not present.
     */
    fun unregister(handle: Long) {
        map.remove(handle)
    }

    /**
     * Current number of registered streams. Intended for tests and diagnostics only.
     */
    fun size(): Int = map.size
}
