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

import android.os.ParcelFileDescriptor
import com.voxmachinaaudio.player.audio.tagworker.TagWorkerClient

/**
 * Narrow port over [TagWorkerClient]'s two write-path calls.
 *
 * Exists ONLY so [TagWriteBackOrchestrator] is unit-testable without a
 * bound `:tagworker` process. [TagWorkerClient] is a concrete, non-`open`
 * class whose [TagWorkerClient.captureCompleteTag]/[TagWorkerClient.writeTag]
 * require a live AIDL bind (`TagWorkerClient.ensureBound`, private) — there
 * is no seam inside that class to substitute a deterministic outcome for a
 * test, and this project carries no mocking framework ([app/build.gradle.kts]
 * has neither MockK nor Mockito as a test dependency) to fake a concrete
 * final class another way.
 *
 * This interface is that seam. [TagWorkerClientAdapter] is the sole
 * production implementation — a pure, zero-logic delegate.
 */
interface TagWorkerPort {
    suspend fun captureCompleteTag(pfd: ParcelFileDescriptor): TagWorkerClient.CaptureOutcome
    suspend fun writeTag(pfd: ParcelFileDescriptor, blob: ByteArray): TagWorkerClient.WriteOutcome

    /**
     * Same reuse rationale as the
     * two methods above: [FieldRevertOrchestrator][com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator]
     * needs to be unit-testable against a fake without a bound `:tagworker`
     * process, and [TagWorkerClient] remains a concrete, non-`open` class.
     */
    suspend fun mergeTagBlobs(
        currentBlob: ByteArray,
        backupBlob: ByteArray,
        fieldCodes: IntArray,
    ): TagWorkerClient.MergeOutcome
}

/**
 * Production adapter — pure delegate to the real [TagWorkerClient]. No
 * logic of its own; exists solely to satisfy [TagWorkerPort].
 *
 * No direct test exercises this
 * class — it is a zero-logic delegate, so Kotlin's own static typing is the
 * backstop (a signature mismatch against [TagWorkerClient] fails to
 * compile). The real cross-process round trip (a genuine bound `:tagworker`
 * process actually returning
 * [TagWorkerClient.CaptureOutcome]/[TagWorkerClient.WriteOutcome]) is not
 * covered by a unit test.
 */
class TagWorkerClientAdapter(private val client: TagWorkerClient) : TagWorkerPort {
    override suspend fun captureCompleteTag(pfd: ParcelFileDescriptor): TagWorkerClient.CaptureOutcome =
        client.captureCompleteTag(pfd)

    override suspend fun writeTag(pfd: ParcelFileDescriptor, blob: ByteArray): TagWorkerClient.WriteOutcome =
        client.writeTag(pfd, blob)

    override suspend fun mergeTagBlobs(
        currentBlob: ByteArray,
        backupBlob: ByteArray,
        fieldCodes: IntArray,
    ): TagWorkerClient.MergeOutcome = client.mergeTagBlobs(currentBlob, backupBlob, fieldCodes)
}
