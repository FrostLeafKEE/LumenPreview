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
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Coordinates light source detection, ghost lamps, decoupled BFS propagation caching,
 * static mob-volume collision checks, and smooth surface cache rebuilding.
 */
public final class LightPreviewCalculator {
    private static final Direction[] DIRECTIONS = Direction.values();
    /** Overworld clear-sky daylight reliably suppresses regular monsters when sky light >= 8 (uniform 0..7 check). */
    private static final int CLEAR_SKY_SUPPRESSION_LEVEL = 8;

    private final LightPropagationEngine engine = new LightPropagationEngine();
    private final SurfaceCache surfaceCache = new SurfaceCache();
    private final GhostLampManager ghostLamps = new GhostLampManager();
    private final LevelLightView worldView = new LevelLightView();

    private final BlockPos.MutableBlockPos cursorPos = new BlockPos.MutableBlockPos();
    private final BlockPos.MutableBlockPos abovePos = new BlockPos.MutableBlockPos();
    private final BlockPos.MutableBlockPos collPos = new BlockPos.MutableBlockPos();

    // Cached invalidation key
    private LumenConfig.PreviewMode lastMode;
    private BlockPos lastCenterPos;
    private BlockPos lastPreviewPos;
    private int lastEmission = -1;
    private int lastRgb = -1;
    private boolean lastValidPlacement = false;
    private int lastRadius = -1;
    private int lastVerticalScan = -1;
    private int lastThreshold = -1;
    private int lastGhostVersion = -1;
    private int lastConfigVersion = -1;
    private String lastDimensionId;
    private boolean dirty = true;
    private boolean ghostCacheDirty = true;
    private int ticksSinceRefresh = 0;
    private int ghostTicksSinceRefresh = 0;
    private long snapshotGeneration = 0;

    // Independent ghost cache anchor (avoids recomputing all ghost lamps when moving crosshair a few blocks)
    private int lastGhostCacheRadius = -1;
    private int lastGhostCacheVersion = -1;
    private String lastGhostCacheDim;
    private boolean hasGhostAnchor = false;

    // Output snapshot for renderer & HUD
    private boolean active = false;
    private LightSourceInfo activeSource;
    private BlockPos centerPos;
    private int evaluatedSurfaceCount = 0;
    private boolean incompleteScan = false;
    private int realSafeCount = 0;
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

    public long getSnapshotGeneration() {
        return snapshotGeneration;
    }

    public int getEvaluatedSurfaceCount() {
        return evaluatedSurfaceCount;
    }

    public boolean isIncompleteScan() {
        return incompleteScan;
    }

    public int getRealSafeCount() {
        return realSafeCount;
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
        return activeSource != null && activeSource.canPreviewGain() && rescuedByPreviewCount == 0;
    }

    public void markDirty() {
        dirty = true;
        ghostCacheDirty = true;
    }

    public void resetWorld() {
        worldView.level = null;
        surfaceCache.reset();
        ghostLamps.flushAndResetMemory();
        active = false;
        activeSource = null;
        centerPos = null;
        lastCenterPos = null;
        lastPreviewPos = null;
        lastEmission = -1;
        lastValidPlacement = false;
        lastDimensionId = null;
        hasGhostAnchor = false;
        lastGhostCacheDim = null;
        evaluatedSurfaceCount = 0;
        incompleteScan = false;
        realSafeCount = 0;
        rescuedByPreviewCount = 0;
        rescuedByGhostCount = 0;
        remainingUnsafeCaveCount = 0;
        remainingUnsafeNightCount = 0;
        dirty = true;
        ghostCacheDirty = true;
        ticksSinceRefresh = 0;
        ghostTicksSinceRefresh = 0;
    }

    public void onClientTick(Minecraft mc) {
        ClientLevel level = mc.level;
        LocalPlayer player = mc.player;
        if (level == null || player == null) {
            worldView.level = null;
            active = false;
            activeSource = null;
            surfaceCache.reset();
            return;
        }

        String noticeKey = ghostLamps.checkDimensionAndPersistence(level);
        if (noticeKey != null) {
            player.displayClientMessage(net.minecraft.network.chat.Component.translatable(noticeKey), false);
        }
        if (ghostLamps.prunePlacedLamps(level)) {
            dirty = true;
            ghostCacheDirty = true;
        }

        LumenConfig.PreviewMode mode = LumenConfig.get().mode;
        if (mode == LumenConfig.PreviewMode.OFF) {
            worldView.level = null;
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
            worldView.level = null;
            active = false;
            activeSource = null;
            lastMode = mode;
            return;
        }

        BlockPos previewPos = (detected != null && detected.canPreviewGain()) ? detected.previewPos() : null;
        int emission = (detected != null && detected.canPreviewGain()) ? detected.emission() : 0;
        int rgb = detected != null ? detected.rgb() : LightPalette.SAFE_GREEN;
        boolean validPlacement = detected != null && detected.validPlacement();
        BlockPos newCenter = previewPos != null ? previewPos : player.blockPosition();

        String dimId = level.dimension().location().toString();
        int radius = LumenConfig.getPreviewRadius();
        int verticalScan = LumenConfig.getVerticalScanRange();
        int threshold = LumenConfig.getSpawnThresholdForDimension(dimId);
        int ghostVer = ghostLamps.getVersion();
        int cfgVer = LumenConfig.getVersion();

        int refreshInterval = LumenConfig.getRefreshIntervalTicks();
        ticksSinceRefresh++;
        ghostTicksSinceRefresh++;
        boolean periodicRefresh = ticksSinceRefresh >= refreshInterval;
        boolean ghostPeriodicRefresh = ghostTicksSinceRefresh >= refreshInterval;

        boolean needsRecompute = dirty
                || periodicRefresh
                || ghostPeriodicRefresh
                || mode != lastMode
                || !samePos(newCenter, lastCenterPos)
                || !samePos(previewPos, lastPreviewPos)
                || emission != lastEmission
                || rgb != lastRgb
                || validPlacement != lastValidPlacement
                || radius != lastRadius
                || verticalScan != lastVerticalScan
                || threshold != lastThreshold
                || ghostVer != lastGhostVersion
                || cfgVer != lastConfigVersion
                || !dimId.equals(lastDimensionId);

        this.active = true;
        this.activeSource = detected;
        this.centerPos = newCenter;

        if (needsRecompute) {
            boolean terrainOrGhostTimerDirty = dirty || ghostPeriodicRefresh;
            recompute(level, newCenter, detected, radius, verticalScan, threshold, dimId, ghostVer, terrainOrGhostTimerDirty);
            lastMode = mode;
            lastCenterPos = newCenter.immutable();
            lastPreviewPos = previewPos != null ? previewPos.immutable() : null;
            lastEmission = emission;
            lastRgb = rgb;
            lastValidPlacement = validPlacement;
            lastRadius = radius;
            lastVerticalScan = verticalScan;
            lastThreshold = threshold;
            lastGhostVersion = ghostVer;
            lastConfigVersion = cfgVer;
            lastDimensionId = dimId;
            dirty = false;
            ticksSinceRefresh = 0;
            snapshotGeneration++;
        }
    }

    private void recompute(ClientLevel level, BlockPos center, LightSourceInfo candidate,
                           int radius, int verticalScan, int threshold, String dimId, int ghostVer, boolean ghostTerrainDirty) {
        worldView.level = level;
        try {
            int cx = center.getX();
            int cy = center.getY();
            int cz = center.getZ();

            // Ghost sample radius must cover BOTH horizontal radius AND verticalScanRange + 1 (sample above ground)
            // plus the 4-block anchor reuse margin so vertical blocks at e.g. ±12 are never truncated when radius=4.
            int margin = 4;
            int ghostTargetRadius = Math.max(radius, verticalScan + 1) + margin;
            boolean ghostOutOfBounds = !hasGhostAnchor
                    || Math.abs(cx - engine.getGhostOriginX()) > margin
                    || Math.abs(cy - engine.getGhostOriginY()) > margin
                    || Math.abs(cz - engine.getGhostOriginZ()) > margin;

            boolean needGhostRecompute = ghostCacheDirty
                    || ghostTerrainDirty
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
                ghostCacheDirty = false;
                ghostTicksSinceRefresh = 0;
            }

            if (candidate != null && candidate.canPreviewGain()) {
                BlockPos pp = candidate.previewPos();
                engine.propagateCandidate(worldView, pp.getX(), pp.getY(), pp.getZ(), candidate.emission());
            } else {
                engine.clearCandidate();
            }

            buildSurfaceCache(level, cx, cy, cz, radius, threshold, candidate);
        } finally {
            // Never retain a stale ClientLevel reference after calculation completes.
            worldView.level = null;
        }
    }

    private void buildSurfaceCache(ClientLevel level, int cx, int cy, int cz, int radius, int threshold,
                                   LightSourceInfo candidate) {
        surfaceCache.reset();
        evaluatedSurfaceCount = 0;
        incompleteScan = false;
        realSafeCount = 0;
        rescuedByPreviewCount = 0;
        rescuedByGhostCount = 0;
        remainingUnsafeCaveCount = 0;
        remainingUnsafeNightCount = 0;

        LumenConfig.Data cfg = LumenConfig.get();
        float baseOpacity = LumenConfig.getOpacity();
        boolean distinguishDaySafe = cfg.distinguishDaySafe;
        int candidateRgb = candidate != null ? candidate.rgb() : LightPalette.SAFE_GREEN;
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
                    incompleteScan = true;
                    continue;
                }

                // Edge fade is STRICTLY visual — never skips cells from statistical counts.
                float horizDist = (float) Math.sqrt(distSq);
                float edgeFade = horizDist <= fadeStart ? 1f : smoothStep(1f - (horizDist - fadeStart) / fadeSpan);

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

                    // Check static block collision for standard zombie volume (ignores player entity standing nearby).
                    if (!hasStaticMobHeadroom(level, wx, wz, topY)) {
                        continue;
                    }

                    evaluatedSurfaceCount++;

                    int realBlockLight = level.getBrightness(LightLayer.BLOCK, abovePos);
                    int ghostLight = engine.getGhostLight(wx, wy + 1, wz);
                    int candLight = engine.getCandidateLight(wx, wy + 1, wz);

                    int beforeLight = Math.max(realBlockLight, ghostLight);
                    int afterLight = Math.max(beforeLight, candLight);

                    byte cellState;
                    int rgb;
                    float alpha;

                    if (realBlockLight > threshold) {
                        realSafeCount++;
                        continue;
                    } else if (beforeLight > threshold) {
                        rescuedByGhostCount++;
                        cellState = SurfaceCache.STATE_RESCUED_BY_GHOST;
                        float ghostStrength = Math.max(0f, Math.min(1f, (ghostLight - threshold) / 14f));
                        float eased = (float) Math.sqrt(ghostStrength);
                        rgb = LightPalette.blend(LightPalette.GHOST_RESCUED, 0xA8F2FF, eased * 0.14f);
                        alpha = baseOpacity * (0.46f + 0.40f * eased) * edgeFade;
                    } else if (afterLight > threshold) {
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
                        int skyLight = level.getBrightness(LightLayer.SKY, abovePos);
                        boolean clearSkySuppressed = distinguishDaySafe && skyLight >= CLEAR_SKY_SUPPRESSION_LEVEL;
                        if (clearSkySuppressed) {
                            remainingUnsafeNightCount++;
                            cellState = SurfaceCache.STATE_UNSAFE_NIGHT;
                            rgb = LightPalette.UNSAFE_NIGHT_ONLY;
                            alpha = baseOpacity * 0.78f * edgeFade;
                        } else {
                            remainingUnsafeCaveCount++;
                            cellState = SurfaceCache.STATE_UNSAFE_CAVE;
                            rgb = LightPalette.UNSAFE_CAVE;
                            alpha = baseOpacity * 0.88f * edgeFade;
                        }
                    }

                    // Gentle vertical fade near the top/bottom of scan volume (strictly visual).
                    float dyNorm = Math.abs(wy - cy) / (float) Math.max(1, verticalScan);
                    if (dyNorm > 0.7f) {
                        alpha *= smoothStep(1f - (dyNorm - 0.7f) / 0.3f);
                    }

                    // Always store unsafe cells in SurfaceCache so contour borders remain accurate
                    // even when showUnsafeArea is disabled (HeatmapRenderer skips drawing them).
                    if (alpha > 0.015f || cellState == SurfaceCache.STATE_UNSAFE_CAVE || cellState == SurfaceCache.STATE_UNSAFE_NIGHT) {
                        surfaceCache.addCell(wx, wy, wz, topY, cellState, rgb, alpha);
                    }
                }
            }
        }

        surfaceCache.finalizeSmoothFields(cfg.contourOutline);
    }

    /**
     * Checks strictly against static block collision shapes for a zombie's bounding box
     * so 1-block-tall crawlspaces are excluded without letting the player's own hitbox interfere.
     */
    private boolean hasStaticMobHeadroom(ClientLevel level, int wx, int wz, double topY) {
        AABB mobBox = EntityType.ZOMBIE.getDimensions().makeBoundingBox(wx + 0.5, topY + 1.0e-3, wz + 0.5);
        int minBx = (int) Math.floor(mobBox.minX);
        int maxBx = (int) Math.floor(mobBox.maxX);
        int minBy = (int) Math.floor(mobBox.minY);
        int maxBy = (int) Math.floor(mobBox.maxY);
        int minBz = (int) Math.floor(mobBox.minZ);
        int maxBz = (int) Math.floor(mobBox.maxZ);

        for (int bx = minBx; bx <= maxBx; bx++) {
            for (int by = minBy; by <= maxBy; by++) {
                for (int bz = minBz; bz <= maxBz; bz++) {
                    collPos.set(bx, by, bz);
                    BlockState bs = level.getBlockState(collPos);
                    if (bs.isAir()) {
                        continue;
                    }
                    VoxelShape shape = bs.getCollisionShape(level, collPos);
                    if (shape.isEmpty()) {
                        continue;
                    }
                    if (Shapes.joinIsNotEmpty(shape.move(bx, by, bz), Shapes.create(mobBox), net.minecraft.world.phys.shapes.BooleanOp.AND)) {
                        return false;
                    }
                }
            }
        }
        return true;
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
