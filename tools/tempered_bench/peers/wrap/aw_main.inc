// Shared body of the Airwindows wrappers (aw_dubsub.cpp, aw_point.cpp include the plugin's own two source files, then this). -I points at the fetched, untrusted source directory; the VST base class is the
// minimal stub in vst_stub/. Nothing from the plugin is edited, run as a script, or built through its own build files.
//
//   aw_wrap <in.f64> <out.f64> <sampleRate> <reps> <param0> [<param1> ...]
//   in/out: little-endian float64, interleaved stereo. Parameters are the plugin's 0..1 VST parameters, in order.
//   Prints "ns_per_frame_channel=<best of reps>" (the plugin's DSP alone, 1024-frame blocks, no I/O), or nothing when reps = 0.
#include <chrono>
#include <vector>
#include <algorithm>
#include <cstdio>





int main(int argc, char** argv) {
    if (argc < 6) { std::fprintf(stderr, "usage: aw_wrap in out fs reps p0 [p1...]\n"); return 2; }
    const char* inPath = argv[1];
    const char* outPath = argv[2];
    g_peer_sample_rate = std::atof(argv[3]);
    const int reps = std::atoi(argv[4]);
    std::FILE* fi = std::fopen(inPath, "rb");
    if (!fi) { std::fprintf(stderr, "cannot open input\n"); return 2; }
    std::fseek(fi, 0, SEEK_END);
    const long bytes = std::ftell(fi);
    std::fseek(fi, 0, SEEK_SET);
    const size_t frames = (size_t)bytes / (2 * sizeof(double));
    std::vector<double> inter(frames * 2);
    if (std::fread(inter.data(), sizeof(double), inter.size(), fi) != inter.size()) { std::fprintf(stderr, "short read\n"); return 2; }
    std::fclose(fi);
    std::vector<double> L(frames), R(frames), oL(frames), oR(frames);
    for (size_t i = 0; i < frames; ++i) { L[i] = inter[2 * i]; R[i] = inter[2 * i + 1]; }

    auto plug = createEffectInstance(nullptr);
    auto* fx = static_cast<PLUG_CLASS*>(plug);
    for (int a = 5; a < argc; ++a) fx->setParameter(a - 5, (float)std::atof(argv[a]));

    const size_t B = 1024;
    auto runOnce = [&](bool timed) {
        for (size_t at = 0; at < frames; at += B) {
            const size_t n = std::min(B, frames - at);
            double* in[2] = {L.data() + at, R.data() + at};
            double* out[2] = {oL.data() + at, oR.data() + at};
            fx->processDoubleReplacing(in, out, (VstInt32)n);
        }
        (void)timed;
    };
    runOnce(false);  // the output that is written: a fresh instance, the whole input
    for (size_t i = 0; i < frames; ++i) { inter[2 * i] = oL[i]; inter[2 * i + 1] = oR[i]; }
    std::FILE* fo = std::fopen(outPath, "wb");
    std::fwrite(inter.data(), sizeof(double), inter.size(), fo);
    std::fclose(fo);

    double best = 1e30;
    for (int r = 0; r < reps; ++r) {
        auto t0 = std::chrono::steady_clock::now();
        runOnce(true);
        auto t1 = std::chrono::steady_clock::now();
        best = std::min(best, std::chrono::duration<double, std::nano>(t1 - t0).count() / (double)(frames * 2));
    }
    if (reps > 0) std::printf("ns_per_frame_channel=%.4f\n", best);
    return 0;
}
