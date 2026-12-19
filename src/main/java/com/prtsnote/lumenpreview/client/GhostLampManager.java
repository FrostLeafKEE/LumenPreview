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
 *
 * Safety guarantees:
 * - SHA-256 scope digests prevent CJK/non-ASCII folder collisions.
 * - When persistGhostLamps=false, disk files stay UNLOADED (never marked LOADED without reading).
 *   Re-enabling persistence loads disk lamps FIRST and merges any session lamps instead of overwriting.
 * - Corrupt JSON sets LOAD_FAILED, preserves the disk file untouched, and exposes a user warning.
 * - Supports safe v1.0.0 legacy migration: unambiguous ASCII/MP files import automatically (leaving
 *   originals intact), while ambiguous CJK legacy files require explicit user confirmation.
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

    record ScopeDescriptor(
            String scopeKey,
            String legacyScopeKey,
            boolean legacyNameAmbiguous
    ) {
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

    private ScopeDescriptor currentScope;
    private LoadState loadState = LoadState.UNLOADED;
    private boolean dirtyToSave = false;
    private boolean notifiedLoadFailure = false;
    private boolean notifiedAmbiguousLegacy = false;
    private Path pendingLegacyImportFile;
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

    public boolean isLoadFailed() {
        return loadState == LoadState.LOAD_FAILED;
    }

    public Path getPendingLegacyImportFile() {
        return pendingLegacyImportFile;
    }

    public boolean hasPendingLegacyImport() {
        return pendingLegacyImportFile != null && Files.exists(pendingLegacyImportFile);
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

    /**
     * Checks world/dimension changes AND reacts if persistGhostLamps was toggled from false -> true.
     * Returns any one-time user warning/notice translation key, or null.
     */
    public String checkDimensionAndPersistence(ClientLevel level) {
        if (level == null) {
            flushAndResetMemory();
            return null;
        }
        ScopeDescriptor next = buildScopeDescriptor(level);
        if (currentScope == null || !next.scopeKey().equals(currentScope.scopeKey())) {
            switchScope(next);
        } else if (LumenConfig.get().persistGhostLamps && loadState == LoadState.UNLOADED) {
            ensureLoadedAndMergeSession();
        }

        if (loadState == LoadState.LOAD_FAILED && !notifiedLoadFailure) {
            notifiedLoadFailure = true;
            return "message.lumenpreview.ghost.load_failed";
        }
        if (hasPendingLegacyImport() && !notifiedAmbiguousLegacy) {
            notifiedAmbiguousLegacy = true;
            return "message.lumenpreview.ghost.legacy_ambiguous";
        }
        return null;
    }

    void switchScope(String scopeKey) {
        switchScope(new ScopeDescriptor(scopeKey, null, false));
    }

    void switchScope(ScopeDescriptor nextScope) {
        if (currentScope != null && dirtyToSave && loadState == LoadState.LOADED && LumenConfig.get().persistGhostLamps) {
            saveToDisk(currentScope.scopeKey());
        }
        currentScope = nextScope;
        lamps.clear();
        lightPoints.clear();
        dirtyToSave = false;
        loadState = LoadState.UNLOADED;
        notifiedLoadFailure = false;
        notifiedAmbiguousLegacy = false;
        pendingLegacyImportFile = null;

        if (LumenConfig.get().persistGhostLamps) {
            loadFromDiskOrLegacy(nextScope);
        }
        version++;
    }

    /**
     * Called when persistence is re-enabled after being disabled:
     * reads any existing disk file FIRST and merges any in-memory session lamps on top.
     */
    void ensureLoadedAndMergeSession() {
        if (currentScope == null || loadState != LoadState.UNLOADED || !LumenConfig.get().persistGhostLamps) {
            return;
        }
        Map<BlockPos, GhostLamp> sessionCopy = new LinkedHashMap<>(lamps);
        boolean hadSessionEdits = dirtyToSave || !sessionCopy.isEmpty();

        lamps.clear();
        lightPoints.clear();
        loadFromDiskOrLegacy(currentScope);

        if (!sessionCopy.isEmpty()) {
            for (Map.Entry<BlockPos, GhostLamp> entry : sessionCopy.entrySet()) {
                if (lamps.size() >= MAX_GHOST_LAMPS && !lamps.containsKey(entry.getKey())) {
                    BlockPos oldest = lamps.keySet().iterator().next();
                    lamps.remove(oldest);
                }
                lamps.put(entry.getKey(), entry.getValue());
            }
            rebuildPointList();
            dirtyToSave = hadSessionEdits || dirtyToSave;
        } else {
            version++;
        }

        if (loadState == LoadState.LOADED && dirtyToSave) {
            saveToDisk(currentScope.scopeKey());
        }
    }

    /**
     * Explicitly imports an ambiguous legacy v1.0.0 file (preserving the original file on disk).
     */
    public boolean importPendingLegacy() {
        if (currentScope == null || !hasPendingLegacyImport()) {
            return false;
        }
        List<SavedLamp> legacyList = readSavedList(pendingLegacyImportFile);
        if (legacyList == null) {
            return false;
        }
        for (SavedLamp saved : legacyList) {
            if (saved == null) {
                continue;
            }
            BlockPos pos = new BlockPos(saved.x, saved.y, saved.z);
            if (lamps.size() >= MAX_GHOST_LAMPS && !lamps.containsKey(pos)) {
                BlockPos oldest = lamps.keySet().iterator().next();
                lamps.remove(oldest);
            }
            int em = Math.max(1, Math.min(15, saved.emission));
            lamps.put(pos, new GhostLamp(pos, em, saved.rgb));
        }
        pendingLegacyImportFile = null;
        if (loadState == LoadState.UNLOADED) {
            loadState = LoadState.LOADED;
        }
        dirtyToSave = true;
        rebuildPointList();
        saveIfAllowed();
        return true;
    }

    /**
     * Toggles a ghost lamp at the given position.
     * @return true if pinned, false if unpinned.
     */
    public boolean toggle(BlockPos pos, int emission, int rgb) {
        if (LumenConfig.get().persistGhostLamps && loadState == LoadState.UNLOADED) {
            ensureLoadedAndMergeSession();
        }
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
        if (LumenConfig.get().persistGhostLamps && loadState == LoadState.UNLOADED) {
            ensureLoadedAndMergeSession();
        }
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
        if (currentScope != null && dirtyToSave && loadState == LoadState.LOADED && LumenConfig.get().persistGhostLamps) {
            saveToDisk(currentScope.scopeKey());
        }
        currentScope = null;
        lamps.clear();
        lightPoints.clear();
        dirtyToSave = false;
        loadState = LoadState.UNLOADED;
        notifiedLoadFailure = false;
        notifiedAmbiguousLegacy = false;
        pendingLegacyImportFile = null;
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
        if (currentScope != null && dirtyToSave && loadState == LoadState.LOADED && LumenConfig.get().persistGhostLamps) {
            saveToDisk(currentScope.scopeKey());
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

    private void loadFromDiskOrLegacy(ScopeDescriptor scope) {
        Path file = scopeFile(scope.scopeKey());
        if (Files.exists(file)) {
            List<SavedLamp> list = readSavedList(file);
            if (list == null) {
                lamps.clear();
                lightPoints.clear();
                loadState = LoadState.LOAD_FAILED;
                return;
            }
            populateFromList(list);
            loadState = LoadState.LOADED;
            return;
        }

        // No v1.0.1 file yet — check for a legacy v1.0.0 file without deleting the original.
        if (scope.legacyScopeKey() != null) {
            Path legacyFile = storeDir.resolve(buildLegacyScopeFileName(scope.legacyScopeKey()));
            if (Files.exists(legacyFile)) {
                if (scope.legacyNameAmbiguous()) {
                    // Do NOT silently claim an ambiguous CJK/non-ASCII legacy file!
                    pendingLegacyImportFile = legacyFile;
                    loadState = LoadState.LOADED;
                    LumenPreviewMod.LOGGER.info("Detected ambiguous legacy ghost lamp file {} for {}; waiting for explicit import.",
                            legacyFile.getFileName(), scope.scopeKey());
                    return;
                }
                List<SavedLamp> legacyList = readSavedList(legacyFile);
                if (legacyList == null) {
                    loadState = LoadState.LOAD_FAILED;
                    return;
                }
                populateFromList(legacyList);
                loadState = LoadState.LOADED;
                if (!lamps.isEmpty()) {
                    // Copy-import into the new hashed file; leave legacyFile untouched on disk as backup.
                    dirtyToSave = true;
                    saveToDisk(scope.scopeKey());
                }
                return;
            }
        }

        loadState = LoadState.LOADED;
    }

    private List<SavedLamp> readSavedList(Path file) {
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            List<SavedLamp> list = GSON.fromJson(reader, SAVED_LIST_TYPE);
            if (list == null) {
                LumenPreviewMod.LOGGER.warn("Ghost lamp file {} returned null; preserving original file on disk.", file);
                return null;
            }
            return list;
        } catch (Exception e) {
            LumenPreviewMod.LOGGER.warn("Failed to parse ghost lamp file {}; preserving original file without overwriting.", file, e);
            return null;
        }
    }

    private void populateFromList(List<SavedLamp> list) {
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

    static String buildLegacyScopeFileName(String legacyScopeKey) {
        return legacyScopeKey.replaceAll("[^a-zA-Z0-9._-]", "_") + ".json";
    }

    static boolean isLegacyNameAmbiguous(String rawWorldName) {
        if (rawWorldName == null || rawWorldName.isEmpty()) {
            return true;
        }
        for (int i = 0; i < rawWorldName.length(); i++) {
            char c = rawWorldName.charAt(i);
            boolean safeAscii = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-';
            if (!safeAscii) {
                return true;
            }
        }
        return false;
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

    private static ScopeDescriptor buildScopeDescriptor(ClientLevel level) {
        Minecraft mc = Minecraft.getInstance();
        String dimId = level.dimension().location().toString();
        String worldId;
        String legacyWorldId;
        boolean ambiguous;
        IntegratedServer singleplayer = mc.getSingleplayerServer();
        if (singleplayer != null) {
            Path root = singleplayer.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
            Path parent = root.getParent();
            String folder = parent != null ? parent.getFileName().toString() : root.getFileName().toString();
            worldId = "sp:" + root;
            legacyWorldId = "sp_" + folder;
            ambiguous = isLegacyNameAmbiguous(folder);
        } else {
            ServerData server = mc.getCurrentServer();
            if (server != null) {
                String rawIp = server.ip;
                worldId = "mp:" + rawIp.trim().toLowerCase();
                legacyWorldId = "mp_" + rawIp;
                ambiguous = isLegacyNameAmbiguous(rawIp.replace(':', '_'));
            } else {
                worldId = "unknown";
                legacyWorldId = null;
                ambiguous = false;
            }
        }
        String legacyKey = legacyWorldId != null ? (legacyWorldId + "__" + dimId) : null;
        return new ScopeDescriptor(worldId + "|" + dimId, legacyKey, ambiguous);
    }
}
