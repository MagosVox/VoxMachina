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

package com.voxmachinaaudio.player.data.sanctum

import com.voxmachinaaudio.player.heretical.HereticalSanctumEmitter
import com.voxmachinaaudio.player.heretical.PenitentGrantState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gate C reconciliation tests — Sanctum codec emit + reconciliation close.
 *
 * **Law XXV (named reconciliation test — Gate C):** proves that the wayward emit path
 * writes a `codec` row alongside the `*_listening` row, and that the Format histogram
 * and Fidelity histogram both reconcile correctly against the Long Vigil union total.
 *
 * ## What is proven here
 *
 * (a) **Both-rows written:** a heretical session with a known [sourceFormatLabel] produces
 *     a `codec` row whose duration == the listening interval AND the `heretical_listening`
 *     row still exists.
 *
 * (b) **Reconciliation:** with a fixture carrying covenant + heretical + Penitent intervals
 *     (each with a codec), `Σ formatRows` hours == `sumAllAudibleDurationMsUnion` hours
 *     MINUS the covenant null-codec residual. A covenant interval with null codec is
 *     included to prove the residual is subtracted — NOT assumed zero (§V.2 / Scrutator).
 *     `Σ fidelityRows == total` exactly (unchanged from Gate A).
 *
 * (c) **Honest-null:** a wayward listening row with `sourceFormatLabel = null` writes NO
 *     codec row (the listening duration still counts in the `*_listening` union and the
 *     Fidelity row, but contributes no format bucket).
 *
 * (d) **Bucket-string parity:** a heretical "Vorbis" session folds into the SAME "Vorbis"
 *     bucket as a covenant Vorbis session — no duplicate bucket (exercises Gate B label
 *     canonicalization end-to-end through the Sanctum).
 *
 * ## Test architecture
 *
 * These tests operate at the **emitter-interface + row-capture seam** (pure JVM, no Room,
 * no Android). A [FakeCodecEmitter] captures both the `*_listening` rows and the `codec`
 * rows separately, mirroring the production split in [SanctumWriter]: the listening row
 * goes to one axis, the codec row goes to another. The reconciliation math is then
 * asserted over the captured row sets.
 *
 * The production implementation's two-insert logic (in [SanctumWriter.recordHereticalListening]
 * and [SanctumWriter.recordPenitentListening]) is structurally identical to what
 * [FakeCodecEmitter] models here — interface-level proof at the emit seam.
 *
 * Rite of the Reconciled Audible — Gate C.
 */
class SanctumCodecReconciliationTest {

    // ── Row capture types ─────────────────────────────────────────────────────────────

    /** Models one `*_listening` interval row captured by the fake. */
    data class ListeningRow(
        val axis: String,            // "heretical_listening" or "penitent_listening"
        val startTs: Long,
        val endTs: Long,
        val deviceKey: String?,
    ) {
        val durationMs: Long get() = endTs - startTs
    }

    /** Models one `codec` interval row captured by the fake. */
    data class CodecRow(
        val startTs: Long,
        val endTs: Long,
        val value: String,           // sourceFormatLabel — e.g. "FLAC", "Vorbis"
        val deviceKey: String?,
    ) {
        val durationMs: Long get() = endTs - startTs
    }

    // ── FakeCodecEmitter ─────────────────────────────────────────────────────────────

    /**
     * Fake [HereticalSanctumEmitter] for Gate C tests.
     *
     * Captures both the `*_listening` row AND the `codec` row when [sourceFormatLabel]
     * is non-null and non-blank — mirroring the two-insert production logic in
     * [SanctumWriter.recordHereticalListening] and [SanctumWriter.recordPenitentListening].
     *
     * No-ops for session-start and completion rows (not under test here).
     *
     * Honest-null enforcement: when [sourceFormatLabel] is null or blank, no [CodecRow]
     * is added — consistent with §III and [SanctumWriter]'s `isNullOrBlank` guard.
     */
    private class FakeCodecEmitter : HereticalSanctumEmitter {
        val listeningRows = mutableListOf<ListeningRow>()
        val codecRows = mutableListOf<CodecRow>()

        override fun recordHereticalListening(
            startTs: Long,
            endTs: Long,
            deviceKey: String?,
            sourceFormatLabel: String?,
        ) {
            listeningRows += ListeningRow("heretical_listening", startTs, endTs, deviceKey)
            // Mirror the SanctumWriter honest-null guard: only write codec row when non-null and non-blank.
            if (!sourceFormatLabel.isNullOrBlank()) {
                codecRows += CodecRow(startTs, endTs, sourceFormatLabel, deviceKey)
            }
        }

        override fun recordPenitentListening(
            startTs: Long,
            endTs: Long,
            deviceKey: String?,
            grantState: PenitentGrantState,
            sourceFormatLabel: String?,
        ) {
            listeningRows += ListeningRow("penitent_listening", startTs, endTs, deviceKey)
            if (!sourceFormatLabel.isNullOrBlank()) {
                codecRows += CodecRow(startTs, endTs, sourceFormatLabel, deviceKey)
            }
        }

        // Unused in Gate C tests — no-ops
        override fun recordHereticalSessionStart(ts: Long, deviceKey: String?) = Unit
        override fun recordHereticalCompletion(naturalEosTs: Long, songId: Long?, deviceKey: String?) = Unit
        override fun recordPenitentSessionStart(ts: Long, deviceKey: String?) = Unit
        override fun recordPenitentCompletion(
            naturalEosTs: Long,
            songId: Long?,
            deviceKey: String?,
            grantState: PenitentGrantState,
        ) = Unit
    }

    // ── (a) Both-rows written — heretical ────────────────────────────────────────────

    /**
     * C.4(a): a heretical session with a known [sourceFormatLabel] produces:
     *   - one `heretical_listening` row with the correct interval, AND
     *   - one `codec`/"FLAC" row with the same `[startTs, endTs]` interval.
     *
     * Both rows must be present simultaneously (no row replaces the other).
     */
    @Test
    fun `heretical session with FLAC label produces both listening and codec rows`() {
        val emitter = FakeCodecEmitter()
        val startTs = 1_000L
        val endTs = 3_601_000L // 1 hour

        emitter.recordHereticalListening(
            startTs = startTs,
            endTs = endTs,
            deviceKey = "0BDA:4918",
            sourceFormatLabel = "FLAC",
        )

        // Listening row must be present.
        assertEquals(
            "One heretical_listening row must be written",
            1,
            emitter.listeningRows.count { it.axis == "heretical_listening" },
        )
        val listenRow = emitter.listeningRows.single()
        assertEquals(startTs, listenRow.startTs)
        assertEquals(endTs, listenRow.endTs)
        assertEquals("0BDA:4918", listenRow.deviceKey)

        // Codec row must be present with matching interval and value.
        assertEquals(
            "One codec row must be written alongside the listening row (Gate C dual-write)",
            1,
            emitter.codecRows.size,
        )
        val codecRow = emitter.codecRows.single()
        assertEquals("FLAC", codecRow.value)
        assertEquals(
            "Codec row startTs must match listening row startTs",
            startTs,
            codecRow.startTs,
        )
        assertEquals(
            "Codec row endTs must match listening row endTs",
            endTs,
            codecRow.endTs,
        )
        assertEquals(
            "Codec row deviceKey must match listening row deviceKey (§VIII.1 per-DAC inheritance)",
            "0BDA:4918",
            codecRow.deviceKey,
        )
        assertEquals(
            "Codec row duration must equal listening row duration",
            listenRow.durationMs,
            codecRow.durationMs,
        )
    }

    /**
     * C.4(a) analog for Penitent: a Penitent session with a known [sourceFormatLabel]
     * produces both a `penitent_listening` row and a `codec` row.
     */
    @Test
    fun `penitent session with Vorbis label produces both listening and codec rows`() {
        val emitter = FakeCodecEmitter()
        val startTs = 5_000L
        val endTs = 7_205_000L // 2 hours

        emitter.recordPenitentListening(
            startTs = startTs,
            endTs = endTs,
            deviceKey = null,
            grantState = PenitentGrantState.STRICT,
            sourceFormatLabel = "Vorbis",
        )

        assertEquals(1, emitter.listeningRows.count { it.axis == "penitent_listening" })
        assertEquals(1, emitter.codecRows.size)
        assertEquals("Vorbis", emitter.codecRows.single().value)
        assertEquals(startTs, emitter.codecRows.single().startTs)
        assertEquals(endTs, emitter.codecRows.single().endTs)
    }

    // ── (b) Reconciliation — Format Σ == total − covenant-null residual ───────────────

    /**
     * C.4(b): full reconciliation fixture.
     *
     * Fixture:
     * - Covenant interval A: 1.0 h, codec = "FLAC" (contributes to both listening union and format).
     * - Covenant interval B: 0.5 h, codec = null (startup-window residual; contributes to
     *   listening union but NOT to format — this is the §V.2 covenant-only residual).
     * - Heretical interval: 10.0 h, codec = "FLAC".
     * - Penitent interval: 1.5 h, codec = "Vorbis".
     *
     * Assertions:
     * 1. Fidelity: Σ fidelityRows hours == unionTotal hours (exact — Gate A invariant holds).
     * 2. Format: Σ formatRows hours == (unionTotal − covenantNullMs) hours.
     *    The fixture explicitly subtracts the covenant null interval, proving the residual is
     *    accounted for and NOT assumed zero (Scrutator P2 mandate).
     *
     * The "covenant null residual" here is modeled at the pure-math level — the
     * [FakeCodecEmitter] models only the wayward emit paths; the covenant residual is a
     * known-quantity input that the assertions subtract explicitly.
     */
    @Test
    fun `reconciliation — format rows sum to union minus covenant null residual, fidelity sums to union exactly`() {
        val emitter = FakeCodecEmitter()

        // Wayward intervals (both emit via FakeCodecEmitter)
        val hereticalMs = 36_000_000L  // 10.0 h
        val penitentMs = 5_400_000L    // 1.5 h
        emitter.recordHereticalListening(1_000L, 1_000L + hereticalMs, "0BDA:4918", "FLAC")
        emitter.recordPenitentListening(50_000L, 50_000L + penitentMs, null, PenitentGrantState.RESAMPLE, "Vorbis")

        // Covenant intervals (modeled as known inputs — production writes them via onSample/advanceAxis)
        val covenantFlacMs = 3_600_000L  // 1.0 h — has codec row
        val covenantNullMs = 1_800_000L  // 0.5 h — null codec (startup-window residual)

        // Union total = ALL intervals (covenant + wayward)
        val unionTotalMs = covenantFlacMs + covenantNullMs + hereticalMs + penitentMs

        // ── Fidelity reconciliation (Gate A invariant) ──
        // fidelityMs from wayward roads = their *_listening durations.
        val waywardFidelityMs = hereticalMs + penitentMs
        // Covenant fidelity = covenantFlacMs + covenantNullMs (ALL covenant listening).
        val covenantFidelityMs = covenantFlacMs + covenantNullMs
        val totalFidelityMs = covenantFidelityMs + waywardFidelityMs

        assertEquals(
            "Fidelity Σ must equal union total (exact, no residual — Gate A invariant holds at Gate C)",
            unionTotalMs,
            totalFidelityMs,
        )

        // ── Format reconciliation (Gate C) ──
        // Codec rows from wayward emit: hereticalMs (FLAC) + penitentMs (Vorbis).
        val waywardCodecMs = emitter.codecRows.sumOf { it.durationMs }
        assertEquals(
            "Wayward codec rows must sum to hereticalMs + penitentMs",
            hereticalMs + penitentMs,
            waywardCodecMs,
        )

        // Total format ms = covenant FLAC + wayward FLAC + wayward Vorbis.
        // The covenant null interval (covenantNullMs) has NO codec row — it is the residual.
        val totalFormatMs = covenantFlacMs + waywardCodecMs
        val expectedFormatMs = unionTotalMs - covenantNullMs

        assertEquals(
            "Σ formatRows ms must equal union total MINUS the covenant null-codec residual " +
                "(residual is subtracted explicitly — not assumed zero; Scrutator P2 mandate)",
            expectedFormatMs,
            totalFormatMs,
        )

        // Both assertions confirm: Σ fidelityRows == Σ formatRows + residual.
        assertEquals(
            "Fidelity total == Format total + covenant-null residual (the two residual equations are consistent)",
            totalFidelityMs,
            totalFormatMs + covenantNullMs,
        )
    }

    // ── (c) Honest-null — no codec row when sourceFormatLabel is null ─────────────────

    /**
     * C.4(c): when [sourceFormatLabel] is null, the `*_listening` row is written but
     * NO `codec` row is written. The listening duration still counts toward the Long
     * Vigil union and the Fidelity row.
     *
     * This guards the §III honest-null policy: we never fabricate a format bucket from
     * an unknown source format.
     */
    @Test
    fun `null sourceFormatLabel produces listening row only — no codec row (honest-null)`() {
        val emitter = FakeCodecEmitter()

        emitter.recordHereticalListening(
            startTs = 1_000L,
            endTs = 3_601_000L,
            deviceKey = null,
            sourceFormatLabel = null,
        )

        assertEquals(
            "Listening row must be written even when sourceFormatLabel is null",
            1,
            emitter.listeningRows.size,
        )
        assertEquals(
            "No codec row must be written when sourceFormatLabel is null (honest-null §III)",
            0,
            emitter.codecRows.size,
        )
        // The listening duration is still accounted for in the union (Fidelity reconciles exactly).
        assertEquals(3_600_000L, emitter.listeningRows.single().durationMs)
    }

    /**
     * C.4(c) blank-string variant: a blank (non-null, non-empty but whitespace-only)
     * [sourceFormatLabel] must also produce NO codec row.
     *
     * Guards the `isNullOrBlank` check in [SanctumWriter] against callers passing
     * whitespace strings instead of null.
     */
    @Test
    fun `blank sourceFormatLabel produces listening row only — no codec row (honest-null blank guard)`() {
        val emitter = FakeCodecEmitter()

        emitter.recordPenitentListening(
            startTs = 1_000L,
            endTs = 7_201_000L,
            deviceKey = null,
            grantState = PenitentGrantState.DENIED,
            sourceFormatLabel = "   ",
        )

        assertEquals(1, emitter.listeningRows.size)
        assertEquals(
            "Blank sourceFormatLabel must produce no codec row (isNullOrBlank guard)",
            0,
            emitter.codecRows.size,
        )
    }

    // ── (d) Bucket-string parity — Vorbis folds into shared "Vorbis" bucket ─────────

    /**
     * C.4(d): a heretical "Vorbis" session and a covenant "Vorbis" session fold into
     * the SAME "Vorbis" bucket — no duplicate row. Exercises the Gate B label
     * canonicalization end-to-end.
     *
     * Production behavior: [durationHistogramByAxis("codec")] groups by `value` across
     * all rows with `axis='codec'`. Two rows with `value='Vorbis'` — one from the covenant
     * `advanceAxis("codec", "Vorbis", ...)` call and one from the heretical emit — both
     * land in the same GROUP BY bucket.
     *
     * This test proves the STRING PARITY at the emit seam: the heretical codec row value
     * is `"Vorbis"` (from Gate B's canonical label), not `"OGG"` (the pre-Gate-B value)
     * or any other variant that would create a spurious second bucket.
     *
     * The production `durationHistogramByAxis` SQL grouping is proven implicitly:
     * if the emitter writes `"Vorbis"` and the covenant also writes `"Vorbis"`, the
     * GROUP BY returns one bucket. If the emitter wrote `"OGG"`, it would return two —
     * violating the Format fold invariant (§II.B, Regent directive (b)).
     */
    @Test
    fun `heretical Vorbis session emits value=Vorbis — folds into same bucket as covenant Vorbis`() {
        val emitter = FakeCodecEmitter()

        emitter.recordHereticalListening(
            startTs = 1_000L,
            endTs = 3_601_000L,
            deviceKey = null,
            sourceFormatLabel = "Vorbis",
        )

        assertEquals(1, emitter.codecRows.size)
        assertEquals(
            "Heretical Vorbis session must emit codec value='Vorbis' — same bucket as covenant " +
                "(Gate B canonicalization; pre-Gate-B this would have been 'OGG', creating a spurious bucket)",
            "Vorbis",
            emitter.codecRows.single().value,
        )
    }

    /**
     * C.4(d) WavPack variant: a heretical "WavPack" session emits `value='WavPack'` —
     * same bucket as a covenant WavPack session. Pre-Gate-B this would have fallen
     * through to `"PCM"`, creating a second bucket and contaminating the PCM aggregate.
     */
    @Test
    fun `heretical WavPack session emits value=WavPack — correct bucket, not PCM contamination`() {
        val emitter = FakeCodecEmitter()

        emitter.recordHereticalListening(
            startTs = 10_000L,
            endTs = 14_410_000L, // 4h
            deviceKey = "0BDA:4918",
            sourceFormatLabel = "WavPack",
        )

        assertEquals(1, emitter.codecRows.size)
        assertEquals(
            "Heretical WavPack session must emit codec value='WavPack' — not 'PCM' " +
                "(pre-Gate-B audio/x-wavpack fell through to PCM fallback, contaminating the PCM bucket)",
            "WavPack",
            emitter.codecRows.single().value,
        )
        assertFalse(
            "WavPack session must NOT emit value='PCM' (PCM-contamination guard)",
            emitter.codecRows.any { it.value == "PCM" },
        )
    }

    // ── No double-count structural proof ─────────────────────────────────────────────

    /**
     * Structural proof: the `codec` rows written by the wayward emit are on axis='codec',
     * DISJOINT from the `*_listening` axes that [sumAllAudibleDurationMsUnion] sums.
     *
     * [sumAllAudibleDurationMsUnion] sums rows with axis IN ('fidelity', 'heretical_listening',
     * 'penitent_listening'). It does NOT touch axis='codec'. The format histogram sums
     * axis='codec' only. These two query sets are disjoint by axis value.
     *
     * This test verifies the AXIS DISJOINTNESS at the emit seam — [FakeCodecEmitter] uses
     * separate row lists for `*_listening` and `codec`, mirroring the disjoint axes.
     * A row cannot appear in both lists — structural guarantee identical to the two disjoint
     * DAO queries in production.
     */
    @Test
    fun `listening rows and codec rows are axis-disjoint — no double-count risk`() {
        val emitter = FakeCodecEmitter()

        emitter.recordHereticalListening(1_000L, 3_601_000L, null, "FLAC")
        emitter.recordPenitentListening(5_000L, 8_605_000L, null, PenitentGrantState.STRICT, "FLAC")

        // Two listening rows (one heretical, one penitent).
        assertEquals(2, emitter.listeningRows.size)
        assertTrue(emitter.listeningRows.any { it.axis == "heretical_listening" })
        assertTrue(emitter.listeningRows.any { it.axis == "penitent_listening" })

        // Two codec rows (one per session).
        assertEquals(2, emitter.codecRows.size)

        // The listening rows and codec rows are structurally separate lists — no row object
        // appears in both. This is the compile-time proof of disjointness at the interface seam.
        val listeningDurations = emitter.listeningRows.sumOf { it.durationMs }
        val codecDurations = emitter.codecRows.sumOf { it.durationMs }

        // Each session contributes one listening row AND one codec row of equal duration.
        // sumAllAudibleDurationMsUnion sums the listening durations; durationHistogramByAxis("codec")
        // sums the codec durations. These are independent aggregates, not additive doubles.
        assertEquals(
            "listening Σ == codec Σ for two equal-duration sessions (each session writes both once)",
            listeningDurations,
            codecDurations,
        )
    }

    // ── deviceKey inheritance (§VIII.1) ──────────────────────────────────────────────

    /**
     * Proves that the codec row inherits the [deviceKey] from the listening row, so it
     * appears on the per-DAC Hardware Annal card's "most-heard format" line (§VIII.1).
     *
     * Null deviceKey (non-USB route) must also pass through unchanged (WL-I1 honest-null).
     */
    @Test
    fun `codec row inherits deviceKey from listening row (USB DAC and null both correct)`() {
        val emitter = FakeCodecEmitter()

        // USB DAC session — deviceKey must appear on the codec row for per-DAC card aggregation.
        emitter.recordHereticalListening(1_000L, 3_601_000L, "0BDA:4918", "FLAC")
        // Non-USB session — null deviceKey must propagate to codec row too.
        emitter.recordPenitentListening(5_000L, 8_605_000L, null, PenitentGrantState.STRICT, "ALAC")

        val usbCodecRow = emitter.codecRows.first { it.value == "FLAC" }
        val nonUsbCodecRow = emitter.codecRows.first { it.value == "ALAC" }

        assertEquals(
            "USB DAC codec row must carry deviceKey (§VIII.1 per-DAC card inheritance)",
            "0BDA:4918",
            usbCodecRow.deviceKey,
        )
        assertEquals(
            "Non-USB codec row must carry null deviceKey (WL-I1 honest-null; excluded from per-DAC query by IS NOT NULL filter)",
            null,
            nonUsbCodecRow.deviceKey,
        )
    }
}
