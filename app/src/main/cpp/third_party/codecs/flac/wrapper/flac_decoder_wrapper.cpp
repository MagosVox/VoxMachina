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

#include "flac_decoder_wrapper.h"

#include <FLAC/stream_decoder.h>

#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cmath>
#include <cstdio>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <mutex>
#include <string>
#include <utility>

#include <strings.h>  // strcasecmp
#include <unistd.h>

#include "../../util/replay_gain_parser.h"

#define LOG_TAG "FlacDecoder"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)

namespace voxmachina::flac {

namespace {

constexpr size_t kDefaultReadChunkFrames = 4096;

std::string WithErrnoDetail(const std::string& base) {
    const int code = errno;
    if (code <= 0) return base;
    return base + "_errno_" + std::to_string(code);
}

float ClampUnit(float value) {
    if (value > 1.0f) return 1.0f;
    if (value < -1.0f) return -1.0f;
    return value;
}

double ScaleForBits(unsigned bits_per_sample) {
    if (bits_per_sample >= 32) {
        return 2147483648.0;
    }
    if (bits_per_sample <= 1) {
        return 1.0;
    }
    return static_cast<double>(1u << (bits_per_sample - 1));
}

std::string DecoderErrorToString(FLAC__StreamDecoderErrorStatus status) {
    switch (status) {
        case FLAC__STREAM_DECODER_ERROR_STATUS_LOST_SYNC:
            return "flac_lost_sync";
        case FLAC__STREAM_DECODER_ERROR_STATUS_BAD_HEADER:
            return "flac_bad_header";
        case FLAC__STREAM_DECODER_ERROR_STATUS_FRAME_CRC_MISMATCH:
            return "flac_crc_mismatch";
        case FLAC__STREAM_DECODER_ERROR_STATUS_UNPARSEABLE_STREAM:
            return "flac_unparseable_stream";
        default:
            return "flac_decode_error";
    }
}

std::string DecoderStateToString(FLAC__StreamDecoderState state) {
    switch (state) {
        case FLAC__STREAM_DECODER_SEARCH_FOR_METADATA:
            return "search_for_metadata";
        case FLAC__STREAM_DECODER_READ_METADATA:
            return "read_metadata";
        case FLAC__STREAM_DECODER_SEARCH_FOR_FRAME_SYNC:
            return "search_for_frame_sync";
        case FLAC__STREAM_DECODER_READ_FRAME:
            return "read_frame";
        case FLAC__STREAM_DECODER_END_OF_STREAM:
            return "end_of_stream";
        case FLAC__STREAM_DECODER_OGG_ERROR:
            return "ogg_error";
        case FLAC__STREAM_DECODER_SEEK_ERROR:
            return "seek_error";
        case FLAC__STREAM_DECODER_ABORTED:
            return "aborted";
        case FLAC__STREAM_DECODER_MEMORY_ALLOCATION_ERROR:
            return "memory_allocation_error";
        case FLAC__STREAM_DECODER_UNINITIALIZED:
            return "uninitialized";
        default:
            return "unknown_state";
    }
}

std::string MetadataTypeToString(int type) {
    switch (type) {
        case FLAC__METADATA_TYPE_STREAMINFO:
            return "streaminfo";
        case FLAC__METADATA_TYPE_PADDING:
            return "padding";
        case FLAC__METADATA_TYPE_APPLICATION:
            return "application";
        case FLAC__METADATA_TYPE_SEEKTABLE:
            return "seektable";
        case FLAC__METADATA_TYPE_VORBIS_COMMENT:
            return "vorbis_comment";
        case FLAC__METADATA_TYPE_CUESHEET:
            return "cuesheet";
        case FLAC__METADATA_TYPE_PICTURE:
            return "picture";
        case FLAC__METADATA_TYPE_UNDEFINED:
            return "undefined";
        default:
            return "unknown";
    }
}

// ---------------------------------------------------------------------------
// ReplayGain Vorbis comment helpers
//
// ---------------------------------------------------------------------------

// Split a Vorbis comment entry of the form "KEY=VALUE" into key and value.
// Returns false if '=' is absent.
bool SplitVorbisComment(const char* entry, std::string* key_out, std::string* value_out) {
    const char* eq = strchr(entry, '=');
    if (eq == nullptr) return false;
    *key_out = std::string(entry, static_cast<size_t>(eq - entry));
    *value_out = std::string(eq + 1);
    return true;
}

}  // namespace

// ---------------------------------------------------------------------------
// StreamHandleBridge JNI infrastructure.
//
// Mirrors ffmpeg_decoder_wrapper.cpp's HttpIOContext/GetOrAttachEnv/bridge-cache
// structurally, NOT extracted into a shared translation unit: this wrapper
// links into `voxmachina_secundus_transport` (flac_decoder_jni.cpp), while the
// ffmpeg wrapper links into the SEPARATE `voxmachina_ffmpeg` shared library
// (see app/src/main/cpp/CMakeLists.txt — two distinct add_library(... SHARED)
// targets). No shared linkage exists to extract into, so the rule
// "add sibling methods, do not fork" applies to the KOTLIN bridge
// (StreamHandleBridge gained tell/length/eof siblings) but NOT to this native
// JNI-attach/method-ID-cache machinery, which is mirrored per-.so instead.
// ---------------------------------------------------------------------------

namespace {

// File-scope cache for StreamHandleBridge method IDs, populated on first use
// from any FLAC callback thread. Guards: written once (double-checked) under
// g_flac_bridge_cache_mutex; the atomic initialized flag uses acquire/release
// ordering so a fast-path acquire load never observes `true` before the
// method IDs it publishes are visible (the same ordering the ffmpeg
// wrapper carries: the hazard is identical).
std::mutex g_flac_bridge_cache_mutex;
std::atomic<bool> g_flac_bridge_cache_initialized{false};
jclass g_flac_bridge_class_ref = nullptr;  // global ref, never released (process lifetime)
jmethodID g_flac_bridge_read_mid = nullptr;
jmethodID g_flac_bridge_seek_mid = nullptr;
jmethodID g_flac_bridge_tell_mid = nullptr;
jmethodID g_flac_bridge_length_mid = nullptr;
jmethodID g_flac_bridge_eof_mid = nullptr;

/**
 * Obtain a JNIEnv* for the current thread. Mirrors
 * ffmpeg_decoder_wrapper.cpp's GetOrAttachEnv — attaches an otherwise-detached
 * thread (e.g. a native FLAC pump-loop worker) as a daemon named
 * "vox-flac-stream-io". Daemon threads are not detached after the call.
 * Returns nullptr on attach failure (treated as a hard I/O error upstream).
 */
JNIEnv* GetOrAttachFlacEnv(JavaVM* vm) {
    if (vm == nullptr) return nullptr;
    JNIEnv* env = nullptr;
    jint res = vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (res == JNI_OK) return env;
    if (res == JNI_EDETACHED) {
        JavaVMAttachArgs args{};
        args.version = JNI_VERSION_1_6;
        args.name = const_cast<char*>("vox-flac-stream-io");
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
 * Thread-safe via double-checked locking under g_flac_bridge_cache_mutex.
 * Returns true once the cache is populated; false on lookup failure (treated
 * as a hard I/O error by every caller).
 */
bool EnsureFlacBridgeCacheInitialized(JNIEnv* env) {
    if (g_flac_bridge_cache_initialized.load(std::memory_order_acquire)) return true;
    std::lock_guard<std::mutex> lock(g_flac_bridge_cache_mutex);
    if (g_flac_bridge_cache_initialized.load(std::memory_order_relaxed)) return true;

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

    auto resolve = [&](const char* name, const char* sig) -> jmethodID {
        jmethodID mid = env->GetStaticMethodID(global, name, sig);
        if (!mid) env->ExceptionClear();
        return mid;
    };

    // static fun streamHandleRead(handle: Long, buf: ByteArray, offset: Int, len: Int): Int
    jmethodID read_mid = resolve("streamHandleRead", "(J[BII)I");
    // static fun streamHandleSeek(handle: Long, offset: Long, whence: Int): Long
    jmethodID seek_mid = resolve("streamHandleSeek", "(JJI)J");
    // static fun streamHandleTell(handle: Long): Long
    jmethodID tell_mid = resolve("streamHandleTell", "(J)J");
    // static fun streamHandleLength(handle: Long): Long
    jmethodID length_mid = resolve("streamHandleLength", "(J)J");
    // static fun streamHandleEof(handle: Long): Boolean
    jmethodID eof_mid = resolve("streamHandleEof", "(J)Z");

    if (!read_mid || !seek_mid || !tell_mid || !length_mid || !eof_mid) {
        env->DeleteGlobalRef(global);
        return false;
    }

    g_flac_bridge_class_ref = global;
    g_flac_bridge_read_mid = read_mid;
    g_flac_bridge_seek_mid = seek_mid;
    g_flac_bridge_tell_mid = tell_mid;
    g_flac_bridge_length_mid = length_mid;
    g_flac_bridge_eof_mid = eof_mid;
    // Release store: publishes the five writes above to any acquire reader.
    g_flac_bridge_cache_initialized.store(true, std::memory_order_release);
    return true;
}

}  // namespace

struct FlacDecoderWrapper::DecoderState {
    FLAC__StreamDecoder* decoder = nullptr;
    FILE* file = nullptr;

    // Stream-backed instances only (OpenFromStream). Null/0 for FD-backed
    // instances. Native holds only the numeric handle — never a JNI global
    // ref to the Kotlin NetworkInputStream (inverted-callback pattern).
    JavaVM* vm = nullptr;
    jlong stream_handle = 0;

    bool metadata_ready = false;
    bool end_of_stream = false;
    uint64_t delivered_frames = 0;
    std::vector<float> pending_interleaved;
    size_t pending_offset_samples = 0;
    // Integer bypass: raw bytes at source bit depth, little-endian.
    // Only populated when integer_output_enabled is true (set by first
    // ReadFramesInteger call). Prevents memory leak on the float path.
    bool integer_output_enabled = false;
    std::vector<uint8_t> pending_integer_bytes;
    size_t pending_integer_offset_bytes = 0;
    FlacStreamInfo info;
    std::string last_error;
    int metadata_callback_count = 0;
    int last_metadata_type = -1;
    bool streaminfo_seen = false;

    int BytesPerSample() const {
        if (info.bit_depth <= 8) return 1;
        if (info.bit_depth <= 16) return 2;
        if (info.bit_depth <= 24) return 3;
        return 4;
    }

    size_t AvailableFrames() const {
        if (info.channels <= 0) return 0;
        if (pending_interleaved.size() <= pending_offset_samples) return 0;
        const size_t available_samples = pending_interleaved.size() - pending_offset_samples;
        return available_samples / static_cast<size_t>(info.channels);
    }

    size_t AvailableIntegerFrames() const {
        if (info.channels <= 0) return 0;
        const int bps = BytesPerSample();
        const size_t bytes_per_frame = static_cast<size_t>(info.channels) * bps;
        if (bytes_per_frame == 0) return 0;
        if (pending_integer_bytes.size() <= pending_integer_offset_bytes) return 0;
        return (pending_integer_bytes.size() - pending_integer_offset_bytes) / bytes_per_frame;
    }

    void CompactPendingIfNeeded() {
        if (pending_offset_samples == 0) return;
        if (pending_offset_samples >= pending_interleaved.size()) {
            pending_interleaved.clear();
            pending_offset_samples = 0;
            return;
        }

        const bool should_compact =
            pending_offset_samples >= (pending_interleaved.size() / 2) ||
            pending_offset_samples > static_cast<size_t>(262144);
        if (!should_compact) return;

        pending_interleaved.erase(
            pending_interleaved.begin(),
            pending_interleaved.begin() + static_cast<std::ptrdiff_t>(pending_offset_samples)
        );
        pending_offset_samples = 0;
    }

    void CompactPendingIntegerIfNeeded() {
        if (pending_integer_offset_bytes == 0) return;
        if (pending_integer_offset_bytes >= pending_integer_bytes.size()) {
            pending_integer_bytes.clear();
            pending_integer_offset_bytes = 0;
            return;
        }

        const bool should_compact =
            pending_integer_offset_bytes >= (pending_integer_bytes.size() / 2) ||
            pending_integer_offset_bytes > static_cast<size_t>(262144);
        if (!should_compact) return;

        pending_integer_bytes.erase(
            pending_integer_bytes.begin(),
            pending_integer_bytes.begin() + static_cast<std::ptrdiff_t>(pending_integer_offset_bytes)
        );
        pending_integer_offset_bytes = 0;
    }

    // -----------------------------------------------------------------------
    // init_stream callbacks.
    //
    // All five bounce through StreamHandleBridge via the file-scope bridge
    // cache above. `client_data` is `this` DecoderState (shared with
    // WriteCallback/MetadataCallback/ErrorCallback below — libFLAC's
    // init_stream takes exactly ONE client_data pointer for every callback,
    // unlike ffmpeg's AVIO which has a separate opaque per I/O context).
    //
    // No exception may cross the JNI boundary in either direction: Kotlin's
    // StreamHandleBridge methods already catch every Throwable and return a
    // sentinel (I12); these callbacks defensively ExceptionCheck/Clear after
    // every CallStatic*Method as well, in case a JNI-machinery-level
    // exception (not a Kotlin-thrown one) is pending.
    // -----------------------------------------------------------------------

    /**
     * FLAC__StreamDecoderReadCallback.
     *
     * Return contract (per FLAC/stream_decoder.h): the callback must set
     * *bytes to the actual count read (0 on error/EOF) before returning.
     * StreamHandleBridge.streamHandleRead's contract: >=0 bytes read; -1
     * genuine EOF; -2 error. Mapped here: >0 -> CONTINUE; -1 or 0 -> END_OF_STREAM;
     * <-1 (i.e. -2) -> ABORT.
     */
    static FLAC__StreamDecoderReadStatus ReadCallback(
        const FLAC__StreamDecoder*,
        FLAC__byte buffer[],
        size_t* bytes,
        void* client_data
    ) {
        auto* state = static_cast<DecoderState*>(client_data);
        if (state == nullptr || bytes == nullptr) {
            if (bytes != nullptr) *bytes = 0;
            return FLAC__STREAM_DECODER_READ_STATUS_ABORT;
        }

        const size_t requested = *bytes;
        JNIEnv* env = GetOrAttachFlacEnv(state->vm);
        if (env == nullptr || !EnsureFlacBridgeCacheInitialized(env)) {
            *bytes = 0;
            return FLAC__STREAM_DECODER_READ_STATUS_ABORT;
        }

        jbyteArray jbuf = env->NewByteArray(static_cast<jsize>(requested));
        if (jbuf == nullptr) {
            env->ExceptionClear();
            *bytes = 0;
            return FLAC__STREAM_DECODER_READ_STATUS_ABORT;
        }

        jint result = env->CallStaticIntMethod(
            g_flac_bridge_class_ref, g_flac_bridge_read_mid,
            state->stream_handle,
            jbuf,
            static_cast<jint>(0),
            static_cast<jint>(requested)
        );
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            env->DeleteLocalRef(jbuf);
            *bytes = 0;
            return FLAC__STREAM_DECODER_READ_STATUS_ABORT;
        }

        // Bounds clamp (mirrors ffmpeg's http_read): never trust result <=
        // requested by contract alone — GetByteArrayRegion would throw and
        // copy nothing while a stale *bytes fed libFLAC uninitialized memory.
        if (result > static_cast<jint>(requested)) {
            env->DeleteLocalRef(jbuf);
            *bytes = 0;
            return FLAC__STREAM_DECODER_READ_STATUS_ABORT;
        }

        if (result > 0) {
            env->GetByteArrayRegion(jbuf, 0, result, reinterpret_cast<jbyte*>(buffer));
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                env->DeleteLocalRef(jbuf);
                *bytes = 0;
                return FLAC__STREAM_DECODER_READ_STATUS_ABORT;
            }
        }
        env->DeleteLocalRef(jbuf);

        if (result > 0) {
            *bytes = static_cast<size_t>(result);
            return FLAC__STREAM_DECODER_READ_STATUS_CONTINUE;
        }
        *bytes = 0;
        if (result == 0 || result == -1) {
            return FLAC__STREAM_DECODER_READ_STATUS_END_OF_STREAM;
        }
        return FLAC__STREAM_DECODER_READ_STATUS_ABORT;
    }

    /**
     * FLAC__StreamDecoderSeekCallback.
     *
     * libFLAC's absolute_byte_offset IS the absolute-from-start offset —
     * matches streamHandleSeek's whence=0 (SEEK_SET) contract exactly. No
     * offset arithmetic (BD-I3 positional honesty).
     */
    static FLAC__StreamDecoderSeekStatus SeekCallback(
        const FLAC__StreamDecoder*,
        FLAC__uint64 absolute_byte_offset,
        void* client_data
    ) {
        auto* state = static_cast<DecoderState*>(client_data);
        if (state == nullptr) return FLAC__STREAM_DECODER_SEEK_STATUS_ERROR;

        JNIEnv* env = GetOrAttachFlacEnv(state->vm);
        if (env == nullptr || !EnsureFlacBridgeCacheInitialized(env)) {
            return FLAC__STREAM_DECODER_SEEK_STATUS_ERROR;
        }

        jlong result = env->CallStaticLongMethod(
            g_flac_bridge_class_ref, g_flac_bridge_seek_mid,
            state->stream_handle,
            static_cast<jlong>(absolute_byte_offset),
            static_cast<jint>(0)  // whence = SEEK_SET, absolute
        );
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return FLAC__STREAM_DECODER_SEEK_STATUS_ERROR;
        }

        if (result == -1L) return FLAC__STREAM_DECODER_SEEK_STATUS_ERROR;
        return FLAC__STREAM_DECODER_SEEK_STATUS_OK;
    }

    /**
     * FLAC__StreamDecoderTellCallback. Returns the position of the NEXT byte
     * to be read — NetworkInputStream.currentPosition is exactly this value.
     */
    static FLAC__StreamDecoderTellStatus TellCallback(
        const FLAC__StreamDecoder*,
        FLAC__uint64* absolute_byte_offset,
        void* client_data
    ) {
        auto* state = static_cast<DecoderState*>(client_data);
        if (state == nullptr || absolute_byte_offset == nullptr) {
            return FLAC__STREAM_DECODER_TELL_STATUS_ERROR;
        }

        JNIEnv* env = GetOrAttachFlacEnv(state->vm);
        if (env == nullptr || !EnsureFlacBridgeCacheInitialized(env)) {
            return FLAC__STREAM_DECODER_TELL_STATUS_ERROR;
        }

        jlong result = env->CallStaticLongMethod(
            g_flac_bridge_class_ref, g_flac_bridge_tell_mid,
            state->stream_handle
        );
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return FLAC__STREAM_DECODER_TELL_STATUS_ERROR;
        }

        if (result == -1L) return FLAC__STREAM_DECODER_TELL_STATUS_ERROR;
        *absolute_byte_offset = static_cast<FLAC__uint64>(result);
        return FLAC__STREAM_DECODER_TELL_STATUS_OK;
    }

    /**
     * FLAC__StreamDecoderLengthCallback. -1L from Kotlin (unknown length —
     * chunked transfer, or the server omitted Content-Length) maps to
     * UNSUPPORTED, never a guessed value (BD-I3). A JNI-level exception maps
     * to the distinct ERROR status — an exception is a genuine failure, not
     * an honest "don't know."
     */
    static FLAC__StreamDecoderLengthStatus LengthCallback(
        const FLAC__StreamDecoder*,
        FLAC__uint64* stream_length,
        void* client_data
    ) {
        auto* state = static_cast<DecoderState*>(client_data);
        if (state == nullptr || stream_length == nullptr) {
            return FLAC__STREAM_DECODER_LENGTH_STATUS_ERROR;
        }

        JNIEnv* env = GetOrAttachFlacEnv(state->vm);
        if (env == nullptr || !EnsureFlacBridgeCacheInitialized(env)) {
            return FLAC__STREAM_DECODER_LENGTH_STATUS_ERROR;
        }

        jlong result = env->CallStaticLongMethod(
            g_flac_bridge_class_ref, g_flac_bridge_length_mid,
            state->stream_handle
        );
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return FLAC__STREAM_DECODER_LENGTH_STATUS_ERROR;
        }

        if (result == -1L) return FLAC__STREAM_DECODER_LENGTH_STATUS_UNSUPPORTED;
        *stream_length = static_cast<FLAC__uint64>(result);
        return FLAC__STREAM_DECODER_LENGTH_STATUS_OK;
    }

    /**
     * FLAC__StreamDecoderEofCallback.
     *
     * **EOF authority: the read
     * callback is authoritative, this callback is never the sole EOF path.**
     * libFLAC's read_callback_ (stream_decoder.c) checks THIS callback
     * BEFORE attempting a read — a `true` here short-circuits straight to
     * END_OF_STREAM without even calling the read callback. A false-positive
     * here would therefore truncate audio, not just report it late. This
     * callback therefore returns conservatively: it never fabricates a
     * positive. On any defensive-error path (null state, JNI attach failure,
     * or a pending exception at the JNI-machinery level — Kotlin's own
     * streamHandleEof already catches every Throwable per I12), this returns
     * `false`, deferring to the read callback's own -1/END_OF_STREAM sentinel.
     * A genuinely successful round trip into StreamHandleBridge.streamHandleEof
     * can still return `true` — but that method's own contract
     * (`StreamHandleBridge.streamHandleEof`'s KDoc) is now read-driven, not
     * size-driven, per NetworkInputStream.atEndOfStream: a future maintainer
     * must not read a `true` from this native shim as positional proof
     * independent of that Kotlin-side deferral contract — trace both before
     * changing either side.
     */
    static FLAC__bool EofCallback(
        const FLAC__StreamDecoder*,
        void* client_data
    ) {
        auto* state = static_cast<DecoderState*>(client_data);
        if (state == nullptr) return static_cast<FLAC__bool>(false);

        JNIEnv* env = GetOrAttachFlacEnv(state->vm);
        if (env == nullptr || !EnsureFlacBridgeCacheInitialized(env)) {
            return static_cast<FLAC__bool>(false);
        }

        jboolean result = env->CallStaticBooleanMethod(
            g_flac_bridge_class_ref, g_flac_bridge_eof_mid,
            state->stream_handle
        );
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return static_cast<FLAC__bool>(false);
        }

        return static_cast<FLAC__bool>(result == JNI_TRUE);
    }

    static FLAC__StreamDecoderWriteStatus WriteCallback(
        const FLAC__StreamDecoder*,
        const FLAC__Frame* frame,
        const FLAC__int32* const buffer[],
        void* client_data
    ) {
        auto* state = static_cast<DecoderState*>(client_data);
        if (state == nullptr || frame == nullptr || buffer == nullptr) {
            return FLAC__STREAM_DECODER_WRITE_STATUS_ABORT;
        }

        const unsigned channels = frame->header.channels;
        const unsigned block_size = frame->header.blocksize;
        if (channels == 0 || block_size == 0) {
            return FLAC__STREAM_DECODER_WRITE_STATUS_CONTINUE;
        }

        unsigned bits_per_sample = frame->header.bits_per_sample;
        if (bits_per_sample == 0) {
            bits_per_sample = static_cast<unsigned>(std::max(1, state->info.bit_depth));
        }

        if (state->info.sample_rate_hz <= 0) {
            state->info.sample_rate_hz = static_cast<int>(frame->header.sample_rate);
        }
        if (state->info.channels <= 0) {
            state->info.channels = static_cast<int>(channels);
        }
        if (state->info.bit_depth <= 0) {
            state->info.bit_depth = static_cast<int>(bits_per_sample);
        }

        const double scale = ScaleForBits(bits_per_sample);
        const size_t old_size = state->pending_interleaved.size();
        const size_t frame_samples = static_cast<size_t>(block_size) * static_cast<size_t>(channels);
        state->pending_interleaved.resize(old_size + frame_samples);

        // Integer bypass: determine bytes per sample for raw storage
        const int bytes_per_sample = (bits_per_sample <= 8) ? 1 :
                                     (bits_per_sample <= 16) ? 2 :
                                     (bits_per_sample <= 24) ? 3 : 4;
        // Only allocate and populate integer bytes when enabled
        // (first ReadFramesInteger call sets the flag). Prevents
        // unbounded memory growth when only the float path is used.
        size_t old_byte_size = 0;
        if (state->integer_output_enabled) {
            old_byte_size = state->pending_integer_bytes.size();
            const size_t new_bytes = frame_samples * bytes_per_sample;
            state->pending_integer_bytes.resize(old_byte_size + new_bytes);
        }

        for (unsigned frame_index = 0; frame_index < block_size; frame_index++) {
            for (unsigned channel = 0; channel < channels; channel++) {
                const int32_t sample = static_cast<int32_t>(buffer[channel][frame_index]);

                // Float path (existing)
                const float normalized = ClampUnit(static_cast<float>(static_cast<double>(sample) / scale));
                const size_t write_index = old_size +
                    (static_cast<size_t>(frame_index) * static_cast<size_t>(channels)) +
                    static_cast<size_t>(channel);
                state->pending_interleaved[write_index] = normalized;

                // Integer bypass path: pack raw sample as little-endian bytes.
                // libFLAC delivers int32_t sign-extended to 32 bits regardless
                // of source bit depth. We pack only the relevant bytes.
                if (state->integer_output_enabled) {
                    const size_t byte_index = old_byte_size +
                        ((static_cast<size_t>(frame_index) * static_cast<size_t>(channels)) +
                         static_cast<size_t>(channel)) * bytes_per_sample;
                    state->pending_integer_bytes[byte_index] = static_cast<uint8_t>(sample & 0xFF);
                    if (bytes_per_sample >= 2) {
                        state->pending_integer_bytes[byte_index + 1] = static_cast<uint8_t>((sample >> 8) & 0xFF);
                    }
                    if (bytes_per_sample >= 3) {
                        state->pending_integer_bytes[byte_index + 2] = static_cast<uint8_t>((sample >> 16) & 0xFF);
                    }
                    if (bytes_per_sample >= 4) {
                        state->pending_integer_bytes[byte_index + 3] = static_cast<uint8_t>((sample >> 24) & 0xFF);
                    }
                }
            }
        }

        return FLAC__STREAM_DECODER_WRITE_STATUS_CONTINUE;
    }

    static void MetadataCallback(
        const FLAC__StreamDecoder*,
        const FLAC__StreamMetadata* metadata,
        void* client_data
    ) {
        auto* state = static_cast<DecoderState*>(client_data);
        if (state == nullptr || metadata == nullptr) return;

        state->metadata_callback_count += 1;
        state->last_metadata_type = static_cast<int>(metadata->type);

        if (metadata->type == FLAC__METADATA_TYPE_STREAMINFO) {
            const auto& stream = metadata->data.stream_info;
            state->info.container_format = "FLAC";
            state->info.codec_name = "FLAC/libFLAC";
            state->info.sample_rate_hz = static_cast<int>(stream.sample_rate);
            state->info.channels = static_cast<int>(stream.channels);
            state->info.bit_depth = static_cast<int>(stream.bits_per_sample);
            state->info.total_samples = static_cast<int64_t>(stream.total_samples);
            state->metadata_ready = true;
            state->streaminfo_seen = true;
        } else if (metadata->type == FLAC__METADATA_TYPE_VORBIS_COMMENT) {
            // Extract ReplayGain tags.
            // Vorbis I spec §5.2.1: tag keys are case-insensitive. Use strcasecmp.
            const auto& vc = metadata->data.vorbis_comment;
            for (FLAC__uint32 i = 0; i < vc.num_comments; ++i) {
                const char* entry = reinterpret_cast<const char*>(vc.comments[i].entry);
                if (entry == nullptr) continue;
                std::string key, value;
                if (!SplitVorbisComment(entry, &key, &value)) continue;
                if (strcasecmp(key.c_str(), rg::kReplayGainTrackGainKey) == 0) {
                    state->info.rg_track_gain_db = rg::ParseGainDb(value);
                } else if (strcasecmp(key.c_str(), rg::kReplayGainAlbumGainKey) == 0) {
                    state->info.rg_album_gain_db = rg::ParseGainDb(value);
                } else if (strcasecmp(key.c_str(), rg::kReplayGainTrackPeakKey) == 0) {
                    state->info.rg_track_peak_linear = rg::ParsePeakLinear(value);
                } else if (strcasecmp(key.c_str(), rg::kReplayGainAlbumPeakKey) == 0) {
                    state->info.rg_album_peak_linear = rg::ParsePeakLinear(value);
                } else if (strcasecmp(key.c_str(), "TITLE") == 0) {
                    // Tags.
                    state->info.title = value;
                } else if (strcasecmp(key.c_str(), "ARTIST") == 0) {
                    state->info.artist = value;
                } else if (strcasecmp(key.c_str(), "ALBUM") == 0) {
                    state->info.album = value;
                } else if (strcasecmp(key.c_str(), "DATE") == 0) {
                    // Defensive year parse: strip first 4 chars for ISO-8601-style
                    // values, skip if too short or zero.
                    if (value.size() >= 4) {
                        const std::string year_str = value.substr(0, 4);
                        const int y = std::atoi(year_str.c_str());
                        if (y != 0) {
                            state->info.year_present = true;
                            state->info.year_value = y;
                        }
                    }
                }
            }
        }
    }

    static void ErrorCallback(
        const FLAC__StreamDecoder*,
        FLAC__StreamDecoderErrorStatus status,
        void* client_data
    ) {
        auto* state = static_cast<DecoderState*>(client_data);
        if (state == nullptr) return;
        state->last_error = DecoderErrorToString(status);
    }
};

FlacDecoderWrapper::FlacDecoderWrapper() : state_(new DecoderState()) {}

FlacDecoderWrapper::~FlacDecoderWrapper() {
    Close();
    delete state_;
    state_ = nullptr;
}

bool FlacDecoderWrapper::OpenFromFd(int detached_fd, std::string* error_out) {
    if (state_ == nullptr) {
        SetError("flac_decoder_state_missing");
        if (error_out != nullptr) *error_out = last_error_;
        return false;
    }

    Close();

    if (detached_fd < 0) {
        SetError("flac_fd_invalid");
        if (error_out != nullptr) *error_out = last_error_;
        return false;
    }

    const int duplicated_fd = dup(detached_fd);
    close(detached_fd);
    if (duplicated_fd < 0) {
        SetError(WithErrnoDetail("flac_fd_dup_failed"));
        if (error_out != nullptr) *error_out = last_error_;
        return false;
    }

    if (lseek(duplicated_fd, 0, SEEK_SET) < 0) {
        close(duplicated_fd);
        SetError(WithErrnoDetail("flac_fd_seek_start_failed"));
        if (error_out != nullptr) *error_out = last_error_;
        return false;
    }

    state_->file = fdopen(duplicated_fd, "rb");
    if (state_->file == nullptr) {
        close(duplicated_fd);
        SetError(WithErrnoDetail("flac_fdopen_failed"));
        if (error_out != nullptr) *error_out = last_error_;
        return false;
    }

    auto reset_decoder_only = [&]() {
        if (state_->decoder != nullptr) {
            FLAC__stream_decoder_finish(state_->decoder);
            // libFLAC's finish() closed state_->file; any retry path must re-fdopen
            // before init_FILE (stream_decoder.c:500 asserts file != null).
            state_->file = nullptr;
            FLAC__stream_decoder_delete(state_->decoder);
            state_->decoder = nullptr;
        }
        state_->pending_interleaved.clear();
        state_->pending_offset_samples = 0;
        state_->pending_integer_bytes.clear();
        state_->pending_integer_offset_bytes = 0;
        state_->metadata_ready = false;
        state_->end_of_stream = false;
        state_->delivered_frames = 0;
        state_->info = FlacStreamInfo();
        state_->last_error.clear();
        state_->metadata_callback_count = 0;
        state_->last_metadata_type = -1;
        state_->streaminfo_seen = false;
    };

    auto try_open_mode = [&](std::string* error_capture) -> bool {
        reset_decoder_only();
        state_->decoder = FLAC__stream_decoder_new();
        if (state_->decoder == nullptr) {
            if (error_capture != nullptr) *error_capture = "flac_decoder_create_failed";
            return false;
        }

        FLAC__stream_decoder_set_md5_checking(state_->decoder, false);
        FLAC__stream_decoder_set_metadata_respond_all(state_->decoder);

        const FLAC__StreamDecoderInitStatus init_status = FLAC__stream_decoder_init_FILE(
            state_->decoder,
            state_->file,
            &DecoderState::WriteCallback,
            &DecoderState::MetadataCallback,
            &DecoderState::ErrorCallback,
            state_
        );

        if (init_status != FLAC__STREAM_DECODER_INIT_STATUS_OK) {
            if (error_capture != nullptr) {
                *error_capture = BuildOpenError(
                    state_,
                    "flac_init_failed_" + std::to_string(static_cast<int>(init_status))
                );
            }
            return false;
        }

        // Shared post-init tail (BD-I5): identical to what ran inline here
        // before the factoring — moved
        // verbatim into FinishDecoderInit so OpenFromStream's init_stream
        // path runs the exact same metadata-read/fallback/validation
        // sequence. See FinishDecoderInit's KDoc for the moved logic.
        return FinishDecoderInit(state_, error_capture);
    };

    std::string open_error;
    if (!try_open_mode(&open_error)) {
        SetError(open_error);
        Close();
        if (error_out != nullptr) *error_out = last_error_;
        return false;
    }

    state_->end_of_stream = false;
    state_->delivered_frames = 0;
    state_->pending_interleaved.clear();
    state_->pending_offset_samples = 0;
    state_->pending_integer_bytes.clear();
    state_->pending_integer_offset_bytes = 0;
    state_->last_error.clear();

    stream_info_ = state_->info;
    last_error_.clear();
    if (error_out != nullptr) error_out->clear();
    return true;
}

// --- BuildOpenError / FinishDecoderInit — shared by OpenFromFd and OpenFromStream ---
// Factored verbatim out of OpenFromFd's
// former `build_open_error` lambda and the tail of its `try_open_mode` lambda —
// no logic changed, only relocated to a private static member so OpenFromStream
// can share it. BD-I5: OpenFromFd's observable behavior is unchanged (same
// calls, same order, same fields read/written) — see the "Shared post-init
// tail" comment at OpenFromFd's `try_open_mode` call site.

std::string FlacDecoderWrapper::BuildOpenError(DecoderState* state, const std::string& base) {
    std::string detail = base;
    detail += ":cb=" + std::to_string(state->metadata_callback_count);
    detail += ":last_meta=" + MetadataTypeToString(state->last_metadata_type);
    detail += ":streaminfo=" + std::string(state->streaminfo_seen ? "1" : "0");
    if (state->decoder != nullptr) {
        const auto decode_state = FLAC__stream_decoder_get_state(state->decoder);
        detail += ":state=" + DecoderStateToString(decode_state);
    } else {
        detail += ":state=uninitialized";
    }
    if (!state->last_error.empty()) {
        detail += ":decode_error=" + state->last_error;
    }
    return detail;
}

bool FlacDecoderWrapper::FinishDecoderInit(DecoderState* state, std::string* error_capture) {
    if (!FLAC__stream_decoder_process_until_end_of_metadata(state->decoder)) {
        if (error_capture != nullptr) {
            *error_capture = BuildOpenError(state, "flac_metadata_read_failed");
        }
        return false;
    }

    // MetadataCallback already set state->info
    // from STREAMINFO during process_until_end_of_metadata. Do NOT re-read the libFLAC
    // getters here — protected_->{sample_rate,channels,bits_per_sample} are assigned
    // only during frame-header parsing (stream_decoder.c:2601-2606), so the getters
    // return 0 after a metadata-only parse. Reading them clobbered the correct STREAMINFO
    // values and tripped the guard below on EVERY file, forcing a spurious process_single
    // that decoded frame 0 into pending_interleaved only to have it discarded at open's
    // end (~100ms head-clip on every track). The value-guard now fires ONLY for a truly
    // absent/corrupt STREAMINFO, where the frame-decode fallback is genuinely needed.
    if (state->info.sample_rate_hz <= 0 || state->info.channels <= 0 || state->info.bit_depth <= 0) {
        // Some streams surface usable header values only after first frame decode.
        FLAC__stream_decoder_process_single(state->decoder);
        state->info.sample_rate_hz = static_cast<int>(FLAC__stream_decoder_get_sample_rate(state->decoder));
        state->info.channels = static_cast<int>(FLAC__stream_decoder_get_channels(state->decoder));
        state->info.bit_depth = static_cast<int>(FLAC__stream_decoder_get_bits_per_sample(state->decoder));
        state->info.total_samples = static_cast<int64_t>(FLAC__stream_decoder_get_total_samples(state->decoder));
    }

    if (state->info.container_format.empty()) {
        state->info.container_format = "FLAC";
    }
    if (state->info.codec_name.empty()) {
        state->info.codec_name = "FLAC/libFLAC";
    }
    if (state->info.sample_rate_hz <= 0 || state->info.channels <= 0 || state->info.bit_depth <= 0) {
        if (error_capture != nullptr) {
            *error_capture = BuildOpenError(state, "flac_streaminfo_missing");
        }
        return false;
    }

    return true;
}

// --- OpenFromStream ---

bool FlacDecoderWrapper::OpenFromStream(JNIEnv* env, int64_t streamHandle, std::string* error_out) {
    if (state_ == nullptr) {
        SetError("flac_decoder_state_missing");
        if (error_out != nullptr) *error_out = last_error_;
        return false;
    }

    Close();

    if (env == nullptr || streamHandle == 0) {
        SetError("flac_stream_invalid_args");
        if (error_out != nullptr) *error_out = last_error_;
        return false;
    }

    // Pre-populate the bridge method-ID cache while a clean JNIEnv* is in
    // hand. The init_stream callbacks (called from whatever thread runs the
    // decode pump loop) reuse the cached IDs via GetOrAttachFlacEnv.
    if (!EnsureFlacBridgeCacheInitialized(env)) {
        SetError("flac_stream_bridge_init_failed");
        if (error_out != nullptr) *error_out = last_error_;
        return false;
    }

    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK || vm == nullptr) {
        SetError("flac_stream_get_jvm_failed");
        if (error_out != nullptr) *error_out = last_error_;
        return false;
    }

    // state_->file stays null — this is a stream-backed instance, no FILE*
    // and no FD ownership. Native holds only the numeric handle.
    state_->vm = vm;
    state_->stream_handle = static_cast<jlong>(streamHandle);

    state_->decoder = FLAC__stream_decoder_new();
    if (state_->decoder == nullptr) {
        SetError("flac_decoder_create_failed");
        Close();
        if (error_out != nullptr) *error_out = last_error_;
        return false;
    }

    // set_md5_checking stays false — MD5 verified-bits attestation is
    // deferred; identical to OpenFromFd.
    FLAC__stream_decoder_set_md5_checking(state_->decoder, false);
    FLAC__stream_decoder_set_metadata_respond_all(state_->decoder);

    const FLAC__StreamDecoderInitStatus init_status = FLAC__stream_decoder_init_stream(
        state_->decoder,
        &DecoderState::ReadCallback,
        &DecoderState::SeekCallback,
        &DecoderState::TellCallback,
        &DecoderState::LengthCallback,
        &DecoderState::EofCallback,
        &DecoderState::WriteCallback,
        &DecoderState::MetadataCallback,
        &DecoderState::ErrorCallback,
        state_
    );

    if (init_status != FLAC__STREAM_DECODER_INIT_STATUS_OK) {
        SetError(BuildOpenError(
            state_,
            "flac_stream_init_failed_" + std::to_string(static_cast<int>(init_status))
        ));
        Close();
        if (error_out != nullptr) *error_out = last_error_;
        return false;
    }

    // Shared post-init tail — byte-for-byte the same sequence OpenFromFd runs
    // after a successful init_FILE (BD-I2: no divergence in how STREAMINFO,
    // container/codec defaults, or the frame-decode fallback are computed).
    std::string open_error;
    if (!FinishDecoderInit(state_, &open_error)) {
        SetError(open_error);
        Close();
        if (error_out != nullptr) *error_out = last_error_;
        return false;
    }

    state_->end_of_stream = false;
    state_->delivered_frames = 0;
    state_->pending_interleaved.clear();
    state_->pending_offset_samples = 0;
    state_->pending_integer_bytes.clear();
    state_->pending_integer_offset_bytes = 0;
    state_->last_error.clear();

    stream_info_ = state_->info;
    last_error_.clear();
    if (error_out != nullptr) error_out->clear();
    return true;
}

bool FlacDecoderWrapper::ReadFrames(size_t max_frames, FlacDecodeChunk* chunk_out, std::string* error_out) {
    if (state_ == nullptr || state_->decoder == nullptr || chunk_out == nullptr) {
        SetError("flac_decoder_not_open");
        if (error_out != nullptr) *error_out = last_error_;
        return false;
    }

    const size_t target_frames = max_frames > 0 ? max_frames : kDefaultReadChunkFrames;
    while (state_->AvailableFrames() < target_frames && !state_->end_of_stream) {
        if (!FLAC__stream_decoder_process_single(state_->decoder)) {
            const auto decode_state = FLAC__stream_decoder_get_state(state_->decoder);
            SetError("flac_process_failed_" + DecoderStateToString(decode_state));
            if (error_out != nullptr) *error_out = last_error_;
            return false;
        }

        const auto decode_state = FLAC__stream_decoder_get_state(state_->decoder);
        if (decode_state == FLAC__STREAM_DECODER_END_OF_STREAM) {
            state_->end_of_stream = true;
            break;
        }

        if (decode_state == FLAC__STREAM_DECODER_ABORTED ||
            decode_state == FLAC__STREAM_DECODER_MEMORY_ALLOCATION_ERROR ||
            decode_state == FLAC__STREAM_DECODER_OGG_ERROR) {
            SetError("flac_decode_state_" + DecoderStateToString(decode_state));
            if (error_out != nullptr) *error_out = last_error_;
            return false;
        }
    }

    const size_t available_frames = state_->AvailableFrames();
    const size_t frames_to_copy = std::min(available_frames, target_frames);
    const size_t channels = static_cast<size_t>(std::max(1, state_->info.channels));
    const uint64_t chunk_start_frame = state_->delivered_frames;

    chunk_out->pcm_float_interleaved.clear();
    chunk_out->pcm_float_interleaved.reserve(frames_to_copy * channels);

    if (frames_to_copy > 0) {
        const size_t sample_count = frames_to_copy * channels;
        const size_t begin = state_->pending_offset_samples;
        const size_t end = begin + sample_count;
        chunk_out->pcm_float_interleaved.insert(
            chunk_out->pcm_float_interleaved.end(),
            state_->pending_interleaved.begin() + static_cast<std::ptrdiff_t>(begin),
            state_->pending_interleaved.begin() + static_cast<std::ptrdiff_t>(end)
        );
        state_->pending_offset_samples = end;
        state_->delivered_frames += static_cast<uint64_t>(frames_to_copy);
        state_->CompactPendingIfNeeded();
    }

    chunk_out->frame_count = static_cast<int>(frames_to_copy);
    chunk_out->sample_rate_hz = state_->info.sample_rate_hz;
    chunk_out->channels = state_->info.channels;
    chunk_out->bit_depth = state_->info.bit_depth;

    const int64_t sample_rate = static_cast<int64_t>(std::max(1, state_->info.sample_rate_hz));
    chunk_out->presentation_time_us = static_cast<int64_t>((chunk_start_frame * 1000000ULL) / static_cast<uint64_t>(sample_rate));

    const bool no_more_samples = state_->AvailableFrames() == 0;
    chunk_out->end_of_stream = state_->end_of_stream && no_more_samples;

    if (error_out != nullptr) error_out->clear();
    return true;
}

bool FlacDecoderWrapper::ReadFramesInteger(size_t max_frames, FlacIntegerDecodeChunk* chunk_out, std::string* error_out) {
    if (state_ == nullptr || state_->decoder == nullptr || chunk_out == nullptr) {
        SetError("flac_decoder_not_open");
        if (error_out != nullptr) *error_out = last_error_;
        return false;
    }

    // Enable integer output on first call. The WriteCallback only populates
    // pending_integer_bytes when this flag is set, preventing memory leak
    // when only the float path is used.
    state_->integer_output_enabled = true;

    // Pump the decoder — same as ReadFrames. The WriteCallback populates
    // both pending_interleaved (float) and pending_integer_bytes (raw).
    const size_t target_frames = max_frames > 0 ? max_frames : kDefaultReadChunkFrames;
    while (state_->AvailableIntegerFrames() < target_frames && !state_->end_of_stream) {
        if (!FLAC__stream_decoder_process_single(state_->decoder)) {
            const auto decode_state = FLAC__stream_decoder_get_state(state_->decoder);
            SetError("flac_process_failed_" + DecoderStateToString(decode_state));
            if (error_out != nullptr) *error_out = last_error_;
            return false;
        }

        const auto decode_state = FLAC__stream_decoder_get_state(state_->decoder);
        if (decode_state == FLAC__STREAM_DECODER_END_OF_STREAM) {
            state_->end_of_stream = true;
            break;
        }

        if (decode_state == FLAC__STREAM_DECODER_ABORTED ||
            decode_state == FLAC__STREAM_DECODER_MEMORY_ALLOCATION_ERROR ||
            decode_state == FLAC__STREAM_DECODER_OGG_ERROR) {
            SetError("flac_decode_state_" + DecoderStateToString(decode_state));
            if (error_out != nullptr) *error_out = last_error_;
            return false;
        }
    }

    const int bps = state_->BytesPerSample();
    const size_t channels = static_cast<size_t>(std::max(1, state_->info.channels));
    const size_t bytes_per_frame = channels * bps;
    const size_t available_frames = state_->AvailableIntegerFrames();
    const size_t frames_to_copy = std::min(available_frames, target_frames);
    const uint64_t chunk_start_frame = state_->delivered_frames;

    chunk_out->pcm_bytes.clear();

    if (frames_to_copy > 0) {
        const size_t byte_count = frames_to_copy * bytes_per_frame;
        const size_t begin = state_->pending_integer_offset_bytes;
        const size_t end = begin + byte_count;
        chunk_out->pcm_bytes.insert(
            chunk_out->pcm_bytes.end(),
            state_->pending_integer_bytes.begin() + static_cast<std::ptrdiff_t>(begin),
            state_->pending_integer_bytes.begin() + static_cast<std::ptrdiff_t>(end)
        );
        state_->pending_integer_offset_bytes = end;
        // Also advance the float pending offset to keep them in sync
        const size_t sample_count = frames_to_copy * channels;
        state_->pending_offset_samples += sample_count;
        state_->delivered_frames += static_cast<uint64_t>(frames_to_copy);
        state_->CompactPendingIfNeeded();
        state_->CompactPendingIntegerIfNeeded();
    }

    chunk_out->frame_count = static_cast<int>(frames_to_copy);
    chunk_out->sample_rate_hz = state_->info.sample_rate_hz;
    chunk_out->channels = state_->info.channels;
    chunk_out->bit_depth = state_->info.bit_depth;
    chunk_out->bytes_per_sample = bps;

    const int64_t sample_rate = static_cast<int64_t>(std::max(1, state_->info.sample_rate_hz));
    chunk_out->presentation_time_us = static_cast<int64_t>((chunk_start_frame * 1000000ULL) / static_cast<uint64_t>(sample_rate));

    const bool no_more_frames = state_->AvailableIntegerFrames() == 0;
    chunk_out->end_of_stream = state_->end_of_stream && no_more_frames;

    if (error_out != nullptr) error_out->clear();
    return true;
}

bool FlacDecoderWrapper::SeekToUs(int64_t position_us, std::string* error_out) {
    if (state_ == nullptr || state_->decoder == nullptr) {
        SetError("flac_decoder_not_open");
        if (error_out != nullptr) *error_out = last_error_;
        return false;
    }

    const uint64_t clamped_us = static_cast<uint64_t>(std::max<int64_t>(0, position_us));
    const uint64_t sample_rate = static_cast<uint64_t>(std::max(1, state_->info.sample_rate_hz));
    uint64_t target_sample = (clamped_us * sample_rate) / 1000000ULL;

    if (state_->info.total_samples > 0) {
        const uint64_t total_samples = static_cast<uint64_t>(state_->info.total_samples);
        if (target_sample >= total_samples) {
            target_sample = total_samples > 0 ? total_samples - 1 : 0;
        }
    }

    // Wound (2) fix: clear the pending leftover buffers BEFORE seeking, not
    // after. WriteCallback APPENDS (see ~:264-266) and libFLAC trims the
    // landing frame to start exactly at target_sample before WriteCallback
    // fires (vendored stream_decoder.c:3578-3618) — so the buffer must be
    // empty when the seek runs. That way the landing frame lands at index 0,
    // offset stays 0, and no trim arithmetic is needed downstream.
    state_->pending_interleaved.clear();
    state_->pending_offset_samples = 0;
    state_->pending_integer_bytes.clear();
    state_->pending_integer_offset_bytes = 0;

    if (!FLAC__stream_decoder_seek_absolute(state_->decoder, target_sample)) {
        const auto decode_state = FLAC__stream_decoder_get_state(state_->decoder);
        SetError("flac_seek_failed_" + DecoderStateToString(decode_state));
        if (error_out != nullptr) *error_out = last_error_;
        // A failed seek leaves the decoder in terminal SEEK_ERROR, which would
        // wedge every subsequent process_single. Flush it back to
        // SEARCH_FOR_FRAME_SYNC so the decoder is in a known-good state for the
        // next read — NOT a promise that more audio exists. The next read then
        // resolves to exactly one of two lawful outcomes:
        //   (a) the flushed decoder re-syncs to the nearest valid frame and
        //       delivers real audio from wherever that lands, OR
        //   (b) there is no recoverable frame (e.g. a truncated/destroyed
        //       region) and it reaches natural EOS.
        // On the forge's real hardware, a scrub into a genuinely missing region
        // takes branch (b): a clean, lawful EOS — the track ends, it does NOT
        // keep playing. Both branches are correct; what this guarantees is only
        // that it never wedges the decoder — the current read may still attempt
        // branch (a). It does NOT promise the track survives: on branch (b) the
        // pacing loop breaks on the exhausted read and the queue advances.
        // (Earlier comments here claimed the track "keeps playing" as the sole
        // outcome — that was false and has been retracted; clean-EOS is the
        // lawful contract, charter.D3.)
        //
        // delivered_frames is left untouched. NOTE: delivered_frames is NOT
        // re-anchored to the actual resync point — it stays at its pre-seek
        // value and drifts by the miss distance for the rest of the session. That is
        // acceptable only because nothing downstream currently consumes it as a
        // position (it is a running counter, not read for gapless/chapter/EOS). Do
        // NOT start trusting it as ground truth without re-anchoring here first.
        //
        // end_of_stream IS cleared here (unlike delivered_frames) because
        // ReadFrames' pump loop is gated on `!state_->end_of_stream` — if a
        // scrub is issued while already at EOF and the seek then fails, leaving
        // the flag set would suppress the very re-sync the flush below enables
        // (branch a). Clearing it lets branch (b) re-latch EOS honestly on the
        // next empty read instead of lying about it now.
        state_->end_of_stream = false;
        FLAC__stream_decoder_flush(state_->decoder);
        return false;
    }

    // Seek succeeded: the landing frame is retained (trimmed to start exactly
    // at target_sample), the pending buffers were cleared above, so offset 0
    // is truthful.
    state_->end_of_stream = false;
    state_->delivered_frames = target_sample;

    if (error_out != nullptr) error_out->clear();
    return true;
}

void FlacDecoderWrapper::Close() {
    if (state_ == nullptr) return;

    if (state_->decoder != nullptr) {
        FLAC__stream_decoder_finish(state_->decoder);  // closes FILE* per libFLAC contract
        FLAC__stream_decoder_delete(state_->decoder);
        state_->decoder = nullptr;
        state_->file = nullptr;  // libFLAC closed it; clear our pointer
    } else if (state_->file != nullptr) {
        // decoder_new() failed before init_FILE; libFLAC never received the FILE*
        fclose(state_->file);
        state_->file = nullptr;
    }

    state_->pending_interleaved.clear();
    state_->pending_offset_samples = 0;
    state_->pending_integer_bytes.clear();
    state_->pending_integer_offset_bytes = 0;
    state_->integer_output_enabled = false;
    state_->metadata_ready = false;
    state_->end_of_stream = false;
    state_->delivered_frames = 0;
    state_->info = FlacStreamInfo();
    state_->metadata_callback_count = 0;
    state_->last_metadata_type = -1;
    state_->streaminfo_seen = false;

    // Stream-backed fields. Native
    // never owned the JavaVM* or the handle — clearing them is defensive
    // hygiene against a stale pointer/handle surviving into a subsequent
    // OpenFromFd/OpenFromStream on the same instance. No resource to free:
    // JavaVM* is process-global (not owned), and the handle is a plain
    // number (StreamHandleRegistry owns the mapped object; unregistering it
    // is the Kotlin caller's responsibility after native Close() completes,
    // matching the ffmpeg wrapper's stream-teardown contract).
    state_->vm = nullptr;
    state_->stream_handle = 0;

    stream_info_ = FlacStreamInfo();
}

const FlacStreamInfo& FlacDecoderWrapper::SourceInfo() const {
    return stream_info_;
}

const std::string& FlacDecoderWrapper::LastError() const {
    return last_error_;
}

void FlacDecoderWrapper::SetError(const std::string& error) {
    if (state_ != nullptr) {
        state_->last_error = error;
    }
    last_error_ = error;
}

}  // namespace voxmachina::flac



