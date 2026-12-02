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

package com.voxmachinaaudio.player.persistence

import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.common.CreedConsumedCause
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.service.consumedCauseOf
import com.voxmachinaaudio.player.ui.components.ModulatedDsdCopy
import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Rite of the Shaped Bit G0 - the persistence of the fourth policy and of the global target DSD
 * rate. Real DataStore round-trip under Robolectric, the harness shape of
 * [PlaybackStateStoreTextContrastLevelTest] (per-test isolation by
 * [PlaybackStateStore.clearAllForTest]).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackStateStoreModulatedDsdTest {

    @Before
    fun setUp() {
        runBlocking { PlaybackStateStore.clearAllForTest(RuntimeEnvironment.getApplication()) }
    }

    private fun newStore(): PlaybackStateStore = PlaybackStateStore(RuntimeEnvironment.getApplication())

    /**
     * TA1 (what tested): on a fresh store [PlaybackStateStore.loadModulatedTargetDsdRate] and the
     *   `modulatedTargetDsdRate` flow yield NULL (unset - the Gate 3 F-V ruling retired the DSD64
     *   default); after [PlaybackStateStore.saveModulatedTargetDsdRate] of each [DsdRate] the load and
     *   the flow return exactly that rate.
     *
     * TA2 (user-observable): the target rate a listener chooses for the creed survives an app
     *   restart; a listener who never chose one is shown no rate chosen (the derivation then uses the
     *   DAC's lowest), never a rate they did not pick.
     *
     * TA3 (semantics): ruling F-V (unset resolves to the DAC's lowest at derivation, not to a stored
     *   default) and `charter.I.2` (policy settled before runtime; the global intent is persisted by
     *   NAME, stored and never derived).
     */
    @Test
    fun `target rate is unset on a fresh store and round-trips every rate by name`() = runBlocking {
        val store = newStore()
        assertNull(store.loadModulatedTargetDsdRate())
        assertNull(store.modulatedTargetDsdRate.first())
        for (rate in DsdRate.values()) {
            store.saveModulatedTargetDsdRate(rate)
            assertEquals(rate, store.loadModulatedTargetDsdRate())
            assertEquals(rate, store.modulatedTargetDsdRate.first())
        }
    }

    /**
     * TA1 (what tested): the target-rate decoder maps null, an empty string and an unrecognised name
     *   to null (unset) without throwing, and a valid name to its rate.
     *
     * TA2 (user-observable): a stored rate that a later release renames or removes never crashes the
     *   app or the creed; the listener is shown no rate chosen and the DAC's lowest applies.
     *
     * TA3 (semantics): the `valueOf` / IllegalArgumentException guard shared with
     *   [PlaybackStateStore.loadFidelityPolicy]; `charter.VI.1` (a defined, named fallback - not a
     *   throw); ruling F-V.
     */
    @Test
    fun `target rate decoder yields unset on null or unrecognised names`() {
        val store = newStore()
        assertNull(store.decodeModulatedTargetDsdRate(null))
        assertNull(store.decodeModulatedTargetDsdRate(""))
        assertNull(store.decodeModulatedTargetDsdRate("DSD_NOT_A_RATE"))
        assertEquals(DsdRate.DSD128, store.decodeModulatedTargetDsdRate("DSD128"))
    }

    /**
     * TA1 (what tested): [PlaybackStateStore.saveFidelityPolicy] of MODULATED_DSD followed by
     *   [PlaybackStateStore.loadFidelityPolicy] returns MODULATED_DSD, and the persisted key is the
     *   enum NAME (re-saving each of the six values round-trips each one).
     *
     * TA2 (user-observable): a listener's chosen policy is the one they find after a restart; adding
     *   the fourth value renumbers nothing that was stored.
     *
     * TA3 (semantics): ruling F-L (the name MODULATED_DSD is frozen; persistence is by name) and
     *   `charter.I.2`.
     */
    @Test
    fun `all six policies round-trip by name`() = runBlocking {
        val store = newStore()
        for (p in FidelityPolicy.values()) {
            store.saveFidelityPolicy(p)
            assertEquals(p, store.loadFidelityPolicy())
        }
        assertEquals("MODULATED_DSD", FidelityPolicy.MODULATED_DSD.name)
    }

    /**
     * TA1 (what tested): the creed-consumed notice flag on a real DataStore: absent on a fresh store;
     *   `saveFidelityPolicy(BIT_PERFECT, creedConsumedNotice = <cause>)` rewrites the policy AND raises the
     *   flag so that one read of each agrees (policy BIT_PERFECT, flag true); a SECOND store instance over
     *   the same file sees both (the flag outlives the instance that raised it, as it must outlive the
     *   ViewModel and the process); an ordinary `saveFidelityPolicy(policy)` neither raises the flag on a
     *   fresh store nor lowers one already pending; `acknowledgeCreedConsumedNotice()` clears it and
     *   leaves the policy untouched; and `saveFidelityPolicy` contains exactly ONE `edit {` (the policy
     *   and the flag cannot be split by a process death between two writes).
     * TA2 (user-observable): A listener whose stored creed was consumed is told exactly once even if the
     *   app is killed between the rewrite and the notice; and the notice never appears for a policy the
     *   listener chose themselves.
     * TA3 (semantics): ruling F-N prime ("Not held, it gets consumed": the rewrite is announced) and G3
     *   Veritas R2 (Logis P1-2 / Ergonomicus F1: the in-memory notice channels lost the toast on process
     *   death; one persisted flag replaces them); the standing law that a persisted value is never lowered
     *   silently.
     */
    @Test
    fun `the creed-consumed notice is raised with the rewrite, survives the store instance and is cleared by acknowledgement`() = runBlocking {
        val store = newStore()
        assertNull(store.creedConsumedNotice.first())

        store.saveFidelityPolicy(FidelityPolicy.WIDE)
        assertNull("a listener's own choice raises no notice", store.creedConsumedNotice.first())

        store.saveFidelityPolicy(FidelityPolicy.MODULATED_DSD)
        store.saveFidelityPolicy(FidelityPolicy.BIT_PERFECT, creedConsumedNotice = CreedConsumedCause.NO_NATIVE_DSD)
        assertEquals(FidelityPolicy.BIT_PERFECT, store.loadFidelityPolicy())
        assertEquals(CreedConsumedCause.NO_NATIVE_DSD, store.creedConsumedNotice.first())

        val reborn = newStore()
        assertEquals(FidelityPolicy.BIT_PERFECT, reborn.loadFidelityPolicy())
        assertEquals("the flag outlives the store instance that raised it", CreedConsumedCause.NO_NATIVE_DSD, reborn.creedConsumedNotice.first())

        reborn.saveFidelityPolicy(FidelityPolicy.SOURCE_MATCHING)
        assertEquals("an ordinary save never lowers a pending notice", CreedConsumedCause.NO_NATIVE_DSD, reborn.creedConsumedNotice.first())

        reborn.acknowledgeCreedConsumedNotice()
        assertNull(reborn.creedConsumedNotice.first())
        assertNull(newStore().creedConsumedNotice.first())
        assertEquals(FidelityPolicy.SOURCE_MATCHING, reborn.loadFidelityPolicy())

        val source = ShapedBitSources.code(ShapedBitSources.source("persistence/PlaybackStateStore.kt"))
        val save = source.substring(source.indexOf("suspend fun saveFidelityPolicy("))
            .substringBefore("fun acknowledgeCreedConsumedNotice")
        assertEquals(1, Regex("""\bedit \{""").findAll(save).count())
        assertTrue(
            save.contains("KEY_FIDELITY_POLICY") && save.contains("KEY_CREED_CONSUMED_NOTICE_PENDING") &&
                save.contains("KEY_CREED_CONSUMED_NOTICE_CAUSE"),
        )
    }

    /**
     * TA1 (what tested): the cause the witness saw rides the notice (coda C1) on a real DataStore: raised with
     *   [CreedConsumedCause.UNSENDABLE_CONTAINER] it reads back as exactly that cause,
     *   survives a second store instance and an ordinary save, and clears WITH the flag on
     *   acknowledgement; a following consumption with [CreedConsumedCause.NO_NATIVE_DSD] replaces it; and the
     *   whole chain trigger -> store -> display holds: the sentence chosen from the value the store returns is
     *   the container sibling for a profile `consumedCauseOf` calls unsendable and the Regent's own sentence
     *   otherwise; the decoder maps a missing, empty or unrecognised stored name (a flag raised by an older
     *   build) to NO_NATIVE_DSD, so the legacy toast is the Regent's original sentence.
     * TA2 (user-observable): the toast a listener sees names the limit the witness met when the creed was
     *   consumed, even if the app was killed and the DAC replaced before the toast was shown; an old flag
     *   still shows the original sentence.
     * TA3 (semantics): the Regent's narrowing of C; ruling F-N prime; G3 R2 (one persisted notice, one edit).
     *   Mutation mc1 (the trigger always writes the plain cause, or the display ignores the persisted cause)
     *   -> the container assertions fail.
     */
    @Test
    fun `the consumed notice carries its cause with the flag and the sentence follows the persisted cause`() = runBlocking {
        val unsendable = com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner.scan(
            listOf(
                com.voxmachinaaudio.player.audio.DescriptorProfile(
                    interfaceNumber = 2, alternateSetting = 3, endpointAddress = 0x07,
                    feedbackEndpointAddress = 0x87, syncType = com.voxmachinaaudio.player.audio.SyncType.ASYNCHRONOUS,
                    channelCount = 2, subslotSize = 2, bitResolution = 16,
                    maxPacketSize = 4096, sampleRates = setOf(705_600),
                    formatType = com.voxmachinaaudio.player.audio.DescriptorProfile.FORMAT_TYPE_RAW_DATA,
                ),
            ),
        )
        val dsdLess = com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner.DacDsdProfile()

        val store = newStore()
        store.saveFidelityPolicy(FidelityPolicy.BIT_PERFECT, creedConsumedNotice = consumedCauseOf(unsendable))
        assertEquals(CreedConsumedCause.UNSENDABLE_CONTAINER, store.creedConsumedNotice.first())
        assertEquals(
            "the sentence is chosen from the persisted cause",
            ModulatedDsdCopy.CREED_CONSUMED_TOAST_UNSENDABLE,
            ModulatedDsdCopy.creedConsumedToast(store.creedConsumedNotice.first()),
        )

        val reborn = newStore()
        assertEquals("the cause outlives the instance", CreedConsumedCause.UNSENDABLE_CONTAINER, reborn.creedConsumedNotice.first())
        reborn.saveFidelityPolicy(FidelityPolicy.SOURCE_MATCHING)
        assertEquals("an ordinary save lowers neither flag nor cause", CreedConsumedCause.UNSENDABLE_CONTAINER, reborn.creedConsumedNotice.first())

        reborn.acknowledgeCreedConsumedNotice()
        assertNull("the cause clears with the flag", reborn.creedConsumedNotice.first())

        reborn.saveFidelityPolicy(FidelityPolicy.BIT_PERFECT, creedConsumedNotice = consumedCauseOf(dsdLess))
        assertEquals(CreedConsumedCause.NO_NATIVE_DSD, reborn.creedConsumedNotice.first())
        assertEquals(ModulatedDsdCopy.CREED_CONSUMED_TOAST, ModulatedDsdCopy.creedConsumedToast(reborn.creedConsumedNotice.first()))

        assertEquals(CreedConsumedCause.NO_NATIVE_DSD, reborn.decodeCreedConsumedCause(null))
        assertEquals(CreedConsumedCause.NO_NATIVE_DSD, reborn.decodeCreedConsumedCause(""))
        assertEquals(CreedConsumedCause.NO_NATIVE_DSD, reborn.decodeCreedConsumedCause("NOT_A_CAUSE"))
        assertEquals(CreedConsumedCause.UNSENDABLE_CONTAINER, reborn.decodeCreedConsumedCause("UNSENDABLE_CONTAINER"))
    }
}
