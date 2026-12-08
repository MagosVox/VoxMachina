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

import android.net.Uri
import android.os.ParcelFileDescriptor
import com.voxmachinaaudio.player.audio.tagworker.TagWorkerClient
import com.voxmachinaaudio.player.data.enrichment.writeback.AudioPayloadWitness
import com.voxmachinaaudio.player.data.enrichment.writeback.DocumentWritePort
import com.voxmachinaaudio.player.data.enrichment.writeback.LibraryReReadPort
import com.voxmachinaaudio.player.data.enrichment.writeback.TagWorkerPort
import java.util.Collections

/**
 * Test support: write-back ports that record every call made to them and answer
 * each with a plain failure. A test that expects NO write attempt asserts the
 * list is empty; a test that expects a write attempt asserts it is not. They
 * never succeed, so the only thing they can prove is whether the code reached
 * the file layer at all.
 */
internal class TripwireCalls {
    private val calls = Collections.synchronizedList(mutableListOf<String>())
    fun record(name: String) { calls += name }
    fun all(): List<String> = synchronized(calls) { calls.toList() }
}

internal class TripwireDocumentWritePort(private val tripped: TripwireCalls) : DocumentWritePort {
    override suspend fun createAndCopy(
        parentDocumentUri: Uri,
        originalUri: Uri,
        originalDisplayName: String,
        mimeType: String,
    ): DocumentWritePort.TempDocument? { tripped.record("createAndCopy"); return null }

    override suspend fun createAndWrite(
        parentDocumentUri: Uri,
        displayName: String,
        mimeType: String,
        bytes: ByteArray,
    ): Uri? { tripped.record("createAndWrite"); return null }

    override fun openForRead(uri: Uri): ParcelFileDescriptor? { tripped.record("openForRead"); return null }

    override fun openForWrite(uri: Uri): ParcelFileDescriptor? { tripped.record("openForWrite"); return null }

    override fun reap(tempUri: Uri): Boolean { tripped.record("reap"); return false }

    override fun fsync(uri: Uri): Boolean { tripped.record("fsync"); return false }

    override fun swap(originalUri: Uri, tempUri: Uri, finalDisplayName: String): DocumentWritePort.SwapOutcome {
        tripped.record("swap")
        return DocumentWritePort.SwapOutcome.OriginalUntouched
    }

    override suspend fun recoverOrphanedTemps(parentDocumentUris: List<Uri>): DocumentWritePort.RecoveryReport {
        tripped.record("recoverOrphanedTemps")
        return DocumentWritePort.RecoveryReport(emptyList(), emptyList())
    }

    override suspend fun documentNamed(parentDocumentUri: Uri, displayName: String): DocumentWritePort.DocumentLookupResult {
        tripped.record("documentNamed")
        return DocumentWritePort.DocumentLookupResult.Absent
    }
}

internal class TripwireTagWorkerPort(private val tripped: TripwireCalls) : TagWorkerPort {
    override suspend fun captureCompleteTag(pfd: ParcelFileDescriptor): TagWorkerClient.CaptureOutcome {
        tripped.record("captureCompleteTag"); runCatching { pfd.close() }
        return TagWorkerClient.CaptureOutcome.Failed
    }

    override suspend fun writeTag(pfd: ParcelFileDescriptor, blob: ByteArray): TagWorkerClient.WriteOutcome {
        tripped.record("writeTag"); runCatching { pfd.close() }
        return TagWorkerClient.WriteOutcome.Failed
    }

    override suspend fun mergeTagBlobs(currentBlob: ByteArray, backupBlob: ByteArray, fieldCodes: IntArray): TagWorkerClient.MergeOutcome {
        tripped.record("mergeTagBlobs")
        return TagWorkerClient.MergeOutcome.Failed
    }
}

internal class TripwireAudioPayloadWitness : AudioPayloadWitness {
    override suspend fun checksumOf(documentUri: Uri): String? = null
    override suspend fun verify(originalUri: Uri, tempUri: Uri): AudioPayloadWitness.Verdict =
        AudioPayloadWitness.Verdict.Unavailable
}

internal class TripwireLibraryReReadPort : LibraryReReadPort {
    override suspend fun reReadAfterSwap(swappedDocumentUri: Uri): LibraryReReadPort.ReReadResult =
        LibraryReReadPort.ReReadResult.Found(1L)
}
