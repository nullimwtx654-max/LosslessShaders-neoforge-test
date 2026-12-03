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
 * Simplified 4-tab dark-glass settings menu for Lossless Shaders v1.7:
 * General | Visuals | Look | Advanced
 * Supports renamed Graphics Presets (Minimal, Performance, Balanced, Ultra, Custom)
 * and Feel Presets (Original, Realistic, Horror, Vibrant, Cinematic, Dreamy, Custom + Advanced Feel).
 */
public final class VoxelRayConfigScreen extends Screen {
    private static final List<String> PRESETS = List.of("minimal", "performance", "balanced", "ultra", "custom");
    private static final List<String> FEEL_PRESETS = List.of("original", "realistic", "horror", "vibrant", "cinematic", "dreamy", "custom");

    private final Screen parent;
    private int activeTab = 0;
    private boolean showAdvancedFeel = false;

    private final Map<AbstractWidget, String> descriptions = new LinkedHashMap<>();
    private String lastTappedDesc = null;

    public VoxelRayConfigScreen(Screen parent) {
        super(Component.literal("Lossless Shaders v1.7"));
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
        return switch (VoxelRayConfig.normalizePresetId(id)) {
            case "minimal" -> "Minimal";
            case "performance" -> "Performance";
            case "ultra" -> "Ultra";
            case "custom" -> "Custom";
            default -> "Balanced";
        };
    }

    private static String feelLabel(String id) {
        return switch (id.toLowerCase()) {
            case "realistic" -> "Realistic";
            case "horror" -> "Horror";
            case "vibrant" -> "Vibrant";
            case "cinematic" -> "Cinematic";
            case "dreamy" -> "Dreamy";
            case "custom" -> "Custom";
            default -> "Original";
        };
    }

    private static String cloudFpsLabel(int ticks) {
        return switch (ticks) {
            case 5 -> "4 FPS";
            case 10 -> "2 FPS";
            case 20 -> "1 FPS";
            default -> "0.5 FPS";
        };
    }

    private static void markCustomGraphics() {
        if (!"custom".equalsIgnoreCase(VoxelRayConfig.CLIENT.qualityPreset.get())) {
            VoxelRayConfig.CLIENT.qualityPreset.set("custom");
        }
    }

    private static void markCustomFeel() {
        if (!"custom".equalsIgnoreCase(VoxelRayConfig.CLIENT.feelPreset.get())) {
            VoxelRayConfig.CLIENT.feelPreset.set("custom");
        }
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
        int tabW = 76;
        int tabGap = 6;
        int totalTabW = tabW * 4 + tabGap * 3;
        int startTabX = centerX - totalTabW / 2;
        int tabY = 26;

        String[] labels = {"General", "Visuals", "Look", "Advanced"};
        String[] tabDescs = {
                "Graphics presets (Minimal to Ultra + Custom), ray grid (1x1..4x4), cloud shadows, fog, and Feel preset.",
                "Water & metal reflections, emissive glow, bloom, god rays, AO, colored glass, and shadow gradient.",
                "Feel presets (including Horror & Custom) plus full advanced color, shadow, and cloud tint tuning.",
                "Ray distance, reflection tuning, experimental micro-voxels, dynamic lights, 3D entity rays, and debug."
        };
        for (int i = 0; i < 4; i++) {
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
            // GENERAL TAB
            String curPreset = VoxelRayConfig.normalizePresetId(VoxelRayConfig.CLIENT.qualityPreset.get());
            addDescribed(CycleButton.<String>builder(val -> Component.literal(presetLabel(val)))
                    .withValues(PRESETS)
                    .withInitialValue(curPreset)
                    .create(leftX, y, colW, btnH,
                            Component.literal("Graphics"),
                            (btn, val) -> {
                                VoxelRayConfig.applyPreset(val);
                                lastTappedDesc = "Graphics preset: " + presetLabel(val)
                                        + ("custom".equals(val) ? " (freely customize every setting across all tabs)." : ".");
                                this.rebuildWidgets();
                            }),
                    "Graphics presets: Minimal (fastest), Performance, Balanced (default), Ultra (1x1 native), or Custom (change everything).");
            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enabled.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Shaders"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enabled.set(val);
                                lastTappedDesc = "Master switch for all Lossless Shaders passes.";
                            }),
                    "Master switch to turn Lossless Shaders ON or OFF.");
            y += step;

            addDescribed(CycleButton.<Integer>builder(val -> Component.literal(val + "x" + val + " px"))
                    .withValues(List.of(1, 2, 3, 4))
                    .withInitialValue(VoxelRayConfig.CLIENT.downscaleFactor.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Ray Grid"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.downscaleFactor.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "Ray grid set to " + val + "x" + val + " pixels per ray.";
                                this.rebuildWidgets();
                            }),
                    "Pixels per ray: 1x1 (full), 2x2 (1/4), 3x3 (1/9 default), or 4x4 (1/16 fastest).");

            List<Double> strengthVals = List.of(0.20, 0.30, 0.44, 0.55, 0.65, 0.72, 0.80);
            addDescribed(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                    .withValues(strengthVals)
                    .withInitialValue(nearest(strengthVals, VoxelRayConfig.CLIENT.shadowStrength.get()))
                    .create(rightX, y, colW, btnH,
                            Component.literal("Shadow Str"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.shadowStrength.set(val);
                                markCustomFeel();
                                lastTappedDesc = "Shadow darkening strength set to " + (int) Math.round(val * 100) + "%.";
                            }),
                    "How dark raytraced shadows are (non-stackable).");
            y += step;

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableCloudShadows.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Cloud Shadows"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableCloudShadows.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "Low-FPS blocky cloud shadows projected across terrain.";
                                this.rebuildWidgets();
                            }),
                    "Projects clouds as shadow-casting blocks updated at low frame rate for near-zero cost.");

            List<Integer> cloudTicks = List.of(5, 10, 20, 40);
            addDescribed(CycleButton.<Integer>builder(val -> Component.literal(cloudFpsLabel(val)))
                    .withValues(cloudTicks)
                    .withInitialValue(nearest(cloudTicks, VoxelRayConfig.CLIENT.cloudShadowUpdateTicks.get()))
                    .create(rightX, y, colW, btnH,
                            Component.literal("Cloud Rate"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.cloudShadowUpdateTicks.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "Cloud shadow blocks refresh at " + cloudFpsLabel(val) + ".";
                                this.rebuildWidgets();
                            }),
                    "How often the blocky cloud shadow grid updates (lower FPS = cheaper cost).");
            y += step;

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableDistanceFog.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Dist Fog"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableDistanceFog.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "Sky-matched native distance fog (reflections ignore fog).";
                                this.rebuildWidgets();
                            }),
                    "Native sky-matched distance fog; distant fogged terrain skips shadow tracing.");

            List<Integer> fogVals = List.of(3, 4, 5, 6, 7, 8, 10, 12, 16);
            addDescribed(CycleButton.<Integer>builder(val -> Component.literal(val + " ch"))
                    .withValues(fogVals)
                    .withInitialValue(nearest(fogVals, VoxelRayConfig.CLIENT.fogDistanceChunks.get()))
                    .create(rightX, y, colW, btnH,
                            Component.literal("Fog Dist"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.fogDistanceChunks.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "Distance fog set to " + val + " chunks.";
                                this.rebuildWidgets();
                            }),
                    "Distance in chunks where distance fog reaches full blend (default 7 ch; 4 ch in Horror).");
            y += step;

            String curFeel = VoxelRayConfig.CLIENT.feelPreset.get();
            if (!FEEL_PRESETS.contains(curFeel)) curFeel = "original";
            addDescribed(CycleButton.<String>builder(val -> Component.literal(feelLabel(val)))
                    .withValues(FEEL_PRESETS)
                    .withInitialValue(curFeel)
                    .create(leftX, y, colW * 2 + gap, btnH,
                            Component.literal("Feel Preset"),
                            (btn, val) -> {
                                VoxelRayConfig.applyFeelPreset(val);
                                if ("custom".equals(val)) showAdvancedFeel = true;
                                lastTappedDesc = "Applied Feel preset: " + feelLabel(val) + " (changes atmosphere, shadows & cloud tint).";
                                this.rebuildWidgets();
                            }),
                    "Mood & cloud-tint presets: Original, Realistic, Horror, Vibrant, Cinematic, Dreamy, or Custom.");

        } else if (activeTab == 1) {
            // VISUALS TAB
            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableWaterReflections.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Water Reflect"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableWaterReflections.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "Voxel-bounced sky and block reflections on still water.";
                            }),
                    "Bounced sky and terrain reflections on still water (ignores distance fog).");
            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableFancyWater.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Fancy Water"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableFancyWater.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "Smooth animated ripples, sun glints, and richer water tint.";
                            }),
                    "Adds smooth animated water ripples, sunlit glints, and deeper tinting on still water.");
            y += step;

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableEmissiveGlow.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Emissive Glow"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableEmissiveGlow.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "Cheap glow halo around torches, lanterns, glowing ores, lava, and the sun.";
                            }),
                    "Cheap toggleable glow around torches, lanterns, glowing ores, lava, and the sun (works day & night).");
            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableBloom.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Sunlit Bloom"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableBloom.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "Soft golden bloom glow on bright sunlit surfaces.";
                            }),
                    "Warm bloom halo on bright sunlit highlights.");
            y += step;

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableMetallicReflections.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Metal Glint"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableMetallicReflections.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "Specular reflections on iron, gold, copper, diamond, and glossy blocks.";
                            }),
                    "Metallic/glossy blocks reflect the sun and nearby light sources.");
            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableColoredLight.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Colored Glass"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableColoredLight.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "Stained glass, slime, and honey tint sunlight passing through them.";
                            }),
                    "Sunlight passing through stained glass, slime, or honey within 4 chunks tints to the block's color.");
            y += step;

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableShadowGradient.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Shadow Grad"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableShadowGradient.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "Distance-scaled shadow penumbra (34 px up close -> 4 px far away).";
                            }),
                    "Distance-tied shadow edge gradient: soft 34 px transition up close, crisp 4 px far away.");
            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableContactAo.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Contact AO"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableContactAo.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "Lightweight depth-based darkening in block corners and crevices.";
                            }),
                    "Subtle ambient occlusion in tight block corners and crevices.");
            y += step;

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableGodRays.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("God Rays"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableGodRays.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "Volumetric screen-space sun shafts streaming past trees and cliffs.";
                            }),
                    "Volumetric screen-space sun shafts radiating from the sun.");
            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableAtmoHaze.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Atmo Haze"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableAtmoHaze.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "Dynamic biome/weather atmospheric horizon haze.";
                            }),
                    "Biome- and weather-tinted atmospheric haze along the horizon.");
            y += step;

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableWetSheen.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Rain Sheen"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableWetSheen.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "Glossy wet sky reflection on ground blocks during rain.";
                            }),
                    "Subtle wet sky-reflection sheen on upward-facing surfaces during rain.");
            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableAcesTonemap.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("ACES"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableAcesTonemap.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "Filmic ACES tone mapping for rich highlights and balanced contrast.";
                            }),
                    "Filmic ACES tone mapping prevents bright highlights from clipping.");

        } else if (activeTab == 2) {
            // LOOK / FEEL & CUSTOM FEEL ADVANCED TAB
            String curFeel = VoxelRayConfig.CLIENT.feelPreset.get();
            if (!FEEL_PRESETS.contains(curFeel)) curFeel = "original";
            addDescribed(CycleButton.<String>builder(val -> Component.literal(feelLabel(val)))
                    .withValues(FEEL_PRESETS)
                    .withInitialValue(curFeel)
                    .create(leftX, y, colW, btnH,
                            Component.literal("Feel"),
                            (btn, val) -> {
                                VoxelRayConfig.applyFeelPreset(val);
                                if ("custom".equals(val)) showAdvancedFeel = true;
                                lastTappedDesc = "Feel preset: " + feelLabel(val) + " (sets mood, fog, shadows & cloud tint).";
                                this.rebuildWidgets();
                            }),
                    "Feel presets: Original, Realistic, Horror (dark foggy mood), Vibrant, Cinematic, Dreamy, or Custom.");

            addDescribed(Button.builder(
                    Component.literal(showAdvancedFeel ? "Page: Advanced" : "Page: Standard"),
                    btn -> {
                        showAdvancedFeel = !showAdvancedFeel;
                        lastTappedDesc = showAdvancedFeel
                                ? "Advanced Custom Feel: exposure, vibrance, shadow saturation, cloud tint & underside."
                                : "Standard Look: sunlit brightness, color temp, saturation, contrast & brightness.";
                        this.rebuildWidgets();
                    }).bounds(rightX, y, colW, btnH).build(),
                    "Switch between Standard Look controls and Advanced Custom Feel controls (cloud tint, shadow sat, vibrance, exposure).");
            y += step;

            if (!showAdvancedFeel) {
                List<Double> sunVals = List.of(0.85, 0.95, 1.00, 1.08, 1.15, 1.25, 1.35);
                addDescribed(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                        .withValues(sunVals)
                        .withInitialValue(nearest(sunVals, VoxelRayConfig.CLIENT.sunlitBrightness.get()))
                        .create(leftX, y, colW, btnH,
                                Component.literal("Sunlit Bright"),
                                (btn, val) -> {
                                    VoxelRayConfig.CLIENT.sunlitBrightness.set(val);
                                    markCustomFeel();
                                    lastTappedDesc = "Sunlit surface brightness boost: " + (int) Math.round(val * 100) + "%.";
                                    this.rebuildWidgets();
                                }),
                        "Extra brightness boost on sunlit surfaces without washing out shadows.");

                List<Double> warmVals = List.of(-0.30, -0.26, -0.20, -0.10, 0.0, 0.10, 0.20, 0.30);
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
                                    markCustomFeel();
                                    lastTappedDesc = "Color temperature shifted toward cool blue or warm gold.";
                                    this.rebuildWidgets();
                                }),
                        "Shifts overall color temperature cooler (blue/horror) or warmer (golden).");
                y += step;

                List<Double> satVals = List.of(0.50, 0.65, 0.85, 1.00, 1.08, 1.25, 1.40);
                addDescribed(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                        .withValues(satVals)
                        .withInitialValue(nearest(satVals, VoxelRayConfig.CLIENT.saturation.get()))
                        .create(leftX, y, colW, btnH,
                                Component.literal("Saturation"),
                                (btn, val) -> {
                                    VoxelRayConfig.CLIENT.saturation.set(val);
                                    markCustomFeel();
                                    lastTappedDesc = "Color saturation set to " + (int) Math.round(val * 100) + "%.";
                                    this.rebuildWidgets();
                                }),
                        "Controls overall color intensity (sand is auto-softened by 25% so it stays natural).");

                List<Double> conVals = List.of(0.85, 0.95, 1.00, 1.04, 1.14, 1.24, 1.30, 1.40);
                addDescribed(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                        .withValues(conVals)
                        .withInitialValue(nearest(conVals, VoxelRayConfig.CLIENT.contrast.get()))
                        .create(rightX, y, colW, btnH,
                                Component.literal("Contrast"),
                                (btn, val) -> {
                                    VoxelRayConfig.CLIENT.contrast.set(val);
                                    markCustomFeel();
                                    lastTappedDesc = "Image contrast set to " + (int) Math.round(val * 100) + "%.";
                                    this.rebuildWidgets();
                                }),
                        "Controls separation between dark shadows and bright highlights.");
                y += step;

                List<Double> tintVals = List.of(0.0, 0.5, 0.85, 1.0, 1.25, 1.5);
                addDescribed(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                        .withValues(tintVals)
                        .withInitialValue(nearest(tintVals, VoxelRayConfig.CLIENT.dynamicTintIntensity.get()))
                        .create(leftX, y, colW, btnH,
                                Component.literal("Tint Str"),
                                (btn, val) -> {
                                    VoxelRayConfig.CLIENT.dynamicTintIntensity.set(val);
                                    markCustomFeel();
                                    lastTappedDesc = "Dynamic biome/time/weather tint strength: " + (int) Math.round(val * 100) + "%.";
                                    this.rebuildWidgets();
                                }),
                        "Strength of automatic biome, weather, and time-of-day atmospheric color tinting.");

                addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableVignette.get())
                        .create(rightX, y, colW, btnH,
                                Component.literal("Vignette"),
                                (btn, val) -> {
                                    VoxelRayConfig.CLIENT.enableVignette.set(val);
                                    markCustomFeel();
                                    lastTappedDesc = "Subtle darkening around screen edges.";
                                    this.rebuildWidgets();
                                }),
                        "Darkens outer screen edges for a cinematic or horror mood.");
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
                        markCustomFeel();
                        lastTappedDesc = "Ambient brightness set to " + (int) Math.round(val * 100) + "%.";
                    }
                }, "Overall scene brightness multiplier (50% darker up to 180% brighter).");

            } else {
                // ADVANCED CUSTOM FEEL PAGE
                List<Double> cloudTintVals = List.of(0.0, 0.4, 0.75, 0.90, 1.05, 1.20, 1.40);
                addDescribed(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                        .withValues(cloudTintVals)
                        .withInitialValue(nearest(cloudTintVals, VoxelRayConfig.CLIENT.cloudTintStrength.get()))
                        .create(leftX, y, colW, btnH,
                                Component.literal("Cloud Tint"),
                                (btn, val) -> {
                                    VoxelRayConfig.CLIENT.cloudTintStrength.set(val);
                                    markCustomFeel();
                                    lastTappedDesc = "Cloud upper/lower time-weather-biome tint strength: " + (int) Math.round(val * 100) + "%.";
                                    this.rebuildWidgets();
                                }),
                        "Strength of realistic time/weather/biome tinting on cloud tops and undersides (non-stacking).");

                List<Double> cloudUnderVals = List.of(0.0, 0.25, 0.40, 0.55, 0.70, 0.85, 1.0);
                addDescribed(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                        .withValues(cloudUnderVals)
                        .withInitialValue(nearest(cloudUnderVals, VoxelRayConfig.CLIENT.cloudUndersideDepth.get()))
                        .create(rightX, y, colW, btnH,
                                Component.literal("Cloud Shade"),
                                (btn, val) -> {
                                    VoxelRayConfig.CLIENT.cloudUndersideDepth.set(val);
                                    markCustomFeel();
                                    lastTappedDesc = "Cloud underside shading depth: " + (int) Math.round(val * 100) + "%.";
                                    this.rebuildWidgets();
                                }),
                        "How much darker and cooler cloud undersides are compared to sunlit cloud tops.");
                y += step;

                List<Double> shdSatVals = List.of(0.75, 0.90, 1.05, 1.20, 1.38, 1.55, 1.75);
                addDescribed(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                        .withValues(shdSatVals)
                        .withInitialValue(nearest(shdSatVals, VoxelRayConfig.CLIENT.shadowSaturation.get()))
                        .create(leftX, y, colW, btnH,
                                Component.literal("Shadow Sat"),
                                (btn, val) -> {
                                    VoxelRayConfig.CLIENT.shadowSaturation.set(val);
                                    markCustomFeel();
                                    lastTappedDesc = "Shadow chroma/saturation set to " + (int) Math.round(val * 100) + "%.";
                                    this.rebuildWidgets();
                                }),
                        "Controls how rich and saturated shadows look (default 138% prevents grey muddy shadows).");

                List<Double> vibVals = List.of(0.0, 0.08, 0.16, 0.28, 0.40, 0.60);
                addDescribed(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                        .withValues(vibVals)
                        .withInitialValue(nearest(vibVals, VoxelRayConfig.CLIENT.vibrance.get()))
                        .create(rightX, y, colW, btnH,
                                Component.literal("Vibrance"),
                                (btn, val) -> {
                                    VoxelRayConfig.CLIENT.vibrance.set(val);
                                    markCustomFeel();
                                    lastTappedDesc = "Smart vibrance boost: " + (int) Math.round(val * 100) + "%.";
                                    this.rebuildWidgets();
                                }),
                        "Boosts muted colors more than already-saturated colors.");
                y += step;

                List<Double> expVals = List.of(0.75, 0.86, 0.95, 1.05, 1.15, 1.30, 1.50);
                addDescribed(CycleButton.<Double>builder(val -> Component.literal((int) Math.round(val * 100) + "%"))
                        .withValues(expVals)
                        .withInitialValue(nearest(expVals, VoxelRayConfig.CLIENT.exposure.get()))
                        .create(leftX, y, colW, btnH,
                                Component.literal("Exposure"),
                                (btn, val) -> {
                                    VoxelRayConfig.CLIENT.exposure.set(val);
                                    markCustomFeel();
                                    lastTappedDesc = "Scene exposure multiplier: " + (int) Math.round(val * 100) + "%.";
                                    this.rebuildWidgets();
                                }),
                        "Camera exposure multiplier before tone mapping.");

                addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableSubtleDof.get())
                        .create(rightX, y, colW, btnH,
                                Component.literal("Far DOF"),
                                (btn, val) -> {
                                    VoxelRayConfig.CLIENT.enableSubtleDof.set(val);
                                    markCustomFeel();
                                    lastTappedDesc = "Subtle depth-of-field softening on distant horizon terrain.";
                                    this.rebuildWidgets();
                                }),
                        "Softly blurs very distant horizon pixels for a gentle cinematic look.");
                y += step;

                List<Integer> nearPxVals = List.of(8, 13, 18, 24, 34, 48);
                addDescribed(CycleButton.<Integer>builder(val -> Component.literal(val + " px"))
                        .withValues(nearPxVals)
                        .withInitialValue(nearest(nearPxVals, VoxelRayConfig.CLIENT.shadowGradientNearPixels.get()))
                        .create(leftX, y, colW, btnH,
                                Component.literal("Grad Near"),
                                (btn, val) -> {
                                    VoxelRayConfig.CLIENT.shadowGradientNearPixels.set(val);
                                    markCustomGraphics();
                                    lastTappedDesc = "Close-up shadow gradient width set to " + val + " px (exponential curve).";
                                }),
                        "Max shadow gradient pixel radius up close (default 13 px; increase for higher resolutions).");

                List<Integer> farPxVals = List.of(1, 2, 3, 4, 6);
                addDescribed(CycleButton.<Integer>builder(val -> Component.literal(val + " px"))
                        .withValues(farPxVals)
                        .withInitialValue(nearest(farPxVals, VoxelRayConfig.CLIENT.shadowGradientFarPixels.get()))
                        .create(rightX, y, colW, btnH,
                                Component.literal("Grad Far"),
                                (btn, val) -> {
                                    VoxelRayConfig.CLIENT.shadowGradientFarPixels.set(val);
                                    markCustomGraphics();
                                    lastTappedDesc = "Far shadow gradient width set to " + val + " px (beyond 5 chunks).";
                                }),
                        "Minimum shadow gradient pixel radius after 5 chunks (default 1 px; ~3 px at 4 chunks).");
            }

        } else {
            // ADVANCED / EXPERIMENTAL / DEBUG TAB
            List<Integer> stepVals = List.of(24, 36, 48, 64, 80);
            addDescribed(CycleButton.<Integer>builder(val -> Component.literal(val + " steps"))
                    .withValues(stepVals)
                    .withInitialValue(nearest(stepVals, VoxelRayConfig.CLIENT.maxRaySteps.get()))
                    .create(leftX, y, colW, btnH,
                            Component.literal("Ray Dist"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.maxRaySteps.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "Max ray distance set to " + val + " voxel steps.";
                            }),
                    "Maximum blocks each sunlight ray marches through the 64-tree.");

            List<Integer> resVals = List.of(128, 160, 200, 256, 320, 448);
            addDescribed(CycleButton.<Integer>builder(val -> Component.literal(val + "x" + (val / 2)))
                    .withValues(resVals)
                    .withInitialValue(nearest(resVals, VoxelRayConfig.CLIENT.waterReflectResolution.get()))
                    .create(rightX, y, colW, btnH,
                            Component.literal("Water Res"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.waterReflectResolution.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "Water reflection buffer set to " + val + "x" + (val / 2) + ".";
                            }),
                    "Resolution of the still-water reflection buffer (default 200x100).");
            y += step;

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableSubBlockVoxels.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Micro-Voxels"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableSubBlockVoxels.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "[Experimental] 4x4x4 sub-block voxels for fences, stairs, slabs, and doors.";
                            }),
                    "[Experimental] Subdivides nearby blocks into 4x4x4 micro-voxels for exact non-cube shadows.");
            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableDynamicLights.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Dyn Lights"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableDynamicLights.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "[Beta] Raytraced colored point lights for torches/lanterns/entities.";
                            }),
                    "[Beta] Raytraced colored dynamic lights for light-emitting blocks and glowing/held items.");
            y += step;

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enablePlayerTargetedRays.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Player 3D"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enablePlayerTargetedRays.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "[Experimental] 6-part posed Steve & held-item 3D shadow rays.";
                            }),
                    "[Experimental] Traces sun rays against your player's 6-part posed model and held item.");
            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableEntityTargetedRays.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Entity 3D"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableEntityTargetedRays.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "[Experimental] Posed 3D limb & held-item shadows for nearby mobs.";
                            }),
                    "[Experimental] Traces sun rays against nearby mobs' posed 3D models.");
            y += step;

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableFullWaterReflections.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Full Reflect"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableFullWaterReflections.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "[Experimental] Reflects grass, vines, flowers, and entities within 1 chunk in front of water.";
                            }),
                    "[Experimental] Reflects non-block foliage (grass, vines) and entities in a 1-chunk zone in front of water.");
            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableReflectionBlur.get())
                    .create(rightX, y, colW, btnH,
                            Component.literal("Refl Blur"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableReflectionBlur.set(val);
                                markCustomGraphics();
                                lastTappedDesc = "[Experimental] Softly blurs water reflections for a silky diffused look.";
                            }),
                    "[Experimental] Adds a smooth 5-tap blur to water reflections.");
            y += step;

            addDescribed(CycleButton.onOffBuilder(VoxelRayConfig.CLIENT.enableWarmupScreen.get())
                    .create(leftX, y, colW, btnH,
                            Component.literal("Load Screen"),
                            (btn, val) -> {
                                VoxelRayConfig.CLIENT.enableWarmupScreen.set(val);
                                lastTappedDesc = "15s world-load warmup screen so 64-tree shadows are ready before you move.";
                            }),
                    "Up to 15-second loading screen on world join while the 64-tree voxel cache builds.");

            boolean locked = VoxelRayRenderer.isRayLockActive();
            addDescribed(Button.builder(
                    Component.literal(locked ? "Unlock Ray Cam" : "Lock Ray Cam"),
                    btn -> {
                        VoxelRayRenderer.toggleRayLockFromUi();
                        lastTappedDesc = "Locks a 2nd camera frustum so you can walk around and inspect live 3D rays.";
                        this.rebuildWidgets();
                    }).bounds(rightX, y, colW, btnH).build(),
                    "Locks a second camera where you were looking and draws live 3D primary & shadow rays.");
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

        graphics.fill(panelX, panelTop, panelX + panelW, panelBottom, 0xCC0D1117);
        graphics.fill(panelX, panelTop, panelX + panelW, panelTop + 1, 0x9938BDF8);
        graphics.fill(panelX, panelBottom - 1, panelX + panelW, panelBottom, 0x6638BDF8);
        graphics.fill(panelX, panelTop, panelX + 1, panelBottom, 0x4438BDF8);
        graphics.fill(panelX + panelW - 1, panelTop, panelX + panelW, panelBottom, 0x4438BDF8);

        int tabW = 76;
        int tabGap = 6;
        int startTabX = centerX - (tabW * 4 + tabGap * 3) / 2;
        int activeX = startTabX + activeTab * (tabW + tabGap);
        graphics.fill(activeX + 2, 44, activeX + tabW - 2, 46, 0xFF38BDF8);

        super.render(graphics, mouseX, mouseY, partialTick);

        graphics.drawCenteredString(this.font, "\u00A7b\u00A7lLossless Shaders \u00A77v1.7", centerX, 12, 0xFFFFFF);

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
