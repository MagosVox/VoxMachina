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

#pragma once

#include <cmath>
#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

#include <jni.h>

namespace voxmachina::flac {

struct FlacStreamInfo {
    std::string container_format = "FLAC";
    std::string codec_name = "FLAC";
    int sample_rate_hz = 0;
    int channels = 0;
    int bit_depth = 0;
    int64_t total_samples = 0;

    // ReplayGain fields.
    // NaN sentinel = tag absent or unparseable. 0.0f is a valid gain value and
    // MUST NOT be used as null. Parsed from the FLAC Vorbis comment block.
    float rg_track_gain_db     = NAN;
    float rg_album_gain_db     = NAN;
    float rg_track_peak_linear = NAN;
    float rg_album_peak_linear = NAN;

    // Tags.
    // Tag fields parsed from the FLAC Vorbis comment block alongside ReplayGain.
    // Empty string sentinel = tag absent. year_present=false signals nullable
    // year (mapped to Java boxed Integer null at JNI layer).
    std::string title;
    std::string artist;
    std::string album;
    bool year_present = false;
    int year_value = 0;
};

struct FlacDecodeChunk {
    std::vector<float> pcm_float_interleaved;
    int frame_count = 0;
    int sample_rate_hz = 0;
    int channels = 0;
    int bit_depth = 0;
    int64_t presentation_time_us = 0;
    bool end_of_stream = false;
};

/**
 * Integer bypass decode chunk — raw PCM bytes at source bit depth.
 * No float conversion. Samples are packed little-endian at the
 * native bit depth (2 bytes for 16-bit, 3 bytes for 24-bit,
 * 4 bytes for 32-bit). Channel interleaving matches float path.
 */
struct FlacIntegerDecodeChunk {
    std::vector<uint8_t> pcm_bytes;
    int frame_count = 0;
    int sample_rate_hz = 0;
    int channels = 0;
    int bit_depth = 0;
    int bytes_per_sample = 0;
    int64_t presentation_time_us = 0;
    bool end_of_stream = false;
};

/**
 * FLAC decoder wrapper (libFLAC) — decode-only.
 *
 * libFLAC is source-agnostic by design
 * (`FLAC__stream_decoder_init_stream` takes read/seek/tell/length/eof
 * callbacks and does not care where bytes come from). This wrapper exposes
 * both entry points so local and network FLAC decode through the SAME
 * decoder:
 *
 * - [OpenFromFd] — local, FD-backed (`FLAC__stream_decoder_init_FILE`).
 *   Native owns the FD; `dup`-then-`close` is its first act.
 * - [OpenFromStream] — network, backed by a Kotlin-owned numeric handle into
 *   `StreamHandleRegistry` (`FLAC__stream_decoder_init_stream`, mirroring the
 *   ffmpeg wrapper's `OpenFromStream`/`HttpIOContext` pattern structurally —
 *   NOT its AVIO-typed structs). Native never holds a JNI global ref to the
 *   Kotlin stream object; it holds only the numeric handle. The five
 *   `init_stream` callbacks bounce through
 *   `com.voxmachinaaudio.player.network.stream.StreamHandleBridge`.
 *
 * Everything downstream of a successful open — [ReadFrames],
 * [ReadFramesInteger], [SeekToUs], [Close], [SourceInfo] — is shared,
 * unchanged, and I/O-backend-agnostic: they operate purely on the
 * `FLAC__StreamDecoder*` and the write/metadata/error callback state, never
 * on the FD or the stream handle directly.
 *
 * `set_md5_checking` stays `false` on both paths — MD5 verified-bits
 * attestation is deferred.
 *
 *
 * Thread safety: matches the FD path — `ReadFrames`/`ReadFramesInteger`/
 * `SeekToUs` must never be called concurrently on the same instance; the
 * caller serializes (the producer thread owns the FLAC pump loop). The
 * `init_stream` callbacks (read/seek/tell/length/eof) may run on whatever
 * thread libFLAC's `process_*` calls occur on — same thread discipline as
 * the pump loop itself, so no additional synchronization is introduced.
 */
class FlacDecoderWrapper {
public:
    FlacDecoderWrapper();
    ~FlacDecoderWrapper();

    bool OpenFromFd(int detached_fd, std::string* error_out);

    /**
     * Open from a Kotlin-owned `StreamHandleRegistry` handle.
     *
     *
     * [env] is used only at open time — to resolve and cache the
     * `StreamHandleBridge` static method IDs while a clean `JNIEnv*` is
     * available. The five `init_stream` callbacks obtain their own `JNIEnv*`
     * on whatever thread calls them via `GetEnv`/`AttachCurrentThreadAsDaemon`
     * (mirrors the ffmpeg wrapper's `GetOrAttachEnv`).
     *
     * [streamHandle] is an opaque numeric key into `StreamHandleRegistry` —
     * NOT a raw JNI object reference and NOT an FD. `Close()` for a
     * stream-backed instance does not call into Kotlin; unregistering the
     * handle from `StreamHandleRegistry` is the Kotlin caller's
     * responsibility after native close (same lifecycle contract as the
     * ffmpeg wrapper's stream path).
     *
     * `set_md5_checking(false)` — same as [OpenFromFd]; MD5 is deferred.
     *
     * On success: populates `SourceInfo()` and returns true. On failure:
     * sets the last error and returns false; no resources are leaked (every
     * failure arm tears down what it allocated, matching [OpenFromFd]'s
     * discipline).
     */
    bool OpenFromStream(JNIEnv* env, int64_t streamHandle, std::string* error_out);

    bool ReadFrames(size_t max_frames, FlacDecodeChunk* chunk_out, std::string* error_out);
    bool ReadFramesInteger(size_t max_frames, FlacIntegerDecodeChunk* chunk_out, std::string* error_out);
    bool SeekToUs(int64_t position_us, std::string* error_out);
    void Close();

    const FlacStreamInfo& SourceInfo() const;
    const std::string& LastError() const;

private:
    struct DecoderState;
    DecoderState* state_ = nullptr;

    FlacStreamInfo stream_info_;
    std::string last_error_;

    void SetError(const std::string& error);

    /**
     * Shared post-init tail: everything after a successful
     * `FLAC__stream_decoder_init_FILE`/`FLAC__stream_decoder_init_stream`
     * call — `process_until_end_of_metadata`, the STREAMINFO fallback probe,
     * container/codec-name defaults, and final validation. Identical for both
     * [OpenFromFd] and [OpenFromStream]; factored here so the two open paths
     * cannot drift (BD-I5 — the FD path's observable behavior is unchanged by
     * this factoring, only relocated verbatim).
     *
     * Returns true and leaves `state->info` populated on success. Returns
     * false and writes a diagnostic to [error_capture] (via the private
     * static `BuildOpenError`) on failure. Never touches FD- or
     * stream-specific fields.
     */
    static bool FinishDecoderInit(DecoderState* state, std::string* error_capture);

    /**
     * Diagnostic-string builder shared by both open paths' failure arms.
     * Reads only decoder-state fields that exist for BOTH FD and stream opens
     * (metadata callback count, last metadata type, streaminfo-seen flag,
     * decoder state, last decode error) — nothing FD- or stream-specific.
     */
    static std::string BuildOpenError(DecoderState* state, const std::string& base);
};

}  // namespace voxmachina::flac
