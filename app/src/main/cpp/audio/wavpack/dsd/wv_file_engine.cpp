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

// Owns one file descriptor, parses WavPack blocks sequentially, locates
// ID_DSD_BLOCK sub-blocks, drives WvDsdDecoder, and emits raw DSD bytes in
// DSF BLOCK_PER_CHANNEL layout (4096 bytes per channel per emission cycle).
//
// FD ownership contract:
//   OpenFd() takes ownership of the FD unconditionally on entry. On any
//   failure path before returning kOk, the FD is closed and fd_ is set to -1.
//   Callers MUST NOT close the FD themselves after calling OpenFd().
//
// No vendored source. Clean-room from WavPack 5 File Format Spec §1–§7.

#include "wv_file_engine.h"

#include <algorithm>  // std::upper_bound
#include <limits>     // std::numeric_limits
#include <utility>    // std::make_pair

#include <unistd.h>     // close(), lseek()
#include <cerrno>
#include <cstring>

namespace voxmachina::wavpack::dsd {

// Maximum block body we will heap-allocate per block (256 MB guard).
constexpr std::size_t kMaxBlockBodyBytes = 256u * 1024u * 1024u;

// ── Helpers ───────────────────────────────────────────────────────────────

namespace {

// pread() wrapper that retries on EINTR.
ssize_t ReadFull(int fd, void* buf, std::size_t count, off_t offset) noexcept {
    auto* p = static_cast<uint8_t*>(buf);
    std::size_t done = 0;
    while (done < count) {
        const ssize_t n = ::pread(fd, p + done, count - done,
                                  static_cast<off_t>(offset + static_cast<off_t>(done)));
        if (n > 0) { done += static_cast<std::size_t>(n); continue; }
        if (n == 0) break;        // EOF
        if (errno == EINTR) continue;
        return -1;                // real error
    }
    return static_cast<ssize_t>(done);
}

int ExtractChannels(uint32_t flags) noexcept {
    return (flags & kFlagMono) ? 1 : 2;
}

// MONO_DATA — a block whose
// PAYLOAD is one channel's worth of DSD data, regardless of the block's
// declared OUTPUT channel count. Two bits set it: kFlagMono (payload AND
// output both mono — ExtractChannels above already returns 1) and
// kFlagFalseStereo (payload mono, output STAYS stereo — the encoder sets
// this per block whenever that block's L and R channel data are
// byte-identical; MONO stays clear). Payload shape and output shape must
// never be conflated: this function answers the payload question only.
// Cross-referenced against libwavpack unpack_dsd.c (BSD-3-Clause, read-only;
// no source vendored) — its own `MONO_DATA` macro is exactly
// `(MONO_FLAG | FALSE_STEREO)`, and decode_fast/decode_high there branch
// their internal channel count on `flags & MONO_DATA`, confirming this is
// the format's own concept, not an invention of this decode path.
bool IsMonoPayload(uint32_t flags) noexcept {
    return (flags & (kFlagMono | kFlagFalseStereo)) != 0;
}

// DSD bit rate = pcmRateHz × 8 × (1 << dsd_rate_shift). The shift comes from byte 0
// of ID_DSD_BLOCK; SACD-rip DSD64 with SRATE=12 (88200) + shift=2 yields 2,822,400 Hz.
// Without the shift this returns DSD bit rate /(1<<shift) — DSD-rate misclassification.
//
// Shift bound: libwavpack unpack_dsd.c rejects shift > 31 as kInvalidMode; the Kotlin
// probe clamps to [0,31]. Caller MUST validate `dsd_rate_shift <= 31` BEFORE calling
// this helper — `1LL << shift` is C++ undefined behaviour for shift >= 64 and silently
// flips sign for shift == 63. The sub-block walker enforces the bound at the byte-0
// read site.
int64_t ComputeDsdBitRate(uint32_t pcm_rate_hz, uint8_t dsd_rate_shift) noexcept {
    return static_cast<int64_t>(pcm_rate_hz) * 8 * (static_cast<int64_t>(1) << dsd_rate_shift);
}

constexpr uint8_t kMaxDsdRateShift = 31;

// Portable bit-count — no
// compiler-builtin dependency, since this translation unit is shared between
// the NDK (Clang) and the host gtest build (may be GCC under WSL).
int PopCount32(uint32_t v) noexcept {
    int n = 0;
    while (v) { v &= (v - 1); ++n; }
    return n;
}

// Canonical order is derived from the file's own mask — never from positional
// assumption. Validating mask POPCOUNT against the channel count alone is not
// enough: it never checks WHICH bits are set, so a spec-legal mask with the
// right popcount but the wrong speakers (e.g. a 6-channel mask of
// FLC|FRC|BC|SL|SR|TC, popcount 6, none of them a canonical 5.1 position)
// would pass unexamined and play in raw bitstream order.
//
// Canonical masks below are the standard speaker-mask bit values (FL=0x1,
// FR=0x2, FC=0x4, LFE=0x8, BL=0x10, BR=0x20 — the same values this
// engine's own ID_CHANNEL_INFO comment already cites for the "06 3f"
// 5.1 case) for exactly the channel counts this Engine admits: 1 (mono),
// 2 (stereo — never reaches this function; ResolveMultichannelLayoutRefusal
// is gated on group_slot_ > 2), 3 (3.0) and 6 (5.1) — matching
// kMaxOutputChannels = 6 (no new downmix layouts beyond 3.0/5.1; the ceiling
// stays 6). Any other channel count reaching this
// lookup names a layout this Engine has no defined canonical form for and
// is refused, not guessed at.
uint32_t CanonicalSpeakerMaskForChannelCount(int channel_count) noexcept {
    switch (channel_count) {
        case 1: return 0x4u;   // FC
        case 2: return 0x3u;   // FL | FR
        case 3: return 0x7u;   // FL | FR | FC
        case 6: return 0x3Fu;  // FL | FR | FC | LFE | BL | BR
        default: return 0u;    // no canonical layout defined at this count
    }
}

} // namespace

// ── Destructor ────────────────────────────────────────────────────────────

WavpackFileEngine::~WavpackFileEngine() {
    Close();
}

// ── Close ─────────────────────────────────────────────────────────────────

void WavpackFileEngine::Close() noexcept {
    if (fd_ >= 0) {
        ::close(fd_);
        fd_ = -1;
    }
    decoder_initialised_ = false;
    ch_buf_filled_ = 0;
    ch_buf_pos_    = 0;
    channels_ = 0;
    dsd_bit_rate_hz_ = 0;
    total_samples_per_channel_ = 0;
    audio_consumed_per_channel_ = 0;
    first_physical_block_seen_ = false;
    // Reset group-assembly state — a new OpenFd starts fresh.
    group_open_             = false;
    group_valid_            = true;
    group_block_index_      = 0;
    group_block_samples_    = 0;
    group_slot_             = 0;
    group_channel_override_ = 0;
    group_channel_info_seen_       = false;
    group_channel_info_malformed_  = false;
    group_channel_info_mask_       = 0;
    group_channel_info_mask_bytes_ = 0;
    group_new_config_seen_         = false;
    group_new_config_unrecognized_ = false;
    group_identities_seen_         = false;
    group_identities_count_        = 0;
    group_identities_invalid_      = false;
    group_identities_unknown_      = false;
    // Release the block-index cache back to the OS — a new OpenFd may not
    // need the same capacity, and SACD-rip caches can reach a few MB.
    std::vector<std::pair<int64_t, int64_t>>().swap(block_index_table_);
    // A fresh session must not carry forward a
    // diagnostic latched by a now-closed handle's stream.
    pending_read_error_ = EngineError::kOk;
}

// ── ProcessBlock_WithHeader ───────────────────────────────────────────────

EngineError WavpackFileEngine::ProcessBlock_WithHeader(
        const BlockHeader& hdr,
        const uint8_t* body, uint32_t body_len) noexcept {

    // A block carrying no audio (block_samples == 0) — e.g. a leading metadata-only
    // block holding embedded cover art or a RIFF wrapper header — is never
    // format- or GROUP-authoritative. Skip it BEFORE any flag is examined,
    // including the group-membership flags read below: a stray zero-sample
    // block appearing mid-group must never be mistaken for (or corrupt)
    // group state, exactly as a leading metadata-only block must never be
    // mistaken for the file's first audio block. Applies unconditionally —
    // the group-flag reads below have no meaningful subject on a block with no
    // PCM/DSD payload regardless of where in the stream it appears.
    if (hdr.block_samples == 0) {
        return EngineError::kOk;
    }

    // Validate DSD flag. First-PHYSICAL-BLOCK-of-the-file sets state;
    // subsequent blocks must match (mid-stream DSD flag inversion =
    // malformed). Gated on first_physical_block_seen_, NOT
    // channels_ == 0 — channels_ stays 0 until the
    // file's first GROUP fully closes, which for a multichannel
    // file is several physical blocks after this one; first_physical_block_seen_
    // marks "the very first physical block has been seen" independent of
    // group completion. Guaranteed hdr.block_samples > 0 here, per the
    // zero-sample guard immediately above.
    const bool is_dsd = (hdr.flags & kFlagDsd) != 0;
    const bool first_block = !first_physical_block_seen_;
    if (first_block) {
        if (!is_dsd) {
            last_error_ = "wvdsd: first block missing DSD flag — not a DSD file";
            return EngineError::kNotDsd;
        }
        first_physical_block_seen_ = true;
    } else {
        if (!is_dsd) {
            last_error_ = "wvdsd: mid-stream DSD flag disappeared (malformed WavPack)";
            return EngineError::kBlockParseFailed;
        }
    }

    // Capture audio-extent bound + resolve provisional DSD rate — FIRST
    // PHYSICAL BLOCK ONLY. Keyed to the
    // file's first physical block, which for a multichannel file is the
    // first group's first (INITIAL) member, exactly the block the spec's
    // §1 "first block" language means.
    if (first_block) {
        // Lazy-capture guard. Without it, a seek into a later block could overwrite the
        // OpenFd-captured true extent with the landed block's stale or sentinel
        // total_samples value — destroying the audio-extent bound and re-opening the
        // trailing-tag / E07 failure class after every seek.
        //
        // Entry to this branch is gated on first_physical_block_seen_, not on channels_,
        // and SeekTo does not reset channels_; the guard is load-bearing.
        //
        // total_samples is adopted ONLY under the
        // spec's own precondition: this must be the file's block_index == 0
        // block. A cut or pipe-created file whose first surviving block has a
        // nonzero block_index carries a total_samples value with no defined
        // meaning at that point in the stream and MUST NOT be adopted as the
        // file's duration — doing so would fabricate a duration for such files.
        //
        // Sentinel reject: streaming WavPack writers set the LOW 32 bits of
        // total_samples all-1 (spec §2.0) for unknown duration. Masking here
        // keeps the sentinel test a 32-bit test —
        // it must never become a 40-bit comparison (a nonzero high byte does not
        // invalidate the sentinel). Treat sentinel as "no bound" by leaving
        // total_samples_per_channel_ at 0; the legacy magic-mismatch-as-corruption
        // signal still applies in that case.
        constexpr uint64_t kTotalSamplesSentinelLo32 = 0xFFFFFFFFULL;
        const bool is_unknown_length =
            (hdr.total_samples & kTotalSamplesSentinelLo32) == kTotalSamplesSentinelLo32;
        if (total_samples_per_channel_ == 0 && hdr.block_index == 0 && !is_unknown_length) {
            total_samples_per_channel_ = static_cast<int64_t>(hdr.total_samples);
        }
        // Decode SRATE field; 0 = sentinel (SRATE==15), resolved below via sub-block.
        // Provisional rate uses shift=0; the sub-block walker below applies the actual
        // dsd_rate_shift (from ID_DSD_BLOCK byte 0) to recover the true DSD bit rate.
        // Rate resolution is gated to first-block-only — see the `if (first_block)`
        // block at the bottom of this function.
        const uint32_t srate = DecodeSrateField(hdr.flags);
        if (srate != 0) {
            dsd_bit_rate_hz_ = ComputeDsdBitRate(srate, 0);
        }
    }

    // ── Group membership ────────────
    // DETECTOR: read fresh from THIS block's own flags every call — never
    // inferred from position, count, or block_index equality (the
    // cross-member equality check below is a CORRUPTION GUARD, a distinct
    // concern from membership detection itself).
    const bool is_initial = (hdr.flags & kFlagInitialBlock) != 0;
    const bool is_final   = (hdr.flags & kFlagFinalBlock) != 0;

    if (is_initial) {
        // An INITIAL arriving while a PRIOR group is still open
        // means that prior group never saw its FINAL — truncated or
        // malformed. Refuse it whole: abandon it and open the new group.
        // No explicit mute-fill is needed here — the prior group's members
        // already decoded into ch_buf_ across earlier ProcessBlock_WithHeader
        // calls, but ch_buf_filled_ is raised ONLY in the `is_final` branch
        // below, which the prior group never reached. None of its partial
        // data was ever visible to ReadEmissionCycle; it is silently
        // overwritten as the new group's members decode.
        if (group_open_) {
            last_error_ = "wvdsd: group truncated — INITIAL arrived before prior FINAL";
        }
        group_open_              = true;
        group_valid_             = true;
        group_block_index_       = hdr.block_index;
        group_block_samples_     = hdr.block_samples;
        group_slot_              = 0;
        group_channel_override_  = 0;
        // Fresh group, fresh layout state — a new INITIAL
        // starts naming its speakers from scratch, exactly like every other
        // group-scope field reset here.
        group_channel_info_seen_       = false;
        group_channel_info_malformed_  = false;
        group_channel_info_mask_       = 0;
        group_channel_info_mask_bytes_ = 0;
        group_new_config_seen_         = false;
        group_new_config_unrecognized_ = false;
        group_identities_seen_         = false;
        group_identities_count_        = 0;
        group_identities_invalid_      = false;
        group_identities_unknown_      = false;
    } else {
        // Middle/final member. Must belong to an already-open group and
        // share its block_index/block_samples — the spec's own group frame
        // definition (members replicate, never partition, block_index).
        // A block that doesn't match is corrupt or foreign data, not a
        // legitimate group continuation — refuse it (no slot to place it
        // at); the group it claimed to belong to is unaffected.
        if (!group_open_ ||
            hdr.block_index   != group_block_index_ ||
            hdr.block_samples != group_block_samples_) {
            // This is a genuine group-integrity
            // refusal, not the "nothing to see here" shape of the
            // zero-sample metadata-block skip at the top of this function.
            // Returning kOk here would let it fall through ReadNextBlock into
            // ReadEmissionCycle's ordinary no-new-data branch, where the
            // JNI boundary only reads last_error_ on a negative result
            // (wvdsd_native_bridge.cpp's nativeReadEmissionCycle_impl) — so
            // this diagnostic would never be observable from Kotlin. The
            // currently-open group (if any) is untouched; only this
            // unmatched physical block is refused. Does not affect
            // OpenFd's leading-block loop: a genuine error return there
            // aborts OpenFd with this diagnostic rather than mistaking the
            // refusal for more leading metadata.
            last_error_ = "wvdsd: group member without a matching open group — block refused";
            return EngineError::kGroupInconsistent;
        }
    }

    // This member's own declared channel width (1 or 2 — a group member is
    // always block-scope, never more; the FILE's total is the SUM
    // across members, never any one member's own count).
    const int member_channels = ExtractChannels(hdr.flags);

    // Slot-space bound check — protects ch_buf_[kMaxOutputChannels] from an
    // out-of-bounds write. Once tripped, EVERY remaining member of this
    // group is refused a slot (this_member_slot stays -1 below) so no write
    // beyond the array ever occurs; the group is whole-refused at its FINAL.
    if (group_valid_ && group_slot_ + member_channels > kMaxOutputChannels) {
        group_valid_ = false;
        last_error_  = "wvdsd: group channel count exceeds supported ceiling";
    }
    const int this_member_slot = group_valid_ ? group_slot_ : -1;
    group_slot_ += member_channels;

    // PAYLOAD
    // channel count is derived from THIS MEMBER's own channel width
    // (member_channels), never the file-wide channels_ — channels_
    // is a group-summed total (e.g. 6) with no relationship to any one
    // member's own (1 or 2 channel) payload shape. A 2-channel member inside
    // a 5.1 group must still be told to read a 2-channel payload, exactly as
    // a lone stereo file's one-member group always was.
    //
    // is_mono_payload is re-read from hdr.flags on every call, never
    // cached — a block that is NOT false-stereo after one that was must
    // decode with is_mono_payload == false again here, with no memory of
    // the prior block.
    const bool is_mono_payload = IsMonoPayload(hdr.flags);
    const int payload_channels = is_mono_payload ? 1 : member_channels;

    // Walk sub-blocks to find DSD data, channel overrides, sample rate, and DSD rate shift.
    struct SbState {
        bool     found_dsd       = false;
        bool     decode_ok       = true;
        uint32_t id_srate_hz     = 0;
        uint8_t  dsd_rate_shift  = 0;
        bool     dsd_shift_seen  = false;
        int      channels;
        uint32_t block_samples;
        WvDsdDecoder& decoder;
        const char*& last_error;
        // All default-initialised, so the positional
        // brace-init below does not need to change;
        // aggregate init leaves trailing members with in-class defaults
        // when the initializer list is shorter than the member list.
        bool     channel_info_seen       = false;
        bool     channel_info_malformed  = false;
        int      channel_info_count      = 0;
        uint32_t channel_info_mask       = 0;
        int      channel_info_mask_bytes = 0;
        bool     new_config_seen         = false;
        bool     new_config_unrecognized = false;
        bool     identities_seen         = false;
        int      identities_count        = 0;
        bool     identities_invalid      = false;
        bool     identities_unknown      = false;
    } sbs{false, true, 0, 0, false,
          payload_channels, hdr.block_samples, decoder_, last_error_};

    const ParseResult wr = WalkSubBlocks(body, body_len,
            [&sbs](const SubBlockView& sv) noexcept -> bool {
        if (sv.function_id == kFnSampleRate) {
            // ID_SAMPLE_RATE: 3-byte LE integer per spec §4.8.
            if (sv.data_len >= 3) {
                sbs.id_srate_hz =
                    static_cast<uint32_t>(sv.data[0])
                  | (static_cast<uint32_t>(sv.data[1]) << 8)
                  | (static_cast<uint32_t>(sv.data[2]) << 16);
            }
        } else if (sv.function_id == kFnChannelInfo) {
            // Full
            // ID_CHANNEL_INFO parse — the spec gives no byte layout for this
            // sub-block; the following is clean-room,
            // empirically measured against WavPack 5.9.0 reference-encoder
            // output. Payload LENGTH (sv.data_len — already
            // net of the ID_ODD_SIZE pad byte, per WalkSubBlocks) selects
            // short form (1-5 bytes) vs long form (6-7 bytes). Byte 0 is the
            // channel count: SHORT form stores it RAW (measured: 0x06 = 6
            // channels), LONG form stores it MINUS ONE. Remaining bytes (up
            // to 4) are the speaker mask, little-endian, ascending bit
            // order — the measured normal case (mask popcount == count,
            // e.g. "06 3f") means the group's members are already in
            // canonical order on the wire (the reference
            // encoder permutes at ENCODE time), so no reordering is applied
            // here — only validation. Captured once per group — whichever
            // member carries it.
            if (!sbs.channel_info_seen) {
                sbs.channel_info_seen = true;
                if (sv.data_len == 0 || sv.data_len > 7) {
                    // Neither form measurement confirmed — cannot interpret.
                    // Flagged here; only actually REFUSED later if this
                    // group turns out to be multichannel (the refusal gates on
                    // group_slot_ > 2 — mono/stereo need no mask at all).
                    sbs.channel_info_malformed = true;
                } else {
                    const bool long_form = sv.data_len >= 6;
                    const int raw_count = static_cast<int>(sv.data[0]);
                    sbs.channel_info_count = long_form ? raw_count + 1 : raw_count;
                    const uint32_t mask_bytes_available = sv.data_len - 1u;
                    const uint32_t mask_bytes_used =
                        mask_bytes_available > 4u ? 4u : mask_bytes_available;
                    uint32_t mask = 0;
                    for (uint32_t i = 0; i < mask_bytes_used; ++i) {
                        mask |= static_cast<uint32_t>(sv.data[1 + i]) << (8u * i);
                    }
                    sbs.channel_info_mask       = mask;
                    sbs.channel_info_mask_bytes = static_cast<int>(mask_bytes_used);
                }
            }
        } else if (sv.function_id == kFnNewConfigBlock) {
            // ID_NEW_CONFIG_BLOCK's reorder array — empty in every PCM/WAV-sourced
            // case the reference encoder produced (re-verified directly against a fresh
            // WAV --channel-order round-trip: EMPTY even on a genuinely SCRAMBLED
            // (non-canonical) encode, proving 0x2A's content has no relationship to
            // channel order for this encoder at all). No reorder array was ever
            // observed, so there is no direction to get backwards.
            //
            // Every DSD/DSF-sourced fixture measured (mc51.wv 5.1, and
            // fs_distinct.wv — a plain STEREO file where reordering is not
            // even conceivable) carries this sub-block non-empty, and always
            // with the SAME exact 2-byte payload: 04 50. No PCM file, not
            // even one deliberately encoded with a scrambled
            // --channel-order, carries it at all. That is the complete
            // measured population: 0x2A tracks DSD-ness (DSF container
            // metadata), not channel order — it is NOT a reorder array; a
            // genuine per-channel reorder array cannot encode a 6-channel
            // permutation in a fixed 2 bytes regardless of channel count.
            //
            // The rule is EXACT-MATCH: accept only what has
            // been measured benign — data_len == 0 (no field at all, the
            // PCM/WAV-sourced case) or data_len == 2 with data == {0x04,
            // 0x50} (the DSD/DSF-sourced case, measured on every DSD fixture
            // including a stereo one where reordering is impossible). ANY
            // other non-empty payload — any other length, or 2 bytes that
            // are not exactly 04 50 — is refused with its own named reason,
            // regardless of length. A length gate ("refuse only when data_len >= this
            // group's channel count") would silently pass a genuine-but-compact
            // reorder array shorter than the channel count (nibble-packed,
            // delta-coded, etc.) — the "never inferred, never silently passed
            // through" rule forbids that.
            if (!sbs.new_config_seen) {
                sbs.new_config_seen = true;
                sbs.new_config_unrecognized =
                    !(sv.data_len == 0 ||
                      (sv.data_len == 2 && sv.data[0] == 0x04u && sv.data[1] == 0x50u));
            }
        } else if (sv.function_id == kFnChannelIdentities) {
            // ID_CHANNEL_IDENTITIES — one byte per
            // channel, payload order. 0x00 is spec-invalid, 0xFF is
            // "unknown" — both surface as a later refusal rather than a
            // guess (standing surface-never-guess rule), as does a byte
            // count that disagrees with the channel count.
            if (!sbs.identities_seen) {
                sbs.identities_seen  = true;
                sbs.identities_count = static_cast<int>(sv.data_len);
                for (uint32_t i = 0; i < sv.data_len; ++i) {
                    const uint8_t id = sv.data[i];
                    if (id == 0x00u) sbs.identities_invalid = true;
                    if (id == 0xFFu) sbs.identities_unknown = true;
                }
            }
        } else if (sv.function_id == kFnDsdBlock) {
            sbs.found_dsd = true;
            // Capture byte 0 (dsd_rate_shift) BEFORE handing the sub-block to the
            // decoder. Required to recover the DSD bit rate when SRATE encoding
            // uses a sub-DSD rate plus a multiplier shift (SACD-rip convention).
            //
            // Shift-bound enforcement: libwavpack unpack_dsd.c rejects shift > 31 as
            // kInvalidMode; ComputeDsdBitRate would invoke UB for shift >= 64 and silent
            // sign-flip for shift == 63. Kotlin probe enforces the same
            // bound; native must too, since the engine is reachable independent of probe
            // (e.g., hostile/corrupt files reaching the bridge without re-probe).
            if (sv.data_len >= 1) {
                const uint8_t raw_shift = sv.data[0];
                if (raw_shift > kMaxDsdRateShift) {
                    sbs.last_error = "wvdsd: dsd_rate_shift exceeds lawful [0,31] range";
                    sbs.decode_ok  = false;
                    return false;  // stop walk
                }
                sbs.dsd_rate_shift = raw_shift;
                sbs.dsd_shift_seen = true;
            }
            const DecodeResult dr = sbs.decoder.InitFromIdDsdBlock(
                sv.data, sv.data_len, sbs.channels, sbs.block_samples);
            if (dr != DecodeResult::kOk) {
                sbs.last_error = "wvdsd: InitFromIdDsdBlock failed";
                sbs.decode_ok  = false;
                return false;  // stop walk
            }
        }
        return true;
    });

    if (wr != ParseResult::kOk) {
        last_error_ = "wvdsd: sub-block walk error";
        return EngineError::kSubBlockParseFailed;
    }
    if (!sbs.decode_ok) {
        return EngineError::kDecodeFailed;
    }

    // Cross-check: stash this member's ID_CHANNEL_INFO declared total
    // (if any) at GROUP scope — the sub-block need not appear on every
    // member; whichever member carries it, capture it once per group. Not
    // applied as an override — Σ ExtractChannels across
    // the group's members remains the authoritative channel count; this is
    // checked for agreement at the group's FINAL, below.
    //
    // Also captures the mask and the ID_NEW_CONFIG_BLOCK /
    // ID_CHANNEL_IDENTITIES presence, at the same "first member to carry it
    // wins" granularity — group_channel_override_ sources from the
    // short/long-form parse (sbs.channel_info_count), so the
    // disagreement check below gets that count.
    if (sbs.channel_info_seen && !group_channel_info_seen_) {
        group_channel_info_seen_       = true;
        group_channel_info_malformed_  = sbs.channel_info_malformed;
        if (sbs.channel_info_count > 0 && sbs.channel_info_count <= kMaxOutputChannels) {
            group_channel_override_ = sbs.channel_info_count;
        }
        group_channel_info_mask_       = sbs.channel_info_mask;
        group_channel_info_mask_bytes_ = sbs.channel_info_mask_bytes;
    }
    if (sbs.new_config_seen && !group_new_config_seen_) {
        group_new_config_seen_         = true;
        group_new_config_unrecognized_ = sbs.new_config_unrecognized;
    }
    if (sbs.identities_seen && !group_identities_seen_) {
        group_identities_seen_    = true;
        group_identities_count_   = sbs.identities_count;
        group_identities_invalid_ = sbs.identities_invalid;
        group_identities_unknown_ = sbs.identities_unknown;
    }

    // Resolve DSD bit rate — FIRST BLOCK ONLY. Every DSD
    // block carries ID_DSD_BLOCK with byte 0 = dsd_rate_shift; without this gate
    // the else-if branch below would re-multiply `dsd_bit_rate_hz_` by `(1 << shift)`
    // on every block past block 1, inflating the cached rate geometrically and
    // corrupting `DsdBitRateHz()` (public getter) and the SeekTo invariant
    // ("channels_ and dsd_bit_rate_hz_ cannot change per spec").
    //
    // Two cases (first block only):
    //   - SRATE != 15: pcmRateHz came from the SAMPLE_RATES table at header parse time
    //     (dsd_bit_rate_hz_ was provisionally set to srate*8 with shift=0).
    //   - SRATE == 15: pcmRateHz from ID_SAMPLE_RATE sub-block (sbs.id_srate_hz).
    // In both cases, multiply by (1 << dsd_rate_shift) to get the actual DSD bit rate.
    if (first_block) {
        const uint8_t resolved_shift = sbs.dsd_shift_seen ? sbs.dsd_rate_shift : 0;
        if (sbs.id_srate_hz != 0) {
            dsd_bit_rate_hz_ = ComputeDsdBitRate(sbs.id_srate_hz, resolved_shift);
        } else if (sbs.dsd_shift_seen && dsd_bit_rate_hz_ > 0) {
            // Apply shift to the provisional bit-rate set at header parse.
            dsd_bit_rate_hz_ = dsd_bit_rate_hz_ * (static_cast<int64_t>(1) << resolved_shift);
        }
    }

    if (!sbs.found_dsd) {
        // Block carries no DSD sub-block (e.g. wrapper/multichannel header
        // blocks). Not an error — skip silently.
        return EngineError::kOk;
    }

    decoder_initialised_ = true;

    // Decode this MEMBER's samples into its own slot(s) of the N-channel
    // ring buffer. is_mono_payload (computed above from THIS block's own flags)
    // tells RefillRingFromCurrentBlock whether the decode it is about to run
    // wrote one channel's worth of data (mono OR false-stereo) that must be
    // duplicated into the member's SECOND OWN slot (this_member_slot + 1) to
    // honour its declared OUTPUT shape — never a hardcoded slot 1, and never
    // confused with member_channels, which is THIS member's own declared
    // width, not the file-wide (group-summed) channels_.
    //
    // this_member_slot < 0 means the slot-space bound check above already
    // refused this member (group_valid_ is false) — skip the decode/write
    // entirely rather than risk any out-of-bounds ch_buf_ access; the whole
    // group is refused at its FINAL below regardless.
    if (this_member_slot >= 0) {
        if (!RefillRingFromCurrentBlock(is_mono_payload, this_member_slot, member_channels)) {
            return EngineError::kDecodeFailed;
        }
    }

    if (is_final) {
        // Cross-check: the flag-derived sum (group_slot_) is
        // authoritative; an ID_CHANNEL_INFO declaration that disagrees marks
        // the group inconsistent rather than silently overriding the sum.
        if (group_valid_ && group_channel_override_ > 0 &&
            group_channel_override_ != group_slot_) {
            group_valid_ = false;
            last_error_  = "wvdsd: group channel count disagrees with ID_CHANNEL_INFO";
        }

        if (channels_ == 0) {
            // This file's FIRST group to close establishes the authoritative
            // channel count (Σ ExtractChannels over the group's
            // members — never member count). An invalid or out-of-range
            // first group leaves the file unplayable — refuse outright,
            // as the "unsupported channel count" hard refusal (the leading-block
            // loop must not silently spin on a file whose very first group can never resolve).
            if (!group_valid_ || group_slot_ < 1 || group_slot_ > kMaxOutputChannels) {
                last_error_ = "wvdsd: unsupported channel count";
                group_open_ = false;
                return EngineError::kUnsupportedChannels;
            }

            // Channel
            // COUNT alone is not a speaker LAYOUT: refuse what cannot be
            // named rather than mapping a multichannel file's channels by
            // positional assumption. Mono/stereo (<=2ch) need no mask — the
            // measured normal case is that real
            // 1-2ch files never carry ID_CHANNEL_INFO at all. Resolved
            // exactly once, here, at the phase channels_ is first
            // established — never re-derived per group or per seek landing (the file's
            // channel layout is fixed for the whole file).
            if (group_slot_ > 2) {
                const char* layout_refusal = ResolveMultichannelLayoutRefusal();
                if (layout_refusal != nullptr) {
                    last_error_ = layout_refusal;
                    group_open_ = false;
                    return EngineError::kUnsupportedChannels;
                }
            }

            channels_      = group_slot_;
            ch_buf_filled_ = group_block_samples_;
            ch_buf_pos_    = 0;
        } else if (group_valid_ && group_slot_ == channels_) {
            // Every subsequent group must reproduce the file-fixed channel
            // count exactly (spec §2.0: channel layout is fixed for the
            // whole file).
            ch_buf_filled_ = group_block_samples_;
            ch_buf_pos_    = 0;
        } else {
            // Incomplete/inconsistent group past the file's first —
            // REFUSE it whole. Leaving ch_buf_filled_ unset means none of
            // this group's (possibly partial or mis-shaped) decode ever
            // reaches ReadEmissionCycle; the time window it covered is
            // silently dropped rather than emitted wrong.
            // audio_consumed_per_channel_ still advances via ReadNextBlock's
            // ordinary per-member epilogue (unconditional, runs
            // once per PHYSICAL block regardless of group outcome), so
            // playback resumes cleanly at the next group.
            //
            // This refusal must not fall through
            // to the common `return EngineError::kOk;` below, which is
            // exactly the silent-fallback shape (worse — inaudibly so:
            // a missing block is not even mute-fill). Return the dedicated
            // error directly, setting group_open_ = false here since the
            // shared assignment below is skipped by this early return.
            //
            // ReadNextBlock's watermark-advance epilogue only runs on a kOk
            // return, so a non-kOk return here would otherwise SILENTLY
            // regress the "unconditional, once per physical block" promise
            // this comment makes above. Advance it directly using this
            // group's own shared (cross-member-validated at is_initial /
            // middle-final entry, above) block_index/block_samples, so a
            // refused mid-file group that happens to be the file's LAST
            // group still reaches clean EOF via the audio-extent bound
            // rather than walking into trailing-metadata bytes and
            // misreporting them as a parse failure.
            last_error_ = "wvdsd: group inconsistent at close — refused whole";
            group_open_ = false;
            {
                const int64_t block_end =
                    static_cast<int64_t>(group_block_index_) +
                    static_cast<int64_t>(group_block_samples_);
                if (block_end > audio_consumed_per_channel_) {
                    audio_consumed_per_channel_ = block_end;
                }
            }
            return EngineError::kGroupInconsistent;
        }

        group_open_ = false;
    }

    return EngineError::kOk;
}

// ── ResolveMultichannelLayoutRefusal ─────────────────────────────────────
//
// Every branch below names
// a distinct reason this multichannel group's speaker layout cannot be
// established — never a positional guess. Order matters only in that the
// first-failing reason wins; a file could in principle trip more than one.
//
// No permutation is ever performed here — see wv_file_engine.h's doc
// comment: the reference encoder permutes to canonical
// order at ENCODE time, so a group whose layout validates (mask present and
// an EXACT match to this channel count's canonical speaker set — see the
// canonical-speaker-set comment below — no uninterpretable reorder array or identity
// problem) is ALREADY in canonical order on the wire; nothing
// above the JNI boundary learns that WavPack declares an order,
// because this function only ever says yes-or-no, never reshuffles slots.
const char* WavpackFileEngine::ResolveMultichannelLayoutRefusal() const noexcept {
    // All eleven returns below are written
    // for an audiophile LISTENER, not a developer: no WavPack sub-block
    // identifiers (ID_CHANNEL_INFO etc.), no hex literals, no C++
    // identifiers, no "wvdsd:" log-tag prefix — these strings cross the JNI
    // boundary into EngineError.detail, which is documented
    // (EngineError.kt:45) as user-visible on expand. Register modelled on
    // HereticalSessionFactory.kt's RejectionReason.displayMessage sibling
    // copy ("This WavPack-DSD file ..."). Every string remains TRUE for
    // exactly the branch that returns it and makes
    // no promise of a remedy or policy escape. Any detail useful only to a
    // developer belongs in a log line, not here; the
    // sub-block identifiers remain available in the surrounding code
    // comments for a developer reading the source.
    if (!group_channel_info_seen_) {
        // The "06" — worse, absent-entirely — case: a multichannel group
        // with no ID_CHANNEL_INFO sub-block at all anywhere in its members.
        return "This WavPack-DSD file does not declare a speaker layout, so the Engine cannot name its channels.";
    }
    if (group_channel_info_malformed_) {
        return "This WavPack-DSD file's speaker layout declaration is malformed and cannot be read.";
    }
    if (group_channel_info_mask_bytes_ == 0) {
        // The measured "06" count-only case: a channel count with zero mask
        // bytes following it.
        return "This WavPack-DSD file declares a channel count but no speaker positions, so the Engine cannot name its channels.";
    }
    // The mask must BE the canonical speaker set for this channel count (never
    // mere popcount agreement), and the message branches on which direction the
    // mismatch actually runs. Comparing POPCOUNT alone would (a) let a
    // full-popcount but non-canonical mask through unexamined (a spec-legal
    // 6-channel mask of FLC|FRC|BC|SL|SR|TC = 0x1FC0, popcount 6, none of them a
    // canonical 5.1 speaker, would play in raw bitstream order) and (b) produce a
    // refusal message that could be factually wrong (mask 0x3F, popcount 6, against
    // a declared/summed channel count of 3 has MORE bits than the count, which a
    // single "!=" branch would call "fewer"). Per charter.B2 ("reasons named" — the
    // refusal string crosses the JNI boundary into EngineError.detail and must be
    // true for every input that reaches it).
    const uint32_t canonical_mask = CanonicalSpeakerMaskForChannelCount(group_slot_);
    if (canonical_mask == 0u) {
        // group_slot_ is a channel count this Engine has no canonical
        // layout for at all (anything other than 1/2/3/6) — cannot be
        // named regardless of what the mask says.
        return "This WavPack-DSD file's channel count has no canonical speaker layout the Engine can name.";
    }
    const int mask_popcount = PopCount32(group_channel_info_mask_);
    if (mask_popcount < group_slot_) {
        // The measured "06 03" partial-mask case: mask names fewer speakers
        // than the group's flag-derived channel count.
        return "This WavPack-DSD file names fewer speakers than its declared channel count, so the Engine cannot complete its layout.";
    }
    if (mask_popcount > group_slot_) {
        // The mirror case: mask names MORE speakers than
        // the channel count (e.g. popcount 6 against a declared count of 3).
        return "This WavPack-DSD file names more speakers than its declared channel count, so the Engine cannot resolve its layout.";
    }
    if (group_channel_info_mask_ != canonical_mask) {
        // Right popcount, wrong speakers — a full-popcount
        // non-canonical mask. Names speakers this Engine
        // cannot place (no defined 3.0/5.1 position for them), refused
        // rather than mapped by positional assumption.
        return "This WavPack-DSD file names a speaker arrangement the Engine has no defined position for.";
    }
    if (group_new_config_seen_ && group_new_config_unrecognized_) {
        // Exact-match rule (see the kFnNewConfigBlock walker comment
        // above): the only payload shapes measured benign are empty, or
        // exactly the 2-byte 04 50 DSF-container marker. Anything else is
        // refused regardless of its length.
        return "This WavPack-DSD file carries channel configuration data the Engine does not recognize, so it will not guess at the layout.";
    }
    if (group_identities_seen_) {
        if (group_identities_invalid_) {
            return "This WavPack-DSD file declares an invalid channel identity, so the Engine cannot name its speakers.";
        }
        if (group_identities_unknown_) {
            return "This WavPack-DSD file declares a channel identity the Engine does not recognize.";
        }
        if (group_identities_count_ != group_slot_) {
            return "This WavPack-DSD file's channel identity count disagrees with its declared channel count.";
        }
    }
    return nullptr;
}

EngineError WavpackFileEngine::ProcessBlock() noexcept {
    // Not used directly; all dispatch goes through ReadNextBlock which calls
    // ProcessBlock_WithHeader. This satisfies the header declaration.
    return EngineError::kOk;
}

// ── ReadNextBlock ─────────────────────────────────────────────────────────

EngineError WavpackFileEngine::ReadNextBlock() noexcept {
    // Audio-extent bound check (spec-driven EOF, fires BEFORE any read).
    // Once cumulative processed block coverage reaches the first block's
    // total_samples field, any further bytes belong to trailing metadata
    // (APEv2 tags, ID3v1, padding) and MUST NOT be interpreted as WavPack
    // blocks — magic-check would map APE bytes to kBlockParseFailed and
    // surface as E07 on the very last cycle of every WavPack file in the
    // wild. Mirrors DSF/DFF data-chunk-extent discipline.
    //
    // `!group_open_` guard: group members REPLICATE
    // block_index/block_samples (they do not partition it), so every
    // member of a group computes the SAME block_end. For the file's FINAL
    // group, that shared block_end necessarily equals total_samples — so
    // the watermark reaches its ceiling after the group's very FIRST
    // member, while its remaining members (real WavPack block bytes, not
    // trailing metadata) are still waiting to be read. Without this guard,
    // every multichannel file's last group would have its centre/LFE/
    // surround members refused here before ever being read — the file's
    // audio-extent bound firing INSIDE the group it is meant to bound, not
    // after it. While a group is open (INITIAL seen, FINAL not yet), this
    // check is deferred; it resumes on the very next call once the group
    // closes (group_open_ is reset in ProcessBlock_WithHeader's `is_final`
    // branch, which runs synchronously within the SAME ReadNextBlock call
    // that processes a group's last member — so for an ordinary one-member
    // group, group_open_ is already false again by the time this check next
    // runs, exactly as for a stereo file).
    if (!group_open_ && total_samples_per_channel_ > 0 &&
        audio_consumed_per_channel_ >= total_samples_per_channel_) {
        return EngineError::kEofUnexpected;
    }

    // Read 32-byte block header via pread at current file_position_.
    uint8_t hdr_buf[kBlockHeaderSize];
    const ssize_t n = ReadFull(fd_, hdr_buf, kBlockHeaderSize,
                               static_cast<off_t>(file_position_));
    if (n == 0) {
        return EngineError::kEofUnexpected;  // clean EOF
    }
    if (n < 0 || static_cast<std::size_t>(n) < kBlockHeaderSize) {
        last_error_ = "wvdsd: block header read failed or truncated";
        return EngineError::kReadFailed;
    }

    BlockHeader hdr{};
    const ParseResult pr = ParseBlockHeader(hdr_buf, kBlockHeaderSize, hdr);
    if (pr != ParseResult::kOk) {
        // Version-range and hybrid+DSD are refusals from ParseBlockHeader itself — give each a
        // distinct diagnostic (truth-bearing) rather than folding
        // them into the generic "header parse failed" message.
        switch (pr) {
            case ParseResult::kMagicMismatch:
                last_error_ = "wvdsd: block magic mismatch";
                break;
            case ParseResult::kVersionUnsupported:
                last_error_ = "wvdsd: block version outside lawful [0x402,0x410] range";
                break;
            case ParseResult::kUnsupportedFlags:
                last_error_ = "wvdsd: block flags carry an unsupported combination (hybrid+DSD)";
                break;
            default:
                last_error_ = "wvdsd: block header parse failed";
                break;
        }
        return EngineError::kBlockParseFailed;
    }

    // body_len = ck_size − 24 (spec §1: ck_size is total block size minus 8,
    // and the 32-byte header minus the first 8 bytes = 24 bytes counts against
    // ck_size, leaving ck_size − 24 bytes of sub-block payload).
    const uint32_t body_len = hdr.ck_size - 24u;
    if (body_len > kMaxBlockBodyBytes) {
        last_error_ = "wvdsd: block body exceeds safety limit";
        return EngineError::kBlockParseFailed;
    }

    // Grow scratch buffer lazily.
    if (block_buf_.size() < static_cast<std::size_t>(body_len)) {
        block_buf_.resize(body_len);
    }

    if (body_len > 0) {
        const ssize_t bn = ReadFull(fd_, block_buf_.data(), body_len,
                                    static_cast<off_t>(file_position_ + kBlockHeaderSize));
        if (bn < 0 || static_cast<uint32_t>(bn) < body_len) {
            last_error_ = "wvdsd: block body read failed or truncated";
            return EngineError::kReadFailed;
        }
    }

    // Capture this block's header file-position BEFORE advancing the cursor —
    // used to push into the block_index_table_ for SeekTo acceleration.
    const int64_t this_block_file_pos = file_position_;

    // Advance the logical read cursor past this block.
    file_position_ += static_cast<int64_t>(kBlockHeaderSize) + body_len;

    const EngineError process_err = ProcessBlock_WithHeader(
            hdr,
            body_len ? block_buf_.data() : nullptr,
            body_len);

    // Update the audio-extent watermark on successful processing. Used by the
    // next ReadNextBlock entry (and by SeekTo's scan loop) to short-circuit
    // reads that would otherwise touch trailing-metadata bytes.
    if (process_err == EngineError::kOk) {
        const int64_t block_end =
            static_cast<int64_t>(hdr.block_index) +
            static_cast<int64_t>(hdr.block_samples);
        if (block_end > audio_consumed_per_channel_) {
            audio_consumed_per_channel_ = block_end;
        }
        // Populate the block-index → file-position cache. Steady-state playback fills the table
        // monotonically; subsequent SeekTo calls binary-search instead of
        // walking from data_offset_.
        RecordBlock(static_cast<int64_t>(hdr.block_index), this_block_file_pos);
    }

    return process_err;
}

// ── LookupNearestBlockFilePos ─────────────────────────────────────────────
//
// Binary search for the largest cached entry whose block_index <= target.
// Returns the cached file_position, or -1 if no usable entry exists (cache
// empty, or target is before the first cached block).

int64_t WavpackFileEngine::LookupNearestBlockFilePos(
        int64_t target_block_index) const noexcept {
    if (block_index_table_.empty()) return -1;
    // upper_bound finds the first entry with block_index > target. We want
    // the largest entry with block_index <= target, so step back by one.
    // Comparator uses pair-less which is lexicographic by .first then .second;
    // using INT64_MAX as the second field guarantees the upper bound steps
    // past any entry whose .first equals target.
    const auto sentinel = std::make_pair(target_block_index,
                                         std::numeric_limits<int64_t>::max());
    auto it = std::upper_bound(block_index_table_.begin(),
                               block_index_table_.end(), sentinel);
    if (it == block_index_table_.begin()) return -1;
    --it;
    return it->second;
}

// ── RefillRingFromCurrentBlock ────────────────────────────────────────────
//
// On decode failure, fill the per-channel buffers with
// 0x55 for the full block_samples duration and return true (kOk at the engine
// level). This matches the libwavpack precedent: "emit 0x55 for the duration of the corrupt block,
// advance to the next block, playback continues". The decoder's crash-loud
// contract (returning non-kOk) is preserved; the engine softens at block
// boundary so a corrupt block does not abort the whole file.
// A diagnostic is stored via last_error_ for truth-bearing.
//
// Decodes ONE GROUP MEMBER into its own `slot_offset`/`slot_offset+1` within
// the file's N-channel ch_buf_, not hardcoded slots 0/1. Does NOT raise
// ch_buf_filled_/ch_buf_pos_ — that happens exactly once, at the group's
// FINAL member, in ProcessBlock_WithHeader (no partial-group
// emission). For a plain stereo/mono file (a one-member group), slot_offset
// is always 0 and member_channels is always the file's whole channels_ —
// this reduces to the plain stereo/mono behaviour exactly.

bool WavpackFileEngine::RefillRingFromCurrentBlock(bool mono_payload,
                                                    int slot_offset,
                                                    int member_channels) noexcept {
    const uint32_t bs = decoder_.BlockSamples();
    if (bs == 0) return true;

    // Grow per-channel buffers lazily to the largest block_samples seen.
    if (ch_buf_[slot_offset].size() < bs) {
        ch_buf_[slot_offset].resize(bs);
    }
    if (member_channels > 1 && ch_buf_[slot_offset + 1].size() < bs) {
        ch_buf_[slot_offset + 1].resize(bs);
    }
    ch_buf_capacity_ = bs;

    uint8_t* out0 = ch_buf_[slot_offset].data();
    // The decoder invocation shape (out1 present or null) follows
    // `mono_payload` — THIS block's MONO_DATA detector — never
    // `member_channels` alone. `mono_payload` is true for a genuine mono
    // member (member_channels == 1 already, so this is a no-op change) AND
    // for a FALSE_STEREO member (member_channels == 2, but the payload this
    // block carries holds only one channel's worth of DSD data — decoding
    // it as if out1 were a second live channel would be wrong).
    uint8_t* out1 = (member_channels > 1 && !mono_payload)
                        ? ch_buf_[slot_offset + 1].data()
                        : nullptr;

    const DecodeResult dr = decoder_.DecodeBlock(out0, out1);
    if (dr != DecodeResult::kOk) {
        // Mute-block fallback: fill with 0x55 and continue (libwavpack precedent).
        // This is a logged-but-non-fatal event.
        last_error_ = "wvdsd: corrupt block muted (0x55 fill) — range-coder or decode failure";
        std::memset(ch_buf_[slot_offset].data(), 0x55, bs);
        if (member_channels > 1) std::memset(ch_buf_[slot_offset + 1].data(), 0x55, bs);
    } else if (member_channels > 1 && mono_payload) {
        // FALSE_STEREO:
        // duplicate into THIS MEMBER's OWN second slot (slot_offset + 1),
        // not a hardcoded ch_buf_[1] — a FALSE_STEREO member inside a larger
        // group must duplicate within its own two output slots, never a
        // fixed global position. The decoder wrote exactly one channel's
        // worth of DSD bytes into out0 (out1 was null above); the member's
        // declared OUTPUT is nonetheless stereo (kFlagMono is clear on a
        // FALSE_STEREO block — only the payload collapsed, per the encoder
        // having found this block's L and R byte-identical). Matches the
        // reference decoder's own post-decode duplication (libwavpack
        // unpack_dsd.c unpack_dsd_samples, FALSE_STEREO branch: BSD-3-Clause,
        // read-only cross-reference, no source vendored).
        std::memcpy(ch_buf_[slot_offset + 1].data(), out0, bs);
    }

    return true;
}

// ── OpenFd ────────────────────────────────────────────────────────────────

EngineError WavpackFileEngine::OpenFd(int fd, int64_t data_offset) noexcept {
    // Take FD ownership unconditionally on entry.
    // Any early-return failure path must call Close() (which calls ::close(fd_)).
    fd_ = fd;
    data_offset_ = data_offset;
    file_position_ = data_offset;

    if (fd_ < 0) {
        last_error_ = "wvdsd_open: fd invalid on entry";
        // fd_ is already -1 equivalent; Close() won't double-close.
        fd_ = -1;
        return EngineError::kFdInvalid;
    }

    // Parse blocks to determine channels and DSD rate. The authoritative first block
    // is the first with block_samples > 0 — a leading metadata-only block
    // (block_samples == 0, e.g. embedded cover art or a RIFF wrapper header) returns
    // kOk from ProcessBlock_WithHeader without resolving channels_. Loop past any
    // number of such leading blocks until one resolves channels_, a real error
    // occurs, or the file runs out — bounded so a hostile stream of endless
    // zero-sample blocks cannot spin OpenFd forever.
    //
    // This loop ALSO carries a multichannel file's first GROUP to completion —
    // channels_ stays 0 (unresolved) across the group's non-FINAL members (each
    // returns kOk without establishing it), so the loop keeps calling
    // ReadNextBlock() until the group's FINAL member closes it. A 5.1 group is 4
    // members, far under the 256-block ceiling below; the counter still protects
    // against a hostile stream that never resolves.
    constexpr int kMaxLeadingMetadataBlocks = 256;
    int leading_metadata_blocks = 0;
    EngineError err;
    for (;;) {
        err = ReadNextBlock();
        if (err == EngineError::kEofUnexpected) {
            last_error_ = "wvdsd_open: file is empty or contains no WavPack blocks";
            Close();
            return EngineError::kReadFailed;
        }
        if (err != EngineError::kOk) {
            Close();
            return err;
        }
        if (channels_ > 0) break;  // authoritative (audio-bearing) block found
        if (++leading_metadata_blocks >= kMaxLeadingMetadataBlocks) {
            last_error_ = "wvdsd_open: too many leading metadata-only blocks without audio";
            Close();
            return EngineError::kNotDsd;
        }
    }

    // After the authoritative block, channels_ and dsd_bit_rate_hz_ should be set.
    if (channels_ < 1) {
        last_error_ = "wvdsd_open: channels not resolved from first block";
        Close();
        return EngineError::kNotDsd;
    }
    if (dsd_bit_rate_hz_ <= 0) {
        last_error_ = "wvdsd_open: DSD bit rate not resolved from first block";
        Close();
        return EngineError::kNotDsd;
    }

    // Ring buffer is pre-loaded from the first block. ReadEmissionCycle will
    // drain it naturally.
    return EngineError::kOk;
}

// ── ReadEmissionCycle ─────────────────────────────────────────────────────
//
// Emits the next BLOCK_PER_CHANNEL cycle. Output layout (N-channel):
//   out[0 .. kEmitBlockBytes-1]                     = ch0 bytes
//   out[kEmitBlockBytes .. 2*kEmitBlockBytes-1]      = ch1 bytes
//   ...
//   out[(channels_-1)*kEmitBlockBytes .. channels_*kEmitBlockBytes-1] = last channel
// `out` MUST be at least `kEmitBlockBytes * channels_` bytes.
//
// Returns bytes-per-channel emitted (positive), or negative EngineError.

int32_t WavpackFileEngine::ReadEmissionCycle(uint8_t* out) noexcept {
    if (fd_ < 0) return -static_cast<int32_t>(EngineError::kFdInvalid);
    if (channels_ == 0) return -static_cast<int32_t>(EngineError::kNotDsd);

    // A prior call latched a mid-cycle error
    // here after already returning its own partial-but-positive cycle (see
    // the `pending_read_error_` assignment below) — surface it now, before
    // reading anything further. `last_error_` still holds the diagnostic
    // string set when the error originally occurred (ProcessBlock_WithHeader
    // et al. do not clear it on success), so `nativeReadEmissionCycle_impl`
    // reading `LastError()` on this negative result gets the true cause, not
    // a stale or generic string.
    if (pending_read_error_ != EngineError::kOk) {
        const EngineError err = pending_read_error_;
        pending_read_error_ = EngineError::kOk;
        return -static_cast<int32_t>(err);
    }

    std::size_t emitted = 0;

    // Guard against a hostile stream that delivers only
    // zero-block_samples blocks. Without this counter, ReadEmissionCycle would
    // spin forever because ch_buf_filled_ stays 0 after each ReadNextBlock.
    // After kMaxConsecutiveZeroBlocks consecutive zero-sample blocks, abort
    // with kEofUnexpected and a diagnostic (truth-bearing).
    constexpr int kMaxConsecutiveZeroBlocks = 8;
    int consecutive_zero_blocks = 0;

    while (emitted < static_cast<std::size_t>(kEmitBlockBytes)) {
        // Drain the ring buffer first.
        const std::size_t avail = ch_buf_filled_ - ch_buf_pos_;
        if (avail > 0) {
            const std::size_t want = static_cast<std::size_t>(kEmitBlockBytes) - emitted;
            const std::size_t take = std::min(avail, want);
            for (int ch = 0; ch < channels_; ++ch) {
                std::memcpy(out + static_cast<std::size_t>(ch) * kEmitBlockBytes + emitted,
                            ch_buf_[ch].data() + ch_buf_pos_, take);
            }
            ch_buf_pos_ += take;
            emitted     += take;
            consecutive_zero_blocks = 0;  // reset on actual data progress
            continue;
        }

        // Ring buffer empty — fetch and decode the next block.
        const EngineError err = ReadNextBlock();
        if (err == EngineError::kEofUnexpected) {
            // Clean EOF.
            break;
        }
        if (err != EngineError::kOk) {
            // Error mid-stream.
            if (emitted == 0) {
                return -static_cast<int32_t>(err);
            }
            // This call still returns the
            // positive partial cycle (already-emitted bytes are not
            // discarded), but the error must not simply vanish — latch it so
            // the NEXT call surfaces it immediately, before the caller can
            // mistake this partial cycle for an ordinary short read. Without
            // this, `err` was reachable only via `last_error_` on a negative
            // result, and this call's result is positive.
            pending_read_error_ = err;
            break;  // return partial cycle rather than discarding already-emitted bytes
        }
        // If ReadNextBlock produced no DSD sub-block (or a zero-sample block),
        // ch_buf_pos_ == ch_buf_filled_ (no new data available) and the loop will
        // call ReadNextBlock again. Count consecutive no-data fetches to guard
        // against an infinite spin on a stream of all-empty/zero-sample blocks.
        if (ch_buf_filled_ == ch_buf_pos_) {
            ++consecutive_zero_blocks;
            if (consecutive_zero_blocks >= kMaxConsecutiveZeroBlocks) {
                last_error_ = "wvdsd: stream has only zero-sample blocks — aborting";
                if (emitted == 0) {
                    return -static_cast<int32_t>(EngineError::kEofUnexpected);
                }
                break;
            }
        }
    }

    return static_cast<int32_t>(emitted);
}

// ── SeekTo ────────────────────────────────────────────────────────────────
//
// Locates the WavPack block enclosing the target per-channel DSD byte offset
// and lands on the intra-block skip point.
//
// Two-phase: (1) consult the lazy block-index cache (block_index_table_)
// populated organically during playback and prior seeks — binary-search for
// the largest cached entry whose block_index <= target; jump file_position_
// directly there if found. (2) Linear walk forward from that position to
// find the precise enclosing block (cache entry may be at OR before the
// enclosing block; the walk validates via block_end > target).
//
// Cache miss (empty table, target before first cached entry) falls back to
// the original data_offset_ scan — correctness-preserving when no prior
// playback or seek has populated the cache.
//
// Returns the actual landed per-channel byte offset (snapped to a block
// boundary or the intra-block skip position).

int64_t WavpackFileEngine::SeekTo(int64_t dsd_byte_offset_per_channel) noexcept {
    if (fd_ < 0) return -static_cast<int64_t>(EngineError::kFdInvalid);

    // Clamp target into the audio extent. WavPack 5 spec §1 total_samples is
    // authoritative for the per-channel DSD-byte count. A caller seek past the
    // end of audio (UI dragging the scrubber to track-end while audio bytes
    // remain in some buffer) must land at the last block, not in trailing
    // APEv2 / ID3v1 / padding bytes. total_samples_per_channel_ == 0 means
    // "first block not yet processed or streaming WavPack" — no bound applies.
    if (total_samples_per_channel_ > 0 &&
        dsd_byte_offset_per_channel >= total_samples_per_channel_) {
        dsd_byte_offset_per_channel = total_samples_per_channel_ - 1;
        if (dsd_byte_offset_per_channel < 0) dsd_byte_offset_per_channel = 0;
    }

    // Reset all state; re-read either from the beginning OR from a cached
    // nearest-block file position (mirrors DST engine's lazy frame-index pattern, adapted for WavPack's
    // variable-size blocks via {block_index, file_position} binary search).
    // Cache misses (empty table, target before first cached entry) fall back
    // to the data_offset_ scan, preserving correctness when the cache is
    // empty (e.g., a seek before any playback or any prior seek).
    const int64_t cache_hit_file_pos =
        LookupNearestBlockFilePos(dsd_byte_offset_per_channel);
    file_position_ = (cache_hit_file_pos >= 0) ? cache_hit_file_pos
                                                : data_offset_;
    ch_buf_filled_ = 0;
    ch_buf_pos_    = 0;
    decoder_initialised_ = false;
    // channels_ and dsd_bit_rate_hz_ are NOT reset here — deliberately. Spec §2.0
    // fixes channel count and layout for the whole file; there is nothing to
    // re-derive after OpenFd captured it once. SeekTo's landing call to
    // ReadNextBlock() below processes exactly ONE physical block — the landing
    // group's INITIAL member — which does not close the group (is_final is
    // false for every member but the group's own last), so nothing re-derives
    // channel identity from a landing. Simply retaining the value:
    //   - avoids a false window where Channels()/ReadEmissionCycle would
    //     observe channels_ == 0 between SeekTo returning and the next read;
    //   - is correct even when SeekTo's own ReadNextBlock call lands on a
    //     group's INITIAL member without closing it, on the file's LAST
    //     group, or past EOF.
    //
    // Group-state reset (deliberate — see wv_file_engine.h's
    // group_open_ comment): a seek must not inherit a stale still-open group
    // from the pre-seek playback position. A landing's own INITIAL member
    // would self-heal group_open_ regardless (the `is_initial` branch
    // reinitialises unconditionally), but leaving group_open_ == true here
    // would make that self-heal log a false "group truncated" diagnostic —
    // truth-bearing diagnosis is better served by not asserting a
    // corruption that a seek, not a truncation, produced.
    group_open_             = false;
    group_valid_            = true;
    group_block_index_      = 0;
    group_block_samples_    = 0;
    group_slot_             = 0;
    group_channel_override_ = 0;
    // Reset for the same defensive-symmetry reason as every
    // other group-scope field above — NOT load-bearing, since channels_ is
    // never 0 after a successful OpenFd and ResolveMultichannelLayoutRefusal
    // is only ever consulted from the channels_ == 0 branch, which a seek's
    // landing call never re-enters.
    group_channel_info_seen_       = false;
    group_channel_info_malformed_  = false;
    group_channel_info_mask_       = 0;
    group_channel_info_mask_bytes_ = 0;
    group_new_config_seen_         = false;
    group_new_config_unrecognized_ = false;
    group_identities_seen_         = false;
    group_identities_count_        = 0;
    group_identities_invalid_      = false;
    group_identities_unknown_      = false;
    // A latched mid-cycle error was scoped to the
    // pre-seek read position — carrying it forward across a seek would
    // misattribute a diagnostic about the old position to the new one on the
    // next ReadEmissionCycle call.
    pending_read_error_ = EngineError::kOk;
    // Reset audio-extent watermark — the landed block's ProcessBlock_WithHeader
    // re-establishes it. Without this reset, a back-seek (late → early) would
    // EOF immediately on the next ReadEmissionCycle because the watermark
    // would still be at file-end from prior playback. total_samples_per_channel_
    // is preserved (file invariant per spec) so the clamp above still applies.
    // A multichannel landing's group members REPLICATE block_index/
    // block_samples, so every member computes the identical block_end;
    // the watermark-advance in ReadNextBlock's epilogue
    // (`if (block_end > audio_consumed_per_channel_)`) is naturally idempotent
    // across a group's members — no double-count, no under-count.
    audio_consumed_per_channel_ = 0;

    int64_t landed_offset = 0;

    while (true) {
        // Peek at just the 32-byte header to read block_index and block_samples.
        uint8_t hdr_buf[kBlockHeaderSize];
        const ssize_t n = ReadFull(fd_, hdr_buf, kBlockHeaderSize,
                                   static_cast<off_t>(file_position_));
        if (n <= 0) {
            // EOF — we're past the end. Land at the last known position.
            // channels_/dsd_bit_rate_hz_ need no restore — they were
            // never reset above.
            break;
        }
        if (static_cast<std::size_t>(n) < kBlockHeaderSize) {
            last_error_ = "wvdsd_seek: header read truncated";
            return -static_cast<int64_t>(EngineError::kReadFailed);
        }

        BlockHeader hdr{};
        const ParseResult seek_pr = ParseBlockHeader(hdr_buf, kBlockHeaderSize, hdr);
        if (seek_pr != ParseResult::kOk) {
            // Mirror ReadNextBlock's distinct
            // diagnostics for the version-range and hybrid+DSD refusals so a
            // seek scan that walks onto a refused block reports why, not just
            // "parse failed."
            switch (seek_pr) {
                case ParseResult::kVersionUnsupported:
                    last_error_ = "wvdsd_seek: block version outside lawful [0x402,0x410] range during scan";
                    break;
                case ParseResult::kUnsupportedFlags:
                    last_error_ = "wvdsd_seek: block flags carry an unsupported combination (hybrid+DSD) during scan";
                    break;
                default:
                    last_error_ = "wvdsd_seek: block header parse failed during scan";
                    break;
            }
            return -static_cast<int64_t>(EngineError::kBlockParseFailed);
        }

        // Populate the block-index → file-position cache for every header the
        // seek scan parses, even on the skip path. Accelerates subsequent seeks
        // that target a different block in the same file (the typical
        // UI-scrubber-drag user pattern). Monotonic dedup via RecordBlock.
        RecordBlock(static_cast<int64_t>(hdr.block_index), file_position_);

        // Audio-extent bound during seek scan (mirrors ReadNextBlock check).
        // If we walked past the audio extent without finding the enclosing
        // block, the target was past total. Land at the last block by EOF
        // semantics — channels_/dsd_bit_rate_hz_ are already correct.
        if (total_samples_per_channel_ > 0 &&
            static_cast<int64_t>(hdr.block_index) >= total_samples_per_channel_) {
            // channels_/dsd_bit_rate_hz_ need no restore — they were
            // never reset above.
            landed_offset     = total_samples_per_channel_;
            break;
        }

        const int64_t block_start = static_cast<int64_t>(hdr.block_index);
        const int64_t block_end   = block_start + static_cast<int64_t>(hdr.block_samples);

        if (block_end > dsd_byte_offset_per_channel || hdr.block_samples == 0) {
            // Target falls inside this block (or this is the last block with 0 samples).
            const EngineError err = ReadNextBlock();
            if (err != EngineError::kOk && err != EngineError::kEofUnexpected) {
                return -static_cast<int64_t>(err);
            }
            // Land cursor at the intra-block skip point.
            const int64_t skip = dsd_byte_offset_per_channel - block_start;
            if (skip > 0 && static_cast<int64_t>(ch_buf_filled_) > skip) {
                ch_buf_pos_ = static_cast<std::size_t>(skip);
                landed_offset = dsd_byte_offset_per_channel;
            } else {
                landed_offset = block_start;
            }
            break;
        }

        // Skip this block without decoding. Mirror ReadNextBlock's body-size
        // safety guard: a hostile
        // ck_size = 0xFFFFFFFF in any non-target block would wrap file_position_
        // forward by ~4 GB on the skip path, causing subsequent pread calls to
        // land past EOF and the seek to silently miss the enclosing block.
        // ReadNextBlock's equivalent check at the corresponding site rejects the
        // same value with kBlockParseFailed; the seek scan must not be a lenient
        // shadow of the same parser.
        const uint32_t body_len = hdr.ck_size - 24u;
        if (body_len > kMaxBlockBodyBytes) {
            last_error_ = "wvdsd_seek: block body exceeds safety limit during scan";
            return -static_cast<int64_t>(EngineError::kBlockParseFailed);
        }
        file_position_ += static_cast<int64_t>(kBlockHeaderSize) + body_len;
    }

    // No restore needed here — channels_/dsd_bit_rate_hz_ were never
    // reset at SeekTo entry, so every path above (landing, past-extent,
    // EOF) leaves them exactly as OpenFd (or a prior group close) established.

    return landed_offset;
}

} // namespace voxmachina::wavpack::dsd
