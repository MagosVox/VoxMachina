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

package com.voxmachinaaudio.player.audio.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Cold-start / adoption / drain-swap publish-seam test for the Rite of Collation
 * Gate 2 diagnostic carrier wiring.
 *
 * **TA1** — Three structural invariants of the bridge-storage → supplier-callback
 * → publisher chain:
 *  1. The supplier lambda `{ bridge.activeStartTrackLibraryResolution }` reflects
 *     the volatile field's most recent write.
 *  2. [EngineDiagnosticsPublisher.setStaticTier] called with
 *     `libraryResolution = supplier()` overwrites the published snapshot's
 *     `libraryResolution` field verbatim — including null.
 *  3. [EngineDiagnosticsPublisher.updateLibraryResolution] (the §TR6(b) drain-swap
 *     and §queue.T14 immediate-cut publish path) overwrites the field verbatim
 *     including null.
 *
 * **TA2** — The Regent-ruling sequence (locked 2026-04-30, Gate 2 Commit D):
 *  - Cold-start substituted track A → published `libraryResolution` is non-null.
 *  - Normal track B cold-starts after A → published `libraryResolution` is null
 *    (overwrite, not preserve — A's value is NOT inherited).
 *  - Substituted A → drain-swap / T14 to normal B → boundary publish leaves
 *    `libraryResolution` null at the snapshot, never A's data.
 *
 * The Listener reading their diagnostic export sees an honest record: substitution
 * appears only in the session where the ViewModel resolver actually substituted.
 *
 * **TA3** — Overwrite-includes-null invariant at every static-tier and track-
 * boundary publish seam. Static-tier per `diag.T1`. Silence-is-data per `diag.X1`.
 *
 * Rite of Collation — Gate 2 fold-pass (Logis P0 cold-start seam coverage,
 * post-build audit 2026-04-30).
 *
 * # Why a synthetic bridge holder
 *
 * The real [com.voxmachinaaudio.player.engine.queue.QueueEventBridge] cannot be
 * constructed in a JVM unit test (requires Android `Context`, `UsbDevice`,
 * `UsbDeviceConnection`, real filesystem) — see [QueueEventBridgeTest] for the
 * documented constraint. This test uses a synthetic single-field holder that
 * mirrors the bridge's `@Volatile var activeStartTrackLibraryResolution` field
 * exactly, and a supplier lambda identical in shape to the one wired in
 * `PlaybackEngine.kt:313`:
 *
 * ```
 * activeLibraryResolution = { queueEventBridge.activeStartTrackLibraryResolution }
 * ```
 *
 * The test asserts the chain semantics. Field-level visibility (`@Volatile`) is
 * a JVM-platform guarantee not exercised by this test; cross-thread visibility
 * is covered by the existing `QueueEventBridgeTest` suite plus the dispatcher
 * concurrency tests.
 */
class LibraryResolutionPublishSeamTest {

    /** Mirrors [com.voxmachinaaudio.player.engine.queue.QueueEventBridge.activeStartTrackLibraryResolution]. */
    private class BridgeHolder {
        @Volatile var activeStartTrackLibraryResolution: LibraryResolutionDiagnostics? = null
    }

    private fun supplierFor(holder: BridgeHolder): () -> LibraryResolutionDiagnostics? =
        { holder.activeStartTrackLibraryResolution }

    private fun callSetStaticTier(
        publisher: EngineDiagnosticsPublisher,
        supplier: () -> LibraryResolutionDiagnostics?,
    ) {
        // Mirrors SessionCreationDispatcher.adoptSession — null arguments for
        // the unrelated static-tier fields are sufficient for this test's axis.
        publisher.setStaticTier(
            source = null,
            render = null,
            device = null,
            resamplerConfig = null,
            transportConfig = null,
            libraryResolution = supplier(),
        )
    }

    @Test
    fun `cold-start of substituted track A publishes non-null libraryResolution`() {
        val holder = BridgeHolder()
        val publisher = EngineDiagnosticsPublisher()
        val a = LibraryResolutionDiagnostics(
            originalSongId = 11L,
            playedSongId = 22L,
            logicalSongId = 99L,
        )

        // Bridge captures the active StartTrack request's carrier.
        holder.activeStartTrackLibraryResolution = a

        // adoptSession invokes the supplier and forwards into setStaticTier.
        callSetStaticTier(publisher, supplierFor(holder))

        assertEquals(a, publisher.diagnostics.value.libraryResolution)
    }

    @Test
    fun `cold-start of normal track B after substituted A publishes null - overwrites A`() {
        val holder = BridgeHolder()
        val publisher = EngineDiagnosticsPublisher()
        val a = LibraryResolutionDiagnostics(
            originalSongId = 11L,
            playedSongId = 22L,
            logicalSongId = 99L,
        )

        // Session for substituted A: bridge holds A, adoptSession publishes A.
        holder.activeStartTrackLibraryResolution = a
        callSetStaticTier(publisher, supplierFor(holder))
        assertEquals(a, publisher.diagnostics.value.libraryResolution)

        // Session for normal B: bridge is overwritten with null (B's request
        // carries no substitution), adoptSession reads null, setStaticTier
        // overwrites the published snapshot with null.
        holder.activeStartTrackLibraryResolution = null
        callSetStaticTier(publisher, supplierFor(holder))

        assertNull(
            "B's snapshot must NOT inherit A's libraryResolution; null overwrites verbatim.",
            publisher.diagnostics.value.libraryResolution,
        )
    }

    @Test
    fun `drain-swap or T14 from substituted A to normal B leaves libraryResolution null at boundary`() {
        val publisher = EngineDiagnosticsPublisher()
        val a = LibraryResolutionDiagnostics(
            originalSongId = 11L,
            playedSongId = 22L,
            logicalSongId = 99L,
        )

        // Initial cold-start of A — published snapshot carries A.
        publisher.setStaticTier(
            source = null,
            render = null,
            device = null,
            resamplerConfig = null,
            transportConfig = null,
            libraryResolution = a,
        )
        assertEquals(a, publisher.diagnostics.value.libraryResolution)

        // Drain-swap or T14 immediate-cut to normal track B — bridge applies
        // updateLibraryResolution(command.toTrack.libraryResolution) which is
        // null because B is not substituted. Overwrite semantics enforced.
        publisher.updateLibraryResolution(null)

        assertNull(
            "Drain-swap / T14 boundary MUST overwrite to null when the incoming track is non-substituted; A's data must NOT be retained.",
            publisher.diagnostics.value.libraryResolution,
        )
    }

    @Test
    fun `supplier reflects most recent volatile-field write across rapid overwrites`() {
        val holder = BridgeHolder()
        val supplier = supplierFor(holder)
        val a = LibraryResolutionDiagnostics(1L, 2L, 3L)
        val b = LibraryResolutionDiagnostics(4L, 5L, 6L)

        holder.activeStartTrackLibraryResolution = a
        assertEquals(a, supplier())

        holder.activeStartTrackLibraryResolution = b
        assertEquals(b, supplier())

        holder.activeStartTrackLibraryResolution = null
        assertNull(supplier())

        holder.activeStartTrackLibraryResolution = a
        assertEquals(a, supplier())
    }

    @Test
    fun `setStaticTier with null libraryResolution overwrites prior non-null value`() {
        val publisher = EngineDiagnosticsPublisher()
        val a = LibraryResolutionDiagnostics(1L, 2L, 3L)

        publisher.setStaticTier(null, null, null, null, null, libraryResolution = a)
        assertEquals(a, publisher.diagnostics.value.libraryResolution)

        publisher.setStaticTier(null, null, null, null, null, libraryResolution = null)
        assertNull(publisher.diagnostics.value.libraryResolution)
    }
}
