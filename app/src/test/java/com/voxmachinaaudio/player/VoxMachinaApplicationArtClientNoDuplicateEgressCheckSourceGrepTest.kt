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

package com.voxmachinaaudio.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Native Tongues Gate A, A-P2 carry (removal of the
 * duplicate Coil-client egress check from [VoxMachinaApplication.newImageLoader]),
 * RETARGETED by the Walked Seam G1 P1 converged Reductor+Juris cure onto the
 * SHARED art-auth client factory.
 *
 * **Why source-structural (house idiom, precedent:
 * [com.voxmachinaaudio.player.network.library.LaneNeutralBrowseModelSourceGrepTest]):**
 * two invariants under proof here are ABSENCES a behavioral test cannot
 * witness — "`VoxMachinaApplication` never re-implements the EgressPolicy admission
 * check inline" and "the art-auth client wiring is DEFINED IN ONE PLACE, not
 * duplicated across `VoxMachinaApplication` and `PlaybackService`". A removed
 * interceptor registration, or a duplicated one, compiles to nothing a
 * unit-test layer can observe (the SSRF-refusal BEHAVIOUR on the art client
 * is still exercised, unchanged, via the inherited
 * [com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor] —
 * that coverage lives in
 * [com.voxmachinaaudio.player.network.security.SsrfGuardInterceptorTest]).
 * Reading the source and grepping for the pattern is the only test that goes
 * RED against a regression that reintroduces either an inline
 * `EgressPolicy.isAdmitted` call on the art path OR a second, divergent copy
 * of the art-auth wiring.
 *
 * **Boundaries asserted:**
 * - [VoxMachinaApplication.kt] must never call `EgressPolicy.isAdmitted` directly (the
 *   canonical, sole egress check on the art client is
 *   [com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor],
 *   inherited by ancestry).
 * - The art-auth wiring (guarded `descriptionClient` ancestry + registry-backed
 *   [com.voxmachinaaudio.player.network.NetworkArtAuthInterceptor]) lives
 *   ONCE, in [com.voxmachinaaudio.player.network.VoxNetworkModule.buildArtAuthenticatedClient].
 * - Both art paths — [VoxMachinaApplication.newImageLoader] and `PlaybackService`'s
 *   `artAuthClient` — CALL that shared factory and do NOT re-declare the
 *   interceptor wiring themselves (the anti-duplication guarantee).
 */
class VoxMachinaApplicationArtClientNoDuplicateEgressCheckSourceGrepTest {

    private fun readSource(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("source not found: $rel")
    }

    private fun crashLogger() = readSource("src/main/java/com/voxmachinaaudio/player/VoxMachinaApplication.kt")
    private fun voxNetworkModule() = readSource("src/main/java/com/voxmachinaaudio/player/network/VoxNetworkModule.kt")
    private fun playbackService() = readSource("src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt")

    @Test
    fun `VoxMachinaApplication does not re-implement EgressPolicy admission inline`() {
        val src = crashLogger()
        assertFalse(
            "VoxMachinaApplication.kt must not call EgressPolicy.isAdmitted directly -- " +
                "that duplicated SsrfGuardInterceptor's canonical check " +
                "(A-P2 carry, Native Tongues Gate A). The sole egress guard on " +
                "the art client must come from SsrfGuardInterceptor ancestry.",
            Regex("""EgressPolicy\s*\.\s*isAdmitted""").containsMatchIn(src),
        )
        assertFalse(
            "VoxMachinaApplication.kt must not import EgressPolicy at all -- with the " +
                "inline duplicate removed, this class has no remaining reason " +
                "to reference it.",
            src.contains("import com.voxmachinaaudio.player.network.util.EgressPolicy"),
        )
    }

    @Test
    fun `VoxMachinaApplication builds its art client from the shared factory, not inline wiring -- Walked Seam G1 P1`() {
        val src = crashLogger()
        assertTrue(
            "VoxMachinaApplication.newImageLoader must build its art client via the shared " +
                "VoxNetworkModule.buildArtAuthenticatedClient factory -- the single " +
                "definition of the art-auth wiring.",
            src.contains("VoxNetworkModule.buildArtAuthenticatedClient("),
        )
        assertFalse(
            "VoxMachinaApplication must NOT re-declare the NetworkArtAuthInterceptor wiring " +
                "inline -- that would reintroduce the very duplication the shared " +
                "factory removes (Walked Seam G1 P1, Reductor).",
            src.contains(".addInterceptor(NetworkArtAuthInterceptor("),
        )
    }

    @Test
    fun `PlaybackService's artAuthClient also routes through the shared factory, not a duplicate wiring`() {
        val src = playbackService()
        assertTrue(
            "PlaybackService.artAuthClient must build via the shared " +
                "VoxNetworkModule.buildArtAuthenticatedClient factory so the two " +
                "art paths carry auth identically by construction, not by copied wiring.",
            src.contains("VoxNetworkModule.buildArtAuthenticatedClient("),
        )
        assertFalse(
            "PlaybackService must NOT re-declare the NetworkArtAuthInterceptor wiring " +
                "inline -- single-definition discipline (Walked Seam G1 P1).",
            src.contains("NetworkArtAuthInterceptor(resolveProvider"),
        )
    }

    @Test
    fun `the shared factory carries the guarded ancestry plus the registry-backed art-auth interceptor -- positive control`() {
        val src = voxNetworkModule()
        assertTrue(
            "buildArtAuthenticatedClient must build off VoxNetworkModule.descriptionClient " +
                "-- this ancestry is what makes SsrfGuardInterceptor apply to the art path at " +
                "all; losing it would silently disarm the canonical guard.",
            src.contains("descriptionClient.newBuilder()"),
        )
        assertTrue(
            "buildArtAuthenticatedClient must register NetworkArtAuthInterceptor -- " +
                "R-G1-11's sanctioned third decorateUrl call site, now shared.",
            src.contains(".addInterceptor(") &&
                src.contains("NetworkArtAuthInterceptor(resolveProvider"),
        )
        assertTrue(
            "the factory's resolver must be registry-backed via " +
                "ServerEnrollmentFacade.resolveArtProvider, not the Gate A null stub.",
            src.contains("ServerEnrollmentFacade.resolveArtProvider(context, authority)"),
        )
        assertFalse(
            "the Gate A dormant no-arg NetworkArtAuthInterceptor() construction must be gone",
            src.contains(".addInterceptor(NetworkArtAuthInterceptor())"),
        )
    }
}
