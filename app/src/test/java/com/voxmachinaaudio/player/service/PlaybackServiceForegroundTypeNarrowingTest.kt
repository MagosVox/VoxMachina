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

import org.junit.Assert.assertEquals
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
 *  3. The four network-tier collectors call the re-promotion on both edges, with
 *     no timer and no refusal latch between the edge and the platform call.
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
            "it",
            "narrowed",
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
                source.contains("val $local = currentForegroundServiceTypes()") ||
                    source.contains("var $local = currentForegroundServiceTypes()"),
            )
        }
    }

    @Test
    fun `network-playback collector mirrors the predicate and repromotes on both edges`() {
        assertTrue(
            "network collector must record the predicate into networkPlaybackActiveForFgs",
            source.contains("networkPlaybackActiveForFgs = active"),
        )
    }

    @Test
    fun `four network-tier collectors call repromoteForegroundTypes unfiltered`() {
        assertFalse(
            "falling edges must reach the re-promotion: no `if (active)` filter before it",
            Regex("""if\s*\(\s*active\s*\)\s*repromoteForegroundTypes""").containsMatchIn(source),
        )
        val calls = Regex("""(?<!fun )repromoteForegroundTypes\(\)""").findAll(source).count()
        assertTrue("expected one repromoteForegroundTypes() call per collector (4), found $calls", calls >= 4)
    }

    @Test
    fun `repealed machinery is absent`() {
        for (gone in listOf(
            "ForegroundTypeSettler",
            "dataSyncRefused",
            "processStartObserver",
            "promoteWithFallback(",
            "maybeWidenForegroundTypes",
            "requiresRepromotion",
        )) {
            assertFalse("`$gone` must not appear in PlaybackService", source.contains(gone))
        }
    }

    @Test
    fun `repromote and the three promotion sites call promoteWithDataSyncFallback directly`() {
        val uses = Regex("""ForegroundServiceTypePolicy\.promoteWithDataSyncFallback\(""").findAll(source).count()
        assertTrue("three promotion sites plus repromoteForegroundTypes, found $uses", uses >= 4)
        val repromote = Regex("""private fun repromoteForegroundTypes\(""").find(source)
        assertTrue("repromoteForegroundTypes exists", repromote != null)
        val body = source.substring(repromote!!.range.first, minOf(source.length, repromote.range.first + 1200))
        assertTrue("repromote uses the fallback", body.contains("promoteWithDataSyncFallback("))
        assertTrue("repromote compares typesDiffer", body.contains("typesDiffer("))
    }

    @Test
    fun `each promotion site falls back before it can stopSelf`() {
        val sites = Regex("""ForegroundServiceTypePolicy\.promoteWithDataSyncFallback\(""").findAll(source).map { it.range.first }.toList()
        for (at in sites) {
            val window = source.substring(at, minOf(source.length, at + 800))
            val stop = window.indexOf("stopSelf(")
            val catchAt = window.indexOf("catch")
            assertTrue("site at $at: stopSelf only inside a catch following the fallback call", stop == -1 || (catchAt in 0 until stop))
        }
    }

    @Test
    fun `onTimeout exists and re-promotes before any stopSelf`() {
        val m = Regex("""override fun onTimeout\(startId: Int, fgsType: Int\)""").find(source)
        assertTrue("onTimeout(startId, fgsType) override must exist", m != null)
        val body = source.substring(m!!.range.first, minOf(source.length, m.range.first + 3000))
        val promote = body.indexOf("promoteWithDataSyncFallback")
        val direct = body.indexOf("startForeground(")
        val repromote = listOf(promote, direct).filter { it >= 0 }.minOrNull() ?: -1
        assertTrue("onTimeout must re-promote", repromote >= 0)
        assertTrue("re-promotion strips the timed-out type", body.contains("lastForegroundTypes and fgsType.inv()"))
        val stop = statementIndex(body, "stopSelf()")
        assertTrue("stopSelf must exist as the failure path", stop >= 0)
        assertTrue("re-promotion precedes stopSelf", repromote < stop)
        assertTrue("stopSelf is under a catch", body.substring(repromote, stop).contains("catch"))
    }

    @Test
    fun `onTimeout refused narrowing leaves the foreground before stopSelf`() {
        val m = Regex("""override fun onTimeout\(startId: Int, fgsType: Int\)""").find(source)
        assertTrue("onTimeout(startId, fgsType) override must exist", m != null)
        val body = source.substring(m!!.range.first, minOf(source.length, m.range.first + 3000))
        val catchAt = body.indexOf("catch")
        assertTrue("onTimeout must have a catch arm", catchAt >= 0)
        val arm = body.substring(catchAt)
        val remove = statementIndex(arm, "stopForeground(STOP_FOREGROUND_REMOVE)")
        val stop = statementIndex(arm, "stopSelf()")
        assertTrue("catch arm must call stopForeground(STOP_FOREGROUND_REMOVE)", remove >= 0)
        assertTrue("catch arm must call stopSelf()", stop >= 0)
        assertTrue("stopForeground precedes stopSelf in the refused-narrowing arm", remove < stop)
        val latch = statementIndex(arm, "isForegrounded = false")
        assertTrue("catch arm must clear isForegrounded", latch >= 0)
        assertTrue("isForegrounded = false precedes stopForeground in the refused-narrowing arm", latch < remove)
    }

    @Test
    fun `repromoteForegroundTypes returns early when not foregrounded`() {
        val m = Regex("""private fun repromoteForegroundTypes\(\)""").find(source)
        assertTrue("repromoteForegroundTypes must exist", m != null)
        val body = source.substring(m!!.range.first, minOf(source.length, m.range.first + 600))
        val guard = statementIndex(body, "if (!isForegrounded) return")
        val promote = body.indexOf("startForeground(")
        assertTrue("repromote must guard on !isForegrounded", guard >= 0)
        assertTrue("the guard precedes any startForeground", promote < 0 || guard < promote)
    }

    @Test
    fun `re-promotion notification passes the live notification fields`() {
        val start = source.indexOf("private fun buildRepromotionNotification(")
        assertTrue("buildRepromotionNotification must exist", start >= 0)
        val end = source.indexOf("return buildIdleNotification()", start)
        assertTrue("buildRepromotionNotification must end in the idle fallback", end > start)
        val body = source.substring(start, end)
        val calls = Regex("""buildMediaNotification\(""").findAll(body).map { it.range.first }.toList()
        assertEquals("heretical and engine branches each build a media notification", 2, calls.size)
        for (at in calls) {
            val args = body.substring(at, body.indexOf("\n                )", at).let { if (it < 0) body.length else it })
            assertTrue("call must pass latestSyncedState?.title: $args", args.contains("latestSyncedState?.title"))
            assertTrue("call must pass latestSyncedState?.artist: $args", args.contains("latestSyncedState?.artist"))
            assertTrue("call must pass lastPublishedArt: $args", args.contains("lastPublishedArt"))
        }
        val publish = source.indexOf("private fun publishMetadataAndNotification(")
        assertTrue("publishMetadataAndNotification must exist", publish >= 0)
        val publishHead = source.substring(publish, minOf(source.length, publish + 400))
        assertTrue(
            "publishMetadataAndNotification must assign lastPublishedArt",
            publishHead.contains("lastPublishedArt = "),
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

    /** Index of the first line whose code (not a `//` comment) starts with [call]; -1 if none. */
    private fun statementIndex(text: String, call: String): Int =
        Regex("(?m)^[ \\t]*" + Regex.escape(call)).find(text)?.range?.first ?: -1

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
