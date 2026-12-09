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
// Capture-stream pacing tests (on-device, Android only).
//
// This translation unit INCLUDES usb_iso_transport.cpp (it is not linked
// beside it), so the tests read and drive the transport's own file-static
// functions and state by their real names, with no replicated logic. The
// harness macro is defined first, exactly as the usb_iso_integrity_tests
// target defines it.
//
// Part 1, the guard: a session without a capture source takes the path it
// always took. The OUT packet sizes, the feedback URB geometry, the reaps,
// trust, discovery and diagnostics are compared with text captured from the
// transport before the capture-stream mode existed
// (fixtures/explicit_path_golden.h).
//
// Part 2, the capture stream: sample formation, the start rule, the
// nominal seed, discovery forced off, the cause code, the first refused
// capture submit, the retained-buffer rule, the real teardown and cleanup,
// and the chain from a filled capture URB to the OUT packet sizes. The
// device is simulated by a replacement for ioctl (TestIoctl) that answers
// only for the one descriptor a test registers; every other descriptor
// reaches the kernel exactly as before.
// =====================================================================

// The transport calls ioctl by its plain name. For the one descriptor registered in g_mock_usb the URB submit,
// discard and interface select are answered here; any other descriptor goes to the kernel unchanged.
#include <cerrno>
#include <cstdarg>
#include <vector>
#include <unistd.h>
#include <sys/ioctl.h>
#include <sys/syscall.h>
#include <linux/usbdevice_fs.h>

struct MockUsb {
    int fd = -1;                   // the one descriptor this mock answers for; -1 = none
    bool refuseSubmit = false;     // SUBMITURB fails with EINVAL
    int submits = 0;
    int discards = 0;
    std::vector<int> setInterfaceAlts;
};
static MockUsb g_mock_usb;

static int TestIoctl(int fd, unsigned long request, ...) {
    va_list ap;
    va_start(ap, request);
    void* arg = va_arg(ap, void*);
    va_end(ap);
    if (fd >= 0 && fd == g_mock_usb.fd) {
        switch (request) {
        case USBDEVFS_SUBMITURB:
            if (g_mock_usb.refuseSubmit) { errno = EINVAL; return -1; }
            g_mock_usb.submits++;
            return 0;
        case USBDEVFS_DISCARDURB:
            g_mock_usb.discards++;
            return 0;
        case USBDEVFS_SETINTERFACE:
            g_mock_usb.setInterfaceAlts.push_back(static_cast<int>(static_cast<usbdevfs_setinterface*>(arg)->altsetting));
            return 0;
        default:
            errno = EAGAIN;
            return -1;
        }
    }
    return static_cast<int>(syscall(SYS_ioctl, fd, request, arg));
}
#define ioctl TestIoctl

#define INTEGRITY_TEST_HARNESS_ENABLED 1
#include "../usb_iso_transport.cpp"

#include <gtest/gtest.h>
#include <fcntl.h>

#include "explicit_path_scenarios.h"
#include "fixtures/explicit_path_golden.h"

namespace {

std::vector<std::string> Lines(const std::string& text) {
    std::vector<std::string> out;
    size_t pos = 0;
    while (pos < text.size()) {
        size_t nl = text.find('\n', pos);
        if (nl == std::string::npos) nl = text.size();
        if (nl > pos) out.push_back(text.substr(pos, nl - pos));
        pos = nl + 1;
    }
    return out;
}

// Compares two renderings line by line, so a failure names the first line that differs.
void ExpectSameText(const std::string& want, const std::string& got, const char* section) {
    std::vector<std::string> a = Lines(want), b = Lines(got);
    ASSERT_EQ(a.size(), b.size()) << section << ": a different number of lines";
    for (size_t i = 0; i < a.size(); i++) {
        ASSERT_EQ(a[i], b[i]) << section << ": line " << i << " differs from the frozen text";
    }
}

// The frozen text of one section: the lines after its "@@name" marker up to the next marker.
std::string GoldenSection(const char* name) {
    std::string out;
    bool inside = false;
    for (const std::string& l : Lines(kExplicitPathGolden)) {
        if (l.rfind("@@", 0) == 0) { inside = (l == std::string("@@") + name); continue; }
        if (inside) { out += l; out += '\n'; }
    }
    return out;
}

class ExplicitPathGuardTest : public ::testing::Test {
protected:
    void SetUp() override { fd_ = open("/dev/null", O_RDWR); }
    void TearDown() override { if (fd_ >= 0) close(fd_); }
    int fd_ = -1;
};

}  // namespace

// OUT packet sizes of a session with no feedback at all are unchanged: every rate, packet rate, frame
// size and the endpoint-maximum clamp.
TEST_F(ExplicitPathGuardTest, SessionWithoutSourceSizesOutPacketsAsBefore) {
    ExpectSameText(GoldenSection("untrusted"), explicit_path::UntrustedSizer(), "untrusted sizer");
}

// OUT packet sizes while trusted on an explicit rate off nominal are unchanged.
TEST_F(ExplicitPathGuardTest, TrustedExplicitRateSizesOutPacketsAsBefore) {
    ExpectSameText(GoldenSection("trusted"), explicit_path::TrustedSizer(), "trusted sizer");
}

// explicit samples fed through the sample entry yield the same smoothing, convergence, trust, discovery,
// anomaly counts and diagnostics at every marked step, the same hash over every step, and the same sizes after.
TEST_F(ExplicitPathGuardTest, ExplicitSamplesAreByteIdentical) {
    ExpectSameText(GoldenSection("scripts"), explicit_path::SampleScripts(), "sample scripts");
}

// the feedback URB geometry InitFeedbackDrainLocked builds for an explicit endpoint, the reaps through
// ProcessReapedFeedbackUrb, and the sizes that follow, are unchanged; so is the refusal for non-asynchronous
// or endpoint-less sessions.
TEST_F(ExplicitPathGuardTest, ExplicitDrainGeometryAndReapsAreUnchanged) {
    ExpectSameText(GoldenSection("drain"), explicit_path::DrainGeometryAndReap(fd_), "drain and reap");
}

// The whole script in one piece, as a seal over the sections above.
TEST_F(ExplicitPathGuardTest, WholeScriptMatchesFrozenText) {
    ExpectSameText(kExplicitPathGolden + 1, explicit_path::RunAll(fd_), "whole script");
}

// =====================================================================
// Part 2: the capture stream
// =====================================================================

namespace {

// A device that sends capture frames at a steady rate. Packet p of the stream carries
// floor((p + 1) * rate / packetRate) - floor(p * rate / packetRate) frames, so consecutive URBs are contiguous.
class CaptureDevice {
public:
    CaptureDevice(double rateHz, int packetRateHz, int bytesPerFrame)
        : rate_(rateHz), period_(packetRateHz), bpf_(bytesPerFrame) {}
    int NextFrames() {
        const long long hi = static_cast<long long>(std::floor((index_ + 1) * rate_ / period_));
        const long long lo = static_cast<long long>(std::floor(index_ * rate_ / period_));
        index_++;
        return static_cast<int>(hi - lo);
    }
    int bytesPerFrame() const { return bpf_; }
private:
    double rate_;
    int period_;
    int bpf_;
    long long index_ = 0;
};

// The smoothing after n in-band samples of the same value, starting from [seed] (the transport's 0.99 / 0.01 body).
double SmoothedAfter(double seed, double sample, int n) {
    double v = seed;
    for (int i = 0; i < n; i++) v = 0.99 * v + 0.01 * sample;
    return v;
}

// Arms the capture-stream reading on a capture geometry the way the open does once the capture alt is selected:
// stage the slots, record the geometry, arm the mode, then run the real drain init (which commits the staged
// slots). True when the mode is armed and the drain active; false when the slots could not be allocated, in which
// case the mode stays off and the cause says so.
bool ArmDrain(int sampleRateHz, int packetRateHz, int captureMaxPacket, int captureBytesPerFrame,
              int captureEndpoint) {
    g_sample_rate_hz = sampleRateHz;
    g_packet_period_hz = std::max(1, packetRateHz);
    g_feedback_endpoint_address = -1;
    g_endpoint_sync_type = 1;
    if (!StageAnsweringSlotsLocked(captureEndpoint, captureMaxPacket)) {
        g_answering_cause = kAnsweringAllocFailed;
        InitFeedbackDrainLocked();
        return false;
    }
    g_capture_interface = 2;
    g_capture_endpoint_address = captureEndpoint;
    g_capture_max_packet_size = captureMaxPacket;
    g_capture_bytes_per_frame = captureBytesPerFrame;
    g_answering_mode = true;
    g_answering_cause = kAnsweringArmed;
    InitFeedbackDrainLocked();
    return g_answering_mode && g_feedback_drain_active;
}

class AnsweringStreamTest : public ::testing::Test {
protected:
    void SetUp() override {
        fd_ = open("/dev/null", O_RDWR);
        g_mock_usb = MockUsb{};
        g_mock_usb.fd = fd_;
        ClearDrain();
    }
    void TearDown() override {
        ClearDrain();
        g_mock_usb = MockUsb{};
        if (fd_ >= 0) close(fd_);
    }

    // Frees every drain slot (no kernel holds any of them here) and returns the transport statics to a session
    // with no source.
    void ClearDrain() {
        for (int i = 0; i < kFeedbackQueueDepth; i++) {
            auto& slot = g_feedback_slots[i];
            free(slot.urb);
            free(slot.heap_buffer);
            slot.urb = nullptr;
            slot.heap_buffer = nullptr;
            slot.packet_count = 0;
            slot.submitted = false;
        }
        ResetAnsweringStateLocked();
        g_feedback_drain_active = false;
        g_feedback_discovery_permitted = false;
        g_feedback_endpoint_address = -1;
        g_diag_feedback_last_errno = 0;
        ResetFeedbackTrustStateLocked();
        g_feedback_smoothed = 0.0;
    }

    bool Arm(int rateHz, int packetRateHz, int playbackBytesPerFrame, int captureBytesPerFrame, int captureMaxPacket,
             bool discoveryPermitted = false) {
        explicit_path::PrimeSizer(rateHz, packetRateHz, playbackBytesPerFrame, 1 << 16, discoveryPermitted);
        return ArmDrain(rateHz, packetRateHz, captureMaxPacket, captureBytesPerFrame, 0x82);
    }

    int Packets() const { return g_feedback_slots[0].packet_count; }

    // Fills slot [index] with a device window, reaps it through the production dispatcher, and returns the
    // number of capture frames the window carried.
    long long ReapDeviceWindow(int index, CaptureDevice& device) {
        auto& slot = g_feedback_slots[index % kFeedbackQueueDepth];
        long long frames = 0;
        for (int p = 0; p < slot.packet_count; p++) {
            const int n = device.NextFrames();
            frames += n;
            slot.urb->iso_frame_desc[p].status = 0;
            slot.urb->iso_frame_desc[p].actual_length = n * device.bytesPerFrame();
        }
        slot.submitted = true;
        ProcessReapedFeedbackUrb(slot.urb, fd_);
        return frames;
    }

    // Fills slot [index] with the given per-packet status and length (short vectors repeat their last entry).
    void ReapWindow(int index, const std::vector<int>& status, const std::vector<int>& length) {
        auto& slot = g_feedback_slots[index % kFeedbackQueueDepth];
        for (int p = 0; p < slot.packet_count; p++) {
            slot.urb->iso_frame_desc[p].status = status[std::min<size_t>(p, status.size() - 1)];
            slot.urb->iso_frame_desc[p].actual_length = length[std::min<size_t>(p, length.size() - 1)];
        }
        slot.submitted = true;
        ProcessReapedFeedbackUrb(slot.urb, fd_);
    }

    // Reaps slot [index] with [frames] capture frames per packet (a status-0 packet of 0 frames is zero-length).
    void ReapFrames(int index, const std::vector<int>& frames, int bytesPerFrame) {
        auto& slot = g_feedback_slots[index % kFeedbackQueueDepth];
        for (int p = 0; p < slot.packet_count; p++) {
            slot.urb->iso_frame_desc[p].status = 0;
            slot.urb->iso_frame_desc[p].actual_length = frames[p] * bytesPerFrame;
        }
        slot.submitted = true;
        ProcessReapedFeedbackUrb(slot.urb, fd_);
    }

    // The next window of a device, as frames per packet.
    static std::vector<int> NextWindow(CaptureDevice& device, int packets) {
        std::vector<int> w(packets);
        for (int p = 0; p < packets; p++) w[p] = device.NextFrames();
        return w;
    }

    static std::vector<int> OutSizes(int n) {
        std::vector<int> out;
        for (int i = 0; i < n; i++) out.push_back(ComputeNextIsoPacketLengthLocked());
        return out;
    }
    static long long Sum(const std::vector<int>& v) {
        long long s = 0;
        for (int x : v) s += x;
        return s;
    }

    struct Drift {
        int trustedAtWindow = -1;
        long long worstFramesAfterTrust = 0;   // largest |host frames - device frames| counted from the trust point
    };

    // Runs [windows] capture windows of a device at [trueRateHz] against a session whose nominal rate is
    // [nominalHz]. Per window the host sizes the OUT packets of the same packet periods, then the device's window
    // is reaped. From the window in which trust is granted, the host's frames sent and the device's frames
    // delivered are counted, and the largest gap between them is returned.
    Drift RunLongChain(int nominalHz, double trueRateHz, int windows, bool coldSeed) {
        EXPECT_TRUE(Arm(nominalHz, 8000, 8, 6, 48));
        if (coldSeed) g_feedback_smoothed = 0.0;   // the smoothing starts from the first window alone
        CaptureDevice device(trueRateHz, 8000, 6);
        Drift d;
        long long host = 0, dev = 0;
        for (int u = 0; u < windows; u++) {
            const long long hostFrames = Sum(OutSizes(Packets())) / 8;
            const long long devFrames = ReapDeviceWindow(u, device);
            if (d.trustedAtWindow < 0 && g_feedback_trusted) d.trustedAtWindow = u;
            if (d.trustedAtWindow >= 0 && u > d.trustedAtWindow) {
                host += hostFrames;
                dev += devFrames;
                d.worstFramesAfterTrust = std::max(d.worstFramesAfterTrust, std::llabs(host - dev));
            }
        }
        return d;
    }

    int fd_ = -1;
};

}  // namespace

// The drain's geometry in this mode: URBs of 16 ms, with a heap buffer and one descriptor per packet, on the
// capture endpoint.
TEST_F(AnsweringStreamTest, DrainSlotsPointAtTheCaptureEndpointWithOneWindowPerUrb) {
    ASSERT_TRUE(Arm(48000, 8000, 8, 6, 48));
    EXPECT_TRUE(g_answering_mode);
    EXPECT_TRUE(g_feedback_drain_active);
    EXPECT_FALSE(g_answering_stage.staged) << "the staged slots moved into the drain";
    for (int i = 0; i < kFeedbackQueueDepth; i++) {
        const auto& slot = g_feedback_slots[i];
        ASSERT_NE(slot.urb, nullptr);
        ASSERT_NE(slot.heap_buffer, nullptr);
        EXPECT_EQ(slot.packet_count, 128) << "high speed: 128 packets is 16 ms";
        EXPECT_EQ(slot.urb->number_of_packets, 128);
        EXPECT_EQ(slot.urb->endpoint, 0x82);
        EXPECT_EQ(slot.urb->type, USBDEVFS_URB_TYPE_ISO);
        EXPECT_EQ(slot.urb->flags, static_cast<unsigned int>(USBDEVFS_URB_ISO_ASAP));
        EXPECT_EQ(static_cast<const void*>(slot.urb->buffer), static_cast<const void*>(slot.heap_buffer));
        EXPECT_EQ(slot.urb->buffer_length, 128 * 48);
        EXPECT_EQ(slot.urb->iso_frame_desc[0].length, 48u);
        EXPECT_EQ(slot.urb->iso_frame_desc[127].length, 48u);
        EXPECT_FALSE(slot.submitted);
    }
    // Four distinct URBs and four distinct buffers.
    for (int i = 0; i < kFeedbackQueueDepth; i++) {
        for (int j = i + 1; j < kFeedbackQueueDepth; j++) {
            EXPECT_NE(g_feedback_slots[i].urb, g_feedback_slots[j].urb);
            EXPECT_NE(g_feedback_slots[i].heap_buffer, g_feedback_slots[j].heap_buffer);
        }
    }
}

TEST_F(AnsweringStreamTest, FullSpeedDrainUsesSixteenPacketsPerUrb) {
    ASSERT_TRUE(Arm(48000, 1000, 8, 6, 300));
    for (int i = 0; i < kFeedbackQueueDepth; i++) {
        EXPECT_EQ(g_feedback_slots[i].packet_count, 16) << "full speed: 16 packets is 16 ms";
        EXPECT_EQ(g_feedback_slots[i].urb->buffer_length, 16 * 300);
    }
}

// Arming seeds the smoothing at the nominal rate, so the first windows move it by the device's crystal error and
// not by one window's quantisation.
TEST_F(AnsweringStreamTest, SmoothingStartsAtTheNominalRate) {
    ASSERT_TRUE(Arm(44100, 8000, 8, 6, 48));
    EXPECT_EQ(g_feedback_smoothed, 44100.0);
    EXPECT_FALSE(g_feedback_trusted);
    EXPECT_EQ(g_feedback_rate_q16.load(), 0) << "the sizer reads nothing until trust";
}

// The chain, high speed: filled capture URBs through ProcessReapedFeedbackUrb, the entry, trust and the sizer.
// The device sends 769 frames per 128 packets (48062.5 Hz), so every window is the same and the OUT packet sizes
// have an exact answer.
TEST_F(AnsweringStreamTest, ChainFromCaptureUrbsSizesOutPacketsFromTheCaptureRateAtHighSpeed) {
    ASSERT_TRUE(Arm(48000, 8000, 8, 6, 48));
    ASSERT_EQ(Packets(), 128);

    // Before any sample: nominal sizing, 6 frames of 8 bytes.
    for (int len : OutSizes(100)) EXPECT_EQ(len, 48);

    CaptureDevice device(48062.5, 8000, 6);
    for (int u = 0; u < 63; u++) {
        ReapDeviceWindow(u, device);
        ASSERT_FALSE(g_feedback_trusted) << "trust before the 64th sample, at URB " << u;
    }
    EXPECT_EQ(g_convergence_count, 63);
    for (int len : OutSizes(200)) EXPECT_EQ(len, 48) << "untrusted: the sizer stays on nominal";

    ReapDeviceWindow(63, device);
    ASSERT_TRUE(g_feedback_trusted) << "trust on the 64th good window";
    const double expected = SmoothedAfter(48000.0, 48062.5, 64);
    EXPECT_NEAR(g_feedback_smoothed, expected, 1e-9);
    EXPECT_EQ(g_feedback_rate_q16.load(), static_cast<int64_t>(g_feedback_smoothed * 65536.0));
    EXPECT_EQ(g_feedback_anomaly_streak, 0);
    EXPECT_EQ(g_diag_feedback_reaped, 64);

    // Trusted: the smoothed rate, 128 packets per window, each packet 6 or 7 frames of 8 bytes.
    const std::vector<int> sizes = OutSizes(128 * 50);
    for (int len : sizes) EXPECT_TRUE(len == 48 || len == 56) << len;
    const long long frames = Sum(sizes) / 8;
    EXPECT_NEAR(static_cast<double>(frames), expected / 8000.0 * 128 * 50, 1.0);
    EXPECT_GT(frames, 6LL * 128 * 50) << "above nominal: the device's rate is followed";
}

TEST_F(AnsweringStreamTest, ChainFromCaptureUrbsSizesOutPacketsFromTheCaptureRateAtFullSpeed) {
    ASSERT_TRUE(Arm(48000, 1000, 8, 6, 300));
    ASSERT_EQ(Packets(), 16);
    for (int len : OutSizes(100)) EXPECT_EQ(len, 384);   // 48 frames of 8 bytes

    CaptureDevice device(48062.5, 1000, 6);   // 769 frames per 16 packets
    for (int u = 0; u < 64; u++) ReapDeviceWindow(u, device);
    ASSERT_TRUE(g_feedback_trusted);
    const double expected = SmoothedAfter(48000.0, 48062.5, 64);
    EXPECT_NEAR(g_feedback_smoothed, expected, 1e-9);

    const std::vector<int> sizes = OutSizes(16 * 50);
    EXPECT_NEAR(static_cast<double>(Sum(sizes) / 8), expected / 1000.0 * 16 * 50, 1.0);
}

// A device whose windows differ in frame count still lands on its rate within the smoothing's noise, a 500 ppm
// offset that nominal sizing would miss by 22 frames a second.
TEST_F(AnsweringStreamTest, ChainFollowsAnOffsetRateWhoseWindowsAreUneven) {
    ASSERT_TRUE(Arm(44100, 8000, 8, 6, 48));
    CaptureDevice device(44122.05, 8000, 6);   // 500 ppm off nominal, inside the capture band
    for (int u = 0; u < 800; u++) ReapDeviceWindow(u, device);   // 0.99^800 leaves under 0.1 Hz of the seed
    ASSERT_TRUE(g_feedback_trusted);
    const long long frames = Sum(OutSizes(8000)) / 8;
    EXPECT_NEAR(static_cast<double>(frames), 44122.05, 5.0);
}

// The capture chain and an explicit sample of the same rate give the same OUT packet sequence, trust timing
// included: both go through the one band, smoothing, convergence and trust body. The explicit run is started
// from the same smoothing seed the capture mode arms with.
TEST_F(AnsweringStreamTest, ChainMatchesExplicitSampleOfTheSameRate) {
    ASSERT_TRUE(Arm(48000, 8000, 8, 6, 48));
    CaptureDevice device(48062.5, 8000, 6);
    for (int u = 0; u < 64; u++) ReapDeviceWindow(u, device);
    ASSERT_TRUE(g_feedback_trusted);
    const std::vector<int> fromCapture = OutSizes(3000);
    const double captureSmoothed = g_feedback_smoothed;

    ClearDrain();
    explicit_path::PrimeSizer(48000, 8000, 8, 1 << 16, false);
    g_feedback_smoothed = 48000.0;
    const std::vector<uint8_t> sample = explicit_path::Encode(48062.5, 4);
    for (int i = 0; i < 64; i++) ProcessFeedbackSampleLocked(0, 4, sample.data());
    ASSERT_TRUE(g_feedback_trusted);
    const std::vector<int> fromExplicit = OutSizes(3000);

    EXPECT_EQ(g_feedback_smoothed, captureSmoothed);
    EXPECT_EQ(fromCapture, fromExplicit);
}

// After trust, the host's frames sent stay within a few frames of the device's frames delivered over a long run.
// Hand figures: a 44.1 kHz device 100 ppm off is 4.41 Hz off nominal; with the smoothing seeded at nominal, the
// share of that error still unlearnt when trust is granted is 0.99^64 = 0.53, and it decays over about 100
// windows of 16 ms, so the gap is at most 4.41 x 0.53 x 1.6 = 3.7 frames. At 88.2 kHz every figure doubles
// (7.5 frames). A smoothing that started from the first window alone, whose 705-frame window reads 37.5 Hz low,
// would leave 37.5 x 0.53 x 1.6 = 32 frames.
TEST_F(AnsweringStreamTest, HostStaysWithinAFewFramesOfTheDeviceAfterTrustAt44100) {
    for (double ppm : {+100.0, -100.0}) {
        ClearDrain();
        const Drift d = RunLongChain(44100, 44100.0 * (1.0 + ppm * 1e-6), 2000, /*coldSeed=*/false);
        EXPECT_EQ(d.trustedAtWindow, 63) << ppm << " ppm";
        EXPECT_LE(d.worstFramesAfterTrust, 5) << ppm << " ppm: host-vs-device gap in frames after trust";
    }
}

TEST_F(AnsweringStreamTest, HostStaysWithinAFewFramesOfTheDeviceAfterTrustAt88200) {
    for (double ppm : {+100.0, -100.0}) {
        ClearDrain();
        const Drift d = RunLongChain(88200, 88200.0 * (1.0 + ppm * 1e-6), 2000, /*coldSeed=*/false);
        EXPECT_EQ(d.trustedAtWindow, 63) << ppm << " ppm";
        EXPECT_LE(d.worstFramesAfterTrust, 10) << ppm << " ppm: host-vs-device gap in frames after trust";
    }
}

// The same run with the smoothing started from the first window alone leaves a far larger gap: the runs above
// measure the seed, not the arithmetic of the window.
TEST_F(AnsweringStreamTest, ASmoothingStartedFromTheFirstWindowLeavesALargerGap) {
    const double trueRate = 44100.0 * (1.0 + 100e-6);
    const Drift seeded = RunLongChain(44100, trueRate, 2000, /*coldSeed=*/false);
    ClearDrain();
    const Drift cold = RunLongChain(44100, trueRate, 2000, /*coldSeed=*/true);
    EXPECT_GT(cold.worstFramesAfterTrust, 20);
    EXPECT_GT(cold.worstFramesAfterTrust, 4 * seeded.worstFramesAfterTrust);
}

// A window with a status-0 zero-length packet whose frames are lost (not carried by a neighbour) is a fault, however
// few packets it touches: no sample, no streak, no trust, the sizer on nominal, each window counted. A zero-length
// good packet stays in both the frame sum and the packet count.
TEST_F(AnsweringStreamTest, WindowsWithZeroLengthPacketsAreFaultsAndNeverLatchTrust) {
    for (int rate : {44100, 48000, 192000}) {
        for (int zeros : {1, 2}) {
            ClearDrain();
            ASSERT_TRUE(Arm(rate, 8000, 8, 6, 300)) << rate;
            CaptureDevice device(rate, 8000, 6);
            ReapFrames(0, NextWindow(device, Packets()), 6);   // a clean first window starts the stream
            ASSERT_TRUE(g_answering_started) << rate;
            const int convergence = g_convergence_count;
            const double smoothed = g_feedback_smoothed;
            const int64_t published = g_feedback_rate_q16.load();
            const long long anomalies = g_diag_feedback_anomalies;
            for (int u = 1; u <= 200; u++) {
                std::vector<int> w = NextWindow(device, Packets());
                w[10] = 0;
                if (zeros == 2) w[70] = 0;
                ReapFrames(u, w, 6);
                ASSERT_EQ(g_diag_feedback_anomalies, anomalies + u) << rate << " zeros " << zeros << " window " << u;
            }
            EXPECT_EQ(g_convergence_count, convergence) << rate << " zeros " << zeros << ": no sample was taken";
            EXPECT_EQ(g_feedback_smoothed, smoothed);
            EXPECT_EQ(g_feedback_anomaly_streak, 0);
            EXPECT_FALSE(g_feedback_trusted) << rate << " zeros " << zeros << ": trust never latches";
            EXPECT_EQ(g_feedback_rate_q16.load(), published) << "the published rate never moved";
            EXPECT_NEAR(static_cast<double>(Sum(OutSizes(8000)) / 8), static_cast<double>(rate), 1.0) << "nominal sizing";
        }
    }
}

// A zero-length packet whose frames arrive in the next packet leaves the window sum exact: the window is a sample.
TEST_F(AnsweringStreamTest, ACoalescedZeroLengthPacketLeavesTheWindowAccepted) {
    ASSERT_TRUE(Arm(44100, 8000, 8, 6, 300));
    CaptureDevice device(44100.0, 8000, 6);
    ReapFrames(0, NextWindow(device, Packets()), 6);
    ASSERT_TRUE(g_answering_started);
    const int convergence = g_convergence_count;
    const long long anomalies = g_diag_feedback_anomalies;
    std::vector<int> w = NextWindow(device, Packets());
    w[11] += w[10];
    w[10] = 0;
    ReapFrames(1, w, 6);
    EXPECT_EQ(g_convergence_count, convergence + 1);
    EXPECT_EQ(g_diag_feedback_anomalies, anomalies);
}

// Quantised windows of a device within 400 ppm of its nominal rate are never rejected, and trust latches on the
// 64th. Hand figure at 192 kHz: a window is 3072 frames, 400 ppm is 1.23 frames, quantisation adds up to 1, and the
// band is 1 + 0.001 x 3072 = 4.07 frames.
TEST_F(AnsweringStreamTest, LegitimateWindowsAreNeverRejected) {
    for (int rate : {44100, 48000, 88200, 96000, 192000}) {
        for (double ppm : {+100.0, -100.0, +400.0, -400.0}) {
            ClearDrain();
            ASSERT_TRUE(Arm(rate, 8000, 8, 6, 300)) << rate;
            CaptureDevice device(rate * (1.0 + ppm * 1e-6), 8000, 6);
            for (int u = 0; u < 300; u++) {
                ReapFrames(u, NextWindow(device, Packets()), 6);
                if (u == 62) ASSERT_FALSE(g_feedback_trusted) << rate << " " << ppm;
                if (u == 63) ASSERT_TRUE(g_feedback_trusted) << rate << " " << ppm << " ppm: trust on the 64th window";
            }
            EXPECT_EQ(g_diag_feedback_anomalies, 0) << rate << " " << ppm << " ppm";
            EXPECT_EQ(g_feedback_anomaly_streak, 0);
            EXPECT_EQ(g_convergence_count, 64);
        }
    }
}

// A sample is formed from packets with good status and a whole number of frames only; the rest count in
// neither the frame sum nor the packet count.
TEST_F(AnsweringStreamTest, SampleIsFormedFromGoodWholeFramePacketsOnly) {
    ASSERT_TRUE(Arm(44100, 8000, 8, 6, 48));
    // The first window is whole and in step with the nominal rate: it starts the stream.
    CaptureDevice starter(44100.0, 8000, 6);
    ReapDeviceWindow(0, starter);
    ASSERT_TRUE(g_answering_started);
    const double before = g_feedback_smoothed;
    const int convBefore = g_convergence_count;
    const long long anomaliesBefore = g_diag_feedback_anomalies;

    // 32 packets with an error status, 32 with a partial frame (40 bytes of 6-byte frames), 64 good packets
    // alternating 5 and 6 frames: the rate is 5.5 frames x 8000 = 44000 Hz.
    std::vector<int> status(128, 0), length(128, 0);
    for (int p = 0; p < 32; p++) { status[p] = -71; length[p] = 36; }
    for (int p = 32; p < 64; p++) length[p] = 40;
    for (int p = 64; p < 128; p++) length[p] = (p % 2 == 0) ? 30 : 36;
    ReapWindow(1, status, length);

    EXPECT_NEAR(g_feedback_smoothed, 0.99 * before + 0.01 * 44000.0, 1e-9);
    EXPECT_EQ(g_convergence_count, convBefore + 1);
    EXPECT_EQ(g_diag_feedback_anomalies, anomaliesBefore);
    EXPECT_EQ(g_feedback_anomaly_streak, 0);
}

// Exactly half good is a sample; one fewer is a delivery fault that moves nothing but its counter.
TEST_F(AnsweringStreamTest, HalfGoodWindowIsASampleAndFewerThanHalfIsADeliveryFault) {
    ASSERT_TRUE(Arm(48000, 8000, 8, 6, 48));
    ReapWindow(0, {0}, {36});
    ASSERT_TRUE(g_answering_started);
    CaptureDevice device(48062.5, 8000, 6);
    for (int u = 1; u < 11; u++) ReapDeviceWindow(u, device);
    const int conv = g_convergence_count;
    const double smoothed = g_feedback_smoothed;
    const long long anomalies = g_diag_feedback_anomalies;
    const long long empty = g_diag_feedback_empty_reaps;
    const int streak = g_feedback_anomaly_streak;
    const bool trusted = g_feedback_trusted;

    // 63 good of 128: fewer than half.
    std::vector<int> status(128, -71);
    for (int p = 0; p < 63; p++) status[p] = 0;
    ReapWindow(11, status, {36});
    EXPECT_EQ(g_diag_feedback_anomalies, anomalies + 1) << "a delivery fault is counted";
    EXPECT_EQ(g_convergence_count, conv);
    EXPECT_EQ(g_feedback_smoothed, smoothed);
    EXPECT_EQ(g_feedback_anomaly_streak, streak);
    EXPECT_EQ(g_feedback_trusted, trusted);
    EXPECT_EQ(g_diag_feedback_empty_reaps, empty);

    // 64 good of 128: half is enough.
    status.assign(128, -71);
    for (int p = 0; p < 64; p++) status[p] = 0;
    ReapWindow(12, status, {36});
    EXPECT_EQ(g_convergence_count, conv + 1);
    EXPECT_EQ(g_diag_feedback_anomalies, anomalies + 1);
}

// A delivery fault never starts the stream, and never moves trust once it is held.
TEST_F(AnsweringStreamTest, DeliveryFaultBeforeTheStartAndAfterTrustMovesNoState) {
    ASSERT_TRUE(Arm(48000, 8000, 8, 6, 48));
    ReapWindow(0, {-71}, {0});
    EXPECT_FALSE(g_answering_started);
    EXPECT_EQ(g_convergence_count, 0);
    EXPECT_EQ(g_feedback_smoothed, 48000.0) << "still the nominal seed";
    EXPECT_EQ(g_diag_feedback_anomalies, 1);

    CaptureDevice device(48062.5, 8000, 6);
    for (int u = 0; u < 64; u++) ReapDeviceWindow(u, device);
    ASSERT_TRUE(g_feedback_trusted);
    const double held = g_feedback_smoothed;
    for (int u = 0; u < 5; u++) ReapWindow(u, {-71}, {0});
    EXPECT_TRUE(g_feedback_trusted);
    EXPECT_EQ(g_feedback_smoothed, held);
    EXPECT_EQ(g_feedback_anomaly_streak, 0);
}

// Samples start with the first window in which every packet is good and non-empty. A partial first window (a
// device that starts mid-window) is skipped, so it cannot move the smoothing.
TEST_F(AnsweringStreamTest, SamplesStartAtTheFirstFullWindowAndSkipAPartialOne) {
    ASSERT_TRUE(Arm(44100, 8000, 8, 6, 48));
    const long long emptyBefore = g_diag_feedback_empty_reaps;

    // Window 0: the device has sent nothing for the first 10 packets (118 of 128 packets carry 6 frames; read as a sample it would say 44250 Hz).
    std::vector<int> length(128, 36);
    for (int p = 0; p < 10; p++) length[p] = 0;
    ReapWindow(0, {0}, length);
    EXPECT_FALSE(g_answering_started);
    EXPECT_EQ(g_feedback_smoothed, 44100.0) << "a partial window moves nothing";
    EXPECT_EQ(g_convergence_count, 0);
    EXPECT_EQ(g_diag_feedback_empty_reaps, emptyBefore + 1) << "a skipped window is counted";

    // Window 1: all packets good but one has an error status: still not a full window.
    std::vector<int> status(128, 0);
    status[100] = -71;
    ReapWindow(1, status, {36});
    EXPECT_FALSE(g_answering_started);
    EXPECT_EQ(g_feedback_smoothed, 44100.0);
    EXPECT_EQ(g_convergence_count, 0);

    // Window 2: every packet good and non-empty (5.5 frames on average): sampling starts here, at 44000 Hz.
    length.assign(128, 30);
    for (int p = 1; p < 128; p += 2) length[p] = 36;
    ReapWindow(2, {0}, length);
    EXPECT_TRUE(g_answering_started);
    EXPECT_NEAR(g_feedback_smoothed, 0.99 * 44100.0 + 0.01 * 44000.0, 1e-9);
    EXPECT_EQ(g_convergence_count, 1);
}

// Octave discovery is forced off in this mode whatever the permission flag says: no lock, no shift, and the
// diagnostics read "not permitted".
TEST_F(AnsweringStreamTest, DiscoveryIsForcedOffAndNeverLocksAShift) {
    ASSERT_TRUE(Arm(48000, 8000, 8, 6, 48, /*discoveryPermitted=*/true));
    EXPECT_TRUE(g_feedback_discovery_permitted) << "the flag itself is untouched; the mode wins over it";
    EXPECT_EQ(g_feedback_discovery, kFeedbackDiscoveryNotPermitted);
    jlong diag[64] = {0};
    FillDiagnosticsArrayLocked(diag, 64);
    EXPECT_EQ(diag[kDiagFeedbackDiscoveryState], kFeedbackDiscoveryNotPermitted);
    EXPECT_EQ(diag[kDiagFeedbackShift], 0);

    // A device that reports half the rate: an explicit sample of it would lock shift 1 under permission.
    CaptureDevice device(24000.0, 8000, 6);
    for (int u = 0; u < 20; u++) ReapDeviceWindow(u, device);
    EXPECT_EQ(g_feedback_discovery, kFeedbackDiscoveryNotPermitted);
    EXPECT_EQ(g_feedback_shift, 0);
    EXPECT_EQ(g_feedback_shift_factor, 1.0);
    EXPECT_EQ(g_convergence_count, 0) << "an out-of-band rate earns no credit";
    EXPECT_EQ(g_feedback_anomaly_streak, 0) << "a capture window outside its band moves no streak";
    EXPECT_EQ(g_diag_feedback_anomalies, 20);
}

// The 3 and 4 byte width gate belongs to explicit samples: a capture packet is whole frames of any size, and a
// frame size other than 3 or 4 bytes is read by its length, not turned away as a malformed arrival.
TEST_F(AnsweringStreamTest, WidthGateDoesNotApplyToCapturePackets) {
    ASSERT_TRUE(Arm(48000, 8000, 8, 6, 48));
    ReapWindow(0, {0}, {12});   // two 6-byte frames per packet: 16000 Hz, outside the capture band
    EXPECT_EQ(g_feedback_anomaly_streak, 0) << "a capture window outside its band is counted and moves no streak";
    EXPECT_EQ(g_diag_feedback_anomalies, 1) << "it reached the band test, not the width gate";
    EXPECT_FALSE(g_answering_started);

    // The same 12 bytes as an explicit arrival is a delivery fault: counted, the streak unmoved.
    ClearDrain();
    std::vector<uint8_t> twelve(12, 0);
    const int streak = g_feedback_anomaly_streak;
    ProcessFeedbackSampleLocked(0, 12, twelve.data());
    EXPECT_EQ(g_feedback_anomaly_streak, streak);
    EXPECT_EQ(g_diag_feedback_anomalies, 2);
}

// Index 37 of the diagnostics array carries the cause: 0 for no source, 1 armed, 2 alt refused, 3 allocation
// failed, 4 capture submit refused. The array is one longer than it was, and a buffer of the old length is
// refused untouched.
TEST_F(AnsweringStreamTest, DiagnosticsCarryTheCauseCodeAtIndex37) {
    EXPECT_EQ(kDiagAnsweringCause, 37);
    EXPECT_EQ(kDiagArrayLength, 38);
    EXPECT_EQ(kAnsweringOff, 0);
    EXPECT_EQ(kAnsweringArmed, 1);
    EXPECT_EQ(kAnsweringAltRefused, 2);
    EXPECT_EQ(kAnsweringAllocFailed, 3);
    EXPECT_EQ(kAnsweringSubmitRefused, 4);

    jlong diag[64] = {0};
    explicit_path::PrimeSizer(48000, 8000, 8, 1 << 16, false);
    FillDiagnosticsArrayLocked(diag, 64);
    EXPECT_EQ(diag[kDiagAnsweringCause], 0) << "a session without a source";

    ASSERT_TRUE(Arm(48000, 8000, 8, 6, 48));
    FillDiagnosticsArrayLocked(diag, 64);
    EXPECT_EQ(diag[kDiagAnsweringCause], 1) << "armed";
    EXPECT_EQ(diag[kDiagFeedbackActive], 1);

    // The first refused capture submit: cause 4.
    g_mock_usb.refuseSubmit = true;
    ReapWindow(0, {0}, {36});
    FillDiagnosticsArrayLocked(diag, 64);
    EXPECT_EQ(diag[kDiagAnsweringCause], 4) << "capture submit refused";

    // The slots could not be allocated: cause 3, mode off.
    ClearDrain();
    explicit_path::PrimeSizer(48000, 8000, 8, 1 << 16, false);
    ASSERT_FALSE(ArmDrain(48000, 8000, 0x7fffffff, 6, 0x82));
    FillDiagnosticsArrayLocked(diag, 64);
    EXPECT_EQ(diag[kDiagAnsweringCause], 3) << "allocation failed";

    // The per-open reset returns the cause to 0.
    ResetAnsweringStateLocked();
    FillDiagnosticsArrayLocked(diag, 64);
    EXPECT_EQ(diag[kDiagAnsweringCause], 0);

    jlong shortBuf[kDiagArrayLength - 1];
    for (auto& v : shortBuf) v = 77;
    FillDiagnosticsArrayLocked(shortBuf, kDiagArrayLength - 1);
    for (auto v : shortBuf) EXPECT_EQ(v, 77);
}

// The first refused capture submit disarms the mode for the rest of the open: nothing is resubmitted afterwards,
// the cause is 4, the trust state is cleared and the sizer is back on nominal sizing.
TEST_F(AnsweringStreamTest, FirstRefusedCaptureSubmitDisarmsAndTheSizerReturnsToNominal) {
    ASSERT_TRUE(Arm(48000, 8000, 8, 6, 48));
    CaptureDevice device(48062.5, 8000, 6);
    for (int u = 0; u < 64; u++) ReapDeviceWindow(u, device);
    ASSERT_TRUE(g_feedback_trusted);
    EXPECT_GT(Sum(OutSizes(128 * 50)) / 8, 6LL * 128 * 50) << "trusted: the capture rate is followed";
    const int submitsBefore = g_mock_usb.submits;
    ASSERT_GT(submitsBefore, 0) << "while armed, each reaped window is resubmitted";

    g_mock_usb.refuseSubmit = true;
    g_diag_feedback_last_errno = 0;
    ReapDeviceWindow(64, device);
    EXPECT_FALSE(g_answering_mode);
    EXPECT_EQ(g_answering_cause, kAnsweringSubmitRefused);
    EXPECT_EQ(g_diag_feedback_last_errno, EINVAL);
    EXPECT_FALSE(g_feedback_trusted) << "the trust the capture rate had earned is gone";
    EXPECT_EQ(g_convergence_count, 0);
    for (int len : OutSizes(300)) EXPECT_EQ(len, 48) << "nominal sizing again";

    // Nothing is resubmitted afterwards, by the reap path or by the pending-submit sweep, and no further window is
    // sampled. The refused submit is not tried again.
    g_mock_usb.refuseSubmit = false;
    g_diag_feedback_last_errno = 0;
    const long long reapedBefore = g_diag_feedback_reaped;
    ReapDeviceWindow(65, device);
    SubmitPendingFeedbackUrbs(fd_);
    EXPECT_EQ(g_mock_usb.submits, submitsBefore);
    EXPECT_EQ(g_diag_feedback_last_errno, 0);
    EXPECT_EQ(g_diag_feedback_reaped, reapedBefore + 1) << "a completed window is still accounted";
    EXPECT_EQ(g_convergence_count, 0) << "no sample after the disarm";
    EXPECT_FALSE(g_feedback_trusted);
    EXPECT_EQ(g_answering_cause, kAnsweringSubmitRefused);
}

// A refused capture submit at the open's own submit sweep disarms the same way, after one attempt.
TEST_F(AnsweringStreamTest, RefusedFirstSubmitSweepDisarmsAfterOneAttempt) {
    ASSERT_TRUE(Arm(48000, 8000, 8, 6, 48));
    g_mock_usb.refuseSubmit = true;
    SubmitPendingFeedbackUrbs(fd_);
    EXPECT_FALSE(g_answering_mode);
    EXPECT_EQ(g_answering_cause, kAnsweringSubmitRefused);
    g_mock_usb.refuseSubmit = false;
    SubmitPendingFeedbackUrbs(fd_);
    EXPECT_EQ(g_mock_usb.submits, 0) << "a disarmed capture slot is never submitted";
    for (int i = 0; i < kFeedbackQueueDepth; i++) EXPECT_FALSE(g_feedback_slots[i].submitted);
}

// A slot whose URB is still with the kernel at teardown keeps its URB and its buffer, both leaked together. The
// next open's drain init takes fresh allocations and never frees or reuses the retained ones.
TEST_F(AnsweringStreamTest, RetainedSlotKeepsItsUrbAndBufferAcrossTheNextInit) {
    ASSERT_TRUE(Arm(48000, 8000, 8, 6, 48));
    usbdevfs_urb* retainedUrb = g_feedback_slots[0].urb;
    unsigned char* retainedBuffer = g_feedback_slots[0].heap_buffer;
    ASSERT_NE(retainedUrb, nullptr);
    ASSERT_NE(retainedBuffer, nullptr);
    const size_t bufferLength = 128 * 48;
    memset(retainedBuffer, 0xA5, bufferLength);
    retainedUrb->endpoint = 0x82;
    g_feedback_slots[0].submitted = true;

    TeardownFeedbackDrainLocked(-1);
    EXPECT_TRUE(g_feedback_drain_active) << "a retained slot keeps the drain reported as kernel-owned";
    EXPECT_EQ(g_feedback_slots[0].urb, retainedUrb) << "the retained slot still resolves its URB";
    EXPECT_TRUE(g_feedback_slots[0].submitted);
    EXPECT_EQ(g_feedback_slots[0].heap_buffer, retainedBuffer) << "the retained slot keeps its buffer pointer as its identity";
    for (int i = 1; i < kFeedbackQueueDepth; i++) EXPECT_EQ(g_feedback_slots[i].urb, nullptr) << "reaped slots are freed";

    // The next open builds a drain again.
    ResetAnsweringStateLocked();
    ASSERT_TRUE(ArmDrain(48000, 8000, 48, 6, 0x82));
    for (int i = 0; i < kFeedbackQueueDepth; i++) {
        EXPECT_NE(g_feedback_slots[i].urb, retainedUrb) << "slot " << i << " reuses the retained URB";
        EXPECT_NE(g_feedback_slots[i].heap_buffer, retainedBuffer) << "slot " << i << " reuses the retained buffer";
    }
    EXPECT_EQ(retainedUrb->endpoint, 0x82) << "the retained URB is still valid memory";
    for (size_t i = 0; i < bufferLength; i++) {
        ASSERT_EQ(retainedBuffer[i], 0xA5) << "the retained buffer was freed or reused at byte " << i;
    }
    free(retainedUrb);
    free(retainedBuffer);
}

// The real quiesce and teardown on a closed descriptor (every ioctl fails): the capture slots the kernel has not
// completed stay retained with their URB and buffer, nothing outstanding is freed, the slot keeps its buffer
// pointer, and the capture interface is released from the held state.
TEST_F(AnsweringStreamTest, RealTeardownRetainsOutstandingCaptureSlotsAndFreesNothingOutstanding) {
    ASSERT_TRUE(Arm(48000, 8000, 8, 6, 48));
    ASSERT_GE(g_capture_interface, 0);
    usbdevfs_urb* urbs[kFeedbackQueueDepth];
    unsigned char* buffers[kFeedbackQueueDepth];
    for (int i = 0; i < kFeedbackQueueDepth; i++) {
        urbs[i] = g_feedback_slots[i].urb;
        buffers[i] = g_feedback_slots[i].heap_buffer;
        memset(buffers[i], 0x5A, 128 * 48);
        g_feedback_slots[i].submitted = true;
    }

    TestHarness_QuiesceAndTeardownAnswering();

    EXPECT_EQ(g_capture_interface, -1) << "the capture interface is no longer held after the quiesce";
    EXPECT_TRUE(g_feedback_drain_active) << "retained slots keep the drain reported as kernel-owned";
    for (int i = 0; i < kFeedbackQueueDepth; i++) {
        EXPECT_EQ(g_feedback_slots[i].urb, urbs[i]) << "slot " << i << " keeps its URB";
        EXPECT_TRUE(g_feedback_slots[i].submitted) << "slot " << i;
        EXPECT_EQ(g_feedback_slots[i].heap_buffer, buffers[i]) << "slot " << i << " keeps its buffer pointer as its identity";
        EXPECT_EQ(buffers[i][0], 0x5A) << "slot " << i << " buffer still valid";
        EXPECT_EQ(buffers[i][128 * 48 - 1], 0x5A) << "slot " << i << " buffer still valid";
        EXPECT_EQ(urbs[i]->endpoint, 0x82) << "slot " << i << " URB still valid";
    }
    // The retained memory is this test's to release now.
    for (int i = 0; i < kFeedbackQueueDepth; i++) {
        free(urbs[i]);
        free(buffers[i]);
        g_feedback_slots[i].urb = nullptr;
        g_feedback_slots[i].heap_buffer = nullptr;
        g_feedback_slots[i].submitted = false;
    }
}

// A retained capture slot that the kernel completes later is reaped as a capture completion, never as an explicit
// sample: with the mode no longer armed nothing enters the trust body, nothing is resubmitted, the explicit decode
// is not reached, and the URB and its buffer stay allocated. The next real teardown, with the slot now reaped,
// frees both.
TEST_F(AnsweringStreamTest, LateReapOfARetainedCaptureSlotIsInertAndTheNextTeardownFreesIt) {
    ASSERT_TRUE(Arm(48000, 8000, 8, 6, 48));
    usbdevfs_urb* urb = g_feedback_slots[0].urb;
    unsigned char* buffer = g_feedback_slots[0].heap_buffer;
    memset(buffer, 0x3C, 128 * 48);
    g_feedback_slots[0].submitted = true;   // the only slot the kernel still holds

    TestHarness_QuiesceAndTeardownAnswering();
    ASSERT_TRUE(g_feedback_drain_active) << "a retained slot keeps the drain reported as kernel-owned";
    ASSERT_EQ(g_feedback_slots[0].urb, urb);
    ASSERT_EQ(g_feedback_slots[0].heap_buffer, buffer);
    for (int i = 1; i < kFeedbackQueueDepth; i++) ASSERT_EQ(g_feedback_slots[i].urb, nullptr) << "reaped slots were freed";

    // The transport reset disarms the mode after the teardown.
    ResetAnsweringStateLocked();
    ASSERT_FALSE(g_answering_mode);

    // The kernel completes the retained URB late: a full window of 36-byte packets (48000 Hz, in band).
    for (int p = 0; p < 128; p++) {
        urb->iso_frame_desc[p].status = 0;
        urb->iso_frame_desc[p].actual_length = 36;
    }
    const int convergence = g_convergence_count;
    const double smoothed = g_feedback_smoothed;
    const long long anomalies = g_diag_feedback_anomalies;
    const long long emptyReaps = g_diag_feedback_empty_reaps;
    const int widthArrived = g_diag_feedback_width_arrived;
    const int submits = g_mock_usb.submits;
    const long long reaped = g_diag_feedback_reaped;
    ProcessReapedFeedbackUrb(urb, fd_);

    EXPECT_EQ(g_diag_feedback_reaped, reaped + 1) << "the completion is accounted";
    EXPECT_FALSE(g_feedback_slots[0].submitted);
    EXPECT_EQ(g_convergence_count, convergence) << "no sample entered the trust body";
    EXPECT_EQ(g_feedback_smoothed, smoothed);
    EXPECT_FALSE(g_feedback_trusted);
    EXPECT_EQ(g_diag_feedback_anomalies, anomalies) << "not read as an explicit sample either";
    EXPECT_EQ(g_diag_feedback_empty_reaps, emptyReaps);
    EXPECT_EQ(g_diag_feedback_width_arrived, widthArrived) << "the explicit decode was not reached";
    EXPECT_EQ(g_mock_usb.submits, submits) << "no resubmit";
    EXPECT_FALSE(g_answering_started);
    ASSERT_EQ(g_feedback_slots[0].urb, urb) << "the URB is still allocated";
    ASSERT_EQ(g_feedback_slots[0].heap_buffer, buffer) << "the buffer is still allocated";
    EXPECT_EQ(urb->endpoint, 0x82);
    EXPECT_EQ(buffer[0], 0x3C);
    EXPECT_EQ(buffer[128 * 48 - 1], 0x3C);

    // The slot is now reaped: the next real teardown frees both and the drain is no longer active.
    TestHarness_QuiesceAndTeardownAnswering();
    EXPECT_EQ(g_feedback_slots[0].urb, nullptr);
    EXPECT_EQ(g_feedback_slots[0].heap_buffer, nullptr);
    EXPECT_FALSE(g_feedback_drain_active);
}

// Slots the kernel has completed are freed by the real teardown, and the drain is then no longer reported active.
TEST_F(AnsweringStreamTest, RealTeardownFreesCompletedCaptureSlots) {
    ASSERT_TRUE(Arm(48000, 8000, 8, 6, 48));
    TestHarness_QuiesceAndTeardownAnswering();
    EXPECT_FALSE(g_feedback_drain_active);
    for (int i = 0; i < kFeedbackQueueDepth; i++) {
        EXPECT_EQ(g_feedback_slots[i].urb, nullptr);
        EXPECT_EQ(g_feedback_slots[i].heap_buffer, nullptr);
    }
}

// The partial-open cleanup quiesces the held capture interface (alt 0 is selected on it), tears the drain down
// and resets the whole answering state.
TEST_F(AnsweringStreamTest, PartialOpenCleanupQuiescesAndResetsTheAnsweringState) {
    ASSERT_TRUE(Arm(48000, 8000, 8, 6, 48));
    g_answering_cause = kAnsweringSubmitRefused;   // as if disarmed mid-open: the interface is still held
    g_answering_mode = false;
    ASSERT_GE(g_capture_interface, 0);

    CleanupPartialOpenLocked(-1, 1);

    EXPECT_EQ(g_capture_interface, -1);
    EXPECT_FALSE(g_answering_mode);
    EXPECT_EQ(g_answering_cause, kAnsweringOff);
    EXPECT_EQ(g_capture_endpoint_address, -1);
    EXPECT_EQ(g_capture_max_packet_size, 0);
    EXPECT_EQ(g_capture_bytes_per_frame, 0);
    EXPECT_FALSE(g_answering_started);
    EXPECT_FALSE(g_feedback_drain_active);
    for (int i = 0; i < kFeedbackQueueDepth; i++) EXPECT_EQ(g_feedback_slots[i].urb, nullptr);
}

// The per-open reset also releases slots that were staged but never committed to the drain.
TEST_F(AnsweringStreamTest, ResetClearsAStagedButUncommittedAllocation) {
    ASSERT_TRUE(StageAnsweringSlotsLocked(0x82, 48));
    EXPECT_TRUE(g_answering_stage.staged);
    ResetAnsweringStateLocked();
    EXPECT_FALSE(g_answering_stage.staged);
    for (int i = 0; i < kFeedbackQueueDepth; i++) {
        EXPECT_EQ(g_answering_stage.urbs[i], nullptr);
        EXPECT_EQ(g_answering_stage.buffers[i], nullptr);
    }
}

// An allocation failure leaves the drain slots as they were (the stage is separate), frees whatever was staged,
// names the cause, and the open carries on on today's sizing with no feedback drain.
TEST_F(AnsweringStreamTest, AllocationFailureLeavesTheSlotsAndTodaysSizing) {
    explicit_path::PrimeSizer(48000, 8000, 8, 1 << 16, false);
    usbdevfs_urb* before[kFeedbackQueueDepth];
    for (int i = 0; i < kFeedbackQueueDepth; i++) before[i] = g_feedback_slots[i].urb;

    // 128 packets of 2^31 - 1 bytes: no allocator grants it.
    EXPECT_FALSE(ArmDrain(48000, 8000, 0x7fffffff, 6, 0x82));
    EXPECT_FALSE(g_answering_mode);
    EXPECT_EQ(g_answering_cause, kAnsweringAllocFailed);
    EXPECT_FALSE(g_answering_stage.staged);
    EXPECT_FALSE(g_feedback_drain_active);
    for (int i = 0; i < kFeedbackQueueDepth; i++) {
        EXPECT_EQ(g_feedback_slots[i].urb, before[i]) << "a failed arming leaves slot " << i << " exactly as it was";
    }
    EXPECT_EQ(g_feedback_discovery, kFeedbackDiscoveryNotPermitted);
    EXPECT_FALSE(g_feedback_trusted);
    for (int len : OutSizes(100)) EXPECT_EQ(len, 48);
}

// A session without a source never enters the capture reading: the per-open state of the mode is inert and a
// reaped explicit slot goes through the explicit path, keeping its own first-sample seed.
TEST_F(AnsweringStreamTest, SessionWithoutSourceNeverReadsTheCaptureWay) {
    explicit_path::PrimeSizer(48000, 8000, 8, 1 << 16, false);
    g_feedback_endpoint_address = 0x81;
    g_endpoint_sync_type = 1;
    g_feedback_max_packet_size = 4;
    InitFeedbackDrainLocked();
    ASSERT_TRUE(g_feedback_drain_active);
    EXPECT_FALSE(g_answering_mode);
    EXPECT_EQ(g_answering_cause, kAnsweringOff);
    for (int i = 0; i < kFeedbackQueueDepth; i++) {
        EXPECT_EQ(g_feedback_slots[i].heap_buffer, nullptr);
        EXPECT_EQ(g_feedback_slots[i].urb->number_of_packets, 1);
        EXPECT_EQ(g_feedback_slots[i].urb->endpoint, 0x81);
    }
    auto& slot = g_feedback_slots[0];
    const std::vector<uint8_t> sample = explicit_path::Encode(48000.0 * 1.00005, 4);
    memcpy(slot.buffer, sample.data(), 4);
    slot.urb->iso_frame_desc[0].actual_length = 4;
    slot.urb->iso_frame_desc[0].status = 0;
    slot.submitted = true;
    ProcessReapedFeedbackUrb(slot.urb, fd_);
    EXPECT_EQ(g_convergence_count, 1);
    EXPECT_EQ(g_diag_feedback_width_arrived, 4);
    EXPECT_FALSE(g_answering_started);
    EXPECT_GT(g_feedback_smoothed, 48000.0 * 1.00004) << "an explicit slot seeds its smoothing from its first sample";
}
