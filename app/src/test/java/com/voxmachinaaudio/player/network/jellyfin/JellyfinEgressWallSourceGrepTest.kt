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

package com.voxmachinaaudio.player.network.jellyfin

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Native Tongues G2 Gate B, G2-D
 * (`memory/proposed/campaign_rite_of_the_second_tongue.md` §3). Mirrors
 * [com.voxmachinaaudio.player.network.enrollment.SubsonicEgressWallSourceGrepTest]'s
 * own idiom and rationale: a behavioral MockWebServer-backed test cannot
 * witness "which [okhttp3.OkHttpClient] default a constructor falls back
 * to" — only reading the source catches a bare `OkHttpClient()` default
 * that would silently bypass [com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor]/
 * [com.voxmachinaaudio.player.network.RedactingHttpLogger]/the TLS
 * trust ladder entirely.
 *
 * **Was stricter than the Subsonic precedent (G2-D: "never a bare
 * `OkHttpClient()` default anywhere"); the gap has since closed.** [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient]'s
 * OWN constructor once defaulted to a bare `OkHttpClient()` — the pre-existing
 * Gate B (G1) gap this test's original wording named — but the Walked Seam
 * G1 P2-1 cure trued that default to
 * [com.voxmachinaaudio.player.network.VoxNetworkModule.httpClient]
 * (pinned by
 * [com.voxmachinaaudio.player.network.enrollment.SubsonicEgressWallSourceGrepTest]),
 * so both lane clients now default to the guarded module client from birth.
 * [JellyfinApiClient]'s own constructor default is
 * [com.voxmachinaaudio.player.network.VoxNetworkModule.httpClient] from
 * birth (this class's own KDoc, "never a bare `OkHttpClient()` default
 * anywhere") — this test pins BOTH the class's own default AND every
 * production call site across the whole `network/jellyfin/` package,
 * scanning every `.kt` file in the package rather than an enumerated file
 * list (there is exactly one production class in this package that
 * constructs an [okhttp3.OkHttpClient]-backed component this wave —
 * [JellyfinApiClient] itself — so a whole-package scan and an enumerated
 * list are equivalent today; the whole-package scan additionally catches
 * ANY future file added to this package without requiring this test to be
 * updated in lockstep, unlike the Subsonic precedent's enumerated list).
 */
class JellyfinEgressWallSourceGrepTest {

    private val bareConstructionRegex = Regex("""OkHttpClient\s*\(\s*\)""")

    @Test
    fun `no production file in network jellyfin constructs a bare OkHttpClient()`() {
        val packageDir = findPackageDir()
        val offenders = mutableMapOf<String, List<String>>()
        for (file in packageDir.listFiles { f -> f.isFile && f.extension == "kt" }.orEmpty()) {
            val src = file.readText()
            val matches = bareConstructionRegex.findAll(src).map { it.value }.toList()
            if (matches.isNotEmpty()) offenders[file.name] = matches
        }
        assertTrue(
            "network/jellyfin production file(s) construct a bare OkHttpClient(), bypassing the " +
                "egress wall (G2-D): $offenders",
            offenders.isEmpty(),
        )
    }

    @Test
    fun `JellyfinApiClient's own httpClient default is the guarded VoxNetworkModule client`() {
        val src = readSource("JellyfinApiClient.kt")
        assertTrue(
            "JellyfinApiClient's httpClient default must be VoxNetworkModule.httpClient",
            src.contains("client: OkHttpClient = VoxNetworkModule.httpClient"),
        )
        assertFalse(src.contains("OkHttpClient = OkHttpClient()"))
    }

    private fun readSource(fileName: String): String = File(findPackageDir(), fileName).readText()

    private fun findPackageDir(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player/network/jellyfin"),
                File(dir, "src/main/java/com/voxmachinaaudio/player/network/jellyfin"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("network/jellyfin source root not found")
    }
}
