package com.prtsnote.lumenpreview.client;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.MapColor;

public final class LightPalette {
    /** Warm amber-gold (default for torches, lanterns, glowstone, lava). */
    public static final int DEFAULT_WARM_GOLD = 0xF5C86A;
    /** Cool cyan-blue (soul torches, soul lanterns, soul campfires). */
    public static final int SOUL_CYAN = 0x5AD6EB;
    /** Soft aqua-mint (sea lanterns, glow lichen, sea pickles, verdant froglight). */
    public static final int AQUA_MINT = 0x62E0BD;
    /** Soft lavender-rose (amethyst, pearlescent froglight, crying obsidian). */
    public static final int SOFT_LAVENDER = 0xC896EB;
    /** Warm coral-amber (redstone torches/lamps, shroomlight, magma). */
    public static final int CORAL_AMBER = 0xF29963;

    /** Rich emerald green: safe after placing the current light (won't spawn mobs). */
    public static final int SAFE_GREEN = 0x1EC96E;
    /** Clear deep crimson-red: always spawnable (day & night, cave/indoor dark area). */
    public static final int UNSAFE_CAVE = 0xE52B3B;
    /** Rich deep amber-yellow: safe in daytime, spawns mobs at night (outdoor without block light). */
    public static final int UNSAFE_NIGHT_ONLY = 0xEFA815;
    /** Cool mist gray-blue when a candidate lamp rescues zero new blocks. */
    public static final int ZERO_GAIN_NEUTRAL = 0x9EABB5;
    /** Clear aqua-cyan: already rescued by a pinned ghost lamp (won't spawn mobs). */
    public static final int GHOST_RESCUED = 0x1FAFD6;

    private LightPalette() {
    }

    /**
     * Returns the ground film color for blocks that become safe after placing a lamp.
     * In default semantic mode (dynamicColorTemperature = false), always uses clear emerald green
     * so players immediately distinguish Safe (green) vs Night Spawn (yellow) vs Cave Spawn (red).
     */
    public static int toSafeFloorColor(int lampRgb) {
        if (!LumenConfig.get().dynamicColorTemperature) {
            return SAFE_GREEN;
        }
        int r = (lampRgb >> 16) & 0xFF;
        int g = (lampRgb >> 8) & 0xFF;
        int b = lampRgb & 0xFF;
        if (r > g + 35 && r > b + 50) {
            return blend(lampRgb, 0x8CE6B8, 0.52f);
        }
        return blend(lampRgb, 0xA8F0D0, 0.16f);
    }

    public static int resolveColor(Level level, BlockPos pos, BlockState state, ItemStack stack, boolean dynamicEnabled) {
        if (!dynamicEnabled) {
            return SAFE_GREEN;
        }

        ResourceLocation id = state != null
                ? BuiltInRegistries.BLOCK.getKey(state.getBlock())
                : BuiltInRegistries.ITEM.getKey(stack.getItem());
        String path = id != null ? id.getPath() : "";

        if (containsAny(path, "soul_", "sculk", "blue_ice", "cold_")) {
            return SOUL_CYAN;
        }
        if (containsAny(path, "sea_lantern", "glow_lichen", "sea_pickle", "verdant_froglight",
                "conduit", "prismarine", "copper_bulb_cyan", "glow_ink", "cyan_")) {
            return AQUA_MINT;
        }
        if (containsAny(path, "amethyst", "pearlescent_froglight", "crying_obsidian",
                "purple_", "magenta_", "pink_", "end_rod")) {
            return path.contains("end_rod") ? 0xE8E2CF : SOFT_LAVENDER;
        }
        if (containsAny(path, "redstone", "shroomlight", "magma", "nether_", "crimson")) {
            return CORAL_AMBER;
        }
        if (containsAny(path, "torch", "lantern", "glowstone", "lava", "campfire",
                "ochre_froglight", "jack_o_lantern", "blaze", "candle", "beacon", "glow_berries")) {
            return DEFAULT_WARM_GOLD;
        }

        if (state != null) {
            MapColor mapColor = state.getMapColor(level, pos);
            if (mapColor != null && mapColor.col != 0) {
                return blendTowardPastel(mapColor.col, DEFAULT_WARM_GOLD, 0.45f);
            }
        }
        return DEFAULT_WARM_GOLD;
    }

    public static int blend(int rgbA, int rgbB, float t) {
        float clamped = Math.max(0f, Math.min(1f, t));
        int rA = (rgbA >> 16) & 0xFF;
        int gA = (rgbA >> 8) & 0xFF;
        int bA = rgbA & 0xFF;
        int rB = (rgbB >> 16) & 0xFF;
        int gB = (rgbB >> 8) & 0xFF;
        int bB = rgbB & 0xFF;
        int r = Math.round(rA + (rB - rA) * clamped);
        int g = Math.round(gA + (gB - gA) * clamped);
        int b = Math.round(bA + (bB - bA) * clamped);
        return (r << 16) | (g << 8) | b;
    }

    private static int blendTowardPastel(int rawRgb, int warmFallback, float warmth) {
        int softened = blend(rawRgb, 0xFFFFFF, 0.25f);
        return blend(softened, warmFallback, warmth);
    }

    private static boolean containsAny(String value, String... tokens) {
        for (String token : tokens) {
            if (value.contains(token)) {
                return true;
            }
        }
        return false;
    }
}
