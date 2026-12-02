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
 * Rite of the Unfolded Descent, G2-B CODA (contract 11.15): the STRUCTURAL pins for what a plain JVM cannot run (the engine seek, the bridge's prewarm, the session-creation host build) and for the ABSENCE of cut
 * machinery, where a grep is the honest proof. The behavioural halves are `DsdJoinCodaTest`, `DsdReservoirHoldTest` and `DsdJoinLastCureTest`. Idiom: [JoinRoutingSourceGrepTest] (the whole tree under app/src/main/java,
 * comments blanked, skipped LOUDLY off-tree). Each test carries TA1, TA2, TA3 per Doctrine/test_attestation_charter.md. Every extraction is guarded by a POSITIVE CONTROL on a planted copy.
 */
class JoinCodaSourceGrepTest {

    private val mainRoot: File? by lazy { listOf(File("src/main/java"), File("app/src/main/java")).firstOrNull { it.isDirectory } }
    private val pkg = "com/voxmachinaaudio/player"

    private fun stripComments(text: String): String =
        text.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("//[^\n]*"), "")

    private fun source(relative: String): String? = mainRoot?.let { File(it, "$pkg/$relative").takeIf(File::isFile)?.readText()?.let(::stripComments) }

    private fun allMain(): List<Pair<String, String>> = mainRoot?.walkTopDown()?.filter { it.isFile && it.extension == "kt" }
        ?.map { it.relativeTo(mainRoot!!).path.replace('\\', '/').removePrefix("$pkg/") to stripComments(it.readText()) }?.toList() ?: emptyList()

    private fun skip(what: String) = println("SKIPPED LOUDLY: $what not on disk from ${System.getProperty("user.dir")}")

    private fun squash(s: String) = s.replace(Regex("\\s+"), " ")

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

    /** In a `seekTo` body: the veto precedes the consumer-side cancel, which precedes the forward to the session. */
    private fun vetoPrecedesCancel(body: String): Boolean {
        val veto = body.indexOf("queueEventBridge.vetoLiveDsdJoinForSeek()")
        val cancel = body.indexOf("queueEventBridge.seekRequiresColdRestart()")
        val forward = body.indexOf("activeSession?.seekTo(")
        return veto >= 0 && cancel > veto && forward > cancel && body.indexOf("vetoLiveDsdJoinForSeek", veto + 30) < 0 &&
            body.contains("val vetoStamp = queueEventBridge.vetoLiveDsdJoinForSeek()") && squash(body.substring(forward)).startsWith("activeSession?.seekTo(trackOffsetFrames + trackRelativeFrames, vetoStamp)")
    }

    // TA1: PlaybackEngine.seekTo (comments stripped): the seek veto `queueEventBridge.vetoLiveDsdJoinForSeek()` appears exactly once, BEFORE `queueEventBridge.seekRequiresColdRestart()` and so before `activeSession?.seekTo(` - the veto goes
    //      up before the cancel and before the seek reaches the producer, so no ticket staged in the window can cross; and the bridge's `vetoLiveDsdJoinForSeek` reaches the LIVE pipeline's host
    //      (`getActiveDsdPcmPipeline()?.join?.vetoForSeek()`). POSITIVE CONTROL: the order check refuses planted bodies with the veto after the cancel, after the forward, and absent.
    // TA2: a seek tapped while the next track is being staged never lets the next track in behind the seek.
    // TA3: coda contract 11.15 item 3 (CC2: "seekTo raises a no-successor veto on the live host"); the behavioural half is DsdJoinCodaTest.
    @Test
    fun `the engine seek raises the veto before it cancels the continuation and before it reaches the producer`() {
        val engine = source("engine/PlaybackEngine.kt") ?: run { skip("PlaybackEngine.kt"); return }
        val body = block(engine, "fun seekTo(trackRelativeFrames: Long)") ?: error("PlaybackEngine.seekTo not found")
        assertTrue("the real seekTo raises the veto first", vetoPrecedesCancel(body))
        val good = "val vetoStamp = queueEventBridge.vetoLiveDsdJoinForSeek() queueEventBridge.seekRequiresColdRestart() activeSession?.seekTo(trackOffsetFrames + trackRelativeFrames, vetoStamp)"
        assertTrue("positive control: the planted good body passes", vetoPrecedesCancel(good))
        assertFalse("planted: the stamp dropped from the forward", vetoPrecedesCancel(good.replace(", vetoStamp)", ")")))
        assertFalse("planted: the stamp not taken from the veto", vetoPrecedesCancel(good.replace("val vetoStamp = ", "val vetoStamp = 0L // ")))
        assertFalse("planted: veto after the cancel", vetoPrecedesCancel("queueEventBridge.seekRequiresColdRestart() val vetoStamp = queueEventBridge.vetoLiveDsdJoinForSeek() activeSession?.seekTo(trackOffsetFrames + trackRelativeFrames, vetoStamp)"))
        assertFalse("planted: veto after the forward", vetoPrecedesCancel("queueEventBridge.seekRequiresColdRestart() activeSession?.seekTo(trackOffsetFrames + trackRelativeFrames, vetoStamp) val vetoStamp = queueEventBridge.vetoLiveDsdJoinForSeek()"))
        assertFalse("planted: no veto", vetoPrecedesCancel("queueEventBridge.seekRequiresColdRestart() activeSession?.seekTo("))
        val qeb = source("engine/queue/QueueEventBridge.kt") ?: run { skip("QueueEventBridge.kt"); return }
        val at = qeb.indexOf("fun vetoLiveDsdJoinForSeek()")
        assertTrue("vetoLiveDsdJoinForSeek not found", at >= 0)
        assertTrue("returns the stamp, 0 with no host", squash(qeb.substring(at, at + 160)).contains("fun vetoLiveDsdJoinForSeek(): Long = getActiveDsdPcmPipeline()?.join?.vetoForSeek() ?: 0L"))
        assertEquals("one raiser of the veto in the whole tree", 1, allMain().sumOf { (_, t) -> Regex("""\.vetoForSeek\(\)""").findAll(t).count() })
    }

    // TA1: the pipeline's seek request is posted THROUGH the host: `Pipeline.requestSeek` calls `host.postSeek { pendingSeekFrame.set(framePosition) }` for a join-capable pipeline, so the veto a seek raised is covered by exactly the
    //      seek the producer will apply, and `pendingSeekFrame.set(` appears nowhere else in the pipeline file (no second door to the producer that would leave a veto uncovered). POSITIVE CONTROL: the extraction refuses a planted
    //      requestSeek that sets the field directly (a join-capable pipeline has a host, so only a hostless pipeline sets it directly).
    // TA2: a seek bar drag leaves no standing refusal of the next track's gapless join.
    // TA3: coda contract 11.15 item 3 ("the veto fact is derived, never a latch left standing"); the host's postSeek KDoc.
    @Test
    fun `the seek request is posted through the host`() {
        val pipe = source("audio/dsd/BufferedDsdPcmPipeline.kt") ?: run { skip("BufferedDsdPcmPipeline.kt"); return }
        fun posted(t: String) = squash(t).contains("if (host == null) pendingSeekFrame.set(framePosition) else host.postSeek { pendingSeekFrame.set(framePosition) }") && Regex("""pendingSeekFrame\.set\(""").findAll(t).count() == 2
        assertTrue("the real requestSeek posts through the host", posted(pipe))
        assertFalse("planted: a direct set", posted("fun requestSeek(framePosition: Long) { pendingSeekFrame.set(framePosition) }"))
    }

    // TA1: the PACING LOOP posts a claimed seek through `invokeSeekRequested` at BOTH claim sites (each `pendingSeek.getAndSet(null)` is followed by `invokeSeekRequested(claimedSeek)` and the loop never calls
    //      `onSeekRequested?.invoke(` itself), and the helper ARMS the claimed stamp on the host before the post and DISARMS it (0) in a `finally`; the pending pair is set only by `updateAndGet` keeping the max stamp
    //      (`maxOf(it?.vetoStamp ?: 0L, vetoStamp)`). POSITIVE CONTROL: the extraction refuses planted helpers with no arm, with no disarm, and with a plain assignment of the pair.
    // TA2: a seek the listener made is posted with the veto that belongs to it, whatever other seek raced it.
    // TA3: coda cure round (Logis P1: the stamp travels with its target; seeks with no veto carry stamp 0); the behavioural half is JoinSeekStampTest.
    @Test
    fun `the pacing loop posts a claimed seek with its own armed stamp`() {
        val sess = source("engine/session/PacedStreamingSession.kt") ?: run { skip("PacedStreamingSession.kt"); return }
        fun helperOk(t: String): Boolean {
            val h = squash(block(t, "private fun invokeSeekRequested(") ?: return false)
            val arm = h.indexOf("host?.armSeekStamp(claimed.vetoStamp)")
            val post = h.indexOf("onSeekRequested?.invoke(claimed.frame)")
            val fin = h.indexOf("finally { host?.armSeekStamp(0L)")
            return arm in 0 until post && post < fin
        }
        assertTrue(helperOk(sess))
        assertFalse("planted: no arm", helperOk("private fun invokeSeekRequested(c: R): Long? { try { return onSeekRequested?.invoke(claimed.frame) } finally { host?.armSeekStamp(0L) } }"))
        assertFalse("planted: no disarm", helperOk("private fun invokeSeekRequested(c: R): Long? { host?.armSeekStamp(claimed.vetoStamp) return onSeekRequested?.invoke(claimed.frame) }"))
        assertEquals("two claim sites", 2, Regex("""pendingSeek\.getAndSet\(null\)""").findAll(sess).count())
        assertEquals("both post through the helper", 2, Regex("""invokeSeekRequested\(claimedSeek\)""").findAll(sess).count())
        assertEquals("the loop never calls the callback itself", 1, Regex("""onSeekRequested\?\.invoke\(""").findAll(sess).count())
        assertTrue(squash(sess).contains("pendingSeek.updateAndGet { SeekRequest(framePosition, maxOf(it?.vetoStamp ?: 0L, vetoStamp)) }"))
        assertEquals("the pair is posted only by updateAndGet", 1, Regex("""pendingSeek\.updateAndGet""").findAll(sess).count())
        assertEquals("and cleared only to null", 0, Regex("""pendingSeek\.set\((?!null)""").findAll(sess).count())
    }

    // TA1: the CUT MACHINERY is absent from the whole of app/src/main (comments stripped): none of HoldVerdictMode, SELF_DECIDE, AWAIT_VERDICT, forTransport, verdictMode, holdVerdictMode, primeDeadlineCap, PRIME_DEADLINE_MS,
    //      primeWatchdog, beginPriming, finishPriming, expirePriming, endVerdict, EndOutcome, CancelOutcome, READ_IN_FLIGHT, cancelReader, ringAtLMin appears in any source. POSITIVE CONTROL: the scanner sees each in a planted text.
    // TA2: none directly (structural); a surviving remnant would be a second regime for the same session.
    // TA3: coda contract 11.15 items 1 and 2 (the cut list).
    @Test
    fun `the cut verdict modes and the priming machinery are gone from the tree`() {
        val gone = listOf(
            "HoldVerdictMode", "SELF_DECIDE", "AWAIT_VERDICT", "forTransport", "verdictMode", "holdVerdictMode", "primeDeadlineCap", "PRIME_DEADLINE_MS",
            "primeWatchdog", "beginPriming", "finishPriming", "expirePriming", "endVerdict", "EndOutcome", "CancelOutcome", "READ_IN_FLIGHT", "cancelReader", "ringAtLMin",
        )
        for (word in gone) assertTrue("positive control: $word is seen", Regex("\\b${Regex.escape(word)}\\b|${Regex.escape(word)}").containsMatchIn("x $word y"))
        val files = allMain()
        if (files.isEmpty()) { skip("app/src/main/java"); return }
        for ((name, text) in files) for (word in gone) assertFalse("$name still mentions $word", text.contains(word))
    }

    // TA1: A's PRODUCER NEVER READS B: in DsdContinuation.kt the `DsdJoinHost` class (from `class DsdJoinHost` to the end of the file) contains no `readBytes(`, and BufferedDsdPcmPipeline.kt contains none either; the only pre-read
    //      of a staged reader in the whole of app/src/main is `primedDsdReader` (it holds the one `reader.readBytes(buffer, chunk)`) and it is called from exactly one place outside its own file: the join prewarm in QueueEventBridge.
    //      POSITIVE CONTROL: the extraction sees a read in a planted host.
    // TA2: a next track on a network share or a cloud provider that blocks in a read can only ever stall the prewarm, never the track that is playing.
    // TA3: coda contract 11.15 item 2 ("A's producer never reads B before the cross"); the DsdByteSource cancel contract.
    @Test
    fun `the producer never reads the incoming reader and the prewarm alone pre-reads it`() {
        val cont = source("audio/dsd/DsdContinuation.kt") ?: run { skip("DsdContinuation.kt"); return }
        val pipe = source("audio/dsd/BufferedDsdPcmPipeline.kt") ?: run { skip("BufferedDsdPcmPipeline.kt"); return }
        fun hostReads(t: String): Boolean = t.substring(t.indexOf("class DsdJoinHost")).contains("readBytes(")
        assertFalse("the real host reads nothing", hostReads(cont))
        assertTrue("positive control: a planted host that reads is seen", hostReads("class DsdJoinHost { fun f() { ticket.reader.readBytes(b, 4096) } }"))
        assertFalse("the pipeline file reads no incoming reader", pipe.contains("readBytes("))
        val callers = allMain().filter { (name, t) -> !name.endsWith("audio/dsd/DsdContinuation.kt") && Regex("""primedDsdReader\(""").containsMatchIn(t) }.map { it.first }
        assertEquals("exactly one caller of the pre-read: the prewarm", listOf("engine/queue/QueueEventBridge.kt"), callers)
    }

    // TA1: the PREWARM stages primed: in QueueEventBridge's join branch (comments stripped, whitespace squashed) `canonicalDsdReader(` precedes `primedDsdReader(canonicalByteSource)`, which precedes
    //      `SessionPayload.DsdJoinPayload(`, the payload's `reader = primedReader`, a null `primedReader` takes the existing fallback (the reader is closed and the build THROWS), and the payload is never built over the
    //      raw `canonicalByteSource`. POSITIVE CONTROL: the order check refuses planted texts with the pre-read after the payload, absent, with a raw reader, and with no throw on null.
    // TA2: the next track's first chunk is read before it is offered to the player, off the audio thread, and a track that cannot be read is never offered.
    // TA3: coda contract 11.15 item 2 ("The first-chunk pre-read moves to the join prewarm, after canonicalDsdReader, and the ticket is staged primed ... A pre-read failure takes the prewarm's existing legacy or cold fallback").
    @Test
    fun `the prewarm pre-reads after the canonical adapter and stages the primed reader`() {
        val qeb = source("engine/queue/QueueEventBridge.kt") ?: run { skip("QueueEventBridge.kt"); return }
        fun ordered(t0: String): Boolean {
            val t = squash(t0)
            val canon = t.indexOf("canonicalDsdReader(")
            val pre = t.indexOf("primedDsdReader(canonicalByteSource)", canon)
            val nul = t.indexOf("if (primedReader == null) {", pre)
            val thr = t.indexOf("throw IllegalStateException", nul)
            val payload = t.indexOf("SessionPayload.DsdJoinPayload(", thr)
            val rd = t.indexOf("reader = primedReader", payload)
            val raw = t.indexOf("reader = canonicalByteSource", payload)
            val close = t.indexOf("canonicalByteSource.close()", nul)
            return canon >= 0 && pre > canon && nul > pre && close in nul..thr && thr > nul && payload > thr && rd > payload && (raw < 0 || raw > rd + 200 && raw > t.indexOf("else", rd))
        }
        assertTrue("the real prewarm is ordered", ordered(qeb))
        val planted = "canonicalDsdReader( if (primedReader == null) { canonicalByteSource.close() throw IllegalStateException(\"x\") } SessionPayload.DsdJoinPayload( reader = primedReader"
        assertFalse("planted: no pre-read", ordered(planted))
        assertFalse("planted: payload before the pre-read", ordered("canonicalDsdReader( SessionPayload.DsdJoinPayload( reader = primedReader primedDsdReader(canonicalByteSource) if (primedReader == null) { canonicalByteSource.close() throw IllegalStateException(\"x\") }"))
        assertFalse("planted: a raw reader in the join payload", ordered(planted.replace("primedDsdReader", "primedDsdReader") .replace("canonicalDsdReader(", "canonicalDsdReader( primedDsdReader(canonicalByteSource)").replace("reader = primedReader", "reader = canonicalByteSource")))
        assertFalse("planted: null takes no throw", ordered("canonicalDsdReader( primedDsdReader(canonicalByteSource) if (primedReader == null) { canonicalByteSource.close() } SessionPayload.DsdJoinPayload( reader = primedReader"))
    }

    // TA1: the host's VERDICT is built per session kind: SessionCreationDispatcher's cold-start host is built with `declaredNoSuccessor = !queueMode()` (a queue session awaits, a non-queue session is declared at build) and is
    //      the ONLY construction site that passes it; every other `DsdJoinHost(` construction in the tree (the bridge's legacy build) passes none (queue mode by definition, so it awaits). POSITIVE CONTROL: the check
    //      refuses a planted dispatcher that declares always or never.
    // TA2: a single file played outside a queue ends at its end; a queue's track waits for the queue's verdict.
    // TA3: coda contract 11.15 item 1 ("A queue session always awaits. A non-queue session's join host is built declared no-successor").
    @Test
    fun `the join host is declared exactly when there is no queue`() {
        val files = allMain()
        if (files.isEmpty()) { skip("app/src/main/java"); return }
        val passers = files.filter { (name, t) -> name != "audio/dsd/DsdContinuation.kt" && Regex("""declaredNoSuccessor\s*=""").containsMatchIn(t) }.map { it.first }
        assertEquals(listOf("engine/session/SessionCreationDispatcher.kt"), passers)
        fun ok(t: String) = squash(t).contains("declaredNoSuccessor = !queueMode()")
        assertTrue(ok(files.first { it.first == "engine/session/SessionCreationDispatcher.kt" }.second))
        assertFalse("planted: always declared", ok("declaredNoSuccessor = true"))
        assertFalse("planted: never declared", ok("declaredNoSuccessor = false"))
        val constructions = files.sumOf { (name, t) -> if (name == "audio/dsd/DsdContinuation.kt") 0 else Regex("""DsdJoinHost\(""").findAll(t).count() }
        assertEquals("the dispatcher's cold-start host and the bridge's legacy host", 2, constructions)
    }

    // TA1: `usesReservoir` appears nowhere in the code of app/src/main (comments stripped): the `SyncType.usesReservoir()` predicate and its one reader, TransportBudget's reservoir sizing fork, are struck.
    //      POSITIVE CONTROL: the scanner sees a planted call.
    // TA2: none directly (structural); a session's behaviour, and the budget's readout, never fork on a predicate the native transport does not run (native runs every sync type on the reservoir).
    // TA3: SUPERSEDES coda contract 11.15 item 1 ("The SyncType.usesReservoir KDoc is corrected: it is the reservoir sizing predicate, and it never selects a regime"), which affirmed the predicate as the sizing predicate; Rite of the True Reservoir D1 strikes the predicate and the budget's sizing, native's ReservoirCapacityFor being the one sizer. Errant CC1 (selects no regime) holds a fortiori.
    @Test
    fun `the reservoir sizing predicate is struck and selects no regime`() {
        val files = allMain()
        if (files.isEmpty()) { skip("app/src/main/java"); return }
        assertTrue("positive control", Regex("""usesReservoir""").containsMatchIn("if (x.usesReservoir()) {"))
        val users = files.filter { (_, t) -> Regex("""usesReservoir""").containsMatchIn(t) }.map { it.first }.sorted()
        assertEquals("the predicate is struck from the whole of app/src/main", emptyList<String>(), users)
    }
}
