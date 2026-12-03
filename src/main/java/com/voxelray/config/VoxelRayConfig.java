package com.voxelray.config;

import net.neoforged.neoforge.common.ModConfigSpec;
import org.apache.commons.lang3.tuple.Pair;

public final class VoxelRayConfig {
    public static final Client CLIENT;
    public static final ModConfigSpec CLIENT_SPEC;

    static {
        Pair<Client, ModConfigSpec> pair = new ModConfigSpec.Builder().configure(Client::new);
        CLIENT = pair.getLeft();
        CLIENT_SPEC = pair.getRight();
    }

    private VoxelRayConfig() {
    }

    public static boolean isActive() {
        return CLIENT_SPEC.isLoaded() && CLIENT.enabled.get();
    }

    public static String normalizePresetId(String name) {
        if (name == null) return "balanced";
        return switch (name.toLowerCase()) {
            case "minimal", "potato" -> "minimal";
            case "performance", "less_potato", "lesspotato" -> "performance";
            case "balanced", "optimized" -> "balanced";
            case "ultra", "least_potato", "leastpotato" -> "ultra";
            case "custom" -> "custom";
            default -> "balanced";
        };
    }

    public static boolean applyPreset(String name) {
        String id = name.toLowerCase();
        switch (id) {
            case "minimal", "potato" -> {
                CLIENT.qualityPreset.set("minimal");
                CLIENT.voxelChunkRadius.set(4);
                CLIENT.downscaleFactor.set(4);
                CLIENT.maxRaySteps.set(24);
                CLIENT.earlyRayStop.set(true);
                CLIENT.enableCloudShadows.set(false);
                CLIENT.cloudShadowUpdateTicks.set(20);
                CLIENT.enableShadowGradient.set(false);
                CLIENT.enableSmallShadowSoften.set(false);
                CLIENT.enableLightPriority.set(true);
                CLIENT.enableDistanceFog.set(true);
                CLIENT.fogDistanceChunks.set(5);
                CLIENT.enableGodRays.set(false);
                CLIENT.enableContactAo.set(false);
                CLIENT.enableBloom.set(false);
                CLIENT.enableEmissiveGlow.set(false);
                CLIENT.enableAtmoHaze.set(false);
                CLIENT.enableWetSheen.set(false);
                CLIENT.enableSubtleDof.set(false);
                CLIENT.enableVignette.set(false);
                CLIENT.enableColoredLight.set(false);
                CLIENT.enableWaterReflections.set(false);
                CLIENT.enableFancyWater.set(false);
                CLIENT.enableFullWaterReflections.set(false);
                CLIENT.enableReflectionBlur.set(false);
                CLIENT.enableReflectedLighting.set(false);
                CLIENT.enableMetallicReflections.set(false);
                CLIENT.enableAcesTonemap.set(true);
                CLIENT.enableDynamicLights.set(false);
                CLIENT.enablePlayerTargetedRays.set(false);
                CLIENT.enableEntityTargetedRays.set(false);
                CLIENT.enableSubBlockVoxels.set(false);
            }
            case "performance", "less_potato", "lesspotato" -> {
                CLIENT.qualityPreset.set("performance");
                CLIENT.voxelChunkRadius.set(5);
                CLIENT.downscaleFactor.set(3);
                CLIENT.maxRaySteps.set(36);
                CLIENT.earlyRayStop.set(true);
                CLIENT.enableCloudShadows.set(true);
                CLIENT.cloudShadowUpdateTicks.set(20);
                CLIENT.enableShadowGradient.set(true);
                CLIENT.shadowGradientChunks.set(3);
                CLIENT.shadowGradientNearPixels.set(13);
                CLIENT.shadowGradientFarPixels.set(1);
                CLIENT.enableSmallShadowSoften.set(true);
                CLIENT.enableLightPriority.set(true);
                CLIENT.enableDistanceFog.set(true);
                CLIENT.fogDistanceChunks.set(6);
                CLIENT.enableGodRays.set(false);
                CLIENT.enableContactAo.set(true);
                CLIENT.enableBloom.set(false);
                CLIENT.enableEmissiveGlow.set(true);
                CLIENT.enableAtmoHaze.set(true);
                CLIENT.enableWetSheen.set(true);
                CLIENT.enableSubtleDof.set(false);
                CLIENT.enableVignette.set(false);
                CLIENT.enableColoredLight.set(false);
                CLIENT.enableWaterReflections.set(false);
                CLIENT.enableFancyWater.set(false);
                CLIENT.enableFullWaterReflections.set(false);
                CLIENT.enableReflectionBlur.set(false);
                CLIENT.enableReflectedLighting.set(false);
                CLIENT.enableMetallicReflections.set(false);
                CLIENT.enableAcesTonemap.set(true);
                CLIENT.enableDynamicLights.set(false);
                CLIENT.enablePlayerTargetedRays.set(false);
                CLIENT.enableEntityTargetedRays.set(false);
                CLIENT.enableSubBlockVoxels.set(false);
            }
            case "balanced", "optimized" -> {
                CLIENT.qualityPreset.set("balanced");
                CLIENT.voxelChunkRadius.set(6);
                CLIENT.downscaleFactor.set(3);
                CLIENT.maxRaySteps.set(48);
                CLIENT.earlyRayStop.set(true);
                CLIENT.enableCloudShadows.set(true);
                CLIENT.cloudShadowUpdateTicks.set(10);
                CLIENT.enableShadowGradient.set(true);
                CLIENT.shadowGradientChunks.set(4);
                CLIENT.shadowGradientNearPixels.set(13);
                CLIENT.shadowGradientFarPixels.set(1);
                CLIENT.enableSmallShadowSoften.set(true);
                CLIENT.enableLightPriority.set(true);
                CLIENT.enableDistanceFog.set(true);
                CLIENT.fogDistanceChunks.set(7);
                CLIENT.enableGodRays.set(true);
                CLIENT.enableContactAo.set(true);
                CLIENT.enableBloom.set(true);
                CLIENT.enableEmissiveGlow.set(true);
                CLIENT.enableAtmoHaze.set(true);
                CLIENT.enableWetSheen.set(true);
                CLIENT.enableSubtleDof.set(false);
                CLIENT.enableVignette.set(false);
                CLIENT.enableColoredLight.set(false);
                CLIENT.enableWaterReflections.set(true);
                CLIENT.enableFancyWater.set(true);
                CLIENT.enableReflectedLighting.set(true);
                CLIENT.enableFullWaterReflections.set(false);
                CLIENT.enableReflectionBlur.set(false);
                CLIENT.waterReflectChunks.set(3);
                CLIENT.waterReflectResolution.set(200);
                CLIENT.waterReflectSteps.set(48);
                CLIENT.enableMetallicReflections.set(true);
                CLIENT.enableAcesTonemap.set(true);
                CLIENT.enableDynamicLights.set(false);
                CLIENT.enablePlayerTargetedRays.set(false);
                CLIENT.enableEntityTargetedRays.set(false);
                CLIENT.enableSubBlockVoxels.set(false);
            }
            case "ultra", "least_potato", "leastpotato" -> {
                CLIENT.qualityPreset.set("ultra");
                CLIENT.voxelChunkRadius.set(8);
                CLIENT.downscaleFactor.set(1);
                CLIENT.maxRaySteps.set(64);
                CLIENT.earlyRayStop.set(true);
                CLIENT.enableCloudShadows.set(true);
                CLIENT.cloudShadowUpdateTicks.set(5);
                CLIENT.enableShadowGradient.set(true);
                CLIENT.shadowGradientChunks.set(6);
                CLIENT.shadowGradientNearPixels.set(13);
                CLIENT.shadowGradientFarPixels.set(1);
                CLIENT.enableSmallShadowSoften.set(true);
                CLIENT.enableLightPriority.set(true);
                CLIENT.enableDistanceFog.set(true);
                CLIENT.fogDistanceChunks.set(10);
                CLIENT.enableGodRays.set(true);
                CLIENT.enableContactAo.set(true);
                CLIENT.enableBloom.set(true);
                CLIENT.enableEmissiveGlow.set(true);
                CLIENT.enableAtmoHaze.set(true);
                CLIENT.enableWetSheen.set(true);
                CLIENT.enableSubtleDof.set(true);
                CLIENT.enableVignette.set(true);
                CLIENT.enableColoredLight.set(true);
                CLIENT.enableWaterReflections.set(true);
                CLIENT.enableFancyWater.set(true);
                CLIENT.enableReflectedLighting.set(true);
                CLIENT.enableFullWaterReflections.set(false);
                CLIENT.enableReflectionBlur.set(true);
                CLIENT.waterReflectChunks.set(4);
                CLIENT.waterReflectResolution.set(320);
                CLIENT.waterReflectSteps.set(64);
                CLIENT.enableMetallicReflections.set(true);
                CLIENT.enableAcesTonemap.set(true);
                CLIENT.enableDynamicLights.set(false);
                CLIENT.enablePlayerTargetedRays.set(false);
                CLIENT.enableEntityTargetedRays.set(false);
                CLIENT.enableSubBlockVoxels.set(false);
            }
            case "custom" -> {
                // Keep all current user-chosen graphics values intact
                CLIENT.qualityPreset.set("custom");
            }
            default -> {
                return false;
            }
        }
        CLIENT_SPEC.save();
        return true;
    }

    public static boolean applyFeelPreset(String name) {
        String id = name.toLowerCase();
        switch (id) {
            case "original" -> {
                CLIENT.feelPreset.set("original");
                CLIENT.shadowStrength.set(0.44);
                CLIENT.shadowSaturation.set(1.38);
                CLIENT.dynamicTintIntensity.set(1.0);
                CLIENT.ambientBrightness.set(1.00);
                CLIENT.sunlitBrightness.set(1.08);
                CLIENT.exposure.set(1.05);
                CLIENT.contrast.set(1.04);
                CLIENT.saturation.set(1.08);
                CLIENT.vibrance.set(0.16);
                CLIENT.colorWarmth.set(0.00);
                CLIENT.cloudTintStrength.set(0.90);
                CLIENT.cloudUndersideDepth.set(0.55);
                CLIENT.enableBloom.set(true);
                CLIENT.enableEmissiveGlow.set(true);
                CLIENT.enableVignette.set(false);
                CLIENT.enableAcesTonemap.set(true);
                CLIENT.enableSubtleDof.set(false);
                CLIENT.fogDistanceChunks.set(7);
            }
            case "realistic" -> {
                CLIENT.feelPreset.set("realistic");
                CLIENT.shadowStrength.set(0.48);
                CLIENT.shadowSaturation.set(1.18);
                CLIENT.dynamicTintIntensity.set(0.65);
                CLIENT.ambientBrightness.set(0.98);
                CLIENT.sunlitBrightness.set(1.04);
                CLIENT.exposure.set(1.02);
                CLIENT.contrast.set(1.08);
                CLIENT.saturation.set(0.96);
                CLIENT.vibrance.set(0.08);
                CLIENT.colorWarmth.set(-0.04);
                CLIENT.cloudTintStrength.set(0.75);
                CLIENT.cloudUndersideDepth.set(0.62);
                CLIENT.enableBloom.set(false);
                CLIENT.enableEmissiveGlow.set(true);
                CLIENT.enableVignette.set(false);
                CLIENT.enableAcesTonemap.set(true);
                CLIENT.enableSubtleDof.set(false);
                CLIENT.fogDistanceChunks.set(8);
            }
            case "horror" -> {
                // Dark, foggy, cold-overcast atmospheric horror preset
                CLIENT.feelPreset.set("horror");
                CLIENT.shadowStrength.set(0.72);
                CLIENT.shadowSaturation.set(0.88);
                CLIENT.dynamicTintIntensity.set(1.05);
                CLIENT.ambientBrightness.set(0.72);
                CLIENT.sunlitBrightness.set(0.88);
                CLIENT.exposure.set(0.86);
                CLIENT.contrast.set(1.30);
                CLIENT.saturation.set(0.50);
                CLIENT.vibrance.set(0.00);
                CLIENT.colorWarmth.set(-0.26);
                CLIENT.cloudTintStrength.set(1.15);
                CLIENT.cloudUndersideDepth.set(0.80);
                CLIENT.enableDistanceFog.set(true);
                CLIENT.fogDistanceChunks.set(4);
                CLIENT.enableAtmoHaze.set(true);
                CLIENT.enableBloom.set(false);
                CLIENT.enableEmissiveGlow.set(true);
                CLIENT.enableVignette.set(true);
                CLIENT.enableAcesTonemap.set(true);
                CLIENT.enableSubtleDof.set(false);
            }
            case "vibrant" -> {
                CLIENT.feelPreset.set("vibrant");
                CLIENT.shadowStrength.set(0.40);
                CLIENT.shadowSaturation.set(1.52);
                CLIENT.dynamicTintIntensity.set(1.25);
                CLIENT.ambientBrightness.set(1.05);
                CLIENT.sunlitBrightness.set(1.15);
                CLIENT.exposure.set(1.06);
                CLIENT.contrast.set(1.10);
                CLIENT.saturation.set(1.32);
                CLIENT.vibrance.set(0.38);
                CLIENT.colorWarmth.set(0.12);
                CLIENT.cloudTintStrength.set(1.05);
                CLIENT.cloudUndersideDepth.set(0.50);
                CLIENT.enableBloom.set(true);
                CLIENT.enableEmissiveGlow.set(true);
                CLIENT.enableVignette.set(false);
                CLIENT.enableAcesTonemap.set(true);
                CLIENT.enableSubtleDof.set(false);
                CLIENT.fogDistanceChunks.set(7);
            }
            case "cinematic" -> {
                CLIENT.feelPreset.set("cinematic");
                CLIENT.shadowStrength.set(0.56);
                CLIENT.shadowSaturation.set(1.32);
                CLIENT.dynamicTintIntensity.set(1.10);
                CLIENT.ambientBrightness.set(0.94);
                CLIENT.sunlitBrightness.set(1.10);
                CLIENT.exposure.set(1.02);
                CLIENT.contrast.set(1.16);
                CLIENT.saturation.set(1.04);
                CLIENT.vibrance.set(0.16);
                CLIENT.colorWarmth.set(0.06);
                CLIENT.cloudTintStrength.set(1.00);
                CLIENT.cloudUndersideDepth.set(0.68);
                CLIENT.enableBloom.set(true);
                CLIENT.enableEmissiveGlow.set(true);
                CLIENT.enableVignette.set(true);
                CLIENT.enableAcesTonemap.set(true);
                CLIENT.enableSubtleDof.set(true);
                CLIENT.fogDistanceChunks.set(7);
            }
            case "dreamy" -> {
                CLIENT.feelPreset.set("dreamy");
                CLIENT.shadowStrength.set(0.30);
                CLIENT.shadowSaturation.set(1.42);
                CLIENT.dynamicTintIntensity.set(1.15);
                CLIENT.ambientBrightness.set(1.12);
                CLIENT.sunlitBrightness.set(1.16);
                CLIENT.exposure.set(1.08);
                CLIENT.contrast.set(0.95);
                CLIENT.saturation.set(1.18);
                CLIENT.vibrance.set(0.28);
                CLIENT.colorWarmth.set(0.18);
                CLIENT.cloudTintStrength.set(1.10);
                CLIENT.cloudUndersideDepth.set(0.35);
                CLIENT.enableBloom.set(true);
                CLIENT.enableEmissiveGlow.set(true);
                CLIENT.enableVignette.set(false);
                CLIENT.enableAcesTonemap.set(false);
                CLIENT.enableSubtleDof.set(true);
                CLIENT.fogDistanceChunks.set(7);
            }
            case "custom" -> {
                // Keep all current custom look/cloud values intact
                CLIENT.feelPreset.set("custom");
            }
            default -> {
                return false;
            }
        }
        CLIENT_SPEC.save();
        return true;
    }

    public static final class Client {
        // Core raytracing
        public final ModConfigSpec.BooleanValue enabled;
        public final ModConfigSpec.ConfigValue<String> qualityPreset;
        public final ModConfigSpec.IntValue voxelChunkRadius;
        public final ModConfigSpec.IntValue downscaleFactor;
        public final ModConfigSpec.IntValue maxRaySteps;
        public final ModConfigSpec.BooleanValue perAreaSun;

        // Cloud shadows (low-FPS blocky cloud shadow grid)
        public final ModConfigSpec.BooleanValue enableCloudShadows;
        public final ModConfigSpec.IntValue cloudShadowUpdateTicks;

        // Experimental / Unrecommended targeted 3D-model & sub-voxel rays
        public final ModConfigSpec.BooleanValue enablePlayerTargetedRays;
        public final ModConfigSpec.BooleanValue enableEntityTargetedRays;
        public final ModConfigSpec.IntValue entityRayAccuracy;
        public final ModConfigSpec.IntValue entityRayChunkRadius;
        public final ModConfigSpec.BooleanValue includeModdedEntities;
        public final ModConfigSpec.BooleanValue enableSubBlockVoxels;
        public final ModConfigSpec.BooleanValue enableDynamicLights;
        public final ModConfigSpec.IntValue dynamicLightChunkRadius;
        public final ModConfigSpec.BooleanValue earlyRayStop;
        public final ModConfigSpec.BooleanValue debugVoxelView;

        // Fancy shader effects
        public final ModConfigSpec.BooleanValue enableGodRays;
        public final ModConfigSpec.BooleanValue enableContactAo;
        public final ModConfigSpec.BooleanValue enableBloom;
        public final ModConfigSpec.BooleanValue enableEmissiveGlow;
        public final ModConfigSpec.BooleanValue enableDistanceFog;
        public final ModConfigSpec.IntValue fogDistanceChunks;
        public final ModConfigSpec.BooleanValue enableAtmoHaze;
        public final ModConfigSpec.BooleanValue enableWetSheen;
        public final ModConfigSpec.BooleanValue enableSubtleDof;
        public final ModConfigSpec.BooleanValue enableVignette;
        public final ModConfigSpec.BooleanValue enableColoredLight;
        public final ModConfigSpec.BooleanValue enableWarmupScreen;
        public final ModConfigSpec.BooleanValue enableWaterReflections;
        public final ModConfigSpec.BooleanValue enableFancyWater;
        public final ModConfigSpec.BooleanValue enableFullWaterReflections;
        public final ModConfigSpec.BooleanValue enableReflectionBlur;
        public final ModConfigSpec.BooleanValue enableReflectedLighting;
        public final ModConfigSpec.IntValue waterReflectChunks;
        public final ModConfigSpec.IntValue waterReflectResolution;
        public final ModConfigSpec.IntValue waterReflectSteps;
        public final ModConfigSpec.BooleanValue enableMetallicReflections;
        public final ModConfigSpec.BooleanValue enableShadowGradient;
        public final ModConfigSpec.IntValue shadowGradientChunks;
        public final ModConfigSpec.IntValue shadowGradientPixels;
        public final ModConfigSpec.IntValue shadowGradientNearPixels;
        public final ModConfigSpec.IntValue shadowGradientFarPixels;
        public final ModConfigSpec.BooleanValue enableSmallShadowSoften;
        public final ModConfigSpec.BooleanValue enableLightPriority;

        // Dynamic atmosphere & color tuning
        public final ModConfigSpec.DoubleValue shadowStrength;
        public final ModConfigSpec.DoubleValue shadowSaturation;
        public final ModConfigSpec.DoubleValue dynamicTintIntensity;
        public final ModConfigSpec.DoubleValue cloudTintStrength;
        public final ModConfigSpec.DoubleValue cloudUndersideDepth;
        public final ModConfigSpec.BooleanValue enableAcesTonemap;
        public final ModConfigSpec.DoubleValue ambientBrightness;
        public final ModConfigSpec.DoubleValue exposure;
        public final ModConfigSpec.DoubleValue contrast;
        public final ModConfigSpec.DoubleValue saturation;
        public final ModConfigSpec.DoubleValue vibrance;
        public final ModConfigSpec.ConfigValue<String> feelPreset;
        public final ModConfigSpec.DoubleValue sunlitBrightness;
        public final ModConfigSpec.DoubleValue colorWarmth;

        Client(ModConfigSpec.Builder builder) {
            builder.push("raytracing");
            enabled = builder
                    .comment("Enable VoxelRay 64-tree raytraced shadows and dynamic atmosphere.")
                    .define("enabled", true);
            qualityPreset = builder
                    .comment("Graphics preset: minimal, performance, balanced, ultra, custom.")
                    .define("qualityPreset", "balanced");
            voxelChunkRadius = builder
                    .comment("Chunk radius around the player to index into the 64-tree (default 6 = 13x13 chunks).")
                    .defineInRange("voxelChunkRadius", 6, 3, 10);
            downscaleFactor = builder
                    .comment("Pixels per ray: 1 = 1x1 (full), 2 = 2x2 (1/4), 3 = 3x3 (1/9), 4 = 4x4 (1/16).")
                    .defineInRange("downscaleFactor", 3, 1, 4);
            maxRaySteps = builder
                    .comment("Maximum 64-tree DDA steps per ray.")
                    .defineInRange("maxRaySteps", 48, 16, 96);
            perAreaSun = builder
                    .comment("If false (default), uses true parallel Minecraft sun position everywhere; if true, anchors sun per 512x512 area.")
                    .define("perAreaSun", false);
            enableCloudShadows = builder
                    .comment("Low-FPS blocky cloud shadow projection: treats clouds as shadow-casting blocks updated every N ticks.")
                    .define("enableCloudShadows", true);
            cloudShadowUpdateTicks = builder
                    .comment("Ticks between cloud shadow grid updates (5 = 4 FPS, 10 = 2 FPS, 20 = 1 FPS, 40 = 0.5 FPS).")
                    .defineInRange("cloudShadowUpdateTicks", 10, 2, 60);
            builder.pop();

            builder.push("experimental_unrecommended");
            enablePlayerTargetedRays = builder
                    .comment("[EXPERIMENTAL / UNRECOMMENDED] Sun shoots targeted rays through the player's posed 3D model limbs/head at their exact angle to cast shadows.")
                    .define("enablePlayerTargetedRays", false);
            enableEntityTargetedRays = builder
                    .comment("[EXPERIMENTAL / UNRECOMMENDED] Sun shoots targeted rays through posed 3D models of nearby entities.")
                    .define("enableEntityTargetedRays", false);
            entityRayAccuracy = builder
                    .comment("Entity 3D model ray accuracy: 0 = Low (2 parts), 1 = Medium (4 parts), 2 = High (full 6-part articulated pose).")
                    .defineInRange("entityRayAccuracy", 1, 0, 2);
            entityRayChunkRadius = builder
                    .comment("Chunk radius around the player to trace entity 3D models (1-6 chunks).")
                    .defineInRange("entityRayChunkRadius", 2, 1, 6);
            includeModdedEntities = builder
                    .comment("Include non-vanilla (modded) entities in targeted 3D-model shadow rays.")
                    .define("includeModdedEntities", false);
            enableSubBlockVoxels = builder
                    .comment("[VERY EXPERIMENTAL] Subdivides nearby blocks into 4x4x4 micro-voxels (64 sub-voxels per block) from their collision/shape boxes so fences, stairs, slabs, walls, and doors cast exact sub-block shadows.")
                    .define("enableSubBlockVoxels", false);
            enableDynamicLights = builder
                    .comment("[BETA / EXPERIMENTAL / UNOPTIMIZED] Raytraced stackable colored dynamic lights for light-emitting blocks and held/glowing entities within the configured chunk area.")
                    .define("enableDynamicLights", false);
            dynamicLightChunkRadius = builder
                    .comment("Chunk grid size (N x N chunks around player) scanned for beta Dynamic Lights (default 4 = 4x4 chunks).")
                    .defineInRange("dynamicLightChunkRadius", 4, 2, 8);
            earlyRayStop = builder
                    .comment("[BETA] Stop rays immediately on first solid hit for maximum performance (ON by default).")
                    .define("earlyRayStop", true);
            debugVoxelView = builder
                    .comment("[DEBUG] Visualize the 64-tree voxelization and 4x4x4 micro-voxel grid directly in world space.")
                    .define("debugVoxelView", false);
            builder.pop();

            builder.push("fancy_effects");
            enableGodRays = builder
                    .comment("Volumetric screen-space sun shafts / god rays streaming through trees and overhangs.")
                    .define("enableGodRays", true);
            enableContactAo = builder
                    .comment("Lightweight depth-based ambient occlusion in corners and crevices.")
                    .define("enableContactAo", true);
            enableBloom = builder
                    .comment("Subtle warm bloom glow on bright sunlit highlights.")
                    .define("enableBloom", true);
            enableEmissiveGlow = builder
                    .comment("Cheap screen-space glow halo around torches, lanterns, glowing ores, lava, and the sun.")
                    .define("enableEmissiveGlow", true);
            enableDistanceFog = builder
                    .comment("Native Minecraft distance fog to hide far shadow flickering (ON by default at 7 chunks).")
                    .define("enableDistanceFog", true);
            fogDistanceChunks = builder
                    .comment("Distance in chunks where native distance fog reaches full blend (default 7 chunks).")
                    .defineInRange("fogDistanceChunks", 7, 3, 16);
            enableAtmoHaze = builder
                    .comment("Dynamic biome/weather/time atmospheric distance haze.")
                    .define("enableAtmoHaze", true);
            enableWetSheen = builder
                    .comment("Glossy sky-reflection sheen on ground surfaces during rain.")
                    .define("enableWetSheen", true);
            enableSubtleDof = builder
                    .comment("Gentle cinematic softening of distant horizon pixels.")
                    .define("enableSubtleDof", false);
            enableVignette = builder
                    .comment("Subtle cinematic screen-edge vignette.")
                    .define("enableVignette", false);
            enableColoredLight = builder
                    .comment("Tint and slightly dim sunlight passing through colored transparent blocks (stained glass/panes, slime, honey) within 4 chunks; normal glass is ignored.")
                    .define("enableColoredLight", false);
            enableWarmupScreen = builder
                    .comment("Show up to 15-second loading screen on world join while the 64-tree voxel cache builds.")
                    .define("enableWarmupScreen", true);
            enableWaterReflections = builder
                    .comment("Interlaced voxel-bounced sky, cloud, and textured block reflections on still water.")
                    .define("enableWaterReflections", true);
            enableFancyWater = builder
                    .comment("Adds full-res animated water ripples, sunlit glints, and richer water tinting on still water.")
                    .define("enableFancyWater", true);
            enableFullWaterReflections = builder
                    .comment("[EXPERIMENTAL] Reflects non-block foliage (grass, vines, flowers) and entities in a 1-chunk zone in front of the water surface.")
                    .define("enableFullWaterReflections", false);
            enableReflectionBlur = builder
                    .comment("[EXPERIMENTAL] Softly blurs water reflections for a silky diffused look.")
                    .define("enableReflectionBlur", false);
            enableReflectedLighting = builder
                    .comment("Compute sunlight/shadow lighting on non-sky blocks inside water reflections.")
                    .define("enableReflectedLighting", true);
            waterReflectChunks = builder
                    .comment("Forward reflection square size in chunks (2 to 8 chunks, default 3 = 3x3 chunks in front of player).")
                    .defineInRange("waterReflectChunks", 3, 2, 8);
            waterReflectResolution = builder
                    .comment("Horizontal width of the water reflection ray grid (height is half; 96 to 512, default 200 = 200x100, 30% lighter).")
                    .defineInRange("waterReflectResolution", 200, 96, 512);
            waterReflectSteps = builder
                    .comment("Maximum voxel steps marched by each water reflection ray (24 to 96, default 48).")
                    .defineInRange("waterReflectSteps", 48, 24, 96);
            enableMetallicReflections = builder
                    .comment("Metallic/glossy blocks (iron, gold, copper, diamond, quartz, etc.) reflect the sun and nearby lights as colored specular blobs.")
                    .define("enableMetallicReflections", true);
            enableShadowGradient = builder
                    .comment("Distance-scaled Shadow Gradient: smoothly softens shadow edges from 34 px up close to 4 px far away.")
                    .define("enableShadowGradient", true);
            shadowGradientChunks = builder
                    .comment("Distance in chunks over which the shadow gradient transitions from near (34 px) to far (4 px).")
                    .defineInRange("shadowGradientChunks", 4, 1, 8);
            shadowGradientPixels = builder
                    .comment("Legacy static gradient width (superseded by distance-tied near/far pixels).")
                    .defineInRange("shadowGradientPixels", 8, 4, 34);
            shadowGradientNearPixels = builder
                    .comment("Shadow gradient pixel radius when close to the surface (default 13 px; tunable for higher resolutions).")
                    .defineInRange("shadowGradientNearPixels", 13, 4, 48);
            shadowGradientFarPixels = builder
                    .comment("Shadow gradient pixel radius at/beyond 5 chunks (default 1 px).")
                    .defineInRange("shadowGradientFarPixels", 1, 1, 16);
            enableSmallShadowSoften = builder
                    .comment("Very small shadows covering only 1 to 14 rays are rendered half as dark.")
                    .define("enableSmallShadowSoften", true);
            enableLightPriority = builder
                    .comment("Deterministic lighting priority rules to eliminate light/color z-fighting (Dynamic Lights still mix). ON by default.")
                    .define("enableLightPriority", true);
            builder.pop();

            builder.push("color_tuning");
            shadowStrength = builder
                    .comment("Non-stackable shadow darkening strength (default 0.44 = 44%).")
                    .defineInRange("shadowStrength", 0.44, 0.0, 0.85);
            shadowSaturation = builder
                    .comment("Chroma multiplier applied inside shadowed regions (1.0 = neutral, 1.38 = vivid saturated shadows).")
                    .defineInRange("shadowSaturation", 1.38, 0.60, 1.80);
            dynamicTintIntensity = builder
                    .comment("Intensity of dynamic biome + weather + time-of-day atmospheric tinting (0.0 to 1.5).")
                    .defineInRange("dynamicTintIntensity", 1.0, 0.0, 1.5);
            cloudTintStrength = builder
                    .comment("Strength of real-life time/weather/biome upper-side & underside cloud tinting (0.0 to 1.4).")
                    .defineInRange("cloudTintStrength", 0.90, 0.0, 1.4);
            cloudUndersideDepth = builder
                    .comment("How much darker/cooler cloud undersides are compared to cloud tops (0.0 to 1.0).")
                    .defineInRange("cloudUndersideDepth", 0.55, 0.0, 1.0);
            enableAcesTonemap = builder
                    .comment("Apply ACES filmic tone mapping.")
                    .define("enableAcesTonemap", true);
            ambientBrightness = builder
                    .comment("Overall ambient brightness multiplier (0.50 = 50% darker, 1.00 = default, 1.80 = 180% brighter).")
                    .defineInRange("ambientBrightness", 1.00, 0.50, 1.80);
            exposure = builder.defineInRange("exposure", 1.05, 0.5, 2.0);
            contrast = builder.defineInRange("contrast", 1.04, 0.7, 1.5);
            saturation = builder.defineInRange("saturation", 1.08, 0.5, 1.6);
            vibrance = builder.defineInRange("vibrance", 0.16, 0.0, 0.8);
            feelPreset = builder
                    .comment("Visual Feel / Art-Style mood preset: original, realistic, horror, vibrant, cinematic, dreamy, custom.")
                    .define("feelPreset", "original");
            sunlitBrightness = builder
                    .comment("Brightness boost on sunlit areas (0.80 to 1.40, default 1.08).")
                    .defineInRange("sunlitBrightness", 1.08, 0.80, 1.40);
            colorWarmth = builder
                    .comment("Color temperature shift (-0.40 cool/blue to +0.40 warm/golden).")
                    .defineInRange("colorWarmth", 0.00, -0.40, 0.40);
            builder.pop();
        }
    }
}
