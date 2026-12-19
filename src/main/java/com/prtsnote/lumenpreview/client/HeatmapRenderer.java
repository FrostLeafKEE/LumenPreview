package com.prtsnote.lumenpreview.client;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;

/**
 * Renders the smooth gradient heatmap, iso-line contour ribbons, placement halo,
 * and pinned ghost lamp markers in a single shader-friendly translucent pass.
 *
 * All world coordinates subtract camera position in DOUBLE precision BEFORE casting to float,
 * eliminating quad collapse/jitter even near world border coordinates (e.g. X = 20,000,000).
 */
public final class HeatmapRenderer {
    private static final float BASE_SURFACE_OFFSET = 0.008f;
    private static final float CONTOUR_OFFSET = 0.014f;
    private static final float CONTOUR_HALF_WIDTH = 0.030f;
    private static final double MAX_GHOST_RENDER_DIST_SQ = 64.0 * 64.0;

    private static RenderType heatmapType;

    private static RenderType getHeatmapType() {
        if (heatmapType == null) {
            heatmapType = CustomRenderTypes.createHeatmap();
        }
        return heatmapType;
    }

    private static final class CustomRenderTypes extends RenderType {
        private static RenderType createHeatmap() {
            return RenderType.create(
                    "lumenpreview_heatmap",
                    DefaultVertexFormat.POSITION_COLOR,
                    VertexFormat.Mode.QUADS,
                    262144,
                    false,
                    true,
                    RenderType.CompositeState.builder()
                            .setShaderState(POSITION_COLOR_SHADER)
                            .setTransparencyState(TRANSLUCENT_TRANSPARENCY)
                            .setDepthTestState(LEQUAL_DEPTH_TEST)
                            .setWriteMaskState(COLOR_WRITE)
                            .setCullState(NO_CULL)
                            .setLayeringState(VIEW_OFFSET_Z_LAYERING)
                            .createCompositeState(false)
            );
        }

        private CustomRenderTypes(String name, VertexFormat format, VertexFormat.Mode mode,
                                  int bufferSize, boolean affectsCrumbling, boolean sortOnUpload,
                                  Runnable setupState, Runnable clearState) {
            super(name, format, mode, bufferSize, affectsCrumbling, sortOnUpload, setupState, clearState);
        }
    }

    private HeatmapRenderer() {
    }

    public static void render(com.mojang.blaze3d.vertex.PoseStack poseStack, Camera camera, LightPreviewCalculator calculator, float partialTick) {
        if (!calculator.isActive()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return;
        }
        if (LumenConfig.get().hideOnF1 && mc.options.hideGui) {
            return;
        }

        Vec3 camPos = camera.getPosition();
        double camX = camPos.x;
        double camY = camPos.y;
        double camZ = camPos.z;
        double time = (mc.level.getGameTime() + partialTick) * 0.05;
        float unsafePulse = 0.86f + 0.14f * Mth.sin((float) (time * 2.1));
        float previewPulse = 0.85f + 0.15f * Mth.sin((float) (time * 3.0));
        boolean showUnsafe = LumenConfig.get().showUnsafeArea;

        Matrix4f pose = poseStack.last().pose();
        RenderType type = getHeatmapType();
        MultiBufferSource.BufferSource bufferSource = mc.renderBuffers().bufferSource();
        VertexConsumer vc = bufferSource.getBuffer(type);

        renderSurfaceQuads(vc, pose, camX, camY, camZ, calculator.getSurfaceCache(), unsafePulse, showUnsafe);
        if (showUnsafe && LumenConfig.get().showSpawnablePips) {
            renderSpawnablePips(vc, pose, camX, camY, camZ, calculator.getSurfaceCache(), unsafePulse);
        }
        if (LumenConfig.get().contourOutline) {
            renderContourRibbons(vc, pose, camX, camY, camZ, calculator.getSurfaceCache(), calculator.getActiveSource(), previewPulse);
        }
        renderGhostMarkers(vc, pose, camX, camY, camZ, calculator.getGhostLamps(), time);
        renderPreviewMarker(vc, pose, camX, camY, camZ, calculator, previewPulse, time);

        bufferSource.endBatch(type);
    }

    /** Camera-relative helper exposed for large-coordinate precision unit tests. */
    static float toRel(double worldCoord, double camCoord) {
        return (float) (worldCoord - camCoord);
    }

    private static void renderSurfaceQuads(VertexConsumer vc, Matrix4f pose,
                                           double camX, double camY, double camZ,
                                           SurfaceCache cache, float unsafePulse, boolean showUnsafe) {
        int count = cache.getCount();
        for (int i = 0; i < count; i++) {
            byte state = cache.getState(i);
            boolean isUnsafe = state == SurfaceCache.STATE_UNSAFE_CAVE || state == SurfaceCache.STATE_UNSAFE_NIGHT;
            if (isUnsafe && !showUnsafe) {
                continue;
            }
            float pulse = isUnsafe ? unsafePulse : 1.0f;

            float x0 = toRel(cache.getX(i), camX);
            float x1 = toRel(cache.getX(i) + 1.0, camX);
            float z0 = toRel(cache.getZ(i), camZ);
            float z1 = toRel(cache.getZ(i) + 1.0, camZ);
            float y = toRel(cache.getTopY(i) + BASE_SURFACE_OFFSET, camY);

            float a0 = cache.getCornerA(i, 0) * pulse;
            float a1 = cache.getCornerA(i, 1) * pulse;
            float a2 = cache.getCornerA(i, 2) * pulse;
            float a3 = cache.getCornerA(i, 3) * pulse;
            if (a0 <= 0.01f && a1 <= 0.01f && a2 <= 0.01f && a3 <= 0.01f) {
                continue;
            }

            emitVertex(vc, pose, x0, y, z0, cache.getCornerR(i, 0), cache.getCornerG(i, 0), cache.getCornerB(i, 0), a0);
            emitVertex(vc, pose, x0, y, z1, cache.getCornerR(i, 1), cache.getCornerG(i, 1), cache.getCornerB(i, 1), a1);
            emitVertex(vc, pose, x1, y, z1, cache.getCornerR(i, 2), cache.getCornerG(i, 2), cache.getCornerB(i, 2), a2);
            emitVertex(vc, pose, x1, y, z0, cache.getCornerR(i, 3), cache.getCornerG(i, 3), cache.getCornerB(i, 3), a3);
        }
    }

    private static void renderSpawnablePips(VertexConsumer vc, Matrix4f pose,
                                            double camX, double camY, double camZ,
                                            SurfaceCache cache, float pulse) {
        int caveRgb = LightPalette.blend(LightPalette.UNSAFE_CAVE, 0xFFFFFF, 0.14f);
        float cr = ((caveRgb >> 16) & 0xFF) / 255f;
        float cg = ((caveRgb >> 8) & 0xFF) / 255f;
        float cb = (caveRgb & 0xFF) / 255f;

        int nightRgb = LightPalette.blend(LightPalette.UNSAFE_NIGHT_ONLY, 0xFFFFFF, 0.12f);
        float nr = ((nightRgb >> 16) & 0xFF) / 255f;
        float ng = ((nightRgb >> 8) & 0xFF) / 255f;
        float nb = (nightRgb & 0xFF) / 255f;

        int count = cache.getCount();
        for (int i = 0; i < count; i++) {
            byte state = cache.getState(i);
            if (state != SurfaceCache.STATE_UNSAFE_CAVE && state != SurfaceCache.STATE_UNSAFE_NIGHT) {
                continue;
            }
            float avgA = (cache.getCornerA(i, 0) + cache.getCornerA(i, 1)
                    + cache.getCornerA(i, 2) + cache.getCornerA(i, 3)) * 0.25f;
            if (avgA <= 0.02f) {
                continue;
            }

            float cx = toRel(cache.getX(i) + 0.5, camX);
            float cz = toRel(cache.getZ(i) + 0.5, camZ);
            float y = toRel(cache.getTopY(i) + CONTOUR_OFFSET, camY);
            boolean cave = state == SurfaceCache.STATE_UNSAFE_CAVE;
            float s = cave ? 0.145f : 0.120f;
            float a = Math.min(0.94f, avgA * (cave ? 2.6f : 2.3f)) * pulse;

            if (cave) {
                emitFlatDiamond(vc, pose, cx, y, cz, s, cr, cg, cb, a);
            } else {
                emitFlatDiamond(vc, pose, cx, y, cz, s, nr, ng, nb, a);
            }
        }
    }

    private static void emitFlatDiamond(VertexConsumer vc, Matrix4f pose,
                                        float cx, float y, float cz, float s,
                                        float r, float g, float b, float a) {
        emitVertex(vc, pose, cx, y, cz - s, r, g, b, a);
        emitVertex(vc, pose, cx - s, y, cz, r, g, b, a);
        emitVertex(vc, pose, cx, y, cz + s, r, g, b, a);
        emitVertex(vc, pose, cx + s, y, cz, r, g, b, a);
    }

    private static void renderContourRibbons(VertexConsumer vc, Matrix4f pose,
                                             double camX, double camY, double camZ,
                                             SurfaceCache cache, LightSourceInfo activeSource, float pulse) {
        int previewRgb = activeSource != null
                ? LightPalette.blend(LightPalette.toSafeFloorColor(activeSource.rgb()), 0xFFFFFF, 0.25f)
                : LightPalette.SAFE_GREEN;
        int ghostRgb = LightPalette.blend(LightPalette.GHOST_RESCUED, 0xFFFFFF, 0.25f);
        float baseAlpha = Math.min(0.95f, LumenConfig.getOpacity() * 1.75f) * pulse;
        float hw = CONTOUR_HALF_WIDTH;

        int count = cache.getCount();
        for (int i = 0; i < count; i++) {
            byte mask = cache.getContourMask(i);
            if (mask == 0) {
                continue;
            }
            int rgb = cache.getState(i) == SurfaceCache.STATE_RESCUED_BY_GHOST ? ghostRgb : previewRgb;
            float r = ((rgb >> 16) & 0xFF) / 255f;
            float g = ((rgb >> 8) & 0xFF) / 255f;
            float b = (rgb & 0xFF) / 255f;
            float maxCornerA = Math.max(
                    Math.max(cache.getCornerA(i, 0), cache.getCornerA(i, 1)),
                    Math.max(cache.getCornerA(i, 2), cache.getCornerA(i, 3))
            );
            float a = Math.min(baseAlpha, Math.max(0.24f, maxCornerA * 2.4f));
            if (a <= 0.02f) {
                continue;
            }

            float x0 = toRel(cache.getX(i), camX);
            float x1 = toRel(cache.getX(i) + 1.0, camX);
            float z0 = toRel(cache.getZ(i), camZ);
            float z1 = toRel(cache.getZ(i) + 1.0, camZ);
            float y = toRel(cache.getTopY(i) + CONTOUR_OFFSET, camY);

            if ((mask & SurfaceCache.EDGE_NORTH) != 0) {
                emitFlatQuad(vc, pose, x0, x1, y, z0 - hw, z0 + hw, r, g, b, a);
            }
            if ((mask & SurfaceCache.EDGE_SOUTH) != 0) {
                emitFlatQuad(vc, pose, x0, x1, y, z1 - hw, z1 + hw, r, g, b, a);
            }
            if ((mask & SurfaceCache.EDGE_WEST) != 0) {
                emitFlatQuad(vc, pose, x0 - hw, x0 + hw, y, z0, z1, r, g, b, a);
            }
            if ((mask & SurfaceCache.EDGE_EAST) != 0) {
                emitFlatQuad(vc, pose, x1 - hw, x1 + hw, y, z0, z1, r, g, b, a);
            }
        }
    }

    private static void renderPreviewMarker(VertexConsumer vc, Matrix4f pose,
                                            double camX, double camY, double camZ,
                                            LightPreviewCalculator calculator, float pulse, double time) {
        LightSourceInfo src = calculator.getActiveSource();
        if (src == null || !src.canPreviewGain()) {
            return;
        }
        BlockPos pos = src.previewPos();
        boolean zeroGain = LumenConfig.get().showZeroGainHint && calculator.isZeroGain();
        int rgb = zeroGain ? LightPalette.ZERO_GAIN_NEUTRAL : LightPalette.toSafeFloorColor(src.rgb());

        float r = ((rgb >> 16) & 0xFF) / 255f;
        float g = ((rgb >> 8) & 0xFF) / 255f;
        float b = (rgb & 0xFF) / 255f;
        float alpha = (zeroGain ? 0.34f : 0.62f) * pulse;

        float x = toRel(pos.getX() + 0.5, camX);
        float y = toRel(pos.getY() + 0.44 + Mth.sin((float) (time * 3.0)) * 0.03, camY);
        float z = toRel(pos.getZ() + 0.5, camZ);
        float angle = (float) (time * 1.15);

        float coreSize = zeroGain ? 0.11f : 0.15f;
        emitCrystalCore(vc, pose, x, y, z, coreSize, angle, r, g, b, alpha * 0.92f);
        emitCrystalCore(vc, pose, x, y, z, coreSize * 1.55f, -angle * 0.6f, r, g, b, alpha * 0.24f);

        float by = toRel(pos.getY() + 0.022, camY);
        float bx0 = toRel(pos.getX() + 0.14, camX);
        float bx1 = toRel(pos.getX() + 0.86, camX);
        float bz0 = toRel(pos.getZ() + 0.14, camZ);
        float bz1 = toRel(pos.getZ() + 0.86, camZ);
        float arm = 0.19f;
        float t = 0.019f;
        emitCornerBrackets(vc, pose, bx0, bx1, bz0, bz1, by, arm, t, r, g, b, Math.min(0.88f, alpha * 1.15f));
    }

    private static void renderGhostMarkers(VertexConsumer vc, Matrix4f pose,
                                           double camX, double camY, double camZ,
                                           GhostLampManager ghosts, double time) {
        if (ghosts.isEmpty()) {
            return;
        }
        double bob = Mth.sin((float) (time * 2.4)) * 0.035;
        float angle = (float) (time * 0.9);
        for (GhostLampManager.GhostLamp lamp : ghosts.getLamps().values()) {
            BlockPos pos = lamp.pos();
            double dx = (pos.getX() + 0.5) - camX;
            double dy = (pos.getY() + 0.5) - camY;
            double dz = (pos.getZ() + 0.5) - camZ;
            if (dx * dx + dy * dy + dz * dz > MAX_GHOST_RENDER_DIST_SQ) {
                continue;
            }
            int rgb = LightPalette.blend(lamp.rgb(), LightPalette.GHOST_RESCUED, 0.45f);
            float r = ((rgb >> 16) & 0xFF) / 255f;
            float g = ((rgb >> 8) & 0xFF) / 255f;
            float b = (rgb & 0xFF) / 255f;

            float x = (float) dx;
            float y = toRel(pos.getY() + 0.48 + bob, camY);
            float z = (float) dz;

            emitCrystalCore(vc, pose, x, y, z, 0.16f, angle, r, g, b, 0.72f);
            emitCrystalCore(vc, pose, x, y, z, 0.25f, -angle * 0.5f, r, g, b, 0.20f);
            emitCornerBrackets(vc, pose,
                    toRel(pos.getX() + 0.14, camX), toRel(pos.getX() + 0.86, camX),
                    toRel(pos.getZ() + 0.14, camZ), toRel(pos.getZ() + 0.86, camZ),
                    toRel(pos.getY() + 0.025, camY), 0.18f, 0.020f, r, g, b, 0.68f);

            emitVerticalBeam(vc, pose, x, toRel(pos.getY() + 0.025, camY), y - 0.12f, z, 0.014f, r, g, b, 0.30f);
        }
    }

    private static void emitCornerBrackets(VertexConsumer vc, Matrix4f pose,
                                           float x0, float x1, float z0, float z1, float y,
                                           float arm, float t, float r, float g, float b, float a) {
        emitFlatQuad(vc, pose, x0, x0 + arm, y, z0, z0 + t, r, g, b, a);
        emitFlatQuad(vc, pose, x0, x0 + t, y, z0, z0 + arm, r, g, b, a);
        emitFlatQuad(vc, pose, x1 - arm, x1, y, z0, z0 + t, r, g, b, a);
        emitFlatQuad(vc, pose, x1 - t, x1, y, z0, z0 + arm, r, g, b, a);
        emitFlatQuad(vc, pose, x0, x0 + arm, y, z1 - t, z1, r, g, b, a);
        emitFlatQuad(vc, pose, x0, x0 + t, y, z1 - arm, z1, r, g, b, a);
        emitFlatQuad(vc, pose, x1 - arm, x1, y, z1 - t, z1, r, g, b, a);
        emitFlatQuad(vc, pose, x1 - t, x1, y, z1 - arm, z1, r, g, b, a);
    }

    private static void emitCrystalCore(VertexConsumer vc, Matrix4f pose,
                                        float cx, float cy, float cz, float s, float angle,
                                        float r, float g, float b, float a) {
        float h = s * 1.35f;
        float cos = Mth.cos(angle);
        float sin = Mth.sin(angle);

        float[] rx = {
                cx + s * cos,
                cx - s * sin,
                cx - s * cos,
                cx + s * sin
        };
        float[] rz = {
                cz + s * sin,
                cz + s * cos,
                cz - s * sin,
                cz - s * cos
        };

        float topY = cy + h;
        float botY = cy - h;
        float topR = Math.min(1f, r + 0.18f);
        float topG = Math.min(1f, g + 0.18f);
        float topB = Math.min(1f, b + 0.18f);

        for (int i = 0; i < 4; i++) {
            int j = (i + 1) & 3;
            float shade = (i & 1) == 0 ? 1.0f : 0.82f;
            emitVertex(vc, pose, cx, topY, cz, topR, topG, topB, a);
            emitVertex(vc, pose, rx[i], cy, rz[i], r * shade, g * shade, b * shade, a * 0.9f);
            emitVertex(vc, pose, rx[j], cy, rz[j], r * shade, g * shade, b * shade, a * 0.9f);
            emitVertex(vc, pose, cx, topY, cz, topR, topG, topB, a);

            emitVertex(vc, pose, cx, botY, cz, r * 0.72f, g * 0.72f, b * 0.72f, a * 0.72f);
            emitVertex(vc, pose, rx[j], cy, rz[j], r * shade, g * shade, b * shade, a * 0.88f);
            emitVertex(vc, pose, rx[i], cy, rz[i], r * shade, g * shade, b * shade, a * 0.88f);
            emitVertex(vc, pose, cx, botY, cz, r * 0.72f, g * 0.72f, b * 0.72f, a * 0.72f);
        }
    }

    private static void emitVerticalBeam(VertexConsumer vc, Matrix4f pose,
                                         float cx, float y0, float y1, float cz, float hw,
                                         float r, float g, float b, float a) {
        emitVertex(vc, pose, cx - hw, y1, cz, r, g, b, a);
        emitVertex(vc, pose, cx - hw, y0, cz, r, g, b, a * 0.3f);
        emitVertex(vc, pose, cx + hw, y0, cz, r, g, b, a * 0.3f);
        emitVertex(vc, pose, cx + hw, y1, cz, r, g, b, a);

        emitVertex(vc, pose, cx, y1, cz - hw, r, g, b, a);
        emitVertex(vc, pose, cx, y0, cz - hw, r, g, b, a * 0.3f);
        emitVertex(vc, pose, cx, y0, cz + hw, r, g, b, a * 0.3f);
        emitVertex(vc, pose, cx, y1, cz + hw, r, g, b, a);
    }

    private static void emitFlatQuad(VertexConsumer vc, Matrix4f pose,
                                     float x0, float x1, float y, float z0, float z1,
                                     float r, float g, float b, float a) {
        emitVertex(vc, pose, x0, y, z0, r, g, b, a);
        emitVertex(vc, pose, x0, y, z1, r, g, b, a);
        emitVertex(vc, pose, x1, y, z1, r, g, b, a);
        emitVertex(vc, pose, x1, y, z0, r, g, b, a);
    }

    private static void emitVertex(VertexConsumer vc, Matrix4f pose,
                                   float x, float y, float z,
                                   float r, float g, float b, float a) {
        vc.vertex(pose, x, y, z).color(r, g, b, a).endVertex();
    }
}
