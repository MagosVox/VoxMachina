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

package com.voxmachinaaudio.player.audio.mp3

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.voxmachinaaudio.player.data.ApeV2FrameDecoder
import com.voxmachinaaudio.player.data.ApeV2Tags
import com.voxmachinaaudio.player.data.FidelityProbeResult
import com.voxmachinaaudio.player.data.Id3WalkMode
import com.voxmachinaaudio.player.data.Id3v1FooterDecoder
import com.voxmachinaaudio.player.data.Id3v1Tags
import com.voxmachinaaudio.player.data.Id3v2FrameDecoder
import com.voxmachinaaudio.player.data.Id3v2Tags
import com.voxmachinaaudio.player.data.TrackMetadata
import com.voxmachinaaudio.player.data.extractors.ExtractorContext
import com.voxmachinaaudio.player.data.extractors.FidelityWitness
import com.voxmachinaaudio.player.data.extractors.PictureWitness
import com.voxmachinaaudio.player.data.extractors.TextWitness
import com.voxmachinaaudio.player.data.extractors.WitnessOverlayMerger
import com.voxmachinaaudio.player.data.extractors.toTextWitnessId3v2
import com.voxmachinaaudio.player.data.extractors.withPfdInput
import com.voxmachinaaudio.player.data.scan.SafLocator
import java.io.File
import java.nio.ByteBuffer

/**
 * Born-quartered MP3 metadata extractor.
 *
 * **Cascade order:**
 *  1. **ID3v2** at file head (richest field set, dominant in-the-wild) — invoked via
 *     [Id3v2FrameDecoder.decode] on the pre-read head chunk. MP3 ID3v2 lives at byte 0
 *     of the file; this extractor reads it directly rather than via
 *     [ExtractorContext.readAndDecodeId3v2Uri] (that lambda is offset-directed for
 *     DSF/DFF containers and would be incorrect for MP3).
 *  2. **APEv2** in the file tail (Monkey's Audio / fb2k tooling) — invoked via
 *     [ApeV2FrameDecoder.decodeWalker] (streaming
 *     sliding-window iterator that handles arbitrary item ordering and embedded
 *     cover-art up to 16 MiB; ID3v1 is skipped within the walker's 672 B footer probe).
 *  3. **ID3v1** in the last 128 bytes (legacy floor) — invoked via
 *     [Id3v1FooterDecoder.decode] on a dedicated 128 B slice read separately from
 *     the APEv2 walker.
 *  4. **Blank-guard fallback** — null title/artist/album when all three tag-witness paths
 *     are absent-or-unusable (extractors never synthesize sentinels;
 *     downstream buildEntity / arbitrateMsSeed owns blank-guard policy).
 *
 * **Contract:** Never returns null to dispatch. The dispatch arm in
 * [com.voxmachinaaudio.player.data.MediaAnnalist] does NOT carry a
 * `?: extractViaFfmpegUri` fallthrough; MP3 exits the FFmpeg-fallback arm.
 *
 * **Fidelity (partial probe bypass):** ID3 tag witnesses do not
 * cover container audio fidelity (sampleRate / durationMs / bitDepth) natively; the
 * extractor threads [ExtractorContext.sourceFidelityProbe] for those three fields.
 * [TrackMetadata.bitDepth] is always null for MP3 (lossy codec).
 *
 * **I/O discipline:** opens the PFD exactly once per [extract] call
 * via [withPfdInput]. Inside the single PFD lifecycle: reads the ID3v2 head chunk,
 * reads the 128-byte ID3v1 slice (always-small), and walks the APEv2 footer via
 * [ApeV2FrameDecoder.decodeWalker] using positional reads on the same channel.
 * Three PFD opens per MP3 file would be unacceptable library-scan-time overhead.
 *
 * **DJ-tagged cohort (APEv2 bpm/initialKey):**
 * the DJ-tagged MP3 cohort needs APEv2 bpm/initialKey when ID3v2 has display tags
 * but no TBPM/TKEY. Two cascade surfaces consult [peekApeV2ForBpmAndKey]:
 *
 *  - **[extract] post-decode** — Charter
 *    A1.3 (Honor-or-fallthrough) + Charter §I.1 (fail at the seam that failed) host
 *    the cascade inside this extractor itself. When bpm or initialKey is null after
 *    [decodeFromBuffers] AND [readHeadAndTail]'s `:355-358` lazy-tail short-circuit
 *    skipped the APEv2 walker, [peekApeV2ForBpmAndKey] is invoked with the threaded
 *    `pfd`. On the buildEntity Tier 3 path this is a same-PFD borrow (one PFD open,
 *    two sequential borrow blocks against the same underlying fd, structurally clean
 *    per the WavpackExtractor positional-pread precedent). On Tier 2 / Tier 1 / test
 *    paths (pfd == null) the borrow overload's null-branch falls back to legacy
 *    open-and-own. Tier 2 pays 2 PFD opens at sync-time (readHeadAndTail + the
 *    peekApeV2 cascade for any MP3 with null bpm OR initialKey), but the sibling-pass
 *    is suppressed. Still A1.3-compliant.
 *
 *  - **[extractTagsOnly] in [MediaAnnalist]** — retained as a structural fail-safe.
 *    It is a no-op for the MP3 dispatch arm in production code paths
 *    (because [extract] already returns non-null bpm/key for the DJ-tagged cohort),
 *    but stays live as a belt-and-suspenders guard against any future regression in
 *    [extract]'s cascade.
 *
 * Bounded to TWO fields, MP3 ONLY. The cohort is the DJ-tagged Rediscovery Augury
 * Downtempo House / Harmonic Next / Same Tempo / Tempo Ladder / Same Key shelves.
 * `Mp3ExtractorApeV2LargeCoverTest` exercises `decodeFromBuffers` directly with the
 * `ape` parameter to lock its signature contract; the single-PFD discipline is held
 * by code structure rather than test assertion.
 *
 * **APIC plumbing:** ID3v2 wins when both ID3v2 (APIC) and APEv2 (Cover Art (Front))
 * supply cover art (ID3v2 carries the richer picture-type byte and front-cover
 * priority logic). [TrackMetadata.apicOffset] is an absolute file offset.
 */
object Mp3Extractor {

    private const val TAG = "Mp3Extractor"

    /** Two-phase ID3v2 head read: 10-byte probe at offset 0 detects "ID3" magic and
     *  carries the synchsafe `tagBodySize`. When magic is absent the head buffer stays
     *  empty (Phase 2 is skipped entirely). When present, Phase 2 reads exactly
     *  `10 + tagBodySize` bytes — clamped to [Id3v2FrameDecoder.MAX_TAG_BODY_BYTES]
     *  (16 MiB hard cap). This avoids a flat 1 MiB head read, which costs ~250× the
     *  needed I/O on typical libraries with ~4 KB ID3v2 tags. */
    private const val ID3V2_PROBE_BYTES = 10

    private const val ID3V1_FOOTER_SIZE = 128

    /**
     * Extract MP3 metadata from a [Uri] (SAF-primary path).
     *
     * Never returns null — any failure synthesizes a blank-guarded [TrackMetadata]
     * per the I3a contract.
     */
    suspend fun extract(
        uri: Uri,
        displayName: String,
        mimeType: String,
        ctx: ExtractorContext,
        @Suppress("UNUSED_PARAMETER") safLocator: SafLocator? = null,
        pfd: ParcelFileDescriptor? = null,
        forceTail: Boolean = false,
    ): TrackMetadata {
        val stem = displayName.substringBeforeLast('.', displayName)
        val probeResult: FidelityProbeResult? = try {
            ctx.sourceFidelityProbe?.probe(uri, mimeType)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }

        // Single PFD open: read head (ID3v2 — two-phase: 10-byte probe → exact
        // `10 + tagBodySize` body) and lazily seek back for tail (APEv2 / ID3v1)
        // only when ID3v2 is absent or unusable. Both reads share the single PFD
        // lifecycle so I/O efficiency invariant T9 ("one withPfdInput per extract")
        // is preserved. withPfdInput returns null when context is null (test paths
        // without an Android Context); in that case the cascade still produces a
        // blank-guarded TrackMetadata using the probe result alone.
        val buffers: HeadAndTail? = ctx.withPfdInput(uri, pfd) { _, channel, fileSize ->
            readHeadAndTail(channel, fileSize, forceTail, ctx.id3WalkMode)
        }

        val meta = decodeFromBuffers(
            head = buffers?.head,
            tail = null,
            tailFileOffset = 0L,
            stem = stem,
            mimeType = mimeType,
            probeResult = probeResult,
            ape = buffers?.ape,
            id3v1 = buffers?.id3v1,
            id3Mode = ctx.id3WalkMode,
        )

        // Charter A1.3 (Honor-or-fallthrough) +
        // Charter §I.1 (fail at the seam that failed): when the primary witness (ID3v2 via
        // decodeFromBuffers) yields null for bpm or initialKey AND the lazy-tail discipline
        // at readHeadAndTail:338-341 short-circuited the APEv2 walker (needsTail=false case),
        // cascade to the APEv2 secondary witness via peekApeV2ForBpmAndKey. Threads the
        // borrowed pfd so this is a same-PFD borrow-block, NOT a second open on the Tier 3
        // buildEntity path. When pfd is null (Tier 2 / Tier 1 /
        // test paths), the borrow overload's null-branch falls back to legacy open-and-own.
        return if (meta.bpm == null || meta.initialKey == null) {
            val ape = peekApeV2ForBpmAndKey(uri, ctx, pfd)
            meta.copy(
                bpm = meta.bpm ?: ape?.bpm,
                initialKey = meta.initialKey ?: ape?.initialKey,
            )
        } else meta
    }

    /**
     * File-path overload for symmetry. Routes via [Uri.fromFile] (Folded Cadence pattern).
     */
    suspend fun extract(file: File, mimeType: String, ctx: ExtractorContext): TrackMetadata {
        val uri = try { Uri.fromFile(file) } catch (_: Throwable) { null }
            ?: return uriFallback(file.name, mimeType, null)
        return extract(uri, file.name, mimeType, ctx)
    }

    /**
     * Carrier for the [peekApeV2ForBpmAndKey] narrow secondary-fill helper.
     */
    internal data class ApeV2BpmAndKey(val bpm: Int?, val initialKey: String?)

    /**
     * Narrow walker-path helper for the DJ-cohort secondary-fill carve-out.
     * Reads ONLY APEv2 `bpm` + `initialkey`
     * (or `key`) from the file's tail. Used by [extract]'s post-decode cascade and by
     * [com.voxmachinaaudio.player.data.MediaAnnalist.extractTagsOnly] for MP3
     * files where the primary witness left those two fields null.
     *
     * Bounded:
     *  - Two fields only (bpm + initialKey)
     *  - Cohort: DJ-tagged MP3 with ID3v2 winning + APEv2 carrying these fields
     *
     * Returns null on:
     *  - PFD open failure / null context
     *  - No APEv2 footer present
     *  - APEv2 walker decode failure (caught and silenced — mirrors readHeadAndTail:241-244)
     *
     * Does NOT apply [com.voxmachinaaudio.player.data.WatermarkSentinels] /
     * [com.voxmachinaaudio.player.data.PlaceholderSentinels] — the decoder
     * already applies them at decode time for the genre axis;
     * bpm/initialKey are not sentinel-defended (the sentinel axes
     * cover albumArtist + genre only).
     *
     * Uses `channel.size()` rather than the lambda's third `Long` parameter (which
     * is `pfd.statSize` — returns `-1L` for content:// URIs per
     * [com.voxmachinaaudio.player.data.extractors.ExtractorContext.kt:121]).
     *
     * Caller (`MediaAnnalist.extractTagsOnly`) passes its `textOnlyCtx` (the local
     * fidelity-probe-stripped copy used for all walker-path dispatches).
     *
     * **Cursor-immunity invariant:**
     * This function is invoked via `withPfdInput(uri, pfd)` as a SECOND borrow-block
     * on the same PFD already consumed by `readHeadAndTail` (post-decode cascade site at
     * `Mp3Extractor.extract:140` + `:182`). The second borrow inherits the OS-level
     * file-descriptor kernel position left by the first borrow-block.
     *
     * `ApeV2FrameDecoder.decodeWalker` is structurally immune to inherited cursor
     * state — ALL FIVE read sites route through `readChannelAt(channel, offset, len)`
     * (`ApeV2FrameDecoder.kt:719-737`), which uses the two-argument positional form
     * `channel.read(buf, offset + totalRead)` exclusively. No sequential read is
     * issued. The five sites are:
     *  - `ApeV2FrameDecoder.kt:408` — footer probe
     *  - `ApeV2FrameDecoder.kt:438` — fast-path bulk read
     *  - `ApeV2FrameDecoder.kt:501` — streaming `ensureWindow` refill
     *  - `ApeV2FrameDecoder.kt:604` — binary sniff for cover-art MIME detection
     *  - `ApeV2FrameDecoder.kt:693` — `readValueBytes` fallback
     *
     * Cross-borrow channel-cursor inheritance is therefore structurally impossible;
     * no cursor-reset is required before or after this borrow-block.
     * See `Mp3ExtractorCursorImmunityTest` for the behavioral regression guard.
     */
    internal suspend fun peekApeV2ForBpmAndKey(
        uri: Uri,
        ctx: ExtractorContext,
        borrowedPfd: ParcelFileDescriptor?,
    ): ApeV2BpmAndKey? =
        ctx.withPfdInput(uri, borrowedPfd) { _, channel, _ ->
            try {
                val fileSize = channel.size()
                val tags = ApeV2FrameDecoder.decodeWalker(channel, fileSize)
                    ?: return@withPfdInput null
                ApeV2BpmAndKey(bpm = tags.bpm, initialKey = tags.initialKey)
            } catch (_: Throwable) {
                null // safe fallback per Mp3Extractor.readHeadAndTail:241-244 precedent
            }
        }

    /**
     * Read the ID3v2 head (two-phase: 10-byte probe → exact `10 + tagBodySize` body)
     * and — only when ID3v2 is absent or unusable — read the ID3v1 slice (128 B at
     * file tail) and walk the APEv2 footer via [ApeV2FrameDecoder.decodeWalker].
     * All reads share the single PFD lifecycle: the same [channel] is repositioned
     * or queried via positional read, never reopened.
     *
     * **Two-phase head**: Phase 1 reads 10 bytes at offset 0 and
     * checks for "ID3" magic. If absent, the head buffer stays empty (Phase 2 is
     * skipped — saves up to 1 MiB on every tagless or ID3v1-only MP3). If present,
     * Phase 2 reads exactly `10 + tagBodySize`, where `tagBodySize` is the synchsafe
     * value at bytes 6-9, clamped to [Id3v2FrameDecoder.MAX_TAG_BODY_BYTES].
     *
     * **Lazy tail**: the ID3v1 read +
     * APEv2 walker are both skipped entirely when ID3v2 decoded usable text tags
     * — the dominant in-the-wild case. This saves the tail I/O per usable-ID3v2
     * MP3 (~90% of typical libraries).
     *
     * The single `withPfdInput` lambda invocation discipline is
     * preserved: head + ID3v1 + APEv2-walker all happen inside the one channel
     * lifecycle. The walker is invoked via
     * `ApeV2FrameDecoder.decodeWalker(channel, fileSize)` reusing the open channel.
     */
    private fun readHeadAndTail(
        channel: java.nio.channels.FileChannel,
        fileSize: Long,
        forceTail: Boolean,
        id3Mode: Id3WalkMode,
    ): HeadAndTail? {
        if (fileSize <= 0L) return null

        // ─── Phase 1: 10-byte ID3v2 magic + synchsafe size probe ────────────────
        val probeLen = minOf(fileSize, ID3V2_PROBE_BYTES.toLong()).toInt()
        val probeBuf = ByteBuffer.allocate(probeLen)
        channel.position(0L)
        var probeRead = 0
        while (probeRead < probeLen) {
            val n = channel.read(probeBuf)
            if (n < 0) break
            probeRead += n
        }
        val probe = ByteArray(probeRead)
        probeBuf.flip()
        probeBuf.get(probe)

        val hasId3v2 = probe.size >= 10 &&
            probe[0] == 'I'.code.toByte() &&
            probe[1] == 'D'.code.toByte() &&
            probe[2] == '3'.code.toByte()

        // ─── Phase 2: read exactly 10 + tagBodySize bytes when magic present ────
        val head: ByteArray = if (hasId3v2) {
            val b0 = probe[6].toInt() and 0x7F
            val b1 = probe[7].toInt() and 0x7F
            val b2 = probe[8].toInt() and 0x7F
            val b3 = probe[9].toInt() and 0x7F
            val tagBodySize = (b0 shl 21) or (b1 shl 14) or (b2 shl 7) or b3
            if (tagBodySize < 0 || tagBodySize > Id3v2FrameDecoder.MAX_TAG_BODY_BYTES) {
                // Hostile / malformed size — decline ID3v2 entirely; cascade falls through.
                ByteArray(0)
            } else {
                val totalLen = 10 + tagBodySize
                val cappedLen = minOf(totalLen.toLong(), fileSize).toInt()
                val full = ByteBuffer.allocate(cappedLen)
                channel.position(0L)
                var read = 0
                while (read < cappedLen) {
                    val n = channel.read(full)
                    if (n < 0) break
                    read += n
                }
                val out = ByteArray(read)
                full.flip()
                full.get(out)
                out
            }
        } else {
            ByteArray(0)
        }

        // ─── ID3v2 decode (inside the PFD lifecycle): decide whether to seek tail ─
        val id3v2: Id3v2Tags? = if (head.isNotEmpty()) Id3v2FrameDecoder.decode(head, id3Mode) else null
        // [forceTail] is passed ONLY by the play-time
        // lyric reader (MediaAnnalist.extractLyricCandidates), so APEv2 `Lyrics` is reachable
        // on an MP3 whose ID3v2 is usable. Every scan call site leaves it false, so scans keep the lazy tail.
        val needsTail = forceTail || id3v2 == null || !id3v2.hasUsableTags()

        if (!needsTail) {
            // PERF: ID3v2 wins — skip ID3v1 + APEv2 walker entirely (lazy-tail discipline
            // C-I8). Returns early before any further I/O.
            return HeadAndTail(head = head, id3v1 = null, ape = null)
        }

        // ─── Lazy tail: ID3v1 slice + APEv2 walker ─────────────────────────────
        // ID3v1 is always 128 bytes at file tail (or absent on shorter files).
        val id3v1Tags: Id3v1Tags? = if (fileSize >= ID3V1_FOOTER_SIZE) {
            val slice = readChannelPositional(channel, fileSize - ID3V1_FOOTER_SIZE, ID3V1_FOOTER_SIZE)
            slice?.let { Id3v1FooterDecoder.decode(it) }
        } else {
            null
        }

        // APEv2 walker — streaming sliding-window iterator. Reuses the open channel
        // (one withPfdInput per extract). Whole-tag walk regardless of
        // item ordering / embedded cover-art size. Defensive try/catch mirrors
        // WavpackExtractor.readApeV2 posture: APEv2 is
        // enrichment-only; any unexpected throw from the walker becomes a
        // null tag rather than failing the whole extract.
        val apeTags: ApeV2Tags? = try {
            ApeV2FrameDecoder.decodeWalker(channel, fileSize)
        } catch (_: Throwable) {
            null
        }

        return HeadAndTail(head = head, id3v1 = id3v1Tags, ape = apeTags)
    }

    /**
     * Positional channel read returning exactly [size] bytes at absolute [offset],
     * or null on short read / IO failure. Used inside [readHeadAndTail] for the
     * ID3v1 slice. Does not mutate channel position.
     */
    private fun readChannelPositional(
        channel: java.nio.channels.FileChannel,
        offset: Long,
        size: Int,
    ): ByteArray? {
        if (size <= 0) return ByteArray(0)
        if (offset < 0L) return null
        val buf = ByteBuffer.allocate(size)
        var total = 0
        try {
            while (total < size) {
                val n = channel.read(buf, offset + total)
                if (n < 0) break
                total += n
            }
        } catch (_: Throwable) {
            return null
        }
        if (total < size) return null
        buf.flip()
        return ByteArray(total).also { buf.get(it) }
    }

    /**
     * Pure decode: runs the ID3v2 → APEv2 → ID3v1 → blank-guard cascade over the
     * pre-loaded buffers / pre-decoded tag structs, threading [probeResult] for
     * audio fidelity (partial probe bypass).
     * Visible as `internal` for direct test exercise without an Android
     * [android.content.Context].
     *
     * **Signature:**
     *  - **Production path** supplies pre-decoded [ape] (from `decodeWalker`) and
     *    [id3v1] (from a 128 B slice read inside the same `withPfdInput` lifecycle)
     *    directly; [tail] is `null`.
     *  - **Test path** (fixtures in `Mp3ExtractorTest` /
     *    `Mp3ExtractorDiscNumberSurfacingTest`) continues to pass [tail] as a
     *    synthesized in-memory byte array carrying APEv2 + optional ID3v1.
     *    Decode logic prefers the pre-decoded [ape] / [id3v1] when supplied;
     *    falls back to decoding from [tail] otherwise.
     *
     * The [tail] parameter is annotated [@VisibleForTesting] to prevent
     * future-contributor confusion about an unused-in-production parameter.
     */
    internal fun decodeFromBuffers(
        head: ByteArray?,
        @VisibleForTesting tail: ByteArray?,
        tailFileOffset: Long = 0L,
        stem: String,
        mimeType: String,
        probeResult: FidelityProbeResult?,
        ape: ApeV2Tags? = null,
        id3v1: Id3v1Tags? = null,
        id3Mode: Id3WalkMode = Id3WalkMode.IDENTITY,
    ): TrackMetadata {
        val id3v2: Id3v2Tags? = head?.takeIf { it.isNotEmpty() }?.let { Id3v2FrameDecoder.decode(it, id3Mode) }

        // MP3 is single-overlay-wins: the first usable tag
        // source supplies ALL text fields; later sources do NOT enrich missing fields
        // on the winner. ONE chosen overlay is picked before calling the merger.
        // Lazy-tail discipline: production `ape`/`id3v1` are null when id3v2 was usable
        // (readHeadAndTail short-circuits before the walker fires); the tail-backward-compat
        // path mirrors via `tail?.takeIf { it.isNotEmpty() }` guards.
        val chosenOverlay: TextWitness?
        val cueSheetRaw: String?

        // APEv2 picture extraction is HOISTED above the text-usability cascade, not
        // inside `if (ape != null && ape.hasUsableTags())` — an MP3 with APEv2 cover
        // + ID3v1 text would lose its art every sync. Picture witness
        // is valid INDEPENDENTLY of text usability. Production path: `ape.picture` is
        // already absolute-offset-stamped by the walker. Test path: `tailFileOffset` is
        // folded in by the bulk decoder.
        val resolvedApe: ApeV2Tags? = ape
            ?: tail?.takeIf { it.isNotEmpty() }?.let { decodeApeV2FromTail(it, tailFileOffset) }
        val apePictureWitness: PictureWitness? = resolvedApe?.picture?.let {
            PictureWitness(
                absoluteOffset = it.offsetWithinChunk,
                size = it.size,
            )
        }

        if (id3v2 != null && id3v2.hasUsableTags()) {
            chosenOverlay = id3v2.toTextWitnessId3v2()
            cueSheetRaw = null
        } else {
            // Reuse the already-decoded `resolvedApe` (no double-decode). Fall to ID3v1
            // if APEv2 text not usable.
            if (resolvedApe != null && resolvedApe.hasUsableTags()) {
                chosenOverlay = resolvedApe.toTextWitnessApe()
                cueSheetRaw = resolvedApe.cueSheetRaw
            } else {
                // Fall through to ID3v1. Production: pre-decoded [id3v1] param. Test:
                // decode from last 128 bytes of [tail].
                val resolvedId3v1: Id3v1Tags? = id3v1
                    ?: tail?.takeIf { it.isNotEmpty() }?.let { decodeId3v1FromTail(it) }
                chosenOverlay = resolvedId3v1?.takeIf { it.hasUsableTags() }?.toTextWitnessId3v1()
                cueSheetRaw = null
            }
        }

        // Build the ordered picture-overlay list.
        // ID3v2 first, APEv2 second. The merger cascade picks
        // the first untainted entry — a tainted ID3v2 APIC yields to a clean
        // APEv2 cover instead of suppressing all art.
        val id3PicWitness: PictureWitness? = id3v2?.picture?.let {
            // ID3v2 for MP3 is at file offset 0 by spec; offsetWithinChunk IS the absolute offset.
            PictureWitness(
                absoluteOffset = it.offsetWithinChunk.toLong(),
                size = it.size,
                tagLevelUnsyncApplied = id3v2.tagLevelUnsyncApplied,
                perFrameUnsyncOnApic = id3v2.perFrameUnsyncOnApic,
            )
        }

        val merged = WitnessOverlayMerger.merge(
            WitnessOverlayMerger.Inputs(
                stem = stem,
                mimeType = mimeType,
                fidelity = FidelityWitness(
                    sampleRate = probeResult?.sampleRateHz,
                    bitDepth = null,                           // MP3 is lossy — bitDepth always null
                    durationMs = probeResult?.durationMs ?: 0L,
                ),
                textOverlays = listOfNotNull(chosenOverlay),   // single-overlay-wins
                pictureWitness = null,                          // cascade carries both candidates
                compressionType = null,
                cueSheetRaw = cueSheetRaw,
                pictureOverlays = listOfNotNull(id3PicWitness, apePictureWitness),
                // ID3v2 USLT/SYLT, then APEv2 `Lyrics` (only
                // present when the tail was read: ID3v2 unusable, or forceTail). Verbatim.
                lyricCandidates = id3v2?.lyricCandidates.orEmpty() + resolvedApe?.lyricCandidates.orEmpty(),
            )
        )
        // id3v2 is the sole back-cover witness on
        // this cascade (APEv2 "Cover Art (Front)" is untyped by name). NEVER touches
        // WitnessOverlayMerger — post-merge .copy() only.
        // Back OFFSET/SIZE: id3v2 for MP3 is at file offset 0 by spec
        // (same as the front id3PicWitness arithmetic above). Taint: tagLevelUnsyncApplied
        // is a whole-TAG property and taints both slots, but per-frame unsync does NOT — the back
        // frame's OWN perFrameUnsyncOnBackApic flag gates the back offset, never the
        // front-scoped perFrameUnsyncOnApic (a clean front + unsync'd back, or the
        // inverse, are both real and independently taint-gated).
        val backPic = id3v2?.pictureBack
        val backTainted = id3v2?.tagLevelUnsyncApplied == true || id3v2?.perFrameUnsyncOnBackApic == true
        return merged.copy(
            apicBackPresent = id3v2?.sawBackCoverApic == true,
            apicOffsetBack = backPic?.takeUnless { backTainted }?.offsetWithinChunk?.toLong(),
            apicSizeBack = backPic?.takeUnless { backTainted }?.size,
        )
    }

    // toTextWitnessId3v2() is `internal` in TextWitness.kt so the Vorbis family
    // (FLAC/OGG/Opus) can reuse it as a leading-ID3v2 overlay. Imported above;
    // KDoc lives at the shared definition.

    /**
     * Adapter — APEv2 surfaces full text-witness set, including composer / compilation / bpm / initialKey.
     */
    private fun ApeV2Tags.toTextWitnessApe(): TextWitness = TextWitness(
        title = title?.takeUnless { it.isBlank() },
        artist = artist?.takeUnless { it.isBlank() },
        album = album?.takeUnless { it.isBlank() },
        year = year,
        trackNumber = trackNumber,
        discNumber = discNumber,
        genre = genre,
        albumArtist = albumArtist,
        composer = composer,
        compilation = compilation,
        bpm = bpm,
        initialKey = initialKey,
        albumMbid = albumMbid,
        albumMedia = albumMedia,
        albumVersion = albumVersion,
        albumCatalogNumber = albumCatalogNumber,
        albumBarcode = albumBarcode,
        recordLabel = recordLabel,
        isrc = isrc,
        releaseDate = releaseDate,
        style = style,
        country = country,
        producer = producer,
        engineer = engineer,
        mixer = mixer,
    )

    /**
     * Adapter — ID3v1 surfaces title, artist, album, year, trackNumber, and genre.
     * ID3v1 has no disc-number field; discNumber is structurally null — not a gap,
     * not a deferral. The format specification does not define a disc-number slot.
     * ID3v1 also has no composer / compilation / bpm / key fields; those
     * are structurally null on this overlay.
     */
    private fun Id3v1Tags.toTextWitnessId3v1(): TextWitness = TextWitness(
        title = title?.takeUnless { it.isBlank() },
        artist = artist?.takeUnless { it.isBlank() },
        album = album?.takeUnless { it.isBlank() },
        year = year,
        trackNumber = trackNumber,
        discNumber = null,
        genre = genre,
        // Id3v1 carve-out: spec has no album-artist field (Category A structural-impossibility)
        albumArtist = null,
        // ID3v1 spec carries none of the wider tag axes (Category A structural).
        composer = null,
        compilation = null,
        bpm = null,
        initialKey = null,
        // ID3v1 spec carries none of the release-discriminator axes either (structurally null).
        albumMbid = null,
        albumMedia = null,
        albumVersion = null,
        albumCatalogNumber = null,
        // ID3v1 spec carries none of the barcode / label axes either (structurally null).
        albumBarcode = null,
        recordLabel = null,
        // ID3v1 spec carries no ISRC field either (Category A structural).
        isrc = null,
        // ID3v1 spec carries none of the original-date / style / country / credit axes either (structurally null).
        releaseDate = null,
        style = null,
        country = null,
        producer = null,
        engineer = null,
        mixer = null,
    )

    /**
     * Test-compat: decode APEv2 from an in-memory tail buffer via the legacy bulk
     * entry point. Production path supplies a pre-decoded [ApeV2Tags] via the
     * `ape` parameter on [decodeFromBuffers] and never reaches this helper.
     */
    @Suppress("DEPRECATION")
    private fun decodeApeV2FromTail(tail: ByteArray, tailFileOffset: Long): ApeV2Tags? {
        return ApeV2FrameDecoder.decode(tail, tailFileOffset = tailFileOffset)
    }

    /**
     * Test-compat: decode ID3v1 from the last 128 bytes of an in-memory tail buffer.
     * Production path supplies a pre-decoded [Id3v1Tags] via the `id3v1` parameter
     * on [decodeFromBuffers] and never reaches this helper.
     */
    private fun decodeId3v1FromTail(tail: ByteArray): Id3v1Tags? {
        if (tail.size < ID3V1_FOOTER_SIZE) return null
        val slice = tail.copyOfRange(tail.size - ID3V1_FOOTER_SIZE, tail.size)
        return Id3v1FooterDecoder.decode(slice)
    }


    private fun uriFallback(displayName: String, mimeType: String, probe: FidelityProbeResult?): TrackMetadata {
        Log.w(TAG, "mp3-fallback: $displayName mime=$mimeType")
        val stem = displayName.substringBeforeLast('.', displayName)
        return TrackMetadata(
            title = null,
            artist = null,
            album = null,
            durationMs = probe?.durationMs ?: 0L,
            mimeType = mimeType,
            bitDepth = null,
            sampleRate = probe?.sampleRateHz,
            year = null,
        )
    }

    /**
     * Internal carrier from [readHeadAndTail] to [extract]. Production-only;
     * test paths construct `(head, tail, tailFileOffset)` triples and call
     * [decodeFromBuffers] directly without going through this carrier.
     *
     * Carries pre-decoded [id3v1] / [ape] structs (the walker runs inside the single
     * `withPfdInput` lifecycle and emits `ApeV2Tags` directly).
     */
    private data class HeadAndTail(
        val head: ByteArray,
        val id3v1: Id3v1Tags?,
        val ape: ApeV2Tags?,
    )
}
