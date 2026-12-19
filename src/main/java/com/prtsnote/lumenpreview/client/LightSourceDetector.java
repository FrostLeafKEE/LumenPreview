package com.prtsnote.lumenpreview.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.StandingAndWallBlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.shapes.CollisionContext;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Separates:
 * 1. Resolving the ACTUAL placement BlockState (including StandingAndWallBlockItem wall variants
 *    like wall torches, and context-sensitive blocks like powered redstone lamps).
 * 2. Checking placement validity (canPlace, replaceability, survival support, static/player collision).
 * 3. Reading actual emission of the resolved placement state without falling back to default
 *    when the valid placement state emits 0 (e.g. a campfire placed underwater).
 */
public final class LightSourceDetector {
    private static Map<StandingAndWallBlockItem, Block> wallBlockCache;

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
            int defaultRgb = LightPalette.resolveColor(level, samplePos, defaultState, stack,
                    LumenConfig.get().dynamicColorTemperature);

            if (blockHit != null && previewPos != null) {
                BlockPlaceContext ctx = new BlockPlaceContext(player, hand, stack, blockHit);
                BlockState targetCurrent = level.getBlockState(previewPos);
                if (ctx.canPlace() && targetCurrent.canBeReplaced(ctx)) {
                    PlacementResolution res = resolvePlacement(blockItem, block, level, player, previewPos, ctx);
                    if (res.state != null) {
                        int actualEmission = Math.min(15, Math.max(0, res.state.getLightEmission(level, previewPos)));
                        if (actualEmission > 0) {
                            int rgb = LightPalette.resolveColor(level, previewPos, res.state, stack,
                                    LumenConfig.get().dynamicColorTemperature);
                            return new LightSourceInfo(previewPos, actualEmission, rgb, stack, true, false);
                        }
                        // Valid placement that emits 0 light (e.g. underwater campfire or unpowered redstone lamp).
                        if (defaultEmission > 0) {
                            return new LightSourceInfo(previewPos, 0, defaultRgb, stack, false, false);
                        }
                        return null;
                    }
                    if (defaultEmission > 0) {
                        return new LightSourceInfo(previewPos, 0, defaultRgb, stack, false, res.unconfirmed);
                    }
                    return null;
                }
            }

            if (defaultEmission > 0) {
                return new LightSourceInfo(previewPos, 0, defaultRgb, stack, false, false);
            }
            return null;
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

    private record PlacementResolution(BlockState state, boolean unconfirmed) {
    }

    private static PlacementResolution resolvePlacement(BlockItem blockItem, Block block, ClientLevel level,
                                                      LocalPlayer player, BlockPos previewPos,
                                                      BlockPlaceContext ctx) {
        CollisionContext collisionCtx = CollisionContext.of(player);

        if (blockItem instanceof StandingAndWallBlockItem standingAndWall) {
            Block wallBlock = findWallBlock(standingAndWall);
            for (Direction dir : ctx.getNearestLookingDirections()) {
                if (dir == Direction.UP) {
                    continue;
                }
                Block candidateBlock = (dir == Direction.DOWN) ? block : wallBlock;
                if (candidateBlock == null) {
                    continue;
                }
                BlockState candidateState;
                try {
                    candidateState = candidateBlock.getStateForPlacement(ctx);
                } catch (Exception ignored) {
                    return new PlacementResolution(null, true);
                }
                if (candidateState != null
                        && candidateState.canSurvive(level, previewPos)
                        && level.isUnobstructed(candidateState, previewPos, collisionCtx)) {
                    return new PlacementResolution(candidateState, false);
                }
            }
            return new PlacementResolution(null, false);
        }

        BlockState placement;
        try {
            placement = block.getStateForPlacement(ctx);
        } catch (Exception ignored) {
            return new PlacementResolution(null, true);
        }
        if (placement == null) {
            return new PlacementResolution(null, false);
        }
        if (!placement.canSurvive(level, previewPos) || !level.isUnobstructed(placement, previewPos, collisionCtx)) {
            return new PlacementResolution(null, false);
        }
        return new PlacementResolution(placement, false);
    }

    private static Block findWallBlock(StandingAndWallBlockItem item) {
        if (wallBlockCache == null) {
            Map<StandingAndWallBlockItem, Block> map = new IdentityHashMap<>();
            for (Block b : BuiltInRegistries.BLOCK) {
                if (b.asItem() instanceof StandingAndWallBlockItem saw && b != saw.getBlock()) {
                    map.putIfAbsent(saw, b);
                }
            }
            wallBlockCache = map;
        }
        return wallBlockCache.get(item);
    }
}
