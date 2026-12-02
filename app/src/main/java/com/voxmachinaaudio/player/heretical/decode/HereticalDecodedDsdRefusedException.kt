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

// The heretical-side marker for a decoder-reported DSD.
// Zero engine.* or audio.* imports (the heretical wall).
package com.voxmachinaaudio.player.heretical.decode

/**
 * Thrown by [HereticalDecodeResolver.openWith] when the sovereign FFmpeg rung opened a source
 * whose decoded codec is one of the DSD names (`HereticalCodecOracle.HERETICAL_DSD_CODECS`):
 * the decoder would convert DSD to float PCM, which the Engine never plays. Thrown before the
 * MediaCodec fallback rung, so the fallback can never be handed a decoder-reported DSD.
 *
 * The heretical twin of `engine.workflow.DecodedDsdRefusedException`; it may not import that
 * class (the heretical wall), so [HereticalSessionFactory] catches this marker and maps it to
 * `RejectionReason.DECODED_DSD_REFUSED`.
 *
 * @property codecName The decoder-reported codec name that triggered the refusal.
 */
internal class HereticalDecodedDsdRefusedException(val codecName: String) :
    Exception("Decoder reported a DSD codec ($codecName); the track was not played as PCM.")
