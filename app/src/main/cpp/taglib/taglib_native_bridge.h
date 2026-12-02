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
 * Complete-tag capture + write serialization design. See
 * `taglib_native_bridge.cpp` for the full design note and
 * `third_party/taglib/VENDORING.md` for the vendoring/re-pin record.
 *
 * This header exposes the pure-C++ capture/write helpers (no JNI types)
 * so they can be exercised by an on-device gtest without a JVM — the
 * JNI entry points in this same translation unit are a thin marshalling
 * layer over these.
 */
#ifndef VOXMACHINA_TAGLIB_NATIVE_BRIDGE_H
#define VOXMACHINA_TAGLIB_NATIVE_BRIDGE_H

#include <cstdint>
#include <string>
#include <vector>

namespace voxtaglib {

/**
 * A length-prefixed, append-only byte buffer used for the capture blob.
 * All multi-byte integers are little-endian (native ABI order on every
 * target this engine builds for — arm64-v8a / x86_64 — so no explicit
 * byte-swapping is performed; this blob never crosses a machine-
 * endianness boundary, it round-trips within one process/device).
 */
class ByteWriter {
public:
    void PutU8(uint8_t v);
    void PutU32(uint32_t v);
    void PutU64(uint64_t v);
    void PutBytes(const void* data, size_t len);
    void PutBlob(const std::string& bytes);   // u32 length + raw bytes
    void PutString(const std::string& s);     // u32 length + UTF-8 bytes (alias of PutBlob, named for clarity)

    const std::vector<uint8_t>& data() const { return buf_; }

private:
    std::vector<uint8_t> buf_;
};

/** A bounds-checked cursor for reading a ByteWriter-produced blob back. */
class ByteReader {
public:
    ByteReader(const uint8_t* data, size_t len) : data_(data), len_(len) {}

    // Every accessor sets ok_ = false and returns a default value on
    // out-of-bounds/malformed input instead of reading past the buffer —
    // this parses a blob that may have crossed a process
    // boundary from a component that itself parses untrusted files, so
    // defensive bounds-checking here is not optional.
    bool ok() const { return ok_; }
    uint8_t GetU8();
    uint32_t GetU32();
    uint64_t GetU64();
    std::string GetBlob();   // reads u32 length + that many raw bytes
    std::string GetString(); // alias of GetBlob

private:
    bool CheckAvail(size_t n);

    const uint8_t* data_;
    size_t len_;
    size_t pos_ = 0;
    bool ok_ = true;
};

/**
 * Captures the COMPLETE tag block of the file open on `fd` into a
 * self-describing serialized blob (every frame/field + every
 * embedded picture, beyond taglib's simplified PropertyMap).
 *
 * fd ownership (jni_fd_ownership_charter jni.fd1/jni.fd2): this function
 * takes ownership of `fd` from the moment it executes its first
 * statement and closes it (via the underlying TagLib::FileStream, or
 * explicitly if the stream failed to open) on EVERY return path. The
 * caller must not touch `fd` after calling this.
 *
 * Returns true on success with `outBlob` populated; false on any
 * failure (file doesn't open, unrecognized format, etc.) with
 * `outBlob` left empty — the caller (JNI entry point / eventual
 * `:tagworker` orchestration) treats false as "no backup, write
 * forbidden".
 */
bool CaptureCompleteTag(int fd, std::vector<uint8_t>* outBlob);

/**
 * Writes a previously-captured tag blob (from CaptureCompleteTag) to the
 * file open on `fd`, then saves. Same fd-ownership contract as above.
 *
 * Returns true if the file parsed, the blob parsed, and File::save()
 * reported success.
 */
bool WriteTag(int fd, const std::vector<uint8_t>& blob);

/**
 * Merges `currentBlob` and `backupBlob` — both previously produced by
 * [CaptureCompleteTag], both against the SAME file (so the same TagKind) —
 * into one merged blob: for each selected field in `fieldCodes`, the
 * CURRENT structure's value(s) for that field are overwritten with the
 * BACKUP's (including a clean delete-in-current when the backup had the
 * field absent — restoring "originally had no album-artist" is a real
 * case). Every field NOT selected is left byte-untouched from `currentBlob`.
 * The result is a blob [WriteTag] can consume whole, exactly like an
 * ordinary [CaptureCompleteTag] output.
 *
 * **Per-field bytes are exact; LIST STRUCTURAL ORDER is not preserved.** Every KEPT-current entry (ID3v2
 * frame / Xiph field / MP4 item / APE item) is relayed byte-for-byte, with
 * no intermediate `TagLib::String`/typed-value reconstruction for either
 * format (Xiph entries are relayed as pure bytes, mirroring MP4's
 * `RelayMp4ItemValue`, so this guarantee holds uniformly across all four
 * `TagKind`s). What is NOT preserved is
 * POSITION: surviving backup entries for a selected field are APPENDED
 * after the kept-current entries, not spliced in at whatever structural
 * position that key held in `currentBlob`. The "value-faithful, none
 * dropped" contract is met at the value level; a caller relying on
 * original field-declaration ORDER surviving a field-level revert would
 * not be.
 *
 * **Pure in-memory blob transform — takes NO fd, opens no file.** Both
 * inputs are already-captured blobs; this function only ever touches their
 * bytes. See `taglib_native_bridge.cpp`'s "Field-level merge" section for
 * the field-code -> format-native-key table (`KeyTableForField`) and its
 * documented carries (APE's dual-path ART quirk, DISC/TRACK's no-fetch-
 * producer status, MP4/Xiph/APE key-naming conventions that are
 * NOT a hard taglib spec).
 *
 * `fieldCodes` are the stable integer codes the Kotlin-side single source
 * of truth (`FieldRevertCodes`) maps
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField]
 * onto: TITLE=0 ARTIST=1 ALBUM=2 ALBUM_ARTIST=3 YEAR=4 DISC=5 TRACK=6 ART=7
 * LABEL=8 CATALOG_NUMBER=9 GENRE=10 ISRC=12 COMPOSER=13 (code 11 retired)
 * RELEASE_DATE=14 STYLE=15 COUNTRY=16 BARCODE=17 MEDIA=18 PRODUCER=19
 * ENGINEER=20 MIXER=21 (DISC/TRACK's
 * value contract also accepts "N/T", see `taglib_native_bridge.cpp`'s
 * `FieldKeyTable` class KDoc). An out-of-range or unrecognized code is
 * silently ignored (defensive — never a hard failure over a caller sending
 * a code this native build doesn't yet know).
 *
 * Untrusted-blob discipline identical to [WriteTag]'s: `currentBlob`/
 * `backupBlob` may have crossed the `:tagworker` process boundary from a
 * component that itself parses untrusted files, so every accessor is
 * bounds-checked ([ByteReader]) and a malformed/truncated/hostile blob on
 * EITHER side returns `false` (never a partial/corrupt merged blob, never a
 * crash).
 *
 * Refuses (returns `false`) if `currentBlob` and `backupBlob` decode to
 * DIFFERENT `TagKind`s — a cross-format merge (e.g. an ID3v2 frame list
 * merged against an APE item list) is nonsensical; this can only happen if
 * the two blobs were captured from different files/formats, which is a
 * caller-contract violation this function refuses cleanly rather than
 * guessing.
 *
 * Returns true on success with `outBlob` populated; false on any parse
 * failure, TagKind mismatch, or unrecognized blob shape, with `outBlob`
 * left empty.
 */
bool MergeTagBlobs(const std::vector<uint8_t>& currentBlob,
                    const std::vector<uint8_t>& backupBlob,
                    const std::vector<int32_t>& fieldCodes,
                    std::vector<uint8_t>* outBlob);

/**
 * Forward-apply encode primitive. [MergeTagBlobs] above can splice
 * selected fields FROM a backup blob ONTO a current blob, but nothing
 * built a backup-shaped blob OUT OF plain fetched values in the first
 * place.
 *
 * Synthesizes a MINIMAL, VALID, [MergeTagBlobs]-consumable "donor" blob
 * containing ONLY the `[fieldCodes[i]], [values[i]]` pairs supplied —
 * TEXT fields only (TITLE/ARTIST/ALBUM/ALBUM_ARTIST/YEAR/DISC/TRACK/LABEL/
 * CATALOG_NUMBER/GENRE/ISRC/COMPOSER/RELEASE_DATE/STYLE/COUNTRY/BARCODE/
 * MEDIA/PRODUCER/ENGINEER/MIXER; see `kField*` in
 * `taglib_native_bridge.cpp`) — **plus an OPTIONAL embedded
 * picture** via the separate `artBytes`/`artMime` parameters, injected
 * ONLY when `kFieldArt` (7) is present in `fieldCodes`.
 *
 * **ART handling.** `kFieldArt` MAY appear in `fieldCodes`
 * (with a corresponding — but IGNORED — entry in `values`, kept only to
 * preserve the `fieldCodes.size() == values.size()` invariant every other
 * caller of this array pair already relies on). When it does:
 *   - `artBytes` (raw image bytes) and `artMime` (its MIME type, e.g.
 *     `"image/jpeg"`) MUST both be non-empty, or the WHOLE call is refused
 *     (`false`) — "ART selected but no bytes supplied" is a caller-contract
 *     violation, never silently downgraded to "no picture."
 *   - For every NON-ID3v2 `TagKind` (Xiph/MP4/APE), the picture is written
 *     into the donor blob's PICTURE SECTION, in the exact wire shape
 *     [CapturePictures]/[WritePictures] (`taglib_native_bridge.cpp`)
 *     already produce/consume (`mimeType`, `description`="cover",
 *     `pictureType`="Front Cover", `data`) — so the EXISTING
 *     [MergeTagBlobs] `selectArt` relay (which reads this donor's picture
 *     section verbatim when `kFieldArt` is in the merge's own
 *     `fieldCodes`) and [WriteTag]'s existing `WritePictures` call land it
 *     with NO changes to either function.
 *   - For `TagKind::kId3v2Frames` (MP3), the picture instead becomes a
 *     REAL `TagLib::ID3v2::AttachedPictureFrame` (`FrontCover` type,
 *     `artMime`, `artBytes`), `render()`-ed and appended to the donor's
 *     ID3v2 frame list — NOT the (always-empty, wire-shape-parity-only)
 *     picture section — because ID3v2 pictures ride as ordinary `APIC`
 *     frames inside the frame list (see this file's own top-of-file design
 *     note); [MergeTagBlobs]'s existing `MergeId3v2` APIC splice (which
 *     already relays every `APIC`-prefixed frame from the backup/donor's
 *     frame list when `kFieldArt` is selected) picks it up with no changes
 *     needed there either.
 *   - `fieldCodes` NOT containing `kFieldArt`: `artBytes`/`artMime` are
 *     ignored entirely (even if non-empty) — behavior is byte-identical to
 *     a pictureless donor (an always-empty picture section / no injected APIC).
 *
 * **Why this is a MINIMAL blob, not a synthesized COMPLETE tag, and why
 * that is still the exactly-correct [MergeTagBlobs] input.** Every
 * `MergeXxx` function above only ever reads ONE thing out of its
 * `backupBlob` argument: the entries whose key/frame-id matches a
 * SELECTED field in `fieldCodes` (see e.g. `MergeId3v2`'s own `bakFrames`
 * loop). Every entry this blob DOESN'T carry for an unselected field is
 * never read from the backup side at all — `currentBlob`'s own matching
 * entry (or its total absence) is what survives instead. A donor blob
 * containing ONLY the selected fields' entries is therefore already
 * IDENTICAL, from `MergeTagBlobs`'s point of view, to a donor blob that
 * also carried a full, faithfully-reconstructed copy of every OTHER field
 * — the extra entries would just be ignored. Building only what is
 * actually read is the narrowest correct implementation, not a shortcut.
 *
 * **Picture section is empty (0 pictures) UNLESS `kFieldArt` is selected
 * with a non-empty `artBytes`/`artMime`** (see the ART handling bullet
 * list above) — for every non-ID3v2 `TagKind`. ID3v2's own trailing `u32
 * 0` placeholder is unconditional (the same always-0 wire-shape-parity
 * value [CaptureCompleteTag]/[MergeTagBlobs] already emit for that
 * `TagKind` — ID3v2 pictures ride inside the frame list itself, never the
 * separate picture section, so this placeholder never varies with ART).
 *
 * **Frame/item construction is done via TagLib's OWN public
 * construction/render API** (`ID3v2::TextIdentificationFrame`,
 * `APE::Item`'s text constructor, `MP4::Item`'s typed constructors, a
 * plain key+`StringList` pair for Xiph) — never a hand-assembled byte
 * layout. This keeps the synthesized bytes exactly what taglib itself
 * would produce for that field, the same "never re-derive a wire format
 * by hand" discipline [WriteId3v2]/[WriteApe] etc. already follow on the
 * READ side.
 *
 * **ID3v2 frame-header version is not ambiguous for this call site.**
 * `TagLib::ID3v2::Frame::Header` defaults to major version 4 for any
 * freshly-constructed frame (never parsed from an existing tag), and
 * `WriteTag`'s own ID3v2 path (`taglib_native_bridge.cpp`'s `WriteTag`)
 * unconditionally `strip()`s any pre-existing ID3v2 tag and re-creates a
 * FRESH one via `ID3v2Tag(create=true)` before ever parsing a frame back
 * out of a blob — and `TagLib::ID3v2::Header` (the TAG-level header, not
 * the per-frame one) ALSO defaults to major version 4. Both sides of the
 * eventual `FrameFactory::createFrame(raw, tag->header())` call this
 * donor blob feeds into (via `WriteId3v2`) therefore agree on version 4
 * by construction, with no explicit version-plumbing needed here.
 *
 * DISC/TRACK are encoded as `MP4::Item::Type::IntPair` (`(n, 0)` — "total
 * unknown," matching taglib's own convention for an item whose second
 * half was never supplied) for the MP4 `TagKind`; the supplied value MUST
 * parse as a plain non-negative integer — a non-numeric DISC/TRACK value
 * fails the WHOLE call (returns `false`) rather than silently coercing to
 * `0` or dropping just that one field, so a caller-side bug is loud, not
 * a quiet mis-write.
 *
 * Untrusted-input discipline is NOT the same posture as [MergeTagBlobs]'s
 * — `fieldCodes`/`values`/`artBytes`/`artMime` are TRUSTED, already-
 * resolved caller values (the enrichment pipeline's own fetched strings
 * and fetched/cached image bytes), not bytes that crossed a process
 * boundary from a component parsing an untrusted file. Still,
 * `fieldCodes.size() != values.size()`, an unrecognized `tagKind`, an
 * unrecognized/no-native-key field code, a non-numeric DISC/TRACK value,
 * or `kFieldArt` selected with an empty `artBytes`/`artMime` are all
 * refused (`false`) rather than guessed.
 *
 * Returns true on success with `outBlob` populated (in the exact shape
 * [CaptureCompleteTag]/[MergeTagBlobs] themselves produce — the SAME
 * `kMagic`/`kVersion`/`TagKind` header, so it round-trips through
 * [MergeTagBlobs] and [WriteTag] unchanged); false on any refusal above,
 * with `outBlob` left empty.
 */
bool SynthesizeDonorBlob(uint8_t tagKind,
                          const std::vector<int32_t>& fieldCodes,
                          const std::vector<std::string>& values,
                          const std::string& artBytes,
                          const std::string& artMime,
                          std::vector<uint8_t>* outBlob);

/**
 * One typed embedded picture to inject via the widened N-picture
 * [SynthesizeDonorBlob] overload below.
 *
 * `typeCode` is TagLib's OWN ID3v2-picture-type integer space
 * (`TagLib::Utils::pictureTypeToString`/
 * `TagLib::ID3v2::AttachedPictureFrame::Type` share the identical
 * numbering — see `toolkit/tpicturetype.h`/`.cpp`) — this bridge accepts
 * ONLY `3` (Front Cover) and `4` (Back Cover); any other value refuses
 * the WHOLE [SynthesizeDonorBlob] call (fail-closed:
 * "never a partial write," never silently dropped or coerced).
 *
 * `description` and `typeCode` are INDEPENDENT wire fields — this
 * bridge never derives one from the other (e.g. the front-only
 * convenience overload's own donor entry hardcodes `description="cover"`
 * regardless of `typeCode`'s own "Front Cover" wire string).
 */
struct ArtEntry {
    int32_t typeCode = 0;
    std::string mime;
    std::string description;
    std::string bytes;
};

/**
 * Widened N-picture sibling of the
 * five-argument [SynthesizeDonorBlob] overload above. Behaves identically
 * in every respect (field synthesis, refusal posture, wire shape) except
 * the single scalar `artBytes`/`artMime` pair is replaced by `artEntries`
 * — zero or more [ArtEntry] values, each independently typed (front/back)
 * and independently described.
 *
 * **`kFieldArt` (7) presence in `fieldCodes` and `artEntries` non-emptiness
 * must agree** — `kFieldArt` selected with an empty `artEntries`, or
 * `artEntries` non-empty with `kFieldArt` NOT selected, is refused
 * (`false`) — the same fail-closed posture the five-argument overload
 * uses for its own artBytes/artMime-empty case.
 *
 * Each entry's `bytes`/`mime` must be non-empty and `typeCode` must be `3`
 * (Front Cover) or `4` (Back Cover) — any other shape refuses the WHOLE
 * call (see [ArtEntry]'s own doc), never a partial write of the entries
 * that DID validate.
 *
 * **MP4 first-entry-must-be-front refusal.** For
 * `tagKind == kMp4Items` specifically, a non-empty `artEntries` whose FIRST
 * element's `typeCode != 3` (Front) is ALSO refused — MP4 `covr` carries no
 * picture-type byte at all (positional only, per the wire-placement bullet
 * below), so position 0 is the slot every reader treats as FRONT. This
 * catches BOTH the sole-entry back-only case (`[back]`) and a 2-entry
 * mis-ordering (`[back, front]`) — anything whose first element is not the
 * front would silently mislabel a back cover as the front, and MP4 has no
 * type byte to self-correct it. Front-only (`[front]`) and correctly-
 * ordered front+back (`[front, back]`) calls are unaffected (front always
 * occupies `covr[0]` in both shapes).
 *
 * **Per-`TagKind` wire placement:**
 *   - `kId3v2Frames`: each entry becomes a real
 *     `TagLib::ID3v2::AttachedPictureFrame` (`setType` from the entry's
 *     OWN `typeCode`, `setMimeType`/`setDescription`/`setPicture` from
 *     the entry's own fields), `render()`-ed and appended to the donor's
 *     frame list, in `artEntries` order — exactly like the five-argument
 *     overload's single APIC, just N of them.
 *   - `kXiphFields`/`kMp4Items`/`kApeItems`: every entry lands in the
 *     donor blob's generic PICTURE SECTION, in the exact wire shape
 *     [CapturePictures]/[WritePictures] already produce/consume
 *     (`mimeType`, `description`, `pictureType` via
 *     `TagLib::Utils::pictureTypeToString(entry.typeCode)`, `data`), one
 *     entry per [ArtEntry], in `artEntries` order — the SAME generic
 *     picture-section mechanism already used for a single front picture
 *     ([WritePictures]'s underlying `TagLib::File::setComplexProperties
 *     ("PICTURE", ...)` call is itself list-capable, and
 *     already routes MP4 `covr` positionally by LIST ORDER — front-then-
 *     back in `artEntries` order lands as `covr[0]`/`covr[1]`, no
 *     MP4-specific code needed here).
 *
 * **Byte-identity.** The five-argument overload is implemented IN
 * TERMS OF this one (a single `{typeCode=3 (Front Cover), mime,
 * description="cover", bytes}` entry), not a parallel code path — so
 * front-only output is byte-identical to a single-front
 * write BY CONSTRUCTION, not merely by coincidence-tested behavior.
 *
 * Untrusted-input discipline, `TagKind`/field-code refusal posture, and
 * return-value contract are otherwise identical to the five-argument
 * overload's own doc above.
 */
bool SynthesizeDonorBlob(uint8_t tagKind,
                          const std::vector<int32_t>& fieldCodes,
                          const std::vector<std::string>& values,
                          const std::vector<ArtEntry>& artEntries,
                          std::vector<uint8_t>* outBlob);

/**
 * Inspects an ALREADY-CAPTURED [CaptureCompleteTag] blob (the SAME blob
 * `TagWriteBackOrchestrator` step 2 already holds before every write) and
 * reports whether that file carries at least one embedded picture — WITHOUT
 * opening the file a second time, without constructing any `TagLib::File`
 * object, and without touching TagLib's own tag/picture APIs at all. This is
 * a pure, in-memory, bounds-checked walk of the blob's own bytes (the exact
 * per-`TagKind` structural readers [MergeTagBlobs] already uses internally —
 * `ReadFrameList`/`ReadXiphFields`/`ReadMp4Items`/`ReadApeItems` — consuming
 * the tag-kind section down to the trailing picture-count word every
 * non-ID3v2 blob carries; ID3v2 pictures ride inside the frame list itself,
 * so that kind instead scans for a rendered `APIC` frame ID).
 *
 * **This is a byproduct of the capture, not a second probe of the file.** The caller (Kotlin) already
 * has the captured blob in hand for the backup-commit step; this function
 * only reads bytes that call already produced.
 *
 * Returns true on success with `outHasPicture` populated (true iff the blob
 * carries ≥1 embedded picture); false on a malformed/truncated/unrecognized
 * blob — a shape that should never occur for a blob this same process just
 * produced via [CaptureCompleteTag], but bounds-checked defensively anyway,
 * per this file's standing untrusted-blob discipline. A `false` return
 * leaves `outHasPicture` unset; the caller must not read it.
 */
bool BlobHasEmbeddedPicture(const std::vector<uint8_t>& blob, bool* outHasPicture);

/**
 * Sibling of [BlobHasEmbeddedPicture]:
 * extracts the FIRST embedded picture's raw bytes + MIME type from an
 * ALREADY-CAPTURED [CaptureCompleteTag] blob — the art-write readback
 * witness's own input ("the written picture's dimensions equal the fetched
 * original"). Called against a blob captured from the JUST-WRITTEN file
 * (post-swap re-capture), never the pre-write original.
 *
 * Same no-fd, no-`TagLib::File`, pure-in-memory-blob-walk posture as
 * [BlobHasEmbeddedPicture] for every non-ID3v2 `TagKind` (reads the trailing
 * picture section's first entry directly). For `kId3v2Frames`, the picture
 * rides as a real `APIC` frame inside the frame list — this function
 * reconstructs it via TagLib's OWN `ID3v2::FrameFactory::createFrame` +
 * `AttachedPictureFrame::picture()`/`mimeType()` (never a hand-rolled APIC
 * body parse), against a synthesized major-version-4 `ID3v2::Header` —
 * matching the SAME version-4 convention [SynthesizeDonorBlob]'s own doc
 * establishes for every frame this bridge ever constructs from a blob.
 *
 * Returns true on success with `outMime`/`outData` populated; false if the
 * blob carries no picture at all (mirrors [BlobHasEmbeddedPicture] returning
 * `false`/no-picture) or is malformed/truncated.
 */
bool ExtractFirstEmbeddedPicture(const std::vector<uint8_t>& blob,
                                  std::string* outMime,
                                  std::string* outData);

}  // namespace voxtaglib

#endif  // VOXMACHINA_TAGLIB_NATIVE_BRIDGE_H
