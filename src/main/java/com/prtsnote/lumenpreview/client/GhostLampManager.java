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
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tracks client-side pinned "ghost lamps" for multi-lamp lighting planning.
 * Zero network packets; lamps automatically clear when the player places a real light there.
 *
 * Uses SHA-256 scope digests to prevent CJK/non-ASCII world name collisions, tracks explicit
 * load state so corrupt JSON files are NEVER overwritten or deleted, and writes atomically.
 */
public final class GhostLampManager {
    private static final int MAX_GHOST_LAMPS = 64;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type SAVED_LIST_TYPE = new TypeToken<List<SavedLamp>>() {
    }.getType();

    private static Path defaultStoreDir() {
        return FabricLoader.getInstance().getConfigDir().resolve("lumenpreview_ghosts");
    }

    public enum LoadState {
        UNLOADED,
        LOADED,
        LOAD_FAILED
    }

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
    private final Path storeDir;

    private String currentScopeKey;
    private LoadState loadState = LoadState.UNLOADED;
    private boolean dirtyToSave = false;
    private int version = 1;

    public GhostLampManager() {
        this(defaultStoreDir());
    }

    GhostLampManager(Path storeDir) {
        this.storeDir = storeDir;
    }

    public int getVersion() {
        return version;
    }

    public LoadState getLoadState() {
        return loadState;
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
            switchScope(scopeKey);
        }
    }

    void switchScope(String scopeKey) {
        if (currentScopeKey != null && dirtyToSave && loadState == LoadState.LOADED && LumenConfig.get().persistGhostLamps) {
            saveToDisk(currentScopeKey);
        }
        currentScopeKey = scopeKey;
        lamps.clear();
        lightPoints.clear();
        dirtyToSave = false;
        loadState = LoadState.UNLOADED;

        if (LumenConfig.get().persistGhostLamps) {
            loadFromDisk(scopeKey);
        } else {
            loadState = LoadState.LOADED;
        }
        version++;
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
        dirtyToSave = true;
        rebuildPointList();
        saveIfAllowed();
        return pinned;
    }

    public int clear() {
        int removed = lamps.size();
        if (removed > 0) {
            lamps.clear();
            lightPoints.clear();
            dirtyToSave = true;
            version++;
            saveIfAllowed();
        }
        return removed;
    }

    public void flushAndResetMemory() {
        if (currentScopeKey != null && dirtyToSave && loadState == LoadState.LOADED && LumenConfig.get().persistGhostLamps) {
            saveToDisk(currentScopeKey);
        }
        currentScopeKey = null;
        lamps.clear();
        lightPoints.clear();
        dirtyToSave = false;
        loadState = LoadState.UNLOADED;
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
            dirtyToSave = true;
            rebuildPointList();
            saveIfAllowed();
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

    private void saveIfAllowed() {
        if (currentScopeKey != null && dirtyToSave && loadState == LoadState.LOADED && LumenConfig.get().persistGhostLamps) {
            saveToDisk(currentScopeKey);
        }
    }

    private void saveToDisk(String scopeKey) {
        Path file = scopeFile(scopeKey);
        try {
            if (lamps.isEmpty()) {
                Files.deleteIfExists(file);
                dirtyToSave = false;
                return;
            }
            Files.createDirectories(storeDir);
            List<SavedLamp> list = new ArrayList<>(lamps.size());
            for (GhostLamp lamp : lamps.values()) {
                list.add(new SavedLamp(lamp));
            }
            Path tmp = storeDir.resolve(file.getFileName().toString() + ".tmp");
            try (Writer writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                GSON.toJson(list, writer);
            }
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            dirtyToSave = false;
        } catch (IOException e) {
            LumenPreviewMod.LOGGER.warn("Failed to save ghost lamps for {}", scopeKey, e);
        }
    }

    private void loadFromDisk(String scopeKey) {
        Path file = scopeFile(scopeKey);
        if (!Files.exists(file)) {
            loadState = LoadState.LOADED;
            return;
        }
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            List<SavedLamp> list = GSON.fromJson(reader, SAVED_LIST_TYPE);
            if (list == null) {
                loadState = LoadState.LOAD_FAILED;
                LumenPreviewMod.LOGGER.warn("Ghost lamp file {} returned null; preserving original file on disk.", file);
                return;
            }
            int added = 0;
            for (SavedLamp saved : list) {
                if (saved == null || added >= MAX_GHOST_LAMPS) {
                    continue;
                }
                BlockPos pos = new BlockPos(saved.x, saved.y, saved.z);
                int em = Math.max(1, Math.min(15, saved.emission));
                lamps.put(pos, new GhostLamp(pos, em, saved.rgb));
                lightPoints.add(new LightPropagationEngine.LightSourcePoint(pos.getX(), pos.getY(), pos.getZ(), em));
                added++;
            }
            loadState = LoadState.LOADED;
        } catch (Exception e) {
            lamps.clear();
            lightPoints.clear();
            loadState = LoadState.LOAD_FAILED;
            LumenPreviewMod.LOGGER.warn("Failed to parse ghost lamp file {}; preserving original file without overwriting.", file, e);
        }
    }

    Path scopeFile(String scopeKey) {
        return storeDir.resolve(buildScopeFileName(scopeKey));
    }

    /**
     * Generates a readable ASCII prefix plus a stable 16-hex-char SHA-256 digest of the full scopeKey.
     * Prevents collisions for non-ASCII / CJK folder names (e.g. "生存" vs "建筑").
     */
    static String buildScopeFileName(String scopeKey) {
        String prefix = scopeKey.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (prefix.length() > 48) {
            prefix = prefix.substring(0, 48);
        }
        if (prefix.isEmpty()) {
            prefix = "world";
        }
        return prefix + "_" + sha256Hex16(scopeKey) + ".json";
    }

    private static String sha256Hex16(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                int b = digest[i] & 0xFF;
                sb.append(Character.forDigit(b >>> 4, 16));
                sb.append(Character.forDigit(b & 0x0F, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String buildScopeKey(ClientLevel level) {
        Minecraft mc = Minecraft.getInstance();
        String worldId;
        IntegratedServer singleplayer = mc.getSingleplayerServer();
        if (singleplayer != null) {
            Path root = singleplayer.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
            worldId = "sp:" + root;
        } else {
            ServerData server = mc.getCurrentServer();
            worldId = server != null ? "mp:" + server.ip.trim().toLowerCase() : "unknown";
        }
        return worldId + "|" + level.dimension().location();
    }
}
