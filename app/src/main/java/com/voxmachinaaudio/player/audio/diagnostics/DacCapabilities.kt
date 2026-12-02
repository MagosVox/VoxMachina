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

package com.voxmachinaaudio.player.audio.diagnostics

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner

/**
 * Bundled DAC capability data needed by power-user UI surfaces (e.g.,
 * the DSD transport overrides).
 *
 * Populated at USB-attach + permission grant inside
 * `PlaybackEngine.executeOpenConnectionAndScan()`, before any session
 * exists, so capability-driven UI (override dropdowns, advanced
 * diagnostics) can render without waiting for the first track to play.
 *
 * Sub-type of [DeviceDiagnostics]; optional and null until scanning
 * completes for the currently-attached DAC.
 */
data class DacCapabilities(
    /** DSD transport profile derived from the descriptor scan. */
    val dsdProfile: DsdCapabilityScanner.DacDsdProfile,
    /** All discovered alternate-setting profiles for the connected DAC. */
    val descriptorProfiles: List<DescriptorProfile>,
)
