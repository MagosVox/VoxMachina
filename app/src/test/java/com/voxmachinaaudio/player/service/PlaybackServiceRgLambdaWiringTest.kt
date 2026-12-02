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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Compact III Law XXVI item 4 attestation for:
 *  - [com.voxmachinaaudio.player.engine.PlaybackEngine.onRgTrackBoundary]
 *    (Rite of the Remembered Sink — G2, I-RG-LAMBDA-WIRED-AND-NULLED)
 *  - [com.voxmachinaaudio.player.engine.PlaybackEngine.onHardwareRgBoundary]
 *    (P1-3/7, I-HARDWARE-RG-AUDIBLE-BOUNDARY)
 *
 * **Feasibility note (documented per campaign §G2 Proof Obligation 6).** Instantiating
 * `PlaybackService` in a pure-JVM unit test is infeasible: it is an Android
 * [`android.app.Service`] whose `onCreate` opens `SharedPreferences`, constructs an
 * `AudioFocusAdapter`, builds a `NotificationChannel`, and registers `BroadcastReceiver`
 * instances — every step requires an Android `Context`. Robolectric would lift the
 * Context constraint but the test would then exercise framework I/O (DataStore,
 * `audio/scrobble/` workers, USB receiver registration) far beyond the wiring axis
 * Law XXVI item 4 names, and would couple G2 to the entire service-construction graph.
 *
 * The lambda-INVOCATION semantics are already pinned by
 * [com.voxmachinaaudio.player.engine.PlaybackEngineRgTrackBoundaryTest] which
 * exercises the engine side. The Field-level INVOCATION attestation in that test
 * proves the engine reads the field correctly. The remaining axis Law XXVI item 4
 * names is "the SERVICE assigns the field in `onCreate` and nulls it in `onDestroy`."
 *
 * **Substitute attestation.** This test pins the wiring axis by structurally
 * scanning the PlaybackService source for the two required sites per field:
 *
 *  1. `engine.onRgTrackBoundary =` / `engine.onHardwareRgBoundary =` each appear
 *     EXACTLY twice — once with a non-null lambda (onCreate assigner) and once with
 *     `null` (onDestroy null-out).
 *  2. Each non-null lambda routes to `dispatchHvcResyncCoalesced` with the correct
 *     reason string.
 *  3. Each null-out site sits inside the `onDestroy` method body.
 *
 * The structural scan cannot vacuously pass — if either assigner or null-out is
 * removed, the assertion fires.
 */
class PlaybackServiceRgLambdaWiringTest {

    private fun loadSource(): String {
        // Locate the source via repository-root probe (the test JVM cwd is the
        // `app/` Gradle subproject by default; absolute walk-up handles both that
        // and a root-cwd execution).
        val candidates = listOf(
            File("src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt"),
            File("app/src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt"),
        )
        val src = candidates.firstOrNull { it.isFile }
            ?: error("PlaybackService.kt source not found at any known relative location " +
                "(cwd=${File(".").absolutePath}); candidates checked: " +
                candidates.joinToString { it.path })
        return src.readText()
    }

    @Test
    fun `engine_onRgTrackBoundary appears exactly twice in source (assigner + null-out)`() {
        val src = loadSource()
        val sites = "engine\\.onRgTrackBoundary\\s*=".toRegex().findAll(src).count()
        assertEquals(
            "Expect exactly two assignment sites for engine.onRgTrackBoundary: one " +
                "onCreate assigner (non-null lambda) and one onDestroy null-out. " +
                "Additional sites indicate accidental re-wiring drift (Law XXVI item 4 risk).",
            2,
            sites,
        )
    }

    @Test
    fun `engine_onRgTrackBoundary assigner routes to dispatchHvcResyncCoalesced rg-track-boundary`() {
        val src = loadSource()
        // Match: engine.onRgTrackBoundary = { ... dispatchHvcResyncCoalesced("rg-track-boundary") ... }
        val assignerPattern = (
            "engine\\.onRgTrackBoundary\\s*=\\s*\\{[\\s\\S]*?" +
                "dispatchHvcResyncCoalesced\\s*\\(\\s*\"rg-track-boundary\"\\s*\\)" +
                "[\\s\\S]*?\\}"
            ).toRegex()
        assertTrue(
            "onCreate assigner must wire engine.onRgTrackBoundary to " +
                "dispatchHvcResyncCoalesced(\"rg-track-boundary\"). " +
                "Source did not contain the expected assignment shape — Law XXVI item 4 " +
                "assignment site is missing or mis-routed.",
            assignerPattern.containsMatchIn(src),
        )
    }

    @Test
    fun `engine_onRgTrackBoundary null-out lives inside onDestroy body`() {
        val src = loadSource()
        // Extract the onDestroy block (a coarse but stable scan — first `override fun onDestroy`
        // through the matching close brace at the same indent).
        val onDestroyStart = src.indexOf("override fun onDestroy()")
        assertNotEquals(
            "onDestroy method must exist in PlaybackService", -1, onDestroyStart
        )
        // Truncate to a generous tail window: onDestroy is well under 4 KB of source.
        val tail = src.substring(onDestroyStart, minOf(onDestroyStart + 8_000, src.length))
        assertTrue(
            "engine.onRgTrackBoundary = null must appear inside the onDestroy body — " +
                "symmetric with the onCreate assigner (Law XXVI item 4).",
            "engine\\.onRgTrackBoundary\\s*=\\s*null".toRegex().containsMatchIn(tail),
        )
    }

    // ---- P1-3/7 (I-HARDWARE-RG-AUDIBLE-BOUNDARY): onHardwareRgBoundary wiring ----

    @Test
    fun `engine_onHardwareRgBoundary appears exactly twice in source (assigner + null-out)`() {
        val src = loadSource()
        val sites = "engine\\.onHardwareRgBoundary\\s*=".toRegex().findAll(src).count()
        assertEquals(
            "Expect exactly two assignment sites for engine.onHardwareRgBoundary: one " +
                "onCreate assigner (non-null lambda) and one onDestroy null-out. " +
                "Additional sites indicate accidental re-wiring drift (Law XXVI item 4 / P1-3/7).",
            2,
            sites,
        )
    }

    /**
     * TA1 (what tested): Source scan of PlaybackService: the `engine.onHardwareRgBoundary` assigner is an argument-free lambda
     *   (`= {` with no `name ->`), its body checks `engine.rgSinkFlow.value == ...RgSink.HARDWARE` and calls
     *   `dispatchHvcResyncCoalesced("hardware-rg-boundary")` with the reason alone, and the service's text names
     *   `rgOverrideDb` nowhere.
     * TA2 (user-observable): At every track change under hardware normalization the DAC is re-set (and not under the digital
     *   sink), with no level carried from the commit: the dispatch reads the level of the track being heard (Rite of the Heard
     *   Level G2), so a volume lowered after a short track was queued is never undone by a stale captured level.
     * TA3 (semantics): Law XXVI item 4 (the assigner exists and routes); the Rite of the Heard Level G2 lock, F-HL-3 (the hook's
     *   level argument and the `rgOverrideDb` dispatch parameter retired) and L5'' (the sink gate stays live).
     */
    @Test
    fun `engine_onHardwareRgBoundary assigner is argument-free and routes to dispatchHvcResyncCoalesced hardware-rg-boundary via rgSinkFlow guard`() {
        val src = loadSource()
        val assigner = "engine\\.onHardwareRgBoundary\\s*=\\s*\\{([\\s\\S]*?)dispatchHvcResyncCoalesced\\s*\\(\\s*\"hardware-rg-boundary\"\\s*\\)"
            .toRegex().find(src)
        assertTrue(
            "onCreate assigner must wire engine.onHardwareRgBoundary to a lambda that calls " +
                "dispatchHvcResyncCoalesced(\"hardware-rg-boundary\") with the reason alone (Rite of the Heard Level G2: no level argument).",
            assigner != null,
        )
        assertTrue(
            "the assigner takes no argument: a `name ->` parameter would carry a level from the commit (F-HL-3)",
            !"^\\s*\\w+\\s*->".toRegex().containsMatchIn(assigner!!.groupValues[1]),
        )
        assertTrue(
            "The hardware-rg-boundary dispatch must be guarded by engine.rgSinkFlow.value == HARDWARE " +
                "(avoid spurious HVC resync when sink is DIGITAL/DISABLED at boundary fire time — P1-7, L5'').",
            "engine\\.rgSinkFlow\\.value\\s*==\\s*[\\w.]*RgSink\\.HARDWARE".toRegex().containsMatchIn(assigner.groupValues[1]),
        )
        // Code only: comment lines and line comments may still name the retired parameter in their history.
        val code = src.lines()
            .filterNot { it.trimStart().let { t -> t.startsWith("*") || t.startsWith("/*") } }
            .joinToString("\n") { it.substringBefore("//") }
        assertTrue(
            "rgOverrideDb is retired (Rite of the Heard Level G2, F-HL-3): no dispatch carries a captured level.",
            !code.contains("rgOverrideDb"),
        )
    }

    @Test
    fun `engine_onHardwareRgBoundary null-out lives inside onDestroy body`() {
        val src = loadSource()
        val onDestroyStart = src.indexOf("override fun onDestroy()")
        assertNotEquals(
            "onDestroy method must exist in PlaybackService", -1, onDestroyStart
        )
        val tail = src.substring(onDestroyStart, minOf(onDestroyStart + 8_000, src.length))
        assertTrue(
            "engine.onHardwareRgBoundary = null must appear inside the onDestroy body — " +
                "symmetric with the onCreate assigner (Law XXVI item 4 / P1-3/7).",
            "engine\\.onHardwareRgBoundary\\s*=\\s*null".toRegex().containsMatchIn(tail),
        )
    }

    // ---- Remediation Wave 2 [P1] cure (item 4): loudnessSelectionResolver wiring ----

    @Test
    fun `engine_loudnessSelectionResolver appears exactly twice in source (assigner + null-out)`() {
        val src = loadSource()
        val sites = "engine\\.loudnessSelectionResolver\\s*=".toRegex().findAll(src).count()
        assertEquals(
            "Expect exactly two assignment sites for engine.loudnessSelectionResolver: one " +
                "onCreate assigner (non-null lambda) and one onDestroy null-out. " +
                "Additional sites indicate accidental re-wiring drift (Law XXVI item 4 risk).",
            2,
            sites,
        )
    }

    @Test
    fun `engine_loudnessSelectionResolver assigner routes AppDatabase read through GainSourceCascade select`() {
        val src = loadSource()
        // Match: engine.loudnessSelectionResolver = ... { songId, tags -> ... AppDatabase ...
        // .loudnessMeasurementDao() ... GainSourceCascade.select( ... ) }
        val assignerPattern = (
            "engine\\.loudnessSelectionResolver\\s*=[\\s\\S]*?" +
                "AppDatabase[\\s\\S]*?loudnessMeasurementDao\\(\\)[\\s\\S]*?" +
                "GainSourceCascade\\.select\\("
            ).toRegex()
        assertTrue(
            "onCreate assigner must wire engine.loudnessSelectionResolver to a closure that " +
                "reads AppDatabase.loudnessMeasurementDao() and feeds the result into " +
                "GainSourceCascade.select — the engine→data cycle cure (Remediation Wave 2 " +
                "item 4). Source did not contain the expected assignment shape.",
            assignerPattern.containsMatchIn(src),
        )
    }

    @Test
    fun `engine_loudnessSelectionResolver assigner returns null on a caught exception, never folds into a Selection`() {
        val src = loadSource()
        // The resolver's catch clause must return null directly (return@resolver null),
        // not fall through to a GainSourceCascade.select(measuredLufs = null, ...) call —
        // preserving the pre-injection no-seed-on-DAO-failure behavior byte-for-byte
        // (see PlaybackEngine.loudnessSelectionResolver's own KDoc).
        assertTrue(
            "The resolver's catch (e: Exception) branch must return null directly " +
                "(return@resolver null) rather than folding into a cascade call — the two " +
                "engine-side prefetch call sites treat a null resolver return as " +
                "\"skip seeding entirely,\" matching the pre-injection catch's own " +
                "no-seed behavior.",
            "return@resolver null".toRegex().containsMatchIn(src),
        )
    }

    @Test
    fun `engine_loudnessSelectionResolver null-out lives inside onDestroy body`() {
        val src = loadSource()
        val onDestroyStart = src.indexOf("override fun onDestroy()")
        assertNotEquals(
            "onDestroy method must exist in PlaybackService", -1, onDestroyStart
        )
        val tail = src.substring(onDestroyStart, minOf(onDestroyStart + 8_000, src.length))
        assertTrue(
            "engine.loudnessSelectionResolver = null must appear inside the onDestroy body — " +
                "symmetric with the onCreate assigner (Law XXVI item 4).",
            "engine\\.loudnessSelectionResolver\\s*=\\s*null".toRegex().containsMatchIn(tail),
        )
    }

    // ---- Veritas Wave 3 [P0-doctrinal] cure: PENITENT leveling breach (INV-10 / §7) ----
    //
    // `computeHereticalGain` cannot be unit-tested behaviorally (PlaybackService cannot be
    // constructed in a plain-JVM test — see this file's own class KDoc); the decision LOGIC
    // it delegates to (HereticalGainResolver.resolve) is already exhaustively covered by
    // HereticalGainResolverTest, including proof that a REPLAYGAIN-sourced call never
    // consults any cached LOUDNESS measurement (the mutual-exclusion truth table test). What
    // remains untestable behaviorally — and is pinned here structurally, same convention as
    // every other wiring axis in this file — is that computeHereticalGain's OWN body forces
    // REPLAYGAIN (never NONE, never LOUDNESS) whenever the live policy is PENITENT, reading
    // selectedPolicy (the existing cached FidelityPolicy StateFlow), before it ever reaches
    // HereticalGainResolver.resolve.

    @Test
    fun `computeHereticalGain guards PENITENT policy — forces REPLAYGAIN via selectedPolicy, never a new derivation`() {
        val src = loadSource()
        val methodStart = src.indexOf("private fun computeHereticalGain(")
        assertNotEquals(
            "computeHereticalGain method must exist in PlaybackService", -1, methodStart,
        )
        val body = src.substring(methodStart, minOf(methodStart + 6_000, src.length))

        assertTrue(
            "computeHereticalGain must branch on selectedPolicy.value == FidelityPolicy.PENITENT " +
                "(INV-10 / campaign §7 Regent ruling) — the SAME cached policy StateFlow already " +
                "wired to HereticalSessionFactory's own getPolicy lambda, never a new derivation.",
            "selectedPolicy\\.value\\s*==\\s*FidelityPolicy\\.PENITENT".toRegex().containsMatchIn(body),
        )
        assertTrue(
            "the PENITENT branch must force NormalizationSource.REPLAYGAIN — reproducing " +
                "PENITENT's own pre-campaign legacy RG-only behavior exactly (cachedRgEnabled/" +
                "cachedRgMode gate active/inactive as before this campaign existed).",
            "NormalizationSource\\.REPLAYGAIN".toRegex().containsMatchIn(body),
        )
        assertTrue(
            "the non-PENITENT branch must fall through to the existing cachedNormalizationSource " +
                "mirror, unaffected by this guard (HERETICAL x LOUDNESS must resolve exactly as " +
                "the Remediation Wave 1 cure originally wired it).",
            "cachedNormalizationSource".toRegex().containsMatchIn(body),
        )
    }

    @Test
    fun `computeHereticalGain's PENITENT guard is the ONLY branch feeding HereticalGainResolver_resolve's normalizationSource argument`() {
        val src = loadSource()
        val methodStart = src.indexOf("private fun computeHereticalGain(")
        assertNotEquals(-1, methodStart)
        val body = src.substring(methodStart, minOf(methodStart + 6_000, src.length))
        // The resolve() call itself must pass the derived effective source, never
        // cachedNormalizationSource directly (which would re-open the PENITENT breach).
        assertTrue(
            "HereticalGainResolver.resolve's normalizationSource argument must be fed by the " +
                "PENITENT-guarded local (effectiveNormalizationSource), not cachedNormalizationSource " +
                "directly — passing the raw cached mirror straight through would re-open the exact " +
                "breach this cure closes.",
            "normalizationSource\\s*=\\s*effectiveNormalizationSource".toRegex().containsMatchIn(body),
        )
    }
}
