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

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PackedAudioBuffer
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.TransportDiagnostics
import com.voxmachinaaudio.player.audio.UsbByteSink
import com.voxmachinaaudio.player.audio.source.BufferedPcmFloatSource
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.SourceFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.util.concurrent.CopyOnWriteArrayList
import com.voxmachinaaudio.player.audio.decode.FfmpegPcmSource
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackOrchestrator
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.engine.workflow.PipelineOutcome
import com.voxmachinaaudio.player.engine.workflow.PlaybackSourceResolver
import sun.misc.Unsafe
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Rite of the Witnessed Family G3, I9 (§3.4.3, "the stored length is shown and seeds the seek bar; it never bounds
 * content"). The sacred lane: the REAL pacing loop ([PacedStreamingSession.start], FLOAT32, no DSP) given a target
 * shorter than its source, or none (0), plays the source to its end; the REAL orchestrator's local FFmpeg arm over a
 * raw stream (decoder total 0) takes the stored length, or none. The Heretical lane is
 * [com.voxmachinaaudio.player.heretical.HereticalQueueWorkerUnknownCeilingTest].
 *
 * DECLARED SEAMS (the PacedStreamingSessionTailCreditAndSeekTest rig): the Robolectric sdk-33 runner; the [UsbDevice]
 * built by reflection with one audio streaming interface and the scripted connection that verifies 44,100 Hz; the
 * INLINE sink (a NativeUsbByteSink is JNI); the orchestrator's resolver is a fake whose FFmpeg pipeline holds an
 * Unsafe-allocated [FfmpegPcmSource] with a rate and no total (what the native open reports for a raw .thd/.mlp); the
 * seek test's four FFmpeg sources answer their native seek through the bridges' test seam (`decodeCallsForTest`).
 *
 * Hand figures at 44,100 Hz: content 8,820 frames (200 ms); the stored length 100 ms = 4,410 frames.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [ScriptedUsbDeviceConnectionShadow::class])
class WitnessedFamilyStoredLengthTest {

    private class InertSink : UsbByteSink {
        override fun open(deviceFd: Int, endpointProfile: DescriptorProfile, streamSpec: StreamSpec) {}
        override fun notifySetCurResult(succeeded: Boolean) {}
        override fun write(buffer: PackedAudioBuffer) {}
        override fun close() {}
        override fun diagnostics(): TransportDiagnostics = TransportDiagnostics()
    }

    private fun profile() = DescriptorProfile(
        interfaceNumber = 1, alternateSetting = 1, endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS, channelCount = 2, subslotSize = 3,
        bitResolution = 24, maxPacketSize = 294, sampleRates = setOf(44_100), isUac1 = true,
        endpointSamplingFreqControl = true,
    )

    private fun spec() = StreamSpec(
        sampleRateHz = 44_100, channelCount = 2, subslotSize = 3, bitResolution = 24,
        payloadFormat = PayloadFormat.S24_3LE, endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
        syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 294,
    )

    private fun ended(frames: Int): BufferedPcmFloatSource {
        val buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = frames + 64)
        val source = BufferedPcmFloatSource(format = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 32), buffer = buffer)
        buffer.write(FloatArray(frames * 2) { 0.25f }, 0, frames)
        buffer.signalEndOfStream()
        return source
    }

    private fun session(source: BufferedPcmFloatSource, target: Long): PacedStreamingSession {
        val iface: UsbInterface = ReflectionHelpers.callConstructor(
            UsbInterface::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, 1),
            ClassParameter.from(Int::class.javaPrimitiveType, 1),
            ClassParameter.from(String::class.java, "AS"),
            ClassParameter.from(Int::class.javaPrimitiveType, UsbConstants.USB_CLASS_AUDIO),
            ClassParameter.from(Int::class.javaPrimitiveType, 0x02),
            ClassParameter.from(Int::class.javaPrimitiveType, 0),
        )
        val device: UsbDevice = ReflectionHelpers.callConstructor(UsbDevice::class.java)
        ReflectionHelpers.setField(device, "mInterfaces", arrayOf(iface))
        val connection: UsbDeviceConnection = ReflectionHelpers.callConstructor(
            UsbDeviceConnection::class.java, ClassParameter.from(UsbDevice::class.java, device),
        )
        val shadow = Shadow.extract<ScriptedUsbDeviceConnectionShadow>(connection)
        shadow.events = CopyOnWriteArrayList()
        shadow.getCurAnswers = listOf(44_100)
        return PacedStreamingSession(
            device = device, connection = connection, profile = profile(), spec = spec(),
            source = source, sink = InertSink(), targetFrames = target, wakeLock = null,
            bitPerfect = false, postSetCurDelayOverrideMs = 0L,
        )
    }

    /**
     * TA1 (what tested): content 8,820 frames, target 4,410 (a stored length half the source's); the real loop runs on
     *   a worker thread (bounded at 20 s) and ends by itself; framesEmitted is 8,820, every frame of the source.
     * TA2 (user-observable): a raw TrueHD/MLP track whose stored length (the scan's count, or any stored figure) is
     *   shorter than the file still plays to the file's last sample.
     * TA3 (semantics): I9, sacred lane: the exit check needs the source exhausted (PacedStreamingSession's EXIT CHECK).
     */
    @Test
    fun `a stored length shorter than the source plays the source to its end`() {
        val s = session(ended(8_820), 4_410L)
        val worker = Thread({ s.start() }, "stored-length-session")
        worker.start()
        try {
            worker.join(20_000)
            assertFalse("the session must end by itself", worker.isAlive)
        } finally {
            s.stop(); worker.join(10_000)
        }
        assertEquals("every source frame played", 8_820L, s.framesEmitted)
    }

    /** A fake resolver whose FFmpeg pipeline is a raw stream: its decoder states no total; [decoded] is what it plays. */
    private class RawStreamResolver(private val decoded: BufferedPcmFloatSource) : PlaybackSourceResolver {
        override fun probeFormat(uriString: String, displayName: String) = SourceFormat(44_100, 2, 24)
        override fun probeMimeType(uriString: String, requestMimeType: String?): String? = requestMimeType
        override fun createBufferedFlacPipeline(uriString: String, displayName: String, producerPriority: Int?) =
            throw UnsupportedOperationException("no FLAC here")
        override fun createBufferedFfmpegPipeline(uriString: String, displayName: String, producerPriority: Int?): BufferedSourcePipeline.Pipeline {
            val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe
            val decoder = unsafe.allocateInstance(FfmpegPcmSource::class.java) as FfmpegPcmSource
            fun set(name: String, value: Any?) = FfmpegPcmSource::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(decoder, value)
            set("nativeHandle", AtomicLong(0L))
            set("_sampleRateHz", 44_100)
            set("_channelCount", 2)
            set("_sourceBitDepth", 24)
            set("_codecName", "truehd")
            return BufferedSourcePipeline.Pipeline(
                source = decoded, producerThread = Thread { }, format = SourceFormat(44_100, 2, 24),
                readyLatch = CountDownLatch(1), stopFlag = AtomicBoolean(false), upstream = decoder,
                buffer = PcmFloatBuffer(2, 64),
            )
        }
        override fun buildFlacSourceMetadata(
            sampleRateHz: Int, channelCount: Int, bitDepth: Int, durationMs: Long?, replayGain: ReplayGainTags?,
        ) = throw UnsupportedOperationException("no FLAC here")
        override fun buildFfmpegSourceMetadata(ffmpegSource: FfmpegPcmSource, durationMs: Long?) = SourceMetadata(
            codec = "TrueHD", codecClass = CodecClass.LOSSLESS, sampleRateHz = 44_100, bitDepth = 24, channelCount = 2,
            durationMs = durationMs, decoderPath = DecoderPath.SOFTWARE_FFMPEG, bitrateKbps = null,
        )
    }

    /** The real orchestrator's local FFmpeg arm over a raw stream; returns its target frames and shown length. */
    private fun orchestrate(storedMs: Long?, decoded: BufferedPcmFloatSource): Pair<Long, Long?> {
        val orch = OneFilePlaybackOrchestrator(RawStreamResolver(decoded))
        orch.selectSource(
            OneFilePlaybackRequest(
                uriString = "content://com.android.externalstorage.documents/document/g3cut.thd", displayName = "g3cut",
                mimeType = "audio/true-hd",
                scrobbleMetadata = storedMs?.let {
                    ScrobbleMetadata(artist = "a", trackTitle = "t", album = null, albumArtist = null, durationMs = it, trackNumber = null)
                },
            ),
        )
        orch.probe(targetSampleRateHz = 44_100, targetChannelCount = 2)
        assertEquals("SOFTWARE_FFMPEG", orch.snapshot().decoderChoice)
        assertEquals(PipelineOutcome.Ready, orch.buildPipeline())
        return orch.targetFrames() to orch.snapshot().fileDurationMs
    }

    private fun play(session: PacedStreamingSession): Long {
        val worker = Thread({ session.start() }, "stored-length-session")
        worker.start()
        try {
            worker.join(20_000)
            assertFalse("the session must end by itself", worker.isAlive)
        } finally {
            session.stop(); worker.join(10_000)
        }
        return session.framesEmitted
    }

    /**
     * TA1 (what tested): the real OneFilePlaybackOrchestrator, local FFmpeg arm, over a raw-stream decoder (total 0):
     *   with the row's stored 100 ms (scrobble metadata) its target is 4,410 frames and its shown length 100 ms, and the
     *   real pacing loop given that target over 8,820 content frames plays all 8,820; with no stored length its target is
     *   0 (the sacred unknown), its length unknown, and the loop still plays all 8,820 and ends by itself.
     * TA2 (user-observable): a raw TrueHD/MLP track shows its stored length and plays to its last sample; one whose count
     *   failed still starts and plays to its end.
     * TA3 (semantics): §3.4.3 (the else-branch, read as `declaredFramesOf` reads it); I9.
     */
    @Test
    fun `the orchestrator takes the stored length and the session plays to the end with or without it`() {
        val storedSource = ended(8_820)
        val (storedTarget, storedShown) = orchestrate(100L, storedSource)
        assertEquals(4_410L, storedTarget)
        assertEquals(100L, storedShown)
        assertEquals("every source frame played", 8_820L, play(session(storedSource, storedTarget)))

        val bareSource = ended(8_820)
        val (bareTarget, bareShown) = orchestrate(null, bareSource)
        assertEquals("no length: the sacred unknown", 0L, bareTarget)
        assertEquals(null, bareShown)
        assertEquals("every source frame played", 8_820L, play(session(bareSource, bareTarget)))
    }

    /**
     * TA1 (what tested): each real FFmpeg source (engine float and integer, Heretical float and integer), its handle
     *   and total planted by reflection and the bridges' test seam ([com.voxmachinaaudio.player.audio.decode.FfmpegNativeBridge.decodeCallsForTest])
     *   answering the native seek: with no total (0, what a raw .thd/.mlp open reports) a seek to 90,000 frames reaches
     *   the native seek as 90,000; with a total of 48,000 the same seek reaches it as 48,000; a negative seek as 0.
     * TA2 (user-observable): a raw TrueHD/MLP track shows its stored length, its seek bar works, and a seek lands
     *   where asked instead of at the start.
     * TA3 (semantics): §3.4.3 (the source's own figures are proven natively: a seek past the end ends the drain).
     */
    @Test
    fun `the four FFmpeg sources clamp a seek only to a known total`() {
        val seeks = CopyOnWriteArrayList<Long>()
        com.voxmachinaaudio.player.audio.decode.FfmpegNativeBridge.decodeCallsForTest =
            object : com.voxmachinaaudio.player.audio.decode.FfmpegNativeBridge.DecodeCalls {
                override fun readFrames(handle: Long, maxFrames: Int) = null
                override fun readFramesInteger(handle: Long, maxFrames: Int) = null
                override fun seekToFrame(handle: Long, framePosition: Long): Boolean { seeks += framePosition; return true }
                override fun endReason(handle: Long): Int = 0
            }
        com.voxmachinaaudio.player.heretical.decode.FfmpegNativeBridge.decodeCallsForTest =
            object : com.voxmachinaaudio.player.heretical.decode.FfmpegNativeBridge.DecodeCalls {
                override fun readFrames(handle: Long, maxFrames: Int) = null
                override fun readFramesInteger(handle: Long, maxFrames: Int) = null
                override fun seekToFrame(handle: Long, framePosition: Long): Boolean { seeks += framePosition; return true }
                override fun endReason(handle: Long): Int = 0
            }
        try {
            val context = org.robolectric.RuntimeEnvironment.getApplication()
            val uri = android.net.Uri.parse("content://com.example.nonexistent/t.thd")
            val sources: List<Pair<String, () -> Any>> = listOf(
                "engine float" to { FfmpegPcmSource(context, uri) },
                "engine integer" to { com.voxmachinaaudio.player.audio.decode.FfmpegIntegerPcmSource(context, uri) },
                "heretical float" to { com.voxmachinaaudio.player.heretical.decode.FfmpegPcmSource(context, uri) },
                "heretical integer" to { com.voxmachinaaudio.player.heretical.decode.FfmpegIntegerPcmSource(context, uri) },
            )
            for ((name, make) in sources) {
                for ((total, asked, reached) in listOf(Triple(0L, 90_000L, 90_000L), Triple(48_000L, 90_000L, 48_000L), Triple(0L, -5L, 0L))) {
                    val source = make()
                    fun field(n: String) = source.javaClass.getDeclaredField(n).also { it.isAccessible = true }
                    (field("nativeHandle").get(source) as AtomicLong).set(1L)
                    field("_totalFrames").setLong(source, total)
                    seeks.clear()
                    when (source) {
                        is com.voxmachinaaudio.player.audio.source.SeekablePcmSource -> source.seekTo(asked)
                        is com.voxmachinaaudio.player.audio.source.SeekablePcmByteSource -> source.seekTo(asked)
                        is com.voxmachinaaudio.player.heretical.source.SeekablePcmSource -> source.seekTo(asked)
                        is com.voxmachinaaudio.player.heretical.source.SeekablePcmByteSource -> source.seekTo(asked)
                        else -> error("$name: not a seekable source")
                    }
                    assertEquals("$name: total $total, seek to $asked", listOf(reached), seeks.toList())
                }
            }
        } finally {
            com.voxmachinaaudio.player.audio.decode.FfmpegNativeBridge.decodeCallsForTest = null
            com.voxmachinaaudio.player.heretical.decode.FfmpegNativeBridge.decodeCallsForTest = null
        }
    }
}
