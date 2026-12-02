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

package com.voxmachinaaudio.player.audio.tagworker

import android.util.Log

/**
 * JNI bridge to the vendored taglib library (tag read/write). Vendoring/re-pin record:
 * `app/src/main/cpp/third_party/taglib/VENDORING.md`.
 *
 * Library: `voxmachina_taglib` — its OWN dynamically-linked shared library, separate from the main
 * transport `.so` (mirrors [com.voxmachinaaudio.player.audio.fingerprint.ChromaprintNativeBridge]'s
 * identical posture) — required by the per-library relink-offer rule.
 *
 * **Scope** (see `app/src/main/cpp/taglib/taglib_native_bridge.cpp`'s design note for the full
 * account): this is the in-process, fd-based native library + bridge ONLY. The `:tagworker` process
 * isolation, the two-round-trip capture-then-write orchestration, the crash-atomic swap, the
 * write-lock, and the post-write re-read/re-key live outside this bridge. [captureCompleteTag] and
 * [writeTag] below are called DIRECTLY, in-process, by whatever harness exercises them (round-trip
 * fidelity tests).
 *
 * fd ownership (`Doctrine/jni_fd_ownership_charter.md` jni.fd1-4): **the caller MUST detach the fd
 * from any owning wrapper (e.g. `ParcelFileDescriptor.detachFd()`) before calling either method
 * below.** Ownership transfers to native code at the moment the JNI call is entered; native closes
 * the fd on every return path (success or failure) via the underlying `TagLib::FileStream`. The
 * caller MUST NOT read, write, close, or dup the fd after calling — not even on a reported failure.
 * This mirrors [ChromaprintNativeBridge]'s handle-ownership discipline, adapted for fd ownership
 * instead of an opaque handle.
 */
object TaglibNativeBridge {
    private const val LIB_NAME = "voxmachina_taglib"
    private const val TAG = "TaglibNativeBridge"

    @Volatile
    private var loadAttempted = false

    @Volatile
    private var loaded = false

    private fun ensureLoaded(): Boolean {
        if (loadAttempted) return loaded
        synchronized(this) {
            if (loadAttempted) return loaded
            loaded = runCatching {
                System.loadLibrary(LIB_NAME)
                true
            }.getOrElse { throwable ->
                Log.e(TAG, "native-lib-load-failed-permanently", throwable)
                false
            }
            loadAttempted = true
            return loaded
        }
    }

    /**
     * Bridge-side pre-entry reclaim (`jni_fd_ownership_charter.md` jni.fd3):
     * closes a detached [fd] ONLY for the narrow case where native code
     * provably never executed (native lib failed to load, or the specific
     * native symbol could not be resolved) — the sole exception to "native
     * owns and closes the fd from entry." Never call this after a
     * [nativeCaptureCompleteTag]/[nativeWriteTag] invocation has actually
     * been reached; that would be a double-close hazard (jni.fd2 already
     * covers every return path past entry). Mirrors
     * [com.voxmachinaaudio.player.audio.decode.FfmpegNativeBridge]'s
     * identical `adoptFd(fd).close()` reclaim idiom.
     */
    private fun reclaimFd(fd: Int) {
        runCatching { android.os.ParcelFileDescriptor.adoptFd(fd).close() }
            .onFailure { Log.e(TAG, "pre-entry fd reclaim failed for fd $fd", it) }
    }

    /**
     * Captures the file open on [fd]'s COMPLETE tag block — every
     * frame/field (beyond taglib's simplified PropertyMap) and every
     * embedded picture — into an opaque, versioned blob suitable
     * for durable storage (the backup) and for a later [writeTag] call.
     *
     * fd ownership (jni.fd1-4): [fd] MUST be a detached file descriptor
     * (see class doc). Once this function is called, the caller MUST NOT
     * touch [fd] again on ANY path — including when this function returns
     * `null`. Returns `null` on any failure (unopenable fd, unrecognized/
     * fenced format, parse failure) — a `null` result means NO
     * BACKUP, and the caller must
     * treat that as "write forbidden."
     */
    fun captureCompleteTag(fd: Int): ByteArray? {
        if (!ensureLoaded()) {
            reclaimFd(fd)  // native never entered — jni.fd3 pre-entry reclaim
            return null
        }
        return try {
            nativeCaptureCompleteTag(fd)
        } catch (t: UnsatisfiedLinkError) {
            // The native symbol itself could not be resolved: no native
            // statement executed, so fd was never closed native-side —
            // this is the sole other pre-entry-failure shape (jni.fd3).
            Log.e(TAG, "native symbol resolution failed for captureCompleteTag(fd=$fd)", t)
            reclaimFd(fd)
            null
        } catch (t: Throwable) {
            // Any other throwable means native code WAS entered — per
            // jni.fd1/jni.fd2 it has already closed fd on its own return
            // path (including any exception it threw deliberately). Do
            // NOT touch fd here; that would be a double-close hazard.
            Log.e(TAG, "native call failed for captureCompleteTag(fd=$fd): ${t.message}", t)
            null
        }
    }

    /**
     * Writes a previously-[captureCompleteTag]-produced [blob] to the file
     * open on [fd], then saves. Returns `true` only if the file parsed, the
     * blob parsed, every captured frame/field/picture applied, AND the
     * underlying `TagLib::File::save()` reported success.
     *
     * fd ownership: identical contract and reclaim discipline as
     * [captureCompleteTag] above.
     */
    fun writeTag(fd: Int, blob: ByteArray): Boolean {
        if (!ensureLoaded()) {
            reclaimFd(fd)
            return false
        }
        return try {
            nativeWriteTag(fd, blob)
        } catch (t: UnsatisfiedLinkError) {
            Log.e(TAG, "native symbol resolution failed for writeTag(fd=$fd)", t)
            reclaimFd(fd)
            false
        } catch (t: Throwable) {
            Log.e(TAG, "native call failed for writeTag(fd=$fd): ${t.message}", t)
            false
        }
    }

    /**
     * Merges [currentBlob] and [backupBlob] — both previously produced by
     * [captureCompleteTag], both against the SAME file — into one merged
     * blob restoring only [fieldCodes]' fields from the backup (field-level revert).
     * See
     * `taglib_native_bridge.h`'s `MergeTagBlobs` doc for the full contract
     * and the field-code table. [fieldCodes] are the stable ints
     * [com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertCodes]
     * maps [com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField]
     * onto — that Kotlin object is the single source of truth for the
     * mapping; this function only carries the ints through.
     *
     * **No fd — pure in-memory blob transform.** Unlike [captureCompleteTag]/
     * [writeTag], neither input carries fd-ownership semantics; there is
     * nothing to reclaim on a pre-entry native-load failure beyond simply
     * returning `null`.
     *
     * Returns `null` on any failure: native lib/symbol unavailable, a
     * malformed/truncated blob on either side, or a `TagKind` mismatch
     * between [currentBlob] and [backupBlob] (a cross-format merge is
     * refused, never guessed).
     */
    fun mergeTagBlobs(currentBlob: ByteArray, backupBlob: ByteArray, fieldCodes: IntArray): ByteArray? {
        if (!ensureLoaded()) return null
        return try {
            nativeMergeTagBlobs(currentBlob, backupBlob, fieldCodes)
        } catch (t: UnsatisfiedLinkError) {
            Log.e(TAG, "native symbol resolution failed for mergeTagBlobs", t)
            null
        } catch (t: Throwable) {
            Log.e(TAG, "native call failed for mergeTagBlobs: ${t.message}", t)
            null
        }
    }

    /**
     * Synthesizes a MINIMAL, VALID [mergeTagBlobs]-consumable "donor" blob
     * carrying the given `[fieldCodes[i]], [values[i]]` TEXT-field pairs.
     * See
     * `taglib_native_bridge.h`'s `SynthesizeDonorBlob` doc for the full
     * contract (why a MINIMAL blob is already the exactly-correct
     * [mergeTagBlobs] input, the ID3v2 frame-header-version reasoning, the
     * DISC/TRACK IntPair encoding, the AW-N1 ART handling) and
     * [com.voxmachinaaudio.player.data.enrichment.review.EnrichmentApplyEncoder]'s
     * own KDoc.
     *
     * [tagKind] is the [TaglibTagKind] wire constant for the TARGET file's
     * format — the caller must know this (the file's own `mimeType`); an
     * `ID3v2`-kind donor merged against a Xiph-kind current blob is refused
     * cleanly by [mergeTagBlobs]'s own `TagKind` mismatch check, never
     * guessed. [fieldCodes] are [com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertCodes]
     * ints; [values] is the SAME length, UTF-8-encoded (see the `byte[][]`
     * rationale on the native JNI entry point's own comment — NOT `String[]`,
     * deliberately, to sidestep JNI's non-UTF-8 "modified UTF-8" string
     * marshalling for a caller-supplied display string).
     *
     * **ART.** [fieldCodes] MAY contain
     * [com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertCodes.codeOf]'s
     * code 7 — with a corresponding (but IGNORED) entry in [values], kept
     * only to preserve the `fieldCodes.size() == values.size()` invariant.
     * When it does, [artBytes]/[artMime] MUST both be non-empty (the raw
     * fetched/cached image bytes and its MIME type, e.g. `"image/jpeg"`) or
     * the WHOLE call is refused — the native primitive never silently
     * downgrades "ART selected" to "no picture written." When ART is NOT
     * in [fieldCodes], [artBytes]/[artMime] are ignored entirely (default
     * empty arrays cover the ordinary TEXT-only call shape).
     * **This function does not itself decide whether to
     * request ART**; the caller supplies the fetched art bytes (see [EnrichmentApplyEncoder]'s own KDoc).
     *
     * **No fd, no `:tagworker` dispatch — called DIRECTLY, in-process.**
     * Unlike [captureCompleteTag]/[writeTag]/[mergeTagBlobs] (which either
     * touch a live file or a blob captured FROM one, and so run inside the
     * `:tagworker` process), this is PURE
     * CONSTRUCTION from caller-TRUSTED values — the enrichment pipeline's
     * own already-fetched strings and image bytes, never bytes that
     * crossed a process boundary from a component parsing an untrusted
     * file. There is nothing here for `:tagworker`'s crash-isolation to
     * buy; the synthesized donor blob this produces THEN crosses into the
     * SEALED `:tagworker` merge/write path exactly like any other
     * `backupBlob` — that leg's process isolation is entirely unaffected
     * by this call having run in-process.
     *
     * Returns `null` on any failure: native lib/symbol unavailable, a
     * `fieldCodes`/`values` length mismatch, an unrecognized `tagKind`, an
     * unrecognized field code for the given `tagKind`, a non-numeric
     * DISC/TRACK value, or ART selected with empty `artBytes`/`artMime`.
     */
    fun synthesizeDonorBlob(
        tagKind: Int,
        fieldCodes: IntArray,
        values: Array<ByteArray>,
        artBytes: ByteArray = EMPTY_BYTES,
        artMime: ByteArray = EMPTY_BYTES,
    ): ByteArray? {
        if (!ensureLoaded()) return null
        return try {
            nativeSynthesizeDonorBlob(tagKind, fieldCodes, values, artBytes, artMime)
        } catch (t: UnsatisfiedLinkError) {
            Log.e(TAG, "native symbol resolution failed for synthesizeDonorBlob", t)
            null
        } catch (t: Throwable) {
            Log.e(TAG, "native call failed for synthesizeDonorBlob: ${t.message}", t)
            null
        }
    }

    /** One picture to embed via [synthesizeDonorBlobWithPictures].
     *  [typeCode] MUST be [ART_TYPE_FRONT_COVER] or
     *  [ART_TYPE_BACK_COVER] (native `ValidateArtEntries`,
     *  `taglib_native_bridge.cpp:2360` — any other value refuses the WHOLE
     *  call); [description] is an INDEPENDENT wire field from [typeCode]
     *  (never derived from it). */
    data class ArtPicture(val typeCode: Int, val mimeType: String, val description: String, val bytes: ByteArray) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ArtPicture) return false
            return typeCode == other.typeCode && mimeType == other.mimeType &&
                description == other.description && bytes.contentEquals(other.bytes)
        }
        override fun hashCode(): Int {
            var result = typeCode
            result = 31 * result + mimeType.hashCode()
            result = 31 * result + description.hashCode()
            result = 31 * result + bytes.contentHashCode()
            return result
        }
    }

    /**
     * N-picture sibling of [synthesizeDonorBlob].
     * Embeds
     * every entry of [pictures], IN ORDER, as the donor's whole picture
     * section — **[pictures]`[0]` MUST be the front cover**
     * ([ART_TYPE_FRONT_COVER]); the native primitive refuses the WHOLE call
     * otherwise (`taglib_native_bridge.cpp:~2439`, MP4's positional
     * front[0]/back[1] convention). Unlike [synthesizeDonorBlob]'s
     * single scalar `artBytes`/`artMime`, this marshals FOUR parallel arrays
     * (type codes, mimes, descriptions, bytes) — see
     * `taglib_native_bridge.cpp`'s `nativeSynthesizeDonorBlobWithPictures`
     * doc comment (`:2827-2845`) for the exact wire shape this mirrors.
     *
     * An EMPTY [pictures] list omits [com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertCodes]
     * code 7 (ART) handling identically to [synthesizeDonorBlob]'s own empty-
     * art-arrays default — callers that never request ART simply never call
     * this function (they call [synthesizeDonorBlob] with its default empty
     * art, or omit ART from [fieldCodes] altogether).
     *
     * Returns `null` on any failure: native lib/symbol unavailable, a
     * `fieldCodes`/`values` length mismatch, an unrecognized `tagKind`, an
     * unrecognized field code, a non-numeric DISC/TRACK value, ART selected
     * with an empty [pictures] list, an invalid `typeCode` (neither 3 nor 4),
     * or [pictures]`[0]` not being the front cover.
     */
    fun synthesizeDonorBlobWithPictures(
        tagKind: Int,
        fieldCodes: IntArray,
        values: Array<ByteArray>,
        pictures: List<ArtPicture>,
    ): ByteArray? {
        if (!ensureLoaded()) return null
        return try {
            nativeSynthesizeDonorBlobWithPictures(
                tagKind,
                fieldCodes,
                values,
                IntArray(pictures.size) { pictures[it].typeCode },
                Array(pictures.size) { pictures[it].mimeType.toByteArray(Charsets.UTF_8) },
                Array(pictures.size) { pictures[it].description.toByteArray(Charsets.UTF_8) },
                Array(pictures.size) { pictures[it].bytes },
            )
        } catch (t: UnsatisfiedLinkError) {
            Log.e(TAG, "native symbol resolution failed for synthesizeDonorBlobWithPictures", t)
            null
        } catch (t: Throwable) {
            Log.e(TAG, "native call failed for synthesizeDonorBlobWithPictures: ${t.message}", t)
            null
        }
    }

    /**
     * The carrier-decision primitive: the carrier is per FILE.
     *
     * Inspects an ALREADY-CAPTURED [captureCompleteTag] [blob] — the SAME
     * blob a caller already holds before every write (the backup
     * capture) — and reports whether the file it was captured from carries
     * at least one embedded picture. **This is the "byproduct of the
     * capture" signal, not a second probe of the file:** no fd is taken, no
     * file is reopened, no `TagLib::File` is constructed — this is a pure,
     * bounds-checked, in-memory walk of bytes the caller already produced
     * (native `voxtaglib::BlobHasEmbeddedPicture` reuses the exact
     * structural blob readers [mergeTagBlobs] relies on internally; see that
     * native function's own doc in `taglib_native_bridge.h` for the
     * per-`TagKind` walk).
     *
     * **No fd, no failure sentinel distinct from "false."** A malformed
     * blob (a shape that should never occur for a blob THIS process just
     * captured a moment earlier) and a genuine "no embedded picture" both
     * resolve to `false` — safe by construction: the accept-path
     * caller reading `false` here routes to the SIDECAR carrier, never
     * mutates a file's tag to inject a picture it cannot confirm the file
     * already carries. The reverse mistake (a real picture read as absent)
     * would, at worst, write a redundant `folder.jpg` sidecar alongside an
     * already-art-carrying file — never data loss, never a wrong write to
     * the tag itself.
     */
    fun blobHasEmbeddedPicture(blob: ByteArray): Boolean {
        if (!ensureLoaded()) return false
        return try {
            nativeBlobHasEmbeddedPicture(blob)
        } catch (t: UnsatisfiedLinkError) {
            Log.e(TAG, "native symbol resolution failed for blobHasEmbeddedPicture", t)
            false
        } catch (t: Throwable) {
            Log.e(TAG, "native call failed for blobHasEmbeddedPicture: ${t.message}", t)
            false
        }
    }

    /** One embedded picture recovered by [extractFirstEmbeddedPicture]. */
    data class ExtractedPicture(val mimeType: String, val data: ByteArray) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ExtractedPicture) return false
            return mimeType == other.mimeType && data.contentEquals(other.data)
        }
        override fun hashCode(): Int = 31 * mimeType.hashCode() + data.contentHashCode()
    }

    /**
     * Art-write readback witness.
     * Extracts the FIRST embedded picture's raw bytes +
     * MIME type from an ALREADY-CAPTURED [captureCompleteTag] [blob] — called
     * against a blob captured from the JUST-WRITTEN (post-swap) file, so the
     * caller can decode-bounds-compare its dimensions against the fetched
     * original's ([EnrichmentField.ART]'s full-res bytes).
     *
     * Returns `null` if the blob carries no embedded picture (or is malformed
     * — a shape that should never occur for a blob this process just
     * captured, same posture as [blobHasEmbeddedPicture]'s own conflation).
     *
     * **Wire unpack.** [nativeExtractFirstEmbeddedPicture] packs its two
     * native `std::string` outputs into ONE `byte[]` as
     * `[u32 LE mimeLen][mime bytes][remaining bytes = picture data]` — the
     * exact same length-prefixed-blob shape this bridge's OWN native
     * `ByteWriter::PutBlob` uses everywhere else, so this is a trivial,
     * hand-rolled unpack rather than a second serialization mechanism.
     */
    fun extractFirstEmbeddedPicture(blob: ByteArray): ExtractedPicture? {
        if (!ensureLoaded()) return null
        val packed = try {
            nativeExtractFirstEmbeddedPicture(blob)
        } catch (t: UnsatisfiedLinkError) {
            Log.e(TAG, "native symbol resolution failed for extractFirstEmbeddedPicture", t)
            null
        } catch (t: Throwable) {
            Log.e(TAG, "native call failed for extractFirstEmbeddedPicture: ${t.message}", t)
            null
        } ?: return null
        return unpackMimeAndData(packed)
    }

    private fun unpackMimeAndData(packed: ByteArray): ExtractedPicture? {
        if (packed.size < 4) return null
        val mimeLen = (packed[0].toInt() and 0xFF) or
            ((packed[1].toInt() and 0xFF) shl 8) or
            ((packed[2].toInt() and 0xFF) shl 16) or
            ((packed[3].toInt() and 0xFF) shl 24)
        if (mimeLen < 0 || 4 + mimeLen > packed.size) return null
        val mime = String(packed, 4, mimeLen, Charsets.UTF_8)
        val data = packed.copyOfRange(4 + mimeLen, packed.size)
        return ExtractedPicture(mime, data)
    }

    private val EMPTY_BYTES = ByteArray(0)

    @JvmStatic
    private external fun nativeCaptureCompleteTag(fd: Int): ByteArray?

    @JvmStatic
    private external fun nativeWriteTag(fd: Int, blob: ByteArray): Boolean

    @JvmStatic
    private external fun nativeMergeTagBlobs(
        currentBlob: ByteArray,
        backupBlob: ByteArray,
        fieldCodes: IntArray,
    ): ByteArray?

    @JvmStatic
    private external fun nativeSynthesizeDonorBlob(
        tagKind: Int,
        fieldCodes: IntArray,
        values: Array<ByteArray>,
        artBytes: ByteArray,
        artMime: ByteArray,
    ): ByteArray?

    @JvmStatic
    private external fun nativeBlobHasEmbeddedPicture(blob: ByteArray): Boolean

    @JvmStatic
    private external fun nativeExtractFirstEmbeddedPicture(blob: ByteArray): ByteArray?

    /** Matches `taglib_native_bridge.cpp:2847`'s exact JNI-mangled entry
     *  point and parameter shape (four parallel art arrays), per that native
     *  function's own doc comment naming this the required Kotlin binding. */
    @JvmStatic
    private external fun nativeSynthesizeDonorBlobWithPictures(
        tagKind: Int,
        fieldCodes: IntArray,
        values: Array<ByteArray>,
        artTypeCodes: IntArray,
        artMimes: Array<ByteArray>,
        artDescriptions: Array<ByteArray>,
        artBytesList: Array<ByteArray>,
    ): ByteArray?

    /** ID3v2 `AttachedPictureFrame::Type` wire values (TagLib's own picture-
     *  type numbering) — the only two [ArtPicture.typeCode] values the native
     *  `ValidateArtEntries` accepts (`taglib_native_bridge.cpp:2353-2354`). */
    const val ART_TYPE_FRONT_COVER = 3
    const val ART_TYPE_BACK_COVER = 4
}
