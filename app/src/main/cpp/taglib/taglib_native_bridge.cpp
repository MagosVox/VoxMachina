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
 * Vendoring/re-pin record:
 * `third_party/taglib/VENDORING.md`.
 *
 * ============================================================================
 * DESIGN NOTE — the complete-tag capture, and why it goes beyond Kyant0's
 * propertyMap
 * ============================================================================
 *
 * The Kyant0 fork's own JNI (`third_party/taglib/kyant_wrapper/`, NOT
 * vendored into this bridge — see VENDORING.md) exposes
 * `getMetadata()`/`savePropertyMap()`, which round-trip through taglib's
 * SIMPLIFIED `TagLib::PropertyMap` — a curated set of recognized,
 * human-readable String keys. Anything taglib's own property-mapping
 * tables don't recognize (an exotic ID3v2 frame, an unrecognized TXXX
 * description, a binary GEOB/PRIV frame, a Podcast/Chapter frame) is
 * dropped into `PropertyMap::unsupportedData()` and NEVER round-trips
 * through `savePropertyMap()`. The capture contract forbids that: "every original frame
 * and embedded picture — none dropped."
 *
 * This bridge captures at the RAW tag-structure layer instead, chosen
 * per concrete file format (dispatched via `dynamic_cast` on the
 * concrete `TagLib::File*`, mirroring how `TagLib::FileRef` itself picks
 * a File subclass by extension — see `kyant_wrapper/fileref_ext.cpp`):
 *
 *  - **MPEG (ID3v2, .mp3):** every `ID3v2::Frame` in `frameList()` order
 *    is captured via `Frame::render()` — the EXACT bytes taglib itself
 *    would write for that frame, header included (frame ID, size,
 *    flags, body). This is lossless for every frame kind including
 *    unrecognized ones (an unknown frame ID renders back its stored raw
 *    body via `UnknownFrame`). Pictures (`APIC`) are ordinary frames in
 *    this scheme — captured/written as part of the frame list, NOT via
 *    the generic picture API below (avoids double-writing the same
 *    picture through two different code paths).
 *  - **Xiph-comment formats (FLAC / Ogg Vorbis / Opus / Speex, via
 *    `Ogg::XiphComment`):** the RAW `fieldListMap()` (key -> StringList),
 *    not the transformed PropertyMap — Vorbis Comments are themselves
 *    flat UTF-8 key=value pairs with no exotic binary sub-structure, so
 *    this is already complete; capturing the raw map instead of
 *    PropertyMap additionally preserves exact original key case.
 *    Pictures captured/written via the generic `complexProperties`/
 *    `setComplexProperties("PICTURE")` API (below) — `Ogg::XiphComment`
 *    implements this itself (base64 METADATA_BLOCK_PICTURE fields).
 *  - **MP4 (M4A):** the RAW `MP4::Tag::itemMap()` (key -> `MP4::Item`),
 *    generically typed-encoded per `MP4::Item::Type` (covers the
 *    freeform `----:mean:name` atoms taglib itself synthesizes composite
 *    keys for — no hand-parsing of freeform atoms needed, taglib's own
 *    `MP4::Tag::save()` does that). Cover art (`covr`,
 *    `Item::Type::CoverArtList`) is EXCLUDED from the generic item
 *    capture and handled via the generic picture API instead (avoids
 *    double-write). `Item::Type::Stem` (Apple's rare multitrack "stem"
 *    atom) is an explicit, DOCUMENTED scope cut — not captured: stems do not
 *    occur in the music-library file population this engine targets, and a
 *    scope cut this narrow beats blocking on an atom type this engine will never see
 *    in practice. Every other `Item::Type` (Void/Bool/Int/IntPair/Byte/
 *    UInt/LongLong/StringList/ByteVectorList) is captured exactly.
 *  - **APE (WavPack / APE / Musepack, via `APE::Tag`):** `APE::Item` has
 *    its OWN `render()`/`parse(ByteVector)` pair (unlike MP4::Item) — so
 *    every item, including binary items (which is how APEv2 stores cover
 *    art: "Cover Art (Front)" etc.) and the read-only flag, round-trips
 *    byte-exact through `itemMap()` + `Item::render()`/`Item::parse()`.
 *    No type-specific branching needed. The generic picture API is ALSO
 *    run for APE (writes to the identical "Cover Art (Front)" key) —
 *    harmless: it overwrites with byte-identical content, not a true
 *    duplication, and keeps the picture path uniform across every
 *    non-ID3v2 format for the write-order guarantee below.
 *
 * **Legacy secondary tags** (e.g. an ID3v1 or ID3v2 tag riding alongside
 * a FLAC file's native XiphComment) are an explicit, DOCUMENTED
 * scope cut: this bridge captures/writes only the PRIMARY tag per format
 * (the same "most modern tag wins" discipline `TagLib::FileRef` itself
 * documents for its own simplified API — see `fileref_ext.h`'s class
 * doc). A secondary legacy tag on a KEPT format is rare in a modern
 * library and, if present, is simply left untouched by this bridge
 * (neither captured nor overwritten) — not silently destroyed.
 *
 * Write order for non-ID3v2 formats: item/field map first, THEN the
 * generic picture write last, so the picture write's result is the one
 * that lands even where the two paths could theoretically touch the
 * same underlying storage key (APE cover-art binary items, above).
 *
 * ============================================================================
 * Blob format (versioned, self-describing — see taglib_native_bridge.h for
 * ByteWriter/ByteReader)
 * ============================================================================
 *   u32   magic = 'V','X','T','C' (0x43545856 little-endian on read-back —
 *                 never interpreted as a cross-machine wire format, see
 *                 the header comment: this blob never leaves one device)
 *   u32   version = 1
 *   u8    tagKind: 0=Id3v2Frames  1=XiphFields  2=Mp4Items  3=ApeItems
 *   ...   kind-specific body (see CaptureXxx/WriteXxx below)
 *   u32   pictureCount
 *   for each picture (skipped entirely for tagKind==Id3v2Frames, whose
 *   pictures are ordinary APIC frames already inside the frame list):
 *     blob mimeType, blob description, blob pictureType, blob data
 *
 * ============================================================================
 * fd ownership (Doctrine/jni_fd_ownership_charter.md jni.fd1-4)
 * ============================================================================
 * Both entry points take ownership of the Java-supplied fd from first
 * statement executed and close it on every return path — via
 * `TagLib::FileStream`'s destructor (which `fclose()`s the fdopen'd FD),
 * or explicitly if `fdopen` itself failed (FileStream does NOT own an fd
 * it failed to fdopen — see the `EnsureStreamClosedOnFailure` helper
 * below, a real gap in upstream's own ownership story this bridge closes
 * defensively). The JVM caller MUST NOT touch the fd after calling
 * either native entry point (jni.fd4).
 */

#include "taglib_native_bridge.h"

#include <jni.h>
#include <unistd.h>
#include <android/log.h>

#include <cerrno>
#include <cstring>
#include <fcntl.h>

#include <algorithm>
#include <cctype>
#include <functional>
#include <memory>
#include <set>
#include <stdexcept>
#include <string>

// Kyant0 wrapper — FileRef variant constructible from an IOStream* (see
// third_party/taglib/VENDORING.md). Gives us `TagLibExt::FileRef` with
// `.file()` (concrete TagLib::File*) and the same
// getRealPathFromFd()-via-/proc/self/fd trick taglib.cpp uses, re-derived
// below rather than pulling in utils.h (which also registers a pile of
// JNI global class refs this bridge doesn't use).
#include "fileref_ext.h"

#include "tfilestream.h"
#include "tpropertymap.h"
#include "tvariant.h"
#include "tpicturetype.h"

#include "mpegfile.h"
#include "id3v2tag.h"
#include "id3v2frame.h"
#include "id3v2header.h"
#include "id3v2framefactory.h"
#include "textidentificationframe.h"
#include "attachedpictureframe.h"

#include "flacfile.h"
#include "xiphcomment.h"
#include "vorbisfile.h"
#include "opusfile.h"
#include "speexfile.h"

#include "mp4file.h"
#include "mp4tag.h"
#include "mp4item.h"

#include "apefile.h"
#include "apetag.h"
#include "apeitem.h"
#include "wavpackfile.h"
#include "mpcfile.h"

#define LOG_TAG "TaglibNativeBridge"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

using TagLib::ByteVector;
using TagLib::String;
using TagLib::StringList;

namespace voxtaglib {

// ---------------------------------------------------------------------------
// ByteWriter / ByteReader
// ---------------------------------------------------------------------------

void ByteWriter::PutU8(uint8_t v) { buf_.push_back(v); }

void ByteWriter::PutU32(uint32_t v) {
    buf_.push_back(static_cast<uint8_t>(v & 0xFF));
    buf_.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
    buf_.push_back(static_cast<uint8_t>((v >> 16) & 0xFF));
    buf_.push_back(static_cast<uint8_t>((v >> 24) & 0xFF));
}

void ByteWriter::PutU64(uint64_t v) {
    for (int i = 0; i < 8; i++) {
        buf_.push_back(static_cast<uint8_t>((v >> (8 * i)) & 0xFF));
    }
}

void ByteWriter::PutBytes(const void* data, size_t len) {
    const auto* p = static_cast<const uint8_t*>(data);
    buf_.insert(buf_.end(), p, p + len);
}

void ByteWriter::PutBlob(const std::string& bytes) {
    PutU32(static_cast<uint32_t>(bytes.size()));
    PutBytes(bytes.data(), bytes.size());
}

void ByteWriter::PutString(const std::string& s) { PutBlob(s); }

bool ByteReader::CheckAvail(size_t n) {
    if (!ok_) return false;
    if (pos_ + n > len_ || pos_ + n < pos_ /* overflow guard */) {
        ok_ = false;
        return false;
    }
    return true;
}

uint8_t ByteReader::GetU8() {
    if (!CheckAvail(1)) return 0;
    return data_[pos_++];
}

uint32_t ByteReader::GetU32() {
    if (!CheckAvail(4)) return 0;
    uint32_t v = static_cast<uint32_t>(data_[pos_]) |
                 (static_cast<uint32_t>(data_[pos_ + 1]) << 8) |
                 (static_cast<uint32_t>(data_[pos_ + 2]) << 16) |
                 (static_cast<uint32_t>(data_[pos_ + 3]) << 24);
    pos_ += 4;
    return v;
}

uint64_t ByteReader::GetU64() {
    if (!CheckAvail(8)) return 0;
    uint64_t v = 0;
    for (int i = 0; i < 8; i++) {
        v |= static_cast<uint64_t>(data_[pos_ + i]) << (8 * i);
    }
    pos_ += 8;
    return v;
}

std::string ByteReader::GetBlob() {
    const uint32_t n = GetU32();
    if (!ok_) return {};
    if (!CheckAvail(n)) return {};
    std::string s(reinterpret_cast<const char*>(data_ + pos_), n);
    pos_ += n;
    return s;
}

std::string ByteReader::GetString() { return GetBlob(); }

namespace {

// -----------------------------------------------------------------------
// TagLib <-> std::string helpers (taglib strings are internally UTF-16;
// we serialize as UTF-8 for a compact, JVM-String-friendly blob).
// -----------------------------------------------------------------------

std::string ToUtf8(const String& s) {
    const auto cstr = s.toCString(true);
    return cstr ? std::string(cstr) : std::string();
}

std::string ToStdString(const ByteVector& bv) {
    return std::string(bv.data(), bv.size());
}

ByteVector ToByteVector(const std::string& s) {
    return {s.data(), static_cast<unsigned int>(s.size())};
}

void PutStringList(ByteWriter* w, const StringList& list) {
    w->PutU32(static_cast<uint32_t>(list.size()));
    for (const auto& s : list) {
        w->PutBlob(ToUtf8(s));
    }
}

StringList GetStringList(ByteReader* r) {
    StringList out;
    const uint32_t n = r->GetU32();
    for (uint32_t i = 0; i < n && r->ok(); i++) {
        out.append(String(r->GetBlob(), String::UTF8));
    }
    return out;
}

enum class TagKind : uint8_t {
    kId3v2Frames = 0,
    kXiphFields = 1,
    kMp4Items = 2,
    kApeItems = 3,
};

constexpr uint32_t kMagic = 0x43545856;  // 'V','X','T','C' little-endian
constexpr uint32_t kVersion = 1;

// -----------------------------------------------------------------------
// Generic picture capture/write — TagLib::File::complexProperties("PICTURE")
// / setComplexProperties, per the design note above. Skipped by the
// caller entirely for ID3v2 (pictures already inside the frame list).
// -----------------------------------------------------------------------

void CapturePictures(ByteWriter* w, TagLib::File* file) {
    const auto pictures = file->complexProperties("PICTURE");
    w->PutU32(static_cast<uint32_t>(pictures.size()));
    for (const auto& pic : pictures) {
        w->PutBlob(ToUtf8(pic["mimeType"].toString()));
        w->PutBlob(ToUtf8(pic["description"].toString()));
        w->PutBlob(ToUtf8(pic["pictureType"].toString()));
        w->PutBlob(ToStdString(pic["data"].toByteVector()));
    }
}

bool WritePictures(ByteReader* r, TagLib::File* file) {
    const uint32_t count = r->GetU32();
    TagLib::List<TagLib::VariantMap> pictures;
    for (uint32_t i = 0; i < count && r->ok(); i++) {
        const std::string mime = r->GetBlob();
        const std::string desc = r->GetBlob();
        const std::string ptype = r->GetBlob();
        const std::string data = r->GetBlob();
        if (!r->ok()) return false;

        TagLib::VariantMap pic;
        pic["mimeType"] = String(mime, String::UTF8);
        pic["description"] = String(desc, String::UTF8);
        pic["pictureType"] = String(ptype, String::UTF8);
        pic["data"] = ToByteVector(data);
        pictures.append(pic);
    }
    if (!r->ok()) return false;
    return file->setComplexProperties("PICTURE", pictures);
}

// -----------------------------------------------------------------------
// MPEG / ID3v2 — raw frame render()/createFrame() round trip.
// -----------------------------------------------------------------------

bool CaptureId3v2(ByteWriter* w, TagLib::MPEG::File* mpegFile) {
    auto* tag = mpegFile->ID3v2Tag(/*create=*/false);
    w->PutU8(static_cast<uint8_t>(TagKind::kId3v2Frames));
    if (!tag) {
        w->PutU32(0);  // no ID3v2 tag present — an empty frame list is valid
        return true;
    }
    const auto& frames = tag->frameList();
    w->PutU32(static_cast<uint32_t>(frames.size()));
    for (const auto* frame : frames) {
        w->PutBlob(ToStdString(frame->render()));
    }
    return true;
}

bool WriteId3v2(ByteReader* r, TagLib::MPEG::File* mpegFile) {
    // Wipe any pre-existing ID3v2 tag entirely BEFORE applying the
    // captured, authoritative frame set (a FULL replacement, not a delta). Uses File::strip()
    // rather than a manual per-frame removeFrame() loop, which hit a
    // heap-use-after-free (found by an on-device ASan run of taglib_roundtrip_tests) surfacing at
    // final tag destruction (freed-by removeFrame, read-by the frame
    // list's own later clear()). strip()+recreate is both simpler and
    // avoids whatever iteration/aliasing hazard the manual loop hit.
    mpegFile->strip(TagLib::MPEG::File::ID3v2, /*freeMemory=*/true);
    auto* tag = mpegFile->ID3v2Tag(/*create=*/true);
    if (!tag) {
        LOGE("WriteId3v2: could not create/get ID3v2 tag");
        return false;
    }

    auto* factory = TagLib::ID3v2::FrameFactory::instance();
    const uint32_t frameCount = r->GetU32();
    for (uint32_t i = 0; i < frameCount && r->ok(); i++) {
        const std::string raw = r->GetBlob();
        if (!r->ok()) break;
        TagLib::ID3v2::Frame* frame =
                factory->createFrame(ToByteVector(raw), tag->header());
        if (!frame) {
            LOGW("WriteId3v2: dropped one unparseable captured frame (%u bytes)",
                 static_cast<unsigned>(raw.size()));
            continue;  // never crash on a hostile/corrupt blob — skip and continue
        }
        tag->addFrame(frame);
    }
    return r->ok();
}

// -----------------------------------------------------------------------
// Xiph comment (FLAC / Ogg Vorbis / Opus / Speex) — raw fieldListMap().
// -----------------------------------------------------------------------

bool CaptureXiph(ByteWriter* w, TagLib::Ogg::XiphComment* xc) {
    w->PutU8(static_cast<uint8_t>(TagKind::kXiphFields));
    if (!xc) {
        w->PutU32(0);
        return true;
    }
    const auto& fields = xc->fieldListMap();
    w->PutU32(static_cast<uint32_t>(fields.size()));
    for (const auto& [key, values] : fields) {
        w->PutBlob(ToUtf8(key));
        PutStringList(w, values);
    }
    return true;
}

bool WriteXiph(ByteReader* r, TagLib::Ogg::XiphComment* xc) {
    if (!xc) {
        LOGE("WriteXiph: no XiphComment on this file");
        return false;
    }
    xc->removeAllFields();
    const uint32_t fieldCount = r->GetU32();
    for (uint32_t i = 0; i < fieldCount && r->ok(); i++) {
        const std::string key = r->GetBlob();
        const StringList values = GetStringList(r);
        if (!r->ok()) break;
        bool first = true;
        for (const auto& v : values) {
            xc->addField(String(key, String::UTF8), v, /*replace=*/first);
            first = false;
        }
    }
    return r->ok();
}

// -----------------------------------------------------------------------
// MP4 — generically-typed itemMap(). CoverArtList and Stem excluded (see
// design note).
// -----------------------------------------------------------------------

bool CaptureMp4(ByteWriter* w, TagLib::MP4::Tag* tag) {
    w->PutU8(static_cast<uint8_t>(TagKind::kMp4Items));
    if (!tag) {
        w->PutU32(0);
        return true;
    }
    // Count only the items we will actually serialize (excludes cover
    // art + the rare Stem type) so the write side's loop bound matches.
    uint32_t count = 0;
    for (const auto& [key, item] : tag->itemMap()) {
        const auto t = item.type();
        if (t == TagLib::MP4::Item::Type::CoverArtList ||
            t == TagLib::MP4::Item::Type::Stem) {
            continue;
        }
        count++;
    }
    w->PutU32(count);

    for (const auto& [key, item] : tag->itemMap()) {
        const auto t = item.type();
        if (t == TagLib::MP4::Item::Type::CoverArtList) {
            continue;  // handled via the generic picture path
        }
        if (t == TagLib::MP4::Item::Type::Stem) {
            LOGW("CaptureMp4: dropping rare Stem-type item \"%s\" (documented "
                 "Phase A scope cut, see file header design note)",
                 ToUtf8(key).c_str());
            continue;
        }

        w->PutBlob(ToUtf8(key));
        w->PutU8(static_cast<uint8_t>(t));
        switch (t) {
            case TagLib::MP4::Item::Type::Void:
                break;
            case TagLib::MP4::Item::Type::Bool:
                w->PutU8(item.toBool() ? 1 : 0);
                break;
            case TagLib::MP4::Item::Type::Int:
                w->PutU32(static_cast<uint32_t>(item.toInt()));
                break;
            case TagLib::MP4::Item::Type::Byte:
                w->PutU8(item.toByte());
                break;
            case TagLib::MP4::Item::Type::UInt:
                w->PutU32(item.toUInt());
                break;
            case TagLib::MP4::Item::Type::LongLong:
                w->PutU64(static_cast<uint64_t>(item.toLongLong()));
                break;
            case TagLib::MP4::Item::Type::IntPair: {
                const auto pair = item.toIntPair();
                w->PutU32(static_cast<uint32_t>(pair.first));
                w->PutU32(static_cast<uint32_t>(pair.second));
                break;
            }
            case TagLib::MP4::Item::Type::StringList:
                PutStringList(w, item.toStringList());
                break;
            case TagLib::MP4::Item::Type::ByteVectorList: {
                const auto list = item.toByteVectorList();
                w->PutU32(static_cast<uint32_t>(list.size()));
                for (const auto& bv : list) {
                    w->PutBlob(ToStdString(bv));
                }
                break;
            }
            default:
                // Unreachable given the filter above; defensive no-op.
                break;
        }
    }
    return true;
}

bool WriteMp4(ByteReader* r, TagLib::MP4::Tag* tag) {
    if (!tag) {
        LOGE("WriteMp4: no MP4 tag on this file");
        return false;
    }
    // Clear existing items before applying the captured set.
    {
        std::vector<String> keys;
        for (const auto& [key, item] : tag->itemMap()) keys.push_back(key);
        for (const auto& key : keys) tag->removeItem(key);
    }

    const uint32_t count = r->GetU32();
    for (uint32_t i = 0; i < count && r->ok(); i++) {
        const std::string key = r->GetBlob();
        if (!r->ok()) break;
        const auto t = static_cast<TagLib::MP4::Item::Type>(r->GetU8());
        if (!r->ok()) break;

        TagLib::MP4::Item item;
        switch (t) {
            case TagLib::MP4::Item::Type::Void:
                item = TagLib::MP4::Item();
                break;
            case TagLib::MP4::Item::Type::Bool:
                item = TagLib::MP4::Item(r->GetU8() != 0);
                break;
            case TagLib::MP4::Item::Type::Int:
                item = TagLib::MP4::Item(static_cast<int>(r->GetU32()));
                break;
            case TagLib::MP4::Item::Type::Byte:
                item = TagLib::MP4::Item(static_cast<unsigned char>(r->GetU8()));
                break;
            case TagLib::MP4::Item::Type::UInt:
                item = TagLib::MP4::Item(r->GetU32());
                break;
            case TagLib::MP4::Item::Type::LongLong:
                item = TagLib::MP4::Item(static_cast<long long>(r->GetU64()));
                break;
            case TagLib::MP4::Item::Type::IntPair: {
                const int a = static_cast<int>(r->GetU32());
                const int b = static_cast<int>(r->GetU32());
                item = TagLib::MP4::Item(a, b);
                break;
            }
            case TagLib::MP4::Item::Type::StringList:
                item = TagLib::MP4::Item(GetStringList(r));
                break;
            case TagLib::MP4::Item::Type::ByteVectorList: {
                TagLib::ByteVectorList list;
                const uint32_t n = r->GetU32();
                for (uint32_t j = 0; j < n && r->ok(); j++) {
                    list.append(ToByteVector(r->GetBlob()));
                }
                item = TagLib::MP4::Item(list);
                break;
            }
            default:
                LOGW("WriteMp4: unrecognized captured item type %d for key \"%s\" "
                     "— skipped, never applied to an untyped item",
                     static_cast<int>(t), key.c_str());
                continue;
        }
        if (!r->ok()) break;
        tag->setItem(String(key, String::UTF8), item);
    }
    return r->ok();
}

// -----------------------------------------------------------------------
// APE (WavPack / APE / Musepack) — Item::render()/parse() round trip.
// -----------------------------------------------------------------------

bool CaptureApe(ByteWriter* w, TagLib::APE::Tag* tag) {
    w->PutU8(static_cast<uint8_t>(TagKind::kApeItems));
    if (!tag) {
        w->PutU32(0);
        return true;
    }
    const auto& items = tag->itemListMap();
    w->PutU32(static_cast<uint32_t>(items.size()));
    for (const auto& [key, item] : items) {
        w->PutBlob(ToStdString(item.render()));
    }
    return true;
}

bool WriteApe(ByteReader* r, TagLib::APE::Tag* tag) {
    if (!tag) {
        LOGE("WriteApe: no APE tag on this file");
        return false;
    }
    {
        std::vector<String> keys;
        for (const auto& [key, item] : tag->itemListMap()) keys.push_back(key);
        for (const auto& key : keys) tag->removeItem(key);
    }

    const uint32_t count = r->GetU32();
    for (uint32_t i = 0; i < count && r->ok(); i++) {
        const std::string raw = r->GetBlob();
        if (!r->ok()) break;

        // SECURITY (CWE-125): upstream
        // `APE::Tag::parse()` (apetag.cpp:463-503) NEVER calls
        // `APE::Item::parse()` without first proving a NUL key/value
        // separator exists at-or-after offset 8 (`data.find('\0', pos +
        // 8)`, bailing on -1) — because `APE::Item::parse()` itself
        // (apeitem.cpp:228) does `String(&data[8], Latin1)`, a raw-pointer
        // C-string construction that scans for a NUL with no length bound
        // of its own. This blob's items are OUR OWN captured bytes
        // (`Item::render()`'s output, which always embeds the NUL), so in
        // the honest-write path this can never fire — but WriteTag's
        // contract (see file header) is "never crash on a hostile/corrupt
        // blob", and a blob is not a trusted input once it can
        // cross a process boundary. Replicate upstream's own precondition
        // here before calling the unsafe low-level parse.
        const ByteVector bv = ToByteVector(raw);
        if (bv.size() < 11 || bv.find('\0', 8) < 0) {
            LOGW("WriteApe: dropped one unparseable captured item (%u bytes, "
                 "no key/value NUL separator)",
                 static_cast<unsigned>(raw.size()));
            continue;
        }

        TagLib::APE::Item item;
        item.parse(bv);
        if (item.key().isEmpty()) {
            LOGW("WriteApe: dropped one unparseable captured item (%u bytes)",
                 static_cast<unsigned>(raw.size()));
            continue;
        }
        tag->setItem(item.key(), item);
    }
    return r->ok();
}

// -----------------------------------------------------------------------
// Field-level merge ("field-level revert") — pure in-memory
// blob<->blob transform, no fd, no TagLib::File opened. See
// taglib_native_bridge.h's MergeTagBlobs doc for the contract.
//
// DESIGN: every per-format capture/write above already treats a tag as a
// flat LIST of self-contained, opaquely-rendered entries (an ID3v2 frame's
// render(), a Xiph key+StringList pair, an MP4 key+typed-item pair, an APE
// item's render()) plus a separate pictures section. A field-level merge
// therefore never needs to touch a real TagLib::File/Tag at all — it is a
// pure "which entries from `current` survive, which entries from `backup`
// get spliced in" decision over the SAME wire shape WriteTag already
// consumes, decoded here with the same ByteReader/ByteWriter primitives
// CaptureXxx/WriteXxx use. This is deliberately the narrowest correct
// implementation: it does not require re-deriving format semantics that
// the capture/write pair on either side of it already own.
// -----------------------------------------------------------------------

// Stable field codes — MUST match FieldRevertCodes.kt's codeOf() mapping
// exactly (hand-kept in lockstep, no codegen; see taglib_native_bridge.h's
// MergeTagBlobs doc).
constexpr int32_t kFieldTitle = 0;
constexpr int32_t kFieldArtist = 1;
constexpr int32_t kFieldAlbum = 2;
constexpr int32_t kFieldAlbumArtist = 3;
constexpr int32_t kFieldYear = 4;
constexpr int32_t kFieldDisc = 5;
constexpr int32_t kFieldTrack = 6;
constexpr int32_t kFieldArt = 7;
// Discogs-distinctive fields: MUST match FieldRevertCodes.kt's codeOf() mapping
// exactly, same lockstep contract as the eight constants above.
constexpr int32_t kFieldLabel = 8;
constexpr int32_t kFieldCatalogNumber = 9;
constexpr int32_t kFieldGenre = 10;
// Code 11 is RETIRED and deliberately NOT reused for any future field — see
// FieldRevertCodes.kt's own matching retirement note.
// Codes 12/13: MUST match FieldRevertCodes.kt's codeOf() exactly, same lockstep
// contract as every constant above. Never reused past code 11's retirement.
constexpr int32_t kFieldIsrc = 12;
constexpr int32_t kFieldComposer = 13;
// Codes 14 onward: MUST match FieldRevertCodes.kt's codeOf() exactly, same
// lockstep contract as every constant above. 12=ISRC/13=COMPOSER are claimed above;
// code 11 stays retired. Disc/track totals ("N/T") do NOT get a new code — they
// extend the VALUE CONTRACT of the existing kFieldDisc=5/kFieldTrack=6 codes.
constexpr int32_t kFieldReleaseDate = 14;
constexpr int32_t kFieldStyle = 15;
constexpr int32_t kFieldCountry = 16;
constexpr int32_t kFieldBarcode = 17;
constexpr int32_t kFieldMedia = 18;
constexpr int32_t kFieldProducer = 19;
constexpr int32_t kFieldEngineer = 20;
constexpr int32_t kFieldMixer = 21;

// Per-format native-key mapping for one EnrichmentField — CARRIED, not a
// hard taglib spec (see taglib_native_bridge.h doc):
//  - ALBUM_ARTIST's Xiph key ("ALBUMARTIST") and APE key ("Album Artist")
//    are the common tagger CONVENTION, not a Vorbis-comment/APEv2 standard
//    field — a file tagged by a tool that instead wrote "ALBUM ARTIST"
//    (with a space) or "WM/AlbumArtist"-style keys will not match. No
//    evidence this engine's own write path (taglib's own setters) ever
//    produces those alternate spellings, so not hedged against here.
//  - YEAR's Xiph key is "DATE" (the actual Vorbis-comment convention;
//    Vorbis has no "YEAR" field) — the EnrichmentField enum name and its
//    native key deliberately do NOT match textually.
//  - YEAR's TWO ID3v2 frame ids (TDRC v2.4, TYER v2.3) are both matched on
//    read/select so a merge behaves correctly regardless of which ID3v2
//    minor version wrote the file; taglib's own setYear() always WRITES
//    TDRC on a v2.4 tag, so only one is ever actually populated per file in
//    practice, but the SELECTED-set matches whichever is present.
//  - DISC/TRACK: these fields' FETCH producer is deferred (no
//    AcoustID/MusicBrainz value ever populates a ClassifierInput's disc/
//    track today — EnrichmentVerdictClassifier.EnrichmentField's own KDoc).
//    The native mapping below is implemented (a manual/future
//    field-selection UI could offer it against whatever the FILE's own
//    backup already carries, independent of the fetch-side gap), but no
//    production caller can select it via a fetched value today.
//  - ART has no keyed native field for any format — see the picture-
//    section handling in MergeTagBlobs and (APE only) the dual-path note
//    in MergeApe below.
//  - LABEL/CATALOG_NUMBER/GENRE, the Discogs-distinctive fields. LABEL uses
//    ID3v2 TPUB (Publisher — the closest standard ID3v2 frame to a record
//    label; not a taglib fabrication, a real spec frame) and GENRE uses the
//    standard TCON (taglib's own genre() setter target). NEITHER ID3v2 nor
//    MP4 has a standard frame/atom for a catalog number — CATALOG_NUMBER is
//    synthesized as an ID3v2 TXXX user-text frame (below,
//    `id3v2TxxxDescription`), the SAME mechanism real-world taggers
//    (Picard, foobar2000) already use for tag concepts ID3v2 has no
//    dedicated frame for. (Code 11 stays retired, never reused.)
//  - LABEL/CATALOG_NUMBER DO
//    carry an MP4 key: `----:com.apple.iTunes:LABEL` / `----:com.apple.
//    iTunes:CATALOGNUMBER`, the same freeform ("mean"/"name" sub-atom)
//    convention taglib's own upstream `mp4itemfactory.cpp` ALREADY names
//    for these two as canonical `PropertyMap` translations
//    (`freeFormPrefix = "----:com.apple.iTunes:"`, `namePropertyMap`
//    table) — verified by reading that file directly, not guessed. NO
//    changes needed to CaptureMp4/WriteMp4/MergeMp4/RelayMp4ItemValue/
//    SynthMp4 for this — every one of those functions already treats an
//    MP4 item generically by its (arbitrary-string) key + typed value,
//    exactly like the pre-existing MusicBrainz `----:com.apple.iTunes:
//    MusicBrainz Album Id` freeform items this bridge already round-trips
//    today via the SAME generic itemMap() capture. GENRE keeps the standard
//    `\251gen` atom (unchanged, taglib's own setGenre() target) — it is a
//    real 4-char MP4 atom, not a freeform one, so it stays on its own
//    separate mechanism.
//  - ISRC/COMPOSER, harvested
//    opportunistically from MusicBrainz (inc=isrcs / inc=work-rels+artist-
//    rels+work-level-rels). Both fields have a clean dedicated home in every
//    KEPT container, no collision, no unnamed-fallback synthesis needed
//    (unlike CATALOG_NUMBER's TXXX mechanism above):
//     * ISRC -- ID3v2 TSRC (a real spec frame, identical id in both v2.3 and
//       v2.4 -- no dual-id YEAR-style ambiguity); Vorbis ISRC and APE ISRC
//       (tagger CONVENTION, not a Vorbis-comment/APEv2 standard field -- same
//       "not a spec, a convention" caveat this table already carries for
//       ALBUMARTIST's Xiph/APE keys, above); MP4 freeform
//       ----:com.apple.iTunes:ISRC -- no canonical 4-char ISRC atom exists,
//       so this rides the SAME freeform ("mean"/"name" sub-atom) mechanism
//       LABEL/CATALOG_NUMBER already use. Upstream receipt (verified by
//       reading the file directly, not guessed): taglib's own
//       mp4itemfactory.cpp namePropertyMap() table lists
//       {"----:com.apple.iTunes:ISRC", "ISRC"} verbatim -- this bridge's
//       freeform key is byte-identical to taglib's own canonical
//       PropertyMap translation for ISRC on MP4.
//     * COMPOSER -- ID3v2 TCOM (real spec frame); Vorbis COMPOSER and APE
//       Composer (again tagger CONVENTION, not a hard spec field, same
//       caveat as ISRC's Xiph/APE keys immediately above); MP4 atom
//       (\251wrt) -- a REAL, CANONICAL 4-char atom (not freeform), confirmed
//       against upstream mp4itemfactory.cpp's namePropertyMap():
//       {"\251wrt", "COMPOSER"}. Because \251wrt is high-byte-leading
//       (U+00A9 COPYRIGHT SIGN as its first character, exactly like
//       \251nam/\251ART/\251alb/\251day/\251gen above), its table entry
//       below is built via the SAME ToUtf8(String(...)) pipeline those
//       use -- NEVER a hand-written "\251wrt" C++ string literal. This is
//       the documented hazard (see the block comment on
//       KeyTableForField above, "MP4 atom-name keys"): a raw literal would
//       encode the byte as single Latin1 0xA9, not the 2-byte UTF-8
//       sequence 0xC2 0xA9 this bridge's own ToUtf8()-based capture/merge
//       path actually compares against, silently never matching.
struct FieldKeyTable {
    std::vector<std::string> id3v2FrameIds;
    std::string xiphKey;   // compared case-insensitively (Vorbis convention)
    std::string mp4Key;    // exact-case atom name, compared as-is
    std::string apeKey;    // compared case-insensitively
    // Non-empty iff this field's
    // ID3v2 representation is a TXXX user-text frame (RFC-less tagger
    // convention) rather than a dedicated 4-char frame id; `id3v2FrameIds`
    // is unused (left empty) whenever this is set. Every table
    // entry below supplies an explicit trailing `""` for this member —
    // this build's own `-Wextra -Werror` posture (`-Wmissing-field-
    // initializers`) rejects an under-supplied aggregate-init list, so the
    // "trailing member defaults automatically" shortcut C++ itself permits
    // is not available here.
    std::string id3v2TxxxDescription;
    // Non-empty ONLY for kFieldTrack/kFieldDisc
    // ("TRACKTOTAL"/"DISCTOTAL" respectively); every other row supplies an
    // explicit trailing `""` for the same -Wmissing-field-initializers
    // reason id3v2TxxxDescription's own comment documents. This key is
    // VALUE-CONTENT-GATED, never selected purely from field-code selection
    // — see MergeXiph/SynthXiph, both of which only add it to their
    // respective key sets when the field's own value actually contains
    // "/". A position-only fill (bare "N") must never touch a
    // pre-existing TRACKTOTAL/DISCTOTAL the bridge never wrote.
    std::string xiphCompanionKey;
};

// Indexed by the SAME kField* constants declared above — a `switch` on
// those named constants (rather than raw array indexing) so the constants
// are the actual, compiler-checked single source of truth for "which slot
// is which field" on the native side, not merely documentation comments
// beside a positional array. Falling through to `default: return nullptr`
// covers both an out-of-range code and (defensively) any code this native
// build doesn't yet recognize — never a hard failure over an unrecognized
// selection (see MergeTagBlobs's own doc: "silently ignored").
// MP4 atom-name keys: built via
// `ToUtf8(String(...))` — the SAME function `CaptureMp4` itself calls to
// serialize an MP4::Item's key into the blob — rather than a hand-written
// byte-literal guess. Why this matters: taglib's own MP4 atom-name
// constants (e.g. "\251alb") are Latin1 `TagLib::String` literals containing
// codepoint U+00A9 (COPYRIGHT SIGN) as their first character; internally
// taglib stores strings as UTF-16, so `ToUtf8()`'s UTF-8 encoding of U+00A9
// is the TWO-BYTE sequence 0xC2 0xA9 — NOT the single raw Latin1 byte 0xA9
// a naive `"\251alb"` C++ string LITERAL would contain. `MergeMp4`'s
// `selectedKeys` set is compared against `Mp4Entry::key`, which is exactly
// whatever `CaptureMp4` wrote via `PutBlob(ToUtf8(key))` — i.e. the 2-byte-
// encoded form. A hand-written 1-byte literal here silently never matches,
// so a selected field's CURRENT item would never be excluded and the BACKUP's
// value would never land (see `TaglibMerge.Mp4SelectedOverwritten...`:
// `tag->album()` would stay "Current Album", never become "Backup Album").
// Routing every high-byte-leading MP4 key through the SAME `ToUtf8(String(...))`
// pipeline `CaptureMp4` uses eliminates the guess entirely — this table can
// never drift from the capture side's own encoding, by construction.
const FieldKeyTable* KeyTableForField(int32_t code) {
    static const FieldKeyTable kTitle = {{"TIT2"}, "TITLE", ToUtf8(String("\251nam")), "Title", "", ""};
    static const FieldKeyTable kArtist = {{"TPE1"}, "ARTIST", ToUtf8(String("\251ART")), "Artist", "", ""};
    static const FieldKeyTable kAlbum = {{"TALB"}, "ALBUM", ToUtf8(String("\251alb")), "Album", "", ""};
    static const FieldKeyTable kAlbumArtist = {{"TPE2"}, "ALBUMARTIST", "aART", "Album Artist", "", ""};
    static const FieldKeyTable kYear = {{"TDRC", "TYER"}, "DATE", ToUtf8(String("\251day")), "Year", "", ""};
    // The trailing
    // "TRACKTOTAL"/"DISCTOTAL" companion keys below are the extended value
    // contract ("N/T") for these two EXISTING codes; see struct KDoc above
    // and MergeXiph/SynthXiph for the value-content gating.
    static const FieldKeyTable kDisc = {{"TPOS"}, "DISCNUMBER", "disk", "Disc", "", "DISCTOTAL"};
    static const FieldKeyTable kTrack = {{"TRCK"}, "TRACKNUMBER", "trkn", "Track", "", "TRACKTOTAL"};
    static const FieldKeyTable kArtTable = {{}, "", "", "", "", ""};
    // Struct KDoc
    // above explains each column's choice. CATALOG_NUMBER's ID3v2 column is
    // intentionally empty (id3v2FrameIds) — its ID3v2 representation is the
    // TXXX description in the 5th initializer instead.
    // MP4 freeform keys below are plain ASCII ("----:com.apple.iTunes:...")
    // — no high-byte atom-name codepoint involved, so (unlike kAlbum/kArtist/
    // etc.'s \251-prefixed 4-char atoms) a literal C++ string is byte-exact
    // as-is; no ToUtf8(String(...)) round trip needed for these two.
    static const FieldKeyTable kLabel = {{"TPUB"}, "LABEL", "----:com.apple.iTunes:LABEL", "Label", "", ""};
    static const FieldKeyTable kCatalogNumber = {{}, "CATALOGNUMBER", "----:com.apple.iTunes:CATALOGNUMBER", "Catalog Number", "CATALOGNUMBER", ""};
    static const FieldKeyTable kGenre = {{"TCON"}, "GENRE", ToUtf8(String("\251gen")), "Genre", "", ""};
    // Struct KDoc above explains each
    // column's choice; upstream mp4itemfactory.cpp receipt there too. ISRC's
    // MP4 column is plain-ASCII freeform (same "no ToUtf8 round trip needed"
    // reasoning as kLabel/kCatalogNumber immediately above). COMPOSER's MP4
    // column IS high-byte (\251wrt) and is therefore routed through
    // ToUtf8(String(...)) exactly like kTitle/kArtist/kAlbum/kYear/kGenre.
    static const FieldKeyTable kIsrc = {{"TSRC"}, "ISRC", "----:com.apple.iTunes:ISRC", "ISRC", "", ""};
    static const FieldKeyTable kComposer = {{"TCOM"}, "COMPOSER", ToUtf8(String("\251wrt")), "Composer", "", ""};

    // Every MP4 column below is PLAIN-ASCII freeform
    // (same "no ToUtf8 round trip needed" reasoning as kLabel/kCatalogNumber/
    // kIsrc above) EXCEPT none of these eight need the high-byte \251-atom
    // treatment at all (no dedicated 4-char atom exists for any of them).
    //  - RELEASE_DATE: ID3v2 write-canonical TDOR (a real spec frame, "Date
    //    of Original Release"), ALSO matching legacy TORY on read/select —
    //    mirrors YEAR's own dual-id {TDRC,TYER} pattern immediately above,
    //    same file/struct precedent, not a novel mechanism. Deliberately
    //    genuinely free of kYear's own {TDRC,TYER,DATE,\251day} keys — a fully disjoint key set.
    //  - STYLE/COUNTRY/BARCODE/PRODUCER/ENGINEER/MIXER: no standard ID3v2
    //    frame exists for any of these — TXXX user-text fallback (the SAME
    //    mechanism kCatalogNumber already rides), keyed by DESCRIPTION.
    //    PRODUCER/ENGINEER/MIXER deliberately do NOT ride TIPL/IPLS (a real
    //    involved-people-list frame) — an independent TXXX avoids a same-
    //    atom collision with a future TIPL writer.
    //  - MEDIA: TMED is a real standard ID3v2 frame ("Media Type") — not a
    //    TXXX fallback, same "real spec frame" tier as TDOR/TMED's Xiph/MP4
    //    siblings below.
    static const FieldKeyTable kReleaseDate = {{"TDOR", "TORY"}, "ORIGINALDATE", "----:com.apple.iTunes:ORIGINALDATE", "Original Date", "", ""};
    static const FieldKeyTable kStyle = {{}, "STYLE", "----:com.apple.iTunes:STYLE", "Style", "STYLE", ""};
    // The MP4 column is taglib's own canonical freeform atom for this PropertyMap key,
    // "----:com.apple.iTunes:MusicBrainz Album Release Country" (`mp4itemfactory.cpp`
    // `namePropertyMap()`, verified by reading that file directly), not the non-canonical
    // "----:com.apple.iTunes:RELEASECOUNTRY"; every one of this table's OTHER seven new MP4
    // keys likewise matches taglib's own canon verbatim, so a PropertyMap readback
    // surfaces it with no special-casing.
    static const FieldKeyTable kCountry = {{}, "RELEASECOUNTRY", "----:com.apple.iTunes:MusicBrainz Album Release Country", "Release Country", "RELEASECOUNTRY", ""};
    static const FieldKeyTable kBarcode = {{}, "BARCODE", "----:com.apple.iTunes:BARCODE", "Barcode", "BARCODE", ""};
    static const FieldKeyTable kMedia = {{"TMED"}, "MEDIA", "----:com.apple.iTunes:MEDIA", "Media", "", ""};
    static const FieldKeyTable kProducer = {{}, "PRODUCER", "----:com.apple.iTunes:PRODUCER", "Producer", "PRODUCER", ""};
    static const FieldKeyTable kEngineer = {{}, "ENGINEER", "----:com.apple.iTunes:ENGINEER", "Engineer", "ENGINEER", ""};
    static const FieldKeyTable kMixer = {{}, "MIXER", "----:com.apple.iTunes:MIXER", "Mixer", "MIXER", ""};

    switch (code) {
        case kFieldTitle: return &kTitle;
        case kFieldArtist: return &kArtist;
        case kFieldAlbum: return &kAlbum;
        case kFieldAlbumArtist: return &kAlbumArtist;
        case kFieldYear: return &kYear;
        case kFieldDisc: return &kDisc;
        case kFieldTrack: return &kTrack;
        case kFieldArt: return &kArtTable;
        case kFieldLabel: return &kLabel;
        case kFieldCatalogNumber: return &kCatalogNumber;
        case kFieldGenre: return &kGenre;
        // Code 11 is RETIRED: no case for it; falls through to default (unrecognized
        // code, silently ignored — MergeTagBlobs's own doc).
        case kFieldIsrc: return &kIsrc;
        case kFieldComposer: return &kComposer;
        case kFieldReleaseDate: return &kReleaseDate;
        case kFieldStyle: return &kStyle;
        case kFieldCountry: return &kCountry;
        case kFieldBarcode: return &kBarcode;
        case kFieldMedia: return &kMedia;
        case kFieldProducer: return &kProducer;
        case kFieldEngineer: return &kEngineer;
        case kFieldMixer: return &kMixer;
        default: return nullptr;
    }
}

std::string Upper(const std::string& s) {
    std::string out = s;
    for (auto& c : out) c = static_cast<char>(::toupper(static_cast<unsigned char>(c)));
    return out;
}

// First 4 bytes of an ID3v2 Frame::render() output are always the 4-char
// frame ID (ID3v2 spec) — a plain byte-level fact of the rendered bytes,
// no TagLib call needed to extract it.
std::string Id3v2FrameIdOf(const std::string& raw) {
    return raw.size() >= 4 ? raw.substr(0, 4) : std::string();
}

// Extracts a TXXX
// (user-defined text) frame's own `description` half-field, straight from
// the raw rendered bytes, WITHOUT reconstructing a taglib Frame object (the
// existing `Id3v2FrameIdOf` above already sets this file's own precedent:
// raw-byte inspection over object reconstruction for merge-time matching —
// `FrameFactory::createFrame` would additionally need an `ID3v2::Header*`
// this byte-blob-level code has no access to).
//
// ID3v2 frame layout (both v2.3 and v2.4 — the header SIZE encoding differs
// between them, but this function never reads the size field at all, only
// scans forward from a fixed offset, so that difference does not matter
// here): 10-byte header (4 id + 4 size + 2 flags), then frame content. For
// a text-family frame (TXXX included), content byte 0 is the text-encoding
// indicator (0=Latin1, 1=UTF-16+BOM, 2=UTF-16BE, 3=UTF-8), then the
// description string, NUL-terminated (one 0x00 byte for encodings 0/3, two
// 0x00 bytes — and 2-byte-aligned — for encodings 1/2), then the value.
//
// ALL FOUR ID3v2 text encodings are matched, not just Latin1/UTF-8: this bridge's own
// write path ([SynthId3v2], via `UserTextIdentificationFrame(description, values,
// String::UTF8)`) always synthesizes TXXX frames as UTF-8, but OTHER taggers (Picard,
// foobar2000) routinely write TXXX descriptions UTF-16-encoded (encoding 1 = UTF-16
// with a leading 2-byte BOM, encoding 2 = UTF-16BE, no BOM). Returning "" for those
// would make [MergeId3v2] treat a pre-existing UTF-16 `TXXX:BARCODE`/`TXXX:CATALOGNUMBER`
// as "not this field": it would pass through `cur`'s frame list UNTOUCHED, and this
// bridge's own UTF-8 TXXX frame would be appended alongside it, landing TWO frames
// under the SAME description on disk. Decoding the description for MATCHING PURPOSES
// ONLY (this function never re-encodes; [SynthId3v2] still always writes UTF-8) closes
// that gap: a foreign same-description UTF-16 frame is REPLACED, not duplicated.
std::string TxxxDescriptionOf(const std::string& raw) {
    if (Id3v2FrameIdOf(raw) != "TXXX") return "";
    if (raw.size() < 11) return "";  // 10-byte header + at least the encoding byte
    const auto encoding = static_cast<uint8_t>(raw[10]);
    if (encoding == 0 || encoding == 3) {
        // Latin1/UTF-8: single NUL-byte terminator (ID3v2 spec).
        size_t pos = 11;
        while (pos < raw.size() && raw[pos] != '\0') pos++;
        return raw.substr(11, pos - 11);
    }
    if (encoding == 1 || encoding == 2) {
        // UTF-16: encoding 1 carries a leading 2-byte BOM (endianness
        // self-describing, consumed by TagLib::String's own UTF16 decoder);
        // encoding 2 is explicit big-endian, no BOM. Either way the NUL
        // terminator is a 2-byte-ALIGNED pair of 0x00 bytes (ID3v2 spec) —
        // scan forward in 2-byte steps from the start of the text (offset
        // 11, per this function's own 10-byte-header + 1-byte-encoding
        // convention) to find it.
        size_t pos = 11;
        while (pos + 1 < raw.size() &&
               !(static_cast<uint8_t>(raw[pos]) == 0 && static_cast<uint8_t>(raw[pos + 1]) == 0)) {
            pos += 2;
        }
        if (pos + 1 >= raw.size()) return "";  // malformed: terminator never found
        const TagLib::ByteVector bv(raw.data() + 11, static_cast<unsigned int>(pos - 11));
        const String decoded(bv, encoding == 1 ? String::UTF16 : String::UTF16BE);
        // Re-encoded to UTF-8 for matching against this bridge's own plain-
        // ASCII description strings ("CATALOGNUMBER", [KeyTableForField]'s
        // own table) — a decode-only round trip, never written back out.
        return decoded.to8Bit(true);
    }
    return "";  // unrecognized encoding byte — hostile/corrupt, never guessed
}

// Forward declaration — defined below (~1531, [ParsePositionTotalPair]'s own
// site), shared by the total-preservation guards in [MergeId3v2]/
// [MergeApe] exactly as [SynthXiph]/[SynthMp4] share it on the
// write-donor side.
bool ParsePositionTotalPair(const std::string& raw, int* outPos, int* outTotal);

// The ONLY
// genuinely shared unit across MP4/ID3v2/APE's three otherwise-independent
// decode/re-render paths is this one-line decision, expressed on TWO
// has-total BOOLEANS each already computed in the container's own NATIVE
// domain — MP4 as an UNSIGNED `u32 != 0` test on the raw wire word, ID3v2/APE
// as `ParsePositionTotalPair` succeeding with `total > 0` — NEVER as two
// signed ints. A legitimate MP4 donor total with the high bit set
// (`0x80000000`) would `static_cast<int>` to NEGATIVE and mis-read as "bare"
// under a signed `> 0` predicate, silently violating rule 2 below (see the
// MP4 leg's own comment at [DecodeMp4IntPair]/[MergeMp4] for where that
// boundary is actually enforced).
//
// Semantics (mirrors [MergeXiph]'s companion-key guard, inverted
// from inter-key to intra-value):
//   1. Donor carries its OWN total (`donorHasTotal`) -> donor value verbatim,
//      byte-exact. Never preserve `cur`'s.
//   2. Donor bare + `cur` has a real total -> re-embed `(donor_pos, cur_total)`.
//   3. Neither has a total -> bare position; nothing to preserve.
//   4. `cur` lacks the field / empty / unparseable -> `curHasTotal=false` ->
//      donor as-is (this predicate returns false; rule 3's case).
// (Rule 5 — a MALFORMED donor -> opaque blind passthrough, unchanged — is
// handled by each container's own decode-failure branch BEFORE this
// predicate is ever consulted; it never coerces a decode failure into
// `donorHasTotal=false`.)
bool ShouldPreserveCurTotal(bool donorHasTotal, bool curHasTotal) {
    return !donorHasTotal && curHasTotal;
}

std::vector<std::string> ReadFrameList(ByteReader* r) {
    std::vector<std::string> out;
    const uint32_t n = r->GetU32();
    for (uint32_t i = 0; i < n && r->ok(); i++) out.push_back(r->GetBlob());
    return out;
}

// Decodes a rendered
// ID3v2 TRCK/TPOS frame's position/total pair via the SAME throwaway-header +
// `FrameFactory` reconstruction template [ExtractFirstEmbeddedPicture] (below,
// `:1990-1994`-ish) already uses for APIC. `FrameFactory` decodes whichever
// on-disk text encoding (Latin1/UTF-8/UTF-16/UTF-16BE) the frame itself
// carries, natively — no manual encoding-byte branch needed here, unlike
// [TxxxDescriptionOf]'s own hand-rolled decode (that one deliberately avoids
// reconstructing a `Frame` object; this one deliberately reuses one, per the
// SAME "no re-derive a wire format by hand" discipline every `Synth*`
// function already follows on the write side). A frame this bridge cannot
// reconstruct as a `TextIdentificationFrame`, or whose field list is empty,
// or whose text isn't a well-formed `ParsePositionTotalPair` value, decodes
// as `false` — the caller's own decode-failure branch treats that as
// "malformed, opaque passthrough" (rule 5), never a coerced `(0, 0)`.
bool DecodeId3v2PositionTotal(const std::string& raw, int* pos, int* total) {
    TagLib::ID3v2::Header header;
    header.setMajorVersion(4);
    auto* factory = TagLib::ID3v2::FrameFactory::instance();
    std::unique_ptr<TagLib::ID3v2::Frame> frame(
            factory->createFrame(ToByteVector(raw), &header));
    auto* tif = dynamic_cast<TagLib::ID3v2::TextIdentificationFrame*>(frame.get());
    if (!tif || tif->fieldList().isEmpty()) return false;
    return ParsePositionTotalPair(ToUtf8(tif->fieldList().front()), pos, total);
}

// Splices selected-field frames from `bak` over `cur`'s own frame list.
// Unselected frames pass through from `cur` byte-untouched, in their
// original relative order; selected fields' surviving output is entirely
// `bak`'s frames for that field (or none at all — a clean "field absent in
// backup" delete-in-current), appended after the kept-current frames.
//
// A selected TRCK/TPOS swap does not blindly carry `bak`'s whole opaque "N/T" string.
// `totalBearingSelectedIds` below
// (built in the SAME selection loop `selectedFrameIds` runs, gated
// exactly as [MergeXiph]'s companion-key guard is — `xiphCompanionKey`
// non-empty iff the field is DISC/TRACK) marks TRCK/TPOS specifically; the
// bak-emit loop below decodes each selected TRCK/TPOS donor frame via
// [DecodeId3v2PositionTotal] and applies [ShouldPreserveCurTotal]: a bare
// donor position with a real pre-existing `cur` total is RE-EMBEDDED
// (donor's own position, `cur`'s total) via `TextIdentificationFrame::
// setText`+`render()` (the [SynthId3v2] idiom, `:1710-1712`-ish) rather than
// silently erased. A donor that fails to decode at all (malformed/foreign)
// passes through byte-unchanged (rule 5 — never coerced, never refused).
// DISC/TRACK's `id3v2FrameIds` is single-element (`{"TPOS"}`/`{"TRCK"}`); on
// `cur`'s side, multiple same-id frames (a foreign/duplicate tag) resolve
// FIRST-match-wins, mirroring [SynthId3v2]'s own "first listed canonical" id
// convention.
bool MergeId3v2(ByteReader* cur, ByteReader* bak,
                 const std::vector<int32_t>& fieldCodes, ByteWriter* w) {
    const std::vector<std::string> curFrames = ReadFrameList(cur);
    if (!cur->ok()) return false;
    const std::vector<std::string> bakFrames = ReadFrameList(bak);
    if (!bak->ok()) return false;

    std::set<std::string> selectedFrameIds;
    // The total-bearing sibling of `selectedFrameIds`:
    // populated ONLY for DISC/TRACK (the same `xiphCompanionKey`-non-empty
    // scoping [MergeXiph] uses for its own companion-key guard), consulted
    // by the bak-emit loop below to gate the total-preservation guard.
    std::set<std::string> totalBearingSelectedIds;
    // The TXXX
    // sibling of `selectedFrameIds` above: CATALOG_NUMBER selects by TXXX
    // DESCRIPTION, not by frame id (every TXXX frame shares the SAME
    // "TXXX" id — matching on id alone would touch every OTHER TXXX frame
    // a file carries too, e.g. a MusicBrainz TXXX tag, which must pass
    // through untouched). See [TxxxDescriptionOf]'s own KDoc for the
    // encoding caveat this matching inherits.
    std::set<std::string> selectedTxxxDescriptions;
    bool selectArt = false;
    for (int32_t code : fieldCodes) {
        if (code == kFieldArt) {
            selectArt = true;
            continue;
        }
        const auto* table = KeyTableForField(code);
        if (!table) continue;  // unrecognized code — ignored defensively
        if (!table->id3v2TxxxDescription.empty()) {
            selectedTxxxDescriptions.insert(table->id3v2TxxxDescription);
        } else {
            for (const auto& id : table->id3v2FrameIds) {
                selectedFrameIds.insert(id);
                if (!table->xiphCompanionKey.empty()) totalBearingSelectedIds.insert(id);
            }
        }
    }
    auto isSelectedTxxx = [&](const std::string& raw) {
        return !selectedTxxxDescriptions.empty() &&
               Id3v2FrameIdOf(raw) == "TXXX" &&
               selectedTxxxDescriptions.count(TxxxDescriptionOf(raw)) != 0;
    };

    std::vector<std::string> output;
    for (const auto& raw : curFrames) {
        const std::string id = Id3v2FrameIdOf(raw);
        if (selectedFrameIds.count(id) != 0) continue;      // replaced below
        if (isSelectedTxxx(raw)) continue;                  // replaced below
        if (selectArt && id == "APIC") continue;            // replaced below
        output.push_back(raw);
    }
    for (const auto& raw : bakFrames) {
        const std::string id = Id3v2FrameIdOf(raw);
        const bool selected = selectedFrameIds.count(id) != 0 || isSelectedTxxx(raw);
        if (!selected) continue;
        if (totalBearingSelectedIds.count(id) == 0) {
            output.push_back(raw);
            continue;
        }
        // Total-preservation guard — `id` is TPOS or TRCK.
        int donorPos = 0, donorTotal = 0;
        if (!DecodeId3v2PositionTotal(raw, &donorPos, &donorTotal)) {
            output.push_back(raw);  // malformed donor — opaque passthrough, unchanged (rule 5)
            continue;
        }
        const bool donorHasTotal = donorTotal > 0;
        int curTotal = 0;
        bool curHasTotal = false;
        for (const auto& curRaw : curFrames) {
            if (Id3v2FrameIdOf(curRaw) != id) continue;
            int curPos = 0, ct = 0;
            curHasTotal = DecodeId3v2PositionTotal(curRaw, &curPos, &ct) && ct > 0;
            if (curHasTotal) curTotal = ct;
            break;  // FIRST match wins — mirrors SynthId3v2's own canonical-id convention
        }
        if (ShouldPreserveCurTotal(donorHasTotal, curHasTotal)) {
            TagLib::ID3v2::TextIdentificationFrame reembedded(ToByteVector(id), String::UTF8);
            reembedded.setText(String(std::to_string(donorPos) + "/" + std::to_string(curTotal), String::UTF8));
            output.push_back(ToStdString(reembedded.render()));
        } else {
            output.push_back(raw);  // donor carries its own total, or neither side has one
        }
    }
    if (selectArt) {
        for (const auto& raw : bakFrames) {
            if (Id3v2FrameIdOf(raw) == "APIC") output.push_back(raw);
        }
    }

    w->PutU32(static_cast<uint32_t>(output.size()));
    for (const auto& raw : output) w->PutBlob(raw);
    return true;
}

// Entries hold RAW value
// blobs, never a decoded `StringList` — mirrors `RelayMp4ItemValue`'s own
// byte-pass-through technique exactly, and for the identical reason. The
// alternative of decoding each value through `GetStringList`
// (UTF-8 bytes -> `TagLib::String`, internally UTF-16) and re-encoded on
// output via `PutStringList` (`TagLib::String` -> UTF-8 bytes again) —
// content-exact for well-formed UTF-8, but NOT provably byte-exact (a
// decode/re-encode round trip is not a documented identity for every
// possible byte sequence a `String` constructor accepts). An unselected
// Xiph field must be as byte-untouched as an unselected ID3v2 frame or MP4
// item — this struct/these functions relay the exact captured bytes
// straight through, with no `TagLib::String` ever constructed for an
// unselected (or a selected-and-kept-from-backup) field's value.
struct XiphEntry {
    std::string key;
    std::vector<std::string> valueBlobs;  // raw UTF-8 byte blobs, relayed verbatim
};

bool ReadXiphFields(ByteReader* r, std::vector<XiphEntry>* out) {
    const uint32_t n = r->GetU32();
    for (uint32_t i = 0; i < n && r->ok(); i++) {
        XiphEntry e;
        e.key = r->GetBlob();
        if (!r->ok()) return false;
        const uint32_t valueCount = r->GetU32();
        if (!r->ok()) return false;
        for (uint32_t j = 0; j < valueCount && r->ok(); j++) {
            e.valueBlobs.push_back(r->GetBlob());
        }
        if (!r->ok()) return false;
        out->push_back(std::move(e));
    }
    return r->ok();
}

bool MergeXiph(ByteReader* cur, ByteReader* bak,
               const std::vector<int32_t>& fieldCodes, ByteWriter* w) {
    std::vector<XiphEntry> curFields, bakFields;
    if (!ReadXiphFields(cur, &curFields)) return false;
    if (!ReadXiphFields(bak, &bakFields)) return false;

    std::set<std::string> selectedKeysUpper;
    for (int32_t code : fieldCodes) {
        const auto* table = KeyTableForField(code);
        if (!table || table->xiphKey.empty()) continue;  // ART: no Xiph key
        selectedKeysUpper.insert(Upper(table->xiphKey));
        // The TRACKTOTAL/DISCTOTAL
        // companion key enters the selection set ONLY when the BACKUP blob
        // itself actually carries a distinct entry under that companion
        // key. This is the blob-layer expression of "value carries a
        // total" — by the time a value reaches this merge, a genuine "N/T"
        // has already been SPLIT into two separate Xiph fields by whichever
        // Synth*/CaptureXiph pass produced `bak` (SynthXiph's own split, or
        // a real file this bridge or another tool already wrote with both
        // fields present); TRACKNUMBER/DISCNUMBER's OWN value is bare
        // either way post-split, so inspecting IT for "/" would never see
        // the total. Selecting the companion key unconditionally off
        // field-code selection alone (ignoring whether `bak` actually has
        // one) would instead erase a pre-existing TRACKTOTAL/DISCTOTAL this
        // bridge never wrote whenever a bare position-only value is merged
        // in — the hazard this guard prevents.
        if (!table->xiphCompanionKey.empty()) {
            bool bakHasCompanion = false;
            for (const auto& e : bakFields) {
                if (Upper(e.key) == Upper(table->xiphCompanionKey)) {
                    bakHasCompanion = true;
                    break;
                }
            }
            if (bakHasCompanion) selectedKeysUpper.insert(Upper(table->xiphCompanionKey));
        }
    }

    // NOTE (reorder — same caveat MergeId3v2 documents at its own
    // splice site): surviving backup entries are APPENDED after the kept-
    // current entries, not spliced in at the ORIGINAL structural position
    // a selected key held in `cur`. Each entry's own bytes are
    // byte-exact (see struct doc above), but the LIST's structural order
    // is not preserved — the "value-faithful, none dropped" contract
    // is met; a hypothetical caller relying on field-declaration ORDER
    // surviving a field-level revert would not be.
    std::vector<XiphEntry> output;
    for (const auto& e : curFields) {
        if (selectedKeysUpper.count(Upper(e.key)) != 0) continue;
        output.push_back(e);
    }
    for (const auto& e : bakFields) {
        if (selectedKeysUpper.count(Upper(e.key)) != 0) output.push_back(e);
    }

    w->PutU32(static_cast<uint32_t>(output.size()));
    for (const auto& e : output) {
        w->PutBlob(e.key);
        w->PutU32(static_cast<uint32_t>(e.valueBlobs.size()));
        for (const auto& v : e.valueBlobs) w->PutBlob(v);
    }
    return true;
}

// Relays one MP4 item's typed VALUE (not its key) from `r` to `w` without
// semantically interpreting it — mirrors CaptureMp4's writer half and
// WriteMp4's reader half combined into one pass-through. Returns false on
// an unrecognized/corrupt type tag (hostile blob — never applied partially).
//
// LOCKSTEP WARNING: this `switch` is a THIRD
// independent re-derivation of the `TagLib::MP4::Item::Type` wire shape —
// `CaptureMp4` (writer), `WriteMp4` (reader), and this function (reader
// AND writer, fused) each hand-encode/decode the SAME per-type layout.
// There is no shared helper the three delegate to, and no `static_assert`/compile-time check
// ties them together — the same three-way lockstep discipline this file's
// `kMagic`/`kVersion` constants already carry a comment for, but enforced
// only by code review, not the compiler. Any FUTURE `MP4::Item::Type`
// support (or a change to an existing type's layout) MUST update all
// three in the same change, or a blob written by one becomes
// unparseable/misparsed by another.
//
// LOCKSTEP ADDENDUM: [DecodeMp4IntPair] (below, near [MergeMp4]) is a
// 4th site that knows the `IntPair` wire layout — it reads a
// self-contained `Mp4Entry::encoded` buffer, not the wire `ByteReader`
// stream this function consumes, so it cannot literally delegate to this
// `switch`. [EncodeMp4IntPair] (extracted from [SynthMp4]'s own inline
// IntPair write) is a SHARED writer used by both [SynthMp4] and [MergeMp4]'s
// re-embed branch: it adds no second independent IntPair writer. A full `IntPair`
// codec consolidation across all four sites is NOT attempted here.
bool RelayMp4ItemValue(ByteReader* r, ByteWriter* w, uint8_t type) {
    switch (static_cast<TagLib::MP4::Item::Type>(type)) {
        case TagLib::MP4::Item::Type::Void:
            break;
        case TagLib::MP4::Item::Type::Bool:
        case TagLib::MP4::Item::Type::Byte: {
            const uint8_t v = r->GetU8();
            if (!r->ok()) return false;
            w->PutU8(v);
            break;
        }
        case TagLib::MP4::Item::Type::Int:
        case TagLib::MP4::Item::Type::UInt: {
            const uint32_t v = r->GetU32();
            if (!r->ok()) return false;
            w->PutU32(v);
            break;
        }
        case TagLib::MP4::Item::Type::LongLong: {
            const uint64_t v = r->GetU64();
            if (!r->ok()) return false;
            w->PutU64(v);
            break;
        }
        case TagLib::MP4::Item::Type::IntPair: {
            const uint32_t a = r->GetU32();
            const uint32_t b = r->GetU32();
            if (!r->ok()) return false;
            w->PutU32(a);
            w->PutU32(b);
            break;
        }
        case TagLib::MP4::Item::Type::StringList: {
            const uint32_t n = r->GetU32();
            if (!r->ok()) return false;
            w->PutU32(n);
            for (uint32_t i = 0; i < n && r->ok(); i++) w->PutBlob(r->GetBlob());
            if (!r->ok()) return false;
            break;
        }
        case TagLib::MP4::Item::Type::ByteVectorList: {
            const uint32_t n = r->GetU32();
            if (!r->ok()) return false;
            w->PutU32(n);
            for (uint32_t i = 0; i < n && r->ok(); i++) w->PutBlob(r->GetBlob());
            if (!r->ok()) return false;
            break;
        }
        default:
            return false;  // unrecognized type in a blob being merged — hostile/corrupt
    }
    return true;
}

struct Mp4Entry {
    std::string key;
    std::vector<uint8_t> encoded;  // self-contained: u8 type + relayed value bytes
};

bool ReadMp4Items(ByteReader* r, std::vector<Mp4Entry>* out) {
    const uint32_t n = r->GetU32();
    for (uint32_t i = 0; i < n && r->ok(); i++) {
        Mp4Entry e;
        e.key = r->GetBlob();
        if (!r->ok()) return false;
        const uint8_t type = r->GetU8();
        if (!r->ok()) return false;
        ByteWriter itemW;
        itemW.PutU8(type);
        if (!RelayMp4ItemValue(r, &itemW, type)) return false;
        e.encoded = itemW.data();
        out->push_back(std::move(e));
    }
    return r->ok();
}

// Decode-only reader
// over a self-contained `Mp4Entry::encoded` buffer (see the LOCKSTEP
// ADDENDUM above [RelayMp4ItemValue] for why this cannot delegate to that
// switch). Checks the type byte == `IntPair` FIRST — a foreign file
// mislabelling `trkn`/`disk` as some other `MP4::Item::Type` must decode-fail
// here, never reinterpret the following bytes as if they genuinely were an
// `IntPair`.
bool DecodeMp4IntPair(const std::vector<uint8_t>& encoded, uint32_t* pos, uint32_t* total) {
    if (encoded.empty()) return false;
    ByteReader r(encoded.data(), encoded.size());
    const uint8_t type = r.GetU8();
    if (!r.ok() || static_cast<TagLib::MP4::Item::Type>(type) != TagLib::MP4::Item::Type::IntPair) {
        return false;
    }
    *pos = r.GetU32();
    *total = r.GetU32();
    return r.ok();
}

// Shared writer, extracted from [SynthMp4]'s own inline IntPair write (see
// the LOCKSTEP ADDENDUM above [RelayMp4ItemValue]) — used by both [SynthMp4]
// (byte-identical output) and this function's own
// re-embed branch below.
std::vector<uint8_t> EncodeMp4IntPair(uint32_t pos, uint32_t total) {
    ByteWriter w;
    w.PutU8(static_cast<uint8_t>(TagLib::MP4::Item::Type::IntPair));
    w.PutU32(pos);
    w.PutU32(total);
    return w.data();
}

// A selected `trkn`/`disk` swap does not blindly carry `bak`'s WHOLE `IntPair` atom
// unconditionally. `totalBearingKeys`
// below (built in the SAME selection loop `selectedKeys` runs, gated
// exactly as [MergeXiph]'s companion-key guard is — `xiphCompanionKey`
// non-empty iff the field is DISC/TRACK) marks `trkn`/`disk` specifically;
// the bak-emit loop decodes each selected donor atom via [DecodeMp4IntPair]
// and applies [ShouldPreserveCurTotal] on the RAW `u32` total words — never
// through the signed `ParsePositionTotalPair`/`std::stoi` path (an MP4 donor total
// with the high bit set, e.g. `0x80000000`, would `static_cast<int>` NEGATIVE
// and mis-read as "bare" under a signed predicate). A bare donor position
// with a real pre-existing `cur` total is RE-EMBEDDED — `cur`'s RAW `u32`
// total copied verbatim via [EncodeMp4IntPair], never re-derived through a
// string round trip — rather than silently erased. A donor atom that fails
// to decode as an `IntPair` at all (malformed/mislabelled) passes through
// byte-unchanged (rule 5 — never coerced, never refused). Divergence from
// [MergeXiph]: this container cannot distinguish "total absent" from
// "total literally 0" — `(N, 0)` is [SynthMp4]'s own documented "unknown
// total" sentinel, so gating on `!= 0` is correct AND a conscious departure
// from Xiph's exact-key-presence test.
bool MergeMp4(ByteReader* cur, ByteReader* bak,
              const std::vector<int32_t>& fieldCodes, ByteWriter* w) {
    std::vector<Mp4Entry> curItems, bakItems;
    if (!ReadMp4Items(cur, &curItems)) return false;
    if (!ReadMp4Items(bak, &bakItems)) return false;

    std::set<std::string> selectedKeys;  // MP4 atom names are exact-case
    // The total-bearing sibling of `selectedKeys`:
    // populated ONLY for DISC/TRACK (`xiphCompanionKey` non-empty), consulted
    // by the bak-emit loop below to gate the total-preservation guard.
    std::set<std::string> totalBearingKeys;
    for (int32_t code : fieldCodes) {
        const auto* table = KeyTableForField(code);
        if (!table || table->mp4Key.empty()) continue;  // ART: no MP4 item key
        selectedKeys.insert(table->mp4Key);
        if (!table->xiphCompanionKey.empty()) totalBearingKeys.insert(table->mp4Key);
    }

    std::vector<Mp4Entry> output;
    for (const auto& e : curItems) {
        if (selectedKeys.count(e.key) != 0) continue;
        output.push_back(e);
    }
    for (const auto& e : bakItems) {
        if (selectedKeys.count(e.key) == 0) continue;
        if (totalBearingKeys.count(e.key) == 0) {
            output.push_back(e);
            continue;
        }
        // Total-preservation guard — `e.key` is `trkn` or `disk`.
        uint32_t donorPos = 0, donorTotal = 0;
        if (!DecodeMp4IntPair(e.encoded, &donorPos, &donorTotal)) {
            output.push_back(e);  // malformed/mislabelled donor atom — opaque passthrough (rule 5)
            continue;
        }
        const bool donorHasTotal = donorTotal != 0;
        uint32_t curTotal = 0;
        bool curHasTotal = false;
        for (const auto& curE : curItems) {
            if (curE.key != e.key) continue;
            uint32_t curPos = 0, ct = 0;
            curHasTotal = DecodeMp4IntPair(curE.encoded, &curPos, &ct) && ct != 0;
            if (curHasTotal) curTotal = ct;
            break;  // FIRST match wins (MP4 item maps are key-unique in practice)
        }
        if (ShouldPreserveCurTotal(donorHasTotal, curHasTotal)) {
            Mp4Entry reembedded;
            reembedded.key = e.key;
            reembedded.encoded = EncodeMp4IntPair(donorPos, curTotal);
            output.push_back(reembedded);
        } else {
            output.push_back(e);  // donor carries its own total, or neither side has one
        }
    }

    w->PutU32(static_cast<uint32_t>(output.size()));
    for (const auto& e : output) {
        w->PutBlob(e.key);
        w->PutBytes(e.encoded.data(), e.encoded.size());
    }
    return true;
}

struct ApeEntry {
    std::string key;  // empty iff key-extraction failed (see ReadApeItems)
    std::string raw;  // exact Item::render() bytes, relayed verbatim
};

bool ReadApeItems(ByteReader* r, std::vector<ApeEntry>* out) {
    const uint32_t n = r->GetU32();
    for (uint32_t i = 0; i < n && r->ok(); i++) {
        std::string raw = r->GetBlob();
        if (!r->ok()) return false;

        ApeEntry e;
        e.raw = raw;
        // Key extraction for matching only — same CWE-125 hostile-parse
        // guard WriteApe applies before ever calling APE::Item::parse()
        // (see that function's own comment for the upstream precondition
        // this replicates). An item that fails the guard gets an EMPTY
        // key: it never matches any selected field (fail-closed on
        // selection) but is still carried through untouched in the
        // "current, unselected" pass-through below (fail-open on
        // preservation) — never silently dropped just because it resisted
        // key-extraction.
        const ByteVector bv = ToByteVector(raw);
        if (bv.size() >= 11 && bv.find('\0', 8) >= 0) {
            TagLib::APE::Item item;
            item.parse(bv);
            e.key = ToUtf8(item.key());
        }
        out->push_back(std::move(e));
    }
    return r->ok();
}

// Decodes an APE item's
// position/total pair via `TagLib::APE::Item::parse` behind the SAME CWE-125
// hostile-parse guard [ReadApeItems] applies before ever calling `parse()`
// (above, `:1538`-ish) — never a raw parse of untrusted bytes.
bool DecodeApePositionTotal(const std::string& raw, int* pos, int* total) {
    const ByteVector bv = ToByteVector(raw);
    if (bv.size() < 11 || bv.find('\0', 8) < 0) return false;
    TagLib::APE::Item item;
    item.parse(bv);
    return ParsePositionTotalPair(ToUtf8(item.toString()), pos, total);
}

// A selected "Track"/"Disc" swap does not blindly carry `bak`'s WHOLE opaque "N/T" item
// text. `totalBearingKeysUpper` below
// (built in the SAME selection loop `selectedKeysUpper` runs, gated
// exactly as [MergeXiph]'s companion-key guard is — `xiphCompanionKey`
// non-empty iff the field is DISC/TRACK) marks "TRACK"/"DISC" specifically;
// the bak-emit loop below decodes each selected donor item via
// [DecodeApePositionTotal] and applies [ShouldPreserveCurTotal]. Key
// matching case-folds via `Upper()` IDENTICALLY to `matches()` below
// (a lowercase foreign "track" key must still
// preserve). A bare donor position with a real pre-existing `cur` total is
// RE-EMBEDDED — via `APE::Item(key, StringList)` ctor + `render()` (the
// [SynthApe] idiom, `:1869-1872`-ish), preserving the DONOR's own original
// key casing — rather than silently erased. A donor item that fails to
// decode at all (malformed/foreign-shaped) passes through byte-unchanged
// (rule 5 — never coerced, never refused); this guard does NOT disturb the
// ART dual-path branch below.
bool MergeApe(ByteReader* cur, ByteReader* bak,
              const std::vector<int32_t>& fieldCodes, ByteWriter* w) {
    std::vector<ApeEntry> curItems, bakItems;
    if (!ReadApeItems(cur, &curItems)) return false;
    if (!ReadApeItems(bak, &bakItems)) return false;

    std::set<std::string> selectedKeysUpper;
    // The total-bearing sibling of `selectedKeysUpper`:
    // populated ONLY for DISC/TRACK (`xiphCompanionKey` non-empty), consulted
    // by the bak-emit loop below to gate the total-preservation guard.
    std::set<std::string> totalBearingKeysUpper;
    bool selectArt = false;
    for (int32_t code : fieldCodes) {
        if (code == kFieldArt) {
            selectArt = true;
            continue;
        }
        const auto* table = KeyTableForField(code);
        if (!table || table->apeKey.empty()) continue;
        selectedKeysUpper.insert(Upper(table->apeKey));
        if (!table->xiphCompanionKey.empty()) totalBearingKeysUpper.insert(Upper(table->apeKey));
    }

    // CARRY (APE dual-path ART quirk, from this file's own design
    // note): cover art rides BOTH as a raw "Cover Art (Front/Back)"-keyed
    // item (CaptureApe captures ALL items, no cover-art exclusion unlike
    // MP4) AND via the generic picture section (CapturePictures runs
    // unconditionally for every non-ID3v2 kind, APE included). Selecting
    // ART must therefore ALSO swap/drop these raw items — or a stale
    // duplicate could survive a merge that only swapped the picture
    // section, landing a WriteTag whose raw APE item and whose generic
    // picture disagree.
    auto matches = [&](const std::string& key) {
        const std::string up = Upper(key);
        if (selectedKeysUpper.count(up) != 0) return true;
        if (selectArt && up.rfind("COVER ART", 0) == 0) return true;
        return false;
    };

    std::vector<ApeEntry> output;
    for (const auto& e : curItems) {
        if (matches(e.key)) continue;
        output.push_back(e);
    }
    for (const auto& e : bakItems) {
        if (!matches(e.key)) continue;
        const std::string upKey = Upper(e.key);
        if (totalBearingKeysUpper.count(upKey) == 0) {
            output.push_back(e);
            continue;
        }
        // Total-preservation guard — `upKey` is "TRACK" or "DISC".
        int donorPos = 0, donorTotal = 0;
        if (!DecodeApePositionTotal(e.raw, &donorPos, &donorTotal)) {
            output.push_back(e);  // malformed donor — opaque passthrough, unchanged (rule 5)
            continue;
        }
        const bool donorHasTotal = donorTotal > 0;
        int curTotal = 0;
        bool curHasTotal = false;
        for (const auto& curE : curItems) {
            if (Upper(curE.key) != upKey) continue;
            int curPos = 0, ct = 0;
            curHasTotal = DecodeApePositionTotal(curE.raw, &curPos, &ct) && ct > 0;
            if (curHasTotal) curTotal = ct;
            break;  // FIRST match wins
        }
        if (ShouldPreserveCurTotal(donorHasTotal, curHasTotal)) {
            TagLib::StringList sl;
            sl.append(String(std::to_string(donorPos) + "/" + std::to_string(curTotal), String::UTF8));
            TagLib::APE::Item reembedded(String(e.key, String::UTF8), sl);
            ApeEntry newEntry;
            newEntry.key = e.key;
            newEntry.raw = ToStdString(reembedded.render());
            output.push_back(newEntry);
        } else {
            output.push_back(e);  // donor carries its own total, or neither side has one
        }
    }

    w->PutU32(static_cast<uint32_t>(output.size()));
    for (const auto& e : output) w->PutBlob(e.raw);
    return true;
}

// -----------------------------------------------------------------------
// Donor-blob synthesis ("forward-
// apply encode"). See taglib_native_bridge.h's SynthesizeDonorBlob doc for
// the full contract. Each SynthXxx below builds ONLY the entries for the
// caller-selected fields, via TagLib's own public construction/render API
// — never a hand-assembled byte layout — so the synthesized bytes are
// exactly what taglib itself would produce for that field.
// -----------------------------------------------------------------------

// `artEntries`: N pictures (see taglib_native_bridge.h's
// SynthesizeDonorBlob/ArtEntry docs). ID3v2 pictures ride as ordinary APIC
// frames inside the frame list (this file's own top-of-file design note) —
// never the generic picture section — so caller-selected art lands here, as
// one more rendered frame PER entry, rather than in the (always-empty, for
// this TagKind) picture section SynthesizeDonorBlob's caller appends after
// this function returns.
bool SynthId3v2(ByteWriter* w, const std::vector<int32_t>& fieldCodes,
                 const std::vector<std::string>& values,
                 const std::vector<ArtEntry>& artEntries) {
    w->PutU8(static_cast<uint8_t>(TagKind::kId3v2Frames));
    std::vector<ByteVector> rendered;
    rendered.reserve(fieldCodes.size() + artEntries.size());
    for (size_t i = 0; i < fieldCodes.size(); i++) {
        const auto* table = KeyTableForField(fieldCodes[i]);
        const bool isTxxx = table && !table->id3v2TxxxDescription.empty();
        if (!table || (table->id3v2FrameIds.empty() && !isTxxx)) {
            LOGE("SynthId3v2: field code %d has no ID3v2 frame mapping", fieldCodes[i]);
            return false;
        }
        if (isTxxx) {
            // CATALOG_NUMBER synthesizes as a TXXX user-text frame, keyed
            // by DESCRIPTION rather than a dedicated 4-char frame id
            // (struct KDoc on FieldKeyTable, above). The direct
            // (description, values, encoding) constructor avoids any
            // setDescription()/setText() call-order hazard (setText on the
            // base TextIdentificationFrame replaces the WHOLE field list,
            // description included, if called after setDescription).
            TagLib::ID3v2::UserTextIdentificationFrame frame(
                String(table->id3v2TxxxDescription, String::UTF8),
                StringList(String(values[i], String::UTF8)),
                String::UTF8);
            rendered.push_back(frame.render());
            continue;
        }
        // The FIRST listed frame id is the canonical WRITE id for this
        // field (KeyTableForField's own doc: YEAR lists {TDRC, TYER} for
        // READ/SELECT matching against either ID3v2 minor version, but
        // taglib's own setYear() always WRITES TDRC — this mirrors that).
        const ByteVector frameId = ToByteVector(table->id3v2FrameIds.front());
        TagLib::ID3v2::TextIdentificationFrame frame(frameId, String::UTF8);
        frame.setText(String(values[i], String::UTF8));
        rendered.push_back(frame.render());
    }
    for (const auto& entry : artEntries) {
        // TagLib's OWN public frame-construction/render API (never a
        // hand-assembled APIC byte layout) — same discipline every other
        // Synth* function in this file already follows. `entry.typeCode`
        // is validated (3=Front Cover / 4=Back Cover only) by
        // [SynthesizeDonorBlob] before this function is ever called, so
        // the cast below is safe — `AttachedPictureFrame::Type` and
        // `Utils::pictureTypeToString`'s int space are the SAME numbering
        // (`toolkit/tpicturetype.h`'s `DECLARE_PICTURE_TYPE_ENUM`).
        TagLib::ID3v2::AttachedPictureFrame pic;
        pic.setMimeType(String(entry.mime, String::UTF8));
        pic.setType(static_cast<TagLib::ID3v2::AttachedPictureFrame::Type>(entry.typeCode));
        pic.setDescription(String(entry.description, String::UTF8));
        pic.setPicture(ToByteVector(entry.bytes));
        rendered.push_back(pic.render());
    }
    w->PutU32(static_cast<uint32_t>(rendered.size()));
    for (const auto& bv : rendered) w->PutBlob(ToStdString(bv));
    return true;
}

// Validates a "N" or "N/T" position/total pair, shared by [SynthMp4]'s IntPair encode and
// [SynthXiph]'s totals-companion split, so both refuse or accept identically.
// Splits on the FIRST "/"; each half must
// be a well-formed non-negative integer with no trailing garbage and no
// further "/" (a malformed total like "5/14/3" is refused, not silently
// truncated at the second slash) — malformed input refuses the WHOLE call
// rather than being coerced or dropped, uniform across both callers.
bool ParsePositionTotalPair(const std::string& raw, int* outPos, int* outTotal) {
    const auto slashPos = raw.find('/');
    const std::string posStr = slashPos == std::string::npos ? raw : raw.substr(0, slashPos);
    const std::string totalStr = slashPos == std::string::npos ? "0" : raw.substr(slashPos + 1);
    if (totalStr.find('/') != std::string::npos) return false;  // e.g. "5/14/3" — refused, not truncated
    try {
        size_t consumed = 0;
        *outPos = std::stoi(posStr, &consumed);
        if (consumed != posStr.size() || *outPos < 0) return false;
        consumed = 0;
        *outTotal = std::stoi(totalStr, &consumed);
        if (consumed != totalStr.size() || *outTotal < 0) return false;
    } catch (const std::exception&) {
        return false;
    }
    return true;
}

bool SynthXiph(ByteWriter* w, const std::vector<int32_t>& fieldCodes,
               const std::vector<std::string>& values) {
    w->PutU8(static_cast<uint8_t>(TagKind::kXiphFields));
    // kFieldTrack/kFieldDisc with a "N/T" value split into a
    // bare-position TRACKNUMBER/DISCNUMBER entry PLUS a companion
    // TRACKTOTAL/DISCTOTAL entry, gated purely on the VALUE containing "/"
    // (never on field-code selection alone — the same gate MergeXiph
    // applies). A bare "N" value (no "/") writes only the single position
    // entry.
    //
    // EVERY totals-carrier value (split OR bare) is validated via the
    // shared [ParsePositionTotalPair], not just the split case: TRACKNUMBER/
    // DISCNUMBER are numeric position fields in every container, so a bare
    // non-numeric value is exactly as malformed as a bad "N/T" split —
    // uniform with SynthMp4, which numeric-validates its bare
    // case too. Only the VALIDATED-NUMERIC gate is shared; the value ITSELF
    // still lands as its original substring (preserves e.g. a leading-zero
    // "03" byte-for-byte) — never a re-serialized int, unlike MP4's IntPair.
    std::vector<std::pair<std::string, std::string>> entries;  // key, value
    entries.reserve(fieldCodes.size());
    for (size_t i = 0; i < fieldCodes.size(); i++) {
        const auto* table = KeyTableForField(fieldCodes[i]);
        if (!table || table->xiphKey.empty()) {
            LOGE("SynthXiph: field code %d has no Xiph key mapping", fieldCodes[i]);
            return false;
        }
        const bool isTotalCarrier = !table->xiphCompanionKey.empty();
        if (isTotalCarrier) {
            int parsedPos = 0, parsedTotal = 0;
            if (!ParsePositionTotalPair(values[i], &parsedPos, &parsedTotal)) {
                LOGE("SynthXiph: field code %d value %s is not a well-formed "
                     "non-negative integer (or \"N/T\" pair) — refused rather than coerced",
                     fieldCodes[i], values[i].c_str());
                return false;
            }
            const auto slashPos = values[i].find('/');
            if (slashPos != std::string::npos) {
                entries.emplace_back(table->xiphKey, values[i].substr(0, slashPos));
                entries.emplace_back(table->xiphCompanionKey, values[i].substr(slashPos + 1));
            } else {
                entries.emplace_back(table->xiphKey, values[i]);
            }
        } else {
            entries.emplace_back(table->xiphKey, values[i]);
        }
    }
    w->PutU32(static_cast<uint32_t>(entries.size()));
    for (const auto& [key, value] : entries) {
        w->PutBlob(key);
        w->PutU32(1);         // one value for this key
        w->PutBlob(value);    // already-UTF-8 bytes from the JVM caller
    }
    return true;
}

// DISC/TRACK -> MP4::Item::Type::IntPair ("(n, 0)" — total unknown, the
// same convention taglib itself uses for a position with no known total).
// Every other supported field -> a single-element StringList item, the
// type taglib's own setTitle()/setArtist()/etc. produce for these atoms.
bool SynthMp4(ByteWriter* w, const std::vector<int32_t>& fieldCodes,
              const std::vector<std::string>& values) {
    w->PutU8(static_cast<uint8_t>(TagKind::kMp4Items));
    w->PutU32(static_cast<uint32_t>(fieldCodes.size()));
    for (size_t i = 0; i < fieldCodes.size(); i++) {
        const auto* table = KeyTableForField(fieldCodes[i]);
        if (!table || table->mp4Key.empty()) {
            LOGE("SynthMp4: field code %d has no MP4 key mapping", fieldCodes[i]);
            return false;
        }
        w->PutBlob(table->mp4Key);
        if (fieldCodes[i] == kFieldDisc || fieldCodes[i] == kFieldTrack) {
            // Accepts "N/T" (position/total), splitting on the FIRST "/" into the IntPair's two
            // words; a bare "N" (no "/") keeps the "(N, 0)" convention. MergeMp4 needs no matching
            // change (it swaps the whole atom verbatim, whichever shape it holds). The validation
            // rides the shared [ParsePositionTotalPair].
            //
            // The encode rides the shared [EncodeMp4IntPair] (see the LOCKSTEP ADDENDUM above
            // [RelayMp4ItemValue]); [MergeMp4]'s re-embed branch uses the SAME writer.
            int parsedPos = 0, parsedTotal = 0;
            if (!ParsePositionTotalPair(values[i], &parsedPos, &parsedTotal)) {
                LOGE("SynthMp4: field code %d value %s is not a well-formed "
                     "non-negative integer (or \"N/T\" pair) — refused rather than coerced",
                     fieldCodes[i], values[i].c_str());
                return false;
            }
            const std::vector<uint8_t> encoded =
                    EncodeMp4IntPair(static_cast<uint32_t>(parsedPos), static_cast<uint32_t>(parsedTotal));
            w->PutBytes(encoded.data(), encoded.size());
        } else {
            w->PutU8(static_cast<uint8_t>(TagLib::MP4::Item::Type::StringList));
            StringList sl;
            sl.append(String(values[i], String::UTF8));
            PutStringList(w, sl);
        }
    }
    return true;
}

bool SynthApe(ByteWriter* w, const std::vector<int32_t>& fieldCodes,
              const std::vector<std::string>& values) {
    w->PutU8(static_cast<uint8_t>(TagKind::kApeItems));
    std::vector<ByteVector> rendered;
    rendered.reserve(fieldCodes.size());
    for (size_t i = 0; i < fieldCodes.size(); i++) {
        const auto* table = KeyTableForField(fieldCodes[i]);
        if (!table || table->apeKey.empty()) {
            LOGE("SynthApe: field code %d has no APE key mapping", fieldCodes[i]);
            return false;
        }
        StringList sl;
        sl.append(String(values[i], String::UTF8));
        TagLib::APE::Item item(String(table->apeKey, String::UTF8), sl);
        rendered.push_back(item.render());
    }
    w->PutU32(static_cast<uint32_t>(rendered.size()));
    for (const auto& bv : rendered) w->PutBlob(ToStdString(bv));
    return true;
}

// Verbatim relay of the pictures section (see the blob-format comment at
// the top of this file) from `r` to `w`, with no semantic interpretation —
// used both for "ART not selected, keep current's pictures" and "ART
// selected, take backup's pictures" (the caller picks which reader to pass).
bool CopyPictureSection(ByteReader* r, ByteWriter* w) {
    const uint32_t count = r->GetU32();
    if (!r->ok()) return false;
    w->PutU32(count);
    for (uint32_t i = 0; i < count && r->ok(); i++) {
        const std::string mime = r->GetBlob();
        const std::string desc = r->GetBlob();
        const std::string ptype = r->GetBlob();
        const std::string data = r->GetBlob();
        if (!r->ok()) return false;
        w->PutBlob(mime);
        w->PutBlob(desc);
        w->PutBlob(ptype);
        w->PutBlob(data);
    }
    return r->ok();
}

// Parses a blob's header (magic/version/kind) via `r` (already constructed
// over the blob's bytes) — shared preamble for both sides of a merge.
bool ReadBlobHeader(ByteReader* r, TagKind* outKind) {
    const uint32_t magic = r->GetU32();
    const uint32_t version = r->GetU32();
    if (!r->ok() || magic != kMagic || version != kVersion) return false;
    *outKind = static_cast<TagKind>(r->GetU8());
    return r->ok();
}

}  // namespace

// See this function's own doc in taglib_native_bridge.h. Reuses the
// SAME structural readers MergeTagBlobs already relies on
// (ReadFrameList/ReadXiphFields/ReadMp4Items/ReadApeItems) purely to ADVANCE
// the cursor past the tag-kind section, discarding the parsed values —
// nothing here constructs a TagLib::File or re-opens anything.
bool BlobHasEmbeddedPicture(const std::vector<uint8_t>& blob, bool* outHasPicture) {
    ByteReader r(blob.data(), blob.size());
    TagKind kind;
    if (!ReadBlobHeader(&r, &kind)) return false;

    if (kind == TagKind::kId3v2Frames) {
        // ID3v2 pictures ride inside the frame list itself (the trailing
        // picture-count word is unconditionally 0 for this kind — see
        // CaptureId3v2/CapturePictures) — scan the rendered frame IDs for an
        // APIC frame instead of reading a picture-count trailer.
        const std::vector<std::string> frames = ReadFrameList(&r);
        if (!r.ok()) return false;
        bool found = false;
        for (const auto& raw : frames) {
            if (Id3v2FrameIdOf(raw) == "APIC") {
                found = true;
                break;
            }
        }
        *outHasPicture = found;
        return true;
    }

    // Every other TagKind: fully consume the tag-kind-specific section
    // (discarding the parsed entries — this call only needs to ADVANCE the
    // cursor to the trailing generic-picture section CapturePictures always
    // appends for a non-ID3v2 blob) then read that section's leading count.
    bool sectionOk = false;
    switch (kind) {
        case TagKind::kXiphFields: {
            std::vector<XiphEntry> fields;
            sectionOk = ReadXiphFields(&r, &fields);
            break;
        }
        case TagKind::kMp4Items: {
            std::vector<Mp4Entry> items;
            sectionOk = ReadMp4Items(&r, &items);
            break;
        }
        case TagKind::kApeItems: {
            std::vector<ApeEntry> items;
            sectionOk = ReadApeItems(&r, &items);
            break;
        }
        default:
            return false;  // unrecognized kind — malformed/future blob
    }
    if (!sectionOk || !r.ok()) return false;

    const uint32_t pictureCount = r.GetU32();
    if (!r.ok()) return false;
    *outHasPicture = (pictureCount > 0);
    return true;
}

// Art-write readback witness input — see this function's own
// doc in taglib_native_bridge.h. Reuses the identical structural-skip
// technique as BlobHasEmbeddedPicture; for kId3v2Frames it reconstructs the
// first APIC frame via TagLib's own FrameFactory rather than hand-parsing
// the attached-picture body layout.
bool ExtractFirstEmbeddedPicture(const std::vector<uint8_t>& blob,
                                  std::string* outMime,
                                  std::string* outData) {
    ByteReader r(blob.data(), blob.size());
    TagKind kind;
    if (!ReadBlobHeader(&r, &kind)) return false;

    if (kind == TagKind::kId3v2Frames) {
        const std::vector<std::string> frames = ReadFrameList(&r);
        if (!r.ok()) return false;
        for (const auto& raw : frames) {
            if (Id3v2FrameIdOf(raw) != "APIC") continue;
            TagLib::ID3v2::Header header;
            header.setMajorVersion(4);
            auto* factory = TagLib::ID3v2::FrameFactory::instance();
            std::unique_ptr<TagLib::ID3v2::Frame> frame(
                    factory->createFrame(ToByteVector(raw), &header));
            auto* apic = dynamic_cast<TagLib::ID3v2::AttachedPictureFrame*>(frame.get());
            if (!apic) continue;  // a malformed/unparseable APIC — keep scanning
            *outMime = ToUtf8(apic->mimeType());
            *outData = ToStdString(apic->picture());
            return true;
        }
        return false;  // no (parseable) APIC frame present
    }

    bool sectionOk = false;
    switch (kind) {
        case TagKind::kXiphFields: {
            std::vector<XiphEntry> fields;
            sectionOk = ReadXiphFields(&r, &fields);
            break;
        }
        case TagKind::kMp4Items: {
            std::vector<Mp4Entry> items;
            sectionOk = ReadMp4Items(&r, &items);
            break;
        }
        case TagKind::kApeItems: {
            std::vector<ApeEntry> items;
            sectionOk = ReadApeItems(&r, &items);
            break;
        }
        default:
            return false;
    }
    if (!sectionOk || !r.ok()) return false;

    const uint32_t count = r.GetU32();
    if (!r.ok() || count == 0) return false;
    const std::string mime = r.GetBlob();
    const std::string desc = r.GetBlob();
    const std::string ptype = r.GetBlob();
    const std::string data = r.GetBlob();
    (void)desc;
    (void)ptype;
    if (!r.ok()) return false;
    *outMime = mime;
    *outData = data;
    return true;
}

namespace {

// -----------------------------------------------------------------------
// fd -> real path (for TagLib::FileTypeResolver's extension-based
// dispatch — mirrors kyant_wrapper's own taglib.cpp / utils.h idiom,
// re-derived here rather than pulling in that whole helper file, see
// the top-of-file design note).
// -----------------------------------------------------------------------

std::string RealPathFromFd(int fd) {
    char procPath[64];
    snprintf(procPath, sizeof(procPath), "/proc/self/fd/%d", fd);
    char resolved[4096];
    const ssize_t n = readlink(procPath, resolved, sizeof(resolved) - 1);
    if (n < 0) return {};
    resolved[n] = '\0';
    return std::string(resolved);
}

// Opens `fd` as a TagLib FileStream + FileRef, dispatching the correct
// per-format capture/write function. Returns nullptr-equivalent (false)
// on any failure. `readOnly` controls whether the stream (and hence the
// underlying fd) is opened for writing.
//
// fd ownership: takes ownership of `fd` on entry (jni.fd1). Closes it on
// EVERY path below, via the FileStream destructor when it actually
// opened, or explicitly via `close(fd)` when `fdopen` itself failed
// inside FileStream's constructor (FileStream does not take ownership
// of an fd it failed to wrap — see header note).
bool WithFile(int fd, bool readOnly,
              const std::function<bool(TagLib::File*)>& body) {
    const std::string path = RealPathFromFd(fd);
    if (path.empty()) {
        LOGE("WithFile: could not resolve real path for fd %d", fd);
        close(fd);
        return false;
    }

    auto stream = std::make_unique<TagLib::FileStream>(fd, readOnly);
    if (!stream->isOpen()) {
        // fdopen() failed inside FileStream's constructor — FileStream
        // never took ownership of `fd` in this case, so it will NOT be
        // closed by the unique_ptr's destruction below. Close it
        // ourselves so the fd is never leaked (jni.fd2 exhaustive-close,
        // covering a real gap in upstream FileStream's own contract).
        close(fd);
        LOGE("WithFile: FileStream failed to open fd %d", fd);
        return false;
    }

    TagLibExt::FileRef ref(path.c_str(), stream.get(), /*readAudioProperties=*/false);
    if (ref.isNull() || !ref.file()) {
        LOGE("WithFile: unrecognized/unparseable file at fd %d", fd);
        return false;  // stream's destructor (below, on scope exit) closes fd
    }

    return body(ref.file());
    // `stream` destructs here (unique_ptr), closing fd via fclose().
}

}  // namespace

bool CaptureCompleteTag(int fd, std::vector<uint8_t>* outBlob) {
    ByteWriter w;
    w.PutU32(kMagic);
    w.PutU32(kVersion);

    bool tagOk = false;

    // IMPORTANT: the picture capture MUST happen INSIDE this lambda, before
    // WithFile returns — `file` (and everything reachable from it) is only
    // valid for the duration of this call; WithFile destroys the
    // TagLibExt::FileRef (and the File it owns) the moment the lambda
    // returns. Stashing `file` into an outer-scope pointer and calling CapturePictures on
    // it AFTER WithFile has returned is a use-after-free (heap-use-after-free in
    // TagLib::File::complexProperties, freed by TagLibExt::FileRef's destructor, as an
    // on-device ASan run of taglib_roundtrip_tests showed). Keep the picture capture
    // in-scope, as WriteTag does.
    const bool ok = WithFile(fd, /*readOnly=*/true, [&](TagLib::File* file) {
        bool isId3v2 = false;
        if (auto* mpeg = dynamic_cast<TagLib::MPEG::File*>(file)) {
            isId3v2 = true;
            tagOk = CaptureId3v2(&w, mpeg);
        } else if (auto* flac = dynamic_cast<TagLib::FLAC::File*>(file)) {
            tagOk = CaptureXiph(&w, flac->xiphComment(/*create=*/false));
        } else if (auto* vorbis = dynamic_cast<TagLib::Ogg::Vorbis::File*>(file)) {
            tagOk = CaptureXiph(&w, vorbis->tag());
        } else if (auto* opus = dynamic_cast<TagLib::Ogg::Opus::File*>(file)) {
            tagOk = CaptureXiph(&w, opus->tag());
        } else if (auto* speex = dynamic_cast<TagLib::Ogg::Speex::File*>(file)) {
            tagOk = CaptureXiph(&w, speex->tag());
        } else if (auto* mp4 = dynamic_cast<TagLib::MP4::File*>(file)) {
            tagOk = CaptureMp4(&w, dynamic_cast<TagLib::MP4::Tag*>(mp4->tag()));
        } else if (auto* wv = dynamic_cast<TagLib::WavPack::File*>(file)) {
            tagOk = CaptureApe(&w, wv->APETag(/*create=*/false));
        } else if (auto* ape = dynamic_cast<TagLib::APE::File*>(file)) {
            tagOk = CaptureApe(&w, ape->APETag(/*create=*/false));
        } else if (auto* mpc = dynamic_cast<TagLib::MPC::File*>(file)) {
            tagOk = CaptureApe(&w, mpc->APETag(/*create=*/false));
        } else {
            LOGE("CaptureCompleteTag: fd %d resolved to an unrecognized/fenced "
                 "format (RTTI mismatch against every KEPT format)", fd);
            tagOk = false;
        }
        if (!tagOk) return false;

        if (!isId3v2) {
            CapturePictures(&w, file);
        } else {
            w.PutU32(0);  // ID3v2 pictures ride inside the frame list already
        }
        return true;
    });

    if (!ok || !tagOk) return false;

    *outBlob = w.data();
    return true;
}

bool WriteTag(int fd, const std::vector<uint8_t>& blob) {
    if (blob.size() < 8) {
        LOGE("WriteTag: blob too short to contain a header");
        close(fd);
        return false;
    }

    ByteReader r(blob.data(), blob.size());
    const uint32_t magic = r.GetU32();
    const uint32_t version = r.GetU32();
    if (magic != kMagic || version != kVersion) {
        LOGE("WriteTag: bad magic/version (0x%08x / %u)", magic, version);
        close(fd);
        return false;
    }
    const auto kind = static_cast<TagKind>(r.GetU8());
    if (!r.ok()) {
        close(fd);
        return false;
    }

    bool writeOk = false;
    bool isId3v2 = (kind == TagKind::kId3v2Frames);
    TagLib::File* targetFile = nullptr;

    const bool ok = WithFile(fd, /*readOnly=*/false, [&](TagLib::File* file) {
        targetFile = file;
        switch (kind) {
            case TagKind::kId3v2Frames: {
                auto* mpeg = dynamic_cast<TagLib::MPEG::File*>(file);
                if (!mpeg) {
                    LOGE("WriteTag: blob is ID3v2-kind but fd is not an MPEG file");
                    return false;
                }
                writeOk = WriteId3v2(&r, mpeg);
                break;
            }
            case TagKind::kXiphFields: {
                TagLib::Ogg::XiphComment* xc = nullptr;
                if (auto* flac = dynamic_cast<TagLib::FLAC::File*>(file)) {
                    xc = flac->xiphComment(/*create=*/true);
                } else if (auto* vorbis = dynamic_cast<TagLib::Ogg::Vorbis::File*>(file)) {
                    xc = vorbis->tag();
                } else if (auto* opus = dynamic_cast<TagLib::Ogg::Opus::File*>(file)) {
                    xc = opus->tag();
                } else if (auto* speex = dynamic_cast<TagLib::Ogg::Speex::File*>(file)) {
                    xc = speex->tag();
                }
                if (!xc) {
                    LOGE("WriteTag: blob is Xiph-kind but fd is not a Xiph-comment format");
                    return false;
                }
                writeOk = WriteXiph(&r, xc);
                break;
            }
            case TagKind::kMp4Items: {
                auto* mp4 = dynamic_cast<TagLib::MP4::File*>(file);
                if (!mp4) {
                    LOGE("WriteTag: blob is MP4-kind but fd is not an MP4 file");
                    return false;
                }
                writeOk = WriteMp4(&r, dynamic_cast<TagLib::MP4::Tag*>(mp4->tag()));
                break;
            }
            case TagKind::kApeItems: {
                TagLib::APE::Tag* apeTag = nullptr;
                if (auto* wv = dynamic_cast<TagLib::WavPack::File*>(file)) {
                    apeTag = wv->APETag(/*create=*/true);
                } else if (auto* ape = dynamic_cast<TagLib::APE::File*>(file)) {
                    apeTag = ape->APETag(/*create=*/true);
                } else if (auto* mpc = dynamic_cast<TagLib::MPC::File*>(file)) {
                    apeTag = mpc->APETag(/*create=*/true);
                }
                if (!apeTag) {
                    LOGE("WriteTag: blob is APE-kind but fd is not an APE-tag format");
                    return false;
                }
                writeOk = WriteApe(&r, apeTag);
                break;
            }
            default:
                LOGE("WriteTag: unrecognized tag kind %d in blob", static_cast<int>(kind));
                return false;
        }
        if (!writeOk) return false;

        if (!isId3v2) {
            if (!WritePictures(&r, file)) {
                LOGE("WriteTag: picture section failed to parse/apply");
                return false;
            }
        }

        if (!file->save()) {
            LOGE("WriteTag: File::save() reported failure");
            return false;
        }
        return true;
    });

    (void)targetFile;
    if (!ok) return false;

    // Durability fsync lives in Kotlin: `TagWriteBackOrchestrator` calls
    // `DocumentWritePort.fsync(temp.uri)` (a SAF fd reopen) immediately after this function
    // returns Success, before the destructive swap. A native raw-path reopen
    // (`FsyncPathBestEffort`) is illegal under scoped storage (EACCES on any real device);
    // `fsync` is inode-scoped, so a fresh fd from either process is equally correct once
    // `file->save()` above has completed.
    return true;
}

bool MergeTagBlobs(const std::vector<uint8_t>& currentBlob,
                    const std::vector<uint8_t>& backupBlob,
                    const std::vector<int32_t>& fieldCodes,
                    std::vector<uint8_t>* outBlob) {
    ByteReader curR(currentBlob.data(), currentBlob.size());
    ByteReader bakR(backupBlob.data(), backupBlob.size());

    TagKind curKind = TagKind::kId3v2Frames;
    TagKind bakKind = TagKind::kId3v2Frames;
    if (!ReadBlobHeader(&curR, &curKind)) {
        LOGE("MergeTagBlobs: currentBlob header parse failed (%zu bytes)", currentBlob.size());
        return false;
    }
    if (!ReadBlobHeader(&bakR, &bakKind)) {
        LOGE("MergeTagBlobs: backupBlob header parse failed (%zu bytes)", backupBlob.size());
        return false;
    }
    if (curKind != bakKind) {
        // A cross-format merge is nonsensical (see header doc) — refuse
        // cleanly rather than guessing. Can only happen on a caller-
        // contract violation (the two blobs came from different files).
        LOGE("MergeTagBlobs: TagKind mismatch (current=%d, backup=%d) — refused",
             static_cast<int>(curKind), static_cast<int>(bakKind));
        return false;
    }

    ByteWriter w;
    w.PutU32(kMagic);
    w.PutU32(kVersion);
    w.PutU8(static_cast<uint8_t>(curKind));

    bool bodyOk = false;
    switch (curKind) {
        case TagKind::kId3v2Frames:
            bodyOk = MergeId3v2(&curR, &bakR, fieldCodes, &w);
            break;
        case TagKind::kXiphFields:
            bodyOk = MergeXiph(&curR, &bakR, fieldCodes, &w);
            break;
        case TagKind::kMp4Items:
            bodyOk = MergeMp4(&curR, &bakR, fieldCodes, &w);
            break;
        case TagKind::kApeItems:
            bodyOk = MergeApe(&curR, &bakR, fieldCodes, &w);
            break;
        default:
            LOGE("MergeTagBlobs: unrecognized TagKind %d", static_cast<int>(curKind));
            return false;
    }
    if (!bodyOk) {
        LOGE("MergeTagBlobs: per-format merge body failed for TagKind %d",
             static_cast<int>(curKind));
        return false;
    }

    const bool isId3v2 = (curKind == TagKind::kId3v2Frames);
    if (isId3v2) {
        // ID3v2 pictures ride inside the frame list already (handled by
        // MergeId3v2's own APIC splicing above) — CaptureCompleteTag still
        // appends an always-0 trailing placeholder for wire-shape parity
        // with the other three kinds (see that function's own comment);
        // mirror it here so a merged ID3v2 blob has the identical shape a
        // fresh CaptureCompleteTag would produce.
        w.PutU32(0);
    } else {
        const bool selectArt =
                std::find(fieldCodes.begin(), fieldCodes.end(), kFieldArt) != fieldCodes.end();
        if (!CopyPictureSection(selectArt ? &bakR : &curR, &w)) {
            LOGE("MergeTagBlobs: picture section relay failed (selectArt=%d)", selectArt);
            return false;
        }
    }

    *outBlob = w.data();
    return true;
}

// Recognized ArtEntry::typeCode values
// (TagLib's own ID3v2-picture-type numbering; see ArtEntry's own doc in
// taglib_native_bridge.h). Any other value refuses the WHOLE
// SynthesizeDonorBlob call (see test "MalformedArtEntryTypeRejectedNotCrashed").
constexpr int32_t kArtTypeFront = 3;
constexpr int32_t kArtTypeBack = 4;

// Fail-closed validation shared by both SynthesizeDonorBlob overloads below
// (the five-argument overload's single synthesized entry passes through
// here too, at the call site further down) — never a partial write of the
// entries that DID validate.
bool ValidateArtEntries(const std::vector<ArtEntry>& entries) {
    for (const auto& entry : entries) {
        if (entry.bytes.empty() || entry.mime.empty()) {
            LOGE("SynthesizeDonorBlob: an ArtEntry (typeCode %d) has empty bytes/mime — refused "
                 "rather than writing a picture-less \"success\"", entry.typeCode);
            return false;
        }
        if (entry.typeCode != kArtTypeFront && entry.typeCode != kArtTypeBack) {
            LOGE("SynthesizeDonorBlob: ArtEntry typeCode %d is not a recognized picture type "
                 "(3=Front Cover, 4=Back Cover) — refusing the WHOLE call, fail-closed",
                 entry.typeCode);
            return false;
        }
    }
    return true;
}

bool SynthesizeDonorBlob(uint8_t tagKind,
                          const std::vector<int32_t>& fieldCodes,
                          const std::vector<std::string>& values,
                          const std::vector<ArtEntry>& artEntries,
                          std::vector<uint8_t>* outBlob) {
    if (fieldCodes.size() != values.size()) {
        LOGE("SynthesizeDonorBlob: fieldCodes/values length mismatch (%zu vs %zu)",
             fieldCodes.size(), values.size());
        return false;
    }

    // kFieldArt is an accepted selection, but
    // the per-format text synthesizers below (SynthId3v2/SynthXiph/
    // SynthMp4/SynthApe) each treat an unrecognized/no-native-key field
    // code as a HARD failure (unlike MergeXxx's own tolerant "no key ->
    // skip" posture) — kArtTable's every native-key field is deliberately
    // empty (see KeyTableForField's own doc: "ART has no keyed native
    // field for any format"), so kFieldArt must never reach those
    // functions' fieldCodes/values arrays. Split it out here instead,
    // preserving the values[] entry ONLY to keep every OTHER caller of
    // this pair's fieldCodes.size()==values.size() invariant intact (its
    // content is never read for the ART slot).
    bool wantArt = false;
    std::vector<int32_t> textFieldCodes;
    std::vector<std::string> textValues;
    textFieldCodes.reserve(fieldCodes.size());
    textValues.reserve(values.size());
    for (size_t i = 0; i < fieldCodes.size(); i++) {
        if (fieldCodes[i] == kFieldArt) {
            wantArt = true;
            continue;
        }
        textFieldCodes.push_back(fieldCodes[i]);
        textValues.push_back(values[i]);
    }

    // kFieldArt selection and artEntries non-emptiness must agree — see
    // this overload's own doc in taglib_native_bridge.h.
    if (wantArt != !artEntries.empty()) {
        LOGE("SynthesizeDonorBlob: kFieldArt selection (%d) and artEntries.empty() (%d) "
             "disagree — refused, fail-closed", wantArt, artEntries.empty());
        return false;
    }
    if (wantArt && !ValidateArtEntries(artEntries)) return false;

    const auto kind = static_cast<TagKind>(tagKind);

    // MP4 covr is POSITIONAL, carrying no picture-type byte at all
    // (see this file's own top-of-file design note and the header doc's
    // "Per-TagKind wire placement" bullet). Position 0 is the slot every
    // reader (including this bridge's own MP4 decode convention) treats as
    // FRONT — so ANY artEntries shape whose FIRST element is not the front
    // would silently mislabel a back cover as the front. A caller-supplied `[back, front]`
    // ordering must be caught as well as a sole `[back]` — MP4 has no type field to
    // self-correct a mis-ordering.
    // Refuse the WHOLE call, fail-closed, whenever artEntries is non-empty
    // and its first element is not type 3 (Front). This subsumes the
    // sole-back case (a 1-element `[back]` list's first element is back)
    // and the 2-element mis-ordering. Front-only (`[front]`) and correctly-
    // ordered front+back (`[front, back]`) remain valid — front always
    // occupies position 0 in both. Non-MP4 containers carry a real type
    // byte/key and are unaffected by this guard.
    if (kind == TagKind::kMp4Items && !artEntries.empty() &&
        artEntries[0].typeCode != kArtTypeFront) {
        LOGE("SynthesizeDonorBlob: MP4 covr is positional (no picture-type field) — the FIRST "
             "artEntries element must be the FRONT (typeCode 3); any other ordering would land "
             "the wrong picture at covr[0] and be misread as front; refused, fail-closed");
        return false;
    }

    ByteWriter w;
    w.PutU32(kMagic);
    w.PutU32(kVersion);

    bool bodyOk = false;
    switch (kind) {
        case TagKind::kId3v2Frames:
            bodyOk = SynthId3v2(&w, textFieldCodes, textValues, artEntries);
            break;
        case TagKind::kXiphFields:
            bodyOk = SynthXiph(&w, textFieldCodes, textValues);
            break;
        case TagKind::kMp4Items:
            bodyOk = SynthMp4(&w, textFieldCodes, textValues);
            break;
        case TagKind::kApeItems:
            bodyOk = SynthApe(&w, textFieldCodes, textValues);
            break;
        default:
            LOGE("SynthesizeDonorBlob: unrecognized TagKind %d", tagKind);
            return false;
    }
    if (!bodyOk) return false;

    if (kind == TagKind::kId3v2Frames) {
        // ID3v2 pictures already rode inside SynthId3v2's own frame list
        // above (as N rendered APIC frames, one per artEntries element) —
        // this trailing u32 is the SAME always-0 wire-shape-parity
        // placeholder CaptureCompleteTag/MergeTagBlobs emit for this
        // TagKind regardless of ART, never a second copy of any picture.
        w.PutU32(0);
    } else if (!artEntries.empty()) {
        // Generic picture section — the SAME wire shape CapturePictures
        // writes / WritePictures (and MergeTagBlobs's CopyPictureSection
        // relay) already consume: mime/description/pictureType/data,
        // one entry PER ArtEntry, in artEntries order (taglib's
        // own setComplexProperties("PICTURE") is list-capable and, for
        // MP4, routes covr POSITIONALLY by this list order — front-then-
        // back here lands as covr[0]/covr[1], no MP4-specific code
        // needed). pictureType is derived from EACH entry's OWN typeCode
        // via taglib's own Utils::pictureTypeToString ("Front Cover"/
        // "Back Cover" for 3/4 — see tpicturetype.cpp) — the exact string
        // WritePictures's pictureTypeFromString-consuming
        // setComplexProperties("PICTURE") call expects.
        w.PutU32(static_cast<uint32_t>(artEntries.size()));
        for (const auto& entry : artEntries) {
            w.PutBlob(entry.mime);
            w.PutBlob(entry.description);
            w.PutBlob(ToUtf8(TagLib::Utils::pictureTypeToString(entry.typeCode)));
            w.PutBlob(entry.bytes);
        }
    } else {
        w.PutU32(0);
    }

    *outBlob = w.data();
    return true;
}

// Front-only convenience overload (still used by
// the production JNI entry point and every pre-existing caller/test).
// Byte-identity: implemented IN
// TERMS OF the widened N-picture overload above — a single
// `{typeCode=kArtTypeFront, mime=artMime, description="cover",
// bytes=artBytes}` entry — never a parallel code path, so front-only
// output is byte-identical to a single-front write BY
// CONSTRUCTION.
bool SynthesizeDonorBlob(uint8_t tagKind,
                          const std::vector<int32_t>& fieldCodes,
                          const std::vector<std::string>& values,
                          const std::string& artBytes,
                          const std::string& artMime,
                          std::vector<uint8_t>* outBlob) {
    const bool wantArt =
            std::find(fieldCodes.begin(), fieldCodes.end(), kFieldArt) != fieldCodes.end();
    if (wantArt && (artBytes.empty() || artMime.empty())) {
        LOGE("SynthesizeDonorBlob: ART (code %d) selected but artBytes/artMime "
             "empty — refused rather than writing a picture-less \"success\"",
             kFieldArt);
        return false;
    }

    std::vector<ArtEntry> entries;
    if (wantArt) {
        ArtEntry entry;
        entry.typeCode = kArtTypeFront;
        entry.mime = artMime;
        entry.description = "cover";
        entry.bytes = artBytes;
        entries.push_back(std::move(entry));
    }
    return SynthesizeDonorBlob(tagKind, fieldCodes, values, entries, outBlob);
}

}  // namespace voxtaglib

// =============================================================================
// JNI entry points
// =============================================================================
// Package: com.voxmachinaaudio.player.audio.tagworker.TaglibNativeBridge
// (see TaglibNativeBridge.kt). Compiled into its OWN dynamically-linked
// shared library (voxmachina_taglib, see CMakeLists.txt's vox_taglib_core /
// voxmachina_taglib targets) — mirrors the voxmachina_chromaprint /
// voxmachina_ffmpeg precedent (per-library relink-offer posture).
//
// fd ownership: BOTH entry points below take ownership of the jint fd
// argument per jni.fd1 the moment they execute their first statement
// (which they do immediately, by definition of entry) and guarantee
// closure via voxtaglib::CaptureCompleteTag / voxtaglib::WriteTag on
// every return path (jni.fd2) — see those functions' own contracts
// above. The Kotlin caller MUST NOT touch the fd after invoking either
// of these (jni.fd4); there is no bridge-side pre-entry reclaim hook
// needed here (no VM-throwable-before-entry path exists for a plain
// `external fun` call once the library is loaded).
//
// EXCEPTION BOUNDARY: taglib
// v2.3.1 itself throws nothing today, but this bridge allocates
// (std::string/std::vector) directly off untrusted size fields read from
// the capture blob (ByteReader::GetBlob) and off a JVM-supplied array
// length — an oversized/adversarial value can raise std::bad_alloc. A
// C++ exception must NEVER unwind across the JNI trampoline back into
// JVM/ART frames (undefined behavior, effectively `std::terminate()` on
// Android's libc++), so both entry points below are wrapped in a
// catch-all boundary that converts any escaping exception into the
// existing "operation failed" sentinel the Kotlin side already handles
// (null / JNI_FALSE).
//
// fd disposition across the boundary (jni.fd charter compliance,
// reasoned explicitly per-function at each try block below): a C++
// exception unwinds inner-to-outer, running every stack-frame's RAII
// destructors BEFORE control ever reaches an outer catch. Once `fd` has
// been handed to voxtaglib::CaptureCompleteTag/WriteTag, those
// functions' own RAII (TagLib::FileStream's destructor inside WithFile,
// or WithFile's explicit close() on the pre-stream failure paths — see
// taglib_native_bridge.cpp's WithFile contract) has ALREADY closed it by
// the time any exception reaches the catch blocks below — so those
// catches must NOT close(fd) again past that handoff point (double-close
// is UB, and on a reused fd number, closes an unrelated file out from
// under another thread). Before handoff, THIS function is fd's sole
// owner and must close it itself on an exceptional exit, or it leaks.

extern "C" {

JNIEXPORT jbyteArray JNICALL
Java_com_voxmachinaaudio_player_audio_tagworker_TaglibNativeBridge_nativeCaptureCompleteTag(
        JNIEnv* env, jclass /*clazz*/, jint fd) {
    // fd disposition: `fd` is handed to CaptureCompleteTag as this
    // function's very first meaningful statement — there is no window
    // where this function holds `fd` outside that call's own ownership
    // guarantee, so the catches below never need to (and must not)
    // close(fd) themselves; any exception, wherever it originates inside
    // CaptureCompleteTag, has already unwound through — and been closed
    // by — that function's own RAII before it reaches here.
    try {
        std::vector<uint8_t> blob;
        if (!voxtaglib::CaptureCompleteTag(fd, &blob)) {
            return nullptr;
        }
        jbyteArray result = env->NewByteArray(static_cast<jsize>(blob.size()));
        if (!result) return nullptr;
        env->SetByteArrayRegion(result, 0, static_cast<jsize>(blob.size()),
                                 reinterpret_cast<const jbyte*>(blob.data()));
        return result;
    } catch (const std::exception& e) {
        LOGE("nativeCaptureCompleteTag: native exception escaped, converting "
             "to failure sentinel: %s", e.what());
        return nullptr;
    } catch (...) {
        LOGE("nativeCaptureCompleteTag: unknown native exception escaped, "
             "converting to failure sentinel");
        return nullptr;
    }
}

JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_audio_tagworker_TaglibNativeBridge_nativeWriteTag(
        JNIEnv* env, jclass /*clazz*/, jint fd, jbyteArray blobArray) {
    // fd disposition: unlike nativeCaptureCompleteTag, this function does
    // real work (JVM array introspection + a native heap allocation
    // sized off a JVM-controlled length) BEFORE `fd` is handed to
    // WriteTag — so `fdOwnedHere` tracks who is responsible for closing
    // `fd` on an exceptional exit: true while THIS function still holds
    // sole ownership (close it ourselves in the catch), flipped to false
    // the statement before WriteTag is called (ownership — and the
    // closure guarantee — has transferred to WriteTag's own RAII from
    // that point on; the catch below must not double-close).
    bool fdOwnedHere = true;
    try {
        if (!blobArray) {
            close(fd);
            return JNI_FALSE;
        }
        const jsize len = env->GetArrayLength(blobArray);
        std::vector<uint8_t> blob(static_cast<size_t>(len));
        if (len > 0) {
            env->GetByteArrayRegion(blobArray, 0, len,
                                     reinterpret_cast<jbyte*>(blob.data()));
        }
        fdOwnedHere = false;  // handing fd to WriteTag next statement
        return voxtaglib::WriteTag(fd, blob) ? JNI_TRUE : JNI_FALSE;
    } catch (const std::exception& e) {
        LOGE("nativeWriteTag: native exception escaped, converting to "
             "failure sentinel: %s", e.what());
        if (fdOwnedHere) close(fd);
        return JNI_FALSE;
    } catch (...) {
        LOGE("nativeWriteTag: unknown native exception escaped, converting "
             "to failure sentinel");
        if (fdOwnedHere) close(fd);
        return JNI_FALSE;
    }
}

// Field-level revert: pure in-memory blob transform — NO
// fd argument, so none of nativeCaptureCompleteTag/nativeWriteTag's fd-
// disposition reasoning applies here: every allocation below is JVM-array
// introspection or native heap allocation, and the catch-all boundary needs
// only convert an escaping exception (std::bad_alloc off an untrusted/
// adversarial length, chiefly) into the existing null-sentinel contract.
JNIEXPORT jbyteArray JNICALL
Java_com_voxmachinaaudio_player_audio_tagworker_TaglibNativeBridge_nativeMergeTagBlobs(
        JNIEnv* env, jclass /*clazz*/, jbyteArray currentBlobArray,
        jbyteArray backupBlobArray, jintArray fieldCodesArray) {
    try {
        if (!currentBlobArray || !backupBlobArray || !fieldCodesArray) return nullptr;

        const jsize curLen = env->GetArrayLength(currentBlobArray);
        std::vector<uint8_t> currentBlob(static_cast<size_t>(curLen));
        if (curLen > 0) {
            env->GetByteArrayRegion(currentBlobArray, 0, curLen,
                                     reinterpret_cast<jbyte*>(currentBlob.data()));
        }

        const jsize bakLen = env->GetArrayLength(backupBlobArray);
        std::vector<uint8_t> backupBlob(static_cast<size_t>(bakLen));
        if (bakLen > 0) {
            env->GetByteArrayRegion(backupBlobArray, 0, bakLen,
                                     reinterpret_cast<jbyte*>(backupBlob.data()));
        }

        const jsize codeLen = env->GetArrayLength(fieldCodesArray);
        std::vector<int32_t> fieldCodes(static_cast<size_t>(codeLen));
        if (codeLen > 0) {
            static_assert(sizeof(jint) == sizeof(int32_t), "jint must be 32-bit");
            env->GetIntArrayRegion(fieldCodesArray, 0, codeLen,
                                    reinterpret_cast<jint*>(fieldCodes.data()));
        }

        std::vector<uint8_t> outBlob;
        if (!voxtaglib::MergeTagBlobs(currentBlob, backupBlob, fieldCodes, &outBlob)) {
            return nullptr;
        }

        jbyteArray result = env->NewByteArray(static_cast<jsize>(outBlob.size()));
        if (!result) return nullptr;
        env->SetByteArrayRegion(result, 0, static_cast<jsize>(outBlob.size()),
                                 reinterpret_cast<const jbyte*>(outBlob.data()));
        return result;
    } catch (const std::exception& e) {
        LOGE("nativeMergeTagBlobs: native exception escaped, converting to "
             "failure sentinel: %s", e.what());
        return nullptr;
    } catch (...) {
        LOGE("nativeMergeTagBlobs: unknown native exception escaped, "
             "converting to failure sentinel");
        return nullptr;
    }
}

// Forward-apply encode primitive. NO fd — same posture
// as nativeMergeTagBlobs above: every allocation below is JVM-array
// introspection or native heap allocation, so the catch-all boundary only
// needs to convert an escaping exception into the existing null-sentinel
// contract.
//
// `values` crosses as `byte[][]` (one UTF-8-encoded byte array per field),
// NOT `String[]` — deliberately. `GetStringUTFChars`/`NewStringUTF` traffic
// in JNI's "modified UTF-8" (CESU-8 surrogate pairs for anything outside
// the BMP, an overlong 0xC0 0x80 for an embedded NUL), not real UTF-8; a
// title/artist containing e.g. an emoji or a rare CJK extension codepoint
// would silently corrupt through that path. Every OTHER text value this
// bridge ever serializes (blob fields, ID3v2/Xiph/MP4/APE strings) already
// goes through explicit `TagLib::String(bytes, String::UTF8)` construction
// from raw UTF-8 bytes — this keeps that same discipline for the ONE call
// site that receives caller-supplied display strings.
//
// `artBytesArray`/`artMimeArray`: both
// `byte[]`, both NULLABLE — `null` (or a zero-length array) means "no ART
// supplied," identical to omitting `kFieldArt` from `fieldCodesArray`; the
// SAME rationale as `values` above applies to `artMimeArray` even though a
// MIME string is practically always ASCII (`"image/jpeg"`) — never a
// `jstring`, for the identical modified-UTF-8 avoidance, and so every
// caller-supplied byte buffer this entry point touches goes through the
// one `jbyteArray`-marshalling idiom.
JNIEXPORT jbyteArray JNICALL
Java_com_voxmachinaaudio_player_audio_tagworker_TaglibNativeBridge_nativeSynthesizeDonorBlob(
        JNIEnv* env, jclass /*clazz*/, jint tagKind, jintArray fieldCodesArray,
        jobjectArray valuesArray, jbyteArray artBytesArray, jbyteArray artMimeArray) {
    try {
        if (!fieldCodesArray || !valuesArray) return nullptr;

        const jsize codeLen = env->GetArrayLength(fieldCodesArray);
        const jsize valLen = env->GetArrayLength(valuesArray);
        if (codeLen != valLen) {
            LOGE("nativeSynthesizeDonorBlob: fieldCodes/values length mismatch (%d vs %d)",
                 codeLen, valLen);
            return nullptr;
        }

        std::vector<int32_t> fieldCodes(static_cast<size_t>(codeLen));
        if (codeLen > 0) {
            static_assert(sizeof(jint) == sizeof(int32_t), "jint must be 32-bit");
            env->GetIntArrayRegion(fieldCodesArray, 0, codeLen,
                                    reinterpret_cast<jint*>(fieldCodes.data()));
        }

        std::vector<std::string> values;
        values.reserve(static_cast<size_t>(valLen));
        for (jsize i = 0; i < valLen; i++) {
            auto byteArray = static_cast<jbyteArray>(env->GetObjectArrayElement(valuesArray, i));
            if (!byteArray) {
                // A null value entry is a caller-contract violation (the
                // Kotlin side always UTF-8-encodes every value before
                // calling) — refuse rather than fabricate an empty string
                // for a field the caller thought it was supplying.
                LOGE("nativeSynthesizeDonorBlob: null value at index %d", i);
                return nullptr;
            }
            const jsize len = env->GetArrayLength(byteArray);
            std::string value(static_cast<size_t>(len), '\0');
            if (len > 0) {
                env->GetByteArrayRegion(byteArray, 0, len,
                                         reinterpret_cast<jbyte*>(value.data()));
            }
            env->DeleteLocalRef(byteArray);
            values.push_back(std::move(value));
        }

        std::string artBytes;
        if (artBytesArray) {
            const jsize artLen = env->GetArrayLength(artBytesArray);
            artBytes.resize(static_cast<size_t>(artLen));
            if (artLen > 0) {
                env->GetByteArrayRegion(artBytesArray, 0, artLen,
                                         reinterpret_cast<jbyte*>(artBytes.data()));
            }
        }

        std::string artMime;
        if (artMimeArray) {
            const jsize mimeLen = env->GetArrayLength(artMimeArray);
            artMime.resize(static_cast<size_t>(mimeLen));
            if (mimeLen > 0) {
                env->GetByteArrayRegion(artMimeArray, 0, mimeLen,
                                         reinterpret_cast<jbyte*>(artMime.data()));
            }
        }

        std::vector<uint8_t> outBlob;
        if (!voxtaglib::SynthesizeDonorBlob(static_cast<uint8_t>(tagKind), fieldCodes, values,
                                             artBytes, artMime, &outBlob)) {
            return nullptr;
        }

        jbyteArray result = env->NewByteArray(static_cast<jsize>(outBlob.size()));
        if (!result) return nullptr;
        env->SetByteArrayRegion(result, 0, static_cast<jsize>(outBlob.size()),
                                 reinterpret_cast<const jbyte*>(outBlob.data()));
        return result;
    } catch (const std::exception& e) {
        LOGE("nativeSynthesizeDonorBlob: native exception escaped, converting "
             "to failure sentinel: %s", e.what());
        return nullptr;
    } catch (...) {
        LOGE("nativeSynthesizeDonorBlob: unknown native exception escaped, "
             "converting to failure sentinel");
        return nullptr;
    }
}

// N-picture sibling of nativeSynthesizeDonorBlob above (which keeps the single scalar
// artBytes/artMime JNI signature and calls the front-only voxtaglib::SynthesizeDonorBlob
// overload). This entry point binds the widened N-picture
// voxtaglib::SynthesizeDonorBlob(..., const std::vector<ArtEntry>&, ...) overload.
// The matching Kotlin declaration on TaglibNativeBridge (the exact JNI-mangled name below) is
//   external fun nativeSynthesizeDonorBlobWithPictures(
//       tagKind: Int, fieldCodes: IntArray, values: Array<ByteArray>,
//       artTypeCodes: IntArray, artMimes: Array<ByteArray>,
//       artDescriptions: Array<ByteArray>, artBytesList: Array<ByteArray>,
//   ): ByteArray?
//
// `artTypeCodes`/`artMimes`/`artDescriptions`/`artBytesList` are FOUR
// parallel arrays, one entry per picture (N = artTypeCodes.length) — the
// SAME per-element GetObjectArrayElement/GetByteArrayRegion idiom
// nativeSynthesizeDonorBlob already uses for `valuesArray` above, applied
// three more times (mime/description/bytes) plus one GetIntArrayRegion
// pass for the type codes. A length mismatch across the four arrays is a
// caller-contract violation — refused (`nullptr`), never zip-truncated or
// padded.
JNIEXPORT jbyteArray JNICALL
Java_com_voxmachinaaudio_player_audio_tagworker_TaglibNativeBridge_nativeSynthesizeDonorBlobWithPictures(
        JNIEnv* env, jclass /*clazz*/, jint tagKind, jintArray fieldCodesArray,
        jobjectArray valuesArray, jintArray artTypeCodesArray, jobjectArray artMimesArray,
        jobjectArray artDescriptionsArray, jobjectArray artBytesListArray) {
    try {
        if (!fieldCodesArray || !valuesArray) return nullptr;

        const jsize codeLen = env->GetArrayLength(fieldCodesArray);
        const jsize valLen = env->GetArrayLength(valuesArray);
        if (codeLen != valLen) {
            LOGE("nativeSynthesizeDonorBlobWithPictures: fieldCodes/values length mismatch "
                 "(%d vs %d)", codeLen, valLen);
            return nullptr;
        }

        std::vector<int32_t> fieldCodes(static_cast<size_t>(codeLen));
        if (codeLen > 0) {
            static_assert(sizeof(jint) == sizeof(int32_t), "jint must be 32-bit");
            env->GetIntArrayRegion(fieldCodesArray, 0, codeLen,
                                    reinterpret_cast<jint*>(fieldCodes.data()));
        }

        std::vector<std::string> values;
        values.reserve(static_cast<size_t>(valLen));
        for (jsize i = 0; i < valLen; i++) {
            auto byteArray = static_cast<jbyteArray>(env->GetObjectArrayElement(valuesArray, i));
            if (!byteArray) {
                LOGE("nativeSynthesizeDonorBlobWithPictures: null value at index %d", i);
                return nullptr;
            }
            const jsize len = env->GetArrayLength(byteArray);
            std::string value(static_cast<size_t>(len), '\0');
            if (len > 0) {
                env->GetByteArrayRegion(byteArray, 0, len,
                                         reinterpret_cast<jbyte*>(value.data()));
            }
            env->DeleteLocalRef(byteArray);
            values.push_back(std::move(value));
        }

        // Four parallel art arrays — either all null/zero-length (no
        // pictures) or all the SAME non-zero length N. Any other shape is
        // a caller-contract violation, refused rather than guessed.
        const jsize artLen = artTypeCodesArray ? env->GetArrayLength(artTypeCodesArray) : 0;
        const jsize mimeLen = artMimesArray ? env->GetArrayLength(artMimesArray) : 0;
        const jsize descLen = artDescriptionsArray ? env->GetArrayLength(artDescriptionsArray) : 0;
        const jsize bytesLen = artBytesListArray ? env->GetArrayLength(artBytesListArray) : 0;
        if (artLen != mimeLen || artLen != descLen || artLen != bytesLen) {
            LOGE("nativeSynthesizeDonorBlobWithPictures: art array length mismatch "
                 "(types=%d mimes=%d descriptions=%d bytes=%d)",
                 artLen, mimeLen, descLen, bytesLen);
            return nullptr;
        }

        std::vector<int32_t> artTypeCodes(static_cast<size_t>(artLen));
        if (artLen > 0) {
            env->GetIntArrayRegion(artTypeCodesArray, 0, artLen,
                                    reinterpret_cast<jint*>(artTypeCodes.data()));
        }

        auto readByteArrayList = [&](jobjectArray arr, jsize len,
                                      std::vector<std::string>* out) -> bool {
            out->reserve(static_cast<size_t>(len));
            for (jsize i = 0; i < len; i++) {
                auto byteArray = static_cast<jbyteArray>(env->GetObjectArrayElement(arr, i));
                if (!byteArray) return false;
                const jsize elemLen = env->GetArrayLength(byteArray);
                std::string value(static_cast<size_t>(elemLen), '\0');
                if (elemLen > 0) {
                    env->GetByteArrayRegion(byteArray, 0, elemLen,
                                             reinterpret_cast<jbyte*>(value.data()));
                }
                env->DeleteLocalRef(byteArray);
                out->push_back(std::move(value));
            }
            return true;
        };

        std::vector<std::string> artMimes, artDescriptions, artBytesList;
        if (!readByteArrayList(artMimesArray, artLen, &artMimes) ||
            !readByteArrayList(artDescriptionsArray, artLen, &artDescriptions) ||
            !readByteArrayList(artBytesListArray, artLen, &artBytesList)) {
            LOGE("nativeSynthesizeDonorBlobWithPictures: null entry in an art array");
            return nullptr;
        }

        std::vector<voxtaglib::ArtEntry> artEntries;
        artEntries.reserve(static_cast<size_t>(artLen));
        for (jsize i = 0; i < artLen; i++) {
            voxtaglib::ArtEntry entry;
            entry.typeCode = artTypeCodes[static_cast<size_t>(i)];
            entry.mime = artMimes[static_cast<size_t>(i)];
            entry.description = artDescriptions[static_cast<size_t>(i)];
            entry.bytes = artBytesList[static_cast<size_t>(i)];
            artEntries.push_back(std::move(entry));
        }

        std::vector<uint8_t> outBlob;
        if (!voxtaglib::SynthesizeDonorBlob(static_cast<uint8_t>(tagKind), fieldCodes, values,
                                             artEntries, &outBlob)) {
            return nullptr;
        }

        jbyteArray result = env->NewByteArray(static_cast<jsize>(outBlob.size()));
        if (!result) return nullptr;
        env->SetByteArrayRegion(result, 0, static_cast<jsize>(outBlob.size()),
                                 reinterpret_cast<const jbyte*>(outBlob.data()));
        return result;
    } catch (const std::exception& e) {
        LOGE("nativeSynthesizeDonorBlobWithPictures: native exception escaped, converting "
             "to failure sentinel: %s", e.what());
        return nullptr;
    } catch (...) {
        LOGE("nativeSynthesizeDonorBlobWithPictures: unknown native exception escaped, "
             "converting to failure sentinel");
        return nullptr;
    }
}

// Carrier-decision primitive — see
// voxtaglib::BlobHasEmbeddedPicture's own doc in taglib_native_bridge.h.
// NO fd — same posture as nativeMergeTagBlobs/nativeSynthesizeDonorBlob: pure
// JVM-array introspection plus an in-memory blob walk, so the catch-all
// boundary only needs to convert an escaping exception into a `false`
// sentinel. Unlike its siblings there is no `null`-shaped failure sentinel
// available (the return type is `jboolean`) — a malformed blob (should never
// occur for a blob this same process just produced) and a genuine "no
// embedded picture" both surface as `false`; see the Kotlin-side KDoc for why
// that conflation is safe here (fail-closed to the SIDECAR carrier, never
// silently claims EMBEDDED without a real signal).
JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_audio_tagworker_TaglibNativeBridge_nativeBlobHasEmbeddedPicture(
        JNIEnv* env, jclass /*clazz*/, jbyteArray blobArray) {
    try {
        if (!blobArray) return JNI_FALSE;

        const jsize len = env->GetArrayLength(blobArray);
        std::vector<uint8_t> blob(static_cast<size_t>(len));
        if (len > 0) {
            env->GetByteArrayRegion(blobArray, 0, len,
                                     reinterpret_cast<jbyte*>(blob.data()));
        }

        bool hasPicture = false;
        if (!voxtaglib::BlobHasEmbeddedPicture(blob, &hasPicture)) {
            LOGE("nativeBlobHasEmbeddedPicture: blob parse failed — "
                 "defaulting to false (no embedded picture)");
            return JNI_FALSE;
        }
        return hasPicture ? JNI_TRUE : JNI_FALSE;
    } catch (const std::exception& e) {
        LOGE("nativeBlobHasEmbeddedPicture: native exception escaped, "
             "converting to failure sentinel: %s", e.what());
        return JNI_FALSE;
    } catch (...) {
        LOGE("nativeBlobHasEmbeddedPicture: unknown native exception escaped, "
             "converting to failure sentinel");
        return JNI_FALSE;
    }
}

// Art-write readback witness primitive — see
// voxtaglib::ExtractFirstEmbeddedPicture's own doc. Packs its two string
// outputs (mime, data) into ONE returned jbyteArray using the SAME
// u32-length-prefixed-blob wire shape [ByteWriter::PutBlob] already uses
// throughout this file (`[u32 mimeLen][mime bytes][remaining bytes = data]`)
// rather than adding a JNI-side multi-return-value mechanism — the Kotlin
// caller unpacks it with the matching trivial reader (see
// TaglibNativeBridge.extractFirstEmbeddedPicture's own KDoc). `null` return
// means "no embedded picture" (or a parse failure — see the Kotlin-side
// KDoc for why that conflation is safe here, mirroring
// nativeBlobHasEmbeddedPicture's own reasoning).
JNIEXPORT jbyteArray JNICALL
Java_com_voxmachinaaudio_player_audio_tagworker_TaglibNativeBridge_nativeExtractFirstEmbeddedPicture(
        JNIEnv* env, jclass /*clazz*/, jbyteArray blobArray) {
    try {
        if (!blobArray) return nullptr;

        const jsize len = env->GetArrayLength(blobArray);
        std::vector<uint8_t> blob(static_cast<size_t>(len));
        if (len > 0) {
            env->GetByteArrayRegion(blobArray, 0, len,
                                     reinterpret_cast<jbyte*>(blob.data()));
        }

        std::string mime, data;
        if (!voxtaglib::ExtractFirstEmbeddedPicture(blob, &mime, &data)) {
            return nullptr;
        }

        voxtaglib::ByteWriter w;
        w.PutBlob(mime);
        w.PutBytes(data.data(), data.size());
        const auto& out = w.data();

        jbyteArray result = env->NewByteArray(static_cast<jsize>(out.size()));
        if (!result) return nullptr;
        env->SetByteArrayRegion(result, 0, static_cast<jsize>(out.size()),
                                 reinterpret_cast<const jbyte*>(out.data()));
        return result;
    } catch (const std::exception& e) {
        LOGE("nativeExtractFirstEmbeddedPicture: native exception escaped, "
             "converting to failure sentinel: %s", e.what());
        return nullptr;
    } catch (...) {
        LOGE("nativeExtractFirstEmbeddedPicture: unknown native exception "
             "escaped, converting to failure sentinel");
        return nullptr;
    }
}

}  // extern "C"
