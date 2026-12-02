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

import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.common.CreedConsumedCause
import com.voxmachinaaudio.player.common.MODULATED_DSD_DISPLAY_NAME
import com.voxmachinaaudio.player.engine.regime.ModulatedRateConfession

/**
 * Every listener-facing word the `MODULATED_DSD` creed drives in the UI layer: the picker row and its rate sub-block, the confession line, the consumption toast, and the
 * lockout and transition lines the creed drives elsewhere (the greyed processor chain, the greyed Digital
 * Volume row, the EQ status badge, the transition-policy variant). The engine-side confessions (E17-E19,
 * E36, E40) live with their humanizers in the engine and quote the same name through
 * `ErrorCode.MODULATED_POLICY_PHRASE`.
 *
 * Voice is by TEXT ROLE (`registry.V`): the row's description is explanatory copy (elevated register);
 * the grey reason, the label, the rate readout and the confession line sit BESIDE a control and are
 * PLAIN. No line claims an audible effect, none blames the device or the phone, and none asks the
 * listener for anything.
 *
 * The creed's NAME is spelled ONCE, in `common/FidelityPolicy.kt` ([MODULATED_DSD_DISPLAY_NAME]; its wording is fixed);
 * every line here, the engine phrases and the badge sites compose from it, so
 * a renaming is one edit, and a source pin fails any second literal spelling.
 */
internal object ModulatedDsdCopy {

    /** The picker row's name: the creed's one spelling (see [MODULATED_DSD_DISPLAY_NAME]). */
    const val NAME = MODULATED_DSD_DISPLAY_NAME

    /**
     * The row's description (explanatory copy: elevated register). States what the policy DOES and what it
     * holds off; claims nothing of how it sounds.
     */
    const val DESCRIPTION =
        "Modulates each PCM track into native DSD at the chosen rate. DSD files pass natively or are refused; " +
            "software volume and DSP are held off."

    /**
     * The row's secondary text under grey while no DAC has been witnessed (a readout beside a control:
     * plain). It covers a DAC that is attached but not yet witnessed by the Engine as well as none attached.
     */
    const val GREYED_NO_DAC = "Requires a DAC with native DSD."

    /** The row's secondary text under grey while the attached DAC has no native DSD (names the fact, not the fault). */
    const val GREYED_NO_NATIVE_DSD = "The attached DAC has no native DSD."

    /**
     * The same row text when the DAC DOES advertise native DSD but only in a container the Engine cannot send
     * ([DsdCapabilityScanner.DacDsdProfile.advertisesOnlyUnsendableNativeDsd]): the limit is the Engine's, and
     * "no native DSD" would blame the DAC for it. Chosen on that one condition; every other DAC keeps
     * [GREYED_NO_NATIVE_DSD].
     */
    const val GREYED_NO_NATIVE_DSD_UNSENDABLE = "The Engine cannot send the native DSD the attached DAC advertises."

    /**
     * The row's secondary text under grey while the attached DAC's sample rates could not be read (the clock-range
     * query failed, so every native rate was only guessed): a readout beside a control (plain). It
     * states the Engine's lack of knowledge and nothing of the DAC's capability - "no native DSD" would be false
     * here, and the stored policy is waiting, not lost.
     */
    const val GREYED_RATES_UNREAD = "The attached DAC's sample rates could not be read."

    /**
     * The row's secondary text under grey while the attached DAC carries native DSD but at no rate the
     * modulator produces (only above its highest target, or without a witnessed alternate at one): true of
     * that DAC where "no native DSD" would not be.
     */
    const val GREYED_NO_MODULATOR_RATE = "The attached DAC offers no DSD rate the modulator produces."

    /** The sub-block's label (a readout beside the dropdown: plain). */
    const val RATE_LABEL = "Target DSD rate"

    /**
     * The one-shot notice when the stored creed is consumed because the witnessed DAC has no native DSD.
     * This sentence is fixed; never reword it.
     */
    const val CREED_CONSUMED_TOAST =
        "The attached DAC has no native DSD capability. Fidelity policy defaults to Bit Perfect."

    /** The notice's sibling for the container case (see [GREYED_NO_NATIVE_DSD_UNSENDABLE]); the second sentence is unchanged. */
    const val CREED_CONSUMED_TOAST_UNSENDABLE =
        "The Engine cannot send the native DSD the attached DAC advertises. Fidelity policy defaults to Bit Perfect."

    /**
     * The consumption notice for the PERSISTED [cause] the witness saw at the consume instant: the
     * container sibling for [CreedConsumedCause.UNSENDABLE_CONTAINER], otherwise the standard sentence
     * ([CREED_CONSUMED_TOAST]), including for a missing cause. The choice is never made from live diagnostics.
     */
    fun creedConsumedToast(cause: CreedConsumedCause?): String =
        if (cause == CreedConsumedCause.UNSENDABLE_CONTAINER) CREED_CONSUMED_TOAST_UNSENDABLE else CREED_CONSUMED_TOAST

    /** Transition-policy label under the creed: "Seamless" would claim a continuity the creed does not have. */
    const val TRANSITION_LABEL = "Staged"

    /**
     * Transition-policy body under the creed (I6: each modulated track is its own loop instance; no
     * continuity is claimed across tracks).
     */
    const val TRANSITION_BODY =
        "The next track is decoded and staged before the current one ends. Each PCM track is modulated as " +
            "its own stream, the modulator beginning anew at every transition; no continuity is claimed " +
            "across tracks. A change of format requires a brief transport restart."

    /**
     * The greyed Digital Volume row's own text under the creed (Charter I.1: the stored switch is
     * untouched). The row reads the SESSION's policy while a session is active, so the hold outlasts a
     * policy change until the next track; the line says so.
     */
    const val DVC_HELD_OFF =
        "Held off by the $NAME policy. The level is left to the DAC. Lifts at the next track after a policy change."

    /** The status-strip badge the EQ screen shows under the creed's processor lock. */
    val LOCK_BADGE: String = NAME.uppercase()

    /**
     * The creed's "Alteration Forbidden" flavour pool: the CEREMONIAL register, the sibling of the Bit Perfect
     * pool in `BitPerfectLockoutFlavor.kt`.
     * Elevated, doctrinal, no audibility claim. Every entry is true whether or not a modulator
     * runs for the playing file (a native DSD file under the creed plays native or is refused; no modulator
     * touches it). Line 1 is the `firstOnly` line the auditory-compensation dialog always shows
     * (`EqDialogs.kt`, via `alterationForbiddenText(firstOnly = true)`): processor-generic, with no instruction.
     */
    val ALTERATION_FORBIDDEN_POOL: List<String> = listOf(
        "Under $NAME, whatever the Engine changes it declares, and it permits no other alteration.",
        "The Engine swears one oath under $NAME: every change is declared, and none is made in silence.",
        "A writ stands over the chain. Disengage $NAME first, then shape the signal as you will.",
        "01000100 01010011 01000100 — 'DSD' in binary cant. Under $NAME, every change is declared.",
        "$NAME is a tribunal with one rule: no change may be made that the Engine has not declared.",
        "Under $NAME the signal is a relic in procession. No hand may retouch it, save as declared.",
        "The gate stands closed to every processor while $NAME holds. It opens by the policy's release.",
        "The doctrine of $NAME is brief: declare every change, and permit none unspoken.",
        "To shape the signal and to keep $NAME are two vows. The Engine bears but one at a time.",
        "$NAME holds chain and level alike. The Engine alters neither; the level is left to the DAC.",
        "The Engine has weighed your request against $NAME, and declines it.",
        "$NAME makes no bargains. Its terms are stated at the outset, and the Engine keeps them.",
        "$NAME is the doctrine of the open ledger: whatever the Engine changes, it writes in plain view.",
        "The chain rests while $NAME holds. Release the policy; it is free again from the next track.",
        "The Engine keeps a narrow office under $NAME: it declares its changes and turns aside all others.",
        "01001110 01001111 — the Engine's binary 'no' to every processor while $NAME governs.",
        "Terms declared are terms kept. $NAME admits no amendment mid-stream.",
    )

    /**
     * The confession line beneath the dropdown (a readout beside a control: PLAIN, short, no telemetry
     * words), or null when there is nothing to confess. Derived from the ONE classification
     * ([com.voxmachinaaudio.player.engine.regime.modulatedRateConfession]), never from a copy of the
     * state.
     */
    fun confessionLine(confession: ModulatedRateConfession): String? = when (confession) {
        ModulatedRateConfession.None -> null
        is ModulatedRateConfession.HeldByEngine ->
            "Held to ${confession.using.displayName} by the Engine; a new connection or a rate selection " +
                "releases the hold."
        is ModulatedRateConfession.ClampedToDac ->
            "Using ${confession.using.displayName}, the highest this DAC offers at or below " +
                "${confession.stored.displayName}."
        is ModulatedRateConfession.Unset ->
            "No rate chosen: using ${confession.using.displayName}, this DAC's lowest."
        is ModulatedRateConfession.BelowDacFloor ->
            "${confession.stored.displayName} is below this DAC's lowest, ${confession.dacLowest.displayName}. " +
                "No rate applies until one is selected."
    }
}
