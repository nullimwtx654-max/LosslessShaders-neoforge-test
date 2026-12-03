package com.voxelray.voxel;

import com.voxelray.config.VoxelRayConfig;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Multi-threaded background world-query & grid-building engine for Lossless Shaders v1.4.
 *
 * Thread-safety architecture (NeoForge 1.21.1 + Sodium 0.8.12):
 *  - Stage 1 (Main client tick, < 0.1ms): Captures thread-safe PalettedContainer<BlockState>.copy()
 *    snapshots of non-air LevelChunkSections in range. Never reads live ClientLevel/PalettedContainer
 *    from worker threads (prevents PalettedContainer ThreadingDetector crashes & MissingPaletteEntryException).
 *  - Stage 2 (2 Daemon Worker Threads, NORM_PRIORITY - 1):
 *      * Worker A ("Lossless-Query-Lights"): Answers "does this area have light sources or colored glass?"
 *        and builds the DynamicLight list + ColoredGlass RGBA grid off the main thread.
 *      * Worker B ("Lossless-Query-Reflect"): Answers "does this forward square have still water or
 *        metallic reflective blocks?" and builds the WaterReflection/Metal grid off the main thread.
 *    Uses a shared ConcurrentHashMap<BlockState, BlockProps> cache so block properties (colors, tags,
 *    metal flags, glass flags) are computed ONCE per unique BlockState instead of per block!
 *  - Stage 3 (Render thread): Lock-free AtomicReference.getAndSet(null) swap -> zero main-thread stalls!
 */
public final class AsyncWorldScanner {

    public static final class BlockProps {
        public final int waterMetalRgba;   // A=128 still water, A=192 metal, A=255 solid/lava, A=0 air/flowing
        public final int coloredGlassRgba; // A=255 colored glass/slime/honey, A=128 clear glass, A=0 non-glass
        public final int lightEmission;    // 0 if lava or <= 2
        public final float lightR, lightG, lightB;

        BlockProps(int waterMetalRgba, int coloredGlassRgba, int lightEmission, float lr, float lg, float lb) {
            this.waterMetalRgba = waterMetalRgba;
            this.coloredGlassRgba = coloredGlassRgba;
            this.lightEmission = lightEmission;
            this.lightR = lr;
            this.lightG = lg;
            this.lightB = lb;
        }
    }

    public static final class SectionSnapshot {
        public final int cx, sy, cz;
        public final PalettedContainer<BlockState> states;

        SectionSnapshot(int cx, int sy, int cz, PalettedContainer<BlockState> states) {
            this.cx = cx;
            this.sy = sy;
            this.cz = cz;
            this.states = states;
        }
    }

    public static final class WaterGridResult {
        public final int[] packedGrid;
        public final int sizeXZ;
        public final int minX, minY, minZ;
        public final boolean hasStillWater;
        public final boolean hasMetallicBlocks;
        public final int maxSolidY;

        WaterGridResult(int[] packedGrid, int sizeXZ, int minX, int minY, int minZ,
                        boolean hasStillWater, boolean hasMetallicBlocks, int maxSolidY) {
            this.packedGrid = packedGrid;
            this.sizeXZ = sizeXZ;
            this.minX = minX;
            this.minY = minY;
            this.minZ = minZ;
            this.hasStillWater = hasStillWater;
            this.hasMetallicBlocks = hasMetallicBlocks;
            this.maxSolidY = maxSolidY;
        }
    }

    public static final class LightEntry {
        public final float x, y, z, radius, r, g, b;

        public LightEntry(float x, float y, float z, float radius, float r, float g, float b) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.radius = radius;
            this.r = r;
            this.g = g;
            this.b = b;
        }
    }

    public static final class LightGlassResult {
        public final List<LightEntry> blockLights;
        public final int[] coloredGlassGrid; // null if colored glass disabled
        public final int glassMinX, glassMinY, glassMinZ;
        public final boolean hasAnyGlass;
        public final boolean hasAnyColoredGlass;

        LightGlassResult(List<LightEntry> blockLights, int[] coloredGlassGrid,
                         int glassMinX, int glassMinY, int glassMinZ,
                         boolean hasAnyGlass, boolean hasAnyColoredGlass) {
            this.blockLights = blockLights;
            this.coloredGlassGrid = coloredGlassGrid;
            this.glassMinX = glassMinX;
            this.glassMinY = glassMinY;
            this.glassMinZ = glassMinZ;
            this.hasAnyGlass = hasAnyGlass;
            this.hasAnyColoredGlass = hasAnyColoredGlass;
        }
    }

    private static final ConcurrentHashMap<BlockState, BlockProps> PROPS_CACHE = new ConcurrentHashMap<>(512);

    private final ExecutorService lightWorker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Lossless-Query-Lights");
        t.setDaemon(true);
        t.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
        return t;
    });

    private final ExecutorService reflectWorker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Lossless-Query-Reflect");
        t.setDaemon(true);
        t.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
        return t;
    });

    private final AtomicBoolean lightJobRunning = new AtomicBoolean(false);
    private final AtomicBoolean reflectJobRunning = new AtomicBoolean(false);
    private final AtomicReference<LightGlassResult> pendingLightGlass = new AtomicReference<>(null);
    private final AtomicReference<WaterGridResult> pendingWaterGrid = new AtomicReference<>(null);

    private int lightTick = 0;
    private int reflectTick = 0;
    private volatile boolean forceReflectDirty = true;
    private volatile boolean forceLightDirty = true;
    private int lastReflMinX = Integer.MIN_VALUE;
    private int lastReflMinY = Integer.MIN_VALUE;
    private int lastReflMinZ = Integer.MIN_VALUE;
    private int lastReflSizeXZ = -1;

    public void markAllDirty() {
        forceReflectDirty = true;
        forceLightDirty = true;
    }

    public static BlockProps getProps(BlockState state) {
        return PROPS_CACHE.computeIfAbsent(state, AsyncWorldScanner::computeProps);
    }

    private static BlockProps computeProps(BlockState state) {
        if (state.isAir()) {
            return new BlockProps(0, 0, 0, 0f, 0f, 0f);
        }
        Block b = state.getBlock();
        String path = BuiltInRegistries.BLOCK.getKey(b).getPath();

        // 1. Water / Metal / Solid reflector encoding
        int wmRgba = 0;
        var fs = state.getFluidState();
        if (!fs.isEmpty()) {
            if (fs.is(FluidTags.WATER) && fs.isSource() && !state.canOcclude()) {
                wmRgba = (128 << 24);
            } else if (fs.is(FluidTags.LAVA)) {
                wmRgba = packRgba(255, 118, 28, 255);
            }
        } else if (isMetallicOrGlossy(b, path)) {
            if (b == Blocks.GOLD_BLOCK || b == Blocks.RAW_GOLD_BLOCK) wmRgba = packRgba(248, 214, 78, 192);
            else if (b == Blocks.IRON_BLOCK || b == Blocks.RAW_IRON_BLOCK) wmRgba = packRgba(226, 232, 238, 192);
            else if (b == Blocks.DIAMOND_BLOCK) wmRgba = packRgba(108, 238, 232, 192);
            else if (b == Blocks.EMERALD_BLOCK) wmRgba = packRgba(74, 224, 116, 192);
            else if (b == Blocks.NETHERITE_BLOCK) wmRgba = packRgba(112, 102, 116, 192);
            else if (path.contains("copper")) wmRgba = packRgba(214, 134, 96, 192);
            else if (path.contains("amethyst")) wmRgba = packRgba(186, 128, 236, 192);
            else {
                int col = state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
                wmRgba = packRgba(Math.max(80, (col >> 16) & 0xFF), Math.max(80, (col >> 8) & 0xFF), Math.max(80, col & 0xFF), 192);
            }
        } else if (state.is(BlockTags.LEAVES)) {
            if (path.contains("cherry")) wmRgba = packRgba(235, 165, 195, 255);
            else if (path.contains("spruce")) wmRgba = packRgba(42, 78, 48, 255);
            else if (path.contains("birch")) wmRgba = packRgba(92, 138, 62, 255);
            else wmRgba = packRgba(56, 118, 44, 255);
        } else if (VoxelTreeBuilder.isFoliage(state)) {
            if (path.contains("flower") || path.contains("rose") || path.contains("poppy") || path.contains("dandelion")) {
                wmRgba = packRgba(218, 174, 72, 90);
            } else if (path.contains("vine") || path.contains("moss") || path.contains("fern") || path.contains("lily")) {
                wmRgba = packRgba(64, 134, 48, 90);
            } else {
                int col = state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
                int r = Math.max(48, (col >> 16) & 0xFF);
                int g = Math.max(76, (col >> 8) & 0xFF);
                int bl = Math.max(36, col & 0xFF);
                wmRgba = packRgba(r, g, bl, 90);
            }
        } else if (state.canOcclude()) {
            if (b == Blocks.GRASS_BLOCK) wmRgba = packRgba(88, 146, 62, 255);
            else if (b == Blocks.SAND || b == Blocks.SANDSTONE) wmRgba = packRgba(218, 204, 152, 255);
            else if (b == Blocks.SNOW_BLOCK || b == Blocks.POWDER_SNOW) wmRgba = packRgba(236, 242, 248, 255);
            else if (state.is(BlockTags.LOGS)) wmRgba = packRgba(108, 78, 48, 255);
            else if (state.is(BlockTags.PLANKS)) wmRgba = packRgba(166, 128, 76, 255);
            else {
                int col = state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
                wmRgba = packRgba(Math.max(28, (col >> 16) & 0xFF), Math.max(28, (col >> 8) & 0xFF), Math.max(28, col & 0xFF), 255);
            }
        }

        // 2. Colored Glass encoding
        int cgRgba = encodeColoredGlass(b, path);

        // 3. Light emission (lava, all fire types, and spreading light blocks ALWAYS excluded -> strictly vanilla!)
        int emit = 0;
        float lr = 0f, lg = 0f, lb = 0f;
        boolean vanillaOnly = (b == Blocks.LAVA || b == Blocks.LAVA_CAULDRON || fs.is(FluidTags.LAVA)
                || state.is(BlockTags.FIRE) || b == Blocks.FIRE || b == Blocks.SOUL_FIRE
                || b == Blocks.CAMPFIRE || b == Blocks.SOUL_CAMPFIRE
                || b == Blocks.GLOW_LICHEN || b == Blocks.CAVE_VINES || b == Blocks.CAVE_VINES_PLANT
                || b == Blocks.MAGMA_BLOCK
                || path.contains("fire") || path.contains("sculk")
                || path.contains("glow_lichen") || path.contains("cave_vines"));
        if (!vanillaOnly) {
            int rawEmit = state.getLightEmission();
            if (rawEmit > 2) {
                emit = rawEmit;
                float[] rgb = new float[3];
                classifyLightColor(state, path, rgb);
                lr = rgb[0];
                lg = rgb[1];
                lb = rgb[2];
            }
        }

        return new BlockProps(wmRgba, cgRgba, emit, lr, lg, lb);
    }

    private static boolean isMetallicOrGlossy(Block b, String path) {
        return b == Blocks.IRON_BLOCK || b == Blocks.RAW_IRON_BLOCK
                || b == Blocks.GOLD_BLOCK || b == Blocks.RAW_GOLD_BLOCK
                || b == Blocks.DIAMOND_BLOCK || b == Blocks.EMERALD_BLOCK
                || b == Blocks.NETHERITE_BLOCK || b == Blocks.AMETHYST_BLOCK
                || b == Blocks.BUDDING_AMETHYST || b == Blocks.BEACON
                || b == Blocks.LODESTONE || b == Blocks.GILDED_BLACKSTONE
                || b == Blocks.HEAVY_CORE || b == Blocks.ANVIL
                || b == Blocks.CHIPPED_ANVIL || b == Blocks.DAMAGED_ANVIL
                || b == Blocks.CAULDRON || b == Blocks.WATER_CAULDRON
                || b == Blocks.IRON_BARS || b == Blocks.IRON_DOOR
                || b == Blocks.IRON_TRAPDOOR || b == Blocks.CHAIN
                || path.contains("copper_block") || path.contains("cut_copper")
                || path.contains("chiseled_copper") || path.contains("copper_bulb")
                || path.contains("copper_grate") || path.contains("copper_door")
                || path.contains("copper_trapdoor") || path.contains("quartz_block")
                || path.contains("smooth_quartz") || path.contains("amethyst_cluster");
    }

    private static int encodeColoredGlass(Block b, String path) {
        if (b == Blocks.GLASS || b == Blocks.GLASS_PANE || b == Blocks.TINTED_GLASS) {
            return (128 << 24);
        }
        if (b == Blocks.SLIME_BLOCK) return packRgba(112, 232, 92, 255);
        if (b == Blocks.HONEY_BLOCK) return packRgba(248, 178, 42, 255);
        if (!path.contains("stained_glass")) return 0;
        if (path.startsWith("red_")) return packRgba(245, 58, 52, 255);
        if (path.startsWith("orange_")) return packRgba(250, 142, 38, 255);
        if (path.startsWith("yellow_")) return packRgba(252, 224, 56, 255);
        if (path.startsWith("lime_")) return packRgba(124, 238, 56, 255);
        if (path.startsWith("green_")) return packRgba(52, 168, 62, 255);
        if (path.startsWith("cyan_")) return packRgba(44, 198, 212, 255);
        if (path.startsWith("light_blue_")) return packRgba(96, 188, 252, 255);
        if (path.startsWith("blue_")) return packRgba(58, 96, 242, 255);
        if (path.startsWith("purple_")) return packRgba(158, 68, 238, 255);
        if (path.startsWith("magenta_")) return packRgba(230, 78, 218, 255);
        if (path.startsWith("pink_")) return packRgba(252, 146, 192, 255);
        if (path.startsWith("brown_")) return packRgba(156, 98, 58, 255);
        if (path.startsWith("white_")) return packRgba(238, 242, 248, 255);
        if (path.startsWith("light_gray_")) return packRgba(188, 194, 202, 255);
        if (path.startsWith("gray_")) return packRgba(118, 124, 134, 255);
        if (path.startsWith("black_")) return packRgba(62, 66, 76, 255);
        return 0;
    }

    private static void classifyLightColor(BlockState state, String path, float[] rgb) {
        if (path.contains("soul")) {
            rgb[0] = 0.22f; rgb[1] = 0.88f; rgb[2] = 1.0f;
        } else if (path.contains("trial_spawner") || path.contains("vault")) {
            if (state.toString().contains("ominous=true")) {
                rgb[0] = 0.22f; rgb[1] = 0.90f; rgb[2] = 0.96f;
            } else {
                rgb[0] = 1.0f; rgb[1] = 0.56f; rgb[2] = 0.18f;
            }
        } else if (path.contains("copper_bulb")) {
            if (path.contains("oxidized")) {
                rgb[0] = 0.62f; rgb[1] = 0.92f; rgb[2] = 0.78f;
            } else if (path.contains("weathered")) {
                rgb[0] = 0.82f; rgb[1] = 0.84f; rgb[2] = 0.56f;
            } else {
                rgb[0] = 1.0f; rgb[1] = 0.68f; rgb[2] = 0.30f;
            }
        } else if (path.contains("sculk")) {
            rgb[0] = 0.14f; rgb[1] = 0.78f; rgb[2] = 0.86f;
        } else if (path.contains("sea_lantern") || path.contains("conduit") || path.contains("prismarine")) {
            rgb[0] = 0.50f; rgb[1] = 0.94f; rgb[2] = 1.0f;
        } else if (path.contains("beacon")) {
            rgb[0] = 0.84f; rgb[1] = 0.96f; rgb[2] = 1.0f;
        } else if (path.contains("redstone")) {
            rgb[0] = 1.0f; rgb[1] = 0.22f; rgb[2] = 0.16f;
        } else if (path.contains("pearlescent_froglight")) {
            rgb[0] = 0.96f; rgb[1] = 0.72f; rgb[2] = 1.0f;
        } else if (path.contains("ochre_froglight")) {
            rgb[0] = 1.0f; rgb[1] = 0.88f; rgb[2] = 0.45f;
        } else if (path.contains("verdant_froglight") || path.contains("glow_lichen") || path.contains("sea_pickle")) {
            rgb[0] = 0.52f; rgb[1] = 1.0f; rgb[2] = 0.62f;
        } else if (path.contains("end_rod")) {
            rgb[0] = 0.96f; rgb[1] = 0.94f; rgb[2] = 1.0f;
        } else if (path.contains("amethyst") || path.contains("crying_obsidian") || path.contains("portal")
                || path.contains("respawn_anchor") || path.contains("enchanting") || path.contains("ender_chest")) {
            rgb[0] = 0.82f; rgb[1] = 0.46f; rgb[2] = 1.0f;
        } else if (path.contains("cave_vines") || path.contains("candle")) {
            rgb[0] = 1.0f; rgb[1] = 0.80f; rgb[2] = 0.36f;
        } else if (path.contains("shroomlight") || path.contains("magma") || path.contains("campfire") || path.contains("fire")) {
            rgb[0] = 1.0f; rgb[1] = 0.52f; rgb[2] = 0.18f;
        } else {
            rgb[0] = 1.0f; rgb[1] = 0.72f; rgb[2] = 0.34f;
        }
    }

    private static int packRgba(int r, int g, int b, int a) {
        return (r & 0xFF) | ((g & 0xFF) << 8) | ((b & 0xFF) << 16) | ((a & 0xFF) << 24);
    }

    /**
     * Called on the main client tick thread: takes fast PalettedContainer.copy() snapshots of only the
     * non-air sections needed and dispatches all heavy block queries to the dedicated worker threads.
     */
    public void scheduleTickScans(ClientLevel level, int playerBlockX, int playerBlockY, int playerBlockZ,
                                  int playerChunkX, int playerChunkZ, Vec3 playerPos, Vec3 look) {
        boolean wantLights = VoxelRayConfig.CLIENT.enableDynamicLights.get()
                || VoxelRayConfig.CLIENT.enableMetallicReflections.get()
                || VoxelRayConfig.CLIENT.enableWaterReflections.get();
        // Always scan nearby glass so clear & stained glass stay 100% transparent in RAY_SHADOW_FRAG even when Colored Light is off!
        boolean wantGlass = true;
        boolean wantReflect = VoxelRayConfig.CLIENT.enableWaterReflections.get()
                || VoxelRayConfig.CLIENT.enableMetallicReflections.get();

        // Dispatch Worker A (Lights + Colored Glass) every 3 ticks or on block change
        if ((wantLights || wantGlass) && (forceLightDirty || (++lightTick % 3 == 0)) && lightJobRunning.compareAndSet(false, true)) {
            forceLightDirty = false;
            int lightSpan = Math.max(2, VoxelRayConfig.CLIENT.dynamicLightChunkRadius.get());
            int halfLow = lightSpan / 2;
            int lMinCx = playerChunkX - halfLow;
            int lMaxCx = playerChunkX + halfLow;
            int lMinCz = playerChunkZ - halfLow;
            int lMaxCz = playerChunkZ + halfLow;
            int minCx = Math.min(lMinCx, (playerBlockX - 32) >> 4);
            int maxCx = Math.max(lMaxCx, (playerBlockX + 31) >> 4);
            int minCz = Math.min(lMinCz, (playerBlockZ - 32) >> 4);
            int maxCz = Math.max(lMaxCz, (playerBlockZ + 31) >> 4);
            int minY = Math.max(level.getMinBuildHeight(), playerBlockY - 32);
            int maxY = Math.min(level.getMaxBuildHeight() - 1, playerBlockY + 32);
            List<SectionSnapshot> snaps = snapshotSections(level, minCx, maxCx, minCz, maxCz, minY, maxY);

            int gMinX = playerBlockX - 32;
            int gMinY = playerBlockY - 16;
            int gMinZ = playerBlockZ - 32;

            lightWorker.execute(() -> {
                try {
                    runLightGlassScan(snaps, wantLights, wantGlass,
                            lMinCx, lMaxCx, lMinCz, lMaxCz, minY, maxY,
                            gMinX, gMinY, gMinZ);
                } finally {
                    lightJobRunning.set(false);
                }
            });
        }

        // Dispatch Worker B (Water + Metallic Reflectors) every 6-10 ticks or on block change
        int reflChunks = Math.max(2, Math.min(8, VoxelRayConfig.CLIENT.waterReflectChunks.get()));
        int reflMod = (reflChunks >= 8) ? 10 : ((reflChunks >= 6) ? 8 : 6);
        if (wantReflect && (forceReflectDirty || (++reflectTick % reflMod == 0)) && reflectJobRunning.compareAndSet(false, true)) {
            forceReflectDirty = false;
            int sizeXZ = reflChunks * 16;
            double lenXZ = Math.hypot(look.x, look.z);
            double fx = (lenXZ > 1e-4) ? (look.x / lenXZ) : 0.0;
            double fz = (lenXZ > 1e-4) ? (look.z / lenXZ) : 1.0;
            int centerX = playerBlockX + (int) Math.round(fx * (sizeXZ * 0.40));
            int centerZ = playerBlockZ + (int) Math.round(fz * (sizeXZ * 0.40));
            int rawMinX = centerX - (sizeXZ / 2);
            int rawMinY = playerBlockY - 12;
            int rawMinZ = centerZ - (sizeXZ / 2);
            // Quantize to 8-block steps with hysteresis so turning the camera never jumps the reflection grid!
            int rMinX, rMinY, rMinZ;
            if (lastReflSizeXZ != sizeXZ || lastReflMinX == Integer.MIN_VALUE
                    || Math.abs(rawMinX - lastReflMinX) >= 6
                    || Math.abs(rawMinZ - lastReflMinZ) >= 6
                    || Math.abs(rawMinY - lastReflMinY) >= 4) {
                rMinX = Math.floorDiv(rawMinX, 8) * 8;
                rMinY = rawMinY;
                rMinZ = Math.floorDiv(rawMinZ, 8) * 8;
                lastReflMinX = rMinX;
                lastReflMinY = rMinY;
                lastReflMinZ = rMinZ;
                lastReflSizeXZ = sizeXZ;
            } else {
                rMinX = lastReflMinX;
                rMinY = lastReflMinY;
                rMinZ = lastReflMinZ;
            }
            int rMaxX = rMinX + sizeXZ - 1;
            int rMaxY = rMinY + WaterReflectionGridBuilder.SIZE_Y - 1;
            int rMaxZ = rMinZ + sizeXZ - 1;

            List<SectionSnapshot> snaps = snapshotSections(level,
                    rMinX >> 4, rMaxX >> 4, rMinZ >> 4, rMaxZ >> 4, rMinY, rMaxY);

            reflectWorker.execute(() -> {
                try {
                    runReflectScan(snaps, sizeXZ, rMinX, rMinY, rMinZ, playerBlockX, playerBlockZ);
                } finally {
                    reflectJobRunning.set(false);
                }
            });
        }
    }

    private static List<SectionSnapshot> snapshotSections(ClientLevel level,
                                                          int minCx, int maxCx, int minCz, int maxCz,
                                                          int minY, int maxY) {
        int minSec = Math.max(level.getMinSection(), minY >> 4);
        int maxSec = Math.min(level.getMaxSection() - 1, maxY >> 4);
        List<SectionSnapshot> list = new ArrayList<>((maxCx - minCx + 1) * (maxCz - minCz + 1) * 2);
        for (int cz = minCz; cz <= maxCz; cz++) {
            for (int cx = minCx; cx <= maxCx; cx++) {
                LevelChunk chunk = (LevelChunk) level.getChunk(cx, cz, ChunkStatus.FULL, false);
                if (chunk == null) continue;
                LevelChunkSection[] sections = chunk.getSections();
                for (int sy = minSec; sy <= maxSec; sy++) {
                    int sIdx = sy - level.getMinSection();
                    if (sIdx < 0 || sIdx >= sections.length) continue;
                    LevelChunkSection sec = sections[sIdx];
                    if (sec == null || sec.hasOnlyAir()) continue;
                    // Defensive PalettedContainer.copy() on main thread -> 100% thread-safe on workers!
                    list.add(new SectionSnapshot(cx, sy, cz, sec.getStates().copy()));
                }
            }
        }
        return list;
    }

    private void runLightGlassScan(List<SectionSnapshot> snaps, boolean wantLights, boolean wantGlass,
                                   int lMinCx, int lMaxCx, int lMinCz, int lMaxCz, int minY, int maxY,
                                   int gMinX, int gMinY, int gMinZ) {
        List<LightEntry> lights = wantLights ? new ArrayList<>(32) : List.of();
        int[] glassGrid = wantGlass ? new int[64 * 32 * 64] : null;
        boolean anyGlass = false;
        boolean anyColored = false;

        for (SectionSnapshot snap : snaps) {
            boolean inLights = wantLights
                    && snap.cx >= lMinCx && snap.cx <= lMaxCx
                    && snap.cz >= lMinCz && snap.cz <= lMaxCz;
            int baseX = snap.cx << 4;
            int baseY = snap.sy << 4;
            int baseZ = snap.cz << 4;
            boolean inGlass = wantGlass
                    && (baseX + 15 >= gMinX && baseX < gMinX + 64)
                    && (baseY + 15 >= gMinY && baseY < gMinY + 32)
                    && (baseZ + 15 >= gMinZ && baseZ < gMinZ + 64);
            if (!inLights && !inGlass) continue;

            PalettedContainer<BlockState> states = snap.states;
            for (int ly = 0; ly < 16; ly++) {
                int wy = baseY + ly;
                boolean yInLight = inLights && wy >= minY && wy <= maxY;
                int gy = wy - gMinY;
                boolean yInGlass = inGlass && gy >= 0 && gy < 32;
                if (!yInLight && !yInGlass) continue;

                for (int lz = 0; lz < 16; lz++) {
                    int wz = baseZ + lz;
                    int gz = wz - gMinZ;
                    boolean zInGlass = yInGlass && gz >= 0 && gz < 64;
                    for (int lx = 0; lx < 16; lx++) {
                        BlockState st = states.get(lx, ly, lz);
                        if (st.isAir()) continue;
                        BlockProps p = getProps(st);
                        if (yInLight && p.lightEmission > 2) {
                            float radius = Math.max(4.5f, p.lightEmission * 1.15f);
                            float yOff = st.canOcclude() ? 0.50f : 0.65f;
                            lights.add(new LightEntry(baseX + lx + 0.5f, wy + yOff, wz + 0.5f,
                                    radius, p.lightR, p.lightG, p.lightB));
                        }
                        if (zInGlass && p.coloredGlassRgba != 0) {
                            int gx = (baseX + lx) - gMinX;
                            if (gx >= 0 && gx < 64) {
                                glassGrid[(gy * 64 + gz) * 64 + gx] = p.coloredGlassRgba;
                                anyGlass = true;
                                if (((p.coloredGlassRgba >>> 24) & 0xFF) >= 200) {
                                    anyColored = true;
                                }
                            }
                        }
                    }
                }
            }
        }
        pendingLightGlass.set(new LightGlassResult(lights, glassGrid, gMinX, gMinY, gMinZ, anyGlass, anyColored));
    }

    private void runReflectScan(List<SectionSnapshot> snaps, int sizeXZ, int rMinX, int rMinY, int rMinZ,
                                int playerBlockX, int playerBlockZ) {
        int[] grid = new int[sizeXZ * WaterReflectionGridBuilder.SIZE_Y * sizeXZ];
        boolean foundWater = false;
        boolean foundMetal = false;
        int maxSolidY = rMinY;

        for (SectionSnapshot snap : snaps) {
            int baseX = snap.cx << 4;
            int baseY = snap.sy << 4;
            int baseZ = snap.cz << 4;
            PalettedContainer<BlockState> states = snap.states;
            for (int ly = 0; ly < 16; ly++) {
                int gy = (baseY + ly) - rMinY;
                if (gy < 0 || gy >= WaterReflectionGridBuilder.SIZE_Y) continue;
                int yOff = gy * sizeXZ;
                for (int lz = 0; lz < 16; lz++) {
                    int wz = baseZ + lz;
                    int gz = wz - rMinZ;
                    if (gz < 0 || gz >= sizeXZ) continue;
                    int rowOff = (yOff + gz) * sizeXZ;
                    for (int lx = 0; lx < 16; lx++) {
                        int wx = baseX + lx;
                        int gx = wx - rMinX;
                        if (gx < 0 || gx >= sizeXZ) continue;
                        BlockState st = states.get(lx, ly, lz);
                        if (st.isAir()) continue;
                        int rgba = getProps(st).waterMetalRgba;
                        if (rgba != 0) {
                            grid[rowOff + gx] = rgba;
                            int a = (rgba >>> 24) & 0xFF;
                            if (a >= 100 && a <= 155) {
                                foundWater = true;
                            } else if (a >= 165 && a <= 220) {
                                if (Math.abs(wx - playerBlockX) <= 16 && Math.abs(wz - playerBlockZ) <= 16) {
                                    foundMetal = true;
                                }
                                int wy = baseY + ly;
                                if (wy > maxSolidY) maxSolidY = wy;
                            } else if (a >= 220) {
                                int wy = baseY + ly;
                                if (wy > maxSolidY) maxSolidY = wy;
                            }
                        }
                    }
                }
            }
        }
        pendingWaterGrid.set(new WaterGridResult(grid, sizeXZ, rMinX, rMinY, rMinZ, foundWater, foundMetal, maxSolidY));
    }

    public LightGlassResult pollLightGlassResult() {
        return pendingLightGlass.getAndSet(null);
    }

    public WaterGridResult pollWaterGridResult() {
        return pendingWaterGrid.getAndSet(null);
    }

    public void resetState() {
        pendingLightGlass.set(null);
        pendingWaterGrid.set(null);
        forceReflectDirty = true;
        forceLightDirty = true;
        lastReflMinX = lastReflMinY = lastReflMinZ = Integer.MIN_VALUE;
        lastReflSizeXZ = -1;
    }
}
