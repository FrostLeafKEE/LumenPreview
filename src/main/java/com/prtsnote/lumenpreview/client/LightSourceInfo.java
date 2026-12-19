package com.prtsnote.lumenpreview.client;

import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;

public record LightSourceInfo(
        BlockPos previewPos,
        int emission,
        int rgb,
        ItemStack stack
) {
}
