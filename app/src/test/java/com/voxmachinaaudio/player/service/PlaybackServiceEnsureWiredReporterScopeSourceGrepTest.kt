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

package com.voxmachinaaudio.player.service

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Native Tongues G2 Gate C cure wave W-C1a,
 * Scrutator P0-3. `PlaybackService.onCreate`'s
 * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.ensureWired]
 * call is the ONLY production site that ever holds the Service-scoped
 * `reporterScope` a rehydrated
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinPlaySessionReporter]
 * registration needs — if that call omits `reporterScope`, the deferred
 * Jellyfin site-3 wiring is NEVER completed after process death (no other
 * `ensureWired` caller can supply it), and play-session reporting silently
 * dies until the next enrollment-UI action.
 *
 * **Why source-structural (house idiom, precedent:
 * [com.voxmachinaaudio.player.network.enrollment.SubsonicEgressWallSourceGrepTest]).**
 * `PlaybackService` is not constructible in a JVM unit test (USB engine,
 * media session, foreground-service machinery), so the call-site shape is
 * pinned by reading the source.
 */
class PlaybackServiceEnsureWiredReporterScopeSourceGrepTest {

    @Test
    fun `PlaybackService's ensureWired call passes reporterScope`() {
        val src = readSource("service/PlaybackService.kt")
        // The onCreate rehydration call: ServerEnrollmentFacade
        //     .ensureWired(applicationContext, scrobbleOrchestrator, reporterScope = reporterScope)
        val callRegex = Regex(
            """\.ensureWired\(\s*applicationContext\s*,\s*scrobbleOrchestrator\s*,\s*reporterScope\s*=\s*reporterScope\s*\)""",
        )
        assertTrue(
            "PlaybackService.onCreate's ensureWired call must pass reporterScope = reporterScope — " +
                "it is the sole production site able to complete the deferred Jellyfin " +
                "PlaySessionReporter rehydration after process death (W-C1a Scrutator P0-3)",
            callRegex.containsMatchIn(src),
        )
    }

    private fun readSource(relativePath: String): String =
        File(findMainRoot(), relativePath).readText()

    private fun findMainRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player"),
                File(dir, "src/main/java/com/voxmachinaaudio/player"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("main source root not found")
    }
}
