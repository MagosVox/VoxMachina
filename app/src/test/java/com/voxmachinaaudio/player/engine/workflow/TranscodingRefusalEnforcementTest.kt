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

import com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Headers.Companion.headersOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.InvocationTargetException

/**
 * Path-level pin of the ABSOLUTE transcoding refusal — Risen Wire Gate 5
 * (Regent amendment 2026-08-24: the Campaign II per-server Wide-tier opt-in is
 * REPEALED; transcoded network streams are refused exactly as downloads are,
 * WL-30-ter parity).
 *
 * These tests construct the real [AndroidPlaybackSourceResolver] and drive the real
 * [AndroidPlaybackSourceResolver.openNetworkPipeline] Step 5 refusal against a
 * [MockWebServer] whose `Content-Type` contradicts the advertised DIDL MIME:
 *
 * - A [TranscodingVerdict.Transcoded] verdict throws [NetworkPipelineOpenException]
 *   carrying [ProbeFailureReason.TranscodingRejected] REGARDLESS of any prior state —
 *   pinned with and without a [sourceServerId] (the key a fielded install's former
 *   opt-in would have been recorded under; no store exists to consult).
 * - The typed reason feeds the E15 error path: `userVisibleCopy()` carries the
 *   teaching copy (server-side cure), and the bubble routing itself is pinned by
 *   [TypedReasonFlowTest] / [PlaybackCoordinatorFoldTest] (NowPlaying bubble path
 *   unchanged — no dialog, no Allow affordance).
 * - An Unverifiable verdict (advertised MIME absent) is NOT refused as transcoding:
 *   the open proceeds past Step 5 and terminates at the NEXT failure class
 *   ([ProbeFailureReason.LocalCodecError] — the plain test Application carries no
 *   network module), positive proof the refusal gate did not fire.
 *
 * - Section E (Rite of the Doubted Tongue, G2B) is the exception: it drives the resolver's
 *   private decode-truth ladder by reflection, because the open path cannot reach that ladder
 *   in a JVM test (Step 6 needs the native decoder). It pins the decoded-DSD refusal.
 *
 * Real-resolver Robolectric idiom (previously shared with the WiFi-only
 * enforcement tests, excised with the WiFi-only toggle — Regent ruling
 * 2026-08-25, Risen Wire).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class TranscodingRefusalEnforcementTest {

    private lateinit var server: MockWebServer

    private val context: android.content.Context
        get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun resolver() = AndroidPlaybackSourceResolver(context)

    private fun enqueueTranscodedResponse(observedContentType: String) {
        server.enqueue(
            MockResponse(
                code = 200,
                headers = headersOf("Content-Type", observedContentType),
                body = "not-flac-bytes",
            )
        )
    }

    private fun openExpectingFailure(
        advertisedMimeType: String?,
        sourceServerId: String?,
    ): NetworkPipelineOpenException {
        try {
            resolver().openNetworkPipeline(
                uriString = server.url("/track.flac").toString(),
                advertisedMimeType = advertisedMimeType,
                displayName = "track.flac",
                sourceServerId = sourceServerId,
            )
        } catch (e: NetworkPipelineOpenException) {
            return e
        }
        fail("Expected NetworkPipelineOpenException, but openNetworkPipeline returned")
        throw AssertionError("unreachable")
    }

    // ========================================================================
    // A. Transcoded verdict refuses absolutely — typed reason, no state consulted
    // ========================================================================

    @Test
    fun `Transcoded verdict with sourceServerId refuses with typed TranscodingRejected`() {
        enqueueTranscodedResponse("audio/mpeg")

        // A fielded install's former opt-in would have been keyed on this UUID —
        // no store exists to consult; the refusal must fire regardless.
        val e = openExpectingFailure(
            advertisedMimeType = "audio/flac",
            sourceServerId = "uuid-formerly-opted-in-server",
        )

        val reason = e.reason
        assertTrue(
            "Expected TranscodingRejected, got $reason",
            reason is ProbeFailureReason.TranscodingRejected,
        )
        reason as ProbeFailureReason.TranscodingRejected
        assertEquals("audio/flac", reason.advertised)
        assertEquals("audio/mpeg", reason.observed)
    }

    @Test
    fun `Transcoded verdict without sourceServerId refuses identically`() {
        enqueueTranscodedResponse("audio/mpeg")

        val e = openExpectingFailure(advertisedMimeType = "audio/flac", sourceServerId = null)

        assertTrue(
            "Refusal must not depend on server identity — got ${e.reason}",
            e.reason is ProbeFailureReason.TranscodingRejected,
        )
    }

    // ========================================================================
    // B. The typed reason feeds the E15 surface with the teaching copy
    // ========================================================================

    @Test
    fun `refusal reason surfaces the teaching copy on the E15 path`() {
        enqueueTranscodedResponse("audio/mpeg")

        val e = openExpectingFailure(
            advertisedMimeType = "audio/flac",
            sourceServerId = "uuid-any",
        )

        val copy = (e.reason as ProbeFailureReason.TranscodingRejected).userVisibleCopy()
        // Unbrokered Byte Gate C §1.6: evidence in plain words — no quotes around values.
        assertTrue("Copy must name both MIMEs", copy.contains("audio/flac") && copy.contains("audio/mpeg"))
        assertFalse("Evidence reads as plain words, never quoted values (§1.6)", copy.contains("'audio/flac'"))
        assertTrue("Copy must teach the server-side cure", copy.contains("transcoding"))
        assertTrue("Copy must name the SERVER as the transformer", copy.contains("server", ignoreCase = true))
        // Cure wave W-C3 (Regent ruling 2026-09-01): the in-app self-name is
        // "The Engine", never "Vox".
        assertTrue("Self-name is 'The Engine'", copy.contains("The Engine"))
        assertFalse("'Vox' never appears in in-app copy", copy.contains("Vox"))
        assertFalse("No opt-in affordance survives the repeal", copy.contains("opt in", ignoreCase = true))
        assertFalse("No opt-in affordance survives the repeal", copy.contains("opt-in", ignoreCase = true))
    }

    // ========================================================================
    // C. Unverifiable proceeds — the refusal gate is Transcoded-only
    //    (download parity: NetworkDownloadStream also passes Unverifiable through)
    // ========================================================================

    @Test
    fun `Unverifiable verdict passes the refusal gate and terminates at the next failure class`() {
        enqueueTranscodedResponse("audio/mpeg")

        // advertised = null → TranscodingVerdict.Unverifiable. The plain test
        // Application is not a VoxMachinaApplication, so Step 6 throws LocalCodecError —
        // a class Step 5 can never emit: positive proof the refusal did not fire.
        val e = openExpectingFailure(advertisedMimeType = null, sourceServerId = null)

        assertTrue(
            "Unverifiable must pass Step 5 (got ${e.reason})",
            e.reason is ProbeFailureReason.LocalCodecError,
        )
        assertFalse(
            "Unverifiable must never surface as TranscodingRejected",
            e.reason is ProbeFailureReason.TranscodingRejected,
        )
        assertEquals("Request must have reached the server", 1, server.requestCount)
    }

    // ========================================================================
    // D. Octet-stream observed = evidence ERASED, not conversion — Step 3-bis
    //    folds it into the Unverifiable cohort (H3 carve, download parity;
    //    honors the E16 surface's "Streaming is unaffected" promise)
    // ========================================================================

    @Test
    fun `octet-stream observed against a specific advertised MIME passes the refusal gate`() {
        enqueueTranscodedResponse("application/octet-stream")

        // advertised audio/flac vs observed octet-stream is a raw Transcoded verdict,
        // but the routing-site carve (Step 3-bis) reclassifies it Unverifiable: the
        // server erased the MIME evidence rather than declaring a conversion. Same
        // terminal-class proof as test C — LocalCodecError is unreachable from Step 5.
        val e = openExpectingFailure(advertisedMimeType = "audio/flac", sourceServerId = null)

        assertTrue(
            "Octet-stream observed must pass Step 5 as Unverifiable (got ${e.reason})",
            e.reason is ProbeFailureReason.LocalCodecError,
        )
        assertFalse(
            "Octet-stream observed must never surface as TranscodingRejected",
            e.reason is ProbeFailureReason.TranscodingRejected,
        )
    }

    @Test
    fun `octet-stream carve is exact — a parameterized octet-stream still passes, a real codec mismatch still refuses`() {
        // Parameterized octet-stream normalizes into the carve.
        enqueueTranscodedResponse("application/octet-stream; charset=binary")
        val carved = openExpectingFailure(advertisedMimeType = "audio/flac", sourceServerId = null)
        assertTrue(
            "Parameterized octet-stream must normalize into the carve (got ${carved.reason})",
            carved.reason is ProbeFailureReason.LocalCodecError,
        )

        // A genuine codec mismatch is untouched by the carve — absolute refusal holds.
        enqueueTranscodedResponse("audio/wav")
        val refused = openExpectingFailure(advertisedMimeType = "audio/flac", sourceServerId = null)
        assertTrue(
            "A real conversion claim must still refuse (got ${refused.reason})",
            refused.reason is ProbeFailureReason.TranscodingRejected,
        )
    }

    // ========================================================================
    // E. Rite of the Doubted Tongue, G2B - the decoded-DSD backstop (Step 6-bis-D).
    //    openNetworkPipeline cannot reach the decode-truth ladder in a JVM test (Step 6
    //    needs the native decoder), so these drive the private ladder helper by reflection
    //    - the same idiom AndroidPlaybackSourceResolverRangeWitnessSinkTest uses for its
    //    private helper - with the decoded codec name as the controlled variable.
    // ========================================================================

    private class LadderOutcome(val refusal: NetworkPipelineOpenException?, val sourceClosed: Boolean)

    private fun runDecodeTruthLadder(
        decodedCodec: String,
        advertisedMimeType: String?,
        verdict: TranscodingVerdict,
    ): LadderOutcome {
        val method = AndroidPlaybackSourceResolver::class.java.declaredMethods
            .single { it.name == "assembleNetworkDecodeTruth" }
        method.isAccessible = true
        var closed = false
        val closeOnRefusal: () -> Unit = { closed = true }
        try {
            method.invoke(
                resolver(),
                decodedCodec,   // codecName
                16,             // decodedBitDepth
                44_100,         // decodedSampleRateHz
                2,              // channelCount
                false,          // rangeUnsupported
                advertisedMimeType,
                null,           // advertisedBitDepth
                null,           // advertisedSamplingRate
                null,           // observedContentType
                verdict,
                "track",        // displayName
                null,           // publisher
                closeOnRefusal,
            )
        } catch (e: InvocationTargetException) {
            val cause = e.targetException
            if (cause is NetworkPipelineOpenException) return LadderOutcome(cause, closed)
            throw cause
        }
        return LadderOutcome(null, closed)
    }

    private fun assertRefusedAsUndeclaredDsd(outcome: LadderOutcome) {
        val reason = outcome.refusal?.reason
        assertTrue(
            "A decoded DSD codec must be refused as an unsupported container, got $reason",
            reason is ProbeFailureReason.UnsupportedContainerVariant,
        )
        assertEquals(
            AndroidPlaybackSourceResolver.DSD_DECODED_REFUSED_COPY,
            (reason as ProbeFailureReason.UnsupportedContainerVariant).message,
        )
        assertTrue("The refused source must be closed", outcome.sourceClosed)
    }

    /**
     * TA1 (what tested): Runs the network decode-truth ladder with decoded codec `dsd_lsbf`, no
     *   advertised MIME, and an Unverifiable verdict; asserts it throws a pipeline-open refusal
     *   whose reason is an unsupported-container reason carrying the decoded-DSD refusal copy,
     *   and that the source was closed.
     *
     * TA2 (user-observable): A network stream the Engine could not recognise as DSD, with no
     *   declared format, is never decoded to PCM and played: the listener sees an error card
     *   saying the stream is DSD and was not played, instead of hearing a silently converted
     *   stream.
     *
     * TA3 (semantics): Preserves Charter section XI.1 (a DSD decode is a conversion in fact;
     *   witness before any fidelity claim) and Rite of the Doubted Tongue INV-DT-7 (a
     *   decoded `dsd_*`/`dst` codec is refused loud; the backstop is independent of the advertised MIME); reason type per S-R10.
     */
    @Test
    fun `decoded DSD codec with no advertised format is refused as undeclared DSD`() {
        assertRefusedAsUndeclaredDsd(
            runDecodeTruthLadder("dsd_lsbf", advertisedMimeType = null, verdict = TranscodingVerdict.Unverifiable),
        )
    }

    /**
     * TA1 (what tested): Runs the ladder with decoded codec `dst`, advertised `audio/flac`, and a
     *   Clean verdict; asserts the same unsupported-container refusal.
     *
     * TA2 (user-observable): A DST-compressed DSD file mislabelled as FLAC by a server, with
     *   nothing else amiss in the response, is not decoded to PCM: the listener gets the
     *   not-played card, never a quiet conversion.
     *
     * TA3 (semantics): Preserves Charter section XI.1 and INV-DT-7: the backstop is independent
     *   of the transcode verdict and of the advertised-MIME gate, and covers `dst`; reason type
     *   per S-R10.
     */
    @Test
    fun `decoded DST codec is refused even when advertised as FLAC with a Clean verdict`() {
        assertRefusedAsUndeclaredDsd(
            runDecodeTruthLadder("dst", advertisedMimeType = "audio/flac", verdict = TranscodingVerdict.Clean),
        )
    }

    /**
     * TA1 (what tested): Runs the ladder with decoded codec `dsd_msbf_planar`, advertised
     *   `audio/dsf` (so the codec-identity comparator finds NO contradiction), Clean verdict;
     *   asserts the refusal is the unsupported-container reason and NOT a transcoding-rejected
     *   reason.
     *
     * TA2 (user-observable): Even a DSD stream correctly labelled as DSD, if it reaches a
     *   decoder that would convert it to PCM, is stopped with an honest not-played card; the
     *   listener is not told that the server converted anything, because nothing says it did.
     *
     * TA3 (semantics): Preserves Charter section XI.1 and ruling S-R10: the decoded-DSD arm, not
     *   the contradiction arm, refuses a consistent label, and its copy never asserts an
     *   unwitnessed server conversion.
     */
    @Test
    fun `decoded DSD codec matching an advertised DSD label is refused by the backstop not the contradiction arm`() {
        val outcome = runDecodeTruthLadder(
            "dsd_msbf_planar",
            advertisedMimeType = "audio/dsf",
            verdict = TranscodingVerdict.Clean,
        )
        assertRefusedAsUndeclaredDsd(outcome)
        assertFalse(
            "The refusal must not claim the server converted the stream",
            outcome.refusal!!.reason is ProbeFailureReason.TranscodingRejected,
        )
    }

    /**
     * TA1 (what tested): Runs the ladder with decoded codec `flac` and no advertised MIME;
     *   asserts no refusal is thrown and the source is not closed.
     *
     * TA2 (user-observable): An ordinary FLAC stream with no declared format still plays: the
     *   Engine never turns away a stream that is not DSD.
     *
     * TA3 (semantics): Preserves the conservative-by-construction posture of the decode-truth
     *   ladder (absence of evidence is not evidence of DSD) and INV-DT-7's precision: the
     *   backstop is keyed on the decoded codec alone.
     */
    @Test
    fun `decoded FLAC codec with no advertised format passes the DSD backstop`() {
        val outcome = runDecodeTruthLadder("flac", advertisedMimeType = null, verdict = TranscodingVerdict.Unverifiable)
        assertEquals("A non-DSD decode must pass the backstop", null, outcome.refusal)
        assertFalse("A passing decode must not be closed", outcome.sourceClosed)
    }

    /**
     * TA1 (what tested): Reads the decoded-DSD refusal copy and its leading sentence; asserts the
     *   typed reason's listener copy is the message verbatim, the copy names "The Engine", never
     *   says "Vox" or "bit-exact", never asserts a server conversion, and that the leading
     *   sentence stands alone as a complete statement that the track was not played.
     *
     * TA2 (user-observable): The collapsed error card reads "This track proved to be DSD only
     *   once a decoder opened it, so it was not played." and the expanded card adds why; neither
     *   blames the server, the phone, or the DAC, and neither shows technical file-format terms.
     *
     * TA3 (semantics): Preserves rulings S-R10 (copy lane-neutral, teaching register, no
     *   unwitnessed claim), S-R12 (the leading sentence as reviewed at the G2B Veritas), S-R13 (the
     *   lane-neutral noun "track", Rite of the Doubted Tongue G3-M), and the Gate 5
     *   collapsed-bubble law (the leading sentence stands alone).
     */
    @Test
    fun `decoded DSD refusal copy is truthful and its leading sentence stands alone`() {
        val copy = AndroidPlaybackSourceResolver.DSD_DECODED_REFUSED_COPY
        val reason = ProbeFailureReason.UnsupportedContainerVariant(copy)
        assertEquals(copy, reason.userVisibleCopy())
        assertTrue("Self-name is 'The Engine'", copy.contains("The Engine"))
        assertFalse("'Vox' never appears in in-app copy", copy.contains("Vox"))
        assertFalse("Never 'bit-exact'", copy.contains("bit-exact", ignoreCase = true))
        assertFalse("Never claims the server converted the stream", copy.contains("server", ignoreCase = true))
        assertEquals(
            "This track proved to be DSD only once a decoder opened it, so it was not played.",
            collapsedLeadingSentence(copy),
        )
        for (banned in listOf("FFmpeg", "parser", "DSF", "DFF", "magic", "chunk", "E15", "Malformed")) {
            assertFalse("copy must carry no internal noun '$banned'", copy.contains(banned))
        }
    }
}
