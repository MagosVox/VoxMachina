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

package com.voxmachinaaudio.player.network.subsonic

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [SubsonicAuthNegotiator] — the R-G1-8 ladder truth table
 * plus dossier-write discipline. Native Tongues G1 Gate B, widened for Gate B
 * cure 2 (protocol version negotiation) and cure 3 (misattestation edge).
 */
class SubsonicAuthNegotiatorTest {

    private lateinit var server: MockWebServer
    private lateinit var client: SubsonicApiClient
    private lateinit var hostAuthority: String

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        hostAuthority = server.url("/").toString().removeSuffix("/")
        client = SubsonicApiClient(hostAuthority, OkHttpClient())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private val ok = MockResponse().setBody("""{"subsonic-response":{"status":"ok","version":"1.16.1"}}""")
    private fun failed(code: Int) = MockResponse().setBody(
        """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":$code,"message":"m"}}}""",
    )
    private val attestedFingerprint = MockResponse().setBody(
        """{"subsonic-response":{"status":"ok","version":"1.16.1","openSubsonicExtensions":[{"name":"apiKeyAuthentication","versions":[1]}]}}""",
    )
    private val attestedFingerprintNoApiKey = MockResponse().setBody(
        """{"subsonic-response":{"status":"ok","version":"1.16.1","openSubsonicExtensions":[]}}""",
    )
    private val nonAttestedFingerprint = MockResponse().setResponseCode(404)

    /** Gate B cure 3 fixture — an `ok` envelope that omits the
     *  `openSubsonicExtensions` key ENTIRELY (not merely an empty array). */
    private val okEnvelopeFieldAbsentFingerprint = MockResponse().setBody(
        """{"subsonic-response":{"status":"ok","version":"1.16.1"}}""",
    )

    // ---- rungsFor truth table ----------------------------------------------

    @Test
    fun `auto ladder with attested apiKey tries ApiKey then TokenSalt, never Legacy`() {
        val rungs = SubsonicAuthNegotiator.rungsFor(override = null, attestedApiKey = true)
        assertEquals(listOf(SubsonicAuthScheme.ApiKey, SubsonicAuthScheme.TokenSalt), rungs)
    }

    @Test
    fun `auto ladder without attested apiKey tries only TokenSalt`() {
        val rungs = SubsonicAuthNegotiator.rungsFor(override = null, attestedApiKey = false)
        assertEquals(listOf(SubsonicAuthScheme.TokenSalt), rungs)
    }

    @Test
    fun `override TokenSalt starts there and never falls into Legacy`() {
        val rungs = SubsonicAuthNegotiator.rungsFor(override = SubsonicAuthScheme.TokenSalt, attestedApiKey = true)
        assertEquals(listOf(SubsonicAuthScheme.TokenSalt), rungs)
    }

    @Test
    fun `override ApiKey without attestation drops straight to TokenSalt, never Legacy`() {
        val rungs = SubsonicAuthNegotiator.rungsFor(override = SubsonicAuthScheme.ApiKey, attestedApiKey = false)
        assertEquals(listOf(SubsonicAuthScheme.TokenSalt), rungs)
    }

    @Test
    fun `override LegacyPassword is the sole reachable path to Legacy`() {
        val rungs = SubsonicAuthNegotiator.rungsFor(override = SubsonicAuthScheme.LegacyPassword, attestedApiKey = true)
        assertEquals(listOf(SubsonicAuthScheme.LegacyPassword), rungs)
    }

    // ---- negotiate() end-to-end behaviour -----------------------------------

    @Test
    fun `attested server, apiKey succeeds on first rung -- one dossier write, correct scheme`() = runBlocking {
        server.enqueue(attestedFingerprint)
        server.enqueue(ok) // ping with ApiKey

        val negotiated = mutableListOf<SubsonicAuthNegotiator.NegotiatedAuth>()
        val result = SubsonicAuthNegotiator.negotiate(
            client = client,
            hostAuthority = hostAuthority,
            username = "archmagos",
            secret = "key-or-pass",
            override = null,
            onNegotiated = { negotiated += it },
        )

        assertTrue(result is SubsonicAuthNegotiator.Result.Success)
        assertEquals(SubsonicAuthScheme.ApiKey, (result as SubsonicAuthNegotiator.Result.Success).scheme)
        assertEquals(listOf(SubsonicAuthNegotiator.NegotiatedAuth(SubsonicAuthScheme.ApiKey, "1.16.1")), negotiated)
    }

    // ---- ApiKeyNotOffered (Rite of the Legible Choice Part C) ---------------

    @Test
    fun `override ApiKey against a server that does not attest the extension returns ApiKeyNotOffered`() = runBlocking {
        server.enqueue(attestedFingerprintNoApiKey) // ok envelope, extensions present but no apiKeyAuthentication
        // No ping is enqueued: the detection short-circuits BEFORE the rung loop.

        val negotiated = mutableListOf<SubsonicAuthNegotiator.NegotiatedAuth>()
        val result = SubsonicAuthNegotiator.negotiate(
            client, hostAuthority, "archmagos", "key-abc",
            override = SubsonicAuthScheme.ApiKey, onNegotiated = { negotiated += it },
        )

        assertEquals(SubsonicAuthNegotiator.Result.ApiKeyNotOffered, result)
        assertTrue("no rung should have been walked", negotiated.isEmpty())
    }

    @Test
    fun `override ApiKey against an unreachable fingerprint does NOT short-circuit -- falls through so TokenSalt still runs`() = runBlocking {
        // Fold-in Veritas P0 cure (2026-09-14): a fingerprint we FAILED to
        // witness (here a 404 -> thrown -> null -> attested false) is NOT proof
        // the server lacks the extension. Collapsing it into ApiKeyNotOffered
        // (the pre-cure behaviour) fabricated a definite capability claim on a
        // transient/TLS-first-contact failure and dead-ended the enrol. The cure
        // requires `attested` (fieldPresent) too, so this case must now fall
        // through to the rung loop — proving the opportunistic TokenSalt attempt
        // still runs (and, at enroll(), that an eventual Exhausted still reaches
        // maybeTlsFirstContact's self-signed-cert accept flow).
        server.enqueue(nonAttestedFingerprint) // 404 -> fingerprint null -> attested false
        server.enqueue(ok) // TokenSalt ping succeeds

        val negotiated = mutableListOf<SubsonicAuthNegotiator.NegotiatedAuth>()
        val result = SubsonicAuthNegotiator.negotiate(
            client, hostAuthority, "archmagos", "key-abc",
            override = SubsonicAuthScheme.ApiKey, onNegotiated = { negotiated += it },
        )

        assertEquals(SubsonicAuthNegotiator.Result.Success(SubsonicAuthScheme.TokenSalt), result)
        assertEquals(
            listOf(SubsonicAuthNegotiator.NegotiatedAuth(SubsonicAuthScheme.TokenSalt, "1.16.1")),
            negotiated,
        )
    }

    @Test
    fun `override ApiKey against an ok envelope with the extensions field absent does NOT short-circuit -- falls through`() = runBlocking {
        // The other half of the P0 cure: an ok response whose
        // openSubsonicExtensions field is absent ENTIRELY is `attested == false`
        // (Gate B cure 3), so — exactly like a thrown fingerprint — it is not a
        // witnessed absence and must not mint ApiKeyNotOffered. Falls through to
        // the (TokenSalt-only, ApiKey filtered out) ladder.
        server.enqueue(okEnvelopeFieldAbsentFingerprint) // ok, no openSubsonicExtensions key
        server.enqueue(ok) // TokenSalt ping succeeds

        val result = SubsonicAuthNegotiator.negotiate(
            client, hostAuthority, "archmagos", "key-abc",
            override = SubsonicAuthScheme.ApiKey, onNegotiated = {},
        )

        assertEquals(SubsonicAuthNegotiator.Result.Success(SubsonicAuthScheme.TokenSalt), result)
    }

    @Test
    fun `override ApiKey against an unwitnessed fingerprint whose ladder also fails -- exhausts, not ApiKeyNotOffered`() = runBlocking {
        // Guards the boundary from the other side: even when the fall-through
        // ladder ultimately fails, an UNWITNESSED fingerprint yields Exhausted
        // (address-pointing copy + TLS accept flow at enroll()), never the
        // definite ApiKeyNotOffered. This is the recoverable dead-end the P0 was
        // about — proven to end in Exhausted, not a fabricated capability verdict.
        // (A genuinely WITNESSED non-offer never reaches this loop at all — it
        // short-circuits above; see the first ApiKeyNotOffered test.)
        server.enqueue(nonAttestedFingerprint) // unwitnessed
        server.enqueue(failed(10)) // TokenSalt generic failure -> no more rungs

        val result = SubsonicAuthNegotiator.negotiate(
            client, hostAuthority, "archmagos", "key-abc",
            override = SubsonicAuthScheme.ApiKey, onNegotiated = {},
        )

        assertEquals(SubsonicAuthNegotiator.Result.Exhausted, result)
    }

    @Test
    fun `Auto against a non-attesting server is UNAFFECTED — still falls through to TokenSalt, never ApiKeyNotOffered`() = runBlocking {
        server.enqueue(attestedFingerprintNoApiKey)
        server.enqueue(ok) // ping with TokenSalt succeeds

        val result = SubsonicAuthNegotiator.negotiate(
            client, hostAuthority, "archmagos", "secret", override = null, onNegotiated = {},
        )

        assertEquals(SubsonicAuthNegotiator.Result.Success(SubsonicAuthScheme.TokenSalt), result)
    }

    @Test
    fun `attested server, apiKey rejected non-40 falls through to TokenSalt success`() = runBlocking {
        server.enqueue(attestedFingerprint)
        server.enqueue(failed(44)) // invalid api key -- scheme problem, not credential verdict
        server.enqueue(ok) // ping with TokenSalt succeeds

        val negotiated = mutableListOf<SubsonicAuthNegotiator.NegotiatedAuth>()
        val result = SubsonicAuthNegotiator.negotiate(
            client, hostAuthority, "archmagos", "secret", override = null, onNegotiated = { negotiated += it },
        )

        assertEquals(SubsonicAuthNegotiator.Result.Success(SubsonicAuthScheme.TokenSalt), result)
        assertEquals(listOf(SubsonicAuthNegotiator.NegotiatedAuth(SubsonicAuthScheme.TokenSalt, "1.16.1")), negotiated)
    }

    @Test
    fun `attested server, code 40 on any rung is terminal CredentialRejected -- no dossier write`() = runBlocking {
        server.enqueue(attestedFingerprintNoApiKey) // no apiKey rung -- straight to TokenSalt
        server.enqueue(failed(40))

        val negotiated = mutableListOf<SubsonicAuthNegotiator.NegotiatedAuth>()
        val result = SubsonicAuthNegotiator.negotiate(
            client, hostAuthority, "archmagos", "wrong-secret", override = null, onNegotiated = { negotiated += it },
        )

        assertEquals(SubsonicAuthNegotiator.Result.CredentialRejected, result)
        assertTrue("no dossier write on a terminal rejection", negotiated.isEmpty())
    }

    @Test
    fun `non-attested server, code 40 is NOT terminal -- tries next scheme and exhausts`() = runBlocking {
        server.enqueue(nonAttestedFingerprint) // fingerprint 404 -> non-attested
        server.enqueue(failed(40)) // TokenSalt -- code 40, but non-attested: try next
        // no next rung exists (Legacy excluded from auto ladder) -> Exhausted

        val negotiated = mutableListOf<SubsonicAuthNegotiator.NegotiatedAuth>()
        val result = SubsonicAuthNegotiator.negotiate(
            client, hostAuthority, "archmagos", "secret", override = null, onNegotiated = { negotiated += it },
        )

        assertEquals(SubsonicAuthNegotiator.Result.Exhausted, result)
        assertTrue(negotiated.isEmpty())
    }

    @Test
    fun `non-attested server, any non-ok tries next rung then exhausts if none left`() = runBlocking {
        server.enqueue(nonAttestedFingerprint)
        server.enqueue(failed(10)) // TokenSalt -- generic param-missing style failure

        val result = SubsonicAuthNegotiator.negotiate(
            client, hostAuthority, "archmagos", "secret", override = null, onNegotiated = {},
        )

        assertEquals(SubsonicAuthNegotiator.Result.Exhausted, result)
    }

    @Test
    fun `override LegacyPassword success writes the dossier with LegacyPassword`() = runBlocking {
        server.enqueue(attestedFingerprint)
        server.enqueue(ok) // ping with LegacyPassword

        val negotiated = mutableListOf<SubsonicAuthNegotiator.NegotiatedAuth>()
        val result = SubsonicAuthNegotiator.negotiate(
            client, hostAuthority, "archmagos", "secret",
            override = SubsonicAuthScheme.LegacyPassword,
            onNegotiated = { negotiated += it },
        )

        assertEquals(SubsonicAuthNegotiator.Result.Success(SubsonicAuthScheme.LegacyPassword), result)
        assertEquals(
            listOf(SubsonicAuthNegotiator.NegotiatedAuth(SubsonicAuthScheme.LegacyPassword, "1.16.1")),
            negotiated,
        )
    }

    @Test
    fun `fingerprint call failure alone does not throw -- treated as non-attested`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(ok) // TokenSalt succeeds

        val result = SubsonicAuthNegotiator.negotiate(
            client, hostAuthority, "archmagos", "secret", override = null, onNegotiated = {},
        )

        assertEquals(SubsonicAuthNegotiator.Result.Success(SubsonicAuthScheme.TokenSalt), result)
    }

    // ---- Gate B cure 2: two-step version ladder ------------------------------

    @Test
    fun `code-30 on declared version retries same rung at fallback version and succeeds -- NegotiatedAuth carries fallback`() = runBlocking {
        server.enqueue(nonAttestedFingerprint) // non-attested -- TokenSalt only rung
        server.enqueue(failed(30)) // TokenSalt @ 1.16.1 -- SERVER_MUST_UPGRADE
        server.enqueue(ok) // TokenSalt @ 1.13.0 fallback -- succeeds

        val negotiated = mutableListOf<SubsonicAuthNegotiator.NegotiatedAuth>()
        val result = SubsonicAuthNegotiator.negotiate(
            client, hostAuthority, "archmagos", "secret", override = null, onNegotiated = { negotiated += it },
        )

        assertEquals(SubsonicAuthNegotiator.Result.Success(SubsonicAuthScheme.TokenSalt), result)
        assertEquals(
            listOf(SubsonicAuthNegotiator.NegotiatedAuth(SubsonicAuthScheme.TokenSalt, "1.13.0")),
            negotiated,
        )
        val fingerprintRequest = server.takeRequest()
        assertTrue(fingerprintRequest.path!!.contains("getOpenSubsonicExtensions"))
        val firstPing = server.takeRequest() // TokenSalt @ 1.16.1 -- rejected with code 30
        assertTrue(firstPing.path!!.contains("v=1.16.1"))
        val retryPing = server.takeRequest() // same rung, retried @ 1.13.0 -- succeeds
        assertTrue(retryPing.path!!.contains("v=1.13.0"))
    }

    @Test
    fun `code-20 on declared version retries same rung at fallback version and succeeds`() = runBlocking {
        server.enqueue(nonAttestedFingerprint)
        server.enqueue(failed(20)) // TokenSalt @ 1.16.1 -- CLIENT_MUST_UPGRADE
        server.enqueue(ok) // TokenSalt @ 1.13.0 fallback -- succeeds

        val negotiated = mutableListOf<SubsonicAuthNegotiator.NegotiatedAuth>()
        val result = SubsonicAuthNegotiator.negotiate(
            client, hostAuthority, "archmagos", "secret", override = null, onNegotiated = { negotiated += it },
        )

        assertEquals(SubsonicAuthNegotiator.Result.Success(SubsonicAuthScheme.TokenSalt), result)
        assertEquals(
            listOf(SubsonicAuthNegotiator.NegotiatedAuth(SubsonicAuthScheme.TokenSalt, "1.13.0")),
            negotiated,
        )
    }

    @Test
    fun `code-30 at both declared and fallback version yields VersionIncompatible, never CredentialRejected`() = runBlocking {
        server.enqueue(nonAttestedFingerprint)
        server.enqueue(failed(30)) // TokenSalt @ 1.16.1
        server.enqueue(failed(30)) // TokenSalt @ 1.13.0 -- still version-incompatible

        val negotiated = mutableListOf<SubsonicAuthNegotiator.NegotiatedAuth>()
        val result = SubsonicAuthNegotiator.negotiate(
            client, hostAuthority, "archmagos", "secret", override = null, onNegotiated = { negotiated += it },
        )

        assertEquals(SubsonicAuthNegotiator.Result.VersionIncompatible, result)
        assertTrue("no dossier write on a terminal version-incompatible verdict", negotiated.isEmpty())
    }

    @Test
    fun `attested server, code-30 at declared version then attested code-40 at fallback is CredentialRejected, not Exhausted`() = runBlocking {
        server.enqueue(attestedFingerprintNoApiKey) // attested, TokenSalt only rung
        server.enqueue(failed(30)) // TokenSalt @ 1.16.1 -- version mismatch, triggers fallback retry
        server.enqueue(failed(40)) // TokenSalt @ 1.13.0 -- now a genuine attested credential rejection

        val result = SubsonicAuthNegotiator.negotiate(
            client, hostAuthority, "archmagos", "wrong-secret", override = null, onNegotiated = {},
        )

        assertEquals(SubsonicAuthNegotiator.Result.CredentialRejected, result)
    }

    // ---- Gate B cure 3: misattestation edge -----------------------------------

    @Test
    fun `ok envelope with openSubsonicExtensions field wholly absent is non-attested -- code 40 not terminal`() = runBlocking {
        server.enqueue(okEnvelopeFieldAbsentFingerprint) // ok, but no openSubsonicExtensions key at all
        server.enqueue(failed(40)) // TokenSalt -- would be terminal IF misread as attested

        val negotiated = mutableListOf<SubsonicAuthNegotiator.NegotiatedAuth>()
        val result = SubsonicAuthNegotiator.negotiate(
            client, hostAuthority, "archmagos", "secret", override = null, onNegotiated = { negotiated += it },
        )

        assertEquals(
            "an absent openSubsonicExtensions field must not grant code-40 attested trust",
            SubsonicAuthNegotiator.Result.Exhausted,
            result,
        )
        assertTrue(negotiated.isEmpty())
    }

    @Test
    fun `field-absent fingerprint never surfaces the ApiKey rung -- attestedApiKey requires the field`() = runBlocking {
        server.enqueue(okEnvelopeFieldAbsentFingerprint)
        server.enqueue(ok) // TokenSalt succeeds (ApiKey never attempted -- would be request #2 otherwise)

        val negotiated = mutableListOf<SubsonicAuthNegotiator.NegotiatedAuth>()
        val result = SubsonicAuthNegotiator.negotiate(
            client, hostAuthority, "archmagos", "secret", override = null, onNegotiated = { negotiated += it },
        )

        assertEquals(SubsonicAuthNegotiator.Result.Success(SubsonicAuthScheme.TokenSalt), result)
        assertEquals(
            listOf(SubsonicAuthNegotiator.NegotiatedAuth(SubsonicAuthScheme.TokenSalt, "1.16.1")),
            negotiated,
        )
    }
}
