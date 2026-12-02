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

package com.voxmachinaaudio.player.doctrine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit, Gate 2-A (re-keyed at Gate 3) - the source pins that hold the rite's negative
 * laws: the creed is LIT at Gate 3 through exactly one production write path (the picker row, then
 * `applyFidelityPolicy`; the Gate 2-A DARK table is lifted and replaced by the LIT table below), the
 * modulating path applies NO gain stage of its own
 * (the unit's intrinsic -6.02 dB is the only headroom), and the Signal Path card draws the MODULATION
 * stage where the law puts it.
 *
 * Every pin reads main source with comment-only lines blanked ([ShapedBitSources.code]), so prose
 * can neither satisfy nor trip a pin. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class ShapedBitPinsTest {

    /**
     * TA1 (what tested): Walks every main Kotlin file and collects each code line that names
     *   `FidelityPolicy.MODULATED_DSD`; asserts the exact LIT file table (FidelityPolicy.kt 3,
     *   FidelityPolicyRefusal.kt 1, PlaybackEngine.kt 2, QueueEventBridge.kt 1, DsdRegimeRouter.kt 1,
     *   RegimeClassifier.kt 1, RegimeRanker.kt 1, SessionCreationDispatcher.kt 1, CreedWitnessTrigger.kt 3,
     *   ArtificersAnnexScreen.kt 1, ModulatedRatePicker.kt 4, SettingsPlaybackSection.kt 1); that EVERY line
     *   is a READ shape (a `==`, `!=`, a `when` arm whose CONDITION is the creed - `FidelityPolicy.MODULATED_DSD
     *   ->` - or the engine's `in setOf(` allow-list), EXCEPT exactly two declared shapes - the pure refusal
     *   QUERY (`fidelityPolicyRefusalFor(FidelityPolicy.MODULATED_DSD, ...)`, which selects nothing; exactly
     *   two sites: the picker's enable predicate and the witness trigger's consumption predicate) and the one
     *   WRITE (`onPolicyChanged(FidelityPolicy.MODULATED_DSD)`, the picker row's click); that the write shape
     *   occurs exactly once in the whole tree and in `ModulatedRatePicker.kt`; that no line assigns, lists,
     *   aliases or YIELDS the creed (a `when` arm `-> FidelityPolicy.MODULATED_DSD` is a write shape and
     *   fails); and that a bare `MODULATED_DSD` outside the qualified form appears only as the enum entry and
     *   the classifier's two log strings.
     *   CENSUS SCOPE - one literal, one door: this census counts the creed BY NAME. Two value-carried paths
     *   reach the same door without naming it and sit outside the by-name census by construction: the cold-
     *   start pending re-apply (`CreedWitnessTrigger` carries the STORED value from `loadFidelityPolicy`) and
     *   the playlist-override restore (`PlaybackViewModel` re-applies the saved previous policy value). Both
     *   go through the typed admission (`fidelityPolicyRefusalFor` / `applyFidelityPolicy`), which no value can
     *   bypass; the second pin below holds that door.
     * TA2 (user-observable): The modulation creed can be chosen by exactly one listener gesture - the
     *   picker row - and can be restored from the store only by name through the one policy writer; any
     *   second site that could select it fails this pin by an explicit, reviewed edit. (Re-keyed from the
     *   Gate 2-A DARK table at Gate 3, when the dark law lifted.)
     * TA3 (semantics): Ruling F-G lifted at the picker gate (campaign invariant I8: one write path) and
     *   invariant I9 (the sacred three unchanged); the allow-list in `PlaybackEngine.setFidelityPolicy` is
     *   deliberately an acceptance test of a value, not a source of one.
     */
    @Test
    fun `the creed is lit - exactly one production site selects it, every other mention is a read`() {
        val pattern = Regex("""FidelityPolicy\.MODULATED_DSD""")
        val lines = mutableListOf<Triple<String, Int, String>>()
        for (file in ShapedBitSources.allMainKotlin()) {
            ShapedBitSources.code(file.readText()).lines().forEachIndexed { index, line ->
                if (pattern.containsMatchIn(line)) lines += Triple(ShapedBitSources.relativeOf(file), index + 1, line.trim())
            }
        }
        val table = lines.groupingBy { it.first }.eachCount()
        assertEquals(
            mapOf(
                "common/FidelityPolicy.kt" to 3,
                "engine/FidelityPolicyRefusal.kt" to 1,
                "engine/PlaybackEngine.kt" to 2,
                "engine/queue/QueueEventBridge.kt" to 1,
                "engine/regime/DsdRegimeRouter.kt" to 1,
                "engine/regime/RegimeClassifier.kt" to 1,
                "engine/regime/RegimeRanker.kt" to 1,
                "engine/session/SessionCreationDispatcher.kt" to 1,
                "service/CreedWitnessTrigger.kt" to 3,
                "ui/screens/ArtificersAnnexScreen.kt" to 1,
                "ui/screens/settings/ModulatedRatePicker.kt" to 4,
                "ui/screens/settings/SettingsPlaybackSection.kt" to 1,
            ),
            table,
        )
        val writeShape = Regex("""\bonPolicyChanged\(FidelityPolicy\.MODULATED_DSD\)""")
        val queryShape = Regex("""\bfidelityPolicyRefusalFor\(FidelityPolicy\.MODULATED_DSD,""")
        // A `when` arm is a READ only when the creed is its CONDITION (left of the arrow); an arm that YIELDS the
        // creed (`-> FidelityPolicy.MODULATED_DSD`) selects it and is a write shape.
        val readShape = Regex("""(==|!=|FidelityPolicy\.MODULATED_DSD\s*->|\bin setOf\()""")
        val selects = Regex(
            """(?<![=!<>])=\s*FidelityPolicy\.MODULATED_DSD|->\s*FidelityPolicy\.MODULATED_DSD|\(\s*FidelityPolicy\.MODULATED_DSD\s*\)|listOf\([^)]*FidelityPolicy\.MODULATED_DSD""",
        )
        val queryFiles = setOf("ui/screens/settings/ModulatedRatePicker.kt", "service/CreedWitnessTrigger.kt")
        var writes = 0
        var queries = 0
        for ((file, line, text) in lines) {
            when {
                writeShape.containsMatchIn(text) -> {
                    writes++
                    assertEquals("the one write lives in the picker", "ui/screens/settings/ModulatedRatePicker.kt", file)
                }
                queryShape.containsMatchIn(text) -> {
                    queries++
                    assertTrue("a refusal query of the creed outside the picker and the trigger: $file", file in queryFiles)
                }
                else -> {
                    assertTrue("$file:$line is not a read shape: $text", readShape.containsMatchIn(text))
                    assertFalse("$file:$line assigns or passes the creed: $text", selects.containsMatchIn(text))
                }
            }
        }
        assertEquals("exactly one production write path of the creed (the picker row)", 1, writes)
        assertEquals("exactly two refusal queries naming the creed (the picker's enable, the trigger's consume)", 2, queries)
        // The creed is never named without its qualifier except as the enum entry and the classifier's log strings.
        val bare = Regex("""(?<!FidelityPolicy\.)\bMODULATED_DSD\b""")
        val bareSites = mutableMapOf<String, Int>()
        for (file in ShapedBitSources.allMainKotlin()) {
            val n = ShapedBitSources.code(file.readText()).lines().count { bare.containsMatchIn(it) }
            if (n > 0) bareSites[ShapedBitSources.relativeOf(file)] = n
        }
        assertEquals(mapOf("common/FidelityPolicy.kt" to 1, "engine/regime/RegimeClassifier.kt" to 2), bareSites)
    }

    /**
     * TA1 (what tested): `saveFidelityPolicy(` is called in exactly one place in main code, inside the
     *   LOCKED body of `PlaybackService.applyFidelityPolicy` (`applyFidelityPolicyLocked`); `CreedWitnessTrigger`
     *   writes only through the injected `applyLocked` lambda and never names the store; its consumption
     *   branch applies `FidelityPolicy.BIT_PERFECT` with `persist = true` and the witnessed `decision.cause` (the store
     *   is rewritten and the durable notice raised in the same write) and its predicate is the engine's own
     *   admission query (`fidelityPolicyRefusalFor`), a `when` over its typed verdict: consumption only for a
     *   refusal for want of a native alternate, a HOLD (nothing applied persisted) for a refusal for want of read
     *   rates - the trigger never re-spells it as `nativeDsdRates`; its cold start applies the stored policy with
     *   `persist = false` (the DataStore left byte-identical).
     * TA2 (user-observable): The stored policy changes only by a listener's selection or by the single
     *   announced consumption (a DAC the creed cannot ride), and a restart never rewrites it.
     * TA3 (semantics): Campaign invariant I8 clause 2 (the consumption clause) and ruling F-N prime ("Not
     *   held, it gets consumed", 2026-10-23), narrowed for the unread-rates cause by F-SL-5 (Regent 2026-10-25,
     *   "Hold, don't consume"); the house write-ahead order of `applyFidelityPolicy`; G3 Veritas R3 (the predicate
     *   is deduplicated onto the one admission query).
     */
    @Test
    fun `the store changes only through applyFidelityPolicy and the consumption rewrites it to bit perfect`() {
        val callers = ShapedBitSources.allMainKotlin()
            .filter { f -> Regex("""\.saveFidelityPolicy\(""").containsMatchIn(ShapedBitSources.code(f.readText())) }
            .map { ShapedBitSources.relativeOf(it) }
        assertEquals(listOf("service/PlaybackService.kt"), callers)
        val service = ShapedBitSources.code(ShapedBitSources.source("service/PlaybackService.kt"))
        val applyAt = service.indexOf("private suspend fun applyFidelityPolicyLocked(")
        assertTrue(applyAt >= 0)
        val applyEnd = Regex("""\n {4}(?:\w+ )*fun """).find(service, applyAt + 20)?.range?.first ?: service.length
        val apply = service.substring(applyAt, applyEnd)
        assertTrue(
            "saveFidelityPolicy sits in the locked body, with the notice flag in the same call",
            apply.contains("stateStore.saveFidelityPolicy(policy, creedConsumedNotice = consumedCause)"),
        )
        assertEquals(1, Regex("""\.saveFidelityPolicy\(""").findAll(service).count())

        val trigger = ShapedBitSources.code(ShapedBitSources.source("service/CreedWitnessTrigger.kt"))
        assertFalse("the trigger never names the store", trigger.contains("stateStore") || trigger.contains("saveFidelityPolicy"))
        assertTrue(
            "the trigger decides through the engine's own admission query, consuming only for want of a native alternate",
            trigger.contains("fidelityPolicyRefusalFor(FidelityPolicy.MODULATED_DSD, profile)") &&
                trigger.contains("FidelityPolicyRefusal.NO_WITNESSED_NATIVE_DSD_ALT -> WitnessDecision.Consume(consumedCauseOf(profile))"),
        )
        assertTrue(
            "and holds, never consumes, for want of read rates (F-SL-5)",
            trigger.contains("FidelityPolicyRefusal.DAC_RATES_UNREAD -> WitnessDecision.Hold("),
        )
        assertFalse("the trigger must not re-spell the admission predicate", trigger.contains("nativeDsdRates"))
        assertTrue(
            "consumption applies Bit Perfect, persisted, with the durable notice",
            trigger.contains("applyLocked(FidelityPolicy.BIT_PERFECT, true, decision.cause)"),
        )
        assertTrue(trigger.contains("applyLocked(stored, false, null)"))
        assertTrue(trigger.contains("applyLocked(FidelityPolicy.BIT_PERFECT, false, null)"))
    }

    /** The body of `fun [name](` up to the next member `fun` at the same (four-space) indent. */
    private fun body(source: String, name: String): String {
        val start = source.indexOf("fun $name(")
        assertTrue("$name not found", start >= 0)
        val next = Regex("""\n    (?:private |internal |override )?fun """).find(source, start + 10)
        val end = next?.range?.first ?: source.length
        return source.substring(start, end)
    }

    /**
     * TA1 (what tested): The modulating reader, its payload factory, the spec, the timeline, the
     *   seam interface and the stage derivation (whole files) and the three modulated build bodies
     *   (`buildModulated`, `createModulatedDsdSession`, `buildModulatedPrewarmResult`) contain no
     *   reference, in code, to `HeadroomApplier`, `STABLE_HEADROOM`, `applyInPlace`, `FloatPayloadAssembler`
     *   or `headroomWanted`; each sliced body is long enough to prove the slice found the function.
     * TA2 (user-observable): The only level change between the file and the DAC on a modulated stream is
     *   the modulator's own intrinsic -6.02 dB, which the Signal Path states; no second, hidden attenuation.
     * TA3 (semantics): `charter.I` (no transformation crossing a seam uninspected); the reader's rule
     *   ("applies NO gain of any kind").
     */
    @Test
    fun `the modulating path applies no gain stage of its own`() {
        val banned = Regex("""HeadroomApplier|STABLE_HEADROOM|applyInPlace|FloatPayloadAssembler|headroomWanted""")
        for (file in listOf(
            "audio/dsd/ModulatingDsdByteReader.kt", "engine/session/ModulatedPayloadFactory.kt",
            "audio/dsd/ModulatedStreamSpec.kt", "audio/dsd/ModulatedTimeline.kt", "audio/dsd/DsdModulatorApi.kt",
            "ui/diagnostics/ModulationStageDerivation.kt",
        )) {
            val code = ShapedBitSources.code(ShapedBitSources.source(file))
            assertFalse("$file names a gain stage", banned.containsMatchIn(code))
        }
        val bodies = listOf(
            body(ShapedBitSources.code(ShapedBitSources.source("engine/session/SessionCreationDispatcher.kt")), "buildModulated"),
            body(ShapedBitSources.code(ShapedBitSources.source("engine/session/SessionFactory.kt")), "createModulatedDsdSession"),
            body(ShapedBitSources.code(ShapedBitSources.source("engine/queue/QueueEventBridge.kt")), "buildModulatedPrewarmResult"),
        )
        for (b in bodies) {
            assertTrue("slice too short to be the function (${b.length})", b.length > 400)
            assertFalse("a modulated build names a gain stage:\n${b.take(200)}", banned.containsMatchIn(b))
        }
    }

    /**
     * TA1 (what tested): In the Signal Path card source, the first `PipelineStage("CONVOLUTION")` precedes
     *   the single `PipelineStage("MODULATION")`, which precedes the first `PipelineStage("PACK")`; the
     *   MODULATION block (to the next stage) names no HEADROOM stage; the INTEGRITY stage is guarded by
     *   `integrity != null && modulatedRender == null`.
     * TA2 (user-observable): The card lists a modulated stream's stages in the order they run (float
     *   transforms, then modulation, then the wire) and never shows an integrity verdict for a stream
     *   no file contains.
     * TA3 (semantics): The card's truthful-order rule, ruling F-C, and `PacedStreamingSession.integrityEligibleFor`
     *   (the same fact on the card side).
     */
    @Test
    fun `the card draws the modulation stage between the float transforms and the wire`() {
        val code = ShapedBitSources.code(ShapedBitSources.source("ui/components/RenderPipelineCard.kt"))
        val convolution = code.indexOf("""PipelineStage("CONVOLUTION")""")
        val modulation = code.indexOf("""PipelineStage("MODULATION")""")
        val pack = code.indexOf("""PipelineStage("PACK")""")
        assertTrue(convolution in 0 until modulation)
        assertTrue(modulation in 0 until pack)
        assertEquals(1, Regex("""PipelineStage\("MODULATION"\)""").findAll(code).count())
        val block = code.substring(modulation, pack)
        assertFalse(block.contains("""PipelineStage("HEADROOM")"""))
        assertTrue(code.contains("if (integrity != null && modulatedRender == null)"))
    }
}
