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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Structural wiring witness for the Gate 5 build-item-2 dataSync narrowing —
 * SNC Resurrection II (Regent ruling 2026-08-24).
 *
 * [PlaybackService] cannot be instantiated on the JVM (Android framework +
 * native engine dependencies; no Robolectric in the test deps), so — per the
 * codebase's established source-grep idiom (e.g.
 * [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdNoSubmitSourceGrepTest],
 * `PlaybackServiceScrobbleWiringTest`'s path-level-proof rationale) — this test
 * pins the STRUCTURAL shape of the wiring in the service source:
 *
 *  1. The pre-Gate-5 static `foregroundServiceTypes` bitmask is gone: no
 *     promotion site can fall back to an unconditional `|dataSync`.
 *  2. Every `startForeground(` call site passes a per-promotion computed
 *     bitmask (`currentForegroundServiceTypes()` result, or the widening
 *     helper's `desired`).
 *  3. The widening re-promotion helper exists and is invoked from BOTH rising
 *     edges: the network-playback-active collector and the download-state
 *     collector.
 *
 * The bitmask VALUES are behaviorally pinned in [ForegroundServiceTypePolicyTest];
 * this file proves the service actually consumes that policy at every seam.
 */
class PlaybackServiceForegroundTypeNarrowingTest {

    private val source: String by lazy {
        readAppSource("src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt")
    }

    @Test
    fun `static foregroundServiceTypes bitmask is gone`() {
        assertFalse(
            "The static `foregroundServiceTypes` field (unconditional mediaPlayback|dataSync) " +
                "was repealed by Gate 5 build item 2 — no promotion site may resurrect it",
            source.contains("val foregroundServiceTypes"),
        )
    }

    @Test
    fun `every startForeground site passes a computed per-promotion bitmask`() {
        // All three-arg startForeground( call sites in the service. Each must pass
        // one of the computed locals / the widening helper's `desired` — never a
        // ServiceInfo literal and never a static field.
        val callSites = Regex(
            """startForeground\(\s*NOTIFICATION_ID,.*?,\s*(\w+),?\s*\)""",
            RegexOption.DOT_MATCHES_ALL,
        ).findAll(source).map { it.groupValues[1] }.toList()

        assertTrue(
            "Expected at least the six promotion call expressions plus the widening " +
                "re-promotion site; found ${callSites.size}",
            callSites.size >= 6,
        )
        val allowed = setOf(
            "idlePromotionTypes",
            "sessionPromotionTypes",
            "hereticalPromotionTypes",
            "desired",
        )
        for (arg in callSites) {
            assertTrue(
                "startForeground type argument `$arg` is not a per-promotion computed " +
                    "bitmask (allowed: $allowed)",
                arg in allowed,
            )
        }
    }

    @Test
    fun `each computed promotion local is assigned from currentForegroundServiceTypes`() {
        for (local in listOf("idlePromotionTypes", "sessionPromotionTypes", "hereticalPromotionTypes")) {
            assertTrue(
                "`$local` must be computed from currentForegroundServiceTypes() at its promotion site",
                source.contains("val $local = currentForegroundServiceTypes()"),
            )
        }
    }

    @Test
    fun `widening re-promotion is wired from the network-playback rising edge`() {
        // The unconditional combine collector must both mirror the predicate for
        // the FGS computation and trigger widening on the rising edge.
        assertTrue(
            "network collector must record the predicate into networkPlaybackActiveForFgs",
            source.contains("networkPlaybackActiveForFgs = active"),
        )
        assertTrue(
            "network collector must trigger widening re-promotion on the rising edge",
            source.contains("if (active) maybeWidenForegroundTypes()"),
        )
    }

    @Test
    fun `widening re-promotion is wired from the download-state rising edge`() {
        assertTrue(
            "download-state collector must exist and trigger widening on its rising edge",
            source.contains("downloadCoordinator.state") &&
                source.contains(".collect { active -> if (active) maybeWidenForegroundTypes() }"),
        )
    }

    @Test
    fun `widening helper re-promotes only on widening and records the new mask`() {
        assertTrue(
            "maybeWidenForegroundTypes must consult the widening-only decision",
            source.contains("ForegroundServiceTypePolicy.requiresRepromotion(lastForegroundTypes, desired)"),
        )
        assertTrue(
            "successful widening must record lastForegroundTypes = desired",
            source.contains("lastForegroundTypes = desired"),
        )
    }

    @Test
    fun `manifest keeps the superset declaration`() {
        val manifest = readAppSource("src/main/AndroidManifest.xml")
        assertTrue(
            "Manifest must keep declaring the superset mediaPlayback|dataSync — " +
                "the runtime narrows WITHIN the manifest declaration, never beyond it",
            manifest.contains("android:foregroundServiceType=\"mediaPlayback|dataSync\""),
        )
    }

    // ---- helpers ----

    private fun readAppSource(relativePath: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidates = listOf(File(dir, "app/$relativePath"), File(dir, relativePath))
            for (candidate in candidates) {
                if (candidate.isFile) return candidate.readText()
            }
            dir = dir.parentFile
        }
        error("Could not locate $relativePath from ${System.getProperty("user.dir")}")
    }
}
