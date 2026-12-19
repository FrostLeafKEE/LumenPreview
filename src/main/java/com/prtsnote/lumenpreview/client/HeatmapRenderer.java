package com.prtsnote.lumenpreview.client;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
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
 */
public final class HeatmapRenderer {
    private static final float BASE_SURFACE_OFFSET = 0.008f;
    private static final float CONTOUR_OFFSET = 0.014f;
    private static final float CONTOUR_HALF_WIDTH = 0.030f;

    private static final RenderType HEATMAP_TYPE = CustomRenderTypes.HEATMAP;

    private static final class CustomRenderTypes extends RenderType {
        private static final RenderType HEATMAP = RenderType.create(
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

        private CustomRenderTypes(String name, VertexFormat format, VertexFormat.Mode mode,
                                  int bufferSize, boolean affectsCrumbling, boolean sortOnUpload,
                                  Runnable setupState, Runnable clearState) {
            super(name, format, mode, bufferSize, affectsCrumbling, sortOnUpload, setupState, clearState);
        }
    }

    private HeatmapRenderer() {
    }

    public static void render(PoseStack poseStack, Camera camera, LightPreviewCalculator calculator, float partialTick) {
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
        double time = (mc.level.getGameTime() + partialTick) * 0.05;
        float unsafePulse = 0.86f + 0.14f * Mth.sin((float) (time * 2.1));
        float previewPulse = 0.85f + 0.15f * Mth.sin((float) (time * 3.0));

        poseStack.pushPose();
        poseStack.translate(-camPos.x, -camPos.y, -camPos.z);
        Matrix4f pose = poseStack.last().pose();

        MultiBufferSource.BufferSource bufferSource = mc.renderBuffers().bufferSource();
        VertexConsumer vc = bufferSource.getBuffer(HEATMAP_TYPE);

        renderSurfaceQuads(vc, pose, calculator.getSurfaceCache(), unsafePulse);
        if (LumenConfig.get().showSpawnablePips) {
            renderSpawnablePips(vc, pose, calculator.getSurfaceCache(), unsafePulse);
        }
        if (LumenConfig.get().contourOutline) {
            renderContourRibbons(vc, pose, calculator.getSurfaceCache(), calculator.getActiveSource(), previewPulse);
        }
        renderGhostMarkers(vc, pose, camPos, calculator.getGhostLamps(), time);
        renderPreviewMarker(vc, pose, calculator, previewPulse, time);

        bufferSource.endBatch(HEATMAP_TYPE);
        poseStack.popPose();
    }

    private static void renderSurfaceQuads(VertexConsumer vc, Matrix4f pose, SurfaceCache cache, float unsafePulse) {
        int count = cache.getCount();
        for (int i = 0; i < count; i++) {
            byte state = cache.getState(i);
            float pulse = (state == SurfaceCache.STATE_UNSAFE_CAVE || state == SurfaceCache.STATE_UNSAFE_NIGHT)
                    ? unsafePulse
                    : 1.0f;

            float x0 = cache.getX(i);
            float x1 = x0 + 1f;
            float z0 = cache.getZ(i);
            float z1 = z0 + 1f;
            float y = cache.getTopY(i) + BASE_SURFACE_OFFSET;

            // Corner order matches SurfaceCache: 0=(-X,-Z), 1=(-X,+Z), 2=(+X,+Z), 3=(+X,-Z)
            emitVertex(vc, pose, x0, y, z0, cache.getCornerR(i, 0), cache.getCornerG(i, 0), cache.getCornerB(i, 0), cache.getCornerA(i, 0) * pulse);
            emitVertex(vc, pose, x0, y, z1, cache.getCornerR(i, 1), cache.getCornerG(i, 1), cache.getCornerB(i, 1), cache.getCornerA(i, 1) * pulse);
            emitVertex(vc, pose, x1, y, z1, cache.getCornerR(i, 2), cache.getCornerG(i, 2), cache.getCornerB(i, 2), cache.getCornerA(i, 2) * pulse);
            emitVertex(vc, pose, x1, y, z0, cache.getCornerR(i, 3), cache.getCornerG(i, 3), cache.getCornerB(i, 3), cache.getCornerA(i, 3) * pulse);
        }
    }

    private static void renderSpawnablePips(VertexConsumer vc, Matrix4f pose, SurfaceCache cache, float pulse) {
        // Subtle glowing diamond pip in the center of every block that can STILL spawn mobs.
        // Gives instant shape-based readability (even in pitch-black caves or for colorblind users)
        // without resorting to garish full-block red/yellow X crosses.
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

            float cx = cache.getX(i) + 0.5f;
            float cz = cache.getZ(i) + 0.5f;
            float y = cache.getTopY(i) + CONTOUR_OFFSET;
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

    private static void renderContourRibbons(VertexConsumer vc, Matrix4f pose, SurfaceCache cache,
                                             LightSourceInfo activeSource, float pulse) {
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

            float x0 = cache.getX(i);
            float x1 = x0 + 1f;
            float z0 = cache.getZ(i);
            float z1 = z0 + 1f;
            float y = cache.getTopY(i) + CONTOUR_OFFSET;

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

    private static void renderPreviewMarker(VertexConsumer vc, Matrix4f pose, LightPreviewCalculator calculator,
                                            float pulse, double time) {
        LightSourceInfo src = calculator.getActiveSource();
        if (src == null || src.previewPos() == null) {
            return;
        }
        BlockPos pos = src.previewPos();
        boolean zeroGain = LumenConfig.get().showZeroGainHint && calculator.isZeroGain();
        int rgb = zeroGain ? LightPalette.ZERO_GAIN_NEUTRAL : LightPalette.toSafeFloorColor(src.rgb());

        float r = ((rgb >> 16) & 0xFF) / 255f;
        float g = ((rgb >> 8) & 0xFF) / 255f;
        float b = (rgb & 0xFF) / 255f;
        float alpha = (zeroGain ? 0.34f : 0.62f) * pulse;

        float x = pos.getX() + 0.5f;
        float y = pos.getY() + 0.44f + Mth.sin((float) (time * 3.0)) * 0.03f;
        float z = pos.getZ() + 0.5f;
        float angle = (float) (time * 1.15);

        // Soft rotating diamond crystal core + whisper-soft outer aura shell
        float coreSize = zeroGain ? 0.11f : 0.15f;
        emitCrystalCore(vc, pose, x, y, z, coreSize, angle, r, g, b, alpha * 0.92f);
        emitCrystalCore(vc, pose, x, y, z, coreSize * 1.55f, -angle * 0.6f, r, g, b, alpha * 0.24f);

        // Minimal corner brackets around base of placement cell
        float by = pos.getY() + 0.022f;
        float bx0 = pos.getX() + 0.14f;
        float bx1 = pos.getX() + 0.86f;
        float bz0 = pos.getZ() + 0.14f;
        float bz1 = pos.getZ() + 0.86f;
        float arm = 0.19f;
        float t = 0.019f;
        emitCornerBrackets(vc, pose, bx0, bx1, bz0, bz1, by, arm, t, r, g, b, Math.min(0.88f, alpha * 1.15f));
    }

    private static final double MAX_GHOST_RENDER_DIST_SQ = 64.0 * 64.0;

    private static void renderGhostMarkers(VertexConsumer vc, Matrix4f pose, Vec3 camPos,
                                           GhostLampManager ghosts, double time) {
        if (ghosts.isEmpty()) {
            return;
        }
        float bob = Mth.sin((float) (time * 2.4)) * 0.035f;
        float angle = (float) (time * 0.9);
        for (GhostLampManager.GhostLamp lamp : ghosts.getLamps().values()) {
            BlockPos pos = lamp.pos();
            double dx = (pos.getX() + 0.5) - camPos.x;
            double dy = (pos.getY() + 0.5) - camPos.y;
            double dz = (pos.getZ() + 0.5) - camPos.z;
            if (dx * dx + dy * dy + dz * dz > MAX_GHOST_RENDER_DIST_SQ) {
                continue;
            }
            int rgb = LightPalette.blend(lamp.rgb(), LightPalette.GHOST_RESCUED, 0.45f);
            float r = ((rgb >> 16) & 0xFF) / 255f;
            float g = ((rgb >> 8) & 0xFF) / 255f;
            float b = (rgb & 0xFF) / 255f;

            float x = pos.getX() + 0.5f;
            float y = pos.getY() + 0.48f + bob;
            float z = pos.getZ() + 0.5f;

            emitCrystalCore(vc, pose, x, y, z, 0.16f, angle, r, g, b, 0.72f);
            emitCrystalCore(vc, pose, x, y, z, 0.25f, -angle * 0.5f, r, g, b, 0.20f);
            emitCornerBrackets(vc, pose,
                    pos.getX() + 0.14f, pos.getX() + 0.86f,
                    pos.getZ() + 0.14f, pos.getZ() + 0.86f,
                    pos.getY() + 0.025f, 0.18f, 0.020f, r, g, b, 0.68f);

            // Delicate vertical stem from base to core
            float stemHalf = 0.014f;
            emitVerticalBeam(vc, pose, x, pos.getY() + 0.025f, y - 0.12f, z, stemHalf, r, g, b, 0.30f);
        }
    }

    private static void emitCornerBrackets(VertexConsumer vc, Matrix4f pose,
                                           float x0, float x1, float z0, float z1, float y,
                                           float arm, float t, float r, float g, float b, float a) {
        // (-X, -Z)
        emitFlatQuad(vc, pose, x0, x0 + arm, y, z0, z0 + t, r, g, b, a);
        emitFlatQuad(vc, pose, x0, x0 + t, y, z0, z0 + arm, r, g, b, a);
        // (+X, -Z)
        emitFlatQuad(vc, pose, x1 - arm, x1, y, z0, z0 + t, r, g, b, a);
        emitFlatQuad(vc, pose, x1 - t, x1, y, z0, z0 + arm, r, g, b, a);
        // (-X, +Z)
        emitFlatQuad(vc, pose, x0, x0 + arm, y, z1 - t, z1, r, g, b, a);
        emitFlatQuad(vc, pose, x0, x0 + t, y, z1 - arm, z1, r, g, b, a);
        // (+X, +Z)
        emitFlatQuad(vc, pose, x1 - arm, x1, y, z1 - t, z1, r, g, b, a);
        emitFlatQuad(vc, pose, x1 - t, x1, y, z1 - arm, z1, r, g, b, a);
    }

    private static void emitCrystalCore(VertexConsumer vc, Matrix4f pose,
                                        float cx, float cy, float cz, float s, float angle,
                                        float r, float g, float b, float a) {
        // Rotating octahedron rendered as degenerate quads (4 triangles top + 4 triangles bottom)
        // for zero extra RenderType switches and a delicate floating lantern aesthetic.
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
            // Upper facet
            emitVertex(vc, pose, cx, topY, cz, topR, topG, topB, a);
            emitVertex(vc, pose, rx[i], cy, rz[i], r * shade, g * shade, b * shade, a * 0.9f);
            emitVertex(vc, pose, rx[j], cy, rz[j], r * shade, g * shade, b * shade, a * 0.9f);
            emitVertex(vc, pose, cx, topY, cz, topR, topG, topB, a);
            // Lower facet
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
