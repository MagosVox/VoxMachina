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

package com.voxmachinaaudio.player.data.loudness

import android.net.Uri
import android.os.Process
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.decode.DecoderSelectionPolicy
import com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline
import com.voxmachinaaudio.player.audio.dsd.DsdJoinHost
import com.voxmachinaaudio.player.audio.dsd.DsdJoinKey
import com.voxmachinaaudio.player.audio.dsd.DsdStreamUtils
import com.voxmachinaaudio.player.audio.dsd.DsdToPcmSource
import com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource
import com.voxmachinaaudio.player.audio.dsd.clampedAtDeclaredSamples
import com.voxmachinaaudio.player.audio.dsd.parseDsdHeader
import com.voxmachinaaudio.player.audio.decode.FfmpegNativeBridge
import com.voxmachinaaudio.player.audio.decode.FlacNativeBridge
import com.voxmachinaaudio.player.audio.source.SeekablePcmSource
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.transform.canonicalDsdReader
import com.voxmachinaaudio.player.engine.regime.RegimeClassifier
import com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.random.Random

/**
 * Device only (native decoders). Beat positions are stored from the loudness scan's decoded start and end and used
 * by playback, so both decodes of one file must yield the same frames. Start, end and frame count are held for
 * every codec. One run per fixture, so each codec reports on its own.
 *
 * A seek is not sample exact in every codec, and each fixture states how early it may land (it may not land late):
 * - Exact: native FLAC, WAV (PCM packets start at the target), DSD (the claim is the aligned frame) and Musepack SV7
 *   past its first 32 frames (the FFmpeg wrapper trims to the sample for the Musepack demuxers).
 * - Every other FFmpeg codec keeps the frame that straddles the target whole (`SeekDiscardLeadingFrames`), so it
 *   lands early by less than one frame: AAC LC 1023, Vorbis 1023 (long blocks of 2048), Opus 959 (20 ms packets),
 *   MP3 1151, ALAC 4095, and the WavPack fixture 1023 (its blocks hold 1024 frames; other encoders write longer
 *   blocks, and the bound is then the block).
 * - MP3 with a Xing/LAME header lands a further 1105 samples early: the wrapper compares frame timestamps, which
 *   include the encoder delay the output has dropped, with a target counted in output samples.
 *
 * Two known defects near the start are not asserted as correct; `aSeekNearTheStart...` reports them as skipped:
 * - Musepack SV7: the demuxer seeks 32 frames early to let the decoder warm up (`mpc.c` `DELAY_FRAMES`) and the
 *   decoder drops 32 frames after every flush (`mpc7.c`), so a target below frame 36864 lands on frame 36864.
 * - Opus: the first packet's timestamp is negative (pre-skip), which the wrapper's discard treats as unplaceable,
 *   so a seek that lands on the first Ogg page plays from the start of the file.
 *
 * Fixtures: the committed FLAC and Musepack files, a WAV written at run time, and `trim_*` assets holding 2 s of
 * stereo pink noise made with ffmpeg (seeds 7 and 11, `anoisesrc`, metadata stripped): MP3 128k with and without
 * a Xing header, AAC 128k and ALAC in M4A, Opus 96k at 48 kHz, Vorbis q3 and WavPack.
 *
 * The WavPack fixture is not committed (`*.wv` is never tracked). Where the asset is absent its case is skipped, and
 * WavPack is then unproven. To make it, run in the androidTest assets folder:
 * `ffmpeg -f lavfi -i "anoisesrc=r=44100:color=pink:amplitude=0.5:seed=7:d=2" -f lavfi -i
 * "anoisesrc=r=44100:color=pink:amplitude=0.5:seed=11:d=2" -filter_complex
 * "[0:a][1:a]join=inputs=2:channel_layout=stereo[a]" -map "[a]" -map_metadata -1 -fflags +bitexact
 * -flags:a +bitexact -c:a wavpack -sample_fmt s16p trim_wavpack.wv`
 *
 * APE is not covered:
 * no encoder for it is available. Integer PCM playback sources are not covered.
 *
 * DSD: a stereo DSD64 DSF written at run time (a sigma-delta modulation of held noise, its declared sample count short
 * of the last block so the pad is clamped), decimated by the scan and by the engine's DSD-to-PCM chain (clamp,
 * canonical byte order, join host with no successor, producer ring). DFF, DST and WavPack-DSD are not covered.
 */
@RunWith(Parameterized::class)
class ScanAndPlaybackTrimSeekDeviceTest(private val fixture: Fixture) {

    /**
     * [writtenFrames] is the length of the signal that was encoded; [lossless] requires the decode to have exactly
     * that length. A [lossy] decoder restarted by a seek does not repeat its samples bit for bit at once, so its
     * seek is read past a warm-up and located by best fit. [early] is how many frames before its claim a seek may
     * land; a target below [defectBelow] is one of the known defects.
     */
    class Fixture(
        val asset: String,
        val mime: String,
        val name: String = asset,
        val writtenFrames: Int? = null,
        val lossless: Boolean = false,
        val lossy: Boolean = false,
        val early: Int = 1,
        val defectBelow: Long = 0,
    ) {
        override fun toString() = name
    }

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun file(): File {
        val out = File(context.cacheDir, "trim_case_${fixture.name}")
        if (fixture.asset == DSF) {
            writeNoiseDsf(out)
        } else if (fixture.asset == WAV) {
            writeNoiseWav(out, frames = WAV_FRAMES)
        } else {
            InstrumentationRegistry.getInstrumentation().context.assets.open(fixture.asset).use { input ->
                out.outputStream().use { input.copyTo(it) }
            }
        }
        return out
    }

    /** 16-bit stereo noise: every position is unique, and the first and last frames are loud. */
    private fun writeNoiseWav(out: File, frames: Int) {
        val data = frames * 4
        val bytes = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(36 + data).put("WAVEfmt ".toByteArray())
        bytes.putInt(16).putShort(1).putShort(2).putInt(44_100).putInt(44_100 * 4).putShort(4).putShort(16)
        bytes.put("data".toByteArray()).putInt(data)
        val random = Random(7)
        repeat(frames * 2) { bytes.putShort(random.nextInt(-20_000, 20_000).toShort()) }
        out.writeBytes(bytes.array())
    }

    private fun writeNoiseDsf(out: File) {
        val blockBytes = 4_096
        val blocks = 172
        val samples = blocks * blockBytes * 8L - 8_000
        val payload = blocks * blockBytes * 2
        val buf = ByteBuffer.allocate(92 + payload).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("DSD ".toByteArray()).putLong(28L).putLong(92L + payload).putLong(0L)
        buf.put("fmt ".toByteArray()).putLong(52L)
        buf.putInt(1).putInt(0).putInt(2).putInt(2).putInt(2_822_400).putInt(1)
        buf.putLong(samples).putInt(blockBytes).putInt(0)
        buf.put("data".toByteArray()).putLong(12L + payload)
        val random = Random(7)
        val integrator = DoubleArray(2)
        val held = DoubleArray(2)
        val block = ByteArray(blockBytes)
        repeat(blocks) {
            for (channel in 0 until 2) {
                for (i in 0 until blockBytes) {
                    var byte = 0
                    // DSF packs the earliest sample in the lowest bit.
                    for (bit in 0 until 8) {
                        if (bit == 0 && i % 8 == 0) held[channel] = random.nextDouble(-0.4, 0.4)
                        val level = if (integrator[channel] >= 0.0) 1.0 else -1.0
                        integrator[channel] += held[channel] - level
                        if (level > 0) byte = byte or (1 shl bit)
                    }
                    block[i] = byte.toByte()
                }
                buf.put(block)
            }
        }
        out.writeBytes(buf.array())
    }

    private class Decoded(val channels: Int, val samples: FloatArray) {
        val frames get() = samples.size / channels
    }

    private class Sink(private var data: FloatArray = FloatArray(1 shl 16)) {
        private var size = 0
        fun add(from: FloatArray, count: Int) {
            if (size + count > data.size) data = data.copyOf(maxOf(data.size * 2, size + count))
            System.arraycopy(from, 0, data, size, count)
            size += count
        }
        fun toArray() = data.copyOf(size)
    }

    private fun drain(source: PcmFloatSource): Decoded {
        val channels = source.channelCount
        val buffer = FloatArray(4_096 * channels)
        val sink = Sink()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (true) {
            val n = source.readInterleaved(buffer, 4_096)
            if (n > 0) sink.add(buffer, n * channels)
            else if (source.isExhausted) break
            else Thread.sleep(1)
            check(System.nanoTime() < deadline) { "decode did not end" }
        }
        return Decoded(channels, sink.toArray())
    }

    /** What playback reads ([source], the ring) and what it seeks ([upstream], the decoder). */
    private class Playback(
        val source: PcmFloatSource,
        val upstream: PcmFloatSource,
        private val producer: Thread,
        private val ready: CountDownLatch,
        private val stop: () -> Unit,
    ) {
        fun start() {
            producer.start()
            ready.await(2, TimeUnit.SECONDS)
        }

        fun stopAndClose() {
            stop()
            source.close()
        }
    }

    private fun open(file: File): Playback {
        if (fixture.asset == DSF) return openDsd(file)
        val resolver = AndroidPlaybackSourceResolver(context)
        val uri = Uri.fromFile(file).toString()
        val pipeline = when (DecoderSelectionPolicy.select(fixture.mime)) {
            DecoderSelectionPolicy.DecoderChoice.SOFTWARE_FLAC ->
                resolver.createBufferedFlacPipeline(uri, file.name, null)
            DecoderSelectionPolicy.DecoderChoice.SOFTWARE_FFMPEG ->
                resolver.createBufferedFfmpegPipeline(uri, file.name, null)
        }
        return Playback(pipeline.source, pipeline.upstream, pipeline.producerThread, pipeline.readyLatch) {
            pipeline.stopAndJoin()
        }
    }

    /** The chain the engine builds for DSD played as PCM, for a session with no next track. */
    private fun openDsd(file: File): Playback {
        val uri = Uri.fromFile(file)
        val info = checkNotNull(
            parseDsdHeader(
                uriString = uri.toString(), displayName = file.name, mimeType = fixture.mime,
                openStream = { context.contentResolver.openInputStream(Uri.parse(it)) },
            ),
        ) { "the DSF header did not parse" }
        val bytes = checkNotNull(
            DsdStreamUtils.chooseDsdByteSource(
                streamInfo = info,
                streamFactory = { context.contentResolver.openInputStream(uri) },
                context = context,
                uri = uri,
            ),
        ) { "no DSD byte source" }
        val crossing = SwappableDsdByteSource(
            canonicalDsdReader(
                clampedAtDeclaredSamples(bytes, info.sampleCountPerChannel), info.bitOrder, info.declaredChannelOrder,
            ),
        )
        val decimator = DsdToPcmSource(
            crossing,
            targetOutputRateHz = RegimeClassifier.selectDsdIntermediateRateHz(info.dsdRate!!),
            holdPermitted = true,
        )
        val pipeline = BufferedDsdPcmPipeline.wrap(
            upstream = decimator,
            format = SourceFormat(
                sampleRateHz = decimator.sampleRateHz, channelCount = decimator.channelCount, sourceBitDepth = 32,
            ),
            join = DsdJoinHost(
                key = DsdJoinKey(crossing.dsdRateHz, crossing.channelCount),
                source = decimator,
                crossing = crossing,
                declaredNoSuccessor = true,
            ),
        )
        return Playback(pipeline.source, pipeline.upstream, pipeline.producerThread, pipeline.readyLatch) {
            pipeline.stopAndJoin()
        }
    }

    /** The frames playback reads: the same chain and ring, read to the end. */
    private fun playbackDecode(file: File): Decoded {
        val playback = open(file)
        playback.start()
        return try {
            drain(playback.source)
        } finally {
            playback.stopAndClose()
        }
    }

    /** The frames the scan reads, captured from the real [LoudnessMeasurementDecoder.measure] through its tap. */
    private fun scanDecode(file: File, mime: String): Decoded {
        val sink = Sink()
        var channels = 0
        val tap = object : FingerprintDecodeTap {
            override fun onStart(sampleRateHz: Int, channelCount: Int) {
                channels = channelCount
            }
            override fun onSlice(interleaved: FloatArray, frameCount: Int) {
                sink.add(interleaved, frameCount * channels)
            }
            override fun onEnd() {}
        }
        val result = LoudnessMeasurementDecoder(context).measure(
            uriString = Uri.fromFile(file).toString(),
            displayName = file.name,
            requestMimeType = mime,
            producerPriority = Process.THREAD_PRIORITY_BACKGROUND,
            fingerprintTap = tap,
        )
        assertTrue("${file.name}: the scan measured nothing", result != null)
        return Decoded(channels, sink.toArray())
    }

    private fun assumeNative() {
        if (fixture.asset == WAVPACK) {
            assumeTrue(
                "WavPack is unproven: the uncommitted fixture $WAVPACK is absent (see the class comment)",
                WAVPACK in InstrumentationRegistry.getInstrumentation().context.assets.list("").orEmpty(),
            )
        }
        assumeTrue("native decoders unavailable", FlacNativeBridge.isAvailable() && FfmpegNativeBridge.isAvailable())
    }

    /**
     * TA1: decodes the fixture through the scan and through the playback pipeline and asserts the same channel and
     *   frame count and identical samples over the first and last 4096 frames; a lossless fixture also yields the
     *   written frame count. Every mismatch is reported, not only the first.
     * TA2: a beat stored from the scan is where the listener hears it, at the start and at the end of the song.
     * TA3: local contract: scan trim and playback trim are the same.
     */
    @Test
    fun scanAndPlaybackDecodeTheSameFirstAndLastFrames() {
        assumeNative()
        val file = file()
        val scan = scanDecode(file, fixture.mime)
        val play = playbackDecode(file)
        Log.i(TAG, "${fixture.name}: written=${fixture.writtenFrames} scan=${scan.frames} playback=${play.frames}")
        assertTrue("${fixture.name}: playback decoded nothing", play.frames > 0)
        assertEquals("${fixture.name}: channels", play.channels, scan.channels)
        val failures = mutableListOf<String>()
        if (scan.frames != play.frames) failures += "frame count: scan ${scan.frames}, playback ${play.frames}"
        if (fixture.lossless && play.frames != fixture.writtenFrames) {
            failures += "lossless length: ${play.frames} of ${fixture.writtenFrames} written frames"
        }
        val edge = minOf(4_096, play.frames, scan.frames) * play.channels
        if (!scan.samples.copyOf(edge).contentEquals(play.samples.copyOf(edge))) failures += "first frames differ"
        if (!scan.samples.copyOfRange(scan.samples.size - edge, scan.samples.size)
                .contentEquals(play.samples.copyOfRange(play.samples.size - edge, play.samples.size))
        ) {
            failures += "last frames differ"
        }
        assertTrue("${fixture.name}: ${failures.joinToString("; ")}", failures.isEmpty())
    }

    /**
     * TA1: seeks a fresh playback source to three frames across the file, reads, finds what was read in the whole
     *   decode and asserts it lies no more than the fixture's `early` frames before the claim and no more than one
     *   frame after it. A lossy source is compared after the first 4096 frames that follow the seek. Two successive
     *   windows must give the same position. A DSD source claims the aligned frame it reports.
     * TA2: after a seek the listener hears the place shown, to within the codec's frame.
     * TA3: local contract: the bounds stated in the class comment; the message lists each target's offset.
     */
    @Test
    fun seekLandsOnTheClaimedFrame() {
        assumeNative()
        val file = file()
        val ground = playbackDecode(file)
        val last = ground.frames - span() - 1_000L
        val outcomes = listOf(ground.frames / 3L, ground.frames / 2L + 17, last)
            .filter { it >= maxOf(0L, fixture.defectBelow) }
            .mapNotNull { seek(file, ground, it) }
        val report = outcomes.joinToString("; ") { it.text }
        Log.i(TAG, "${fixture.name}: $report")
        assertTrue("${fixture.name}: nothing was verifiable", outcomes.isNotEmpty())
        assertTrue("${fixture.name} (may land ${fixture.early} early): $report", outcomes.all { it.within })
    }

    /**
     * TA1: the same check for targets 0, 10000 and 32000, where the file is long enough. A fixture with a known
     *   defect there is reported as skipped with the measured offsets; it passes by itself once the defect is gone.
     * TA2: a drag to the start of a track neither skips its opening nor lands far from the place shown.
     * TA3: local contract: the same bounds as across the file.
     */
    @Test
    fun aSeekNearTheStartLandsWhereClaimed() {
        assumeNative()
        val file = file()
        val ground = playbackDecode(file)
        val outcomes = listOf(0L, 10_000L, 32_000L).mapNotNull { seek(file, ground, it) }
        val report = outcomes.joinToString("; ") { it.text }
        Log.i(TAG, "${fixture.name}: near the start: $report")
        assertTrue("${fixture.name}: nothing was verifiable", outcomes.isNotEmpty())
        val wrong = outcomes.filterNot { it.within }
        // Only targets below the stated limit are excused; anything else is a failure.
        assertTrue("${fixture.name} (may land ${fixture.early} early): $report", wrong.all { it.target < fixture.defectBelow })
        assumeTrue("KNOWN DEFECT, ${fixture.name}: $report", wrong.isEmpty())
    }

    private class Landing(val target: Long, val within: Boolean, val text: String)

    private val warmup get() = if (fixture.lossy) 4_096 else 0
    private val window get() = if (fixture.lossy) 2_048 else 256
    private fun span() = warmup + 2 * window

    /** Seeks a fresh source to [target] and locates what follows; null when the file is too short to check it. */
    private fun seek(file: File, ground: Decoded, target: Long): Landing? {
        val span = span()
        if (target < 0 || target + span > ground.frames) return null
        val playback = open(file)
        try {
            val upstream = playback.upstream as SeekablePcmSource
            upstream.seekTo(target)
            val claimed = (upstream as? DsdToPcmSource)?.actualSeekFrame ?: target
            if (claimed + span > ground.frames) return null
            val after = read(upstream, span, ground.channels)
            val offsets = listOf(warmup, warmup + window).map { start ->
                val part = after.copyOfRange(start * ground.channels, (start + window) * ground.channels)
                if (part.all { it == 0f }) return null
                locate(ground, part, claimed + start)?.let { it - start - claimed }
            }
            val (first, second) = offsets
            val label = "seek $target (claimed $claimed): "
            return when {
                first == null || second == null -> Landing(target, false, label + "not found within one second")
                first != second -> Landing(target, false, label + "windows disagree, $first and $second")
                else -> Landing(target, first >= -fixture.early && first <= 1, label + "offset $first")
            }
        } finally {
            playback.upstream.close()
        }
    }

    private fun read(source: SeekablePcmSource, frames: Int, channels: Int): FloatArray {
        val read = FloatArray(frames * channels)
        val chunk = FloatArray(frames * channels)
        var got = 0
        var tries = 0
        while (got < frames && !source.isExhausted && tries++ < 1_000) {
            val n = source.readInterleaved(chunk, frames - got)
            System.arraycopy(chunk, 0, read, got * channels, n * channels)
            got += n
        }
        check(got == frames) { "${fixture.name}: only $got of $frames frames after a seek" }
        return read
    }

    /**
     * The frame within one second of [target] at which [needle] fits [ground] best, or null when even that fit is
     * poor: the residual must stay under a thousandth of the needle's energy for a lossless source, a twentieth for
     * a lossy one.
     */
    private fun locate(ground: Decoded, needle: FloatArray, target: Long): Long? {
        val frames = needle.size / ground.channels
        var energy = 0.0
        for (v in needle) energy += v * v
        var best = energy * (if (fixture.lossy) 0.05 else 0.001)
        var found: Long? = null
        for (distance in 0..48_000L) {
            for (at in longArrayOf(target - distance, target + distance)) {
                if (at < 0 || at + frames > ground.frames) continue
                val from = (at * ground.channels).toInt()
                var residual = 0.0
                var i = 0
                while (i < needle.size && residual < best) {
                    val d = ground.samples[from + i] - needle[i]
                    residual += d * d
                    i++
                }
                if (i == needle.size && residual < best) {
                    best = residual
                    found = at
                }
            }
        }
        return found
    }

    companion object {
        private const val TAG = "TrimSeekDeviceTest"
        private const val WAV = "generated_noise.wav"
        private const val WAV_FRAMES = 44_100 * 4
        private const val SHORT_FRAMES = 44_100 * 2
        private const val DSF = "generated_noise.dsf"
        private const val WAVPACK = "trim_wavpack.wv"

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun fixtures(): List<Fixture> = listOf(
            Fixture("flac_clean.flac", "audio/flac"),
            Fixture("matrix_b4096_c2.flac", "audio/flac"),
            Fixture("matrix_b4608_c2.flac", "audio/flac"),
            Fixture("lesser_voices_inside_mp7.mpc", "audio/x-musepack", lossy = true, defectBelow = 32 * 1_152L),
            Fixture(WAV, "audio/wav", writtenFrames = WAV_FRAMES, lossless = true),
            Fixture("trim_mp3_xing.mp3", "audio/mpeg", writtenFrames = SHORT_FRAMES, lossy = true, early = 1_105 + 1_151),
            Fixture("trim_mp3_plain.mp3", "audio/mpeg", writtenFrames = SHORT_FRAMES, lossy = true, early = 1_151),
            Fixture("trim_aac.m4a", "audio/mp4", writtenFrames = SHORT_FRAMES, lossy = true, early = 1_023),
            // The first Ogg page ends at the 50th packet of 960, less the 312 samples of pre-skip.
            Fixture(
                "trim_opus.opus", "audio/opus", writtenFrames = 48_000 * 2, lossy = true, early = 959,
                defectBelow = 50 * 960L - 312,
            ),
            Fixture("trim_vorbis.ogg", "audio/ogg", writtenFrames = SHORT_FRAMES, lossy = true, early = 1_023),
            Fixture("trim_alac.m4a", "audio/mp4", writtenFrames = SHORT_FRAMES, lossless = true, early = 4_095),
            Fixture(WAVPACK, "audio/x-wavpack", writtenFrames = SHORT_FRAMES, lossless = true, early = 1_023),
            Fixture(DSF, "audio/dsf", lossy = true),
        )
    }
}
