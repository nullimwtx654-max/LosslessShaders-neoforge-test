package com.voxelray.render;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.voxelray.config.VoxelRayConfig;
import com.voxelray.config.VoxelRayWarmupScreen;
import com.voxelray.voxel.CloudShadowGridBuilder;
import com.voxelray.voxel.ColoredGlassGridBuilder;
import com.voxelray.voxel.AsyncWorldScanner;
import com.voxelray.voxel.WaterReflectionGridBuilder;
import net.minecraft.world.level.LightLayer;
import com.voxelray.voxel.DynamicLightScanner;
import com.voxelray.voxel.SubVoxelGridBuilder;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ShieldItem;
import com.voxelray.voxel.VoxelTreeBuilder;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BiomeTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.minecraft.client.renderer.FogRenderer;
import net.minecraft.world.level.material.FogType;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.event.ViewportEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryStack;

import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Native NeoForge post-world pass executing 64-tree raytraced shadows, dynamic biome/weather/time
 * atmosphere, volumetric god rays, contact AO, and optional experimental 3D-model/sub-voxel rays.
 */
public final class VoxelRayRenderer {
    private static final VoxelTreeBuilder TREE_BUILDER = new VoxelTreeBuilder();
    private static final SubVoxelGridBuilder SUB_VOXEL_BUILDER = new SubVoxelGridBuilder();
    private static final DynamicLightScanner DYN_LIGHT_SCANNER = new DynamicLightScanner();
    private static final ColoredGlassGridBuilder COLORED_GLASS_BUILDER = new ColoredGlassGridBuilder();
    private static final WaterReflectionGridBuilder WATER_REFLECT_BUILDER = new WaterReflectionGridBuilder();
    private static final CloudShadowGridBuilder CLOUD_SHADOW_BUILDER = new CloudShadowGridBuilder();
    private static final AsyncWorldScanner ASYNC_SCANNER = new AsyncWorldScanner();
    private static float smoothedSkyAdapt = 1.0f;
    private static final VoxelRayShaderProgram SHADERS = new VoxelRayShaderProgram();

    // Smoothly lerped dynamic atmosphere colors so biome/weather/time transitions never snap
    private static float curLitR = 1.0f, curLitG = 1.0f, curLitB = 1.0f;
    private static float curShdR = 0.90f, curShdG = 0.92f, curShdB = 0.98f;
    private static float curHazeR = 0.74f, curHazeG = 0.84f, curHazeB = 0.96f;
    private static float curCloudTopR = 1.0f, curCloudTopG = 1.0f, curCloudTopB = 1.0f;
    private static float curCloudBotR = 0.78f, curCloudBotG = 0.84f, curCloudBotB = 0.94f;
    private static boolean paletteInitialized = false;
    private static boolean warmupPending = false;
    private static boolean warmupActive = false;
    private static int frameParity = 0;

    public static void markWarmupDone() {
        warmupPending = false;
        warmupActive = false;
    }

    public static float getWarmupProgress() {
        int total = TREE_BUILDER.getTotalSectionCount();
        if (total <= 0) return 0.0f;
        return Math.min(1.0f, (float) TREE_BUILDER.getBuiltSectionCount() / (float) total);
    }

    // Debug /debug ray lock 2nd camera state
    private static boolean rayLockActive = false;
    private static boolean pendingRayLockCapture = false;
    private static Vec3 lockedCamPos = Vec3.ZERO;
    private static final Matrix4f lockedProjView = new Matrix4f();
    private static final Matrix4f lockedInvProjView = new Matrix4f();

    public static boolean isRayLockActive() {
        return rayLockActive || pendingRayLockCapture;
    }

    public static boolean toggleRayLockFromUi() {
        if (rayLockActive || pendingRayLockCapture) {
            rayLockActive = false;
            pendingRayLockCapture = false;
            return false;
        }
        pendingRayLockCapture = true;
        return true;
    }

    private VoxelRayRenderer() {
    }

    @SubscribeEvent
    public static void onLoggingIn(ClientPlayerNetworkEvent.LoggingIn event) {
        if (VoxelRayConfig.isActive() && VoxelRayConfig.CLIENT.enableWarmupScreen.get()) {
            warmupPending = true;
            warmupActive = false;
        }
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        if (!VoxelRayConfig.isActive()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.player == null) {
            return;
        }
        if (warmupPending && mc.screen == null) {
            warmupPending = false;
            warmupActive = true;
            mc.setScreen(new VoxelRayWarmupScreen());
        }
        TREE_BUILDER.update(level, mc.player.chunkPosition().x, mc.player.chunkPosition().z, warmupActive);
        BlockPos lookPos = (mc.hitResult instanceof BlockHitResult bhr) ? bhr.getBlockPos() : null;
        TREE_BUILDER.refreshNearbyLive(level, mc.player.chunkPosition().x, mc.player.getBlockY(), mc.player.chunkPosition().z, lookPos);
        if (VoxelRayConfig.CLIENT.enableSubBlockVoxels.get()) {
            SUB_VOXEL_BUILDER.update(level, mc.player.getBlockX(), mc.player.getBlockY(), mc.player.getBlockZ());
        }
        CLOUD_SHADOW_BUILDER.update(level, mc.player.getBlockX(), mc.player.getBlockZ());
        ASYNC_SCANNER.scheduleTickScans(level,
                mc.player.getBlockX(), mc.player.getBlockY(), mc.player.getBlockZ(),
                mc.player.chunkPosition().x, mc.player.chunkPosition().z,
                mc.player.position(), mc.player.getLookAngle());
        AsyncWorldScanner.LightGlassResult lgRes = ASYNC_SCANNER.pollLightGlassResult();
        if (lgRes != null) {
            DYN_LIGHT_SCANNER.applyAsyncLights(lgRes, mc.player.position());
            COLORED_GLASS_BUILDER.applyAsyncResult(lgRes);
        }
        AsyncWorldScanner.WaterGridResult wgRes = ASYNC_SCANNER.pollWaterGridResult();
        if (wgRes != null) {
            WATER_REFLECT_BUILDER.applyAsyncResult(wgRes);
        }
    }

    @SubscribeEvent
    public static void onBlockChanged(BlockEvent.NeighborNotifyEvent event) {
        if (event.getLevel().isClientSide()) {
            TREE_BUILDER.invalidateBlock(event.getPos());
            SUB_VOXEL_BUILDER.markDirty();
            COLORED_GLASS_BUILDER.markDirty();
            WATER_REFLECT_BUILDER.markDirty();
            ASYNC_SCANNER.markAllDirty();
        }
    }

    @SubscribeEvent
    public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        TREE_BUILDER.destroy();
        SUB_VOXEL_BUILDER.destroy();
        DYN_LIGHT_SCANNER.clear();
        COLORED_GLASS_BUILDER.destroy();
        WATER_REFLECT_BUILDER.destroy();
        CLOUD_SHADOW_BUILDER.destroy();
        ASYNC_SCANNER.resetState();
        smoothedSkyAdapt = 1.0f;
        SHADERS.destroy();
        paletteInitialized = false;
        warmupPending = false;
        warmupActive = false;
        rayLockActive = false;
        pendingRayLockCapture = false;
    }

    private static int appendPosedEntityModelParts(
            Entity entity, float partialTick, int accuracy,
            float[] centers, float[] halfs, float[] rots, int count) {
        int max = VoxelRayShaderProgram.MAX_MODEL_PARTS;
        if (count >= max) return count;

        Vec3 pos = entity.getPosition(partialTick);
        float h = entity.getBbHeight();
        float w = entity.getBbWidth();

        float bodyYawDeg = (entity instanceof LivingEntity le)
                ? Mth.rotLerp(partialTick, le.yBodyRotO, le.yBodyRot)
                : Mth.rotLerp(partialTick, entity.yRotO, entity.getYRot());
        float headYawDeg = (entity instanceof LivingEntity le)
                ? Mth.rotLerp(partialTick, le.yHeadRotO, le.yHeadRot)
                : bodyYawDeg;

        float bodyRad = (float) Math.toRadians(bodyYawDeg);
        float headRad = (float) Math.toRadians(headYawDeg);
        float bc = Mth.cos(bodyRad), bs = Mth.sin(bodyRad);
        float hc = Mth.cos(headRad), hs = Mth.sin(headRad);
        // Right & forward axes for this entity's posed body orientation
        float rx = -bc, rz = -bs;
        float fx = -bs, fz = bc;

        boolean humanoid = (entity instanceof Player) || (h >= 1.35f && h <= 2.95f && w <= 0.9f);
        float walkSwing = 0.0f;
        if (entity instanceof LivingEntity le) {
            float wPos = le.walkAnimation.position(partialTick);
            float wSpd = le.walkAnimation.speed(partialTick);
            walkSwing = Mth.sin(wPos * 0.6662f) * 0.22f * wSpd;
        }

        if (humanoid) {
            boolean isPlayer = entity instanceof Player;
            boolean crouching = entity.isCrouching();
            int effAcc = isPlayer ? 2 : accuracy; // Always full 6-part Steve silhouette for player
            float scale = isPlayer ? (crouching ? 1.0f : (h / 1.80f)) : (h / 1.80f);
            float crouchLean = crouching ? 0.12f : 0.0f;

            // Exact Steve proportions (1.80m standing, 1.50m crouching) with flush attached limbs
            float headHalf = 0.25f * scale;
            float torsoHalfX = 0.25f * scale;
            float torsoHalfY = (crouching ? 0.34f : 0.375f) * scale;
            float torsoHalfZ = 0.125f * scale;
            float legHalfX = 0.125f * scale;
            float legHalfY = ((crouching ? 0.31f : 0.375f) + 0.03f) * scale; // +0.03 ground contact overlap
            float legHalfZ = 0.125f * scale;
            float armHalfX = 0.125f * scale;
            float armHalfY = (crouching ? 0.34f : 0.375f) * scale;
            float armHalfZ = 0.125f * scale;

            float legTopY = (float) pos.y + (crouching ? 0.62f : 0.75f) * scale;
            float legCy = legTopY - legHalfY;
            float torsoCy = legTopY + torsoHalfY - 0.02f;
            float headCy = torsoCy + torsoHalfY + headHalf - 0.02f;

            // Part 1: Head (posed by yHeadRot)
            count = putPart(centers, halfs, rots, count,
                    (float) pos.x + fx * (crouchLean * 1.15f), headCy, (float) pos.z + fz * (crouchLean * 1.15f),
                    headHalf, headHalf, headHalf, hc, hs);
            // Part 2: Torso (posed by yBodyRot)
            count = putPart(centers, halfs, rots, count,
                    (float) pos.x + fx * (crouchLean * 0.65f), torsoCy, (float) pos.z + fz * (crouchLean * 0.65f),
                    torsoHalfX, torsoHalfY, torsoHalfZ, bc, bs);

            if (effAcc >= 1 && count + 2 <= max) {
                // Parts 3 & 4: Flush Left & Right Legs (grounded so feet shadows never detach)
                float legOffX = 0.125f * scale;
                count = putPart(centers, halfs, rots, count,
                        (float) pos.x + rx * legOffX + fx * walkSwing, legCy, (float) pos.z + rz * legOffX + fz * walkSwing,
                        legHalfX, legHalfY, legHalfZ, bc, bs);
                count = putPart(centers, halfs, rots, count,
                        (float) pos.x - rx * legOffX - fx * walkSwing, legCy, (float) pos.z - rz * legOffX - fz * walkSwing,
                        legHalfX, legHalfY, legHalfZ, bc, bs);
            }
            if (effAcc >= 2 && count + 2 <= max) {
                // Parts 5 & 6: Flush Attached Left & Right Arms (offX = torsoHalfX + armHalfX = 0.375)
                float armOffX = 0.375f * scale;
                count = putPart(centers, halfs, rots, count,
                        (float) pos.x + rx * armOffX + fx * (crouchLean * 0.65f - walkSwing), torsoCy, (float) pos.z + rz * armOffX + fz * (crouchLean * 0.65f - walkSwing),
                        armHalfX, armHalfY, armHalfZ, bc, bs);
                count = putPart(centers, halfs, rots, count,
                        (float) pos.x - rx * armOffX + fx * (crouchLean * 0.65f + walkSwing), torsoCy, (float) pos.z - rz * armOffX + fz * (crouchLean * 0.65f + walkSwing),
                        armHalfX, armHalfY, armHalfZ, bc, bs);
            }
            // Per-item-type 3D shadow collision shapes for Mainhand & Offhand
            if (entity instanceof LivingEntity le) {
                float handY = torsoCy - 0.18f * scale;
                float bx = (float) pos.x + fx * (crouchLean * 0.65f);
                float bz = (float) pos.z + fz * (crouchLean * 0.65f);
                ItemStack mainItem = le.getMainHandItem();
                if (!mainItem.isEmpty() && count < max) {
                    count = HeldItemShadowShapes.appendHeldItem(le, mainItem, true,
                            bx - fx * walkSwing, handY, bz - fz * walkSwing,
                            rx, rz, fx, fz, bc, bs, centers, halfs, rots, count);
                }
                ItemStack offItem = le.getOffhandItem();
                if (!offItem.isEmpty() && count < max) {
                    count = HeldItemShadowShapes.appendHeldItem(le, offItem, false,
                            bx + fx * walkSwing, handY, bz + fz * walkSwing,
                            rx, rz, fx, fz, bc, bs, centers, halfs, rots, count);
                }
            }
        } else {
            // Quadruped / non-humanoid / modded entity: posed body + head (plus legs on high accuracy)
            float bodyY = (float) pos.y + h * 0.55f;
            count = putPart(centers, halfs, rots, count,
                    (float) pos.x, bodyY, (float) pos.z,
                    w * 0.44f, h * 0.28f, w * 0.55f, bc, bs);
            if (count < max) {
                count = putPart(centers, halfs, rots, count,
                        (float) pos.x + fx * (w * 0.52f), (float) pos.y + h * 0.72f, (float) pos.z + fz * (w * 0.52f),
                        w * 0.28f, h * 0.24f, w * 0.28f, hc, hs);
            }
            if (accuracy >= 2 && count + 2 <= max) {
                float legH = h * 0.35f;
                count = putPart(centers, halfs, rots, count,
                        (float) pos.x + fx * (w * 0.30f), (float) pos.y + legH * 0.5f, (float) pos.z + fz * (w * 0.30f),
                        w * 0.34f, legH * 0.5f, w * 0.16f, bc, bs);
                count = putPart(centers, halfs, rots, count,
                        (float) pos.x - fx * (w * 0.30f), (float) pos.y + legH * 0.5f, (float) pos.z - fz * (w * 0.30f),
                        w * 0.34f, legH * 0.5f, w * 0.16f, bc, bs);
            }
        }
        return count;
    }

    private static int putPart(float[] centers, float[] halfs, float[] rots, int idx,
                               float cx, float cy, float cz, float hx, float hy, float hz, float c, float s) {
        if (idx >= VoxelRayShaderProgram.MAX_MODEL_PARTS) return idx;
        centers[idx * 3] = cx;
        centers[idx * 3 + 1] = cy;
        centers[idx * 3 + 2] = cz;
        halfs[idx * 3] = hx;
        halfs[idx * 3 + 1] = hy;
        halfs[idx * 3 + 2] = hz;
        rots[idx * 2] = c;
        rots[idx * 2 + 1] = s;
        return idx + 1;
    }



    private static void updateDynamicAtmosphere(ClientLevel level, BlockPos pos, float sunY, float rainLevel, float thunderLevel) {
        float tintStrength = VoxelRayConfig.CLIENT.dynamicTintIntensity.get().floatValue();

        // 1. Painterly Warm-Sun / Saturated Cool-Shadow art style base biome palette
        float bLitR = 1.11f, bLitG = 1.07f, bLitB = 0.97f;
        float bShdR = 0.76f, bShdG = 0.88f, bShdB = 1.14f;
        float bHazeR = 0.72f, bHazeG = 0.84f, bHazeB = 0.97f;

        String dimNs = level.dimension().location().getNamespace();
        if ("thebrokenscript".equals(dimNs)) {
            // Respect The Broken Script custom horror dimensions (keep eerie, dark, neutral atmosphere)
            bLitR = 0.96f; bLitG = 0.96f; bLitB = 0.98f;
            bShdR = 0.88f; bShdG = 0.88f; bShdB = 0.92f;
            bHazeR = 0.04f; bHazeG = 0.04f; bHazeB = 0.06f;
        } else if (level.dimension().equals(Level.NETHER)) {
            bLitR = 1.15f; bLitG = 0.86f; bLitB = 0.74f;
            bShdR = 0.92f; bShdG = 0.78f; bShdB = 0.76f;
            bHazeR = 0.42f; bHazeG = 0.14f; bHazeB = 0.10f;
        } else if (level.dimension().equals(Level.END)) {
            bLitR = 0.96f; bLitG = 0.92f; bLitB = 1.12f;
            bShdR = 0.84f; bShdG = 0.82f; bShdB = 0.98f;
            bHazeR = 0.18f; bHazeG = 0.12f; bHazeB = 0.28f;
        } else {
            Holder<Biome> bh = level.getBiome(pos);
            float temp = bh.value().getBaseTemperature();
            if (temp <= 0.15f || bh.is(BiomeTags.IS_TAIGA)) {
                // Snowy / Cold / Glacial: crisp sunlit diamond-gold highlights & rich arctic cobalt shadows
                bLitR = 1.06f; bLitG = 1.08f; bLitB = 1.12f;
                bShdR = 0.72f; bShdG = 0.86f; bShdB = 1.16f;
                bHazeR = 0.76f; bHazeG = 0.87f; bHazeB = 0.99f;
            } else if (temp >= 1.5f || bh.is(BiomeTags.IS_BADLANDS) || bh.is(BiomeTags.IS_SAVANNA)) {
                // Hot / Desert / Badlands / Savanna: sun-drenched warm amber & rich violet-indigo shadows
                bLitR = 1.18f; bLitG = 1.09f; bLitB = 0.93f;
                bShdR = 0.84f; bShdG = 0.80f; bShdB = 1.10f;
                bHazeR = 0.92f; bHazeG = 0.84f; bHazeB = 0.70f;
            } else if (bh.is(BiomeTags.IS_JUNGLE) || bh.is(BiomeTags.IS_FOREST)) {
                // Lush / Jungle / Forest: warm sunlit emerald-gold & rich teal-indigo shadows
                bLitR = 1.10f; bLitG = 1.11f; bLitB = 0.95f;
                bShdR = 0.74f; bShdG = 0.92f; bShdB = 1.10f;
                bHazeR = 0.68f; bHazeG = 0.83f; bHazeB = 0.86f;
            }
        }

        // 2. Smooth continuous time-of-day modulation (sunrise yellow -> noon -> sunset orange -> night indigo)
        long dayTick = Math.floorMod(level.getDayTime(), 24000L);
        float morningDist = (dayTick >= 22400L) ? (24000L - dayTick) : dayTick;
        float morningW = (dayTick >= 22400L || dayTick <= 2800L)
                ? Mth.clamp(1.0f - Math.abs(morningDist - 500.0f) / 2300.0f, 0.0f, 1.0f) : 0.0f;
        float sunsetW = (dayTick >= 11200L && dayTick <= 13600L)
                ? Mth.clamp(1.0f - Math.abs(dayTick - 12400.0f) / 1200.0f, 0.0f, 1.0f) : 0.0f;
        float nightW = Mth.clamp((-sunY + 0.05f) * 3.0f, 0.0f, 1.0f);

        float tLitR = bLitR, tLitG = bLitG, tLitB = bLitB;
        float tShdR = bShdR, tShdG = bShdG, tShdB = bShdB;
        float tHazeR = bHazeR, tHazeG = bHazeG, tHazeB = bHazeB;

        // Morning golden-yellow tint (applied to lit areas; shadowed areas stay clean)
        tLitR = Mth.lerp(morningW, tLitR, tLitR * 1.16f);
        tLitG = Mth.lerp(morningW, tLitG, tLitG * 1.12f);
        tLitB = Mth.lerp(morningW, tLitB, tLitB * 0.86f);
        tHazeR = Mth.lerp(morningW, tHazeR, 0.96f);
        tHazeG = Mth.lerp(morningW, tHazeG, 0.86f);
        tHazeB = Mth.lerp(morningW, tHazeB, 0.62f);

        // Sunset warm orange tint (applied to lit areas; shadowed areas stay clean)
        tLitR = Mth.lerp(sunsetW, tLitR, tLitR * 1.24f);
        tLitG = Mth.lerp(sunsetW, tLitG, tLitG * 0.92f);
        tLitB = Mth.lerp(sunsetW, tLitB, tLitB * 0.72f);
        tHazeR = Mth.lerp(sunsetW, tHazeR, 0.94f);
        tHazeG = Mth.lerp(sunsetW, tHazeG, 0.58f);
        tHazeB = Mth.lerp(sunsetW, tHazeB, 0.42f);

        // Night cool indigo moonlight
        tLitR = Mth.lerp(nightW, tLitR, 0.88f);
        tLitG = Mth.lerp(nightW, tLitG, 0.93f);
        tLitB = Mth.lerp(nightW, tLitB, 1.08f);
        tHazeR = Mth.lerp(nightW, tHazeR, 0.09f);
        tHazeG = Mth.lerp(nightW, tHazeG, 0.12f);
        tHazeB = Mth.lerp(nightW, tHazeB, 0.22f);

        // 3. Weather modulation (Rain / Thunderstorm overcast slate)
        float stormW = Mth.clamp(rainLevel * 0.75f + thunderLevel * 0.35f, 0.0f, 1.0f);
        tLitR = Mth.lerp(stormW, tLitR, 0.91f);
        tLitG = Mth.lerp(stormW, tLitG, 0.95f);
        tLitB = Mth.lerp(stormW, tLitB, 1.03f);
        tHazeR = Mth.lerp(stormW, tHazeR, Mth.lerp(nightW, 0.52f, 0.08f));
        tHazeG = Mth.lerp(stormW, tHazeG, Mth.lerp(nightW, 0.58f, 0.10f));
        tHazeB = Mth.lerp(stormW, tHazeB, Mth.lerp(nightW, 0.66f, 0.16f));

        // 4. Real-life cloud upper-side & underside tinting (biome + time-of-day + weather + Feel preset)
        float underDepth = VoxelRayConfig.CLIENT.cloudUndersideDepth.get().floatValue();
        // Base upper-side cloud color follows sunlit sky/biome warmth; underside follows cooler ambient shadow
        float cTopR = Mth.clamp(bLitR * 0.96f, 0.72f, 1.12f);
        float cTopG = Mth.clamp(bLitG * 0.97f, 0.72f, 1.12f);
        float cTopB = Mth.clamp(bLitB * 1.02f, 0.72f, 1.12f);
        float cBotR = Mth.clamp(bShdR * 0.86f, 0.45f, 0.96f);
        float cBotG = Mth.clamp(bShdG * 0.88f, 0.48f, 0.98f);
        float cBotB = Mth.clamp(bShdB * 0.92f, 0.56f, 1.05f);

        // Sunrise: warm golden-peach upper side, soft rose-lavender underside
        cTopR = Mth.lerp(morningW, cTopR, 1.18f);
        cTopG = Mth.lerp(morningW, cTopG, 0.96f);
        cTopB = Mth.lerp(morningW, cTopB, 0.76f);
        cBotR = Mth.lerp(morningW, cBotR, 0.82f);
        cBotG = Mth.lerp(morningW, cBotG, 0.70f);
        cBotB = Mth.lerp(morningW, cBotB, 0.82f);

        // Sunset: fiery amber-orange upper side, deep dusk violet-plum underside
        cTopR = Mth.lerp(sunsetW, cTopR, 1.24f);
        cTopG = Mth.lerp(sunsetW, cTopG, 0.76f);
        cTopB = Mth.lerp(sunsetW, cTopB, 0.54f);
        cBotR = Mth.lerp(sunsetW, cBotR, 0.64f);
        cBotG = Mth.lerp(sunsetW, cBotG, 0.48f);
        cBotB = Mth.lerp(sunsetW, cBotB, 0.68f);

        // Night: cool silver-indigo moonlit upper side, deep midnight-slate underside
        cTopR = Mth.lerp(nightW, cTopR, 0.56f);
        cTopG = Mth.lerp(nightW, cTopG, 0.64f);
        cTopB = Mth.lerp(nightW, cTopB, 0.82f);
        cBotR = Mth.lerp(nightW, cBotR, 0.30f);
        cBotG = Mth.lerp(nightW, cBotG, 0.35f);
        cBotB = Mth.lerp(nightW, cBotB, 0.48f);

        // Rain / Storm: moody overcast slate top, dark brooding storm-cloud underside
        cTopR = Mth.lerp(stormW, cTopR, Mth.lerp(nightW, 0.74f, 0.36f));
        cTopG = Mth.lerp(stormW, cTopG, Mth.lerp(nightW, 0.78f, 0.40f));
        cTopB = Mth.lerp(stormW, cTopB, Mth.lerp(nightW, 0.84f, 0.46f));
        cBotR = Mth.lerp(stormW, cBotR, Mth.lerp(nightW, 0.44f, 0.20f));
        cBotG = Mth.lerp(stormW, cBotG, Mth.lerp(nightW, 0.48f, 0.23f));
        cBotB = Mth.lerp(stormW, cBotB, Mth.lerp(nightW, 0.55f, 0.28f));

        // 5. Feel preset atmosphere & cloud mood overrides
        String feel = VoxelRayConfig.CLIENT.feelPreset.get().toLowerCase();
        switch (feel) {
            case "horror" -> {
                // Dark, foggy, cold-overcast horror atmosphere
                tLitR = Mth.lerp(0.75f, tLitR, 0.84f);
                tLitG = Mth.lerp(0.75f, tLitG, 0.88f);
                tLitB = Mth.lerp(0.75f, tLitB, 0.92f);
                tShdR = 0.60f; tShdG = 0.68f; tShdB = 0.76f;
                tHazeR = Mth.lerp(nightW, 0.19f, 0.03f);
                tHazeG = Mth.lerp(nightW, 0.22f, 0.04f);
                tHazeB = Mth.lerp(nightW, 0.24f, 0.05f);
                cTopR = Mth.lerp(nightW, 0.66f, 0.32f);
                cTopG = Mth.lerp(nightW, 0.70f, 0.35f);
                cTopB = Mth.lerp(nightW, 0.74f, 0.39f);
                cBotR = Mth.lerp(nightW, 0.32f, 0.14f);
                cBotG = Mth.lerp(nightW, 0.36f, 0.16f);
                cBotB = Mth.lerp(nightW, 0.40f, 0.19f);
            }
            case "realistic" -> {
                cTopR = Mth.lerp(0.35f, cTopR, 1.0f);
                cTopG = Mth.lerp(0.35f, cTopG, 1.0f);
                cTopB = Mth.lerp(0.35f, cTopB, 1.0f);
            }
            case "vibrant" -> {
                cTopR *= 1.05f; cTopG *= 1.03f; cTopB *= 0.98f;
                cBotR *= 0.92f; cBotG *= 0.96f; cBotB *= 1.08f;
            }
            case "cinematic" -> {
                cTopR *= 1.06f; cTopG *= 1.00f; cTopB *= 0.92f;
                cBotR *= 0.84f; cBotG *= 0.90f; cBotB *= 1.02f;
            }
            case "dreamy" -> {
                cTopR = Mth.lerp(0.30f, cTopR, 1.12f);
                cTopG = Mth.lerp(0.30f, cTopG, 1.04f);
                cTopB = Mth.lerp(0.30f, cTopB, 1.08f);
                cBotR = Mth.lerp(0.35f, cBotR, 0.92f);
                cBotG = Mth.lerp(0.35f, cBotG, 0.88f);
                cBotB = Mth.lerp(0.35f, cBotB, 1.04f);
            }
            default -> {
                // original / custom use pure biome+time+weather palette
            }
        }

        // Apply user underside depth control (0.0 = uniform top tint, 1.0 = deep underside contrast)
        cBotR = Mth.lerp(underDepth, cTopR, cBotR);
        cBotG = Mth.lerp(underDepth, cTopG, cBotG);
        cBotB = Mth.lerp(underDepth, cTopB, cBotB);

        // Scale dynamic tint deviation by user intensity slider
        tLitR = Mth.lerp(tintStrength, 1.0f, tLitR);
        tLitG = Mth.lerp(tintStrength, 1.0f, tLitG);
        tLitB = Mth.lerp(tintStrength, 1.0f, tLitB);
        tShdR = Mth.lerp(tintStrength, 1.0f, tShdR);
        tShdG = Mth.lerp(tintStrength, 1.0f, tShdG);
        tShdB = Mth.lerp(tintStrength, 1.0f, tShdB);

        float alpha = paletteInitialized ? 0.04f : 1.0f;
        curLitR = Mth.lerp(alpha, curLitR, tLitR);
        curLitG = Mth.lerp(alpha, curLitG, tLitG);
        curLitB = Mth.lerp(alpha, curLitB, tLitB);
        curShdR = Mth.lerp(alpha, curShdR, tShdR);
        curShdG = Mth.lerp(alpha, curShdG, tShdG);
        curShdB = Mth.lerp(alpha, curShdB, tShdB);
        curHazeR = Mth.lerp(alpha, curHazeR, tHazeR);
        curHazeG = Mth.lerp(alpha, curHazeG, tHazeG);
        curHazeB = Mth.lerp(alpha, curHazeB, tHazeB);
        curCloudTopR = Mth.lerp(alpha, curCloudTopR, cTopR);
        curCloudTopG = Mth.lerp(alpha, curCloudTopG, cTopG);
        curCloudTopB = Mth.lerp(alpha, curCloudTopB, cTopB);
        curCloudBotR = Mth.lerp(alpha, curCloudBotR, cBotR);
        curCloudBotG = Mth.lerp(alpha, curCloudBotG, cBotG);
        curCloudBotB = Mth.lerp(alpha, curCloudBotB, cBotB);
        paletteInitialized = true;
    }

    @SubscribeEvent
    public static void onRenderFog(ViewportEvent.RenderFog event) {
        if (!VoxelRayConfig.isActive() || !VoxelRayConfig.CLIENT.enableDistanceFog.get()) {
            return;
        }
        if (event.getMode() != FogRenderer.FogMode.FOG_TERRAIN || event.getType() != FogType.NONE) {
            return;
        }
        float fogEnd = VoxelRayConfig.CLIENT.fogDistanceChunks.get() * 16.0f;
        float fogStart = fogEnd * 0.82f;
        if (event.getFarPlaneDistance() > fogEnd) {
            event.setNearPlaneDistance(Math.min(event.getNearPlaneDistance(), fogStart));
            event.setFarPlaneDistance(fogEnd);
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_WEATHER || !VoxelRayConfig.isActive()) {
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || TREE_BUILDER.getGridDiameter() == 0) {
            return;
        }

        RenderTarget mainTarget = mc.getMainRenderTarget();
        int width = mainTarget.viewWidth;
        int height = mainTarget.viewHeight;
        if (width <= 0 || height <= 0) {
            return;
        }

        int downscale = VoxelRayConfig.CLIENT.downscaleFactor.get();
        int waterReflW = VoxelRayConfig.CLIENT.waterReflectResolution.get();
        SHADERS.ensureInitialized(width, height, downscale, waterReflW);
        int voxelTexId = TREE_BUILDER.uploadIfDirty();
        boolean subVoxelsOn = VoxelRayConfig.CLIENT.enableSubBlockVoxels.get() && SUB_VOXEL_BUILDER.isReady();
        int subTexId = subVoxelsOn ? SUB_VOXEL_BUILDER.uploadIfDirty() : 0;
        boolean glassGridReady = COLORED_GLASS_BUILDER.hasAnyGlassBlocks();
        boolean coloredLightReady = VoxelRayConfig.CLIENT.enableColoredLight.get() && COLORED_GLASS_BUILDER.hasAnyColoredBlocks();
        int coloredGlassTexId = glassGridReady ? COLORED_GLASS_BUILDER.uploadIfDirty() : 0;
        boolean waterReflectReady = VoxelRayConfig.CLIENT.enableWaterReflections.get() && WATER_REFLECT_BUILDER.hasStillWater();
        boolean metalReflectReady = VoxelRayConfig.CLIENT.enableMetallicReflections.get() && WATER_REFLECT_BUILDER.hasMetallicBlocks();
        int waterGridTexId = (waterReflectReady || metalReflectReady) ? WATER_REFLECT_BUILDER.uploadIfDirty() : 0;
        boolean cloudShadowsReady = VoxelRayConfig.CLIENT.enableCloudShadows.get() && CLOUD_SHADOW_BUILDER.isReady();
        int cloudShadowTexId = cloudShadowsReady ? CLOUD_SHADOW_BUILDER.uploadIfDirty() : 0;

        int prevFbo = GL11.glGetInteger(GL30.GL_FRAMEBUFFER_BINDING);
        int prevProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int prevActiveTex = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int prevTex0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        int prevTex1 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL13.glActiveTexture(GL13.GL_TEXTURE2);
        int prevTex2 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL13.glActiveTexture(GL13.GL_TEXTURE3);
        int prevTex3 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL13.glActiveTexture(GL13.GL_TEXTURE4);
        int prevTex4 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL13.glActiveTexture(GL13.GL_TEXTURE5);
        int prevTex5 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL13.glActiveTexture(GL13.GL_TEXTURE6);
        int prevTex6 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int[] prevViewport = new int[4];
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, prevViewport);
        boolean prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
        boolean depthWasEnabled = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        boolean blendWasEnabled = GL11.glIsEnabled(GL11.GL_BLEND);
        boolean cullWasEnabled = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        boolean scissorWasEnabled = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);

        GL11.glDisable(GL11.GL_DEPTH_TEST);
        GL11.glDisable(GL11.GL_BLEND);
        GL11.glDisable(GL11.GL_CULL_FACE);
        GL11.glDisable(GL11.GL_SCISSOR_TEST);
        GL11.glDepthMask(false);

        // 1. Blit current scene color to offscreen FBO
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, mainTarget.frameBufferId);
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, SHADERS.getSceneCopyFbo());
        GL30.glBlitFramebuffer(0, 0, width, height, 0, 0, width, height, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);

        float partialTick = event.getPartialTick().getGameTimeDeltaPartialTick(true);
        float sunAngle = level.getSunAngle(partialTick);
        // Exact vanilla Minecraft sun orbit in the X-Y plane (East +X at sunrise, zenith +Y at noon, West -X at sunset)
        float sunX = -Mth.sin(sunAngle);
        float sunY = Mth.cos(sunAngle);
        float sunZ = 0.0f;
        float dayFactor = Mth.clamp((sunY + 0.12f) * 3.0f, 0.0f, 1.0f);
        if (level.dimension().equals(Level.NETHER) || level.dimension().equals(Level.END)) {
            dayFactor = 0.0f;
        }
        float rainLevel = level.getRainLevel(partialTick);
        float thunderLevel = level.getThunderLevel(partialTick);

        Camera camera = event.getCamera();
        Vec3 camPos = camera.getPosition();
        boolean inFluid = camera.getFluidInCamera() != FogType.NONE;
        if (inFluid) {
            dayFactor = 0.0f;
        }
        updateDynamicAtmosphere(level, camera.getBlockPosition(), sunY, rainLevel, thunderLevel);

        if (sunY < 0.0f) {
            sunX = -sunX;
            sunY = -sunY;
        }
        float sunLen = (float) Math.sqrt(sunX * sunX + sunY * sunY + sunZ * sunZ);
        float sunDirX = sunX / sunLen;
        float sunDirY = sunY / sunLen;
        float sunDirZ = sunZ / sunLen;

        Matrix4f projView = new Matrix4f(event.getProjectionMatrix()).mul(event.getModelViewMatrix());
        Matrix4f invProjView = new Matrix4f(projView).invert();

        if (pendingRayLockCapture) {
            lockedCamPos = camPos;
            lockedProjView.set(projView);
            lockedInvProjView.set(invProjView);
            rayLockActive = true;
            pendingRayLockCapture = false;
        }

        boolean isTbsDim = "thebrokenscript".equals(level.dimension().location().getNamespace());
        boolean hasHorrorDarkness = mc.player != null && (mc.player.hasEffect(MobEffects.DARKNESS) || mc.player.hasEffect(MobEffects.BLINDNESS));

        // Project sun direction onto screen UV for volumetric God Rays (suppressed in TBS horror dims/darkness)
        Vector4f sunClip = new Vector4f(sunDirX * 100.0f, sunDirY * 100.0f, sunDirZ * 100.0f, 1.0f).mul(projView);
        float sunScreenX = 0.5f, sunScreenY = 0.5f, sunVisible = 0.0f;
        if (!isTbsDim && !hasHorrorDarkness && sunClip.w > 0.01f && dayFactor > 0.05f) {
            sunScreenX = (sunClip.x / sunClip.w) * 0.5f + 0.5f;
            sunScreenY = (sunClip.y / sunClip.w) * 0.5f + 0.5f;
            if (sunScreenX >= -0.3f && sunScreenX <= 1.3f && sunScreenY >= -0.3f && sunScreenY <= 1.3f) {
                sunVisible = dayFactor;
            }
        }

        // 2. Render downscaled 64-tree DDA shadow mask (+ optional experimental 3D model & weird block rays)
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, SHADERS.getShadowFbo());
        GL11.glViewport(0, 0, SHADERS.getShadowWidth(), SHADERS.getShadowHeight());

        int rayProg = SHADERS.getRayProgram();
        int adaptProg = SHADERS.getAdaptProgram();
        int compProgCheck = SHADERS.getCompositeProgram();
        if (rayProg == 0 || adaptProg == 0 || compProgCheck == 0) {
            return;
        }
        GL20.glUseProgram(rayProg);

        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, mainTarget.getDepthTextureId());
        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_SceneDepth"), 0);

        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, voxelTexId);
        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_VoxelTree"), 1);

        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_EnableSubBlockVoxels"), subVoxelsOn ? 1 : 0);
        if (subVoxelsOn) {
            GL13.glActiveTexture(GL13.GL_TEXTURE2);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, subTexId);
            GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_SubVoxelGrid"), 2);
            GL20.glUniform3i(GL20.glGetUniformLocation(rayProg, "u_SubGridMin"),
                    SUB_VOXEL_BUILDER.getMinX(), SUB_VOXEL_BUILDER.getMinY(), SUB_VOXEL_BUILDER.getMinZ());
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            FloatBuffer matBuf = stack.mallocFloat(16);
            invProjView.get(matBuf);
            GL20.glUniformMatrix4fv(GL20.glGetUniformLocation(rayProg, "u_InvProjView"), false, matBuf);
        }

        GL20.glUniform3f(GL20.glGetUniformLocation(rayProg, "u_CameraPos"),
                (float) camPos.x, (float) camPos.y, (float) camPos.z);
        GL20.glUniform3f(GL20.glGetUniformLocation(rayProg, "u_SunDir"), sunDirX, sunDirY, sunDirZ);
        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_PerAreaSun"),
                VoxelRayConfig.CLIENT.perAreaSun.get() ? 1 : 0);
        GL20.glUniform3i(GL20.glGetUniformLocation(rayProg, "u_GridMinBlock"),
                TREE_BUILDER.getGridMinBlockX(),
                TREE_BUILDER.getGridMinBlockY(),
                TREE_BUILDER.getGridMinBlockZ());
        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_GridDiameter"), TREE_BUILDER.getGridDiameter());
        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_SectionHeight"), VoxelTreeBuilder.SECTION_HEIGHT);
        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_MaxSteps"), VoxelRayConfig.CLIENT.maxRaySteps.get());
        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_EnableDistanceFog"),
                VoxelRayConfig.CLIENT.enableDistanceFog.get() ? 1 : 0);
        GL20.glUniform1f(GL20.glGetUniformLocation(rayProg, "u_FogDistanceBlocks"),
                VoxelRayConfig.CLIENT.fogDistanceChunks.get() * 16.0f);
        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_IsNight"), (dayFactor <= 0.01f) ? 1 : 0);
        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_EarlyRayStop"),
                VoxelRayConfig.CLIENT.earlyRayStop.get() ? 1 : 0);
        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_HasRayGlassGrid"), glassGridReady ? 1 : 0);
        if (glassGridReady) {
            GL13.glActiveTexture(GL13.GL_TEXTURE3);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, coloredGlassTexId);
            GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_RayGlassGrid"), 3);
            GL20.glUniform3i(GL20.glGetUniformLocation(rayProg, "u_RayGlassMin"),
                    COLORED_GLASS_BUILDER.getMinX(), COLORED_GLASS_BUILDER.getMinY(), COLORED_GLASS_BUILDER.getMinZ());
        }
        float rawCloudH = level.effects().getCloudHeight();
        float cloudHeightUniform = Float.isNaN(rawCloudH) ? -9999.0f : rawCloudH;
        GL20.glUniform1f(GL20.glGetUniformLocation(rayProg, "u_CloudHeight"), cloudHeightUniform);
        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_EnableCloudShadows"),
                (cloudShadowsReady && cloudHeightUniform > -1000.0f) ? 1 : 0);
        if (cloudShadowsReady && cloudHeightUniform > -1000.0f) {
            GL13.glActiveTexture(GL13.GL_TEXTURE4);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, cloudShadowTexId);
            GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_CloudShadowGrid"), 4);
            GL20.glUniform2f(GL20.glGetUniformLocation(rayProg, "u_CloudGridMinXZ"),
                    (float) CLOUD_SHADOW_BUILDER.getMinX(), (float) CLOUD_SHADOW_BUILDER.getMinZ());
            GL20.glUniform1f(GL20.glGetUniformLocation(rayProg, "u_CloudCellSize"),
                    (float) CloudShadowGridBuilder.CELL_SIZE);
        }

        // Experimental: Posed 3D model targeted rays (Player &/or nearby Entities)
        boolean playerRays = VoxelRayConfig.CLIENT.enablePlayerTargetedRays.get();
        boolean entityRays = VoxelRayConfig.CLIENT.enableEntityTargetedRays.get();
        int modelPartCount = 0;
        if ((playerRays || entityRays) && mc.player != null) {
            float[] centers = new float[VoxelRayShaderProgram.MAX_MODEL_PARTS * 3];
            float[] halfs = new float[VoxelRayShaderProgram.MAX_MODEL_PARTS * 3];
            float[] rots = new float[VoxelRayShaderProgram.MAX_MODEL_PARTS * 2];
            int acc = VoxelRayConfig.CLIENT.entityRayAccuracy.get();

            if (playerRays) {
                modelPartCount = appendPosedEntityModelParts(mc.player, partialTick, Math.max(1, acc),
                        centers, halfs, rots, modelPartCount);
            }
            if (entityRays) {
                double maxDist = VoxelRayConfig.CLIENT.entityRayChunkRadius.get() * 16.0;
                double maxDist2 = maxDist * maxDist;
                boolean allowModded = VoxelRayConfig.CLIENT.includeModdedEntities.get();
                List<Entity> candidates = new ArrayList<>();
                for (Entity e : level.entitiesForRendering()) {
                    if (e == mc.player || !e.isAlive() || e.isInvisible()) continue;
                    if (e.distanceToSqr(camPos) > maxDist2) continue;
                    if (!allowModded) {
                        ResourceLocation id = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
                        if (!"minecraft".equals(id.getNamespace())) continue;
                    }
                    candidates.add(e);
                }
                candidates.sort(Comparator.comparingDouble(e -> e.distanceToSqr(camPos)));
                for (Entity e : candidates) {
                    if (modelPartCount >= VoxelRayShaderProgram.MAX_MODEL_PARTS) break;
                    try {
                        modelPartCount = appendPosedEntityModelParts(e, partialTick, acc,
                                centers, halfs, rots, modelPartCount);
                    } catch (Exception ignored) {
                    }
                }
            }
            if (modelPartCount > 0) {
                GL20.glUniform3fv(GL20.glGetUniformLocation(rayProg, "u_ModelCenter"), centers);
                GL20.glUniform3fv(GL20.glGetUniformLocation(rayProg, "u_ModelHalf"), halfs);
                GL20.glUniform2fv(GL20.glGetUniformLocation(rayProg, "u_ModelRot"), rots);
            }
        }
        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_ModelPartCount"), modelPartCount);


        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_EnableLightPriority"),
                VoxelRayConfig.CLIENT.enableLightPriority.get() ? 1 : 0);
        boolean debugVoxelOn = VoxelRayConfig.CLIENT.debugVoxelView.get();
        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_DebugVoxelView"), debugVoxelOn ? 1 : 0);
        GL20.glUniform1i(GL20.glGetUniformLocation(rayProg, "u_RayLockActive"), rayLockActive ? 1 : 0);
        if (rayLockActive) {
            GL20.glUniform3f(GL20.glGetUniformLocation(rayProg, "u_LockedCamPos"),
                    (float) lockedCamPos.x, (float) lockedCamPos.y, (float) lockedCamPos.z);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                FloatBuffer lBuf = stack.mallocFloat(16);
                lockedProjView.get(lBuf);
                GL20.glUniformMatrix4fv(GL20.glGetUniformLocation(rayProg, "u_LockedProjView"), false, lBuf);
            }
        }

        GL30.glBindVertexArray(SHADERS.getEmptyVao());
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

        // 2a. [BETA] Raytraced stackable Dynamic Lights pass (texture-packed 96x1 GL_RGBA8 -> ZERO OpenLTW uniform-array bugs!)
        boolean dynLightsOn = VoxelRayConfig.CLIENT.enableDynamicLights.get() && SHADERS.getDynLightProgram() != 0;
        int dynLightCount = 0;
        int dlListTexId = 0;
        boolean waterReflectRan = waterReflectReady && !inFluid && SHADERS.getWaterReflectProgram() != 0;
        if (dynLightsOn || metalReflectReady || waterReflectRan) {
            dynLightCount = DYN_LIGHT_SCANNER.prepareFrameLights(level, camPos, partialTick);
            dlListTexId = DYN_LIGHT_SCANNER.uploadLightTexture(); // preserves GL_TEXTURE0 safely!
        }
        if (dynLightsOn) {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, SHADERS.getDynLightFbo());
            GL11.glViewport(0, 0, SHADERS.getShadowWidth(), SHADERS.getShadowHeight());
            int dlProg = SHADERS.getDynLightProgram();
            GL20.glUseProgram(dlProg);
            GL20.glUniform1i(GL20.glGetUniformLocation(dlProg, "u_SceneDepth"), 0);
            GL20.glUniform1i(GL20.glGetUniformLocation(dlProg, "u_VoxelTree"), 1);
            GL13.glActiveTexture(GL13.GL_TEXTURE2);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, dlListTexId);
            GL20.glUniform1i(GL20.glGetUniformLocation(dlProg, "u_DynLightListTex"), 2);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                FloatBuffer matBuf = stack.mallocFloat(16);
                invProjView.get(matBuf);
                GL20.glUniformMatrix4fv(GL20.glGetUniformLocation(dlProg, "u_InvProjView"), false, matBuf);
            }
            GL20.glUniform3f(GL20.glGetUniformLocation(dlProg, "u_CameraPos"),
                    (float) camPos.x, (float) camPos.y, (float) camPos.z);
            GL20.glUniform3i(GL20.glGetUniformLocation(dlProg, "u_GridMinBlock"),
                    TREE_BUILDER.getGridMinBlockX(), TREE_BUILDER.getGridMinBlockY(), TREE_BUILDER.getGridMinBlockZ());
            GL20.glUniform1i(GL20.glGetUniformLocation(dlProg, "u_GridDiameter"), TREE_BUILDER.getGridDiameter());
            GL20.glUniform1i(GL20.glGetUniformLocation(dlProg, "u_SectionHeight"), VoxelTreeBuilder.SECTION_HEIGHT);
            GL20.glUniform1i(GL20.glGetUniformLocation(dlProg, "u_EarlyRayStop"),
                    VoxelRayConfig.CLIENT.earlyRayStop.get() ? 1 : 0);
            GL20.glUniform1i(GL20.glGetUniformLocation(dlProg, "u_DynLightCount"), dynLightCount);
            GL20.glUniform1f(GL20.glGetUniformLocation(dlProg, "u_DynAreaHalfBlocks"),
                    (VoxelRayConfig.CLIENT.dynamicLightChunkRadius.get() * 0.5f) * 16.0f);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        }

        // 2b. Colored Light pass (stained glass / colored transparent blocks within 4 chunks tint & dim sunlight!)
        boolean coloredSunRan = coloredLightReady && dayFactor > 0.01f && SHADERS.getColoredSunProgram() != 0;
        if (coloredSunRan) {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, SHADERS.getColoredSunFbo());
            GL11.glViewport(0, 0, SHADERS.getShadowWidth(), SHADERS.getShadowHeight());
            int csProg = SHADERS.getColoredSunProgram();
            GL20.glUseProgram(csProg);
            GL20.glUniform1i(GL20.glGetUniformLocation(csProg, "u_SceneDepth"), 0);
            GL20.glUniform1i(GL20.glGetUniformLocation(csProg, "u_VoxelTree"), 1);
            GL13.glActiveTexture(GL13.GL_TEXTURE2);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, coloredGlassTexId);
            GL20.glUniform1i(GL20.glGetUniformLocation(csProg, "u_ColoredGlassGrid"), 2);
            GL20.glUniform3i(GL20.glGetUniformLocation(csProg, "u_ColoredMin"),
                    COLORED_GLASS_BUILDER.getMinX(), COLORED_GLASS_BUILDER.getMinY(), COLORED_GLASS_BUILDER.getMinZ());
            try (MemoryStack stack = MemoryStack.stackPush()) {
                FloatBuffer matBuf = stack.mallocFloat(16);
                invProjView.get(matBuf);
                GL20.glUniformMatrix4fv(GL20.glGetUniformLocation(csProg, "u_InvProjView"), false, matBuf);
            }
            GL20.glUniform3f(GL20.glGetUniformLocation(csProg, "u_CameraPos"),
                    (float) camPos.x, (float) camPos.y, (float) camPos.z);
            GL20.glUniform3f(GL20.glGetUniformLocation(csProg, "u_SunDir"), sunDirX, sunDirY, sunDirZ);
            GL20.glUniform1i(GL20.glGetUniformLocation(csProg, "u_PerAreaSun"),
                    VoxelRayConfig.CLIENT.perAreaSun.get() ? 1 : 0);
            GL20.glUniform3i(GL20.glGetUniformLocation(csProg, "u_GridMinBlock"),
                    TREE_BUILDER.getGridMinBlockX(), TREE_BUILDER.getGridMinBlockY(), TREE_BUILDER.getGridMinBlockZ());
            GL20.glUniform1i(GL20.glGetUniformLocation(csProg, "u_GridDiameter"), TREE_BUILDER.getGridDiameter());
            GL20.glUniform1i(GL20.glGetUniformLocation(csProg, "u_SectionHeight"), VoxelTreeBuilder.SECTION_HEIGHT);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        }

        // 2c. Interlaced voxel-bounced sky, cloud, glass, dynamic-light & experimental full reflections on still water
        frameParity ^= 1;
        if (waterReflectRan) {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, SHADERS.getWaterReflectFbo());
            GL11.glViewport(0, 0, SHADERS.getWaterReflectWidth(), SHADERS.getWaterReflectHeight());
            int wrProg = SHADERS.getWaterReflectProgram();
            GL20.glUseProgram(wrProg);
            GL20.glUniform1i(GL20.glGetUniformLocation(wrProg, "u_SceneDepth"), 0);
            GL20.glUniform1i(GL20.glGetUniformLocation(wrProg, "u_VoxelTree"), 1);
            GL13.glActiveTexture(GL13.GL_TEXTURE2);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, waterGridTexId);
            GL20.glUniform1i(GL20.glGetUniformLocation(wrProg, "u_WaterGrid"), 2);
            GL20.glUniform3i(GL20.glGetUniformLocation(wrProg, "u_WaterMin"),
                    WATER_REFLECT_BUILDER.getMinX(), WATER_REFLECT_BUILDER.getMinY(), WATER_REFLECT_BUILDER.getMinZ());
            GL20.glUniform1i(GL20.glGetUniformLocation(wrProg, "u_WaterGridSize"),
                    WATER_REFLECT_BUILDER.getSizeXZ());
            GL20.glUniform1i(GL20.glGetUniformLocation(wrProg, "u_WaterMaxSolidY"),
                    WATER_REFLECT_BUILDER.getMaxSolidY());
            try (MemoryStack stack = MemoryStack.stackPush()) {
                FloatBuffer matBuf = stack.mallocFloat(16);
                invProjView.get(matBuf);
                GL20.glUniformMatrix4fv(GL20.glGetUniformLocation(wrProg, "u_InvProjView"), false, matBuf);
            }
            GL20.glUniform3f(GL20.glGetUniformLocation(wrProg, "u_CameraPos"),
                    (float) camPos.x, (float) camPos.y, (float) camPos.z);
            GL20.glUniform3f(GL20.glGetUniformLocation(wrProg, "u_SunDir"), sunDirX, sunDirY, sunDirZ);
            GL20.glUniform1f(GL20.glGetUniformLocation(wrProg, "u_DayFactor"), dayFactor);
            float[] mcFog = RenderSystem.getShaderFogColor();
            float sfR = (mcFog != null && mcFog.length >= 3) ? mcFog[0] : curHazeR;
            float sfG = (mcFog != null && mcFog.length >= 3) ? mcFog[1] : curHazeG;
            float sfB = (mcFog != null && mcFog.length >= 3) ? mcFog[2] : curHazeB;
            GL20.glUniform3f(GL20.glGetUniformLocation(wrProg, "u_SkyFogColor"), sfR, sfG, sfB);
            Vec3 skyZen = level.getSkyColor(camPos, partialTick);
            GL20.glUniform3f(GL20.glGetUniformLocation(wrProg, "u_SkyZenithColor"),
                    (float) skyZen.x, (float) skyZen.y, (float) skyZen.z);
            GL20.glUniform3i(GL20.glGetUniformLocation(wrProg, "u_GridMinBlock"),
                    TREE_BUILDER.getGridMinBlockX(), TREE_BUILDER.getGridMinBlockY(), TREE_BUILDER.getGridMinBlockZ());
            GL20.glUniform1i(GL20.glGetUniformLocation(wrProg, "u_GridDiameter"), TREE_BUILDER.getGridDiameter());
            GL20.glUniform1i(GL20.glGetUniformLocation(wrProg, "u_SectionHeight"), VoxelTreeBuilder.SECTION_HEIGHT);
            GL20.glUniform1i(GL20.glGetUniformLocation(wrProg, "u_EnableReflectedLighting"),
                    VoxelRayConfig.CLIENT.enableReflectedLighting.get() ? 1 : 0);
            GL20.glUniform1i(GL20.glGetUniformLocation(wrProg, "u_WaterReflectSteps"),
                    VoxelRayConfig.CLIENT.waterReflectSteps.get());
            GL20.glUniform1i(GL20.glGetUniformLocation(wrProg, "u_EnableFancyWater"),
                    VoxelRayConfig.CLIENT.enableFancyWater.get() ? 1 : 0);
            float timeSec = (float) ((System.nanoTime() % 3600_000_000_000L) * 1e-9);
            GL20.glUniform1f(GL20.glGetUniformLocation(wrProg, "u_TimeSec"), timeSec);
            GL20.glUniform3f(GL20.glGetUniformLocation(wrProg, "u_DynamicLitTint"), curLitR, curLitG, curLitB);
            GL20.glUniform3f(GL20.glGetUniformLocation(wrProg, "u_DynamicShadowTint"), curShdR, curShdG, curShdB);
            GL20.glUniform1i(GL20.glGetUniformLocation(wrProg, "u_FrameParity"), frameParity);
            GL20.glUniform1f(GL20.glGetUniformLocation(wrProg, "u_CloudHeight"),
                    (cloudShadowsReady && cloudHeightUniform > -1000.0f) ? cloudHeightUniform : -9999.0f);
            if (cloudShadowsReady && cloudHeightUniform > -1000.0f) {
                GL13.glActiveTexture(GL13.GL_TEXTURE3);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, cloudShadowTexId);
                GL20.glUniform1i(GL20.glGetUniformLocation(wrProg, "u_CloudShadowGrid"), 3);
                GL20.glUniform2f(GL20.glGetUniformLocation(wrProg, "u_CloudGridMinXZ"),
                        (float) CLOUD_SHADOW_BUILDER.getMinX(), (float) CLOUD_SHADOW_BUILDER.getMinZ());
                GL20.glUniform1f(GL20.glGetUniformLocation(wrProg, "u_CloudCellSize"),
                        (float) CloudShadowGridBuilder.CELL_SIZE);
            }
            GL20.glUniform3f(GL20.glGetUniformLocation(wrProg, "u_CloudTopTint"), curCloudTopR, curCloudTopG, curCloudTopB);
            GL20.glUniform3f(GL20.glGetUniformLocation(wrProg, "u_CloudBottomTint"), curCloudBotR, curCloudBotG, curCloudBotB);
            GL20.glUniform1f(GL20.glGetUniformLocation(wrProg, "u_CloudTintStrength"),
                    VoxelRayConfig.CLIENT.cloudTintStrength.get().floatValue());
            GL20.glUniform1i(GL20.glGetUniformLocation(wrProg, "u_HasRayGlassGrid"), glassGridReady ? 1 : 0);
            if (glassGridReady) {
                GL13.glActiveTexture(GL13.GL_TEXTURE4);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, coloredGlassTexId);
                GL20.glUniform1i(GL20.glGetUniformLocation(wrProg, "u_RayGlassGrid"), 4);
                GL20.glUniform3i(GL20.glGetUniformLocation(wrProg, "u_RayGlassMin"),
                        COLORED_GLASS_BUILDER.getMinX(), COLORED_GLASS_BUILDER.getMinY(), COLORED_GLASS_BUILDER.getMinZ());
            }
            GL13.glActiveTexture(GL13.GL_TEXTURE5);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, dlListTexId);
            GL20.glUniform1i(GL20.glGetUniformLocation(wrProg, "u_DynLightListTex"), 5);
            GL20.glUniform1i(GL20.glGetUniformLocation(wrProg, "u_DynLightCount"), dynLightCount);

            boolean fullRefl = VoxelRayConfig.CLIENT.enableFullWaterReflections.get();
            GL20.glUniform1i(GL20.glGetUniformLocation(wrProg, "u_EnableFullWaterReflect"), fullRefl ? 1 : 0);
            int reflEntCount = 0;
            if (fullRefl) {
                float[] eMin = new float[16 * 3];
                float[] eMax = new float[16 * 3];
                float[] eCol = new float[16 * 3];
                double maxEntR2 = Math.pow(WATER_REFLECT_BUILDER.getSizeXZ() + 16.0, 2.0);
                List<Entity> reflCands = new ArrayList<>();
                for (Entity e : level.entitiesForRendering()) {
                    if (!e.isAlive() || e.isInvisible()) continue;
                    if (e.distanceToSqr(camPos) <= maxEntR2) {
                        reflCands.add(e);
                    }
                }
                reflCands.sort(Comparator.comparingDouble(e -> e.distanceToSqr(camPos)));
                for (Entity e : reflCands) {
                    if (reflEntCount >= 16) break;
                    AABB box = e.getBoundingBox();
                    int base = reflEntCount * 3;
                    eMin[base] = (float) box.minX; eMin[base + 1] = (float) box.minY; eMin[base + 2] = (float) box.minZ;
                    eMax[base] = (float) box.maxX; eMax[base + 1] = (float) box.maxY; eMax[base + 2] = (float) box.maxZ;
                    if (e instanceof Player) {
                        eCol[base] = 0.28f; eCol[base + 1] = 0.54f; eCol[base + 2] = 0.82f;
                    } else if (e instanceof LivingEntity) {
                        eCol[base] = 0.62f; eCol[base + 1] = 0.56f; eCol[base + 2] = 0.48f;
                    } else {
                        eCol[base] = 0.85f; eCol[base + 1] = 0.78f; eCol[base + 2] = 0.52f;
                    }
                    reflEntCount++;
                }
                if (reflEntCount > 0) {
                    GL20.glUniform3fv(GL20.glGetUniformLocation(wrProg, "u_ReflEntityMin"), eMin);
                    GL20.glUniform3fv(GL20.glGetUniformLocation(wrProg, "u_ReflEntityMax"), eMax);
                    GL20.glUniform3fv(GL20.glGetUniformLocation(wrProg, "u_ReflEntityCol"), eCol);
                }
            }
            GL20.glUniform1i(GL20.glGetUniformLocation(wrProg, "u_ReflEntityCount"), reflEntCount);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        }

        // 2d. v1.3: Metallic / glossy light-source reflection pass (triggers when day OR light in radius)
        boolean metalReflectRan = metalReflectReady && !inFluid && (dayFactor > 0.05f || dynLightCount > 0)
                && SHADERS.getMetalReflectProgram() != 0;
        if (metalReflectRan) {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, SHADERS.getMetalReflectFbo());
            GL11.glViewport(0, 0, SHADERS.getShadowWidth(), SHADERS.getShadowHeight());
            int mrProg = SHADERS.getMetalReflectProgram();
            GL20.glUseProgram(mrProg);
            GL20.glUniform1i(GL20.glGetUniformLocation(mrProg, "u_SceneDepth"), 0);
            GL20.glUniform1i(GL20.glGetUniformLocation(mrProg, "u_VoxelTree"), 1);
            GL13.glActiveTexture(GL13.GL_TEXTURE2);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, waterGridTexId);
            GL20.glUniform1i(GL20.glGetUniformLocation(mrProg, "u_WaterGrid"), 2);
            GL13.glActiveTexture(GL13.GL_TEXTURE3);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, dlListTexId);
            GL20.glUniform1i(GL20.glGetUniformLocation(mrProg, "u_DynLightListTex"), 3);
            GL20.glUniform1i(GL20.glGetUniformLocation(mrProg, "u_DynLightCount"), dynLightCount);
            GL20.glUniform3i(GL20.glGetUniformLocation(mrProg, "u_WaterMin"),
                    WATER_REFLECT_BUILDER.getMinX(), WATER_REFLECT_BUILDER.getMinY(), WATER_REFLECT_BUILDER.getMinZ());
            GL20.glUniform1i(GL20.glGetUniformLocation(mrProg, "u_WaterGridSize"),
                    WATER_REFLECT_BUILDER.getSizeXZ());
            try (MemoryStack stack = MemoryStack.stackPush()) {
                FloatBuffer matBuf = stack.mallocFloat(16);
                invProjView.get(matBuf);
                GL20.glUniformMatrix4fv(GL20.glGetUniformLocation(mrProg, "u_InvProjView"), false, matBuf);
            }
            GL20.glUniform3f(GL20.glGetUniformLocation(mrProg, "u_CameraPos"),
                    (float) camPos.x, (float) camPos.y, (float) camPos.z);
            GL20.glUniform3f(GL20.glGetUniformLocation(mrProg, "u_SunDir"), sunDirX, sunDirY, sunDirZ);
            GL20.glUniform1f(GL20.glGetUniformLocation(mrProg, "u_DayFactor"), dayFactor);
            GL20.glUniform1f(GL20.glGetUniformLocation(mrProg, "u_RainLevel"), rainLevel);
            GL20.glUniform3f(GL20.glGetUniformLocation(mrProg, "u_DynamicLitTint"), curLitR, curLitG, curLitB);
            GL20.glUniform3i(GL20.glGetUniformLocation(mrProg, "u_GridMinBlock"),
                    TREE_BUILDER.getGridMinBlockX(), TREE_BUILDER.getGridMinBlockY(), TREE_BUILDER.getGridMinBlockZ());
            GL20.glUniform1i(GL20.glGetUniformLocation(mrProg, "u_GridDiameter"), TREE_BUILDER.getGridDiameter());
            GL20.glUniform1i(GL20.glGetUniformLocation(mrProg, "u_SectionHeight"), VoxelTreeBuilder.SECTION_HEIGHT);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            GL13.glActiveTexture(GL13.GL_TEXTURE3);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        }

        // Unbind depth, voxel, and sub-voxel textures before adapt/composite passes
        GL13.glActiveTexture(GL13.GL_TEXTURE2);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);

        // 2b. 1x1 smooth shadow-adaptation pass

        // Zero-cost CPU sky-light adaptation (skips adaptFbo pass & 2M+ u_AdaptTex reads/frame)
        float targetAdapt = (level.getBrightness(LightLayer.SKY, camera.getBlockPosition()) >= 2) ? 1.0f : 0.0f;
        smoothedSkyAdapt += (targetAdapt - smoothedSkyAdapt) * 0.08f;

        // 3. Composite + Dynamic Atmosphere + Fancy Shader Effects back into mainRenderTarget
        mainTarget.bindWrite(true);
        GL11.glViewport(0, 0, width, height);

        int compProg = SHADERS.getCompositeProgram();
        GL20.glUseProgram(compProg);

        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, SHADERS.getSceneCopyTex());
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_SceneColor"), 0);

        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, SHADERS.getShadowTex());
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_ShadowMask"), 1);

        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_SkyAdapt"), smoothedSkyAdapt);
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_FogDistanceBlocks"),
                VoxelRayConfig.CLIENT.fogDistanceChunks.get() * 16.0f);

        GL13.glActiveTexture(GL13.GL_TEXTURE3);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, SHADERS.getDynLightTex());
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_DynLightTex"), 3);
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_EnableDynamicLights"), dynLightsOn ? 1 : 0);

        GL13.glActiveTexture(GL13.GL_TEXTURE4);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, SHADERS.getColoredSunTex());
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_ColoredSunTex"), 4);
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_HasColoredSun"), coloredSunRan ? 1 : 0);

        GL13.glActiveTexture(GL13.GL_TEXTURE5);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, SHADERS.getWaterReflectTex());
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_WaterReflectTex"), 5);
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_EnableWaterReflect"), waterReflectRan ? 1 : 0);
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_EnableReflectionBlur"),
                VoxelRayConfig.CLIENT.enableReflectionBlur.get() ? 1 : 0);
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_EnableFancyWater"),
                VoxelRayConfig.CLIENT.enableFancyWater.get() ? 1 : 0);
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_TimeSec"),
                (float) ((System.nanoTime() % 3600_000_000_000L) * 1e-9));

        GL13.glActiveTexture(GL13.GL_TEXTURE6);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, SHADERS.getMetalReflectTex());
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_MetalReflectTex"), 6);
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_EnableMetalReflect"), metalReflectRan ? 1 : 0);

        GL20.glUniform2f(GL20.glGetUniformLocation(compProg, "u_ShadowTexelSize"),
                1.0f / SHADERS.getShadowWidth(), 1.0f / SHADERS.getShadowHeight());
        GL20.glUniform2f(GL20.glGetUniformLocation(compProg, "u_ScreenTexelSize"),
                1.0f / width, 1.0f / height);
        float farPlane = Math.max(64.0f, mc.gameRenderer.getDepthFar());
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_FarPlane"), farPlane);
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_EnableShadowGradient"),
                VoxelRayConfig.CLIENT.enableShadowGradient.get() ? 1 : 0);
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_ShadowGradBlocks"),
                VoxelRayConfig.CLIENT.shadowGradientChunks.get() * 16.0f);
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_ShadowGradNearPx"),
                VoxelRayConfig.CLIENT.shadowGradientNearPixels.get().floatValue());
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_ShadowGradFarPx"),
                VoxelRayConfig.CLIENT.shadowGradientFarPixels.get().floatValue());
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_EnableSmallShadowSoften"),
                VoxelRayConfig.CLIENT.enableSmallShadowSoften.get() ? 1 : 0);
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_EnableLightPriority"),
                VoxelRayConfig.CLIENT.enableLightPriority.get() ? 1 : 0);

        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_ShadowStrength"),
                VoxelRayConfig.CLIENT.shadowStrength.get().floatValue());
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_ShadowSaturation"),
                VoxelRayConfig.CLIENT.shadowSaturation.get().floatValue());
        float ambBright = VoxelRayConfig.CLIENT.ambientBrightness.get().floatValue();
        if (hasHorrorDarkness || isTbsDim) {
            ambBright = Math.min(ambBright, 1.0f);
        }
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_AmbientBrightness"), ambBright);
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_DayFactor"), dayFactor);
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_RainLevel"), rainLevel);
        GL20.glUniform3f(GL20.glGetUniformLocation(compProg, "u_DynamicLitTint"), curLitR, curLitG, curLitB);
        GL20.glUniform3f(GL20.glGetUniformLocation(compProg, "u_DynamicShadowTint"), curShdR, curShdG, curShdB);
        GL20.glUniform3f(GL20.glGetUniformLocation(compProg, "u_DynamicHazeColor"), curHazeR, curHazeG, curHazeB);
        GL20.glUniform3f(GL20.glGetUniformLocation(compProg, "u_CloudTopTint"), curCloudTopR, curCloudTopG, curCloudTopB);
        GL20.glUniform3f(GL20.glGetUniformLocation(compProg, "u_CloudBottomTint"), curCloudBotR, curCloudBotG, curCloudBotB);
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_CloudTintStrength"),
                VoxelRayConfig.CLIENT.cloudTintStrength.get().floatValue());
        GL20.glUniform2f(GL20.glGetUniformLocation(compProg, "u_SunScreenPos"), sunScreenX, sunScreenY);
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_SunVisible"), sunVisible);

        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_EnableGodRays"),
                VoxelRayConfig.CLIENT.enableGodRays.get() ? 1 : 0);
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_EnableContactAo"),
                VoxelRayConfig.CLIENT.enableContactAo.get() ? 1 : 0);
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_EnableBloom"),
                VoxelRayConfig.CLIENT.enableBloom.get() ? 1 : 0);
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_EnableEmissiveGlow"),
                VoxelRayConfig.CLIENT.enableEmissiveGlow.get() ? 1 : 0);
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_EnableAtmoHaze"),
                VoxelRayConfig.CLIENT.enableAtmoHaze.get() ? 1 : 0);
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_EnableWetSheen"),
                VoxelRayConfig.CLIENT.enableWetSheen.get() ? 1 : 0);
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_EnableSubtleDof"),
                VoxelRayConfig.CLIENT.enableSubtleDof.get() ? 1 : 0);
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_EnableVignette"),
                VoxelRayConfig.CLIENT.enableVignette.get() ? 1 : 0);
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_EnableAces"),
                VoxelRayConfig.CLIENT.enableAcesTonemap.get() ? 1 : 0);
        GL20.glUniform1i(GL20.glGetUniformLocation(compProg, "u_DebugOverlayMode"),
                (debugVoxelOn || rayLockActive) ? 1 : 0);

        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_Exposure"),
                VoxelRayConfig.CLIENT.exposure.get().floatValue());
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_Contrast"),
                VoxelRayConfig.CLIENT.contrast.get().floatValue());
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_Saturation"),
                VoxelRayConfig.CLIENT.saturation.get().floatValue());
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_Vibrance"),
                VoxelRayConfig.CLIENT.vibrance.get().floatValue());
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_SunlitBrightness"),
                VoxelRayConfig.CLIENT.sunlitBrightness.get().floatValue());
        GL20.glUniform1f(GL20.glGetUniformLocation(compProg, "u_ColorWarmth"),
                VoxelRayConfig.CLIENT.colorWarmth.get().floatValue());

        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

        // 4. If /debug ray lock is active, draw live 3D ray beams from the locked 2nd camera!
        //    Cyan = primary camera-to-world rays | Yellow = lit sun rays | Red = blocked shadow rays
        if (rayLockActive && SHADERS.getLineProgram() != 0 && mc.player != null) {
            renderDebugLockedRays(level, mc.player, camPos, projView, sunDirX, sunDirY, sunDirZ);
        }

        // Restore full GL & GlStateManager state cleanly (prevents conflicts with The Broken Script PostChain/EffectInstance shaders)
        GL13.glActiveTexture(GL13.GL_TEXTURE6);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex6);
        GL13.glActiveTexture(GL13.GL_TEXTURE5);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex5);
        GL13.glActiveTexture(GL13.GL_TEXTURE4);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex4);
        GL13.glActiveTexture(GL13.GL_TEXTURE3);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex3);
        GL13.glActiveTexture(GL13.GL_TEXTURE2);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex2);
        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex1);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex0);
        GL13.glActiveTexture(prevActiveTex);
        GL30.glBindVertexArray(prevVao);
        GL20.glUseProgram(prevProgram);
        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, prevFbo);
        GlStateManager._viewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3]);
        GlStateManager._depthMask(prevDepthMask);
        if (depthWasEnabled) GlStateManager._enableDepthTest(); else GlStateManager._disableDepthTest();
        if (blendWasEnabled) GlStateManager._enableBlend(); else GlStateManager._disableBlend();
        if (cullWasEnabled) GlStateManager._enableCull(); else GlStateManager._disableCull();
        if (scissorWasEnabled) GlStateManager._enableScissorTest(); else GlStateManager._disableScissorTest();
    }


    private static void renderDebugLockedRays(
            ClientLevel level, Entity viewer, Vec3 liveCamPos, Matrix4f liveProjView,
            float sunDirX, float sunDirY, float sunDirZ) {
        // Build up to 5x5 = 25 primary rays + 25 shadow rays = 50 line segments (100 verts, 6 floats each)
        float[] verts = new float[512 * 6];
        int vc = 0;

        // Draw a small bright cyan cross at the locked camera origin
        float ox = (float) (lockedCamPos.x - liveCamPos.x);
        float oy = (float) (lockedCamPos.y - liveCamPos.y);
        float oz = (float) (lockedCamPos.z - liveCamPos.z);
        vc = putLine(verts, vc, ox - 0.35f, oy, oz, ox + 0.35f, oy, oz, 0.0f, 1.0f, 1.0f);
        vc = putLine(verts, vc, ox, oy - 0.35f, oz, ox, oy + 0.35f, oz, 0.0f, 1.0f, 1.0f);
        vc = putLine(verts, vc, ox, oy, oz - 0.35f, ox, oy, oz + 0.35f, 0.0f, 1.0f, 1.0f);

        Vector4f tmp = new Vector4f();
        for (int gy = 0; gy < 5; gy++) {
            float ndcY = -0.65f + gy * 0.325f;
            for (int gx = 0; gx < 5; gx++) {
                float ndcX = -0.65f + gx * 0.325f;
                tmp.set(ndcX, ndcY, 1.0f, 1.0f).mul(lockedInvProjView);
                if (Math.abs(tmp.w) < 1e-5f) continue;
                Vec3 dir = new Vec3(tmp.x / tmp.w, tmp.y / tmp.w, tmp.z / tmp.w).normalize();
                Vec3 end = lockedCamPos.add(dir.scale(32.0));
                BlockHitResult hit = level.clip(new ClipContext(
                        lockedCamPos, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, viewer));
                if (hit.getType() != HitResult.Type.BLOCK) continue;

                Vec3 hp = hit.getLocation();
                float hx = (float) (hp.x - liveCamPos.x);
                float hy = (float) (hp.y - liveCamPos.y);
                float hz = (float) (hp.z - liveCamPos.z);

                // Primary ray from locked 2nd camera to hit point (cyan)
                vc = putLine(verts, vc, ox, oy, oz, hx, hy, hz, 0.1f, 0.85f, 1.0f);

                // Sun ray from hit point toward sun (yellow = lit, red = blocked by shadow caster)
                Vec3 sunStart = hp.add(sunDirX * 0.15, sunDirY * 0.15, sunDirZ * 0.15);
                Vec3 sunEnd = sunStart.add(sunDirX * 20.0, sunDirY * 20.0, sunDirZ * 20.0);
                BlockHitResult sunHit = level.clip(new ClipContext(
                        sunStart, sunEnd, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, viewer));
                boolean blocked = (sunHit.getType() == HitResult.Type.BLOCK);
                Vec3 sEnd = blocked ? sunHit.getLocation() : sunStart.add(sunDirX * 10.0, sunDirY * 10.0, sunDirZ * 10.0);
                float sx = (float) (sEnd.x - liveCamPos.x);
                float sy = (float) (sEnd.y - liveCamPos.y);
                float sz = (float) (sEnd.z - liveCamPos.z);
                if (blocked) {
                    vc = putLine(verts, vc, hx, hy, hz, sx, sy, sz, 1.0f, 0.2f, 0.2f);
                } else {
                    vc = putLine(verts, vc, hx, hy, hz, sx, sy, sz, 1.0f, 0.92f, 0.2f);
                }
            }
        }

        if (vc == 0) return;

        GL11.glEnable(GL11.GL_DEPTH_TEST);
        GL11.glDepthMask(false);
        GL11.glLineWidth(2.0f);
        GL20.glUseProgram(SHADERS.getLineProgram());
        try (MemoryStack stack = MemoryStack.stackPush()) {
            FloatBuffer matBuf = stack.mallocFloat(16);
            liveProjView.get(matBuf);
            GL20.glUniformMatrix4fv(GL20.glGetUniformLocation(SHADERS.getLineProgram(), "u_ProjView"), false, matBuf);
            FloatBuffer vBuf = stack.mallocFloat(vc * 6);
            vBuf.put(verts, 0, vc * 6).flip();
            GL30.glBindVertexArray(SHADERS.getLineVao());
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, SHADERS.getLineVbo());
            GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, 0, vBuf);
            GL11.glDrawArrays(GL11.GL_LINES, 0, vc);
        }
    }

    private static int putLine(float[] v, int vc,
                               float x0, float y0, float z0,
                               float x1, float y1, float z1,
                               float r, float g, float b) {
        if (vc + 2 > 512) return vc;
        int i = vc * 6;
        v[i] = x0; v[i + 1] = y0; v[i + 2] = z0; v[i + 3] = r; v[i + 4] = g; v[i + 5] = b;
        i += 6;
        v[i] = x1; v[i + 1] = y1; v[i + 2] = z1; v[i + 3] = r; v[i + 4] = g; v[i + 5] = b;
        return vc + 2;
    }

    @SubscribeEvent
    public static void onRegisterCommands(RegisterClientCommandsEvent event) {
        event.getDispatcher().register(
                Commands.literal("voxelray")
                        .then(Commands.literal("toggle").executes(ctx -> {
                            boolean next = !VoxelRayConfig.CLIENT.enabled.get();
                            VoxelRayConfig.CLIENT.enabled.set(next);
                            VoxelRayConfig.CLIENT_SPEC.save();
                            ctx.getSource().sendSuccess(() -> Component.literal("VoxelRay " + (next ? "enabled" : "disabled")), false);
                            return 1;
                        }))
                        .then(Commands.literal("rebuild").executes(ctx -> {
                            TREE_BUILDER.invalidateAll();
                            ctx.getSource().sendSuccess(() -> Component.literal("VoxelRay 64-tree rebuilt."), false);
                            return 1;
                        }))
                        .then(Commands.literal("resolution")
                                .then(Commands.argument("pixels", IntegerArgumentType.integer(1, 4)).executes(ctx -> {
                                    int px = IntegerArgumentType.getInteger(ctx, "pixels");
                                    VoxelRayConfig.CLIENT.downscaleFactor.set(px);
                                    VoxelRayConfig.CLIENT_SPEC.save();
                                    ctx.getSource().sendSuccess(() -> Component.literal("VoxelRay ray grid set to " + px + "x" + px + " px."), false);
                                    return 1;
                                })))
                        .then(Commands.literal("sunmode").executes(ctx -> {
                            boolean next = !VoxelRayConfig.CLIENT.perAreaSun.get();
                            VoxelRayConfig.CLIENT.perAreaSun.set(next);
                            VoxelRayConfig.CLIENT_SPEC.save();
                            ctx.getSource().sendSuccess(() -> Component.literal("VoxelRay sun mode: " + (next ? "Per-Area" : "Parallel")), false);
                            return 1;
                        }))
                        .then(Commands.literal("subvoxel").executes(ctx -> {
                            boolean next = !VoxelRayConfig.CLIENT.enableSubBlockVoxels.get();
                            VoxelRayConfig.CLIENT.enableSubBlockVoxels.set(next);
                            VoxelRayConfig.CLIENT_SPEC.save();
                            ctx.getSource().sendSuccess(() -> Component.literal("VoxelRay [VERY EXP] 4x4x4 sub-block micro-voxels " + (next ? "enabled" : "disabled")), false);
                            return 1;
                        }))
                        .then(Commands.literal("preset")
                                .then(Commands.argument("name", StringArgumentType.word()).executes(ctx -> {
                                    String name = StringArgumentType.getString(ctx, "name").toLowerCase();
                                    if (!VoxelRayConfig.applyPreset(name)) {
                                        ctx.getSource().sendFailure(Component.literal("Unknown preset. Use: minimal, performance, balanced, ultra, custom"));
                                        return 0;
                                    }
                                    ctx.getSource().sendSuccess(() -> Component.literal("Applied Lossless Shaders preset: " + name), false);
                                    return 1;
                                })))
        );

        // /debug ray lock & /debug voxelview commands
        event.getDispatcher().register(
                Commands.literal("debug")
                        .then(Commands.literal("ray")
                                .then(Commands.literal("lock").executes(ctx -> {
                                    boolean nowLocked = toggleRayLockFromUi();
                                    ctx.getSource().sendSuccess(() -> Component.literal(nowLocked
                                            ? "Lossless Shaders: Locked 2nd ray camera here! Walk away to inspect live rays & shadow frustum."
                                            : "Lossless Shaders: Unlocked ray camera (back to normal)."), false);
                                    return 1;
                                })))
                        .then(Commands.literal("voxelview").executes(ctx -> {
                            boolean next = !VoxelRayConfig.CLIENT.debugVoxelView.get();
                            VoxelRayConfig.CLIENT.debugVoxelView.set(next);
                            VoxelRayConfig.CLIENT_SPEC.save();
                            ctx.getSource().sendSuccess(() -> Component.literal("Lossless Shaders voxelization view " + (next ? "enabled" : "disabled")), false);
                            return 1;
                        }))
        );
    }
}
