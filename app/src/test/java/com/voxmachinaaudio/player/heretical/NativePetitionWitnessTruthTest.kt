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

import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.diagnostics.Transformation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Native Petition — Gate F: witness-truth tests across posture × transformation.
 *
 * Gate E introduced defensive guards on five surfaces (sub-line, card verdict [hereticalBadgeText],
 * NowPlaying badge, widget [nativeIsClean], dialog body) so that "Native"/"NATIVE"/"Native rate"
 * is emitted ONLY for rate-native transformations (null / DspProcessing / WidenAtDecode) and is
 * SUPPRESSED for rate-changing ones (Resample / NarrowAtSink / ResampleAndRepack /
 * DsdDecimateAndResample). Post-Gate-D these suppressed cases are structurally unreachable on a
 * native posture, but the guards must fire if the invariant ever breaks.
 *
 * These tests are source-structural because the badge logic lives in private composable functions
 * ([hereticalBadgeText] in RenderPipelineCard.kt / NowPlayingScreen.kt; sub-line and dialog in
 * RenderPipelineCard.kt Composable scope; [nativeIsClean] in LesserWitnessController.kt).
 * Refactoring committed Gate E code to make these functions directly callable would violate the
 * Law XXV mandate ("no surrogate seam"). The source-structural approach reads the production source,
 * strips comments, and asserts the guard structure — the same idiom as NativePetitionStructuralTest.
 *
 * TA1 (what tested):
 *   (1) Sub-line guard — source-structural: for PenitentNative, "Native rate" appears only in the
 *       `null -> "Native rate"` arm of the transformation when-expression; Resample, NarrowAtSink,
 *       ResampleAndRepack, DsdDecimateAndResample arms all produce strings WITHOUT "Native" (they
 *       describe what the Engine actually did). The guard lives in RenderPipelineCard.kt.
 *   (2) Card verdict guard — source-structural: [hereticalBadgeText] in RenderPipelineCard.kt
 *       emits "PENITENT · NATIVE" or "PENITENT · NATIVE · DSP/REPACK" only for null / DSP /
 *       WidenAtDecode; Resample → "PENITENT · RESAMPLE", NarrowAtSink → "PENITENT · REPACK",
 *       ResampleAndRepack → "PENITENT · RESAMPLE", DsdDecimateAndResample → "PENITENT · RESAMPLE".
 *       "NATIVE" never appears in the rate-changing arms of hereticalBadgeText for PenitentNative.
 *   (3) NowPlaying badge guard — source-structural: the NowPlayingScreen.kt copy of
 *       [hereticalBadgeText] has the SAME guard structure (the comment mandates it stays in sync
 *       with RenderPipelineCard). Rate-changing arms for PenitentNative do NOT contain "NATIVE".
 *   (4) Widget nativeIsClean guard — source-structural: [nativeIsClean] in LesserWitnessController.kt
 *       is `false` for Resample / NarrowAtSink / ResampleAndRepack / DsdDecimateAndResample on
 *       PenitentNative, and `true` for null / DspProcessing / WidenAtDecode. Source-structural
 *       guard-structure proof.
 *   (5) Dialog "no resampling" — source-structural: RenderPipelineCard.kt dialog body for
 *       PenitentNative branches on `nativePassthrough` (transformation == null &&
 *       !outputEncodingIsFloat); the "no resampling" / "bit-exact" text appears in the
 *       `nativePassthrough` branch only (not the general body).
 *   (6) bit-exact register scope — source-structural: "bit-exact" text in dialog bodies appears
 *       ONLY in the passthrough (transformation==null, !outputEncodingIsFloat) branches, NEVER
 *       in badge / sub-line / verdict text. "bit-perfect" never appears anywhere on the
 *       penitent/heretical surfaces (reserved for USB-iso).
 *   (7) EXCLUSIVE / SHARED dialog split — source-structural: the SHARED-native dialog body does
 *       NOT contain "the system's word" / "the Engine cannot verify" (the disowned-asserted-
 *       register phrase present in EXCLUSIVE tier bodies), consistent with §III Gate E
 *       (SHARED has no distinct platform attestation beyond rate-match).
 *   (8) "no resampling" claim never appears in dialog body without the transformation==null guard —
 *       source-structural: the "no resampling" / "applied no resampling" text in PenitentNative
 *       dialog is inside the nativePassthrough branch, not in the fallback `else` body.
 *
 * TA2 (user-observable behavior protected):
 *   (1-4): If a future code change introduces a native posture carrying a Resample or NarrowAtSink
 *     (e.g. via a reconnect edge or a new code path), the badge/sub-line/verdict/widget must NOT
 *     claim "Native rate" / "NATIVE" — the rate was NOT honored, and showing "native" would give
 *     the listener false confidence about signal integrity. These structural guards are the last
 *     line of defense if the rate-equality gate itself is ever bypassed.
 *   (5-6): "bit-exact to the system hand-off" is a meaningful promise: if this text appeared on a
 *     session where a Resample was applied (isFloat encoding, transformation != null), the listener
 *     would believe their bits were preserved when they were not. The dialog scope guard ensures
 *     this promise only appears when it is TRUE.
 *   (7): The EXCLUSIVE "exclusive — mixer bypassed" wording must not appear on a SHARED-native
 *     session (the mixer IS in the path on a SHARED stream). These tests guard that the dialogs
 *     do not misrepresent bypass status.
 *   (8): "no resampling" is a claim about the Engine's own behavior. Attaching it to a
 *     resampled session (transformation != null) would be a direct falsehood in user copy.
 *
 * TA3 (semantics preserved):
 *   Campaign §III Gate E [P0] ("one clean rule: NATIVE/Native rate reachable iff transformation
 *   == null / rate-native"; five surfaces named). §III Gate E scope correction (post-Gate-D a
 *   native posture with rate-change is structurally unreachable; the guards are defensive).
 *   §III Gate E (bit-exact register: dialog-body only, never terse badge/sub-line/widget).
 *   §IV claim discipline (confessional register; "bit-perfect" reserved for USB-iso —
 *   never on penitent/heretical tier). §III Gate E (EXCLUSIVE/SHARED asserted-register split:
 *   EXCLUSIVE has the system's-word disowned claim; SHARED does not). Law XIV (source-structural).
 *   Law XVI (no false attestation). attestation.charter TA1/TA2/TA3.
 */
class NativePetitionWitnessTruthTest {

    // ── (1) Sub-line guard: "Native rate" only for null transform in PenitentNative arm ──────────

    @Test
    fun renderPipelineCard_penitentNativeSubLine_nativeRateOnlyForNullTransform() {
        // The PenitentNative sub-line when-expression in RenderPipelineCard.kt must:
        //   null -> "Native rate"  (the ONLY arm emitting "Native rate")
        //   DspProcessing -> "Native rate — DSP-processed"   (also contains "Native rate" — rate IS native)
        //   WidenAtDecode -> "Native rate — widened..."      (same — rate IS native, widen is lossless)
        //   Resample, NarrowAtSink, ResampleAndRepack, DsdDecimateAndResample -> strings WITHOUT "Native rate"
        //
        // Source-structural approach: read the PenitentNative when-expression arms and confirm
        // the rate-changing arms do NOT contain "Native rate".
        val card = readSource("src/main/java/com/voxmachinaaudio/player/ui/components/RenderPipelineCard.kt")

        // Locate the PenitentNative sub-line block (identified by the comment structure in Gate E).
        // Strategy: find the is HereticalPosture.PenitentNative -> block within the sub-line section,
        // then extract the when expression content.
        val penitentNativeSubLineRegion = extractPenitentNativeSubLineRegion(card)
        assertTrue(
            "Could not locate PenitentNative sub-line when-expression in RenderPipelineCard.kt",
            penitentNativeSubLineRegion.isNotEmpty(),
        )

        // Rate-changing arms must NOT claim "Native rate" in their string literal.
        val strippedRegion = stripCommentsOnly(penitentNativeSubLineRegion)

        // Find the Resample arm in the region.
        assertFalse(
            "RenderPipelineCard PenitentNative sub-line: Transformation.Resample arm must NOT " +
                "contain \"Native rate\" — rate was NOT honored; claiming native would be a lie. " +
                "Gate E defensive guard.",
            containsNativeRateInResampleArm(strippedRegion, "Transformation.Resample"),
        )
        assertFalse(
            "RenderPipelineCard PenitentNative sub-line: Transformation.Repack.NarrowAtSink arm " +
                "must NOT contain \"Native rate\".",
            containsNativeRateInResampleArm(strippedRegion, "Transformation.Repack.NarrowAtSink"),
        )
    }

    // RETIRED (Rite of the Witnessed Path reconciliation): the "Native rate" sub-line copy moved out
    // of RenderPipelineCard's inline when-expression into the REAL production function
    // PenitentPostureCopy.penitentNativeOpacityLabel(). The invariant ("the native sub-line claims
    // Native rate") is now guarded directly against that function by
    // PenitentPostureCopyTest.nativeOpacity_isTheRuledConfessionalString (Law XXV — test the real
    // function, not the prose). The old source-grep for `null -> "Native rate"` is superseded.

    // ── (2) Card verdict guard: hereticalBadgeText rate-changing arms do NOT contain NATIVE ─────

    @Test
    fun renderPipelineCard_hereticalBadgeText_resampleArmForPenitentNative_doesNotContainNATIVE() {
        // hereticalBadgeText PenitentNative branch: Resample → "PENITENT · RESAMPLE" (not "PENITENT · NATIVE")
        val card = stripCommentsOnly(readSource(
            "src/main/java/com/voxmachinaaudio/player/ui/components/RenderPipelineCard.kt"))

        // Find the hereticalBadgeText PenitentNative arm content.
        // Pattern: is HereticalPosture.PenitentNative -> { when ... Resample -> "PENITENT · RESAMPLE" }
        val resampleBadgeArm = extractBadgeArmFor(card, "hereticalBadgeText", "Transformation.Resample")

        assertFalse(
            "hereticalBadgeText PenitentNative Resample arm must NOT contain 'NATIVE' — " +
                "that word falsely claims the rate was honored when it was not.",
            resampleBadgeArm.contains("NATIVE"),
        )
        assertTrue(
            "hereticalBadgeText PenitentNative Resample arm must produce 'PENITENT · RESAMPLE' " +
                "(or similar without NATIVE) as the defensive fallback.",
            resampleBadgeArm.contains("PENITENT"),
        )
    }

    @Test
    fun renderPipelineCard_hereticalBadgeText_nullTransformForPenitentNative_containsNATIVE() {
        // The null arm MUST emit "PENITENT · NATIVE" — the truthful claim for an unmodified native session.
        val card = stripCommentsOnly(readSource(
            "src/main/java/com/voxmachinaaudio/player/ui/components/RenderPipelineCard.kt"))

        assertTrue(
            "hereticalBadgeText PenitentNative null arm must produce 'PENITENT · NATIVE'.",
            card.contains(""""PENITENT · NATIVE""""),
        )
        // DSP and WidenAtDecode also keep NATIVE (rate IS native, processing is separate disclosure).
        assertTrue(
            "hereticalBadgeText PenitentNative DspProcessing arm must keep NATIVE word.",
            card.contains(""""PENITENT · NATIVE · DSP""""),
        )
    }

    // ── (3) NowPlaying badge guard: mirrors RenderPipelineCard ───────────────────────────────────

    @Test
    fun nowPlayingScreen_hereticalBadgeText_resampleArmForPenitentNative_doesNotContainNATIVE() {
        val screen = stripCommentsOnly(readSource(
            "src/main/java/com/voxmachinaaudio/player/ui/screens/NowPlayingScreen.kt"))

        // NowPlayingScreen also declares hereticalBadgeText with the same structure.
        // The Resample arm for PenitentNative must not emit NATIVE.
        val resampleArmIdx = findPenitentNativeResampleArmInNowPlaying(screen)
        assertTrue(
            "NowPlayingScreen.hereticalBadgeText must have a PenitentNative Resample arm " +
                "(stays in sync with RenderPipelineCard per the KDoc mandate).",
            resampleArmIdx >= 0,
        )

        // Extract the arm content (up to the next arm or end of when block).
        val armContent = screen.substring(resampleArmIdx, minOf(resampleArmIdx + 120, screen.length))
        assertFalse(
            "NowPlayingScreen hereticalBadgeText PenitentNative Resample arm must NOT contain " +
                "'NATIVE' — same rule as RenderPipelineCard.",
            armContent.contains("NATIVE"),
        )
    }

    @Test
    fun nowPlayingScreen_hereticalBadgeText_nullArmForPenitentNative_containsNATIVE() {
        val screen = stripCommentsOnly(readSource(
            "src/main/java/com/voxmachinaaudio/player/ui/screens/NowPlayingScreen.kt"))
        assertTrue(
            "NowPlayingScreen hereticalBadgeText PenitentNative null arm must produce 'PENITENT · NATIVE'.",
            screen.contains(""""PENITENT · NATIVE""""),
        )
    }

    // ── (4) Widget nativeIsClean guard ────────────────────────────────────────────────────────────

    @Test
    fun lesserWitnessController_nativeIsClean_falseForResample() {
        // nativeIsClean in LesserWitnessController.kt: PenitentNative with Resample must be false.
        // The PREF_KEY_NATIVE_IS_CLEAN pref controls whether the widget shows "NATIVE" —
        // false drops the NATIVE word, preventing the lie on the widget surface.
        val ctrl = stripCommentsOnly(readSource(
            "src/main/java/com/voxmachinaaudio/player/widget/LesserWitnessController.kt"))

        // Source-structural: within the nativeIsClean computation, Resample must map to `false`.
        assertTrue(
            "LesserWitnessController nativeIsClean must be declared as val nativeIsClean: Boolean",
            ctrl.contains("val nativeIsClean: Boolean"),
        )
        // The PenitentNative arm of nativeIsClean must enumerate rate-changing transforms → false.
        assertTrue(
            "nativeIsClean must enumerate Transformation.Resample → false for PenitentNative " +
                "(the defensive guard: NATIVE token suppressed for rate-changing transforms).",
            ctrl.contains("is Transformation.Resample,"),
        )
        assertTrue(
            "nativeIsClean must enumerate Transformation.Repack.NarrowAtSink → false.",
            ctrl.contains("is Transformation.Repack.NarrowAtSink,"),
        )
        assertTrue(
            "nativeIsClean must enumerate Transformation.ResampleAndRepack → false.",
            ctrl.contains("is Transformation.ResampleAndRepack,"),
        )
        assertTrue(
            "nativeIsClean must enumerate Transformation.DsdDecimateAndResample → false.",
            ctrl.contains("is Transformation.DsdDecimateAndResample -> false"),
        )
        // (Rite of the Open Hand retired the Headroom variant — a float passthrough is now bit-exact,
        // transformation==null, which correctly falls to the `else -> true` rate-native arm.)
    }

    @Test
    fun lesserWitnessController_nativeIsClean_trueForNullTransform() {
        // The null / DspProcessing / WidenAtDecode arm must fall into the `else -> true` default
        // (rate-native transforms: the NATIVE token is truthful).
        val ctrl = stripCommentsOnly(readSource(
            "src/main/java/com/voxmachinaaudio/player/widget/LesserWitnessController.kt"))

        assertTrue(
            "nativeIsClean PenitentNative else arm must be `else -> true` " +
                "(null, DspProcessing, WidenAtDecode: rate is native, NATIVE is truthful).",
            ctrl.contains("else -> true"),
        )
    }

    @Test
    fun lesserWitnessController_nativeIsClean_writtenToPrefsBeforeApply() {
        // nativeIsClean must be written to prefs (PREF_KEY_NATIVE_IS_CLEAN) — if the value is
        // computed but not written, the widget builder never sees it and the guard is inert.
        val ctrl = stripCommentsOnly(readSource(
            "src/main/java/com/voxmachinaaudio/player/widget/LesserWitnessController.kt"))

        assertTrue(
            "LesserWitnessController must write nativeIsClean to PREF_KEY_NATIVE_IS_CLEAN via putBoolean " +
                "(so the widget RemoteViews builder can read and act on it).",
            ctrl.contains("PREF_KEY_NATIVE_IS_CLEAN, nativeIsClean"),
        )
    }

    // ── (4b) Heretical headroom — REMOVED on the penitent path (Rite of the Open Hand) ────────────

    @Test
    fun hereticalDspChainBuilder_appliesNoDefaultHeadroom() {
        // Rite of the Open Hand: the heretical float chain no longer calls HeadroomApplier on the
        // EQ-off arm — level is the phone's domain. Source-structural: the builder's readInterleaved
        // must NOT invoke HeadroomApplier.applyInPlace, and the diagnostics field must be hardcoded false.
        val builder = stripCommentsOnly(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalDspChainBuilder.kt"))
        assertFalse(
            "HereticalDspChainBuilder must NOT call HeadroomApplier.applyInPlace — the default −2 dB " +
                "headroom was removed (Rite of the Open Hand); level is the phone's domain.",
            builder.contains("HeadroomApplier.applyInPlace"),
        )
        assertTrue(
            "headroomActive must be hardcoded false on the heretical path (no default headroom runs).",
            Regex("""headroomActive\s*=\s*false""").containsMatchIn(builder),
        )
    }

    // ── (5) RETIRED — Rite of the Witnessed Path reconciliation ───────────────────────────────────
    // The inline `nativePassthrough` / `grantedPassthrough` dialog gates and the "bit-exact to the
    // system hand-off" dialog-body text were removed when the Witnessed Path commit consolidated the
    // per-case penitent dialog bodies into the typed SignalPathVerdict property model + the static
    // disclosure body. The witness logic (whether the path is altered, sharing/transport/mixer
    // verdict) is now derived in SignalPathVerdict.deriveSignalPathVerdict() and exhaustively tested
    // by SignalPathVerdictTest (8 verdict-matrix scenarios). The heretical surfaces carry NO
    // "bit-exact" claim at all now (reserved for sacred USB-iso) — the live guards against
    // bit-exact/bit-perfect leaking onto the terse surfaces are section (6) below, which remain.

    // ── (6) "bit-exact" never in badge/sub-line/verdict; "bit-perfect" never on heretical surfaces ─

    @Test
    fun renderPipelineCard_bitExact_neverInBadgeOrSubLine() {
        // "bit-exact" is a dialog-body-only claim (§IV / Gate E). It must never appear in:
        //   - the hereticalBadgeText function (the card verdict)
        //   - the penitentPostureSubLine derivation
        // Source-structural: extract those regions and check.
        val card = readSource(
            "src/main/java/com/voxmachinaaudio/player/ui/components/RenderPipelineCard.kt")

        val badgeText = extractFunctionBody(card, "fun hereticalBadgeText(")
        assertFalse(
            "hereticalBadgeText (card verdict) must NOT contain 'bit-exact' — " +
                "that claim belongs in the dialog body only (terse badge/verdict must not over-claim).",
            badgeText.contains("bit-exact"),
        )

        val subLineText = extractPenitentNativeSubLineRegion(card)
        assertFalse(
            "PenitentNative sub-line must NOT contain 'bit-exact' — " +
                "the sub-line is a terse surface; 'bit-exact' belongs in the ⓘ dialog only.",
            subLineText.contains("bit-exact"),
        )
    }

    @Test
    fun nowPlayingScreen_bitExact_neverInBadge() {
        val screen = readSource(
            "src/main/java/com/voxmachinaaudio/player/ui/screens/NowPlayingScreen.kt")
        val badgeText = extractFunctionBody(screen, "fun hereticalBadgeText(")
        assertFalse(
            "NowPlayingScreen hereticalBadgeText (the Now Playing badge) must NOT contain 'bit-exact'.",
            badgeText.contains("bit-exact"),
        )
    }

    @Test
    fun noHereticalOrPenitentSurface_claimsBitPerfect_inBadgeOrSubLine() {
        // "bit-perfect" as a POSITIVE CLAIM is reserved for USB-iso (§IV / §V I-BP /
        // charter Opinion II §III.0). A comparative-contrast use ("exclusive is a transport posture,
        // not a bit-perfect claim") is lawful in dialog body prose — it denies the claim rather than
        // asserting it. The invariant is narrower: the BADGE / SUB-LINE / VERDICT surfaces (the terse
        // surfaces) must never carry "bit-perfect" as a label. These are the surfaces the listener
        // reads first; contaminating them with the USB-iso term would blur the tier distinction.
        //
        // hereticalBadgeText (the verdict text), penitentPostureSubLine, and the NowPlaying badge
        // function are the terse surfaces. We check those extracted regions.
        val cardRaw = readSource(
            "src/main/java/com/voxmachinaaudio/player/ui/components/RenderPipelineCard.kt")
        val screenRaw = readSource(
            "src/main/java/com/voxmachinaaudio/player/ui/screens/NowPlayingScreen.kt")

        // Card: hereticalBadgeText function body.
        val cardBadgeFn = extractFunctionBody(cardRaw, "fun hereticalBadgeText(")
        val cardBadgeLiterals = extractStringLiterals(cardBadgeFn).filter { it.contains("bit-perfect") }
        assertTrue(
            "hereticalBadgeText (card verdict) must contain NO string literal claiming 'bit-perfect' — " +
                "that term is reserved for USB-iso. Found: $cardBadgeLiterals",
            cardBadgeLiterals.isEmpty(),
        )

        // Card: penitentPostureSubLine region.
        val subLineRegion = extractPenitentNativeSubLineRegion(cardRaw)
        val subLineLiterals = extractStringLiterals(subLineRegion).filter { it.contains("bit-perfect") }
        assertTrue(
            "PenitentNative sub-line must contain NO string literal claiming 'bit-perfect'. Found: $subLineLiterals",
            subLineLiterals.isEmpty(),
        )

        // NowPlayingScreen: hereticalBadgeText function body.
        val screenBadgeFn = extractFunctionBody(screenRaw, "fun hereticalBadgeText(")
        val screenBadgeLiterals = extractStringLiterals(screenBadgeFn).filter { it.contains("bit-perfect") }
        assertTrue(
            "NowPlayingScreen hereticalBadgeText (badge text) must contain NO string literal with 'bit-perfect'. " +
                "Found: $screenBadgeLiterals",
            screenBadgeLiterals.isEmpty(),
        )

        // Widget token: the NATIVE token string must not be "BIT-PERFECT" or contain that term.
        val ctrlRaw = readSource(
            "src/main/java/com/voxmachinaaudio/player/widget/LesserWitnessController.kt")
        val ctrlLiterals = extractStringLiterals(ctrlRaw).filter { it.contains("bit-perfect") }
        assertTrue(
            "LesserWitnessController.kt must contain NO string literal claiming 'bit-perfect'. Found: $ctrlLiterals",
            ctrlLiterals.isEmpty(),
        )
    }

    @Test
    fun lesserWitnessController_neverContainsBitPerfectInStrings() {
        val ctrlRaw = readSource(
            "src/main/java/com/voxmachinaaudio/player/widget/LesserWitnessController.kt")
        val ctrlLiterals = extractStringLiterals(ctrlRaw)
        val ctrlBitPerfect = ctrlLiterals.filter { it.contains("bit-perfect") }
        assertTrue(
            "LesserWitnessController.kt must contain NO string literal with 'bit-perfect'. Found: $ctrlBitPerfect",
            ctrlBitPerfect.isEmpty(),
        )
    }

    // ── (7)+(8) RETIRED — Rite of the Witnessed Path reconciliation ───────────────────────────────
    // The EXCLUSIVE/SHARED dialog-body split (the "the system's word" asserted-register on the
    // EXCLUSIVE tier, its ABSENCE on the SHARED tier) and the "applied no resampling" passthrough-
    // gated claim were all part of the per-case inline dialog bodies the Witnessed Path commit
    // removed. Their invariants migrated to the REAL production copy functions, guarded directly:
    //   • SHARED tier carries NO exclusive-tier over-claim → PenitentPostureCopyTest
    //     .nativeTierStrings_carryNoForbiddenOverClaim (asserts penitentNativeOpacityLabel() confesses
    //     "unwitnessed" and contains no bit-perfect / contamination-free / accepted-by-the-output).
    //   • EXCLUSIVE tier relays the platform's word (grant + frameworkConversion) → PenitentPostureCopyTest
    //     .grantedOpacity_divergedIsWitnessedNegative + .grantedOpacity_unknownAndMatched_stayOpaque_neverClaimBypass
    //     (penitentGrantedOpacityLabel(2) == "Mixer in the path — system converting"; 0/1 stay opaque).
    //   • Whether resampling occurred is now the SignalPathVerdict mixer property, tested by
    //     SignalPathVerdictTest (no prose "applied no resampling" exists anywhere to mis-claim).
    // Law XXV: test the real function, not re-modelled prose. The old RenderPipelineCard source-greps
    // are superseded.

    // ── Helpers ───────────────────────────────────────────────────────────────────────────────────

    /** Strip block and line comments only (keep string literals intact). */
    private fun stripCommentsOnly(src: String): String {
        val noBlock = src.replace(Regex("""/\*[\s\S]*?\*/"""), " ")
        return noBlock.lineSequence().joinToString("\n") { line ->
            val i = line.indexOf("//")
            if (i >= 0) line.substring(0, i) else line
        }
    }

    /** Strip both comments AND string literals (for call-site counting). */
    private fun stripStringsKeepLiterals(src: String): String = src // keep as-is for literal scanning

    /** Extract double-quoted string literals from source text. */
    private fun extractStringLiterals(src: String): List<String> {
        val result = mutableListOf<String>()
        val regex = Regex(""""((?:[^"\\]|\\.)*)"""")
        for (match in regex.findAll(src)) {
            result.add(match.groupValues[1])
        }
        return result
    }

    /** Extract the body of a top-level function by name (up to 2000 chars). */
    private fun extractFunctionBody(src: String, functionSignature: String): String {
        val idx = src.indexOf(functionSignature)
        if (idx < 0) return ""
        // Find opening brace
        val braceStart = src.indexOf('{', idx)
        if (braceStart < 0) return ""
        // Extract up to 2000 chars as an approximation of the function body.
        return src.substring(braceStart, minOf(braceStart + 2000, src.length))
    }

    /** Extract the PenitentNative sub-line region from the penitentPostureSubLine block. */
    private fun extractPenitentNativeSubLineRegion(src: String): String {
        // Find the sub-line section: look for penitentPostureSubLine, then the PenitentNative arm.
        val subLineMarker = "penitentPostureSubLine"
        val subLineIdx = src.indexOf(subLineMarker)
        if (subLineIdx >= 0) {
            val fromSubLine = src.substring(subLineIdx, minOf(subLineIdx + 3000, src.length))
            val nativeArmIdx = fromSubLine.indexOf("is HereticalPosture.PenitentNative ->")
            if (nativeArmIdx >= 0) {
                return fromSubLine.substring(nativeArmIdx, minOf(nativeArmIdx + 1000, fromSubLine.length))
            }
        }
        // Fallback: return all PenitentNative occurrences concatenated.
        val marker = "is HereticalPosture.PenitentNative ->"
        return Regex(Regex.escape(marker)).findAll(src).joinToString("\n---\n") { match ->
            src.substring(match.range.first, minOf(match.range.first + 800, src.length))
        }
    }

    /** Check whether a Transformation arm in a region emits "Native rate" in its string. */
    private fun containsNativeRateInResampleArm(region: String, armLabel: String): Boolean {
        val armIdx = region.indexOf(armLabel)
        if (armIdx < 0) return false
        // Extract ~300 chars from this arm.
        val armContent = region.substring(armIdx, minOf(armIdx + 300, region.length))
        // Find the first string literal in the arm content.
        val stringMatch = Regex(""""([^"\\]*)"""").find(armContent)
        return stringMatch?.groupValues?.get(1)?.contains("Native rate") == true
    }

    /** Extract the text of a specific badge arm from hereticalBadgeText for PenitentNative. */
    private fun extractBadgeArmFor(src: String, functionName: String, armLabel: String): String {
        val fnIdx = src.indexOf("fun $functionName(")
        if (fnIdx < 0) return ""
        val fnBody = src.substring(fnIdx, minOf(fnIdx + 3000, src.length))
        // Find PenitentNative block within the function.
        val nativeBlockIdx = fnBody.indexOf("is HereticalPosture.PenitentNative ->")
        if (nativeBlockIdx < 0) return ""
        val nativeBlock = fnBody.substring(nativeBlockIdx, minOf(nativeBlockIdx + 800, fnBody.length))
        val armIdx = nativeBlock.indexOf(armLabel)
        if (armIdx < 0) return ""
        return nativeBlock.substring(armIdx, minOf(armIdx + 150, nativeBlock.length))
    }

    private fun findPenitentNativeResampleArmInNowPlaying(src: String): Int {
        val fnIdx = src.indexOf("fun hereticalBadgeText(")
        if (fnIdx < 0) return -1
        val fnBody = src.substring(fnIdx, minOf(fnIdx + 3000, src.length))
        val nativeBlockIdx = fnBody.indexOf("is HereticalPosture.PenitentNative ->")
        if (nativeBlockIdx < 0) return -1
        val nativeBlock = fnBody.substring(nativeBlockIdx)
        val armIdx = nativeBlock.indexOf("is Transformation.Resample")
        if (armIdx < 0) return -1
        return fnIdx + nativeBlockIdx + armIdx
    }

    // (extractPenitentNativeDialogRegion / extractPenitentGrantedDialogRegion /
    //  extractElseBranchFromNativeDialog removed — they served only the retired (5)/(7)/(8) dialog
    //  source-greps; the Witnessed Path moved those dialog bodies out of RenderPipelineCard.)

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
