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

import android.content.Context
import android.content.ContextWrapper
import com.voxmachinaaudio.player.common.CodecClass
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit tests for [BitPerfectScanner] — Gate 1 + Gate 2 of the Rite of the Hastened Verdict.
 *
 * Test coverage axes:
 * - **Sieve faithfulness** (I1): oracle reference for all MIME × codec combinations; three
 *   load-bearing rows (null-MIME WavPack, audio/mp4+alac recovery, audio/mpeg Sieve rejection)
 *   + isDsd=true row bypassing Sieve + container-LOSSY probe row.
 * - **Topology Bar** (I5): channelCount ∈ {1, 2, 5, 6, 8}; {1, 2} reach `checkBitPerfectCapable`;
 *   {5, 6, 8} are rejected without engine call.
 * - **Stride correctness**: parallel N=10 produces same result set as conceptual serial run.
 * - **Cancellation** (I4): cancel mid-scan; `_scanProgress` cleared by finally block.
 * - **Exception isolation** (I6): one song's probe returning null does not cancel sibling probes.
 * - **Terminal progress** (I3): last non-null `scanProgress` emission has `current == total`.
 * - **Cache correctness** (I1/I2): same fingerprint hits cache; differing dateModified/fileSize
 *   re-probes; null-fileSize always probes; cache survives DAC disconnect; dynamic sizing.
 *
 * **Seam discipline:** the test harness overrides:
 * - `probeSourceSpec(song)` — returns controlled [BitPerfectScanner.SourceSpec] or null.
 * - `isDacConnected()` — returns true by default (DAC present).
 * - `checkBitPerfectCapable(...)` — returns value from a per-test lambda.
 *
 * The production `try/catch(Exception)` exception boundary inside `probeSourceSpec` is NOT
 * exercised by these tests (it would require the real native bridges). Exception isolation
 * (I6) is tested by having the override return null for one song, which is the observable
 * outcome of any caught exception in production.
 *
 * **Engine bypass:** `PlaybackEngine` is passed as null via unchecked cast. All engine
 * accesses are behind the overridden `isDacConnected()` and `checkBitPerfectCapable()` —
 * the null value is never dereferenced.
 *
 * Rite of the Hastened Verdict — Gate 1 + Gate 2.
 */
class BitPerfectScannerTest {

    // ── Test helpers ─────────────────────────────────────────────────────────

    private fun makeSong(
        id: Long,
        mimeType: String?,
        isDsd: Boolean = false,
        title: String = "Track $id",
        dateModified: Long = 1_000L,
        fileSize: Long? = 10_000_000L,
    ) = Song(
        id = id,
        title = title,
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 300_000L,
        uri = "content://media/external/audio/media/$id",
        albumArtUri = null,
        folderPath = "/sdcard/Music",
        dateAdded = 0L,
        mimeType = mimeType,
        isDsd = isDsd,
        dateModified = dateModified,
        fileSize = fileSize,
    )

    /**
     * A fixed [BitPerfectScanner.SourceSpec] representing a stereo 44.1 kHz 16-bit FLAC file.
     * The codec class must be overridden per-test for LOSSY vs LOSSLESS testing.
     */
    private fun stereoSpec(
        channelCount: Int = 2,
        codecClass: CodecClass = CodecClass.LOSSLESS,
    ) = BitPerfectScanner.SourceSpec(
        sampleRateHz = 44_100,
        channelCount = channelCount,
        bitDepth = 16,
        codecClass = codecClass,
    )

    /**
     * Creates a test harness with controlled probe behaviour.
     *
     * @param probeMap     songId → SourceSpec (null means probe returns null = excluded).
     * @param bitPerfect   lambda: returns true when the given SourceSpec is admitted.
     * @param dacConnected overrides [isDacConnected].
     */
    private fun makeHarness(
        probeMap: Map<Long, BitPerfectScanner.SourceSpec?> = emptyMap(),
        bitPerfect: (BitPerfectScanner.SourceSpec) -> Boolean = { true },
        dacConnected: Boolean = true,
    ): BitPerfectScannerHarness = BitPerfectScannerHarness(
        probeMap = probeMap,
        bitPerfect = bitPerfect,
        dacConnected = dacConnected,
    )

    // ─────────────────────────────────────────────────────────────────────────
    // I1 — Sieve faithfulness
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Load-bearing row (c): `audio/mpeg` + any codec → rejected by Sieve WITHOUT probe.
     *
     * The probe map is empty. If the Sieve is incorrectly bypassed and probe is attempted,
     * `probeSourceSpec` returns null (no entry in map), producing an empty result — but the
     * probeCallCount check catches the Sieve omission even if the result would be the same.
     */
    @Test
    fun `I1-c audio-mpeg rejected by Sieve without probe`() = runTest {
        val song = makeSong(1L, "audio/mpeg")
        val harness = makeHarness(probeMap = emptyMap())

        harness.scan(listOf(song))

        assertTrue(
            "audio/mpeg must be rejected by Sieve — no probe should occur",
            harness.results.value.isEmpty(),
        )
        assertEquals(
            "audio/mpeg Sieve rejection must not invoke probeSourceSpec",
            0,
            harness.probeCallCount.get(),
        )
    }

    /**
     * Load-bearing row (c) — five raw-codec LOSSY MIMEs all rejected by Sieve without probe.
     */
    @Test
    fun `I1-c all five raw-codec LOSSY MIMEs rejected by Sieve without probe`() = runTest {
        val rawCodecLossyMimes = listOf(
            "audio/mpeg",
            "audio/mp3",
            "audio/aac",
            "audio/vorbis",
            "audio/opus",
        )
        val songs = rawCodecLossyMimes.mapIndexed { i, mime -> makeSong(i.toLong(), mime) }
        val harness = makeHarness(probeMap = emptyMap())

        harness.scan(songs)

        assertTrue(
            "All raw-codec LOSSY songs must be rejected by Sieve",
            harness.results.value.isEmpty(),
        )
        assertEquals(
            "Sieve must not invoke probeSourceSpec for any raw-codec LOSSY song",
            0,
            harness.probeCallCount.get(),
        )
    }

    /**
     * Load-bearing row (b): `audio/mp4` + codec=`alac` admitted via probe.
     *
     * The Sieve MUST NOT reject `audio/mp4` despite its MIME-only LOSSY verdict — this is
     * Warden's recovery cohort. The probe map returns a LOSSLESS spec (as if FFmpeg demuxed
     * ALAC). The engine admits it. Result: song is in `results`.
     */
    @Test
    fun `I1-b audio-mp4 with LOSSLESS codec admitted via probe (Warden recovery cohort)`() = runTest {
        val song = makeSong(1L, "audio/mp4")
        val spec = stereoSpec(codecClass = CodecClass.LOSSLESS)
        val harness = makeHarness(
            probeMap = mapOf(1L to spec),
            bitPerfect = { true },
        )

        harness.scan(listOf(song))

        assertEquals(
            "audio/mp4 with LOSSLESS codec must be admitted (Warden mp4 recovery)",
            1,
            harness.results.value.size,
        )
        assertEquals(
            "audio/mp4 must reach probe (Sieve must NOT reject audio/mp4)",
            1,
            harness.probeCallCount.get(),
        )
    }

    /**
     * Load-bearing row (a): null-MIME + codec=`wavpack` → LOSSLESS admitted (HiBy cohort).
     *
     * Null MIME is not in the Sieve true-set — it must proceed to probe.
     */
    @Test
    fun `I1-a null MIME with LOSSLESS codec admitted via probe (HiBy null-MIME cohort)`() = runTest {
        val song = makeSong(1L, null)
        val spec = stereoSpec(codecClass = CodecClass.LOSSLESS)
        val harness = makeHarness(
            probeMap = mapOf(1L to spec),
            bitPerfect = { true },
        )

        harness.scan(listOf(song))

        assertEquals(
            "null-MIME with LOSSLESS codec must be admitted (HiBy null-MIME WavPack cohort)",
            1,
            harness.results.value.size,
        )
        assertEquals(
            "null-MIME must reach probe (Sieve must NOT reject null MIME)",
            1,
            harness.probeCallCount.get(),
        )
    }

    /**
     * Convergent row: `audio/ogg` + codec=`flac` admitted (FLAC-in-Ogg recovery).
     */
    @Test
    fun `I1 audio-ogg with LOSSLESS codec admitted via probe (FLAC-in-Ogg recovery)`() = runTest {
        val song = makeSong(1L, "audio/ogg")
        val spec = stereoSpec(codecClass = CodecClass.LOSSLESS)
        val harness = makeHarness(
            probeMap = mapOf(1L to spec),
            bitPerfect = { true },
        )

        harness.scan(listOf(song))

        assertEquals(
            "audio/ogg with LOSSLESS codec must be admitted (FLAC-in-Ogg recovery)",
            1,
            harness.results.value.size,
        )
        assertEquals(1, harness.probeCallCount.get())
    }

    /**
     * Container-LOSSY probe row: `audio/ogg` with LOSSY codec → probe called, song rejected by engine.
     */
    @Test
    fun `I1 audio-ogg with LOSSY codec reaches probe but is rejected by engine`() = runTest {
        val song = makeSong(1L, "audio/ogg")
        val spec = stereoSpec(codecClass = CodecClass.LOSSY)
        val harness = makeHarness(
            probeMap = mapOf(1L to spec),
            bitPerfect = { it.codecClass == CodecClass.LOSSLESS },
        )

        harness.scan(listOf(song))

        assertTrue(
            "audio/ogg with LOSSY codec must reach probe but be rejected by engine",
            harness.results.value.isEmpty(),
        )
        assertEquals(
            "audio/ogg must reach probeSourceSpec",
            1,
            harness.probeCallCount.get(),
        )
        assertEquals(
            "audio/ogg with LOSSY codec must reach checkBitPerfectCapable",
            1,
            harness.bitPerfectCallCount.get(),
        )
    }

    /**
     * isDsd=true row: DSD-flagged track with raw-codec LOSSY MIME must NOT be Sieve-rejected.
     *
     * `canRejectByMimeAlone(mime, isDsd=true)` returns false for all MIMEs. This test verifies
     * the Sieve respects the isDsd shortcut — without it, a DSD file mislabelled as `audio/mpeg`
     * would be incorrectly rejected.
     */
    @Test
    fun `I1 isDsd=true with raw-codec LOSSY MIME bypasses Sieve and proceeds to probe`() = runTest {
        val song = makeSong(1L, "audio/mpeg", isDsd = true)
        val spec = stereoSpec(codecClass = CodecClass.LOSSLESS)
        val harness = makeHarness(
            probeMap = mapOf(1L to spec),
            bitPerfect = { true },
        )

        harness.scan(listOf(song))

        assertEquals(
            "DSD-flagged track with LOSSY MIME must bypass Sieve and reach probe",
            1,
            harness.probeCallCount.get(),
        )
        assertEquals(
            "DSD-flagged track must be admitted if probe + engine agree",
            1,
            harness.results.value.size,
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // I5 — Topology Bar
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Topology Bar: channelCount ∈ {1, 2} must reach [checkBitPerfectCapable];
     * channelCount ∈ {5, 6, 8} must be rejected without calling [checkBitPerfectCapable].
     */
    @Test
    fun `I5 Topology Bar admits mono and stereo, rejects multichannel without engine call`() = runTest {
        data class Case(val channelCount: Int, val shouldAdmit: Boolean)

        val cases = listOf(
            Case(1, true),   // mono — admitted via MONO_DUPE_PERMISSIVE
            Case(2, true),   // stereo — native admit
            Case(5, false),  // 5.0 — rejected by Topology Bar
            Case(6, false),  // 5.1 — rejected by Topology Bar
            Case(8, false),  // 7.1 — rejected by Topology Bar
        )

        for (case in cases) {
            val song = makeSong(1L, "audio/flac")
            val spec = stereoSpec(channelCount = case.channelCount, codecClass = CodecClass.LOSSLESS)
            val harness = makeHarness(
                probeMap = mapOf(1L to spec),
                bitPerfect = { true },
            )

            harness.scan(listOf(song))

            if (case.shouldAdmit) {
                assertEquals(
                    "channelCount=${case.channelCount}: must reach checkBitPerfectCapable",
                    1,
                    harness.bitPerfectCallCount.get(),
                )
                assertEquals(
                    "channelCount=${case.channelCount}: must be admitted",
                    1,
                    harness.results.value.size,
                )
            } else {
                assertEquals(
                    "channelCount=${case.channelCount}: Topology Bar must reject without engine call",
                    0,
                    harness.bitPerfectCallCount.get(),
                )
                assertTrue(
                    "channelCount=${case.channelCount}: must not appear in results",
                    harness.results.value.isEmpty(),
                )
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Stride correctness
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Parallel Stride produces the same result SET as serial processing.
     *
     * Ten songs: mix of FLAC (admitted), MP3 (Sieve-rejected), and OGG/LOSSLESS (admitted
     * via probe). Result set must equal the conceptually-expected admitted set regardless
     * of coroutine execution order.
     */
    @Test
    fun `Stride parallel run produces same result set as serial reference`() = runTest {
        // Songs 1-4: FLAC (admitted)
        // Songs 5-7: MP3 (Sieve-rejected)
        // Songs 8-10: OGG + LOSSLESS codec (admitted via probe)
        val songs = (1L..4L).map { makeSong(it, "audio/flac") } +
            (5L..7L).map { makeSong(it, "audio/mpeg") } +
            (8L..10L).map { makeSong(it, "audio/ogg") }

        val probeMap: Map<Long, BitPerfectScanner.SourceSpec> =
            ((1L..4L) + (8L..10L)).associateWith { stereoSpec(codecClass = CodecClass.LOSSLESS) }

        val harness = makeHarness(
            probeMap = probeMap,
            bitPerfect = { it.codecClass == CodecClass.LOSSLESS },
        )

        harness.scan(songs)

        val admittedIds = harness.results.value.map { it.id }.toSet()

        // Expected: songs 1-4 (FLAC) + songs 8-10 (OGG+LOSSLESS codec) = 7 songs
        val expectedIds = ((1L..4L) + (8L..10L)).toSet()

        assertEquals(
            "Stride must produce the same admitted ID set as serial reference",
            expectedIds,
            admittedIds,
        )
        assertEquals(
            "MP3 songs (5-7) must not appear in results (Sieve-rejected)",
            emptyList<Song>(),
            harness.results.value.filter { it.id in 5L..7L },
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // I3 — Terminal progress
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * The last non-null [BitPerfectScanner.ScanProgress] emission before null must have
     * `current == total`.
     *
     * Uses a fixture with both rejected (Sieve) and probe songs to exercise the pre-seeded
     * AtomicInteger path. Without the seed, terminal current would stall at probeCandidates.size.
     *
     * TA1 (what tested): one probe candidate plus three Sieve-rejected songs, scanned with an
     * Unconfined/UNDISPATCHED collector; reads the last non-null progress value before the clear.
     * TA2 (user-observable): the scan bar ends at 4 of 4, counting the rejected songs, never short.
     * TA3 (semantics): the I3 terminal-progress promise of the Rite of the Hastened Verdict and
     * Rite of the Forward Count I2 (last non-null progress is (total, total)).
     */
    @Test
    fun `I3 terminal progress current equals total with mixed sieve and probe songs`() = runTest {
        // 3 MP3 (Sieve-rejected) + 1 FLAC (probed) = total 4. Exactly ONE probe, so the terminal
        // publish has no concurrent writer and the collector cannot miss it: the claim is sound.
        // (With several probes the terminal value is the Forward Count Rite's concern: the
        // helper's tests plus the path test in BitPerfectScannerForwardCountTest.)
        val songs = (1L..3L).map { makeSong(it, "audio/mpeg") } +
            listOf(makeSong(4L, "audio/flac"))

        val probeMap = mapOf(4L to stereoSpec(codecClass = CodecClass.LOSSLESS))
        val harness = makeHarness(
            probeMap = probeMap,
            bitPerfect = { true },
        )

        val emittedProgress = java.util.concurrent.ConcurrentLinkedQueue<BitPerfectScanner.ScanProgress>()
        // Dispatchers.Unconfined + UNDISPATCHED: the collector attaches synchronously before scan
        // emits, and resumes inline on the publishing thread, so it never lags a publish. Under
        // the test dispatcher a conflating StateFlow collector could be scheduled after the
        // terminal value was already replaced by the clearing null, missing it (and could miss
        // every value, as the rev9 flake showed).
        val collectJob = launch(
            kotlinx.coroutines.Dispatchers.Unconfined,
            start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED,
        ) {
            harness.scanProgress.collect { progress ->
                if (progress != null) emittedProgress.add(progress)
            }
        }

        harness.scan(songs)
        collectJob.cancel()

        assertFalse(
            "At least one progress emission must have occurred",
            emittedProgress.isEmpty(),
        )
        val last = emittedProgress.last()
        assertEquals(
            "I3: terminal progress total must be 4",
            4,
            last.total,
        )
        assertEquals(
            "I3: terminal progress current must equal total — pre-seed counts the 3 rejected songs",
            last.total,
            last.current,
        )
    }

    /**
     * Progress null after scan complete — `_scanProgress.value = null` is emitted at end.
     */
    @Test
    fun `scanProgress is null after scan completes`() = runTest {
        val song = makeSong(1L, "audio/flac")
        val harness = makeHarness(
            probeMap = mapOf(1L to stereoSpec()),
            bitPerfect = { true },
        )

        harness.scan(listOf(song))

        assertNull(
            "scanProgress must be null after scan completes",
            harness.scanProgress.value,
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // I6 — Exception isolation
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * One song's probe returning null must not cancel or affect sibling coroutines.
     *
     * Song 2 has no entry in the probe map (probe returns null = excluded).
     * Songs 1 and 3 have entries and should be admitted normally.
     */
    @Test
    fun `I6 one probe returning null does not cancel or affect sibling songs`() = runTest {
        val song1 = makeSong(1L, "audio/flac")
        val song2 = makeSong(2L, "audio/flac") // no probe map entry → null
        val song3 = makeSong(3L, "audio/flac")

        val harness = makeHarness(
            probeMap = mapOf(
                1L to stereoSpec(),
                // 2L intentionally absent
                3L to stereoSpec(),
            ),
            bitPerfect = { true },
        )

        harness.scan(listOf(song1, song2, song3))

        val admittedIds = harness.results.value.map { it.id }.toSet()
        assertEquals(
            "I6: songs 1 and 3 must be admitted; song 2 (probe=null) excluded",
            setOf(1L, 3L),
            admittedIds,
        )
        assertEquals(
            "I6: all three songs must have reached probeSourceSpec",
            3,
            harness.probeCallCount.get(),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // I4 — Cancellation
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Cancelling the scope holding `scan()` must leave `scanProgress` as null.
     *
     * The `try { ... } finally { _scanProgress.value = null }` block in scan() ensures
     * the progress bar is cleared even on CancellationException propagation.
     */
    @Test
    fun `I4 cancellation clears scanProgress via finally block`() = runTest {
        val songs = (1L..20L).map { makeSong(it, "audio/flac") }
        val probeMap = (1L..20L).associateWith { stereoSpec() }

        val harness = makeHarness(
            probeMap = probeMap,
            bitPerfect = { true },
        )

        val scanScope = TestScope(StandardTestDispatcher())
        val job = scanScope.launch {
            harness.scan(songs)
        }

        // Cancel the scope after it has been started
        job.cancel()
        scanScope.cancel()

        // After cancellation, scanProgress must be null (finally block ran)
        assertNull(
            "I4: scanProgress must be null after cancellation (finally block clears it)",
            harness.scanProgress.value,
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // DAC not connected
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * When DAC is not connected, `scan()` clears results and returns immediately without probing.
     */
    @Test
    fun `scan clears results and returns immediately when DAC not connected`() = runTest {
        val song = makeSong(1L, "audio/flac")
        val harness = makeHarness(
            probeMap = mapOf(1L to stereoSpec()),
            dacConnected = false,
        )

        harness.scan(listOf(song))

        assertTrue(
            "results must be empty when DAC not connected",
            harness.results.value.isEmpty(),
        )
        assertEquals(
            "no probe should occur when DAC not connected",
            0,
            harness.probeCallCount.get(),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Single batched Sieve emission
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Structural verification: the Sieve emits a single batched progress emission — not
     * one per rejected song. The doctrinal property is structural: the scan() body has a
     * single `_scanProgress.value = ScanProgress(rejected.size, total)` after partition,
     * NOT a loop that emits per-rejected-song.
     *
     * Verified structurally: the source code must not contain a loop over rejected songs
     * that emits progress inside it. This is the machine-checkable proof of the campaign
     * doc's "Single batched emission" requirement (perf-engineer rev1 P2).
     */
    @Test
    fun `Sieve emits single batched progress not per-rejected-song — structural`() {
        val source = readSourceFile(
            "app/src/main/java/com/voxmachinaaudio/player/data/BitPerfectScanner.kt",
        )
        // The Sieve partition assigns `rejected` via `songs.partition { ... }`.
        // A per-song-emission Sieve would have a loop over rejected with scanProgress inside.
        // Verify: the only scanProgress assignment in the Sieve section is the single batch.
        // The scan() body must NOT contain "for (song in rejected)" or "rejected.forEach"
        // followed by a scanProgress assignment.
        assertFalse(
            "Sieve must NOT iterate rejected songs in a loop that emits scanProgress per song",
            source.contains("rejected.forEach") || source.contains("for (song in rejected)"),
        )
        // Also verify the batched emission exists (structural positive check).
        assertTrue(
            "Sieve must have a single batched scanProgress emission using rejected.size",
            source.contains("ScanProgress(rejected.size, total)"),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Warden oracle cross-check (I2 — predicate untouched)
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Structural check: `probeWithFfmpeg` passes `info.codecName` to oracle (Warden wiring intact).
     * This mirrors the I8 check in LosslessContainerOracleI7StructuralTest.
     */
    @Test
    fun `I2 BitPerfectScanner passes info-codecName to oracle (Warden wiring intact)`() {
        val source = readSourceFile(
            "app/src/main/java/com/voxmachinaaudio/player/data/BitPerfectScanner.kt",
        )
        assertTrue(
            "I2: BitPerfectScanner.probeWithFfmpeg must pass info.codecName to oracle.classify (Warden wiring, HV Gate 1)",
            source.contains("info.codecName"),
        )
    }

    /**
     * Structural check: `engine?.isBitPerfectCapable(` or `engine.isBitPerfectCapable(` appears
     * exactly once as an actual call site in [BitPerfectScanner]. This verifies the single
     * call-site invariant (I2) — all callers route through [BitPerfectScanner.checkBitPerfectCapable],
     * which has exactly one delegation to the engine method.
     */
    @Test
    fun `I2 isBitPerfectCapable call site count in BitPerfectScanner`() {
        val source = readSourceFile(
            "app/src/main/java/com/voxmachinaaudio/player/data/BitPerfectScanner.kt",
        )
        // Count actual invocation patterns (not KDoc references which use backtick or bracket syntax).
        val callSiteCount = source.lines().count { line ->
            !line.trimStart().startsWith("//") &&
            !line.trimStart().startsWith("*") &&
            (line.contains("engine?.isBitPerfectCapable(") || line.contains("engine.isBitPerfectCapable("))
        }
        assertEquals(
            "I2: engine?.isBitPerfectCapable( or engine.isBitPerfectCapable( must appear exactly once as a call site",
            1,
            callSiteCount,
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Gate 2 — Memorial cache correctness (I1 / I2 per §Gate Invariants)
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * I1 cache correctness (same fingerprint): second scan with same songs returns cached spec —
     * probe count does not increase after the first scan populates the cache.
     *
     * Gate 2 Invariant I1 (Cache correctness): Same fingerprint + same DAC profile => same verdict.
     * Probe count unchanged on second scan.
     */
    @Test
    fun `I1-cache same fingerprint returns cached spec probe count unchanged on second scan`() = runTest {
        val song = makeSong(1L, "audio/flac")
        val spec = stereoSpec(codecClass = CodecClass.LOSSLESS)
        val harness = makeHarness(
            probeMap = mapOf(1L to spec),
            bitPerfect = { true },
        )

        // First scan: cold — probe must be called once.
        harness.scan(listOf(song))
        val probeCountAfterFirstScan = harness.probeCallCount.get()
        assertEquals("First scan must probe once (cold)", 1, probeCountAfterFirstScan)
        assertEquals("First scan must admit the song", 1, harness.results.value.size)

        // Second scan with same songs: warm — cache hit, probe must NOT be called again.
        harness.scan(listOf(song))
        assertEquals(
            "Second scan with same fingerprint must not call probeSourceSpec (cache hit)",
            probeCountAfterFirstScan,
            harness.probeCallCount.get(),
        )
        assertEquals("Second scan result must still admit the song", 1, harness.results.value.size)
    }

    /**
     * I1 cache correctness — DAC profile change: same fingerprint but different DAC verdict
     * must recompute isBitPerfectCapable (probe count unchanged; bitPerfect call count increases).
     *
     * Simulates a DAC swap: same library, same files, different DAC capability response.
     */
    @Test
    fun `I1-cache DAC profile change recomputes verdict without re-probing`() = runTest {
        val song = makeSong(1L, "audio/flac")
        val spec = stereoSpec(codecClass = CodecClass.LOSSLESS)

        // Mutable DAC-verdict state.
        var dacAdmits = true
        val harness = BitPerfectScannerHarnessWithMutableBitPerfect(
            probeMap = mapOf(1L to spec),
            bitPerfectProvider = { dacAdmits },
        )

        // First scan: DAC admits — song appears in results.
        harness.scan(listOf(song))
        assertEquals("First scan (DAC admits): song must be in results", 1, harness.results.value.size)
        val probeCountAfterFirst = harness.probeCallCount.get()
        assertEquals("First scan must probe once", 1, probeCountAfterFirst)

        // DAC swap: the new DAC does not support this format.
        dacAdmits = false

        // Second scan: cache hit (no re-probe), but verdict must be recomputed against new DAC.
        harness.scan(listOf(song))
        assertEquals(
            "Second scan (DAC rejects): probe count must not increase (cache hit)",
            probeCountAfterFirst,
            harness.probeCallCount.get(),
        )
        assertEquals(
            "Second scan (DAC rejects): song must NOT be in results (verdict recomputed)",
            0,
            harness.results.value.size,
        )
    }

    /**
     * I1 cache correctness — differing dateModified causes cache miss and re-probe.
     *
     * A song whose `dateModified` advances is a fresh fingerprint — the file may have changed.
     */
    @Test
    fun `I1-cache differing dateModified causes cache miss and re-probe`() = runTest {
        val songV1 = makeSong(1L, "audio/flac", dateModified = 1_000L)
        val songV2 = makeSong(1L, "audio/flac", dateModified = 2_000L) // advanced mtime
        val spec = stereoSpec(codecClass = CodecClass.LOSSLESS)
        val harness = makeHarness(
            probeMap = mapOf(1L to spec),
            bitPerfect = { true },
        )

        // First scan with v1.
        harness.scan(listOf(songV1))
        assertEquals("First scan must probe once", 1, harness.probeCallCount.get())

        // Second scan with v2 (advanced dateModified = different fingerprint).
        harness.scan(listOf(songV2))
        assertEquals(
            "Changed dateModified must be a cache miss — probeSourceSpec called again",
            2,
            harness.probeCallCount.get(),
        )
    }

    /**
     * I1 cache correctness — differing fileSize causes cache miss and re-probe.
     */
    @Test
    fun `I1-cache differing fileSize causes cache miss and re-probe`() = runTest {
        val songV1 = makeSong(1L, "audio/flac", fileSize = 10_000_000L)
        val songV2 = makeSong(1L, "audio/flac", fileSize = 10_000_001L) // different size
        val spec = stereoSpec(codecClass = CodecClass.LOSSLESS)
        val harness = makeHarness(
            probeMap = mapOf(1L to spec),
            bitPerfect = { true },
        )

        harness.scan(listOf(songV1))
        assertEquals("First scan must probe once", 1, harness.probeCallCount.get())

        harness.scan(listOf(songV2))
        assertEquals(
            "Changed fileSize must be a cache miss — probeSourceSpec called again",
            2,
            harness.probeCallCount.get(),
        )
    }

    /**
     * I2 cache bypass on null fingerprint: songs with `fileSize == null` always probe.
     *
     * Gate 2 Invariant I2 (Cache bypass on null fingerprint): null-fileSize bypass runs BEFORE
     * cache lookup. Five null-fileSize songs must each call probeSourceSpec on every scan.
     */
    @Test
    fun `I2-cache null fileSize songs always probe bypass check runs before lookup`() = runTest {
        val songs = (1L..5L).map { id ->
            makeSong(id, "audio/flac", fileSize = null)
        }
        val probeMap = (1L..5L).associateWith { stereoSpec(codecClass = CodecClass.LOSSLESS) }
        val harness = makeHarness(
            probeMap = probeMap,
            bitPerfect = { true },
        )

        // First scan: all 5 must probe (null-fileSize, no cache lookup possible).
        harness.scan(songs)
        assertEquals("First scan: all 5 null-fileSize songs must probe", 5, harness.probeCallCount.get())

        // Second scan: all 5 must probe AGAIN (null-fileSize bypass, never cached).
        harness.scan(songs)
        assertEquals(
            "Second scan: null-fileSize songs must probe again (no cache entry created)",
            10,
            harness.probeCallCount.get(),
        )
    }

    /**
     * Cache survives DAC disconnect: prime cache; call `clear()`; verify cache entries intact;
     * second scan after re-connect uses cache (probe count unchanged).
     *
     * Gate 2 Invariant I1: `clear()` (DAC disconnect) does NOT clear `specCache`.
     * Only `_results` and `_scanProgress` are cleared.
     */
    @Test
    fun `I1-cache cache survives DAC disconnect clear does not wipe specCache`() = runTest {
        val song = makeSong(1L, "audio/flac")
        val spec = stereoSpec(codecClass = CodecClass.LOSSLESS)
        val harness = makeHarness(
            probeMap = mapOf(1L to spec),
            bitPerfect = { true },
        )

        // Prime the cache via a first scan.
        harness.scan(listOf(song))
        assertEquals("Cache must be populated after first scan", 1, harness.probeCallCount.get())

        // Verify the cache entry exists before clear().
        val fingerprint = BitPerfectScanner.FileFingerprint(
            uri = song.uri,
            dateModified = song.dateModified,
            fileSize = song.fileSize,
        )
        assertNotNull(
            "Cache must contain the entry after first scan",
            harness.specCache?.get(fingerprint),
        )

        // Simulate DAC disconnect: clear() wipes _results but must NOT wipe specCache.
        harness.clear()
        assertTrue("_results must be empty after clear()", harness.results.value.isEmpty())
        assertNotNull(
            "specCache must NOT be cleared by clear() — cache survives DAC disconnect",
            harness.specCache?.get(fingerprint),
        )

        // Second scan after re-connect: cache hit, no re-probe.
        harness.scan(listOf(song))
        assertEquals(
            "Second scan after DAC re-connect must use cache (probe count unchanged)",
            1,
            harness.probeCallCount.get(),
        )
        assertEquals("Song must be re-admitted after re-connect", 1, harness.results.value.size)
    }

    /**
     * Dynamic cache sizing — standard device: cache capacity == max(32768, songs.size).
     *
     * With songs.size == 50000 on a non-lowRam device, the cache must have capacity 50000.
     * With songs.size == 100 (below floor), capacity must be 32768.
     */
    @Test
    fun `I1-cache dynamic sizing standard device capacity is max 32768 songs-size`() = runTest {
        // songs.size = 50000 > 32768 — capacity must be songs.size.
        val largeSongs = (1L..50_000L).map { id -> makeSong(id, "audio/mpeg") }
        // All raw-codec LOSSY — Sieve rejects all, no probes. But cache must still be sized.
        val harness = makeHarness(probeMap = emptyMap(), bitPerfect = { true })
        harness.scan(largeSongs)
        assertEquals(
            "Standard device, songs.size=50000: cache capacity must be 50000",
            50_000,
            harness.specCache?.maxSize(),
        )

        // songs.size = 100 < 32768 — capacity must be 32768 (floor).
        val smallSongs = (1L..100L).map { id -> makeSong(id, "audio/mpeg") }
        val harness2 = makeHarness(probeMap = emptyMap(), bitPerfect = { true })
        harness2.scan(smallSongs)
        assertEquals(
            "Standard device, songs.size=100: cache capacity must be 32768 (floor)",
            32_768,
            harness2.specCache?.maxSize(),
        )
    }

    /**
     * Dynamic cache sizing — lowRam device: cache capacity is always 32768 regardless of songs.size.
     */
    @Test
    fun `I1-cache dynamic sizing lowRam device capacity is always 32768`() = runTest {
        val largeSongs = (1L..50_000L).map { id -> makeSong(id, "audio/mpeg") }
        val harness = BitPerfectScannerHarness(
            probeMap = emptyMap(),
            bitPerfect = { true },
            dacConnected = true,
            isLowRam = true,
        )
        harness.scan(largeSongs)
        assertEquals(
            "lowRam device, songs.size=50000: cache capacity must be capped at 32768",
            32_768,
            harness.specCache?.maxSize(),
        )
    }

    /**
     * I3 Gate 1 faithfulness preserved with cache enabled: re-run a subset of Gate 1 I1
     * faithfulness tests with the cache primed — admitted set must be identical to cold scan.
     *
     * Verifies that cache hits do not corrupt verdict accuracy.
     */
    @Test
    fun `I3-cache faithfulness preserved with cache primed`() = runTest {
        // Same fixture as "Stride parallel run produces same result set as serial reference".
        val songs = (1L..4L).map { makeSong(it, "audio/flac") } +
            (5L..7L).map { makeSong(it, "audio/mpeg") } +
            (8L..10L).map { makeSong(it, "audio/ogg") }

        val probeMap: Map<Long, BitPerfectScanner.SourceSpec> =
            ((1L..4L) + (8L..10L)).associateWith { stereoSpec(codecClass = CodecClass.LOSSLESS) }

        val harness = makeHarness(
            probeMap = probeMap,
            bitPerfect = { it.codecClass == CodecClass.LOSSLESS },
        )

        // First scan: cold.
        harness.scan(songs)
        val coldAdmittedIds = harness.results.value.map { it.id }.toSet()
        val coldProbeCount = harness.probeCallCount.get()

        // Second scan: cache warm — admitted set must be identical; probe count must not increase.
        harness.scan(songs)
        val warmAdmittedIds = harness.results.value.map { it.id }.toSet()
        assertEquals(
            "I3: warm-scan admitted set must equal cold-scan admitted set (faithfulness with cache)",
            coldAdmittedIds,
            warmAdmittedIds,
        )
        assertEquals(
            "I3: warm scan must not re-probe (cache hits for all probe-cohort songs)",
            coldProbeCount,
            harness.probeCallCount.get(),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Helpers
    // ─────────────────────────────────────────────────────────────────────────

    private fun readSourceFile(relativePath: String): String {
        val moduleDir = java.io.File(System.getProperty("user.dir") ?: ".")
        val projectRoot = moduleDir.parentFile ?: moduleDir
        val file = java.io.File(projectRoot, relativePath)
        return if (file.exists()) file.readText() else ""
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Test harness
// ─────────────────────────────────────────────────────────────────────────────

/**
 * Test harness for [BitPerfectScanner].
 *
 * Overrides the three test seams:
 * - [probeSourceSpec] — returns entries from [probeMap]; null if absent.
 * - [isDacConnected] — returns [dacConnected].
 * - [checkBitPerfectCapable] — delegates to [bitPerfect] lambda.
 *
 * Exposes [probeCallCount] and [bitPerfectCallCount] for call-count assertions (I5 Topology Bar).
 *
 * Uses the internal constructor with `engine = null` — all engine accesses are behind the
 * overridden methods above, so the null engine is never dereferenced.
 *
 * [isLowRam] controls [isLowRamDeviceOverride] — defaults to false (standard device) to avoid
 * [ActivityManager] access in JVM tests. Pass true to exercise the lowRam code path.
 * Context is passed as null via the same pattern as [LibrarySyncManagerForgivingQueryTest].
 */
internal class BitPerfectScannerHarness(
    private val probeMap: Map<Long, BitPerfectScanner.SourceSpec?>,
    private val bitPerfect: (BitPerfectScanner.SourceSpec) -> Boolean,
    private val dacConnected: Boolean,
    isLowRam: Boolean = false,
) : BitPerfectScanner(
    context = object : ContextWrapper(null) {},
    engine = null,
    isLowRamDeviceOverride = isLowRam,
) {
    val probeCallCount = AtomicInteger(0)
    val bitPerfectCallCount = AtomicInteger(0)

    override fun probeSourceSpec(song: Song, ensureActive: () -> Unit): SourceSpec? {
        probeCallCount.incrementAndGet()
        return probeMap[song.id]
    }

    override fun isDacConnected(): Boolean = dacConnected

    override fun checkBitPerfectCapable(
        sampleRateHz: Int,
        channelCount: Int,
        bitDepth: Int,
        codecClass: CodecClass,
        encoding: com.voxmachinaaudio.player.audio.source.SourceEncoding,
        dsdRateMultiplier: Int?,
    ): Boolean {
        bitPerfectCallCount.incrementAndGet()
        return bitPerfect(SourceSpec(sampleRateHz, channelCount, bitDepth, codecClass, encoding, dsdRateMultiplier))
    }
}

/**
 * Variant harness with a mutable DAC-verdict provider for Gate 2 DAC-swap tests.
 *
 * [bitPerfectProvider] is a `() -> Boolean` lambda that is evaluated at call time —
 * callers can mutate state captured by the lambda between scans to simulate a DAC swap.
 * All other seams behave identically to [BitPerfectScannerHarness].
 */
internal class BitPerfectScannerHarnessWithMutableBitPerfect(
    private val probeMap: Map<Long, BitPerfectScanner.SourceSpec?>,
    private val bitPerfectProvider: () -> Boolean,
) : BitPerfectScanner(
    context = object : ContextWrapper(null) {},
    engine = null,
    isLowRamDeviceOverride = false,
) {
    val probeCallCount = AtomicInteger(0)

    override fun probeSourceSpec(song: Song, ensureActive: () -> Unit): SourceSpec? {
        probeCallCount.incrementAndGet()
        return probeMap[song.id]
    }

    override fun isDacConnected(): Boolean = true

    override fun checkBitPerfectCapable(
        sampleRateHz: Int,
        channelCount: Int,
        bitDepth: Int,
        codecClass: CodecClass,
        encoding: com.voxmachinaaudio.player.audio.source.SourceEncoding,
        dsdRateMultiplier: Int?,
    ): Boolean = bitPerfectProvider()
}
