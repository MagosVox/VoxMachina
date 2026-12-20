# Tarnished Bronze — Assets

Three lossless WebPs at **1536×1024** (3:2 landscape, matching Auramite precedent).

- `tarnished_bronze_albedo.webp` — base color. Passthrough of `Ambients/Mirror.png` rev2 (the substrate target).
- `tarnished_bronze_normal.webp` — surface micro-geometry, height-from-luminance Sobel-derived from the albedo.
- `tarnished_bronze_roughness.webp` — grayscale roughness. Local std-dev of luminance: patina speckle = white (rough → diffuse scatter); clean brush zones = black (smooth → sharp specular).

The normal and roughness maps are derived deterministically from the albedo by `scripts/gen_bronze_maps.py`. To regenerate or tune (e.g. increase/decrease normal `strength`, adjust roughness window size or gamma), edit the script and re-run from repo root:

```
python scripts/gen_bronze_maps.py
```

Source image lives at `Ambients/Mirror.png` (1536×1024).
