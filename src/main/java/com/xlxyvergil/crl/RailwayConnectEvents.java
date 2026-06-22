package com.xlxyvergil.crl;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.ChunkWatchEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.server.ServerLifecycleHooks;

/**
 * 铁路弯道连接的事件驱动。
 *
 * <p>LostCities 在世界生成（异步线程）放置 Create 铁轨时，{@code RailwaysMixin}/{@code HighwaysMixin}
 * 会把「区块 + 轨道 Y」压入 {@link RailwayMarkData} 的暂存队列。这里负责两件事：
 * <ul>
 *   <li>{@link TickEvent.ServerTickEvent}：每 tick 在主线程把暂存标记落盘到持久化 SavedData，
 *       保证即使该区块在被玩家加载前服务器重启也不丢标记。</li>
 *   <li>{@link ChunkWatchEvent.Watch}：区块进入玩家加载范围时，遍历其 3×3 邻域内的已标记区块，
 *       在 3×3 区块齐全的前提下调用 {@link CRL#scanAndConnect} 连接弯道，随后移除标记。</li>
 * </ul>
 * 弯道一旦连成即永久写入轨道方块实体，连接逻辑本身幂等，故移除标记安全。
 */
@Mod.EventBusSubscriber(modid = CRL.MODID)
public final class RailwayConnectEvents {

    private RailwayConnectEvents() {
    }

    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server != null) {
            RailwayMarkData.drain(server);
        }
    }

    @SubscribeEvent
    public static void onChunkWatch(ChunkWatchEvent.Watch event) {
        ServerLevel level = event.getLevel();
        RailwayMarkData data = RailwayMarkData.get(level);
        if (data.isEmpty()) {
            return;
        }

        int cx = event.getPos().x;
        int cz = event.getPos().z;
        // 刚被加载的区块可能补齐了相邻标记区块的 3×3 门控，故扫描以本区块为中心的 3×3 邻域。
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                int mcx = cx + dx;
                int mcz = cz + dz;
                if (!data.has(mcx, mcz)) {
                    continue;
                }
                // 仅当标记区块自身的 3×3 邻域全部加载时才连接：否则留待后续 watch，避免半数据下误删标记。
                if (!neighbourhoodLoaded(level, mcx, mcz)) {
                    continue;
                }
                for (int railY : data.getYs(mcx, mcz)) {
                    RailwayConnector.scanAndConnect(level, mcx, mcz, railY);
                }
                data.remove(mcx, mcz);
            }
        }
    }

    private static boolean neighbourhoodLoaded(ServerLevel level, int cx, int cz) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (!level.hasChunk(cx + dx, cz + dz)) {
                    return false;
                }
            }
        }
        return true;
    }
}
