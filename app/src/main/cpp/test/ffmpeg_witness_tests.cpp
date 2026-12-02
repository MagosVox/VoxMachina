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
 * On-device gtest for the demux-payload checksum: real files, real FFmpeg
 * demux, no JNI/JVM involved (calls
 * `voxmachina::ffmpeg::ComputeAudioPayloadChecksum` directly).
 *
 * Reuses the SAME fixture set as `taglib/tests/taglib_roundtrip_tests.cpp`
 * (`taglib/tests/fixtures/fixture.{mp3,flac,ogg,m4a,wv}` — one real minimal
 * file per KEPT write-back-eligible format) rather than authoring a second
 * fixture set — these already cover the exact format census this witness
 * must demux (FLAC/MP3/Ogg Vorbis/MP4/WavPack).
 *
 * Three properties proven:
 *   1. ChecksumStableAcrossTagRewrite — the SAME audio, stamped with
 *      DIFFERENT tag values (via `TagLib::FileRef`, independent of this
 *      witness's own code), produces an IDENTICAL demux-payload checksum.
 *      This is the headline property: container reflow from a tag
 *      rewrite (ID3v2 frame growth, Xiph comment resize, MP4 `stco`/`co64`
 *      shift, APEv2 tag resize) must never move the checksum.
 *   2. ChecksumDiffersOnCorruptedPayload — flipping a byte deep in the file
 *      (well past any tag region) changes the checksum. Proves the witness
 *      is not vacuously stable (e.g. always returning a constant).
 *   3. FailsOnUndemuxableFile — a truncated, unopenable-as-a-container file
 *      makes `ComputeAudioPayloadChecksum` return `false`, never a
 *      fabricated checksum — the fail-closed contract the checksum depends on.
 */

#include <gtest/gtest.h>

#include <fcntl.h>
#include <unistd.h>

#include <cstdint>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <string>

#include "../third_party/codecs/ffmpeg/wrapper/ffmpeg_payload_witness.h"

#include "fileref.h"
#include "tag.h"

namespace fs = std::filesystem;

namespace {

// Reuses the taglib fixtures directory by default — same physical files
// pushed for taglib_roundtrip_tests/taglib_merge_tests already cover this
// witness's format census; no reason to push a second copy. Overridable
// independently in case a future run wants a distinct fixture set.
std::string FixtureDir() {
    const char* env = std::getenv("VOX_WITNESS_FIXTURE_DIR");
    if (env) return std::string(env);
    const char* shared = std::getenv("VOX_TAGLIB_FIXTURE_DIR");
    return shared ? std::string(shared) : std::string("/data/local/tmp/taglib_fixtures");
}

std::string TempDir() {
    const char* env = std::getenv("VOX_WITNESS_TEMP_DIR");
    return env ? std::string(env) : std::string("/data/local/tmp/witness_tmp");
}

void CopyFile(const std::string& from, const std::string& to) {
    std::ifstream src(from, std::ios::binary);
    std::ofstream dst(to, std::ios::binary);
    dst << src.rdbuf();
}

// Stamps a DIFFERENT title/artist onto [path] using TagLib's generic,
// format-agnostic Tag API (TagLib::FileRef auto-detects the concrete
// format from the extension) — deliberately independent of this witness's
// own code and of the write-back orchestrator's taglib bridge.
void StampDifferentTag(const std::string& path, const std::string& suffix) {
    TagLib::FileRef f(path.c_str());
    ASSERT_FALSE(f.isNull()) << "TagLib could not open " << path;
    ASSERT_NE(f.tag(), nullptr);
    f.tag()->setTitle(TagLib::String("Witness Title " + suffix));
    f.tag()->setArtist(TagLib::String("Witness Artist " + suffix));
    ASSERT_TRUE(f.save()) << "TagLib save failed for " << path;
}

// Flips the last byte of [path] — for every format in this fixture set the
// tag block sits at the head (ID3v2/MP4 moov/APEv2-prepended-by-taglib) or
// is bounded well before EOF, so the tail byte is audio payload, not tag
// bytes. Deliberately crude (no per-format audio-region introspection
// needed) — just needs to land inside the demuxed payload, not the tag.
void CorruptTrailingByte(const std::string& path) {
    std::fstream f(path, std::ios::binary | std::ios::in | std::ios::out);
    ASSERT_TRUE(f.is_open());
    f.seekg(-1, std::ios::end);
    const auto pos = f.tellg();
    char byte = 0;
    f.seekg(pos);
    f.read(&byte, 1);
    byte = static_cast<char>(byte ^ 0xFF);
    f.seekp(pos);
    f.write(&byte, 1);
}

bool ChecksumFile(const std::string& path, uint64_t* out) {
    const int fd = open(path.c_str(), O_RDONLY);
    if (fd < 0) return false;
    std::string error;
    // ComputeAudioPayloadChecksum takes ownership of fd per jni.fd1/jni.fd2
    // — no separate ::close(fd) here, on either success or failure.
    return voxmachina::ffmpeg::ComputeAudioPayloadChecksum(fd, out, &error);
}

const char* kFormats[] = {"flac", "mp3", "ogg", "m4a", "wv"};

}  // namespace

TEST(FfmpegPayloadWitness, ChecksumStableAcrossTagRewrite) {
    fs::create_directories(TempDir());
    for (const char* ext : kFormats) {
        SCOPED_TRACE(ext);
        const std::string fixture = FixtureDir() + "/fixture." + ext;
        ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;

        const std::string copyA = TempDir() + "/stableA." + ext;
        const std::string copyB = TempDir() + "/stableB." + ext;
        CopyFile(fixture, copyA);
        CopyFile(fixture, copyB);

        StampDifferentTag(copyA, "Alpha");
        StampDifferentTag(copyB, "Beta — a longer value forcing a bigger container reflow");

        uint64_t checksumA = 0, checksumB = 0;
        ASSERT_TRUE(ChecksumFile(copyA, &checksumA)) << "checksum of stamped copy A failed";
        ASSERT_TRUE(ChecksumFile(copyB, &checksumB)) << "checksum of stamped copy B failed";

        EXPECT_EQ(checksumA, checksumB)
            << "demux-payload checksum moved across a tag-only rewrite for ." << ext;
    }
}

TEST(FfmpegPayloadWitness, ChecksumDiffersOnCorruptedPayload) {
    fs::create_directories(TempDir());
    for (const char* ext : kFormats) {
        SCOPED_TRACE(ext);
        const std::string fixture = FixtureDir() + "/fixture." + ext;
        ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;

        const std::string original = TempDir() + "/corruptOriginal." + ext;
        const std::string corrupted = TempDir() + "/corruptTarget." + ext;
        CopyFile(fixture, original);
        CopyFile(fixture, corrupted);
        CorruptTrailingByte(corrupted);

        uint64_t checksumOriginal = 0, checksumCorrupted = 0;
        ASSERT_TRUE(ChecksumFile(original, &checksumOriginal)) << "checksum of original failed";
        ASSERT_TRUE(ChecksumFile(corrupted, &checksumCorrupted)) << "checksum of corrupted failed";

        EXPECT_NE(checksumOriginal, checksumCorrupted)
            << "corrupting a payload byte did not move the checksum for ." << ext;
    }
}

TEST(FfmpegPayloadWitness, FailsOnUndemuxableFile) {
    fs::create_directories(TempDir());
    const std::string truncated = TempDir() + "/truncated.flac";
    {
        std::ofstream out(truncated, std::ios::binary);
        out << "fLaC-but-not-really-not-a-container";
    }

    uint64_t checksum = 0;
    EXPECT_FALSE(ChecksumFile(truncated, &checksum))
        << "a truncated, undemuxable file must fail, never report a fabricated checksum";
}

TEST(FfmpegPayloadWitness, FailsOnNegativeFd) {
    uint64_t checksum = 0;
    std::string error;
    EXPECT_FALSE(voxmachina::ffmpeg::ComputeAudioPayloadChecksum(-1, &checksum, &error));
}
