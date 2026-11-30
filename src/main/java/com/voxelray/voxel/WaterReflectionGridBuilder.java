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
import net.minecraft.world.level.material.FluidState;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Scans a configurable N x N chunk square (4x4 = 64, 6x6 = 96, or 8x8 = 128 blocks, height = 48 blocks)
 * shifted forward in front of the player's look direction for:
 *  - Still (non-moving) water source blocks -> A = 128 (0.50)
 *  - Metallic / glossy reflector blocks -> RGB + A = 192 (0.75)
 *  - Solid / foliage / lava reflector blocks -> RGB + A = 255 (1.00)
 */
public final class WaterReflectionGridBuilder {
    public static final int SIZE_Y = 48;
    public static final int TEX_WIDTH = 2048;

    private int sizeXZ = 64;
    private int totalBlocks = 64 * SIZE_Y * 64;
    private int texHeight = (totalBlocks + TEX_WIDTH - 1) / TEX_WIDTH;
    private int[] packedGrid = new int[totalBlocks];

    private int minX = Integer.MIN_VALUE;
    private int minY = Integer.MIN_VALUE;
    private int minZ = Integer.MIN_VALUE;
    private boolean hasStillWater = false;
    private boolean hasMetallicBlocks = false;
    private int maxSolidY = 320;

    private int glTextureId = 0;
    private int allocatedTexHeight = -1;
    private boolean dirty = true;
    private int tickCounter = 0;

    public void markDirty() {
        dirty = true;
    }

    public void applyAsyncResult(AsyncWorldScanner.WaterGridResult res) {
        if (res == null) return;
        this.sizeXZ = res.sizeXZ;
        this.totalBlocks = res.packedGrid.length;
        this.texHeight = (this.totalBlocks + TEX_WIDTH - 1) / TEX_WIDTH;
        this.packedGrid = res.packedGrid;
        this.minX = res.minX;
        this.minY = res.minY;
        this.minZ = res.minZ;
        this.hasStillWater = res.hasStillWater;
        this.hasMetallicBlocks = res.hasMetallicBlocks;
        this.maxSolidY = res.maxSolidY;
        this.dirty = true;
    }

    private void ensureGridSize(int chunks) {
        int clamped = Math.max(2, Math.min(8, chunks));
        int targetSize = clamped * 16;
        if (targetSize != sizeXZ) {
            sizeXZ = targetSize;
            totalBlocks = sizeXZ * SIZE_Y * sizeXZ;
            texHeight = (totalBlocks + TEX_WIDTH - 1) / TEX_WIDTH;
            packedGrid = new int[totalBlocks];
            minX = minY = minZ = Integer.MIN_VALUE;
            dirty = true;
        }
    }

    public void update(ClientLevel level, int playerBlockX, int playerBlockY, int playerBlockZ, double lookX, double lookZ) {
        ensureGridSize(VoxelRayConfig.CLIENT.waterReflectChunks.get());

        // Shift the N x N chunk square forward in front of the player's look direction
        double lenXZ = Math.hypot(lookX, lookZ);
        double fx = (lenXZ > 1e-4) ? (lookX / lenXZ) : 0.0;
        double fz = (lenXZ > 1e-4) ? (lookZ / lenXZ) : 1.0;
        double forwardShift = sizeXZ * 0.40;
        int centerX = playerBlockX + (int) Math.round(fx * forwardShift);
        int centerZ = playerBlockZ + (int) Math.round(fz * forwardShift);

        int targetMinX = Math.floorDiv(centerX - (sizeXZ / 2), 8) * 8;
        int targetMinY = playerBlockY - 12; // -12 below player up to +36 above so tall trees & cliffs reflect!
        int targetMinZ = Math.floorDiv(centerZ - (sizeXZ / 2), 8) * 8;

        int moveThresh = (sizeXZ >= 128) ? 8 : ((sizeXZ >= 96) ? 6 : 4);
        int tickMod = (sizeXZ >= 128) ? 10 : ((sizeXZ >= 96) ? 8 : 6);
        boolean moved = Math.abs(targetMinX - minX) >= moveThresh
                || Math.abs(targetMinY - minY) >= 4
                || Math.abs(targetMinZ - minZ) >= moveThresh;

        if (!moved && !dirty && (++tickCounter % tickMod != 0)) {
            return;
        }

        minX = targetMinX;
        minY = targetMinY;
        minZ = targetMinZ;

        boolean foundWater = false;
        boolean foundMetal = false;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int idx = 0;
        for (int dy = 0; dy < SIZE_Y; dy++) {
            int wy = minY + dy;
            for (int dz = 0; dz < sizeXZ; dz++) {
                int wz = minZ + dz;
                for (int dx = 0; dx < sizeXZ; dx++) {
                    pos.set(minX + dx, wy, wz);
                    BlockState state = level.getBlockState(pos);
                    int rgba = encodeBlock(state);
                    packedGrid[idx++] = rgba;
                    int a = (rgba >>> 24) & 0xFF;
                    if (a >= 100 && a <= 155) {
                        foundWater = true;
                    } else if (a >= 165 && a <= 220) {
                        foundMetal = true;
                    }
                }
            }
        }
        hasStillWater = foundWater;
        hasMetallicBlocks = foundMetal;
        dirty = true;
    }

    private static boolean isMetallicOrGlossy(Block b, String path) {
        return b == Blocks.IRON_BLOCK
                || b == Blocks.RAW_IRON_BLOCK
                || b == Blocks.GOLD_BLOCK
                || b == Blocks.RAW_GOLD_BLOCK
                || b == Blocks.DIAMOND_BLOCK
                || b == Blocks.EMERALD_BLOCK
                || b == Blocks.NETHERITE_BLOCK
                || b == Blocks.AMETHYST_BLOCK
                || b == Blocks.BUDDING_AMETHYST
                || b == Blocks.BEACON
                || b == Blocks.LODESTONE
                || b == Blocks.GILDED_BLACKSTONE
                || b == Blocks.HEAVY_CORE
                || b == Blocks.ANVIL
                || b == Blocks.CHIPPED_ANVIL
                || b == Blocks.DAMAGED_ANVIL
                || b == Blocks.CAULDRON
                || b == Blocks.WATER_CAULDRON
                || b == Blocks.IRON_BARS
                || b == Blocks.IRON_DOOR
                || b == Blocks.IRON_TRAPDOOR
                || b == Blocks.CHAIN
                || path.contains("copper_block")
                || path.contains("cut_copper")
                || path.contains("chiseled_copper")
                || path.contains("copper_bulb")
                || path.contains("copper_grate")
                || path.contains("copper_door")
                || path.contains("copper_trapdoor")
                || path.contains("quartz_block")
                || path.contains("smooth_quartz")
                || path.contains("amethyst_cluster");
    }

    private static int encodeBlock(BlockState state) {
        if (state.isAir()) return 0;

        FluidState fs = state.getFluidState();
        if (!fs.isEmpty()) {
            if (fs.is(FluidTags.WATER) && fs.isSource() && !state.canOcclude()) {
                return (128 << 24);
            }
            if (fs.is(FluidTags.LAVA)) {
                return packRgb(255, 118, 28, 255);
            }
            if (!state.canOcclude()) return 0;
        }

        Block b = state.getBlock();
        String path = BuiltInRegistries.BLOCK.getKey(b).getPath();

        if (isMetallicOrGlossy(b, path)) {
            if (b == Blocks.GOLD_BLOCK || b == Blocks.RAW_GOLD_BLOCK) return packRgb(248, 214, 78, 192);
            if (b == Blocks.IRON_BLOCK || b == Blocks.RAW_IRON_BLOCK) return packRgb(226, 232, 238, 192);
            if (b == Blocks.DIAMOND_BLOCK) return packRgb(108, 238, 232, 192);
            if (b == Blocks.EMERALD_BLOCK) return packRgb(74, 224, 116, 192);
            if (b == Blocks.NETHERITE_BLOCK) return packRgb(112, 102, 116, 192);
            if (path.contains("copper")) return packRgb(214, 134, 96, 192);
            if (path.contains("amethyst")) return packRgb(186, 128, 236, 192);
            int col = state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
            int r = Math.max(80, (col >> 16) & 0xFF);
            int g = Math.max(80, (col >> 8) & 0xFF);
            int bl = Math.max(80, col & 0xFF);
            return packRgb(r, g, bl, 192);
        }

        if (state.is(BlockTags.LEAVES)) {
            if (path.contains("cherry")) return packRgb(235, 165, 195, 255);
            if (path.contains("spruce")) return packRgb(42, 78, 48, 255);
            if (path.contains("birch")) return packRgb(92, 138, 62, 255);
            return packRgb(56, 118, 44, 255);
        }
        if (!state.canOcclude()) {
            return 0;
        }

        if (b == Blocks.GRASS_BLOCK) return packRgb(88, 146, 62, 255);
        if (b == Blocks.SAND || b == Blocks.SANDSTONE) return packRgb(218, 204, 152, 255);
        if (b == Blocks.SNOW_BLOCK || b == Blocks.POWDER_SNOW) return packRgb(236, 242, 248, 255);
        if (state.is(BlockTags.LOGS)) return packRgb(108, 78, 48, 255);
        if (state.is(BlockTags.PLANKS)) return packRgb(166, 128, 76, 255);

        int col = state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
        int r = Math.max(28, (col >> 16) & 0xFF);
        int g = Math.max(28, (col >> 8) & 0xFF);
        int bl = Math.max(28, col & 0xFF);
        return packRgb(r, g, bl, 255);
    }

    private static int packRgb(int r, int g, int b, int a) {
        return (r & 0xFF) | ((g & 0xFF) << 8) | ((b & 0xFF) << 16) | ((a & 0xFF) << 24);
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
        if (!dirty && allocatedTexHeight == texHeight) {
            return glTextureId;
        }

        ByteBuffer buf = MemoryUtil.memAlloc(texHeight * TEX_WIDTH * 4);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        try {
            for (int i = 0; i < totalBlocks; i++) {
                buf.putInt(packedGrid[i]);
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
                if (allocatedTexHeight != texHeight) {
                    GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8,
                            TEX_WIDTH, texHeight, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buf);
                    allocatedTexHeight = texHeight;
                } else {
                    GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0,
                            TEX_WIDTH, texHeight, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buf);
                }
            } finally {
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex0);
                GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, prevRowLen);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, prevSkipRows);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, prevSkipPixels);
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlign);
                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevPbo);
                GL13.glActiveTexture(prevActiveTex);
            }
            dirty = false;
        } finally {
            MemoryUtil.memFree(buf);
        }
        return glTextureId;
    }

    public int getMinX() { return minX; }
    public int getMinY() { return minY; }
    public int getMinZ() { return minZ; }
    public int getSizeXZ() { return sizeXZ; }
    public int getMaxSolidY() { return maxSolidY; }
    public boolean hasStillWater() { return hasStillWater && minX != Integer.MIN_VALUE; }
    public boolean hasMetallicBlocks() { return hasMetallicBlocks && minX != Integer.MIN_VALUE; }

    public void destroy() {
        if (glTextureId != 0) {
            GL11.glDeleteTextures(glTextureId);
            glTextureId = 0;
        }
        allocatedTexHeight = -1;
        dirty = true;
        hasStillWater = false;
        hasMetallicBlocks = false;
        minX = minY = minZ = Integer.MIN_VALUE;
    }
}
