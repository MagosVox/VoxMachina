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

package com.voxmachinaaudio.player.data.extractors

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import com.voxmachinaaudio.player.data.FolderCueLookup
import com.voxmachinaaudio.player.data.Id3WalkMode
import com.voxmachinaaudio.player.data.Id3v2Tags
import com.voxmachinaaudio.player.data.MmrResult
import com.voxmachinaaudio.player.data.SourceFidelityProbe
import com.voxmachinaaudio.player.data.db.SongEntity
import java.io.File
import java.io.FileInputStream
import java.nio.channels.FileChannel

/**
 * Immutable bundle of Annalist-owned services threaded through every per-format extractor.
 *
 * All members are nullable so [ExtractorContext] is safe to construct with all-null fields
 * for test paths or contexts that lack a particular service. Null = graceful degradation
 * (honor-or-fallthrough).
 *
 * Doctrine anchor: charter.A1.3
 *
 * [withPfdInput] is NOT a member function here because inline functions cannot be members
 * of data classes in Kotlin. Instead, use the top-level [withPfdInput] inline extension
 * defined in this file, which takes [ExtractorContext] as the receiver.
 *
 * **Thread-safety:** carries no per-file state; safe to share across concurrent extractions.
 *
 * **God-object prevention:** [DsfExtractor] and [DffExtractor] call
 * [com.voxmachinaaudio.player.audio.dsd.DsfContainerParser] and
 * [com.voxmachinaaudio.player.audio.dsd.DffContainerParser] directly. There are no
 * `dsfParse`/`dffParse` lambda fields — the injection existed only for test
 * stubbing, and all snapshot tests use real parser bytes.
 */
data class ExtractorContext(
    /** Android [Context] for content-resolver-backed [PFD] extraction. Null in test paths. */
    val context: Context?,
    /**
     * Fidelity probe (FFmpeg-backed). Null yields degraded extraction (uriFallback) on the
     * standard-format path. DSD and OGG/Opus extractors use this for durationMs only.
     */
    val sourceFidelityProbe: SourceFidelityProbe?,
    /**
     * MMR file-path probe. Returns [MmrResult] or null on failure.
     * Nullable: production wiring injects real MMR; tests inject a stub or null.
     */
    val probeMmr: ((File) -> MmrResult?)?,
    /**
     * MMR URI probe. Returns [MmrResult] or null on failure.
     * Nullable: production wiring injects real MMR; tests inject a stub or null.
     */
    val probeMmrUri: ((Uri) -> MmrResult?)?,
    /**
     * File-path ID3v2 chunk reader. Takes a [File] + byte offset; returns decoded
     * [Id3v2Tags] or null on failure. Used by [DsfExtractor] and [DffExtractor] for
     * the Priority-1 ID3v2-chunk path.
     */
    val readAndDecodeId3v2: ((File, Long) -> Id3v2Tags?)?,
    /**
     * URI-native ID3v2 chunk reader. Same semantics as [readAndDecodeId3v2] but reads
     * via [withPfdInput] (PFD → FileInputStream + FileChannel) for SAF-primary paths.
     */
    val readAndDecodeId3v2Uri: ((Uri, Long) -> Id3v2Tags?)?,
    /**
     * Picks the right [Uri] for [SourceFidelityProbe.probe]: content:// when the
     * MS-seeded entity carries one; file:// otherwise. Used by [extractViaFfmpeg] routing.
     * Nullable: production wiring carries a full implementation; test paths may pass null.
     */
    val probeUriFor: ((SongEntity?, File) -> Uri?)?,
    /**
     * SAF folder-CUE lookup. Given (treeUri, parentDocId, displayName), returns a
     * [FolderCueLookup] (enrichment + rawSidecar pair) from a sidecar `.cue` in the same
     * SAF folder whose FILE directive matches [displayName], or null when no such sidecar
     * exists / no match found. Single cache lookup per cascade-arm path.
     *
     * Null when LSM did not inject a [com.voxmachinaaudio.player.data.FolderCueFinder]
     * (test paths). Threaded into [DffExtractor] / [DsfExtractor] / [WavpackExtractor]
     * Priority-3.5 cascade arms.
     */
    val findFolderCueByUri: ((treeUri: Uri, parentDocId: String, displayName: String) -> FolderCueLookup?)? = null,
    /**
     * How the extractors' direct [Id3v2FrameDecoder] calls walk an ID3v2 tag. The production
     * scan context is [Id3WalkMode.IDENTITY]; the play-time lyric reader
     * ([com.voxmachinaaudio.player.data.MediaAnnalist.extractLyricCandidates]) builds its
     * own context with [Id3WalkMode.LYRIC_READ] so a picture frame's body is skipped before
     * it is copied. The two ID3 reader closures above are built per context with the same mode.
     */
    val id3WalkMode: Id3WalkMode = Id3WalkMode.IDENTITY,
)

/**
 * Open [uri] via [Context.contentResolver] and yield a [FileInputStream] and [FileChannel]
 * for in-block reads. Returns null on [java.io.FileNotFoundException] / [SecurityException]
 * / null context.
 *
 * **In this overload (open-and-own)**, the [ParcelFileDescriptor] is owned by the `use {}`
 * block; callers must not close the stream or channel themselves. See the sibling
 * [withPfdInput(uri, pfd, block)] overload for the
 * borrow-not-own variant where the caller retains close ownership.
 *
 * Third parameter: `pfd.statSize` — returns `-1L` for non-regular FDs / unknown-size SAF.
 * Downstream callers decide whether `-1L` is acceptable (the unknown-size carve-out).
 *
 * **Preserves [inline] modifier**: live evidence of non-local return is at
 * `Mp3Extractor.kt:~263` (`peekApeV2ForBpmAndKey` uses `return@withPfdInput null`;
 * the helper routes through the [withPfdInput(uri, pfd, block)] borrow overload,
 * but the non-local return contract carries through both overloads identically).
 * Lifting onto [ExtractorContext] without `inline` would silently break non-local
 * returns. This top-level inline function preserves the contract.
 */
inline fun <R> ExtractorContext.withPfdInput(
    uri: Uri,
    block: (FileInputStream, FileChannel, Long) -> R,
): R? {
    val ctx = context ?: return null
    return try {
        ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            val fis = FileInputStream(pfd.fileDescriptor)
            val ch = fis.channel
            block(fis, ch, pfd.statSize)
        }
    } catch (_: java.io.FileNotFoundException) {
        null
    } catch (_: SecurityException) {
        null
    }
}

/**
 * Preopened-PFD overload. When the caller has
 * already opened the PFD (e.g. [com.voxmachinaaudio.player.data.MediaAnnalist.buildEntity]
 * threading the precheck-opened PFD through), avoid a second `openFileDescriptor` IPC.
 *
 * ## Ownership — borrow-not-own
 *
 * The **caller** retains close ownership. This overload constructs a
 * `FileInputStream` over [pfd]`.fileDescriptor` but does NOT close [pfd] —
 * the caller's existing try/finally is the single close site.
 *
 * **Block capture is forbidden.** The block parameters (`FileInputStream`,
 * `FileChannel`, statSize) MUST NOT be retained beyond synchronous return.
 * Caller-side `pfd.close()` invalidates the underlying fd; any captured
 * `FileInputStream` or `FileChannel` read after block return will throw.
 * Existing extractor blocks do not capture — the invariant is forward-locked by
 * a source-grep bulk test.
 *
 * ## Null-PFD branch
 *
 * When [pfd] is null, the overload opens-and-owns from [uri] inline — same
 * behavior as the legacy [withPfdInput(uri, block)] overload. The body is
 * inlined directly (NOT a delegate to the legacy overload)
 * to keep single inline-depth at call sites.
 *
 * ## Catch-list duplication is deliberate
 *
 * Both branches carry an identical `FileNotFoundException` / `SecurityException`
 * → null catch list, but the catches mean semantically distinct things:
 *   - **Borrow branch:** catches exceptions thrown by [block] reading the
 *     borrowed FIS (parser code surfacing a FileNotFound mid-read, e.g. when
 *     the underlying fd becomes invalid).
 *   - **Open-and-own branch:** catches exceptions thrown by EITHER
 *     `openFileDescriptor` (the open itself failing) OR [block] reading the
 *     just-opened FIS.
 * Lifting the catch out into a single wrap around the `if` would conflate
 * these and would silently catch `FileInputStream(pfd.fileDescriptor)`
 * construction failures in the borrow branch (which today propagate as
 * borrow-contract violations). Per-branch duplication is the correct shape.
 */
inline fun <R> ExtractorContext.withPfdInput(
    uri: Uri,
    pfd: ParcelFileDescriptor?,
    block: (FileInputStream, FileChannel, Long) -> R,
): R? {
    val ctx = context ?: return null
    return if (pfd != null) {
        // Borrow-not-own: do NOT close pfd; caller's try/finally is the single close site.
        val fis = FileInputStream(pfd.fileDescriptor)
        val ch = fis.channel
        // Defensive guard against vendor providers where `fstat(2)` is unreliable:
        // a failing `statSize` degrades gracefully to -1L rather than to uriFallback.
        val size = try { pfd.statSize } catch (_: Throwable) { -1L }
        try {
            block(fis, ch, size)
        } catch (_: java.io.FileNotFoundException) {
            null
        } catch (_: SecurityException) {
            null
        }
    } else {
        // Open-and-own: inline copy of legacy body — single inline depth at call sites.
        // Inner `openedPfd` name (NOT `p`, NOT shadowing the outer `pfd` param)
        // — readability over brevity.
        try {
            ctx.contentResolver.openFileDescriptor(uri, "r")?.use { openedPfd ->
                val fis = FileInputStream(openedPfd.fileDescriptor)
                val ch = fis.channel
                block(fis, ch, openedPfd.statSize)
            }
        } catch (_: java.io.FileNotFoundException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }
}

private const val TAG = "ExtractorContext"

/**
 * Read-buffer size used when wrapping a borrowed [java.io.FileInputStream] in a
 * [java.io.BufferedInputStream] at the five stream-based metadata-walker call sites
 * (FLAC / OGG / Opus / DSF / DFF). A 16 KB fill covers essentially all FLAC metadata
 * regions in one OS-level read, collapsing ~9–14 per-field reads into a single USB
 * round-trip on the removable-drive SAF ingest path.
 *
 * The buffer lives at the call site, not inside [withPfdInput], because the channel-based
 * extractors (WAV / AIFF / WavPack) read via [java.nio.channels.FileChannel.read] and
 * bypass any buffer placed on [java.io.FileInputStream].
 */
const val STREAM_BUFFER_BYTES: Int = 16 * 1024
