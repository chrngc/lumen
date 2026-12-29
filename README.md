# LumenRaw

**A true-to-life, maximum-resolution RAW HDR camera for Android.**

LumenRaw bypasses the phone's image signal processor (ISP) entirely, captures multi-exposure RAW
bursts directly from the Camera2 sensor, and reconstructs images as **scene-referred linear
radiance** — unsharpened, unsaturated, un-tone-mapped at capture time. Every photo is stored as a
linear radiance bundle that can be re-rendered non-destructively (exposure ±3 EV, temperature, tint)
without ever re-touching sensor data.

```
Sensor (RAW Bayer, 16-bit) ──► Normalize ──► Demosaic (MHC 5×5) ──► Align stack
        ──► Empirical response curve ──► AWB + color matrix ──► Radiance merge
        ──► Lens shading ──► Highlight reconstruction ──► Adaptive tone map
        ──► Linear sRGB radiance bundle (.lraw) ──► Ultra HDR JPEG / Float32 TIFF / SDR JPEG
```

---

## Table of contents

1. [What this app is](#what-this-app-is)
2. [How it differs from other camera apps](#how-it-differs-from-other-camera-apps)
3. [Processing pipeline (overview)](#processing-pipeline-overview)
4. [The mathematics, stage by stage](#the-mathematics-stage-by-stage)
   - 4.1 [Sensor normalization](#41-sensor-normalization-black--white-levels)
   - 4.2 [Malvar–He–Cutler demosaicing](#42-demosaicing-malvarhe-cutler-55-gradient-corrected)
   - 4.3 [Exposure-stack alignment](#43-exposure-stack-alignment-exposure-invariant)
   - 4.4 [Empirical response curve & clipping detection](#44-empirical-response-curve)
   - 4.5 [Physical white balance & color matrix](#45-white-balance--color-matrix)
   - 4.6 [SNR-weighted radiance merge](#46-snr-weighted-radiance-merge)
   - 4.7 [Lens shading correction](#47-lens-shading-correction)
   - 4.8 [Highlight color reconstruction](#48-highlight-color-reconstruction)
   - 4.9 [Tone mapping: scene-referred & adaptive](#49-tone-mapping)
   - 4.10 [Ultra HDR gainmap encoding](#410-ultra-hdr-gainmap-encoding)
5. [Graphs](#graphs)
6. [Storage & export formats](#storage--export-formats)
7. [Project structure](#project-structure)
8. [Build & run](#build--run)
9. [Testing](#testing)

---

## What this app is

LumenRaw is a computational photography camera built around one idea: **the camera should record
what the scene actually measured, not what the ISP decided it should look like.**

On a typical Android phone, the moment a JPEG leaves the camera pipeline it has been through:
hardware denoise, local contrast enhancement ("HDR look"), aggressive sharpening, saturation
boost, and a vendor tone curve that crams 10+ stops of scene dynamic range into 8 bits. Those
decisions are baked in permanently — you cannot undo them.

LumenRaw does the opposite:

| Stage | Vendor pipeline | LumenRaw |
|---|---|---|
| Capture | 1 frame, ISP-processed | 5–6 frame RAW bracket, sensor data only |
| Sharpening | Unsharp mask / edge boost | **Zero** sharpening kernels |
| Tone mapping | Fixed vendor S-curve | Empirical, per-scene, measured from the bracket |
| Highlights | Hard clip at 255 | Log-compressed shoulder up to ~18× white |
| White balance | Locked presets | Measured from neutral patches + hardware neutral point |
| Editing | Destructive re-encode | Non-destructive re-render from linear radiance |
| Output | 8-bit JPEG | Ultra HDR JPEG, 32-bit float TIFF, or SDR JPEG |

The app exposes three screens — **Viewfinder** (live sensor telemetry, manual focus, lens
selection, white-target calibration), **Gallery** (all linear captures), and **Editor**
(non-destructive EV / temperature / tint re-render + export format choice).

---

## How it differs from other camera apps

### 1. It records radiance, not " pictures"

Every capture produces a **linear scene-referred radiance map**: floating-point RGB values where
1.0 means "SDR white" and values above 1.0 preserve real highlight energy (sunlight, sky, windows)
that conventional pipelines throw away. A bright sky at 12× SDR white is stored as `12.0`, not
crushed to `255/255`.

### 2. Zero artificial enhancement

There is no sharpening, no denoise "beauty" pass, no saturation boost, and no local-contrast
"HDR look" anywhere in the codebase. The demosaicer is strictly linear-interpolating
(Malvar–He–Cutler) and unit-tested to preserve uniform linear color exactly
(`LumenRawPipelineTest.malvarHeCutlerDemosaic_preservesUniformLinearColorWithoutSharpening`).

### 3. Tone mapping is measured, not guessed

Instead of a fixed S-curve, LumenRaw tracks a 24×18 grid of reference patches across the whole
exposure bracket, detects the sensor's **actual per-scene saturation point**, and builds an
empirical piecewise response curve from that data (`HdrMergeEngine.buildEmpiricalResponseCurve`).
The curve is serialized into every capture and cached per (camera, ISO, ambient-light) condition
for instant "Smart Cache" captures.

### 4. Proportional brightness is preserved

Below the tone shoulder the mapping is **strictly linear 1:1** — double the scene radiance,
double the output luminance. This is why shadows and midtones keep their real-world relationships
(no "lifted blacks", no crushed shadows), verified by
`proportionalToneMapping_preservesExactMidtoneRatios`.

### 5. Non-destructive editing

Each photo keeps its linear radiance bundle (`.lraw`, GZIP + IEEE-754 half-float). The editor
re-renders the bitmap from radiance at any time with exposure (−3.0…+3.0 EV), temperature and tint
shifts — recomputing the tone curve from the *new* data every time, so edits behave like a real
re-exposure rather than a JPEG filter.

### 6. HDR output that actually survives

On Android 14+ captures embed an **Ultra HDR gainmap** inside a backwards-compatible `.jpg`
(ratio range up to 24× SDR white), and a **32-bit Float TIFF** export path exists for Lightroom /
Photoshop workflows where highlights must stay unbounded.

---

## Processing pipeline (overview)

```
                        CAMERA2RAWCONTROLLER                        IMAGING ENGINE
 ┌─────────────────────────────────────────────┐  ┌──────────────────────────────────────────────┐
 │ lock focus                                  │  │                                              │
 │ decide bracket (5 or 6 frames, by scene DR  │  │   ┌────────────┐   ┌──────────────┐           │
 │   & free RAM)                               │  │   │ Demosaic   │──►│ Stack align  │           │
 │ captureBurst() ──► RAW_SENSOR ImageReader   │─►│   │ MHC 5×5    │   │ MTB + SAD    │           │
 │   per-frame metadata:                       │  │   └────────────┘   └──────┬───────┘           │
 │   · dynamic black levels                    │  │          ▲                 │           │
 │   · neutral color point                     │  │          │                 ▼           │
 │   · lens shading gain grid                  │  │   ┌────────────┐   ┌──────────────┐           │
 │   · actual exposure / ISO (result-matched)  │  │   │ Response   │◄──│ Reference    │           │
 │                                             │  │   │ curve fit  │   │ patch grid   │           │
 │ Smart Cache hit? ──► 1 frame + optional     │  │   └────────────┘   └──────┬───────┘           │
 │   highlight-recovery frame                  │  │          │                 │           │
 └─────────────────────────────────────────────┘  │          ▼                 ▼           │
                                                  │   ┌─────────────────────────────┐        │
                                                  │   │ AWB gains + 3×3 color matrix │        │
                                                  │   └─────────────┬───────────────┘        │
                                                  │                 ▼                          │
                                                  │   ┌─────────────────────────────┐        │
                                                  │   │ SNR-weighted radiance merge │        │
                                                  │   │ (parallel strip workers)    │        │
                                                  │   └─────────────┬───────────────┘        │
                                                  │                 ▼                          │
                                                  │   lens shading ─► highlight reconstruct   │
                                                  │                 ▼                          │
                                                  │   ┌─────────────────────────────┐        │
                                                  │   │ Adaptive tone map (LUT)     │        │
                                                  │   └─────────────┬───────────────┘        │
                                                  │                 ▼                          │
                                                  │   full-res Bitmap + linear radiance bundle│
                                                  └──────────────────────────────────────────┘
                                                          │
                                        ┌─────────────────┼─────────────────┐
                                        ▼                 ▼                 ▼
                                  .lraw bundle      Ultra HDR JPEG     Float32 TIFF
                                (edit later)        (Android 14+)      (unbounded)
```

Key engineering properties:

- **Strip-based processing** (64-row strips, 2–6 parallel workers) so a 50 MP sensor never
  allocates a full-frame float buffer — demosaic → merge → tone-map happen strip by strip.
- **Zero-copy RAW**: frames stream from a native-heap `ByteBuffer` (`RAW_SENSOR`, 16-bit
  little-endian) with a reusable per-worker scratch buffer; the YUV plane path is a fallback for
  devices without `RAW_SENSOR` support.
- **Background merge queue** (up to 3 pending jobs): the shutter releases immediately and HDR
  rendering continues asynchronously while you keep shooting.

---

## The mathematics, stage by stage

Notation: `raw(x, y)` is the 16-bit sensor sample, `w`, `h` the sensor dimensions, `t_i` the
exposure time of frame *i*, `t_ref` the reference (middle) frame exposure.

### 4.1 Sensor normalization (black / white levels)

Each CFA quadrant *c* ∈ {R, Gr, Gb, B} has its own black level `b_c` (from
`SENSOR_DYNAMIC_BLACK_LEVEL` when available, else the static pattern) and a shared white level
`W`. Every sample becomes a normalized linear value in [0, 1]:

```
                    raw(x, y) − b_c(x mod 2, y mod 2)
v(x, y)  =  clip( ───────────────────────────────────── , 0, 1 )
                       W − b_c(x mod 2, y mod 2)
```

This is the only "compression" in the entire capture path, and it is a pure affine rescale of
the sensor's own full-well range — no gamma, no curve.

### 4.2 Demosaicing: Malvar–He–Cutler (5×5, gradient-corrected)

For a pixel whose *known* channel value is `c` (from the Bayer grid), the two unknown channels
are estimated with the MHC 5×5 gradient-corrected kernels. Writing `n1, s1, w1, e1` for the
4-neighbors at distance 1, `n2, s2, w2, e2` at distance 2, and `nw, ne, sw, se` for the
diagonals:

**Green at a Red/Blue site** (the classic MHC G kernel):

```
G = [ 4c + 2(n1 + s1 + w1 + e1) − (n2 + s2 + w2 + e2) ] · 1/8
```

**Blue at a Red site** (and symmetrically Red at a Blue site):

```
B = [ 6c + 2(nw + ne + sw + se) − 1.5(n2 + s2 + w2 + e2) ] · 1/8
```

**Red at a Green site** (mirror for Blue at Green):

```
R = [ 5c + 4(w1 + e1) − (nw + ne + sw + se + w2 + e2) + 0.5(n2 + s2) ] · 1/8
```

Properties that matter for "true-to-life":

- **Exact DC preservation**: each kernel sums to exactly 1 (4+8−4 = 8, etc.), so a uniform linear
  patch stays exactly uniform — verified by unit test.
- **Strictly linear interpolation**: no unsharp mask, no edge-boost term, no nonlinearity
  anywhere. Gradient correction only steers the interpolation along local edges; it never adds
  energy.
- **All four CFA patterns** (RGGB, GRBG, GBRG, BGGR) are handled by a channel-index lookup, so
  any sensor layout works without kernel duplication.
- Edge pixels fall back to clamped mirroring (`sampleNormalizedBayerClamped`) — same kernels,
  same normalization, no separate "border fixup" pass that would break linearity.

### 4.3 Exposure-stack alignment (exposure-invariant)

Frames in a bracket differ by up to ~7 EV, so raw intensity comparison would fail. Alignment uses
an **exposure-invariant structural signature**:

1. **Coarse pass**: each frame is downsampled to a ~480 px luma pyramid. A binary mask is built
   per pixel from 3 bits — *far-from-median*, *above-median*, *horizontal gradient sign*,
   *vertical gradient sign* (Ward's median-threshold bitmap + gradient correlation):

   ```
   mask(x, y) = (valid ≪ 3) | (aboveMedian ≪ 2) | (gx ≪ 1) | gy
   ```

   Median thresholding makes the mask invariant to exposure scaling (a 4× brighter frame has the
   same above/below-median pattern).

2. **Search**: integer shift `(dx, dy)` minimizing Hamming distance between masks, with a small
   penalty for large shifts to break ties at zero:

   ```
   cost(dx, dy) = 10000 · (Σ bitCount(refMask ⊕ tgtMask)) / samples  +  2(|dx| + |dy|)
   ```

3. **Fine pass**: full-resolution SAD refinement in a central ROI, comparing *exposure-normalized*
   luma (`|r·(t_tgt/t_ref) − t|`), sampled every 4 px, restricted to midtones `[0.02, 0.88]`
   where neither frame clips.

Result: a per-frame integer offset `FrameAlignmentOffset(dx, dy)` applied during demosaic, so all
frames land on the reference grid pixel-exactly before merging.

### 4.4 Empirical response curve

From the aligned stack, `ColorCalibrationEngine.extractReferencePatchesFromFrame` samples a
24×18 grid of 4×4-quad-averaged reference patches per frame (averaging suppresses shot noise).

**Clipping detection.** For consecutive frames with exposure ratio `ρ = t_{k+1}/t_k`, a patch
channel is a clipping candidate when it *should* have grown by `ρ` but didn't:

```
0.12 ≤ v_A ≤ 0.78  ∧  v_B > v_A  ∧  v_A·ρ > 0.90  ∧  v_B < 0.82 · v_A·ρ   ⇒  candidate = v_B
```

The sensor's true saturation point is the 25th percentile of candidates, clamped to [0.86, 0.97]:

```
clipThreshold = clip( quantile_{0.25}(candidates), 0.86, 0.97 )
```

**Curve fitting.** Seven knots at `[0.01, 0.05, 0.15, 0.35, 0.65, 0.90, 0.96]` are refined by
cross-exposure regression: every non-clipped patch pair `(v_k, v_mid)` with matching exposure
contributes `v_mid · (t_k/t_mid)`, and knots move only within ±6 % of their nominal position,
then are forced monotonically increasing. Crucially the fit is **channel-locked** (one unified
curve applied to R, G, and B): raw sensors are linear per-channel below saturation, and fitting
channels separately would inject brightness-dependent hue shifts when Bayer green saturates
earlier than red/blue.

```
PiecewiseResponseCurve:  knotInputs = [0.01 … 0.96]
                         knotR/G/B  = unified refinement of knots (±6 %)
                         detectedClipThreshold ∈ [0.86, 0.97]
                         dynamicRangeStops = log2(t_last / t_first) + 10.5
```

The curve is evaluated as a 4096-entry per-channel LUT (`buildChannelLut`) during merge — O(1)
per pixel per channel, no branchy interpolation in the hot loop.

### 4.5 White balance & color matrix

**AWB from neutral patches.** Patches are pre-balanced by the hardware neutral point
(`SENSOR_NEUTRAL_COLOR_POINT`, e.g. `anchorR = G/R_hw`) so chromaticity is judged *after* removing
the sensor's own channel scaling. A patch qualifies as neutral when its chroma spread after
pre-balance is small:

```
chromaSpread = (max − min) / mean  ≤  0.26        (and not clipped/dark)
weight       = 1 / (0.02 + 16·chromaSpread²)  ×  midtone preference around lum ≈ 0.40
```

Weighted means of qualifying patches give raw gains `G/R`, `G/B`, clamped to ±14 % of the hardware
anchor and blended 25 % measurement / 75 % anchor — the hardware calibration wins on ambiguous
scenes. Gains are then translated to an interpretable estimate:

```
K Kelvin = clip( 5200 / clip(gainR/gainB, 0.55, 1.85), 2400, 8500 )
   Tint  = clip( (gainG − (gainR + gainB)/2) · 28, −50, +50 )
```

Manual fine-tune (±1500 K, ±50 tint) is applied as a multiplicative temperature/tint shift with
green renormalized to unity.

**Color matrix.** Camera-linear RGB → linear sRGB uses the DNG characteristic matrices when
present, in priority order:

1. `SENSOR_FORWARD_MATRIX1` (maps WB-balanced camera RGB directly to XYZ D50), else
2. `(ColorTransform1 · CalibrationTransform1)⁻¹` (invert the vendor's camera→XYZ chain), else
3. identity.

The result is composed with the Bradford-adapted D50→sRGB matrix and row-normalized so neutral
white maps to neutral white exactly:

```
M_sRGB = XYZ_D50→sRGB · M_cam→XYZ,   rows normalized (Σ row = 1)
```

An optional user **white-target calibration** (photograph a matte pure-white surface) measures the
residual cast in the central 28 % of the frame and stores luminance-preserving per-channel
multipliers `corr_R/G/B ∈ [0.65, 1.55]`, normalized so their luminance-weighted mean is 1. These
multiply into the color matrix rows for all future captures.

### 4.6 SNR-weighted radiance merge

For pixel *p* and frame *i*, each demosaiced channel value is corrected to radiance by the
response-curve LUT and the exposure ratio:

```
E_i(p) = LUT_c(v_i(p)) · (t_ref / t_i)          for channel c ∈ {R, G, B}
```

Frames are then combined with a weight that is a product of three factors:

```
w_i(p) = lowGate_i(v) · smoothHigh(v) · snrScale_i

lowGate   = v                              (longest exposure: noise floor ∝ signal)
          = clip((v − 0.004)/0.04, 0, 1)   (others: suppress read-noise-dominated pixels)

smoothHigh = m²(3 − 2m),   m = clip((clipThresh − v)/0.12, 0, 1)
            (smoothstep handoff out of the highlight transition zone)

snrScale  = clip( (t_i/t_ref)^0.45, 0.2, 2.5 )   (longer exposures are cleaner)
```

with two special cases: a sample at/above `clipThresh` contributes 0 (or 0.04 for the shortest
frame, which is the only frame that can still see detail there), and the shortest frame keeps a
0.02 floor above 75 % of the clip threshold. The merged radiance is the weighted mean:

```
E(p) = Σ_i w_i(p) · E_i(p)  /  Σ_i w_i(p)
```

This is an SNR-optimal merge: dark regions take the long exposure (cleanest), highlight regions
hand off smoothly to the short exposure *before* saturation, and no frame's clipped data ever
leaks into the result.

### 4.7 Lens shading correction

The per-frame lens shading gain grid (packed `[R, Geven, Godd, B]` per cell) is bilinearly
interpolated at each pixel and applied multiplicatively to the merged radiance:

```
E'(p) = E(p) · G_ls(u, v),   (u, v) = normalized pixel position
```

This removes the natural vignette *physically* (it is a sensor/lens measurement, not an aesthetic
effect) and keeps corner brightness proportional to center brightness.

### 4.8 Highlight color reconstruction

Bayer sensors clip green *earlier* than red/blue in bright light (green filters pass more of the
spectrum), which naively turns skies and sunlight magenta. Two corrections run before the color
matrix, driven by the raw (pre-WB) channels `sR, sG, sB` against the measured clip threshold:

```
c_R = clip((sR − (T − 0.06))/0.06, 0, 1),  c_G = clip((sG − (T − 0.08))/0.07, 0, 1),
c_B = clip((sB − (T − 0.06))/0.06, 0, 1)          where T = clipThreshold

if c_G > 0 and c_R, c_B < 0.85:                # green clipped, others not
    Ĝ = max(wbG, ½(wbR + wbB))                 # estimate true green from neighbors
    wbG += (Ĝ − wbG) · cG                      # blend toward it, proportional to clip depth

multiClip = clip(c_R + c_G + c_B − 1, 0, 1)    # genuinely white highlight
if multiClip > 0:
    peak = max(wbR, wbG, wbB)                  # desaturate all channels toward peak
    wb_c += (peak − wb_c) · multiClip
```

The first branch prevents magenta skies; the second turns multi-channel clipping (real white)
into neutral white instead of a hue-skewed mess.

### 4.9 Tone mapping

Two complementary tone mappers exist; the adaptive one is what renders captures.

**Scene-referred reference curve** (`toneMapSceneReferredPixel`, used for SDR export and tests):
strictly linear below a knee at `K = 0.55`, then a log-compressed shoulder:

```
L' = L                                L ≤ K
L' = K + H · ln(1 + A·(L − K)) · z    L > K,   H = 0.45, A = 11.5,
                                          z = 1/ln(1 + A·18)   (normalizes 18× white → ≈ 0.996)
```

followed by per-pixel highlight desaturation when any channel exceeds 1.0 (same magenta-skew
detector as §4.8). Because the sub-knee region is identity, **all shadow/midtone ratios are
preserved exactly** — this is the "true-to-life" guarantee.

**Adaptive tone curve** (`AdaptiveToneMapper`): fitted per scene from ≤ 20 000 luminance samples
of the merged radiance (via a fast 160×120 pre-pass over the aligned RAW stack, < 10 ms):

1. **Endpoints by percentile**: `blackLum = p0.2`, `whiteLum = p99.8`, `absMaxLum = p99.98`
   (specular headroom), and a **key** (mid-gray) anchored as the geometric mean of all luminances,
   capped by `p50` and floored by `p15` — geometric mean tracks perceptual scene key when sky
   dominates pixel count, the `p50` cap prevents bright windows from darkening indoor rooms.

2. **Compression factor** `α` solved so the scene's dynamic range maps onto the target mid-gray
   (`target = 0.21` linear) — a 28-iteration monotonic bisection on:

   ```
   ln(1 + α) / ln(1 + α·r) = target,      r = (whiteLum − blackLum)/(keyLum − blackLum)
   ```

   If `α = 0` solves it (scene DR already fits), the curve is pure linear — 1:1 proportions again.

3. **LUT**: a 16 384-entry monotonic curve in the parameterization `u = L/(L + anchor)`,
   i.e. `L(u) = anchor·u/(1 − u)`, with the log-compressed main body, a hard black floor, and a
   smooth specular tail shoulder `t/(t + 0.35)·1.35` reaching exactly 1.0 at `absMaxLum`.

Per-pixel mapping is luminance-proportional (chromaticity preserved by construction):

```
lum = 0.2126·R + 0.7152·G + 0.0722·B
scale = LUT(lum) / lum
(R', G', B') = (R, G, B) · scale,  then highlight desaturation, then sRGB encode
```

**sRGB encoding** uses a precomputed 8192-entry OETF LUT (`1.055·c^(1/2.4) − 0.055` above the
0.0031308 knee) — exact standard sRGB, no approximations in the byte path.

### 4.10 Ultra HDR gainmap encoding

On Android 14+, the linear radiance bundle is encoded as a per-channel gainmap inside a normal
`.jpg` (backwards compatible; HDR displays expand it):

```
ratio(p) = clip( (HDR(p) + ε)/(SDR(p) + ε), 0.25, 24 ),    ε = 1/64 (Ultra HDR spec)
byte(p)  = 255 · clip( (log2 ratio − log2 r_min)/(log2 r_max − log2 r_min), 0, 1 )
```

with `r_min ∈ [0.25, 1]`, `r_max ∈ [1.25, 24]` tracked over the image, gamma 1.0, and the gainmap
downsampled to ≤ 960 px long edge per spec. Decoding is `HDR = SDR · 2^(byte-scaled log ratio)`,
recovering up to 24× SDR white from an 8-bit container.

---

## Graphs

### 1. Scene-referred tone response (linear → 8-bit sRGB byte)

X axis: scene luminance in stops relative to SDR white (1.0×), log scale. Y axis: output byte.
The sub-knee region is the straight 1:1 line (proportional preservation); above it the log
shoulder spends ~35 sRGB levels on bright sky instead of crushing everything into 250…255.

```
255 |                                                 **************
235 |                          ***********************
215 |              ************                                     ← 1.0× white → byte 218
196 |          ****                                                 ← knee (0.55 linear)
176 |       ***
156 |   ****
137 |***
    +---------------------------------------------------------------
     -2        -1        0         +1        +2        +3        +4
                  (scene luminance, stops relative to 1.0× white)
```

Measured points (computed from the exact engine constants):

| Scene luminance | 0.10× | 0.18× | 0.55× (knee) | 1.0× | 2.0× | 4.0× | 8.0× | 12.0× | 18.0× |
|---|---|---|---|---|---|---|---|---|---|
| sRGB byte | 89 | 118 | 196 | 218 | 230 | 239 | 247 | 251 | 255 |

### 2. Merge weight vs. channel value (mid-exposure frame, clip = 0.95)

The SNR-optimal weighting of §4.6 — full weight in the clean midtone band, smoothstep handoff
into highlights, zero at saturation:

```
1.00|    *******************************************************
0.90|   *#######################################################**
0.80|   ##########################################################*
0.70|   ###########################################################*
0.60|  *############################################################
0.50|  #############################################################*
0.40|  ##############################################################
0.30|  ##############################################################*
0.20| *###############################################################*
0.10| #################################################################
0.00|*#################################################################******
  +------------------------------------------------------------------------
   0.0                              0.5                            0.95 (clip)
```

- `w = 0` below v = 0.004 (read-noise floor)
- ramps to 1.0 by v = 0.044
- flat 1.0 through the midtones (v ≤ 0.83)
- smoothstep down to 0 at the measured clip threshold (v = 0.95)

### 3. Exposure bracket layout

The controller picks a 5- or 6-frame asymmetric bracket from live histogram telemetry
(`clippedHighlightPercent > 0.35 %` or `dynamicRangeStops > 9` ⇒ high-DR mode, if RAM allows):

```
High-DR mode (6 frames, 7.06 stops of span):
   -5.80 EV  x0.018 |                     ← reaches into bright sky/windows
   -4.06 EV  x0.060 |#####
   -2.32 EV  x0.200 |###########
   -0.86 EV  x0.550 |###############
   +0.00 EV  x1.000 |##################   ← reference frame (middle of stack)
   +1.26 EV  x2.400 |#####################

Standard mode (5 frames, 5.74 stops):
   -4.47 EV  x0.045 |#
   -2.84 EV  x0.140 |######
   -1.15 EV  x0.450 |###########
   +0.00 EV  x1.000 |###############
   +1.26 EV  x2.400 |##################
```

All frames share one ISO (the bracket varies exposure only), actual exposure/ISO come back from
per-frame capture results and are metadata-matched to frames by sensor timestamp, and every
exposure is clamped to the sensor range and 400 ms.

### 4. Smart Cache flow (power-saving path)

```
capture ──► histogram says scene ≈ cached condition?
             │
             ├─ yes (camera + ISO + ambient log2 match) ──► 1 RAW frame
             │        (+ 1 short highlight-recovery frame if histogram shows clipping)
             │        ──► apply cached curve LUT (averaged to a neutral unified curve
             │             0.25R + 0.50G + 0.25B to kill banding) ──► merge in ~1/5 the time
             │
             └─ no ──► full 5–6 frame bracket ──► fit new curve ──► save to Room
                      (calibration_curves: cameraId, iso, ambientLuminanceLog2, curve, gains)
```

`ambientLuminanceLog2 = log2( meanPatchLum / (t_seconds · ISO/100) )` — a scene-brightness
fingerprint that makes cache hits robust across lighting changes.

---

## Storage & export formats

| Format | Container | Bits | Highlights | Use |
|---|---|---|---|---|
| `.lraw` bundle | GZIP + header (`LRAW`, v1) | IEEE-754 binary16 ×3 | Unbounded (half-float range) | Non-destructive editing master, ≤ 1920 px long edge |
| Ultra HDR JPEG | `.jpg` + embedded gainmap | 8-bit base + log gainmap | Up to 24× SDR white | Android 14+ gallery/display, backwards compatible |
| Float32 TIFF | TIFF 6.0, uncompressed | 32-bit IEEE float ×3 | Unbounded, zero quantization | Lightroom / Photoshop / grading workflows |
| SDR JPEG | `.jpg` | 8-bit | Auto-fit to 0–255 | Sharing with non-HDR apps |

The `.lraw` header stores width, height, ISO, base exposure, Kelvin, tint and the serialized
response curve — so a bundle is fully self-describing for re-rendering at any future time.
Gallery exports go to `Pictures/LumenRaw` via MediaStore (Downloads fallback for TIFF).

---

## Project structure

```
app/src/main/java/com/example/
├── MainActivity.kt              # Compose nav: viewfinder → gallery → editor
├── camera/
│   ├── Camera2RawController.kt  # Camera2 session, RAW bursts, per-frame sensor metadata
│   └── CameraModels.kt          # SensorProfile, RawFrameData, LensShadingGrid, telemetry
├── imaging/
│   ├── RawDemosaicProcessor.kt  # Normalization + MHC 5×5 demosaic (strip-based)
│   ├── ImageAlignmentEngine.kt  # Exposure-invariant stack alignment (MTB + SAD)
│   ├── ColorCalibrationEngine.kt# AWB, white calibration, DNG color matrices
│   ├── HdrMergeEngine.kt        # Response curve, radiance merge, tone map, gainmaps
│   └── AdaptiveToneMapper.kt    # Per-scene adaptive tone curve (16384-LUT)
├── data/
│   ├── LumenEntities.kt         # Room: captured_photos, calibration_curves
│   ├── LumenRawRepository.kt    # Persistence orchestration
│   ├── RadianceBundleStore.kt   # .lraw read/write, Float32 TIFF writer
│   └── WhiteCalibrationStore.kt # DataStore: user white-target profile
└── ui/
    ├── LumenRawViewModel.kt     # Capture orchestration, merge queue, editor state
    ├── components/              # Glass-style Compose components
    ├── screens/                 # Viewfinder, Gallery, PhotoEditor
    └── theme/                   # Colors, typography (Inter / Space Grotesk / JetBrains Mono)
```

Stack: Kotlin, Jetpack Compose (Material3), Camera2 (no CameraX — direct `RAW_SENSOR` control),
Room + KSP, DataStore, kotlinx.coroutines, Coil. Min SDK 24, target SDK 36.

---

## Build & run

```bash
./gradlew :app:assembleDebug        # debug APK
./gradlew :app:assembleRelease      # release (requires KEYSTORE_PATH / STORE_PASSWORD / KEY_PASSWORD env)
./gradlew :app:testDebugUnitTest    # pipeline unit tests (JVM)
./gradlew :app:connectedAndroidTest # instrumented tests (device/emulator)
```

Requirements: Android 7.0+ device (Ultra HDR export needs Android 14+; everything else works on
any camera). Grant the camera permission when prompted; RAW quality depends on the device
exposing `RAW_SENSOR` (near-universal on modern Android; YUV fallback exists otherwise).

Volume keys act as the shutter in the viewfinder. The viewfinder shows live sensor telemetry:
resolution, CFA pattern, black/white levels, live histogram, clipping %, estimated dynamic range
in stops, and the current Smart-Cache state.

---

## Testing

`app/src/test/java/com/example/LumenRawPipelineTest.kt` locks in the pipeline's mathematical
guarantees:

- **MHC demosaic preserves uniform linear color exactly** (no sharpening energy added)
- **Proportional tone mapping preserves midtone ratios** — +1 EV on 0.15 linear is byte-identical
  to 1.0× gain on 0.30 linear
- **Empirical response curve** detects saturation across a synthetic 4-frame bracket and
  serializes/deserializes cleanly (clip threshold, DR stops > 11)

Run with `./gradlew :app:testDebugUnitTest`.

---

## Credits & further reading

- Malvar, He & Cutler, "Fast demosaicing using gradient interpolation" (IEEE TIP, 2004)
- Ward's median-threshold bitmap alignment technique
- Android Ultra HDR / Gainmap specification (Android 14+, `android.graphics.Gainmap`)
- DNG specification characteristic matrices (`ForwardMatrix1`, `ColorTransform1`,
  `CalibrationTransform1`)
- sRGB: IEC 61966-2 (OETF/EOTF constants used verbatim)