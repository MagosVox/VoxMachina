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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.audio.source.network.DownloadFailureReason
import com.voxmachinaaudio.player.engine.EngineError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the [mergeCoordinatorErrors] contract — the Risen Wire Gate 3 Veritas cure
 * (Logis P1) for the coordinator-errors collector race: the former wholesale
 * `_errors.value = errors` overwrite silently dropped download-bridge-origin (E16)
 * and heretical-bridge-origin (H-prefix) entries appended by the sibling collectors.
 *
 * Contract under test:
 * 1. Bridge-origin entries SURVIVE a coordinator emission (the race this cure kills).
 * 2. Coordinator-origin entries are REPLACED, not duplicated.
 * 3. Ordering is stable: coordinator errors first in emitted order, preserved
 *    bridge-origin entries appended after in their existing relative order.
 */
class PlaybackViewModelMergeCoordinatorErrorsTest {

    // ---------------------------------------------------------------------------
    // Fixtures
    // ---------------------------------------------------------------------------

    private fun coordinatorError(id: Long, code: String = "E01") = EngineError(
        id = id,
        code = code,
        summary = "Coordinator error [$code]",
    )

    private fun downloadError(id: Long) = EngineError(
        id = id,
        code = "E16",
        summary = "Unverifiable fidelity [E16]",
        downloadFailureReason = DownloadFailureReason.MimeUnverifiable(
            advertised = "audio/flac",
            serverFriendlyName = "Music Vault",
            trackDisplayName = "Dawn.flac",
        ),
    )

    private fun hereticalError(id: Long, code: String = "H01") = EngineError(
        id = id,
        code = code,
        summary = "Heretical session error [$code]",
    )

    // ---------------------------------------------------------------------------
    // 1. The pinned race: appended bridge-origin entries survive a coordinator emission
    // ---------------------------------------------------------------------------

    @Test
    fun `download-origin error survives a coordinator errors emission`() {
        // The download bridge appended an E16 entry...
        val current = listOf(downloadError(id = 1_000_000_000L))
        // ...then the coordinator surface emits.
        val merged = mergeCoordinatorErrors(current, listOf(coordinatorError(id = 42L)))

        assertTrue(
            "Download-origin entry (downloadFailureReason != null) must survive the merge",
            merged.any { it.id == 1_000_000_000L && it.downloadFailureReason != null },
        )
        assertTrue(
            "Coordinator emission must also be present",
            merged.any { it.id == 42L },
        )
        assertEquals(2, merged.size)
    }

    @Test
    fun `heretical-origin error survives a coordinator errors emission`() {
        val current = listOf(hereticalError(id = 7L))
        val merged = mergeCoordinatorErrors(current, listOf(coordinatorError(id = 42L)))

        assertTrue(
            "Heretical-origin entry (H-prefix code) must survive the merge",
            merged.any { it.id == 7L && it.code == "H01" },
        )
        assertEquals(2, merged.size)
    }

    @Test
    fun `bridge-origin entries survive an EMPTY coordinator emission`() {
        // An empty coordinator surface (all engine errors dismissed/cleared) must not
        // clobber bridge-origin entries — their removal paths are per-id dismissal
        // (download) and the V.6-D10c flip clear (heretical).
        val current = listOf(downloadError(id = 1_000_000_001L), hereticalError(id = 3L))
        val merged = mergeCoordinatorErrors(current, emptyList())

        assertEquals(listOf(1_000_000_001L, 3L), merged.map { it.id })
    }

    // ---------------------------------------------------------------------------
    // 2. The inverse: coordinator entries replaced, not duplicated
    // ---------------------------------------------------------------------------

    @Test
    fun `coordinator entries are replaced wholesale, not duplicated`() {
        val staleCoordinator = coordinatorError(id = 100L)
        val freshCoordinator = coordinatorError(id = 101L, code = "E03")
        val download = downloadError(id = 1_000_000_000L)

        val current = listOf(staleCoordinator, download)
        val merged = mergeCoordinatorErrors(current, listOf(freshCoordinator))

        assertTrue(
            "Stale coordinator entry absent from the new emission must be gone " +
                "(it was dismissed/cleared at the engine)",
            merged.none { it.id == 100L },
        )
        assertEquals(
            "Merged list = fresh coordinator emission + preserved bridge entries, no duplicates",
            listOf(101L, 1_000_000_000L),
            merged.map { it.id },
        )
    }

    @Test
    fun `re-emitted coordinator entry appears exactly once`() {
        val coordinator = coordinatorError(id = 100L)
        val current = listOf(coordinator, downloadError(id = 1_000_000_000L))
        val merged = mergeCoordinatorErrors(current, listOf(coordinator))

        assertEquals(1, merged.count { it.id == 100L })
    }

    // ---------------------------------------------------------------------------
    // 3. Ordering
    // ---------------------------------------------------------------------------

    @Test
    fun `ordering is coordinator-emitted order first, then preserved entries in relative order`() {
        val current = listOf(
            coordinatorError(id = 100L),
            downloadError(id = 1_000_000_000L),
            hereticalError(id = 5L),
            downloadError(id = 1_000_000_001L),
        )
        val emission = listOf(coordinatorError(id = 201L), coordinatorError(id = 200L))

        val merged = mergeCoordinatorErrors(current, emission)

        assertEquals(
            "Coordinator errors keep emitted order; preserved entries append after " +
                "in their existing relative order",
            listOf(201L, 200L, 1_000_000_000L, 5L, 1_000_000_001L),
            merged.map { it.id },
        )
    }
}
