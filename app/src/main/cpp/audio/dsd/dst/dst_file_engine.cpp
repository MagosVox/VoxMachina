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

// DST file-level engine implementation.
//
// FD ownership: this layer holds the FD from OpenFd entry through Close. On
// any OpenFd failure, the FD is closed before return — mirrors the
// WavpackFileEngine contract.

#include "dst_file_engine.h"

#include <unistd.h>      // ::close, ::pread, ::lseek
#include <sys/types.h>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <new>           // std::bad_alloc — catch surface

namespace voxmachina::dsd::dst {

namespace {

// ── Big-endian byte readers (DSDIFF is big-endian throughout) ──────────────
inline uint16_t BeU16(const uint8_t* p) noexcept {
    return static_cast<uint16_t>(p[0]) << 8 | p[1];
}
inline uint32_t BeU32(const uint8_t* p) noexcept {
    return (static_cast<uint32_t>(p[0]) << 24) |
           (static_cast<uint32_t>(p[1]) << 16) |
           (static_cast<uint32_t>(p[2]) << 8)  |
            static_cast<uint32_t>(p[3]);
}
inline uint64_t BeU64(const uint8_t* p) noexcept {
    return (static_cast<uint64_t>(BeU32(p))     << 32) |
           (static_cast<uint64_t>(BeU32(p + 4)));
}

inline bool ChunkIdEq(const uint8_t* p, const char* id) noexcept {
    return p[0] == static_cast<uint8_t>(id[0]) &&
           p[1] == static_cast<uint8_t>(id[1]) &&
           p[2] == static_cast<uint8_t>(id[2]) &&
           p[3] == static_cast<uint8_t>(id[3]);
}

} // namespace

DstFileEngine::~DstFileEngine() { Close(); }

void DstFileEngine::Close() noexcept {
    if (fd_ >= 0) {
        ::close(fd_);
        fd_ = -1;
    }
}

bool DstFileEngine::SeekAbs(int64_t abs_offset) noexcept {
    const off_t r = ::lseek(fd_, static_cast<off_t>(abs_offset), SEEK_SET);
    if (r != static_cast<off_t>(abs_offset)) {
        last_error_ = "dst_engine: lseek failed";
        return false;
    }
    file_position_ = abs_offset;
    return true;
}

bool DstFileEngine::ReadAt(int64_t abs_offset, uint8_t* dst, size_t n) noexcept {
    // pread() — independent of file_position_, safe under concurrent seeks.
    size_t total = 0;
    while (total < n) {
        ssize_t got = ::pread(fd_,
                              dst + total,
                              n - total,
                              static_cast<off_t>(abs_offset + static_cast<int64_t>(total)));
        if (got <= 0) {
            if (got == 0) {
                last_error_ = "dst_engine: unexpected EOF during read";
            } else {
                // EIO / EBADF propagate as kReadFailed.
                last_error_ = "dst_engine: pread failed (EIO / EBADF)";
            }
            return false;
        }
        total += static_cast<size_t>(got);
    }
    return true;
}

DstEngineError DstFileEngine::OpenFd(int fd, int64_t data_offset) {
    // Validate BEFORE ownership transfer. The bridge JNI contract
    // (DstNativeBridge.kt: "native takes ownership of the detached FD
    // unconditionally on entry. On any failure path, native closes it
    // before returning 0") assumes a real FD was successfully detached
    // upstream. A caller-supplied fd < 0 means no FD ever existed —
    // there is nothing to take, nothing to close. Calling Close() after
    // assigning fd_ = -1 would invoke ::close(-1), a silent no-op that
    // sets errno=EBADF on some libc builds and obscures real diagnostics.
    if (fd < 0) {
        last_error_ = "dst_engine: invalid FD";
        return DstEngineError::kFdInvalid;
    }
    // FD ownership: taken unconditionally on entry (post-validation).
    fd_ = fd;
    data_offset_ = data_offset;
    file_position_ = 0;
    cancel_.store(false, std::memory_order_relaxed);

    const DstEngineError r = ParseContainer();
    if (r != DstEngineError::kOk) {
        Close();
        return r;
    }

    if (n_channels_ <= 0 || n_channels_ > static_cast<int>(kMaxChannels)) {
        last_error_ = "dst_engine: unsupported channel count";
        Close();
        return DstEngineError::kUnsupportedChannels;
    }
    // Frame storage sized for the largest plausible DST frame body: spec
    // §10.6.1.3.1 ties Frame_Length to FS (e.g. 4704 bytes per channel at
    // DSD64). Compressed body bounded by uncompressed size × N_Channels
    // (DST is a compressor — frames never grow); we double to leave headroom
    // for the rare "barely-compressed" frame in edge encoders.
    const size_t uncompressed_bytes =
        static_cast<size_t>(frame_length_) * static_cast<size_t>(n_channels_);
    // Bounded-allocation contract. `frame_length_` is already
    // pre-bounded by `kMaxFrameLengthBytes` at ParseContainer, so worst-case here is
    // 196_608 × 8 channels × 2 headroom = 3 MiB total. Even so, allocator pressure on
    // the device can deny the request; std::bad_alloc must NOT propagate (the
    // declaration is not `noexcept`, but `std::terminate` is still the wrong
    // shape — we surface a typed error instead).
    try {
        frame_buf_.assign(uncompressed_bytes * 2, 0);
        frame_decoded_.assign(uncompressed_bytes, 0);

        for (int ch = 0; ch < n_channels_; ++ch) {
            ch_buf_[ch].assign(frame_length_, 0);
        }
    } catch (const std::bad_alloc&) {
        last_error_ = "dst_engine: frame buffer allocation failed (out of memory)";
        Close();
        return DstEngineError::kAllocationFailed;
    }
    ch_buf_filled_ = 0;
    ch_buf_pos_ = 0;

    next_dstf_offset_ = first_dstf_offset_;
    frames_consumed_ = 0;
    emitted_per_channel_ = 0;

    // Invalidate any cached frame-offset index from a prior handle.
    // The index is lazy-built on the first SeekTo call against this handle.
    frame_offsets_.clear();

    return DstEngineError::kOk;
}

DstEngineError DstFileEngine::ParseContainer() noexcept {
    // Read FRM8 header (16 bytes: "FRM8" + 8-byte size + "DSD " form type).
    uint8_t hdr[16];
    if (!ReadAt(data_offset_ + 0, hdr, sizeof(hdr))) {
        return DstEngineError::kReadFailed;
    }
    if (!ChunkIdEq(hdr, "FRM8")) {
        last_error_ = "dst_engine: not a DSDIFF (FRM8 magic absent)";
        return DstEngineError::kMagicMismatch;
    }
    const int64_t form_data_size = static_cast<int64_t>(BeU64(hdr + 4));
    if (form_data_size <= 0) {
        last_error_ = "dst_engine: FRM8 form data size out of range";
        return DstEngineError::kContainerMalformed;
    }
    if (!ChunkIdEq(hdr + 12, "DSD ")) {
        last_error_ = "dst_engine: unsupported FRM8 form type (expected 'DSD ')";
        return DstEngineError::kContainerMalformed;
    }

    const int64_t end_position = data_offset_ + 12 + form_data_size;
    int64_t position = data_offset_ + 16;

    bool saw_prop = false, saw_dst = false, saw_frte = false;
    int64_t dst_body_start = 0;
    int64_t dst_body_end = 0;
    // Capture FRTE frame_rate here so Frame_Length can be derived after the
    // walk completes — DSDIFF Philips 1.5 does not constrain top-level chunk
    // order, and the JVM DffContainerParser admits DST-before-PROP files.
    // Deriving Frame_Length inline at the DST handler hard-fails on those
    // valid shapes because sample_rate_hz_ is still 0 at that point.
    uint16_t frte_frame_rate = 0;
    while (position + 12 <= end_position) {
        uint8_t chunk_hdr[12];
        if (!ReadAt(position, chunk_hdr, sizeof(chunk_hdr))) {
            return DstEngineError::kReadFailed;
        }
        const int64_t chunk_size = static_cast<int64_t>(BeU64(chunk_hdr + 4));
        if (chunk_size < 0) {
            last_error_ = "dst_engine: negative chunkSize";
            return DstEngineError::kContainerMalformed;
        }
        const int64_t chunk_body = position + 12;

        if (ChunkIdEq(chunk_hdr, "PROP")) {
            // PROP body opens with 4-byte propType, then nested sub-chunks.
            if (chunk_size < 4) {
                last_error_ = "dst_engine: PROP body too short";
                return DstEngineError::kContainerMalformed;
            }
            int64_t prop_pos = chunk_body + 4;
            const int64_t prop_end = chunk_body + chunk_size;
            while (prop_pos + 12 <= prop_end) {
                uint8_t sub_hdr[12];
                if (!ReadAt(prop_pos, sub_hdr, sizeof(sub_hdr))) {
                    return DstEngineError::kReadFailed;
                }
                const int64_t sub_size = static_cast<int64_t>(BeU64(sub_hdr + 4));
                if (sub_size < 0 || prop_pos + 12 + sub_size > prop_end) {
                    last_error_ = "dst_engine: PROP sub-chunk overruns PROP body";
                    return DstEngineError::kContainerMalformed;
                }
                if (ChunkIdEq(sub_hdr, "FS  ")) {
                    if (sub_size < 4) {
                        last_error_ = "dst_engine: FS sub-chunk too short";
                        return DstEngineError::kContainerMalformed;
                    }
                    uint8_t fs[4];
                    if (!ReadAt(prop_pos + 12, fs, 4)) {
                        return DstEngineError::kReadFailed;
                    }
                    sample_rate_hz_ = static_cast<int64_t>(BeU32(fs));
                } else if (ChunkIdEq(sub_hdr, "CHNL")) {
                    if (sub_size < 2) {
                        last_error_ = "dst_engine: CHNL sub-chunk too short";
                        return DstEngineError::kContainerMalformed;
                    }
                    uint8_t ch[2];
                    if (!ReadAt(prop_pos + 12, ch, 2)) {
                        return DstEngineError::kReadFailed;
                    }
                    n_channels_ = static_cast<int>(BeU16(ch));
                }
                // CMPR is not load-bearing here — Kotlin parser already
                // discriminated to admit this engine; we trust the path.
                prop_pos += 12 + sub_size;
                if (sub_size & 1) ++prop_pos;  // IFF pad byte
            }
            saw_prop = true;
        } else if (ChunkIdEq(chunk_hdr, "DST ")) {
            // DST body opens with FRTE sub-chunk.
            saw_dst = true;
            dst_body_start = chunk_body;
            dst_body_end = chunk_body + chunk_size;
            uint8_t frte_hdr[12];
            if (chunk_size < 18) {
                last_error_ = "dst_engine: DST body too small to contain FRTE";
                return DstEngineError::kContainerMalformed;
            }
            if (!ReadAt(chunk_body, frte_hdr, sizeof(frte_hdr))) {
                return DstEngineError::kReadFailed;
            }
            if (!ChunkIdEq(frte_hdr, "FRTE")) {
                last_error_ = "dst_engine: first DST sub-chunk is not FRTE";
                return DstEngineError::kContainerMalformed;
            }
            const int64_t frte_size = static_cast<int64_t>(BeU64(frte_hdr + 4));
            if (frte_size != 6) {
                last_error_ = "dst_engine: FRTE size != 6";
                return DstEngineError::kContainerMalformed;
            }
            uint8_t frte_body[6];
            if (!ReadAt(chunk_body + 12, frte_body, sizeof(frte_body))) {
                return DstEngineError::kReadFailed;
            }
            num_frames_  = static_cast<uint64_t>(BeU32(frte_body));
            const uint16_t frame_rate = BeU16(frte_body + 4);
            if (num_frames_ == 0 || frame_rate == 0) {
                last_error_ = "dst_engine: FRTE numFrames or frameRate is zero";
                return DstEngineError::kContainerMalformed;
            }
            // Frame_Length derivation is deferred to after the chunk walk
            // completes (post-loop block) so DST-before-PROP file shapes —
            // valid per DSDIFF Philips 1.5 and admitted by the JVM
            // DffContainerParser — do not hard-fail here when
            // sample_rate_hz_ is still 0. We capture frame_rate locally and
            // resolve Frame_Length once both FS (from PROP) and frame_rate
            // (from this FRTE) are known. Spec §10.6.1.3.1 + Table 10.15:
            //   Frame_Length (bytes/ch) = FS / frame_rate / 8
            frte_frame_rate = frame_rate;
            saw_frte = true;
            // First DSTF sub-chunk follows FRTE + its pad.
            first_dstf_offset_ = chunk_body + 12 + 6;
            // FRTE_body is 6 bytes — even, no IFF pad.
            dst_chunk_end_ = dst_body_end;
        }
        position = chunk_body + chunk_size;
        if (chunk_size & 1) ++position;  // IFF pad byte
        if (saw_prop && saw_dst && saw_frte) break;
    }

    if (!saw_prop) {
        last_error_ = "dst_engine: PROP missing";
        return DstEngineError::kContainerMalformed;
    }
    if (!saw_dst || !saw_frte) {
        last_error_ = "dst_engine: DST/FRTE missing";
        return DstEngineError::kContainerMalformed;
    }
    if (sample_rate_hz_ == 0 || n_channels_ == 0) {
        last_error_ = "dst_engine: PROP/FS or PROP/CHNL missing";
        return DstEngineError::kContainerMalformed;
    }
    // Post-walk Frame_Length derivation. Both inputs (FS from PROP, frame_rate
    // from FRTE) are guaranteed non-zero here by the validation block above
    // and by the in-loop frame_rate==0 reject. This placement is order-
    // independent — DST-before-PROP and PROP-before-DST both succeed.
    if (frte_frame_rate == 0) {
        // Defensive: saw_frte=true implies frte_frame_rate was assigned above,
        // but a future refactor could break the invariant. Reject crisply.
        last_error_ = "dst_engine: FRTE frame_rate missing post-walk";
        return DstEngineError::kContainerMalformed;
    }
    const int64_t fl =
        sample_rate_hz_ / static_cast<int64_t>(frte_frame_rate) / 8;
    // Tight upper bound — adversarial DST with absurd FrameRate
    // (e.g. FR=1) could declare ~256 MiB/channel; reject BEFORE the paranoid
    // (1 << 24) backstop. Covers DSD2048 @ FR=75 (150_528 B/ch) with 30% headroom.
    if (fl > static_cast<int64_t>(kMaxFrameLengthBytes)) {
        last_error_ = "dst_engine: frame_length exceeds kMaxFrameLengthBytes (DSD2048 @ FR=75 bound)";
        return DstEngineError::kContainerMalformed;
    }
    // Underflow backstop. The upper bound is the tighter kMaxFrameLengthBytes
    // check above (196_608 < 1 << 24), so only the `fl <= 0` arm is live.
    if (fl <= 0) {
        last_error_ = "dst_engine: derived Frame_Length non-positive";
        return DstEngineError::kContainerMalformed;
    }
    frame_length_ = static_cast<uint32_t>(fl);
    return DstEngineError::kOk;
}

DstEngineError DstFileEngine::ReadNextDstfFrame(uint32_t& body_size_out) noexcept {
    if (frames_consumed_ >= num_frames_) {
        return DstEngineError::kEofUnexpected;  // clean end-of-frames
    }
    if (next_dstf_offset_ + 12 > dst_chunk_end_) {
        last_error_ = "dst_engine: DST body exhausted before all frames consumed";
        return DstEngineError::kContainerMalformed;
    }
    uint8_t hdr[12];
    if (!ReadAt(next_dstf_offset_, hdr, sizeof(hdr))) {
        return DstEngineError::kReadFailed;
    }
    // Spec: each DST frame body is a DSTF sub-chunk; some encoders also emit
    // DSTC (CRC). We skip DSTC and keep walking until we hit DSTF.
    //
    // DSTC sub-chunks are skipped per
    // DSDIFF Philips 1.5 chunk-walker discipline — the BE u64 size field is
    // read from the 12-byte sub-chunk header, walker advances by
    // (12 + size + odd-pad), bound-checked against dst_chunk_end_ before
    // each iteration; negative declared sizes reject typed
    // (kContainerMalformed). CRC32 validation of DSTC payload is NOT
    // performed.
    while (!ChunkIdEq(hdr, "DSTF")) {
        const int64_t size = static_cast<int64_t>(BeU64(hdr + 4));
        if (size < 0) {
            last_error_ = "dst_engine: negative DST sub-chunk size";
            return DstEngineError::kContainerMalformed;
        }
        next_dstf_offset_ += 12 + size;
        if (size & 1) ++next_dstf_offset_;
        if (next_dstf_offset_ + 12 > dst_chunk_end_) {
            last_error_ = "dst_engine: DST body exhausted (no DSTF found)";
            return DstEngineError::kContainerMalformed;
        }
        if (!ReadAt(next_dstf_offset_, hdr, sizeof(hdr))) {
            return DstEngineError::kReadFailed;
        }
    }
    const int64_t size = static_cast<int64_t>(BeU64(hdr + 4));
    if (size <= 0 || static_cast<size_t>(size) > frame_buf_.size()) {
        last_error_ = "dst_engine: DSTF body size out of range";
        return DstEngineError::kContainerMalformed;
    }
    if (!ReadAt(next_dstf_offset_ + 12, frame_buf_.data(),
                static_cast<size_t>(size))) {
        return DstEngineError::kReadFailed;
    }
    body_size_out = static_cast<uint32_t>(size);
    next_dstf_offset_ += 12 + size;
    if (size & 1) ++next_dstf_offset_;
    return DstEngineError::kOk;
}

DstEngineError DstFileEngine::DecodeAndDistribute(uint32_t body_size) noexcept {
    FrameHeaderContext ctx{};
    ctx.n_channels  = static_cast<unsigned>(n_channels_);
    ctx.frame_length = frame_length_;

    const DecodeStatus s = frame_decoder_.Decode(
        frame_buf_.data(),
        static_cast<size_t>(body_size),
        ctx,
        frame_decoded_.data(),
        frame_decoded_.size());
    if (s != DecodeStatus::kOk) {
        // Diagnostic widening: the FrameDecoder collapses ≥5 distinct sub-statuses
        // into a single DecodeStatus + side-channel getters. Embed all of them in
        // last_error_ so the JNI-surfaced message names the failing enum directly.
        std::snprintf(
            last_error_buf_, sizeof(last_error_buf_),
            "dst_engine: FrameDecoder rejected DST frame: status=%d, "
            "header_status=%d, ptable_status=%d, expected_fl=%u, observed_fl=%zu",
            static_cast<int>(s),
            static_cast<int>(frame_decoder_.last_header_status()),
            static_cast<int>(frame_decoder_.last_ptable_status()),
            static_cast<unsigned>(frame_decoder_.expected_frame_length()),
            static_cast<size_t>(frame_decoder_.observed_frame_length()));
        last_error_ = last_error_buf_;
        return DstEngineError::kFrameDecodeFailed;
    }
    // FrameDecoder emits BYTE_INTERLEAVED — for byte_nr in [0, Frame_Length):
    //   for ch in [0, N_Channels): emit DSD_Byte[ch][byte_nr]
    // We de-interleave into per-channel ring buffers.
    //
    // Loop transpose: outer loop is channel,
    // inner loop is byte: writes are sequential within ch_buf_[ch] (one cache
    // line at a time, prefetcher-friendly), reads from frame_decoded_ are
    // strided by nc. Trade-off: for 2-channel the two orderings perform near-
    // identically; for ≥4-channel the sequential-write side wins because
    // scattered writes across nc distinct vector buffers thrashed cache. NEON
    // gather/scatter intrinsics could improve further but are deferred
    // pending measurement.
    const uint32_t fl = frame_length_;
    const int nc = n_channels_;
    for (int ch = 0; ch < nc; ++ch) {
        uint8_t* dst = ch_buf_[ch].data();
        const uint8_t* src = frame_decoded_.data() + ch;
        for (uint32_t b = 0; b < fl; ++b) {
            dst[b] = src[b * nc];
        }
    }
    ch_buf_filled_ = fl;
    ch_buf_pos_ = 0;
    ++frames_consumed_;
    return DstEngineError::kOk;
}

int32_t DstFileEngine::ReadEmissionCycle(uint8_t* out) noexcept {
    if (fd_ < 0) {
        last_error_ = "dst_engine: read after close";
        return -static_cast<int32_t>(DstEngineError::kFdInvalid);
    }
    if (out == nullptr) {
        last_error_ = "dst_engine: null output buffer";
        return -static_cast<int32_t>(DstEngineError::kFdInvalid);
    }

    const int nc = n_channels_;
    const std::size_t emit_per_ch = static_cast<std::size_t>(kDstEmitBlockBytes);
    std::size_t delivered_per_ch = 0;

    while (delivered_per_ch < emit_per_ch) {
        if (ch_buf_pos_ >= ch_buf_filled_) {
            if (cancel_.load(std::memory_order_relaxed)) {
                last_error_ = "dst_engine: cancelled";
                return -static_cast<int32_t>(DstEngineError::kCancelled);
            }
            uint32_t body_size = 0;
            const DstEngineError r = ReadNextDstfFrame(body_size);
            if (r == DstEngineError::kEofUnexpected) {
                return static_cast<int32_t>(delivered_per_ch);
            }
            if (r != DstEngineError::kOk) {
                return -static_cast<int32_t>(r);
            }
            const DstEngineError d = DecodeAndDistribute(body_size);
            if (d != DstEngineError::kOk) {
                return -static_cast<int32_t>(d);
            }
        }
        const std::size_t avail = ch_buf_filled_ - ch_buf_pos_;
        const std::size_t copy =
            (avail < emit_per_ch - delivered_per_ch)
                ? avail
                : (emit_per_ch - delivered_per_ch);
        for (int ch = 0; ch < nc; ++ch) {
            std::memcpy(out + ch * static_cast<std::ptrdiff_t>(emit_per_ch)
                            + static_cast<std::ptrdiff_t>(delivered_per_ch),
                        ch_buf_[ch].data() + ch_buf_pos_,
                        copy);
        }
        ch_buf_pos_ += copy;
        delivered_per_ch += copy;
    }

    emitted_per_channel_ += static_cast<int64_t>(delivered_per_ch);
    return static_cast<int32_t>(delivered_per_ch);
}

int64_t DstFileEngine::SeekTo(int64_t dsd_byte_offset_per_channel) noexcept {
    if (fd_ < 0) {
        last_error_ = "dst_engine: seek after close";
        return -static_cast<int64_t>(DstEngineError::kFdInvalid);
    }
    if (dsd_byte_offset_per_channel < 0) dsd_byte_offset_per_channel = 0;

    // Each frame is exactly frame_length_ bytes per channel. Snap to frame-
    // start ≤ target.
    if (frame_length_ == 0) {
        last_error_ = "dst_engine: seek before OpenFd";
        return -static_cast<int64_t>(DstEngineError::kSeekFailed);
    }
    const int64_t target_frame =
        dsd_byte_offset_per_channel / static_cast<int64_t>(frame_length_);
    const int64_t aligned_per_ch =
        target_frame * static_cast<int64_t>(frame_length_);

    // Lazy-on-first-seek frame-boundary index.
    // On the first SeekTo against this handle, walk the DST body once and
    // cache every DSTF sub-chunk's header offset. Subsequent seeks O(1)
    // index in instead of re-walking the body.
    if (frame_offsets_.empty()) {
        // Reserve based on num_frames_ (FRTE-declared) to keep allocation
        // contiguous; the walk may emit fewer entries if the body is short.
        if (num_frames_ > 0 && num_frames_ < (1ULL << 30)) {
            frame_offsets_.reserve(static_cast<size_t>(num_frames_));
        }
        int64_t walk_offset = first_dstf_offset_;
        while (walk_offset + 12 <= dst_chunk_end_) {
            // Cancel-mid-seek-index check. Adversarial-large
            // containers (DSD256 / 1-hour ≈ 270k pread syscalls) would otherwise drive an uncancellable
            // index walk; this check is a relaxed-load O(1) per iteration. Partial
            // index is cleared so the next non-cancelled seek rebuilds cleanly.
            if (cancel_.load(std::memory_order_relaxed)) {
                frame_offsets_.clear();
                last_error_ = "dst_engine: seek-index build cancelled";
                return -static_cast<int64_t>(DstEngineError::kCancelled);
            }
            uint8_t hdr[12];
            if (!ReadAt(walk_offset, hdr, sizeof(hdr))) {
                // Drop partial index — next seek will rebuild.
                frame_offsets_.clear();
                return -static_cast<int64_t>(DstEngineError::kReadFailed);
            }
            const int64_t size = static_cast<int64_t>(BeU64(hdr + 4));
            if (size < 0) {
                last_error_ = "dst_engine: negative DST sub-chunk size during seek-index build";
                frame_offsets_.clear();
                return -static_cast<int64_t>(DstEngineError::kContainerMalformed);
            }
            if (ChunkIdEq(hdr, "DSTF")) {
                frame_offsets_.push_back(walk_offset);
            }
            // DSTC (CRC) and other non-DSTF sub-chunks are walked over
            // without indexing — symmetric with ReadNextDstfFrame.
            walk_offset += 12 + size;
            if (size & 1) ++walk_offset;
        }
        if (frame_offsets_.empty()) {
            last_error_ = "dst_engine: seek-index build found no DSTF sub-chunks";
            return -static_cast<int64_t>(DstEngineError::kSeekFailed);
        }
    }

    // Clamp target_frame into the index range; seek past end snaps to last.
    //
    // Matches the established raw-DSD seek semantics at DsdByteSource.kt
    // seekToBase: lower bound via coerceAtLeast(0) (done above on the byte
    // axis); upper bound by implicit truncation when robustSkip lands short
    // of the requested offset, returning the actually-reached position.
    // This native engine does the same in frame-index space.
    //
    // A seek past the last legal frame boundary snaps to the last frame
    // rather than failing: callers derive a byte offset from
    // durationMs and can land slightly past it
    // (e.g., a UI seek bar dragged to the absolute end).
    int64_t resolved_frame = target_frame;
    int64_t resolved_aligned = aligned_per_ch;
    const int64_t last_frame =
        static_cast<int64_t>(frame_offsets_.size()) - 1;
    if (resolved_frame > last_frame) {
        resolved_frame = last_frame;
        resolved_aligned =
            resolved_frame * static_cast<int64_t>(frame_length_);
    }

    // Reset decoder state per spec §10.7.2.3.1 (filter ring buffers, P-tables,
    // arith decoder all re-init at frame boundary — FrameDecoder.Decode does
    // this implicitly per call since it parses the per-frame header fresh).
    // Position walk cursor directly to the indexed frame offset.
    next_dstf_offset_ = frame_offsets_[static_cast<size_t>(resolved_frame)];
    frames_consumed_ = static_cast<uint64_t>(resolved_frame);
    ch_buf_filled_ = 0;
    ch_buf_pos_    = 0;
    emitted_per_channel_ = resolved_aligned;

    return resolved_aligned;
}

// Unused virtual stub for sibling-file API symmetry (none yet needed); kept
// here so the C++ surface mirrors WavpackFileEngine line-for-line.

} // namespace voxmachina::dsd::dst
