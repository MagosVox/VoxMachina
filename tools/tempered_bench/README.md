# tempered_bench

The bench of the tempered stage.
It reads `D:\Music` in place, read-only, and writes only to `tools/tempered_bench/out/` (gitignored: it lists the library).
Run from the repository root; `pip install -r tools/tempered_bench/requirements.txt` first.

    python tools/tempered_bench/scan.py controls [--only 2,3,4,5]   # controls 2-5; non-zero exit on any FAIL
    python tools/tempered_bench/scan.py sample 5                    # timed scan of 5 varied FLACs -> out/sample.csv
    python tools/tempered_bench/scan.py scan                        # full library -> out/scan.csv + out/summary.json

Control 1 (tie to the Engine) needs a throwaway JVM driver over `LoudnessAccumulator`, never committed:
`scan.py export-golden C:\t\tf_ctrl` writes five raw float32 decodes and `manifest.txt`; the driver writes
`jvm_results.txt` (`<file> <lufs> <dbtp>` per line); `scan.py check-golden C:\t\tf_ctrl\jvm_results.txt --freeze`
compares (±0.05) and freezes `golden_vectors.json`. Delete the raw files afterwards.

`measure.py` holds the arithmetic (a port of `LoudnessAccumulator.kt`, plus `B_t`, the band levels, `P_low` and the
punch descriptors over the same surviving blocks); `controls.py` the controls. Common options: `--workers N` (cap 8),
`--library PATH`. A failed control halts the scan: report it, never tune it.

**The renderer and fit.** `render.py` mirrors the stage host-side (first-order
parallel shelf, synthesis through the phase-halving divider and its Butterworth post-filter (`phase_halver.py`; the elliptic reference stays in `render.synth_filters` for `stepg.py`), the clamped shaper, the per-track cap) in the product's order:
`H_eff`, then the stage, then the normalisation gain from the file as measured (`out/scan.csv`), with the Engine's boost
refusal (`GainSourceCascade`). Never limited: a clipped render is reported, never repaired. Workers pin numpy to one thread.

    python tools/tempered_bench/render.py controls    # renderer controls R1-R4 -> out/render_controls.json; non-zero exit on FAIL
    python tools/tempered_bench/render.py fit         # fit (η on 50 records, T, X, f_T, G_max, H_req(1)) -> out/fit.json (~2 min)
    python tools/tempered_bench/render.py sitting1    # 40 excerpts x 2, condition U -> C:\t\tempered_ab\sitting1\ (+ ratings.csv,
                                                      # instructions.txt); the key -> out/sitting1_key.json only (~1 min)

**Tier 2's phase-halving divider.** `phase_halver.py` is the reference of the production units (source
band, all-pass quadrature pair, phase-halving divider, Butterworth post-filter, the composite fronts' gate) that the golden
generators, `render.synth` and the rate-term bench import; `allpass_pair.py` derives the pair's break frequencies (a
deterministic minimax, no random seed; `--check` re-measures the pinned values at every family rate); `eps_a_bench.py`
measures the divider's rate term ε_A (the 8 listening inputs under `C:/t/listen/in` only; never `D:\Music`; about 2 minutes).
Run with `python -I -X utf8`:

    python -I -X utf8 tools/tempered_bench/allpass_pair.py [--check]
    python -I -X utf8 tools/tempered_bench/eps_a_bench.py [--no-wav] [--wav-seconds 8]
    python -I -X utf8 tools/tempered_bench/g1_golden.py app/src/test/resources/tempered/g1_golden_vectors.json
    python -I -X utf8 tools/tempered_bench/g3a_golden.py app/src/test/resources/tempered/g3a_golden_vectors.json
    python -I -X utf8 tools/tempered_bench/g3b_golden.py app/src/test/resources/tempered/g3b_golden_vectors.json
