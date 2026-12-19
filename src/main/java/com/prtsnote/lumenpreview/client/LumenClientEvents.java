package com.prtsnote.lumenpreview.client;

import com.mojang.blaze3d.platform.InputConstants;
import com.prtsnote.lumenpreview.LumenPreviewMod;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionResult;
import org.lwjgl.glfw.GLFW;

public final class LumenClientEvents {
    private static final String KEY_CATEGORY = "key.categories." + LumenPreviewMod.MOD_ID;

    public static final KeyMapping KEY_TOGGLE_MODE = new KeyMapping(
            "key." + LumenPreviewMod.MOD_ID + ".toggle_mode",
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_F8,
            KEY_CATEGORY
    );

    public static final KeyMapping KEY_PIN_GHOST = new KeyMapping(
            "key." + LumenPreviewMod.MOD_ID + ".pin_ghost",
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_G,
            KEY_CATEGORY
    );

    public static final KeyMapping KEY_CLEAR_GHOSTS = new KeyMapping(
            "key." + LumenPreviewMod.MOD_ID + ".clear_ghosts",
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_UNKNOWN,
            KEY_CATEGORY
    );

    public static final KeyMapping KEY_OPEN_CONFIG = new KeyMapping(
            "key." + LumenPreviewMod.MOD_ID + ".open_config",
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_UNKNOWN,
            KEY_CATEGORY
    );

    private static final LightPreviewCalculator CALCULATOR = new LightPreviewCalculator();

    private LumenClientEvents() {
    }

    public static void init() {
        KeyBindingHelper.registerKeyBinding(KEY_TOGGLE_MODE);
        KeyBindingHelper.registerKeyBinding(KEY_PIN_GHOST);
        KeyBindingHelper.registerKeyBinding(KEY_CLEAR_GHOSTS);
        KeyBindingHelper.registerKeyBinding(KEY_OPEN_CONFIG);

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            handleKeybinds(client);
            CALCULATOR.onClientTick(client);
        });

        WorldRenderEvents.AFTER_TRANSLUCENT.register(context ->
                HeatmapRenderer.render(
                        context.matrixStack(),
                        context.camera(),
                        CALCULATOR,
                        context.tickCounter().getGameTimeDeltaPartialTick(false)
                ));

        HudRenderCallback.EVENT.register((graphics, deltaTracker) -> {
            Minecraft mc = Minecraft.getInstance();
            CoverageHudOverlay.render(
                    graphics,
                    mc.getWindow().getGuiScaledWidth(),
                    mc.getWindow().getGuiScaledHeight(),
                    CALCULATOR
            );
        });

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> CALCULATOR.resetWorld());

        UseBlockCallback.EVENT.register((player, world, hand, hitResult) -> {
            if (world.isClientSide) {
                CALCULATOR.markDirty();
            }
            return InteractionResult.PASS;
        });

        AttackBlockCallback.EVENT.register((player, world, hand, pos, direction) -> {
            if (world.isClientSide) {
                CALCULATOR.markDirty();
            }
            return InteractionResult.PASS;
        });

        if (AutoTestRunner.isEnabled()) {
            AutoTestRunner.register();
        }
    }

    public static LightPreviewCalculator getCalculator() {
        return CALCULATOR;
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
            if (Screen.hasAltDown()) {
                int removed = CALCULATOR.getGhostLamps().clear();
                CALCULATOR.markDirty();
                mc.player.displayClientMessage(Component.translatable("message.lumenpreview.ghost.cleared", removed), true);
                continue;
            }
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
}
