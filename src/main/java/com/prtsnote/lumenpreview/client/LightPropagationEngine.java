package com.prtsnote.lumenpreview.client;

import java.util.Arrays;
import java.util.List;

/**
 * Zero-allocation flat-array BFS light propagator with decoupled propagation domains.
 *
 * - Candidate BFS is always centered on the candidate lamp itself with radius = (emission - 1) <= 14,
 *   so light is NEVER clipped by previewRadius (even when previewRadius = 4 and scanning Y+5).
 * - Ghost BFS propagates each potentially contributing ghost lamp inside its OWN full (emission - 1)
 *   scratch grid and max-merges the intersection into the expanded ghost sample cache.
 *   A ghost lamp outside the sample box (e.g. X=21 while previewRadius=16) still contributes accurately.
 */
public final class LightPropagationEngine {
    public static final int MAX_RADIUS = 24;
    private static final int MAX_LIGHT_REACH = 14; // emission 15 reaches at most 14 Manhattan steps with value 1
    private static final int SCRATCH_SIDE = MAX_LIGHT_REACH * 2 + 1; // 29
    private static final int SCRATCH_VOLUME = SCRATCH_SIDE * SCRATCH_SIDE * SCRATCH_SIDE; // 24,389

    private static final int MAX_GHOST_SAMPLE_RADIUS = MAX_RADIUS + 4; // 28
    private static final int MAX_GHOST_SAMPLE_SIDE = MAX_GHOST_SAMPLE_RADIUS * 2 + 1; // 57
    private static final int MAX_GHOST_SAMPLE_VOLUME = MAX_GHOST_SAMPLE_SIDE * MAX_GHOST_SAMPLE_SIDE * MAX_GHOST_SAMPLE_SIDE; // 185,193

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

    // Ghost merged sample cache
    private int ghostOriginX, ghostOriginY, ghostOriginZ, ghostRadius, ghostSide, ghostSideSq;
    private final byte[] ghostLight = new byte[MAX_GHOST_SAMPLE_VOLUME];
    private final int[] ghostStamp = new int[MAX_GHOST_SAMPLE_VOLUME];
    private int currentGhostStamp = 1;

    // Candidate grid always centered on the lamp itself with radius = max(1, emission - 1) <= 14
    private int candOriginX, candOriginY, candOriginZ, candRadius, candSide, candSideSq;
    private final byte[] candidateLight = new byte[SCRATCH_VOLUME];
    private final int[] candidateStamp = new int[SCRATCH_VOLUME];
    private int currentCandidateStamp = 1;

    // Reusable per-lamp scratch buffers (never clipped by display radius!)
    private final byte[] scratchLight = new byte[SCRATCH_VOLUME];
    private final int[] scratchStamp = new int[SCRATCH_VOLUME];
    private int currentScratchStamp = 1;
    private final int[] queue = new int[SCRATCH_VOLUME * 2];
    private final boolean[] inQueue = new boolean[SCRATCH_VOLUME];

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

    private int nextScratchStamp() {
        currentScratchStamp++;
        if (currentScratchStamp == Integer.MAX_VALUE) {
            Arrays.fill(scratchStamp, 0);
            currentScratchStamp = 1;
        }
        return currentScratchStamp;
    }

    /**
     * Propagates every ghost lamp whose reach sphere can intersect the ghost sample box.
     * Each lamp propagates in its own unclipped (emission - 1) grid centered on itself,
     * then max-merges into ghostLight[].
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

        for (int i = 0; i < sources.size(); i++) {
            LightSourcePoint src = sources.get(i);
            int em = Math.min(15, src.emission);
            if (em <= 0) {
                continue;
            }
            int reach = em - 1;
            // Exact bounding-box overlap check: skip lamps strictly too far to ever reach the sample box.
            if (src.x + reach < gMinX || src.x - reach > gMaxX
                    || src.y + reach < gMinY || src.y - reach > gMaxY
                    || src.z + reach < gMinZ || src.z - reach > gMaxZ) {
                continue;
            }

            if (reach == 0) {
                writeGhostMax(src.x, src.y, src.z, em);
                continue;
            }

            int side = reach * 2 + 1;
            int sideSq = side * side;
            int stamp = nextScratchStamp();
            int seedIdx = reach * sideSq + reach * side + reach;
            scratchStamp[seedIdx] = stamp;
            scratchLight[seedIdx] = (byte) em;
            inQueue[seedIdx] = true;
            queue[0] = seedIdx;

            drainQueue(world, scratchLight, scratchStamp, stamp,
                    src.x, src.y, src.z, reach, side, sideSq, 0, 1, queue.length);

            // Merge intersection with the ghost sample box
            int minWx = Math.max(gMinX, src.x - reach);
            int maxWx = Math.min(gMaxX, src.x + reach);
            int minWy = Math.max(gMinY, src.y - reach);
            int maxWy = Math.min(gMaxY, src.y + reach);
            int minWz = Math.max(gMinZ, src.z - reach);
            int maxWz = Math.min(gMaxZ, src.z + reach);

            for (int wy = minWy; wy <= maxWy; wy++) {
                int sly = wy - src.y + reach;
                int gly = wy - ghostOriginY + ghostRadius;
                int sYOff = sly * sideSq;
                int gYOff = gly * ghostSideSq;
                for (int wz = minWz; wz <= maxWz; wz++) {
                    int slz = wz - src.z + reach;
                    int glz = wz - ghostOriginZ + ghostRadius;
                    int sZOff = sYOff + slz * side;
                    int gZOff = gYOff + glz * ghostSide;
                    for (int wx = minWx; wx <= maxWx; wx++) {
                        int sIdx = sZOff + (wx - src.x + reach);
                        if (scratchStamp[sIdx] != stamp) {
                            continue;
                        }
                        int val = scratchLight[sIdx] & 0xFF;
                        int gIdx = gZOff + (wx - ghostOriginX + ghostRadius);
                        int existing = ghostStamp[gIdx] == currentGhostStamp ? (ghostLight[gIdx] & 0xFF) : 0;
                        if (val > existing) {
                            ghostStamp[gIdx] = currentGhostStamp;
                            ghostLight[gIdx] = (byte) val;
                        }
                    }
                }
            }
        }
    }

    /**
     * Propagates the candidate lamp centered on itself with radius = (emission - 1) <= 14.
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

        inQueue[seedIdx] = true;
        queue[0] = seedIdx;
        drainQueue(world, candidateLight, candidateStamp, currentCandidateStamp,
                srcX, srcY, srcZ, reach, candSide, candSideSq, 0, 1, queue.length);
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

    private void writeGhostMax(int worldX, int worldY, int worldZ, int val) {
        int idx = toIndexSafe(worldX, worldY, worldZ, ghostOriginX, ghostOriginY, ghostOriginZ,
                ghostRadius, ghostSide, ghostSideSq);
        if (idx < 0) {
            return;
        }
        int existing = ghostStamp[idx] == currentGhostStamp ? (ghostLight[idx] & 0xFF) : 0;
        if (val > existing) {
            ghostStamp[idx] = currentGhostStamp;
            ghostLight[idx] = (byte) val;
        }
    }

    private void drainQueue(WorldLightView world, byte[] values, int[] stamps, int stamp,
                            int ox, int oy, int oz, int r, int s, int sSq,
                            int head, int tail, int qCap) {
        while (head != tail) {
            int idx = queue[head++];
            if (head == qCap) {
                head = 0;
            }
            inQueue[idx] = false;

            int curLight = values[idx] & 0xFF;
            if (curLight <= 1) {
                continue;
            }

            int lx = idx % s;
            int tmp = idx / s;
            int lz = tmp % s;
            int ly = tmp / s;

            int wx = ox - r + lx;
            int wy = oy - r + ly;
            int wz = oz - r + lz;

            for (int d = 0; d < 6; d++) {
                int nlx = lx + DIR_X[d];
                int nly = ly + DIR_Y[d];
                int nlz = lz + DIR_Z[d];
                if (nlx < 0 || nlx >= s || nly < 0 || nly >= s || nlz < 0 || nlz >= s) {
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

                int nIdx = nly * sSq + nlz * s + nlx;
                int existing = stamps[nIdx] == stamp ? (values[nIdx] & 0xFF) : 0;
                if (nextLight > existing) {
                    stamps[nIdx] = stamp;
                    values[nIdx] = (byte) nextLight;
                    if (!inQueue[nIdx]) {
                        inQueue[nIdx] = true;
                        queue[tail++] = nIdx;
                        if (tail == qCap) {
                            tail = 0;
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
