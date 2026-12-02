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

package com.voxmachinaaudio.player.network.plex

import com.voxmachinaaudio.player.audio.scrobble.ScrobbleDispatchRegistry
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Dormancy regression pin — Native Tongues G4. At Gate B (NT-I5, "zero
 * production construction sites"), this test pinned EVERY Gate B production
 * type's own declaring-file-only construction. **Gate C narrows that pin to
 * exactly the wire-owner ruling (rite doc §4): [PlexApiClient]/
 * [PlexAccountApiClient]/[PlexCredentialProvider]/[PlexLibrarySource]/
 * [PlexTimelineReporter] are now LEGITIMATELY constructed outside their own
 * declaring files** — [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]
 * (enroll/editCredentials/runStartupOrphanSweep/wireReportersForEnrolled) and
 * [com.voxmachinaaudio.player.network.library.NetworkSourceCoordinator]
 * (buildEnrolledLibrarySource/probePlexReachable) are Gate C's own sanctioned
 * production callers, mirroring the Subsonic/Jellyfin lanes' own Gate C
 * construction-site widening (those lanes' equivalent Gate-B-era pins are
 * retired outright, not narrowed — this file keeps the ONE claim that
 * remains TRUE post-Gate-C: [PlexScrobbleTarget] stays dormant per the
 * wire-owner ruling, [PlexTimelineReporter] being the sole live `:/timeline`
 * wire).
 */
class PlexGateBDormancySourceGrepTest {

    private fun mainSrcRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(File(dir, "app/src/main"), File(dir, "src/main"))) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("app/src/main not found")
    }

    /** Blanks line comments and block comments (KDoc included) in ONE left-to-right pass that consumes strings (raw triple-quoted included)
     *  and char literals whole, so a comment opener inside one opens nothing, and a line comment is never read for a block opener. */
    private fun stripComments(src: String): String =
        Regex("""\x22{3}[\s\S]*?\x22{3}|\x22[^\x22\\\n]*+(?:\\.[^\x22\\\n]*+)*+\x22|'(?:\\u[0-9a-fA-F]{4}|\\.|[^'\\\n])'|//[^\n]*|/\*[\s\S]*?\*/""")
            .replace(src) { if (it.value.startsWith("/")) "" else it.value }

    /** [allowedFiles] are path SUFFIXES (declaring file + sanctioned factory) —
     *  a construction-shaped literal match inside any OTHER `.kt` file under
     *  `app/src/main` fails this test. */
    private fun assertNoConstructionOutside(constructorLiteral: String, allowedFiles: Set<String>) {
        val root = mainSrcRoot()
        val offenders = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { file -> allowedFiles.none { file.path.replace('\\', '/').endsWith(it) } }
            .filter { file -> stripComments(file.readText()).contains(constructorLiteral) }
            .map { it.path }
            .toList()
        assertTrue(
            "Unexpected production construction site(s) for $constructorLiteral: $offenders",
            offenders.isEmpty(),
        )
    }

    @Test
    fun `PlexScrobbleTarget has no production construction site outside its own declaring file and factory`() {
        assertNoConstructionOutside(
            "PlexScrobbleTarget(",
            setOf(
                "audio/scrobble/plex/PlexScrobbleTarget.kt",
                "audio/scrobble/plex/PlexScrobbleTargetFactory.kt",
            ),
        )
    }

    @Before
    fun resetRegistry() {
        CredentialProviderRegistry.resetForTest()
    }

    @After
    fun tearDownRegistry() {
        CredentialProviderRegistry.resetForTest()
    }

    @Test
    fun `ScrobbleDispatchRegistry PLEX_PREFIX resolve never returns Handled`() {
        // Companion assertion to ScrobbleDispatchRegistry.PLEX_PREFIX's own
        // KDoc "ALWAYS RecognizedNoHandler this gate" — belongs alongside the
        // construction-site pins above since it is this SAME dormancy claim,
        // expressed behaviourally rather than structurally.
        val resolution = ScrobbleDispatchRegistry.resolve("${ScrobbleDispatchRegistry.PLEX_PREFIX}some-server-id")
        assertTrue(
            "plex: rows must never resolve Handled this gate: $resolution",
            resolution is ScrobbleDispatchRegistry.Resolution.RecognizedNoHandler,
        )
    }
}
