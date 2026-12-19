package com.prtsnote.lumenpreview.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SurfaceCacheTest {
    @Test
    void computesContoursOnlyBetweenRescuedAndUnsafeNeighbors() {
        SurfaceCache cache = new SurfaceCache();
        cache.addCell(0, 64, 0, 65f, SurfaceCache.STATE_RESCUED_BY_PREVIEW, 0xF5C86A, 0.4f);
        cache.addCell(1, 64, 0, 65f, SurfaceCache.STATE_UNSAFE_CAVE, 0xC4584C, 0.3f);
        cache.addCell(0, 64, 1, 65f, SurfaceCache.STATE_RESCUED_BY_PREVIEW, 0xF5C86A, 0.4f);

        cache.finalizeSmoothFields(true);

        byte mask = cache.getContourMask(0);
        assertEquals(SurfaceCache.EDGE_EAST, mask);
        assertEquals(0, cache.getContourMask(1));
        assertEquals(0, cache.getContourMask(2));
    }

    @Test
    void smoothCornerInterpolationBlendsAlphaAcrossNeighbors() {
        SurfaceCache cache = new SurfaceCache();
        cache.addCell(0, 64, 0, 65f, SurfaceCache.STATE_RESCUED_BY_PREVIEW, 0xF5C86A, 0.6f);
        cache.addCell(1, 64, 0, 65f, SurfaceCache.STATE_RESCUED_BY_PREVIEW, 0xF5C86A, 0.2f);
        cache.finalizeSmoothFields(false);

        // Shared East corners (2 and 3) of cell 0 should blend lower than its outer West corners.
        float eastAlpha = cache.getCornerA(0, 2);
        float westAlpha = cache.getCornerA(0, 0);
        assertTrue(eastAlpha < 0.6f && eastAlpha > 0.2f);
        assertTrue(westAlpha >= 0.3f && westAlpha <= 0.6f);
    }
}
