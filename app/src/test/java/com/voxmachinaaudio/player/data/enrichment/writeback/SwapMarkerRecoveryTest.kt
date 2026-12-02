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

package com.voxmachinaaudio.player.data.enrichment.writeback

import android.net.Uri
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [SwapMarkerRecovery] — Rite of the Attested Identity, INV-11 durable-marker
 * design. `memory/proposed/campaign_rite_of_the_attested_identity.md` §6A,
 * §7 INV-11.
 *
 * Drives [SwapMarkerRecovery] against an in-memory fake [DocumentWritePort]
 * modeling a real SAF directory listing (reusing the ALREADY-tested pure
 * [decideRecoveryActions] decision core, exactly as [SafDocumentWritePort]'s
 * own [DocumentWritePort.recoverOrphanedTemps] does) and an in-memory fake
 * [PendingSwapStorePort] — this project carries no mocking framework (see
 * [TagWorkerPort]'s own KDoc).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SwapMarkerRecoveryTest {

    private lateinit var documents: FakeSafDirDocumentWritePort
    private lateinit var pendingSwaps: FakePendingSwapStore2
    private lateinit var writeBackLock: WriteBackLock
    private lateinit var recovery: SwapMarkerRecovery

    private val parentUri = Uri.parse("content://fake/document/parent")

    @Before
    fun setUp() {
        documents = FakeSafDirDocumentWritePort()
        pendingSwaps = FakePendingSwapStore2()
        writeBackLock = WriteBackLock()
        recovery = SwapMarkerRecovery(pendingSwaps, documents, writeBackLock)
    }

    private fun marker(
        documentUriKey: String = "content://fake/document/original",
        parentDocumentUri: String = parentUri.toString(),
        tempName: String = "Track.flac.vmstmp",
        finalDisplayName: String = "Track.flac",
        createdAtMs: Long = 1_000L,
    ) = PendingSwapMarker(documentUriKey, parentDocumentUri, tempName, finalDisplayName, createdAtMs)

    @Test
    fun `zero pending markers -- a single empty read, recoverOrphanedTemps never called`() = runBlocking {
        recovery.recoverAll()
        assertTrue(documents.recoverOrphanedTempsCalls.isEmpty())
    }

    @Test
    fun `pending marker whose temp is the sole survivor -- promoted and the marker is cleared`() = runBlocking {
        val tempUri = Uri.parse("content://fake/document/temp-1")
        documents.putEntry(parentUri, "Track.flac.vmstmp", tempUri)
        pendingSwaps.record(marker())

        recovery.recoverAll()

        assertEquals("promote must actually happen", 1, documents.recoverOrphanedTempsCalls.size)
        assertTrue("marker resolved -- must be cleared", pendingSwaps.all().isEmpty())
        assertEquals(
            "temp must now live under the FINAL name, not the temp name",
            DocumentWritePort.DocumentLookupResult.Present(tempUri),
            documents.documentNamed(parentUri, "Track.flac"),
        )
    }

    @Test
    fun `promote-rename fails again -- marker is KEPT pending, never cleared`() = runBlocking {
        val tempUri = Uri.parse("content://fake/document/temp-1")
        documents.putEntry(parentUri, "Track.flac.vmstmp", tempUri)
        documents.promoteRenameShouldFail = true
        pendingSwaps.record(marker())

        recovery.recoverAll()

        assertEquals(
            "clearing a marker whose temp is STILL present would re-create the exact permanent-loss " +
                "bug this whole design exists to close",
            1,
            pendingSwaps.all().size,
        )
        assertEquals(
            "the temp must still be found under its ORIGINAL temp name -- nothing was lost, just not yet resolved",
            DocumentWritePort.DocumentLookupResult.Present(tempUri),
            documents.documentNamed(parentUri, "Track.flac.vmstmp"),
        )
    }

    @Test
    fun `original re-present -- reaped as a duplicate leftover, marker cleared`() = runBlocking {
        // Models a marker whose swap actually never orphaned anything (e.g. a
        // stale marker from an EARLIER motion for the same file) -- the
        // original is present under the final name, so decideRecoveryActions
        // reaps the temp as a duplicate leftover rather than promoting it.
        documents.putEntry(parentUri, "Track.flac", Uri.parse("content://fake/document/original"))
        documents.putEntry(parentUri, "Track.flac.vmstmp", Uri.parse("content://fake/document/temp-1"))
        pendingSwaps.record(marker())

        recovery.recoverAll()

        assertTrue("resolved via reap -- marker is cleared", pendingSwaps.all().isEmpty())
    }

    @Test
    fun `temp genuinely gone (directory deleted or never orphaned) -- marker treated as resolved, cleared`() = runBlocking {
        // No entry at all for this marker's parent -- documentNamed can never
        // find the temp again. INV-11 scope boundary: unrecoverable, but
        // harmless (nothing left to lose at that name).
        pendingSwaps.record(marker())

        recovery.recoverAll()

        assertTrue(pendingSwaps.all().isEmpty())
    }

    @Test
    fun `best-effort -- one marker throwing does not prevent a second marker's own recovery`() = runBlocking {
        val poisonKey = "content://fake/document/poison"
        documents.throwForParent = parentUri
        pendingSwaps.record(marker(documentUriKey = poisonKey))

        val healthyKey = "content://fake/document/healthy"
        val healthyParent = Uri.parse("content://fake/document/other-parent")
        val healthyTemp = Uri.parse("content://fake/document/healthy-temp")
        documents.putEntry(healthyParent, "Other.flac.vmstmp", healthyTemp)
        pendingSwaps.record(marker(documentUriKey = healthyKey, parentDocumentUri = healthyParent.toString(), tempName = "Other.flac.vmstmp", finalDisplayName = "Other.flac"))

        recovery.recoverAll()

        assertEquals("the poisoned marker's own recovery failed -- stays pending", 1, pendingSwaps.all().size)
        assertEquals(poisonKey, pendingSwaps.all().single().documentUriKey)
    }

    // =========================================================================
    // FIX 3 (Veritas fold, 2026-08-03) — documentNamed's tri-state result: a
    // transient listing failure (Undetermined) during the confirm-absence
    // query must NEVER be treated as confirmed absence, even when the
    // recoverOrphanedTemps pass moments earlier genuinely succeeded.
    // =========================================================================

    @Test
    fun `FIX3 -- transient documentNamed listing failure (Undetermined) keeps the marker pending, never clears on ambiguity`() = runBlocking {
        val tempUri = Uri.parse("content://fake/document/temp-1")
        documents.putEntry(parentUri, "Track.flac.vmstmp", tempUri)
        // The promote itself succeeds inside recoverOrphanedTemps (below) --
        // this flag ONLY makes the SEPARATE documentNamed confirm-query fail,
        // mirroring SafDocumentWritePort's real listChildren failure mode,
        // which recoverOrphanedTemps swallows per-parent (continue, never a
        // throw) while a LATER documentNamed call against the same parent can
        // still independently fail.
        documents.documentNamedUndeterminedForParent = parentUri
        pendingSwaps.record(marker())

        recovery.recoverAll()

        assertEquals(
            "a transient listing failure during the confirm-absence check must never be treated as " +
                "confirmed absence -- clearing here would risk the exact permanent-loss bug this design exists to close",
            1,
            pendingSwaps.all().size,
        )
    }

    @Test
    fun `FIX3 -- confirmed Absent (real, non-ambiguous resolution) still clears the marker as before`() = runBlocking {
        // Sanity companion to the Undetermined test above -- proves the fake's
        // new flag doesn't accidentally suppress the ordinary Absent path when
        // left unset (the existing "promoted and cleared" test above already
        // covers this too; this test asserts it explicitly against the
        // DocumentLookupResult shape).
        val tempUri = Uri.parse("content://fake/document/temp-1")
        documents.putEntry(parentUri, "Track.flac.vmstmp", tempUri)
        pendingSwaps.record(marker())

        recovery.recoverAll()

        assertEquals(
            DocumentWritePort.DocumentLookupResult.Absent,
            documents.documentNamed(parentUri, "Track.flac.vmstmp"),
        )
        assertTrue("confirmed absent (temp promoted away) -- marker cleared", pendingSwaps.all().isEmpty())
    }

    @Test
    fun `recovery runs under the writeBackLock for the marker's own documentUriKey`() = runBlocking {
        val tempUri = Uri.parse("content://fake/document/temp-1")
        documents.putEntry(parentUri, "Track.flac.vmstmp", tempUri)
        val key = "content://fake/document/original"
        pendingSwaps.record(marker(documentUriKey = key))
        var lockObservedHeld = false
        documents.onRecoverOrphanedTemps = { lockObservedHeld = writeBackLock.isLocked(key) }

        recovery.recoverAll()

        assertTrue("the SAME lock TagWriteBackOrchestrator.writeBack acquires for this key must be held during recovery", lockObservedHeld)
        assertFalse("released once recovery for this marker completes", writeBackLock.isLocked(key))
    }
}

/** In-memory model of a single-level SAF directory listing, reusing the
 *  already-tested pure [decideRecoveryActions]/[SafDirEntry] primitives
 *  exactly as [SafDocumentWritePort.recoverOrphanedTemps] does — never a
 *  parallel scanner. Only [recoverOrphanedTemps]/[documentNamed] are
 *  functionally meaningful; [SwapMarkerRecovery] never calls the others. */
private class FakeSafDirDocumentWritePort : DocumentWritePort {
    private val dirs = mutableMapOf<String, MutableList<SafDirEntry>>()
    var promoteRenameShouldFail: Boolean = false
    var throwForParent: Uri? = null
    var onRecoverOrphanedTemps: (() -> Unit)? = null
    val recoverOrphanedTempsCalls = mutableListOf<List<Uri>>()

    /** FIX 3 (Veritas fold, 2026-08-03): when set, [documentNamed] against
     *  this exact parent returns [DocumentWritePort.DocumentLookupResult.Undetermined]
     *  instead of actually consulting [dirs] — models a listing failure at
     *  the [documentNamed] query specifically, independent of whether
     *  [recoverOrphanedTemps] (which swallows per-parent listing failures via
     *  `continue`, never a throw, on the real [SafDocumentWritePort]) already
     *  succeeded for the SAME parent moments earlier. */
    var documentNamedUndeterminedForParent: Uri? = null

    fun putEntry(parentUri: Uri, displayName: String, entryUri: Uri) {
        dirs.getOrPut(parentUri.toString()) { mutableListOf() }.add(SafDirEntry(displayName, entryUri))
    }

    override suspend fun createAndCopy(
        parentDocumentUri: Uri,
        originalUri: Uri,
        originalDisplayName: String,
        mimeType: String,
    ): DocumentWritePort.TempDocument? = throw UnsupportedOperationException("not exercised by SwapMarkerRecovery")

    // AW-N2 addition (SidecarArtWritePort's own primitive) -- not exercised
    // by SwapMarkerRecovery either.
    override suspend fun createAndWrite(
        parentDocumentUri: Uri,
        displayName: String,
        mimeType: String,
        bytes: ByteArray,
    ): Uri? = throw UnsupportedOperationException("not exercised by SwapMarkerRecovery")

    override fun openForRead(uri: Uri): ParcelFileDescriptor? =
        throw UnsupportedOperationException("not exercised by SwapMarkerRecovery")

    override fun openForWrite(uri: Uri): ParcelFileDescriptor? =
        throw UnsupportedOperationException("not exercised by SwapMarkerRecovery")

    override fun reap(tempUri: Uri): Boolean = throw UnsupportedOperationException("not exercised by SwapMarkerRecovery")

    override fun fsync(uri: Uri): Boolean = throw UnsupportedOperationException("not exercised by SwapMarkerRecovery")

    override fun swap(originalUri: Uri, tempUri: Uri, finalDisplayName: String): DocumentWritePort.SwapOutcome =
        throw UnsupportedOperationException("not exercised by SwapMarkerRecovery")

    override suspend fun recoverOrphanedTemps(parentDocumentUris: List<Uri>): DocumentWritePort.RecoveryReport {
        recoverOrphanedTempsCalls += parentDocumentUris
        onRecoverOrphanedTemps?.invoke()
        val promoted = mutableListOf<Uri>()
        val reaped = mutableListOf<Uri>()
        for (parentUri in parentDocumentUris) {
            if (parentUri == throwForParent) throw IllegalStateException("simulated provider failure for $parentUri")
            val entries = dirs[parentUri.toString()] ?: continue
            for (action in decideRecoveryActions(entries)) {
                when (action) {
                    is SafRecoveryAction.Reap -> {
                        entries.removeAll { it.uri == action.tempUri }
                        reaped += action.tempUri
                    }
                    is SafRecoveryAction.Promote -> {
                        if (!promoteRenameShouldFail) {
                            val idx = entries.indexOfFirst { it.uri == action.tempUri }
                            if (idx >= 0) entries[idx] = entries[idx].copy(displayName = action.finalName)
                            promoted += action.tempUri
                        }
                    }
                }
            }
        }
        return DocumentWritePort.RecoveryReport(promoted, reaped)
    }

    override suspend fun documentNamed(parentDocumentUri: Uri, displayName: String): DocumentWritePort.DocumentLookupResult {
        if (parentDocumentUri == documentNamedUndeterminedForParent) {
            return DocumentWritePort.DocumentLookupResult.Undetermined
        }
        val match = dirs[parentDocumentUri.toString()]?.firstOrNull { it.displayName == displayName }
        return if (match != null) {
            DocumentWritePort.DocumentLookupResult.Present(match.uri)
        } else {
            DocumentWritePort.DocumentLookupResult.Absent
        }
    }
}

/**
 * Deliberately NOT [RobolectricTestRunner] — plain JVM. `app/build.gradle.kts`
 * sets `unitTests.isReturnDefaultValues = true`, so a plain-JVM call to
 * `android.net.Uri.parse(...)` returns `null` (never throws) rather than
 * Robolectric's real parsing behavior. That is EXACTLY the shape needed to
 * exercise [SwapMarkerRecovery]'s `parentUri == null` defensive branch — real
 * `Uri.parse` is extremely permissive and essentially never actually throws
 * or returns null for a well-formed `String`, so this branch cannot be
 * reached from a Robolectric test at all; this plain-JVM quirk is the one
 * environment where it naturally fires.
 */
class SwapMarkerRecoveryUriSafetyTest {

    @Test
    fun `an unresolvable parentDocumentUri (Uri_parse returns null) leaves the marker pending, never throws`() = runBlocking {
        val documents = FakeSafDirDocumentWritePort()
        val pendingSwaps = FakePendingSwapStore2()
        val recovery = SwapMarkerRecovery(pendingSwaps, documents, WriteBackLock())
        pendingSwaps.record(
            PendingSwapMarker(
                documentUriKey = "content://fake/document/original",
                parentDocumentUri = "content://fake/document/parent",
                tempName = "Track.flac.vmstmp",
                finalDisplayName = "Track.flac",
                createdAtMs = 1_000L,
            ),
        )

        recovery.recoverAll() // must not throw even though Uri.parse(...) returns null here

        assertEquals(
            "a marker recovery can't even ATTEMPT must stay pending -- never silently dropped",
            1,
            pendingSwaps.all().size,
        )
        assertTrue("Uri.parse returning null must never reach recoverOrphanedTemps at all", documents.recoverOrphanedTempsCalls.isEmpty())
    }
}

/** In-memory fake — same shape as [TagWriteBackOrchestratorTest]'s own
 *  `FakePendingSwapStore` (file-private there; duplicated here per this
 *  suite's own package, matching the project's established "duplicated
 *  locally, no shared test infra" posture for these hand-fakes). */
private class FakePendingSwapStore2 : PendingSwapStorePort {
    private val markers = mutableListOf<PendingSwapMarker>()

    override suspend fun record(marker: PendingSwapMarker) {
        markers.removeAll { it.documentUriKey == marker.documentUriKey }
        markers += marker
    }

    override suspend fun clear(documentUriKey: String) {
        markers.removeAll { it.documentUriKey == documentUriKey }
    }

    override suspend fun all(): List<PendingSwapMarker> = markers.toList()
}
