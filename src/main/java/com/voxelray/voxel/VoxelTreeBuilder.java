package com.voxelray.voxel;

import com.voxelray.config.VoxelRayConfig;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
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
import net.minecraft.world.level.block.SugarCaneBlock;
import net.minecraft.world.level.block.StainedGlassPaneBlock;
import net.minecraft.world.level.block.TransparentBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Builds a flat, pointer-free 2-level 64-tree (4x4x4 coarse bitmask + 4x4x4 leaf bitmasks)
 * from loaded Minecraft chunk sections and uploads it to a universal GL_RGBA8 texture.
 * Preserves overlapping sections on chunk-grid shifts so shadows never drop out while walking.
 */
public final class VoxelTreeBuilder {
    public static final int TEX_WIDTH = 2048;
    public static final int MIN_SECTION_Y = -4; // Y = -64
    public static final int SECTION_HEIGHT = 20; // Y = -64 .. 255
    private static final int EMPTY_SECTION = 0xFFFFFFFF;

    private int chunkRadius = -1;
    private int gridDiameter = 0;
    private int originChunkX = Integer.MIN_VALUE;
    private int originChunkZ = Integer.MIN_VALUE;

    private long[][] sectionCoarse = new long[0][];
    private long[][] sectionLeaves = new long[0][];
    private long[][] sectionFolCoarse = new long[0][];
    private long[][] sectionFolLeaves = new long[0][];
    private boolean[] sectionBuilt = new boolean[0];

    private int glTextureId = 0;
    private int allocatedTexHeight = 0;
    private boolean gpuDirty = true;
    private int liveRefreshCursor = 0;

    public void update(ClientLevel level, int playerChunkX, int playerChunkZ) {
        int radius = VoxelRayConfig.CLIENT.voxelChunkRadius.get();
        int diameter = radius * 2 + 1;
        int totalSections = diameter * SECTION_HEIGHT * diameter;

        boolean radiusChanged = (radius != chunkRadius);
        boolean shifted = !radiusChanged && (Math.abs(playerChunkX - originChunkX) >= 2 || Math.abs(playerChunkZ - originChunkZ) >= 2);

        if (radiusChanged || shifted) {
            long[][] newCoarse = new long[totalSections][];
            long[][] newLeaves = new long[totalSections][];
            long[][] newFolCoarse = new long[totalSections][];
            long[][] newFolLeaves = new long[totalSections][];
            boolean[] newBuilt = new boolean[totalSections];

            // Shift existing built sections into the new window so shadows stay intact without reloading!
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

        // Build up to 32 unbuilt sections per tick (prioritizing nearest chunks around player first)
        int builtThisTick = 0;
        int minCx = originChunkX - chunkRadius;
        int minCz = originChunkZ - chunkRadius;
        int center = chunkRadius;

        for (int ring = 0; ring <= chunkRadius && builtThisTick < 32; ring++) {
            for (int czOff = Math.max(0, center - ring); czOff <= Math.min(gridDiameter - 1, center + ring) && builtThisTick < 32; czOff++) {
                for (int cxOff = Math.max(0, center - ring); cxOff <= Math.min(gridDiameter - 1, center + ring) && builtThisTick < 32; cxOff++) {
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
                            buildSection(idx, sections[chunkSecIdx]);
                        } else {
                            sectionCoarse[idx] = null;
                            sectionLeaves[idx] = null;
                            sectionFolCoarse[idx] = null;
                            sectionFolLeaves[idx] = null;
                        }
                        sectionBuilt[idx] = true;
                        gpuDirty = true;
                        builtThisTick++;
                    }
                }
            }
        }
    }

    /**
     * Continuously refreshes nearby chunk sections on the client so newly placed or broken blocks
     * immediately update sun shadows, dynamic light shadows, and colored light (singleplayer & multiplayer!).
     * Only marks gpuDirty when a section's voxel bitmasks actually change.
     */
    public void refreshNearbyLive(ClientLevel level, int playerChunkX, int playerBlockY, int playerChunkZ, BlockPos lookPos) {
        if (gridDiameter == 0) return;

        // 1. Instant refresh of the section at the player's crosshair / interaction block (and player feet)
        if (lookPos != null) {
            rebuildSectionIfChanged(level, lookPos.getX() >> 4, (lookPos.getY() >> 4) - MIN_SECTION_Y, lookPos.getZ() >> 4);
        }
        int playerSy = (playerBlockY >> 4) - MIN_SECTION_Y;
        rebuildSectionIfChanged(level, playerChunkX, playerSy, playerChunkZ);

        // 2. Rolling refresh over 5x5 chunks x 5 vertical sections around player (125 sections, 6/tick = full refresh every ~1s)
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

        long oldCoarse = (sectionCoarse[idx] != null) ? sectionCoarse[idx][0] : 0L;
        long[] oldLeaves = sectionLeaves[idx];
        long oldFolCoarse = (sectionFolCoarse[idx] != null) ? sectionFolCoarse[idx][0] : 0L;
        long[] oldFolLeaves = sectionFolLeaves[idx];

        buildSection(idx, sections[chunkSecIdx]);

        long newCoarse = (sectionCoarse[idx] != null) ? sectionCoarse[idx][0] : 0L;
        long[] newLeaves = sectionLeaves[idx];
        long newFolCoarse = (sectionFolCoarse[idx] != null) ? sectionFolCoarse[idx][0] : 0L;
        long[] newFolLeaves = sectionFolLeaves[idx];
        if (oldCoarse != newCoarse || !Arrays.equals(oldLeaves, newLeaves)
                || oldFolCoarse != newFolCoarse || !Arrays.equals(oldFolLeaves, newFolLeaves)) {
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
        // Thin snow layers (1..5) should never self-shadow as full cubes
        if (block instanceof SnowLayerBlock) {
            return state.getValue(SnowLayerBlock.LAYERS) >= 6;
        }
        // Skip transparent fluids, glass, ice, and carpets
        if (!state.getFluidState().isEmpty() && !state.canOcclude()) {
            return false;
        }
        if (block instanceof TransparentBlock || block instanceof StainedGlassPaneBlock || block instanceof BeaconBeamBlock
                || block == Blocks.GLASS || block == Blocks.GLASS_PANE || block == Blocks.TINTED_GLASS || block == Blocks.ICE
                || state.is(BlockTags.WOOL_CARPETS)) {
            return false;
        }
        // Tree canopies always cast ground shadows (self-shadowing is prevented via the foliage 64-tree)
        if (state.is(BlockTags.LEAVES)) {
            return true;
        }
        // Bamboo stalks & azalea bushes should never turn into full 1x1 shadow cubes
        if (block instanceof BambooStalkBlock || block instanceof BambooSaplingBlock || block instanceof AzaleaBlock) {
            return false;
        }
        // Full opaque blocks
        if (state.canOcclude()) {
            return true;
        }
        // Inspect actual VoxelShape collision geometry for complex blocks (stairs, slabs, fences, walls, doors, modded)
        VoxelShape shape = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        if (shape.isEmpty()) {
            return false;
        }
        AABB b = shape.bounds();
        double dx = b.maxX - b.minX;
        double dy = b.maxY - b.minY;
        double dz = b.maxZ - b.minZ;
        double vol = dx * dy * dz;
        // Thin flat plates (pressure plates, lily pads, flat floor trapdoors) should not become 1x1x1 cubes;
        // vertical structures (fences, walls, doors, pillars) and substantial blocks (slabs, stairs, chests) do cast shadows
        if (dy >= 0.5 && (dx >= 0.18 || dz >= 0.18)) {
            return true;
        }
        return vol >= 0.30;
    }

    private static boolean isFoliage(BlockState state) {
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

    private void buildSection(int idx, LevelChunkSection section) {
        if (section == null || section.hasOnlyAir()) {
            sectionCoarse[idx] = null;
            sectionLeaves[idx] = null;
            sectionFolCoarse[idx] = null;
            sectionFolLeaves[idx] = null;
            return;
        }

        long coarse = 0L;
        long[] tempLeaves = new long[64];
        long folCoarse = 0L;
        long[] tempFolLeaves = new long[64];

        for (int y = 0; y < 16; y++) {
            int cy = y >> 2;
            int ly = y & 3;
            for (int z = 0; z < 16; z++) {
                int cz = z >> 2;
                int lz = z & 3;
                for (int x = 0; x < 16; x++) {
                    BlockState state = section.getBlockState(x, y, z);
                    if (state.isAir()) {
                        continue;
                    }
                    boolean solid = castsShadow(state);
                    boolean fol = isFoliage(state);
                    if (!solid && !fol) {
                        continue;
                    }
                    int cx = x >> 2;
                    int lx = x & 3;
                    int cBit = (cy << 4) | (cz << 2) | cx;
                    int lBit = (ly << 4) | (lz << 2) | lx;
                    if (solid) {
                        coarse |= (1L << cBit);
                        tempLeaves[cBit] |= (1L << lBit);
                    }
                    if (fol) {
                        folCoarse |= (1L << cBit);
                        tempFolLeaves[cBit] |= (1L << lBit);
                    }
                }
            }
        }

        if (coarse == 0L) {
            sectionCoarse[idx] = null;
            sectionLeaves[idx] = null;
        } else {
            int leafCount = Long.bitCount(coarse);
            long[] packedLeaves = new long[leafCount];
            int write = 0;
            for (int i = 0; i < 64; i++) {
                if ((coarse & (1L << i)) != 0L) {
                    packedLeaves[write++] = tempLeaves[i];
                }
            }
            sectionCoarse[idx] = new long[]{coarse};
            sectionLeaves[idx] = packedLeaves;
        }

        if (folCoarse == 0L) {
            sectionFolCoarse[idx] = null;
            sectionFolLeaves[idx] = null;
        } else {
            int folCount = Long.bitCount(folCoarse);
            long[] packedFol = new long[folCount];
            int write = 0;
            for (int i = 0; i < 64; i++) {
                if ((folCoarse & (1L << i)) != 0L) {
                    packedFol[write++] = tempFolLeaves[i];
                }
            }
            sectionFolCoarse[idx] = new long[]{folCoarse};
            sectionFolLeaves[idx] = packedFol;
        }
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
            if (sectionCoarse[i] != null && sectionLeaves[i] != null) {
                totalEntries += 1 + sectionLeaves[i].length;
            }
            if (sectionFolCoarse[i] != null && sectionFolLeaves[i] != null) {
                totalEntries += 1 + sectionFolLeaves[i].length;
            }
        }

        int totalTexels = totalEntries * 2;
        int texHeight = Math.max(1, (totalTexels + TEX_WIDTH - 1) / TEX_WIDTH);
        int byteCapacity = texHeight * TEX_WIDTH * 4;
        ByteBuffer buf = MemoryUtil.memAlloc(byteCapacity);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        try {
            int cursor = totalSections;
            for (int i = 0; i < totalSections; i++) {
                int solidPtr = EMPTY_SECTION;
                if (sectionCoarse[i] != null && sectionLeaves[i] != null) {
                    solidPtr = cursor;
                    cursor += 1 + sectionLeaves[i].length;
                }
                int folPtr = EMPTY_SECTION;
                if (sectionFolCoarse[i] != null && sectionFolLeaves[i] != null) {
                    folPtr = cursor;
                    cursor += 1 + sectionFolLeaves[i].length;
                }
                buf.putInt(solidPtr).putInt(folPtr);
            }
            for (int i = 0; i < totalSections; i++) {
                long[] coarse = sectionCoarse[i];
                long[] leaves = sectionLeaves[i];
                if (coarse != null && leaves != null) {
                    putU64(buf, coarse[0]);
                    for (long leaf : leaves) {
                        putU64(buf, leaf);
                    }
                }
                long[] folCoarse = sectionFolCoarse[i];
                long[] folLeaves = sectionFolLeaves[i];
                if (folCoarse != null && folLeaves != null) {
                    putU64(buf, folCoarse[0]);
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
        } finally {
            MemoryUtil.memFree(buf);
        }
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
        sectionCoarse = new long[0][];
        sectionLeaves = new long[0][];
        sectionFolCoarse = new long[0][];
        sectionFolLeaves = new long[0][];
        sectionBuilt = new boolean[0];
        originChunkX = Integer.MIN_VALUE;
        originChunkZ = Integer.MIN_VALUE;
    }
}
