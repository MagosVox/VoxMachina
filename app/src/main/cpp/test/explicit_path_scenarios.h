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

// =====================================================================
// Explicit-path scenarios: a deterministic script over the existing explicit
// (and no-feedback) pacing path, rendered as text. The text is frozen in
// fixtures/explicit_path_golden.h, captured from the transport as it stood
// before the capture-stream pacing mode existed. The guard test re-runs the
// script against the current transport and demands the same text, byte for
// byte: OUT packet sizes, feedback URB geometry, reaps, trust, discovery and
// the diagnostics readout of a session without a capture source.
//
// This header is included AFTER usb_iso_transport.cpp in one translation
// unit (it reads the transport's own statics), with INTEGRITY_TEST_HARNESS_ENABLED
// defined. It adds no production logic: it only drives and reads.
// =====================================================================
#pragma once

#include <cstdint>
#include <cstdio>
#include <cstring>
#include <cmath>
#include <string>
#include <vector>

namespace explicit_path {

inline uint64_t Fnv(uint64_t h, uint64_t v) {
    for (int i = 0; i < 8; i++) {
        h ^= (v >> (8 * i)) & 0xff;
        h *= 1099511628211ULL;
    }
    return h;
}
inline uint64_t DoubleBits(double d) {
    uint64_t b;
    memcpy(&b, &d, sizeof(b));
    return b;
}

// Bytes of an explicit feedback sample for a rate: 4 bytes 16.16 per microframe, or 3 bytes 10.14 per frame.
inline std::vector<uint8_t> Encode(double rateHz, int width) {
    std::vector<uint8_t> out(width, 0);
    uint32_t raw = (width == 4) ? static_cast<uint32_t>(std::llround(rateHz / 8000.0 * 65536.0))
                                : static_cast<uint32_t>(std::llround(rateHz / 1000.0 * 16384.0));
    for (int i = 0; i < width; i++) out[i] = static_cast<uint8_t>((raw >> (8 * i)) & 0xff);
    return out;
}

struct Base {
    long long anomalies;
    long long empty;
};

inline Base TakeBase() {
    return {g_diag_feedback_anomalies, g_diag_feedback_empty_reaps};
}

// Every explicit-path state field, as one line.
inline std::string Snapshot(const Base& b) {
    char line[512];
    jlong diag[64] = {0};
    FillDiagnosticsArrayLocked(diag, 64);
    snprintf(line, sizeof(line),
             "trusted=%d conv=%d convShift=%d smoothed=%016llx disc=%d shift=%d factor=%016llx streak=%d width=%d "
             "anom=%lld empty=%lld rateQ16=%lld diagTrusted=%lld diagConv=%lld diagDevPpm=%lld "
             "diagActive=%lld diagRate=%lld diagWidth=%lld diagShift=%lld diagDisc=%lld",
             g_feedback_trusted ? 1 : 0, g_convergence_count, g_convergence_shift,
             (unsigned long long)DoubleBits(g_feedback_smoothed), g_feedback_discovery, g_feedback_shift,
             (unsigned long long)DoubleBits(g_feedback_shift_factor), g_feedback_anomaly_streak,
             g_diag_feedback_width_arrived, g_diag_feedback_anomalies - b.anomalies,
             g_diag_feedback_empty_reaps - b.empty, (long long)g_feedback_rate_q16.load(),
             (long long)diag[kDiagFeedbackTrusted], (long long)diag[kDiagFeedbackConvergenceCount],
             (long long)diag[kDiagFeedbackRateDeviationPpm], (long long)diag[kDiagFeedbackActive],
             (long long)diag[kDiagFeedbackRate], (long long)diag[kDiagFeedbackWidthArrived],
             (long long)diag[kDiagFeedbackShift], (long long)diag[kDiagFeedbackDiscoveryState]);
    return line;
}

// Brings the sizer to a known phase: remainder zero, accumulator zero, untrusted. A period of 1 makes the
// integer remainder (numerator % 1) zero on the next call, whatever an earlier test left behind.
inline void PrimeSizer(int rateHz, int period, int bytesPerFrame, int maxPacket, bool discoveryPermitted) {
    g_sample_rate_hz = rateHz;
    g_bytes_per_frame = bytesPerFrame;
    g_max_packet_size = 1 << 20;
    g_packet_period_hz = 1;
    g_feedback_discovery_permitted = discoveryPermitted;
    ResetFeedbackTrustStateLocked();
    g_feedback_discovery = discoveryPermitted ? kFeedbackDiscoveryUndiscovered : kFeedbackDiscoveryNotPermitted;
    (void)ComputeNextIsoPacketLengthLocked();
    g_packet_period_hz = period;
    g_max_packet_size = maxPacket;
    g_feedback_drain_active = false;
}

// A run of OUT packet sizes, reduced to count, sum, min, max, the first sixteen values and a hash of all of them.
inline std::string SizerLine(const char* name, int n) {
    uint64_t h = 1469598103934665603ULL;
    long long sum = 0;
    int mn = 1 << 30, mx = 0;
    std::string first;
    for (int i = 0; i < n; i++) {
        int len = ComputeNextIsoPacketLengthLocked();
        h = Fnv(h, static_cast<uint64_t>(len));
        sum += len;
        if (len < mn) mn = len;
        if (len > mx) mx = len;
        if (i < 16) first += std::to_string(len) + (i < 15 ? "," : "");
    }
    char buf[640];
    snprintf(buf, sizeof(buf), "sizer %s n=%d sum=%lld min=%d max=%d hash=%016llx first=%s\n", name, n, sum, mn, mx,
             (unsigned long long)h, first.c_str());
    return buf;
}

// OUT sizes with no feedback at all, across rates, packet rates and frame sizes (the clamp included).
inline std::string UntrustedSizer() {
    struct Cfg { const char* name; int rate, period, bpf, maxPacket, n; };
    const Cfg cfgs[] = {
        {"44100_hs_8b", 44100, 8000, 8, 4096, 4000},
        {"48000_hs_8b", 48000, 8000, 8, 4096, 4000},
        {"96000_hs_6b", 96000, 8000, 6, 4096, 4000},
        {"192000_hs_8b", 192000, 8000, 8, 4096, 4000},
        {"44100_fs_4b", 44100, 1000, 4, 1023, 4000},
        {"48000_fs_4b", 48000, 1000, 4, 1023, 4000},
        {"88200_fs_6b_clamped", 88200, 1000, 6, 300, 4000},
        {"176400_hs_12b_dsd", 176400, 8000, 12, 4096, 4000},
    };
    std::string out;
    for (const Cfg& c : cfgs) {
        PrimeSizer(c.rate, c.period, c.bpf, c.maxPacket, false);
        long long clampBefore = g_diag_packet_clamp_count;
        out += SizerLine(c.name, c.n);
        out += std::string("sizer ") + c.name + " clamps=" + std::to_string(g_diag_packet_clamp_count - clampBefore) + "\n";
    }
    return out;
}

// OUT sizes while trusted on an explicit rate off nominal.
inline std::string TrustedSizer() {
    struct Cfg { const char* name; int rate, period, bpf, width; double scale; };
    const Cfg cfgs[] = {
        {"48000_hs_plus100ppm", 48000, 8000, 8, 4, 1.0001},
        {"44100_hs_minus80ppm", 44100, 8000, 8, 4, 0.99992},
        {"44100_fs_plus50ppm", 44100, 1000, 4, 3, 1.00005},
        {"96000_hs_exact", 96000, 8000, 6, 4, 1.0},
    };
    std::string out;
    for (const Cfg& c : cfgs) {
        PrimeSizer(c.rate, c.period, c.bpf, 4096, false);
        Base b = TakeBase();
        auto s = Encode(c.rate * c.scale, c.width);
        for (int i = 0; i < 64; i++) ProcessFeedbackSampleLocked(0, c.width, s.data());
        out += std::string("trusted ") + c.name + " " + Snapshot(b) + "\n";
        out += SizerLine(c.name, 8000);
    }
    return out;
}

// Scripted explicit-sample runs; one hashed snapshot per sample and a printed snapshot at marked steps.
inline std::string SampleScripts() {
    std::string out;
    struct Step { int status; int len; double rate; };
    auto run = [&](const char* name, int rate, int period, bool permitted, const std::vector<Step>& steps,
                   const std::vector<int>& printAt) {
        PrimeSizer(rate, period, 8, 4096, permitted);
        Base b = TakeBase();
        uint64_t h = 1469598103934665603ULL;
        size_t pi = 0;
        for (size_t i = 0; i < steps.size(); i++) {
            const Step& s = steps[i];
            std::vector<uint8_t> buf = (s.len == 3 || s.len == 4) ? Encode(s.rate, s.len) : std::vector<uint8_t>(8, 0x5a);
            ProcessFeedbackSampleLocked(s.status, s.len, buf.data());
            std::string snap = Snapshot(b);
            for (char ch : snap) h = Fnv(h, static_cast<uint64_t>(static_cast<unsigned char>(ch)));
            if (pi < printAt.size() && static_cast<int>(i) == printAt[pi]) {
                out += std::string("script ") + name + " step=" + std::to_string(i) + " " + snap + "\n";
                pi++;
            }
        }
        char tail[160];
        snprintf(tail, sizeof(tail), "script %s steps=%zu hash=%016llx\n", name, steps.size(), (unsigned long long)h);
        out += tail;
        out += SizerLine((std::string(name) + "_after").c_str(), 2000);
    };

    {   // 4-byte, in band, 70 samples: trust on the 64th.
        std::vector<Step> v;
        for (int i = 0; i < 70; i++) v.push_back({0, 4, 48000.0 * (1.0 + 1e-5 * (i % 7))});
        run("four_byte_in_band", 48000, 8000, false, v, {0, 62, 63, 69});
    }
    {   // 3-byte full speed.
        std::vector<Step> v;
        for (int i = 0; i < 70; i++) v.push_back({0, 3, 44100.0 * (1.0 - 1e-5 * (i % 5))});
        run("three_byte_in_band", 44100, 1000, false, v, {0, 63, 69});
    }
    {   // Faults before trust: bad status, empty, odd lengths, out-of-band, then convergence.
        std::vector<Step> v;
        v.push_back({1, 4, 48000.0});
        v.push_back({0, 0, 0.0});
        v.push_back({0, 2, 0.0});
        v.push_back({0, 5, 0.0});
        v.push_back({0, 8, 0.0});
        v.push_back({0, 4, 48000.0 * 1.05});
        v.push_back({0, 4, 48000.0 * 0.95});
        for (int i = 0; i < 20; i++) v.push_back({0, 4, 48000.0 * 1.03});
        for (int i = 0; i < 70; i++) v.push_back({0, 4, 48000.0});
        for (int i = 0; i < 5; i++) v.push_back({0, 4, 48000.0 * 1.03});
        v.push_back({0, 4, 48000.0 * 1.0001});
        run("faults_then_converge", 48000, 8000, false, v, {0, 1, 2, 5, 6, 26, 95, 100, 101});
    }
    {   // Discovery permitted, the device reports a half-octave: locks at a non-zero shift.
        std::vector<Step> v;
        for (int i = 0; i < 70; i++) v.push_back({0, 4, 24000.0});
        v.push_back({0, 4, 24000.0 * 1.0002});
        run("discovery_octave_down", 48000, 8000, true, v, {0, 1, 63, 69, 70});
    }
    {   // Discovery permitted, a truthful device: locks at shift 0.
        std::vector<Step> v;
        for (int i = 0; i < 66; i++) v.push_back({0, 4, 48000.0 * (1.0 + 2e-5 * (i % 3))});
        run("discovery_truthful", 48000, 8000, true, v, {0, 63, 65});
    }
    {   // Discovery permitted, wrong lock disproved then corrected, with a no-candidate stretch between.
        std::vector<Step> v;
        for (int i = 0; i < 10; i++) v.push_back({0, 4, 24000.0});
        for (int i = 0; i < 20; i++) v.push_back({0, 4, 1000.0});
        for (int i = 0; i < 70; i++) v.push_back({0, 4, 96000.0});
        run("discovery_relock", 48000, 8000, true, v, {0, 9, 10, 29, 30, 31, 99});
    }
    {   // Discovery permitted, but never a candidate: undiscovered throughout.
        std::vector<Step> v;
        for (int i = 0; i < 40; i++) v.push_back({0, 4, 7000.0});
        run("discovery_no_candidate", 48000, 8000, true, v, {0, 39});
    }
    return out;
}

// The feedback URB geometry InitFeedbackDrainLocked builds, and the reap through ProcessReapedFeedbackUrb.
// The device descriptor is a closed descriptor on /dev/null: its resubmit ioctl fails the same way before
// and after, which the snapshot records (a failed resubmit leaves the slot not submitted).
inline std::string DrainGeometryAndReap(int fd) {
    std::string out;
    struct Cfg { const char* name; int ep; int sync; int mps; int kotlinSize; int period; double rate; int rateHz; };
    const Cfg cfgs[] = {
        {"hs_4b_descriptor", 0x81, 1, 4, 4, 8000, 48000.0 * 1.00005, 48000},
        {"fs_3b_descriptor", 0x82, 1, 3, 3, 1000, 44100.0 * 0.99995, 44100},
        {"no_descriptor_size", 0x81, 1, 0, 4, 8000, 96000.0 * 1.00002, 96000},
        {"oversize_descriptor", 0x83, 1, 8, 4, 8000, 48000.0, 48000},
        {"adaptive_sync", 0x81, 2, 4, 4, 8000, 0.0, 48000},
        {"sync_sync", 0x81, 3, 4, 4, 8000, 0.0, 48000},
        {"no_endpoint", -1, 1, 4, 4, 8000, 0.0, 48000},
    };
    for (const Cfg& c : cfgs) {
        g_feedback_endpoint_address = c.ep;
        g_endpoint_sync_type = c.sync;
        g_feedback_max_packet_size = c.mps;
        g_feedback_packet_size_from_kotlin = c.kotlinSize;
        g_feedback_endpoint_interval = 1;
        g_feedback_drain_active = false;
        g_feedback_discovery_permitted = false;
        PrimeSizer(c.rateHz, c.period, 8, 4096, false);
        InitFeedbackDrainLocked();
        char line[640];
        snprintf(line, sizeof(line), "drain %s active=%d packetSize=%d disc=%d trusted=%d smoothed=%016llx submitted=%lld reaped=%lld anomalies=%lld\n",
                 c.name, g_feedback_drain_active ? 1 : 0, g_feedback_packet_size_actual, g_feedback_discovery,
                 g_feedback_trusted ? 1 : 0, (unsigned long long)DoubleBits(g_feedback_smoothed),
                 g_diag_feedback_submitted, g_diag_feedback_reaped, g_diag_feedback_anomalies);
        out += line;
        if (!g_feedback_drain_active) continue;
        for (int i = 0; i < kFeedbackQueueDepth; i++) {
            auto& slot = g_feedback_slots[i];
            const usbdevfs_urb* u = slot.urb;
            bool zeroed = true;
            for (int k = 0; k < kFeedbackBufferSize; k++) if (slot.buffer[k] != 0) zeroed = false;
            snprintf(line, sizeof(line),
                     "slot %s[%d] type=%u endpoint=%u flags=%u bufferLength=%d packets=%d isoLength=%u submitted=%d bufferZero=%d\n",
                     c.name, i, (unsigned)u->type, (unsigned)u->endpoint, (unsigned)u->flags, (int)u->buffer_length,
                     (int)u->number_of_packets, (unsigned)u->iso_frame_desc[0].length, slot.submitted ? 1 : 0,
                     zeroed ? 1 : 0);
            out += line;
        }
        if (c.rate <= 0.0) continue;
        // The reap path: fill the URB the way the kernel would, then reap it through the production dispatcher.
        Base b = TakeBase();
        const int width = g_feedback_packet_size_actual;
        auto sample = Encode(c.rate, width);
        uint64_t h = 1469598103934665603ULL;
        for (int n = 0; n < 70; n++) {
            auto& slot = g_feedback_slots[n % kFeedbackQueueDepth];
            memcpy(slot.buffer, sample.data(), width);
            slot.urb->iso_frame_desc[0].actual_length = width;
            slot.urb->iso_frame_desc[0].status = 0;
            slot.submitted = true;
            ProcessReapedFeedbackUrb(slot.urb, fd);
            std::string snap = Snapshot(b);
            char extra[96];
            snprintf(extra, sizeof(extra), " slotSubmitted=%d reaped=%lld subm=%lld", slot.submitted ? 1 : 0,
                     g_diag_feedback_reaped, g_diag_feedback_submitted);
            snap += extra;
            for (char ch : snap) h = Fnv(h, static_cast<uint64_t>(static_cast<unsigned char>(ch)));
            if (n == 0 || n == 62 || n == 63 || n == 69) {
                out += std::string("reap ") + c.name + " n=" + std::to_string(n) + " " + snap + "\n";
            }
        }
        char tail[128];
        snprintf(tail, sizeof(tail), "reap %s hash=%016llx\n", c.name, (unsigned long long)h);
        out += tail;
        out += SizerLine((std::string("reap_") + c.name + "_after").c_str(), 4000);
    }
    return out;
}

// Section markers keep a failure local: each section is also run and compared on its own.
inline std::string Marked(const char* name, const std::string& body) { return std::string("@@") + name + std::string(1, 10) + body; }

inline std::string RunAll(int fd) {
    std::string out;
    out += Marked("untrusted", UntrustedSizer());
    out += Marked("trusted", TrustedSizer());
    out += Marked("scripts", SampleScripts());
    out += Marked("drain", DrainGeometryAndReap(fd));
    return out;
}

}  // namespace explicit_path
