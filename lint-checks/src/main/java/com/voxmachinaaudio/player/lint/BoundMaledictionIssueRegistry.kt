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

package com.voxmachinaaudio.player.lint

import com.android.tools.lint.client.api.IssueRegistry
import com.android.tools.lint.client.api.Vendor
import com.android.tools.lint.detector.api.CURRENT_API
import com.android.tools.lint.detector.api.Issue

/**
 * Lint IssueRegistry for AudioTrack output confinement.
 *
 * Registers [AudioFlingerOutputConfinementDetector.ISSUE_AUDIO_TRACK_OUTSIDE_DAEMON]
 * (Ward VI — Of the Sealed Threshold). This rule is ship-blocking: it forbids
 * [android.media.AudioTrack] imports and instantiations outside the
 * `service/scheduler/` daemon source set, enforcing Charter PE1.
 *
 * Service-loader metadata at
 * `META-INF/services/com.android.tools.lint.client.api.IssueRegistry`
 * points to this class so the Lint runner discovers it without classpath scanning.
 */
class BoundMaledictionIssueRegistry : IssueRegistry() {

    override val issues: List<Issue> = listOf(
        AudioFlingerOutputConfinementDetector.ISSUE_AUDIO_TRACK_OUTSIDE_DAEMON,
    )

    override val api: Int = CURRENT_API

    override val vendor: Vendor = Vendor(
        vendorName = "Vox Machina",
        identifier = "com.voxmachinaaudio.player",
        feedbackUrl = "https://github.com/MagosVox/VoxMachina/issues",
    )
}
