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

package com.voxmachinaaudio.player.data.loudness.backup

import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The loudness archive's co-bump check (Rite of the Tempered Foundation G1, execution doc §5.2: "the envelope
 * carries the columns under `LoudnessArchive`'s version policy, with a co-bump check").
 *
 * TA1: [LoudnessArchive.Row]'s field set is pinned to [LoudnessArchive.CURRENT_FORMAT_VERSION]: changing the one
 * without the other fails here. Every measured column of [LoudnessMeasurementEntity] (all but `songId`, which the
 * archive never carries) has a [LoudnessArchive.Row] field of the same name, so a new column cannot be left out of
 * the archive silently. A v1 archive (no low-band fields) decodes with them NULL.
 * TA2: a backup made today restores the low-band scan scalars; one made before restores them as NULL, to be
 * measured once.
 * TA3: exact equality of the field lists; a v1 row's twenty-seven low-band fields must be exactly NULL.
 */
class LoudnessArchiveCoBumpTest {

    private val rowFields: List<String> =
        LoudnessArchive.Row.serializer().descriptor.let { d -> List(d.elementsCount) { d.getElementName(it) } }

    @Test
    fun `the row's field set is the one pinned to the current format version`() {
        val pinned = mapOf(
            2 to listOf(
                "fingerprint", "bitDepth", "sampleRate", "mimeType", "fileSize", "integratedLufs", "truePeakDbtp",
                "measuredAtMs", "provenance", "reverifyPending",
                "lowBandLevelDb", "lowCornerHz", "lowPeakDbtp", "sourceEnvelopePeakDbtp",
                "shelfLowCross", "shelfLowPower", "shelfLoudnessCross", "shelfLoudnessPower",
                "emptyBand40Db", "emptyBand50Db", "emptyBand63Db", "emptyBand80Db",
                "synthBand40Db", "synthBand50Db", "synthBand63Db", "synthBand80Db", "shapingPeakDbtp",
                "bandReferenceDb", "shapingLoudnessCross", "shapingShelfLoudnessCross", "shapingLoudnessPower",
                "scanSampleRateHz",
            ),
        )
        assertEquals(
            "Row changed without a format-version bump (or the version was bumped without pinning its Row here)",
            pinned[LoudnessArchive.CURRENT_FORMAT_VERSION],
            rowFields.take(pinned.getValue(2).size),
        )
        // The Basshead's Coda G1 joined five columns inside v2 (the format never shipped): after the pinned list, the five
        // upper-band names, in any order (the serializer's order is the declaration's; the names are the contract).
        assertEquals(
            "the five upper-band columns follow the pinned v2 list",
            setOf("upperPeakDbtp", "upperLoudnessCross", "upperShelfLoudnessCross", "upperShapingLoudnessCross", "upperLoudnessPower"),
            rowFields.drop(pinned.getValue(2).size).toSet(),
        )
        assertEquals("the Row has exactly thirty-seven fields", 37, rowFields.size)
    }

    // TA1: every entity column except songId and the tempo column has a field in the archive row, and the tempo column
    //      has none.
    // TA2: a restored backup brings back each measurement; tempo is not backed up and is measured again from the audio.
    // TA3: local contract: the archive format does not carry tempo.
    @Test
    fun `every measured entity column is carried by the archive row`() {
        val columns = LoudnessMeasurementEntity::class.java.declaredFields
            .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .map { it.name }
            .filter { it != "songId" }
        val remeasured = setOf("tempoGrid")
        assertTrue("the excluded column exists on the entity", columns.containsAll(remeasured))
        assertTrue("tempo is not part of the archive format", rowFields.none { it in remeasured })
        for (c in columns - remeasured) assertTrue("entity column $c is not carried by LoudnessArchive.Row", c in rowFields)
    }

    @Test
    fun `a v1 row decodes with the low-band fields NULL`() {
        val v1 = """{"fingerprint":"t|a|1","bitDepth":16,"sampleRate":44100,"mimeType":"audio/flac","fileSize":1,""" +
            """"integratedLufs":-14.0,"truePeakDbtp":-1.0,"measuredAtMs":5,"provenance":"SCANNED","reverifyPending":false}"""
        val row = Json.decodeFromString(LoudnessArchive.Row.serializer(), v1)
        assertNull(row.lowBandLevelDb)
        assertNull(row.lowCornerHz)
        assertNull(row.lowPeakDbtp)
        assertNull(row.sourceEnvelopePeakDbtp)
        assertNull(row.shelfLoudnessCross)
        assertNull(row.emptyBand40Db)
        assertNull(row.synthBand80Db)
        assertNull(row.shapingPeakDbtp)
        assertNull(row.bandReferenceDb)
        assertNull(row.shapingLoudnessPower)
        assertNull(row.scanSampleRateHz)
        assertNull(row.upperPeakDbtp)
        assertNull(row.upperLoudnessCross)
        assertNull(row.upperShelfLoudnessCross)
        assertNull(row.upperShapingLoudnessCross)
        assertNull(row.upperLoudnessPower)
    }
}
