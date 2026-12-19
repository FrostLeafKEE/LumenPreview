package com.prtsnote.lumenpreview.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
        for (int y = 63; y <= 65; y++) {
            for (int z = -1; z <= 1; z++) {
                world.addWall(1, y, z);
            }
        }
        LightPropagationEngine engine = new LightPropagationEngine();
        engine.configure(0, 64, 0, 16);
        engine.propagateCandidate(world, 0, 64, 0, 10);

        assertEquals(0, engine.getCandidateLight(1, 64, 0));
        assertEquals(4, engine.getCandidateLight(2, 64, 0));
    }

    @Test
    void directionalOcclusionPreventsLeakThroughSlabFace() {
        MockWorld world = new MockWorld();
        world.blockEdge(0, 64, 0, 5);
        LightPropagationEngine engine = new LightPropagationEngine();
        engine.configure(0, 64, 0, 16);
        engine.propagateCandidate(world, 0, 64, 0, 8);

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

    @Test
    void ghostLampOutsideSampleBoxStillContributesAccurately() {
        // Review repro #3a: previewRadius=16, ghost cache sampleRadius=20, anchor X=0, lamp at X=21 (emission 14)
        MockWorld world = new MockWorld();
        LightPropagationEngine engine = new LightPropagationEngine();
        engine.configureGhost(0, 64, 0, 20);
        engine.propagateGhostSources(world, List.of(
                new LightPropagationEngine.LightSourcePoint(21, 64, 0, 14)
        ));
        assertEquals(5, engine.getGhostLight(12, 64, 0));
    }

    @Test
    void candidateLightIsNeverClippedByDisplayRadius() {
        // Review repro #3b: display radius=4, candidate emission=14, querying Y+5 must return 9 (not 0).
        MockWorld world = new MockWorld();
        LightPropagationEngine engine = new LightPropagationEngine();
        engine.configureGhost(0, 64, 0, 4);
        engine.propagateCandidate(world, 0, 64, 0, 14);
        assertEquals(9, engine.getCandidateLight(0, 69, 0));
    }

    @Test
    void cjkWorldNamesProduceDistinctScopeFiles() {
        String survival = GhostLampManager.buildScopeFileName("sp:C:/saves/生存|minecraft:overworld");
        String creative = GhostLampManager.buildScopeFileName("sp:C:/saves/建筑|minecraft:overworld");
        assertNotEquals(survival, creative);
        assertTrue(survival.endsWith(".json"));
        assertTrue(creative.endsWith(".json"));
    }

    @Test
    void corruptGhostLampFileIsPreservedAndNotDeleted(@TempDir Path tempDir) throws Exception {
        String scope = "sp:C:/saves/broken|minecraft:overworld";
        GhostLampManager manager = new GhostLampManager(tempDir);
        Path file = manager.scopeFile(scope);
        Files.createDirectories(tempDir);
        Files.writeString(file, "{ truncated json...", StandardCharsets.UTF_8);

        manager.switchScope(scope);
        assertEquals(GhostLampManager.LoadState.LOAD_FAILED, manager.getLoadState());
        assertEquals(0, manager.count());

        // Switching away or flushing must NOT delete or overwrite the corrupt file
        manager.flushAndResetMemory();
        assertTrue(Files.exists(file));
        assertEquals("{ truncated json...", Files.readString(file, StandardCharsets.UTF_8));
    }

    @Test
    void cameraRelativeDoubleMathPreservesWidthAtWorldBorder() {
        double camX = 20_000_000.5;
        float x0 = HeatmapRenderer.toRel(20_000_000.0, camX);
        float x1 = HeatmapRenderer.toRel(20_000_001.0, camX);
        assertEquals(1.0f, x1 - x0, 1.0e-5f);
    }
}
