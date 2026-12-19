package com.prtsnote.lumenpreview.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Coordinates light source detection, ghost lamps, BFS propagation caching,
 * and smooth surface cache rebuilding.
 */
public final class LightPreviewCalculator {
    private static final Direction[] DIRECTIONS = Direction.values();

    private final LightPropagationEngine engine = new LightPropagationEngine();
    private final SurfaceCache surfaceCache = new SurfaceCache();
    private final GhostLampManager ghostLamps = new GhostLampManager();
    private final LevelLightView worldView = new LevelLightView();

    private final BlockPos.MutableBlockPos cursorPos = new BlockPos.MutableBlockPos();
    private final BlockPos.MutableBlockPos abovePos = new BlockPos.MutableBlockPos();

    // Cached invalidation key
    private LumenConfig.PreviewMode lastMode;
    private BlockPos lastCenterPos;
    private BlockPos lastPreviewPos;
    private int lastEmission = -1;
    private int lastRgb = -1;
    private int lastRadius = -1;
    private int lastThreshold = -1;
    private int lastGhostVersion = -1;
    private int lastConfigVersion = -1;
    private String lastDimensionId;
    private boolean dirty = true;
    private boolean ghostCacheDirty = true;
    private int ticksSinceRefresh = 0;

    // Independent ghost cache anchor (avoids recomputing all ghost lamps when moving crosshair a few blocks)
    private int lastGhostCacheRadius = -1;
    private int lastGhostCacheVersion = -1;
    private String lastGhostCacheDim;
    private boolean hasGhostAnchor = false;

    // Output snapshot for renderer & HUD
    private boolean active = false;
    private LightSourceInfo activeSource;
    private BlockPos centerPos;
    private int rescuedByPreviewCount = 0;
    private int rescuedByGhostCount = 0;
    private int remainingUnsafeCaveCount = 0;
    private int remainingUnsafeNightCount = 0;

    public GhostLampManager getGhostLamps() {
        return ghostLamps;
    }

    public SurfaceCache getSurfaceCache() {
        return surfaceCache;
    }

    public boolean isActive() {
        return active;
    }

    public LightSourceInfo getActiveSource() {
        return activeSource;
    }

    public BlockPos getCenterPos() {
        return centerPos;
    }

    public int getRescuedByPreviewCount() {
        return rescuedByPreviewCount;
    }

    public int getRescuedByGhostCount() {
        return rescuedByGhostCount;
    }

    public int getRemainingUnsafeCount() {
        return remainingUnsafeCaveCount + remainingUnsafeNightCount;
    }

    public int getRemainingUnsafeCaveCount() {
        return remainingUnsafeCaveCount;
    }

    public int getRemainingUnsafeNightCount() {
        return remainingUnsafeNightCount;
    }

    public boolean isZeroGain() {
        return activeSource != null && activeSource.previewPos() != null && rescuedByPreviewCount == 0;
    }

    public void markDirty() {
        dirty = true;
        ghostCacheDirty = true;
    }

    public void resetWorld() {
        surfaceCache.reset();
        ghostLamps.flushAndResetMemory();
        active = false;
        activeSource = null;
        centerPos = null;
        lastCenterPos = null;
        lastPreviewPos = null;
        lastEmission = -1;
        lastDimensionId = null;
        hasGhostAnchor = false;
        lastGhostCacheDim = null;
        dirty = true;
        ghostCacheDirty = true;
    }

    public void onClientTick(Minecraft mc) {
        ClientLevel level = mc.level;
        LocalPlayer player = mc.player;
        if (level == null || player == null) {
            active = false;
            activeSource = null;
            surfaceCache.reset();
            return;
        }

        ghostLamps.checkDimension(level);
        if (ghostLamps.prunePlacedLamps(level)) {
            dirty = true;
        }

        LumenConfig.PreviewMode mode = LumenConfig.get().mode;
        if (mode == LumenConfig.PreviewMode.OFF) {
            active = false;
            activeSource = null;
            lastMode = mode;
            return;
        }

        LightSourceInfo detected = LightSourceDetector.detect(mc);
        boolean shouldShow = mode == LumenConfig.PreviewMode.ALWAYS_ON
                || detected != null
                || !ghostLamps.isEmpty();

        if (!shouldShow) {
            active = false;
            activeSource = null;
            lastMode = mode;
            return;
        }

        BlockPos previewPos = detected != null ? detected.previewPos() : null;
        int emission = detected != null ? detected.emission() : 0;
        int rgb = detected != null ? detected.rgb() : LightPalette.DEFAULT_WARM_GOLD;
        BlockPos newCenter = previewPos != null ? previewPos : player.blockPosition();

        String dimId = level.dimension().location().toString();
        int radius = LumenConfig.getPreviewRadius();
        int threshold = LumenConfig.getSpawnThresholdForDimension(dimId);
        int ghostVer = ghostLamps.getVersion();
        int cfgVer = LumenConfig.getVersion();

        ticksSinceRefresh++;
        boolean periodicRefresh = ticksSinceRefresh >= LumenConfig.getRefreshIntervalTicks();

        boolean needsRecompute = dirty
                || periodicRefresh
                || mode != lastMode
                || !samePos(newCenter, lastCenterPos)
                || !samePos(previewPos, lastPreviewPos)
                || emission != lastEmission
                || rgb != lastRgb
                || radius != lastRadius
                || threshold != lastThreshold
                || ghostVer != lastGhostVersion
                || cfgVer != lastConfigVersion
                || !dimId.equals(lastDimensionId);

        this.active = true;
        this.activeSource = detected;
        this.centerPos = newCenter;

        if (needsRecompute) {
            boolean terrainOrPeriodicDirty = dirty || periodicRefresh;
            recompute(level, newCenter, detected, radius, threshold, dimId, ghostVer, terrainOrPeriodicDirty);
            lastMode = mode;
            lastCenterPos = newCenter.immutable();
            lastPreviewPos = previewPos != null ? previewPos.immutable() : null;
            lastEmission = emission;
            lastRgb = rgb;
            lastRadius = radius;
            lastThreshold = threshold;
            lastGhostVersion = ghostVer;
            lastConfigVersion = cfgVer;
            lastDimensionId = dimId;
            dirty = false;
            ghostCacheDirty = false;
            ticksSinceRefresh = 0;
        }
    }

    private void recompute(ClientLevel level, BlockPos center, LightSourceInfo candidate,
                           int radius, int threshold, String dimId, int ghostVer, boolean terrainDirty) {
        worldView.level = level;
        int cx = center.getX();
        int cy = center.getY();
        int cz = center.getZ();

        // Only recompute ghost lamps when the anchor drifts beyond margin, radius/version/dimension changes,
        // or surrounding terrain was marked dirty. Moving the crosshair inside the margin reuses ghostLight.
        int ghostTargetRadius = Math.min(LightPropagationEngine.MAX_RADIUS, radius + 4);
        int margin = Math.max(0, ghostTargetRadius - radius);
        boolean ghostOutOfBounds = !hasGhostAnchor
                || Math.abs(cx - engine.getGhostOriginX()) > margin
                || Math.abs(cy - engine.getGhostOriginY()) > margin
                || Math.abs(cz - engine.getGhostOriginZ()) > margin;

        boolean needGhostRecompute = ghostCacheDirty
                || terrainDirty
                || ghostOutOfBounds
                || ghostTargetRadius != lastGhostCacheRadius
                || ghostVer != lastGhostCacheVersion
                || !dimId.equals(lastGhostCacheDim);

        if (needGhostRecompute) {
            if (ghostLamps.isEmpty()) {
                engine.clearGhost();
            } else {
                engine.configureGhost(cx, cy, cz, ghostTargetRadius);
                engine.propagateGhostSources(worldView, ghostLamps.getLightPoints());
            }
            hasGhostAnchor = true;
            lastGhostCacheRadius = ghostTargetRadius;
            lastGhostCacheVersion = ghostVer;
            lastGhostCacheDim = dimId;
        }

        if (candidate != null && candidate.previewPos() != null && candidate.emission() > 0) {
            BlockPos pp = candidate.previewPos();
            engine.configureCandidate(cx, cy, cz, radius);
            engine.propagateCandidate(worldView, pp.getX(), pp.getY(), pp.getZ(), candidate.emission());
        } else {
            engine.clearCandidate();
        }

        buildSurfaceCache(level, cx, cy, cz, radius, threshold, candidate);
    }

    private void buildSurfaceCache(ClientLevel level, int cx, int cy, int cz, int radius, int threshold,
                                   LightSourceInfo candidate) {
        surfaceCache.reset();
        rescuedByPreviewCount = 0;
        rescuedByGhostCount = 0;
        remainingUnsafeCaveCount = 0;
        remainingUnsafeNightCount = 0;

        LumenConfig.Data cfg = LumenConfig.get();
        float baseOpacity = LumenConfig.getOpacity();
        boolean showUnsafe = cfg.showUnsafeArea;
        boolean distinguishDaySafe = cfg.distinguishDaySafe;
        int candidateRgb = candidate != null ? candidate.rgb() : LightPalette.DEFAULT_WARM_GOLD;
        int safeFloorRgb = LightPalette.toSafeFloorColor(candidateRgb);
        int radiusSq = radius * radius;
        float fadeStart = radius * 0.60f;
        float fadeSpan = Math.max(1f, radius - fadeStart);

        int verticalScan = LumenConfig.getVerticalScanRange();
        int minY = Math.max(level.getMinBuildHeight(), cy - verticalScan);
        int maxY = Math.min(level.getMaxBuildHeight() - 2, cy + verticalScan);

        int lastChunkX = Integer.MIN_VALUE;
        int lastChunkZ = Integer.MIN_VALUE;
        boolean lastChunkLoaded = false;

        for (int dx = -radius; dx <= radius; dx++) {
            int wx = cx + dx;
            int chunkX = wx >> 4;
            for (int dz = -radius; dz <= radius; dz++) {
                int distSq = dx * dx + dz * dz;
                if (distSq > radiusSq) {
                    continue;
                }
                int wz = cz + dz;
                int chunkZ = wz >> 4;
                if (chunkX != lastChunkX || chunkZ != lastChunkZ) {
                    lastChunkX = chunkX;
                    lastChunkZ = chunkZ;
                    cursorPos.set(wx, cy, wz);
                    lastChunkLoaded = level.hasChunkAt(cursorPos);
                }
                if (!lastChunkLoaded) {
                    continue;
                }

                float horizDist = (float) Math.sqrt(distSq);
                float edgeFade = horizDist <= fadeStart ? 1f : smoothStep(1f - (horizDist - fadeStart) / fadeSpan);
                if (edgeFade <= 0.02f) {
                    continue;
                }

                for (int wy = minY; wy <= maxY; wy++) {
                    cursorPos.set(wx, wy, wz);
                    BlockState groundState = level.getBlockState(cursorPos);
                    if (groundState.isAir() || !groundState.isValidSpawn(level, cursorPos, EntityType.ZOMBIE)) {
                        continue;
                    }

                    abovePos.set(wx, wy + 1, wz);
                    BlockState aboveState = level.getBlockState(abovePos);
                    FluidState aboveFluid = aboveState.getFluidState();
                    if (!aboveFluid.isEmpty()) {
                        continue;
                    }
                    if (!NaturalSpawner.isValidEmptySpawnBlock(level, abovePos, aboveState, aboveFluid, EntityType.ZOMBIE)) {
                        continue;
                    }

                    VoxelShape groundShape = groundState.getShape(level, cursorPos);
                    if (groundShape.isEmpty()) {
                        continue;
                    }
                    double maxShapeY = groundShape.max(Direction.Axis.Y);
                    if (maxShapeY <= 0.05) {
                        continue;
                    }
                    float topY = (float) (wy + maxShapeY);

                    int realBlockLight = level.getBrightness(LightLayer.BLOCK, abovePos);
                    int ghostLight = engine.getGhostLight(wx, wy + 1, wz);
                    int candLight = engine.getCandidateLight(wx, wy + 1, wz);

                    int beforeLight = Math.max(realBlockLight, ghostLight);
                    int afterLight = Math.max(beforeLight, candLight);

                    byte cellState;
                    int rgb;
                    float alpha;

                    if (realBlockLight > threshold) {
                        // Already permanently safe from real blocks — skip rendering to keep the view crisp.
                        continue;
                    } else if (beforeLight > threshold) {
                        // Rescued by a pinned ghost lamp — rich translucent cyan-aqua glow.
                        rescuedByGhostCount++;
                        cellState = SurfaceCache.STATE_RESCUED_BY_GHOST;
                        float ghostStrength = Math.max(0f, Math.min(1f, (ghostLight - threshold) / 14f));
                        float eased = (float) Math.sqrt(ghostStrength);
                        rgb = LightPalette.blend(LightPalette.GHOST_RESCUED, 0xA8F2FF, eased * 0.14f);
                        alpha = baseOpacity * (0.46f + 0.40f * eased) * edgeFade;
                    } else if (afterLight > threshold) {
                        // Newly rescued by the active candidate lamp (default rich emerald green = safe!).
                        rescuedByPreviewCount++;
                        cellState = SurfaceCache.STATE_RESCUED_BY_PREVIEW;
                        int candEmission = Math.max(1, (candidate != null ? candidate.emission() : 14) - threshold);
                        float lightRatio = Math.max(0f, Math.min(1f, (candLight - threshold) / (float) candEmission));
                        float radialFactor = 1f;
                        if (candidate != null && candidate.previewPos() != null) {
                            BlockPos pp = candidate.previewPos();
                            float ddx = (wx + 0.5f) - (pp.getX() + 0.5f);
                            float ddy = (topY) - (pp.getY() + 0.3f);
                            float ddz = (wz + 0.5f) - (pp.getZ() + 0.5f);
                            float euclid = (float) Math.sqrt(ddx * ddx + ddy * ddy * 0.6f + ddz * ddz);
                            radialFactor = Math.max(0f, Math.min(1f, 1f - euclid / (candEmission + 1.2f)));
                        }
                        float glow = Math.max(0f, Math.min(1f, lightRatio * 0.55f + radialFactor * 0.45f));
                        float eased = glow * glow * (3f - 2f * glow);
                        rgb = LightPalette.blend(safeFloorRgb, 0xB8FFD6, eased * 0.12f);
                        alpha = baseOpacity * (0.48f + 0.44f * eased) * edgeFade;
                    } else {
                        // Still unsafe even after ghost + candidate lamps.
                        int skyLight = level.getBrightness(LightLayer.SKY, abovePos);
                        boolean nightOnly = distinguishDaySafe && skyLight > threshold;
                        if (nightOnly) {
                            remainingUnsafeNightCount++;
                        } else {
                            remainingUnsafeCaveCount++;
                        }
                        if (!showUnsafe) {
                            continue;
                        }
                        if (nightOnly) {
                            cellState = SurfaceCache.STATE_UNSAFE_NIGHT;
                            rgb = LightPalette.UNSAFE_NIGHT_ONLY;
                            // Rich deep amber-yellow readable even on sunlit gravel/grass.
                            alpha = baseOpacity * 0.78f * edgeFade;
                        } else {
                            cellState = SurfaceCache.STATE_UNSAFE_CAVE;
                            rgb = LightPalette.UNSAFE_CAVE;
                            // Unmistakable deep crimson-red on dark cave stone.
                            alpha = baseOpacity * 0.88f * edgeFade;
                        }
                    }

                    // Gentle vertical fade near the top/bottom of scan volume.
                    float dyNorm = Math.abs(wy - cy) / (float) Math.max(1, verticalScan);
                    if (dyNorm > 0.7f) {
                        alpha *= smoothStep(1f - (dyNorm - 0.7f) / 0.3f);
                    }

                    if (alpha > 0.015f) {
                        surfaceCache.addCell(wx, wy, wz, topY, cellState, rgb, alpha);
                    }
                }
            }
        }

        surfaceCache.finalizeSmoothFields(cfg.contourOutline);
    }

    private static boolean samePos(BlockPos a, BlockPos b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        return a.getX() == b.getX() && a.getY() == b.getY() && a.getZ() == b.getZ();
    }

    private static float smoothStep(float t) {
        float c = t < 0f ? 0f : (t > 1f ? 1f : t);
        return c * c * (3f - 2f * c);
    }

    private static final class LevelLightView implements LightPropagationEngine.WorldLightView {
        ClientLevel level;
        private final BlockPos.MutableBlockPos fromPos = new BlockPos.MutableBlockPos();
        private final BlockPos.MutableBlockPos toPos = new BlockPos.MutableBlockPos();

        @Override
        public int getAttenuationIfPassable(int fromX, int fromY, int fromZ, int dirIndex,
                                            int toX, int toY, int toZ) {
            toPos.set(toX, toY, toZ);
            if (!level.hasChunkAt(toPos)) {
                return -1;
            }
            BlockState toState = level.getBlockState(toPos);
            int lightBlock = toState.getLightBlock(level, toPos);
            if (lightBlock >= 15) {
                return -1;
            }

            boolean toOcc = toState.canOcclude() && toState.useShapeForLightOcclusion();
            fromPos.set(fromX, fromY, fromZ);
            if (!level.hasChunkAt(fromPos)) {
                return -1;
            }
            BlockState fromState = level.getBlockState(fromPos);
            boolean fromOcc = fromState.canOcclude() && fromState.useShapeForLightOcclusion();

            if (fromOcc || toOcc) {
                Direction dir = DIRECTIONS[dirIndex];
                VoxelShape fromShape = fromOcc ? fromState.getFaceOcclusionShape(level, fromPos, dir) : Shapes.empty();
                VoxelShape toShape = toOcc ? toState.getFaceOcclusionShape(level, toPos, dir.getOpposite()) : Shapes.empty();
                if (Shapes.faceShapeOccludes(fromShape, toShape)) {
                    return -1;
                }
            }
            return Math.max(1, lightBlock);
        }

        @Override
        public boolean isInBuildHeight(int y) {
            return y >= level.getMinBuildHeight() && y < level.getMaxBuildHeight();
        }
    }
}
