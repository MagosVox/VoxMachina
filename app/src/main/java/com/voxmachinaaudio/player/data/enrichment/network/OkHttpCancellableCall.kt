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

package com.voxmachinaaudio.player.data.enrichment.network

import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Response

/**
 * Cancellable [Call.execute] wrapper.
 *
 * **The hazard this closes.** [AcoustIdApiClient], [MusicBrainzApiClient], and
 * [CoverArtArchiveClient] would otherwise call the plain blocking
 * [Call.execute] directly inside a `withContext(Dispatchers.IO)` block.
 * Coroutine cancellation does NOT interrupt a blocking `execute()` call
 * already in flight — cancellation is only observed at the next suspension
 * point, which a blocking call never reaches mid-flight. When the disable
 * path fires (`WorkManager.cancelUniqueWork`, `MainActivity`'s
 * `MetadataArtworkRoute.onEgressConsentChanged(false)`) while one of these
 * three calls is genuinely in flight, that call — and the DB write it
 * feeds — would still complete AFTER the listener revoked consent: a real,
 * narrow (single-request-wide) violation window.
 *
 * **Still calls the blocking [Call.execute] — deliberately NOT [Call.enqueue]**
 * (`enqueue()` breaks [EnrichmentFetchPassTest]'s own exception-classification suite).
 * OkHttp's
 * async [Call.enqueue] dispatcher catches any non-[java.io.IOException]
 * thrown mid-interceptor-chain (a bare `RuntimeException`, or a
 * `CancellationException` used as a structured-concurrency signal) and
 * WRAPS it into a synthetic `IOException("canceled due to ...")` before
 * delivering it to the callback — silently reclassifying exactly the two
 * exception shapes [EnrichmentFetchPass]'s own per-stage `catch` ladder
 * (IOException vs. bare RuntimeException vs. CancellationException) exists
 * to distinguish. `execute()` has no such wrapping: it propagates whatever
 * the interceptor chain threw, synchronously, with its original type
 * — the behavior this codebase's exception classification depends
 * on and this wrapper must not disturb.
 *
 * **The fix: hook coroutine cancellation to [Call.cancel], not to a
 * different execution model.** [Call.cancel] is documented as safe to call
 * from ANY thread, including while a SYNCHRONOUS [Call.execute] is blocked
 * on this same [Call] from a different thread — cancelling interrupts the
 * underlying socket operation, which then makes the blocked `execute()`
 * throw promptly (typically an `IOException("Canceled")`) rather than
 * running to completion. [suspendCancellableCoroutine] is used PURELY to
 * register that hook
 * ([kotlinx.coroutines.CancellableContinuation.invokeOnCancellation]) before
 * [execute] runs — [execute] itself still runs synchronously on the calling
 * thread (already [kotlinx.coroutines.Dispatchers.IO] at every call site,
 * by design), and its result/exception is handed
 * back to the coroutine via [kotlinx.coroutines.CancellableContinuation.resume]/
 * [kotlinx.coroutines.CancellableContinuation.resumeWithException] with NO
 * change to what was thrown or returned.
 */
internal suspend fun Call.executeCancellable(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation {
        // Best-effort — cancel() is safe to call on an already-completed or
        // already-cancelled Call (OkHttp's own documented contract), and
        // safe to call concurrently with an in-flight execute() on this
        // same Call from another thread (class KDoc).
        runCatching { cancel() }
    }
    try {
        val response = execute()
        if (cont.isActive) cont.resume(response)
    } catch (t: Throwable) {
        // Genuinely no reclassification here — whatever execute() threw
        // (IOException, a bare RuntimeException, a CancellationException
        // used as a signal) is handed to the continuation UNCHANGED, so it
        // resumes the caller with the EXACT exception execute() would have
        // thrown directly (class KDoc). If the coroutine is no longer active (cancellation
        // already resumed it via a different path), there is nothing left
        // to resume — swallow rather than rethrow on this thread.
        if (cont.isActive) cont.resumeWithException(t)
    }
}
