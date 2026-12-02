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

import com.voxmachinaaudio.player.engine.session.GlidingSeam.Tokens
import com.voxmachinaaudio.player.engine.session.GlidingSeam.between
import com.voxmachinaaudio.player.engine.session.GlidingSeam.bodyOf
import com.voxmachinaaudio.player.engine.session.GlidingSeam.callArgs
import com.voxmachinaaudio.player.engine.session.GlidingSeam.code
import com.voxmachinaaudio.player.engine.session.GlidingSeam.flat
import com.voxmachinaaudio.player.engine.session.GlidingSeam.idx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Gliding Level, G4: the text pins on the call sites the JVM cannot run (the pacing loop's sink is a `NativeUsbByteSink` cast; `QueueEventBridge`
 * cannot be constructed; the dispatch is a Service's). Pins on the pop's call site, on the lapse, on the rite's order and on the hand-over (lock section 3
 * "G4" proof, last bullet; Logis P1-6; v7 P1-2; Conductus v8 P2-A). DECLARED LIMIT (TA3 for every test here): a pin reads text; it proves presence, order and
 * block level of the cited statements, never their behaviour. The behaviour they gate is proven in [GlidingLevelHardwareHoldTest] (the resolver, the queue and the
 * dispatch's read, real objects) and [GlidingLevelHardwareLevelTest] (the quantized levels); the DAC's landing itself is unwitnessed (R5) and is the Regent's ear on
 * the G8. Every spelling a pin depends on is in [GlidingSeam.Tokens]; a re-spelled token fails with its name and is re-bound there. Attestation standard:
 * `Doctrine/test_attestation_charter.md`. Governing: `Doctrine/architecture.md` arch.DSP.1; Heard Level L3'' (extended) and L4'.
 */
class GlidingLevelHardwarePinTest {

    private val session get() = code(GlidingSeam.source("engine/session/PacedStreamingSession.kt"))
    private val bridge get() = code(GlidingSeam.source("engine/queue/QueueEventBridge.kt"))
    private val engine get() = code(GlidingSeam.source("engine/PlaybackEngine.kt"))
    private val controller get() = code(GlidingSeam.source("engine/gain/GainController.kt"))
    private val applied get() = code(GlidingSeam.source("engine/gain/AppliedNormalization.kt"))

    /** `settlePassageEdges` is a local function (`fun settlePassageEdges()` inside the pacing loop): its braces are the slice. */
    private fun settleBodyOf(s: String): String = bodyOf(s, Tokens.SETTLE_DEF.replace("()", "("))

    private fun disposeBody(s: String): String = bodyOf(s, Tokens.DISPOSE_DEF)

    /**
     * TA1 (what tested): The pop's call site. In `settlePassageEdges` the `passageEdges.settle(` call carries the held field `onPassageEdgePopped` (no lambda is built per chunk), whose one
     *   definition is the NON-empty `{ _ -> fireHardwareStep() }` (G2's `{ _ -> }` is gone) calling the session's one hook to the engine's HARDWARE resync ([Tokens.DISPATCH_HOOK]); the sink
     *   fact gates it in the engine's lambda (`normalizationOnDac()` before the resync), so under DIGITAL the pop fires nothing. The compare's own early return on an empty queue is kept.
     * TA2 (user-observable): On a DAC with its own volume the crossfade's edge makes the DAC change its level, once, and on the digital route nothing is sent to the DAC.
     * TA3 (semantics; STRUCTURE ONLY): Lock section 3 "The compare" ("fires what the sink owes at pop time: one HARDWARE dispatch under HARDWARE, nothing under DIGITAL") and G4 step 4.
     *   The behaviour is in [GlidingLevelHardwareHoldTest]. Fails if the lambda is empty, ungated or ahead of the sink fact.
     */
    @Test
    fun `the pop's call site fires the HARDWARE resync under HARDWARE and nothing under DIGITAL`() {
        val body = settleBodyOf(session)
        assertTrue("an empty queue returns before any read", idx(body, "if (passageEdges.isEmpty()) return") < idx(body, Tokens.SETTLE_CALL))
        val call = flat(body.substring(idx(body, Tokens.SETTLE_CALL)))
        assertTrue("the compare hands the held field, allocating no lambda per chunk", call.contains("onPassageEdgePopped)"))
        val field = flat(session).let { it.substring(idx(it, "val onPassageEdgePopped: (PassageEdge) -> Unit =")).take(90) }
        assertFalse("the G2 empty lambda is gone", field.contains("{ _ -> }"))
        assertTrue("the pop's field fires the step", field.contains("{ _ -> ${Tokens.DISPATCH_HOOK} }"))
        val fire = flat(bodyOf(session, "private fun fireHardwareStep("))
        assertTrue("the step is isolated and goes to the engine's hook", fire.contains("runCatching") && fire.contains(Tokens.ENGINE_HOOK))
        val eng = flat(engine)
        val lam = eng.substring(idx(eng, "${Tokens.ENGINE_HOOK} = {"), idx(eng, "${Tokens.ENGINE_HOOK} = {") + 260)
        assertTrue("the engine lambda is gated on the DAC fact (HARDWARE and a usable DAC), then resyncs: $lam", idx(lam, "gainController.normalizationOnDac()") < idx(lam, "onHardwareRgBoundary?.invoke()"))
    }

    /**
     * TA1 (what tested): The lapse. In `disposePassage`: the queue's emptiness is read BEFORE `passageEdges.clear()`, the hook ([Tokens.DISPATCH_HOOK]) is called AFTER the clear, the lapse
     *   is skipped on the hand-over (the hook sits under a `!handOverHold` guard), and the sink fact (`RgSink.HARDWARE`) gates it. Across the whole session the hook is called at exactly these two sites (the
     *   pop, through the field `onPassageEdgePopped`, and the lapse) and nowhere else: not in `stop`, not in the close or teardown paths, not on a natural COMPLETED end.
     * TA2 (user-observable): A seek or a rate change in the middle of a crossfade puts the DAC on the right level at once; stopping, closing or finishing a session does not poke the DAC (the
     *   next session's cold start sets it).
     * TA3 (semantics; STRUCTURE ONLY): Lock G4 step 5 ("a seek or a rate reopen ... fires the same single dispatch, after the queue is cleared, so it reads live ... The T14 rite's disposal
     *   never lapses ... It does not fire on session teardown or close") and I8. Fails if the lapse precedes the clear, ignores the hand-over, or a third site calls the hook.
     */
    @Test
    fun `the lapse reads after the clear, skips the hand-over, and the step has exactly two call sites`() {
        val seek = bodyOf(session, "private fun disposePassageAtSeek(")
        val owes = idx(seek, "!passageEdges.isEmpty()")
        val dispose = idx(seek, "disposePassage()", owes)
        val fire = idx(seek, Tokens.DISPATCH_HOOK, dispose)
        assertTrue("emptiness is read, then the disposal clears, then the step fires", owes < dispose && dispose < fire)
        val d = disposeBody(session)
        assertTrue("the disposal clears", d.contains(Tokens.CLEAR))
        assertFalse("the disposal (the hand-over's too) never lapses", d.contains(Tokens.DISPATCH_HOOK) || d.contains(Tokens.ENGINE_HOOK))
        val rest = session.replace(seek, "").replace(settleBodyOf(session), "")
        val stray = rest.lines().filter { it.contains(Tokens.DISPATCH_HOOK) }.filterNot { it.contains("fun ") || it.contains("val onPassageEdgePopped") }
        assertTrue("the step is called nowhere else: $stray", stray.isEmpty())
    }

    /**
     * TA1 (what tested): The rite's order on a skip-fade request. In `performT14Rite`: the withdrawal, then the outgoing snapshot ([Tokens.RITE_SNAPSHOT], captured before the disposal), then the
     *   disposal `disposePassage(` (whose `handOverHold` argument is gated on a withdrawal that took bytes, `withdrawnBytes > 0`), then `loadSkip`, then the seed (`seedAtCut`), then the ack. And in
     *   `disposePassage`: the clear first, then the hand-over install (`appendPassageEdge(Long.MAX_VALUE`) carrying the snapshot as an argument, under `if (handOverHold)`. So the snapshot precedes the
     *   disposal and the install precedes the seed.
     * TA2 (user-observable): After a skip the DAC holds the level the outgoing track was at until the crossfade changes it once, and a skip that could not crossfade (the flush fallback) takes the
     *   ordinary one resync after the seed instead of a hold.
     * TA3 (semantics; STRUCTURE ONLY): Lock G3 "The rite's order" 2, 3 and 6, G4 step 3 ("what the resolver answers before the rite's disposal") and step 5, Conductus v8 P2-A. The behaviour is in
     *   [GlidingLevelHardwareHoldTest] (the skip during a draining crossfade). Fails if the snapshot follows the disposal, the install follows the seed, or the install is not gated on the withdrawal.
     */
    @Test
    fun `the rite captures the snapshot before the disposal, which installs the hand-over before the seed`() {
        val rite = between(session, GlidingSeam.Tokens.RITE_FROM, GlidingSeam.Tokens.RITE_TO)
        val withdraw = idx(rite, GlidingSeam.Tokens.WITHDRAW)
        val snap = idx(rite, Tokens.RITE_SNAPSHOT, withdraw)
        val dispose = idx(rite, GlidingSeam.Tokens.DISPOSE, snap)
        val load = idx(rite, GlidingSeam.Tokens.LOAD, dispose)
        val seed = idx(rite, GlidingSeam.Tokens.SEED_CALL, load)
        val ack = idx(rite, GlidingSeam.Tokens.ACK, seed)
        assertTrue(withdraw < snap && snap < dispose && dispose < load && load < seed && seed < ack)
        val args = callArgs(rite, GlidingSeam.Tokens.DISPOSE, snap)
        assertTrue("the hand-over is gated on the withdrawal: $args", args.any { it.contains("withdrawnBytes > 0") })
        assertTrue("the disposal is handed the snapshot taken before it: $args", args.any { it == "outgoingSnapshot = outgoingSnapshot" })
        val d = disposeBody(session)
        val clear = idx(d, Tokens.CLEAR)
        val install = idx(d, Tokens.INSTALL, clear)
        assertTrue("the install sits under the hand-over guard", flat(d.substring(0, install)).contains("if (${Tokens.HANDOVER_PARAM}) "))
        val installArgs = callArgs(d, Tokens.INSTALL.substringBefore("Long.MAX_VALUE"), clear)
        assertEquals("the install carries the edge, the snapshot and the new domain's emitted frame: $installArgs", listOf("Long.MAX_VALUE", "outgoingSnapshot", "emittedFrames = 0L"), installArgs)
    }

    /**
     * TA1 (what tested): The natural fade's snapshot. In the bridge's `placeBoundary` body the outgoing leading state ([Tokens.BRIDGE_SNAPSHOT]) is read before A's level (`val levelA =`, the first
     *   `getPassageLevelLinear` read), and the queue append passes it: the `session.appendPassageEdge(` call has the snapshot among its arguments, and the append still sits inside the `law.gA != law.gB`
     *   guard. The session's `appendPassageEdge` definition takes the snapshot parameter.
     * TA2 (user-observable): The crossfade's change on the DAC is to the level the outgoing track was set to, whatever the queue's earlier edges were.
     * TA3 (semantics; STRUCTURE ONLY): Lock G4 step 3 ("On the natural fade ... the outgoing track's live leading state, read with A's level at placeBoundary's first read") and "Which crossfades
     *   enter it". Fails if the snapshot is read after the seed (it would be B's), or the append drops it.
     */
    @Test
    fun `the natural placement reads the leading state before A's level and queues it with the edge`() {
        val snap = idx(bridge, Tokens.BRIDGE_SNAPSHOT)
        val levelA = idx(bridge, "levelA = getPassageLevelLinear()")
        assertTrue("the snapshot is read with the first level read, in one lock hold", levelA < snap && snap - levelA < 200)
        val guard = idx(bridge, "if (law.gA != law.gB) {")
        val append = idx(bridge, "session.appendPassageEdge(", guard)
        val args = callArgs(bridge, "session.appendPassageEdge(", guard)
        assertTrue("the append carries the snapshot: $args", args.size == 3 && args[1].contains("napshot"))
        assertTrue("the append is inside the guard", append > guard)
        val def = callArgs(session, Tokens.APPEND_DEF)
        assertEquals("the definition takes the edge, the snapshot, the moved mirror and the emitted frame (cut window): $def", 4, def.size)
    }

    /**
     * TA1 (what tested): The resolver and the routing read only the published pair. The engine builds the controller's hold supplier ([Tokens.ENGINE_HELD]) from `passageEdges?.published` and, within
     *   the lambda, reads neither `framesEmitted` nor a sink depth; the controller's `edgePending` is the same pair's `pending` (the G2 wiring, unchanged).
     * TA2 (user-observable): The DAC's level cannot be decided by a figure that is changing under it: at each dispatch the answer is one coherent value.
     * TA3 (semantics; STRUCTURE ONLY): Lock section 3 "Publication" ("The routing predicate and the HARDWARE resolver read only this pair, never live framesEmitted or depth"), I6. The behaviour is the
     *   hold test's (the pair is the only input there). Fails if the supplier reads a live position or another pair.
     */
    @Test
    fun `the hold supplier and the routing predicate read the published pair only`() {
        val at = idx(engine, Tokens.ENGINE_HELD + " = {")
        val lambda = engine.substring(at, minOf(engine.length, at + 900))
        assertTrue("it reads the queue's held snapshot", lambda.contains("passageEdges?.heldSnapshot()"))
        assertFalse("and no live position: $lambda", lambda.contains("framesEmitted") || lambda.contains("sourceDepth"))
        assertTrue("edgePending is the same pair's flag", engine.contains("passageEdges?.published?.pending == true"))
        val q = code(GlidingSeam.source("engine/session/PassageEdgeQueue.kt"))
        val held = bodyOf(q, "fun heldSnapshot(")
        assertTrue("the queue answer reads the published pair", held.contains("published"))
        assertFalse("never the live entries or a depth", held.contains("entries") || held.contains("Depth") || held.contains("emitted"))
    }

    /**
     * TA1 (what tested): The one level function's HARDWARE arm is the quantized one: in `normalizationLevelLinear`, the `RgSink.HARDWARE ->` branch is no longer the bare `10^(hardwareDb/20)`; it reads
     *   the dispatch's clamp (`HvcRangeClamp`), and the engine's Passage read passes the setpoint and the range to it. The DIGITAL and DISABLED arms are unchanged.
     * TA2 (user-observable): The mix glides to the step the DAC can actually make.
     * TA3 (semantics; STRUCTURE ONLY): Lock G4 step 1 and L4' ("the level function gains the quantized HARDWARE arm"); `PassageWiringPinTest` re-evaluated. The behaviour is
     *   [GlidingLevelHardwareLevelTest]. Fails if the arm stays unquantized.
     */
    @Test
    fun `the level function's HARDWARE arm is quantized and the DIGITAL and DISABLED arms stand`() {
        val f = bodyOf(applied, "internal fun normalizationLevelLinear(")
        val hw = between(f, "RgSink.HARDWARE ->", "RgSink.DISABLED ->")
        assertTrue("the HARDWARE arm reads the dispatch's clamp", hw.contains("HvcRangeClamp"))
        assertTrue("DIGITAL unchanged", flat(f).contains("RgSink.DIGITAL -> minOf(pair.factor, pair.ceiling / leverMaxLinear)"))
        assertTrue("DISABLED unchanged", flat(f).contains("RgSink.DISABLED -> 1.0f"))
    }

    private val sess = "com.voxmachinaaudio.player.engine.session."

    /**
     * TA1 (what tested): The engine's three HARDWARE getters and the pop lambda, each present once, each gated on `gainController.normalizationOnDac()` (HARDWARE and a usable DAC), so with no usable
     *   volume control no snapshot is taken or queued, no hold is installed and no resync fires: `getLeadingHardwareSnapshot` (the natural fade), `getPassageHeardHardwareSnapshot` (the skip) and
     *   `onPassageEdgeHardwareStep` (the pop); `getPassageHeardLevel` reads `passageHeardLevelLinear(hvcVolumeRange, <the snapshot the rite carried>)` (one reading: no session cast, no `newestSnapshot`); the controller's `hvcUsable` is wired `{ hvcPresent }`.
     * TA2 (user-observable): With a DAC that has no volume control, a crossfade is today's: no held level, no glide against a step the DAC never makes.
     * TA3 (semantics; STRUCTURE ONLY; the engine cannot be constructed whole on the JVM, and its wiring lambdas are its init's): Scrutator P1-1 to P1-4 (the unguarded links), lock G4 step 2 (the DAC is held
     *   only when it carries the normalization). The behaviour is `GlidingLevelHardwareCureTest` (`hvcUsable = { false }` gives unity). Fails if a getter or the lambda drops its gate, or is duplicated.
     */
    @Test
    fun `the engine getters and the pop lambda each gate once on the DAC fact`() {
        val e = flat(GlidingSeam.source("engine/PlaybackEngine.kt"))
        for (t in listOf(
            "getLeadingHardwareSnapshot = { if (gainController.normalizationOnDac()) gainController.leadingSnapshot() else null },",
            "getPassageHeardHardwareSnapshot = { if (gainController.normalizationOnDac()) gainController.heardSnapshot() else null },",
            "getPassageHeardLevel = { outgoing -> gainController.passageHeardLevelLinear(hvcVolumeRange, outgoing) },",
            "onPassageEdgeHardwareStep = { if (gainController.normalizationOnDac()) onHardwareRgBoundary?.invoke() },",
            "hvcUsable = { hvcPresent },",
        )) assertEquals("once: $t", 1, Regex(Regex.escape(t)).findAll(e).count())
    }

    /**
     * TA1 (what tested): The stale-session guard on the held snapshot. The engine's `heldHardwareState` answers the queue's `heldSnapshot()` only through
     *   `(activeSession as? PacedStreamingSession)?.takeIf { it.state.value is STREAMING or PAUSED }`; the guard is one expression, once.
     * TA2 (user-observable): After a session has ended by an exception or its natural end (which dispose nothing), a stale pending pair never holds the DAC at a dead track's level; a new session's
     *   cold-start dispatch reads live.
     * TA3 (semantics; STRUCTURE ONLY, DECLARED WEAK: the lambda is inside the engine's init, which the JVM cannot run, and `activeSession` is the engine's): I8 ("the DAC is never left held past
     *   the last edge"), R8. Fails if the guard is removed or weakened (a mutation test removes it).
     */
    @Test
    fun `the held snapshot is answered only by a running session`() {
        val e = flat(GlidingSeam.source("engine/PlaybackEngine.kt"))
        val want = "heldHardwareState = { (activeSession as? ${sess}PacedStreamingSession) ?.takeIf { it.state.value.let { s -> s == ${sess}SessionState.STREAMING || s == ${sess}SessionState.PAUSED } } ?.passageEdges?.heldSnapshot() },"
        assertEquals(1, Regex(Regex.escape(want)).findAll(e).count())
    }

    /**
     * TA1 (what tested): The session's one HARDWARE hook reaches the session. `SessionCreationDispatcher` takes `onPassageEdgeHardwareStep` as a constructor parameter (once, defaulted) and binds it
     *   `paced.onPassageEdgeHardwareStep = onPassageEdgeHardwareStep` right after `paced.onTransportSettled = onSessionTransportSettled`, once.
     * TA2 (user-observable): The DAC changes at a crossfade's edge at all: a dropped binding is a silent hold that never ends, until a seek or a volume press.
     * TA3 (semantics; STRUCTURE ONLY): Scrutator P1-1 to P1-4; lock G4 step 4; the `onTransportSettled` idiom. Fails if the bind is dropped, moved apart from the transport hook, or the default hook is left in.
     */
    @Test
    fun `the dispatcher binds the pop hook beside the transport hook`() {
        val d = flat(GlidingSeam.source("engine/session/SessionCreationDispatcher.kt"))
        assertEquals(1, Regex(Regex.escape("private val onPassageEdgeHardwareStep: () -> Unit = {},")).findAll(d).count())
        assertEquals(1, Regex(Regex.escape("paced.onTransportSettled = onSessionTransportSettled paced.onPassageEdgeHardwareStep = onPassageEdgeHardwareStep }")).findAll(d).count())
    }

    /**
     * TA1 (what tested): The request carries the DAC half end to end. The float overload of `enqueueImmediateCut` passes `heardHardwareSnapshot = heardHardwareSnapshot` into `T14Request` (once), and
     *   the bridge's two float arms pass `heardHardwareSnapshot = getPassageHeardHardwareSnapshot` (twice).
     * TA2 (user-observable): A skip on a DAC with its own volume holds the outgoing level through the guard and prefix; a dropped carry builds, passes every behavioural test and silently takes today's step at the press.
     * TA3 (semantics; STRUCTURE ONLY; the request type defaults the field to `{ null }`): Scrutator P1-3; lock G4 step 3 (the skip). Fails if the carry is dropped.
     */
    @Test
    fun `the float overload carries the snapshot supplier into the request`() {
        val s = flat(GlidingSeam.source("engine/session/PacedStreamingSession.kt"))
        assertEquals(1, Regex(Regex.escape("normalizationOnWire = normalizationOnWire, heardHardwareSnapshot = heardHardwareSnapshot)")).findAll(s).count())
        val b = flat(GlidingSeam.source("engine/queue/QueueEventBridge.kt"))
        assertEquals(2, Regex(Regex.escape("heardHardwareSnapshot = getPassageHeardHardwareSnapshot,")).findAll(b).count())
    }

    /**
     * TA1 (what tested): The "Shorter fade" cap under HARDWARE, in the rite's first step. The expression is exactly
     *   `edgeCapBytes = passageEdges.firstMovedHeldEdgeFrames()?.let { edge -> ((edge - framesEmitted) * bytesPerFrame + (fillBytes - guardBytes)).coerceIn(0L, Int.MAX_VALUE.toLong()) } ?: Long.MAX_VALUE` (after `passageEdges.takeAtOrBehind(`, pinned in GlidingLevelCutWindowTest),
     *   `maxBytes = minOf(wantBytes, skipHost.skipSegmentCapacityBytes.toLong(), edgeCapBytes).toInt()`, and `withdrawReservoir(guardBytes, maxBytes, minBytes, ...)` receives it, in that order, ahead of the disposal.
     *   The arithmetic is hand-figured in `GlidingLevelHardwareCureTest`.
     * TA2 (user-observable): A skip pressed just before a crossfade's edge fades over the time left, never past the edge the DAC will step at.
     * TA3 (semantics; STRUCTURE ONLY, the rite is a local function over the JNI-bound sink, lock section 7): R3 ("Shorter fade", section 4 item 8) under HARDWARE. Fails if the cap is removed from `maxBytes`
     *   (a mutation test removes it) or its formula changes.
     */
    @Test
    fun `the rite caps the withdrawal at the first moved held edge by the pinned formula`() {
        val r = flat(between(code(GlidingSeam.source("engine/session/PacedStreamingSession.kt")), GlidingSeam.Tokens.RITE_FROM, GlidingSeam.Tokens.RITE_TO))
        val cap = "val edgeCapBytes = passageEdges.firstMovedHeldEdgeFrames()?.let { edge -> ((edge - framesEmitted) * bytesPerFrame + (fillBytes - guardBytes)) .coerceIn(0L, Int.MAX_VALUE.toLong()) } ?: Long.MAX_VALUE"
        val max = "val maxBytes = minOf(wantBytes, skipHost.skipSegmentCapacityBytes.toLong(), edgeCapBytes).toInt()"
        val c = idx(r, cap)
        val m = idx(r, max, c)
        val w = idx(r, "skipSink.withdrawReservoir(guardBytes, maxBytes, minBytes,", m)
        assertTrue(c < m && m < w && w < idx(r, GlidingSeam.Tokens.DISPOSE, w))
    }
}
