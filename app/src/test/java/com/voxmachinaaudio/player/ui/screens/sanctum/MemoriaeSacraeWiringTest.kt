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

package com.voxmachinaaudio.player.ui.screens.sanctum

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural witness for the Memoriae Sacrae chamber (Rite of the Reaching Hand
 * — Gate 4). The chamber's body is doctrinally load-bearing verbatim copy and the
 * data path is a multi-layer seam that is not exercisable from a non-Android harness
 * (Room DAO + Compose surface). Per Law XIV this test proves the path structurally:
 * entrypoint (unlock) → changed branch (Option-C dissolve) → boundary effect (the
 * verbatim surface renders from a read-only reducer), mirroring the
 * [com.voxmachinaaudio.player.data.sanctum.ReliquariumSentinelWiringTest] idiom.
 *
 * ## Coverage families
 *
 * **Family A — Verbatim copy fidelity (Appendix C):** every chamber string ships
 * exactly as ruled. A paraphrase here is a doctrinal violation, not a style nit.
 *
 * **Family B — Reducer truth-guards:** the catalog both-or-neither guard
 * (`catalogRow.intValue != null`) is present (Logis G4 [P1]); the first-Augury row is
 * omitted (Open Hand, no `getFirstSurfacedPerSlug`); the empty-gate returns Empty.
 *
 * **Family C — Seam wiring:** SanctumScreen collects `memoriaeSacraeState` and passes
 * `memoriaeSacrae`; ChapterThresholdPage hoists the dissolve `Animatable` OUTSIDE the
 * conditional (Compose-rules + Scrutator G4), guards the alpha-0 sigil
 * (`if (sigilFadeAlpha > 0f)`, Geometricus G4 [P2]), and preserves the DEBUG re-arm.
 *
 * **Family D — DAO firsts:** the catalog query reads the EARLIEST row (not latest) and
 * the BP query gates on the BP_PURE_BIT literal.
 *
 * Each test carries a TA1/TA2/TA3 attestation block per the Test Attestation Charter.
 *
 * Rite of the Reaching Hand — Gate 4.
 */
class MemoriaeSacraeWiringTest {

    // ─────────────────────────────────────────────────────────────────────────────
    // Family A — Verbatim copy fidelity (Appendix C)
    // ─────────────────────────────────────────────────────────────────────────────

    /**
     * TA1 (what): every Appendix C string is present verbatim in the surface source.
     * TA2 (why it can fail): a Fabricator paraphrase / re-punctuation drifts the doctrinal
     *   copy; this catches the drift at the string-literal level.
     * TA3 (why it proves the claim): the strings are compile-time literals in the only
     *   composable that renders the chamber; their presence is the rendered copy.
     */
    @Test
    fun `MemoriaeSacraeSurface ships every Appendix C string verbatim`() {
        val src = readSource("MemoriaeSacraeSurface.kt")
        val verbatim = listOf(
            "MEMORIAE SACRAE",
            "What follows is a record of beginnings.",
            "Each work, each hand, each crossing — once, and only once.",
            "The Sanctum has not forgotten them.",
            "Nor will it.",
            "The Sanctum has witnessed since ",
            "Of what reached the wire.",
            // Base fragment — present in both the no-artist and with-artist branches
            // (the helper functions begin with this literal prefix in both forms).
            "The first work to find passage entire was '",
            "It crossed on ",
            // Base fragment — present in both the no-artist and with-artist branches.
            "The first work to pass unbroken — bit for bit, source to wire — was '",
            "The first \$displayName crossed on ",
            "Of what carried it.",
            "The wire first sang on ",
            "' was bound.",
            "DSD first found passage on ",
            "Of the Sanctum's own beginnings.",
            "The Sanctum was first opened on ",
            "The catalog was first counted on ",
            " works.",
            "These are the first of all.",
            "The rest is repetition, deepening.",
        )
        for (line in verbatim) {
            assertTrue(
                "MemoriaeSacraeSurface.kt must contain the verbatim Appendix C fragment: <$line>",
                src.contains(line),
            )
        }
    }

    /**
     * TA1 (what): the with-artist sentence branches exist in the surface source for both
     *   the cornerstone and first-BP rows (Regent ruling 2026-06-27).
     * TA2 (why it can fail): a Fabricator who omits the artist clause ships a surface that
     *   silently drops artist attribution even when the relic carries one.
     * TA3 (why it proves the claim): the helper functions `cornerstoneSentence` and
     *   `firstBitPerfectSentence` are the only points that produce the with-artist copy;
     *   the ` by ` literal is the diagnostic marker that the branch exists.
     */
    @Test
    fun `MemoriaeSacraeSurface ships the with-artist clause for cornerstone and BP rows`() {
        val src = readSource("MemoriaeSacraeSurface.kt")
        assertTrue(
            "MemoriaeSacraeSurface.kt must contain a ' by ' artist clause (with-artist branch, Regent ruling 2026-06-27)",
            src.contains("' by \$artist") || src.contains("by \$artist"),
        )
        assertTrue(
            "MemoriaeSacraeSurface.kt must contain cornerstoneSentence helper",
            src.contains("cornerstoneSentence("),
        )
        assertTrue(
            "MemoriaeSacraeSurface.kt must contain firstBitPerfectSentence helper",
            src.contains("firstBitPerfectSentence("),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Family B — Reducer truth-guards
    // ─────────────────────────────────────────────────────────────────────────────

    /**
     * TA1: the cornerstone + first-BP names fall back to the durable witness when the
     *   live song is gone, and the cornerstone art is coherence-guarded to the true first.
     * TA2: without the witness fallback a deleted-song first loses its name (the whole
     *   point of the durable store); without the coherence guard a stale relic would lend
     *   a different work's art to the true first's date/name (a fidelity-truth lie).
     * TA3: the reducer is a DAO-bound suspend method (not unit-testable without Room);
     *   the `getByLastWitnessedSongId` fallback and the `relicIsTrueFirst` /
     *   `relic?.songId == trueFirstSongId` guard are the only sites that produce the
     *   durable name and gate the art — their presence is the behavior.
     */
    @Test
    fun `reducer resolves names from the durable witness and coherence-guards the art`() {
        val src = readSource("SanctumViewModel.kt")
        assertTrue(
            "the cornerstone/BP name must fall back to the durable witness (getByLastWitnessedSongId)",
            src.contains("getByLastWitnessedSongId"),
        )
        assertTrue(
            "the cornerstone art must be coherence-guarded to the true first songId",
            src.contains("relic?.songId == trueFirstSongId") || src.contains("relicIsTrueFirst"),
        )
    }

    /**
     * TA1: the writer's cornerstone reconciler derives the TRUE first FROM the event log
     *   (`firstWholeTrackRow()`), backfills the durable witness name, and reconciles the
     *   relic art via the REPLACE upsert.
     * TA2: if the reconciler read the just-closed track instead of `firstWholeTrackRow()`,
     *   or used `insert` (IGNORE) instead of `upsert`, a pre-infrastructure true first
     *   would never be enshrined (Scrutator G4 [P1]).
     * TA3: the three calls are the load-bearing reconcile seam; the snapshotter unit test
     *   passes `trueFirstSongId` directly, so only this source check covers the real query.
     */
    @Test
    fun `writer cornerstone reconciler reads the true first, backfills witness, upserts relic`() {
        val src = readSource("SanctumWriter.kt")
        val start = src.indexOf("fun snapshotRelicArt(")
        assertTrue("snapshotRelicArt must exist", start >= 0)
        val body = src.substring(start, minOf(src.length, start + 1600))
        assertTrue("reconciler must derive the true first via firstWholeTrackRow()", body.contains("firstWholeTrackRow()"))
        assertTrue("reconciler must backfill the durable name via snapshotSongWitness(trueFirstSongId)", body.contains("snapshotSongWitness(trueFirstSongId)"))
        assertTrue("reconciler must reconcile the relic art via upsert (REPLACE)", body.contains("relicArtDao.upsert("))
    }

    /**
     * TA1: the catalog row is both-or-neither (date present iff count present).
     * TA2: a `library_scan_total` row with NULL intValue would otherwise yield a
     *   date-without-count half-witness (Logis G4 [P1]).
     * TA3: the guard `catalogRow != null && catalogRow.intValue != null` is the only
     *   gate producing firstCatalogDate/firstCatalogCount.
     */
    @Test
    fun `reducer guards catalog count against null intValue`() {
        val src = readSource("SanctumViewModel.kt")
        assertTrue(
            "computeMemoriaeSacraeState must guard the catalog row on a non-null intValue",
            src.contains("catalogRow != null && catalogRow.intValue != null"),
        )
    }

    /**
     * TA1: the first-Augury row is omitted (Open Hand).
     * TA2: `getFirstSurfacedPerSlug` does not exist; emitting an Augury row would
     *   require a forward-write the gate explicitly declined.
     * TA3: no Augury query is referenced in the reducer.
     */
    @Test
    fun `reducer omits the first-Augury row per Open Hand`() {
        val src = readSource("SanctumViewModel.kt")
        assertFalse(
            "computeMemoriaeSacraeState must NOT reference a first-surfaced/Augury reader",
            src.contains("getFirstSurfacedPerSlug"),
        )
    }

    /**
     * TA1: an empty event log yields Empty (no chamber body).
     * TA2: rendering Ready over an empty log would witness nothing as something.
     * TA3: the reducer returns Empty when earliestEventTs() is null.
     */
    @Test
    fun `reducer empty-gates on a null earliest event`() {
        val src = readSource("SanctumViewModel.kt")
        assertTrue(
            "computeMemoriaeSacraeState must return Empty when earliestEventTs() is null",
            src.contains("earliestEventTs()") &&
                src.contains("return@withContext MemoriaeSacraeState.Empty"),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Family C — Seam wiring
    // ─────────────────────────────────────────────────────────────────────────────

    /**
     * TA1: SanctumScreen collects memoriaeSacraeState and passes it to the page.
     * TA2: a defaulted/omitted arg would strand the chamber on Loading forever.
     * TA3: the collect + the named arg both appear at the page-7 call site.
     */
    @Test
    fun `SanctumScreen collects and passes memoriaeSacrae`() {
        val src = readSource("SanctumScreen.kt")
        assertTrue(
            "SanctumScreen must collect viewModel.memoriaeSacraeState",
            src.contains("memoriaeSacraeState.collectAsStateWithLifecycle()"),
        )
        assertTrue(
            "SanctumScreen must pass memoriaeSacrae to ChapterThresholdPage",
            src.contains("memoriaeSacrae = memoriaeSacrae"),
        )
    }

    /**
     * TA1: the dissolve Animatable is hoisted OUTSIDE the `if (reliquariumUnlocked)`.
     * TA2: `remember` inside a conditional is a Compose-rules violation (slot
     *   instability across the re-arm toggle) — Scrutator G4.
     * TA3: the hoisted `val dissolveProgress = remember { Animatable(0f) }` appears
     *   before the unlock branch, and the branch drives it via a keyed LaunchedEffect.
     */
    @Test
    fun `dissolve Animatable is hoisted out of the unlock conditional`() {
        val src = readSource("ChapterThresholdPage.kt")
        val hoistIdx = src.indexOf("val dissolveProgress = remember { Animatable(0f) }")
        val branchIdx = src.indexOf("if (reliquariumUnlocked) {")
        assertTrue("dissolveProgress must be hoisted (remembered)", hoistIdx >= 0)
        assertTrue("the unlock branch must exist", branchIdx >= 0)
        assertTrue(
            "dissolveProgress must be remembered BEFORE the if (reliquariumUnlocked) branch",
            hoistIdx < branchIdx,
        )
        assertTrue(
            "the dissolve must be driven by a LaunchedEffect keyed on reliquariumUnlocked (re-arm replay)",
            src.contains("LaunchedEffect(reliquariumUnlocked)"),
        )
    }

    /**
     * TA1: the dissolved sigil (alpha 0) is dropped so it cannot intercept scroll.
     * TA2: a forever-composed alpha-0 node above the scrollable surface could eat
     *   touch (Geometricus G4 [P2]).
     * TA3: the sigil Image is emitted only when `sigilFadeAlpha > 0f`.
     */
    @Test
    fun `dissolved sigil is dropped at alpha zero`() {
        val src = readSource("ChapterThresholdPage.kt")
        assertTrue(
            "the sigil Image must be guarded by if (sigilFadeAlpha > 0f)",
            src.contains("if (sigilFadeAlpha > 0f)"),
        )
    }

    /**
     * TA1: the DEBUG re-arm long-press survives into the unlocked chamber.
     * TA2: without it, the Regent cannot re-test the puzzle after unlocking.
     * TA3: the unlocked branch still wires onDebugRearm under a BuildConfig.DEBUG guard.
     */
    @Test
    fun `DEBUG re-arm survives the G4 unlocked state`() {
        val src = readSource("ChapterThresholdPage.kt")
        assertTrue(
            "the unlocked branch must keep a BuildConfig.DEBUG-guarded onDebugRearm long-press",
            src.contains("BuildConfig.DEBUG") && src.contains("onDebugRearm()"),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Family D — DAO firsts
    // ─────────────────────────────────────────────────────────────────────────────

    /**
     * TA1: the catalog query reads the EARLIEST scan row, not the latest.
     * TA2: reusing latestLibraryScanIntValueForAxis would witness the wrong "first".
     * TA3: firstCatalogScanRow orders by startTs ASC LIMIT 1.
     */
    @Test
    fun `firstCatalogScanRow reads the earliest row`() {
        val src = readSource("SanctumEventDao.kt")
        // Assert against the @Query immediately preceding the declaration.
        val decl = src.indexOf("fun firstCatalogScanRow()")
        assertTrue("firstCatalogScanRow must be declared", decl >= 0)
        val window = src.substring(maxOf(0, decl - 500), decl)
        assertTrue(
            "firstCatalogScanRow must select the earliest NON-EMPTY library_scan_total row " +
                "(intValue > 0, so the first count is never a by-construction 0 works)",
            window.contains("axis = 'library_scan_total'") &&
                window.contains("intValue > 0") &&
                window.contains("ORDER BY startTs ASC LIMIT 1"),
        )
    }

    /**
     * TA1: the BP-pure query gates on the BP_PURE_BIT (=1) low bit.
     * TA2: a wrong mask would witness a non-BP track as the first BP crossing.
     * TA3: the query's WHERE includes `(intValue & 1) = 1`.
     */
    @Test
    fun `firstBitPerfectWholeTrackRow gates on the BP_PURE_BIT`() {
        val src = readSource("SanctumEventDao.kt")
        val decl = src.indexOf("fun firstBitPerfectWholeTrackRow()")
        assertTrue("firstBitPerfectWholeTrackRow must be declared", decl >= 0)
        val window = src.substring(maxOf(0, decl - 400), decl)
        assertTrue(
            "firstBitPerfectWholeTrackRow must gate on (intValue & 1) = 1",
            window.contains("(intValue & 1) = 1"),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────────

    private fun readSource(fileName: String): String {
        val candidates = listOf(
            "app/src/main/java/com/voxmachinaaudio/player/ui/screens/sanctum/$fileName",
            "app/src/main/java/com/voxmachinaaudio/player/ui/screens/$fileName",
            "app/src/main/java/com/voxmachinaaudio/player/ui/viewmodel/$fileName",
            "app/src/main/java/com/voxmachinaaudio/player/data/db/sanctum/$fileName",
            "app/src/main/java/com/voxmachinaaudio/player/data/sanctum/$fileName",
        )
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (rel in candidates) {
                val f = File(dir, rel)
                if (f.exists()) return f.readText()
            }
            dir = dir.parentFile
        }
        throw IllegalStateException(
            "$fileName not found under any expected source path from ${System.getProperty("user.dir")}",
        )
    }
}
