package com.prtsnote.lumenpreview.client;

import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;

/**
 * Result of inspecting the player's main/off hand for a light source and placement target.
 * Distinguishes holding a light-capable item from having a valid, lit placement at previewPos.
 */
public record LightSourceInfo(
        BlockPos previewPos,
        int emission,
        int rgb,
        ItemStack stack,
        boolean validPlacement,
        boolean unconfirmedPlacement
) {
    public boolean canPreviewGain() {
        return previewPos != null && validPlacement && emission > 0;
    }

    public boolean canPinGhost() {
        return previewPos != null && validPlacement && emission > 0;
    }
}
