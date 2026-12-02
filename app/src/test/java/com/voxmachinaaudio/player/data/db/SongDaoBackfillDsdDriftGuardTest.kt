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

package com.voxmachinaaudio.player.data.db

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-grep guard, REWORKED at Gate 4 (Warmaster fixup order) — Rite of the
 * Unbidden Level. `memory/proposed/campaign_rite_of_the_unbidden_level.md`
 * §6.2, §10, §13 G3/G4.
 *
 * **The predicate this test originally guarded no longer exists.** At Gate 3
 * this file asserted that [SongDao.backfillCandidates]'s SQL predicate
 * inlined every [SongEntity.DSD_MIME_TYPES] literal (a DSD-EXCLUSION guard).
 * At Gate 4 (Warmaster ruling: "a permanently DSD-blind BACKFILL is a de
 * facto deferral the Warmaster cannot grant") that exclusion predicate was
 * REMOVED from the query entirely — `backfillCandidates()` no longer filters
 * on `mimeType` at all; both DSD cohorts are now BACKFILL candidates, ordered
 * into [com.voxmachinaaudio.player.data.loudness.scan.BackfillOrderingCascade.Tier.DSD_LAST]
 * instead of being excluded from the work list. Leaving the OLD assertion in
 * place would have pinned an invariant that is now FALSE by design (the
 * Warmaster's own fixup-order instruction: "do not leave a test asserting a
 * predicate that no longer exists").
 *
 * **This file now guards the NEW invariant the DSD-inclusion widening
 * depends on**: that `backfillCandidates()`'s SQL predicate does NOT
 * reintroduce a `mimeType`-based exclusion (a regression that would silently
 * un-ship the Gate 4 widening) and that [BackfillOrderingCascade.Tier.DSD_LAST]
 * membership is driven by [BackfillCandidateRow.isDsd] — the union of BOTH
 * DSD cohorts (mime-keyed and WavPack-DSD compressionType-keyed) — not by a
 * narrower predicate that would silently exclude one cohort from the
 * DSD-last tier while still measuring it too early (or vice-versa). The
 * ordering-tier's OWN cohort coverage (both mime-keyed and WVDSD rows sort
 * last) is exercised end-to-end in
 * [com.voxmachinaaudio.player.data.loudness.scan.BackfillOrderingCascadeTest]'s
 * `Tier 4 — DSD_LAST` section; this file stays a lightweight source-grep
 * sibling, mirroring its own pre-Gate-4 shape (read the real `.kt` source at
 * test time; assert on structure, not a second hardcoded literal list that
 * could drift independently of the code it is meant to guard).
 */
class SongDaoBackfillDsdDriftGuardTest {

    @Test
    fun `backfillCandidates SQL no longer excludes on mimeType — the Gate 4 widening is not silently reverted`() {
        val source = loadSongDaoSource()
        val predicateBlock = extractBackfillCandidatesQueryBlock(source)

        assertFalse(
            "backfillCandidates()'s SQL must NOT filter on mimeType — DSD rows " +
                "are BACKFILL candidates as of Gate 4 (Warmaster ruling). A " +
                "'mimeType NOT IN (...)' (or any 'mimeType' predicate) reappearing " +
                "here would silently revert the DSD-inclusion widening.",
            Regex("mimeType\\s+(NOT\\s+)?IN\\s*\\(", RegexOption.IGNORE_CASE).containsMatchIn(predicateBlock),
        )
    }

    @Test
    fun `backfillCandidates SQL still projects mimeType and compressionType — both DSD-cohort discriminator keys`() {
        // The exclusion is gone, but the DISCRIMINATOR columns must remain
        // projected — BackfillCandidateRow.isDsd (Kotlin-side) needs both to
        // determine tier membership. A future Fabricator narrowing the SELECT
        // list to "save a column" would silently break the DSD-last tier.
        val source = loadSongDaoSource()
        val predicateBlock = extractBackfillCandidatesQueryBlock(source)

        assertTrue(
            "backfillCandidates() SELECT must still project songs.mimeType " +
                "(BackfillCandidateRow.isDsd's mime-keyed cohort signal)",
            predicateBlock.contains("songs.mimeType AS mimeType"),
        )
        assertTrue(
            "backfillCandidates() SELECT must still project songs.compressionType " +
                "(BackfillCandidateRow.isWavPackDsd / isDsd's compressionType-keyed cohort signal)",
            predicateBlock.contains("songs.compressionType AS compressionType"),
        )
    }

    @Test
    fun `backfillCandidates SQL still excludes measured and parked rows — the surviving predicates`() {
        // The two predicates the Gate 4 fixup did NOT touch remain in place —
        // negative control against an over-eager future edit stripping more
        // than just the DSD exclusion.
        val source = loadSongDaoSource()
        val predicateBlock = extractBackfillCandidatesQueryBlock(source)

        assertTrue(
            "the measured-row exclusion (lm.songId IS NULL) must survive",
            predicateBlock.contains("lm.songId IS NULL"),
        )
        assertTrue(
            "the parked-row exclusion must survive",
            predicateBlock.contains("lsf.parked IS NULL OR lsf.parked = 0"),
        )
    }

    /** Narrows [source] to just the `backfillCandidates` `@Query` block so
     *  this test cannot accidentally pass by matching text that lives
     *  elsewhere in the file (e.g. `countDsd`'s own, separately-guarded,
     *  `LOWER(mimeType) IN (...)` predicate). */
    private fun extractBackfillCandidatesQueryBlock(source: String): String {
        val marker = "suspend fun backfillCandidates()"
        val queryStart = source.lastIndexOf("@Query", source.indexOf(marker))
        val queryEnd = source.indexOf(marker)
        require(queryStart in 0 until queryEnd) {
            "Could not locate the @Query(...) block immediately preceding " +
                "'$marker' in SongDao.kt — has the method been renamed or restructured?"
        }
        return source.substring(queryStart, queryEnd)
    }

    private fun loadSongDaoSource(): String {
        val rel = "app/src/main/java/com/voxmachinaaudio/player/data/db/SongDao.kt"
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var dir: File? = cwd
        while (dir != null) {
            val candidates = listOf(File(dir, rel), File(dir, rel.removePrefix("app/")))
            for (f in candidates) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        error("SongDao.kt not found from CWD=$cwd")
    }
}
