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
 * Rite of the Unfolded Descent, G2-B cure contract item 1 / design (a) and (d): the STRUCTURAL pin of the pacing loop's tolerance of the drain-length silence of a held DSD source on a reservoir transport. The
 * reservoir strategy of `PacedStreamingSession.start` needs the native sink (JNI) and cannot run on a plain JVM; what the JVM can prove is the ORDER and the ABSENCE in the text of the loop: the Starved arm leaves
 * emission for Phase 2 BEFORE it lights the stall flag and BEFORE the starvation fuse is read, and Phase 2 contains neither the fuse nor `onStreamStallChanged?.invoke(true)`. The behaviours that feed it are proved
 * elsewhere on the JVM: the producer holds past its own 5 s fuse (`DsdReservoirHoldTest`), the host's `isAwaitingVerdict` is live (`DsdReservoirReachRigTest`). The reservoir-strategy run itself, and an inline-session
 * run, are owed to the device (G8): the real session cannot be given a 1 kHz DSD-to-PCM spec on a plain JVM. Comments are stripped; skipped LOUDLY off-tree.
 * Each test carries TA1, TA2, TA3 per Doctrine/test_attestation_charter.md.
 */
class HeldVerdictSourceGrepTest {

    private fun session(): String? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            val f = File(dir, "app/src/main/java/com/voxmachinaaudio/player/engine/session/PacedStreamingSession.kt")
            if (f.isFile) return f.readText().replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("//[^\n]*"), "")
            dir = dir?.parentFile
        }
        println("SKIPPED LOUDLY: PacedStreamingSession.kt not on disk")
        return null
    }

    /** Phase 1's held-verdict exit precedes the stall flag and the fuse; one text, so a planted reorder is refused by the same function. */
    private fun starvedArmOrdered(text: String): Boolean {
        val held = text.indexOf("heldJoin.isAwaitingVerdict")
        val exit = text.indexOf("heldVerdictWait = true", held)
        val brk = text.indexOf("break", exit)
        val stall = text.indexOf("onStreamStallChanged?.invoke(true)", held)
        val fuse = text.indexOf("starvationTimeoutNsFor(", held)
        return held >= 0 && exit > held && brk > exit && stall > brk && fuse > brk
    }

    /** The Starved arm waits for the verdict UNCONDITIONALLY: no regime fork (`isReservoirStrategy`) and no session-side END between the held test and the exit (the coda cut the inline arm: INLINE is inert). */
    private fun starvedArmWaitsUnconditionally(text: String): Boolean {
        val held = text.indexOf("heldJoin.isAwaitingVerdict")
        if (held < 0) return false
        val exit = text.indexOf("heldVerdictWait = true", held)
        val brk = text.indexOf("break", exit)
        if (exit < 0 || brk < 0) return false
        val arm = text.substring(held, brk)
        return !arm.contains("isReservoirStrategy") && !arm.contains("declareEndIfAwaiting") && !arm.contains("declareNoSuccessor")
    }

    private fun phase2(text: String): String? {
        val a = text.indexOf("var reenterEmission = false")
        val b = text.indexOf("if (!reenterEmission) break", a)
        return if (a >= 0 && b > a) text.substring(a, b) else null
    }

    // TA1: in the Starved arm of Phase 1 (comments stripped), the held-source test `heldJoin.isAwaitingVerdict` is followed by `heldVerdictWait = true` and a `break` (the exit into Phase 2), and ONLY AFTER that
    //      break do `onStreamStallChanged?.invoke(true)` (the stall flag) and `starvationTimeoutNsFor(` (the fuse) appear; the arm waits unconditionally (the coda cut the inline arm: INLINE is inert; the session never declares the end from here); the glow is suppressed only by `holdResolving`. POSITIVE CONTROL: the same checker refuses planted texts with the stall flag before the exit, with the fuse before it, and with no break.
    // TA2: a listener whose next track is still being prepared, on a deep-buffer DAC, never sees a false "stalled" glow and never hears playback end with a "decoder starvation" error during the wait.
    // TA3: cure contract 11.11 design (a) ("a drained, unresolved HOLD makes Phase 1 exit into Phase 2, which waits unfused") and the Antecessor note ("A source held in Phase 1 would trip the 5 s starvation fuse and
    //      light a false stall glow, so the wait must not live there").
    @Test
    fun `a held source leaves emission before the stall flag and the fuse`() {
        val text = session() ?: return
        assertTrue("the real Starved arm is ordered", starvedArmOrdered(text))
        val held = text.indexOf("heldJoin.isAwaitingVerdict")
        assertTrue("the Starved arm waits unconditionally (one regime)", starvedArmWaitsUnconditionally(text))
        assertFalse("planted: the cut inline arm", starvedArmWaitsUnconditionally("heldJoin.isAwaitingVerdict) { if (isReservoirStrategy) { heldVerdictWait = true break } heldJoin.declareEndIfAwaiting() }"))
        assertFalse("planted: a session-side END before the exit", starvedArmWaitsUnconditionally("heldJoin.isAwaitingVerdict) { heldJoin.declareNoSuccessor() heldVerdictWait = true break }"))
        assertTrue("the glow is suppressed only while the hold is resolving", text.contains("if (!holdResolving) onStreamStallChanged?.invoke(true)"))
        assertFalse("planted: stall flag before the exit", starvedArmOrdered("onStreamStallChanged?.invoke(true) heldJoin.isAwaitingVerdict heldVerdictWait = true break"))
        assertFalse("planted: fuse before the exit", starvedArmOrdered("heldJoin.isAwaitingVerdict starvationTimeoutNsFor( heldVerdictWait = true break onStreamStallChanged?.invoke(true)"))
        assertFalse("planted: no break", starvedArmOrdered("heldJoin.isAwaitingVerdict heldVerdictWait = true onStreamStallChanged?.invoke(true) starvationTimeoutNsFor("))
    }

    // TA1: Phase 2 (from `var reenterEmission = false` to `if (!reenterEmission) break`, comments stripped) contains NO `starvationTimeoutNsFor(` and no `onStreamStallChanged?.invoke(true)`: the wait is unfused and
    //      lights no glow; it DERIVES the wake each iteration (`heldVerdictWait && ... isAwaitingVerdict != true` sets `_drainSwapPending`), parks 10 ms while held, and at an empty reservoir with the hold still awaiting it
    //      self-declares the end (`heldSourceJoin?.invoke()?.declareEndIfAwaiting()`, the atomic END) rather than exiting with A's owed tail unemitted; `heldVerdictWait = true` is set in exactly one place. POSITIVE CONTROL: the extraction sees a fuse in a
    //      planted Phase 2.
    // TA2: the end of a track on a deep-buffer DAC is never cut: either the next track joins, or the held track's last frames are emitted before playback moves on.
    // TA3: cure contract 11.11 design (a) END ("A's owed tail is emitted on re-entry, and nothing is cut") and the Phase 2 backstop; the Regent's "Any content cut-off is a no-go".
    @Test
    fun `the drain wait is unfused derives its wake and never exits with the tail unemitted`() {
        val text = session() ?: return
        val p2 = phase2(text) ?: error("Phase 2 not found")
        assertFalse(p2.contains("starvationTimeoutNsFor("))
        assertFalse(p2.contains("onStreamStallChanged?.invoke(true)"))
        assertTrue(p2.contains("heldVerdictWait && heldSourceJoin?.invoke()?.isAwaitingVerdict != true"))
        assertTrue(p2.contains("_drainSwapPending.set(true)"))
        assertTrue(p2.contains("if (heldVerdictWait) 10_000_000L else 100_000_000L"))
        assertTrue(p2.contains("heldSourceJoin?.invoke()?.declareEndIfAwaiting()"))
        assertFalse("no bare verdict in Phase 2", p2.contains("declareNoSuccessor()"))
        val planted = phase2("var reenterEmission = false\n starvationTimeoutNsFor(x)\n if (!reenterEmission) break")!!
        assertTrue("positive control: a fuse in Phase 2 is seen", planted.contains("starvationTimeoutNsFor("))
        assertEquals(1, Regex("""heldVerdictWait = true""").findAll(text).count())
    }

    /** The depth exit of Phase 2, whitespace squashed: a `heldVerdictWait` block that declares the end of an overdue awaiting host and CONTINUES, BEFORE the one `phase2ExitReason = "depth"` break. */
    private fun depthExitContinuesWhileHeld(phase2Text: String): Boolean {
        val t = phase2Text.replace(Regex("\\s+"), " ")
        val d = t.indexOf("if (depthBytes <= nominalPacketBytes) {")
        if (d < 0) return false
        val held = t.indexOf("if (heldVerdictWait) {", d)
        val declare = t.indexOf("heldSourceJoin?.invoke()?.declareEndIfAwaiting()", held)
        val cont = t.indexOf("continue }", declare)
        val exit = t.indexOf("phase2ExitReason = \"depth\" break }", cont)
        val earlierExit = t.indexOf("phase2ExitReason = \"depth\"", d)
        return held > d && declare > held && cont > declare && exit > cont && earlierExit == exit
    }

    // TA1: the depth exit of Phase 2 (`if (depthBytes <= nominalPacketBytes) {`, comments stripped, whitespace squashed) holds an `if (heldVerdictWait) {` block that declares the end of an overdue awaiting host
    //      (`heldSourceJoin?.invoke()?.declareEndIfAwaiting()`) and then `continue`s - for the WHOLE wait, on either verdict state (awaiting or already landed), so the derived wake re-enters emission - and the ONLY `phase2ExitReason = "depth"`
    //      `break` follows that block (a Phase 2 with no held verdict still takes the depth exit). POSITIVE CONTROLS, the same checker refuses planted texts: the OLD exit (declare only `if (overdue != null) { ...; continue }`,
    //      the exit reached by a landed verdict), a block with no `continue`, a `continue` placed after the exit, and a depth exit with the block alone and no exit at all (a held-or-not Phase 2 that never ends).
    // TA2: on a deep-buffer DAC the end of a track whose next track has just been staged is never cut: the session does not leave the wait between the verdict landing and the re-entry into emission.
    // TA3: 11.12 item 3 (Logis F1, the cut-off): "At the Phase 2 depth-exit, while heldVerdictWait holds, continue, so the derived wake fires"; the Regent's "Any content cut-off is a no-go".
    @Test
    fun `the depth exit continues for the whole held wait and a plain drain still exits`() {
        val text = session() ?: return
        val p2 = phase2(text) ?: error("Phase 2 not found")
        assertTrue("the real depth exit continues while held", depthExitContinuesWhileHeld(p2))
        val old = "if (depthBytes <= nominalPacketBytes) { val overdue = if (heldVerdictWait) heldSourceJoin?.invoke()?.takeIf { it.isAwaitingVerdict } else null if (overdue != null) { heldSourceJoin?.invoke()?.declareEndIfAwaiting() continue } phase2ExitReason = \"depth\" break }"
        assertFalse("planted: the old exit (a landed verdict exits)", depthExitContinuesWhileHeld(old))
        val noContinue = "if (depthBytes <= nominalPacketBytes) { if (heldVerdictWait) { val overdue = x heldSourceJoin?.invoke()?.declareEndIfAwaiting() } phase2ExitReason = \"depth\" break }"
        assertFalse("planted: no continue", depthExitContinuesWhileHeld(noContinue))
        val afterExit = "if (depthBytes <= nominalPacketBytes) { phase2ExitReason = \"depth\" break } if (heldVerdictWait) { heldSourceJoin?.invoke()?.declareEndIfAwaiting() continue }"
        assertFalse("planted: continue after the exit", depthExitContinuesWhileHeld(afterExit))
        val noExit = "if (depthBytes <= nominalPacketBytes) { if (heldVerdictWait) { heldSourceJoin?.invoke()?.declareEndIfAwaiting() continue } }"
        assertFalse("planted: no exit for a plain drain", depthExitContinuesWhileHeld(noExit))
        val oldVerb = "if (depthBytes <= nominalPacketBytes) { if (heldVerdictWait) { heldSourceJoin?.invoke()?.declareNoSuccessor() continue } phase2ExitReason = \"depth\" break }"
        assertFalse("planted: the old bare verdict at the backstop", depthExitContinuesWhileHeld(oldVerb))
        assertEquals("one depth exit", 1, Regex("""phase2ExitReason = "depth"""").findAll(text).count())
    }

    // TA1: the Starved arm of Phase 1 (from `val heldJoin = heldSourceJoin?.invoke()` to the stall flag, comments stripped) derives `val holdResolving = heldJoin?.isResolving == true` from the HOST's one fact, and
    //      reads neither the host's source nor a hold flag itself (`.source`, `isHolding`): the host owns what "resolving" means (a cross or an END pending until the first frames are written). POSITIVE CONTROL: the
    //      checker refuses the pre-cure text (`heldJoin.source.isHolding && !heldJoin.isAwaitingVerdict`), a literal, and a text with no derivation.
    // TA2: a deep-buffer DAC's player lights no false "stalled" glow in the milliseconds around a verdict, and the glow stays honest after it.
    // TA3: 11.12 item 6 (Juris P2-3: holdResolving covers cross-pending and END-pending until the first frames, via a host fact); the host unit test is `DsdJoinLastCureTest`.
    @Test
    fun `the starved arm reads the hosts resolving fact and not the source`() {
        val text = session() ?: return
        val a = text.indexOf("val heldJoin = heldSourceJoin?.invoke()")
        val b = text.indexOf("onStreamStallChanged?.invoke(true)", a)
        assertTrue(a >= 0 && b > a)
        val arm = text.substring(a, b)
        fun derived(t: String) = t.replace(Regex("\\s+"), " ").contains("val holdResolving = heldJoin?.isResolving == true") &&
            !t.contains(".source") && !t.contains("isHolding")
        assertTrue("the real arm derives it from the host fact", derived(arm))
        assertFalse("planted: the pre-cure derivation", derived("val holdResolving = heldJoin != null && heldJoin.source.isHolding && !heldJoin.isAwaitingVerdict"))
        assertFalse("planted: a literal", derived("val holdResolving = false"))
        assertFalse("planted: derivation plus a source read", derived("val holdResolving = heldJoin?.isResolving == true && heldJoin.source != null"))
        assertTrue("the stall flag is suppressed only by it", text.contains("if (!holdResolving) onStreamStallChanged?.invoke(true)"))
    }

    private fun lifecycle(): String? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            val f = File(dir, "app/src/main/java/com/voxmachinaaudio/player/engine/session/SessionLifecycleManager.kt")
            if (f.isFile) return f.readText().replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("//[^\n]*"), "")
            dir = dir?.parentFile
        }
        println("SKIPPED LOUDLY: SessionLifecycleManager.kt not on disk")
        return null
    }

    private fun squash(s: String) = s.replace(Regex("\\s+"), " ")

    /** The text of `executeStartSession` (from its `fun` to the next member `fun` at the class indent), whitespace squashed. */
    private fun startSessionBody(text: String): String? {
        val a = text.indexOf("fun executeStartSession(")
        if (a < 0) return null
        val b = text.indexOf("\n    fun ", a + 10).let { if (it < 0) text.length else it }
        return squash(text.substring(a, b))
    }

    /** True when the body binds the pacing session's held-source getter to the LIVE pipeline's join (a getter, not a captured host). */
    private fun heldGetterIsLive(body: String): Boolean =
        body.contains("pacedSession?.heldSourceJoin = { activeDsdPcmPipeline?.join }")

    /** True when the PacingUpdate's `holdAwaitingVerdict` is derived from the live host's `isAwaitingVerdict` (never a literal or a latch). */
    private fun awaitingIsDerived(text: String): Boolean =
        squash(text).contains("holdAwaitingVerdict = activeDsdPcmPipeline?.join?.isAwaitingVerdict == true")

    // TA1: in `executeStartSession` of SessionLifecycleManager (comments stripped, whitespace squashed) the PacedStreamingSession's `heldSourceJoin` is assigned the lambda `{ activeDsdPcmPipeline?.join }`: a GETTER
    //      over the live decimator pipeline, evaluated at each read, so a legacy commit that installs another pipeline is followed. POSITIVE CONTROL: the same checker refuses a planted capture of the host in a local
    //      (`val j = activeDsdPcmPipeline?.join` then `{ j }`), a planted null getter, and a planted assignment that lies outside the function.
    // TA2: a listener whose next track is not yet decided, on a deep-buffer DAC, is not left with a session that waits on a pipeline already replaced (a wait nothing can end) or that never waits (a cut-off end).
    // TA3: the Scrutator's P1-A of the second sitting (11.12): the host getter at the session start is a pinned wire; cure contract 11.11 design (a) (the pacing loop reads the LIVE join host).
    @Test
    fun `the pacing session reads the held join through a live getter`() {
        val text = lifecycle() ?: return
        val body = startSessionBody(text) ?: error("executeStartSession not found")
        assertTrue("the real getter is live", heldGetterIsLive(body))
        assertEquals("one assignment of the getter in the whole file", 1, Regex("""heldSourceJoin\s*=""").findAll(text).count())
        assertFalse("planted: the host captured in a local", heldGetterIsLive(squash("val j = activeDsdPcmPipeline?.join pacedSession?.heldSourceJoin = { j }")))
        assertFalse("planted: a null getter", heldGetterIsLive(squash("pacedSession?.heldSourceJoin = { null }")))
        val outside = "fun other() { pacedSession?.heldSourceJoin = { activeDsdPcmPipeline?.join } }\n    fun executeStartSession(x: String?) { }\n    fun next() { }"
        assertFalse("planted: the assignment outside executeStartSession", heldGetterIsLive(startSessionBody(outside)!!))
    }

    // TA1: the PacingUpdate dispatched by the lifecycle manager (comments stripped, whitespace squashed) carries `holdAwaitingVerdict = activeDsdPcmPipeline?.join?.isAwaitingVerdict == true`: the live host's derived
    //      fact, read at each tick. POSITIVE CONTROL: the checker refuses a planted literal `false`, a planted latched field, and a planted derivation from the staged-ticket slot alone.
    // TA2: when the next track never arrives, the end of the held track is still raised on time by the coordinator, so the last seconds of a track on a deep-buffer DAC are never cut off; and a prepared next track is not
    //      declared absent behind the listener's back.
    // TA3: the Scrutator's P1-A of the second sitting (11.12): the derivation of `holdAwaitingVerdict`; cure contract 11.11 design (b) (the derived END from the coordinator's pacing tick) and the Antecessor's
    //      "derived deadline in the publishPassageConfig mould" (derive per tick, never latch).
    @Test
    fun `the pacing update derives the awaited verdict from the live host`() {
        val text = lifecycle() ?: return
        assertTrue("the real derivation is live", awaitingIsDerived(text))
        assertEquals("one PacingUpdate carries the field", 1, Regex("""holdAwaitingVerdict\s*=""").findAll(text).count())
        assertFalse("planted: a literal", awaitingIsDerived("holdAwaitingVerdict = false"))
        assertFalse("planted: a latched field", awaitingIsDerived("holdAwaitingVerdict = latchedAwaiting"))
        assertFalse("planted: the staged slot alone", awaitingIsDerived("holdAwaitingVerdict = activeDsdPcmPipeline?.join?.staged() == null"))
    }
}
