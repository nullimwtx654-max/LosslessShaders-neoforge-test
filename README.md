# Lossless Shaders (NeoForge 1.21.1) — TEST

Test builds of Lossless Shaders: standalone native 1/9th-resolution, 64-tree ray-traced shadows, sub-voxel detail, and ACES color grading for NeoForge on Minecraft 1.21.1. Compatible with Sodium.

This repo is the **test** line — the newest, least-tested work. For stable use `LosslessShaders-neoforge`; for the beta line use `LosslessShaders-neoforge-beta`.

Current test version: **1.4.0** — async world scanning.

## What's new in 1.4

- New `AsyncWorldScanner`: chunk sections are snapshotted and scanned on a worker thread, then polled back on the render thread
- Block properties (water/metal/colored-glass/light emission) are computed once per block state and cached in a `BlockProps` record
- Water grid, colored-glass grid and dynamic-light list all come from the async results instead of the old per-tick builders
- `WaterReflectionGridBuilder` and `ColoredGlassGridBuilder` now just pack the async-produced grids into textures
- Dynamic lights and colored glass are faster and no longer stall the main thread

## Install

1. Install **NeoForge 21.1.248** for Minecraft **1.21.1**.
2. (Optional but recommended) Install **Sodium** for 1.21.1.
3. Put the **Lossless Shaders 1.4** JAR in your `mods` folder.
4. Launch and tune in **Options → Lossless Shaders**.

## Build from source

Requires JDK 21.

```bash
gradle build --no-daemon
```

Output: `build/libs/`.

## License

MIT.
