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

package com.voxmachinaaudio.player.service.scheduler

import android.media.AudioDeviceInfo
import android.media.AudioTrack
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Wraps an [AudioTrack] write surface with Ward II route enforcement.
 * Implements [BufferWriter] so [SilentBufferProducer] can accept it without
 * depending on the concrete [AudioTrack] type — enabling test injection.
 *
 * Ward II — Of the Pinned Route: the routed device is audited via a decoupled
 * [AudioTrack.getRoutedDevice] snapshot updated by a separate audit coroutine every
 * [AUDIT_INTERVAL_MS]. The write-loop reads the snapshot non-blockingly via
 * [@Volatile]. [AudioTrack.getRoutedDevice] is potentially binder-blocking under
 * audioserver contention; decoupling preserves write-loop cadence.
 *
 * Whitelist: {[AudioDeviceInfo.TYPE_BUILTIN_SPEAKER],
 * [AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE]}.
 *
 * Null-route handling: AudioFlinger may return null until its first mix cycle
 * completes. A null result is NOT a Ward II violation. After [NULL_GRACE_TICKS]
 * consecutive null results (~150ms at [AUDIT_INTERVAL_MS] cadence), the route is
 * treated as permanently unresolvable and [onWardIIViolation] is invoked.
 *
 * @param audioTrack the [AudioTrack] whose route is being audited. Only
 *   [AudioTrack.write] and [AudioTrack.getRoutedDevice] surfaces are called here.
 * @param auditScope a [CoroutineScope] used to launch the background audit coroutine.
 *   Cancelled from outside when the daemon tears down.
 * @param onWardIIViolation callback invoked when the route snapshot is confirmed
 *   non-whitelisted. Idempotent — may fire more than once; caller deduplicates.
 */
internal class RouteAuditingWriter(
    private val audioTrack: AudioTrack,
    auditScope: CoroutineScope,
    private val onWardIIViolation: (reason: String) -> Unit,
) : BufferWriter {

    companion object {
        private const val TAG = "RouteAuditingWriter"
        internal const val AUDIT_INTERVAL_MS = 150L
        internal const val NULL_GRACE_TICKS = 3

        /** Speaker types accepted as whitelisted routes (Ward II positive-identity check). */
        internal val SPEAKER_WHITELIST = setOf(
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE,
        )
    }

    /**
     * Latest routed-device type snapshot. Updated by the audit coroutine; read
     * non-blockingly by [write]. `null` before the first audit tick.
     */
    @Volatile private var routedDeviceType: Int? = null

    /** True once a non-null, non-whitelisted route violation has been fired. */
    @Volatile private var violationFired: Boolean = false

    init {
        auditScope.launch(Dispatchers.IO) {
            var nullTicks = 0
            while (isActive) {
                val device = audioTrack.routedDevice
                if (device == null) {
                    nullTicks++
                    if (nullTicks >= NULL_GRACE_TICKS) {
                        Log.w(TAG, "Route null for $nullTicks ticks — treating as Ward II violation")
                        fireViolation("route_null_${nullTicks}_ticks")
                    }
                } else {
                    nullTicks = 0
                    val type = device.type
                    routedDeviceType = type
                    if (type !in SPEAKER_WHITELIST) {
                        Log.w(TAG, "Ward II: non-whitelisted routed device type=$type")
                        fireViolation("non_whitelisted_type_$type")
                    } else {
                        Log.v(TAG, "Ward II: route OK — device type=$type")
                    }
                }
                delay(AUDIT_INTERVAL_MS)
            }
        }
    }

    /**
     * Write [buffer] to the underlying [AudioTrack].
     *
     * Called from [SilentBufferProducer] — the buffer is always zeros (Ward I).
     * Returns bytes written or a negative error code from [AudioTrack.write].
     */
    override fun write(buffer: ByteArray): Int = audioTrack.write(buffer, 0, buffer.size)

    private fun fireViolation(reason: String) {
        if (!violationFired) {
            violationFired = true
            onWardIIViolation(reason)
        }
    }
}
