# Lossless Shaders (NeoForge 1.21.1) — TEST

Test builds of Lossless Shaders: standalone native 1/9th-resolution, 64-tree ray-traced shadows, sub-voxel detail, and ACES color grading for NeoForge on Minecraft 1.21.1. Compatible with Sodium.

This repo is the **test** line — the newest, least-tested work. For stable use `LosslessShaders-neoforge`; for the beta line use `LosslessShaders-neoforge-beta`.

Current test version: **1.6.0** — no light leaks and softer penumbra.

## What's new in 1.6

- **Leak fix:** shadow strength collapses to ~2% whenever the center tap is lit but a neighbour is shadowed, removing the bright seams at chunk joins
- **Soft penumbra:** 5×5 taps at 1/9th res with a 2.4-texel radius (~0.43 blocks), adaptive tap count (1/5/9/25) chosen from the tap depth spread, plus a per-pixel radial jitter to break up banding
- Depth bias raised to 0.5 blocks and the receiver-depth offset to 1.5 blocks to stop stripe acne without visible peter-panning
- Composite pass now runs at full resolution, so shadows stay smooth instead of blocky when upscaling
- Water and metal reflection passes run at half res on alternating frames (interlaced); reflection geometry pulls the receiver 2.5 blocks toward the camera and starts the bounce 0.35 blocks back
- `enableInterlacedReflections` and the old `compFlags` bitfield removed; `RenderType.cutout()` no longer forces a program rebind

## Install

1. Install **NeoForge 21.1.248** for Minecraft **1.21.1**.
2. (Optional but recommended) Install **Sodium** for 1.21.1.
3. Put the **Lossless Shaders 1.6** JAR in your `mods` folder.
4. Launch and tune in **Options → Lossless Shaders**.

## Build from source

Requires JDK 21.

```bash
gradle build --no-daemon
```

Output: `build/libs/`.

## License

MIT.
