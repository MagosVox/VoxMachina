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

package com.voxmachinaaudio.player.engine.workflow

import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.source.network.NetworkStreamDescriptor

/**
 * Single-pass return bundle from [AndroidPlaybackSourceResolver.openNetworkPipeline].
 *
 * Carries all three surfaces needed by [OneFilePlaybackOrchestrator] in one object,
 * eliminating the double-open problem: the stream is opened once, the pipeline owns
 * the source from construction, and the descriptor travels as a parallel return channel.
 *
 * [NetworkStreamDescriptor] is NOT placed on [SourceFormat] (that would pollute the
 * local-file path).
 *
 * **Ownership transfer:** from the moment this bundle is returned by [openNetworkPipeline],
 * [pipeline] owns the [HttpPcmStreamSource] / [NetworkInputStream]. The caller is
 * responsible for closing [pipeline] on teardown or cancellation — which transitively
 * closes the source and cancels the OkHttp call.
 *
 * @param sourceFormat Format probed from the HTTP stream via FFmpeg metadata extraction.
 * @param pipeline The ready-to-start [BufferedSourcePipeline.Pipeline]. Producer thread
 *   not yet started; caller must start it and await [BufferedSourcePipeline.Pipeline.readyLatch].
 * @param descriptor Network metadata captured at open time: observed MIME, range support,
 *   and transcoding verdict.
 */
data class NetworkPipelineBundle(
    val sourceFormat: SourceFormat,
    val pipeline: BufferedSourcePipeline.Pipeline,
    val descriptor: NetworkStreamDescriptor,
)
