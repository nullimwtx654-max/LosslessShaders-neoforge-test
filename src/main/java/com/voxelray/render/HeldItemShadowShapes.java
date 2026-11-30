package com.voxelray.render;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.FishingRodItem;
import net.minecraft.world.item.HoeItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.PickaxeItem;
import net.minecraft.world.item.ShieldItem;
import net.minecraft.world.item.ShovelItem;
import net.minecraft.world.item.SpyglassItem;
import net.minecraft.world.item.SwordItem;
import net.minecraft.world.item.TridentItem;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.WallBlock;

/**
 * Generates accurate, item-type-specific 3D oriented shadow collision boxes for every category
 * of held item (swords, pickaxes, axes, shovels, hoes, bows, crossbows, tridents, shields,
 * spyglasses, torches/rods, full blocks, partial blocks, and small flat items).
 */
public final class HeldItemShadowShapes {
    private HeldItemShadowShapes() {
    }

    public static int appendHeldItem(
            LivingEntity entity, ItemStack stack, boolean isMainHand,
            float baseX, float baseY, float baseZ,
            float rx, float rz, float fx, float fz,
            float bc, float bs,
            float[] centers, float[] halfs, float[] rots, int count) {
        if (stack.isEmpty() || count >= VoxelRayShaderProgram.MAX_MODEL_PARTS) {
            return count;
        }
        Item item = stack.getItem();
        String path = BuiltInRegistries.ITEM.getKey(item).getPath();
        float side = isMainHand ? 1.0f : -1.0f;

        // Hand anchor slightly in front of the forearm
        float hx = baseX + rx * (0.375f * side) + fx * 0.24f;
        float hy = baseY;
        float hz = baseZ + rz * (0.375f * side) + fz * 0.24f;

        // 1. Swords: long blade + perpendicular crossguard
        if (item instanceof SwordItem) {
            count = put(centers, halfs, rots, count,
                    hx + fx * 0.34f, hy + 0.16f, hz + fz * 0.34f,
                    0.045f, 0.08f, 0.38f, bc, bs);
            count = put(centers, halfs, rots, count,
                    hx + fx * 0.10f, hy + 0.06f, hz + fz * 0.10f,
                    0.14f, 0.10f, 0.05f, bc, bs);
            return count;
        }

        // 2. Pickaxes: long handle + wide perpendicular curved head
        if (item instanceof PickaxeItem) {
            count = put(centers, halfs, rots, count,
                    hx + fx * 0.26f, hy + 0.14f, hz + fz * 0.26f,
                    0.045f, 0.05f, 0.30f, bc, bs);
            count = put(centers, halfs, rots, count,
                    hx + fx * 0.50f, hy + 0.24f, hz + fz * 0.50f,
                    0.06f, 0.28f, 0.09f, bc, bs);
            return count;
        }

        // 3. Axes: handle + broad forward-lowered blade
        if (item instanceof AxeItem) {
            count = put(centers, halfs, rots, count,
                    hx + fx * 0.24f, hy + 0.12f, hz + fz * 0.24f,
                    0.045f, 0.05f, 0.28f, bc, bs);
            count = put(centers, halfs, rots, count,
                    hx + fx * 0.44f, hy + 0.08f, hz + fz * 0.44f,
                    0.055f, 0.18f, 0.16f, bc, bs);
            return count;
        }

        // 4. Shovels: long handle + spade scoop at tip
        if (item instanceof ShovelItem) {
            count = put(centers, halfs, rots, count,
                    hx + fx * 0.24f, hy + 0.10f, hz + fz * 0.24f,
                    0.04f, 0.045f, 0.28f, bc, bs);
            count = put(centers, halfs, rots, count,
                    hx + fx * 0.52f, hy + 0.16f, hz + fz * 0.52f,
                    0.11f, 0.08f, 0.14f, bc, bs);
            return count;
        }

        // 5. Hoes: long handle + L-shaped hoe head
        if (item instanceof HoeItem) {
            count = put(centers, halfs, rots, count,
                    hx + fx * 0.24f, hy + 0.12f, hz + fz * 0.24f,
                    0.04f, 0.045f, 0.28f, bc, bs);
            count = put(centers, halfs, rots, count,
                    hx + fx * 0.46f, hy + 0.02f, hz + fz * 0.46f,
                    0.05f, 0.16f, 0.08f, bc, bs);
            return count;
        }

        // 6. Tridents: extra-long spear shaft + wide 3-prong head
        if (item instanceof TridentItem) {
            count = put(centers, halfs, rots, count,
                    hx + fx * 0.38f, hy + 0.18f, hz + fz * 0.38f,
                    0.045f, 0.05f, 0.54f, bc, bs);
            count = put(centers, halfs, rots, count,
                    hx + fx * 0.88f, hy + 0.24f, hz + fz * 0.88f,
                    0.16f, 0.06f, 0.15f, bc, bs);
            return count;
        }

        // 7. Bows: tall vertical curved bow frame
        if (item instanceof BowItem) {
            return put(centers, halfs, rots, count,
                    hx + fx * 0.22f, hy + 0.08f, hz + fz * 0.22f,
                    0.05f, 0.38f, 0.16f, bc, bs);
        }

        // 8. Crossbows: forward stock + wide horizontal bow arms
        if (item instanceof CrossbowItem) {
            count = put(centers, halfs, rots, count,
                    hx + fx * 0.24f, hy + 0.06f, hz + fz * 0.24f,
                    0.06f, 0.06f, 0.28f, bc, bs);
            count = put(centers, halfs, rots, count,
                    hx + fx * 0.38f, hy + 0.06f, hz + fz * 0.38f,
                    0.32f, 0.05f, 0.08f, bc, bs);
            return count;
        }

        // 9. Shields: tall broad rectangular plate on outer forearm
        if (item instanceof ShieldItem) {
            return put(centers, halfs, rots, count,
                    baseX + rx * (0.48f * side) + fx * 0.18f, hy + 0.02f, baseZ + rz * (0.48f * side) + fz * 0.18f,
                    0.24f, 0.44f, 0.07f, bc, bs);
        }

        // 10. Spyglasses: narrow telescope tube (raised when looking through)
        if (item instanceof SpyglassItem || path.contains("spyglass")) {
            float lift = entity.isUsingItem() ? 0.48f : 0.08f;
            return put(centers, halfs, rots, count,
                    hx + fx * 0.22f, hy + lift, hz + fz * 0.22f,
                    0.055f, 0.055f, 0.24f, bc, bs);
        }

        // 11. Fishing rods / sticks / torches / blaze rods / end rods
        if (item instanceof FishingRodItem || path.contains("torch") || path.contains("rod") || path.contains("stick") || path.contains("candle")) {
            return put(centers, halfs, rots, count,
                    hx + fx * 0.16f, hy + 0.22f, hz + fz * 0.16f,
                    0.045f, 0.26f, 0.055f, bc, bs);
        }

        // 12. Lanterns / buckets / potions
        if (path.contains("lantern") || path.contains("bucket") || path.contains("potion") || path.contains("bottle")) {
            return put(centers, halfs, rots, count,
                    hx + fx * 0.14f, hy - 0.02f, hz + fz * 0.14f,
                    0.11f, 0.15f, 0.11f, bc, bs);
        }

        // 13. Blocks: differentiate slabs, fences/walls, doors, and full cubes
        if (item instanceof BlockItem bi) {
            Block b = bi.getBlock();
            if (b instanceof SlabBlock) {
                return put(centers, halfs, rots, count,
                        hx + fx * 0.16f, hy + 0.02f, hz + fz * 0.16f,
                        0.17f, 0.09f, 0.17f, bc, bs);
            }
            if (b instanceof FenceBlock || b instanceof WallBlock) {
                return put(centers, halfs, rots, count,
                        hx + fx * 0.14f, hy + 0.08f, hz + fz * 0.14f,
                        0.08f, 0.19f, 0.14f, bc, bs);
            }
            if (b instanceof DoorBlock || path.contains("pane") || path.contains("bars") || path.contains("trapdoor")) {
                return put(centers, halfs, rots, count,
                        hx + fx * 0.14f, hy + 0.06f, hz + fz * 0.14f,
                        0.04f, 0.20f, 0.16f, bc, bs);
            }
            // Standard full block cube
            return put(centers, halfs, rots, count,
                    hx + fx * 0.16f, hy + 0.05f, hz + fz * 0.16f,
                    0.17f, 0.17f, 0.17f, bc, bs);
        }

        // 14. Maps / books
        if (path.contains("map") || path.contains("book")) {
            return put(centers, halfs, rots, count,
                    hx + fx * 0.18f, hy + 0.06f, hz + fz * 0.18f,
                    0.18f, 0.18f, 0.04f, bc, bs);
        }

        // 15. Default compact handheld item (food, ingot, pearl, totem, compass, etc.)
        return put(centers, halfs, rots, count,
                hx + fx * 0.14f, hy + 0.04f, hz + fz * 0.14f,
                0.05f, 0.13f, 0.13f, bc, bs);
    }

    private static int put(float[] centers, float[] halfs, float[] rots, int idx,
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
}
