package com.voxelray.config;

import com.voxelray.render.VoxelRayRenderer;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Polished dark-glass 6-tab settings screen for Lossless Shaders v1.4:
 * Main | Reflect | Fancy | Feel | Exp! | Debug
 * Includes Interlaced Reflections toggle, fast IGN-Vogel Shadow Gradient, and multi-threaded scanner pipeline.
 */
public final class VoxelRayConfigScreen extends Screen {
    private static final List<String> PRESETS = List.of("potato", "less_potato", "optimized", "least_potato");
    private static final List<String> FEEL_PRESETS = List.of("original", "realistic", "horror", "vibrant", "cinematic", "dreamy");

    private final Screen parent;
    private String selectedPreset = "optimized";
    private int activeTab = 0;

    private final Map<AbstractWidget, String> descriptions = new LinkedHashMap<>();
    private String lastTappedDesc = null;

    public VoxelRayConfigScreen(Screen parent) {
        super(Component.literal("Lossless Shaders v1.4"));
        this.parent = parent;
    }

    private static <T extends Number> T nearest(List<T> values, double target) {
        T best = values.get(0);
        double bestDiff = Double.MAX_VALUE;
        for (T v : values) {
            double d = Math.abs(v.doubleValue() - target);
            if (d < bestDiff) {
                bestDiff = d;
                best = v;
            }
        }
        return best;
    }

    private static String presetLabel(String id) {
        return switch (id) {
            case "potato" -> "Potato";
            case "less_potato" -> "Less Potato";
            case "least_potato" -> "Least Potato";
            default -> "Optimized";
        };
    }

    private static String feelLabel(String id) {
        return switch (id.toLowerCase()) {
            case "realistic" -> "Realistic";
            case "horror" -> "Horror";
            case "vibrant" -> "Vibrant";
            case "cinematic" -> "Cinematic";
            case "dreamy" -> "Dreamy";
            default -> "Original";
        };
    }

    private <W extends AbstractWidget> W addDescribed(W widget, String desc) {
        widget.setTooltip(Tooltip.create(Component.literal(desc)));
        descriptions.put(widget, desc);
        return addRenderableWidget(widget);
    }

    @Override
    protected void init() {
        descriptions.clear();
        int centerX = this.width / 2;
        int tabW = 50;
        int tabGap = 4;
        int totalTabW = tabW * 6 + tabGap * 5;
        int startTabX = centerX - totalTabW / 2;
        int tabY = 26;

        String[] labels = {"Main", "Reflect", "Fancy", "Feel", "Exp!", "Debug"};
        String[] tabDescs = {
                "Core shadows: ray grid, shadow strength, fast IGN soft gradient, small shadows, and anti light z-fighting.",
                "Water & metallic reflections: interlaced half-frame mode, forward chunk range, resolution, steps, and fancy water.",
                "Atmosphere & visual effects: tight distance fog, colored glass light, bloom, god rays, AO, and ACES.",
                "Art-style mood presets (Original, Realistic, Horror, Vibrant, Cinematic, Dreamy) and color tuning.",
                "Experimental & Beta features: 4x4x4 micro-voxels, raytraced dynamic lights, and 3D player/entity/item shadows.",
                "Developer visualization tools: 64-tree voxel overlay and /debug ray lock 2nd camera."
        };
        for (int i = 0; i < 6; i++) {
            final int tabIdx = i;
            String lbl = (activeTab == i) ? ("\u00A7b" + labels[i]) : labels[i];
            Button tabBtn = Button.builder(Component.literal(lbl), b -> {
                activeTab = tabIdx;
                lastTappedDesc = tabDescs[tabIdx];
                this.rebuildWidgets();
            }).bounds(startTabX + i * (tabW + tabGap), tabY, tabW, 18).build();
            addDescribed(tabBtn, tabDescs[i]);
        }

        int colW = 154;
        int gap = 8;
        int leftX = centerX - colW - gap / 2;
        int rightX = centerX + gap / 2;
        int btnH = 19;
        int step = 21;
        int y = 52;

        if (activeTab == 0) {
            // MAIN / CORE SHADOWS TAB
            addDescribed(CycleButton.<String>builder(val -> Component.literal(presetLabel(val)))
                    .withValues(PRESETS)
                    .withInitialValue(selectedPreset)
                    .create(leftX, y, colW, btnH,
                            Component.literal("Preset"),
                            (btn, val) -> {
                                selectedPreset = val;
                                VoxelRayConfig.applyPreset(val);
                                lastTappedDesc = "Applied performance preset: " + presetLabel(val) + ".";
                                this.rebuildWidgets();
                            }),
                    "Performance preset: Potato (fastest 4x4), Less Potato, Optimized (balanced 3x3), or Least Potato (full 1x1).");
            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enabled.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Shaders"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enabled.set(val);
                                lastTappedDesc = "Master switch for all Lossless Shaders passes.";
                            }),
                    "Master switch to turn Lossless Shaders completely ON or OFF.");
            y += step;

            addDescribed(CycleButton.<Integer>builder(val -> Component.literal(switch (val) {
                        case 1 -> "1x1 px";
                        case 2 -> "2x2 px";
                        case 3 -> "3x3 px";
                        default -> "4x4 px";
                    }))
                    .withValues(List.of(1, 2, 3, 4))
                    .withInitialValue(VoxelRayConfig.CLIENT.downscaleFactor.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Ray Grid"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.downscaleFactor.set(val);
                                lastTappedDesc = "Ray grid set to " + val + "x" + val + " pixels per ray.";
                            }),
                    "Pixels traced per ray: 1x1 is native sharpness; 2x2, 3x3, and 4x4 run 4x-16x faster with bilateral upsampling.");

            List<Double> strengthVals = List.of(0.15, 0.25, 0.35, 0.44, 0.55, 0.65, 0.75);
            addDescribed(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                    .withValues(strengthVals)
                    .withInitialValue(nearest(strengthVals, VoxelRayConfig.CLIENT.shadowStrength.get()))
                    .create(rightX, y, colW, btnH,
                            Component.literal("Shadow Str"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.shadowStrength.set(val);
                                lastTappedDesc = "Shadow darkening strength set to " + (int) Math.round(val * 100) + "%.";
                            }),
                    "How dark raytraced shadows are (non-stackable). Lower = airy shadows, higher = deep dramatic shadows.");
            y += step;

            addDescribed(CycleButton.<Boolean>builder(val -> Component.literal(val ? "Per-Area" : "Parallel"))
                    .withValues(List.of(true, false))
                    .withInitialValue(VoxelRayConfig.CLIENT.perAreaSun.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Sun Mode"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.perAreaSun.set(val);
                                lastTappedDesc = val ? "Per-Area sun: fixed sky position per 512x512 region." : "Parallel sun: uniform directional rays everywhere.";
                            }),
                    "Per-Area anchors where the sun sits in the sky per 512x512 world region; Parallel uses uniform rays everywhere.");

            List<Integer> stepVals = List.of(24, 36, 48, 64, 80);
            addDescribed(CycleButton.<Integer>builder(val -> Component.literal(val + " steps"))
                    .withValues(stepVals)
                    .withInitialValue(nearest(stepVals, VoxelRayConfig.CLIENT.maxRaySteps.get()))
                    .create(rightX, y, colW, btnH,
                            Component.literal("Ray Dist"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.maxRaySteps.set(val);
                                lastTappedDesc = "Max ray distance set to " + val + " voxel steps.";
                            }),
                    "Maximum blocks each sunlight ray marches through the 64-tree before stopping. Higher casts longer cliff shadows.");
            y += step;

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableShadowGradient.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Shadow Grad"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableShadowGradient.set(val);
                                lastTappedDesc = "Fast 8-tap IGN Vogel penumbra makes near shadows ultra-soft without losing contact accuracy.";
                            }),
                    "Fast 8-tap IGN-rotated Vogel disk softly blends real shadow edges near you with depth-preserving contact accuracy.");

            List<Integer> gChunkVals = List.of(1, 2, 3, 4, 6, 8);
            addDescribed(CycleButton.<Integer>builder(val -> Component.literal(val + " ch"))
                    .withValues(gChunkVals)
                    .withInitialValue(nearest(gChunkVals, VoxelRayConfig.CLIENT.shadowGradientChunks.get()))
                    .create(rightX, y, colW, btnH,
                            Component.literal("Grad Range"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.shadowGradientChunks.set(val);
                                lastTappedDesc = "Shadow Gradient active within " + val + " chunks around you.";
                            }),
                    "Distance in chunks around the player where the soft Shadow Gradient is active (default 4 ch).");
            y += step;

            List<Integer> gPxVals = List.of(4, 8, 12, 16, 20, 24);
            addDescribed(CycleButton.<Integer>builder(val -> Component.literal(val + " px"))
                    .withValues(gPxVals)
                    .withInitialValue(nearest(gPxVals, VoxelRayConfig.CLIENT.shadowGradientPixels.get()))
                    .create(leftX, y, colW, btnH,
                            Component.literal("Grad Width"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.shadowGradientPixels.set(val);
                                lastTappedDesc = "Shadow edge softness radius set to " + val + " pixels.";
                            }),
                    "Screen pixel radius over which real shadow edges transition smoothly (default 8 px).");

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableSmallShadowSoften.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Small Shadows"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableSmallShadowSoften.set(val);
                                lastTappedDesc = "Tiny 1-14 ray real shadows smoothly soften toward half darkness.";
                            }),
                    "Very small real shadows (1-14 rays) smoothly soften to half darkness with zero flickering cliff.");
            y += step;

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableLightPriority.get())
                    .create(leftX, y, colW * 2 + gap, btnH,
                            Component.literal("Anti Light Z-Fighting (Priority)"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableLightPriority.set(val);
                                lastTappedDesc = "Deterministic priority resolves ambiguous lit/unlit/colored shadow boundaries (dynamic lights still mix).";
                            }),
                    "Eliminates real-shadow & colored-light z-fighting with strict priority (Shadow > Colored Glass > Sun); Dynamic Lights mix.");

        } else if (activeTab == 1) {
            // REFLECT TAB (100% Reflections only!)
            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableWaterReflections.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Water Reflect"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableWaterReflections.set(val);
                                lastTappedDesc = "Subtle voxel-bounced sky & forest reflections on still water (ignores distance fog).";
                            }),
                    "Casts bounced rays off still (non-moving) water into the 64-tree to reflect sky and blocks (ignores fog).");
            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableInterlacedReflections.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Interlaced"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableInterlacedReflections.set(val);
                                lastTappedDesc = "Computes only half the reflection pixels per frame and weaves smoothly with the previous frame (~2x faster!).";
                            }),
                    "Half-frame interlaced reflections: traces 50% of reflection rays per frame and temporally weaves with the last frame (2x faster).");
            y += step;

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableFancyWater.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Fancy Water"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableFancyWater.set(val);
                                lastTappedDesc = "Smooth multi-layer animated waves, sunlit crest glints, and richer depth tint.";
                            }),
                    "Enhances still water with smooth multi-layer waves (calm at grazing angles), sun glints, and richer color.");
            List<Integer> chunkVals = List.of(4, 6, 8);
            addDescribed(CycleButton.<Integer>builder(val -> Component.literal(val + "x" + val + " ch"))
                    .withValues(chunkVals)
                    .withInitialValue(nearest(chunkVals, VoxelRayConfig.CLIENT.waterReflectChunks.get()))
                    .create(rightX, y, colW, btnH,
                            Component.literal("Refl Chunks"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.waterReflectChunks.set(val);
                                lastTappedDesc = "Water reflection square covers " + val + "x" + val + " chunks in front of you.";
                            }),
                    "Chunk size of the forward reflection square in front of you (4x4 fastest, 6x6 balanced, 8x8 longest range).");
            y += step;

            List<Integer> resVals = List.of(128, 192, 288, 384, 512, 640);
            addDescribed(CycleButton.<Integer>builder(val -> Component.literal(val + "x" + (val / 2)))
                    .withValues(resVals)
                    .withInitialValue(nearest(resVals, VoxelRayConfig.CLIENT.waterReflectResolution.get()))
                    .create(leftX, y, colW, btnH,
                            Component.literal("Refl Res"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.waterReflectResolution.set(val);
                                lastTappedDesc = "Water reflection buffer resolution set to " + val + "x" + (val / 2) + ".";
                            }),
                    "Resolution of the water reflection ray grid (128x64 fastest up to 640x320 sharpest; default 288x144).");

            List<Integer> rStepVals = List.of(24, 36, 48, 64, 80, 96);
            addDescribed(CycleButton.<Integer>builder(val -> Component.literal(val + " steps"))
                    .withValues(rStepVals)
                    .withInitialValue(nearest(rStepVals, VoxelRayConfig.CLIENT.waterReflectSteps.get()))
                    .create(rightX, y, colW, btnH,
                            Component.literal("Refl Steps"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.waterReflectSteps.set(val);
                                lastTappedDesc = "Water reflection ray march distance set to " + val + " blocks.";
                            }),
                    "How many voxel blocks each water reflection ray marches before stopping (higher reflects taller cliffs & trees).");
            y += step;

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableReflectedLighting.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Refl Lighting"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableReflectedLighting.set(val);
                                lastTappedDesc = "Traces sunlit vs. shadowed lighting on every non-sky block inside water reflections.";
                            }),
                    "Computes real sunlight/shadow lighting on reflected blocks so sunlit vs. shadowed trees & cliffs look distinct.");

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableMetallicReflections.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Metal Glint"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableMetallicReflections.set(val);
                                lastTappedDesc = "Iron, gold, copper, diamond, and glossy blocks reflect sun & nearby light blobs.";
                            }),
                    "Metallic blocks (iron, gold, copper, diamond, quartz, etc.) reflect the sun and nearby lights as colored specular blobs.");

        } else if (activeTab == 2) {
            // FANCY & ATMOSPHERE TAB
            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableDistanceFog.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Dist Fog"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableDistanceFog.set(val);
                                lastTappedDesc = "Tight-layered native sky-matched distance fog (ignored by reflections).";
                            }),
                    "Native Minecraft sky-matched distance fog with tighter layers; shadows skip fogged terrain, reflections ignore fog.");

            List<Integer> fogVals = List.of(3, 4, 5, 6, 7, 8, 10, 12, 16);
            addDescribed(CycleButton.<Integer>builder(val -> Component.literal(val + " ch"))
                    .withValues(fogVals)
                    .withInitialValue(nearest(fogVals, VoxelRayConfig.CLIENT.fogDistanceChunks.get()))
                    .create(rightX, y, colW, btnH,
                            Component.literal("Fog Dist"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.fogDistanceChunks.set(val);
                                lastTappedDesc = "Distance fog set to " + val + " chunks.";
                            }),
                    "Distance in chunks where native distance fog reaches full blend (default 7 chunks).");
            y += step;

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableColoredLight.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Colored Light"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableColoredLight.set(val);
                                lastTappedDesc = "Stained glass, slime, and honey within 4 chunks tint and softly dim sunlight.";
                            }),
                    "Sunlight passing through stained glass, slime, or honey within 4 chunks tints to that block's color; clear glass is ignored.");
            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableBloom.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Sunlit Bloom"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableBloom.set(val);
                                lastTappedDesc = "Fast 4-tap golden bloom glow specifically on bright sunlit surfaces.";
                            }),
                    "Adds a warm golden bloom halo to sunlit highlights while keeping shadowed areas crisp.");
            y += step;

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableGodRays.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("God Rays"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableGodRays.set(val);
                                lastTappedDesc = "Volumetric sun shafts streaming past trees and overhangs.";
                            }),
                    "Screen-space volumetric sun shafts radiating from the sun when looking near it.");
            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableContactAo.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Contact AO"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableContactAo.set(val);
                                lastTappedDesc = "Subtle ambient occlusion darkening in block corners and crevices.";
                            }),
                    "Adds lightweight depth-based corner darkening in tight block crevices (ignores thin grass/ferns).");
            y += step;

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableAtmoHaze.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Atmo Haze"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableAtmoHaze.set(val);
                                lastTappedDesc = "Tight horizon atmospheric haze matched to the distance fog layer.";
                            }),
                    "Applies a gentle biome-tinted atmospheric haze packed closely alongside the distance fog.");
            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableWetSheen.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Rain Sheen"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableWetSheen.set(val);
                                lastTappedDesc = "Glossy sky-reflection sheen on ground surfaces during rain.";
                            }),
                    "Adds a subtle wet sky-reflection sheen to upward-facing blocks while it is raining.");
            y += step;

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableSubtleDof.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Far DOF"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableSubtleDof.set(val);
                                lastTappedDesc = "Gentle cinematic softening of distant horizon pixels.";
                            }),
                    "Softly blurs very distant horizon pixels for a subtle depth-of-field look.");
            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableAcesTonemap.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("ACES"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableAcesTonemap.set(val);
                                lastTappedDesc = "Filmic ACES tone mapping prevents bright highlights from clipping.";
                            }),
                    "Applies filmic ACES tone mapping for rich highlight roll-off and balanced contrast.");
            y += step;

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableVignette.get())
                    .create(leftX, y, colW * 2 + gap, btnH,
                            Component.literal("Vignette"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableVignette.set(val);
                                lastTappedDesc = "Subtle cinematic darkening around the outer edges of the screen.";
                            }),
                    "Darkens the outer corners of the screen gently for a cinematic or horror mood.");

        } else if (activeTab == 3) {
            // FEEL / ART-STYLE TAB
            String curFeel = VoxelRayConfig.CLIENT.feelPreset.get();
            if (!FEEL_PRESETS.contains(curFeel)) curFeel = "original";
            addDescribed(CycleButton.<String>builder(val -> Component.literal(feelLabel(val)))
                    .withValues(FEEL_PRESETS)
                    .withInitialValue(curFeel)
                    .create(leftX, y, colW * 2 + gap, btnH,
                            Component.literal("Feel Preset"),
                            (btn, val) -> {
                                VoxelRayConfig.applyFeelPreset(val);
                                lastTappedDesc = "Applied Feel preset: " + feelLabel(val) + ".";
                                this.rebuildWidgets();
                            }),
                    "Art-style mood presets: Original (painterly), Realistic (neutral), Horror (cold/dark), Vibrant, Cinematic, or Dreamy.");
            y += step;

            List<Double> sunVals = List.of(0.85, 0.95, 1.00, 1.08, 1.15, 1.25, 1.35);
            addDescribed(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                    .withValues(sunVals)
                    .withInitialValue(nearest(sunVals, VoxelRayConfig.CLIENT.sunlitBrightness.get()))
                    .create(leftX, y, colW, btnH,
                            Component.literal("Sunlit Bright"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.sunlitBrightness.set(val);
                                lastTappedDesc = "Sunlit surface brightness boost: " + (int) Math.round(val * 100) + "%.";
                            }),
                    "Extra brightness boost applied exclusively to sunlit surfaces without brightening shadows.");

            List<Double> warmVals = List.of(-0.30, -0.20, -0.10, 0.0, 0.10, 0.20, 0.30);
            addDescribed(CycleButton.<Double>builder(val -> {
                        int pct = (int) Math.round(val * 100);
                        return Component.literal(pct > 0 ? ("+" + pct + "% Warm") : (pct < 0 ? (pct + "% Cool") : "Neutral"));
                    })
                    .withValues(warmVals)
                    .withInitialValue(nearest(warmVals, VoxelRayConfig.CLIENT.colorWarmth.get()))
                    .create(rightX, y, colW, btnH,
                            Component.literal("Color Temp"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.colorWarmth.set(val);
                                lastTappedDesc = "Color temperature shifted toward cool blue or warm gold.";
                            }),
                    "Shifts overall color temperature cooler (icy/horror blue) or warmer (golden sunset amber).");
            y += step;

            List<Double> satVals = List.of(0.55, 0.70, 0.85, 1.00, 1.08, 1.25, 1.40);
            addDescribed(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                    .withValues(satVals)
                    .withInitialValue(nearest(satVals, VoxelRayConfig.CLIENT.saturation.get()))
                    .create(leftX, y, colW, btnH,
                            Component.literal("Saturation"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.saturation.set(val);
                                lastTappedDesc = "Color saturation set to " + (int) Math.round(val * 100) + "%.";
                            }),
                    "Controls overall color intensity (low = muted horror/realistic, high = lush vibrant colors).");

            List<Double> conVals = List.of(0.85, 0.95, 1.00, 1.04, 1.14, 1.24, 1.35);
            addDescribed(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                    .withValues(conVals)
                    .withInitialValue(nearest(conVals, VoxelRayConfig.CLIENT.contrast.get()))
                    .create(rightX, y, colW, btnH,
                            Component.literal("Contrast"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.contrast.set(val);
                                lastTappedDesc = "Image contrast set to " + (int) Math.round(val * 100) + "%.";
                            }),
                    "Controls separation between darks and brights (low = soft dreamy look, high = punchy cinematic/horror).");
            y += step;

            List<Double> shdVals = List.of(0.20, 0.30, 0.44, 0.55, 0.68, 0.75);
            addDescribed(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                    .withValues(shdVals)
                    .withInitialValue(nearest(shdVals, VoxelRayConfig.CLIENT.shadowStrength.get()))
                    .create(leftX, y, colW, btnH,
                            Component.literal("Shadow Str"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.shadowStrength.set(val);
                                lastTappedDesc = "Shadow strength set to " + (int) Math.round(val * 100) + "%.";
                            }),
                    "How deep shadows appear relative to sunlit ground.");

            List<Double> tintVals = List.of(0.0, 0.5, 0.85, 1.0, 1.25, 1.5);
            addDescribed(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                    .withValues(tintVals)
                    .withInitialValue(nearest(tintVals, VoxelRayConfig.CLIENT.dynamicTintIntensity.get()))
                    .create(rightX, y, colW, btnH,
                            Component.literal("Tint Str"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.dynamicTintIntensity.set(val);
                                lastTappedDesc = "Dynamic biome/time tint strength: " + (int) Math.round(val * 100) + "%.";
                            }),
                    "Strength of automatic warm-sun / cool-shadow biome and time-of-day color tinting.");
            y += step;

            double curBright = VoxelRayConfig.CLIENT.ambientBrightness.get();
            double normBright = Math.max(0.0, Math.min(1.0, (curBright - 0.50) / 1.30));
            addDescribed(new AbstractSliderButton(leftX, y, colW * 2 + gap, btnH,
                    Component.literal("Ambient Brightness: " + (int) Math.round(curBright * 100) + "%"), normBright) {
                @Override
                protected void updateMessage() {
                    double val = 0.50 + this.value * 1.30;
                    setMessage(Component.literal("Ambient Brightness: " + (int) Math.round(val * 100) + "%"));
                }

                @Override
                protected void applyValue() {
                    double val = Math.round((0.50 + this.value * 1.30) * 100.0) / 100.0;
                    VoxelRayConfig.CLIENT.ambientBrightness.set(val);
                    lastTappedDesc = "Ambient brightness set to " + (int) Math.round(val * 100) + "%.";
                }
            }, "Overall scene brightness multiplier (50% darker up to 180% brighter).");

        } else if (activeTab == 4) {
            // EXPERIMENTAL / BETA TAB
            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableSubBlockVoxels.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Micro-Voxels"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableSubBlockVoxels.set(val);
                                lastTappedDesc = "4x4x4 sub-block voxels for exact fence, stair, slab, wall, and door shadows.";
                            }),
                    "Subdivides nearby blocks into 4x4x4 micro-voxels (64 sub-voxels/block) so fences, stairs, slabs, and doors cast exact shadows.");
            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.earlyRayStop.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("[BETA] Early Stop"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.earlyRayStop.set(val);
                                lastTappedDesc = "Stops rays immediately on first solid hit for maximum FPS.";
                            }),
                    "Stops rays on the very first solid block hit for best speed (ON by default).");
            y += step;

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableDynamicLights.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("[BETA] Dyn Light"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableDynamicLights.set(val);
                                lastTappedDesc = "Background-threaded raytraced lights (all 1.21.1 lights; lava stays vanilla).";
                            }),
                    "Scans nearby chunks on a background worker thread for torches, lanterns, bulbs, froglights, etc. (lava stays vanilla).");
            List<Integer> dlVals = List.of(2, 4, 6, 8);
            addDescribed(CycleButton.<Integer>builder(val -> Component.literal(val + "x" + val + " ch"))
                    .withValues(dlVals)
                    .withInitialValue(nearest(dlVals, VoxelRayConfig.CLIENT.dynamicLightChunkRadius.get()))
                    .create(rightX, y, colW, btnH,
                            Component.literal("Light Area"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.dynamicLightChunkRadius.set(val);
                                lastTappedDesc = "Dynamic Light scan area set to " + val + "x" + val + " chunks.";
                            }),
                    "Chunk grid size around you scanned for Beta Dynamic Lights (outside this area, lights remain vanilla).");
            y += step;

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enablePlayerTargetedRays.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Player 3D Rays"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enablePlayerTargetedRays.set(val);
                                lastTappedDesc = "Traces accurate 6-part Steve silhouette & per-item 3D shadows for your player.";
                            }),
                    "Traces sun rays against your player's full 6-part posed Steve model (including crouch) and custom 3D held-item shapes.");
            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableEntityTargetedRays.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Entity 3D Rays"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableEntityTargetedRays.set(val);
                                lastTappedDesc = "Traces articulated 3D limb and per-item shadows for nearby mobs.";
                            }),
                    "Traces sun rays against posed 3D models and custom held-item shapes of nearby entities (higher GPU cost).");
            y += step;

            addDescribed(CycleButton.<Integer>builder(val -> Component.literal(switch (val) {
                        case 0 -> "Low (2 parts)";
                        case 1 -> "Med (4 parts)";
                        default -> "High (6 limbs)";
                    }))
                    .withValues(List.of(0, 1, 2))
                    .withInitialValue(VoxelRayConfig.CLIENT.entityRayAccuracy.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Entity Acc"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.entityRayAccuracy.set(val);
                                lastTappedDesc = "Controls how many articulated body parts are traced per mob (player always uses all 6).";
                            }),
                    "Number of oriented 3D body parts traced per nearby mob (Low = head+torso, Med = +legs, High = +arms; player always uses 6).");

            addDescribed(CycleButton.<Integer>builder(val -> Component.literal(val + " chunks"))
                    .withValues(List.of(1, 2, 3, 4, 5, 6))
                    .withInitialValue(VoxelRayConfig.CLIENT.entityRayChunkRadius.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Entity Rad"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.entityRayChunkRadius.set(val);
                                lastTappedDesc = "Entity 3D shadow tracing radius set to " + val + " chunks.";
                            }),
                    "Chunk radius around you within which nearby entities cast 3D model shadows.");
            y += step;

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.includeModdedEntities.get())
                    .create(leftX, y, colW * 2 + gap, btnH,
                            Component.literal("Include Modded Entities"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.includeModdedEntities.set(val);
                                lastTappedDesc = "Include non-vanilla modded mobs in 3D entity shadow tracing.";
                            }),
                    "When ON, non-vanilla modded mobs also cast articulated 3D shadows (may cost extra FPS in heavy modpacks).");

        } else {
            // DEBUG TAB
            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.debugVoxelView.get())
                    .create(leftX, y, colW * 2 + gap, btnH,
                            Component.literal("Voxelization Overlay View"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.debugVoxelView.set(val);
                                lastTappedDesc = "Visualizes the 64-tree voxel cells and 4x4x4 micro-voxels in world space.";
                            }),
                    "Highlights occupied 64-tree voxels (green/cyan) and 4x4x4 micro-voxels (magenta) directly in world space.");
            y += step + 4;

            boolean locked = VoxelRayRenderer.isRayLockActive();
            addDescribed(Button.builder(
                    Component.literal(locked ? "Unlock Ray Camera (/debug ray lock)" : "Lock 2nd Ray Camera (/debug ray lock)"),
                    btn -> {
                        VoxelRayRenderer.toggleRayLockFromUi();
                        lastTappedDesc = "Locks a 2nd camera where you were looking so you can walk around and inspect live 3D rays!";
                        this.rebuildWidgets();
                    }).bounds(leftX, y, colW * 2 + gap, btnH).build(),
                    "Locks a second camera frustum where you were looking and renders live 3D primary & sun rays as you walk around.");
        }

        addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, btn -> onClose())
                .bounds(centerX - 80, this.height - 24, 160, 18)
                .build());
    }

    @Override
    public void onClose() {
        VoxelRayConfig.CLIENT_SPEC.save();
        if (this.minecraft != null) {
            this.minecraft.setScreen(this.parent);
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        int centerX = this.width / 2;
        int panelW = 336;
        int panelX = centerX - panelW / 2;
        int panelTop = 6;
        int panelBottom = this.height - 4;

        // Sleek translucent dark-glass backdrop panel with crisp subtle border
        graphics.fill(panelX, panelTop, panelX + panelW, panelBottom, 0xCC0D1117);
        graphics.fill(panelX, panelTop, panelX + panelW, panelTop + 1, 0x9938BDF8);
        graphics.fill(panelX, panelBottom - 1, panelX + panelW, panelBottom, 0x6638BDF8);
        graphics.fill(panelX, panelTop, panelX + 1, panelBottom, 0x4438BDF8);
        graphics.fill(panelX + panelW - 1, panelTop, panelX + panelW, panelBottom, 0x4438BDF8);

        // Subtle accent underline below the active tab
        int tabW = 50;
        int tabGap = 4;
        int startTabX = centerX - (tabW * 6 + tabGap * 5) / 2;
        int activeX = startTabX + activeTab * (tabW + tabGap);
        graphics.fill(activeX + 2, 44, activeX + tabW - 2, 46, 0xFF38BDF8);

        super.render(graphics, mouseX, mouseY, partialTick);

        // Header title
        graphics.drawCenteredString(this.font, "\u00A7b\u00A7lLossless Shaders \u00A77v1.4", centerX, 12, 0xFFFFFF);

        // Find hovered or focused widget description (works on both mouse hover & Android touch tap!)
        String activeDesc = null;
        for (Map.Entry<AbstractWidget, String> entry : descriptions.entrySet()) {
            if (entry.getKey().isMouseOver(mouseX, mouseY)) {
                activeDesc = entry.getValue();
                break;
            }
        }
        if (activeDesc == null) {
            activeDesc = (lastTappedDesc != null) ? lastTappedDesc
                    : "Hover or tap any setting to see what it does. All changes save automatically on Done.";
        }

        // Bottom info / description card right above the Done button
        int boxY1 = this.height - 56;
        int boxY2 = this.height - 28;
        graphics.fill(panelX + 10, boxY1, panelX + panelW - 10, boxY2, 0xAA161B22);
        graphics.fill(panelX + 10, boxY1, panelX + 12, boxY2, 0xFF38BDF8);

        List<FormattedCharSequence> lines = this.font.split(Component.literal(activeDesc), panelW - 30);
        int textY = boxY1 + 4;
        for (int i = 0; i < Math.min(2, lines.size()); i++) {
            graphics.drawString(this.font, lines.get(i), panelX + 17, textY + i * 10, 0xD8E6F2, false);
        }
    }
}
