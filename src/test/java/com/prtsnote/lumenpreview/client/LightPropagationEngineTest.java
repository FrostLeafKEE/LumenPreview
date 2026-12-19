package com.prtsnote.lumenpreview.client;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LightPropagationEngineTest {
    private static final class MockWorld implements LightPropagationEngine.WorldLightView {
        private final Set<Long> solidWalls = new HashSet<>();
        private final Set<Long> water = new HashSet<>();
        private final Set<Long> blockedEdges = new HashSet<>();

        void addWall(int x, int y, int z) {
            solidWalls.add(key(x, y, z));
        }

        void addWater(int x, int y, int z) {
            water.add(key(x, y, z));
        }

        void blockEdge(int fromX, int fromY, int fromZ, int dirIndex) {
            blockedEdges.add(edgeKey(fromX, fromY, fromZ, dirIndex));
        }

        @Override
        public int getAttenuationIfPassable(int fromX, int fromY, int fromZ, int dirIndex, int toX, int toY, int toZ) {
            if (blockedEdges.contains(edgeKey(fromX, fromY, fromZ, dirIndex))) {
                return -1;
            }
            long k = key(toX, toY, toZ);
            if (solidWalls.contains(k)) {
                return -1;
            }
            if (water.contains(k)) {
                return 2;
            }
            return 1;
        }

        @Override
        public boolean isInBuildHeight(int y) {
            return y >= -64 && y < 320;
        }

        private static long key(int x, int y, int z) {
            return (((long) (x & 0x3FFFFFF)) << 38) | (((long) (z & 0x3FFFFFF)) << 12) | (y & 0xFFF);
        }

        private static long edgeKey(int x, int y, int z, int d) {
            return key(x, y, z) * 31L + d;
        }
    }

    @Test
    void openAirTorchFollowsManhattanFalloff() {
        MockWorld world = new MockWorld();
        LightPropagationEngine engine = new LightPropagationEngine();
        engine.configure(0, 64, 0, 16);

        engine.propagateCandidate(world, 0, 64, 0, 14);

        assertEquals(14, engine.getCandidateLight(0, 64, 0));
        assertEquals(13, engine.getCandidateLight(1, 64, 0));
        assertEquals(12, engine.getCandidateLight(1, 64, 1));
        assertEquals(1, engine.getCandidateLight(13, 64, 0));
        assertEquals(0, engine.getCandidateLight(14, 64, 0));
    }

    @Test
    void solidWallBlocksDirectLightAndForcesDetour() {
        MockWorld world = new MockWorld();
        // Full 3x3 wall at x = 1 blocking direct horizontal light
        for (int y = 63; y <= 65; y++) {
            for (int z = -1; z <= 1; z++) {
                world.addWall(1, y, z);
            }
        }
        LightPropagationEngine engine = new LightPropagationEngine();
        engine.configure(0, 64, 0, 16);
        engine.propagateCandidate(world, 0, 64, 0, 10);

        assertEquals(0, engine.getCandidateLight(1, 64, 0));
        // Reaching (2,64,0) must go around the 3x3 wall: 10 -> (0,64,2)=8 -> (1,64,2)=7 -> (2,64,2)=6 -> (2,64,0)=4
        assertEquals(4, engine.getCandidateLight(2, 64, 0));
    }

    @Test
    void directionalOcclusionPreventsLeakThroughSlabFace() {
        MockWorld world = new MockWorld();
        // Block edge from (0,64,0) going +X (dir 5) into (1,64,0)
        world.blockEdge(0, 64, 0, 5);
        LightPropagationEngine engine = new LightPropagationEngine();
        engine.configure(0, 64, 0, 16);
        engine.propagateCandidate(world, 0, 64, 0, 8);

        // Must detour by 2 blocks instead of straight step (8 - 1 = 7)
        assertEquals(5, engine.getCandidateLight(1, 64, 0));
    }

    @Test
    void waterAttenuatesByLightBlockAndTakesShorterAirDetour() {
        MockWorld world = new MockWorld();
        world.addWater(1, 64, 0);
        LightPropagationEngine engine = new LightPropagationEngine();
        engine.configure(0, 64, 0, 16);
        engine.propagateCandidate(world, 0, 64, 0, 10);

        assertEquals(8, engine.getCandidateLight(1, 64, 0));
        // Air detour (0,64,1)=9 -> (1,64,1)=8 -> (2,64,1)=7 -> (2,64,0)=6 beats going straight through water (10-2-1=7 -> wait 7!)
        // Going straight through water: 10 -> (1,64,0)=8 -> (2,64,0)=7. Should preserve the higher 7!
        assertEquals(7, engine.getCandidateLight(2, 64, 0));
    }

    @Test
    void ghostSourcesCombineByMaxAndClearIndependently() {
        MockWorld world = new MockWorld();
        LightPropagationEngine engine = new LightPropagationEngine();
        engine.configure(0, 64, 0, 16);

        engine.propagateGhostSources(world, List.of(
                new LightPropagationEngine.LightSourcePoint(-5, 64, 0, 10),
                new LightPropagationEngine.LightSourcePoint(5, 64, 0, 14)
        ));
        engine.propagateCandidate(world, 0, 64, 0, 6);

        assertEquals(10, engine.getGhostLight(-5, 64, 0));
        assertEquals(14, engine.getGhostLight(5, 64, 0));
        assertEquals(9, engine.getGhostLight(0, 64, 0));
        assertEquals(6, engine.getCandidateLight(0, 64, 0));

        engine.clearCandidate();
        assertEquals(0, engine.getCandidateLight(0, 64, 0));
        assertTrue(engine.getGhostLight(0, 64, 0) > 0);
    }
}
