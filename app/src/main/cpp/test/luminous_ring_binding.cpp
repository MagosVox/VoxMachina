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

// luminous_ring_binding.cpp -- binds luminous_ring_adapter.h to the production ring (luminous_ring.h / .cpp).
//
// Translation only. Nothing here asserts or expects anything: it maps the adapter's vocabulary (format enum, normalised
// points, a per-producer frame cursor) onto TapFormat, Producer::Tap and Ring::CopySince, and decodes the copy-out the way the
// Kotlin reader does (little-endian words at the offsets luminous_ring.h publishes in copy_off:: and entry::).
#include <atomic>
#include <cmath>
#include <cstring>
#include <vector>

#include "luminous_ring.h"
#include "luminous_ring_adapter.h"

namespace lt {
namespace L = voxmachina::luminous;

namespace {

struct ProducerImpl {
    L::Producer prod{L::Ring::Global()};
    int64_t cursor = 0;
};

// Virtual time: the ring's lease reads Ring::NowNs(), which a host test may replace (Ring::SetClockForTest).
std::atomic<int64_t> g_virtualNs{1'000'000'000};
int64_t VirtualNow() { return g_virtualNs.load(std::memory_order_relaxed); }

constexpr uint32_t kReadBufEntries = 64;   // the Kotlin reader's DEFAULT_MAX_ENTRIES_PER_POLL

}  // namespace

void ResetWorld() {
    L::Ring::Global().SetClockForTest(&VirtualNow);
    L::Ring::Global().Disarm();
}

void AdvanceMs(int64_t ms) { g_virtualNs.fetch_add(ms * 1'000'000, std::memory_order_relaxed); }

double SliceSeconds() { return double(L::kSliceMicros) / 1e6; }

bool Armed() { return L::Ring::Global().Armed(); }

Producer::Producer() : impl_(new ProducerImpl()) {}
Producer::~Producer() { delete static_cast<ProducerImpl*>(impl_); }

bool Producer::Open(int sampleRate, int channels, Fmt fmt) {
    auto* p = static_cast<ProducerImpl*>(impl_);
    L::TapFormat tf;
    tf.route = L::kRouteAudioTrack;
    tf.sampleRate = (uint32_t)sampleRate;
    tf.channels = (uint8_t)channels;
    switch (fmt) {
        case Fmt::S16:            tf.kind = L::kS16;       tf.depthBits = 16; tf.msbJustified = true; break;
        case Fmt::S24_3LE:        tf.kind = L::kS24Packed; tf.depthBits = 24; tf.msbJustified = true; break;
        case Fmt::S24_IN_32_MSB:  tf.kind = L::kS32;       tf.depthBits = 24; tf.msbJustified = true; break;
        case Fmt::S24_IN_32_LSB:  tf.kind = L::kS32;       tf.depthBits = 24; tf.msbJustified = false; break;
        case Fmt::S16_IN_S24_3LE: tf.kind = L::kS24Packed; tf.depthBits = 16; tf.msbJustified = true; break;
        case Fmt::S16_IN_32:      tf.kind = L::kS32;       tf.depthBits = 16; tf.msbJustified = true; break;
        case Fmt::F32:            tf.kind = L::kF32;       tf.depthBits = 32; break;
    }
    p->cursor = 0;
    return p->prod.Open(tf);
}

void Producer::Close() { static_cast<ProducerImpl*>(impl_)->prod.Close(); }

void Producer::Feed(const void* bytes, size_t frames) {
    auto* p = static_cast<ProducerImpl*>(impl_);
    p->prod.Tap(bytes, (int32_t)frames, p->cursor);
    p->cursor += (int64_t)frames;
}

void Producer::BumpEpoch() {
    auto* p = static_cast<ProducerImpl*>(impl_);
    p->prod.BumpEpoch();
    p->cursor = 0;
}

bool Producer::Holds() const {
    auto* p = static_cast<const ProducerImpl*>(impl_);
    return L::Ring::Global().IsOwner(p->prod.token());
}

namespace {
struct ReaderImpl {
    uint64_t seq = 0;
    uint32_t lastEpoch = 0;
    std::vector<uint8_t> buf = std::vector<uint8_t>(L::kCopyHeaderBytes + kReadBufEntries * L::kEntryBytes);
};

uint32_t W32(const uint8_t* p, uint32_t off) { uint32_t v; std::memcpy(&v, p + off, 4); return v; }
float F32At(const uint8_t* p, uint32_t off) { float v; std::memcpy(&v, p + off, 4); return v; }
}  // namespace

Reader::Reader() {
    auto* r = new ReaderImpl();
    r->seq = L::Ring::Global().Head();
    r->lastEpoch = L::Ring::Global().Epoch();
    impl_ = r;
}
Reader::~Reader() { delete static_cast<ReaderImpl*>(impl_); }

ReadResult Reader::Read() {
    auto* r = static_cast<ReaderImpl*>(impl_);
    ReadResult out;
    for (;;) {
        const int32_t n = L::Ring::Global().CopySince(r->seq, r->buf.data(), r->buf.size(), VirtualNow());
        if (n < 0) break;
        const uint8_t* b = r->buf.data();
        const uint32_t flags = W32(b, L::copy_off::kFlags);
        if (flags & L::kCopyLapped) out.lost = true;
        out.epoch = W32(b, L::copy_off::kEpoch);
        uint64_t next; std::memcpy(&next, b + L::copy_off::kNextSeq, 8);
        for (int32_t i = 0; i < n; ++i) {
            const uint8_t* e = b + L::kCopyHeaderBytes + (size_t)i * L::kEntryBytes;
            Pt pt;
            const uint32_t info = W32(e, 4 * L::entry::kInfo);
            const uint8_t ef = (uint8_t)((info >> 8) & 0xFF);
            pt.epoch = W32(e, 4 * L::entry::kEpoch);
            uint64_t stamp = (uint64_t)W32(e, 4 * L::entry::kStampLo) | ((uint64_t)W32(e, 4 * L::entry::kStampHi) << 32);
            pt.stamp = (int64_t)stamp;
            pt.mn[0] = F32At(e, 4 * L::entry::kMinL);   pt.mx[0] = F32At(e, 4 * L::entry::kMaxL);
            pt.mn[1] = F32At(e, 4 * L::entry::kMinR);   pt.mx[1] = F32At(e, 4 * L::entry::kMaxR);
            pt.span = W32(e, 4 * L::entry::kSpanFrames);
            pt.sumSq[0] = F32At(e, 4 * L::entry::kSumSqL);  pt.sumSq[1] = F32At(e, 4 * L::entry::kSumSqR);
            pt.sumSqSide = F32At(e, 4 * L::entry::kSumSqSide);
            // RMS = sqrt(sumSq / spanFrames): the documented derivation (word 4 is the denominator).
            pt.rms[0] = std::sqrt(pt.sumSq[0] / pt.span);  pt.rms[1] = std::sqrt(pt.sumSq[1] / pt.span);
            pt.side = std::sqrt(pt.sumSqSide / pt.span);
            pt.zcr = double(W32(e, 4 * L::entry::kZeroCross));
            pt.fs[0] = (ef & (L::kFsPosL | L::kFsNegL)) != 0;
            pt.fs[1] = (ef & (L::kFsPosR | L::kFsNegR)) != 0;
            out.pts.push_back(pt);
        }
        r->seq = next;
        if (n == 0) break;
    }
    out.epochChanged = out.epoch != r->lastEpoch;
    r->lastEpoch = out.epoch;
    return out;
}

}  // namespace lt
