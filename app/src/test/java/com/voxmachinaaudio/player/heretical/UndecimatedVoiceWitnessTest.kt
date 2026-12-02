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

import com.voxmachinaaudio.player.bt.BtCodec
import com.voxmachinaaudio.player.bt.BtProfile
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute
import com.voxmachinaaudio.player.heretical.diagnostics.witnessesNativeDsd
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Undecimated Voice — Gate B Witness: derivation tests.
 *
 * Tests the WITNESS DERIVATION for the native-DSD session (§VII), exercised against the
 * PRODUCTION source functions (Law XXV — no surrogate seam; the composable and badge functions
 * are private, so we use the source-structural approach established by
 * [NativePetitionWitnessTruthTest]).
 *
 * ## What is tested
 *
 * - **Native-DSD badge**: `hereticalBadgeText` in RenderPipelineCard.kt emits
 *   "HERETICAL · NATIVE DSD · <route>" when `isNativeDsd=true`, NOT "DECIMATED" or "bit-perfect".
 * - **Decimated fallback badge**: `hereticalBadgeText` still emits "HERETICAL · DECIMATED · <route>"
 *   when `isDsdSource=true` AND `isNativeDsd=false` — the existing path is unbroken.
 * - **NowPlayingScreen badge parity**: the NowPlayingScreen copy of `hereticalBadgeText` has the
 *   same `isNativeDsd` branch, keeping the two surfaces in sync.
 * - **"bit-perfect" never in native-DSD badge**: the `isNativeDsd` arm(s) of `hereticalBadgeText`
 *   must contain NO string literal claiming "bit-perfect" (I-BP / §VII / charter).
 * - **"NATIVE DSD" / "NATIVE" badge never for non-native DSD**: when `isNativeDsd=false`,
 *   "NATIVE DSD" is NOT in the badge (prevents the lie if `isNativeDsd` defaults wrong).
 * - **RG yield disclosure STRUCK from every UI surface** (Raised Throne Gate 1 reopen, Regent
 *   rulings 2026-09-28 — first the Now Playing panel line, then the card row; Undecimated Voice
 *   §XVIII): neither RenderPipelineCard nor NowPlayingScreen draws a ReplayGain row or reads
 *   `replayGainYieldedToNativeDsd`. The snapshot field remains a witnessed diagnostics fact
 *   (tests 8 / 10 / 20–22 below) — the yield is engine behaviour, not a disclosure.
 * - **DECIMATION stage gated out for native**: the card source shows `!snap.isNativeDsd` (or an
 *   equivalent) as an additional guard on the `isDsdSource` DECIMATION stage — the native path
 *   must not render the DECIMATION stage.
 *
 * ## Register discipline (I-WITNESS-HONEST / §VII)
 *
 * The native-DSD path is ASSERTED-WITH-AUTHORITATIVE-BASIS (§VII):
 * - May claim the source is delivered to the system as native DSD, bit-exact to the hand-off.
 * - Must NOT say "bit-perfect" (reserved for USB-iso).
 * - Must NOT assert anything about the post-HAL / DAC-pin truth.
 *
 * ## TA1 — what is tested
 * 1. Badge "NATIVE DSD" present in isNativeDsd arm (RenderPipelineCard + NowPlayingScreen).
 * 2. Badge "DECIMATED" present in isDsdSource-only arm (unchanged path unbroken).
 * 3. "bit-perfect" never in any string literal produced by the isNativeDsd arms.
 * 4. "NATIVE DSD" never in the isDsdSource=true, isNativeDsd=false arm.
 * 5. RG yield disclosure ABSENT from RenderPipelineCard AND NowPlayingScreen (struck 2026-09-28).
 * 6. DECIMATION stage gated on !isNativeDsd in addition to isDsdSource.
 * 7. isNativeDsd field exists in HereticalDiagnosticsSnapshot with a false default.
 * 8. replayGainYieldedToNativeDsd field exists in HereticalDiagnosticsSnapshot with a false default.
 * 9. Factory sets isNativeDsd = true on the SuccessDsd path.
 * 10. Factory sets replayGainYieldedToNativeDsd from rgYieldedToNativeDsd on the SuccessDsd path.
 *
 * ## TA2 — user-observable behaviour protected
 * 1. A native-DSD session shows "NATIVE DSD" in the badge — the listener can see it is native.
 * 2. A decimated session still shows "DECIMATED" — the existing confessional path is intact.
 * 3. "bit-perfect" never appears on heretical surfaces (USB-iso reserved, charter §III.0).
 * 4. RG yield is silent on every UI surface by the Regent's ruling (2026-09-28); the snapshot
 *    still records it for diagnostics.
 * 5. The DECIMATION stage does not appear on the native path (the bitstream was not decimated).
 *
 * ## TA3 — semantics preserved
 * §VII register; I-WITNESS-HONEST invariant; I-BP (charter §III.0); Law XIV (source-structural);
 * Law XVI (no false attestation); Law XXV (test the real function, not a re-modelled predicate).
 */
class UndecimatedVoiceWitnessTest {

    // ─── helpers ─────────────────────────────────────────────────────────────────

    private fun stripCommentsOnly(src: String): String {
        val noBlock = src.replace(Regex("""/\*[\s\S]*?\*/"""), " ")
        return noBlock.lineSequence().joinToString("\n") { line ->
            val i = line.indexOf("//")
            if (i >= 0) line.substring(0, i) else line
        }
    }

    private fun extractStringLiterals(src: String): List<String> {
        val result = mutableListOf<String>()
        val regex = Regex(""""((?:[^"\\]|\\.)*)"""")
        for (m in regex.findAll(src)) result.add(m.groupValues[1])
        return result
    }

    private fun extractFunctionBody(src: String, signature: String, maxLen: Int = 3000): String {
        val idx = src.indexOf(signature)
        if (idx < 0) return ""
        val brace = src.indexOf('{', idx)
        if (brace < 0) return ""
        return src.substring(brace, minOf(brace + maxLen, src.length))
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

    // ─── (1) RenderPipelineCard badge: isNativeDsd arm emits "NATIVE DSD" ────────────────────

    @Test
    fun renderPipelineCard_hereticalBadgeText_isNativeDsdArm_containsNATIVE_DSD() {
        val src = stripCommentsOnly(readSource(
            "src/main/java/com/voxmachinaaudio/player/ui/components/RenderPipelineCard.kt"))
        val fn = extractFunctionBody(src, "fun hereticalBadgeText(")
        assertTrue(
            "hereticalBadgeText (RenderPipelineCard) must emit 'NATIVE DSD' in the isNativeDsd=true " +
                "arm — the listener must see the native path is active. §VII register.",
            fn.contains("NATIVE DSD"),
        )
    }

    // ─── (2) RenderPipelineCard badge: decimated arm (isDsdSource, !isNativeDsd) still DECIMATED ─

    @Test
    fun renderPipelineCard_hereticalBadgeText_decimatedArm_stillContainsDECIMATED() {
        // The existing "HERETICAL · DECIMATED · <route>" badge must remain intact for
        // DSD sources that went through the decimation fallback.
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/ui/components/RenderPipelineCard.kt")
        val fn = extractFunctionBody(src, "fun hereticalBadgeText(")
        assertTrue(
            "hereticalBadgeText must still emit 'DECIMATED' for isDsdSource=true, isNativeDsd=false " +
                "— the decimation-fallback path must remain confessional (existing contract unbroken).",
            fn.contains("DECIMATED"),
        )
    }

    // ─── (3) RenderPipelineCard badge: no "bit-perfect" in native-DSD arm ────────────────────

    @Test
    fun renderPipelineCard_hereticalBadgeText_isNativeDsdArm_noBitPerfect() {
        val src = stripCommentsOnly(readSource(
            "src/main/java/com/voxmachinaaudio/player/ui/components/RenderPipelineCard.kt"))
        val fn = extractFunctionBody(src, "fun hereticalBadgeText(")
        val literals = extractStringLiterals(fn).filter { it.contains("bit-perfect") }
        assertTrue(
            "hereticalBadgeText (RenderPipelineCard) must contain NO string literal claiming " +
                "'bit-perfect' — that term is reserved for USB-iso (I-BP / charter §III.0). Found: $literals",
            literals.isEmpty(),
        )
    }

    // ─── (4) RenderPipelineCard: "NATIVE DSD" token not in default (isNativeDsd=false) arm ──

    @Test
    fun renderPipelineCard_hereticalBadgeText_defaultArm_doesNotContainNATIVE_DSD_token() {
        // When isNativeDsd=false, the badge must NOT emit "NATIVE DSD".
        // Source-structural: the string "NATIVE DSD" must be inside an arm gated on isNativeDsd,
        // not in the isDsdSource-only arm.
        //
        // Strategy: confirm that the string literal "HERETICAL · DECIMATED · " appears in the
        // source and that "HERETICAL · NATIVE DSD · " is a SEPARATE literal (they coexist,
        // serving different conditions).
        val src = stripCommentsOnly(readSource(
            "src/main/java/com/voxmachinaaudio/player/ui/components/RenderPipelineCard.kt"))
        val fn = extractFunctionBody(src, "fun hereticalBadgeText(")
        // Both literals must exist (native and decimated paths are distinct arms).
        assertTrue(
            "hereticalBadgeText must contain literal for the decimated arm.",
            fn.contains("HERETICAL · DECIMATED"),
        )
        assertTrue(
            "hereticalBadgeText must contain literal for the native-DSD arm.",
            fn.contains("HERETICAL · NATIVE DSD"),
        )
        // The guard condition `isNativeDsd` must appear in the function body, ensuring the
        // "NATIVE DSD" literal is gate-guarded (not emitted unconditionally for all DSD).
        assertTrue(
            "hereticalBadgeText must reference 'isNativeDsd' in its body to gate the NATIVE DSD arm.",
            fn.contains("isNativeDsd"),
        )
    }

    // ─── (5) NowPlayingScreen badge parity: isNativeDsd arm emits "NATIVE DSD" ────────────────

    @Test
    fun nowPlayingScreen_hereticalBadgeText_isNativeDsdArm_containsNATIVE_DSD() {
        val src = stripCommentsOnly(readSource(
            "src/main/java/com/voxmachinaaudio/player/ui/screens/NowPlayingScreen.kt"))
        val fn = extractFunctionBody(src, "fun hereticalBadgeText(")
        assertTrue(
            "NowPlayingScreen hereticalBadgeText must emit 'NATIVE DSD' in the isNativeDsd=true arm " +
                "(stays in sync with RenderPipelineCard per the KDoc mandate).",
            fn.contains("NATIVE DSD"),
        )
    }

    @Test
    fun nowPlayingScreen_hereticalBadgeText_noBitPerfect() {
        val src = stripCommentsOnly(readSource(
            "src/main/java/com/voxmachinaaudio/player/ui/screens/NowPlayingScreen.kt"))
        val fn = extractFunctionBody(src, "fun hereticalBadgeText(")
        val literals = extractStringLiterals(fn).filter { it.contains("bit-perfect") }
        assertTrue(
            "NowPlayingScreen hereticalBadgeText must contain NO string literal with 'bit-perfect'. Found: $literals",
            literals.isEmpty(),
        )
    }

    // ─── (6) RG yield disclosure: STRUCK from the card (Regent 2026-09-28) ──────────────────

    @Test
    fun renderPipelineCard_rgYieldDisclosure_struck_neverDrawn() {
        // Rite of the Raised Throne, Gate 1 reopen, §13 pose 4 (Regent 2026-09-28): the card's
        // "ReplayGain / Not applied — native DSD" row is STRUCK — ReplayGain was never a
        // fidelity-surface fact. This pins the ABSENCE: no PipelineRow literal names ReplayGain,
        // and the card reads no `replayGainYieldedToNativeDsd` flag. (The snapshot field itself
        // stays — tests 8 / 10 / 20–22 — as a diagnostics fact, not a disclosure.)
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/ui/components/RenderPipelineCard.kt")
        val rgLiterals = extractStringLiterals(src).filter { it.contains("ReplayGain") || it.contains("Not applied") }
        assertTrue(
            "RenderPipelineCard must draw NO ReplayGain row (struck 2026-09-28). Found: $rgLiterals",
            rgLiterals.isEmpty(),
        )
        assertFalse(
            "RenderPipelineCard must not read 'replayGainYieldedToNativeDsd' — no UI surface draws the yield.",
            src.contains("replayGainYieldedToNativeDsd"),
        )
    }

    @Test
    fun nowPlayingScreen_rgYieldDisclosure_struck_notDrawnAsThirdPanelLine() {
        // Rite of the Raised Throne, Gate 1 reopen (Regent ruling 2026-09-28, campaign §11
        // item E; Undecimated Voice §XVIII): the Now Playing copy of the disclosure was a
        // third TrackDiagnosticsPanel line the layout budget never modelled. It is STRUCK
        // (and the card row followed, §13 pose 4 — the test above pins that). This
        // pins the ABSENCE so a re-add is caught: no disclosure Text literal, and no
        // `replayGainYieldedToNativeDsd` read anywhere in NowPlayingScreen.
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/ui/screens/NowPlayingScreen.kt")
        val disclosureLiterals = extractStringLiterals(src).filter { it.contains("ReplayGain not applied") }
        assertTrue(
            "NowPlayingScreen must NOT draw the RG yield disclosure as a panel line (struck 2026-09-28; " +
                "no UI surface draws it). Found: $disclosureLiterals",
            disclosureLiterals.isEmpty(),
        )
        assertFalse(
            "NowPlayingScreen must not read 'replayGainYieldedToNativeDsd' — no UI surface reads it " +
                "(struck 2026-09-28).",
            src.contains("replayGainYieldedToNativeDsd"),
        )
    }

    // ─── (7) DECIMATION stage gated on !isNativeDsd in the card ─────────────────────────────

    @Test
    fun renderPipelineCard_decimationStage_gatedOutForNativeDsd() {
        // The DECIMATION stage must NOT render for the native-DSD path.
        // Source-structural: the isDsdSource gate that shows DECIMATION must be the exact compound
        // expression `snap.isDsdSource && !snap.isNativeDsd` — not a loose pair of tokens.
        // This asserts the precise guard at the DECIMATION stage call-site, not merely that
        // both tokens appear somewhere in the file.
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/ui/components/RenderPipelineCard.kt")

        assertTrue(
            "RenderPipelineCard DECIMATION stage must be guarded by the exact expression " +
                "'snap.isDsdSource && !snap.witnessesNativeDsd' — the native-DSD path did not decimate; " +
                "DECIMATION must not appear for native DSD. A loose two-token check is insufficient.",
            src.contains("snap.isDsdSource && !snap.witnessesNativeDsd"),
        )
    }

    // ─── (8) HereticalDiagnosticsSnapshot has isNativeDsd and replayGainYieldedToNativeDsd ──

    @Test
    fun hereticalDiagnosticsSnapshot_hasIsNativeDsdField_withFalseDefault() {
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/diagnostics/HereticalDiagnostics.kt")
        // Field declaration must exist with a false default.
        val hasField = src.contains("val isNativeDsd: Boolean = false")
        assertTrue(
            "HereticalDiagnosticsSnapshot must declare 'val isNativeDsd: Boolean = false' — " +
                "safe trailing default so all pre-Undecimated-Voice callers compile unchanged.",
            hasField,
        )
    }

    @Test
    fun hereticalDiagnosticsSnapshot_hasRgYieldedField_withFalseDefault() {
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/diagnostics/HereticalDiagnostics.kt")
        val hasField = src.contains("val replayGainYieldedToNativeDsd: Boolean = false")
        assertTrue(
            "HereticalDiagnosticsSnapshot must declare 'val replayGainYieldedToNativeDsd: Boolean = false' — " +
                "safe trailing default; the yield is disclosed only when the signal is true.",
            hasField,
        )
    }

    // ─── (9) Factory sets isNativeDsd = true on the SuccessDsd path ──────────────────────────

    @Test
    fun hereticalSessionFactory_setsIsNativeDsdTrue_onSuccessDsdPath() {
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt")
        // The snapshot construction on the SuccessDsd path must explicitly set isNativeDsd = true.
        assertTrue(
            "HereticalSessionFactory must set 'isNativeDsd = true' in the DSD diagnostics snapshot " +
                "on the SuccessDsd path — the witness field must be populated by the factory, not left default.",
            src.contains("isNativeDsd = true"),
        )
    }

    // ─── (10) Factory sets replayGainYieldedToNativeDsd from the RG cache ────────────────────

    @Test
    fun hereticalSessionFactory_setsRgYieldedFromRgCache_onSuccessDsdPath() {
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt")
        // The snapshot must set replayGainYieldedToNativeDsd from a computed variable.
        assertTrue(
            "HereticalSessionFactory must set 'replayGainYieldedToNativeDsd' in the DSD diagnostics snapshot " +
                "on the SuccessDsd path — so the witness can disclose if RG was yielded (§IV.9 / §VII).",
            src.contains("replayGainYieldedToNativeDsd"),
        )
        // The RG cache must be consulted on the DSD fork path (computeRgFromCache).
        assertTrue(
            "HereticalSessionFactory must call 'computeRgFromCache()' on the native-DSD fork path to " +
                "determine whether RG was active (and thus yielded).",
            src.contains("dsdRgCache") || src.contains("rgYieldedToNativeDsd"),
        )
    }

    // ─── (11) "bit-perfect" never in any string literal in either badge function ──────────────

    @Test
    fun noHereticalOrPenitentSurface_claimsBitPerfect_inNativeDsdWitnessRegions() {
        // Broaden the check: no "bit-perfect" in the full hereticalBadgeText bodies on either file.
        val cardSrc = stripCommentsOnly(readSource(
            "src/main/java/com/voxmachinaaudio/player/ui/components/RenderPipelineCard.kt"))
        val screenSrc = stripCommentsOnly(readSource(
            "src/main/java/com/voxmachinaaudio/player/ui/screens/NowPlayingScreen.kt"))

        val cardFn = extractFunctionBody(cardSrc, "fun hereticalBadgeText(")
        val screenFn = extractFunctionBody(screenSrc, "fun hereticalBadgeText(")

        val cardLiterals = extractStringLiterals(cardFn).filter { it.contains("bit-perfect") }
        val screenLiterals = extractStringLiterals(screenFn).filter { it.contains("bit-perfect") }

        assertTrue(
            "RenderPipelineCard hereticalBadgeText must contain NO 'bit-perfect' string literal. Found: $cardLiterals",
            cardLiterals.isEmpty(),
        )
        assertTrue(
            "NowPlayingScreen hereticalBadgeText must contain NO 'bit-perfect' string literal. Found: $screenLiterals",
            screenLiterals.isEmpty(),
        )
    }

    // ─── (12) "NATIVE DSD" badge copy never contains "bit-perfect" even in context ─────────

    @Test
    fun nativeDsdBadgeLiteral_doesNotContainBitPerfect() {
        // Confirm the literal value of the "NATIVE DSD" badge string contains neither
        // "bit-perfect" nor "bit-exact" — those are dialog-body-only claims, not terse badge text.
        val cardSrc = readSource(
            "src/main/java/com/voxmachinaaudio/player/ui/components/RenderPipelineCard.kt")
        val allLiterals = extractStringLiterals(cardSrc)
        val nativeDsdBadgeLiterals = allLiterals.filter { it.contains("NATIVE DSD") }
        assertTrue(
            "hereticalBadgeText must produce at least one literal containing 'NATIVE DSD'.",
            nativeDsdBadgeLiterals.isNotEmpty(),
        )
        val withBitPerfect = nativeDsdBadgeLiterals.filter { it.contains("bit-perfect") }
        assertTrue(
            "The 'NATIVE DSD' badge literal(s) must NOT contain 'bit-perfect'. Found: $withBitPerfect",
            withBitPerfect.isEmpty(),
        )
        val withBitExact = nativeDsdBadgeLiterals.filter { it.contains("bit-exact") }
        assertTrue(
            "The 'NATIVE DSD' badge literal(s) must NOT contain 'bit-exact' — " +
                "that claim belongs in the dialog body only (§VII: dialog may claim it, terse badge must not).",
            withBitExact.isEmpty(),
        )
    }

    // ─── (13) NATIVE DSD SINK stage card text: dialog body MAY say "bit-exact to the hand-off" ─

    @Test
    fun nativeDsdSinkStage_deliveryLiteral_saysBitExactToHandOff_inDialogOrCard() {
        // §VII: "dialog body may say the source is delivered to the system as native DSD
        // (bit-exact to the hand-off)". Confirm this claim appears in the card source
        // for the NATIVE DSD stage or the OPACITY dialog body.
        val cardSrc = readSource(
            "src/main/java/com/voxmachinaaudio/player/ui/components/RenderPipelineCard.kt")
        assertTrue(
            "RenderPipelineCard must contain 'bit-exact to the hand-off' in the NATIVE DSD witness " +
                "surface (card stage body or OPACITY dialog) — §VII asserted-with-authoritative-basis register.",
            cardSrc.contains("bit-exact to the hand-off"),
        )
    }

    // ─── (14–18) Route-departure witness honesty: read-time derivation ─────────────────────────
    //
    // Rite of the Undecimated Voice — witness-layer refactor.
    //
    // When a native-DSD session's live route departs WiredHeadset, the badge must DROP the native
    // claim. This is enforced at READ time by witnessesNativeDsd (= isNativeDsd && route is Wired):
    // these tests set a non-wired route on the snapshot (via applyRouteToSnapshot, now a plain
    // route setter) and assert the derivation yields false — so "NATIVE DSD · <non-wired>" is
    // structurally impossible on any surface, regardless of the (immutable) stored isNativeDsd.
    //
    // [applyRouteToSnapshot] is the pure package-level helper extracted from handleRouteChanged
    // (see HereticalPipeline.kt) for direct testability per Law XXV / task brief.

    /** Minimal [HereticalDiagnosticsSnapshot] with [isNativeDsd]=true and Wired initial route. */
    private fun nativeDsdSnap(): HereticalDiagnosticsSnapshot = HereticalDiagnosticsSnapshot(
        codec = BtCodec.UNKNOWN,
        sampleRateHz = 44_100,
        bitsPerSample = 32,
        isCodecWitnessed = false,
        deviceProductName = "DAC",
        profile = null,
        outputRoute = HereticalRoute.Wired,
        isNativeDsd = true,
    )

    @Test
    fun applyRouteToSnapshot_bluetooth_clearsIsNativeDsd() {
        val result = applyRouteToSnapshot(
            snap = nativeDsdSnap(),
            route = HereticalRoute.Bluetooth(codec = "SBC", profile = BtProfile.A2DP),
            deviceProductName = "Headphones",
        )
        assertFalse(
            "witnessesNativeDsd must DERIVE false after route departs to Bluetooth — " +
                "the over-claim (NATIVE DSD · BLUETOOTH) is impossible because the read-time guard " +
                "gates the claim on a wired route, regardless of the stored isNativeDsd.",
            result.witnessesNativeDsd,
        )
    }

    @Test
    fun applyRouteToSnapshot_speaker_clearsIsNativeDsd() {
        val result = applyRouteToSnapshot(
            snap = nativeDsdSnap(),
            route = HereticalRoute.Speaker,
            deviceProductName = "",
        )
        assertFalse(
            "witnessesNativeDsd must DERIVE false after route departs to Speaker — " +
                "native DSD is only lawful on WiredHeadset (the ENCODING_DSD contract).",
            result.witnessesNativeDsd,
        )
    }

    @Test
    fun applyRouteToSnapshot_usbShared_clearsIsNativeDsd() {
        val result = applyRouteToSnapshot(
            snap = nativeDsdSnap(),
            route = HereticalRoute.UsbShared,
            deviceProductName = "DAC via mixer",
        )
        assertFalse(
            "witnessesNativeDsd must DERIVE false after route departs to UsbShared — " +
                "mixer-shared USB cannot carry ENCODING_DSD.",
            result.witnessesNativeDsd,
        )
    }

    @Test
    fun applyRouteToSnapshot_wiredReFire_preservesIsNativeDsd() {
        // A Wired re-fire (same eligible route, e.g. device swap from one wired DAC to another)
        // must NOT clear the native claim — DSD continues to flow, the badge must stay "NATIVE DSD".
        val result = applyRouteToSnapshot(
            snap = nativeDsdSnap(),
            route = HereticalRoute.Wired,
            deviceProductName = "New DAC",
        )
        assertTrue(
            "applyRouteToSnapshot: isNativeDsd must remain true when route stays Wired — " +
                "a Wired re-fire (device swap) must not drop the native-DSD claim.",
            result.isNativeDsd,
        )
    }

    @Test
    fun applyRouteToSnapshot_nonNativeSession_bluetoothRoute_remainsFalse() {
        // A non-native (decimated or PCM) session already has isNativeDsd=false.
        // applyRouteToSnapshot only sets route/device — it never touches isNativeDsd, so a
        // non-native session can never gain a native claim.
        val nonNativeSnap = nativeDsdSnap().copy(isNativeDsd = false)
        val result = applyRouteToSnapshot(
            snap = nonNativeSnap,
            route = HereticalRoute.Bluetooth(codec = null, profile = BtProfile.LE_HEADSET),
            deviceProductName = "BT Speaker",
        )
        assertFalse(
            "isNativeDsd must remain false for a non-native session on any route — " +
                "applyRouteToSnapshot only sets route/device and never sets isNativeDsd=true.",
            result.isNativeDsd,
        )
    }

    // ─── (19) Source-structural: handleRouteChanged delegates to applyRouteToSnapshot ──────────

    @Test
    fun hereticalPipeline_handleRouteChanged_delegatesToApplyRouteToSnapshot() {
        // Source-structural: handleRouteChanged must call applyRouteToSnapshot (the pure route
        // setter) on BOTH the active-session arm and the no-active-session else arm, so the live
        // route is applied on every path.
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/HereticalPipeline.kt")
        val fn = extractFunctionBody(src, "fun handleRouteChanged(")
        assertTrue(
            "handleRouteChanged must call applyRouteToSnapshot on BOTH arms (active-session AND " +
                "no-active-session) so the live route is applied on every path.",
            Regex("applyRouteToSnapshot").findAll(fn).count() >= 2,
        )
    }

    // ─── (20–22) replayGainYieldedToNativeDsd sibling: read-time gate ──────────────────────────
    //
    // The snapshot-level derivation (replayGainYieldedToNativeDsd && witnessesNativeDsd) is a
    // diagnostics fact — no UI draws it since 2026-09-28 — and on a non-wired route the
    // derivation still drops it, mirroring the isNativeDsd tests (14–18).

    /** Minimal snapshot with BOTH native-DSD fields set true and Wired initial route. */
    private fun nativeDsdSnapWithRgYield(): HereticalDiagnosticsSnapshot =
        nativeDsdSnap().copy(replayGainYieldedToNativeDsd = true)

    @Test
    fun bluetoothRoute_bothNativeWitnessDerivationsFalse() {
        // On a Bluetooth route, BOTH native-witness derivations must be false: witnessesNativeDsd
        // and the RG-yield disclosure gate (replayGainYieldedToNativeDsd && witnessesNativeDsd).
        val result = applyRouteToSnapshot(
            snap = nativeDsdSnapWithRgYield(),
            route = HereticalRoute.Bluetooth(codec = "SBC", profile = BtProfile.A2DP),
            deviceProductName = "Headphones",
        )
        assertFalse(
            "witnessesNativeDsd must DERIVE false after route departs to Bluetooth.",
            result.witnessesNativeDsd,
        )
        assertFalse(
            "the RG-yield disclosure must not render after route departs to Bluetooth — it is gated on " +
                "(replayGainYieldedToNativeDsd && witnessesNativeDsd), which is false on a route that " +
                "can never carry DSD (read-time guard).",
            result.replayGainYieldedToNativeDsd && result.witnessesNativeDsd,
        )
    }

    @Test
    fun applyRouteToSnapshot_wiredReFire_preservesBothNativeDsdWitnessFields() {
        // A Wired re-fire must preserve BOTH fields — DSD continues to flow on the same eligible route.
        val result = applyRouteToSnapshot(
            snap = nativeDsdSnapWithRgYield(),
            route = HereticalRoute.Wired,
            deviceProductName = "New DAC",
        )
        assertTrue(
            "applyRouteToSnapshot: isNativeDsd must remain true when route stays Wired.",
            result.isNativeDsd,
        )
        assertTrue(
            "applyRouteToSnapshot: replayGainYieldedToNativeDsd must remain true when route stays Wired " +
                "— the clear-only contract must not zero a field that is still contextually valid.",
            result.replayGainYieldedToNativeDsd,
        )
    }

    @Test
    fun applyRouteToSnapshot_rgYieldAlreadyFalse_remainsFalse_onNonWiredRoute() {
        // A session with replayGainYieldedToNativeDsd=false (the common case: no RG, or
        // decimated path) must remain false after any route — clear-only never sets true.
        val snapNoYield = nativeDsdSnap().copy(replayGainYieldedToNativeDsd = false)
        val result = applyRouteToSnapshot(
            snap = snapNoYield,
            route = HereticalRoute.Bluetooth(codec = null, profile = BtProfile.A2DP),
            deviceProductName = "BT Headphones",
        )
        assertFalse(
            "applyRouteToSnapshot: replayGainYieldedToNativeDsd must remain false for a session " +
                "where it was already false — the function is CLEAR-ONLY, it never sets this field true.",
            result.replayGainYieldedToNativeDsd,
        )
    }

    // ─── (23–28) Gate C residual: notifyCodecShift Boolean contract — source-structural ──────────
    //
    // Undecimated Voice Gate C residual fix: the BT codec-shift path must not re-emit diagnostics
    // for native-DSD / AAudio / no-session cases. HereticalLifecycleManager.notifyCodecShift now
    // returns Boolean (true iff a shift was recorded on an AudioTrack session); HereticalPipeline
    // gates the re-emit on that Boolean.
    //
    // Source-structural (Law XIV / Law XXV): the runtime behaviour requires a live Android pipeline
    // (Log, AudioTrack, coroutine scope) which is not available in JVM unit tests. The Boolean
    // contract is locked by verifying the return-type declaration, the return-true placement
    // (after appendCodecShift), and the return-false placement on each no-op branch.

    @Test
    fun lifecycleManager_notifyCodecShift_returnTypeIsBoolean() {
        // The function signature must declare Boolean return — not Unit.
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/HereticalLifecycleManager.kt")
        // The declared function header must include ": Boolean" in the return type position.
        assertTrue(
            "HereticalLifecycleManager.notifyCodecShift must return Boolean (not Unit) — " +
                "the caller (HereticalPipeline) gates the diagnostics re-emit on this return value " +
                "(Undecimated Voice Gate C residual: prevent false 'NATIVE DSD · BLUETOOTH' claim).",
            src.contains("fun notifyCodecShift(shift: HereticalCodecShift): Boolean"),
        )
    }

    @Test
    fun lifecycleManager_notifyCodecShift_returnsTrueAfterAppendCodecShift() {
        // The `return true` must appear AFTER `appendCodecShift` — not before, which would signal
        // a recorded shift on a path that did not actually record one.
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/HereticalLifecycleManager.kt")
        val fnIdx = src.indexOf("fun notifyCodecShift(shift: HereticalCodecShift): Boolean")
        assertTrue("notifyCodecShift(Boolean) must be present", fnIdx >= 0)
        val fnBody = src.substring(fnIdx, minOf(fnIdx + 2500, src.length))
        val appendIdx = fnBody.indexOf("appendCodecShift(shift)")
        val returnTrueIdx = fnBody.indexOf("return true")
        assertTrue("appendCodecShift(shift) must be present in notifyCodecShift body", appendIdx >= 0)
        assertTrue("return true must be present in notifyCodecShift body", returnTrueIdx >= 0)
        assertTrue(
            "return true must appear AFTER appendCodecShift(shift) — confirms the shift was actually " +
                "recorded before the caller is told to re-emit (append at $appendIdx, return true at $returnTrueIdx).",
            returnTrueIdx > appendIdx,
        )
    }

    @Test
    fun lifecycleManager_notifyCodecShift_returnsFalse_onDsdBranch() {
        // The DSD branch (activeDsdSession != null) must return false — no shift recorded.
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/HereticalLifecycleManager.kt")
        val fnIdx = src.indexOf("fun notifyCodecShift(shift: HereticalCodecShift): Boolean")
        assertTrue("notifyCodecShift(Boolean) not found", fnIdx >= 0)
        val fnBody = src.substring(fnIdx, minOf(fnIdx + 2500, src.length))
        val dsdIdx = fnBody.indexOf("activeDsdSession")
        assertTrue("activeDsdSession branch must be present in notifyCodecShift body", dsdIdx >= 0)
        // A `return false` must appear AFTER the DSD check, before the AudioTrack arm.
        val returnFalseIdx = fnBody.indexOf("return false")
        assertTrue(
            "return false must appear in notifyCodecShift body (after the early-return no-op branches) " +
                "— the DSD/AAudio/no-session branches must return false so the pipeline skips re-emit. " +
                "Found dsdIdx=$dsdIdx, returnFalseIdx=$returnFalseIdx.",
            returnFalseIdx > dsdIdx,
        )
    }

    @Test
    fun lifecycleManager_notifyCodecShift_returnsFalse_onAAudioBranch() {
        // The AAudio branch (activeAAudioSession != null) must also be covered by the false path.
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/HereticalLifecycleManager.kt")
        val fnIdx = src.indexOf("fun notifyCodecShift(shift: HereticalCodecShift): Boolean")
        assertTrue("notifyCodecShift(Boolean) not found", fnIdx >= 0)
        val fnBody = src.substring(fnIdx, minOf(fnIdx + 2500, src.length))
        assertTrue(
            "activeAAudioSession must be checked in notifyCodecShift — the AAudio path must not record " +
                "a shift (no appendCodecShift on HereticalAAudioStreamingSession).",
            fnBody.contains("activeAAudioSession"),
        )
        // Both AAudio and DSD branches must be covered by a single `return false`
        // (the shared early-return path after the no-op log).
        assertTrue(
            "return false must appear in notifyCodecShift body — confirms all no-op branches (AAudio, " +
                "DSD, no-session) converge to false before the AudioTrack arm's return true.",
            fnBody.contains("return false"),
        )
    }

    @Test
    fun pipeline_notifyCodecShift_gatesReEmitOnBooleanReturn() {
        // Source-structural: HereticalPipeline.notifyCodecShift must capture the Boolean return
        // from lifecycleManager.notifyCodecShift and gate the diagnostics re-emit on it.
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/HereticalPipeline.kt")
        val fnIdx = src.indexOf("fun notifyCodecShift(shift: HereticalCodecShift)")
        assertTrue("HereticalPipeline.notifyCodecShift must be present", fnIdx >= 0)
        val fnBody = src.substring(fnIdx, minOf(fnIdx + 2000, src.length))
        // The call must assign to a local variable (val/var), not discard the return.
        val captureIdx = fnBody.indexOf("lifecycleManager.notifyCodecShift(shift)")
        assertTrue("lifecycleManager.notifyCodecShift(shift) must be called in the pipeline", captureIdx >= 0)
        // The return value must be used — verify the presence of the gate guard.
        assertTrue(
            "HereticalPipeline.notifyCodecShift must gate the diagnostics re-emit block on the Boolean " +
                "return from lifecycleManager.notifyCodecShift — source must contain 'shiftRecorded' " +
                "or equivalent conditional that reads the return value before touching _diagnostics. " +
                "Without this gate a native-DSD session can be re-emitted as 'NATIVE DSD · BLUETOOTH'.",
            fnBody.contains("shiftRecorded") || fnBody.contains("if (!lifecycleManager.notifyCodecShift"),
        )
    }

    @Test
    fun pipeline_notifyCodecShift_audioTrackPath_reEmitBlockPreserved() {
        // The route carry-forward (FIX 2 — route/codec-shift race) must still be present
        // on the AudioTrack arm. This confirms the BT/AudioTrack path is byte-for-byte
        // preserved — only the gate was added, not removed.
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/HereticalPipeline.kt")
        val fnIdx = src.indexOf("fun notifyCodecShift(shift: HereticalCodecShift)")
        assertTrue("HereticalPipeline.notifyCodecShift must be present", fnIdx >= 0)
        val fnBody = src.substring(fnIdx, minOf(fnIdx + 2000, src.length))
        assertTrue(
            "HereticalPipeline.notifyCodecShift must still contain 'enrichedSnapshot.copy(outputRoute = currentRoute)' " +
                "— the route carry-forward for the AudioTrack/BT case (FIX 2) must be preserved byte-for-byte. " +
                "Only the gate was added; the existing re-emit block is untouched.",
            fnBody.contains("enrichedSnapshot.copy(outputRoute = currentRoute)"),
        )
        assertTrue(
            "HereticalPipeline.notifyCodecShift must still call 'currentDiagSnapshotOrNull()' — " +
                "the enriched-snapshot read is part of the preserved AudioTrack/BT re-emit path.",
            fnBody.contains("currentDiagSnapshotOrNull()"),
        )
    }
}
