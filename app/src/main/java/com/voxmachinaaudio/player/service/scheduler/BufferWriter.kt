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

package com.voxmachinaaudio.player.service.scheduler

/**
 * Minimal write surface used by [SilentBufferProducer].
 *
 * Separating the write contract from the concrete [RouteAuditingWriter] allows
 * unit tests to inject a capturing test double without constructing a real
 * [android.media.AudioTrack] — the [android.media.AudioTrack] constructor requires
 * a live audio hardware context unavailable on the JVM test runner.
 *
 * Production code passes a [RouteAuditingWriter]; test code passes a recording
 * implementation that accumulates all received bytes for assertion.
 */
internal interface BufferWriter {
    /** Write [buffer] to the underlying sink. Returns bytes written or negative error. */
    fun write(buffer: ByteArray): Int
}
