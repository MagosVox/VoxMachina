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

package com.voxmachinaaudio.player.ui.components

import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.common.MODULATED_DSD_DISPLAY_NAME
import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import com.voxmachinaaudio.player.engine.regime.ModulatedRateConfession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit, Gate 3 fixup (R4, R5) - the creed's words in one object ([ModulatedDsdCopy]) and its
 * one NAME. These tests pin what the Veritas seats ruled: the name is spelled once; no lockout line asserts a
 * modulator that does not run for a native DSD file; the grey reason, the confession lines and the description
 * carry the seat's final words. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class ModulatedDsdCopyTest {

    private val creed = MODULATED_DSD_DISPLAY_NAME

    /** A diagnostic log call (not listener-facing): `Log.` / `VoxLog.` as a word-bounded call, not a substring. */
    private val logCall = Regex("""\b(Vox)?Log\.""")

    /**
     * TA1 (what tested): in main code (comment-only lines blanked; lines carrying a word-bounded `Log.` /
     *   `VoxLog.` call exempt as diagnostics, not listener-facing) the text "DSD Modulated" appears ANYWHERE on
     *   exactly ONE line - the constant's declaration in `common/FidelityPolicy.kt` - and the uppercase badge
     *   spelling "DSD MODULATED" on none;
     *   `ModulatedDsdCopy.NAME`, `ModulatedDsdCopy.LOCK_BADGE`, `ErrorCode.MODULATED_POLICY_PHRASE` and the Apply
     *   Now reason text derive from the constant.
     * TA2 (user-observable): The creed carries one name on every surface - picker, lockout lines, errors,
     *   badges - and a renaming reaches all of them in one edit.
     * TA3 (semantics): G3 Veritas R4 (Reductor P1-1: the name was spelled about fifteen times and the KDoc
     *   claim "a renaming is one edit" was false); ruling F-L (the Regent rules the name).
     */
    @Test
    fun `the creed's name is spelled in exactly one place`() {
        val spelled = mutableListOf<String>()
        val shouting = mutableListOf<String>()
        for (file in ShapedBitSources.allMainKotlin()) {
            ShapedBitSources.code(file.readText()).lines().forEachIndexed { i, line ->
                if (logCall.containsMatchIn(line)) return@forEachIndexed
                if (line.contains("DSD Modulated")) {
                    spelled += "${ShapedBitSources.relativeOf(file)}:${i + 1}"
                }
                if (line.contains("DSD MODULATED")) shouting += "${ShapedBitSources.relativeOf(file)}:${i + 1}"
            }
        }
        assertEquals("the one literal spelling of the name", 1, spelled.size)
        assertTrue(spelled.single(), spelled.single().startsWith("common/FidelityPolicy.kt:"))
        assertEquals("no literal uppercase badge spelling", emptyList<String>(), shouting)

        assertEquals(creed, ModulatedDsdCopy.NAME)
        assertEquals(creed.uppercase(), ModulatedDsdCopy.LOCK_BADGE)
        assertEquals("$creed policy", com.voxmachinaaudio.player.engine.ErrorCode.MODULATED_POLICY_PHRASE)
        assertEquals("$creed policy", com.voxmachinaaudio.player.engine.dsp.CREED_LOCK_DISPLAY_TEXT)
    }

    /**
     * TA1 (what tested): the creed's seventeen-line ceremonial "Alteration Forbidden" pool (the Regent's ruled
     *   words, verbatim and in order) and its transition body assert only what is true whether or not a
     *   modulator runs for the playing file: no entry says the modulator is "its only transformation", "the
     *   one hand upon the signal", that the chain is "held still for the modulator", that the signal "is
     *   rendered into DSD", or that the Engine is "already modulating" it, and none carries any of the six
     *   retired lines' native-false claims ("The only change the Engine makes is the modulation", "the
     *   modulator's", "the modulation is the sole change", "a second hand"); every entry names the policy,
     *   none claims an audible effect or blames a device; `alterationForbiddenText(lockedByCreed = true,
     *   firstOnly = true)` returns line 1; no pool line is longer than the longest line of the Bit Perfect
     *   pool (computed from that pool); the transition body says "Each PCM track is modulated" and not "Each
     *   track is modulated", and has no "restarting from rest".
     * TA2 (user-observable): A listener playing a native DSD file under the creed - where no modulator
     *   touches the signal - is never told one does; the function the auditory-compensation dialog calls
     *   returns the processor-generic line 1 for firstOnly (the dialog's own call is not run here), which gives
     *   no instruction; no creed line is longer than the longest Bit Perfect line.
     * TA3 (semantics): the Regent's ruling 2026-10-25 ("Adopt Linguistica's 17 lines as drafted, line 1
     *   first; retire the current six"; "The ceremonial register is necessary."); G3 Veritas R5 (Linguistica
     *   P1-1: a false fidelity statement for native-DSD sessions); fidelity truth.
     */
    @Test
    fun `no lockout line asserts a modulator that does not run`() {
        val pool = ModulatedDsdCopy.ALTERATION_FORBIDDEN_POOL
        assertEquals(17, pool.size)
        val false_for_native_dsd = listOf(
            "is its only transformation", "the one hand upon the signal", "held still for the modulator",
            "is rendered into DSD", "already modulating", "while the signal is rendered",
            // The retired six lines' native-false claims: no retired claim can return.
            "The only change the Engine makes is the modulation", "the modulator's",
            "the modulation is the sole change", "a second hand",
        )
        for (line in pool) {
            for (banned in false_for_native_dsd) assertFalse("'$banned' in: $line", line.contains(banned))
            assertTrue("names the policy: $line", line.contains(creed))
            for (banned in listOf("sounds", "audible", "warmer", "better", "phone", "please")) {
                assertFalse("'$banned' in: $line", line.lowercase().contains(banned))
            }
        }
        assertEquals(
            "line 1 is the firstOnly line of the auditory-compensation dialog",
            "Under $creed, whatever the Engine changes it declares, and it permits no other alteration.",
            alterationForbiddenText(lockedByCreed = true, firstOnly = true),
        )
        assertEquals(
            listOf(
                "Under $creed, whatever the Engine changes it declares, and it permits no other alteration.",
                "The Engine swears one oath under $creed: every change is declared, and none is made in silence.",
                "A writ stands over the chain. Disengage $creed first, then shape the signal as you will.",
                "01000100 01010011 01000100 — 'DSD' in binary cant. Under $creed, every change is declared.",
                "$creed is a tribunal with one rule: no change may be made that the Engine has not declared.",
                "Under $creed the signal is a relic in procession. No hand may retouch it, save as declared.",
                "The gate stands closed to every processor while $creed holds. It opens by the policy's release.",
                "The doctrine of $creed is brief: declare every change, and permit none unspoken.",
                "To shape the signal and to keep $creed are two vows. The Engine bears but one at a time.",
                "$creed holds chain and level alike. The Engine alters neither; the level is left to the DAC.",
                "The Engine has weighed your request against $creed, and declines it.",
                "$creed makes no bargains. Its terms are stated at the outset, and the Engine keeps them.",
                "$creed is the doctrine of the open ledger: whatever the Engine changes, it writes in plain view.",
                "The chain rests while $creed holds. Release the policy; it is free again from the next track.",
                "The Engine keeps a narrow office under $creed: it declares its changes and turns aside all others.",
                "01001110 01001111 — the Engine's binary 'no' to every processor while $creed governs.",
                "Terms declared are terms kept. $creed admits no amendment mid-stream.",
            ),
            pool,
        )
        val longestBitPerfect = bitPerfectAlterationForbiddenPool.maxOf { it.length }
        for (line in pool) {
            assertTrue(
                "longer than the longest Bit Perfect line ($longestBitPerfect): ${line.length} in: $line",
                line.length <= longestBitPerfect,
            )
        }
        val body = ModulatedDsdCopy.TRANSITION_BODY
        assertTrue(body, body.contains("Each PCM track is modulated as its own stream, the modulator beginning anew at every transition"))
        assertFalse(body.contains("restarting from rest"))
        assertFalse(body.contains("Each track is modulated"))
    }

    /**
     * TA1 (what tested): the row's grey reason and description in their final words: the no-DAC reason reads
     *   "Requires a DAC with native DSD." (true of an attached-but-unwitnessed DAC as well as none
     *   attached: it names the need, never an absence; Regent 2026-11-09 trim); the no-native reason is
     *   unchanged; the no-modulator-rate reason reads "The
     *   attached DAC offers no DSD rate the modulator produces." and does not say "no native DSD" (F-X (a): the
     *   edge of a DAC whose native DSD lies only above the modulator's targets); the unread reason reads "The
     *   attached DAC's sample rates could not be read." and does not say "no native DSD" either (F-SL-5: a DAC the
     *   Engine could not read is not a DAC without native DSD), and carries no blame word; the description (trimmed to the
     *   sibling rows' length, Regent 2026-10-23, at most 40 words) states that DSD files "pass natively or are
     *   refused", closes with "software volume and DSP are held off.", and
     *   no line anywhere says "hardware volume governs"; the Digital Volume row's held-off line says the level
     *   is left to the DAC and that the hold lifts at the next track after a policy change.
     * TA2 (user-observable): The greyed row never says a DAC is absent when one is merely not yet recognised, nor
     *   that a DAC lacks native DSD when the Engine merely could not read its rates;
     *   the level statement never presumes a hardware volume control the DAC may not have; the held-off row
     *   says when it will release.
     * TA3 (semantics): G3 Veritas R5 (Linguistica P2-1, P2-2, P2-6; Ergonomicus F6, which also verified the
     *   row reads the SESSION policy while a session is active - the hold outlasts a policy change);
     *   F-SL-5 (Regent 2026-10-25: the unread-rates reason states the Engine's lack of knowledge and no fact of the
     *   DAC) and `registry.V` (a readout beside a control is plain, blames nothing).
     */
    @Test
    fun `the grey reason, description and held-off line carry their final words`() {
        assertEquals("Requires a DAC with native DSD.", ModulatedDsdCopy.GREYED_NO_DAC)
        assertEquals("The attached DAC has no native DSD.", ModulatedDsdCopy.GREYED_NO_NATIVE_DSD)
        assertEquals(
            "The attached DAC offers no DSD rate the modulator produces.",
            ModulatedDsdCopy.GREYED_NO_MODULATOR_RATE,
        )
        assertFalse("true of a DAC whose native DSD lies above the targets", ModulatedDsdCopy.GREYED_NO_MODULATOR_RATE.contains("no native DSD"))
        // F-SL-5: a DAC whose rates were never READ is not a DAC without native DSD, and the line says only what the
        // Engine lacks (knowledge), blaming nothing and asking nothing.
        assertEquals("The attached DAC's sample rates could not be read.", ModulatedDsdCopy.GREYED_RATES_UNREAD)
        assertFalse(ModulatedDsdCopy.GREYED_RATES_UNREAD.contains("no native DSD"))
        for (banned in listOf("phone", "faulty", "broken", "defect", "audible", "sounds", "hear", "please", "you must", "honest")) {
            assertFalse("'$banned' in the unread reason", ModulatedDsdCopy.GREYED_RATES_UNREAD.lowercase().contains(banned))
        }
        val d = ModulatedDsdCopy.DESCRIPTION
        assertTrue(d, d.contains("DSD files pass natively or are refused"))
        assertTrue(d, d.endsWith("software volume and DSP are held off."))
        assertTrue("trimmed to the sibling rows' length (Regent 2026-10-23)", d.split(' ').size <= 40)
        assertFalse(d.contains("Hardware volume governs"))
        assertEquals(
            "Held off by the $creed policy. The level is left to the DAC. Lifts at the next track after a policy change.",
            ModulatedDsdCopy.DVC_HELD_OFF,
        )
        assertFalse(ModulatedDsdCopy.DVC_HELD_OFF.contains("Hardware volume"))
    }

    /**
     * TA1 (what tested): [ModulatedDsdCopy.confessionLine] for every [ModulatedRateConfession] arm:
     *   None -> null; Held -> "Held to DSD256 by the Engine; a new connection or a rate selection releases the
     *   hold."; Clamped -> "Using DSD256, the highest this DAC offers at or below DSD512."; Unset -> "No rate
     *   chosen: using DSD128, this DAC's lowest."; BelowFloor -> unchanged; none blames the device or asks the
     *   listener for anything.
     * TA2 (user-observable): Beside the rate control, the listener is told in plain words which rate is in
     *   force and why it differs from what they chose and how a hold is lifted; a DAC that offers nothing
     *   the creed can use - nothing: the row is greyed and the line is absent (Regent ruling F-X (a)).
     * TA3 (semantics): G3 Veritas R5 (Linguistica P2-4, Ergonomicus F3); registry V4 (a readout beside a
     *   control is plain).
     */
    @Test
    fun `every confession arm speaks in its final words`() {
        val lines = mapOf(
            ModulatedRateConfession.None to null,
            ModulatedRateConfession.HeldByEngine(DsdRate.DSD256) to
                "Held to DSD256 by the Engine; a new connection or a rate selection releases the hold.",
            ModulatedRateConfession.ClampedToDac(DsdRate.DSD512, DsdRate.DSD256) to
                "Using DSD256, the highest this DAC offers at or below DSD512.",
            ModulatedRateConfession.Unset(DsdRate.DSD128) to "No rate chosen: using DSD128, this DAC's lowest.",
            ModulatedRateConfession.BelowDacFloor(DsdRate.DSD64, DsdRate.DSD128) to
                "DSD64 is below this DAC's lowest, DSD128. No rate applies until one is selected.",
        )
        for ((confession, expected) in lines) {
            val actual = ModulatedDsdCopy.confessionLine(confession)
            if (expected == null) assertNull(actual) else assertEquals(expected, actual)
            actual?.lowercase()?.let {
                for (banned in listOf("faulty", "broken", "your phone", "please", "you must", "unset")) {
                    assertFalse("'$banned' in: $actual", it.contains(banned))
                }
            }
        }
    }
}
