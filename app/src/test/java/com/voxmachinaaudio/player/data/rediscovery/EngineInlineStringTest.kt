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

package com.voxmachinaaudio.player.data.rediscovery

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * §4.6.5 enforcement test — no inline string literals in engine code outside the copy subpackage.
 *
 * Declared at Gate 1 so call 28 carries doctrinal force, not aspirational claim
 * (Juris v3 closure NEW-P1-A remedy, §13 call 43c).
 *
 * Pattern: matches non-trivial alphabetic string literals (≥2 alphabetic chars). Skips
 * empty, single-char, and purely numeric/symbolic literals. SQL-fragment constants,
 * slug constants (§4.7, explicitly cited as out-of-band), and template tokens are
 * handled via the typed Predicate DSL, AuguryShelfSlugs, and the exceptions set.
 *
 * Exclusions from scan:
 *  - /copy/ subpackage (editorial home — §4.6.5)
 *  - /db/ subpackage (Room @Query annotation strings are persistence seam, not editorial)
 *  - AuguryShelfSlugs.kt (slug registry constants — §4.7 explicitly exempts slugs)
 *  - Predicate.kt (the Predicate DSL's toSql implementations ARE the SQL token library;
 *    their string values are structural SQL column references, not editorial copy)
 *
 * Triple-quoted strings (""") are forbidden in the engine package per §4.6.5 +
 * §13 call 43a (Logis v3 final preflight P1-NEW-A). Separate assertion catches them.
 *
 * [EngineInlineStringExceptions]: allowlist for any remaining unavoidable string literal.
 * Additions require a KDoc justification at the exception site.
 */
class EngineInlineStringTest {

    /**
     * Named allowlist — additions are visible-on-grep (§13 call 43c).
     *
     * Each entry is a structural string, not editorial copy. The matched regex value
     * includes the surrounding double-quote characters as they appear in the source.
     *
     * RediscoveryScoringEngine.kt diagnostic strings: hiddenReason values are internal
     * operational state surfaced only to debug logs and trace records. They never appear
     * in user-facing UI. The scoring engine is the correct owner of these operational
     * strings; moving them to RediscoveryAuguryCopy would conflate editorial copy with
     * engine diagnostic state.
     *
     * RediscoveryFatigueDecay.kt KDoc strings: the regex cannot distinguish code from
     * doc-comment context. "Last 3 days" and "YYYY-MM-DD" appear inside block comments
     * and are documentation annotations, not runtime string values.
     *
     * ShelfMaterializationEntity.kt chunk-name strings: "DAWN", "MORNING", "DAY",
     * "EVENING", "LATE" appear inside the KDoc explaining the NOT NULL sentinel design
     * (G1 Veritas P0-1 remedy — see ShelfMaterializationEntity KDoc). Not runtime values;
     * not editorial content.
     */
    private val engineInlineStringExceptions: Set<String> = setOf(
        // RediscoveryScoringEngine.kt — internal diagnostic strings (operational state,
        // never user-facing; scoring engine is the correct owner)
        "\"representative tier hidden: \${repResult.hiddenReason}\"",
        "\"discovery tier hidden: \${discResult.hiddenReason}\"",
        "\"selected=\${selected.size} < minHitsFloor=\$minHitsFloor\"",
        // KDoc comment context (regex cannot distinguish doc from code)
        "\"Last 3 days\"",         // RediscoveryFatigueDecay.kt KDoc
        "\"YYYY-MM-DD\"",          // RediscoveryFatigueDecay.kt KDoc
        // ShelfMaterializationEntity.kt KDoc — chunk name examples in the G1 Veritas P0-1
        // design rationale comment. Not runtime strings; not editorial content.
        "\"DAWN\"",
        "\"MORNING\"",
        "\"DAY\"",
        "\"EVENING\"",
        "\"LATE\"",
        // Gate 3 signal + context KDoc comment strings — regex cannot distinguish
        // doc-comment context from runtime strings; these are documentation annotations only.
        "\"days since today\"",       // RediscoveryContext.kt KDoc
        "\"Best\"",                    // AdjacencyOverlapSignal.kt KDoc
        "\"unused\"",                  // DeviceAttributedLapseSignal.kt KDoc
        "\"fate\"",                    // FateCountSignal.kt KDoc
        "\"never played\"",            // LapseDuenessSignal.kt + RecencyFreshnessSignal.kt KDoc
        "\"days-since-now\"",          // PastPeakDensitySignal.kt KDoc
        // schedule/ top-level orchestrator strings — scanned after F4 narrowed exclusion from
        // schedule/ to schedule/workmanager/. These are internal operational strings (Log TAG
        // constants, log message templates, hiddenReason diagnostics). Never user-facing.
        // Analogous to workmanager/ TAG exemption and RediscoveryScoringEngine.kt hiddenReason
        // exemptions. G4 Veritas Juris P2 remedy — declared per §13 call 43c visibility rule.
        //
        // RediscoveryDailyPrecompute.kt:
        "\"RediscoveryDailyPrecompute\"",
        "\"Daily precompute start: dayKey=\$dayKey nowMs=\$nowMs\"",
        "\"Daily precompute failed: dayKey=\$dayKey\"",
        // RediscoveryChunkMaterialize.kt:
        "\"RediscoveryChunkMaterialize\"",
        "\"Chunk materialize start: chunk=\$chunkKey dayKey=\$dayKey nowMs=\$nowMs\"",
        "\"Chunk materialize failed: chunk=\$chunkKey dayKey=\$dayKey\"",
        "\"Shelf \${rule.slug} hidden: no vibe match for chunk=\$chunkKey\"",
        "\"no-vibe-match\"",
        // RediscoveryChunkMaterialize.kt completion log — trailing segment of the success
        // log line (no trailing space — regex end-alpha match fires). Operational string.
        "\"materialized=\$materializedCount hidden=\$hiddenCount duration=\${durationMs}ms\"",
    )

    @Test
    fun `no inline string literals in engine code outside the copy subpackage`() {
        val engineRoot = resolveEngineRoot()
        // G1 Veritas P2 — EngineInlineStringTest vacuous-pass guard: if the engine
        // directory cannot be resolved, the walk yields nothing and the test silently
        // passes. Fail explicitly so the gap is visible rather than invisible.
        val engineDir = File(engineRoot)
        check(engineDir.isDirectory) {
            "Engine root not resolved: $engineRoot — test cannot scan. " +
                "Ensure the test is run from the app module working directory."
        }

        val copySubpackage = normalize(engineRoot + "/copy")
        val dbSubpackage = normalize(engineRoot + "/db")

        val pattern = Regex("""(["])((?:[A-Za-z][^"\n]*[A-Za-z])|(?:[A-Za-z]{2,}))(["])""")

        val violations = File(engineRoot).walk()
            .filter { it.extension == "kt" }
            .filterNot { normalize(it.absolutePath).contains(copySubpackage) }
            .filterNot { normalize(it.absolutePath).contains(dbSubpackage) }
            // AuguryShelfSlugs.kt: slug registry constants are explicitly out-of-band (§4.7)
            .filterNot { it.name == "AuguryShelfSlugs.kt" }
            // Predicate.kt: the Predicate DSL's toSql implementations ARE the SQL token library;
            // its string values are structural SQL column references, not editorial copy (§4.6.5)
            .filterNot { it.name == "Predicate.kt" }
            // CanonicalGenreFallback.kt: the canonical-fallback map keys and values ARE the
            // genre classification library — structural classification tokens (Camelot-adjacent genre
            // spellings, family names) used for matching, not user-facing editorial content.
            // Analogous to Predicate.kt's SQL-column-reference exemption. The terminal fallback
            // display string ("Music") is separately hosted in RediscoveryAuguryCopy.Ceremonial
            // per §4.6.5; the classification tokens are classification logic, not copy.
            // Gate 2 addition — KDoc-justified per §13 call 43c visibility rule.
            .filterNot { it.name == "CanonicalGenreFallback.kt" }
            // KeyCluster.kt: Camelot position strings ("8A", "9B" etc.) are structural key-system
            // identifiers used for harmonic matching. Not user-facing; not editorial.
            .filterNot { it.name == "KeyCluster.kt" }
            // RollupProvider.kt: Sanctum axis/value vocabulary constants ("session", "whole_track",
            // "session_start") are structural spine vocabulary — the same closed vocabulary declared
            // in SanctumEventEntity KDoc. Analogous to Predicate.kt SQL column references: these are
            // structural classification tokens at the persistence-seam boundary, not editorial copy.
            // Gate 3 addition — KDoc-justified per §13 call 43c visibility rule.
            .filterNot { it.name == "RollupProvider.kt" }
            // WagerModeResolver.kt: the dimension identifier strings ("genre", "key", "tempo",
            // "composer") are structural classification tokens used in the cross-genre guard's
            // matched-dimension tracking — analogous to RollupProvider.kt's Sanctum vocabulary.
            // They are internal matching state, not user-facing editorial copy.
            // Gate 4 addition — KDoc-justified per §13 call 43c visibility rule.
            .filterNot { it.name == "WagerModeResolver.kt" }
            // schedule/workmanager/ subpackage: Log TAG constants, WorkManager work name
            // constants, and DataStore preference key constants are structural operational
            // strings — analogous to /db/ subpackage exclusion. They are scheduling-
            // infrastructure identifiers, not user-facing editorial copy.
            // Gate 4 addition — KDoc-justified per §13 call 43c visibility rule.
            // F4: narrowed from schedule/ to schedule/workmanager/ so that the top-level
            // orchestrator files (RediscoveryDailyPrecompute, RediscoveryChunkMaterialize,
            // RediscoveryMaterializationReader, MaterializationResult) are scanned for
            // future blast-radius — G4 Veritas Juris P2 remedy.
            .filterNot { normalize(it.absolutePath).contains(normalize(engineRoot + "/schedule/workmanager")) }
            // threshold/ subpackage: AuguryUnlockAnnouncer.kt Sanctum axis/value vocabulary
            // constants are structural persistence-seam vocabulary — analogous to
            // RollupProvider.kt's Sanctum "session"/"whole_track" exemption (Gate 3).
            // "augury_unlock" = sanctum_events axis name; "approximate" = sentinel value for
            // the install-time fixup row (Rite of the Quiet Forge G4, Linguistica-ratified
            // in Open Question 4); "unknown" = default parameter sentinel. None are user-facing
            // editorial copy. Quiet Forge G4 addition — KDoc-justified per §13 call 43c.
            .filterNot { normalize(it.absolutePath).contains(normalize(engineRoot + "/threshold")) }
            .flatMap { file ->
                pattern.findAll(file.readText())
                    .map { file.name to it.value }
            }
            .filter { (_, literal) -> literal !in engineInlineStringExceptions }
            .toList()

        assertTrue(
            "Engine code must not contain inline string literals. Move to RediscoveryAuguryCopy:\n" +
                violations.joinToString("\n") { (file, lit) -> "  $file: $lit" },
            violations.isEmpty(),
        )
    }

    @Test
    fun `no triple-quoted strings in engine code outside the copy subpackage`() {
        // §13 call 43a — Logis v3 final preflight P1-NEW-A.
        val engineRoot = resolveEngineRoot()
        // G1 Veritas P2 — vacuous-pass guard (mirrors the primary test above).
        val engineDir = File(engineRoot)
        check(engineDir.isDirectory) {
            "Engine root not resolved: $engineRoot — test cannot scan. " +
                "Ensure the test is run from the app module working directory."
        }

        val copySubpackage = normalize(engineRoot + "/copy")
        val dbSubpackage = normalize(engineRoot + "/db")

        val tripleQuotePattern = Regex(""""{3}""")

        val violations = File(engineRoot).walk()
            .filter { it.extension == "kt" }
            .filterNot { normalize(it.absolutePath).contains(copySubpackage) }
            .filterNot { normalize(it.absolutePath).contains(dbSubpackage) }
            .filter { file -> tripleQuotePattern.containsMatchIn(file.readText()) }
            .map { it.name }
            .toList()

        assertTrue(
            "Triple-quoted strings are forbidden in the engine package (§13 call 43a). " +
                "Use + concatenation instead. Violations: $violations",
            violations.isEmpty(),
        )
    }

    private fun normalize(path: String) = path.replace('\\', '/')

    private fun resolveEngineRoot(): String {
        val moduleRoot = File(System.getProperty("user.dir") ?: ".")
        val candidate = File(
            moduleRoot,
            "src/main/java/com/voxmachinaaudio/player/data/rediscovery"
        )
        if (candidate.exists()) return candidate.absolutePath

        var dir: File? = File(
            EngineInlineStringTest::class.java.protectionDomain?.codeSource?.location?.toURI()
                ?: return candidate.absolutePath
        )
        while (dir != null) {
            val src = File(
                dir,
                "src/main/java/com/voxmachinaaudio/player/data/rediscovery"
            )
            if (src.exists()) return src.absolutePath
            dir = dir.parentFile
        }
        return candidate.absolutePath
    }
}
