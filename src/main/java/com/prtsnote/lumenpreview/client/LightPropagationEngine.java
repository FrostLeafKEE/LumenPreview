package com.prtsnote.lumenpreview.client;

import java.util.Arrays;
import java.util.List;

/**
 * Zero-allocation Dial-bucket (descending light 15..1) BFS propagator with decoupled propagation domains.
 *
 * - Candidate BFS is always centered on the candidate lamp itself with radius = max(1, emission - 1) <= 14.
 * - Ghost BFS runs ALL contributing ghost lamps together in a SINGLE multi-source Dial-bucket pass
 *   inside the tight unclipped propagation box [gMin - 14, gMax + 14], guaranteeing:
 *   1. Exact mathematical equivalence to independent per-lamp propagation (no clipping at box edges).
 *   2. Each cell is expanded at most ONCE even with water/leaves and 64 overlapping dense lamps.
 */
public final class LightPropagationEngine {
    public static final int MAX_RADIUS = 24;
    public static final int MAX_VERTICAL_SCAN = 12;
    private static final int MAX_LIGHT_REACH = 14;
    private static final int SCRATCH_SIDE = MAX_LIGHT_REACH * 2 + 1; // 29
    private static final int SCRATCH_VOLUME = SCRATCH_SIDE * SCRATCH_SIDE * SCRATCH_SIDE; // 24,389

    private static final int MAX_GHOST_SAMPLE_RADIUS = Math.max(MAX_RADIUS, MAX_VERTICAL_SCAN + 1) + 4; // 28
    private static final int MAX_GHOST_SAMPLE_SIDE = MAX_GHOST_SAMPLE_RADIUS * 2 + 1; // 57
    private static final int MAX_GHOST_SAMPLE_VOLUME = MAX_GHOST_SAMPLE_SIDE * MAX_GHOST_SAMPLE_SIDE * MAX_GHOST_SAMPLE_SIDE; // 185,193

    private static final int MAX_PROP_RADIUS = MAX_GHOST_SAMPLE_RADIUS + MAX_LIGHT_REACH; // 42
    private static final int MAX_PROP_SIDE = MAX_PROP_RADIUS * 2 + 1; // 85
    private static final int MAX_PROP_VOLUME = MAX_PROP_SIDE * MAX_PROP_SIDE * MAX_PROP_SIDE; // 614,125

    private static final int[] DIR_X = {0, 0, 0, 0, -1, 1};
    private static final int[] DIR_Y = {-1, 1, 0, 0, 0, 0};
    private static final int[] DIR_Z = {0, 0, -1, 1, 0, 0};

    public interface WorldLightView {
        /**
         * Returns -1 if light cannot pass from (fromX, fromY, fromZ) along dirIndex into (toX, toY, toZ),
         * otherwise returns the attenuation amount (>= 1, i.e. Math.max(1, targetLightBlock)).
         */
        int getAttenuationIfPassable(int fromX, int fromY, int fromZ, int dirIndex, int toX, int toY, int toZ);

        boolean isInBuildHeight(int y);
    }

    public static final class LightSourcePoint {
        public final int x;
        public final int y;
        public final int z;
        public final int emission;

        public LightSourcePoint(int x, int y, int z, int emission) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.emission = emission;
        }
    }

    // Ghost sample output cache
    private int ghostOriginX, ghostOriginY, ghostOriginZ, ghostRadius, ghostSide, ghostSideSq;
    private final byte[] ghostLight = new byte[MAX_GHOST_SAMPLE_VOLUME];
    private final int[] ghostStamp = new int[MAX_GHOST_SAMPLE_VOLUME];
    private int currentGhostStamp = 1;

    // Candidate grid always centered on the lamp itself with radius = max(1, emission - 1) <= 14
    private int candOriginX, candOriginY, candOriginZ, candRadius, candSide, candSideSq;
    private final byte[] candidateLight = new byte[SCRATCH_VOLUME];
    private final int[] candidateStamp = new int[SCRATCH_VOLUME];
    private int currentCandidateStamp = 1;

    // Multi-source Dial-bucket propagation workspace
    private final byte[] propLight = new byte[MAX_PROP_VOLUME];
    private final int[] propStamp = new int[MAX_PROP_VOLUME];
    private final int[] expandedStamp = new int[MAX_PROP_VOLUME];
    private int currentPropStamp = 1;

    private final int[] bucketHead = new int[16];
    private final int[] nodeCell = new int[MAX_PROP_VOLUME * 2];
    private final int[] nodeNext = new int[MAX_PROP_VOLUME * 2];

    public void configureGhost(int originX, int originY, int originZ, int sampleRadius) {
        this.ghostOriginX = originX;
        this.ghostOriginY = originY;
        this.ghostOriginZ = originZ;
        this.ghostRadius = Math.max(1, Math.min(MAX_GHOST_SAMPLE_RADIUS, sampleRadius));
        this.ghostSide = this.ghostRadius * 2 + 1;
        this.ghostSideSq = this.ghostSide * this.ghostSide;
    }

    /** Convenience helper: configures ghost sample cache to (origin, radius). */
    public void configure(int originX, int originY, int originZ, int radius) {
        configureGhost(originX, originY, originZ, radius);
    }

    public int getGhostOriginX() {
        return ghostOriginX;
    }

    public int getGhostOriginY() {
        return ghostOriginY;
    }

    public int getGhostOriginZ() {
        return ghostOriginZ;
    }

    public int getGhostRadius() {
        return ghostRadius;
    }

    public void clearGhost() {
        currentGhostStamp++;
        if (currentGhostStamp == Integer.MAX_VALUE) {
            Arrays.fill(ghostStamp, 0);
            currentGhostStamp = 1;
        }
    }

    public void clearCandidate() {
        currentCandidateStamp++;
        if (currentCandidateStamp == Integer.MAX_VALUE) {
            Arrays.fill(candidateStamp, 0);
            currentCandidateStamp = 1;
        }
    }

    private int nextPropStamp() {
        currentPropStamp++;
        if (currentPropStamp == Integer.MAX_VALUE) {
            Arrays.fill(propStamp, 0);
            Arrays.fill(expandedStamp, 0);
            currentPropStamp = 1;
        }
        return currentPropStamp;
    }

    /**
     * Propagates all potentially contributing ghost lamps together in a SINGLE unclipped
     * Dial-bucket BFS pass, then copies the intersection into ghostLight[].
     */
    public void propagateGhostSources(WorldLightView world, List<LightSourcePoint> sources) {
        clearGhost();
        if (sources == null || sources.isEmpty()) {
            return;
        }

        int gMinX = ghostOriginX - ghostRadius;
        int gMaxX = ghostOriginX + ghostRadius;
        int gMinY = ghostOriginY - ghostRadius;
        int gMaxY = ghostOriginY + ghostRadius;
        int gMinZ = ghostOriginZ - ghostRadius;
        int gMaxZ = ghostOriginZ + ghostRadius;

        int maxBoundX0 = gMinX - MAX_LIGHT_REACH;
        int maxBoundX1 = gMaxX + MAX_LIGHT_REACH;
        int maxBoundY0 = gMinY - MAX_LIGHT_REACH;
        int maxBoundY1 = gMaxY + MAX_LIGHT_REACH;
        int maxBoundZ0 = gMinZ - MAX_LIGHT_REACH;
        int maxBoundZ1 = gMaxZ + MAX_LIGHT_REACH;

        int pMinX = Integer.MAX_VALUE, pMaxX = Integer.MIN_VALUE;
        int pMinY = Integer.MAX_VALUE, pMaxY = Integer.MIN_VALUE;
        int pMinZ = Integer.MAX_VALUE, pMaxZ = Integer.MIN_VALUE;
        boolean anyActive = false;

        for (int i = 0; i < sources.size(); i++) {
            LightSourcePoint src = sources.get(i);
            int em = Math.min(15, src.emission);
            if (em <= 0) {
                continue;
            }
            int reach = em - 1;
            if (src.x + reach < gMinX || src.x - reach > gMaxX
                    || src.y + reach < gMinY || src.y - reach > gMaxY
                    || src.z + reach < gMinZ || src.z - reach > gMaxZ) {
                continue;
            }
            anyActive = true;
            pMinX = Math.min(pMinX, Math.max(maxBoundX0, src.x - reach));
            pMaxX = Math.max(pMaxX, Math.min(maxBoundX1, src.x + reach));
            pMinY = Math.min(pMinY, Math.max(maxBoundY0, src.y - reach));
            pMaxY = Math.max(pMaxY, Math.min(maxBoundY1, src.y + reach));
            pMinZ = Math.min(pMinZ, Math.max(maxBoundZ0, src.z - reach));
            pMaxZ = Math.max(pMaxZ, Math.min(maxBoundZ1, src.z + reach));
        }

        if (!anyActive) {
            return;
        }

        int pSideX = pMaxX - pMinX + 1;
        int pSideY = pMaxY - pMinY + 1;
        int pSideZ = pMaxZ - pMinZ + 1;
        int pSliceXZ = pSideX * pSideZ;

        int stamp = nextPropStamp();
        Arrays.fill(bucketHead, -1);
        int nodeCount = 0;
        int maxLight = 0;

        for (int i = 0; i < sources.size(); i++) {
            LightSourcePoint src = sources.get(i);
            int em = Math.min(15, src.emission);
            if (em <= 0) {
                continue;
            }
            int reach = em - 1;
            if (src.x + reach < gMinX || src.x - reach > gMaxX
                    || src.y + reach < gMinY || src.y - reach > gMaxY
                    || src.z + reach < gMinZ || src.z - reach > gMaxZ) {
                continue;
            }
            if (src.x < pMinX || src.x > pMaxX || src.y < pMinY || src.y > pMaxY || src.z < pMinZ || src.z > pMaxZ) {
                continue;
            }
            int idx = (src.y - pMinY) * pSliceXZ + (src.z - pMinZ) * pSideX + (src.x - pMinX);
            int existing = propStamp[idx] == stamp ? (propLight[idx] & 0xFF) : 0;
            if (em > existing) {
                propStamp[idx] = stamp;
                propLight[idx] = (byte) em;
                if (em > 1 && nodeCount < nodeCell.length) {
                    nodeCell[nodeCount] = idx;
                    nodeNext[nodeCount] = bucketHead[em];
                    bucketHead[em] = nodeCount++;
                }
                if (em > maxLight) {
                    maxLight = em;
                }
            }
        }

        runDialBuckets(world, propLight, propStamp, expandedStamp, stamp,
                pMinX, pMinY, pMinZ, pSideX, pSideY, pSideZ, pSliceXZ, maxLight, nodeCount);

        // Copy intersection [cMin..cMax] into ghostLight[]
        int cMinX = Math.max(gMinX, pMinX);
        int cMaxX = Math.min(gMaxX, pMaxX);
        int cMinY = Math.max(gMinY, pMinY);
        int cMaxY = Math.min(gMaxY, pMaxY);
        int cMinZ = Math.max(gMinZ, pMinZ);
        int cMaxZ = Math.min(gMaxZ, pMaxZ);

        for (int wy = cMinY; wy <= cMaxY; wy++) {
            int pYOff = (wy - pMinY) * pSliceXZ;
            int gYOff = (wy - ghostOriginY + ghostRadius) * ghostSideSq;
            for (int wz = cMinZ; wz <= cMaxZ; wz++) {
                int pZOff = pYOff + (wz - pMinZ) * pSideX;
                int gZOff = gYOff + (wz - ghostOriginZ + ghostRadius) * ghostSide;
                for (int wx = cMinX; wx <= cMaxX; wx++) {
                    int pIdx = pZOff + (wx - pMinX);
                    if (propStamp[pIdx] != stamp) {
                        continue;
                    }
                    int gIdx = gZOff + (wx - ghostOriginX + ghostRadius);
                    ghostStamp[gIdx] = currentGhostStamp;
                    ghostLight[gIdx] = propLight[pIdx];
                }
            }
        }
    }

    /**
     * Propagates the candidate lamp centered on itself with radius = max(1, emission - 1) <= 14.
     * Completely independent of display previewRadius.
     */
    public void propagateCandidate(WorldLightView world, int srcX, int srcY, int srcZ, int emission) {
        clearCandidate();
        int em = Math.min(15, emission);
        if (em <= 0) {
            return;
        }
        int reach = em - 1;
        this.candOriginX = srcX;
        this.candOriginY = srcY;
        this.candOriginZ = srcZ;
        this.candRadius = reach;
        this.candSide = reach * 2 + 1;
        this.candSideSq = this.candSide * this.candSide;

        int seedIdx = reach * candSideSq + reach * candSide + reach;
        candidateStamp[seedIdx] = currentCandidateStamp;
        candidateLight[seedIdx] = (byte) em;
        if (reach == 0) {
            return;
        }

        int stamp = nextPropStamp(); // shares expandedStamp & bucket pool safely
        Arrays.fill(bucketHead, -1);
        nodeCell[0] = seedIdx;
        nodeNext[0] = -1;
        bucketHead[em] = 0;

        runDialBuckets(world, candidateLight, candidateStamp, expandedStamp, stamp,
                srcX - reach, srcY - reach, srcZ - reach,
                candSide, candSide, candSide, candSideSq, em, 1);
    }

    public int getGhostLight(int worldX, int worldY, int worldZ) {
        int idx = toIndexSafe(worldX, worldY, worldZ, ghostOriginX, ghostOriginY, ghostOriginZ,
                ghostRadius, ghostSide, ghostSideSq);
        if (idx < 0 || ghostStamp[idx] != currentGhostStamp) {
            return 0;
        }
        return ghostLight[idx] & 0xFF;
    }

    public int getCandidateLight(int worldX, int worldY, int worldZ) {
        int idx = toIndexSafe(worldX, worldY, worldZ, candOriginX, candOriginY, candOriginZ,
                candRadius, candSide, candSideSq);
        if (idx < 0 || candidateStamp[idx] != currentCandidateStamp) {
            return 0;
        }
        return candidateLight[idx] & 0xFF;
    }

    private void runDialBuckets(WorldLightView world, byte[] values, int[] valueStamps,
                                int[] expStamps, int expStamp,
                                int minX, int minY, int minZ,
                                int sideX, int sideY, int sideZ, int sliceXZ,
                                int maxLevel, int nodeCount) {
        int valStamp = valueStamps == candidateStamp ? currentCandidateStamp : expStamp;
        int cap = nodeCell.length;

        for (int level = maxLevel; level >= 2; level--) {
            while (bucketHead[level] != -1) {
                int node = bucketHead[level];
                bucketHead[level] = nodeNext[node];
                int idx = nodeCell[node];

                if (expStamps[idx] == expStamp) {
                    continue;
                }
                int curLight = values[idx] & 0xFF;
                if (curLight != level) {
                    continue;
                }
                expStamps[idx] = expStamp;

                int ly = idx / sliceXZ;
                int rem = idx - ly * sliceXZ;
                int lz = rem / sideX;
                int lx = rem - lz * sideX;

                int wx = minX + lx;
                int wy = minY + ly;
                int wz = minZ + lz;

                for (int d = 0; d < 6; d++) {
                    int nlx = lx + DIR_X[d];
                    int nly = ly + DIR_Y[d];
                    int nlz = lz + DIR_Z[d];
                    if (nlx < 0 || nlx >= sideX || nly < 0 || nly >= sideY || nlz < 0 || nlz >= sideZ) {
                        continue;
                    }

                    int nwx = wx + DIR_X[d];
                    int nwy = wy + DIR_Y[d];
                    int nwz = wz + DIR_Z[d];
                    if (!world.isInBuildHeight(nwy)) {
                        continue;
                    }

                    int attenuation = world.getAttenuationIfPassable(wx, wy, wz, d, nwx, nwy, nwz);
                    if (attenuation < 0) {
                        continue;
                    }
                    int nextLight = curLight - attenuation;
                    if (nextLight <= 0) {
                        continue;
                    }

                    int nIdx = nly * sliceXZ + nlz * sideX + nlx;
                    int existing = valueStamps[nIdx] == valStamp ? (values[nIdx] & 0xFF) : 0;
                    if (nextLight > existing) {
                        valueStamps[nIdx] = valStamp;
                        values[nIdx] = (byte) nextLight;
                        if (nextLight > 1 && nodeCount < cap) {
                            nodeCell[nodeCount] = nIdx;
                            nodeNext[nodeCount] = bucketHead[nextLight];
                            bucketHead[nextLight] = nodeCount++;
                        }
                    }
                }
            }
        }
    }

    private static int toIndexSafe(int worldX, int worldY, int worldZ,
                                   int ox, int oy, int oz, int r, int s, int sSq) {
        int lx = worldX - ox + r;
        int ly = worldY - oy + r;
        int lz = worldZ - oz + r;
        if (lx < 0 || lx >= s || ly < 0 || ly >= s || lz < 0 || lz >= s) {
            return -1;
        }
        return ly * sSq + lz * s + lx;
    }

    public static int dirX(int dirIndex) {
        return DIR_X[dirIndex];
    }

    public static int dirY(int dirIndex) {
        return DIR_Y[dirIndex];
    }

    public static int dirZ(int dirIndex) {
        return DIR_Z[dirIndex];
    }
}
