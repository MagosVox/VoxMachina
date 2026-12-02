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

struct AVCodec;

namespace voxmachina::ffmpeg {

struct LinkBuild;  // a chained Ogg link's demuxer and primed decoder, built before it is swapped in (.cpp)
struct LinkDemuxer;     // a chained Ogg link's demuxer over its byte window (.cpp)
struct OggChainCount;   // a chained Ogg file's counted links (.cpp)

struct FfmpegStreamInfo {
    std::string codec_name;
    std::string container_format;
    int sample_rate_hz = 0;
    int channels = 0;
    int bit_depth = 0;          // best-effort provenance; 0 = unknown
    int64_t total_frames = 0;   // from container; 0 = unknown
    int64_t duration_us = 0;    // from container; 0 = unknown
    int initial_padding = 0;    // logged, not acted upon
    int trailing_padding = 0;   // logged, not acted upon
    int bitrate_bps = 0;        // from container; 0 = unknown

    // ReplayGain fields.
    // NaN sentinel = tag absent, unparseable, or codec is Opus.
    // Opus: FFmpeg applies output_gain automatically (RFC 7845); all four fields
    // are forced to NaN in OpenFromFd to prevent double-application.
    float rg_track_gain_db     = NAN;
    float rg_album_gain_db     = NAN;
    float rg_track_peak_linear = NAN;
    float rg_album_peak_linear = NAN;

    // Tags.
    // Tag fields parsed from format-level metadata (with stream-level fallback).
    // Empty string sentinel = tag absent. year_present=false signals nullable
    // year (mapped to Java boxed Integer null at JNI layer).
    std::string title;
    std::string artist;
    std::string album;
    bool year_present = false;
    int year_value = 0;

    // The codec profile read from the decoder context after the first decoded frame
    // (AV_PROFILE_UNKNOWN, -99, when the decoder sets none).
    int profile = -99;
};

/** End-of-stream reasons held per handle ([FfmpegDecoderWrapper::EndReason]). */
constexpr int kEndReasonNone = 0;
/**
 * A decoded frame's channel layout, sample format, sample rate or raw depth differed from the first frame's;
 * or, on a chained Ogg file, the last counted link ended and a link that changes shape follows it.
 */
constexpr int kEndReasonShapeChanged = 1;

struct FfmpegDecodeChunk {
    std::vector<float> pcm_float_interleaved;
    int frame_count = 0;
    bool end_of_stream = false;
};

/**
 * Integer bypass decode chunk — raw PCM bytes at source bit depth.
 * No float conversion. Samples are packed little-endian at the
 * native bit depth (2 bytes for 16-bit, 3 bytes for 24-bit,
 * 4 bytes for 32-bit). Channel interleaving matches float path.
 *
 * Only available for codecs that decode to integer sample formats
 * natively (ALAC, WAV, AIFF, WavPack). Float-native codecs (MP3,
 * AAC, Vorbis, Opus) are not eligible — ReadFramesInteger will fail.
 */
struct FfmpegIntegerDecodeChunk {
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
 * FFmpeg decoder wrapper — decode-only, produces interleaved float32 PCM.
 *
 * Decode-only law: FFmpeg is decode-only. swresample performs format conversion
 * only — no sample rate change, no channel remix, no gain scaling, no
 * dithering, no amplitude normalization. Float32 is the authoritative
 * render domain.
 *
 * FD ownership: OpenFromFd takes ownership of the file descriptor.
 * Close() calls ::close(fd). Kotlin must not touch the FD after passing it.
 *
 * Stream ownership:
 * OpenFromStream takes a numeric handle into the Kotlin-side StreamHandleRegistry.
 * Native does NOT own the stream object; native holds only the jlong handle.
 * The Kotlin StreamHandleBridge mediates all read/seek callbacks via the
 * inverted-callback pattern (Kotlin owns the reference; native owns a number).
 * During the open of an Ogg stream the wrapper also reads the stream's size and
 * position and makes strict seeks through it; the size
 * is never answered to FFmpeg. In play on a chained Ogg stream, every read of a
 * link's byte window reads the stream's position and, when the stream does not
 * stand where the window reads, repositions it with today's (non-strict) seek.
 * Close() for stream-backed instances frees HttpIOContext and the AVIO buffer;
 * it does NOT call into Kotlin — StreamHandleRegistry.unregister() is the
 * Kotlin caller's responsibility after nativeClose().
 *
 * Opus NaN-guard: FFmpeg applies the Opus ID header output_gain automatically
 * per RFC 7845. ApplyOpusReplayGainGuard() forces all four RG fields to NaN
 * for Opus, preventing double-attenuation. Applied identically in both
 * OpenFromFd and OpenFromStream via the shared helper.
 *
 * Thread safety: each instance owns its own AVFormatContext/AVCodecContext.
 * Per-instance state is unshared. The ONE deliberate exception:
 * the file-scope StreamHandleBridge method-ID
 * cache in the .cpp (mutex + atomic flag + class/method IDs) is process-wide,
 * populated once under lock with release/acquire publication, and read-only
 * thereafter. ReadFrames() and SeekToFrame() must never be called concurrently
 * on the same instance — caller must serialize. BufferedSourcePipeline
 * guarantees this: both are called exclusively from the producer thread.
 */
class FfmpegDecoderWrapper {
public:
    FfmpegDecoderWrapper();
    ~FfmpegDecoderWrapper();

    // Non-copyable
    FfmpegDecoderWrapper(const FfmpegDecoderWrapper&) = delete;
    FfmpegDecoderWrapper& operator=(const FfmpegDecoderWrapper&) = delete;

    /**
     * Open from a detached file descriptor.
     * Takes ownership of fd — Close() will call ::close(fd).
     * [map_chained] false skips the chained-Ogg map: the open is the
     * single-link path base runs, for a caller that only asks whether a frame decodes (the mount
     * witness probe).
     */
    bool OpenFromFd(int fd, std::string* error_out, bool map_chained = true);

    /**
     * Open from a Kotlin-side StreamHandleRegistry handle.
     *
     * [streamHandle] is an opaque numeric key into StreamHandleRegistry — NOT a
     * raw JNI object reference. Native never holds a JNI global ref to any Kotlin
     * object. Callbacks from the AVIO layer bounce through StreamHandleBridge via
     * the inverted-callback JNI pattern.
     *
     * The JNIEnv* is used only at open time (to cache method IDs and obtain the
     * JavaVM*). Subsequent read/seek callbacks obtain their JNIEnv* via
     * GetEnv/AttachCurrentThreadAsDaemon.
     *
     * On success: populates stream_info_ identically to OpenFromFd and returns true.
     * On failure: sets last_error_ and returns false. No resources are leaked.
     */
    bool OpenFromStream(JNIEnv* env, jlong streamHandle, std::string* error_out);

    /**
     * Read up to max_frames of interleaved float32 PCM.
     * Post-seek: discards frames before the seek target (frame-accurate seek).
     */
    bool ReadFrames(size_t max_frames, FfmpegDecodeChunk* chunk_out, std::string* error_out);

    /**
     * Integer bypass: read decoded frames as raw PCM bytes at source bit depth.
     * No float conversion. Bytes are little-endian, interleaved by channel.
     *
     * Only works for codecs that decode to integer sample formats natively.
     * Returns false with error "ffmpeg_integer_not_eligible" for float-native
     * codecs (MP3, AAC, Vorbis, Opus).
     */
    bool ReadFramesInteger(size_t max_frames, FfmpegIntegerDecodeChunk* chunk_out, std::string* error_out);

    /**
     * Whether this source is eligible for integer bypass.
     * Settled at open time (Law T4). False for float-native codecs.
     */
    bool IsIntegerEligible() const;

    /**
     * Seek to frame position. Uses AVSEEK_FLAG_BACKWARD to find preceding
     * keyframe, flushes codec, sets discard target for post-seek frame discard.
     * Clears the end-of-stream latch and its reason, and drops a first frame not yet read.
     * On a chained Ogg file the frame is mapped to the link that holds it; a seek onto
     * another link (or any seek over HTTP) builds that link's demuxer and decoder and
     * swaps them in only once both are ready. A seek to the stated length or past it
     * gives end of stream at the end of the last counted link.
     */
    bool SeekToFrame(int64_t frame_position, std::string* error_out);

    /**
     * Close all FFmpeg contexts and ::close(fd).
     */
    void Close();

    const FfmpegStreamInfo& SourceInfo() const;
    const std::string& LastError() const;

    /**
     * Why the end-of-stream arm latched: [kEndReasonShapeChanged] when a decoded frame's shape
     * differed from the first frame's, or when a chained Ogg file's counted links ended before a link
     * that changes shape; else [kEndReasonNone]. Cleared by [SeekToFrame] (set by it only for a seek to
     * the end of such a file).
     */
    int EndReason() const;

private:
    struct DecoderState;

    // Single teardown site for the custom
    // AVIO context + its buffer (avio_context_free alone never frees the
    // buffer). Used by every failure arm of both Open paths and by Close().
    static void FreeAvioContextAndBuffer(DecoderState* s);

    // Shared by both opens, after avcodec_parameters_to_context: opens the decoder with the
    // closed option table, decodes to the first frame (kept for the first read), snapshots that
    // frame's shape, builds the conversion from it and fills the shape fields of stream_info_
    // and the integer eligibility. On failure frees what it allocated and sets last_error_.
    // Its first half (the decoder and the first frame) is the rebuild half that also runs, alone,
    // at each link of a chained Ogg file; the snapshot half runs once, from link 1.
    bool OpenDecoderAndPrime(DecoderState* s, const AVCodec* codec, const char* error_prefix);

    // Chained Ogg; each runs only when the open mapped two or more links.
    // Both opens: [count]'s links and link 1's playing demuxer [first] become the open state.
    void AdoptChainedOpen(DecoderState* s, OggChainCount& count, LinkDemuxer& first);
    // Swaps [b], built whole for link [k], in for the open demuxer and decoder; its first frame pending.
    void AdoptLink(DecoderState* s, size_t k, LinkBuild& b);
    // At the end of a link's stream in plain play: 1 when the next counted link is open, 0 at the end of
    // the counted links (the end reason set), -1 when its rebuild failed or an HTTP link ended short
    // (last_error_ set and latched for every later read until a seek succeeds).
    int AdvanceLink(DecoderState* s);
    // Seeks the open demuxer to [target] frames (within the open link on a chained file) and flushes the
    // decoder, as SeekToFrame always has. False with last_error_ set when the demuxer refuses.
    bool SeekOpenDemuxer(DecoderState* s, int64_t target);
    // SeekToFrame on a chained file: maps the frame to its link, build-then-swap onto another link.
    bool SeekChained(DecoderState* s, int64_t frame_position);

    DecoderState* state_ = nullptr;

    FfmpegStreamInfo stream_info_;
    std::string last_error_;

    void SetError(const std::string& error);

    // Post-seek frame discard target. -1 = no discard pending.
    int64_t discard_target_frame_ = -1;

    // Integer bypass eligibility — settled at open (Law T4).
    // True only for codecs whose native decode format is integer (S16/S32/planar).
    bool integer_eligible_ = false;
    int source_bytes_per_sample_ = 0;  // bytes per sample at source bit depth

    // Reason the end-of-stream arm latched (kEndReason*). Cleared by SeekToFrame.
    int end_reason_ = kEndReasonNone;
};

}  // namespace voxmachina::ffmpeg
