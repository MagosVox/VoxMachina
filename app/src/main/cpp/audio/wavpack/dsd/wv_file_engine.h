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

// File-level engine bridging WavPack blocks to the
// DSD pipeline. Owns the FD, parses blocks sequentially, decodes their
// ID_DSD_BLOCK sub-blocks, and emits raw DSD bytes in DSF BLOCK_PER_CHANNEL
// layout (4096 bytes per channel per emission cycle).
//
// Lifetime: owned by the JNI bridge across a play session. Opaque handle.

#pragma once

#include <cstdint>
#include <cstddef>
#include <memory>
#include <utility>
#include <vector>

#include "wv_dsd_decoder.h"
#include "../wv_block.h"

namespace voxmachina::wavpack::dsd {

constexpr int kEmitBlockBytes = 4096;  // BLOCK_PER_CHANNEL, matches DSF contract

// N-channel output ceiling.
// Deliberately a separate constant from wv_dsd_decoder.h's kMaxChannels (= 2,
// correct at BLOCK/MEMBER decode scope; WvDsdDecoder is not touched for this). This bounds the
// FILE's total emitted channel count, which is the group-summed total across up to four
// group members (e.g. a 5.1 group is four members shaped 2+1+1+2; member count is never
// channel count). No downmix layouts beyond 3.0/5.1; the ceiling stays 6.
constexpr int kMaxOutputChannels = 6;

enum class EngineError : int32_t {
    kOk                   = 0,
    kFdInvalid            = 1,
    kReadFailed           = 2,
    kSeekFailed           = 3,
    kBlockParseFailed     = 4,
    kSubBlockParseFailed  = 5,
    kDecodeFailed         = 6,
    kEofUnexpected        = 7,
    kNotDsd               = 8,
    kUnsupportedChannels  = 9,
    // Distinct from every code
    // above: a group-INTEGRITY refusal, not a block-parse or decode failure.
    // Fires when a physical block that should belong to a WavPack "group"
    // fails the group's own consistency contract — either a
    // mid/final member arrives with no matching open INITIAL (or one whose
    // block_index/block_samples disagree with it), or a mid-file group (past
    // the file's first, established one) closes with group_valid_ == false
    // or group_slot_ != channels_. Returning kOk for either would let
    // the refusal's diagnostic (stashed in last_error_) go
    // unread at the JNI boundary — nativeReadEmissionCycle_impl only calls
    // SetLastError when result < 0 — so a mid-file group refusal would silently
    // drop ~kEmitBlockBytes worth of per-channel audio with zero
    // observable diagnostic from Kotlin. See ProcessBlock_WithHeader's two
    // sites that return this value. Deliberately NOT reused for the
    // legitimate "zero-sample metadata block, call again" path (top of
    // ProcessBlock_WithHeader), which is not a group-integrity concern and
    // MUST keep returning kOk.
    kGroupInconsistent    = 10,
};

// Per-session decoder context for one WavPack-DSD file. Holds the FD and
// buffers the file-level read state.
//
// **Threading contract.** Single-threaded by construction.
// No mutex; no `thread_local` state. ReadEmissionCycle, SeekTo, and Close must be
// serialized externally by the caller. The JNI bridge `WavpackDsdNativeBridge` enforces
// this via `HandleRegistry<T>::Acquire` (per-handle mutex). Concurrent SeekTo +
// ReadEmissionCycle without that serialization would race on the ring buffer cursor
// (ch_buf_pos_/ch_buf_filled_) and on the group-assembly fields, which SeekTo resets.
//
// SeekTo never resets channels_ or dsd_bit_rate_hz_, so nativeChannels() is stable
// across every seek path. The cursor and group-field races above are still real.
class WavpackFileEngine {
public:
    WavpackFileEngine() = default;
    ~WavpackFileEngine();
    WavpackFileEngine(const WavpackFileEngine&) = delete;
    WavpackFileEngine& operator=(const WavpackFileEngine&) = delete;

    // Take ownership of `fd` and prepare for first block at byte `data_offset`
    // (typically 0 — entire .wv file is the data). On any failure, the FD is
    // closed before returning a non-kOk result (FD-ownership
    // contract).
    EngineError OpenFd(int fd, int64_t data_offset) noexcept;

    // Channel count + DSD bit rate (Hz) parsed from the leading block. Valid
    // after OpenFd returns kOk.
    //
    // Channel identity is CAPTURED
    // ONCE from the file's first audio-bearing block/group and RETAINED for
    // the life of the open session — spec §2.0 fixes channel count and
    // layout for the whole file, so re-deriving it per SeekTo landing would
    // be spec-wrong as well as lossy (a landing on a non-INITIAL-establishing
    // point of a multichannel file cannot re-derive it from one block alone).
    // SeekTo does not reset channels_/dsd_bit_rate_hz_; only Close() does.
    int Channels()   const noexcept { return channels_; }
    int64_t DsdBitRateHz() const noexcept { return dsd_bit_rate_hz_; }

    // Read the next emission cycle worth of bytes. Output layout:
    //   [ch0 × kEmitBlockBytes][ch1 × kEmitBlockBytes]
    // `out` MUST be at least `kEmitBlockBytes * channels_` bytes.
    // Returns the actual bytes-per-channel emitted (kEmitBlockBytes on a full
    // cycle, < that or 0 at EOF). Negative values map to EngineError codes.
    int32_t ReadEmissionCycle(uint8_t* out) noexcept;

    // Seek to the WavPack block enclosing the given DSD per-channel byte
    // offset. Snaps to a block boundary. Returns the actual landed offset, or
    // a negative EngineError on failure.
    //
    // No seek ever lands mid-group.
    // A seek always lands on a group's INITIAL member — see RecordBlock's
    // doc comment below for why the cache guarantees this, and note the
    // linear scan guarantees it independently (physical file order: the
    // INITIAL member is always the first physical block of its group, so a
    // forward scan for "the first block whose span covers the target" can
    // never land past it). channels_/dsd_bit_rate_hz_ are NOT reset here
    // but group-assembly state IS reset here (deliberately — see
    // wv_file_engine.cpp's SeekTo, "group state reset" section — so a
    // landing never inherits a stale still-open group from the pre-seek
    // playback position and misreports a truncation that never happened).
    int64_t SeekTo(int64_t dsd_byte_offset_per_channel) noexcept;

    // Close the FD and release decoder state. Idempotent.
    void Close() noexcept;

    const char* LastError() const noexcept { return last_error_; }

private:
    EngineError ReadNextBlock() noexcept;
    // ProcessBlock() stub for header compliance; real dispatch goes through
    // ProcessBlock_WithHeader which receives the already-parsed BlockHeader.
    EngineError ProcessBlock() noexcept;
    EngineError ProcessBlock_WithHeader(const BlockHeader& hdr,
                                        const uint8_t* body,
                                        uint32_t body_len) noexcept;
    // `mono_payload` is the MONO_DATA detector for THIS block only —
    // (hdr.flags & (kFlagMono | kFlagFalseStereo)) != 0, computed fresh in
    // ProcessBlock_WithHeader and passed down, never cached across calls
    // (re-read every block, never latched). True for both a genuine
    // mono file (kFlagMono) and a FALSE_STEREO block on a stereo file — in
    // both cases the decoder was handed a payload channel count of 1 and
    // wrote into out0 alone; this function's job is only to decide whether
    // to ALSO duplicate that mono decode into the member's second slot so
    // the declared (stereo) OUTPUT shape is honoured.
    //
    // `slot_offset` / `member_channels`: a FALSE_STEREO (or ordinary) member writes
    // into ITS OWN channel slots within the file's N-channel ch_buf_, not
    // hardcoded slots 0/1: `slot_offset` is this member's first output slot
    // (assigned by ProcessBlock_WithHeader's group-slot bookkeeping) and
    // `member_channels` is THIS MEMBER's own declared width (1 or 2 — never
    // the file-wide, group-summed `channels_` (that is accounted for at the
    // `payload_channels` computation call site, not here — this function
    // only needs member_channels to know whether to touch a second slot).
    bool RefillRingFromCurrentBlock(bool mono_payload, int slot_offset,
                                    int member_channels) noexcept;

    // Returns a named
    // refusal reason when THIS group's speaker layout — captured into the
    // group_channel_info_*/group_new_config_*/group_identities_* fields
    // below as its members were walked — cannot be established, or nullptr
    // when it can. Called ONLY when group_slot_ > 2 (mono/stereo need no
    // mask: the measured normal case is that real 1-2ch files never carry
    // ID_CHANNEL_INFO at all) and ONLY at the phase channels_ is first
    // established (channels_ == 0, in ProcessBlock_WithHeader's `is_final`
    // branch) — the layout is a file-wide property (spec §2.0), resolved
    // once, never re-derived per group or per seek landing, as for the file-wide channel identity.
    const char* ResolveMultichannelLayoutRefusal() const noexcept;

    int fd_ = -1;
    int64_t data_offset_ = 0;
    int64_t file_position_ = 0;       // current absolute file offset for next read
    int channels_ = 0;
    int64_t dsd_bit_rate_hz_ = 0;
    // Total DSD bytes per channel as declared by the WavPack 5
    // format-authoritative block's header — the 40-bit total_samples field
    // (spec §1: byte 11 high bits + bytes 12-15 low 32 bits; see wv_block.h).
    // Used as a hard upper bound for read and seek operations — bytes past
    // this offset belong to trailing metadata (APEv2 tags, ID3v1, padding)
    // and MUST NOT be interpreted as WavPack blocks. Mirrors the DSF/DFF
    // data-chunk-extent discipline.
    // 0 = not yet captured (pre-first-block) or unknown (streaming WavPack,
    // detected via the low-32-bits-all-set sentinel — see ParseBlockHeader).
    // Captured once in ProcessBlock_WithHeader's first_block branch, and only
    // when that block's block_index == 0 (spec §1 precondition):
    // a cut or pipe-created file's first surviving block may
    // carry a nonzero block_index and a stale/meaningless total_samples that
    // must NOT be adopted as the file's duration. Persists across SeekTo
    // (file invariant per spec).
    int64_t total_samples_per_channel_ = 0;
    // Running watermark of DSD bytes per channel consumed via successful
    // block processing — `max(block_index + block_samples)` over all blocks
    // processed since OpenFd / Close. When this reaches total_samples,
    // the audio extent is fully consumed and any further ReadNextBlock /
    // SeekTo scan returns clean EOF before touching trailing-metadata bytes.
    int64_t audio_consumed_per_channel_ = 0;

    // True once the file's first audio-bearing physical block
    // (block_samples > 0, any group member) has been processed. Gates the
    // DSD-flag-required / total_samples-adoption / provisional-srate logic
    // in ProcessBlock_WithHeader, DECOUPLED from `channels_ == 0`: `channels_` stays 0 until the
    // file's FIRST GROUP fully closes — for a multichannel file
    // that is several physical blocks after this one — so a distinct flag is
    // needed to mark "the very first physical block has been seen" without
    // waiting for group completion.
    bool first_physical_block_seen_ = false;

    // ── Group assembly state ────
    // A WavPack "group" is one or more consecutive PHYSICAL blocks sharing
    // one time-window — spec §1.0's INITIAL/FINAL flag pair, empirically
    // confirmed to replicate (never partition) block_index/block_samples
    // across members — whose combined ExtractChannels() sum is the file's
    // total channel count (Σ ExtractChannels, never member count —
    // a 5.1 group is four members shaped 2+1+1+2). Membership is a DETECTOR
    // read fresh from kFlagInitialBlock/kFlagFinalBlock on EVERY block —
    // never inferred from position, count, or block_index equality, though
    // block_index/block_samples equality across members IS used below as a
    // corruption cross-check, which is a distinct concern. An
    // ordinary (non-multichannel) block carries BOTH flags together
    // — one member, one code path, not two.
    //
    // SeekTo explicitly resets every field in this block. Relying on the `is_initial`
    // branch of ProcessBlock_WithHeader to reinitialise them for the new group (a landing
    // block is always an INITIAL member) is not enough: if a seek interrupts a group that was
    // already open (group_open_ == true from pre-seek playback), the stale
    // `group_open_` makes the landing's INITIAL member log a false
    // "group truncated" diagnostic — truthful about nothing, since no
    // truncation occurred. SeekTo resets explicitly to avoid asserting a
    // corruption that never happened.
    bool     group_open_             = false; // true between a member's INITIAL and its FINAL
    bool     group_valid_            = true;  // false once THIS group is known inconsistent
    uint64_t group_block_index_      = 0;     // block_index shared by every member (captured at INITIAL)
    uint32_t group_block_samples_    = 0;     // block_samples shared by every member
    int      group_slot_             = 0;     // next output-channel slot for the next member
    int      group_channel_override_ = 0;     // ID_CHANNEL_INFO's declared total, if any member carried one (cross-check)

    // ── Speaker layout state ────
    // Captured at the SAME "first member of this group to carry the
    // sub-block wins" granularity as group_channel_override_ above — the
    // layout is one property of the whole group, not of any one member.
    // Consumed (and reset) exactly where group_channel_override_ is: reset
    // on every INITIAL (fresh group), read at FINAL close, reset again by
    // Close()/SeekTo(). See ResolveMultichannelLayoutRefusal for how these
    // combine into the refusal set.
    bool     group_channel_info_seen_       = false; // ID_CHANNEL_INFO sub-block seen this group
    bool     group_channel_info_malformed_  = false; // payload length outside the measured [1,7] range
    uint32_t group_channel_info_mask_       = 0;     // speaker mask, LE, ascending bit order
    int      group_channel_info_mask_bytes_ = 0;     // mask bytes actually present (0-4; 0 = "06" count-only case)
    bool     group_new_config_seen_         = false; // ID_NEW_CONFIG_BLOCK sub-block seen this group
    bool     group_new_config_unrecognized_ = false; // non-empty payload other than the measured-benign exact {0x04,0x50} (exact-match rule, see cpp)
    bool     group_identities_seen_         = false; // ID_CHANNEL_IDENTITIES sub-block seen this group
    int      group_identities_count_        = 0;     // byte count of that sub-block's payload
    bool     group_identities_invalid_      = false; // any byte == 0x00 (spec-invalid)
    bool     group_identities_unknown_      = false; // any byte == 0xFF (unknown — cannot be named)

    // Lazy block-index → file-position cache. Populated organically during
    // playback (ReadNextBlock pushes every successfully parsed block) and
    // during seek scans (SeekTo's skip-walk also pushes header-parsed blocks
    // it sees, even though it doesn't decode their bodies). Used by SeekTo
    // to fast-forward `file_position_` to the largest cached entry whose
    // block_index <= target, then continue the linear walk from there.
    //
    // Memory cost: 16 bytes per cached block. ~388k blocks for a 10-min
    // DSD64 stereo file → ~6 MB per handle, released on Close. Steady-state
    // playback fills the table monotonically; SeekTo never repopulates from
    // scratch.
    //
    // Without it SeekTo would walk from `data_offset_`, costing ~0.8–3.9s of
    // seek latency on 10-minute SACD rips. Mirrors DST engine's lazy frame index pattern
    // at dst_file_engine.cpp:530-575, adapted for WavPack's variable-size
    // blocks: stores {block_index, file_position} pairs and binary-searches
    // by block_index, since block size is non-uniform unlike DST frames.
    std::vector<std::pair<int64_t, int64_t>> block_index_table_;

    // Push (block_index, file_position) into the cache if it advances the
    // monotonic invariant. Idempotent against re-visits of the same block.
    //
    // This STRICT-exceeds dedup is a
    // load-bearing invariant, not an incidental detail. A group's members
    // REPLICATE (never partition) block_index/block_samples, so within
    // one group every member after the first sees `block_index <= back().first`
    // and is dropped — only the group's INITIAL member (the first-encountered,
    // by physical file order) is ever cached. Both SeekTo's cache fast-path
    // (LookupNearestBlockFilePos) and its linear scan therefore land on
    // INITIAL only, which is exactly "no seek lands mid-group."
    // This dedup rule is THE mechanism that keeps
    // seeks group-aligned. Do not change strict-exceeds to "last wins" or
    // "no dedup" without re-deriving the no-mid-group proof — WavpackFileEngine
    // .RecordBlockDedup_StrictExceeds_IsLoadBearingForI_G4_1 in
    // wvdsd_tests.cpp fails immediately if this changes.
    void RecordBlock(int64_t block_index, int64_t file_position) noexcept {
        if (block_index_table_.empty() ||
            block_index_table_.back().first < block_index) {
            block_index_table_.emplace_back(block_index, file_position);
        }
    }

    // Binary search for the largest cached entry whose block_index <= target.
    // Returns the cached file_position, or -1 if no usable entry exists.
    int64_t LookupNearestBlockFilePos(int64_t target_block_index) const noexcept;

    // Block read scratch — grows as needed.
    std::vector<uint8_t> block_buf_;

    WvDsdDecoder decoder_{};
    bool decoder_initialised_ = false;

    // Per-channel ring buffer (block_samples bytes capacity, refilled per
    // group — see ProcessBlock_WithHeader's `is_final` branch). Sized to
    // kMaxOutputChannels, NOT wv_dsd_decoder.h's kMaxChannels
    // (= 2, correct only at per-member decode scope — see kMaxOutputChannels
    // above). ch_buf_filled_/ch_buf_pos_ are raised ONCE per group, at its
    // FINAL member, never per-member — a group's members write into their
    // own slots across several ProcessBlock_WithHeader calls, but none of
    // that data is visible to ReadEmissionCycle until the whole group closes
    // successfully (no partial-group emission).
    std::vector<uint8_t> ch_buf_[kMaxOutputChannels];
    std::size_t ch_buf_capacity_ = 0;  // grows lazily to max block_samples seen
    std::size_t ch_buf_filled_   = 0;  // bytes currently held per channel
    std::size_t ch_buf_pos_      = 0;  // read cursor per channel (shared — synchronous)

    const char* last_error_ = "";

    // When
    // ReadEmissionCycle hits a genuine mid-stream error (not clean EOF) AFTER
    // already accumulating `emitted > 0` bytes this cycle, it returns the
    // POSITIVE partial cycle rather than discarding already-emitted audio —
    // but that means the error is not representable in THIS call's return
    // value (positive, not negative) and `nativeReadEmissionCycle_impl` only
    // re-reads `last_error_` when the result is negative, so the diagnostic
    // would otherwise be silently lost. `pending_read_error_` latches the
    // error here; the NEXT call to ReadEmissionCycle checks it FIRST, before
    // attempting to read any further data, and returns it immediately as a
    // negative result — surfacing the same diagnostic one call later rather
    // than dropping it, without fabricating audio and without breaking the
    // "call again" contract other callers already rely on (a partial/zero
    // return with no error is still valid and unaffected — this field is only
    // ever set on the genuine-error path, never the clean-EOF or
    // waiting-for-more-data paths). Reset on Close()/OpenFd() (fresh session)
    // and on SeekTo() (a seek moves off the position the error was latched
    // for — carrying it forward would misattribute it to the new position).
    EngineError pending_read_error_ = EngineError::kOk;
};

} // namespace voxmachina::wavpack::dsd
