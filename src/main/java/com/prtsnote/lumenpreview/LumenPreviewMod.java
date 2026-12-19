package com.prtsnote.lumenpreview;

import com.prtsnote.lumenpreview.client.LumenClientEvents;
import com.prtsnote.lumenpreview.client.LumenConfig;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.IExtensionPoint;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLEnvironment;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

@Mod(LumenPreviewMod.MOD_ID)
public final class LumenPreviewMod {
    public static final String MOD_ID = "lumenpreview";
    public static final Logger LOGGER = LogManager.getLogger(MOD_ID);

    public LumenPreviewMod(FMLJavaModLoadingContext context) {
        context.registerExtensionPoint(
                IExtensionPoint.DisplayTest.class,
                () -> new IExtensionPoint.DisplayTest(
                        () -> IExtensionPoint.DisplayTest.IGNORESERVERONLY,
                        (remoteVersion, isFromServer) -> true
                )
        );

        if (FMLEnvironment.dist == Dist.CLIENT) {
            LumenConfig.load();
            LumenClientEvents.init(context);
        }
    }
}
