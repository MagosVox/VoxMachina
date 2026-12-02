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

package com.voxmachinaaudio.player.network.enrollment

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Native Tongues G1 Gate C cure wave, Cure 1 (egress
 * wall). Every production [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient]
 * construction passes an explicit, guarded [okhttp3.OkHttpClient] second
 * argument (defense-in-depth call-site discipline retained).
 *
 * **The class default is now guarded too (Walked Seam G1 P2-1).** The
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient] `client`
 * parameter once defaulted to a bare `OkHttpClient()` that rode entirely
 * outside [com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor]/
 * [com.voxmachinaaudio.player.network.RedactingHttpLogger]/the TLS trust
 * ladder — so a bare single-arg `SubsonicApiClient(hostAuthority)` call would
 * once have silently bypassed the whole egress wall. P2-1 trued that default to
 * [com.voxmachinaaudio.player.network.VoxNetworkModule.httpClient], so the
 * default is guarded from birth; the explicit-second-argument discipline pinned
 * below is now belt-and-braces rather than the sole guard, and is pinned
 * alongside the class default itself.
 *
 * **Why source-structural (house idiom, precedent:
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClientLiteralPrefixSourceGrepTest]).**
 * A behavioral test cannot witness this obligation — MockWebServer-backed
 * round-trip tests would pass identically whether the guarded client or a
 * bare default were used; only reading the source (or a real SSRF-refusal
 * integration test per host, which this codebase does not maintain for every
 * call site) catches a future call site that forgets the second argument.
 *
 * Every production file known to construct [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient]
 * as of this cure is listed explicitly — a NEW production call site must be
 * added to [PRODUCTION_FILES] or this test cannot see it (a deliberate,
 * documented boundary of the source-structural approach, not a silent gap).
 */
class SubsonicEgressWallSourceGrepTest {

    private val singleArgConstructionRegex = Regex("""SubsonicApiClient\(\s*[^,()]+\s*\)""")

    private val PRODUCTION_FILES = listOf(
        "audio/scrobble/subsonic/SubsonicScrobbleTargetFactory.kt",
        "audio/scrobble/ScrobbleSubmissionPass.kt",
        "network/library/NetworkSourceCoordinator.kt",
        "network/enrollment/ServerEnrollmentFacade.kt",
    )

    @Test
    fun `no production SubsonicApiClient construction relies on the bare single-arg default`() {
        for (relativePath in PRODUCTION_FILES) {
            val src = readSource(relativePath)
            val offenders = singleArgConstructionRegex.findAll(src).map { it.value }.toList()
            assertTrue(
                "$relativePath has a bare single-arg SubsonicApiClient(...) construction " +
                    "(relies on the class's own OkHttpClient() default, bypassing the egress " +
                    "wall): $offenders",
                offenders.isEmpty(),
            )
        }
    }

    @Test
    fun `SubsonicApiClient's own client default is the guarded VoxNetworkModule client -- Walked Seam G1 P2-1`() {
        val src = readSource("network/subsonic/SubsonicApiClient.kt")
        assertTrue(
            "SubsonicApiClient's client default must be VoxNetworkModule.httpClient " +
                "(Walked Seam G1 P2-1) -- a construction with no explicit client arg must " +
                "inherit the guarded module client, never a bare OkHttpClient() outside the wall",
            src.contains("client: OkHttpClient = VoxNetworkModule.httpClient"),
        )
        assertFalse(
            "the pre-P2-1 bare OkHttpClient() client default must be gone",
            src.contains("OkHttpClient = OkHttpClient()"),
        )
    }

    @Test
    fun `SubsonicScrobbleTargetFactory create's own httpClient default is the guarded VoxNetworkModule client`() {
        val src = readSource("audio/scrobble/subsonic/SubsonicScrobbleTargetFactory.kt")
        assertTrue(
            "httpClient default must be VoxNetworkModule.httpClient, not a bare OkHttpClient()",
            src.contains("httpClient: OkHttpClient = VoxNetworkModule.httpClient"),
        )
        assertFalse(src.contains("OkHttpClient = OkHttpClient()"))
    }

    @Test
    fun `ScrobbleSubmissionPass run's subsonicHttpClient default is the guarded VoxNetworkModule client`() {
        val src = readSource("audio/scrobble/ScrobbleSubmissionPass.kt")
        assertTrue(
            "subsonicHttpClient default must be VoxNetworkModule.httpClient, not a bare OkHttpClient()",
            src.contains("subsonicHttpClient: OkHttpClient = VoxNetworkModule.httpClient"),
        )
    }

    @Test
    fun `ServerEnrollmentFacade never defaults an httpClient param to a bare OkHttpClient()`() {
        val src = readSource("network/enrollment/ServerEnrollmentFacade.kt")
        assertFalse(
            "every httpClient default in ServerEnrollmentFacade must be VoxNetworkModule.httpClient",
            src.contains("httpClient: OkHttpClient = OkHttpClient()"),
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
