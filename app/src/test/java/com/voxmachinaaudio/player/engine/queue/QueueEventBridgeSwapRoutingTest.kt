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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pins for the routing `when` at the end of `QueueEventBridge.executeQueueSwapSource`.
 *
 * Six of its seven arms are one line each: a call to a member function that holds the arm's body (`stageFloatSwap`,
 * `stageIntegerSwap`, `stageDsdJoinSwap`, `stageDopSwap`, `stageNativeSwap`, `stageModulatedSwap`). Those bodies end
 * their work with a bare `return`. A `return` there leaves the member function, not `executeQueueSwapSource`; it still
 * ends the swap only because the routing `when` is the last statement of `executeQueueSwapSource` and each arm is
 * nothing but its call. These pins hold exactly those facts.
 *
 * The commit callback those arms are handed is built by one more member function, `buildDrainSwapCommit`, called
 * once in `executeQueueSwapSource` above the routing `when`. The last pin holds that call line and the order of the
 * function's parameters.
 *
 * Attestation standard: `Doctrine/test_attestation_charter.md`. Declared fake (TA3): none; the production
 * `QueueEventBridge.kt` text is read (line endings normalised). Each pin is a function of the text that returns the
 * faults it finds; every test runs it on the real text (no faults) and on in-memory copies with one fact broken
 * (faults), so a pin that could not fail is seen here.
 */
class QueueEventBridgeSwapRoutingTest {

    private val bridge: String by lazy { ShapedBitSources.source("engine/queue/QueueEventBridge.kt").replace("\r\n", "\n") }

    private val header = "    private fun executeQueueSwapSource(command: QueueCommand.SwapSource) {"
    private val routingOpen = "        when (pendingPayload) {"
    private val commonArgs = "command, session, pendingPayload, trackBDurationFrames, pendingGen, pendingTrackName, generationFn, inDrainPhase, commitCallback, stageLocked"
    private val joinArgs = "command, session, pendingPayload, trackBDurationFrames, pendingGen, pendingTrackName, generationFn, commitCallback, stageLocked, ::stageLegacyDsdPcm"
    private val commitArgs = "session, attemptEpoch, inDrainPhase, pendingFromTrack, pendingFromEntryId, pendingTrackName, pendingRequest, " +
        "pendingGen, pendingPayload, pendingSourceMeta, pendingFileDurationMs, pendingDecoderPath, pendingWideOutputTarget"
    private val commitCallOpen = "        val commitCallback = buildDrainSwapCommit("
    private val commitCall = "$commitCallOpen$commitArgs)"
    private val commitHeaderEnd = "    ): (Long) -> Unit {"
    private val stageFunctions = listOf("stageFloatSwap", "stageIntegerSwap", "stageDsdJoinSwap", "stageDopSwap", "stageNativeSwap", "stageModulatedSwap")
    private val expectedArms = listOf(
        "            is SessionPayload.FloatPayload -> stageFloatSwap($commonArgs)",
        "            is SessionPayload.IntegerPayload -> stageIntegerSwap($commonArgs)",
        "            is SessionPayload.DsdJoinPayload -> stageDsdJoinSwap($joinArgs)",
        "            is SessionPayload.DsdPcmFloatPayload -> stageLegacyDsdPcm(pendingPayload)",
        "            is SessionPayload.DopPayload -> stageDopSwap($commonArgs)",
        "            is SessionPayload.NativePayload -> stageNativeSwap($commonArgs)",
        "            is SessionPayload.ModulatedPayload -> stageModulatedSwap($commonArgs)",
    )

    /** The lines of the routing `when` (between its opening and closing lines) and the lines after it up to the function's closing line. */
    private class Routing(val arms: List<String>, val tail: List<String>)

    /**
     * Finds the routing `when`: the LAST `when (pendingPayload) {` at statement indent inside `executeQueueSwapSource`
     * (it is the only one there: the track-length `when` is written over `command.payload`, and the outgoing gate's
     * stands in `buildDrainSwapCommit`). Null when the shape is not found.
     */
    private fun routing(src: String): Routing? {
        val lines = src.lines()
        val start = lines.indexOf(header)
        if (start < 0 || lines.lastIndexOf(header) != start) return null
        val end = (start + 1 until lines.size).firstOrNull { lines[it] == "    }" } ?: return null
        val open = (start until end).lastOrNull { lines[it] == routingOpen } ?: return null
        val close = (open + 1 until end).firstOrNull { lines[it] == "        }" } ?: return null
        return Routing(lines.subList(open + 1, close), lines.subList(close + 1, end))
    }

    private fun isBlankOrComment(line: String) = line.isBlank() || line.trimStart().startsWith("//")

    /** Pin 1: after the routing `when` closes, nothing but blank and `//` lines precedes the function's closing brace. */
    private fun tailFaults(src: String): List<String> {
        val r = routing(src) ?: return listOf("the routing when of executeQueueSwapSource was not found")
        return r.tail.filterNot(::isBlankOrComment).map { "after the routing when: ${it.trim()}" }
    }

    /** Pin 2: the routing `when` holds exactly the seven arm lines, in order, each a single call; nothing else but blank and `//` lines. */
    private fun armFaults(src: String): List<String> {
        val r = routing(src) ?: return listOf("the routing when of executeQueueSwapSource was not found")
        val found = r.arms.filterNot(::isBlankOrComment)
        if (found == expectedArms) return emptyList()
        val faults = found.filterNot { it in expectedArms }.map { "not an expected arm line: ${it.trim()}" } +
            expectedArms.filterNot { it in found }.map { "missing arm line: ${it.trim()}" }
        return faults.ifEmpty { listOf("the seven arm lines are present but not once each in the expected order") }
    }

    /** Pin 3: each of the six functions is declared once and called once in the file (comments blanked). */
    private fun nameFaults(src: String): List<String> {
        val code = ShapedBitSources.code(src)
        return stageFunctions.flatMap { name ->
            val declared = Regex("""\bfun\s+$name\s*\(""").findAll(code).count()
            val named = Regex("""\b$name\b""").findAll(code).count()
            val called = Regex("""(?<![\w.])$name\s*\(""").findAll(code).count() - declared
            listOfNotNull(
                "$name is declared $declared times".takeIf { declared != 1 },
                "$name is called $called times".takeIf { called != 1 },
                "$name is named ${named - declared - called} more times (a reference that is neither the declaration nor the call)".takeIf { named != declared + called },
            )
        }
    }

    /** The declared parameter names of `private fun [name](`, in order: one per line between the header line and its [closing] line. Null when not found. */
    private fun declaredNames(src: String, name: String, closing: String = "    ) {"): List<String>? {
        val lines = src.lines()
        val start = lines.indexOf("    private fun $name(")
        if (start < 0) return null
        val end = (start + 1 until lines.size).firstOrNull { lines[it] == closing } ?: return null
        return lines.subList(start + 1, end).map { it.trim().substringBefore(":") }.takeIf { it.isNotEmpty() }
    }

    /** The argument names at [name]'s call line in the routing `when`, in order (`::f` read as `f`). Null when not found. */
    private fun calledNames(src: String, name: String): List<String>? {
        val arm = routing(src)?.arms?.singleOrNull { it.contains("-> $name(") && it.endsWith(")") } ?: return null
        return arm.substringAfter("-> $name(").removeSuffix(")").split(", ").map { it.removePrefix("::") }
    }

    /**
     * Pin 4: each stage function's declared parameter names are the expected list, and equal, position by position,
     * the argument names at its call line. One fault per position where the three do not agree.
     */
    private fun parameterFaults(src: String): List<String> = stageFunctions.flatMap { name ->
        val expected = (if (name == "stageDsdJoinSwap") joinArgs else commonArgs).split(", ").map { it.removePrefix("::") }
        val declared = declaredNames(src, name) ?: return@flatMap listOf("$name: the parameter list was not found")
        val called = calledNames(src, name) ?: return@flatMap listOf("$name: the call line was not found")
        (0 until maxOf(expected.size, declared.size, called.size)).mapNotNull { i ->
            val e = expected.getOrNull(i); val d = declared.getOrNull(i); val c = called.getOrNull(i)
            "$name position ${i + 1}: parameter $d, argument $c, expected $e".takeIf { d != e || c != d }
        }
    }

    /**
     * Pin 5: `executeQueueSwapSource` takes its commit callback by one line, `val commitCallback = buildDrainSwapCommit(...)`,
     * above the routing `when`; `buildDrainSwapCommit` is declared once and called once in the file (comments blanked);
     * its declared parameter names are the expected thirteen and equal, position by position, the argument names of
     * that line.
     */
    private fun commitCallFaults(src: String): List<String> {
        val lines = src.lines()
        val start = lines.indexOf(header)
        val end = (start + 1 until lines.size).firstOrNull { start >= 0 && lines[it] == "    }" }
            ?: return listOf("executeQueueSwapSource was not found")
        val code = ShapedBitSources.code(src)
        val declared = Regex("""\bfun\s+buildDrainSwapCommit\s*\(""").findAll(code).count()
        val called = Regex("""(?<![\w.])buildDrainSwapCommit\s*\(""").findAll(code).count() - declared
        val counts = listOfNotNull(
            "buildDrainSwapCommit is declared $declared times".takeIf { declared != 1 },
            "buildDrainSwapCommit is called $called times".takeIf { called != 1 },
        )
        val at = (start until end).singleOrNull { lines[it].startsWith(commitCallOpen) && lines[it].endsWith(")") }
            ?: return counts + "the line that takes the commit callback was not found"
        val routingAt = (start until end).lastOrNull { lines[it] == routingOpen }
        val order = listOfNotNull("the commit callback is not taken above the routing when".takeIf { routingAt == null || at > routingAt })
        val called13 = lines[at].removePrefix(commitCallOpen).removeSuffix(")").split(", ")
        val declared13 = declaredNames(src, "buildDrainSwapCommit", commitHeaderEnd)
            ?: return counts + order + "buildDrainSwapCommit: the parameter list was not found"
        val expected = commitArgs.split(", ")
        return counts + order + (0 until maxOf(expected.size, declared13.size, called13.size)).mapNotNull { i ->
            val e = expected.getOrNull(i); val d = declared13.getOrNull(i); val c = called13.getOrNull(i)
            "buildDrainSwapCommit position ${i + 1}: parameter $d, argument $c, expected $e".takeIf { d != e || c != d }
        }
    }

    /** [src] with the single [old] replaced by [new]; fails when [old] is not there exactly once, so no mutation is silently empty. */
    private fun mutated(src: String, old: String, new: String): String {
        assertEquals("the text to mutate stands once: $old", 1, Regex(Regex.escape(old)).findAll(src).count())
        return src.replace(old, new)
    }

    /** [src] with the [planted] lines put directly before the closing line of `executeQueueSwapSource`. */
    private fun withLinesBeforeFunctionEnd(src: String, vararg planted: String): String {
        val lines = src.lines().toMutableList()
        val start = lines.indexOf(header)
        val end = (start + 1 until lines.size).first { lines[it] == "    }" }
        lines.addAll(end, planted.toList())
        return lines.joinToString("\n")
    }

    /**
     * TA1: Reads `executeQueueSwapSource`, finds its routing `when` and asserts that only blank and `//` lines stand
     *   between the `when`'s closing brace and the function's closing brace. Mutations: a statement planted there, a
     *   block planted there, and a second `when (pendingPayload)` planted there (seen by the arm pin), must each be reported.
     * TA2: What this protects: a refused or stale drain-swap (a bare `return` in an arm's function) ends the swap
     *   there. With a statement after the `when`, that statement would run after a refusal, which it never did.
     * TA3: The lifted arms' `return` returns from the arm's function only; this is the fact that makes it equal to a
     *   return from `executeQueueSwapSource`. LIMITS (declared): a text pin; it does not read the arms' functions.
     */
    @Test
    fun `nothing runs after the routing when in executeQueueSwapSource`() {
        assertEquals(emptyList<String>(), tailFaults(bridge))

        val statementAfter = withLinesBeforeFunctionEnd(bridge, "        prewarmController?.consume()")
        assertEquals(listOf("after the routing when: prewarmController?.consume()"), tailFaults(statementAfter))

        val blockAfter = withLinesBeforeFunctionEnd(bridge, "        if (inDrainPhase) {", "            session.signalDrainSwapPending()", "        }")
        assertEquals(3, tailFaults(blockAfter).size)

        // A second `when (pendingPayload)` planted after the routing one becomes the last: the arm pin reports it.
        val secondWhen = withLinesBeforeFunctionEnd(bridge, routingOpen, "            else -> Unit", "        }")
        assertEquals(8, armFaults(secondWhen).size)

        val noRouting = mutated(bridge, header, header.replace("executeQueueSwapSource", "executeQueueSwapSourceX"))
        assertEquals(1, tailFaults(noRouting).size)
    }

    /**
     * TA1: Asserts the routing `when` holds exactly seven arm lines, in order, each the exact single call expected
     *   (six `stage*Swap(` calls with their argument lists, and `stageLegacyDsdPcm(pendingPayload)`), and nothing else
     *   but blank and `//` lines. Mutations: two arguments exchanged, an arm braced around its call, an eighth arm, an
     *   arm removed, two arms exchanged, a statement after a call on the arm's line; each must be reported.
     * TA2: What this protects: every payload kind is staged by its own arm with the values the swap was prepared with
     *   (two `Long` arguments exchanged would compile and stage the wrong length), and nothing runs in an arm after
     *   its function returns.
     * TA3: Arguments are passed by position; the names in each call are the parameter names of the function called, in
     *   the same order. Serves queue.PS5 (the decoder's `trackBDurationFrames` is the length staged) and queue.TR6(a)
     *   step 1 (`pendingGen` and `generationFn` are the generation pair the stale guard compares). LIMITS (declared): a
     *   text pin on the call lines; the parameter lists themselves are held by the compiler for types and by
     *   `each stage function declares its parameters in the order its call passes them` for order.
     */
    @Test
    fun `the routing when is seven single calls with the exact arguments`() {
        assertEquals(emptyList<String>(), armFaults(bridge))
        assertEquals(7, routing(bridge)!!.arms.filterNot(::isBlankOrComment).size)

        val float = expectedArms[0]
        val swapped = mutated(bridge, float, float.replace("trackBDurationFrames, pendingGen", "pendingGen, trackBDurationFrames"))
        assertEquals(2, armFaults(swapped).size)

        val dop = expectedArms[4]
        val braced = mutated(bridge, dop, "            is SessionPayload.DopPayload -> {\n                ${dop.substringAfter("-> ")}\n            }")
        assertTrue(armFaults(braced).size >= 3)

        val eighth = mutated(bridge, expectedArms[6], expectedArms[6] + "\n            else -> Unit")
        assertEquals(listOf("not an expected arm line: else -> Unit"), armFaults(eighth))

        val removed = mutated(bridge, expectedArms[3] + "\n", "")
        assertEquals(1, armFaults(removed).size)

        val exchanged = mutated(mutated(mutated(bridge, expectedArms[4], "<<DOP>>"), expectedArms[5], expectedArms[4]), "<<DOP>>", expectedArms[5])
        assertEquals(1, armFaults(exchanged).size)

        val trailing = mutated(bridge, expectedArms[5], expectedArms[5] + ".also { session.signalDrainSwapPending() }")
        assertEquals(2, armFaults(trailing).size)

        val joinWithoutLegacy = mutated(bridge, expectedArms[2], expectedArms[2].replace(joinArgs, commonArgs))
        assertEquals(2, armFaults(joinWithoutLegacy).size)
    }

    /**
     * TA1: Asserts each of the six stage functions is declared exactly once and called exactly once in the file, and
     *   named nowhere else in code. Mutations: a second call, a second declaration, a function reference, a call
     *   removed; each must be reported.
     * TA2: What this protects: an arm's body runs once per swap, from the routing `when` only; a second caller would
     *   reach it without the checks `executeQueueSwapSource` makes before routing.
     * TA3: One declaration and one call per function is what makes the six functions the arms' bodies and nothing
     *   more. LIMITS (declared): a text pin on this file; the functions are private, so no other file can call them.
     */
    @Test
    fun `each stage function is declared once and called once`() {
        assertEquals(emptyList<String>(), nameFaults(bridge))

        val legacy = expectedArms[3]
        val secondCall = mutated(bridge, legacy, legacy.replace("stageLegacyDsdPcm(pendingPayload)", "stageDopSwap($commonArgs)"))
        assertEquals(listOf("stageDopSwap is called 2 times"), nameFaults(secondCall))

        val secondDeclaration = mutated(bridge, "    private fun stageSwapLocked(", "    private fun stageNativeSwap() {}\n\n    private fun stageSwapLocked(")
        assertEquals(listOf("stageNativeSwap is declared 2 times"), nameFaults(secondDeclaration))

        val reference = mutated(bridge, legacy, legacy.replace("stageLegacyDsdPcm(pendingPayload)", "run(::stageFloatSwap)"))
        assertEquals(1, nameFaults(reference).size)

        val noCall = mutated(bridge, expectedArms[6], expectedArms[6].replace("stageModulatedSwap(", "stageLegacyDsdPcm("))
        assertEquals(listOf("stageModulatedSwap is called 0 times"), nameFaults(noCall))
    }

    /**
     * TA1: Reads the parameter list of each of the six stage functions from the file text and asserts its names, in
     *   order, are the expected ten (`inDrainPhase` in the five, `stageLegacyDsdPcm` last in the join) and equal,
     *   position by position, the argument names at that function's call line. Mutations: the two `Long` names
     *   exchanged in the float header, the same in the modulated header, and a header renamed away; each must be
     *   reported (the first with its exact two faults).
     * TA2: What this protects: the next track is staged with its own length and its own generation. With
     *   `trackBDurationFrames` and `pendingGen` exchanged in a header (both `Long`, so it compiles), the seekbar and
     *   the end of the track would follow a generation number, and the stale-swap guard would compare a frame count.
     * TA3: Serves queue.PS5 (`trackBDurationFrames` is the decoder's length, carried unaltered to the staging) and
     *   queue.TR6(a) step 1 (the generation the guard compares is the swap's own). LIMITS (declared): a text pin on
     *   names; it does not read how a body uses a parameter, and types are the compiler's.
     */
    @Test
    fun `each stage function declares its parameters in the order its call passes them`() {
        assertEquals(emptyList<String>(), parameterFaults(bridge))
        assertEquals(10, declaredNames(bridge, "stageFloatSwap")!!.size)
        assertEquals("stageLegacyDsdPcm", declaredNames(bridge, "stageDsdJoinSwap")!!.last())

        val longs = "        trackBDurationFrames: Long,\n        pendingGen: Long,"
        val longsExchanged = "        pendingGen: Long,\n        trackBDurationFrames: Long,"
        val floatLine = "        pendingPayload: SessionPayload.FloatPayload,\n"
        val floatSwapped = mutated(bridge, floatLine + longs, floatLine + longsExchanged)
        assertEquals(
            listOf(
                "stageFloatSwap position 4: parameter pendingGen, argument trackBDurationFrames, expected trackBDurationFrames",
                "stageFloatSwap position 5: parameter trackBDurationFrames, argument pendingGen, expected pendingGen",
            ),
            parameterFaults(floatSwapped),
        )

        val modulatedLine = "        pendingPayload: SessionPayload.ModulatedPayload,\n"
        val modulatedSwapped = mutated(bridge, modulatedLine + longs, modulatedLine + longsExchanged)
        assertEquals(2, parameterFaults(modulatedSwapped).size)

        val noHeader = mutated(bridge, "    private fun stageDsdJoinSwap(", "    private fun stageDsdJoinSwap (")
        assertEquals(listOf("stageDsdJoinSwap: the parameter list was not found"), parameterFaults(noHeader))
    }

    /**
     * TA1: Reads `executeQueueSwapSource` and `buildDrainSwapCommit` from the file text and asserts: the commit
     *   callback is taken by the one line `val commitCallback = buildDrainSwapCommit(...)`, above the routing `when`;
     *   the function is declared once and called once; its thirteen parameter names are the expected ones and equal,
     *   position by position, the argument names of that line. Mutations: the two `Long?` names exchanged in the call,
     *   the same two exchanged in the header, a second call, the call moved below the routing `when`, the call line
     *   given a trailing call, and the header renamed away; each must be reported (the first two with their exact faults).
     * TA2: What this protects: the crossing to the next track commits with that swap's own values. With
     *   `pendingFromEntryId` and `pendingFileDurationMs` exchanged (both `Long?`, so it compiles), the file duration
     *   carried to the audible boundary would be a queue entry id, and the outgoing entry would be resolved by a duration.
     * TA3: Arguments are passed by position; the names in the call are the parameter names of the function, in the
     *   same order. Serves queue.TR6(a) (the causal commit of a drain-swap) and queue.TR6(b) (the values deferred to
     *   the audible boundary). LIMITS (declared): a text pin on names and on the one call line; it does not read how
     *   the callback uses a parameter, and types are the compiler's.
     */
    @Test
    fun `the commit callback is built by one call that passes each value to the parameter of its name`() {
        assertEquals(emptyList<String>(), commitCallFaults(bridge))
        assertEquals(13, declaredNames(bridge, "buildDrainSwapCommit", commitHeaderEnd)!!.size)

        val exchangedPair = commitCall
            .replace("pendingFromEntryId, pendingTrackName", "pendingFileDurationMs, pendingTrackName")
            .replace("pendingFileDurationMs, pendingDecoderPath", "pendingFromEntryId, pendingDecoderPath")
        val callSwapped = mutated(bridge, commitCall, exchangedPair)
        assertEquals(
            listOf(
                "buildDrainSwapCommit position 5: parameter pendingFromEntryId, argument pendingFileDurationMs, expected pendingFromEntryId",
                "buildDrainSwapCommit position 11: parameter pendingFileDurationMs, argument pendingFromEntryId, expected pendingFileDurationMs",
            ),
            commitCallFaults(callSwapped),
        )

        val headerSwapped = mutated(
            mutated(bridge, "        pendingFromEntryId: Long?,\n        pendingTrackName: String,", "        pendingFileDurationMs: Long?,\n        pendingTrackName: String,"),
            "        pendingFileDurationMs: Long?,\n        pendingDecoderPath: DecoderPath?,", "        pendingFromEntryId: Long?,\n        pendingDecoderPath: DecoderPath?,",
        )
        assertEquals(
            listOf(
                "buildDrainSwapCommit position 5: parameter pendingFileDurationMs, argument pendingFromEntryId, expected pendingFromEntryId",
                "buildDrainSwapCommit position 11: parameter pendingFromEntryId, argument pendingFileDurationMs, expected pendingFileDurationMs",
            ),
            commitCallFaults(headerSwapped),
        )

        val secondCall = withLinesBeforeFunctionEnd(bridge, "        buildDrainSwapCommit($commitArgs)")
        assertEquals(listOf("buildDrainSwapCommit is called 2 times"), commitCallFaults(secondCall))

        val takenBelow = withLinesBeforeFunctionEnd(mutated(bridge, commitCall + "\n", ""), commitCall)
        assertEquals(listOf("the commit callback is not taken above the routing when"), commitCallFaults(takenBelow))

        val trailing = mutated(bridge, commitCall, "$commitCall.also { session.signalDrainSwapPending() }")
        assertEquals(listOf("the line that takes the commit callback was not found"), commitCallFaults(trailing))

        val noHeader = mutated(bridge, "    private fun buildDrainSwapCommit(", "    private fun buildDrainSwapCommit (")
        assertEquals(listOf("buildDrainSwapCommit: the parameter list was not found"), commitCallFaults(noHeader))
    }
}
