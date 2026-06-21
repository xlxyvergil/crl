package com.xlxyvergil.crl.mixin;

import com.xlxyvergil.crl.CRLApi;
import mcjty.lostcities.worldgen.LostCityTerrainFeature;
import mcjty.lostcities.worldgen.gen.Highways;
import mcjty.lostcities.worldgen.lost.BuildingInfo;
import mcjty.lostcities.worldgen.lost.Highway;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 注入高速公路生成，通过 CRLApi 标记区块。
 * TrackGraph 注册和交叉口弯曲由 KJS highway_track_register.js 在 ChunkEvent.Load 时处理。
 */
@Mixin(value = Highways.class, remap = false)
public class HighwaysMixin {

    private static final int TRACK_Y_OFFSET = 12;

    @Inject(method = "generateHighways", at = @At("HEAD"), remap = false)
    private static void crl$markHighwayChunk(LostCityTerrainFeature feature, BuildingInfo info, CallbackInfo ci) {
        int levelX = Highway.getXHighwayLevel(info.coord, info.provider, info.profile);
        int levelZ = Highway.getZHighwayLevel(info.coord, info.provider, info.profile);

        if (levelX < 0 && levelZ < 0) return;

        int cx = info.coord.chunkX();
        int cz = info.coord.chunkZ();

        if (levelX >= 0) {
            int trackY = info.groundLevel + levelX * 6 + TRACK_Y_OFFSET;
            CRLApi.markHighway(cx, cz, trackY);
        }
        if (levelZ >= 0 && levelZ != levelX) {
            int trackY = info.groundLevel + levelZ * 6 + TRACK_Y_OFFSET;
            CRLApi.markHighway(cx, cz, trackY);
        }

        if (levelX >= 0 && levelX == levelZ) {
            int trackY = info.groundLevel + levelX * 6 + TRACK_Y_OFFSET;
            CRLApi.markCrossing(cx, cz, trackY);
        }
    }
}
