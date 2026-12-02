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

package com.voxmachinaaudio.player.heretical.session

import android.media.AudioDeviceInfo
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.bt.BtRoutePreferences
import com.voxmachinaaudio.player.bt.BtRouteRepository
import com.voxmachinaaudio.player.heretical.HereticalPipelineEvent
import com.voxmachinaaudio.player.heretical.dsd.HereticalDsdWitness
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import java.util.UUID

/**
 * Behavioural proof for Rite of the Doubted Tongue G3-C (ruling F-G3-4): under the
 * processing-active (heretical) mode, a DSD file whose container the host witness refused is
 * refused typed by [HereticalSessionFactory.create] BEFORE any decoder is opened.
 *
 * ## Construction posture (Robolectric)
 *
 * The factory is constructed directly (as [com.voxmachinaaudio.player.heretical.RouteDisconnectBarrierBehavioralTest]
 * constructs the pipeline): a real [BtRouteRepository] and a DataStore-backed
 * [BtRoutePreferences] over Robolectric stubs, a built-in speaker output registered on the
 * shadow audio manager so [HereticalSessionFactory.create] reaches the audio-source build on the
 * [HereticalRouteSelection.BuiltInSpeaker] route, and a rejection-capturing event sink. The
 * entry is `create(...)` itself - the nearest (and the real) entry that reaches the audio-source
 * build; no sink is opened because the refusal returns first.
 *
 * ## The ordering oracle
 *
 * The active track URI is `null` in every case. A DSD refusal that did not precede the PCM
 * ladder would surface as the no-audio-source rejection (the ladder's first check); a refusal
 * that did precede it surfaces as the container rejection. The control case pins that the null
 * URI really does produce the no-audio-source rejection when the witness is merely absent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HereticalSessionFactoryContainerRefusedTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()

    private class Built(
        val factory: HereticalSessionFactory,
        val rejections: MutableList<String>,
    )

    private fun makePreferences(): BtRoutePreferences {
        val file = tmp.newFile("g3c_prefs_${UUID.randomUUID()}.preferences_pb")
        val store = PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null,
            migrations = emptyList(),
            scope = CoroutineScope(dispatcher),
            produceFile = { file.absolutePath.toPath() },
        )
        return BtRoutePreferences(store)
    }

    private fun build(witness: HereticalDsdWitness): Built {
        val ctx = RuntimeEnvironment.getApplication()
        val audioManager = ctx.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
        shadowOf(audioManager).setOutputDevices(
            listOf(AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()),
        )
        val rejections = mutableListOf<String>()
        val factory = HereticalSessionFactory(
            appContext = ctx,
            btRouteRepository = BtRouteRepository(ctx, CoroutineScope(dispatcher)),
            btRoutePreferences = makePreferences(),
            getDisplayName = { "Refused Album Track" },
            readRequestIdentity = { RequestIdentity(songId = null, uri = null, mime = null, dsdWitness = witness) },
            getEqConfiguration = { null },
            getConvolverConfiguration = { null },
            getLoadedConvolverIr = { null },
            getCrossfeedConfiguration = { null },
            getAuditoryCompConfiguration = { null },
            getResamplerFilterMode = { ResamplerFilterMode.MATHEMATICAL },
            abandonRoomRestore = {},
            dispatchEvent = { event ->
                if (event is HereticalPipelineEvent.SessionRejected) rejections += event.reason
            },
        )
        return Built(factory, rejections)
    }

    /**
     * TA1 (what tested): Builds the session factory with a host witness reporting a refused DSD
     *   container and NO active track URI, then calls `create` on the built-in speaker route;
     *   asserts the result is a rejection whose reason is the DSD-container refusal (not the
     *   no-audio-source reason that the null URI would produce if the refusal came after the
     *   PCM ladder's first check).
     *
     * TA2 (user-observable): A DSD file whose container is damaged is refused with the
     *   explanation that the Engine could not accept the file's container, in the
     *   processing-active mode, before the phone's own decoders are ever handed the file - the
     *   file is never quietly turned into PCM and played.
     *
     * TA3 (semantics): Preserves Rite of the Doubted Tongue G3-C (ruling F-G3-4) and Charter
     *   section XI.1 (a DSD decode is a conversion in fact; the Engine does not hand known DSD to
     *   a converting decoder): the refusal must precede the PCM ladder, which the null URI
     *   proves by ordering.
     */
    @Test
    fun `a refused DSD container is rejected typed before the PCM ladder runs`() = runTest(dispatcher) {
        val built = build(HereticalDsdWitness.ContainerRefused("fmt chunk refused"))

        val result = built.factory.create(
            targetFrames = 1_000L,
            routeSelection = HereticalRouteSelection.BuiltInSpeaker,
        )

        assertTrue("create must reject, got $result", result is HereticalSessionFactory.CreateResult.Rejected)
        assertEquals(
            HereticalSessionFactory.RejectionReason.DSD_CONTAINER_REFUSED,
            (result as HereticalSessionFactory.CreateResult.Rejected).reason,
        )
    }

    /**
     * TA1 (what tested): Same construction as the refusal case but with an absent DSD witness and
     *   no active track URI; calls `create` and asserts the rejection reason is the
     *   no-audio-source reason - the ordering oracle's control.
     *
     * TA2 (user-observable): A track the Engine does not recognise as DSD and that has no
     *   playable location is reported as having no audio source, not mis-reported as a damaged
     *   DSD container; a listener is never told a file is DSD when nothing says it is.
     *
     * TA3 (semantics): Preserves Charter section XI.1 (no fidelity claim without a witnessed
     *   basis) and gives the G3-C ordering test its meaning: the null URI demonstrably yields the
     *   no-audio-source reason on the ladder path, so the refusal case passing proves the
     *   refusal precedes it.
     */
    @Test
    fun `an absent DSD witness with no track location is rejected as no audio source`() = runTest(dispatcher) {
        val built = build(HereticalDsdWitness.Absent)

        val result = built.factory.create(
            targetFrames = 1_000L,
            routeSelection = HereticalRouteSelection.BuiltInSpeaker,
        )

        assertTrue("create must reject, got $result", result is HereticalSessionFactory.CreateResult.Rejected)
        assertEquals(
            HereticalSessionFactory.RejectionReason.NO_AUDIO_SOURCE,
            (result as HereticalSessionFactory.CreateResult.Rejected).reason,
        )
    }

    /**
     * TA1 (what tested): With a refused-container witness, calls `create` and reads the rejection
     *   message the factory published; asserts it contains the container sentence and does not
     *   contain the sentence that says the track "proved to be DSD only once a decoder opened it".
     *
     * TA2 (user-observable): The listener reads that the Engine could not accept the DSD file's
     *   container - and is never told the false story that the file only turned out to be DSD
     *   after a decoder opened it, when the Engine knew it was DSD from the file's own header.
     *
     * TA3 (semantics): Preserves Charter section XI.1 (one true account of the received bytes) and
     *   Rite of the Doubted Tongue G3-C: the typed copy is the lane-neutral container sentence,
     *   not the decoded-DSD sentence whose first clause is false for this file.
     */
    @Test
    fun `the published rejection names the container and not a late decoder discovery`() = runTest(dispatcher) {
        val built = build(HereticalDsdWitness.ContainerRefused("fmt chunk refused"))

        built.factory.create(
            targetFrames = 1_000L,
            routeSelection = HereticalRouteSelection.BuiltInSpeaker,
        )

        assertEquals("exactly one rejection must be published", 1, built.rejections.size)
        val message = built.rejections.single()
        assertTrue(
            "the message must carry the container sentence: $message",
            message.contains("The Engine could not accept this DSD file's container, so it was not played."),
        )
        assertFalse(
            "the message must not claim a decoder discovered the DSD: $message",
            message.contains("proved to be DSD only once a decoder opened it"),
        )
    }
}
