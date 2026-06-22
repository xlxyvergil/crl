package com.xlxyvergil.crl;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;

@Mod(CRL.MODID)
public class CRL {
    public static final String MODID = "crl";

    public CRL(FMLJavaModLoadingContext context) {
        MinecraftForge.EVENT_BUS.register(RailCurveHandler.class);
        MinecraftForge.EVENT_BUS.register(CRLApi.class);
    }
}
