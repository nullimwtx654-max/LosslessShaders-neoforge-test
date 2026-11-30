package com.voxelray.voxel;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.BeaconBeamBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Scans a 64x32x64 block window (4x4 chunks around the player) for colored transparent blocks
 * (stained glass, stained glass panes, slime, honey, and modded BeaconBeamBlock / colored glass).
 * Normal clear glass and clear glass panes are ignored.
 *
 * Zero-cost fast path: if no colored transparent blocks exist in range, sets hasAnyColored = false
 * so the GPU skips the colored sunlight pass completely.
 */
public final class ColoredGlassGridBuilder {
    public static final int SIZE_X = 64; // 4 chunks
    public static final int SIZE_Y = 32;
    public static final int SIZE_Z = 64; // 4 chunks
    public static final int TEX_WIDTH = 2048;
    private static final int TOTAL_BLOCKS = SIZE_X * SIZE_Y * SIZE_Z; // 131072
    private static final int TEX_HEIGHT = (TOTAL_BLOCKS + TEX_WIDTH - 1) / TEX_WIDTH; // 64 rows

    private int[] packedColors = new int[TOTAL_BLOCKS];
    private int minX = Integer.MIN_VALUE;
    private int minY = Integer.MIN_VALUE;
    private int minZ = Integer.MIN_VALUE;
    private boolean hasAnyColored = false;
    private boolean hasAnyGlass = false;

    private int glTextureId = 0;
    private boolean allocated = false;
    private boolean dirty = true;
    private int tickCounter = 0;

    public void markDirty() {
        dirty = true;
    }

    public void applyAsyncResult(AsyncWorldScanner.LightGlassResult res) {
        if (res == null || res.coloredGlassGrid == null) return;
        this.packedColors = res.coloredGlassGrid;
        this.minX = res.glassMinX;
        this.minY = res.glassMinY;
        this.minZ = res.glassMinZ;
        this.hasAnyGlass = res.hasAnyGlass;
        this.hasAnyColored = res.hasAnyColoredGlass;
        this.dirty = true;
    }

    public void update(ClientLevel level, int playerBlockX, int playerBlockY, int playerBlockZ) {
        int targetMinX = playerBlockX - (SIZE_X / 2);
        int targetMinY = playerBlockY - (SIZE_Y / 2) + 4;
        int targetMinZ = playerBlockZ - (SIZE_Z / 2);

        boolean moved = Math.abs(targetMinX - minX) >= 4
                || Math.abs(targetMinY - minY) >= 3
                || Math.abs(targetMinZ - minZ) >= 4;

        if (!moved && !dirty && (++tickCounter % 4 != 0)) {
            return;
        }

        minX = targetMinX;
        minY = targetMinY;
        minZ = targetMinZ;

        boolean foundColored = false;
        boolean foundGlass = false;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int idx = 0;
        for (int dy = 0; dy < SIZE_Y; dy++) {
            int wy = minY + dy;
            for (int dz = 0; dz < SIZE_Z; dz++) {
                int wz = minZ + dz;
                for (int dx = 0; dx < SIZE_X; dx++) {
                    pos.set(minX + dx, wy, wz);
                    BlockState state = level.getBlockState(pos);
                    int rgba = getColoredTransparentRgba(state);
                    packedColors[idx++] = rgba;
                    int a = (rgba >>> 24) & 0xFF;
                    if (a >= 200) {
                        foundColored = true;
                        foundGlass = true;
                    } else if (a >= 64) {
                        foundGlass = true;
                    }
                }
            }
        }
        hasAnyColored = foundColored;
        hasAnyGlass = foundGlass;
        dirty = true;
    }

    /**
     * Returns packed little-endian RGBA (R | G<<8 | B<<16 | 0xFF<<24) for colored transparent blocks,
     * or 0 for air, solid blocks, and normal clear glass/panes.
     */
    private static int getColoredTransparentRgba(BlockState state) {
        if (state.isAir()) return 0;
        Block block = state.getBlock();
        // Mark normal clear glass & panes with A = 128 (ignored for color tinting, but lit on all sides when sunlit!)
        if (block == Blocks.GLASS || block == Blocks.GLASS_PANE) {
            return (255) | (255 << 8) | (255 << 16) | (128 << 24);
        }
        if (block instanceof BeaconBeamBlock bbb) {
            int argb = bbb.getColor().getTextureDiffuseColor();
            int r = (argb >> 16) & 0xFF;
            int g = (argb >> 8) & 0xFF;
            int b = argb & 0xFF;
            return (r) | (g << 8) | (b << 16) | (0xFF << 24);
        }
        if (block == Blocks.SLIME_BLOCK) {
            return (115) | (225 << 8) | (105 << 16) | (0xFF << 24);
        }
        if (block == Blocks.HONEY_BLOCK) {
            return (245) | (185 << 8) | (55 << 16) | (0xFF << 24);
        }
        if (!state.canOcclude()) {
            String path = BuiltInRegistries.BLOCK.getKey(block).getPath();
            if (path.contains("stained_glass") || path.contains("colored_glass") || path.contains("tinted_glass")) {
                int rgb = state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
                int r = Math.max(40, (rgb >> 16) & 0xFF);
                int g = Math.max(40, (rgb >> 8) & 0xFF);
                int b = Math.max(40, rgb & 0xFF);
                return (r) | (g << 8) | (b << 16) | (0xFF << 24);
            }
        }
        return 0;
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
        if (!dirty && allocated) {
            return glTextureId;
        }

        ByteBuffer buf = MemoryUtil.memAlloc(TEX_HEIGHT * TEX_WIDTH * 4);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        try {
            for (int i = 0; i < TOTAL_BLOCKS; i++) {
                buf.putInt(packedColors[i]);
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
                if (!allocated) {
                    GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8,
                            TEX_WIDTH, TEX_HEIGHT, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buf);
                    allocated = true;
                } else {
                    GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0,
                            TEX_WIDTH, TEX_HEIGHT, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buf);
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
    public boolean hasAnyColoredBlocks() { return hasAnyColored && minX != Integer.MIN_VALUE; }
    public boolean hasAnyGlassBlocks() { return hasAnyGlass && minX != Integer.MIN_VALUE; }

    public void destroy() {
        if (glTextureId != 0) {
            GL11.glDeleteTextures(glTextureId);
            glTextureId = 0;
        }
        allocated = false;
        dirty = true;
        hasAnyColored = false;
        minX = minY = minZ = Integer.MIN_VALUE;
    }
}
