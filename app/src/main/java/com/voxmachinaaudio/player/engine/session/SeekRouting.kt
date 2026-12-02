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

import com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource

/**
 * Seek routing for the paced session's `onSeekRequested` binder
 * ([SessionCreationDispatcher]): which pipeline a seek reaches, and at what source rate the
 * output-frame target is mapped. The routing, rate and mapping helpers are pure; `seek`
 * applies them and delivers the seek to the routed pipeline. Extracted so the production
 * decision — not a hand-mirrored copy — is what tests exercise.
 */
internal object SeekRouting {

    /** The pipeline a seek is delivered to. */
    enum class Route {
        /** The installed float (PCM-domain) pipeline. */
        FLOAT,

        /** The installed DSD-to-PCM decimator pipeline. */
        DSD_PCM,

        /** The decimator captured at session build, serving only the window before the first install. */
        CAPTURED_DSD_PCM,

        /** No pipeline to seek. */
        NONE,
    }

    /**
     * I-C2 selection: the installed float pipeline, then the installed DsdPcm pipeline, then the
     * pre-install captured decimator. In the settled state exactly one installed pointer is
     * non-null; the captured decimator is reached only before the first install.
     */
    fun route(
        hasActiveFloat: Boolean,
        hasActiveDsdPcm: Boolean,
        hasCapturedDsdPcm: Boolean,
    ): Route = when {
        hasActiveFloat -> Route.FLOAT
        hasActiveDsdPcm -> Route.DSD_PCM
        hasCapturedDsdPcm -> Route.CAPTURED_DSD_PCM
        else -> Route.NONE
    }

    /**
     * I-C1 rate: the resampler's installed input rate when positive, else the active float
     * pipeline's rate, else the captured rate.
     */
    fun sourceRateHz(
        installedInputRateHz: Int?,
        activeFloatRateHz: Int?,
        capturedSourceRateHz: Int,
    ): Int = installedInputRateHz?.takeIf { it > 0 } ?: activeFloatRateHz ?: capturedSourceRateHz

    /**
     * Output-to-source frame mapping; identity when the rates are equal or the output rate is
     * not positive.
     */
    fun sourceFrames(
        trackRelativeOutputFrames: Long,
        sourceRateHz: Int,
        outputRateHz: Int,
    ): Long = if (sourceRateHz != outputRateHz && outputRateHz > 0) {
        trackRelativeOutputFrames * sourceRateHz / outputRateHz
    } else {
        trackRelativeOutputFrames
    }

    /**
     * The whole seek decision (I-C1 + I-C2): maps the track-relative output-frame target at the
     * resampler's installed input rate (fallbacks as [sourceRateHz]), routes per [route], and
     * delivers the seek to the chosen pipeline. Returns the route taken. The binder in
     * SessionCreationDispatcher only gathers these inputs; tests drive this function directly.
     */
    fun seek(
        resampler: HotSwappableResamplerSource?,
        activeFloat: BufferedSourcePipeline.Pipeline?,
        activeDsdPcm: BufferedDsdPcmPipeline.Pipeline?,
        capturedDsdPcm: BufferedDsdPcmPipeline.Pipeline?,
        capturedSourceRateHz: Int,
        outputRateHz: Int,
        trackRelativeOutputFrames: Long,
    ): Route {
        val rateHz = sourceRateHz(
            installedInputRateHz = resampler?.inputRateHz,
            activeFloatRateHz = activeFloat?.format?.sampleRateHz,
            capturedSourceRateHz = capturedSourceRateHz,
        )
        val sourceFrames = sourceFrames(trackRelativeOutputFrames, rateHz, outputRateHz)
        val route = route(
            hasActiveFloat = activeFloat != null,
            hasActiveDsdPcm = activeDsdPcm != null,
            hasCapturedDsdPcm = capturedDsdPcm != null,
        )
        when (route) {
            Route.FLOAT -> activeFloat?.requestSeek(sourceFrames)
            Route.DSD_PCM -> activeDsdPcm?.requestSeek(sourceFrames)
            Route.CAPTURED_DSD_PCM -> capturedDsdPcm?.requestSeek(sourceFrames)
            Route.NONE -> Unit
        }
        return route
    }
}
