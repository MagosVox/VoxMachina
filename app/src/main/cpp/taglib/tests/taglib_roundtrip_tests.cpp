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
 * Round-trip fidelity gtest, run on device (cross-compiled, pushed and run with adb):
 * real files, real taglib parse/save, no JNI/
 * JVM involved (calls `voxtaglib::CaptureCompleteTag`/`WriteTag` directly).
 *
 * Methodology per format (see `RoundTripOneFormat` below):
 *   1. Start from a real, minimal fixture file for that format
 *      (`fixtures/fixture.<ext>` — MP3/OGG/M4A synthesized with a real
 *      ffmpeg encoder; FLAC/WV are genuine files already vendored
 *      elsewhere in this repo's test fixtures — see the test's own source
 *      comment for provenance of each).
 *   2. Stamp a KNOWN rich tag set onto it using taglib's OWN high-level API
 *      directly (independent of this bridge's code) — a plain field
 *      (title/artist), an exotic/custom field (a MusicBrainz-style
 *      freeform/TXXX-equivalent field per format — the exact class of
 *      field the complete-tag capture exists to stop dropping), and an embedded picture.
 *   3. `CaptureCompleteTag` the stamped file -> blobA.
 *   4. `WriteTag(blobA)` onto a FRESH copy of the ORIGINAL (unstamped)
 *      fixture.
 *   5. `CaptureCompleteTag` that just-written file -> blobB.
 *   6. Assert blobA == blobB, byte for byte. This is a stronger, more
 *      general assertion than field-by-field comparison: it proves the
 *      write reproduced EXACTLY what was captured, which is the
 *      "value-faithful, none dropped" contract as this bridge's own model
 *      of "the complete tag" defines it.
 *   7. Cross-check a subset of the known values through taglib's OWN
 *      generic `properties()`/`complexProperties("PICTURE")` API on the
 *      written file too — independent confirmation the bytes that round-
 *      tripped are the SEMANTICALLY correct ones, not just self-consistent
 *      with this bridge's own (possibly wrong) serialization.
 */

#include <gtest/gtest.h>

#include <fcntl.h>
#include <unistd.h>

#include <cstdint>
#include <cstdio>
#include <filesystem>
#include <fstream>
#include <functional>
#include <string>
#include <vector>

#include "../taglib_native_bridge.h"

#include "tpropertymap.h"
#include "tvariant.h"

#include "mpegfile.h"
#include "id3v2tag.h"
#include "id3v2frame.h"
#include "textidentificationframe.h"
#include "attachedpictureframe.h"

#include "flacfile.h"
#include "xiphcomment.h"
#include "vorbisfile.h"

#include "mp4file.h"
#include "mp4tag.h"
#include "mp4item.h"

#include "wavpackfile.h"
#include "apetag.h"

namespace fs = std::filesystem;

namespace {

// Fixture source directory — pushed alongside the test binary by the adb
// recipe (see the file header).
std::string FixtureDir() {
    const char* env = std::getenv("VOX_TAGLIB_FIXTURE_DIR");
    return env ? std::string(env) : std::string("/data/local/tmp/taglib_fixtures");
}

std::string TempDir() {
    const char* env = std::getenv("VOX_TAGLIB_TEMP_DIR");
    return env ? std::string(env) : std::string("/data/local/tmp/taglib_tmp");
}

void CopyFile(const std::string& from, const std::string& to) {
    std::ifstream src(from, std::ios::binary);
    std::ofstream dst(to, std::ios::binary);
    dst << src.rdbuf();
}

const TagLib::ByteVector kFakePicture("VOXFAKEPICTUREBYTES1234567890", 30);

// Embedded picture, plain field, and exotic/custom field applied via
// taglib's own high-level API — independent ground truth this test
// verifies the bridge round-trips, not merely self-consistency with the
// bridge's own serialization.
void StampMpeg(const std::string& path) {
    TagLib::MPEG::File f(path.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/true);
    id3->setTitle("Round Trip Title");
    id3->setArtist("Round Trip Artist");

    // Exotic/custom frame — a MusicBrainz-style TXXX (user text) frame.
    // PropertyMap-only capture recognizes SOME TXXX descriptions but not
    // an arbitrary one; this is exactly the class of frame the complete-tag capture exists
    // to stop dropping.
    auto* txxx = new TagLib::ID3v2::UserTextIdentificationFrame(TagLib::String::UTF8);
    txxx->setDescription("MusicBrainz Track Id");
    txxx->setText("11111111-2222-3333-4444-555555555555");
    id3->addFrame(txxx);

    // Picture — an ordinary APIC frame in this scheme (see design note in
    // taglib_native_bridge.cpp for why MP3 pictures ride inside the frame
    // list rather than the generic complexProperties path).
    auto* pic = new TagLib::ID3v2::AttachedPictureFrame();
    pic->setMimeType("image/jpeg");
    pic->setType(TagLib::ID3v2::AttachedPictureFrame::FrontCover);
    pic->setDescription("cover");
    pic->setPicture(kFakePicture);
    id3->addFrame(pic);

    ASSERT_TRUE(f.save());
}

void StampXiph(TagLib::File* file, TagLib::Ogg::XiphComment* xc) {
    xc->addField("TITLE", "Round Trip Title");
    xc->addField("ARTIST", "Round Trip Artist");
    xc->addField("MUSICBRAINZ_TRACKID", "11111111-2222-3333-4444-555555555555");

    TagLib::VariantMap pic;
    pic["mimeType"] = TagLib::String("image/jpeg");
    pic["description"] = TagLib::String("cover");
    pic["pictureType"] = TagLib::String("Front Cover");
    pic["data"] = kFakePicture;
    TagLib::List<TagLib::VariantMap> pics;
    pics.append(pic);
    ASSERT_TRUE(file->setComplexProperties("PICTURE", pics));

    ASSERT_TRUE(file->save());
}

void StampMp4(const std::string& path) {
    TagLib::MP4::File f(path.c_str());
    auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
    ASSERT_NE(tag, nullptr);
    tag->setTitle("Round Trip Title");
    tag->setArtist("Round Trip Artist");
    // Freeform atom — taglib's own MP4 convention for custom fields
    // (mean/name synthesized from this composite key by MP4::Tag::save()
    // itself). This is what MP4 apps use for MusicBrainz-style IDs.
    tag->setItem("----:com.apple.iTunes:MusicBrainz Track Id",
                 TagLib::MP4::Item(TagLib::StringList("11111111-2222-3333-4444-555555555555")));

    TagLib::VariantMap pic;
    pic["mimeType"] = TagLib::String("image/jpeg");
    pic["description"] = TagLib::String("cover");
    pic["pictureType"] = TagLib::String("Front Cover");
    pic["data"] = kFakePicture;
    TagLib::List<TagLib::VariantMap> pics;
    pics.append(pic);
    ASSERT_TRUE(f.setComplexProperties("PICTURE", pics));

    ASSERT_TRUE(f.save());
}

void StampWavPack(const std::string& path) {
    TagLib::WavPack::File f(path.c_str());
    auto* tag = f.APETag(/*create=*/true);
    ASSERT_NE(tag, nullptr);
    tag->setTitle("Round Trip Title");
    tag->setArtist("Round Trip Artist");
    tag->addValue("MusicBrainz_Trackid", "11111111-2222-3333-4444-555555555555", true);

    TagLib::VariantMap pic;
    pic["mimeType"] = TagLib::String("image/jpeg");
    pic["description"] = TagLib::String("cover");
    pic["pictureType"] = TagLib::String("Front Cover");
    pic["data"] = kFakePicture;
    TagLib::List<TagLib::VariantMap> pics;
    pics.append(pic);
    ASSERT_TRUE(f.setComplexProperties("PICTURE", pics));

    ASSERT_TRUE(f.save());
}

// Opens `path` for read-only, hands the fd to CaptureCompleteTag (which
// takes ownership and closes it per jni.fd1/jni.fd2 — see
// taglib_native_bridge.h).
bool CaptureFile(const std::string& path, std::vector<uint8_t>* blob) {
    const int fd = open(path.c_str(), O_RDONLY);
    if (fd < 0) return false;
    return voxtaglib::CaptureCompleteTag(fd, blob);
}

bool WriteFile(const std::string& path, const std::vector<uint8_t>& blob) {
    const int fd = open(path.c_str(), O_RDWR);
    if (fd < 0) return false;
    return voxtaglib::WriteTag(fd, blob);
}

// The core round-trip methodology shared by every format's TEST below.
// `stamp` applies the known tag set via taglib's own high-level API
// directly on the ORIGINAL copy; `crossCheck` re-opens the WRITTEN file
// via taglib's own high-level API and asserts the known values landed —
// independent of this bridge's own serialization being self-consistent.
void RoundTripOneFormat(const std::string& ext,
                         const std::function<void(const std::string&)>& stamp,
                         const std::function<void(const std::string&)>& crossCheck) {
    const std::string fixture = FixtureDir() + "/fixture." + ext;
    const std::string original = TempDir() + "/original_" + ext + "." + ext;
    const std::string writeTarget = TempDir() + "/write_target_" + ext + "." + ext;

    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    CopyFile(fixture, original);
    CopyFile(fixture, writeTarget);  // fresh, UNSTAMPED copy — the write target

    stamp(original);

    std::vector<uint8_t> blobA;
    ASSERT_TRUE(CaptureFile(original, &blobA)) << "capture of stamped original failed";
    ASSERT_GT(blobA.size(), 8u);

    ASSERT_TRUE(WriteFile(writeTarget, blobA)) << "write to fresh copy failed";

    std::vector<uint8_t> blobB;
    ASSERT_TRUE(CaptureFile(writeTarget, &blobB)) << "capture of written file failed";

    // The headline assertion: byte-for-byte identical capture blobs.
    EXPECT_EQ(blobA, blobB) << "capture(write(capture(original))) != capture(original) for ." << ext;

    crossCheck(writeTarget);
}

}  // namespace

TEST(TaglibRoundtrip, Mp3Id3v2FramesAndPicture) {
    RoundTripOneFormat(
            "mp3",
            [](const std::string& path) { StampMpeg(path); },
            [](const std::string& path) {
                TagLib::MPEG::File f(path.c_str());
                auto* id3 = f.ID3v2Tag(false);
                ASSERT_NE(id3, nullptr);
                EXPECT_EQ(id3->title(), TagLib::String("Round Trip Title"));
                EXPECT_EQ(id3->artist(), TagLib::String("Round Trip Artist"));
                bool foundTxxx = false, foundPic = false;
                for (const auto* frame : id3->frameList()) {
                    if (frame->frameID() == "TXXX") foundTxxx = true;
                    if (frame->frameID() == "APIC") foundPic = true;
                }
                EXPECT_TRUE(foundTxxx) << "custom TXXX frame did not round-trip";
                EXPECT_TRUE(foundPic) << "APIC picture frame did not round-trip";
            });
}

TEST(TaglibRoundtrip, FlacXiphFieldsAndPicture) {
    RoundTripOneFormat(
            "flac",
            [](const std::string& path) {
                TagLib::FLAC::File f(path.c_str());
                StampXiph(&f, f.xiphComment(true));
            },
            [](const std::string& path) {
                TagLib::FLAC::File f(path.c_str());
                auto* xc = f.xiphComment(false);
                ASSERT_NE(xc, nullptr);
                EXPECT_EQ(xc->fieldListMap()["TITLE"].toString(), TagLib::String("Round Trip Title"));
                EXPECT_EQ(xc->fieldListMap()["MUSICBRAINZ_TRACKID"].toString(),
                          TagLib::String("11111111-2222-3333-4444-555555555555"));
                const auto pics = f.complexProperties("PICTURE");
                ASSERT_FALSE(pics.isEmpty());
                EXPECT_EQ(pics.front()["data"].toByteVector(), kFakePicture);
            });
}

TEST(TaglibRoundtrip, OggVorbisXiphFieldsAndPicture) {
    RoundTripOneFormat(
            "ogg",
            [](const std::string& path) {
                TagLib::Ogg::Vorbis::File f(path.c_str());
                StampXiph(&f, f.tag());
            },
            [](const std::string& path) {
                TagLib::Ogg::Vorbis::File f(path.c_str());
                auto* xc = f.tag();
                ASSERT_NE(xc, nullptr);
                EXPECT_EQ(xc->fieldListMap()["TITLE"].toString(), TagLib::String("Round Trip Title"));
                EXPECT_EQ(xc->fieldListMap()["MUSICBRAINZ_TRACKID"].toString(),
                          TagLib::String("11111111-2222-3333-4444-555555555555"));
                const auto pics = f.complexProperties("PICTURE");
                ASSERT_FALSE(pics.isEmpty());
                EXPECT_EQ(pics.front()["data"].toByteVector(), kFakePicture);
            });
}

TEST(TaglibRoundtrip, Mp4ItemsAndPicture) {
    RoundTripOneFormat(
            "m4a",
            [](const std::string& path) { StampMp4(path); },
            [](const std::string& path) {
                TagLib::MP4::File f(path.c_str());
                auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
                ASSERT_NE(tag, nullptr);
                EXPECT_EQ(tag->title(), TagLib::String("Round Trip Title"));
                EXPECT_EQ(tag->artist(), TagLib::String("Round Trip Artist"));
                const auto& items = tag->itemMap();
                const auto it = items.find("----:com.apple.iTunes:MusicBrainz Track Id");
                ASSERT_NE(it, items.end()) << "freeform MusicBrainz item did not round-trip";
                EXPECT_EQ(it->second.toStringList().toString(),
                          TagLib::String("11111111-2222-3333-4444-555555555555"));
                const auto pics = f.complexProperties("PICTURE");
                ASSERT_FALSE(pics.isEmpty());
                EXPECT_EQ(pics.front()["data"].toByteVector(), kFakePicture);
            });
}

TEST(TaglibRoundtrip, WavPackApeItemsAndPicture) {
    RoundTripOneFormat(
            "wv",
            [](const std::string& path) { StampWavPack(path); },
            [](const std::string& path) {
                TagLib::WavPack::File f(path.c_str());
                auto* tag = f.APETag(false);
                ASSERT_NE(tag, nullptr);
                EXPECT_EQ(tag->title(), TagLib::String("Round Trip Title"));
                EXPECT_EQ(tag->artist(), TagLib::String("Round Trip Artist"));
                const auto& items = tag->itemListMap();
                // APE::Tag normalizes item keys to uppercase internally
                // (confirmed by direct inspection — real, harmless taglib
                // behavior, not a bridge bug); look up with the same
                // normalization the tag itself applies.
                const auto it = items.find("MUSICBRAINZ_TRACKID");
                ASSERT_NE(it, items.end()) << "custom APE item did not round-trip";
                EXPECT_EQ(it->second.toString(), TagLib::String("11111111-2222-3333-4444-555555555555"));
                const auto pics = f.complexProperties("PICTURE");
                ASSERT_FALSE(pics.isEmpty());
                EXPECT_EQ(pics.front()["data"].toByteVector(), kFakePicture);
            });
}

// =============================================================================
// Malformed / hostile-input tests.
// =============================================================================
// The 5 round-trips above only prove WELL-FORMED capture->write->capture
// fidelity. Two DIFFERENT failure shapes are untested here and are exactly
// the gap that would hide the WriteApe CWE-125 (taglib_native_bridge.cpp's WriteApe,
// see the no-separator guard there) going undetected:
//
//   1. A blob that parses fine at the ByteReader level (every length prefix
//      is honest) but whose KIND-SPECIFIC PAYLOAD is itself malformed in a
//      way the underlying taglib parse call doesn't defend against on its
//      own (WriteApe's no-NUL-separator APE item is the concrete instance).
//      Must be handled by a DROP-AND-CONTINUE, not a crash.
//   2. A blob TRUNCATED mid-structure (a length prefix promises bytes that
//      aren't there) — must be caught by ByteReader::CheckAvail's bounds
//      check, never an OOB read, and WriteTag must return false (this
//      bridge's documented "never crash on a hostile/corrupt blob"
//      contract — see taglib_native_bridge.h's ByteReader doc comment,
//      which explicitly anticipates a cross-process-origin blob).
//
// Run under on-device ASan: a clean ASan run on
// WriteApeDropsItemWithNoKeyValueSeparatorNoCrash specifically is the
// mechanical proof the guard actually closes the CWE-125.

namespace {

// Mirrors taglib_native_bridge.cpp's private blob-format constants (magic/
// version/TagKind numeric values) — duplicated here deliberately: this test
// constructs a SYNTHETIC blob by hand (the no-NUL-separator APE item can
// never be produced by CaptureCompleteTag itself, since Item::render()
// always embeds the separator), so it cannot reuse the capture path. See
// taglib_native_bridge.cpp's top-of-file "Blob format" design-note comment
// for the authoritative layout this mirrors.
constexpr uint32_t kBlobMagic = 0x43545856;  // 'V','X','T','C' little-endian
constexpr uint32_t kBlobVersion = 1;
constexpr uint8_t kTagKindApeItems = 3;  // TagKind::kApeItems

}  // namespace

TEST(TaglibMalformedInput, WriteApeDropsItemWithNoKeyValueSeparatorNoCrash) {
    const std::string fixture = FixtureDir() + "/fixture.wv";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    const std::string target = TempDir() + "/malformed_ape_no_nul.wv";
    fs::create_directories(TempDir());
    CopyFile(fixture, target);

    // One raw APE-item body shaped per APE::Item::render()'s own layout
    // (apeitem.cpp: valueLength:u32, flags:u32, key bytes, then a '\0'
    // separator + value bytes) but DELIBERATELY OMITTING the '\0'
    // separator — the exact hostile shape WriteApe's guard
    // (taglib_native_bridge.cpp, mirroring upstream APE::Tag::parse()'s own
    // precondition) must catch BEFORE calling APE::Item::parse(), which
    // otherwise performs an unbounded `String(&data[8], Latin1)` C-string
    // scan with no length bound of its own — CWE-125 heap buffer over-read
    // if no 0x00 exists from offset 8 to the end of the buffer.
    voxtaglib::ByteWriter itemBytes;
    itemBytes.PutU32(0);               // valueLength = 0
    itemBytes.PutU32(0);                // flags = 0 (Text, not read-only)
    itemBytes.PutBytes("ABCDEFG", 7);  // key bytes — NO trailing '\0'
    // Total = 4 + 4 + 7 = 15 bytes (>= the 11-byte minimum); no 0x00
    // anywhere from offset 8 through the end — the precise defect shape.
    const std::string itemRaw(
            reinterpret_cast<const char*>(itemBytes.data().data()),
            itemBytes.data().size());

    voxtaglib::ByteWriter w;
    w.PutU32(kBlobMagic);
    w.PutU32(kBlobVersion);
    w.PutU8(kTagKindApeItems);
    w.PutU32(1);            // one captured item
    w.PutBlob(itemRaw);     // the malformed item body
    w.PutU32(0);            // zero pictures — keep this test focused

    // The blob itself is well-formed at the ByteReader level (every length
    // prefix is honest); only the embedded item's content is hostile. The
    // guard must drop that ONE item and continue — WriteTag as a
    // whole succeeds (this is a "safely dropped", not a blob-parse
    // failure). No crash, no OOB read (verify via on-device ASan).
    EXPECT_TRUE(WriteFile(target, w.data()))
            << "WriteTag must succeed with the malformed item safely "
               "dropped, not crash and not fail the whole write";
}

namespace {

// Captures a REAL, stamped blob for `ext` via the existing per-format
// `stamp` functions above (ground truth, taglib's own high-level API) and
// hands back both the full well-formed blob and a path to a FRESH
// (unstamped) copy of the fixture ready to receive a (deliberately
// corrupted) write — the truncation tests below slice `blob` and assert
// the slice is rejected cleanly when written to `writeTarget`.
struct CapturedBlobAndTarget {
    std::vector<uint8_t> blob;
    std::string writeTarget;
};

CapturedBlobAndTarget CaptureRealBlobFor(
        const std::string& ext,
        const std::function<void(const std::string&)>& stamp) {
    const std::string fixture = FixtureDir() + "/fixture." + ext;
    const std::string original = TempDir() + "/trunc_original_" + ext + "." + ext;
    const std::string writeTarget = TempDir() + "/trunc_target_" + ext + "." + ext;

    fs::create_directories(TempDir());
    CopyFile(fixture, original);
    CopyFile(fixture, writeTarget);  // fresh, UNSTAMPED — the write target
    stamp(original);

    CapturedBlobAndTarget out;
    out.writeTarget = writeTarget;
    if (!CaptureFile(original, &out.blob)) {
        out.blob.clear();
    }
    return out;
}

}  // namespace

TEST(TaglibMalformedInput, TruncatedId3v2BlobRejectedNotCrashed) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    auto captured = CaptureRealBlobFor("mp3", [](const std::string& p) { StampMpeg(p); });
    ASSERT_GT(captured.blob.size(), 20u) << "capture of stamped MP3 failed";

    // Truncate mid-structure — deep enough to land inside the (length-
    // prefixed) frame list body, past the 8-byte header + 1-byte kind +
    // 4-byte frame count, so a frame's own length prefix promises bytes
    // that are no longer present in the truncated buffer.
    const std::vector<uint8_t> truncated(
            captured.blob.begin(), captured.blob.begin() + captured.blob.size() / 2);

    EXPECT_FALSE(WriteFile(captured.writeTarget, truncated))
            << "WriteTag must reject a truncated ID3v2-kind blob cleanly "
               "(ByteReader::CheckAvail, no OOB read)";
}

TEST(TaglibMalformedInput, TruncatedXiphBlobRejectedNotCrashed) {
    const std::string fixture = FixtureDir() + "/fixture.flac";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    auto captured = CaptureRealBlobFor(
            "flac",
            [](const std::string& p) {
                TagLib::FLAC::File f(p.c_str());
                StampXiph(&f, f.xiphComment(true));
            });
    ASSERT_GT(captured.blob.size(), 20u) << "capture of stamped FLAC failed";

    const std::vector<uint8_t> truncated(
            captured.blob.begin(), captured.blob.begin() + captured.blob.size() / 2);

    EXPECT_FALSE(WriteFile(captured.writeTarget, truncated))
            << "WriteTag must reject a truncated Xiph-kind blob cleanly "
               "(ByteReader::CheckAvail, no OOB read)";
}

TEST(TaglibMalformedInput, TruncatedMp4BlobRejectedNotCrashed) {
    const std::string fixture = FixtureDir() + "/fixture.m4a";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    auto captured = CaptureRealBlobFor("m4a", [](const std::string& p) { StampMp4(p); });
    ASSERT_GT(captured.blob.size(), 20u) << "capture of stamped M4A failed";

    const std::vector<uint8_t> truncated(
            captured.blob.begin(), captured.blob.begin() + captured.blob.size() / 2);

    EXPECT_FALSE(WriteFile(captured.writeTarget, truncated))
            << "WriteTag must reject a truncated MP4-kind blob cleanly "
               "(ByteReader::CheckAvail, no OOB read)";
}

TEST(TaglibMalformedInput, TruncatedApeBlobRejectedNotCrashed) {
    const std::string fixture = FixtureDir() + "/fixture.wv";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    auto captured = CaptureRealBlobFor("wv", [](const std::string& p) { StampWavPack(p); });
    ASSERT_GT(captured.blob.size(), 20u) << "capture of stamped WavPack failed";

    const std::vector<uint8_t> truncated(
            captured.blob.begin(), captured.blob.begin() + captured.blob.size() / 2);

    EXPECT_FALSE(WriteFile(captured.writeTarget, truncated))
            << "WriteTag must reject a truncated APE-kind blob cleanly "
               "(ByteReader::CheckAvail, no OOB read)";
}

TEST(TaglibMalformedInput, TruncatedPictureSectionRejectedNotCrashed) {
    const std::string fixture = FixtureDir() + "/fixture.flac";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    auto captured = CaptureRealBlobFor(
            "flac",
            [](const std::string& p) {
                TagLib::FLAC::File f(p.c_str());
                StampXiph(&f, f.xiphComment(true));
            });
    // The picture section is appended LAST in the blob layout (see the
    // "Blob format" design note in taglib_native_bridge.cpp — pictureCount
    // + per-picture blobs come after the kind-specific body). Cutting only
    // the last few bytes off a well-formed blob is guaranteed to land
    // inside the final picture's "data" blob (kFakePicture is 30 bytes,
    // comfortably larger than the 3-byte cut), leaving its length prefix
    // promising bytes the truncated buffer no longer has — WITHOUT
    // corrupting the (already-valid) Xiph field body ahead of it.
    ASSERT_GT(captured.blob.size(), 10u) << "capture of stamped FLAC failed";
    const std::vector<uint8_t> truncated(
            captured.blob.begin(), captured.blob.end() - 3);

    EXPECT_FALSE(WriteFile(captured.writeTarget, truncated))
            << "WriteTag must reject a picture-section-truncated blob "
               "cleanly (ByteReader::CheckAvail, no OOB read)";
}

// =============================================================================
// Exotic-content round-trip fixtures.
// =============================================================================
// The 5 round-trips near the top of this file prove capture->write->capture
// fidelity for a KNOWN tag set STAMPED via taglib's own high-level API onto
// an otherwise-plain fixture. That stamping step is genuine independent
// ground truth (it never calls this bridge's code) — but it does not prove
// this bridge behaves correctly against tag STRUCTURES a real encoder
// actually produces on disk, which is what the complete-tag capture ("beyond propertyMap")
// is ultimately meant to survive in the field. Four fixtures below are
// synthesized with REAL, independent encoders/libraries — never taglib,
// never this bridge — and round-tripped with NO stamping step (the exotic
// content already IS the fixture):
//
//   fixture_art.ogg     — Ogg Vorbis, encoded with ffmpeg7.1 (libvorbis),
//                          embedded art added via mutagen (a real, taglib-
//                          independent tag library) writing a genuine
//                          spec-shaped METADATA_BLOCK_PICTURE Xiph-comment
//                          field (base64 FLAC::Picture block) — the exact
//                          on-wire shape a real Ogg Vorbis file carries art
//                          in, not a synthetic in-memory VariantMap.
//   fixture_art.flac    — FLAC, encoded + art-embedded in ONE ffmpeg7.1
//                          invocation (`-map 1:v -disposition:v:0
//                          attached_pic`) — a genuine native FLAC PICTURE
//                          metadata block (container-level, NOT a
//                          XiphComment field — see below).
//   fixture_art.m4a     — MP4/M4A, encoded (AAC) + cover art embedded in
//                          ONE ffmpeg7.1 invocation — a genuine `covr` atom.
//   fixture_exotic.mp3  — MP3, encoded with ffmpeg7.1 (libmp3lame), exotic
//                          ID3v2 frames added via mutagen: a GEOB (binary
//                          payload, arbitrary MIME + filename), a PRIV
//                          (owner-identified raw binary, the frame kind
//                          with NO text encoding at all), and a TXXX whose
//                          text itself contains embedded NUL-adjacent
//                          control bytes — exactly the class of "arbitrary/
//                          unrecognized TXXX, binary GEOB/PRIV" content
//                          the design note (taglib_native_bridge.cpp)
//                          names as what PropertyMap-only capture drops.
//
// Provenance reproduction recipe (ffmpeg via `pip install imageio-ffmpeg`,
// mutagen via `pip install mutagen` — both real, independent of this
// bridge and of taglib):
//   ffmpeg -f lavfi -i "sine=frequency=440:duration=1" -c:a libvorbis \
//       fixture_art.ogg
//   python: OggVorbis(...); pic = mutagen.flac.Picture(); ...
//           f['metadata_block_picture'] = [base64(pic.write())]; f.save()
//
//   ffmpeg -f lavfi -i "sine=frequency=440:duration=1" -i cover.jpg \
//       -map 0:a -map 1:v -c:a flac -c:v copy \
//       -disposition:v:0 attached_pic fixture_art.flac
//
//   ffmpeg -f lavfi -i "sine=frequency=440:duration=1" -i cover.jpg \
//       -map 0:a -map 1:v -c:a aac -c:v copy \
//       -disposition:v:0 attached_pic fixture_art.m4a
//
//   ffmpeg -f lavfi -i "sine=frequency=440:duration=1" -c:a libmp3lame \
//       -q:a 4 fixture_exotic.mp3
//   python: ID3(); f.add(GEOB(...)); f.add(PRIV(...)); f.add(TXXX(...));
//           f.save('fixture_exotic.mp3', v2_version=4)
//
// (`cover.jpg` was a throwaway 4x4 solid-color JPEG made with Pillow —
// content is irrelevant, only its presence as a real embedded-image byte
// stream matters for this test.)

namespace {

// Captures `path` AS-IS (no stamping — the fixture's exotic content IS the
// tag under test), writes that capture onto a FRESH copy of the SAME
// fixture, then re-captures the written copy. Returns both blobs plus the
// path to the written copy so callers can run format-specific taglib-API
// cross-checks on it.
struct ExoticRoundTripResult {
    std::vector<uint8_t> blobA;
    std::vector<uint8_t> blobB;
    std::string writtenPath;
};

ExoticRoundTripResult RoundTripExoticFixture(const std::string& fixtureName) {
    const std::string fixture = FixtureDir() + "/" + fixtureName;
    const std::string writtenPath = TempDir() + "/exotic_" + fixtureName;
    fs::create_directories(TempDir());
    CopyFile(fixture, writtenPath);

    ExoticRoundTripResult result;
    result.writtenPath = writtenPath;
    if (!CaptureFile(fixture, &result.blobA)) return result;
    if (!WriteFile(writtenPath, result.blobA)) return result;
    CaptureFile(writtenPath, &result.blobB);
    return result;
}

}  // namespace

TEST(TaglibExoticContent, OggVorbisEmbeddedArtNoDoubleCaptureOrWrite) {
    const std::string fixtureName = "fixture_art.ogg";
    ASSERT_TRUE(fs::exists(FixtureDir() + "/" + fixtureName))
            << "missing fixture: " << fixtureName;

    auto rt = RoundTripExoticFixture(fixtureName);
    ASSERT_GT(rt.blobA.size(), 8u) << "capture of fixture_art.ogg failed";
    EXPECT_EQ(rt.blobA, rt.blobB)
            << "capture(write(capture(fixture_art.ogg))) != "
               "capture(fixture_art.ogg)";

    TagLib::Ogg::Vorbis::File f(rt.writtenPath.c_str());
    auto* xc = f.tag();
    ASSERT_NE(xc, nullptr);

    // THE SEAM: CaptureXiph captures the RAW
    // fieldListMap() (used by WriteXiph to replay every plain/exotic field
    // byte-for-byte); CapturePictures separately captures the same file's
    // complexProperties("PICTURE"). Confirmed by direct inspection of
    // Ogg::XiphComment::parse() (xiphcomment.cpp): a METADATA_BLOCK_PICTURE
    // field is diverted into the XiphComment's OWN internal picture list at
    // parse time and is NEVER inserted into fieldListMap() at all — so
    // there is no field-map entry for this bridge's raw-field capture to
    // pick up in the first place. Assert that invariant directly, on a
    // REAL encoder-produced file (not this bridge's own synthesized data):
    // no double-capture is structurally possible.
    EXPECT_FALSE(xc->fieldListMap().contains("METADATA_BLOCK_PICTURE"))
            << "METADATA_BLOCK_PICTURE must never appear in fieldListMap() "
               "— it must live ONLY in the picture list, or CaptureXiph's "
               "raw-field capture would double-capture/double-write it "
               "alongside CapturePictures's complexProperties(\"PICTURE\")";

    const auto pics = f.complexProperties("PICTURE");
    ASSERT_FALSE(pics.isEmpty()) << "embedded art did not round-trip via "
                                     "the generic picture path";
    EXPECT_FALSE(pics.front()["data"].toByteVector().isEmpty());
    EXPECT_EQ(pics.front()["mimeType"].toString(), TagLib::String("image/jpeg"));
}

TEST(TaglibExoticContent, FlacEmbeddedPictureRoundTrips) {
    const std::string fixtureName = "fixture_art.flac";
    ASSERT_TRUE(fs::exists(FixtureDir() + "/" + fixtureName))
            << "missing fixture: " << fixtureName;

    auto rt = RoundTripExoticFixture(fixtureName);
    ASSERT_GT(rt.blobA.size(), 8u) << "capture of fixture_art.flac failed";
    EXPECT_EQ(rt.blobA, rt.blobB)
            << "capture(write(capture(fixture_art.flac))) != "
               "capture(fixture_art.flac)";

    TagLib::FLAC::File f(rt.writtenPath.c_str());
    // FLAC pictures are a NATIVE container-level metadata block (never a
    // XiphComment field at all, unlike the Ogg Vorbis case above) — this
    // is the sibling proof that this bridge's Xiph raw-field capture
    // (CaptureXiph, driven off flac->xiphComment()) and the generic
    // picture path (CapturePictures, driven off file->complexProperties())
    // read from two genuinely disjoint taglib storage locations for FLAC,
    // never the same one.
    const auto pics = f.complexProperties("PICTURE");
    ASSERT_FALSE(pics.isEmpty()) << "embedded FLAC picture did not "
                                     "round-trip";
    EXPECT_FALSE(pics.front()["data"].toByteVector().isEmpty());
    EXPECT_EQ(pics.front()["mimeType"].toString(), TagLib::String("image/jpeg"));
}

TEST(TaglibExoticContent, Mp4CoverArtRerouteRoundTrips) {
    const std::string fixtureName = "fixture_art.m4a";
    ASSERT_TRUE(fs::exists(FixtureDir() + "/" + fixtureName))
            << "missing fixture: " << fixtureName;

    auto rt = RoundTripExoticFixture(fixtureName);
    ASSERT_GT(rt.blobA.size(), 8u) << "capture of fixture_art.m4a failed";
    EXPECT_EQ(rt.blobA, rt.blobB)
            << "capture(write(capture(fixture_art.m4a))) != "
               "capture(fixture_art.m4a)";

    TagLib::MP4::File f(rt.writtenPath.c_str());
    auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
    ASSERT_NE(tag, nullptr);

    // THE SEAM: CaptureMp4 explicitly excludes
    // Item::Type::CoverArtList from the generic item capture (see the
    // design note + the `continue` in CaptureMp4, taglib_native_bridge.cpp)
    // — cover art is handled ONLY via the generic picture path. Prove that
    // reroute preserves a REAL encoder-authored `covr` atom byte-for-byte,
    // not just this bridge's own synthesized VariantMap picture.
    const auto pics = f.complexProperties("PICTURE");
    ASSERT_FALSE(pics.isEmpty()) << "MP4 cover art did not round-trip "
                                     "through the picture-path reroute";
    EXPECT_FALSE(pics.front()["data"].toByteVector().isEmpty());
}

TEST(TaglibExoticContent, Mp3ExoticId3v2FramesRoundTrip) {
    const std::string fixtureName = "fixture_exotic.mp3";
    ASSERT_TRUE(fs::exists(FixtureDir() + "/" + fixtureName))
            << "missing fixture: " << fixtureName;

    auto rt = RoundTripExoticFixture(fixtureName);
    ASSERT_GT(rt.blobA.size(), 8u) << "capture of fixture_exotic.mp3 failed";
    EXPECT_EQ(rt.blobA, rt.blobB)
            << "capture(write(capture(fixture_exotic.mp3))) != "
               "capture(fixture_exotic.mp3)";

    TagLib::MPEG::File f(rt.writtenPath.c_str());
    auto* id3 = f.ID3v2Tag(false);
    ASSERT_NE(id3, nullptr);

    // This is exactly the class of frame the design note (see
    // taglib_native_bridge.cpp) names as dropped by PropertyMap-only
    // capture: a GEOB (arbitrary binary object), a PRIV (owner-identified
    // raw binary, no text encoding whatsoever), and a TXXX carrying
    // control/near-NUL bytes inside its text. All three must survive the
    // capture->write->recapture cycle as ORDINARY frames in the frame
    // list (this bridge's ID3v2 scheme, see the file header design note —
    // no type-specific branching for exotic frames at all).
    bool foundGeob = false, foundPriv = false, foundTxxx = false;
    for (const auto* frame : id3->frameList()) {
        if (frame->frameID() == "GEOB") foundGeob = true;
        if (frame->frameID() == "PRIV") foundPriv = true;
        if (frame->frameID() == "TXXX") foundTxxx = true;
    }
    EXPECT_TRUE(foundGeob) << "GEOB frame did not round-trip";
    EXPECT_TRUE(foundPriv) << "PRIV frame did not round-trip";
    EXPECT_TRUE(foundTxxx) << "exotic/binary-ish TXXX frame did not "
                               "round-trip";
}
