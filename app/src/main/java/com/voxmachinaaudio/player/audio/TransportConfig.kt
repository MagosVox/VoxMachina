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
 * Static transport configuration — settled at session assembly time.
 *
 * All fields are known before streaming begins and never change.
 * Assembled in [SessionFactory] from [DescriptorProfile] and [StreamSpec].
 *
 * Separated from [TransportDiagnostics] which carries only runtime
 * counters that change during streaming.
 *
 * Sub-charter Law T4: static configuration is not a periodic diagnostic.
 */
data class TransportConfig(
    val alternateSetting: Int,
    val endpointAddress: Int,
    val feedbackEndpointAddress: Int,
    /** Feedback endpoint wMaxPacketSize from descriptor (0 = not available). */
    val feedbackMaxPacketSize: Int = 0,
    /** Feedback endpoint bInterval. Reporting period = 2^(bInterval-1) microframes. */
    val feedbackEndpointInterval: Int = 1,
    val usbSpeedClass: UsbSpeedClass = UsbSpeedClass.HIGH,
    val syncType: SyncType,
    val maxPacketSize: Int,
    val bytesPerFrame: Int,
    /** USB endpoint bInterval (determines packet rate for high-speed ISO). */
    val endpointInterval: Int,
    /** Derived packet rate in Hz (e.g. 8000 for high-speed bInterval=1). */
    val packetRateHz: Int,
    /** Nominal packet length in bytes for this configuration. */
    val nominalPacketLengthBytes: Int,
    /** Budget diagnostic summary — one-line budget truth for diagnostics export. */
    val budgetSummary: String = "",
    /** Feedback packet width in bytes this session will request over the wire —
     *  a Kotlin replica of native's `InitFeedbackDrainLocked` width rule
     *  ([UsbIsoMath.feedbackWidthRequested]). 0 when there is no feedback
     *  endpoint. Static (Law T4) — computed once at session assembly.
     */
    val feedbackWidthRequested: Int = 0,
    /** The post-SET_INTERFACE dwell (Interface Stilling, ms) this session hands the native
     *  open: the listener's override, else the default
     *  (`PacedStreamingSession.resolvePostSetInterfaceDelayMs`). Stamped at session assembly
     *  (Law T4), so the export names the dwell the session used, never the engine's live
     *  override at export time. Null only when no session resolved one (a hand-built config).
     */
    val postSetInterfaceDelayMs: Int? = null,
)
