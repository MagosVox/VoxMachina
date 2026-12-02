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

package com.voxmachinaaudio.player.network

import okhttp3.ResponseBody
import okio.BufferedSource
import java.io.IOException
import java.nio.charset.StandardCharsets

/**
 * Bounded full-body reads for LAN-facing HTTP responses.
 *
 * **Invariant:** no full-body read of a server-controlled HTTP response may be
 * unbounded. `ResponseBody.string()` / `ResponseBody.bytes()` buffer the entire
 * body into heap regardless of size — a hostile or broken UPnP server
 * advertising (or streaming) a multi-gigabyte body could OOM the process from
 * the far side of the LAN. Every full-body read in the network layer goes
 * through this helper with an explicit ceiling; a breach surfaces as the typed
 * [BodySizeCeilingException] (an [IOException] subclass, so every existing
 * failure path — typed outcome, null-return, log-and-discard — handles it
 * without modification).
 *
 * **Mechanism:** `source.request(ceiling + 1)` buffers until `ceiling + 1`
 * bytes are available or EOF is reached. Returning `true` proves the body
 * exceeds the ceiling without reading further; returning `false` proves the
 * whole body fits (EOF within the ceiling), after which the buffered content
 * is drained normally. Peak memory is bounded by `ceiling + 1` bytes.
 *
 * Streaming bodies (audio playback via `NetworkInputStream`) never touch this
 * helper — they are consumed incrementally by design and carry no full-body
 * buffering.
 */
internal object BoundedBody {

    /**
     * Ceiling for SOAP Browse responses, SOAP fault bodies, and UPnP device
     * description documents. Real-world DIDL-Lite pages (≤ a few hundred items)
     * and description XML run tens to hundreds of KiB; 8 MiB is far above any
     * conformant server's output while remaining a harmless transient buffer.
     */
    internal const val XML_BODY_CEILING_BYTES: Long = 8L * 1024 * 1024

    /**
     * Ceiling for album-art image bodies fetched over HTTP. Large embedded
     * scans occasionally reach several MiB; 20 MiB covers every plausible
     * cover image while refusing a body that could only be hostile or corrupt.
     */
    internal const val ART_BODY_CEILING_BYTES: Long = 20L * 1024 * 1024

    /**
     * A response body exceeded its declared size ceiling. Subclasses
     * [IOException] so existing catch-and-refuse paths (typed browse outcomes,
     * null-returning fetch helpers) absorb it without new plumbing.
     */
    internal class BodySizeCeilingException(
        val ceilingBytes: Long,
    ) : IOException("response exceeded size ceiling ($ceilingBytes bytes)")

    /**
     * Reads the full body as a [String], refusing bodies larger than
     * [ceilingBytes]. Charset resolution mirrors `ResponseBody.string()`
     * (Content-Type charset, UTF-8 default); a leading BOM is stripped so
     * XML parsers downstream see a clean prolog.
     *
     * @throws BodySizeCeilingException when the body exceeds [ceilingBytes].
     * @throws IOException on transport failure during the read.
     */
    fun readString(body: ResponseBody, ceilingBytes: Long): String {
        val source = body.source()
        requireWithinCeiling(source, ceilingBytes)
        val charset = body.contentType()?.charset(StandardCharsets.UTF_8)
            ?: StandardCharsets.UTF_8
        return source.readString(charset).removePrefix("\uFEFF")
    }

    /**
     * Reads the full body as a [ByteArray], refusing bodies larger than
     * [ceilingBytes].
     *
     * @throws BodySizeCeilingException when the body exceeds [ceilingBytes].
     * @throws IOException on transport failure during the read.
     */
    fun readBytes(body: ResponseBody, ceilingBytes: Long): ByteArray {
        val source = body.source()
        requireWithinCeiling(source, ceilingBytes)
        return source.readByteArray()
    }

    private fun requireWithinCeiling(source: BufferedSource, ceilingBytes: Long) {
        if (source.request(ceilingBytes + 1)) {
            throw BodySizeCeilingException(ceilingBytes)
        }
    }
}
