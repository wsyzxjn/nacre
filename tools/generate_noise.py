#!/usr/bin/env python3
"""Deterministically generates Nacre's seamless 2D/3D procedural noise textures."""

from pathlib import Path
import numpy as np
from PIL import Image

ROOT = Path(__file__).resolve().parent.parent
OUT_DIR = ROOT / "src/main/resources/assets/nacre/textures"


def make_fft_fbm_2d(size: int, seed: int, k_min: float, k_max: float, beta: float,
                    anisotropy: tuple[float, float] = (1.0, 1.0),
                    wind_dir: tuple[float, float] | None = None,
                    wind_spread: float = 0.0) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Synthesizes a seamless 2D scalar field and its exact analytical gradients via FFT."""
    rng = np.random.default_rng(seed)
    ky = np.fft.fftfreq(size, d=1.0 / size)[:, None]
    kx = np.fft.fftfreq(size, d=1.0 / size)[None, :]
    ax, ay = anisotropy
    kr = np.hypot(kx * ax, ky * ay)

    phase = rng.uniform(0.0, 2.0 * np.pi, size=(size, size))
    amp = rng.normal(0.0, 1.0, size=(size, size))
    spec = amp * np.exp(1j * phase)

    # Smooth band-limited power-law spectrum
    kr_safe = np.maximum(kr, 1e-6)
    envelope = np.power(kr_safe, -0.5 * beta)
    low_roll = 1.0 - np.exp(-np.power(kr_safe / max(k_min, 1e-3), 4.0))
    high_roll = np.exp(-np.power(kr_safe / k_max, 4.0))
    weight = envelope * low_roll * high_roll
    weight[0, 0] = 0.0

    if wind_dir is not None and wind_spread > 0.0:
        wx, wy = wind_dir
        wn = np.hypot(wx, wy)
        wx, wy = wx / wn, wy / wn
        align = (kx * wx + ky * wy) / np.maximum(np.hypot(kx, ky), 1e-6)
        weight *= 1.0 + wind_spread * (align * align)

    h_hat = spec * weight
    # Analytical spatial derivatives with respect to normalized UV coordinates
    dh_dx_hat = (2j * np.pi * kx) * h_hat
    dh_dy_hat = (2j * np.pi * ky) * h_hat

    height = np.fft.ifft2(h_hat).real
    gx = np.fft.ifft2(dh_dx_hat).real
    gy = np.fft.ifft2(dh_dy_hat).real
    return height, gx, gy


def bilinear_sample_periodic(field: np.ndarray, y: np.ndarray, x: np.ndarray) -> np.ndarray:
    """Bilinearly samples a periodic 2D array at fractional pixel coordinates."""
    size = field.shape[0]
    x0 = np.floor(x).astype(np.int32) % size
    y0 = np.floor(y).astype(np.int32) % size
    x1 = (x0 + 1) % size
    y1 = (y0 + 1) % size
    fx = x - np.floor(x)
    fy = y - np.floor(y)
    c00 = field[y0, x0]
    c10 = field[y0, x1]
    c01 = field[y1, x0]
    c11 = field[y1, x1]
    return (c00 * (1.0 - fx) + c10 * fx) * (1.0 - fy) + (c01 * (1.0 - fx) + c11 * fx) * fy


def periodic_worley_2d(size: int, cells: int, seed: int) -> np.ndarray:
    """Exact seamless 2D Worley F1 distance in [0, 1], inverted so cell centers are bright."""
    rng = np.random.default_rng(seed)
    pts = rng.uniform(0.0, 1.0, size=(cells, cells, 2))
    y = (np.arange(size, dtype=np.float32) + 0.5) / size * cells
    x = (np.arange(size, dtype=np.float32) + 0.5) / size * cells
    gy, gx = np.meshgrid(y, x, indexing="ij")
    cy = np.floor(gy).astype(np.int32)
    cx = np.floor(gx).astype(np.int32)
    fy = gy - cy
    fx = gx - cx

    min_d2 = np.full((size, size), 1e9, dtype=np.float32)
    for dy in (-1, 0, 1):
        ny = (cy + dy) % cells
        for dx in (-1, 0, 1):
            nx = (cx + dx) % cells
            px = pts[ny, nx, 0] + dx - fx
            py = pts[ny, nx, 1] + dy - fy
            d2 = px * px + py * py
            min_d2 = np.minimum(min_d2, d2)
    d = np.sqrt(min_d2)
    return np.clip(1.0 - d / 1.05, 0.0, 1.0)


def periodic_worley_3d(size: int, cells: int, seed: int) -> np.ndarray:
    """Exact seamless 3D Worley F1 distance, inverted so puffs are bright."""
    rng = np.random.default_rng(seed)
    pts = rng.uniform(0.0, 1.0, size=(cells, cells, cells, 3)).astype(np.float32)
    coord = (np.arange(size, dtype=np.float32) + 0.5) / size * cells
    gz, gy, gx = np.meshgrid(coord, coord, coord, indexing="ij")
    cz = np.floor(gz).astype(np.int32)
    cy = np.floor(gy).astype(np.int32)
    cx = np.floor(gx).astype(np.int32)
    fz = gz - cz
    fy = gy - cy
    fx = gx - cx

    min_d2 = np.full((size, size, size), 1e9, dtype=np.float32)
    for dz in (-1, 0, 1):
        nz = (cz + dz) % cells
        for dy in (-1, 0, 1):
            ny = (cy + dy) % cells
            for dx in (-1, 0, 1):
                nx = (cx + dx) % cells
                p = pts[nz, ny, nx]
                px = p[..., 0] + dx - fx
                py = p[..., 1] + dy - fy
                pz = p[..., 2] + dz - fz
                d2 = px * px + py * py + pz * pz
                min_d2 = np.minimum(min_d2, d2)
    d = np.sqrt(min_d2)
    return np.clip(1.0 - d / 1.15, 0.0, 1.0)


def make_fft_fbm_3d(size: int, seed: int, k_min: float, k_max: float, beta: float) -> np.ndarray:
    rng = np.random.default_rng(seed)
    k = np.fft.fftfreq(size, d=1.0 / size)
    kz, ky, kx = np.meshgrid(k, k, k, indexing="ij")
    kr = np.sqrt(kx * kx + ky * ky + kz * kz)
    kr_safe = np.maximum(kr, 1e-6)
    phase = rng.uniform(0.0, 2.0 * np.pi, size=(size, size, size))
    amp = rng.normal(0.0, 1.0, size=(size, size, size))
    envelope = np.power(kr_safe, -0.5 * beta)
    low_roll = 1.0 - np.exp(-np.power(kr_safe / k_min, 4.0))
    high_roll = np.exp(-np.power(kr_safe / k_max, 4.0))
    weight = envelope * low_roll * high_roll
    weight[0, 0, 0] = 0.0
    field = np.fft.ifftn(amp * np.exp(1j * phase) * weight).real
    field = (field - field.mean()) / max(field.std(), 1e-6)
    return field.astype(np.float32)


def generate_water(size: int = 512) -> Image.Image:
    """
    512x512 seamless choppy trochoidal ocean/lake wave height + analytical slope map.
    Applies a Riesz-transform Gerstner horizontal warp so wave crests sharpen and
    troughs broaden naturally, avoiding symmetrical linear-FFT "jelly" ripples.
    """
    # Broad swell band (wavelength ~5..18 blocks on an 84x56 tile)
    h1, gx1, gy1 = make_fft_fbm_2d(
        size, seed=202601, k_min=4.5, k_max=26.0, beta=3.35,
        anisotropy=(1.0, 1.18), wind_dir=(0.86, 0.51), wind_spread=0.65,
    )
    # Secondary cross-chop band (wavelength ~1.2..5 blocks)
    h2, gx2, gy2 = make_fft_fbm_2d(
        size, seed=202602, k_min=18.0, k_max=72.0, beta=2.75,
        anisotropy=(1.05, 1.0), wind_dir=(0.55, -0.83), wind_spread=0.35,
    )

    # Normalize each band by slope RMS so swell and chop balance naturally
    rms1 = np.sqrt(np.mean(gx1 * gx1 + gy1 * gy1))
    rms2 = np.sqrt(np.mean(gx2 * gx2 + gy2 * gy2))
    ky = np.fft.fftfreq(size, d=1.0 / size)[:, None]
    kx = np.fft.fftfreq(size, d=1.0 / size)[None, :]
    kr = np.maximum(np.hypot(kx, ky), 1e-6)
    grid_y, grid_x = np.meshgrid(np.arange(size, dtype=np.float64), np.arange(size, dtype=np.float64), indexing="ij")

    def apply_chop(height_field: np.ndarray, target_steepness: float) -> np.ndarray:
        h_hat = np.fft.fft2(height_field)
        dx_disp = np.fft.ifft2((-1j * kx / kr) * h_hat).real
        dy_disp = np.fft.ifft2((-1j * ky / kr) * h_hat).real
        ddx_dx = np.fft.ifft2((2j * np.pi * kx) * np.fft.fft2(dx_disp)).real
        ddy_dy = np.fft.ifft2((2j * np.pi * ky) * np.fft.fft2(dy_disp)).real
        ddx_dy = np.fft.ifft2((2j * np.pi * ky) * np.fft.fft2(dx_disp)).real
        grad_peak = max(float(np.percentile(np.hypot(ddx_dx, ddy_dy), 99.0)), 1e-6)
        chop_uv = target_steepness / grad_peak
        for _ in range(4):
            j_min = float(np.min((1.0 - chop_uv * ddx_dx) * (1.0 - chop_uv * ddy_dy) - (chop_uv * ddx_dy) ** 2))
            if j_min >= 0.30:
                break
            chop_uv *= 0.80
        px, py = grid_x.copy(), grid_y.copy()
        dx_px = dx_disp * (chop_uv * size)
        dy_px = dy_disp * (chop_uv * size)
        for _ in range(6):
            px = grid_x + bilinear_sample_periodic(dx_px, py, px)
            py = grid_y + bilinear_sample_periodic(dy_px, py, px)
        return bilinear_sample_periodic(height_field, py, px)

    # Apply Gerstner trochoidal chop per band so both swell and cross-chop get peaked crests
    h1_c = apply_chop(h1 / rms1, 0.52)
    h2_c = apply_chop(h2 / rms2, 0.44)
    h = h1_c * 0.72 + h2_c * 0.28

    # Exact analytical gradients of the choppy height field
    h_chop_hat = np.fft.fft2(h)
    aa = np.exp(-np.power(kr / 110.0, 4.0))
    gx = np.fft.ifft2((2j * np.pi * kx) * h_chop_hat * aa).real
    gy = np.fft.ifft2((2j * np.pi * ky) * h_chop_hat * aa).real

    # Encode full-range height in R and full-range negative slope in G/B
    h_norm = (h - h.mean()) / max(h.std(), 1e-6)
    r = np.clip(0.5 + h_norm * 0.16, 0.0, 1.0)

    # Target signed 2D slope RMS ~= 0.34 (per-axis ~0.24), using nearly full [-1, 1] range
    slope_rms = np.sqrt(np.mean(gx * gx + gy * gy))
    scale = 0.34 / max(slope_rms, 1e-6)
    g = np.clip(0.5 - gx * scale * 0.5, 0.0, 1.0)
    b = np.clip(0.5 - gy * scale * 0.5, 0.0, 1.0)
    a = np.ones_like(r)

    rgba = np.stack([r, g, b, a], axis=-1)
    return Image.fromarray(np.round(rgba * 255.0).astype(np.uint8), mode="RGBA")


def generate_clouds(size: int = 512) -> Image.Image:
    """
    512x512 seamless cloud/puddle/ripple noise matching the shader channel contract:
      R: soft billowy cloud & puddle coverage (mean ~0.495, std ~0.130)
      G, B: smooth low-frequency divergence-free curl wind flow for high-altitude cirrus warp
      A: 1.0 (opaque PNG to avoid premultiplied-alpha decoding distortion)
    """
    # Large & mid cloud billows (matches ~6.5 cycles/tile low-frequency energy)
    base_h, base_gx, base_gy = make_fft_fbm_2d(size, seed=202611, k_min=2.5, k_max=24.0, beta=2.55)
    base_std = max(base_h.std(), 1e-6)
    base_h /= base_std
    base_gx /= base_std
    base_gy /= base_std

    # Billowy Worley modulation for more organic cumulus lobes
    w1 = periodic_worley_2d(size, cells=7, seed=202612)
    w2 = periodic_worley_2d(size, cells=14, seed=202613)
    worley = 0.65 * w1 + 0.35 * w2
    worley = (worley - worley.mean()) / max(worley.std(), 1e-6)

    # Fine detail for crisp cloud wisps, puddles, and high-frequency water ripples
    fine_h, fine_gx, fine_gy = make_fft_fbm_2d(size, seed=202614, k_min=16.0, k_max=88.0, beta=2.15)
    fine_std = max(fine_h.std(), 1e-6)
    fine_h /= fine_std
    fine_gx /= fine_std
    fine_gy /= fine_std

    combined = 0.72 * base_h + 0.20 * worley + 0.08 * fine_h
    combined = (combined - combined.mean()) / max(combined.std(), 1e-6)
    r = np.clip(0.495 + combined * 0.130, 0.02, 0.98)

    # Smooth low-frequency divergence-free curl flow field (vx = dPsi/dy, vy = -dPsi/dx)
    # Produces sweeping wind-aligned cirrus streaks without tight curly artifacts.
    _, psi_dx, psi_dy = make_fft_fbm_2d(
        size, seed=202615, k_min=1.2, k_max=6.5, beta=3.2,
        anisotropy=(1.0, 1.45), wind_dir=(0.88, 0.47), wind_spread=0.55,
    )
    flow_x = psi_dy
    flow_y = -psi_dx
    axis_rms = np.sqrt(0.5 * np.mean(flow_x * flow_x + flow_y * flow_y))
    flow_scale = 0.172 / max(axis_rms, 1e-6)
    g = np.clip(0.5 + flow_x * flow_scale * 0.5, 0.0, 1.0)
    b = np.clip(0.5 + flow_y * flow_scale * 0.5, 0.0, 1.0)
    a = np.ones_like(r)

    rgba = np.stack([r, g, b, a], axis=-1)
    return Image.fromarray(np.round(rgba * 255.0).astype(np.uint8), mode="RGBA")


def generate_worley_volume(size: int = 64) -> np.ndarray:
    """
    64^3 x 2 (RG8Unorm) seamless 3D dual-scale Perlin-Worley erosion volume:
      R: primary billow Perlin-Worley erosion (mean ~0.320, std ~0.252)
      G: crisp high-frequency Worley detail erosion for cumulus edge wisps & fog shafts
    """
    w_low = periodic_worley_3d(size, cells=5, seed=202621)
    w_mid = periodic_worley_3d(size, cells=10, seed=202622)
    w_high = periodic_worley_3d(size, cells=18, seed=202623)
    worley_fbm = 0.58 * w_low + 0.28 * w_mid + 0.14 * w_high

    perlin = make_fft_fbm_3d(size, seed=202624, k_min=2.0, k_max=18.0, beta=2.4)
    perlin01 = np.clip(0.5 + perlin * 0.24, 0.0, 1.0)

    # Primary billow erosion in R
    base = 0.62 * worley_fbm + 0.38 * perlin01
    erosion = 1.0 - base
    z = (erosion - erosion.mean()) / max(erosion.std(), 1e-6)
    r_ch = np.clip(0.320 + z * 0.252, 0.0, 1.0)

    # High-frequency crisp cauliflower edge detail in G
    w_fine_a = periodic_worley_3d(size, cells=12, seed=202625)
    w_fine_b = periodic_worley_3d(size, cells=22, seed=202626)
    fine_base = 0.60 * w_fine_a + 0.40 * w_fine_b
    fine_erosion = 1.0 - fine_base
    zf = (fine_erosion - fine_erosion.mean()) / max(fine_erosion.std(), 1e-6)
    g_ch = np.clip(0.420 + zf * 0.240, 0.0, 1.0)

    rg = np.stack([r_ch, g_ch], axis=-1)
    return np.round(rg * 255.0).astype(np.uint8)


def make_blue_noise_channel(size: int, seed: int, iterations: int = 48) -> np.ndarray:
    """
    Synthesizes a seamless 2D tileable blue-noise field with exact uniform marginal
    distribution on [0, 1] via iterative spectral high-pass projection and rank equalization.
    """
    rng = np.random.default_rng(seed)
    n = size * size
    ranks = (np.arange(n, dtype=np.float64) + 0.5) / n
    field = rng.permutation(ranks).reshape((size, size))

    ky = np.fft.fftfreq(size, d=1.0 / size)[:, None]
    kx = np.fft.fftfreq(size, d=1.0 / size)[None, :]
    kr = np.hypot(kx, ky)
    k_cut = size * 0.16
    hp_mask = 1.0 - np.exp(-np.power(kr / k_cut, 4.0))
    hp_mask[0, 0] = 0.0

    for _ in range(iterations):
        spec = np.fft.fft2(field - 0.5)
        filtered = np.fft.ifft2(spec * hp_mask).real
        order = np.argsort(filtered.ravel(), kind="mergesort")
        out = np.empty(n, dtype=np.float64)
        out[order] = ranks
        field = out.reshape((size, size))

    return np.round(np.clip(field, 0.0, 1.0) * 255.0).astype(np.uint8)


def generate_blue_noise(size: int = 128) -> np.ndarray:
    """128x128x4 (RGBA8Unorm) seamless tileable 4-channel blue noise."""
    channels = [make_blue_noise_channel(size, seed=202631 + i) for i in range(4)]
    return np.stack(channels, axis=-1)


def main() -> None:
    OUT_DIR.mkdir(parents=True, exist_ok=True)

    water = generate_water(512)
    water.save(OUT_DIR / "water.png", optimize=True)

    clouds = generate_clouds(512)
    clouds.save(OUT_DIR / "clouds.png", optimize=True)

    vol = generate_worley_volume(64)
    vol.tofile(OUT_DIR / "worley_perlin.bin")

    blue = generate_blue_noise(128)
    blue.tofile(OUT_DIR / "blue_noise.bin")

    for name in ("water.png", "clouds.png"):
        arr = np.array(Image.open(OUT_DIR / name), dtype=np.float32) / 255.0
        r = arr[:, :, 0]
        g_s = arr[:, :, 1] * 2 - 1
        b_s = arr[:, :, 2] * 2 - 1
        skew = float(np.mean(((r - r.mean()) / max(r.std(), 1e-6)) ** 3))
        print(f"{name}: {arr.shape[1]}x{arr.shape[0]} "
              f"R(mean={r.mean():.3f}, std={r.std():.3f}, skew={skew:+.3f}) "
              f"signedG(rms={np.sqrt(np.mean(g_s**2)):.4f}, range=[{g_s.min():.2f},{g_s.max():.2f}]) "
              f"signedB(rms={np.sqrt(np.mean(b_s**2)):.4f}, range=[{b_s.min():.2f},{b_s.max():.2f}])")
    v = vol.astype(np.float32) / 255.0
    for ch, label in enumerate(("R", "G")):
        vc = v[..., ch]
        p = np.percentile(vc, [5, 25, 50, 75, 95, 99])
        print(f"worley_perlin.bin[{label}]: mean={vc.mean():.3f} std={vc.std():.3f} "
              f"p={[round(float(x), 3) for x in p]}")
    print(f"worley_perlin.bin total: {vol.nbytes} bytes")
    bn = blue.astype(np.float32) / 255.0
    f0 = np.abs(np.fft.fft2(bn[:, :, 0] - bn[:, :, 0].mean())) ** 2
    ky = np.fft.fftfreq(128, d=1.0 / 128)[:, None]
    kx = np.fft.fftfreq(128, d=1.0 / 128)[None, :]
    kr = np.hypot(kx, ky)
    low_e = float(f0[(kr > 0) & (kr < 16)].mean())
    high_e = float(f0[kr >= 28].mean())
    print(f"blue_noise.bin: {blue.nbytes} bytes mean={bn.mean():.3f} std={bn.std():.3f} "
          f"low/high_power_ratio={low_e / max(high_e, 1e-6):.4f}")


if __name__ == "__main__":
    main()
