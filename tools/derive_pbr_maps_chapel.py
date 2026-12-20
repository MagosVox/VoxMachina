# Vox Machina
# Copyright (C) 2026 MagosVox
#
# This file is part of Vox Machina. Vox Machina is free software: you can
# redistribute it and/or modify it under the terms of the GNU General
# Public License, version 3 only, as published by the Free Software
# Foundation, with the additional terms and the additional permission in
# ADDITIONAL-TERMS.md.
#
# Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
# warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
# GNU General Public License for more details.
#
# SPDX-License-Identifier: GPL-3.0-only

"""
Derive 3 PBR textures for the stained-glass chapel surface.

Outputs (to tools/bake_staging/):
  - stained_glass_cell_normal.webp     (512x512 RGB)   tileable cathedral-glass surface
  - stained_glass_cell_roughness.webp  (512x512 L)     complement of normal Z
  - stained_glass_lead_normal.webp     (720x1008 RGB)  unit-space aspect 1:1.4

Reference renders (to tools/bake_staging/references/):
  - reference_render_cell_oblique.png   (512x512)
  - reference_render_cell_frontal.png   (512x512)
  - reference_render_cell_raking.png    (512x512)
  - reference_render_lead_oblique.png   (720x1008)

Lead-network polyline geometry transcribed from
app/src/main/java/com/voxmachinaaudio/player/ui/components/AmbientStyleStainedGlass.kt
(STAINED_GLASS_CELLS + STAINED_GLASS_ADJACENCY, ~line 138+).

Deps: Pillow, numpy. Reproducible via numpy.random.RandomState(seed=0).
"""
from __future__ import annotations

import os
from typing import List, Tuple

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
STAGING = os.path.join(HERE, "bake_staging")
REFS = os.path.join(STAGING, "references")
os.makedirs(STAGING, exist_ok=True)
os.makedirs(REFS, exist_ok=True)

CELL_PATH_NORMAL = os.path.join(STAGING, "stained_glass_cell_normal.webp")
CELL_PATH_ROUGH = os.path.join(STAGING, "stained_glass_cell_roughness.webp")
LEAD_PATH_NORMAL = os.path.join(STAGING, "stained_glass_lead_normal.webp")

REF_CELL_OBLIQUE = os.path.join(REFS, "reference_render_cell_oblique.png")
REF_CELL_FRONTAL = os.path.join(REFS, "reference_render_cell_frontal.png")
REF_CELL_RAKING = os.path.join(REFS, "reference_render_cell_raking.png")
REF_LEAD_OBLIQUE = os.path.join(REFS, "reference_render_lead_oblique.png")

RNG = np.random.RandomState(seed=0)


# ===========================================================================
# Cell substrate bake (512x512, tileable)
# ===========================================================================
CELL_SIZE = 512


def _smooth_step(t: np.ndarray) -> np.ndarray:
    # Quintic smoothstep for value noise — 6t^5 - 15t^4 + 10t^3.
    return t * t * t * (t * (t * 6.0 - 15.0) + 10.0)


def _tileable_value_noise(size: int, freq: int, rng: np.random.RandomState) -> np.ndarray:
    """Tileable value noise. Grid `freq x freq`, bilinear-smoothstep interpolated."""
    # Grid of random values with wrap (freq+1 wraps to grid[0]).
    grid = rng.random_sample((freq, freq)).astype(np.float64)

    # Coords in [0, freq) — wrap arithmetic via modulo keeps tile seamless.
    coords = np.linspace(0.0, freq, size, endpoint=False)
    xi = np.floor(coords).astype(np.int32) % freq
    xf = coords - np.floor(coords)
    xi1 = (xi + 1) % freq

    yi = xi  # square texture
    yf = xf
    yi1 = xi1

    sx = _smooth_step(xf)
    sy = _smooth_step(yf)

    # gather
    g00 = grid[np.ix_(yi, xi)]
    g10 = grid[np.ix_(yi, xi1)]
    g01 = grid[np.ix_(yi1, xi)]
    g11 = grid[np.ix_(yi1, xi1)]

    ix0 = g00 * (1 - sx)[None, :] + g10 * sx[None, :]
    ix1 = g01 * (1 - sx)[None, :] + g11 * sx[None, :]
    return (ix0 * (1 - sy)[:, None] + ix1 * sy[:, None]).astype(np.float64)


def _fbm_tileable(size: int, base_freq: int, octaves: int, rng: np.random.RandomState) -> np.ndarray:
    """Fractal Brownian Motion built from tileable value noise."""
    h = np.zeros((size, size), dtype=np.float64)
    amp_sum = 0.0
    amp = 1.0
    freq = base_freq
    for _ in range(octaves):
        seed = rng.randint(0, 2**31 - 1)
        sub_rng = np.random.RandomState(seed)
        h += amp * _tileable_value_noise(size, freq, sub_rng)
        amp_sum += amp
        amp *= 0.5
        freq *= 2
    h /= max(amp_sum, 1e-9)
    # normalize to [0, 1]
    h = (h - h.min()) / max(h.max() - h.min(), 1e-9)
    return h


def _add_bubbles(height: np.ndarray, rng: np.random.RandomState) -> Tuple[np.ndarray, int]:
    """Add ~0.5 bubble per 100 px^2 — inverse-paraboloid bumps (negative deflection so
    the bubble reads as a raised lens of glass)."""
    size = height.shape[0]
    target_density = 0.5 / (100.0 * 100.0)  # bubbles per pixel^2
    n_bubbles = int(target_density * size * size)
    # Light bias upward — gives plenty for the 512x512 default (~13).
    n_bubbles = max(n_bubbles, 14)

    yy, xx = np.mgrid[0:size, 0:size].astype(np.float64)
    for _ in range(n_bubbles):
        cx = rng.uniform(0, size)
        cy = rng.uniform(0, size)
        r = rng.uniform(5.0, 20.0)
        amp = rng.uniform(0.18, 0.32)
        # Wrap-aware distance for tileability: take min across 9 tile offsets.
        dx = xx - cx
        dy = yy - cy
        dx = np.minimum(np.abs(dx), size - np.abs(dx))
        dy = np.minimum(np.abs(dy), size - np.abs(dy))
        d2 = dx * dx + dy * dy
        mask = d2 < (r * r)
        # Inverse paraboloid: bump height = amp * (1 - d^2 / r^2).
        bump = np.zeros_like(height)
        bump[mask] = amp * (1.0 - d2[mask] / (r * r))
        # Soften via gaussian-like falloff at edge — already smooth via paraboloid.
        height = height + bump
    return height, n_bubbles


def _add_directional_wave(height: np.ndarray) -> np.ndarray:
    """Gentle hand-rolled glass vertical pull texture: low-frequency sinusoid along Y."""
    size = height.shape[0]
    y = np.linspace(0.0, 2.0 * np.pi * 3.0, size, endpoint=False)  # 3 cycles vertically
    wave = 0.08 * np.sin(y)  # gentle amplitude
    return height + wave[:, None]  # broadcast across columns (vertical pull)


def _heightmap_to_normal(height: np.ndarray) -> np.ndarray:
    """Sobel-style gradient via np.gradient; produces unit-vector normals in RGB-encoded [0,255]."""
    # Wrap-aware gradient for tileability.
    h_padded = np.pad(height, 1, mode="wrap")
    dy = (h_padded[2:, 1:-1] - h_padded[:-2, 1:-1]) * 0.5
    dx = (h_padded[1:-1, 2:] - h_padded[1:-1, :-2]) * 0.5
    # Scale gradients so normals lean appreciably — empirical multiplier.
    # Set to 80.0, not 8.0: at 8.0 the heightmap delta of ~0.74 across
    # 512 pixels (gradient ~0.0014/px) produced effectively-flat normals
    # (mean_nz=0.9987). Cathedral glass needs visible per-pixel tilt for the BRDF
    # to register — pushing gradient scale up brings mean_nz into the 0.85-0.92
    # range and frac(nz>=0.7) below 100% (i.e., real surface variation).
    grad_scale = 80.0
    dx *= grad_scale
    dy *= grad_scale
    nz = np.ones_like(dx)
    nx = -dx
    ny = -dy
    norm = np.sqrt(nx * nx + ny * ny + nz * nz)
    nx /= norm
    ny /= norm
    nz /= norm
    return np.stack([nx, ny, nz], axis=-1)  # shape (H, W, 3) in [-1, 1]


def bake_cell_maps() -> Tuple[np.ndarray, np.ndarray, int]:
    print("[cell] Building heightmap...")
    base = _fbm_tileable(CELL_SIZE, base_freq=4, octaves=5, rng=RNG)  # rippled seediness
    # scale base to be a modest contributor
    base = (base - 0.5) * 0.6
    base, n_bubbles = _add_bubbles(base, RNG)
    base = _add_directional_wave(base)

    print(f"[cell] Heightmap: range=[{base.min():.3f}, {base.max():.3f}], n_bubbles={n_bubbles}")

    normal = _heightmap_to_normal(base)  # [-1, 1] vectors
    nz = normal[..., 2]
    mean_nz = float(np.mean(nz))
    frac_dominant = float(np.mean(nz >= 0.7))
    print(f"[cell] mean(normal_z) = {mean_nz:.4f}")
    print(f"[cell] fraction(normal_z >= 0.7) = {frac_dominant:.4f}")

    normal_rgb = np.clip((normal + 1.0) * 0.5 * 255.0, 0, 255).astype(np.uint8)
    Image.fromarray(normal_rgb, mode="RGB").save(CELL_PATH_NORMAL, format="WEBP", lossless=True, method=6)
    print(f"[cell] Wrote {CELL_PATH_NORMAL} ({os.path.getsize(CELL_PATH_NORMAL)} bytes)")

    # Roughness: complement of normal Z + jitter, clamp [0.2, 0.7].
    # Jitter amplitude tuned to hit target std~0.15: nz alone has very low std
    # once gradient scale is dialed in, so the jitter dominates roughness spread.
    # Add a low-freq blotchy term so neighbor pixels aren't independent (matches
    # how hand-rolled glass has zones of varied gloss, not per-pixel white noise).
    blotch = _fbm_tileable(CELL_SIZE, base_freq=6, octaves=3, rng=RNG)
    blotch = (blotch - 0.5) * 2.0   # [-1, 1]
    jitter = (RNG.random_sample(nz.shape) - 0.5) * 0.3
    roughness = 1.0 - 0.6 * nz + 0.25 * blotch + 0.15 * jitter
    roughness = np.clip(roughness, 0.2, 0.7)
    mean_r = float(np.mean(roughness))
    std_r = float(np.std(roughness))
    print(f"[cell] mean(roughness) = {mean_r:.4f}")
    print(f"[cell] std(roughness)  = {std_r:.4f}")
    rough_byte = np.clip(roughness * 255.0, 0, 255).astype(np.uint8)
    Image.fromarray(rough_byte, mode="L").save(CELL_PATH_ROUGH, format="WEBP", lossless=True, method=6)
    print(f"[cell] Wrote {CELL_PATH_ROUGH} ({os.path.getsize(CELL_PATH_ROUGH)} bytes)")

    return normal, roughness, n_bubbles


# ===========================================================================
# Lead-network bake (720 x 1008, unit-space aspect 1:1.4)
# ===========================================================================
LEAD_W = 720
LEAD_H = 1008  # = 720 * 1.4
LEAD_RADIUS_UNIT = 0.008  # half-cylinder radius in unit-x space. At 0.005 the bevel cross-section read as flat 2D ink rather than rolled metal; 0.008 gives a visible bevel face.

# Cell vertex transcription from AmbientStyleProcedural.kt, STAINED_GLASS_CELLS,
# coords in unit-space: x in [0, 1], y in [0, 1.4].
STAINED_GLASS_CELLS: List[List[Tuple[float, float]]] = [
    # 0
    [(0.000000, 0.650556), (0.000000, 0.449811), (0.356936, 0.468214), (0.369306, 0.538406), (0.299909, 0.681120)],
    # 1
    [(0.246287, 0.000000), (0.514739, 0.000000), (0.513237, 0.124793), (0.375691, 0.233579), (0.256077, 0.113165)],
    # 2
    [(0.000000, 0.000000), (0.246287, 0.000000), (0.256077, 0.113165), (0.000000, 0.279221)],
    # 3
    [(0.000000, 0.301268), (0.368267, 0.314727), (0.388736, 0.370964), (0.356936, 0.468214), (0.000000, 0.449811)],
    # 4
    [(0.514739, 0.000000), (0.934662, 0.000000), (0.728551, 0.223764), (0.675610, 0.226677), (0.513237, 0.124793)],
    # 5
    [(0.375691, 0.233579), (0.513237, 0.124793), (0.675610, 0.226677), (0.552171, 0.375108), (0.388736, 0.370964), (0.368267, 0.314727)],
    # 6
    [(0.000000, 0.279221), (0.256077, 0.113165), (0.375691, 0.233579), (0.368267, 0.314727), (0.000000, 0.301268)],
    # 7
    [(0.356936, 0.468214), (0.388736, 0.370964), (0.552171, 0.375108), (0.628976, 0.475120), (0.585243, 0.602122), (0.369306, 0.538406)],
    # 8
    [(0.369306, 0.538406), (0.585243, 0.602122), (0.656137, 0.737808), (0.627382, 0.836133), (0.445699, 0.890318), (0.370397, 0.838144), (0.299909, 0.681120)],
    # 9
    [(0.728551, 0.223764), (0.934662, 0.000000), (1.000000, 0.000000), (1.000000, 0.544637), (0.973210, 0.543012), (0.808885, 0.430301)],
    # 10
    [(0.628976, 0.475120), (0.808885, 0.430301), (0.973210, 0.543012), (0.656137, 0.737808), (0.585243, 0.602122)],
    # 11
    [(0.552171, 0.375108), (0.675610, 0.226677), (0.728551, 0.223764), (0.808885, 0.430301), (0.628976, 0.475120)],
    # 12
    [(0.656137, 0.737808), (0.973210, 0.543012), (1.000000, 0.544637), (1.000000, 1.024453), (0.818045, 1.013776), (0.627382, 0.836133)],
    # 13
    [(0.000000, 0.650556), (0.299909, 0.681120), (0.370397, 0.838144), (0.000000, 0.972694)],
    # 14
    [(0.445699, 0.890318), (0.627382, 0.836133), (0.818045, 1.013776), (0.511270, 1.398734), (0.394106, 1.136522)],
    # 15
    [(0.818045, 1.013776), (1.000000, 1.024453), (1.000000, 1.400000), (0.511232, 1.400000), (0.511270, 1.398734)],
    # 16
    [(0.000000, 1.400000), (0.000000, 1.075338), (0.394106, 1.136522), (0.511270, 1.398734), (0.511232, 1.400000)],
    # 17
    [(-0.000000, 0.972694), (0.370397, 0.838144), (0.445699, 0.890318), (0.394106, 1.136522), (0.000000, 1.075338)],
]

STAINED_GLASS_ADJACENCY = {
    0: {2, 3, 7, 8, 13},
    1: {2, 4, 5, 6},
    2: {0, 1, 3, 6, 13},
    3: {0, 2, 5, 6, 7},
    4: {1, 5, 9, 11},
    5: {1, 3, 4, 6, 7, 11},
    6: {1, 2, 3, 5},
    7: {0, 3, 5, 8, 10, 11},
    8: {0, 7, 10, 12, 13, 14, 17},
    9: {4, 10, 11, 12},
    10: {7, 8, 9, 11, 12},
    11: {4, 5, 7, 9, 10},
    12: {8, 9, 10, 14, 15},
    13: {0, 2, 8, 16, 17},
    14: {8, 12, 15, 16, 17},
    15: {12, 14, 16},
    16: {13, 14, 15, 17},
    17: {8, 13, 14, 16},
}

VTX_EPS = 0.001


def _vtx_eq(a: Tuple[float, float], b: Tuple[float, float]) -> bool:
    return abs(a[0] - b[0]) < VTX_EPS and abs(a[1] - b[1]) < VTX_EPS


def _shared_edge(cell_a: List[Tuple[float, float]], cell_b: List[Tuple[float, float]]) -> Tuple[Tuple[float, float], Tuple[float, float]] | None:
    """Find the 2 vertices that exist in both cells (epsilon-tolerant). Returns the segment or None."""
    shared: List[Tuple[float, float]] = []
    for va in cell_a:
        for vb in cell_b:
            if _vtx_eq(va, vb):
                shared.append(va)
                break
    if len(shared) >= 2:
        return shared[0], shared[1]
    return None


def _unique_edges() -> List[Tuple[Tuple[float, float], Tuple[float, float]]]:
    """Enumerate unique adjacency edges with i < j."""
    edges = []
    for i, neighbors in STAINED_GLASS_ADJACENCY.items():
        for j in neighbors:
            if i < j:
                seg = _shared_edge(STAINED_GLASS_CELLS[i], STAINED_GLASS_CELLS[j])
                if seg is not None:
                    edges.append(seg)
    return edges


def _dist_pt_segment(px: np.ndarray, py: np.ndarray, ax: float, ay: float, bx: float, by: float) -> Tuple[np.ndarray, np.ndarray, np.ndarray, np.ndarray]:
    """Vectorized perpendicular distance from each (px, py) to segment (a,b).
    Returns (dist, perp_x_dir, perp_y_dir, signed_perp) where perp_*_dir is the unit
    perpendicular direction in the half-plane containing each point."""
    abx = bx - ax
    aby = by - ay
    seg_len2 = abx * abx + aby * aby
    if seg_len2 < 1e-12:
        # degenerate
        dx = px - ax
        dy = py - ay
        d = np.sqrt(dx * dx + dy * dy)
        return d, np.zeros_like(d), np.zeros_like(d), d

    apx = px - ax
    apy = py - ay
    t = (apx * abx + apy * aby) / seg_len2
    t_clamped = np.clip(t, 0.0, 1.0)
    closest_x = ax + t_clamped * abx
    closest_y = ay + t_clamped * aby
    dx = px - closest_x
    dy = py - closest_y
    dist = np.sqrt(dx * dx + dy * dy)

    # Perpendicular direction (sign tells which side of segment).
    # Edge tangent (unit): (abx, aby) / |ab|.
    seg_len = np.sqrt(seg_len2)
    tx = abx / seg_len
    ty = aby / seg_len
    # Right-hand perpendicular to tangent in 2D: (ty, -tx). Signed perp distance along this:
    signed_perp = apx * ty + apy * (-tx)
    # The unit perpendicular dir pointing from segment to point:
    safe_dist = np.where(dist > 1e-9, dist, 1.0)
    perp_dir_x = dx / safe_dist
    perp_dir_y = dy / safe_dist

    return dist, perp_dir_x, perp_dir_y, signed_perp


def bake_lead_normal() -> np.ndarray:
    print("[lead] Enumerating unique edges...")
    edges = _unique_edges()
    print(f"[lead] {len(edges)} unique edges found.")

    # Build coordinate grid in unit space.
    # pixel x in [0, LEAD_W), unit-x in [0, 1].
    # pixel y in [0, LEAD_H), unit-y in [0, 1.4].
    xs = (np.arange(LEAD_W) + 0.5) / LEAD_W            # (W,)  in [0, 1]
    ys = (np.arange(LEAD_H) + 0.5) / LEAD_H * 1.4      # (H,)  in [0, 1.4]
    PX, PY = np.meshgrid(xs, ys)  # (H, W)

    # For each pixel: nearest edge among all unique edges.
    min_dist = np.full((LEAD_H, LEAD_W), np.inf, dtype=np.float64)
    best_perp_x = np.zeros((LEAD_H, LEAD_W), dtype=np.float64)
    best_perp_y = np.zeros((LEAD_H, LEAD_W), dtype=np.float64)

    for (ax, ay), (bx, by) in edges:
        d, pdx, pdy, _ = _dist_pt_segment(PX, PY, ax, ay, bx, by)
        update = d < min_dist
        min_dist = np.where(update, d, min_dist)
        best_perp_x = np.where(update, pdx, best_perp_x)
        best_perp_y = np.where(update, pdy, best_perp_y)

    inside = min_dist < LEAD_RADIUS_UNIT

    # Half-cylinder normal: at perpendicular distance d from the centerline,
    # n_perp = d / R  (component along perpendicular direction)
    # n_z = sqrt(1 - n_perp^2)
    n_perp_mag = np.clip(min_dist / LEAD_RADIUS_UNIT, 0.0, 1.0)
    n_z = np.sqrt(np.maximum(1.0 - n_perp_mag * n_perp_mag, 0.0))

    nx = best_perp_x * n_perp_mag
    ny = best_perp_y * n_perp_mag
    nz = n_z

    # Outside the lead network: flat (0, 0, 1).
    nx = np.where(inside, nx, 0.0)
    ny = np.where(inside, ny, 0.0)
    nz = np.where(inside, nz, 1.0)

    # Re-normalize for numerical safety.
    mag = np.sqrt(nx * nx + ny * ny + nz * nz)
    nx /= mag
    ny /= mag
    nz /= mag

    frac_flat = float(np.mean(nz >= 0.99))
    print(f"[lead] fraction(normal_z >= 0.99) = {frac_flat:.4f}  (expect ~0.95-0.97)")
    print(f"[lead] inside-lead pixel fraction = {float(np.mean(inside)):.4f}")

    normal = np.stack([nx, ny, nz], axis=-1)
    normal_rgb = np.clip((normal + 1.0) * 0.5 * 255.0, 0, 255).astype(np.uint8)
    Image.fromarray(normal_rgb, mode="RGB").save(LEAD_PATH_NORMAL, format="WEBP", lossless=True, method=6)
    print(f"[lead] Wrote {LEAD_PATH_NORMAL} ({os.path.getsize(LEAD_PATH_NORMAL)} bytes)")
    return normal


# ===========================================================================
# Reference renders — simple Lambert shading
# ===========================================================================
def _lambert_render(normal_xyz: np.ndarray, light_dir: Tuple[float, float, float]) -> np.ndarray:
    """Returns grayscale (H, W) uint8 — mid-gray illuminated by Lambert."""
    lx, ly, lz = light_dir
    lmag = (lx * lx + ly * ly + lz * lz) ** 0.5
    lx /= lmag; ly /= lmag; lz /= lmag
    ndotl = np.clip(normal_xyz[..., 0] * lx + normal_xyz[..., 1] * ly + normal_xyz[..., 2] * lz, 0.0, 1.0)
    lit = 32.0 + 192.0 * ndotl  # mid-gray base + range
    return np.clip(lit, 0, 255).astype(np.uint8)


def render_cell_refs(normal: np.ndarray):
    cases = [
        (REF_CELL_OBLIQUE, (0.7, 0.3, 0.5), "oblique"),
        (REF_CELL_FRONTAL, (0.0, 0.0, 1.0), "frontal"),
        (REF_CELL_RAKING, (0.95, 0.05, 0.3), "raking"),
    ]
    for path, ldir, name in cases:
        gray = _lambert_render(normal, ldir)
        Image.fromarray(gray, mode="L").save(path, "PNG", optimize=True)
        print(f"[ref-cell] Wrote {path} ({os.path.getsize(path)} bytes)  light={name}")


def render_lead_ref(normal: np.ndarray):
    gray = _lambert_render(normal, (0.7, 0.3, 0.5))
    Image.fromarray(gray, mode="L").save(REF_LEAD_OBLIQUE, "PNG", optimize=True)
    print(f"[ref-lead] Wrote {REF_LEAD_OBLIQUE} ({os.path.getsize(REF_LEAD_OBLIQUE)} bytes)")


def main():
    print("=" * 72)
    print("Beheld Chapel — Phase 1 PBR bake")
    print("=" * 72)

    cell_normal, _cell_rough, _n_bubbles = bake_cell_maps()
    print()
    lead_normal = bake_lead_normal()
    print()

    print("Reference renders:")
    render_cell_refs(cell_normal)
    render_lead_ref(lead_normal)
    print()
    print("Done.")


if __name__ == "__main__":
    main()
