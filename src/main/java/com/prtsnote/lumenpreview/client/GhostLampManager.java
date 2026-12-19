package com.prtsnote.lumenpreview.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.prtsnote.lumenpreview.LumenPreviewMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.storage.LevelResource;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tracks client-side pinned "ghost lamps" for multi-lamp lighting planning.
 * Zero network packets; lamps automatically clear when the player places a real light there.
 * Supports optional local per-world/server JSON persistence.
 */
public final class GhostLampManager {
    private static final int MAX_GHOST_LAMPS = 64;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path STORE_DIR = FabricLoader.getInstance().getConfigDir().resolve("lumenpreview_ghosts");
    private static final Type SAVED_LIST_TYPE = new TypeToken<List<SavedLamp>>() {
    }.getType();

    public record GhostLamp(BlockPos pos, int emission, int rgb) {
    }

    private static final class SavedLamp {
        int x;
        int y;
        int z;
        int emission;
        int rgb;

        SavedLamp() {
        }

        SavedLamp(GhostLamp lamp) {
            this.x = lamp.pos().getX();
            this.y = lamp.pos().getY();
            this.z = lamp.pos().getZ();
            this.emission = lamp.emission();
            this.rgb = lamp.rgb();
        }
    }

    private final Map<BlockPos, GhostLamp> lamps = new LinkedHashMap<>();
    private final List<LightPropagationEngine.LightSourcePoint> lightPoints = new ArrayList<>();
    private String currentScopeKey;
    private int version = 1;

    public int getVersion() {
        return version;
    }

    public int count() {
        return lamps.size();
    }

    public boolean isEmpty() {
        return lamps.isEmpty();
    }

    public boolean contains(BlockPos pos) {
        return pos != null && lamps.containsKey(pos);
    }

    public Map<BlockPos, GhostLamp> getLamps() {
        return Collections.unmodifiableMap(lamps);
    }

    public List<LightPropagationEngine.LightSourcePoint> getLightPoints() {
        return lightPoints;
    }

    public void checkDimension(ClientLevel level) {
        if (level == null) {
            flushAndResetMemory();
            return;
        }
        String scopeKey = buildScopeKey(level);
        if (!scopeKey.equals(currentScopeKey)) {
            if (currentScopeKey != null && LumenConfig.get().persistGhostLamps) {
                saveToDisk(currentScopeKey);
            }
            currentScopeKey = scopeKey;
            lamps.clear();
            lightPoints.clear();
            if (LumenConfig.get().persistGhostLamps) {
                loadFromDisk(scopeKey);
            }
            version++;
        }
    }

    /**
     * Toggles a ghost lamp at the given position.
     * @return true if pinned, false if unpinned.
     */
    public boolean toggle(BlockPos pos, int emission, int rgb) {
        BlockPos immutable = pos.immutable();
        boolean pinned;
        if (lamps.remove(immutable) != null) {
            pinned = false;
        } else {
            if (lamps.size() >= MAX_GHOST_LAMPS) {
                BlockPos oldest = lamps.keySet().iterator().next();
                lamps.remove(oldest);
            }
            lamps.put(immutable, new GhostLamp(immutable, Math.max(1, Math.min(15, emission)), rgb));
            pinned = true;
        }
        rebuildPointList();
        saveIfEnabled();
        return pinned;
    }

    public int clear() {
        int removed = lamps.size();
        if (removed > 0) {
            lamps.clear();
            lightPoints.clear();
            version++;
            saveIfEnabled();
        }
        return removed;
    }

    public void flushAndResetMemory() {
        if (currentScopeKey != null && LumenConfig.get().persistGhostLamps) {
            saveToDisk(currentScopeKey);
        }
        currentScopeKey = null;
        lamps.clear();
        lightPoints.clear();
        version++;
    }

    /**
     * Removes any ghost lamp where the player has placed a real light-emitting block.
     * @return true if any ghost lamp was auto-removed.
     */
    public boolean prunePlacedLamps(ClientLevel level) {
        if (lamps.isEmpty() || level == null) {
            return false;
        }
        boolean changed = false;
        var it = lamps.entrySet().iterator();
        while (it.hasNext()) {
            BlockPos pos = it.next().getKey();
            if (!level.hasChunkAt(pos)) {
                continue;
            }
            if (level.getBlockState(pos).getLightEmission() > 0) {
                it.remove();
                changed = true;
            }
        }
        if (changed) {
            rebuildPointList();
            saveIfEnabled();
        }
        return changed;
    }

    private void rebuildPointList() {
        lightPoints.clear();
        for (GhostLamp lamp : lamps.values()) {
            lightPoints.add(new LightPropagationEngine.LightSourcePoint(
                    lamp.pos().getX(), lamp.pos().getY(), lamp.pos().getZ(), lamp.emission()
            ));
        }
        version++;
    }

    private void saveIfEnabled() {
        if (currentScopeKey != null && LumenConfig.get().persistGhostLamps) {
            saveToDisk(currentScopeKey);
        }
    }

    private void saveToDisk(String scopeKey) {
        try {
            Path file = scopeFile(scopeKey);
            if (lamps.isEmpty()) {
                Files.deleteIfExists(file);
                return;
            }
            Files.createDirectories(STORE_DIR);
            List<SavedLamp> list = new ArrayList<>(lamps.size());
            for (GhostLamp lamp : lamps.values()) {
                list.add(new SavedLamp(lamp));
            }
            try (Writer writer = Files.newBufferedWriter(file)) {
                GSON.toJson(list, writer);
            }
        } catch (IOException e) {
            LumenPreviewMod.LOGGER.warn("Failed to save ghost lamps for {}", scopeKey, e);
        }
    }

    private void loadFromDisk(String scopeKey) {
        Path file = scopeFile(scopeKey);
        if (!Files.exists(file)) {
            return;
        }
        try (Reader reader = Files.newBufferedReader(file)) {
            List<SavedLamp> list = GSON.fromJson(reader, SAVED_LIST_TYPE);
            if (list == null) {
                return;
            }
            int added = 0;
            for (SavedLamp saved : list) {
                if (saved == null || added >= MAX_GHOST_LAMPS) {
                    continue;
                }
                BlockPos pos = new BlockPos(saved.x, saved.y, saved.z);
                lamps.put(pos, new GhostLamp(pos, Math.max(1, Math.min(15, saved.emission)), saved.rgb));
                lightPoints.add(new LightPropagationEngine.LightSourcePoint(
                        pos.getX(), pos.getY(), pos.getZ(), Math.max(1, Math.min(15, saved.emission))
                ));
                added++;
            }
        } catch (Exception e) {
            LumenPreviewMod.LOGGER.warn("Failed to load ghost lamps for {}", scopeKey, e);
        }
    }

    private static Path scopeFile(String scopeKey) {
        return STORE_DIR.resolve(sanitize(scopeKey) + ".json");
    }

    private static String buildScopeKey(ClientLevel level) {
        Minecraft mc = Minecraft.getInstance();
        String worldId;
        IntegratedServer singleplayer = mc.getSingleplayerServer();
        if (singleplayer != null) {
            String folder = singleplayer.getWorldPath(LevelResource.ROOT).getParent().getFileName().toString();
            worldId = "sp_" + folder;
        } else {
            ServerData server = mc.getCurrentServer();
            worldId = server != null ? "mp_" + server.ip : "unknown";
        }
        return worldId + "__" + level.dimension().location().toString();
    }

    private static String sanitize(String input) {
        return input.replaceAll("[^a-zA-Z0-9._-]", "_");
    }
}
