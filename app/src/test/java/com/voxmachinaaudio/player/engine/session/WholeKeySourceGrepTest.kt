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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pins of the Whole Key --- Rite of the Reported Rate, G3: the identity a
 * session spec carries, the lookups that read it, and the bound-equals-selected check in the
 * session.
 *
 * Campaign document: `memory/completed/campaign_rite_of_the_reported_rate.md` (the INV-RR ids in the
 * TA3 lines are its section 6 invariants).
 *
 * LIMITS (declared, not cured): the pins are text matches over comment-stripped sources. They
 * catch a removed or reordered line at the named sites; they do not catch a new alt-number-only
 * lookup written elsewhere, or under another spelling.
 */
class WholeKeySourceGrepTest {

    /**
     * TA1: reads the comment-stripped `RegimeClassifier.kt`; asserts it holds exactly three
     *   `StreamSpec(` constructions, that each sets both `alternateSetting = X.alternateSetting`
     *   and `endpointAddress = X.endpointAddress` from the SAME profile variable X, and that no
     *   other main file constructs a `StreamSpec(`; asserts the one `.copy(` of a spec
     *   (`IntegerPayloadAssembler.kt`) overrides neither of the two.
     * TA2: the stream the Engine is told to open carries the identity of the stream it was chosen
     *   from, on every route a track can take (PCM, native DSD, DSD over PCM transport), so the
     *   device's streams are never confused for one another.
     * TA3: INV-RR-3.2 (`memory/completed/campaign_rite_of_the_reported_rate.md:153`, grep-pinned at
     *   the three constructions) and INV-RR-3.1 (`:150`).
     */
    @Test
    fun `the three production specs carry their profile's alt number and endpoint address and nothing else builds one`() {
        val classifier = stripCommentLines(readSource("engine/regime/RegimeClassifier.kt"))
        val windows = parenWindowsOf(classifier, "StreamSpec(")
        assertEquals("exactly three StreamSpec( constructions in RegimeClassifier", 3, windows.size)
        for (window in windows) {
            val alt = Regex("""alternateSetting\s*=\s*([\w.]+)\.alternateSetting""").find(window)
            val endpoint = Regex("""endpointAddress\s*=\s*([\w.]+)\.endpointAddress""").find(window)
            assertTrue("a construction sets alternateSetting from a profile: $window", alt != null)
            assertTrue("a construction sets endpointAddress from a profile: $window", endpoint != null)
            assertEquals("both come from the same profile variable", alt!!.groupValues[1], endpoint!!.groupValues[1])
        }

        val root = findMainJavaRoot() ?: throw IllegalStateException("app/src/main/java root not found")
        val others = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { it.name != "RegimeClassifier.kt" && it.name != "StreamSpec.kt" }
            .filter { Regex("""(?<![\w.])StreamSpec\(""").containsMatchIn(stripCommentLines(it.readText())) }
            .map { it.name }.toList()
        assertEquals("no other main file constructs a StreamSpec", emptyList<String>(), others)

        val assembler = stripCommentLines(readSource("engine/session/IntegerPayloadAssembler.kt"))
        val copies = parenWindowsOf(assembler, "spec.copy(")
        assertTrue("the assembler's spec copy is present", copies.isNotEmpty())
        for (copy in copies) {
            assertTrue("a copy carries the identity through: $copy", !copy.contains("alternateSetting") && !copy.contains("endpointAddress"))
        }
    }

    /**
     * TA1: reads the comment-stripped `SessionCreationDispatcher.kt` and `UsbConnectionManager.kt`;
     *   asserts neither contains an `alternateSetting ==` comparison (the alt-number-only lookup)
     *   and that the dispatcher calls `profileFor(` exactly twice (the bound profile and the active
     *   profile) and the connection manager exactly once (the published profile).
     * TA2: on a DAC with two stream interfaces numbered alike, the stream the Engine opens, publishes
     *   and reports is the stream it chose, at each of the three places that look it up.
     * TA3: INV-RR-3.1 / INV-RR-3.2 (`memory/completed/campaign_rite_of_the_reported_rate.md:152-153`);
     *   the quirk blacklist and the Alt Manifest stay alt-number-only by INV-RR-3.3 (:152) and are not touched by this pin.
     */
    @Test
    fun `the dispatcher and the connection manager look the profile up by the whole key`() {
        val dispatcher = stripCommentLines(readSource("engine/session/SessionCreationDispatcher.kt"))
        val manager = stripCommentLines(readSource("engine/usb/UsbConnectionManager.kt"))
        val altOnly = Regex("""alternateSetting\s*==""")
        assertEquals("no alt-number-only comparison in the dispatcher", 0, altOnly.findAll(dispatcher).count())
        assertEquals("no alt-number-only comparison in the connection manager", 0, altOnly.findAll(manager).count())
        assertEquals(2, Regex("""(?<![\w.])profileFor\(""").findAll(dispatcher).count())
        assertEquals(1, Regex("""(?<![\w.])profileFor\(""").findAll(manager).count())
    }

    /**
     * TA1: reads the comment-stripped `PacedStreamingSession.kt`; asserts the order `sink.open(fd,
     *   profile, spec)` < `sinkOpened = true` < the single `boundProfileDisagreement(profile, spec)`
     *   call < `IllegalStateException(` of its result < `Uac1StreamConfigurator.configurePostOpen(`,
     *   and that exactly one `boundProfileDisagreement(` call exists.
     * TA2: when the stream the Engine opened is not the stream it chose, the track stops and the
     *   DAC is released cleanly; for a DAC that takes its rate on the endpoint, the track stops
     *   before that rate request is sent. If the check were moved ahead of the open, or behind the
     *   rate request, a wrong stream could be asked for a rate or leak.
     * TA3: INV-RR-3.2 (`memory/completed/campaign_rite_of_the_reported_rate.md:153`) and Ancient Voice
     *   Coda R12 (the `sinkOpened` hoist: a throw before it would leak the native worker); the
     *   behaviour is driven by `PacedStreamingSessionRefusedChainTest`.
     */
    @Test
    fun `PSS checks bound equals selected after the hoist and before the rate request`() {
        val src = stripCommentLines(readSource("engine/session/PacedStreamingSession.kt"))
        val open = src.indexOf("sink.open(fd, profile, spec)")
        val hoist = src.indexOf("sinkOpened = true")
        val check = src.indexOf("boundProfileDisagreement(profile, spec)")
        val throwAt = src.indexOf("throw IllegalStateException(bindingDisagreement)")
        val configure = src.indexOf("Uac1StreamConfigurator.configurePostOpen(")
        assertTrue("all five anchors present: $open $hoist $check $throwAt $configure", listOf(open, hoist, check, throwAt, configure).all { it >= 0 })
        assertTrue("open < hoist < check < throw < configure", open < hoist && hoist < check && check < throwAt && throwAt < configure)
        assertEquals("exactly one bound-equals-selected check", 1, Regex("""(?<![\w.])boundProfileDisagreement\(""").findAll(src).count())
    }

    // -----------------------------------------------------------------------

    /** Every paren-balanced window opened by [marker] (the text from the marker's opening paren to its close). */
    private fun parenWindowsOf(src: String, marker: String): List<String> {
        val out = mutableListOf<String>()
        var from = 0
        while (true) {
            val at = src.indexOf(marker, from)
            if (at < 0) break
            val open = at + marker.length - 1
            var depth = 0
            var close = -1
            for (i in open until src.length) {
                if (src[i] == '(') depth++
                if (src[i] == ')') depth--
                if (depth == 0) { close = i; break }
            }
            require(close > open) { "unbalanced $marker window" }
            out += src.substring(open, close + 1)
            from = close + 1
        }
        return out
    }

    private fun stripCommentLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("*") || trimmed.startsWith("//") || trimmed.startsWith("/**")) "" else line
        }

    private fun findMainJavaRoot(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player"),
                File(dir, "src/main/java/com/voxmachinaaudio/player"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        return null
    }

    private fun readSource(relativePathFromMainJava: String): String {
        val root = findMainJavaRoot() ?: throw IllegalStateException("app/src/main/java root not found")
        val file = File(root, relativePathFromMainJava)
        require(file.exists()) { "source not found: $relativePathFromMainJava" }
        return file.readText()
    }
}
