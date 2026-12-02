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

package com.voxmachinaaudio.player.share

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.assay.AssayResult
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.DeviceDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.EqDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.diagnostics.ResamplerConfiguration
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict
import com.voxmachinaaudio.player.audio.transform.ResampleMode
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.db.ChartaProvenance
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.ui.viewmodel.ConvolverRowUiState
import com.voxmachinaaudio.player.ui.viewmodel.PipelineCardRowsState

/** Hand-built literals for the share-card tests: the three snapshots the lock names. Needs Robolectric (bitmaps). */
internal object ShareFixtures {

    enum class Kind { BIT_PERFECT_MINIMAL, USB_ALL_DSP, HERETICAL }

    const val LONG_NAME = "Reference Class Balanced Streaming DAC and Headphone Amplifier Mark IV Anniversary Edition"

    val FULL_PROVENANCE = ChartaProvenance(
        id = 1L, albumMedia = "CD", albumVersion = "Remastered", albumCatalogNumber = "CAT-1",
        composer = "Erik Satie", recordLabel = "Philips", albumBarcode = "5099902988726",
        genre = "Classical", isrc = "FRZ039000001", style = "Minimalism", country = "FR",
        producer = "P. Producer", engineer = "E. Engineer", mixer = "M. Mixer", releaseDate = "1987-03-02",
    )

    private val source = SourceMetadata(
        codec = "FLAC", codecClass = CodecClass.LOSSLESS, sampleRateHz = 44_100, bitDepth = 16, channelCount = 2,
        durationMs = 300_000L, decoderPath = DecoderPath.SOFTWARE_FLAC, bitrateKbps = null,
    )

    private val dspRender = RenderTruth.PcmRender(
        outputSampleRateHz = 192_000, outputBitDepth = 32, outputChannelCount = 2, payloadFormat = PayloadFormat.S24_3LE,
        resamplerMode = ResampleMode.POLYPHASE_WINDOWED_SINC, resampleRatio = 192_000.0 / 44_100.0,
        channelTransforms = emptyList(), headroomDb = -6f, fidelity = RenderFidelity.DSP_ACTIVE,
        pipelineDomain = PipelineDomain.FLOAT32, digitalVolumeDb = -12f, digitalVolumeEnabled = true,
    )

    private val bpRender = RenderTruth.PcmRender(
        outputSampleRateHz = 44_100, outputBitDepth = 16, outputChannelCount = 2, payloadFormat = PayloadFormat.S24_3LE,
        resamplerMode = null, resampleRatio = null, channelTransforms = emptyList(), headroomDb = null,
        fidelity = RenderFidelity.BIT_PERFECT, pipelineDomain = PipelineDomain.INTEGER_PASSTHROUGH,
    )

    private fun device(name: String) = DeviceDiagnostics(
        vendorId = 0x152A, productId = 0x8750, deviceName = name, audioSpecVersion = 0x0200, altSettingCount = 4,
        chosenAltSetting = 2, endpointAddress = 0x01, feedbackEndpointAddress = 0x81, syncType = SyncType.ASYNCHRONOUS,
        clockRangeQuerySucceeded = true, setCurSucceeded = true, discoveredSampleRates = setOf(44_100, 192_000),
        scanLog = emptyList(),
    )

    private val heretical = HereticalDiagnostics(
        HereticalDiagnosticsSnapshot(
            codec = null, sampleRateHz = 48_000, bitsPerSample = 24, isCodecWitnessed = false,
            deviceProductName = LONG_NAME, profile = null, resamplerFilterMode = ResamplerFilterMode.MATHEMATICAL,
            temperedActive = true, temperedReturnedDb = 1.5f, posture = HereticalPosture.PenitentNative(null),
            aaudioSharingMode = 1, aaudioSampleRate = 48_000, framesPerBurst = 192, decoderLabel = "FFmpeg",
            sourceFormatLabel = "FLAC", channelConformLabel = "5.1 to stereo, LFE dropped; centre and surrounds folded at -3 dB",
            convolverActive = true, convolverIrName = LONG_NAME, dspConstructionWarnings = listOf(LONG_NAME),
            sessionStartTs = 1L,
        ),
    )

    private fun song(provenance: ChartaProvenance?) = Song(
        id = provenance?.id ?: 1L, title = "Gymnopedie No. 1", artist = "Satie", album = "Gymnopedies", albumId = 10L,
        durationMs = 300_000L, uri = "content://media/1", albumArtUri = null, folderPath = "/music", dateAdded = 0L,
    )

    /** The request of [kind]; [provenance] and [assay] override the kind's own (all-DSP carries both, the others none). */
    fun request(
        kind: Kind,
        provenance: ChartaProvenance? = if (kind == Kind.USB_ALL_DSP) FULL_PROVENANCE else null,
        assay: AssayResult? = if (kind == Kind.USB_ALL_DSP) AssayResult(sealed = true, effectiveBitDepthStrict = 16, integratedLoudnessLufs = -14.0, truePeakDbtp = -1.0) else null,
    ): ShareRenderRequest {
        val all = kind == Kind.USB_ALL_DSP
        val barcode = ShareWitnessPrerender.barcode(provenance?.albumBarcode)
        val snapshot = ShareWitnessSnapshot(
            diag = if (kind == Kind.HERETICAL) heretical else PlaybackDiagnostics(),
            source = if (kind == Kind.HERETICAL) null else source,
            render = when (kind) { Kind.HERETICAL -> null; Kind.USB_ALL_DSP -> dspRender; else -> bpRender },
            device = if (kind == Kind.HERETICAL) null else device(if (all) LONG_NAME else "Test DAC"),
            resamplerConfig = if (all) ResamplerConfiguration(ResampleMode.POLYPHASE_WINDOWED_SINC, 44_100, 192_000) else null,
            eq = if (all) EqDiagnostics(EqMode.PARAMETRIC, 10, 7, 4.5f, 63f, -4.5f) else null,
            networkTranscodingVerdict = if (all) TranscodingVerdict.Clean else null,
            clipCounts = null,
            convolverRowUiState = if (all) ConvolverRowUiState(true, LONG_NAME, 96_000, 24, 3.5f) else ConvolverRowUiState.OFF,
            pipelineCardRowsState = if (all) PipelineCardRowsState.EMPTY.copy(
                digitalVolumeDb = -12f, eqMasterEnabled = true, eqPreampDb = -3f, eqUserHeadroomDb = -3f,
                headroomApplierActive = true, crossfeedActive = true, crossfeedPresetLabel = "Natural",
                auditoryCompActive = true, auditoryCompReferenceLevelDb = 83f, resamplerFilterMode = "MATHEMATICAL",
            ) else PipelineCardRowsState.EMPTY,
            integrity = null,
            song = song(provenance),
            title = "Gymnopedie No. 1",
            artist = "Satie",
            album = "Gymnopedies",
            provenance = provenance,
            cover = null,
            barcodeBitmap = barcode?.first,
            barcodeDigits = barcode?.second,
        )
        return ShareRenderRequest(snapshot, assay, struckAtMillis = 1_795_000_000_000L)
    }

    /** A long unbroken token (40 chars, no spaces) inside [LONG_IDENTITY_TITLE], to prove hard wrapping. */
    const val LONG_TOKEN = "Hammerklaviersonatenopus106fugatoallegro"
    const val LONG_IDENTITY_TITLE = "Piano Sonata No. 29 in B-flat major Op. 106 Hammerklavier: IV. Largo, Allegro risoluto $LONG_TOKEN"
    const val LONG_IDENTITY_ARTIST = "Sviatoslav Richter, Martha Argerich, Mikhail Pletnev and the Berlin Philharmonic"
    const val LONG_IDENTITY_ALBUM = "The Complete Beethoven Piano Sonatas Recorded Live in Concert at the Salzburg Festival, Remastered Edition"

    /** The USB bit-perfect card whose identity block (section I) carries the long title, artist and album. */
    fun longIdentityRequest(): ShareRenderRequest {
        val base = request(Kind.BIT_PERFECT_MINIMAL)
        return ShareRenderRequest(
            base.snapshot.copy(title = LONG_IDENTITY_TITLE, artist = LONG_IDENTITY_ARTIST, album = LONG_IDENTITY_ALBUM),
            base.assay, struckAtMillis = base.struckAtMillis,
        )
    }
}
