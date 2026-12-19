package com.prtsnote.lumenpreview.client;

import com.prtsnote.lumenpreview.LumenPreviewMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.DataPackConfig;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.IEventBus;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * Dev-only visual regression harness.
 * Activated strictly via -Dlumenpreview.autotest=true; zero impact on normal gameplay.
 */
public final class AutoTestRunner {
    private static final String WORLD_FOLDER = "LumenAutoTest";
    private static final String SENTINEL_FILE = ".lumenpreview_autotest";
    private static final BlockPos REFERENCE_TORCH_POS = new BlockPos(-12, -60, -2);

    private String activeWorldFolder = WORLD_FOLDER;
    private boolean startedWorld = false;
    private boolean builtArena = false;
    private boolean waitingForStageSync = false;
    private boolean postLightMarkDirtySent = false;
    private int syncTicks = 0;
    private long stageStartGeneration = -1;
    private int stage = 0;
    private int settleTicks = 0;
    private File outputDir;

    private AutoTestRunner() {
    }

    public static boolean isEnabled() {
        return Boolean.getBoolean("lumenpreview.autotest");
    }

    public static void register(IEventBus forgeBus) {
        AutoTestRunner runner = new AutoTestRunner();
        forgeBus.addListener(runner::onClientTick);
        LumenPreviewMod.LOGGER.info("LumenPreview AutoTest harness enabled.");
    }

    private void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();

        if (!startedWorld && mc.screen instanceof TitleScreen) {
            startedWorld = true;
            outputDir = new File(mc.gameDirectory, "autotest");
            outputDir.mkdirs();
            activeWorldFolder = prepareSafeTestWorldFolder(mc.gameDirectory.toPath().resolve("saves"));
            launchFlatTestWorld(mc, activeWorldFolder);
            return;
        }

        if (mc.level == null || mc.player == null || mc.getSingleplayerServer() == null) {
            return;
        }

        if (!builtArena) {
            if (settleTicks < 20) {
                settleTicks++;
                return;
            }
            buildTestArena(mc.getSingleplayerServer());
            try {
                Path worldRoot = mc.getSingleplayerServer().getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT);
                Files.writeString(worldRoot.resolve(SENTINEL_FILE), "lumenpreview-autotest");
            } catch (Exception ignored) {
            }
            builtArena = true;
            settleTicks = 0;
            stage = 1;
            LumenConfig.get().mode = LumenConfig.PreviewMode.AUTO;
            LumenConfig.get().dynamicColorTemperature = false;
            LumenConfig.get().showUnsafeArea = true;
            LumenConfig.get().showSpawnablePips = true;
            LumenConfig.get().distinguishDaySafe = true;
            LumenConfig.get().contourOutline = true;
            LumenConfig.get().opacity = 0.55f;
            LumenConfig.notifyChanged();
            LumenClientEvents.getCalculator().getGhostLamps().clear();
            LumenClientEvents.getCalculator().markDirty();
            positionForStage(mc, 1);
            waitingForStageSync = true;
            postLightMarkDirtySent = false;
            syncTicks = 0;
            stageStartGeneration = LumenClientEvents.getCalculator().getSnapshotGeneration();
            return;
        }

        // Phase A: wait for server-to-client light sync, then force a post-light snapshot before settling
        if (waitingForStageSync) {
            syncTicks++;
            boolean lightReady = stage != 1
                    || (mc.level.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, REFERENCE_TORCH_POS) >= 13
                    && mc.level.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, REFERENCE_TORCH_POS.offset(5, 0, 0)) >= 8);
            if (lightReady) {
                if (!postLightMarkDirtySent) {
                    postLightMarkDirtySent = true;
                    stageStartGeneration = LumenClientEvents.getCalculator().getSnapshotGeneration();
                    LumenClientEvents.getCalculator().markDirty();
                    return;
                }
                if (LumenClientEvents.getCalculator().getSnapshotGeneration() > stageStartGeneration) {
                    waitingForStageSync = false;
                    settleTicks = 0;
                    return;
                }
            }
            if (syncTicks >= 120) {
                LumenPreviewMod.LOGGER.error("AutoTest aborted: stage {} timed out waiting for client sync/snapshot.", stage);
                mc.stop();
            }
            return;
        }

        // Phase B: fixed settle window before capturing PNG
        settleTicks++;
        if (settleTicks == 24) {
            if (stage == 1) {
                LightPreviewCalculator calc = LumenClientEvents.getCalculator();
                if (calc.getRealSafeCount() < 150 || (calc.getRescuedByPreviewCount() + calc.getRemainingUnsafeCount()) >= 700) {
                    LumenPreviewMod.LOGGER.error("AutoTest assertion failed at stage 1: reference torch realSafe={} (expected >=150), rescued={}, remaining={}.",
                            calc.getRealSafeCount(), calc.getRescuedByPreviewCount(), calc.getRemainingUnsafeCount());
                    mc.stop();
                    return;
                }
            }
            String shot = switch (stage) {
                case 1 -> "01_outdoor_day_torch.png";
                case 2 -> "02_outdoor_day_ghost_lamps.png";
                case 3 -> "03_dark_cave_torch.png";
                case 4 -> "04_dark_cave_redstone_wall.png";
                case 5 -> "05_config_screen.png";
                default -> null;
            };
            if (shot != null) {
                capture(mc, shot);
            }
            if (stage >= 5) {
                LumenPreviewMod.LOGGER.info("LumenPreview AutoTest finished cleanly. Exiting.");
                mc.stop();
                return;
            }
            stage++;
            settleTicks = 0;
            waitingForStageSync = true;
            postLightMarkDirtySent = false;
            syncTicks = 0;
            stageStartGeneration = LumenClientEvents.getCalculator().getSnapshotGeneration();
            positionForStage(mc, stage);
        }
    }

    private void positionForStage(Minecraft mc, int stageNum) {
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null || mc.player == null) {
            return;
        }
        switch (stageNum) {
            case 1 -> {
                // Daylight flat lawn holding normal torch
                mc.setScreen(null);
                setTime(server, 6000);
                setHeld(mc, server, new ItemStack(Items.TORCH, 64));
                teleport(mc, server, 0.5, -60.0, -7.5, 0f, 26f);
                LumenClientEvents.getCalculator().markDirty();
            }
            case 2 -> {
                // Same lawn with 2 pinned ghost lamps + active torch preview
                mc.setScreen(null);
                setTime(server, 6000);
                setHeld(mc, server, new ItemStack(Items.TORCH, 64));
                GhostLampManager ghosts = LumenClientEvents.getCalculator().getGhostLamps();
                ghosts.clear();
                ghosts.toggle(new BlockPos(-5, -60, -2), 14, LightPalette.DEFAULT_WARM_GOLD);
                ghosts.toggle(new BlockPos(5, -60, -1), 14, LightPalette.DEFAULT_WARM_GOLD);
                teleport(mc, server, 0.5, -60.0, -8.5, 0f, 26f);
                LumenClientEvents.getCalculator().markDirty();
            }
            case 3 -> {
                // Enclosed pitch-black stone cave holding normal torch
                mc.setScreen(null);
                GhostLampManager ghosts = LumenClientEvents.getCalculator().getGhostLamps();
                ghosts.clear();
                setHeld(mc, server, new ItemStack(Items.TORCH, 64));
                teleport(mc, server, 39.5, -60.0, -7.5, 0f, 24f);
                LumenClientEvents.getCalculator().markDirty();
            }
            case 4 -> {
                // Dark cave with central dividing stone wall holding redstone torch (emission 7)
                mc.setScreen(null);
                setHeld(mc, server, new ItemStack(Items.REDSTONE_TORCH, 64));
                teleport(mc, server, 38.5, -60.0, -6.5, -24f, 26f);
                LumenClientEvents.getCalculator().markDirty();
            }
            case 5 -> {
                // Native config screen opened over the live cave scene
                mc.setScreen(new LumenConfigScreen(null));
            }
            default -> {
            }
        }
    }

    private void buildTestArena(IntegratedServer server) {
        server.execute(() -> {
            ServerLevel level = server.overworld();
            level.getGameRules().getRule(GameRules.RULE_DOMOBSPAWNING).set(false, server);
            level.getGameRules().getRule(GameRules.RULE_DAYLIGHT).set(false, server);
            level.setDayTime(6000);

            // Outdoor zone around (0, -60, 0): place 1 real torch at REFERENCE_TORCH_POS to demonstrate already-safe grass.
            level.setBlockAndUpdate(REFERENCE_TORCH_POS, Blocks.TORCH.defaultBlockState());

            // Enclosed dark cave room centered around (40, -60, 0): x=27..53, z=-11..11, floor y=-61, interior y=-60..-54
            BlockState stone = Blocks.STONE_BRICKS.defaultBlockState();
            BlockState air = Blocks.AIR.defaultBlockState();
            for (int x = 27; x <= 53; x++) {
                for (int z = -11; z <= 11; z++) {
                    level.setBlockAndUpdate(new BlockPos(x, -61, z), stone);
                    level.setBlockAndUpdate(new BlockPos(x, -53, z), stone);
                    boolean isBorder = x == 27 || x == 53 || z == -11 || z == 11;
                    for (int y = -60; y <= -54; y++) {
                        level.setBlockAndUpdate(new BlockPos(x, y, z), isBorder ? stone : air);
                    }
                }
            }
            // Add a partial stone wall inside cave (x=42, z=-2..7) so redstone torch occlusion is visible!
            for (int z = -2; z <= 7; z++) {
                for (int y = -60; y <= -56; y++) {
                    level.setBlockAndUpdate(new BlockPos(42, y, z), stone);
                }
            }
            // Put one small farmland strip inside cave to visually verify top-surface height (0.9375)
            for (int x = 33; x <= 36; x++) {
                level.setBlockAndUpdate(new BlockPos(x, -61, 2), Blocks.FARMLAND.defaultBlockState());
            }
        });
    }

    private void setTime(IntegratedServer server, long time) {
        server.execute(() -> server.overworld().setDayTime(time));
    }

    private void setHeld(Minecraft mc, IntegratedServer server, ItemStack stack) {
        server.execute(() -> {
            ServerPlayer sp = server.getPlayerList().getPlayers().stream().findFirst().orElse(null);
            if (sp != null) {
                sp.getInventory().selected = 0;
                sp.setItemInHand(InteractionHand.MAIN_HAND, stack.copy());
                sp.inventoryMenu.broadcastChanges();
            }
        });
        if (mc.player != null) {
            mc.player.getInventory().selected = 0;
            mc.player.setItemInHand(InteractionHand.MAIN_HAND, stack.copy());
        }
    }

    private void teleport(Minecraft mc, IntegratedServer server, double x, double y, double z, float yaw, float pitch) {
        server.execute(() -> {
            ServerPlayer sp = server.getPlayerList().getPlayers().stream().findFirst().orElse(null);
            if (sp != null) {
                sp.teleportTo(server.overworld(), x, y, z, yaw, pitch);
            }
        });
        if (mc.player != null) {
            mc.player.setPos(x, y, z);
            mc.player.setYRot(yaw);
            mc.player.setXRot(pitch);
            mc.player.yRotO = yaw;
            mc.player.xRotO = pitch;
        }
    }

    private void capture(Minecraft mc, String fileName) {
        Screenshot.grab(outputDir, fileName, mc.getMainRenderTarget(),
                msg -> LumenPreviewMod.LOGGER.info("Captured {}: {}", fileName, msg.getString()));
    }

    private void launchFlatTestWorld(Minecraft mc, String worldFolder) {
        LevelSettings settings = new LevelSettings(
                worldFolder,
                GameType.CREATIVE,
                false,
                Difficulty.PEACEFUL,
                true,
                new GameRules(),
                new WorldDataConfiguration(DataPackConfig.DEFAULT, net.minecraft.world.flag.FeatureFlags.DEFAULT_FLAGS)
        );
        WorldOptions options = new WorldOptions(123456L, false, false);
        mc.createWorldOpenFlows().createFreshLevel(
                worldFolder,
                settings,
                options,
                registryAccess -> registryAccess.registryOrThrow(Registries.WORLD_PRESET)
                        .getHolderOrThrow(WorldPresets.FLAT)
                        .value()
                        .createWorldDimensions(),
                mc.screen
        );
    }

    private static String prepareSafeTestWorldFolder(Path savesDir) {
        Path defaultDir = savesDir.resolve(WORLD_FOLDER);
        if (!Files.exists(defaultDir)) {
            return WORLD_FOLDER;
        }
        if (Files.exists(defaultDir.resolve(SENTINEL_FILE))) {
            try (Stream<Path> walk = Files.walk(defaultDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (Exception ignored) {
                    }
                });
            } catch (Exception ignored) {
            }
            return WORLD_FOLDER;
        }
        // Existing directory has NO sentinel — NEVER touch or overwrite it; create a fresh unique world folder.
        String unique = WORLD_FOLDER + "_" + System.currentTimeMillis();
        LumenPreviewMod.LOGGER.warn("Existing save {} has no {}; isolating AutoTest into {}.", defaultDir, SENTINEL_FILE, unique);
        return unique;
    }
}
