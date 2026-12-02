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

package com.voxmachinaaudio.player.network.stream

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Native Tongues G2 Gate C
 * (`memory/proposed/campaign_rite_of_the_second_tongue.md` §4 Gate C,
 * "dossier `recordWitness` wiring" carry). Mirrors
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinEgressWallSourceGrepTest]'s
 * own idiom: a behavioral test cannot witness "which call sites pass a
 * `rangeWitnessSink` argument" as cleanly as reading the source can.
 *
 * **NT-I5 — DLNA/Subsonic byte-identity, ONE lawful wired site (Gate C wave
 * 2).** [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver.openNetworkPipeline]
 * is the lane-aware engine construction site named in the campaign's own
 * carry text — it threads a live
 * [com.voxmachinaaudio.player.network.stream.dossierRangeWitnessSink]
 * built from [com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry]'s
 * ALREADY-RESOLVED provider type (no new blocking read), non-null ONLY when
 * that lookup resolves to a
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinCredentialProvider] —
 * a `null`/unenrolled/Subsonic-lane `sourceServerId` still resolves to `null`
 * there, byte-identically. [com.voxmachinaaudio.player.engine.queue.QueueEventBridge]
 * and [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher]'s
 * own `NetworkInputStream.open(...)` call sites remain OUTSIDE this wave's
 * scope (DSD cold-start/prewarm paths, a declared carry of their own) — every
 * `open(...)` call in EITHER of those two files still omits `rangeWitnessSink`
 * entirely, defaulting to `null`. This test pins both halves of that claim so
 * neither drifts silently.
 */
class NetworkInputStreamRangeWitnessSourceGrepTest {

    private val rangeWitnessSinkArgRegex = Regex("""rangeWitnessSink\s*=""")

    @Test
    fun `no NetworkInputStream open call site in QueueEventBridge or SessionCreationDispatcher passes a rangeWitnessSink argument (declared carry)`() {
        val stillNullFiles = listOf(
            "engine/queue/QueueEventBridge.kt",
            "engine/session/SessionCreationDispatcher.kt",
        )
        val offenders = mutableMapOf<String, List<String>>()
        for (relativePath in stillNullFiles) {
            val file = findSourceFile(relativePath) ?: continue
            val src = file.readText()
            val matches = rangeWitnessSinkArgRegex.findAll(src).map { it.value }.toList()
            if (matches.isNotEmpty()) offenders[relativePath] = matches
        }
        assertTrue(
            "an engine call site now passes rangeWitnessSink -- update this test's own KDoc " +
                "and NT-I5 claim rather than leaving this pin stale: $offenders",
            offenders.isEmpty(),
        )
    }

    @Test
    fun `AndroidPlaybackSourceResolver is the ONE production call site that passes a rangeWitnessSink argument`() {
        val src = findSourceFile("engine/workflow/AndroidPlaybackSourceResolver.kt")?.readText()
            ?: throw IllegalStateException("AndroidPlaybackSourceResolver.kt not found")
        assertTrue(
            "AndroidPlaybackSourceResolver.openNetworkPipeline must thread the dossier witness " +
                "sink -- this is the lane-aware engine construction site the campaign's Gate C " +
                "carry text names; if this pin fails the wiring regressed",
            rangeWitnessSinkArgRegex.containsMatchIn(src),
        )
        assertTrue(
            "the wired sink must be produced by the lane-agnostic production factory, " +
                "not an ad-hoc closure",
            src.contains("dossierRangeWitnessSink("),
        )
    }

    @Test
    fun `NetworkInputStream's own rangeWitnessSink constructor and companion params default to null`() {
        val src = readSource("NetworkInputStream.kt")
        assertTrue(
            "constructor param must default null (NT-I5)",
            src.contains("private val rangeWitnessSink: RangeWitnessSink? = null,"),
        )
        assertTrue(
            "companion open() param must default null (NT-I5)",
            src.contains("rangeWitnessSink: RangeWitnessSink? = null,"),
        )
    }

    private fun readSource(fileName: String): String = File(findPackageDir(), fileName).readText()

    private fun findPackageDir(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player/network/stream"),
                File(dir, "src/main/java/com/voxmachinaaudio/player/network/stream"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("network/stream source root not found")
    }

    private fun findSourceFile(relativePathFromMainJava: String): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player/$relativePathFromMainJava"),
                File(dir, "src/main/java/com/voxmachinaaudio/player/$relativePathFromMainJava"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        return null
    }
}
