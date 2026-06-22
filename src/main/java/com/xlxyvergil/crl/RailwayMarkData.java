package com.xlxyvergil.crl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.saveddata.SavedData;

/**
 * 持久化记录「LostCities 在世界生成阶段放置了 Create 铁轨的区块及其轨道 Y」。
 *
 * <p>世界生成跑在异步线程，不能直接触碰 {@link ServerLevel} 的存盘数据；
 * 故 Mixin 先把标记压入线程安全的 {@link #STAGING} 暂存队列，再由服务器主线程（每 tick）
 * 通过 {@link #drain(MinecraftServer)} 落盘到对应维度的本 SavedData。
 * 玩家加载区块（{@code ChunkWatchEvent.Watch}）时读取标记，对其执行 {@link CRL#scanAndConnect} 连接弯道。
 */
public class RailwayMarkData extends SavedData {

    private static final String NAME = "crl_railway_marks";

    /** 一条待落盘的标记：所在维度 + 区块坐标 + 轨道 Y。 */
    public record Pending(ResourceKey<Level> dimension, int chunkX, int chunkZ, int railY) {
    }

    /** 跨维度、线程安全的暂存队列：Mixin（worldgen 线程）写入，服务器主线程消费。 */
    private static final Queue<Pending> STAGING = new ConcurrentLinkedQueue<>();

    /** 区块（ChunkPos.asLong）→ 该区块上的轨道 Y 集合。 */
    private final Map<Long, Set<Integer>> marks = new HashMap<>();

    public RailwayMarkData() {
    }

    /** 由 worldgen 线程调用：暂存一条标记，等待主线程落盘。 */
    public static void stage(ResourceKey<Level> dimension, int chunkX, int chunkZ, int railY) {
        STAGING.add(new Pending(dimension, chunkX, chunkZ, railY));
    }

    /** 由服务器主线程（每 tick）调用：把暂存标记落盘到各维度对应的 SavedData。 */
    public static void drain(MinecraftServer server) {
        Pending p;
        while ((p = STAGING.poll()) != null) {
            ServerLevel level = server.getLevel(p.dimension());
            if (level == null) {
                continue;
            }
            get(level).add(p.chunkX(), p.chunkZ(), p.railY());
        }
    }

    /** 获取（必要时创建）某维度的标记存储。仅可在服务器主线程调用。 */
    public static RailwayMarkData get(ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(RailwayMarkData::load, RailwayMarkData::new, NAME);
    }

    private void add(int chunkX, int chunkZ, int railY) {
        marks.computeIfAbsent(ChunkPos.asLong(chunkX, chunkZ), k -> new HashSet<>()).add(railY);
        setDirty();
    }

    public boolean isEmpty() {
        return marks.isEmpty();
    }

    public boolean has(int chunkX, int chunkZ) {
        return marks.containsKey(ChunkPos.asLong(chunkX, chunkZ));
    }

    /** 返回该区块记录的轨道 Y 集合（拷贝，遍历时可安全删除标记）。 */
    public List<Integer> getYs(int chunkX, int chunkZ) {
        Set<Integer> ys = marks.get(ChunkPos.asLong(chunkX, chunkZ));
        return ys == null ? List.of() : new ArrayList<>(ys);
    }

    public void remove(int chunkX, int chunkZ) {
        if (marks.remove(ChunkPos.asLong(chunkX, chunkZ)) != null) {
            setDirty();
        }
    }

    public static RailwayMarkData load(CompoundTag tag) {
        RailwayMarkData data = new RailwayMarkData();
        ListTag list = tag.getList("marks", Tag.TAG_COMPOUND);
        for (int i = 0; i < list.size(); i++) {
            CompoundTag entry = list.getCompound(i);
            long pos = entry.getLong("pos");
            Set<Integer> ys = new HashSet<>();
            for (int y : entry.getIntArray("ys")) {
                ys.add(y);
            }
            if (!ys.isEmpty()) {
                data.marks.put(pos, ys);
            }
        }
        return data;
    }

    @Override
    public CompoundTag save(CompoundTag tag) {
        ListTag list = new ListTag();
        for (Map.Entry<Long, Set<Integer>> e : marks.entrySet()) {
            CompoundTag entry = new CompoundTag();
            entry.putLong("pos", e.getKey());
            entry.putIntArray("ys", e.getValue().stream().mapToInt(Integer::intValue).toArray());
            list.add(entry);
        }
        tag.put("marks", list);
        return tag;
    }
}
