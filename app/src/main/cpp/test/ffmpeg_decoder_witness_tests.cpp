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
 * On-device gtest of FfmpegDecoderWrapper.
 *
 * Drives the production wrapper directly (no JNI, no JVM) on real files pushed to the device, beside
 * FFmpeg's own decode of the same files through the plain libavformat/libavcodec API. Proves:
 *   - a stream whose decoded frames change shape part-way ends at the change, through both reads,
 *     with the per-handle reason; the frames before the change equal FFmpeg's; on the AC-3 and MP3
 *     fixtures a seek back before the change replays to it and a seek past it ends at once (the
 *     chained Ogg files record their seek back; see ShapeChangeEndsTheStreamThere);
 *   - every DTS-HD Master Audio vector decodes to its end with the frame check active, from the start
 *     and after a mid-file seek, its samples equal to the bench FFmpeg's (manifest), profile read;
 *   - each HE-AAC v2 file opens with the channel count of its frames;
 *   - every fixture that plays to its end at base still does, from the start and after a seek;
 *   - the AC-3 / E-AC-3 option table is consumed by the decoder;
 *   - a stream with no decodable frame fails the open.
 * TrueHD and MLP whole:
 *   - FFmpeg's TrueHD and MLP vectors ("fate_*") equal FATE's md5s through the integer lane (the 5.1
 *     stream opens stereo and equals FATE's "-downmix FL+FR" reference; the mono stream opens mono;
 *     atmos.thd opens stereo and equals the bench FFmpeg; the MLP stream equals its s16le md5), each
 *     from the start and after a mid-file seek;
 *   - the forged vectors ("g3_*", their encoder input "g3src_*.wav") decode to the encoder's input bit
 *     for bit (a 5.1 TrueHD's stereo presentation is the input's front pair), a one-substream 5.1 MLP
 *     opens 5.1, the count equals the true sample count within one access unit (also on "g3cut_*",
 *     cut mid-stream; and at most one unit over, never under, on a raw TrueHD truncated mid-unit), a
 *     seek before the first read and past the end behave, and a TrueHD stream with no decodable frame
 *     ("nodecode_truehd_*") fails the open;
 *   - a record of each fixture's stated total and estimation method against the frames delivered.
 * The DTS-HD count: a raw DTS-HD MA stream ("master_audio_*", "rawdts_*": the XLL vectors stripped to
 *   raw, also eight times whole) opens with no length and counts to exactly its decoded frames at its decoded rate
 *   (96 and 192 kHz over a 48 kHz core too), also on frame-accurate cuts and in the "xll_*.dtshd" containers; a
 *   DTS-HD MA in Matroska with no Segment Duration ("mkadts_*") opens with no length and is NOT counted; a core-only
 *   DTS states its length; AC-3, E-AC-3 and AAC are still refused by the count.
 *
 * Cross-compile and run on a device (emulator-5554):
 *   cmake -S app/src/main/cpp -B <dir> -G Ninja -DCMAKE_TOOLCHAIN_FILE=<ndk>/build/cmake/android.toolchain.cmake
 *         -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 -DANDROID_STL=c++_static
 *         -DFFMPEG_DECODER_WITNESS_TESTS=ON -DCMAKE_BUILD_TYPE=Debug -DCMAKE_CXX_STANDARD=20
 *         -DFETCHCONTENT_SOURCE_DIR_GOOGLETEST=<googletest-1.14.0>
 *   cmake --build <dir> --target ffmpeg_decoder_witness_tests
 *   adb push <dir>/ffmpeg_decoder_witness_tests and the four FFmpeg .so files of jniLibs/arm64-v8a to /data/local/tmp/fdw/
 *   adb push the fixtures (and fate_md5.txt) to /data/local/tmp/fdw/fixtures/
 *   adb shell /data/local/tmp/fdw/ffmpeg_decoder_witness_tests
 * Fixture names carry their class: "i7_*" plays to its end, "change_*" changes shape part-way,
 * "xll_*" / "master_audio_*" are FFmpeg's DTS-HD MA vectors, "heaac_*" HE-AAC v2, "drc_*" AC-3 /
 * E-AC-3, "nodecode_*" holds no decodable frame, "rawdts_*" a raw DTS-HD MA stream, "mkadts_*" a DTS-HD MA in
 * Matroska, "lv_*" a TTA, TAK or Musepack file with no extension (at the end of this file);
 * "lvseek_base.txt" holds base's landing for each family seek ("<fixture> <target> <landed>"); the SV8
 * length tests write their forged copies of lv_mpc8_inside beside the fixtures as "lvforge_*".
 * The CountedLinks tests (at the end of this file): push app/src/main/cpp/test/fixtures/counted_links/* to
 * /data/local/tmp/fdw/fixtures/cl/; record base's rows once, on a build against base's wrapper, with
 *   --gtest_also_run_disabled_tests --gtest_filter=CountedLinks.DISABLED_RecordBase  (writes cl/cl_base.txt)
 * then run CountedLinks*.* on the build under test.
 */

#include <gtest/gtest.h>

#include <fcntl.h>
#include <unistd.h>

#include <jni.h>

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <iterator>
#include <map>
#include <memory>
#include <sstream>
#include <string>
#include <utility>
#include <vector>

#include "../third_party/codecs/ffmpeg/wrapper/ffmpeg_decoder_wrapper.h"
#include "../third_party/codecs/ffmpeg/wrapper/ffmpeg_open_input.h"
#include "../third_party/codecs/ffmpeg/wrapper/ffmpeg_payload_witness.h"

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/adler32.h>
#include <libavutil/channel_layout.h>
#include <libavutil/md5.h>
#include <libavutil/opt.h>
}

namespace fs = std::filesystem;

// Unbuffered stdout: the record lines of a run killed by a timeout are not lost.
static const bool g_stdout_unbuffered = [] { return std::setvbuf(stdout, nullptr, _IONBF, 0) == 0; }();
using voxmachina::ffmpeg::FfmpegDecodeChunk;
using voxmachina::ffmpeg::FfmpegDecoderWrapper;
using voxmachina::ffmpeg::FfmpegIntegerDecodeChunk;
using voxmachina::ffmpeg::kEndReasonNone;
using voxmachina::ffmpeg::kEndReasonShapeChanged;

namespace {

std::string FixtureDir() {
    const char* env = std::getenv("VOX_FDW_FIXTURE_DIR");
    return env ? std::string(env) : std::string("/data/local/tmp/fdw/fixtures");
}

std::string Fixture(const std::string& name) { return FixtureDir() + "/" + name; }

std::vector<std::string> ListFixtures(const std::string& prefix = "") {
    std::vector<std::string> names;
    std::error_code ec;
    for (const auto& e : fs::directory_iterator(FixtureDir(), ec)) {
        if (!e.is_regular_file()) continue;
        const std::string name = e.path().filename().string();
        if (name == "fate_md5.txt") continue;
        if (name.rfind(prefix, 0) == 0) names.push_back(name);
    }
    std::sort(names.begin(), names.end());
    return names;
}

/**
 * One decoded frame's shape, read through the plain FFmpeg API. [ctx_rate] is the decoder context's
 * rate read after the frame: the MPEG audio decoder stamps a frame's rate before it reads that frame's
 * header, so at a rate change only the context names the frame's true rate (the joined MP3's frame at
 * byte 144822 has a 48 kHz header and arrives stamped 44100).
 */
struct Shape {
    int format = -1;
    int channels = 0;
    uint64_t mask = 0;
    int rate = 0;
    int ctx_rate = 0;
    int raw_bits = 0;
    bool operator==(const Shape& o) const {
        return format == o.format && channels == o.channels && mask == o.mask && rate == o.rate &&
               ctx_rate == o.ctx_rate && raw_bits == o.raw_bits;
    }
    bool operator!=(const Shape& o) const { return !(*this == o); }
};

std::string Describe(const Shape& s) {
    char buf[176];
    const char* fmt_name = av_get_sample_fmt_name(static_cast<AVSampleFormat>(s.format));
    std::snprintf(buf, sizeof(buf), "fmt=%s ch=%d mask=0x%llx rate=%d ctx_rate=%d raw_bits=%d",
                  fmt_name ? fmt_name : "?", s.channels, static_cast<unsigned long long>(s.mask), s.rate,
                  s.ctx_rate, s.raw_bits);
    return buf;
}

/** FFmpeg's own decode of a file: every frame's shape, the sample-frame count, the profile. */
struct Reference {
    bool ok = false;
    std::vector<Shape> shapes;           // one per decoded frame with samples
    std::vector<int64_t> frame_samples;  // nb_samples per decoded frame
    int64_t total_frames = 0;
    int profile_at_open = -99;
    int profile_at_first_frame = -99;
    int channels_at_open = 0;
    std::string codec;
    // Interleaved float samples of the frames before the first change (float sample formats only).
    std::vector<float> float_before_change;
    int max_frame_samples = 0;

    int64_t frames_before_change() const {
        int64_t n = 0;
        for (size_t i = 0; i < shapes.size(); ++i) {
            if (shapes[i] != shapes[0]) return n;
            n += frame_samples[i];
        }
        return n;
    }
    int first_change_index() const {
        for (size_t i = 1; i < shapes.size(); ++i) {
            if (shapes[i] != shapes[0]) return static_cast<int>(i);
        }
        return -1;
    }
};

Reference DecodeWithFfmpeg(const std::string& path, const char* drc_scale = nullptr, const char* downmix = nullptr) {
    Reference r;
    AVFormatContext* fmt = nullptr;
    if (avformat_open_input(&fmt, path.c_str(), nullptr, nullptr) < 0) return r;
    if (avformat_find_stream_info(fmt, nullptr) < 0) {
        avformat_close_input(&fmt);
        return r;
    }
    const int idx = av_find_best_stream(fmt, AVMEDIA_TYPE_AUDIO, -1, -1, nullptr, 0);
    if (idx < 0) {
        avformat_close_input(&fmt);
        return r;
    }
    const AVCodec* codec = avcodec_find_decoder(fmt->streams[idx]->codecpar->codec_id);
    AVCodecContext* ctx = avcodec_alloc_context3(codec);
    avcodec_parameters_to_context(ctx, fmt->streams[idx]->codecpar);
    AVDictionary* opts = nullptr;
    if (drc_scale) av_dict_set(&opts, "drc_scale", drc_scale, 0);
    if (downmix) av_dict_set(&opts, "downmix", downmix, 0);
    if (avcodec_open2(ctx, codec, &opts) < 0) {
        av_dict_free(&opts);
        avcodec_free_context(&ctx);
        avformat_close_input(&fmt);
        return r;
    }
    av_dict_free(&opts);
    r.codec = codec->name;
    r.profile_at_open = ctx->profile;
    r.channels_at_open = ctx->ch_layout.nb_channels;
    AVPacket* pkt = av_packet_alloc();
    AVFrame* frame = av_frame_alloc();
    bool flushing = false;
    bool changed = false;
    for (;;) {
        int ret = avcodec_receive_frame(ctx, frame);
        if (ret == AVERROR(EAGAIN)) {
            if (flushing) break;
            ret = av_read_frame(fmt, pkt);
            if (ret < 0) {
                avcodec_send_packet(ctx, nullptr);
                flushing = true;
                continue;
            }
            if (pkt->stream_index == idx) avcodec_send_packet(ctx, pkt);
            av_packet_unref(pkt);
            continue;
        }
        if (ret == AVERROR_EOF) break;
        if (ret < 0) continue;
        if (frame->nb_samples > 0) {
            Shape s;
            s.format = frame->format;
            s.channels = frame->ch_layout.nb_channels;
            s.mask = frame->ch_layout.order == AV_CHANNEL_ORDER_NATIVE ? frame->ch_layout.u.mask : 0;
            s.rate = frame->sample_rate;
            s.ctx_rate = ctx->sample_rate;
            s.raw_bits = ctx->bits_per_raw_sample;
            if (r.shapes.empty()) r.profile_at_first_frame = ctx->profile;
            if (!r.shapes.empty() && s != r.shapes[0]) changed = true;
            r.shapes.push_back(s);
            r.frame_samples.push_back(frame->nb_samples);
            r.total_frames += frame->nb_samples;
            r.max_frame_samples = std::max(r.max_frame_samples, frame->nb_samples);
            if (!changed && (frame->format == AV_SAMPLE_FMT_FLTP || frame->format == AV_SAMPLE_FMT_FLT)) {
                const int ch = s.channels;
                for (int i = 0; i < frame->nb_samples; ++i) {
                    for (int c = 0; c < ch; ++c) {
                        const float v = frame->format == AV_SAMPLE_FMT_FLTP
                            ? reinterpret_cast<const float*>(frame->extended_data[c])[i]
                            : reinterpret_cast<const float*>(frame->data[0])[i * ch + c];
                        r.float_before_change.push_back(v);
                    }
                }
            }
        }
        av_frame_unref(frame);
    }
    av_frame_free(&frame);
    av_packet_free(&pkt);
    avcodec_free_context(&ctx);
    avformat_close_input(&fmt);
    r.ok = true;
    return r;
}

int OpenFd(const std::string& path) { return ::open(path.c_str(), O_RDONLY); }

/** What the wrapper delivered from one read loop to its end of stream. */
struct Drained {
    int64_t frames = 0;
    bool reached_end = false;
    int end_reason = -1;
    int read_failures = 0;
    std::vector<float> pcm;      // float lane, when kept
    std::vector<uint8_t> bytes;  // integer lane
};

Drained DrainFloat(FfmpegDecoderWrapper& w, bool keep_pcm) {
    Drained d;
    FfmpegDecodeChunk chunk;
    for (int guard = 0; guard < 2000000; ++guard) {
        std::string err;
        if (!w.ReadFrames(4096, &chunk, &err)) {
            // The sacred float lane retries a failed read; the decoder resumes at the next packet.
            if (++d.read_failures > 64) break;
            continue;
        }
        d.frames += chunk.frame_count;
        if (keep_pcm) d.pcm.insert(d.pcm.end(), chunk.pcm_float_interleaved.begin(), chunk.pcm_float_interleaved.end());
        if (chunk.end_of_stream) {
            d.reached_end = true;
            break;
        }
    }
    d.end_reason = w.EndReason();
    return d;
}

Drained DrainInteger(FfmpegDecoderWrapper& w) {
    Drained d;
    FfmpegIntegerDecodeChunk chunk;
    for (int guard = 0; guard < 2000000; ++guard) {
        std::string err;
        if (!w.ReadFramesInteger(4096, &chunk, &err)) {
            if (++d.read_failures > 64) break;
            continue;
        }
        d.frames += chunk.frame_count;
        d.bytes.insert(d.bytes.end(), chunk.pcm_bytes.begin(), chunk.pcm_bytes.end());
        if (chunk.end_of_stream) {
            d.reached_end = true;
            break;
        }
    }
    d.end_reason = w.EndReason();
    return d;
}

std::string Md5Hex(const std::vector<uint8_t>& bytes) {
    uint8_t digest[16];
    av_md5_sum(digest, bytes.data(), static_cast<int>(bytes.size()));
    char hex[33];
    for (int i = 0; i < 16; ++i) std::snprintf(hex + i * 2, 3, "%02x", digest[i]);
    return std::string(hex, 32);
}

/** The bench FFmpeg's s16le/s24le output of a vector: its md5 and its frame count. */
struct BenchOutput {
    std::string md5;
    int64_t frames = 0;
};

// fate_md5.txt lines: "<name> <bits> <md5 of ffmpeg -f s16le|s24le output> <frames in that output>".
// The CLI drops the stream's declared decoder delay from the head; the wrapper delivers it, so the
// comparison is over the wrapper's last <frames> frames.
std::map<std::string, BenchOutput> ReadManifest() {
    std::map<std::string, BenchOutput> m;
    std::ifstream in(Fixture("fate_md5.txt"));
    std::string line;
    while (std::getline(in, line)) {
        std::istringstream ls(line);
        std::string name, bits;
        BenchOutput out;
        if (ls >> name >> bits >> out.md5 >> out.frames) m[name] = out;
    }
    return m;
}

bool Open(FfmpegDecoderWrapper& w, const std::string& name) {
    std::string err;
    const bool ok = w.OpenFromFd(OpenFd(Fixture(name)), &err);
    if (!ok) std::printf("  open %s failed: %s\n", name.c_str(), err.c_str());
    return ok;
}

/**
 * True when [path] is an Ogg file of two or more links, read from its own pages (a BOS
 * page that follows a non-BOS page), never from its name.
 */
bool IsChainedOggFile(const std::string& path) {
    std::ifstream in(path, std::ios::binary);
    const std::vector<uint8_t> b((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
    size_t i = 0;
    bool seen_non_bos = false;
    while (i + 27 <= b.size() && std::memcmp(&b[i], "OggS", 4) == 0) {
        const size_t nseg = b[i + 26];
        if (i + 27 + nseg > b.size()) return false;
        size_t len = 27 + nseg;
        for (size_t k = 0; k < nseg; ++k) len += b[i + 27 + k];
        const bool bos = (b[i + 5] & 0x02) != 0;
        if (bos && seen_non_bos) return true;
        if (!bos) seen_non_bos = true;
        i += len;
    }
    return false;
}

}  // namespace

/** Records, per fixture, what the wrapper reports at open and FFmpeg's own per-frame shape record. */
TEST(FfmpegDecoderWitness, ShapeRecord) {
    for (const auto& name : ListFixtures()) {
        const Reference ref = DecodeWithFfmpeg(Fixture(name));
        FfmpegDecoderWrapper w;
        std::string err;
        const bool opened = w.OpenFromFd(OpenFd(Fixture(name)), &err);
        const auto& info = w.SourceInfo();
        std::printf("FILE %s\n  wrapper open=%d ch=%d rate=%d bits=%d profile=%d codec=%s err=%s\n", name.c_str(),
                    opened ? 1 : 0, info.channels, info.sample_rate_hz, info.bit_depth, info.profile,
                    info.codec_name.c_str(), err.c_str());
        if (!ref.ok) {
            std::printf("  ffmpeg: open failed\n");
            continue;
        }
        std::printf("  ffmpeg codec=%s ch_at_open=%d profile_open=%d profile_first=%d frames=%lld nframes=%zu\n",
                    ref.codec.c_str(), ref.channels_at_open, ref.profile_at_open, ref.profile_at_first_frame,
                    static_cast<long long>(ref.total_frames), ref.shapes.size());
        if (!ref.shapes.empty()) std::printf("  first: %s\n", Describe(ref.shapes[0]).c_str());
        const int change = ref.first_change_index();
        if (change >= 0) {
            std::printf("  CHANGE at frame %d (after %lld sample frames): %s\n", change,
                        static_cast<long long>(ref.frames_before_change()), Describe(ref.shapes[change]).c_str());
        }
    }
}

/** Every "i7_" fixture decodes to its end, frame for frame with FFmpeg, from the start and after a seek. */
TEST(FfmpegDecoderWitness, I7FilesPlayToTheirEnd) {
    const auto names = ListFixtures("i7_");
    ASSERT_FALSE(names.empty());
    for (const auto& name : names) {
        SCOPED_TRACE(name);
        const Reference ref = DecodeWithFfmpeg(Fixture(name));
        ASSERT_TRUE(ref.ok);
        ASSERT_EQ(ref.first_change_index(), -1) << "fixture changes shape: not an I7 fixture";

        FfmpegDecoderWrapper w;
        ASSERT_TRUE(Open(w, name));
        const Drained whole = DrainFloat(w, false);
        EXPECT_TRUE(whole.reached_end);
        EXPECT_EQ(whole.end_reason, kEndReasonNone);
        EXPECT_EQ(whole.frames, ref.total_frames);
        std::string err;
        const int64_t seek_to = ref.total_frames / 2;
        ASSERT_TRUE(w.SeekToFrame(seek_to, &err)) << err;
        const Drained after_seek = DrainFloat(w, false);
        EXPECT_TRUE(after_seek.reached_end);
        EXPECT_EQ(after_seek.end_reason, kEndReasonNone);
        EXPECT_GT(after_seek.frames, 0);
        std::printf("I7 %-36s float start=%lld/%lld after_seek(%lld)=%lld reason=%d\n", name.c_str(),
                    static_cast<long long>(whole.frames), static_cast<long long>(ref.total_frames),
                    static_cast<long long>(seek_to), static_cast<long long>(after_seek.frames),
                    after_seek.end_reason);

        if (w.IsIntegerEligible()) {
            FfmpegDecoderWrapper wi;
            ASSERT_TRUE(Open(wi, name));
            const Drained iw = DrainInteger(wi);
            EXPECT_TRUE(iw.reached_end);
            EXPECT_EQ(iw.end_reason, kEndReasonNone);
            EXPECT_EQ(iw.frames, ref.total_frames);
            ASSERT_TRUE(wi.SeekToFrame(seek_to, &err)) << err;
            const Drained is = DrainInteger(wi);
            EXPECT_TRUE(is.reached_end);
            EXPECT_EQ(is.end_reason, kEndReasonNone);
            EXPECT_GT(is.frames, 0);
            std::printf("I7 %-36s integer start=%lld after_seek=%lld reason=%d\n", name.c_str(),
                        static_cast<long long>(iw.frames), static_cast<long long>(is.frames), is.end_reason);
        }
    }
}

/**
 * Every "change_" fixture ends where its decoded frames change shape, with the reason, through each
 * lane it can use; the frames before the change match FFmpeg's (count, and samples on float formats).
 * On the "change_ac3_" fixtures a seek back before the change replays up to it and a seek past it
 * ends at once.
 */
TEST(FfmpegDecoderWitness, ShapeChangeEndsTheStreamThere) {
    const auto names = ListFixtures("change_");
    ASSERT_FALSE(names.empty());
    for (const auto& name : names) {
        SCOPED_TRACE(name);
        const Reference ref = DecodeWithFfmpeg(Fixture(name));
        ASSERT_TRUE(ref.ok);
        const int change = ref.first_change_index();
        ASSERT_GT(change, 0) << "fixture does not change shape";
        const int64_t before = ref.frames_before_change();
        if (name == "change_mp3_joined_44_then_48.mp3") {
            // Read from the file's own bytes: the MPEG-1 Layer III header at byte 144195 says 44.1 kHz
            // and the next, at 144822 (FFmpeg's decoded frame 231), says 48 kHz; the first part is 231
            // frames of 1152.
            std::ifstream in(Fixture(name), std::ios::binary);
            std::vector<unsigned char> b((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
            ASSERT_GT(b.size(), 144826u);
            auto rate_index = [&](size_t pos) {
                const uint32_t h = (uint32_t(b[pos]) << 24) | (uint32_t(b[pos + 1]) << 16) |
                                   (uint32_t(b[pos + 2]) << 8) | uint32_t(b[pos + 3]);
                return (h >> 21) == 0x7ff && ((h >> 19) & 3) == 3 ? static_cast<int>((h >> 10) & 3) : -1;
            };
            EXPECT_EQ(rate_index(144195), 0);  // 44100
            EXPECT_EQ(rate_index(144822), 1);  // 48000
            EXPECT_EQ(before, 231 * 1152);
        }
        if (name == "change_mp2_joined_44_then_48.mp2") {
            // Read from the file's own bytes: walking the MPEG-1 Layer II frame headers from byte 0 (length
            // 144000 * bitrate / rate + padding), the first 154 frames say 44.1 kHz and the frame at byte 96548
            // says 48 kHz; the first part is 154 frames of 1152.
            std::ifstream in(Fixture(name), std::ios::binary);
            std::vector<unsigned char> b((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
            static constexpr int kBitrateKbps[] = {0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384};
            static constexpr int kRateHz[] = {44100, 48000, 32000};
            size_t pos = 0;
            int frames_at_first_rate = 0;
            int first_rate = 0;
            int changed_rate = 0;
            while (pos + 4 <= b.size()) {
                const uint32_t h = (uint32_t(b[pos]) << 24) | (uint32_t(b[pos + 1]) << 16) |
                                   (uint32_t(b[pos + 2]) << 8) | uint32_t(b[pos + 3]);
                ASSERT_EQ(h >> 21, 0x7ffu);
                ASSERT_EQ((h >> 17) & 3, 2u);  // Layer II
                const int rate = kRateHz[(h >> 10) & 3];
                if (first_rate == 0) first_rate = rate;
                if (rate != first_rate) { changed_rate = rate; break; }
                pos += 144000 * kBitrateKbps[(h >> 12) & 15] / rate + ((h >> 9) & 1);
                ++frames_at_first_rate;
            }
            EXPECT_EQ(first_rate, 44100);
            EXPECT_EQ(changed_rate, 48000);
            EXPECT_EQ(pos, 96548u);
            EXPECT_EQ(frames_at_first_rate, 154);
            EXPECT_EQ(before, int64_t{frames_at_first_rate} * 1152);
        }

        for (int lane = 0; lane < 2; ++lane) {
            FfmpegDecoderWrapper w;
            ASSERT_TRUE(Open(w, name));
            if (lane == 1 && !w.IsIntegerEligible()) continue;
            const bool integer = lane == 1;
            const Drained d = integer ? DrainInteger(w) : DrainFloat(w, true);
            EXPECT_TRUE(d.reached_end);
            EXPECT_EQ(d.end_reason, kEndReasonShapeChanged);
            EXPECT_EQ(d.frames, before);
            if (!integer && !ref.float_before_change.empty()) {
                ASSERT_EQ(d.pcm.size(), ref.float_before_change.size());
                EXPECT_EQ(0, std::memcmp(d.pcm.data(), ref.float_before_change.data(), d.pcm.size() * sizeof(float)));
            }
            // A read after the latch stays at the end.
            const Drained again = integer ? DrainInteger(w) : DrainFloat(w, false);
            EXPECT_EQ(again.frames, 0);
            EXPECT_EQ(again.end_reason, kEndReasonShapeChanged);

            // On the AC-3 crash fixtures, the joined MP3 and the DTS core-then-lossless files, a seek back before the change replays up to
            // it and a seek past it ends at once, with the reason; a second seek back, after the seek
            // past, replays again. The chained Ogg files (read by their pages)
            // are seek-bound too. Their stated length ends at the change, so their seek "past" is the
            // stated length (a seek beyond it is never asked: Kotlin clamps), which delivers nothing and
            // ends with the shape-change reason.
            const bool chained_ogg = IsChainedOggFile(Fixture(name));
            const bool seek_bound = name.rfind("change_ac3_", 0) == 0 || name.rfind("change_mp3_", 0) == 0 ||
                                    name.rfind("change_mp2_", 0) == 0 ||
                                    name.rfind("change_dts_", 0) == 0 || chained_ogg;
            std::string err;
            const int64_t back = before / 3;
            ASSERT_TRUE(w.SeekToFrame(back, &err)) << err;
            EXPECT_EQ(w.EndReason(), kEndReasonNone);
            const Drained replay = integer ? DrainInteger(w) : DrainFloat(w, false);
            EXPECT_TRUE(replay.reached_end);
            if (seek_bound) {
                EXPECT_EQ(replay.end_reason, kEndReasonShapeChanged);
                EXPECT_GE(replay.frames, before - back);
                // A chained Ogg seek lands where link 1 decoded alone lands, pinned by
                // CountedLinks.ShapeChangeFixturesSeekAsLinkOneAlone; the frame bound holds only for the others.
                if (!chained_ogg) EXPECT_LE(replay.frames, before - back + ref.max_frame_samples);
            }

            int64_t past = before + (ref.total_frames - before) / 2;
            if (chained_ogg) {
                EXPECT_EQ(w.SourceInfo().total_frames, before) << "a chained Ogg states the frames up to its change";
                past = std::min<int64_t>(past, w.SourceInfo().total_frames);
            }
            ASSERT_TRUE(w.SeekToFrame(past, &err)) << err;
            const Drained beyond = integer ? DrainInteger(w) : DrainFloat(w, false);
            EXPECT_TRUE(beyond.reached_end);
            EXPECT_EQ(beyond.frames, 0);
            if (seek_bound) EXPECT_EQ(beyond.end_reason, kEndReasonShapeChanged);

            ASSERT_TRUE(w.SeekToFrame(back, &err)) << err;
            const Drained replay2 = integer ? DrainInteger(w) : DrainFloat(w, false);
            EXPECT_TRUE(replay2.reached_end);
            if (seek_bound) {
                EXPECT_EQ(replay2.end_reason, kEndReasonShapeChanged);
                EXPECT_EQ(replay2.frames, replay.frames);
            }
            std::printf("CHANGE %-42s %s before=%lld got=%lld reason=%d replay(from %lld)=%lld reason=%d "
                        "past(%lld)=%lld reason=%d replay_again=%lld reason=%d\n",
                        name.c_str(), integer ? "integer" : "float", static_cast<long long>(before),
                        static_cast<long long>(d.frames), d.end_reason, static_cast<long long>(back),
                        static_cast<long long>(replay.frames), replay.end_reason, static_cast<long long>(past),
                        static_cast<long long>(beyond.frames), beyond.end_reason,
                        static_cast<long long>(replay2.frames), replay2.end_reason);
        }
    }
}

/**
 * FFmpeg's DTS-HD MA vectors decode to their end with the frame check active, through the integer
 * lane (bytes equal to the bench FFmpeg's s16le/s24le output) and the float lane, from the start and
 * after a mid-file seek; the profile is read (60, Master Audio).
 */
TEST(FfmpegDecoderWitness, DtsHdMaVectorsDecodeWhole) {
    const auto manifest = ReadManifest();
    std::vector<std::string> names = ListFixtures("xll_");
    for (const auto& n : ListFixtures("master_audio_")) names.push_back(n);
    ASSERT_FALSE(names.empty());
    ASSERT_FALSE(manifest.empty());
    for (const auto& name : names) {
        SCOPED_TRACE(name);
        const Reference ref = DecodeWithFfmpeg(Fixture(name));
        ASSERT_TRUE(ref.ok);
        ASSERT_EQ(ref.first_change_index(), -1);

        FfmpegDecoderWrapper wi;
        ASSERT_TRUE(Open(wi, name));
        EXPECT_EQ(wi.SourceInfo().profile, 60);
        ASSERT_TRUE(wi.IsIntegerEligible());
        const Drained iw = DrainInteger(wi);
        EXPECT_TRUE(iw.reached_end);
        EXPECT_EQ(iw.end_reason, kEndReasonNone);
        EXPECT_EQ(iw.frames, ref.total_frames);
        const auto it = manifest.find(name);
        ASSERT_NE(it, manifest.end());
        // The bench CLI drops the decoder's leading delay; compare its frames with our last ones.
        const size_t frame_bytes = static_cast<size_t>(wi.SourceInfo().channels) *
                                   static_cast<size_t>(wi.SourceInfo().bit_depth / 8);
        ASSERT_GE(iw.frames, it->second.frames);
        const size_t skip = static_cast<size_t>(iw.frames - it->second.frames) * frame_bytes;
        ASSERT_LE(skip, iw.bytes.size());
        const std::string tail_md5 = Md5Hex(std::vector<uint8_t>(iw.bytes.begin() + static_cast<std::ptrdiff_t>(skip), iw.bytes.end()));
        EXPECT_EQ(tail_md5, it->second.md5);
        std::string err;
        const int64_t seek_to = ref.total_frames / 2;
        ASSERT_TRUE(wi.SeekToFrame(seek_to, &err)) << err;
        const Drained is = DrainInteger(wi);
        EXPECT_TRUE(is.reached_end);
        EXPECT_EQ(is.end_reason, kEndReasonNone);
        EXPECT_GT(is.frames, 0);

        FfmpegDecoderWrapper wf;
        ASSERT_TRUE(Open(wf, name));
        const Drained fw = DrainFloat(wf, false);
        EXPECT_TRUE(fw.reached_end);
        EXPECT_EQ(fw.end_reason, kEndReasonNone);
        EXPECT_EQ(fw.frames, ref.total_frames);
        ASSERT_TRUE(wf.SeekToFrame(seek_to, &err)) << err;
        const Drained fs2 = DrainFloat(wf, false);
        EXPECT_TRUE(fs2.reached_end);
        EXPECT_EQ(fs2.end_reason, kEndReasonNone);
        std::printf("DTSHD %-30s profile=%d integer=%lld/%lld bench(last %lld)=%s seek(%lld)->%lld float=%lld "
                    "seek->%lld\n",
                    name.c_str(), wi.SourceInfo().profile, static_cast<long long>(iw.frames),
                    static_cast<long long>(ref.total_frames), static_cast<long long>(it->second.frames),
                    tail_md5 == it->second.md5 ? "equal" : "DIFFERS",
                    static_cast<long long>(seek_to), static_cast<long long>(is.frames),
                    static_cast<long long>(fw.frames), static_cast<long long>(fs2.frames));
    }
}

/** Each HE-AAC v2 file opens with the channel count its decoded frames carry. */
TEST(FfmpegDecoderWitness, HeAacV2OpensAsItsFrames) {
    const auto names = ListFixtures("heaac_");
    ASSERT_FALSE(names.empty());
    for (const auto& name : names) {
        SCOPED_TRACE(name);
        const Reference ref = DecodeWithFfmpeg(Fixture(name));
        ASSERT_TRUE(ref.ok);
        ASSERT_FALSE(ref.shapes.empty());
        FfmpegDecoderWrapper w;
        ASSERT_TRUE(Open(w, name));
        EXPECT_EQ(w.SourceInfo().channels, ref.shapes[0].channels);
        const Drained d = DrainFloat(w, false);
        EXPECT_TRUE(d.reached_end);
        EXPECT_EQ(d.end_reason, kEndReasonNone);
        EXPECT_EQ(d.frames, ref.total_frames);
        // After a mid-file seek the frame check still passes every frame to the end.
        std::string err;
        ASSERT_TRUE(w.SeekToFrame(ref.total_frames / 2, &err)) << err;
        const Drained after_seek = DrainFloat(w, false);
        EXPECT_TRUE(after_seek.reached_end);
        EXPECT_EQ(after_seek.end_reason, kEndReasonNone);
        EXPECT_GT(after_seek.frames, 0);
        std::printf("HEAAC %-28s ctx_channels_at_open=%d frame_channels=%d wrapper_channels=%d frames=%lld/%lld "
                    "after_seek(%lld)=%lld reason=%d\n",
                    name.c_str(), ref.channels_at_open, ref.shapes[0].channels, w.SourceInfo().channels,
                    static_cast<long long>(d.frames), static_cast<long long>(ref.total_frames),
                    static_cast<long long>(ref.total_frames / 2), static_cast<long long>(after_seek.frames),
                    after_seek.end_reason);
    }
}

/**
 * The AC-3 / E-AC-3 decoders consume the option table's drc_scale entry (an unconsumed entry fails
 * the open), and the wrapper's samples equal FFmpeg's decode with drc_scale 0. Records whether the
 * fixture's decode with compression on (FFmpeg's default) differs.
 */
TEST(FfmpegDecoderWitness, DrcScaleTableConsumed) {
    const auto names = ListFixtures("drc_");
    ASSERT_FALSE(names.empty());
    for (const auto& name : names) {
        SCOPED_TRACE(name);
        AVFormatContext* fmt = nullptr;
        ASSERT_GE(avformat_open_input(&fmt, Fixture(name).c_str(), nullptr, nullptr), 0);
        ASSERT_GE(avformat_find_stream_info(fmt, nullptr), 0);
        const int idx = av_find_best_stream(fmt, AVMEDIA_TYPE_AUDIO, -1, -1, nullptr, 0);
        const AVCodec* codec = avcodec_find_decoder(fmt->streams[idx]->codecpar->codec_id);
        AVCodecContext* ctx = avcodec_alloc_context3(codec);
        avcodec_parameters_to_context(ctx, fmt->streams[idx]->codecpar);
        AVDictionary* opts = nullptr;
        av_dict_set(&opts, "drc_scale", "0", 0);
        ASSERT_GE(avcodec_open2(ctx, codec, &opts), 0);
        EXPECT_EQ(av_dict_count(opts), 0) << "drc_scale not consumed by " << codec->name;
        av_dict_free(&opts);
        avcodec_free_context(&ctx);
        avformat_close_input(&fmt);

        const Reference off = DecodeWithFfmpeg(Fixture(name), "0");
        const Reference on = DecodeWithFfmpeg(Fixture(name), "1");
        FfmpegDecoderWrapper w;
        ASSERT_TRUE(Open(w, name));
        const Drained d = DrainFloat(w, true);
        ASSERT_EQ(d.pcm.size(), off.float_before_change.size());
        EXPECT_EQ(0, std::memcmp(d.pcm.data(), off.float_before_change.data(), d.pcm.size() * sizeof(float)));
        const bool on_differs = on.float_before_change.size() != off.float_before_change.size() ||
            std::memcmp(on.float_before_change.data(), off.float_before_change.data(),
                        off.float_before_change.size() * sizeof(float)) != 0;
        std::printf("DRC %-24s codec=%s consumed=yes wrapper==drc_off=%s drc_on_differs_from_off=%s\n", name.c_str(),
                    off.codec.c_str(),
                    std::memcmp(d.pcm.data(), off.float_before_change.data(), d.pcm.size() * sizeof(float)) == 0
                        ? "yes" : "NO",
                    on_differs ? "yes" : "no");
    }
}

/** A stream in which no frame decodes fails the open. */
TEST(FfmpegDecoderWitness, NoDecodableFrameFailsTheOpen) {
    const auto names = ListFixtures("nodecode_");
    ASSERT_FALSE(names.empty());
    for (const auto& name : names) {
        SCOPED_TRACE(name);
        FfmpegDecoderWrapper w;
        std::string err;
        EXPECT_FALSE(w.OpenFromFd(OpenFd(Fixture(name)), &err));
        // "nodecode_bound_*": a stream FFmpeg's demuxer opens and names, in which no frame
        // decodes; the open must fail AT THE DECODE BOUND, never earlier at the container.
        if (name.rfind("nodecode_bound_", 0) == 0) {
            AVFormatContext* fmt = nullptr;
            ASSERT_GE(avformat_open_input(&fmt, Fixture(name).c_str(), nullptr, nullptr), 0) << "the container opens";
            ASSERT_GE(avformat_find_stream_info(fmt, nullptr), 0);
            const int idx = av_find_best_stream(fmt, AVMEDIA_TYPE_AUDIO, -1, -1, nullptr, 0);
            ASSERT_GE(idx, 0);
            EXPECT_EQ(fmt->streams[idx]->codecpar->codec_id, AV_CODEC_ID_TRUEHD);
            avformat_close_input(&fmt);
            EXPECT_EQ(err, "ffmpeg_no_decodable_frame") << "the failure lands at the decode bound";
        }
        std::printf("NODECODE %s err=%s\n", name.c_str(), err.c_str());
    }
}


/**
 * A DTS-HD MA file with one frame's lossless (XLL) payload broken.
 * For each `i11_broken_<name>` fixture beside its unbroken `<name>`: where FFmpeg's frame at the break has a shape
 * other than the file's first frame, the wrapper ends there with the reason; where it has the same shape, the
 * wrapper plays to the end with no reason. Also printed: the frame span whose samples differ from the unbroken file's.
 */
TEST(FfmpegDecoderWitness, BrokenLosslessLayerRecord) {
    const auto names = ListFixtures("i11_broken_");
    ASSERT_FALSE(names.empty());
    for (const auto& name : names) {
        SCOPED_TRACE(name);
        const std::string orig = name.substr(std::string("i11_broken_").size());
        const Reference rb = DecodeWithFfmpeg(Fixture(name));
        const Reference ro = DecodeWithFfmpeg(Fixture(orig));
        ASSERT_TRUE(rb.ok);
        ASSERT_TRUE(ro.ok);
        int differing = -1;
        for (size_t i = 0; i < rb.shapes.size() && i < ro.shapes.size(); ++i) {
            if (rb.shapes[i] != ro.shapes[i]) { differing = static_cast<int>(i); break; }
        }
        std::printf("I11 %-36s ffmpeg frames: broken=%zu (%lld samples) unbroken=%zu (%lld samples); first frame whose shape "
                    "differs from the unbroken file: %d%s%s\n",
                    name.c_str(), rb.shapes.size(), static_cast<long long>(rb.total_frames), ro.shapes.size(),
                    static_cast<long long>(ro.total_frames), differing,
                    differing >= 0 ? (" broken=" + Describe(rb.shapes[differing])).c_str() : "",
                    differing >= 0 ? (" unbroken=" + Describe(ro.shapes[differing])).c_str() : "");

        FfmpegDecoderWrapper wb;
        FfmpegDecoderWrapper wo;
        ASSERT_TRUE(Open(wb, name));
        ASSERT_TRUE(Open(wo, orig));
        const int ch = wo.SourceInfo().channels;
        const Drained db = DrainFloat(wb, true);
        const Drained dob = DrainFloat(wo, true);
        int64_t first = -1;
        int64_t last = -1;
        const size_t n = std::min(db.pcm.size(), dob.pcm.size());
        for (size_t i = 0; i < n; ++i) {
            if (db.pcm[i] != dob.pcm[i]) {
                const int64_t f = static_cast<int64_t>(i) / ch;
                if (first < 0) first = f;
                last = f;
            }
        }
        if (differing >= 0) {
            ASSERT_NE(rb.shapes[differing], rb.shapes[0]) << "the break's frame differs from the first frame";
            int64_t before_break = 0;
            for (int i = 0; i < differing; ++i) before_break += rb.frame_samples[i];
            EXPECT_TRUE(db.reached_end);
            EXPECT_EQ(db.end_reason, kEndReasonShapeChanged);
            EXPECT_EQ(db.frames, before_break);
        } else {
            EXPECT_TRUE(db.reached_end);
            EXPECT_EQ(db.end_reason, kEndReasonNone);
            EXPECT_EQ(db.frames, dob.frames);
            EXPECT_EQ(db.frames, ro.total_frames);
        }
        std::printf("I11 %-36s wrapper: broken frames=%lld reason=%d, unbroken frames=%lld reason=%d; samples differ "
                    "over frames [%lld, %lld]\n",
                    name.c_str(), static_cast<long long>(db.frames), db.end_reason,
                    static_cast<long long>(dob.frames), dob.end_reason, static_cast<long long>(first),
                    static_cast<long long>(last));
    }
}

// ── TrueHD and MLP whole ─────────────────────────────────────────

namespace {

// Samples per access unit at the 44.1 and 48 kHz families (FFmpeg n7.1 mlp_parse.c: 40 << (ratebits & 7)).
constexpr int64_t kAccessUnitAt48 = 40;

int BytesPerSample(int bit_depth) { return bit_depth <= 16 ? 2 : (bit_depth <= 24 ? 3 : 4); }

// The integer lane's little-endian bytes at [bytes_per_sample] as signed sample values.
std::vector<int32_t> SampleValues(const std::vector<uint8_t>& bytes, int bytes_per_sample) {
    std::vector<int32_t> v;
    v.reserve(bytes.size() / static_cast<size_t>(bytes_per_sample));
    for (size_t i = 0; i + static_cast<size_t>(bytes_per_sample) <= bytes.size(); i += bytes_per_sample) {
        uint32_t u = 0;
        for (int b = 0; b < bytes_per_sample; ++b) u |= uint32_t(bytes[i + b]) << (8 * (4 - bytes_per_sample + b));
        v.push_back(static_cast<int32_t>(u) >> (8 * (4 - bytes_per_sample)));
    }
    return v;
}

// The same samples as FFmpeg's s32le output writes them (the value in the high bits).
std::vector<uint8_t> AsS32le(const std::vector<int32_t>& values, int bit_depth) {
    std::vector<uint8_t> out(values.size() * 4);
    for (size_t i = 0; i < values.size(); ++i) {
        const uint32_t u = static_cast<uint32_t>(values[i]) << (32 - bit_depth);
        std::memcpy(out.data() + i * 4, &u, 4);
    }
    return out;
}

// The forged vectors' encoder input: a 24-bit PCM WAV with a 44-byte header, interleaved.
std::vector<int32_t> ReadSourceWav24(const std::string& name, int* channels_out) {
    std::ifstream in(Fixture(name), std::ios::binary);
    std::vector<unsigned char> b((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
    if (b.size() < 44) return {};
    *channels_out = b[22] | (b[23] << 8);
    std::vector<uint8_t> data(b.begin() + 44, b.end());
    return SampleValues(data, 3);
}

int64_t CountOf(const std::string& name, std::string* err) {
    int64_t samples = -1;
    if (!voxmachina::ffmpeg::CountRawStreamSamples(OpenFd(Fixture(name)), &samples, err)) return -1;
    return samples;
}

}  // namespace

/**
 * FFmpeg's TrueHD and MLP vectors through the integer lane. FATE's md5 is of FFmpeg's whole decode with
 * no priming offset (its s32le/s16le output is every decoded sample), so the comparison is over the
 * wrapper's samples from the first. Two of FATE's files are too short for FFmpeg's content probe
 * (mlp_thd_probe needs 100 chained major syncs; FATE opens them with "-f truehd", and the Engine never
 * names a format), so their fixtures repeat the file whole: "_x2" (ticket-1726) and "_x8" (atmos),
 * compared over the first copy's frames with FATE's (or the bench's) md5 of the single file, and over
 * the whole output with the bench FFmpeg 9.1's md5 of the repeated file. From the start, then after a
 * mid-file seek: the frames after the seek equal the same span of the whole decode, from the start of
 * the access unit holding the target (the wrapper discards whole decoded frames only).
 */
TEST(FfmpegDecoderWitness, G3FateVectors) {
    struct Expect {
        const char* name;
        int channels;
        int64_t head_frames;     // frames of the first (or only) copy; 0: the whole output
        const char* head_md5;    // FATE's (or the bench's) md5 of the single file's decode
        const char* whole_md5;   // the bench's md5 of the fixture's whole decode (nullptr: as head)
        bool s16;                // md5 over s16le (FATE's -f s16le); otherwise s32le
    };
    const Expect expects[] = {
        // tests/fate/truehd.mak fate-truehd-5.1-downmix-2.0 (-downmix FL+FR, the stereo layout).
        {"fate_truehd_5.1.raw", 2, 0, "a269aee0051d4400c9117136f08c9767", nullptr, false},
        // tests/fate/truehd.mak fate-truehd-mono1726 (32,200 frames), the file twice.
        {"fate_ticket-1726-monocut_x2.thd", 1, 32200, "9be9551fac418440bb02101bfdb11df9",
         "9ae506a22f1dec765f65b886def30253", false},
        // No FATE decode reference: the bench's -downmix FL+FR decode of atmos.thd (5,120 frames), eight times.
        {"fate_atmos_x8.thd", 2, 5120, "f4c2740f50b6885fb08dad1bc49a3279", "af5d7ee1fea024f21fc7aedc4c432954", false},
        // tests/ref/fate/lossless-meridianaudio (-f s16le).
        {"fate_luckynight-partial.mlp", 2, 0, "b3d0c9523c42fae639f7074e60281509", nullptr, true},
    };
    for (const auto& e : expects) {
        SCOPED_TRACE(e.name);
        FfmpegDecoderWrapper w;
        ASSERT_TRUE(Open(w, e.name));
        const auto info = w.SourceInfo();
        EXPECT_EQ(info.channels, e.channels);
        ASSERT_TRUE(w.IsIntegerEligible());
        const Drained whole = DrainInteger(w);
        EXPECT_TRUE(whole.reached_end);
        EXPECT_EQ(whole.end_reason, kEndReasonNone);
        const int bps = BytesPerSample(info.bit_depth);
        const std::vector<int32_t> values = SampleValues(whole.bytes, bps);
        auto md5_of = [&](size_t samples) {
            if (e.s16) {
                return Md5Hex(std::vector<uint8_t>(whole.bytes.begin(),
                                                   whole.bytes.begin() + static_cast<std::ptrdiff_t>(samples * 2)));
            }
            return Md5Hex(AsS32le(std::vector<int32_t>(values.begin(), values.begin() + static_cast<std::ptrdiff_t>(samples)),
                                  info.bit_depth));
        };
        const size_t head_samples =
            e.head_frames > 0 ? static_cast<size_t>(e.head_frames * info.channels) : values.size();
        ASSERT_LE(head_samples, values.size());
        const std::string head_md5 = md5_of(head_samples);
        const std::string whole_md5 = md5_of(values.size());
        const std::string want_whole = e.whole_md5 ? e.whole_md5 : e.head_md5;
        EXPECT_EQ(head_md5, e.head_md5);
        EXPECT_EQ(whole_md5, want_whole);

        std::string err;
        const int64_t seek_to = whole.frames / 2 + 7;
        ASSERT_TRUE(w.SeekToFrame(seek_to, &err)) << err;
        const Drained after = DrainInteger(w);
        EXPECT_TRUE(after.reached_end);
        EXPECT_EQ(after.end_reason, kEndReasonNone);
        const int64_t landed = whole.frames - after.frames;  // the frame the delivered tail starts at
        EXPECT_LE(landed, seek_to);
        EXPECT_LT(seek_to - landed, kAccessUnitAt48);
        const size_t frame_bytes = static_cast<size_t>(info.channels * bps);
        const size_t from = static_cast<size_t>(std::max<int64_t>(landed, 0)) * frame_bytes;
        const bool tail_equal = landed >= 0 && from <= whole.bytes.size() &&
            std::equal(after.bytes.begin(), after.bytes.end(), whole.bytes.begin() + static_cast<std::ptrdiff_t>(from));
        EXPECT_TRUE(tail_equal);

        FfmpegDecoderWrapper wf;
        ASSERT_TRUE(Open(wf, e.name));
        const Drained fw = DrainFloat(wf, false);
        EXPECT_TRUE(fw.reached_end);
        EXPECT_EQ(fw.frames, whole.frames);
        ASSERT_TRUE(wf.SeekToFrame(seek_to, &err)) << err;
        const Drained fs = DrainFloat(wf, false);
        EXPECT_TRUE(fs.reached_end);
        EXPECT_EQ(fs.frames, after.frames);
        std::printf("G3FATE %-32s codec=%s ch=%d bits=%d frames=%lld head(%lld)=%s (%s) whole=%s (%s) "
                    "seek(%lld)->landed %lld tail=%s float=%lld/%lld\n",
                    e.name, info.codec_name.c_str(), info.channels, info.bit_depth, static_cast<long long>(whole.frames),
                    static_cast<long long>(head_samples / static_cast<size_t>(info.channels)), head_md5.c_str(),
                    head_md5 == e.head_md5 ? "equal" : "DIFFERS", whole_md5.c_str(),
                    whole_md5 == want_whole ? "equal" : "DIFFERS", static_cast<long long>(seek_to),
                    static_cast<long long>(landed), tail_equal ? "equal" : "DIFFERS",
                    static_cast<long long>(fw.frames), static_cast<long long>(fs.frames));
    }
}

/**
 * The forged vectors: each "g3_<codec>_<tag>.<ext>" decodes to its encoder input "g3src_<tag>.wav" bit
 * for bit through the integer lane, a 5.1 TrueHD as the input's front pair (its stereo presentation,
 * which FFmpeg's encoder writes as substream 0), a 5.1 MLP (one substream) as all six channels; any
 * frames past the input are the encoder's padding of the last access unit, zero and fewer than one
 * unit. The count of a raw stream equals the input's length within that last unit. A seek before the
 * first read starts exactly at its frame; a seek past the end ends at once.
 */
// One split's forged vectors ([prefix] names a codec, a rate and a layout).
static void CheckG3ForgedVectors(const char* prefix) {
    const auto names = ListFixtures(prefix);
    ASSERT_EQ(names.size(), 2u) << prefix << ": its raw stream and its Matroska";
    for (const auto& name : names) {
        SCOPED_TRACE(name);
        const std::string codec = name.substr(3, name.find('_', 3) - 3);
        const std::string rest = name.substr(name.find('_', 3) + 1);
        const std::string tag = rest.substr(0, rest.rfind('.'));
        const std::string ext = rest.substr(rest.rfind('.') + 1);
        int src_ch = 0;
        const std::vector<int32_t> src = ReadSourceWav24("g3src_" + tag + ".wav", &src_ch);
        ASSERT_GT(src_ch, 0);
        const int64_t src_frames = static_cast<int64_t>(src.size()) / src_ch;
        const int want_ch = (codec == "truehd" && src_ch > 2) ? 2 : src_ch;

        FfmpegDecoderWrapper w;
        ASSERT_TRUE(Open(w, name));
        const auto info = w.SourceInfo();
        EXPECT_EQ(info.channels, want_ch);
        EXPECT_EQ(info.bit_depth, 24);
        ASSERT_TRUE(w.IsIntegerEligible());
        const Drained d = DrainInteger(w);
        EXPECT_TRUE(d.reached_end);
        EXPECT_EQ(d.end_reason, kEndReasonNone);
        const std::vector<int32_t> out = SampleValues(d.bytes, 3);
        const int64_t out_frames = static_cast<int64_t>(out.size()) / want_ch;
        int64_t mismatches = 0;
        for (int64_t f = 0; f < std::min(out_frames, src_frames); ++f) {
            for (int c = 0; c < want_ch; ++c) {
                if (out[f * want_ch + c] != src[f * src_ch + c]) ++mismatches;
            }
        }
        bool tail_zero = true;
        for (size_t i = static_cast<size_t>(std::min(out_frames, src_frames) * want_ch); i < out.size(); ++i) {
            if (out[i] != 0) tail_zero = false;
        }
        EXPECT_EQ(mismatches, 0);
        EXPECT_GE(out_frames, src_frames);
        EXPECT_LT(out_frames - src_frames, kAccessUnitAt48);
        EXPECT_TRUE(tail_zero);

        // A raw stream opens with no length (FFmpeg's bit-rate estimate is not one); a container
        // states its own.
        if (ext != "mka") {
            EXPECT_EQ(info.total_frames, 0);
            EXPECT_EQ(info.duration_us, 0);
        } else {
            EXPECT_GT(info.total_frames, 0);
        }

        std::string err;
        const int64_t count = CountOf(name, &err);
        EXPECT_GE(count, src_frames) << err;
        EXPECT_LT(count - src_frames, kAccessUnitAt48);

        // A seek before the first read.
        FfmpegDecoderWrapper ws;
        ASSERT_TRUE(Open(ws, name));
        const int64_t seek_to = src_frames / 2;
        ASSERT_TRUE(ws.SeekToFrame(seek_to, &err)) << err;
        const Drained ds = DrainInteger(ws);
        EXPECT_TRUE(ds.reached_end);
        EXPECT_EQ(ds.end_reason, kEndReasonNone);
        const std::vector<int32_t> sout = SampleValues(ds.bytes, 3);
        int64_t seek_mismatches = 0;
        const int64_t sframes = static_cast<int64_t>(sout.size()) / want_ch;
        // The wrapper discards whole decoded frames before the target: delivery starts at the access
        // unit holding it.
        const int64_t landed = out_frames - sframes;
        EXPECT_LE(landed, seek_to);
        EXPECT_LT(seek_to - landed, kAccessUnitAt48);
        for (int64_t f = 0; f < sframes && landed + f < src_frames; ++f) {
            for (int c = 0; c < want_ch; ++c) {
                if (sout[f * want_ch + c] != src[(landed + f) * src_ch + c]) ++seek_mismatches;
            }
        }
        EXPECT_EQ(seek_mismatches, 0);

        // A seek past the end.
        const int64_t past = src_frames + 10LL * info.sample_rate_hz;
        const bool past_ok = ws.SeekToFrame(past, &err);
        Drained dp;
        if (past_ok) {
            dp = DrainInteger(ws);
            EXPECT_TRUE(dp.reached_end);
            EXPECT_EQ(dp.frames, 0);
        }

        // The float lane delivers the same number of frames.
        FfmpegDecoderWrapper wf;
        ASSERT_TRUE(Open(wf, name));
        const Drained fw = DrainFloat(wf, false);
        EXPECT_TRUE(fw.reached_end);
        EXPECT_EQ(fw.frames, out_frames);

        std::printf("G3FORGED %-22s ch=%d/%d rate=%d frames=%lld src=%lld mismatches=%lld tail_zero=%d count=%lld "
                    "(src%+lld) stated_total=%lld dur_us=%lld seek(%lld)->landed %lld mism=%lld "
                    "past(%lld)=%s->%lld float=%lld\n",
                    name.c_str(), info.channels, src_ch, info.sample_rate_hz, static_cast<long long>(out_frames),
                    static_cast<long long>(src_frames), static_cast<long long>(mismatches), tail_zero ? 1 : 0,
                    static_cast<long long>(count), static_cast<long long>(count - src_frames),
                    static_cast<long long>(info.total_frames), static_cast<long long>(info.duration_us),
                    static_cast<long long>(seek_to),
                    static_cast<long long>(landed), static_cast<long long>(seek_mismatches),
                    static_cast<long long>(past), past_ok ? "ok" : err.c_str(), static_cast<long long>(dp.frames),
                    static_cast<long long>(fw.frames));
    }
}

// Split by codec, rate and layout so each test stays within the 30 s bound; each split holds its raw stream and its
// Matroska, and the eight splits are the sixteen vectors (G3ForgedVectorsAreSixteen).
TEST(FfmpegDecoderWitness, G3ForgedVectorsTrueHd441Stereo) { CheckG3ForgedVectors("g3_truehd_441_20."); }
TEST(FfmpegDecoderWitness, G3ForgedVectorsTrueHd441Surround) { CheckG3ForgedVectors("g3_truehd_441_51."); }
TEST(FfmpegDecoderWitness, G3ForgedVectorsTrueHd48Stereo) { CheckG3ForgedVectors("g3_truehd_48_20."); }
TEST(FfmpegDecoderWitness, G3ForgedVectorsTrueHd48Surround) { CheckG3ForgedVectors("g3_truehd_48_51."); }
TEST(FfmpegDecoderWitness, G3ForgedVectorsMlp441Stereo) { CheckG3ForgedVectors("g3_mlp_441_20."); }
TEST(FfmpegDecoderWitness, G3ForgedVectorsMlp441Surround) { CheckG3ForgedVectors("g3_mlp_441_51."); }
TEST(FfmpegDecoderWitness, G3ForgedVectorsMlp48Stereo) { CheckG3ForgedVectors("g3_mlp_48_20."); }
TEST(FfmpegDecoderWitness, G3ForgedVectorsMlp48Surround) { CheckG3ForgedVectors("g3_mlp_48_51."); }

TEST(FfmpegDecoderWitness, G3ForgedVectorsAreSixteen) {
    EXPECT_EQ(ListFixtures("g3_truehd_").size() + ListFixtures("g3_mlp_").size(), 16u);
}

/**
 * A raw stream cut mid-stream, so its first bytes are not a major sync (FFmpeg keeps a 1/90000 time
 * base for it): the count equals the frames FFmpeg and the wrapper decode, within one access unit,
 * where the sum of rescaled packet durations would round short.
 */
TEST(FfmpegDecoderWitness, G3CutStreamCount) {
    const auto names = ListFixtures("g3cut_");
    ASSERT_FALSE(names.empty());
    for (const auto& name : names) {
        SCOPED_TRACE(name);
        const Reference ref = DecodeWithFfmpeg(Fixture(name));
        ASSERT_TRUE(ref.ok);
        // The rescaled-duration sum, for the record.
        AVFormatContext* fmt = nullptr;
        ASSERT_GE(avformat_open_input(&fmt, Fixture(name).c_str(), nullptr, nullptr), 0);
        ASSERT_GE(avformat_find_stream_info(fmt, nullptr), 0);
        const AVRational tb = fmt->streams[0]->time_base;
        const int rate = fmt->streams[0]->codecpar->sample_rate;
        int64_t dur_sum = 0;
        AVPacket* pkt = av_packet_alloc();
        while (av_read_frame(fmt, pkt) >= 0) {
            dur_sum += pkt->duration;
            av_packet_unref(pkt);
        }
        av_packet_free(&pkt);
        avformat_close_input(&fmt);
        const int64_t dur_samples = av_rescale(dur_sum, int64_t(tb.num) * rate, tb.den);

        std::string err;
        const int64_t count = CountOf(name, &err);
        FfmpegDecoderWrapper w;
        ASSERT_TRUE(Open(w, name));
        const Drained d = DrainFloat(w, false);
        EXPECT_TRUE(d.reached_end);
        EXPECT_EQ(d.frames, ref.total_frames);
        EXPECT_GE(count, d.frames) << err;
        EXPECT_LT(count - d.frames, kAccessUnitAt48);
        std::printf("G3CUT %-26s time_base=%d/%d rate=%d decoded=%lld count=%lld (%+lld) rescaled_duration_sum=%lld (%+lld, %.3f%%) err=%s\n",
                    name.c_str(), tb.num, tb.den, rate, static_cast<long long>(d.frames), static_cast<long long>(count),
                    static_cast<long long>(count - d.frames), static_cast<long long>(dur_samples),
                    static_cast<long long>(dur_samples - d.frames),
                    d.frames ? 100.0 * double(dur_samples - d.frames) / double(d.frames) : 0.0, err.c_str());
    }
    // The count refuses a stream that is not TrueHD, MLP or DTS.
    std::string err;
    const auto others = ListFixtures("i7_");
    ASSERT_FALSE(others.empty());
    EXPECT_EQ(CountOf(others.front(), &err), -1);
    std::printf("G3CUT non-family %s: err=%s\n", others.front().c_str(), err.c_str());
}

/**
 * Record, for every played fixture, of the total the
 * opened source states (none for a TrueHD/MLP bit-rate estimate) and the frames it delivers.
 * "UNDERSTATES" marks a stated total below the frames delivered.
 */
TEST(FfmpegDecoderWitness, G3StatedTotalRecord) {
    std::vector<std::string> names;
    for (const char* p : {"i7_", "g3_", "g3cut_", "g3hi_", "fate_", "xll_", "master_audio_", "heaac_", "drc_"}) {
        for (const auto& n : ListFixtures(p)) names.push_back(n);
    }
    for (const auto& name : names) {
        FfmpegDecoderWrapper w;
        if (!Open(w, name)) continue;
        const auto info = w.SourceInfo();
        const Drained d = DrainFloat(w, false);
        const bool under = info.total_frames > 0 && info.total_frames < d.frames;
        std::printf("G3TOTAL %-40s codec=%-10s stated=%lld delivered=%lld diff=%+lld%s\n", name.c_str(),
                    info.codec_name.c_str(), static_cast<long long>(info.total_frames), static_cast<long long>(d.frames),
                    static_cast<long long>(info.total_frames - d.frames), under ? " UNDERSTATES" : "");
    }
}


// ── The probe floor ─────────────────────────────────────────────────────────────────

namespace {

struct FileIo {
    FILE* f = nullptr;
    int64_t size = 0;
    int seeks_to_zero = 0;  // seek-callback calls to offset 0: a rewind NOT served from the AVIO buffer
};

int FileRead(void* opaque, uint8_t* buf, int n) {
    auto* io = static_cast<FileIo*>(opaque);
    const size_t got = std::fread(buf, 1, static_cast<size_t>(n), io->f);
    return got == 0 ? AVERROR_EOF : static_cast<int>(got);
}

int64_t FileSeek(void* opaque, int64_t offset, int whence) {
    auto* io = static_cast<FileIo*>(opaque);
    if (whence == AVSEEK_SIZE) return io->size;
    if (whence == SEEK_SET && offset == 0) ++io->seeks_to_zero;
    if (fseeko(io->f, offset, whence) != 0) return AVERROR(errno);
    return ftello(io->f);
}

// The open without the retry, alone: a custom AVIO, no filename, no format, FFmpeg's default probe window, no
// retry. [with_retry] runs the wrapper's one open helper instead. Returns avformat_open_input's result;
// [seeks_to_zero_out] receives how many times the AVIO's seek callback was asked for offset 0.
int OpenOnCustomIo(const std::string& path, bool with_retry, std::string* format_out = nullptr,
                   int* seeks_to_zero_out = nullptr) {
    FileIo io;
    io.f = std::fopen(path.c_str(), "rb");
    if (!io.f) return AVERROR(ENOENT);
    fseeko(io.f, 0, SEEK_END);
    io.size = ftello(io.f);
    fseeko(io.f, 0, SEEK_SET);
    auto* buffer = static_cast<uint8_t*>(av_malloc(32 * 1024));
    AVIOContext* pb = avio_alloc_context(buffer, 32 * 1024, 0, &io, FileRead, nullptr, FileSeek);
    AVFormatContext* fmt = avformat_alloc_context();
    fmt->pb = pb;
    const int ret = with_retry ? voxmachina::ffmpeg::OpenInputWithProbeRetry(&fmt, pb)
                               : avformat_open_input(&fmt, nullptr, nullptr, nullptr);
    if (ret >= 0) {
        if (format_out) *format_out = fmt->iformat->name;
        avformat_close_input(&fmt);
    }
    av_freep(&pb->buffer);
    avio_context_free(&pb);
    std::fclose(io.f);
    if (seeks_to_zero_out) *seeks_to_zero_out = io.seeks_to_zero;
    return ret;
}

}  // namespace

/**
 * A raw TrueHD of 96 kHz 5.1 24-bit full-scale noise (14.3 Mbit/s, the most the bench encoder writes at a lawful rate;
 * it takes at most 5.1), cut so its first bytes are mid-stream: an open with the default 1 MiB probe and no filename finds no
 * format; the wrapper's one open retries once at 4 MiB, and the stream opens, decodes to its end as FFmpeg's own decode
 * does, opens with no length, counts within one access unit (80 samples at 96 kHz), and its payload walk succeeds.
 */
TEST(FfmpegDecoderWitness, G3HighRateRawStreamOpens) {
    const std::string name = "g3hi_truehd_96_51.thd";
    const int head = OpenOnCustomIo(Fixture(name), false);
    EXPECT_EQ(head, AVERROR_INVALIDDATA);
    std::string format;
    int rewinds_by_callback = -1;
    EXPECT_GE(OpenOnCustomIo(Fixture(name), true, &format, &rewinds_by_callback), 0);
    EXPECT_EQ(format, "truehd");
    EXPECT_EQ(rewinds_by_callback, 0) << "the retry's rewind is served from the AVIO buffer";

    FfmpegDecoderWrapper w;
    ASSERT_TRUE(Open(w, name));
    const auto info = w.SourceInfo();
    EXPECT_EQ(info.codec_name, "truehd");
    EXPECT_EQ(info.sample_rate_hz, 96000);
    EXPECT_EQ(info.channels, 2);  // the stereo presentation it inscribes (six declared)
    EXPECT_EQ(info.total_frames, 0);
    const Drained d = DrainFloat(w, false);
    EXPECT_TRUE(d.reached_end);
    EXPECT_EQ(d.end_reason, kEndReasonNone);
    const Reference ref = DecodeWithFfmpeg(Fixture(name));
    ASSERT_TRUE(ref.ok);
    EXPECT_EQ(d.frames, ref.total_frames);

    FfmpegDecoderWrapper wi;
    ASSERT_TRUE(Open(wi, name));
    ASSERT_TRUE(wi.IsIntegerEligible());
    const Drained di = DrainInteger(wi);
    EXPECT_TRUE(di.reached_end);
    EXPECT_EQ(di.frames, d.frames);

    std::string err;
    const int64_t count = CountOf(name, &err);
    EXPECT_GE(count, d.frames) << err;
    EXPECT_LT(count - d.frames, 2 * kAccessUnitAt48);

    uint64_t checksum = 0;
    std::string werr;
    EXPECT_TRUE(voxmachina::ffmpeg::ComputeAudioPayloadChecksum(OpenFd(Fixture(name)), &checksum, &werr)) << werr;
    std::printf("G3HI %s head_open=%d retry_format=%s ch=%d rate=%d total=%lld decoded=%lld ffmpeg=%lld integer=%lld "
                "count=%lld (%+lld) payload=%s\n",
                name.c_str(), head, format.c_str(), info.channels, info.sample_rate_hz,
                static_cast<long long>(info.total_frames), static_cast<long long>(d.frames),
                static_cast<long long>(ref.total_frames), static_cast<long long>(di.frames), static_cast<long long>(count),
                static_cast<long long>(count - d.frames), werr.empty() ? "ok" : werr.c_str());
}

/**
 * The retry's floor: a file of no format (5 MiB of noise) still fails every open (both decode opens' path, the count,
 * the payload walk), after reading up to 4 MiB; and a record of FATE's two short TrueHD files opened whole (not
 * repeated): mlp_thd_probe wants 100 chained major syncs, which a larger window cannot supply to a file that has fewer.
 */
TEST(FfmpegDecoderWitness, G3ProbeRetryFloor) {
    const std::string garbage = "garbage_5mib.bin";
    EXPECT_LT(OpenOnCustomIo(Fixture(garbage), false), 0);
    EXPECT_LT(OpenOnCustomIo(Fixture(garbage), true), 0);
    FfmpegDecoderWrapper w;
    std::string err;
    EXPECT_FALSE(w.OpenFromFd(OpenFd(Fixture(garbage)), &err));
    std::string cerr;
    EXPECT_EQ(CountOf(garbage, &cerr), -1);
    uint64_t checksum = 0;
    std::string werr;
    EXPECT_FALSE(voxmachina::ffmpeg::ComputeAudioPayloadChecksum(OpenFd(Fixture(garbage)), &checksum, &werr));
    std::printf("G3FLOOR %s open=%s count=%s walk=%s\n", garbage.c_str(), err.c_str(), cerr.c_str(), werr.c_str());

    for (const char* single : {"fate1_ticket-1726-monocut.thd", "fate1_atmos.thd"}) {
        const int head = OpenOnCustomIo(Fixture(single), false);
        const int retry = OpenOnCustomIo(Fixture(single), true);
        FfmpegDecoderWrapper ws;
        std::string serr;
        const bool opened = ws.OpenFromFd(OpenFd(Fixture(single)), &serr);
        std::printf("G3FLOOR %s head_open=%d retry_open=%d wrapper=%s %s\n", single, head, retry,
                    opened ? "opens" : "fails", serr.c_str());
        EXPECT_EQ(head < 0, retry < 0) << "a short file's result is the window's, not the file's";
    }
}

/**
 * The retry's guard: a file whose format IS found (a RIFF/WAVE) but whose header read runs past the probe buffer
 * (a 3 MiB junk chunk, then no 'fmt ') and fails with AVERROR_INVALIDDATA is NOT retried: the AVIO no longer holds
 * the probe's data from offset 0, so the helper returns the first error and never asks the seek callback for offset
 * 0 (on a network stream that seek would be served mid-stream).
 */
TEST(FfmpegDecoderWitness, G3ProbeRetrySkipsHeaderFailurePastBuffer) {
    const std::string name = "g3hdr_wav_fmt_past_buffer.wav";
    const int head = OpenOnCustomIo(Fixture(name), false);
    int rewinds_by_callback = -1;
    const int helper = OpenOnCustomIo(Fixture(name), true, nullptr, &rewinds_by_callback);
    EXPECT_EQ(head, AVERROR_INVALIDDATA);
    EXPECT_EQ(helper, head) << "the first error stands";
    EXPECT_EQ(rewinds_by_callback, 0) << "no retry, so no rewind to 0 through the seek callback";
    std::printf("G3HDR %s head_open=%d helper_open=%d callback_rewinds=%d\n", name.c_str(), head, helper,
                rewinds_by_callback);
}


/**
 * The effect of the option table (TA1): for each "drcfate_" fixture (FFmpeg FATE's broadcast AC-3 and E-AC-3,
 * which carry dynamic-range words), FFmpeg's own decode with drc_scale=1 DIFFERS from its decode with drc_scale=0, and
 * the wrapper's float output equals the drc_scale=0 decode sample for sample.
 * TA2: an AC-3 or E-AC-3 film track plays with its dynamic range as mastered, never squeezed by the decoder's default
 * compression. TA3: the option table turns the decoder's dynamic-range compression off. The "drc_" fixtures carry no DRC words (their on and off decodes are
 * equal), so they could not see the option; these can.
 */
TEST(FfmpegDecoderWitness, DrcScaleOffOnRealDrcStreams) {
    const auto names = ListFixtures("drcfate_");
    ASSERT_FALSE(names.empty());
    for (const auto& name : names) {
        SCOPED_TRACE(name);
        const Reference off = DecodeWithFfmpeg(Fixture(name), "0");
        const Reference on = DecodeWithFfmpeg(Fixture(name), "1");
        ASSERT_TRUE(off.ok);
        ASSERT_TRUE(on.ok);
        ASSERT_FALSE(off.float_before_change.empty());
        const bool on_differs = on.float_before_change.size() != off.float_before_change.size() ||
            std::memcmp(on.float_before_change.data(), off.float_before_change.data(),
                        off.float_before_change.size() * sizeof(float)) != 0;
        EXPECT_TRUE(on_differs) << "this fixture carries no DRC words";
        FfmpegDecoderWrapper w;
        ASSERT_TRUE(Open(w, name));
        const Drained d = DrainFloat(w, true);
        ASSERT_EQ(d.pcm.size(), off.float_before_change.size());
        const bool equal_off = std::memcmp(d.pcm.data(), off.float_before_change.data(), d.pcm.size() * sizeof(float)) == 0;
        EXPECT_TRUE(equal_off);
        std::printf("DRCFATE %-44s codec=%s frames=%lld on_differs=%s wrapper==drc_off=%s\n", name.c_str(),
                    off.codec.c_str(), static_cast<long long>(d.frames), on_differs ? "yes" : "NO",
                    equal_off ? "yes" : "NO");
    }
}

/**
 * One arm at a time (TA1): each "change_only_<arm>_" fixture changes exactly ONE property of its decoded frames
 * part-way (FFmpeg's own decode shows it: "depth" the raw depth alone, "format" the sample format alone, "rate" the
 * rate alone, frame and context), and the wrapper ends there with the shape-change reason after exactly the frames
 * before the change, on each lane it opens. (ShapeChangeEndsTheStreamThere also runs these, being "change_" files.)
 * TA2: a file whose depth, sample format or rate changes part-way plays up to the change and ends there with
 * "File could not be decoded [E03]", never converting the rest. TA3: each of FrameMatchesBaseline's
 * format and raw-depth comparisons is the ONLY one a fixture trips, so deleting either fails a case.
 */
TEST(FfmpegDecoderWitness, ShapeChangeOneArmAtATime) {
    const auto names = ListFixtures("change_only_");
    ASSERT_FALSE(names.empty());
    for (const auto& name : names) {
        SCOPED_TRACE(name);
        const std::string arm = name.substr(12, name.find('_', 12) - 12);
        const Reference ref = DecodeWithFfmpeg(Fixture(name));
        ASSERT_TRUE(ref.ok);
        const int change = ref.first_change_index();
        ASSERT_GT(change, 0);
        const Shape& a = ref.shapes[0];
        const Shape& b = ref.shapes[change];
        EXPECT_EQ(a.channels, b.channels);
        EXPECT_EQ(a.mask, b.mask);
        if (arm == "depth") {
            EXPECT_EQ(a.format, b.format);
            EXPECT_EQ(a.rate, b.rate);
            EXPECT_EQ(a.ctx_rate, b.ctx_rate);
            EXPECT_NE(a.raw_bits, b.raw_bits);
        } else if (arm == "format") {
            EXPECT_NE(a.format, b.format);
            EXPECT_EQ(a.rate, b.rate);
            EXPECT_EQ(a.ctx_rate, b.ctx_rate);
            EXPECT_EQ(a.raw_bits, b.raw_bits);
        } else if (arm == "rate") {
            EXPECT_EQ(a.format, b.format);
            EXPECT_EQ(a.raw_bits, b.raw_bits);
            EXPECT_NE(a.ctx_rate, b.ctx_rate);
        } else {
            FAIL() << "unknown arm " << arm;
        }
        const int64_t before = ref.frames_before_change();
        for (int lane = 0; lane < 2; ++lane) {
            FfmpegDecoderWrapper w;
            ASSERT_TRUE(Open(w, name));
            if (lane == 1 && !w.IsIntegerEligible()) continue;
            const Drained d = lane == 1 ? DrainInteger(w) : DrainFloat(w, false);
            EXPECT_TRUE(d.reached_end);
            EXPECT_EQ(d.end_reason, kEndReasonShapeChanged);
            EXPECT_EQ(d.frames, before);
            std::printf("ONEARM %-40s arm=%s lane=%s first=[%s] change@%d=[%s] before=%lld got=%lld reason=%d\n",
                        name.c_str(), arm.c_str(), lane == 1 ? "integer" : "float", Describe(a).c_str(), change,
                        Describe(b).c_str(), static_cast<long long>(before), static_cast<long long>(d.frames),
                        d.end_reason);
        }
    }
}

// ── The DTS-HD count ──────────────────────────────────

namespace {

/**
 * One cut of [src] from [offset] to its end, written beside the fixtures; with [align], from the first core sync
 * word (7FFE8001) at or after [offset], as a frame-accurate splitter cuts. [offset] is moved to the cut's start.
 */
std::string WriteCut(const std::string& src, size_t& offset, bool align) {
    std::ifstream in(Fixture(src), std::ios::binary);
    std::vector<char> b((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
    if (align) {
        static const char kSync[4] = {0x7f, static_cast<char>(0xfe), static_cast<char>(0x80), 0x01};
        const auto it = std::search(b.begin() + static_cast<std::ptrdiff_t>(std::min(offset, b.size())), b.end(),
                                    kSync, kSync + 4);
        offset = static_cast<size_t>(it - b.begin());
    }
    const std::string path = FixtureDir() + "/../cut_tmp.dts";
    std::ofstream out(path, std::ios::binary | std::ios::trunc);
    if (offset < b.size()) out.write(b.data() + offset, static_cast<std::streamsize>(b.size() - offset));
    return path;
}

/**
 * One DTS file counted against its decode. The count's unit is the parser's, which reads a core-led frame at the
 * core's rate (FFmpeg n7.1 dca_parser.c:269-270, rescaled at :337 to the rate the parser's context took first) while
 * the decoder outputs the XLL or X96 rate; so the count must EQUAL the frames decoded at the rate the open reports
 * (the rate the scan stores and divides by), sample for sample: every caller is a whole file or a cut at a core sync
 * word, which holds whole units only. Returns the count (-1: refused). [must_count]: the count must succeed.
 */
int64_t CheckDtsCount(const std::string& name, bool must_count, const char* tag) {
    const Reference ref = DecodeWithFfmpeg(Fixture(name));
    EXPECT_TRUE(ref.ok) << name;
    if (!ref.ok || ref.shapes.empty()) return -1;
    FfmpegDecoderWrapper w;
    EXPECT_TRUE(Open(w, name)) << name;
    const auto info = w.SourceInfo();
    const Drained d = DrainFloat(w, false);
    EXPECT_TRUE(d.reached_end) << name;
    EXPECT_EQ(d.frames, ref.total_frames) << name;
    EXPECT_EQ(info.sample_rate_hz, ref.shapes[0].rate) << name << ": the rate the scan divides by is the decoded rate";
    std::string err;
    const int64_t count = CountOf(name, &err);
    if (must_count) EXPECT_GT(count, 0) << name << ": " << err;
    if (count > 0) EXPECT_EQ(count, ref.total_frames) << name << ": the count is the decoded length, exactly";
    const long long stored_ms = count > 0 && info.sample_rate_hz > 0 ? count * 1000LL / info.sample_rate_hz : 0;
    const long long true_ms = info.sample_rate_hz > 0 ? ref.total_frames * 1000LL / info.sample_rate_hz : 0;
    std::printf("%s %-40s codec=%s profile=%d rate=%d ch=%d stated=%lld decoded=%lld ffmpeg=%lld unit=%d count=%lld "
                "(%+lld) stored_ms=%lld true_ms=%lld err=%s\n",
                tag, name.c_str(), info.codec_name.c_str(), info.profile, info.sample_rate_hz, info.channels,
                static_cast<long long>(info.total_frames), static_cast<long long>(d.frames),
                static_cast<long long>(ref.total_frames), ref.max_frame_samples, static_cast<long long>(count),
                static_cast<long long>(count > 0 ? count - ref.total_frames : 0), stored_ms, true_ms, err.c_str());
    return count;
}

}  // namespace

/**
 * FFmpeg's master_audio_7.1_24bit.dts (raw DTS-HD MA, as mkvextract and tsMuxeR write it) opens
 * with no length (the decoder zeroes the bit rate, so FFmpeg estimates none) and counts to exactly the 600,064 frames
 * it decodes. Red under: dropping the end-of-file tail rule (the last frame, cut by the flush with no parser, fails the
 * walk or goes uncounted, 512 short); the reparse cannot show here (48 kHz MA over a 48 kHz core: one rate).
 */
TEST(FfmpegDecoderWitness, DtsHdCountMasterAudio) {
    const std::string name = "master_audio_7.1_24bit.dts";
    FfmpegDecoderWrapper w;
    ASSERT_TRUE(Open(w, name));
    EXPECT_EQ(w.SourceInfo().total_frames, 0) << "the finding: no stated length";
    EXPECT_EQ(w.SourceInfo().profile, 60);
    const int64_t count = CheckDtsCount(name, true, "DTSCOUNT");
    EXPECT_EQ(count, 600064);
}

/**
 * Every FFmpeg XLL vector stripped to a raw stream ("rawdts_*", bench ffmpeg "-c:a copy -f dts" of the "xll_*.dtshd"),
 * among them the 96 kHz MA over a 48 kHz core (x96, 71_24_96) and the 192 kHz ones: each that opens with no length
 * counts to exactly its decoded frames at its decoded rate. Red under: deleting the reparse (the units the parser cut
 * before stream info decoded a frame count at the core's 48 kHz, half a 96 kHz unit and a quarter of a 192 kHz one,
 * so those counts come out short), and dropping "dts" from the count's demuxer list (every count here is refused). Of the single files only the x96 is long enough for FFmpeg's content probe (bench ffprobe on a pipe);
 * "rawdts_*_x8.dts" repeats each file eight times whole, as the "_x8" fixtures do, so every vector opens.
 */
TEST(FfmpegDecoderWitness, DtsHdCountRawXllVectors) {
    const auto names = ListFixtures("rawdts_");
    ASSERT_FALSE(names.empty());
    int no_length = 0;
    bool saw_high_rate = false;
    bool saw_x96 = false;
    for (const auto& name : names) {
        SCOPED_TRACE(name);
        FfmpegDecoderWrapper w;
        if (!Open(w, name)) continue;
        std::string format;
        ASSERT_GE(OpenOnCustomIo(Fixture(name), true, &format), 0);
        EXPECT_EQ(format, "dts") << "FFmpeg's raw DTS demuxer";
        const bool stated = w.SourceInfo().total_frames > 0;
        if (!stated) ++no_length;
        if (!stated && w.SourceInfo().sample_rate_hz > 48000) saw_high_rate = true;
        const int64_t count = CheckDtsCount(name, !stated, "DTSCOUNT");
        if (name == "rawdts_xll_x96_51_24_96_1509.dts") {
            EXPECT_FALSE(stated) << "the x96 vector states no length";
            EXPECT_EQ(w.SourceInfo().sample_rate_hz, 96000);
            EXPECT_GT(count, 0) << "the x96 vector is counted";
            saw_x96 = true;
        }
    }
    EXPECT_GE(no_length, 10) << "the single x96 and the nine _x8 files open with no length";
    EXPECT_TRUE(saw_high_rate) << "a raw MA above its core's rate was counted";
    EXPECT_TRUE(saw_x96);
}

/**
 * The nine "xll_*.dtshd" containers, opened under FFmpeg's "dtshd" demuxer: each opens, states its own length (the
 * container's, so the scan's gate never asks for a count), and its count, admitted under "dtshd", returns and equals
 * its decoded frames exactly, also at 96 and 192 kHz. Red under: dropping "dtshd" from the count's demuxer list (every
 * count here is refused), deleting the reparse (the 96 and 192 kHz counts come out short).
 */
TEST(FfmpegDecoderWitness, DtsHdCountDtshdContainers) {
    const auto names = ListFixtures("xll_");
    ASSERT_EQ(names.size(), 9u) << "FFmpeg's nine XLL vectors";
    for (const auto& name : names) {
        SCOPED_TRACE(name);
        std::string format;
        ASSERT_GE(OpenOnCustomIo(Fixture(name), true, &format), 0);
        EXPECT_EQ(format, "dtshd");
        FfmpegDecoderWrapper w;
        ASSERT_TRUE(Open(w, name));
        EXPECT_GT(w.SourceInfo().total_frames, 0) << "the container states its length";
        CheckDtsCount(name, true, "DTSCOUNT-DTSHD");
    }
}

/**
 * The raw DTS-HD MA split frame-accurately (cut at a core sync word, as a per-track splitter cuts) at 3/11 and 7/11
 * (both open and decode whole through the wrapper): the count equals FFmpeg's decode of the cut exactly. Red under:
 * dropping the end-of-file tail rule (as DtsHdCountMasterAudio).
 */
TEST(FfmpegDecoderWitness, DtsHdCountAlignedCuts) {
    for (const std::string src : {"master_audio_7.1_24bit.dts"}) {
        std::ifstream in(Fixture(src), std::ios::binary | std::ios::ate);
        ASSERT_TRUE(in.good()) << src;
        const size_t size = static_cast<size_t>(in.tellg());
        for (int k : {3, 7}) {
            size_t offset = size * static_cast<size_t>(k) / 11;
            WriteCut(src, offset, true);
            const std::string cut = "../cut_tmp.dts";  // WriteCut's file, beside the fixtures
            SCOPED_TRACE(src + " k=" + std::to_string(k));
            FfmpegDecoderWrapper w;
            ASSERT_TRUE(Open(w, cut));
            EXPECT_EQ(w.SourceInfo().total_frames, 0);
            CheckDtsCount(cut, true, ("DTSCUT k=" + std::to_string(k)).c_str());
        }
    }
}

/**
 * This core-only DTS ("i7_dts_core.dts", a fixed bit-rate code) states its length (its bit rate gives FFmpeg its
 * estimate), so the scan's gate does not count it; a core whose bit-rate code is open, variable or lossless states
 * none and is counted like a Master Audio. Its count is its decoded length exactly. AC-3, E-AC-3 and AAC are refused.
 */
TEST(FfmpegDecoderWitness, DtsCoreStatesItsLengthAndOthersRefused) {
    const std::string core = "i7_dts_core.dts";
    FfmpegDecoderWrapper w;
    ASSERT_TRUE(Open(w, core));
    EXPECT_GT(w.SourceInfo().total_frames, 0) << "a core-only DTS states a length";
    EXPECT_GT(w.SourceInfo().duration_us, 0);
    EXPECT_NE(w.SourceInfo().profile, 60);
    CheckDtsCount(core, false, "DTSCORE");
    for (const char* other : {"i7_ac3_51.ac3", "i7_eac3_20.eac3", "i7_aac_lc_adts.aac"}) {
        std::string err;
        EXPECT_EQ(CountOf(other, &err), -1) << other;
        std::printf("DTSCORE refused %s: %s\n", other, err.c_str());
    }
}

/**
 * A DTS-HD MA in Matroska with no Segment Duration ("mkadts_master_audio_noduration.mka": FFmpeg's master_audio_7.1_
 * 24bit.dts remuxed by the bench FFmpeg 9.1 to a pipe, "-c:a copy -f matroska pipe:1", so the muxer never seeks back to
 * write Duration; ffprobe reads duration N/A): it opens under "matroska,webm" as a Master Audio with no length, so the
 * scan's gate would ask for a count, and plays to its end as FFmpeg decodes it; the count refuses it (a byte seek under
 * Matroska bypasses the demuxer's own seek), so it keeps no length, as before. Red under: dropping the demuxer check
 * (the count returns).
 */
TEST(FfmpegDecoderWitness, DtsHdInMatroskaIsNotCounted) {
    const std::string name = "mkadts_master_audio_noduration.mka";
    std::string format;
    ASSERT_GE(OpenOnCustomIo(Fixture(name), true, &format), 0);
    EXPECT_EQ(format, "matroska,webm");
    FfmpegDecoderWrapper w;
    ASSERT_TRUE(Open(w, name));
    const auto info = w.SourceInfo();
    EXPECT_EQ(info.codec_name, "dca");
    EXPECT_EQ(info.profile, 60);
    EXPECT_EQ(info.total_frames, 0) << "no length: the scan's gate would ask for a count";
    const Drained d = DrainFloat(w, false);
    EXPECT_TRUE(d.reached_end);
    const Reference ref = DecodeWithFfmpeg(Fixture(name));
    ASSERT_TRUE(ref.ok);
    EXPECT_EQ(d.frames, ref.total_frames);
    std::string err;
    EXPECT_EQ(CountOf(name, &err), -1);
    EXPECT_EQ(err, "ffmpeg_count_dts_not_raw_demuxer");
    std::printf("MKADTS %s format=%s codec=%s profile=%d rate=%d stated=%lld decoded=%lld ffmpeg=%lld count_err=%s\n",
                name.c_str(), format.c_str(), info.codec_name.c_str(), info.profile, info.sample_rate_hz,
                static_cast<long long>(info.total_frames), static_cast<long long>(d.frames),
                static_cast<long long>(ref.total_frames), err.c_str());
}

/**
 * A raw TrueHD truncated mid-unit, as an interrupted copy leaves it: "g3_truehd_48_20.thd" cut halfway into the access
 * unit that crosses its middle (the units walked by their header's length, 12 bits of 16-bit words, which must tile
 * the file). The count returns, at least the frames the wrapper decodes and at most one access unit over them (the
 * torn unit counted whole), never under; so the stored length is never shorter than what plays. Red under: a count
 * that drops the flushed torn unit and one more (under), or one that adds a unit per packet past the parser's (over
 * by more than one).
 */
TEST(FfmpegDecoderWitness, G3TruncatedRawStreamCount) {
    const std::string src = "g3_truehd_48_20.thd";
    std::ifstream in(Fixture(src), std::ios::binary);
    std::vector<char> b((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
    ASSERT_GT(b.size(), 4u);
    size_t pos = 0;
    size_t cut = 0;
    size_t torn_len = 0;
    while (pos + 2 <= b.size()) {
        const size_t len = (((static_cast<size_t>(static_cast<unsigned char>(b[pos])) & 0x0f) << 8) |
                            static_cast<unsigned char>(b[pos + 1])) * 2;
        ASSERT_GT(len, 4u) << "unit at " << pos;
        if (cut == 0 && pos + len > b.size() / 2) {
            cut = pos + len / 2;
            torn_len = len;
        }
        pos += len;
    }
    ASSERT_EQ(pos, b.size()) << "the unit walk tiles the file";
    ASSERT_GT(cut, 0u);
    const std::string name = "../cut_tmp_head.thd";  // beside the fixtures, under no fixture prefix
    {
        std::ofstream out(Fixture(name), std::ios::binary | std::ios::trunc);
        out.write(b.data(), static_cast<std::streamsize>(cut));
    }
    FfmpegDecoderWrapper w;
    ASSERT_TRUE(Open(w, name));
    EXPECT_EQ(w.SourceInfo().total_frames, 0);
    const Drained d = DrainFloat(w, false);
    EXPECT_TRUE(d.reached_end);
    ASSERT_GT(d.frames, 0);
    std::string err;
    const int64_t count = CountOf(name, &err);
    ASSERT_GT(count, 0) << err;
    EXPECT_GE(count, d.frames) << "never under what plays";
    EXPECT_LE(count - d.frames, kAccessUnitAt48) << "at most the torn unit over";
    const Reference ref = DecodeWithFfmpeg(Fixture(name));
    std::printf("G3TRUNC %s cut=%zu of %zu (torn unit of %zu bytes, cut %zu in) decoded=%lld ffmpeg=%lld count=%lld "
                "(%+lld) err=%s\n",
                src.c_str(), cut, b.size(), torn_len, torn_len / 2, static_cast<long long>(d.frames),
                static_cast<long long>(ref.ok ? ref.total_frames : -1), static_cast<long long>(count),
                static_cast<long long>(count - d.frames), err.c_str());
}

/*
 * TTA, TAK and Musepack (SV7, SV8) through the shipped wrapper.
 * Fixtures "lv_<codec>_<source>" carry NO extension, so neither the wrapper (which opens with no name at all,
 * ffmpeg_open_input.h) nor the reference decode here is handed a name hint: each format is found by its content.
 *   lv_tta_inside        FATE lossless-audio/inside.tta             (FATE fate-lossless-tta: CRC=0xb2b8b6d9)
 *   lv_tak_luckynight    FATE lossless-audio/luckynight-partial.tak (FATE fate-lossless-tak: CRC=0x4ec0971f)
 *   lv_mpc7_inside       FATE musepack/inside-mp7.mpc
 *   lv_mpc8_inside       FATE musepack/inside-mp8.mpc
 * Each: opens by content with the right demuxer and decoder, gives an integer format, states a length, decodes to its
 * end through the integer lane sample for sample equal to FFmpeg's own decode of the same file through the plain API
 * (and, for TTA and TAK, to FATE's own CRC: adler32 from 1 of the s16le output, the crc muxer's), plays to its end
 * through the float lane frame for frame, and seeks: the tail after a mid-file seek starts on the target, to the sample
 * (all four containers state exact times), and plays to its end, bit-equal to the same span of the whole decode for the
 * two lossless formats (Musepack's synthesis filter carries state across frames, so its tail is recorded, not pinned
 * here; LesserVoicesSv8SeekResumesOnItsTarget and the SV7 family seek pin it).
 */
namespace {

/** FFmpeg's own decode through the plain API, each sample as the integer lane states it at [bit_depth]. */
std::vector<int32_t> FfmpegIntegerValues(const std::string& path, int bit_depth, int* max_frame_samples) {
    std::vector<int32_t> v;
    *max_frame_samples = 0;
    AVFormatContext* fmt = nullptr;
    if (avformat_open_input(&fmt, path.c_str(), nullptr, nullptr) < 0) return v;
    if (avformat_find_stream_info(fmt, nullptr) < 0) {
        avformat_close_input(&fmt);
        return v;
    }
    const int idx = av_find_best_stream(fmt, AVMEDIA_TYPE_AUDIO, -1, -1, nullptr, 0);
    if (idx < 0) {
        avformat_close_input(&fmt);
        return v;
    }
    const AVCodec* codec = avcodec_find_decoder(fmt->streams[idx]->codecpar->codec_id);
    AVCodecContext* ctx = avcodec_alloc_context3(codec);
    avcodec_parameters_to_context(ctx, fmt->streams[idx]->codecpar);
    if (avcodec_open2(ctx, codec, nullptr) < 0) {
        avcodec_free_context(&ctx);
        avformat_close_input(&fmt);
        return v;
    }
    AVPacket* pkt = av_packet_alloc();
    AVFrame* frame = av_frame_alloc();
    bool flushing = false;
    for (;;) {
        int ret = avcodec_receive_frame(ctx, frame);
        if (ret == AVERROR(EAGAIN)) {
            if (flushing) break;
            ret = av_read_frame(fmt, pkt);
            if (ret < 0) {
                avcodec_send_packet(ctx, nullptr);
                flushing = true;
                continue;
            }
            if (pkt->stream_index == idx) avcodec_send_packet(ctx, pkt);
            av_packet_unref(pkt);
            continue;
        }
        if (ret == AVERROR_EOF) break;
        if (ret < 0) continue;
        const int ch = frame->ch_layout.nb_channels;
        const auto f = static_cast<AVSampleFormat>(frame->format);
        const bool planar = av_sample_fmt_is_planar(f) != 0;
        const AVSampleFormat packed = av_get_packed_sample_fmt(f);
        *max_frame_samples = std::max(*max_frame_samples, frame->nb_samples);
        for (int i = 0; i < frame->nb_samples; ++i) {
            for (int c = 0; c < ch; ++c) {
                const uint8_t* base = planar ? frame->extended_data[c] : frame->data[0];
                const int at = planar ? i : i * ch + c;
                int32_t s = 0;
                switch (packed) {
                    case AV_SAMPLE_FMT_U8: s = static_cast<int32_t>(base[at]) - 128; break;
                    case AV_SAMPLE_FMT_S16: s = reinterpret_cast<const int16_t*>(base)[at]; break;
                    case AV_SAMPLE_FMT_S32: s = reinterpret_cast<const int32_t*>(base)[at] >> (32 - bit_depth); break;
                    default: s = INT32_MIN; break;  // not an integer format: never equal
                }
                v.push_back(s);
            }
        }
        av_frame_unref(frame);
    }
    av_frame_free(&frame);
    av_packet_free(&pkt);
    avcodec_free_context(&ctx);
    avformat_close_input(&fmt);
    return v;
}

/** The crc muxer's value over FFmpeg's s16le output: adler32 from 1; a deeper sample keeps its top 16 bits. */
uint32_t Adler32OfS16(const std::vector<int32_t>& values, int bit_depth) {
    std::vector<uint8_t> s16(values.size() * 2);
    for (size_t i = 0; i < values.size(); ++i) {
        const int16_t x = static_cast<int16_t>(bit_depth > 16 ? (values[i] >> (bit_depth - 16)) : values[i]);
        std::memcpy(s16.data() + i * 2, &x, 2);
    }
    return static_cast<uint32_t>(av_adler32_update(1, s16.data(), s16.size()));
}

void CheckLesserVoice(const std::string& name, const char* codec, const char* container, bool lossless,
                      uint32_t fate_crc) {
    SCOPED_TRACE(name);
    ASSERT_EQ(name.find('.'), std::string::npos) << "a fixture with an extension would hand FFmpeg a name hint";
    FfmpegDecoderWrapper w;
    ASSERT_TRUE(Open(w, name));
    const auto info = w.SourceInfo();
    EXPECT_EQ(info.codec_name, codec);
    EXPECT_EQ(info.container_format, container);
    EXPECT_GT(info.bit_depth, 0);
    EXPECT_TRUE(info.duration_us > 0 || info.total_frames > 0) << "states a length";
    ASSERT_TRUE(w.IsIntegerEligible()) << "an integer sample format";

    const Drained whole = DrainInteger(w);
    EXPECT_TRUE(whole.reached_end);
    EXPECT_EQ(whole.end_reason, kEndReasonNone);
    ASSERT_GT(whole.frames, 0);
    const int bps = BytesPerSample(info.bit_depth);
    const std::vector<int32_t> ours = SampleValues(whole.bytes, bps);
    int max_frame = 0;
    const std::vector<int32_t> theirs = FfmpegIntegerValues(Fixture(name), info.bit_depth, &max_frame);
    EXPECT_EQ(ours.size(), static_cast<size_t>(whole.frames) * static_cast<size_t>(info.channels));
    const bool equal = ours == theirs;
    EXPECT_TRUE(equal) << "the integer lane equals FFmpeg's own decode, sample for sample";
    uint32_t crc = 0;
    if (fate_crc != 0) {
        crc = Adler32OfS16(ours, info.bit_depth);
        EXPECT_EQ(crc, fate_crc) << "FATE's CRC of FFmpeg's s16le decode";
    }

    FfmpegDecoderWrapper wf;
    ASSERT_TRUE(Open(wf, name));
    const Drained fw = DrainFloat(wf, false);
    EXPECT_TRUE(fw.reached_end);
    EXPECT_EQ(fw.end_reason, kEndReasonNone);
    EXPECT_EQ(fw.frames, whole.frames);

    std::string err;
    const int64_t seek_to = whole.frames / 2 + 7;
    ASSERT_TRUE(w.SeekToFrame(seek_to, &err)) << err;
    const Drained after = DrainInteger(w);
    EXPECT_TRUE(after.reached_end);
    EXPECT_EQ(after.end_reason, kEndReasonNone);
    EXPECT_GT(after.frames, 0);
    const int64_t landed = whole.frames - after.frames;  // the frame the delivered tail starts at
    EXPECT_EQ(landed, seek_to) << "resumes on its target, to the sample (cure round 2's in-frame trim)";
    const size_t frame_bytes = static_cast<size_t>(info.channels * bps);
    const size_t from = static_cast<size_t>(std::max<int64_t>(landed, 0)) * frame_bytes;
    const bool tail_equal = landed >= 0 && from + after.bytes.size() <= whole.bytes.size() &&
        std::equal(after.bytes.begin(), after.bytes.end(), whole.bytes.begin() + static_cast<std::ptrdiff_t>(from));
    if (lossless) EXPECT_TRUE(tail_equal) << "the tail after the seek equals the whole decode's";
    ASSERT_TRUE(wf.SeekToFrame(seek_to, &err)) << err;
    const Drained fs = DrainFloat(wf, false);
    EXPECT_TRUE(fs.reached_end);
    EXPECT_EQ(fs.frames, after.frames);

    std::printf("LV %-18s codec=%s container=%s ch=%d rate=%d bits=%d stated=%lld (%lld us) decoded=%lld ffmpeg=%s "
                "crc=0x%08x%s float=%lld seek(%lld)->landed %lld tail=%s max_frame=%d\n",
                name.c_str(), info.codec_name.c_str(), info.container_format.c_str(), info.channels,
                info.sample_rate_hz, info.bit_depth, static_cast<long long>(info.total_frames),
                static_cast<long long>(info.duration_us), static_cast<long long>(whole.frames),
                equal ? "equal" : "DIFFERS", crc,
                fate_crc == 0 ? " (no FATE crc)" : (crc == fate_crc ? " equal" : " DIFFERS"),
                static_cast<long long>(fw.frames), static_cast<long long>(seek_to), static_cast<long long>(landed),
                tail_equal ? "equal" : "differs", max_frame);
}

}  // namespace

TEST(FfmpegDecoderWitness, LesserVoicesTta) { CheckLesserVoice("lv_tta_inside", "tta", "tta", true, 0xb2b8b6d9u); }
TEST(FfmpegDecoderWitness, LesserVoicesTak) { CheckLesserVoice("lv_tak_luckynight", "tak", "tak", true, 0x4ec0971fu); }
TEST(FfmpegDecoderWitness, LesserVoicesMusepackSv7) { CheckLesserVoice("lv_mpc7_inside", "mpc7", "mpc", false, 0); }
TEST(FfmpegDecoderWitness, LesserVoicesMusepackSv8) { CheckLesserVoice("lv_mpc8_inside", "mpc8", "mpc8", false, 0); }

/**
 * Musepack against FATE's own references, by FATE's own rule ("oneoff", tests/fate-run.sh: s16le, every sample within
 * 1, sizes equal). fate-musepack7 is the whole decode of inside-mp7.mpc ("lvref_mp7": inside-mp7.pcm); fate-musepack8
 * is inside-mp8.mpc decoded with "-ss 8.4" ("lvref_mp8": inside-mp8.pcm), so it is held against the wrapper's last
 * frames of that length, and the frame it starts at is recorded beside 8.4 s.
 */
TEST(FfmpegDecoderWitness, LesserVoicesMusepackFateReferences) {
    struct Ref { const char* vector; const char* reference; bool whole; };
    for (const Ref r : {Ref{"lv_mpc7_inside", "lvref_mp7", true}, Ref{"lv_mpc8_inside", "lvref_mp8", false}}) {
        SCOPED_TRACE(r.vector);
        std::ifstream in(Fixture(r.reference), std::ios::binary);
        const std::vector<uint8_t> ref_bytes((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
        ASSERT_FALSE(ref_bytes.empty());
        const std::vector<int32_t> ref = SampleValues(ref_bytes, 2);
        FfmpegDecoderWrapper w;
        ASSERT_TRUE(Open(w, r.vector));
        const auto info = w.SourceInfo();
        ASSERT_EQ(info.bit_depth, 16);
        const Drained d = DrainInteger(w);
        ASSERT_TRUE(d.reached_end);
        const std::vector<int32_t> ours = SampleValues(d.bytes, 2);
        if (r.whole) EXPECT_EQ(ours.size(), ref.size()) << "FATE's size rule: the whole decode is the reference's length";
        ASSERT_GE(ours.size(), ref.size());
        const size_t from = ours.size() - ref.size();
        int max_diff = 0;
        for (size_t i = 0; i < ref.size(); ++i) max_diff = std::max(max_diff, std::abs(ours[from + i] - ref[i]));
        EXPECT_LE(max_diff, 1) << "FATE's oneoff rule";
        const int64_t start_frame = static_cast<int64_t>(from) / info.channels;
        std::printf("LVFATE %s vs %s: ours %zu samples, ref %zu, compared from frame %lld (%.4f s), maxdiff %d\n",
                    r.vector, r.reference, ours.size(), ref.size(), static_cast<long long>(start_frame),
                    static_cast<double>(start_frame) / info.sample_rate_hz, max_diff);
    }
}

// ── The seek cure ────────
/*
 * A seek is measured against the whole decode of the same handle's lane: after SeekToFrame(target) the tail is drained
 * to its end, and the frame it starts at is landed = whole - tail (every fixture here plays to its end both ways). The
 * landing is then checked by content: "converge" is the first frame of the tail from which every later sample equals
 * the whole decode at that landing, so 0 means the tail is the whole decode's own frames from [landed], bit for bit.
 * On the integer lane each chunk's presentation time is also checked against target + the frames delivered before it
 * (the wrapper stamps a chunk from its running count, so this pins the count the trim leaves behind).
 * The cure: one predicate names the four bare-stream demuxers,
 * FFmpeg's "tta", "tak", "mpc" (SV7) and "mpc8" (SV8), by demuxer, not codec. For those four alone the request is rounded down (SV8 also never asks below its
 * third index entry, else 0), the discard places a frame with no pts by the count re-anchored since the seek, and the
 * first frame kept, when placed before the target, gives up its leading (target - position) frames, so the seek
 * resumes on its target to the sample. Every other format seeks exactly as at base: the same landing, the same tail
 * bytes and the same chunk stamps as base's wrapper gave for the same calls (lvseek_base_cure4.txt), a TTA stream
 * inside Matroska among them.
 */
namespace {

/** One lane's whole output as bytes, whether it is the integer lane, and its frame size in bytes. */
struct LaneOutput {
    Drained d;
    bool integer = false;
    size_t frame_bytes = 0;
    int64_t pts_mismatch_at = -1;  // integer lane after a seek: delivered-frames offset of the first chunk mis-stamped
    int64_t pts_mismatch_us = 0;   // that chunk's stamp minus its true time
    uint64_t stamps_hash = 0;      // integer lane: FNV-1a over every chunk's presentation time, in order (0: none)
};

void HashStamp(uint64_t& h, int64_t v) {
    if (h == 0) h = 1469598103934665603ULL;
    for (int i = 0; i < 8; ++i) {
        h ^= static_cast<uint64_t>(v >> (8 * i)) & 0xFF;
        h *= 1099511628211ULL;
    }
}

/**
 * Drains [w]'s lane to its end. With [seek_target] >= 0 on the integer lane, checks each chunk's presentation time
 * against av_rescale(seek_target + frames delivered before it, 1e6, rate), the wrapper's own formula.
 */
LaneOutput DrainLane(FfmpegDecoderWrapper& w, int64_t seek_target = -1) {
    LaneOutput o;
    const auto& info = w.SourceInfo();
    o.integer = w.IsIntegerEligible();
    if (o.integer) {
        o.frame_bytes = static_cast<size_t>(info.channels * BytesPerSample(info.bit_depth));
        FfmpegIntegerDecodeChunk chunk;
        for (int guard = 0; guard < 2000000; ++guard) {
            std::string err;
            if (!w.ReadFramesInteger(4096, &chunk, &err)) {
                if (++o.d.read_failures > 64) break;
                continue;
            }
            if (seek_target >= 0 && chunk.frame_count > 0 && o.pts_mismatch_at < 0 && info.sample_rate_hz > 0) {
                const int64_t expect = av_rescale(seek_target + o.d.frames, 1000000LL, info.sample_rate_hz);
                if (chunk.presentation_time_us != expect) {
                    o.pts_mismatch_at = o.d.frames;
                    o.pts_mismatch_us = chunk.presentation_time_us - expect;
                }
            }
            if (chunk.frame_count > 0) HashStamp(o.stamps_hash, chunk.presentation_time_us);
            o.d.frames += chunk.frame_count;
            o.d.bytes.insert(o.d.bytes.end(), chunk.pcm_bytes.begin(), chunk.pcm_bytes.end());
            if (chunk.end_of_stream) {
                o.d.reached_end = true;
                break;
            }
        }
        o.d.end_reason = w.EndReason();
    } else {
        o.d = DrainFloat(w, true);
        const auto* p = reinterpret_cast<const uint8_t*>(o.d.pcm.data());
        o.d.bytes.assign(p, p + o.d.pcm.size() * sizeof(float));
        o.frame_bytes = static_cast<size_t>(info.channels) * sizeof(float);
    }
    return o;
}

/** The float lane's whole output (kept as bytes too), whatever the lane DrainLane would pick. */
LaneOutput DrainFloatLane(FfmpegDecoderWrapper& w) {
    LaneOutput o;
    o.d = DrainFloat(w, true);
    const auto* p = reinterpret_cast<const uint8_t*>(o.d.pcm.data());
    o.d.bytes.assign(p, p + o.d.pcm.size() * sizeof(float));
    o.frame_bytes = static_cast<size_t>(w.SourceInfo().channels) * sizeof(float);
    return o;
}

/** What one seek did. */
struct SeekOutcome {
    bool seek_ok = false;   // SeekToFrame returned true; every other field is unset when it did not
    std::string tail_md5;   // md5 of the tail's bytes as the lane delivered them
    uint64_t stamps_hash = 0;
    int64_t target = 0;
    int64_t landed = 0;     // whole - tail
    int64_t converge = -1;  // first tail frame from which the tail equals the whole decode at [landed]; -1: never
    int64_t tail = 0;
    bool reached_end = false;
    int64_t pts_mismatch_at = -1;
    int64_t pts_mismatch_us = 0;
    // Float lane: the largest sample difference from the whole decode at [landed], from tail frame [settle] on.
    double max_diff_settled = -1;
};

/** Seeks [w] to [target] and measures the tail against [whole]; [float_lane] drains the float twin instead. */
SeekOutcome SeekAndMeasure(FfmpegDecoderWrapper& w, const LaneOutput& whole, int64_t target, int64_t settle = 0,
                           bool float_lane = false) {
    SeekOutcome o;
    o.target = target;
    std::string err;
    if (!w.SeekToFrame(target, &err)) {
        std::printf("  seek %lld failed: %s\n", static_cast<long long>(target), err.c_str());
        return o;
    }
    o.seek_ok = true;
    const LaneOutput after = float_lane ? DrainFloatLane(w) : DrainLane(w, target);
    o.tail_md5 = Md5Hex(after.d.bytes);
    o.stamps_hash = after.stamps_hash;
    o.tail = after.d.frames;
    o.reached_end = after.d.reached_end;
    o.pts_mismatch_at = after.pts_mismatch_at;
    o.pts_mismatch_us = after.pts_mismatch_us;
    o.landed = whole.d.frames - after.d.frames;
    if (o.landed < 0) return o;
    const size_t fb = whole.frame_bytes;
    const size_t from = static_cast<size_t>(o.landed) * fb;
    if (from + after.d.bytes.size() != whole.d.bytes.size()) return o;
    // Walk back from the end to the last differing frame.
    int64_t last_diff = -1;
    for (int64_t f = after.d.frames - 1; f >= 0; --f) {
        const size_t at = static_cast<size_t>(f) * fb;
        if (std::memcmp(after.d.bytes.data() + at, whole.d.bytes.data() + from + at, fb) != 0) {
            last_diff = f;
            break;
        }
    }
    o.converge = last_diff + 1;
    if (!whole.integer) {
        const size_t ch = fb / sizeof(float);
        const size_t from_sample = static_cast<size_t>(o.landed) * ch;
        o.max_diff_settled = 0;
        for (size_t i = static_cast<size_t>(settle) * ch; i < after.d.pcm.size(); ++i) {
            o.max_diff_settled = std::max(o.max_diff_settled,
                                          std::fabs(static_cast<double>(after.d.pcm[i]) - whole.d.pcm[from_sample + i]));
        }
    }
    return o;
}

/**
 * Plain FFmpeg: opens [path], asks av_seek_frame for [target] as SeekToFrame asks for it (AVSEEK_FLAG_BACKWARD;
 * rounded down for the four bare-stream demuxers, "tta", "tak", "mpc" and "mpc8", as SeeksToTheSample names
 * them; rounded to nearest, as at base, for every other input; a Musepack SV8 stream also asks 0 below its third index
 * entry), decodes to the end, and reports whether the first decoded frame carries a pts. False when the open or the
 * seek fails.
 */
bool PlainSeekFirstFrame(const std::string& path, int64_t target, bool* first_has_pts, int64_t* tail_frames) {
    AVFormatContext* fmt = nullptr;
    if (avformat_open_input(&fmt, path.c_str(), nullptr, nullptr) < 0) return false;
    bool ok = avformat_find_stream_info(fmt, nullptr) >= 0;
    const int idx = ok ? av_find_best_stream(fmt, AVMEDIA_TYPE_AUDIO, -1, -1, nullptr, 0) : -1;
    AVCodecContext* ctx = nullptr;
    if (idx >= 0) {
        const AVCodec* codec = avcodec_find_decoder(fmt->streams[idx]->codecpar->codec_id);
        ctx = avcodec_alloc_context3(codec);
        avcodec_parameters_to_context(ctx, fmt->streams[idx]->codecpar);
        ok = avcodec_open2(ctx, codec, nullptr) >= 0;
    } else {
        ok = false;
    }
    if (ok) {
        AVStream* st = fmt->streams[idx];
        const AVRational tb = st->time_base;
        const int64_t num = tb.den, den = tb.num * static_cast<int64_t>(ctx->sample_rate);
        int64_t ts = 0;
        const std::string demuxer = fmt->iformat->name;
        const bool to_the_sample = demuxer == "tta" || demuxer == "tak" || demuxer == "mpc" || demuxer == "mpc8";
        ts = to_the_sample ? av_rescale_rnd(target, num, den, AV_ROUND_DOWN) : av_rescale(target, num, den);
        if (st->codecpar->codec_id == AV_CODEC_ID_MUSEPACK8) {
            const AVIndexEntry* third = avformat_index_get_entry(st, 2);
            if (third == nullptr || ts < third->timestamp) ts = 0;
        }
        ok = av_seek_frame(fmt, idx, ts, AVSEEK_FLAG_BACKWARD) >= 0;
    }
    *tail_frames = 0;
    bool first = true;
    if (ok) {
        avcodec_flush_buffers(ctx);
        AVPacket* pkt = av_packet_alloc();
        AVFrame* frame = av_frame_alloc();
        bool flushing = false;
        for (;;) {
            int ret = avcodec_receive_frame(ctx, frame);
            if (ret == AVERROR(EAGAIN)) {
                if (flushing) break;
                ret = av_read_frame(fmt, pkt);
                if (ret < 0) {
                    avcodec_send_packet(ctx, nullptr);
                    flushing = true;
                    continue;
                }
                if (pkt->stream_index == idx) avcodec_send_packet(ctx, pkt);
                av_packet_unref(pkt);
                continue;
            }
            if (ret == AVERROR_EOF) break;
            if (ret < 0) continue;
            if (frame->nb_samples > 0) {
                if (first) *first_has_pts = frame->pts != AV_NOPTS_VALUE;
                first = false;
                *tail_frames += frame->nb_samples;
            }
            av_frame_unref(frame);
        }
        av_frame_free(&frame);
        av_packet_free(&pkt);
    }
    avcodec_free_context(&ctx);
    avformat_close_input(&fmt);
    return ok && !first;
}

// Musepack SV8 (FATE inside-mp8.mpc): one packet is 64 frames of 1,152 samples, 73,728 samples, and one time-base
// unit (mpc8.c:292); FFmpeg stamps a pts only on a packet's first frame (decode.c:506).
constexpr int64_t kSv8Frame = 1152;
constexpr int64_t kSv8Packet = 64 * kSv8Frame;
constexpr int64_t kSv8Played = 525312;   // what the decoder plays: (524,277 + 0) rounded up to whole frames
constexpr int64_t kSv8Floored = 516096;  // FFmpeg's stated length: 524,277 floored to whole packets (mpc8.c:294)
// Recorded on base's wrapper (scratchpad lv4_base_record.txt): FFmpeg states (2^62 - 1) floored to whole packets for
// the 2^62 - 1 forge (its duration_us overflows, at base too), and refuses the two-ID3v2 copy (-1): its probe skips one
// ID3v2 tag (format.c:173) and, given no name hint, finds no Musepack signature behind it.
constexpr int64_t kSv8WideFfmpeg = 4611686018427371520;
constexpr int64_t kTwoId3Stated = -1;

}  // namespace

/**
 * On Musepack SV8: a seek anywhere in the file, on a frame's start or inside a frame,
 * resumes on its target to the sample: the tail is exactly (whole - target) frames long, is the whole decode's own
 * samples from the target bit for bit, on the integer lane and on its float twin (compared from the tail's first frame),
 * and every integer chunk is stamped target + the frames before it. Targets cover packets 0 to 6, including packets
 * 1-3, which the mislabelled second index entry (mpc8.c:192) would land one packet late under a plain round-down.
 */
TEST(FfmpegDecoderWitness, LesserVoicesSv8SeekResumesOnItsTarget) {
    FfmpegDecoderWrapper w;
    ASSERT_TRUE(Open(w, "lv_mpc8_inside"));
    ASSERT_EQ(w.SourceInfo().codec_name, "mpc8");
    const LaneOutput whole = DrainLane(w);
    ASSERT_TRUE(whole.d.reached_end);
    ASSERT_TRUE(whole.integer);
    ASSERT_EQ(whole.d.frames, kSv8Played);  // 7.125 packets
    FfmpegDecoderWrapper wf;
    ASSERT_TRUE(Open(wf, "lv_mpc8_inside"));
    const LaneOutput whole_f = DrainFloatLane(wf);
    ASSERT_TRUE(whole_f.d.reached_end);
    ASSERT_EQ(whole_f.d.frames, kSv8Played);
    // Targets inside packets, none on a packet's start: on frame starts and inside frames (the packet's frame index
    // in parentheses), before and past each packet's middle, and one backward after a later seek.
    const int64_t targets[] = {
        3 * kSv8Frame,                           // packet 0 (3), frame start
        kSv8Packet + 10 * kSv8Frame,             // packet 1 (10), frame start, before the middle
        2 * kSv8Packet + 50 * kSv8Frame,         // packet 2 (50), frame start, past the middle
        3 * kSv8Packet + 1 * kSv8Frame,          // packet 3 (1), the packet's second frame: its first with no pts
        3 * kSv8Packet + 36 * kSv8Frame + 7,     // 262,663: packet 3 (36), inside the frame
        4 * kSv8Packet + 20 * kSv8Frame + 576,   // packet 4 (20), mid-frame, before the middle
        6 * kSv8Packet + 33 * kSv8Frame + 1,     // packet 6 (33), one past a frame start
        5 * kSv8Packet + 63 * kSv8Frame + 1151,  // packet 5 (63), the packet's last sample
        5 * kSv8Packet + 2 * kSv8Frame + 500,    // packet 5 (2), backward after a later seek
    };
    for (const int64_t target : targets) {
        SCOPED_TRACE(target);
        const SeekOutcome o = SeekAndMeasure(w, whole, target);
        EXPECT_TRUE(o.reached_end);
        EXPECT_EQ(o.landed, target) << "resumes on its target, to the sample";
        EXPECT_EQ(o.converge, 0) << "the tail is the whole decode's own samples from the target, bit for bit";
        EXPECT_EQ(o.pts_mismatch_at, -1) << "a chunk stamped " << o.pts_mismatch_us << " us off, at +"
                                         << o.pts_mismatch_at;
        const SeekOutcome f = SeekAndMeasure(wf, whole_f, target, 0, true);
        EXPECT_TRUE(f.reached_end);
        EXPECT_EQ(f.landed, target) << "the float twin resumes on its target";
        EXPECT_EQ(f.converge, 0) << "the float twin's tail is the whole float decode from the target, from frame 0";
        std::printf("SV8 seek %7lld (packet %lld frame %2lld +%4lld) landed %7lld (target - landed %6lld) converge %lld "
                    "pts %s | float landed %7lld converge %lld\n",
                    static_cast<long long>(target), static_cast<long long>(target / kSv8Packet),
                    static_cast<long long>(target % kSv8Packet / kSv8Frame), static_cast<long long>(target % kSv8Frame),
                    static_cast<long long>(o.landed), static_cast<long long>(target - o.landed),
                    static_cast<long long>(o.converge), o.pts_mismatch_at < 0 ? "ok" : "MISSTAMPED",
                    static_cast<long long>(f.landed), static_cast<long long>(f.converge));
    }
}

namespace {

/**
 * Base's landing for each family seek ("lvseek_base.txt": "<fixture> <target> <landed>"), recorded over the
 * pre-cure wrapper on emulator-5554, in file order: each fixture's five mid-frame targets,
 * each followed by the frame start base landed it on.
 */
std::vector<std::pair<int64_t, int64_t>> ReadBaseRows(const std::string& fixture) {
    std::vector<std::pair<int64_t, int64_t>> rows;
    std::ifstream in(Fixture("lvseek_base.txt"));
    std::string name;
    long long target = 0, landed = 0;
    while (in >> name >> target >> landed) {
        if (name == fixture) rows.emplace_back(target, landed);
    }
    return rows;
}

/**
 * One fixture of one of the four bare streams (TTA, TAK, Musepack SV7; SV8 has its own test above), at every target
 * base recorded for it (lvseek_base.txt: five inside decoded frames, five on the frame starts base landed those on).
 * Each seek resumes on its target to the sample; the tail is the whole decode's own frames from the target, bit for
 * bit; every integer chunk is stamped target + the frames delivered before it; and the float twin resumes on the same
 * frame, bit for bit from the tail's first frame. Each also asks plain FFmpeg for the same request and prints "nopts"
 * when its first frame has no pts. lvseek_base.txt is base's own landing at each target, and the
 * test asserts that base resumed off target at some of them (printed per row as "base").
 */
void CheckRiteSeeks(const std::string& name) {
    SCOPED_TRACE(name);
    const auto rows = ReadBaseRows(name);
    ASSERT_EQ(rows.size(), 10u) << "lvseek_base.txt is pushed beside the fixtures, ten rows per fixture";
    FfmpegDecoderWrapper w;
    ASSERT_TRUE(Open(w, name));
    const std::string demuxer = w.SourceInfo().container_format;
    EXPECT_TRUE(demuxer == "tta" || demuxer == "tak" || demuxer == "mpc") << "a rite demuxer, not " << demuxer;
    const LaneOutput whole = DrainLane(w);
    ASSERT_TRUE(whole.d.reached_end);
    ASSERT_TRUE(whole.integer) << "the rite's formats decode to integers";
    FfmpegDecoderWrapper wf;
    ASSERT_TRUE(Open(wf, name));
    const LaneOutput whole_f = DrainFloatLane(wf);
    ASSERT_TRUE(whole_f.d.reached_end);
    ASSERT_EQ(whole_f.d.frames, whole.d.frames);
    int base_off_target = 0;
    for (const auto& [t, base_landed] : rows) {
        SCOPED_TRACE(t);
        if (base_landed != t) ++base_off_target;
        const SeekOutcome o = SeekAndMeasure(w, whole, t);
        bool has_pts = true;
        int64_t plain_tail = -1;
        const bool plain = PlainSeekFirstFrame(Fixture(name), t, &has_pts, &plain_tail);
        EXPECT_TRUE(o.seek_ok);
        EXPECT_TRUE(o.reached_end);
        EXPECT_EQ(o.landed, t) << "resumes on its target, to the sample";
        EXPECT_EQ(o.converge, 0) << "bit for bit from the target";
        EXPECT_EQ(o.pts_mismatch_at, -1) << "a chunk stamped " << o.pts_mismatch_us << " us off, at +"
                                         << o.pts_mismatch_at;
        const SeekOutcome f = SeekAndMeasure(wf, whole_f, t, 0, true);
        EXPECT_TRUE(f.reached_end);
        EXPECT_EQ(f.landed, t) << "the float twin resumes on its target";
        EXPECT_EQ(f.converge, 0) << "the float twin's tail is the whole float decode, from its first frame";
        std::printf("RITE %-18s target %8lld landed %8lld (%+5lld) base %8lld (%+6lld) converge %lld pts %s | "
                    "float landed %8lld converge %lld%s\n",
                    name.c_str(), static_cast<long long>(t), static_cast<long long>(o.landed),
                    static_cast<long long>(o.landed - t), static_cast<long long>(base_landed),
                    static_cast<long long>(base_landed - t), static_cast<long long>(o.converge),
                    o.pts_mismatch_at < 0 ? "ok" : "MISSTAMPED", static_cast<long long>(f.landed),
                    static_cast<long long>(f.converge), plain ? (has_pts ? "" : " nopts") : " (plain seek failed)");
    }
    EXPECT_GT(base_off_target, 0) << "base resumed off target at some of these (lvseek_base.txt), so this fails on base";
    std::printf("RITE %-18s base resumed off target at %d of %zu\n", name.c_str(), base_off_target, rows.size());
}

/**
 * One seek of a shipped format as base's wrapper performed it, on
 * emulator-5554 ("lvseek_base_cure4.txt", one line per seek, in the order made: "<fixture> <lane> <target> <landed>
 * <tail md5> <stamps>"): [lane] "main" is the lane DrainLane picks, "float" the float twin of an integer lane, on its own
 * handle; [landed] -1 when SeekToFrame failed; [stamps] the FNV-1a of the integer chunks' presentation times (0 on a
 * float lane).
 */
struct BaseSeek {
    std::string lane;
    int64_t target = 0;
    int64_t landed = -1;
    std::string md5;
    uint64_t stamps = 0;
};

std::vector<BaseSeek> ReadBaseSeeks(const std::string& fixture) {
    std::vector<BaseSeek> rows;
    std::ifstream in(Fixture("lvseek_base_cure4.txt"));
    std::string line;
    while (std::getline(in, line)) {
        std::istringstream ls(line);
        std::string name, stamps;
        BaseSeek r;
        long long target = 0, landed = 0;
        if (!(ls >> name >> r.lane >> target >> landed >> r.md5 >> stamps) || name != fixture) continue;
        r.target = target;
        r.landed = landed;
        r.stamps = std::strtoull(stamps.c_str(), nullptr, 16);
        rows.push_back(r);
    }
    return rows;
}

/**
 * Opens [name] on [lane] ("main" or "float"), drains it whole, then seeks to each of [targets] in order on that one
 * handle, each tail drained to its end. With [follow], a target whose landing is not itself is followed by a seek to
 * that landing (as lvseek_base.txt's targets were chosen). Returns what each seek did, as a BaseSeek, in order.
 */
std::vector<BaseSeek> RunShippedSeeks(const std::string& name, const std::string& lane,
                                      const std::vector<int64_t>& targets, bool follow, bool* integer_lane) {
    std::vector<BaseSeek> out;
    FfmpegDecoderWrapper w;
    if (!Open(w, name)) return out;
    const bool float_lane = lane == "float";
    const LaneOutput whole = float_lane ? DrainFloatLane(w) : DrainLane(w);
    if (integer_lane != nullptr) *integer_lane = whole.integer;
    if (!whole.d.reached_end) return out;
    for (const int64_t first : targets) {
        int64_t t = first;
        for (int pass = 0; pass < 2; ++pass) {
            const SeekOutcome o = SeekAndMeasure(w, whole, t, 0, float_lane);
            BaseSeek r;
            r.lane = lane;
            r.target = t;
            r.landed = o.seek_ok ? o.landed : -1;
            r.md5 = o.seek_ok ? o.tail_md5 : "-";
            r.stamps = o.stamps_hash;
            out.push_back(r);
            if (!follow || !o.seek_ok || o.landed == t) break;
            t = o.landed;
        }
    }
    return out;
}

// Every shipped format on the bench that reaches SeekToFrame: ASF/WMA, Matroska FLAC and TrueHD, raw
// AC-3, E-AC-3, DTS and TrueHD, MP3, AAC in ADTS and a WAV, each through the FFmpeg wrapper,
// and FATE's inside.tta remuxed into Matroska by the bench FFmpeg ("-c copy -f matroska"; time base 1/1000): a TTA
// stream outside the four bare-stream demuxers, which seeks as at base. FFmpeg's Matroska muxer refuses TAK ("No wav
// codec tag found for codec tak"), so the bench holds no TAK-in-Matroska file. The remux sits in the "lv4"
// subdirectory, which the directory-walking tests do not read.
const char* const kShippedSeekFixtures[] = {
    "i7_wma.wma",      "i7_flac_in.mka",       "g3_truehd_48_20.mka",    "i7_ac3_20.ac3",
    "i7_eac3_20.eac3", "i7_dts_core.dts",      "g3_truehd_48_20.thd",    "i7_mp3_cbr_stereo.mp3",
    "i7_aac_lc_adts.aac", "i7_wav16.wav",      "lv4/lv_tta_in.mka",
};

/**
 * On one shipped format: every seek resumes exactly as at base. Each seek base made
 * (lvseek_base_cure4.txt) is made again in the same order on the same lanes, and lands on the same frame, delivers the
 * same tail bytes (md5) and, on an integer lane, stamps every chunk as base did. The same order matters: a lossy
 * decoder's state (the AC-3 family's dither, ac3dec.c:557) carries across a flush, so its tails are compared only
 * between identical call sequences, which these are.
 */
void CheckShippedSeeks(const std::string& name) {
    SCOPED_TRACE(name);
    const std::vector<BaseSeek> base = ReadBaseSeeks(name);
    std::vector<int64_t> main_targets, float_targets;
    for (const BaseSeek& r : base) (r.lane == "float" ? float_targets : main_targets).push_back(r.target);
    ASSERT_GE(main_targets.size(), 5u) << "lvseek_base_cure4.txt is pushed beside the fixtures";
    bool integer = false;
    const std::vector<BaseSeek> now_main = RunShippedSeeks(name, "main", main_targets, false, &integer);
    EXPECT_EQ(integer, !float_targets.empty()) << "base had a float twin exactly when the main lane is integer";
    std::vector<BaseSeek> now_float;
    if (!float_targets.empty()) now_float = RunShippedSeeks(name, "float", float_targets, false, nullptr);
    std::vector<BaseSeek> now = now_main;
    now.insert(now.end(), now_float.begin(), now_float.end());
    ASSERT_EQ(now.size(), base.size());
    int same = 0;
    for (size_t i = 0; i < base.size(); ++i) {
        const BaseSeek& b = base[i];
        const BaseSeek& n = now[i];
        SCOPED_TRACE(b.lane + " " + std::to_string(b.target));
        EXPECT_EQ(n.landed, b.landed) << "lands where base landed";
        EXPECT_EQ(n.md5, b.md5) << "the same tail bytes as base";
        EXPECT_EQ(n.stamps, b.stamps) << "every chunk stamped as base stamped it";
        const bool eq = n.landed == b.landed && n.md5 == b.md5 && n.stamps == b.stamps;
        if (eq) ++same;
        std::printf("SHIP %-22s %-5s target %8lld landed %8lld (%+6lld) base %8lld tail %s stamps %016llx %s\n",
                    name.c_str(), b.lane.c_str(), static_cast<long long>(b.target), static_cast<long long>(n.landed),
                    static_cast<long long>(n.landed - b.target), static_cast<long long>(b.landed), n.md5.c_str(),
                    static_cast<unsigned long long>(n.stamps), eq ? "as at base" : "DIFFERS FROM BASE");
    }
    std::printf("SHIP %-22s %d of %zu seeks exactly as at base\n", name.c_str(), same, base.size());
}

}  // namespace

// Bare-stream formats: resume on target, to the sample (SV8: LesserVoicesSv8SeekResumesOnItsTarget).
TEST(FfmpegDecoderWitness, LesserVoicesSeekRiteTta) { CheckRiteSeeks("lv_tta_inside"); }
TEST(FfmpegDecoderWitness, LesserVoicesSeekRiteTak) { CheckRiteSeeks("lv_tak_luckynight"); }
TEST(FfmpegDecoderWitness, LesserVoicesSeekRiteMusepackSv7) { CheckRiteSeeks("lv_mpc7_inside"); }

// Shipped formats: exactly as at base. The bench holds no Monkey's Audio file (FFmpeg has no APE encoder, and no FATE
// sample is fetched).
TEST(FfmpegDecoderWitness, LesserVoicesSeekAsAtBaseWma) { CheckShippedSeeks("i7_wma.wma"); }
TEST(FfmpegDecoderWitness, LesserVoicesSeekAsAtBaseMatroskaFlac) { CheckShippedSeeks("i7_flac_in.mka"); }
TEST(FfmpegDecoderWitness, LesserVoicesSeekAsAtBaseMatroskaTrueHd) { CheckShippedSeeks("g3_truehd_48_20.mka"); }
TEST(FfmpegDecoderWitness, LesserVoicesSeekAsAtBaseRawAc3) { CheckShippedSeeks("i7_ac3_20.ac3"); }
TEST(FfmpegDecoderWitness, LesserVoicesSeekAsAtBaseRawEac3) { CheckShippedSeeks("i7_eac3_20.eac3"); }
TEST(FfmpegDecoderWitness, LesserVoicesSeekAsAtBaseRawDtsCore) { CheckShippedSeeks("i7_dts_core.dts"); }
TEST(FfmpegDecoderWitness, LesserVoicesSeekAsAtBaseRawTrueHd) { CheckShippedSeeks("g3_truehd_48_20.thd"); }
TEST(FfmpegDecoderWitness, LesserVoicesSeekAsAtBaseMp3) { CheckShippedSeeks("i7_mp3_cbr_stereo.mp3"); }
TEST(FfmpegDecoderWitness, LesserVoicesSeekAsAtBaseAacAdts) { CheckShippedSeeks("i7_aac_lc_adts.aac"); }
TEST(FfmpegDecoderWitness, LesserVoicesSeekAsAtBaseWav) { CheckShippedSeeks("i7_wav16.wav"); }
TEST(FfmpegDecoderWitness, LesserVoicesSeekAsAtBaseTtaInMatroska) { CheckShippedSeeks("lv4/lv_tta_in.mka"); }

/**
 * Records lvseek_base_cure4.txt; run on base's build only (--gtest_also_run_disabled_tests). Each shipped fixture's
 * targets are lvseek_base.txt's where it holds them (followed as recorded), else five mid-frame targets spread through
 * the file (n*13/100+7, n*37/100+333, n/2+1, n*71/100+99, n*9/10+5 of its whole decode's n frames), each followed by the
 * frame base lands it on, as lvseek_base.txt's were chosen. An integer lane's float twin is then seeked to the same
 * targets on its own handle.
 */
TEST(FfmpegDecoderWitness, DISABLED_LesserVoicesRecordShippedSeekBase) {
    for (const char* name : kShippedSeekFixtures) {
        std::vector<int64_t> targets;
        bool follow = false;
        for (const auto& row : ReadBaseRows(name)) targets.push_back(row.first);
        if (targets.empty()) {
            FfmpegDecoderWrapper w;
            ASSERT_TRUE(Open(w, name));
            const int64_t n = DrainLane(w).d.frames;
            ASSERT_GT(n, 0);
            targets = {n * 13 / 100 + 7, n * 37 / 100 + 333, n / 2 + 1, n * 71 / 100 + 99, n * 9 / 10 + 5};
            follow = true;
        }
        bool integer = false;
        std::vector<BaseSeek> rows = RunShippedSeeks(name, "main", targets, follow, &integer);
        ASSERT_FALSE(rows.empty()) << name;
        if (integer) {
            std::vector<int64_t> made;
            for (const BaseSeek& r : rows) made.push_back(r.target);
            const std::vector<BaseSeek> twin = RunShippedSeeks(name, "float", made, false, nullptr);
            rows.insert(rows.end(), twin.begin(), twin.end());
        }
        for (const BaseSeek& r : rows) {
            std::printf("LVBASE4 %s %s %lld %lld %s %016llx\n", name, r.lane.c_str(), static_cast<long long>(r.target),
                        static_cast<long long>(r.landed), r.md5.c_str(), static_cast<unsigned long long>(r.stamps));
        }
    }
}

// ── The SV8 count ─────────────────
/*
 * The stream open path (OpenFromStream) is driven here through a stand-in for the JVM: a JNIEnv whose
 * StreamHandleBridge.streamHandleRead / streamHandleSeek serve a byte vector as the Kotlin bridge serves a
 * NetworkInputStream: read returns -1 at the end; seek takes SEEK_SET only (else -1), returns the offset asked and
 * refuses an offset past the end (RangeNotSatisfiableException, -1); and, as the cured NetworkInputStream.seek does,
 * a seek to 0 is a no-op (returns 0, no request) only while the stream is still at byte 0 with no
 * other seek since the open: a seek to 0 after bytes were read re-opens from the beginning. [legacy_noop] models the
 * seek before the cure (a no-op whenever no other seek had run, however far the stream had been read), kept only to
 * show the cure is what the stream path's count rests on. AVSEEK_SIZE is refused by the wrapper itself. Everything native on that path
 * (http_read, http_seek, the AVIO, the open and the length rule) is the shipped code. Forged files are written to a
 * "forge" directory beside the fixtures, which the directory-walking tests do not read.
 */
namespace {

struct FakeStream {
    std::vector<uint8_t> bytes;
    size_t pos = 0;
    bool seekable = true;
    bool has_seeked = false;  // NetworkInputStream.hasSeekedSinceOpen
    bool legacy_noop = false; // the former seek: no-op on 0 whenever no other seek had run
    int refused_seeks = 0;
    int noop_seeks = 0;       // seeks to 0 answered 0 with no request, position unmoved
    int rewinds = 0;          // seeks to 0 that re-opened from the beginning (a Range request, bytes=0-)

    // ── Knobs and counters. Every knob is inert at its default, so the SV8 tests above see
    // the stream exactly as before. The strict seek models NetworkInputStream's strict seek.
    int64_t stated_size = -2;       // streamHandleLength's answer: -2 = bytes.size(); -1 = unknown (a transcode); else this
    bool range416_at_size = false;  // a request at or past bytes.size() is answered 416 (a real server's bytes=size-)
    bool fallback200 = false;       // the server ignores Range: a plain seek gets a 200, latches range_unsupported and
                                    // discards to the offset (bytes as asked); a strict seek's 200 is refused, except at 0
    bool answer200_at_zero = false; // the server answers bytes=0- with a 200 (and honours Range elsewhere)
    int strict_refuse_from = -1;    // the Nth strict seek (1-based) and every later one fail on the wire (a network fault)
    int fault_armed_after_strict = -1;  // read faults are armed once this many strict seeks have run (0 = from the open)
    int64_t fault_at_or_after = -1;     // ... and fire on a read that starts at or past this byte (-1 = any)
    int fault_reads = 0;                // ... this many times; a fault returns -2 (the bridge's error sentinel)
    size_t max_read = 0;            // a read returns at most this many bytes (0 = all asked), as a socket does
    int eof_armed_after_strict = -1;    // an early end of stream is armed once this many strict seeks have run
    int64_t eof_at_or_after = -1;       // ... and every read that starts at or past this byte then returns -1 (the
                                        // server's body ended short of the file)
    bool range_unsupported = false;     // NetworkInputStream.rangeUnsupported
    int seeks = 0;                  // every seek call, plain or strict, whatever its outcome
    int plain_seeks = 0;
    int strict_seeks = 0;
    int same_position_seeks = 0;    // seeks to the position the stream already stands at (each still a request)
    int requests = 0;               // requests on the wire: every seek but the zero-offset no-op and a pre-wire refusal
    int strict_requests = 0;
    int strict_refused = 0;
    int read_calls = 0;
    int read_faults = 0;
    int length_calls = 0;
    int tell_calls = 0;
    struct Request {
        int64_t offset;
        bool strict;
        int outcome;  // 206, 200 (accepted), 2000 (a strict seek's 200, refused), 416, -1 (failed on the wire), 0 (no-op)
    };
    std::vector<Request> log;
    // Diagnostics only (no test asserts on them): every seek call {offset, position before, strict} and every read
    // {position before, bytes returned}.
    std::vector<std::array<int64_t, 3>> seek_trace;
    std::vector<std::array<int64_t, 2>> read_trace;

    int64_t Size() const { return static_cast<int64_t>(bytes.size()); }
};

// The arrays' storage is pooled and reused: the wrapper allocates one array of its full buffer size per read, and a
// fresh (zero-filled) allocation per read made every HTTP read crawl. Every read writes the bytes it returns before
// they are read back.
struct FakeByteArray : _jbyteArray {
    std::unique_ptr<std::vector<jbyte>> store;
    jbyte* data() { return store->data(); }
};
std::vector<std::unique_ptr<std::vector<jbyte>>> g_fake_array_pool;

/**
 * The StreamHandleBridge methods the fake answers, by name and JNI signature. These strings are pinned against the
 * real StreamHandleBridge by the JVM test StreamHandleBridgeSignaturePinTest (which parses this table), and the
 * wrapper's lookups are pinned against them here: a lookup by a name not in the table, or by a listed name with any
 * other signature, gets null (and is recorded), so an all-or-nothing cache init that asks for anything else fails.
 */
struct FakeBridgeMethod {
    const char* name;
    const char* sig;
};
constexpr FakeBridgeMethod kFakeBridgeMethods[] = {
    {"streamHandleRead", "(J[BII)I"},
    {"streamHandleSeek", "(JJI)J"},
    {"streamHandleLength", "(J)J"},
    {"streamHandleTell", "(J)J"},
    {"streamHandleSeekStrict", "(JJ)J"},  // the strict seek
};
constexpr int kFakeMethodCount = static_cast<int>(sizeof(kFakeBridgeMethods) / sizeof(kFakeBridgeMethods[0]));
enum FakeMethodIndex { kFakeRead = 0, kFakeSeek = 1, kFakeLength = 2, kFakeTell = 3, kFakeStrict = 4 };
char g_fake_mids[kFakeMethodCount];
// Process-wide: the wrapper's bridge cache initializes once per process, so the lookups are recorded once.
bool g_fake_resolved[kFakeMethodCount] = {};
std::vector<std::string> g_fake_lookup_misses;  // "name sig" of every lookup the table refused

_jclass g_fake_bridge_class;
JNINativeInterface g_fake_env_fns{};
JNIInvokeInterface g_fake_vm_fns{};
_JNIEnv g_fake_env;
_JavaVM g_fake_vm;

int FakeMethodOf(jmethodID mid) {
    for (int i = 0; i < kFakeMethodCount; ++i) {
        if (reinterpret_cast<jmethodID>(&g_fake_mids[i]) == mid) return i;
    }
    return -1;
}

// Each callback reads its own varargs inline: a helper taking the va_list by value would advance a copy (arm64), so
// the arguments after the handle would be misread.
#define FAKE_STREAM_ARG(args) reinterpret_cast<FakeStream*>(static_cast<intptr_t>(va_arg(args, jlong)))

jint FakeRead(va_list args) {
    auto* s = FAKE_STREAM_ARG(args);
    auto* buf = static_cast<FakeByteArray*>(va_arg(args, jbyteArray));
    const jint off = va_arg(args, jint);
    const jint len = va_arg(args, jint);
    ++s->read_calls;
    if (s->fault_reads > 0 && s->fault_armed_after_strict >= 0 && s->strict_seeks >= s->fault_armed_after_strict &&
        (s->fault_at_or_after < 0 || static_cast<int64_t>(s->pos) >= s->fault_at_or_after)) {
        --s->fault_reads;
        ++s->read_faults;
        return -2;
    }
    if (s->eof_at_or_after >= 0 && s->eof_armed_after_strict >= 0 && s->strict_seeks >= s->eof_armed_after_strict &&
        static_cast<int64_t>(s->pos) >= s->eof_at_or_after) {
        return -1;
    }
    if (s->pos >= s->bytes.size()) return -1;
    size_t n = std::min(static_cast<size_t>(len), s->bytes.size() - s->pos);
    if (s->max_read > 0) n = std::min(n, s->max_read);
    s->read_trace.push_back({static_cast<int64_t>(s->pos), static_cast<int64_t>(n)});
    std::memcpy(buf->data() + off, s->bytes.data() + s->pos, n);
    s->pos += n;
    return static_cast<jint>(n);
}

/** streamHandleSeek: today's NetworkInputStream.seek. */
jlong FakeSeek(va_list args) {
    auto* s = FAKE_STREAM_ARG(args);
    const jlong offset = va_arg(args, jlong);
    const jint whence = va_arg(args, jint);
    s->seek_trace.push_back({offset, static_cast<int64_t>(s->pos), 0});
    ++s->seeks;
    ++s->plain_seeks;
    if (offset >= 0 && static_cast<size_t>(offset) == s->pos) ++s->same_position_seeks;
    if (!s->seekable || whence != 0 || offset < 0 || static_cast<size_t>(offset) > s->bytes.size()) {
        ++s->refused_seeks;
        if (s->seekable && whence == 0 && offset >= 0) {
            ++s->requests;
            s->log.push_back({offset, false, 416});
        }
        return -1;
    }
    if (offset == 0 && !s->has_seeked && (s->legacy_noop || s->pos == 0)) {
        ++s->noop_seeks;
        s->log.push_back({offset, false, 0});
        return 0;
    }
    if (s->range416_at_size && offset >= s->Size() && offset > 0) {
        ++s->refused_seeks;
        ++s->requests;
        s->log.push_back({offset, false, 416});
        return -1;
    }
    ++s->requests;
    if (offset == 0) ++s->rewinds;
    int outcome = 206;
    if (s->fallback200 || (s->answer200_at_zero && offset == 0)) {
        s->range_unsupported = true;  // the 200 branch latches, then discards to the offset: the bytes are as asked
        outcome = 200;
    }
    s->has_seeked = true;
    s->pos = static_cast<size_t>(offset);
    s->log.push_back({offset, false, outcome});
    return offset;
}

/**
 * streamHandleSeekStrict: today's seek with one difference: a 200 is refused before the body swap
 * (old body, old position, nothing latched), except at offset 0, where a 200 is the bytes asked for and is swapped in
 * with no latch. It keeps the zero-offset no-op; a 206 sets hasSeekedSinceOpen.
 */
jlong FakeStrictSeek(va_list args) {
    auto* s = FAKE_STREAM_ARG(args);
    const jlong offset = va_arg(args, jlong);
    s->seek_trace.push_back({offset, static_cast<int64_t>(s->pos), 1});
    ++s->seeks;
    ++s->strict_seeks;
    if (offset >= 0 && static_cast<size_t>(offset) == s->pos) ++s->same_position_seeks;
    if (!s->seekable || offset < 0) {
        ++s->strict_refused;
        return -1;
    }
    if (offset == 0 && !s->has_seeked && s->pos == 0) {
        ++s->noop_seeks;
        s->log.push_back({offset, true, 0});
        return 0;
    }
    ++s->requests;
    ++s->strict_requests;
    if (s->strict_refuse_from > 0 && s->strict_seeks >= s->strict_refuse_from) {
        ++s->strict_refused;
        s->log.push_back({offset, true, -1});
        return -1;
    }
    if (offset > s->Size() || (s->range416_at_size && offset >= s->Size() && offset > 0)) {
        ++s->strict_refused;
        s->log.push_back({offset, true, 416});
        return -1;
    }
    if (s->fallback200 || (s->answer200_at_zero && offset == 0)) {
        if (offset != 0) {
            ++s->strict_refused;
            s->log.push_back({offset, true, 2000});
            return -1;
        }
        s->pos = 0;
        s->log.push_back({offset, true, 200});
        return 0;
    }
    s->has_seeked = true;
    s->pos = static_cast<size_t>(offset);
    s->log.push_back({offset, true, 206});
    return offset;
}

jlong FakeLength(va_list args) {
    auto* s = FAKE_STREAM_ARG(args);
    ++s->length_calls;
    return s->stated_size == -2 ? static_cast<jlong>(s->bytes.size()) : static_cast<jlong>(s->stated_size);
}

jlong FakeTell(va_list args) {
    auto* s = FAKE_STREAM_ARG(args);
    ++s->tell_calls;
    return static_cast<jlong>(s->pos);
}

JNIEnv* FakeJniEnv() {
    static const bool ready = [] {
        g_fake_env_fns.FindClass = [](JNIEnv*, const char*) -> jclass { return &g_fake_bridge_class; };
        g_fake_env_fns.NewGlobalRef = [](JNIEnv*, jobject o) -> jobject { return o; };
        g_fake_env_fns.DeleteGlobalRef = [](JNIEnv*, jobject) {};
        g_fake_env_fns.DeleteLocalRef = [](JNIEnv*, jobject o) {
            if (o == nullptr || o == &g_fake_bridge_class) return;
            auto* a = static_cast<FakeByteArray*>(o);
            g_fake_array_pool.push_back(std::move(a->store));
            delete a;
        };
        g_fake_env_fns.GetStaticMethodID = [](JNIEnv*, jclass, const char* name, const char* sig) -> jmethodID {
            for (int i = 0; i < kFakeMethodCount; ++i) {
                if (std::strcmp(name, kFakeBridgeMethods[i].name) != 0) continue;
                if (std::strcmp(sig, kFakeBridgeMethods[i].sig) != 0) break;
                g_fake_resolved[i] = true;
                return reinterpret_cast<jmethodID>(&g_fake_mids[i]);
            }
            g_fake_lookup_misses.push_back(std::string(name) + " " + sig);
            return nullptr;
        };
        g_fake_env_fns.ExceptionClear = [](JNIEnv*) {};
        g_fake_env_fns.ExceptionCheck = [](JNIEnv*) -> jboolean { return JNI_FALSE; };
        g_fake_env_fns.NewByteArray = [](JNIEnv*, jsize n) -> jbyteArray {
            auto* a = new FakeByteArray();
            if (g_fake_array_pool.empty()) {
                a->store = std::make_unique<std::vector<jbyte>>();
            } else {
                a->store = std::move(g_fake_array_pool.back());
                g_fake_array_pool.pop_back();
            }
            if (a->store->size() < static_cast<size_t>(n)) a->store->resize(static_cast<size_t>(n));
            return a;
        };
        g_fake_env_fns.GetByteArrayRegion = [](JNIEnv*, jbyteArray a, jsize start, jsize len, jbyte* out) {
            std::memcpy(out, static_cast<FakeByteArray*>(a)->data() + start, static_cast<size_t>(len));
        };
        g_fake_env_fns.CallStaticIntMethodV = [](JNIEnv*, jclass, jmethodID mid, va_list args) -> jint {
            if (FakeMethodOf(mid) != kFakeRead) return -2;
            return FakeRead(args);
        };
        g_fake_env_fns.CallStaticLongMethodV = [](JNIEnv*, jclass, jmethodID mid, va_list args) -> jlong {
            switch (FakeMethodOf(mid)) {
                case kFakeSeek: return FakeSeek(args);
                case kFakeStrict: return FakeStrictSeek(args);
                case kFakeLength: return FakeLength(args);
                case kFakeTell: return FakeTell(args);
                default: return -1;
            }
        };
        g_fake_env_fns.GetJavaVM = [](JNIEnv*, JavaVM** vm) -> jint {
            *vm = &g_fake_vm;
            return JNI_OK;
        };
        g_fake_vm_fns.GetEnv = [](JavaVM*, void** env, jint) -> jint {
            *env = &g_fake_env;
            return JNI_OK;
        };
        g_fake_env.functions = &g_fake_env_fns;
        g_fake_vm.functions = &g_fake_vm_fns;
        return true;
    }();
    (void)ready;
    return &g_fake_env;
}

std::vector<uint8_t> ReadBytes(const std::string& path) {
    std::ifstream in(path, std::ios::binary);
    return std::vector<uint8_t>((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
}

/** Writes [bytes] as forge/[name] (no extension) beside the fixtures and returns that fixture name. */
std::string WriteForged(const std::string& name, const std::vector<uint8_t>& bytes) {
    std::error_code ec;
    fs::create_directories(Fixture("forge"), ec);
    const std::string at = "forge/" + name;
    std::ofstream out(Fixture(at), std::ios::binary | std::ios::trunc);
    out.write(reinterpret_cast<const char*>(bytes.data()), static_cast<std::streamsize>(bytes.size()));
    return at;
}

/** What one open stated and played. */
struct Sv8Open {
    bool opened = false;
    std::string codec;
    int64_t stated = -1;
    int64_t duration_us = -1;
    int64_t played = -1;
    int refused_seeks = 0;
    int noop_seeks = 0;
    int rewinds = 0;
};

/** Opens [bytes] through the fd path (written as [name]) or the stream path, and drains the integer lane. */
Sv8Open OpenSv8(const std::string& name, const std::vector<uint8_t>& bytes, bool stream, bool seekable = true,
                bool legacy_noop = false) {
    Sv8Open r;
    FakeStream fs;
    fs.bytes = bytes;
    fs.seekable = seekable;
    fs.legacy_noop = legacy_noop;
    FfmpegDecoderWrapper w;
    std::string err;
    if (stream) {
        r.opened = w.OpenFromStream(FakeJniEnv(), static_cast<jlong>(reinterpret_cast<intptr_t>(&fs)), &err);
    } else {
        r.opened = w.OpenFromFd(OpenFd(Fixture(WriteForged(name, bytes))), &err);
    }
    if (!r.opened) {
        std::printf("  open %s (%s) failed: %s\n", name.c_str(), stream ? "stream" : "fd", err.c_str());
        return r;
    }
    const auto info = w.SourceInfo();
    r.codec = info.codec_name;
    r.stated = info.total_frames;
    r.duration_us = info.duration_us;
    r.played = w.IsIntegerEligible() ? DrainInteger(w).frames : DrainFloat(w, false).frames;
    r.refused_seeks = fs.refused_seeks;
    r.noop_seeks = fs.noop_seeks;
    r.rewinds = fs.rewinds;
    return r;
}

/** The SV8 header's offsets: the SH chunk's key, the count's varlen and its length, the silence's and its length. */
struct Sv8Header {
    size_t sh = 0, count_at = 0, count_len = 0, silence_at = 0, silence_len = 0;
};

size_t VarlenAt(const std::vector<uint8_t>& b, size_t p, uint64_t* v) {
    size_t n = 0;
    *v = 0;
    while (p + n < b.size()) {
        const uint8_t x = b[p + n++];
        *v = (*v << 7) | (x & 0x7F);
        if (!(x & 0x80)) break;
    }
    return n;
}

Sv8Header FindSv8Header(const std::vector<uint8_t>& b) {
    Sv8Header h;
    size_t p = 4;  // after "MPCK"
    for (int i = 0; i < 16 && p + 2 < b.size(); ++i) {
        uint64_t size = 0;
        const size_t n = VarlenAt(b, p + 2, &size);
        if (b[p] == 'S' && b[p + 1] == 'H') {
            h.sh = p;
            uint64_t v = 0;
            h.count_at = p + 2 + n + 4 + 1;  // key, size, CRC, version
            h.count_len = VarlenAt(b, h.count_at, &v);
            h.silence_at = h.count_at + h.count_len;
            h.silence_len = VarlenAt(b, h.silence_at, &v);
            return h;
        }
        p += size;
    }
    return h;
}

/** Writes [v] as a varlen of exactly [len] bytes at [at] (leading groups of zero bits are lawful, as FFmpeg reads). */
void PutVarlen(std::vector<uint8_t>& b, size_t at, size_t len, uint64_t v) {
    for (size_t i = 0; i < len; ++i) {
        const uint8_t group = static_cast<uint8_t>((v >> (7 * (len - 1 - i))) & 0x7F);
        b[at + i] = group | (i + 1 < len ? 0x80 : 0x00);
    }
    ASSERT_EQ(v >> (7 * len), 0u) << "the value fits its varlen";
}

/** The FATE bytes with the header's count and leading silence rewritten in place (their byte lengths kept). */
std::vector<uint8_t> WithCountAndSilence(const std::vector<uint8_t>& fate, uint64_t count, uint64_t silence) {
    std::vector<uint8_t> b = fate;
    const Sv8Header h = FindSv8Header(b);
    PutVarlen(b, h.count_at, h.count_len, count);
    PutVarlen(b, h.silence_at, h.silence_len, silence);
    return b;
}

/** An ID3v2.4 tag of [body] bytes of padding (and its 10-byte footer when [footer]) before the FATE bytes. */
std::vector<uint8_t> WithId3v2(const std::vector<uint8_t>& fate, uint32_t body, bool footer) {
    std::vector<uint8_t> b = {'I', 'D', '3', 4, 0, static_cast<uint8_t>(footer ? 0x10 : 0x00),
                              static_cast<uint8_t>((body >> 21) & 0x7F), static_cast<uint8_t>((body >> 14) & 0x7F),
                              static_cast<uint8_t>((body >> 7) & 0x7F), static_cast<uint8_t>(body & 0x7F)};
    b.resize(b.size() + body, 0);
    if (footer) {
        b.insert(b.end(), {'3', 'D', 'I', 4, 0, 0x10, b[6], b[7], b[8], b[9]});
    }
    b.insert(b.end(), fate.begin(), fate.end());
    return b;
}

/**
 * The FATE bytes with the header's count and leading silence rewritten as 9-byte varlens (room for 63 bits), the SH
 * chunk and its size grown to hold them; every later byte is the FATE file's, moved 14 bytes on (the seek table's
 * packet positions then lie 14 bytes early, which a decode from the start never reads).
 */
std::vector<uint8_t> WithWideCounts(const std::vector<uint8_t>& fate, uint64_t count, uint64_t silence) {
    const Sv8Header h = FindSv8Header(fate);
    uint64_t size = 0;
    const size_t size_len = VarlenAt(fate, h.sh + 2, &size);
    std::vector<uint8_t> body(fate.begin() + static_cast<std::ptrdiff_t>(h.sh + 2 + size_len),
                              fate.begin() + static_cast<std::ptrdiff_t>(h.count_at));  // CRC, version
    const size_t c = body.size();
    body.resize(c + 18);
    PutVarlen(body, c, 9, count);
    PutVarlen(body, c + 9, 9, silence);
    body.insert(body.end(), fate.begin() + static_cast<std::ptrdiff_t>(h.silence_at + h.silence_len),
                fate.begin() + static_cast<std::ptrdiff_t>(h.sh + size));  // the rest of SH (its extradata)
    std::vector<uint8_t> b(fate.begin(), fate.begin() + static_cast<std::ptrdiff_t>(h.sh));
    b.push_back('S');
    b.push_back('H');
    const size_t at = b.size();
    b.push_back(0);
    PutVarlen(b, at, 1, 2 + 1 + body.size());
    b.insert(b.end(), body.begin(), body.end());
    b.insert(b.end(), fate.begin() + static_cast<std::ptrdiff_t>(h.sh + size), fate.end());
    return b;
}

/** The FATE bytes with one unknown chunk ("XP", [payload] bytes of zeros) between "MPCK" and the SH chunk. */
std::vector<uint8_t> WithChunkBeforeHeader(const std::vector<uint8_t>& fate, uint32_t payload) {
    std::vector<uint8_t> chunk = {'X', 'P'};
    // The size counts the key and its own bytes (mpc8_get_chunk_header); a 4-byte varlen covers any payload here.
    const uint64_t size = 2 + 4 + payload;
    chunk.resize(6);
    PutVarlen(chunk, 2, 4, size);
    chunk.resize(6 + payload, 0);
    std::vector<uint8_t> b(fate.begin(), fate.begin() + 4);
    b.insert(b.end(), chunk.begin(), chunk.end());
    b.insert(b.end(), fate.begin() + 4, fate.end());
    return b;
}

}  // namespace

/**
 * Both paths: the FATE SV8 file (header count 524,277, no leading silence) opens on the fd path and on
 * the stream path (the Http sources, served with NetworkInputStream's cured seek) stating 525,312 frames, the count
 * rounded up to whole 1,152-sample frames, which is what it plays, with duration_us its time to the microsecond; at
 * base it states 516,096 (the count floored to whole packets, mpc8.c:294). Both decode whole, 525,312 frames.
 * The seek before the cure (legacy_noop) cannot be shown failing on the FATE bytes: the demuxer's own seek to the
 * seek table its SO chunk names (mpc8.c) succeeds before the header read, so the old no-op no longer applied there
 * and the stream states 525,312 under either seek (recorded). A copy with the SO chunk's key renamed ("XO", an
 * unknown chunk FFmpeg skips; no seek table) makes no seek before the header read, while the AVIO has read on past
 * byte 0: under the cured seek it states 525,312 (one rewind); under the old seek the header read's seek to 0 is
 * answered 0 with the stream left where it was, no "MPCK" is found and it states FFmpeg's 516,096.
 */
TEST(FfmpegDecoderWitness, LesserVoicesSv8StatesItsExactLength) {
    const std::vector<uint8_t> fate = ReadBytes(Fixture("lv_mpc8_inside"));
    ASSERT_GT(fate.size(), 1000u);
    const Sv8Header h = FindSv8Header(fate);
    ASSERT_EQ(h.sh, 4u);
    uint64_t count = 0, silence = 0;
    VarlenAt(fate, h.count_at, &count);
    VarlenAt(fate, h.silence_at, &silence);
    ASSERT_EQ(count, 524277u);
    ASSERT_EQ(silence, 0u);
    const int64_t want_us = av_rescale(kSv8Played, 1000000LL, 44100);
    for (const bool stream : {false, true}) {
        SCOPED_TRACE(stream ? "stream" : "fd");
        const Sv8Open o = OpenSv8("lv_mpc8_inside", fate, stream);
        ASSERT_TRUE(o.opened);
        EXPECT_EQ(o.codec, "mpc8");
        EXPECT_EQ(o.stated, kSv8Played) << "the header's count rounded up to whole frames";
        EXPECT_LE(std::llabs(o.duration_us - want_us), 1) << "duration_us set with total_frames";
        EXPECT_EQ(o.played, kSv8Played) << "decodes whole";
        if (stream) EXPECT_GE(o.rewinds, 1) << "the header read re-opened the stream from byte 0";
        std::printf("SV8LEN FATE %-6s stated %lld (%lld us) played %lld no-op seeks %d refused seeks %d rewinds %d\n",
                    stream ? "stream" : "fd", static_cast<long long>(o.stated), static_cast<long long>(o.duration_us),
                    static_cast<long long>(o.played), o.noop_seeks, o.refused_seeks, o.rewinds);
    }
    std::vector<uint8_t> no_so = fate;
    size_t so = 4;
    for (int i = 0; i < 16 && so + 2 < no_so.size(); ++i) {
        if (no_so[so] == 'S' && no_so[so + 1] == 'O') break;
        uint64_t size = 0;
        VarlenAt(no_so, so + 2, &size);
        so += size;
    }
    ASSERT_TRUE(no_so[so] == 'S' && no_so[so + 1] == 'O') << "the FATE file names its seek table";
    no_so[so] = 'X';
    struct Run {
        const char* name;
        const std::vector<uint8_t>* bytes;
        bool legacy;
        int64_t stated;
    };
    for (const Run r : {Run{"FATE", &fate, true, kSv8Played}, Run{"no-SO", &no_so, false, kSv8Played},
                        Run{"no-SO", &no_so, true, kSv8Floored}}) {
        SCOPED_TRACE(std::string(r.name) + (r.legacy ? " old seek" : " cured seek"));
        const Sv8Open o = OpenSv8("lvforge_sv8_no_seek_table", *r.bytes, true, true, r.legacy);
        ASSERT_TRUE(o.opened);
        EXPECT_EQ(o.stated, r.stated);
        EXPECT_EQ(o.played, kSv8Played);
        if (r.bytes == &no_so) {
            if (r.legacy) {
                EXPECT_GE(o.noop_seeks, 1) << "the old seek answered the header read's seek to 0 without moving";
            } else {
                EXPECT_GE(o.rewinds, 1) << "the cured seek re-opened the stream from byte 0";
            }
        }
        std::printf("SV8LEN %-5s stream %-10s stated %lld (%lld us) played %lld no-op seeks %d refused seeks %d "
                    "rewinds %d\n",
                    r.name, r.legacy ? "old-seek" : "cured-seek", static_cast<long long>(o.stated),
                    static_cast<long long>(o.duration_us), static_cast<long long>(o.played), o.noop_seeks,
                    o.refused_seeks, o.rewinds);
    }
}

/**
 * A bad header cannot reach the screen: the figure's two terms and both paths, on forged
 * copies of the FATE bytes (written to forge/; the count and silence rewritten in place, every byte length kept,
 * unless named). On the fd path:
 *   - count 589,724 + silence 127: the figure 590,976 lies past FFmpeg's floor 516,096 + one packet (589,824), so the
 *     stated length stays FFmpeg's 516,096;
 *   - count 524,100 + silence 127: 525,312 (the silence is counted); count 524,100 alone: 524,160 (the header's figure,
 *     taken while inside the bound, though the file plays 525,312);
 *   - count and silence each 2^62 - 1, as 9-byte varlens (the SH chunk grown 14 bytes): each count lies above
 *     INT64_MAX / 4, so the header's figure is refused before any arithmetic and the stated length is FFmpeg's own for
 *     those bytes (mpc8.c:294 floors the same count: kSv8WideFfmpeg, 4,611,686,018,427,371,520, recorded on base);
 *     the count kept and the silence alone 2^62 - 1: FFmpeg's 516,096;
 *   - the SH chunk's key corrupted ("SX"): FFmpeg itself refuses the file (mpc8_read_header reaches the SO chunk with no
 *     stream, "No stream added before parsing seek table"), on both paths, so the parse's no-SH arm cannot be reached
 *     through it; recorded and held refused;
 *   - an unknown 96 KiB chunk before SH (the walk reads 64 KiB): FFmpeg opens it (it skips unknown chunks) and the
 *     bounded walk gives up before SH, so the stated length stays FFmpeg's 516,096: the reachable form of "no SH chunk";
 *   - one ID3v2 tag (1,000 bytes; again with the footer flag): 525,312, the parse skipping the one tag FFmpeg's probe
 *     skips; two ID3v2 tags back to back (1,000 then 500 bytes): FFmpeg itself refuses the file with no name hint, at
 *     base too (kTwoId3Stated), so a second tag cannot reach the parse; recorded and held refused.
 * On the stream path (the cured seek) the same figures hold as on fd for every case run there: out of bound and the
 * 96 KiB chunk keep 516,096, one ID3v2 tag (with or without its footer) states 525,312. The stream path with every
 * seek refused (the FATE bytes, and a copy behind a 64 KiB ID3v2 tag so offset 0 has left the AVIO buffer): FFmpeg
 * itself fails the open (the demuxer seeks to the seek table its SO chunk names and, refused, reads on from a
 * misaligned position); recorded and held refused; the 64 KiB copy on a seekable stream states 525,312. Every forged
 * copy that opens still plays 525,312 frames.
 */
TEST(FfmpegDecoderWitness, LesserVoicesSv8LengthFromForgedHeaders) {
    const std::vector<uint8_t> fate = ReadBytes(Fixture("lv_mpc8_inside"));
    ASSERT_GT(fate.size(), 1000u);
    std::vector<uint8_t> sx = fate;
    sx[FindSv8Header(fate).sh + 1] = 'X';
    constexpr uint64_t kWide = (1ULL << 62) - 1;
    constexpr int64_t kNotRun = -2;   // the case is not opened on that path
    constexpr int64_t kRefused = -1;  // FFmpeg refuses the file
    struct Case {
        const char* name;
        std::vector<uint8_t> bytes;
        int64_t stated_fd;
        int64_t stated_stream;
    };
    const std::vector<Case> cases = {
        {"lvforge_sv8_out_of_bound", WithCountAndSilence(fate, 589724, 127), kSv8Floored, kSv8Floored},
        {"lvforge_sv8_silence_counted", WithCountAndSilence(fate, 524100, 127), kSv8Played, kNotRun},
        {"lvforge_sv8_count_taken", WithCountAndSilence(fate, 524100, 0), 524160, kNotRun},
        {"lvforge_sv8_wide_counts", WithWideCounts(fate, kWide, kWide), kSv8WideFfmpeg, kNotRun},
        {"lvforge_sv8_wide_silence", WithWideCounts(fate, 524277, kWide), kSv8Floored, kNotRun},
        {"lvforge_sv8_sh_key_corrupted", sx, kRefused, kRefused},
        {"lvforge_sv8_chunk_before_sh", WithChunkBeforeHeader(fate, 96 * 1024), kSv8Floored, kSv8Floored},
        {"lvforge_sv8_id3v2", WithId3v2(fate, 1000, false), kSv8Played, kSv8Played},
        {"lvforge_sv8_id3v2_footer", WithId3v2(fate, 1000, true), kSv8Played, kSv8Played},
        {"lvforge_sv8_id3v2_twice", WithId3v2(WithId3v2(fate, 500, false), 1000, false), kTwoId3Stated, kNotRun},
    };
    for (const Case& c : cases) {
        for (const bool stream : {false, true}) {
            const int64_t want = stream ? c.stated_stream : c.stated_fd;
            if (want == kNotRun) continue;
            SCOPED_TRACE(std::string(c.name) + (stream ? " stream" : " fd"));
            const Sv8Open o = OpenSv8(c.name, c.bytes, stream);
            if (want == kRefused) {
                EXPECT_FALSE(o.opened) << "FFmpeg refuses it";
            } else {
                ASSERT_TRUE(o.opened);
                EXPECT_EQ(o.codec, "mpc8");
                EXPECT_EQ(o.stated, want);
                EXPECT_EQ(o.played, kSv8Played);
            }
            std::printf("SV8FORGE %-30s %-6s opened %d codec %s stated %lld (%lld us) played %lld\n", c.name,
                        stream ? "stream" : "fd", o.opened ? 1 : 0, o.codec.c_str(), static_cast<long long>(o.stated),
                        static_cast<long long>(o.duration_us), static_cast<long long>(o.played));
        }
    }
    const std::vector<uint8_t> far = WithId3v2(fate, 64 * 1024, false);
    struct Unseekable {
        const char* name;
        const std::vector<uint8_t>* bytes;
        bool seekable;
    };
    for (const Unseekable u : {Unseekable{"lv_mpc8_inside", &fate, false},
                               Unseekable{"lvforge_sv8_id3v2_64k", &far, false},
                               Unseekable{"lvforge_sv8_id3v2_64k", &far, true}}) {
        SCOPED_TRACE(std::string(u.name) + (u.seekable ? " seekable stream" : " unseekable stream"));
        const Sv8Open o = OpenSv8(u.name, *u.bytes, true, u.seekable);
        if (u.seekable) {
            ASSERT_TRUE(o.opened);
            EXPECT_EQ(o.codec, "mpc8");
            EXPECT_EQ(o.stated, kSv8Played) << "one ID3v2 tag, 64 KiB, skipped on the stream path too";
            EXPECT_EQ(o.played, kSv8Played);
        } else {
            EXPECT_FALSE(o.opened) << "FFmpeg refuses an SV8 stream it cannot seek in (stated " << o.stated << ")";
        }
        std::printf("SV8FORGE %-30s %-10s opened %d stated %lld (%lld us) played %lld refused seeks %d no-op seeks %d\n",
                    u.name, u.seekable ? "seekable" : "unseekable", o.opened ? 1 : 0,
                    static_cast<long long>(o.stated), static_cast<long long>(o.duration_us),
                    static_cast<long long>(o.played), o.refused_seeks, o.noop_seeks);
    }
}

// ── Measurement on BASE (no cure code) ─────────────────────────────
/*
 * Measures what base does with same-shape chained Ogg files: (A) plain play against each link decoded standalone,
 * (B) seeks over the production HTTP I/O semantics (OpenFromStream through the stand-in JVM above: the shipped
 * http_read / http_seek, AVSEEK_SIZE refused with EIO, SEEK_SET only; FakeSeek mirrors StreamHandleBridge.streamHandleSeek),
 * (C) seeks over the fd path. Chains are built here (OggRewriteSerial: the later links' serial rewritten, every page's
 * CRC recomputed, Ogg CRC-32 poly 0x04C11DB7, init 0, no reflection, CRC field zeroed). The inputs are the files named
 * under "cl/" in the fixture directory: vorbis.ogg, opus.opus, a16.oga. Every test prints "CLINK ..." lines and asserts
 * only what is structurally true (the joiner reproduces its own input; the open succeeds); the numbers are the record.
 */
namespace {

uint32_t OggCrc(const uint8_t* p, size_t n) {
    static uint32_t table[256];
    static bool ready = false;
    if (!ready) {
        for (uint32_t i = 0; i < 256; ++i) {
            uint32_t r = i << 24;
            for (int k = 0; k < 8; ++k) r = (r & 0x80000000u) ? (r << 1) ^ 0x04C11DB7u : (r << 1);
            table[i] = r;
        }
        ready = true;
    }
    uint32_t crc = 0;
    for (size_t i = 0; i < n; ++i) crc = (crc << 8) ^ table[((crc >> 24) & 0xFF) ^ p[i]];
    return crc;
}

/** [link] with every page's serial set to [serial] and its CRC recomputed. */
std::vector<uint8_t> OggRewriteSerial(const std::vector<uint8_t>& link, uint32_t serial) {
    std::vector<uint8_t> out = link;
    size_t i = 0;
    while (i + 27 <= out.size() && std::memcmp(&out[i], "OggS", 4) == 0) {
        const size_t nseg = out[i + 26];
        size_t len = 27 + nseg;
        for (size_t k = 0; k < nseg; ++k) len += out[i + 27 + k];
        for (int b = 0; b < 4; ++b) out[i + 14 + b] = static_cast<uint8_t>(serial >> (8 * b));
        std::memset(&out[i + 22], 0, 4);
        const uint32_t crc = OggCrc(&out[i], len);
        for (int b = 0; b < 4; ++b) out[i + 22 + b] = static_cast<uint8_t>(crc >> (8 * b));
        i += len;
    }
    return out;
}

uint32_t OggFirstSerial(const std::vector<uint8_t>& link) {
    return uint32_t(link[14]) | uint32_t(link[15]) << 8 | uint32_t(link[16]) << 16 | uint32_t(link[17]) << 24;
}

/** The links concatenated; link 0 untouched, link k given serial (its own ^ 0x5A5A5A5A * k), the CRCs recomputed. */
std::vector<uint8_t> OggChain(const std::vector<std::vector<uint8_t>>& links) {
    std::vector<uint8_t> chain = links[0];
    for (size_t k = 1; k < links.size(); ++k) {
        const std::vector<uint8_t> r =
            OggRewriteSerial(links[k], OggFirstSerial(links[k]) ^ (0x5A5A5A5Au * static_cast<uint32_t>(k)));
        chain.insert(chain.end(), r.begin(), r.end());
    }
    return chain;
}

struct ClPlay {
    bool opened = false;
    std::string err, codec;
    int channels = 0;
    int64_t stated = -1, duration_us = -1, frames = 0;
    bool reached_end = false;
    std::vector<float> pcm;
};

ClPlay ClPlayFd(const std::string& fixture) {
    ClPlay p;
    FfmpegDecoderWrapper w;
    p.opened = w.OpenFromFd(OpenFd(Fixture(fixture)), &p.err);
    if (!p.opened) return p;
    p.codec = w.SourceInfo().codec_name;
    p.channels = w.SourceInfo().channels;
    p.stated = w.SourceInfo().total_frames;
    p.duration_us = w.SourceInfo().duration_us;
    const Drained d = DrainFloat(w, true);
    p.frames = d.frames;
    p.reached_end = d.reached_end;
    p.pcm = d.pcm;
    return p;
}

/** Offsets (in frames) of [ref] where [probe]'s first [n] frames occur exactly; at most [limit] returned. */
std::vector<int64_t> ClFind(const std::vector<float>& ref, const std::vector<float>& probe, int ch, int n,
                            size_t limit = 4) {
    std::vector<int64_t> hits;
    const size_t span = static_cast<size_t>(n) * ch;
    if (probe.size() < span) return hits;
    for (size_t i = 0; i + span <= ref.size(); i += ch) {
        if (std::memcmp(&ref[i], probe.data(), span * sizeof(float)) == 0) {
            hits.push_back(static_cast<int64_t>(i / ch));
            if (hits.size() >= limit) break;
        }
    }
    return hits;
}

std::string ClHits(const std::vector<int64_t>& h) {
    if (h.empty()) return "none";
    std::string s;
    for (int64_t v : h) s += (s.empty() ? "" : ",") + std::to_string(v);
    return s;
}

}  // namespace

TEST(CountedLinksBase, PlainPlayOfSameShapeChains) {
    struct Case {
        const char* name;
        std::vector<const char*> links;
    };
    const std::vector<Case> cases = {{"vorbis+vorbis", {"cl/vorbis.ogg", "cl/vorbis.ogg"}},
                                     {"vorbis+vorbis+vorbis", {"cl/vorbis.ogg", "cl/vorbis.ogg", "cl/vorbis.ogg"}},
                                     {"opus+opus", {"cl/opus.opus", "cl/opus.opus"}},
                                     {"oggflac(a16)+oggflac(a16)", {"cl/a16.oga", "cl/a16.oga"}}};
    // The joiner is exact: rewriting a file to its own serial reproduces it byte for byte.
    for (const char* f : {"cl/vorbis.ogg", "cl/opus.opus", "cl/a16.oga"}) {
        const std::vector<uint8_t> b = ReadBytes(Fixture(f));
        ASSERT_FALSE(b.empty()) << f;
        EXPECT_EQ(OggRewriteSerial(b, OggFirstSerial(b)), b) << "joiner CRC self-check " << f;
    }
    for (const Case& c : cases) {
        SCOPED_TRACE(c.name);
        std::vector<std::vector<uint8_t>> links;
        std::vector<ClPlay> solo;
        for (const char* l : c.links) {
            links.push_back(ReadBytes(Fixture(l)));
            solo.push_back(ClPlayFd(l));
            ASSERT_TRUE(solo.back().opened) << l << " " << solo.back().err;
        }
        std::string tag = c.name;
        for (char& ch : tag) if (ch == '+' || ch == '(' || ch == ')') ch = '_';
        const ClPlay chain = ClPlayFd(WriteForged("cl_chain_" + tag, OggChain(links)));
        ASSERT_TRUE(chain.opened) << chain.err;
        int64_t sum_frames = 0, sum_dur = 0, sum_stated = 0;
        std::vector<float> concat;
        std::string per_link;
        for (const ClPlay& s : solo) {
            sum_frames += s.frames;
            sum_dur += s.duration_us;
            sum_stated += s.stated;
            concat.insert(concat.end(), s.pcm.begin(), s.pcm.end());
            per_link += std::to_string(s.frames) + "/" + std::to_string(s.stated) + "/" +
                        std::to_string(s.duration_us) + " ";
        }
        // First differing frame of the chain's delivery against the concatenated standalone deliveries.
        const size_t common = std::min(concat.size(), chain.pcm.size());
        int64_t first_diff = -1;
        for (size_t i = 0; i < common; ++i) {
            if (std::memcmp(&concat[i], &chain.pcm[i], sizeof(float)) != 0) {
                first_diff = static_cast<int64_t>(i / chain.channels);
                break;
            }
        }
        // Each link's span (frames [off, off+n)) compared on its own.
        std::string spans;
        int64_t off = 0;
        for (size_t k = 0; k < solo.size(); ++k) {
            const size_t a = static_cast<size_t>(off) * chain.channels, n = solo[k].pcm.size();
            const bool inside = a + n <= chain.pcm.size();
            const bool same = inside && std::memcmp(&chain.pcm[a], solo[k].pcm.data(), n * sizeof(float)) == 0;
            spans += "link" + std::to_string(k + 1) + "[" + std::to_string(off) + "+" +
                     std::to_string(solo[k].frames) + "]=" + (same ? "IDENTICAL" : (inside ? "DIFFERS" : "SHORT")) + " ";
            if (!same) {
                // Where the standalone link's own frames sit in the chain's delivery: find 256 frames from its middle
                // within +-8192 frames of the expected place, then count the differing frames of the aligned overlap.
                const int ch = chain.channels;
                const int64_t probe_at = solo[k].frames / 2;
                std::vector<float> probe(solo[k].pcm.begin() + probe_at * ch, solo[k].pcm.begin() + (probe_at + 256) * ch);
                const int64_t lo = std::max<int64_t>(0, off + probe_at - 8192);
                const int64_t hi = std::min<int64_t>(chain.frames, off + probe_at + 8192 + 256);
                const std::vector<float> win(chain.pcm.begin() + lo * ch, chain.pcm.begin() + hi * ch);
                const std::vector<int64_t> at = ClFind(win, probe, ch, 256, 1);
                if (at.empty()) {
                    spans += "(link's mid frames NOT FOUND in the chain's delivery) ";
                } else {
                    const int64_t shift = lo + at[0] - (off + probe_at);
                    int64_t bad = 0, first_bad = -1, last_bad = -1, compared = 0;
                    double max_abs = 0;
                    for (int64_t j = 0; j < solo[k].frames && off + shift + j < chain.frames; ++j, ++compared) {
                        if (std::memcmp(&chain.pcm[(off + shift + j) * ch], &solo[k].pcm[j * ch], ch * sizeof(float)) != 0) {
                            for (int c2 = 0; c2 < ch; ++c2)
                                max_abs = std::max(max_abs, std::fabs(double(chain.pcm[(off + shift + j) * ch + c2]) - double(solo[k].pcm[j * ch + c2])));
                            if (first_bad < 0) first_bad = j;
                            last_bad = j;
                            ++bad;
                        }
                    }
                    spans += "(aligned at shift " + std::to_string(shift) + " frames: compared " + std::to_string(compared) +
                             ", differing " + std::to_string(bad) + " first at link frame " + std::to_string(first_bad) +
                             " last at " + std::to_string(last_bad) + ", max abs sample diff " + std::to_string(max_abs) + ") ";
                }
            }
            off += solo[k].frames;
        }
        std::printf("CLINK A %-26s codec=%s ch=%d solo(frames/stated/dur_us per link)= %s| sum_frames=%lld "
                    "sum_stated=%lld sum_dur_us=%lld || chain delivered=%lld (delta %lld) reached_end=%d stated=%lld "
                    "dur_us=%lld || concat_equal=%d first_diff_frame=%lld || %s\n",
                    c.name, chain.codec.c_str(), chain.channels, per_link.c_str(), static_cast<long long>(sum_frames),
                    static_cast<long long>(sum_stated), static_cast<long long>(sum_dur),
                    static_cast<long long>(chain.frames), static_cast<long long>(chain.frames - sum_frames),
                    chain.reached_end ? 1 : 0, static_cast<long long>(chain.stated),
                    static_cast<long long>(chain.duration_us), (chain.pcm == concat) ? 1 : 0,
                    static_cast<long long>(first_diff), spans.c_str());
    }
}

namespace {

/** One seek scenario's record. */
struct ClSeekRun {
    bool opened = false;
    int64_t stated = -1;
    int64_t played_before = 0;
    bool seek_ok = false;
    std::string seek_err;
    std::string first_hits;  // where the first 256 delivered frames occur in [ref]
    int64_t delivered_after = 0;
    bool end_after = false;
    int end_reason = -1;
    int refused_seeks = 0, rewinds = 0;
};

/**
 * Opens [stream_bytes] (stream path) or the fixture [fd_name] (fd path), plays [play_to] frames, seeks to [target]
 * and drains. [ref] is the standalone concatenation the delivered frames are located in.
 */
ClSeekRun ClSeek(const std::vector<uint8_t>* stream_bytes, const std::string& fd_name, int64_t play_to,
                 int64_t target, const std::vector<float>& ref) {
    ClSeekRun r;
    FakeStream fs;
    FfmpegDecoderWrapper w;
    std::string err;
    if (stream_bytes) {
        fs.bytes = *stream_bytes;
        r.opened = w.OpenFromStream(FakeJniEnv(), static_cast<jlong>(reinterpret_cast<intptr_t>(&fs)), &err);
    } else {
        r.opened = w.OpenFromFd(OpenFd(Fixture(fd_name)), &err);
    }
    if (!r.opened) {
        r.seek_err = "open failed: " + err;
        return r;
    }
    const int ch = w.SourceInfo().channels;
    r.stated = w.SourceInfo().total_frames;
    FfmpegDecodeChunk chunk;
    for (int g = 0; g < 100000 && r.played_before < play_to; ++g) {
        if (!w.ReadFrames(4096, &chunk, &err)) continue;
        r.played_before += chunk.frame_count;
        if (chunk.end_of_stream) break;
    }
    r.seek_ok = w.SeekToFrame(target, &r.seek_err);
    std::vector<float> head;
    for (int g = 0; g < 100000; ++g) {
        if (!w.ReadFrames(4096, &chunk, &err)) {
            if (g > 64) break;
            continue;
        }
        r.delivered_after += chunk.frame_count;
        if (head.size() < 256u * ch)
            head.insert(head.end(), chunk.pcm_float_interleaved.begin(), chunk.pcm_float_interleaved.end());
        if (chunk.end_of_stream) {
            r.end_after = true;
            break;
        }
    }
    r.end_reason = w.EndReason();
    r.first_hits = ClHits(ClFind(ref, head, ch, 256));
    r.refused_seeks = fs.refused_seeks;
    r.rewinds = fs.rewinds;
    return r;
}

void ClPrint(const char* leg, const char* what, const ClSeekRun& r, int64_t target, int64_t total) {
    std::printf("CLINK %s %-36s opened=%d stated=%lld played_before=%lld target=%lld seek_ok=%d err='%s' | "
                "first256_found_in_standalone_concat_at=[%s] delivered_after=%lld => landed_by_count=%lld (of %lld) "
                "end=%d reason=%d refused_seeks=%d rewinds=%d\n",
                leg, what, r.opened ? 1 : 0, static_cast<long long>(r.stated),
                static_cast<long long>(r.played_before), static_cast<long long>(target), r.seek_ok ? 1 : 0,
                r.seek_err.c_str(), r.first_hits.c_str(), static_cast<long long>(r.delivered_after),
                static_cast<long long>(total - r.delivered_after), static_cast<long long>(total),
                r.end_after ? 1 : 0, r.end_reason, r.refused_seeks, r.rewinds);
}

}  // namespace

TEST(CountedLinksBase, SeeksOverHttpLikeIoAndLocalFd) {
    const std::vector<uint8_t> v = ReadBytes(Fixture("cl/vorbis.ogg"));
    ASSERT_FALSE(v.empty());
    const ClPlay solo = ClPlayFd("cl/vorbis.ogg");
    ASSERT_TRUE(solo.opened) << solo.err;
    const int64_t n1 = solo.frames;
    std::vector<float> ref2 = solo.pcm;
    ref2.insert(ref2.end(), solo.pcm.begin(), solo.pcm.end());
    const std::vector<uint8_t> chain = OggChain({v, v});
    const std::string chain_fx = WriteForged("cl_chain_seek_vorbis2", chain);
    std::printf("CLINK B/C setup: vorbis link = %lld frames; chain = 2 links of identical audio (serial rewritten), so a "
                "frame at p in link 1 also occurs at n1+p in link 2; landed_by_count disambiguates\n",
                static_cast<long long>(n1));

    const int64_t back = n1 / 2;
    const int64_t fwd = n1 + n1 / 2;
    // (B) HTTP-like I/O: chain.
    {
        const ClSeekRun r = ClSeek(&chain, "", n1 + 8192, back, ref2);
        ClPrint("B", "chain: play past join, seek back", r, back, 2 * n1);
        ASSERT_TRUE(r.opened);
    }
    {
        const ClSeekRun r = ClSeek(&chain, "", 4096, fwd, ref2);
        ClPrint("B", "chain: seek past join unplayed", r, fwd, 2 * n1);
    }
    {
        const ClSeekRun r = ClSeek(&chain, "", 8192, n1 / 4, ref2);
        ClPrint("B", "chain: play 8192, seek back in link1", r, n1 / 4, 2 * n1);
    }
    // (B) HTTP-like I/O: single link.
    {
        const ClSeekRun r = ClSeek(&v, "", n1 * 3 / 4, n1 / 4, solo.pcm);
        ClPrint("B", "single: play 75%, seek back to 25%", r, n1 / 4, n1);
        ASSERT_TRUE(r.opened);
    }
    {
        const ClSeekRun r = ClSeek(&v, "", 4096, n1 / 2, solo.pcm);
        ClPrint("B", "single: seek forward to 50%", r, n1 / 2, n1);
    }
    // (C) local fd: chain.
    {
        const ClSeekRun r = ClSeek(nullptr, chain_fx, n1 + 8192, back, ref2);
        ClPrint("C", "chain: play past join, seek back", r, back, 2 * n1);
        ASSERT_TRUE(r.opened);
    }
    {
        const ClSeekRun r = ClSeek(nullptr, chain_fx, 4096, fwd, ref2);
        ClPrint("C", "chain: seek past join unplayed", r, fwd, 2 * n1);
    }
    {
        const ClSeekRun r = ClSeek(nullptr, chain_fx, 8192, n1 / 4, ref2);
        ClPrint("C", "chain: play 8192, seek back in link1", r, n1 / 4, 2 * n1);
    }
    {
        const ClSeekRun r = ClSeek(nullptr, "cl/vorbis.ogg", n1 * 3 / 4, n1 / 4, solo.pcm);
        ClPrint("C", "single: play 75%, seek back to 25%", r, n1 / 4, n1);
    }
}

// ── Chained Ogg files ───────────────────────────────────────
/*
 * Fixtures: the standalone links committed at app/src/main/cpp/test/fixtures/counted_links/, pushed to the fixture
 * directory as "cl/": vorbis.ogg, opus.opus, a16.oga (Ogg-FLAC 16-bit 44.1k), b24.oga (Ogg-FLAC 24-bit 44.1k),
 * c48.oga (Ogg-FLAC 16-bit 48k), mono.ogg (Vorbis mono: link 2 of the forged chain, sliced at byte 25260),
 * vorbis_gran.ogg (vorbis.ogg with every non-zero granule raised by 44100: a first granule that is not zero),
 * vorbis_noeos.ogg (vorbis.ogg with the EOS flag of its last page cleared) and skel_vorbis.ogg (Skeleton 3.0 + Vorbis,
 * one link: fishead BOS, the Vorbis BOS, a fisbone, the Vorbis headers, the Skeleton EOS, the audio). All were made by
 * byte rewriting only (no encoder exists in the build), every page CRC recomputed. The Opus twins of the granule and
 * EOS forgeries are made here, at run time, by the same rewrites (OggShiftGranules by 48000, OggClearEos); the test
 * proves the run-time rewrites reproduce the committed Vorbis forgeries byte for byte. Chains are joined here in temp
 * files ("forge/cl_*"), each later link's serials XORed with 0x5A5A5A5A * k (k = 1, 2, ...), so the standalone
 * reference is the link itself, opened on an fd.
 *
 * Base: the single-link assertions and every "as on base" assertion compare with rows recorded by DISABLED_CountedLinksRecordBase on a build
 * of this file against base's wrapper, written to "cl/cl_base.txt". The rows absent, those tests fail (never skip).
 * This file uses the wrapper's public API only, so it builds against base unchanged.
 *
 * HTTP: OpenFromStream through the stand-in JVM above (FakeStream / FakeJniEnv), with range416_at_size on (a real
 * server answers bytes=size- with 416). Request counts are FakeStream::requests (every seek but the zero-offset
 * no-op), split into strict and plain.
 */
namespace {

const char* const kClDir = "cl/";

std::vector<uint8_t> ClFixture(const std::string& name) { return ReadBytes(Fixture(std::string(kClDir) + name)); }

struct OggPageAt {
    size_t at = 0;
    size_t len = 0;
    uint8_t flags = 0;
    int64_t granule = 0;
    uint32_t serial = 0;
};

int64_t OggLe64(const uint8_t* p) {
    uint64_t v = 0;
    for (int b = 7; b >= 0; --b) v = (v << 8) | p[b];
    return static_cast<int64_t>(v);
}

/** Every whole page of [b]; [whole] is true when the pages cover [b] exactly. */
std::vector<OggPageAt> OggPagesOf(const std::vector<uint8_t>& b, bool* whole = nullptr) {
    std::vector<OggPageAt> out;
    size_t i = 0;
    while (i + 27 <= b.size() && std::memcmp(&b[i], "OggS", 4) == 0) {
        const size_t nseg = b[i + 26];
        if (i + 27 + nseg > b.size()) break;
        size_t len = 27 + nseg;
        for (size_t k = 0; k < nseg; ++k) len += b[i + 27 + k];
        if (i + len > b.size()) break;
        OggPageAt p;
        p.at = i;
        p.len = len;
        p.flags = b[i + 5];
        p.granule = OggLe64(&b[i + 6]);
        p.serial = uint32_t(b[i + 14]) | uint32_t(b[i + 15]) << 8 | uint32_t(b[i + 16]) << 16 | uint32_t(b[i + 17]) << 24;
        out.push_back(p);
        i += len;
    }
    if (whole) *whole = i == b.size();
    return out;
}

void OggSeal(std::vector<uint8_t>& b, const OggPageAt& p) {
    std::memset(&b[p.at + 22], 0, 4);
    const uint32_t crc = OggCrc(&b[p.at], p.len);
    for (int k = 0; k < 4; ++k) b[p.at + 22 + k] = static_cast<uint8_t>(crc >> (8 * k));
}

/** True when [b] is whole pages, each with its CRC right. */
bool OggCrcsValid(const std::vector<uint8_t>& b) {
    bool whole = false;
    const auto pages = OggPagesOf(b, &whole);
    if (!whole || pages.empty()) return false;
    for (const auto& p : pages) {
        std::vector<uint8_t> page(b.begin() + p.at, b.begin() + p.at + p.len);
        const uint32_t stored = uint32_t(page[22]) | uint32_t(page[23]) << 8 | uint32_t(page[24]) << 16 |
                                uint32_t(page[25]) << 24;
        std::memset(&page[22], 0, 4);
        if (OggCrc(page.data(), page.size()) != stored) return false;
    }
    return true;
}

/**
 * [link] with every page's serial XORed with [mask] (a multiplexed link keeps its streams apart), CRCs recomputed.
 * A Skeleton fisbone names the serial of the stream it describes in its body (bytes 12-15); that is XORed too, so the
 * rewritten link describes itself as the standalone one does.
 */
std::vector<uint8_t> OggXorSerials(const std::vector<uint8_t>& link, uint32_t mask) {
    std::vector<uint8_t> out = link;
    for (const auto& p : OggPagesOf(out)) {
        const uint32_t s = p.serial ^ mask;
        for (int k = 0; k < 4; ++k) out[p.at + 14 + k] = static_cast<uint8_t>(s >> (8 * k));
        const size_t body = p.at + 27 + out[p.at + 26];
        if (body + 16 <= p.at + p.len && std::memcmp(&out[body], "fisbone\0", 8) == 0) {
            for (int k = 0; k < 4; ++k) out[body + 12 + k] ^= static_cast<uint8_t>(mask >> (8 * k));
        }
        OggSeal(out, p);
    }
    return out;
}

/** [link] with every granule that is neither 0 nor -1 raised by [delta], CRCs recomputed. */
std::vector<uint8_t> OggShiftGranules(const std::vector<uint8_t>& link, int64_t delta) {
    std::vector<uint8_t> out = link;
    for (const auto& p : OggPagesOf(out)) {
        if (p.granule == 0 || p.granule == -1) continue;
        const uint64_t g = static_cast<uint64_t>(p.granule + delta);
        for (int k = 0; k < 8; ++k) out[p.at + 6 + k] = static_cast<uint8_t>(g >> (8 * k));
        OggSeal(out, p);
    }
    return out;
}

/** [link] with the EOS flag of its last page cleared, CRC recomputed. */
std::vector<uint8_t> OggClearEos(const std::vector<uint8_t>& link) {
    std::vector<uint8_t> out = link;
    const auto pages = OggPagesOf(out);
    if (pages.empty()) return out;
    out[pages.back().at + 5] = static_cast<uint8_t>(out[pages.back().at + 5] & ~0x04);
    OggSeal(out, pages.back());
    return out;
}

/**
 * One single-serial link made long: its header pages (those before the first page with a granule) once, then its audio
 * pages [times] times, page sequence and granules continued, EOS on the very last page only. For the timing bounds.
 */
std::vector<uint8_t> OggRepeatAudio(const std::vector<uint8_t>& link, int times) {
    const auto pages = OggPagesOf(link);
    size_t first_audio = 0;
    while (first_audio < pages.size() && pages[first_audio].granule == 0) ++first_audio;
    std::vector<uint8_t> out(link.begin(), link.begin() + (first_audio < pages.size() ? pages[first_audio].at : 0));
    const int64_t span = pages.back().granule;
    uint32_t seq = static_cast<uint32_t>(first_audio);
    for (int r = 0; r < times; ++r) {
        for (size_t i = first_audio; i < pages.size(); ++i) {
            const auto& p = pages[i];
            const size_t at = out.size();
            out.insert(out.end(), link.begin() + p.at, link.begin() + p.at + p.len);
            const uint64_t g = static_cast<uint64_t>(p.granule + span * r);
            for (int k = 0; k < 8; ++k) out[at + 6 + k] = static_cast<uint8_t>(g >> (8 * k));
            for (int k = 0; k < 4; ++k) out[at + 18 + k] = static_cast<uint8_t>(seq >> (8 * k));
            ++seq;
            const bool last = r == times - 1 && i == pages.size() - 1;
            out[at + 5] = static_cast<uint8_t>(last ? (out[at + 5] | 0x04) : (out[at + 5] & ~0x04));
            OggPageAt q = p;
            q.at = at;
            OggSeal(out, q);
        }
    }
    return out;
}

/** The links joined: link 0 as it is, link k with every serial XORed with 0x5A5A5A5A * k. */
std::vector<uint8_t> ClJoin(const std::vector<std::vector<uint8_t>>& links) {
    std::vector<uint8_t> chain = links[0];
    for (size_t k = 1; k < links.size(); ++k) {
        const auto r = OggXorSerials(links[k], 0x5A5A5A5Au * static_cast<uint32_t>(k));
        chain.insert(chain.end(), r.begin(), r.end());
    }
    return chain;
}

/** Index of the first page of [pages] with a granule (the first audio page). */
size_t OggFirstAudioPage(const std::vector<OggPageAt>& pages) {
    size_t i = 0;
    while (i < pages.size() && pages[i].granule == 0) ++i;
    return i;
}

/** [link] cut after its first audio page, which is given the EOS flag (a fallback of the count). CRC recomputed. */
std::vector<uint8_t> OggFirstAudioPageOnly(const std::vector<uint8_t>& link) {
    const auto pages = OggPagesOf(link);
    const size_t a = OggFirstAudioPage(pages);
    if (a >= pages.size()) return {};
    std::vector<uint8_t> out(link.begin(), link.begin() + static_cast<std::ptrdiff_t>(pages[a].at + pages[a].len));
    out[pages[a].at + 5] = static_cast<uint8_t>(out[pages[a].at + 5] | 0x04);
    OggSeal(out, pages[a]);
    return out;
}

/** [link] cut after its first [n] audio pages, the last kept given the EOS flag, CRC recomputed (a short link). */
std::vector<uint8_t> OggCutAfterAudioPages(const std::vector<uint8_t>& link, size_t n) {
    const auto pages = OggPagesOf(link);
    const size_t last = OggFirstAudioPage(pages) + n - 1;
    if (n == 0 || last >= pages.size()) return {};
    std::vector<uint8_t> out(link.begin(), link.begin() + static_cast<std::ptrdiff_t>(pages[last].at + pages[last].len));
    out[pages[last].at + 5] = static_cast<uint8_t>(out[pages[last].at + 5] | 0x04);
    OggSeal(out, pages[last]);
    return out;
}

/** [link] with its second audio page removed, the rest untouched (a lost packet: a gap in the page sequence). */
std::vector<uint8_t> OggDropSecondAudioPage(const std::vector<uint8_t>& link) {
    const auto pages = OggPagesOf(link);
    const size_t d = OggFirstAudioPage(pages) + 1;
    if (d + 1 >= pages.size()) return {};
    std::vector<uint8_t> out(link.begin(), link.begin() + static_cast<std::ptrdiff_t>(pages[d].at));
    out.insert(out.end(), link.begin() + static_cast<std::ptrdiff_t>(pages[d].at + pages[d].len), link.end());
    return out;
}

/** The links concatenated byte for byte, serials untouched (the declared misses). */
std::vector<uint8_t> ClConcat(const std::vector<std::vector<uint8_t>>& links) {
    std::vector<uint8_t> out;
    for (const auto& l : links) out.insert(out.end(), l.begin(), l.end());
    return out;
}

/** End of the contiguous BOS pages at the head of [b] (the peek's prefix). */
size_t OggHeadGroupEnd(const std::vector<uint8_t>& b) {
    size_t end = 0;
    for (const auto& p : OggPagesOf(b)) {
        if (!(p.flags & 0x02)) break;
        end = p.at + p.len;
    }
    return end;
}

/**
 * End of the peek's prefix: the BOS head group and, when a page follows it, that page's 27-byte
 * header, which the peek must read to see that the group has ended (the wrapper's PeekStreamPrefix: "through the
 * header of the first page that is not one"). The tail check and the resume are measured from here.
 */
size_t OggPeekPrefixEnd(const std::vector<uint8_t>& b) {
    const size_t end = OggHeadGroupEnd(b);
    return end + 27 <= b.size() ? end + 27 : end;
}

/**
 * End of the replayed prefix: the peek keeps whole reads, each as long as the stream
 * returns ([cap], the fake's socket cap, for every read short of the end), until they cover the head group and the
 * next page's header; the prefix ends where the last such read ends, or at the end of the file.
 */
int64_t OggReplayPrefixEnd(const std::vector<uint8_t>& b, size_t cap) {
    const auto need = static_cast<int64_t>(OggPeekPrefixEnd(b));
    const auto c = static_cast<int64_t>(cap);
    return std::min<int64_t>(static_cast<int64_t>(b.size()), (need + c - 1) / c * c);
}

// ── Runs ──────────────────────────────────────────────────────────────────────────────────────────────────────────

/** FakeStream knobs for one HTTP open (FakeStream's own fields, documented there). */
struct ClKnobs {
    int64_t stated_size = -2;
    bool range416_at_size = true;
    bool fallback200 = false;
    bool answer200_at_zero = false;
    int strict_refuse_from = -1;
    int fault_armed_after_strict = -1;
    int64_t fault_at_or_after = -1;
    int fault_reads = 0;
    size_t max_read = 8192;  // OkHttp hands a read at most a segment's bytes; base's rows are recorded with the same
    int eof_armed_after_strict = -1;
    int64_t eof_at_or_after = -1;
    bool map_chained = true;  // fd only: false opens as today's path (OpenFromFd's map_chained; base has no map)
};

// OpenFromFd with [map_chained] where the wrapper takes it (the cure), and the two-argument form where it does not
// (base, which never maps): the same test file builds against both.
template <typename W>
auto ClOpenFdMapped(W& w, int fd, std::string* err, bool map_chained, int) -> decltype(w.OpenFromFd(fd, err, true)) {
    return w.OpenFromFd(fd, err, map_chained);
}
template <typename W>
bool ClOpenFdMapped(W& w, int fd, std::string* err, bool, long) {
    return w.OpenFromFd(fd, err);
}

/** One open, over an fd or the HTTP stand-in; the stream outlives the wrapper (declared first, destroyed last). */
struct ClOpened {
    std::unique_ptr<FakeStream> fs = std::make_unique<FakeStream>();
    std::unique_ptr<FfmpegDecoderWrapper> w = std::make_unique<FfmpegDecoderWrapper>();
    bool http = false;
    bool opened = false;
    std::string err;
    // The stream's counters as the open returned.
    int open_requests = 0, open_strict_requests = 0, open_plain_seeks = 0, open_strict_seeks = 0;
    bool open_range_unsupported = false;
    int64_t open_pos = 0;
    size_t open_log = 0;

    int PlainRequests() const { return fs->requests - fs->strict_requests; }

    /** The strict requests the open made, in order. */
    std::vector<FakeStream::Request> OpenStrictLog() const {
        std::vector<FakeStream::Request> out;
        for (size_t i = 0; i < open_log; ++i) {
            if (fs->log[i].strict) out.push_back(fs->log[i]);
        }
        return out;
    }
};

ClOpened ClOpen(const std::string& name, const std::vector<uint8_t>& bytes, bool http, const ClKnobs& k = ClKnobs()) {
    ClOpened o;
    o.http = http;
    if (http) {
        FakeStream& s = *o.fs;
        s.bytes = bytes;
        s.stated_size = k.stated_size;
        s.range416_at_size = k.range416_at_size;
        s.fallback200 = k.fallback200;
        s.answer200_at_zero = k.answer200_at_zero;
        s.strict_refuse_from = k.strict_refuse_from;
        s.fault_armed_after_strict = k.fault_armed_after_strict;
        s.fault_at_or_after = k.fault_at_or_after;
        s.fault_reads = k.fault_reads;
        s.max_read = k.max_read;
        s.eof_armed_after_strict = k.eof_armed_after_strict;
        s.eof_at_or_after = k.eof_at_or_after;
        o.opened = o.w->OpenFromStream(FakeJniEnv(), static_cast<jlong>(reinterpret_cast<intptr_t>(&s)), &o.err);
        o.open_requests = s.requests;
        o.open_strict_requests = s.strict_requests;
        o.open_plain_seeks = s.plain_seeks;
        o.open_strict_seeks = s.strict_seeks;
        o.open_range_unsupported = s.range_unsupported;
        o.open_pos = static_cast<int64_t>(s.pos);
        o.open_log = s.log.size();
    } else {
        o.opened = ClOpenFdMapped(*o.w, OpenFd(Fixture(WriteForged("cl_" + name, bytes))), &o.err, k.map_chained, 0);
    }
    if (!o.opened) std::printf("  CL open %s (%s) failed: %s\n", name.c_str(), http ? "http" : "fd", o.err.c_str());
    return o;
}

/** Reads until at least [play_to] frames have been delivered (or the stream ends). */
int64_t ClPlayTo(FfmpegDecoderWrapper& w, int64_t play_to, bool integer) {
    int64_t played = 0;
    int failures = 0;
    std::string err;
    FfmpegDecodeChunk f;
    FfmpegIntegerDecodeChunk i;
    while (played < play_to) {
        const bool ok = integer ? w.ReadFramesInteger(4096, &i, &err) : w.ReadFrames(4096, &f, &err);
        if (!ok) {
            if (++failures > 64) break;
            continue;
        }
        played += integer ? i.frame_count : f.frame_count;
        if (integer ? i.end_of_stream : f.end_of_stream) break;
    }
    return played;
}

Drained ClDrain(FfmpegDecoderWrapper& w, bool integer) { return integer ? DrainInteger(w) : DrainFloat(w, true); }

std::string ClMd5(const Drained& d, bool integer) {
    if (integer) return Md5Hex(d.bytes);
    std::vector<uint8_t> b(d.pcm.size() * sizeof(float));
    if (!b.empty()) std::memcpy(b.data(), d.pcm.data(), b.size());
    return Md5Hex(b);
}

/** True when two drains delivered the same samples (float bits, or integer bytes). */
bool ClSame(const Drained& a, const Drained& b, bool integer) {
    if (integer) return a.bytes == b.bytes;
    return a.pcm.size() == b.pcm.size() &&
           (a.pcm.empty() || std::memcmp(a.pcm.data(), b.pcm.data(), a.pcm.size() * sizeof(float)) == 0);
}

/** Where two drains first differ, in frames, for a failure message. */
std::string ClDiff(const Drained& got, const Drained& want, bool integer, int channels, int bytes_per_frame = 0) {
    char buf[200];
    if (integer) {
        size_t i = 0;
        while (i < got.bytes.size() && i < want.bytes.size() && got.bytes[i] == want.bytes[i]) ++i;
        std::snprintf(buf, sizeof(buf), "got %zu bytes, want %zu, first differing byte %zu (frame %zu)", got.bytes.size(),
                      want.bytes.size(), i, bytes_per_frame > 0 ? i / static_cast<size_t>(bytes_per_frame) : 0);
    } else {
        size_t i = 0;
        while (i < got.pcm.size() && i < want.pcm.size() &&
               std::memcmp(&got.pcm[i], &want.pcm[i], sizeof(float)) == 0)
            ++i;
        std::snprintf(buf, sizeof(buf), "got %zu frames, want %zu, first differing frame %zu",
                      got.pcm.size() / static_cast<size_t>(std::max(channels, 1)),
                      want.pcm.size() / static_cast<size_t>(std::max(channels, 1)),
                      i / static_cast<size_t>(std::max(channels, 1)));
    }
    return buf;
}

void ClAppend(Drained& into, const Drained& more) {
    into.pcm.insert(into.pcm.end(), more.pcm.begin(), more.pcm.end());
    into.bytes.insert(into.bytes.end(), more.bytes.begin(), more.bytes.end());
    into.frames += more.frames;
}

/**
 * One link decoded alone on an fd: plain play from the start, or a seek to [seek_to] (after playing [pre_play] frames
 * when it is not negative, else before the first read).
 */
Drained ClAlone(const std::string& name, const std::vector<uint8_t>& bytes, bool integer, int64_t seek_to = -1,
                int64_t pre_play = -1) {
    ClOpened o = ClOpen("alone_" + name, bytes, false);
    if (!o.opened) return Drained();
    if (pre_play > 0) ClPlayTo(*o.w, pre_play, integer);
    if (seek_to >= 0) {
        std::string err;
        if (!o.w->SeekToFrame(seek_to, &err)) {
            std::printf("  CL alone seek %s to %lld failed: %s\n", name.c_str(), static_cast<long long>(seek_to),
                        err.c_str());
            return Drained();
        }
    }
    return ClDrain(*o.w, integer);
}

/** A link of a chain: its name (for the forge file) and bytes. */
struct ClLink {
    std::string name;
    std::vector<uint8_t> bytes;
};

ClLink ClL(const std::string& fixture) { return ClLink{fixture, ClFixture(fixture)}; }

/** The derived Opus twins: a first granule that is not zero, and no EOS page. */
ClLink ClOpusGran() { return ClLink{"opus_gran", OggShiftGranules(ClFixture("opus.opus"), 48000)}; }
ClLink ClOpusNoEos() { return ClLink{"opus_noeos", OggClearEos(ClFixture("opus.opus"))}; }

/** The derived Ogg-FLAC twins (a16.oga): a first granule that is not zero (+44,100), and no EOS page. */
ClLink ClFlacGran() { return ClLink{"a16_gran", OggShiftGranules(ClFixture("a16.oga"), 44100)}; }
ClLink ClFlacNoEos() { return ClLink{"a16_noeos", OggClearEos(ClFixture("a16.oga"))}; }

std::string ClChainName(const std::vector<ClLink>& links) {
    std::string n = "chain";
    for (const auto& l : links) {
        n += "_";
        for (char c : l.name) n += (c == '.' ? '-' : c);
    }
    return n;
}

std::vector<uint8_t> ClChainBytes(const std::vector<ClLink>& links) {
    std::vector<std::vector<uint8_t>> b;
    for (const auto& l : links) b.push_back(l.bytes);
    return ClJoin(b);
}

/** Every link of [links] decoded alone on an fd, with its frame count and first frame number in the chain. */
struct ClAloneSet {
    std::vector<Drained> plain;
    std::vector<int64_t> first;  // first frame number of each link in the chain
    int64_t total = 0;
    int channels = 0, rate = 0, bytes_per_frame = 0;
};

ClAloneSet ClAloneAll(const std::vector<ClLink>& links, bool integer, size_t count) {
    ClAloneSet s;
    for (size_t k = 0; k < count; ++k) {
        s.first.push_back(s.total);
        s.plain.push_back(ClAlone(links[k].name, links[k].bytes, integer));
        s.total += s.plain.back().frames;
    }
    ClOpened o = ClOpen("alone_" + links[0].name, links[0].bytes, false);
    if (o.opened) {
        s.channels = o.w->SourceInfo().channels;
        s.rate = o.w->SourceInfo().sample_rate_hz;
        if (integer && s.plain[0].frames > 0) {
            s.bytes_per_frame = static_cast<int>(s.plain[0].bytes.size() / static_cast<size_t>(s.plain[0].frames));
        }
    }
    return s;
}

/** The link of [alone] that holds frame [f]. */
size_t ClLinkOf(const ClAloneSet& alone, int64_t f) {
    size_t k = 0;
    while (k + 1 < alone.first.size() && alone.first[k + 1] <= f) ++k;
    return k;
}

/**
 * What the chain must deliver after a seek to [target]: the target link alone from (target - its first frame), then
 * every later counted link alone, whole. [played] is where the chain stood when it seeked (-1: a fresh demuxer is
 * built for the seek, as on another link, or any seek over HTTP); a seek within the open link on an fd is made by that
 * link's demuxer after play, so the reference plays the same link-local span before its seek.
 */
Drained ClExpectedAfterSeek(const std::vector<ClLink>& links, const ClAloneSet& alone, int64_t target, bool integer,
                            int64_t played = -1) {
    Drained want;
    const size_t k = ClLinkOf(alone, target);
    if (target >= alone.total) return want;
    const int64_t pre = played >= 0 && played < alone.total && ClLinkOf(alone, played) == k ? played - alone.first[k] : -1;
    ClAppend(want, ClAlone(links[k].name, links[k].bytes, integer, target - alone.first[k], pre));
    for (size_t j = k + 1; j < alone.plain.size(); ++j) ClAppend(want, alone.plain[j]);
    return want;
}

/** The read loop driven so that each read asks no more than the frames left to [stated]: records whether the read
 * that delivers the last counted frame also returns end of stream and the reason then readable, and, when it does not,
 * what the following read returns. */
struct ClExactEnd {
    int64_t delivered = 0;
    bool reached_stated = false;
    bool eos_with_last = false;
    int reason_at_last = -1;
    // The read after the last counted frames (end of stream comes on the following read).
    bool next_ok = false;
    int64_t next_frames = -1;
    bool next_eos = false;
    int next_reason = -1;
};

ClExactEnd ClReadToStatedExactly(FfmpegDecoderWrapper& w, int64_t stated, bool integer) {
    ClExactEnd r;
    int failures = 0;
    std::string err;
    FfmpegDecodeChunk f;
    FfmpegIntegerDecodeChunk i;
    while (r.delivered < stated) {
        const int64_t left = stated - r.delivered;
        const size_t ask = static_cast<size_t>(left > 8192 ? 4096 : left);
        const bool ok = integer ? w.ReadFramesInteger(ask, &i, &err) : w.ReadFrames(ask, &f, &err);
        if (!ok) {
            if (++failures > 64) break;
            continue;
        }
        r.delivered += integer ? i.frame_count : f.frame_count;
        const bool eos = integer ? i.end_of_stream : f.end_of_stream;
        if (r.delivered >= stated) {
            r.reached_stated = r.delivered == stated;
            r.eos_with_last = eos;
            r.reason_at_last = w.EndReason();
            if (!eos) {
                r.next_ok = integer ? w.ReadFramesInteger(4096, &i, &err) : w.ReadFrames(4096, &f, &err);
                r.next_frames = integer ? i.frame_count : f.frame_count;
                r.next_eos = integer ? i.end_of_stream : f.end_of_stream;
                r.next_reason = w.EndReason();
            }
            break;
        }
        if (eos) break;
    }
    return r;
}

// ── Base rows ─────────────────────────────────────────────────────────────────────────────────────────────────────

/** One scenario's observable record: what the open stated and what the play delivered, and the stream's requests. */
struct ClScenario {
    bool opened = false;
    int64_t stated = -1;
    int64_t duration_us = -1;
    bool seek_ok = true;
    Drained d;
    int plain_requests = -1, plain_seeks = -1, strict_requests = -1, strict_seeks = -1;
    int open_plain_requests = -1, open_strict_requests = -1;
    std::string request_offsets;  // "offset/outcome," of every plain request on the wire, in order
    bool plain_seek_to_zero_after_reads = false;  // a plain request for offset 0 after the open
};

enum ClKind { kClPlain = 0, kClBack = 1, kClFwd = 2, kClZero = 3, kClOne = 4 };
const char* const kClKindName[] = {"plain", "back", "fwd", "zero", "one"};

/**
 * Runs one scenario: plain play; "back" plays 3/4 of [n] then seeks to n/4; "fwd" plays 4096 then seeks to n/2;
 * "zero" and "one" play 8192 then seek to frame 0 and frame 1 (a seek after a read past the peek's prefix).
 */
ClScenario ClRunScenario(const std::string& name, const std::vector<uint8_t>& bytes, bool http, bool integer, int kind,
                         int64_t n, const ClKnobs& k = ClKnobs()) {
    ClScenario s;
    ClOpened o = ClOpen(name, bytes, http, k);
    s.opened = o.opened;
    if (!o.opened) return s;
    s.stated = o.w->SourceInfo().total_frames;
    s.duration_us = o.w->SourceInfo().duration_us;
    s.open_plain_requests = o.open_requests - o.open_strict_requests;
    s.open_strict_requests = o.open_strict_requests;
    int64_t play_to = 0, target = -1;
    switch (kind) {
        case kClBack: play_to = n * 3 / 4; target = n / 4; break;
        case kClFwd: play_to = 4096; target = n / 2; break;
        case kClZero: play_to = 8192; target = 0; break;
        case kClOne: play_to = 8192; target = 1; break;
        default: break;
    }
    if (target >= 0) {
        ClPlayTo(*o.w, play_to, integer);
        std::string err;
        s.seek_ok = o.w->SeekToFrame(target, &err);
    }
    s.d = ClDrain(*o.w, integer);
    if (http) {
        s.plain_requests = o.PlainRequests();
        s.plain_seeks = o.fs->plain_seeks;
        s.strict_requests = o.fs->strict_requests;
        s.strict_seeks = o.fs->strict_seeks;
        for (size_t i = 0; i < o.fs->log.size(); ++i) {
            const auto& r = o.fs->log[i];
            if (r.strict || r.outcome == 0) continue;
            s.request_offsets += std::to_string(r.offset) + "/" + std::to_string(r.outcome) + ",";
            if (r.offset == 0 && i >= o.open_log) s.plain_seek_to_zero_after_reads = true;
        }
    }
    return s;
}

/** The decoded half of a scenario's record (compared whole with base's). */
std::string ClDigest(const ClScenario& s, bool integer) {
    char buf[256];
    std::snprintf(buf, sizeof(buf), "opened=%d stated=%lld dur_us=%lld seek_ok=%d frames=%lld end=%d reason=%d md5=%s",
                  s.opened ? 1 : 0, static_cast<long long>(s.stated), static_cast<long long>(s.duration_us),
                  s.seek_ok ? 1 : 0, static_cast<long long>(s.d.frames), s.d.reached_end ? 1 : 0, s.d.end_reason,
                  s.opened ? ClMd5(s.d, integer).c_str() : "-");
    return buf;
}

/**
 * The stream half of an HTTP scenario's record, compared whole with base's: the plain requests at the open and in all,
 * and the offset and outcome of every plain request, in order. Plain seek calls are a separate row ([ClSeeksRow]),
 * held to no more than base's: a seek the peek's buffer serves makes no call at all.
 */
std::string ClIo(const ClScenario& s) {
    char buf[96];
    std::snprintf(buf, sizeof(buf), "open_plain_requests=%d plain_requests=%d offsets=", s.open_plain_requests,
                  s.plain_requests);
    return buf + s.request_offsets;
}

std::string ClSeeksRow(const ClScenario& s) { return std::to_string(s.plain_seeks); }

std::string ClKey(const char* path, const std::string& name, bool integer, int kind, const char* half) {
    return std::string(path) + ":" + name + ":" + (integer ? "int" : "float") + ":" + kClKindName[kind] + ":" + half;
}

std::string ClBasePath() { return Fixture(std::string(kClDir) + "cl_base.txt"); }

std::map<std::string, std::string> ClBaseRows() {
    std::map<std::string, std::string> rows;
    std::ifstream in(ClBasePath());
    std::string line;
    while (std::getline(in, line)) {
        const size_t sp = line.find(' ');
        if (sp != std::string::npos) rows[line.substr(0, sp)] = line.substr(sp + 1);
    }
    return rows;
}

/** A base row by key; a missing row is a failure, never a skip. */
std::string ClBase(const std::map<std::string, std::string>& rows, const std::string& key) {
    const auto it = rows.find(key);
    if (it == rows.end()) {
        ADD_FAILURE() << "no base row " << key << " in " << ClBasePath()
                      << " (record it with DISABLED_CountedLinksRecordBase on a base build)";
        return "<missing>";
    }
    return it->second;
}

/** The single-link files, declared misses and other formats. */
struct ClI1Case {
    std::string name;
    std::vector<uint8_t> bytes;
    bool ogg = true;
};

std::vector<ClI1Case> ClI1Cases() {
    std::vector<ClI1Case> c;
    for (const char* f : {"vorbis.ogg", "mono.ogg", "opus.opus", "a16.oga", "b24.oga", "c48.oga", "vorbis_gran.ogg",
                          "vorbis_noeos.ogg", "skel_vorbis.ogg"}) {
        c.push_back({f, ClFixture(f), true});
    }
    c.push_back({"opus_gran", ClOpusGran().bytes, true});
    c.push_back({"opus_noeos", ClOpusNoEos().bytes, true});
    c.push_back({"a16_gran", ClFlacGran().bytes, true});
    c.push_back({"a16_noeos", ClFlacNoEos().bytes, true});
    const auto v = ClFixture("vorbis.ogg");
    // Declared misses: A-B-A (the last link reuses link 1's serial), and every link one serial.
    c.push_back({"miss_aba", ClConcat({v, OggXorSerials(v, 0x5A5A5A5Au), v}), true});
    c.push_back({"miss_one_serial", ClConcat({v, v}), true});
    // Other formats: the "i7_" fixtures.
    c.push_back({"i7_mp3_cbr_stereo.mp3", ReadBytes(Fixture("i7_mp3_cbr_stereo.mp3")), false});
    c.push_back({"i7_wav16.wav", ReadBytes(Fixture("i7_wav16.wav")), false});
    // A non-Ogg file whose stream open reads past the peek's four bytes and then seeks to 0 (the SV8 stream tests
    // count that rewind): the seek goes to the stream, with base's bytes and requests.
    c.push_back({"lv_mpc8_inside", ReadBytes(Fixture("lv_mpc8_inside")), false});
    return c;
}

/**
 * Chains that take one of the count's fallbacks to today's path: a link whose first audio page is its final
 * page and carries EOS, and a link with a page dropped (a lost packet), each after or before a whole link, Vorbis and
 * Opus. Each must play, state and seek exactly as base does on an fd; over HTTP it decodes as base.
 */
std::vector<ClI1Case> ClFallbackCases() {
    const auto v = ClFixture("vorbis.ogg");
    const auto o = ClFixture("opus.opus");
    std::vector<ClI1Case> c;
    c.push_back({"fb_v_then_v_eosfirst", ClJoin({v, OggFirstAudioPageOnly(v)}), true});
    c.push_back({"fb_v_eosfirst_then_v", ClJoin({OggFirstAudioPageOnly(v), v}), true});
    c.push_back({"fb_v_then_v_dropped", ClJoin({v, OggDropSecondAudioPage(v)}), true});
    c.push_back({"fb_o_then_o_eosfirst", ClJoin({o, OggFirstAudioPageOnly(o)}), true});
    c.push_back({"fb_o_then_o_dropped", ClJoin({o, OggDropSecondAudioPage(o)}), true});
    // A granule above 2^62 (the count's cap, as oggparseopus.c's): today's path.
    c.push_back({"fb_v_then_v_gran62", ClJoin({v, OggShiftGranules(v, int64_t{1} << 62)}), true});
    return c;
}

/** Plain chains opened on an fd with map_chained false: recorded on base, which never maps. */
std::vector<ClI1Case> ClUnmappedCases() {
    const auto v = ClFixture("vorbis.ogg");
    const auto o = ClFixture("opus.opus");
    const auto a = ClFixture("a16.oga");
    return {
        {"um_chain_vv", ClJoin({v, v}), true},
        {"um_chain_oo", ClJoin({o, o}), true},
        {"um_chain_aa", ClJoin({a, a}), true},
    };
}

/** Frames delivered by plain play of [bytes] on an fd: the length the scenarios' targets are taken from. */
int64_t ClFdFrames(const std::string& name, const std::vector<uint8_t>& bytes) {
    return ClAlone(name, bytes, false).frames;
}

bool ClIntegerEligible(const std::string& name, const std::vector<uint8_t>& bytes) {
    ClOpened o = ClOpen("elig_" + name, bytes, false);
    return o.opened && o.w->IsIntegerEligible();
}

/** The chains whose HTTP plain play base records, for the "today's path" failure cases. */
std::vector<ClLink> ClChainVV() { return {ClL("vorbis.ogg"), ClL("vorbis.ogg")}; }
std::vector<ClLink> ClChainOO() { return {ClL("opus.opus"), ClL("opus.opus")}; }

/** Headers only (the BOS head group and nothing else): a size no more than the peek's prefix. */
std::vector<uint8_t> ClHeadOnly(const std::vector<uint8_t>& b) {
    return std::vector<uint8_t>(b.begin(), b.begin() + static_cast<std::ptrdiff_t>(OggHeadGroupEnd(b)));
}

// ── Timing ────────────────────────────────────────────────────────────────────────────────────────────────────────

/** Median wall time, in microseconds, of [reps] opens of the forge file [fixture] on an fd. */
int64_t ClMedianOpenUs(const std::string& fixture, int reps) {
    std::vector<int64_t> us;
    for (int r = 0; r < reps; ++r) {
        FfmpegDecoderWrapper w;
        std::string err;
        const int fd = OpenFd(Fixture(fixture));
        const auto t0 = std::chrono::steady_clock::now();
        const bool ok = w.OpenFromFd(fd, &err);
        const auto t1 = std::chrono::steady_clock::now();
        if (!ok) return -1;
        us.push_back(std::chrono::duration_cast<std::chrono::microseconds>(t1 - t0).count());
    }
    std::sort(us.begin(), us.end());
    return us[us.size() / 2];
}

/** A large single-link Vorbis file (about 25 MB) and a 10-link chained one (about 60 MB), written to the forge. */
std::string ClForgeLargeSingle() {
    return WriteForged("cl_large_single", OggRepeatAudio(ClFixture("vorbis.ogg"), 1200));
}
std::string ClForgeChain10() {
    const auto link = OggRepeatAudio(ClFixture("vorbis.ogg"), 290);
    return WriteForged("cl_chain10", ClJoin(std::vector<std::vector<uint8_t>>(10, link)));
}

void ClRemoveForge(const std::string& fixture) {
    std::error_code ec;
    fs::remove(Fixture(fixture), ec);
}

/** Every row base is asked for: run on a base build, writes cl/cl_base.txt. */
void ClRecordRows(std::ostream& out) {
    auto cases = ClI1Cases();
    for (auto& f : ClFallbackCases()) cases.push_back(std::move(f));
    for (auto& f : ClUnmappedCases()) cases.push_back(std::move(f));
    for (const auto& c : cases) {
        const int64_t n = ClFdFrames(c.name, c.bytes);
        const bool eligible = ClIntegerEligible(c.name, c.bytes);
        out << "fd:" << c.name << ":eligible " << (eligible ? 1 : 0) << "\n";
        for (int lane = 0; lane < (eligible ? 2 : 1); ++lane) {
            const bool integer = lane == 1;
            for (int kind : {kClPlain, kClBack, kClFwd}) {
                for (int path = 0; path < 2; ++path) {
                    const bool http = path == 1;
                    const ClScenario s = ClRunScenario(c.name, c.bytes, http, integer, kind, n);
                    const char* p = http ? "http" : "fd";
                    out << ClKey(p, c.name, integer, kind, "pcm") << " " << ClDigest(s, integer) << "\n";
                    if (http) {
                        out << ClKey(p, c.name, integer, kind, "io") << " " << ClIo(s) << "\n";
                        out << ClKey(p, c.name, integer, kind, "seeks") << " " << ClSeeksRow(s) << "\n";
                    }
                }
            }
        }
        if (c.name == "vorbis.ogg") {
            for (int kind : {kClZero, kClOne}) {
                const ClScenario s = ClRunScenario(c.name, c.bytes, true, false, kind, n);
                out << ClKey("http", c.name, false, kind, "pcm") << " " << ClDigest(s, false) << "\n";
                out << ClKey("http", c.name, false, kind, "io") << " " << ClIo(s) << "\n";
                out << ClKey("http", c.name, false, kind, "seeks") << " " << ClSeeksRow(s) << "\n";
            }
        }
    }
    for (const auto& chain : {ClChainVV(), ClChainOO()}) {
        const std::string name = ClChainName(chain);
        const ClScenario s = ClRunScenario(name, ClChainBytes(chain), true, false, kClPlain, 0);
        out << ClKey("http", name, false, kClPlain, "pcm") << " " << ClDigest(s, false) << "\n";
        out << ClKey("http", name, false, kClPlain, "io") << " " << ClIo(s) << "\n";
    }
    for (const char* f : {"vorbis.ogg", "skel_vorbis.ogg"}) {
        const std::string name = std::string("headonly_") + f;
        const ClScenario s = ClRunScenario(name, ClHeadOnly(ClFixture(f)), true, false, kClPlain, 0);
        out << ClKey("http", name, false, kClPlain, "pcm") << " " << ClDigest(s, false) << "\n";
    }
    const std::string large = ClForgeLargeSingle();
    out << "time:open_large_single_us " << ClMedianOpenUs(large, 9) << "\n";
    ClRemoveForge(large);
    const std::string chain10 = ClForgeChain10();
    out << "time:open_chain10_us " << ClMedianOpenUs(chain10, 5) << "\n";
    ClRemoveForge(chain10);
}

}  // namespace

/**
 * Run on a build against BASE's wrapper only: records cl/cl_base.txt (every single-link digest, base's HTTP request counts, the
 * "today's path" plays of two chains over HTTP, and the open-time medians the timing bounds are deltas from).
 */
TEST(CountedLinks, DISABLED_RecordBase) {
    std::ostringstream rows;
    ClRecordRows(rows);
    std::ofstream out(ClBasePath(), std::ios::trunc);
    out << rows.str();
    std::printf("CLBASE wrote %s:\n%s", ClBasePath().c_str(), rows.str().c_str());
}

// ── Fixtures ──────────────────────────────────────────────────────────────────────────────────────────────────────

// The fixtures are what their names claim, read from their own bytes and from FFmpeg's plain decode: a bad forge
// fails here as a fixture fault, before any invariant is judged on it.
TEST(CountedLinks, FixturesAreWhatTheyClaim) {
    const auto v = ClFixture("vorbis.ogg");
    for (const char* f : {"vorbis.ogg", "opus.opus", "a16.oga", "b24.oga", "c48.oga", "mono.ogg", "vorbis_gran.ogg",
                          "vorbis_noeos.ogg", "skel_vorbis.ogg"}) {
        SCOPED_TRACE(f);
        const auto b = ClFixture(f);
        ASSERT_FALSE(b.empty()) << "push app/src/main/cpp/test/fixtures/counted_links/* to " << Fixture(kClDir);
        EXPECT_TRUE(OggCrcsValid(b));
        EXPECT_FALSE(IsChainedOggFile(Fixture(std::string(kClDir) + f))) << "a standalone link";
        // The joiner is exact: XORing with 0 rewrites every page to itself, CRC included.
        EXPECT_EQ(OggXorSerials(b, 0), b);
        const Reference ref = DecodeWithFfmpeg(Fixture(std::string(kClDir) + f));
        ASSERT_TRUE(ref.ok);
        ASSERT_FALSE(ref.shapes.empty());
        EXPECT_GT(ref.total_frames, 0);
        std::printf("CLFIX %-18s bytes=%zu codec=%s ch=%d rate=%d raw_bits=%d frames=%lld\n", f, b.size(),
                    ref.codec.c_str(), ref.shapes[0].channels, ref.shapes[0].rate, ref.shapes[0].raw_bits,
                    static_cast<long long>(ref.total_frames));
    }
    auto shape = [](const char* f) { return DecodeWithFfmpeg(Fixture(std::string(kClDir) + f)).shapes.at(0); };
    EXPECT_EQ(shape("vorbis.ogg").channels, 2);
    EXPECT_EQ(shape("mono.ogg").channels, 1);
    EXPECT_EQ(shape("mono.ogg").rate, shape("vorbis.ogg").rate);
    EXPECT_EQ(shape("a16.oga").raw_bits, 16);
    EXPECT_EQ(shape("b24.oga").raw_bits, 24);
    EXPECT_EQ(shape("b24.oga").rate, shape("a16.oga").rate);
    EXPECT_EQ(shape("c48.oga").rate, 48000);
    EXPECT_EQ(shape("a16.oga").rate, 44100);
    // The run-time rewrites reproduce the committed forgeries byte for byte.
    EXPECT_EQ(OggShiftGranules(v, 44100), ClFixture("vorbis_gran.ogg"));
    EXPECT_EQ(OggClearEos(v), ClFixture("vorbis_noeos.ogg"));
    // The non-zero first granule, the missing EOS, and the Skeleton's two serials in one BOS head group.
    {
        const auto pages = OggPagesOf(ClFixture("vorbis_gran.ogg"));
        const auto it = std::find_if(pages.begin(), pages.end(), [](const OggPageAt& p) { return p.granule != 0; });
        ASSERT_NE(it, pages.end());
        EXPECT_GT(it->granule, 44100);
    }
    EXPECT_EQ(OggPagesOf(ClFixture("vorbis_noeos.ogg")).back().flags & 0x04, 0);
    EXPECT_NE(OggPagesOf(v).back().flags & 0x04, 0);
    {
        const auto s = ClFixture("skel_vorbis.ogg");
        const auto pages = OggPagesOf(s);
        ASSERT_GE(pages.size(), 3u);
        EXPECT_EQ(std::memcmp(&s[pages[0].at + 27 + s[pages[0].at + 26]], "fishead", 7), 0);
        EXPECT_TRUE((pages[0].flags & 0x02) && (pages[1].flags & 0x02));
        EXPECT_NE(pages[0].serial, pages[1].serial);
        EXPECT_EQ(pages.back().serial, pages[1].serial) << "the last page is the Vorbis stream's: one link";
        EXPECT_EQ(OggHeadGroupEnd(s), pages[1].at + pages[1].len);
    }
    // The derived Opus twins decode under plain FFmpeg.
    for (const ClLink& l : {ClOpusGran(), ClOpusNoEos()}) {
        SCOPED_TRACE(l.name);
        EXPECT_TRUE(OggCrcsValid(l.bytes));
        const Reference ref = DecodeWithFfmpeg(Fixture(WriteForged("cl_fix_" + l.name, l.bytes)));
        EXPECT_TRUE(ref.ok);
        EXPECT_GT(ref.total_frames, 0);
    }
    // The joiner's chains are chained by their pages.
    EXPECT_TRUE(IsChainedOggFile(Fixture(WriteForged("cl_fix_chain", ClChainBytes(ClChainVV())))));
}

// ── Single links, as on base ────────────────────────────────────────────────────────────────────────────────────────────────────────────

// Every single-link Ogg (Skeleton included), both declared misses (A-B-A, one serial) and two other formats decode
// bit for bit as on base, through each lane they take, on the fd path and over HTTP: plain play, a seek back and a
// seek forward, with the same stated length. Over HTTP the plain requests and plain seeks are base's; an Ogg file
// with a size adds exactly two strict requests at its open, a non-Ogg file none, and no strict
// request after the open.
TEST(CountedLinks, I1SingleLinksMissesAndOtherFormatsAsOnBase) {
    const auto rows = ClBaseRows();
    ASSERT_FALSE(rows.empty()) << "no base rows at " << ClBasePath();
    for (const auto& c : ClI1Cases()) {
        SCOPED_TRACE(c.name);
        if (c.bytes.empty()) {
            ADD_FAILURE() << c.name << " is missing from " << FixtureDir();
            continue;
        }
        const int64_t n = ClFdFrames(c.name, c.bytes);
        const bool eligible = ClIntegerEligible(c.name, c.bytes);
        EXPECT_EQ(std::string(eligible ? "1" : "0"), ClBase(rows, "fd:" + c.name + ":eligible"));
        for (int lane = 0; lane < (eligible ? 2 : 1); ++lane) {
            const bool integer = lane == 1;
            for (int kind : {kClPlain, kClBack, kClFwd}) {
                for (int path = 0; path < 2; ++path) {
                    const bool http = path == 1;
                    const char* p = http ? "http" : "fd";
                    SCOPED_TRACE(ClKey(p, c.name, integer, kind, ""));
                    const ClScenario s = ClRunScenario(c.name, c.bytes, http, integer, kind, n);
                    EXPECT_EQ(ClDigest(s, integer), ClBase(rows, ClKey(p, c.name, integer, kind, "pcm")));
                    if (!http) continue;
                    EXPECT_EQ(ClIo(s), ClBase(rows, ClKey(p, c.name, integer, kind, "io")));
                    EXPECT_LE(s.plain_seeks, std::atoi(ClBase(rows, ClKey(p, c.name, integer, kind, "seeks")).c_str()))
                        << "no plain seek beyond base's";
                    EXPECT_EQ(s.open_strict_requests, c.ogg ? 2 : 0) << "the tail check's two requests, Ogg only";
                    EXPECT_EQ(s.strict_requests, s.open_strict_requests) << "no strict request after the open";
                }
            }
        }
    }
}

// The zero-offset seeks over HTTP: after reads past the peek's prefix, a seek to frame 0 and a seek to frame 1
// deliver base's bytes with base's plain requests (the first read past the buffer retires it).
TEST(CountedLinks, I1HttpSeeksAfterReadingPastThePrefixAsOnBase) {
    const auto rows = ClBaseRows();
    ASSERT_FALSE(rows.empty()) << "no base rows at " << ClBasePath();
    const auto v = ClFixture("vorbis.ogg");
    const int64_t n = ClFdFrames("vorbis.ogg", v);
    for (int kind : {kClZero, kClOne}) {
        SCOPED_TRACE(kClKindName[kind]);
        const ClScenario s = ClRunScenario("vorbis.ogg", v, true, false, kind, n);
        EXPECT_EQ(ClDigest(s, false), ClBase(rows, ClKey("http", "vorbis.ogg", false, kind, "pcm")));
        EXPECT_EQ(ClIo(s), ClBase(rows, ClKey("http", "vorbis.ogg", false, kind, "io")));
        EXPECT_LE(s.plain_seeks, std::atoi(ClBase(rows, ClKey("http", "vorbis.ogg", false, kind, "seeks")).c_str()));
        EXPECT_EQ(s.strict_requests, 2);
        std::printf("CL I1 http vorbis seek %s: plain requests %s (a request at 0 after the reads: %d)\n",
                    kClKindName[kind], s.request_offsets.c_str(), s.plain_seek_to_zero_after_reads ? 1 : 0);
    }
    // The rewind after a probe past the prefix, on a non-Ogg stream (a four-byte prefix): reached at the open, with
    // base's bytes and requests (held by the single-link lv_mpc8_inside rows).
    const auto m = ReadBytes(Fixture("lv_mpc8_inside"));
    ASSERT_FALSE(m.empty()) << "lv_mpc8_inside is missing from " << FixtureDir();
    ClOpened o = ClOpen("lv_mpc8_inside", m, true);
    ASSERT_TRUE(o.opened) << o.err;
    EXPECT_GT(o.fs->rewinds, 0) << "the scenario: a seek to 0 after reads past the prefix, sent to the stream";
}

// ── Chains on the fd path ─────────────────────────────────────────────────────────────────────────────────────

namespace {

/** The same-shape chains, per codec; the mixed ones give links of unequal lengths and content. */
std::vector<std::vector<ClLink>> ClSameShapeChains() {
    return {
        {ClL("vorbis.ogg"), ClL("vorbis.ogg")},
        {ClL("vorbis.ogg"), ClL("vorbis.ogg"), ClL("vorbis.ogg")},
        {ClL("vorbis.ogg"), ClL("vorbis_gran.ogg"), ClL("vorbis_noeos.ogg"), ClL("skel_vorbis.ogg"), ClL("vorbis.ogg")},
        {ClL("mono.ogg"), ClL("mono.ogg")},
        {ClL("opus.opus"), ClL("opus.opus")},
        {ClL("opus.opus"), ClOpusGran(), ClOpusNoEos()},
        {ClL("a16.oga"), ClL("a16.oga")},
        {ClL("a16.oga"), ClL("a16.oga"), ClL("a16.oga")},
        {ClL("a16.oga"), ClFlacGran(), ClFlacNoEos()},
        {ClL("b24.oga"), ClL("b24.oga")},
        {ClL("c48.oga"), ClL("c48.oga")},
    };
}

bool ClIsFlac(const std::vector<ClLink>& links) { return links[0].name.find(".oga") != std::string::npos; }

/**
 * One chain on one path and lane: plain play delivers the links alone, back to back, bit for bit; the
 * stated length is their sum, and so is the play; duration_us matches the stated length.
 */
void ClCheckPlainAndLength(const std::vector<ClLink>& links, bool http, bool integer, const ClAloneSet& alone) {
    const std::string name = ClChainName(links);
    ClOpened o = ClOpen(name, ClChainBytes(links), http);
    ASSERT_TRUE(o.opened) << o.err;
    const int64_t stated = o.w->SourceInfo().total_frames;
    const int64_t dur = o.w->SourceInfo().duration_us;
    const int requests_at_open = o.fs->requests;
    const Drained d = ClDrain(*o.w, integer);
    Drained want;
    for (const auto& a : alone.plain) ClAppend(want, a);
    EXPECT_EQ(stated, alone.total) << "I4: the stated length is the sum of the links alone";
    EXPECT_EQ(d.frames, alone.total) << "I4: plain play delivers the stated length";
    EXPECT_TRUE(d.reached_end);
    EXPECT_EQ(d.end_reason, kEndReasonNone);
    EXPECT_TRUE(ClSame(d, want, integer)) << "I2: " << ClDiff(d, want, integer, alone.channels, alone.bytes_per_frame);
    if (alone.rate > 0) {
        const double want_us = static_cast<double>(stated) * 1e6 / alone.rate;
        EXPECT_LE(std::fabs(static_cast<double>(dur) - want_us), 1.0) << "duration_us matches total_frames";
    }
    if (http) {
        EXPECT_EQ(o.fs->requests, requests_at_open) << "I8: plain play across the joins issues no request";
        EXPECT_LE(o.open_requests, 3 + 4 * static_cast<int>(links.size()))
            << "requests at the open: two for the tail check, about three per light open, one back to link 1";
    }
    std::printf("CL I2/I4 %-6s %-5s %-60s links=%zu stated=%lld played=%lld sum_alone=%lld open_requests=%d "
                "(strict %d)\n",
                http ? "http" : "fd", integer ? "int" : "float", name.c_str(), links.size(),
                static_cast<long long>(stated), static_cast<long long>(d.frames), static_cast<long long>(alone.total),
                o.open_requests, o.open_strict_requests);
}

/** One seek scenario: plays [play_to] frames, seeks to [target]. */
struct ClSeekCase {
    const char* what;
    int64_t play_to;
    int64_t target;
};

std::vector<ClSeekCase> ClSeekCases(const ClAloneSet& a, int64_t stated) {
    const size_t n = a.first.size();
    std::vector<ClSeekCase> c = {
        {"back across a join, after playing past it", a.first[1] + 8192, a.plain[0].frames / 2},
        {"past a join not yet played", 4096, a.first[1] + a.plain[1].frames / 2},
        {"back inside link 1 before the join was reached", 8192, a.plain[0].frames / 4},
        {"to frame 0 after playing into link 2", a.first[1] + 4096, 0},
        {"to the last frame", 4096, stated - 1},
    };
    for (size_t k = 1; k < n; ++k) c.push_back({"to a link's first frame", 4096, a.first[k]});
    if (n >= 3) {
        c.push_back({"back over every join", a.first[n - 1] + 4096, a.plain[0].frames / 3});
        c.push_back({"forward over every join", 4096, a.first[n - 1] + a.plain[n - 1].frames / 3});
        c.push_back({"from the last link back to the middle one", a.first[n - 1] + 4096, a.first[1] + 1234});
    }
    return c;
}

/** Seeks for one chain on one path and lane: every seek lands where the target link, decoded alone, lands. */
void ClCheckSeeks(const std::vector<ClLink>& links, bool http, bool integer, const ClAloneSet& alone,
                  bool every_case = true) {
    const std::string name = ClChainName(links);
    const auto bytes = ClChainBytes(links);
    int64_t stated = -1;
    {
        ClOpened s = ClOpen(name, bytes, http);
        ASSERT_TRUE(s.opened) << s.err;
        stated = s.w->SourceInfo().total_frames;
    }
    EXPECT_EQ(stated, alone.total) << "I4 under I5: the stated length is the frames the links deliver alone";
    auto cases = ClSeekCases(alone, stated);
    if (!every_case) cases.resize(3);
    for (const auto& c : cases) {
        SCOPED_TRACE(std::string(c.what) + " target " + std::to_string(c.target));
        ClOpened o = ClOpen(name, bytes, http);
        ASSERT_TRUE(o.opened) << o.err;
        const int64_t played = ClPlayTo(*o.w, c.play_to, integer);
        const int before = o.fs->requests;
        std::string err;
        const bool sought = o.w->SeekToFrame(c.target, &err);
        EXPECT_TRUE(sought) << err;
        if (!sought) {  // the failure stands; the remaining cases still run
            const Drained want = ClExpectedAfterSeek(links, alone, c.target, integer, http ? -1 : played);
            std::printf("CL I5 %-4s %-5s %-60s %-48s target=%lld SEEK FAILED (%s) want=%lld\n", http ? "http" : "fd",
                        integer ? "int" : "float", name.c_str(), c.what, static_cast<long long>(c.target), err.c_str(),
                        static_cast<long long>(want.frames));
            continue;
        }
        const int seek_requests = o.fs->requests - before;
        const Drained got = ClDrain(*o.w, integer);
        const Drained want = ClExpectedAfterSeek(links, alone, c.target, integer, http ? -1 : played);
        EXPECT_TRUE(got.reached_end);
        EXPECT_EQ(got.end_reason, kEndReasonNone);
        // A final link with no EOS page states its base figure alone, short of what it delivers, so that link alone
        // may deliver nothing from its last delivered frame; there the expected result is the link-alone result, whatever its size.
        const bool last_frame_of_noeos_link = std::string(c.what) == "to the last frame" && !OggPagesOf(links.back().bytes).empty() &&
                                              (OggPagesOf(links.back().bytes).back().flags & 0x04) == 0;
        if (!last_frame_of_noeos_link) EXPECT_GT(want.frames, 0);
        EXPECT_TRUE(ClSame(got, want, integer))
            << "I5: " << ClDiff(got, want, integer, alone.channels, alone.bytes_per_frame);
        if (http) EXPECT_LE(seek_requests, 18) << "requests per seek on a chained HTTP file, bounded";
        std::printf("CL I5 %-4s %-5s %-50s %-48s target=%lld delivered=%lld want=%lld seek_requests=%d\n",
                    http ? "http" : "fd", integer ? "int" : "float", name.c_str(), c.what,
                    static_cast<long long>(c.target), static_cast<long long>(got.frames),
                    static_cast<long long>(want.frames), seek_requests);
    }
    // A seek to the stated length gives end of stream.
    ClOpened o = ClOpen(name, bytes, http);
    ASSERT_TRUE(o.opened) << o.err;
    std::string err;
    ASSERT_TRUE(o.w->SeekToFrame(stated, &err)) << err;
    const Drained end = ClDrain(*o.w, integer);
    EXPECT_TRUE(end.reached_end);
    EXPECT_EQ(end.frames, 0) << "a seek to the stated length delivers nothing";
}

}  // namespace

// Chains (fd): per codec (Vorbis stereo and mono, Opus, Ogg-FLAC 16/24-bit and 48k), plain play of a chain equals its
// links alone back to back, bit for bit (so the first and last frames of every link, the non-zero-granule link, the
// link with no EOS and the Skeleton link included), on the float lane and, for Ogg-FLAC, the integer lane; the stated
// length is the sum of the links alone, net of Opus pre-skip; each prefix of a chain states its own sum.
TEST(CountedLinks, I2I4PlainPlayAndLengthOnFd) {
    for (const auto& links : ClSameShapeChains()) {
        SCOPED_TRACE(ClChainName(links));
        for (int lane = 0; lane < (ClIsFlac(links) ? 2 : 1); ++lane) {
            const bool integer = lane == 1;
            const ClAloneSet alone = ClAloneAll(links, integer, links.size());
            ClCheckPlainAndLength(links, false, integer, alone);
        }
        // Every prefix of two or more links states the sum of its links alone.
        for (size_t m = 2; m < links.size(); ++m) {
            const std::vector<ClLink> prefix(links.begin(), links.begin() + static_cast<std::ptrdiff_t>(m));
            const ClAloneSet alone = ClAloneAll(prefix, false, m);
            ClOpened o = ClOpen(ClChainName(prefix), ClChainBytes(prefix), false);
            ASSERT_TRUE(o.opened) << o.err;
            EXPECT_EQ(o.w->SourceInfo().total_frames, alone.total) << "prefix of " << m << " links";
        }
    }
}

// Seeks (fd): back across a join after playing past it, past a join not yet played, back inside link 1 before the
// join was reached, to frame 0, to the last frame, to each link's first frame, and back and forward over every join
// of a three-to-five-link chain, each landing where the target link decoded alone lands for (F - its first frame),
// the rest of the chain then playing as its links alone; a seek to the stated length gives end of stream. Float lane
// on every chain, the integer lane on the Ogg-FLAC chains.
TEST(CountedLinks, I5SeeksOnFd) {
    for (const auto& links : ClSameShapeChains()) {
        SCOPED_TRACE(ClChainName(links));
        for (int lane = 0; lane < (ClIsFlac(links) ? 2 : 1); ++lane) {
            const bool integer = lane == 1;
            const ClAloneSet alone = ClAloneAll(links, integer, links.size());
            ClCheckSeeks(links, false, integer, alone, !integer);
        }
    }
}

// ── Shape changes ────────────────────────────────────────────────────────────────────────────────────────────────────────────

namespace {

struct ClShapeChain {
    std::vector<ClLink> links;
    size_t counted;  // links before the first that differs in shape
};

std::vector<ClShapeChain> ClShapeChains() {
    return {
        {{ClL("vorbis.ogg"), ClL("vorbis.ogg"), ClL("mono.ogg")}, 2},  // stereo then mono
        {{ClL("vorbis.ogg"), ClL("mono.ogg")}, 1},
        {{ClL("a16.oga"), ClL("a16.oga"), ClL("b24.oga")}, 2},  // 16 then 24 bit
        {{ClL("a16.oga"), ClL("b24.oga")}, 1},
        {{ClL("a16.oga"), ClL("c48.oga"), ClL("a16.oga")}, 1},  // 44.1 then 48 kHz
    };
}

/** Shape changes for one chain on one path and lane. */
void ClCheckShapeChange(const ClShapeChain& sc, bool http, bool integer) {
    const std::string name = ClChainName(sc.links);
    const auto bytes = ClChainBytes(sc.links);
    const ClAloneSet alone = ClAloneAll(sc.links, integer, sc.counted);
    // By play: plain play delivers the counted links alone, then ends with the shape-change reason.
    {
        ClOpened o = ClOpen(name, bytes, http);
        ASSERT_TRUE(o.opened) << o.err;
        EXPECT_EQ(o.w->SourceInfo().total_frames, alone.total) << "I6: the length stops at the change (shortened)";
        const Drained d = ClDrain(*o.w, integer);
        Drained want;
        for (const auto& a : alone.plain) ClAppend(want, a);
        EXPECT_TRUE(d.reached_end);
        EXPECT_EQ(d.end_reason, kEndReasonShapeChanged) << "I6: plain play ends with the G2 reason";
        EXPECT_EQ(d.frames, alone.total);
        EXPECT_TRUE(ClSame(d, want, integer)) << ClDiff(d, want, integer, alone.channels, alone.bytes_per_frame);
        std::printf("CL I6 %-4s %-5s %-44s counted=%zu stated=%lld played=%lld reason=%d\n", http ? "http" : "fd",
                    integer ? "int" : "float", name.c_str(), sc.counted,
                    static_cast<long long>(o.w->SourceInfo().total_frames), static_cast<long long>(d.frames),
                    d.end_reason);
    }
    // The contract: reading exactly
    // the frames left delivers every counted frame; the read after the last of them returns end of stream with no
    // frames, and the shape reason is readable then.
    {
        ClOpened o = ClOpen(name, bytes, http);
        ASSERT_TRUE(o.opened) << o.err;
        const ClExactEnd e = ClReadToStatedExactly(*o.w, alone.total, integer);
        EXPECT_TRUE(e.reached_stated) << "delivered " << e.delivered << " of " << alone.total;
        EXPECT_FALSE(e.eos_with_last) << "the read with the last counted frames does not flag end of stream";
        EXPECT_TRUE(e.next_ok) << "the following read succeeds";
        EXPECT_EQ(e.next_frames, 0) << "the following read delivers nothing";
        EXPECT_TRUE(e.next_eos) << "the following read returns end of stream";
        EXPECT_EQ(e.next_reason, kEndReasonShapeChanged) << "with the shape reason";
    }
    // A seek inside the last counted link plays to the change and ends with the reason.
    {
        const size_t k = sc.counted - 1;
        const int64_t target = alone.first[k] + alone.plain[k].frames / 2;
        ClOpened o = ClOpen(name, bytes, http);
        ASSERT_TRUE(o.opened) << o.err;
        std::string err;
        ASSERT_TRUE(o.w->SeekToFrame(target, &err)) << err;
        const Drained d = ClDrain(*o.w, integer);
        const Drained want = ClAlone(sc.links[k].name, sc.links[k].bytes, integer, target - alone.first[k]);
        EXPECT_EQ(d.end_reason, kEndReasonShapeChanged);
        EXPECT_TRUE(ClSame(d, want, integer)) << ClDiff(d, want, integer, alone.channels, alone.bytes_per_frame);
    }
    // A seek to the stated length (the farthest a seek can be asked: Kotlin clamps) delivers nothing and ends with the
    // shape-change reason (an uncounted link follows). Pinned on the wrapper header's
    // SeekToFrame/EndReason documentation.
    {
        ClOpened o = ClOpen(name, bytes, http);
        ASSERT_TRUE(o.opened) << o.err;
        std::string err;
        ASSERT_TRUE(o.w->SeekToFrame(alone.total, &err)) << err;
        const Drained d = ClDrain(*o.w, integer);
        EXPECT_TRUE(d.reached_end);
        EXPECT_EQ(d.frames, 0);
        EXPECT_EQ(d.end_reason, kEndReasonShapeChanged);
        std::printf("CL I6 %-4s %-5s %-44s seek to stated %lld: frames=%lld reason=%d\n", http ? "http" : "fd",
                    integer ? "int" : "float", name.c_str(), static_cast<long long>(alone.total),
                    static_cast<long long>(d.frames), d.end_reason);
    }
}

}  // namespace

// Shape changes (fd): stereo-then-mono Vorbis and 16-then-24-bit and 44.1-then-48 kHz Ogg-FLAC chains end plain play with the
// shape-change reason after exactly the counted links, which play as they do alone; the stated length stops at the
// change; the read that delivers the last counted frame carries end of stream and the reason; a seek inside the last
// counted link ends with the reason.
TEST(CountedLinks, I6ShapeChangeOnFd) {
    for (const auto& sc : ClShapeChains()) {
        SCOPED_TRACE(ClChainName(sc.links));
        for (int lane = 0; lane < (ClIsFlac(sc.links) ? 2 : 1); ++lane) ClCheckShapeChange(sc, false, lane == 1);
    }
}

// The count's fallbacks: a chain with a link whose first audio page is its last and carries EOS, or with a
// page dropped, takes today's path: on an fd it plays, states and seeks exactly as base (pcm, stated length,
// duration, end reason); over HTTP it decodes as base, with no plain seek beyond base's. The forges are checked first.
TEST(CountedLinks, FallbackChainsAsOnBase) {
    const auto v = ClFixture("vorbis.ogg");
    {
        const auto e = OggFirstAudioPageOnly(v);
        const auto pages = OggPagesOf(e);
        ASSERT_TRUE(OggCrcsValid(e));
        ASSERT_EQ(OggFirstAudioPage(pages), pages.size() - 1) << "the first audio page is the last";
        ASSERT_NE(pages.back().flags & 0x04, 0) << "and carries EOS";
        const auto d = OggDropSecondAudioPage(v);
        ASSERT_TRUE(OggCrcsValid(d));
        ASSERT_EQ(OggPagesOf(d).size() + 1, OggPagesOf(v).size()) << "one page dropped";
    }
    const auto rows = ClBaseRows();
    ASSERT_FALSE(rows.empty()) << "no base rows at " << ClBasePath();
    for (const auto& c : ClFallbackCases()) {
        SCOPED_TRACE(c.name);
        ASSERT_FALSE(c.bytes.empty());
        EXPECT_TRUE(IsChainedOggFile(Fixture(WriteForged("fb_chk_" + c.name, c.bytes)))) << "a chained file";
        const int64_t n = ClFdFrames(c.name, c.bytes);
        for (int kind : {kClPlain, kClBack, kClFwd}) {
            for (int path = 0; path < 2; ++path) {
                const bool http = path == 1;
                const char* p = http ? "http" : "fd";
                SCOPED_TRACE(ClKey(p, c.name, false, kind, ""));
                const ClScenario s = ClRunScenario(c.name, c.bytes, http, false, kind, n);
                const std::string base = ClBase(rows, ClKey(p, c.name, false, kind, "pcm"));
                EXPECT_EQ(ClDigest(s, false), base);
                std::printf("CL FALLBACK %-4s %-22s %-5s stated=%lld frames=%lld strict_requests=%d plain_seeks=%d "
                            "| base %s\n",
                            p, c.name.c_str(), kClKindName[kind], static_cast<long long>(s.stated),
                            static_cast<long long>(s.d.frames), s.strict_requests, s.plain_seeks, base.c_str());
                if (!http) continue;
                EXPECT_LE(s.plain_seeks, std::atoi(ClBase(rows, ClKey(p, c.name, false, kind, "seeks")).c_str()))
                    << "no plain seek beyond base's";
            }
        }
    }
}

// OpenFromFd with map_chained false on a chained file runs exactly as base (plain, back, fwd;
// pcm, stated length, duration, end reason; float and, for Ogg-FLAC, integer).
TEST(CountedLinks, UnmappedFdOpenAsOnBase) {
    const auto rows = ClBaseRows();
    ASSERT_FALSE(rows.empty()) << "no base rows at " << ClBasePath();
    ClKnobs k;
    k.map_chained = false;
    for (const auto& c : ClUnmappedCases()) {
        SCOPED_TRACE(c.name);
        ASSERT_TRUE(IsChainedOggFile(Fixture(WriteForged("um_chk_" + c.name, c.bytes)))) << "a chained file";
        const int64_t n = ClFdFrames(c.name, c.bytes);
        const bool eligible = ClIntegerEligible(c.name, c.bytes);
        for (int lane = 0; lane < (eligible ? 2 : 1); ++lane) {
            const bool integer = lane == 1;
            for (int kind : {kClPlain, kClBack, kClFwd}) {
                SCOPED_TRACE(ClKey("fd", c.name, integer, kind, ""));
                const ClScenario s = ClRunScenario(c.name, c.bytes, false, integer, kind, n, k);
                EXPECT_EQ(ClDigest(s, integer), ClBase(rows, ClKey("fd", c.name, integer, kind, "pcm")));
            }
        }
    }
}

/** The first [n] frames (or fewer, at the end) of a read from where [w] stands. */
Drained ClReadFirst(FfmpegDecoderWrapper& w, int64_t n, bool integer) {
    Drained d;
    std::string err;
    FfmpegDecodeChunk f;
    FfmpegIntegerDecodeChunk i;
    while (d.frames < n) {
        const bool ok = integer ? w.ReadFramesInteger(4096, &i, &err) : w.ReadFrames(4096, &f, &err);
        if (!ok) {
            if (++d.read_failures > 64) break;
            continue;
        }
        d.frames += integer ? i.frame_count : f.frame_count;
        if (integer) d.bytes.insert(d.bytes.end(), i.pcm_bytes.begin(), i.pcm_bytes.end());
        else d.pcm.insert(d.pcm.end(), f.pcm_float_interleaved.begin(), f.pcm_float_interleaved.end());
        if (integer ? i.end_of_stream : f.end_of_stream) {
            d.reached_end = true;
            break;
        }
    }
    d.end_reason = w.EndReason();
    return d;
}

// kOggMaxLinks: a chain of 4,096 tiny links is counted (it states 4,096 times its link); one of
// 4,097 takes today's path: it states, plays its first 200,000 frames and seeks exactly as the same file opened
// unmapped (map_chained false, which UnmappedFdOpenAsOnBase proves is base). The tiny link is mono.ogg cut after its
// second audio page (7,236 bytes; the files are about 30 MB).
TEST(CountedLinks, MoreThan4096LinksTakeTodaysPath) {
    const auto tiny = OggCutAfterAudioPages(ClFixture("mono.ogg"), 2);
    ASSERT_TRUE(OggCrcsValid(tiny));
    const int64_t tiny_frames = ClAlone("tiny_mono", tiny, false).frames;
    ASSERT_GT(tiny_frames, 0);
    for (const size_t links : {size_t{4096}, size_t{4097}}) {
        SCOPED_TRACE(std::to_string(links) + " links");
        const std::vector<std::vector<uint8_t>> parts(links, tiny);
        const auto chain = ClJoin(parts);
        const std::string name = "tiny_chain_" + std::to_string(links);
        ClOpened mapped = ClOpen(name, chain, false);
        ASSERT_TRUE(mapped.opened) << mapped.err;
        const int64_t stated = mapped.w->SourceInfo().total_frames;
        ClKnobs k;
        k.map_chained = false;
        ClOpened plain = ClOpen(name, chain, false, k);
        ASSERT_TRUE(plain.opened) << plain.err;
        const int64_t today = plain.w->SourceInfo().total_frames;
        std::printf("CL LINKS %zu links=%zu bytes stated=%lld today=%lld counted_sum=%lld\n", links, chain.size(),
                    static_cast<long long>(stated), static_cast<long long>(today),
                    static_cast<long long>(tiny_frames * static_cast<int64_t>(links)));
        if (links == 4096) {
            EXPECT_EQ(stated, tiny_frames * 4096) << "4,096 links are counted";
            continue;
        }
        EXPECT_EQ(stated, today) << "more than 4,096 links: today's stated length";
        EXPECT_NE(stated, tiny_frames * 4097) << "not the counted sum";
        EXPECT_EQ(mapped.w->SourceInfo().duration_us, plain.w->SourceInfo().duration_us);
        const Drained a = ClReadFirst(*mapped.w, 200000, false);
        const Drained b = ClReadFirst(*plain.w, 200000, false);
        EXPECT_TRUE(ClSame(a, b, false)) << "plain play as today's: " << a.frames << " vs " << b.frames;
        std::string err;
        const int64_t target = 1000000;
        ASSERT_TRUE(mapped.w->SeekToFrame(target, &err)) << err;
        ASSERT_TRUE(plain.w->SeekToFrame(target, &err)) << err;
        const Drained sa = ClReadFirst(*mapped.w, 100000, false);
        const Drained sb = ClReadFirst(*plain.w, 100000, false);
        EXPECT_TRUE(ClSame(sa, sb, false)) << "a seek as today's: " << sa.frames << " vs " << sb.frames;
    }
}

// A failed link rebuild in play (HTTP, [v, v]): a read fault at the join, armed after the open,
// fails link 2's build. The reads return link 1's frames (bit for bit link 1 alone), then a read fails with
// ffmpeg_link_switch_failed; a later read fails at once, with no read, seek or request on the stream (no new
// rebuild); a seek whose build fails (its reads faulted) fails and leaves the failure latched; a good seek to frame 0
// clears it and plays link 1 again.
TEST(CountedLinksHttp, FailedLinkRebuildIsLatchedUntilASeek) {
    const auto v = ClFixture("vorbis.ogg");
    const auto vv = ClJoin({v, v});
    const auto join = static_cast<int64_t>(v.size());
    int open_strict = 0;
    {
        ClOpened o = ClOpen("rebuild_vv", vv, true);
        ASSERT_TRUE(o.opened) << o.err;
        open_strict = o.open_strict_seeks;
    }
    ClKnobs k;
    k.fault_armed_after_strict = open_strict;
    k.fault_at_or_after = join;
    k.fault_reads = 1;
    ClOpened o = ClOpen("rebuild_vv", vv, true, k);
    ASSERT_TRUE(o.opened) << o.err;
    ASSERT_EQ(o.fs->read_faults, 0) << "the fault is armed only after the open";
    const Drained link1 = ClAlone("rebuild_link1", v, false);
    Drained got;
    std::string err;
    FfmpegDecodeChunk f;
    bool failed = false;
    for (int guard = 0; guard < 100000 && !failed; ++guard) {
        if (!o.w->ReadFrames(4096, &f, &err)) {
            failed = true;
            break;
        }
        got.frames += f.frame_count;
        got.pcm.insert(got.pcm.end(), f.pcm_float_interleaved.begin(), f.pcm_float_interleaved.end());
        if (f.end_of_stream) break;
    }
    ASSERT_TRUE(failed) << "a read fails at the join";
    EXPECT_EQ(o.fs->read_faults, 1) << "the fault fired at the join";
    EXPECT_NE(err.find("ffmpeg_link_switch_failed"), std::string::npos) << err;
    EXPECT_TRUE(ClSame(got, link1, false)) << "the frames before the failure are link 1's: " << got.frames << " of "
                                           << link1.frames;
    const int reads = o.fs->read_calls, seeks = o.fs->seeks, requests = o.fs->requests;
    for (int again = 0; again < 3; ++again) {
        std::string err2;
        EXPECT_FALSE(o.w->ReadFrames(4096, &f, &err2)) << "the failure is latched";
        EXPECT_NE(err2.find("ffmpeg_link_switch_failed"), std::string::npos) << err2;
    }
    EXPECT_EQ(o.fs->read_calls, reads) << "no new rebuild: no read";
    EXPECT_EQ(o.fs->seeks, seeks) << "no new rebuild: no seek";
    EXPECT_EQ(o.fs->requests, requests) << "no new rebuild: no request";
    // A seek whose build fails (every read of the stream faults from here) does not clear the latch: the
    // seek fails, and the next read still fails with the latched error, with no new rebuild, read or request.
    o.fs->fault_armed_after_strict = 0;
    o.fs->fault_at_or_after = -1;
    o.fs->fault_reads = 1000000;
    {
        std::string seek_err;
        const int faults_before = o.fs->read_faults;
        EXPECT_FALSE(o.w->SeekToFrame(0, &seek_err)) << "a seek whose build fails, fails";
        EXPECT_GT(o.fs->read_faults, faults_before) << "the seek's build read the stream and met the fault";
        const int r2 = o.fs->read_calls, s2 = o.fs->seeks, q2 = o.fs->requests;
        std::string err3;
        EXPECT_FALSE(o.w->ReadFrames(4096, &f, &err3)) << "the latch survives a failed seek";
        EXPECT_NE(err3.find("ffmpeg_link_switch_failed"), std::string::npos) << err3;
        EXPECT_EQ(o.fs->read_calls, r2) << "no new rebuild after the failed seek: no read";
        EXPECT_EQ(o.fs->seeks, s2) << "no new rebuild after the failed seek: no seek";
        EXPECT_EQ(o.fs->requests, q2) << "no new rebuild after the failed seek: no request";
        std::printf("CL REBUILD failed seek: err=%s faults=%d read_after=%s\n", seek_err.c_str(),
                    o.fs->read_faults - faults_before, err3.c_str());
    }
    o.fs->fault_reads = 0;
    // A good seek clears it.
    ASSERT_TRUE(o.w->SeekToFrame(0, &err)) << err;
    const Drained after = ClReadFirst(*o.w, 44100, false);
    EXPECT_GE(after.frames, 44100) << "a seek clears the failure";
    EXPECT_EQ(after.read_failures, 0);
    std::printf("CL REBUILD delivered=%lld link1=%lld reads_after_failure=%d after_seek=%lld err=%s\n",
                static_cast<long long>(got.frames), static_cast<long long>(link1.frames), o.fs->read_calls - reads,
                static_cast<long long>(after.frames), err.c_str());
}

// An HTTP join whose window ends short ([v, v]): the server's body ends 1,000 bytes before link
// 1's last byte, in play (armed after the open). The join is not a clean one: no frame of link 2, no end of stream; a
// read fails with ffmpeg_link_ended_short, and the frames delivered are a prefix of link 1 alone.
TEST(CountedLinksHttp, JoinWithAShortWindowIsNotClean) {
    const auto v = ClFixture("vorbis.ogg");
    const auto vv = ClJoin({v, v});
    const auto join = static_cast<int64_t>(v.size());
    int open_strict = 0;
    {
        ClOpened o = ClOpen("short_vv", vv, true);
        ASSERT_TRUE(o.opened) << o.err;
        open_strict = o.open_strict_seeks;
    }
    ClKnobs k;
    k.eof_armed_after_strict = open_strict;
    k.eof_at_or_after = join - 1000;
    ClOpened o = ClOpen("short_vv", vv, true, k);
    ASSERT_TRUE(o.opened) << o.err;
    const Drained link1 = ClAlone("short_link1", v, false);
    Drained got;
    std::string err;
    FfmpegDecodeChunk f;
    bool failed = false, eos = false;
    for (int guard = 0; guard < 100000; ++guard) {
        if (!o.w->ReadFrames(4096, &f, &err)) {
            failed = true;
            break;
        }
        got.frames += f.frame_count;
        got.pcm.insert(got.pcm.end(), f.pcm_float_interleaved.begin(), f.pcm_float_interleaved.end());
        if (f.end_of_stream) {
            eos = true;
            break;
        }
    }
    EXPECT_TRUE(failed) << "a read fails";
    EXPECT_FALSE(eos) << "not a clean end of stream";
    EXPECT_NE(err.find("ffmpeg_link_ended_short"), std::string::npos) << err;
    EXPECT_LT(got.frames, link1.frames) << "short of link 1";
    ASSERT_LE(got.pcm.size(), link1.pcm.size());
    EXPECT_TRUE(got.pcm.empty() ||
                std::memcmp(got.pcm.data(), link1.pcm.data(), got.pcm.size() * sizeof(float)) == 0)
        << "a prefix of link 1 alone";
    std::printf("CL SHORT delivered=%lld link1=%lld failed=%d eos=%d err=%s\n", static_cast<long long>(got.frames),
                static_cast<long long>(link1.frames), failed ? 1 : 0, eos ? 1 : 0, err.c_str());
}

// The chained shape-change fixtures (ShapeChangeEndsTheStreamThere's chained files): a seek to a third of the
// counted length, after reading to the change, lands where the same seek lands in link 1 decoded alone on an fd (its
// pages up to the first BOS page that follows a non-BOS page), after the same read to its end: on the Ogg-FLAC
// stereo-then-mono file both land 43,008 frames early after the drain (FFmpeg's own, standalone too) and exactly when
// fresh.
TEST(CountedLinks, ShapeChangeFixturesSeekAsLinkOneAlone) {
    for (const char* f : {"change_ogg_chained_stereo_then_mono.ogg", "change_oga_chained_flac_44_then_48.oga",
                          "change_oga_chained_flac_stereo_then_mono.oga"}) {
        SCOPED_TRACE(f);
        const auto b = ReadBytes(Fixture(f));
        ASSERT_FALSE(b.empty()) << "fixture absent";
        size_t cut = 0;
        bool seen_non_bos = false;
        for (const auto& p : OggPagesOf(b)) {
            if ((p.flags & 0x02) && seen_non_bos) { cut = p.at; break; }
            if (!(p.flags & 0x02)) seen_non_bos = true;
        }
        ASSERT_GT(cut, 0u) << "a chained file";
        const std::vector<uint8_t> link1(b.begin(), b.begin() + static_cast<std::ptrdiff_t>(cut));
        for (int lane = 0; lane < 2; ++lane) {
            const bool integer = lane == 1;
            ClOpened o = ClOpen(std::string("shape_") + f, b, false);
            ASSERT_TRUE(o.opened) << o.err;
            if (integer && !o.w->IsIntegerEligible()) continue;
            const Drained first = ClDrain(*o.w, integer);
            ASSERT_EQ(first.end_reason, kEndReasonShapeChanged);
            const int64_t target = first.frames / 3;
            std::string err;
            ASSERT_TRUE(o.w->SeekToFrame(target, &err)) << err;
            const Drained got = ClDrain(*o.w, integer);
            const Drained want = ClAlone(std::string("shape_link1_") + f, link1, integer, target, first.frames + 1);
            std::printf("CL SHAPE-SEEK %-46s %-5s counted=%lld target=%lld delivered=%lld want=%lld\n", f,
                        integer ? "int" : "float", static_cast<long long>(first.frames),
                        static_cast<long long>(target), static_cast<long long>(got.frames),
                        static_cast<long long>(want.frames));
            EXPECT_GT(want.frames, 0);
            EXPECT_EQ(got.end_reason, kEndReasonShapeChanged);
            EXPECT_TRUE(ClSame(got, want, integer)) << "delivered " << got.frames << " want " << want.frames;
        }
    }
}

// ── HTTP ──────────────────────────────────────────────────────────────────────────────────────────────────────────

// The bridge cache resolves the five methods it needs, by the names and signatures of the real StreamHandleBridge
// (the table above, pinned on the JVM side by StreamHandleBridgeSignaturePinTest), and asks for nothing else.
TEST(CountedLinksHttp, BridgeMethodsResolvedWithPinnedSignatures) {
    ClOpened o = ClOpen("bridge_vorbis", ClFixture("vorbis.ogg"), true);
    ASSERT_TRUE(o.opened) << o.err;
    for (int i = 0; i < kFakeMethodCount; ++i) {
        EXPECT_TRUE(g_fake_resolved[i]) << kFakeBridgeMethods[i].name << " " << kFakeBridgeMethods[i].sig;
    }
    for (const auto& miss : g_fake_lookup_misses) ADD_FAILURE() << "lookup outside the pinned table: " << miss;
    EXPECT_GT(o.fs->length_calls, 0) << "the wrapper reads the size";
}

// The tail-check sequence on a single-link file: the tail request from max(prefix end, size - 65,307), then one strict
// request back to the prefix end (the end of the last replayed read that covers the head group, OggReplayPrefixEnd:
// 8,192 under the fake's cap); both 206; the stream stands at the prefix end with nothing latched. Vorbis (25 KB: the
// tail starts at the prefix end, the stream already there, still a request) and Opus (137 KB). A single-link file no
// larger than the prefix gets its verdict from the prefix and makes no tail request.
TEST(CountedLinksHttp, TailCheckSequenceOnSingleLinks) {
    for (const char* f : {"vorbis.ogg", "opus.opus"}) {
        SCOPED_TRACE(f);
        const auto b = ClFixture(f);
        const int64_t prefix = OggReplayPrefixEnd(b, ClKnobs().max_read);
        const int64_t tail = std::max<int64_t>(prefix, static_cast<int64_t>(b.size()) - 65307);
        ClOpened o = ClOpen(std::string("seq_") + f, b, true);
        ASSERT_TRUE(o.opened) << o.err;
        const auto strict = o.OpenStrictLog();
        ASSERT_EQ(strict.size(), 2u);
        EXPECT_EQ(strict[0].offset, tail);
        EXPECT_EQ(strict[0].outcome, 206);
        EXPECT_EQ(strict[1].offset, prefix);
        EXPECT_EQ(strict[1].outcome, 206);
        EXPECT_FALSE(o.open_range_unsupported);
        EXPECT_EQ(o.w->SourceInfo().total_frames, 0) << "F6: a single-link HTTP Ogg states no length, as on base";
        std::printf("CL SEQ %-10s size=%zu prefix=%lld tail=%lld strict=[%lld %d, %lld %d] open_requests=%d\n", f,
                    b.size(), static_cast<long long>(prefix), static_cast<long long>(tail),
                    static_cast<long long>(strict[0].offset), strict[0].outcome,
                    static_cast<long long>(strict[1].offset), strict[1].outcome, o.open_requests);
    }
    // The side effect of the amended prefix: a whole single-link file inside it (a 32,768-byte cap holds all of
    // vorbis.ogg's 25,260 bytes) gets its verdict from the prefix, with no strict request, and plays as base.
    {
        SCOPED_TRACE("file within the prefix");
        const auto b = ClFixture("vorbis.ogg");
        ClKnobs k;
        k.max_read = 32768;
        ASSERT_EQ(OggReplayPrefixEnd(b, k.max_read), static_cast<int64_t>(b.size())) << "the prefix holds the file";
        ClOpened o = ClOpen("seq_whole_vorbis.ogg", b, true, k);
        ASSERT_TRUE(o.opened) << o.err;
        EXPECT_EQ(o.open_strict_requests, 0) << "no tail request";
        EXPECT_EQ(o.fs->strict_seeks, 0);
        const auto rows = ClBaseRows();
        EXPECT_EQ(ClDigest(ClRunScenario("vorbis.ogg", b, true, false, kClPlain, 0, k), false),
                  ClBase(rows, ClKey("http", "vorbis.ogg", false, kClPlain, "pcm")))
            << "plays as base";
    }
}

namespace {

std::vector<std::vector<ClLink>> ClHttpChains() {
    return {
        {ClL("vorbis.ogg"), ClL("vorbis.ogg")},
        {ClL("vorbis.ogg"), ClL("vorbis_gran.ogg"), ClL("vorbis_noeos.ogg")},
        {ClL("opus.opus"), ClL("opus.opus")},
        {ClL("opus.opus"), ClOpusGran(), ClOpusNoEos()},
        {ClL("a16.oga"), ClL("a16.oga")},
        {ClL("a16.oga"), ClFlacGran(), ClFlacNoEos()},
    };
}

}  // namespace

// Over HTTP: a chained file (Vorbis and Opus, with a non-zero-first-granule link and a link with no EOS,
// and Ogg-FLAC) states the sum of its links alone on an fd and plays them back to back bit for bit (first and last
// frames of every link: the unsized window skips the ogg_get_length the fd reference runs), with no request after the
// open; the open's requests are bounded.
TEST(CountedLinksHttp, I2I4I8ChainedPlainPlayAndLength) {
    for (const auto& links : ClHttpChains()) {
        SCOPED_TRACE(ClChainName(links));
        for (int lane = 0; lane < (ClIsFlac(links) ? 2 : 1); ++lane) {
            const bool integer = lane == 1;
            ClCheckPlainAndLength(links, true, integer, ClAloneAll(links, integer, links.size()));
        }
    }
}

// Seeks over HTTP: the seeks of I5SeeksOnFd on the chained HTTP files, each against the target link alone on an fd;
// requests per seek bounded (18) and printed.
TEST(CountedLinksHttp, I5ChainedSeeks) {
    for (const auto& links : ClHttpChains()) {
        SCOPED_TRACE(ClChainName(links));
        const ClAloneSet alone = ClAloneAll(links, false, links.size());
        ClCheckSeeks(links, true, false, alone);
    }
}

// Over HTTP: the shape-change chains end with the reason after the counted links, the length stops at the change.
TEST(CountedLinksHttp, I6ShapeChange) {
    for (const auto& sc : ClShapeChains()) {
        SCOPED_TRACE(ClChainName(sc.links));
        ClCheckShapeChange(sc, true, false);
        if (ClIsFlac(sc.links)) ClCheckShapeChange(sc, true, true);
    }
}

// A non-Ogg open over HTTP issues no strict seek and no plain seek or request beyond base's (the peek replays its
// four bytes). Also held by the single-link io rows; stated here alone.
TEST(CountedLinksHttp, I8NonOggOpenIssuesNoSeekBeyondBase) {
    const auto rows = ClBaseRows();
    ASSERT_FALSE(rows.empty()) << "no base rows at " << ClBasePath();
    for (const char* f : {"i7_mp3_cbr_stereo.mp3", "i7_wav16.wav"}) {
        SCOPED_TRACE(f);
        const ClScenario s = ClRunScenario(f, ReadBytes(Fixture(f)), true, false, kClPlain, 0);
        ASSERT_TRUE(s.opened);
        EXPECT_EQ(s.strict_seeks, 0);
        EXPECT_EQ(ClIo(s), ClBase(rows, ClKey("http", f, false, kClPlain, "io")));
    }
}

// Each failure of the tail check, with what the stream saw and what played (today's path = base's bytes and length).
TEST(CountedLinksHttp, FailuresOfTheTailCheckAndTheWalk) {
    const auto rows = ClBaseRows();
    ASSERT_FALSE(rows.empty()) << "no base rows at " << ClBasePath();
    const auto v = ClFixture("vorbis.ogg");
    const auto op = ClFixture("opus.opus");
    const int64_t nv = ClFdFrames("vorbis.ogg", v);
    const auto vv = ClChainBytes(ClChainVV());
    const auto oo = ClChainBytes(ClChainOO());
    const std::string vv_name = ClChainName(ClChainVV());
    const std::string oo_name = ClChainName(ClChainOO());
    auto as_base = [&](const ClScenario& s, const std::string& name, int kind) {
        EXPECT_EQ(ClDigest(s, false), ClBase(rows, ClKey("http", name, false, kind, "pcm"))) << "today's path";
    };

    // No size (a transcode): today's path, no strict request, base's plain requests.
    {
        SCOPED_TRACE("no size");
        ClKnobs k;
        k.stated_size = -1;
        for (int kind : {kClPlain, kClBack}) {
            const ClScenario s = ClRunScenario("vorbis.ogg", v, true, false, kind, nv, k);
            as_base(s, "vorbis.ogg", kind);
            EXPECT_EQ(ClIo(s), ClBase(rows, ClKey("http", "vorbis.ogg", false, kind, "io")));
            EXPECT_EQ(s.strict_seeks, 0);
        }
        const ClScenario c = ClRunScenario(vv_name, vv, true, false, kClPlain, 0, k);
        as_base(c, vv_name, kClPlain);
        EXPECT_EQ(c.strict_seeks, 0);
    }
    // A refused 200 tail: one strict request, refused; nothing latched, the old position kept; today's path, the
    // replay surviving it (single-link bytes, and a seek back, as base's).
    {
        SCOPED_TRACE("refused 200 tail");
        ClKnobs k;
        k.fallback200 = true;
        {
            ClOpened o = ClOpen("vorbis.ogg", v, true, k);
            ASSERT_TRUE(o.opened) << o.err;
            const auto strict = o.OpenStrictLog();
            ASSERT_EQ(strict.size(), 1u) << "one refused request and nothing more";
            EXPECT_EQ(strict[0].outcome, 2000) << "the strict seek's 200, refused";
        }
        for (int kind : {kClPlain, kClBack}) {
            const ClScenario s = ClRunScenario("vorbis.ogg", v, true, false, kind, nv, k);
            as_base(s, "vorbis.ogg", kind);
            EXPECT_EQ(s.strict_requests, 1);
        }
        const ClScenario c = ClRunScenario(vv_name, vv, true, false, kClPlain, 0, k);
        as_base(c, vv_name, kClPlain);
        EXPECT_EQ(c.strict_requests, 1);
    }
    // A 416 tail (an overstated size): one strict request, refused; today's path.
    {
        SCOPED_TRACE("416 tail");
        ClKnobs k;
        k.stated_size = static_cast<int64_t>(v.size()) + 200000;
        const ClScenario s = ClRunScenario("vorbis.ogg", v, true, false, kClPlain, nv, k);
        as_base(s, "vorbis.ogg", kClPlain);
        EXPECT_EQ(s.strict_requests, 1);
    }
    // A read fault in the scan after a 206. Opus (tail beyond the prefix): the tell check finds the stream displaced,
    // one strict request back to the prefix end, today's path. Vorbis (tail at the prefix end): the tell matches, no
    // resume, today's path. The replay survives both.
    {
        SCOPED_TRACE("scan read fault");
        ClKnobs k;
        k.fault_armed_after_strict = 1;
        k.fault_reads = 1;
        {
            ClOpened o = ClOpen("opus.opus", op, true, k);
            ASSERT_TRUE(o.opened) << o.err;
            EXPECT_EQ(o.fs->read_faults, 1);
            const auto strict = o.OpenStrictLog();
            ASSERT_EQ(strict.size(), 2u);
            EXPECT_EQ(strict[1].offset, OggReplayPrefixEnd(op, k.max_read)) << "back to the prefix end";
        }
        as_base(ClRunScenario("opus.opus", op, true, false, kClPlain, 0, k), "opus.opus", kClPlain);
        {
            ClOpened o = ClOpen("vorbis.ogg", v, true, k);
            ASSERT_TRUE(o.opened) << o.err;
            EXPECT_EQ(o.fs->read_faults, 1);
            EXPECT_EQ(o.open_strict_requests, 1) << "the stream stood at the prefix end: no resume";
        }
        for (int kind : {kClPlain, kClBack}) as_base(ClRunScenario("vorbis.ogg", v, true, false, kind, nv, k),
                                                     "vorbis.ogg", kind);
    }
    // A failed resume: the scan faults, the stream is displaced, the strict request back fails: the open fails.
    {
        SCOPED_TRACE("failed resume");
        ClKnobs k;
        k.fault_armed_after_strict = 1;
        k.fault_reads = 1;
        k.strict_refuse_from = 2;
        ClOpened o = ClOpen("opus.opus", op, true, k);
        EXPECT_FALSE(o.opened) << "nothing reads on from the wrong place";
        EXPECT_EQ(o.fs->strict_requests, 2);
    }
    // A fault mid-walk (after the resume): the replay retired, one strict request back to the start, today's path;
    // bytes and length identical to base's for this play. At the walk's first read, and in the middle of link 2.
    for (int64_t at : {int64_t{-1}, static_cast<int64_t>(oo.size() * 3 / 4)}) {
        SCOPED_TRACE("fault mid-walk at " + std::to_string(at));
        ClKnobs k;
        k.fault_armed_after_strict = 2;
        k.fault_at_or_after = at;
        k.fault_reads = 1;
        {
            ClOpened o = ClOpen(oo_name, oo, true, k);
            ASSERT_TRUE(o.opened) << o.err;
            EXPECT_EQ(o.fs->read_faults, 1);
            const auto strict = o.OpenStrictLog();
            ASSERT_EQ(strict.size(), 3u);
            EXPECT_EQ(strict[2].offset, 0) << "the return to the start";
            EXPECT_EQ(o.w->SourceInfo().total_frames, 0) << "today's path over HTTP states no length";
        }
        as_base(ClRunScenario(oo_name, oo, true, false, kClPlain, 0, k), oo_name, kClPlain);
    }
    // The return to the start answered by a 200 (a server answering bytes=0- in full): accepted, swapped at 0, no
    // latch; today's path.
    {
        SCOPED_TRACE("strict seek to 0 answered by a 200");
        ClKnobs k;
        k.fault_armed_after_strict = 2;
        k.fault_reads = 1;
        k.answer200_at_zero = true;
        ClOpened o = ClOpen(vv_name, vv, true, k);
        ASSERT_TRUE(o.opened) << o.err;
        const auto strict = o.OpenStrictLog();
        ASSERT_EQ(strict.size(), 3u);
        EXPECT_EQ(strict[2].offset, 0);
        EXPECT_EQ(strict[2].outcome, 200) << "a 200 at offset 0 is the bytes asked for: accepted";
        as_base(ClRunScenario(vv_name, vv, true, false, kClPlain, 0, k), vv_name, kClPlain);
    }
    // A size within the prefix: the verdict from the prefix, no request.
    for (const char* f : {"vorbis.ogg", "skel_vorbis.ogg"}) {
        SCOPED_TRACE(std::string("size within the prefix: ") + f);
        const std::string name = std::string("headonly_") + f;
        const auto head = ClHeadOnly(ClFixture(f));
        ClOpened o = ClOpen(name, head, true);
        EXPECT_EQ(o.open_strict_requests, 0);
        EXPECT_EQ(o.fs->strict_seeks, 0);
        as_base(ClRunScenario(name, head, true, false, kClPlain, 0), name, kClPlain);
    }
}

// ── Timing bounds ─────────────────────────────────────────────────────────────

// The tail check adds no more than 5 ms to the open of a large single-link Vorbis file (about 25 MB); the walk and the
// light opens add no more than 150 ms to the open of a 60 MB, 10-link chained file. Medians of repeated fd opens,
// against base's medians recorded on this device. The 10-link file also states the sum of its links' stated lengths.
TEST(CountedLinksTiming, OpenCostWithinSealBounds) {
    const auto rows = ClBaseRows();
    ASSERT_FALSE(rows.empty()) << "no base rows at " << ClBasePath();
    const std::string large = ClForgeLargeSingle();
    const int64_t large_us = ClMedianOpenUs(large, 9);
    ClRemoveForge(large);
    const std::string chain10 = ClForgeChain10();
    const int64_t chain_us = ClMedianOpenUs(chain10, 5);
    int64_t chain_stated = -1;
    {
        FfmpegDecoderWrapper w;
        std::string err;
        if (w.OpenFromFd(OpenFd(Fixture(chain10)), &err)) chain_stated = w.SourceInfo().total_frames;
    }
    ClRemoveForge(chain10);
    int64_t link_frames = -1;  // the repeated link alone states its own length (Vorbis: no padding, stated = played)
    {
        FfmpegDecoderWrapper w;
        std::string err;
        const std::string one = WriteForged("cl_repeat290", OggRepeatAudio(ClFixture("vorbis.ogg"), 290));
        if (w.OpenFromFd(OpenFd(Fixture(one)), &err)) link_frames = w.SourceInfo().total_frames;
        ClRemoveForge(one);
    }
    ASSERT_GT(link_frames, 0);
    const int64_t base_large = std::atoll(ClBase(rows, "time:open_large_single_us").c_str());
    const int64_t base_chain = std::atoll(ClBase(rows, "time:open_chain10_us").c_str());
    ASSERT_GT(large_us, 0);
    ASSERT_GT(chain_us, 0);
    EXPECT_LE(large_us - base_large, 5000) << "tail check: " << large_us << " us against base " << base_large;
    EXPECT_LE(chain_us - base_chain, 150000) << "walk + light opens: " << chain_us << " us against base " << base_chain;
    EXPECT_EQ(chain_stated, 10 * link_frames) << "ten links state ten times the link's own stated length";
    std::printf("CL TIME large single open %lld us (base %lld, +%lld); 10-link 60 MB open %lld us (base %lld, +%lld); "
                "10-link stated %lld = 10 x %lld\n",
                static_cast<long long>(large_us), static_cast<long long>(base_large),
                static_cast<long long>(large_us - base_large), static_cast<long long>(chain_us),
                static_cast<long long>(base_chain), static_cast<long long>(chain_us - base_chain),
                static_cast<long long>(chain_stated), static_cast<long long>(link_frames));
}

// ── Diagnostics (DISABLED_: run by name; they print and assert nothing) ────────────────────────────────────────────

namespace {

void ClDiagIoTrace(const char* fixture, int kind) {
    const auto b = ClFixture(fixture);
    const int64_t n = ClAlone(fixture, b, false).frames;
    ClOpened o = ClOpen(std::string("diag_") + fixture, b, true);
    if (!o.opened) {
        std::printf("DIAG %s open failed\n", fixture);
        return;
    }
    const size_t reads_at_open = o.fs->read_trace.size(), seeks_at_open = o.fs->seek_trace.size();
    const int64_t play_to = kind == kClBack ? n * 3 / 4 : 4096, target = kind == kClBack ? n / 4 : n / 2;
    ClPlayTo(*o.w, play_to, false);
    const size_t reads_at_seek = o.fs->read_trace.size(), seeks_at_seek = o.fs->seek_trace.size();
    std::string err;
    o.w->SeekToFrame(target, &err);
    const Drained d = ClDrain(*o.w, false);
    std::printf("DIAG %s %s n=%lld frames=%lld size=%zu open: reads=%zu seeks=%zu; play: reads=%zu seeks=%zu\n", fixture,
                kClKindName[kind], static_cast<long long>(n), static_cast<long long>(d.frames), b.size(),
                reads_at_open, seeks_at_open, reads_at_seek - reads_at_open, seeks_at_seek - seeks_at_open);
    for (size_t i = 0; i < o.fs->seek_trace.size(); ++i) {
        const auto& t = o.fs->seek_trace[i];
        std::printf("DIAG   seek#%zu %s offset=%lld from_pos=%lld%s\n", i, t[2] ? "strict" : "plain",
                    static_cast<long long>(t[0]), static_cast<long long>(t[1]),
                    i < seeks_at_open ? " (open)" : i < seeks_at_seek ? " (play)" : " (seek+drain)");
    }
    std::string reads;
    for (size_t i = 0; i < o.fs->read_trace.size() && i < 40; ++i) {
        reads += std::to_string(o.fs->read_trace[i][0]) + "+" + std::to_string(o.fs->read_trace[i][1]) + " ";
        if (i + 1 == reads_at_open) reads += "| ";
        if (i + 1 == reads_at_seek) reads += "|| ";
    }
    std::printf("DIAG   reads %s\n", reads.c_str());
    for (const auto& r : o.fs->log) {
        std::printf("DIAG   request %s offset=%lld outcome=%d\n", r.strict ? "strict" : "plain",
                    static_cast<long long>(r.offset), r.outcome);
    }
}

/** Seeks against the wrapper's own map: each link's first frame taken from the stated length of the chain before it. */
void ClDiagStatedMap(const std::vector<ClLink>& links, bool http) {
    const std::string name = ClChainName(links);
    const ClAloneSet alone = ClAloneAll(links, false, links.size());
    ClAloneSet smap = alone;
    for (size_t k = 1; k < links.size(); ++k) {
        if (k == 1) {
            // A single link states its base figure (Opus pre-skip included), not its span in a chain: link 1's span
            // is read as half the stated length of [link1, link1].
            const std::vector<ClLink> twice = {links[0], links[0]};
            ClOpened p = ClOpen(ClChainName(twice), ClChainBytes(twice), false);
            smap.first[1] = p.opened ? p.w->SourceInfo().total_frames / 2 : -1;
            continue;
        }
        const std::vector<ClLink> prefix(links.begin(), links.begin() + static_cast<std::ptrdiff_t>(k));
        ClOpened p = ClOpen(ClChainName(prefix), ClChainBytes(prefix), false);
        smap.first[k] = p.opened ? p.w->SourceInfo().total_frames : -1;
    }
    {
        ClOpened whole = ClOpen(name, ClChainBytes(links), http);
        smap.total = whole.opened ? whole.w->SourceInfo().total_frames : -1;
    }
    std::string firsts;
    for (size_t k = 0; k < links.size(); ++k)
        firsts += std::to_string(alone.first[k]) + "/" + std::to_string(smap.first[k]) + " ";
    std::printf("DIAG MAP %s %s firsts(delivered/stated)=%s total=%lld/%lld\n", http ? "http" : "fd", name.c_str(),
                firsts.c_str(), static_cast<long long>(alone.total), static_cast<long long>(smap.total));
    auto cases = ClSeekCases(alone, smap.total);
    cases.push_back({"to the delivered total", 0, alone.total});
    cases.push_back({"to the stated total", 0, smap.total});
    for (const auto& c : cases) {
        ClOpened o = ClOpen(name, ClChainBytes(links), http);
        if (!o.opened) continue;
        const int64_t played = ClPlayTo(*o.w, c.play_to, false);
        std::string err;
        o.w->SeekToFrame(c.target, &err);
        const Drained got = ClDrain(*o.w, false);
        const Drained want_d = ClExpectedAfterSeek(links, alone, c.target, false, http ? -1 : played);
        const Drained want_s = ClExpectedAfterSeek(links, smap, c.target, false, http ? -1 : played);
        std::printf("DIAG I5 %s %-44s target=%lld delivered=%lld want_by_delivered_map=%lld (%s) "
                    "want_by_stated_map=%lld (%s) end_reason=%d\n",
                    http ? "http" : "fd", c.what, static_cast<long long>(c.target),
                    static_cast<long long>(got.frames), static_cast<long long>(want_d.frames),
                    ClSame(got, want_d, false) ? "same" : "DIFF", static_cast<long long>(want_s.frames),
                    ClSame(got, want_s, false) ? "same" : "DIFF", got.end_reason);
    }
}

}  // namespace

TEST(CountedLinksDiag, DISABLED_IoTraceOfSingleLinkSeeks) {
    ClDiagIoTrace("skel_vorbis.ogg", kClFwd);
    ClDiagIoTrace("mono.ogg", kClBack);
    ClDiagIoTrace("vorbis_gran.ogg", kClFwd);
}

TEST(CountedLinksDiag, DISABLED_SeeksAgainstTheStatedMap) {
    const std::vector<ClLink> v5 = {ClL("vorbis.ogg"), ClL("vorbis_gran.ogg"), ClL("vorbis_noeos.ogg"),
                                    ClL("skel_vorbis.ogg"), ClL("vorbis.ogg")};
    const std::vector<ClLink> v3 = {ClL("vorbis.ogg"), ClL("vorbis_gran.ogg"), ClL("vorbis_noeos.ogg")};
    const std::vector<ClLink> o3 = {ClL("opus.opus"), ClOpusGran(), ClOpusNoEos()};
    ClDiagStatedMap(v5, false);
    ClDiagStatedMap(o3, false);
    ClDiagStatedMap(v3, true);
    ClDiagStatedMap(o3, true);
}

// The shape-change seek, like for like: the chain and link 1 alone each seeked fresh (no play first) and after a
// drain to their end.
TEST(CountedLinksDiag, DISABLED_ShapeChangeSeekLikeForLike) {
    for (const char* f : {"change_ogg_chained_stereo_then_mono.ogg", "change_oga_chained_flac_44_then_48.oga",
                          "change_oga_chained_flac_stereo_then_mono.oga"}) {
        const auto b = ReadBytes(Fixture(f));
        size_t cut = 0;
        bool seen_non_bos = false;
        for (const auto& p : OggPagesOf(b)) {
            if ((p.flags & 0x02) && seen_non_bos) {
                cut = p.at;
                break;
            }
            if (!(p.flags & 0x02)) seen_non_bos = true;
        }
        if (cut == 0) continue;
        const std::vector<uint8_t> link1(b.begin(), b.begin() + static_cast<std::ptrdiff_t>(cut));
        const int64_t counted = ClAlone(std::string("lfl_link1_") + f, link1, false).frames;
        const int64_t target = counted / 3;
        for (int drained = 0; drained < 2; ++drained) {
            ClOpened o = ClOpen(std::string("lfl_") + f, b, false);
            if (!o.opened) continue;
            if (drained) ClDrain(*o.w, false);
            std::string err;
            o.w->SeekToFrame(target, &err);
            const Drained got = ClDrain(*o.w, false);
            const Drained alone =
                ClAlone(std::string("lfl_link1_") + f, link1, false, target, drained ? counted + 1 : -1);
            std::printf("DIAG SHAPE %-46s %-7s target=%lld chain=%lld link1_alone=%lld (%s)\n", f,
                        drained ? "drained" : "fresh", static_cast<long long>(target),
                        static_cast<long long>(got.frames), static_cast<long long>(alone.frames),
                        ClSame(got, alone, false) ? "same" : "DIFF");
        }
    }
}

// ── Re-paged links: libogg-style paging ──────────────────────────────────────────────────────────
//
// Every fixture above is FFmpeg-muxed: no packet continued across pages, no page with granule -1, no header that spans
// pages. The re-pager below rewrites a single-stream link with the same packets in libogg's manner: pages hold at most
// 255 lacing values (a long packet continues on the next page), some audio pages are cut mid-packet at a byte budget
// (the next page carries the continued flag), a page that completes no packet has granule -1, and, optionally, the
// comment header is enlarged past a page (as cover art is) so the header spans pages. Packets, their order and every
// completed packet's granule are kept; CRCs and page sequence numbers are recomputed.

namespace {

struct RpPacket {
    std::vector<uint8_t> data;
    size_t page = 0;  // the original page it completes on
};

uint32_t RpLe32(const uint8_t* p) { return uint32_t(p[0]) | uint32_t(p[1]) << 8 | uint32_t(p[2]) << 16 | uint32_t(p[3]) << 24; }
void RpPutLe32(std::vector<uint8_t>& v, size_t at, uint32_t x) {
    for (int k = 0; k < 4; ++k) v[at + k] = static_cast<uint8_t>(x >> (8 * k));
}

/** The comment packet with one more comment, [extra] bytes long (Vorbis 0x03 "vorbis", "OpusTags", FLAC block 4). */
std::vector<uint8_t> RpEnlargeComment(const std::vector<uint8_t>& pkt, size_t extra) {
    size_t off = 0;
    bool flac = false;
    if (pkt.size() > 7 && pkt[0] == 0x03 && std::memcmp(&pkt[1], "vorbis", 6) == 0) off = 7;
    else if (pkt.size() > 8 && std::memcmp(&pkt[0], "OpusTags", 8) == 0) off = 8;
    else if (pkt.size() > 4 && (pkt[0] & 0x7F) == 4) { off = 4; flac = true; }
    else return {};
    size_t pos = off + 4 + RpLe32(&pkt[off]);
    const size_t count_at = pos;
    const uint32_t count = RpLe32(&pkt[count_at]);
    pos += 4;
    for (uint32_t c = 0; c < count; ++c) pos += 4 + RpLe32(&pkt[pos]);
    std::string comment = "COMMENT=" + std::string(extra, 'x');
    std::vector<uint8_t> add(4 + comment.size());
    RpPutLe32(add, 0, static_cast<uint32_t>(comment.size()));
    std::memcpy(add.data() + 4, comment.data(), comment.size());
    std::vector<uint8_t> out(pkt.begin(), pkt.begin() + static_cast<std::ptrdiff_t>(pos));
    out.insert(out.end(), add.begin(), add.end());
    out.insert(out.end(), pkt.begin() + static_cast<std::ptrdiff_t>(pos), pkt.end());
    RpPutLe32(out, count_at, count + 1);
    if (flac) {
        const size_t len = out.size() - 4;
        out[1] = static_cast<uint8_t>(len >> 16);
        out[2] = static_cast<uint8_t>(len >> 8);
        out[3] = static_cast<uint8_t>(len);
    }
    return out;
}

/** FFmpeg's duration of every audio packet of [link], in order (empty when the demuxer does not give them all). */
std::vector<int64_t> RpPacketDurations(const std::vector<uint8_t>& link, const std::string& name) {
    std::vector<int64_t> d;
    AVFormatContext* fmt = nullptr;
    if (avformat_open_input(&fmt, Fixture(WriteForged("rp_dur_" + name, link)).c_str(), nullptr, nullptr) < 0) return d;
    AVPacket* pkt = av_packet_alloc();
    while (av_read_frame(fmt, pkt) >= 0) {
        if (pkt->stream_index == 0) d.push_back(pkt->duration);
        av_packet_unref(pkt);
    }
    av_packet_free(&pkt);
    avformat_close_input(&fmt);
    return d;
}

/** Writes libogg-style pages. */
class RpPager {
public:
    explicit RpPager(uint32_t serial) : serial_(serial) {}

    struct Piece {
        const std::vector<uint8_t>* pkt;
        size_t from, to;
        int64_t end_granule;  // the packet's end granule when [to] completes it (-2: unknown)
    };

    // One page of [pieces]; granule = that of the last packet it completes, or -1 when it completes none.
    void Page(const std::vector<Piece>& pieces, bool bos, bool eos) {
        std::vector<uint8_t> lacing;
        std::vector<uint8_t> body;
        int64_t granule = -1;
        for (const auto& p : pieces) {
            const size_t len = p.to - p.from;
            const bool completes = p.to == p.pkt->size();
            for (size_t k = 0; k < len / 255; ++k) lacing.push_back(255);
            if (completes) {
                lacing.push_back(static_cast<uint8_t>(len % 255));
                granule = p.end_granule;
            } else {
                assert_ok_ = assert_ok_ && len % 255 == 0;
            }
            body.insert(body.end(), p.pkt->begin() + static_cast<std::ptrdiff_t>(p.from),
                        p.pkt->begin() + static_cast<std::ptrdiff_t>(p.to));
        }
        assert_ok_ = assert_ok_ && lacing.size() <= 255 && granule != -2;
        const size_t at = out_.size();
        out_.resize(at + 27 + lacing.size());
        std::memcpy(&out_[at], "OggS", 4);
        out_[at + 4] = 0;
        out_[at + 5] = static_cast<uint8_t>((continued_ ? 0x01 : 0) | (bos ? 0x02 : 0) | (eos ? 0x04 : 0));
        const uint64_t g = static_cast<uint64_t>(granule);
        for (int k = 0; k < 8; ++k) out_[at + 6 + k] = static_cast<uint8_t>(g >> (8 * k));
        RpPutLe32(out_, at + 14, serial_);
        RpPutLe32(out_, at + 18, seq_++);
        out_[at + 26] = static_cast<uint8_t>(lacing.size());
        std::memcpy(&out_[at + 27], lacing.data(), lacing.size());
        out_.insert(out_.end(), body.begin(), body.end());
        OggPageAt pa;
        pa.at = at;
        pa.len = out_.size() - at;
        OggSeal(out_, pa);
        continued_ = !pieces.empty() && pieces.back().to != pieces.back().pkt->size();
    }

    // Packets laid into pages greedily under the 255-lacing cap, with a forced page end after each (packet, byte) cut
    // in [cuts] (byte a multiple of 255 inside the packet; byte 0: before the packet) and after the last packet.
    void Packets(const std::vector<const std::vector<uint8_t>*>& pkts, const std::vector<int64_t>& end_granules,
                 const std::vector<std::pair<size_t, size_t>>& cuts, bool eos_at_end) {
        std::vector<Piece> page;
        size_t lacings = 0;
        for (size_t j = 0; j < pkts.size(); ++j) {
            size_t from = 0;
            const size_t n = pkts[j]->size();
            // A cut at byte 0: the page ends before this packet.
            for (const auto& c : cuts) {
                if (c.first == j && c.second == 0 && !page.empty()) {
                    Page(page, false, false);
                    page.clear();
                    lacings = 0;
                }
            }
            while (true) {
                size_t stop = n;
                for (const auto& c : cuts) {
                    if (c.first == j && c.second > from && c.second < stop) stop = c.second;
                }
                // Fit under the cap: a page ending mid-packet ends on a 255-byte boundary.
                const size_t room = 255 - lacings;
                const size_t need = (stop - from) / 255 + (stop == n ? 1 : 0);
                if (need > room) {
                    stop = from + 255 * room;
                    if (stop >= n) stop = n - 255;  // (n - from) is then a multiple of 255
                }
                if (stop == from && stop != n) {  // no room on this page: close it
                    Page(page, false, false);
                    page.clear();
                    lacings = 0;
                    continue;
                }
                {
                    page.push_back({pkts[j], from, stop, stop == n ? end_granules[j] : -2});
                    lacings += (stop - from) / 255 + (stop == n ? 1 : 0);
                }
                const bool cut_here = stop != n;
                const bool last = j + 1 == pkts.size() && stop == n;
                if (cut_here || last || lacings == 255) {
                    Page(page, false, last && eos_at_end);
                    page.clear();
                    lacings = 0;
                }
                if (stop == n) break;
                from = stop;
            }
        }
    }

    size_t Pages() const { return seq_; }

    std::vector<uint8_t> out_;
    bool assert_ok_ = true;

private:
    uint32_t serial_;
    uint32_t seq_ = 0;
    bool continued_ = false;
};

struct RpResult {
    std::vector<uint8_t> bytes;
    bool ok = false;
    bool durations_used = false;
    int header_pages = 0;
    std::string why;
};

/**
 * [link] re-paged libogg-style. Audio page g of the original (its packets, granule G) is laid out again under the
 * 255-lacing cap and, by g % 3, with 0, 1 or 2 mid-packet cuts at 255-byte multiples. The cut packet is the page's
 * first, or, on an audio page after the first whose packets' FFmpeg durations, counted on from the previous page's
 * granule, stay below its own, its largest: a page completing earlier packets then gets the end granule so counted,
 * and with two ways the page also ends before the cut packet. A page completing no packet gets -1.
 * [enlarge] adds a comment of that many bytes to the comment header.
 */
RpResult OggRepage(const std::vector<uint8_t>& link, const std::string& name, size_t enlarge) {
    RpResult r;
    const auto pages = OggPagesOf(link);
    if (pages.empty()) { r.why = "no pages"; return r; }
    std::vector<RpPacket> pk;
    std::vector<uint8_t> cur;
    for (size_t i = 0; i < pages.size(); ++i) {
        const auto& p = pages[i];
        if (p.serial != pages[0].serial) { r.why = "more than one stream"; return r; }
        const size_t nseg = link[p.at + 26];
        size_t body = p.at + 27 + nseg;
        for (size_t s = 0; s < nseg; ++s) {
            const size_t len = link[p.at + 27 + s];
            cur.insert(cur.end(), link.begin() + static_cast<std::ptrdiff_t>(body),
                       link.begin() + static_cast<std::ptrdiff_t>(body + len));
            body += len;
            if (len < 255) {
                pk.push_back({cur, i});
                cur.clear();
            }
        }
    }
    const size_t first_audio_page = OggFirstAudioPage(pages);
    std::vector<size_t> header, audio;
    for (size_t j = 0; j < pk.size(); ++j) (pk[j].page < first_audio_page ? header : audio).push_back(j);
    if (header.size() < 2 || audio.empty()) { r.why = "headers"; return r; }
    if (enlarge > 0) {
        auto big = RpEnlargeComment(pk[header[1]].data, enlarge);
        if (big.empty()) { r.why = "no comment packet"; return r; }
        pk[header[1]].data = std::move(big);
    }
    // End granules: known for the last packet completed on each original page; for the others from FFmpeg's durations.
    std::vector<int64_t> end(pk.size(), -2);
    for (size_t j : audio) {
        if (j + 1 == pk.size() || pk[j + 1].page != pk[j].page) end[j] = pages[pk[j].page].granule;
    }
    const auto dur = RpPacketDurations(link, name);
    // On every audio page after the first, a packet that is not the page's last ends at the previous page's granule
    // plus FFmpeg's durations up to it, as a libogg muxer would write it; a page's durations are used when those ends
    // stay below its own granule (on a page whose packets fit its granule, the same as counting back from it).
    std::vector<bool> good(pages.size(), false);
    if (dur.size() == audio.size()) {
        std::vector<int64_t> e = end;
        for (size_t a = 1; a < audio.size(); ++a) {
            const size_t j = audio[a];
            if (pk[j].page == pk[audio[0]].page) continue;
            if (pk[j].page != pk[audio[a - 1]].page) good[pk[j].page] = true;
            if (e[j] == -2) {
                e[j] = e[audio[a - 1]] + dur[a];
                if (dur[a] < 0 || e[j] >= pages[pk[j].page].granule) good[pk[j].page] = false;
            }
        }
        for (size_t j : audio) {
            if (good[pk[j].page]) end[j] = e[j];
        }
    }
    bool use_dur = false;
    for (bool g : good) use_dur = use_dur || g;
    r.durations_used = use_dur;
    RpPager w(pages[0].serial);
    // Headers: the first alone on the BOS page; the rest under the cap (a page completing none: granule -1); audio
    // starts on a fresh page.
    w.Page({{&pk[header[0]].data, 0, pk[header[0]].data.size(), 0}}, true, false);
    {
        std::vector<const std::vector<uint8_t>*> h;
        std::vector<int64_t> g;
        for (size_t k = 1; k < header.size(); ++k) {
            h.push_back(&pk[header[k]].data);
            g.push_back(0);
        }
        w.Packets(h, g, {}, false);
    }
    r.header_pages = static_cast<int>(w.Pages());
    // Audio, one original page at a time.
    const bool eos = (pages.back().flags & 0x04) != 0;
    size_t a = 0;
    for (size_t pg = first_audio_page; pg < pages.size(); ++pg) {
        std::vector<const std::vector<uint8_t>*> grp;
        std::vector<int64_t> g;
        size_t largest = 0;
        while (a < audio.size() && pk[audio[a]].page == pg) {
            if (grp.empty() || pk[audio[a]].data.size() > grp[largest]->size()) largest = grp.size();
            grp.push_back(&pk[audio[a]].data);
            g.push_back(end[audio[a]]);
            ++a;
        }
        if (grp.empty()) continue;
        const size_t ways = (pg - first_audio_page) % 3;
        std::vector<std::pair<size_t, size_t>> cuts;
        const size_t at = good[pg] ? largest : 0;
        const size_t n = grp[at]->size();
        if (ways >= 1 && n > 255) cuts.push_back({at, 255 * ((n - 1) / 255 / (ways + 1) + 1)});
        if (ways == 2 && n > 510 && cuts[0].second + 255 < n) cuts.push_back({at, cuts[0].second + 255});
        // Two ways with the cut past the group's first packet: the page also ends before that packet, so the page that
        // holds the packet's first bytes completes nothing (granule -1).
        if (ways == 2 && at > 0 && n > 255) cuts.push_back({at, 0});
        w.Packets(grp, g, cuts, pg + 1 == pages.size() && eos);
    }
    r.bytes = std::move(w.out_);
    r.ok = w.assert_ok_;
    if (!r.ok) r.why = "a page broke the lacing rules or had an unknown granule";
    return r;
}

struct RpCensus {
    int pages = 0, continued = 0, granule_neg1 = 0, full_lacing = 0, header_pages = 0;
    int audio_continued = 0, audio_granule_neg1 = 0;
    bool header_spans = false, seq_ok = true;
};

RpCensus RpCount(const std::vector<uint8_t>& b, size_t first_audio) {
    RpCensus c;
    const auto pages = OggPagesOf(b);
    for (size_t i = 0; i < pages.size(); ++i) {
        const auto& p = pages[i];
        ++c.pages;
        if (p.flags & 0x01) ++c.continued;
        if (p.granule == -1) ++c.granule_neg1;
        if (b[p.at + 26] == 255) ++c.full_lacing;
        if (RpLe32(&b[p.at + 18]) != i) c.seq_ok = false;
        if (i >= first_audio && (p.flags & 0x01)) ++c.audio_continued;
        if (i >= first_audio && p.granule == -1) ++c.audio_granule_neg1;
        if (i < first_audio) {
            ++c.header_pages;
            if (p.flags & 0x01) c.header_spans = true;
        }
    }
    return c;
}

/** The re-paged twins of a codec's three links (plain, non-zero first granule, no EOS). */
struct RpChain {
    const char* codec;
    std::vector<ClLink> original;
    std::vector<ClLink> repaged;
    std::vector<bool> enlarged;
    std::vector<int> header_pages;
    std::vector<bool> durations_used;
};

std::vector<RpChain> RpChains() {
    const auto v = ClFixture("vorbis.ogg");
    const auto o = ClFixture("opus.opus");
    const auto b = ClFixture("b24.oga");
    std::vector<RpChain> out = {
        {"vorbis", {ClLink{"vorbis.ogg", v}, ClL("vorbis_gran.ogg"), ClL("vorbis_noeos.ogg")}, {}, {}, {}, {}},
        {"opus", {ClLink{"opus.opus", o}, ClOpusGran(), ClOpusNoEos()}, {}, {}, {}, {}},
        {"flac24",
         {ClLink{"b24.oga", b}, ClLink{"b24_gran.oga", OggShiftGranules(b, 44100)},
          ClLink{"b24_noeos.oga", OggClearEos(b)}},
         {}, {}, {}, {}},
    };
    for (auto& c : out) {
        for (size_t k = 0; k < c.original.size(); ++k) {
            // The comment header is enlarged past a page (100,000 bytes, as cover art) on links 1 and 3.
            const bool big = k != 1;
            const auto r = OggRepage(c.original[k].bytes, c.original[k].name, big ? 100000 : 0);
            c.repaged.push_back(ClLink{"rp_" + c.original[k].name, r.ok ? r.bytes : std::vector<uint8_t>()});
            c.enlarged.push_back(big);
            c.header_pages.push_back(r.header_pages);
            c.durations_used.push_back(r.durations_used);
            if (!r.ok) std::printf("CL REPAGE %s refused: %s\n", c.original[k].name.c_str(), r.why.c_str());
        }
    }
    return out;
}

}  // namespace

// The re-paged links are what they claim, read from their own bytes: whole pages, CRCs right, sequence numbers 0..n-1,
// one stream; audio pages that continue a packet and audio pages with granule -1 in every link; on the enlarged links, a header over three
// or more pages, continued, with pages at the 255-lacing cap. Each re-paged link decoded alone plays exactly what the
// original link alone plays (the same packets, so the same frames).
TEST(CountedLinks, RepagedLinksAreWhatTheyClaim) {
    for (const auto& c : RpChains()) {
        for (size_t k = 0; k < c.repaged.size(); ++k) {
            SCOPED_TRACE(c.repaged[k].name);
            const auto& b = c.repaged[k].bytes;
            ASSERT_FALSE(b.empty()) << "the re-pager refused the link";
            EXPECT_TRUE(OggCrcsValid(b));
            EXPECT_FALSE(IsChainedOggFile(Fixture(WriteForged("rp_chk_" + c.repaged[k].name, b)))) << "a single link";
            const RpCensus n = RpCount(b, static_cast<size_t>(c.header_pages[k]));
            EXPECT_TRUE(n.seq_ok) << "page sequence numbers 0..n-1";
            EXPECT_GT(n.continued, 0) << "pages that continue a packet";
            EXPECT_GT(n.granule_neg1, 0) << "pages with granule -1";
            EXPECT_GT(n.audio_continued, 0) << "audio pages that continue a packet";
            EXPECT_GT(n.audio_granule_neg1, 0) << "audio pages with granule -1";
            if (c.enlarged[k]) {
                EXPECT_GE(n.header_pages, 3) << "a header over several pages";
                EXPECT_TRUE(n.header_spans) << "a header packet continued across pages";
                EXPECT_GT(n.full_lacing, 0) << "pages at the 255-lacing cap";
            }
            const bool eos_orig = (OggPagesOf(c.original[k].bytes).back().flags & 0x04) != 0;
            EXPECT_EQ((OggPagesOf(b).back().flags & 0x04) != 0, eos_orig) << "the EOS flag as the original's";
            const bool flac = std::string(c.codec) == "flac24";
            for (int lane = 0; lane < (flac ? 2 : 1); ++lane) {
                const Drained orig = ClAlone(c.original[k].name, c.original[k].bytes, lane == 1);
                const Drained rp = ClAlone(c.repaged[k].name, b, lane == 1);
                EXPECT_TRUE(ClSame(rp, orig, lane == 1)) << "re-paged plays as the original: " << rp.frames << " vs "
                                                         << orig.frames;
            }
            std::printf("CL REPAGE %-16s bytes=%zu (orig %zu) pages=%d continued=%d (audio %d) granule-1=%d (audio %d) "
                        "full_lacing=%d header_pages=%d header_spans=%d durations=%d\n",
                        c.repaged[k].name.c_str(), b.size(), c.original[k].bytes.size(), n.pages, n.continued,
                        n.audio_continued, n.granule_neg1, n.audio_granule_neg1, n.full_lacing, n.header_pages,
                        n.header_spans ? 1 : 0, c.durations_used[k] ? 1 : 0);
        }
    }
}

// Chains of re-paged links (Vorbis, Opus, Ogg-FLAC 24-bit; each [plain, non-zero first granule, no
// EOS]) on an fd: plain play equals the re-paged links alone back to back, bit for bit; the stated length equals the
// frames delivered, whole and for every prefix; every seek lands where the re-paged link alone lands. Float lane and,
// for Ogg-FLAC, integer.
TEST(CountedLinks, RepagedChainsOnFd) {
    for (const auto& c : RpChains()) {
        SCOPED_TRACE(c.codec);
        for (const auto& l : c.repaged) ASSERT_FALSE(l.bytes.empty()) << l.name;
        const bool flac = std::string(c.codec) == "flac24";
        for (int lane = 0; lane < (flac ? 2 : 1); ++lane) {
            const bool integer = lane == 1;
            const ClAloneSet alone = ClAloneAll(c.repaged, integer, c.repaged.size());
            ClCheckPlainAndLength(c.repaged, false, integer, alone);
            ClCheckSeeks(c.repaged, false, integer, alone, !integer);
        }
        for (size_t m = 2; m < c.repaged.size(); ++m) {
            const std::vector<ClLink> prefix(c.repaged.begin(), c.repaged.begin() + static_cast<std::ptrdiff_t>(m));
            const ClAloneSet alone = ClAloneAll(prefix, false, m);
            ClOpened o = ClOpen(ClChainName(prefix), ClChainBytes(prefix), false);
            ASSERT_TRUE(o.opened) << o.err;
            EXPECT_EQ(o.w->SourceInfo().total_frames, alone.total) << "I4: prefix of " << m << " links";
        }
    }
}

// The same over HTTP (FakeStream, reads of at most 8,192 bytes).
TEST(CountedLinksHttp, RepagedChains) {
    for (const auto& c : RpChains()) {
        SCOPED_TRACE(c.codec);
        for (const auto& l : c.repaged) ASSERT_FALSE(l.bytes.empty()) << l.name;
        const bool flac = std::string(c.codec) == "flac24";
        for (int lane = 0; lane < (flac ? 2 : 1); ++lane) {
            const bool integer = lane == 1;
            const ClAloneSet alone = ClAloneAll(c.repaged, integer, c.repaged.size());
            ClCheckPlainAndLength(c.repaged, true, integer, alone);
            if (!integer) ClCheckSeeks(c.repaged, true, integer, alone);
        }
    }
}

namespace {

// A seek into the last frames of a re-paged no-EOS Vorbis link in the middle of [rp plain, rp noeos, rp plain],
// from a fresh open (a link build on fd, and over HTTP): the build drains at the link's end, so play continues into
// link 3 from its start, as in plain play, bit for bit against the links alone; the delivered total is the stated
// length less the target.
void RpCheckMidLinkEndSeeks(bool http) {
    const auto chains = RpChains();
    const auto& v = chains[0];
    const std::vector<ClLink> links = {v.repaged[0], v.repaged[2], v.repaged[0]};
    for (const auto& l : links) ASSERT_FALSE(l.bytes.empty()) << l.name;
    const ClAloneSet alone = ClAloneAll(links, false, links.size());
    for (int64_t back : {1, 256, 1024}) {
        const int64_t target = alone.first[2] - back;
        SCOPED_TRACE("link 3 first frame - " + std::to_string(back));
        ClOpened o = ClOpen(ClChainName(links) + "_mid", ClChainBytes(links), http);
        ASSERT_TRUE(o.opened) << o.err;
        EXPECT_EQ(o.w->SourceInfo().total_frames, alone.total);
        std::string err;
        const bool sought = o.w->SeekToFrame(target, &err);
        EXPECT_TRUE(sought) << err;
        if (!sought) continue;
        const Drained got = ClDrain(*o.w, false);
        const Drained want = ClExpectedAfterSeek(links, alone, target, false, -1);
        EXPECT_TRUE(got.reached_end);
        EXPECT_TRUE(ClSame(got, want, false)) << ClDiff(got, want, false, alone.channels);
        std::printf("CL RPMID %-4s target=%lld (link 3 first - %lld) delivered=%lld want=%lld (link 3 alone %lld)\n",
                    http ? "http" : "fd", static_cast<long long>(target), static_cast<long long>(back),
                    static_cast<long long>(got.frames), static_cast<long long>(want.frames),
                    static_cast<long long>(alone.plain[2].frames));
    }
}

}  // namespace

// The re-paged no-EOS Vorbis link in the middle of a chain, sought to its last 1, 256 and 1,024 frames on an fd:
// play continues into link 3 from its start, matching link 3 alone.
TEST(CountedLinks, RepagedNoEosMidLinkEndSeeksContinueOnFd) { RpCheckMidLinkEndSeeks(false); }

// The same over HTTP (FakeStream, reads of at most 8,192 bytes).
TEST(CountedLinksHttp, RepagedNoEosMidLinkEndSeeksContinue) { RpCheckMidLinkEndSeeks(true); }
