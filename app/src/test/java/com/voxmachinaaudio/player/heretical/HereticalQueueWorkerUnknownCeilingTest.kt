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

package com.voxmachinaaudio.player.heretical

import android.media.AudioDeviceInfo
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.bt.BtRoutePreferences
import com.voxmachinaaudio.player.bt.BtRouteRepository
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalMediaSyncProjection
import com.voxmachinaaudio.player.heretical.dsd.HereticalDsdWitness
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory
import com.voxmachinaaudio.player.heretical.session.RequestIdentity
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.Path.Companion.toPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowLog
import java.util.UUID

/**
 * Rite of the Witnessed Family G3, cure order E10: the Heretical worker's content target is ALWAYS the unknown ceiling
 * (Long.MAX_VALUE / 2), whatever length the queue states; a track ends only when its source ends (I9).
 *
 * DECLARED SEAMS: the [HereticalQueueWorkerPlaytimeRefusalTest] harness (Robolectric sdk-34; real worker, real factory,
 * real lifecycle manager; the request has no URI, so `create` rejects before any decoder). The target the worker hands
 * `create` is read from the worker's own existing startTrack line (ShadowLog), the one place it is observable before
 * the factory's native decoder.
 * Hand figure: a queue stating 60,000 ms at 48 kHz would have been 2,928,000 frames (+1 s margin) before the cure.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HereticalQueueWorkerUnknownCeilingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob())

    @After
    fun tearDown() { scope.cancel() }

    private class Queue(override val currentTrackDurationMs: Long) : HereticalQueueSource {
        override val currentTrackUri: String? = "content://track/1"
        override val currentTrackTitle: String? = "T"
        override val currentTrackArtist: String? = "A"
        override val currentTrackAlbumArtUri: String? = null
        override val currentTrackStoredDurationMs: Long = 3_106L
        override fun advance() {}
        override fun previous() {}
    }

    /** The A2DP output the shadow lists; the builder names no product, so the route takes whatever name it carries. */
    private val a2dp: AudioDeviceInfo = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP).build()

    private fun worker(queue: Queue): HereticalQueueWorker {
        val ctx = RuntimeEnvironment.getApplication()
        val audioManager = ctx.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
        shadowOf(audioManager).setOutputDevices(listOf(
            AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build(),
            // A paired A2DP output, so a Bt selection makes the FACTORY log the target it received (create's
            // "BT route resolved ... targetFrames=" line), the receiving end of the call.
            a2dp,
        ))
        val file = tmp.newFile("ceiling_prefs_${UUID.randomUUID()}.preferences_pb")
        val prefs = BtRoutePreferences(
            PreferenceDataStoreFactory.createWithPath(corruptionHandler = null, migrations = emptyList(), scope = scope, produceFile = { file.absolutePath.toPath() }),
        )
        val factory = HereticalSessionFactory(
            appContext = ctx,
            btRouteRepository = BtRouteRepository(ctx, scope),
            btRoutePreferences = prefs,
            getDisplayName = { "ceiling" },
            readRequestIdentity = { RequestIdentity(songId = 1L, uri = null, mime = null, dsdWitness = HereticalDsdWitness.Absent) },
            getEqConfiguration = { null },
            getConvolverConfiguration = { null },
            getLoadedConvolverIr = { null },
            getCrossfeedConfiguration = { null },
            getAuditoryCompConfiguration = { null },
            getResamplerFilterMode = { ResamplerFilterMode.MATHEMATICAL },
            abandonRoomRestore = {},
            dispatchEvent = { },
        )
        return HereticalQueueWorker(
            scope = scope,
            queueSource = queue,
            sessionFactory = factory,
            lifecycleManager = HereticalLifecycleManager(scope = scope, controller = HereticalController(), mediaSyncProjection = HereticalMediaSyncProjection(queue)),
            btRoutePreferencesFlow = kotlinx.coroutines.flow.emptyFlow(),
        )
    }

    private fun targetHandedToCreate(queueMs: Long): Long = runBlocking {
        withTimeout(10_000) {
            ShadowLog.clear()
            val w = worker(Queue(queueMs))
            w.launchStartTrack(HereticalRouteSelection.BuiltInSpeaker, 48_000, 0L) { }
            (HereticalQueueWorker::class.java.getDeclaredField("build").also { it.isAccessible = true }.get(w) as Job?)?.join()
            val line = ShadowLog.getLogsForTag("HereticalQueueWorker").map { it.msg }.single { it.startsWith("startTrack: uri=") }
            Regex("""targetFrames=(-?\d+)""").find(line)!!.groupValues[1].toLong()
        }
    }

    /**
     * TA1 (what tested): the real worker's startTrack, with the queue stating 60,000 ms, then -1, hands `create` the
     *   unknown ceiling (Long.MAX_VALUE / 2) both times, never 2,928,000 frames.
     * TA2 (user-observable): on Heretical no length the queue or the library states can end a track early.
     * TA3 (semantics): I9; the cure order's E10 (the stored-length branch deleted).
     */
    @Test
    fun `the worker's content target is the unknown ceiling whatever the queue states`() {
        assertEquals(Long.MAX_VALUE / 2, targetHandedToCreate(60_000L))
        assertEquals(Long.MAX_VALUE / 2, targetHandedToCreate(-1L))
    }

    /** The target the FACTORY received, read from its own route log; the worker's log is not consulted. */
    private fun targetReceivedByFactory(queueMs: Long): Long = runBlocking {
        val w = worker(Queue(queueMs))
        // The repository refreshes its routes on the main looper; drain it so the A2DP route is listed.
        shadowOf(android.os.Looper.getMainLooper()).idle()
        withTimeout(10_000) {
            ShadowLog.clear()
            w.launchStartTrack(
                HereticalRouteSelection.Bt(a2dp.productName.toString(), com.voxmachinaaudio.player.bt.BtProfile.A2DP), 48_000, 0L,
            ) { }
            (HereticalQueueWorker::class.java.getDeclaredField("build").also { it.isAccessible = true }.get(w) as Job?)?.join()
            val line = ShadowLog.getLogsForTag("HereticalSessionFactory").map { it.msg }
                .singleOrNull { it.startsWith("create: BT route resolved") }
                ?: error("the factory never logged its received target: " +
                    ShadowLog.getLogsForTag("HereticalSessionFactory").joinToString(" | ") { it.msg })
            Regex("""targetFrames=(-?\d+)""").find(line)!!.groupValues[1].toLong()
        }
    }

    /**
     * TA1 (what tested): the real worker's startTrack with a Bt selection whose route is listed; the target is read from
     *   the real [HereticalSessionFactory.create]'s own log of the `targetFrames` it RECEIVED, with the queue stating
     *   60,000 ms, then -1: the unknown ceiling (Long.MAX_VALUE / 2) both times.
     * TA2 (user-observable): on Heretical no length the queue or the library states can end a track early.
     * TA3 (semantics): I9; cure order E10. Mutation caught that the worker-log test did not: the worker logging its
     *   ceiling but passing `create` any other value (a stored or declared length).
     */
    @Test
    fun `the factory receives the unknown ceiling whatever the queue states`() {
        assertEquals(Long.MAX_VALUE / 2, targetReceivedByFactory(60_000L))
        assertEquals(Long.MAX_VALUE / 2, targetReceivedByFactory(-1L))
    }
}
