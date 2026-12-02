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

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.UsbIsoMath
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.common.CreedConsumedCause
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.FidelityPolicyRefusal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit, Gate 3 (ITEM 5; ruling F-N prime, "Not held, it gets consumed") and its fixup R1
 * (the race) - the creed's witness trigger. When a stored creed meets a witnessed DAC the engine's own
 * admission refuses, it is CONSUMED (the store rewritten to Bit Perfect through the one policy writer, the
 * durable notice raised in the same write); a stored creed is never judged against the null-profile window
 * of a cold start; and - the fixup's invariant - the decision and its apply happen under ONE acquisition of
 * the flip lock, so an explicit selection that held the lock while a witnessed profile arrived is SEEN, never
 * overwritten by a stale snapshot. The trigger is exercised against a real [Mutex] and a fake locked apply
 * standing for `PlaybackService.applyFidelityPolicyLocked`; the wiring of the real ones is pinned in
 * `ShapedBitPinsTest` and `PlaybackServiceModulatedSelectionDoorTest`. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
class CreedWitnessTriggerTest {

    private data class Applied(val policy: FidelityPolicy, val persist: Boolean, val cause: CreedConsumedCause?)

    private class Harness(initial: FidelityPolicy = FidelityPolicy.BIT_PERFECT) {
        val lock = Mutex()
        var selected: FidelityPolicy = initial
        val applied = mutableListOf<Applied>()

        /**
         * What the fake locked apply reports. `Refused` models the PRE-CHECK refusal (the real body returns
         * before the write-ahead: nothing persisted, nothing cleared, selected unchanged); any other outcome
         * models a body that got past the pre-check, whose write-ahead ran.
         */
        var outcome: ApplyOutcome = ApplyOutcome.Applied

        /** Runs INSIDE the locked apply, after the call is recorded (the store write's suspension point). */
        var insideApply: suspend () -> Unit = {}

        /**
         * Stands for `applyFidelityPolicyLocked`: past the pre-check, the persist branch clears the pending
         * creed and the selected policy is published REGARDLESS of the outcome (the relay may then be
         * `Ignored` - owner `ReleasingUsb` - but the write-ahead has run).
         */
        val trigger: CreedWitnessTrigger = CreedWitnessTrigger(
            lock = lock,
            selectedPolicy = { selected },
            applyLocked = { policy, persist, cause ->
                applied += Applied(policy, persist, cause)
                insideApply()
                if (outcome !is ApplyOutcome.Refused) {
                    if (persist) trigger.clearPending()
                    selected = policy
                }
                outcome
            },
        )

        /** Stands for the explicit door, `applyFidelityPolicy(policy, persist = true)`: the same lock, the same persist branch. */
        suspend fun explicit(policy: FidelityPolicy, whileHoldingLock: suspend () -> Unit = {}) = lock.withLock {
            whileHoldingLock()
            trigger.clearPending()
            selected = policy
        }
    }

    private fun profile(rate: DsdRate) = DescriptorProfile(
        interfaceNumber = 2, alternateSetting = 3, endpointAddress = 0x07,
        feedbackEndpointAddress = 0x87, syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2, subslotSize = 4, bitResolution = 32,
        maxPacketSize = 1024, sampleRates = setOf((rate.bitRateHz / 32L).toInt()),
        formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
    )

    private val native = DsdCapabilityScanner.DacDsdProfile(
        nativeDsdRates = setOf(DsdRate.DSD128),
        nativeProfiles = mapOf(DsdRate.DSD128 to profile(DsdRate.DSD128)),
    )
    private val noNative = DsdCapabilityScanner.DacDsdProfile(nativeDsdRates = emptySet(), nativeProfiles = emptyMap())

    /** Native DSD, but only at a rate above the modulator's targets: refused by the ONE predicate (F-X (a)). */
    private val aboveTargets = DsdCapabilityScanner.DacDsdProfile(
        nativeDsdRates = setOf(DsdRate.DSD2048),
        nativeProfiles = mapOf(DsdRate.DSD2048 to profile(DsdRate.DSD2048)),
    )

    /** Native DSD advertised only in 16-bit slots, which the sink cannot send: every rate withheld for CONTAINER. */
    private val unsendable = DsdCapabilityScanner.scan(
        listOf(
            DescriptorProfile(
                interfaceNumber = 2, alternateSetting = 3, endpointAddress = 0x07,
                feedbackEndpointAddress = 0x87, syncType = SyncType.ASYNCHRONOUS,
                channelCount = 2, subslotSize = 2, bitResolution = 16,
                maxPacketSize = 4096, sampleRates = setOf(705_600),
                formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
            ),
        ),
    )

    /** Native DSD in the sendable container but an endpoint too small for the rate: withheld for GEOMETRY, not CONTAINER. */
    private val geometryOnly = DsdCapabilityScanner.scan(
        listOf(
            DescriptorProfile(
                interfaceNumber = 2, alternateSetting = 3, endpointAddress = 0x07,
                feedbackEndpointAddress = 0x87, syncType = SyncType.ASYNCHRONOUS,
                channelCount = 2, subslotSize = 4, bitResolution = 32,
                maxPacketSize = 711, sampleRates = setOf(705_600),
                formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
            ),
        ),
    )

    private val none = emptyList<Applied>()

    /**
     * TA1 (what tested): a cold start with a stored creed applies Bit Perfect with persist = false (never the
     * creed, never a persisted write, never the consumption flag) and holds the creed pending; a cold start
     * with any other stored policy applies exactly that policy with persist = false and holds nothing pending.
     * TA2 (user-observable): Starting the app with the creed chosen does not demote it before the DAC has been
     * scanned, and does not change what is stored.
     * TA3 (semantics): ruling F-N prime (the deferred apply survives only as the trigger) and the
     * restore-without-write rule of `applyFidelityPolicy(persist = false)`.
     */
    @Test
    fun `a cold start with the stored creed waits for a witnessed DAC and writes nothing`() = runBlocking {
        val h = Harness()
        h.trigger.coldStart(FidelityPolicy.MODULATED_DSD)
        assertEquals(listOf(Applied(FidelityPolicy.BIT_PERFECT, persist = false, cause = null)), h.applied)
        assertEquals(FidelityPolicy.MODULATED_DSD, h.trigger.pending)

        val w = Harness()
        w.trigger.coldStart(FidelityPolicy.WIDE)
        assertEquals(listOf(Applied(FidelityPolicy.WIDE, persist = false, cause = null)), w.applied)
        assertNull(w.trigger.pending)
    }

    /**
     * TA1 (what tested): a null profile (nothing witnessed, or a detach) decides nothing - no apply, the
     * pending creed still pending, and a creed that is current stays current.
     * TA2 (user-observable): Unplugging the DAC or starting before one is scanned never costs the listener
     * their chosen policy and never raises the notice.
     * TA3 (semantics): ruling F-N prime (consumption happens on a WITNESSED profile only; a persisted creed
     * survives a detach).
     */
    @Test
    fun `a null profile never consumes`() = runBlocking {
        val h = Harness()
        h.trigger.coldStart(FidelityPolicy.MODULATED_DSD)
        h.applied.clear()
        h.trigger.onProfileWitnessed(null)
        assertEquals(none, h.applied)
        assertEquals(FidelityPolicy.MODULATED_DSD, h.trigger.pending)

        val current = Harness(FidelityPolicy.MODULATED_DSD)
        current.trigger.onProfileWitnessed(null)
        assertEquals(none, current.applied)
    }

    /**
     * TA1 (what tested): after a cold start with the stored creed, the first witnessed profile WITH a native
     * rate applies the creed with persist = false and cause = null (the typed admission runs, the
     * store and the notice flag are untouched), clears the pending value; a later identical emission applies
     * nothing further.
     * TA2 (user-observable): On a capable DAC the creed chosen last session is back in force once the DAC is
     * recognised, with no notice and no change to what is stored.
     * TA3 (semantics): ruling F-N prime and F-M (the apply lands at the next track via `applyFidelityPolicy`).
     */
    @Test
    fun `a witnessed native DAC restores the pending creed without persisting`() = runBlocking {
        val h = Harness()
        h.trigger.coldStart(FidelityPolicy.MODULATED_DSD)
        h.applied.clear()
        h.trigger.onProfileWitnessed(native)
        assertEquals(listOf(Applied(FidelityPolicy.MODULATED_DSD, persist = false, cause = null)), h.applied)
        assertNull(h.trigger.pending)
        h.trigger.onProfileWitnessed(native)
        assertEquals(1, h.applied.size)
    }

    /**
     * TA1 (what tested): after a cold start with the stored creed, the first witnessed profile with NO native
     * DSD applies Bit Perfect with persist = TRUE and cause = CreedConsumedCause.NO_NATIVE_DSD (the typed
     * cause that marks the creed consumed; the store rewrite and the durable notice are the applier's, and
     * only the selected policy is read back here), exactly once, and clears the pending value; a
     * second emission (the same or another no-native profile) applies nothing; the creed is never applied.
     * TA2 (user-observable): A listener whose stored creed meets a DAC without native DSD is moved to Bit
     * Perfect once, is told once, and is not told again on the next rescan; the creed is not left "held".
     * TA3 (semantics): ruling F-N prime ("Not held, it gets consumed", 2026-10-23) and campaign invariant I8
     * clause 2 (the consumption clause).
     */
    @Test
    fun `a witnessed DAC without native DSD consumes the stored creed once`() = runBlocking {
        val h = Harness()
        h.trigger.coldStart(FidelityPolicy.MODULATED_DSD)
        h.applied.clear()
        h.trigger.onProfileWitnessed(noNative)
        assertEquals(listOf(Applied(FidelityPolicy.BIT_PERFECT, persist = true, cause = CreedConsumedCause.NO_NATIVE_DSD)), h.applied)
        assertNull(h.trigger.pending)
        assertEquals(FidelityPolicy.BIT_PERFECT, h.selected)
        h.trigger.onProfileWitnessed(noNative)
        h.trigger.onProfileWitnessed(DsdCapabilityScanner.DacDsdProfile(nativeDsdRates = emptySet(), nativeProfiles = emptyMap()))
        assertEquals(1, h.applied.size)
    }

    /**
     * TA1 (what tested): with the creed current (selected during the session) a swap to a DAC whose witnessed
     * profile has no native DSD consumes it (Bit Perfect persisted with the notice); a swap to a capable DAC
     * changes nothing; with a policy other than the creed current and nothing pending, a no-native profile
     * does nothing at all.
     * TA2 (user-observable): Changing DACs mid-session moves a creed listener to Bit Perfect with one notice
     * only when the new DAC cannot carry the creed, and never disturbs a listener on another policy.
     * TA3 (semantics): ruling F-N prime (a swap decides when the NEW DAC's profile is witnessed).
     */
    @Test
    fun `a swap while the creed is current consumes only on an incapable DAC`() = runBlocking {
        val incapable = Harness(FidelityPolicy.MODULATED_DSD)
        incapable.trigger.onProfileWitnessed(noNative)
        assertEquals(listOf(Applied(FidelityPolicy.BIT_PERFECT, persist = true, cause = CreedConsumedCause.NO_NATIVE_DSD)), incapable.applied)

        val capable = Harness(FidelityPolicy.MODULATED_DSD)
        capable.trigger.onProfileWitnessed(native)
        assertEquals(none, capable.applied)

        val other = Harness(FidelityPolicy.WIDE)
        other.trigger.onProfileWitnessed(noNative)
        assertEquals(none, other.applied)
    }

    /**
     * TA1 (what tested): [CreedWitnessTrigger.clearPending] (called by every explicit policy apply) drops a
     * waiting creed, so a later witnessed native profile applies nothing and a later no-native profile
     * consumes nothing.
     * TA2 (user-observable): A listener who picks another policy before the DAC is scanned is not pulled back
     * to the creed.
     * TA3 (semantics): `applyFidelityPolicy`'s role as the sole flip entry (an explicit selection supersedes a
     * waiting restore).
     */
    @Test
    fun `an explicit selection supersedes a waiting creed`() = runBlocking {
        val h = Harness()
        h.trigger.coldStart(FidelityPolicy.MODULATED_DSD)
        h.applied.clear()
        h.explicit(FidelityPolicy.WIDE)
        h.trigger.onProfileWitnessed(native)
        h.trigger.onProfileWitnessed(noNative)
        assertEquals(none, h.applied)
        assertEquals(FidelityPolicy.WIDE, h.selected)
    }

    /**
     * TA1 (what tested): what the pending creed does against each outcome of the locked apply, as the real
     * body produces them. A pre-check `Refused` (nothing persisted) and a NON-persisting `Ignored` (the
     * flip-in-flight no-op on the restore arm) leave the creed waiting and announce nothing, and the NEXT
     * witnessed profile re-attempts the apply, which then clears it; a consumption that was `Refused` also
     * leaves it waiting and a later profile consumes. A PERSISTING `Ignored` (the consumption arm during a
     * flip in flight) has ALREADY run the write-ahead: the body cleared the pending creed and published Bit
     * Perfect, so nothing is re-attempted and no second notice is raised by a later profile.
     * TA2 (user-observable): A transient refusal, or a USB flip in flight at the moment the DAC is
     * recognised, does not strand the stored creed on the restore arm; and a consumption that persisted is
     * never announced twice nor undone.
     * TA3 (semantics): campaign invariant I8 (typed refusal, never swallowed), I-INTENT-WRITE-AHEAD (the
     * persisted value is the truth the in-flight flip lands on) and the fixup's typed `ApplyOutcome`; G3 coda
     * (Logis P1: the fake had cleared pending only on `Applied`, which the real body does not do).
     */
    @Test
    fun `pending follows what the real body does with each outcome and is re-attempted only when nothing persisted`() = runBlocking {
        val outcomes = listOf(
            ApplyOutcome.Refused(FidelityPolicyRefusal.NO_WITNESSED_NATIVE_DSD_ALT),
            ApplyOutcome.Ignored(flipInProgress = true),
        )
        for (blocked in outcomes) {
            val h = Harness()
            h.trigger.coldStart(FidelityPolicy.MODULATED_DSD)
            h.applied.clear()
            h.outcome = blocked
            h.trigger.onProfileWitnessed(native)
            assertEquals("$blocked (persist = false) keeps the creed waiting", FidelityPolicy.MODULATED_DSD, h.trigger.pending)
            assertEquals(1, h.applied.size)
            h.outcome = ApplyOutcome.Applied
            h.trigger.onProfileWitnessed(native)
            assertNull("the later profile re-attempts and clears", h.trigger.pending)
            assertEquals(2, h.applied.size)
            assertEquals(Applied(FidelityPolicy.MODULATED_DSD, persist = false, cause = null), h.applied.last())
        }

        val refusedConsume = Harness()
        refusedConsume.trigger.coldStart(FidelityPolicy.MODULATED_DSD)
        refusedConsume.applied.clear()
        refusedConsume.outcome = ApplyOutcome.Refused(FidelityPolicyRefusal.NO_WITNESSED_NATIVE_DSD_ALT)
        refusedConsume.trigger.onProfileWitnessed(noNative)
        assertEquals("a pre-check refusal persisted nothing: the creed waits", FidelityPolicy.MODULATED_DSD, refusedConsume.trigger.pending)
        refusedConsume.outcome = ApplyOutcome.Applied
        refusedConsume.trigger.onProfileWitnessed(noNative)
        assertNull(refusedConsume.trigger.pending)
        assertEquals(Applied(FidelityPolicy.BIT_PERFECT, persist = true, cause = CreedConsumedCause.NO_NATIVE_DSD), refusedConsume.applied.last())

        val c = Harness()
        c.trigger.coldStart(FidelityPolicy.MODULATED_DSD)
        c.applied.clear()
        c.outcome = ApplyOutcome.Ignored(flipInProgress = true)
        c.trigger.onProfileWitnessed(noNative)
        assertNull("the consumption persisted (write-ahead): the body cleared the pending creed", c.trigger.pending)
        assertEquals("and published Bit Perfect; the in-flight flip lands on it", FidelityPolicy.BIT_PERFECT, c.selected)
        c.outcome = ApplyOutcome.Applied
        c.trigger.onProfileWitnessed(noNative)
        assertEquals("nothing owed on a later profile: no re-attempt, no second notice", 1, c.applied.size)
    }

    /**
     * TA1 (what tested): INTERLEAVING, the ApplyPending arm. A stored creed waits; the explicit door takes the
     * flip lock and is suspended in its store write when a witnessed native profile arrives; the explicit
     * selection (Wide) then completes. The witness decision runs only after, under the lock, re-reads the
     * pending value and the selected policy, finds the creed superseded, and applies NOTHING; Wide stays
     * selected and no apply of the creed is ever recorded.
     * TA2 (user-observable): A listener who taps Wide at the instant their DAC is recognised keeps Wide - the
     * store, the engine and the picker all say Wide, never the stale creed.
     * TA3 (semantics): the gate's one true defect (Logis P1-A, G3 Veritas): the decision snapshotted `pending`
     * and the selected policy outside `flipMutex`, so a stale decision overwrote an explicit selection.
     * Invariant: decide and apply under ONE acquisition of the lock.
     */
    @Test
    fun `an explicit selection landing while a witness waits is not overwritten (apply arm)`() = runBlocking {
        val h = Harness()
        h.trigger.coldStart(FidelityPolicy.MODULATED_DSD)
        h.applied.clear()
        val storeWrite = CompletableDeferred<Unit>()
        val explicit = launch(start = CoroutineStart.UNDISPATCHED) {
            h.explicit(FidelityPolicy.WIDE, whileHoldingLock = { storeWrite.await() })
        }
        val witness = launch(start = CoroutineStart.UNDISPATCHED) { h.trigger.onProfileWitnessed(native) }
        storeWrite.complete(Unit)
        joinAll(explicit, witness)
        assertEquals(none, h.applied)
        assertEquals(FidelityPolicy.WIDE, h.selected)
        assertNull(h.trigger.pending)
    }

    /**
     * TA1 (what tested): INTERLEAVING, the Consume arm, both entries: (a) a stored creed pending and (b) the
     * creed current. The explicit door holds the lock and is suspended in its store write when a witnessed
     * profile WITHOUT native DSD arrives; the explicit selection (Wide) completes; the witness then decides
     * under the lock, sees neither a pending creed nor the creed selected, and rewrites NOTHING - Bit Perfect
     * is never persisted over the listener's explicit Wide and no notice is raised.
     * TA2 (user-observable): The listener's explicit choice is not overwritten by a late "defaults to Bit
     * Perfect" rewrite, and is not told a falsehood by a toast for a rewrite that never happened.
     * TA3 (semantics): Logis P1-A empty-profile variant (stale snapshot persisted BIT_PERFECT over an
     * explicit WIDE with a false toast); the one-acquisition invariant.
     */
    @Test
    fun `an explicit selection landing while a witness waits is not overwritten (consume arm)`() = runBlocking {
        for (creedCurrent in listOf(false, true)) {
            val h = Harness(if (creedCurrent) FidelityPolicy.MODULATED_DSD else FidelityPolicy.BIT_PERFECT)
            if (!creedCurrent) h.trigger.coldStart(FidelityPolicy.MODULATED_DSD)
            h.applied.clear()
            val storeWrite = CompletableDeferred<Unit>()
            val explicit = launch(start = CoroutineStart.UNDISPATCHED) {
                h.explicit(FidelityPolicy.WIDE, whileHoldingLock = { storeWrite.await() })
            }
            val witness = launch(start = CoroutineStart.UNDISPATCHED) { h.trigger.onProfileWitnessed(noNative) }
            storeWrite.complete(Unit)
            joinAll(explicit, witness)
            assertEquals("creedCurrent=$creedCurrent", none, h.applied)
            assertEquals("creedCurrent=$creedCurrent", FidelityPolicy.WIDE, h.selected)
        }
    }

    /**
     * TA1 (what tested): the witness decision is made with the lock HELD: from inside the locked apply the
     * lock reports locked, and a second witness arriving while the first one's apply is suspended waits for
     * it (its apply is recorded after the first's, never interleaved).
     * TA2 (user-observable): Two rescans in quick succession cannot double-apply or half-apply a policy.
     * TA3 (semantics): `flipMutex` as the one serializer of every policy apply (its KDoc), now shared by the
     * witness path.
     */
    @Test
    fun `the apply runs with the flip lock held and witnesses serialize`() = runBlocking {
        val h = Harness()
        h.trigger.coldStart(FidelityPolicy.MODULATED_DSD)
        h.applied.clear()
        var lockedInside = false
        val gate = CompletableDeferred<Unit>()
        h.insideApply = {
            lockedInside = h.lock.isLocked
            gate.await()
        }
        val first = launch(start = CoroutineStart.UNDISPATCHED) { h.trigger.onProfileWitnessed(noNative) }
        val second = launch(start = CoroutineStart.UNDISPATCHED) { h.trigger.onProfileWitnessed(noNative) }
        assertEquals("the second witness waits on the lock", 1, h.applied.size)
        gate.complete(Unit)
        joinAll(first, second)
        assertTrue("the apply ran under the lock", lockedInside)
        assertEquals("the second witness, deciding after the first, finds nothing owed", 1, h.applied.size)
    }

    /**
     * TA1 (what tested): the consumption carries the cause THE WITNESSED PROFILE showed, decided at the consume
     * instant (coda C1): a container-only DAC (native DSD advertised in 16-bit slots only) is applied with
     * [CreedConsumedCause.UNSENDABLE_CONTAINER]; a DSD-less DAC, a geometry-only DAC and a DAC with native DSD
     * only above the targets are applied with [CreedConsumedCause.NO_NATIVE_DSD]; the same on the swap route
     * (the creed current), and the verdict [decideWitness] returns the same cause. The cause is a function of
     * the profile argument alone: nothing live is consulted.
     * TA2 (user-observable): the notice the listener is later shown names the limit the Engine actually met on
     * the DAC that triggered the consumption, even when that DAC has since been unplugged or replaced.
     * TA3 (semantics): the Regent's narrowing of C (the container sentence only for the container case) and
     * ruling F-N prime; mutation mc1 (the trigger always writes the plain cause) fails the first assertion.
     */
    @Test
    fun `the consumption carries the cause the witnessed profile showed`() = runBlocking {
        val container = Harness()
        container.trigger.coldStart(FidelityPolicy.MODULATED_DSD)
        container.applied.clear()
        container.trigger.onProfileWitnessed(unsendable)
        assertEquals(
            listOf(Applied(FidelityPolicy.BIT_PERFECT, persist = true, cause = CreedConsumedCause.UNSENDABLE_CONTAINER)),
            container.applied,
        )

        for (plain in listOf(noNative, geometryOnly, aboveTargets)) {
            val h = Harness()
            h.trigger.coldStart(FidelityPolicy.MODULATED_DSD)
            h.applied.clear()
            h.trigger.onProfileWitnessed(plain)
            assertEquals(
                listOf(Applied(FidelityPolicy.BIT_PERFECT, persist = true, cause = CreedConsumedCause.NO_NATIVE_DSD)),
                h.applied,
            )
        }

        val swap = Harness(FidelityPolicy.MODULATED_DSD)
        swap.trigger.onProfileWitnessed(unsendable)
        assertEquals(CreedConsumedCause.UNSENDABLE_CONTAINER, swap.applied.single().cause)

        assertEquals(WitnessDecision.Consume(CreedConsumedCause.UNSENDABLE_CONTAINER), decideWitness(null, unsendable, FidelityPolicy.MODULATED_DSD))
        assertEquals(CreedConsumedCause.UNSENDABLE_CONTAINER, consumedCauseOf(unsendable))
        assertEquals(CreedConsumedCause.NO_NATIVE_DSD, consumedCauseOf(geometryOnly))
    }

    /**
     * TA1 (what tested): the pure verdict [decideWitness], over its whole table: a null profile is NoChange
     * whatever else; with nothing pending and the creed not selected it is NoChange for any profile; with a
     * pending creed (or the creed selected) a profile carrying a native rate is ApplyPending(pending) when
     * something pends and NoChange when only the selection holds the creed; a profile the engine's admission
     * refuses is Consume - a profile with no native rate AND (F-X (a)) one with native DSD only above the
     * modulator's targets, which `nativeDsdRates.isNotEmpty()` would have admitted.
     * TA2 (user-observable): Which DAC does what to which stored creed is a fixed, inspectable table, not an
     * accident of timing.
     * TA3 (semantics): ruling F-N prime; the verdict's single predicate is the engine's own admission
     * (`fidelityPolicyRefusalFor`, keyed on the admissible rate set per Regent ruling F-X (a)), so the
     * trigger, the picker and the engine cannot disagree.
     */
    @Test
    fun `the pure witness verdict over its whole table`() {
        val creed = FidelityPolicy.MODULATED_DSD
        val bp = FidelityPolicy.BIT_PERFECT
        assertEquals(WitnessDecision.NoChange, decideWitness(creed, null, creed))
        assertEquals(WitnessDecision.NoChange, decideWitness(null, native, bp))
        assertEquals(WitnessDecision.NoChange, decideWitness(null, noNative, bp))
        assertEquals(WitnessDecision.ApplyPending(creed), decideWitness(creed, native, bp))
        assertEquals(WitnessDecision.Consume(CreedConsumedCause.NO_NATIVE_DSD), decideWitness(creed, noNative, bp))
        assertEquals(WitnessDecision.NoChange, decideWitness(null, native, creed))
        assertEquals(WitnessDecision.Consume(CreedConsumedCause.NO_NATIVE_DSD), decideWitness(null, noNative, creed))
        assertEquals("native DSD only above the targets cannot ride the creed", WitnessDecision.Consume(CreedConsumedCause.NO_NATIVE_DSD), decideWitness(creed, aboveTargets, bp))
        assertEquals(WitnessDecision.Consume(CreedConsumedCause.NO_NATIVE_DSD), decideWitness(null, aboveTargets, creed))
    }

    // ---- F-SL-5 ("Hold, don't consume", the Regent, 2026-10-25): a DAC whose rates were never READ ----

    /**
     * A DAC whose clock-range query failed: its one native alternate carries the Engine's own probe list
     * ([UsbIsoMath.FALLBACK_PROBE_RATES]), so every modulator rate is credited by guess alone and the creed's
     * admissible set is empty for that one cause.
     */
    private val unreadRates = DsdCapabilityScanner.scan(
        listOf(
            DescriptorProfile(
                interfaceNumber = 2, alternateSetting = 3, endpointAddress = 0x07,
                feedbackEndpointAddress = 0x87, syncType = SyncType.ASYNCHRONOUS,
                channelCount = 2, subslotSize = 4, bitResolution = 32,
                maxPacketSize = 2048, sampleRates = UsbIsoMath.FALLBACK_PROBE_RATES.toSet(), endpointInterval = 1,
                formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
                sampleRatesFromFallback = true,
            ),
        ),
    )

    /** The same DAC with its clock range READ: the alternate advertises DSD256 only. */
    private val readRates = DsdCapabilityScanner.scan(
        listOf(
            DescriptorProfile(
                interfaceNumber = 2, alternateSetting = 3, endpointAddress = 0x07,
                feedbackEndpointAddress = 0x87, syncType = SyncType.ASYNCHRONOUS,
                channelCount = 2, subslotSize = 4, bitResolution = 32,
                maxPacketSize = 2048, sampleRates = setOf((DsdRate.DSD256.bitRateHz / 32L).toInt()), endpointInterval = 1,
                formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
            ),
        ),
    )

    /**
     * TA1 (what tested): a stored creed pending (cold start) meets a witnessed DAC whose rates were never read
     *   ([unreadRates]): [decideWitness] answers [WitnessDecision.Hold] with standIn = false, and
     *   [CreedWitnessTrigger.onProfileWitnessed] applies NOTHING (the applier is never called, so no persisted
     *   write and no notice flag can occur) and the creed stays pending; the typed refusal behind it is
     *   DAC_RATES_UNREAD, not NO_WITNESSED_NATIVE_DSD_ALT.
     * TA2 (user-observable): A listener whose stored creed meets a DAC the Engine could not read rates from is NOT
     *   told that the DAC lacks native DSD and does NOT lose the creed: it waits for a connection whose rates are
     *   read, and what is stored is untouched.
     * TA3 (semantics): F-SL-5 (the Regent, 2026-10-25: "Bit Perfect stands in without being saved, the stored creed
     *   waits"), narrowing F-N' for this one cause; F-SL-4 (a guessed rate is not offered, and not condemned
     *   either); the Engine withholds only on absolute certainty.
     */
    @Test
    fun `a pending creed meeting a DAC whose rates were never read is held and nothing is applied`() = runBlocking {
        assertEquals(
            FidelityPolicyRefusal.DAC_RATES_UNREAD,
            com.voxmachinaaudio.player.engine.fidelityPolicyRefusalFor(FidelityPolicy.MODULATED_DSD, unreadRates),
        )
        assertEquals(
            WitnessDecision.Hold(waiting = FidelityPolicy.MODULATED_DSD, standIn = false),
            decideWitness(FidelityPolicy.MODULATED_DSD, unreadRates, FidelityPolicy.BIT_PERFECT),
        )

        val h = Harness()
        h.trigger.coldStart(FidelityPolicy.MODULATED_DSD)
        h.applied.clear()
        h.trigger.onProfileWitnessed(unreadRates)
        assertEquals("nothing is applied, nothing persisted", none, h.applied)
        assertEquals("the creed keeps waiting", FidelityPolicy.MODULATED_DSD, h.trigger.pending)
        assertEquals(FidelityPolicy.BIT_PERFECT, h.selected)
    }

    /**
     * TA1 (what tested): the creed is CURRENT (selected) when a DAC whose rates were never read is witnessed:
     *   [decideWitness] answers Hold(standIn = true); the trigger applies Bit Perfect with persist = false and
     *   cause = null (exactly one apply, the cold-start shape: no write, no notice flag, no cause) and the creed
     *   becomes pending; a second emission of the same profile applies nothing further.
     * TA2 (user-observable): Attaching a DAC whose rates cannot be read while the creed is in force puts Bit Perfect
     *   in its place for the session without erasing the choice and without a notice that blames the DAC.
     * TA3 (semantics): F-SL-5; the one-lock invariant (the stand-in is applied under the lock the decision was made
     *   under); cold-start parity (`coldStart` applies Bit Perfect unpersisted and holds the creed).
     */
    @Test
    fun `a current creed meeting a DAC whose rates were never read is replaced unpersisted and held`() = runBlocking {
        assertEquals(
            WitnessDecision.Hold(waiting = FidelityPolicy.MODULATED_DSD, standIn = true),
            decideWitness(null, unreadRates, FidelityPolicy.MODULATED_DSD),
        )

        val h = Harness(FidelityPolicy.MODULATED_DSD)
        h.trigger.onProfileWitnessed(unreadRates)
        assertEquals(listOf(Applied(FidelityPolicy.BIT_PERFECT, persist = false, cause = null)), h.applied)
        assertEquals(FidelityPolicy.MODULATED_DSD, h.trigger.pending)
        assertEquals(FidelityPolicy.BIT_PERFECT, h.selected)
        h.trigger.onProfileWitnessed(unreadRates)
        assertEquals("a repeat of the same witness applies nothing further", 1, h.applied.size)

        val other = Harness(FidelityPolicy.WIDE)
        other.trigger.onProfileWitnessed(unreadRates)
        assertEquals("a listener on another policy is never disturbed", none, other.applied)
        assertNull(other.trigger.pending)
    }

    /**
     * TA1 (what tested): the held creed meets, in turn, a DAC whose rates ARE read and carry a modulator rate
     *   ([readRates]): the pending creed is applied with persist = false and cause = null and pending clears; and
     *   (a fresh hold) a truly incapable DAC (no native DSD): Bit Perfect is applied with persist = true and cause =
     *   NO_NATIVE_DSD, pending clears; and (a fresh hold) another unread DAC: held again, nothing applied.
     * TA2 (user-observable): A creed held for want of readable rates comes back on the next DAC whose rates are read,
     *   is consumed with the true reason on a DAC that truly has no native DSD, and keeps waiting on another DAC that
     *   cannot be read.
     * TA3 (semantics): F-SL-5 ("the next attach whose rates are read applies or consumes it"); the existing
     *   consumption causes are unchanged (`NO_NATIVE_DSD`, `UNSENDABLE_CONTAINER`).
     */
    @Test
    fun `a held creed is applied on a readable DAC, consumed on an incapable one and held again on an unread one`() = runBlocking {
        val applies = Harness(FidelityPolicy.MODULATED_DSD)
        applies.trigger.onProfileWitnessed(unreadRates)
        applies.applied.clear()
        applies.trigger.onProfileWitnessed(readRates)
        assertEquals(listOf(Applied(FidelityPolicy.MODULATED_DSD, persist = false, cause = null)), applies.applied)
        assertNull(applies.trigger.pending)
        assertEquals(FidelityPolicy.MODULATED_DSD, applies.selected)

        val consumed = Harness(FidelityPolicy.MODULATED_DSD)
        consumed.trigger.onProfileWitnessed(unreadRates)
        consumed.applied.clear()
        consumed.trigger.onProfileWitnessed(noNative)
        assertEquals(listOf(Applied(FidelityPolicy.BIT_PERFECT, persist = true, cause = CreedConsumedCause.NO_NATIVE_DSD)), consumed.applied)
        assertNull(consumed.trigger.pending)

        val unsendableLater = Harness(FidelityPolicy.MODULATED_DSD)
        unsendableLater.trigger.onProfileWitnessed(unreadRates)
        unsendableLater.applied.clear()
        unsendableLater.trigger.onProfileWitnessed(unsendable)
        assertEquals(CreedConsumedCause.UNSENDABLE_CONTAINER, unsendableLater.applied.single().cause)

        val again = Harness(FidelityPolicy.MODULATED_DSD)
        again.trigger.onProfileWitnessed(unreadRates)
        again.applied.clear()
        again.trigger.onProfileWitnessed(unreadRates)
        assertEquals(none, again.applied)
        assertEquals(FidelityPolicy.MODULATED_DSD, again.trigger.pending)
    }

    /**
     * TA1 (what tested): the cause is typed, not inferred: a DAC with native DSD only above the modulator's targets
     *   and a geometry-only DAC are NOT the unread case (their refusal stays NO_WITNESSED_NATIVE_DSD_ALT and the
     *   verdict is Consume), a DAC whose rates were read and offer a modulator rate is admitted (null refusal), and
     *   a DAC mixing a guessed alternate with an advertised DSD256 is admitted (the advertised rate is offered).
     * TA2 (user-observable): Only a DAC that could not be read is spared the consumption; a DAC that is truly
     *   incapable still moves the listener to Bit Perfect with its notice.
     * TA3 (semantics): the one admission predicate [com.voxmachinaaudio.player.engine.fidelityPolicyRefusalFor]
     *   types the cause once; I8 (typed refusal); F-X (a) (native DSD only above the targets is refused).
     */
    @Test
    fun `only a DAC refused for want of read rates is the unread case`() {
        val creed = FidelityPolicy.MODULATED_DSD
        for (incapable in listOf(noNative, aboveTargets, geometryOnly, unsendable)) {
            assertEquals(
                FidelityPolicyRefusal.NO_WITNESSED_NATIVE_DSD_ALT,
                com.voxmachinaaudio.player.engine.fidelityPolicyRefusalFor(creed, incapable),
            )
            assertTrue(decideWitness(null, incapable, creed) is WitnessDecision.Consume)
        }
        assertNull(com.voxmachinaaudio.player.engine.fidelityPolicyRefusalFor(creed, readRates))
        val mixed = DsdCapabilityScanner.scan(
            listOf(
                DescriptorProfile(
                    interfaceNumber = 2, alternateSetting = 3, endpointAddress = 0x07,
                    feedbackEndpointAddress = 0x87, syncType = SyncType.ASYNCHRONOUS,
                    channelCount = 2, subslotSize = 4, bitResolution = 32,
                    maxPacketSize = 2048, sampleRates = UsbIsoMath.FALLBACK_PROBE_RATES.toSet(), endpointInterval = 1,
                    formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA, sampleRatesFromFallback = true,
                ),
                DescriptorProfile(
                    interfaceNumber = 2, alternateSetting = 4, endpointAddress = 0x07,
                    feedbackEndpointAddress = 0x87, syncType = SyncType.ASYNCHRONOUS,
                    channelCount = 2, subslotSize = 4, bitResolution = 32,
                    maxPacketSize = 2048, sampleRates = setOf((DsdRate.DSD256.bitRateHz / 32L).toInt()), endpointInterval = 1,
                    formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
                ),
            ),
        )
        assertNull(com.voxmachinaaudio.player.engine.fidelityPolicyRefusalFor(creed, mixed))
        assertEquals(WitnessDecision.NoChange, decideWitness(null, mixed, creed))
    }
}
