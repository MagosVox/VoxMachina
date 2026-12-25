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
import android.media.AudioFormat
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.bt.BtRoutePreferences
import com.voxmachinaaudio.player.bt.BtRouteRepository
import com.voxmachinaaudio.player.common.SessionClipLedger
import com.voxmachinaaudio.player.heretical.dsd.HereticalDsdWitness
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okio.Path.Companion.toPath
import org.junit.After
import org.junit.Assert.assertNull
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
import org.robolectric.shadows.ShadowLog
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext

/**
 * The real factory's admission of a next song: one that would play on another device or in another format is not joined.
 *
 * DECLARED SEAMS: the factory's private next-song build and its private output resolution are reached by reflection; a session
 * cannot be created here (the native decoder), so the running session's facts are given directly. The build stops at the refusal
 * or, for the control, at the request's missing file.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HereticalJoinAdmissionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob())

    @After
    fun tearDown() { scope.cancel() }

    private fun factory(): HereticalSessionFactory {
        val ctx = RuntimeEnvironment.getApplication()
        val audio = ctx.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
        shadowOf(audio).setOutputDevices(listOf(AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()))
        val file = tmp.newFile("admission.preferences_pb").also { it.delete() }
        return HereticalSessionFactory(
            appContext = ctx,
            btRouteRepository = BtRouteRepository(ctx, scope),
            btRoutePreferences = BtRoutePreferences(
                PreferenceDataStoreFactory.createWithPath(corruptionHandler = null, migrations = emptyList(), scope = scope, produceFile = { file.absolutePath.toPath() }),
            ),
            getDisplayName = { "current" },
            readRequestIdentity = { error("the next song's build reads only its own request") },
            getEqConfiguration = { null },
            getConvolverConfiguration = { null },
            getLoadedConvolverIr = { null },
            getCrossfeedConfiguration = { null },
            getAuditoryCompConfiguration = { null },
            getResamplerFilterMode = { ResamplerFilterMode.MATHEMATICAL },
            abandonRoomRestore = {},
            dispatchEvent = { },
        )
    }

    private fun field(target: Any, name: String): Any? = target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    /**
     * TA1: with the running session on the built-in speaker: a context naming another device id is refused for the device; the
     *   same device with another output format is refused for the format; the matching pair, and one differing only in buffer size, pass both
     *   checks (and then fail on the request's missing file). None returns a staged song here.
     * TA2: a song that would come out of another device, or at another rate or depth, is started afresh and is never poured into
     *   the running track.
     * TA3: local contract: a next song is staged only for the same device, output format and PCM treatment.
     */
    @Test
    fun `another device or format is not joined`() {
        val factory = factory()
        val type = HereticalSessionFactory::class.java
        val route = HereticalRouteSelection.BuiltInSpeaker
        val output = type.declaredMethods.first { it.name == "resolveOutput" }.apply { isAccessible = true }
            .invoke(factory, route, Long.MAX_VALUE / 2, "current", null)!!
        val format = field(output, "format") as HereticalAudioFormat
        val deviceId = (field(output, "preferredDevice") as AudioDeviceInfo).id

        val contextClass = type.declaredClasses.first { it.simpleName == "JoinContext" }
        val constructor = contextClass.declaredConstructors.first { it.parameterTypes.size == 6 }.apply { isAccessible = true }
        val stage = type.declaredMethods.first { it.name == "stageNextSong" }.apply { isAccessible = true }

        fun refusal(device: Int, asked: HereticalAudioFormat): String {
            ShadowLog.clear()
            val context = constructor.newInstance(route, device, asked, snapshot("current", asked.sampleRateHz), SessionClipLedger(), null)
            val next = HereticalNextTrack(7L, null, "next") { RequestIdentity(7L, null, null, HereticalDsdWitness.Absent) }
            val done = object : Continuation<Any?> {
                override val context = EmptyCoroutineContext
                override fun resumeWith(result: Result<Any?>) {}
            }
            assertNull("nothing is staged", stage.invoke(factory, next, null, context, done))
            return ShadowLog.getLogs().last { it.msg.startsWith("join refused") }.msg
        }

        val otherRate = HereticalAudioFormat(format.sampleRateHz * 2, format.encoding, format.bufferSizeBytes)
        val otherDepth = HereticalAudioFormat(
            format.sampleRateHz,
            if (format.encoding == AudioFormat.ENCODING_PCM_16BIT) AudioFormat.ENCODING_PCM_FLOAT else AudioFormat.ENCODING_PCM_16BIT,
            format.bufferSizeBytes,
        )
        val otherBuffer = HereticalAudioFormat(format.sampleRateHz, format.encoding, format.bufferSizeBytes * 2)
        val buffered = refusal(deviceId, otherBuffer)
        assertTrue("another buffer size alone is joined: $buffered", !buffered.contains("another output"))
        assertTrue(refusal(deviceId + 1, format).contains("another output device"))
        assertTrue(refusal(deviceId, otherRate).contains("another output format"))
        assertTrue(refusal(deviceId, otherDepth).contains("another output format"))
        val matching = refusal(deviceId, format)
        assertTrue("the matching output passes both checks: $matching", !matching.contains("another output"))
    }
}
