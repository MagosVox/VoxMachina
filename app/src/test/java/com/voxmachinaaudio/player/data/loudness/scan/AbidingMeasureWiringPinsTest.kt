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

package com.voxmachinaaudio.player.data.loudness.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Abiding Measure G1: source pins for the wire-ups no JVM test can execute (`doWork` is a CoroutineWorker with
 * no work-testing dependency; the re-kick calls WorkManager). House idiom: ReleasedMeasureG2WiringPinsTest. Source text
 * with block comments, line comments and string literals blanked, so a comment or a log line that merely mentions a call
 * never satisfies or breaks a pin; the pins read structure (order, brace spans, containment), not line numbers or
 * formatting. Each test carries its own TA1/TA2/TA3.
 */
class AbidingMeasureWiringPinsTest {

    private val root: File = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }

    private fun stripped(text: String): String {
        val noBlock = text.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)) { m -> m.value.replace(Regex("[^\\n]"), " ") }
        val noString = noBlock.replace(Regex("\"(?:[^\"\\\\\\n]|\\\\.)*\"")) { "\"\"" }
        return noString.lines().joinToString("\n") { it.replace(Regex("//.*$"), "") }
    }

    private fun source(path: String): String =
        stripped(File(root, "com/voxmachinaaudio/player/$path").readText())

    /** The balanced text after the opening bracket at [open] (exclusive) up to its match. */
    private fun balanced(src: String, open: Int, openCh: Char, closeCh: Char): String {
        require(src[open] == openCh) { "expected $openCh at $open" }
        var depth = 0
        var i = open
        while (i < src.length) {
            if (src[i] == openCh) depth++ else if (src[i] == closeCh) { depth--; if (depth == 0) return src.substring(open + 1, i) }
            i++
        }
        error("unbalanced $openCh")
    }

    /** The body of a block-bodied `fun name(...)...{ ... }`. */
    private fun functionBody(src: String, name: String): String {
        val decl = Regex("fun\\s+(?:<[^>]*>\\s*)?(?:[\\w.]+\\.)?$name\\s*\\(").find(src) ?: error("fun $name not found")
        val paramsOpen = src.indexOf('(', decl.range.first + 3)
        val paramsEnd = paramsOpen + balanced(src, paramsOpen, '(', ')').length + 1
        val braceOpen = src.indexOf('{', paramsEnd)
        require(braceOpen >= 0) { "fun $name has no block body" }
        return balanced(src, braceOpen, '{', '}')
    }

    private fun argsOfFirstCall(src: String, call: String): String {
        val at = src.indexOf("$call(")
        require(at >= 0) { "call $call( not found" }
        return balanced(src, at + call.length, '(', ')')
    }

    /** BackfillWorker the class: from doWork to the start of the pass object. */
    private fun workerClassFromDoWork(): String {
        val src = source("data/loudness/scan/BackfillWorker.kt")
        val from = src.indexOf("override suspend fun doWork()")
        val to = src.indexOf("object BackfillPass")
        assertTrue("doWork found", from >= 0)
        assertTrue("the pass object follows the worker class", to > from)
        return src.substring(from, to)
    }

    // TA1: in doWork's class region, exactly one Result.retry() exists, and it lies inside the brace span of the one
    //      `if (BackfillRetryDecision.shouldRetry(...))` block, whose condition is the bare call (not negated, not
    //      combined); asserts the brace span is parsed, not matched by proximity. A mutant that moves the return after
    //      the closing brace, flips the condition, or adds a second retry fails.
    // TA2: a heat or examination stop with no work done is retried (a listener sees measurement resume when the phone
    //      cools); every other pass returns success as before, so a finished library never loops.
    // TA3: I-AM-1; I-AM-1a; Logis P2-1 (the retry-position mutant).
    @Test
    fun `doWork returns Result retry only inside the if of the retry decision`() {
        val worker = workerClassFromDoWork()
        assertEquals("one retry decision call", 1, Regex("BackfillRetryDecision\\.shouldRetry\\(").findAll(worker).count())
        val retries = Regex("Result\\.retry\\(\\)").findAll(worker).toList()
        assertEquals("exactly one Result.retry()", 1, retries.size)
        val guards = Regex("\\bif\\s*\\(").findAll(worker).mapNotNull { m ->
            val open = m.range.last
            val cond = balanced(worker, open, '(', ')')
            if (!cond.trim().startsWith("BackfillRetryDecision.shouldRetry(")) return@mapNotNull null
            val afterCond = open + cond.length + 2
            val braceAt = worker.indexOf('{', afterCond)
            assertTrue("the if has a block", braceAt >= 0 && worker.substring(afterCond, braceAt).isBlank())
            Triple(cond, braceAt, balanced(worker, braceAt, '{', '}'))
        }.toList()
        assertEquals("exactly one if guarded by the bare retry decision", 1, guards.size)
        val (cond, braceAt, block) = guards.single()
        val args = argsOfFirstCall(cond, "BackfillRetryDecision.shouldRetry")
        assertEquals("the condition is exactly the call", "BackfillRetryDecision.shouldRetry($args)", cond.trim())
        assertTrue(
            "the Result.retry() lies inside the if's brace span",
            retries.single().range.first > braceAt && retries.single().range.first < braceAt + block.length + 1,
        )
    }

    // TA1: in doWork, after the one BackfillPass.run( call and before the retry guard, `retryableHalt` is a val whose whole
    //      right-hand side is `BackfillRetryDecision.isRetryableHalt(<ends>)` and `endedOnBound` a val whose whole right-hand side
    //      is `BackfillReChainDecision.endedOnBound(<ends>, workRemaining)`, `anyHalted` a val whose whole right-hand side is
    //      `<ends>.any { it is BackfillWorkerEnd.Halted }`, where <ends> is the variable the pass's onPassEnds
    //      lambda assigns its own parameter to; neither is a var; and between run's closing parenthesis and the re-chain guard
    //      nothing assigns workRemaining, madeProgress or <ends>. Planted text with a trailing `&& false`, a constant for
    //      workRemaining, a var, an assignment after run, a lambda that drops its parameter, or the vals placed before run is rejected.
    // TA2: a heat stop reported by the pass actually reaches the retry decision, and a pass that ran its five minutes actually
    //      reaches the re-chain decision as a bound end; a dropped or altered derivation would silently turn the cure off (the
    //      listener would again see Waiting to resume) while every pure test stayed green.
    // TA3: I-AM-1; I-AM-12 as amended; I-AM-17; Logis P2-1/P2-3 (the derivations are exact, and nothing rewrites their inputs).
    @Test
    fun `doWork derives retryableHalt and endedOnBound as vals from the ends the pass handed over, before its decisions`() {
        fun problems(body: String): List<String> {
            val out = mutableListOf<String>()
            val runAt = body.indexOf("BackfillPass.run(")
            if (runAt < 0) return listOf("no BackfillPass.run call")
            val runOpen = runAt + "BackfillPass.run".length
            val runArgs = balanced(body, runOpen, '(', ')')
            val after = body.substring(runOpen + runArgs.length + 2)
            val capture = Regex("onPassEnds\\s*=\\s*\\{([^{}]*)\\}").find(runArgs)?.groupValues?.get(1)?.let { squeezed(it) }
            val ends: String = capture?.let { c ->
                Regex("^(\\w+)->(\\w+)=\\1$").find(c)?.groupValues?.get(2) ?: Regex("^(\\w+)=it$").find(c)?.groupValues?.get(1)
            } ?: return listOf("onPassEnds does not assign its parameter to a variable: $capture")
            val retryGuard = Regex("\\bif\\s*\\(\\s*BackfillRetryDecision\\.shouldRetry\\(").find(after)
            val reChainGuard = Regex("\\bif\\s*\\(\\s*BackfillReChainDecision\\.shouldReChainAfterPass\\(").find(after)
            if (retryGuard == null || reChainGuard == null) return listOf("a decision guard is missing")
            val head = after.substring(0, retryGuard.range.first)
            val retryable = statementOf(head, "retryableHalt")
            val bound = statementOf(head, "endedOnBound")
            if (retryable != "BackfillRetryDecision.isRetryableHalt($ends)") out += "retryableHalt is not exactly isRetryableHalt($ends): $retryable"
            if (bound != "BackfillReChainDecision.endedOnBound($ends,workRemaining)") out += "endedOnBound is not exactly endedOnBound($ends,workRemaining): $bound"
            val halted = statementOf(head, "anyHalted")
            if (halted != "$ends.any{itisBackfillWorkerEnd.Halted}") out += "anyHalted is not exactly $ends.any { it is BackfillWorkerEnd.Halted }: $halted"
            if (Regex("\\bvar\\s+(retryableHalt|endedOnBound|anyHalted)\\b").containsMatchIn(body)) out += "retryableHalt, endedOnBound or anyHalted is a var"
            val between = after.substring(0, reChainGuard.range.first)
            for (name in listOf("workRemaining", "madeProgress", ends)) {
                if (Regex("(?<![\\w.])$name\\s*[-+*/]?=(?!=)").containsMatchIn(between)) out += "assignment to $name between run and the guards"
            }
            return out
        }
        val good = "val result = BackfillPass.run(a = 1, onPassEnds = { ends -> workerEnds = ends },\n" +
            "  onPassComplete = { r, p -> workRemaining = r })\n" +
            "val retryableHalt = BackfillRetryDecision.isRetryableHalt(workerEnds)\n" +
            "val endedOnBound = BackfillReChainDecision.endedOnBound(workerEnds, workRemaining)\n" +
            "val anyHalted = workerEnds.any { it is BackfillWorkerEnd.Halted }\n" +
            "if (BackfillRetryDecision.shouldRetry(retryableHalt, workRemaining, madeProgress)) { return Result.retry() }\n" +
            "if (BackfillReChainDecision.shouldReChainAfterPass(workRemaining, madeProgress, endedOnBound, isStopped)) { x() }\n"
        assertEquals(emptyList<String>(), problems(good))
        for ((label, mutant) in listOf(
            "trailing && false" to good.replace("isRetryableHalt(workerEnds)", "isRetryableHalt(workerEnds) && false"),
            "anyHalted constant false" to good.replace("val anyHalted = workerEnds.any { it is BackfillWorkerEnd.Halted }", "val anyHalted = false"),
            "anyHalted asks for the bound" to good.replace("it is BackfillWorkerEnd.Halted", "it is BackfillWorkerEnd.Bound"),
            "anyHalted a var" to good.replace("val anyHalted", "var anyHalted"),
            "or true on a continuation line" to good.replace("isRetryableHalt(workerEnds)", "isRetryableHalt(workerEnds)\n    || true"),
            "constant for workRemaining" to good.replace("endedOnBound(workerEnds, workRemaining)", "endedOnBound(workerEnds, true)"),
            "a var" to good.replace("val retryableHalt =", "var retryableHalt ="),
            "assignment after run" to good.replace("val retryableHalt", "workRemaining = false\nval retryableHalt"),
            "ends rewritten after run" to good.replace("val retryableHalt", "workerEnds = emptyList()\nval retryableHalt"),
            "lambda drops its parameter" to good.replace("ends -> workerEnds = ends", "ends -> workerEnds = emptyList()"),
            "vals before run" to ("val retryableHalt = BackfillRetryDecision.isRetryableHalt(workerEnds)\n" +
                "val endedOnBound = BackfillReChainDecision.endedOnBound(workerEnds, workRemaining)\n" +
                good.substringBefore("val retryableHalt").let { it } +
                good.substringAfter("val endedOnBound = BackfillReChainDecision.endedOnBound(workerEnds, workRemaining)\n")),
        )) {
            assertTrue("planted mutant must be rejected ($label)", problems(mutant).isNotEmpty())
        }
        assertEquals("the real doWork", emptyList<String>(), problems(workerClassFromDoWork()))
    }

    // TA1: in doWork's BackfillPass.run arguments, the onPassProgress lambda assigns its parameter to passWorked; the onPassComplete
    //      lambda's only statements are `workRemaining = <its first parameter>` and `madeProgress =
    //      BackfillReChainDecision.madeProgress(<its second parameter>, passWorked)`; planted lambdas that swap the parameters, use a
    //      local expression, or drop a statement are rejected.
    // TA2: the successor and the retry are decided from what the pass really did: a measuring pass is never read as having made no
    //      progress (and so retried into the heat), and a pass with work left is never read as finished.
    // TA3: I-AM-1; I-AM-4; Released Measure G1.1 (progress is the pass's work); Logis P2-3.
    @Test
    fun `doWork's pass callbacks assign workRemaining, madeProgress and passWorked from their own parameters`() {
        fun problems(runArgs: String): List<String> {
            val out = mutableListOf<String>()
            val progress = Regex("onPassProgress\\s*=\\s*\\{([^{}]*)\\}").find(runArgs)?.groupValues?.get(1)?.let { squeezed(it) }
            val passVar = progress?.let { c ->
                Regex("^(\\w+)->(\\w+)=\\1$").find(c)?.groupValues?.get(2) ?: Regex("^(\\w+)=it$").find(c)?.groupValues?.get(1)
            } ?: return listOf("onPassProgress does not assign its parameter: $progress")
            val at = Regex("onPassComplete\\s*=\\s*\\{").find(runArgs) ?: return listOf("no onPassComplete lambda")
            val lambda = balanced(runArgs, at.range.last, '{', '}')
            val header = Regex("^\\s*(\\w+)\\s*,\\s*(\\w+)\\s*->").find(lambda) ?: return listOf("onPassComplete takes no (a, b) ->")
            val first = header.groupValues[1]
            val second = header.groupValues[2]
            val statements = lambda.substring(header.range.last + 1).split('\n', ';').map { squeezed(it) }.filter { it.isNotEmpty() }
            val want = listOf("workRemaining=$first", "madeProgress=BackfillReChainDecision.madeProgress($second,$passVar)")
            if (statements != want) out += "onPassComplete statements $statements, wanted $want"
            return out
        }
        val good = "a = 1, onPassProgress = { worked -> passWorked = worked },\n" +
            "onPassComplete = { remaining, processed ->\n    workRemaining = remaining\n" +
            "    madeProgress = BackfillReChainDecision.madeProgress(processed, passWorked)\n}, b = 2"
        assertEquals(emptyList<String>(), problems(good))
        for ((label, mutant) in listOf(
            "work remaining from the second parameter" to good.replace("workRemaining = remaining", "workRemaining = processed"),
            "swapped madeProgress arguments" to good.replace("madeProgress(processed, passWorked)", "madeProgress(passWorked, processed)"),
            "a local expression" to good.replace("BackfillReChainDecision.madeProgress(processed, passWorked)", "processed > 0"),
            "a dropped statement" to good.replace("    workRemaining = remaining\n", ""),
            "an extra statement" to good.replace("    workRemaining = remaining\n", "    workRemaining = remaining\n    madeProgress = true\n"),
            "passWorked from a constant" to good.replace("passWorked = worked", "passWorked = 0"),
        )) {
            assertTrue("planted mutant must be rejected ($label)", problems(mutant).isNotEmpty())
        }
        assertEquals("the real doWork", emptyList<String>(), problems(argsOfFirstCall(doWorkBody(), "BackfillPass.run")))
    }
    // TA1: every .kt file in data/loudness/scan, comments and strings stripped, is searched for a setBackoffCriteria( call;
    //      asserts none, and that the two named files exist.
    // TA2: WorkManager refuses a backoff beside the idle constraint and would crash the enqueue; its default schedule is
    //      what the retry rides.
    // TA3: section 4 "No setBackoffCriteria"; L2 (WorkManager's own retry at its own intervals).
    @Test
    fun `no request in the Backfill chain sets a backoff`() {
        val dir = File(root, "com/voxmachinaaudio/player/data/loudness/scan")
        val offenders = dir.listFiles { f -> f.extension == "kt" }!!
            .filter { Regex("setBackoffCriteria\\s*\\(").containsMatchIn(stripped(it.readText())) }
            .map { it.name }
        assertEquals("setBackoffCriteria is refused beside setRequiresDeviceIdle; WorkManager's default schedule applies", emptyList<String>(), offenders)
        // The two named files exist and are read (a rename would otherwise pass vacuously).
        assertTrue(File(dir, "BackfillWorker.kt").isFile)
        assertTrue(File(dir, "BackfillWorkerInitializer.kt").isFile)
    }

    /** rekickBackfillIfIdle's text after its parameter list, up to the next declaration. */
    private fun rekickBody(): String {
        val src = source("data/loudness/scan/BackfillWorkerInitializer.kt")
        val from = src.indexOf("fun rekickBackfillIfIdle(")
        assertTrue("rekickBackfillIfIdle found", from >= 0)
        val paramsOpen = src.indexOf('(', from)
        val paramsEnd = paramsOpen + balanced(src, paramsOpen, '(', ')').length + 2
        val to = src.indexOf("fun buildBackfillConstraints(")
        assertTrue("buildBackfillConstraints follows the re-kick", to > from)
        return src.substring(paramsEnd, to)
    }

    // TA1: in rekickBackfillIfIdle, `if (!acquisitionEnabled)` and its `return false` come before the first
    //      readBackfillRunState(; asserts the order.
    // TA2: a listener who turned measurement off is never started by opening the app, and the disabled leg does not even
    //      read WorkManager.
    // TA3: I-AM-8; Unbidden Level INV-19 (the re-kick reads the consent first).
    @Test
    fun `the re-kick returns before reading WorkManager when measurement is disabled`() {
        val body = rekickBody()
        val disabled = Regex("if\\s*\\(\\s*!\\s*acquisitionEnabled\\s*\\)").find(body)
        assertTrue("an if (!acquisitionEnabled) guard", disabled != null)
        val ret = Regex("return(@\\w+)?\\s+false").find(body, disabled!!.range.last)
        val read = body.indexOf("readBackfillRunState(")
        assertTrue("the guard returns false", ret != null)
        assertTrue("the read exists", read >= 0)
        assertTrue("the guard's return precedes the run-state read", ret!!.range.first < read)
    }

    // TA1: in rekickBackfillIfIdle, the read's result reaches exactly one consumer, a shouldRekick( call, whose negation
    //      guards an early return false that precedes the single cancelUniqueWork(CONTINUATION_WORK_NAME_B) and the
    //      single kickBackfillNow(; no other comparison of the state exists (no ==, !=, is, in, and no BackfillRunState
    //      member named in the function). The Logis mutant `state != NOT_RUNNING && state != UNKNOWN` cannot pass.
    // TA2: returning to the app never cancels a measurement it can see running, and never acts when it cannot read the
    //      state: a listener opening the app mid-pass sees it continue, uninterrupted.
    // TA3: I-AM-6; L2a; F-AM-12 a; Logis P2-1.
    @Test
    fun `the re-kick gates cancel and kick on shouldRekick of the read result and nothing else`() {
        val body = rekickBody()
        val read = body.indexOf("readBackfillRunState(")
        assertTrue("run-state read present", read >= 0)
        val stateVar = Regex("val\\s+(\\w+)\\s*=\\s*readBackfillRunState\\(").find(body)?.groupValues?.get(1)
        val gateCalls = Regex("shouldRekick\\(").findAll(body).toList()
        assertEquals("one shouldRekick call", 1, gateCalls.size)
        val gateArgs = argsOfFirstCall(body, "shouldRekick").trim()
        assertTrue(
            "shouldRekick is applied to the read result",
            (stateVar != null && gateArgs == stateVar) || gateArgs.startsWith("readBackfillRunState("),
        )
        if (stateVar != null) {
            val others = Regex("\\b$stateVar\\b").findAll(body).count()
            assertEquals("the state is declared and handed to shouldRekick, and used nowhere else", 2, others)
        }
        assertFalse("no BackfillRunState member is compared in the function", body.contains(Regex("BackfillRunState\\.|NOT_RUNNING|UNKNOWN|\\bRUNNING\\b")))
        val gate = gateCalls.single().range.first
        val cancel = body.indexOf("cancelUniqueWork(")
        val kick = body.indexOf("kickBackfillNow(")
        assertEquals("one cancel call", 1, Regex("cancelUniqueWork\\(").findAll(body).count())
        assertEquals("one kick call", 1, Regex("kickBackfillNow\\(").findAll(body).count())
        assertTrue("the read precedes the gate", read < gate)
        assertTrue("the gate precedes the cancel", gate < cancel)
        assertTrue("the cancel precedes the kick", cancel < kick)
        val guard = body.substring(maxOf(0, gate - 12), gate)
        assertTrue("the gate is negated: if (!shouldRekick(", guard.contains(Regex("if\\s*\\(\\s*!\\s*$")))
        assertTrue(
            "an early return false sits between the gate and the cancel",
            body.substring(gate, cancel).contains(Regex("return(@\\w+)?\\s+false")),
        )
        assertTrue("the cancel is of the slot-B continuation", body.substring(cancel).take(80).contains("CONTINUATION_WORK_NAME_B"))
    }

    // TA1: the read, the gate, the cancel and the kick all lie inside the brace span of one withLock block, and the
    //      initializer declares a Mutex; asserts the span is parsed.
    // TA2: two foreground events (a cold launch is one beside the ViewModel's own kick) cannot interleave their read,
    //      cancel and kick, so measurement is not cancelled twice in a row.
    // TA3: section 4a ("the leg is serialised"); I-AM-6; Scrutator and Reductor of the gate audit, as ruled 2026-11-16
    //      ("Remove both" restores the serialisation).
    @Test
    fun `the re-kick runs its read, gate, cancel and kick inside one withLock`() {
        val body = rekickBody()
        val at = body.indexOf("withLock")
        assertTrue("a withLock block", at >= 0)
        val braceAt = body.indexOf('{', at)
        val block = balanced(body, braceAt, '{', '}')
        for (token in listOf("readBackfillRunState(", "shouldRekick(", "cancelUniqueWork(", "kickBackfillNow(")) {
            assertTrue("$token lies inside the withLock block", block.contains(token))
            assertEquals("$token appears only inside it", 1, Regex(Regex.escape(token)).findAll(body).count())
        }
        assertTrue(
            "BackfillWorkerInitializer declares a Mutex",
            source("data/loudness/scan/BackfillWorkerInitializer.kt").contains(Regex("Mutex\\(\\)")),
        )
    }

    // TA1: the parameter list of rekickBackfillIfIdle declares acquisitionEnabled: Boolean and no `=` default for it.
    // TA2: a caller that forgets the consent cannot kick a library the listener switched off.
    // TA3: I-AM-8; Unbidden Level INV-19.
    @Test
    fun `rekickBackfillIfIdle requires the consent argument with no default`() {
        val src = source("data/loudness/scan/BackfillWorkerInitializer.kt")
        val at = src.indexOf("fun rekickBackfillIfIdle(")
        assertTrue("rekickBackfillIfIdle found", at >= 0)
        val params = balanced(src, at + "fun rekickBackfillIfIdle".length, '(', ')')
        assertTrue("declares acquisitionEnabled: Boolean", Regex("acquisitionEnabled\\s*:\\s*Boolean").containsMatchIn(params))
        assertFalse(
            "acquisitionEnabled has no default (a default of true would kick without consent)",
            Regex("acquisitionEnabled\\s*:\\s*Boolean\\s*=").containsMatchIn(params),
        )
    }

    // TA1: kickIfEnabled reads the consent and the full-speed mode before calling rekickBackfillIfIdle, and passes both
    //      as arguments.
    // TA2: the consent that gates the re-kick is the one read fresh at this foreground, not a captured value: a listener
    //      who switched measurement off while backgrounded is not restarted on return.
    // TA3: I-AM-8; L2a ("reads the consent first"); the callee has no default for it (pin above).
    @Test
    fun `the foreground observer reads consent and mode fresh and hands both to the loudness leg`() {
        val body = functionBody(source("data/enrichment/EnrichmentForegroundResumeKick.kt"), "kickIfEnabled")
        val consent = body.indexOf("readAcquisitionEnabledOnce(")
        val mode = body.indexOf("readFullSpeedEnabledOnce(")
        val leg = body.indexOf("rekickBackfillIfIdle(")
        assertTrue("consent read present", consent >= 0)
        assertTrue("full-speed read present", mode >= 0)
        assertTrue("re-kick call present", leg >= 0)
        assertTrue("consent is read before the re-kick", consent < leg)
        assertTrue("full-speed is read before the re-kick", mode < leg)
        val args = argsOfFirstCall(body, "rekickBackfillIfIdle")
        assertTrue("the fresh consent is passed in (the callee has no default for it)", args.contains("acquisitionEnabled"))
        assertTrue("the fresh mode is passed in", args.contains("fullSpeed"))
    }

    // =========================================================================
    // Gate one's pins, strengthened in gate two's build (the Magos Errant's four mutants that passed every test), and
    // gate two's own pins. Each strengthened pin is run first against planted mutant text it must reject, as the
    // madeProgress pin in BackfillPassReChainProgressTest does, so the pin is shown to bite.
    // =========================================================================

    /** The whitespace-free, trailing-comma-free text of an argument list. */
    private fun squeezed(args: String): String = args.replace(Regex("\\s+"), "").trimEnd(',')

    /** The whitespace-free right-hand side of `val <name> = ...`, with any continuation lines that open with an operator. */
    private fun statementOf(body: String, name: String): String? =
        Regex("\\bval\\s+$name\\s*=\\s*([^\\n]*(?:\\n\\s*(?:\\|\\||&&|\\?:|\\.)[^\\n]*)*)").find(body)?.groupValues?.get(1)?.let { squeezed(it) }

    /** An argument list split at its top-level commas (nested parentheses, braces and brackets kept whole), whitespace-free. */
    private fun topLevelArgs(args: String): List<String> {
        val parts = mutableListOf<String>()
        var depth = 0
        val current = StringBuilder()
        for (ch in args) {
            when {
                ch == '(' || ch == '{' || ch == '[' -> { depth++; current.append(ch) }
                ch == ')' || ch == '}' || ch == ']' -> { depth--; current.append(ch) }
                ch == ',' && depth == 0 -> { parts += current.toString(); current.clear() }
                else -> current.append(ch)
            }
        }
        if (current.isNotBlank()) parts += current.toString()
        return parts.map { it.replace(Regex("\\s+"), "") }
    }

    private fun workerSource(): String = source("data/loudness/scan/BackfillWorker.kt")

    private fun doWorkBody(): String = functionBody(workerSource(), "doWork")

    // --- I (Errant mutant 1): the retry call's three arguments, in order ---------------------------------------------

    private fun retryArgs(text: String): List<String> = topLevelArgs(argsOfFirstCall(text, "BackfillRetryDecision.shouldRetry"))

    // TA1: the full argument list of doWork's one shouldRetry call is exactly retryableHalt, workRemaining, madeProgress, in
    //      that order (whitespace aside); planted text with the second and third swapped, with one replaced by a constant and
    //      with one dropped is rejected by the same reader, and the true text accepted.
    // TA2: a heat stop with no work done is retried by itself, and a pass that measured something is not retried: a swapped
    //      pair would retry the wrong passes (a measuring pass re-run into the heat, a stalled one dropped) while every pure
    //      decision test stayed green.
    // TA3: I-AM-1, I-AM-4 (retry and re-chain exclusive); the Errant's first mutant (section 12; section 7 "the pin on doWork's
    //      retry call fixes all three arguments").
    @Test
    fun `doWork passes exactly retryableHalt, workRemaining, madeProgress to the retry decision, in that order`() {
        val want = listOf("retryableHalt", "workRemaining", "madeProgress")
        assertEquals(want, retryArgs("BackfillRetryDecision.shouldRetry(retryableHalt,\n    workRemaining,\n    madeProgress,\n)"))
        for (mutant in listOf(
            "BackfillRetryDecision.shouldRetry(retryableHalt, madeProgress, workRemaining)",
            "BackfillRetryDecision.shouldRetry(retryableHalt, workRemaining, true)",
            "BackfillRetryDecision.shouldRetry(retryableHalt, workRemaining)",
            "BackfillRetryDecision.shouldRetry(workRemaining, retryableHalt, madeProgress)",
        )) {
            assertTrue("planted mutant must be rejected: $mutant", retryArgs(mutant) != want)
        }
        val worker = workerClassFromDoWork()
        assertEquals("one retry decision call", 1, Regex("BackfillRetryDecision\\.shouldRetry\\(").findAll(worker).count())
        assertEquals("the real call", want, retryArgs(worker))
    }

    // --- II (Errant mutant 2): the re-kick's kick carries the full-speed mode ------------------------------------------

    private fun kickArgs(text: String): List<String> = topLevelArgs(argsOfFirstCall(text, "kickBackfillNow"))

    private fun kickCarriesFullSpeed(args: List<String>): Boolean =
        args.size == 2 && args[0].matches(Regex("[\\w.]+")) && (args[1] == "fullSpeed" || args[1] == "fullSpeed=fullSpeed")

    // TA1: in rekickBackfillIfIdle the one kickBackfillNow( call has exactly two arguments, a context and the function's own
    //      fullSpeed parameter; planted text that omits it, passes a constant, or passes the consent instead is rejected.
    // TA2: a listener who runs High-Speed and returns to the app mid-wait has the pass restarted in High-Speed's own
    //      constraint set, not the gentle charging-and-idle one that would leave "Waiting to resume" on screen.
    // TA3: I-AM-6; I-AM-8; the Errant's second mutant (a kick without fullSpeed leaves the feature dead for High-Speed).
    @Test
    fun `the re-kick passes the full-speed mode into kickBackfillNow`() {
        assertTrue(kickCarriesFullSpeed(kickArgs("kickBackfillNow(context, fullSpeed)")))
        assertTrue(kickCarriesFullSpeed(kickArgs("kickBackfillNow(context, fullSpeed = fullSpeed)")))
        for (mutant in listOf(
            "kickBackfillNow(context)",
            "kickBackfillNow(context, false)",
            "kickBackfillNow(context, acquisitionEnabled)",
            "kickBackfillNow(context, !fullSpeed)",
            "kickBackfillNow(fullSpeed)",
        )) {
            assertFalse("planted mutant must be rejected: $mutant", kickCarriesFullSpeed(kickArgs(mutant)))
        }
        val body = rekickBody()
        assertEquals("one kick call", 1, Regex("kickBackfillNow\\(").findAll(body).count())
        assertTrue("the real kick carries fullSpeed: ${kickArgs(body)}", kickCarriesFullSpeed(kickArgs(body)))
        // fullSpeed is the function's own parameter, not a local that shadows it.
        val src = source("data/loudness/scan/BackfillWorkerInitializer.kt")
        val params = balanced(src, src.indexOf("fun rekickBackfillIfIdle(") + "fun rekickBackfillIfIdle".length, '(', ')')
        assertTrue("fullSpeed is a parameter", Regex("fullSpeed\\s*:\\s*Boolean").containsMatchIn(params))
        assertFalse("no local fullSpeed shadows it", Regex("\\bval\\s+fullSpeed\\b|\\bvar\\s+fullSpeed\\b").containsMatchIn(body))
    }

    // --- III (Errant mutant 3): which Boolean is consent and which is mode, at the observer --------------------------

    private fun legArgs(text: String): List<String> = topLevelArgs(argsOfFirstCall(text, "rekickBackfillIfIdle"))

    private fun legArgsAreModeThenConsent(args: List<String>): Boolean =
        args.size == 3 && args[0].matches(Regex("[\\w.]+")) && args[1] == "fullSpeed" && args[2] == "acquisitionEnabled"

    /** `val <name> = <reader>(<one identifier>)` and NOTHING else on the right-hand side, declared once. */
    private fun assignedFrom(body: String, name: String, reader: String): Boolean =
        statementOf(body, name)?.matches(Regex("(?:[\\w.]+\\.)?$reader\\(\\w+\\)")) == true &&
            Regex("\\b(?:val|var)\\s+$name\\b").findAll(body).count() == 1

    // TA1: in kickIfEnabled the call is rekickBackfillIfIdle(<context>, fullSpeed, acquisitionEnabled) with those two names in
    //      that order; fullSpeed is assigned from readFullSpeedEnabledOnce and acquisitionEnabled from readAcquisitionEnabledOnce,
    //      each declared once; planted text with the two swapped, with the two readers crossed, and with a constant is rejected.
    // TA2: a listener who switched measurement off while the app was in the background is not restarted on return, and one who
    //      runs High-Speed gets High-Speed's constraints: swapped Booleans would restart the first and strip the second.
    // TA3: I-AM-8; the Errant's third mutant (Boolean, Boolean in either order compiles); Unbidden Level INV-19.
    @Test
    fun `the foreground observer passes mode then consent, each read from its own reader`() {
        assertTrue(legArgsAreModeThenConsent(legArgs("BackfillWorkerInitializer.rekickBackfillIfIdle(appContext, fullSpeed, acquisitionEnabled)")))
        for (mutant in listOf(
            "rekickBackfillIfIdle(appContext, acquisitionEnabled, fullSpeed)",
            "rekickBackfillIfIdle(appContext, fullSpeed, true)",
            "rekickBackfillIfIdle(appContext, fullSpeed, fullSpeed)",
            "rekickBackfillIfIdle(appContext, fullSpeed)",
        )) {
            assertFalse("planted mutant must be rejected: $mutant", legArgsAreModeThenConsent(legArgs(mutant)))
        }
        val crossed = "val fullSpeed = Store.readAcquisitionEnabledOnce(appContext)\nval acquisitionEnabled = Store.readFullSpeedEnabledOnce(appContext)"
        assertFalse("crossed readers rejected", assignedFrom(crossed, "fullSpeed", "readFullSpeedEnabledOnce"))
        assertFalse("crossed readers rejected", assignedFrom(crossed, "acquisitionEnabled", "readAcquisitionEnabledOnce"))
        val exact = "val fullSpeed = Store.readFullSpeedEnabledOnce(appContext)"
        assertTrue("the exact reader accepted", assignedFrom(exact, "fullSpeed", "readFullSpeedEnabledOnce"))
        for (mutant in listOf(
            "$exact || true",
            "$exact && false",
            "val fullSpeed = !Store.readFullSpeedEnabledOnce(appContext)",
            "val fullSpeed = Store.readFullSpeedEnabledOnce(appContext) ?: true",
            "$exact\n    || true",
            "$exact\n    .not()",
            "val fullSpeed = true && Store.readFullSpeedEnabledOnce(appContext)",
        )) {
            assertFalse("planted mutant must be rejected: $mutant", assignedFrom(mutant, "fullSpeed", "readFullSpeedEnabledOnce"))
        }

        val body = functionBody(source("data/enrichment/EnrichmentForegroundResumeKick.kt"), "kickIfEnabled")
        assertEquals("one re-kick call", 1, Regex("rekickBackfillIfIdle\\(").findAll(body).count())
        assertTrue("the call is (context, fullSpeed, acquisitionEnabled): ${legArgs(body)}", legArgsAreModeThenConsent(legArgs(body)))
        assertTrue("fullSpeed comes from readFullSpeedEnabledOnce", assignedFrom(body, "fullSpeed", "readFullSpeedEnabledOnce"))
        assertTrue(
            "acquisitionEnabled comes from readAcquisitionEnabledOnce",
            assignedFrom(body, "acquisitionEnabled", "readAcquisitionEnabledOnce"),
        )
        val initializer = source("data/loudness/scan/BackfillWorkerInitializer.kt")
        val params = balanced(initializer, initializer.indexOf("fun rekickBackfillIfIdle(") + "fun rekickBackfillIfIdle".length, '(', ')')
        assertEquals(
            "the callee takes mode then consent",
            listOf("context:Context", "fullSpeed:Boolean", "acquisitionEnabled:Boolean"),
            topLevelArgs(params),
        )
    }

    // --- IV (Errant mutant 4): the production run-state read's per-name predicate --------------------------------------

    private fun contextReadBody(): String {
        val src = source("data/loudness/scan/BackfillWorkerInitializer.kt")
        val at = src.indexOf("fun readBackfillRunState(context: Context)")
        assertTrue("the Context overload found", at >= 0)
        val paramsOpen = src.indexOf('(', at)
        val paramsEnd = paramsOpen + balanced(src, paramsOpen, '(', ')').length + 2
        return balanced(src, src.indexOf('{', paramsEnd), '{', '}')
    }

    /** The lambda handed to the injected-reader overload, as (parameter, whitespace-free body). */
    private fun perNameLambda(body: String): Pair<String, String>? {
        val at = Regex("readBackfillRunState\\(\\s*RUN_STATE_READ_TIMEOUT_MS\\s*\\)\\s*\\{").find(body) ?: return null
        val lambda = balanced(body, at.range.last, '{', '}')
        val header = Regex("^\\s*(\\w+)\\s*->").find(lambda) ?: return null
        return header.groupValues[1] to squeezed(lambda.substring(header.range.last + 1))
    }

    /** The predicate is EXACTLY `<manager>.getWorkInfosForUniqueWorkFlow(<the lambda's own parameter>).first().any { it.state == WorkInfo.State.RUNNING }`. */
    private fun readsAnyRunning(body: String): Boolean {
        val (param, text) = perNameLambda(body) ?: return false
        return Regex("^\\w+\\.getWorkInfosForUniqueWorkFlow\\($param\\)\\.first\\(\\)\\.any\\{it\\.state==WorkInfo\\.State\\.RUNNING\\}$").matches(text)
    }

    // TA1: SOURCE PIN (the per-name predicate lives inside a lambda in the Context overload and needs WorkManager, whose live
    //      WorkInfo query is unavailable on the JVM, so it cannot be extracted or run without a production change): the
    //      Context overload's per-name lambda, as a WHOLE, is `<manager>.getWorkInfosForUniqueWorkFlow(<its own parameter>)
    //      .first().any { it.state == WorkInfo.State.RUNNING }`: no leading `!`, no `.all`, no other name, no trailing `|| true`
    //      or extra condition; each of those planted mutants is rejected. The fold over the three names is covered
    //      behaviourally by BackfillRunStateReadTest through the injected reader.
    // TA2: a pass that is really running is seen as running, so returning to the app never cancels a measurement in progress;
    //      with `all`, a name with nothing enqueued (an empty list) would read as "running" and the re-kick would never fire.
    // TA3: I-AM-6; L2a; the Errant's fourth mutant (`any` to `all`).
    @Test
    fun `the production run-state read asks whether any work info for a name is RUNNING`() {
        fun wrap(expr: String, param: String = "name") = "return readBackfillRunState(RUN_STATE_READ_TIMEOUT_MS) { $param ->\n    $expr\n}"
        val core = "manager.getWorkInfosForUniqueWorkFlow(name).first().any { it.state == WorkInfo.State.RUNNING }"
        assertTrue(readsAnyRunning(wrap(core)))
        assertTrue("another parameter name is fine when used", readsAnyRunning(wrap(core.replace("(name)", "(n)"), "n")))
        for ((label, mutant) in listOf(
            "all" to core.replace(".any {", ".all {"),
            "not equal" to core.replace("==", "!="),
            "enqueued" to core.replace("RUNNING", "ENQUEUED"),
            "leading not" to "!$core",
            "a fixed name, not the lambda's parameter" to core.replace("(name)", "(WORK_NAME)"),
            "a trailing negation" to "$core.not()",
            "or true" to "$core || true",
            "an extra condition" to core.replace("== WorkInfo.State.RUNNING }", "== WorkInfo.State.RUNNING && false }"),
        )) {
            assertFalse("planted mutant must be rejected ($label)", readsAnyRunning(wrap(mutant)))
        }
        val body = contextReadBody()
        assertTrue("the Context overload's per-name read is exactly any-RUNNING on its own parameter: $body", readsAnyRunning(body))
    }

    // --- Gate two ------------------------------------------------------------------------------------------------------

    // TA1: doWork's FIRST statement (comments stripped) is `val <stamp> = SystemClock.elapsedRealtime()`; planted bodies that
    //      stamp after another statement, or read the wall clock, are rejected by the same reader. The stamp name is captured,
    //      not assumed.
    // TA2: the five minutes are counted from when Android started the job, so the setup before the first track is inside the
    //      bound and no job of ours reaches the ten-minute mark.
    // TA3: L7; section 5 ("the clock starts with the job"; "the preamble and the work-list assembly are inside the bound");
    //      I-AM-16 (elapsed real time, the clock Android's limits use).
    @Test
    fun `doWork stamps the elapsed-real-time clock as its first statement`() {
        fun firstStamp(body: String): String? =
            Regex("^val\\s+(\\w+)\\s*=\\s*(?:android\\.os\\.)?SystemClock\\.elapsedRealtime\\(\\)\\s*$").find(
                body.lineSequence().first { it.isNotBlank() }.trim(),
            )?.groupValues?.get(1)
        assertEquals("t0", firstStamp("\n    val t0 = android.os.SystemClock.elapsedRealtime()\n    val db = x()\n"))
        assertNull("a stamp after another statement", firstStamp("\n    val db = x()\n    val t0 = SystemClock.elapsedRealtime()\n"))
        assertNull("the wall clock", firstStamp("\n    val t0 = System.currentTimeMillis()\n"))
        assertNull("the uptime clock", firstStamp("\n    val t0 = SystemClock.uptimeMillis()\n"))
        assertNotNull("the real doWork", firstStamp(doWorkBody()))
    }

    // TA1: the stamp captured above is passed to the one BackfillPass.run call as `jobStartMs = <stamp>`; planted run arguments
    //      that omit it, pass a different name, or pass a literal are rejected; and any `boundMs` doWork passes is exactly
    //      PASS_BOUND_MS and any `nowMs` is the elapsed-real-time clock (the build passes neither, relying on the declared
    //      defaults pinned below).
    // TA2: the pass counts its five minutes from the job's start, not from when it began assembling its list; a pass that
    //      dropped the stamp would count from its own start (or from zero) and run on past the limit.
    // TA3: L7; section 5; I-AM-10; I-AM-16.
    @Test
    fun `doWork hands its start stamp to the pass as jobStartMs and no other bound or clock`() {
        fun passesStamp(runArgs: String, stamp: String): Boolean =
            topLevelArgs(runArgs).any { it == "jobStartMs=$stamp" }
        assertTrue(passesStamp("a = 1, jobStartMs = t0,\n b = 2", "t0"))
        assertFalse("omitted", passesStamp("a = 1, b = 2", "t0"))
        assertFalse("another name", passesStamp("a = 1, jobStartMs = t1", "t0"))
        assertFalse("a literal", passesStamp("a = 1, jobStartMs = 0L", "t0"))
        assertFalse("a re-read of the clock", passesStamp("jobStartMs = android.os.SystemClock.elapsedRealtime()", "t0"))

        val body = doWorkBody()
        val stamp = Regex("^\\s*val\\s+(\\w+)\\s*=\\s*(?:android\\.os\\.)?SystemClock\\.elapsedRealtime\\(\\)").find(body)?.groupValues?.get(1)
        assertNotNull("the stamp", stamp)
        val runArgs = argsOfFirstCall(body, "BackfillPass.run")
        assertTrue("run receives jobStartMs = $stamp", passesStamp(runArgs, stamp!!))
        assertEquals("one run call", 1, Regex("BackfillPass\\.run\\(").findAll(body).count())
        // The bound and the clock reach the pass by its declared defaults (the pin below); if doWork passes them, they must be
        // the same two values and nothing else.
        for (arg in topLevelArgs(runArgs).filter { it.startsWith("boundMs=") }) {
            assertEquals("boundMs=BackfillReChainDecision.PASS_BOUND_MS", arg)
        }
        for (arg in topLevelArgs(runArgs).filter { it.startsWith("nowMs=") }) {
            assertTrue("nowMs is the elapsed-real-time clock: $arg", arg.matches(Regex("nowMs=(?:android\\.os\\.)?SystemClock::elapsedRealtime")))
        }
    }

    // TA1: BackfillPass.run's parameter list gives nowMs the whole default `android.os.SystemClock::elapsedRealtime`, jobStartMs
    //      the whole default `nowMs()`, boundMs the whole default `BackfillReChainDecision.PASS_BOUND_MS`, and onPassEnds the
    //      no-op default `{}`, and declares neither onPassHalt nor onPassBoundEnd; planted declarations with the uptime clock, a
    //      literal bound, a bound with a trailing `* 2` or `/ 2`, or a non-empty default are rejected.
    // TA2: in the field the bound is five minutes of elapsed real time (the clock Android's limits use), so a phone that sleeps
    //      through part of the pass still counts that time, and no pass runs ten minutes or stops after two.
    // TA3: L7; I-AM-16 ("the bound is measured on the injected clock, whose production default is elapsed real time"); Logis P1-1.
    @Test
    fun `the pass declares the production clock and the five-minute bound as its whole defaults`() {
        fun problems(params: String): List<String> {
            val args = topLevelArgs(params)
            fun arg(name: String) = args.singleOrNull { it.startsWith("$name:") }
            val out = mutableListOf<String>()
            if (arg("nowMs")?.matches(Regex("nowMs:\\(\\)->Long=(?:android\\.os\\.)?SystemClock::elapsedRealtime")) != true) out += "nowMs default: ${arg("nowMs")}"
            if (arg("jobStartMs") != "jobStartMs:Long=nowMs()") out += "jobStartMs default: ${arg("jobStartMs")}"
            if (arg("boundMs") != "boundMs:Long=BackfillReChainDecision.PASS_BOUND_MS") out += "boundMs default: ${arg("boundMs")}"
            if (arg("onPassEnds")?.matches(Regex("onPassEnds:\\((?:\\w+:)?List<BackfillWorkerEnd>\\)->Unit=\\{\\}")) != true) out += "onPassEnds default: ${arg("onPassEnds")}"
            if (args.any { it.startsWith("onPassHalt:") || it.startsWith("onPassBoundEnd:") }) out += "a retired callback is still declared"
            return out
        }
        val good = "nowMs: () -> Long = android.os.SystemClock::elapsedRealtime, jobStartMs: Long = nowMs(), " +
            "boundMs: Long = BackfillReChainDecision.PASS_BOUND_MS, onPassEnds: (workerEnds: List<BackfillWorkerEnd>) -> Unit = {}"
        assertEquals(emptyList<String>(), problems(good))
        for ((label, mutant) in listOf(
            "uptime clock" to good.replace("elapsedRealtime", "uptimeMillis"),
            "literal bound" to good.replace("BackfillReChainDecision.PASS_BOUND_MS", "300_000L"),
            "bound times two" to good.replace("PASS_BOUND_MS,", "PASS_BOUND_MS * 2,"),
            "bound halved" to good.replace("PASS_BOUND_MS,", "PASS_BOUND_MS / 2,"),
            "start from zero" to good.replace("jobStartMs: Long = nowMs()", "jobStartMs: Long = 0L"),
            "non-empty default" to good.replace("Unit = {}", "Unit = { println() }"),
            "the retired halt callback" to "$good, onPassHalt: (retryableHalt: Boolean) -> Unit = {}",
        )) {
            assertTrue("planted mutant must be rejected ($label)", problems(mutant).isNotEmpty())
        }
        val src = workerSource()
        val pass = src.substring(src.indexOf("object BackfillPass"))
        val at = pass.indexOf("fun run(")
        assertTrue("BackfillPass.run found", at >= 0)
        assertEquals("the real declaration", emptyList<String>(), problems(balanced(pass, at + "fun run".length, '(', ')')))
    }
    // TA1: doWork's re-chain guard condition is EXACTLY `BackfillReChainDecision.shouldReChainAfterPass(workRemaining, madeProgress,
    //      endedOnBound, isStopped)` (whitespace aside), and the one scheduleContinuation( call lies inside its brace span, after
    //      the retry guard; the call's arguments include, each as a WHOLE argument, `delaySeconds =
    //      BackfillReChainDecision.reChainDelaySeconds(endedOnBound, madeProgress)`, `currentSlot = currentSlot` and `fullSpeed =
    //      fullSpeed`; planted text with a trailing `* 0L` or `+ 1`, swapped gap arguments, the fixed constant, a literal, a
    //      constant slot, a negated or extended guard, the old three-argument guard, or the call outside the braces is rejected.
    // TA2: only a pass that has work left, is not stopped, and either measured something or ran its five minutes enqueues a
    //      successor, and its wait is the one the pass's ending decides (none after five minutes of measuring, a minute
    //      otherwise); a mangled gap would put a minute's pause back after every five minutes of measuring, or an empty request
    //      into a tight loop; a lost slot would let a continuation cancel itself.
    // TA3: L8 as amended; I-AM-5; I-AM-12 as amended; I-AM-15 as amended; section 5 ("retry before re-chain, unchanged"); Logis P1-1.
    @Test
    fun `the successor request is enqueued inside the exact re-chain guard with the gap from the decision`() {
        val wantGuard = "BackfillReChainDecision.shouldReChainAfterPass(workRemaining,madeProgress,endedOnBound,isStopped)"
        val wantGap = "BackfillReChainDecision.reChainDelaySeconds(endedOnBound,madeProgress,anyHalted)"
        fun checks(worker: String): List<String> {
            val problems = mutableListOf<String>()
            val calls = Regex("scheduleContinuation\\(").findAll(worker).toList()
            if (calls.size != 1) return listOf("expected one scheduleContinuation call, found ${calls.size}")
            val guards = Regex("\\bif\\s*\\(").findAll(worker).mapNotNull { m ->
                val cond = balanced(worker, m.range.last, '(', ')')
                if (!squeezed(cond).contains("shouldReChain")) return@mapNotNull null
                val braceAt = worker.indexOf('{', m.range.last + cond.length + 2)
                Triple(cond, braceAt, balanced(worker, braceAt, '{', '}'))
            }.toList()
            if (guards.size != 1) return listOf("expected one re-chain guard, found ${guards.size}")
            val (cond, braceAt, block) = guards.single()
            if (squeezed(cond) != wantGuard) problems += "the guard condition is ${squeezed(cond)}"
            val at = calls.single().range.first
            if (!(at > braceAt && at < braceAt + block.length + 1)) problems += "scheduleContinuation lies outside the guard's braces"
            val retryAt = worker.indexOf("BackfillRetryDecision.shouldRetry(")
            if (!(retryAt in 0 until braceAt)) problems += "the retry guard does not come before the re-chain guard"
            val args = topLevelArgs(argsOfFirstCall(worker, "scheduleContinuation"))
            if ("delaySeconds=gapSeconds" !in args) problems += "no whole argument delaySeconds=gapSeconds in $args"
            // gapSeconds is a val inside the guard whose whole right-hand side is the decision, and is never reassigned.
            if (statementOf(block, "gapSeconds") != wantGap) problems += "gapSeconds is not exactly $wantGap: ${statementOf(block, "gapSeconds")}"
            if (Regex("\\bvar\\s+gapSeconds\\b").containsMatchIn(worker)) problems += "gapSeconds is a var"
            if (Regex("(?<![\\w.])gapSeconds\\s*[-+*/]?=(?!=)").findAll(block).count() != 1) problems += "gapSeconds is assigned more than once"
            if ("currentSlot=currentSlot" !in args) problems += "currentSlot does not reach scheduleContinuation as-is"
            if ("fullSpeed=fullSpeed" !in args) problems += "fullSpeed does not reach scheduleContinuation as-is"
            return problems
        }
        val good = "if (BackfillRetryDecision.shouldRetry(a, b, c)) { return Result.retry() }\n" +
            "if (BackfillReChainDecision.shouldReChainAfterPass(workRemaining, madeProgress, endedOnBound, isStopped)) {\n" +
            "  val gapSeconds = BackfillReChainDecision.reChainDelaySeconds(endedOnBound, madeProgress, anyHalted)\n" +
            "  log(gapSeconds)\n" +
            "  BackfillWorkerInitializer.scheduleContinuation(ctx, fullSpeed = fullSpeed, currentSlot = currentSlot,\n" +
            "    delaySeconds = gapSeconds)\n}\nreturn r"
        assertEquals(emptyList<String>(), checks(good))
        val delay = "BackfillReChainDecision.reChainDelaySeconds(endedOnBound, madeProgress, anyHalted)"
        val passed = "delaySeconds = gapSeconds"
        for ((label, mutant) in listOf(
            "the val times zero" to good.replace("val gapSeconds = $delay", "val gapSeconds = $delay * 0L"),
            "the val plus one" to good.replace("val gapSeconds = $delay", "val gapSeconds = $delay + 1"),
            "swapped gap arguments" to good.replace("val gapSeconds = $delay", "val gapSeconds = BackfillReChainDecision.reChainDelaySeconds(madeProgress, endedOnBound, anyHalted)"),
            "the halt flag dropped to a constant" to good.replace("val gapSeconds = $delay", "val gapSeconds = BackfillReChainDecision.reChainDelaySeconds(endedOnBound, madeProgress, false)"),
            "the fixed constant in the val" to good.replace("val gapSeconds = $delay", "val gapSeconds = BackfillReChainDecision.RECHAIN_DELAY_SECONDS"),
            "a var" to good.replace("val gapSeconds", "var gapSeconds"),
            "reassigned" to good.replace("  log(gapSeconds)", "  gapSeconds = 0L"),
            "the argument times zero" to good.replace(passed, "$passed * 0L"),
            "a literal argument" to good.replace(passed, "delaySeconds = 0L"),
            "the fixed constant argument" to good.replace(passed, "delaySeconds = BackfillReChainDecision.RECHAIN_DELAY_SECONDS"),
            "a constant slot" to good.replace("currentSlot = currentSlot", "currentSlot = null"),
            "a constant mode" to good.replace("fullSpeed = fullSpeed", "fullSpeed = false"),
            "a negated guard" to good.replace("if (BackfillReChainDecision", "if (!BackfillReChainDecision"),
            "an extended guard" to good.replace("isStopped)) {", "isStopped) && false) {"),
            "the old three-argument guard" to good.replace(
                "BackfillReChainDecision.shouldReChainAfterPass(workRemaining, madeProgress, endedOnBound, isStopped)",
                "BackfillReChainDecision.shouldReChain(workRemaining, madeProgress, isStopped)",
            ),
            "the call outside the braces" to ("if (BackfillRetryDecision.shouldRetry(a, b, c)) { return Result.retry() }\n" +
                "if (BackfillReChainDecision.shouldReChainAfterPass(workRemaining, madeProgress, endedOnBound, isStopped)) {\n  log()\n}\n" +
                "BackfillWorkerInitializer.scheduleContinuation(ctx, fullSpeed = fullSpeed, currentSlot = currentSlot, delaySeconds = gapSeconds)\nreturn r"),
        )) {
            assertTrue("planted mutant must be rejected ($label)", checks(mutant).isNotEmpty())
        }
        assertEquals("the real doWork", emptyList<String>(), checks(workerClassFromDoWork()))
    }
    // TA1: doWork's `currentSlot` is a val whose whole right-hand side is `inputData.getString(BackfillWorkerInitializer.
    //      KEY_CONTINUATION_SLOT)`, declared once; planted text with a null constant (with a type annotation), another key, a
    //      var, or a fallback `?: SLOT_A` is rejected.
    // TA2: a continuation hands over to the OTHER slot than the one it runs under, so it never replaces its own request; a slot
    //      read as null every time would always target slot A and cancel the request it is running under, and the chain
    //      would die after one hop.
    // TA3: the self-cancelling-continuation cure (BackfillWorkerInitializer.CONTINUATION_WORK_NAME_A KDoc); L8; Logis P1-1.
    @Test
    fun `doWork reads the slot it runs under from its own input data`() {
        fun problems(body: String): List<String> {
            val out = mutableListOf<String>()
            if (statementOf(body, "currentSlot") != "inputData.getString(BackfillWorkerInitializer.KEY_CONTINUATION_SLOT)") {
                out += "currentSlot is not exactly inputData.getString(KEY_CONTINUATION_SLOT): ${statementOf(body, "currentSlot")}"
            }
            if (Regex("\\b(?:val|var)\\s+currentSlot\\b").findAll(body).count() != 1) out += "currentSlot is not declared exactly once"
            if (Regex("\\bvar\\s+currentSlot\\b").containsMatchIn(body)) out += "currentSlot is a var"
            return out
        }
        val good = "val jobStartMs = x()\nval currentSlot = inputData.getString(BackfillWorkerInitializer.KEY_CONTINUATION_SLOT)\nval db = y()"
        assertEquals(emptyList<String>(), problems(good))
        for ((label, mutant) in listOf(
            "a null constant" to good.replace("val currentSlot = inputData.getString(BackfillWorkerInitializer.KEY_CONTINUATION_SLOT)", "val currentSlot: String? = null"),
            "a null constant without a type" to good.replace("inputData.getString(BackfillWorkerInitializer.KEY_CONTINUATION_SLOT)", "null"),
            "another key" to good.replace("KEY_CONTINUATION_SLOT", "OTHER_KEY"),
            "a fallback to slot A" to good.replace("KEY_CONTINUATION_SLOT)", "KEY_CONTINUATION_SLOT) ?: BackfillWorkerInitializer.SLOT_A"),
            "a var" to good.replace("val currentSlot", "var currentSlot"),
            "declared twice" to (good + "\nval currentSlot = null"),
        )) {
            assertTrue("planted mutant must be rejected ($label)", problems(mutant).isNotEmpty())
        }
        assertEquals("the real doWork", emptyList<String>(), problems(doWorkBody()))
    }

    // TA1: scheduleContinuation's body: `constraints` is exactly `buildBackfillConstraints(fullSpeed)`; `targetSlot` is exactly
    //      `nextContinuationSlot(currentSlot)`; setConstraints( takes exactly `constraints`; setInputData( takes exactly
    //      `workDataOf(KEY_CONTINUATION_SLOT to targetSlot)`; enqueueUniqueWork( takes exactly (continuationWorkNameForSlot(targetSlot),
    //      ExistingWorkPolicy.REPLACE, request); planted text with `currentSlot ?: SLOT_A`, a work name taken from currentSlot,
    //      constraints built for a constant mode, KEEP, or a literal slot in the input data is rejected.
    // TA2: a successor goes to the other slot under that slot's own name, carries the politeness constraints the listener's mode
    //      asks for, replaces whatever was pending there, and tells its worker which slot it occupies: a slip in any of these
    //      leaves a chain that cancels itself, wakes a High-Speed phone only on the charger, or loses its place.
    // TA3: the rotating-slot cure; Unbidden Level Wave 1 (the continuation carries the same constraint set); Logis P1-1.
    @Test
    fun `scheduleContinuation targets the other slot, by its own name, with the mode's constraints, replacing, and records the slot`() {
        fun problems(body: String): List<String> {
            val out = mutableListOf<String>()
            if (statementOf(body, "constraints") != "buildBackfillConstraints(fullSpeed)") out += "constraints: ${statementOf(body, "constraints")}"
            if (statementOf(body, "targetSlot") != "nextContinuationSlot(currentSlot)") out += "targetSlot: ${statementOf(body, "targetSlot")}"
            if (squeezed(argsOfFirstCall(body, "setConstraints")) != "constraints") out += "setConstraints is not exactly (constraints)"
            if (!Regex("^workDataOf\\(\\s*KEY_CONTINUATION_SLOT\\s+to\\s+targetSlot\\s*\\)$").matches(argsOfFirstCall(body, "setInputData").trim())) {
                out += "setInputData is not exactly workDataOf(KEY_CONTINUATION_SLOT to targetSlot): ${argsOfFirstCall(body, "setInputData").trim()}"
            }
            val enqueue = topLevelArgs(argsOfFirstCall(body, "enqueueUniqueWork"))
            if (enqueue != listOf("continuationWorkNameForSlot(targetSlot)", "ExistingWorkPolicy.REPLACE", "request")) out += "enqueueUniqueWork arguments: $enqueue"
            return out
        }
        val good = "val appContext = context.applicationContext\n" +
            "val constraints = buildBackfillConstraints(fullSpeed)\n" +
            "val targetSlot = nextContinuationSlot(currentSlot)\n" +
            "val request = OneTimeWorkRequestBuilder<BackfillWorker>()\n" +
            "    .setInitialDelay(delaySeconds, TimeUnit.SECONDS)\n" +
            "    .setConstraints(constraints)\n" +
            "    .setInputData(workDataOf(KEY_CONTINUATION_SLOT to targetSlot))\n" +
            "    .build()\n" +
            "WorkManager.getInstance(appContext)\n" +
            "    .enqueueUniqueWork(continuationWorkNameForSlot(targetSlot), ExistingWorkPolicy.REPLACE, request)\n"
        assertEquals(emptyList<String>(), problems(good))
        for ((label, mutant) in listOf(
            "the slot fallback instead of the rotation" to good.replace("nextContinuationSlot(currentSlot)", "currentSlot ?: SLOT_A"),
            "the current slot as the target" to good.replace("nextContinuationSlot(currentSlot)", "currentSlot"),
            "the name from the current slot" to good.replace("continuationWorkNameForSlot(targetSlot)", "continuationWorkNameForSlot(currentSlot)"),
            "a fixed name" to good.replace("continuationWorkNameForSlot(targetSlot)", "CONTINUATION_WORK_NAME_A"),
            "constraints for a constant mode" to good.replace("buildBackfillConstraints(fullSpeed)", "buildBackfillConstraints(false)"),
            "constraints for the inverse mode" to good.replace("buildBackfillConstraints(fullSpeed)", "buildBackfillConstraints(!fullSpeed)"),
            "the constraints not applied" to good.replace(".setConstraints(constraints)", ".setConstraints(Constraints.NONE)"),
            "KEEP" to good.replace("ExistingWorkPolicy.REPLACE", "ExistingWorkPolicy.KEEP"),
            "APPEND" to good.replace("ExistingWorkPolicy.REPLACE", "ExistingWorkPolicy.APPEND"),
            "a literal slot in the input data" to good.replace("KEY_CONTINUATION_SLOT to targetSlot", "KEY_CONTINUATION_SLOT to SLOT_A"),
            "the current slot in the input data" to good.replace("KEY_CONTINUATION_SLOT to targetSlot", "KEY_CONTINUATION_SLOT to currentSlot"),
            "another request enqueued" to good.replace("ExistingWorkPolicy.REPLACE, request)", "ExistingWorkPolicy.REPLACE, otherRequest)"),
        )) {
            assertTrue("planted mutant must be rejected ($label)", problems(mutant).isNotEmpty())
        }
        val src = source("data/loudness/scan/BackfillWorkerInitializer.kt")
        assertEquals("the real scheduleContinuation", emptyList<String>(), problems(functionBody(src, "scheduleContinuation")))
    }

    // TA1: in doWork, `fullSpeed` is a val whose whole right-hand side is `[<store>.]readFullSpeedEnabledOnce(applicationContext)` and
    //      `acquisitionEnabled` a val whose whole right-hand side is `[<store>.]readAcquisitionEnabledOnce(applicationContext)`, each
    //      declared once; planted text with `|| true`, `&& false`, a negation, crossed readers, or a constant is rejected.
    // TA2: a listener who switched measurement off is not measured at; one who runs High-Speed gets High-Speed's constraints on every
    //      successor: a doctored consent or mode read would measure against the listener's word or strip the mode.
    // TA3: Unbidden Level INV-19 (consent re-read at every pass start); Unbidden Level section 9.3; Logis P2-2.
    @Test
    fun `doWork reads full-speed and consent each from its own reader and nothing else`() {
        fun problems(body: String): List<String> {
            val out = mutableListOf<String>()
            if (!assignedFrom(body, "fullSpeed", "readFullSpeedEnabledOnce")) out += "fullSpeed is not exactly its reader"
            if (!assignedFrom(body, "acquisitionEnabled", "readAcquisitionEnabledOnce")) out += "acquisitionEnabled is not exactly its reader"
            for (name in listOf("fullSpeed", "acquisitionEnabled")) {
                if (statementOf(body, name)?.endsWith("(applicationContext)") != true) out += "$name's reader is not given applicationContext"
            }
            return out
        }
        val good = "val fullSpeed = com.example.Store\n    .readFullSpeedEnabledOnce(applicationContext)\n\n" +
            "val acquisitionEnabled = com.example.Store\n    .readAcquisitionEnabledOnce(applicationContext)\n"
        assertEquals(emptyList<String>(), problems(good))
        for ((label, mutant) in listOf(
            "full-speed or true" to good.replace("readFullSpeedEnabledOnce(applicationContext)", "readFullSpeedEnabledOnce(applicationContext) || true"),
            "consent or true" to good.replace("readAcquisitionEnabledOnce(applicationContext)", "readAcquisitionEnabledOnce(applicationContext) || true"),
            "consent and false" to good.replace("readAcquisitionEnabledOnce(applicationContext)", "readAcquisitionEnabledOnce(applicationContext) && false"),
            "consent on a continuation line" to good.replace("readAcquisitionEnabledOnce(applicationContext)", "readAcquisitionEnabledOnce(applicationContext)\n    || true"),
            "full-speed negated" to good.replace("val fullSpeed = com.example.Store\n    .read", "val fullSpeed = !com.example.Store\n    .read"),
            "crossed readers" to good.replace("readFullSpeedEnabledOnce", "TMP").replace("readAcquisitionEnabledOnce", "readFullSpeedEnabledOnce").replace("TMP", "readAcquisitionEnabledOnce"),
            "a constant mode" to good.replace("val fullSpeed = com.example.Store\n    .readFullSpeedEnabledOnce(applicationContext)", "val fullSpeed = false"),
        )) {
            assertTrue("planted mutant must be rejected ($label)", problems(mutant).isNotEmpty())
        }
        assertEquals("the real doWork", emptyList<String>(), problems(doWorkBody()))
    }

    // TA1: between the BackfillPass.run( call's closing parenthesis and the re-chain guard, doWork contains exactly one `return`, the
    //      retry guard's own `return Result.retry()` inside that guard's braces; planted text with an early return before the retry
    //      guard (a stopped-pass shortcut), a second return after it, or a retry that is not inside its guard is rejected.
    // TA3: I-AM-4 (retry first, then re-chain); I-AM-12 as amended; L8 as amended (nothing may swallow a successor); Logis P2-3.
    // TA2: a pass that has work left and ran its five minutes always reaches the re-chain decision: no early return can drop the
    //      successor and leave the listener's measurement stalled.
    @Test
    fun `no return sits between the pass and the re-chain guard except the retry guard's own`() {
        fun problems(body: String): List<String> {
            val out = mutableListOf<String>()
            val runAt = body.indexOf("BackfillPass.run(")
            if (runAt < 0) return listOf("no BackfillPass.run call")
            val runOpen = runAt + "BackfillPass.run".length
            val after = body.substring(runOpen + balanced(body, runOpen, '(', ')').length + 2)
            val retryGuard = Regex("\\bif\\s*\\(\\s*BackfillRetryDecision\\.shouldRetry\\(").find(after) ?: return listOf("no retry guard")
            val reChainGuard = Regex("\\bif\\s*\\(\\s*BackfillReChainDecision\\.shouldReChainAfterPass\\(").find(after) ?: return listOf("no re-chain guard")
            val cond = balanced(after, retryGuard.range.last, '(', ')')
            val braceAt = after.indexOf('{', retryGuard.range.last + cond.length + 2)
            val block = balanced(after, braceAt, '{', '}')
            val region = after.substring(0, reChainGuard.range.first)
            val returns = Regex("\\breturn\\b").findAll(region).toList()
            if (returns.size != 1) out += "expected exactly one return before the re-chain guard, found ${returns.size}"
            val only = returns.firstOrNull()
            if (only != null && !(only.range.first > braceAt && only.range.first < braceAt + block.length + 1)) out += "the return is not inside the retry guard's braces"
            if (!Regex("return\\s+Result\\.retry\\(\\)").containsMatchIn(block)) out += "the retry guard does not return Result.retry()"
            return out
        }
        val good = "val r = BackfillPass.run(a = 1)\nval x = 1\n" +
            "if (BackfillRetryDecision.shouldRetry(a, b, c)) {\n  log()\n  return Result.retry()\n}\n" +
            "if (BackfillReChainDecision.shouldReChainAfterPass(a, b, c, d)) { go() }\nreturn r\n"
        assertEquals(emptyList<String>(), problems(good))
        for ((label, mutant) in listOf(
            "an early return before the retry guard" to good.replace("val x = 1", "if (isStopped) return Result.success()"),
            "a second return after the retry guard" to good.replace("if (BackfillReChainDecision", "if (x) return r\nif (BackfillReChainDecision"),
            "the retry returned outside its guard" to good.replace("  return Result.retry()\n}", "}\nreturn Result.retry()"),
            "no retry return" to good.replace("return Result.retry()", "log()"),
            "a labelled return" to good.replace("val x = 1", "if (z) return@run"),
        )) {
            assertTrue("planted mutant must be rejected ($label)", problems(mutant).isNotEmpty())
        }
        assertEquals("the real doWork", emptyList<String>(), problems(workerClassFromDoWork()))
    }

    // TA1: in workerLoop's body the governor's `ScanGovernor.decide(` precedes the `budgetExceeded(` call, which precedes
    //      `cursor.next()`; the budget call's arguments are exactly (jobStartMs, nowMs(), boundMs) and it is the condition of an
    //      `if` that returns BackfillWorkerEnd.Bound; planted text with the order swapped or with start and now swapped is rejected.
    // TA2: a phone too hot to measure that is also past its five minutes is retried by the system rather than dropped as a clean
    //      bound end, and no track is claimed after the five minutes; claiming first would start a track the pass must not start.
    // TA3: L7; I-AM-10; I-AM-14 (the governor first); section 5 ("the check, at the existing stop site, after the governor").
    @Test
    fun `workerLoop checks the governor, then the bound, then claims`() {
        fun problems(loop: String): List<String> {
            val out = mutableListOf<String>()
            val decide = loop.indexOf("ScanGovernor.decide(")
            val budget = loop.indexOf("budgetExceeded(")
            val claim = loop.indexOf("cursor.next()")
            if (decide < 0 || budget < 0 || claim < 0) return listOf("a call is missing: decide=$decide budget=$budget claim=$claim")
            if (!(decide < budget && budget < claim)) out += "order must be decide < budgetExceeded < cursor.next()"
            if (squeezed(argsOfFirstCall(loop, "budgetExceeded")) != "jobStartMs,nowMs(),boundMs") out += "budgetExceeded arguments"
            val tail = loop.substring(budget + "budgetExceeded(".length + argsOfFirstCall(loop, "budgetExceeded").length)
            if (!Regex("^\\)\\s*\\)\\s*\\{?\\s*return\\s+BackfillWorkerEnd\\.Bound\\b").containsMatchIn(tail)) out += "the check does not return Bound"
            if (!Regex("\\bif\\s*\\(\\s*(?:EnrichmentPassTiming\\.)?budgetExceeded\\(").containsMatchIn(loop)) out += "not the bare condition of an if"
            return out
        }
        val good = "val v = ScanGovernor.decide(a, b)\nif (v is Halt) return BackfillWorkerEnd.Halted(v.reason)\n" +
            "if (EnrichmentPassTiming.budgetExceeded(jobStartMs, nowMs(), boundMs)) return BackfillWorkerEnd.Bound\n" +
            "val id = cursor.next() ?: return BackfillWorkerEnd.Exhausted"
        assertEquals(emptyList<String>(), problems(good))
        assertTrue("claim before the bound", problems(
            "val v = ScanGovernor.decide(a, b)\nval id = cursor.next()\n" +
                "if (EnrichmentPassTiming.budgetExceeded(jobStartMs, nowMs(), boundMs)) return BackfillWorkerEnd.Bound",
        ).isNotEmpty())
        assertTrue("bound before the governor", problems(
            "if (EnrichmentPassTiming.budgetExceeded(jobStartMs, nowMs(), boundMs)) return BackfillWorkerEnd.Bound\n" +
                "val v = ScanGovernor.decide(a, b)\nval id = cursor.next()",
        ).isNotEmpty())
        assertTrue("start and now swapped", problems(good.replace("jobStartMs, nowMs()", "nowMs(), jobStartMs")).isNotEmpty())
        assertTrue("returns something else", problems(good.replace("return BackfillWorkerEnd.Bound", "return BackfillWorkerEnd.Exhausted")).isNotEmpty())
        assertEquals("the real workerLoop", emptyList<String>(), problems(functionBody(workerSource(), "workerLoop")))
    }

    // TA1: scheduleContinuation's parameter list declares `delaySeconds: Long` with no default, and its body hands exactly that
    //      parameter, in seconds, as the WHOLE first argument of setInitialDelay( and never names RECHAIN_DELAY_SECONDS; planted declarations with a default, and a body
    //      that keeps the fixed constant, are rejected.
    // TA2: every caller must decide its wait, and the wait it decides is the one the request carries: a default (or a body that
    //      kept the 60 seconds) would leave the five-minute handover a minute late with every test green.
    // TA3: L8; I-AM-12; I-AM-15; section 5 ("`scheduleContinuation` takes the gap").
    @Test
    fun `scheduleContinuation requires its gap and feeds it to the request's initial delay`() {
        fun bad(params: String, body: String): List<String> {
            val out = mutableListOf<String>()
            if (!Regex("delaySeconds\\s*:\\s*Long\\b").containsMatchIn(params)) out += "no delaySeconds: Long parameter"
            if (Regex("delaySeconds\\s*:\\s*Long\\s*=").containsMatchIn(params)) out += "delaySeconds has a default"
            if (squeezed(argsOfFirstCall(body, "setInitialDelay")) != "delaySeconds,TimeUnit.SECONDS") out += "setInitialDelay is not exactly (delaySeconds, TimeUnit.SECONDS)"
            if (body.contains("RECHAIN_DELAY_SECONDS")) out += "the body names the fixed constant"
            return out
        }
        assertEquals(emptyList<String>(), bad("c: Context, delaySeconds: Long", ".setInitialDelay(delaySeconds, TimeUnit.SECONDS)"))
        assertTrue(bad("c: Context, delaySeconds: Long = 60L", ".setInitialDelay(delaySeconds, TimeUnit.SECONDS)").isNotEmpty())
        assertTrue(bad("c: Context, delaySeconds: Long", ".setInitialDelay(BackfillReChainDecision.RECHAIN_DELAY_SECONDS, TimeUnit.SECONDS)").isNotEmpty())
        assertTrue(bad("c: Context", ".setInitialDelay(delaySeconds, TimeUnit.SECONDS)").isNotEmpty())
        assertTrue(bad("c: Context, delaySeconds: Long", ".setInitialDelay(delaySeconds * 0, TimeUnit.SECONDS)").isNotEmpty())
        assertTrue(bad("c: Context, delaySeconds: Long", ".setInitialDelay(delaySeconds, TimeUnit.MINUTES)").isNotEmpty())
        assertTrue(bad("c: Context, delaySeconds: Long", ".setInitialDelay(delaySeconds + 60, TimeUnit.SECONDS)").isNotEmpty())

        val src = source("data/loudness/scan/BackfillWorkerInitializer.kt")
        val at = src.indexOf("fun scheduleContinuation(")
        assertTrue("scheduleContinuation found", at >= 0)
        val params = balanced(src, at + "fun scheduleContinuation".length, '(', ')')
        assertEquals("the real declaration and body", emptyList<String>(), bad(params, functionBody(src, "scheduleContinuation")))
    }

    // --- Gate three (L11, L12, L15, L15a; I-AM-18 to I-AM-23) ------------------------------------------------------------

    private fun seamSource(): String = source("data/enrichment/EnrichmentFingerprintTapWiring.kt")

    private fun holdSource(): String = source("data/loudness/scan/MeasurementCpuHold.kt")

    /** The text of BackfillPass.run's parameter list. */
    private fun runParams(src: String): String {
        val at = src.indexOf("suspend fun run(")
        require(at >= 0) { "BackfillPass.run not found" }
        return balanced(src, at + "suspend fun run".length, '(', ')')
    }

    private fun runBody(src: String): String = functionBody(src, "run")

    /** Each `try { }` in [body] with its `finally { }` body (null when none), skipping any catch clauses between. */
    private fun tryFinallyPairs(body: String): List<Pair<String, String?>> {
        val out = mutableListOf<Pair<String, String?>>()
        for (m in Regex("\\btry\\s*\\{").findAll(body)) {
            val open = m.range.last
            val tryBody = balanced(body, open, '{', '}')
            var i = open + tryBody.length + 2
            var fin: String? = null
            while (true) {
                while (i < body.length && body[i].isWhitespace()) i++
                if (body.startsWith("catch", i)) {
                    val p = body.indexOf('(', i)
                    val pe = p + balanced(body, p, '(', ')').length + 2
                    val b = body.indexOf('{', pe)
                    i = b + balanced(body, b, '{', '}').length + 2
                } else if (body.startsWith("finally", i)) {
                    val b = body.indexOf('{', i)
                    fin = balanced(body, b, '{', '}')
                    break
                } else break
            }
            out += tryBody to fin
        }
        return out
    }

    // TA1: in the stripped source of the library arm, the ONE call to measureWithOptionalFingerprintTap carries the argument
    //      `cancelDecoderOnCancellation = true` as a whole top-level argument; planted calls that omit it, pass false, pass a
    //      variable, negate it, or name it twice are rejected by the same reader.
    // TA2: a stopped library measurement actually stops its track in decode; with the argument dropped or flipped the whole bridge
    //      is dead while the seam's own tests still pass.
    // TA3: L11 ("only the library arm sets it"); I-AM-18.
    @Test
    fun `the library arm passes the bridge parameter on`() {
        fun on(call: String): Boolean =
            topLevelArgs(call).count { it == "cancelDecoderOnCancellation=true" } == 1 &&
                topLevelArgs(call).count { it.contains("cancelDecoderOnCancellation") } == 1
        assertTrue(on("decoder = d, songId = 1, cancelDecoderOnCancellation = true,"))
        assertFalse("omitted", on("decoder = d, songId = 1,"))
        assertFalse("false", on("decoder = d, cancelDecoderOnCancellation = false,"))
        assertFalse("a variable", on("decoder = d, cancelDecoderOnCancellation = flag,"))
        assertFalse("twice", on("cancelDecoderOnCancellation = true, cancelDecoderOnCancellation = true,"))
        assertFalse("negated", on("cancelDecoderOnCancellation = !true,"))
        val src = workerSource()
        assertEquals("one call in the library arm", 1, Regex("measureWithOptionalFingerprintTap\\(").findAll(src).count())
        assertTrue("the real call", on(argsOfFirstCall(src, "measureWithOptionalFingerprintTap")))
    }

    // TA1: the queue scanner's source and the fingerprint worker's source do not name `cancelDecoderOnCancellation` at all (comments
    //      stripped); a planted call text that names it is rejected by the same check.
    // TA2: the playing queue's measurement and the enrichment worker are never interrupted by a coroutine cancel they used to ride out.
    // TA3: L11 ("the queue scanner and the fingerprint worker behave exactly as before"); I-AM-19.
    @Test
    fun `the queue scanner and the fingerprint worker do not pass the bridge parameter`() {
        fun names(src: String) = src.contains("cancelDecoderOnCancellation")
        assertTrue(names("measureWithOptionalFingerprintTap(decoder = d, cancelDecoderOnCancellation = true)"))
        assertFalse(names("measureWithOptionalFingerprintTap(decoder = d)"))
        for (path in listOf("data/loudness/scan/QueueDomainScanner.kt", "data/enrichment/EnrichmentFingerprintWorker.kt")) {
            val src = source(path)
            assertTrue("$path still calls the seam", src.contains("measureWithOptionalFingerprintTap("))
            assertFalse("$path must not name the bridge parameter", names(src))
        }
    }

    // TA1: the seam declares `cancelDecoderOnCancellation: Boolean = false`; inside the `if (cancelDecoderOnCancellation)` block
    //      `ensureActive()` precedes `suspendCancellableCoroutine`, and the cancellation handler's whole body is `decoder.cancel()`;
    //      planted texts with a true default, no default, no ensureActive, ensureActive after the bridge, or a different handler
    //      are rejected.
    // TA2: a stop that lands just before a track begins starts no decode of it, and a stop reaches the decoder that matters.
    // TA3: L11 ("off by default"; the Engine's bridge shape); I-AM-19.
    @Test
    fun `the seam's bridge is off by default, ensures the caller is active first and cancels the decoder on cancellation`() {
        fun problems(params: String, ifBody: String): List<String> {
            val out = mutableListOf<String>()
            if (!Regex("cancelDecoderOnCancellation\\s*:\\s*Boolean\\s*=\\s*false\\b").containsMatchIn(params)) out += "default is not false"
            val ensure = ifBody.indexOf("ensureActive()")
            val bridge = ifBody.indexOf("suspendCancellableCoroutine")
            if (ensure < 0) out += "no ensureActive"
            if (bridge < 0) out += "no suspendCancellableCoroutine"
            if (ensure >= 0 && bridge >= 0 && ensure > bridge) out += "ensureActive after the bridge"
            val handler = Regex("invokeOnCancellation\\s*\\{").find(ifBody)
            if (handler == null) out += "no handler"
            else if (squeezed(balanced(ifBody, handler.range.last, '{', '}')) != "decoder.cancel()") out += "handler is not decoder.cancel()"
            return out
        }
        val goodBody = "currentCoroutineContext().ensureActive()\nsuspendCancellableCoroutine { cont -> cont.invokeOnCancellation { decoder.cancel() } }"
        assertEquals(emptyList<String>(), problems("a: Int, cancelDecoderOnCancellation: Boolean = false,", goodBody))
        assertTrue(problems("cancelDecoderOnCancellation: Boolean = true", goodBody).isNotEmpty())
        assertTrue(problems("cancelDecoderOnCancellation: Boolean", goodBody).isNotEmpty())
        assertTrue(problems("cancelDecoderOnCancellation: Boolean = false", goodBody.replace("currentCoroutineContext().ensureActive()\n", "")).isNotEmpty())
        assertTrue(problems("cancelDecoderOnCancellation: Boolean = false", "suspendCancellableCoroutine { cont -> cont.invokeOnCancellation { decoder.cancel() } }\nensureActive()").isNotEmpty())
        assertTrue(problems("cancelDecoderOnCancellation: Boolean = false", goodBody.replace("decoder.cancel()", "")).isNotEmpty())
        assertTrue(problems("cancelDecoderOnCancellation: Boolean = false", goodBody.replace("decoder.cancel()", "tap.close()")).isNotEmpty())

        val src = seamSource()
        val at = src.indexOf("suspend fun measureWithOptionalFingerprintTap(")
        val params = balanced(src, at + "suspend fun measureWithOptionalFingerprintTap".length, '(', ')')
        val body = functionBody(src, "measureWithOptionalFingerprintTap")
        val ifAt = Regex("if\\s*\\(\\s*cancelDecoderOnCancellation\\s*\\)\\s*\\{").find(body)
        assertNotNull("the bridge's if", ifAt)
        assertEquals("the real seam", emptyList<String>(), problems(params, balanced(body, ifAt!!.range.last, '{', '}')))
    }

    // TA1: in doWork, the one BackfillPass.run call carries `cpuHold = AndroidMeasurementCpuHold(applicationContext)` as a whole
    //      top-level argument; planted calls that omit it, pass the no-op, share a holder through a property or use another
    //      context are rejected.
    // TA2: on a real device the library measurement keeps the processor awake while a High-Speed pass measures; with the default left
    //      in place every JVM test passes and the feature is silently dead.
    // TA3: L15 ("injected into BackfillPass.run"); I-AM-23 (one holder per doWork call).
    @Test
    fun `doWork passes a fresh production holder into the pass`() {
        fun ok(args: String): Boolean =
            topLevelArgs(args).count { it == "cpuHold=AndroidMeasurementCpuHold(applicationContext)" } == 1
        assertTrue(ok("songDao = d, cpuHold = AndroidMeasurementCpuHold(applicationContext),"))
        assertFalse("omitted", ok("songDao = d,"))
        assertFalse("the no-op", ok("cpuHold = NoOpMeasurementCpuHold,"))
        assertFalse("a shared property", ok("cpuHold = sharedHold,"))
        assertFalse("another context", ok("cpuHold = AndroidMeasurementCpuHold(somethingElse),"))
        assertTrue("the real doWork", ok(argsOfFirstCall(doWorkBody(), "BackfillPass.run")))
    }

    // TA1: in BackfillPass.run the hold's release appears exactly once, as the WHOLE body of the finally of the try whose body holds the
    //      coroutineScope (unconditional, no guard, no inner try), not inside that try; and run names no acquire at all (nothing is
    //      taken before the workers start). Planted bodies with the release after the try, inside the try, in a catch, guarded, doubled,
    //      absent, or with an acquire before the scope are rejected.
    // TA2: however the pass ends, the processor is let go; a release on the happy path alone would leave a stopped job holding the
    //      phone awake for its full ten minutes; and a pass that halts at its first governor check never took anything.
    // TA3: L15 ("released ... in a finally on every exit"); I-AM-20; the Regent's ruling on the floor (no take outside the claim site).
    @Test
    fun `the pass releases the hold unconditionally in a finally around its workers and acquires nowhere in run`() {
        fun problems(body: String): List<String> {
            val out = mutableListOf<String>()
            val releases = Regex("cpuHold\\.release\\(\\)").findAll(body).count()
            if (releases != 1) out += "release appears $releases times"
            if (Regex("\\bacquire\\s*\\(").containsMatchIn(body)) out += "run names an acquire"
            val pair = tryFinallyPairs(body).firstOrNull { it.first.contains("coroutineScope") }
            if (pair == null) out += "no try around coroutineScope"
            else {
                val fin = pair.second
                if (fin == null) out += "no finally"
                else if (squeezed(fin) != "cpuHold.release()") out += "the finally is not exactly cpuHold.release()"
                if (pair.first.contains("cpuHold.release()")) out += "release inside the try"
            }
            return out
        }
        val good = "try {\n coroutineScope { launch(Dispatchers.IO) { } }\n} finally {\n cpuHold.release()\n}"
        assertEquals(emptyList<String>(), problems(good))
        assertTrue("after the try", problems("try { coroutineScope { } } finally { }\ncpuHold.release()").isNotEmpty())
        assertTrue("inside the try", problems("try { coroutineScope { }\ncpuHold.release() } finally { }").isNotEmpty())
        assertTrue("in a catch", problems("try { coroutineScope { } } catch (e: Exception) { cpuHold.release() } finally { }").isNotEmpty())
        assertTrue("guarded", problems(good.replace("cpuHold.release()\n}", "if (taken) cpuHold.release()\n}")).isNotEmpty())
        assertTrue("wrapped in a try", problems(good.replace("cpuHold.release()\n}", "try { cpuHold.release() } catch (e: Exception) { }\n}")).isNotEmpty())
        assertTrue("absent", problems("try { coroutineScope { } } finally { }").isNotEmpty())
        assertTrue("twice", problems(good + "\ncpuHold.release()").isNotEmpty())
        assertTrue("a take before the scope", problems("cpuHold.acquire(1L)\n" + good).isNotEmpty())
        assertTrue("try not around the scope", problems("try { x() } finally { cpuHold.release() }\ncoroutineScope { }").isNotEmpty())
        assertEquals("the real run", emptyList<String>(), problems(runBody(workerSource())))
    }

    // TA1: workerLoop names the hold at exactly one site: one `cpuHold.acquire(MeasurementCpuHoldPolicy.TIMEOUT_MS)` and one
    //      `cpuHold.release()`, both inside the braces of the one `if (fullSpeed)` block, whose condition on the battery is
    //      `MeasurementCpuHoldPolicy.mayHold(inputs.batteryLevelPercent)` choosing acquire (true) or release (else); and that block
    //      sits after `cursor.next()` and before the per-track `measureOneBackfillTrack(`. Planted bodies with a second site, an
    //      unguarded site, a different argument, a swapped branch, the site before the claim or after the measure are rejected.
    // TA2: the processor is held only while a claimed track is about to be measured on a High-Speed pass, taken or kept only at or
    //      above the floor, and dropped below it.
    // TA3: L15, L16; I-AM-20, I-AM-21 (guarded by fullSpeed alone), I-AM-22; the Regent's ruling on the floor. Re-anchored by
    //      the Rite of the Common Measure (L1): the DSD-only check it once also sat after is gone.
    @Test
    fun `the hold has one site in workerLoop under if fullSpeed, after the claim and before the measure`() {
        fun problems(body: String): List<String> {
            val out = mutableListOf<String>()
            if (Regex("cpuHold\\.acquire\\(").findAll(body).count() != 1) out += "acquire count"
            if (Regex("cpuHold\\.release\\(\\)").findAll(body).count() != 1) out += "release count"
            val ifAt = Regex("if\\s*\\(\\s*fullSpeed\\s*\\)\\s*\\{").find(body)
            if (ifAt == null) { out += "no if (fullSpeed) block"; return out }
            val block = balanced(body, ifAt.range.last, '{', '}')
            val sq = squeezed(block)
            if (sq != "if(MeasurementCpuHoldPolicy.mayHold(inputs.batteryLevelPercent)){cpuHold.acquire(MeasurementCpuHoldPolicy.TIMEOUT_MS)}else{cpuHold.release()}") out += "site shape: $sq"
            val claim = body.indexOf("cursor.next()")
            val measure = body.indexOf("measureOneBackfillTrack(")
            if (claim < 0 || measure < 0) out += "anchors missing" else if (!(claim < ifAt.range.first && ifAt.range.first < measure)) out += "site order"
            return out
        }
        val site = "if (fullSpeed) {\n if (MeasurementCpuHoldPolicy.mayHold(inputs.batteryLevelPercent)) {\n cpuHold.acquire(MeasurementCpuHoldPolicy.TIMEOUT_MS)\n } else {\n cpuHold.release()\n }\n}\n"
        val good = "val s = cursor.next()\nval c = byId[s] ?: continue\n" + site + "measureOneBackfillTrack(c)"
        assertEquals(emptyList<String>(), problems(good))
        assertTrue("unguarded", problems(good.replace("if (fullSpeed) {", "if (true) {")).isNotEmpty())
        assertTrue("guarded by something else", problems(good.replace("if (fullSpeed) {", "if (fullSpeed && charging) {")).isNotEmpty())
        assertTrue("another argument", problems(good.replace("inputs.batteryLevelPercent", "inputs.isCharging")).isNotEmpty())
        assertTrue("swapped", problems(good.replace("cpuHold.acquire(MeasurementCpuHoldPolicy.TIMEOUT_MS)", "cpuHold.release()").replace("} else {\n cpuHold.release()", "} else {\n cpuHold.acquire(MeasurementCpuHoldPolicy.TIMEOUT_MS)")).isNotEmpty())
        assertTrue("charging exception", problems(good.replace("mayHold(inputs.batteryLevelPercent)", "mayHold(inputs.batteryLevelPercent) || inputs.isCharging")).isNotEmpty())
        assertTrue("a second site", problems(good + "\ncpuHold.acquire(1L)").isNotEmpty())
        assertTrue("before the claim", problems(site + good.replace(site, "")).isNotEmpty())
        assertTrue("after the measure", problems(good.replace(site, "").plus("\n").plus(site)).isNotEmpty())
        assertEquals("the real workerLoop", emptyList<String>(), problems(functionBody(workerSource(), "workerLoop")))
    }

    // TA1: BackfillWorker.kt (comments and strings blanked) names no `isDsdWindowOpen`, and workerLoop's body names no `isDsd` at
    //      all; planted text with the old check, or a DSD condition under another name, is rejected, and a loop without one accepted.
    // TA2: a DSD track is measured whenever a PCM track would be: with music playing, with the screen on, and off the charger under
    //      High-Speed Measurement, so the count no longer stops short of the library's DSD tracks at "Waiting to resume".
    // TA3: Rite of the Common Measure L1 (the DSD-only gate is gone; a DSD candidate reaches the measure on the general governor
    //      verdict alone) and L2 (DSD is only ordered last, in BackfillOrderingCascade, never filtered in the loop).
    @Test
    fun `workerLoop has no DSD-only admission check`() {
        fun problems(file: String, loop: String): List<String> {
            val out = mutableListOf<String>()
            if (file.contains("isDsdWindowOpen")) out += "the file names isDsdWindowOpen"
            if (Regex("\\bisDsd\\b").containsMatchIn(loop)) out += "workerLoop reads isDsd"
            return out
        }
        val loop = "val id = cursor.next() ?: return BackfillWorkerEnd.Exhausted\nval c = byId[id] ?: continue\nmeasureOneBackfillTrack(c)"
        assertEquals(emptyList<String>(), problems(loop, loop))
        val oldGate = loop.replace("measureOneBackfillTrack(c)", "if (c.isDsd && !isDsdWindowOpen(i)) { continue }\nmeasureOneBackfillTrack(c)")
        assertTrue("the old check", problems(oldGate, oldGate).isNotEmpty())
        val renamed = loop.replace("measureOneBackfillTrack(c)", "if (c.isDsd && !idle(i)) { continue }\nmeasureOneBackfillTrack(c)")
        assertTrue("a DSD check under another name", problems(renamed, renamed).isNotEmpty())
        val src = workerSource()
        assertEquals("the real BackfillWorker.kt", emptyList<String>(), problems(src, functionBody(src, "workerLoop")))
    }

    // TA1: BackfillPass.run launches its workers with `launch(Dispatchers.IO)` and no bare `launch {`, and declares no worker
    //      dispatcher parameter; planted bodies with a bare launch, the Default dispatcher, or an injected dispatcher are rejected.
    // TA2: a restarted pass always finds a thread for its first line instead of queueing behind decodes of a stopped pass on the shared
    //      default pool, so the successor request is not starved.
    // TA3: L12 (the workers run on Dispatchers.IO).
    @Test
    fun `the pass's workers launch on Dispatchers IO`() {
        fun problems(params: String, body: String): List<String> {
            val out = mutableListOf<String>()
            if (!Regex("\\blaunch\\s*\\(\\s*Dispatchers\\.IO\\s*\\)\\s*\\{").containsMatchIn(body)) out += "workers not launched on Dispatchers.IO"
            if (Regex("\\blaunch\\s*\\{").containsMatchIn(body)) out += "a bare launch remains"
            if (Regex("\\blaunch\\s*\\((?!\\s*Dispatchers\\.IO\\s*\\))").containsMatchIn(body)) out += "a launch on another dispatcher"
            if (params.contains("Dispatcher")) out += "a dispatcher parameter remains"
            return out
        }
        val body = "coroutineScope { repeat(n) { launch(Dispatchers.IO) { w() } } }"
        assertEquals(emptyList<String>(), problems("a: Int,", body))
        assertTrue(problems("a: Int,", "coroutineScope { repeat(n) { launch { w() } } }").isNotEmpty())
        assertTrue(problems("a: Int,", "coroutineScope { repeat(n) { launch(Dispatchers.Default) { w() } } }").isNotEmpty())
        assertTrue(problems("a: Int,", "coroutineScope { repeat(n) { launch(workerDispatcher) { w() } } }").isNotEmpty())
        assertTrue(problems("workerDispatcher: CoroutineDispatcher = Dispatchers.IO,", body).isNotEmpty())
        val src = workerSource()
        assertEquals("the real run", emptyList<String>(), problems(runParams(src), runBody(src)))
    }

    // TA1: the worker body's two functions, workerLoop and measureOneBackfillTrack, contain no `withContext(`, no `Dispatchers.`, no
    //      `launch(`/`async(`/`runBlocking` (nothing can move the decode off the IO workers); planted bodies that wrap the decode in
    //      withContext(Dispatchers.Default), name another dispatcher, or launch a child are rejected, and the real bodies are clean.
    // TA2: the pass's workers stay on the threads L12 gave them, so a restarted pass is not starved; a withContext(Default) inside
    //      the worker would defeat launch(Dispatchers.IO) with every other test green.
    // TA3: L12 (the workers run on Dispatchers.IO); closes the mutant that defeats the launch pin from inside the worker.
    @Test
    fun `nothing in the worker body moves the decode to another dispatcher`() {
        fun problems(body: String): List<String> {
            val out = mutableListOf<String>()
            if (body.contains("withContext(")) out += "withContext"
            if (body.contains("Dispatchers.")) out += "a dispatcher is named"
            if (Regex("\\b(?:launch|async)\\s*[({]").containsMatchIn(body)) out += "a child coroutine"
            if (body.contains("runBlocking")) out += "runBlocking"
            return out
        }
        assertEquals(emptyList<String>(), problems("val r = measureWithOptionalFingerprintTap(a)"))
        assertTrue(problems("val r = withContext(Dispatchers.Default) { measure() }").isNotEmpty())
        assertTrue(problems("withContext(ioDispatcher) { measure() }").isNotEmpty())
        assertTrue(problems("val d = Dispatchers.Default").isNotEmpty())
        assertTrue(problems("launch { measure() }").isNotEmpty())
        assertTrue(problems("async(coroutineContext) { measure() }").isNotEmpty())
        assertTrue(problems("runBlocking { measure() }").isNotEmpty())
        val src = workerSource()
        assertEquals("workerLoop", emptyList<String>(), problems(functionBody(src, "workerLoop")))
        assertEquals("measureOneBackfillTrack", emptyList<String>(), problems(functionBody(src, "measureOneBackfillTrack")))
    }

    // TA1: the production holder's source: a PARTIAL_WAKE_LOCK, setReferenceCounted(false), acquire(timeoutMs) passed through (never
    //      bare), both methods @Synchronized, a release that returns at once when no lock exists and frees only behind `isHeld`,
    //      newWakeLock called exactly once, and a TIMEOUT_MS that evaluates to ten minutes; planted texts with a full wake lock, a
    //      reference-counted lock, a bare acquire(), an unguarded release, a lock created in release, no @Synchronized and a
    //      five-minute timeout are rejected.
    // TA2: the lock is the lightest the platform offers, one release always frees it, nothing is created on the way out, and a
    //      forgotten release still lets go after ten minutes.
    // TA3: L15 (partial, not reference-counted, timed, released behind isHeld); L15a (ten minutes); I-AM-23.
    @Test
    fun `the production holder is a partial, timed, non-counted, synchronized lock created on first acquire`() {
        fun millis(expr: String): Long? {
            val e = expr.replace(Regex("\\s+"), "").replace("_", "")
            return when {
                Regex("^\\d+L?$").matches(e) -> e.trimEnd('L').toLong()
                Regex("^\\d+\\*\\d+\\*\\d+L?$").matches(e) -> e.trimEnd('L').split('*').map { it.toLong() }.reduce { a, b -> a * b }
                e == "TimeUnit.MINUTES.toMillis(10)" -> 600_000L
                else -> null
            }
        }
        fun problems(src: String): List<String> {
            val out = mutableListOf<String>()
            if (!src.contains("PowerManager.PARTIAL_WAKE_LOCK")) out += "not a partial wake lock"
            if (Regex("\\b(?:FULL|SCREEN_DIM|SCREEN_BRIGHT)_WAKE_LOCK").containsMatchIn(src)) out += "a screen lock"
            if (!Regex("setReferenceCounted\\(\\s*false\\s*\\)").containsMatchIn(src)) out += "reference-counted"
            if (Regex("\\.acquire\\(\\s*\\)").containsMatchIn(src)) out += "a bare acquire()"
            if (!Regex("\\w+\\.acquire\\(\\s*timeoutMs\\s*\\)").containsMatchIn(src)) out += "acquire does not pass its timeout"
            if (Regex("@Synchronized\\s+override\\s+fun\\s+(?:acquire|release)\\b").findAll(src).count() != 2) out += "both methods must be @Synchronized"
            val rel = Regex("override\\s+fun\\s+release\\(\\)\\s*\\{").find(src)
            if (rel == null) out += "no release body"
            else {
                val body = squeezed(balanced(src, rel.range.last, '{', '}'))
                if (!body.startsWith("vallock=wakeLock?:return")) out += "release does not return at once without a lock: $body"
                if (!Regex("if\\(lock\\.isHeld\\)\\{lock\\.release\\(\\)").containsMatchIn(body)) out += "release not behind isHeld"
                if (body.contains("newWakeLock")) out += "release creates a lock"
            }
            if (Regex("newWakeLock\\(").findAll(src).count() != 1) out += "newWakeLock not exactly once"
            val t = Regex("const\\s+val\\s+TIMEOUT_MS\\s*:\\s*Long\\s*=\\s*([^\\n]+)").find(src)?.groupValues?.get(1)
            if (t == null || millis(t) != 600_000L) out += "TIMEOUT_MS is not ten minutes: $t"
            return out
        }
        val good = "@Synchronized\noverride fun acquire(timeoutMs: Long) {\n val lock = wakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG).apply { setReferenceCounted(false) }\n lock.acquire(timeoutMs)\n}\n" +
            "@Synchronized\noverride fun release() {\n val lock = wakeLock ?: return\n if (lock.isHeld) {\n lock.release()\n }\n}\n" +
            "const val TIMEOUT_MS: Long = 10 * 60 * 1000L\n"
        assertEquals(emptyList<String>(), problems(good))
        assertTrue("full lock", problems(good.replace("PARTIAL_WAKE_LOCK", "FULL_WAKE_LOCK")).isNotEmpty())
        assertTrue("counted", problems(good.replace("setReferenceCounted(false)", "setReferenceCounted(true)")).isNotEmpty())
        assertTrue("bare acquire", problems(good.replace("lock.acquire(timeoutMs)", "lock.acquire()")).isNotEmpty())
        assertTrue("unguarded release", problems(good.replace("if (lock.isHeld) {\n lock.release()\n }", "lock.release()")).isNotEmpty())
        assertTrue("created in release", problems(good.replace("val lock = wakeLock ?: return", "val lock = wakeLock ?: pm.newWakeLock(1, TAG)")).isNotEmpty())
        assertTrue("not synchronized", problems(good.replaceFirst("@Synchronized\n", "")).isNotEmpty())
        assertTrue("five minutes", problems(good.replace("10 * 60 * 1000L", "5 * 60 * 1000L")).isNotEmpty())
        assertEquals("the real holder", emptyList<String>(), problems(holdSource()))
    }

}
