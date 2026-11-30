# Lossless Shaders (NeoForge 1.21.1) — TEST

Test builds of Lossless Shaders: standalone native 1/9th-resolution, 64-tree ray-traced shadows, sub-voxel detail, and ACES color grading for NeoForge on Minecraft 1.21.1. Compatible with Sodium.

This repo is the **test** line — the newest, least-tested work. For stable use `LosslessShaders-neoforge`; for the beta line use `LosslessShaders-neoforge-beta`.

Current test version: **1.7.0** — no hard shadow cutoff, softer foliage, no light pooling.

## What's new in 1.7

- **No hard cutoff:** the distant shadow limit is now a smooth 48→10 block feather instead of a step, so there is no visible line where shadows stop
- Foliage and thin blocks keep a 15% floor in direct sun (translucent leaves) and only drop to 22% in shade
- The shadow map is sampled with 12 fixed taps (4×4 sub-texel rotated grid + center) instead of 5×5, with softness and slope-scaled depth bias
- **No light pooling:** dynamic lights reset the voxel shadow to fully lit and add light on top, so overlapping torches no longer stack into a bright blob
- Light attenuation raised to `1/(1 + 0.10·d + 0.085·d²)` with a smooth 7→2 block cutoff and an 8-block unroll cap
- Torch flame lifted to +0.85 blocks; the held-item silhouette texture is a 64×64 outline
- Water reflections always run interlaced; `enableWaterInterlacing` removed
- Fixed leaves never registering as occluders, and `pollWaterGridResult()` null-return leak paths

## Install

1. Install **NeoForge 21.1.248** for Minecraft **1.21.1**.
2. (Optional but recommended) Install **Sodium** for 1.21.1.
3. Put the **Lossless Shaders 1.7** JAR in your `mods` folder.
4. Launch and tune in **Options → Lossless Shaders**.

## Build from source

Requires JDK 21.

```bash
gradle build --no-daemon
```

Output: `build/libs/`.

## License

MIT.
