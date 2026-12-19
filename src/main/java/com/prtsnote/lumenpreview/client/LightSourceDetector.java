package com.prtsnote.lumenpreview.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.shapes.CollisionContext;

/**
 * Separates:
 * 1. Whether the player holds a light-capable item (keeps AUTO danger scan active).
 * 2. Whether the crosshair target allows placing it (support, replaceability, collisions).
 * 3. Actual light emission of the resolved placement state (NO fallback to default state
 *    when the valid placement state emits 0, e.g. a waterlogged/extinguished campfire).
 */
public final class LightSourceDetector {
    private LightSourceDetector() {
    }

    public static LightSourceInfo detect(Minecraft mc) {
        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;
        if (player == null || level == null) {
            return null;
        }

        BlockHitResult blockHit = getBlockHit(mc);
        LightSourceInfo main = inspectHand(level, player, InteractionHand.MAIN_HAND, blockHit);
        if (main != null) {
            return main;
        }
        return inspectHand(level, player, InteractionHand.OFF_HAND, blockHit);
    }

    public static BlockHitResult getBlockHit(Minecraft mc) {
        HitResult hit = mc.hitResult;
        if (hit instanceof BlockHitResult blockHit && hit.getType() == HitResult.Type.BLOCK) {
            return blockHit;
        }
        return null;
    }

    public static BlockPos resolvePreviewPos(ClientLevel level, LocalPlayer player, InteractionHand hand,
                                             ItemStack stack, BlockHitResult hit) {
        if (hit == null) {
            return null;
        }
        BlockPos hitPos = hit.getBlockPos();
        Direction face = hit.getDirection();
        BlockState hitState = level.getBlockState(hitPos);

        BlockPlaceContext ctx = new BlockPlaceContext(player, hand, stack, hit);
        boolean replaceable = hitState.canBeReplaced(ctx);
        BlockPos target = replaceable ? hitPos.immutable() : hitPos.relative(face).immutable();
        if (level.isOutsideBuildHeight(target)) {
            return null;
        }
        return target;
    }

    private static LightSourceInfo inspectHand(ClientLevel level, LocalPlayer player, InteractionHand hand,
                                               BlockHitResult blockHit) {
        ItemStack stack = player.getItemInHand(hand);
        if (stack.isEmpty()) {
            return null;
        }

        Item item = stack.getItem();
        BlockPos previewPos = resolvePreviewPos(level, player, hand, stack, blockHit);
        BlockPos samplePos = previewPos != null ? previewPos : player.blockPosition();

        if (item instanceof BlockItem blockItem) {
            Block block = blockItem.getBlock();
            BlockState defaultState = block.defaultBlockState();
            int defaultEmission = Math.max(defaultState.getLightEmission(level, samplePos), defaultState.getLightEmission());
            if (defaultEmission <= 0) {
                return null;
            }

            int defaultRgb = LightPalette.resolveColor(level, samplePos, defaultState, stack,
                    LumenConfig.get().dynamicColorTemperature);

            if (blockHit == null || previewPos == null) {
                return new LightSourceInfo(null, 0, defaultRgb, stack, false, false);
            }

            BlockPlaceContext ctx = new BlockPlaceContext(player, hand, stack, blockHit);
            if (!ctx.canPlace()) {
                return new LightSourceInfo(previewPos, 0, defaultRgb, stack, false, false);
            }

            BlockState placement;
            boolean unconfirmed = false;
            try {
                placement = block.getStateForPlacement(ctx);
            } catch (Exception ignored) {
                // Some modded blocks assume server-side state during getStateForPlacement.
                placement = null;
                unconfirmed = true;
            }

            if (placement == null) {
                // Placement is invalid (e.g. torch under an unsupported ceiling) or unconfirmable.
                return new LightSourceInfo(previewPos, 0, defaultRgb, stack, false, unconfirmed);
            }

            BlockState targetCurrent = level.getBlockState(previewPos);
            boolean canReplaceTarget = targetCurrent.canBeReplaced(ctx);
            boolean canSurvive = placement.canSurvive(level, previewPos);
            boolean unobstructed = level.isUnobstructed(placement, previewPos, CollisionContext.of(player));
            if (!canReplaceTarget || !canSurvive || !unobstructed) {
                return new LightSourceInfo(previewPos, 0, defaultRgb, stack, false, false);
            }

            // Use the ACTUAL emission of the resolved placement state (do NOT fall back to default
            // when a valid state emits 0, e.g. a campfire placed underwater).
            int actualEmission = Math.min(15, Math.max(0, placement.getLightEmission(level, previewPos)));
            int rgb = LightPalette.resolveColor(level, previewPos, placement, stack,
                    LumenConfig.get().dynamicColorTemperature);
            return new LightSourceInfo(previewPos, actualEmission, rgb, stack, true, false);
        }

        if (item instanceof BucketItem bucket && bucket.getFluid() == Fluids.LAVA) {
            BlockState lavaState = Blocks.LAVA.defaultBlockState();
            int rgb = LightPalette.resolveColor(level, samplePos, lavaState, stack,
                    LumenConfig.get().dynamicColorTemperature);
            if (previewPos == null) {
                return new LightSourceInfo(null, 0, rgb, stack, false, false);
            }
            BlockState targetCurrent = level.getBlockState(previewPos);
            boolean canPlaceLava = targetCurrent.isAir() || targetCurrent.canBeReplaced(Fluids.LAVA);
            return new LightSourceInfo(previewPos, canPlaceLava ? 15 : 0, rgb, stack, canPlaceLava, false);
        }

        return null;
    }
}
