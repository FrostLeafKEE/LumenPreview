package com.prtsnote.lumenpreview.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;

/**
 * Minimal, low-noise coverage gain & status badge next to the crosshair.
 * Distinguishes: real safe, planned safe, incomplete chunk scan ("?"), and no spawnable surfaces ("-").
 */
public final class CoverageHudOverlay {
    private CoverageHudOverlay() {
    }

    public static void render(GuiGraphics graphics, int screenWidth, int screenHeight,
                              LightPreviewCalculator calculator) {
        if (!LumenConfig.get().showCoverageHud || !calculator.isActive()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.options.hideGui || mc.screen != null) {
            return;
        }

        LightSourceInfo src = calculator.getActiveSource();
        int ghostCount = calculator.getGhostLamps().count();
        int unsafeCave = calculator.getRemainingUnsafeCaveCount();
        int unsafeNight = calculator.getRemainingUnsafeNightCount();
        int unsafeTotal = unsafeCave + unsafeNight;
        boolean hasCandidate = src != null && src.canPreviewGain();
        boolean holdingLight = src != null;
        if (!holdingLight && !LumenConfig.get().showHudWithoutLight) {
            return;
        }
        if (!hasCandidate && ghostCount == 0 && unsafeTotal == 0
                && !calculator.isIncompleteScan() && calculator.getEvaluatedSurfaceCount() == 0) {
            return;
        }

        Font font = mc.font;
        int x = screenWidth / 2 + 10;
        int y = screenHeight / 2 + 8;

        if (hasCandidate) {
            int gain = calculator.getRescuedByPreviewCount();
            boolean zero = gain == 0;
            int accentRgb = zero ? LightPalette.ZERO_GAIN_NEUTRAL : LightPalette.toSafeFloorColor(src.rgb());
            String label = "+" + gain;

            int dotColor = 0xEE000000 | accentRgb;
            int textColor = zero ? 0xFFB0BAC2 : (0xFF000000 | LightPalette.blend(accentRgb, 0xFFFFFF, 0.30f));
            int pillWidth = 10 + font.width(label) + 4;
            int pillHeight = 11;

            graphics.fill(x - 2, y - 1, x + pillWidth, y + pillHeight, 0x8A14181C);
            graphics.fill(x + 1, y + 3, x + 5, y + 7, dotColor);
            graphics.drawString(font, label, x + 8, y + 1, textColor, false);

            x += pillWidth + 3;
        }

        if (LumenConfig.get().showUnsafeArea && (hasCandidate || unsafeTotal > 0 || calculator.isIncompleteScan())) {
            if (unsafeCave > 0) {
                x = drawDiamondPill(graphics, font, x, y, LightPalette.UNSAFE_CAVE, String.valueOf(unsafeCave));
            }
            if (unsafeNight > 0) {
                x = drawDiamondPill(graphics, font, x, y, LightPalette.UNSAFE_NIGHT_ONLY, String.valueOf(unsafeNight));
            }
            if (calculator.isIncompleteScan()) {
                String warn = "?";
                int pillWidth = font.width(warn) + 6;
                graphics.fill(x - 2, y - 1, x + pillWidth, y + 11, 0x8A14181C);
                graphics.drawString(font, warn, x + 2, y + 1, 0xFFF5C86A, false);
                x += pillWidth + 3;
            } else if (unsafeTotal == 0) {
                if (calculator.getEvaluatedSurfaceCount() == 0) {
                    String empty = "-";
                    int pillWidth = font.width(empty) + 6;
                    graphics.fill(x - 2, y - 1, x + pillWidth, y + 11, 0x8A14181C);
                    graphics.drawString(font, empty, x + 2, y + 1, 0xFF9EABB5, false);
                    x += pillWidth + 3;
                } else {
                    boolean plannedOnly = calculator.getRescuedByPreviewCount() > 0
                            || calculator.getRescuedByGhostCount() > 0;
                    int checkColor = plannedOnly ? 0xFF4FD8E8 : 0xFF5CE69C;
                    int pillWidth = 10;
                    graphics.fill(x - 2, y - 1, x + pillWidth, y + 11, 0x8A14181C);
                    graphics.fill(x + 1, y + 5, x + 2, y + 6, checkColor);
                    graphics.fill(x + 2, y + 6, x + 3, y + 7, checkColor);
                    graphics.fill(x + 3, y + 5, x + 4, y + 6, checkColor);
                    graphics.fill(x + 4, y + 4, x + 5, y + 5, checkColor);
                    graphics.fill(x + 5, y + 3, x + 6, y + 4, checkColor);
                    graphics.fill(x + 6, y + 2, x + 7, y + 3, checkColor);
                    x += pillWidth + 3;
                }
            }
        }

        if (ghostCount > 0) {
            drawDiamondPill(graphics, font, x, y, LightPalette.GHOST_RESCUED, String.valueOf(ghostCount));
        }
    }

    private static int drawDiamondPill(GuiGraphics graphics, Font font, int x, int y, int rgb, String label) {
        int pipColor = 0xF0000000 | rgb;
        int textColor = 0xFF000000 | LightPalette.blend(rgb, 0xFFFFFF, 0.30f);
        int pillWidth = 10 + font.width(label) + 4;
        graphics.fill(x - 2, y - 1, x + pillWidth, y + 11, 0x8A14181C);
        graphics.fill(x + 3, y + 2, x + 4, y + 3, pipColor);
        graphics.fill(x + 2, y + 3, x + 5, y + 6, pipColor);
        graphics.fill(x + 3, y + 6, x + 4, y + 7, pipColor);
        graphics.drawString(font, label, x + 7, y + 1, textColor, false);
        return x + pillWidth + 3;
    }
}
