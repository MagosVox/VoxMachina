package com.voxmachinaaudio.player.ui.screens.dsp

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration
import com.voxmachinaaudio.player.engine.dsp.ConvolverIr
import com.voxmachinaaudio.player.engine.dsp.irKeptRoom
import com.voxmachinaaudio.player.ui.viewmodel.HereticalRoom
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The DSP screen's room line: the playing session's figures for the loaded file, else the loaded file's own. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w540dp-h8000dp-xhdpi")
class ConvolverPlayingRoomTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    /** A two second mono file at 48 kHz, of which the loaded fit keeps 72,000 frames. */
    private val loaded = ConvolverIr(
        samples = FloatArray(72_000), taps = 72_000, channels = 1, originalRateHz = 48_000, finalRateHz = 48_000,
        peakGainDb = 0f, displayName = "Hall", sourceUri = null, rawSamples = FloatArray(96_000),
    )

    private fun playing(fileFrames: Int, fileRateHz: Int = 48_000) =
        HereticalRoom(65_536, 48_000, fileFrames, fileRateHz, irKeptRoom(fileFrames, fileRateHz, 65_536, 48_000)!!)

    private fun count(text: String) = rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().size

    /**
     * TA1: renders the sub-section with a session playing the loaded file, one playing a file of another length, one of the same length at another rate, and none.
     * TA2: the line states what is heard for the file shown, and never another file's figures.
     * TA3: local contract: the lane's figures apply only where the file's length and rate match the loaded one.
     */
    @Test
    fun `the room line takes the session's figures only for the loaded file`() {
        var room by mutableStateOf<HereticalRoom?>(playing(96_000))
        rule.setContent {
            MaterialTheme {
                ConvolverSubSection(
                    configuration = ConvolverConfiguration(enabled = true, activeIrUri = "file:hall"), isBitPerfect = false, loadedIr = loaded,
                    loadError = null, canApply = false, applyBlockedReason = null, onApplyNow = {}, onLoadIr = { _, _ -> }, onClearIr = {},
                    onSetEnabled = {}, playingRoom = room,
                )
            }
        }
        assertEquals(1, count("65536 taps"))
        assertEquals(1, count("1365 ms of 2000 ms kept"))

        for (other in listOf(playing(144_000), playing(96_000, fileRateHz = 44_100), null)) {
            room = other
            rule.waitForIdle()
            assertEquals(1, count("72000 taps"))
            assertEquals(1, count("1500 ms of 2000 ms kept"))
        }
    }
}
