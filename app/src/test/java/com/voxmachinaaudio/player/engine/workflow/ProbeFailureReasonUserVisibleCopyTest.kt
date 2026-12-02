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

package com.voxmachinaaudio.player.engine.workflow

import com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor
import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exhaustive coverage of [ProbeFailureReason.userVisibleCopy].
 *
 * One test per variant to enforce that:
 * - Every variant returns a non-empty string (no silent empty-string fallback).
 * - Copy matches the locked text from the Network Error UX Hardening Pass scope doc.
 * - SSRF detection uses [SsrfGuardInterceptor.REFUSAL_MESSAGE] substring match.
 *
 * Network UX Gate 1 — 1E acceptance criteria.
 */
class ProbeFailureReasonUserVisibleCopyTest {

    // -------------------------------------------------------------------------
    // LocalCodecError
    // -------------------------------------------------------------------------

    @Test
    fun `LocalCodecError returns non-empty string`() {
        val reason = ProbeFailureReason.LocalCodecError("FLAC decoder failed")
        val copy = reason.userVisibleCopy()
        assertFalse("userVisibleCopy must not be empty for LocalCodecError", copy.isEmpty())
    }

    @Test
    fun `LocalCodecError returns locked copy`() {
        val reason = ProbeFailureReason.LocalCodecError("any message")
        assertEquals("Couldn't decode this track.", reason.userVisibleCopy())
    }

    // -------------------------------------------------------------------------
    // NetworkOpenFailed — SSRF detection branch
    // -------------------------------------------------------------------------

    @Test
    fun `NetworkOpenFailed with SSRF REFUSAL_MESSAGE returns SSRF copy`() {
        val reason = ProbeFailureReason.NetworkOpenFailed(
            httpCode = 403,
            message = SsrfGuardInterceptor.REFUSAL_MESSAGE,
        )
        val copy = reason.userVisibleCopy()
        assertEquals(
            "This address is outside the local network. The Engine only streams from local-network sources.",
            copy,
        )
    }

    @Test
    fun `NetworkOpenFailed with SSRF message as substring returns SSRF copy`() {
        // The message may have surrounding text (e.g., OkHttp wraps it); substring match must still fire.
        val reason = ProbeFailureReason.NetworkOpenFailed(
            httpCode = 403,
            message = "prefix " + SsrfGuardInterceptor.REFUSAL_MESSAGE + " suffix",
        )
        val copy = reason.userVisibleCopy()
        assertEquals(
            "This address is outside the local network. The Engine only streams from local-network sources.",
            copy,
        )
    }

    /**
     * Rite of the Walked Seam, Gate 3, cure-wave-5 (Linguistica's ratified cure of the
     * cw4 P2 docket): the PRE-FLIGHT leg — [NetworkInputStream.open]'s
     * `EgressPolicy.isAdmitted(url)` refusal, `httpCode = 0`, `reason =
     * SsrfGuardInterceptor.REFUSAL_MESSAGE` — must render the IDENTICAL copy as the
     * interceptor-thrown redirect-hop leg above. Both legs share this one
     * REFUSAL_MESSAGE-keyed classifier branch; the copy is deliberately
     * redirect-agnostic (no "redirected" claim) so it reads true for a refusal
     * discovered before any request is sent, with no redirect involved.
     */
    @Test
    fun `NetworkOpenFailed shaped like the pre-flight EgressPolicy refusal renders the same redirect-agnostic SSRF copy`() {
        val reason = ProbeFailureReason.NetworkOpenFailed(
            httpCode = 0,
            message = SsrfGuardInterceptor.REFUSAL_MESSAGE,
        )
        val copy = reason.userVisibleCopy()
        assertEquals(
            "This address is outside the local network. The Engine only streams from local-network sources.",
            copy,
        )
        assertFalse(
            "the copy must not assert a redirect occurred -- the pre-flight leg refuses " +
                "before any request is sent, so no redirect has happened",
            copy.contains("redirect", ignoreCase = true),
        )
    }

    @Test
    fun `NetworkOpenFailed 401 returns auth copy teaching both the credential and reverse-proxy recourses`() {
        val reason = ProbeFailureReason.NetworkOpenFailed(httpCode = 401, message = "Unauthorized")
        assertEquals(ENROLLED_SERVER_AUTH_DECLINED_COPY, reason.userVisibleCopy())
    }

    @Test
    fun `NetworkOpenFailed 500 returns generic HTTP error copy`() {
        val reason = ProbeFailureReason.NetworkOpenFailed(httpCode = 500, message = "Internal Server Error")
        assertEquals("Server returned an error (HTTP 500).", reason.userVisibleCopy())
    }

    @Test
    fun `NetworkOpenFailed non-empty string for any http code`() {
        val reason = ProbeFailureReason.NetworkOpenFailed(httpCode = 404, message = "Not Found")
        assertFalse(reason.userVisibleCopy().isEmpty())
    }

    // -------------------------------------------------------------------------
    // NetworkAuthRequired
    // -------------------------------------------------------------------------

    @Test
    fun `NetworkAuthRequired with realm returns realm-aware copy teaching both recourses`() {
        val reason = ProbeFailureReason.NetworkAuthRequired(realm = "MyServer")
        assertEquals(
            "Authentication was declined by 'MyServer'. If this server is enrolled, " +
                "re-enter its credentials from Settings. $REVERSE_PROXY_RECOURSE_CLAUSE",
            reason.userVisibleCopy(),
        )
    }

    @Test
    fun `NetworkAuthRequired with null realm returns fallback copy teaching both recourses`() {
        val reason = ProbeFailureReason.NetworkAuthRequired(realm = null)
        assertEquals(ENROLLED_SERVER_AUTH_DECLINED_COPY, reason.userVisibleCopy())
    }

    @Test
    fun `NetworkAuthRequired returns non-empty string`() {
        val reason = ProbeFailureReason.NetworkAuthRequired(realm = null)
        assertFalse(reason.userVisibleCopy().isEmpty())
    }

    // -------------------------------------------------------------------------
    // NetworkError
    // -------------------------------------------------------------------------

    @Test
    fun `NetworkError returns locked copy`() {
        val reason = ProbeFailureReason.NetworkError(cause = RuntimeException("timeout"))
        assertEquals(
            "Network error — connection lost or server unreachable.",
            reason.userVisibleCopy(),
        )
    }

    @Test
    fun `NetworkError returns non-empty string`() {
        val reason = ProbeFailureReason.NetworkError(cause = RuntimeException("x"))
        assertFalse(reason.userVisibleCopy().isEmpty())
    }

    // -------------------------------------------------------------------------
    // NetworkAuthRejected — Rite of the Walked Seam, Gate 3, P1-5 (WS-I4).
    // RED before the cure: this variant did not exist; a double-401/403
    // reconnect/open rejection collapsed into NetworkError's "connection
    // lost" copy above instead of the auth-fact teaching copy below.
    // -------------------------------------------------------------------------

    @Test
    fun `NetworkAuthRejected returns the SAME auth teaching copy as the 401 branches -- never connection-lost`() {
        val reason = ProbeFailureReason.NetworkAuthRejected(
            cause = NetworkInputStream.StreamAuthRejectedException(
                "Authentication rejected at open after one refresh and retry (HTTP 401)",
            ),
        )
        assertEquals(ENROLLED_SERVER_AUTH_DECLINED_COPY, reason.userVisibleCopy())
        assertFalse(
            "WS-I4: an auth fact must never read as a transport failure",
            reason.userVisibleCopy().contains("connection lost"),
        )
    }

    @Test
    fun `NetworkAuthRejected returns non-empty string`() {
        val reason = ProbeFailureReason.NetworkAuthRejected(cause = RuntimeException("x"))
        assertFalse(reason.userVisibleCopy().isEmpty())
    }

    // -------------------------------------------------------------------------
    // CURE-WAVE-1 Cure 2 (Linguistica + Noosphericus N-1) — 401 vs 403
    // differentiated copy. RED before this cure: NetworkAuthRejected had no
    // httpCode field at all — a 403 (credentials accepted, permission denied)
    // received the SAME "re-enter your credentials" copy as a 401, which is
    // false guidance for the 403 cohort (Jellyfin per-item policy, Plex
    // shared-library scope, a reverse-proxy WAF rule).
    // -------------------------------------------------------------------------

    @Test
    fun `NetworkAuthRejected with httpCode 403 returns permission copy, distinct from the 401 credentials copy`() {
        val reason403 = ProbeFailureReason.NetworkAuthRejected(
            cause = NetworkInputStream.StreamAuthRejectedException(
                "Authentication rejected at open after one refresh and retry (HTTP 403)",
                httpCode = 403,
            ),
            httpCode = 403,
        )
        val copy = reason403.userVisibleCopy()
        assertTrue(
            "the 403 copy must lead with the permission/authorization fact, got: $copy",
            copy.startsWith("The server refused access to this stream."),
        )
        assertFalse(
            "the 403 copy must NEVER tell the listener to re-enter credentials -- " +
                "credentials were accepted, permission was denied",
            copy.contains("re-enter its credentials"),
        )
        assertFalse("WS-I4: an auth fact must never read as a transport failure", copy.contains("connection lost"))

        val reason401 = ProbeFailureReason.NetworkAuthRejected(
            cause = NetworkInputStream.StreamAuthRejectedException(
                "Authentication rejected at open after one refresh and retry (HTTP 401)",
                httpCode = 401,
            ),
            httpCode = 401,
        )
        assertFalse(
            "the two copies must be textually distinct",
            reason401.userVisibleCopy() == copy,
        )
    }

    // -------------------------------------------------------------------------
    // Rite of the Walked Seam, Gate 3, cure-wave-3 (P1, Linguistica) — the 403
    // branch's OWN recourse, distinct from REVERSE_PROXY_RECOURSE_CLAUSE. RED
    // before this cure: the 403 branch appended REVERSE_PROXY_RECOURSE_CLAUSE
    // ("confirm the proxy forwards the Authorization header") immediately
    // after asserting "Your credentials were accepted" -- self-contradictory,
    // since a stripped header produces a 401, never a 403. The 401 branches
    // keep that clause unchanged; only the 403 branch's own recourse changes.
    // -------------------------------------------------------------------------

    @Test
    fun `NetworkAuthRejected with httpCode 403 never carries the header-forwarding recourse -- self-contradicts its own accepted-credentials fact`() {
        val reason403 = ProbeFailureReason.NetworkAuthRejected(
            cause = NetworkInputStream.StreamAuthRejectedException(
                "Authentication rejected at open after one refresh and retry (HTTP 403)",
                httpCode = 403,
            ),
            httpCode = 403,
        )
        val copy = reason403.userVisibleCopy()

        assertFalse(
            "the 403 branch must never tell the listener to confirm header forwarding -- " +
                "a stripped Authorization header produces a 401, never a 403, so this " +
                "recourse contradicts the same sentence's own 'credentials were accepted' fact",
            copy.contains("confirm the proxy forwards the Authorization header"),
        )
        assertTrue(
            "the 403 branch must name its OWN accurate recourse -- a WAF or reverse-proxy " +
                "access rule, not header-stripping -- got: $copy",
            copy.contains("reverse-proxy access rule"),
        )
        assertTrue(
            "the 403 branch must still name the permission/sharing-settings recourse",
            copy.contains("sharing or permission settings"),
        )
    }

    @Test
    fun `NetworkAuthRejected with httpCode 401 keeps the header-forwarding recourse unchanged`() {
        val reason401 = ProbeFailureReason.NetworkAuthRejected(
            cause = NetworkInputStream.StreamAuthRejectedException(
                "Authentication rejected at open after one refresh and retry (HTTP 401)",
                httpCode = 401,
            ),
            httpCode = 401,
        )
        assertTrue(
            "the 401 branch's REVERSE_PROXY_RECOURSE_CLAUSE must be unchanged by the 403 cure",
            reason401.userVisibleCopy().contains("confirm the proxy forwards the Authorization header"),
        )
    }

    @Test
    fun `NetworkAuthRejected defaults httpCode to 401 -- byte-identical pre-Cure-2 copy for existing call sites`() {
        val reason = ProbeFailureReason.NetworkAuthRejected(
            cause = NetworkInputStream.StreamAuthRejectedException("x"),
        )
        assertEquals(401, reason.httpCode)
        assertTrue(reason.userVisibleCopy().startsWith("The server declined this stream's authentication."))
    }

    @Test
    fun `probeFailureReasonForAuthRejected threads httpCode from the typed StreamOpenOutcome -- CURE-WAVE-1 Cure 1`() {
        val cause = NetworkInputStream.StreamAuthRejectedException(
            "Authentication rejected at open after one refresh and retry (HTTP 403)",
            httpCode = 403,
        )
        val outcome = com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.AuthRejected(
            httpCode = 403,
            cause = cause,
        )
        val reason = probeFailureReasonForAuthRejected(outcome)
        assertEquals(403, reason.httpCode)
        assertTrue(reason.userVisibleCopy().startsWith("The server refused access to this stream."))
    }

    @Test
    fun `probeFailureReasonForNetworkError classifies StreamAuthRejectedException as NetworkAuthRejected, not NetworkError`() {
        val cause = NetworkInputStream.StreamAuthRejectedException("Authentication rejected at byte 0")
        val reason = probeFailureReasonForNetworkError(cause)
        assertTrue(
            "a StreamAuthRejectedException cause must classify as NetworkAuthRejected " +
                "(WS-I4 auth fact), got $reason",
            reason is ProbeFailureReason.NetworkAuthRejected,
        )
    }

    // -------------------------------------------------------------------------
    // CURE-WAVE-1 Cure 4 (Ergonomicus) — isAuthRejectionFact classifier, the
    // predicate QueueEventBridge's rejection-ladder halt-message consults.
    // -------------------------------------------------------------------------

    @Test
    fun `isAuthRejectionFact is true for NetworkAuthRejected, NetworkAuthRequired, and 401 NetworkOpenFailed`() {
        assertTrue(
            ProbeFailureReason.NetworkAuthRejected(cause = RuntimeException("x")).isAuthRejectionFact(),
        )
        assertTrue(ProbeFailureReason.NetworkAuthRequired(realm = null).isAuthRejectionFact())
        assertTrue(
            ProbeFailureReason.NetworkOpenFailed(httpCode = 401, message = "x").isAuthRejectionFact(),
        )
    }

    @Test
    fun `isAuthRejectionFact is false for a 403 NetworkOpenFailed and every non-auth reason`() {
        assertFalse(
            "a credential-less 403 (no CredentialProvider resolved) is a permission " +
                "refusal this classifier does not cover -- only the 401 registry-miss " +
                "cohort is, per this predicate's own KDoc",
            ProbeFailureReason.NetworkOpenFailed(httpCode = 403, message = "x").isAuthRejectionFact(),
        )
        assertFalse(ProbeFailureReason.NetworkError(cause = RuntimeException("x")).isAuthRejectionFact())
        assertFalse(ProbeFailureReason.LocalCodecError(message = "x").isAuthRejectionFact())
    }

    @Test
    fun `probeFailureReasonForNetworkError leaves every other cause as plain NetworkError -- NT-I5`() {
        val cause = java.io.IOException("connection reset")
        val reason = probeFailureReasonForNetworkError(cause)
        assertTrue(
            "a non-auth cause must classify byte-identically to before this cure, got $reason",
            reason is ProbeFailureReason.NetworkError,
        )
    }

    // -------------------------------------------------------------------------
    // NetworkCodecError
    // -------------------------------------------------------------------------

    @Test
    fun `NetworkCodecError returns locked copy`() {
        val reason = ProbeFailureReason.NetworkCodecError(message = "decoder failed")
        assertEquals("Stream opened but couldn't be decoded.", reason.userVisibleCopy())
    }

    @Test
    fun `NetworkCodecError returns non-empty string`() {
        val reason = ProbeFailureReason.NetworkCodecError(message = "x")
        assertFalse(reason.userVisibleCopy().isEmpty())
    }

    // -------------------------------------------------------------------------
    // TranscodingRejected
    // -------------------------------------------------------------------------

    @Test
    fun `TranscodingRejected returns locked teaching copy with advertised and observed interpolated`() {
        val reason = ProbeFailureReason.TranscodingRejected(
            advertised = "audio/flac",
            observed = "audio/mpeg",
        )
        // Refusal is ABSOLUTE — Wide-tier opt-in repealed by Regent amendment 2026-08-24
        // (Risen Wire Gate 5). Teaching register per Rite of the Unbrokered Byte Gate C
        // (campaign doc §1.6): the SERVER is named as the transformer, the refusal is
        // stated as fidelity truth, what WOULD play is named (a raw-serving source or a
        // local copy), and the evidence appears in plain words — no quoted key='value'
        // pairs, no code vocabulary. Standalone leading sentence for the collapsed
        // bubble line and no third-party product names on glass (Gate 5 cures) both
        // survive the rewrite. Cure wave W-C3 (Regent ruling 2026-09-01): the in-app
        // self-name is "The Engine", never "Vox".
        assertEquals(
            "This server is converting the stream. It advertised audio/flac but is " +
                "sending audio/mpeg. The Engine will not play a converted stream — the " +
                "bits arriving would no longer be the bits in the file. The track would " +
                "play from a source serving the original bytes — many servers can " +
                "disable their conversion option, often named transcoding — or from a " +
                "local copy of the file.",
            reason.userVisibleCopy(),
        )
    }

    @Test
    fun `TranscodingRejected copy obeys the ratified law -- server named, Engine self-name, no Vox, no quoted values`() {
        val copy = ProbeFailureReason.TranscodingRejected(
            advertised = "audio/flac",
            observed = "audio/mpeg",
        ).userVisibleCopy()
        assertTrue("Copy must name the SERVER as the transformer", copy.contains("server", ignoreCase = true))
        assertTrue("Self-name is 'The Engine' (Regent ruling 2026-09-01)", copy.contains("The Engine"))
        assertFalse("'Vox' never appears in in-app copy (Regent ruling 2026-09-01)", copy.contains("Vox"))
        assertFalse("Evidence reads as plain words, never quoted values (§1.6)", copy.contains("'audio/flac'"))
        assertFalse("Evidence reads as plain words, never quoted values (§1.6)", copy.contains("'audio/mpeg'"))
    }

    @Test
    fun `TranscodingRejected copy names the server-side cure and carries no opt-in language`() {
        val copy = ProbeFailureReason.TranscodingRejected(advertised = "a", observed = "b")
            .userVisibleCopy()
        assertTrue("Copy must name the transcoding cure", copy.contains("transcoding"))
        assertFalse("No opt-in affordance survives the repeal", copy.contains("opt in", ignoreCase = true))
        assertFalse("No opt-in affordance survives the repeal", copy.contains("opt-in", ignoreCase = true))
        assertFalse("No allow affordance survives the repeal", copy.contains("allow", ignoreCase = true))
    }

    @Test
    fun `TranscodingRejected returns non-empty string`() {
        val reason = ProbeFailureReason.TranscodingRejected(advertised = "a", observed = "b")
        assertFalse(reason.userVisibleCopy().isEmpty())
    }

    // -------------------------------------------------------------------------
    // TranscodingRejected — catalogMismatch (numeric leg, W-C3 Regent ruling
    // 2026-09-01: symmetric witness, truthful copy)
    // -------------------------------------------------------------------------

    @Test
    fun `catalogMismatch TranscodingRejected returns locked attestation-mismatch copy`() {
        val reason = ProbeFailureReason.TranscodingRejected(
            advertised = "24-bit/96000Hz",
            observed = "16-bit/44100Hz",
            catalogMismatch = true,
        )
        // The numeric contradiction witness stays SYMMETRIC (any inequality refuses),
        // but the copy states a catalog/delivery MISMATCH without asserting the server
        // converted — a stale catalog entry produces identical numeric evidence.
        assertEquals(
            "The stream delivered does not match what the server's catalog declares for it. " +
                "The catalog declares 24-bit/96000Hz; the delivered stream is 16-bit/44100Hz. " +
                "The Engine will not play a stream whose delivery contradicts its " +
                "declaration. A rescan of the server's library, a source serving the " +
                "original bytes, or a local copy of the file would play.",
            reason.userVisibleCopy(),
        )
    }

    @Test
    fun `catalogMismatch copy obeys the law -- catalog named, no conversion assertion, Engine self-name, no Vox, no quoted values`() {
        val copy = ProbeFailureReason.TranscodingRejected(
            advertised = "24-bit/96000Hz",
            observed = "16-bit/44100Hz",
            catalogMismatch = true,
        ).userVisibleCopy()
        assertTrue("Copy must name the server's catalog", copy.contains("catalog"))
        assertFalse(
            "Numeric leg must NOT assert the server converted (Regent ruling 2026-09-01)",
            copy.contains("convert", ignoreCase = true),
        )
        assertTrue("Self-name is 'The Engine'", copy.contains("The Engine"))
        assertFalse("'Vox' never appears in in-app copy", copy.contains("Vox"))
        assertFalse("Evidence in plain words, never quoted values", copy.contains("'24-bit/96000Hz'"))
    }

    @Test
    fun `catalogMismatch copy leading sentence stands alone for the collapsed bubble line`() {
        val copy = ProbeFailureReason.TranscodingRejected(
            advertised = "a", observed = "b", catalogMismatch = true,
        ).userVisibleCopy()
        assertTrue(
            "Leading sentence must be the standalone collapsed-bubble line",
            copy.startsWith("The stream delivered does not match what the server's catalog declares for it. "),
        )
    }

    @Test
    fun `catalogMismatch displayMessage states the mismatch without asserting conversion`() {
        val msg = ProbeFailureReason.TranscodingRejected(
            advertised = "24-bit/96000Hz",
            observed = "16-bit/44100Hz",
            catalogMismatch = true,
        ).displayMessage()
        assertTrue(msg.contains("catalog"))
        assertFalse(msg.contains("convert", ignoreCase = true))
        assertFalse(msg.contains("Vox"))
    }

    @Test
    fun `conversion-framed displayMessage keeps the conversion truth and the Engine self-name`() {
        val msg = ProbeFailureReason.TranscodingRejected(
            advertised = "audio/flac",
            observed = "flac",
        ).displayMessage()
        assertTrue("Codec/MIME leg keeps conversion framing", msg.contains("converted the stream"))
        assertTrue(msg.contains("The Engine"))
        assertFalse(msg.contains("Vox"))
    }

    // -------------------------------------------------------------------------
    // UnsupportedContainerVariant
    // -------------------------------------------------------------------------

    @Test
    fun `UnsupportedContainerVariant returns the variant message`() {
        val variantMsg = "DST-compressed DFF not supported"
        val reason = ProbeFailureReason.UnsupportedContainerVariant(message = variantMsg)
        assertEquals(variantMsg, reason.userVisibleCopy())
    }

    @Test
    fun `UnsupportedContainerVariant returns non-empty string`() {
        val reason = ProbeFailureReason.UnsupportedContainerVariant(message = "some variant")
        assertFalse(reason.userVisibleCopy().isEmpty())
    }

    // -------------------------------------------------------------------------
    // SSRF constant integrity check
    // -------------------------------------------------------------------------

    @Test
    fun `SsrfGuardInterceptor REFUSAL_MESSAGE constant matches expected literal`() {
        // Verify the constant has not drifted from the locked value (Gate 1D).
        assertEquals(
            "Blocked by Vox SSRF guard — host not LAN-routable",
            SsrfGuardInterceptor.REFUSAL_MESSAGE,
        )
    }

    // -------------------------------------------------------------------------
    // collapsedSummaryLine — Unbrokered Byte Gate C cure wave W-C7
    // (Linguistica re-verify P1: the collapsed bubble line is the copy's
    // standalone leading sentence, never the full multi-sentence copy
    // truncated mid-sentence.)
    // -------------------------------------------------------------------------

    @Test
    fun `collapsedSummaryLine yields standalone leading sentence for conversion refusal`() {
        val reason = ProbeFailureReason.TranscodingRejected(
            advertised = "audio/flac",
            observed = "audio/mpeg",
        )
        assertEquals("This server is converting the stream.", reason.collapsedSummaryLine())
    }

    @Test
    fun `collapsedSummaryLine yields standalone leading sentence for catalog-mismatch refusal`() {
        val reason = ProbeFailureReason.TranscodingRejected(
            advertised = "24-bit/96000Hz",
            observed = "16-bit/44100Hz",
            catalogMismatch = true,
        )
        assertEquals(
            "The stream delivered does not match what the server's catalog declares for it.",
            reason.collapsedSummaryLine(),
        )
    }

    @Test
    fun `collapsedSummaryLine yields standalone leading sentence for compressed-DSD refusal`() {
        val reason = ProbeFailureReason.UnsupportedContainerVariant(
            message = "Compressed DSD (DST) over a network stream is not supported — the " +
                "native decoder requires a local file. A local copy of the file would play.",
        )
        assertEquals(
            "Compressed DSD (DST) over a network stream is not supported — the " +
                "native decoder requires a local file.",
            reason.collapsedSummaryLine(),
        )
    }

    @Test
    fun `collapsedSummaryLine passes a single-sentence copy through whole`() {
        val reason = ProbeFailureReason.LocalCodecError("any message")
        assertEquals("Couldn't decode this track.", reason.collapsedSummaryLine())
    }
}
