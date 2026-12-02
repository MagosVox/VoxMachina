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

package com.voxmachinaaudio.player.audio.source.network

/**
 * Parallel return channel for network-stream metadata collected during
 * [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver.openNetworkPipeline].
 *
 * Carried alongside the [com.voxmachinaaudio.player.audio.source.SourceFormat] and
 * [com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline.Pipeline] in a
 * [com.voxmachinaaudio.player.engine.workflow.NetworkPipelineBundle].
 *
 * This descriptor does NOT live on [com.voxmachinaaudio.player.audio.source.SourceFormat]
 * (that would pollute the local-file path). It travels as a parallel return channel and
 * is consumed at the diagnostic surface and admission checks.
 *
 * @param observedContentType The raw `Content-Type` header value captured by
 *   [com.voxmachinaaudio.player.network.stream.NetworkInputStream] at HTTP GET time,
 *   or null if the server omitted the header.
 * @param rangeUnsupported Whether the server does not honour HTTP `Range` requests.
 *   Set to true on the first seek that received HTTP 200 instead of 206.
 *   False if no seek has occurred yet.
 * @param transcodingVerdict The result of comparing the DIDL-Lite advertised MIME against
 *   the observed `Content-Type`. Produced by [TranscodingDetector.compare].
 */
data class NetworkStreamDescriptor(
    val observedContentType: String?,
    val rangeUnsupported: Boolean,
    val transcodingVerdict: TranscodingVerdict,
)
