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

#include "ffmpeg_decoder_wrapper.h"
#include "ffmpeg_open_input.h"

#include <android/log.h>
#include <unistd.h>
#include <algorithm>
#include <cerrno>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <mutex>
#include <atomic>
#include <vector>

#include "../../util/replay_gain_parser.h"

extern "C" {
#include <libavformat/avformat.h>
#include <libavcodec/avcodec.h>
#include <libavcodec/vorbis_parser.h>
#include <libavcodec/version.h>
#include <libavformat/version.h>
#include <libavutil/opt.h>
#include <libavutil/channel_layout.h>
#include <libavutil/samplefmt.h>
#include <libswresample/swresample.h>
}

#define LOG_TAG "FfmpegDecoder"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace voxmachina::ffmpeg {

// --- Custom I/O for Android file descriptors ---

struct FdIOContext {
    int fd = -1;
    int64_t file_size = -1;
};

static int fd_read(void* opaque, uint8_t* buf, int buf_size) {
    auto* ctx = static_cast<FdIOContext*>(opaque);
    ssize_t n = ::read(ctx->fd, buf, buf_size);
    if (n == 0) return AVERROR_EOF;
    if (n < 0) return AVERROR(errno);
    return static_cast<int>(n);
}

static int64_t fd_seek(void* opaque, int64_t offset, int whence) {
    auto* ctx = static_cast<FdIOContext*>(opaque);
    if (whence == AVSEEK_SIZE) {
        return ctx->file_size;
    }
    int64_t result = ::lseek64(ctx->fd, offset, whence);
    if (result < 0) return AVERROR(errno);
    return result;
}

// --- Custom I/O for Kotlin NetworkInputStream ---

/**
 * Opaque context for the HTTP AVIO layer.
 *
 * Holds the JavaVM* (obtained at OpenFromStream time via env->GetJavaVM) and
 * the numeric streamHandle key into Kotlin's StreamHandleRegistry.
 *
 * Native never holds a JNI global ref to any Kotlin object. The handle is a
 * jlong that Kotlin maps to a NetworkInputStream via ConcurrentHashMap lookup.
 * The inverted-callback pattern: native holds a number; Kotlin owns the reference.
 */
struct HttpIOContext {
    JavaVM* vm = nullptr;
    jlong stream_handle = 0;

    // The prefix replay of an open. [prefix] holds the stream's first
    // bytes, read by the wrapper before FFmpeg's open in stream reads of the size FFmpeg's own first reads
    // ask for; [prefix_reads] holds what each of those reads returned, in order. While [replay_live],
    // FFmpeg's reads are served those reads again, one for one ([replay_read] is the next, [replay_pos]
    // FFmpeg's position in [prefix]), and the stream stands at the prefix's end. Retired when the last is
    // served, by an FFmpeg seek that reaches the stream, by the creation of a byte window, or by the
    // return to the start after a walk fault; after that every read and seek goes to the stream, as on
    // base.
    std::vector<uint8_t> prefix;
    std::vector<int> prefix_reads;
    bool replay_live = false;
    size_t replay_read = 0;
    int64_t replay_pos = 0;

    // True while the wrapper's own repositions during the open (items 13-15) run: a byte window then
    // repositions with the strict seek. False after the open: every reposition uses today's seek.
    bool strict_repositions = false;
};

// File-scope cache for StreamHandleBridge method IDs.
// Populated on first use from any AVIO callback thread.
// Guards: written once (double-checked) under g_bridge_cache_mutex.
// Publication order:
// the initialized flag is std::atomic with acquire/release ordering — the
// prior plain-bool double-checked read was a formal data race (UB, and on
// ARM's weak memory model could observe `true` before the method IDs were
// visible). Release store after populating; acquire loads on the fast path.
static std::mutex g_bridge_cache_mutex;
static std::atomic<bool> g_bridge_cache_initialized{false};
static jclass g_bridge_class_ref = nullptr;  // global ref, never released (process lifetime)
static jmethodID g_bridge_read_mid = nullptr;
static jmethodID g_bridge_seek_mid = nullptr;
// The size, position and strict seek, read by the wrapper itself during an
// Ogg open (never answered to FFmpeg).
static jmethodID g_bridge_length_mid = nullptr;
static jmethodID g_bridge_tell_mid = nullptr;
static jmethodID g_bridge_seek_strict_mid = nullptr;

/**
 * Obtain a JNIEnv* for the current thread.
 *
 * If the thread is already attached to the JVM, returns the existing env.
 * If the thread is detached (e.g. a native FFmpeg worker thread), attaches it
 * as a daemon with name "vox-http-io". Daemon threads are NOT detached after
 * the call — attach-once-per-thread is cheaper than per-call attach/detach.
 *
 * Returns nullptr if attachment fails (highly unlikely; treated as fatal IO error).
 */
static JNIEnv* GetOrAttachEnv(JavaVM* vm) {
    JNIEnv* env = nullptr;
    jint res = vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (res == JNI_OK) {
        return env;
    }
    if (res == JNI_EDETACHED) {
        JavaVMAttachArgs args{};
        args.version = JNI_VERSION_1_6;
        args.name = const_cast<char*>("vox-http-io");
        args.group = nullptr;
        jint attach_res = vm->AttachCurrentThreadAsDaemon(
            reinterpret_cast<JNIEnv**>(&env), &args
        );
        if (attach_res != JNI_OK) return nullptr;
        return env;
    }
    return nullptr;
}

/**
 * Populate the file-scope StreamHandleBridge method-ID cache on first use.
 * Thread-safe via double-checked locking under g_bridge_cache_mutex.
 *
 * Returns true if the cache is populated; false on lookup failure (treated as IO error).
 */
static bool EnsureBridgeCacheInitialized(JNIEnv* env) {
    if (g_bridge_cache_initialized.load(std::memory_order_acquire)) return true;
    std::lock_guard<std::mutex> lock(g_bridge_cache_mutex);
    if (g_bridge_cache_initialized.load(std::memory_order_relaxed)) return true;

    jclass local = env->FindClass(
        "com/voxmachinaaudio/player/network/stream/StreamHandleBridge"
    );
    if (!local) {
        env->ExceptionClear();
        return false;
    }
    jclass global = static_cast<jclass>(env->NewGlobalRef(local));
    env->DeleteLocalRef(local);
    if (!global) return false;

    // static fun streamHandleRead(handle: Long, buf: ByteArray, offset: Int, len: Int): Int
    jmethodID read_mid = env->GetStaticMethodID(global, "streamHandleRead", "(J[BII)I");
    if (!read_mid) {
        env->ExceptionClear();
        env->DeleteGlobalRef(global);
        return false;
    }

    // static fun streamHandleSeek(handle: Long, offset: Long, whence: Int): Long
    jmethodID seek_mid = env->GetStaticMethodID(global, "streamHandleSeek", "(JJI)J");
    if (!seek_mid) {
        env->ExceptionClear();
        env->DeleteGlobalRef(global);
        return false;
    }

    // static fun streamHandleLength(handle: Long): Long
    jmethodID length_mid = env->GetStaticMethodID(global, "streamHandleLength", "(J)J");
    if (!length_mid) {
        env->ExceptionClear();
        env->DeleteGlobalRef(global);
        return false;
    }

    // static fun streamHandleTell(handle: Long): Long
    jmethodID tell_mid = env->GetStaticMethodID(global, "streamHandleTell", "(J)J");
    if (!tell_mid) {
        env->ExceptionClear();
        env->DeleteGlobalRef(global);
        return false;
    }

    // static fun streamHandleSeekStrict(handle: Long, offset: Long): Long
    jmethodID seek_strict_mid = env->GetStaticMethodID(global, "streamHandleSeekStrict", "(JJ)J");
    if (!seek_strict_mid) {
        env->ExceptionClear();
        env->DeleteGlobalRef(global);
        return false;
    }

    g_bridge_class_ref = global;
    g_bridge_read_mid = read_mid;
    g_bridge_seek_mid = seek_mid;
    g_bridge_length_mid = length_mid;
    g_bridge_tell_mid = tell_mid;
    g_bridge_seek_strict_mid = seek_strict_mid;
    // Release store: publishes the writes above to any acquire reader.
    g_bridge_cache_initialized.store(true, std::memory_order_release);
    return true;
}

/**
 * One read from the HTTP stream itself (the body of the AVIO read callback, shared with the
 * wrapper's own reads during an Ogg open).
 *
 * Called from whatever thread is running the decode loop.
 * Obtains a JNIEnv* (attaching as daemon if needed), calls
 * StreamHandleBridge.streamHandleRead via static JNI.
 *
 * Return contract (the stream's -1 and -2 mapped):
 *   >= 0   bytes read
 *   AVERROR_EOF   the stream returned -1 from read
 *   AVERROR(EIO)  error sentinel -2 from bridge, or exception
 */
static int StreamRead(HttpIOContext* ctx, uint8_t* buf, int buf_size) {
    JNIEnv* env = GetOrAttachEnv(ctx->vm);
    if (!env) return AVERROR(EIO);

    if (!EnsureBridgeCacheInitialized(env)) return AVERROR(EIO);

    // Allocate a managed byte array; copy result into FFmpeg's buf
    jbyteArray jbuf = env->NewByteArray(static_cast<jsize>(buf_size));
    if (!jbuf) {
        env->ExceptionClear();
        return AVERROR(EIO);
    }

    jint result = env->CallStaticIntMethod(
        g_bridge_class_ref, g_bridge_read_mid,
        ctx->stream_handle,
        jbuf,
        static_cast<jint>(0),
        static_cast<jint>(buf_size)
    );
    // Pending-exception rule:
    // a pending exception makes CallStaticIntMethod return 0 — which FFmpeg
    // reads as neither EOF nor error, and several demuxer loops retry a 0-byte
    // read indefinitely. Check-and-clear MUST convert to a hard EIO, never
    // fall through with the undefined 0.
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        env->DeleteLocalRef(jbuf);
        return AVERROR(EIO);
    }

    // Bounds clamp: never trust result <= buf_size by contract
    // alone — a violation would make GetByteArrayRegion throw and copy NOTHING
    // while we return `result`, feeding FFmpeg uninitialized bytes (a silent
    // WL-21 breach). Refuse loudly instead.
    if (result > buf_size) {
        env->DeleteLocalRef(jbuf);
        return AVERROR(EIO);
    }

    if (result > 0) {
        env->GetByteArrayRegion(jbuf, 0, result, reinterpret_cast<jbyte*>(buf));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            env->DeleteLocalRef(jbuf);
            return AVERROR(EIO);
        }
    }
    env->DeleteLocalRef(jbuf);

    if (result == -1) return AVERROR_EOF;
    if (result < -1) return AVERROR(EIO);
    return result;
}

/**
 * One seek of the HTTP stream itself, today's seek (NetworkInputStream.seek, by
 * StreamHandleBridge.streamHandleSeek); the body of the AVIO seek callback after AVSEEK_SIZE.
 *
 * Return contract:
 *   >= 0    new byte position
 *   AVERROR(EIO)  seek failed or unsupported
 */
static int64_t StreamSeek(HttpIOContext* ctx, int64_t offset, int whence) {
    JNIEnv* env = GetOrAttachEnv(ctx->vm);
    if (!env) return AVERROR(EIO);

    if (!EnsureBridgeCacheInitialized(env)) return AVERROR(EIO);

    jlong result = env->CallStaticLongMethod(
        g_bridge_class_ref, g_bridge_seek_mid,
        ctx->stream_handle,
        static_cast<jlong>(offset),
        static_cast<jint>(whence)
    );
    // A pending exception → CallStaticLongMethod
    // returned 0 (a VALID position) — convert to hard EIO, never a lie.
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return AVERROR(EIO);
    }

    if (result == -1L) return AVERROR(EIO);
    return static_cast<int64_t>(result);
}

// Calls one of the bridge's Long-returning methods taking (handle) or (handle, offset). -1 on any failure,
// a pending exception included.
enum class BridgeLongCall { kLength, kTell, kSeekStrict };

static int64_t CallBridgeLong(HttpIOContext* ctx, BridgeLongCall call, int64_t offset) {
    JNIEnv* env = GetOrAttachEnv(ctx->vm);
    if (!env || !EnsureBridgeCacheInitialized(env)) return -1;
    jlong result = -1;
    switch (call) {
        case BridgeLongCall::kLength:
            result = env->CallStaticLongMethod(g_bridge_class_ref, g_bridge_length_mid, ctx->stream_handle);
            break;
        case BridgeLongCall::kTell:
            result = env->CallStaticLongMethod(g_bridge_class_ref, g_bridge_tell_mid, ctx->stream_handle);
            break;
        case BridgeLongCall::kSeekStrict:
            result = env->CallStaticLongMethod(g_bridge_class_ref, g_bridge_seek_strict_mid,
                                               ctx->stream_handle, static_cast<jlong>(offset));
            break;
    }
    // A pending exception makes the call return 0, a valid figure: refuse it.
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return -1;
    }
    return result < 0 ? -1 : static_cast<int64_t>(result);
}

// The stream's size (NetworkInputStream.contentLength), -1 when unknown. Read by the wrapper only; never
// answered to FFmpeg.
static int64_t StreamLength(HttpIOContext* ctx) {
    return CallBridgeLong(ctx, BridgeLongCall::kLength, 0);
}

// The position of the stream's next read (NetworkInputStream.currentPosition), -1 on failure.
static int64_t StreamTell(HttpIOContext* ctx) {
    return CallBridgeLong(ctx, BridgeLongCall::kTell, 0);
}

// The strict seek (NetworkInputStream.seekStrict): [offset] on success, -1 when refused or failed; the
// stream's position is then read back with StreamTell.
static int64_t StreamSeekStrict(HttpIOContext* ctx, int64_t offset) {
    return CallBridgeLong(ctx, BridgeLongCall::kSeekStrict, offset);
}

/**
 * AVIO read callback for HTTP streams.
 *
 * While the prefix replay is live (HttpIOContext), each read is served the next of the peek's stream
 * reads, whole: the same bytes and the same count that read returned. The peek made those reads with
 * the size FFmpeg asks for (ReadPrefixTo), so FFmpeg's first reads return exactly what they return on
 * base for any chunking of the stream, its buffer fills as on base, and its later reads and seeks reach
 * the stream at the same offsets. A read asking for less than the next one holds is served the part
 * that fits and the rest at the following read. Serving the last retires the replay. Otherwise one
 * stream read (StreamRead), as on base. The peek's reads go to the stream directly and never reach
 * FFmpeg.
 */
static int http_read(void* opaque, uint8_t* buf, int buf_size) {
    auto* ctx = static_cast<HttpIOContext*>(opaque);
    if (ctx->replay_live && buf_size > 0) {
        int64_t read_end = 0;  // where the next replayed read ends in the prefix
        for (size_t i = 0; i <= ctx->replay_read; ++i) read_end += ctx->prefix_reads[i];
        const int n = static_cast<int>(std::min<int64_t>(read_end - ctx->replay_pos, buf_size));
        std::memcpy(buf, ctx->prefix.data() + ctx->replay_pos, static_cast<size_t>(n));
        ctx->replay_pos += n;
        if (ctx->replay_pos == read_end && ++ctx->replay_read == ctx->prefix_reads.size()) {
            ctx->replay_live = false;
        }
        return n;
    }
    return StreamRead(ctx, buf, buf_size);
}

/**
 * AVIO seek callback for HTTP streams.
 *
 * Maps FFmpeg's (offset, whence) to NetworkInputStream.seek(byteOffset).
 * AVSEEK_SIZE is not answered (AVERROR(EIO)): FFmpeg is never told the stream's
 * size on this path, so it states no length where the container needs a size
 * for one (an Ogg file among them) and reads sequentially. The wrapper itself
 * may read the size (StreamLength) for the chained-Ogg check of the open.
 *
 * Every seek goes to the stream, as on base. While the prefix replay is live, a seek retires it, unless
 * it failed and left the stream at the prefix's end, where the replay's remaining reads still follow.
 *
 * Return contract:
 *   >= 0    new byte position
 *   AVERROR(EIO)  seek failed or unsupported
 */
static int64_t http_seek(void* opaque, int64_t offset, int whence) {
    auto* ctx = static_cast<HttpIOContext*>(opaque);

    if (whence == AVSEEK_SIZE) return AVERROR(EIO);

    if (ctx->replay_live) {
        const auto prefix_end = static_cast<int64_t>(ctx->prefix.size());
        const int64_t result = StreamSeek(ctx, offset, whence);
        if (result >= 0 || StreamTell(ctx) != prefix_end) ctx->replay_live = false;
        return result;
    }
    return StreamSeek(ctx, offset, whence);
}

// --- Shared Opus ReplayGain NaN-guard ---

/**
 * Apply the Opus ReplayGain NaN-guard to [info].
 *
 * FFmpeg applies the Opus ID header output_gain automatically per RFC 7845.
 * Reading and applying R128_TRACK_GAIN on top would double-attenuate.
 * This helper forces all four RG fields to NaN for Opus regardless of tags.
 *
 * Called from both OpenFromFd and OpenFromStream after avformat_find_stream_info,
 * via the shared helper so the logic is never duplicated.
 *
 * For non-Opus codecs: this function is a no-op (returns immediately).
 */
static void ApplyOpusReplayGainGuard(voxmachina::ffmpeg::FfmpegStreamInfo& info) {
    if (info.codec_name != "opus") return;
    info.rg_track_gain_db     = NAN;
    info.rg_album_gain_db     = NAN;
    info.rg_track_peak_linear = NAN;
    info.rg_album_peak_linear = NAN;
}

// --- Chained Ogg: the link map and byte windows ---
//
// FFmpeg n7.1's Ogg demuxer rebinds its one stream at a join between links, and after a seek it cannot
// return to an earlier link. A chained Ogg file is therefore mapped at open (one entry per link, by byte
// range) and every link is decoded by its own demuxer over a byte window that ends at its link: no
// demuxer ever reads past a join. Everything here is used only when the map holds two or more links.

// The largest Ogg page: a 27-byte header, 255 lacing values, 255 segments of 255 bytes.
constexpr int64_t kOggMaxPageBytes = 27 + 255 + 255 * 255;  // 65,307
// The longest head group of beginning-of-stream pages the HTTP peek holds (item 11).
constexpr size_t kOggPeekCap = 256 * 1024;
// The AVIO buffer of every demuxer the wrapper opens, as both opens use.
constexpr int kAvioBufferBytes = 32 * 1024;

// One link's byte range in the file: [begin, end).
struct OggLinkSpan {
    int64_t begin = 0;
    int64_t end = 0;
};

// One counted link: its bytes, its first frame in the file, its length in frames (what it delivers when it
// plays alone, counted from its pages: CountLinks) and the bit rate its open stated (link 1's only is read;
// a later link's light open is unsized and states none).
struct OggLink {
    OggLinkSpan span;
    int64_t first_frame = 0;
    int64_t frames = 0;
    int64_t bit_rate = 0;
};

// One Ogg page header.
struct OggPageHead {
    uint8_t type = 0;      // header_type: 0x01 continued packet, 0x02 beginning of stream, 0x04 end of stream
    uint32_t serial = 0;
    uint32_t sequence = 0;  // the page sequence number within its stream
    int64_t granule = -1;  // the granule position (-1: no packet ends on the page)
    int64_t size = 0;      // the whole page: header, lacing values, body
};

// Parses the page header at [p], with [avail] bytes there. 1: parsed; 0: more bytes needed (then
// [need] is how many in all); -1: not a valid page header (capture pattern or version).
static int ParseOggPageHead(const uint8_t* p, size_t avail, OggPageHead& out, size_t* need = nullptr) {
    if (avail >= 5 && (std::memcmp(p, "OggS", 4) != 0 || p[4] != 0)) return -1;
    if (avail < 27) {
        if (need) *need = 27;
        return avail >= 4 && std::memcmp(p, "OggS", 4) != 0 ? -1 : 0;
    }
    const size_t segments = p[26];
    if (avail < 27 + segments) {
        if (need) *need = 27 + segments;
        return 0;
    }
    int64_t body = 0;
    for (size_t i = 0; i < segments; ++i) body += p[27 + i];
    out.type = p[5];
    uint64_t granule = 0;
    for (int i = 7; i >= 0; --i) granule = (granule << 8) | p[6 + i];
    out.granule = static_cast<int64_t>(granule);
    out.serial = static_cast<uint32_t>(p[14]) | (static_cast<uint32_t>(p[15]) << 8) |
                 (static_cast<uint32_t>(p[16]) << 16) | (static_cast<uint32_t>(p[17]) << 24);
    out.sequence = static_cast<uint32_t>(p[18]) | (static_cast<uint32_t>(p[19]) << 8) |
                   (static_cast<uint32_t>(p[20]) << 16) | (static_cast<uint32_t>(p[21]) << 24);
    out.size = 27 + static_cast<int64_t>(segments) + body;
    return 1;
}

// The serial of the last page in [buf], the final bytes of a file: scanning backward for the capture
// pattern, the first hit whose header is valid (version 0) and whose page ends exactly where [buf] ends.
static bool FindLastOggPageSerial(const uint8_t* buf, size_t len, uint32_t& serial) {
    if (len < 27) return false;
    for (size_t i = len - 27 + 1; i-- > 0;) {
        if (buf[i] != 'O') continue;
        OggPageHead head;
        if (ParseOggPageHead(buf + i, len - i, head) == 1 && head.size == static_cast<int64_t>(len - i)) {
            serial = head.serial;
            return true;
        }
    }
    return false;
}

// The most leading bytes of a packet the link's length count reads: an Opus TOC needs 2, a Vorbis mode 1,
// a FLAC frame header up to its block size 13 (sync and codes 4, the coded frame or sample number at
// most 7, an explicit block size at most 2).
constexpr int kOggPacketHeadBytes = 13;

// The OpusHead pre-skip field: 16 bits, little-endian, at bytes 10-11 of the extradata (RFC 7845 5.1).
constexpr int kOpusHeadPreSkipOffset = 10;

// Bounds that keep every count of a hostile file inside int64: the most links a map holds (far above any
// real chain; past it the file takes today's path), the largest granule a count reads (FFmpeg n7.1
// oggparseopus.c refuses a granule above 2^62 too), and the most frames a link, or the whole chain, may
// count (2^40, over 290 days at 44.1 kHz).
constexpr size_t kOggMaxLinks = 4096;
constexpr int64_t kOggMaxGranule = int64_t{1} << 62;
constexpr int64_t kOggMaxCountedFrames = int64_t{1} << 40;

// The rules this file copies from FFmpeg n7.1 (the Ogg link counts, ExactOggLinkFrames and
// ExactOggFlacLinkFrames; the Opus pre-skip cure of a seek build, BuildLink; and the Musepack SV8 length
// correction, CorrectStatedLength) were read from that release's source and hold only for it. Another
// FFmpeg must fail the build here until each is read again in its source.
static_assert(LIBAVFORMAT_VERSION_MAJOR == 61 && LIBAVFORMAT_VERSION_MINOR == 7 &&
                  LIBAVFORMAT_VERSION_MICRO == 100,
              "libavformat is not FFmpeg n7.1 (61.7.100): the Ogg link counts, the Opus seek pre-skip cure and "
              "the SV8 length correction copy n7.1's rules and must be read again in the new source");
static_assert(LIBAVCODEC_VERSION_MAJOR == 61 && LIBAVCODEC_VERSION_MINOR == 19 &&
                  LIBAVCODEC_VERSION_MICRO == 100,
              "libavcodec is not FFmpeg n7.1 (61.19.100): the Ogg link counts, the Opus seek pre-skip cure and "
              "the SV8 length correction copy n7.1's rules and must be read again in the new source");

// One packet of a logical stream, as the link's length count needs it: where its first byte lies in the
// file, how many of its bytes lie on its first page, and (when the page's body was at hand) its first
// bytes, up to kOggPacketHeadBytes.
struct OggPacketRef {
    int64_t offset = -1;
    int64_t first_page_bytes = 0;
    int have = 0;  // how many of [bytes] are known
    uint8_t bytes[kOggPacketHeadBytes] = {};
};

// A completed packet and the sequence number (within its stream) of the page it completed on.
struct OggDonePacket {
    OggPacketRef ref;
    int64_t page = 0;
};

// A page of a stream on which packets completed, with its granule and end-of-stream flag.
struct OggDonePage {
    int64_t page = 0;
    int64_t granule = -1;
    bool eos = false;
};

// What the exact length of a link needs from one logical stream of it (I4),
// kept from the pages as they pass: the packets that complete through the first page whose granule is
// above 0 (the head: the header packets, whose pages carry granule 0, then the first audio page, P1, with
// every packet completing on it), and the last page that completes packets (the tail), with the packet
// completed before it and the granule of the last page before it that carries one. Packet boundaries
// follow the lacing values. [sequence_gap] marks a page sequence number that does not follow its
// predecessor's: a page is missing.
struct OggSerialTrack {
    // The most packets the head keeps; a stream whose first granule above 0 comes later is not counted.
    static constexpr size_t kMaxHeadPackets = 1024;

    uint32_t serial = 0;
    bool bad = false;
    bool sequence_gap = false;
    uint32_t next_sequence = 0;
    int64_t pages = 0;
    OggPacketRef open;
    bool open_valid = false;
    bool open_on_this_page = false;

    std::vector<OggDonePacket> head;
    std::vector<OggDonePage> head_pages;
    bool head_closed = false;

    std::vector<OggPacketRef> tail;
    OggDonePage tail_page;
    OggPacketRef tail_before;
    bool tail_before_valid = false;
    int64_t tail_granule_before = -1;

    OggPacketRef last_done;
    bool last_done_valid = false;
    int64_t latest_granule = -1;

    // The packets completing on the page being read; kept between pages for its capacity, and swapped
    // into [tail] when they are the last page's.
    std::vector<OggPacketRef> done;

    // [header] is the page's header with its lacing table; [body] its body, or null when only the header
    // was read.
    void OnPage(int64_t offset, const OggPageHead& h, const uint8_t* header, const uint8_t* body) {
        if (pages > 0 && h.sequence != next_sequence) sequence_gap = true;
        next_sequence = h.sequence + 1;
        const int64_t seq = pages++;
        const int nseg = header[26];
        const uint8_t* lacing = header + 27;
        const int64_t body_offset = offset + 27 + nseg;
        const bool continued = (h.type & 0x01) != 0;
        if (continued != open_valid) bad = true;  // a lost packet: the length cannot be counted
        done.clear();
        int64_t pos = 0;
        int64_t open_start = 0;
        if (open_valid) open_on_this_page = false;
        auto capture = [&](OggPacketRef& ref, int64_t start) {
            if (!body || ref.have > 0) return;
            ref.have = static_cast<int>(std::min<int64_t>(kOggPacketHeadBytes, ref.first_page_bytes));
            for (int i = 0; i < ref.have; ++i) ref.bytes[i] = body[start + i];
        };
        for (int s = 0; s < nseg; ++s) {
            const int len = lacing[s];
            if (!open_valid) {
                open = OggPacketRef{};
                open.offset = body_offset + pos;
                open_valid = true;
                open_on_this_page = true;
                open_start = pos;
            }
            if (open_on_this_page) open.first_page_bytes += len;
            pos += len;
            if (len < 255) {
                if (open_on_this_page) capture(open, open_start);
                done.push_back(open);
                open_valid = false;
                open_on_this_page = false;
            }
        }
        if (open_valid && open_on_this_page) capture(open, open_start);

        const bool eos = (h.type & 0x04) != 0;
        if (!head_closed && head.size() <= kMaxHeadPackets) {
            for (const OggPacketRef& ref : done) head.push_back({ref, seq});
            if (!done.empty()) head_pages.push_back({seq, h.granule, eos});
            if (!done.empty() && h.granule > 0 && head.size() <= kMaxHeadPackets) head_closed = true;
        }
        if (!done.empty()) {
            tail_before = last_done;
            tail_before_valid = last_done_valid;
            tail_granule_before = latest_granule;
            tail_page = {seq, h.granule, eos};
            last_done = done.back();
            last_done_valid = true;
            tail.swap(done);
        }
        if (h.granule != -1) latest_granule = h.granule;
    }
};

// The streams of one link, by serial.
struct OggLinkTracks {
    std::vector<OggSerialTrack> streams;

    OggSerialTrack* Find(uint32_t serial) {
        for (OggSerialTrack& t : streams) {
            if (t.serial == serial) return &t;
        }
        return nullptr;
    }
};

// The link map with what each link's length count needs.
struct OggChainMap {
    std::vector<OggLinkSpan> spans;
    std::vector<OggLinkTracks> tracks;  // one per span
};

// Builds the link map from the pages of a file, in order. A new link starts at a beginning-of-stream
// page that follows a page that is not one; every such page contiguous at a link's head belongs to it.
// Every page is also handed to its stream's track ([header] with its lacing table always; [body] when it
// was read).
class OggLinkMapBuilder {
public:
    void OnPage(int64_t offset, const OggPageHead& head, const uint8_t* header, const uint8_t* body) {
        const bool bos = (head.type & 0x02) != 0;
        if (map_.spans.empty() && !bos) bad_ = true;
        if (bad_) return;
        if (bos && (map_.spans.empty() || after_data_)) {
            if (map_.spans.size() == kOggMaxLinks) {
                bad_ = true;  // more links than any real chain: today's path
                return;
            }
            if (!map_.spans.empty()) map_.spans.back().end = offset;
            map_.spans.push_back({offset, offset});
            map_.tracks.emplace_back();
        }
        after_data_ = !bos;
        end_ = offset + head.size;
        OggLinkTracks& link = map_.tracks.back();
        OggSerialTrack* track = link.Find(head.serial);
        if (!track) {
            link.streams.emplace_back();
            track = &link.streams.back();
            track->serial = head.serial;
            if (!bos) track->bad = true;  // a stream that did not begin in this link's head group
        }
        track->OnPage(offset, head, header, body);
    }
    bool bad() const { return bad_; }
    OggChainMap Finish() {
        if (bad_) return {};
        if (!map_.spans.empty()) map_.spans.back().end = end_;
        return std::move(map_);
    }

private:
    OggChainMap map_;
    bool after_data_ = false;
    bool bad_ = false;
    int64_t end_ = 0;
};

// Reads exactly [len] bytes at [offset] with pread (the fd's own offset never moves).
static bool PreadExactly(int fd, uint8_t* buf, size_t len, int64_t offset) {
    size_t done = 0;
    while (done < len) {
        const ssize_t n = ::pread64(fd, buf + done, len - done, offset + static_cast<int64_t>(done));
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return false;
        done += static_cast<size_t>(n);
    }
    return true;
}

// Reads and parses the page header at [offset] of a file of [size] bytes into [buf] (the header with its
// lacing table). False on a short read, a read error, an invalid header, or a page that runs past the end
// of the file.
static bool PreadOggPageHead(int fd, int64_t offset, int64_t size, OggPageHead& head, uint8_t (&buf)[27 + 255]) {
    const auto avail = static_cast<size_t>(std::min<int64_t>(sizeof(buf), size - offset));
    if (avail < 27 || !PreadExactly(fd, buf, avail, offset)) return false;
    return ParseOggPageHead(buf, avail, head) == 1 && offset + head.size <= size;
}

// Items 1-2 on an fd: the tail check, then (chained files only) the link map. Returns the map; fewer than
// two spans (a single-link file, a reused serial, any fault) means today's path. Reads with pread only, so
// the fd's offset is never moved. The map hops the page headers and reads no body; the few packet bytes
// a link's length count needs are read later (FillPacketBytes).
static OggChainMap MapChainedOggFd(int fd, int64_t size) {
    if (size < 27) return {};
    uint8_t buf[27 + 255];
    // The head group: every beginning-of-stream page contiguous at the start.
    std::vector<uint32_t> head_serials;
    int64_t offset = 0;
    for (;;) {
        OggPageHead head;
        if (offset >= size || !PreadOggPageHead(fd, offset, size, head, buf)) return {};
        if (!(head.type & 0x02)) break;
        head_serials.push_back(head.serial);
        offset += head.size;
    }
    if (head_serials.empty()) return {};
    // The last page: a backward scan over the last 65,307 bytes.
    const auto tail_len = static_cast<size_t>(std::min<int64_t>(size, kOggMaxPageBytes));
    std::vector<uint8_t> tail(tail_len);
    uint32_t last_serial = 0;
    if (!PreadExactly(fd, tail.data(), tail_len, size - static_cast<int64_t>(tail_len)) ||
        !FindLastOggPageSerial(tail.data(), tail_len, last_serial)) {
        return {};
    }
    if (std::find(head_serials.begin(), head_serials.end(), last_serial) != head_serials.end()) return {};
    // The map: hop the page headers across the file, skipping each body.
    OggLinkMapBuilder builder;
    for (offset = 0; offset < size;) {
        OggPageHead head;
        if (!PreadOggPageHead(fd, offset, size, head, buf)) return {};
        builder.OnPage(offset, head, buf, nullptr);
        offset += head.size;
    }
    return builder.Finish();
}

// The page walk over a stream's bytes, fed in order from offset 0 (item 14): each page is gathered whole
// and handed to the builder with its body.
class OggPageFeed {
public:
    explicit OggPageFeed(OggLinkMapBuilder& builder) : builder_(builder) {}

    void Feed(const uint8_t* p, size_t n) {
        while (n > 0 && !bad_) {
            if (page_.empty()) page_start_ = offset_;
            OggPageHead head;
            size_t need = 27;
            int parsed = page_.empty() ? 0 : ParseOggPageHead(page_.data(), page_.size(), head, &need);
            if (parsed == 1) need = static_cast<size_t>(head.size);
            if (parsed < 0) {
                bad_ = true;
                break;
            }
            const size_t take = std::min(need - page_.size(), n);
            page_.insert(page_.end(), p, p + take);
            p += take;
            n -= take;
            offset_ += static_cast<int64_t>(take);
            parsed = ParseOggPageHead(page_.data(), page_.size(), head, &need);
            if (parsed < 0) {
                bad_ = true;
                break;
            }
            if (parsed == 1 && page_.size() == static_cast<size_t>(head.size)) {
                const uint8_t* body = page_.data() + 27 + page_[26];
                builder_.OnPage(page_start_, head, page_.data(), body);
                page_.clear();
            }
        }
    }
    bool bad() const { return bad_ || builder_.bad(); }
    bool at_page_boundary() const { return page_.empty(); }
    int64_t offset() const { return offset_; }

private:
    OggLinkMapBuilder& builder_;
    std::vector<uint8_t> page_;
    int64_t offset_ = 0;
    int64_t page_start_ = 0;
    bool bad_ = false;
};

// Reads from the stream into the prefix until it holds at least [n] bytes. Each read is one stream read
// of kAvioBufferBytes, the size of the open's AVIO buffer (OpenFromStream), which is what FFmpeg n7.1
// asks for at each of its first reads: aviobuf.c fill_buffer refills from the buffer's start, asking for
// the whole buffer, whenever the buffer holds any bytes, and the probe's rewind
// (ffio_rewind_with_probe_data) keeps the buffer at that size. Each read's count is kept for the
// replay. False at the end of the stream, on a read error or on an empty read, none of which is kept;
// the bytes read before are kept either way.
static bool ReadPrefixTo(HttpIOContext* ctx, size_t n) {
    while (ctx->prefix.size() < n) {
        const size_t at = ctx->prefix.size();
        ctx->prefix.resize(at + kAvioBufferBytes);
        const int got = StreamRead(ctx, ctx->prefix.data() + at, kAvioBufferBytes);
        ctx->prefix.resize(at + static_cast<size_t>(std::max(got, 0)));
        if (got <= 0) return false;
        ctx->prefix_reads.push_back(got);
    }
    return true;
}

// Item 11: the peek. Reads the stream's first bytes (ReadPrefixTo: one read, or more until 4 bytes are
// held) and, when they begin with the Ogg capture pattern, on through the head group of
// beginning-of-stream pages (through the header of the first page that is not one), at most kOggPeekCap
// bytes, keeping whatever the last read brought past them. The replay is then live, unless no read
// returned anything. True only when the head group was read whole, with its serials in [head_serials].
static bool PeekStreamPrefix(HttpIOContext* ctx, std::vector<uint32_t>& head_serials) {
    ctx->prefix.clear();
    ctx->prefix_reads.clear();
    ctx->replay_read = 0;
    ctx->replay_pos = 0;
    const bool held = ReadPrefixTo(ctx, 4);
    ctx->replay_live = !ctx->prefix_reads.empty();
    if (!held || std::memcmp(ctx->prefix.data(), "OggS", 4) != 0) return false;
    size_t page = 0;
    for (;;) {
        if (page + 27 > kOggPeekCap || !ReadPrefixTo(ctx, page + 27)) return false;
        OggPageHead head;
        size_t need = 27;
        int parsed = ParseOggPageHead(ctx->prefix.data() + page, ctx->prefix.size() - page, head, &need);
        if (parsed < 0) return false;
        if (!(ctx->prefix[page + 5] & 0x02)) return !head_serials.empty();
        if (parsed == 0) {
            if (page + need > kOggPeekCap || !ReadPrefixTo(ctx, page + need)) return false;
            parsed = ParseOggPageHead(ctx->prefix.data() + page, ctx->prefix.size() - page, head, &need);
            if (parsed != 1) return false;
        }
        const size_t end = page + static_cast<size_t>(head.size);
        if (end > kOggPeekCap || !ReadPrefixTo(ctx, end)) return false;
        head_serials.push_back(head.serial);
        page = end;
    }
}

// Item 13's one rule for every failure: when the stream stands at the prefix's end the file takes today's
// path (0); else one strict request back to it: today's path if that succeeds, the open fails (-1) if not.
static int RestoreToPrefixEnd(HttpIOContext* ctx) {
    const auto prefix_end = static_cast<int64_t>(ctx->prefix.size());
    if (StreamTell(ctx) == prefix_end) return 0;
    return StreamSeekStrict(ctx, prefix_end) >= 0 ? 0 : -1;
}

// Item 14's rule for a fault after the tail check (the walk, a light open): the replay is retired and one
// strict request returns the stream to the start: today's path (0) if it succeeds, the open fails (-1)
// if not.
static int ReturnStreamToStart(HttpIOContext* ctx) {
    ctx->replay_live = false;
    return StreamSeekStrict(ctx, 0) >= 0 ? 0 : -1;
}

// Items 12-14 over HTTP, after a peek that read a whole head group. Returns 1 with the link map (two or
// more spans; the walk hands every page to the map with its body, so the length count needs no further
// read) and the stream at its end; 0 for today's path, with the stream at the prefix's end (replay
// live) or, after a walk fault, at the start (replay retired); -1 when the stream was displaced and
// could not be brought back (the open fails).
static int MapChainedOggStream(HttpIOContext* ctx, const std::vector<uint32_t>& head_serials,
                               OggChainMap& map) {
    const int64_t size = StreamLength(ctx);
    if (size < 0) return 0;
    const auto prefix_end = static_cast<int64_t>(ctx->prefix.size());

    // The tail check: one strict request from max(prefix end, size - 65,307), read to the end of its body.
    std::vector<uint8_t> scan;
    if (size > prefix_end) {
        const int64_t start = std::max(prefix_end, size - kOggMaxPageBytes);
        if (StreamSeekStrict(ctx, start) < 0) return RestoreToPrefixEnd(ctx);
        // When the tail starts at the prefix's end, the prefix's bytes precede it: the last page may begin
        // inside the prefix.
        if (start == prefix_end) scan = ctx->prefix;
        const size_t expected = static_cast<size_t>(size - start);
        const size_t base = scan.size();
        scan.resize(base + expected + 1);
        size_t got = 0;
        for (;;) {
            const int n = StreamRead(ctx, scan.data() + base + got, static_cast<int>(expected + 1 - got));
            if (n == AVERROR_EOF) break;
            if (n <= 0) return RestoreToPrefixEnd(ctx);
            got += static_cast<size_t>(n);
            if (got > expected) return RestoreToPrefixEnd(ctx);  // the body is longer than the stated size
        }
        if (got != expected) return RestoreToPrefixEnd(ctx);
        scan.resize(base + got);
    } else {
        scan = ctx->prefix;  // the size is within the prefix: the verdict comes from it, with no request
    }
    uint32_t last_serial = 0;
    if (!FindLastOggPageSerial(scan.data(), scan.size(), last_serial)) {
        return size > prefix_end ? RestoreToPrefixEnd(ctx) : 0;
    }
    const bool one_link =
        std::find(head_serials.begin(), head_serials.end(), last_serial) != head_serials.end();
    // The resume: one strict request back to the prefix's end, so that FFmpeg still reads the prefix first.
    if (size > prefix_end && StreamSeekStrict(ctx, prefix_end) < 0) return RestoreToPrefixEnd(ctx);
    if (one_link) return 0;

    // The walk (chained files only): from the resumed position to the end of the body.
    OggLinkMapBuilder builder;
    OggPageFeed feed(builder);
    feed.Feed(ctx->prefix.data(), ctx->prefix.size());
    // Reads of the AVIO buffer's size: a stream read returns far less than that (8 KB is typical), and
    // the bridge allocates a byte array of the size asked for at every call.
    std::vector<uint8_t> buf(kAvioBufferBytes);
    while (!feed.bad()) {
        const int n = StreamRead(ctx, buf.data(), static_cast<int>(buf.size()));
        if (n == AVERROR_EOF) break;
        if (n <= 0) return ReturnStreamToStart(ctx);
        feed.Feed(buf.data(), static_cast<size_t>(n));
    }
    if (feed.bad() || !feed.at_page_boundary() || feed.offset() != size) return ReturnStreamToStart(ctx);
    map = builder.Finish();
    if (map.spans.size() < 2) {
        map = OggChainMap{};
        return ReturnStreamToStart(ctx);
    }
    return 1;
}

// One byte window (items 5, 15, 16): FFmpeg sees [base, base + length) of the file as a whole file. Over
// an fd it reads with pread at its own cursor; over HTTP it reads the one stream, repositioning only when
// a read has bytes left and the stream does not already stand at (base + cursor). Every read is clamped
// to the window's end, where it returns end of stream without touching the backing. Seeks only move the
// cursor. A sized window answers AVSEEK_SIZE with its length and SEEK_END within it; an unsized one
// refuses both, so FFmpeg finds no size and makes no tail scan.
struct WindowIO {
    int fd = -1;
    HttpIOContext* http = nullptr;
    int64_t base = 0;
    int64_t length = 0;
    int64_t cursor = 0;
    bool sized = true;
};

static int window_read(void* opaque, uint8_t* buf, int buf_size) {
    auto* w = static_cast<WindowIO*>(opaque);
    const int64_t left = w->length - w->cursor;
    if (left <= 0 || buf_size <= 0) return AVERROR_EOF;
    const int want = static_cast<int>(std::min<int64_t>(left, buf_size));
    const int64_t at = w->base + w->cursor;
    int n = 0;
    if (w->http) {
        if (StreamTell(w->http) != at) {
            const int64_t moved = w->http->strict_repositions ? StreamSeekStrict(w->http, at)
                                                              : StreamSeek(w->http, at, SEEK_SET);
            if (moved < 0) return AVERROR(EIO);
        }
        n = StreamRead(w->http, buf, want);
        if (n < 0) return n;
    } else {
        ssize_t got = 0;
        do {
            got = ::pread64(w->fd, buf, static_cast<size_t>(want), at);
        } while (got < 0 && errno == EINTR);
        if (got == 0) return AVERROR_EOF;
        if (got < 0) return AVERROR(errno);
        n = static_cast<int>(got);
    }
    w->cursor += n;
    return n;
}

static int64_t window_seek(void* opaque, int64_t offset, int whence) {
    auto* w = static_cast<WindowIO*>(opaque);
    if (whence == AVSEEK_SIZE) return w->sized ? w->length : AVERROR(EIO);
    int64_t target = 0;
    switch (whence) {
        case SEEK_SET: target = offset; break;
        case SEEK_CUR: target = w->cursor + offset; break;
        case SEEK_END:
            if (!w->sized) return AVERROR(EIO);
            target = w->length + offset;
            break;
        default: return AVERROR(EINVAL);
    }
    if (target < 0) return AVERROR(EINVAL);
    w->cursor = target;
    return target;
}

// A window over [span] of the fd or the stream. Creating one over HTTP retires the prefix replay.
static std::unique_ptr<WindowIO> MakeWindow(int fd, HttpIOContext* http, const OggLinkSpan& span, bool sized) {
    auto w = std::make_unique<WindowIO>();
    w->fd = fd;
    w->http = http;
    w->base = span.begin;
    w->length = span.end - span.begin;
    w->sized = sized;
    if (http) http->replay_live = false;
    return w;
}

// --- DecoderState ---

struct FfmpegDecoderWrapper::DecoderState {
    // File descriptor — owned by this wrapper, closed in Close().
    // -1 for stream-backed instances (no FD).
    int fd = -1;

    // Custom I/O — FD path
    FdIOContext fd_io_ctx;

    // Custom I/O — HTTP stream path.
    // Non-null only for stream-backed instances opened via OpenFromStream.
    // Freed in Close() before avio_context_free.
    HttpIOContext* http_io_ctx = nullptr;

    uint8_t* avio_buffer = nullptr;
    AVIOContext* avio_ctx = nullptr;

    // FFmpeg contexts
    AVFormatContext* fmt_ctx = nullptr;
    AVCodecContext* codec_ctx = nullptr;
    SwrContext* swr_ctx = nullptr;

    // Stream info
    int audio_stream_index = -1;
    AVRational time_base = {0, 1};

    // Pre-allocated decode buffer
    AVFrame* frame = nullptr;
    AVPacket* packet = nullptr;

    // Pre-allocated output buffer for swr_convert
    float* swr_output_buffer = nullptr;
    int swr_output_capacity = 0;  // in frames

    // Decode state
    int64_t frames_decoded = 0;
    bool eos_reached = false;

    // True once a dropped frame with a pts has set frames_decoded to a real position since the last seek.
    // SeekToFrame sets frames_decoded to the target, which is not a real position, and this to false.
    bool seek_position_anchored = false;

    // The first decoded frame's shape, taken at open (OpenDecoderAndPrime). Every later frame is
    // compared with it before conversion or packing. baseline_raw_bits is the decoder context's
    // bits_per_raw_sample read right after that frame was received.
    AVChannelLayout baseline_layout{};
    int baseline_format = AV_SAMPLE_FMT_NONE;
    int baseline_rate = 0;
    int baseline_raw_bits = 0;

    // True while a decoded frame held in [frame] has not been read: the first frame since open, since a
    // link switch or since a seek onto another link.
    bool primed_frame_pending = false;

    // --- Chained Ogg. Inert unless [chained]. ---
    // True when the open mapped two or more links. [links] holds the counted links: link 1 and every
    // later link up to the first that differs in shape from link 1; [uncounted_follows] when such a link
    // follows the last counted one. [counted_frames] is the sum of their lengths, the stated length.
    bool chained = false;
    std::vector<OggLink> links;
    bool uncounted_follows = false;
    int64_t counted_frames = 0;
    // The link whose demuxer and decoder are open, and its first frame in the file (0 off the chained
    // path, so every link-local figure below equals the file's on base).
    size_t current_link = 0;
    int64_t link_first_frame = 0;
    // The window [avio_ctx] reads through when chained (null otherwise).
    std::unique_ptr<WindowIO> window;
    // Set when the next link could not be opened in play (AdvanceLink): every read returns it, as a read
    // error that persists does, until a seek succeeds.
    std::string link_error;
};

// --- Closed decoder option table ---

struct DecoderOption {
    AVCodecID codec_id;
    const char* key;
    const char* value;
    // The entry applies only when the stream declares more than this many channels (-1: always, even
    // when the stream declares none).
    int above_declared_channels;
};

// The only options any decoder is opened with. Keyed on codec id; no caller input reaches it.
// AC-3 and E-AC-3: the stream's dynamic range compression is not applied (drc_scale 0).
// TrueHD and MLP: the stereo presentation the stream inscribes is requested (downmix stereo; the
// decoder selects substreams and computes nothing, FFmpeg n7.1 mlpdec.c), only when the stream
// declares more than two channels: the request sets the context to stereo at init (mlpdec.c:309-313),
// and TrueHD then takes substream 0's layout from that count (:453-474), so a mono stream would never
// decode under it (:632-647, :1118). A stream declaring two channels or fewer therefore never receives
// the request; one declaring more carries its stereo presentation in substream 0 when it has more than
// one substream (:475-476). These are the table's only
// downmix keys (Charter §I.2, footnote: an inscribed presentation is the source).
static constexpr DecoderOption kDecoderOptions[] = {
    {AV_CODEC_ID_AC3, "drc_scale", "0", -1},
    {AV_CODEC_ID_EAC3, "drc_scale", "0", -1},
    {AV_CODEC_ID_TRUEHD, "downmix", "stereo", 2},
    {AV_CODEC_ID_MLP, "downmix", "stereo", 2},
};

// Opens [codec] on [ctx] with its entries from kDecoderOptions. [ctx] holds the stream's declared
// parameters (avcodec_parameters_to_context, after avformat_find_stream_info), so its channel count is
// the declared one. Returns avcodec_open2's result, or AVERROR(EINVAL) when an entry could not be set
// or the decoder left one unconsumed.
static int OpenDecoderWithOptionTable(AVCodecContext* ctx, const AVCodec* codec) {
    AVDictionary* options = nullptr;
    const int declared_channels = ctx->ch_layout.nb_channels;
    for (const DecoderOption& option : kDecoderOptions) {
        if (option.codec_id != codec->id) continue;
        if (declared_channels <= option.above_declared_channels) continue;
        if (av_dict_set(&options, option.key, option.value, 0) < 0) {
            av_dict_free(&options);
            return AVERROR(EINVAL);
        }
    }
    int ret = avcodec_open2(ctx, codec, &options);
    if (ret >= 0 && av_dict_count(options) != 0) ret = AVERROR(EINVAL);
    av_dict_free(&options);
    return ret;
}

// Reads one SV8 varlen (7 bits per byte, high bit set on every byte but the last, as
// ffio_read_varlen, aviobuf.c:916) into [out]. False at end of file or past 9 bytes.
static bool ReadSv8Varlen(AVIOContext* pb, int64_t& out) {
    uint64_t value = 0;
    for (int i = 0; i < 9; ++i) {
        const int byte = avio_r8(pb);
        if (avio_feof(pb)) return false;
        value = (value << 7) | static_cast<uint64_t>(byte & 0x7F);
        if (!(byte & 0x80)) {
            out = static_cast<int64_t>(value);
            return true;
        }
    }
    return false;
}

// The walk limit of the SV8 header read: chunks are walked only within this many bytes after "MPCK".
static constexpr int64_t kSv8HeaderWalkBytes = 64 * 1024;

// Reads the sample count and leading silence of a Musepack SV8 stream header (the "SH" chunk) from
// the start of [pb]'s file. One ID3v2 tag is skipped, as FFmpeg's probe skips one before it finds the
// SV8 stream: a header that passes ff_id3v2_match (id3v2.c:145) is skipped by its syncsafe size, plus
// a 10-byte footer on version 4 only (id3v2.c:1068). One, not a loop: FFmpeg refuses a file with two
// stacked tags before the stream, so a second tag cannot reach this read. A tag's own size is not
// limited. "MPCK" is then required, and at most 16 chunks within kSv8HeaderWalkBytes after it are
// walked to "SH". A chunk's size counts its 2-byte key and its own size bytes (mpc8_get_chunk_header,
// mpc8.c), and a size above kSv8HeaderWalkBytes ends the read. FFmpeg reads these two figures and
// keeps them private (mpc8.c:276). Each count is accepted only if at most INT64_MAX / 4. The caller
// saves and restores the read position.
static bool ReadSv8HeaderCounts(AVIOContext* pb, int64_t& samples, int64_t& silence) {
    int64_t start = 0;
    if (avio_seek(pb, 0, SEEK_SET) < 0) return false;
    uint8_t id3[10];
    if (avio_read(pb, id3, 10) != 10) return false;
    const bool tag = id3[0] == 'I' && id3[1] == 'D' && id3[2] == '3' && id3[3] != 0xFF &&
                     id3[4] != 0xFF && !(id3[6] & 0x80) && !(id3[7] & 0x80) &&
                     !(id3[8] & 0x80) && !(id3[9] & 0x80);
    if (tag) {
        start = 10 + ((static_cast<int64_t>(id3[6]) << 21) | (id3[7] << 14) | (id3[8] << 7) |
                      id3[9]);
        if (id3[3] == 4 && (id3[5] & 0x10)) start += 10;  // footer, version 4 only
    }
    if (avio_seek(pb, start, SEEK_SET) < 0) return false;
    if (avio_rl32(pb) != MKTAG('M', 'P', 'C', 'K') || avio_feof(pb)) return false;
    const int64_t walk_end = start + 4 + kSv8HeaderWalkBytes;
    for (int chunk = 0; chunk < 16; ++chunk) {
        const int64_t chunk_start = avio_tell(pb);
        if (chunk_start < 0 || chunk_start >= walk_end) return false;
        const int key = avio_rl16(pb);
        int64_t size = 0;
        if (avio_feof(pb) || !ReadSv8Varlen(pb, size)) return false;
        const int64_t header_bytes = avio_tell(pb) - chunk_start;
        if (size < header_bytes || size > kSv8HeaderWalkBytes) return false;
        if (key == MKTAG('S', 'H', 0, 0)) {
            avio_skip(pb, 4);  // CRC
            if (avio_r8(pb) != 8 || avio_feof(pb)) return false;  // stream version
            constexpr int64_t kMaxCount = INT64_MAX / 4;
            return ReadSv8Varlen(pb, samples) && ReadSv8Varlen(pb, silence) && samples >= 0 &&
                   silence >= 0 && samples <= kMaxCount && silence <= kMaxCount;
        }
        if (avio_seek(pb, chunk_start + size, SEEK_SET) < 0) return false;
    }
    return false;
}

/**
 * The open-time length rule, one case per codec; every other codec keeps what FFmpeg reports, except on
 * a chained Ogg file, whose length the second writer sets right after this rule in both opens: the sum
 * of its counted links.
 * Returns false only when the read position could not be put back; the open then fails.
 *
 * TrueHD and MLP (an estimate is not a length): a duration FFmpeg
 * estimated from the bit rate (a raw .thd/.mlp: no container states one) is reported as no length,
 * so the scan counts the stream and playback takes the stored count. Both open paths.
 *
 * Musepack SV8, on both open paths (a network stream seeks through
 * NetworkInputStream, whose seek to 0 re-opens from the beginning unless the stream is still at byte
 * 0): FFmpeg floors the header's sample count to whole packets (mpc8.c:294). The header is read again here
 * and the length stated is (count + leading silence) rounded up to whole 1,152-sample frames, which is
 * what the decoder plays: never short. The figure is taken only when it lies within FFmpeg's floored
 * length plus one packet; otherwise, or when the input cannot seek or the header cannot be read,
 * FFmpeg's length stands. The read position is put back where it was, as the demuxer does around its
 * APE tag read (mpc8.c:298-302).
 */
static bool CorrectStatedLength(AVFormatContext* fmt_ctx, const AVStream* stream,
                                voxmachina::ffmpeg::FfmpegStreamInfo& info) {
    const AVCodecID codec_id = stream->codecpar->codec_id;
    if (codec_id == AV_CODEC_ID_TRUEHD || codec_id == AV_CODEC_ID_MLP) {
        if (fmt_ctx->duration_estimation_method != AVFMT_DURATION_FROM_BITRATE) return true;
        info.total_frames = 0;
        info.duration_us = 0;
        return true;
    }
    if (codec_id != AV_CODEC_ID_MUSEPACK8) return true;
    AVIOContext* pb = fmt_ctx->pb;
    if (!pb || !(pb->seekable & AVIO_SEEKABLE_NORMAL)) return true;
    if (stream->codecpar->extradata_size < 2 || info.sample_rate_hz <= 0) return true;
    const int64_t saved = avio_tell(pb);
    if (saved < 0) return true;
    int64_t samples = 0;
    int64_t silence = 0;
    const bool read = ReadSv8HeaderCounts(pb, samples, silence);
    if (avio_seek(pb, saved, SEEK_SET) < 0) return false;
    if (!read) return true;
    const int64_t packet = 1152LL << ((stream->codecpar->extradata[1] & 3) * 2);
    const int64_t figure = (samples + silence + 1151) / 1152 * 1152;
    const int64_t stated = info.total_frames;
    if (stated < 0 || figure < stated || figure - stated > packet) return true;
    info.total_frames = figure;
    info.duration_us = av_rescale(figure, 1000000LL, info.sample_rate_hz);
    return true;
}

// The decoders that take a frame's buffer, and so its sample rate, from the context before they read
// that frame's header: the MPEG audio decoders, Layers I, II and III and MP3-on-MP4 (FFmpeg n7.1:
// mpegaudiodec_template.c decode_frame / decode_frame_mp3on4).
static bool StampsBeforeHeader(AVCodecID id) {
    return id == AV_CODEC_ID_MP1 || id == AV_CODEC_ID_MP2 || id == AV_CODEC_ID_MP3 ||
           id == AV_CODEC_ID_MP3ON4;
}

// The four bare-stream demuxers, FFmpeg's "tta", "tak", "mpc" (Musepack SV7) and "mpc8"
// (Musepack SV8): the only inputs whose seek is placed to the
// sample. For these, SeekToFrame rounds its request down, and the post-seek discard places a frame
// without a pts from the count a dropped frame anchored and trims the frame that straddles the target
// (SeekDiscardLeadingFrames). The demuxer is named, not the codec, so a TTA or TAK stream inside
// another container (Matroska maps A_TTA1 to TTA, matroska.c:58) seeks exactly as at base, as does
// every other input, every shipped format among them.
static bool SeeksToTheSample(const AVFormatContext* fmt_ctx) {
    const char* name = fmt_ctx && fmt_ctx->iformat ? fmt_ctx->iformat->name : nullptr;
    if (!name) return false;
    return std::strcmp(name, "tta") == 0 || std::strcmp(name, "tak") == 0 ||
           std::strcmp(name, "mpc") == 0 || std::strcmp(name, "mpc8") == 0;
}

// The post-seek discard, for one decoded frame of [frame_samples] frames. Returns how many of the
// frame's leading frames are dropped: all of them ([frame_samples]) when the whole frame lies before
// [target]; else 0, except where [to_the_sample] (SeeksToTheSample) and the frame starts before [target] and reaches it,
// when it returns [target] minus the frame's position, so the audio delivered begins at [target]. Any
// return below [frame_samples] ends the discard.
//
// A frame with a pts takes its position from that pts. FFmpeg stamps a pts only on the first frame a
// decoder cuts from a packet (decode.c:506), so a decoder that cuts several frames from one packet
// (Musepack SV8, as many as its header sets, libavcodec/mpc8.c:170) leaves the rest without one. Where
// [to_the_sample], such a frame takes its position from [frames_decoded], but only once a dropped
// frame with a pts has anchored it ([anchored]); before that, [frames_decoded] holds the seek target,
// not a real position. Elsewhere a frame without a pts is never placed. A frame that cannot be placed
// is kept whole and ends the discard. A dropped frame sets [frames_decoded] to its end and [anchored]
// to true; a trimmed frame sets [frames_decoded] to [target], so the caller's count of the frames it
// delivers brings it to the frame's end. A frame kept whole leaves [frames_decoded] as it was.
//
// Both read twins call this one function, so the discard decision is made in one place.
static int SeekDiscardLeadingFrames(bool to_the_sample, int64_t pts, AVRational time_base,
                                    int sample_rate,
                                    int frame_samples, int64_t target, int64_t& frames_decoded,
                                    bool& anchored) {
    int64_t position = -1;
    if (pts != AV_NOPTS_VALUE) {
        position = av_rescale(pts, time_base.num * (int64_t)sample_rate, time_base.den);
    } else if (to_the_sample && anchored) {
        position = frames_decoded;
    }
    if (position < 0 || position >= target) return 0;
    if (position + frame_samples <= target) {
        frames_decoded = position + frame_samples;
        anchored = true;
        return frame_samples;
    }
    if (!to_the_sample) return 0;
    frames_decoded = target;
    return static_cast<int>(target - position);
}

// True when [frame] has the first frame's channel layout, sample format and sample rate, and the
// decoder context's sample rate and raw depth are the ones read after the first frame. Allocation-free.
// The context's rate is compared as well as the frame's because a decoder may stamp a frame before it
// reads that frame's header: the MPEG audio decoder takes its output buffer (ff_get_buffer, which fills
// frame->sample_rate from the context) and only then writes the header's rate to the context, so the
// first frame at a rate change carries the old rate and only the context names the new one.
static bool FrameMatchesBaseline(const AVFrame* frame, const AVCodecContext* ctx,
                                 const AVChannelLayout& layout, int format, int rate, int raw_bits) {
    return frame->format == format &&
           frame->sample_rate == rate &&
           ctx->sample_rate == rate &&
           ctx->bits_per_raw_sample == raw_bits &&
           av_channel_layout_compare(&frame->ch_layout, &layout) == 0;
}

/**
 * Single teardown site for the custom AVIO context + its buffer.
 *
 * Why a single site exists.
 * `avio_context_free()` frees ONLY
 * the AVIOContext struct — NEVER the buffer handed to `avio_alloc_context`
 * (which FFmpeg may also have internally reallocated, so `avio_ctx->buffer`
 * is the authoritative pointer, not `s->avio_buffer`). Every failure arm in
 * both Open paths previously called `avio_context_free` alone, leaking the
 * 32KB buffer on every failed open — exactly the flaky-server cohort this
 * code must withstand. One helper replaces all hand-rolled arms and
 * Close()'s inline block so the leak cannot be reintroduced by a new arm.
 * `av_freep` nulls the pointer; the sequence is idempotent-safe.
 *
 * FreeAvioAndBuffer is the same teardown for any AVIO context, the byte
 * windows of a chained Ogg file included.
 */
static void FreeAvioAndBuffer(AVIOContext** avio) {
    if (*avio) {
        av_freep(&(*avio)->buffer);
        // The ONE lawful direct call in this translation unit — everything else
        // routes through this helper (a mechanical rename
        // once turned this line into a self-call → infinite recursion → SIGSEGV
        // on every teardown).
        avio_context_free(avio);
    }
}

void FfmpegDecoderWrapper::FreeAvioContextAndBuffer(DecoderState* s) {
    FreeAvioAndBuffer(&s->avio_ctx);
    s->avio_buffer = nullptr;  // may be stale after FFmpeg realloc — never free separately
}

// --- Chained Ogg: link demuxers, light opens, the shape test, the rebuild half ---

// A demuxer over one link's window, with its audio stream found. Freed whole by Reset or the destructor.
struct LinkDemuxer {
    std::unique_ptr<WindowIO> io;
    AVIOContext* avio = nullptr;
    AVFormatContext* fmt = nullptr;
    int stream_index = -1;

    LinkDemuxer() = default;
    LinkDemuxer(const LinkDemuxer&) = delete;
    LinkDemuxer& operator=(const LinkDemuxer&) = delete;
    ~LinkDemuxer() { Reset(); }

    void Reset() {
        if (fmt) avformat_close_input(&fmt);
        FreeAvioAndBuffer(&avio);
        io.reset();
        stream_index = -1;
    }
};

// Opens a demuxer over [window] and finds its best audio stream: the open, avformat_find_stream_info and
// av_find_best_stream, as both opens make them. False on any failure; [out] then holds only what Reset frees.
static bool OpenLinkDemuxer(std::unique_ptr<WindowIO> window, LinkDemuxer& out) {
    out.Reset();
    out.io = std::move(window);
    auto* buffer = static_cast<uint8_t*>(av_malloc(kAvioBufferBytes));
    if (!buffer) return false;
    out.avio = avio_alloc_context(buffer, kAvioBufferBytes, 0, out.io.get(), window_read, nullptr,
                                  window_seek);
    if (!out.avio) {
        av_free(buffer);
        return false;
    }
    out.fmt = avformat_alloc_context();
    if (!out.fmt) return false;
    out.fmt->pb = out.avio;
    if (OpenInputWithProbeRetry(&out.fmt, out.avio) < 0) return false;  // fmt freed and null on failure
    if (avformat_find_stream_info(out.fmt, nullptr) < 0) return false;
    out.stream_index = av_find_best_stream(out.fmt, AVMEDIA_TYPE_AUDIO, -1, -1, nullptr, 0);
    return out.stream_index >= 0;
}

// Item 6, the shape test at open: false when [b] differs from [a] on codec, sample rate, channel count
// and layout, sample format or bits_per_raw_sample. A field either side does not state is not a difference.
static bool SameStreamShape(const AVCodecParameters* a, const AVCodecParameters* b) {
    if (a->codec_id != b->codec_id) return false;
    if (a->sample_rate > 0 && b->sample_rate > 0 && a->sample_rate != b->sample_rate) return false;
    if (a->ch_layout.nb_channels > 0 && b->ch_layout.nb_channels > 0) {
        // The layouts are compared as the frame check compares a frame's with link 1's
        // (FrameMatchesBaseline): an unspecified order against a specified one is a difference, so a
        // link the frame check would end is never counted.
        if (av_channel_layout_compare(&a->ch_layout, &b->ch_layout) != 0) return false;
    }
    if (a->format >= 0 && b->format >= 0 && a->format != b->format) return false;
    if (a->bits_per_raw_sample > 0 && b->bits_per_raw_sample > 0 &&
        a->bits_per_raw_sample != b->bits_per_raw_sample) {
        return false;
    }
    return true;
}

// Reads [ref]'s first [need] bytes (at most kOggPacketHeadBytes) with pread when its page's body was not
// at hand (the fd map reads headers only). False when the packet holds fewer bytes on its first page, or
// the read fails.
static bool FillPacketBytes(int fd, OggPacketRef& ref, int need) {
    if (ref.have >= need) return true;
    if (ref.offset < 0 || ref.first_page_bytes < need || fd < 0) return false;
    if (!PreadExactly(fd, ref.bytes, static_cast<size_t>(need), ref.offset)) return false;
    ref.have = need;
    return true;
}

// An Opus packet's duration from its TOC byte (and its frame-count byte for code 3), by the rule of
// FFmpeg n7.1 oggparseopus.c opus_duration, which is also what the Opus decoder outputs for it. -1 when it
// cannot be read.
static int OpusPacketFrames(int fd, OggPacketRef& ref) {
    if (!FillPacketBytes(fd, ref, 1)) return -1;
    const unsigned toc = ref.bytes[0];
    const unsigned config = toc >> 3;
    const unsigned count = toc & 3;
    const unsigned frame_size = config < 12 ? std::max(480u, 960u * (config & 3))
                                : config < 16 ? 480u << (config & 1)
                                              : 120u << (config & 3);
    unsigned frames = 1;
    if (count == 3) {
        if (!FillPacketBytes(fd, ref, 2)) return -1;
        frames = ref.bytes[1] & 0x3F;
    } else if (count) {
        frames = 2;
    }
    return static_cast<int>(frame_size * frames);
}

// A FLAC frame's block size from its header (FLAC format, frame header; FFmpeg n7.1 flac.c
// ff_flac_decode_frame_header and its block size table), which is what the FLAC decoder outputs for it.
// -1 when the packet is not a frame (an Ogg-FLAC header packet never begins with 0xFF: oggparseflac.c
// flac_header) or its header cannot be read.
static int FlacPacketFrames(int fd, OggPacketRef& ref) {
    const int avail = static_cast<int>(std::min<int64_t>(kOggPacketHeadBytes, ref.first_page_bytes));
    if (avail < 5 || !FillPacketBytes(fd, ref, avail)) return -1;
    const uint8_t* b = ref.bytes;
    if (b[0] != 0xFF || (b[1] & 0xFE) != 0xF8) return -1;
    // The coded frame or sample number at byte 4: as many bytes as its first byte has leading ones (one
    // when none; never exactly one, nor eight).
    int coded = 0;
    for (uint8_t lead = b[4]; lead & 0x80; lead = static_cast<uint8_t>(lead << 1)) ++coded;
    if (coded == 1 || coded > 7) return -1;
    const int at = 4 + std::max(coded, 1);
    const unsigned code = b[2] >> 4;
    if (code == 0) return -1;
    if (code == 1) return 192;
    if (code <= 5) return 576 << (code - 2);
    if (code == 6) return at + 1 <= avail ? b[at] + 1 : -1;
    if (code == 7) return at + 2 <= avail ? ((b[at] << 8) | b[at + 1]) + 1 : -1;
    return 256 << (code - 8);
}

// A Vorbis audio packet's duration by FFmpeg's Vorbis parser (vorbis_parser.c), which the demuxer uses and
// which, once the previous packet has been parsed, is what the decoder outputs for it. -1 when it cannot
// be read or is not an audio packet.
static int VorbisPacketFrames(int fd, AVVorbisParseContext* parser, OggPacketRef& ref) {
    if (!FillPacketBytes(fd, ref, 1)) return -1;
    int flags = 0;
    const int frames = av_vorbis_parse_frame_flags(parser, ref.bytes, 1, &flags);
    return flags != 0 ? -1 : frames;
}

// I4: the frames a Vorbis or Opus link delivers when it plays alone, counted from its pages as FFmpeg n7.1
// arrives at them. The stated length cannot serve: FFmpeg states the last
// granule less a start time, which for these codecs is not the count delivered when the first granule is
// not where the encoder delay puts it, or when the last page carries no end-of-stream flag.
//
// What is delivered, from the n7.1 source:
// - Vorbis: the decoder outputs each audio packet's (previous + current block) / 4 samples, except that it
//   marks the whole of its first packet's output to be skipped (vorbisdec.c vorbis_decode_frame:
//   skip_samples = len on the first frame). The demuxer trims the end only on the end-of-stream page
//   (oggparsevorbis.c vorbis_packet: end_trimming = final_pts + final_duration + pduration - granule, when
//   positive), and the decoder library applies a trim no longer than the last packet's output.
// - Opus: the decoder outputs each packet's TOC duration (oggparseopus.c opus_duration) and skips the
//   pre-skip at its start (opus/parse.c ff_opus_parse_extradata; oggparseopus.c opus_header
//   start_trimming); the demuxer trims the end only on the end-of-stream page (opus_packet: the trim is
//   cur_dts - granule + pre_skip for each of its packets, at most that packet's duration).
// Between the first audio page (P1: where the first audio packet completes) and the last page before the
// final one that carries a granule (G_prev), the packets deliver the granule difference. So, with D1 the
// durations of the first audio packet and the rest of P1, d1 the first audio packet's, G1 P1's granule,
// and S the durations of the packets completing on the final page L (granule GL):
//   Vorbis: frames = end - (G1 - D1 + d1), end = G_prev + S, less the trim on an end-of-stream page;
//   Opus:   frames = D1 + (G_prev - G1) + S - pre_skip - the trims of the final page's packets.
// False (the file takes today's path) when the track was not followed whole (a lost packet, a stream that
// began outside the head group), when P1 is the final page or carries the end-of-stream flag or a granule
// not above 0, or when a packet the count needs cannot be read.
static bool ExactOggLinkFrames(int fd, OggSerialTrack track, const AVCodecParameters* par, int64_t& frames) {
    const bool vorbis = par->codec_id == AV_CODEC_ID_VORBIS;
    if (!vorbis && par->codec_id != AV_CODEC_ID_OPUS) return false;
    if (track.bad || !track.head_closed || track.tail.empty() || !track.tail_before_valid) return false;
    const size_t first_audio = vorbis ? 3 : 2;  // the header packets: Vorbis 3, Opus 2
    if (track.head.size() <= first_audio) return false;
    const int64_t p1 = track.head[first_audio].page;
    int64_t g1 = -1;
    bool p1_eos = true;
    for (const OggDonePage& page : track.head_pages) {
        if (page.page == p1) {
            g1 = page.granule;
            p1_eos = page.eos;
        }
    }
    if (p1_eos || g1 <= 0 || track.tail_page.page <= p1 || track.tail_granule_before < 0) return false;
    const int64_t g_prev = track.tail_granule_before;
    const int64_t gl = track.tail_page.granule;
    if (g1 > kOggMaxGranule || g_prev > kOggMaxGranule || gl < 0 || gl > kOggMaxGranule) return false;
    const bool eos = track.tail_page.eos;

    int64_t d1 = 0;
    int64_t head_frames = 0;  // D1
    int64_t tail_frames = 0;  // S
    int64_t last_frames = 0;  // the final packet's (Vorbis)
    if (vorbis) {
        AVVorbisParseContext* parser = av_vorbis_parse_init(par->extradata, par->extradata_size);
        if (!parser) return false;
        bool ok = true;
        av_vorbis_parse_reset(parser);
        for (size_t j = first_audio; ok && j < track.head.size() && track.head[j].page == p1; ++j) {
            const int d = VorbisPacketFrames(fd, parser, track.head[j].ref);
            if (d < 0) ok = false;
            if (j == first_audio) d1 = d;
            head_frames += d;
        }
        // The packet before the final page's first sets the previous block size, as in play.
        if (ok && VorbisPacketFrames(fd, parser, track.tail_before) < 0) ok = false;
        for (size_t j = 0; ok && j < track.tail.size(); ++j) {
            const int d = VorbisPacketFrames(fd, parser, track.tail[j]);
            if (d < 0) ok = false;
            tail_frames += d;
            last_frames = d;
        }
        av_vorbis_parse_free(&parser);
        if (!ok) return false;
        int64_t end = g_prev + tail_frames;
        if (eos) {
            const int64_t trim = end - gl;
            if (trim > 0 && trim <= last_frames) end -= trim;
        }
        frames = end - (g1 - head_frames + d1);
    } else {
        for (size_t j = first_audio; j < track.head.size() && track.head[j].page == p1; ++j) {
            const int d = OpusPacketFrames(fd, track.head[j].ref);
            if (d < 0) return false;
            head_frames += d;
        }
        // On an end-of-stream page every packet is trimmed by what its running end passes the granule,
        // at most its own duration (opus_packet: skip = cur_dts - granule + pre_skip, cur_dts counted on
        // from the last granule before the page).
        int64_t trim = 0;
        for (OggPacketRef& ref : track.tail) {
            const int d = OpusPacketFrames(fd, ref);
            if (d < 0) return false;
            tail_frames += d;
            if (eos) trim += std::max<int64_t>(0, std::min<int64_t>(g_prev + tail_frames - gl, d));
        }
        if (par->extradata_size < kOpusHeadPreSkipOffset + 2) return false;
        const int64_t pre_skip = par->extradata[kOpusHeadPreSkipOffset] |
                                 (par->extradata[kOpusHeadPreSkipOffset + 1] << 8);
        frames = head_frames + (g_prev - g1) + tail_frames - pre_skip - trim;
    }
    return frames > 0;
}

// I4 for an Ogg-FLAC link: the frames it delivers when it plays alone, counted from its pages. FFmpeg n7.1
// trims neither end of Ogg FLAC (oggparseflac.c has no packet hook, so no start or end trimming reaches
// the decoder), and the decoder outputs every frame's block size; the stated length is the last granule
// less the first packet's time, which the demuxer takes as 0 at the start of the data (oggdec.c
// ogg_reset), so it carries any offset of the first granule. With G1 the granule of the first audio
// page P1 (the first page whose granule is above 0) and D1 the block sizes of the frames completing on it,
// the first frame begins at G1 - D1, and:
//   frames = GL - (G1 - D1), GL the granule of the final page.
// False (the file takes today's path) when the track was not followed whole or a frame on P1 cannot be
// read.
static bool ExactOggFlacLinkFrames(int fd, OggSerialTrack track, int64_t& frames) {
    if (track.bad || !track.head_closed || track.head_pages.empty() || track.tail.empty()) return false;
    const OggDonePage& p1 = track.head_pages.back();
    if (p1.granule > kOggMaxGranule || track.tail_page.granule < 0 || track.tail_page.granule > kOggMaxGranule) {
        return false;
    }
    int64_t head_frames = 0;  // D1
    for (OggDonePacket& packet : track.head) {
        if (packet.page != p1.page) continue;
        const int d = FlacPacketFrames(fd, packet.ref);
        if (d < 0) return false;
        head_frames += d;
    }
    frames = track.tail_page.granule - (p1.granule - head_frames);
    return frames > 0;
}

// The counted links of a map, by its light opens.
struct OggChainCount {
    std::vector<OggLink> links;
    bool uncounted_follows = false;
    int64_t total_frames = 0;
};

// Items 5-6: the light opens. Every link from the second (and over HTTP, where [first] is null, link 1
// too) is opened over its window, with no decoder, for its stream parameters, then closed; on an fd link
// 1's are read from [first], its playing demuxer. Link 1's window is sized, for the bit rate its open
// states (the one the file reports); a later link's is unsized, since its length comes from its pages and
// its bit rate is not read, so FFmpeg makes no length scan of its tail. They stop at the first
// link that differs in shape from link 1. A link's length is the frames it delivers when it plays alone
// (I4), counted from its pages: ExactOggLinkFrames for Vorbis and Opus, ExactOggFlacLinkFrames for FLAC.
// False on any fault: a light open that fails or finds no audio stream, another codec, a missing page
// in any stream of a counted link (a gap in its page sequence numbers), or a link whose length cannot be
// counted.
static bool CountLinks(int fd, HttpIOContext* http, const OggChainMap& map, const LinkDemuxer* first,
                       OggChainCount& out) {
    out = OggChainCount{};
    const std::vector<OggLinkSpan>& spans = map.spans;
    if (map.tracks.size() != spans.size()) return false;
    AVCodecParameters* reference = avcodec_parameters_alloc();
    if (!reference) return false;
    bool ok = true;
    int64_t first_frame = 0;
    for (size_t k = 0; k < spans.size() && ok; ++k) {
        LinkDemuxer light;
        const LinkDemuxer* demuxer = first;
        if (k > 0 || !first) {
            if (!OpenLinkDemuxer(MakeWindow(fd, http, spans[k], /*sized=*/k == 0), light)) {
                ok = false;
                break;
            }
            demuxer = &light;
        }
        const AVStream* stream = demuxer->fmt->streams[demuxer->stream_index];
        if (k == 0) {
            if (avcodec_parameters_copy(reference, stream->codecpar) < 0) {
                ok = false;
                break;
            }
        } else if (!SameStreamShape(reference, stream->codecpar)) {
            out.uncounted_follows = true;
            break;
        }
        // The Ogg demuxer numbers its streams in the order their first pages arrive (oggdec.c
        // ogg_new_stream: st->id = idx), the order the map's tracks are kept in.
        const std::vector<OggSerialTrack>& tracks = map.tracks[k].streams;
        bool whole = true;
        for (const OggSerialTrack& t : tracks) whole = whole && !t.sequence_gap;
        const OggSerialTrack* track =
            stream->id >= 0 && static_cast<size_t>(stream->id) < tracks.size() ? &tracks[stream->id] : nullptr;
        int64_t frames = 0;
        if (whole && track) {
            const bool counted = stream->codecpar->codec_id == AV_CODEC_ID_FLAC
                                     ? ExactOggFlacLinkFrames(fd, *track, frames)
                                     : ExactOggLinkFrames(fd, *track, stream->codecpar, frames);
            if (!counted) frames = 0;
        }
        // A link, or the chain so far, past kOggMaxCountedFrames is not a real one: today's path.
        if (frames <= 0 || frames > kOggMaxCountedFrames || first_frame > kOggMaxCountedFrames - frames) {
            ok = false;
            break;
        }
        out.links.push_back({spans[k], first_frame, frames, demuxer->fmt->bit_rate});
        first_frame += frames;
    }
    avcodec_parameters_free(&reference);
    if (!ok || out.links.empty()) {
        out = OggChainCount{};
        return false;
    }
    out.total_frames = first_frame;
    return true;
}

// Decodes from [fmt] until the first frame that carries samples, held in [frame]. A packet the decoder
// refuses is passed over; it fails only when the input ends (or cannot be read) with no frame decoded.
// Returns "" or the error, as the open tail names it.
//
// [drained], when not null, is set true only when the result is "no_decodable_frame" and the decoder took
// every packet and refused none, so it drained to the end of the input with no sample left to give: the
// input ends here, not a decode fault (a seek into a link's last few milliseconds, where the packets after
// it decode to nothing). Any refused packet or decoder error leaves it false.
static std::string PrimeFirstFrame(AVFormatContext* fmt, AVCodecContext* ctx, int stream_index, AVFrame* frame,
                                   AVPacket* packet, bool* drained = nullptr) {
    bool flushing = false;
    bool faulted = false;
    if (drained) *drained = false;
    for (;;) {
        int ret = avcodec_receive_frame(ctx, frame);
        if (ret == 0) {
            if (frame->nb_samples > 0) return "";
            av_frame_unref(frame);
            continue;
        }
        if (ret == AVERROR_EOF || (ret == AVERROR(EAGAIN) && flushing)) {
            if (drained) *drained = !faulted;
            return "no_decodable_frame";
        }
        if (ret != AVERROR(EAGAIN)) {
            faulted = true;
            continue;
        }
        ret = av_read_frame(fmt, packet);
        if (ret == AVERROR_EOF) {
            avcodec_send_packet(ctx, nullptr);
            flushing = true;
            continue;
        }
        if (ret < 0) {
            char err_buf[AV_ERROR_MAX_STRING_SIZE];
            av_strerror(ret, err_buf, sizeof(err_buf));
            return std::string("prime_read_packet_failed: ") + err_buf;
        }
        if (packet->stream_index == stream_index) {
            const int sent = avcodec_send_packet(ctx, packet);
            if (sent < 0 && sent != AVERROR(EAGAIN)) faulted = true;
        }
        av_packet_unref(packet);
    }
}

// The rebuild half of the open tail (item 4): opens [codec] on [ctx] with the closed option table, then
// decodes to the first frame. [*frame] and [*packet] are allocated here when null. Returns "" or the
// error, as the open tail names it; frees nothing. [drained]: as PrimeFirstFrame.
static std::string OpenAndPrimeDecoder(AVCodecContext* ctx, const AVCodec* codec, AVFormatContext* fmt,
                                       int stream_index, AVFrame** frame, AVPacket** packet,
                                       bool* drained = nullptr) {
    const int ret = OpenDecoderWithOptionTable(ctx, codec);
    if (ret < 0) {
        char err_buf[AV_ERROR_MAX_STRING_SIZE];
        av_strerror(ret, err_buf, sizeof(err_buf));
        return std::string("codec_open_failed: ") + err_buf;
    }
    if (!*frame) *frame = av_frame_alloc();
    if (!*packet) *packet = av_packet_alloc();
    if (!*frame || !*packet) return "frame_packet_alloc_failed";
    return PrimeFirstFrame(fmt, ctx, stream_index, *frame, *packet, drained);
}

// A link's demuxer and a fresh decoder primed on its first frame, built whole before it is swapped in.
struct LinkBuild {
    LinkDemuxer demuxer;
    AVCodecContext* codec_ctx = nullptr;
    AVFrame* frame = nullptr;
    // Set when the build failed only because, after its seek, the link's input ended with no sample left
    // to decode (PrimeFirstFrame's [drained]): the seek lies past the link's last decodable frame.
    bool drained_at_end = false;

    LinkBuild() = default;
    LinkBuild(const LinkBuild&) = delete;
    LinkBuild& operator=(const LinkBuild&) = delete;
    ~LinkBuild() {
        av_frame_free(&frame);
        avcodec_free_context(&codec_ctx);
    }
};

// Builds [link]'s demuxer over its window (sized or not) and, when [link_target] >= 0, seeks it there
// (frames within the link, at [rate]), then opens and primes a fresh decoder into the build's own frame.
// [packet] is the open state's packet, used only transiently. False on any failure, with [why] set; the
// build then frees all it made, and [b.drained_at_end] tells a seek past the link's last decodable frame.
static bool BuildLink(int fd, HttpIOContext* http, const OggLink& link, bool sized, int64_t link_target, int rate,
                      AVPacket* packet, LinkBuild& b, std::string& why) {
    if (!OpenLinkDemuxer(MakeWindow(fd, http, link.span, sized), b.demuxer)) {
        why = "link_open_failed";
        return false;
    }
    AVStream* stream = b.demuxer.fmt->streams[b.demuxer.stream_index];
    if (link_target >= 0) {
        const int64_t target_ts = av_rescale_rnd(link_target, stream->time_base.den,
                                                 stream->time_base.num * (int64_t)rate, AV_ROUND_NEAR_INF);
        const int ret = av_seek_frame(b.demuxer.fmt, b.demuxer.stream_index, target_ts, AVSEEK_FLAG_BACKWARD);
        if (ret < 0) {
            char err_buf[AV_ERROR_MAX_STRING_SIZE];
            av_strerror(ret, err_buf, sizeof(err_buf));
            why = std::string("link_seek_failed: ") + err_buf;
            return false;
        }
    }
    const AVCodec* codec = avcodec_find_decoder(stream->codecpar->codec_id);
    if (!codec) {
        why = "link_codec_not_found";
        return false;
    }
    b.codec_ctx = avcodec_alloc_context3(codec);
    if (!b.codec_ctx || avcodec_parameters_to_context(b.codec_ctx, stream->codecpar) < 0) {
        why = "link_codec_alloc_failed";
        return false;
    }
    // A seek build of an Opus link (link_target >= 0; never a link switch in plain play): FFmpeg n7.1's
    // ff_opus_parse_extradata sets the decoder's skip_samples from the OpusHead pre-skip on every
    // avcodec_open2, and avcodec_flush_buffers does not clear it, so a fresh decoder would drop the
    // pre-skip again from its first output after the seek. The pre-skip field (kOpusHeadPreSkipOffset)
    // is set to 0 in the decoder context's own copy of the extradata (made by
    // avcodec_parameters_to_context), so the decoder starts as a flushed one that already consumed it,
    // as a standalone seek does. The stream's parameters and link 1's figures are untouched.
    if (link_target >= 0 && b.codec_ctx->codec_id == AV_CODEC_ID_OPUS && b.codec_ctx->extradata &&
        b.codec_ctx->extradata_size >= kOpusHeadPreSkipOffset + 2) {
        b.codec_ctx->extradata[kOpusHeadPreSkipOffset] = 0;
        b.codec_ctx->extradata[kOpusHeadPreSkipOffset + 1] = 0;
    }
    why = OpenAndPrimeDecoder(b.codec_ctx, codec, b.demuxer.fmt, b.demuxer.stream_index, &b.frame, &packet,
                              &b.drained_at_end);
    return why.empty();
}

// --- Constructor / Destructor ---

FfmpegDecoderWrapper::FfmpegDecoderWrapper() = default;

FfmpegDecoderWrapper::~FfmpegDecoderWrapper() {
    Close();
}

// --- Shared open tail: decoder, first frame, conversion ---

bool FfmpegDecoderWrapper::OpenDecoderAndPrime(
    DecoderState* s, const AVCodec* codec, const char* error_prefix
) {
    const std::string prefix(error_prefix);
    auto fail = [&](const std::string& error) {
        av_frame_free(&s->frame);
        av_packet_free(&s->packet);
        swr_free(&s->swr_ctx);
        av_channel_layout_uninit(&s->baseline_layout);
        s->primed_frame_pending = false;
        SetError(prefix + error);
        return false;
    };

    // The rebuild half (item 4): the decoder opened with the option table, then decoded to the first
    // frame that carries samples (s->frame and s->packet allocated there). It also runs, alone, at
    // every link switch and every seek onto another link of a chained Ogg file (BuildLink).
    const std::string rebuild_error = OpenAndPrimeDecoder(s->codec_ctx, codec, s->fmt_ctx, s->audio_stream_index,
                                                          &s->frame, &s->packet);
    if (!rebuild_error.empty()) return fail(rebuild_error);

    // The snapshot half, run once, at open: the first frame's shape, the conversion and the shape fields
    // of the stream info, from link 1 on a chained Ogg file. Never run again.
    int ret = 0;

    // Snapshot the first frame's shape; the frame stays in s->frame for the first read.
    if (av_channel_layout_copy(&s->baseline_layout, &s->frame->ch_layout) < 0) {
        av_frame_unref(s->frame);
        return fail("baseline_layout_copy_failed");
    }
    s->baseline_format = s->frame->format;
    s->baseline_rate = s->frame->sample_rate;
    s->baseline_raw_bits = s->codec_ctx->bits_per_raw_sample;
    s->primed_frame_pending = true;
    const auto baseline_fmt = static_cast<AVSampleFormat>(s->baseline_format);

    // Configure swresample from the first frame: format conversion only.
    // Decode-only law: no rate change, no remix, no gain, no dither.
    ret = swr_alloc_set_opts2(
        &s->swr_ctx,
        &s->baseline_layout,     // out = same channel layout
        AV_SAMPLE_FMT_FLT,       // out = interleaved float32
        s->baseline_rate,        // out = same sample rate (no resampling)
        &s->baseline_layout,     // in = source channel layout
        baseline_fmt,            // in = source sample format
        s->baseline_rate,        // in = source sample rate
        0, nullptr
    );
    if (ret < 0 || !s->swr_ctx) return fail("swr_alloc_failed");

    // Disable dithering — pure arithmetic format conversion
    av_opt_set_int(s->swr_ctx, "dither_method", SWR_DITHER_NONE, 0);

    ret = swr_init(s->swr_ctx);
    if (ret < 0) {
        char err_buf[AV_ERROR_MAX_STRING_SIZE];
        av_strerror(ret, err_buf, sizeof(err_buf));
        return fail(std::string("swr_init_failed: ") + err_buf);
    }

    // Shape fields of the stream info, from the first frame (settled at open — Law T4)
    stream_info_.sample_rate_hz = s->baseline_rate;
    stream_info_.channels = s->baseline_layout.nb_channels;
    stream_info_.profile = s->codec_ctx->profile;

    // Best-effort bit depth
    int bps = s->baseline_raw_bits;
    if (bps <= 0) {
        bps = av_get_bytes_per_sample(baseline_fmt) * 8;
    }
    stream_info_.bit_depth = bps > 0 ? bps : 0;

    // Integer bypass eligibility from the first frame's sample format.
    // Only integer-native codecs are eligible. Float-native codecs (MP3, AAC,
    // Vorbis, Opus) decode to FLTP — not eligible for bit-perfect integer bypass.
    switch (baseline_fmt) {
        case AV_SAMPLE_FMT_U8:
        case AV_SAMPLE_FMT_U8P:
        case AV_SAMPLE_FMT_S16:
        case AV_SAMPLE_FMT_S16P:
        case AV_SAMPLE_FMT_S32:
        case AV_SAMPLE_FMT_S32P:
        case AV_SAMPLE_FMT_S64:
        case AV_SAMPLE_FMT_S64P:
            integer_eligible_ = true;
            break;
        default:
            integer_eligible_ = false;
            break;
    }

    // Compute bytes per sample at source bit depth for integer packing.
    // ALAC 24-bit decodes to S32P — bits_per_raw_sample gives true bit depth.
    if (integer_eligible_) {
        const int true_bits = stream_info_.bit_depth;
        if (true_bits <= 8) source_bytes_per_sample_ = 1;
        else if (true_bits <= 16) source_bytes_per_sample_ = 2;
        else if (true_bits <= 24) source_bytes_per_sample_ = 3;
        else source_bytes_per_sample_ = 4;
    } else {
        source_bytes_per_sample_ = 0;
    }
    return true;
}

// --- OpenFromFd ---

bool FfmpegDecoderWrapper::OpenFromFd(int fd, std::string* error_out, bool map_chained) {
    if (state_ != nullptr) {
        SetError("ffmpeg_already_open");
        if (error_out) *error_out = last_error_;
        return false;
    }

    if (fd < 0) {
        SetError("ffmpeg_invalid_fd");
        if (error_out) *error_out = last_error_;
        return false;
    }

    auto* s = new DecoderState();
    s->fd = fd;

    // Get file size for AVSEEK_SIZE
    s->fd_io_ctx.fd = fd;
    s->fd_io_ctx.file_size = ::lseek64(fd, 0, SEEK_END);
    ::lseek64(fd, 0, SEEK_SET);

    // On an fd whose size is known, the tail check runs before
    // the first open, and a chained Ogg file is mapped; link 1's demuxer is then opened on its own window
    // and is the one that plays, and the later links get their light opens. Any fault leaves nothing
    // open and the file takes today's path, below, untouched. A caller that passes [map_chained] false
    // (the mount witness probe) always takes today's path.
    if (map_chained && s->fd_io_ctx.file_size > 0) {
        const OggChainMap map = MapChainedOggFd(fd, s->fd_io_ctx.file_size);
        if (map.spans.size() >= 2) {
            LinkDemuxer first;
            OggChainCount count;
            if (OpenLinkDemuxer(MakeWindow(fd, nullptr, map.spans[0], /*sized=*/true), first) &&
                CountLinks(fd, nullptr, map, &first, count)) {
                AdoptChainedOpen(s, count, first);
            }
        }
    }

    int ret = 0;
    if (!s->chained) {
        // Allocate AVIO buffer (32KB)
        const int avio_buf_size = 32 * 1024;
        s->avio_buffer = static_cast<uint8_t*>(av_malloc(avio_buf_size));
        if (!s->avio_buffer) {
            SetError("ffmpeg_avio_alloc_failed");
            ::close(fd);
            delete s;
            if (error_out) *error_out = last_error_;
            return false;
        }

        // Create custom AVIO context
        s->avio_ctx = avio_alloc_context(
            s->avio_buffer, avio_buf_size,
            0,  // write_flag = 0 (read-only)
            &s->fd_io_ctx,
            fd_read, nullptr, fd_seek
        );
        if (!s->avio_ctx) {
            SetError("ffmpeg_avio_ctx_alloc_failed");
            av_free(s->avio_buffer);
            ::close(fd);
            delete s;
            if (error_out) *error_out = last_error_;
            return false;
        }

        // Open format context with custom I/O
        s->fmt_ctx = avformat_alloc_context();
        if (!s->fmt_ctx) {
            SetError("ffmpeg_fmt_alloc_failed");
            // buffer + context freed together (avio_context_free alone never frees the buffer)
            FreeAvioContextAndBuffer(s);
            ::close(fd);
            delete s;
            if (error_out) *error_out = last_error_;
            return false;
        }
        s->fmt_ctx->pb = s->avio_ctx;

        ret = OpenInputWithProbeRetry(&s->fmt_ctx, s->avio_ctx);  // the one open (ffmpeg_open_input.h)
        if (ret < 0) {
            char err_buf[AV_ERROR_MAX_STRING_SIZE];
            av_strerror(ret, err_buf, sizeof(err_buf));
            SetError(std::string("ffmpeg_open_input_failed: ") + err_buf);
            // avformat_open_input frees fmt_ctx on failure
            FreeAvioContextAndBuffer(s);
            ::close(fd);
            delete s;
            if (error_out) *error_out = last_error_;
            return false;
        }

        // Find stream info
        ret = avformat_find_stream_info(s->fmt_ctx, nullptr);
        if (ret < 0) {
            char err_buf[AV_ERROR_MAX_STRING_SIZE];
            av_strerror(ret, err_buf, sizeof(err_buf));
            SetError(std::string("ffmpeg_find_stream_failed: ") + err_buf);
            avformat_close_input(&s->fmt_ctx);
            FreeAvioContextAndBuffer(s);
            ::close(fd);
            delete s;
            if (error_out) *error_out = last_error_;
            return false;
        }

        // Find best audio stream
        s->audio_stream_index = av_find_best_stream(
            s->fmt_ctx, AVMEDIA_TYPE_AUDIO, -1, -1, nullptr, 0
        );
        if (s->audio_stream_index < 0) {
            SetError("ffmpeg_no_audio_stream");
            avformat_close_input(&s->fmt_ctx);
            FreeAvioContextAndBuffer(s);
            ::close(fd);
            delete s;
            if (error_out) *error_out = last_error_;
            return false;
        }
    }

    AVStream* stream = s->fmt_ctx->streams[s->audio_stream_index];
    s->time_base = stream->time_base;
    const AVCodec* codec = avcodec_find_decoder(stream->codecpar->codec_id);
    if (!codec) {
        SetError("ffmpeg_codec_not_found");
        avformat_close_input(&s->fmt_ctx);
        FreeAvioContextAndBuffer(s);
        ::close(fd);
        delete s;
        if (error_out) *error_out = last_error_;
        return false;
    }

    // Allocate codec context
    s->codec_ctx = avcodec_alloc_context3(codec);
    if (!s->codec_ctx) {
        SetError("ffmpeg_codec_alloc_failed");
        avformat_close_input(&s->fmt_ctx);
        FreeAvioContextAndBuffer(s);
        ::close(fd);
        delete s;
        if (error_out) *error_out = last_error_;
        return false;
    }

    ret = avcodec_parameters_to_context(s->codec_ctx, stream->codecpar);
    if (ret < 0) {
        SetError("ffmpeg_params_to_ctx_failed");
        avcodec_free_context(&s->codec_ctx);
        avformat_close_input(&s->fmt_ctx);
        FreeAvioContextAndBuffer(s);
        ::close(fd);
        delete s;
        if (error_out) *error_out = last_error_;
        return false;
    }

    if (!OpenDecoderAndPrime(s, codec, "ffmpeg_")) {
        avcodec_free_context(&s->codec_ctx);
        avformat_close_input(&s->fmt_ctx);
        FreeAvioContextAndBuffer(s);
        ::close(fd);
        delete s;
        if (error_out) *error_out = last_error_;
        return false;
    }

    // Populate stream info (settled at open — Law T4); the shape fields came from the first frame.
    stream_info_.codec_name = codec->name ? codec->name : "unknown";
    stream_info_.container_format = s->fmt_ctx->iformat->name
        ? s->fmt_ctx->iformat->name : "unknown";

    // Total frames from stream duration
    if (stream->duration > 0 && stream->time_base.den > 0) {
        stream_info_.total_frames = av_rescale(
            stream->duration,
            stream->time_base.num * (int64_t)stream_info_.sample_rate_hz,
            stream->time_base.den
        );
    } else if (s->fmt_ctx->duration > 0) {
        stream_info_.total_frames = av_rescale(
            s->fmt_ctx->duration,
            stream_info_.sample_rate_hz,
            AV_TIME_BASE
        );
    }

    // Duration
    if (s->fmt_ctx->duration > 0) {
        stream_info_.duration_us = s->fmt_ctx->duration;
    } else if (stream->duration > 0) {
        stream_info_.duration_us = av_rescale_q(
            stream->duration, stream->time_base, {1, AV_TIME_BASE}
        );
    }
    // ⚠ TWIN SITE: OpenFromStream applies the same rule, the SV8 header read included, and fails its
    // open the same way when the read position cannot be put back.
    if (!CorrectStatedLength(s->fmt_ctx, stream, stream_info_)) {
        SetError("ffmpeg_sv8_header_restore_failed");
        integer_eligible_ = false;
        source_bytes_per_sample_ = 0;
        av_frame_free(&s->frame);
        av_packet_free(&s->packet);
        swr_free(&s->swr_ctx);
        av_channel_layout_uninit(&s->baseline_layout);
        avcodec_free_context(&s->codec_ctx);
        avformat_close_input(&s->fmt_ctx);
        FreeAvioContextAndBuffer(s);
        ::close(fd);
        delete s;
        if (error_out) *error_out = last_error_;
        return false;
    }
    // A chained Ogg file (item 7) states the sum of its counted links, the frames that play; the length
    // read above is link 1's alone (its window ends at its link). ⚠ TWIN SITE: OpenFromStream.
    if (s->chained) {
        stream_info_.total_frames = s->counted_frames;
        stream_info_.duration_us = av_rescale(s->counted_frames, 1000000LL, stream_info_.sample_rate_hz);
    }

    // Padding metadata (logged, not acted upon)
    stream_info_.initial_padding = s->codec_ctx->initial_padding;
    stream_info_.trailing_padding = s->codec_ctx->trailing_padding;

    // Bitrate (on a chained Ogg file, link 1's over its own bytes: the demuxer here is link 1's window)
    stream_info_.bitrate_bps = static_cast<int>(
        s->fmt_ctx->bit_rate > 0 ? s->fmt_ctx->bit_rate
                                 : stream->codecpar->bit_rate
    );

    // ReplayGain extraction.
    //
    // Opus gate: delegated to ApplyOpusReplayGainGuard() (shared helper).
    // FFmpeg applies the Opus ID header output_gain automatically per RFC 7845.
    // Reading and applying R128_TRACK_GAIN on top would double-attenuate.
    // The guard forces all four RG fields to NaN for Opus regardless of tags.
    // Applied here (OpenFromFd) and in OpenFromStream via the same helper.
    //
    // For all other codecs: query format-level metadata dict first (case-insensitive
    // via FFmpeg's default av_dict_get behaviour). Fall back to stream-level metadata
    // if format-level is absent.
    if (strcmp(stream_info_.codec_name.c_str(), "opus") == 0) {
        // Opus: apply shared NaN-guard. Inline assignment replaced — see ApplyOpusReplayGainGuard.
        ApplyOpusReplayGainGuard(stream_info_);
    } else {
        // av_dict_get with flags=0 is case-insensitive in FFmpeg's implementation.
        // Fall back to stream metadata when format-level entry is absent.
        // Capture the audio stream pointer once to avoid repeated pointer chain dereferences.
        AVStream* const audio_stream = s->fmt_ctx->streams[s->audio_stream_index];
        auto rg_lookup = [&](const char* key) -> const char* {
            const AVDictionaryEntry* e = av_dict_get(s->fmt_ctx->metadata, key, nullptr, 0);
            if (e == nullptr) {
                e = av_dict_get(audio_stream->metadata, key, nullptr, 0);
            }
            return (e != nullptr) ? e->value : nullptr;
        };

        auto rg_parse_gain = [](const char* raw) -> float {
            if (raw == nullptr) return NAN;
            return rg::ParseGainDb(std::string(raw));
        };

        auto rg_parse_peak = [](const char* raw) -> float {
            if (raw == nullptr) return NAN;
            return rg::ParsePeakLinear(std::string(raw));
        };

        stream_info_.rg_track_gain_db     = rg_parse_gain(rg_lookup(rg::kReplayGainTrackGainKey));
        stream_info_.rg_album_gain_db     = rg_parse_gain(rg_lookup(rg::kReplayGainAlbumGainKey));
        stream_info_.rg_track_peak_linear = rg_parse_peak(rg_lookup(rg::kReplayGainTrackPeakKey));
        stream_info_.rg_album_peak_linear = rg_parse_peak(rg_lookup(rg::kReplayGainAlbumPeakKey));
    }

    // Tags.
    // Tag extraction: title/artist/album/date. Format-level dict first, stream-level
    // fallback (matches the RG pattern above; flags=0 for case-insensitive lookup).
    // Independent of the Opus gate — tag fields aren't subject to RFC 7845 double-apply.
    // ⚠ TWIN SITE: OpenFromStream carries a verbatim mirror of
    // this block — EDIT BOTH SITES OR EXTRACT OpenCommon (the carried obligation).
    {
        AVStream* const audio_stream_for_tags = s->fmt_ctx->streams[s->audio_stream_index];
        auto tag_lookup = [&](const char* key) -> const char* {
            const AVDictionaryEntry* e = av_dict_get(s->fmt_ctx->metadata, key, nullptr, 0);
            if (e == nullptr) {
                e = av_dict_get(audio_stream_for_tags->metadata, key, nullptr, 0);
            }
            return (e != nullptr) ? e->value : nullptr;
        };

        if (const char* v = tag_lookup("title")) stream_info_.title = v;
        if (const char* v = tag_lookup("artist")) stream_info_.artist = v;
        if (const char* v = tag_lookup("album")) stream_info_.album = v;
        if (const char* date_raw = tag_lookup("date")) {
            // Defensive year parse: handle MP4 ISO-8601 like "2004-07-01T00:00:00Z".
            // Skip if too short or parses to zero.
            const std::string raw(date_raw);
            if (raw.size() >= 4) {
                const std::string year_str = raw.substr(0, 4);
                const int y = std::atoi(year_str.c_str());
                if (y != 0) {
                    stream_info_.year_present = true;
                    stream_info_.year_value = y;
                }
            }
        }
    }

    state_ = s;
    discard_target_frame_ = -1;
    end_reason_ = kEndReasonNone;
    if (s->chained) {
        LOGI("Chained Ogg: %zu counted links, %" PRId64 " frames%s", s->links.size(), s->counted_frames,
             s->uncounted_follows ? ", then a link that changes shape" : "");
    }

    LOGI("Opened: codec=%s container=%s rate=%d ch=%d bits=%d "
         "frames=%" PRId64 " dur_us=%" PRId64 " pad_in=%d pad_out=%d "
         "in_fmt=%s time_base=%d/%d integer_eligible=%s bps=%d",
         stream_info_.codec_name.c_str(),
         stream_info_.container_format.c_str(),
         stream_info_.sample_rate_hz,
         stream_info_.channels,
         stream_info_.bit_depth,
         stream_info_.total_frames,
         stream_info_.duration_us,
         stream_info_.initial_padding,
         stream_info_.trailing_padding,
         av_get_sample_fmt_name(static_cast<AVSampleFormat>(s->baseline_format)),
         s->time_base.num, s->time_base.den,
         integer_eligible_ ? "yes" : "no",
         source_bytes_per_sample_);

    SetError("");
    if (error_out) error_out->clear();
    return true;
}

// --- OpenFromStream ---

bool FfmpegDecoderWrapper::OpenFromStream(JNIEnv* env, jlong streamHandle, std::string* error_out) {
    if (state_ != nullptr) {
        SetError("ffmpeg_already_open");
        if (error_out) *error_out = last_error_;
        return false;
    }

    if (!env || streamHandle == 0) {
        SetError("ffmpeg_stream_invalid_args");
        if (error_out) *error_out = last_error_;
        return false;
    }

    // Pre-populate bridge method-ID cache while we have a clean JNIEnv*.
    // Subsequent calls from AVIO callback threads reuse the cached IDs.
    if (!EnsureBridgeCacheInitialized(env)) {
        SetError("ffmpeg_stream_bridge_init_failed");
        if (error_out) *error_out = last_error_;
        return false;
    }

    auto* s = new DecoderState();
    // fd remains -1 — this is a stream-backed instance.

    // Allocate HttpIOContext; store JavaVM* + numeric handle.
    s->http_io_ctx = new HttpIOContext();
    if (env->GetJavaVM(&s->http_io_ctx->vm) != JNI_OK) {
        SetError("ffmpeg_stream_get_jvm_failed");
        delete s->http_io_ctx;
        delete s;
        if (error_out) *error_out = last_error_;
        return false;
    }
    s->http_io_ctx->stream_handle = streamHandle;

    // The chained-Ogg map over HTTP, before the first open. The peek reads the
    // stream's first bytes, which FFmpeg's open then reads from the replay. For an Ogg file whose head
    // group was read whole and whose size the stream knows, the tail check runs; a chained file is walked
    // and mapped, and every counted link gets a light open over its sized window; one strict request then
    // returns the stream to link 1, whose playing demuxer is opened over an unsized window. Any fault
    // takes today's path, below; the open fails only when the stream was displaced and could not be
    // brought back.
    {
        HttpIOContext* http = s->http_io_ctx;
        std::vector<uint32_t> head_serials;
        OggChainMap map;
        int mapped = 0;
        if (PeekStreamPrefix(http, head_serials)) mapped = MapChainedOggStream(http, head_serials, map);
        if (mapped > 0) {
            OggChainCount count;
            http->strict_repositions = true;
            const bool counted = CountLinks(-1, http, map, nullptr, count);
            // Link 1 begins at byte 0, so this one request is also the return to the start after a fault.
            // The replay is retired first: a count that failed before its first window (an allocation)
            // left it live, and FFmpeg must then read the start from the stream, once.
            http->replay_live = false;
            if (StreamSeekStrict(http, map.spans[0].begin) < 0) {
                mapped = -1;
            } else if (!counted) {
                mapped = 0;
            }
            http->strict_repositions = false;
            if (mapped > 0) {
                LinkDemuxer first;
                if (OpenLinkDemuxer(MakeWindow(-1, http, map.spans[0], /*sized=*/false), first)) {
                    AdoptChainedOpen(s, count, first);
                } else {
                    first.Reset();
                    mapped = ReturnStreamToStart(http);
                }
            }
        }
        if (mapped < 0) {
            SetError("ffmpeg_stream_reposition_failed");
            delete s->http_io_ctx;
            delete s;
            if (error_out) *error_out = last_error_;
            return false;
        }
    }

    int ret = 0;
    if (!s->chained) {
        // Allocate AVIO buffer (32KB — same as FD path; the size the peek's reads ask for, ReadPrefixTo)
        const int avio_buf_size = kAvioBufferBytes;
        s->avio_buffer = static_cast<uint8_t*>(av_malloc(avio_buf_size));
        if (!s->avio_buffer) {
            SetError("ffmpeg_stream_avio_alloc_failed");
            delete s->http_io_ctx;
            delete s;
            if (error_out) *error_out = last_error_;
            return false;
        }

        // Create custom AVIO context backed by http_read / http_seek
        s->avio_ctx = avio_alloc_context(
            s->avio_buffer, avio_buf_size,
            0,  // write_flag = 0 (read-only)
            s->http_io_ctx,
            http_read, nullptr, http_seek
        );
        if (!s->avio_ctx) {
            SetError("ffmpeg_stream_avio_ctx_alloc_failed");
            av_free(s->avio_buffer);
            delete s->http_io_ctx;
            delete s;
            if (error_out) *error_out = last_error_;
            return false;
        }

        // Open format context with custom I/O
        s->fmt_ctx = avformat_alloc_context();
        if (!s->fmt_ctx) {
            SetError("ffmpeg_stream_fmt_alloc_failed");
            FreeAvioContextAndBuffer(s);
            delete s->http_io_ctx;
            delete s;
            if (error_out) *error_out = last_error_;
            return false;
        }
        s->fmt_ctx->pb = s->avio_ctx;

        ret = OpenInputWithProbeRetry(&s->fmt_ctx, s->avio_ctx);  // the one open (ffmpeg_open_input.h)
        if (ret < 0) {
            char err_buf[AV_ERROR_MAX_STRING_SIZE];
            av_strerror(ret, err_buf, sizeof(err_buf));
            SetError(std::string("ffmpeg_stream_open_input_failed: ") + err_buf);
            // avformat_open_input frees fmt_ctx on failure
            FreeAvioContextAndBuffer(s);
            delete s->http_io_ctx;
            delete s;
            if (error_out) *error_out = last_error_;
            return false;
        }

        ret = avformat_find_stream_info(s->fmt_ctx, nullptr);
        if (ret < 0) {
            char err_buf[AV_ERROR_MAX_STRING_SIZE];
            av_strerror(ret, err_buf, sizeof(err_buf));
            SetError(std::string("ffmpeg_stream_find_stream_failed: ") + err_buf);
            avformat_close_input(&s->fmt_ctx);
            FreeAvioContextAndBuffer(s);
            delete s->http_io_ctx;
            delete s;
            if (error_out) *error_out = last_error_;
            return false;
        }

        // Find best audio stream
        s->audio_stream_index = av_find_best_stream(
            s->fmt_ctx, AVMEDIA_TYPE_AUDIO, -1, -1, nullptr, 0
        );
        if (s->audio_stream_index < 0) {
            SetError("ffmpeg_stream_no_audio_stream");
            avformat_close_input(&s->fmt_ctx);
            FreeAvioContextAndBuffer(s);
            delete s->http_io_ctx;
            delete s;
            if (error_out) *error_out = last_error_;
            return false;
        }
    }

    AVStream* stream = s->fmt_ctx->streams[s->audio_stream_index];
    s->time_base = stream->time_base;
    const AVCodec* codec = avcodec_find_decoder(stream->codecpar->codec_id);
    if (!codec) {
        SetError("ffmpeg_stream_codec_not_found");
        avformat_close_input(&s->fmt_ctx);
        FreeAvioContextAndBuffer(s);
        delete s->http_io_ctx;
        delete s;
        if (error_out) *error_out = last_error_;
        return false;
    }

    s->codec_ctx = avcodec_alloc_context3(codec);
    if (!s->codec_ctx) {
        SetError("ffmpeg_stream_codec_alloc_failed");
        avformat_close_input(&s->fmt_ctx);
        FreeAvioContextAndBuffer(s);
        delete s->http_io_ctx;
        delete s;
        if (error_out) *error_out = last_error_;
        return false;
    }

    ret = avcodec_parameters_to_context(s->codec_ctx, stream->codecpar);
    if (ret < 0) {
        SetError("ffmpeg_stream_params_to_ctx_failed");
        avcodec_free_context(&s->codec_ctx);
        avformat_close_input(&s->fmt_ctx);
        FreeAvioContextAndBuffer(s);
        delete s->http_io_ctx;
        delete s;
        if (error_out) *error_out = last_error_;
        return false;
    }

    if (!OpenDecoderAndPrime(s, codec, "ffmpeg_stream_")) {
        avcodec_free_context(&s->codec_ctx);
        avformat_close_input(&s->fmt_ctx);
        FreeAvioContextAndBuffer(s);
        delete s->http_io_ctx;
        delete s;
        if (error_out) *error_out = last_error_;
        return false;
    }

    // Populate stream info (identical to OpenFromFd — settled at open, Law T4); the shape
    // fields came from the first frame.
    stream_info_.codec_name = codec->name ? codec->name : "unknown";
    stream_info_.container_format = s->fmt_ctx->iformat->name
        ? s->fmt_ctx->iformat->name : "unknown";

    if (stream->duration > 0 && stream->time_base.den > 0) {
        stream_info_.total_frames = av_rescale(
            stream->duration,
            stream->time_base.num * (int64_t)stream_info_.sample_rate_hz,
            stream->time_base.den
        );
    } else if (s->fmt_ctx->duration > 0) {
        stream_info_.total_frames = av_rescale(
            s->fmt_ctx->duration,
            stream_info_.sample_rate_hz,
            AV_TIME_BASE
        );
    }

    if (s->fmt_ctx->duration > 0) {
        stream_info_.duration_us = s->fmt_ctx->duration;
    } else if (stream->duration > 0) {
        stream_info_.duration_us = av_rescale_q(
            stream->duration, stream->time_base, {1, AV_TIME_BASE}
        );
    }
    // ⚠ TWIN SITE: OpenFromFd applies the same rule, the SV8 header read included, and fails its open
    // the same way when the read position cannot be put back.
    if (!CorrectStatedLength(s->fmt_ctx, stream, stream_info_)) {
        SetError("ffmpeg_stream_sv8_header_restore_failed");
        integer_eligible_ = false;
        source_bytes_per_sample_ = 0;
        av_frame_free(&s->frame);
        av_packet_free(&s->packet);
        swr_free(&s->swr_ctx);
        av_channel_layout_uninit(&s->baseline_layout);
        avcodec_free_context(&s->codec_ctx);
        avformat_close_input(&s->fmt_ctx);
        FreeAvioContextAndBuffer(s);
        delete s->http_io_ctx;
        delete s;
        if (error_out) *error_out = last_error_;
        return false;
    }
    // A chained Ogg file (item 7) states the sum of its counted links, the frames that play; the playing
    // demuxer here is unsized and states none. ⚠ TWIN SITE: OpenFromFd.
    if (s->chained) {
        stream_info_.total_frames = s->counted_frames;
        stream_info_.duration_us = av_rescale(s->counted_frames, 1000000LL, stream_info_.sample_rate_hz);
    }

    stream_info_.initial_padding = s->codec_ctx->initial_padding;
    stream_info_.trailing_padding = s->codec_ctx->trailing_padding;
    stream_info_.bitrate_bps = static_cast<int>(
        s->fmt_ctx->bit_rate > 0 ? s->fmt_ctx->bit_rate
                                 : stream->codecpar->bit_rate
    );
    // A chained Ogg file states link 1's bit rate over link 1's own bytes, as its light open (sized
    // window) stated it; the playing demuxer is unsized.
    if (s->chained && s->links[0].bit_rate > 0) {
        stream_info_.bitrate_bps = static_cast<int>(s->links[0].bit_rate);
    }

    // ReplayGain extraction — identical logic to OpenFromFd.
    // Opus NaN-guard via shared helper (invariant I11).
    if (strcmp(stream_info_.codec_name.c_str(), "opus") == 0) {
        ApplyOpusReplayGainGuard(stream_info_);
    } else {
        AVStream* const audio_stream = s->fmt_ctx->streams[s->audio_stream_index];
        auto rg_lookup = [&](const char* key) -> const char* {
            const AVDictionaryEntry* e = av_dict_get(s->fmt_ctx->metadata, key, nullptr, 0);
            if (e == nullptr) {
                e = av_dict_get(audio_stream->metadata, key, nullptr, 0);
            }
            return (e != nullptr) ? e->value : nullptr;
        };

        auto rg_parse_gain = [](const char* raw) -> float {
            if (raw == nullptr) return NAN;
            return rg::ParseGainDb(std::string(raw));
        };

        auto rg_parse_peak = [](const char* raw) -> float {
            if (raw == nullptr) return NAN;
            return rg::ParsePeakLinear(std::string(raw));
        };

        stream_info_.rg_track_gain_db     = rg_parse_gain(rg_lookup(rg::kReplayGainTrackGainKey));
        stream_info_.rg_album_gain_db     = rg_parse_gain(rg_lookup(rg::kReplayGainAlbumGainKey));
        stream_info_.rg_track_peak_linear = rg_parse_peak(rg_lookup(rg::kReplayGainTrackPeakKey));
        stream_info_.rg_album_peak_linear = rg_parse_peak(rg_lookup(rg::kReplayGainAlbumPeakKey));
    }

    // The tag
    // tail (title/artist/album/date) was extracted ONLY in OpenFromFd — the
    // OpenFromFd/OpenFromStream clone drift the carried OpenCommon obligation
    // predicts. Stream-backed handles therefore always handed blanks to
    // HttpPcmStreamSource's StreamChartaTags fold (Charta silently served the
    // DIDL fallback where decoded truth was promised).
    // Mirror of OpenFromFd's block verbatim; the ROOT cure
    // (OpenCommon extraction) is still owed;
    // this copy is bound to
    // its twin: EDIT BOTH SITES OR EXTRACT OpenCommon.
    {
        AVStream* const audio_stream_for_tags = s->fmt_ctx->streams[s->audio_stream_index];
        auto tag_lookup = [&](const char* key) -> const char* {
            const AVDictionaryEntry* e = av_dict_get(s->fmt_ctx->metadata, key, nullptr, 0);
            if (e == nullptr) {
                e = av_dict_get(audio_stream_for_tags->metadata, key, nullptr, 0);
            }
            return (e != nullptr) ? e->value : nullptr;
        };

        if (const char* v = tag_lookup("title")) stream_info_.title = v;
        if (const char* v = tag_lookup("artist")) stream_info_.artist = v;
        if (const char* v = tag_lookup("album")) stream_info_.album = v;
        if (const char* date_raw = tag_lookup("date")) {
            const std::string raw(date_raw);
            if (raw.size() >= 4) {
                const std::string year_str = raw.substr(0, 4);
                const int y = std::atoi(year_str.c_str());
                if (y != 0) {
                    stream_info_.year_present = true;
                    stream_info_.year_value = y;
                }
            }
        }
    }

    state_ = s;
    discard_target_frame_ = -1;
    end_reason_ = kEndReasonNone;
    if (s->chained) {
        LOGI("Chained Ogg: %zu counted links, %" PRId64 " frames%s", s->links.size(), s->counted_frames,
             s->uncounted_follows ? ", then a link that changes shape" : "");
    }

    LOGI("OpenFromStream: codec=%s container=%s rate=%d ch=%d bits=%d "
         "frames=%" PRId64 " dur_us=%" PRId64 " integer_eligible=%s",
         stream_info_.codec_name.c_str(),
         stream_info_.container_format.c_str(),
         stream_info_.sample_rate_hz,
         stream_info_.channels,
         stream_info_.bit_depth,
         stream_info_.total_frames,
         stream_info_.duration_us,
         integer_eligible_ ? "yes" : "no");

    SetError("");
    if (error_out) error_out->clear();
    return true;
}

// --- ReadFrames ---

bool FfmpegDecoderWrapper::ReadFrames(
    size_t max_frames,
    FfmpegDecodeChunk* chunk_out,
    std::string* error_out
) {
    if (!state_) {
        SetError("ffmpeg_not_open");
        if (error_out) *error_out = last_error_;
        return false;
    }

    auto* s = state_;
    const int channels = stream_info_.channels;
    chunk_out->pcm_float_interleaved.clear();
    chunk_out->frame_count = 0;
    chunk_out->end_of_stream = false;

    if (s->eos_reached) {
        chunk_out->end_of_stream = true;
        return true;
    }
    if (!s->link_error.empty()) {
        SetError(s->link_error);
        if (error_out) *error_out = last_error_;
        return false;
    }

    size_t frames_collected = 0;

    while (frames_collected < max_frames) {
        // A decoded frame held since open (or a link switch, a seek onto another link) is read first;
        // then the decoder is asked.
        int ret = 0;
        if (s->primed_frame_pending) {
            s->primed_frame_pending = false;
        } else {
            ret = avcodec_receive_frame(s->codec_ctx, s->frame);
        }

        if (ret == AVERROR(EAGAIN)) {
            // Need more input — read a packet
            ret = av_read_frame(s->fmt_ctx, s->packet);
            if (ret == AVERROR_EOF) {
                // Flush decoder with null packet
                avcodec_send_packet(s->codec_ctx, nullptr);
                // Try receive again
                ret = avcodec_receive_frame(s->codec_ctx, s->frame);
                if (ret == AVERROR_EOF || ret == AVERROR(EAGAIN)) {
                    // The decoder drained: on a chained file, the end of a link.
                    if (s->chained) {
                        const int step = AdvanceLink(s);
                        if (step > 0) continue;
                        if (step < 0) {
                            if (frames_collected > 0) break;  // these frames now; the failure next read
                            if (error_out) *error_out = last_error_;
                            return false;
                        }
                    }
                    s->eos_reached = true;
                    chunk_out->end_of_stream = true;
                    break;
                }
                if (ret < 0) {
                    char err_buf[AV_ERROR_MAX_STRING_SIZE];
                    av_strerror(ret, err_buf, sizeof(err_buf));
                    SetError(std::string("ffmpeg_flush_receive_failed: ") + err_buf);
                    if (error_out) *error_out = last_error_;
                    return false;
                }
                // Fall through to process the flushed frame
            } else if (ret < 0) {
                char err_buf[AV_ERROR_MAX_STRING_SIZE];
                av_strerror(ret, err_buf, sizeof(err_buf));
                SetError(std::string("ffmpeg_read_packet_failed: ") + err_buf);
                if (error_out) *error_out = last_error_;
                return false;
            } else {
                // Got a packet — skip non-audio streams
                if (s->packet->stream_index != s->audio_stream_index) {
                    av_packet_unref(s->packet);
                    continue;
                }
                ret = avcodec_send_packet(s->codec_ctx, s->packet);
                av_packet_unref(s->packet);
                if (ret < 0 && ret != AVERROR(EAGAIN)) {
                    char err_buf[AV_ERROR_MAX_STRING_SIZE];
                    av_strerror(ret, err_buf, sizeof(err_buf));
                    SetError(std::string("ffmpeg_send_packet_failed: ") + err_buf);
                    if (error_out) *error_out = last_error_;
                    return false;
                }
                continue;  // Try receive again
            }
        } else if (ret == AVERROR_EOF) {
            // The decoder drained: on a chained file, the end of a link.
            if (s->chained) {
                const int step = AdvanceLink(s);
                if (step > 0) continue;
                if (step < 0) {
                    if (frames_collected > 0) break;  // these frames now; the failure next read
                    if (error_out) *error_out = last_error_;
                    return false;
                }
            }
            s->eos_reached = true;
            chunk_out->end_of_stream = true;
            break;
        } else if (ret < 0) {
            char err_buf[AV_ERROR_MAX_STRING_SIZE];
            av_strerror(ret, err_buf, sizeof(err_buf));
            SetError(std::string("ffmpeg_receive_frame_failed: ") + err_buf);
            if (error_out) *error_out = last_error_;
            return false;
        }

        // Got a decoded frame — check post-seek discard
        const int frame_samples = s->frame->nb_samples;
        if (frame_samples <= 0) {
            av_frame_unref(s->frame);
            continue;
        }

        // Post-seek frame discard: a frame wholly before the seek target is dropped; the first frame
        // that reaches the target, or whose position cannot be placed, ends the discard. Where
        // SeeksToTheSample it gives up its leading [lead] frames when it starts before the target;
        // elsewhere it is kept whole.
        int lead = 0;
        if (discard_target_frame_ >= 0) {
            // The target and the frame's position are within the open link (a chained Ogg file's link;
            // the file itself otherwise, link_first_frame 0); frames_decoded stays the file's count.
            int64_t link_decoded = s->frames_decoded - s->link_first_frame;
            lead = SeekDiscardLeadingFrames(SeeksToTheSample(s->fmt_ctx), s->frame->pts, s->time_base,
                                            stream_info_.sample_rate_hz, frame_samples,
                                            discard_target_frame_, link_decoded,
                                            s->seek_position_anchored);
            s->frames_decoded = s->link_first_frame + link_decoded;
            if (lead == frame_samples) {
                av_frame_unref(s->frame);
                continue;
            }
            discard_target_frame_ = -1;
        }

        // A frame whose shape differs from the first frame's ends the stream here: it is never
        // converted or packed, and the frames already collected are returned.
        if (!FrameMatchesBaseline(s->frame, s->codec_ctx, s->baseline_layout,
                                  s->baseline_format, s->baseline_rate, s->baseline_raw_bits)) {
            av_frame_unref(s->frame);
            s->eos_reached = true;
            end_reason_ = kEndReasonShapeChanged;
            chunk_out->end_of_stream = true;
            break;
        }

        // Convert to interleaved float32 via swresample
        // Ensure output buffer capacity
        if (frame_samples > s->swr_output_capacity) {
            av_freep(&s->swr_output_buffer);
            s->swr_output_buffer = static_cast<float*>(
                av_malloc(frame_samples * channels * sizeof(float))
            );
            s->swr_output_capacity = frame_samples;
        }

        uint8_t* out_ptr = reinterpret_cast<uint8_t*>(s->swr_output_buffer);
        int converted = swr_convert(
            s->swr_ctx,
            &out_ptr, frame_samples,
            const_cast<const uint8_t**>(s->frame->extended_data),
            frame_samples
        );

        av_frame_unref(s->frame);

        // The conversion keeps the rate, so the converted frames align with the frame's; the first
        // [lead] are the lead trimmed after a seek.
        const int delivered = converted - lead;
        if (delivered <= 0) continue;

        // Append the converted frames to output.
        // May exceed max_frames on the final packet — the Kotlin layer's
        // pendingBuffer handles the overflow. Never drop decoded frames.
        const size_t samples_to_take = static_cast<size_t>(delivered) * channels;
        const size_t current_size = chunk_out->pcm_float_interleaved.size();
        chunk_out->pcm_float_interleaved.resize(current_size + samples_to_take);
        std::memcpy(
            chunk_out->pcm_float_interleaved.data() + current_size,
            s->swr_output_buffer + static_cast<size_t>(lead) * channels,
            samples_to_take * sizeof(float)
        );

        frames_collected += static_cast<size_t>(delivered);
        s->frames_decoded += delivered;
    }

    chunk_out->frame_count = static_cast<int>(frames_collected);

    if (error_out) error_out->clear();
    return true;
}

// --- ReadFramesInteger ---

bool FfmpegDecoderWrapper::ReadFramesInteger(
    size_t max_frames,
    FfmpegIntegerDecodeChunk* chunk_out,
    std::string* error_out
) {
    if (!state_) {
        SetError("ffmpeg_not_open");
        if (error_out) *error_out = last_error_;
        return false;
    }

    if (!integer_eligible_) {
        SetError("ffmpeg_integer_not_eligible");
        if (error_out) *error_out = last_error_;
        return false;
    }

    auto* s = state_;
    const int channels = stream_info_.channels;
    const int bps = source_bytes_per_sample_;
    const int bit_depth = stream_info_.bit_depth;
    chunk_out->pcm_bytes.clear();
    chunk_out->frame_count = 0;
    chunk_out->sample_rate_hz = stream_info_.sample_rate_hz;
    chunk_out->channels = channels;
    chunk_out->bit_depth = bit_depth;
    chunk_out->bytes_per_sample = bps;
    chunk_out->presentation_time_us = 0;
    chunk_out->end_of_stream = false;

    if (s->eos_reached) {
        chunk_out->end_of_stream = true;
        return true;
    }
    if (!s->link_error.empty()) {
        SetError(s->link_error);
        if (error_out) *error_out = last_error_;
        return false;
    }

    // Compute presentation time from current decode position
    if (stream_info_.sample_rate_hz > 0) {
        chunk_out->presentation_time_us = av_rescale(
            s->frames_decoded, 1000000LL, stream_info_.sample_rate_hz
        );
    }

    size_t frames_collected = 0;
    // The first decoded frame's format: every frame packed here has it (a frame that differs ends the stream).
    const auto native_fmt = static_cast<AVSampleFormat>(s->baseline_format);
    const bool is_planar = av_sample_fmt_is_planar(native_fmt);
    // Bytes per sample in the decoded AVFrame (may differ from source bps —
    // e.g., ALAC 24-bit decodes to S32P = 4 bytes per sample in the frame)
    const int frame_bps = av_get_bytes_per_sample(native_fmt);

    while (frames_collected < max_frames) {
        // A decoded frame held since open (or a link switch, a seek onto another link) is read first;
        // then the decoder is asked.
        int ret = 0;
        if (s->primed_frame_pending) {
            s->primed_frame_pending = false;
        } else {
            ret = avcodec_receive_frame(s->codec_ctx, s->frame);
        }

        if (ret == AVERROR(EAGAIN)) {
            // Need more input — read a packet
            ret = av_read_frame(s->fmt_ctx, s->packet);
            if (ret == AVERROR_EOF) {
                avcodec_send_packet(s->codec_ctx, nullptr);
                ret = avcodec_receive_frame(s->codec_ctx, s->frame);
                if (ret == AVERROR_EOF || ret == AVERROR(EAGAIN)) {
                    // The decoder drained: on a chained file, the end of a link.
                    if (s->chained) {
                        const int step = AdvanceLink(s);
                        if (step > 0) continue;
                        if (step < 0) {
                            if (frames_collected > 0) break;  // these frames now; the failure next read
                            if (error_out) *error_out = last_error_;
                            return false;
                        }
                    }
                    s->eos_reached = true;
                    chunk_out->end_of_stream = true;
                    break;
                }
                if (ret < 0) {
                    char err_buf[AV_ERROR_MAX_STRING_SIZE];
                    av_strerror(ret, err_buf, sizeof(err_buf));
                    SetError(std::string("ffmpeg_integer_flush_failed: ") + err_buf);
                    if (error_out) *error_out = last_error_;
                    return false;
                }
            } else if (ret < 0) {
                char err_buf[AV_ERROR_MAX_STRING_SIZE];
                av_strerror(ret, err_buf, sizeof(err_buf));
                SetError(std::string("ffmpeg_integer_read_packet_failed: ") + err_buf);
                if (error_out) *error_out = last_error_;
                return false;
            } else {
                if (s->packet->stream_index != s->audio_stream_index) {
                    av_packet_unref(s->packet);
                    continue;
                }
                ret = avcodec_send_packet(s->codec_ctx, s->packet);
                av_packet_unref(s->packet);
                if (ret < 0 && ret != AVERROR(EAGAIN)) {
                    char err_buf[AV_ERROR_MAX_STRING_SIZE];
                    av_strerror(ret, err_buf, sizeof(err_buf));
                    SetError(std::string("ffmpeg_integer_send_packet_failed: ") + err_buf);
                    if (error_out) *error_out = last_error_;
                    return false;
                }
                continue;
            }
        } else if (ret == AVERROR_EOF) {
            // The decoder drained: on a chained file, the end of a link.
            if (s->chained) {
                const int step = AdvanceLink(s);
                if (step > 0) continue;
                if (step < 0) {
                    if (frames_collected > 0) break;  // these frames now; the failure next read
                    if (error_out) *error_out = last_error_;
                    return false;
                }
            }
            s->eos_reached = true;
            chunk_out->end_of_stream = true;
            break;
        } else if (ret < 0) {
            char err_buf[AV_ERROR_MAX_STRING_SIZE];
            av_strerror(ret, err_buf, sizeof(err_buf));
            SetError(std::string("ffmpeg_integer_receive_failed: ") + err_buf);
            if (error_out) *error_out = last_error_;
            return false;
        }

        // Got a decoded frame
        const int frame_samples = s->frame->nb_samples;
        if (frame_samples <= 0) {
            av_frame_unref(s->frame);
            continue;
        }

        // Post-seek frame discard: a frame wholly before the seek target is dropped; the first frame
        // that reaches the target, or whose position cannot be placed, ends the discard. Where
        // SeeksToTheSample it gives up its leading [lead] frames when it starts before the target;
        // elsewhere it is kept whole.
        int lead = 0;
        if (discard_target_frame_ >= 0) {
            // The target and the frame's position are within the open link (a chained Ogg file's link;
            // the file itself otherwise, link_first_frame 0); frames_decoded stays the file's count.
            int64_t link_decoded = s->frames_decoded - s->link_first_frame;
            lead = SeekDiscardLeadingFrames(SeeksToTheSample(s->fmt_ctx), s->frame->pts, s->time_base,
                                            stream_info_.sample_rate_hz, frame_samples,
                                            discard_target_frame_, link_decoded,
                                            s->seek_position_anchored);
            s->frames_decoded = s->link_first_frame + link_decoded;
            if (lead == frame_samples) {
                av_frame_unref(s->frame);
                continue;
            }
            discard_target_frame_ = -1;
        }

        // A frame whose shape differs from the first frame's ends the stream here: it is never
        // converted or packed, and the frames already collected are returned.
        if (!FrameMatchesBaseline(s->frame, s->codec_ctx, s->baseline_layout,
                                  s->baseline_format, s->baseline_rate, s->baseline_raw_bits)) {
            av_frame_unref(s->frame);
            s->eos_reached = true;
            end_reason_ = kEndReasonShapeChanged;
            chunk_out->end_of_stream = true;
            break;
        }

        // Pack decoded integer samples to interleaved LE bytes at source bit depth.
        // No swresample — direct extraction from AVFrame data.
        //
        // CRITICAL: FFmpeg left-justifies samples in wider containers.
        // E.g., ALAC 24-bit decoded to S32P: valid bits in upper 24, lower 8 are
        // zero padding. We must right-shift by (frame_bps * 8 - bit_depth) to
        // move valid bits into the LSBs before packing.
        // This differs from libFLAC, which right-justifies (valid bits in LSBs).
        const int shift_bits = (frame_bps * 8) - bit_depth;
        // shift_bits == 0 when container matches source (S16 16-bit, S32 32-bit)
        // shift_bits == 8 when 24-bit in S32P container

        const size_t old_size = chunk_out->pcm_bytes.size();
        // After a seek, the first [lead] frames are the trimmed lead and are not packed.
        const int delivered = frame_samples - lead;
        const size_t new_bytes = static_cast<size_t>(delivered) * channels * bps;
        chunk_out->pcm_bytes.resize(old_size + new_bytes);
        uint8_t* dst = chunk_out->pcm_bytes.data() + old_size;

        for (int i = lead; i < frame_samples; ++i) {
            for (int ch = 0; ch < channels; ++ch) {
                // Extract the integer sample value from the decoded frame
                int32_t sample = 0;

                if (is_planar) {
                    // Planar: each channel in separate data[ch] plane
                    const uint8_t* plane = s->frame->extended_data[ch];
                    if (frame_bps == 2) {
                        // S16P
                        const auto* src = reinterpret_cast<const int16_t*>(plane);
                        sample = static_cast<int32_t>(src[i]);
                    } else if (frame_bps == 4) {
                        // S32P (ALAC 24-bit, WavPack 32-bit, etc.)
                        const auto* src = reinterpret_cast<const int32_t*>(plane);
                        sample = src[i];
                    } else if (frame_bps == 1) {
                        // U8P — offset binary, convert to signed
                        sample = static_cast<int32_t>(plane[i]) - 128;
                    } else if (frame_bps == 8) {
                        // S64P — take upper 32 bits (left-justified)
                        const auto* src = reinterpret_cast<const int64_t*>(plane);
                        sample = static_cast<int32_t>(src[i] >> 32);
                    }
                } else {
                    // Interleaved: all channels in data[0]
                    const uint8_t* plane = s->frame->data[0];
                    const int sample_offset = (i * channels + ch) * frame_bps;
                    if (frame_bps == 2) {
                        const auto* src = reinterpret_cast<const int16_t*>(
                            plane + sample_offset);
                        sample = static_cast<int32_t>(*src);
                    } else if (frame_bps == 4) {
                        const auto* src = reinterpret_cast<const int32_t*>(
                            plane + sample_offset);
                        sample = *src;
                    } else if (frame_bps == 1) {
                        sample = static_cast<int32_t>(plane[sample_offset]) - 128;
                    } else if (frame_bps == 8) {
                        const auto* src = reinterpret_cast<const int64_t*>(
                            plane + sample_offset);
                        sample = static_cast<int32_t>(*src >> 32);
                    }
                }

                // Right-shift to move valid bits into LSBs.
                // FFmpeg left-justifies: 24-bit ALAC in S32P has 8 zero-padding
                // bits at the bottom. Shift moves the signal into the lower bits.
                // When shift_bits == 0 (container matches source), this is a no-op.
                if (shift_bits > 0) {
                    sample >>= shift_bits;
                }

                // Pack to LE bytes at source bit depth
                if (bps == 2) {
                    const auto s16 = static_cast<int16_t>(sample);
                    dst[0] = static_cast<uint8_t>(s16 & 0xFF);
                    dst[1] = static_cast<uint8_t>((s16 >> 8) & 0xFF);
                } else if (bps == 3) {
                    dst[0] = static_cast<uint8_t>(sample & 0xFF);
                    dst[1] = static_cast<uint8_t>((sample >> 8) & 0xFF);
                    dst[2] = static_cast<uint8_t>((sample >> 16) & 0xFF);
                } else if (bps == 4) {
                    dst[0] = static_cast<uint8_t>(sample & 0xFF);
                    dst[1] = static_cast<uint8_t>((sample >> 8) & 0xFF);
                    dst[2] = static_cast<uint8_t>((sample >> 16) & 0xFF);
                    dst[3] = static_cast<uint8_t>((sample >> 24) & 0xFF);
                } else if (bps == 1) {
                    // 8-bit: offset binary for output
                    dst[0] = static_cast<uint8_t>(sample + 128);
                }
                dst += bps;
            }
        }

        frames_collected += static_cast<size_t>(delivered);
        s->frames_decoded += delivered;
        av_frame_unref(s->frame);
    }

    chunk_out->frame_count = static_cast<int>(frames_collected);

    if (error_out) error_out->clear();
    return true;
}

bool FfmpegDecoderWrapper::IsIntegerEligible() const {
    return integer_eligible_;
}

// --- SeekToFrame ---

bool FfmpegDecoderWrapper::SeekToFrame(int64_t frame_position, std::string* error_out) {
    if (!state_) {
        SetError("ffmpeg_not_open");
        if (error_out) *error_out = last_error_;
        return false;
    }

    auto* s = state_;

    if (s->chained) {
        const bool ok = SeekChained(s, frame_position);
        if (error_out) *error_out = last_error_;
        return ok;
    }

    if (!SeekOpenDemuxer(s, frame_position)) {
        if (error_out) *error_out = last_error_;
        return false;
    }

    // Set discard target for post-seek frame discard
    discard_target_frame_ = frame_position;

    // Reset EOS and its reason
    s->eos_reached = false;
    end_reason_ = kEndReasonNone;
    // Not a real position until a frame with a pts re-anchors it (SeekDiscardLeadingFrames).
    s->frames_decoded = frame_position;
    s->seek_position_anchored = false;

    SetError("");
    if (error_out) error_out->clear();
    return true;
}

bool FfmpegDecoderWrapper::SeekOpenDemuxer(DecoderState* s, int64_t target) {
    // Convert frame position to stream timestamp: rounded down where SeeksToTheSample, so the request
    // never lies past the target; for every other codec rounded to nearest, as av_rescale rounds.
    const AVCodecID codec_id = s->codec_ctx->codec_id;
    int64_t target_ts = av_rescale_rnd(
        target,
        s->time_base.den,
        s->time_base.num * (int64_t)stream_info_.sample_rate_hz,
        SeeksToTheSample(s->fmt_ctx) ? AV_ROUND_DOWN : AV_ROUND_NEAR_INF
    );
    // Musepack SV8: the demuxer stamps its second index entry 1 (mpc8.c:192) though it points at
    // packet 1 << seekd, as every later entry is stamped (:205), so a request below the third entry's
    // timestamp could land on that entry, past the target. Such a request, or any request on an index
    // of fewer than three entries, goes to 0, and the discard decodes forward from the start.
    if (codec_id == AV_CODEC_ID_MUSEPACK8) {
        AVStream* st = s->fmt_ctx->streams[s->audio_stream_index];
        const AVIndexEntry* third =
            avformat_index_get_entries_count(st) >= 3 ? avformat_index_get_entry(st, 2) : nullptr;
        if (!third || target_ts < third->timestamp) target_ts = 0;
    }

    int ret = av_seek_frame(
        s->fmt_ctx, s->audio_stream_index,
        target_ts, AVSEEK_FLAG_BACKWARD
    );
    if (ret < 0) {
        char err_buf[AV_ERROR_MAX_STRING_SIZE];
        av_strerror(ret, err_buf, sizeof(err_buf));
        SetError(std::string("ffmpeg_seek_failed: ") + err_buf);
        return false;
    }

    // Flush codec state; a first frame not yet read belongs to the old position
    avcodec_flush_buffers(s->codec_ctx);
    // The flush leaves the context's sample rate at the last frame decoded, which after a change of
    // shape is the changed one. The MPEG audio decoders (Layers I, II and III, MP3-on-MP4) stamp a frame
    // from the context before they read its header, so for them the first frame after the seek would
    // carry it; for those decoders only, this puts back the rate the context held while the delivered
    // frames were decoded. A frame that really differs still shows its own rate in the context.
    if (StampsBeforeHeader(s->codec_ctx->codec_id)) {
        s->codec_ctx->sample_rate = s->baseline_rate;
    }
    if (s->primed_frame_pending) {
        av_frame_unref(s->frame);
        s->primed_frame_pending = false;
    }

    LOGI("Seek to frame %" PRId64 " (ts=%" PRId64 ") — success", target, target_ts);
    return true;
}

// Item 9. The link holding [frame_position] is found from the map. On its own link over an fd the open
// demuxer seeks, as on base; otherwise (another link, or any seek over HTTP) that link's demuxer is built
// on its sized window and sought, then a fresh decoder is built and primed, and only then are they
// swapped in: a failed build leaves the open state as it was, as a failed seek does. The post-seek discard
// uses the link-local target; frames_decoded stays the file's count. A seek to the stated length or past
// it lands at the end of the last counted link: end of stream, with the shape-change reason when a link
// that changes shape follows, as plain play ends there. A seek that lands past the last decodable frame of
// its link (the build's priming drained the input, with no decode fault) is where that link, played alone,
// would deliver nothing more: play continues at the start of the next counted link, or, after the last,
// the seek is the seek to the end.
bool FfmpegDecoderWrapper::SeekChained(DecoderState* s, int64_t frame_position) {
    bool to_end = frame_position >= s->counted_frames;
    size_t k = 0;
    int64_t link_target = 0;
    LinkBuild b;
    if (!to_end) {
        while (k + 1 < s->links.size() && frame_position >= s->links[k + 1].first_frame) ++k;
        link_target = frame_position - s->links[k].first_frame;
        if (k == s->current_link && s->http_io_ctx == nullptr) {
            // The open demuxer seeks; it is not primed here, so a seek past the link's last decodable
            // frame drains in the next read, which then crosses to the next link (AdvanceLink).
            if (!SeekOpenDemuxer(s, link_target)) return false;
        } else {
            std::string why;
            if (!BuildLink(s->fd, s->http_io_ctx, s->links[k], /*sized=*/true, link_target,
                           stream_info_.sample_rate_hz, s->packet, b, why)) {
                if (!b.drained_at_end) {
                    SetError("ffmpeg_seek_failed: " + why);
                    return false;
                }
                if (k + 1 < s->links.size()) {
                    // The next counted link from its start, opened as plain play opens it (no seek, so an
                    // Opus link keeps its pre-skip, as its count assumes).
                    LinkBuild next;
                    if (!BuildLink(s->fd, s->http_io_ctx, s->links[k + 1], /*sized=*/true, -1,
                                   stream_info_.sample_rate_hz, s->packet, next, why)) {
                        SetError("ffmpeg_seek_failed: " + why);
                        return false;
                    }
                    AdoptLink(s, k + 1, next);
                    LOGI("Seek to frame %" PRId64 ": past link %zu's last decodable frame; link %zu from its start",
                         frame_position, k + 1, k + 2);
                    discard_target_frame_ = -1;
                    s->eos_reached = false;
                    end_reason_ = kEndReasonNone;
                    s->frames_decoded = s->link_first_frame;
                    s->seek_position_anchored = false;
                    s->link_error.clear();  // a failed link switch is behind a seek that succeeded
                    SetError("");
                    return true;
                }
                to_end = true;
            } else {
                AdoptLink(s, k, b);
                LOGI("Seek to frame %" PRId64 ": link %zu at frame %" PRId64, frame_position, k + 1, link_target);
            }
        }
    }
    if (to_end) {
        if (s->primed_frame_pending) {
            av_frame_unref(s->frame);
            s->primed_frame_pending = false;
        }
        discard_target_frame_ = -1;
        s->eos_reached = true;
        end_reason_ = s->uncounted_follows ? kEndReasonShapeChanged : kEndReasonNone;
        s->frames_decoded = s->counted_frames;
        s->seek_position_anchored = false;
        LOGI("Seek to frame %" PRId64 ": the end of the last counted link", frame_position);
        s->link_error.clear();  // a failed link switch is behind a seek that succeeded
        SetError("");
        return true;
    }

    discard_target_frame_ = link_target;
    s->eos_reached = false;
    end_reason_ = kEndReasonNone;
    // Not a real position until a frame with a pts re-anchors it (SeekDiscardLeadingFrames).
    s->frames_decoded = frame_position;
    s->seek_position_anchored = false;
    s->link_error.clear();  // a failed link switch is behind a seek that succeeded
    SetError("");
    return true;
}

// The chained open's adoption, shared by both opens: the counted links and link 1's playing demuxer, over
// its window, become the open state.
void FfmpegDecoderWrapper::AdoptChainedOpen(DecoderState* s, OggChainCount& count, LinkDemuxer& first) {
    s->chained = true;
    s->links = std::move(count.links);
    s->uncounted_follows = count.uncounted_follows;
    s->counted_frames = count.total_frames;
    s->window = std::move(first.io);
    s->avio_ctx = first.avio;
    first.avio = nullptr;
    s->fmt_ctx = first.fmt;
    first.fmt = nullptr;
    s->audio_stream_index = first.stream_index;
}

// Swaps [b] in for the open demuxer and decoder. The conversion and the baseline (snapshot half, link 1)
// stay; the fresh decoder's first frame is pending for the next read, where the frame check compares it
// with link 1's.
void FfmpegDecoderWrapper::AdoptLink(DecoderState* s, size_t k, LinkBuild& b) {
    avcodec_free_context(&s->codec_ctx);
    avformat_close_input(&s->fmt_ctx);
    FreeAvioContextAndBuffer(s);
    s->window = std::move(b.demuxer.io);
    s->avio_ctx = b.demuxer.avio;
    b.demuxer.avio = nullptr;
    s->fmt_ctx = b.demuxer.fmt;
    b.demuxer.fmt = nullptr;
    s->audio_stream_index = b.demuxer.stream_index;
    s->time_base = s->fmt_ctx->streams[s->audio_stream_index]->time_base;
    s->codec_ctx = b.codec_ctx;
    b.codec_ctx = nullptr;
    av_frame_free(&s->frame);
    s->frame = b.frame;
    b.frame = nullptr;
    s->primed_frame_pending = true;
    s->current_link = k;
    s->link_first_frame = s->links[k].first_frame;
}

// Item 8. Called where the read loops find the decoder drained. Opens the next counted link (over an fd
// on a sized window; over HTTP on an unsized one, at whose base the stream already stands, so plain
// play crosses the join with no request) and continues; after the last counted link, end of stream,
// with the shape-change reason when an uncounted link follows. A rebuild that fails, or an HTTP link
// whose stream ended before the link's last byte (its window's cursor short of its length), is a read
// error: today's decode-failure path, a read that returns no chunk and the error; the read loops first
// return the frames that read already holds. The error is latched (link_error), so every later read
// returns it with no new attempt, as a read error that persists does, until a seek succeeds.
int FfmpegDecoderWrapper::AdvanceLink(DecoderState* s) {
    const size_t next = s->current_link + 1;
    if (next >= s->links.size()) {
        if (s->uncounted_follows) end_reason_ = kEndReasonShapeChanged;
        return 0;
    }
    if (s->window && s->window->http && s->window->cursor < s->window->length) {
        SetError("ffmpeg_link_ended_short");
        s->link_error = last_error_;
        return -1;
    }
    LinkBuild b;
    std::string why;
    if (!BuildLink(s->fd, s->http_io_ctx, s->links[next], /*sized=*/s->http_io_ctx == nullptr, -1,
                   stream_info_.sample_rate_hz, s->packet, b, why)) {
        SetError("ffmpeg_link_switch_failed: " + why);
        s->link_error = last_error_;
        return -1;
    }
    AdoptLink(s, next, b);
    // The link begins at its first frame; a discard still pending belonged to the link that ended.
    s->frames_decoded = s->link_first_frame;
    discard_target_frame_ = -1;
    return 1;
}

// --- Close ---

void FfmpegDecoderWrapper::Close() {
    if (!state_) return;

    auto* s = state_;

    // Free in reverse order of allocation
    av_freep(&s->swr_output_buffer);
    s->swr_output_capacity = 0;

    if (s->packet) av_packet_free(&s->packet);
    if (s->frame) av_frame_free(&s->frame);
    if (s->swr_ctx) swr_free(&s->swr_ctx);
    av_channel_layout_uninit(&s->baseline_layout);
    if (s->codec_ctx) avcodec_free_context(&s->codec_ctx);
    if (s->fmt_ctx) avformat_close_input(&s->fmt_ctx);

    // AVIO buffer ownership: FFmpeg may internally reallocate the buffer
    // passed to avio_alloc_context, so s->avio_buffer may be stale.
    // Use avio_ctx->buffer (the authoritative pointer) for cleanup.
    // av_freep nulls the pointer, so avio_context_free won't double-free.
    // Single teardown site (see FreeAvioContextAndBuffer) — the
    // helper owns the buffer-then-context ordering and the stale-pointer rule.
    FreeAvioContextAndBuffer(s);

    // Stream path: free HttpIOContext. Kotlin-side StreamHandleRegistry.unregister()
    // is called independently by HttpPcmStreamSource.close() — never from here.
    // FD path: close the detached file descriptor.
    if (s->http_io_ctx != nullptr) {
        delete s->http_io_ctx;
        s->http_io_ctx = nullptr;
    } else if (s->fd >= 0) {
        // FD ownership contract: native layer closes the FD.
        // Kotlin must NOT touch the FD after detachFd().
        ::close(s->fd);
        s->fd = -1;
    }

    delete s;
    state_ = nullptr;
    discard_target_frame_ = -1;
    integer_eligible_ = false;
    source_bytes_per_sample_ = 0;
    end_reason_ = kEndReasonNone;

    LOGI("Closed");
}

// --- Accessors ---

const FfmpegStreamInfo& FfmpegDecoderWrapper::SourceInfo() const {
    return stream_info_;
}

const std::string& FfmpegDecoderWrapper::LastError() const {
    return last_error_;
}

int FfmpegDecoderWrapper::EndReason() const {
    return end_reason_;
}

void FfmpegDecoderWrapper::SetError(const std::string& error) {
    last_error_ = error;
    if (!error.empty()) {
        LOGE("%s", error.c_str());
    }
}

}  // namespace voxmachina::ffmpeg
