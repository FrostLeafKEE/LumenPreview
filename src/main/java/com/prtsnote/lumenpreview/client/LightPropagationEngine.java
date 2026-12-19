package com.prtsnote.lumenpreview.client;

import java.util.Arrays;
import java.util.List;

/**
 * Zero-allocation flat-array BFS light propagator.
 * Uses vanilla-style attenuation: max(1, targetLightBlock), plus optional directional occlusion
 * checks so light does not bleed through stairs, slabs, or closed trapdoors.
 *
 * Ghost and candidate grids maintain independent origins/radii so moving the crosshair
 * only re-runs the single candidate BFS without recomputing pinned ghost lamps.
 */
public final class LightPropagationEngine {
    public static final int MAX_RADIUS = 24;
    private static final int MAX_SIDE = MAX_RADIUS * 2 + 1; // 49
    private static final int MAX_VOLUME = MAX_SIDE * MAX_SIDE * MAX_SIDE; // 117,649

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

    private int ghostOriginX, ghostOriginY, ghostOriginZ, ghostRadius, ghostSide, ghostSideSq;
    private int candOriginX, candOriginY, candOriginZ, candRadius, candSide, candSideSq;

    private final byte[] ghostLight = new byte[MAX_VOLUME];
    private final byte[] candidateLight = new byte[MAX_VOLUME];
    private final int[] ghostStamp = new int[MAX_VOLUME];
    private final int[] candidateStamp = new int[MAX_VOLUME];
    private final int[] queue = new int[MAX_VOLUME * 2];
    private final boolean[] inQueue = new boolean[MAX_VOLUME];
    private int currentGhostStamp = 1;
    private int currentCandidateStamp = 1;

    public void configureGhost(int originX, int originY, int originZ, int radius) {
        this.ghostOriginX = originX;
        this.ghostOriginY = originY;
        this.ghostOriginZ = originZ;
        this.ghostRadius = Math.max(1, Math.min(MAX_RADIUS, radius));
        this.ghostSide = this.ghostRadius * 2 + 1;
        this.ghostSideSq = this.ghostSide * this.ghostSide;
    }

    public void configureCandidate(int originX, int originY, int originZ, int radius) {
        this.candOriginX = originX;
        this.candOriginY = originY;
        this.candOriginZ = originZ;
        this.candRadius = Math.max(1, Math.min(MAX_RADIUS, radius));
        this.candSide = this.candRadius * 2 + 1;
        this.candSideSq = this.candSide * this.candSide;
    }

    /** Convenience helper that configures both grids to the same origin and radius. */
    public void configure(int originX, int originY, int originZ, int radius) {
        configureGhost(originX, originY, originZ, radius);
        configureCandidate(originX, originY, originZ, radius);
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

    public void propagateGhostSources(WorldLightView world, List<LightSourcePoint> sources) {
        clearGhost();
        if (sources == null || sources.isEmpty()) {
            return;
        }
        int tail = 0;
        int qCap = queue.length;

        for (int i = 0; i < sources.size(); i++) {
            LightSourcePoint src = sources.get(i);
            int em = Math.min(15, src.emission);
            if (em <= 0) {
                continue;
            }
            int idx = toIndexSafe(src.x, src.y, src.z, ghostOriginX, ghostOriginY, ghostOriginZ,
                    ghostRadius, ghostSide, ghostSideSq);
            if (idx < 0) {
                continue;
            }
            int existing = ghostStamp[idx] == currentGhostStamp ? (ghostLight[idx] & 0xFF) : 0;
            if (em > existing) {
                ghostStamp[idx] = currentGhostStamp;
                ghostLight[idx] = (byte) em;
                if (!inQueue[idx]) {
                    inQueue[idx] = true;
                    queue[tail++] = idx;
                    if (tail == qCap) {
                        tail = 0;
                    }
                }
            }
        }

        if (tail > 0) {
            drainQueue(world, ghostLight, ghostStamp, currentGhostStamp,
                    ghostOriginX, ghostOriginY, ghostOriginZ, ghostRadius, ghostSide, ghostSideSq,
                    0, tail, qCap);
        }
    }

    public void propagateCandidate(WorldLightView world, int srcX, int srcY, int srcZ, int emission) {
        clearCandidate();
        if (emission <= 0) {
            return;
        }
        int seedIdx = toIndexSafe(srcX, srcY, srcZ, candOriginX, candOriginY, candOriginZ,
                candRadius, candSide, candSideSq);
        if (seedIdx < 0) {
            return;
        }
        candidateStamp[seedIdx] = currentCandidateStamp;
        candidateLight[seedIdx] = (byte) Math.min(15, emission);
        inQueue[seedIdx] = true;
        queue[0] = seedIdx;
        drainQueue(world, candidateLight, candidateStamp, currentCandidateStamp,
                candOriginX, candOriginY, candOriginZ, candRadius, candSide, candSideSq,
                0, 1, queue.length);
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
