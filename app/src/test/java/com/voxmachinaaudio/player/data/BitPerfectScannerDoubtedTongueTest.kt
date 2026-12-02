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

package com.voxmachinaaudio.player.data

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Doubted Tongue, Gate 2 (R2 / campaign §2.5 item 3, C4) — the scanner opts in
 * to the typed structural-reject signal and EXCLUDES the track, never laundering it through
 * the FFmpeg gate.
 *
 * Campaign: `memory/completed/campaign_rite_of_the_doubted_tongue.md`. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 *
 * **Harness (declared limit, stated honestly).** [BitPerfectScanner.probeSourceSpec] reads
 * its bytes through `context.contentResolver.openInputStream`, a `final` Android method that
 * cannot be faked in a plain JVM test, and the existing [BitPerfectScannerHarness] overrides
 * `probeSourceSpec` wholesale — so the production catch ladder is not behaviourally drivable
 * here. The wiring is therefore pinned by source structure, the same declared idiom as
 * `BitPerfectScannerDsdTest`'s `T-DSD-parseDsdHeader-first-structural`. The behavioural half
 * of the exclusion contract (a null probe is not admitted and not cached) is already pinned
 * by `T-DSD-unknown-rate null probe yields no admission and no cache entry`.
 *
 * The G3 coda (the decoded-DSD exclusion in the FFmpeg branch) is pinned the same way, since
 * `FfmpegNativeBridge` is native and cannot run in a plain JVM test.
 */
class BitPerfectScannerDoubtedTongueTest {

    private fun scannerSource(): String {
        val relative = "src/main/java/com/voxmachinaaudio/player/data/BitPerfectScanner.kt"
        val file = listOf(File(relative), File("app/$relative")).firstOrNull { it.exists() }
            ?: throw AssertionError("$relative not found from ${File(".").absolutePath}")
        return file.readText()
    }

    /**
     * TA1 (what tested): Reads the scanner source and asserts that the scanner's header probe
     *   call opts in to the structural-reject signal, that a dedicated catch arm for that
     *   signal sits BEFORE the generic exception catch, that the arm returns null (the
     *   exclusion shape) and that the arm's body never reaches the FFmpeg or FLAC probe.
     * TA2 (user-observable): A DSD file whose container the Engine itself rejects never
     *   shows up as a "bit-perfect capable" track in the library filter; it is not passed
     *   to a general-purpose decoder that would label it lossless PCM. The file stays in
     *   the library.
     * TA3 (semantics): INV-DT-3 and §9 R2 of `campaign_rite_of_the_doubted_tongue.md`;
     *   §2.5 item 3 (C4, the seatbelt that laundered the silent decode); the scanner's
     *   I9 probe-failure shape (null, uncached).
     */
    @Test
    fun `the scanner opts in to the structural reject and excludes without reaching FFmpeg`() {
        val src = scannerSource()
        val probeStart = src.indexOf("internal open fun probeSourceSpec(")
        assertTrue("probeSourceSpec must exist", probeStart >= 0)
        val probeBody = src.substring(probeStart, src.indexOf("private fun probeWithFlac("))

        val callIdx = probeBody.indexOf("parseDsdHeader(")
        val optInIdx = probeBody.indexOf("rethrowStructuralReject = true")
        val structuralCatchIdx = probeBody.indexOf("catch (e: DsdStructuralRejectException)")
        val genericCatchIdx = probeBody.indexOf("catch (e: Exception)")
        assertTrue("the header probe call must exist", callIdx >= 0)
        assertTrue("the probe call must opt in to the structural reject", optInIdx > callIdx)
        assertTrue("a dedicated structural-reject catch arm must exist", structuralCatchIdx > optInIdx)
        assertTrue(
            "the dedicated arm must precede the generic catch (else it is unreachable)",
            structuralCatchIdx < genericCatchIdx,
        )

        val armBody = probeBody.substring(structuralCatchIdx, genericCatchIdx)
        assertTrue(
            "the arm must return the exclusion shape (null)",
            Regex("""^\s*null\s*$""", RegexOption.MULTILINE).containsMatchIn(armBody),
        )
        assertTrue(
            "the arm must not hand the file to the FFmpeg/FLAC probes",
            !armBody.contains("probeWithFfmpeg") && !armBody.contains("probeWithFlac"),
        )
    }

    /**
     * TA1 (what tested): Reads the scanner source and slices the body of its FFmpeg probe
     *   function. Asserts four joints: (1) the decoded-DSD predicate call on the decoder's
     *   reported codec appears; (2) it appears after the decoder's source-info read and before
     *   the lossless-oracle classification; (3) the block it guards returns null between those
     *   two points; (4) the same block logs an "Excluded from bit-perfect set" reason.
     * TA2 (user-observable): A DSD file the Engine did not recognise as DSD when scanning, but
     *   that would be quietly converted to PCM at play, is left out of the bit-perfect list
     *   instead of being shown as playable and then refused when played.
     * TA3 (semantics): The G3-coda ruling F-G3-3 of `campaign_rite_of_the_doubted_tongue.md`
     *   (Regent, 2026-10-17: the library scanner and the player tell one truth about a
     *   decoder-reported DSD codec) and R2 (exclusion with a logged reason, the shape already
     *   used for the structural reject). Source-structure pin only (the native bridge cannot
     *   run in a plain JVM test; the R2 idiom): an inverted condition or a dead guard would
     *   survive it - a declared limit.
     */
    @Test
    fun `the scanner excludes a decoder-reported DSD codec before the lossless oracle`() {
        val src = scannerSource()
        val start = src.indexOf("private fun probeWithFfmpeg(")
        assertTrue("probeWithFfmpeg must exist", start >= 0)
        val end = src.indexOf("private fun isLikelyDsdByLabel(", start).let { if (it < 0) src.length else it }
        val body = src.substring(start, end)

        val infoIdx = body.indexOf("FfmpegNativeBridge.getSourceInfo(handle)")
        val predicateIdx = body.indexOf("DsdCodecNames.isDsdCodec(info.codecName)")
        val classifyIdx = body.indexOf("LosslessContainerOracle.classify(")
        assertTrue("the decoder's source-info read must exist", infoIdx >= 0)
        assertTrue("the decoded-DSD predicate must be called on the decoder's codec", predicateIdx >= 0)
        assertTrue("the oracle classification must exist", classifyIdx >= 0)
        assertTrue(
            "the predicate must follow the source-info read",
            predicateIdx > infoIdx,
        )
        assertTrue(
            "the predicate must precede the oracle classification (else the oracle admits the DSD codec)",
            predicateIdx < classifyIdx,
        )

        val guarded = body.substring(predicateIdx, classifyIdx)
        assertTrue(
            "the guarded block must return null (the exclusion shape)",
            guarded.contains("return null"),
        )
        assertTrue(
            "the guarded block must log an 'Excluded from bit-perfect set' reason",
            guarded.contains("Excluded from bit-perfect set"),
        )
    }
}
