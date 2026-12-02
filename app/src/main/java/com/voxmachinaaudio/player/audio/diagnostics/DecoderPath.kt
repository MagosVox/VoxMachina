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

package com.voxmachinaaudio.player.audio.diagnostics

/**
 * Decoder path classification.
 * Aligned with [com.voxmachinaaudio.player.audio.decode.DecoderSelectionPolicy.DecoderChoice].
 * Enum — never a string, never a magic constant.
 *
 * Sub-charter Law D3.
 */
enum class DecoderPath {
    /** Native libFLAC software decoder via FlacPcmSource. */
    SOFTWARE_FLAC,
    /** Native FFmpeg software decoder via FfmpegPcmSource. */
    SOFTWARE_FFMPEG,
    /** In-house DSF container parser — raw DSD byte extraction, no codec decode. */
    DSD_DSF_PARSER,
    /** In-house DFF container parser — raw DSD byte extraction, no codec decode. */
    DSD_DFF_PARSER,
}
