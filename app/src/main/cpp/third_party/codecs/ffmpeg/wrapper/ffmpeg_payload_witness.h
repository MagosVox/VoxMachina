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

/**
 * Demux-only audio-payload checksum.
 *
 * Backs
 * `com.voxmachinaaudio.player.data.enrichment.writeback.AudioPayloadWitness.Real`.
 *
 * **Why demux, not decode.** A tag write legitimately reflows the CONTAINER
 * (Ogg page-CRC repagination, MP4 `stco`/`co64` offset shifts when the moov
 * atom grows or shrinks, ID3v2 size changes) even though the AUDIO must land
 * byte-identical. A whole-file byte-compare is therefore invalid; the
 * witness must compare something that is invariant across a metadata-only
 * rewrite. The demuxed audio-stream PACKET PAYLOAD (the compressed/PCM bytes
 * FFmpeg hands back from `av_read_frame`, before any codec touches them) is
 * exactly that invariant — decoding is unnecessary overhead this witness
 * does not pay: no `AVCodecContext`, no `avcodec_send_packet`/
 * `avcodec_receive_frame`, no swresample.
 *
 * **Reuse note.** The fd-open +
 * custom-`AVIOContext` idiom (`FdIOContext`/`fd_read`/`fd_seek`/
 * `avio_alloc_context`/`avformat_open_input`) mirrors
 * `voxmachina::ffmpeg::FfmpegDecoderWrapper::OpenFromFd` in
 * `ffmpeg_decoder_wrapper.cpp` verbatim in spirit — duplicated here rather
 * than shared because that wrapper's `FdIOContext`/`fd_read`/`fd_seek` are
 * file-local (`static`) and its `DecoderState` carries codec/swresample
 * state this witness never opens; hoisting a shared helper would touch a
 * file the write-back surface does not own. The stream-index
 * selection (`av_find_best_stream(..., AVMEDIA_TYPE_AUDIO, ...)`) and the
 * `av_read_frame` demux loop mirror `FfmpegDecoderWrapper::ReadFrames`'s own
 * packet-pump idiom, stopped one step earlier (no `avcodec_send_packet`).
 *
 * **fd ownership** (`Doctrine/jni_fd_ownership_charter.md` jni.fd1/jni.fd2):
 * [ComputeAudioPayloadChecksum] takes sole ownership of [fd] the moment it is
 * called — every return path (success, every demux-failure branch, no
 * audio stream found) closes [fd] exactly once. The caller MUST NOT touch
 * [fd] again after calling, on any path.
 *
 * **Hash choice.** 64-bit FNV-1a, accumulated over the concatenated audio
 * packet payload bytes in read order. Not cryptographic — collision
 * resistance against a deliberate adversary is not the design goal; this
 * witness defends against ACCIDENTAL corruption in the write path
 * (truncation, a stray decode-and-reencode, a byte-order slip), for which
 * FNV-1a's avalanche behavior is more than sufficient, and it costs one
 * multiply-xor per byte with no table/context allocation. A demux-level
 * payload diff is already a high-signal event by construction — an
 * intentional payload tamperer capable of an FNV-1a collision has far
 * easier ways to defeat a local, unsigned integrity check.
 *
 * **Fail-closed.** Any demux failure (open, stream-info, no audio stream,
 * a mid-stream read error other than clean EOF) returns `false` and leaves
 * `*checksum_out` unspecified. The caller (`AudioPayloadWitness.Real`) MUST
 * treat a `false` return as "could not verify," never as a checksum of 0 —
 * INV-4's fail-closed contract: absence of proof is not proof of
 * absence-of-harm.
 */
#ifndef VOXMACHINA_FFMPEG_PAYLOAD_WITNESS_H
#define VOXMACHINA_FFMPEG_PAYLOAD_WITNESS_H

#include <cstdint>
#include <string>

namespace voxmachina::ffmpeg {

/**
 * Demuxes the audio stream at [fd] (a container FFmpeg's demuxer layer can
 * open — FLAC/MP3/Ogg Vorbis/MP4/WavPack, the full write-back-eligible
 * format set) and accumulates a 64-bit FNV-1a checksum over every audio
 * packet's payload bytes, in read order, skipping every non-audio stream
 * (video/attached-picture streams some containers expose as a second
 * "stream").
 *
 * Takes ownership of [fd] per jni.fd1/jni.fd2 — closes it on every return
 * path, exactly once, regardless of outcome.
 *
 * Returns `true` and writes the checksum to `*checksum_out` only if the
 * container opened, stream info resolved, an audio stream was found, and
 * the demux loop reached clean EOF (`AVERROR_EOF` from `av_read_frame`)
 * without a hard read error along the way. Returns `false` on any failure
 * (invalid fd, unopenable/corrupt container, no audio stream, a mid-stream
 * demux error) and writes a diagnostic to `*error_out` if non-null.
 */
bool ComputeAudioPayloadChecksum(
    int fd,
    uint64_t* checksum_out,
    std::string* error_out
);

/**
 * Counts the samples of the TrueHD, MLP or DTS stream at [fd] without decoding it:
 * walks every audio packet through the
 * same walk as [ComputeAudioPayloadChecksum] and sums each unit's sample count as the stream's parser
 * states it, never a packet duration rescaled to a time base (a raw stream not led by a major sync
 * keeps a 1/90000 time base, and its rescaled durations round down). A DTS stream is reparsed from the
 * start after stream info, so every unit counts at the rate the decoder outputs; DTS is counted only
 * under FFmpeg's raw "dts" and "dtshd" demuxers, never inside a container.
 *
 * Takes ownership of [fd] and closes it on every return path, exactly once.
 *
 * Returns `true` with the count in `*samples_out` only when the stream is TrueHD, MLP or DTS, every
 * packet carried a unit size (a final packet the end-of-file flush cut with no parser left counts as
 * the unit before it, for every counted codec), at least one unit was read and the walk reached a
 * clean end of file. Any open or read error is a failure, never a partial count; `*error_out` names
 * it. Writes no log.
 */
bool CountRawStreamSamples(
    int fd,
    int64_t* samples_out,
    std::string* error_out
);

}  // namespace voxmachina::ffmpeg

#endif  // VOXMACHINA_FFMPEG_PAYLOAD_WITNESS_H
