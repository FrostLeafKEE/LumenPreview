package com.prtsnote.lumenpreview.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.prtsnote.lumenpreview.LumenPreviewMod;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

public final class LumenConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static Path configPath;

    private static Path getConfigPath() {
        if (configPath == null) {
            configPath = FabricLoader.getInstance().getConfigDir().resolve("lumenpreview.json");
        }
        return configPath;
    }

    private static Data data = new Data();
    private static int version = 1;

    private LumenConfig() {
    }

    public enum PreviewMode {
        AUTO,
        ALWAYS_ON,
        OFF;

        public PreviewMode next() {
            return switch (this) {
                case AUTO -> ALWAYS_ON;
                case ALWAYS_ON -> OFF;
                case OFF -> AUTO;
            };
        }

        public String translationKey() {
            return switch (this) {
                case AUTO -> "message.lumenpreview.mode.auto";
                case ALWAYS_ON -> "message.lumenpreview.mode.always_on";
                case OFF -> "message.lumenpreview.mode.off";
            };
        }
    }

    public static final class Data {
        public PreviewMode mode = PreviewMode.AUTO;
        /**
         * Maximum block light level considered spawnable (inclusive).
         * MC 1.18+: 0 means blockLight == 0 can spawn and >= 1 is safe.
         * Legacy / custom mods: set to 7 so 0..7 can spawn and >= 8 is safe.
         */
        public int spawnLightThreshold = 0;
        public int previewRadius = 16;
        /** Vertical half-range scanned above and below the preview center (default 5 -> 11 layers). */
        public int verticalScanRange = 5;
        public float opacity = 0.55f;
        public boolean showUnsafeArea = true;
        public boolean showSpawnablePips = true;
        public boolean distinguishDaySafe = true;
        public boolean showZeroGainHint = true;
        public boolean showCoverageHud = true;
        public boolean showHudWithoutLight = false;
        public boolean persistGhostLamps = true;
        /**
         * false (default): unmistakable semantic traffic-light colors
         * (Emerald = Safe, Yellow = Night Spawn, Red = Always Spawn, Cyan = Ghost Plan).
         * true: tint safe preview film by held lamp color temperature.
         */
        public boolean dynamicColorTemperature = false;
        public boolean contourOutline = true;
        public boolean hideOnF1 = true;
        public int refreshIntervalTicks = 25;
        /**
         * Optional per-dimension overrides for spawnLightThreshold (e.g. "minecraft:the_nether": 11).
         * Left empty by default so overworld-style torch planning works predictably everywhere,
         * while users can opt into stricter Nether/modded rules.
         */
        public Map<String, Integer> dimensionThresholds = new LinkedHashMap<>();
    }

    public static Data get() {
        return data;
    }

    public static int getVersion() {
        return version;
    }

    public static int getSpawnThresholdForDimension(String dimensionId) {
        if (dimensionId != null && data.dimensionThresholds != null) {
            Integer override = data.dimensionThresholds.get(dimensionId);
            if (override != null) {
                return clampInt(override, 0, 14);
            }
        }
        return clampInt(data.spawnLightThreshold, 0, 14);
    }

    public static int getPreviewRadius() {
        return clampInt(data.previewRadius, 4, LightPropagationEngine.MAX_RADIUS);
    }

    public static int getVerticalScanRange() {
        return clampInt(data.verticalScanRange, 2, 12);
    }

    public static float getOpacity() {
        return clampFloat(data.opacity, 0.05f, 0.85f);
    }

    public static int getRefreshIntervalTicks() {
        return clampInt(data.refreshIntervalTicks, 2, 100);
    }

    public static void markModifiedAndSave() {
        sanitize();
        version++;
        save();
    }

    public static void notifyChanged() {
        sanitize();
        version++;
    }

    public static PreviewMode cycleMode() {
        data.mode = data.mode.next();
        version++;
        save();
        return data.mode;
    }

    public static void load() {
        Path path = getConfigPath();
        if (!Files.exists(path)) {
            data = new Data();
            sanitize();
            save();
            version++;
            return;
        }
        try (Reader reader = Files.newBufferedReader(path)) {
            Data loaded = GSON.fromJson(reader, Data.class);
            data = loaded != null ? loaded : new Data();
        } catch (Exception e) {
            LumenPreviewMod.LOGGER.warn("Failed to read {}, using defaults.", path, e);
            data = new Data();
        }
        sanitize();
        version++;
    }

    public static void save() {
        Path path = getConfigPath();
        try {
            Files.createDirectories(path.getParent());
            try (Writer writer = Files.newBufferedWriter(path)) {
                GSON.toJson(data, writer);
            }
        } catch (IOException e) {
            LumenPreviewMod.LOGGER.warn("Failed to save {}", path, e);
        }
    }

    private static void sanitize() {
        if (data.mode == null) {
            data.mode = PreviewMode.AUTO;
        }
        data.spawnLightThreshold = clampInt(data.spawnLightThreshold, 0, 14);
        data.previewRadius = clampInt(data.previewRadius, 4, LightPropagationEngine.MAX_RADIUS);
        data.verticalScanRange = clampInt(data.verticalScanRange, 2, 12);
        data.opacity = clampFloat(data.opacity, 0.05f, 0.85f);
        data.refreshIntervalTicks = clampInt(data.refreshIntervalTicks, 2, 100);
        if (data.dimensionThresholds == null) {
            data.dimensionThresholds = new LinkedHashMap<>();
        }
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static float clampFloat(float value, float min, float max) {
        if (Float.isNaN(value) || Float.isInfinite(value)) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
    }
}
