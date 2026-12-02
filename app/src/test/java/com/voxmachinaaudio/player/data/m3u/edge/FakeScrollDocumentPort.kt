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

package com.voxmachinaaudio.player.data.m3u.edge

import android.net.Uri
import android.os.ParcelFileDescriptor
import com.voxmachinaaudio.player.data.enrichment.writeback.DocumentWritePort
import com.voxmachinaaudio.player.data.enrichment.writeback.SafDirEntry
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.text.Normalizer

/**
 * An in-memory [DocumentWritePort] for the playlist transfer suites, plus the folder-listing function
 * the transfer is handed beside it ([listChildren], standing in for `SafChildLister.list`). Only
 * [createAndWrite] and [listChildren] have behaviour the transfer uses; [documentNamed] is exact-match
 * as the real port's is and is RECORDED in [lookups] — the transfer no longer asks it (D-LEG-4), and a
 * test pins that. The rest are inert. Needs Robolectric for `Uri.parse`. Mirrors the real port's
 * contract: a failed or renamed write returns null and leaves NO document behind
 * (`SafDocumentWritePort.createAndWrite` reaps), which is what makes "written only after
 * createAndWrite returned non-null" (I3) checkable.
 *
 * **The provider's equality.** By default two names are the same file only when byte-equal (the fake
 * accepts a duplicate, as it always did). [caseInsensitiveProvider] models a volume that folds case
 * (Android's emulated storage does — proven on the emulator, 2026-10-28); [nfcInsensitiveProvider]
 * models a volume that might fold Unicode normalization (not sourced; the fold is deliberately the
 * wider test). On either, a create whose name is the same file as an existing one is "renamed by the
 * provider", so the port refuses it. [documentNamed] stays exact-case on purpose — that is the real port's behaviour, and it
 * is what made the pre-D-LEG-4 transfer fail on such a volume.
 */
internal class FakeScrollDocumentPort : DocumentWritePort {

    data class Written(val name: String, val mime: String, val bytes: ByteArray, val parent: Uri)

    /** Names present in the folder, exact case. */
    val existing = mutableSetOf<String>()
    val written = mutableListOf<Written>()

    /** `createAndWrite` returns null for these names (a create / write / fsync failure — nothing is left). */
    val failFor = mutableSetOf<String>()

    /** `createAndWrite` throws for these names. */
    val throwFor = mutableSetOf<String>()

    /** `createAndWrite` throws [CancellationException] for these names (the export's scope was cancelled mid-write). */
    val cancelFor = mutableSetOf<String>()

    /** A provider whose volume is case-insensitive: a write whose name differs from an existing one only by case is renamed, so the port refuses it. */
    var caseInsensitiveProvider = false

    /** A provider that treats NFC and NFD spellings of a name as one file: a write whose name differs from an existing one only by normalization is renamed, so the port refuses it. */
    var nfcInsensitiveProvider = false

    /** [listChildren] answers null (the listing "failed": the grant lapsed, the provider went away). */
    var listingFails = false

    /** [listChildren] throws [IOException] (an injected lister that is not total). */
    var listingThrows = false

    /** [listChildren] throws [CancellationException] (the run's scope was cancelled during the listing). */
    var listingCancels = false

    /** How many times the transfer asked for the folder listing. */
    var listings = 0
        private set

    /** Every name the transfer asked [documentNamed] about — empty, now that the transfer seeds from the listing. */
    val lookups = mutableListOf<String>()

    /** The folder's children, as the transfer's injected listing function sees them. */
    suspend fun listChildren(parentDocumentUri: Uri): List<SafDirEntry>? {
        listings++
        if (listingCancels) throw CancellationException("simulated cancellation during the listing")
        if (listingThrows) throw IOException("simulated lister failure")
        if (listingFails) return null
        return existing.map { SafDirEntry(it, Uri.parse("content://fake/document/$it")) }
    }

    override suspend fun documentNamed(parentDocumentUri: Uri, displayName: String): DocumentWritePort.DocumentLookupResult {
        lookups += displayName
        return if (displayName in existing) {
            DocumentWritePort.DocumentLookupResult.Present(Uri.parse("content://fake/document/$displayName"))
        } else {
            DocumentWritePort.DocumentLookupResult.Absent
        }
    }

    /** Whether the provider's volume would call [a] and [b] one file. */
    private fun sameFile(a: String, b: String): Boolean {
        var x = a
        var y = b
        if (nfcInsensitiveProvider) {
            x = Normalizer.normalize(x, Normalizer.Form.NFC)
            y = Normalizer.normalize(y, Normalizer.Form.NFC)
        }
        return if (caseInsensitiveProvider) x.equals(y, ignoreCase = true) else x == y
    }

    override suspend fun createAndWrite(parentDocumentUri: Uri, displayName: String, mimeType: String, bytes: ByteArray): Uri? {
        if (displayName in throwFor) throw IOException("simulated provider failure for $displayName")
        if (displayName in cancelFor) throw CancellationException("simulated cancellation for $displayName")
        if (displayName in failFor) return null
        if ((caseInsensitiveProvider || nfcInsensitiveProvider) && existing.any { sameFile(it, displayName) }) return null
        written += Written(displayName, mimeType, bytes, parentDocumentUri)
        existing += displayName
        return Uri.parse("content://fake/document/$displayName")
    }

    override suspend fun createAndCopy(parentDocumentUri: Uri, originalUri: Uri, originalDisplayName: String, mimeType: String): DocumentWritePort.TempDocument? = null
    override fun openForRead(uri: Uri): ParcelFileDescriptor? = null
    override fun openForWrite(uri: Uri): ParcelFileDescriptor? = null
    override fun reap(tempUri: Uri): Boolean = false
    override fun fsync(uri: Uri): Boolean = true
    override fun swap(originalUri: Uri, tempUri: Uri, finalDisplayName: String): DocumentWritePort.SwapOutcome =
        DocumentWritePort.SwapOutcome.OriginalUntouched
    override suspend fun recoverOrphanedTemps(parentDocumentUris: List<Uri>): DocumentWritePort.RecoveryReport =
        DocumentWritePort.RecoveryReport(emptyList(), emptyList())
}
