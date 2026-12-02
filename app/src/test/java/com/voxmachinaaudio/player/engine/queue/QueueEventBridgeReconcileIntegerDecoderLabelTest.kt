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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.diagnostics.StreamChartaTags
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.SampleEncoding
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicLong

/**
 * Rite of the Sightless Decoder, Gate 2 §11.1 cure wave — the T14/drain-swap gapless-
 * boundary mislabel cure. Five-seat Veritas returned two convergent P0s: the §11.1
 * mislabel cure was wired ONLY into the cold-build `StartTrack` path, never into T14
 * ImmediateCutSwap or the drain-swap arm, both of which publish
 * [PrewarmController.PipelineBuildResult.sourceMetadata] — the FLOAT PROBE's
 * [SourceMetadata] — directly, ignoring the ACTUAL decoder that produced the bytes.
 *
 * Pins [QueueEventBridge.reconcileIntegerDecoderLabel] (the shared cure helper) and
 * [QueueEventBridge.applyBoundaryTransition] (the drain-swap Phase B publish site that
 * now calls it). The T14 ImmediateCutSwap publish sites live inside a deeply-nested
 * inline coroutine lambda with no standalone entry point — the constraint
 * [HeardLevelBoundaryTest] also documents for the T14 post-ack sequence — so the T14
 * wiring is pinned structurally (source-scan) below, the same tier that file uses for
 * its T14 hook.
 *
 * **Coda of the Even Interval, F5 (attestation refresh).** Wide Measure appended `wideOutputTargetSnapshot` to the payload builders and gave the bridge two
 * constructor-default fields an `Unsafe` shell never receives. Repair, shell and reflection only: shell via ModulatedBuilderHarness.wideAutoShell() plus getActiveFidelityPolicy = BIT_PERFECT (applyBoundaryTransition now reads the policy first). Every assertion is unchanged.
 * TA1/TA2/TA3 of each test below stand as written; the TA3 declared fake is the allocated shell, which carries NO Wide target (AUTO)
 * and exercises none: Wide-target behaviour stays covered by Wide Measure's own tests.
 */
class QueueEventBridgeReconcileIntegerDecoderLabelTest {

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private fun bareBridge(): QueueEventBridge =
        ModulatedBuilderHarness.wideAutoShell()

    private fun setField(bridge: QueueEventBridge, name: String, value: Any?) {
        val f = QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }
        f.set(bridge, value)
    }

    // ─── reconcileIntegerDecoderLabel — the shared cure helper ─────────────────────

    private val reconcileMethod: Method by lazy {
        QueueEventBridge::class.java.getDeclaredMethod(
            "reconcileIntegerDecoderLabel",
            SourceMetadata::class.java,
            DecoderPath::class.java,
        ).also { it.isAccessible = true }
    }

    private fun reconcile(meta: SourceMetadata, actualDecoderPath: DecoderPath?): SourceMetadata =
        reconcileMethod.invoke(bareBridge(), meta, actualDecoderPath) as SourceMetadata

    private fun flacProbeMeta() = SourceMetadata(
        codec = "FLAC",
        codecClass = CodecClass.LOSSLESS,
        sampleRateHz = 96_000,
        bitDepth = 24,
        channelCount = 2,
        durationMs = 12_000L,
        decoderPath = DecoderPath.SOFTWARE_FLAC,
        bitrateKbps = null,
        streamTags = StreamChartaTags(title = "Track", artist = "Artist", album = "Album", year = 2024),
        sourceIdentifier = "Server / Track",
    )

    /**
     * TA1: [actualDecoderPath] `null` — the majority-case call (float payloads,
     *   local-file integer payloads, DSD payloads per BD-I5) returns [meta] unchanged.
     * TA2: no divergence to observe — every existing non-HTTP-integer-bypass session
     *   publishes the SAME [SourceMetadata] reference it always has; zero behavior
     *   change.
     * TA3: BD-I5 — the reconcile is a strict no-op on the local lane.
     */
    @Test
    fun `null actualDecoderPath returns meta unchanged (BD-I5)`() {
        val meta = flacProbeMeta()
        val result = reconcile(meta, null)
        assertSame("null actualDecoderPath must return the SAME instance (strict no-op)", meta, result)
    }

    /**
     * TA1: [actualDecoderPath] already equal to `meta.decoderPath` (non-divergent HTTP
     *   session — libFLAC probed AND libFLAC actually built the integer source) returns
     *   [meta] unchanged.
     * TA2: the overwhelming majority of network FLAC sessions never diverge; this pins
     *   that the reconcile does not needlessly rebuild (and potentially drop a field)
     *   on the non-divergent path.
     * TA3: BD-I5 — non-divergent HTTP sessions are also a no-op.
     */
    @Test
    fun `actualDecoderPath equal to meta decoderPath returns meta unchanged`() {
        val meta = flacProbeMeta()
        val result = reconcile(meta, DecoderPath.SOFTWARE_FLAC)
        assertSame("agreeing actualDecoderPath must return the SAME instance (strict no-op)", meta, result)
    }

    /**
     * TA1: a divergent [actualDecoderPath] (`SOFTWARE_FFMPEG`) against a FLAC-probe
     *   [meta] (`SOFTWARE_FLAC`, the BD-I4 fallback case: libFLAC's own connection
     *   probed successfully but the separate integer-lane connection fell back to
     *   ffmpeg) rebuilds the label so `decoderPath` AND the codec string read
     *   ffmpeg's, while every numeric/witness field is preserved verbatim from [meta].
     * TA2: the Pipeline Card renders "ffmpeg" — not "libFLAC" — when ffmpeg actually
     *   decoded the bytes reaching the DAC. This is the exact P0 the cure wave closes:
     *   pre-cure, this divergence rendered "libFLAC" while ffmpeg fed the DAC
     *   (Charter §37 / Law I.1 breach).
     * TA3: BD-I1/BD-I2 witness integrity — the codec/decoder attestation always
     *   matches the decoder that actually produced the DAC bytes, never the probe's.
     */
    @Test
    fun `divergent actualDecoderPath SOFTWARE_FFMPEG relabels forFfmpeg preserving numeric and witness fields`() {
        val meta = flacProbeMeta()
        val result = reconcile(meta, DecoderPath.SOFTWARE_FFMPEG)

        assertEquals(DecoderPath.SOFTWARE_FFMPEG, result.decoderPath)
        assertEquals("FLAC", result.codec) // forFfmpeg's codecName param carries meta.codec through
        assertEquals(meta.sampleRateHz, result.sampleRateHz)
        assertEquals(meta.channelCount, result.channelCount)
        assertEquals(meta.bitDepth, result.bitDepth)
        assertEquals(meta.durationMs, result.durationMs)
        assertEquals(meta.replayGain, result.replayGain)
        assertEquals(meta.streamTags, result.streamTags)
        assertEquals(meta.sourceIdentifier, result.sourceIdentifier)
    }

    /**
     * TA1: a divergent SOFTWARE_FFMPEG rebuild of a [meta] carrying `sampleEncoding = FLOAT`
     *   (and, separately, INTEGER) comes out carrying the same value.
     * TA2: the Pipeline Peek keeps its "float"/"int" word after a gapless-boundary relabel.
     * TA3: Rite of the Stated Encoding I-SE-3 (every track carries the witness through a rebuild).
     * Mutation: `sampleEncoding = meta.sampleEncoding` (QueueEventBridge.reconcileIntegerDecoderLabel,
     *   forFfmpeg arm) replaced by `null` fails both assertions.
     */
    @Test
    fun `divergent SOFTWARE_FFMPEG relabel carries the stated sampleEncoding`() {
        val float = flacProbeMeta().copy(sampleEncoding = SampleEncoding.FLOAT)
        assertEquals(SampleEncoding.FLOAT, reconcile(float, DecoderPath.SOFTWARE_FFMPEG).sampleEncoding)
        val int = flacProbeMeta().copy(sampleEncoding = SampleEncoding.INTEGER)
        assertEquals(SampleEncoding.INTEGER, reconcile(int, DecoderPath.SOFTWARE_FFMPEG).sampleEncoding)
    }

    /**
     * TA1: a [meta] with `sampleEncoding = null` rebuilt on the divergent FFmpeg arm stays null.
     * TA2: an unwitnessed track states no encoding word after relabel.
     * TA3: I-SE-1 (null is never defaulted to a value). Mutation: replacing the carried field
     *   with a constant `FLOAT`/`INTEGER` fails this test.
     */
    @Test
    fun `divergent SOFTWARE_FFMPEG relabel keeps a null sampleEncoding null`() {
        assertNull(reconcile(flacProbeMeta(), DecoderPath.SOFTWARE_FFMPEG).sampleEncoding)
    }

    /**
     * TA1: the opposite divergence direction — an ffmpeg-probe [meta] against an
     *   actual libFLAC build — rebuilds via `forFlac`, hardcoding `codec = "FLAC"`
     *   (mirrors `selectPrewarmIntegerMeta`'s existing FLAC-arm shape), preserving
     *   numeric/witness fields.
     * TA2: the Pipeline Card renders "libFLAC" only when libFLAC actually produced
     *   the bytes.
     * TA3: both mislabel directions are closed, not only the one named in the P0.
     */
    @Test
    fun `divergent actualDecoderPath SOFTWARE_FLAC relabels forFlac preserving numeric and witness fields`() {
        val meta = flacProbeMeta().copy(decoderPath = DecoderPath.SOFTWARE_FFMPEG)
        val result = reconcile(meta, DecoderPath.SOFTWARE_FLAC)

        assertEquals(DecoderPath.SOFTWARE_FLAC, result.decoderPath)
        assertEquals("FLAC", result.codec)
        assertEquals(meta.sampleRateHz, result.sampleRateHz)
        assertEquals(meta.channelCount, result.channelCount)
        assertEquals(meta.bitDepth, result.bitDepth)
        assertEquals(meta.durationMs, result.durationMs)
        assertEquals(meta.streamTags, result.streamTags)
        assertEquals(meta.sourceIdentifier, result.sourceIdentifier)
    }

    /**
     * TA1: a divergent [actualDecoderPath] against a [meta] with `bitDepth = null`
     *   (should not occur for a FLAC-eligible integer-bypass meta in practice, but
     *   defensively exercised) returns [meta] unchanged rather than constructing an
     *   invalid label.
     * TA2: no fabricated bit depth is ever published — a defensive no-op is strictly
     *   no worse than pre-cure behavior (never a NEW fabrication).
     * TA3: Law SR5 (never fabricate bit depth) is not violated by this cure.
     */
    @Test
    fun `divergent actualDecoderPath with null meta bitDepth is a defensive no-op`() {
        val meta = flacProbeMeta().copy(bitDepth = null)
        val result = reconcile(meta, DecoderPath.SOFTWARE_FFMPEG)
        assertSame("null bitDepth must not be safely relabelable -- defensive no-op", meta, result)
    }

    /**
     * TA1: [actualDecoderPath] of a DSD variant never triggers reconciliation, even
     *   against a divergent `meta.decoderPath` — DSD is out of this axis entirely
     *   (BD-I5: the reconcile is scoped to the HTTP FLAC-vs-ffmpeg integer-bypass
     *   divergence only).
     * TA2: no DSD session's decoder label is ever touched by this cure.
     * TA3: exhaustive `when` coverage over every [DecoderPath] variant, not merely
     *   the two axis members.
     */
    @Test
    fun `DSD actualDecoderPath variants are never reconciled`() {
        val meta = flacProbeMeta()
        assertSame(meta, reconcile(meta, DecoderPath.DSD_DSF_PARSER))
        assertSame(meta, reconcile(meta, DecoderPath.DSD_DFF_PARSER))
    }

    // ─── applyBoundaryTransition — drain-swap Phase B publish site ─────────────────

    private val applyBoundaryTransitionMethod: Method by lazy {
        QueueEventBridge::class.java.getDeclaredMethod(
            "applyBoundaryTransition", QueueEventBridge.PendingTransition::class.java,
        ).also { it.isAccessible = true }
    }

    private fun request(name: String) = OneFilePlaybackRequest(
        uriString = "http://test/$name",
        displayName = name,
    )

    private fun pendingTransition(
        sourceMetadata: SourceMetadata?,
        decoderPath: DecoderPath?,
    ) = QueueEventBridge.PendingTransition(
        generation = 1L,
        newTrackOffsetFrames = 0L,
        newDurationFrames = 1_000L,
        trackName = "TestTrack",
        request = request("TestTrack"),
        sourceMetadata = sourceMetadata,
        fileDurationMs = null,
        fromTrack = null,
        epoch = 0,
        displayCommands = emptyList(),
        decoderPath = decoderPath,
    )

    /**
     * Minimal drain-swap-publish-capable bridge: every field
     * [QueueEventBridge.applyBoundaryTransition] reads on the code path exercised by
     * these tests (empty [QueueEventBridge.PendingTransition.displayCommands], no
     * active session, no scrobble listener) is injected; everything else stays at
     * the Unsafe-allocated zero value, which this path never touches.
     */
    private fun bridgeForBoundaryPublish(publisher: EngineDiagnosticsPublisher): QueueEventBridge {
        val bridge = bareBridge()
        // Wide Measure made applyBoundaryTransition read the fidelity policy first; a non-WIDE policy takes the branch this suite always took.
        setField(bridge, "getActiveFidelityPolicy", { com.voxmachinaaudio.player.common.FidelityPolicy.BIT_PERFECT })
        setField(bridge, "diagnosticsPublisher", publisher)
        setField(bridge, "queueSessionGeneration", AtomicLong(-1L))
        setField(bridge, "setTrackOffsetFrames", { _: Long -> })
        setField(bridge, "setCurrentTrackDurationFrames", { _: Long -> })
        setField(bridge, "getActiveSession", { null })
        setField(bridge, "getScrobbleListener", { null })
        setField(bridge, "setScrobbleEndedViaTransition", { _: Boolean -> })
        setField(bridge, "setActiveScrobbleMetadata", { _: com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata? -> })
        return bridge
    }

    /**
     * TA1 (what tested): [QueueEventBridge.applyBoundaryTransition] with a
     *   [QueueEventBridge.PendingTransition] carrying a FLAC-probe [SourceMetadata]
     *   (`decoderPath = SOFTWARE_FLAC`) and `decoderPath = SOFTWARE_FFMPEG` (the
     *   BD-I4 fallback divergence) publishes a [SourceMetadata] via
     *   [EngineDiagnosticsPublisher.updateSourceMetadata] whose `decoderPath` is
     *   `SOFTWARE_FFMPEG`, not the probe's `SOFTWARE_FLAC`.
     *
     * TA2 (user-observable): the Pipeline Card, at the exact instant a gapless
     *   drain-swap becomes audible, renders the decoder that ACTUALLY produced the
     *   bytes on the DAC — the P0 this cure wave closes end-to-end through the real
     *   publish call, not merely the extracted helper.
     *
     * TA3 (semantics): Charter §37 / Law I.1 — the Pipeline Card decoder attestation
     *   equals the decoder that produced the bytes on the DAC on the drain-swap arm.
     */
    @Test
    fun `applyBoundaryTransition publishes the reconciled decoder label on a divergent drain-swap`() {
        val publisher = EngineDiagnosticsPublisher()
        val bridge = bridgeForBoundaryPublish(publisher)
        val pending = pendingTransition(
            sourceMetadata = flacProbeMeta(),
            decoderPath = DecoderPath.SOFTWARE_FFMPEG,
        )

        applyBoundaryTransitionMethod.invoke(bridge, pending)

        val published = publisher.diagnostics.value.source
        assertEquals(DecoderPath.SOFTWARE_FFMPEG, published?.decoderPath)
        assertEquals("FLAC", published?.codec)
    }

    /**
     * TA1 (what tested): the SAME call with `decoderPath = null` (float/local/DSD —
     *   BD-I5) publishes [SourceMetadata] unchanged from the probe's own value.
     * TA2 (user-observable): the overwhelming majority of drain-swaps (non-HTTP-
     *   integer-bypass) see zero change in published decoder label from this cure.
     * TA3 (semantics): BD-I5 — strict no-op preserved through the real publish call.
     */
    @Test
    fun `applyBoundaryTransition publishes the probe label unchanged when decoderPath is null (BD-I5)`() {
        val publisher = EngineDiagnosticsPublisher()
        val bridge = bridgeForBoundaryPublish(publisher)
        val meta = flacProbeMeta()
        val pending = pendingTransition(sourceMetadata = meta, decoderPath = null)

        applyBoundaryTransitionMethod.invoke(bridge, pending)

        assertEquals(meta, publisher.diagnostics.value.source)
    }

    /**
     * TA1 (what tested): a `null` [QueueEventBridge.PendingTransition.sourceMetadata]
     *   (should not occur on the integer-bypass arm, but exercised for regression
     *   safety) never calls [EngineDiagnosticsPublisher.updateSourceMetadata] at all
     *   — `source` stays at its constructor default.
     * TA2 (user-observable): no crash, no fabricated metadata published, on a
     *   metadata-less boundary.
     * TA3 (semantics): the `pending.sourceMetadata?.let { ... }` null-safety is
     *   preserved by the cure (the reconcile call is INSIDE the `let`, never
     *   unwrapping a null).
     */
    @Test
    fun `applyBoundaryTransition with null sourceMetadata never publishes`() {
        val publisher = EngineDiagnosticsPublisher()
        val bridge = bridgeForBoundaryPublish(publisher)
        val pending = pendingTransition(sourceMetadata = null, decoderPath = DecoderPath.SOFTWARE_FFMPEG)

        applyBoundaryTransitionMethod.invoke(bridge, pending)

        assertNull(publisher.diagnostics.value.source)
    }

    // ─── T14 ImmediateCutSwap — structural pin (harness-infeasible, see class KDoc) ──

    private fun queueEventBridgeSource(): String {
        val candidates = listOf(
            File("app/src/main/java/com/voxmachinaaudio/player/engine/queue/QueueEventBridge.kt"),
            File("src/main/java/com/voxmachinaaudio/player/engine/queue/QueueEventBridge.kt"),
        )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("QueueEventBridge.kt not found at any known path; cwd=${File(".").absolutePath}")
    }

    /**
     * TA1 (what tested): source-scans [QueueEventBridge.kt] for the T14 publish site's
     *   `diagnosticsPublisher.updateSourceMetadata(` call and asserts its argument is
     *   the reconciled local (`reconciledSourceMetadata`), never the raw
     *   `buildResult.sourceMetadata`, and that a `reconcileIntegerDecoderLabel(` call
     *   against `buildResult.decoderPath` precedes it in the T14 code region.
     *
     * TA2 (user-observable): guards against a future edit reverting the T14 publish
     *   call back to the raw float-probe metadata (the exact P0 this cure wave
     *   closes) without a test noticing — the harness cannot invoke the inline T14
     *   coroutine lambda directly (see class KDoc), so this structural pin is the
     *   regression guard for that site, the same tier
     *   [HeardLevelBoundaryTest] uses for the T14 hook it documents as
     *   harness-infeasible.
     *
     * TA3 (semantics): both T14 publish sites (`diagnosticsPublisher.updateSourceMetadata`
     *   and the `prewarmSourceMetadata` field write) must read from the reconciled
     *   value, not the raw `buildResult.sourceMetadata` — the Juris P1 fold (orphan
     *   `prewarmSourceMetadata` write) closed alongside the P0.
     */
    @Test
    fun `T14 publish sites use the reconciled source metadata, not the raw float probe value`() {
        val src = queueEventBridgeSource()

        assertTrue(
            "T14 region must compute reconciledSourceMetadata via reconcileIntegerDecoderLabel " +
                "against buildResult.decoderPath",
            Regex("""reconcileIntegerDecoderLabel\(\s*it,\s*buildResult\.decoderPath\s*\)""")
                .containsMatchIn(src),
        )
        assertTrue(
            "T14's diagnosticsPublisher.updateSourceMetadata call must publish the reconciled " +
                "local, not buildResult.sourceMetadata directly",
            Regex("""diagnosticsPublisher\.updateSourceMetadata\(\s*reconciledSourceMetadata,\s*channelTransforms\s*=\s*wideConformStagesOf\(buildResult\.payload\),\s*dsdiffChannelOrderWitnessed\s*=\s*wideOrderWitnessedOf\(buildResult\.payload\),?\s*\)""")
                .containsMatchIn(src),
        )
        assertTrue(
            "T14's prewarmSourceMetadata field write must store the reconciled value " +
                "(Juris P1 fold — the orphan-write coupling)",
            Regex("""prewarmSourceMetadata\s*=\s*reconciledSourceMetadata\s*\?:\s*buildResult\.sourceMetadata""")
                .containsMatchIn(src),
        )
        assertTrue(
            "buildResult.sourceMetadata must NOT be published directly to " +
                "diagnosticsPublisher.updateSourceMetadata anywhere in the T14 region " +
                "(would reintroduce the P0 mislabel)",
            !Regex("""diagnosticsPublisher\.updateSourceMetadata\(buildResult\.sourceMetadata\)""")
                .containsMatchIn(src),
        )
    }

    /**
     * TA1 (what tested): [QueueCommand.SwapSource] carries a `decoderPath` field, and
     *   [PlaybackQueueCoordinator]'s `SwapSource` construction threads
     *   `context.decoderPath` into it.
     *
     * TA2 (user-observable): without this thread, [QueueEventBridge.applyBoundaryTransition]
     *   (proven above to reconcile correctly WHEN GIVEN a non-null decoderPath) would
     *   never receive one on the drain-swap arm — the P0 would survive on that arm even
     *   with the reconcile helper correctly built and correctly called.
     *
     * TA3 (semantics): the carry chain named in [PrewarmController.PipelineBuildResult.decoderPath]'s
     *   own KDoc — [PrewarmContext.Ready] → [QueueCommand.SwapSource] →
     *   [QueueEventBridge.PendingTransition] — is unbroken end to end.
     */
    @Test
    fun `SwapSource carries decoderPath from PrewarmContext Ready`() {
        val queueCommandSrc = File("app/src/main/java/com/voxmachinaaudio/player/engine/queue/QueueCommand.kt")
            .let { if (it.isFile) it else File("src/main/java/com/voxmachinaaudio/player/engine/queue/QueueCommand.kt") }
            .readText()
        assertTrue(
            "QueueCommand.SwapSource must declare a decoderPath field",
            Regex("""class SwapSource\(([\s\S]*?)\)\s*:\s*QueueCommand""").find(queueCommandSrc)
                ?.groupValues?.get(1)?.contains("val decoderPath") == true,
        )

        val coordinatorSrc = File("app/src/main/java/com/voxmachinaaudio/player/engine/queue/PlaybackQueueCoordinator.kt")
            .let { if (it.isFile) it else File("src/main/java/com/voxmachinaaudio/player/engine/queue/PlaybackQueueCoordinator.kt") }
            .readText()
        assertTrue(
            "PlaybackQueueCoordinator's SwapSource construction must thread context.decoderPath",
            Regex("""QueueCommand\.SwapSource\(([\s\S]*?)\)\)""").find(coordinatorSrc)
                ?.groupValues?.get(1)?.contains("decoderPath = context.decoderPath") == true,
        )
    }
}
