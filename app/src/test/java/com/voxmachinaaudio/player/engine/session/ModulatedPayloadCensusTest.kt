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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit, Gate 2-A - WL-PIN-1: the whole-tree CENSUS of every site that tests a
 * [SessionPayload] by type, each with its DECLARED handling of the new sibling arm
 * [SessionPayload.ModulatedPayload]. A payload-type site added later (or one of these removed) fails
 * the table, so the next editor must declare what the modulated arm does there instead of letting a
 * `when` fall into an `else`.
 *
 * DECLARED HANDLING (the table below keys files; per-site meaning):
 *  - `PrewarmController` (6): `releasePayload` - the modulated arm closes the reader (the payload
 *    owns decoder + unit). The other five are the Float/Integer/DsdPcmFloat/Stream/Producer arms.
 *  - `QueueEventBridge` (33): the immediate-cut door, the drain-swap door, the new-target-frames
 *    derivation and the duration derivation each carry a ModulatedPayload arm (4 sites), and the
 *    commit callback and the T14 publish each read the modulated spec by `as? ModulatedPayload`
 *    (2 sites, the per-track truth republish); `releaseUnownedPayload` tests `is ModulatedPayload`
 *    (1 site, seal fixup: a cut that was not handed over stops the pipeline the door started before the
 *    release closes its reader); the DoP and Native arms of the cut and drain-swap
 *    doors FAIL CLOSED through `PacedStreamingSession.admitsPayload` (the one family decision, six
 *    doors; not null-inference of stream info); the probe-side `payload is StreamPayload` /
 *    `!is StreamPayload` tests deliberately treat a modulated payload as "not a file-DSD prewarm"
 *    (it is claimed from the orchestrator like a float payload).
 *  - `PacedStreamingSession` (1): `admitsPayload` - the single family-agreement test.
 *  - `SessionCreationDispatcher` (18): the DSD_RAW family pick (`usesModulatedFamily`, 1 Modulated
 *    site), the modulated builder's adoption (1 Modulated site), the ONE foreign-prewarm table
 *    (`isForeignPrewarm`, seal fixup-2 F-SL-2: three Integer, one Float and three Modulated sites, one
 *    per arm cell - the claimed prewarm families an arm cannot adopt, which `releaseForeignPrewarm`
 *    releases before the arm runs, dropping their carriers with them), and the Native/DoP/float/integer
 *    builders' own adoption reads (the integer arm's `as? IntegerPayload` twice, the float arm's
 *    DsdPcm and Float reads, the installer's Float / DsdPcm arm, the stream arms' three), none of which
 *    adopts a modulated payload (the installer releases an unadopted one).
 *  - `SessionPayload` (3): `release()` - one arm per branch of the sealed interface, no `else`.
 *
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class ModulatedPayloadCensusTest {

    private val payloadTypeTest = Regex(
        """(?:\bis\b|!is\b|\bas\??)\s+(?:SessionPayload\.)?""" +
            """(FloatPayload|IntegerPayload|DsdPcmFloatPayload|DsdJoinPayload|ProducerPayload|StreamPayload|DopPayload|NativePayload|ModulatedPayload)\b""",
    )

    private fun census(): Map<String, Map<String, Int>> =
        ShapedBitSources.allMainKotlin().mapNotNull { file ->
            val counts = payloadTypeTest.findAll(ShapedBitSources.code(file.readText()))
                .groupingBy { it.groupValues[1] }.eachCount()
            if (counts.isEmpty()) null else ShapedBitSources.relativeOf(file) to counts
        }.toMap()

    /**
     * TA1 (what tested): Walks every main Kotlin file, counts payload type-tests (`is`, `!is`, `as`,
     *   `as?` against the eight payload types, comments blanked) per file and per type, and asserts the
     *   exact table: five files only (PrewarmController, QueueEventBridge, PacedStreamingSession,
     *   SessionCreationDispatcher, SessionPayload) with the counts declared in this class's KDoc and
     *   117 sites in all (G2-B; 71 at G2): the shared float-domain outgoing-tail predicate names
     *   `DsdPcmFloatPayload`, so its boundary follows the resampler tail too; G1 fold 2 adds three in
     *   QueueEventBridge (the Wide conform arms and the readout carry). G1 fold 5 adds one (floatSwapDsdIntermediateRateHz, the decimated payload's own rate).
     *   G2 (Woven Passage, ruled a G2 delta) adds two in QueueEventBridge: `takeTappedSkipFadeFrames` honours the tap's skip-fade stamp only for a Float or DsdPcmFloat payload (69 -> 71).
     * TA2 (user-observable): A modulated track's payload is handled by name at every door a payload
     *   passes (prewarm release, cut, drain-swap, duration, creation); none can fall into a Float/
     *   Native `else` and be played as the wrong family.
     * TA3 (semantics): WL-PIN-1 (the whole-tree census of the sealed hierarchy's consumers) and
     *   `charter.I` (a stream is never mislabelled across a seam).
     */
    @Test
    fun `the payload-site table is exactly the declared one`() {
        val expected = mapOf(
            "engine/queue/PrewarmController.kt" to mapOf(
                "ProducerPayload" to 1, "FloatPayload" to 1, "IntegerPayload" to 1,
                "DsdPcmFloatPayload" to 1, "StreamPayload" to 1, "ModulatedPayload" to 1, "DsdJoinPayload" to 1,
            ),
            "engine/queue/QueueEventBridge.kt" to mapOf(
                "StreamPayload" to 3, "DsdPcmFloatPayload" to 12, "DsdJoinPayload" to 11, "FloatPayload" to 11, "IntegerPayload" to 10,
                "DopPayload" to 10, "NativePayload" to 10, "ModulatedPayload" to 13,
            ),
            "engine/session/PacedStreamingSession.kt" to mapOf("ModulatedPayload" to 1),
            "engine/session/SessionCreationDispatcher.kt" to mapOf(
                "StreamPayload" to 3, "ModulatedPayload" to 6, "IntegerPayload" to 6,
                "DsdPcmFloatPayload" to 2, "FloatPayload" to 3, "DsdJoinPayload" to 3, "DopPayload" to 1, "NativePayload" to 1,
            ),
            "engine/session/SessionPayload.kt" to mapOf("ProducerPayload" to 1, "StreamPayload" to 1, "ModulatedPayload" to 1, "DsdJoinPayload" to 1),
        )
        val actual = census()
        assertEquals(expected, actual)
        // G2-B (Unfolded Descent): the join form is the eighth family; the three silent defaults (outgoingGate, adoptedPayload, the wide-conform helpers) became exhaustive
        // `when`s naming every family, so the Dop/Native/Integer/Float/Modulated counts rose with them. The DsdPcmFloatPayload type-test sites are unchanged (15 by this regex; the Scrutator's 18 also counts constructions/references), and the join form is named at
        // every site that handles a DsdPcm payload family-wise (see JoinRoutingSourceGrepTest for the three defaults).
        assertEquals(15, (actual["engine/queue/QueueEventBridge.kt"]!!["DsdPcmFloatPayload"]!! + actual["engine/session/SessionCreationDispatcher.kt"]!!["DsdPcmFloatPayload"]!! + actual["engine/queue/PrewarmController.kt"]!!["DsdPcmFloatPayload"]!!))
        // The FIXED total (restored from the G2-A form `assertEquals(71, ...)`; the Logis P2 on the G2-B Veritas found the previous line tautological): a site added or dropped anywhere moves it even if the table above is edited in step.
        // 71 -> 117 at G2-B: the join form is the eighth family (+1 in each of PrewarmController, QueueEventBridge, SessionCreationDispatcher, SessionPayload and its arms) and the three silent-default selectors became exhaustive `when`s that name every family.
        assertEquals(117, actual.values.sumOf { it.values.sum() })
    }

    /**
     * TA1 (what tested): For every file that type-tests ANY payload family the census finds at least
     *   one ModulatedPayload site in that file (no consumer of the hierarchy is silent about the
     *   modulated arm); and each of the six DSD doors - cut (DoP, Native, Modulated) and drain-swap
     *   (DoP, Native, Modulated) - consults the one family decision: the QueueEventBridge source
     *   contains `admitsPayload(` exactly six times in code, each inside an `if (` whose condition
     *   negates it (`!...admitsPayload(`), and carries no direct `isModulatedDsd` read EXCEPT exactly
     *   one, which must lie inside the Rite of the Withheld Cut STOPGAP block (from the guard's `if (session.isModulatedDsd) {`
     *   through the guard's closing `return` and `}`) - a
     *   declared, narrow exception whose count returns to 0 when the stopgap is removed.
     * TA2 (user-observable): A native-DSD or DoP payload is never staged onto a modulated session
     *   (nor the reverse); the track boundary becomes a cold start instead of a mixed stream.
     * TA3 (semantics): The cross-family staging rule of `PacedStreamingSession.admitsPayload`
     *   (one rule, fail-closed at every door) and WL-PIN-1.
     */
    @Test
    fun `no payload consumer is silent about the modulated arm`() {
        for ((file, counts) in census()) {
            assertTrue("$file tests payload types but never names ModulatedPayload", (counts["ModulatedPayload"] ?: 0) >= 1)
        }
        val qeb = ShapedBitSources.code(ShapedBitSources.source("engine/queue/QueueEventBridge.kt"))
        val doors = Regex("""if \([^\n]*!\w+\.admitsPayload\(\w+\)""").findAll(qeb).count()
        assertEquals("six doors consult admitsPayload negated", 6, doors)
        // When the stopgap is removed (Rite of the Withheld Cut, campaign_rite_of_the_withheld_cut.md section 7),
        // restore the bridge's isModulatedDsd count to 0 and delete the STOPGAP window assertions below (the
        // block window and the one-read count).
        // Declared exception: the Withheld Cut STOPGAP guard reads isModulatedDsd once. The window opens at the
        // guard's own `if` in the raw text and is then code()-filtered.
        val raw = ShapedBitSources.source("engine/queue/QueueEventBridge.kt")
        val start = raw.indexOf("if (session.isModulatedDsd) {")
        assertTrue("the STOPGAP guard must exist", start >= 0)
        val closing = Regex("""return\s*\n\s*\}""").find(raw, start)
        assertTrue("the STOPGAP block must close with its return and brace", closing != null)
        val stopgapBlock = ShapedBitSources.code(raw.substring(start, closing!!.range.last + 1))
        assertEquals(
            "the Withheld Cut STOPGAP block carries the bridge's one isModulatedDsd read; the count returns to 0 " +
                "when the stopgap is removed",
            1,
            Regex("""isModulatedDsd""").findAll(stopgapBlock).count(),
        )
        assertEquals(
            "no door re-derives the family: every isModulatedDsd read in the bridge is that one, inside the " +
                "Withheld Cut STOPGAP block (the count returns to 0 when the stopgap is removed)",
            1,
            Regex("""isModulatedDsd""").findAll(qeb).count(),
        )
        assertEquals(6, Regex("""admitsPayload\(""").findAll(qeb).count())
    }

    /**
     * TA1 (what tested): For each of the five [PipelineDomain] values and each of six payload types
     *   (Float, Integer, DsdPcmFloat, Dop, Native, Modulated; instances allocated without constructors:
     *   the rule type-tests only), `admitsPayload` is true exactly when (the payload is a
     *   ModulatedPayload) equals (the domain is DSD_MODULATED): the five non-modulated payloads are
     *   admitted by the four other domains (5 x 4 = 20) and the modulated payload by DSD_MODULATED
     *   alone (1), twenty-one admitted cells of thirty.
     * TA2 (user-observable): A modulated track is never spliced into a file-DSD, DoP or PCM session,
     *   nor a file or PCM track into a modulated session; only the matching family continues gaplessly.
     * TA3 (semantics): `PacedStreamingSession.admitsPayload` KDoc (the six doors' single family test).
     *   Declared fake: the Unsafe-allocated session and payload shells.
     */
    @Test
    fun `admitsPayload admits a payload only into its own family`() {
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")
            .also { it.isAccessible = true }.get(null) as sun.misc.Unsafe
        val payloadTypes = listOf(
            SessionPayload.FloatPayload::class.java, SessionPayload.IntegerPayload::class.java,
            SessionPayload.DsdPcmFloatPayload::class.java, SessionPayload.DopPayload::class.java,
            SessionPayload.NativePayload::class.java, SessionPayload.ModulatedPayload::class.java,
        )
        val field = PacedStreamingSession::class.java.getDeclaredField("pipelineDomain").also { it.isAccessible = true }
        var admitted = 0
        for (domain in PipelineDomain.entries) {
            val session = unsafe.allocateInstance(PacedStreamingSession::class.java) as PacedStreamingSession
            field.set(session, domain)
            for (type in payloadTypes) {
                val payload = unsafe.allocateInstance(type) as SessionPayload
                val expected = (type == SessionPayload.ModulatedPayload::class.java) == (domain == PipelineDomain.DSD_MODULATED)
                assertEquals("$domain <- ${type.simpleName}", expected, session.admitsPayload(payload))
                if (expected) admitted++
            }
        }
        assertEquals("5 non-modulated payloads x 4 domains + the modulated payload x 1", 21, admitted)
    }

    /**
     * TA1 (what tested): Reads the SessionPayload source: [SessionPayload.ModulatedPayload] is declared
     *   as a direct `: SessionPayload` (never `: StreamPayload`), its code names no `streamInfo` and no
     *   `DsdStreamInfo`, and `release()` has exactly three arms (ProducerPayload, StreamPayload,
     *   ModulatedPayload) with no `else`.
     * TA2 (user-observable): A modulated session never carries an invented DSD file description (stream
     *   info), so no surface can show file facts for a stream no file contains.
     * TA3 (semantics): The sibling-arm decision of Gate 2-A (no fabricated `DsdStreamInfo`; the hierarchy
     *   stays closed and exhaustive); `charter.I`.
     */
    @Test
    fun `the modulated payload is a sibling with no file description`() {
        val code = ShapedBitSources.code(ShapedBitSources.source("engine/session/SessionPayload.kt"))
        val modulated = code.substringAfter("data class ModulatedPayload(")
        assertTrue(Regex("""data class ModulatedPayload\([^)]*\) : SessionPayload\b""").containsMatchIn(code))
        assertFalse(Regex("""ModulatedPayload\([^)]*\) : StreamPayload""").containsMatchIn(code))
        assertFalse(modulated.contains("streamInfo") || modulated.contains("DsdStreamInfo"))
        val release = code.substringAfter("fun release()").substringBefore("sealed interface ProducerPayload")
        assertEquals("release() has one arm per branch (G2-B adds DsdJoinPayload)", 4, Regex("""\bis \w+ ->""").findAll(release).count())
        assertFalse(release.contains("else ->"))
    }

    /**
     * TA1 (what tested): [PacedStreamingSession.integrityEligibleFor] over every [PipelineDomain] x
     *   bitPerfect {true,false} x sourceIsDsd {true,false} against a hand-written rule (INTEGER_PASSTHROUGH
     *   and DSD_NATIVE true; FLOAT32 true only for a bit-perfect DSD source; DOP and DSD_MODULATED never),
     *   and the domain set is exactly five names.
     * TA2 (user-observable): The Sealed Witness never claims to have verified a modulated stream: it
     *   attests file bytes, and a modulated stream is the Engine's own product.
     * TA3 (semantics): The `integrityEligibleFor` KDoc (DSD_MODULATED absent by construction) and
     *   `charter.I` (a witness attests what it witnessed).
     */
    @Test
    fun `the Sealed Witness is never eligible for a modulated session`() {
        assertEquals(
            setOf("FLOAT32", "INTEGER_PASSTHROUGH", "DOP", "DSD_NATIVE", "DSD_MODULATED"),
            PipelineDomain.entries.map { it.name }.toSet(),
        )
        for (domain in PipelineDomain.entries) for (bitPerfect in listOf(true, false)) for (sourceIsDsd in listOf(true, false)) {
            val expected = when (domain) {
                PipelineDomain.INTEGER_PASSTHROUGH, PipelineDomain.DSD_NATIVE -> true
                PipelineDomain.FLOAT32 -> bitPerfect && sourceIsDsd
                PipelineDomain.DOP, PipelineDomain.DSD_MODULATED -> false
            }
            assertEquals(
                "$domain bp=$bitPerfect dsd=$sourceIsDsd",
                expected,
                PacedStreamingSession.integrityEligibleFor(domain, bitPerfect, sourceIsDsd),
            )
        }
    }

    /**
     * TA1 (what tested): The pacing session source defines `isModulatedDsd` as the pipeline domain being
     *   DSD_MODULATED (`pipelineDomain == PipelineDomain.DSD_MODULATED`), and nothing else.
     * TA2 (user-observable): None directly (structural); the family guard of every stage door rests on it.
     * TA3 (semantics): The explicit-flag decision of Gate 2-A (never inferred from a null stream info).
     */
    @Test
    fun `the family guard is the pipeline domain and nothing inferred`() {
        val code = ShapedBitSources.code(ShapedBitSources.source("engine/session/PacedStreamingSession.kt"))
        assertTrue(
            Regex("""val isModulatedDsd: Boolean\s+get\(\) = pipelineDomain == PipelineDomain\.DSD_MODULATED""").containsMatchIn(code),
        )
    }
}
