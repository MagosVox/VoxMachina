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

import com.voxmachinaaudio.player.engine.session.SecondAsking.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Second Asking, Tier B: [SecondAsking.openWithRewalk] with scripted walks, a recorded sleep and a scripted stop probe.
 * Each test carries TA1, TA2, TA3 per Doctrine/test_attestation_charter.md. The wait lengths, the walk counts and the Linux errno numbers
 * in the expectations are written out from the campaign (section 2, section 6); none is read from the code under test.
 */
class SecondAskingTest {

    private fun refusal(errno: Int, attempts: Int = 5) =
        IllegalStateException("Native transport open failed: setinterface_failed_errno=${errno}_attempts=$attempts")

    /** Scripted walks (null = the walk succeeds), a recording sleep, and a stop probe that turns true after N sleeps. */
    private class Rig(private val script: List<Throwable?>, private val stopAfterSleepNumber: Int = Int.MAX_VALUE) {
        var walks = 0
        val sleeps = mutableListOf<Long>()
        val logs = mutableListOf<String>()
        fun run(cap: Int): Outcome = SecondAsking.openWithRewalk(
            effectiveAttemptCap = cap,
            walk = {
                val i = walks++
                if (i >= script.size) throw AssertionError("walk $i was never expected (script has ${script.size})")
                val step = script[i]
                if (step != null) throw step
            },
            sleepMs = { sleeps += it },
            isStopRequested = { sleeps.size >= stopAfterSleepNumber },
            log = { logs += it },
        )
    }

    private val eproto = 71
    private val eintr = 4
    private val epipe = 32
    private val eio = 5
    private val ebusy = 16

    // TA1: a walk that succeeds at once with cap 5: Outcome.Opened, exactly 1 walk, no sleep, nothing logged.
    // TA2: a DAC that accepts the interface the first time starts exactly as before: no extra transfer, no added wait.
    // TA3: Rite of the Second Asking I1 (a first-try success issues exactly today's transfers with today's waits).
    @Test
    fun `first-try success is one walk and no sleep`() {
        val rig = Rig(listOf(null))
        assertSame(Outcome.Opened, rig.run(5))
        assertEquals(1, rig.walks)
        assertTrue(rig.sleeps.isEmpty())
        assertTrue(rig.logs.isEmpty())
    }

    // TA1: for each transient errno (71, 4, 32, 5, 16), a refusing first walk then a succeeding one at cap 5: Opened, 2 walks, one sleep of 100 ms, the refusal logged once naming its errno.
    // TA2: a DAC that refuses the select and accepts it on the second asking plays the track after a short pause, with no replug.
    // TA3: Rite of the Second Asking section 2 Tier B (one re-walk after a plain 100 ms wait); I5' (the transient set).
    @Test
    fun `a transient refusal then success re-walks once after 100 ms`() {
        for (errno in listOf(eproto, eintr, epipe, eio, ebusy)) {
            val rig = Rig(listOf(refusal(errno), null))
            assertSame("errno $errno", Outcome.Opened, rig.run(5))
            assertEquals("errno $errno", 2, rig.walks)
            assertEquals("errno $errno", listOf(100L), rig.sleeps)
            assertEquals("errno $errno: logged once", 1, rig.logs.size)
            assertTrue("errno $errno: the log names the errno", rig.logs[0].contains("errno=$errno"))
        }
    }

    // TA1: an ENOSPC (28) refusal then success, and an ENOMEM (12) refusal then success, at cap 5: each Opened, 2 walks, one sleep of 100 ms, the refusal logged once naming its errno.
    //      Three ENOSPC refusals in a row fail after exactly 3 walks with sleeps [100, 300] (a bandwidth refusal is bounded like any transient one).
    // TA2: a DAC that refused for bandwidth is asked again after a short pause and plays, with no replug.
    // TA3: Rite of the Second Asking Amendment A1 (ENOSPC and ENOMEM join the transient set, so Tier B re-walks them); section 12 Proof.
    @Test
    fun `an ENOSPC or ENOMEM refusal is re-walked`() {
        for (errno in listOf(28, 12)) {
            val rig = Rig(listOf(refusal(errno), null))
            assertSame("errno $errno", Outcome.Opened, rig.run(5))
            assertEquals("errno $errno", 2, rig.walks)
            assertEquals("errno $errno", listOf(100L), rig.sleeps)
            assertEquals("errno $errno: logged once", 1, rig.logs.size)
            assertTrue("errno $errno: the log names the errno", rig.logs[0].contains("errno=$errno"))
        }
        val last = refusal(28)
        val exhausted = Rig(listOf(refusal(28), refusal(12), last, null))
        assertSame(last, (exhausted.run(5) as Outcome.Failed).error)
        assertEquals(3, exhausted.walks)
        assertEquals(listOf(100L, 300L), exhausted.sleeps)
    }

    // TA1: two transient refusals then success at cap 5: Opened, 3 walks, sleeps exactly [100, 300] ms, the first refusal logged once (not per re-walk).
    // TA2: a DAC slow to settle is given two more askings with a growing pause and then plays; the waits add only 400 ms.
    // TA3: Rite of the Second Asking section 2 Tier B (at most 2 re-walks, waits 100 then 300 ms).
    @Test
    fun `two transient refusals then success re-walks twice after 100 then 300 ms`() {
        val rig = Rig(listOf(refusal(eproto), refusal(epipe), null))
        assertSame(Outcome.Opened, rig.run(5))
        assertEquals(3, rig.walks)
        assertEquals(listOf(100L, 300L), rig.sleeps)
        assertEquals(1, rig.logs.size)
    }

    // TA1: three transient refusals in a row at cap 5: Outcome.Failed after exactly 3 walks (the original plus two re-walks), sleeps [100, 300], the carried error is the LAST walk's throw.
    // TA2: a DAC that refuses every asking is failed after a bounded time and the error shows; the listener is not left waiting indefinitely.
    // TA3: Rite of the Second Asking section 2 Tier B ("the count is the bound"), section 7 TRIPWIRE (refusal outlasting the budget).
    @Test
    fun `three transient refusals fail after exactly three walks`() {
        val third = refusal(ebusy, attempts = 5)
        val rig = Rig(listOf(refusal(eproto), refusal(epipe), third, null))
        val out = rig.run(5)
        assertTrue(out.toString(), out is Outcome.Failed)
        assertSame(third, (out as Outcome.Failed).error)
        assertEquals(3, rig.walks)
        assertEquals(listOf(100L, 300L), rig.sleeps)
    }

    // TA1: a refusal with a device-gone errno (19, 2, 108) at cap 5: Failed after 1 walk, no sleep, the carried error is that walk's throw.
    // TA2: a DAC that was unplugged fails at once as "connection lost"; the listener is not made to wait behind re-asking a device that is not there.
    // TA3: Rite of the Second Asking I2 (no retry or re-walk follows a device-gone errno).
    @Test
    fun `a device-gone refusal is never re-walked`() {
        for (errno in listOf(19, 2, 108)) {
            val e = refusal(errno)
            val rig = Rig(listOf(e, null))
            assertSame("errno $errno", e, (rig.run(5) as Outcome.Failed).error)
            assertEquals("errno $errno", 1, rig.walks)
            assertTrue("errno $errno", rig.sleeps.isEmpty())
        }
    }

    // TA1: a refusal ending in ETIMEDOUT (110) at cap 5: Failed after 1 walk, no sleep (the native tier already spent its one allowed re-asking of a timeout).
    // TA2: a DAC whose control endpoint times out costs at most the native timeouts, not a further stack of them on top; the failure shows promptly.
    // TA3: Rite of the Second Asking section 2 ("Tier B never re-walks after a walk that ended in ETIMEDOUT"); I5'.
    @Test
    fun `a timeout refusal is never re-walked`() {
        val e = refusal(110, attempts = 2)
        val rig = Rig(listOf(e, null))
        assertSame(e, (rig.run(5) as Outcome.Failed).error)
        assertEquals(1, rig.walks)
        assertTrue(rig.sleeps.isEmpty())
    }

    // TA1: a refusal with an OTHER errno (22 EINVAL, 25 ENOTTY, 84 EILSEQ) and a throw that is no refusal at all (an IllegalStateException "dup_failed", a RuntimeException with a null message):
    //      each ends Failed after 1 walk with no sleep and the throw itself carried.
    // TA2: a DAC refusal that can never succeed, or a failure unrelated to the interface select, is reported at once and is not retried.
    // TA3: Rite of the Second Asking I5' (all others fail fast); section 7 (other open failures untouched).
    @Test
    fun `an other-errno refusal and a non-refusal throw fail after one walk`() {
        val nullMessage: String? = null
        val throws = listOf<Throwable>(
            refusal(22, 1), refusal(25, 1), refusal(84, 1),
            IllegalStateException("Native transport open failed: dup_failed"),
            RuntimeException(nullMessage),
        )
        for (e in throws) {
            val rig = Rig(listOf(e, null))
            assertSame("$e", e, (rig.run(5) as Outcome.Failed).error)
            assertEquals("$e", 1, rig.walks)
            assertTrue("$e", rig.sleeps.isEmpty())
        }
    }

    // TA1: a transient refusal with effectiveAttemptCap 1: Failed after 1 walk and no sleep; the same refusal at cap 2 re-walks (so the cap is what stops it).
    // TA2: with Communion Attempts at 1 the Engine behaves exactly as before this rite: one asking, no wait, no second try.
    // TA3: Rite of the Second Asking I3 (Communion Attempts = 1 reproduces today's behaviour exactly); section 2 ("Slider = 1 disables Tier B").
    @Test
    fun `cap one disables the re-walk`() {
        val e = refusal(eproto)
        val one = Rig(listOf(e, null))
        assertSame(e, (one.run(1) as Outcome.Failed).error)
        assertEquals(1, one.walks)
        assertTrue(one.sleeps.isEmpty())

        val two = Rig(listOf(e, null))
        assertSame(Outcome.Opened, two.run(2))
        assertEquals(2, two.walks)
    }

    // TA1: a transient refusal, and the stop probe turns true once the first wait has happened: Outcome.Cancelled, exactly 1 walk (no second walk after the wait), exactly one sleep.
    //      A control rig whose stop never fires re-walks and opens (so the Cancelled result is caused by the stop).
    // TA2: a track skipped or stopped while its DAC is being re-asked ends quietly with no error bubble and no further USB transfer.
    // TA3: Rite of the Second Asking I4 (a stop ends the tier before its next transfer; the session ends CANCELLED, never ERROR).
    @Test
    fun `a stop seen after the wait cancels with no second walk`() {
        val stopped = Rig(listOf(refusal(eproto), null), stopAfterSleepNumber = 1)
        assertSame(Outcome.Cancelled, stopped.run(5))
        assertEquals(1, stopped.walks)
        assertEquals(listOf(100L), stopped.sleeps)

        val control = Rig(listOf(refusal(eproto), null))
        assertSame(Outcome.Opened, control.run(5))
        assertEquals(2, control.walks)
    }

    // TA1: a stop that fires only after the SECOND wait (first re-walk refused again): Cancelled after exactly 2 walks and sleeps [100, 300]; no third walk.
    // TA2: a skip during the longer wait still ends the track quietly before any further USB transfer.
    // TA3: Rite of the Second Asking I4 (stop checked at every walk boundary).
    @Test
    fun `a stop after the second wait cancels before the third walk`() {
        val rig = Rig(listOf(refusal(eproto), refusal(epipe), null), stopAfterSleepNumber = 2)
        assertSame(Outcome.Cancelled, rig.run(5))
        assertEquals(2, rig.walks)
        assertEquals(listOf(100L, 300L), rig.sleeps)
    }

    // TA1: first walk transient-refused, the re-walk throws a non-refusal (IllegalStateException "uac2 configure failed"): Failed carrying THAT throw (not the first refusal), 2 walks, one sleep.
    //      The same with a re-walk that throws a device-gone refusal: Failed carrying it, no third walk.
    // TA2: when the second asking meets a different fault, the error the listener sees is the latest, truthful one, not the stale first refusal.
    // TA3: Rite of the Second Asking section 2 ("If a re-walk's configurePreOpen throws, that throw ends the tier and is the session's error"); I2.
    @Test
    fun `a re-walk that throws something else ends with that throw`() {
        val first = refusal(eproto)
        val other = IllegalStateException("uac2 configure failed")
        val rig = Rig(listOf(first, other, null))
        assertSame(other, (rig.run(5) as Outcome.Failed).error)
        assertEquals(2, rig.walks)
        assertEquals(listOf(100L), rig.sleeps)

        val gone = refusal(19)
        val rig2 = Rig(listOf(first, gone, null))
        assertSame(gone, (rig2.run(5) as Outcome.Failed).error)
        assertEquals(2, rig2.walks)
    }

    // TA1: REWALK_WAITS_MS is exactly [100, 300] (a value pin on the public constant; the behavioural tests above would also fail on a different schedule).
    // TA2: the pause the listener can feel between askings is the ruled 100 ms then 300 ms.
    // TA3: Rite of the Second Asking section 2 Tier B (plain waits 100 ms, then 300 ms).
    @Test
    fun `the rewalk waits are the ruled hundred and three hundred`() {
        assertEquals(listOf(100L, 300L), SecondAsking.REWALK_WAITS_MS)
    }

    // TA1: a refusal whose errno is TRANSIENT (32 EPIPE) but whose text ends "_timeout=1" at cap 5: Failed after exactly 1 walk, no sleep, the carried error is that throw. The control, the same text WITHOUT
    //      the suffix, re-walks and opens (2 walks, sleep [100]), so the suffix alone is what stopped it.
    // TA2: a DAC whose select already timed out during the native attempts is not asked a third time on top of a slow endpoint: the failure shows promptly instead of after stacked control timeouts.
    // TA3: Rite of the Second Asking section 2 ("Tier B never re-walks after a walk that ended in ETIMEDOUT") as cured at G1 (SecondAsking never re-walks when timeoutSeen, whatever the kind); I5'.
    @Test
    fun `a transient refusal that saw a timeout is never re-walked`() {
        val timedOut = IllegalStateException("Native transport open failed: setinterface_failed_errno=32_attempts=5_timeout=1")
        val rig = Rig(listOf(timedOut, null))
        assertSame(timedOut, (rig.run(5) as Outcome.Failed).error)
        assertEquals(1, rig.walks)
        assertTrue(rig.sleeps.isEmpty())

        val control = Rig(listOf(refusal(epipe), null))
        assertSame(Outcome.Opened, control.run(5))
        assertEquals(2, control.walks)
        assertEquals(listOf(100L), control.sleeps)
    }
}
