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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Unfolded Descent, G2-B: the STRUCTURAL pins of the join's routing, for the doors a plain JVM cannot run (the engine seek, the bridge's prewarm and swap arms, the three silent-default selectors, the two
 * HOLD-permitting construction sites and the clamp at every decimator construction site). The behavioural halves live beside them: the window edits in `QueueEventBridgeJoinWindowTest`, the ticket and the crossing in
 * `DsdJoinPipelineTest` and `DsdContinuationTicketTest`, the `isForeignPrewarm` rows in `JoinPayloadFamilyTest`.
 *
 * Idiom: [com.voxmachinaaudio.player.audio.dsd.DsdDecimatorConstructionCensusSourceGrepTest] (the whole tree under app/src/main/java, comments blanked, skipped LOUDLY off-tree). Each test carries TA1, TA2, TA3 per
 * Doctrine/test_attestation_charter.md. Every extraction is guarded by a POSITIVE CONTROL on a planted copy.
 */
class JoinRoutingSourceGrepTest {

    private val mainRoot: File? by lazy { listOf(File("src/main/java"), File("app/src/main/java")).firstOrNull { it.isDirectory } }
    private val pkg = "com/voxmachinaaudio/player"

    /** Line endings normalised first: a Windows checkout holds these sources as CRLF, and every marker below is written with LF. */
    private fun stripComments(text: String): String =
        text.replace("\r\n", "\n").replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("//[^\n]*"), "")

    private fun source(relative: String): String? = mainRoot?.let { File(it, "$pkg/$relative").takeIf(File::isFile)?.readText()?.let(::stripComments) }

    private fun allMain(): List<Pair<String, String>> = mainRoot?.walkTopDown()?.filter { it.isFile && it.extension == "kt" }
        ?.map { it.relativeTo(mainRoot!!).path.replace('\\', '/').removePrefix("$pkg/") to stripComments(it.readText()) }?.toList() ?: emptyList()

    private fun skip(what: String) = println("SKIPPED LOUDLY: $what not on disk from ${System.getProperty("user.dir")}")

    /** The text from the first `{` after the first [marker], through its matching `}`; null when the marker is absent. */
    private fun block(code: String, marker: String): String? {
        val at = code.indexOf(marker)
        if (at < 0) return null
        val open = code.indexOf('{', at)
        if (open < 0) return null
        var depth = 0
        for (i in open until code.length) {
            if (code[i] == '{') depth++
            if (code[i] == '}' && --depth == 0) return code.substring(open, i + 1)
        }
        return null
    }

    private val allFamilies = listOf("FloatPayload", "IntegerPayload", "DsdPcmFloatPayload", "DsdJoinPayload", "DopPayload", "NativePayload", "ModulatedPayload")

    // TA1: PlaybackEngine.seekTo (comments stripped), after F-AUG-2 ("Restart A cold"): the cold-restart decision `queueEventBridge.seekRequiresColdRestart()` appears (1) AFTER the `pendingTransitionCount` branch and AFTER the veto, and BEFORE the
    //      first `cancelPendingSwap()` and BEFORE `activeSession?.seekTo(` (so a seek inside a commit or join window is never forwarded to a pipeline that has crossed), (2) replaces the bare `joinSwappable.cancelContinuation()` and any bare
    //      in-flight read (the decision is the bridge's ONE atomic step under the commit exclusion), (3) routes to `restartCurrentColdAt(trackRelativeFrames * 1000L / rateHz` with a `return` after it, and (4) `restartCurrentColdAt` ends by
    //      dispatching `QueueEvent.RestartCurrentAtPositionMs(positionMs)`; the queue-edit route `requestRestartCurrentCold` is wired to `restartCurrentColdAtCurrentPosition` (no backtrack), NOT `requestRegimeRebuild`. The accessor itself is
    //      `withSwapExcluded { commitInFlight, discardPending -> when { commitInFlight -> true; cancelContinuation() == false -> true; else -> { discardPending(); false } } }` (cure 6, "Withdraw inside the hold").
    //      POSITIVE CONTROL: the order check passes a planted good body and refuses planted bodies with the decision after the first cancel or after the forward.
    // TA2: a listener who seeks within the last moments of a track whose gapless successor has begun to flow (a join crossed, or an ordinary swap committing) hears the track resume at the place they chose, not a jump into the next track,
    //      the next track's head cut, or a seek that silently does nothing.
    // TA3: the Regent's ruling "Restart A cold" (11.22 item 2: the decision "commit in flight, or cancel refused" is atomic under the commit exclusion of every swappable); contract 11.10 items 5 and 11. STRUCTURAL: the engine cannot be
    //      constructed on a plain JVM; the behavioural half is `DsdReservoirReachRigTest` (the accessor on the real bridge and the real swappables).
    @Test
    fun `a seek inside a commit or join window restarts the current track cold at the requested position`() {
        val engine = source("engine/PlaybackEngine.kt") ?: run { skip("PlaybackEngine.kt"); return }
        val seek = block(engine, "fun seekTo(trackRelativeFrames: Long)") ?: error("seekTo not found")
        fun ordered(body: String): Boolean {
            val d = body.indexOf("queueEventBridge.seekRequiresColdRestart()")
            val c = body.indexOf("cancelPendingSwap()")
            val f = body.indexOf("activeSession?.seekTo(")
            return d > 0 && d < c && c < f
        }
        assertTrue("positive control: a good body passes", ordered("if (queueEventBridge.seekRequiresColdRestart()) { return }\n s?.cancelPendingSwap()\n activeSession?.seekTo(1)"))
        assertFalse("planted: decision after the cancel", ordered("s?.cancelPendingSwap()\n if (queueEventBridge.seekRequiresColdRestart()) { return }\n activeSession?.seekTo(1)"))
        assertFalse("planted: decision after the forward", ordered("s?.cancelPendingSwap()\n activeSession?.seekTo(1)\n queueEventBridge.seekRequiresColdRestart()"))
        val decision = seek.indexOf("queueEventBridge.seekRequiresColdRestart()")
        val pending = seek.indexOf("pendingTransitionCount")
        val veto = seek.indexOf("queueEventBridge.vetoLiveDsdJoinForSeek()")
        assertTrue("the decision is present", decision > 0)
        assertTrue("the real seekTo orders the decision before the cancel and the forward", ordered(seek))
        assertTrue("after the pending-transition branch", pending in 0 until decision)
        assertTrue("after the veto", veto in 0 until decision)
        assertFalse("no bare joinSwappable cancel remains", seek.contains("joinSwappable"))
        assertFalse("no bare in-flight read remains", seek.contains("isCommitInFlight") || seek.contains("anyCommitInFlight"))
        val route = seek.substring(decision, seek.indexOf("cancelPendingSwap()"))
        assertTrue("the cold restart is at the requested position", route.contains("restartCurrentColdAt(trackRelativeFrames * 1000L / rateHz"))
        assertTrue("and the route returns", Regex("""restartCurrentColdAt\([^\n]*\)\s*return""").containsMatchIn(route))
        val restart = block(engine, "fun restartCurrentColdAt(") ?: error("restartCurrentColdAt not found")
        assertTrue(restart.contains("QueueEvent.RestartCurrentAtPositionMs(positionMs)"))
        assertTrue("the queue-edit route is wired to the exact-position restart", engine.contains("requestRestartCurrentCold = { reason -> restartCurrentColdAtCurrentPosition(reason) }"))
        val atCurrent = block(engine, "fun restartCurrentColdAtCurrentPosition(") ?: error("restartCurrentColdAtCurrentPosition not found")
        assertTrue("it restarts at the audible position", atCurrent.contains("trackDeployedFrames * 1000L / rateHz") && atCurrent.contains("restartCurrentColdAt(positionMs, reason)"))
        assertFalse("with NO 500 ms backtrack", atCurrent.contains("500"))
        val rebuild = block(engine, "fun requestRegimeRebuild(") ?: error("requestRegimeRebuild not found")
        assertTrue("requestRegimeRebuild keeps its own backtrack for its other callers", rebuild.contains("- 500L"))

        val qeb = source("engine/queue/QueueEventBridge.kt") ?: run { skip("QueueEventBridge.kt"); return }
        val at = qeb.indexOf("fun seekRequiresColdRestart()")
        assertTrue("the accessor is present", at >= 0)
        val accessor = qeb.substring(at, at + 600).replace(Regex("\\s+"), " ")
        assertTrue("the accessor decides under the commit exclusion", accessor.contains("= withSwapExcluded { commitInFlight, discardPending ->"))
        assertTrue("in order: in flight, a refused cancel, then the withdrawal inside the hold (cure 6)", accessor.contains("commitInFlight -> true getActiveSwappableSource()?.cancelContinuation() == false -> true else -> { discardPending() false }"))
    }

    // TA1: PlaybackEngine.seekTo (comments stripped), F-AUG-3 ("Frame-domain restart"): inside the cold-restart route, the branch for a missing or non-positive session rate (1) no longer contains "seeking in place" anywhere in seekTo, (2) in order
    //      calls `cancelSpeculation()`, then `sessionLifecycleManager.cancelAllPendingSwaps()`, then dispatches `QueueEvent.RestartCurrentAtFrame(trackRelativeFrames)`, then returns, all before `activeSession?.seekTo(`.
    //      POSITIVE CONTROL: the order check passes a planted good body and refuses a planted branch that logs and falls through, and one that dispatches before cancelling.
    // TA2: a listener whose session rate is momentarily unknown, seeking across a crossed gapless boundary, still resumes the track they were in at the place they chose; the old frame of track A is never applied to the bytes of track B.
    // TA3: the Regent's ruling "Frame-domain restart" (11.22 item 3: the null-rate branch takes section SC16's RestartCurrentAtFrame after an explicit cancelAllPendingSwaps, never a seek in place). STRUCTURAL: the engine cannot be
    //      constructed on a plain JVM; the dispatch target (RestartCurrentAtFrame) is the SC16 door the queue tests already exercise.
    @Test
    fun `the null rate seek restarts at the frame and is never a seek in place`() {
        val engine = source("engine/PlaybackEngine.kt") ?: run { skip("PlaybackEngine.kt"); return }
        val seek = block(engine, "fun seekTo(trackRelativeFrames: Long)") ?: error("seekTo not found")
        fun frameRestart(body: String): Boolean {
            val decision = body.indexOf("seekRequiresColdRestart()")
            val cancel = body.indexOf("cancelSpeculation()", decision)
            val all = body.indexOf("cancelAllPendingSwaps()", decision)
            val dispatch = body.indexOf("QueueEvent.RestartCurrentAtFrame(trackRelativeFrames)", decision)
            val forward = body.indexOf("activeSession?.seekTo(")
            if (decision < 0 || cancel < decision || all < cancel || dispatch < all || forward < dispatch) return false
            return Regex("""RestartCurrentAtFrame\(trackRelativeFrames\)\)\s*return""").containsMatchIn(body.substring(dispatch - 20)) && !body.contains("seeking in place")
        }
        assertTrue("positive control: a good body passes", frameRestart("if (queueEventBridge.seekRequiresColdRestart()) { cancelSpeculation()\n sessionLifecycleManager.cancelAllPendingSwaps()\n dispatchQueueEvent(QueueEvent.RestartCurrentAtFrame(trackRelativeFrames))\n return }\n activeSession?.seekTo(1)"))
        assertFalse("planted: logs and falls through", frameRestart("if (queueEventBridge.seekRequiresColdRestart()) { Log.w(TAG, \"seeking in place\") }\n activeSession?.seekTo(1)"))
        assertFalse("planted: dispatches before cancelling", frameRestart("if (queueEventBridge.seekRequiresColdRestart()) { dispatchQueueEvent(QueueEvent.RestartCurrentAtFrame(trackRelativeFrames))\n return\n cancelSpeculation() sessionLifecycleManager.cancelAllPendingSwaps() }\n activeSession?.seekTo(1)"))
        assertTrue("the real seekTo restarts at the frame, in order", frameRestart(seek))
        assertFalse("no seek in place survives", seek.contains("seeking in place"))
    }

    // TA1: QueueEventBridge (comments stripped): `joinPermitted = true` appears exactly once (the DSD PREWARM lane) and `joinPermitted = false` exactly once (the IMMEDIATE-CUT lane, a T14 cut never joins); the
    //      join-form payload is built only inside `if (joinable)` and `joinable` is the conjunction of: the live host (`if (joinPermitted) getActiveDsdPcmPipeline()?.join else null`, non-null), its `key == joinKey`
    //      (a differing rate or channel count is LEGACY), `acceptsContinuation` (a HOLD already ended, or a no-successor verdict declared, is LEGACY), `floorReached` (a stub shorter than its floor is LEGACY) and
    //      `nextRegime == getActiveTransportRegime()` (a regime break is LEGACY); the immediate-cut enqueue arm for `DsdJoinPayload` returns null (fails closed to the structural cold start). A skip is a T14 cut or a cold
    //      start (both legacy by the first two facts). The build of the LEGACY form is ONE function (`buildLegacyDsdPcmPayload`), called from exactly two places: the prewarm's non-join branch and the swap arm's stage-time
    //      fallback. POSITIVE CONTROL: the conjunct check refuses a planted `joinable` that lost `acceptsContinuation`.
    // TA2: a listener who skips, taps another track, or plays a track in another DSD rate or channel count gets what they always got (a clean cut or a clean start); the seamless join happens only on the natural advance to
    //      a track of the same format.
    // TA3: contract 11.10 item 7 ("Legacy stays: a format change; a T14 cut; a skip; a regime break; A shorter than its trim plus one chunk; an HTTP B whose self-witness fails; a stage-time fallback"); the Regent's ruling
    //      "Rebind, stay seamless" (the format key is (dsdRateHz, channelCount)). STRUCTURAL: the bridge needs an Android context; the key and floor behaviours are DsdJoinPipelineTest / DsdContinuationTicketTest, the
    //      host facts `DsdReservoirReachRigTest`.
    @Test
    fun `the join form is built only on the prewarm lane for a same format live pipeline and every other case is legacy`() {
        val qeb = source("engine/queue/QueueEventBridge.kt") ?: run { skip("QueueEventBridge.kt"); return }
        assertEquals("exactly one prewarm lane permits a join", 1, Regex("""joinPermitted\s*=\s*true""").findAll(qeb).count())
        assertEquals("exactly one lane (the immediate cut) forbids it", 1, Regex("""joinPermitted\s*=\s*false""").findAll(qeb).count())
        assertTrue(qeb.contains("if (joinPermitted) getActiveDsdPcmPipeline()?.join else null"))
        val conjuncts = listOf("liveJoin != null", "liveJoin.key == joinKey", "liveJoin.acceptsContinuation", "liveJoin.floorReached", "nextRegime == getActiveTransportRegime()")
        fun joinableOf(text: String) = Regex("""val joinable =([^\n]*\n){1,7}""").find(text)?.value ?: error("joinable not found")
        fun hasAllConjuncts(joinable: String) = conjuncts.all { joinable.contains(it) }
        assertTrue("positive control: the real conjunction is complete", hasAllConjuncts(joinableOf(qeb)))
        val planted = "val joinable = liveJoin != null &&\n liveJoin.key == joinKey &&\n liveJoin.floorReached &&\n nextRegime != null && nextRegime == getActiveTransportRegime()\n\n"
        assertFalse("positive control: a joinable that lost acceptsContinuation is refused", hasAllConjuncts(joinableOf(planted)))
        for (conjunct in conjuncts) assertTrue("joinable lost the conjunct $conjunct", joinableOf(qeb).contains(conjunct))

        val builtAt = Regex("""SessionPayload\.DsdJoinPayload\(\s*reader""").find(qeb)?.range?.first ?: -1
        val ifJoinable = qeb.indexOf("if (joinable)")
        assertTrue("the join payload is built under `if (joinable)`", ifJoinable in 0 until builtAt)
        assertEquals("the join payload is built in exactly one place", 1, Regex("""SessionPayload\.DsdJoinPayload\(\s*reader""").findAll(qeb).count())

        val cutAt = qeb.indexOf("ImmediateCutSwap: DsdJoinPayload has no pipeline to cut to")
        assertTrue("the cut arm not found", cutAt > 0)
        assertTrue("the cut arm fails closed to a cold start", qeb.substring(cutAt, cutAt + 160).contains("return null"))

        val legacyCalls = Regex("""(?<![\w.])buildLegacyDsdPcmPayload\(""").findAll(qeb).count()
        assertEquals("one declaration and two callers (the prewarm non-join branch, the stage-time fallback)", 3, legacyCalls)
    }

    /** The stage-time refusal of the join arm builds the LEGACY handle and never releases to a cold start: the text of the arm is checked as a whole. */
    private fun refusalBuildsLegacy(arm: String): Boolean {
        val stageAt = arm.indexOf("liveJoin.stage(joinTicket)")
        val buildAt = arm.indexOf("buildLegacyDsdPcmPayload(")
        val stageLegacyAt = arm.indexOf("stageLegacyDsdPcm(legacy)")
        if (stageAt < 0 || buildAt < stageAt || stageLegacyAt < buildAt) return false
        val releases = Regex("""\.release\(\)""").findAll(arm).map { it.range.first }.toList()
        val guard = arm.indexOf("if (!joinRefused)")
        // The only release in the arm is behind the `!joinRefused` guard: the STALE (non-refusal) case, where nothing was staged and the payload is dropped.
        if (releases.size != 1 || guard < 0 || releases[0] < guard || releases[0] > buildAt) return false
        if (!Regex("""catch \(_: JoinStageRefused\) \{\s*refusedByJoin = true""").containsMatchIn(arm)) return false
        if (!arm.contains("joinRefused = refusedByJoin")) return false
        // A legacy build that fails (the pipeline never became ready) hands nothing to a cold start from here: it returns after logging.
        return Regex("""catch \(e: Exception\) \{[^}]*return""").containsMatchIn(arm.substring(buildAt))
    }

    // TA1: ITEM 2, the LATE STAGE IS LEGACY, as a whole-arm pin of the swap arm for `DsdJoinPayload` in QueueEventBridge (comments stripped), from `val liveJoin = getActiveDsdPcmPipeline()?.join` to
    //      `stageLegacyDsdPcm(legacy)`: the host stage (`liveJoin.stage(joinTicket)`) precedes the legacy build (`buildLegacyDsdPcmPayload(`), which precedes `stageLegacyDsdPcm(legacy)`; the arm has exactly ONE
    //      `.release()` and it is behind the `if (!joinRefused)` guard (the stale, non-refusal case), before the build; a refusal sets `refusedByJoin = true` in the `catch (_: JoinStageRefused)` and
    //      `joinRefused = refusedByJoin`; and a failed legacy build returns (no release, no cold start from this arm). POSITIVE CONTROLS on planted copies of the REAL arm: a refusal that releases instead of building,
    //      a second release, a missing `refusedByJoin = true`, a build moved before the host stage, and a missing `stageLegacyDsdPcm(legacy)` are each REFUSED by the same checker. The behaviour is
    //      `DsdReservoirReachRigTest` (`a late stage refused at the host builds the legacy handle ...`).
    // TA2: a gapless hand-over that arrives a moment too late is not lost to a gap; the next track still follows through its own filter instead of starting cold after a silence.
    // TA3: cure contract 11.11 item 2 ("A stage refused at stage time falls back to building the legacy DsdPcmFloatPayload, as item 7 says. It is never released to a cold start."); the G2-B Veritas Juris/Scrutator P1.
    @Test
    fun `a refused late stage builds the legacy handle and is never released to a cold start`() {
        val qeb = source("engine/queue/QueueEventBridge.kt") ?: run { skip("QueueEventBridge.kt"); return }
        val start = qeb.indexOf("val liveJoin = getActiveDsdPcmPipeline()?.join\n")
        val endMarker = "stageLegacyDsdPcm(legacy)"
        val end = qeb.indexOf(endMarker, start)
        assertTrue("the swap arm for the join form was not found", start > 0 && end > start)
        val arm = qeb.substring(start, end + endMarker.length)
        assertTrue("the real arm builds the legacy handle on a refusal", refusalBuildsLegacy(arm))

        assertFalse("planted: a refusal that releases", refusalBuildsLegacy(arm.replace("buildLegacyDsdPcmPayload(", "releaseInstead(").replace("stageLegacyDsdPcm(legacy)", "command.payload.release()")))
        assertFalse("planted: a second release", refusalBuildsLegacy(arm.replace("if (!joinRefused) {", "command.payload.release()\n if (!joinRefused) {")))
        assertFalse("planted: no refusal flag", refusalBuildsLegacy(arm.replace("refusedByJoin = true", "refusedByJoin = false")))
        assertFalse("planted: the build before the host stage", refusalBuildsLegacy("buildLegacyDsdPcmPayload(\n" + arm))
        assertFalse("planted: the legacy handle never staged", refusalBuildsLegacy(arm.replace("stageLegacyDsdPcm(legacy)", "")))
    }

    // TA1: F-AUG-1 ("Lock both steps"), the join arm of QueueEventBridge (comments stripped): inside the arm's `stageLocked { ... }` block, ONE `swappable.withCommitExcluded {` encloses, in order, `swappable.stageContinuation(`,
    //      `liveJoin.stage(joinTicket)` and the refusal's withdrawal `swappable.cancelContinuation(closeReader = false)`; the only cancel BEFORE the exclusion is the prior-ticket pre-cancel `swappable.cancelContinuation()`.
    //      POSITIVE CONTROL: the enclosure check refuses a planted arm whose exclusion closes before the host stage, and one with no exclusion.
    // TA2: a listener who seeks while the next track is being staged for a gapless join never hears the next track's first milliseconds and then a skipped track: the seek cannot close the incoming reader between the two stage steps.
    // TA3: the Regent's ruling "Lock both steps" (11.22 item 1). STRUCTURAL half; the behavioural half is `DsdReservoirReachRigTest` (the competing cancel placed between the steps on the real bridge) and `DsdJoinStageExclusionTest`.
    @Test
    fun `the join arm stages both steps and the withdrawal inside one commit exclusion`() {
        val qeb = source("engine/queue/QueueEventBridge.kt") ?: run { skip("QueueEventBridge.kt"); return }
        fun locked(arm: String): Boolean {
            val ex = arm.indexOf("swappable.withCommitExcluded {")
            if (ex < 0) return false
            val body = block(arm, "swappable.withCommitExcluded {") ?: return false
            val stage = body.indexOf("swappable.stageContinuation(")
            val host = body.indexOf("liveJoin.stage(joinTicket)")
            val withdraw = body.indexOf("swappable.cancelContinuation(closeReader = false)")
            return stage in 0 until host && host < withdraw
        }
        val start = qeb.indexOf("val liveJoin = getActiveDsdPcmPipeline()?.join\n")
        val end = qeb.indexOf("stageLegacyDsdPcm(legacy)", start)
        assertTrue("the join arm was not found", start > 0 && end > start)
        val arm = qeb.substring(start, end)
        assertTrue("the real arm stages both steps and the withdrawal under the exclusion", locked(arm))
        // Veritas 1 (Logis P2): the pre-cancel must REFUSE (throw) on a crossed prior ticket, on its own line, before the exclusion.
        fun preCancelRefuses(a: String): Boolean {
            val line = Regex("""if \(!swappable\.cancelContinuation\(\)\) throw JoinStageRefused\(\)""").find(a)?.range?.first ?: return false
            return line in 0 until a.indexOf("swappable.withCommitExcluded {")
        }
        assertTrue("the pre-cancel of a prior ticket precedes the exclusion", arm.indexOf("swappable.cancelContinuation()") in 0 until arm.indexOf("swappable.withCommitExcluded {"))
        assertTrue("the pre-cancel throws JoinStageRefused when the prior ticket has crossed", preCancelRefuses(arm))
        assertFalse("planted: the pre-cancel's throw deleted", preCancelRefuses(arm.replaceFirst("throw JoinStageRefused()", "")))
        assertFalse("planted: the pre-cancel's result ignored", preCancelRefuses(arm.replaceFirst("if (!swappable.cancelContinuation()) throw JoinStageRefused()", "swappable.cancelContinuation()")))
        assertFalse("planted: the refusing line moved inside the exclusion", preCancelRefuses(arm.replaceFirst("if (!swappable.cancelContinuation()) throw JoinStageRefused()", "").replaceFirst("swappable.withCommitExcluded {", "swappable.withCommitExcluded {\n if (!swappable.cancelContinuation()) throw JoinStageRefused()")))
        assertFalse("planted: the exclusion closes before the host stage", locked("swappable.withCommitExcluded { swappable.stageContinuation(x) }\n liveJoin.stage(joinTicket)\n swappable.cancelContinuation(closeReader = false)"))
        assertFalse("planted: no exclusion", locked("swappable.stageContinuation(x)\n liveJoin.stage(joinTicket)\n swappable.cancelContinuation(closeReader = false)"))
    }

    // TA1: PlaybackEngine.seekTo (comments stripped), cure 5 ("Cancel unconditionally", 11.22 item 5): in the cold-restart route (from `queueEventBridge.seekRequiresColdRestart()` to the first `cancelPendingSwap()`), `cancelSpeculation()` appears
    //      BEFORE `restartCurrentColdAt(`, and no `pendingTransitionCount` read stands between the decision and the cancel (the cancel is not gated on the count, which is still 0 in the commit window). `restartCurrentColdAt`'s own count gate
    //      (`if (queueEventBridge.pendingTransitionCount.get() > 0) cancelSpeculation()`) is left unchanged. POSITIVE CONTROL: the order check passes a planted good route and refuses planted routes that cancel after the restart, that
    //      gate the cancel on the count, and that never cancel.
    // TA2: a listener who seeks in the instant the next track's swap is committing is restarted in the track they were in, at the place they chose; a late commit can no longer move the queue onto the next track while the old one sounds.
    // TA3: the Regent's ruling "Cancel unconditionally" (11.22 item 5): the epoch bump of `cancelSpeculation()` fences a late commit callback. STRUCTURAL half (the engine cannot be constructed on a plain JVM); the behavioural half, the
    //      fence on the real bridge, is `DsdReservoirReachRigTest` (`a commit callback held in flight is fenced by the unconditional cancel ...`).
    @Test
    fun `the seek's cold restart route cancels speculation unconditionally before it restarts`() {
        val engine = source("engine/PlaybackEngine.kt") ?: run { skip("PlaybackEngine.kt"); return }
        fun route(body: String): String {
            val d = body.indexOf("seekRequiresColdRestart()")
            val end = body.indexOf("cancelPendingSwap()", d)
            return if (d < 0 || end < 0) "" else body.substring(d, end)
        }
        fun cancelsFirst(body: String): Boolean {
            val r = route(body)
            val cancel = r.indexOf("cancelSpeculation()")
            val restart = r.indexOf("restartCurrentColdAt(")
            if (cancel < 0 || restart < 0 || cancel > restart) return false
            return !r.substring(0, restart).contains("pendingTransitionCount")
        }
        val good = "if (queueEventBridge.seekRequiresColdRestart()) {\n val rateHz = 1\n if (rateHz > 0) {\n cancelSpeculation()\n restartCurrentColdAt(1L, \"r\")\n return\n }\n }\n s?.cancelPendingSwap()"
        assertTrue("positive control: a good route passes", cancelsFirst(good))
        assertFalse("planted: cancel after the restart", cancelsFirst(good.replace("cancelSpeculation()\n restartCurrentColdAt(1L, \"r\")", "restartCurrentColdAt(1L, \"r\")\n cancelSpeculation()")))
        assertFalse("planted: cancel gated on the count", cancelsFirst(good.replace("cancelSpeculation()", "if (queueEventBridge.pendingTransitionCount.get() > 0) cancelSpeculation()")))
        assertFalse("planted: no cancel", cancelsFirst(good.replace("cancelSpeculation()", "")))
        val seek = block(engine, "fun seekTo(trackRelativeFrames: Long)") ?: error("seekTo not found")
        assertTrue("the real seekTo cancels speculation unconditionally before restartCurrentColdAt", cancelsFirst(seek))
        val restart = block(engine, "fun restartCurrentColdAt(") ?: error("restartCurrentColdAt not found")
        assertTrue("restartCurrentColdAt's own count gate is unchanged", restart.contains("if (queueEventBridge.pendingTransitionCount.get() > 0) cancelSpeculation()"))
    }

    // TA1: PlaybackEngine.seekTo (comments stripped), cure 7 ("Preserve pause", 11.22 item 7): in the null-rate branch, `pendingStartPaused = sessionLifecycleManager.sessionPaused.value` is assigned AFTER the cold-restart decision and BEFORE
    //      `dispatchQueueEvent(QueueEvent.RestartCurrentAtFrame(trackRelativeFrames))`, as `restartCurrentColdAt` does. POSITIVE CONTROL: the check passes a planted good branch and refuses planted branches with the snapshot missing,
    //      after the dispatch, and taken from a constant.
    // TA2: a listener who paused the player and then seeks across a crossed gapless boundary with the session rate unknown finds the player still paused at the place they chose; the seek is not a play button.
    // TA3: the Regent's ruling "Preserve pause" (11.22 item 7: the frame-domain branch snapshots sessionPaused into pendingStartPaused, as restartCurrentColdAt does). STRUCTURAL: the engine cannot be constructed on a plain JVM; the
    //      consumer of the flag (SessionLifecycleManager at session start) is exercised by the pause-preservation tests of the rebuild path.
    @Test
    fun `the null rate seek preserves the pause state before it dispatches the frame restart`() {
        val engine = source("engine/PlaybackEngine.kt") ?: run { skip("PlaybackEngine.kt"); return }
        fun preservesPause(body: String): Boolean {
            val decision = body.indexOf("seekRequiresColdRestart()")
            if (decision < 0) return false
            val dispatch = body.indexOf("QueueEvent.RestartCurrentAtFrame(trackRelativeFrames)", decision)
            val snap = Regex("""pendingStartPaused\s*=\s*sessionLifecycleManager\.sessionPaused\.value""").find(body, decision)?.range?.first ?: -1
            return dispatch > decision && snap > decision && snap < dispatch
        }
        val good = "if (queueEventBridge.seekRequiresColdRestart()) {\n pendingStartPaused = sessionLifecycleManager.sessionPaused.value\n cancelSpeculation()\n dispatchQueueEvent(QueueEvent.RestartCurrentAtFrame(trackRelativeFrames))\n return }"
        assertTrue("positive control: a good branch passes", preservesPause(good))
        assertFalse("planted: no snapshot", preservesPause(good.replace("pendingStartPaused = sessionLifecycleManager.sessionPaused.value", "")))
        assertFalse("planted: snapshot after the dispatch", preservesPause(good.replace("pendingStartPaused = sessionLifecycleManager.sessionPaused.value\n", "").replace("return }", "pendingStartPaused = sessionLifecycleManager.sessionPaused.value\n return }")))
        assertFalse("planted: snapshot from a constant", preservesPause(good.replace("sessionLifecycleManager.sessionPaused.value", "false")))
        val seek = block(engine, "fun seekTo(trackRelativeFrames: Long)") ?: error("seekTo not found")
        assertTrue("the real seekTo snapshots the pause state before the frame restart", preservesPause(seek))
    }

    // TA1: the HOLD VERDICT's bridge points. (1) The legacy swap arms (`stageLegacyDsdPcm` and the float arm) call `declareLiveDsdNoSuccessor()` AFTER their successful `prepareSwap` stage (a legacy swap over a holding
    //      pipeline means END) and never before the stage; (2) the bridge executes `QueueCommand.EndHold` as `endLiveDsdHoldIfAwaiting()` (the live re-checked `declareEndIfAwaiting`, which yields to a staged ticket); (3) `declareLiveDsdNoSuccessor` reaches the LIVE pipeline's host
    //      (`getActiveDsdPcmPipeline()?.join?.declareNoSuccessor()`); (4) NO verdict mode survives (the coda cut it): the bridge's legacy host is built awaiting (queue mode by definition) and the cold-start host is
    //      declared by `declaredNoSuccessor = !queueMode()` (SessionCreationDispatcher). POSITIVE CONTROL: the order check refuses a planted arm that
    //      declares before staging.
    // TA2: when the next track cannot join, the held track ends whole and at once; and no decimator pipeline the engine builds forks on the transport: a queue session's host awaits, a non-queue session's is declared at build.
    // TA3: cure contract 11.11 item 1 and design (b) ("the bridge's legacy-swap arm (`prepareSwap` over a holding pipeline means END)"); design (a) and (c) as superseded by the coda (one regime, no mode).
    @Test
    fun `the verdict is declared after a legacy stage and no verdict mode survives at either build`() {
        val qeb = source("engine/queue/QueueEventBridge.kt") ?: run { skip("QueueEventBridge.kt"); return }
        val dispatcher = source("engine/session/SessionCreationDispatcher.kt") ?: run { skip("SessionCreationDispatcher.kt"); return }
        fun declaresAfterStage(text: String, stage: String): Boolean {
            val s = text.indexOf(stage)
            val d = text.indexOf("declareLiveDsdNoSuccessor()", s)
            return s >= 0 && d > s
        }
        val legacyArm = block(qeb, "fun stageLegacyDsdPcm(payload: SessionPayload.DsdPcmFloatPayload)") ?: error("stageLegacyDsdPcm not found")
        assertTrue("the legacy arm declares the verdict after its prepareSwap stage", declaresAfterStage(legacyArm, "swappable.prepareSwap("))
        assertFalse("positive control: a declare before the stage is refused", declaresAfterStage("declareLiveDsdNoSuccessor()\nswappable.prepareSwap(", "swappable.prepareSwap("))
        val endHoldArm = Regex("""is QueueCommand\.EndHold\s*->\s*endLiveDsdHoldIfAwaiting\(\)""")
        assertTrue("the EndHold command is executed as the live re-checked verdict (a primed ticket is not killed)", endHoldArm.containsMatchIn(qeb))
        assertFalse("positive control: the unconditional declaration as the EndHold arm is refused", endHoldArm.containsMatchIn("is QueueCommand.EndHold -> declareLiveDsdNoSuccessor()"))
        assertTrue(block(qeb, "private fun endLiveDsdHoldIfAwaiting()")!!.contains("getActiveDsdPcmPipeline()?.join?.declareEndIfAwaiting()"))
        assertTrue(block(qeb, "private fun declareLiveDsdNoSuccessor()")!!.contains("getActiveDsdPcmPipeline()?.join?.declareNoSuccessor()"))
        // CC1 (the coda): no verdict mode exists. The bridge is queue mode by definition, so its host is built awaiting (no declaredNoSuccessor); the cold-start fallback declares its host exactly when there is no queue.
        assertFalse("the verdict mode is cut", qeb.contains("holdVerdictMode") || qeb.contains("verdictMode") || dispatcher.contains("verdictMode") || dispatcher.contains("HoldVerdictMode"))
        assertTrue("the bridge builds its legacy host awaiting", Regex("""DsdJoinHost\(""").findAll(qeb).count() >= 1 && !Regex("""DsdJoinHost\([\s\S]{0,400}?declaredNoSuccessor""").containsMatchIn(qeb))
        assertTrue("the cold-start fallback's host is declared exactly when there is no queue", dispatcher.contains("declaredNoSuccessor = !queueMode()"))
        assertFalse("planted: declared always", dispatcher.replace("declaredNoSuccessor = !queueMode()", "declaredNoSuccessor = true").contains("declaredNoSuccessor = !queueMode()"))
    }

    // TA1: the three SILENT DEFAULTS are explicit. For each of (a) QueueEventBridge's `val outgoingGate = when (pendingPayload)`, (b) SessionCreationDispatcher's `val adoptedPayload: SessionPayload? = when (...)` and (c) the
    //      QueueEventBridge wide-conform helpers `floatSwapDsdDecimated`, `floatSwapDsdIntermediateRateHz`, `wideOrderWitnessedOf` and the channel-count `when (payload)` of the conform stage helper: the `when` block (1) contains NO
    //      `else ->`, (2) names every payload family including DsdJoinPayload, and the declared dispositions hold: outgoingGate - DsdJoinPayload shares the Float/DsdPcm arm (it commits inside the same
    //      HotSwappableResamplerSource read) and the four others are null; adoptedPayload - `is SessionPayload.DsdJoinPayload -> null` (never adopted) and Float/DsdPcm adopted; floatSwapDsdDecimated - DsdJoinPayload -> true;
    //      wideOrderWitnessedOf - DsdJoinPayload carries its own flag. POSITIVE CONTROL: the extraction finds an `else ->` in a planted block.
    // TA2: a gapless join is never played as the wrong family, never adopted by a cold start that has no pipeline for it, and its Witnessed channel-order flag reaches the readout of the track it belongs to, because no
    //      selector falls into a default that was written before the join existed.
    // TA3: the G2-B Scrutator pre-fab P1 ("the census counts 18 sites ... three have silent defaults ... each gets an explicit arm and a test; the outgoingGate selector becomes exhaustive, with no else"); contract 11.10 item 2.
    @Test
    fun `the three silent defaults are explicit and exhaustive`() {
        val plantedElse = block("val x = when (p) { is A -> 1\n else -> 2 }", "val x = when")!!
        assertTrue("positive control: an else is seen", plantedElse.contains("else ->"))
        val qeb = source("engine/queue/QueueEventBridge.kt") ?: run { skip("QueueEventBridge.kt"); return }
        val dispatcher = source("engine/session/SessionCreationDispatcher.kt") ?: run { skip("SessionCreationDispatcher.kt"); return }

        val gate = block(qeb, "val outgoingGate = when (pendingPayload)") ?: error("outgoingGate not found")
        assertFalse("outgoingGate has an else", gate.contains("else ->"))
        for (f in allFamilies) assertTrue("outgoingGate does not name $f", gate.contains("SessionPayload.$f"))
        assertTrue("the join form shares the resampler-gated arm", Regex("""DsdJoinPayload\s*->\s*getSessionResampler\(\)""").containsMatchIn(gate))
        assertTrue(Regex("""IntegerPayload,[\s\S]*ModulatedPayload\s*->\s*null""").containsMatchIn(gate))

        val adopted = block(dispatcher, "val adoptedPayload: SessionPayload? = when") ?: error("adoptedPayload not found")
        assertFalse("adoptedPayload has an else", adopted.contains("else ->"))
        for (f in allFamilies) assertTrue("adoptedPayload does not name $f", adopted.contains("SessionPayload.$f"))
        assertTrue(Regex("""is SessionPayload\.DsdJoinPayload\s*->\s*null""").containsMatchIn(adopted))
        assertTrue(Regex("""is SessionPayload\.FloatPayload\s*->\s*claimed""").containsMatchIn(adopted))
        assertTrue(Regex("""is SessionPayload\.DsdPcmFloatPayload\s*->\s*claimed""").containsMatchIn(adopted))

        val helpers = mapOf(
            "private fun floatSwapDsdDecimated(payload: SessionPayload): Boolean? = when (payload)" to "DsdJoinPayload -> true",
            "private fun floatSwapDsdIntermediateRateHz(payload: SessionPayload): Int? = when (payload)" to "is SessionPayload.DsdJoinPayload -> payload.format.sampleRateHz",
            "private fun wideOrderWitnessedOf(payload: SessionPayload): Boolean = when (payload)" to "is SessionPayload.DsdJoinPayload -> payload.dsdiffChannelOrderWitnessed",
        )
        for ((header, disposition) in helpers) {
            val body = block(qeb, header) ?: error("$header not found")
            assertFalse("$header has an else", body.contains("else ->"))
            assertTrue("$header lost: $disposition", body.contains(disposition))
            for (f in allFamilies) assertTrue("$header does not name $f", body.contains("SessionPayload.$f") || body.contains(f))
        }
        val channels = block(qeb, "val channels = when (payload)") ?: error("the conform channel-count when not found")
        assertFalse("the conform channel-count selector has an else", channels.contains("else ->"))
        assertTrue(channels.contains("is SessionPayload.DsdJoinPayload -> payload.format.channelCount"))
        for (f in allFamilies) assertTrue("the conform channel-count selector does not name $f", channels.contains(f))
    }

    // TA1: HOLD permission by construction. `holdPermitted = true` appears in main sources at EXACTLY two places, both engine DSD-to-PCM producer builds (SessionCreationDispatcher's cold-start fallback arm and
    //      QueueEventBridge's DSD prewarm builder); it appears in NEITHER LoudnessMeasurementDecoder nor any heretical file; the loudness decoder's and the heretical factory's `DsdToPcmSource(` calls name no
    //      `holdPermitted`. POSITIVE CONTROL: the census counts a planted occurrence.
    // TA2: the measurement of a track's loudness and the processing-active session read a DSD file to its end and stop, as before; only the engine's gapless producer can wait at a track's end for a successor.
    // TA3: contract 11.10 item 4 ("Only the engine BufferedDsdPcmPipeline producer may host a HOLD-capable source. The heretical twin and the loudness lane never enter HOLD, by construction and by test").
    @Test
    fun `hold is permitted at exactly the two engine producer builds`() {
        val hold = Regex("""holdPermitted\s*=\s*true""")
        assertEquals(1, hold.findAll("DsdToPcmSource(a, holdPermitted = true)").count())
        val sites = allMain().filter { (_, code) -> hold.containsMatchIn(code) }.map { (path, code) -> path to hold.findAll(code).count() }.toMap()
        if (mainRoot == null) { skip("app/src/main/java"); return }
        assertEquals(mapOf("engine/session/SessionCreationDispatcher.kt" to 1, "engine/queue/QueueEventBridge.kt" to 1), sites)
        val loudness = source("data/loudness/LoudnessMeasurementDecoder.kt")!!
        val factory = source("heretical/session/HereticalSessionFactory.kt")!!
        for ((name, code) in listOf("LoudnessMeasurementDecoder" to loudness, "HereticalSessionFactory" to factory)) {
            val call = Regex("""DsdToPcmSource\(([^)]*\)[^)]*)\)""").find(code)?.value ?: block(code, "DsdToPcmSource(")
            assertNotNull("$name: the construction was not found", call)
            assertFalse("$name must not name a hold", call!!.contains("holdPermitted"))
        }
    }

    // TA1: the CLAMP at every decimator construction site ("Decimator path now"). Each of the four production `DsdToPcmSource(` sites (SessionCreationDispatcher, QueueEventBridge, LoudnessMeasurementDecoder, heretical
    //      HereticalSessionFactory) is fed a reader that passed through `clampedAtDeclaredSamples(` BEFORE it reaches the decimator: the text of the file before the construction contains the call within 3000 characters (the
    //      loudness and heretical sites name it as the constructor argument); and the clamp is never applied on a native-DSD or DoP file (DsdNativeTransport*, DopPacker*, DopPayloadAssembler*, NativeDopPacking*: the
    //      bit-perfect paths are untouched). The clamp's argument is the container's declared `sampleCountPerChannel` at each site.
    // TA2: no listener hears the DSF block padding as a thump at the end of a track, whichever way the track reached the decimator (a cold start, a prewarm, a processing-active session) and the loudness measurement of a track does
    //      not count the padding in its true peak; and a bit-perfect listener's bytes are exactly the file's.
    // TA3: the Regent's ruling "Decimator path now" (each stream fed to a decimator is clamped at floor(S/8) bytes per channel; the DoP and native-DSD paths are UNTOUCHED); contract 11.10 item 1 ("wrapped at every decimator
    //      construction site (engine cold start, engine prewarm, heretical, loudness)"); the Errant's G2-A counter-case.
    @Test
    fun `every decimator construction site is clamped and the bit perfect paths are not`() {
        if (mainRoot == null) { skip("app/src/main/java"); return }
        val sites = listOf(
            "engine/session/SessionCreationDispatcher.kt", "engine/queue/QueueEventBridge.kt",
            "data/loudness/LoudnessMeasurementDecoder.kt", "heretical/session/HereticalSessionFactory.kt",
        )
        for (path in sites) {
            val code = source(path)!!
            val construct = Regex("""(?<![\w])DsdToPcmSource\(""").find(code) ?: error("$path: no construction")
            if (path == "engine/queue/QueueEventBridge.kt") {
                // G2-B: the bridge builds the decimator in ONE place, buildLegacyDsdPcmPayload, over a reader that is ALREADY clamped and canonicalised
                // by the prewarm builder; the clamp sits in that builder, ahead of canonicalDsdReader, and every caller hands the builder that reader.
                assertEquals("$path: exactly one construction", 1, Regex("""(?<![\w])DsdToPcmSource\(""").findAll(code).count())
                val clampAt = Regex("""clampedAtDeclaredSamples\(\s*[\w.]+,\s*[\w.]*sampleCountPerChannel""").find(code)?.range?.first ?: -1
                val canonAt = code.indexOf("canonicalDsdReader(")
                assertTrue("$path: the clamp is the canonicaliser's argument in the prewarm builder", canonAt >= 0 && clampAt in canonAt..(canonAt + 300))
                val callers = Regex("""buildLegacyDsdPcmPayload\(\s*reader = (\w+(?:\.\w+)?),""").findAll(code).map { it.groupValues[1] }.toList()
                assertEquals("$path: both callers hand the builder the canonicalised reader", listOf("canonicalByteSource", "pendingPayload.reader"), callers.sorted())
                continue
            }
            val before = code.substring(maxOf(0, construct.range.first - 3000), construct.range.first + 400)
            val clamp = Regex("""clampedAtDeclaredSamples\(\s*[\w.]+,\s*[\w.]*sampleCountPerChannel""").find(before)
            assertNotNull("$path: the reader is not clamped at the declared sample count before the decimator", clamp)
        }
        for ((path, code) in allMain()) {
            val name = path.substringAfterLast('/')
            if (listOf("DsdNativeTransport", "DopPacker", "DopPayloadAssembler", "NativeDopPacking").any { name.startsWith(it) }) {
                assertFalse("$path (a bit-perfect path) must not clamp", code.contains("clampedAtDeclaredSamples") || code.contains("ClampedDsdByteReader"))
            }
        }
        val users = allMain().filter { (_, code) -> code.contains("clampedAtDeclaredSamples(") }.map { it.first }.filterNot { it.endsWith("ClampedDsdByteReader.kt") }.sorted()
        assertEquals(sites.sorted(), users)
    }
}
