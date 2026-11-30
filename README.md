# Lossless Shaders (NeoForge 1.21.1) — TEST

Test builds of Lossless Shaders: standalone native 1/9th-resolution, 64-tree ray-traced shadows, sub-voxel detail, and ACES color grading for NeoForge on Minecraft 1.21.1. Compatible with Sodium.

This repo is the **test** line — the newest, least-tested work. For stable use `LosslessShaders-neoforge`; for the beta line use `LosslessShaders-neoforge-beta`.

Current test version: **1.5.0** — async voxelization and a faster composite.

## What's new in 1.5

- `VoxelTreeBuilder` now builds sections on a worker thread (`AsyncWorldScanner` snapshots), so voxelization no longer stalls the render thread
- Section rebuilds are coalesced: only one section per tick, and GPU upload only when the coarse/leaves bitmask actually changes
- Shadow composite rewritten: 5×5 taps with a 2.4-texel radius at 1/9th res, adaptive tap count (1/5/9/25) based on depth mismatch, and a 0.16 depth threshold
- Light-leak fix: shadow strength collapses to 0.02 when the center tap is unoccluded but a neighbour is, killing bright seams at chunk joins
- Water reflection grid is 128×128 with a 24-block re-center; metal reflection buffer fixed at 256×128
- 0.5-block depth bias plus a 1.5-block normal offset remove stripe acne without peter-panning

## Install

1. Install **NeoForge 21.1.248** for Minecraft **1.21.1**.
2. (Optional but recommended) Install **Sodium** for 1.21.1.
3. Put the **Lossless Shaders 1.5** JAR in your `mods` folder.
4. Launch and tune in **Options → Lossless Shaders**.

## Build from source

Requires JDK 21.

```bash
gradle build --no-daemon
```

Output: `build/libs/`.

## License

MIT.
