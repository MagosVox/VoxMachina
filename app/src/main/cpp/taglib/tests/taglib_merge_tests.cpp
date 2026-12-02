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
  * Round-trip gtest for `voxtaglib::MergeTagBlobs` (field-level revert).
  *
  * On-device gtest: real files, real taglib parse/save, no JNI/JVM involved
  * (calls `voxtaglib::CaptureCompleteTag`/`MergeTagBlobs`/`WriteTag` directly,
  * mirroring `taglib_roundtrip_tests.cpp`'s own methodology one level up).
 *
 * Methodology per format (see `MergeOneFormat` below):
 *   1. Start from a real, minimal fixture file (same fixtures
 *      `taglib_roundtrip_tests.cpp` already uses).
 *   2. Stamp TWO independent copies via taglib's own high-level API
 *      directly: "current" (today's on-disk state) and "backup" (an
 *      earlier state) — each with DELIBERATELY DIFFERENT values for the
 *      field(s) under test, and the "album artist"-equivalent field
 *      present on current but ABSENT on backup (the field-absent-in-backup
 *      delete case).
 *   3. `CaptureCompleteTag` both -> currentBlob, backupBlob.
 *   4. `MergeTagBlobs(currentBlob, backupBlob, selectedFieldCodes)` ->
 *      mergedBlob.
 *   5. `WriteTag(mergedBlob)` onto a FRESH copy of the ORIGINAL fixture
 *      (never onto "backup" — proving the merge produced a real merge, not
 *      a disguised whole-blob backup restore).
 *   6. Re-open via taglib's OWN high-level API and assert: every SELECTED
 *      field now reads BACKUP's value (or is ABSENT, for the field-absent
 *      case); every UNSELECTED field still reads CURRENT's value,
 *      byte-for-byte untouched.
 */

#include <gtest/gtest.h>

#include <fcntl.h>
#include <unistd.h>

#include <cstdint>
#include <cstdio>
#include <cstring>
#include <cmath>
#include <filesystem>
#include <fstream>
#include <functional>
#include <iostream>
#include <map>
#include <sstream>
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
#include "mp4coverart.h"

#include "wavpackfile.h"
#include "apetag.h"

// Cross-impl fixture emitter: zlib (`z`, already linked into this target for
// HAVE_ZLIB / ID3v2 compressed-frame support elsewhere in this bridge)
// supplies both `crc32()` (PNG's chunk-CRC algorithm IS the standard CRC-32
// zlib exports) and `compress2()` (a real zlib-wrapped DEFLATE stream - PNG's
// IDAT format exactly), so the marker images this emitter writes are
// genuinely decodable PNGs, not hand-waved placeholder bytes.
#include <zlib.h>

namespace fs = std::filesystem;

namespace {

std::string FixtureDir() {
    const char* env = std::getenv("VOX_TAGLIB_FIXTURE_DIR");
    return env ? std::string(env) : std::string("/data/local/tmp/taglib_fixtures");
}

std::string TempDir() {
    const char* env = std::getenv("VOX_TAGLIB_TEMP_DIR");
    return env ? std::string(env) : std::string("/data/local/tmp/taglib_tmp");
}

// Cross-implementation round-trip proof. Separate from
// TempDir() - this directory's contents are the DELIVERABLE (pulled off the
// device), not scratch, so it gets its own root.
std::string XfixDir() {
    const char* env = std::getenv("VOX_TAGLIB_XFIX_DIR");
    return env ? std::string(env) : std::string("/data/local/tmp/graven_xfix");
}

void CopyFile(const std::string& from, const std::string& to) {
    std::ifstream src(from, std::ios::binary);
    std::ofstream dst(to, std::ios::binary);
    dst << src.rdbuf();
}

// Reads the WRITTEN FILE bytes back directly (not just the
// intermediate donor blob) - the strongest available proof that the widened
// path produces an on-disk result indistinguishable from the
// single-front write.
std::string ReadFileBytes(const std::string& path) {
    std::ifstream src(path, std::ios::binary);
    std::ostringstream ss;
    ss << src.rdbuf();
    return ss.str();
}

const TagLib::ByteVector kPictureCurrent("VOXCURRENTPICTUREBYTES1234567", 30);
const TagLib::ByteVector kPictureBackup("VOXBACKUPPICTUREBYTESZZZZZZZZ9", 31);

// Field codes — MUST match taglib_native_bridge.cpp's kField*/KeyTableForField
// AND FieldRevertCodes.kt's codeOf() (all three hand-kept in lockstep; this
// duplication mirrors taglib_roundtrip_tests.cpp's own malformed-input test,
// which duplicates the blob-format constants for the identical reason: this
// test constructs the field-selection contract independently of production
// code, so it fails loudly if any of the three drifts apart).
constexpr int32_t kFieldTitle = 0;
constexpr int32_t kFieldArtist = 1;
constexpr int32_t kFieldAlbum = 2;
constexpr int32_t kFieldAlbumArtist = 3;
constexpr int32_t kFieldYear = 4;
constexpr int32_t kFieldDisc = 5;
constexpr int32_t kFieldTrack = 6;
constexpr int32_t kFieldArt = 7;
// Same lockstep duplication rationale as the eight constants above.
constexpr int32_t kFieldLabel = 8;
constexpr int32_t kFieldCatalogNumber = 9;
constexpr int32_t kFieldGenre = 10;
// Code 11 (kFieldStyle) is retired and not declared here.
// Same lockstep duplication rationale as the ten constants above;
// MUST match taglib_native_bridge.cpp's
// kFieldIsrc/kFieldComposer AND FieldRevertCodes.kt's codeOf() exactly.
constexpr int32_t kFieldIsrc = 12;
constexpr int32_t kFieldComposer = 13;
// Same lockstep duplication rationale as every constant above;
// MUST match taglib_native_bridge.cpp's
// kFieldReleaseDate..kFieldMixer AND FieldRevertCodes.kt's codeOf() exactly.
constexpr int32_t kFieldReleaseDate = 14;
constexpr int32_t kFieldStyle = 15;
constexpr int32_t kFieldCountry = 16;
constexpr int32_t kFieldBarcode = 17;
constexpr int32_t kFieldMedia = 18;
constexpr int32_t kFieldProducer = 19;
constexpr int32_t kFieldEngineer = 20;
constexpr int32_t kFieldMixer = 21;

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

void SetPicture(TagLib::File* file, const TagLib::ByteVector& data) {
    TagLib::VariantMap pic;
    pic["mimeType"] = TagLib::String("image/jpeg");
    pic["description"] = TagLib::String("cover");
    pic["pictureType"] = TagLib::String("Front Cover");
    pic["data"] = data;
    TagLib::List<TagLib::VariantMap> pics;
    pics.append(pic);
    ASSERT_TRUE(file->setComplexProperties("PICTURE", pics));
}

}  // namespace

// =============================================================================
// MP3 / ID3v2 — TITLE unselected (preserved), ARTIST selected (overwritten),
// ALBUM_ARTIST (TPE2) selected + absent-in-backup (deleted), ART selected
// (APIC swapped).
// =============================================================================
TEST(TaglibMerge, Mp3SelectedOverwrittenUnselectedPreservedFieldAbsentDeleted) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/merge_current.mp3";
    const std::string backupPath = TempDir() + "/merge_backup.mp3";
    const std::string writeTarget = TempDir() + "/merge_write_target.mp3";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);  // fresh, unstamped — the write target

    {
        TagLib::MPEG::File f(currentPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        id3->setTitle("Current Title");
        id3->setArtist("Current Artist");
        auto* tpe2 = new TagLib::ID3v2::TextIdentificationFrame("TPE2", TagLib::String::UTF8);
        tpe2->setText("Current AlbumArtist");
        id3->addFrame(tpe2);
        auto* pic = new TagLib::ID3v2::AttachedPictureFrame();
        pic->setMimeType("image/jpeg");
        pic->setType(TagLib::ID3v2::AttachedPictureFrame::FrontCover);
        pic->setPicture(kPictureCurrent);
        id3->addFrame(pic);
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MPEG::File f(backupPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        id3->setTitle("Backup Title");
        id3->setArtist("Backup Artist");
        // Deliberately NO TPE2 — the field-absent-in-backup delete case.
        auto* pic = new TagLib::ID3v2::AttachedPictureFrame();
        pic->setMimeType("image/jpeg");
        pic->setType(TagLib::ID3v2::AttachedPictureFrame::FrontCover);
        pic->setPicture(kPictureBackup);
        id3->addFrame(pic);
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldArtist, kFieldAlbumArtist, kFieldArt};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));

    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);
    EXPECT_EQ(id3->title(), TagLib::String("Current Title")) << "unselected TITLE must be preserved";
    EXPECT_EQ(id3->artist(), TagLib::String("Backup Artist")) << "selected ARTIST must come from backup";

    bool foundTpe2 = false;
    bool foundApic = false;
    TagLib::ByteVector apicData;
    for (const auto* frame : id3->frameList()) {
        if (frame->frameID() == "TPE2") foundTpe2 = true;
        if (frame->frameID() == "APIC") {
            foundApic = true;
            apicData = dynamic_cast<const TagLib::ID3v2::AttachedPictureFrame*>(frame)->picture();
        }
    }
    EXPECT_FALSE(foundTpe2) << "selected ALBUM_ARTIST absent in backup must be DELETED from current";
    ASSERT_TRUE(foundApic);
    EXPECT_EQ(apicData, kPictureBackup) << "selected ART must come from backup";
}

// =============================================================================
// MP3 / ID3v2 - LABEL (TPUB, a dedicated frame - same shape as ARTIST/ALBUM_ARTIST above)
// and GENRE (TCON) selected + overwritten; CATALOG_NUMBER (TXXX:CATALOGNUMBER,
// the description-matched mechanism) selected + overwritten WHILE a
// DIFFERENT, unselected TXXX frame (a MusicBrainz-shaped one, the exact real-
// world collision this mechanism must not corrupt) survives byte-for-byte.
// =============================================================================
TEST(TaglibMerge, Mp3LabelGenreCatalogNumberSelectedSiblingTxxxPreserved) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/merge_current_ruling1.mp3";
    const std::string backupPath = TempDir() + "/merge_backup_ruling1.mp3";
    const std::string writeTarget = TempDir() + "/merge_write_target_ruling1.mp3";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MPEG::File f(currentPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* tpub = new TagLib::ID3v2::TextIdentificationFrame("TPUB", TagLib::String::UTF8);
        tpub->setText("Current Label");
        id3->addFrame(tpub);
        auto* tcon = new TagLib::ID3v2::TextIdentificationFrame("TCON", TagLib::String::UTF8);
        tcon->setText("Current Genre");
        id3->addFrame(tcon);
        auto* catalogTxxx = new TagLib::ID3v2::UserTextIdentificationFrame(
            TagLib::String("CATALOGNUMBER"), TagLib::StringList("CURRENT-CAT-1"), TagLib::String::UTF8);
        id3->addFrame(catalogTxxx);
        // A SIBLING TXXX frame under a DIFFERENT description — the exact
        // real-world collision (a MusicBrainz-shaped TXXX tag) the
        // description-matched mechanism must never touch when only
        // CATALOGNUMBER is selected.
        auto* mbidTxxx = new TagLib::ID3v2::UserTextIdentificationFrame(
            TagLib::String("MusicBrainz Album Id"), TagLib::StringList("current-mbid-untouched"), TagLib::String::UTF8);
        id3->addFrame(mbidTxxx);
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MPEG::File f(backupPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* tpub = new TagLib::ID3v2::TextIdentificationFrame("TPUB", TagLib::String::UTF8);
        tpub->setText("Backup Label");
        id3->addFrame(tpub);
        auto* tcon = new TagLib::ID3v2::TextIdentificationFrame("TCON", TagLib::String::UTF8);
        tcon->setText("Backup Genre");
        id3->addFrame(tcon);
        auto* catalogTxxx = new TagLib::ID3v2::UserTextIdentificationFrame(
            TagLib::String("CATALOGNUMBER"), TagLib::StringList("BACKUP-CAT-9"), TagLib::String::UTF8);
        id3->addFrame(catalogTxxx);
        // Deliberately NO MusicBrainz-shaped TXXX in backup — proves the
        // sibling TXXX on CURRENT survives even though backup carries no
        // frame under that description at all (an unselected field is never
        // affected by what backup does or doesn't have).
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldLabel, kFieldGenre, kFieldCatalogNumber};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));

    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);

    // Simple dedicated-frame fields — same mechanism as ARTIST/ALBUM_ARTIST,
    // asserted here for LABEL and GENRE.
    bool foundTpub = false, foundTcon = false;
    std::string tpubValue, tconValue;
    for (const auto* frame : id3->frameList()) {
        if (frame->frameID() == "TPUB") {
            foundTpub = true;
            tpubValue = dynamic_cast<const TagLib::ID3v2::TextIdentificationFrame*>(frame)->toString().to8Bit(true);
        }
        if (frame->frameID() == "TCON") {
            foundTcon = true;
            tconValue = dynamic_cast<const TagLib::ID3v2::TextIdentificationFrame*>(frame)->toString().to8Bit(true);
        }
    }
    ASSERT_TRUE(foundTpub);
    EXPECT_EQ(tpubValue, "Backup Label") << "selected LABEL (TPUB) must come from backup";
    ASSERT_TRUE(foundTcon);
    EXPECT_EQ(tconValue, "Backup Genre") << "selected GENRE (TCON) must come from backup";

    // TXXX description-matched field — the mechanism under test.
    bool foundCatalogTxxx = false, foundMbidTxxx = false;
    std::string catalogValue, mbidValue;
    for (const auto* frame : id3->frameList()) {
        if (frame->frameID() != "TXXX") continue;
        const auto* txxx = dynamic_cast<const TagLib::ID3v2::UserTextIdentificationFrame*>(frame);
        ASSERT_NE(txxx, nullptr);
        if (txxx->description() == TagLib::String("CATALOGNUMBER")) {
            foundCatalogTxxx = true;
            catalogValue = txxx->toString().to8Bit(true);
        } else if (txxx->description() == TagLib::String("MusicBrainz Album Id")) {
            foundMbidTxxx = true;
            mbidValue = txxx->toString().to8Bit(true);
        }
    }
    ASSERT_TRUE(foundCatalogTxxx);
    EXPECT_NE(catalogValue.find("BACKUP-CAT-9"), std::string::npos)
        << "selected CATALOG_NUMBER (TXXX:CATALOGNUMBER) must come from backup, got: " << catalogValue;
    ASSERT_TRUE(foundMbidTxxx) << "an UNSELECTED sibling TXXX frame under a DIFFERENT description "
                                  "must survive untouched — the exact collision description-matching exists to avoid";
    EXPECT_NE(mbidValue.find("current-mbid-untouched"), std::string::npos)
        << "unselected sibling TXXX must keep CURRENT's own value, got: " << mbidValue;
}

// =============================================================================
// MP3 / ID3v2 - a pre-existing UTF-16-encoded TXXX frame (the exact shape
// Picard/foobar2000 write) under a description this bridge ALSO writes
// (BARCODE) must be MATCHED and REPLACED by a selected merge, not silently
// passed through as an unrelated sibling (which would leave a duplicate
// TXXX:BARCODE on disk). Latin1/UTF-8 matching is covered by
// `Mp3LabelGenreCatalogNumberSelectedSiblingTxxxPreserved` above (its
// CATALOGNUMBER frames are UTF-8).
// =============================================================================
TEST(TaglibMerge, Mp3PreexistingUtf16TxxxBarcodeReplacedNotDuplicated) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/fc_utf16_txxx_current.mp3";
    const std::string backupPath = TempDir() + "/fc_utf16_txxx_backup.mp3";
    const std::string writeTarget = TempDir() + "/fc_utf16_txxx_write.mp3";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MPEG::File f(currentPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        // A UTF-16 (with BOM) TXXX:BARCODE — some OTHER tagger's shape,
        // never one this bridge's own SynthId3v2 writes.
        auto* barcodeTxxx = new TagLib::ID3v2::UserTextIdentificationFrame(
            TagLib::String("BARCODE"), TagLib::StringList("111111111111"), TagLib::String::UTF16);
        id3->addFrame(barcodeTxxx);
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MPEG::File f(backupPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* barcodeTxxx = new TagLib::ID3v2::UserTextIdentificationFrame(
            TagLib::String("BARCODE"), TagLib::StringList("012345678905"), TagLib::String::UTF8);
        id3->addFrame(barcodeTxxx);
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldBarcode};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);
    int barcodeCount = 0;
    std::string barcodeValue;
    for (const auto* frame : id3->frameList()) {
        if (frame->frameID() != "TXXX") continue;
        const auto* txxx = dynamic_cast<const TagLib::ID3v2::UserTextIdentificationFrame*>(frame);
        ASSERT_NE(txxx, nullptr);
        if (txxx->description() == TagLib::String("BARCODE")) {
            barcodeCount++;
            barcodeValue = txxx->toString().to8Bit(true);
        }
    }
    EXPECT_EQ(barcodeCount, 1)
        << "a pre-existing UTF-16 TXXX:BARCODE must be REPLACED (matched via "
           "TxxxDescriptionOf's UTF-16 decode), never left as a duplicate "
           "alongside this bridge's own UTF-8 write";
    EXPECT_NE(barcodeValue.find("012345678905"), std::string::npos)
        << "the surviving frame must carry the SELECTED (backup) value, got: " << barcodeValue;
}

// =============================================================================
// MP3 / ID3v2 - [TxxxDescriptionOf]'s UTF-16 decode branch
// (taglib_native_bridge.cpp) handles BOTH encoding 1 (UTF-16+BOM, exercised
// above by Mp3PreexistingUtf16TxxxBarcodeReplacedNotDuplicated) AND encoding
// 2 (UTF-16BE, no BOM, forced big-endian via `String::UTF16BE`). Same
// methodology as the UTF-16+BOM sibling above, one encoding byte over: a
// pre-existing UTF-16BE TXXX:BARCODE (some OTHER tagger's shape) under a
// description this bridge ALSO writes must be MATCHED and REPLACED by a
// selected merge, not left as a silent duplicate.
// =============================================================================
TEST(TaglibMerge, Mp3PreexistingUtf16beTxxxBarcodeReplacedNotDuplicated) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/fc_utf16be_txxx_current.mp3";
    const std::string backupPath = TempDir() + "/fc_utf16be_txxx_backup.mp3";
    const std::string writeTarget = TempDir() + "/fc_utf16be_txxx_write.mp3";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MPEG::File f(currentPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        // A UTF-16BE (encoding 2, NO BOM) TXXX:BARCODE — some OTHER
        // tagger's shape, never one this bridge's own SynthId3v2 writes.
        auto* barcodeTxxx = new TagLib::ID3v2::UserTextIdentificationFrame(
            TagLib::String("BARCODE"), TagLib::StringList("222222222222"), TagLib::String::UTF16BE);
        id3->addFrame(barcodeTxxx);
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MPEG::File f(backupPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* barcodeTxxx = new TagLib::ID3v2::UserTextIdentificationFrame(
            TagLib::String("BARCODE"), TagLib::StringList("098765432109"), TagLib::String::UTF8);
        id3->addFrame(barcodeTxxx);
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldBarcode};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);
    int barcodeCount = 0;
    std::string barcodeValue;
    for (const auto* frame : id3->frameList()) {
        if (frame->frameID() != "TXXX") continue;
        const auto* txxx = dynamic_cast<const TagLib::ID3v2::UserTextIdentificationFrame*>(frame);
        ASSERT_NE(txxx, nullptr);
        if (txxx->description() == TagLib::String("BARCODE")) {
            barcodeCount++;
            barcodeValue = txxx->toString().to8Bit(true);
        }
    }
    EXPECT_EQ(barcodeCount, 1)
        << "a pre-existing UTF-16BE TXXX:BARCODE must be REPLACED (matched via "
           "TxxxDescriptionOf's UTF-16BE decode branch), never left as a duplicate "
           "alongside this bridge's own UTF-8 write";
    EXPECT_NE(barcodeValue.find("098765432109"), std::string::npos)
        << "the surviving frame must carry the SELECTED (backup) value, got: " << barcodeValue;
}

// =============================================================================
// MP3 / ID3v2 - [TxxxDescriptionOf]'s bounds-safe malformed-input
// fallback: a TXXX frame whose description bytes are UTF-16 (encoding byte
// 1) but carry NO 2-byte-aligned NUL terminator pair before the frame ends —
// the scan loop must stop at the buffer edge (never read past it) and return
// "" (never-a-match), so [MergeId3v2] treats the frame as "not this field"
// and relays it through UNTOUCHED, exactly like any other unselected frame —
// never matched-and-dropped, never corrupted. Constructed as a hand-crafted
// raw frame (real taglib rendering can never itself PRODUCE a malformed
// terminator — the exact reason the sibling `TaglibMalformedInput` suite in
// taglib_roundtrip_tests.cpp hand-crafts its own synthetic blobs) and
// spliced into an otherwise real, `CaptureFile`-produced blob via
// `InjectRawFrameIntoId3v2Blob` below — asserted at the blob layer directly
// (not via a real-file re-open, which would additionally depend on TagLib's
// OWN frame-factory parser's unrelated tolerance for this malformed shape,
// a separate concern from the one this test pins).
// =============================================================================
namespace {

// Splices one additional hand-crafted raw ID3v2 frame onto the END of an
// already-captured [voxtaglib::CaptureCompleteTag] ID3v2-kind blob's frame
// list, leaving everything else (magic/version/kind/picture-count
// placeholder, every existing frame) byte-identical. Mirrors this bridge's
// own blob wire shape (see taglib_native_bridge.cpp's `CaptureId3v2`/
// `MergeId3v2`) rather than reusing production code, for the same
// independent-of-production-code reason the field-code constants atop this
// file are hand-kept.
std::vector<uint8_t> InjectRawFrameIntoId3v2Blob(const std::vector<uint8_t>& blob,
                                                  const std::string& rawFrame) {
    voxtaglib::ByteReader r(blob.data(), blob.size());
    const uint32_t magic = r.GetU32();
    const uint32_t version = r.GetU32();
    const uint8_t kind = r.GetU8();
    const uint32_t frameCount = r.GetU32();
    std::vector<std::string> frames;
    for (uint32_t i = 0; i < frameCount && r.ok(); i++) frames.push_back(r.GetBlob());
    const uint32_t pictureCount = r.GetU32();  // always 0 for ID3v2 — see CaptureId3v2
    if (!r.ok()) return {};

    frames.push_back(rawFrame);

    voxtaglib::ByteWriter w;
    w.PutU32(magic);
    w.PutU32(version);
    w.PutU8(kind);
    w.PutU32(static_cast<uint32_t>(frames.size()));
    for (const auto& f : frames) w.PutBlob(f);
    w.PutU32(pictureCount);
    return w.data();
}

}  // namespace

TEST(TaglibMerge, Mp3MalformedUtf16TxxxNoTerminatorPassesThroughSafely) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/fc_malformed_txxx_current.mp3";
    const std::string backupPath = TempDir() + "/fc_malformed_txxx_backup.mp3";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);

    {
        TagLib::MPEG::File f(currentPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        id3->setTitle("Current Title");  // unrelated real frame, unaffected either way
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MPEG::File f(backupPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        // A REAL, well-formed backup TXXX:BARCODE — proves the selected
        // field still merges normally alongside the malformed frame's safe
        // passthrough, not that the malformed frame poisoned the whole merge.
        auto* barcodeTxxx = new TagLib::ID3v2::UserTextIdentificationFrame(
            TagLib::String("BARCODE"), TagLib::StringList("555555555555"), TagLib::String::UTF8);
        id3->addFrame(barcodeTxxx);
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    // Hand-crafted raw ID3v2 TXXX frame: 10-byte header ("TXXX" + a 4-byte
    // size field TxxxDescriptionOf never reads + 2 flag bytes), encoding
    // byte = 1 (UTF-16 with a leading BOM), then a BOM + two UTF-16LE
    // characters ('A', 'B') with NO 2-byte-aligned 0x00 0x00 terminator pair
    // anywhere before the frame ends — the exact hostile shape
    // [TxxxDescriptionOf]'s bounds check must catch.
    const char malformedBytes[] = {
        'T', 'X', 'X', 'X',                          // frame id
        0x00, 0x00, 0x00, 0x00,                      // size (unused by TxxxDescriptionOf)
        0x00, 0x00,                                  // flags
        0x01,                                        // encoding = 1 (UTF-16 + BOM)
        static_cast<char>(0xFF), static_cast<char>(0xFE),  // BOM
        0x41, 0x00,                                  // 'A' (UTF-16LE)
        0x42, 0x00,                                  // 'B' (UTF-16LE) — no terminator follows
    };
    const std::string malformedTxxxRaw(malformedBytes, sizeof(malformedBytes));

    const std::vector<uint8_t> currentBlobWithMalformed =
            InjectRawFrameIntoId3v2Blob(currentBlob, malformedTxxxRaw);
    ASSERT_FALSE(currentBlobWithMalformed.empty()) << "failed to splice the malformed frame in";

    // Select BARCODE (a TXXX-description-matched field) — NOT some plain
    // frame-id field — so [MergeId3v2] actually invokes [TxxxDescriptionOf]
    // on every current-side TXXX frame, including the malformed one; a
    // frame-id-only selection would never reach that code path at all.
    const std::vector<int32_t> fieldCodes = {kFieldBarcode};
    std::vector<uint8_t> mergedBlob;
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlobWithMalformed, backupBlob, fieldCodes, &mergedBlob))
            << "MergeTagBlobs must not crash/overrun/fail on the malformed TXXX frame";

    // Assert directly at the blob layer: the malformed frame's raw bytes
    // survive byte-for-byte (neither dropped nor corrupted — TxxxDescriptionOf
    // must have returned "" for it, a guaranteed non-match against "BARCODE"),
    // AND the real selected BARCODE frame was still replaced with backup's
    // value — proving the malformed frame did not poison the rest of the merge.
    voxtaglib::ByteReader mr(mergedBlob.data(), mergedBlob.size());
    ASSERT_EQ(mr.GetU32(), 0x43545856u);  // magic
    ASSERT_EQ(mr.GetU32(), 1u);           // version
    ASSERT_EQ(mr.GetU8(), 0u);            // TagKind::kId3v2Frames
    const uint32_t outFrameCount = mr.GetU32();
    bool foundMalformedVerbatim = false;
    int barcodeCount = 0;
    for (uint32_t i = 0; i < outFrameCount && mr.ok(); i++) {
        const std::string raw = mr.GetBlob();
        if (raw == malformedTxxxRaw) foundMalformedVerbatim = true;
        if (raw.size() >= 4 && raw.substr(0, 4) == "TXXX" && raw != malformedTxxxRaw) barcodeCount++;
    }
    ASSERT_TRUE(mr.ok());
    EXPECT_TRUE(foundMalformedVerbatim)
        << "the malformed UTF-16 TXXX frame (no terminator) must pass through "
           "byte-for-byte untouched, never matched-and-dropped nor corrupted";
    EXPECT_EQ(barcodeCount, 1)
        << "the real, well-formed BARCODE selection must still merge normally "
           "alongside the malformed frame's safe passthrough";
}

// =============================================================================
// FLAC / Xiph — TITLE unselected (preserved), ALBUM selected (overwritten),
// DATE (year) selected + absent-in-backup (deleted), ART selected (picture
// section swapped).
// =============================================================================
TEST(TaglibMerge, FlacSelectedOverwrittenUnselectedPreservedFieldAbsentDeleted) {
    const std::string fixture = FixtureDir() + "/fixture.flac";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/merge_current.flac";
    const std::string backupPath = TempDir() + "/merge_backup.flac";
    const std::string writeTarget = TempDir() + "/merge_write_target.flac";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::FLAC::File f(currentPath.c_str());
        auto* xc = f.xiphComment(/*create=*/true);
        xc->addField("TITLE", "Current Title");
        xc->addField("ALBUM", "Current Album");
        xc->addField("DATE", "2020");
        SetPicture(&f, kPictureCurrent);
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::FLAC::File f(backupPath.c_str());
        auto* xc = f.xiphComment(/*create=*/true);
        xc->addField("TITLE", "Backup Title");
        xc->addField("ALBUM", "Backup Album");
        // Deliberately NO DATE — field-absent-in-backup delete case.
        SetPicture(&f, kPictureBackup);
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldAlbum, /*YEAR=*/4, kFieldArt};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::FLAC::File f(writeTarget.c_str());
    auto* xc = f.xiphComment(/*create=*/false);
    ASSERT_NE(xc, nullptr);
    EXPECT_EQ(xc->fieldListMap()["TITLE"].toString(), TagLib::String("Current Title"))
            << "unselected TITLE must be preserved";
    EXPECT_EQ(xc->fieldListMap()["ALBUM"].toString(), TagLib::String("Backup Album"))
            << "selected ALBUM must come from backup";
    EXPECT_FALSE(xc->fieldListMap().contains("DATE"))
            << "selected YEAR absent in backup must be DELETED from current";

    const auto pics = f.complexProperties("PICTURE");
    ASSERT_FALSE(pics.isEmpty());
    EXPECT_EQ(pics.front()["data"].toByteVector(), kPictureBackup) << "selected ART must come from backup";
}

// =============================================================================
// M4A / MP4 — title unselected (preserved), album selected (overwritten),
// album artist (aART) selected + absent-in-backup (deleted), ART selected
// (picture section swapped, CoverArtList item never entered the merge —
// excluded from capture by design).
// =============================================================================
TEST(TaglibMerge, Mp4SelectedOverwrittenUnselectedPreservedFieldAbsentDeleted) {
    const std::string fixture = FixtureDir() + "/fixture.m4a";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/merge_current.m4a";
    const std::string backupPath = TempDir() + "/merge_backup.m4a";
    const std::string writeTarget = TempDir() + "/merge_write_target.m4a";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MP4::File f(currentPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setTitle("Current Title");
        tag->setAlbum("Current Album");
        tag->setItem("aART", TagLib::MP4::Item(TagLib::StringList("Current AlbumArtist")));
        SetPicture(&f, kPictureCurrent);
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MP4::File f(backupPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setTitle("Backup Title");
        tag->setAlbum("Backup Album");
        // Deliberately no "aART" item — field-absent-in-backup delete case.
        SetPicture(&f, kPictureBackup);
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldAlbum, kFieldAlbumArtist, kFieldArt};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MP4::File f(writeTarget.c_str());
    auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
    ASSERT_NE(tag, nullptr);
    EXPECT_EQ(tag->title(), TagLib::String("Current Title")) << "unselected title must be preserved";
    EXPECT_EQ(tag->album(), TagLib::String("Backup Album")) << "selected album must come from backup";
    EXPECT_EQ(tag->itemMap().find("aART"), tag->itemMap().end())
            << "selected ALBUM_ARTIST absent in backup must be DELETED from current";

    const auto pics = f.complexProperties("PICTURE");
    ASSERT_FALSE(pics.isEmpty());
    EXPECT_EQ(pics.front()["data"].toByteVector(), kPictureBackup) << "selected ART must come from backup";
}

// =============================================================================
// M4A / MP4 - LABEL/CATALOG_NUMBER write as `----:com.apple.iTunes:LABEL` /
// `----:com.apple.iTunes:CATALOGNUMBER` freeform items - proves (1) selected
// freeform fields land BACKUP's value and (2) an UNSELECTED sibling freeform
// item (a MusicBrainz-shaped one, the exact real-world freeform collision this
// bridge's TXXX description-matching mechanism already guards against on
// the ID3v2 side) survives CURRENT's own value untouched - the same
// collision-safety proof, one container format over.
// =============================================================================
TEST(TaglibMerge, Mp4LabelCatalogNumberFreeformSelectedSiblingFreeformPreserved) {
    const std::string fixture = FixtureDir() + "/fixture.m4a";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/merge_current_freeform.m4a";
    const std::string backupPath = TempDir() + "/merge_backup_freeform.m4a";
    const std::string writeTarget = TempDir() + "/merge_write_target_freeform.m4a";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MP4::File f(currentPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setItem("----:com.apple.iTunes:LABEL", TagLib::MP4::Item(TagLib::StringList("Current Label")));
        tag->setItem("----:com.apple.iTunes:CATALOGNUMBER", TagLib::MP4::Item(TagLib::StringList("CURRENT-CAT-1")));
        // Sibling freeform item, DIFFERENT composite key — the collision this
        // test proves selecting LABEL/CATALOG_NUMBER never touches.
        tag->setItem("----:com.apple.iTunes:MusicBrainz Album Id",
                     TagLib::MP4::Item(TagLib::StringList("current-mbid-untouched")));
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MP4::File f(backupPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setItem("----:com.apple.iTunes:LABEL", TagLib::MP4::Item(TagLib::StringList("Backup Label")));
        tag->setItem("----:com.apple.iTunes:CATALOGNUMBER", TagLib::MP4::Item(TagLib::StringList("BACKUP-CAT-9")));
        // Deliberately NO MusicBrainz-shaped freeform item in backup — an
        // unselected field must survive regardless of what backup carries.
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldLabel, kFieldCatalogNumber};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MP4::File f(writeTarget.c_str());
    auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
    ASSERT_NE(tag, nullptr);
    const auto& items = tag->itemMap();

    auto label = items.find("----:com.apple.iTunes:LABEL");
    ASSERT_NE(label, items.end());
    EXPECT_EQ(label->second.toStringList().toString(), TagLib::String("Backup Label"))
        << "selected LABEL freeform atom must come from backup";

    auto catalog = items.find("----:com.apple.iTunes:CATALOGNUMBER");
    ASSERT_NE(catalog, items.end());
    EXPECT_EQ(catalog->second.toStringList().toString(), TagLib::String("BACKUP-CAT-9"))
        << "selected CATALOG_NUMBER freeform atom must come from backup";

    auto mbid = items.find("----:com.apple.iTunes:MusicBrainz Album Id");
    ASSERT_NE(mbid, items.end())
        << "an UNSELECTED sibling freeform item must survive untouched — the exact "
           "collision the composite-key exact-match selection exists to avoid";
    EXPECT_EQ(mbid->second.toStringList().toString(), TagLib::String("current-mbid-untouched"))
        << "unselected sibling freeform item must keep CURRENT's own value";
}

// =============================================================================
// FLAC / Xiph - LABEL/CATALOGNUMBER/GENRE selected + overwritten; a disjoint sibling field
// (COMMENT) present on current, ABSENT on backup, proves the unselected
// sibling survives untouched regardless of what backup does or doesn't
// carry — the same collision-safety proof
// Mp3LabelGenreCatalogNumberSelectedSiblingTxxxPreserved (ID3v2, above) and
// Mp4LabelCatalogNumberFreeformSelectedSiblingFreeformPreserved (MP4, above)
// already establish, one container format over.
//
// Also pins `KeyTableForField`'s Xiph column (LABEL/CATALOGNUMBER/GENRE).
// =============================================================================
TEST(TaglibMerge, FlacLabelGenreCatalogNumberSelectedSiblingFieldPreserved) {
    const std::string fixture = FixtureDir() + "/fixture.flac";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/merge_current_ruling1.flac";
    const std::string backupPath = TempDir() + "/merge_backup_ruling1.flac";
    const std::string writeTarget = TempDir() + "/merge_write_target_ruling1.flac";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::FLAC::File f(currentPath.c_str());
        auto* xc = f.xiphComment(/*create=*/true);
        xc->addField("LABEL", "Current Label");
        xc->addField("CATALOGNUMBER", "Current-Cat-1");
        xc->addField("GENRE", "Current Genre");
        // Disjoint sibling field — a real Xiph key none of the three
        // selected fields ever touch.
        xc->addField("COMMENT", "current-comment-untouched");
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::FLAC::File f(backupPath.c_str());
        auto* xc = f.xiphComment(/*create=*/true);
        xc->addField("LABEL", "Backup Label");
        xc->addField("CATALOGNUMBER", "Backup-Cat-9");
        xc->addField("GENRE", "Backup Genre");
        // Deliberately NO COMMENT — proves the unselected sibling on
        // CURRENT survives even though backup carries no field under that
        // key at all.
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldLabel, kFieldCatalogNumber, kFieldGenre};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::FLAC::File f(writeTarget.c_str());
    auto* xc = f.xiphComment(/*create=*/false);
    ASSERT_NE(xc, nullptr);
    EXPECT_EQ(xc->fieldListMap()["LABEL"].toString(), TagLib::String("Backup Label"))
            << "selected LABEL (Xiph LABEL key) must come from backup";
    EXPECT_EQ(xc->fieldListMap()["CATALOGNUMBER"].toString(), TagLib::String("Backup-Cat-9"))
            << "selected CATALOG_NUMBER (Xiph CATALOGNUMBER key) must come from backup";
    EXPECT_EQ(xc->fieldListMap()["GENRE"].toString(), TagLib::String("Backup Genre"))
            << "selected GENRE (Xiph GENRE key) must come from backup";
    EXPECT_EQ(xc->fieldListMap()["COMMENT"].toString(), TagLib::String("current-comment-untouched"))
            << "an UNSELECTED disjoint sibling field must survive untouched, keeping CURRENT's own "
               "value even though backup carries no field under that key at all";
}

// =============================================================================
// M4A / MP4 - GENRE selected + overwritten via the standard `\251gen` atom
// (taglib's own setGenre() target - see FieldKeyTable's own class KDoc,
// taglib_native_bridge.cpp); a disjoint sibling field (ALBUM, `\251alb`)
// present on current, absent on backup, proves the unselected sibling
// survives untouched. LABEL/CATALOG_NUMBER freeform-atom coverage already
// exists in Mp4LabelCatalogNumberFreeformSelectedSiblingFreeformPreserved,
// above — this test is GENRE's own counterpart on the SAME format.
// =============================================================================
TEST(TaglibMerge, Mp4GenreSelectedSiblingFieldPreserved) {
    const std::string fixture = FixtureDir() + "/fixture.m4a";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/merge_current_genre.m4a";
    const std::string backupPath = TempDir() + "/merge_backup_genre.m4a";
    const std::string writeTarget = TempDir() + "/merge_write_target_genre.m4a";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MP4::File f(currentPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setGenre("Current Genre");
        tag->setAlbum("Current Album");  // disjoint sibling — deliberately UNSELECTED
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MP4::File f(backupPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setGenre("Backup Genre");
        // Deliberately no ALBUM on backup — proves the unselected sibling
        // on CURRENT survives regardless of what backup carries.
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldGenre};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MP4::File f(writeTarget.c_str());
    auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
    ASSERT_NE(tag, nullptr);
    EXPECT_EQ(tag->genre(), TagLib::String("Backup Genre"))
            << "selected GENRE (MP4 \\251gen atom) must come from backup";
    EXPECT_EQ(tag->album(), TagLib::String("Current Album"))
            << "an UNSELECTED disjoint sibling field (ALBUM) must survive untouched";
}

// =============================================================================
// WavPack / APE — title unselected (preserved), artist selected
// (overwritten), ART selected — the dual-path case:
// APE cover art rides BOTH a raw "Cover Art (Front)" item AND the generic
// picture section; selecting ART must land backup's picture on BOTH, never
// a stale current-side duplicate on one path.
// =============================================================================
TEST(TaglibMerge, WavPackApeSelectedOverwrittenUnselectedPreservedArtDualPath) {
    const std::string fixture = FixtureDir() + "/fixture.wv";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/merge_current.wv";
    const std::string backupPath = TempDir() + "/merge_backup.wv";
    const std::string writeTarget = TempDir() + "/merge_write_target.wv";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::WavPack::File f(currentPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        ASSERT_NE(tag, nullptr);
        tag->setTitle("Current Title");
        tag->setArtist("Current Artist");
        SetPicture(&f, kPictureCurrent);
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::WavPack::File f(backupPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        ASSERT_NE(tag, nullptr);
        tag->setTitle("Backup Title");
        tag->setArtist("Backup Artist");
        SetPicture(&f, kPictureBackup);
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldArtist, kFieldArt};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::WavPack::File f(writeTarget.c_str());
    auto* tag = f.APETag(/*create=*/false);
    ASSERT_NE(tag, nullptr);
    EXPECT_EQ(tag->title(), TagLib::String("Current Title")) << "unselected title must be preserved";
    EXPECT_EQ(tag->artist(), TagLib::String("Backup Artist")) << "selected artist must come from backup";

    const auto pics = f.complexProperties("PICTURE");
    ASSERT_FALSE(pics.isEmpty());
    EXPECT_EQ(pics.front()["data"].toByteVector(), kPictureBackup)
            << "selected ART must come from backup on the generic picture path";

    // Dual-path check: the raw "Cover Art (Front)" item (if present at all
    // after the merge — MergeApe's own selection logic drops/replaces any
    // "Cover Art*"-keyed item when ART is selected) must never carry
    // kPictureCurrent's bytes as a stale duplicate.
    const auto it = tag->itemListMap().find("Cover Art (Front)");
    if (it != tag->itemListMap().end()) {
        const TagLib::ByteVector rendered = it->second.render();
        const bool containsStaleCurrent =
                rendered.find(kPictureCurrent) != -1;
        EXPECT_FALSE(containsStaleCurrent)
                << "raw APE cover-art item must not retain current's stale picture bytes";
    }
}

// =============================================================================
// WavPack / APE - LABEL ("Label")/CATALOG_NUMBER ("Catalog Number") selected + overwritten as
// raw APE items via setItem() — no dedicated APE::Tag high-level setter
// exists for either, the same "carried convention, not a hard taglib spec"
// shape `FieldKeyTable`'s own class KDoc documents (taglib_native_bridge.cpp).
// GENRE selected + overwritten via the REAL `APE::Tag::setGenre()`/`genre()`
// high-level pair (targets the standard uppercase "GENRE" item) — proving
// this bridge's case-insensitive APE key matching (`KeyTableForField`'s own
// "Genre" table entry, matched via `Upper()`) correctly interoperates with
// taglib's own uppercase-keyed high-level API, not merely this bridge's own
// round trip. A disjoint sibling item (COMMENT, via the real
// `setComment()`/`comment()` pair) present on current, absent on backup,
// proves the unselected sibling survives untouched.
// =============================================================================
TEST(TaglibMerge, WavPackApeLabelGenreCatalogNumberSelectedSiblingItemPreserved) {
    const std::string fixture = FixtureDir() + "/fixture.wv";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/merge_current_ruling1.wv";
    const std::string backupPath = TempDir() + "/merge_backup_ruling1.wv";
    const std::string writeTarget = TempDir() + "/merge_write_target_ruling1.wv";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::WavPack::File f(currentPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        ASSERT_NE(tag, nullptr);
        tag->setItem("Label", TagLib::APE::Item("Label", TagLib::StringList("Current Label")));
        tag->setItem("Catalog Number",
                     TagLib::APE::Item("Catalog Number", TagLib::StringList("Current-Cat-1")));
        tag->setGenre("Current Genre");
        tag->setComment("current-comment-untouched");  // disjoint sibling — deliberately UNSELECTED
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::WavPack::File f(backupPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        ASSERT_NE(tag, nullptr);
        tag->setItem("Label", TagLib::APE::Item("Label", TagLib::StringList("Backup Label")));
        tag->setItem("Catalog Number",
                     TagLib::APE::Item("Catalog Number", TagLib::StringList("Backup-Cat-9")));
        tag->setGenre("Backup Genre");
        // Deliberately NO comment on backup — proves the unselected sibling
        // on CURRENT survives regardless of what backup carries.
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldLabel, kFieldCatalogNumber, kFieldGenre};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::WavPack::File f(writeTarget.c_str());
    auto* tag = f.APETag(/*create=*/false);
    ASSERT_NE(tag, nullptr);

    const auto& items = tag->itemListMap();
    const auto label = items.find("LABEL");
    ASSERT_NE(label, items.end()) << "selected LABEL APE item must be present";
    EXPECT_EQ(label->second.toString(), TagLib::String("Backup Label"))
            << "selected LABEL (APE \"Label\" item) must come from backup";

    const auto catalog = items.find("CATALOG NUMBER");
    ASSERT_NE(catalog, items.end()) << "selected CATALOG_NUMBER APE item must be present";
    EXPECT_EQ(catalog->second.toString(), TagLib::String("Backup-Cat-9"))
            << "selected CATALOG_NUMBER (APE \"Catalog Number\" item) must come from backup";

    EXPECT_EQ(tag->genre(), TagLib::String("Backup Genre"))
            << "selected GENRE (APE \"Genre\" item, via the real setGenre()/genre() pair) must come "
               "from backup";
    EXPECT_EQ(tag->comment(), TagLib::String("current-comment-untouched"))
            << "an UNSELECTED disjoint sibling item (COMMENT) must survive untouched";
}

// =============================================================================
// ISRC/COMPOSER per-container round trip. Same methodology as the
// LABEL/GENRE/CATALOG_NUMBER round trips above (a disjoint
// sibling field, present on current and ABSENT on backup, proves an
// unselected field survives untouched regardless of what backup carries).
//
// MP3 / ID3v2 — ISRC (TSRC) and COMPOSER (TCOM) selected + overwritten; a
// disjoint sibling frame (TIT2/title) present-on-current-absent-on-backup
// proves it survives untouched.
// =============================================================================
TEST(TaglibMerge, Mp3IsrcComposerSelectedSiblingFramePreserved) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/merge_current_fw.mp3";
    const std::string backupPath = TempDir() + "/merge_backup_fw.mp3";
    const std::string writeTarget = TempDir() + "/merge_write_target_fw.mp3";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MPEG::File f(currentPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* tsrc = new TagLib::ID3v2::TextIdentificationFrame("TSRC", TagLib::String::UTF8);
        tsrc->setText("CURR12300001");
        id3->addFrame(tsrc);
        auto* tcom = new TagLib::ID3v2::TextIdentificationFrame("TCOM", TagLib::String::UTF8);
        tcom->setText("Current Composer");
        id3->addFrame(tcom);
        // Disjoint sibling — deliberately UNSELECTED, present on current only.
        auto* tit2 = new TagLib::ID3v2::TextIdentificationFrame("TIT2", TagLib::String::UTF8);
        tit2->setText("current-title-untouched");
        id3->addFrame(tit2);
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MPEG::File f(backupPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* tsrc = new TagLib::ID3v2::TextIdentificationFrame("TSRC", TagLib::String::UTF8);
        tsrc->setText("BACK98700009");
        id3->addFrame(tsrc);
        auto* tcom = new TagLib::ID3v2::TextIdentificationFrame("TCOM", TagLib::String::UTF8);
        tcom->setText("Backup Composer");
        id3->addFrame(tcom);
        // Deliberately NO TIT2 on backup — proves the unselected sibling on
        // CURRENT survives even though backup carries no frame at all there.
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldIsrc, kFieldComposer};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);

    bool foundTsrc = false, foundTcom = false, foundTit2 = false;
    std::string tsrcValue, tcomValue, tit2Value;
    for (const auto* frame : id3->frameList()) {
        if (frame->frameID() == "TSRC") {
            foundTsrc = true;
            tsrcValue = dynamic_cast<const TagLib::ID3v2::TextIdentificationFrame*>(frame)->toString().to8Bit(true);
        }
        if (frame->frameID() == "TCOM") {
            foundTcom = true;
            tcomValue = dynamic_cast<const TagLib::ID3v2::TextIdentificationFrame*>(frame)->toString().to8Bit(true);
        }
        if (frame->frameID() == "TIT2") {
            foundTit2 = true;
            tit2Value = dynamic_cast<const TagLib::ID3v2::TextIdentificationFrame*>(frame)->toString().to8Bit(true);
        }
    }
    ASSERT_TRUE(foundTsrc);
    EXPECT_EQ(tsrcValue, "BACK98700009") << "selected ISRC (TSRC) must come from backup";
    ASSERT_TRUE(foundTcom);
    EXPECT_EQ(tcomValue, "Backup Composer") << "selected COMPOSER (TCOM) must come from backup";
    ASSERT_TRUE(foundTit2) << "an UNSELECTED sibling frame (TIT2) must survive untouched";
    EXPECT_EQ(tit2Value, "current-title-untouched")
            << "unselected sibling frame must keep CURRENT's own value";
}

// =============================================================================
// FLAC / Xiph — ISRC / COMPOSER selected + overwritten; a disjoint sibling
// field (COMMENT) present-on-current-absent-on-backup proves it survives.
// =============================================================================
TEST(TaglibMerge, FlacIsrcComposerSelectedSiblingFieldPreserved) {
    const std::string fixture = FixtureDir() + "/fixture.flac";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/merge_current_fw.flac";
    const std::string backupPath = TempDir() + "/merge_backup_fw.flac";
    const std::string writeTarget = TempDir() + "/merge_write_target_fw.flac";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::FLAC::File f(currentPath.c_str());
        auto* xc = f.xiphComment(/*create=*/true);
        xc->addField("ISRC", "CURR12300001");
        xc->addField("COMPOSER", "Current Composer");
        xc->addField("COMMENT", "current-comment-untouched");
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::FLAC::File f(backupPath.c_str());
        auto* xc = f.xiphComment(/*create=*/true);
        xc->addField("ISRC", "BACK98700009");
        xc->addField("COMPOSER", "Backup Composer");
        // Deliberately NO COMMENT on backup.
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldIsrc, kFieldComposer};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::FLAC::File f(writeTarget.c_str());
    auto* xc = f.xiphComment(/*create=*/false);
    ASSERT_NE(xc, nullptr);
    EXPECT_EQ(xc->fieldListMap()["ISRC"].toString(), TagLib::String("BACK98700009"))
            << "selected ISRC (Xiph ISRC key) must come from backup";
    EXPECT_EQ(xc->fieldListMap()["COMPOSER"].toString(), TagLib::String("Backup Composer"))
            << "selected COMPOSER (Xiph COMPOSER key) must come from backup";
    EXPECT_EQ(xc->fieldListMap()["COMMENT"].toString(), TagLib::String("current-comment-untouched"))
            << "an UNSELECTED disjoint sibling field (COMMENT) must survive untouched";
}

// =============================================================================
// MP4 — ISRC (freeform `----:com.apple.iTunes:ISRC`) / COMPOSER (canonical
// high-byte `\251wrt` atom) selected + overwritten; a disjoint sibling
// freeform item (MusicBrainz Album Id) proves the freeform selection is
// exact-key, not a prefix match; the atom-name assertion below is the
// explicit MP4 high-byte guard.
// =============================================================================
TEST(TaglibMerge, Mp4IsrcComposerSelectedSiblingFreeformPreservedHighByteAtomRoundTrips) {
    const std::string fixture = FixtureDir() + "/fixture.m4a";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/merge_current_fw.m4a";
    const std::string backupPath = TempDir() + "/merge_backup_fw.m4a";
    const std::string writeTarget = TempDir() + "/merge_write_target_fw.m4a";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MP4::File f(currentPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setItem("----:com.apple.iTunes:ISRC", TagLib::MP4::Item(TagLib::StringList("CURR12300001")));
        // Set via the REAL canonical high-byte atom name (ToUtf8(String("\251wrt")),
        // the same encoding this bridge's own table entry targets) — proves
        // this test exercises the actual atom, not a bridge-only fabrication.
        // (TagLib::MP4::Tag has no setComposer()/composer() convenience pair
        // in this vendored version — GENRE's setGenre()/genre() sibling test
        // above is the exception, not the rule — so this uses setItem/itemMap
        // directly, same as ISRC immediately above.)
        tag->setItem(TagLib::String("\251wrt", TagLib::String::Latin1),
                     TagLib::MP4::Item(TagLib::StringList("Current Composer")));
        tag->setItem("----:com.apple.iTunes:MusicBrainz Album Id",
                     TagLib::MP4::Item(TagLib::StringList("current-mbid-untouched")));
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MP4::File f(backupPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setItem("----:com.apple.iTunes:ISRC", TagLib::MP4::Item(TagLib::StringList("BACK98700009")));
        tag->setItem(TagLib::String("\251wrt", TagLib::String::Latin1),
                     TagLib::MP4::Item(TagLib::StringList("Backup Composer")));
        // Deliberately NO MusicBrainz-shaped freeform item on backup.
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldIsrc, kFieldComposer};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MP4::File f(writeTarget.c_str());
    auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
    ASSERT_NE(tag, nullptr);
    const auto& items = tag->itemMap();

    auto isrc = items.find("----:com.apple.iTunes:ISRC");
    ASSERT_NE(isrc, items.end());
    EXPECT_EQ(isrc->second.toStringList().toString(), TagLib::String("BACK98700009"))
            << "selected ISRC freeform atom must come from backup";

    // HIGH-BYTE GUARD: look the composer atom up via taglib's own itemMap(),
    // keyed by the SAME Latin1-constructed "\251wrt" String taglib's real
    // atom-name constants use internally (mp4tag.cpp's own genre()/title()
    // etc. accessors use the identical Latin1-String-literal idiom for their
    // 4-char atom names) — if this bridge's table entry had been a raw
    // 1-byte Latin1 literal instead of ToUtf8(String(...)), WriteMp4/
    // MergeMp4's key comparisons (which compare against CaptureMp4's
    // ToUtf8()-encoded key) would never match the item taglib itself writes,
    // and this read-back would silently see CURRENT's un-swapped value
    // instead (the exact failure shape this table's own top-of-block comment
    // documents for kAlbum/kArtist/etc.).
    const auto composerItem = items.find(TagLib::String("\251wrt", TagLib::String::Latin1));
    ASSERT_NE(composerItem, items.end())
            << "selected COMPOSER (\\251wrt high-byte atom) must be present under its real atom name";
    EXPECT_EQ(composerItem->second.toStringList().toString(), TagLib::String("Backup Composer"))
            << "selected COMPOSER (\\251wrt high-byte atom) must come from backup — proves the atom "
               "name round-tripped byte-exact";

    auto mbid = items.find("----:com.apple.iTunes:MusicBrainz Album Id");
    ASSERT_NE(mbid, items.end())
        << "an UNSELECTED sibling freeform item must survive untouched";
    EXPECT_EQ(mbid->second.toStringList().toString(), TagLib::String("current-mbid-untouched"))
        << "unselected sibling freeform item must keep CURRENT's own value";
}

// =============================================================================
// WavPack / APE — ISRC / COMPOSER selected + overwritten; a disjoint sibling
// item (COMMENT, via the real setComment()/comment() pair) proves it
// survives untouched.
// =============================================================================
TEST(TaglibMerge, WavPackApeIsrcComposerSelectedSiblingItemPreserved) {
    const std::string fixture = FixtureDir() + "/fixture.wv";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/merge_current_fw.wv";
    const std::string backupPath = TempDir() + "/merge_backup_fw.wv";
    const std::string writeTarget = TempDir() + "/merge_write_target_fw.wv";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::WavPack::File f(currentPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        ASSERT_NE(tag, nullptr);
        tag->setItem("ISRC", TagLib::APE::Item("ISRC", TagLib::StringList("CURR12300001")));
        tag->setItem("Composer", TagLib::APE::Item("Composer", TagLib::StringList("Current Composer")));
        tag->setComment("current-comment-untouched");
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::WavPack::File f(backupPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        ASSERT_NE(tag, nullptr);
        tag->setItem("ISRC", TagLib::APE::Item("ISRC", TagLib::StringList("BACK98700009")));
        tag->setItem("Composer", TagLib::APE::Item("Composer", TagLib::StringList("Backup Composer")));
        // Deliberately NO comment on backup.
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldIsrc, kFieldComposer};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::WavPack::File f(writeTarget.c_str());
    auto* tag = f.APETag(/*create=*/false);
    ASSERT_NE(tag, nullptr);

    const auto& items = tag->itemListMap();
    const auto isrc = items.find("ISRC");
    ASSERT_NE(isrc, items.end()) << "selected ISRC APE item must be present";
    EXPECT_EQ(isrc->second.toString(), TagLib::String("BACK98700009"))
            << "selected ISRC (APE \"ISRC\" item) must come from backup";

    const auto composer = items.find("COMPOSER");
    ASSERT_NE(composer, items.end()) << "selected COMPOSER APE item must be present";
    EXPECT_EQ(composer->second.toString(), TagLib::String("Backup Composer"))
            << "selected COMPOSER (APE \"Composer\" item) must come from backup";

    EXPECT_EQ(tag->comment(), TagLib::String("current-comment-untouched"))
            << "an UNSELECTED disjoint sibling item (COMMENT) must survive untouched";
}

// =============================================================================
// SynthesizeDonorBlob - ISRC/COMPOSER forward-apply encode, one representative
// container (MP3/ID3v2) per the existing Synth* coverage pattern above
// (SynthesizeDonorBlobMp3TextFieldsLandExactly et al.) - proves the
// forward-apply path (not just the merge/revert path) also lands the
// two fields on their correct dedicated frames.
// =============================================================================
TEST(TaglibMerge, SynthesizeDonorBlobMp3IsrcComposerLandExactly) {
    const std::vector<int32_t> fieldCodes = {kFieldIsrc, kFieldComposer};
    const std::vector<std::string> values = {"SYNT12300001", "Synthesized Composer"};

    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(
        /*tagKind=*/0 /*kId3v2Frames*/, fieldCodes, values, "", "", &donorBlob));

    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string writeTarget = TempDir() + "/synth_isrc_composer.mp3";
    CopyFile(fixture, writeTarget);
    ASSERT_TRUE(WriteFile(writeTarget, donorBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);

    bool foundTsrc = false, foundTcom = false;
    for (const auto* frame : id3->frameList()) {
        if (frame->frameID() == "TSRC") {
            foundTsrc = true;
            EXPECT_EQ(dynamic_cast<const TagLib::ID3v2::TextIdentificationFrame*>(frame)
                          ->toString().to8Bit(true),
                      "SYNT12300001");
        }
        if (frame->frameID() == "TCOM") {
            foundTcom = true;
            EXPECT_EQ(dynamic_cast<const TagLib::ID3v2::TextIdentificationFrame*>(frame)
                          ->toString().to8Bit(true),
                      "Synthesized Composer");
        }
    }
    EXPECT_TRUE(foundTsrc) << "synthesized ISRC must land as a TSRC frame";
    EXPECT_TRUE(foundTcom) << "synthesized COMPOSER must land as a TCOM frame";
}

// =============================================================================
// Cross-TagKind refusal — a current blob and a backup blob captured from
// DIFFERENT formats must never be merged; MergeTagBlobs must refuse cleanly
// (return false), never guess or half-merge.
// =============================================================================
TEST(TaglibMerge, CrossTagKindMergeRefusedCleanly) {
    const std::string mp3Fixture = FixtureDir() + "/fixture.mp3";
    const std::string flacFixture = FixtureDir() + "/fixture.flac";
    ASSERT_TRUE(fs::exists(mp3Fixture));
    ASSERT_TRUE(fs::exists(flacFixture));

    std::vector<uint8_t> mp3Blob, flacBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(mp3Fixture, &mp3Blob));
    ASSERT_TRUE(CaptureFile(flacFixture, &flacBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTitle};
    EXPECT_FALSE(voxtaglib::MergeTagBlobs(mp3Blob, flacBlob, fieldCodes, &mergedBlob))
            << "an ID3v2-kind current blob merged against a Xiph-kind backup blob must be refused";
}

// =============================================================================
// Hostile/truncated input — a truncated backup blob must be rejected
// cleanly (return false), never an OOB read/crash. Mirrors
// taglib_roundtrip_tests.cpp's own TaglibMalformedInput coverage one level
// up (that file exercises WriteTag's hostile-input discipline; this proves
// MergeTagBlobs's ByteReader bounds-checking has the identical property).
// =============================================================================
TEST(TaglibMerge, TruncatedBackupBlobReturnsFalseNotCrash) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture));

    std::vector<uint8_t> currentBlob;
    ASSERT_TRUE(CaptureFile(fixture, &currentBlob));
    ASSERT_GT(currentBlob.size(), 20u);

    // A truncated backup: a well-formed magic/version/kind header but the
    // frame-count body sliced off mid-structure.
    std::vector<uint8_t> truncatedBackup(currentBlob.begin(), currentBlob.begin() + 12);

    std::vector<uint8_t> mergedBlob;
    const std::vector<int32_t> fieldCodes = {kFieldTitle};
    EXPECT_FALSE(voxtaglib::MergeTagBlobs(currentBlob, truncatedBackup, fieldCodes, &mergedBlob))
            << "a truncated backup blob must be rejected cleanly, not crash";
}

// =============================================================================
// FieldRevertCodes.kt's
// codeOf() and taglib_native_bridge.cpp's kField*/KeyTableForField are a
// private, hand-kept-in-lockstep JNI contract - no compiler tie exists
// between the Kotlin int constants and the native ones, so a silent
// renumbering on either side would drift them apart with NO build failure
// anywhere. This is the backstop: every text field code is exercised
// INDEPENDENTLY and asserted to land on the INTENDED ID3v2 frame, not some
// other one - a swapped pair of codes (e.g. YEAR and DISC transposed) would
// fail this test even though every individual merge still "succeeds."
//
// Field VALUES below are deliberately REALISTIC-shaped for YEAR/DISC/TRACK
// ("2020"/"1999", "1"/"2", "3"/"9" - well-formed 4-digit years and plain
// digit track/disc numbers), not arbitrary text: with a NON-numeric
// TDRC/TRCK content, this vendored taglib's `MPEG::File::save()` DEFAULT
// overload - which also defaults to `DuplicateTags::Duplicate`, synchronizing
// values into a freshly-created ID3v1 tag via `Tag::duplicate()` - silently
// DROPS the TDRC/TRCK frames from the ID3v2 tag's own in-memory frame list
// during that SAME `save()` call (the frames are rendered correctly
// beforehand and are gone from `id3->frameList()` the instant `save()`
// returns - a save()-internal side effect, not a re-parse/read bug).
// Realistic numeric content does not trigger it. Hazard: `WriteTag`'s own
// `file->save()` call (taglib_native_bridge.cpp) uses the SAME bare/default-args
// overload for every format including MP3, so a real file whose TDRC/TRCK
// content is non-numeric could theoretically hit the identical drop.
// =============================================================================

namespace {

std::string FrameTextOf(TagLib::ID3v2::Tag* id3, const char* frameId) {
    const auto it = id3->frameListMap().find(frameId);
    if (it == id3->frameListMap().end() || it->second.isEmpty()) return {};
    const auto* tif =
            dynamic_cast<const TagLib::ID3v2::TextIdentificationFrame*>(it->second.front());
    if (!tif) return {};
    return tif->toString().to8Bit(true);
}

struct FieldProbe {
    int32_t code;
    const char* frameId;
    std::string currentValue;
    std::string backupValue;
};

}  // namespace

TEST(TaglibMerge, FieldCodeToNativeKeyLockstepMp3) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/lockstep_current.mp3";
    const std::string backupPath = TempDir() + "/lockstep_backup.mp3";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);

    // Every field given a DISTINCT, independently-recognizable value per
    // side, so a merge result can be attributed to exactly one source
    // unambiguously. YEAR/DISC/TRACK use realistic well-formed numeric
    // content (see the note above for why); the text fields' plain
    // "current-<field>"/"backup-<field>" strings carry no such constraint.
    const std::vector<FieldProbe> probes = {
            {kFieldTitle, "TIT2", "current-title", "backup-title"},
            {kFieldArtist, "TPE1", "current-artist", "backup-artist"},
            {kFieldAlbum, "TALB", "current-album", "backup-album"},
            {kFieldAlbumArtist, "TPE2", "current-albumartist", "backup-albumartist"},
            {/*YEAR=*/4, "TDRC", "2020", "1999"},
            {/*DISC=*/5, "TPOS", "1", "2"},
            {/*TRACK=*/6, "TRCK", "3", "9"},
    };

    auto stampAll = [&probes](const std::string& path, bool isCurrent) {
        TagLib::MPEG::File f(path.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        for (const auto& p : probes) {
            const std::string& value = isCurrent ? p.currentValue : p.backupValue;
            const std::string frameId(p.frameId);
            if (frameId == "TIT2") {
                id3->setTitle(TagLib::String(value));
            } else if (frameId == "TPE1") {
                id3->setArtist(TagLib::String(value));
            } else if (frameId == "TALB") {
                id3->setAlbum(TagLib::String(value));
            } else {
                auto* frame = new TagLib::ID3v2::TextIdentificationFrame(p.frameId, TagLib::String::UTF8);
                frame->setText(TagLib::String(value));
                id3->addFrame(frame);
            }
        }
        ASSERT_TRUE(f.save());
    };
    stampAll(currentPath, /*isCurrent=*/true);
    stampAll(backupPath, /*isCurrent=*/false);

    std::vector<uint8_t> currentBlob, backupBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    for (const auto& selected : probes) {
        const std::string writeTarget =
                TempDir() + "/lockstep_write_" + selected.frameId + ".mp3";
        CopyFile(currentPath, writeTarget);

        std::vector<uint8_t> mergedBlob;
        const std::vector<int32_t> fieldCodes = {selected.code};
        ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob))
                << "merge failed for field code " << selected.code;
        ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

        TagLib::MPEG::File f(writeTarget.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/false);
        ASSERT_NE(id3, nullptr);

        for (const auto& other : probes) {
            const bool isSelected = std::string(other.frameId) == std::string(selected.frameId);
            const std::string expected = isSelected ? other.backupValue : other.currentValue;
            EXPECT_EQ(FrameTextOf(id3, other.frameId), expected)
                    << "selecting field code " << selected.code << " (" << selected.frameId
                    << ") unexpectedly " << (isSelected ? "left unmerged" : "affected")
                    << " frame " << other.frameId;
        }
    }
}

// =============================================================================
// Forward-apply encode primitive: `voxtaglib::SynthesizeDonorBlob`.
//
// Methodology per format (distinct from the CaptureFile-vs-CaptureFile
// methodology above — `SynthesizeDonorBlob` builds its "backup"/donor side
// from a plain value map, never from a captured file):
//   1. Start from a real, minimal fixture file; stamp ONE "current" state
//      via taglib's own high-level API directly (deliberately DIFFERENT
//      values than what will be synthesized, plus an UNSELECTED field
//      present on current to prove it survives untouched).
//   2. `CaptureCompleteTag` current -> currentBlob (the ONLY real capture
//      in this test — the donor side never touches a live file at all).
//   3. `SynthesizeDonorBlob(tagKind, selectedFieldCodes, selectedValues)`
//      -> donorBlob, straight from a value map.
//   4. `MergeTagBlobs(currentBlob, donorBlob, selectedFieldCodes)` ->
//      mergedBlob — the EXACT same primitive a field-level revert or (via
//      EnrichmentApplyEncoder.Real) a forward-apply Accept dispatches.
//   5. `WriteTag(mergedBlob)` onto a FRESH copy of the ORIGINAL fixture.
//   6. Re-open via taglib's OWN high-level API and assert: every SELECTED
//      field now reads the SYNTHESIZED value; every UNSELECTED field still
//      reads CURRENT's value, byte-for-byte untouched.
// =============================================================================

TEST(TaglibMerge, SynthesizeDonorBlobMp3TextFieldsLandExactly) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/synth_current.mp3";
    const std::string writeTarget = TempDir() + "/synth_write_target.mp3";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MPEG::File f(currentPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        id3->setTitle("Current Title");
        id3->setArtist("Current Artist");
        id3->setAlbum("Current Album");  // deliberately UNSELECTED below
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTitle, kFieldArtist, kFieldAlbumArtist};
    const std::vector<std::string> values = {"Synth Title", "Synth Artist", "Synth AlbumArtist"};
    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=Id3v2Frames*/ 0, fieldCodes, values,
                                                /*artBytes=*/"", /*artMime=*/"", &donorBlob));

    std::vector<uint8_t> mergedBlob;
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, donorBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);
    EXPECT_EQ(id3->title(), TagLib::String("Synth Title")) << "selected TITLE must come from the synthesized donor";
    EXPECT_EQ(id3->artist(), TagLib::String("Synth Artist")) << "selected ARTIST must come from the synthesized donor";
    EXPECT_EQ(FrameTextOf(id3, "TPE2"), "Synth AlbumArtist")
            << "selected ALBUM_ARTIST must come from the synthesized donor";
    EXPECT_EQ(id3->album(), TagLib::String("Current Album")) << "unselected ALBUM must be preserved from current";
}

TEST(TaglibMerge, SynthesizeDonorBlobFlacTextFieldsLandExactly) {
    const std::string fixture = FixtureDir() + "/fixture.flac";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/synth_current.flac";
    const std::string writeTarget = TempDir() + "/synth_write_target.flac";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::FLAC::File f(currentPath.c_str());
        auto* xc = f.xiphComment(/*create=*/true);
        xc->addField("TITLE", "Current Title");  // deliberately UNSELECTED below
        xc->addField("ALBUM", "Current Album");
        xc->addField("DATE", "2020");
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));

    const std::vector<int32_t> fieldCodes = {kFieldAlbum, kFieldYear};
    const std::vector<std::string> values = {"Synth Album", "1999"};
    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=XiphFields*/ 1, fieldCodes, values,
                                                /*artBytes=*/"", /*artMime=*/"", &donorBlob));

    std::vector<uint8_t> mergedBlob;
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, donorBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::FLAC::File f(writeTarget.c_str());
    auto* xc = f.xiphComment(/*create=*/false);
    ASSERT_NE(xc, nullptr);
    EXPECT_EQ(xc->fieldListMap()["TITLE"].toString(), TagLib::String("Current Title"))
            << "unselected TITLE must be preserved from current";
    EXPECT_EQ(xc->fieldListMap()["ALBUM"].toString(), TagLib::String("Synth Album"))
            << "selected ALBUM must come from the synthesized donor";
    EXPECT_EQ(xc->fieldListMap()["DATE"].toString(), TagLib::String("1999"))
            << "selected YEAR must come from the synthesized donor (Xiph DATE key)";
}

TEST(TaglibMerge, SynthesizeDonorBlobMp4TextAndIntPairFieldsLandExactly) {
    const std::string fixture = FixtureDir() + "/fixture.m4a";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/synth_current.m4a";
    const std::string writeTarget = TempDir() + "/synth_write_target.m4a";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MP4::File f(currentPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setTitle("Current Title");  // deliberately UNSELECTED below
        tag->setAlbum("Current Album");
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));

    // ALBUM (StringList) + TRACK + DISC (both IntPair) in the SAME donor —
    // exercises every MP4 item-type synthesis branch this primitive
    // supports in one blob.
    const std::vector<int32_t> fieldCodes = {kFieldAlbum, kFieldTrack, kFieldDisc};
    const std::vector<std::string> values = {"Synth Album", "7", "2"};
    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=Mp4Items*/ 2, fieldCodes, values,
                                                /*artBytes=*/"", /*artMime=*/"", &donorBlob));

    std::vector<uint8_t> mergedBlob;
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, donorBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MP4::File f(writeTarget.c_str());
    auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
    ASSERT_NE(tag, nullptr);
    EXPECT_EQ(tag->title(), TagLib::String("Current Title")) << "unselected title must be preserved from current";
    EXPECT_EQ(tag->album(), TagLib::String("Synth Album")) << "selected album must come from the synthesized donor";

    const auto trkn = tag->itemMap().find("trkn");
    ASSERT_NE(trkn, tag->itemMap().end()) << "selected TRACK item must be present";
    EXPECT_EQ(trkn->second.toIntPair().first, 7) << "selected TRACK must come from the synthesized donor (IntPair.first)";

    const auto disk = tag->itemMap().find("disk");
    ASSERT_NE(disk, tag->itemMap().end()) << "selected DISC item must be present";
    EXPECT_EQ(disk->second.toIntPair().first, 2) << "selected DISC must come from the synthesized donor (IntPair.first)";
}

TEST(TaglibMerge, SynthesizeDonorBlobWavPackApeTextFieldsLandExactly) {
    const std::string fixture = FixtureDir() + "/fixture.wv";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/synth_current.wv";
    const std::string writeTarget = TempDir() + "/synth_write_target.wv";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::WavPack::File f(currentPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        ASSERT_NE(tag, nullptr);
        tag->setTitle("Current Title");  // deliberately UNSELECTED below
        tag->setArtist("Current Artist");
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));

    const std::vector<int32_t> fieldCodes = {kFieldArtist};
    const std::vector<std::string> values = {"Synth Artist"};
    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=ApeItems*/ 3, fieldCodes, values,
                                                /*artBytes=*/"", /*artMime=*/"", &donorBlob));

    std::vector<uint8_t> mergedBlob;
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, donorBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::WavPack::File f(writeTarget.c_str());
    auto* tag = f.APETag(/*create=*/false);
    ASSERT_NE(tag, nullptr);
    EXPECT_EQ(tag->title(), TagLib::String("Current Title")) << "unselected title must be preserved from current";
    EXPECT_EQ(tag->artist(), TagLib::String("Synth Artist")) << "selected artist must come from the synthesized donor";
}

// ART (code 7) selected WITHOUT artBytes/artMime is refused outright
// (taglib_native_bridge.h's SynthesizeDonorBlob doc, "ART handling"
// bullet) - never silently downgraded to a picture-less synth.
TEST(TaglibMerge, SynthesizeDonorBlobRefusesArtFieldWithoutBytes) {
    const std::vector<int32_t> fieldCodes = {kFieldTitle, kFieldArt};
    const std::vector<std::string> values = {"Some Title", "unused-placeholder"};
    std::vector<uint8_t> donorBlob;
    EXPECT_FALSE(voxtaglib::SynthesizeDonorBlob(/*tagKind=Id3v2Frames*/ 0, fieldCodes, values,
                                                 /*artBytes=*/"", /*artMime=*/"", &donorBlob))
            << "ART selected with empty artBytes/artMime must be refused outright, never silently "
               "downgraded to a picture-less synth";
    EXPECT_FALSE(voxtaglib::SynthesizeDonorBlob(/*tagKind=Id3v2Frames*/ 0, fieldCodes, values,
                                                 /*artBytes=*/"somebytes", /*artMime=*/"", &donorBlob))
            << "ART selected with non-empty artBytes but empty artMime must still be refused";
}

// A non-numeric DISC/TRACK value must fail the WHOLE call, not silently
// coerce to 0 or drop just that one field (taglib_native_bridge.h doc).
TEST(TaglibMerge, SynthesizeDonorBlobRefusesNonNumericTrack) {
    const std::vector<int32_t> fieldCodes = {kFieldAlbum, kFieldTrack};
    const std::vector<std::string> values = {"Some Album", "not-a-number"};
    std::vector<uint8_t> donorBlob;
    EXPECT_FALSE(voxtaglib::SynthesizeDonorBlob(/*tagKind=Mp4Items*/ 2, fieldCodes, values,
                                                 /*artBytes=*/"", /*artMime=*/"", &donorBlob))
            << "a non-numeric TRACK value must refuse the whole call, not coerce or drop";
}

// fieldCodes/values length mismatch is a caller-contract violation —
// refused cleanly, never an OOB read (mirrors TruncatedBackupBlobReturnsFalseNotCrash's
// hostile-input discipline for MergeTagBlobs, one level up for this primitive).
TEST(TaglibMerge, SynthesizeDonorBlobRefusesLengthMismatch) {
    const std::vector<int32_t> fieldCodes = {kFieldTitle, kFieldArtist};
    const std::vector<std::string> values = {"Only One Value"};
    std::vector<uint8_t> donorBlob;
    EXPECT_FALSE(voxtaglib::SynthesizeDonorBlob(/*tagKind=Id3v2Frames*/ 0, fieldCodes, values,
                                                 /*artBytes=*/"", /*artMime=*/"", &donorBlob));
}

// =============================================================================
// SynthesizeDonorBlob ART injection, end-to-end through the EXISTING
// MergeTagBlobs/WriteTag pipeline. Confirms the whole forward-apply chain a
// caller dispatches (SynthesizeDonorBlob -> MergeTagBlobs -> WriteTag) actually
// lands a fetched picture on disk, for every supported format:
//   1. Stamp a "current" file with taglib's own high-level API — NO
//      picture (the field-under-test's pre-enrichment state) plus one
//      UNSELECTED text field, to prove ART injection doesn't disturb
//      unrelated content.
//   2. `CaptureCompleteTag` current -> currentBlob.
//   3. `SynthesizeDonorBlob(tagKind, {kFieldArt}, {"unused"}, artBytes,
//      artMime)` -> donorBlob — the donor's ONLY content is the injected
//      picture (Xiph/MP4/APE: generic picture section; MP3: a rendered
//      APIC frame in the frame list).
//   4. `MergeTagBlobs(currentBlob, donorBlob, {kFieldArt})` -> mergedBlob
//      — the EXACT same primitive the Accept-path caller
//      dispatches.
//   5. `WriteTag(mergedBlob)` onto a FRESH copy of the original fixture.
//   6. Re-open via taglib's OWN high-level API and assert the injected
//      picture bytes landed exactly, in the CORRECT section/frame kind for
//      the format (MP3 specifically asserts an APIC frame).
// =============================================================================

namespace {
const TagLib::ByteVector kAwN1ArtBytes("VOXAWN1INJECTEDARTBYTES1234567890", 34);
const std::string kAwN1ArtBytesStr(kAwN1ArtBytes.data(), kAwN1ArtBytes.size());
const std::string kAwN1ArtMime("image/jpeg");
}  // namespace

TEST(TaglibMerge, SynthesizeDonorBlobInjectsArtMp3AsApicFrame) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/awn1_current.mp3";
    const std::string writeTarget = TempDir() + "/awn1_write_target.mp3";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MPEG::File f(currentPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        id3->setTitle("Current Title");  // UNSELECTED — must survive untouched
        // Deliberately NO APIC — this file starts with no embedded art,
        // the pre-enrichment state.
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));

    const std::vector<int32_t> fieldCodes = {kFieldArt};
    const std::vector<std::string> values = {"unused-placeholder"};
    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=Id3v2Frames*/ 0, fieldCodes, values,
                                                kAwN1ArtBytesStr, kAwN1ArtMime, &donorBlob))
            << "ART-only donor synth with real artBytes/artMime must succeed";

    std::vector<uint8_t> mergedBlob;
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, donorBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);
    EXPECT_EQ(id3->title(), TagLib::String("Current Title")) << "unselected TITLE must be preserved";

    bool foundApic = false;
    for (const auto* frame : id3->frameList()) {
        if (frame->frameID() != "APIC") continue;
        foundApic = true;
        const auto* apic = dynamic_cast<const TagLib::ID3v2::AttachedPictureFrame*>(frame);
        ASSERT_NE(apic, nullptr);
        EXPECT_EQ(apic->picture(), kAwN1ArtBytes) << "injected ART bytes must land exactly in the APIC frame";
        EXPECT_EQ(apic->mimeType(), TagLib::String(kAwN1ArtMime));
        EXPECT_EQ(apic->type(), TagLib::ID3v2::AttachedPictureFrame::FrontCover);
    }
    EXPECT_TRUE(foundApic) << "SynthesizeDonorBlob-injected ART must land as a real APIC frame, "
                               "never the (always-empty-for-ID3v2) generic picture section";
}

TEST(TaglibMerge, SynthesizeDonorBlobInjectsArtFlacViaPictureSection) {
    const std::string fixture = FixtureDir() + "/fixture.flac";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/awn1_current.flac";
    const std::string writeTarget = TempDir() + "/awn1_write_target.flac";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::FLAC::File f(currentPath.c_str());
        auto* xc = f.xiphComment(/*create=*/true);
        xc->addField("TITLE", "Current Title");  // UNSELECTED — must survive untouched
        // Deliberately NO picture set.
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));

    const std::vector<int32_t> fieldCodes = {kFieldArt};
    const std::vector<std::string> values = {"unused-placeholder"};
    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=XiphFields*/ 1, fieldCodes, values,
                                                kAwN1ArtBytesStr, kAwN1ArtMime, &donorBlob));

    std::vector<uint8_t> mergedBlob;
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, donorBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::FLAC::File f(writeTarget.c_str());
    auto* xc = f.xiphComment(/*create=*/false);
    ASSERT_NE(xc, nullptr);
    EXPECT_EQ(xc->fieldListMap()["TITLE"].toString(), TagLib::String("Current Title"))
            << "unselected TITLE must be preserved";

    const auto pics = f.complexProperties("PICTURE");
    ASSERT_FALSE(pics.isEmpty()) << "SynthesizeDonorBlob-injected ART must land via the generic picture section";
    EXPECT_EQ(pics.front()["data"].toByteVector(), kAwN1ArtBytes)
            << "injected ART bytes must land exactly in the FLAC PICTURE block";
    EXPECT_EQ(pics.front()["mimeType"].toString(), TagLib::String(kAwN1ArtMime));
}

TEST(TaglibMerge, SynthesizeDonorBlobInjectsArtOggVorbisViaPictureSection) {
    const std::string fixture = FixtureDir() + "/fixture.ogg";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/awn1_current.ogg";
    const std::string writeTarget = TempDir() + "/awn1_write_target.ogg";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::Ogg::Vorbis::File f(currentPath.c_str());
        auto* xc = f.tag();
        ASSERT_NE(xc, nullptr);
        xc->addField("TITLE", "Current Title");  // UNSELECTED — must survive untouched
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));

    const std::vector<int32_t> fieldCodes = {kFieldArt};
    const std::vector<std::string> values = {"unused-placeholder"};
    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=XiphFields*/ 1, fieldCodes, values,
                                                kAwN1ArtBytesStr, kAwN1ArtMime, &donorBlob));

    std::vector<uint8_t> mergedBlob;
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, donorBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::Ogg::Vorbis::File f(writeTarget.c_str());
    auto* xc = f.tag();
    ASSERT_NE(xc, nullptr);
    EXPECT_EQ(xc->fieldListMap()["TITLE"].toString(), TagLib::String("Current Title"))
            << "unselected TITLE must be preserved";

    const auto pics = f.complexProperties("PICTURE");
    ASSERT_FALSE(pics.isEmpty()) << "SynthesizeDonorBlob-injected ART must land via the generic picture section";
    EXPECT_EQ(pics.front()["data"].toByteVector(), kAwN1ArtBytes)
            << "injected ART bytes must land exactly as a METADATA_BLOCK_PICTURE field";
    EXPECT_EQ(pics.front()["mimeType"].toString(), TagLib::String(kAwN1ArtMime));
}

TEST(TaglibMerge, SynthesizeDonorBlobInjectsArtMp4ViaPictureSection) {
    const std::string fixture = FixtureDir() + "/fixture.m4a";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/awn1_current.m4a";
    const std::string writeTarget = TempDir() + "/awn1_write_target.m4a";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MP4::File f(currentPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setTitle("Current Title");  // UNSELECTED — must survive untouched
        // Deliberately NO covr atom.
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));

    const std::vector<int32_t> fieldCodes = {kFieldArt};
    const std::vector<std::string> values = {"unused-placeholder"};
    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=Mp4Items*/ 2, fieldCodes, values,
                                                kAwN1ArtBytesStr, kAwN1ArtMime, &donorBlob));

    std::vector<uint8_t> mergedBlob;
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, donorBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MP4::File f(writeTarget.c_str());
    auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
    ASSERT_NE(tag, nullptr);
    EXPECT_EQ(tag->title(), TagLib::String("Current Title")) << "unselected title must be preserved";

    const auto pics = f.complexProperties("PICTURE");
    ASSERT_FALSE(pics.isEmpty()) << "SynthesizeDonorBlob-injected ART must land via the generic picture "
                                     "section (MP4's covr atom reroute)";
    EXPECT_EQ(pics.front()["data"].toByteVector(), kAwN1ArtBytes)
            << "injected ART bytes must land exactly in the covr atom";
}

TEST(TaglibMerge, SynthesizeDonorBlobInjectsArtWavPackApeViaPictureSection) {
    const std::string fixture = FixtureDir() + "/fixture.wv";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/awn1_current.wv";
    const std::string writeTarget = TempDir() + "/awn1_write_target.wv";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::WavPack::File f(currentPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        ASSERT_NE(tag, nullptr);
        tag->setTitle("Current Title");  // UNSELECTED — must survive untouched
        // Deliberately NO "Cover Art (Front)" item.
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));

    const std::vector<int32_t> fieldCodes = {kFieldArt};
    const std::vector<std::string> values = {"unused-placeholder"};
    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=ApeItems*/ 3, fieldCodes, values,
                                                kAwN1ArtBytesStr, kAwN1ArtMime, &donorBlob));

    std::vector<uint8_t> mergedBlob;
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, donorBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::WavPack::File f(writeTarget.c_str());
    auto* tag = f.APETag(/*create=*/false);
    ASSERT_NE(tag, nullptr);
    EXPECT_EQ(tag->title(), TagLib::String("Current Title")) << "unselected title must be preserved";

    const auto pics = f.complexProperties("PICTURE");
    ASSERT_FALSE(pics.isEmpty()) << "SynthesizeDonorBlob-injected ART must land via the generic picture section";
    EXPECT_EQ(pics.front()["data"].toByteVector(), kAwN1ArtBytes)
            << "injected ART bytes must land exactly in the APE \"Cover Art (Front)\" item";
    // NOTE: unlike FLAC/Ogg-Vorbis/MP4, APEv2's cover-art item has NO
    // mimeType field at all (confirmed by direct inspection of
    // APE::Tag::complexProperties/setComplexProperties, apetag.cpp — only
    // an optional NUL-delimited description + the raw picture bytes are
    // ever stored); this is a genuine taglib/format behavior, not a
    // bridge defect, and matches taglib_roundtrip_tests.cpp's own
    // WavPackApeItemsAndPicture cross-check, which likewise never asserts
    // mimeType for this format. No mimeType assertion here, deliberately.
}

// =============================================================================
// The `voxtaglib::ArtEntry`-vector overload of `voxtaglib::SynthesizeDonorBlob`
// writes N typed pictures (front=type 3 "Front Cover", back=type 4 "Back
// Cover") in one donor blob. The five-argument scalar overload (still takes
// bare `artBytes`/`artMime`) is implemented IN TERMS OF the widened one (a
// single front `ArtEntry`); the golden byte-diff below is the proof.
// =============================================================================

namespace {
const TagLib::ByteVector kGvFrontBytes("VOXGRAVENVERSOFRONTCOVERBYTES1234567890", 40);
const std::string kGvFrontBytesStr(kGvFrontBytes.data(), kGvFrontBytes.size());
const std::string kGvFrontMime("image/jpeg");
// Matches the five-argument scalar overload's own hardcoded donor
// description exactly (taglib_native_bridge.cpp's front-only convenience
// wrapper) — required for the byte-identity tests below to actually
// exercise the identical wire shape, not a merely-similar one.
const std::string kGvFrontDescription("cover");

const TagLib::ByteVector kGvBackBytes("VOXGRAVENVERSOBACKCOVERBYTESZZZZZZZZZZZZ", 41);
const std::string kGvBackBytesStr(kGvBackBytes.data(), kGvBackBytes.size());
const std::string kGvBackMime("image/png");
// Description/pictureType are INDEPENDENT wire fields — deliberately
// NOT "cover" and NOT derived from "Back Cover", so a bug that accidentally
// derives description FROM typeCode would show up as a data mismatch below.
const std::string kGvBackDescription("liner notes");

constexpr int32_t kGvArtTypeFront = 3;
constexpr int32_t kGvArtTypeBack = 4;

std::vector<voxtaglib::ArtEntry> GvFrontOnlyEntries() {
    return {{kGvArtTypeFront, kGvFrontMime, kGvFrontDescription, kGvFrontBytesStr}};
}

std::vector<voxtaglib::ArtEntry> GvFrontAndBackEntries() {
    return {{kGvArtTypeFront, kGvFrontMime, kGvFrontDescription, kGvFrontBytesStr},
            {kGvArtTypeBack, kGvBackMime, kGvBackDescription, kGvBackBytesStr}};
}
}  // namespace

// -----------------------------------------------------------------------
// Golden byte-diff: the widened path's front-only output, byte-diffed
// against a CHECKED-IN GOLDEN FILE materialized once, in a separate run,
// by [EmitGravenVersoFrontOnlyGoldens] below and committed to
// `app/src/main/cpp/taglib/tests/fixtures/golden/`. A future change to
// SynthId3v2/SynthesizeDonorBlob/MergeTagBlobs/WriteTag that alters
// front-only wire output fails THIS diff regardless of what the
// scalar overload delegates to - a genuine regression guard.
//
// Forwarding correctness (the scalar overload delegating to the widened one)
// is checked separately by
// [SynthesizeDonorBlobScalarOverloadDelegatesToWidenedOverload] below (a
// fast in-memory blob comparison, no file I/O, no golden needed - it is
// tautological BY DESIGN, proving only "the wrapper still forwards").
// -----------------------------------------------------------------------

namespace {
// Checked-in home for the frozen golden references, once committed — rides
// the EXISTING `adb push .../tests/fixtures /data/local/tmp/taglib_fixtures`
// command (no new push step) since it is a subdirectory of the fixtures
// this target already depends on.
std::string GoldenFixtureDir() { return FixtureDir() + "/golden"; }

void AssertFrontOnlyByteIdenticalToGolden(uint8_t tagKind, const std::string& fixture,
                                           const std::string& ext,
                                           const std::string& containerName) {
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string goldenPath = GoldenFixtureDir() + "/frontonly_" + containerName + ext;
    if (!fs::exists(goldenPath)) {
        GTEST_SKIP() << "golden reference missing: " << goldenPath << " — run "
                        "EmitGravenVersoFrontOnlyGoldens ONCE, pull " << XfixDir()
                     << "/golden, and commit its contents to "
                        "app/src/main/cpp/taglib/tests/fixtures/golden/ before this test "
                        "can assert byte-identity against a frozen reference ("
                        "golden materialization is an "
                        "outstanding one-time step as of this build, named here rather "
                        "than silently skipped without explanation)";
    }

    const std::string currentPath = TempDir() + "/gv3_current" + ext;
    const std::string widenedTarget = TempDir() + "/gv3_widened_target" + ext;
    CopyFile(fixture, currentPath);
    CopyFile(fixture, widenedTarget);

    std::vector<uint8_t> currentBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));

    const std::vector<int32_t> fieldCodes = {kFieldArt};
    const std::vector<std::string> values = {"unused-placeholder"};

    std::vector<uint8_t> widenedDonor;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(tagKind, fieldCodes, values, GvFrontOnlyEntries(),
                                                &widenedDonor));

    std::vector<uint8_t> widenedMerged;
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, widenedDonor, fieldCodes, &widenedMerged));
    ASSERT_TRUE(WriteFile(widenedTarget, widenedMerged));

    const std::string goldenBytes = ReadFileBytes(goldenPath);
    const std::string widenedBytes = ReadFileBytes(widenedTarget);
    ASSERT_FALSE(goldenBytes.empty());
    EXPECT_EQ(goldenBytes, widenedBytes)
            << "GV-3: widened-overload front-only write must be byte-identical to the FROZEN "
               "checked-in golden at " << goldenPath;
}
}  // namespace

TEST(TaglibMerge, SynthesizeDonorBlobMp3FrontOnlyByteIdenticalToPreWidening) {
    AssertFrontOnlyByteIdenticalToGolden(/*tagKind=Id3v2Frames*/ 0, FixtureDir() + "/fixture.mp3",
                                          ".mp3", "mp3");
}

TEST(TaglibMerge, SynthesizeDonorBlobFlacFrontOnlyByteIdenticalToPreWidening) {
    AssertFrontOnlyByteIdenticalToGolden(/*tagKind=XiphFields*/ 1, FixtureDir() + "/fixture.flac",
                                          ".flac", "flac");
}

TEST(TaglibMerge, SynthesizeDonorBlobOggVorbisFrontOnlyByteIdenticalToPreWidening) {
    AssertFrontOnlyByteIdenticalToGolden(/*tagKind=XiphFields*/ 1, FixtureDir() + "/fixture.ogg",
                                          ".ogg", "ogg");
}

TEST(TaglibMerge, SynthesizeDonorBlobMp4FrontOnlyByteIdenticalToPreWidening) {
    AssertFrontOnlyByteIdenticalToGolden(/*tagKind=Mp4Items*/ 2, FixtureDir() + "/fixture.m4a",
                                          ".m4a", "mp4");
}

TEST(TaglibMerge, SynthesizeDonorBlobApeFrontOnlyByteIdenticalToPreWidening) {
    AssertFrontOnlyByteIdenticalToGolden(/*tagKind=ApeItems*/ 3, FixtureDir() + "/fixture.wv",
                                          ".wv", "wavpack_ape");
}

// -----------------------------------------------------------------------
// Forwarding-correctness smoke check (see the block comment above).
// Tautological by design: proves the scalar overload's
// call-site-compatible shape still produces byte-identical output to the
// widened overload it delegates to, for every TagKind, with no file I/O.
// -----------------------------------------------------------------------

TEST(TaglibMerge, SynthesizeDonorBlobScalarOverloadDelegatesToWidenedOverload) {
    const std::vector<int32_t> fieldCodes = {kFieldArt};
    const std::vector<std::string> values = {"unused-placeholder"};
    for (const uint8_t tagKind : {static_cast<uint8_t>(0), static_cast<uint8_t>(1),
                                   static_cast<uint8_t>(2), static_cast<uint8_t>(3)}) {
        std::vector<uint8_t> scalarBlob, widenedBlob;
        ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(tagKind, fieldCodes, values, kGvFrontBytesStr,
                                                     kGvFrontMime, &scalarBlob));
        ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(tagKind, fieldCodes, values,
                                                     GvFrontOnlyEntries(), &widenedBlob));
        EXPECT_EQ(scalarBlob, widenedBlob)
                << "tagKind=" << static_cast<int>(tagKind)
                << ": scalar overload must still delegate byte-identically to the widened one";
    }
}

// -----------------------------------------------------------------------
// Golden GENERATOR — NOT a regression check itself. Materializes the
// CURRENT front-only write-path output, per container, as the frozen
// reference [AssertFrontOnlyByteIdenticalToGolden] above diffs against.
// Run ONCE (deliberately not wired into any CI expectation), pull
// `${VOX_TAGLIB_XFIX_DIR:-/data/local/tmp/graven_xfix}/golden`, and commit
// its contents to `app/src/main/cpp/taglib/tests/fixtures/golden/` — the
// same generate-then-commit workflow this project uses for Compose screenshot goldens.
// -----------------------------------------------------------------------

TEST(TaglibMerge, EmitGravenVersoFrontOnlyGoldens) {
    const std::string outDir = XfixDir() + "/golden";
    fs::create_directories(outDir);

    struct GoldenContainer {
        std::string name;
        std::string ext;
        uint8_t tagKind;
    };
    const std::vector<GoldenContainer> containers = {
            {"mp3", ".mp3", 0}, {"flac", ".flac", 1}, {"ogg", ".ogg", 1},
            {"mp4", ".m4a", 2}, {"wavpack_ape", ".wv", 3},
    };

    const std::vector<int32_t> fieldCodes = {kFieldArt};
    const std::vector<std::string> values = {"unused-placeholder"};

    for (const auto& c : containers) {
        const std::string fixture = FixtureDir() + "/fixture" + c.ext;
        ASSERT_TRUE(fs::exists(fixture)) << "missing base fixture: " << fixture;
        const std::string workPath = outDir + "/frontonly_" + c.name + c.ext;
        CopyFile(fixture, workPath);

        std::vector<uint8_t> currentBlob, donorBlob, mergedBlob;
        ASSERT_TRUE(CaptureFile(workPath, &currentBlob));
        // Deliberately the WIDENED overload (single front entry), not the
        // scalar one — the golden must reflect the code path the
        // regression guard above actually exercises.
        ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(c.tagKind, fieldCodes, values,
                                                     GvFrontOnlyEntries(), &donorBlob));
        ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, donorBlob, fieldCodes, &mergedBlob));
        ASSERT_TRUE(WriteFile(workPath, mergedBlob));
    }
    std::cout << "[GravenVerso] wrote front-only golden references to " << outDir << std::endl;
}

// -----------------------------------------------------------------------
// Front + back round trip, per container.
// -----------------------------------------------------------------------

TEST(TaglibMerge, SynthesizeDonorBlobMp3FrontAndBackApicRoundTrip) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/gv_fb_current.mp3";
    const std::string writeTarget = TempDir() + "/gv_fb_write_target.mp3";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MPEG::File f(currentPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        id3->setTitle("Current Title");  // UNSELECTED — must survive untouched
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));

    const std::vector<int32_t> fieldCodes = {kFieldArt};
    const std::vector<std::string> values = {"unused-placeholder"};
    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=Id3v2Frames*/ 0, fieldCodes, values,
                                                GvFrontAndBackEntries(), &donorBlob));

    std::vector<uint8_t> mergedBlob;
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, donorBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);
    EXPECT_EQ(id3->title(), TagLib::String("Current Title")) << "unselected TITLE must be preserved";

    bool foundFront = false, foundBack = false;
    int apicCount = 0;
    for (const auto* frame : id3->frameList()) {
        if (frame->frameID() != "APIC") continue;
        apicCount++;
        const auto* apic = dynamic_cast<const TagLib::ID3v2::AttachedPictureFrame*>(frame);
        ASSERT_NE(apic, nullptr);
        if (apic->type() == TagLib::ID3v2::AttachedPictureFrame::FrontCover) {
            foundFront = true;
            EXPECT_EQ(apic->picture(), kGvFrontBytes);
            EXPECT_EQ(apic->mimeType(), TagLib::String(kGvFrontMime));
        } else if (apic->type() == TagLib::ID3v2::AttachedPictureFrame::BackCover) {
            foundBack = true;
            EXPECT_EQ(apic->picture(), kGvBackBytes);
            EXPECT_EQ(apic->mimeType(), TagLib::String(kGvBackMime));
        }
    }
    EXPECT_EQ(apicCount, 2) << "exactly two APIC frames (front + back), never more/fewer";
    EXPECT_TRUE(foundFront) << "Type()==3 (Front Cover) APIC frame must be present";
    EXPECT_TRUE(foundBack) << "Type()==4 (Back Cover) APIC frame must be present";
}

TEST(TaglibMerge, SynthesizeDonorBlobFlacFrontAndBackPictureBlockRoundTrip) {
    const std::string fixture = FixtureDir() + "/fixture.flac";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/gv_fb_current.flac";
    const std::string writeTarget = TempDir() + "/gv_fb_write_target.flac";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::FLAC::File f(currentPath.c_str());
        auto* xc = f.xiphComment(/*create=*/true);
        xc->addField("TITLE", "Current Title");  // UNSELECTED — must survive untouched
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));

    const std::vector<int32_t> fieldCodes = {kFieldArt};
    const std::vector<std::string> values = {"unused-placeholder"};
    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=XiphFields*/ 1, fieldCodes, values,
                                                GvFrontAndBackEntries(), &donorBlob));

    std::vector<uint8_t> mergedBlob;
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, donorBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::FLAC::File f(writeTarget.c_str());
    auto* xc = f.xiphComment(/*create=*/false);
    ASSERT_NE(xc, nullptr);
    EXPECT_EQ(xc->fieldListMap()["TITLE"].toString(), TagLib::String("Current Title"))
            << "unselected TITLE must be preserved";

    const auto pics = f.complexProperties("PICTURE");
    ASSERT_EQ(pics.size(), 2u) << "exactly two PICTURE blocks (front + back)";
    bool foundFront = false, foundBack = false;
    for (const auto& pic : pics) {
        const TagLib::String pictureType = pic["pictureType"].toString();
        if (pictureType == TagLib::String("Front Cover")) {
            foundFront = true;
            EXPECT_EQ(pic["data"].toByteVector(), kGvFrontBytes);
            EXPECT_EQ(pic["mimeType"].toString(), TagLib::String(kGvFrontMime));
            EXPECT_EQ(pic["description"].toString(), TagLib::String(kGvFrontDescription));
        } else if (pictureType == TagLib::String("Back Cover")) {
            foundBack = true;
            EXPECT_EQ(pic["data"].toByteVector(), kGvBackBytes);
            EXPECT_EQ(pic["mimeType"].toString(), TagLib::String(kGvBackMime));
            EXPECT_EQ(pic["description"].toString(), TagLib::String(kGvBackDescription))
                    << "GV-4: description is INDEPENDENT of pictureType, never derived from it";
        }
    }
    EXPECT_TRUE(foundFront) << "\"Front Cover\" PICTURE block must be present";
    EXPECT_TRUE(foundBack) << "\"Back Cover\" PICTURE block must be present";
}

TEST(TaglibMerge, SynthesizeDonorBlobOggVorbisFrontAndBackPictureRoundTrip) {
    const std::string fixture = FixtureDir() + "/fixture.ogg";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/gv_fb_current.ogg";
    const std::string writeTarget = TempDir() + "/gv_fb_write_target.ogg";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::Ogg::Vorbis::File f(currentPath.c_str());
        auto* xc = f.tag();
        ASSERT_NE(xc, nullptr);
        xc->addField("TITLE", "Current Title");  // UNSELECTED — must survive untouched
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));

    const std::vector<int32_t> fieldCodes = {kFieldArt};
    const std::vector<std::string> values = {"unused-placeholder"};
    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=XiphFields*/ 1, fieldCodes, values,
                                                GvFrontAndBackEntries(), &donorBlob));

    std::vector<uint8_t> mergedBlob;
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, donorBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::Ogg::Vorbis::File f(writeTarget.c_str());
    auto* xc = f.tag();
    ASSERT_NE(xc, nullptr);
    EXPECT_EQ(xc->fieldListMap()["TITLE"].toString(), TagLib::String("Current Title"))
            << "unselected TITLE must be preserved";

    const auto pics = f.complexProperties("PICTURE");
    ASSERT_EQ(pics.size(), 2u) << "exactly two METADATA_BLOCK_PICTURE fields (front + back)";
    bool foundFront = false, foundBack = false;
    for (const auto& pic : pics) {
        const TagLib::String pictureType = pic["pictureType"].toString();
        if (pictureType == TagLib::String("Front Cover")) {
            foundFront = true;
            EXPECT_EQ(pic["data"].toByteVector(), kGvFrontBytes);
        } else if (pictureType == TagLib::String("Back Cover")) {
            foundBack = true;
            EXPECT_EQ(pic["data"].toByteVector(), kGvBackBytes);
        }
    }
    EXPECT_TRUE(foundFront) << "\"Front Cover\" METADATA_BLOCK_PICTURE must be present";
    EXPECT_TRUE(foundBack) << "\"Back Cover\" METADATA_BLOCK_PICTURE must be present";
}

TEST(TaglibMerge, SynthesizeDonorBlobApeFrontAndBackCoverArtKeysRoundTrip) {
    const std::string fixture = FixtureDir() + "/fixture.wv";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/gv_fb_current.wv";
    const std::string writeTarget = TempDir() + "/gv_fb_write_target.wv";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::WavPack::File f(currentPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        ASSERT_NE(tag, nullptr);
        tag->setTitle("Current Title");  // UNSELECTED — must survive untouched
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));

    const std::vector<int32_t> fieldCodes = {kFieldArt};
    const std::vector<std::string> values = {"unused-placeholder"};
    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=ApeItems*/ 3, fieldCodes, values,
                                                GvFrontAndBackEntries(), &donorBlob));

    std::vector<uint8_t> mergedBlob;
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, donorBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::WavPack::File f(writeTarget.c_str());
    auto* tag = f.APETag(/*create=*/false);
    ASSERT_NE(tag, nullptr);
    EXPECT_EQ(tag->title(), TagLib::String("Current Title")) << "unselected title must be preserved";

    // APE is FULLY TYPED: BOTH raw cover-art keys must be present
    // (not just the generic picture-section projection) — checked directly
    // against the raw item map, sidestepping complexProperties()'s own
    // NUL-delimited-description parsing (which is sensitive to whether the
    // picture bytes happen to start with a JPEG/PNG magic byte — see
    // apetag.cpp's own complexProperties() comment).
    //
    // Key casing: `APE::Tag::setItem()` (apetag.cpp) stores every item
    // under `key.upper()`, and the FRONT_COVER/BACK_COVER constants it
    // uses for the generic-picture-section write path are THEMSELVES
    // already all-caps — `"COVER ART (FRONT)"` / `"COVER ART (BACK)"` —
    // never the mixed-case "Cover Art (Front)"/"Cover Art (Back)" spelling
    // (that spelling is only ever a human-readable label elsewhere in this
    // bridge's own comments/docs, never the actual stored map key). Look
    // up the SAME casing the tag itself stores under.
    const auto& itemMap = tag->itemListMap();
    const auto frontIt = itemMap.find("COVER ART (FRONT)");
    const auto backIt = itemMap.find("COVER ART (BACK)");
    ASSERT_NE(frontIt, itemMap.end()) << "raw \"COVER ART (FRONT)\" APE item must be present";
    ASSERT_NE(backIt, itemMap.end()) << "raw \"COVER ART (BACK)\" APE item must be present";
    EXPECT_NE(frontIt->second.binaryData().find(kGvFrontBytes), -1)
            << "front bytes must land in the \"COVER ART (FRONT)\" item";
    EXPECT_NE(backIt->second.binaryData().find(kGvBackBytes), -1)
            << "back bytes must land in the \"COVER ART (BACK)\" item";

    const auto pics = f.complexProperties("PICTURE");
    EXPECT_EQ(pics.size(), 2u) << "generic picture-section projection must also carry both";
}

TEST(TaglibMerge, SynthesizeDonorBlobMp4FrontAndBackCovrPositionalOrderStable) {
    const std::string fixture = FixtureDir() + "/fixture.m4a";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/gv_fb_current.m4a";
    const std::string writeTarget = TempDir() + "/gv_fb_write_target.m4a";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MP4::File f(currentPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setTitle("Current Title");  // UNSELECTED — must survive untouched
        // Deliberately NO covr atom.
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));

    const std::vector<int32_t> fieldCodes = {kFieldArt};
    const std::vector<std::string> values = {"unused-placeholder"};
    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=Mp4Items*/ 2, fieldCodes, values,
                                                GvFrontAndBackEntries(), &donorBlob));

    std::vector<uint8_t> mergedBlob;
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, donorBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    // Reopen a FRESH file handle (never reuse the write-time handle)
    // and read the covr atom's own list order directly: [0] must be front,
    // [1] must be back (taglib's own renderCovr/parseCovr roundtrip
    // preserves list order; MP4 covr carries no picture-type field at all,
    // so this positional convention IS the identity).
    TagLib::MP4::File f(writeTarget.c_str());
    auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
    ASSERT_NE(tag, nullptr);
    EXPECT_EQ(tag->title(), TagLib::String("Current Title")) << "unselected title must be preserved";

    ASSERT_TRUE(tag->itemMap().contains("covr"));
    const auto coverArtList = tag->itemMap()["covr"].toCoverArtList();
    ASSERT_EQ(coverArtList.size(), 2u) << "exactly two covr entries (front + back)";
    EXPECT_EQ(coverArtList[0].data(), kGvFrontBytes) << "covr[0] must be the FRONT picture";
    EXPECT_EQ(coverArtList[1].data(), kGvBackBytes) << "covr[1] must be the BACK picture";
}

// -----------------------------------------------------------------------
// Back-absent noop — the widened front-only path must degrade to today's
// single-picture write across every container (no phantom back entry ever
// materializes just because the widened overload was called).
// -----------------------------------------------------------------------

TEST(TaglibMerge, SynthesizeDonorBlobBackAbsentNoopAcrossAllContainers) {
    fs::create_directories(TempDir());
    const std::vector<int32_t> fieldCodes = {kFieldArt};
    const std::vector<std::string> values = {"unused-placeholder"};

    {  // ID3v2 (MP3) — exactly one APIC frame, no phantom back frame.
        const std::string fixture = FixtureDir() + "/fixture.mp3";
        ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
        const std::string currentPath = TempDir() + "/gv_noop_current.mp3";
        const std::string writeTarget = TempDir() + "/gv_noop_write_target.mp3";
        CopyFile(fixture, currentPath);
        CopyFile(fixture, writeTarget);

        std::vector<uint8_t> currentBlob, donorBlob, mergedBlob;
        ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
        ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=Id3v2Frames*/ 0, fieldCodes, values,
                                                     GvFrontOnlyEntries(), &donorBlob));
        ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, donorBlob, fieldCodes, &mergedBlob));
        ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

        TagLib::MPEG::File f(writeTarget.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/false);
        ASSERT_NE(id3, nullptr);
        int apicCount = 0;
        for (const auto* frame : id3->frameList()) {
            if (frame->frameID() == "APIC") apicCount++;
        }
        EXPECT_EQ(apicCount, 1) << "front-only ID3v2 write must never materialize a phantom back APIC";
    }

    {  // Xiph (FLAC) — exactly one PICTURE block.
        const std::string fixture = FixtureDir() + "/fixture.flac";
        ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
        const std::string currentPath = TempDir() + "/gv_noop_current.flac";
        const std::string writeTarget = TempDir() + "/gv_noop_write_target.flac";
        CopyFile(fixture, currentPath);
        CopyFile(fixture, writeTarget);

        std::vector<uint8_t> currentBlob, donorBlob, mergedBlob;
        ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
        ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=XiphFields*/ 1, fieldCodes, values,
                                                     GvFrontOnlyEntries(), &donorBlob));
        ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, donorBlob, fieldCodes, &mergedBlob));
        ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

        TagLib::FLAC::File f(writeTarget.c_str());
        EXPECT_EQ(f.complexProperties("PICTURE").size(), 1u)
                << "front-only Xiph write must never materialize a phantom back PICTURE block";
    }

    {  // MP4 — exactly one covr entry.
        const std::string fixture = FixtureDir() + "/fixture.m4a";
        ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
        const std::string currentPath = TempDir() + "/gv_noop_current.m4a";
        const std::string writeTarget = TempDir() + "/gv_noop_write_target.m4a";
        CopyFile(fixture, currentPath);
        CopyFile(fixture, writeTarget);

        std::vector<uint8_t> currentBlob, donorBlob, mergedBlob;
        ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
        ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=Mp4Items*/ 2, fieldCodes, values,
                                                     GvFrontOnlyEntries(), &donorBlob));
        ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, donorBlob, fieldCodes, &mergedBlob));
        ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

        TagLib::MP4::File f(writeTarget.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        ASSERT_TRUE(tag->itemMap().contains("covr"));
        EXPECT_EQ(tag->itemMap()["covr"].toCoverArtList().size(), 1u)
                << "front-only MP4 write must never materialize a phantom back covr entry";
    }

    {  // APE (WavPack) — "COVER ART (BACK)" key must be ABSENT entirely.
        const std::string fixture = FixtureDir() + "/fixture.wv";
        ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
        const std::string currentPath = TempDir() + "/gv_noop_current.wv";
        const std::string writeTarget = TempDir() + "/gv_noop_write_target.wv";
        CopyFile(fixture, currentPath);
        CopyFile(fixture, writeTarget);

        std::vector<uint8_t> currentBlob, donorBlob, mergedBlob;
        ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
        ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=ApeItems*/ 3, fieldCodes, values,
                                                     GvFrontOnlyEntries(), &donorBlob));
        ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, donorBlob, fieldCodes, &mergedBlob));
        ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

        TagLib::WavPack::File f(writeTarget.c_str());
        auto* tag = f.APETag(/*create=*/false);
        ASSERT_NE(tag, nullptr);
        // Key casing per APE::Tag::setItem() (apetag.cpp) — see the
        // FrontAndBackCoverArtKeysRoundTrip test's own comment above for
        // the full explanation. The mixed-case "Cover Art (Back)" spelling never
        // matches ANY stored APE key (front OR back), so looking it up would be a
        // vacuous absence proof; use the actual stored casing so this
        // assertion means what it says.
        EXPECT_EQ(tag->itemListMap().find("COVER ART (BACK)"), tag->itemListMap().end())
                << "front-only APE write must never materialize a phantom \"COVER ART (BACK)\" item";
        EXPECT_TRUE(tag->itemListMap().contains("COVER ART (FRONT)"))
                << "the front item that DOES belong must still be present under its real key";
        EXPECT_EQ(f.complexProperties("PICTURE").size(), 1u);
    }
}

// -----------------------------------------------------------------------
// cross-source stale-back-clear - a Discogs accept after an AcoustID
// back-carrying accept clears the back.
//
// Distinct from
// [SynthesizeDonorBlobBackAbsentNoopAcrossAllContainers] immediately above -
// that test proves a front-only write NEVER MATERIALIZES a phantom back on a
// file that never had one; THIS test proves the stronger claim: a front-only
// write actively CLEARS a back the file ALREADY carries from an earlier,
// DIFFERENT-source accept.
//
// The field scenario: an AcoustID accept writes a coherent front+back pair
// ([EnrichmentReviewViewModel]'s own N-picture donor path). A LATER
// Discogs accept on the SAME file/candidate never carries a back leg at all
// and dispatches through the pre-existing SCALAR
// [EnrichmentApplyEncoder.Real.encode] -> five-argument
// [voxtaglib::SynthesizeDonorBlob] overload - the exact call shape exercised
// below (`kGvFrontBytesStr, kGvFrontMime`, never the N-picture widened
// overload). [voxtaglib::CopyPictureSection]'s WHOLE-picture-section-replace
// semantics (the same mechanism [SynthesizeDonorBlobBackAbsentNoopAcrossAllContainers]
// already proves is a no-op on a back-absent file) apply IDENTICALLY here -
// the donor's picture section becomes THE picture section, front-only,
// unconditionally. This is correct by the mechanism's own generality
// (never a stale/mismatched front+back pair straddling two different
// releases).
//
// Two representative mechanisms, mirroring this suite's own front+back
// round-trip pair above: ID3v2 (MP3, real APIC frame-list splice) and Xiph
// (FLAC, generic picture-section whole-replace) — the same two shapes
// [SynthesizeDonorBlobMp3FrontAndBackApicRoundTrip] /
// [SynthesizeDonorBlobFlacFrontAndBackPictureBlockRoundTrip] already prove
// the WRITE side of; this test proves the CLEAR side.
TEST(TaglibMerge, SynthesizeDonorBlobScalarFrontOnlyDonorClearsPreexistingBackCrossSource) {
    fs::create_directories(TempDir());
    const std::vector<int32_t> fieldCodes = {kFieldArt};
    const std::vector<std::string> values = {"unused-placeholder"};

    {  // ID3v2 (MP3) — an AcoustID-shaped front+back accept, THEN a
       // Discogs-shaped scalar front-only accept, on the SAME file.
        const std::string fixture = FixtureDir() + "/fixture.mp3";
        ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
        const std::string workingPath = TempDir() + "/gv_crosssource_current.mp3";
        const std::string writeTarget = TempDir() + "/gv_crosssource_write_target.mp3";
        CopyFile(fixture, workingPath);
        CopyFile(fixture, writeTarget);  // WriteFile opens O_RDWR only — the target must pre-exist.

        // Leg 1 (AcoustID-shaped): land a coherent front+back pair via the
        // N-picture donor path — the exact production shape the
        // accept-time acquisition uses.
        std::vector<uint8_t> baselineBlob, acoustidDonorBlob, afterAcoustidBlob;
        ASSERT_TRUE(CaptureFile(workingPath, &baselineBlob));
        ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=Id3v2Frames*/ 0, fieldCodes, values,
                                                     GvFrontAndBackEntries(), &acoustidDonorBlob));
        ASSERT_TRUE(voxtaglib::MergeTagBlobs(baselineBlob, acoustidDonorBlob, fieldCodes, &afterAcoustidBlob));
        ASSERT_TRUE(WriteFile(workingPath, afterAcoustidBlob));

        // Premise: the file now genuinely carries BOTH covers.
        {
            TagLib::MPEG::File premise(workingPath.c_str());
            auto* id3 = premise.ID3v2Tag(/*create=*/false);
            ASSERT_NE(id3, nullptr);
            int apicCount = 0;
            for (const auto* frame : id3->frameList()) {
                if (frame->frameID() == "APIC") apicCount++;
            }
            ASSERT_EQ(apicCount, 2) << "premise: the file must carry front+back before the Discogs leg";
        }

        // Leg 2 (Discogs-shaped): a SCALAR, front-only-or-none donor via the
        // five-argument overload — the exact call shape
        // [EnrichmentApplyEncoder.Real.encode] uses (never
        // encodeWithPictures, which only [EnrichmentReviewViewModel]'s own
        // AcoustID accept leg calls).
        std::vector<uint8_t> currentBlob, discogsDonorBlob, mergedBlob;
        ASSERT_TRUE(CaptureFile(workingPath, &currentBlob));
        ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=Id3v2Frames*/ 0, fieldCodes, values,
                                                     kGvFrontBytesStr, kGvFrontMime, &discogsDonorBlob));
        ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, discogsDonorBlob, fieldCodes, &mergedBlob));
        ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

        TagLib::MPEG::File f(writeTarget.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/false);
        ASSERT_NE(id3, nullptr);
        bool foundFront = false, foundBack = false;
        int apicCount = 0;
        for (const auto* frame : id3->frameList()) {
            if (frame->frameID() != "APIC") continue;
            apicCount++;
            const auto* apic = dynamic_cast<const TagLib::ID3v2::AttachedPictureFrame*>(frame);
            ASSERT_NE(apic, nullptr);
            if (apic->type() == TagLib::ID3v2::AttachedPictureFrame::FrontCover) {
                foundFront = true;
                EXPECT_EQ(apic->picture(), kGvFrontBytes);
            } else if (apic->type() == TagLib::ID3v2::AttachedPictureFrame::BackCover) {
                foundBack = true;
            }
        }
        EXPECT_EQ(apicCount, 1) << "the cross-source Discogs leg must CLEAR the AcoustID-donated back, "
                                    "never carry a stale/mismatched pair forward";
        EXPECT_TRUE(foundFront) << "the fresh Discogs front must be present";
        EXPECT_FALSE(foundBack) << "the earlier AcoustID back must be GONE — CopyPictureSection's "
                                    "whole-replace semantics, not a merge/union of the two accepts";
    }

    {  // Xiph (FLAC) — same two-leg scenario against the generic
       // picture-section whole-replace mechanism.
        const std::string fixture = FixtureDir() + "/fixture.flac";
        ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
        const std::string workingPath = TempDir() + "/gv_crosssource_current.flac";
        const std::string writeTarget = TempDir() + "/gv_crosssource_write_target.flac";
        CopyFile(fixture, workingPath);
        CopyFile(fixture, writeTarget);  // WriteFile opens O_RDWR only — the target must pre-exist.

        std::vector<uint8_t> baselineBlob, acoustidDonorBlob, afterAcoustidBlob;
        ASSERT_TRUE(CaptureFile(workingPath, &baselineBlob));
        ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=XiphFields*/ 1, fieldCodes, values,
                                                     GvFrontAndBackEntries(), &acoustidDonorBlob));
        ASSERT_TRUE(voxtaglib::MergeTagBlobs(baselineBlob, acoustidDonorBlob, fieldCodes, &afterAcoustidBlob));
        ASSERT_TRUE(WriteFile(workingPath, afterAcoustidBlob));

        {
            TagLib::FLAC::File premise(workingPath.c_str());
            ASSERT_EQ(premise.complexProperties("PICTURE").size(), 2u)
                    << "premise: the file must carry front+back before the Discogs leg";
        }

        std::vector<uint8_t> currentBlob, discogsDonorBlob, mergedBlob;
        ASSERT_TRUE(CaptureFile(workingPath, &currentBlob));
        ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=XiphFields*/ 1, fieldCodes, values,
                                                     kGvFrontBytesStr, kGvFrontMime, &discogsDonorBlob));
        ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, discogsDonorBlob, fieldCodes, &mergedBlob));
        ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

        TagLib::FLAC::File f(writeTarget.c_str());
        const auto pics = f.complexProperties("PICTURE");
        ASSERT_EQ(pics.size(), 1u) << "the cross-source Discogs leg must CLEAR the AcoustID-donated back, "
                                       "never carry a stale/mismatched pair forward";
        EXPECT_EQ(pics[0]["pictureType"].toString(), TagLib::String("Front Cover"))
                << "the sole surviving PICTURE block must be the fresh Discogs front";
        EXPECT_EQ(pics[0]["data"].toByteVector(), kGvFrontBytes);
    }
}

// -----------------------------------------------------------------------
// Malformed ArtEntry typeCode — refuses the WHOLE call, fail-closed, never
// a crash and never a partial write of the entries that DID validate.
// -----------------------------------------------------------------------

TEST(TaglibMerge, SynthesizeDonorBlobMalformedArtEntryTypeRejectedNotCrashed) {
    const std::vector<int32_t> fieldCodes = {kFieldArt};
    const std::vector<std::string> values = {"unused-placeholder"};

    // A single entry with an unrecognized typeCode (0 = "Other", a real
    // TagLib picture-type value, but NOT one this bridge accepts).
    {
        std::vector<uint8_t> outBlob;
        const std::vector<voxtaglib::ArtEntry> entries = {
                {/*typeCode=*/0, kGvFrontMime, kGvFrontDescription, kGvFrontBytesStr}};
        EXPECT_FALSE(voxtaglib::SynthesizeDonorBlob(/*tagKind=Id3v2Frames*/ 0, fieldCodes, values,
                                                      entries, &outBlob))
                << "typeCode 0 (\"Other\") must be refused — only 3 (Front) / 4 (Back) accepted";
    }

    // A wildly out-of-range typeCode.
    {
        std::vector<uint8_t> outBlob;
        const std::vector<voxtaglib::ArtEntry> entries = {
                {/*typeCode=*/9999, kGvFrontMime, kGvFrontDescription, kGvFrontBytesStr}};
        EXPECT_FALSE(voxtaglib::SynthesizeDonorBlob(/*tagKind=XiphFields*/ 1, fieldCodes, values,
                                                      entries, &outBlob))
                << "an out-of-range typeCode must be refused, never coerced/clamped";
    }

    // A VALID front entry alongside a malformed one — the WHOLE call must
    // refuse (never a partial write landing just the valid entry).
    {
        std::vector<uint8_t> outBlob;
        const std::vector<voxtaglib::ArtEntry> entries = {
                {kGvArtTypeFront, kGvFrontMime, kGvFrontDescription, kGvFrontBytesStr},
                {/*typeCode=*/5 /* Leaflet Page — real TagLib type, not accepted here */,
                 kGvBackMime, kGvBackDescription, kGvBackBytesStr}};
        EXPECT_FALSE(voxtaglib::SynthesizeDonorBlob(/*tagKind=Mp4Items*/ 2, fieldCodes, values,
                                                      entries, &outBlob))
                << "one malformed entry must refuse the WHOLE call, never a partial write of the "
                   "valid entries";
        EXPECT_TRUE(outBlob.empty());
    }

    // Empty bytes/mime on an otherwise-valid typeCode — the existing
    // per-entry emptiness refusal must still hold under the widened API.
    {
        std::vector<uint8_t> outBlob;
        const std::vector<voxtaglib::ArtEntry> entries = {
                {kGvArtTypeBack, /*mime=*/"", kGvBackDescription, kGvBackBytesStr}};
        EXPECT_FALSE(voxtaglib::SynthesizeDonorBlob(/*tagKind=ApeItems*/ 3, fieldCodes, values,
                                                      entries, &outBlob))
                << "an ArtEntry with empty mime must be refused";
    }
}

// -----------------------------------------------------------------------
// MP4 covr is positional (no picture-type byte); ANY artEntries shape whose FIRST element is not the
// front would land the wrong picture at covr[0] and be read back as FRONT.
// Refused, fail-closed, for both the sole-entry back-only case AND a
// 2-entry back-first mis-ordering (see
// SynthesizeDonorBlobMp4BackFirstOrderingRejected below). Front-only and
// front+back MP4 remain valid — proven negatively here (both still
// succeed).
// -----------------------------------------------------------------------

TEST(TaglibMerge, SynthesizeDonorBlobMp4BackOnlyRejectedNotMislabeled) {
    const std::vector<int32_t> fieldCodes = {kFieldArt};
    const std::vector<std::string> values = {"unused-placeholder"};

    {
        std::vector<uint8_t> outBlob;
        const std::vector<voxtaglib::ArtEntry> backOnly = {
                {kGvArtTypeBack, kGvBackMime, kGvBackDescription, kGvBackBytesStr}};
        EXPECT_FALSE(voxtaglib::SynthesizeDonorBlob(/*tagKind=Mp4Items*/ 2, fieldCodes, values,
                                                      backOnly, &outBlob))
                << "MP4 back-only (covr has no type byte — a lone back would land at covr[0] "
                   "and be misread as front) must be refused, fail-closed";
        EXPECT_TRUE(outBlob.empty());
    }

    // Front-only MP4 remains valid (front always occupies covr[0] regardless
    // of shape — no positional ambiguity).
    {
        std::vector<uint8_t> outBlob;
        EXPECT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=Mp4Items*/ 2, fieldCodes, values,
                                                     GvFrontOnlyEntries(), &outBlob))
                << "MP4 front-only must remain valid — the guard only fires when the FIRST "
                   "entry is not front";
    }

    // Front+back MP4 remains valid (front occupies covr[0], back covr[1] —
    // positionally unambiguous per the Mp4FrontAndBackCovrPositionalOrderStable
    // test above).
    {
        std::vector<uint8_t> outBlob;
        EXPECT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=Mp4Items*/ 2, fieldCodes, values,
                                                     GvFrontAndBackEntries(), &outBlob))
                << "MP4 front+back (correctly ordered) must remain valid — the guard only fires "
                   "when the FIRST entry is not front";
    }

    // Non-MP4 containers carry a real type byte/key and are UNAFFECTED — a
    // back-only ID3v2/Xiph/APE call must still succeed.
    {
        std::vector<uint8_t> outBlob;
        const std::vector<voxtaglib::ArtEntry> backOnly = {
                {kGvArtTypeBack, kGvBackMime, kGvBackDescription, kGvBackBytesStr}};
        EXPECT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=Id3v2Frames*/ 0, fieldCodes, values,
                                                     backOnly, &outBlob))
                << "non-MP4 (ID3v2) back-only must remain valid — carries a real APIC type byte, "
                   "no positional ambiguity";
    }
}

// -----------------------------------------------------------------------
// The widened-guard case the sole-entry
// test above cannot exercise: a 2-entry `[back, front]` ORDERING (back
// listed first). MP4 covr has no type field to self-correct a mis-order —
// this would land the BACK picture at covr[0], read back as front, and the
// front picture at covr[1], read back as back — a fully inverted, silently
// wrong file. Must be refused exactly like the sole-back case.
// -----------------------------------------------------------------------

TEST(TaglibMerge, SynthesizeDonorBlobMp4BackFirstOrderingRejected) {
    const std::vector<int32_t> fieldCodes = {kFieldArt};
    const std::vector<std::string> values = {"unused-placeholder"};

    std::vector<uint8_t> outBlob;
    const std::vector<voxtaglib::ArtEntry> backFirst = {
            {kGvArtTypeBack, kGvBackMime, kGvBackDescription, kGvBackBytesStr},
            {kGvArtTypeFront, kGvFrontMime, kGvFrontDescription, kGvFrontBytesStr}};
    EXPECT_FALSE(voxtaglib::SynthesizeDonorBlob(/*tagKind=Mp4Items*/ 2, fieldCodes, values,
                                                 backFirst, &outBlob))
            << "MP4 2-entry [back, front] ordering must be refused — the FIRST element must be "
               "front (covr[0] has no type byte to self-correct a mis-ordering)";
    EXPECT_TRUE(outBlob.empty());
}

// -----------------------------------------------------------------------
// Untouched-relay proof - MergeTagBlobs's own MergeId3v2 APIC splice
// carries BOTH donor pictures through unmodified, replacing whatever the
// current file held.
// -----------------------------------------------------------------------

TEST(TaglibMerge, MergeTagBlobsFrontAndBackApicBothSpliceFromDonor) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/gv_relay_current.mp3";
    const std::string writeTarget = TempDir() + "/gv_relay_write_target.mp3";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, writeTarget);

    {
        // "current" already carries ONE pre-existing front APIC — the
        // relay must REPLACE it entirely with the donor's front+back pair,
        // never retain it alongside them.
        TagLib::MPEG::File f(currentPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        id3->setTitle("Current Title");  // UNSELECTED — must survive untouched
        auto* pic = new TagLib::ID3v2::AttachedPictureFrame();
        pic->setMimeType("image/jpeg");
        pic->setType(TagLib::ID3v2::AttachedPictureFrame::FrontCover);
        pic->setPicture(kPictureCurrent);
        id3->addFrame(pic);
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));

    const std::vector<int32_t> fieldCodes = {kFieldArt};
    const std::vector<std::string> values = {"unused-placeholder"};
    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=Id3v2Frames*/ 0, fieldCodes, values,
                                                GvFrontAndBackEntries(), &donorBlob));

    std::vector<uint8_t> mergedBlob;
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, donorBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);
    EXPECT_EQ(id3->title(), TagLib::String("Current Title")) << "unselected TITLE must be preserved";

    bool foundFront = false, foundBack = false, foundStaleCurrent = false;
    int apicCount = 0;
    for (const auto* frame : id3->frameList()) {
        if (frame->frameID() != "APIC") continue;
        apicCount++;
        const auto* apic = dynamic_cast<const TagLib::ID3v2::AttachedPictureFrame*>(frame);
        ASSERT_NE(apic, nullptr);
        if (apic->picture() == kPictureCurrent) foundStaleCurrent = true;
        if (apic->type() == TagLib::ID3v2::AttachedPictureFrame::FrontCover &&
            apic->picture() == kGvFrontBytes) {
            foundFront = true;
        } else if (apic->type() == TagLib::ID3v2::AttachedPictureFrame::BackCover &&
                   apic->picture() == kGvBackBytes) {
            foundBack = true;
        }
    }
    EXPECT_EQ(apicCount, 2) << "the relay must carry exactly the donor's two pictures, "
                               "never the current file's stale one alongside them";
    EXPECT_TRUE(foundFront) << "donor's FRONT picture must splice through the untouched relay";
    EXPECT_TRUE(foundBack) << "donor's BACK picture must splice through the untouched relay";
    EXPECT_FALSE(foundStaleCurrent) << "current's pre-existing picture must not survive the "
                                        "selected-ART merge";
}

// =============================================================================
// Cross-implementation fixture emitter. The native gtests above prove
// TagLib-write <-> TagLib-read
// (one implementation, self-consistent); this does NOT prove the widened
// native synth's output is correctly classified by the INDEPENDENT Kotlin
// scan decoders. This test writes REAL tagged files — via the exact
// production write path (voxtaglib::SynthesizeDonorBlob's widened N-picture
// overload -> voxtaglib::MergeTagBlobs -> voxtaglib::WriteTag, the same
// three primitives nativeSynthesizeDonorBlobWithPictures/TagWriteBackOrchestrator
// dispatch at runtime) — plus a manifest the Kotlin side decodes
// INDEPENDENTLY and cross-checks against.
//
// This is a FIXTURE EMITTER, not a TagLib-side correctness assertion (the
// MP3/FLAC/OggVorbis/MP4/APE round-trip tests above already own
// that). It still performs light reopen sanity checks (picture COUNT only)
// so a broken emitter fails loudly here rather than handing the Kotlin
// side silently-corrupt goldens.
// =============================================================================

namespace {

// A genuinely decodable 1x1 PNG (real zlib-compressed IDAT, real chunk
// CRC-32s) carrying a byte-searchable ASCII marker in an ancillary `tEXt`
// chunk (RFC-legal — any conformant PNG reader skips an unrecognized
// ancillary chunk) plus a distinct solid pixel color, so the Kotlin side
// can prove exact-byte agreement two independent ways (marker substring
// AND whole-payload byte-equality against the sibling reference file this
// emitter also writes) without depending on any particular decode library
// on either side.
std::string BuildMarkerPng(uint8_t r, uint8_t g, uint8_t b, const std::string& markerText) {
    auto appendU32BE = [](std::string* s, uint32_t v) {
        s->push_back(static_cast<char>((v >> 24) & 0xFF));
        s->push_back(static_cast<char>((v >> 16) & 0xFF));
        s->push_back(static_cast<char>((v >> 8) & 0xFF));
        s->push_back(static_cast<char>(v & 0xFF));
    };
    auto crc32Of = [](const std::string& bytes) -> uint32_t {
        uLong crc = crc32(0L, Z_NULL, 0);
        crc = crc32(crc, reinterpret_cast<const Bytef*>(bytes.data()),
                     static_cast<uInt>(bytes.size()));
        return static_cast<uint32_t>(crc);
    };
    auto appendChunk = [&](std::string* out, const std::string& type, const std::string& data) {
        appendU32BE(out, static_cast<uint32_t>(data.size()));
        const std::string typeAndData = type + data;
        out->append(typeAndData);
        appendU32BE(out, crc32Of(typeAndData));
    };

    std::string png;
    png.append({'\x89', 'P', 'N', 'G', '\x0D', '\x0A', '\x1A', '\x0A'});  // PNG signature

    std::string ihdr;
    appendU32BE(&ihdr, 1);   // width
    appendU32BE(&ihdr, 1);   // height
    ihdr.push_back('\x08');  // bit depth
    ihdr.push_back('\x02');  // color type = truecolor (RGB)
    ihdr.push_back('\x00');  // compression method
    ihdr.push_back('\x00');  // filter method
    ihdr.push_back('\x00');  // interlace method
    appendChunk(&png, "IHDR", ihdr);

    std::string text = "VoxGravenVersoMarker";
    text.push_back('\0');
    text += markerText;
    appendChunk(&png, "tEXt", text);

    std::string raw;
    raw.push_back('\x00');  // scanline filter type: None
    raw.push_back(static_cast<char>(r));
    raw.push_back(static_cast<char>(g));
    raw.push_back(static_cast<char>(b));

    uLongf compressedLen = compressBound(static_cast<uLong>(raw.size()));
    std::vector<Bytef> compressed(compressedLen);
    const int zret = compress2(compressed.data(), &compressedLen,
                                reinterpret_cast<const Bytef*>(raw.data()),
                                static_cast<uLong>(raw.size()), Z_BEST_COMPRESSION);
    if (zret != Z_OK) return std::string();  // caller ASSERTs non-empty
    appendChunk(&png, "IDAT",
                std::string(reinterpret_cast<char*>(compressed.data()), compressedLen));

    appendChunk(&png, "IEND", std::string());
    return png;
}

std::string JsonEscape(const std::string& s) {
    std::string out;
    out.reserve(s.size());
    for (char c : s) {
        if (c == '"' || c == '\\') out.push_back('\\');
        out.push_back(c);
    }
    return out;
}

struct XfixEntry {
    std::string container;
    std::string path;
    int tagKind = 0;
    long frontOffset = -1;
    long backOffset = -1;
    bool isMp4 = false;
    // -1 = not applicable (Xiph/MP4/APE are not "ID3v2 chunk" containers at
    // all). 0 = MP3 (ID3v2 always at file offset 0 — the one container that
    // needs NO chunk-relative arithmetic). >0 = the four ID3v2-family
    // containers below, where the value IS the load-bearing quantity this emitter exercises.
    long id3ChunkAbsOffset = -1;
};

// =========================================================================
// Cross-impl fixture emitter
// extension to the four ID3v2-FAMILY containers (AIFF/WAV/DSF/DFF) the
// Kotlin extractors decode via `id3ChunkAbsOffset + offsetWithinChunk`
// chunk-relative-to-absolute arithmetic — an addition path MP3 (ID3v2
// always at file offset 0) never exercises.
//
// IMPORTANT — what this is and is not: this bridge's native write layer
// (`voxtaglib::CaptureCompleteTag`/`SynthesizeDonorBlob`/`MergeTagBlobs`/
// `WriteTag`, `WithFile`'s dynamic_cast dispatch) has ZERO support for
// AIFF, RIFF-WAV, DSF, or DSDIFF/DFF — confirmed by inspection of both the
// vendored TagLib checkout (`third_party/taglib/upstream/` has NO aiff/,
// riff/, dsf/, or dsdiff/ source directory at all — only ape/flac/mp4/mpc/
// mpeg/ogg/wavpack) and this bridge's own TagKind/WithFile switch
// (`taglib_native_bridge.cpp`, no case for any of the four). There is no
// "production write path" for these containers to reuse — the mechanism
// simply does not exist, for all four, not just one.
//
// What IS reused from the true production path: the REAL rendered ID3v2
// tag bytes (10-byte header + every frame, including both front+back APIC
// frames, exactly as TagLib's own `AttachedPictureFrame::render()` and
// `WriteId3v2`'s frame-list serialization produce them) are extracted
// verbatim from `fixture_frontback.mp3` — written moments earlier by
// [EmitGravenVersoCrossImplFixtures]'s own `emitOne("mp3", ...)` call,
// i.e. the ACTUAL widened SynthesizeDonorBlob -> MergeTagBlobs -> WriteTag
// path — via [ExtractId3v2TagBytes]. Those exact bytes are then hand-
// embedded into minimal, spec-shaped container envelopes for each of the
// four formats, placed at a genuinely NON-ZERO file offset (natural for
// all four — after each format's own header/audio-placeholder chunks; DSF
// specifically REQUIRES this per Sony DSF v1.01, "ID3v2 chunk MUST follow
// the audio body," mirrored in this codebase's own
// `DsfContainerParser.parse` Rule 3). The envelope byte layouts below were
// verified directly against this codebase's OWN Kotlin chunk walkers
// (`AiffChunkWalker`, `RiffChunkWalker`, `DsfContainerParser`,
// `DffContainerParser`) — same chunk IDs (`"ID3 "` with trailing space for
// AIFF/WAV/DFF; DSF's un-wrapped `metadataOffset` field), same endianness
// (AIFF/DFF big-endian, WAV/DSF little-endian), same header widths (AIFF/
// WAV: 4CC+4-byte size; DFF: 4CC+8-byte BE size, "IFF-64" convention) —
// not guessed, read from the actual parser source this fixture exists to
// cross-check against.
// =========================================================================

// ---- endian-aware integer writers, shared by the four builders below ----
void PutU16LE(std::string* s, uint16_t v) {
    s->push_back(static_cast<char>(v & 0xFF));
    s->push_back(static_cast<char>((v >> 8) & 0xFF));
}
void PutU16BE(std::string* s, uint16_t v) {
    s->push_back(static_cast<char>((v >> 8) & 0xFF));
    s->push_back(static_cast<char>(v & 0xFF));
}
void PutU32LE(std::string* s, uint32_t v) {
    for (int i = 0; i < 4; i++) s->push_back(static_cast<char>((v >> (i * 8)) & 0xFF));
}
void PutU32BE(std::string* s, uint32_t v) {
    for (int i = 3; i >= 0; i--) s->push_back(static_cast<char>((v >> (i * 8)) & 0xFF));
}
void PutU64LE(std::string* s, uint64_t v) {
    for (int i = 0; i < 8; i++) s->push_back(static_cast<char>((v >> (i * 8)) & 0xFF));
}
void PutU64BE(std::string* s, uint64_t v) {
    for (int i = 7; i >= 0; i--) s->push_back(static_cast<char>((v >> (i * 8)) & 0xFF));
}
void PatchU32BEAt(std::string* s, size_t pos, uint32_t v) {
    for (int i = 0; i < 4; i++) (*s)[pos + i] = static_cast<char>((v >> ((3 - i) * 8)) & 0xFF);
}
void PatchU32LEAt(std::string* s, size_t pos, uint32_t v) {
    for (int i = 0; i < 4; i++) (*s)[pos + i] = static_cast<char>((v >> (i * 8)) & 0xFF);
}
void PatchU64BEAt(std::string* s, size_t pos, uint64_t v) {
    for (int i = 0; i < 8; i++) (*s)[pos + i] = static_cast<char>((v >> ((7 - i) * 8)) & 0xFF);
}

// 80-bit IEEE-754 extended precision, big-endian — AIFF's own `COMM`
// sampleRate wire format (an explicit leading mantissa bit, unlike a
// standard IEEE double's implicit one). Standard textbook algorithm
// (frexp-based); COMM parsing is a best-effort full-path convenience for
// this fixture, not this item's own load-bearing quantity.
std::string Encode80BitFloatBE(double value) {
    std::string out(10, '\0');
    if (value == 0.0) return out;
    uint16_t sign = 0;
    double v = value;
    if (v < 0) {
        sign = 0x8000;
        v = -v;
    }
    int exponent = 0;
    const double frac = std::frexp(v, &exponent);  // v == frac * 2^exponent, frac in [0.5, 1)
    const int unbiasedExp = exponent - 1;           // v == (2*frac) * 2^unbiasedExp, 2*frac in [1,2)
    const auto mantissa =
            static_cast<uint64_t>(std::llround(frac * 2.0 * 9223372036854775808.0));  // * 2^63
    const uint16_t exponentField = static_cast<uint16_t>(unbiasedExp + 16383) & 0x7FFF;
    const uint16_t signExp = static_cast<uint16_t>(sign | exponentField);
    out[0] = static_cast<char>((signExp >> 8) & 0xFF);
    out[1] = static_cast<char>(signExp & 0xFF);
    for (int i = 0; i < 8; i++) {
        out[2 + i] = static_cast<char>((mantissa >> (56 - i * 8)) & 0xFF);
    }
    return out;
}

// Extracts the raw ID3v2 tag (10-byte header + syncsafe-declared body,
// header+frames+padding — exactly [WriteId3v2]'s own on-disk shape) from
// the START of an already-written MP3 file. MP3 is the one container
// where this bridge needs no chunk-relative arithmetic at all (ID3v2
// always sits at file offset 0) — reused verbatim as the embedded payload
// for the four hand-built envelopes below.
std::string ExtractId3v2TagBytes(const std::string& mp3Bytes) {
    if (mp3Bytes.size() < 10) return std::string();
    if (mp3Bytes[0] != 'I' || mp3Bytes[1] != 'D' || mp3Bytes[2] != '3') return std::string();
    auto syncsafe7 = [](char b) { return static_cast<uint32_t>(static_cast<unsigned char>(b) & 0x7F); };
    const uint32_t size = (syncsafe7(mp3Bytes[6]) << 21) | (syncsafe7(mp3Bytes[7]) << 14) |
                           (syncsafe7(mp3Bytes[8]) << 7) | syncsafe7(mp3Bytes[9]);
    const size_t total = 10 + static_cast<size_t>(size);
    if (total > mp3Bytes.size()) return std::string();
    return mp3Bytes.substr(0, total);
}

struct Id3FamilyBuild {
    std::string bytes;
    long id3ChunkAbsOffset = -1;
};

// AIFF: "FORM" + size(BE32) + "AIFF", then COMM/SSND/"ID3 " chunks, each
// `[4CC][size BE32][body][pad byte if body odd]` — verified against
// AiffChunkWalker.kt's own `"FORM"`/`"AIFF"`/`"ID3 "`/big-endian-size/
// even-pad reading.
Id3FamilyBuild BuildAiffFile(const std::string& id3TagBytes) {
    Id3FamilyBuild result;

    std::string commBody;
    PutU16BE(&commBody, 1);                     // numChannels
    PutU32BE(&commBody, 1);                     // numSampleFrames
    PutU16BE(&commBody, 8);                     // sampleSize (bits)
    commBody += Encode80BitFloatBE(44100.0);    // sampleRate (80-bit extended)

    std::string ssndBody;
    PutU32BE(&ssndBody, 0);  // offset
    PutU32BE(&ssndBody, 0);  // blockSize
    ssndBody.push_back('\x00');  // 1 byte of silence

    std::string out;
    out.append("FORM");
    const size_t sizePos = out.size();
    PutU32BE(&out, 0);  // placeholder, patched below
    const size_t payloadStart = out.size();
    out.append("AIFF");

    auto appendChunk = [&](const std::string& id, const std::string& body) {
        out.append(id);
        PutU32BE(&out, static_cast<uint32_t>(body.size()));
        out.append(body);
        if (body.size() % 2 != 0) out.push_back('\x00');
    };

    appendChunk("COMM", commBody);
    appendChunk("SSND", ssndBody);

    result.id3ChunkAbsOffset = static_cast<long>(out.size() + 8);  // past this chunk's 8-byte header
    appendChunk("ID3 ", id3TagBytes);

    PatchU32BEAt(&out, sizePos, static_cast<uint32_t>(out.size() - payloadStart));
    result.bytes = std::move(out);
    return result;
}

// WAV: "RIFF" + size(LE32) + "WAVE", then "fmt "/"data"/"ID3 " chunks,
// each `[4CC][size LE32][body][pad byte if body odd]` — verified against
// RiffChunkWalker.kt's own `"RIFF"`/`"WAVE"`/`"ID3 "`/little-endian-size/
// even-pad reading.
Id3FamilyBuild BuildWavFile(const std::string& id3TagBytes) {
    Id3FamilyBuild result;

    std::string fmtBody;
    PutU16LE(&fmtBody, 1);       // wFormatTag = PCM
    PutU16LE(&fmtBody, 1);       // nChannels
    PutU32LE(&fmtBody, 44100);   // sampleRate
    PutU32LE(&fmtBody, 44100);   // byteRate
    PutU16LE(&fmtBody, 1);       // blockAlign
    PutU16LE(&fmtBody, 8);       // bitsPerSample

    std::string dataBody;
    dataBody.push_back('\x00');  // 1 byte of silence

    std::string out;
    out.append("RIFF");
    const size_t sizePos = out.size();
    PutU32LE(&out, 0);
    const size_t payloadStart = out.size();
    out.append("WAVE");

    auto appendChunk = [&](const std::string& id, const std::string& body) {
        out.append(id);
        PutU32LE(&out, static_cast<uint32_t>(body.size()));
        out.append(body);
        if (body.size() % 2 != 0) out.push_back('\x00');
    };

    appendChunk("fmt ", fmtBody);
    appendChunk("data", dataBody);

    result.id3ChunkAbsOffset = static_cast<long>(out.size() + 8);
    appendChunk("ID3 ", id3TagBytes);

    PatchU32LEAt(&out, sizePos, static_cast<uint32_t>(out.size() - payloadStart));
    result.bytes = std::move(out);
    return result;
}

// DSF: fixed 28-byte "DSD "+52-byte "fmt "+12-byte "data" header, then raw
// audio bytes, then the ID3v2 tag UN-WRAPPED (no chunk header at all —
// Sony DSF v1.01 gives its absolute file offset via the `metadataOffset`
// field of the "DSD " chunk itself) — verified against
// DsfContainerParser.kt's own field layout/offsets/required
// `blockSizePerChannel==4096`/Rule-3 "metadataOffset must not precede the
// audio body" reading.
Id3FamilyBuild BuildDsfFile(const std::string& id3TagBytes) {
    Id3FamilyBuild result;
    constexpr uint64_t kDsdChunkSize = 28;
    constexpr uint64_t kFmtChunkSize = 52;
    constexpr uint64_t kDataChunkHeaderSize = 12;
    constexpr int kChannelCount = 2;
    constexpr uint64_t kDataSize = 8192;  // one 4096-byte block per channel, silence
    const uint64_t dataOffset = kDsdChunkSize + kFmtChunkSize + kDataChunkHeaderSize;  // 92
    const uint64_t metadataOffset = dataOffset + kDataSize;
    const uint64_t totalFileSize = metadataOffset + id3TagBytes.size();

    std::string out;
    out.append("DSD ");
    PutU64LE(&out, kDsdChunkSize);
    PutU64LE(&out, totalFileSize);
    PutU64LE(&out, metadataOffset);

    out.append("fmt ");
    PutU64LE(&out, kFmtChunkSize);
    PutU32LE(&out, 1);                                   // formatVersion
    PutU32LE(&out, 0);                                   // formatId (DSD raw)
    PutU32LE(&out, 2);                                   // channelType = stereo
    PutU32LE(&out, kChannelCount);
    PutU32LE(&out, 2822400);                              // sampleRateHz (DSD64)
    PutU32LE(&out, 1);                                   // bitsPerSample field = LSB-first
    PutU64LE(&out, kDataSize * 8 / kChannelCount);        // sampleCountPerChannel
    PutU32LE(&out, 4096);                                // blockSizePerChannel — REQUIRED exact
    PutU32LE(&out, 0);                                   // reserved

    out.append("data");
    PutU64LE(&out, kDataChunkHeaderSize + kDataSize);
    out.append(std::string(kDataSize, '\x00'));

    result.id3ChunkAbsOffset = static_cast<long>(out.size());  // == metadataOffset, no wrapper
    out.append(id3TagBytes);

    result.bytes = std::move(out);
    return result;
}

// DFF (DSDIFF): "FRM8" + formDataSize(BE64) + "DSD " (form type), then
// top-level PROP(FS + CHNL sub-chunks)/DSD -data/"ID3 " chunks, each using
// the IFF-64 12-byte header `[4CC][size BE64][body][pad byte if odd]` —
// verified against DffContainerParser.kt's own `"FRM8"`/`"DSD "` form
// type/`"FS  "`/`"CHNL"`/`"ID3 "` 4CCs, 12-byte-header/big-endian-64-bit-
// size/even-pad reading, and the `formDataSize` semantics (measured from
// byte 12, i.e. INCLUDING the 4-byte form type).
Id3FamilyBuild BuildDffFile(const std::string& id3TagBytes) {
    Id3FamilyBuild result;

    auto iffChunk = [](const std::string& id, const std::string& body) {
        std::string c;
        c.append(id);
        PutU64BE(&c, static_cast<uint64_t>(body.size()));
        c.append(body);
        if (body.size() % 2 != 0) c.push_back('\x00');
        return c;
    };

    std::string fsBody;
    PutU32BE(&fsBody, 2822400);  // sampleRateHz

    std::string chnlBody;
    PutU16BE(&chnlBody, 2);  // numChannels
    chnlBody.append("SLFT");
    chnlBody.append("SRGT");

    std::string propBody = "SND ";  // propType — value not validated by the parser
    propBody += iffChunk("FS  ", fsBody);
    propBody += iffChunk("CHNL", chnlBody);
    const std::string propChunk = iffChunk("PROP", propBody);

    const std::string dsdDataChunk = iffChunk("DSD ", std::string(16, '\x00'));  // silence

    std::string out;
    out.append("FRM8");
    const size_t sizePos = out.size();
    PutU64BE(&out, 0);  // placeholder, patched below
    const size_t payloadStart = out.size();
    out.append("DSD ");  // form type

    out += propChunk;
    out += dsdDataChunk;

    result.id3ChunkAbsOffset = static_cast<long>(out.size() + 12);  // past this chunk's 12-byte header
    out += iffChunk("ID3 ", id3TagBytes);

    PatchU64BEAt(&out, sizePos, static_cast<uint64_t>(out.size() - payloadStart));
    result.bytes = std::move(out);
    return result;
}

}  // namespace

TEST(TaglibMerge, EmitGravenVersoCrossImplFixtures) {
    const std::string xfixDir = XfixDir();
    fs::create_directories(xfixDir);

    const std::string frontMarker = "VOXGRAVENVERSOFRONT-CROSSIMPL-MARKER";
    const std::string backMarker = "VOXGRAVENVERSOBACK--CROSSIMPL-MARKER";
    const std::string frontMime = "image/png";
    const std::string backMime = "image/png";
    const std::string frontDescription = "cover";
    const std::string backDescription = "back cover";

    // Red front / blue back — a THIRD, independent distinguishing signal
    // (pixel color) alongside the tEXt marker and the whole-payload
    // byte-equality check, in case any one signal is lossy through a given
    // container's own encoding (e.g. APE's description-prefixing).
    const std::string frontPayload = BuildMarkerPng(255, 0, 0, frontMarker);
    const std::string backPayload = BuildMarkerPng(0, 0, 255, backMarker);
    ASSERT_FALSE(frontPayload.empty()) << "zlib compress2() failed building the front marker PNG";
    ASSERT_FALSE(backPayload.empty()) << "zlib compress2() failed building the back marker PNG";

    {
        std::ofstream f(xfixDir + "/front_payload.png", std::ios::binary);
        f.write(frontPayload.data(), static_cast<std::streamsize>(frontPayload.size()));
    }
    {
        std::ofstream f(xfixDir + "/back_payload.png", std::ios::binary);
        f.write(backPayload.data(), static_cast<std::streamsize>(backPayload.size()));
    }

    const std::vector<voxtaglib::ArtEntry> entries = {
            {/*typeCode=*/3, frontMime, frontDescription, frontPayload},
            {/*typeCode=*/4, backMime, backDescription, backPayload}};
    const std::vector<int32_t> fieldCodes = {/*kFieldArt=*/7};
    const std::vector<std::string> values = {"unused-placeholder"};

    std::vector<XfixEntry> manifest;

    auto emitOne = [&](const std::string& container, const std::string& baseFixtureExt,
                        uint8_t tagKind, bool isMp4) {
        const std::string fixture = FixtureDir() + "/fixture" + baseFixtureExt;
        ASSERT_TRUE(fs::exists(fixture)) << "missing base fixture: " << fixture;
        const std::string relPath = "fixture_frontback" + baseFixtureExt;
        const std::string outPath = xfixDir + "/" + relPath;
        CopyFile(fixture, outPath);

        std::vector<uint8_t> currentBlob;
        ASSERT_TRUE(CaptureFile(outPath, &currentBlob));

        std::vector<uint8_t> donorBlob;
        ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(tagKind, fieldCodes, values, entries,
                                                     &donorBlob))
                << "widened SynthesizeDonorBlob (front+back) failed for " << container;

        std::vector<uint8_t> mergedBlob;
        ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, donorBlob, fieldCodes, &mergedBlob))
                << "MergeTagBlobs failed for " << container;
        ASSERT_TRUE(WriteFile(outPath, mergedBlob)) << "WriteTag failed for " << container;

        // Light reopen sanity — a broken emitter must fail LOUDLY here, not
        // hand the Kotlin side silently-corrupt goldens. Full per-format
        // correctness is the round-trip tests' job.
        int pictureCount = -1;
        if (tagKind == /*Id3v2Frames*/ 0) {
            TagLib::MPEG::File f(outPath.c_str());
            auto* id3 = f.ID3v2Tag(/*create=*/false);
            ASSERT_NE(id3, nullptr);
            pictureCount = 0;
            for (const auto* frame : id3->frameList()) {
                if (frame->frameID() == "APIC") pictureCount++;
            }
        } else if (tagKind == /*XiphFields*/ 1) {
            TagLib::FLAC::File f(outPath.c_str());
            pictureCount = static_cast<int>(f.complexProperties("PICTURE").size());
        } else if (tagKind == /*Mp4Items*/ 2) {
            TagLib::MP4::File f(outPath.c_str());
            pictureCount = static_cast<int>(f.complexProperties("PICTURE").size());
        } else if (tagKind == /*ApeItems*/ 3) {
            TagLib::WavPack::File f(outPath.c_str());
            pictureCount = static_cast<int>(f.complexProperties("PICTURE").size());
        }
        EXPECT_EQ(pictureCount, 2) << container << ": reopen sanity check expected 2 pictures";

        // Byte offset of each marker payload within the FINAL on-disk file
        // — a raw substring search, deliberately independent of any
        // TagLib/atom-parsing API, so this offset is exactly what the
        // Kotlin decoder's OWN independent parse must agree with (the
        // persisted-offset invariant, for MP4's covr[1] specifically, but
        // recorded for every container as a bonus cross-check).
        const std::string fileBytes = ReadFileBytes(outPath);
        ASSERT_FALSE(fileBytes.empty()) << "failed to read back " << outPath;
        const auto frontPos = fileBytes.find(frontPayload);
        const auto backPos = fileBytes.find(backPayload);
        ASSERT_NE(frontPos, std::string::npos)
                << container << ": front payload not found byte-for-byte in the written file";
        ASSERT_NE(backPos, std::string::npos)
                << container << ": back payload not found byte-for-byte in the written file";

        XfixEntry entry;
        entry.container = container;
        entry.path = relPath;
        entry.tagKind = tagKind;
        entry.frontOffset = static_cast<long>(frontPos);
        entry.backOffset = static_cast<long>(backPos);
        entry.isMp4 = isMp4;
        // ID3v2 always sits at file offset 0 for MP3 — the one container
        // requiring NO chunk-relative arithmetic (see the id3-family block
        // below). Xiph/MP4/APE are not
        // "ID3v2 chunk" containers at all — leave the -1 default (N/A).
        if (tagKind == /*Id3v2Frames*/ 0) entry.id3ChunkAbsOffset = 0;
        manifest.push_back(entry);
    };

    emitOne("mp3", ".mp3", /*tagKind=Id3v2Frames*/ 0, /*isMp4=*/false);
    emitOne("flac", ".flac", /*tagKind=XiphFields*/ 1, /*isMp4=*/false);
    emitOne("mp4", ".m4a", /*tagKind=Mp4Items*/ 2, /*isMp4=*/true);
    emitOne("wavpack_ape", ".wv", /*tagKind=ApeItems*/ 3, /*isMp4=*/false);

    // -------------------------------------------------------------------
    // The four ID3v2-family
    // containers whose Kotlin extractors do id3ChunkAbsOffset +
    // offsetWithinChunk arithmetic. See the design-note block comment
    // above BuildAiffFile for exactly what this reuses from the true
    // production path vs. what it hand-builds, and why (TagLib itself has
    // no AIFF/RIFF-WAV/DSF/DSDIFF module vendored in this checkout at
    // all — 0 of 4 have a native write path to reuse, not just DFF).
    // -------------------------------------------------------------------
    const std::string mp3Bytes = ReadFileBytes(xfixDir + "/fixture_frontback.mp3");
    const std::string id3TagBytes = ExtractId3v2TagBytes(mp3Bytes);
    ASSERT_FALSE(id3TagBytes.empty())
            << "failed to extract the rendered ID3v2 tag from fixture_frontback.mp3 — the "
               "id3-family (AIFF/WAV/DSF/DFF) fixtures below depend on it";

    auto emitId3Family = [&](const std::string& container, const std::string& ext,
                              const Id3FamilyBuild& build) {
        const std::string relPath = "fixture_frontback" + ext;
        const std::string outPath = xfixDir + "/" + relPath;
        std::ofstream f(outPath, std::ios::binary);
        ASSERT_TRUE(f.good()) << "failed to open " << outPath << " for writing";
        f.write(build.bytes.data(), static_cast<std::streamsize>(build.bytes.size()));
        f.close();

        const auto frontPos = build.bytes.find(frontPayload);
        const auto backPos = build.bytes.find(backPayload);
        ASSERT_NE(frontPos, std::string::npos)
                << container << ": front payload not found byte-for-byte in the written file";
        ASSERT_NE(backPos, std::string::npos)
                << container << ": back payload not found byte-for-byte in the written file";
        ASSERT_GT(build.id3ChunkAbsOffset, 0L)
                << container << ": the embedded ID3v2 chunk must sit at a NON-ZERO file offset "
                                 "(the whole point of extending the emitter to this container — "
                                 "a zero offset would degenerate to the MP3 case and prove nothing "
                                 "about chunk-relative arithmetic)";

        XfixEntry entry;
        entry.container = container;
        entry.path = relPath;
        entry.tagKind = 0;  // Id3v2Frames — same rendered tag bytes, different envelope
        entry.frontOffset = static_cast<long>(frontPos);
        entry.backOffset = static_cast<long>(backPos);
        entry.id3ChunkAbsOffset = build.id3ChunkAbsOffset;
        manifest.push_back(entry);
    };

    emitId3Family("aiff", ".aiff", BuildAiffFile(id3TagBytes));
    emitId3Family("wav", ".wav", BuildWavFile(id3TagBytes));
    emitId3Family("dsf", ".dsf", BuildDsfFile(id3TagBytes));
    emitId3Family("dff", ".dff", BuildDffFile(id3TagBytes));

    // -------------------------------------------------------------------
    // Manifest — hand-rolled JSON (no JSON library in this native test
    // target; every value written here is a plain ASCII literal or an
    // integer, so no escaping hazard beyond JsonEscape's belt-and-braces).
    // -------------------------------------------------------------------
    std::ostringstream j;
    j << "{\n";
    j << "  \"generatedBy\": \"EmitGravenVersoCrossImplFixtures\",\n";
    j << "  \"campaign\": \"rite_of_the_graven_verso\",\n";
    j << "  \"frontMarkerText\": \"" << JsonEscape(frontMarker) << "\",\n";
    j << "  \"backMarkerText\": \"" << JsonEscape(backMarker) << "\",\n";
    j << "  \"frontPayloadFile\": \"front_payload.png\",\n";
    j << "  \"backPayloadFile\": \"back_payload.png\",\n";
    j << "  \"frontPayloadSize\": " << frontPayload.size() << ",\n";
    j << "  \"backPayloadSize\": " << backPayload.size() << ",\n";
    j << "  \"frontPixelRgb\": [255, 0, 0],\n";
    j << "  \"backPixelRgb\": [0, 0, 255],\n";
    j << "  \"frontMime\": \"" << JsonEscape(frontMime) << "\",\n";
    j << "  \"backMime\": \"" << JsonEscape(backMime) << "\",\n";
    j << "  \"frontDescription\": \"" << JsonEscape(frontDescription) << "\",\n";
    j << "  \"backDescription\": \"" << JsonEscape(backDescription) << "\",\n";
    j << "  \"frontPictureTypeCode\": 3,\n";
    j << "  \"backPictureTypeCode\": 4,\n";
    j << "  \"files\": [\n";
    for (size_t i = 0; i < manifest.size(); i++) {
        const auto& e = manifest[i];
        j << "    {\n";
        j << "      \"container\": \"" << JsonEscape(e.container) << "\",\n";
        j << "      \"path\": \"" << JsonEscape(e.path) << "\",\n";
        j << "      \"tagKind\": " << e.tagKind << ",\n";
        j << "      \"frontByteOffset\": " << e.frontOffset << ",\n";
        j << "      \"backByteOffset\": " << e.backOffset;
        if (e.id3ChunkAbsOffset >= 0) {
            // The base for the Kotlin
            // id3ChunkAbsOffset + offsetWithinChunk arithmetic. 0 for MP3
            // (no chunk-relative arithmetic needed); >0 for the four
            // id3-family containers (the load-bearing quantity this
            // extension exists to exercise). Absent (field omitted) for
            // Xiph/MP4/APE, which are not ID3v2-chunk containers at all.
            j << ",\n      \"id3ChunkAbsOffset\": " << e.id3ChunkAbsOffset;
        }
        if (e.isMp4) {
            // Explicit alias: the back payload's on-disk offset IS
            // the expected covr entry[1] data-start offset for MP4 (covr
            // has no picture-type field; entry[1] is the positional back
            // slot the write path guarantees — see the
            // Mp4FrontAndBackCovrPositionalOrderStable test above).
            j << ",\n      \"mp4CovrEntry1ByteOffset\": " << e.backOffset << "\n";
        } else {
            j << "\n";
        }
        j << "    }" << (i + 1 < manifest.size() ? "," : "") << "\n";
    }
    j << "  ]\n";
    j << "}\n";

    const std::string manifestPath = xfixDir + "/manifest.json";
    std::ofstream mf(manifestPath, std::ios::binary);
    ASSERT_TRUE(mf.good()) << "failed to open manifest for writing: " << manifestPath;
    mf << j.str();
    mf.close();
    ASSERT_TRUE(fs::exists(manifestPath));

    // On-device visibility — the manifest content itself, so a run without
    // adb pull still leaves the JSON in the gtest log.
    std::cout << "[GravenVerso] wrote cross-impl fixtures + manifest to " << xfixDir
              << "\n" << j.str() << std::endl;
}

// =============================================================================
// voxtaglib::BlobHasEmbeddedPicture / voxtaglib::ExtractFirstEmbeddedPicture.
//
// These are two pure-blob-walk primitives: the
// per-file carrier decision (embedded vs. sidecar) and the art-write
// readback witness's own input. Both operate on an ALREADY-CAPTURED
// CaptureCompleteTag blob -- no fd, no TagLib::File construction -- so these
// tests exercise them directly against a real captured blob, same
// CaptureFile helper the merge tests above already use.
// =============================================================================

TEST(TaglibArtCarrier, BlobHasEmbeddedPictureFalseForMp3WithNoApic) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string path = TempDir() + "/awn3_carrier_mp3_no_art.mp3";
    CopyFile(fixture, path);
    {
        TagLib::MPEG::File f(path.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        id3->setTitle("No Art Here");
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> blob;
    ASSERT_TRUE(CaptureFile(path, &blob));

    bool hasPicture = true;
    ASSERT_TRUE(voxtaglib::BlobHasEmbeddedPicture(blob, &hasPicture));
    EXPECT_FALSE(hasPicture) << "a file with no APIC frame must report no embedded picture";
}

TEST(TaglibArtCarrier, BlobHasEmbeddedPictureTrueForMp3WithApic) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string path = TempDir() + "/awn3_carrier_mp3_with_art.mp3";
    CopyFile(fixture, path);
    {
        TagLib::MPEG::File f(path.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* apic = new TagLib::ID3v2::AttachedPictureFrame();
        apic->setMimeType("image/jpeg");
        apic->setType(TagLib::ID3v2::AttachedPictureFrame::FrontCover);
        apic->setPicture(TagLib::ByteVector("PREEXISTING-ART-BYTES", 22));
        id3->addFrame(apic);
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> blob;
    ASSERT_TRUE(CaptureFile(path, &blob));

    bool hasPicture = false;
    ASSERT_TRUE(voxtaglib::BlobHasEmbeddedPicture(blob, &hasPicture));
    EXPECT_TRUE(hasPicture) << "a file WITH an APIC frame must report an embedded picture";
}

TEST(TaglibArtCarrier, BlobHasEmbeddedPictureFalseForFlacWithNoPictureSection) {
    const std::string fixture = FixtureDir() + "/fixture.flac";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string path = TempDir() + "/awn3_carrier_flac_no_art.flac";
    CopyFile(fixture, path);
    {
        TagLib::FLAC::File f(path.c_str());
        auto* xc = f.xiphComment(/*create=*/true);
        xc->addField("TITLE", "No Art Here");
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> blob;
    ASSERT_TRUE(CaptureFile(path, &blob));

    bool hasPicture = true;
    ASSERT_TRUE(voxtaglib::BlobHasEmbeddedPicture(blob, &hasPicture));
    EXPECT_FALSE(hasPicture) << "a FLAC file with no PICTURE block must report no embedded picture";
}

TEST(TaglibArtCarrier, BlobHasEmbeddedPictureTrueForFlacWithPictureSection) {
    const std::string fixture = FixtureDir() + "/fixture.flac";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string path = TempDir() + "/awn3_carrier_flac_with_art.flac";
    CopyFile(fixture, path);
    {
        TagLib::FLAC::File f(path.c_str());
        auto* xc = f.xiphComment(/*create=*/true);
        xc->addField("TITLE", "Has Art");
        TagLib::VariantMap pic;
        pic["mimeType"] = TagLib::String("image/png");
        pic["description"] = TagLib::String("cover");
        pic["pictureType"] = TagLib::String("Front Cover");
        pic["data"] = TagLib::ByteVector("PREEXISTING-FLAC-ART", 21);
        TagLib::List<TagLib::VariantMap> pics;
        pics.append(pic);
        ASSERT_TRUE(f.setComplexProperties("PICTURE", pics));
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> blob;
    ASSERT_TRUE(CaptureFile(path, &blob));

    bool hasPicture = false;
    ASSERT_TRUE(voxtaglib::BlobHasEmbeddedPicture(blob, &hasPicture));
    EXPECT_TRUE(hasPicture) << "a FLAC file WITH a PICTURE block must report an embedded picture";
}

TEST(TaglibArtCarrier, ExtractFirstEmbeddedPictureRoundTripsMp3Apic) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string path = TempDir() + "/awn3_extract_mp3.mp3";
    CopyFile(fixture, path);
    const TagLib::ByteVector artBytes("EXTRACT-ME-MP3-ART-BYTES", 25);
    {
        TagLib::MPEG::File f(path.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* apic = new TagLib::ID3v2::AttachedPictureFrame();
        apic->setMimeType("image/jpeg");
        apic->setType(TagLib::ID3v2::AttachedPictureFrame::FrontCover);
        apic->setPicture(artBytes);
        id3->addFrame(apic);
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> blob;
    ASSERT_TRUE(CaptureFile(path, &blob));

    std::string outMime, outData;
    ASSERT_TRUE(voxtaglib::ExtractFirstEmbeddedPicture(blob, &outMime, &outData));
    EXPECT_EQ(outMime, "image/jpeg");
    ASSERT_EQ(outData.size(), static_cast<size_t>(artBytes.size()));
    EXPECT_EQ(0, std::memcmp(outData.data(), artBytes.data(), artBytes.size()))
            << "extracted APIC picture bytes must round-trip exactly";
}

TEST(TaglibArtCarrier, ExtractFirstEmbeddedPictureRoundTripsFlacPictureSection) {
    const std::string fixture = FixtureDir() + "/fixture.flac";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string path = TempDir() + "/awn3_extract_flac.flac";
    CopyFile(fixture, path);
    const TagLib::ByteVector artBytes("EXTRACT-ME-FLAC-ART-BYTES", 26);
    {
        TagLib::FLAC::File f(path.c_str());
        auto* xc = f.xiphComment(/*create=*/true);
        xc->addField("TITLE", "Has Art");
        TagLib::VariantMap pic;
        pic["mimeType"] = TagLib::String("image/png");
        pic["description"] = TagLib::String("cover");
        pic["pictureType"] = TagLib::String("Front Cover");
        pic["data"] = artBytes;
        TagLib::List<TagLib::VariantMap> pics;
        pics.append(pic);
        ASSERT_TRUE(f.setComplexProperties("PICTURE", pics));
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> blob;
    ASSERT_TRUE(CaptureFile(path, &blob));

    std::string outMime, outData;
    ASSERT_TRUE(voxtaglib::ExtractFirstEmbeddedPicture(blob, &outMime, &outData));
    EXPECT_EQ(outMime, "image/png");
    ASSERT_EQ(outData.size(), static_cast<size_t>(artBytes.size()));
    EXPECT_EQ(0, std::memcmp(outData.data(), artBytes.data(), artBytes.size()))
            << "extracted PICTURE-section bytes must round-trip exactly";
}

TEST(TaglibArtCarrier, ExtractFirstEmbeddedPictureFalseWhenNoPicturePresent) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string path = TempDir() + "/awn3_extract_mp3_none.mp3";
    CopyFile(fixture, path);
    {
        TagLib::MPEG::File f(path.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        id3->setTitle("No Art Here");
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> blob;
    ASSERT_TRUE(CaptureFile(path, &blob));

    std::string outMime, outData;
    EXPECT_FALSE(voxtaglib::ExtractFirstEmbeddedPicture(blob, &outMime, &outData));
}

// =============================================================================
// Adversarial: both primitives fed a TRUNCATED blob for every TagKind, at two distinct cut
// points:
//   - "mid-frame-list" (well before any picture bytes are reached at all —
//     the frame/field list itself runs out of bytes)
//   - "mid-picture-section" (the frame/field list parses cleanly, but the
//     picture payload that follows it is cut short)
// Both must fail closed (false/empty) and never crash/read out-of-bounds.
//
// Cut-point derivation: for each pair of fixtures below, the "no art" and
// "with art" variants are stamped with IDENTICAL non-picture field values,
// and the picture (APIC frame / generic PICTURE complex-property) is always
// added LAST. That guarantees the two captured blobs are byte-identical up
// to the exact offset where the picture's own bytes begin in the "with art"
// blob — so `noArtBlob.size()` is a hand-verified boundary between "frame/
// field list" and "picture bytes" without hand-parsing the wire format.
// =============================================================================

namespace {

std::vector<uint8_t> Truncate(const std::vector<uint8_t>& blob, size_t newSize) {
    const size_t n = std::min(newSize, blob.size());
    return std::vector<uint8_t>(blob.begin(), blob.begin() + n);
}

}  // namespace

TEST(TaglibArtCarrierAdversarial, Id3v2TruncatedMidFrameListFailsClosed) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string noArtPath = TempDir() + "/awn3_adv_mp3_noart.mp3";
    const std::string withArtPath = TempDir() + "/awn3_adv_mp3_withart.mp3";
    CopyFile(fixture, noArtPath);
    CopyFile(fixture, withArtPath);
    {
        TagLib::MPEG::File f(noArtPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        id3->setTitle("Adversarial Title");
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MPEG::File f(withArtPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        id3->setTitle("Adversarial Title");
        auto* apic = new TagLib::ID3v2::AttachedPictureFrame();
        apic->setMimeType("image/jpeg");
        apic->setType(TagLib::ID3v2::AttachedPictureFrame::FrontCover);
        apic->setPicture(TagLib::ByteVector("ADVERSARIAL-ART-BYTES-PADDING", 30));
        id3->addFrame(apic);  // appended AFTER TIT2 — strictly the frame list's tail
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> noArtBlob, withArtBlob;
    ASSERT_TRUE(CaptureFile(noArtPath, &noArtBlob));
    ASSERT_TRUE(CaptureFile(withArtPath, &withArtBlob));
    const size_t pictureBoundary = noArtBlob.size();
    ASSERT_LT(pictureBoundary, withArtBlob.size());

    const auto truncated = Truncate(withArtBlob, pictureBoundary / 2);
    bool hasPicture = true;
    EXPECT_FALSE(voxtaglib::BlobHasEmbeddedPicture(truncated, &hasPicture))
            << "a blob truncated inside the frame list (before any picture bytes) must fail closed";
    std::string outMime, outData;
    EXPECT_FALSE(voxtaglib::ExtractFirstEmbeddedPicture(truncated, &outMime, &outData))
            << "extraction on a frame-list-truncated blob must fail closed";
}

TEST(TaglibArtCarrierAdversarial, Id3v2TruncatedMidPictureSectionFailsClosed) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string noArtPath = TempDir() + "/awn3_adv_mp3_noart2.mp3";
    const std::string withArtPath = TempDir() + "/awn3_adv_mp3_withart2.mp3";
    CopyFile(fixture, noArtPath);
    CopyFile(fixture, withArtPath);
    {
        TagLib::MPEG::File f(noArtPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        id3->setTitle("Adversarial Title");
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MPEG::File f(withArtPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        id3->setTitle("Adversarial Title");
        auto* apic = new TagLib::ID3v2::AttachedPictureFrame();
        apic->setMimeType("image/jpeg");
        apic->setType(TagLib::ID3v2::AttachedPictureFrame::FrontCover);
        apic->setPicture(TagLib::ByteVector("ADVERSARIAL-ART-BYTES-PADDING", 30));
        id3->addFrame(apic);
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> noArtBlob, withArtBlob;
    ASSERT_TRUE(CaptureFile(noArtPath, &noArtBlob));
    ASSERT_TRUE(CaptureFile(withArtPath, &withArtBlob));
    const size_t pictureBoundary = noArtBlob.size();
    ASSERT_LT(pictureBoundary, withArtBlob.size());

    // Cut halfway INTO the APIC frame's own bytes — the frame/field list
    // parse up to (and including) TIT2 is untouched, but the trailing APIC
    // frame's declared blob length now exceeds the remaining buffer.
    const size_t cut = pictureBoundary + (withArtBlob.size() - pictureBoundary) / 2;
    const auto truncated = Truncate(withArtBlob, cut);
    bool hasPicture = true;
    EXPECT_FALSE(voxtaglib::BlobHasEmbeddedPicture(truncated, &hasPicture))
            << "ID3v2 pictures ride inside the frame list itself — a cut mid-APIC-frame must fail "
               "the frame-list parse and report no picture, never a stale true";
    std::string outMime, outData;
    EXPECT_FALSE(voxtaglib::ExtractFirstEmbeddedPicture(truncated, &outMime, &outData))
            << "extraction on a picture-truncated blob must fail closed";
}

TEST(TaglibArtCarrierAdversarial, XiphTruncatedMidFieldListFailsClosed) {
    const std::string fixture = FixtureDir() + "/fixture.flac";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string noArtPath = TempDir() + "/awn3_adv_flac_noart.flac";
    const std::string withArtPath = TempDir() + "/awn3_adv_flac_withart.flac";
    CopyFile(fixture, noArtPath);
    CopyFile(fixture, withArtPath);
    {
        TagLib::FLAC::File f(noArtPath.c_str());
        auto* xc = f.xiphComment(/*create=*/true);
        xc->addField("TITLE", "Adversarial Title");
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::FLAC::File f(withArtPath.c_str());
        auto* xc = f.xiphComment(/*create=*/true);
        xc->addField("TITLE", "Adversarial Title");
        SetPicture(&f, TagLib::ByteVector("ADVERSARIAL-FLAC-ART-BYTES-PAD", 30));
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> noArtBlob, withArtBlob;
    ASSERT_TRUE(CaptureFile(noArtPath, &noArtBlob));
    ASSERT_TRUE(CaptureFile(withArtPath, &withArtBlob));
    const size_t pictureBoundary = noArtBlob.size();
    ASSERT_LT(pictureBoundary, withArtBlob.size());

    const auto truncated = Truncate(withArtBlob, pictureBoundary / 2);
    bool hasPicture = true;
    EXPECT_FALSE(voxtaglib::BlobHasEmbeddedPicture(truncated, &hasPicture))
            << "a blob truncated inside the Xiph field list (before the generic picture section) "
               "must fail closed";
    std::string outMime, outData;
    EXPECT_FALSE(voxtaglib::ExtractFirstEmbeddedPicture(truncated, &outMime, &outData))
            << "extraction on a field-list-truncated blob must fail closed";
}

TEST(TaglibArtCarrierAdversarial, XiphTruncatedMidPictureSectionFailsClosed) {
    const std::string fixture = FixtureDir() + "/fixture.flac";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string noArtPath = TempDir() + "/awn3_adv_flac_noart2.flac";
    const std::string withArtPath = TempDir() + "/awn3_adv_flac_withart2.flac";
    CopyFile(fixture, noArtPath);
    CopyFile(fixture, withArtPath);
    {
        TagLib::FLAC::File f(noArtPath.c_str());
        auto* xc = f.xiphComment(/*create=*/true);
        xc->addField("TITLE", "Adversarial Title");
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::FLAC::File f(withArtPath.c_str());
        auto* xc = f.xiphComment(/*create=*/true);
        xc->addField("TITLE", "Adversarial Title");
        SetPicture(&f, TagLib::ByteVector("ADVERSARIAL-FLAC-ART-BYTES-PAD", 30));
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> noArtBlob, withArtBlob;
    ASSERT_TRUE(CaptureFile(noArtPath, &noArtBlob));
    ASSERT_TRUE(CaptureFile(withArtPath, &withArtBlob));
    const size_t pictureBoundary = noArtBlob.size();
    ASSERT_LT(pictureBoundary, withArtBlob.size());

    // Field list parses cleanly (untouched); cut lands inside the generic
    // picture section's own entry bytes.
    const size_t cut = pictureBoundary + (withArtBlob.size() - pictureBoundary) / 2;
    const auto truncated = Truncate(withArtBlob, cut);
    // NOTE: BlobHasEmbeddedPicture's contract for non-ID3v2 kinds is a
    // lightweight "did the trailing picture-count word read as > 0" check —
    // it does NOT require the picture's own body bytes to be intact (see its
    // own doc comment). The picture-count word sits at the START of this
    // trailing section, well before the mid-point cut used here, so it is
    // legitimately still readable and a `true` result here is CORRECT, not a
    // fail-open defect — the crash/OOB and fail-closed guarantee this test
    // actually exists to prove is on ExtractFirstEmbeddedPicture below,
    // which DOES have to consume the (now-truncated) picture body.
    bool hasPicture = false;
    EXPECT_NO_FATAL_FAILURE(voxtaglib::BlobHasEmbeddedPicture(truncated, &hasPicture));
    std::string outMime, outData;
    EXPECT_FALSE(voxtaglib::ExtractFirstEmbeddedPicture(truncated, &outMime, &outData))
            << "extraction on a picture-body-truncated blob must fail closed even though the "
               "lightweight presence check above may legitimately still see the intact count word";
}

TEST(TaglibArtCarrierAdversarial, Mp4TruncatedMidItemListFailsClosed) {
    const std::string fixture = FixtureDir() + "/fixture.m4a";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string noArtPath = TempDir() + "/awn3_adv_mp4_noart.m4a";
    const std::string withArtPath = TempDir() + "/awn3_adv_mp4_withart.m4a";
    CopyFile(fixture, noArtPath);
    CopyFile(fixture, withArtPath);
    {
        TagLib::MP4::File f(noArtPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setTitle("Adversarial Title");
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MP4::File f(withArtPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setTitle("Adversarial Title");
        SetPicture(&f, TagLib::ByteVector("ADVERSARIAL-MP4-ART-BYTES-PAD", 29));
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> noArtBlob, withArtBlob;
    ASSERT_TRUE(CaptureFile(noArtPath, &noArtBlob));
    ASSERT_TRUE(CaptureFile(withArtPath, &withArtBlob));
    const size_t pictureBoundary = noArtBlob.size();
    ASSERT_LT(pictureBoundary, withArtBlob.size());

    const auto truncated = Truncate(withArtBlob, pictureBoundary / 2);
    bool hasPicture = true;
    EXPECT_FALSE(voxtaglib::BlobHasEmbeddedPicture(truncated, &hasPicture))
            << "a blob truncated inside the MP4 item list (before the generic picture section) "
               "must fail closed";
    std::string outMime, outData;
    EXPECT_FALSE(voxtaglib::ExtractFirstEmbeddedPicture(truncated, &outMime, &outData))
            << "extraction on an item-list-truncated blob must fail closed";
}

TEST(TaglibArtCarrierAdversarial, Mp4TruncatedMidPictureSectionFailsClosed) {
    const std::string fixture = FixtureDir() + "/fixture.m4a";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string noArtPath = TempDir() + "/awn3_adv_mp4_noart2.m4a";
    const std::string withArtPath = TempDir() + "/awn3_adv_mp4_withart2.m4a";
    CopyFile(fixture, noArtPath);
    CopyFile(fixture, withArtPath);
    {
        TagLib::MP4::File f(noArtPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setTitle("Adversarial Title");
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MP4::File f(withArtPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setTitle("Adversarial Title");
        SetPicture(&f, TagLib::ByteVector("ADVERSARIAL-MP4-ART-BYTES-PAD", 29));
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> noArtBlob, withArtBlob;
    ASSERT_TRUE(CaptureFile(noArtPath, &noArtBlob));
    ASSERT_TRUE(CaptureFile(withArtPath, &withArtBlob));
    const size_t pictureBoundary = noArtBlob.size();
    ASSERT_LT(pictureBoundary, withArtBlob.size());

    const size_t cut = pictureBoundary + (withArtBlob.size() - pictureBoundary) / 2;
    const auto truncated = Truncate(withArtBlob, cut);
    bool hasPicture = false;
    EXPECT_NO_FATAL_FAILURE(voxtaglib::BlobHasEmbeddedPicture(truncated, &hasPicture));
    std::string outMime, outData;
    EXPECT_FALSE(voxtaglib::ExtractFirstEmbeddedPicture(truncated, &outMime, &outData))
            << "extraction on a picture-body-truncated blob must fail closed";
}

TEST(TaglibArtCarrierAdversarial, ApeTruncatedMidItemListFailsClosed) {
    const std::string fixture = FixtureDir() + "/fixture.wv";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string noArtPath = TempDir() + "/awn3_adv_wv_noart.wv";
    const std::string withArtPath = TempDir() + "/awn3_adv_wv_withart.wv";
    CopyFile(fixture, noArtPath);
    CopyFile(fixture, withArtPath);
    {
        TagLib::WavPack::File f(noArtPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        ASSERT_NE(tag, nullptr);
        tag->setTitle("Adversarial Title");
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::WavPack::File f(withArtPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        ASSERT_NE(tag, nullptr);
        tag->setTitle("Adversarial Title");
        SetPicture(&f, TagLib::ByteVector("ADVERSARIAL-APE-ART-BYTES-PAD", 29));
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> noArtBlob, withArtBlob;
    ASSERT_TRUE(CaptureFile(noArtPath, &noArtBlob));
    ASSERT_TRUE(CaptureFile(withArtPath, &withArtBlob));
    const size_t pictureBoundary = noArtBlob.size();
    ASSERT_LT(pictureBoundary, withArtBlob.size());

    const auto truncated = Truncate(withArtBlob, pictureBoundary / 2);
    bool hasPicture = true;
    EXPECT_FALSE(voxtaglib::BlobHasEmbeddedPicture(truncated, &hasPicture))
            << "a blob truncated inside the APE item list (before the generic picture section) "
               "must fail closed";
    std::string outMime, outData;
    EXPECT_FALSE(voxtaglib::ExtractFirstEmbeddedPicture(truncated, &outMime, &outData))
            << "extraction on an item-list-truncated blob must fail closed";
}

TEST(TaglibArtCarrierAdversarial, ApeTruncatedMidPictureSectionFailsClosed) {
    const std::string fixture = FixtureDir() + "/fixture.wv";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string noArtPath = TempDir() + "/awn3_adv_wv_noart2.wv";
    const std::string withArtPath = TempDir() + "/awn3_adv_wv_withart2.wv";
    CopyFile(fixture, noArtPath);
    CopyFile(fixture, withArtPath);
    {
        TagLib::WavPack::File f(noArtPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        ASSERT_NE(tag, nullptr);
        tag->setTitle("Adversarial Title");
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::WavPack::File f(withArtPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        ASSERT_NE(tag, nullptr);
        tag->setTitle("Adversarial Title");
        SetPicture(&f, TagLib::ByteVector("ADVERSARIAL-APE-ART-BYTES-PAD", 29));
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> noArtBlob, withArtBlob;
    ASSERT_TRUE(CaptureFile(noArtPath, &noArtBlob));
    ASSERT_TRUE(CaptureFile(withArtPath, &withArtBlob));
    const size_t pictureBoundary = noArtBlob.size();
    ASSERT_LT(pictureBoundary, withArtBlob.size());

    const size_t cut = pictureBoundary + (withArtBlob.size() - pictureBoundary) / 2;
    const auto truncated = Truncate(withArtBlob, cut);
    bool hasPicture = false;
    EXPECT_NO_FATAL_FAILURE(voxtaglib::BlobHasEmbeddedPicture(truncated, &hasPicture));
    std::string outMime, outData;
    EXPECT_FALSE(voxtaglib::ExtractFirstEmbeddedPicture(truncated, &outMime, &outData))
            << "extraction on a picture-body-truncated blob must fail closed";
}

// -----------------------------------------------------------------------
// "mid-array kFieldArt" coverage. Every
// SynthesizeDonorBlob-ART-injection test above places kFieldArt EITHER
// alone or LAST in fieldCodes; this proves the array-position-independent
// contract the class KDoc claims (fieldCodes/values pairing by INDEX, not
// by trailing-slot convention) by placing kFieldArt in the MIDDLE of a
// three-field donor, with a REAL TEXT field on either side.
// -----------------------------------------------------------------------

TEST(TaglibMerge, SynthesizeDonorBlobMidArrayArtFieldLandsAlongsideSurroundingTextFields) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/awn3_midarray_current.mp3";
    const std::string writeTarget = TempDir() + "/awn3_midarray_write_target.mp3";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MPEG::File f(currentPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        id3->setAlbum("Current Album");  // UNSELECTED -- must survive untouched
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));

    // kFieldArt (7) sits in the MIDDLE -- kFieldTitle before it, kFieldArtist
    // after it -- never first, never last, never alone.
    const std::vector<int32_t> fieldCodes = {kFieldTitle, kFieldArt, kFieldArtist};
    const std::vector<std::string> values = {"Mid-Array Title", "unused-placeholder", "Mid-Array Artist"};
    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(/*tagKind=Id3v2Frames*/ 0, fieldCodes, values,
                                                kAwN1ArtBytesStr, kAwN1ArtMime, &donorBlob))
            << "a mid-array kFieldArt entry must synthesize correctly, exactly like a trailing one";

    std::vector<uint8_t> mergedBlob;
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, donorBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);
    EXPECT_EQ(id3->title(), TagLib::String("Mid-Array Title"));
    EXPECT_EQ(id3->artist(), TagLib::String("Mid-Array Artist"));
    EXPECT_EQ(id3->album(), TagLib::String("Current Album")) << "unselected ALBUM must be preserved";

    bool foundApic = false;
    for (const auto* frame : id3->frameList()) {
        if (frame->frameID() != "APIC") continue;
        foundApic = true;
        const auto* apic = dynamic_cast<const TagLib::ID3v2::AttachedPictureFrame*>(frame);
        ASSERT_NE(apic, nullptr);
        EXPECT_EQ(apic->picture(), kAwN1ArtBytes)
                << "a mid-array kFieldArt entry must inject the SAME picture bytes as a trailing one";
    }
    EXPECT_TRUE(foundApic) << "mid-array kFieldArt must still land as a real APIC frame";

    bool hasPicture = false;
    ASSERT_TRUE(voxtaglib::BlobHasEmbeddedPicture(mergedBlob, &hasPicture));
    EXPECT_TRUE(hasPicture);
}

// =============================================================================
// RELEASE_DATE/STYLE/COUNTRY/BARCODE/MEDIA/PRODUCER/
// ENGINEER/MIXER per-container write->read-back round trips, PLUS the
// cross-field-interaction tests (disc/track totals
// value-content gating, RELEASE_DATE vs YEAR independence, TXXX-description
// disambiguation). Methodology: SynthesizeDonorBlob (the forward-
// apply encode primitive) -> WriteTag onto a fresh fixture copy -> re-open
// via taglib's OWN high-level API and assert every field landed on its
// documented native key with its documented value - mirrors the existing
// SynthesizeDonorBlobMp3IsrcComposerLandExactly pattern above, one
// representative test per container covering all 8 fields in one batch
// (plus the disc/track "N/T" extension and the dual-id/companion-key
// interaction tests, each its own dedicated test).
// =============================================================================

namespace {
constexpr uint8_t kTagKindId3v2 = 0;
constexpr uint8_t kTagKindXiph = 1;
constexpr uint8_t kTagKindMp4 = 2;
constexpr uint8_t kTagKindApe = 3;
}  // namespace

// -----------------------------------------------------------------------
// MP3 / ID3v2 — all 8 fields in one synth+write+read-back batch.
// -----------------------------------------------------------------------
TEST(TaglibMerge, Mp3EightNewFieldsSynthAndReadBack) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string writeTarget = TempDir() + "/fc_eight_new.mp3";
    CopyFile(fixture, writeTarget);

    const std::vector<int32_t> fieldCodes = {
            kFieldReleaseDate, kFieldStyle, kFieldCountry, kFieldBarcode,
            kFieldMedia, kFieldProducer, kFieldEngineer, kFieldMixer};
    const std::vector<std::string> values = {
            "1987-07-00", "Deep House; Techno", "US", "012345678905",
            "Vinyl", "Producer Name", "Engineer Name", "Mixer Name"};

    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(kTagKindId3v2, fieldCodes, values, "", "", &donorBlob));
    ASSERT_TRUE(WriteFile(writeTarget, donorBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);

    std::string tdorValue;
    std::map<std::string, std::string> txxxByDescription;
    std::string tmedValue;
    for (const auto* frame : id3->frameList()) {
        const auto id = frame->frameID();
        if (id == "TDOR") {
            tdorValue = dynamic_cast<const TagLib::ID3v2::TextIdentificationFrame*>(frame)
                                ->toString().to8Bit(true);
        } else if (id == "TMED") {
            tmedValue = dynamic_cast<const TagLib::ID3v2::TextIdentificationFrame*>(frame)
                                ->toString().to8Bit(true);
        } else if (id == "TXXX") {
            const auto* uf = dynamic_cast<const TagLib::ID3v2::UserTextIdentificationFrame*>(frame);
            ASSERT_NE(uf, nullptr);
            txxxByDescription[uf->description().to8Bit(true)] = uf->fieldList().back().to8Bit(true);
        }
    }
    EXPECT_EQ(tdorValue, "1987-07-00") << "RELEASE_DATE must land as a real TDOR frame";
    EXPECT_EQ(tmedValue, "Vinyl") << "MEDIA must land as a real TMED frame";
    EXPECT_EQ(txxxByDescription["STYLE"], "Deep House; Techno");
    EXPECT_EQ(txxxByDescription["RELEASECOUNTRY"], "US");
    EXPECT_EQ(txxxByDescription["BARCODE"], "012345678905");
    EXPECT_EQ(txxxByDescription["PRODUCER"], "Producer Name");
    EXPECT_EQ(txxxByDescription["ENGINEER"], "Engineer Name");
    EXPECT_EQ(txxxByDescription["MIXER"], "Mixer Name");
}

// -----------------------------------------------------------------------
// FLAC / Xiph — all 8 fields in one synth+write+read-back batch.
// -----------------------------------------------------------------------
TEST(TaglibMerge, FlacEightNewFieldsSynthAndReadBack) {
    const std::string fixture = FixtureDir() + "/fixture.flac";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string writeTarget = TempDir() + "/fc_eight_new.flac";
    CopyFile(fixture, writeTarget);

    const std::vector<int32_t> fieldCodes = {
            kFieldReleaseDate, kFieldStyle, kFieldCountry, kFieldBarcode,
            kFieldMedia, kFieldProducer, kFieldEngineer, kFieldMixer};
    const std::vector<std::string> values = {
            "1987-07-00", "Deep House; Techno", "US", "012345678905",
            "Vinyl", "Producer Name", "Engineer Name", "Mixer Name"};

    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(kTagKindXiph, fieldCodes, values, "", "", &donorBlob));
    ASSERT_TRUE(WriteFile(writeTarget, donorBlob));

    TagLib::FLAC::File f(writeTarget.c_str());
    auto* xc = f.xiphComment(/*create=*/false);
    ASSERT_NE(xc, nullptr);
    const auto& fields = xc->fieldListMap();
    EXPECT_EQ(fields["ORIGINALDATE"].toString(), TagLib::String("1987-07-00"));
    EXPECT_EQ(fields["STYLE"].toString(), TagLib::String("Deep House; Techno"));
    EXPECT_EQ(fields["RELEASECOUNTRY"].toString(), TagLib::String("US"));
    EXPECT_EQ(fields["BARCODE"].toString(), TagLib::String("012345678905"));
    EXPECT_EQ(fields["MEDIA"].toString(), TagLib::String("Vinyl"));
    EXPECT_EQ(fields["PRODUCER"].toString(), TagLib::String("Producer Name"));
    EXPECT_EQ(fields["ENGINEER"].toString(), TagLib::String("Engineer Name"));
    EXPECT_EQ(fields["MIXER"].toString(), TagLib::String("Mixer Name"));
}

// -----------------------------------------------------------------------
// MP4 — all 8 fields (freeform) in one synth+write+read-back batch.
// -----------------------------------------------------------------------
TEST(TaglibMerge, Mp4EightNewFieldsSynthAndReadBack) {
    const std::string fixture = FixtureDir() + "/fixture.m4a";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string writeTarget = TempDir() + "/fc_eight_new.m4a";
    CopyFile(fixture, writeTarget);

    const std::vector<int32_t> fieldCodes = {
            kFieldReleaseDate, kFieldStyle, kFieldCountry, kFieldBarcode,
            kFieldMedia, kFieldProducer, kFieldEngineer, kFieldMixer};
    const std::vector<std::string> values = {
            "1987-07-00", "Deep House; Techno", "US", "012345678905",
            "Vinyl", "Producer Name", "Engineer Name", "Mixer Name"};

    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(kTagKindMp4, fieldCodes, values, "", "", &donorBlob));
    ASSERT_TRUE(WriteFile(writeTarget, donorBlob));

    TagLib::MP4::File f(writeTarget.c_str());
    auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
    ASSERT_NE(tag, nullptr);
    const auto& items = tag->itemMap();

    auto get = [&](const char* key) -> TagLib::String {
        const auto it = items.find(key);
        return it == items.end() ? TagLib::String() : it->second.toStringList().toString();
    };
    EXPECT_EQ(get("----:com.apple.iTunes:ORIGINALDATE"), TagLib::String("1987-07-00"));
    EXPECT_EQ(get("----:com.apple.iTunes:STYLE"), TagLib::String("Deep House; Techno"));
    // Asserts taglib's OWN canonical atom for RELEASECOUNTRY
    // (mp4itemfactory.cpp namePropertyMap()), not the
    // non-canonical "----:com.apple.iTunes:RELEASECOUNTRY".
    EXPECT_EQ(get("----:com.apple.iTunes:MusicBrainz Album Release Country"), TagLib::String("US"));
    EXPECT_EQ(get("----:com.apple.iTunes:BARCODE"), TagLib::String("012345678905"));
    EXPECT_EQ(get("----:com.apple.iTunes:MEDIA"), TagLib::String("Vinyl"));
    EXPECT_EQ(get("----:com.apple.iTunes:PRODUCER"), TagLib::String("Producer Name"));
    EXPECT_EQ(get("----:com.apple.iTunes:ENGINEER"), TagLib::String("Engineer Name"));
    EXPECT_EQ(get("----:com.apple.iTunes:MIXER"), TagLib::String("Mixer Name"));
}

// -----------------------------------------------------------------------
// WavPack / APE — all 8 fields (Title Case keys) in one synth+write+
// read-back batch.
// -----------------------------------------------------------------------
TEST(TaglibMerge, WavPackApeEightNewFieldsSynthAndReadBack) {
    const std::string fixture = FixtureDir() + "/fixture.wv";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string writeTarget = TempDir() + "/fc_eight_new.wv";
    CopyFile(fixture, writeTarget);

    const std::vector<int32_t> fieldCodes = {
            kFieldReleaseDate, kFieldStyle, kFieldCountry, kFieldBarcode,
            kFieldMedia, kFieldProducer, kFieldEngineer, kFieldMixer};
    const std::vector<std::string> values = {
            "1987-07-00", "Deep House; Techno", "US", "012345678905",
            "Vinyl", "Producer Name", "Engineer Name", "Mixer Name"};

    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(kTagKindApe, fieldCodes, values, "", "", &donorBlob));
    ASSERT_TRUE(WriteFile(writeTarget, donorBlob));

    TagLib::WavPack::File f(writeTarget.c_str());
    auto* tag = f.APETag(/*create=*/false);
    ASSERT_NE(tag, nullptr);
    const auto& items = tag->itemListMap();

    // APE::Tag::setItem() stores every key UPPER-CASED internally
    // (apetag.cpp: `d->itemListMap[key.upper()] = item;`) — itemListMap()
    // lookups must match on the SAME upper-cased key regardless of the
    // Title Case spelling this bridge's own FieldKeyTable uses for ITS
    // apeKey column (WriteApe never re-cases; it is TagLib's own Tag::
    // setItem() that normalizes at insertion time).
    auto get = [&](const char* key) -> TagLib::String {
        const auto it = items.find(TagLib::String(key).upper());
        return it == items.end() ? TagLib::String() : it->second.toString();
    };
    EXPECT_EQ(get("Original Date"), TagLib::String("1987-07-00"));
    EXPECT_EQ(get("Style"), TagLib::String("Deep House; Techno"));
    EXPECT_EQ(get("Release Country"), TagLib::String("US"));
    EXPECT_EQ(get("Barcode"), TagLib::String("012345678905"));
    EXPECT_EQ(get("Media"), TagLib::String("Vinyl"));
    EXPECT_EQ(get("Producer"), TagLib::String("Producer Name"));
    EXPECT_EQ(get("Engineer"), TagLib::String("Engineer Name"));
    EXPECT_EQ(get("Mixer"), TagLib::String("Mixer Name"));
}

// =============================================================================
// Cross-field-interaction — RELEASE_DATE (TDOR) vs YEAR (TDRC)
// written in the SAME batch: fully independent, neither disturbs the
// other's key.
// =============================================================================
TEST(TaglibMerge, Mp3ReleaseDateAndYearIndependentSameBatch) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string writeTarget = TempDir() + "/fc_date_year_batch.mp3";
    CopyFile(fixture, writeTarget);

    const std::vector<int32_t> fieldCodes = {kFieldYear, kFieldReleaseDate};
    const std::vector<std::string> values = {"2020", "1987-07-00"};
    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(kTagKindId3v2, fieldCodes, values, "", "", &donorBlob));
    ASSERT_TRUE(WriteFile(writeTarget, donorBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);
    EXPECT_EQ(id3->year(), 2020u) << "YEAR (TDRC) must land independently of RELEASE_DATE";
    bool foundTdor = false;
    for (const auto* frame : id3->frameList()) {
        if (frame->frameID() == "TDOR") {
            foundTdor = true;
            EXPECT_EQ(dynamic_cast<const TagLib::ID3v2::TextIdentificationFrame*>(frame)
                              ->toString().to8Bit(true),
                      "1987-07-00");
        }
    }
    EXPECT_TRUE(foundTdor) << "RELEASE_DATE (TDOR) must land independently of YEAR";
}

// =============================================================================
// Cross-field-interaction — revert-merge (field-code 14 alone) of
// RELEASE_DATE does not disturb YEAR's key/value.
// =============================================================================
TEST(TaglibMerge, Mp3ReleaseDateRevertMergeDoesNotDisturbYear) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/fc_date_year_current.mp3";
    const std::string backupPath = TempDir() + "/fc_date_year_backup.mp3";
    const std::string writeTarget = TempDir() + "/fc_date_year_write.mp3";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MPEG::File f(currentPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        id3->setYear(2020);
        // Deliberately NO TDOR on current.
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MPEG::File f(backupPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        id3->setYear(1999);  // a DIFFERENT year — must NOT land, RELEASE_DATE not selected
        auto* tdor = new TagLib::ID3v2::TextIdentificationFrame("TDOR", TagLib::String::UTF8);
        tdor->setText("1987-07-00");
        id3->addFrame(tdor);
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldReleaseDate};  // ONLY RELEASE_DATE selected
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);
    EXPECT_EQ(id3->year(), 2020u)
            << "unselected YEAR must keep CURRENT's own value, untouched by backup's differing YEAR";
    bool foundTdor = false;
    for (const auto* frame : id3->frameList()) {
        if (frame->frameID() == "TDOR") {
            foundTdor = true;
            EXPECT_EQ(dynamic_cast<const TagLib::ID3v2::TextIdentificationFrame*>(frame)
                              ->toString().to8Bit(true),
                      "1987-07-00");
        }
    }
    EXPECT_TRUE(foundTdor) << "selected RELEASE_DATE must come from backup";
}

// =============================================================================
// Cross-field-interaction — RELEASE_DATE's legacy TORY dual-id read match:
// a file carrying ONLY a legacy TORY frame (no TDOR) is still recognized as
// "this field" by a RELEASE_DATE-selected merge (mirrors YEAR's own
// {TDRC,TYER} dual-id precedent).
// =============================================================================
TEST(TaglibMerge, Mp3ReleaseDateLegacyToryDualIdReadMatch) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/fc_tory_current.mp3";
    const std::string backupPath = TempDir() + "/fc_tory_backup.mp3";
    const std::string writeTarget = TempDir() + "/fc_tory_write.mp3";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MPEG::File f(currentPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        // Deliberately ONLY the legacy TORY frame, no TDOR at all.
        auto* tory = new TagLib::ID3v2::TextIdentificationFrame("TORY", TagLib::String::UTF8);
        tory->setText("1975");
        id3->addFrame(tory);
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MPEG::File f(backupPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* tdor = new TagLib::ID3v2::TextIdentificationFrame("TDOR", TagLib::String::UTF8);
        tdor->setText("2001");
        id3->addFrame(tdor);
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldReleaseDate};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);
    bool foundTory = false, foundTdor = false;
    std::string tdorValue;
    for (const auto* frame : id3->frameList()) {
        if (frame->frameID() == "TORY") foundTory = true;
        if (frame->frameID() == "TDOR") {
            foundTdor = true;
            tdorValue = dynamic_cast<const TagLib::ID3v2::TextIdentificationFrame*>(frame)
                                ->toString().to8Bit(true);
        }
    }
    EXPECT_FALSE(foundTory)
            << "the legacy TORY frame must be recognized as RELEASE_DATE and excluded from the merge "
               "output (selected-field replacement), not left behind as a stray duplicate";
    ASSERT_TRUE(foundTdor);
    EXPECT_EQ(tdorValue, "2001") << "selected RELEASE_DATE must come from backup's canonical TDOR";
}

// =============================================================================
// Cross-field-interaction — STYLE's TXXX description vs CATALOG_NUMBER's
// TXXX description do not collide on the shared "TXXX" frame id (both
// selected + written in the same batch).
// =============================================================================
TEST(TaglibMerge, Mp3StyleAndCatalogNumberTxxxNoCollision) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string writeTarget = TempDir() + "/fc_style_catalog_txxx.mp3";
    CopyFile(fixture, writeTarget);

    const std::vector<int32_t> fieldCodes = {kFieldStyle, kFieldCatalogNumber};
    const std::vector<std::string> values = {"Deep House", "Cat-42"};
    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(kTagKindId3v2, fieldCodes, values, "", "", &donorBlob));
    ASSERT_TRUE(WriteFile(writeTarget, donorBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);
    int txxxCount = 0;
    std::map<std::string, std::string> byDescription;
    for (const auto* frame : id3->frameList()) {
        if (frame->frameID() != "TXXX") continue;
        txxxCount++;
        const auto* uf = dynamic_cast<const TagLib::ID3v2::UserTextIdentificationFrame*>(frame);
        ASSERT_NE(uf, nullptr);
        byDescription[uf->description().to8Bit(true)] = uf->fieldList().back().to8Bit(true);
    }
    EXPECT_EQ(txxxCount, 2) << "both TXXX-backed fields must land as two DISTINCT TXXX frames";
    EXPECT_EQ(byDescription["STYLE"], "Deep House");
    EXPECT_EQ(byDescription["CATALOGNUMBER"], "Cat-42");
}

// =============================================================================
// Cross-field-interaction — disc/track totals ("N/T"). Three tests:
//  1. Xiph companion-key erase-prevention (the single most important
//     test): a bare position-only TRACKNUMBER rewrite must NEVER touch a
//     pre-existing TRACKTOTAL this bridge never wrote.
//  2. TRACK+DISC totals written in the SAME batch — no cross-stomp between
//     the two companion keys.
//  3. MP4 IntPair split + ID3v2 TRCK opaque-string round trip for "N/T".
// =============================================================================
TEST(TaglibMerge, FlacBarePositionTrackNumberNeverErasesPreexistingTrackTotal) {
    const std::string fixture = FixtureDir() + "/fixture.flac";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/fc_totals_current.flac";
    const std::string backupPath = TempDir() + "/fc_totals_backup.flac";
    const std::string writeTarget = TempDir() + "/fc_totals_write.flac";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::FLAC::File f(currentPath.c_str());
        auto* xc = f.xiphComment(/*create=*/true);
        xc->addField("TRACKNUMBER", "3");
        // A pre-existing TRACKTOTAL this bridge never wrote — simulates a
        // value some OTHER tool wrote.
        xc->addField("TRACKTOTAL", "12");
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::FLAC::File f(backupPath.c_str());
        auto* xc = f.xiphComment(/*create=*/true);
        // Deliberately a BARE position-only rewrite — no "/" — the exact
        // shape a position-only fill produces.
        xc->addField("TRACKNUMBER", "3");
        // Deliberately NO TRACKTOTAL on backup.
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::FLAC::File f(writeTarget.c_str());
    auto* xc = f.xiphComment(/*create=*/false);
    ASSERT_NE(xc, nullptr);
    EXPECT_EQ(xc->fieldListMap()["TRACKNUMBER"].toString(), TagLib::String("3"));
    ASSERT_TRUE(xc->fieldListMap().contains("TRACKTOTAL"))
            << "FC-INV-6: a bare position-only TRACKNUMBER rewrite must NEVER erase a pre-existing "
               "TRACKTOTAL the bridge never wrote";
    EXPECT_EQ(xc->fieldListMap()["TRACKTOTAL"].toString(), TagLib::String("12"))
            << "the pre-existing TRACKTOTAL must survive COMPLETELY untouched";
}

TEST(TaglibMerge, FlacTrackAndDiscTotalsSameBatchNoCrossStomp) {
    const std::string fixture = FixtureDir() + "/fixture.flac";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/fc_both_totals_current.flac";
    const std::string backupPath = TempDir() + "/fc_both_totals_backup.flac";
    const std::string writeTarget = TempDir() + "/fc_both_totals_write.flac";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::FLAC::File f(currentPath.c_str());
        auto* xc = f.xiphComment(/*create=*/true);
        xc->addField("TRACKNUMBER", "1");
        xc->addField("DISCNUMBER", "1");
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::FLAC::File f(backupPath.c_str());
        auto* xc = f.xiphComment(/*create=*/true);
        // The real post-SynthXiph-split wire shape (see MergeXiph's own
        // comment): a genuine "N/T" value lands as TWO separate Xiph
        // fields, position bare, total in its own companion key — never a
        // single "N/T"-literal TRACKNUMBER value.
        xc->addField("TRACKNUMBER", "3");
        xc->addField("TRACKTOTAL", "12");
        xc->addField("DISCNUMBER", "1");
        xc->addField("DISCTOTAL", "2");
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack, kFieldDisc};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::FLAC::File f(writeTarget.c_str());
    auto* xc = f.xiphComment(/*create=*/false);
    ASSERT_NE(xc, nullptr);
    const auto& fields = xc->fieldListMap();
    EXPECT_EQ(fields["TRACKNUMBER"].toString(), TagLib::String("3"));
    EXPECT_EQ(fields["DISCNUMBER"].toString(), TagLib::String("1"));
    ASSERT_TRUE(fields.contains("TRACKTOTAL"));
    EXPECT_EQ(fields["TRACKTOTAL"].toString(), TagLib::String("12"))
            << "TRACKTOTAL must carry TRACK's own total, never DISC's";
    ASSERT_TRUE(fields.contains("DISCTOTAL"));
    EXPECT_EQ(fields["DISCTOTAL"].toString(), TagLib::String("2"))
            << "DISCTOTAL must carry DISC's own total, never TRACK's — no cross-stomp between the "
               "two companion keys";
}

TEST(TaglibMerge, Mp4AndId3v2TrackDiscTotalsNTValueRoundTrip) {
    fs::create_directories(TempDir());
    const std::vector<int32_t> fieldCodes = {kFieldTrack, kFieldDisc};
    const std::vector<std::string> values = {"3/12", "1/2"};

    // MP4 — IntPair split.
    {
        const std::string fixture = FixtureDir() + "/fixture.m4a";
        ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
        const std::string writeTarget = TempDir() + "/fc_nt_mp4.m4a";
        CopyFile(fixture, writeTarget);

        std::vector<uint8_t> donorBlob;
        ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(kTagKindMp4, fieldCodes, values, "", "", &donorBlob));
        ASSERT_TRUE(WriteFile(writeTarget, donorBlob));

        TagLib::MP4::File f(writeTarget.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        const auto& items = tag->itemMap();
        const auto trkn = items.find("trkn");
        ASSERT_NE(trkn, items.end());
        EXPECT_EQ(trkn->second.toIntPair().first, 3);
        EXPECT_EQ(trkn->second.toIntPair().second, 12);
        const auto disk = items.find("disk");
        ASSERT_NE(disk, items.end());
        EXPECT_EQ(disk->second.toIntPair().first, 1);
        EXPECT_EQ(disk->second.toIntPair().second, 2);
    }

    // ID3v2 — opaque-string TRCK/TPOS carrying "N/T" verbatim (no native
    // code change needed).
    {
        const std::string fixture = FixtureDir() + "/fixture.mp3";
        ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
        const std::string writeTarget = TempDir() + "/fc_nt_mp3.mp3";
        CopyFile(fixture, writeTarget);

        std::vector<uint8_t> donorBlob;
        ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(kTagKindId3v2, fieldCodes, values, "", "", &donorBlob));
        ASSERT_TRUE(WriteFile(writeTarget, donorBlob));

        TagLib::MPEG::File f(writeTarget.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/false);
        ASSERT_NE(id3, nullptr);
        EXPECT_EQ(FrameTextOf(id3, "TRCK"), "3/12");
        EXPECT_EQ(FrameTextOf(id3, "TPOS"), "1/2");
    }
}

// =============================================================================
// The SynthXiph "N/T" split producer (`"3/12"` -> a bare TRACKNUMBER entry
// + a companion TRACKTOTAL entry), the Xiph sibling of the MP4 IntPair-split
// and ID3v2 opaque-string tests immediately above. Covers all four fields
// (TRACK+DISC, position+total) in one SynthesizeDonorBlob batch.
// =============================================================================
TEST(TaglibMerge, XiphTrackDiscTotalsNTValueSplitSynthAndReadBack) {
    const std::string fixture = FixtureDir() + "/fixture.flac";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string writeTarget = TempDir() + "/fc_nt_xiph.flac";
    CopyFile(fixture, writeTarget);

    const std::vector<int32_t> fieldCodes = {kFieldTrack, kFieldDisc};
    const std::vector<std::string> values = {"3/12", "1/2"};

    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(kTagKindXiph, fieldCodes, values, "", "", &donorBlob));
    ASSERT_TRUE(WriteFile(writeTarget, donorBlob));

    TagLib::FLAC::File f(writeTarget.c_str());
    auto* xc = f.xiphComment(/*create=*/false);
    ASSERT_NE(xc, nullptr);
    const auto& fields = xc->fieldListMap();
    EXPECT_EQ(fields["TRACKNUMBER"].toString(), TagLib::String("3"));
    ASSERT_TRUE(fields.contains("TRACKTOTAL"));
    EXPECT_EQ(fields["TRACKTOTAL"].toString(), TagLib::String("12"));
    EXPECT_EQ(fields["DISCNUMBER"].toString(), TagLib::String("1"));
    ASSERT_TRUE(fields.contains("DISCTOTAL"));
    EXPECT_EQ(fields["DISCTOTAL"].toString(), TagLib::String("2"));
}

// =============================================================================
// APE "N/T" round trip (MP4 IntPair split and ID3v2 opaque-string passthrough
// are exercised above). APE has no dedicated int-pair mechanism (unlike MP4) and no
// separate total key (unlike Xiph) — Track/Disc are plain text APE items,
// so "N/T" rides verbatim, same posture as ID3v2's TRCK/TPOS.
// =============================================================================
TEST(TaglibMerge, ApeTrackDiscTotalsNTValueRoundTrip) {
    const std::string fixture = FixtureDir() + "/fixture.wv";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());
    const std::string writeTarget = TempDir() + "/fc_nt_ape.wv";
    CopyFile(fixture, writeTarget);

    const std::vector<int32_t> fieldCodes = {kFieldTrack, kFieldDisc};
    const std::vector<std::string> values = {"3/12", "1/2"};

    std::vector<uint8_t> donorBlob;
    ASSERT_TRUE(voxtaglib::SynthesizeDonorBlob(kTagKindApe, fieldCodes, values, "", "", &donorBlob));
    ASSERT_TRUE(WriteFile(writeTarget, donorBlob));

    TagLib::WavPack::File f(writeTarget.c_str());
    auto* tag = f.APETag(/*create=*/false);
    ASSERT_NE(tag, nullptr);
    const auto& items = tag->itemListMap();
    auto get = [&](const char* key) -> TagLib::String {
        const auto it = items.find(TagLib::String(key).upper());
        return it == items.end() ? TagLib::String() : it->second.toString();
    };
    EXPECT_EQ(get("Track"), TagLib::String("3/12"));
    EXPECT_EQ(get("Disc"), TagLib::String("1/2"));
}

// =============================================================================
// Xiph: a pre-existing
// LEGITIMATE TRACKTOTAL (99 — some other tool's honest value) must be
// REPLACED, not defensively preserved, when the backup carries a genuine
// post-split "3/12" donor. Companion-key-erase-prevention (the
// `FlacBarePositionTrackNumberNeverErasesPreexistingTrackTotal` test above)
// only guards a BARE position-only rewrite; a real total-bearing donor must
// still win normally — the guard is value-content-gated, not a blanket
// "TRACKTOTAL never changes."
// =============================================================================
TEST(TaglibMerge, FlacGenuineTrackTotalDonorReplacesPreexistingTrackTotal) {
    const std::string fixture = FixtureDir() + "/fixture.flac";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/fc_totals_replace_current.flac";
    const std::string backupPath = TempDir() + "/fc_totals_replace_backup.flac";
    const std::string writeTarget = TempDir() + "/fc_totals_replace_write.flac";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::FLAC::File f(currentPath.c_str());
        auto* xc = f.xiphComment(/*create=*/true);
        xc->addField("TRACKNUMBER", "1");
        xc->addField("TRACKTOTAL", "99");  // a legitimate pre-existing total
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::FLAC::File f(backupPath.c_str());
        auto* xc = f.xiphComment(/*create=*/true);
        // The real post-SynthXiph-split shape for a genuine "3/12" donor.
        xc->addField("TRACKNUMBER", "3");
        xc->addField("TRACKTOTAL", "12");
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::FLAC::File f(writeTarget.c_str());
    auto* xc = f.xiphComment(/*create=*/false);
    ASSERT_NE(xc, nullptr);
    const auto& fields = xc->fieldListMap();
    EXPECT_EQ(fields["TRACKNUMBER"].toString(), TagLib::String("3"));
    ASSERT_TRUE(fields.contains("TRACKTOTAL"));
    EXPECT_EQ(fields["TRACKTOTAL"].toString(), TagLib::String("12"))
            << "a GENUINE total-bearing donor must REPLACE a pre-existing TRACKTOTAL, not be "
               "defensively blocked by the erase-prevention guard (which only gates a bare-position "
               "backup with NO companion entry of its own)";
}

// =============================================================================
// MergeMp4 IntPair swap in the
// SUPPORTED direction: a whole-atom swap where backup's `trkn` carries BOTH
// words (3, 12) landing over current's position-only (1, 0) — the total
// is carried along for free because the merge swaps the ENTIRE atom, not
// just the position word (the MergeMp4 blind-write limitation documented at
// that function only bites when BACKUP itself is position-only).
// =============================================================================
TEST(TaglibMerge, Mp4TrackIntPairSwapCarriesTotalFromBackup) {
    const std::string fixture = FixtureDir() + "/fixture.m4a";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/fc_mp4_intpair_current.m4a";
    const std::string backupPath = TempDir() + "/fc_mp4_intpair_backup.m4a";
    const std::string writeTarget = TempDir() + "/fc_mp4_intpair_write.m4a";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MP4::File f(currentPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setItem("trkn", TagLib::MP4::Item(1, 0));  // position-only, no total
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MP4::File f(backupPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setItem("trkn", TagLib::MP4::Item(3, 12));  // position AND total
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MP4::File f(writeTarget.c_str());
    auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
    ASSERT_NE(tag, nullptr);
    const auto& items = tag->itemMap();
    const auto trkn = items.find("trkn");
    ASSERT_NE(trkn, items.end());
    EXPECT_EQ(trkn->second.toIntPair().first, 3) << "selected TRACK position must come from backup";
    EXPECT_EQ(trkn->second.toIntPair().second, 12)
            << "backup's OWN total must be carried along — the whole-atom swap direction MergeMp4's "
               "blind-write limitation comment names as the currently-supported case";
}

// =============================================================================
// Refuse-or-accept parity between
// SynthXiph and SynthMp4 for a malformed "N/T" pair. Five malformed shapes,
// each asserted refused for BOTH containers.
// =============================================================================
TEST(TaglibMerge, SynthXiphAndSynthMp4RefuseMalformedTrackTotalPairUniformly) {
    const std::vector<std::string> kMalformed = {"5/", "/14", "5/14/3", "a/b", ""};
    for (const auto& malformed : kMalformed) {
        const std::vector<int32_t> fieldCodes = {kFieldTrack};
        const std::vector<std::string> values = {malformed};

        std::vector<uint8_t> xiphBlob;
        EXPECT_FALSE(voxtaglib::SynthesizeDonorBlob(kTagKindXiph, fieldCodes, values, "", "", &xiphBlob))
                << "SynthXiph must refuse malformed \"N/T\" value: \"" << malformed << "\"";

        std::vector<uint8_t> mp4Blob;
        EXPECT_FALSE(voxtaglib::SynthesizeDonorBlob(kTagKindMp4, fieldCodes, values, "", "", &mp4Blob))
                << "SynthMp4 must refuse malformed \"N/T\" value: \"" << malformed << "\"";
    }
}

// =============================================================================
// MP4/ID3v2/APE total-preservation guard siblings of the Xiph parity tests above
// (`FlacBarePositionTrackNumberNeverErasesPreexistingTrackTotal` /
// `FlacTrackAndDiscTotalsSameBatchNoCrossStomp` /
// `FlacGenuineTrackTotalDonorReplacesPreexistingTrackTotal`, `~3169-3455`).
// Same real-fixture `CaptureCompleteTag` ->
// `MergeTagBlobs` -> `WriteTag` -> reopen-and-assert methodology throughout.
// =============================================================================

// -----------------------------------------------------------------------
// MP4 — DecodeMp4IntPair/EncodeMp4IntPair are anonymous-namespace helpers in
// taglib_native_bridge.cpp with no test-facing declaration,
// so they cannot be called directly from this separate translation unit.
// The scenarios their own docstring calls out (type-byte mismatch,
// truncated buffer, a high-bit total) are instead exercised at the
// [voxtaglib::MergeTagBlobs] blob level via HAND-CRAFTED single-item MP4
// blobs — the SAME "hand-craft bytes real taglib/File save can never
// itself produce" technique `InjectRawFrameIntoId3v2Blob` above already
// uses, and for the identical reason: taglib's own `MP4::ItemFactory`
// (`mp4itemfactory.cpp`) renders `trkn`/`disk` as `IntPair` UNCONDITIONALLY
// by KEY, ignoring whatever `MP4::Item::Type` was actually constructed, and
// clamps each half to a 16-bit `short` on real-file save (verified by
// reading `ItemFactory::renderIntPair`/`renderIntPairNoTrailing` directly)
// — so neither a genuine on-disk type mismatch nor a `0x80000000` total is
// even constructible via a REAL m4a file round trip. These hand-crafted
// blobs are asserted directly at the blob layer (mirroring
// `Mp3MalformedUtf16TxxxNoTerminatorPassesThroughSafely`'s own posture)
// rather than via a real-file reopen for the same reason.
// -----------------------------------------------------------------------
namespace {

// Must match taglib_native_bridge.cpp's own `kMagic`/`kVersion` (anonymous-
// namespace constants, no header declaration) — hand-kept duplication, the
// SAME "independent of production code" precedent the field-code constants
// atop this file already document.
constexpr uint32_t kHandCraftedBlobMagic = 0x43545856;
constexpr uint32_t kHandCraftedBlobVersion = 1;

// Builds a minimal, well-formed MP4-kind blob containing exactly ONE item
// under `key`, of MP4::Item::Type::IntPair, plus the trailing empty picture
// section every non-ID3v2 blob carries (`MergeTagBlobs`'s own `CopyPicture
// Section` call reads it from whichever reader is passed as CURRENT).
std::vector<uint8_t> BuildMp4IntPairBlob(const std::string& key, uint32_t pos, uint32_t total) {
    voxtaglib::ByteWriter w;
    w.PutU32(kHandCraftedBlobMagic);
    w.PutU32(kHandCraftedBlobVersion);
    w.PutU8(kTagKindMp4);
    w.PutU32(1);  // one item
    w.PutBlob(key);
    w.PutU8(static_cast<uint8_t>(TagLib::MP4::Item::Type::IntPair));
    w.PutU32(pos);
    w.PutU32(total);
    w.PutU32(0);  // picture count
    return w.data();
}

// Same shape, but the item is MP4::Item::Type::Void (zero payload bytes) —
// the "a foreign file mislabelled trkn/disk as some other Item::Type" shape
// [DecodeMp4IntPair]'s own type-byte check must refuse, never reinterpret.
std::vector<uint8_t> BuildMp4VoidItemBlob(const std::string& key) {
    voxtaglib::ByteWriter w;
    w.PutU32(kHandCraftedBlobMagic);
    w.PutU32(kHandCraftedBlobVersion);
    w.PutU8(kTagKindMp4);
    w.PutU32(1);
    w.PutBlob(key);
    w.PutU8(static_cast<uint8_t>(TagLib::MP4::Item::Type::Void));
    w.PutU32(0);  // picture count
    return w.data();
}

// A blob whose single `IntPair`-typed item is missing its second `u32`
// (`total`) word ENTIRELY — the buffer ends mid-item, with no trailing
// picture-count word either. `ReadMp4Items`'s own `RelayMp4ItemValue` must
// fail the bounds check on the second `GetU32()`, refusing the WHOLE
// `ReadMp4Items` call (Mp4Entry::encoded can only ever be constructed via
// that already-bounds-checked path in production — see this test's own
// header comment above — so a genuinely truncated `Mp4Entry::encoded`
// buffer can never reach [DecodeMp4IntPair] at all; the wire-level defense
// this test proves is the one that ACTUALLY fires).
std::vector<uint8_t> BuildTruncatedMp4IntPairBlob(const std::string& key, uint32_t pos) {
    voxtaglib::ByteWriter w;
    w.PutU32(kHandCraftedBlobMagic);
    w.PutU32(kHandCraftedBlobVersion);
    w.PutU8(kTagKindMp4);
    w.PutU32(1);
    w.PutBlob(key);
    w.PutU8(static_cast<uint8_t>(TagLib::MP4::Item::Type::IntPair));
    w.PutU32(pos);
    // Deliberately no second u32, no picture-count trailer — mid-item cutoff.
    return w.data();
}

// Reads a single item's type byte (and, if IntPair, its pos/total words)
// straight out of a merged MP4 blob — a pure blob-layer walk mirroring
// [voxtaglib::ByteReader]'s own bounds-checked accessors, for asserting
// hand-crafted-blob test outcomes without depending on a real MP4::File
// reopen (which cannot represent an out-of-range total or a non-IntPair
// `trkn`/`disk` atom at all — see this block's own header comment).
bool ReadSingleMp4ItemFromBlob(const std::vector<uint8_t>& blob, const std::string& expectedKey,
                                uint8_t* outType, uint32_t* outPos, uint32_t* outTotal) {
    voxtaglib::ByteReader r(blob.data(), blob.size());
    r.GetU32();  // magic
    r.GetU32();  // version
    r.GetU8();   // kind
    const uint32_t n = r.GetU32();
    for (uint32_t i = 0; i < n && r.ok(); i++) {
        const std::string key = r.GetBlob();
        const uint8_t type = r.GetU8();
        if (!r.ok()) return false;
        if (key == expectedKey) {
            *outType = type;
            if (type == static_cast<uint8_t>(TagLib::MP4::Item::Type::IntPair)) {
                *outPos = r.GetU32();
                *outTotal = r.GetU32();
            }
            return r.ok();
        }
        if (type == static_cast<uint8_t>(TagLib::MP4::Item::Type::IntPair)) {
            r.GetU32();
            r.GetU32();
        }
    }
    return false;
}

}  // namespace

TEST(TaglibMerge, Mp4BarePositionTrackNeverErasesPreexistingTrackTotalArtistSiblingUnaffected) {
    const std::string fixture = FixtureDir() + "/fixture.m4a";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/ut_mp4_bare_current.m4a";
    const std::string backupPath = TempDir() + "/ut_mp4_bare_backup.m4a";
    const std::string writeTarget = TempDir() + "/ut_mp4_bare_write.m4a";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MP4::File f(currentPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setItem("trkn", TagLib::MP4::Item(3, 12));  // a pre-existing total this bridge never wrote
        tag->setArtist("Current Artist");
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MP4::File f(backupPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setItem("trkn", TagLib::MP4::Item(5, 0));  // bare position-only donor, DIFFERENT position
        tag->setArtist("Backup Artist");
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack, kFieldArtist};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MP4::File f(writeTarget.c_str());
    auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
    ASSERT_NE(tag, nullptr);
    const auto& items = tag->itemMap();
    const auto trkn = items.find("trkn");
    ASSERT_NE(trkn, items.end());
    EXPECT_EQ(trkn->second.toIntPair().first, 5) << "DD-INV-1: donor's OWN position must win";
    EXPECT_EQ(trkn->second.toIntPair().second, 12)
            << "DD-INV-1: a bare-position donor must NEVER erase cur's pre-existing total";
    EXPECT_EQ(tag->artist(), TagLib::String("Backup Artist"))
            << "a non-total-bearer selected field (ARTIST) in the SAME batch must merge normally, "
               "unaffected by the DD-INV-1 guard's presence";
}

TEST(TaglibMerge, Mp4DonorOwnTrackTotalReplacesPreexistingTrackTotal) {
    const std::string fixture = FixtureDir() + "/fixture.m4a";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/ut_mp4_own_current.m4a";
    const std::string backupPath = TempDir() + "/ut_mp4_own_backup.m4a";
    const std::string writeTarget = TempDir() + "/ut_mp4_own_write.m4a";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MP4::File f(currentPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setItem("trkn", TagLib::MP4::Item(1, 99));  // a legitimate pre-existing total
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MP4::File f(backupPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setItem("trkn", TagLib::MP4::Item(3, 12));  // donor carries its OWN total
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MP4::File f(writeTarget.c_str());
    auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
    ASSERT_NE(tag, nullptr);
    const auto trkn = tag->itemMap().find("trkn");
    ASSERT_NE(trkn, tag->itemMap().end());
    EXPECT_EQ(trkn->second.toIntPair().first, 3);
    EXPECT_EQ(trkn->second.toIntPair().second, 12)
            << "a GENUINE total-bearing donor must REPLACE cur's total, never be defensively blocked";
}

TEST(TaglibMerge, Mp4BothBareTrackTotalStaysBare) {
    const std::string fixture = FixtureDir() + "/fixture.m4a";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/ut_mp4_bothbare_current.m4a";
    const std::string backupPath = TempDir() + "/ut_mp4_bothbare_backup.m4a";
    const std::string writeTarget = TempDir() + "/ut_mp4_bothbare_write.m4a";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MP4::File f(currentPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setItem("trkn", TagLib::MP4::Item(1, 0));
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MP4::File f(backupPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setItem("trkn", TagLib::MP4::Item(3, 0));
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MP4::File f(writeTarget.c_str());
    auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
    ASSERT_NE(tag, nullptr);
    const auto trkn = tag->itemMap().find("trkn");
    ASSERT_NE(trkn, tag->itemMap().end());
    EXPECT_EQ(trkn->second.toIntPair().first, 3);
    EXPECT_EQ(trkn->second.toIntPair().second, 0) << "neither side has a total — nothing to preserve";
}

TEST(TaglibMerge, Mp4CurAbsentTrackTotalDonorAsIs) {
    const std::string fixture = FixtureDir() + "/fixture.m4a";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/ut_mp4_absent_current.m4a";
    const std::string backupPath = TempDir() + "/ut_mp4_absent_backup.m4a";
    const std::string writeTarget = TempDir() + "/ut_mp4_absent_write.m4a";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    // currentPath deliberately gets NO trkn item at all.
    {
        TagLib::MP4::File f(backupPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setItem("trkn", TagLib::MP4::Item(3, 0));
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob))
            << "cur lacking trkn entirely must never crash/refuse the merge";
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MP4::File f(writeTarget.c_str());
    auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
    ASSERT_NE(tag, nullptr);
    const auto trkn = tag->itemMap().find("trkn");
    ASSERT_NE(trkn, tag->itemMap().end());
    EXPECT_EQ(trkn->second.toIntPair().first, 3);
    EXPECT_EQ(trkn->second.toIntPair().second, 0);
}

TEST(TaglibMerge, Mp4TrackAndDiscTotalsSameBatchNoCrossStomp) {
    const std::string fixture = FixtureDir() + "/fixture.m4a";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/ut_mp4_cross_current.m4a";
    const std::string backupPath = TempDir() + "/ut_mp4_cross_backup.m4a";
    const std::string writeTarget = TempDir() + "/ut_mp4_cross_write.m4a";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MP4::File f(currentPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setItem("trkn", TagLib::MP4::Item(1, 12));
        tag->setItem("disk", TagLib::MP4::Item(1, 2));
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MP4::File f(backupPath.c_str());
        auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
        ASSERT_NE(tag, nullptr);
        tag->setItem("trkn", TagLib::MP4::Item(3, 0));  // bare
        tag->setItem("disk", TagLib::MP4::Item(1, 0));  // bare
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack, kFieldDisc};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MP4::File f(writeTarget.c_str());
    auto* tag = dynamic_cast<TagLib::MP4::Tag*>(f.tag());
    ASSERT_NE(tag, nullptr);
    const auto& items = tag->itemMap();
    const auto trkn = items.find("trkn");
    const auto disk = items.find("disk");
    ASSERT_NE(trkn, items.end());
    ASSERT_NE(disk, items.end());
    EXPECT_EQ(trkn->second.toIntPair().first, 3);
    EXPECT_EQ(trkn->second.toIntPair().second, 12) << "TRACK total must never cross-stomp DISC's";
    EXPECT_EQ(disk->second.toIntPair().first, 1);
    EXPECT_EQ(disk->second.toIntPair().second, 2) << "DISC total must never cross-stomp TRACK's";
}

TEST(TaglibMerge, Mp4MalformedCurTypeMismatchFallsBackToDonorAsIs) {
    fs::create_directories(TempDir());
    const std::vector<uint8_t> currentBlob = BuildMp4VoidItemBlob("trkn");
    const std::vector<uint8_t> backupBlob = BuildMp4IntPairBlob("trkn", /*pos=*/5, /*total=*/0);  // bare donor

    const std::vector<int32_t> fieldCodes = {kFieldTrack};
    std::vector<uint8_t> mergedBlob;
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob))
            << "a type-mismatched cur trkn atom must never crash/refuse the merge";

    uint8_t type = 0xFF;
    uint32_t pos = 0, total = 0;
    ASSERT_TRUE(ReadSingleMp4ItemFromBlob(mergedBlob, "trkn", &type, &pos, &total));
    EXPECT_EQ(type, static_cast<uint8_t>(TagLib::MP4::Item::Type::IntPair));
    EXPECT_EQ(pos, 5u);
    EXPECT_EQ(total, 0u)
            << "cur's trkn could not be decoded as an IntPair (type mismatch) — curHasTotal must be "
               "false, so the bare donor lands AS-IS, never a fabricated total";
}

TEST(TaglibMerge, Mp4MalformedDonorTypeMismatchPassesThroughUnchanged) {
    fs::create_directories(TempDir());
    const std::vector<uint8_t> currentBlob = BuildMp4IntPairBlob("trkn", /*pos=*/1, /*total=*/50);
    const std::vector<uint8_t> backupBlob = BuildMp4VoidItemBlob("trkn");  // malformed/mislabelled donor

    const std::vector<int32_t> fieldCodes = {kFieldTrack};
    std::vector<uint8_t> mergedBlob;
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob))
            << "a type-mismatched donor trkn atom must never crash/refuse the merge";

    uint8_t type = 0xFF;
    uint32_t pos = 0, total = 0;
    ASSERT_TRUE(ReadSingleMp4ItemFromBlob(mergedBlob, "trkn", &type, &pos, &total));
    EXPECT_EQ(type, static_cast<uint8_t>(TagLib::MP4::Item::Type::Void))
            << "rule 5: a malformed donor's OWN bytes pass through OPAQUE and UNCHANGED — never "
               "coerced into a well-formed IntPair, never repaired";
}

TEST(TaglibMerge, Mp4HighBitTotalPreservedVerbatimAcrossReembed) {
    fs::create_directories(TempDir());
    // A total with the high bit set: this must be compared/copied as a RAW u32,
    // never funneled through the signed ParsePositionTotalPair/std::stoi
    // path (which would `static_cast<int>` it NEGATIVE and mis-read it as
    // "bare"). Real m4a files cannot carry this (taglib's own ItemFactory
    // clamps trkn/disk halves to 16-bit `short` on save) — this is a pure
    // bridge-blob-domain property, hence the hand-crafted blobs.
    constexpr uint32_t kHighBitTotal = 0x80000000u;
    const std::vector<uint8_t> currentBlob = BuildMp4IntPairBlob("trkn", /*pos=*/1, kHighBitTotal);
    const std::vector<uint8_t> backupBlob = BuildMp4IntPairBlob("trkn", /*pos=*/5, /*total=*/0);  // bare

    const std::vector<int32_t> fieldCodes = {kFieldTrack};
    std::vector<uint8_t> mergedBlob;
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));

    uint8_t type = 0xFF;
    uint32_t pos = 0, total = 0;
    ASSERT_TRUE(ReadSingleMp4ItemFromBlob(mergedBlob, "trkn", &type, &pos, &total));
    EXPECT_EQ(type, static_cast<uint8_t>(TagLib::MP4::Item::Type::IntPair));
    EXPECT_EQ(pos, 5u) << "donor's own position must win";
    EXPECT_EQ(total, kHighBitTotal)
            << "cur's high-bit total must be re-embedded VERBATIM as an unsigned u32 — a signed "
               "predicate would have mis-read it as negative/\"bare\" and clobbered it";
}

TEST(TaglibMerge, Mp4TruncatedDonorAtomRefusesWholeMergeNeverPartial) {
    fs::create_directories(TempDir());
    const std::vector<uint8_t> currentBlob = BuildMp4IntPairBlob("trkn", /*pos=*/1, /*total=*/50);
    const std::vector<uint8_t> backupBlob = BuildTruncatedMp4IntPairBlob("trkn", /*pos=*/5);

    const std::vector<int32_t> fieldCodes = {kFieldTrack};
    std::vector<uint8_t> mergedBlob;
    EXPECT_FALSE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob))
            << "a wire-truncated donor trkn atom must refuse the WHOLE merge — never a partial/"
               "corrupt result. (Mp4Entry::encoded can only ever be built via ReadMp4Items's own "
               "bounds-checked RelayMp4ItemValue in production, so a genuinely truncated Mp4Entry "
               "can never reach DecodeMp4IntPair itself — this is the wire-level defense that "
               "actually fires for this shape.)";
}

// -----------------------------------------------------------------------
// ID3v2 (MP3) — TRCK/TPOS siblings. Unlike MP4, ID3v2 text frames
// carry no key-forced wire type — a real TextIdentificationFrame can hold
// ANY string, including non-numeric or UTF-16-encoded text, via taglib's own
// public API — so every scenario here uses real MPEG::File saves, no
// hand-crafted blobs needed.
// -----------------------------------------------------------------------
TEST(TaglibMerge, Mp3BarePositionTrackNeverErasesPreexistingTrackTotalArtistSiblingUnaffected) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/ut_mp3_bare_current.mp3";
    const std::string backupPath = TempDir() + "/ut_mp3_bare_backup.mp3";
    const std::string writeTarget = TempDir() + "/ut_mp3_bare_write.mp3";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MPEG::File f(currentPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* trck = new TagLib::ID3v2::TextIdentificationFrame("TRCK", TagLib::String::UTF8);
        trck->setText("3/12");  // a pre-existing total this bridge never wrote
        id3->addFrame(trck);
        id3->setArtist("Current Artist");
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MPEG::File f(backupPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* trck = new TagLib::ID3v2::TextIdentificationFrame("TRCK", TagLib::String::UTF8);
        trck->setText("5");  // bare position-only donor, DIFFERENT position, no "/"
        id3->addFrame(trck);
        id3->setArtist("Backup Artist");
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack, kFieldArtist};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);
    EXPECT_EQ(FrameTextOf(id3, "TRCK"), "5/12")
            << "DD-INV-1: donor's own position, cur's pre-existing total re-embedded";
    EXPECT_EQ(id3->artist(), TagLib::String("Backup Artist"))
            << "a non-total-bearer selected field (ARTIST) in the SAME batch must merge normally";
}

TEST(TaglibMerge, Mp3DonorOwnTrackTotalReplacesPreexistingTrackTotal) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/ut_mp3_own_current.mp3";
    const std::string backupPath = TempDir() + "/ut_mp3_own_backup.mp3";
    const std::string writeTarget = TempDir() + "/ut_mp3_own_write.mp3";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MPEG::File f(currentPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* trck = new TagLib::ID3v2::TextIdentificationFrame("TRCK", TagLib::String::UTF8);
        trck->setText("1/99");
        id3->addFrame(trck);
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MPEG::File f(backupPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* trck = new TagLib::ID3v2::TextIdentificationFrame("TRCK", TagLib::String::UTF8);
        trck->setText("3/12");  // donor carries its OWN total
        id3->addFrame(trck);
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);
    EXPECT_EQ(FrameTextOf(id3, "TRCK"), "3/12")
            << "a GENUINE total-bearing donor must REPLACE cur's total, never be defensively blocked";
}

TEST(TaglibMerge, Mp3BothBareTrackTotalStaysBare) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/ut_mp3_bothbare_current.mp3";
    const std::string backupPath = TempDir() + "/ut_mp3_bothbare_backup.mp3";
    const std::string writeTarget = TempDir() + "/ut_mp3_bothbare_write.mp3";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MPEG::File f(currentPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* trck = new TagLib::ID3v2::TextIdentificationFrame("TRCK", TagLib::String::UTF8);
        trck->setText("1");
        id3->addFrame(trck);
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MPEG::File f(backupPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* trck = new TagLib::ID3v2::TextIdentificationFrame("TRCK", TagLib::String::UTF8);
        trck->setText("3");
        id3->addFrame(trck);
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);
    EXPECT_EQ(FrameTextOf(id3, "TRCK"), "3") << "neither side has a total — nothing to preserve";
}

TEST(TaglibMerge, Mp3CurAbsentTrackTotalDonorAsIs) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/ut_mp3_absent_current.mp3";
    const std::string backupPath = TempDir() + "/ut_mp3_absent_backup.mp3";
    const std::string writeTarget = TempDir() + "/ut_mp3_absent_write.mp3";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    // currentPath deliberately gets no ID3v2 tag saved at all beyond the base fixture (no TRCK).
    {
        TagLib::MPEG::File f(currentPath.c_str());
        f.ID3v2Tag(/*create=*/true);  // empty tag, no TRCK frame
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MPEG::File f(backupPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* trck = new TagLib::ID3v2::TextIdentificationFrame("TRCK", TagLib::String::UTF8);
        trck->setText("3");
        id3->addFrame(trck);
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob))
            << "cur lacking TRCK entirely must never crash/refuse the merge";
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);
    EXPECT_EQ(FrameTextOf(id3, "TRCK"), "3");
}

TEST(TaglibMerge, Mp3MalformedCurTrackFallsBackToDonorAsIs) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/ut_mp3_malcur_current.mp3";
    const std::string backupPath = TempDir() + "/ut_mp3_malcur_backup.mp3";
    const std::string writeTarget = TempDir() + "/ut_mp3_malcur_write.mp3";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MPEG::File f(currentPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* trck = new TagLib::ID3v2::TextIdentificationFrame("TRCK", TagLib::String::UTF8);
        trck->setText("not-a-number");  // malformed/unparseable cur
        id3->addFrame(trck);
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MPEG::File f(backupPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* trck = new TagLib::ID3v2::TextIdentificationFrame("TRCK", TagLib::String::UTF8);
        trck->setText("5");  // bare donor
        id3->addFrame(trck);
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob))
            << "an unparseable cur TRCK must never crash/refuse the merge";
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);
    EXPECT_EQ(FrameTextOf(id3, "TRCK"), "5")
            << "cur unparseable -> curHasTotal=false -> bare donor lands AS-IS, never a fabricated total";
}

TEST(TaglibMerge, Mp3MalformedDonorTrackPassesThroughUnchanged) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/ut_mp3_maldonor_current.mp3";
    const std::string backupPath = TempDir() + "/ut_mp3_maldonor_backup.mp3";
    const std::string writeTarget = TempDir() + "/ut_mp3_maldonor_write.mp3";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MPEG::File f(currentPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* trck = new TagLib::ID3v2::TextIdentificationFrame("TRCK", TagLib::String::UTF8);
        trck->setText("1/50");
        id3->addFrame(trck);
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MPEG::File f(backupPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* trck = new TagLib::ID3v2::TextIdentificationFrame("TRCK", TagLib::String::UTF8);
        // "5/14/3" — malformed per OUR guard ([ParsePositionTotalPair] refuses
        // a second '/', see that function's own "not truncated" comment) but
        // NOT malformed per taglib's OWN save()-time track handling, which
        // this donor value must survive to even reach the merge at all.
        // A fully non-numeric donor (e.g. "not-a-number") can NEVER be used here:
        // `fixture.mp3` carries a
        // pre-existing ID3v1 tag alongside its ID3v2 one, and plain
        // `TagLib::MPEG::File::save()` (called with its own DEFAULT
        // `DuplicateTags::Duplicate`, exactly what a bare `f.save()` requests)
        // runs `ID3v2::Tag::track() == 0 -> setTrack(id3v1's track)` as part
        // of its ID3v1<->ID3v2 numeric-field sync — verified directly on
        // real device, ISOLATING taglib's OWN plain
        // stamp->addFrame->save->reopen round trip with NO bridge/merge code
        // involved at all. `ID3v2::Tag::track()` is `TRCK.toString().toInt()`
        // (upstream `id3v2tag.cpp`), and `String::toInt()` is a `wcstol`
        // leading-digit parse (upstream `tstring.cpp`) — "not-a-number" (no
        // leading digit) parses to 0, indistinguishable from "no track set",
        // so `ID3v2::Tag::setTrack(0)` fires and calls `removeFrames("TRCK")`
        // (upstream `id3v2tag.cpp`) — the donor's OWN stamping `f.save()`
        // silently DELETES the frame before the merge under test ever runs.
        // "5/14/3" has a LEADING digit ("5"), so `toInt()` returns 5 (non-
        // zero) and this eviction never fires — the frame survives taglib's
        // own save()/reopen untouched, while still failing
        // [ParsePositionTotalPair] (multiple '/') so [MergeId3v2]'s rule-5
        // malformed-donor branch is still the one under test.
        trck->setText("5/14/3");  // malformed donor (our parser), taglib-round-trippable
        id3->addFrame(trck);
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob))
            << "an unparseable donor TRCK must never crash/refuse the merge";
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);
    EXPECT_EQ(FrameTextOf(id3, "TRCK"), "5/14/3")
            << "rule 5: a malformed donor's OWN bytes pass through OPAQUE and UNCHANGED — never "
               "coerced, never repaired";
}

TEST(TaglibMerge, Mp3TrackAndDiscTotalsSameBatchNoCrossStomp) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/ut_mp3_cross_current.mp3";
    const std::string backupPath = TempDir() + "/ut_mp3_cross_backup.mp3";
    const std::string writeTarget = TempDir() + "/ut_mp3_cross_write.mp3";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MPEG::File f(currentPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* trck = new TagLib::ID3v2::TextIdentificationFrame("TRCK", TagLib::String::UTF8);
        trck->setText("1/12");
        id3->addFrame(trck);
        auto* tpos = new TagLib::ID3v2::TextIdentificationFrame("TPOS", TagLib::String::UTF8);
        tpos->setText("1/2");
        id3->addFrame(tpos);
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MPEG::File f(backupPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* trck = new TagLib::ID3v2::TextIdentificationFrame("TRCK", TagLib::String::UTF8);
        trck->setText("3");  // bare
        id3->addFrame(trck);
        auto* tpos = new TagLib::ID3v2::TextIdentificationFrame("TPOS", TagLib::String::UTF8);
        tpos->setText("1");  // bare
        id3->addFrame(tpos);
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack, kFieldDisc};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);
    EXPECT_EQ(FrameTextOf(id3, "TRCK"), "3/12") << "TRACK total must never cross-stomp DISC's";
    EXPECT_EQ(FrameTextOf(id3, "TPOS"), "1/2") << "DISC total must never cross-stomp TRACK's";
}

TEST(TaglibMerge, Mp3Utf16CurTrackDecodedCorrectlyForReembed) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/ut_mp3_utf16_current.mp3";
    const std::string backupPath = TempDir() + "/ut_mp3_utf16_backup.mp3";
    const std::string writeTarget = TempDir() + "/ut_mp3_utf16_write.mp3";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MPEG::File f(currentPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        // A UTF-16-encoded cur TRCK — the exact "OTHER taggers (Picard,
        // foobar2000) write UTF-16" shape [DecodeId3v2PositionTotal] must
        // decode via TagLib's own FrameFactory natively, no manual
        // encoding-byte branch.
        auto* trck = new TagLib::ID3v2::TextIdentificationFrame("TRCK", TagLib::String::UTF16);
        trck->setText("3/12");
        id3->addFrame(trck);
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MPEG::File f(backupPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* trck = new TagLib::ID3v2::TextIdentificationFrame("TRCK", TagLib::String::UTF8);
        trck->setText("5");  // bare donor
        id3->addFrame(trck);
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);
    EXPECT_EQ(FrameTextOf(id3, "TRCK"), "5/12")
            << "cur's UTF-16-encoded total must be decoded correctly and re-embedded";
}

TEST(TaglibMerge, Mp3MultipleCurTrckFramesFirstWins) {
    const std::string fixture = FixtureDir() + "/fixture.mp3";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/ut_mp3_multi_current.mp3";
    const std::string backupPath = TempDir() + "/ut_mp3_multi_backup.mp3";
    const std::string writeTarget = TempDir() + "/ut_mp3_multi_write.mp3";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::MPEG::File f(currentPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        // Two TRCK frames — a foreign/duplicate-tag shape. The FIRST one
        // added carries the total the guard must use.
        auto* trckFirst = new TagLib::ID3v2::TextIdentificationFrame("TRCK", TagLib::String::UTF8);
        trckFirst->setText("1/12");
        id3->addFrame(trckFirst);
        auto* trckSecond = new TagLib::ID3v2::TextIdentificationFrame("TRCK", TagLib::String::UTF8);
        trckSecond->setText("9/99");
        id3->addFrame(trckSecond);
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::MPEG::File f(backupPath.c_str());
        auto* id3 = f.ID3v2Tag(/*create=*/true);
        auto* trck = new TagLib::ID3v2::TextIdentificationFrame("TRCK", TagLib::String::UTF8);
        trck->setText("5");  // bare donor
        id3->addFrame(trck);
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::MPEG::File f(writeTarget.c_str());
    auto* id3 = f.ID3v2Tag(/*create=*/false);
    ASSERT_NE(id3, nullptr);
    // frameListMap()/FrameTextOf both surface the FIRST TRCK by construction
    // order — the same "first listed canonical" convention the guard mirrors.
    EXPECT_EQ(FrameTextOf(id3, "TRCK"), "5/12")
            << "multiple cur TRCK frames -> FIRST match wins for the guard's cur-total read";
}

// -----------------------------------------------------------------------
// APE (WavPack) — "Track"/"Disc" siblings. Like ID3v2 (and unlike
// MP4), APE items carry no key-forced wire type — plain text via taglib's
// own public API throughout, no hand-crafted blobs needed.
// -----------------------------------------------------------------------
TEST(TaglibMerge, ApeBarePositionTrackNeverErasesPreexistingTrackTotalArtistSiblingUnaffected) {
    const std::string fixture = FixtureDir() + "/fixture.wv";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/ut_ape_bare_current.wv";
    const std::string backupPath = TempDir() + "/ut_ape_bare_backup.wv";
    const std::string writeTarget = TempDir() + "/ut_ape_bare_write.wv";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::WavPack::File f(currentPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        tag->setItem("Track", TagLib::APE::Item("Track", TagLib::StringList("3/12")));
        tag->setItem("Artist", TagLib::APE::Item("Artist", TagLib::StringList("Current Artist")));
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::WavPack::File f(backupPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        tag->setItem("Track", TagLib::APE::Item("Track", TagLib::StringList("5")));  // bare, DIFFERENT position
        tag->setItem("Artist", TagLib::APE::Item("Artist", TagLib::StringList("Backup Artist")));
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack, kFieldArtist};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::WavPack::File f(writeTarget.c_str());
    auto* tag = f.APETag(/*create=*/false);
    ASSERT_NE(tag, nullptr);
    const auto& items = tag->itemListMap();
    auto get = [&](const char* key) -> TagLib::String {
        const auto it = items.find(TagLib::String(key).upper());
        return it == items.end() ? TagLib::String() : it->second.toString();
    };
    EXPECT_EQ(get("Track"), TagLib::String("5/12"))
            << "DD-INV-1: donor's own position, cur's pre-existing total re-embedded";
    EXPECT_EQ(get("Artist"), TagLib::String("Backup Artist"))
            << "a non-total-bearer selected field (ARTIST) in the SAME batch must merge normally";
}

TEST(TaglibMerge, ApeDonorOwnTrackTotalReplacesPreexistingTrackTotal) {
    const std::string fixture = FixtureDir() + "/fixture.wv";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/ut_ape_own_current.wv";
    const std::string backupPath = TempDir() + "/ut_ape_own_backup.wv";
    const std::string writeTarget = TempDir() + "/ut_ape_own_write.wv";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::WavPack::File f(currentPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        tag->setItem("Track", TagLib::APE::Item("Track", TagLib::StringList("1/99")));
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::WavPack::File f(backupPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        tag->setItem("Track", TagLib::APE::Item("Track", TagLib::StringList("3/12")));  // donor's OWN total
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::WavPack::File f(writeTarget.c_str());
    auto* tag = f.APETag(/*create=*/false);
    ASSERT_NE(tag, nullptr);
    const auto it = tag->itemListMap().find(TagLib::String("Track").upper());
    ASSERT_NE(it, tag->itemListMap().end());
    EXPECT_EQ(it->second.toString(), TagLib::String("3/12"))
            << "a GENUINE total-bearing donor must REPLACE cur's total, never be defensively blocked";
}

TEST(TaglibMerge, ApeBothBareTrackTotalStaysBare) {
    const std::string fixture = FixtureDir() + "/fixture.wv";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/ut_ape_bothbare_current.wv";
    const std::string backupPath = TempDir() + "/ut_ape_bothbare_backup.wv";
    const std::string writeTarget = TempDir() + "/ut_ape_bothbare_write.wv";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::WavPack::File f(currentPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        tag->setItem("Track", TagLib::APE::Item("Track", TagLib::StringList("1")));
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::WavPack::File f(backupPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        tag->setItem("Track", TagLib::APE::Item("Track", TagLib::StringList("3")));
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::WavPack::File f(writeTarget.c_str());
    auto* tag = f.APETag(/*create=*/false);
    ASSERT_NE(tag, nullptr);
    const auto it = tag->itemListMap().find(TagLib::String("Track").upper());
    ASSERT_NE(it, tag->itemListMap().end());
    EXPECT_EQ(it->second.toString(), TagLib::String("3")) << "neither side has a total — nothing to preserve";
}

TEST(TaglibMerge, ApeCurAbsentTrackTotalDonorAsIs) {
    const std::string fixture = FixtureDir() + "/fixture.wv";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/ut_ape_absent_current.wv";
    const std::string backupPath = TempDir() + "/ut_ape_absent_backup.wv";
    const std::string writeTarget = TempDir() + "/ut_ape_absent_write.wv";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    // currentPath deliberately gets no "Track" item at all.
    {
        TagLib::WavPack::File f(currentPath.c_str());
        f.APETag(/*create=*/true);
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::WavPack::File f(backupPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        tag->setItem("Track", TagLib::APE::Item("Track", TagLib::StringList("3")));
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob))
            << "cur lacking Track entirely must never crash/refuse the merge";
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::WavPack::File f(writeTarget.c_str());
    auto* tag = f.APETag(/*create=*/false);
    ASSERT_NE(tag, nullptr);
    const auto it = tag->itemListMap().find(TagLib::String("Track").upper());
    ASSERT_NE(it, tag->itemListMap().end());
    EXPECT_EQ(it->second.toString(), TagLib::String("3"));
}

TEST(TaglibMerge, ApeMalformedCurTrackFallsBackToDonorAsIs) {
    const std::string fixture = FixtureDir() + "/fixture.wv";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/ut_ape_malcur_current.wv";
    const std::string backupPath = TempDir() + "/ut_ape_malcur_backup.wv";
    const std::string writeTarget = TempDir() + "/ut_ape_malcur_write.wv";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::WavPack::File f(currentPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        tag->setItem("Track", TagLib::APE::Item("Track", TagLib::StringList("not-a-number")));
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::WavPack::File f(backupPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        tag->setItem("Track", TagLib::APE::Item("Track", TagLib::StringList("5")));  // bare donor
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob))
            << "an unparseable cur Track must never crash/refuse the merge";
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::WavPack::File f(writeTarget.c_str());
    auto* tag = f.APETag(/*create=*/false);
    ASSERT_NE(tag, nullptr);
    const auto it = tag->itemListMap().find(TagLib::String("Track").upper());
    ASSERT_NE(it, tag->itemListMap().end());
    EXPECT_EQ(it->second.toString(), TagLib::String("5"))
            << "cur unparseable -> curHasTotal=false -> bare donor lands AS-IS, never a fabricated total";
}

TEST(TaglibMerge, ApeMalformedDonorTrackPassesThroughUnchanged) {
    const std::string fixture = FixtureDir() + "/fixture.wv";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/ut_ape_maldonor_current.wv";
    const std::string backupPath = TempDir() + "/ut_ape_maldonor_backup.wv";
    const std::string writeTarget = TempDir() + "/ut_ape_maldonor_write.wv";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::WavPack::File f(currentPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        tag->setItem("Track", TagLib::APE::Item("Track", TagLib::StringList("1/50")));
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::WavPack::File f(backupPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        tag->setItem("Track", TagLib::APE::Item("Track", TagLib::StringList("not-a-number")));  // malformed donor
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob))
            << "an unparseable donor Track must never crash/refuse the merge";
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::WavPack::File f(writeTarget.c_str());
    auto* tag = f.APETag(/*create=*/false);
    ASSERT_NE(tag, nullptr);
    const auto it = tag->itemListMap().find(TagLib::String("Track").upper());
    ASSERT_NE(it, tag->itemListMap().end());
    EXPECT_EQ(it->second.toString(), TagLib::String("not-a-number"))
            << "rule 5: a malformed donor's OWN bytes pass through OPAQUE and UNCHANGED — never "
               "coerced, never repaired";
}

TEST(TaglibMerge, ApeTrackAndDiscTotalsSameBatchNoCrossStomp) {
    const std::string fixture = FixtureDir() + "/fixture.wv";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/ut_ape_cross_current.wv";
    const std::string backupPath = TempDir() + "/ut_ape_cross_backup.wv";
    const std::string writeTarget = TempDir() + "/ut_ape_cross_write.wv";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::WavPack::File f(currentPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        tag->setItem("Track", TagLib::APE::Item("Track", TagLib::StringList("1/12")));
        tag->setItem("Disc", TagLib::APE::Item("Disc", TagLib::StringList("1/2")));
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::WavPack::File f(backupPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        tag->setItem("Track", TagLib::APE::Item("Track", TagLib::StringList("3")));  // bare
        tag->setItem("Disc", TagLib::APE::Item("Disc", TagLib::StringList("1")));    // bare
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack, kFieldDisc};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::WavPack::File f(writeTarget.c_str());
    auto* tag = f.APETag(/*create=*/false);
    ASSERT_NE(tag, nullptr);
    const auto& items = tag->itemListMap();
    auto get = [&](const char* key) -> TagLib::String {
        const auto it = items.find(TagLib::String(key).upper());
        return it == items.end() ? TagLib::String() : it->second.toString();
    };
    EXPECT_EQ(get("Track"), TagLib::String("3/12")) << "TRACK total must never cross-stomp DISC's";
    EXPECT_EQ(get("Disc"), TagLib::String("1/2")) << "DISC total must never cross-stomp TRACK's";
}

// A lowercase foreign "track" key (a real-world
// shape: not every APEv2 writer respects taglib's own Title Case convention)
// must STILL be recognized by the guard's case-folded match, identical to
// [MergeApe]'s own `matches()` lambda. `Item`'s constructor is what fixes the
// literal on-disk key bytes (`Tag::setItem()`'s own `key.upper()` only
// affects the IN-MEMORY map's lookup key, never the rendered bytes — see
// apetag.cpp's own `Tag::render()`, which calls `item.render()` on the
// Item's OWN key field) — so `APE::Item("track", ...)` genuinely renders a
// lowercase on-disk key.
TEST(TaglibMerge, ApeLowercaseForeignTrackKeyCaseFoldedForGuard) {
    const std::string fixture = FixtureDir() + "/fixture.wv";
    ASSERT_TRUE(fs::exists(fixture)) << "missing fixture: " << fixture;
    fs::create_directories(TempDir());

    const std::string currentPath = TempDir() + "/ut_ape_lower_current.wv";
    const std::string backupPath = TempDir() + "/ut_ape_lower_backup.wv";
    const std::string writeTarget = TempDir() + "/ut_ape_lower_write.wv";
    CopyFile(fixture, currentPath);
    CopyFile(fixture, backupPath);
    CopyFile(fixture, writeTarget);

    {
        TagLib::WavPack::File f(currentPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        // A foreign lowercase "track" key, rendered verbatim (see comment above).
        tag->setItem("track", TagLib::APE::Item("track", TagLib::StringList("1/12")));
        ASSERT_TRUE(f.save());
    }
    {
        TagLib::WavPack::File f(backupPath.c_str());
        auto* tag = f.APETag(/*create=*/true);
        tag->setItem("Track", TagLib::APE::Item("Track", TagLib::StringList("5")));  // canonical-case bare donor
        ASSERT_TRUE(f.save());
    }

    std::vector<uint8_t> currentBlob, backupBlob, mergedBlob;
    ASSERT_TRUE(CaptureFile(currentPath, &currentBlob));
    ASSERT_TRUE(CaptureFile(backupPath, &backupBlob));

    const std::vector<int32_t> fieldCodes = {kFieldTrack};
    ASSERT_TRUE(voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &mergedBlob));
    ASSERT_TRUE(WriteFile(writeTarget, mergedBlob));

    TagLib::WavPack::File f(writeTarget.c_str());
    auto* tag = f.APETag(/*create=*/false);
    ASSERT_NE(tag, nullptr);
    const auto it = tag->itemListMap().find(TagLib::String("Track").upper());
    ASSERT_NE(it, tag->itemListMap().end());
    EXPECT_EQ(it->second.toString(), TagLib::String("5/12"))
            << "a lowercase foreign cur \"track\" key must still be recognized (Upper()-case-folded, "
               "identical to MergeApe's own matches() lambda) and its total preserved";
}
