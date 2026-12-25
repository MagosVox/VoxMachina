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
import com.voxmachinaaudio.player.engine.session.GlidingSeam.callArgs
import com.voxmachinaaudio.player.engine.session.GlidingSeam.closeOf
import com.voxmachinaaudio.player.engine.session.GlidingSeam.code
import com.voxmachinaaudio.player.engine.session.GlidingSeam.flat
import com.voxmachinaaudio.player.engine.session.GlidingSeam.idx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Gliding Level, G3 (the skip fade): the text pins on the T14 rite's order, the hand-over, the seed's home, the bridge's
 * withholding and the host's one-shot callback. The lock's section 7 ("No seam", the Regent's ruling) is the reason these are pins: the
 * rite is a local function over the JNI-bound `NativeUsbByteSink`, and `QueueEventBridge` cannot be constructed in the JVM, so the rite's
 * ORDER is witnessed by source text, the native end-to-end gtest (`GlidingSkipTest`, G1) and the Regent's ear on the G8.
 *
 * DECLARED LIMIT (TA3 for every test here): a pin reads text; it proves presence, order and block level of the cited statements, never
 * their behaviour. The behaviour each pin gates is proven where the JVM can reach it ([GlidingLevelSkipCallbackHostTest],
 * [GlidingLevelSkipLawTest], [GlidingLevelSkipEdgeTest]) and on the device (the native gtests). Every spelling a pin depends on is in
 * [GlidingSeam.Tokens]; a re-spelled token fails with its name, and is re-bound there. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
class GlidingLevelRitePinTest {

    private val session get() = code(GlidingSeam.source("engine/session/PacedStreamingSession.kt"))
    private val bridge get() = code(GlidingSeam.source("engine/queue/QueueEventBridge.kt"))
    private val host get() = code(GlidingSeam.source("engine/session/PassageHost.kt"))

    /** The rite, to the compare that follows it: wide enough to reach the ack (the old slice ended at "6-bis", before it). */
    private val rite get() = between(session, Tokens.RITE_FROM, Tokens.RITE_TO)

    /**
     * TA1 (what tested): In `performT14Rite` (sliced to the next local function, so the ack is inside it) the statements of a skip-fade
     *   request occur in the lock's order: the withdrawal (`withdrawReservoir(`), `disposePassage(` called WITH an argument (the
     *   hand-over; the bare `disposePassage()` is gone from the rite), `skipHost.loadSkip(`, then `skipFadeActive = true`, then the
     *   span-0 removal of the queue entry, then the seed (`t14Pending.seedAtCut`), then the span-0 move by Delta = 0
     *   (`moveNewestPendingNormalization(0L)`), then the Success ack (`t14Pending.ack.complete(T14Result.Success)`, which three Wedged
     *   acks precede and which the order therefore names in full).
     * TA2 (user-observable): After a skip the next track plays at its OWN level from the first note it owns, the outgoing track keeps its
     *   level to the crossfade and glides to or from the next track's, and a skip into a failed fade never leaves the next track under the
     *   outgoing track's level (the seed is written before the wire resumes, not after the ack).
     * TA3 (semantics; STRUCTURE ONLY): Lock G3 step 1, "The rite's order" 1 to 8 (steps 2, the outgoing snapshot, is G4's), section 7 ("No
     *   seam": order by text pin), I4 and I6 (the seed and the move are synchronous on the pacing thread, no new wait). Fails if any two of
     *   the eight swap places, or if the hand-over disposal becomes the bare call.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `the rite runs withdrawal, hand-over, load, route, span-0 removal, seed, span-0 move and ack in the lock's order`() {
        val r = rite
        val withdraw = idx(r, Tokens.WITHDRAW)
        val dispose = idx(r, Tokens.DISPOSE, withdraw)
        val args = callArgs(r, Tokens.DISPOSE, withdraw)
        assertTrue("the disposal is the hand-over: it carries an argument (the bare call retired)", args.isNotEmpty())
        assertEquals("the rite disposes the Passage once", 1, Regex(Regex.escape(Tokens.DISPOSE)).findAll(r).count())
        val load = idx(r, Tokens.LOAD, dispose)
        val route = idx(r, Tokens.ROUTE_OPEN, load)
        val remove = Tokens.REMOVE_ENTRY.map { r.indexOf(it, route) }.filter { it >= 0 }.minOrNull()
        assertNotNull("the span-0 removal of the queue entry follows the route's opening (one of ${Tokens.REMOVE_ENTRY})", remove)
        val seed = idx(r, Tokens.SEED_CALL, remove!!)
        val move = idx(r, Tokens.MOVE_AT_W, seed)
        val ack = idx(r, Tokens.ACK, move)
        assertTrue(withdraw < dispose && dispose < load && load < route && route < remove && remove < seed && seed < move && move < ack)
        assertEquals("one Success ack, at the end of the rite", 1, Regex(Regex.escape(Tokens.ACK)).findAll(r).count())
    }

    /**
     * TA1 (what tested): The withdrawal's hold flag (the fifth argument of `withdrawReservoir(`) is a derived predicate, neither the literal
     *   `false` G1 left nor `true`, and it names the DIGITAL-with-DVC fact (any of `normalizationOnWire`, `dvc`, `digital`, case-insensitive);
     *   the hand-over's entry install is a SEPARATE statement from it (the lock names two predicates: the hold flag, "DIGITAL with DVC on and a
     *   skip-fade request", and the install, "the withdrawal returned bytes and the sink carries normalization"): the install is conditioned
     *   on `withdrawnBytes` in the disposal's argument list, and the hold flag's text does not mention `withdrawnBytes`.
     * TA2 (user-observable): Under the DAC's own volume, or with the volume control off, a skip changes nothing the listener hears from today's
     *   cut (no unplaced level entry is staged where there is no level on the wire to hold).
     * TA3 (semantics; STRUCTURE ONLY): Lock G1 step 2 ("the hold flag is set: DIGITAL with DVC on, and a skip-fade request") and G3 step 1 (3),
     *   I1 (DVC off and every non-skip path are today's, bit for bit). Fails if the hold flag stays a literal, drops the sink fact, or is
     *   folded into the install's predicate.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `the hold flag is set only under DIGITAL with DVC and the hand-over's install is a separate predicate`() {
        val r = rite
        val args = callArgs(r, Tokens.WITHDRAW)
        assertEquals("withdrawReservoir(guard, max, min, out, hold, cutPairOut)", 6, args.size)
        val hold = args[4]
        assertFalse("the hold flag is no longer the literal false of G1", hold == "false")
        assertFalse("nor the literal true", hold == "true")
        // The flag is a named local assigned from the request's on-wire predicate just before the call: resolve its LAST assignment above the call.
        val resolved = Regex("""\b${Regex.escape(hold)}\s*=\s*([^\n]+)""").findAll(r.substring(0, idx(r, Tokens.WITHDRAW))).lastOrNull()
            ?.groupValues?.get(1) ?: hold
        assertTrue("the hold flag names the DIGITAL+DVC fact ($resolved), one of ${Tokens.HOLD_FACT}", Tokens.HOLD_FACT.any { resolved.lowercase().contains(it) })
        assertFalse("the hold flag is not the install's predicate", resolved.contains("withdrawnBytes") || hold.contains("withdrawnBytes"))
        val disposeArgs = callArgs(r, Tokens.DISPOSE, idx(r, Tokens.WITHDRAW))
        assertTrue("the install is conditioned on the withdrawal's bytes", disposeArgs.joinToString(",").contains("withdrawnBytes"))
    }

    /**
     * TA1 (what tested): The seed has ONE call site (`t14Pending.seedAtCut` occurs once in the rite), and it sits AFTER the withdraw-or-flush
     *   split and OUTSIDE the `if (withdrawnBytes > 0 && skipHost != null) {` gate: the seed's index lies beyond that block's closing brace, and
     *   after both the `withdrawReservoir(` call and the `flushReservoir()` fallback and the `if (!flushOk)` Wedged return. Every step of the
     *   lock's order after the load is either inside the gate (route, span-0 removal) or after it (seed, move, ack); the seed is the first
     *   statement after the gate's close that is not the integrity reset.
     * TA2 (user-observable): When the skip falls back to a plain cut (too little buffered, a seek queued, paused), the next track still starts
     *   at its own level from its first sound. The bridge no longer re-seeds after the ack on this route, so a seed inside the withdrawal's
     *   gate alone would leave the fallback cut at the OUTGOING track's level for good.
     * TA3 (semantics; STRUCTURE ONLY): Lock G3 step 1 (6): "the seed, at one call site after the withdraw-or-flush split (Logis v7 P2)";
     *   "On the flush fallback they land live after the flush, so B's first byte is B's". Fails if the seed moves into the withdrawn-bytes
     *   gate, is duplicated per branch, or precedes the split.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `the seed is one call site after the withdraw-or-flush split and outside the withdrawn-bytes gate`() {
        val r = rite
        assertEquals("one seed call site in the rite", 1, Regex(Regex.escape(Tokens.SEED_CALL)).findAll(r).count())
        val seed = idx(r, Tokens.SEED_CALL)
        val gateOpen = idx(r, Tokens.GATE) + Tokens.GATE.length - 1
        val gateClose = closeOf(r, gateOpen)
        assertTrue("the seed is not inside the withdrawn-bytes gate", seed > gateClose)
        val split = maxOf(idx(r, Tokens.WITHDRAW), idx(r, Tokens.FLUSH))
        assertTrue("after both arms of the split", seed > split)
        assertTrue("after the Wedged return of a failed flush", seed > idx(r, "if (!flushOk)"))
    }

    /**
     * TA1 (what tested): In `PacedStreamingSession.disposePassage` (the definition, with its hand-over parameter) the queue is cleared
     *   (`passageEdges.clear()`) and THEN, in the same call, the hand-over's one new entry is installed with the edge `Long.MAX_VALUE` (`appendPassageEdge(`,
     *   after the clear; under HARDWARE the cut window first re-installs the `keptAtCut` entries, re-based, ahead of it, pinned in [GlidingLevelCutWindowTest]), with no lapse (none of `onHardwareRgBoundary` / `lapse` in the function); and in the rite that call
     *   precedes the seed (the entry is installed and published before any seed write).
     * TA2 (user-observable): From the press until the next track's first byte of the fade, the outgoing track keeps its level on the wire and
     *   no stray level change reaches the DAC at the press.
     * TA3 (semantics; STRUCTURE ONLY): Lock G3 step 1 (3): "`disposePassage` with the hand-over: it clears the queue without a lapse (the cut window's kept entries are re-installed ahead of the hand-over, HARDWARE only), and, if the
     *   withdrawal returned bytes and the sink carries normalization, installs one entry {`Long.MAX_VALUE`, snapshot} in the same call and
     *   publishes it, before any seed write (Conductus v8 P2-A)"; I8 (each entry fires at most once, or never when handed over). Fails if the
     *   disposal lapses, installs before the clear, installs with a finite edge, or installs after the seed.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `the hand-over clears without a lapse, installs the Long MAX_VALUE entry, and precedes the seed`() {
        val body = GlidingSeam.bodyOf(session, "fun disposePassage(")
        val clear = idx(body, "passageEdges.clear()")
        val install = Regex("""appendPassageEdge\(Long\.MAX_VALUE, outgoingSnapshot, emittedFrames = 0L\)""").find(body, clear)
        assertNotNull("under the hand-over flag one entry with the edge Long.MAX_VALUE is appended after the clear", install)
        for (w in Tokens.LAPSE_WORDS) assertFalse("the hand-over never lapses ($w)", body.contains(w))
        val r = rite
        assertTrue("the hand-over precedes the seed", idx(r, Tokens.DISPOSE) < idx(r, Tokens.SEED_CALL))
    }

    /**
     * TA1 (what tested): In the bridge's T14 cut: the closure `seedAtCut` is built AFTER `temperedAtCut` is published and BEFORE the enqueue,
     *   from B's metadata (`buildResult.sourceMetadata`), B's id (`command.toTrack.id`) and `temperedAtCut`; inside it `onNormalizationBoundaryCleared`
     *   runs and THEN `onDrainSwapSourceAdvanced`, each in its OWN `try` whose `catch (t: Throwable)` isolates it (a throw from the first never skips the second;
     *   the closure never throws into the rite); and both float arms of the enqueue carry it into the T14 request (`seedAtCut = seedAtCut,` twice, as `temperedAtCut = temperedAtCut,` is).
     * TA2 (user-observable): A throw in the new track's level lookup never stalls the cut: the rite still acks, the track plays, at worst at a
     *   stale level for one track, never silence or a hung skip.
     * TA3 (semantics; STRUCTURE ONLY; the closure is bridge-local and not constructible in the JVM): Lock G3 step 1 ("The T14 request carries a
     *   closure, `seedAtCut`, built by the bridge from B's metadata, its id and `temperedAtCut`. Inside it runs `onNormalizationBoundaryCleared` and
     *   then `onDrainSwapSourceAdvanced`, catching internally like `seedUnderBracket`"), `UnifiedCommitTest` throw isolation. Fails if the closure's
     *   order flips, its try is lost, or an arm of the enqueue does not carry it.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `seedAtCut is built from B's metadata, id and tempered resolution, clears then advances, and catches internally`() {
        val b = bridge
        val published = idx(b, "temperedAtCut = runCatching { onTemperedJoin?.invoke(command.toTrack.id) }.getOrNull()")
        val defAt = idx(b, "val ${Tokens.SEED_FIELD}", published)
        val enqueue = idx(b, "currentSession, buildResult, newTargetFrames, command.toTrack.uriString, temperedAtCut,", published)
        assertTrue("built after the publication and before the enqueue", published < defAt && defAt < enqueue)
        val open = b.indexOf('{', defAt)
        val closure = b.substring(open, closeOf(b, open) + 1)
        val cleared = idx(closure, Tokens.CLEARED)
        val advanced = idx(closure, Tokens.ADVANCED, cleared)
        assertTrue("clears, then advances", cleared < advanced)
        // Each call is isolated in its own try: a throw from the clear never skips the advance.
        val try1 = closure.lastIndexOf("try {", cleared)
        val catch1 = idx(closure, "catch (t: Throwable)", cleared)
        val try2 = closure.lastIndexOf("try {", advanced)
        val catch2 = idx(closure, "catch (t: Throwable)", advanced)
        assertTrue("each call sits in its own try, each isolated by catch (t: Throwable)", try1 in 0 until cleared && cleared < catch1 && catch1 < try2 && try2 < advanced && advanced < catch2)
        assertEquals("both float arms carry the closure", 2, Regex("""${Tokens.SEED_FIELD} = ${Tokens.SEED_FIELD},""").findAll(b).count())
        assertTrue("the request type carries it", code(GlidingSeam.source("engine/session/PacedStreamingSession.kt")).contains("val ${Tokens.SEED_FIELD}"))
    }

    /**
     * TA1 (what tested): In the bridge's post-ack block (from `val currentGenNow = ...` to the tempered publish) the seed pair
     *   (`onNormalizationBoundaryCleared?.invoke()` and `onDrainSwapSourceAdvanced?.invoke(buildResult.sourceMetadata, command.toTrack.id,
     *   temperedAtCut)`) sits INSIDE a block guarded by `if (skipFadeFrames == 0L)`, the very predicate that guards the offset reset
     *   (`if (skipFadeFrames == 0L) setTrackOffsetFrames(0L)`); the hardware resync `onHardwareRgBoundary?.invoke()` occurs exactly once
     *   between the guard's close and the tempered publish, OUTSIDE the guard (the DAC's step on every route, as the lock's "post-ack resync");
     *   and the seed text occurs exactly twice in the bridge's T14 cut, once in the closure and once in the guarded post-ack copy.
     * TA2 (user-observable): A skip never seeds the next track's level twice (the second write could land after the fade's glide began and step
     *   the level), and a plain cut still seeds it after the ack, as it always has; with the DAC's own volume the level the DAC is at is still
     *   refreshed once per cut.
     * TA3 (semantics; STRUCTURE ONLY): Lock G3 step 1: "The bridge withholds its post-ack copy (`QueueEventBridge.kt:3418-3421`) on
     *   `skipFadeFrames > 0`, exactly as `:3435` withholds the offset reset. No new flag exists"; "The DAC's step ... is today's post-ack resync",
     *   `queue.T14(c)` as amended. Fails if the copy is not withheld, is withheld on a different predicate than the offset reset, takes the
     *   resync inside the guard (a skip would then never resync), or a third copy of the seed appears.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `the bridge withholds its post-ack seed copy on the skip route, as it withholds the offset reset, and keeps the resync outside`() {
        val b = bridge
        val ack = idx(b, Tokens.POST_ACK_START)
        val publish = idx(b, Tokens.TEMPERED_PUBLISH, ack)
        val post = b.substring(ack, publish)
        val guard = idx(post, Tokens.WITHHOLD_GUARD)
        val open = post.indexOf('{', guard)
        assertTrue("the guard opens a block (not the one-line offset reset)", open >= 0 && post.substring(guard, open).count { it == '\n' } == 0)
        val guarded = post.substring(open, closeOf(post, open) + 1)
        assertTrue("the seed pair is inside the withheld block", guarded.contains(Tokens.CLEARED) && guarded.contains(Tokens.ADVANCED))
        assertEquals("no seed outside it", 1, Regex(Regex.escape(Tokens.ADVANCED)).findAll(post).count())
        val after = post.substring(open + guarded.length)
        assertEquals("the resync stays, once, outside the guard", 1, Regex(Regex.escape(Tokens.RESYNC)).findAll(after).count())
        assertEquals("the resync is not inside the guard", 0, Regex(Regex.escape(Tokens.RESYNC)).findAll(guarded).count())
        assertEquals("the offset reset keeps the same predicate", 1, Regex(Regex.escape(Tokens.OFFSET_RESET)).findAll(b).count())
        assertEquals("the T14 cut holds the seed text twice: the closure and the guarded copy", 2, Regex(Regex.escape(Tokens.ADVANCED)).findAll(b.substring(idx(b, "val ${Tokens.SEED_FIELD}"), b.indexOf(Tokens.OFFSET_RESET))).count())
    }

    /**
     * TA1 (what tested): In `PassageHost`, name-agnostic over the callback's field: `loadSkip(` takes the level callback as a parameter and stores it
     *   (`<field> = <param>`); `mixIn` takes it and nulls it BEFORE the call (`val cb = <field>` then `<field> = null`, then `cb` is invoked), inside
     *   `if (skipLoaded && mixIndex == 0)`, and before the first `PassageMix.mix(` of that chunk; `dispose()` nulls the field; `drainTail` still enters
     *   the callback only through `mixIn(`, and `process`'s MIX arm calls `mixIn(`; `armMix` and the prefix path (`takePrefix`) never mention the field.
     * TA2 (user-observable): The glide into or out of the next track begins at the first mixed frame of a skip, not on a raw prefix chunk and not twice;
     *   a skip cancelled by a seek or another tap never runs a stale level callback on the next one.
     * TA3 (semantics; STRUCTURE ONLY; the behaviour is [GlidingLevelSkipCallbackHostTest]): Lock G3 step 2 ("The host takes and nulls it at the first
     *   `mixIn` with `skipLoaded && mixIndex == 0`, before mixing. `drainTail` enters there too, and the callback never fires on a prefix chunk.
     *   `dispose` drops it") and the Antecessor's `deferredBody` / `runDeferred` take-and-null idiom (`PassageHost.kt:179`, `:513-517`). Fails if the
     *   callback is read without being nulled first, moved after the mix, hooked in `takePrefix`, or kept across `dispose`.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `the host takes and nulls the level callback at the first mix chunk, never on a prefix, and dispose drops it`() {
        val h = host
        val shared = code(GlidingSeam.source("common/PassageHold.kt"))
        val loadParams = callArgs(h, "fun loadSkip(")
        assertTrue("loadSkip takes a third parameter, the level callback (a function type)", loadParams.size >= 3 && loadParams[2].contains("->"))
        // The shared mix runs the hook it was loaded with, once, before mixing.
        val mixBody = GlidingSeam.bodyOf(shared, "fun mixIn(")
        val gate = idx(mixBody, "outside != null && mixIndex == 0")
        val hook = Regex("""val (\w+) = (\w+)\s*\n\s*\2 = null""").find(mixBody)
        assertNotNull("mixIn takes the hook and nulls it in the next statement", hook)
        assertTrue("inside the first-chunk gate", gate < hook!!.range.first)
        val run = Regex("""\b${hook.groupValues[1]}(\?\.invoke|\.invoke|\()""").find(mixBody, hook.range.last)
        assertNotNull("the hook is run after being taken", run)
        assertTrue("before mixing", run!!.range.first < idx(mixBody, "PassageMix.mix("))
        // The host's hook takes and nulls the level callback.
        assertTrue("loadSkip hands the hook to the shared load", GlidingSeam.bodyOf(h, "fun loadSkip(").contains("hold.load(span, skipSource, skipMixStart)"))
        assertTrue("the hook starts the skip's mix", h.contains("skipMixStart: () -> Unit = { startSkipMix() }"))
        val startBody = GlidingSeam.bodyOf(h, "fun startSkipMix(")
        val take = Regex("""val (\w+) = (\w+)\s*\n\s*\2 = null""").find(startBody)
        assertNotNull("the callback is taken and nulled in the next statement", take)
        val local = take!!.groupValues[1]; val field = take.groupValues[2]
        assertNotNull("and called after", Regex("""\b$local(\?\.invoke|\.invoke|\()""").find(startBody, take.range.last))
        assertTrue("loadSkip stores it", Regex("""\b$field = \w+""").containsMatchIn(GlidingSeam.bodyOf(h, "fun loadSkip(")))
        assertTrue("dispose drops it", GlidingSeam.bodyOf(h, "fun dispose(").contains("$field = null"))
        assertTrue("and the shared dispose drops the hook", GlidingSeam.bodyOf(shared, "fun dispose(").contains("${hook.groupValues[2]} = null"))
        assertFalse("the prefix never touches it", GlidingSeam.bodyOf(h, "fun takePrefix(").contains(field))
        assertFalse("armMix never touches it", GlidingSeam.bodyOf(h, "fun armMix(").contains(field))
        assertFalse("nor does the shared arm run the hook", GlidingSeam.bodyOf(shared, "fun armMix(").contains(hook.groupValues[2]))
        assertTrue("drainTail enters through mixIn", GlidingSeam.bodyOf(shared, "fun drainTail(").contains("mixIn("))
    }

    /**
     * TA1 (what tested): `PlaybackEngine.kt` hands the bridge the skip callback's two reads, each once, in the bridge's construction:
     *   `getPassageLevelOfPair = { factor, ceiling -> gainController.passageLevelLinearOfPair(factor, ceiling) }` and
     *   `underPassageNormLock = { body -> gainController.underNormLock(body) }`; and the bridge's two defaults stay inert
     *   (`{ _, _ -> 1.0f }` and `{ it() }`), so the engine's lines are the only wiring.
     * TA2 (user-observable): The glide of a skip reads the real level of the outgoing track's cut pair under the controller's lock in the shipped app;
     *   an unwired build would read unity for every pair and never glide.
     * TA3 (semantics; STRUCTURE ONLY; the default-built bridge passes every behavioural test): G3 step 2 (the callback reads both levels "through the one
     *   level function, under the controller's lock"), wired as G2 wired `edgePending`. Fails if the engine drops or re-targets either line, or a
     *   default stops being inert.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `the engine wires the skip callback's level-of-pair and norm-lock reads, and the bridge's defaults stay inert`() {
        val engine = flat(GlidingSeam.source("engine/PlaybackEngine.kt"))
        assertEquals(1, Regex(Regex.escape(Tokens.ENGINE_LEVEL_OF_PAIR)).findAll(engine).count())
        assertEquals(1, Regex(Regex.escape(Tokens.ENGINE_NORM_LOCK)).findAll(engine).count())
        val b = flat(bridge)
        assertTrue(b.contains(Tokens.BRIDGE_DEFAULT_LEVEL_OF_PAIR))
        assertTrue(b.contains(Tokens.BRIDGE_DEFAULT_NORM_LOCK))
    }

    /**
     * TA1 (what tested): In `QueueEventBridge.enqueueImmediateCutUnderGuard`, BOTH float arms (the float and the DSD-to-PCM float payloads) hand the T14
     *   request `seedAtCut = seedAtCut, levelAtMix = levelAtMix, normalizationOnWire = getPassageNormalizationOnWire,` (twice in the function); the
     *   request type holds the `normalizationOnWire` field; and the call site passes `{ cutPair, spanFrames -> levelAtSkipMix(currentSession, cutPair, spanFrames) }`
     *   as the callback (once, not null).
     * TA2 (user-observable): A skip into any float track, PCM or DSD-decimated, glides; an arm that dropped the callback or the sink fact would take
     *   today's cut with no hold and no glide for that source family, silently.
     * TA3 (semantics; STRUCTURE ONLY; the request type defaults both to null / `{ false }`, so a dropped carry builds and passes every behavioural test):
     *   G3 step 1 ("The T14 request carries ... `levelAtMix`") and the rite's hold predicate reading `normalizationOnWire()`. Fails if an arm drops either
     *   field, or the call site passes null.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `both float arms carry the callback and the sink fact into the request, and the call site passes the callback`() {
        val b = flat(bridge)
        val fn = b.substring(idx(b, "private fun enqueueImmediateCutUnderGuard("))
        assertEquals("both float arms carry the run", 2, Regex(Regex.escape(Tokens.ARM_CARRY)).findAll(fn).count())
        assertEquals("one call site passes the callback", 1, Regex(Regex.escape(Tokens.CALL_SITE)).findAll(b).count())
        assertTrue("the request carries the sink fact", flat(GlidingSeam.source("engine/session/PacedStreamingSession.kt")).contains("val normalizationOnWire: () -> Boolean = { false },"))
    }

    /**
     * TA1 (what tested): In the rite the hold predicate is `holdUnderDigitalDvc = t14Pending.normalizationOnWire() && bridgeLevelAtMix != null`
     *   (with `val bridgeLevelAtMix = t14Pending.levelAtMix`); the callback `skipLevelCallback` is built from the SAME hold
     *   (`bridgeLevelAtMix?.takeIf { holdUnderDigitalDvc }?.let { level -> { spanFrames: Int -> level(skipCutPair, spanFrames) } }`), so it is null exactly
     *   when the hold is down; and `loadSkip`'s third argument is the identifier `skipLevelCallback` (not null, not a re-built lambda), one `loadSkip` in the rite.
     * TA2 (user-observable): A skip never stages an unplaced level entry unless the one callback that places it exists, and a held skip always loads the
     *   callback: the next track never sits at the outgoing track's level for good.
     * TA3 (semantics; STRUCTURE ONLY): I1 (DVC off and every non-skip path are today's) and G3 step 1 (3) (the hand-over holds only where it can be placed).
     *   Fails if the hold ignores the callback, the callback is built from a different predicate, or `loadSkip` receives null.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `the hold needs the callback, the callback is built from the same hold, and loadSkip takes it as its third argument`() {
        val r = flat(rite)
        // Gliding Level G4 (TA3 re-evaluated, not weakened): the hold has two halves. The native half is G3's predicate; the DAC half needs the same callback
        // and a snapshot; the callback is built from the union (`holdInstalled`), so it is still null exactly when no hold is installed, and the callback is
        // handed which half it serves (the third argument).
        assertTrue(r.contains("${Tokens.HOLD_VAR} = t14Pending.normalizationOnWire() && t14Pending.levelAtMix != null"))
        assertTrue(r.contains("if (withdrawnBytes > 0 && !${Tokens.HOLD_VAR} && t14Pending.levelAtMix != null) { outgoingSnapshot = t14Pending.heardHardwareSnapshot() holdUnderHardware = outgoingSnapshot != null }"))
        assertTrue(r.contains("val holdInstalled = ${Tokens.HOLD_VAR} || holdUnderHardware"))
        assertTrue(r.contains("${Tokens.SKIP_CALLBACK} = t14Pending.levelAtMix?.takeIf { holdInstalled } ?.let { level -> { spanFrames: Int -> ${Tokens.RITE_LEVEL_CALL} } }"))
        val args = callArgs(code(rite), Tokens.LOAD)
        assertEquals("loadSkip(withdrawnBytes, sfFrames, onMix)", 3, args.size)
        assertEquals("the third argument is the callback local", Tokens.SKIP_CALLBACK, args[2])
        assertEquals("one loadSkip in the rite", 1, Regex(Regex.escape(Tokens.LOAD)).findAll(r).count())
    }

    /**
     * TA1 (what tested): The seed's line in the rite is exactly `if (skipSf > 0L) t14Pending.seedAtCut?.invoke()`: its predicate is the request's skip
     *   length, NOT the withdrawn-bytes gate (the position pin above cannot see a re-spelled predicate at the same place).
     * TA2 (user-observable): When the skip falls back to a plain cut (nothing withdrawn), the next track still takes its own level from its first sound.
     * TA3 (semantics; STRUCTURE ONLY): Lock G3 step 1 (6) "the seed, at one call site after the withdraw-or-flush split", and the bridge's withholding on the
     *   same `skipFadeFrames > 0`. Fails if the predicate becomes `withdrawnBytes > 0` or another condition.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `the seed's predicate is the skip length, not the withdrawn bytes`() {
        val line = rite.lines().first { it.contains(Tokens.SEED_CALL) }.trim()
        assertEquals(Tokens.SEED_LINE, line)
    }

    /**
     * TA1 (what tested): `PacedStreamingSession.placeSkipEntry` in production: the native move comes FIRST (`val placed = moveNewestPendingNormalization(requestedFrames)`),
     *   THEN `passageEdges.replaceNewest(` is called with the edge `PassageEdge(framesEmitted + maxOf(placed, 0L))` (W + the move's return, W when it
     *   returns -1) and `framesEmitted` as its emitted position, and the function returns `placed`.
     * TA2 (user-observable): The level change lands at the crossfade's first byte (or its end), and a failed move places the entry at W, not before it.
     * TA3 (semantics; STRUCTURE ONLY; the function calls the JNI sink): Lock G3 step 2 ("the native move by the request, then the newest queue edge set to W + the
     *   move's return"). [GlidingLevelSkipEdgeTest] runs the queue half. Fails if the order flips, the edge drops `max(placed, 0)`, or the return is not the move's.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `placeSkipEntry moves natively first, then sets the edge to emitted plus the clamped return, and returns the return`() {
        val body = flat(GlidingSeam.bodyOf(session, Tokens.PLACE_DEF))
        val move = idx(body, Tokens.PLACE_MOVE)
        val replace = idx(body, Tokens.PLACE_REPLACE, move)
        val edge = idx(body, Tokens.PLACE_EDGE, replace)
        assertTrue(move < replace && replace < edge)
        assertTrue("the same cursor is the emitted position", body.substring(edge).startsWith("${Tokens.PLACE_EDGE}, framesEmitted,"))
        assertTrue(body.trimEnd().endsWith("return placed }"))
    }

    /**
     * TA1 (what tested): The span-0 removal is a block whose own condition names BOTH `span == 0` and the hold local, and that block holds
     *   `passageEdges.clear()` (the rite's only one) and `heldSpanZero = true`; the span-0 move `if (heldSpanZero) moveNewestPendingNormalization(0L)` is present.
     * TA2 (user-observable): A skip that loaded no mix never strands an unplaced hold on the outgoing track's level; without the hold nothing is cleared.
     * TA3 (semantics; STRUCTURE ONLY): Lock G3 step 1 (5), "a span-0 load removes the entry at once", I8. Fails if the clear loses its span-0 or hold guard,
     *   or moves out of the guarded block.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `the clear of the installed entry sits inside the span-0 and hold guard`() {
        val r = code(rite)
        assertEquals(1, Regex(Regex.escape("passageEdges.clear()")).findAll(r).count())
        val g = idx(r, Tokens.SPAN0_OPEN)
        val open = r.indexOf('{', g)
        val cond = r.substring(g, open)
        assertTrue("the guard names the hold, either half ($cond)", cond.contains("span == 0") && cond.contains("holdInstalled"))
        val block = r.substring(open, closeOf(r, open) + 1)
        assertTrue("the native move is owed only by the native half", block.contains("passageEdges.clear()") && block.contains("heldSpanZero = ${Tokens.HOLD_VAR}"))
        assertTrue(flat(rite).contains(Tokens.HELD_SPAN_ZERO_MOVE))
    }
}
