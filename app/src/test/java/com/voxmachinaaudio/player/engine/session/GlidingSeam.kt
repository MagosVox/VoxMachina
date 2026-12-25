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

import com.voxmachinaaudio.player.common.PassageLaw
import com.voxmachinaaudio.player.common.PassageMix
import com.voxmachinaaudio.player.engine.gain.GainController
import com.voxmachinaaudio.player.engine.gain.NormalizationWrite
import kotlin.math.abs
import kotlin.math.pow
import com.voxmachinaaudio.player.engine.gain.normalizationLevelLinear
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.gain.NormalizationPair
import com.voxmachinaaudio.player.engine.gain.DisplayedNormalization
import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange
import com.voxmachinaaudio.player.audio.hvc.HvcRangeClamp
import kotlin.math.max
import kotlin.math.min

/**
 * Test-side seam for the Rite of the Gliding Level, G2 (the natural fade). Two halves, kept apart on purpose:
 *
 *  1. The ORACLES: production-independent, hand-figured from the lock's section 3 "The single rule" and never read
 *     back from the code under test. g(k) = gA + (gB - gA) * (k + 1) / R for k = 0 .. R-1; track X is heard at
 *     min(gX, g(k)); the wire factor is held at U = max(gA, gB); the float scale on X is cX(k) = min(gX, g(k)) / U.
 *  2. The BINDINGS: the only lines that name a G2 production signature, bound at the Fabricator's green: the real
 *     PassageMix under the heard law (through PassageLaw and the move's return), the controller with the edge predicate,
 *     and the compare's call-site token. A change of those signatures is re-bound here and nowhere else.
 *
 * Attestation standard: `Doctrine/test_attestation_charter.md` (TA1 / TA2 / TA3 on every test that uses this seam).
 */
internal object GlidingSeam {

    // ---------------------------------------------------------------- oracles

    /** The heard law's glide: g(k) = gA + (gB - gA) * (k + 1) / R. */
    fun g(gA: Double, gB: Double, r: Int, k: Int): Double = gA + (gB - gA) * (k + 1).toDouble() / r.toDouble()

    fun u(gA: Double, gB: Double): Double = max(gA, gB)

    /** The float scale on A inside the glide: min(gA, g(k)) / U. */
    fun cA(gA: Double, gB: Double, r: Int, k: Int): Double = min(gA, g(gA, gB, r, k)) / u(gA, gB)

    /** The float scale on B inside the glide: min(gB, g(k)) / U. */
    fun cB(gA: Double, gB: Double, r: Int, k: Int): Double = min(gB, g(gA, gB, r, k)) / u(gA, gB)

    /** Today's law: g(k) = gB throughout, so cA = min(1, gA / gB) and cB = 1 (PassageMix.kt:27 as it stood at 6b45dc319). */
    fun todayCA(gA: Double, gB: Double): Double = min(1.0, gA / gB)

    /**
     * The oracle sample under the heard law: out = cA(k) * wA * a + cB(k) * wB * b, bounded by max(|cA * a|, |cB * b|)
     * (the bound on the scaled inputs), wA / wB the ratified constant-amplitude weights of [PassageSeam].
     */
    fun heardOut(a: Float, b: Float, k: Int, span: Int, ca: Double, cb: Double): Double {
        val sum = ca * PassageSeam.wA(k, span) * a + cb * PassageSeam.wB(k, span) * b
        val bound = max(abs(ca * a), abs(cb * b))
        return if (sum > bound) bound else if (sum < -bound) -bound else sum
    }

    // ---------------------------------------------------------------- bindings (bound at "Fabricator green")

    /**
     * The real [PassageMix] under the heard law. [moveReturn] is the native threshold move's return as the bridge sees it: null = no
     * move was made (a natural fade into a louder track, whose law is held from the arm); [span] = the move placed B's entry at W + R
     * (the bridge then calls `holdWireThroughFade`); -1 = nothing matched (the quieter law stays not held: today's law).
     */
    fun mixHeard(
        a: FloatArray, b: FloatArray, channels: Int, frames: Int, startIndex: Int, span: Int,
        gA: Float, gB: Float, moveReturn: Int?,
    ): FloatArray {
        var law = PassageLaw.of(gA, gB)
        if (gA > gB && moveReturn != null && moveReturn == span) law = law.withWireHeld()
        val out = FloatArray(frames * channels)
        PassageMix.mix(a, 0, b, 0, out, 0, frames, channels, startIndex, span, law)
        return out
    }

    /** A [GainController] with the ledger, the skip route and the edge predicate injected (derived per call, never latched). */
    fun controller(
        pendingBoundaries: () -> Int,
        skipFadeActive: () -> Boolean,
        edgePending: () -> Boolean,
        onNorm: (linear: Float, write: NormalizationWrite) -> Unit,
        dvcEnabled: () -> Boolean = { true },
    ): GainController = GainController(
        dvcEnabled = dvcEnabled,
        onGainChanged = { _, _ -> },
        onNormalizationChanged = { l, w -> onNorm(l.factor, w) },
        pendingBoundaries = pendingBoundaries,
        skipFadeActive = skipFadeActive,
        edgePending = edgePending,
    )

    /** The call-site token of the compare, at each of its sites in PacedStreamingSession.kt. */
    const val COMPARE_CALL: String = "settlePassageEdges()"

    // ---- G3 bindings: the signatures the skip's tests name, bound at "Fabricator green". `levelAtSkipMix` (the bridge's callback body) is private to
    // `QueueEventBridge` and reaches the native sink through `PacedStreamingSession.placeSkipEntry`, so the JVM cannot run it (lock section 7, "No seam");
    // its law and its `finally` are pinned by text in [GlidingLevelSkipLawTest], declared weak. ----

    /** `PassageHost.loadSkip(withdrawnBytes, sfFrames, onMix)`: the level callback takes the span and returns the heard law. */
    fun loadSkipWith(host: PassageHost, withdrawnBytes: Int, sfFrames: Long, level: ((Int) -> PassageLaw)?): Int =
        host.loadSkip(withdrawnBytes, sfFrames, level)

    /** The rite's hand-over install: one entry whose edge is `Long.MAX_VALUE` (what `appendPassageEdge(Long.MAX_VALUE)` queues). */
    fun installUnplaced(q: PassageEdgeQueue, emitted: Long, depthBytes: Int, bytesPerFrame: Int) =
        q.append(PassageEdge(Long.MAX_VALUE), emitted, depthBytes, bytesPerFrame)

    /** What `placeSkipEntry` does to the queue: the newest entry's edge is replaced (W + the move's return). */
    fun setNewestEdge(q: PassageEdgeQueue, edge: Long, emitted: Long, depthBytes: Int, bytesPerFrame: Int) =
        q.replaceNewest(PassageEdge(edge), emitted, depthBytes, bytesPerFrame)

    /** What the rite does on a held span 0: `passageEdges.clear()` (the hand-over's entry is the only one, since the disposal cleared the rest). */
    fun removeInstalled(q: PassageEdgeQueue) = q.clear()

    // ---------------------------------------------------------------- G3 oracles (hand-figured from lock section 3, G3 step 2)

    /**
     * The two float scales (cA, cB) at frame k of the skip's mix, from the native move's RETURN [delta] (never the request):
     *  - delta == R (the entry moved to W + R, into a quieter track, gA > gB): the heard law, cA(k) and cB(k);
     *  - delta == 0 with gA < gB (the entry at W, into a louder track): the same heard law (cA = gA / gB, cB rising to 1);
     *  - every other return (delta == 0 with gA >= gB, delta == -1): cA = cB = 1, B at its pair from wherever it landed.
     * Production-independent: this is the lock's sentence, not a read of the code under test.
     */
    fun skipScales(gA: Double, gB: Double, r: Int, k: Int, delta: Long): Pair<Double, Double> = when {
        delta == r.toLong() && gA > gB -> cA(gA, gB, r, k) to cB(gA, gB, r, k)
        delta == 0L && gA < gB -> cA(gA, gB, r, k) to cB(gA, gB, r, k)
        else -> 1.0 to 1.0
    }

    // ---------------------------------------------------------------- G3 pin tokens (one table; re-bound at "Fabricator green")

    /**
     * Every source-text token the G3 pins name, in one place. A token the Fabricator spelled differently is changed HERE and nowhere
     * else. Tokens marked GUESS are not in the lock verbatim (the lock names the thing, not its spelling).
     */
    object Tokens {
        // PacedStreamingSession.kt: the rite (a slice wide enough to reach the ack, which sits after the old "6-bis" cut).
        const val RITE_FROM = "fun performT14Rite(t14Pending: T14Request): T14RiteOutcome"
        const val RITE_TO = "fun appendSkipPrefix("
        const val WITHDRAW = "withdrawReservoir("
        const val FLUSH = "flushReservoir()"
        const val DISPOSE = "disposePassage("
        const val LOAD = "skipHost.loadSkip("
        const val ROUTE_OPEN = "skipFadeActive = true"
        const val GATE = "if (withdrawnBytes > 0 && skipHost != null) {"
        const val ACK = "t14Pending.ack.complete(T14Result.Success)"
        const val MOVE_AT_W = "moveNewestPendingNormalization(0L)"       // the span-0 move by Delta = 0, after the seed
        const val SEED_CALL = "t14Pending.seedAtCut"                       // the field is the lock's; the call form is free
        const val SEED_FIELD = "seedAtCut"
        val REMOVE_ENTRY = listOf("passageEdges.clear()")   // span 0 with the hold up: the whole queue holds only the installed entry
        val HOLD_FACT = listOf("normalizationonwire", "dvc", "digital")    // the hold flag is read from the request's on-wire predicate
        val LAPSE_WORDS = listOf("onHardwareRgBoundary", "lapse")          // the hand-over never lapses (G4 step 5)

        // QueueEventBridge.kt
        const val WITHHOLD_GUARD = "if (skipFadeFrames == 0L)"            // the guard of :3435's offset reset; the seed's withholding mirrors it
        const val CLEARED = "onNormalizationBoundaryCleared?.invoke()"
        const val ADVANCED = "onDrainSwapSourceAdvanced?.invoke(buildResult.sourceMetadata, command.toTrack.id, temperedAtCut)"
        const val RESYNC = "onHardwareRgBoundary?.invoke()"
        const val TEMPERED_PUBLISH = "onTemperedBoundaryReached?.invoke(temperedAtCut)"
        const val POST_ACK_START = "val currentGenNow = queueCoordinator.currentGeneration.get()"
        const val OFFSET_RESET = "if (skipFadeFrames == 0L) setTrackOffsetFrames(0L)"
        const val MOVE_CALL = "moveNewestPendingNormalization("

        // G3 wiring pins (the cure of the audit's unpinned links). All are flattened-code spellings (see [flat]).
        const val ENGINE_LEVEL_OF_PAIR = "getPassageLevelOfPair = { factor, ceiling -> gainController.passageLevelLinearOfPair(factor, ceiling) },"
        const val ENGINE_NORM_LOCK = "underPassageNormLock = { body -> gainController.underNormLock(body) },"
        const val BRIDGE_DEFAULT_LEVEL_OF_PAIR = "private val getPassageLevelOfPair: (factor: Float, ceiling: Float) -> Float = { _, _ -> 1.0f },"
        const val BRIDGE_DEFAULT_NORM_LOCK = "private val underPassageNormLock: (body: () -> Unit) -> Unit = { it() },"
        const val ARM_CARRY = "seedAtCut = seedAtCut, levelAtMix = levelAtMix, normalizationOnWire = getPassageNormalizationOnWire, heardHardwareSnapshot = getPassageHeardHardwareSnapshot, )" // G4: the DAC half rides with it
        const val CALL_SITE = "seedAtCut, { cutPair, spanFrames, outgoing -> levelAtSkipMix(currentSession, cutPair, spanFrames, outgoing) }, )"
        // Cure round 2 (one reading, carried): the rite hands the skip's callback its own outgoing snapshot (null = no DAC hold); the bridge selects the DAC half by `outgoing != null`.
        const val RITE_LEVEL_CALL = "level(skipCutPair, spanFrames, outgoingSnapshot.takeIf { holdUnderHardware })"
        const val HW_LEVELS = "outgoing != null -> PassageLaw.of(getPassageHeardLevel(outgoing), getPassageLevelLinear())"
        const val PLACE_CALL = "session.placeSkipEntry(requested, nativeMove = outgoing == null)"
        const val SKIP_CALLBACK = "skipLevelCallback"                      // the rite's local that holds the callback (null exactly when the hold is down)
        const val HOLD_VAR = "holdUnderDigitalDvc"                          // the rite's local that holds the hand-over predicate
        const val SEED_LINE = "if (skipSf > 0L) t14Pending.seedAtCut?.invoke()"
        const val SPAN0_OPEN = "if (span == 0"
        const val HELD_SPAN_ZERO_MOVE = "if (heldSpanZero) moveNewestPendingNormalization(0L)"
        const val PLACE_DEF = "internal fun placeSkipEntry("
        const val PLACE_MOVE = "val placed = if (nativeMove) moveNewestPendingNormalization(requestedFrames) else requestedFrames"
        const val PLACE_EDGE = "PassageEdge(framesEmitted + maxOf(placed, 0L), moved = placed > 0L)"
        const val PLACE_REPLACE = "passageEdges.replaceNewest("

        // ---- G4 tokens (folded from the former GlidingSeamG4; GUESS-marked spellings were bound at the Fabricator's green) ----
        /** PlaybackService: the dispatch's total (`:6558-6561`), flattened, verbatim from `0a966fd15`'s tree. */
        val DISPATCH_TOTAL = listOf(
            "val boundNormalization = hardwareNormalization && rgOffsetDb != 0f",
            "val normalizationCeilingDb = if (boundNormalization) HvcRangeClamp.normalizationCeilingDb(db, range) else null",
            "val boundedOffsetDb = if (boundNormalization) HvcRangeClamp.boundedNormalizationDb(rgOffsetDb, db, range) else rgOffsetDb",
            "val effectiveDb = HvcRangeClamp.clampAndSnap(db + boundedOffsetDb, range, normalizationCeilingDb)",
        )
        const val DISPATCH_READ = "engine.heardNormalizationGainDbForHvc(db, range)"

        // PacedStreamingSession.kt
        const val SETTLE_DEF = "fun settlePassageEdges()"
        const val SETTLE_CALL = "passageEdges.settle("
        /** GUESS: the session's hook to the engine's one HARDWARE resync (the pop's dispatch and the lapse's). */
        const val DISPATCH_HOOK = "fireHardwareStep()"
        const val ENGINE_HOOK = "onPassageEdgeHardwareStep"
        const val HARDWARE_GATE = "RgSink.HARDWARE"
        const val DISPOSE_DEF = "private fun disposePassage("
        const val HANDOVER_PARAM = "handOverHold"
        const val CLEAR = "passageEdges.clear()"
        const val INSTALL = "appendPassageEdge(Long.MAX_VALUE"
        /** GUESS: the rite's local that holds the outgoing snapshot, captured before the disposal. */
        const val RITE_SNAPSHOT = "outgoingSnapshot = t14Pending.heardHardwareSnapshot()"
        const val APPEND_DEF = "internal fun appendPassageEdge("

        // QueueEventBridge.kt / PlaybackEngine.kt
        /** GUESS: the bridge's one read of the outgoing state at `placeBoundary`'s first read. */
        const val BRIDGE_SNAPSHOT = "outgoingSnapshot = getLeadingHardwareSnapshot()"
        const val ENGINE_HELD = "heldHardwareState"
    }

    // ================================================================ G4 (the DAC's own volume): fixtures, oracles, bindings


    // ---------------------------------------------------------------- fixtures

    /** A DAC range: usable minimum -60 dB, maximum 0 dB, grid 0.5 dB (anchored at the usable minimum). */
    val R0 = HvcVolumeRange(-60f, 0f, 0.5f)

    /** A DAC range reaching +6 dB (grid 0.5 dB). */
    val R6 = HvcVolumeRange(-60f, 6f, 0.5f)

    fun lin(db: Double): Float = 10.0.pow(db / 20.0).toFloat()

    /** 96 kHz S32 stereo: 8 bytes per frame, a chosen source depth of 30 s = 2,880,000 frames = 23,040,000 bytes, within the 60 s ring `ReservoirCapacityFor` sizes (46,080,000 bytes at this geometry). */
    const val FB = 8
    const val LEAD_FRAMES = 2_880_000
    const val LEAD_BYTES = LEAD_FRAMES * FB

    // ---------------------------------------------------------------- oracles

    /**
     * The dispatch's own total, as `PlaybackService.dispatchHvcSetCurLocked` forms it (`:6575-6578`), written out from `HvcRangeClamp`'s
     * documented law with hand-checked arms, used ONLY to cross-check the hand figures the tests state (see `GlidingLevelHardwareLevelTest`).
     * The zero test is on the offset BEFORE bounding: zero takes the nearest snap and no ceiling; non-zero takes the ceiling and the floor snap.
     */
    fun dispatchTotalDb(setpointDb: Float, offsetDb: Float, range: HvcVolumeRange?): Float {
        val bound = offsetDb != 0f
        val ceiling = if (bound) HvcRangeClamp.normalizationCeilingDb(setpointDb, range) else null
        val bounded = if (bound) HvcRangeClamp.boundedNormalizationDb(offsetDb, setpointDb, range) else offsetDb
        return HvcRangeClamp.clampAndSnap(setpointDb + bounded, range, ceiling)
    }

    // ---------------------------------------------------------------- bindings (bound at "Fabricator green")

    /**
     * The quantized HARDWARE arm of the one level function (L4'): the linear level of a track whose HARDWARE offset is [offsetDb], at the
     * dispatch's own [setpointDb] and [range], formed as the dispatch forms its total. GUESS: `normalizationLevelLinear` gains the setpoint and
     * the range as trailing parameters. The tests compare only RATIOS of two levels, so the absolute convention (total or landed offset) is free.
     */
    fun hardwareLevel(offsetDb: Float, setpointDb: Float, range: HvcVolumeRange?): Float =
        normalizationLevelLinear(RgSink.HARDWARE, NormalizationPair(1.0f, 1.0f), 1.0f, offsetDb, setpointDb, range)

    /**
     * A real [GainController] on HARDWARE with a ReplayGain source, wired to [queue]'s published pair as production wires the engine: the
     * resolver answers the front entry's snapshot while the front is pending (and `displayed` when it has none). GUESS: the constructor
     * parameter `heldHardwareState`, a supplier of the snapshot to resolve or null.
     */
    fun controller(queue: PassageEdgeQueue, setpointDb: Float = -40f, hvcUsable: () -> Boolean = { true }): GainController {
        val gc = GainController(
            dvcEnabled = { true },
            onGainChanged = { _, _ -> },
            heldHardwareState = { queue.heldSnapshot() },
            hvcUsable = hvcUsable,
        )
        gc.setRgSink(RgSink.HARDWARE)
        gc.setNormalizationSource(NormalizationSource.REPLAYGAIN)
        gc.setHvcVolumeDb(setpointDb)
        return gc
    }

    /** The live ReplayGain level of the track now sounding, set through the real writer: [offsetDb] dB (unity is 0). */
    fun live(gc: GainController, offsetDb: Double) = gc.setReplayGain(lin(offsetDb))

    /** What the DAC would be told at this instant: the resolver's answer at the dispatch's own [setpointDb] and [range]. */
    fun dac(gc: GainController, setpointDb: Float = -40f, range: HvcVolumeRange? = R0): Float = gc.heardHardwareNormalizationDb(setpointDb, range)

    /**
     * The outgoing snapshot, "captured as what the resolver answers now" (lock G4 step 3): the front entry's snapshot if a hold is up,
     * otherwise `displayed`. GUESS: the controller's `heardSnapshot()`.
     */
    fun captureOutgoing(gc: GainController): DisplayedNormalization = gc.heardSnapshot()

    /**
     * The outgoing LEADING state a natural fade's placement captures at `placeBoundary`'s first read (lock G4 step 3, "the outgoing track's live leading
     * state"; Logis v7 P1-4 option c). GUESS: the controller's `leadingSnapshot()`.
     */
    fun leadingState(gc: GainController): DisplayedNormalization = gc.leadingSnapshot()



    /** One queued crossfade: its [edgeFrames] and the outgoing [snapshot] (null for an entry created under DIGITAL). GUESS: `PassageEdge`'s second parameter. */
    fun entry(edgeFrames: Long, snapshot: DisplayedNormalization?): PassageEdge = PassageEdge(edgeFrames, snapshot)

    /** Append an entry at the queue's instant (nothing yet emitted, no depth). */
    fun enqueue(q: PassageEdgeQueue, edgeFrames: Long, snapshot: DisplayedNormalization?) =
        q.append(entry(edgeFrames, snapshot), 0L, 0, FB)


    /** The rite's hand-over install: one entry, edge `Long.MAX_VALUE`, carrying [snapshot] (lock G3 step 1 item 3, G4 step 3). */
    fun handOver(q: PassageEdgeQueue, snapshot: DisplayedNormalization, emitted: Long, depthBytes: Int) =
        q.append(entry(Long.MAX_VALUE, snapshot), emitted, depthBytes, FB)

    /** The snapshot an entry carries. */
    fun snapshotOf(e: PassageEdge): DisplayedNormalization? = e.snapshot

    // ---------------------------------------------------------------- G4 pin tokens (one table; re-bound at "Fabricator green")

    // ---------------------------------------------------------------- source-text helpers (shared by the G3 pins)

    private fun root(rel: String): java.io.File =
        generateSequence(java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(java.io.File(it, "app/src/main/java/com/voxmachinaaudio/player/$rel"), java.io.File(it, "src/main/java/com/voxmachinaaudio/player/$rel")) }
            .first { it.isFile }

    /** A production source file, LF-normalised. */
    fun source(rel: String): String = root(rel).readText().replace("\r\n", "\n")

    /** Code only: KDoc / block-comment lines dropped and every line comment cut. */
    fun code(s: String): String = s.lines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }
        .joinToString("\n") { it.substringBefore("//") }

    /** Code with every whitespace run collapsed to one space (the form every wiring token is spelled in). */
    fun flat(s: String): String = code(s).replace(Regex("\\s+"), " ")

    /** The text from [from] to [to] (exclusive); fails with the missing anchor named, so a re-spelled token reads as one. */
    fun between(s: String, from: String, to: String): String {
        val a = s.indexOf(from)
        org.junit.Assert.assertTrue("anchor not found: $from", a >= 0)
        val b = s.indexOf(to, a + from.length)
        org.junit.Assert.assertTrue("anchor not found after '$from': $to", b >= 0)
        return s.substring(a, b)
    }

    /** The index of [needle] at or after [after], failing with the needle named. */
    fun idx(s: String, needle: String, after: Int = 0): Int {
        val i = s.indexOf(needle, after)
        org.junit.Assert.assertTrue("missing (or out of order): $needle", i >= 0)
        return i
    }

    /** The index of the `}` closing the `{` at [open]. */
    fun closeOf(s: String, open: Int): Int {
        require(s[open] == '{')
        var depth = 0
        for (i in open until s.length) {
            if (s[i] == '{') depth++
            if (s[i] == '}') { depth--; if (depth == 0) return i }
        }
        org.junit.Assert.fail("unbalanced braces from $open")
        return -1
    }

    /** The braced body of the function whose definition begins with [defToken] (ending in its opening parenthesis); return types and default parameters are skipped. */
    fun bodyOf(s: String, defToken: String): String {
        var i = idx(s, defToken) + defToken.length - 1
        var depth = 0
        while (true) { if (s[i] == '(') depth++; if (s[i] == ')') { depth--; if (depth == 0) break }; i++ }
        val brace = s.indexOf('{', i)
        return s.substring(brace, closeOf(s, brace) + 1)
    }

    /** The argument list text of the call whose `(` follows [callToken] (balanced), split on top-level commas and trimmed. */
    fun callArgs(s: String, callToken: String, from: Int = 0): List<String> {
        val open = idx(s, callToken, from) + callToken.length - 1
        require(s[open] == '(') { "callToken must end with '(' : $callToken" }
        var depth = 0; var start = open + 1
        val out = ArrayList<String>()
        for (i in open until s.length) {
            when (s[i]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> { depth--; if (depth == 0) { s.substring(start, i).trim().takeIf { it.isNotEmpty() }?.let(out::add); return out } }
                ',' -> if (depth == 1) { out.add(s.substring(start, i).trim()); start = i + 1 }
            }
        }
        org.junit.Assert.fail("unbalanced parentheses after $callToken")
        return out
    }
}
