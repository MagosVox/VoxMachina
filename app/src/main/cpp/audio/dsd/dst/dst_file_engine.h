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

// DST file-level engine.
//
// Bridges the DSDIFF DST container envelope to the per-frame DST decoder
// (FrameDecoder). Owns the FD, parses the FRM8/PROP/DST/FRTE envelope
// to learn N_Channels, Frame_Length, and the byte offset of the first
// DSTF sub-chunk; walks DSTF sub-chunks sequentially, invoking
// FrameDecoder::Decode on each, and emits raw DSD bytes in the
// BLOCK_PER_CHANNEL emission-cycle layout that the engine's byte-source
// layer expects (4096 bytes per channel per emission cycle).
//
// **Layout note.** FrameDecoder emits BYTE_INTERLEAVED bytes
// ([byte_nr=0 ch=0][byte_nr=0 ch=1]...). We de-interleave per-frame into
// per-channel ring buffers; the JNI bridge surfaces 4096-per-channel
// BLOCK_PER_CHANNEL cycles. This mirrors WavpackFileEngine's emission
// contract for cross-codec consistency at the byte-source layer.
//
// **Invariants this engine owns:**
//   - Round-trip byte-equivalence with the hand-traced FrameDecoder oracle.
//   - No leaked native handles on any error path. FD closed by Close().
//   - Open / decode failures surface as typed JNI errors (engine sets
//     last_error_ and returns non-kOk; JNI bridge translates).
//   - Lazy-on-first-seek frame-boundary index; SeekTo on first call
//     walks the DST body once, recording every DSTF sub-chunk offset
//     into `frame_offsets_`. Subsequent SeekTo calls O(1) index into
//     the cached vector. SeekTo snaps to frame start ≤ target, re-
//     initialises decoder state per spec §10.7.2.3.1, decodes forward
//     to the aligned position. Index invalidated only on OpenFd (new
//     handle = new index). Memory cost bounded by file frame count:
//     DSD64 3-min ≈ 13.5k frames × 8 B = 108 KB; DSD256 1-hour ≈
//     270k frames × 8 B = 2.2 MB.
//   - Per-instance decoder state. No singletons, no globals.
//   - Cancellation cooperation: `cancel_` atomic flag observed at
//     frame boundary in ReadEmissionCycle's frame-decode loop.
//   - Bounded allocation: all per-frame storage allocated at OpenFd;
//     no per-frame, no per-bit allocation.
//   - Mono routing: N_Channels==1 admitted; channel duplication is the
//     byte-source layer's responsibility (Kotlin side).
//   - Mid-stream IO failure: read() failures propagate as kReadFailed
//     via LastError().
//
// Lifetime: owned by the JNI bridge across a play session. Opaque handle.
// FD ownership: taken unconditionally by OpenFd on entry; closed on any
// failure path before return.

#pragma once

#include <atomic>
#include <cstdint>
#include <cstddef>
#include <vector>

#include "dst_frame_decoder.h"

namespace voxmachina::dsd::dst {

constexpr int kDstEmitBlockBytes = 4096;  // BLOCK_PER_CHANNEL emission cycle

enum class DstEngineError : int32_t {
    kOk                  = 0,
    kFdInvalid           = 1,
    kReadFailed          = 2,
    kSeekFailed          = 3,
    kContainerMalformed  = 4,
    kFrameDecodeFailed   = 5,
    kEofUnexpected       = 6,
    kUnsupportedChannels = 7,
    kCancelled           = 8,
    kMagicMismatch       = 9,   // FRM8/DSD form-type cross-check
    kAllocationFailed    = 10,  // typed std::bad_alloc surface
};

class DstFileEngine {
public:
    // Bounded per-channel frame size, rejected at ParseContainer
    // BEFORE any allocation. Derivation: DSD2048 (FS=90_316_800) at FR=75 →
    // 90_316_800 / 75 / 8 = 150_528 bytes/channel — largest plausible spec-conformant
    // frame at the largest admitted DSD rate. 196_608 (192 KiB) provides ~30%
    // headroom for non-spec-conformant encoders. Worst-case multichannel
    // allocation: 196_608 × kMaxChannels(8) × 2 headroom = 3 MiB total.
    static constexpr uint32_t kMaxFrameLengthBytes = 196'608;

    DstFileEngine() = default;
    ~DstFileEngine();
    DstFileEngine(const DstFileEngine&) = delete;
    DstFileEngine& operator=(const DstFileEngine&) = delete;

    // Take ownership of `fd` and prepare for first DST frame. `data_offset`
    // is the absolute byte offset where the DSDIFF container begins (typically
    // 0 — entire .dff file). On any failure the FD is closed before return.
    // `noexcept` is omitted: the post-parse allocator path may observe
    // `std::bad_alloc`, catch it, set `kAllocationFailed`, and return cleanly.
    // Header declaration and `.cpp` definition MUST stay in lockstep on the specifier.
    DstEngineError OpenFd(int fd, int64_t data_offset);

    // Container metadata; valid after OpenFd returns kOk.
    int Channels()       const noexcept { return n_channels_; }
    int64_t DsdBitRateHz() const noexcept { return sample_rate_hz_; }
    uint32_t FrameLength() const noexcept { return frame_length_; }
    uint64_t NumFrames()   const noexcept { return num_frames_; }

    // Read the next emission cycle. Output layout:
    //   [ch0 × kDstEmitBlockBytes][ch1 × kDstEmitBlockBytes] ...
    // `out` MUST be at least `kDstEmitBlockBytes * n_channels_` bytes.
    // Returns bytes-per-channel emitted (positive), 0 at EOF, or a negative
    // DstEngineError code (cast to int32_t).
    int32_t ReadEmissionCycle(uint8_t* out) noexcept;

    // Seek to the frame enclosing the given DSD per-channel byte offset.
    // Snaps to a frame boundary ≤ target. Returns the actual landed offset
    // (≥ 0), or a negative DstEngineError on failure.
    int64_t SeekTo(int64_t dsd_byte_offset_per_channel) noexcept;

    // Cooperative cancellation. Sets a flag observed by the frame
    // decode loop at frame-boundary granularity.
    void Cancel() noexcept { cancel_.store(true, std::memory_order_relaxed); }

    // Close the FD and release decoder state. Idempotent.
    void Close() noexcept;

    const char* LastError() const noexcept { return last_error_; }

private:
    // Envelope parse. Walks FRM8 → DSD → PROP (FS+CHNL+CMPR) → DST → FRTE,
    // recording the byte offset of the first DSTF sub-chunk in
    // `first_dstf_offset_`. Does not consume any DSTF body bytes.
    DstEngineError ParseContainer() noexcept;

    // Read the next DSTF sub-chunk body into `frame_buf_`. Returns kOk on
    // success, kEofUnexpected at clean EOF (no more DSTF), or another error.
    DstEngineError ReadNextDstfFrame(uint32_t& body_size_out) noexcept;

    // Decode the frame currently in `frame_buf_` into `frame_decoded_`
    // (interleaved layout from FrameDecoder), then de-interleave into the
    // per-channel ring buffers `ch_buf_[]`.
    DstEngineError DecodeAndDistribute(uint32_t body_size) noexcept;

    bool ReadAt(int64_t abs_offset, uint8_t* dst, size_t n) noexcept;
    bool SeekAbs(int64_t abs_offset) noexcept;

    // ── FD + container state ────────────────────────────────────────────
    int fd_ = -1;
    int64_t data_offset_ = 0;     // caller-supplied (typically 0)
    int64_t file_position_ = 0;   // current absolute file offset
    int n_channels_ = 0;
    int64_t sample_rate_hz_ = 0;  // DSD bit rate (FS)
    uint32_t frame_length_ = 0;   // bytes per channel per frame
    uint64_t num_frames_ = 0;
    int64_t first_dstf_offset_ = 0;  // file offset of first DSTF sub-chunk
    int64_t dst_chunk_end_ = 0;      // file offset of byte after DST body

    // Walk state inside DST top-level body.
    int64_t next_dstf_offset_ = 0;  // file offset of next DSTF header
    uint64_t frames_consumed_ = 0;

    // Lazy-on-first-seek frame-boundary index. Empty until the first
    // SeekTo call; on that call the engine walks the full DST body once,
    // pushing each DSTF sub-chunk's header offset (i.e. the byte address
    // where its 4-byte ID "DSTF" starts). Subsequent seeks O(1) index in.
    // Invalidated only on OpenFd (which clears via .clear() before reuse).
    std::vector<int64_t> frame_offsets_;

    // ── Decode state ─────────────────────────────────────────────────────
    FrameDecoder frame_decoder_{};
    std::vector<uint8_t> frame_buf_;       // compressed DSTF body, reused
    std::vector<uint8_t> frame_decoded_;   // FrameDecoder output (interleaved)

    // Per-channel ring buffers, frame_length_ bytes each.
    // Allocated once at OpenFd; per-frame distribute writes into them.
    std::vector<uint8_t> ch_buf_[kMaxChannels];
    std::size_t ch_buf_filled_ = 0;  // bytes available per channel
    std::size_t ch_buf_pos_    = 0;  // read cursor per channel

    // Emission position (per-channel byte count delivered so far).
    int64_t emitted_per_channel_ = 0;

    // Cancellation flag, atomic for cross-thread visibility.
    std::atomic<bool> cancel_{false};

    // Last error message — usually points into a static constant literal pool
    // (no heap). When a site needs to embed runtime values (e.g.,
    // the FrameDecoder sub-status collapse at DecodeAndDistribute), it formats
    // into the fixed-size `last_error_buf_` and re-points `last_error_` at it.
    // The buffer is member storage — still no heap.
    const char* last_error_ = "";
    char last_error_buf_[256] = {0};
};

} // namespace voxmachina::dsd::dst
