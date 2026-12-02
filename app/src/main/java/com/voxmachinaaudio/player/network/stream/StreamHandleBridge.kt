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

package com.voxmachinaaudio.player.network.stream

import android.util.Log

/**
 * JNI callback bridge for the FFmpeg HTTP AVIO layer AND libFLAC's `init_stream`
 * callbacks.
 *
 * libFLAC's native stream entry point
 * (`FlacDecoderWrapper::OpenFromStream` → `FLAC__stream_decoder_init_stream`)
 * needs three additional callbacks beyond read/seek (tell/length/eof), served by sibling
 * methods of this class.
 *
 * **Inverted-callback pattern:** native code holds a numeric [Long] handle into
 * [StreamHandleRegistry]; it never holds a JNI global ref to a [NetworkInputStream].
 * When FFmpeg's AVIO layer or libFLAC's stream decoder needs bytes, a seek, the
 * current position, the total length, or an EOF check, it calls back into Kotlin
 * via the methods below using `CallStatic*Method` with the numeric handle. Kotlin
 * looks up the stream, performs the I/O (or reads the cached field), and returns
 * a result code or value.
 *
 * **Exception contract:** every method catches ALL [Throwable]. No exception
 * ever crosses the JNI boundary from this class to native. Errors map to sentinel
 * return codes that the native callbacks translate to the calling decoder's own
 * error codes (`AVERROR(EIO)` for FFmpeg's AVIO; `FLAC__StreamDecoder*Status` for
 * libFLAC).
 *
 * **JNI registration:** native resolves these methods by standard JNI name mangling
 * from the class name `com.voxmachinaaudio.player.network.stream.StreamHandleBridge`
 * and the method signatures:
 * - `streamHandleRead(J[BII)I` — `(handle: Long, buf: ByteArray, offset: Int, len: Int): Int`
 * - `streamHandleSeek(JJI)J`   — `(handle: Long, offset: Long, whence: Int): Long`
 * - `streamHandleSeekStrict(JJ)J` — `(handle: Long, offset: Long): Long` — the FFmpeg
 *   wrapper's strict seek during an Ogg open
 * - `streamHandleTell(J)J`     — `(handle: Long): Long` — libFLAC tell callback; also
 *   the FFmpeg wrapper's position read during an Ogg open and, in play on a chained Ogg
 *   stream, at every read of a link's byte window
 * - `streamHandleLength(J)J`   — `(handle: Long): Long` — libFLAC length callback; also
 *   the FFmpeg wrapper's size read during an Ogg open (never answered to FFmpeg itself)
 * - `streamHandleEof(J)Z`      — `(handle: Long): Boolean` — libFLAC eof callback
 *
 * **Registry access:** [registry] is injected via [setRegistry] called from
 * [com.voxmachinaaudio.player.network.lifecycle.NetworkApplicationModule] at
 * application startup. Before [setRegistry] is called (e.g. in tests), lookups
 * return null, which maps to error sentinels.
 */
internal object StreamHandleBridge {

    private const val TAG = "StreamHandleBridge"

    @Volatile
    private var registry: StreamHandleRegistry? = null

    /**
     * Inject the application-scoped [StreamHandleRegistry].
     *
     * Called once at application startup from [NetworkApplicationModule].
     * Must be called before any native AVIO callbacks can arrive — guaranteed
     * because [HttpPcmStreamSource.open] registers the stream and then calls
     * `nativeOpenFromStream`, and AVIO callbacks cannot arrive before that call.
     */
    fun setRegistry(r: StreamHandleRegistry) {
        registry = r
    }

    /**
     * Read up to [len] bytes from the [NetworkInputStream] identified by [handle]
     * into [buf] starting at [offset].
     *
     * Called from native via `CallStaticIntMethod` on the FFmpeg decoder thread.
     * The thread is attached as a JVM daemon if it was not already attached
     * (attachment handled by the C++ [GetOrAttachEnv] helper, not here).
     *
     * **Return codes:**
     * - `>= 0` — bytes read (may be 0 if [NetworkInputStream.read] returns 0,
     *   though the OkHttp `InputStream` contract rarely returns 0).
     * - `-1` — genuine EOF (`NetworkInputStream.read` returned -1).
     * - `-2` — error sentinel (exception caught, or handle not found).
     *
     * Native maps: `>= 0` → bytes read; `-1` → `AVERROR_EOF`; `< -1` → `AVERROR(EIO)`.
     */
    @JvmStatic
    fun streamHandleRead(handle: Long, buf: ByteArray, offset: Int, len: Int): Int {
        return try {
            val stream = registry?.lookup(handle)
                ?: return -2  // handle not found — decoder shutting down or bug
            stream.read(buf, offset, len)
            // Returns -1 on EOF per InputStream contract; pass through directly.
        } catch (t: Throwable) {
            Log.w(TAG, "streamHandleRead($handle): caught ${t.javaClass.simpleName}: ${t.message}")
            -2
        }
    }

    /**
     * Seek the [NetworkInputStream] identified by [handle] to [offset] bytes,
     * applying the standard `lseek`-compatible [whence] constants.
     *
     * Called from native via `CallStaticLongMethod`.
     *
     * **whence values (POSIX / FFmpeg AVIO contract):**
     * - `0` (`SEEK_SET`) — absolute offset from stream start.
     * - `1` (`SEEK_CUR`) — relative to current position. Not natively supported by
     *   [NetworkInputStream.seek] (which takes an absolute byte offset).
     *   Handled defensively: returns `-1L` (error sentinel).
     * - `2` (`SEEK_END`) — relative to end. Not supported; returns `-1L`.
     *
     * **Return codes:**
     * - `>= 0L` — new byte position after seek.
     * - `-1L`   — seek failed (exception caught, unsupported whence, or handle not found).
     *
     * Native maps: `-1L` → `AVERROR(EIO)`; otherwise the returned position.
     *
     * **Positional truth on range-unsupported servers:** returning `offset` is
     * honest even when the server ignored the Range header (HTTP 200 fallback) —
     * [NetworkInputStream.seek] itself discards the fallback body's pre-offset
     * bytes before returning, so on ANY normal `seek` return the next
     * [streamHandleRead] delivers the byte at `offset`. This method never needs
     * to discard, and FFmpeg's byte bookkeeping never desyncs. A [close][NetworkInputStream.close]
     * that lands mid-discard surfaces as [java.io.IOException] out of `seek`,
     * caught below → `-1L` (FFmpeg refuses the seek instead of reading from a
     * lied-about position).
     *
     * Note: `AVSEEK_SIZE` (whence == 65536) is handled in the C++ [http_seek]
     * callback before this method is called — it returns `AVERROR(EIO)` immediately
     * without invoking Kotlin, so FFmpeg is never told the size.
     */
    @JvmStatic
    fun streamHandleSeek(handle: Long, offset: Long, whence: Int): Long {
        return try {
            val stream = registry?.lookup(handle)
                ?: return -1L  // handle not found
            when (whence) {
                0 /* SEEK_SET */ -> {
                    stream.seek(offset)
                    offset  // seek() throws on failure; success means position is offset
                }
                else -> {
                    // SEEK_CUR and SEEK_END are not supported by NetworkInputStream.
                    // Return error sentinel so FFmpeg knows to fall back to sequential read.
                    Log.w(TAG, "streamHandleSeek($handle): unsupported whence=$whence")
                    -1L
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "streamHandleSeek($handle): caught ${t.javaClass.simpleName}: ${t.message}")
            -1L
        }
    }

    /**
     * Strict seek of the [NetworkInputStream] identified by [handle] to the absolute
     * byte [offset] ([NetworkInputStream.seekStrict]):
     * [streamHandleSeek] with `SEEK_SET`, except that an HTTP 200 at a non-zero offset
     * is refused and the stream keeps its body and position.
     *
     * Called from native via `CallStaticLongMethod`, only by the FFmpeg wrapper for its
     * own repositions while it opens an Ogg stream.
     *
     * **Return codes:**
     * - `>= 0L` — [offset]; the next [streamHandleRead] delivers the byte at [offset].
     * - `-1L`   — refused or failed (exception caught, or handle not found). The
     *   stream's position is then read back with [streamHandleTell].
     */
    @JvmStatic
    fun streamHandleSeekStrict(handle: Long, offset: Long): Long {
        return try {
            val stream = registry?.lookup(handle)
                ?: return -1L  // handle not found
            stream.seekStrict(offset)
            offset  // seekStrict() throws on failure or refusal
        } catch (t: Throwable) {
            Log.w(TAG, "streamHandleSeekStrict($handle): caught ${t.javaClass.simpleName}: ${t.message}")
            -1L
        }
    }

    /**
     * Return the byte position of the *next* [NetworkInputStream.read] for the
     * stream identified by [handle] — libFLAC's tell-callback contract exactly.
     *
     * Called from native via `CallStaticLongMethod` (libFLAC `init_stream`'s
     * tell callback, on whatever thread is running the decode loop). Also called by the
     * FFmpeg wrapper: during the open of an Ogg stream, and in
     * play on a chained Ogg stream at every read of a link's byte window, which then
     * repositions with [streamHandleSeek] when the stream does not stand where it reads.
     *
     * **Return codes:**
     * - `>= 0L` — the true next-read byte offset ([NetworkInputStream.currentPosition]).
     * - `-1L`   — handle not found, or an exception was caught.
     *
     * Native maps: `-1L` → `FLAC__STREAM_DECODER_TELL_STATUS_ERROR`; otherwise
     * `FLAC__STREAM_DECODER_TELL_STATUS_OK` with the returned value.
     */
    @JvmStatic
    fun streamHandleTell(handle: Long): Long {
        return try {
            registry?.lookup(handle)?.currentPosition ?: -1L
        } catch (t: Throwable) {
            Log.w(TAG, "streamHandleTell($handle): caught ${t.javaClass.simpleName}: ${t.message}")
            -1L
        }
    }

    /**
     * Return the total length in bytes of the stream identified by [handle], or
     * `-1L` when unknown (chunked transfer, or the server omitted
     * `Content-Length`) — libFLAC's length-callback contract exactly.
     *
     * Called from native via `CallStaticLongMethod`.
     *
     * **Return codes:**
     * - `>= 0L` — true total stream length ([NetworkInputStream.contentLength]).
     * - `-1L`   — length genuinely unknown, handle not found, or an exception
     *   was caught. All three collapse to the same honest signal: "no length
     *   to report" — never a guessed value.
     *
     * Native maps: `-1L` → `FLAC__STREAM_DECODER_LENGTH_STATUS_UNSUPPORTED`;
     * otherwise `FLAC__STREAM_DECODER_LENGTH_STATUS_OK` with the returned value.
     */
    @JvmStatic
    fun streamHandleLength(handle: Long): Long {
        return try {
            registry?.lookup(handle)?.contentLength ?: -1L
        } catch (t: Throwable) {
            Log.w(TAG, "streamHandleLength($handle): caught ${t.javaClass.simpleName}: ${t.message}")
            -1L
        }
    }

    /**
     * Whether the stream identified by [handle] has reached end-of-stream —
     * libFLAC's eof-callback contract.
     *
     * Called from native via `CallStaticBooleanMethod`. See
     * [NetworkInputStream.atEndOfStream]: EOF is **read-driven, not size-driven**, and this bridge
     * method does not add or alter that judgment, it delegates unchanged.
     *
     * **Return codes — the deferral contract:**
     * - The stream's own [NetworkInputStream.atEndOfStream] — always `false`
     *   at this layer (see its own KDoc); EOF is never asserted here.
     * - `false` — handle not found, or an exception was caught. `false` is
     *   deliberately the safe value on EVERY error/miss path: `true` is the
     *   ONE value libFLAC's `read_callback_` (`stream_decoder.c`) treats as
     *   consequential — it checks this callback BEFORE attempting a read and
     *   short-circuits straight to `END_OF_STREAM` on `true`, skipping the
     *   read entirely. A fabricated `true` here (on a registry miss, or a
     *   caught [Throwable]) would therefore truncate audio, exactly as a lied
     *   `Content-Length` would. This is the ONE callback among
     *   this bridge's five where "error" and "the most consequential
     *   legitimate value" must NOT collapse onto the same sentinel — the four
     *   siblings map an error/miss to a hard-error sentinel distinct from
     *   their success range ([streamHandleRead] `-2`, [streamHandleSeek]/
     *   [streamHandleTell]/[streamHandleLength] `-1L`); `eof` has no such
     *   distinct sentinel available in its `Boolean` return type, so it defers
     *   instead — `false` means "not proven EOF, keep reading", and the read
     *   callback's own `-1`/`-2` sentinels remain the sole authority on
     *   whether the stream has actually ended.
     *
     * Native passes the returned [FLAC__bool][Boolean] straight through as
     * libFLAC's eof callback result.
     */
    @JvmStatic
    fun streamHandleEof(handle: Long): Boolean {
        return try {
            registry?.lookup(handle)?.atEndOfStream ?: false
        } catch (t: Throwable) {
            Log.w(TAG, "streamHandleEof($handle): caught ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }
}
