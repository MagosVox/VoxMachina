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

import androidx.work.ListenableWorker.Result
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.toJavaDuration

/**
 * JVM unit tests for the [deliverWitnessPayload] Result tree.
 *
 * Tests exercise the full HTTP dispatch logic without constructing a
 * [WitnessWorker] — uses [deliverWitnessPayload] directly (internal top-level
 * function) against a [MockWebServer].
 *
 * **Result tree coverage:**
 * - 204 → [Result.success]
 * - 400 → [Result.failure] (malformed — no retry value)
 * - 405 → [Result.failure]
 * - 415 → [Result.failure]
 * - 500 → [Result.retry] (transient server error)
 * - 503 → [Result.retry]
 * - [SocketEffect.CloseSocket] disconnect → [Result.retry] (IOException path)
 * - 202 unexpected 2xx → [Result.failure] (else branch)
 * - [SocketTimeoutException] via hanging response → [Result.retry] (named branch)
 *
 * Rite of the Witnessing — G2 Test 5.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(Parameterized::class)
class WitnessWorkerResultTreeTest(
    private val description: String,
    private val mockResponseBuilder: () -> MockResponse,
    private val expectedResultClass: Class<out Result>,
    // Non-null only for the SocketTimeoutException case: supplies a short-timeout
    // OkHttpClient so the test does not block for the production 30s callTimeout.
    private val clientFactory: (() -> OkHttpClient)?,
) {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun `Result tree — matches expected outcome`() = runTest {
        server.enqueue(mockResponseBuilder())

        val url = server.url("/witness").toString()
        val result = deliverWitnessPayload(
            url = url,
            body = """{"v":1,"model":"Test DAC","vid":null,"pid":null,"nonce":"test-nonce","profiles":[]}""",
            runAttemptCount = 0,
            clientOverride = clientFactory?.invoke(),
        )

        assertEquals(
            "[$description] expected ${expectedResultClass.simpleName}",
            expectedResultClass,
            result.javaClass,
        )
    }

    companion object {

        // WorkManager Result inner classes — compare by runtime class identity.
        private val successClass: Class<out Result> = Result.success().javaClass
        private val failureClass: Class<out Result> = Result.failure().javaClass
        private val retryClass: Class<out Result> = Result.retry().javaClass

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun data(): List<Array<Any?>> = listOf(
            // 204 → success
            arrayOf(
                "204 No Content → success",
                { MockResponse(code = 204) },
                successClass,
                null,
            ),
            // 400 → failure (malformed — no retry)
            arrayOf(
                "400 Bad Request → failure",
                { MockResponse(code = 400) },
                failureClass,
                null,
            ),
            // 405 → failure
            arrayOf(
                "405 Method Not Allowed → failure",
                { MockResponse(code = 405) },
                failureClass,
                null,
            ),
            // 415 → failure
            arrayOf(
                "415 Unsupported Media Type → failure",
                { MockResponse(code = 415) },
                failureClass,
                null,
            ),
            // 500 → retry (transient server error)
            arrayOf(
                "500 Internal Server Error → retry",
                { MockResponse(code = 500) },
                retryClass,
                null,
            ),
            // 503 → retry (another 5xx)
            arrayOf(
                "503 Service Unavailable → retry",
                { MockResponse(code = 503) },
                retryClass,
                null,
            ),
            // Disconnect immediately (CloseSocket on request start) → IOException → retry
            arrayOf(
                "CloseSocket on request start → IOException → retry",
                {
                    MockResponse
                        .Builder()
                        .onRequestStart(SocketEffect.CloseSocket())
                        .build()
                },
                retryClass,
                null,
            ),
            // Unexpected 2xx (202 Accepted) → failure (falls through to else branch)
            arrayOf(
                "202 Accepted → failure (unexpected 2xx else branch)",
                { MockResponse(code = 202) },
                failureClass,
                null,
            ),
            // Hanging response (headersDelay 1s > callTimeout 500ms) → SocketTimeoutException → retry.
            // Exercises the named SocketTimeoutException catch arm at WitnessWorker.kt:268 directly.
            // Uses a short-timeout clientOverride so the test does not block for 30s.
            arrayOf(
                "SocketTimeoutException — hanging response exceeds callTimeout → retry",
                {
                    MockResponse
                        .Builder()
                        .headersDelay(1L, TimeUnit.SECONDS)
                        .code(204)
                        .build()
                },
                retryClass,
                {
                    OkHttpClient.Builder()
                        .callTimeout(500.milliseconds.toJavaDuration())
                        .build()
                } as () -> OkHttpClient,
            ),
        )
    }
}
