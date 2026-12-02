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

package com.voxmachinaaudio.player.ui.components

import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.DeviceDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.EqDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityDigest
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityStatus
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.diagnostics.ResamplerConfiguration
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict
import com.voxmachinaaudio.player.audio.transform.ResampleMode
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.share.SHARE_CARD_DENSITY
import com.voxmachinaaudio.player.share.SHARE_CARD_FONT_SCALE
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.viewmodel.ConvolverRowUiState
import com.voxmachinaaudio.player.ui.viewmodel.PipelineCardRowsState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Rite of the Shared Witness, G1: the Pipeline Card in SHARE MODE (lock section 3 G1.3 / G1.4; Proof "share-mode Integrity
 * status word per reachable state equals the screen's" and "share-mode clipping: the USB all-DSP fixture and a Heretical
 * fixture, reduce-motion on and off: no truncated row, height >= 9:16").
 *
 * HARNESS. The REAL [PipelineCard] dispatcher under Robolectric (the harness proven by `SoundingLineBandComposeTest`), in a
 * window of 1080 x 16000 px at density 2 ("w540dp-h8000dp-xhdpi": the card is not height-bounded by the window). Vacuity
 * renderings (share mode OFF) use a NARROW 200 dp column, because the truncating rows only overflow when narrow; the
 * share-mode assertions run at BOTH 540 dp (the host's width) and 200 dp (a stress width: wrapping must hold at any
 * width). The truncating rows the lock names: USB, the Transcoding value row only (marquee or maxLines); Heretical, the
 * three Stream Characteristics value cells and the Penitent sub-line. Truncation is read from the text layouts through the semantics action
 * `GetTextLayoutResult`: a row is TRUNCATED when its last line is ellipsized, the layout reports visual overflow, or it is a
 * single line whose natural width exceeds its box (the marquee case: a marquee row is measured unbounded and shows no
 * ellipsis, so width comparison is what detects it).
 *
 * ADAPTER BLOCK (the only production names that may change):
 *   P1  [CardUnderTest] share branch: the defaulted trailing `PipelineCard` parameter, `PipelineCard(..., shareMode = true)`.
 *       The screen branch calls today's API only.
 *   P2  [ShareHost]: the lock fixes density 2, font scale `SHARE_CARD_FONT_SCALE` (1.15 since Amendment A), Regular, 540 dp "at fixed values" in the share host.
 *       The fixed values are written here from the lock.
 * Reduce-motion is set through `Settings.Global` BEFORE composition (it is `remember(context)`'d by `rememberReduceMotion()`).
 *
 * VACUITY GUARD. Every fixture is also rendered with share mode OFF and must show at least one truncated row, which proves
 * both that the fixture exercises truncation and that the detector detects it; the share-mode assertion is then a real one.
 *
 * NAMED MUTANTS: S1 share mode does not override the marquee rows; S2 share mode overrides marquees but not the
 * `maxLines` ellipsis rows; S3 share mode honours reduce-motion (static ellipsis rows survive when reduce-motion is ON);
 * S4 share mode keeps the info buttons; S5 share mode keeps the CRC hex row.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w540dp-h8000dp-xhdpi")
class PipelineCardShareModeTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    // ---------------- fixtures (hand-built literals; deliberately long values) ----------------

    private sealed interface Fx {
        data class Usb(val integrity: IntegrityDigest?) : Fx
        data object Heretical : Fx
    }

    private val longName = "Reference Class Balanced Streaming DAC and Headphone Amplifier Mark IV Anniversary Edition"

    private val pcmSource = SourceMetadata(
        codec = "FLAC", codecClass = CodecClass.LOSSLESS, sampleRateHz = 44_100, bitDepth = 16, channelCount = 2,
        durationMs = 300_000L, decoderPath = DecoderPath.SOFTWARE_FLAC, bitrateKbps = null,
    )

    /** Resampled, headroom, digital volume on: the all-DSP USB render. */
    private val dspRender = RenderTruth.PcmRender(
        outputSampleRateHz = 192_000, outputBitDepth = 32, outputChannelCount = 2, payloadFormat = PayloadFormat.S24_3LE,
        resamplerMode = ResampleMode.POLYPHASE_WINDOWED_SINC, resampleRatio = 192_000.0 / 44_100.0,
        channelTransforms = emptyList(), headroomDb = -6f,
        fidelity = RenderFidelity.DSP_ACTIVE, pipelineDomain = PipelineDomain.FLOAT32,
        digitalVolumeDb = -12f, digitalVolumeEnabled = true,
    )

    private val bpRender = RenderTruth.PcmRender(
        outputSampleRateHz = 44_100, outputBitDepth = 16, outputChannelCount = 2, payloadFormat = PayloadFormat.S24_3LE,
        resamplerMode = null, resampleRatio = null, channelTransforms = emptyList(), headroomDb = null,
        fidelity = RenderFidelity.BIT_PERFECT, pipelineDomain = PipelineDomain.INTEGER_PASSTHROUGH,
    )

    private val device = DeviceDiagnostics(
        vendorId = 0x152A, productId = 0x8750, deviceName = longName, audioSpecVersion = 0x0200, altSettingCount = 4,
        chosenAltSetting = 2, endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
        syncType = com.voxmachinaaudio.player.audio.SyncType.ASYNCHRONOUS, clockRangeQuerySucceeded = true,
        setCurSucceeded = true, discoveredSampleRates = setOf(44_100, 192_000), scanLog = emptyList(),
    )

    private fun digest(status: IntegrityStatus, reconciled: Long? = null, dupe: Boolean? = null) = IntegrityDigest(
        transportCrc32 = 0x1A2B3C4DL, transportBytesHashed = 4096L, chunksHashed = 1L, sourceCrc32 = 0x5E6F7A8BL,
        reconciledCrc32 = reconciled, status = status, channelDupeMatch = dupe,
    )

    @Composable
    private fun ShareHost(widthDp: Int, content: @Composable () -> Unit) {
        // The production host's own constants (SHARE_CARD_DENSITY / SHARE_CARD_FONT_SCALE) and its Regular dimensions.
        CompositionLocalProvider(
            LocalDensity provides Density(density = SHARE_CARD_DENSITY, fontScale = SHARE_CARD_FONT_SCALE),
            LocalVoxDimensions provides VoxDimensions.Default,
        ) { MaterialTheme { Box(Modifier.width(widthDp.dp).testTag("host")) { content() } } }
    }

    @Composable
    private fun CardUnderTest(fx: Fx, share: Boolean) {
        when (fx) {
            is Fx.Usb -> {
                val all = fx.integrity == null
                PipelineCard(
                    diag = PlaybackDiagnostics(),
                    source = pcmSource,
                    render = if (fx.integrity != null) bpRender else dspRender,
                    device = device,
                    resamplerConfig = if (all) ResamplerConfiguration(
                        mode = ResampleMode.POLYPHASE_WINDOWED_SINC, sourceRateHz = 44_100, targetRateHz = 192_000,
                        filterMode = "MATHEMATICAL",
                    ) else null,
                    convolverRowUiState = if (all) ConvolverRowUiState(
                        masterEnabled = true, irName = "Concert Hall Stalls Row F Seat 12 Binaural Measurement Take Seven.wav",
                        irTaps = 96_000, irPartitions = 24, irPeakGainDb = 3.5f,
                    ) else ConvolverRowUiState.OFF,
                    pipelineCardRowsState = if (all) PipelineCardRowsState.EMPTY.copy(
                        digitalVolumeDb = -12f, eqMasterEnabled = true, eqPreampDb = -3f, eqUserHeadroomDb = -3f,
                        headroomApplierActive = true, crossfeedActive = true, crossfeedPresetLabel = "Natural",
                        auditoryCompActive = true, auditoryCompReferenceLevelDb = 83f, resamplerFilterMode = "MATHEMATICAL",
                    ) else PipelineCardRowsState.EMPTY,
                    eq = if (all) EqDiagnostics(
                        mode = EqMode.PARAMETRIC, bandCount = 10, activeBandCount = 7, peakGainDb = 4.5f,
                        peakGainFrequencyHz = 63f, autoAttenuationDb = -4.5f,
                    ) else null,
                    integrity = fx.integrity,
                    // The USB card's only truncating row is the network Transcoding value (peek row); present in the all-DSP fixture.
                    networkTranscodingVerdict = if (all) TranscodingVerdict.Clean else null,
                    shareMode = share,
                )
            }
            Fx.Heretical -> {
                PipelineCard(
                    diag = HereticalDiagnostics(
                        HereticalDiagnosticsSnapshot(
                            codec = null, sampleRateHz = 48_000, bitsPerSample = 24, isCodecWitnessed = false,
                            deviceProductName = longName, profile = null,
                            resamplerFilterMode = ResamplerFilterMode.MATHEMATICAL,
                            temperedActive = true, temperedReturnedDb = 1.5f,
                            // Penitent posture: the card shows STREAM CHARACTERISTICS (three truncating value cells) and the
                            // Penitent sub-line; frames-per-burst and the AAudio fields feed the derived claims.
                            posture = HereticalPosture.PenitentNative(null),
                            aaudioSharingMode = 1, aaudioSampleRate = 48_000, framesPerBurst = 192,
                            decoderLabel = "FFmpeg", sourceFormatLabel = "FLAC",
                            channelConformLabel = "5.1 to stereo, LFE dropped; centre and surrounds folded at -3 dB",
                            convolverActive = true, convolverIrName = longName,
                            dspConstructionWarnings = listOf(longName),
                        ),
                    ),
                    shareMode = share,
                )
            }
        }
    }

    // ---------------- detector ----------------

    private fun truncatedRows(fx: Fx, share: Boolean, reduceMotion: Boolean, widthDp: Int): List<String> {
        rule.activityRule.scenario.onActivity { a ->
            val s = if (reduceMotion) 0f else 1f
            Settings.Global.putFloat(a.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, s)
            Settings.Global.putFloat(a.contentResolver, Settings.Global.WINDOW_ANIMATION_SCALE, s)
            Settings.Global.putFloat(a.contentResolver, Settings.Global.TRANSITION_ANIMATION_SCALE, s)
        }
        rule.setContent { ShareHost(widthDp) { CardUnderTest(fx, share) } }
        rule.waitForIdle()
        return TextTruncationProbe.truncatedRows(rule, hostTag = "host")
    }


    private fun allText(fx: Fx, share: Boolean): List<String> {
        rule.setContent { ShareHost(540) { CardUnderTest(fx, share) } }
        rule.waitForIdle()
        return TextTruncationProbe.textNodes(rule).map(TextTruncationProbe::textOf)
    }

    private fun infoButtons(): Int =
        rule.onAllNodes(SemanticsMatcher("has an info content description") { n ->
            n.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it.contains("info", ignoreCase = true) } == true
        }, useUnmergedTree = true).fetchSemanticsNodes().size

    // ---------------- clipping ----------------

    /**
     * TA1 (what tested, vacuity guard): renders the USB all-DSP card at a 200 dp column with share mode OFF and reduce-motion OFF;
     *   asserts at least one row is truncated.
     * TA2 (user-observable): none directly; it proves this fixture reproduces the truncation a listener sees on the screen today, so the
     *   share-mode test with the same fixture can fail.
     * TA3 (semantics): TA1 of the Test Attestation Charter (every test must bite); lock G1.4 (the rows that truncate on screen).
     *   BITE: a fixture or a detector that cannot see truncation fails here.
     */
    @Test fun usbAllDsp_screenMode_reduceMotionOff_isTruncated() = assertTruncatedOnScreen(Fx.Usb(null), reduce = false)

    /**
     * TA1 (what tested, vacuity guard): renders the USB all-DSP card at a 200 dp column with share mode OFF and reduce-motion ON;
     *   asserts at least one row is truncated.
     * TA2 (user-observable): none directly; it proves this fixture reproduces the truncation a listener sees on the screen today, so the
     *   share-mode test with the same fixture can fail.
     * TA3 (semantics): TA1 of the Test Attestation Charter (every test must bite); lock G1.4 (the rows that truncate on screen).
     *   BITE: a fixture or a detector that cannot see truncation fails here.
     */
    @Test fun usbAllDsp_screenMode_reduceMotionOn_isTruncated() = assertTruncatedOnScreen(Fx.Usb(null), reduce = true)

    /**
     * TA1 (what tested, vacuity guard): renders the Heretical (Penitent) card at a 200 dp column with share mode OFF and reduce-motion OFF;
     *   asserts at least one row is truncated.
     * TA2 (user-observable): none directly; it proves this fixture reproduces the truncation a listener sees on the screen today, so the
     *   share-mode test with the same fixture can fail.
     * TA3 (semantics): TA1 of the Test Attestation Charter (every test must bite); lock G1.4 (the rows that truncate on screen).
     *   BITE: a fixture or a detector that cannot see truncation fails here.
     */
    @Test fun heretical_screenMode_reduceMotionOff_isTruncated() = assertTruncatedOnScreen(Fx.Heretical, reduce = false)

    /**
     * TA1 (what tested, vacuity guard): renders the Heretical (Penitent) card at a 200 dp column with share mode OFF and reduce-motion ON;
     *   asserts at least one row is truncated.
     * TA2 (user-observable): none directly; it proves this fixture reproduces the truncation a listener sees on the screen today, so the
     *   share-mode test with the same fixture can fail.
     * TA3 (semantics): TA1 of the Test Attestation Charter (every test must bite); lock G1.4 (the rows that truncate on screen).
     *   BITE: a fixture or a detector that cannot see truncation fails here.
     */
    @Test fun heretical_screenMode_reduceMotionOn_isTruncated() = assertTruncatedOnScreen(Fx.Heretical, reduce = true)

    /**
     * TA1 (what tested): renders the USB all-DSP card in SHARE MODE at 540 dp with reduce-motion OFF; asserts no row is truncated
     *   (no ellipsized last line, no visual overflow, no single line wider than its box).
     * TA2 (user-observable): the shared picture shows every value of every stage in full, however long the DAC or IR name or the claim text, with the phone's animation settings at their defaults.
     * TA3 (semantics): lock I2 (nothing is ever clipped) and G1.4 (every truncating row wraps, overriding the marquee and the reduce-motion
     *   branch). BITE: mutant S1 (marquee kept), S2 (maxLines rows kept) or S3 (reduce-motion honoured in share mode) leaves a truncated row here.
     */
    @Test fun usbAllDsp_shareMode_reduceMotionOff_540dp_nothingTruncated() = assertNothingTruncatedInShare(Fx.Usb(null), reduce = false, widthDp = 540)

    /**
     * TA1 (what tested): renders the USB all-DSP card in SHARE MODE at 200 dp with reduce-motion OFF; asserts no row is truncated
     *   (no ellipsized last line, no visual overflow, no single line wider than its box).
     * TA2 (user-observable): the shared picture shows every value of every stage in full, however long the DAC or IR name or the claim text, with the phone's animation settings at their defaults.
     * TA3 (semantics): lock I2 (nothing is ever clipped) and G1.4 (every truncating row wraps, overriding the marquee and the reduce-motion
     *   branch). BITE: mutant S1 (marquee kept), S2 (maxLines rows kept) or S3 (reduce-motion honoured in share mode) leaves a truncated row here.
     */
    @Test fun usbAllDsp_shareMode_reduceMotionOff_200dp_nothingTruncated() = assertNothingTruncatedInShare(Fx.Usb(null), reduce = false, widthDp = 200)

    /**
     * TA1 (what tested): renders the USB all-DSP card in SHARE MODE at 540 dp with reduce-motion ON; asserts no row is truncated
     *   (no ellipsized last line, no visual overflow, no single line wider than its box).
     * TA2 (user-observable): the shared picture shows every value of every stage in full, however long the DAC or IR name or the claim text, even though the phone's reduce-motion setting is on.
     * TA3 (semantics): lock I2 (nothing is ever clipped) and G1.4 (every truncating row wraps, overriding the marquee and the reduce-motion
     *   branch). BITE: mutant S1 (marquee kept), S2 (maxLines rows kept) or S3 (reduce-motion honoured in share mode) leaves a truncated row here.
     */
    @Test fun usbAllDsp_shareMode_reduceMotionOn_540dp_nothingTruncated() = assertNothingTruncatedInShare(Fx.Usb(null), reduce = true, widthDp = 540)

    /**
     * TA1 (what tested): renders the USB all-DSP card in SHARE MODE at 200 dp with reduce-motion ON; asserts no row is truncated
     *   (no ellipsized last line, no visual overflow, no single line wider than its box).
     * TA2 (user-observable): the shared picture shows every value of every stage in full, however long the DAC or IR name or the claim text, even though the phone's reduce-motion setting is on.
     * TA3 (semantics): lock I2 (nothing is ever clipped) and G1.4 (every truncating row wraps, overriding the marquee and the reduce-motion
     *   branch). BITE: mutant S1 (marquee kept), S2 (maxLines rows kept) or S3 (reduce-motion honoured in share mode) leaves a truncated row here.
     */
    @Test fun usbAllDsp_shareMode_reduceMotionOn_200dp_nothingTruncated() = assertNothingTruncatedInShare(Fx.Usb(null), reduce = true, widthDp = 200)

    /**
     * TA1 (what tested): renders the Heretical (Penitent) card in SHARE MODE at 540 dp with reduce-motion OFF; asserts no row is truncated
     *   (no ellipsized last line, no visual overflow, no single line wider than its box).
     * TA2 (user-observable): the shared picture shows every value of every stage in full, however long the DAC or IR name or the claim text, with the phone's animation settings at their defaults.
     * TA3 (semantics): lock I2 (nothing is ever clipped) and G1.4 (every truncating row wraps, overriding the marquee and the reduce-motion
     *   branch). BITE: mutant S1 (marquee kept), S2 (maxLines rows kept) or S3 (reduce-motion honoured in share mode) leaves a truncated row here.
     */
    @Test fun heretical_shareMode_reduceMotionOff_540dp_nothingTruncated() = assertNothingTruncatedInShare(Fx.Heretical, reduce = false, widthDp = 540)

    /**
     * TA1 (what tested): renders the Heretical (Penitent) card in SHARE MODE at 200 dp with reduce-motion OFF; asserts no row is truncated
     *   (no ellipsized last line, no visual overflow, no single line wider than its box).
     * TA2 (user-observable): the shared picture shows every value of every stage in full, however long the DAC or IR name or the claim text, with the phone's animation settings at their defaults.
     * TA3 (semantics): lock I2 (nothing is ever clipped) and G1.4 (every truncating row wraps, overriding the marquee and the reduce-motion
     *   branch). BITE: mutant S1 (marquee kept), S2 (maxLines rows kept) or S3 (reduce-motion honoured in share mode) leaves a truncated row here.
     */
    @Test fun heretical_shareMode_reduceMotionOff_200dp_nothingTruncated() = assertNothingTruncatedInShare(Fx.Heretical, reduce = false, widthDp = 200)

    /**
     * TA1 (what tested): renders the Heretical (Penitent) card in SHARE MODE at 540 dp with reduce-motion ON; asserts no row is truncated
     *   (no ellipsized last line, no visual overflow, no single line wider than its box).
     * TA2 (user-observable): the shared picture shows every value of every stage in full, however long the DAC or IR name or the claim text, even though the phone's reduce-motion setting is on.
     * TA3 (semantics): lock I2 (nothing is ever clipped) and G1.4 (every truncating row wraps, overriding the marquee and the reduce-motion
     *   branch). BITE: mutant S1 (marquee kept), S2 (maxLines rows kept) or S3 (reduce-motion honoured in share mode) leaves a truncated row here.
     */
    @Test fun heretical_shareMode_reduceMotionOn_540dp_nothingTruncated() = assertNothingTruncatedInShare(Fx.Heretical, reduce = true, widthDp = 540)

    /**
     * TA1 (what tested): renders the Heretical (Penitent) card in SHARE MODE at 200 dp with reduce-motion ON; asserts no row is truncated
     *   (no ellipsized last line, no visual overflow, no single line wider than its box).
     * TA2 (user-observable): the shared picture shows every value of every stage in full, however long the DAC or IR name or the claim text, even though the phone's reduce-motion setting is on.
     * TA3 (semantics): lock I2 (nothing is ever clipped) and G1.4 (every truncating row wraps, overriding the marquee and the reduce-motion
     *   branch). BITE: mutant S1 (marquee kept), S2 (maxLines rows kept) or S3 (reduce-motion honoured in share mode) leaves a truncated row here.
     */
    @Test fun heretical_shareMode_reduceMotionOn_200dp_nothingTruncated() = assertNothingTruncatedInShare(Fx.Heretical, reduce = true, widthDp = 200)

    private fun assertTruncatedOnScreen(fx: Fx, reduce: Boolean) {
        val rows = truncatedRows(fx, share = false, reduceMotion = reduce, widthDp = 200)
        assertTrue("vacuous fixture: no row truncates on screen ($fx, reduceMotion=$reduce)", rows.isNotEmpty())
    }

    private fun assertNothingTruncatedInShare(fx: Fx, reduce: Boolean, widthDp: Int) {
        val rows = truncatedRows(fx, share = true, reduceMotion = reduce, widthDp = widthDp)
        assertEquals("truncated rows in share mode ($fx, reduceMotion=$reduce, $widthDp dp): $rows", emptyList<String>(), rows)
    }

    /**
     * TA1: the USB card on screen with a VERIFIED digest; asserts at least one info (i) button exists (vacuity guard).
     * TA2: none directly; it proves the info-button detector sees the buttons the screen shows.
     * TA3: TA1 of the charter (bite); lock G1.4 (USB: 6 info buttons on screen). BITE: a detector that finds nothing fails here.
     */
    @Test
    fun usb_infoButtons_presentOnScreen() {
        allText(Fx.Usb(digest(IntegrityStatus.VERIFIED)), share = false)
        assertTrue("vacuity: the screen card has info buttons", infoButtons() > 0)
    }

    /**
     * TA1: the USB card in share mode with a VERIFIED digest; asserts no info (i) button exists.
     * TA2: the shared picture carries no tap targets that mean nothing in an image.
     * TA3: lock G1.4 ("no info buttons: USB 6"). BITE: mutant S4 (buttons kept) fails.
     */
    @Test
    fun usb_infoButtons_absentInShareMode() {
        allText(Fx.Usb(digest(IntegrityStatus.VERIFIED)), share = true)
        assertEquals(0, infoButtons())
    }

    /**
     * TA1: the Heretical card on screen; asserts at least one info button exists (vacuity guard).
     * TA2: none directly; it proves the detector sees the Sharing, Transport, Mixer and Opacity buttons.
     * TA3: TA1 of the charter (bite); lock G1.4. BITE: a detector that finds nothing fails here.
     */
    @Test
    fun heretical_infoButtons_presentOnScreen() {
        allText(Fx.Heretical, share = false)
        assertTrue("vacuity: the Heretical screen card has info buttons", infoButtons() > 0)
    }

    /**
     * TA1: the Heretical card in share mode; asserts no info button exists.
     * TA2: the shared picture carries no tap targets.
     * TA3: lock G1.4 ("Heretical: Sharing, Transport, Mixer, Opacity"). BITE: mutant S4 fails.
     */
    @Test
    fun heretical_infoButtons_absentInShareMode() {
        allText(Fx.Heretical, share = true)
        assertEquals(0, infoButtons())
    }

    // ---------------- integrity status word ----------------

    private val hex = Regex("0x[0-9A-Fa-f]{8}")

    private val statusWords = setOf("VERIFIED", "MISMATCH", "ALTERED", "UNVERIFIABLE")

    /**
     * TA1 (what tested): renders the card in SCREEN mode for a plain pair (no reconciled CRC, no mono-duplicate flag); asserts the status word is exactly "VERIFIED", once, and (vacuity) that
     *   the screen shows the CRC hex.
     * TA2 (user-observable): the on-screen Integrity stage reads VERIFIED for this session.
     * TA3 (semantics): lock G1.4 and I1 ("as the screen derives it"); the expected word is a literal per fixture. BITE: the hex assertion
     *   proves the screen branch is the one rendered, so the share test below compares against a real screen word.
     */
    @Test fun integrity_screen_plainPair_verified() = checkWord(digest(IntegrityStatus.VERIFIED), "VERIFIED")

    /**
     * TA1: renders the same state in SHARE mode; asserts the status word "VERIFIED" appears once, no other status word, no "0x........" hex, and no
     *   Source / URB / Reconciled column header.
     * TA2: the shared picture says VERIFIED exactly as the screen does, with no hash dump and no sentence.
     * TA3: lock G1.4 (status word alone), I1. BITE: mutant S5 (hex kept) fails the no-hex assertion; a share branch that derives the word
     *   differently fails the word equality.
     */
    @Test fun integrity_share_plainPair_verified() = checkShare(digest(IntegrityStatus.VERIFIED), "VERIFIED")

    /**
     * TA1 (what tested): renders the card in SCREEN mode for a plain pair whose CRCs disagree; asserts the status word is exactly "MISMATCH", once, and (vacuity) that
     *   the screen shows the CRC hex.
     * TA2 (user-observable): the on-screen Integrity stage reads MISMATCH for this session.
     * TA3 (semantics): lock G1.4 and I1 ("as the screen derives it"); the expected word is a literal per fixture. BITE: the hex assertion
     *   proves the screen branch is the one rendered, so the share test below compares against a real screen word.
     */
    @Test fun integrity_screen_mismatch() = checkWord(digest(IntegrityStatus.MISMATCH), "MISMATCH")

    /**
     * TA1: renders the same state in SHARE mode; asserts the status word "MISMATCH" appears once, no other status word, no "0x........" hex, and no
     *   Source / URB / Reconciled column header.
     * TA2: the shared picture says MISMATCH exactly as the screen does, with no hash dump and no sentence.
     * TA3: lock G1.4 (status word alone), I1. BITE: mutant S5 (hex kept) fails the no-hex assertion; a share branch that derives the word
     *   differently fails the word equality.
     */
    @Test fun integrity_share_mismatch() = checkShare(digest(IntegrityStatus.MISMATCH), "MISMATCH")

    /**
     * TA1 (what tested): renders the card in SCREEN mode for a plain pair under declared digital gain; asserts the status word is exactly "ALTERED", once, and (vacuity) that
     *   the screen shows the CRC hex.
     * TA2 (user-observable): the on-screen Integrity stage reads ALTERED for this session.
     * TA3 (semantics): lock G1.4 and I1 ("as the screen derives it"); the expected word is a literal per fixture. BITE: the hex assertion
     *   proves the screen branch is the one rendered, so the share test below compares against a real screen word.
     */
    @Test fun integrity_screen_altered() = checkWord(digest(IntegrityStatus.ALTERED), "ALTERED")

    /**
     * TA1: renders the same state in SHARE mode; asserts the status word "ALTERED" appears once, no other status word, no "0x........" hex, and no
     *   Source / URB / Reconciled column header.
     * TA2: the shared picture says ALTERED exactly as the screen does, with no hash dump and no sentence.
     * TA3: lock G1.4 (status word alone), I1. BITE: mutant S5 (hex kept) fails the no-hex assertion; a share branch that derives the word
     *   differently fails the word equality.
     */
    @Test fun integrity_share_altered() = checkShare(digest(IntegrityStatus.ALTERED), "ALTERED")

    /**
     * TA1 (what tested): renders the card in SCREEN mode for a session whose integrity cannot be witnessed; asserts the status word is exactly "UNVERIFIABLE", once, and (vacuity) that
     *   the screen shows the CRC hex.
     * TA2 (user-observable): the on-screen Integrity stage reads UNVERIFIABLE for this session.
     * TA3 (semantics): lock G1.4 and I1 ("as the screen derives it"); the expected word is a literal per fixture. BITE: the hex assertion
     *   proves the screen branch is the one rendered, so the share test below compares against a real screen word.
     */
    @Test fun integrity_screen_unverifiable() = checkWord(digest(IntegrityStatus.UNVERIFIABLE), "UNVERIFIABLE")

    /**
     * TA1: renders the same state in SHARE mode; asserts the status word "UNVERIFIABLE" appears once, no other status word, no "0x........" hex, and no
     *   Source / URB / Reconciled column header.
     * TA2: the shared picture says UNVERIFIABLE exactly as the screen does, with no hash dump and no sentence.
     * TA3: lock G1.4 (status word alone), I1. BITE: mutant S5 (hex kept) fails the no-hex assertion; a share branch that derives the word
     *   differently fails the word equality.
     */
    @Test fun integrity_share_unverifiable() = checkShare(digest(IntegrityStatus.UNVERIFIABLE), "UNVERIFIABLE")

    /**
     * TA1 (what tested): renders the card in SCREEN mode for a reconciled DSD session (four-column layout); asserts the status word is exactly "VERIFIED", once, and (vacuity) that
     *   the screen shows the CRC hex.
     * TA2 (user-observable): the on-screen Integrity stage reads VERIFIED for this session.
     * TA3 (semantics): lock G1.4 and I1 ("as the screen derives it"); the expected word is a literal per fixture. BITE: the hex assertion
     *   proves the screen branch is the one rendered, so the share test below compares against a real screen word.
     */
    @Test fun integrity_screen_reconciledDsd_verified() = checkWord(digest(IntegrityStatus.VERIFIED, reconciled = 0x0BADF00DL), "VERIFIED")

    /**
     * TA1: renders the same state in SHARE mode; asserts the status word "VERIFIED" appears once, no other status word, no "0x........" hex, and no
     *   Source / URB / Reconciled column header.
     * TA2: the shared picture says VERIFIED exactly as the screen does, with no hash dump and no sentence.
     * TA3: lock G1.4 (status word alone), I1. BITE: mutant S5 (hex kept) fails the no-hex assertion; a share branch that derives the word
     *   differently fails the word equality.
     */
    @Test fun integrity_share_reconciledDsd_verified() = checkShare(digest(IntegrityStatus.VERIFIED, reconciled = 0x0BADF00DL), "VERIFIED")

    /**
     * TA1 (what tested): renders the card in SCREEN mode for a mono-duplicate session (channelDupeMatch = false); asserts the status word is exactly "VERIFIED", once, and (vacuity) that
     *   the screen shows the CRC hex.
     * TA2 (user-observable): the on-screen Integrity stage reads VERIFIED for this session.
     * TA3 (semantics): lock G1.4 and I1 ("as the screen derives it"); the expected word is a literal per fixture. BITE: the hex assertion
     *   proves the screen branch is the one rendered, so the share test below compares against a real screen word.
     */
    @Test fun integrity_screen_monoDuplicate_verified() = checkWord(digest(IntegrityStatus.VERIFIED, dupe = false), "VERIFIED")

    /**
     * TA1: renders the same state in SHARE mode; asserts the status word "VERIFIED" appears once, no other status word, no "0x........" hex, and no
     *   Source / URB / Reconciled column header.
     * TA2: the shared picture says VERIFIED exactly as the screen does, with no hash dump and no sentence.
     * TA3: lock G1.4 (status word alone), I1. BITE: mutant S5 (hex kept) fails the no-hex assertion; a share branch that derives the word
     *   differently fails the word equality.
     */
    @Test fun integrity_share_monoDuplicate_verified() = checkShare(digest(IntegrityStatus.VERIFIED, dupe = false), "VERIFIED")

    private fun checkWord(d: IntegrityDigest, word: String) {
        val screenText = allText(Fx.Usb(d), share = false)
        assertEquals("screen shows the word once: $screenText", 1, screenText.count { it == word })
        assertTrue("vacuity: the screen shows the CRC hex", screenText.any { hex.containsMatchIn(it) })
    }

    private fun checkShare(d: IntegrityDigest, word: String) {
        val text = allText(Fx.Usb(d), share = true)
        assertEquals("share shows the word once: $text", 1, text.count { it == word })
        assertEquals("no other status word", emptyList<String>(), text.filter { it in statusWords && it != word })
        assertTrue("no CRC hex in share mode: $text", text.none { hex.containsMatchIn(it) })
        // These fixtures carry no network source identifier, so no stage row is labelled "Source": the names below are the column headers only.
        assertTrue("no column headers in share mode: $text", text.none { it == "Source" || it == "URB" || it == "Reconciled" })
    }

    /**
     * TA1: the all-DSP USB card (null digest) in SCREEN mode; asserts no INTEGRITY stage title appears.
     * TA2: where the screen shows no integrity stage (no digest), the baseline shows none; it makes the share-mode test below a comparison.
     * TA3: lock G1.4 ("The stage stays absent wherever the screen has none"); I1. BITE: a fixture that does carry the stage on screen would
     *   fail this guard and expose the share test as vacuous.
     */
    @Test fun nullDigest_noIntegrityStage_onScreen() {
        assertTrue(allText(Fx.Usb(null), share = false).none { it == "INTEGRITY" })
    }

    /**
     * TA1: the same card in SHARE mode; asserts no INTEGRITY stage title appears.
     * TA2: the shared picture invents no integrity claim where the screen makes none.
     * TA3: lock G1.4 and I1. BITE: a share branch that forces a stage (e.g. UNVERIFIABLE by default) fails.
     */
    @Test fun nullDigest_noIntegrityStage_inShare() {
        assertTrue(allText(Fx.Usb(null), share = true).none { it == "INTEGRITY" })
    }
}
