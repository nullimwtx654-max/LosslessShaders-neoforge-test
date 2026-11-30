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

    public static boolean applyPreset(String name) {
        switch (name.toLowerCase()) {
            case "potato" -> {
                CLIENT.downscaleFactor.set(4);
                CLIENT.maxRaySteps.set(24);
                CLIENT.enableGodRays.set(false);
                CLIENT.enableContactAo.set(false);
                CLIENT.enableBloom.set(false);
                CLIENT.enableAtmoHaze.set(false);
                CLIENT.enableWetSheen.set(false);
                CLIENT.enableSubtleDof.set(false);
                CLIENT.enableVignette.set(false);
                CLIENT.enableWaterReflections.set(false);
                CLIENT.enableInterlacedReflections.set(true);
                CLIENT.enableFancyWater.set(false);
                CLIENT.enableReflectedLighting.set(false);
                CLIENT.enableMetallicReflections.set(false);
                CLIENT.enableShadowGradient.set(false);
                CLIENT.enableAcesTonemap.set(true);
                CLIENT.enablePlayerTargetedRays.set(false);
                CLIENT.enableEntityTargetedRays.set(false);
                CLIENT.enableSubBlockVoxels.set(false);
            }
            case "less_potato", "lesspotato" -> {
                CLIENT.downscaleFactor.set(3);
                CLIENT.maxRaySteps.set(36);
                CLIENT.enableGodRays.set(false);
                CLIENT.enableContactAo.set(true);
                CLIENT.enableBloom.set(false);
                CLIENT.enableAtmoHaze.set(true);
                CLIENT.enableWetSheen.set(true);
                CLIENT.enableSubtleDof.set(false);
                CLIENT.enableVignette.set(false);
                CLIENT.enableWaterReflections.set(false);
                CLIENT.enableInterlacedReflections.set(true);
                CLIENT.enableFancyWater.set(false);
                CLIENT.enableReflectedLighting.set(false);
                CLIENT.enableMetallicReflections.set(false);
                CLIENT.enableShadowGradient.set(false);
                CLIENT.enableAcesTonemap.set(true);
                CLIENT.enablePlayerTargetedRays.set(false);
                CLIENT.enableEntityTargetedRays.set(false);
                CLIENT.enableSubBlockVoxels.set(false);
            }
            case "optimized" -> {
                CLIENT.downscaleFactor.set(3);
                CLIENT.maxRaySteps.set(48);
                CLIENT.enableGodRays.set(true);
                CLIENT.enableContactAo.set(true);
                CLIENT.enableBloom.set(true);
                CLIENT.enableAtmoHaze.set(true);
                CLIENT.enableWetSheen.set(true);
                CLIENT.enableSubtleDof.set(false);
                CLIENT.enableVignette.set(false);
                CLIENT.enableWaterReflections.set(true);
                CLIENT.enableInterlacedReflections.set(true);
                CLIENT.enableFancyWater.set(true);
                CLIENT.enableReflectedLighting.set(true);
                CLIENT.enableMetallicReflections.set(true);
                CLIENT.enableShadowGradient.set(true);
                CLIENT.enableAcesTonemap.set(true);
            }
            case "least_potato", "leastpotato" -> {
                CLIENT.downscaleFactor.set(1);
                CLIENT.maxRaySteps.set(64);
                CLIENT.enableGodRays.set(true);
                CLIENT.enableContactAo.set(true);
                CLIENT.enableBloom.set(true);
                CLIENT.enableAtmoHaze.set(true);
                CLIENT.enableWetSheen.set(true);
                CLIENT.enableSubtleDof.set(true);
                CLIENT.enableVignette.set(true);
                CLIENT.enableWaterReflections.set(true);
                CLIENT.enableInterlacedReflections.set(true);
                CLIENT.enableFancyWater.set(true);
                CLIENT.enableReflectedLighting.set(true);
                CLIENT.enableMetallicReflections.set(true);
                CLIENT.enableShadowGradient.set(true);
                CLIENT.enableAcesTonemap.set(true);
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
        CLIENT.feelPreset.set(id);
        switch (id) {
            case "original" -> {
                CLIENT.shadowStrength.set(0.44);
                CLIENT.dynamicTintIntensity.set(1.0);
                CLIENT.ambientBrightness.set(1.00);
                CLIENT.sunlitBrightness.set(1.08);
                CLIENT.exposure.set(1.05);
                CLIENT.contrast.set(1.04);
                CLIENT.saturation.set(1.08);
                CLIENT.vibrance.set(0.16);
                CLIENT.colorWarmth.set(0.00);
                CLIENT.enableBloom.set(true);
                CLIENT.enableVignette.set(false);
                CLIENT.enableAcesTonemap.set(true);
                CLIENT.enableSubtleDof.set(false);
            }
            case "realistic" -> {
                CLIENT.shadowStrength.set(0.48);
                CLIENT.dynamicTintIntensity.set(0.55);
                CLIENT.ambientBrightness.set(0.98);
                CLIENT.sunlitBrightness.set(1.04);
                CLIENT.exposure.set(1.02);
                CLIENT.contrast.set(1.08);
                CLIENT.saturation.set(0.96);
                CLIENT.vibrance.set(0.08);
                CLIENT.colorWarmth.set(-0.04);
                CLIENT.enableBloom.set(false);
                CLIENT.enableVignette.set(false);
                CLIENT.enableAcesTonemap.set(true);
                CLIENT.enableSubtleDof.set(false);
            }
            case "horror" -> {
                CLIENT.shadowStrength.set(0.68);
                CLIENT.dynamicTintIntensity.set(0.85);
                CLIENT.ambientBrightness.set(0.76);
                CLIENT.sunlitBrightness.set(0.92);
                CLIENT.exposure.set(0.90);
                CLIENT.contrast.set(1.24);
                CLIENT.saturation.set(0.62);
                CLIENT.vibrance.set(0.00);
                CLIENT.colorWarmth.set(-0.24);
                CLIENT.enableBloom.set(false);
                CLIENT.enableVignette.set(true);
                CLIENT.enableAcesTonemap.set(true);
                CLIENT.enableSubtleDof.set(false);
            }
            case "vibrant" -> {
                CLIENT.shadowStrength.set(0.40);
                CLIENT.dynamicTintIntensity.set(1.25);
                CLIENT.ambientBrightness.set(1.05);
                CLIENT.sunlitBrightness.set(1.15);
                CLIENT.exposure.set(1.06);
                CLIENT.contrast.set(1.10);
                CLIENT.saturation.set(1.32);
                CLIENT.vibrance.set(0.38);
                CLIENT.colorWarmth.set(0.12);
                CLIENT.enableBloom.set(true);
                CLIENT.enableVignette.set(false);
                CLIENT.enableAcesTonemap.set(true);
                CLIENT.enableSubtleDof.set(false);
            }
            case "cinematic" -> {
                CLIENT.shadowStrength.set(0.56);
                CLIENT.dynamicTintIntensity.set(1.10);
                CLIENT.ambientBrightness.set(0.94);
                CLIENT.sunlitBrightness.set(1.10);
                CLIENT.exposure.set(1.02);
                CLIENT.contrast.set(1.16);
                CLIENT.saturation.set(1.04);
                CLIENT.vibrance.set(0.16);
                CLIENT.colorWarmth.set(0.06);
                CLIENT.enableBloom.set(true);
                CLIENT.enableVignette.set(true);
                CLIENT.enableAcesTonemap.set(true);
                CLIENT.enableSubtleDof.set(true);
            }
            case "dreamy" -> {
                CLIENT.shadowStrength.set(0.30);
                CLIENT.dynamicTintIntensity.set(1.15);
                CLIENT.ambientBrightness.set(1.12);
                CLIENT.sunlitBrightness.set(1.16);
                CLIENT.exposure.set(1.08);
                CLIENT.contrast.set(0.95);
                CLIENT.saturation.set(1.18);
                CLIENT.vibrance.set(0.28);
                CLIENT.colorWarmth.set(0.18);
                CLIENT.enableBloom.set(true);
                CLIENT.enableVignette.set(false);
                CLIENT.enableAcesTonemap.set(false);
                CLIENT.enableSubtleDof.set(true);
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
        public final ModConfigSpec.IntValue voxelChunkRadius;
        public final ModConfigSpec.IntValue downscaleFactor;
        public final ModConfigSpec.IntValue maxRaySteps;
        public final ModConfigSpec.BooleanValue perAreaSun;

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
        public final ModConfigSpec.BooleanValue enableDistanceFog;
        public final ModConfigSpec.IntValue fogDistanceChunks;
        public final ModConfigSpec.BooleanValue enableAtmoHaze;
        public final ModConfigSpec.BooleanValue enableWetSheen;
        public final ModConfigSpec.BooleanValue enableSubtleDof;
        public final ModConfigSpec.BooleanValue enableVignette;
        public final ModConfigSpec.BooleanValue enableColoredLight;
        public final ModConfigSpec.BooleanValue enableWaterReflections;
        public final ModConfigSpec.BooleanValue enableInterlacedReflections;
        public final ModConfigSpec.BooleanValue enableFancyWater;
        public final ModConfigSpec.BooleanValue enableReflectedLighting;
        public final ModConfigSpec.IntValue waterReflectChunks;
        public final ModConfigSpec.IntValue waterReflectResolution;
        public final ModConfigSpec.IntValue waterReflectSteps;
        public final ModConfigSpec.BooleanValue enableMetallicReflections;
        public final ModConfigSpec.BooleanValue enableShadowGradient;
        public final ModConfigSpec.IntValue shadowGradientChunks;
        public final ModConfigSpec.IntValue shadowGradientPixels;
        public final ModConfigSpec.BooleanValue enableSmallShadowSoften;
        public final ModConfigSpec.BooleanValue enableLightPriority;

        // Dynamic atmosphere & color tuning
        public final ModConfigSpec.DoubleValue shadowStrength;
        public final ModConfigSpec.DoubleValue dynamicTintIntensity;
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
                    .comment("If true, each world area computes where the sun sits in the sky for that area (never moves with the player).")
                    .define("perAreaSun", true);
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
            enableWaterReflections = builder
                    .comment("Voxel-bounced sky and forest reflections on still (non-moving) water.")
                    .define("enableWaterReflections", true);
            enableInterlacedReflections = builder
                    .comment("Interlaced half-frame reflections: computes 50% of reflection pixels per frame and weaves with previous frame (~2x faster).")
                    .define("enableInterlacedReflections", true);
            enableFancyWater = builder
                    .comment("Adds smooth, non-flickery animated water ripples, sunlit glints, and richer water tinting on still water.")
                    .define("enableFancyWater", true);
            enableReflectedLighting = builder
                    .comment("Compute sunlight/shadow lighting on non-sky blocks inside water reflections.")
                    .define("enableReflectedLighting", true);
            waterReflectChunks = builder
                    .comment("Forward reflection square size in chunks (4 = 4x4 ch, 6 = 6x6 ch, 8 = 8x8 ch; default 4).")
                    .defineInRange("waterReflectChunks", 4, 4, 8);
            waterReflectResolution = builder
                    .comment("Horizontal width of the water reflection ray grid (height is half; 128 to 640, default 288 = 288x144).")
                    .defineInRange("waterReflectResolution", 288, 128, 640);
            waterReflectSteps = builder
                    .comment("Maximum voxel steps marched by each water reflection ray (24 to 96, default 48).")
                    .defineInRange("waterReflectSteps", 48, 24, 96);
            enableMetallicReflections = builder
                    .comment("Metallic/glossy blocks (iron, gold, copper, diamond, quartz, etc.) reflect the sun and nearby lights as colored specular blobs.")
                    .define("enableMetallicReflections", true);
            enableShadowGradient = builder
                    .comment("Near-Shadow Gradient Maker: smoothly transitions lit pixels into dark shadows near the player.")
                    .define("enableShadowGradient", true);
            shadowGradientChunks = builder
                    .comment("Chunk radius around the player where the Shadow Gradient Maker is active (1 to 8 chunks, default 4).")
                    .defineInRange("shadowGradientChunks", 4, 1, 8);
            shadowGradientPixels = builder
                    .comment("Number of screen pixels on the lit side over which light gradually fades into a dark shadow (4 to 24 px, default 8).")
                    .defineInRange("shadowGradientPixels", 8, 4, 24);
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
            dynamicTintIntensity = builder
                    .comment("Intensity of dynamic biome + weather + time-of-day atmospheric tinting (0.0 to 1.5).")
                    .defineInRange("dynamicTintIntensity", 1.0, 0.0, 1.5);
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
                    .comment("Visual Feel / Art-Style mood preset: original, realistic, horror, vibrant, cinematic, dreamy.")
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
