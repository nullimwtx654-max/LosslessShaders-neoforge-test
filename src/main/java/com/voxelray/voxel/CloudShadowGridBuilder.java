package com.voxelray.voxel;

import com.mojang.blaze3d.platform.NativeImage;
import com.voxelray.VoxelRayMod;
import com.voxelray.config.VoxelRayConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.system.MemoryUtil;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Optional;

/**
 * Low-frame-rate cloud shadow block grid.
 * Samples Minecraft's cloud texture (with a blocky procedural fallback) into a discrete 64x64 grid
 * of 4x4-block cells (covering 256x256 world blocks around the player) and updates only every N ticks
 * so clouds cast authentic, practically free moving block shadows.
 */
public final class CloudShadowGridBuilder {
    public static final int GRID_SIZE = 64;
    public static final int CELL_SIZE = 4; // 4 blocks per cell -> 256x256 blocks total
    private static final float CLOUD_BLOCK_SIZE = 12.0f; // Vanilla cloud texel size in blocks
    private static final float CLOUD_SPEED_BLOCKS_PER_TICK = 0.03f;
    private static final ResourceLocation CLOUDS_TEX = ResourceLocation.withDefaultNamespace("textures/environment/clouds.png");

    private boolean cloudMaskLoaded = false;
    private int maskW = 256;
    private int maskH = 256;
    private boolean[] cloudMask = null;

    private final byte[] gridBytes = new byte[GRID_SIZE * GRID_SIZE * 4];
    private int minX = Integer.MIN_VALUE;
    private int minZ = Integer.MIN_VALUE;
    private int tickCounter = 0;
    private boolean dirty = true;
    private boolean ready = false;

    private int glTextureId = 0;
    private boolean allocated = false;
    private ByteBuffer uploadBuf = null;

    private void ensureCloudMaskLoaded() {
        if (cloudMaskLoaded) {
            return;
        }
        cloudMaskLoaded = true;
        try {
            Optional<Resource> res = Minecraft.getInstance().getResourceManager().getResource(CLOUDS_TEX);
            if (res.isPresent()) {
                try (InputStream in = res.get().open(); NativeImage img = NativeImage.read(in)) {
                    int w = img.getWidth();
                    int h = img.getHeight();
                    if (w > 0 && h > 0) {
                        boolean[] mask = new boolean[w * h];
                        for (int y = 0; y < h; y++) {
                            for (int x = 0; x < w; x++) {
                                int abgr = img.getPixelRGBA(x, y);
                                int alpha = (abgr >>> 24) & 0xFF;
                                mask[y * w + x] = (alpha > 128);
                            }
                        }
                        maskW = w;
                        maskH = h;
                        cloudMask = mask;
                        return;
                    }
                }
            }
        } catch (Exception e) {
            VoxelRayMod.LOGGER.debug("Falling back to procedural cloud shadow mask: {}", e.getMessage());
        }
        cloudMask = null;
    }

    private boolean sampleCloudBlock(int cloudCellX, int cloudCellZ) {
        if (cloudMask != null) {
            int tx = Math.floorMod(cloudCellX, maskW);
            int tz = Math.floorMod(cloudCellZ, maskH);
            return cloudMask[tz * maskW + tx];
        }
        // Deterministic blocky fallback pattern if clouds.png isn't accessible
        int bx = Math.floorDiv(cloudCellX, 2);
        int bz = Math.floorDiv(cloudCellZ, 2);
        int h = bx * 374761393 + bz * 668265263;
        h = (h ^ (h >>> 13)) * 1274126177;
        h ^= (h >>> 16);
        return (h & 0xFF) > 155;
    }

    public void update(ClientLevel level, int playerBlockX, int playerBlockZ) {
        if (!VoxelRayConfig.CLIENT.enableCloudShadows.get()) {
            ready = false;
            return;
        }
        float cloudH = level.effects().getCloudHeight();
        if (Float.isNaN(cloudH)) {
            ready = false;
            return;
        }

        ensureCloudMaskLoaded();

        int halfSpan = (GRID_SIZE * CELL_SIZE) / 2;
        int targetMinX = Math.floorDiv(playerBlockX - halfSpan, CELL_SIZE) * CELL_SIZE;
        int targetMinZ = Math.floorDiv(playerBlockZ - halfSpan, CELL_SIZE) * CELL_SIZE;

        boolean movedFar = (minX == Integer.MIN_VALUE)
                || Math.abs(targetMinX - minX) >= 16
                || Math.abs(targetMinZ - minZ) >= 16;

        int interval = Math.max(2, VoxelRayConfig.CLIENT.cloudShadowUpdateTicks.get());
        if (!movedFar && !dirty && (++tickCounter < interval)) {
            return;
        }
        tickCounter = 0;
        minX = targetMinX;
        minZ = targetMinZ;

        // Match Minecraft's westward cloud drift (quantized on low-FPS update ticks)
        double drift = (level.getGameTime() % 2400000L) * (double) CLOUD_SPEED_BLOCKS_PER_TICK;

        int off = 0;
        for (int gz = 0; gz < GRID_SIZE; gz++) {
            double wz = minZ + (gz + 0.5) * CELL_SIZE;
            int cz = (int) Math.floor(wz / CLOUD_BLOCK_SIZE);
            for (int gx = 0; gx < GRID_SIZE; gx++) {
                double wx = minX + (gx + 0.5) * CELL_SIZE + drift;
                int cx = (int) Math.floor(wx / CLOUD_BLOCK_SIZE);
                byte occ = sampleCloudBlock(cx, cz) ? (byte) 255 : (byte) 0;
                gridBytes[off] = occ;
                gridBytes[off + 1] = occ;
                gridBytes[off + 2] = occ;
                gridBytes[off + 3] = (byte) 255;
                off += 4;
            }
        }
        dirty = true;
        ready = true;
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
        if (uploadBuf == null) {
            uploadBuf = MemoryUtil.memAlloc(GRID_SIZE * GRID_SIZE * 4);
        }
        uploadBuf.clear();
        uploadBuf.put(gridBytes).flip();

        int prevPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        int prevRowLen = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
        int prevSkipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
        int prevSkipPixels = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);
        int prevAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
        int prevAct = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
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
                        GRID_SIZE, GRID_SIZE, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, uploadBuf);
                allocated = true;
            } else {
                GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0,
                        GRID_SIZE, GRID_SIZE, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, uploadBuf);
            }
            dirty = false;
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex0);
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, prevRowLen);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, prevSkipRows);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, prevSkipPixels);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlign);
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevPbo);
            GL13.glActiveTexture(prevAct);
        }
        return glTextureId;
    }

    public boolean isReady() { return ready; }
    public int getMinX() { return minX; }
    public int getMinZ() { return minZ; }

    public void destroy() {
        if (glTextureId != 0) {
            GL11.glDeleteTextures(glTextureId);
            glTextureId = 0;
        }
        if (uploadBuf != null) {
            MemoryUtil.memFree(uploadBuf);
            uploadBuf = null;
        }
        allocated = false;
        dirty = true;
        ready = false;
        minX = minZ = Integer.MIN_VALUE;
        tickCounter = 0;
        cloudMaskLoaded = false;
        cloudMask = null;
    }
}
