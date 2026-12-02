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
 * Abstraction over the destination of a [NetworkDownloadStream] write.
 *
 * Two known implementations:
 * - [FileDownloadSink] — direct java.io.File writes (used for tests and
 *   any future plain-file callers).
 * - `MediaStoreDownloadSink` — backed by a MediaStore
 *   Uri inserted with `IS_PENDING=1`; [openForWrite] opens append-mode
 *   on the ContentResolver Uri; [currentByteCount] derives from the
 *   ParcelFileDescriptor.statSize.
 *
 * **Contract:**
 * - [openForWrite] is called once per download (or once per resume)
 *   and returns a fresh [java.io.OutputStream]. Caller owns close.
 * - [currentByteCount] returns the number of bytes already written.
 *   For new downloads, returns `0L`. For resumes, returns the partial size.
 * - [commit] is called on successful download completion. May flip
 *   `IS_PENDING=0` on the MediaStore implementation; no-op for plain File.
 * - [abandon] is called when the partial bytes should be discarded
 *   (e.g. server returned 200 on a Range request, or download abandoned).
 *   May delete the underlying File or MediaStore entry.
 *
 * Implementations are **not** thread-safe. The coordinator serialises
 * downloads on a max-requests-per-host=1 dispatcher, so writes
 * to a given sink are sequential by design.
 *
 * The sink abstraction keeps [NetworkDownloadStream] independent of where the bytes land:
 * MediaStore-backed shared external storage (visible to file managers,
 * survives Vox uninstall) plugs in without touching it.
 */
interface DownloadSink {
    /**
     * Opens a fresh [java.io.OutputStream] for writing downloaded bytes.
     *
     * @param rangeStart Byte offset at which writing begins. `0` means a fresh download
     *   (truncate-on-open or new entry); positive values mean a resume (append mode).
     */
    fun openForWrite(rangeStart: Long): java.io.OutputStream

    /**
     * Returns the number of bytes already present in the sink.
     *
     * For a fresh sink, returns `0L`. For a partial download that was interrupted
     * and is being resumed, returns the on-disk byte count. Used as the [rangeStart]
     * for the next [NetworkDownloadStream.open] call.
     */
    fun currentByteCount(): Long

    /**
     * Called when the download completes successfully.
     *
     * For [FileDownloadSink], this is a no-op — the bytes on disk are the artifact.
     * For `MediaStoreDownloadSink`, this flips `IS_PENDING=0` to make the file
     * visible to standard file managers and the MediaStore scanner.
     */
    fun commit()

    /**
     * Called when the partial bytes should be discarded.
     *
     * Triggered when the download is abandoned (e.g. server returned 200 on a
     * Range-resume request, or the user cancelled). For [FileDownloadSink], deletes
     * the underlying file. For `MediaStoreDownloadSink`, deletes via
     * `ContentResolver.delete(uri, ...)`.
     */
    fun abandon()
}

/**
 * A [DownloadSink] backed by a plain [java.io.File].
 *
 * Used by tests and any future caller that wants raw-file semantics. Production
 * downloads use `MediaStoreDownloadSink` to write into shared
 * external storage under `Music/Vox Downloads/` where files are visible to standard
 * file managers and survive Vox uninstall.
 *
 * @param file Destination file. The caller is responsible for providing a writable path.
 */
class FileDownloadSink(private val file: java.io.File) : DownloadSink {

    /**
     * Opens a [java.io.FileOutputStream] for writing.
     *
     * When [rangeStart] is `0`, the file is opened in truncate (overwrite) mode.
     * When [rangeStart] > `0`, the file is opened in append mode so resumed bytes
     * are written after the existing partial content.
     */
    override fun openForWrite(rangeStart: Long): java.io.OutputStream {
        val append = rangeStart > 0L
        return java.io.FileOutputStream(file, append)
    }

    /**
     * Returns [java.io.File.length] if the file exists, otherwise `0L`.
     */
    override fun currentByteCount(): Long =
        if (file.exists()) file.length() else 0L

    /**
     * No-op for plain File — the bytes on disk are the artifact. No pending-flag to clear.
     */
    override fun commit() {
        // No-op: plain File has no IS_PENDING flag to flip.
    }

    /**
     * Deletes the underlying file if it exists, discarding any partial bytes.
     */
    override fun abandon() {
        if (file.exists()) file.delete()
    }
}
