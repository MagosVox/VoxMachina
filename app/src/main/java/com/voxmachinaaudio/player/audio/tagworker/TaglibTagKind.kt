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

/**
 * `mimeType` -> native `TagKind` wire-code mapping.
 *
 * **Single source of truth for the stable int codes
 * `taglib_native_bridge.cpp`'s `TagKind` enum expects** (`kId3v2Frames=0
 * kXiphFields=1 kMp4Items=2 kApeItems=3`, per that file's own blob-format
 * doc comment). Hand-kept in exact lockstep with that native enum — the
 * SAME private, no-codegen JNI-contract discipline
 * [com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertCodes]
 * already carries for its own field-code table (see that object's class
 * KDoc for the identical "why" this mirrors).
 *
 * **No existing Kotlin-side mime->format mapping to reuse.** The native
 * capture/write/merge path (`CaptureCompleteTag`/`WriteTag`) never derives
 * `TagKind` from a MIME string at all — it `dynamic_cast`s against the
 * REAL, already-opened `TagLib::File*` (RTTI on the concrete file class),
 * which has no Kotlin-side equivalent to call into ahead of opening a
 * file. [EnrichmentApplyEncoder.Real] needs a `TagKind` BEFORE any file is
 * opened (it is synthesizing a donor blob from plain values, not reading
 * one), so this is a genuinely new, small mapping — not a duplicate of one
 * that already existed.
 *
 * **Fail-closed on anything not confidently mapped.** [forMimeType]
 * returns `null` for an unrecognized MIME or one this table is not
 * confident maps onto a taglib `File` subclass that actually accepts a
 * `TagKind`-shaped blob (see the `audio/aac` exclusion note below) —
 * [EnrichmentApplyEncoder.Real] treats `null` as "cannot encode," never
 * guesses a `TagKind` and lets the REAL mismatch-refusal further downstream
 * ([TaglibNativeBridge.mergeTagBlobs]'s own `TagKind` check, or
 * `WriteTag`'s own "blob kind vs actual file class" check) catch a wrong
 * guess after the fact — refusing HERE is strictly safer and cheaper.
 */
object TaglibTagKind {
    /** MUST match `taglib_native_bridge.cpp`'s `TagKind::kId3v2Frames`. */
    const val ID3V2_FRAMES: Int = 0

    /** MUST match `taglib_native_bridge.cpp`'s `TagKind::kXiphFields`. */
    const val XIPH_FIELDS: Int = 1

    /** MUST match `taglib_native_bridge.cpp`'s `TagKind::kMp4Items`. */
    const val MP4_ITEMS: Int = 2

    /** MUST match `taglib_native_bridge.cpp`'s `TagKind::kApeItems`. */
    const val APE_ITEMS: Int = 3

    /**
     * Resolves [mimeType] (case-insensitive) to a [TaglibTagKind] wire
     * constant, mirroring `CaptureCompleteTag`'s own `dynamic_cast`
     * dispatch table (MPEG->ID3v2, FLAC/Ogg-Vorbis/Opus/Speex->Xiph,
     * MP4->Mp4Items, WavPack/APE->ApeItems; Musepack, though its tags are
     * APE items, is left unmapped, below) — the same MIME
     * strings this engine's own scanners/classifiers already recognize for
     * these formats (see [com.voxmachinaaudio.player.common.CodecClassification],
     * [com.voxmachinaaudio.player.data.FilesystemScanPolicy]).
     *
     * **`audio/aac` is deliberately NOT mapped to [MP4_ITEMS].** A bare
     * ADTS elementary-stream `.aac` file is not an MP4/M4A BOX-format
     * container — taglib has no `TagKind::kMp4Items`-shaped `File`
     * subclass for it — so mapping this MIME would risk a confident-looking
     * but WRONG `TagKind` for that cohort. Left unmapped ([null]) rather
     * than guessed; `"audio/mp4"`/`"audio/x-m4a"`/`"audio/mp4a-latm"` (the
     * genuine M4A container MIMEs) ARE mapped.
     *
     * **Musepack (`audio/x-musepack`, `audio/musepack`) is NOT mapped,**
     * though its tags are APE items: our TagLib file picker
     * (`third_party/taglib/kyant_wrapper/fileref_ext.cpp`) has no Musepack
     * arm, so a write could never read the file's tags. Left unmapped ([null]),
     * a Musepack row fails closed here, as TTA and TAK do.
     *
     * DSD/WAV/AIFF MIMEs are absent from this table entirely. Write-back
     * refuses those formats by policy; the reason is given at
     * [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator]'s
     * `FENCED_WRITE_MIME_TYPES`.
     */
    fun forMimeType(mimeType: String): Int? = KIND_BY_MIME_TYPE[mimeType.lowercase()]

    /**
     * Every MIME [forMimeType] maps (lowercase keys) and the [TaglibTagKind]
     * wire constant it maps to.
     *
     * **Mapping a MIME here admits it to fingerprinting.** A row is a
     * fingerprint candidate only if its MIME is a key of this map and not
     * one of the fidelity-policy formats write-back refuses
     * ([com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator.isFingerprintableFormat]);
     * nothing else admits one. [com.voxmachinaaudio.player.data.enrichment.WRITABLE_FORMAT_FENCE_SQL]
     * restates the admitted keys in SQL once (shared by the fingerprint and Discogs
     * queries), so a key added or removed here must be added or removed there too.
     */
    val KIND_BY_MIME_TYPE: Map<String, Int> = mapOf(
        "audio/mpeg" to ID3V2_FRAMES,
        "audio/mp3" to ID3V2_FRAMES,
        "audio/flac" to XIPH_FIELDS,
        "audio/x-flac" to XIPH_FIELDS,
        "audio/ogg" to XIPH_FIELDS,
        "audio/vorbis" to XIPH_FIELDS,
        "audio/opus" to XIPH_FIELDS,
        "audio/speex" to XIPH_FIELDS,
        "audio/x-speex" to XIPH_FIELDS,
        "audio/mp4" to MP4_ITEMS,
        "audio/x-m4a" to MP4_ITEMS,
        "audio/mp4a-latm" to MP4_ITEMS,
        "audio/x-wavpack" to APE_ITEMS,
        "audio/wavpack" to APE_ITEMS,
        "audio/x-ape" to APE_ITEMS,
        "audio/ape" to APE_ITEMS,
    )
}
