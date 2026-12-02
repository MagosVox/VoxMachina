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

package com.voxmachinaaudio.player.service

import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit, Gate 3 (ITEM 2) - the creed's rate SELECTION door: the dropdown's selection
 * event reaches `PlaybackService.selectModulatedTargetDsdRate`, whose three steps run in the house
 * write-ahead order (store, then live rate, then the cap clear) and which clears the Engine-held cap
 * UNCONDITIONALLY (even for the rate already stored). Source pins: the door's behavioural boundary needs a
 * bound Service and a live Engine, which a JVM test cannot drive (the same reason the sibling
 * `PlaybackServiceRgSinkSeedWiringTest` is a source pin); the pure derivation it feeds is covered
 * behaviourally in `ModulatedRateDacLegTest` and `ModulatedRateCapTest`. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
class PlaybackServiceModulatedSelectionDoorTest {

    private val service = ShapedBitSources.code(ShapedBitSources.source("service/PlaybackService.kt"))

    private val door: String by lazy {
        val at = service.indexOf("suspend fun selectModulatedTargetDsdRate(")
        assertTrue("the selection door is missing", at >= 0)
        val end = Regex("""\n    (?:\w+ )*fun """).find(service, at + 30)?.range?.first ?: service.length
        service.substring(at, end)
    }

    /**
     * TA1 (what tested): the door's body calls, in this order, `stateStore.saveModulatedTargetDsdRate(rate)`,
     *   `engine.setModulatedTargetDsdRate(rate)`, `engine.clearModulatedRateCap()`, each exactly once, with no
     *   conditional (`if`, `when`, `?.`, early `return`) between or around them - so the cap clear cannot
     *   be skipped for a same-value selection and the store cannot be skipped for any.
     * TA2 (user-observable): Choosing a rate in the dropdown always remembers it, always applies it, and
     *   always lifts the Engine's hold so the chosen rate is tried afresh - even when it is the rate that was
     *   already chosen.
     * TA3 (semantics): I-INTENT-WRITE-AHEAD (the DataStore is written before the physical change, as
     *   `applyFidelityPolicy` does), ruling F-U (the cap is connection-scoped and lifted by the selection
     *   EVENT, not by a value change) and F-V (the Engine never writes the stored rate; only this door does).
     */
    @Test
    fun `the selection door persists then applies then clears the cap, unconditionally`() {
        val save = door.indexOf("stateStore.saveModulatedTargetDsdRate(rate)")
        val apply = door.indexOf("engine.setModulatedTargetDsdRate(rate)")
        val clear = door.indexOf("engine.clearModulatedRateCap()")
        assertTrue("persist first", save in 0 until apply)
        assertTrue("apply second, clear last", apply in 0 until clear)
        for (call in listOf("stateStore.saveModulatedTargetDsdRate(", "engine.setModulatedTargetDsdRate(", "engine.clearModulatedRateCap(")) {
            assertEquals(call, 1, Regex(Regex.escape(call)).findAll(door).count())
        }
        val body = door.substringAfter("{")
        for (conditional in listOf("if (", "when (", "when {", "?.", "return", "takeIf", "?:")) {
            assertFalse("the door must be unconditional, found '$conditional'", body.contains(conditional))
        }
    }

    /**
     * TA1 (what tested): in the whole main tree `saveModulatedTargetDsdRate(` is called from exactly one place
     *   (the selection door), the SettingsViewModel's `selectModulatedTargetDsdRate` reaches the service door
     *   and nothing else, and `PlaybackService`'s cold-start seeding only reads the store
     *   (`loadModulatedTargetDsdRate`), never writes it.
     * TA2 (user-observable): The stored target rate changes only when the listener selects a rate.
     * TA3 (semantics): F-V (the Engine never lowers a persisted value; the dropdown selection is the only
     *   writer) and the one-writer discipline of `charter.I.2`.
     */
    @Test
    fun `only the selection door writes the stored rate and the view model reaches it`() {
        val writers = ShapedBitSources.allMainKotlin().filter { f ->
            Regex("""\.saveModulatedTargetDsdRate\(""").containsMatchIn(ShapedBitSources.code(f.readText()))
        }.map { ShapedBitSources.relativeOf(it) }
        assertEquals(listOf("service/PlaybackService.kt"), writers)
        assertEquals(1, Regex("""\.saveModulatedTargetDsdRate\(""").findAll(service).count())

        val vm = ShapedBitSources.code(ShapedBitSources.source("ui/viewmodel/SettingsViewModel.kt"))
        val vmDoor = vm.substring(vm.indexOf("fun selectModulatedTargetDsdRate(")).substringBefore("\n    }\n")
        assertTrue(vmDoor.contains("svc.selectModulatedTargetDsdRate(rate)"))
        assertFalse(vmDoor.contains("engine"))

        val screen = ShapedBitSources.code(ShapedBitSources.source("MainActivity.kt"))
        assertTrue(screen.contains("onModulatedRateSelected = { rate -> settingsVm.selectModulatedTargetDsdRate(rate) }"))
    }

    /**
     * TA1 (what tested): the witness trigger is wired at the two places that matter, under ONE lock. In
     *   `PlaybackService`: the cold-start load calls `creedWitnessTrigger.coldStart(policy)` and the bare
     *   `applyFidelityPolicy(policy, persist = false)` of the stored policy is gone from the start-up path;
     *   a collector maps `playbackDiagnostics` to `device?.dacCapabilities?.dsdProfile`, de-duplicates it, and
     *   hands each value to `creedWitnessTrigger.onProfileWitnessed`; the trigger is constructed with the
     *   service's `flipMutex` and the LOCKED body (`applyFidelityPolicyLocked`) - never the public door,
     *   which would re-acquire the non-reentrant lock; the public `applyFidelityPolicy` is exactly
     *   `flipMutex.withLock { <the locked body> }` and the locked body never names `flipMutex`; the locked
     *   body clears the pending creed only inside its `persist` branch and raises the durable notice flag IN
     *   THE SAME store call as the policy rewrite (`saveFidelityPolicy(policy, creedConsumedNotice =
     *   consumedCause)`); the old in-memory channel (`creedConsumedChannel`, `creedConsumedEvents`) and its
     *   ViewModel hop are gone from the tree. In the view model and the Activity: the ViewModel mirrors the
     *   store's `creedConsumedNotice` and exposes `acknowledgeCreedConsumedNotice`, and `MainActivity`
     *   shows the notice chosen by `ModulatedDsdCopy.creedConsumedToast(<persisted cause>)` (`.show()`) and only THEN acknowledges (the clear
     *   follows the show).
     * TA2 (user-observable): The listener whose stored creed meets a DAC without native DSD is told once,
     *   at the next foreground moment, even if the app or its process died in between - and a policy
     *   chosen at the instant the DAC is recognised is not overwritten.
     * TA3 (semantics): ruling F-N prime (consumption triggered by a WITNESSED profile only); the G3 Veritas
     *   rulings R1 (decide and apply under one acquisition of `flipMutex`) and R2 (the rewrite is
     *   persisted, so its notice is as durable: one persisted flag, cleared after the show).
     */
    @Test
    fun `the witness trigger is wired at cold start and on the published profile under one lock, and the notice is persisted`() {
        assertTrue(service.contains("creedWitnessTrigger.coldStart(policy)"))
        assertFalse(
            "the bare persist=false apply of the stored policy must not survive the cold start",
            Regex("""loadFidelityPolicy\(\)\s*\n\s*applyFidelityPolicy\(policy, persist = false\)""").containsMatchIn(service),
        )
        val collector = Regex(
            """playbackDiagnostics\s*\.map \{ it\.device\?\.dacCapabilities\?\.dsdProfile \}\s*\.distinctUntilChanged\(\)\s*\.collect \{ profile -> creedWitnessTrigger\.onProfileWitnessed\(profile\) \}""",
        )
        assertEquals(1, collector.findAll(service).count())

        assertTrue(
            "the trigger is built on the flip lock and the LOCKED body",
            Regex(
                """CreedWitnessTrigger\(\s*lock = flipMutex,\s*selectedPolicy = \{ _selectedPolicy\.value \},\s*applyLocked = \{ policy, persist, consumedCause -> applyFidelityPolicyLocked\(policy, persist, consumedCause\) \},""",
            ).containsMatchIn(service),
        )
        assertTrue(
            "the public door is the lock around the locked body",
            Regex("""suspend fun applyFidelityPolicy\(policy: FidelityPolicy, persist: Boolean = true\): FidelityPolicyRefusal\? =\s*flipMutex\.withLock \{ \(applyFidelityPolicyLocked\(policy, persist\) as\? ApplyOutcome\.Refused\)\?\.refusal \}""")
                .containsMatchIn(service),
        )
        val lockedAt = service.indexOf("private suspend fun applyFidelityPolicyLocked(")
        assertTrue("the locked body is missing", lockedAt >= 0)
        val lockedEnd = Regex("""\n {4}(?:\w+ )*fun """).find(service, lockedAt + 40)?.range?.first ?: service.length
        val locked = service.substring(lockedAt, lockedEnd)
        assertFalse("the locked body must not re-acquire the non-reentrant lock", locked.contains("flipMutex"))
        assertTrue(
            "the pending creed is cleared inside the persist branch only, and the notice flag rides the same store call",
            Regex("""if \(persist\) \{\s*stateStore\.saveFidelityPolicy\(policy, creedConsumedNotice = consumedCause\)\s*(?://[^\n]*\s*)*creedWitnessTrigger\.clearPending\(\)\s*\}""")
                .containsMatchIn(locked),
        )
        for (retired in listOf("creedConsumedChannel", "creedConsumedEvents", "_creedConsumedEvent", "creedConsumedMirrorJob", "creedConsumedEvent")) {
            assertFalse(
                "the in-memory notice channel '$retired' must be gone from main",
                ShapedBitSources.allMainKotlin().any { ShapedBitSources.code(it.readText()).contains(retired) },
            )
        }

        val vm = ShapedBitSources.code(ShapedBitSources.source("ui/viewmodel/PlaybackViewModel.kt"))
        assertTrue(vm.contains("store.creedConsumedNotice.collect"))
        // Chosen Measure G1/G2 (I-7; G2 `110e3596c` carried it to the Activity call site): the clear names the cause that was SHOWN, so it removes only that cause (the blind
        // removal is retired); the guarded behaviour (one persisted notice, cleared after the show) holds, now stricter.
        assertTrue(vm.contains("stateStore?.acknowledgeCreedConsumedNotice(shown)"))
        val activity = ShapedBitSources.code(ShapedBitSources.source("MainActivity.kt"))
        val at = activity.indexOf("playbackVm.creedConsumedNotice.collect { cause ->")
        assertTrue(at >= 0)
        val toast = activity.substring(at, at + 1200)
        assertTrue(toast.contains("ModulatedDsdCopy.creedConsumedToast("))
        assertTrue(toast.contains(".show()"))
        // Chosen Measure G2 (110e3596c): the clear names the shown cause - `acknowledgeCreedConsumedNotice(cause)`.
        val clearAt = toast.indexOf("playbackVm.acknowledgeCreedConsumedNotice(cause)")
        assertTrue("the clear (naming the shown cause) is missing", clearAt >= 0)
        assertTrue(
            "the clear follows the show",
            toast.indexOf(".show()") in 0 until clearAt,
        )
    }
}
