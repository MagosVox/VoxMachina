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

import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Blank-guard (Rite of the Elected Ground, G1 P0 remediation, Logis [P2]) —
 * [ExcludedFingerprintFolderEntity]'s own `init` block rejects an empty/blank
 * `folderPath`. Without this guard, a blank row would be a prefix of EVERY
 * [SongEntity.canonicalLocation] under both
 * [com.voxmachinaaudio.player.data.enrichment.FingerprintCandidateDao.fingerprintCandidates]'s
 * SQL `SUBSTR` clause and
 * [com.voxmachinaaudio.player.data.LibrarySyncManager.isWithinGrantedScope]'s
 * own prefix primitive (both proven identical for this exact case by
 * [com.voxmachinaaudio.player.data.enrichment.FingerprintScopeDriftGuardTest]'s
 * `"/track.flac" to ""` fixture) — silently excluding the WHOLE library from
 * fingerprinting instead of one folder.
 */
class ExcludedFingerprintFolderEntityTest {

    @Test
    fun `an empty folderPath is rejected at construction`() {
        assertThrows(IllegalArgumentException::class.java) {
            ExcludedFingerprintFolderEntity(folderPath = "")
        }
    }

    @Test
    fun `a whitespace-only folderPath is rejected at construction`() {
        assertThrows(IllegalArgumentException::class.java) {
            ExcludedFingerprintFolderEntity(folderPath = "   ")
        }
    }

    @Test
    fun `a genuine non-blank folderPath constructs normally`() {
        val entity = ExcludedFingerprintFolderEntity(folderPath = "/storage/emulated/0/Music/Podcasts")
        org.junit.Assert.assertEquals("/storage/emulated/0/Music/Podcasts", entity.folderPath)
    }
}
