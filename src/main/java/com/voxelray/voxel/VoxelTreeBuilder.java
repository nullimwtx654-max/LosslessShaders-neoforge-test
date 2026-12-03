package com.voxelray.voxel;

import com.voxelray.config.VoxelRayConfig;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.AzaleaBlock;
import net.minecraft.world.level.block.BambooSaplingBlock;
import net.minecraft.world.level.block.BambooStalkBlock;
import net.minecraft.world.level.block.BeaconBeamBlock;
import net.minecraft.world.level.block.BigDripleafBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BushBlock;
import net.minecraft.world.level.block.GrowingPlantBlock;
import net.minecraft.world.level.block.HangingRootsBlock;
import net.minecraft.world.level.block.MultifaceBlock;
import net.minecraft.world.level.block.PinkPetalsBlock;
import net.minecraft.world.level.block.SmallDripleafBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.StainedGlassPaneBlock;
import net.minecraft.world.level.block.SugarCaneBlock;
import net.minecraft.world.level.block.TransparentBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.IdentityHashMap;

/**
 * Optimized flat, pointer-free 2-level 64-tree (4x4x4 coarse bitmask + 4x4x4 leaf bitmasks)
 * built from loaded Minecraft chunk sections and uploaded to a universal GL_RGBA8 texture.
 *
 * Optimizations:
 * - IdentityHashMap<BlockState, Byte> cache avoids recomputing collision shapes & tags per block.
 * - PalettedContainer.maybeHas() skips pure-air/water/glass sections in O(1) without touching 4096 blocks.
 * - Reusable scratch arrays & zero-allocation change detection in refreshNearbyLive().
 * - Persistent off-heap ByteBuffer avoids memAlloc/memFree churn on every dirty upload.
 * - Time-budgeted per-tick section building (up to 48 sections or 1.5ms/tick) prevents frame spikes.
 */
public final class VoxelTreeBuilder {
    public static final int TEX_WIDTH = 2048;
    public static final int MIN_SECTION_Y = -4; // Y = -64
    public static final int SECTION_HEIGHT = 20; // Y = -64 .. 255
    private static final int EMPTY_SECTION = 0xFFFFFFFF;

    private static final byte FLAG_SOLID = 1;
    private static final byte FLAG_FOLIAGE = 2;
    private static final long TICK_BUILD_BUDGET_NS = 1_500_000L; // 1.5 ms cap per tick

    private static final IdentityHashMap<BlockState, Byte> STATE_FLAGS_CACHE = new IdentityHashMap<>(512);

    private int chunkRadius = -1;
    private int gridDiameter = 0;
    private int originChunkX = Integer.MIN_VALUE;
    private int originChunkZ = Integer.MIN_VALUE;

    private long[] sectionCoarse = new long[0];
    private long[][] sectionLeaves = new long[0][];
    private long[] sectionFolCoarse = new long[0];
    private long[][] sectionFolLeaves = new long[0][];
    private boolean[] sectionBuilt = new boolean[0];

    // Reusable scratch buffers to eliminate per-section heap allocations
    private final long[] scratchLeaves = new long[64];
    private final long[] scratchFolLeaves = new long[64];

    private int glTextureId = 0;
    private int allocatedTexHeight = 0;
    private ByteBuffer uploadBuf = null;
    private int uploadBufCapacity = 0;
    private boolean gpuDirty = true;
    private int liveRefreshCursor = 0;

    private static byte getStateFlags(BlockState state) {
        if (state.isAir()) {
            return 0;
        }
        Byte cached = STATE_FLAGS_CACHE.get(state);
        if (cached != null) {
            return cached;
        }
        byte flags = 0;
        if (castsShadow(state)) flags |= FLAG_SOLID;
        if (isFoliage(state)) flags |= FLAG_FOLIAGE;
        if (STATE_FLAGS_CACHE.size() < 8192) {
            STATE_FLAGS_CACHE.put(state, flags);
        }
        return flags;
    }

    private static boolean isRelevantState(BlockState state) {
        return getStateFlags(state) != 0;
    }

    public void update(ClientLevel level, int playerChunkX, int playerChunkZ) {
        update(level, playerChunkX, playerChunkZ, false);
    }

    public void update(ClientLevel level, int playerChunkX, int playerChunkZ, boolean warmupBoost) {
        int radius = VoxelRayConfig.CLIENT.voxelChunkRadius.get();
        int diameter = radius * 2 + 1;
        int totalSections = diameter * SECTION_HEIGHT * diameter;

        boolean radiusChanged = (radius != chunkRadius);
        boolean shifted = !radiusChanged && (Math.abs(playerChunkX - originChunkX) >= 2 || Math.abs(playerChunkZ - originChunkZ) >= 2);

        if (radiusChanged || shifted) {
            long[] newCoarse = new long[totalSections];
            long[][] newLeaves = new long[totalSections][];
            long[] newFolCoarse = new long[totalSections];
            long[][] newFolLeaves = new long[totalSections][];
            boolean[] newBuilt = new boolean[totalSections];

            // Preserve overlapping built sections on shift so shadows never drop out while walking
            if (shifted && gridDiameter == diameter && originChunkX != Integer.MIN_VALUE) {
                int oldMinCx = originChunkX - chunkRadius;
                int oldMinCz = originChunkZ - chunkRadius;
                int newMinCx = playerChunkX - radius;
                int newMinCz = playerChunkZ - radius;
                int dx = newMinCx - oldMinCx;
                int dz = newMinCz - oldMinCz;

                for (int czOff = 0; czOff < diameter; czOff++) {
                    int oldCzOff = czOff + dz;
                    if (oldCzOff < 0 || oldCzOff >= diameter) continue;
                    for (int cxOff = 0; cxOff < diameter; cxOff++) {
                        int oldCxOff = cxOff + dx;
                        if (oldCxOff < 0 || oldCxOff >= diameter) continue;
                        for (int sy = 0; sy < SECTION_HEIGHT; sy++) {
                            int oldIdx = (sy * diameter + oldCzOff) * diameter + oldCxOff;
                            int newIdx = (sy * diameter + czOff) * diameter + cxOff;
                            newCoarse[newIdx] = sectionCoarse[oldIdx];
                            newLeaves[newIdx] = sectionLeaves[oldIdx];
                            newFolCoarse[newIdx] = sectionFolCoarse[oldIdx];
                            newFolLeaves[newIdx] = sectionFolLeaves[oldIdx];
                            newBuilt[newIdx] = sectionBuilt[oldIdx];
                        }
                    }
                }
            }

            chunkRadius = radius;
            gridDiameter = diameter;
            originChunkX = playerChunkX;
            originChunkZ = playerChunkZ;
            sectionCoarse = newCoarse;
            sectionLeaves = newLeaves;
            sectionFolCoarse = newFolCoarse;
            sectionFolLeaves = newFolLeaves;
            sectionBuilt = newBuilt;
            gpuDirty = true;
        }

        // Build up to 48 unbuilt sections per tick (160 / 6ms during initial world-load warmup)
        int maxPerTick = warmupBoost ? 160 : 48;
        long budgetNs = warmupBoost ? 6_000_000L : TICK_BUILD_BUDGET_NS;
        int builtThisTick = 0;
        long deadlineNs = System.nanoTime() + budgetNs;
        int minCx = originChunkX - chunkRadius;
        int minCz = originChunkZ - chunkRadius;
        int center = chunkRadius;

        outer:
        for (int ring = 0; ring <= chunkRadius && builtThisTick < maxPerTick; ring++) {
            for (int czOff = Math.max(0, center - ring); czOff <= Math.min(gridDiameter - 1, center + ring) && builtThisTick < maxPerTick; czOff++) {
                for (int cxOff = Math.max(0, center - ring); cxOff <= Math.min(gridDiameter - 1, center + ring) && builtThisTick < maxPerTick; cxOff++) {
                    if (ring > 0 && Math.abs(cxOff - center) < ring && Math.abs(czOff - center) < ring) {
                        continue;
                    }
                    int cx = minCx + cxOff;
                    int cz = minCz + czOff;
                    LevelChunk chunk = (LevelChunk) level.getChunk(cx, cz, ChunkStatus.FULL, false);
                    if (chunk == null) {
                        continue;
                    }
                    LevelChunkSection[] sections = chunk.getSections();
                    for (int sy = 0; sy < SECTION_HEIGHT; sy++) {
                        int idx = sectionIndex(cxOff, sy, czOff);
                        if (sectionBuilt[idx]) {
                            continue;
                        }
                        int chunkSecIdx = (MIN_SECTION_Y + sy) - level.getMinSection();
                        if (chunkSecIdx >= 0 && chunkSecIdx < sections.length) {
                            buildSection(idx, sections[chunkSecIdx], false);
                        } else {
                            clearSection(idx);
                        }
                        sectionBuilt[idx] = true;
                        gpuDirty = true;
                        builtThisTick++;
                        if (builtThisTick >= maxPerTick || ((builtThisTick & 3) == 0 && System.nanoTime() >= deadlineNs)) {
                            break outer;
                        }
                    }
                }
            }
        }
    }

    /**
     * Continuously refreshes nearby chunk sections on the client so newly placed or broken blocks
     * immediately update shadows with zero heap allocation when nothing changed.
     */
    public void refreshNearbyLive(ClientLevel level, int playerChunkX, int playerBlockY, int playerChunkZ, BlockPos lookPos) {
        if (gridDiameter == 0) return;

        if (lookPos != null) {
            rebuildSectionIfChanged(level, lookPos.getX() >> 4, (lookPos.getY() >> 4) - MIN_SECTION_Y, lookPos.getZ() >> 4);
        }
        int playerSy = (playerBlockY >> 4) - MIN_SECTION_Y;
        rebuildSectionIfChanged(level, playerChunkX, playerSy, playerChunkZ);

        // Rolling refresh over 5x5 chunks x 5 vertical sections around player (6/tick)
        final int hSpan = 5;
        final int vSpan = 5;
        final int total = hSpan * hSpan * vSpan;
        for (int k = 0; k < 6; k++) {
            int slot = liveRefreshCursor % total;
            liveRefreshCursor = (liveRefreshCursor + 1) % total;
            int dx = (slot % hSpan) - 2;
            int dz = ((slot / hSpan) % hSpan) - 2;
            int dy = (slot / (hSpan * hSpan)) - 2;
            rebuildSectionIfChanged(level, playerChunkX + dx, playerSy + dy, playerChunkZ + dz);
        }
    }

    private void rebuildSectionIfChanged(ClientLevel level, int cx, int sy, int cz) {
        if (sy < 0 || sy >= SECTION_HEIGHT) return;
        int cxOff = cx - (originChunkX - chunkRadius);
        int czOff = cz - (originChunkZ - chunkRadius);
        if (cxOff < 0 || cxOff >= gridDiameter || czOff < 0 || czOff >= gridDiameter) return;

        int idx = sectionIndex(cxOff, sy, czOff);
        if (!sectionBuilt[idx]) return;

        LevelChunk chunk = (LevelChunk) level.getChunk(cx, cz, ChunkStatus.FULL, false);
        if (chunk == null) return;
        LevelChunkSection[] sections = chunk.getSections();
        int chunkSecIdx = (MIN_SECTION_Y + sy) - level.getMinSection();
        if (chunkSecIdx < 0 || chunkSecIdx >= sections.length) return;

        if (buildSection(idx, sections[chunkSecIdx], true)) {
            gpuDirty = true;
        }
    }

    public void invalidateAll() {
        Arrays.fill(sectionBuilt, false);
        gpuDirty = true;
    }

    public void invalidateBlock(BlockPos pos) {
        if (gridDiameter == 0) {
            return;
        }
        int cx = pos.getX() >> 4;
        int cz = pos.getZ() >> 4;
        int sy = (pos.getY() >> 4) - MIN_SECTION_Y;
        int cxOff = cx - (originChunkX - chunkRadius);
        int czOff = cz - (originChunkZ - chunkRadius);
        if (cxOff >= 0 && cxOff < gridDiameter && czOff >= 0 && czOff < gridDiameter
                && sy >= 0 && sy < SECTION_HEIGHT) {
            sectionBuilt[sectionIndex(cxOff, sy, czOff)] = false;
        }
    }

    private static boolean castsShadow(BlockState state) {
        if (state.isAir()) {
            return false;
        }
        Block block = state.getBlock();
        if (block instanceof SnowLayerBlock) {
            return state.getValue(SnowLayerBlock.LAYERS) >= 6;
        }
        if (!state.getFluidState().isEmpty() && !state.canOcclude()) {
            return false;
        }
        if (block instanceof TransparentBlock || block instanceof StainedGlassPaneBlock || block instanceof BeaconBeamBlock
                || block == Blocks.GLASS || block == Blocks.GLASS_PANE || block == Blocks.TINTED_GLASS || block == Blocks.ICE
                || state.is(BlockTags.WOOL_CARPETS)) {
            return false;
        }
        if (state.is(BlockTags.LEAVES)) {
            return true;
        }
        if (block instanceof BambooStalkBlock || block instanceof BambooSaplingBlock || block instanceof AzaleaBlock) {
            return false;
        }
        if (state.canOcclude()) {
            return true;
        }
        VoxelShape shape = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        if (shape.isEmpty()) {
            return false;
        }
        AABB b = shape.bounds();
        double dx = b.maxX - b.minX;
        double dy = b.maxY - b.minY;
        double dz = b.maxZ - b.minZ;
        double vol = dx * dy * dz;
        if (dy >= 0.5 && (dx >= 0.18 || dz >= 0.18)) {
            return true;
        }
        return vol >= 0.30;
    }

    public static boolean isFoliage(BlockState state) {
        if (state.isAir()) {
            return false;
        }
        if (state.is(BlockTags.LEAVES)
                || state.is(BlockTags.FLOWERS)
                || state.is(BlockTags.SAPLINGS)
                || state.is(BlockTags.CROPS)
                || state.is(BlockTags.REPLACEABLE_BY_TREES)) {
            return true;
        }
        Block block = state.getBlock();
        return block instanceof BushBlock
                || block instanceof BambooStalkBlock
                || block instanceof BambooSaplingBlock
                || block instanceof VineBlock
                || block instanceof GrowingPlantBlock
                || block instanceof MultifaceBlock
                || block instanceof SugarCaneBlock
                || block instanceof HangingRootsBlock
                || block instanceof BigDripleafBlock
                || block instanceof SmallDripleafBlock
                || block instanceof PinkPetalsBlock;
    }

    private void clearSection(int idx) {
        sectionCoarse[idx] = 0L;
        sectionLeaves[idx] = null;
        sectionFolCoarse[idx] = 0L;
        sectionFolLeaves[idx] = null;
    }

    /**
     * Builds a section's 64-tree bitmasks into reusable scratch arrays.
     * When {@code onlyIfChanged} is true, compares against existing bitmasks before allocating.
     * Returns true if the section's bitmasks changed.
     */
    private boolean buildSection(int idx, LevelChunkSection section, boolean onlyIfChanged) {
        if (section == null || section.hasOnlyAir() || !section.maybeHas(VoxelTreeBuilder::isRelevantState)) {
            boolean hadData = (sectionCoarse[idx] != 0L) || (sectionFolCoarse[idx] != 0L);
            if (hadData) {
                clearSection(idx);
            }
            return hadData;
        }

        long coarse = 0L;
        long folCoarse = 0L;
        Arrays.fill(scratchLeaves, 0L);
        Arrays.fill(scratchFolLeaves, 0L);

        PalettedContainer<BlockState> states = section.getStates();
        for (int y = 0; y < 16; y++) {
            int cyShift = (y >> 2) << 4;
            int lyShift = (y & 3) << 4;
            for (int z = 0; z < 16; z++) {
                int czBits = cyShift | ((z >> 2) << 2);
                int lzBits = lyShift | ((z & 3) << 2);
                for (int x = 0; x < 16; x++) {
                    BlockState state = states.get(x, y, z);
                    byte flags = getStateFlags(state);
                    if (flags == 0) {
                        continue;
                    }
                    int cBit = czBits | (x >> 2);
                    long cMask = 1L << cBit;
                    long lMask = 1L << (lzBits | (x & 3));
                    if ((flags & FLAG_SOLID) != 0) {
                        coarse |= cMask;
                        scratchLeaves[cBit] |= lMask;
                    }
                    if ((flags & FLAG_FOLIAGE) != 0) {
                        folCoarse |= cMask;
                        scratchFolLeaves[cBit] |= lMask;
                    }
                }
            }
        }

        if (onlyIfChanged
                && coarse == sectionCoarse[idx]
                && folCoarse == sectionFolCoarse[idx]
                && matchesPacked(coarse, scratchLeaves, sectionLeaves[idx])
                && matchesPacked(folCoarse, scratchFolLeaves, sectionFolLeaves[idx])) {
            return false;
        }

        sectionCoarse[idx] = coarse;
        sectionLeaves[idx] = packLeaves(coarse, scratchLeaves);
        sectionFolCoarse[idx] = folCoarse;
        sectionFolLeaves[idx] = packLeaves(folCoarse, scratchFolLeaves);
        return true;
    }

    private static boolean matchesPacked(long coarse, long[] scratch, long[] existing) {
        if (coarse == 0L) {
            return existing == null;
        }
        int count = Long.bitCount(coarse);
        if (existing == null || existing.length != count) {
            return false;
        }
        int read = 0;
        long rem = coarse;
        while (rem != 0L) {
            int bit = Long.numberOfTrailingZeros(rem);
            if (existing[read++] != scratch[bit]) {
                return false;
            }
            rem &= (rem - 1L);
        }
        return true;
    }

    private static long[] packLeaves(long coarse, long[] scratch) {
        if (coarse == 0L) {
            return null;
        }
        int count = Long.bitCount(coarse);
        long[] packed = new long[count];
        int write = 0;
        long rem = coarse;
        while (rem != 0L) {
            int bit = Long.numberOfTrailingZeros(rem);
            packed[write++] = scratch[bit];
            rem &= (rem - 1L);
        }
        return packed;
    }

    private int sectionIndex(int cxOff, int sy, int czOff) {
        return (sy * gridDiameter + czOff) * gridDiameter + cxOff;
    }

    public int uploadIfDirty() {
        if (glTextureId == 0) {
            int prevAct = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            int prevT0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            glTextureId = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, glTextureId);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevT0);
            GL13.glActiveTexture(prevAct);
        }

        if (!gpuDirty || sectionCoarse.length == 0) {
            return glTextureId;
        }

        int totalSections = sectionCoarse.length;
        int totalEntries = totalSections;
        for (int i = 0; i < totalSections; i++) {
            if (sectionCoarse[i] != 0L && sectionLeaves[i] != null) {
                totalEntries += 1 + sectionLeaves[i].length;
            }
            if (sectionFolCoarse[i] != 0L && sectionFolLeaves[i] != null) {
                totalEntries += 1 + sectionFolLeaves[i].length;
            }
        }

        int totalTexels = totalEntries * 2;
        int texHeight = Math.max(1, (totalTexels + TEX_WIDTH - 1) / TEX_WIDTH);
        int byteCapacity = texHeight * TEX_WIDTH * 4;
        if (uploadBuf == null || byteCapacity > uploadBufCapacity) {
            if (uploadBuf != null) {
                MemoryUtil.memFree(uploadBuf);
            }
            int allocBytes = Math.max(byteCapacity, 256 * TEX_WIDTH * 4);
            uploadBuf = MemoryUtil.memAlloc(allocBytes);
            uploadBuf.order(ByteOrder.LITTLE_ENDIAN);
            uploadBufCapacity = allocBytes;
        }
        ByteBuffer buf = uploadBuf;
        buf.clear();
        buf.limit(byteCapacity);

        int cursor = totalSections;
        for (int i = 0; i < totalSections; i++) {
            int solidPtr = EMPTY_SECTION;
            if (sectionCoarse[i] != 0L && sectionLeaves[i] != null) {
                solidPtr = cursor;
                cursor += 1 + sectionLeaves[i].length;
            }
            int folPtr = EMPTY_SECTION;
            if (sectionFolCoarse[i] != 0L && sectionFolLeaves[i] != null) {
                folPtr = cursor;
                cursor += 1 + sectionFolLeaves[i].length;
            }
            buf.putInt(solidPtr).putInt(folPtr);
        }
        for (int i = 0; i < totalSections; i++) {
            long coarse = sectionCoarse[i];
            long[] leaves = sectionLeaves[i];
            if (coarse != 0L && leaves != null) {
                putU64(buf, coarse);
                for (long leaf : leaves) {
                    putU64(buf, leaf);
                }
            }
            long folCoarse = sectionFolCoarse[i];
            long[] folLeaves = sectionFolLeaves[i];
            if (folCoarse != 0L && folLeaves != null) {
                putU64(buf, folCoarse);
                for (long leaf : folLeaves) {
                    putU64(buf, leaf);
                }
            }
        }
        while (buf.hasRemaining()) {
            buf.put((byte) 0);
        }
        buf.flip();

        int prevPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        int prevRowLen = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
        int prevSkipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
        int prevSkipPixels = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);
        int prevAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
        int prevActiveTex = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int prevTex0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try {
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);

            GL11.glBindTexture(GL11.GL_TEXTURE_2D, glTextureId);
            if (texHeight > allocatedTexHeight) {
                int allocH = Math.max(texHeight, 256);
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8,
                        TEX_WIDTH, allocH, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
                allocatedTexHeight = allocH;
            }
            GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0,
                    TEX_WIDTH, texHeight, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buf);
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex0);
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, prevRowLen);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, prevSkipRows);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, prevSkipPixels);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlign);
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevPbo);
            GL13.glActiveTexture(prevActiveTex);
        }
        gpuDirty = false;
        return glTextureId;
    }

    private static void putU64(ByteBuffer buf, long val) {
        buf.putInt((int) (val & 0xFFFFFFFFL));
        buf.putInt((int) ((val >>> 32) & 0xFFFFFFFFL));
    }

    public int getGridMinBlockX() { return (originChunkX - chunkRadius) << 4; }
    public int getGridMinBlockY() { return MIN_SECTION_Y << 4; }
    public int getGridMinBlockZ() { return (originChunkZ - chunkRadius) << 4; }
    public int getGridDiameter() { return gridDiameter; }

    public int getTotalSectionCount() { return sectionBuilt.length; }

    public int getBuiltSectionCount() {
        int c = 0;
        for (boolean b : sectionBuilt) {
            if (b) c++;
        }
        return c;
    }

    public void destroy() {
        if (glTextureId != 0) {
            GL11.glDeleteTextures(glTextureId);
            glTextureId = 0;
            allocatedTexHeight = 0;
        }
        if (uploadBuf != null) {
            MemoryUtil.memFree(uploadBuf);
            uploadBuf = null;
            uploadBufCapacity = 0;
        }
        sectionCoarse = new long[0];
        sectionLeaves = new long[0][];
        sectionFolCoarse = new long[0];
        sectionFolLeaves = new long[0][];
        sectionBuilt = new boolean[0];
        originChunkX = Integer.MIN_VALUE;
        originChunkZ = Integer.MIN_VALUE;
    }
}
