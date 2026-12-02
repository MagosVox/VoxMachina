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

#include "ffmpeg_payload_witness.h"
#include "ffmpeg_open_input.h"

#include <android/log.h>
#include <unistd.h>
#include <cerrno>
#include <cstring>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
}

#define LOG_TAG "FfmpegPayloadWitness"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace voxmachina::ffmpeg {

namespace {

// --- Custom I/O for Android file descriptors ---
// Mirrors FfmpegDecoderWrapper's FdIOContext/fd_read/fd_seek in
// ffmpeg_decoder_wrapper.cpp (see this file's header for why it is
// duplicated rather than shared).

struct FdIOContext {
    int fd = -1;
    int64_t file_size = -1;
};

int fd_read(void* opaque, uint8_t* buf, int buf_size) {
    auto* ctx = static_cast<FdIOContext*>(opaque);
    ssize_t n = ::read(ctx->fd, buf, buf_size);
    if (n == 0) return AVERROR_EOF;
    if (n < 0) return AVERROR(errno);
    return static_cast<int>(n);
}

int64_t fd_seek(void* opaque, int64_t offset, int whence) {
    auto* ctx = static_cast<FdIOContext*>(opaque);
    if (whence == AVSEEK_SIZE) {
        return ctx->file_size;
    }
    int64_t result = ::lseek64(ctx->fd, offset, whence);
    if (result < 0) return AVERROR(errno);
    return result;
}

// 64-bit FNV-1a — see header for the hash-choice rationale.
constexpr uint64_t kFnvOffsetBasis64 = 0xcbf29ce484222325ULL;
constexpr uint64_t kFnvPrime64 = 0x100000001b3ULL;

void FnvAccumulate(uint64_t* hash, const uint8_t* data, int len) {
    uint64_t h = *hash;
    for (int i = 0; i < len; ++i) {
        h ^= static_cast<uint64_t>(data[i]);
        h *= kFnvPrime64;
    }
    *hash = h;
}

}  // namespace

namespace {

// Called for every packet of the selected audio stream, in read order. Returns false to stop the walk,
// which then fails with [*reason_out] as the visitor set it.
using AudioPacketVisitor = bool (*)(void* opaque, const AVStream* stream, const AVPacket* packet,
                                    std::string* reason_out);

// Asked once, after stream selection, whether the walk proceeds over [stream] as opened by the
// demuxer of [fmt_ctx]; on admission it sets [*reparse_out] when the walk must restart from the first
// byte of the data (see [WalkAudioPackets]).
using AudioStreamAdmission = bool (*)(const AVFormatContext* fmt_ctx, const AVStream* stream,
                                      bool* reparse_out, std::string* reason_out);

// The one packet walk, shared by [ComputeAudioPayloadChecksum] and [CountRawStreamSamples]: opens
// [fd] (taking ownership; closed on every path), selects the best audio stream and hands every packet
// of it to [visit] until a clean end of file, without decoding. [admit] may be null. An admission that
// asks to reparse has the walk seek back to the start of the data before its first read, so every
// packet is parsed again after stream info (FFmpeg n7.1 seek.c:602-606: a byte seek flushes the packet
// buffer and closes the parser; seek.c:513-514 clamps byte 0 to the data offset). Returns true only
// at a clean end of file; an open, stream-info or mid-stream read error, a refused stream or a refused
// packet is a failure with [*reason_out] set. Writes no log: each caller decides what a failure writes.
bool WalkAudioPackets(int fd, AudioStreamAdmission admit, AudioPacketVisitor visit, void* opaque,
                      std::string* reason_out) {
    if (fd < 0) {
        // Nothing was opened — no fd to close. Not a jni.fd violation:
        // ownership never transferred because there was never a valid fd.
        *reason_out = "ffmpeg_witness_invalid_fd";
        return false;
    }

    FdIOContext fd_io_ctx;
    fd_io_ctx.fd = fd;
    // Check both lseek64 return values and
    // fail closed rather than silently proceeding with an unknown/wrong
    // file position. A failed SEEK_END previously left file_size at
    // whatever lseek64 returned (a negative errno-derived value handed
    // straight to fd_seek's AVSEEK_SIZE branch as a bogus "size"); a failed
    // SEEK_SET previously left the fd positioned at EOF, so every
    // subsequent fd_read would silently observe 0 bytes and this function
    // would emit a checksum computed over nothing — not a corruption
    // catch, a false "successfully verified" for an unreadable file.
    fd_io_ctx.file_size = ::lseek64(fd, 0, SEEK_END);
    if (fd_io_ctx.file_size < 0) {
        ::close(fd);
        *reason_out = "ffmpeg_witness_lseek_end_failed";
        return false;
    }
    if (::lseek64(fd, 0, SEEK_SET) < 0) {
        ::close(fd);
        *reason_out = "ffmpeg_witness_lseek_set_failed";
        return false;
    }

    const int avio_buf_size = 32 * 1024;
    uint8_t* avio_buffer = static_cast<uint8_t*>(av_malloc(avio_buf_size));
    if (!avio_buffer) {
        ::close(fd);
        *reason_out = "ffmpeg_witness_avio_alloc_failed";
        return false;
    }

    AVIOContext* avio_ctx = avio_alloc_context(
        avio_buffer, avio_buf_size,
        0,  // write_flag = 0 (read-only — demux never writes)
        &fd_io_ctx,
        fd_read, nullptr, fd_seek
    );
    if (!avio_ctx) {
        av_free(avio_buffer);
        ::close(fd);
        *reason_out = "ffmpeg_witness_avio_ctx_alloc_failed";
        return false;
    }

    AVFormatContext* fmt_ctx = avformat_alloc_context();
    if (!fmt_ctx) {
        // avio_buffer ownership: not yet handed to fmt_ctx->pb consumption
        // (see the Close() analogue below) — free the raw buffer directly.
        av_freep(&avio_ctx->buffer);
        avio_context_free(&avio_ctx);
        ::close(fd);
        *reason_out = "ffmpeg_witness_fmt_alloc_failed";
        return false;
    }
    fmt_ctx->pb = avio_ctx;
    // pb is attached BEFORE avformat_open_input()
    // is ever called; this is what makes cleanup()'s avformat_close_input()
    // below double-free-safe. FFmpeg auto-sets AVFMT_FLAG_CUSTOM_IO on a
    // format context whenever a custom AVIOContext is already attached at
    // open time, which tells avformat_close_input() NOT to free fmt_ctx->pb
    // itself — the custom-IO caller (this function, via cleanup()'s explicit
    // avio_context_free) owns that free. A future refactor that attaches pb
    // AFTER open, or that swaps to an avformat_open_input path which itself
    // allocates I/O, would NOT get that flag set, and cleanup()'s explicit
    // avio_context_free(&avio_ctx) after avformat_close_input() would become
    // a double-free of the same AVIOContext. Keep pb-before-open.

    // Local RAII-free cleanup helper — every branch below funnels through
    // here so the fd/avio/fmt_ctx triple is freed exactly once regardless
    // of which failure branch is taken (jni.fd2: every return path closes).
    auto cleanup = [&]() {
        if (fmt_ctx) {
            avformat_close_input(&fmt_ctx);
        }
        if (avio_ctx) {
            // FFmpeg may have internally reallocated the buffer passed to
            // avio_alloc_context; avio_ctx->buffer is the authoritative
            // pointer (mirrors FfmpegDecoderWrapper::Close()'s comment).
            av_freep(&avio_ctx->buffer);
            avio_context_free(&avio_ctx);
        }
        ::close(fd);
    };

    int ret = OpenInputWithProbeRetry(&fmt_ctx, avio_ctx);  // the one open (ffmpeg_open_input.h)
    if (ret < 0) {
        char err_buf[AV_ERROR_MAX_STRING_SIZE];
        av_strerror(ret, err_buf, sizeof(err_buf));
        *reason_out = std::string("ffmpeg_witness_open_input_failed: ") + err_buf;
        // avformat_open_input frees fmt_ctx itself on failure; null it so
        // cleanup()'s avformat_close_input does not touch a freed pointer.
        fmt_ctx = nullptr;
        cleanup();
        return false;
    }

    ret = avformat_find_stream_info(fmt_ctx, nullptr);
    if (ret < 0) {
        char err_buf[AV_ERROR_MAX_STRING_SIZE];
        av_strerror(ret, err_buf, sizeof(err_buf));
        *reason_out = std::string("ffmpeg_witness_find_stream_failed: ") + err_buf;
        cleanup();
        return false;
    }

    const int audio_stream_index = av_find_best_stream(
        fmt_ctx, AVMEDIA_TYPE_AUDIO, -1, -1, nullptr, 0
    );
    if (audio_stream_index < 0) {
        cleanup();
        *reason_out = "ffmpeg_witness_no_audio_stream";
        return false;
    }
    const AVStream* const audio_stream = fmt_ctx->streams[audio_stream_index];
    bool reparse = false;
    if (admit != nullptr && !admit(fmt_ctx, audio_stream, &reparse, reason_out)) {
        cleanup();
        return false;
    }
    if (reparse && av_seek_frame(fmt_ctx, audio_stream_index, 0, AVSEEK_FLAG_BYTE) < 0) {
        cleanup();
        *reason_out = "ffmpeg_witness_reparse_seek_failed";
        return false;
    }

    AVPacket* packet = av_packet_alloc();
    if (!packet) {
        cleanup();
        *reason_out = "ffmpeg_witness_packet_alloc_failed";
        return false;
    }

    bool reached_eof = false;
    bool refused = false;

    for (;;) {
        ret = av_read_frame(fmt_ctx, packet);
        if (ret == AVERROR_EOF) {
            reached_eof = true;
            break;
        }
        if (ret < 0) {
            // Genuine mid-stream demux error — never a false "equal": the
            // caller must see this as unavailable, not as a checksum of
            // whatever was accumulated so far.
            break;
        }

        if (packet->stream_index == audio_stream_index &&
            !visit(opaque, audio_stream, packet, reason_out)) {
            refused = true;
            break;
        }
        av_packet_unref(packet);
    }
    av_packet_unref(packet);
    av_packet_free(&packet);

    if (refused) {
        cleanup();
        return false;
    }
    if (!reached_eof) {
        char err_buf[AV_ERROR_MAX_STRING_SIZE];
        av_strerror(ret, err_buf, sizeof(err_buf));
        *reason_out = std::string("ffmpeg_witness_read_frame_failed: ") + err_buf;
        cleanup();
        return false;
    }

    cleanup();
    return true;
}

bool AccumulatePayload(void* opaque, const AVStream*, const AVPacket* packet, std::string*) {
    if (packet->data != nullptr && packet->size > 0) {
        FnvAccumulate(static_cast<uint64_t*>(opaque), packet->data, packet->size);
    }
    return true;
}

// The streams the count admits: TrueHD, MLP and DTS. A DTS walk reparses from the start: the DTS
// parser states each unit at its own rate (the core's, or the extension substream's) rescaled to the
// demuxer's decoder rate (n7.1 dca_parser.c:335-337, s->duration = av_rescale(duration,
// avctx->sample_rate, sample_rate)), and until stream info has decoded a frame that rate is the
// parser's own (dca_parser.c:335-336; dca_xll.c:1433 and dca_core.c:2171 set the decoded rate). Units
// parsed before that decode, a core-rate 512 on a 96 kHz Master Audio over a 48 kHz core, would count
// half; reparsed after it, every unit counts at the decoded rate, the rate the library stores. DTS is
// counted only under FFmpeg's raw DTS demuxers, "dts" (n7.1 dtsdec.c:137) and "dtshd" (dtshddec.c:168),
// whose byte seek is the generic one the reparse relies on (neither sets read_seek). Under any other
// demuxer (Matroska, MP4, WAV...) a byte seek bypasses the demuxer's own seek and leaves its state
// stale, so the count could come out short or long: a DTS stream there is not counted, and keeps no
// length, as before.
bool AdmitCountedStream(const AVFormatContext* fmt_ctx, const AVStream* stream, bool* reparse_out,
                        std::string* reason_out) {
    const AVCodecID id = stream->codecpar->codec_id;
    if (id == AV_CODEC_ID_TRUEHD || id == AV_CODEC_ID_MLP) return true;
    if (id == AV_CODEC_ID_DTS) {
        const char* const demuxer =
            (fmt_ctx != nullptr && fmt_ctx->iformat != nullptr) ? fmt_ctx->iformat->name : nullptr;
        if (demuxer == nullptr ||
            (std::strcmp(demuxer, "dts") != 0 && std::strcmp(demuxer, "dtshd") != 0)) {
            *reason_out = "ffmpeg_count_dts_not_raw_demuxer";
            return false;
        }
        *reparse_out = true;
        return true;
    }
    *reason_out = "ffmpeg_count_not_counted_codec";
    return false;
}

struct UnitCount {
    int64_t samples = 0;
    int64_t last_unit = 0;
};

// One packet is one unit as the stream's parser cut it: a TrueHD/MLP access unit (n7.1 mlp_parser.c:
// duration = access_unit_size) or a DTS frame (dca_parser.c:229-230, 254-255, 269-270: core blocks
// times 32 for a core-led frame, the extension's sample count for one led by the extension
// substream). Its sample count is the
// parser's. The unit size is the parser's LATEST, read per packet, not the size the packet was cut
// under: a stream whose unit size changes mid-stream (a rate change, at which the decode ends the
// track) counts long, never short. The DTS parser cuts a frame only at the next frame's sync
// (dca_parser.c:167-173), so the last frame of a DTS stream is cut by the end-of-file flush, which then
// closes the parser (n7.1 demux.c:1257-1260): a packet arriving with no parser after a counted unit
// counts as that unit. A packet with no parser count otherwise fails the walk.
bool CountUnit(void* opaque, const AVStream* stream, const AVPacket* packet, std::string* reason_out) {
    if (packet->data == nullptr || packet->size <= 0) return true;
    auto* count = static_cast<UnitCount*>(opaque);
    const AVCodecParserContext* parser = av_stream_get_parser(stream);
    if (parser == nullptr && count->last_unit > 0) {
        count->samples += count->last_unit;
        return true;
    }
    if (parser == nullptr || parser->duration <= 0) {
        *reason_out = "ffmpeg_count_no_unit_size";
        return false;
    }
    count->last_unit = parser->duration;
    count->samples += parser->duration;
    return true;
}

}  // namespace

bool ComputeAudioPayloadChecksum(
    int fd,
    uint64_t* checksum_out,
    std::string* error_out
) {
    uint64_t hash = kFnvOffsetBasis64;
    std::string reason;
    if (!WalkAudioPackets(fd, nullptr, AccumulatePayload, &hash, &reason)) {
        LOGE("%s", reason.c_str());
        if (error_out) *error_out = reason;
        return false;
    }
    *checksum_out = hash;
    if (error_out) error_out->clear();
    return true;
}

bool CountRawStreamSamples(
    int fd,
    int64_t* samples_out,
    std::string* error_out
) {
    UnitCount count;
    std::string reason;
    if (!WalkAudioPackets(fd, AdmitCountedStream, CountUnit, &count, &reason)) {
        if (error_out) *error_out = reason;
        return false;
    }
    const int64_t samples = count.samples;
    if (samples <= 0) {
        if (error_out) *error_out = "ffmpeg_count_no_access_unit";
        return false;
    }
    *samples_out = samples;
    if (error_out) error_out->clear();
    return true;
}

}  // namespace voxmachina::ffmpeg
