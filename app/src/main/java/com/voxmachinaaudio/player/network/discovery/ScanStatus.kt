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

/**
 * State machine for SSDP discovery scan lifecycle.
 *
 * Transitions (total — every path ends in exactly one of the three states):
 * - [Idle] (null lastScanAt) — cold-start state, no scan attempted yet.
 * - [Scanning] — M-SEARCH in flight; UI disables the Scan button to prevent rapid re-tap.
 * - [Idle] (non-null lastScanAt) — M-SEARCH reply window closed, or graceful receive-loop
 *   teardown (scope cancellation). Idle is reachable ONLY via these success/teardown
 *   paths — never via a failure.
 * - [Failed] — multicast lock unavailable (start-failure), M-SEARCH send failure
 *   (rescan-failure), or an exception inside the SSDP receive loop. Transitions back
 *   to [Idle] on the next successful rescan attempt.
 */
public sealed class ScanStatus {

    /**
     * No scan is in flight. [lastScanAt] is null on cold-start (no scan ever attempted);
     * non-null after at least one completed scan, carrying the monotonic elapsed-realtime
     * ms value at which the last scan completed.
     */
    public data class Idle(val lastScanAt: Long?) : ScanStatus()

    /**
     * A manual rescan or passive loop iteration is in progress.
     * The Streaming tab Scan button is disabled in this state (defence-in-depth).
     */
    public data object Scanning : ScanStatus()

    /**
     * The most recent scan attempt failed. [reason] is a human-readable string
     * suitable for display in the Streaming tab failure banner.
     *
     * Common reasons:
     * - "Multicast unavailable" — [WifiManager.MulticastLock] acquisition failed.
     * - "Not connected to WiFi" — no active network at rescan time.
     * - "Network error: $msg" — unhandled IOException during M-SEARCH send.
     */
    public data class Failed(val reason: String) : ScanStatus()
}
