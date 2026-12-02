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

import com.voxmachinaaudio.player.engine.session.SessionLifecycleManagerFixture.dsdPcmProbe
import com.voxmachinaaudio.player.engine.session.SessionLifecycleManagerFixture.floatProbe
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Coda of the Even Interval, I-C2: the pipeline installers of the REAL [SessionLifecycleManager]
 * (`installFloatPipeline`, `installDsdPcmPipeline`, `retireDsdPcmPipeline`). Stop is observed through the
 * stop flag each pipeline was built with. Attestation standard: `Doctrine/test_attestation_charter.md`.
 *
 * DECLARED fakes (TA3): the pipelines are inert (a never-started producer thread, a private ring, a finite
 * stub source); the manager's collaborators are no-ops ([SessionLifecycleManagerFixture]).
 */
class SessionLifecycleManagerInstallersTest {

    private fun settledOne(slm: SessionLifecycleManager) {
        val nonNull = listOf(slm.activeSessionPipeline, slm.activeDsdPcmPipeline).count { it != null }
        assertTrue("settled state: exactly one of the float/DsdPcm pair is non-null (was $nonNull)", nonNull == 1)
    }

    /**
     * TA1 (what tested): Installing the SAME float instance twice neither stops it nor disturbs the pointer;
     *   installing a different float instance stops the old one only, never the new; the same holds for two
     *   DsdPcm installs.
     * TA2 (user-observable): A repeated install (a re-published pipeline) never silences the track that is playing.
     * TA3 (semantics): Campaign I-C2 "Install order": each installer is identity-safe, doing nothing to the same
     *   instance.
     */
    @Test
    fun `installers are identity-safe and retire only a different same-domain instance`() {
        val slm = SessionLifecycleManagerFixture.build()
        val a = floatProbe(48_000)
        val b = floatProbe(48_000)
        slm.installFloatPipeline(a.pipeline)
        slm.installFloatPipeline(a.pipeline)
        assertSame(a.pipeline, slm.activeSessionPipeline)
        assertFalse("re-installing the same float instance must not stop it", a.stopRequested)
        slm.installFloatPipeline(b.pipeline)
        assertSame(b.pipeline, slm.activeSessionPipeline)
        assertTrue("the replaced float pipeline is stopped", a.stopRequested)
        assertFalse("the incoming float pipeline is not stopped", b.stopRequested)

        val slm2 = SessionLifecycleManagerFixture.build()
        val c = dsdPcmProbe(352_800)
        val d = dsdPcmProbe(705_600)
        slm2.installDsdPcmPipeline(c.pipeline)
        slm2.installDsdPcmPipeline(c.pipeline)
        assertSame(c.pipeline, slm2.activeDsdPcmPipeline)
        assertFalse("re-installing the same decimator instance must not stop it", c.stopRequested)
        slm2.installDsdPcmPipeline(d.pipeline)
        assertSame(d.pipeline, slm2.activeDsdPcmPipeline)
        assertTrue(c.stopRequested)
        assertFalse(d.stopRequested)
        settledOne(slm2)
    }

    /**
     * TA1 (what tested): A non-null float install while a decimator is active stops (requestStop observed) and
     *   nulls the decimator, leaving the float pointer on the new pipeline; the mirror DsdPcm install while a float
     *   pipeline is active stops and nulls the float pipeline. After each, exactly one pointer is non-null.
     * TA2 (user-observable): After a DSD to PCM change a seek reaches a live pipeline, never a stopped decimator;
     *   after PCM to DSD it reaches the live decimator.
     * TA3 (semantics): Campaign I-C2 "Settled state" and F2: the cross-domain pointer is retired by the install.
     */
    @Test
    fun `a non-null install in one domain stops and nulls the other domain`() {
        val slm = SessionLifecycleManagerFixture.build()
        val dsd = dsdPcmProbe(352_800)
        slm.installDsdPcmPipeline(dsd.pipeline)
        settledOne(slm)
        val flac = floatProbe(44_100)
        slm.installFloatPipeline(flac.pipeline)
        assertSame(flac.pipeline, slm.activeSessionPipeline)
        assertNull("the decimator pointer is nulled", slm.activeDsdPcmPipeline)
        assertTrue("the outgoing decimator is stopped", dsd.stopRequested)
        assertFalse(flac.stopRequested)
        settledOne(slm)

        val dsd2 = dsdPcmProbe(705_600)
        slm.installDsdPcmPipeline(dsd2.pipeline)
        assertSame(dsd2.pipeline, slm.activeDsdPcmPipeline)
        assertNull("the float pointer is nulled", slm.activeSessionPipeline)
        assertTrue("the outgoing float pipeline is stopped", flac.stopRequested)
        assertFalse(dsd2.stopRequested)
        settledOne(slm)
    }

    /**
     * TA1 (what tested): A null install in either domain retires nothing: the other domain's pointer stays and its
     *   stop flag stays clear.
     * TA2 (user-observable): Clearing a slot during teardown cannot silence the other domain's live track.
     * TA3 (semantics): Campaign I-C2 "Null installs": null never retires anything.
     */
    @Test
    fun `a null install retires nothing in the other domain`() {
        val slm = SessionLifecycleManagerFixture.build()
        val dsd = dsdPcmProbe(352_800)
        slm.installDsdPcmPipeline(dsd.pipeline)
        slm.installFloatPipeline(null)
        assertSame(dsd.pipeline, slm.activeDsdPcmPipeline)
        assertFalse("a null float install must not stop the decimator", dsd.stopRequested)

        val slm2 = SessionLifecycleManagerFixture.build()
        val flac = floatProbe(44_100)
        slm2.installFloatPipeline(flac.pipeline)
        slm2.installDsdPcmPipeline(null)
        assertSame(flac.pipeline, slm2.activeSessionPipeline)
        assertFalse("a null decimator install must not stop the float pipeline", flac.stopRequested)
    }

    /**
     * TA1 (what tested): [SessionLifecycleManager.retireDsdPcmPipeline] stops and nulls an active decimator and
     *   never touches an active float pipeline (pointer kept, stop flag clear); called with no decimator it is a
     *   no-op.
     * TA2 (user-observable): The session-start path with no decimator pending cannot silence a PCM track.
     * TA3 (semantics): Campaign I-C2 "The no-DsdPcm path": the unconditional retire form never touches the float
     *   pointer.
     */
    @Test
    fun `retireDsdPcmPipeline stops the decimator only and never touches float`() {
        val slm = SessionLifecycleManagerFixture.build()
        val flac = floatProbe(44_100)
        slm.installFloatPipeline(flac.pipeline)
        slm.retireDsdPcmPipeline()
        assertSame(flac.pipeline, slm.activeSessionPipeline)
        assertFalse(flac.stopRequested)
        assertNull(slm.activeDsdPcmPipeline)

        // A transient with both set (lawful between the two writes) is retired on the decimator side only.
        val dsd = dsdPcmProbe(352_800)
        slm.activeDsdPcmPipeline = dsd.pipeline
        slm.retireDsdPcmPipeline()
        assertNull(slm.activeDsdPcmPipeline)
        assertTrue("the decimator is stopped", dsd.stopRequested)
        assertNotNull("the float pointer is untouched", slm.activeSessionPipeline)
        assertFalse(flac.stopRequested)
    }
}
