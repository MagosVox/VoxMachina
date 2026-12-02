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

package com.voxmachinaaudio.player.ui.screens

import com.voxmachinaaudio.player.data.lyrics.MainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Luminous Immersion, G4a (K1) -- the cog's CALL SITE, pinned structurally beside the arithmetic
 * (`CogTrajectoryPinTest` proves the holder; this proves `TransportControls` feeds it).
 *
 * TA1 (structural): `NowPlayingScreen.kt` calls `rememberCogKinematics` exactly once, inside `TransportControls`, with the
 *   seven inputs in order (isPlaying, transitionActivity, isScrubbing, scrubDirection, tapSeekDirection, tapSeekTrigger,
 *   isCollapsed), each bound to the parameter of the same name, and those seven are declared by `TransportControls`
 *   in that relative order. TA2: the player cog turns from the very inputs it always did. TA3: K1 / F3. NOT covered: the
 *   draw reads of the holder (a device matter).
 */
class CogCallSitePinTest {

    @Test
    fun transportControlsFeedsTheCogHolderItsSevenInputsInOrder() {
        val src = MainSource.read("ui/screens/NowPlayingScreen.kt").replace("\r\n", "\n")
        val code = src.lines().filter { !it.trim().startsWith("//") }.joinToString("\n")
        assertEquals("one call site", 1, Regex("""= rememberCogKinematics\(""").findAll(code).count())

        // R22 (the G5 cure): the call site of TransportControls hands the cog `embeddedAwareCollapsed && !controlsShown` (the LOOK derive).
        assertEquals(
            "the transport's isCollapsed is the R22 expression",
            1,
            Regex(Regex.escape("isCollapsed = embeddedAwareCollapsed && !controlsShown,")).findAll(code).count(),
        )
        // The one summoned-aware call sits right before `vowHeld` in the TransportControls call (not the slider's own).
        assertTrue(
            code.substringAfter("isCollapsed = embeddedAwareCollapsed && !controlsShown,").trimStart().startsWith("vowHeld = vowHeld,"),
        )

        val seven = listOf("isPlaying", "transitionActivity", "isScrubbing", "scrubDirection", "tapSeekDirection", "tapSeekTrigger", "isCollapsed")
        val call = code.substringAfter("= rememberCogKinematics(").substringBefore("\n    )")
        val args = Regex("""(\w+)\s*=\s*(\w+),""").findAll(call).map { it.groupValues[1] to it.groupValues[2] }.toList()
        assertEquals("the seven inputs, in order", seven, args.map { it.first })
        for ((name, value) in args) assertEquals("$name is bound to the parameter of the same name", name, value)

        val sigStart = code.indexOf("private fun TransportControls(")
        assertTrue(sigStart >= 0 && sigStart < code.indexOf("= rememberCogKinematics("))
        val sig = code.substring(sigStart, code.indexOf("= rememberCogKinematics("))
        val params = sig.substringAfter("TransportControls(").substringBefore("\n) {").substringBefore(") {")
        var at = -1
        for (n in seven) {
            val i = Regex("""\b$n\s*:""").find(params)?.range?.first ?: -1
            assertTrue("TransportControls declares $n", i >= 0)
            assertTrue("$n follows the previous input in the signature", i > at)
            at = i
        }
    }
}
