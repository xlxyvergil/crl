package com.xlxyvergil.crl;

import com.simibubi.create.AllBlocks;
import com.simibubi.create.content.trains.track.BezierConnection;
import com.simibubi.create.content.trains.track.ITrackBlock;
import com.simibubi.create.content.trains.track.TrackBlock;
import com.simibubi.create.content.trains.track.TrackBlockEntity;
import com.simibubi.create.content.trains.track.TrackMaterial;
import com.simibubi.create.content.trains.track.TrackPropagator;
import com.simibubi.create.content.trains.track.TrackShape;
import net.createmod.catnip.data.Couple;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.ChunkEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;

import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * 处理 LostCities 生成的 Create 地铁/铁路轨道。
 *
 * LostCities 通过 ChunkDriver.block() 直接写入方块状态，完全绕过了
 * TrackPropagator.onRailAdded()，导致轨道方块虽然存在于世界中，
 * 但未注册进 Create 的 TrackGraph。列车只看图谱不看方块，
 * 所以会在图谱断头处停住。
 *
 * 解决方案：
 * 1. 不再删除边缘轨道（ChunkDriverMixin 已禁用过滤）
 * 2. RailwaysMixin 生成铁路后调用 markRailway() 存储标记
 * 3. ChunkEvent.Load 时立即调用 TrackPropagator.onRailAdded() 注册图谱，
 *    并为 CR_O 交叉口创建 BezierConnection
 *
 * 高速公路轨道由 CRLApi + KJS highway_track_register.js 处理。
 */
public class RailCurveHandler {

    // 从 cr_o 中心向外延伸的格数，作为弯曲端点
    private static final int ENDPOINT_DISTANCE = 9;

    // 弯曲连接重试的最大次数（邻居区块未加载时）
    private static final int MAX_RETRIES = 5;

    // 铁路标记：由 RailwaysMixin 在 worldgen 时写入
    public record RailwayMark(int railY, boolean needsCurves) {}
    private static final Map<Long, RailwayMark> railwayMarks = new ConcurrentHashMap<>();

    // 重试队列：仅用于弯曲连接（需要邻居区块加载后才能处理）
    private static final ConcurrentLinkedQueue<DeferredCurve> retryQueue = new ConcurrentLinkedQueue<>();

    private record EdgeTrack(BlockPos endpointPos, Vec3 axis, TrackShape shape) {}
    private record DeferredCurve(ServerLevel level, ChunkPos chunkPos, int railY, int retries) {}

    // ==================== 标记接口（供 Mixin 调用） ====================

    /**
     * 由 RailwaysMixin 在 worldgen 时调用，标记区块内有铁路轨道需要处理。
     */
    public static void markRailway(int chunkX, int chunkZ, int railY, boolean needsCurves) {
        railwayMarks.put(ChunkPos.asLong(chunkX, chunkZ), new RailwayMark(railY, needsCurves));
    }

    // ==================== 事件监听 ====================

    /**
     * 区块加载时处理铁路和高速公路轨道。
     * 使用 HIGH 优先级确保在 KJS 监听器之前执行。
     */
    @SubscribeEvent(priority = EventPriority.HIGH)
    public static void onChunkLoad(ChunkEvent.Load event) {
        if (!(event.getLevel() instanceof ServerLevel level)) return;

        ChunkPos chunkPos = event.getChunk().getPos();
        int cx = chunkPos.x;
        int cz = chunkPos.z;

        // 处理铁路标记
        RailwayMark railMark = railwayMarks.remove(ChunkPos.asLong(cx, cz));
        if (railMark == null) return;

        int railY = railMark.railY();

        // 注册轨道进 TrackGraph
        registerTracksInGraph(level, chunkPos, railY);

        // 弯曲连接（仅 CR_O 交叉口）
        if (railMark.needsCurves()) {
            if (!tryHandleCurves(level, chunkPos, railY)) {
                retryQueue.add(new DeferredCurve(level, chunkPos, railY, 0));
            }
        }
    }

    /**
     * 处理重试队列中的弯曲连接。
     */
    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        if (retryQueue.isEmpty()) return;

        ArrayList<DeferredCurve> batch = new ArrayList<>();
        DeferredCurve item;
        while ((item = retryQueue.poll()) != null) {
            batch.add(item);
        }

        for (DeferredCurve entry : batch) {
            try {
                if (!tryHandleCurves(entry.level, entry.chunkPos, entry.railY)) {
                    if (entry.retries < MAX_RETRIES) {
                        retryQueue.add(new DeferredCurve(entry.level, entry.chunkPos, entry.railY, entry.retries + 1));
                    }
                }
            } catch (Exception e) {
                if (entry.retries < MAX_RETRIES) {
                    retryQueue.add(new DeferredCurve(entry.level, entry.chunkPos, entry.railY, entry.retries + 1));
                }
            }
        }
    }

    // ==================== 核心逻辑 ====================

    /**
     * 扫描区块中的轨道方块，调用 TrackPropagator.onRailAdded() 注册进 TrackGraph。
     * 每个 Y 层只需对一个轨道方块调用，propagator 会自动发现所有相连轨道。
     */
    public static void registerTracksInGraph(ServerLevel level, ChunkPos chunkPos, int trackY) {
        if (!level.hasChunk(chunkPos.x, chunkPos.z)) return;

        LevelChunk chunk = level.getChunk(chunkPos.x, chunkPos.z);
        int minX = chunkPos.getMinBlockX();
        int minZ = chunkPos.getMinBlockZ();

        for (int y = trackY; y < trackY + 9; y++) {
            boolean registered = false;
            for (int x = 0; x < 16 && !registered; x++) {
                for (int z = 0; z < 16 && !registered; z++) {
                    BlockPos pos = new BlockPos(minX + x, y, minZ + z);
                    BlockState state = chunk.getBlockState(pos);
                    if (state.getBlock() instanceof ITrackBlock) {
                        TrackPropagator.onRailAdded(level, pos, state);
                        registered = true;
                    }
                }
            }
        }
    }

    /**
     * 尝试处理弯曲连接。需要四个邻居区块都已加载。
     */
    private static boolean tryHandleCurves(ServerLevel level, ChunkPos chunkPos, int railY) {
        if (!level.hasChunk(chunkPos.x, chunkPos.z)) return false;

        boolean neighborsLoaded =
                level.hasChunk(chunkPos.x - 1, chunkPos.z) &&
                level.hasChunk(chunkPos.x + 1, chunkPos.z) &&
                level.hasChunk(chunkPos.x, chunkPos.z - 1) &&
                level.hasChunk(chunkPos.x, chunkPos.z + 1);
        if (!neighborsLoaded) return false;

        LevelChunk chunk = level.getChunk(chunkPos.x, chunkPos.z);
        int minX = chunkPos.getMinBlockX();
        int minZ = chunkPos.getMinBlockZ();

        for (int y = railY; y < railY + 9; y++) {
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    BlockPos pos = new BlockPos(minX + x, y, minZ + z);
                    BlockState state = chunk.getBlockState(pos);
                    if (state.getBlock() instanceof TrackBlock
                            && state.getValue(TrackBlock.SHAPE) == TrackShape.CR_O) {
                        handleJunction(level, pos);
                    }
                }
            }
        }

        return true;
    }

    // ==================== CR_O 弯曲连接 ====================

    private static void handleJunction(ServerLevel level, BlockPos crossPos) {
        EdgeTrack north = findEndpoint(level, crossPos, 0, -1, TrackShape.ZO, new Vec3(0, 0, 1));
        EdgeTrack south = findEndpoint(level, crossPos, 0, 1, TrackShape.ZO, new Vec3(0, 0, -1));
        EdgeTrack west  = findEndpoint(level, crossPos, -1, 0, TrackShape.XO, new Vec3(1, 0, 0));
        EdgeTrack east  = findEndpoint(level, crossPos, 1, 0, TrackShape.XO, new Vec3(-1, 0, 0));

        if (north != null && east != null) createCurve(level, north, east);
        if (north != null && west != null) createCurve(level, north, west);
        if (south != null && east != null) createCurve(level, south, east);
        if (south != null && west != null) createCurve(level, south, west);
    }

    private static EdgeTrack findEndpoint(ServerLevel level, BlockPos from,
                                           int dx, int dz, TrackShape shape, Vec3 axis) {
        BlockPos firstPos = from.offset(dx, 0, dz);
        BlockState firstState = level.getBlockState(firstPos);
        if (!(firstState.getBlock() instanceof TrackBlock)) return null;

        BlockPos targetPos = from.offset(dx * ENDPOINT_DISTANCE, 0, dz * ENDPOINT_DISTANCE);
        BlockState targetState = level.getBlockState(targetPos);

        if (targetState.getBlock() instanceof TrackBlock) {
            return new EdgeTrack(targetPos, axis, shape);
        }

        for (int i = ENDPOINT_DISTANCE - 1; i >= 2; i--) {
            BlockPos pos = from.offset(dx * i, 0, dz * i);
            BlockState state = level.getBlockState(pos);
            if (state.getBlock() instanceof TrackBlock) {
                return new EdgeTrack(pos, axis, shape);
            }
        }
        return null;
    }

    private static void createCurve(ServerLevel level, EdgeTrack edge1, EdgeTrack edge2) {
        BlockPos pos1 = edge1.endpointPos;
        BlockPos pos2 = edge2.endpointPos;

        ensureTrackWithBE(level, pos1, edge1.shape);
        ensureTrackWithBE(level, pos2, edge2.shape);

        BlockState state1 = level.getBlockState(pos1);
        BlockState state2 = level.getBlockState(pos2);

        if (!(state1.getBlock() instanceof ITrackBlock track1) || !(state2.getBlock() instanceof ITrackBlock track2))
            return;

        BlockEntity be1 = level.getBlockEntity(pos1);
        BlockEntity be2 = level.getBlockEntity(pos2);

        if (!(be1 instanceof TrackBlockEntity tbe1) || !(be2 instanceof TrackBlockEntity tbe2))
            return;

        if (tbe1.getConnections().containsKey(pos2))
            return;

        Vec3 axis1 = edge1.axis;
        Vec3 axis2 = edge2.axis;
        Vec3 start1 = track1.getCurveStart(level, pos1, state1, axis1);
        Vec3 start2 = track2.getCurveStart(level, pos2, state2, axis2);
        Vec3 normal1 = track1.getUpNormal(level, pos1, state1).normalize();
        Vec3 normal2 = track2.getUpNormal(level, pos2, state2).normalize();

        BezierConnection connection = new BezierConnection(
                Couple.create(pos1, pos2),
                Couple.create(start1, start2),
                Couple.create(axis1, axis2),
                Couple.create(normal1, normal2),
                true,
                false,
                TrackMaterial.ANDESITE
        );

        tbe1.addConnection(connection);
        tbe2.addConnection(connection.secondary());

        TrackPropagator.onRailAdded(level, pos1, level.getBlockState(pos1));
        TrackPropagator.onRailAdded(level, pos2, level.getBlockState(pos2));
    }

    private static void ensureTrackWithBE(ServerLevel level, BlockPos pos, TrackShape shape) {
        BlockState current = level.getBlockState(pos);
        if (current.getBlock() instanceof TrackBlock) {
            if (!current.getValue(TrackBlock.HAS_BE)) {
                level.setBlock(pos, current.setValue(TrackBlock.HAS_BE, true), Block.UPDATE_ALL);
            }
        } else {
            BlockState trackState = AllBlocks.TRACK.getDefaultState()
                    .setValue(TrackBlock.SHAPE, shape)
                    .setValue(TrackBlock.HAS_BE, true);
            level.setBlock(pos, trackState, Block.UPDATE_ALL);
        }
    }
}
