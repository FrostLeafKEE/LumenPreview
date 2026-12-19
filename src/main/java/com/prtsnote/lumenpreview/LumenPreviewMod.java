package com.prtsnote.lumenpreview;

import com.prtsnote.lumenpreview.client.LumenClientEvents;
import com.prtsnote.lumenpreview.client.LumenConfig;
import net.fabricmc.api.ClientModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LumenPreviewMod implements ClientModInitializer {
    public static final String MOD_ID = "lumenpreview";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitializeClient() {
        LumenConfig.load();
        LumenClientEvents.init();
    }
}
