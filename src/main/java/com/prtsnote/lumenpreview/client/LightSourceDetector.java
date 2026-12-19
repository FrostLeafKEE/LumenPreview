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
            BlockState state = resolveState(blockItem, block, level, player, hand, stack, blockHit);
            int emission = state.getLightEmission(level, samplePos);
            if (emission <= 0) {
                emission = state.getLightEmission();
            }
            if (emission <= 0) {
                BlockState def = block.defaultBlockState();
                emission = def.getLightEmission(level, samplePos);
                if (emission <= 0) {
                    emission = def.getLightEmission();
                }
            }
            if (emission <= 0) {
                return null;
            }
            emission = Math.min(15, emission);
            int rgb = LightPalette.resolveColor(level, samplePos, state, stack,
                    LumenConfig.get().dynamicColorTemperature);
            return new LightSourceInfo(previewPos, emission, rgb, stack);
        }

        if (item instanceof BucketItem bucket && bucket.getFluid() == Fluids.LAVA) {
            BlockState lavaState = Blocks.LAVA.defaultBlockState();
            int rgb = LightPalette.resolveColor(level, samplePos, lavaState, stack,
                    LumenConfig.get().dynamicColorTemperature);
            return new LightSourceInfo(previewPos, 15, rgb, stack);
        }

        return null;
    }

    private static BlockState resolveState(BlockItem blockItem, Block block, ClientLevel level,
                                           LocalPlayer player, InteractionHand hand, ItemStack stack,
                                           BlockHitResult blockHit) {
        if (blockHit != null) {
            try {
                BlockPlaceContext ctx = new BlockPlaceContext(player, hand, stack, blockHit);
                BlockState placement = block.getStateForPlacement(ctx);
                if (placement != null) {
                    return placement;
                }
            } catch (Exception ignored) {
                // Some modded blocks assume server-side state during getStateForPlacement.
            }
        }
        return block.defaultBlockState();
    }
}
