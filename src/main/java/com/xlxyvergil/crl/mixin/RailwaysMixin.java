package com.xlxyvergil.crl.mixin;

import com.xlxyvergil.crl.RailCurveHandler;
import mcjty.lostcities.api.RailChunkType;
import mcjty.lostcities.worldgen.ChunkHeightmap;
import mcjty.lostcities.worldgen.LostCityTerrainFeature;
import mcjty.lostcities.worldgen.gen.Railways;
import mcjty.lostcities.worldgen.lost.BuildingInfo;
import mcjty.lostcities.worldgen.lost.Railway;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 注入铁路生成，完成后直接调用 RailCurveHandler 标记区块。
 * 实际的 TrackGraph 注册和弯曲连接在 ChunkEvent.Load 时由 RailCurveHandler 处理。
 */
@Mixin(value = Railways.class, remap = false)
public class RailwaysMixin {

    @Inject(method = "generateRailways", at = @At("TAIL"), remap = false)
    private static void crl$markRailwayChunk(LostCityTerrainFeature feature, BuildingInfo info,
                                              Railway.RailChunkInfo railInfo, ChunkHeightmap heightmap,
                                              CallbackInfo ci) {
        int height = info.groundLevel + railInfo.getLevel() * 6;
        RailChunkType type = railInfo.getType();
        boolean needsCurves = (type == RailChunkType.THREE_SPLIT || type == RailChunkType.DOUBLE_BEND);

        RailCurveHandler.markRailway(info.coord.chunkX(), info.coord.chunkZ(), height, needsCurves);
    }
}
