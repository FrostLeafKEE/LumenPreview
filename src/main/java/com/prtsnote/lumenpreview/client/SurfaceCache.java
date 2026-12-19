package com.prtsnote.lumenpreview.client;

import java.util.Arrays;

/**
 * Flat primitive-array cache of spawnable surface cells, precomputed vertex-corner
 * smooth color/alpha interpolation, and iso-line contour masks.
 *
 * Rendering iterates straight through primitive arrays with zero object allocation per frame.
 */
public final class SurfaceCache {
    public static final byte STATE_NONE = 0;
    public static final byte STATE_SAFE = 1;
    public static final byte STATE_RESCUED_BY_PREVIEW = 2;
    public static final byte STATE_RESCUED_BY_GHOST = 3;
    public static final byte STATE_UNSAFE_CAVE = 4;
    public static final byte STATE_UNSAFE_NIGHT = 5;

    public static final byte EDGE_NORTH = 1; // -Z
    public static final byte EDGE_SOUTH = 2; // +Z
    public static final byte EDGE_WEST = 4;  // -X
    public static final byte EDGE_EAST = 8;  // +X

    private static final int INITIAL_CAPACITY = 2048;

    private int count = 0;
    private int[] xs = new int[INITIAL_CAPACITY];
    private int[] ys = new int[INITIAL_CAPACITY];
    private int[] zs = new int[INITIAL_CAPACITY];
    private float[] topYs = new float[INITIAL_CAPACITY];
    private byte[] states = new byte[INITIAL_CAPACITY];
    private byte[] contourMasks = new byte[INITIAL_CAPACITY];

    // Precomputed per-cell base RGBA (0..1)
    private float[] baseR = new float[INITIAL_CAPACITY];
    private float[] baseG = new float[INITIAL_CAPACITY];
    private float[] baseB = new float[INITIAL_CAPACITY];
    private float[] baseA = new float[INITIAL_CAPACITY];

    // 4 corners per cell: 0=(-X,-Z), 1=(-X,+Z), 2=(+X,+Z), 3=(+X,-Z)
    private float[] cornerR = new float[INITIAL_CAPACITY * 4];
    private float[] cornerG = new float[INITIAL_CAPACITY * 4];
    private float[] cornerB = new float[INITIAL_CAPACITY * 4];
    private float[] cornerA = new float[INITIAL_CAPACITY * 4];

    // Lookup hash table for (x, y, z) -> cell index (open addressing, zero allocation after warm-up)
    private int lookupMask = 0;
    private long[] lookupKeys = new long[0];
    private int[] lookupValues = new int[0];

    public void reset() {
        count = 0;
    }

    public int getCount() {
        return count;
    }

    public int getX(int i) {
        return xs[i];
    }

    public int getY(int i) {
        return ys[i];
    }

    public int getZ(int i) {
        return zs[i];
    }

    public float getTopY(int i) {
        return topYs[i];
    }

    public byte getState(int i) {
        return states[i];
    }

    public byte getContourMask(int i) {
        return contourMasks[i];
    }

    public float getCornerR(int i, int corner) {
        return cornerR[i * 4 + corner];
    }

    public float getCornerG(int i, int corner) {
        return cornerG[i * 4 + corner];
    }

    public float getCornerB(int i, int corner) {
        return cornerB[i * 4 + corner];
    }

    public float getCornerA(int i, int corner) {
        return cornerA[i * 4 + corner];
    }

    public void addCell(int x, int y, int z, float topY, byte state, int rgb, float alpha) {
        ensureCapacity(count + 1);
        int i = count++;
        xs[i] = x;
        ys[i] = y;
        zs[i] = z;
        topYs[i] = topY;
        states[i] = state;
        contourMasks[i] = 0;

        float r = ((rgb >> 16) & 0xFF) / 255f;
        float g = ((rgb >> 8) & 0xFF) / 255f;
        float b = (rgb & 0xFF) / 255f;
        baseR[i] = r;
        baseG[i] = g;
        baseB[i] = b;
        baseA[i] = alpha;
    }

    /**
     * Builds smooth vertex-corner gradients and iso-line contour masks across neighboring cells.
     */
    public void finalizeSmoothFields(boolean computeContours) {
        if (count == 0) {
            return;
        }
        rebuildLookup();

        for (int i = 0; i < count; i++) {
            int x = xs[i];
            int y = ys[i];
            int z = zs[i];
            byte state = states[i];

            // Compute smooth color/alpha at all 4 corners by averaging the 4 cells sharing each corner.
            // Corner 0: (-X, -Z)  Corner 1: (-X, +Z)  Corner 2: (+X, +Z)  Corner 3: (+X, -Z)
            computeCorner(i, 0, x, y, z, -1, -1);
            computeCorner(i, 1, x, y, z, -1, 1);
            computeCorner(i, 2, x, y, z, 1, 1);
            computeCorner(i, 3, x, y, z, 1, -1);

            if (computeContours && isRescued(state)) {
                byte mask = 0;
                if (needsContour(x, y, z - 1)) {
                    mask |= EDGE_NORTH;
                }
                if (needsContour(x, y, z + 1)) {
                    mask |= EDGE_SOUTH;
                }
                if (needsContour(x - 1, y, z)) {
                    mask |= EDGE_WEST;
                }
                if (needsContour(x + 1, y, z)) {
                    mask |= EDGE_EAST;
                }
                contourMasks[i] = mask;
            }
        }
    }

    private void computeCorner(int cellIdx, int corner, int x, int y, int z, int sx, int sz) {
        // Weight the current cell higher so single-block patches stay legible while groups melt smoothly.
        float wSelf = 1.6f;
        float wSum = wSelf;
        float rSum = baseR[cellIdx] * wSelf;
        float gSum = baseG[cellIdx] * wSelf;
        float bSum = baseB[cellIdx] * wSelf;
        float aSum = baseA[cellIdx] * wSelf;

        int n1 = findNeighborNearY(x + sx, y, z);
        int n2 = findNeighborNearY(x, y, z + sz);
        int n3 = findNeighborNearY(x + sx, y, z + sz);

        int[] neighbors = {n1, n2, n3};
        for (int k = 0; k < 3; k++) {
            int n = neighbors[k];
            if (n < 0) {
                // Softly taper edges that border open space/unspawnable walls.
                float edgeWeight = (k == 2) ? 0.35f : 0.45f;
                wSum += edgeWeight;
                rSum += baseR[cellIdx] * edgeWeight;
                gSum += baseG[cellIdx] * edgeWeight;
                bSum += baseB[cellIdx] * edgeWeight;
                // Keep partial alpha so isolated spots don't vanish, just feather gently.
                aSum += baseA[cellIdx] * 0.45f * edgeWeight;
                continue;
            }
            float w = (k == 2) ? 0.8f : 1.0f;
            float nA = baseA[n];
            if (nA <= 0.001f) {
                wSum += w * 0.55f;
                rSum += baseR[cellIdx] * w * 0.55f;
                gSum += baseG[cellIdx] * w * 0.55f;
                bSum += baseB[cellIdx] * w * 0.55f;
            } else {
                // Avoid muddy dark-red/gold averaging when two states meet: bias RGB slightly toward self.
                boolean sameFamily = sameColorFamily(states[cellIdx], states[n]);
                float rgbMix = sameFamily ? 1.0f : 0.25f;
                wSum += w;
                rSum += (baseR[cellIdx] * (1f - rgbMix) + baseR[n] * rgbMix) * w;
                gSum += (baseG[cellIdx] * (1f - rgbMix) + baseG[n] * rgbMix) * w;
                bSum += (baseB[cellIdx] * (1f - rgbMix) + baseB[n] * rgbMix) * w;
                aSum += nA * w;
            }
        }

        int out = cellIdx * 4 + corner;
        float inv = 1f / wSum;
        cornerR[out] = clamp01(rSum * inv);
        cornerG[out] = clamp01(gSum * inv);
        cornerB[out] = clamp01(bSum * inv);
        cornerA[out] = clamp01(aSum * inv);
    }

    private boolean needsContour(int nx, int ny, int nz) {
        int n = findNeighborNearY(nx, ny, nz);
        if (n < 0) {
            return false;
        }
        byte ns = states[n];
        return ns == STATE_UNSAFE_CAVE || ns == STATE_UNSAFE_NIGHT;
    }

    private int findNeighborNearY(int x, int y, int z) {
        int idx = lookup(x, y, z);
        if (idx >= 0) {
            return idx;
        }
        idx = lookup(x, y + 1, z);
        if (idx >= 0) {
            return idx;
        }
        return lookup(x, y - 1, z);
    }

    private boolean isRescued(byte state) {
        return state == STATE_RESCUED_BY_PREVIEW || state == STATE_RESCUED_BY_GHOST;
    }

    private boolean sameColorFamily(byte a, byte b) {
        return isRescued(a) == isRescued(b);
    }

    private void rebuildLookup() {
        int needed = Math.max(64, Integer.highestOneBit(count * 3) << 1);
        if (lookupKeys.length < needed) {
            lookupKeys = new long[needed];
            lookupValues = new int[needed];
        }
        lookupMask = lookupKeys.length - 1;
        Arrays.fill(lookupValues, -1);

        for (int i = 0; i < count; i++) {
            long key = packPos(xs[i], ys[i], zs[i]);
            int slot = mixHash(key) & lookupMask;
            while (lookupValues[slot] != -1) {
                slot = (slot + 1) & lookupMask;
            }
            lookupKeys[slot] = key;
            lookupValues[slot] = i;
        }
    }

    private int lookup(int x, int y, int z) {
        if (lookupValues.length == 0) {
            return -1;
        }
        long key = packPos(x, y, z);
        int slot = mixHash(key) & lookupMask;
        while (true) {
            int idx = lookupValues[slot];
            if (idx == -1) {
                return -1;
            }
            if (lookupKeys[slot] == key) {
                return idx;
            }
            slot = (slot + 1) & lookupMask;
        }
    }

    private static long packPos(int x, int y, int z) {
        return (((long) (x & 0x3FFFFFF)) << 38) | (((long) (z & 0x3FFFFFF)) << 12) | (long) (y & 0xFFF);
    }

    private static int mixHash(long k) {
        k ^= (k >>> 33);
        k *= 0xff51afd7ed558ccdL;
        k ^= (k >>> 33);
        k *= 0xc4ceb9fe1a85ec53L;
        k ^= (k >>> 33);
        return (int) k;
    }

    private void ensureCapacity(int required) {
        if (required <= xs.length) {
            return;
        }
        int newCap = Math.max(required, xs.length << 1);
        xs = Arrays.copyOf(xs, newCap);
        ys = Arrays.copyOf(ys, newCap);
        zs = Arrays.copyOf(zs, newCap);
        topYs = Arrays.copyOf(topYs, newCap);
        states = Arrays.copyOf(states, newCap);
        contourMasks = Arrays.copyOf(contourMasks, newCap);

        baseR = Arrays.copyOf(baseR, newCap);
        baseG = Arrays.copyOf(baseG, newCap);
        baseB = Arrays.copyOf(baseB, newCap);
        baseA = Arrays.copyOf(baseA, newCap);

        cornerR = Arrays.copyOf(cornerR, newCap * 4);
        cornerG = Arrays.copyOf(cornerG, newCap * 4);
        cornerB = Arrays.copyOf(cornerB, newCap * 4);
        cornerA = Arrays.copyOf(cornerA, newCap * 4);
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }
}
