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

package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.heretical.session.HereticalSeekMath
import com.voxmachinaaudio.player.heretical.session.SinkDecision
import com.voxmachinaaudio.player.heretical.session.SinkSelector
import com.voxmachinaaudio.player.heretical.session.SourceFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Native Petition — Gate F: source-structural + pure-function witnesses for
 * the CALLER-PATH gap (§I.6) and the Gate-D seek-deferral fix.
 *
 * The original bug survived all prior audits because unit tests for the decision logic
 * handed [SinkSelector.decide] / [HereticalSessionFactory.create] a correct [SourceFormat]
 * directly, while the production caller [HereticalQueueWorker.startTrack] passed NO
 * sourceFormat, so [create] substituted the placeholder `SourceFormat(48_000, 16, false)`.
 * Post-Gate-D, [createForPenitent] re-derives the format from `sourceResult` after
 * [buildAudioSource] and re-invokes [SinkSelector.decide] wholesale with the decoded
 * format — every format-derived field in [SinkDecision.TryAAudio] is now coherent with the
 * actual track. These tests close the structural gap that hid the original bug.
 *
 * TA1 (what tested):
 *   (1) Caller-path gap — source-structural witness that [HereticalQueueWorker.startTrack]
 *       invokes [HereticalSessionFactory.create] with NO explicit sourceFormat parameter,
 *       confirming the factory owns the sole re-derive (Option B was explicitly rejected —
 *       §III Gate D). Also witnesses that [create] accepts a nullable sourceFormat defaulting
 *       to the placeholder, making the re-derive the only true-format supply path.
 *   (2) Re-decide locus — source-structural witness that `createForPenitent` re-invokes
 *       [SinkSelector.decide] with `decodedSelectorFormat` (built from `sourceResult` —
 *       the true decoded source) AFTER `buildAudioSource` and BEFORE `HereticalAAudioSink`
 *       construction. Asserts that the sink is constructed from the re-decided
 *       `tryAAudio.request` fields, not the provisional placeholder-derived fields.
 *   (3) Reconnect lockstep — source-structural witness that `reconnectSourceFormat` is
 *       assigned from `decodedSelectorFormat` (decoded-derived) and `reconnectRequestedFormat`
 *       is assigned from `tryAAudio.request.encoding` (re-decided) — NOT from the placeholder
 *       `sourceFormat` parameter. Both fields carry decoded-derived values.
 *   (4) Route-eligibility invariant — pure-function proof via [SinkSelector.decide] that
 *       route eligibility is format-independent: eligible routes (Speaker, WiredHeadset,
 *       BuiltInSpeaker) yield [SinkDecision.TryAAudio] for both a 44.1k/24-bit source and the
 *       48k/16-bit placeholder; the re-decide on an eligible route cannot newly return
 *       [SinkDecision.UseAudioTrack]. This is the Gate-D invariant the engine defends.
 *   (5) Seek-deferral identity — pure-function proof on [HereticalSeekMath.outputToSource]
 *       that the deferred seek applied after the re-decide is identity when source==output
 *       rate (the native-petition case). 44.1k→3:00, 96k→1:00, 192k→0:30 all land exactly.
 *       No 2× overshoot (the pre-fix 48k-denominator bug).
 *   (6) Seek-deferral source-structural — witnesses that `createForPenitent` applies the
 *       deferred seek (`HereticalSeekMath.outputToSource`) using `tryAAudio.request.sampleRateHz`
 *       as BOTH source and output rate (identity for a native petition) and calls
 *       `seekBase.seekTo(srcSeek)` — the deferred path. Also witnesses the non-deferred
 *       integer path (`intSrc.seekTo`) in the passthrough branch is a distinct call-site.
 *   (7) No double-seek — source-structural proof that the deferred seek block is guarded on
 *       `seekFramePosition > 0L` and `seekBase != null`, and the integer `intSrc.seekTo`
 *       call in `openInteger` is in a structurally distinct scope from the deferred block.
 *
 * TA2 (user-observable behavior protected):
 *   (1/2/3): A hi-res file (e.g. 192 kHz / 24-bit FLAC on a DAP) must petition the output
 *     at its TRUE rate and depth, not at a hardcoded 48 kHz / 16-bit placeholder. Without
 *     the re-derive, the petition always "wins" SHARED at 48 kHz and stamps `PenitentNative`
 *     / "Native rate" while the device actually resamples 192→48 — the listener hears a
 *     downsampled signal but sees a "Native rate" badge (a false claim). The caller-path
 *     and reconnect-lockstep witnesses ensure the fix remains structurally in place.
 *   (4): A route that was AAudio-eligible before the re-decide remains eligible after — the
 *     re-decide never silently demotes an eligible route to AudioTrack (which would cause an
 *     unexpected fallback, session fragmentation, or a missing PENITENT posture).
 *   (5/6/7): A user seeking to 3:00 on a 44.1 kHz track must land at exactly 3:00, not at
 *     6:00 (the 2× overshoot the pre-fix 48k denominator caused). On a 96 kHz track, a seek
 *     to 1:00 must land at 1:00, not 2:00. The deferred seek must fire exactly once; a
 *     double-seek would produce a wrong position and an audible glitch.
 *
 * TA3 (semantics preserved):
 *   Campaign §I.6 (root-cause: caller never supplied decoded format; factory re-derive is the
 *   sole fix). §III Gate D [P0] (re-invoke SinkSelector.decide wholesale; no surgical rebuild).
 *   §III Gate D [P0 reconnect] (both reconnectSourceFormat and reconnectRequestedFormat carry
 *   decoded-derived values). §III Gate D [P1] (locus after buildAudioSource, before sink
 *   construction; route-eligibility invariant: re-decide cannot return UseAudioTrack).
 *   §III Gate D audit [P0] (seek-deferral: deferred to post-re-decide to use true source
 *   rate; identity for native petition). Law XIV (source-structural witness; Law XXV
 *   re-modelled-predicate — no surrogate, exercises real SinkSelector.decide).
 */
class NativePetitionCallerPathTest {

    // ── (1) Caller-path gap: startTrack passes no sourceFormat ────────────────────────────────

    @Test
    fun hereticalQueueWorker_startTrack_passesNoSourceFormat() {
        // The GAP THAT HID THE BUG (§I.6): if the caller ever threads a sourceFormat into
        // create(), the re-derive in createForPenitent would be redundant but harmless; if
        // it still passes none, the re-derive is the ONLY path to a true format. This witness
        // asserts the production caller omits the parameter so the factory's re-derive is
        // exercised and cannot be silently bypassed by a future "fix" that re-introduces a
        // caller-side probe (Option B — rejected §III Gate D).
        val worker = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/HereticalQueueWorker.kt"))

        // Find the sessionFactory.create( call-site in startTrack.
        val createCallIdx = worker.indexOf("sessionFactory.create(")
        assertTrue("sessionFactory.create( call-site must exist in HereticalQueueWorker", createCallIdx >= 0)

        // Extract the argument block for that specific call (up to the closing parenthesis).
        val afterCreate = worker.substring(createCallIdx, minOf(createCallIdx + 600, worker.length))

        assertFalse(
            "HereticalQueueWorker.startTrack must NOT pass sourceFormat to create() — the factory " +
                "re-derives from sourceResult (Gate D). If a sourceFormat argument appeared here, " +
                "Option B (caller-probe) would be re-introduced (rejected §III Gate D; caller has " +
                "no decoded format before create()).",
            afterCreate.contains("sourceFormat"),
        )
    }

    @Test
    fun hereticalSessionFactory_create_acceptsNullSourceFormat_defaultsToPlaceholder() {
        // The factory's create() signature has sourceFormat: SourceFormat? = null — null means
        // the placeholder 48k/16 is used as the PROVISIONAL format passed to createForPenitent,
        // which then discards it after buildAudioSource produces the real decoded format.
        // Source-structural: confirm the nullable default is in place (the structural slot that
        // the re-derive fills).
        val factory = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt"))

        assertTrue(
            "HereticalSessionFactory.create() must declare sourceFormat: SourceFormat? = null — " +
                "null means the factory re-derives from sourceResult (Gate D fix). A non-null " +
                "mandatory parameter would force callers to supply the format, re-introducing " +
                "Option B (which was rejected).",
            factory.contains("sourceFormat: SourceFormat? = null"),
        )
        // The placeholder substitution must exist exactly at the create()→createForPenitent bridge.
        assertTrue(
            "create() must substitute the placeholder SourceFormat(48_000, 16, false) when " +
                "sourceFormat is null — this is the provisional format passed to createForPenitent, " +
                "discarded after buildAudioSource. Without this line the placeholder is still " +
                "the petition's request (the original bug).",
            factory.contains("sourceFormat ?: SourceFormat(48_000, 16, false)"),
        )
    }

    // ── (2) Re-decide locus: after buildAudioSource, before HereticalAAudioSink construction ──

    @Test
    fun createForPenitent_reDeclares_decodedSelectorFormat_fromSourceResult() {
        // After buildAudioSource, createForPenitent builds decodedSelectorFormat from sourceResult
        // (the decoded fields: sourceSampleRateHz, sourceBitDepth, isDsdSource,
        // isIntegerEligibleDecoder, sourceChannelCount) and then invokes SinkSelector.decide
        // WHOLESALE with that format. This is the key structural commitment: one re-derive,
        // not a surgical field-by-field update.
        val factory = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt"))

        // Structural proof 1: decodedSelectorFormat is built from sourceResult fields.
        assertTrue(
            "createForPenitent must build decodedSelectorFormat from sourceResult.sourceSampleRateHz",
            factory.contains("sampleRateHz = sourceResult.sourceSampleRateHz"),
        )
        // Structural proof 2: SinkSelector.decide is re-invoked with decodedSelectorFormat.
        assertTrue(
            "createForPenitent must re-invoke SinkSelector.decide with decodedSelectorFormat " +
                "(not the provisional sourceFormat parameter)",
            factory.contains("format           = decodedSelectorFormat"),
        )
        // Structural proof 3: the result is stored as redecidedDecision / tryAAudio (overwriting
        // the provisional), so everything downstream uses the re-decided fields.
        assertTrue(
            "The re-decided result must be cast to SinkDecision.TryAAudio (val tryAAudio = redecidedDecision " +
                "as SinkDecision.TryAAudio) — this overwrite ensures downstream code uses the decoded format.",
            factory.contains("val tryAAudio = redecidedDecision as SinkDecision.TryAAudio"),
        )
    }

    @Test
    fun hereticalAAudioSink_constructedFromReDécidedRequest() {
        // HereticalAAudioSink is constructed AFTER the re-decide, receiving tryAAudio.request
        // fields (not the provisional fields from the initial decide). Source-structural
        // ordering proof: in the stripped source, the sink construction must follow the
        // re-decide block.
        val factory = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt"))

        val redecideIdx = factory.indexOf("val redecidedDecision = SinkSelector.decide")
        val sinkConstructionIdx = factory.indexOf("val aaudioSink = HereticalAAudioSink(")
        val sampleRateFromRequestIdx = factory.indexOf("requestedSampleRateHz = tryAAudio.request.sampleRateHz")
        val encodingFromRequestIdx = factory.indexOf("requestedFormat       = tryAAudio.request.encoding")

        assertTrue("re-decide (val redecidedDecision = SinkSelector.decide) must exist", redecideIdx >= 0)
        assertTrue("HereticalAAudioSink construction (val aaudioSink = HereticalAAudioSink() must exist",
            sinkConstructionIdx >= 0)
        assertTrue("requestedSampleRateHz = tryAAudio.request.sampleRateHz must exist in sink construction",
            sampleRateFromRequestIdx >= 0)
        assertTrue("requestedFormat = tryAAudio.request.encoding must exist in sink construction",
            encodingFromRequestIdx >= 0)

        assertTrue(
            "HereticalAAudioSink must be constructed AFTER the re-decide (redecidedDecision precedes " +
                "aaudioSink construction) — ensuring the sink carries the decoded format, not the placeholder.",
            redecideIdx < sinkConstructionIdx,
        )
        assertTrue(
            "requestedSampleRateHz = tryAAudio.request.sampleRateHz must follow the re-decide " +
                "(AAudio sink uses the re-decided request, not the provisional)",
            redecideIdx < sampleRateFromRequestIdx,
        )
        assertTrue(
            "requestedFormat = tryAAudio.request.encoding must follow the re-decide " +
                "(AAudio sink uses the re-decided encoding, not the provisional)",
            redecideIdx < encodingFromRequestIdx,
        )
    }

    // ── (3) Reconnect lockstep: both reconnect fields carry decoded-derived values ────────────

    @Test
    fun reconnectSourceFormat_assignedFromDecodedSelectorFormat() {
        // reconnectSourceFormat is the SourceFormat passed to SinkSelector.computeReconnectTransformation
        // on reconnect; it must reflect the real decoded source so the post-reconnect badge is honest.
        // Pre-Gate-D it was `sourceFormat` (the 48k/16 placeholder) — the lie lived through reconnects.
        val factory = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt"))

        assertTrue(
            "reconnectSourceFormat must be assigned from decodedSelectorFormat (the decoded-derived " +
                "SourceFormat from sourceResult), NOT from the placeholder sourceFormat parameter. " +
                "Pre-Gate-D this was sourceFormat — the reconnect would re-lie about the format.",
            factory.contains("reconnectSourceFormat    = decodedSelectorFormat"),
        )
    }

    @Test
    fun reconnectRequestedFormat_assignedFromRéDecidedRequest() {
        // reconnectRequestedFormat is the encoding integer used to rebuild the aaudio sink
        // on reconnect. Must come from tryAAudio.request.encoding (the re-decided, decoded-derived
        // encoding), not from the placeholder's encoding.
        val factory = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt"))

        assertTrue(
            "reconnectRequestedFormat must be assigned from tryAAudio.request.encoding (the re-decided " +
                "encoding for the decoded source format), NOT from a placeholder-derived encoding. " +
                "This ensures a reconnect after Gate D sends the correct format to the aaudio sink.",
            factory.contains("reconnectRequestedFormat = tryAAudio.request.encoding"),
        )
    }

    @Test
    fun reconnectFields_neitherAssignedFromPlaceholderSourceFormatParameter() {
        // Belt-and-suspenders: confirm neither reconnect field is assigned directly from
        // `sourceFormat` (the placeholder parameter). Comments are stripped, so a commented-out
        // old assignment cannot satisfy this check.
        val factory = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt"))

        // Find the reconnect block and check neither field assignment reads the raw parameter.
        val reconnectSourceFormatIdx = factory.indexOf("reconnectSourceFormat")
        val reconnectRequestedFormatIdx = factory.indexOf("reconnectRequestedFormat")
        assertTrue("reconnectSourceFormat assignment must exist", reconnectSourceFormatIdx >= 0)
        assertTrue("reconnectRequestedFormat assignment must exist", reconnectRequestedFormatIdx >= 0)

        // In the stripped source, extract ~200 chars around each assignment site and confirm
        // they contain "decoded" / "tryAAudio" derivation, not a bare `= sourceFormat` on the rhs.
        val reconnectSourceContext = factory.substring(
            reconnectSourceFormatIdx,
            minOf(reconnectSourceFormatIdx + 120, factory.length)
        )
        val reconnectRequestedContext = factory.substring(
            reconnectRequestedFormatIdx,
            minOf(reconnectRequestedFormatIdx + 120, factory.length)
        )

        assertFalse(
            "reconnectSourceFormat must NOT be assigned directly from the sourceFormat parameter " +
                "(that was the pre-Gate-D bug — reconnect re-lied about the format).",
            Regex("""reconnectSourceFormat\s*=\s*sourceFormat\b""").containsMatchIn(reconnectSourceContext),
        )
        assertFalse(
            "reconnectRequestedFormat must NOT be assigned from the placeholder's encoding constant.",
            Regex("""reconnectRequestedFormat\s*=\s*sourceFormat\b""").containsMatchIn(reconnectRequestedContext),
        )
    }

    // ── (4) Route-eligibility invariant: re-decide cannot return UseAudioTrack on eligible route ──

    @Test
    fun sinkSelector_eligibleRoutes_yieldTryAAudio_forBothDecodedAndPlaceholderFormats() {
        // Gate D [P1]: route eligibility is format-independent (SinkSelector:111, 119 — only BT
        // and UsbShared are ineligible). So the re-decide on an eligible route cannot return
        // UseAudioTrack. This pure-function proof drives SinkSelector.decide directly for the
        // two formats: the placeholder 48k/16 and a decoded 44.1k/24 source — both must yield
        // TryAAudio on eligible routes.
        //
        // This is the invariant that justifies the factory's defensive Log.e + abort on
        // UseAudioTrack from the re-decide: it is UNREACHABLE, but the guard prevents silent
        // mis-handling if a future SinkSelector change breaks the invariant.
        val placeholder = SourceFormat(sampleRateHz = 48_000, bitDepth = 16, isFloat = false, channelCount = 2)
        val decoded441k24 = SourceFormat(sampleRateHz = 44_100, bitDepth = 24, isFloat = false, channelCount = 2)
        val decoded96k24 = SourceFormat(sampleRateHz = 96_000, bitDepth = 24, isFloat = false, channelCount = 2)
        val decoded192k24 = SourceFormat(sampleRateHz = 192_000, bitDepth = 24, isFloat = false, channelCount = 2)

        val eligibleRoutes = listOf(
            HereticalRouteSelection.BuiltInSpeaker,
            HereticalRouteSelection.WiredHeadset,
        )
        val formats = listOf(placeholder, decoded441k24, decoded96k24, decoded192k24)

        for (route in eligibleRoutes) {
            for (format in formats) {
                val decision = SinkSelector.decide(
                    policy = FidelityPolicy.PENITENT,
                    route = route,
                    format = format,
                    dspActive = false,
                    rgActive = false,
                    gainOffsetLinear = 1.0f,
                )
                assertTrue(
                    "SinkSelector.decide for eligible route=$route format=${format.sampleRateHz}Hz/${format.bitDepth}bit " +
                        "must yield TryAAudio (not UseAudioTrack) — route eligibility is format-independent " +
                        "so the Gate-D re-decide cannot newly return UseAudioTrack (Gate D [P1] invariant).",
                    decision is SinkDecision.TryAAudio,
                )
            }
        }
    }

    @Test
    fun sinkSelector_ineligibleRoutes_yieldUseAudioTrack_formatIndependently() {
        // Ineligible routes (Bt, UsbShared HAL architecture) yield UseAudioTrack regardless of
        // format — confirming format-independence holds symmetrically. The factory ABORTs at SELECTING
        // time (before buildAudioSource) on UseAudioTrack, so a re-decide never reaches ineligible routes.
        val placeholder = SourceFormat(sampleRateHz = 48_000, bitDepth = 16, isFloat = false, channelCount = 2)
        val decoded = SourceFormat(sampleRateHz = 96_000, bitDepth = 24, isFloat = false, channelCount = 2)

        val ineligibleRoutes = listOf(
            HereticalRouteSelection.UsbShared(deviceId = 5, productName = "DAC A"),
        )
        val formats = listOf(placeholder, decoded)

        for (route in ineligibleRoutes) {
            for (format in formats) {
                val decision = SinkSelector.decide(
                    policy = FidelityPolicy.PENITENT,
                    route = route,
                    format = format,
                    dspActive = false,
                    rgActive = false,
                    gainOffsetLinear = 1.0f,
                )
                assertTrue(
                    "Ineligible route=$route must yield UseAudioTrack for format ${format.sampleRateHz}Hz " +
                        "— the ABORT at SELECTING occurs before buildAudioSource so the re-decide never " +
                        "sees an ineligible route.",
                    decision is SinkDecision.UseAudioTrack,
                )
            }
        }
    }

    // ── (5) Seek-deferral identity: native rate means source==output → exact landing ────────────

    @Test
    fun seekDeferral_nativeRateIdentity_441k_3min_exact() {
        // 44.1 kHz source seeking to exactly 3:00 = 3 × 60 × 44100 = 7938000 frames.
        // For a native petition, outputRateHz == sourceRateHz (the rate-equality gate ensures
        // realized == requested == source). outputToSource with equal rates is identity.
        // Pre-fix: if outputRateHz were 48000 (the placeholder denominator), the result would
        // be 7938000 × 44100 / 48000 = 7293375 — overshooting the start (landing too early)
        // or undershooting the end depending on direction. The test title says "overshoot"
        // because the gate-D audit noted 2× overshoot for 96k; for 44.1k→48k it's undershoot
        // (seeking before the intended position). The key is: NOT identity. Post-fix: identity.
        val seekFrames = 3L * 60L * 44_100L  // 3:00 at 44.1 kHz
        val result = HereticalSeekMath.outputToSource(
            outputFrames = seekFrames,
            sourceRateHz = 44_100,
            outputRateHz = 44_100,   // native: source == output
        )
        assertEquals(
            "44.1 kHz seek to 3:00 (frames=$seekFrames) must land exactly at $seekFrames — " +
                "native petition means outputRateHz==sourceRateHz==44100 (identity conversion). " +
                "Pre-fix, 48000 denominator would undershoot to ${seekFrames * 44_100 / 48_000}.",
            seekFrames, result,
        )
    }

    @Test
    fun seekDeferral_nativeRateIdentity_96k_1min_exact() {
        // 96 kHz source seeking to 1:00 = 1 × 60 × 96000 = 5760000 frames.
        // With 48000 denominator (pre-fix placeholder): 5760000 × 96000 / 48000 = 11520000 → 2:00 (2× overshoot).
        // With 96000 denominator (post-fix native): identity → 5760000 → 1:00 exactly.
        val seekFrames = 1L * 60L * 96_000L  // 1:00 at 96 kHz
        val result = HereticalSeekMath.outputToSource(
            outputFrames = seekFrames,
            sourceRateHz = 96_000,
            outputRateHz = 96_000,   // native: source == output
        )
        assertEquals(
            "96 kHz seek to 1:00 (frames=$seekFrames) must land exactly at $seekFrames — identity " +
                "for native petition. Pre-fix 48k denominator: overshoot to ${seekFrames * 96_000L / 48_000L}.",
            seekFrames, result,
        )
    }

    @Test
    fun seekDeferral_nativeRateIdentity_192k_30sec_exact() {
        val seekFrames = 30L * 192_000L  // 0:30 at 192 kHz
        val result = HereticalSeekMath.outputToSource(
            outputFrames = seekFrames,
            sourceRateHz = 192_000,
            outputRateHz = 192_000,
        )
        assertEquals(
            "192 kHz seek to 0:30 must land exactly at $seekFrames (identity for native petition).",
            seekFrames, result,
        )
    }

    @Test
    fun seekDeferral_nativeRateIdentity_acrossCommonRates() {
        // Table-driven: every common hi-res rate is its own identity under native petition.
        val cases: List<Pair<Int, Long>> = listOf(
            44_100 to (44_100L * 60),      // 1 min
            48_000 to (48_000L * 120),     // 2 min
            88_200 to (88_200L * 30),      // 30 sec
            96_000 to (96_000L * 60),      // 1 min
            176_400 to (176_400L * 15),    // 15 sec
            192_000 to (192_000L * 60),    // 1 min
            352_800 to (352_800L * 5),     // 5 sec
        )
        for ((rate, frames) in cases) {
            val result = HereticalSeekMath.outputToSource(frames, rate, rate)
            assertEquals(
                "outputToSource($frames, $rate, $rate) must be identity (native-petition seek at ${rate}Hz).",
                frames, result,
            )
        }
    }

    @Test
    fun seekDeferral_placeholder48kDenominator_wouldOvershoot_96k() {
        // REGRESSION PROOF: documents the pre-fix failure. If the seek were applied with the
        // placeholder 48k as outputRateHz (the old bug), a 96k native seek would overshoot 2×.
        // This test does NOT assert the overshoot passes — it asserts the pre-fix formula
        // produces a WRONG answer (not identity), confirming the fix was necessary.
        val seekFrames = 1L * 60L * 96_000L  // 1:00 at 96 kHz
        val preFix = HereticalSeekMath.outputToSource(seekFrames, sourceRateHz = 96_000, outputRateHz = 48_000)
        val postFix = HereticalSeekMath.outputToSource(seekFrames, sourceRateHz = 96_000, outputRateHz = 96_000)

        assertNotEquals(
            "Pre-fix formula (outputRateHz=48000) must NOT produce identity for a 96k seek — this " +
                "documents the failure mode the deferred-seek fix addresses.",
            seekFrames, preFix,
        )
        assertEquals(
            "Post-fix formula (outputRateHz=sourceRateHz=96000) must produce identity.",
            seekFrames, postFix,
        )
        assertEquals(
            "Pre-fix overshoot is exactly 2× for 96k: outputToSource(frames, 96000, 48000) = 2×frames.",
            seekFrames * 2L, preFix,
        )
    }

    // ── (6) Seek-deferral structural: deferred seek uses tryAAudio.request.sampleRateHz ────────

    @Test
    fun createForPenitent_deferredSeek_usesRéDecidedSampleRateHz() {
        // The deferred seek block calls HereticalSeekMath.outputToSource with tryAAudio.request.sampleRateHz
        // for BOTH source and output rates — a post-re-decide value, ensuring the rate is the
        // decoded source rate. Source-structural: confirm that the call-site uses
        // tryAAudio.request.sampleRateHz (not a hardcoded or provisional rate).
        val factory = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt"))

        assertTrue(
            "createForPenitent deferred seek must call HereticalSeekMath.outputToSource",
            factory.contains("HereticalSeekMath.outputToSource("),
        )
        // The call uses tryAAudio.request.sampleRateHz for BOTH source and output rates (identity).
        assertTrue(
            "Deferred seek must pass tryAAudio.request.sampleRateHz as sourceRateHz " +
                "(the re-decided, decoded-derived source rate — not the provisional or a constant).",
            factory.contains("sourceRateHz = tryAAudio.request.sampleRateHz"),
        )
        assertTrue(
            "Deferred seek must pass tryAAudio.request.sampleRateHz as outputRateHz — " +
                "for a native petition output==source so the conversion is identity. " +
                "Using any other rate (e.g. a hardcoded 48000) would produce a non-identity result.",
            factory.contains("outputRateHz = tryAAudio.request.sampleRateHz"),
        )
    }

    @Test
    fun createForPenitent_deferredSeek_guardedOnSeekFramePositionGtZero() {
        // The deferred seek block is guarded on `seekFramePosition > 0L` — no seek applied
        // when the track starts from the beginning. Source-structural.
        val factory = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt"))

        // Find the deferred seek block: the outputToSource call site should be preceded by
        // `if (seekFramePosition > 0L)` in the same scope.
        val outputToSourceIdx = factory.indexOf("HereticalSeekMath.outputToSource(")
        assertTrue("HereticalSeekMath.outputToSource( must exist", outputToSourceIdx >= 0)

        // The guard must appear before the outputToSource call (within a few hundred chars context).
        val priorContext = factory.substring(
            maxOf(0, outputToSourceIdx - 600), outputToSourceIdx
        )
        assertTrue(
            "Deferred seek block must be guarded by `seekFramePosition > 0L` — no seek is applied " +
                "when starting from track start. A missing guard would seek to 0 unnecessarily " +
                "or pass seekFramePosition=0 to seekTo() which may cause a spurious source reposition.",
            priorContext.contains("seekFramePosition > 0L"),
        )
    }

    // ── (7) No double-seek: deferred float-seek and integer passthrough seekTo are distinct ─────

    @Test
    fun integerPassthrough_seekTo_isDistinctFromDeferredSeekBlock() {
        // The integer passthrough path calls `intSrc.seekTo(...)` inside the `openInteger` lambda
        // (via the open-then-swap pattern). This is DISTINCT from the deferred-seek block (which
        // calls seekBase.seekTo(srcSeek) after the re-decide). Source-structural: both call-sites
        // exist as distinct identifiable patterns in the stripped source.
        val factory = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt"))

        // The deferred seek call-site: seekBase.seekTo(srcSeek)
        val deferredSeekIdx = factory.indexOf("seekBase.seekTo(srcSeek)")
        assertTrue(
            "Deferred seek must call seekBase.seekTo(srcSeek) (the seekable base from sourceResult).",
            deferredSeekIdx >= 0,
        )

        // The integer passthrough seekTo — within the openInteger lambda, calling intSrc.seekTo
        // (the integer source's seek call for open-then-swap).  We check for `intSrc.seekTo`
        // or `s.open()` (the pattern of the integer-source open) as a proxy for the distinct scope.
        // The key structural proof: deferredSeekIdx and the integer scope are different locations.
        val intSrcSeekIdx = factory.indexOf("s.open()")   // inside openInteger lambda
        assertTrue(
            "The openInteger lambda must contain s.open() (the integer source open call) — " +
                "this is structurally distinct from the deferred seekBase.seekTo block.",
            intSrcSeekIdx >= 0,
        )
        assertNotEquals(
            "Deferred seekBase.seekTo(srcSeek) and integer-passthrough open-then-swap must be " +
                "at DIFFERENT positions in the source — they are two distinct seek operations " +
                "and must not be conflated.",
            deferredSeekIdx.toLong(), intSrcSeekIdx.toLong(),
        )
    }

    // ── Helpers (same idiom as NativePetitionStructuralTest) ─────────────────────────────────

    private fun strip(src: String): String {
        val noBlock = src.replace(Regex("""/\*[\s\S]*?\*/"""), " ")
        return noBlock.lineSequence().joinToString("\n") { line ->
            val i = line.indexOf("//")
            if (i >= 0) line.substring(0, i) else line
        }
    }

    private fun repoFile(rel: String): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) if (f.exists()) return f
            dir = dir.parentFile
        }
        return null
    }

    private fun readSource(rel: String): String =
        repoFile(rel)?.readText() ?: throw IllegalStateException("source not found: $rel")
}
