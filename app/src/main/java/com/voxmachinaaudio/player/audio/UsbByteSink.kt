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

package com.voxmachinaaudio.player.audio

/**
 * Narrow transport boundary for delivering packed PCM bytes to a USB DAC.
 *
 * The sink accepts only trusted [PackedAudioBuffer]s and an already-chosen
 * [StreamSpec]. It does not parse descriptors, choose formats, or manage
 * playback lifecycle.
 */
interface UsbByteSink {

    /**
     * Open the transport for the given device and stream contract.
     *
     * @param deviceFd A live USB device file descriptor.
     * @param endpointProfile The exact chosen descriptor truth.
     * @param streamSpec The exact chosen runtime contract.
     */
    fun open(deviceFd: Int, endpointProfile: DescriptorProfile, streamSpec: StreamSpec)

    /**
     * Notify the transport of the Kotlin-side SET_CUR result.
     *
     * Called after [open] so the native transport diagnostics reflect
     * whether the UAC2 SET_CUR sample rate control request succeeded.
     * The Kotlin layer owns the SET_CUR control transfer; the native
     * layer needs the result for diagnostic truth only.
     */
    fun notifySetCurResult(succeeded: Boolean)

    /**
     * Write a frame-aligned packed buffer to the transport.
     *
     * The buffer must satisfy: `bytes.size == frameCount * bytesPerFrame`.
     */
    fun write(buffer: PackedAudioBuffer)

    /**
     * Close the transport with disciplined teardown.
     */
    fun close()

    /**
     * Return current transport diagnostics.
     */
    fun diagnostics(): TransportDiagnostics
}
