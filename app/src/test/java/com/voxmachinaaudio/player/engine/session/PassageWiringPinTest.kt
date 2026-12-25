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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Woven Passage, G1b-i/G1b-ii: structural pins for the hunks the JVM cannot run. The pacing loop's sink
 * is a `NativeUsbByteSink` cast (JNI), so a RESERVOIR session cannot run over a fake sink, and `placeBoundary`
 * is a local lambda inside `commitCallback`: the repo idiom for both is a source pin (as in
 * `PlaybackEngineTrueBoundaryStagingTest`). DECLARED LIMIT (TA3 for every test here): a pin reads text; it
 * proves the order and presence of the cited statements, not their behaviour. The behaviour they gate is
 * proven where the JVM can reach it: [PassageHostTest], [PassageHostAssemblerTest], [PassageMixTest].
 * Gate invariants discharged are named per test. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class PassageWiringPinTest {

    private fun source(rel: String): String {
        val f = generateSequence(File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(File(it, "app/src/main/java/com/voxmachinaaudio/player/$rel"), File(it, "src/main/java/com/voxmachinaaudio/player/$rel")) }
            .first { it.isFile }
        return f.readText().replace("\r\n", "\n")
    }

    private val session get() = source("engine/session/PacedStreamingSession.kt")
    private val bridge get() = source("engine/queue/QueueEventBridge.kt")
    private val assembler get() = source("engine/session/FloatPayloadAssembler.kt")
    private val host get() = source("engine/session/PassageHost.kt")

    /** Code with // comment tails removed and KDoc / block comment lines dropped. */
    private fun code(s: String): String = s.lines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }
        .joinToString("\n") { it.substringBefore("//") }

    private fun between(s: String, from: String, to: String): String {
        val a = s.indexOf(from)
        assertTrue("anchor not found: $from", a >= 0)
        val b = s.indexOf(to, a + from.length)
        assertTrue("anchor not found after '$from': $to", b >= 0)
        return s.substring(a, b)
    }

    private fun idx(s: String, needle: String, after: Int = 0): Int {
        val i = s.indexOf(needle, after)
        assertTrue("missing: $needle", i >= 0)
        return i
    }

    private val wrapper get() = code(between(bridge, "val placeBoundary: () -> Unit = placeBoundary@{", "val outgoingGate"))

    // ================= The bridge: validation at the arm =================

    /**
     * TA1 (what tested): In `placeBoundary`'s wrapper, the epoch check precedes the validation, which
     *   precedes the arm `placeBody(host)`; the wrapper holds no `try`, no rollback, no `stageNormalizationAround`
     *   and no gain read (its one earlier act, the Tempered Foundation's publication, touches neither the ledger nor
     *   normalisation; so a failure runs before any ledger side effect and before the body's try/finally, and the
     *   ledger count raised at the commit stays owed); the failure path is `host.release { placeBody(null) }`
     *   and calls neither `extendTargetFrames` nor `armMix`.
     *
     * TA2 (user-observable): If the next track turns out unfit for a crossfade at the last moment, the
     *   outgoing track plays out whole and the next begins at its true first sample, with its title and
     *   volume changing exactly then; the queue is not left counting a track change that never gets marked.
     *
     * TA3 (semantics; STRUCTURE ONLY, a text pin proves order and presence, not behaviour): Preserves the G1b-i ruling "validate first, defer the placement" (crusade Status,
     *   Antecessor preflight): validation after the epoch check and before any side effect or the try/finally,
     *   "so the ledger count stays owed". Discharges G1b-3 and G1b-4 (structurally).
     */
    @Test
    fun `validation sits after the epoch check and before any side effect, and a failure defers the body`() {
        val w = wrapper
        val epoch = idx(w, "cancellationEpoch.get() != epoch")
        val valid = idx(w, "PassageHost.armValid(")
        val arm = idx(w, "placeBody(host)")
        assertTrue("epoch check, then validation, then arm", epoch < valid && valid < arm)
        for (forbidden in listOf("try {", "rollbackMarkedBoundary", "rollbackUnpushedBoundary", "stageNormalizationAround", "getPassageLevelLinear", "pendingTransitions", "setBoundaryMarker")) {
            assertFalse("the wrapper must not contain '$forbidden' before the validation outcome", w.contains(forbidden))
        }
        assertTrue("failure hands the body to RELEASE", w.contains("host.release { placeBody(null) }"))
        assertFalse("no target correction on failure", w.contains("extendTargetFrames"))
        assertFalse("the wrapper arms nothing itself", w.contains("armMix"))
    }

    /**
     * TA1 (what tested): The wrapper calls `PassageHost.armValid(` with named arguments from the live session
     *   (policy, float domain, RESERVOIR, output rate), the host's armed rate and armed entry id, the committed
     *   id read as `queueManager.currentEntryId()`, `durationFrames` and `held`; it never mentions
     *   `pendingRequest.id`, `passageConfig`, `transitionSeconds`, `skipSeconds`, `naturalEligible` or the
     *   slider getters. The clauses themselves are proven behaviourally in [PassageArmValidTest].
     *
     * TA2 (user-observable): (1) A queue edit that changes the next track in the last seconds gives no
     *   crossfade into the wrong song. (2) A track the cost ceiling excludes never crossfades. (3) A
     *   listener who sets the crossfade length to 0 while the last seconds are already being prepared still
     *   gets the fade that was engaged ("a held tail keeps its length"); a change of policy, device rate or
     *   transport forfeits it.
     *
     * TA3 (semantics; STRUCTURE ONLY, a text pin proves order and presence, not behaviour): Preserves the G1a-audit ruling that the id space is the queue entry id throughout
     *   (`pendingRequest.id`, the MediaStore id, is never compared), the admission re-check at the arm
     *   (Juris P1-2, Logis P1-2), arch.DSP.1(b) ("A slider change applies from the next engagement; a held
     *   tail keeps its length"), and dB >= 2h. Discharges G1b-3 and G1b-6.
     */
    @Test
    fun `the wrapper feeds armValid live non-slider facts and the queue entry id`() {
        val w = wrapper
        val v = between(w, "val valid = PassageHost.armValid(", "if (valid)")
        for (must in listOf(
            "policyClassifiedUnder = session.policyClassifiedUnder", "floatPayloadDomain = session.isFloatPayloadDomain",
            "reservoirTransportLive = session.isReservoirTransportLive", "outputRateHz = session.outputRateHz",
            "committedEntryId = committedEntryId",
            "armedNextEntryId = host.armedNextEntryId", "declaredFramesB = durationFrames", "heldFrames = held",
        )) assertTrue("armValid call must contain '$must'", v.contains(must))
        assertTrue("the committed id is the queue's current entry id", w.contains("committedEntryId = queueManager.currentEntryId()"))
        for (mustNot in listOf("pendingRequest.id", "passageConfig", "transitionSeconds", "skipSeconds", "naturalEligible", "getTransitionSecondsLive", "getSkipSecondsLive")) {
            assertFalse("the arm must not read '$mustNot'", w.contains(mustNot))
        }
    }

    /**
     * TA1 (what tested): In `placeBody`, A's level is read before the normalization bracket and B's after
     *   `getReplayGainDbForHvc()`; the arm `armHost.armMix(levelA, levelB)` and the
     *   correction `session.extendTargetFrames(-armHost.mixSourceFrames.toLong())` (guarded by span > 0) both come after
     *   `session.setBoundaryMarker(epoch)` and before the `finally`, and `session.markPassageMix(cutFrames, span)` (`cutFrames` read as `session.framesEmitted` just before)
     *   (the live fact the coordinator derives the crossfade label from, G1b-ii) follows the correction in the same block;
     *   the bridge holds exactly one such call, inside `if (armHost != null)`; the bridge
     *   holds exactly one negative `extendTargetFrames`; and the host's reader of the body is null on the
     *   today's path (`placeBody(null)` arms nothing and corrects nothing).
     *
     * TA2 (user-observable): The session ends exactly where the two tracks' audio ends: the held tail is
     *   counted once, so the playback position, the seek bar and the next track's start do not drift by the
     *   fade's length, and a track change that fails validation shifts nothing.
     *
     * TA3 (semantics; STRUCTURE ONLY, a text pin proves order and presence, not behaviour): Preserves CII-8 / the ruling "the target correction is -h (the held frames, not a stretched span) at the arm, only when
     *   h > 0, only after the push and the marker succeed" (campaign doc, MIX; a failure takes today's
     *   rollback), and G1b-3 (B's entry and marker at the cut), G1b-6 (cA read around the bracket; no gain
     *   write by the Passage).
     */
    @Test
    fun `the arm latches cA around the bracket and extends the target by minus h after the marker only`() {
        val body = code(between(bridge, "val placeBody: (PassageHost?) -> Unit = placeBody@{", "val placeBoundary: () -> Unit = placeBoundary@{"))
        val levelA = idx(body, "levelA = getPassageLevelLinear()") // Gliding Level G4 (TA3 re-evaluated, not weakened): gA is now read inside the one `underPassageNormLock` hold with the outgoing snapshot, still before the bracket
        val bracket = idx(body, "val bracket = stageNormalizationAround")
        val hvc = idx(body, "val capturedHardwareRgDb = getReplayGainDbForHvc()")
        val levelB = idx(body, "val levelB =")
        assertTrue("gA before the bracket, gB after the bracket's seed", levelA < bracket && hvc < levelB)
        val marker = idx(body, "session.setBoundaryMarker(epoch)")
        val arm = idx(body, "armHost.armMix(levelA, levelB)", marker)
        val ext = idx(body, "session.extendTargetFrames(-armHost.mixSourceFrames.toLong())", arm)
        val cut = idx(body, "val cutFrames = session.framesEmitted", ext)
        val mark = idx(body, "session.markPassageMix(cutFrames, span)", cut)
        val fin = idx(body, "} finally {", mark)
        assertTrue("after the marker, before the finally", marker < arm && arm < ext && ext < mark && mark < fin)
        assertFalse("the live fact is set in the same span > 0 block as the target correction", body.substring(ext, mark).contains("}"))
        assertEquals("exactly one arm of the live fact in the bridge", 1, Regex("""markPassageMix\(""").findAll(code(bridge)).count())
        assertTrue("guarded by span > 0", body.substring(arm, ext).contains("span > 0"))
        assertTrue("inside the armHost guard", body.substring(0, arm).lastIndexOf("if (armHost != null)") > marker)
        // RE-CAST (Sounding Track G2): the bridge has one more negative extension that is not the Passage's: the edit-time
        // withdrawal's reversal of a staged swap's pre-extension (`-extension.second`, in applyEditLocked). The Passage's
        // correction is the one named by its span, so the count is scoped to it.
        assertEquals("exactly one Passage target correction in the bridge", 1, Regex("""extendTargetFrames\(-armHost""").findAll(code(bridge)).count())
        assertTrue("the level reads are conditional on the host", body.contains("if (armHost != null) underPassageNormLock {") && body.contains("val levelB = if (armHost != null) getPassageLevelLinear() else 1.0f"))
    }

    /**
     * TA1 (what tested): CROSSFADE is named in the queue package at exactly two non-comment lines: the bridge's
     *   `reportedAsCrossfade` (one line: the event's transitionType) and the coordinator's read-only projection in
     *   `snapshot()`; the pending transition's commands are restated only when `armHost != null &&
     *   armHost.heldFrames > 0`; `_transitionPolicy` keeps its single assignment, to PREWARMED_HARD_CUT.
     *
     * TA2 (user-observable): The transition event the app publishes, and the diagnostics export, name a crossfade only for a
     *   transition that actually mixes; a forfeited or never-engaged fade, a skip and every other policy
     *   still read as the gapless cut they are.
     *
     * TA3 (semantics; STRUCTURE ONLY, a text pin proves order and presence, not behaviour): Preserves the G1a lock "_transitionPolicy stays PREWARMED_HARD_CUT until a Passage
     *   actually mixes; no event or snapshot reports a crossfade that does not sound", wired at G1b-i by the
     *   restatement of the pre-built pending commands at the armed placement and at G1b-ii by the coordinator's
     *   projection. Discharges G1b-1 (off Wide nothing is restated) and G1b2-3.
     */
    @Test
    fun `CROSSFADE is restated only on an armed placement with frames held`() {
        val uses = mutableListOf<String>()
        for (name in listOf("PlaybackQueueCoordinator", "QueueEventBridge", "QueueManager", "TransitionPolicy")) {
            code(source("engine/queue/$name.kt")).lines().forEachIndexed { i, l ->
                if (l.contains("TransitionPolicy.CROSSFADE")) uses.add("$name:${i + 1}")
            }
        }
        assertEquals("the event restatement and the snapshot projection only: $uses", 2, uses.size)
        assertEquals(1, uses.count { it.startsWith("QueueEventBridge:") })
        assertEquals(1, uses.count { it.startsWith("PlaybackQueueCoordinator:") })
        val b = code(bridge)
        val restate = between(b, "private fun reportedAsCrossfade", "private fun")
        assertEquals(1, Regex("TransitionPolicy.CROSSFADE").findAll(restate).count())
        assertEquals("one call site, guarded", 1, Regex("""reportedAsCrossfade\(commitCommands\)""").findAll(b).count())
        assertTrue(b.contains("if (armHost != null && armHost.heldFrames > 0) reportedAsCrossfade(commitCommands) else commitCommands"))
        val coordinator = code(source("engine/queue/PlaybackQueueCoordinator.kt")).lines()
        val assigns = coordinator.filter { Regex("""_transitionPolicy[ ]*(:[^=]*)?=[^=]""").containsMatchIn(it) }
        assertTrue("one declaration, no reassignment: $assigns", assigns.size == 1 && assigns[0].contains("PREWARMED_HARD_CUT"))
    }

    /**
     * TA1 (what tested): The bridge holds none of the retired overlay: no `crossfadeReadout`, `CrossfadeReadout`,
     *   `lastRawSnapshot`, `voidCrossfadeReadout`, `clearCrossfadeReadout`, `revertCrossfadeReadoutIfDue`,
     *   `publishQueueSnapshot`, `mixSpanFrames`, `synchronized(this)` or `LEAF lock`; `PublishSnapshot` publishes
     *   `synchronized(queueLock) { publishedSnapshotLocked() }`, whose body starts from `queueCoordinator.snapshot()` (the
     *   coordinator's projection, label included) and touches no crossfade state (RE-CAST 2026-11-05 for the Rite of the
     *   Sounding Track G1 fold, I-ST-10: formerly pinned as `diagnosticsPublisher.updateQueue(command.snapshot)`, the
     *   carried snapshot; the label stays the coordinator's derivation either way); `dispatchQueueEvent` has no
     *   `PacingUpdate` or `SessionTerminated` post-hook; the coordinator derives the label (`_crossfadeSoundingGeneration`
     *   is recomputed in `handlePacingUpdate` from `passageMixEndFrames`, projected in `snapshot()`, assigned only
     *   by the tick); and the lifecycle manager carries the session's live fact into `PacingUpdate`.
     *
     * TA2 (user-observable): The "crossfade" label is withdrawn by the same recomputation that shows it, every
     *   refresh, so no path (seek, skip, stop, error) can leave it stranded on the screens, and playback pays one
     *   comparison per refresh when no blend is showing.
     *
     * TA3 (semantics; STRUCTURE ONLY, a text pin proves presence and absence, not behaviour): Preserves G1b2-2
     *   (no void site outside the session's dispose blocks), G1b2-4 (no new lock, no latch) and G1b2-1
     *   (PublishSnapshot adds no crossfade overlay; its fresh-snapshot form is the Sounding Track's I-ST-10, superseding
     *   "byte-identical to HEAD" by that campaign's ratified lock). The behaviour is CrossfadeProjectionTest.
     *   DECLARED LIMIT: a text pin.
     */
    @Test
    fun `the bridge keeps no crossfade overlay and the coordinator derives the label from the session's live fact`() {
        val b = code(bridge)
        for (gone in listOf("crossfadeReadout", "CrossfadeReadout", "lastRawSnapshot", "voidCrossfade", "clearCrossfade", "revertCrossfade", "publishQueueSnapshot", "mixSpanFrames", "synchronized(this)")) {
            assertFalse("retired overlay token '$gone' is still in the bridge", b.contains(gone))
        }
        assertFalse(bridge.contains("LEAF lock"))
        assertTrue("PublishSnapshot publishes the fresh snapshot built under the lock",
            b.contains("is QueueCommand.PublishSnapshot ->\n                diagnosticsPublisher.updateQueue(synchronized(queueLock) { publishedSnapshotLocked() })"))
        val published = between(b, "private fun publishedSnapshotLocked()", "\n    }\n")
        assertTrue("the published snapshot is the coordinator's (which carries the derived label), never latched",
            published.contains("val fresh = queueCoordinator.snapshot()") && !published.contains("crossfade") && !published.contains("Crossfade"))
        assertFalse("no post-hook on the tick", b.contains("if (event is QueueEvent.PacingUpdate)"))
        assertFalse("no post-hook on the terminal", b.contains("if (event is QueueEvent.SessionTerminated)"))
        val c = code(source("engine/queue/PlaybackQueueCoordinator.kt"))
        val tick = between(c, "private fun handlePacingUpdate", "private fun pacingPrewarmCommands")
        assertTrue("the tick recomputes from the live fact", tick.contains("event.passageMixEndFrames") && tick.contains("_crossfadeSoundingGeneration ="))
        assertTrue("the projection reads and falls back to the stored policy", c.contains("TransitionPolicy.CROSSFADE else _transitionPolicy"))
        assertEquals("the derived field is assigned only by the tick", 1, Regex("""_crossfadeSoundingGeneration = if""").findAll(c).count())
        val lifecycle = code(source("engine/session/SessionLifecycleManager.kt"))
        assertTrue(lifecycle.contains("passageMixEndFrames = (activeSession as? PacedStreamingSession)?.passageMixEndFrames ?: -1L"))
    }

    /**
     * TA1 (what tested): In `SessionLifecycleManager` the PacingUpdate build reads `passageMixEndFrames` at a lower
     *   source offset than `passageMixStartFrames`, each exactly once; in `PacedStreamingSession.disposePassage`
     *   the write `passageMixEndFrames = -1L` precedes `passageMixStartFrames = -1L`; in `markPassageMix` the start
     *   is written before the end (the arm is the mirror of the dispose).
     *
     * TA2 (user-observable): A seek or skip landing between the two reads of a pacing tick can never make the screens
     *   show "crossfade" on a blend that was cancelled, nor miss one that has begun: a tick never sees a live end
     *   paired with a stale start from a disposed Passage.
     *
     * TA3 (semantics; STRUCTURE ONLY, a text pin proves order, not the interleaving): Preserves G1b2-2 and G1b2-4
     *   (two independent @Volatile Longs, no lock): the writer clears end first and the reader reads end first, so
     *   an end read as -1 is never paired with a start the dispose has not cleared. DECLARED LIMIT: the
     *   `PacingUpdate` build sits in the snapshot-pump of `SessionLifecycleManager`, behind the engine graph, and is
     *   not drivable on the JVM rig; the values the session itself yields are EXECUTED in
     *   PacedStreamingSessionPassageMixTest.
     */
    @Test
    fun `the tick reads the mix end before the start and the dispose clears the end before the start`() {
        val lifecycle = code(source("engine/session/SessionLifecycleManager.kt"))
        assertEquals(1, Regex("""\bpassageMixEndFrames\s*=\s*\(activeSession""").findAll(lifecycle).count())
        assertEquals(1, Regex("""\bpassageMixStartFrames\s*=\s*\(activeSession""").findAll(lifecycle).count())
        val readEnd = idx(lifecycle, "passageMixEndFrames = (activeSession")
        val readStart = idx(lifecycle, "passageMixStartFrames = (activeSession")
        assertTrue("end is read before start", readEnd < readStart)
        val s = code(session)
        val dispose = between(s, "private fun disposePassage(", "\n    }\n")
        assertTrue("dispose clears the end first", idx(dispose, "passageMixEndFrames = -1L") < idx(dispose, "passageMixStartFrames = -1L"))
        val arm = between(s, "fun markPassageMix(", "\n    }\n")
        assertTrue("the arm writes start then end", idx(arm, "passageMixStartFrames = cutFrames") < idx(arm, "passageMixEndFrames = cutFrames + spanFrames"))
    }

    /**
     * TA1 (what tested): `PlaybackEngine.seekTo` (from its declaration to the next member) contains no crossfade
     *   call of any kind (no `rossfade`, `assage`, `oid` or `eadout` token): the seek withdraws the label only
     *   through the session's own dispose.
     *
     * TA2 (user-observable): Seeking inside a sounding blend ends the "crossfade" label within one refresh, by the
     *   same path as every other withdrawal, and nothing is bolted onto the seek.
     *
     * TA3 (semantics; STRUCTURE ONLY): Preserves the Quenched Cog's rule "nothing bolts onto seekTo" and G1b2-2.
     *   The behaviour of the withdrawal is CrossfadeProjectionTest; a real `PlaybackEngine.seekTo` needs the full
     *   engine graph and cannot be driven on the JVM rig.
     */
    @Test
    fun `seekTo carries no crossfade call`() {
        val seek = between(code(source("engine/PlaybackEngine.kt")), "fun seekTo(trackRelativeFrames: Long)", "private val digitalVolumeDb")
        for (token in listOf("rossfade", "assage", "oid", "eadout")) {
            assertFalse("seekTo must not mention '$token'", seek.contains(token))
        }
    }

    /**
     * TA1 (what tested): Within the session, `passageHost?.dispose()` appears exactly once, inside `disposePassage`,
     *   which resets `passageMixEndFrames` (and the start) to -1 right after it; `disposePassage()` is called at
     *   exactly four sites, each within 40 lines after a `flushReservoir()` (the T14 rite, the Phase-1 seek, the
     *   Phase-2 seek and the Silent Transit flush), and `flushReservoir()` has exactly four callers; the field is
     *   assigned only by `markPassageMix` (cut plus h) and that reset; it is a `@Volatile` Long defaulting to -1.
     *
     * TA2 (user-observable): After a seek, a tap-to-skip, a stop or a rebuild, no remnant of the previous track's
     *   held last seconds is heard, and the "crossfade" label is withdrawn by the same disposal, in whichever of
     *   the four places it happens.
     *
     * TA3 (semantics; STRUCTURE ONLY, a text pin proves order and presence, not behaviour): Preserves charter.D1
     *   (widened): the host's tail is disposed at the flush sites, "the only flushReservoir callers"; G1b2-2 (the
     *   withdrawal lives in the session's existing dispose blocks, no new site) and G1b2-4 (a single @Volatile
     *   Long written by the pacing thread and the arm). Replaces the pin of four bare dispose sites.
     */
    @Test
    fun `each of the four session dispose blocks resets the mix end to -1 and the arm sets it`() {
        val s = code(session)
        val lines = s.lines()
        assertEquals("one bare dispose, inside disposePassage", 1, lines.count { it.contains("passageHost?.dispose()") })
        val fn = between(s, "private fun disposePassage(", "\n    }\n")
        assertTrue(fn.indexOf("passageHost?.dispose()") in 0 until fn.indexOf("passageMixEndFrames = -1L"))
        assertTrue(fn.contains("passageMixStartFrames = -1L"))
        // The seek gates reach the disposal through the wrapper (a deferred placement runs first); the wrapper's own call of
        // disposePassage() is the one site that is not a flush site, so it is judged separately.
        val wrapperBody = between(s, "private fun disposePassageAtSeek()", "\n    }\n")
        assertTrue("the wrapper runs the deferred placement, then disposes", idx(wrapperBody, "passageHost?.runDeferred()") < idx(wrapperBody, "disposePassage()"))
        assertEquals(1, Regex("""\bdisposePassage\(\)""").findAll(wrapperBody).count())
        val wrapperAt = lines.indexOfFirst { it.contains("private fun disposePassageAtSeek()") }
        val wrapperRange = wrapperAt until wrapperAt + wrapperBody.lines().size + 1
        val sites = lines.indices.filter {
            (lines[it].contains("disposePassage()") || lines[it].contains("disposePassage(handOverHold = ") || lines[it].trim() == "disposePassage(" || lines[it].contains("disposePassageAtSeek()")) && // Gliding Level G3: the rite's site is the hand-over
                !lines[it].contains("fun disposePassage") && it !in wrapperRange
        }
        assertEquals("four dispose sites", 4, sites.size)
        for (i in sites) {
            val window = lines.subList(maxOf(0, i - 40), i).joinToString("\n")
            assertTrue("dispose at line ${i + 1} follows a flushReservoir()", window.contains("flushReservoir()"))
        }
        assertEquals("exactly the two seek gates use the wrapper", 2, sites.count { lines[it].contains("disposePassageAtSeek()") })
        val flushes = lines.count { it.contains("flushReservoir()") && !it.contains("Log.") && !it.contains("\"") }
        assertEquals("flush callers equal dispose sites", 4, flushes)
        val writers = lines.filter { Regex("""\bpassageMixEndFrames\s*=[^=]""").containsMatchIn(it) }
        assertEquals("the arm's setter and the dispose reset only: $writers", 2, writers.size)
        assertTrue(writers.any { it.contains("passageMixEndFrames = cutFrames + spanFrames") })
        assertTrue(s.contains("@Volatile var passageMixEndFrames: Long = -1L"))
    }

    /**
     * TA1 (what tested): Behind `PassageHost.engage` there are two ring allocations in `PassageHold`, the unmatched hold's and the stretch
     *   plan's. The plan's sits in `allocatePlan` inside a `try` whose `OutOfMemoryError` handler latches the plan alone
     *   (`planRefusedEntryId`, never `lastEngagedEntryId`). The unmatched one is guarded by
     *   `if (ring.size < needed)`, written `ring = FloatArray(needed)` inside a `try` whose handler is exactly
     *   `catch (e: OutOfMemoryError)` (nothing wider), and that handler latches `lastEngagedEntryId = config.nextEntryId`
     *   and `return false`; all of it precedes `state = PassageState.HOLD`, so a refused allocation leaves the host IDLE
     *   with its old ring.
     * TA2 (user-observable): On a phone short of memory, a track change that would have crossfaded plays as the ordinary
     *   gapless change, with no crash, no stalled audio and no repeated retry for the same pair of songs.
     * TA3 (semantics; STRUCTURE ONLY, DECLARED LIMIT): the documented contract of `PassageHost.engage` (a refusal leaves the host IDLE and falls to the drain swap, as the floor refusal does), and
     *   fidelity truth (the refusal falls to the drain swap, never to a half-armed host). The failure itself cannot be forced
     *   on the JVM without a production seam: `needed` is bounded by HOLD_CAP_BYTES (32 MiB) whatever the channels and chunk
     *   size, and the test heap is 2-3 GiB, so no lawful input exhausts it; a ballast that fills the heap would endanger the
     *   worker's own threads. The latch behaviour of a refusal (no retry for the same entry, a different entry engages) is
     *   executed in PassageHostTest for the floor refusal, which this handler copies.
     */
    @Test
    fun `an out-of-memory hold ring declines the engagement and latches the pair`() {
        val shared = code(source("common/PassageHold.kt"))
        val h = code(host)
        val e = code(between(h, "fun engage(", "private fun fadeFramesBound"))
        val holdEngage = code(between(shared, "fun engage(frames: Int)", "fun engagePlanned("))
        val holdPlan = code(between(shared, "fun allocatePlan(", "fun adopt("))
        assertEquals("the unmatched hold's and the plan's", 2, Regex("""FloatArray\(needed\)""").findAll(holdEngage + holdPlan).count())
        assertFalse("and none left in the host's engage", e.contains("FloatArray("))
        val planTry = idx(holdPlan, "try {")
        val planAlloc = idx(holdPlan, "ring = FloatArray(needed)", planTry)
        val planHandler = idx(holdPlan, "} catch (e: OutOfMemoryError) {", planAlloc)
        assertTrue("a refused plan is answered false", idx(holdPlan, "false", planHandler) > 0)
        val planned = code(between(h, "private fun allocatePlan(", "private fun fadeFramesBound"))
        assertTrue(
            "a refused plan latches the plan, on the false branch alone",
            Regex("""if \(hold\.allocatePlan\(longestPlanFrames\(config\)\)\) return true\s+planRefusedEntryId = config\.nextEntryId\s+return false""")
                .containsMatchIn(planned),
        )
        assertFalse("and never the pair's unmatched fade", planned.contains("lastEngagedEntryId"))
        val guard = idx(holdEngage, "if (ring.size < needed) {")
        val alloc = idx(holdEngage, "ring = FloatArray(needed)", guard)
        val tryAt = holdEngage.lastIndexOf("try {", alloc)
        assertTrue("the allocation sits inside the try", tryAt > guard)
        val handler = idx(holdEngage, "} catch (e: OutOfMemoryError) {", alloc)
        val declined = idx(holdEngage, "return false", handler)
        assertTrue("the decline precedes the entry into HOLD", declined < idx(holdEngage, "begin(frames)", handler))
        val refusal = idx(e, "if (!hold.engage(lf.toInt())) {")
        val tail = e.substring(refusal, idx(e, "}", refusal))
        assertTrue("the handler latches the pair", tail.contains("lastEngagedEntryId = config.nextEntryId"))
        assertTrue("the handler declines", tail.contains("return false"))
        for (src in listOf(e, holdEngage, holdPlan)) {
            assertFalse("the handler catches nothing wider", src.contains("Throwable") || src.contains("catch (_: Error)") || src.contains("catch (e: Error)"))
        }
    }

    /**
     * TA1 (what tested): The seek-offset override is wired in three places. In `PacedStreamingSession`, `deferredRunsAtSeek`
     *   is `internal var` with `private set`, is assigned `true` and `false` only inside `disposePassageAtSeek`, with the
     *   `false` in a `finally` around `passageHost?.runDeferred()`. In `QueueEventBridge` the pushed transition's offset is
     *   exactly `newTrackOffsetFrames = if (session.deferredRunsAtSeek) getTrackOffsetFrames() else session.framesEmitted,`
     *   once, and no other `newTrackOffsetFrames = ` in the file reads `session.framesEmitted` for a PendingTransition built by
     *   the placement.
     * TA2 (user-observable): After a seek that raced a track change, the new track's position reads p
     *   (the pre-seek track offset is kept, so the position derives to the seek's p) rather than the pre-seek write cursor; every other track change is positioned as before.
     * TA3 (semantics; STRUCTURE ONLY - `placeBody` is a local lambda over the native session; the flag's behaviour is executed
     *   in QueueEventBridgePassagePointerReturnTest): the Regent's 2026-11-05 ruling of fold 2, "Exact: reads p". Fails if the
     *   override is reverted to the bare `session.framesEmitted`, or the flag is left raised.
     */
    @Test
    fun `the seek offset override is a session flag raised only around the deferred body`() {
        val b = code(bridge)
        val line = "newTrackOffsetFrames = if (session.deferredRunsAtSeek) getTrackOffsetFrames() else session.framesEmitted,"
        assertEquals(1, Regex(Regex.escape(line)).findAll(b).count())
        assertEquals("no other placement offset reads framesEmitted bare", 0, Regex("""newTrackOffsetFrames = session\.framesEmitted""").findAll(b).count())
        val s = code(session)
        assertTrue(s.contains("internal var deferredRunsAtSeek = false"))
        assertTrue(between(s, "internal var deferredRunsAtSeek = false", "\n\n").contains("private set"))
        assertEquals("the declaration, then raised and lowered in the one wrapper", 3, Regex("deferredRunsAtSeek = (true|false)").findAll(s).count())
        val w = between(s, "private fun disposePassageAtSeek()", "\n    }\n")
        assertTrue(idx(w, "deferredRunsAtSeek = true") < idx(w, "try {") && idx(w, "try {") < idx(w, "passageHost?.runDeferred()"))
        assertTrue("lowered in a finally", idx(w, "finally {") < idx(w, "deferredRunsAtSeek = false"))
    }

    // ================= The session loop =================

    /**
     * TA1 (what tested): The `Held` arm of the assembly `when` refreshes `lastSuccessfulReadNanos`, clears
     *   the stall only when one is latched (every `onStreamStallChanged?.invoke(false)` in the arm sits under an `if`, as in the Produced arm: F2, no callback per held chunk when no stall is latched), rebases the clock as Produced does, and `continue`s;
     *   it contains no `sink.write`, no `framesEmitted +=`, no park, no `emptyReadCount` and no
     *   `starvationElapsedNs`/`starvationAccumulatedNs +=` (so it neither writes, credits, parks, stalls nor
     *   counts toward the starvation timeout).
     *
     * TA2 (user-observable): The seconds the engine spends filling the hold before a crossfade (up to the
     *   fade length) never raise a stall indicator, never time the session out, and never make the track
     *   skip or the music stop.
     *
     * TA3 (semantics; STRUCTURE ONLY, a text pin proves order and presence, not behaviour): Preserves the ruling "`AssembleResult.Held` ... refreshes lastSuccessfulReadNanos,
     *   clears any stall, skips the park and reads on" and charter.A4 (no zero-byte Produced). Discharges
     *   G1b-5 (the starvation timeout and the stall flag are not touched by Held).
     */
    @Test
    fun `the Held arm writes nothing, parks nowhere and never counts toward starvation`() {
        val s = code(session)
        val arm = between(s, "is AssembleResult.Held -> {", "is AssembleResult.Exhausted -> break")
        assertTrue(arm.contains("lastSuccessfulReadNanos = System.nanoTime()"))
        val armLines = arm.lines()
        val invokes = armLines.indices.filter { armLines[it].contains("onStreamStallChanged?.invoke(false)") }
        for (i in invokes) {
            val j = (i downTo 0).firstOrNull { armLines[it].contains("if (") } ?: -1
            val guard = j >= 0 && armLines[j].contains("starvationAccumulatedNs > 0") && (j + 1 until i).none { armLines[it].trim().startsWith("}") }
            assertTrue("the stall clear must be guarded by a latched-stall test, not unconditional (arm line ${i + 1})", guard)
        }
        assertTrue(arm.trimEnd().endsWith("continue\n                    }") || arm.contains("continue"))
        for (forbidden in listOf("sink.write", "framesEmitted +=", "parkNanos", "emptyReadCount++", "emptyReadCount +=", "starvationElapsedNs", "starvationAccumulatedNs +=", "onFramesDelivered", "terminate(")) {
            assertFalse("the Held arm must not contain '$forbidden'", arm.contains(forbidden))
        }
    }

    /**
     * TA1 (what tested): In the `Held` arm, inside the `if (heldNowMs - lastSnapshotMs >= 100)` block, after the
     *   boundary poll, the backstop tests `heldHost.holding` before `releaseDue(` (one && chain, the depth read
     *   only while holding) and calls `heldHost.release(null)`; the arm holds exactly one depth read, no
     *   `continue` inside the snapshot block before it, and the arm still ends in `continue`; and the engage call
     *   passes `remainingDeclared` (A's declared remaining, never negative) as its fourth argument.
     *
     * TA2 (user-observable): If the decode is too slow to fill the crossfade's hold and the buffer runs down to
     *   half a second, the held tail is played out whole and the track change stays gapless, rather than the
     *   buffer running dry or the tail being stranded.
     *
     * TA3 (semantics; STRUCTURE ONLY, a text pin proves order and presence, not behaviour): Preserves G1c shape
     *   (3), the Held-branch backstop mirroring the Starved and Phase-2 release-at-G idiom, with the 100 ms cadence
     *   keeping the JNI depth read off the per-chunk path (G1b-7). DECLARED LIMIT: a text pin; a behavioural session
     *   test is infeasible on the JVM rig because the depth is read through a `NativeUsbByteSink` cast (JNI), which
     *   a fake sink cannot satisfy (the host half is PassageHostLateSeekTest).
     */
    @Test
    fun `the Held arm releases a holding host at G inside the 100 ms snapshot block`() {
        val s = code(session)
        val armStart = idx(s, "is AssembleResult.Held -> {")
        val arm = s.substring(armStart, idx(s, "is AssembleResult.Exhausted -> break", armStart))
        val block = arm.substring(idx(arm, "if (heldNowMs - lastSnapshotMs >= 100)"))
        val poll = idx(block, "consumeBoundaryEvents()")
        val holding = idx(block, "heldHost.holding", poll)
        val due = idx(block, "heldHost.releaseDue(", holding)
        val rel = idx(block, "heldHost.release(null)", due)
        assertTrue("poll, then holding, then releaseDue, then release", poll < holding && holding < due && due < rel)
        assertEquals("one depth read in the arm", 1, Regex("""sourceDepthBytes\(\)""").findAll(arm).count())
        assertFalse("no continue before the release", block.substring(0, rel).contains("continue"))
        assertTrue("the arm still ends in continue", arm.trimEnd().endsWith("continue\n                    }"))
        val engage = between(s, "host.engage(", "\n                    }\n")
        assertTrue("remaining declared passed to engage", engage.contains("remainingDeclared,"))
        assertFalse("never the raw, possibly negative, difference", engage.contains("currentTargetFrames - framesEmitted"))
    }

    /**
     * TA1 (what tested): Phase 1's exit line reads `framesEmitted >= currentTargetFrames && sourceFullyExhausted
     *   && passageHost?.owesRelease != true`; and `PassageHost.owesRelease` is true only in RELEASE (it begins
     *   `state == PassageState.RELEASE`).
     *
     * TA2 (user-observable): When a fade is given up, the outgoing track's held last seconds are still
     *   played out before the session moves on; a track is never ended with its final second unplayed.
     *
     * TA3 (semantics; STRUCTURE ONLY, a text pin proves order and presence, not behaviour): Preserves charter.D1 (widened): "Neither phase of the pacing loop exits while the tail
     *   is held", narrowed to RELEASE by the ruling "the Phase-1 exit gate narrows to RELEASE" (in HOLD at
     *   A's end the loop goes to Phase 2 as today). Discharges G1b-5.
     */
    @Test
    fun `the Phase-1 exit is held only by a host in RELEASE`() {
        assertTrue(code(session).contains("if (framesEmitted >= currentTargetFrames && sourceFullyExhausted && passageHost?.owesRelease != true) break"))
        assertTrue(Regex("""val owesRelease: Boolean get\(\) = state == PassageState\.RELEASE &&""").containsMatchIn(code(host)))
    }

    /**
     * TA1 (what tested): Phase 2's release check sits after the drain-swap block (`_drainSwapPending.
     *   compareAndSet(true, false)`) and before the depth exit (`val depthBytes = ... sourceDepthBytes()`);
     *   it requires `holding` and `releaseDue(...)`, calls `release(null)`, resets the read clock and the
     *   starvation debt, clears the stall, and sets `emissionComplete = false` and `reenterEmission = true`
     *   then breaks (mirroring the drain-swap block's re-entry).
     *
     * TA2 (user-observable): When the next track is late in coming (the buffer has run down to half a
     *   second), the outgoing track plays out its held tail at once and the music stays continuous; the
     *   engine does not end the session with the tail unplayed or report a stall.
     *
     * TA3 (semantics; STRUCTURE ONLY, a text pin proves order and presence, not behaviour): Preserves the ruling "Phase 2's release check mirrors the drain-swap block's re-entry,
     *   placed after it. G (500 ms) exceeds Phase 2's 100 ms poll" and "a pending swap wins over G".
     *   Discharges G1b-5 (Phase 2 does not exit while a release is owed).
     */
    @Test
    fun `Phase 2 releases a late B after the drain-swap check and before the depth exit`() {
        val s = code(session)
        val swap = idx(s, "_drainSwapPending.compareAndSet(true, false)", s.lastIndexOf("var reenterEmission = false"))
        val rel = idx(s, "phase2Host.releaseDue(", swap)
        val depth = idx(s, "val depthBytes = (sink as? NativeUsbByteSink)?.sourceDepthBytes()", rel)
        assertTrue(swap < rel && rel < depth)
        val block = s.substring(idx(s, "val phase2Host = passageHost", swap), depth)
        for (must in listOf("phase2Host.holding", "phase2Host.release(null)", "lastSuccessfulReadNanos = System.nanoTime()",
            "starvationAccumulatedNs = 0", "onStreamStallChanged?.invoke(false)", "emissionComplete = false", "reenterEmission = true", "break")) {
            assertTrue("Phase 2 release block must contain '$must'", block.contains(must))
        }
    }

    /**
     * TA1 (what tested): In the `Starved` arm of Phase 1's assembly `when`, the host release block sits BEFORE the
     *   stall flag is raised, the silence is assembled and the starvation debt is counted (before
     *   `onStreamStallChanged?.invoke(true)`, `assembleSilence` and `emptyReadCount++`); its condition tests
     *   `holding` and then `releaseDue(` in one `&&` chain (so the sink's depth is read only while holding); it calls
     *   `release(null)`, resets the read clock and the starvation debt, clears the stall, and `continue`s. The
     *   block carries no `sink.write`.
     *
     * TA2 (user-observable): If the outgoing track's data stalls while the crossfade's held last seconds are
     *   waiting, those seconds are played out whole, once, as soon as the buffer is down to half a second, rather
     *   than being stranded while the buffer drains and the track is cut short or the music stalls.
     *
     * TA3 (semantics; STRUCTURE ONLY, a text pin proves order and presence, not behaviour): Preserves G1b2-6 (a
     *   starved A in HOLD releases at G; nothing is lost) and the Phase-2 late-B release it mirrors
     *   (docket 4); the zero-cost arithmetic (the depth is a JNI read, taken only when holding), G1b-7. The
     *   behaviour is proven by the assembled hand-mirror in [PassageHostAssemblerTest]. DECLARED LIMIT: a text pin.
     */
    @Test
    fun `a starved A in HOLD releases at G before the stall and silence are counted`() {
        val s = code(session)
        val armStart = idx(s, "is AssembleResult.Starved -> {")
        val arm = s.substring(armStart, idx(s, "emptyReadCount++", armStart))
        val release = idx(arm, "starvedHost.release(null)")
        val raise = idx(s, "onStreamStallChanged?.invoke(true)", armStart)
        val silence = idx(s, "assembler.assembleSilence(", armStart)
        assertTrue("release before the stall is raised and the silence is assembled", armStart + release < raise && raise < silence)
        val cond = between(arm, "if (starvedHost != null", "starvedHost.release(null)")
        assertTrue("holding tested before the depth is read", cond.indexOf("starvedHost.holding") in 0 until cond.indexOf("releaseDue("))
        assertTrue("one && chain", cond.indexOf("&&") in 0 until cond.indexOf("releaseDue(") )
        val block = arm.substring(idx(arm, "if (starvedHost != null"), arm.indexOf("onStreamStallChanged?.invoke(true)").takeIf { it >= 0 } ?: arm.length)
        for (must in listOf("lastSuccessfulReadNanos = System.nanoTime()", "starvationAccumulatedNs = 0", "onStreamStallChanged?.invoke(false)", "continue")) {
            assertTrue("Starved release block must contain '$must'", block.contains(must))
        }
        assertFalse("the release block writes nothing", block.contains("sink.write"))
        assertEquals("one depth read in the arm, inside the condition", 1, Regex("""sourceDepthBytes\(\)""").findAll(arm).count())
    }

    /**
     * TA1 (what tested): Both snapshot constructions use `snapshotTargetFrames()` and none reads
     *   `_targetFrames.get()` directly for `targetFrames =`; `snapshotTargetFrames` passes
     *   `Long.MAX_VALUE` through and subtracts only `passageHost?.snapshotTargetTerm()`; the host's term is Lf
     *   only in HOLD (zero in RELEASE, MIX and IDLE).
     *
     * TA2 (user-observable): The next track is prepared in time for the cut that now sits one fade-length
     *   before the declared end, so the crossfade begins on time and the track change is not late; and the
     *   on-screen remaining time of a track is not shortened by the hold.
     *
     * TA3 (semantics; STRUCTURE ONLY, a text pin proves order and presence, not behaviour): Preserves the ruling "the snapshot reports target - Lf_armed from engagement until the
     *   placement, keeps the Long.MAX_VALUE pin, and drops the term on RELEASE" and the unchanged wake-lock
     *   horizon (`refreshWakeLockHorizon` reads the raw `_targetFrames`).
     */
    @Test
    fun `the snapshot reports target minus Lf only in HOLD and keeps the MAX pin`() {
        val s = code(session)
        assertEquals(2, Regex("""targetFrames = snapshotTargetFrames\(\)""").findAll(s).count())
        assertEquals(0, Regex("""targetFrames = _targetFrames\.get\(\)""").findAll(s).count())
        val fn = between(s, "private fun snapshotTargetFrames()", "\n    }\n")
        assertTrue(fn.contains("Long.MAX_VALUE"))
        assertTrue(fn.contains("passageHost?.snapshotTargetTerm()"))
        assertTrue(Regex("""fun snapshotTargetTerm\(\): Long = if \(state == PassageState\.HOLD\) lfArmed\.toLong\(\) else 0L""").containsMatchIn(code(host)))
    }

    /**
     * TA1 (what tested): The pacing loop reads `passageConfig` exactly once into a local per chunk, only
     *   inside `if (passageAssembler != null)` (the float assembler); the engagement test reads
     *   `remainingDeclared`, which is `(currentTargetFrames - framesEmitted).coerceAtLeast(0L)` (Rite of the Anchored Ceiling
     *   close, B4: past the declared end, the room's decay, the host sees 0, never a negative remaining), and the same
     *   local is the one engage receives; the host is created only when `passageCfg.naturalEligible`; and
     *   the ring's depth is read only after `wantsEngagement` answers true.
     *
     * TA2 (user-observable): A slider moved during playback takes effect from the next track change, never
     *   mid-fade, and playback of a Source Matching, Bit Perfect or DSD session never evaluates any of it.
     *
     * TA3 (semantics; STRUCTURE ONLY, a text pin proves order and presence, not behaviour): Preserves arch.DSP.1(b) ("read whole once per chunk by the pacing thread") and
     *   CII-0 (every Passage branch is behind a non-null host that exists only while eligible; G2 amendment, ruled: eligible means natural OR skip). Discharges
     *   G1b-7 (the config is read once per chunk) and G1b-1.
     */
    @Test
    fun `the config is read once per chunk, behind the float assembler, and the host exists only when eligible`() {
        val s = code(session)
        assertEquals(1, Regex("""= passageConfig\b""").findAll(s).count())
        val eng = between(s, "if (passageAssembler != null) {", "val remaining = currentTargetFrames - framesEmitted")
        assertTrue(eng.contains("val passageCfg = passageConfig"))
        assertTrue("G2 ruling: the host is created on naturalEligible || skipEligible", eng.contains("host == null && (passageCfg.naturalEligible || passageCfg.skipEligible)"))
        assertTrue(eng.contains("val remainingDeclared = (currentTargetFrames - framesEmitted).coerceAtLeast(0L)"))
        assertTrue(eng.contains("host.wantsEngagement(passageCfg, remainingDeclared)"))
        assertTrue("declared before the engagement test", eng.indexOf("val remainingDeclared") < eng.indexOf("host.wantsEngagement("))
        assertEquals("the raw difference reaches the host nowhere but the clamp", 1, Regex("""currentTargetFrames - framesEmitted""").findAll(eng).count())
        assertTrue("depth read only inside the engagement test", eng.indexOf("sourceDepthBytes()") > eng.indexOf("wantsEngagement"))
        assertTrue(s.contains("val passageAssembler = assembler as? FloatPayloadAssembler"))
    }

    // ================= The assembler and the host's hot path =================

    /**
     * TA1 (what tested): In `assembleChunk`, the host's `serveRelease` precedes the source read; `drainTail`
     *   runs only on a zero read with the source exhausted; `host.process` follows the convolver; a 0 result
     *   returns `AssembleResult.Held`; every Passage statement is behind `host != null`.
     *
     * TA2 (user-observable): Off Wide the assembler is the assembler it was (G1b-1); on Wide the held tail is
     *   served before any new audio is read, so a given-up fade never drops or reorders a frame.
     *
     * TA3 (semantics; STRUCTURE ONLY, a text pin proves order and presence, not behaviour): Preserves the Regent's invariant "SM, BP and DSD must remain unaltered" (one nullable
     *   field and one null check at the packer input) and charter.C1(a) (the host sits past the chain, at the
     *   packer's input).
     */
    @Test
    fun `the assembler's Passage hooks sit at the stated sites behind one null check`() {
        val a = code(assembler)
        val body = a.substring(idx(a, "override fun assembleChunk"))
        val serve = idx(body, "host.serveRelease(")
        val read = idx(body, "source.readInterleaved(floatBuf, chunkFrames)")
        val drain = idx(body, "host.drainTail(")
        val conv = idx(body, "convolverProcessorProvider()?.process(floatBuf, actualFrames)")
        val proc = idx(body, "host.process(floatBuf, actualFrames)")
        assertTrue("serveRelease before the read", serve < read)
        assertTrue("drainTail on a zero read of an exhausted source", read < drain && body.substring(0, drain).lastIndexOf("source.isExhausted") > read)
        assertTrue("process after the chain", conv < proc)
        assertTrue(body.substring(proc).contains("AssembleResult.Held"))
        assertTrue(a.contains("internal var passageHost: PassageHost? = null"))
    }

    /**
     * TA1 (what tested): The bodies of PassageHost's per-chunk functions (`process`, `fifo`, `mixIn`,
     *   `drainTail`, `serveRelease`, `push`, `pop`) contain no allocation (`FloatArray(`, `ArrayList`,
     *   `listOf`, `copyOf`, `toList`, `arrayOf`); and PassageHost.kt and PassageMix.kt contain no `synchronized`,
     *   `Atomic`, `ReentrantLock`, `@Volatile`, `compareAndSet`, `incrementAndGet` or `getAndAdd`.
     *
     * TA2 (user-observable): The fade adds no pause, glitch or underrun on the pacing thread, even on the
     *   fastest outputs, because the hot path takes no lock and allocates nothing.
     *
     * TA3 (semantics; STRUCTURE ONLY, a text pin proves order and presence, not behaviour): Preserves arch.DSP.1(b): "No lock and no read-modify-write atomic in the hot path"
     *   and the pacing-thread ownership of the hold (tc.Th4). Discharges G1b-7. DECLARED LIMIT: a text pin.
     */
    @Test
    fun `the host's hot path takes no lock, no atomic and allocates nothing`() {
        val h = code(source("common/PassageHold.kt"))
        for (fn in listOf("fun process", "private fun fifo", "private fun mixIn", "fun drainTail", "fun serveRelease", "private fun push", "private fun pop")) {
            val start = idx(h, fn)
            val end = Regex("""\n    (private )?(fun |val |var |internal )""").find(h, start + fn.length)?.range?.first ?: h.length
            val body = h.substring(start, end)
            for (alloc in listOf("FloatArray(", "ArrayList", "listOf", "copyOf", "toList", "arrayOf", "mutableListOf")) {
                assertFalse("$fn allocates via '$alloc'", body.contains(alloc))
            }
        }
        for (src in listOf(h, code(source("common/PassageMix.kt")))) {
            for (bad in listOf("synchronized", "Atomic", "ReentrantLock", "@Volatile", "compareAndSet", "incrementAndGet", "getAndAdd")) {
                assertFalse("hot path must not contain '$bad'", src.contains(bad))
            }
        }
    }

    /**
     * TA1: the placement copies the host's planned stretch and held count into the pending transition, and the audible
     *   boundary hands both to the diagnostics publisher.
     * TA2: the exported report names the stretch of the crossfade that played.
     * TA3: STRUCTURE ONLY: the placement and boundary need an assembled engine; a text pin proves presence.
     */
    @Test
    fun `the crossfade's stretch travels from the placement to the audible boundary`() {
        val b = code(bridge)
        assertTrue(b.contains("passageStretch = armHost?.plannedStretch,"))
        assertTrue(b.contains("diagnosticsPublisher.updatePassageStretch(pending.passageStretch)"))
    }

    /**
     * TA1: the service's tempo resolver: a missing row or song returns null, the grid is returned only when the row
     *   describes the song's audio, cancellation is rethrown before any other failure is turned into null.
     * TA2: a stale or unreadable row means an ordinary crossfade, never a wrong match or a crash.
     * TA3: STRUCTURE ONLY: the resolver is built in the service's `onCreate`, which no JVM test runs.
     */
    @Test
    fun `the tempo resolver answers null for every miss and rethrows cancellation`() {
        val r = code(between(source("service/PlaybackService.kt"), "engine.tempoGridResolver = resolver@{", "HARDWARE-RG sink-transition") )
        val row = idx(r, "findBySongId(songId) ?: return@resolver null")
        val song = idx(r, "findSongById(songId) ?: return@resolver null", row)
        val check = idx(r, "row.tempoGrid.takeIf { row.describesAudioOf(song) }", song)
        val cancel = idx(r, "catch (ce: kotlinx.coroutines.CancellationException)", check)
        val rethrow = idx(r, "throw ce", cancel)
        val other = idx(r, "catch (e: Exception)", rethrow)
        assertTrue(r.substring(other).contains("null"))
    }
}
