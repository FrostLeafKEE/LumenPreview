package com.prtsnote.lumenpreview.client;

import com.mojang.blaze3d.platform.InputConstants;
import com.prtsnote.lumenpreview.LumenPreviewMod;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.LayeredDraw;
import net.minecraft.network.chat.Component;
import net.minecraftforge.client.ConfigScreenHandler;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RegisterKeyMappingsEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.client.settings.KeyConflictContext;
import net.minecraftforge.client.settings.KeyModifier;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import org.lwjgl.glfw.GLFW;

import java.lang.reflect.Field;

public final class LumenClientEvents {
    private static final String KEY_CATEGORY = "key.categories." + LumenPreviewMod.MOD_ID;

    public static final KeyMapping KEY_TOGGLE_MODE = new KeyMapping(
            "key." + LumenPreviewMod.MOD_ID + ".toggle_mode",
            KeyConflictContext.IN_GAME,
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_F8,
            KEY_CATEGORY
    );

    public static final KeyMapping KEY_PIN_GHOST = new KeyMapping(
            "key." + LumenPreviewMod.MOD_ID + ".pin_ghost",
            KeyConflictContext.IN_GAME,
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_G,
            KEY_CATEGORY
    );

    public static final KeyMapping KEY_CLEAR_GHOSTS = new KeyMapping(
            "key." + LumenPreviewMod.MOD_ID + ".clear_ghosts",
            KeyConflictContext.IN_GAME,
            KeyModifier.ALT,
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_G,
            KEY_CATEGORY
    );

    public static final KeyMapping KEY_OPEN_CONFIG = new KeyMapping(
            "key." + LumenPreviewMod.MOD_ID + ".open_config",
            KeyConflictContext.IN_GAME,
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_UNKNOWN,
            KEY_CATEGORY
    );

    private static final LightPreviewCalculator CALCULATOR = new LightPreviewCalculator();

    private LumenClientEvents() {
    }

    public static void init(FMLJavaModLoadingContext context) {
        context.registerExtensionPoint(
                ConfigScreenHandler.ConfigScreenFactory.class,
                () -> new ConfigScreenHandler.ConfigScreenFactory((mc, parent) -> new LumenConfigScreen(parent))
        );

        IEventBus modBus = context.getModEventBus();
        modBus.addListener(LumenClientEvents::onRegisterKeyMappings);
        modBus.addListener(LumenClientEvents::onClientSetup);

        IEventBus forgeBus = MinecraftForge.EVENT_BUS;
        forgeBus.addListener(LumenClientEvents::onClientTick);
        forgeBus.addListener(LumenClientEvents::onRenderLevelStage);
        forgeBus.addListener(LumenClientEvents::onClientLogout);
        forgeBus.addListener(LumenClientEvents::onLevelUnload);
        forgeBus.addListener(LumenClientEvents::onRightClickBlock);
        forgeBus.addListener(LumenClientEvents::onLeftClickBlock);

        if (AutoTestRunner.isEnabled()) {
            AutoTestRunner.register(forgeBus);
        }
    }

    public static LightPreviewCalculator getCalculator() {
        return CALCULATOR;
    }

    private static void onRegisterKeyMappings(RegisterKeyMappingsEvent event) {
        event.register(KEY_TOGGLE_MODE);
        event.register(KEY_PIN_GHOST);
        event.register(KEY_CLEAR_GHOSTS);
        event.register(KEY_OPEN_CONFIG);
    }

    private static void onClientSetup(FMLClientSetupEvent event) {
        event.enqueueWork(LumenClientEvents::registerHudLayer);
    }

    private static void registerHudLayer() {
        Minecraft mc = Minecraft.getInstance();
        try {
            Field layersField = Gui.class.getDeclaredField("layers");
            layersField.setAccessible(true);
            LayeredDraw layers = (LayeredDraw) layersField.get(mc.gui);
            layers.add((graphics, deltaTracker) -> CoverageHudOverlay.render(
                    graphics,
                    mc.getWindow().getGuiScaledWidth(),
                    mc.getWindow().getGuiScaledHeight(),
                    CALCULATOR
            ));
        } catch (Exception e) {
            LumenPreviewMod.LOGGER.warn("Could not attach HUD overlay layer on Forge 1.21.1; world heatmap remains active.", e);
        }
    }

    private static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        handleKeybinds(mc);
        CALCULATOR.onClientTick(mc);
    }

    private static void handleKeybinds(Minecraft mc) {
        if (mc.player == null || mc.level == null || mc.screen != null) {
            return;
        }

        while (KEY_OPEN_CONFIG.consumeClick()) {
            mc.setScreen(new LumenConfigScreen(null));
        }

        while (KEY_TOGGLE_MODE.consumeClick()) {
            LumenConfig.PreviewMode next = LumenConfig.cycleMode();
            CALCULATOR.markDirty();
            mc.player.displayClientMessage(Component.translatable(next.translationKey()), true);
        }

        while (KEY_CLEAR_GHOSTS.consumeClick()) {
            int removed = CALCULATOR.getGhostLamps().clear();
            CALCULATOR.markDirty();
            mc.player.displayClientMessage(Component.translatable("message.lumenpreview.ghost.cleared", removed), true);
        }

        while (KEY_PIN_GHOST.consumeClick()) {
            LightSourceInfo info = LightSourceDetector.detect(mc);
            if (info == null || !info.canPinGhost()) {
                mc.player.displayClientMessage(Component.translatable("message.lumenpreview.ghost.need_target"), true);
                continue;
            }
            boolean pinned = CALCULATOR.getGhostLamps().toggle(info.previewPos(), info.emission(), info.rgb());
            CALCULATOR.markDirty();
            String key = pinned ? "message.lumenpreview.ghost.pinned" : "message.lumenpreview.ghost.unpinned";
            mc.player.displayClientMessage(Component.translatable(key, CALCULATOR.getGhostLamps().count()), true);
        }
    }

    @SuppressWarnings("removal")
    private static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
            return;
        }
        HeatmapRenderer.render(event.getPoseStack(), event.getCamera(), CALCULATOR, event.getPartialTick());
    }

    private static void onClientLogout(ClientPlayerNetworkEvent.LoggingOut event) {
        CALCULATOR.resetWorld();
    }

    private static void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel().isClientSide()) {
            CALCULATOR.resetWorld();
        }
    }

    private static void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        if (event.getLevel().isClientSide()) {
            CALCULATOR.markDirty();
        }
    }

    private static void onLeftClickBlock(PlayerInteractEvent.LeftClickBlock event) {
        if (event.getLevel().isClientSide()) {
            CALCULATOR.markDirty();
        }
    }
}
