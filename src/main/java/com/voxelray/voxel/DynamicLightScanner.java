package com.voxelray.voxel;

import com.voxelray.config.VoxelRayConfig;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.List;

/**
 * Dynamic Light scanner updated for all Minecraft 1.21.1 light-emitting blocks
 * (copper bulbs, trial spawners, vaults, froglights, sculk blocks, glow lichen, candles, etc.).
 * Lava (and lava cauldrons) are intentionally excluded so lava ALWAYS uses normal vanilla lighting.
 */
public final class DynamicLightScanner {
    public static final int MAX_LIGHTS = 24;

    private static final class LightSource {
        final float x, y, z, radius;
        final float r, g, b;
        final double distSqr;

        LightSource(float x, float y, float z, float radius, float r, float g, float b, double distSqr) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.radius = radius;
            this.r = r;
            this.g = g;
            this.b = b;
            this.distSqr = distSqr;
        }
    }

    private final List<LightSource> blockLights = new ArrayList<>(64);
    private static final int LIGHT_TEX_W = MAX_LIGHTS * 4; // 96x1 GL_RGBA8
    private final byte[] texBytes = new byte[LIGHT_TEX_W * 4];
    private int glLightTexId = 0;
    private boolean texAllocated = false;
    private int activeCount = 0;
    private int tickCounter = 0;

    public void applyAsyncLights(AsyncWorldScanner.LightGlassResult res, Vec3 playerPos) {
        if (res == null) return;
        blockLights.clear();
        for (AsyncWorldScanner.LightEntry e : res.blockLights) {
            double dx = e.x - playerPos.x;
            double dy = e.y - playerPos.y;
            double dz = e.z - playerPos.z;
            blockLights.add(new LightSource(e.x, e.y, e.z, e.radius, e.r, e.g, e.b, dx * dx + dy * dy + dz * dz));
        }
    }

    public void updateBlockLights(ClientLevel level, int playerChunkX, int playerChunkZ, Vec3 playerPos) {
        if (++tickCounter % 2 != 0) {
            return;
        }

        blockLights.clear();
        int span = Math.max(2, VoxelRayConfig.CLIENT.dynamicLightChunkRadius.get());
        int halfLow = span / 2;
        int minCx = playerChunkX - halfLow;
        int maxCx = playerChunkX + halfLow;
        int minCz = playerChunkZ - halfLow;
        int maxCz = playerChunkZ + halfLow;

        int minY = Math.max(level.getMinBuildHeight(), (int) Math.floor(playerPos.y) - 32);
        int maxY = Math.min(level.getMaxBuildHeight() - 1, (int) Math.floor(playerPos.y) + 32);
        int minSec = Math.max(level.getMinSection(), minY >> 4);
        int maxSec = Math.min(level.getMaxSection() - 1, maxY >> 4);

        float[] rgb = new float[3];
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
                    int baseY = sy << 4;
                    int baseX = cx << 4;
                    int baseZ = cz << 4;
                    for (int ly = 0; ly < 16; ly++) {
                        int wy = baseY + ly;
                        if (wy < minY || wy > maxY) continue;
                        for (int lz = 0; lz < 16; lz++) {
                            for (int lx = 0; lx < 16; lx++) {
                                BlockState st = sec.getBlockState(lx, ly, lz);
                                if (st.isAir()) continue;
                                // Lava, all fire types, and automatically spreading light blocks stay strictly vanilla!
                                Block blk = st.getBlock();
                                if (isVanillaOnlyLight(st, blk)) {
                                    continue;
                                }
                                int emit = st.getLightEmission();
                                if (emit <= 2) continue;
                                float wx = baseX + lx + 0.5f;
                                float wyf = wy + (st.canOcclude() ? 0.50f : 0.65f);
                                float wz = baseZ + lz + 0.5f;
                                double dx = wx - playerPos.x;
                                double dy = wyf - playerPos.y;
                                double dz = wz - playerPos.z;
                                float radius = Math.max(4.5f, emit * 1.15f);
                                classifyBlockColor(st, rgb);
                                blockLights.add(new LightSource(wx, wyf, wz, radius, rgb[0], rgb[1], rgb[2],
                                        dx * dx + dy * dy + dz * dz));
                            }
                        }
                    }
                }
            }
        }
    }

    public int prepareFrameLights(ClientLevel level, Vec3 camPos, float partialTick) {
        List<LightSource> all = new ArrayList<>(blockLights.size() + 8);
        for (LightSource s : blockLights) {
            double dx = s.x - camPos.x;
            double dy = s.y - camPos.y;
            double dz = s.z - camPos.z;
            all.add(new LightSource(s.x, s.y, s.z, s.radius, s.r, s.g, s.b, dx * dx + dy * dy + dz * dz));
        }

        int span = Math.max(2, VoxelRayConfig.CLIENT.dynamicLightChunkRadius.get());
        double maxEntDist = (span * 0.5 + 0.5) * 16.0;
        double maxEntDist2 = maxEntDist * maxEntDist;
        float[] rgb = new float[3];
        for (Entity ent : level.entitiesForRendering()) {
            if (!ent.isAlive()) continue;
            double d2 = ent.distanceToSqr(camPos);
            if (d2 > maxEntDist2) continue;
            int emit = getEntityLightEmission(ent, rgb);
            if (emit > 2) {
                Vec3 p = ent.getPosition(partialTick);
                float radius = Math.max(4.5f, emit * 1.10f);
                all.add(new LightSource(
                        (float) p.x, (float) (p.y + ent.getBbHeight() * 0.68f), (float) p.z,
                        radius, rgb[0], rgb[1], rgb[2], d2));
            }
        }

        all.sort(Comparator.comparingDouble(l -> l.distSqr));
        int written = 0;
        for (int i = 0; i < all.size() && written < MAX_LIGHTS; i++) {
            LightSource l = all.get(i);
            float dx = (float) (l.x - camPos.x);
            float dy = (float) (l.y - camPos.y);
            float dz = (float) (l.z - camPos.z);
            // Cull lights outside the signed-16 packing range (128.0 blocks) so distant lights never clamp into ghost shapes
            if (Math.abs(dx) > 127.0f || Math.abs(dy) > 127.0f || Math.abs(dz) > 127.0f) {
                continue;
            }
            int base = written * 16; // 4 texels * 4 bytes
            putSigned16(texBytes, base, dx, 128.0f);
            putSigned16(texBytes, base + 2, dy, 128.0f);
            putSigned16(texBytes, base + 4, dz, 128.0f);
            putUnsigned16(texBytes, base + 6, l.radius, 32.0f);
            texBytes[base + 8] = (byte) Math.max(0, Math.min(255, Math.round(l.r * 255.0f)));
            texBytes[base + 9] = (byte) Math.max(0, Math.min(255, Math.round(l.g * 255.0f)));
            texBytes[base + 10] = (byte) Math.max(0, Math.min(255, Math.round(l.b * 255.0f)));
            texBytes[base + 11] = (byte) 255;
            texBytes[base + 12] = 0;
            texBytes[base + 13] = 0;
            texBytes[base + 14] = 0;
            texBytes[base + 15] = (byte) 255;
            written++;
        }
        activeCount = written;
        return activeCount;
    }

    private static boolean isVanillaOnlyLight(BlockState st, Block blk) {
        if (blk == Blocks.LAVA || blk == Blocks.LAVA_CAULDRON || st.getFluidState().is(FluidTags.LAVA)) return true;
        if (st.is(BlockTags.FIRE) || blk == Blocks.FIRE || blk == Blocks.SOUL_FIRE
                || blk == Blocks.CAMPFIRE || blk == Blocks.SOUL_CAMPFIRE
                || blk == Blocks.GLOW_LICHEN || blk == Blocks.CAVE_VINES || blk == Blocks.CAVE_VINES_PLANT
                || blk == Blocks.MAGMA_BLOCK) return true;
        String path = BuiltInRegistries.BLOCK.getKey(blk).getPath();
        return path.contains("fire") || path.contains("sculk") || path.contains("glow_lichen") || path.contains("cave_vines");
    }

    private static int getEntityLightEmission(Entity ent, float[] rgb) {
        String id = BuiltInRegistries.ENTITY_TYPE.getKey(ent.getType()).getPath();
        if (id.contains("blaze") || id.contains("magma")) {
            rgb[0] = 1.0f; rgb[1] = 0.60f; rgb[2] = 0.20f;
            return 12;
        }
        if (id.contains("glow_squid") || id.contains("allay")) {
            rgb[0] = 0.30f; rgb[1] = 0.95f; rgb[2] = 1.0f;
            return 9;
        }
        if (ent instanceof LivingEntity le) {
            int m = getItemLightEmission(le.getMainHandItem(), rgb);
            if (m > 0) return m;
            return getItemLightEmission(le.getOffhandItem(), rgb);
        }
        return 0;
    }

    private static int getItemLightEmission(ItemStack stack, float[] rgb) {
        if (stack.isEmpty()) return 0;
        Item item = stack.getItem();
        if (item == Items.BLAZE_ROD || item == Items.BLAZE_POWDER) {
            rgb[0] = 1.0f; rgb[1] = 0.50f; rgb[2] = 0.15f;
            return 14;
        }
        if (item == Items.GLOW_INK_SAC || item == Items.PRISMARINE_CRYSTALS || item == Items.GLOW_BERRIES) {
            rgb[0] = 0.35f; rgb[1] = 0.95f; rgb[2] = 1.0f;
            return 9;
        }
        if (item instanceof BlockItem bi) {
            Block b = bi.getBlock();
            if (isVanillaOnlyLight(b.defaultBlockState(), b)) return 0;
            BlockState st = b.defaultBlockState();
            int emit = st.getLightEmission();
            if (emit > 2) {
                classifyBlockColor(st, rgb);
                return emit;
            }
        }
        return 0;
    }

    private static void classifyBlockColor(BlockState state, float[] rgb) {
        Block b = state.getBlock();
        String path = BuiltInRegistries.BLOCK.getKey(b).getPath();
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

    private static void putSigned16(byte[] dst, int off, float val, float range) {
        float n = Math.max(0.0f, Math.min(1.0f, (val + range) / (2.0f * range)));
        int iv = Math.round(n * 65535.0f);
        dst[off] = (byte) (iv & 0xFF);
        dst[off + 1] = (byte) ((iv >>> 8) & 0xFF);
    }

    private static void putUnsigned16(byte[] dst, int off, float val, float maxVal) {
        float n = Math.max(0.0f, Math.min(1.0f, val / maxVal));
        int iv = Math.round(n * 65535.0f);
        dst[off] = (byte) (iv & 0xFF);
        dst[off + 1] = (byte) ((iv >>> 8) & 0xFF);
    }

    public int uploadLightTexture() {
        int prevAct = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int prevTex0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        if (glLightTexId == 0) {
            glLightTexId = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, glLightTexId);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        }
        ByteBuffer buf = MemoryUtil.memAlloc(LIGHT_TEX_W * 4);
        int prevPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        int prevRowLen = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
        int prevSkipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
        int prevSkipPixels = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);
        int prevAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
        try {
            buf.put(texBytes).flip();
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, glLightTexId);
            if (!texAllocated) {
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8,
                        LIGHT_TEX_W, 1, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buf);
                texAllocated = true;
            } else {
                GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0,
                        LIGHT_TEX_W, 1, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buf);
            }
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex0);
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, prevRowLen);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, prevSkipRows);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, prevSkipPixels);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlign);
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevPbo);
            GL13.glActiveTexture(prevAct);
            MemoryUtil.memFree(buf);
        }
        return glLightTexId;
    }

    public int getActiveCount() { return activeCount; }

    public void clear() {
        blockLights.clear();
        activeCount = 0;
        if (glLightTexId != 0) {
            GL11.glDeleteTextures(glLightTexId);
            glLightTexId = 0;
        }
        texAllocated = false;
    }
}
