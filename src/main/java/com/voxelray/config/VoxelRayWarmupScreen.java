package com.voxelray.config;

import com.voxelray.render.VoxelRayRenderer;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * Up to 15-second world-load warmup screen so the 64-tree voxel cache and async world grids
 * finish building before gameplay starts, preventing initial chunk-indexing lag spikes.
 */
public final class VoxelRayWarmupScreen extends Screen {
    private static final long MAX_WARMUP_MS = 15_000L;
    private static final long MIN_DISPLAY_MS = 1_500L;

    private final long startTimeMs;

    public VoxelRayWarmupScreen() {
        super(Component.literal("Building Voxel Shadows..."));
        this.startTimeMs = System.currentTimeMillis();
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return true;
    }

    @Override
    protected void init() {
        int centerX = this.width / 2;
        int centerY = this.height / 2;
        addRenderableWidget(Button.builder(Component.literal("Skip"), btn -> finishWarmup())
                .bounds(centerX - 50, centerY + 42, 100, 20)
                .build());
    }

    private void finishWarmup() {
        VoxelRayRenderer.markWarmupDone();
        if (this.minecraft != null) {
            this.minecraft.setScreen(null);
        }
    }

    @Override
    public void tick() {
        long elapsed = System.currentTimeMillis() - startTimeMs;
        float progress = VoxelRayRenderer.getWarmupProgress();
        if (elapsed >= MAX_WARMUP_MS || (elapsed >= MIN_DISPLAY_MS && progress >= 0.995f)) {
            finishWarmup();
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        long elapsed = System.currentTimeMillis() - startTimeMs;
        long remainSec = Math.max(0L, (MAX_WARMUP_MS - elapsed + 999L) / 1000L);
        float treeProgress = VoxelRayRenderer.getWarmupProgress();
        float timeProgress = Math.min(1.0f, (float) elapsed / (float) MAX_WARMUP_MS);
        float barProgress = Math.max(treeProgress, timeProgress * 0.25f);

        int centerX = this.width / 2;
        int centerY = this.height / 2;
        int boxW = 280;
        int boxH = 114;
        int x1 = centerX - boxW / 2;
        int y1 = centerY - boxH / 2 - 10;

        graphics.fill(0, 0, this.width, this.height, 0xCC06090F);
        graphics.fill(x1, y1, x1 + boxW, y1 + boxH, 0xEE0D1117);
        graphics.fill(x1, y1, x1 + boxW, y1 + 1, 0xAA38BDF8);
        graphics.fill(x1, y1 + boxH - 1, x1 + boxW, y1 + boxH, 0x6638BDF8);
        graphics.fill(x1, y1, x1 + 1, y1 + boxH, 0x4438BDF8);
        graphics.fill(x1 + boxW - 1, y1, x1 + boxW, y1 + boxH, 0x4438BDF8);

        graphics.drawCenteredString(this.font, "\u00A7b\u00A7lLossless Shaders \u00A77v1.7", centerX, y1 + 12, 0xFFFFFF);
        graphics.drawCenteredString(this.font, "Building 64-Tree Voxel Cache (" + Math.round(treeProgress * 100.0f) + "%)",
                centerX, y1 + 30, 0xD8E6F2);

        int barX1 = x1 + 24;
        int barX2 = x1 + boxW - 24;
        int barY1 = y1 + 48;
        int barY2 = barY1 + 10;
        graphics.fill(barX1, barY1, barX2, barY2, 0xFF1F2937);
        int fillW = Math.round((barX2 - barX1) * Math.max(0.0f, Math.min(1.0f, barProgress)));
        graphics.fill(barX1, barY1, barX1 + fillW, barY2, 0xFF38BDF8);

        graphics.drawCenteredString(this.font, "Starting in " + remainSec + "s (auto-continues when ready)",
                centerX, y1 + 66, 0x94A3B8);

        super.render(graphics, mouseX, mouseY, partialTick);
    }
}
