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

package com.voxmachinaaudio.player.network.stream

import com.voxmachinaaudio.player.network.util.EgressPolicy
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Per-site pin: [NetworkInputStream.open] consults [EgressPolicy] (a1-or-a2)
 * instead of the old LAN-only check — Native Tongues G0, Clave AB
 * (deliverable a), NT-I1.
 *
 * **Plain-JVM (Native Tongues G0 foundation cure, Architect P1-1).** With
 * [EgressPolicy.install]'s port narrowed to a plain `(String) -> Boolean`
 * oracle, this pin needs neither Robolectric nor Room — a `Set<String>`-
 * backed lambda proves the same admission decision the real DAO-backed
 * oracle would. The real DAO binding shape is pinned separately by
 * [com.voxmachinaaudio.player.network.security.SsrfGuardInterceptorEgressAdmissionTest].
 *
 * **Positive-admission test design note.** A real end-to-end connection to a
 * genuinely public, non-loopback host is not exercisable in a sandboxed JVM
 * unit test (no route out, and MockWebServer only ever binds loopback, which
 * is ALREADY a1-admitted regardless of enrollment — a positive test against
 * it would prove nothing about a2). Per the same documented limitation
 * [NetworkInputStreamSsrfGuardTest]'s `192-168-x` test already accepts, this
 * pin instead proves a2 let the URL PAST the admission short-circuit: a
 * short connect-timeout client attempting a TEST-NET-3 (RFC 5737, guaranteed
 * unroutable) enrolled host must fail with [StreamOpenOutcome.NetworkError]
 * (transport layer was reached) or time out — NEVER with the SSRF-refusal
 * shape ([StreamOpenOutcome.Failed] `httpCode == 0`), which is what an
 * un-admitted host produces WITHOUT ever touching a socket. The negative
 * (unenrolled-public-refused) pin is fully offline and deterministic: the
 * refusal happens before any I/O.
 */
class NetworkInputStreamEgressAdmissionTest {

    private val enrolledAuthorities = mutableSetOf<String>()

    @Before
    fun setUp() {
        enrolledAuthorities.clear()
        EgressPolicy.resetForTest()
        EgressPolicy.install { authority -> authority in enrolledAuthorities }
        // example.com/example.org (bare, no subdomain) are the IANA-reserved
        // domains this codebase's own SSRF tests already rely on resolving via
        // real DNS in the test sandbox (see NetworkInputStreamSsrfGuardTest's
        // "http://example.com" case) — a subdomain would not carry the same
        // resolution guarantee.
        enrolledAuthorities += "https://example.com:443"
    }

    @After
    fun tearDown() {
        EgressPolicy.resetForTest()
    }

    @Test
    fun `enrolled host is admitted past the SSRF short-circuit -- never the httpCode=0 refusal shape`() {
        val shortTimeoutClient = OkHttpClient.Builder()
            .connectTimeout(500, TimeUnit.MILLISECONDS)
            .readTimeout(500, TimeUnit.MILLISECONDS)
            .build()

        val outcome = NetworkInputStream.open(
            url = "https://example.com:443/rest/stream",
            client = shortTimeoutClient,
        )

        val isSsrfRefusal = outcome is StreamOpenOutcome.Failed && outcome.httpCode == 0
        assertFalse(
            "an enrolled host must never be refused at the admission short-circuit (a2), got $outcome",
            isSsrfRefusal,
        )
        (outcome as? StreamOpenOutcome.Success)?.stream?.close()
    }

    @Test
    fun `unenrolled public host is refused before any I-slash-O -- httpCode=0`() {
        val outcome = NetworkInputStream.open(
            url = "https://not-enrolled.example.com/rest/stream",
            client = OkHttpClient(),
        )

        assertTrue(
            "an un-enrolled public host must be refused at the admission short-circuit, got $outcome",
            outcome is StreamOpenOutcome.Failed && (outcome as StreamOpenOutcome.Failed).httpCode == 0,
        )
    }
}
