package com.xlxyvergil.crl.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.simibubi.create.content.trains.track.TrackBlock;
import com.xlxyvergil.crl.RailwayMarkData;

import mcjty.lostcities.worldgen.ChunkDriver;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 捕获 LostCities 在世界生成阶段放置的 Create 铁轨。
 *
 * <p>{@code Highways}/{@code Railways} 等生成器本身不直接铺铁轨，铁轨是经调色板由
 * {@code generatePart} 调用 {@code driver.add(...)} / {@code driver.block(...)} 放置，
 * 最终全部汇聚到唯一的方块写入入口 {@link ChunkDriver#setBlock}。
 * 因此在此处统一拦截：凡写入的 {@link TrackBlock}（含 Create 附属轨道）即记录其区块与高度，
 * 供 {@code ChunkWatchEvent.Watch} 时执行弯道连接（替代旧的连接器方块）。
 *
 * <p>世界生成跑在异步线程，{@link RailwayMarkData#stage} 仅入线程安全队列，由主线程稍后落盘。
 */
@Mixin(ChunkDriver.class)
public class ChunkDriverMixin {

    @Shadow(remap = false)
    private LevelAccessor region;

    @Inject(method = "setBlock", at = @At("HEAD"), remap = false)
    private void crl$markRailTrack(BlockPos p, BlockState state, CallbackInfo ci) {
        if (state == null || !(state.getBlock() instanceof TrackBlock)) {
            return;
        }
        if (!(region instanceof WorldGenRegion worldGenRegion)) {
            return;
        }
        ServerLevel level = worldGenRegion.getLevel();
        RailwayMarkData.stage(level.dimension(), p.getX() >> 4, p.getZ() >> 4, p.getY());
    }
}
