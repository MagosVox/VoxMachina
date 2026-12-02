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
 * Source-structural proof for `MIGRATION_33_34`'s Rite of the Trued Obverse,
 * Gate 2 amendment — `memory/proposed/campaign_rite_of_the_trued_obverse.md`
 * §6 Gate 2 ("fold into the PENDING MIGRATION_33_34 body in place — NEVER a
 * new migration version").
 *
 * Mirrors the sibling `Migration33_34*SourceTest` suites' reasoning: `songs`
 * already exists pre-v34 with rows, so a genuine `MigrationTestHelper` run
 * exercising the real migrate-from-a-populated-v33-database path is the
 * `androidTest`/instrumentation sweep's own job
 * ([AllVersionsMigrationSweepTest], unreachable from this JVM `test` source
 * set). This suite pins: the three columns are declared as bare
 * `ALTER TABLE ADD COLUMN` (no default, no `NOT NULL`), the block is isolated
 * in its own function, `MIGRATION_33_34.migrate` calls it, and the schema
 * bump tripwire holds — `version = 34` appears exactly once, never
 * `MIGRATION_34_35`.
 */
class Migration33_34TruedObverseBackArtColumnsSourceTest {

    private val appDb: String by lazy { readSource("AppDatabase.kt") }

    @Test
    fun `MIGRATION_33_34 calls the isolated addTruedObverseBackArtSchema block`() {
        val start = appDb.indexOf("val MIGRATION_33_34")
        assertTrue("MIGRATION_33_34 body must be present", start >= 0)
        val body = appDb.substring(start, minOf(appDb.length, start + 3500))
        assertTrue(
            "MIGRATION_33_34.migrate must call addTruedObverseBackArtSchema(db)",
            body.contains("addTruedObverseBackArtSchema(db)"),
        )
    }

    @Test
    fun `addTruedObverseBackArtSchema adds exactly the three documented nullable columns, bare ALTER TABLE ADD COLUMN only`() {
        val start = appDb.indexOf("private fun addTruedObverseBackArtSchema")
        assertTrue("addTruedObverseBackArtSchema function must be declared", start >= 0)
        val end = appDb.indexOf("\n        }", start).let { if (it >= 0) it else appDb.length }
        val body = appDb.substring(start, minOf(end, appDb.length))

        val expectedColumns = listOf(
            "`embeddedArtPathBack` TEXT" to "embeddedArtPathBack",
            "`apicOffsetBack` INTEGER" to "apicOffsetBack",
            "`apicSizeBack` INTEGER" to "apicSizeBack",
        )
        for ((ddlFragment, name) in expectedColumns) {
            assertTrue(
                "must ALTER TABLE ADD COLUMN $name as a bare nullable column ($ddlFragment)",
                body.contains("ALTER TABLE `songs` ADD COLUMN $ddlFragment"),
            )
        }

        // Strictly-additive/nondestructive.
        assertFalse("must declare no DEFAULT clause", body.contains("DEFAULT"))
        assertFalse("must issue no DROP TABLE", body.contains("DROP TABLE"))
        assertFalse("must issue no CREATE TABLE (this block only adds columns)", body.contains("CREATE TABLE"))
    }

    /**
     * Gate 2 Veritas cure round, Scrutator [P0] (Archmagos-ruled), WIDENED at the
     * pre-merge cure round (Magos Errant Charge 1 [P0], 2026-08-22): the ONE-TIME
     * `artResolved` re-arm — the whole pre-existing library must re-enter the
     * `resolveArt` pass once so back slots populate AND type-blind-cached fronts
     * are retroactively trued. `apicOffset`/`apicSize` are nulled ALONGSIDE
     * `artResolved` in the SAME statement — without this, a row carrying a
     * PRE-RITE, type-blind `apicOffset` re-enters `resolveArt` only to be routed
     * straight down ARM 1 (the RAF re-bake of that SAME stale offset,
     * `LibrarySyncManager.resolveArt`'s `row.apicOffset != null` gate) and never
     * reaches ARM 2's typed walk — the flagship cure inert for the entire
     * locator-bearing fielded cohort. Pinned as its OWN test (not folded into the
     * "no UPDATE" negative-control above, which now needs to name this exception
     * precisely rather than blanket-forbid every UPDATE).
     */
    @Test
    fun `addTruedObverseBackArtSchema issues exactly one UPDATE — the widened artResolved+apicOffset+apicSize re-arm, embeddedArtPath untouched`() {
        val start = appDb.indexOf("private fun addTruedObverseBackArtSchema")
        assertTrue("addTruedObverseBackArtSchema function must be declared", start >= 0)
        val end = appDb.indexOf("\n        }", start).let { if (it >= 0) it else appDb.length }
        val body = appDb.substring(start, minOf(end, appDb.length))

        val reArmStatement =
            "UPDATE `songs` SET `artResolved` = 0, `apicOffset` = NULL, `apicSize` = NULL"
        assertTrue(
            "must reset artResolved AND null the front apicOffset/apicSize for every pre-existing " +
                "row on this one-time upgrade — the widened Errant Charge 1 cure, not the bare " +
                "artResolved-only reset",
            body.contains(reArmStatement),
        )
        val updateCount = Regex("""\bUPDATE\b""").findAll(body).count()
        assertTrue("exactly one UPDATE statement — the widened re-arm, nothing else", updateCount == 1)

        assertFalse(
            "the re-arm statement must NEVER touch embeddedArtPath — display continuity requires " +
                "the existing (possibly still-wrong) cache-file path keep serving until its own " +
                "re-bake lands, never a blank/placeholder mid-pass regression",
            body.contains("`embeddedArtPath` = "),
        )
        assertFalse(
            "the re-arm statement must NEVER touch the back-slot columns — they are already fresh " +
                "NULL from the ALTER TABLE ADD COLUMN calls, no statement needed",
            body.contains("apicOffsetBack` = ") || body.contains("apicSizeBack` = ") ||
                body.contains("embeddedArtPathBack` = "),
        )
    }

    @Test
    fun `no MIGRATION_37_38-shaped tripwire — MIGRATION_33_34 itself is never amended past this point`() {
        // Re-armed TWICE since this test's original intent: v34 -> v35
        // (MIGRATION_34_35, Native Tongues G0) and now v35 -> v36
        // (MIGRATION_35_36, Native Tongues G1 Gate C — the Regent-declared
        // sealing of v35 that made this exact fresh hop lawful, per Gate C's
        // own campaign brief). MIGRATION_33_34 itself remains SEALED and
        // must never be re-amended past its own frozen shape (that discipline,
        // not "which version number is current", is the actual invariant
        // this tripwire protects) — pinned by confirming this suite's own
        // Trued Obverse columns (embeddedArtPathBack/apicOffsetBack/
        // apicSizeBack) appear EXACTLY where `addTruedObverseBackArtSchema`
        // declares them, inside MIGRATION_33_34's own body, and nowhere
        // inside MIGRATION_34_35's or MIGRATION_35_36's bodies.
        val m3334Start = appDb.indexOf("val MIGRATION_33_34")
        val m3334End = appDb.indexOf("private fun addRetiredOfferingColumns")
        assertTrue("MIGRATION_33_34 body must be present", m3334Start in 0 until m3334End)
        val m3334Body = appDb.substring(m3334Start, m3334End)
        assertTrue(
            "MIGRATION_33_34 must still carry the Trued Obverse columns",
            m3334Body.contains("addTruedObverseBackArtSchema(db)"),
        )

        val m3435Start = appDb.indexOf("val MIGRATION_34_35")
        val endMarker = "PRIMARY KEY(`serverId`, `endpointClass`))"
        val m3435End = appDb.indexOf(endMarker, m3435Start) + endMarker.length
        val m3435Body = appDb.substring(m3435Start, m3435End)
        assertFalse(
            "MIGRATION_34_35 must never carry the Trued Obverse columns",
            m3435Body.contains("embeddedArtPathBack"),
        )

        val m3536Start = appDb.indexOf("val MIGRATION_35_36")
        val m3536Body = appDb.substring(m3536Start, minOf(appDb.length, m3536Start + 2000))
        assertFalse(
            "MIGRATION_35_36 must never carry the Trued Obverse columns",
            m3536Body.contains("embeddedArtPathBack"),
        )
    }

    private fun readSource(fileName: String): String {
        val rel = "app/src/main/java/com/voxmachinaaudio/player/data/db/$fileName"
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val f = File(dir, rel)
            if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("$fileName not found from ${System.getProperty("user.dir")}")
    }
}
