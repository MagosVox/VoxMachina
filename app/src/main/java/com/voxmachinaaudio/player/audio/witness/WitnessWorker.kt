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

package com.voxmachinaaudio.player.audio.witness

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * Delivers a Witness payload to `voxmachina.audio/witness`.
 *
 * Extends [CoroutineWorker] — `doWork()` is a coroutine suspend function,
 * avoiding blocking of the executor thread.
 *
 * **Timeout strategy:** `callTimeout` (OkHttp per-call wall-clock limit) is
 * 30s on the first attempt, 15s on all retries. The tighter retry timeout
 * prevents a slow-to-fail retry from eating the WorkManager backoff budget.
 *
 * **HTTP result tree:**
 * - 204 → [Result.success] — server accepted the delivery.
 * - 4xx (400/405/415) → [Result.failure] — malformed; no retry value.
 * - 5xx → [Result.retry] — transient server error; WorkManager will back off.
 * - [IOException] / [SocketTimeoutException] → [Result.retry] — network fault.
 * - [org.json.JSONException] / any unexpected exception → [Result.failure].
 *
 * **Idempotency:** The nonce stored in [inputData] is identical across all
 * retries. The server's `WHERE EXISTS` conditional upsert ensures a nonce
 * is processed at most once regardless of retry count.
 *
 * **`Call.awaitResponse()` note:** OkHttp 5.x ships `Call.await()` only in
 * the JVM non-Android artifact. The Android artifact exposes only the
 * `Call.enqueue(Callback)` surface. [awaitResponse] is a local
 * `suspendCancellableCoroutine` wrapper that achieves the same semantics:
 * coroutine suspension, cooperative cancellation propagated to OkHttp call.
 */
public class WitnessWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val rawDevice = inputData.getString(KEY_MODEL) ?: return Result.failure()
        // VID and PID are stored as strings ("null" sentinel when absent at wire boundary).
        // Worker reads them via getString and parses — avoids WorkManager Int 0-vs-absent
        // ambiguity (workDataOf only stores non-null primitives; absent key == null == wire null).
        val vid: Int? = inputData.getString(KEY_VID)?.toIntOrNull()
        val pid: Int? = inputData.getString(KEY_PID)?.toIntOrNull()
        val nonce = inputData.getString(KEY_NONCE) ?: return Result.failure()
        val profilesJson = inputData.getString(KEY_PROFILES_JSON) ?: "[]"

        // Build JSON payload manually — no serialization library dependency,
        // matches the canonical form required by the server.
        val body = buildString {
            append("{")
            append("\"v\":1,")
            append("\"model\":${escapeJsonString(rawDevice)},")
            append("\"vid\":")
            if (vid != null) append(vid) else append("null")
            append(",\"pid\":")
            if (pid != null) append(pid) else append("null")
            append(",\"nonce\":${escapeJsonString(nonce)},")
            append("\"profiles\":$profilesJson")
            append("}")
        }

        return deliverWitnessPayload(
            url = ENDPOINT_URL,
            body = body,
            runAttemptCount = runAttemptCount,
        )
    }

    public companion object {

        /** Input data key: raw device name string. */
        public const val KEY_MODEL: String = "model"

        /** Input data key: USB vendor ID as Int. Absent means null at the wire boundary. */
        public const val KEY_VID: String = "vid"

        /** Input data key: USB product ID as Int. Absent means null at the wire boundary. */
        public const val KEY_PID: String = "pid"

        /** Input data key: UUIDv4 nonce string. Same across all retries. */
        public const val KEY_NONCE: String = "nonce"

        /** Input data key: canonical JSON array of profile objects. `"[]"` when no profiles. */
        public const val KEY_PROFILES_JSON: String = "profiles_json"

        private const val ENDPOINT_URL = "https://voxmachina.audio/witness"

        /**
         * Builds the [OneTimeWorkRequest] for a Witness delivery.
         *
         * Constraints: [NetworkType.CONNECTED] — defers until a network is available.
         * Backoff: [BackoffPolicy.EXPONENTIAL] with 30s floor (WorkManager minimum).
         * Unique-work name: `"witness:{identityKey}"` with [ExistingWorkPolicy.KEEP].
         *
         * **Metered-cellular posture:** The constraint is [NetworkType.CONNECTED], NOT
         * [NetworkType.UNMETERED] — the witness payload is small (~1-2 KB per delivery,
         * one-time per DAC) and metered-cellular transmission is accepted. A future
         * upgrade to [NetworkType.UNMETERED] would be a doctrinal posture change,
         * not a bug fix.
         */
        public fun buildRequest(
            rawDevice: String,
            vid: Int?,
            pid: Int?,
            nonce: String,
            profilesJson: String,
        ): OneTimeWorkRequest {
            // VID and PID stored as strings to distinguish null from 0.
            // Worker reads via getString + toIntOrNull: absent key = null = wire null.
            val inputData = workDataOf(
                KEY_MODEL to rawDevice,
                KEY_VID to vid?.toString(),
                KEY_PID to pid?.toString(),
                KEY_NONCE to nonce,
                KEY_PROFILES_JSON to profilesJson,
            )

            return OneTimeWorkRequestBuilder<WitnessWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    30L,
                    TimeUnit.SECONDS,
                )
                .setInputData(inputData)
                .build()
        }

        /**
         * JSON-escapes a string: wraps in quotes and escapes `"`, `\`, and
         * ASCII control characters. Sufficient for device name and nonce values
         * which are plain text or UUIDs.
         */
        internal fun escapeJsonString(value: String): String {
            val sb = StringBuilder("\"")
            for (ch in value) {
                when (ch) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> if (ch.code < 0x20) {
                        sb.append(String.format("\\u%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
            sb.append("\"")
            return sb.toString()
        }
    }
}

// =============================================================================
// Internal top-level function — JVM-testable HTTP dispatch logic
//
// Extracted from WitnessWorker.doWork() so tests can exercise the full Result
// tree without constructing a CoroutineWorker (which requires WorkerParameters
// and an Android Context). The worker's doWork() builds the payload and
// delegates here; all HTTP logic lives in this function.
// =============================================================================

private const val WORKER_TAG = "WitnessWorker"

/**
 * Posts [body] to [url] and maps the HTTP response to a WorkManager [Result].
 *
 * Internal and top-level so [WitnessWorkerResultTreeTest] can call it directly
 * against a [MockWebServer] without constructing a [CoroutineWorker].
 *
 * **Result tree:**
 * - 204 → [Result.success]
 * - 400/405/415 → [Result.failure] (malformed; no retry value)
 * - 5xx → [Result.retry] (transient server error)
 * - [SocketTimeoutException] / [IOException] → [Result.retry]
 * - [org.json.JSONException] / unexpected exception → [Result.failure]
 *
 * @param url Full endpoint URL. Parameterized so tests can point at a [MockWebServer].
 * @param body Pre-serialized JSON payload string.
 * @param runAttemptCount WorkManager attempt counter — 0 uses 30s timeout, else 15s.
 * @param clientOverride Optional [OkHttpClient] for test injection. When non-null, the
 *   caller's client is used as-is (including its `callTimeout`); [runAttemptCount] is
 *   still used for logging. Production callers omit this parameter.
 */
internal suspend fun deliverWitnessPayload(
    url: String,
    body: String,
    runAttemptCount: Int,
    clientOverride: OkHttpClient? = null,
): androidx.work.ListenableWorker.Result {
    val timeout = if (runAttemptCount == 0) 30.seconds else 15.seconds

    val client = clientOverride ?: OkHttpClient.Builder()
        .callTimeout(timeout.toJavaDuration())
        .build()

    val request = Request.Builder()
        .url(url)
        .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
        .build()

    return try {
        val response = client.newCall(request).awaitResponse()
        response.use {
            when (val code = it.code) {
                204 -> androidx.work.ListenableWorker.Result.success()
                400, 405, 415 -> {
                    Log.w(WORKER_TAG, "Witness delivery rejected: HTTP $code — no retry")
                    androidx.work.ListenableWorker.Result.failure()
                }
                in 500..599 -> {
                    Log.w(WORKER_TAG, "Witness delivery server error: HTTP $code — retry")
                    androidx.work.ListenableWorker.Result.retry()
                }
                else -> {
                    Log.w(WORKER_TAG, "Witness delivery unexpected HTTP $code — failure")
                    androidx.work.ListenableWorker.Result.failure()
                }
            }
        }
    } catch (e: SocketTimeoutException) {
        Log.w(WORKER_TAG, "Witness delivery timeout (attempt $runAttemptCount) — retry: ${e.message}")
        androidx.work.ListenableWorker.Result.retry()
    } catch (e: IOException) {
        Log.w(WORKER_TAG, "Witness delivery IO failure (attempt $runAttemptCount) — retry: ${e.message}")
        androidx.work.ListenableWorker.Result.retry()
    } catch (e: org.json.JSONException) {
        Log.w(WORKER_TAG, "Witness delivery JSON error — failure: ${e.message}")
        androidx.work.ListenableWorker.Result.failure()
    } catch (e: Exception) {
        Log.w(WORKER_TAG, "Witness delivery unexpected error — failure: ${e.javaClass.simpleName}: ${e.message}")
        androidx.work.ListenableWorker.Result.failure()
    }
}

/**
 * Suspends the coroutine until [this] call completes, propagating OkHttp's
 * async [Callback] as a suspend result.
 *
 * Cancellation: when the coroutine is cancelled, the OkHttp call is
 * cancelled via [Call.cancel], preventing thread/connection leaks.
 *
 * This is a local implementation of the `Call.await()` pattern from OkHttp's
 * coroutines extension (shipped as a separate artifact in OkHttp 4.x; not
 * available as a separate Android-targeted artifact in OkHttp 5.x).
 */
private suspend fun Call.awaitResponse(): Response =
    suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                cont.resume(response)
            }

            override fun onFailure(call: Call, e: IOException) {
                cont.resumeWithException(e)
            }
        })
    }
