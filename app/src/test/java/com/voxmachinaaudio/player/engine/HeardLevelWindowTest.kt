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

package com.voxmachinaaudio.player.engine

import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange
import com.voxmachinaaudio.player.data.loudness.GainSourceCascade
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.engine.gain.GainController
import com.voxmachinaaudio.player.engine.gain.LoudnessLevel
import com.voxmachinaaudio.player.engine.gain.NO_CEILING_DB
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.engine.queue.PlaybackQueueCoordinator
import com.voxmachinaaudio.player.engine.queue.QueueEventBridge
import com.voxmachinaaudio.player.engine.queue.QueueManager
import com.voxmachinaaudio.player.engine.queue.commitHeardLevelThroughBracket
import com.voxmachinaaudio.player.engine.queue.heardLevelTrack
import com.voxmachinaaudio.player.engine.queue.wireHeardLevelBoundary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import sun.misc.Unsafe
import kotlin.math.pow

/**
 * Rite of the Heard Level G2 (the Rite of the Heard Level, §12, the G2 lock, RATIFIED 2026-11-17):
 * under HARDWARE normalization every DAC dispatch reads the HEARD track's level (L1''), the HARDWARE arm of the controller's
 * `appliedOf` over its `displayed` state, at the dispatch's own setpoint and range, unquantized. Invariants proven here:
 * I-HL2-1 (outside any window heard == live), I-HL2-2 (inside a window no dispatch carries the committed track's level) and
 * I-HL2-3 (the T14 seed runs with the ledger at 0, so the skip's dispatch carries the new track's level).
 *
 * PATH (Logis P0: the DAC value, never a hook count, never a re-implementation):
 * - a REAL [GainController] whose pending window is the bridge's OWN ledger (`pendingBoundaries = { bridge.pendingTransitionCount
 *   .get() }`, as the production constructor site wires it), on an Unsafe-allocated [PlaybackEngine];
 * - the engine's REAL hook installer (`installNormalizationBoundaryHooks`, the body `init` calls): the bracket
 *   (`GainController.stageBoundaryAround`), the push (`boundaryPushed`), the boundary (`onBoundaryReached`) and the clear
 *   (`boundaryCleared`). The brief's "onBoundaryStaged" is not a production name: these four are the mechanism;
 * - the REAL writers (`setLoudnessLevel`, `setLoudnessCredit`, `setReplayGain`, `setNormalizationSource`, `setRgSink`, and the
 *   engine's own `seedLoudnessGain` with a real BassPrint resolution for the credit);
 * - the REAL `handleBoundaryEvent` -> `applyBoundaryTransition` and the REAL `cancelSpeculation`;
 * - the dispatch's read as the service makes it: the engine hook's stand-in records
 *   `engine.heardNormalizationGainDbForHvc(engine.hvcVolumeDbValue, engine.hvcVolumeRange)`, the resync body's `targetDb` and
 *   the dispatch's own range, both pinned as text in the last test.
 *
 * DECLARED LIMITS: `PlaybackService.dispatchHvcSetCurLocked` cannot run on the JVM without a USB device (UsbDevice,
 * UsbDeviceConnection, `HvcVolumeWriter`, `engine.acDispatcher`, inside a Service), so its one read is pinned as text and
 * resolved here. The stand-in omits the service lambda's live sink gate and the `rgResyncGeneration` trailing-edge coalescing
 * (both unchanged by the rite). The commit side is a hand-mirror of the commit callback's ORDER (count, bracket, push, pushed
 * hook; `commitHeardLevelThroughBracket`), because the placement runs on the pacing thread inside a real session; that order is
 * pinned by source in `PlaybackEngineTrueBoundaryStagingTest`. The T14 post-ack sequence is text-pinned in
 * `HeardLevelBoundaryTest`. The declared residue of §12 (withdrawn arm, cancel or seek after the seed, gen-stale with another
 * boundary pending, skip-fade tail, rollback, sink toggle in a window, stacked late correction, writer TOCTOU) is NOT pinned
 * here as behaviour.
 *
 * Every figure is worked by hand from `HvcRangeClamp.boundedNormalizationDb` (the HARDWARE arm of `appliedNormalization`):
 * `applied = min(total, ceilHw - setpoint)` with `ceilHw = min(range.maxDb, max(0 dB, setpoint))`, no bound with a null range.
 * Attestation standard: `Doctrine/test_attestation_charter.md`. JVM (Robolectric, as the sibling engine rigs that install a DAC
 * range run); no emulator.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HeardLevelWindowTest {

    private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").let { it.isAccessible = true; it.get(null) as Unsafe }

    private fun setField(target: Any, name: String, value: Any?) =
        PlaybackEngine::class.java.getDeclaredField(name).let { it.isAccessible = true; it.set(target, value) }

    private fun lin(db: Double): Float = 10.0.pow(db / 20.0).toFloat()

    /** A Measured selection: want = -18 LUFS (the target) - [lufs], exact for whole figures. */
    private fun measured(lufs: Double): GainSourceCascade.Selection =
        GainSourceCascade.select(measuredLufs = lufs, measuredTruePeakDbtp = -1.0, sessionTags = null)

    /** A BassPrint resolution whose stage costs [creditDb] of level: `temperedCreditDb` returns it as the credit. */
    private fun bassPrint(creditDb: Double): TemperedResolution =
        TemperedResolution.Tempered(
            liftDb = 0.0, shelfGain = 0.0, boundLinear = 1.0, headroomLinear = 1.0,
            netLevelDb = -creditDb, reachesTarget = true, tiers = emptySet(),
        )

    private class Rig(
        val engine: PlaybackEngine,
        val gc: GainController,
        val bridge: QueueEventBridge,
        val coordinator: PlaybackQueueCoordinator,
        val sent: MutableList<Float>,
    )

    /** An engine on HARDWARE + [source], the DAC [range] in hand and the setpoint at [setpoint], with the window wired as production wires it. */
    private fun rig(
        source: NormalizationSource = NormalizationSource.LOUDNESS,
        range: HvcVolumeRange? = R0,
        setpoint: Float = -40f,
    ): Rig {
        val engine = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        installUsbRange(engine, range)
        val coordinator = PlaybackQueueCoordinator(QueueManager(listOf(heardLevelTrack("a"), heardLevelTrack("b"), heardLevelTrack("c"))))
        val bridge = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        // The bridge's ledger first: the controller's window reads it at every write.
        wireHeardLevelBoundary(bridge, coordinator)
        val gc = GainController(
            dvcEnabled = { true },
            onGainChanged = { _, _ -> },
            onNormalizationChanged = { _, _ -> },
            pendingBoundaries = { bridge.pendingTransitionCount.get() },
        )
        setField(engine, "gainController", gc)
        setField(engine, "queueEventBridge", bridge)
        engine.installNormalizationBoundaryHooks()
        gc.setRgSink(RgSink.HARDWARE)
        gc.setNormalizationSource(source)
        gc.setHvcVolumeDb(setpoint)
        val sent = mutableListOf<Float>()
        // The service lambda's stand-in: what the SET_CUR offset would be, read as the dispatch reads it.
        engine.onHardwareRgBoundary = { sent.add(dispatchRead(engine)) }
        // The engine init's delegate (pinned as text in the last test).
        bridge.onHardwareRgBoundary = { engine.onHardwareRgBoundary?.invoke() }
        return Rig(engine, gc, bridge, coordinator, sent)
    }

    /** The dispatch's read: `heardNormalizationGainDbForHvc(db, range)` with the resync body's `targetDb` and the dispatch's range. */
    private fun dispatchRead(engine: PlaybackEngine, db: Float = engine.hvcVolumeDbValue): Float =
        engine.heardNormalizationGainDbForHvc(db, engine.hvcVolumeRange)

    private fun live(r: Rig): Float = r.engine.normalizationGainDbForHvc

    private fun coldSeed(r: Rig, lufs: Double, songId: Long, creditDb: Double = 0.0) =
        r.engine.seedLoudnessGain(measured(lufs), suppressHardwareBoundary = false, songId = songId, tempered = { bassPrint(creditDb) })

    /** The drain-swap / T14 seed's shape: suppressed hardware dispatch, credited from the resolution in hand. */
    private fun swapSeed(r: Rig, lufs: Double, songId: Long, creditDb: Double = 0.0) =
        r.engine.seedLoudnessGain(measured(lufs), suppressHardwareBoundary = true, songId = songId, tempered = { bassPrint(creditDb) })

    private fun commit(r: Rig, to: String, seed: () -> Unit, beforeBracket: () -> Unit = {}, generation: Long = r.coordinator.currentGeneration.get()) =
        commitHeardLevelThroughBracket(r.bridge, r.coordinator, to, seed, beforeBracket, generation)

    private fun boundary(r: Rig) = r.bridge.handleBoundaryEvent(r.bridge.cancellationEpoch.get())

    // ---- I-HL2-1: outside any window, heard == live ----

    /**
     * TA1 (what tested): On a bare REAL [GainController] (no window: the default ledger is 0). For each source,
     *   set through the real writers (LOUDNESS also under each of the DISABLED, DIGITAL and HARDWARE sinks, compared with the
     *   HARDWARE arm) (LOUDNESS: want +4 with a BassPrint credit of +2, total 6; REPLAYGAIN: a +6 dB scalar;
     *   NONE), at setpoints -40, -40.2 (off the 0.5 dB grid), -3, -0.3 and +2 and ranges (-60, 0, 0.5), (-60, +6, 0.5) and none:
     *   `heardHardwareNormalizationDb(setpoint, range)` equals `liveAppliedNormalization(HARDWARE, range).appliedDb` exactly, and
     *   the hand-figures hold. Hand-figures (LOUDNESS, total 6): -40 on (-60,0): ceilHw 0, room 40, applied 6; -40.2 on (-60,0):
     *   6 unquantized (the readout's grid landing would give 6.2: snap(-34.2) = -34); -3 on (-60,0): room 3, applied 3 (bound
     *   engaged); -3 with no range: 6; +2 on (-60,+6): ceilHw min(6, 2) = 2, room 0, applied 0; -0.3 on (-60,+6): ceilHw 0, room
     *   0.3, applied 0.3. REPLAYGAIN +6: -3 on (-60,0) gives 3; -40 with no range gives 6 (the readout's accessor would give 0 for
     *   ReplayGain and for a null range). NONE: 0 everywhere.
     * TA2 (user-observable): Between track changes, a volume press, an attach or a resume sets the DAC to exactly the level it set
     *   before this gate: the BassPrint credit returned, the unit's own ceiling respected, no grid rounding added.
     * TA3 (semantics): I-HL2-1 (G2 lock: every source, sink, setpoint and range); L1'' (HARDWARE arm, unquantized, the
     *   dispatch's own setpoint and range); Rite of the Returned Level L2 (the hardware bound).
     */
    @Test
    fun `outside a window the heard level equals the live level for every source, setpoint and range`() {
        val gc = GainController(dvcEnabled = { true }, onGainChanged = { _, _ -> })
        gc.setRgSink(RgSink.HARDWARE)

        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setLoudnessLevel(LoudnessLevel(A, 4f, 0f, NO_CEILING_DB, true, true), credit = { 2f })
        // The heard read is the HARDWARE arm whatever the selected sink (L1''; the sink gate is the dispatch's, L5'').
        for (sink in RgSink.values()) {
            gc.setRgSink(sink)
            assertHeardIsLive(gc, "LOUDNESS under the $sink sink")
        }
        gc.setRgSink(RgSink.HARDWARE)
        assertEquals(6f, gc.heardHardwareNormalizationDb(-40f, R0), 1e-5f)
        assertEquals("unquantized off the grid", 6f, gc.heardHardwareNormalizationDb(-40.2f, R0), 1e-4f)
        assertEquals("bound engaged near the ceiling", 3f, gc.heardHardwareNormalizationDb(-3f, R0), 1e-5f)
        assertEquals("no range, no bound", 6f, gc.heardHardwareNormalizationDb(-3f, null), 1e-5f)
        assertEquals("a positive setpoint is never raised", 0f, gc.heardHardwareNormalizationDb(2f, R6), 1e-5f)
        assertEquals(0.3f, gc.heardHardwareNormalizationDb(-0.3f, R6), 1e-5f)

        gc.setNormalizationSource(NormalizationSource.REPLAYGAIN)
        gc.setReplayGain(lin(6.0))
        assertHeardIsLive(gc, "REPLAYGAIN")
        assertEquals(3f, gc.heardHardwareNormalizationDb(-3f, R0), 1e-4f)
        assertEquals(6f, gc.heardHardwareNormalizationDb(-40f, null), 1e-4f)

        gc.setNormalizationSource(NormalizationSource.NONE)
        assertHeardIsLive(gc, "NONE")
        assertEquals(0f, gc.heardHardwareNormalizationDb(-3f, R0), 0f)
    }

    private fun assertHeardIsLive(gc: GainController, label: String) {
        for (setpoint in listOf(-40f, -40.2f, -3f, -0.3f, 2f)) {
            gc.setHvcVolumeDb(setpoint)
            for (range in listOf(R0, R6, null)) {
                assertEquals(
                    "$label at setpoint $setpoint, range $range",
                    gc.liveAppliedNormalization(RgSink.HARDWARE, range).appliedDb,
                    gc.heardHardwareNormalizationDb(setpoint, range),
                    0f,
                )
            }
        }
    }

    // ---- I-HL2-2: inside a window, every writer; then the boundary ----

    private class Writer(
        val name: String,
        val source: NormalizationSource,
        /** The heard (outgoing) level, by hand. */
        val heardDb: Float,
        /** The live (leading) level after the write, by hand. */
        val liveDb: Float,
        val write: (Rig) -> Unit,
        /** True: the write runs in the span between the commit's count and the placement's bracket. */
        val beforeBracket: Boolean = false,
        /**
         * False for the sink flip: under the DIGITAL sink the service's live sink gate sends no SET_CUR at the boundary (the
         * stand-in here omits that gate), and a sink toggle inside a window is a declared limit (F-HL-4 (b)). Its boundary is
         * not asserted.
         */
        val boundaryAsserted: Boolean = true,
    )

    /**
     * Setpoint -40 on (-60, 0, 0.5): 40 dB of room, so the bound masks nothing and every level is its total.
     * LOUDNESS window: A cold-seeded at want +2 with a BassPrint credit of +1.5 (heard 3.5); B committed through the bracket at
     * want +8, credit 0 (live 8). REPLAYGAIN window: A at -2 dB (heard -2), B committed at -7 dB (live -7).
     */
    private fun writers(): List<Writer> = listOf(
        Writer("a late loudness correction for B (setLoudnessLevel)", NormalizationSource.LOUDNESS, 3.5f, 5f, { r ->
            r.gc.setLoudnessLevel(LoudnessLevel(B, 5f, 0f, NO_CEILING_DB, true, true))
        }),
        Writer("BassPrint's credit for B (setLoudnessCredit)", NormalizationSource.LOUDNESS, 3.5f, 10f, { r ->
            assertTrue("premise: the held level is B's and creditable", r.gc.setLoudnessCredit(B, 2f))
        }),
        Writer("the next track's seed again (the backstop's seedLoudnessGain, want +6, credit +2.5)", NormalizationSource.LOUDNESS, 3.5f, 8.5f, { r ->
            swapSeed(r, -24.0, B, creditDb = 2.5)
        }),
        Writer("a source flip to NONE (setNormalizationSource)", NormalizationSource.LOUDNESS, 3.5f, 0f, { r ->
            r.gc.setNormalizationSource(NormalizationSource.NONE)
        }),
        Writer("a sink flip to DIGITAL (setRgSink): the HARDWARE read is sink-neutral, so live stays B's", NormalizationSource.LOUDNESS, 3.5f, 8f, { r ->
            r.gc.setRgSink(RgSink.DIGITAL)
            assertEquals("premise: the sink moved", RgSink.DIGITAL, r.gc.rgSink.value)
        }, boundaryAsserted = false),
        Writer("a ReplayGain write for B (setReplayGain, -9 dB)", NormalizationSource.REPLAYGAIN, -2f, -9f, { r ->
            r.gc.setReplayGain(lin(-9.0))
        }),
        Writer("a source flip to NONE between the commit and the placement", NormalizationSource.LOUDNESS, 3.5f, 0f, { r ->
            r.gc.setNormalizationSource(NormalizationSource.NONE)
        }, beforeBracket = true),
    )

    /**
     * TA1 (what tested): For each writer, on a fresh rig: A is heard (outside the window heard == live, premise); B is committed
     *   through the real bracket (the count raised first, so the window opens at the commit); the writer runs (after the commit,
     *   or in the span between the count and the bracket). After it the dispatch's read (`heardNormalizationGainDbForHvc` at the
     *   setpoint and range) is still A's level by hand, while the live leading level (`normalizationGainDbForHvc`) is B's
     *   post-write level by hand. Then B's boundary through the real `handleBoundaryEvent`: the dispatch the hook mints carries
     *   exactly the new live level (not asserted for the sink flip, whose boundary dispatch the service's live gate withholds).
     *   Writers: `setLoudnessLevel`, `setLoudnessCredit`, the engine's `seedLoudnessGain`,
     *   `setNormalizationSource`, `setRgSink`, `setReplayGain`, and a toggle between the commit and the placement.
     *   Hand-figures: LOUDNESS heard 3.5 (want 2 + credit 1.5); live after: 5, 10 (8 + 2), 8.5 (6 + 2.5), 0 (NONE), 8 (sink-neutral);
     *   REPLAYGAIN heard -2, live after -9. Setpoint -40, range (-60, 0): room 40, no bound.
     * TA2 (user-observable): In the last seconds of a track, a volume press, a Settings toggle or a late loudness reading for the
     *   next track never sets the DAC to the next track's level while the current one still plays; when the next track starts,
     *   the DAC lands on its level, every correction included, with no press.
     * TA3 (semantics): I-HL2-2 and L1'' (G2 lock); L3'' (the boundary publication is followed by a dispatch); F-HL-2 (a) (a
     *   source flip inside a window reaches the DAC at the boundary, DIGITAL parity).
     */
    @Test
    fun `inside a window every writer leaves the dispatch at the heard track's level until its boundary`() {
        for (w in writers()) {
            val r = rig(source = w.source)
            var heardInGap = Float.NaN
            if (w.source == NormalizationSource.LOUDNESS) {
                coldSeed(r, -20.0, A, creditDb = 1.5)
            } else {
                r.gc.setReplayGain(lin(-2.0))
            }
            assertEquals("${w.name}: premise, outside the window heard is live", live(r), dispatchRead(r.engine), 0f)
            assertEquals("${w.name}: premise, A's level", w.heardDb, dispatchRead(r.engine), 1e-4f)

            val seedB: () -> Unit = {
                if (w.source == NormalizationSource.LOUDNESS) swapSeed(r, -26.0, B) else r.gc.setReplayGain(lin(-7.0))
            }
            commit(r, "b", seed = seedB, beforeBracket = {
                if (w.beforeBracket) {
                    w.write(r)
                    heardInGap = dispatchRead(r.engine)
                }
            })
            if (w.beforeBracket) assertEquals("${w.name}: in the gap the dispatch reads A", w.heardDb, heardInGap, 1e-4f)
            else w.write(r)

            assertEquals("${w.name}: the dispatch reads A's level", w.heardDb, dispatchRead(r.engine), 1e-4f)
            assertEquals("${w.name}: live is B's level after the write", w.liveDb, live(r), 1e-4f)
            assertTrue("${w.name}: and differs from what the DAC is sent", kotlin.math.abs(w.heardDb - live(r)) > 1e-3f)
            assertTrue("${w.name}: no dispatch yet", r.sent.isEmpty())
            if (!w.boundaryAsserted) continue

            boundary(r)

            assertEquals("${w.name}: one dispatch at B's boundary", 1, r.sent.size)
            assertEquals("${w.name}: it carries B's level, every correction included", w.liveDb, r.sent.single(), 1e-4f)
            assertEquals("${w.name}: and after it heard is live again", live(r), dispatchRead(r.engine), 0f)
        }
    }

    /**
     * TA1 (what tested): The stacked case with the Errant's hand-figure. Range (-60, 0, 0.5), setpoint -3. A heard at want +1.
     *   B (want +6, credit 0) committed through the bracket; the retired G1 capture at that instant, read here from the
     *   leading level, is min(6, 0 - (-3)) = +3 (premise). C (want -2) committed behind it (ledger 2). The listener lowers the
     *   setpoint to -10 and the press's dispatch reads A at -10: min(1, 10) = +1, neither B's nor C's. B's boundary (ledger 1,
     *   so the controller shows B's capture): the dispatch reads B at -10: min(6, 0 - (-10)) = +6, so the DAC lands at
     *   -10 + 6 = -4 dB, where G1's capture would have put it at -10 + 3 = -7 dB (3 dB quiet, the original symptom's shape).
     *   C's boundary (ledger 0, live): -2. Sent: [+6, -2].
     * TA2 (user-observable): Of two short tracks played back to back, the first plays at its own level at the volume the listener
     *   has now, even when the volume was lowered after it was queued; the second then plays at its own.
     * TA3 (semantics): I-HL2-2 and L1'' (G2 lock), the stacked override retired (F-HL-3; preflight finding 1, the Errant's
     *   hand-figure); the P1-7 aliasing cure (B never takes C's level) kept by the controller's displayed state.
     */
    @Test
    fun `a stacked boundary sends its own track's level at the setpoint the listener has now`() {
        val r = rig(range = R0, setpoint = -3f)
        coldSeed(r, -19.0, A)                                   // A: want +1
        assertEquals(1f, dispatchRead(r.engine), 1e-5f)

        commit(r, "b", seed = { swapSeed(r, -24.0, B) })        // B: want +6
        assertEquals("premise: G1's capture of B at setpoint -3 was +3", 3f, live(r), 1e-5f)
        commit(r, "c", seed = { swapSeed(r, -16.0, C) })        // C: want -2
        assertEquals(2, r.bridge.pendingTransitionCount.get())

        r.gc.setHvcVolumeDb(-10f)                               // the listener lowers the volume
        assertEquals("the press's dispatch reads A at -10", 1f, dispatchRead(r.engine), 1e-5f)

        boundary(r)
        assertEquals("B at -10: min(6, 10) = +6, the DAC at -4 dB (not G1's -7)", listOf(6f), r.sent)

        boundary(r)
        assertEquals("then C, live: -2", listOf(6f, -2f), r.sent)
    }

    /**
     * TA1 (what tested): Range (-60, 0, 0.5), setpoint -3. A heard at want +6 (bounded: min(6, 3) = +3). B (want +1) committed
     *   through the bracket. A volume press inside the window to -10: the dispatch's read at the PRESS's own setpoint (-10, passed
     *   as the dispatch's `db` before the controller learns it, then again after `setHvcVolumeDb(-10)`) is A's level at -10,
     *   min(6, 10) = +6, never B's (+1, the live level at -10).
     * TA2 (user-observable): A volume press in the last seconds of a track moves the volume of the track still playing, at its own
     *   level, and never jumps it to the next track's level.
     * TA3 (semantics): I-HL2-2 and L1'' (the setpoint and range are the dispatch's own, the level the heard track's); preflight
     *   finding 3 (the rocker-in-window hole is the same defect as the race).
     */
    @Test
    fun `a volume press inside a window keeps the playing track's level at the new setpoint`() {
        val r = rig(range = R0, setpoint = -3f)
        coldSeed(r, -24.0, A)                                   // A: want +6
        assertEquals("A at -3 is bounded to +3", 3f, dispatchRead(r.engine), 1e-5f)
        commit(r, "b", seed = { swapSeed(r, -19.0, B) })        // B: want +1

        assertEquals("the press's own setpoint, before the controller has it", 6f, dispatchRead(r.engine, db = -10f), 1e-5f)
        r.gc.setHvcVolumeDb(-10f)
        assertEquals("A at -10: min(6, 10) = +6", 6f, dispatchRead(r.engine), 1e-5f)
        assertEquals("premise: B's live level at -10 is +1", 1f, live(r), 1e-5f)
    }

    // ---- attach before the first boundary (Conductus P2-C) ----

    /**
     * TA1 (what tested): A fresh controller with no writer at all: the dispatch's read and the live level are both 0 (the
     *   default ReplayGain unity). Then a fresh rig seeded for track 1 at cold start (want +8, BassPrint credit +2, setpoint -40,
     *   no boundary ever reached, ledger 0): the attach's dispatch read equals the live level, +10.
     * TA2 (user-observable): Plugging in the DAC before the first track change sets it at the playing track's credited level, not
     *   at a default or stale one.
     * TA3 (semantics): I-HL2-1 at attach (Conductus P2-C, G2 preflight); L3'' needs no boundary for the first track (the cold
     *   start's own seed dispatches).
     */
    @Test
    fun `an attach before the first boundary reads the seeded track's level`() {
        val bare = GainController(dvcEnabled = { true }, onGainChanged = { _, _ -> })
        assertEquals(bare.liveAppliedNormalization(RgSink.HARDWARE, R0).appliedDb, bare.heardHardwareNormalizationDb(bare.hvcVolumeDb.value, R0), 0f)
        assertEquals(0f, bare.heardHardwareNormalizationDb(bare.hvcVolumeDb.value, R0), 0f)

        val r = rig()
        coldSeed(r, -26.0, A, creditDb = 2.0)
        assertEquals(0, r.bridge.pendingTransitionCount.get())
        assertEquals("attach: heard is live", live(r), dispatchRead(r.engine), 0f)
        assertEquals(10f, dispatchRead(r.engine), 1e-5f)
        assertTrue("no boundary was reached", r.sent.isEmpty())
    }

    // ---- the session reset closes the window (Veritas cure round, Logis P2-2) ----

    /**
     * TA1 (what tested): A heard (want +2); B committed through the bracket (want +8, ledger 1), so inside the window the
     *   dispatch reads A (+2) while live is B (+8). The REAL `resetSessionScopedFields` (the session teardown's reset) zeroes
     *   the ledger and invokes the cleared hook: afterwards the dispatch's read equals live, +8, and no dispatch was made.
     * TA2 (user-observable): After a playback session ends inside a commit window, the next volume press or attach sets the DAC
     *   to the level of the track the queue now holds, not to a level frozen on a track that is no longer playing.
     * TA3 (semantics): I-HL2-1 after a reset site (the displayed state is not left stale when the count is zeroed); L3'' (NO
     *   dispatch at a clear site).
     */
    @Test
    fun `a session reset inside a window collapses the heard level to live with no dispatch`() {
        val r = rig()
        QueueEventBridge::class.java.getDeclaredField("activePrewarmedPayload").let {
            it.isAccessible = true
            it.set(r.bridge, java.util.concurrent.atomic.AtomicReference<Any?>(null))
        }
        coldSeed(r, -20.0, A)                                   // A: want +2
        commit(r, "b", seed = { swapSeed(r, -26.0, B) })        // B: want +8
        assertEquals("premise: inside the window the dispatch reads A", 2f, dispatchRead(r.engine), 1e-5f)
        assertEquals("premise: live is B", 8f, live(r), 1e-5f)

        r.bridge.resetSessionScopedFields()

        assertEquals(0, r.bridge.pendingTransitionCount.get())
        assertEquals("heard is live after the reset", live(r), dispatchRead(r.engine), 0f)
        assertEquals(8f, dispatchRead(r.engine), 1e-5f)
        assertTrue("no dispatch at a clear site", r.sent.isEmpty())
    }

    // ---- I-HL2-3 / T14, and the generation-stale discard ----

    /**
     * TA1 (what tested): A heard (want +2); B committed through the bracket (want +8, ledger 1). The tap: the REAL
     *   `cancelSpeculation`, after which the ledger is 0 (I-HL2-3). Then the T14 post-ack order (text-pinned in
     *   `HeardLevelBoundaryTest`): the cleared hook, the suppressed seed of the new track D (want +4, BassPrint credit +2.5; it
     *   dispatches nothing), then the hook. The one dispatch carries D's credited level, 4 + 2.5 = +6.5, which is the live level.
     * TA2 (user-observable): After a skip the DAC is set to the new track's level with its BassPrint credit, with no volume press
     *   (the defect G1 cured), and G2's window does not hold it at the skipped-from level.
     * TA3 (semantics): I-HL2-3 (the T14 seed runs with the ledger at 0, so the window is closed and the seed refreshes the heard
     *   state); L2 and L3'' (the T14 publication is followed by a dispatch); campaign §7.1, the value half.
     */
    @Test
    fun `after a skip the dispatch carries the new track's credited level with the ledger at zero`() {
        val r = rig()
        coldSeed(r, -20.0, A)                                   // A: want +2
        commit(r, "b", seed = { swapSeed(r, -26.0, B) })        // B: want +8
        assertEquals(1, r.bridge.pendingTransitionCount.get())

        r.bridge.cancelSpeculation()                            // the tap
        assertEquals("I-HL2-3: the ledger is 0 before the T14 seed", 0, r.bridge.pendingTransitionCount.get())

        r.bridge.onNormalizationBoundaryCleared?.invoke()
        swapSeed(r, -22.0, D, creditDb = 2.5)                   // D: want +4, credit +2.5
        assertTrue("the suppressed seed dispatched nothing", r.sent.isEmpty())
        r.bridge.onHardwareRgBoundary?.invoke()

        assertEquals(listOf(6.5f), r.sent)
        assertEquals(live(r), r.sent.single(), 0f)
    }

    /**
     * TA1 (what tested): A heard (want +2); B committed through the bracket (want +8) under a generation that is stale at its
     *   boundary. The REAL `handleBoundaryEvent` takes the §SC24 discard arm (the controller collapses to live, ledger 0) and
     *   the hook's one dispatch carries B's level, +8, the live level.
     * TA2 (user-observable): When a queue edit makes a track change's display phase stale, the track that actually starts to sound
     *   still gets its own hardware level, not the previous track's.
     * TA3 (semantics): L2 and L3'' (the generation-stale publication is followed by a dispatch). Gen-stale WITH another boundary
     *   pending is a declared limit and is not exercised here.
     */
    @Test
    fun `a generation-stale discard dispatches the level of the track now sounding`() {
        val r = rig()
        coldSeed(r, -20.0, A)
        commit(r, "b", seed = { swapSeed(r, -26.0, B) }, generation = r.coordinator.currentGeneration.get() - 1)
        assertEquals("inside the window the dispatch reads A", 2f, dispatchRead(r.engine), 1e-5f)

        boundary(r)

        assertEquals(listOf(8f), r.sent)
        assertEquals(0, r.bridge.pendingTransitionCount.get())
    }

    // ---- the links the chain stands in for ----

    /**
     * TA1 (what tested): Source text, comment lines and line comments removed, whitespace removed. PlaybackService: the resync
     *   body passes `engine.hvcVolumeDbValue` as `targetDb` to `dispatchHvcSetCurLocked(targetDb)`; inside
     *   `dispatchHvcSetCurLocked` the range is read (`val range = engine.hvcVolumeRange`) before the offset, and the offset is
     *   `engine.heardNormalizationGainDbForHvc(db, range)`; the service's code names `rgOverrideDb` nowhere; the boundary lambda takes no argument and dispatches
     *   `dispatchHvcResyncCoalesced("hardware-rg-boundary")`. PlaybackEngine: the init delegate is
     *   `queueEventBridge.onHardwareRgBoundary = { onHardwareRgBoundary?.invoke() }`.
     * TA2 (user-observable): Proves the wording of the links the chain tests stand in for, not their behaviour on a DAC: that
     *   the value the chain resolves is the value SET_CUR is built from.
     * TA3 (semantics): The declared limit of this file (`dispatchHvcSetCurLocked` is not drivable on the JVM); L1'' (the offset
     *   is the heard read); F-HL-3 (`rgOverrideDb` retired).
     */
    @Test
    fun `chain links - the dispatch reads the heard level and the delegates carry no level`() {
        val service = code("service/PlaybackService.kt")
        assertTrue(service.contains("valtargetDb=engine.hvcVolumeDbValue"))
        assertTrue(service.contains("dispatchHvcSetCurLocked(targetDb)"))
        val start = service.indexOf("privatesuspendfundispatchHvcSetCurLocked(db:Float)")
        assertTrue("the dispatch takes the setpoint alone", start >= 0)
        val end = listOf("privatefun", "privatesuspendfun", "internalfun", "overridefun", "funon")
            .map { service.indexOf(it, start + 1) }.filter { it > start }.minOrNull() ?: service.length
        val body = service.substring(start, end)
        val range = body.indexOf("valrange=engine.hvcVolumeRange")
        val read = body.indexOf("engine.heardNormalizationGainDbForHvc(db,range)")
        assertTrue("the dispatch reads the heard level at its own setpoint and range", read > 0)
        assertTrue("the range is read before the offset", range in 1 until read)
        assertTrue("rgOverrideDb is retired", !service.contains("rgOverrideDb"))
        assertTrue(service.contains("engine.onHardwareRgBoundary={serviceScope.launch{"))
        assertTrue(service.contains("dispatchHvcResyncCoalesced(\"hardware-rg-boundary\")"))
        assertTrue(code("engine/PlaybackEngine.kt").contains("queueEventBridge.onHardwareRgBoundary={onHardwareRgBoundary?.invoke()}"))
    }

    /** The file's code: KDoc / block-comment lines and line comments removed, then every whitespace. */
    private fun code(path: String): String =
        listOf(java.io.File("src/main/java/com/voxmachinaaudio/player/$path"), java.io.File("app/src/main/java/com/voxmachinaaudio/player/$path"))
            .first { it.isFile }.readText().lines()
            .filterNot { it.trimStart().let { t -> t.startsWith("*") || t.startsWith("/*") } }
            .joinToString("") { it.substringBefore("//") }
            .replace(Regex("\\s+"), "")

    private companion object {
        const val A = 1L
        const val B = 2L
        const val C = 3L
        const val D = 4L
        /** A DAC whose maximum is unity: the bound engages within 0 dB of the setpoint. */
        val R0 = HvcVolumeRange(-60f, 0f, 0.5f)
        /** A DAC with 6 dB above unity: a positive setpoint is a listener's own. */
        val R6 = HvcVolumeRange(-60f, 6f, 0.5f)
    }
}
