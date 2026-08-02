# MineSplat

Captures Minecraft frames with **exact** camera poses and exports a COLMAP model, so Gaussian
splatting can skip structure-from-motion entirely.

SfM fails on Minecraft because repetitive block textures give feature matching nothing unique to
latch onto. But this is a rendered scene — the game already knows the camera position, orientation,
and projection for every frame. MineSplat exports them instead of trying to recover them.

---

## How it works

A Fabric client mod flies the camera to a set of stations, waits for terrain to settle, photographs
each one from several directions, and writes a COLMAP model. Two ways to choose the stations:

- **Boundary mode** (primary) — a lattice filling a selected box. Right for districts and anything
  roughly boxy.
- **Path mode** — fly a route, then capture a photo sphere at points spaced evenly along it. Right
  for streets, wall walks, canyons — anything long and thin, where a bounding box would be mostly
  empty air.

Both feed the same capture engine and produce the same output.

**Status.** Working and used in anger: a 1,896-frame district capture completes in about ten
minutes and its exported extrinsics verify to ~2.6e-7 blocks against an independent
reimplementation. Built for **Minecraft 1.21.11 / Fabric**; other versions are untested. Verified
alongside Iris, Sodium and shaders — see [Pre-capture setup](#pre-capture-setup) for the settings
that matter.

Output layout:

```
<.minecraft>/minesplat/<session>/
  images/000000.png ...
  sparse/0/cameras.txt      PINHOLE intrinsics
  sparse/0/images.txt       world-to-camera quaternion + translation per frame
  sparse/0/points3D.txt     sparse cloud raycast against the real block geometry
  minecraft_poses.csv       raw x/y/z/yaw/pitch per frame, for verification only
```

That layout feeds the INRIA 3DGS reference implementation directly via `-s <session>`.

Design points that matter more than they look:

- **Intrinsics come from the projection matrix the game actually rendered with**, never from the
  `fov` value in `options.txt`. That setting's encoding is ambiguous across versions, and any mod
  or status effect altering the projection would silently invalidate it.
- **A mixin clamps the render camera to the exact pose.** Positioning the player alone is not
  enough — the derived camera adds eye height, interpolates across partial ticks, and applies view
  bobbing. Any of those leaves the image a few centimetres from the recorded pose.
- **Traversal is column-major.** A chunk is a full vertical column, so moving up or down inside one
  loads nothing new and turning on the spot loads nothing at all. Only a change of (x, z) forces
  chunk streaming, so that is the only move that pays a full settle.

---

## Speed

Capture rate is bounded by whichever is slower: rendering frames or encoding PNGs. Several things
are arranged around that.

| Lever | Effect |
|---|---|
| Explicit Y range from the selection box | Removes terrain probing entirely. Earlier versions parked the camera high above each column and waited for the heightmap before knowing where to put it — that was half the cost of every station. |
| Y as the inner loop | One terrain settle per column instead of one per altitude. |
| Serpentine column order | Each row of Z runs opposite to the last, so the camera never jumps back across the district and discards its loaded chunks. |
| `isTerrainRenderComplete()` gating | Replaces a fixed frame count with an actual readiness signal. |
| Short settles | With TAA and motion blur off, a turn-in-place is complete in one frame. |
| Parallel PNG encoding | A 1080p PNG takes far longer to encode than a frame takes to render, so inline encoding made it the bottleneck. Bounded queue, so memory stays flat. |
| Framerate cap lifted | The state machine advances once per rendered frame. |

If a run is still too slow, `screenshotDownscale` is the biggest remaining lever — encoding cost
scales with pixel count, and intrinsics are scaled to match automatically.

*Not yet measured in-game.* On the default 6×3×6 rig (2,592 frames) the arithmetic points at
roughly a minute or two, against something closer to ten for the same coverage in v1. Treat that
as an estimate until you have run it.

---

## Build

Requires **JDK 21**. Gradle comes from the wrapper, so nothing else needs installing.

```bash
cd mod && ./gradlew build
```

Copy `mod/build/libs/minesplat-capture-0.1.0.jar` into your instance's `mods/` folder.

Run the tests before any capture session — they pin every sign convention in the
Minecraft → COLMAP chain, and a flipped axis produces a model that looks fine and trains into mush:

```bash
cd mod && ./gradlew test
```

The pose and export logic deliberately avoids Minecraft types, so the whole conversion chain is
testable without launching the game.

---

## Capture — boundary mode (primary)

Enter spectator mode first (`/gamemode spectator`) — it removes collision and hand rendering.

### 1. Select the box with a wooden hoe

Hold a **wooden hoe** and right-click two blocks. Clicks alternate between the corners, and chat
confirms which one you set. Because the corners are real block positions they carry a Y coordinate,
so the two clicks define the capture height as well as its footprint. The selection is written to
the config automatically.

```
/minesplat sel              show the current selection
/minesplat sel clear        start over
```

Or set it by hand:

```
/minesplat bounds -128 64 -128 128 160 128
```

### 2. Choose how many stations

```
/minesplat subdiv 6 3 6     camera positions along X, Y, Z
/minesplat plan             columns, frame count, rough disk use
```

Higher subdivisions mean more camera positions and therefore more photos. A value of 1 on an axis
places a single station at its centre.

### 3. Run it

```
/minesplat start
/minesplat status
/minesplat stop
```

Progress and an ETA are reported in chat every 10%.

### Running it unattended

The mod sets `pauseOnLostFocus` to false for the duration of a run, so alt-tabbing away does not
open the pause menu, and restores your setting afterwards. It also stalls rather than capturing
while any screen is open — chat, inventory, pause menu — because screens draw into the same
framebuffer the capture photographs, so a frame taken then would have the GUI baked into it. Close
the screen and the capture resumes with a fresh settle.

**Disable Dynamic FPS before a run.** Its default `unfocused` state targets **1 FPS**, and a hidden
window renders nothing at all. Capture advances one frame per render, so leaving it on means an
unattended run crawls or stops dead the moment you switch away. Either disable the mod or set the
`unfocused` and `hidden` states to an uncapped frame rate in its config.

Minimising the window is still a bad idea regardless of Dynamic FPS — Minecraft throttles rendering
when the window is not visible. Leave it open behind other windows instead.

**Ticks freeze on start and stay frozen when the run ends.** That is deliberate — it keeps the
world exactly as photographed so you can inspect or re-run against identical conditions. Resume
with `/tick unfreeze` when you are done. Chunk streaming is unaffected by the freeze, so the camera
still flies the rig normally.

### Config

`config/minesplat.json`, written with defaults on first run.

| Field | Meaning |
|---|---|
| `minX/Y/Z`, `maxX/Y/Z` | Capture box. Set by the hoe or `/minesplat bounds`. |
| `subdivisionsX/Y/Z` | Camera stations along each axis. |
| `yawCount`, `pitches` | Look directions per station. Pitch is positive looking down. |
| `orbitCount` | Convergent ring outside the box aimed at its centre. Off by default, since the subdivisions are what you configured the frame count with. Raising it improves long-range consistency. |
| `columnSettleMillis`, `chunkStableMillis` | Wait after a horizontal move — the only move that streams chunks. Raise if captures show half-built terrain. |
| `layerSettleMillis`, `viewSettleMillis` | Wait after an altitude change or a turn. Cheap; neither loads chunks. |
| `maxSettleMillis` | Ceiling on any one station's wait. |
| `screenshotDownscale` | Divides the captured resolution. Intrinsics scale to match. The main lever on output size. |
| `imageWriterThreads`, `maxPendingWrites` | PNG encoding pool and its queue bound. |
| `minFreeDiskMb`, `checkDiskBeforeStart` | Disk guardrails — see below. |
| `freezeTicks` | Freeze the world on start. Never unfrozen automatically. |
| `unlockFramerate` | Lift the FPS cap during capture. |
| `pointsPerPose` | Raycasts per frame for `points3D.txt`. Zero disables. |
| `maxPoses` | Safety ceiling against a mis-set box. |

**Start small.** Run a 100×100 box first and take it all the way through training before committing
to the full city.

---

## Disk usage — read this before a large run

Captures are big. A frame is a lossless PNG at your window resolution, and detailed shader scenes
compress to roughly **0.6 of raw RGBA**:

| Resolution | Per frame | 2,000 frames |
|---|---|---|
| 1920×1080 | ~5 MB | ~10 GB |
| 2560×1440 | ~8 MB | ~16 GB |
| 3840×2160 | ~19 MB | ~37 GB |

`plan` reports the projected size against your actual free space and says outright if it will not
fit. `screenshotDownscale` is the lever: 2 cuts the output roughly fourfold.

Three guardrails exist because a capture that fills the drive does not merely fail — it takes the
game down with it, and Minecraft cannot even write its own crash report:

- **Pre-flight check.** A run that will not fit is refused at `start`, with the numbers.
- **Watchdog.** Capture aborts cleanly if free space falls below `minFreeDiskMb` (default 4 GB),
  leaving enough room to still write the COLMAP model.
- **Abort on write failure.** The first failed PNG stops the run, and any frame whose image did not
  land is pruned from `images.txt` — so the model never references a missing or zero-byte file.

---

## Capture — path mode

Fly the route you care about, then shoot a photo sphere at points spaced evenly along it.

```
/minesplat path record [name]   start recording; fly the route
/minesplat path stop            save it
/minesplat path list            saved routes with sample count and length
/minesplat path points 24       stations along the route
/minesplat path plan            stations, frames, and spacing in blocks
/minesplat path start           capture
```

Recording samples the player's **eye** position 20×/s, skipping movements under
`minSampleDistance` so hovering does not bloat the file. It works with ticks frozen, so a route can
be flown under exactly the conditions it will be captured under. Routes are saved to
`minesplat/paths/`; a blank `pathName` in the config uses the most recent.

### Stations are spaced by distance, not by sample

Samples arrive at a fixed rate, so taking every Nth one would bunch stations wherever you flew
slowly and thin them out wherever you flew fast — exactly backwards from what coverage wants.
Instead the route is resampled by cumulative arc length, so the stations come out evenly spaced
however erratically you flew.

### Sphere tiling

Each station gets pitch rings, with the yaw count on each ring scaled by `cos(pitch)` — a ring near
the poles traces a smaller circle, so it reaches the same overlap with fewer views. Alternate rings
are staggered half a step so views do not stack into vertical seams.

Defaults (positive pitch looks down): rings at −30°, 0°, +30°, +60° with 7, 8, 7, 4 yaws — **26
frames per station**. The zenith is skipped deliberately: sky holds no geometry to reconstruct, so
upward frames cost capture time and tend to seed floaters.

### Spacing is the setting that matters

A photo sphere has **no parallax of its own** — every ray leaves a single point. Reconstruction
depends entirely on the baseline *between* stations, so `points` is not just a quality dial; set it
too low and nearby geometry never triangulates at all.

`path plan` reports the resulting spacing and warns outside a usable band. As a rule of thumb,
5–20 blocks suits interiors and detail work, 20–50 wide outdoor routes.

### Path config

Under `"path"` in `config/minesplat.json`:

| Field | Meaning |
|---|---|
| `pathName` | Route to capture; blank uses the most recent. |
| `pointCount` | Stations along the route. |
| `heightOffset` | Added to each station's recorded altitude. |
| `pitchRings` | Ring pitches in degrees, positive looking down. |
| `yawCountAtHorizon` | Views in the horizon ring; other rings scale down from it. |
| `scaleYawByPitch` | Turn off for a constant yaw count per ring. |
| `minSampleDistance` | Minimum movement between recorded samples, in blocks. |

---

## Pre-capture setup

The mod forces view bobbing, dynamic FOV, the HUD, and the framerate cap off automatically, and
restores them afterwards. Tick freeze covers weather, the day cycle, mobs, and block ticks.
Everything below it cannot control.

### `options.txt`

| Key | Set to | Why |
|---|---|---|
| `renderDistance` | `32` | Replaces Voxy's LOD coverage. |
| `entityShadows` | `false` | Dynamic and view-dependent. |
| `screenEffectScale` | `0.0` | Nausea / portal warping. |
| `darknessEffectScale` | `0.0` | Effect-driven brightness shifts. |
| `renderClouds` | `false` | Parallax-inconsistent between views. |
| `particles` | `2` (minimal) | Moving geometry between frames. |
| `gamma` | leave alone | Any mid-session change breaks photometric consistency. |

### Voxy — turn it off for capture

Voxy's Iris LOD support has documented chunk *shaking*, and the published workaround is enabling
TAA — the one thing splatting cannot tolerate. Moving LOD boundaries mean distant geometry changes
between viewpoints, which directly violates the multi-view consistency 3DGS depends on. Disable it
and rely on `renderDistance: 32`.

### Iris shaders

Capturing with shaders on is a deliberate quality-vs-consistency trade. Disable everything temporal
or exposure-dependent in the shader options:

- TAA
- motion blur
- depth of field
- **auto-exposure / eye adaptation** — temporal *and* view-dependent; it will change brightness
  between frames, which is one of the worst things you can hand a splat trainer
- volumetric light and volumetric clouds
- waving foliage and waving water
- temporal bloom

Screen-space reflections and SSAO are view-dependent by nature. Spherical harmonics absorb some of
that, but they are the likely source of floaters. If results disappoint, a simpler pack with less
temporal machinery (something in the vein of *I Like Vanilla* or *Just Colored Lighting*) keeps
shader lighting while cutting the view-dependent effects — worth a comparison run.

### World state

Tick freeze handles the moving parts, but set the sun before starting, since freezing pins whatever
time it currently is:

```
/time set noon
/weather clear
/kill @e[type=!player]
```

---

## Verify — do this before training

```bash
python tools/verify_poses.py <session_dir> --stats
python tools/verify_poses.py <session_dir> --overlay 6
```

`--stats` is the real gate, and it works by comparing `images.txt` against `minecraft_poses.csv`:
it recomputes the whole Minecraft → COLMAP conversion independently, in Python, and reports the
worst camera-centre and rotation error across the session. Exit code is non-zero on failure.

That cross-check exists because reprojection statistics alone are **not** sufficient. A transposed
rotation produces a model that is entirely self-consistent — points still land in frame, images
still look plausible — and it will train into mush without ever tripping a geometric sanity check.
Measured on a synthetic session, a correct export lands at ~1e-8 blocks and ~1e-8 degrees, while
the transposed-rotation bug shows 86 blocks and 44 degrees. Anything above `1e-4` is a real defect.

`--overlay` writes images with the cloud drawn on top, as a visual confirmation. Every marker
should sit on the surface whose colour it carries. Markers floating in the sky, or offset
consistently in one direction, mean the poses are wrong.

`--probe X Y Z` reports where a specific world point lands in each image that sees it, which is the
quickest way to check a landmark you can identify by eye.

`--prune-missing` repairs a model that lists images which are missing or zero bytes, dropping them
from both `images.txt` and `minecraft_poses.csv` and leaving `.bak` copies. A dangling reference
fails the trainer partway through a run, so it is worth checking before a long train.

---

## Train

nerfstudio / gsplat / the INRIA trainer generally want Python **3.10–3.11**. Newer interpreters
often fail to resolve their CUDA dependencies, so use a dedicated environment rather than whatever
is on `PATH`.

```bash
python train.py -s <session_dir> -m <output_dir>
```

City-scale is a VRAM problem rather than a compute one — on a 16 GB card, expect to split the
district into tiles, train each against its own COLMAP subset, and merge.
