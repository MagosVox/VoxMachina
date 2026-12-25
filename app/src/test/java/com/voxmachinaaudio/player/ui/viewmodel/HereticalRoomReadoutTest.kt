package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.audio.diagnostics.DiagnosticsTextExporter
import com.voxmachinaaudio.player.audio.diagnostics.ExportEnvironment
import com.voxmachinaaudio.player.audio.diagnostics.PacingDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** The room of an AudioTrack or AAudio session: one reading of the frame, and its line in the diagnostics export. */
class HereticalRoomReadoutTest {

    private fun frame(taps: Int?, fileFrames: Int? = 96_000) = HereticalDiagnostics(
        HereticalDiagnosticsSnapshot(
            codec = null, sampleRateHz = 48_000, bitsPerSample = 16, isCodecWitnessed = false, deviceProductName = "Fake", profile = null,
            outputRoute = HereticalRoute.Speaker, isNativeDsd = false,
            convolverIrTaps = taps, convolverIrRateHz = 48_000, convolverIrFileFrames = fileFrames, convolverIrFileRateHz = 48_000,
        ),
    )

    /**
     * TA1: hereticalRoomOf on a cut room, a whole one, a frame missing a figure, a frame of another lane and no frame.
     * TA2: a cut room is stated as cut, a whole one is not, and nothing is stated where no room is playing.
     * TA3: local contract: the one reading behind the pipeline card, the DSP screen and the export.
     */
    @Test
    fun `the room is read from a heretical frame with all four figures, and from nothing else`() {
        val cut = hereticalRoomOf(frame(65_536))!!
        assertTrue(cut.kept.cut)
        assertEquals(65_536, cut.taps)
        assertEquals(96_000, cut.fileFrames)
        assertFalse(hereticalRoomOf(frame(96_000))!!.kept.cut)
        assertNull(hereticalRoomOf(frame(null)))
        assertNull(hereticalRoomOf(frame(65_536, fileFrames = null)))
        assertNull(hereticalRoomOf(EngineDiagnosticsPublisher().diagnostics.value))
        assertNull(hereticalRoomOf(null))
    }

    /**
     * TA1: builds the export with a room's summary and without one, with and without pacing figures, and reads the hereticalRoom line.
     * TA2: a report states the room that was playing with its kept and file durations, or says there was none.
     * TA3: local contract: every export line is present, with null where there is nothing to state.
     */
    @Test
    fun `the export names the playing room, and says null without one`() {
        val exporter = DiagnosticsTextExporter(
            ExportEnvironment(versionName = "9.9.9", versionCode = 999, buildType = "test", androidRelease = "TestOS", androidSdkInt = 99, brand = "Forge", model = "TestModel"),
            Clock.fixed(Instant.parse("2026-04-30T12:00:00Z"), ZoneOffset.UTC),
        )
        val unpaced = EngineDiagnosticsPublisher().diagnostics.value
        assertNull(unpaced.pacing)
        val paced = unpaced.copy(
            pacing = PacingDiagnostics(
                framesEmitted = 0L, targetFrames = 0L, elapsedMs = 0L, framesPerChunk = 0, driftNs = 0L, peakDriftNs = 0L,
                peakPositiveDriftNs = 0L, positiveDriftOver250usCount = 0L, positiveDriftOver500usCount = 0L,
                positiveDriftOver1msCount = 0L, positiveDriftOver2msCount = 0L, lateChunkCount = 0L, emptyReadCount = 0L,
                firstFrameArrivalMs = null, preRollFrames = 0L, sessionThreadPriority = 0, wakeLockHeld = false,
            ),
        )

        val room = hereticalRoomOf(frame(65_536))!!
        for (diag in listOf(unpaced, paced)) {
            fun line(summary: String?) = exporter.build(diag, hereticalRoom = summary).lines().single { it.startsWith("hereticalRoom") }
            val with = line(hereticalRoomExportSummary(room))
            assertTrue(with, with.contains("taps=65536 rateHz=48000 keptMs=${room.kept.keptMs} fileMs=${room.kept.fileMs}"))
            assertEquals("hereticalRoom: (null)", line(hereticalRoomExportSummary(null)))
        }
    }
}
