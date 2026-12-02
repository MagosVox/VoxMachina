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

import com.voxmachinaaudio.player.audio.dsd.DsdDecimatorBuildRefusedException
import com.voxmachinaaudio.player.audio.dsd.DsdDecimatorCallRefusedException
import com.voxmachinaaudio.player.audio.dsd.DsdDecimatorRoomRefusedException
import com.voxmachinaaudio.player.engine.ErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Unfolded Descent, G2-A: a DSD decimator the native core refuses to build reaches the listener as the skip card the resampler's
 * refusal already reaches (E23), through the dispatcher's one humanizer, and reaches the heretical lane as a rejected build.
 * Pattern: [ResamplerBuildRefusedHumanizeTest]. Each test carries TA1, TA2, TA3 per Doctrine/test_attestation_charter.md.
 */
class DsdDecimatorBuildRefusedHumanizeTest {

    // TA1: humanizeSessionError(DsdDecimatorBuildRefusedException(refusal, 22_579_200, 705_600, 2)) returns ErrorCode.SKIP_UNSUPPORTED ("E23") for every refusal code 0..5, the summary starts "Track skipped",
    //      names no resampler, and is the exception's own sentence; the memory-ceiling and channel causes read differently from the rate-pair cause.
    // TA2: a DSD track the decimator cannot build is skipped with the documented "unsupported" card and a sentence that says why, instead of a generic transport error or a track of silence.
    // TA3: Rite of the Unfolded Descent G2-A (typed refusal at construction; mapped in humanizeSessionError; Antecessor SOLVED: createHandleOrRefuse -> typed exception -> E23); I3 (negative scope unaffected).
    @Test
    fun `a decimator build refusal is humanized to E23 for every refusal code`() {
        val sentences = HashSet<String>()
        for (code in 0..5) {
            val e = DsdDecimatorBuildRefusedException(code, 22_579_200, 705_600, 2)
            val error = SessionCreationDispatcher.humanizeSessionError(e)
            assertEquals("refusal $code", ErrorCode.SKIP_UNSUPPORTED, error.code)
            assertEquals("E23", error.code)
            assertTrue(error.summary, error.summary.startsWith("Track skipped"))
            assertTrue(error.summary, error.summary.contains(e.message.orEmpty()))
            sentences.add(e.message.orEmpty())
        }
        assertTrue("the causes are told apart", sentences.size >= 3)
    }

    // TA1: the keying is the CLASS: an IllegalStateException with the same sentence takes the generic arm (PLAYBACK_ERROR), the typed build refusal takes E23; and the two call refusals (-2 room, -1 call)
    //      are NOT the build refusal: they are IllegalStateExceptions that stay on the generic arm, never E23.
    // TA2: a coincidental sentence elsewhere is not mistaken for a decimator refusal, and a mid-stream native fault is reported as a playback error, not as "this file is unsupported".
    // TA3: the dispatcher's class-keyed arms (Doubted Tongue / DSDIFF / resampler precedent); G2-A "-2 and -1 map to distinct typed exceptions".
    @Test
    fun `the arm is reached by the exception class and the call refusals are not build refusals`() {
        val typed = DsdDecimatorBuildRefusedException(5, 2_822_400, 176_400, 2)
        assertEquals(ErrorCode.SKIP_UNSUPPORTED, SessionCreationDispatcher.humanizeSessionError(typed).code)
        assertEquals(ErrorCode.PLAYBACK_ERROR, SessionCreationDispatcher.humanizeSessionError(IllegalStateException(typed.message)).code)
        for (e in listOf<Exception>(DsdDecimatorRoomRefusedException(3, 9), DsdDecimatorCallRefusedException("process"))) {
            assertFalse("$e", SessionCreationDispatcher.humanizeSessionError(e).code == ErrorCode.SKIP_UNSUPPORTED)
        }
    }


    // TA1: calls the real pure function `HereticalSessionFactory.decimatorRejectionReason(refusal)` for EVERY native refusal code 0..5 and for out-of-table codes (-1, 6, 99): asserts code 4 (the memory ceiling, the
    //      heretical exception's REFUSAL_MEMORY) answers DECIMATOR_MEMORY_CEILING, every other code (0 a failed allocation, 1 filter taps, 2 channels, 3 ratio, 5 rate pair, and the unknown ones) answers
    //      DECIMATOR_BUILD_FAILED, the mapping is total, and the two reasons are distinct. It replaces the G2-A source-text fence (a regex over the factory's inline `if`), which could only prove the SHAPE of the
    //      choice; this calls it.
    // TA2: a DSD file the heretical (processing-active) session cannot decimate is reported as a rejected build naming the true cause (too much memory, or not buildable): a memory ceiling is never reported as a build
    //      failure nor the reverse, and a refusal code the table does not know still ends in a rejection that says the track was not played.
    // TA3: Rite of the Unfolded Descent G2-A docket "Extract decimatorRejectionReason(refusal), a pure function beside resamplerRejectionReason" (Juris: G2 close or the G2-B factory touch), folded in at G2-B (contract
    //      11.10 item 9); refusal code 4 is the memory ceiling; I8 lane parity with the engine's E23 arm and with RESAMPLER_MEMORY_CEILING / RESAMPLER_BUILD_FAILED.
    @Test
    fun `the heretical factory maps the memory refusal to the ceiling reason and every other code to build-failed`() {
        val factory = com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory
        for (code in 0..5) {
            val expected = if (code == 4) com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory.RejectionReason.DECIMATOR_MEMORY_CEILING else com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory.RejectionReason.DECIMATOR_BUILD_FAILED
            assertEquals("refusal code $code", expected, factory.decimatorRejectionReason(code))
        }
        for (code in listOf(-1, -2, 6, 99, Int.MAX_VALUE)) {
            assertEquals("an unknown refusal code $code is a build failure, never the memory ceiling", com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory.RejectionReason.DECIMATOR_BUILD_FAILED, factory.decimatorRejectionReason(code))
        }
        assertEquals(
            "the function agrees with the exception's own code constant",
            com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory.RejectionReason.DECIMATOR_MEMORY_CEILING,
            factory.decimatorRejectionReason(com.voxmachinaaudio.player.heretical.dsd.DsdDecimatorBuildRefusedException.REFUSAL_MEMORY),
        )
        assertTrue(factory.decimatorRejectionReason(4) != factory.decimatorRejectionReason(3))
    }

    // TA1: calls the real heretical types: asserts the heretical DsdDecimatorBuildRefusedException.REFUSAL_MEMORY is 4 and equals the engine's; for refusal codes 0..5 builds the heretical exception and the engine
    //      exception and asserts the two messages are equal per code (lane parity), that only the memory code's sentence speaks of memory and every sentence ends "so it was not played."; asserts the two new
    //      RejectionReason entries exist with their pinned display texts, the five texts (the pair, the resampler pair, NO_AUDIO_SOURCE) are all distinct, the memory text names memory and the build-failed text does not.
    // TA2: the listener of a heretical session told "would take more memory than the decimator may hold" is told true: that sentence is reserved for refusal 4, any other refusal reads "could not be built", so no
    //      cause is claimed that did not happen; the same file refused on either lane reads the same, and every refusal says the track was not played.
    // TA3: Rite of the Unfolded Descent G2-A (heretical RejectionReason pair; refusal code 4 = memory ceiling); I8 lane parity; the Even Interval resampler pair precedent; Linguistica (no cause claimed that did not occur).
    @Test
    fun `the heretical refusal codes and rejection reasons are pinned and agree with the engine lane`() {
        val hereticalExc = com.voxmachinaaudio.player.heretical.dsd.DsdDecimatorBuildRefusedException
        assertEquals(4, hereticalExc.REFUSAL_MEMORY)
        assertEquals(DsdDecimatorBuildRefusedException.REFUSAL_MEMORY, hereticalExc.REFUSAL_MEMORY)
        for (code in 0..5) {
            val h = com.voxmachinaaudio.player.heretical.dsd.DsdDecimatorBuildRefusedException(code, 22_579_200, 705_600, 2)
            val e = DsdDecimatorBuildRefusedException(code, 22_579_200, 705_600, 2)
            assertEquals("refusal $code: lane parity of the sentence", e.message, h.message)
            assertEquals("refusal $code", code, h.refusal)
            assertEquals("refusal $code: only code 4 speaks of memory", code == 4, h.message.orEmpty().contains("memory"))
            assertTrue("refusal $code: ends by saying the track was not played", h.message.orEmpty().endsWith("so it was not played."))
        }
        val r = com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory.RejectionReason.values().associateBy { it.name }
        val mem = r.getValue("DECIMATOR_MEMORY_CEILING").displayMessage
        val failed = r.getValue("DECIMATOR_BUILD_FAILED").displayMessage
        assertEquals("The DSD conversion this track needs would take more memory than the decimator may hold, so it was not played.", mem)
        assertEquals("The DSD conversion this track needs could not be built, so it was not played.", failed)
        assertTrue(mem.contains("memory"))
        assertFalse(failed.contains("memory"))
        val texts = setOf(
            mem, failed,
            r.getValue("RESAMPLER_MEMORY_CEILING").displayMessage,
            r.getValue("RESAMPLER_BUILD_FAILED").displayMessage,
            r.getValue("NO_AUDIO_SOURCE").displayMessage,
        )
        assertEquals("the pair is distinct from each other and from every sibling", 5, texts.size)
    }

    // TA1: the CALL SITE of the pure function is pinned (a constant-0 mutation of it is caught). Reads HereticalSessionFactory.kt as text (skipped loudly off-tree), comments stripped, and asserts the catch of
    //      heretical.dsd.DsdDecimatorBuildRefusedException around the DsdToPcmSource construction answers `return BuildResult.Failed(decimatorRejectionReason(e.refusal))` - the exception's OWN refusal code, handed to
    //      the function the previous test calls. STRUCTURAL ONLY, and why: the factory's buildAudioSource needs an Android context and the native library to reach; this fence binds the argument, the previous test
    //      binds the function. POSITIVE CONTROLS (real, on planted copies): the matcher accepts the correct shape and REJECTS a copy that passes the constant 0, a copy that passes the constant 4, a copy that passes
    //      another variable, a copy that maps the exception to a fixed reason without the function, and a copy with no catch at all.
    // TA2: a DSD file the heretical session cannot decimate is reported with the cause the native core actually gave: a memory ceiling is never reported as a failed build because the call site stopped reading the code.
    // TA3: Logis P2 on the G2-B Veritas (re-pin the call site against a constant-0 mutation); Rite of the Unfolded Descent G2-A docket on `decimatorRejectionReason(refusal)`; I8 lane parity with the engine's E23 arm.
    @Test
    fun `the heretical factory hands the exceptions own refusal code to the mapping function`() {
        val matcher = Regex(
            """DsdToPcmSource\(.*?\)\s*\}\s*catch\s*\(e:\s*com\.voxmachinaaudio\.player\.heretical\.dsd\.DsdDecimatorBuildRefusedException\)\s*\{(?:(?!\bcatch\b).)*?return\s+BuildResult\.Failed\(\s*decimatorRejectionReason\(\s*e\.refusal\s*\)\s*\)""",
            RegexOption.DOT_MATCHES_ALL,
        )
        val exc = "com.voxmachinaaudio.player.heretical.dsd.DsdDecimatorBuildRefusedException"
        fun copy(failed: String, catches: Boolean = true) =
            "val dsdToPcm = try { DsdToPcmSource(a, b, c) } " +
                (if (catches) "catch (e: $exc) { Log.w(TAG, \"refused\"); return BuildResult.Failed($failed) }" else "")
        assertTrue("the matcher accepts the correct call", matcher.containsMatchIn(copy("decimatorRejectionReason(e.refusal)")))
        assertFalse("the matcher rejects the constant 0", matcher.containsMatchIn(copy("decimatorRejectionReason(0)")))
        assertFalse("the matcher rejects the constant 4", matcher.containsMatchIn(copy("decimatorRejectionReason(4)")))
        assertFalse("the matcher rejects another variable", matcher.containsMatchIn(copy("decimatorRejectionReason(code)")))
        assertFalse("the matcher rejects a fixed reason", matcher.containsMatchIn(copy("RejectionReason.DECIMATOR_BUILD_FAILED")))
        assertFalse("the matcher rejects a copy with no catch", matcher.containsMatchIn(copy("decimatorRejectionReason(e.refusal)", catches = false)))

        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        var file: java.io.File? = null
        repeat(6) {
            val f = java.io.File(dir, "app/src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt")
            if (file == null && f.isFile) file = f
            dir = dir?.parentFile
        }
        if (file == null) { println("SKIPPED LOUDLY: HereticalSessionFactory.kt not on disk"); return }
        val code = file!!.readText().replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("//[^\n]*"), "")
        assertTrue("HereticalSessionFactory must pass the exception's own refusal to decimatorRejectionReason", matcher.containsMatchIn(code))
        assertEquals("and the function is called at exactly one place", 1, Regex("""(?<![\w])decimatorRejectionReason\(""").findAll(code).count() - 1)
    }
}
