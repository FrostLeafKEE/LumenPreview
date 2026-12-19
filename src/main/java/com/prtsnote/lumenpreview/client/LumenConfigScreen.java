package com.prtsnote.lumenpreview.client;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Zero-dependency native Forge/Vanilla configuration screen accessible from Mods -> Config.
 * Every control updates the live preview immediately and writes JSON on Done.
 */
public final class LumenConfigScreen extends Screen {
    private static final int COL_WIDTH = 152;
    private static final int ROW_HEIGHT = 24;
    private static final int COL_GAP = 8;

    private final Screen parent;

    public LumenConfigScreen(Screen parent) {
        super(Component.translatable("config.lumenpreview.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        clearWidgets();
        LumenConfig.Data cfg = LumenConfig.get();

        int leftX = this.width / 2 - COL_WIDTH - COL_GAP / 2;
        int rightX = this.width / 2 + COL_GAP / 2;
        int topY = Math.max(28, this.height / 2 - 96);

        // Row 1: Mode | Spawn Light Threshold (0 vs 7)
        addRenderableWidget(CycleButton.<LumenConfig.PreviewMode>builder(mode -> Component.translatable(modeKey(mode)))
                .withValues(LumenConfig.PreviewMode.values())
                .withInitialValue(cfg.mode)
                .create(leftX, topY, COL_WIDTH, 20, Component.translatable("config.lumenpreview.mode"), (btn, val) -> {
                    cfg.mode = val;
                    markDirty();
                }));

        int initialThreshold = cfg.spawnLightThreshold;
        java.util.List<Integer> thresholdChoices = new java.util.ArrayList<>(java.util.List.of(0, 7));
        if (!thresholdChoices.contains(initialThreshold)) {
            thresholdChoices.add(initialThreshold);
        }
        addRenderableWidget(CycleButton.<Integer>builder(th ->
                        Component.literal(th == 0 ? "0 (1.18+)" : (th == 7 ? "7 (Legacy)" : String.valueOf(th))))
                .withValues(thresholdChoices)
                .withInitialValue(initialThreshold)
                .create(rightX, topY, COL_WIDTH, 20, Component.translatable("config.lumenpreview.threshold"), (btn, val) -> {
                    cfg.spawnLightThreshold = val;
                    markDirty();
                }));

        // Row 2: Opacity slider | Preview Radius slider
        int row2 = topY + ROW_HEIGHT;
        addRenderableWidget(new FloatSlider(leftX, row2, COL_WIDTH, 20, 0.10, 0.85, cfg.opacity,
                v -> Component.translatable("config.lumenpreview.opacity", Math.round(v * 100) + "%"),
                v -> {
                    cfg.opacity = v.floatValue();
                    markDirty();
                }));

        addRenderableWidget(new IntSlider(rightX, row2, COL_WIDTH, 20, 4, LightPropagationEngine.MAX_RADIUS,
                LumenConfig.getPreviewRadius(),
                v -> Component.translatable("config.lumenpreview.radius", v),
                v -> {
                    cfg.previewRadius = v;
                    markDirty();
                }));

        // Row 3: Vertical Scan Range slider | Color Style toggle
        int row3 = topY + ROW_HEIGHT * 2;
        addRenderableWidget(new IntSlider(leftX, row3, COL_WIDTH, 20, 2, 12,
                LumenConfig.getVerticalScanRange(),
                v -> Component.translatable("config.lumenpreview.vertical_range", v),
                v -> {
                    cfg.verticalScanRange = v;
                    markDirty();
                }));

        addRenderableWidget(CycleButton.booleanBuilder(
                        Component.translatable("config.lumenpreview.color.lamp"),
                        Component.translatable("config.lumenpreview.color.semantic"))
                .withInitialValue(cfg.dynamicColorTemperature)
                .create(rightX, row3, COL_WIDTH, 20, Component.translatable("config.lumenpreview.color_style"), (btn, val) -> {
                    cfg.dynamicColorTemperature = val;
                    markDirty();
                }));

        // Row 4: Show Unsafe Area | Show Spawnable Diamond Pips
        int row4 = topY + ROW_HEIGHT * 3;
        addRenderableWidget(CycleButton.onOffBuilder(cfg.showUnsafeArea)
                .create(leftX, row4, COL_WIDTH, 20, Component.translatable("config.lumenpreview.show_unsafe"), (btn, val) -> {
                    cfg.showUnsafeArea = val;
                    markDirty();
                }));

        addRenderableWidget(CycleButton.onOffBuilder(cfg.showSpawnablePips)
                .create(rightX, row4, COL_WIDTH, 20, Component.translatable("config.lumenpreview.show_pips"), (btn, val) -> {
                    cfg.showSpawnablePips = val;
                    markDirty();
                }));

        // Row 5: Distinguish Night-Only | Contour Outlines
        int row5 = topY + ROW_HEIGHT * 4;
        addRenderableWidget(CycleButton.onOffBuilder(cfg.distinguishDaySafe)
                .create(leftX, row5, COL_WIDTH, 20, Component.translatable("config.lumenpreview.distinguish_sky"), (btn, val) -> {
                    cfg.distinguishDaySafe = val;
                    markDirty();
                }));

        addRenderableWidget(CycleButton.onOffBuilder(cfg.contourOutline)
                .create(rightX, row5, COL_WIDTH, 20, Component.translatable("config.lumenpreview.contours"), (btn, val) -> {
                    cfg.contourOutline = val;
                    markDirty();
                }));

        // Row 6: Coverage HUD | Persist Ghost Lamps
        int row6 = topY + ROW_HEIGHT * 5;
        addRenderableWidget(CycleButton.onOffBuilder(cfg.showCoverageHud)
                .create(leftX, row6, COL_WIDTH, 20, Component.translatable("config.lumenpreview.hud"), (btn, val) -> {
                    cfg.showCoverageHud = val;
                    markDirty();
                }));

        addRenderableWidget(CycleButton.onOffBuilder(cfg.persistGhostLamps)
                .create(rightX, row6, COL_WIDTH, 20, Component.translatable("config.lumenpreview.persist_ghosts"), (btn, val) -> {
                    cfg.persistGhostLamps = val;
                    markDirty();
                }));

        // Footer: Import Legacy (if pending) | Reset | Done
        int footerY = row6 + ROW_HEIGHT + 8;
        GhostLampManager ghosts = LumenClientEvents.getCalculator().getGhostLamps();
        if (ghosts.hasPendingLegacyImport()) {
            addRenderableWidget(Button.builder(Component.translatable("config.lumenpreview.import_legacy"), btn -> {
                if (ghosts.importPendingLegacy()) {
                    markDirty();
                    init();
                }
            }).bounds(leftX, row6 + ROW_HEIGHT + 4, COL_WIDTH * 2 + COL_GAP, 18).build());
            footerY = row6 + ROW_HEIGHT + 26;
        }
        addRenderableWidget(Button.builder(Component.translatable("config.lumenpreview.reset"), btn -> {
            LumenConfig.Data defaults = new LumenConfig.Data();
            cfg.mode = defaults.mode;
            cfg.spawnLightThreshold = defaults.spawnLightThreshold;
            cfg.previewRadius = defaults.previewRadius;
            cfg.verticalScanRange = defaults.verticalScanRange;
            cfg.opacity = defaults.opacity;
            cfg.showUnsafeArea = defaults.showUnsafeArea;
            cfg.showSpawnablePips = defaults.showSpawnablePips;
            cfg.distinguishDaySafe = defaults.distinguishDaySafe;
            cfg.showZeroGainHint = defaults.showZeroGainHint;
            cfg.showCoverageHud = defaults.showCoverageHud;
            cfg.showHudWithoutLight = defaults.showHudWithoutLight;
            cfg.persistGhostLamps = defaults.persistGhostLamps;
            cfg.dynamicColorTemperature = defaults.dynamicColorTemperature;
            cfg.contourOutline = defaults.contourOutline;
            cfg.hideOnF1 = defaults.hideOnF1;
            cfg.refreshIntervalTicks = defaults.refreshIntervalTicks;
            cfg.dimensionThresholds = new java.util.LinkedHashMap<>(defaults.dimensionThresholds);
            markDirty();
            init();
        }).bounds(leftX, footerY, COL_WIDTH, 20).build());

        addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, btn -> onClose())
                .bounds(rightX, footerY, COL_WIDTH, 20).build());
    }

    @Override
    public void onClose() {
        LumenConfig.markModifiedAndSave();
        LumenClientEvents.getCalculator().markDirty();
        if (this.minecraft != null) {
            this.minecraft.setScreen(parent);
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        // Screen.render in 1.21.1 already invokes renderBackground; draw title after so it stays on top.
        super.render(graphics, mouseX, mouseY, partialTick);
        graphics.drawCenteredString(this.font, this.title, this.width / 2, 12, 0xFFFFFF);
    }

    private static void markDirty() {
        LumenConfig.notifyChanged();
        LumenClientEvents.getCalculator().markDirty();
    }

    private static String modeKey(LumenConfig.PreviewMode mode) {
        return switch (mode) {
            case AUTO -> "config.lumenpreview.mode.auto";
            case ALWAYS_ON -> "config.lumenpreview.mode.always_on";
            case OFF -> "config.lumenpreview.mode.off";
        };
    }

    private static final class FloatSlider extends AbstractSliderButton {
        private final double min;
        private final double max;
        private final Function<Double, Component> labelFactory;
        private final Consumer<Double> onChange;

        FloatSlider(int x, int y, int width, int height, double min, double max, double initial,
                    Function<Double, Component> labelFactory, Consumer<Double> onChange) {
            super(x, y, width, height, Component.empty(), (initial - min) / (max - min));
            this.min = min;
            this.max = max;
            this.labelFactory = labelFactory;
            this.onChange = onChange;
            updateMessage();
        }

        @Override
        protected void updateMessage() {
            setMessage(labelFactory.apply(min + value * (max - min)));
        }

        @Override
        protected void applyValue() {
            onChange.accept(min + value * (max - min));
        }
    }

    private static final class IntSlider extends AbstractSliderButton {
        private final int min;
        private final int max;
        private final Function<Integer, Component> labelFactory;
        private final Consumer<Integer> onChange;

        IntSlider(int x, int y, int width, int height, int min, int max, int initial,
                  Function<Integer, Component> labelFactory, Consumer<Integer> onChange) {
            super(x, y, width, height, Component.empty(), (initial - min) / (double) Math.max(1, max - min));
            this.min = min;
            this.max = max;
            this.labelFactory = labelFactory;
            this.onChange = onChange;
            updateMessage();
        }

        private int currentInt() {
            return Math.max(min, Math.min(max, (int) Math.round(min + value * (max - min))));
        }

        @Override
        protected void updateMessage() {
            setMessage(labelFactory.apply(currentInt()));
        }

        @Override
        protected void applyValue() {
            onChange.accept(currentInt());
        }
    }
}
