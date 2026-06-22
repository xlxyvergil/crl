package com.xlxyvergil.crl;

import com.simibubi.create.content.trains.track.BezierConnection;
import com.simibubi.create.content.trains.track.ITrackBlock;
import com.simibubi.create.content.trains.track.TrackBlock;
import com.simibubi.create.content.trains.track.TrackBlockEntity;
import com.simibubi.create.content.trains.track.TrackMaterial;
import com.simibubi.create.content.trains.track.TrackPropagator;
import com.simibubi.create.content.trains.track.TrackShape;
import mcjty.lostcities.LostCities;
import mcjty.lostcities.LostCitiesImp;
import mcjty.lostcities.api.ILostCityInformation;
import mcjty.lostcities.config.LostCityProfile;
import mcjty.lostcities.varia.ChunkCoord;
import mcjty.lostcities.worldgen.IDimensionInfo;
import mcjty.lostcities.worldgen.lost.BuildingInfo;
import mcjty.lostcities.worldgen.lost.Highway;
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
import net.minecraftforge.eventbus.api.SubscribeEvent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

public class CRLApi {

    private static final int MAX_CHUNKS_PER_TICK = 4;
    private static int processedThisTick = 0;

    private static final Map<Long, List<Integer>> highwayMarks = new ConcurrentHashMap<>();
    private static final Map<Long, Integer> crossingMarks = new ConcurrentHashMap<>();

    private static final ConcurrentLinkedQueue<DeferredRegister> deferredRegisterQueue = new ConcurrentLinkedQueue<>();
    private record DeferredRegister(ServerLevel level, int chunkX, int chunkZ, int trackY) {}

    static final Map<ServerLevel, Set<BlockPos>> pendingRailUpdates = new ConcurrentHashMap<>();
    private static boolean isFlushingRailUpdates = false;

    /** 由 HighwaysMixin 在 worldgen 时调用 */
    public static void markHighway(int chunkX, int chunkZ, int trackY) {
        long key = ChunkPos.asLong(chunkX, chunkZ);
        highwayMarks.computeIfAbsent(key, k -> Collections.synchronizedList(new ArrayList<>())).add(trackY);
    }

    /** 由 HighwaysMixin 在 worldgen 时调用（交叉口） */
    public static void markCrossing(int chunkX, int chunkZ, int trackY) {
        crossingMarks.put(ChunkPos.asLong(chunkX, chunkZ), trackY);
    }

    /** KubeJS highway_track_register.js 在 ChunkEvent.Load 时调用 */
    public static List<Integer> consumeHighway(int chunkX, int chunkZ) {
        return highwayMarks.remove(ChunkPos.asLong(chunkX, chunkZ));
    }

    /** KubeJS highway_track_register.js 在 ChunkEvent.Load 时调用 */
    public static Integer consumeCrossing(int chunkX, int chunkZ) {
        return crossingMarks.remove(ChunkPos.asLong(chunkX, chunkZ));
    }

    // ==================== 高速公路交叉检测 ====================

    /**
     * 检查指定 chunk 是否存在高速公路交叉（X 和 Z 方向高速公路在同一层交汇）。
     *
     * @param level  服务端世界
     * @param chunkX chunk X 坐标
     * @param chunkZ chunk Z 坐标
     * @return 高速公路路面 Y 坐标，无交叉时返回 -1
     */
    public static int getHighwayCrossingLevel(ServerLevel level, int chunkX, int chunkZ) {
        try {
            ILostCityInformation lostInfo = LostCities.lostCitiesImp.getLostInfo(level);
            if (lostInfo == null) return -1;
            if (!(lostInfo instanceof LostCitiesImp.LostCityInformation info)) return -1;

            IDimensionInfo provider = info.dimensionInfo();
            ChunkCoord coord = new ChunkCoord(provider.getType(), chunkX, chunkZ);
            LostCityProfile profile = BuildingInfo.getProfile(coord, provider);

            int levelX = Highway.getXHighwayLevel(coord, provider, profile);
            int levelZ = Highway.getZHighwayLevel(coord, provider, profile);

            if (levelX >= 0 && levelZ >= 0 && levelX == levelZ) {
                return profile.GROUNDLEVEL + levelX * 6;
            }
            return -1;
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * 检查指定 chunk 是否存在任意方向的高速公路（X 或 Z）。
     * 返回高速公路路面 Y 坐标，无高速公路时返回 -1。
     * 若两个方向都有，返回较高的那个。
     */
    public static int getHighwayLevel(ServerLevel level, int chunkX, int chunkZ) {
        try {
            ILostCityInformation lostInfo = LostCities.lostCitiesImp.getLostInfo(level);
            if (lostInfo == null) return -1;
            if (!(lostInfo instanceof LostCitiesImp.LostCityInformation info)) return -1;

            IDimensionInfo provider = info.dimensionInfo();
            ChunkCoord coord = new ChunkCoord(provider.getType(), chunkX, chunkZ);
            LostCityProfile profile = BuildingInfo.getProfile(coord, provider);

            int levelX = Highway.getXHighwayLevel(coord, provider, profile);
            int levelZ = Highway.getZHighwayLevel(coord, provider, profile);

            int highwayLevel = Math.max(levelX, levelZ);
            if (highwayLevel < 0) return -1;

            return profile.GROUNDLEVEL + highwayLevel * 6;
        } catch (Exception e) {
            return -1;
        }
    }

    // ==================== TrackGraph 注册 ====================

    /**
     * 扫描区块中的轨道方块，调用 TrackPropagator.onRailAdded() 注册进 TrackGraph。
     * 每个 Y 层只需对一个轨道方块调用，propagator 会自动发现所有相连轨道（包括跨区块的）。
     *
     * @param level  服务端世界
     * @param chunkX chunk X 坐标
     * @param chunkZ chunk Z 坐标
     * @param trackY 轨道 Y 高度（扫描 trackY 到 trackY+8）
     */
    public static void registerTracksInGraph(ServerLevel level, int chunkX, int chunkZ, int trackY) {
        deferredRegisterQueue.add(new DeferredRegister(level, chunkX, chunkZ, trackY));
    }

    private static void doRegisterTracksInGraph(ServerLevel level, int chunkX, int chunkZ, int trackY) {
        if (!level.hasChunk(chunkX, chunkZ)) return;

        LevelChunk chunk = level.getChunk(chunkX, chunkZ);
        int minX = chunk.getPos().getMinBlockX();
        int minZ = chunk.getPos().getMinBlockZ();

        Set<BlockPos> visited = new HashSet<>();

        for (int y = trackY; y < trackY + 9; y++) {
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    BlockPos pos = new BlockPos(minX + x, y, minZ + z);
                    if (visited.contains(pos)) continue;

                    BlockState state = chunk.getBlockState(pos);
                    if (state.getBlock() instanceof ITrackBlock) {
                        scheduleRailUpdate(level, pos);
                        markConnectedTracksVisited(level, chunk, pos, visited);
                    }
                }
            }
        }
    }

    private static void markConnectedTracksVisited(ServerLevel level, LevelChunk chunk, BlockPos startPos, Set<BlockPos> visited) {
        List<BlockPos> queue = new ArrayList<>();
        queue.add(startPos);
        visited.add(startPos);

        int minX = chunk.getPos().getMinBlockX();
        int minZ = chunk.getPos().getMinBlockZ();
        int maxX = minX + 15;
        int maxZ = minZ + 15;

        while (!queue.isEmpty()) {
            BlockPos pos = queue.remove(queue.size() - 1);

            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    BlockPos neighbor = pos.offset(dx, 0, dz);

                    if (neighbor.getX() < minX || neighbor.getX() > maxX ||
                        neighbor.getZ() < minZ || neighbor.getZ() > maxZ) {
                        continue;
                    }

                    if (!visited.contains(neighbor)) {
                        BlockState neighborState = chunk.getBlockState(neighbor);
                        if (neighborState.getBlock() instanceof ITrackBlock) {
                            visited.add(neighbor);
                            queue.add(neighbor);
                        }
                    }
                }
            }
        }
    }

    public static void scheduleRailUpdate(ServerLevel level, BlockPos pos) {
        pendingRailUpdates.computeIfAbsent(level, k -> Collections.synchronizedSet(new HashSet<>())).add(pos);
    }

    public static void flushPendingRailUpdates(ServerLevel level) {
        Set<BlockPos> pending = pendingRailUpdates.remove(level);
        if (pending == null || pending.isEmpty()) return;

        isFlushingRailUpdates = true;
        try {
            for (BlockPos pos : pending) {
                if (level.isLoaded(pos)) {
                    BlockState state = level.getBlockState(pos);
                    if (state.getBlock() instanceof ITrackBlock) {
                        TrackPropagator.onRailAdded(level, pos, state);
                    }
                }
            }
        } finally {
            isFlushingRailUpdates = false;
        }
    }

    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;

        boolean hadWork = false;

        if (!deferredRegisterQueue.isEmpty() && processedThisTick < MAX_CHUNKS_PER_TICK) {
            processedThisTick++;
            DeferredRegister entry = deferredRegisterQueue.poll();
            if (entry != null) {
                try {
                    doRegisterTracksInGraph(entry.level(), entry.chunkX(), entry.chunkZ(), entry.trackY());
                    hadWork = true;
                } catch (Exception ignored) {}
            }
        }

        if (deferredRegisterQueue.isEmpty()) {
            processedThisTick = 0;
        }

        if (hadWork && !isFlushingRailUpdates) {
            for (ServerLevel level : pendingRailUpdates.keySet()) {
                flushPendingRailUpdates(level);
            }
        }
    }

    // ==================== 轨道弯曲连接 ====================

    /**
     * 在两个轨道方块之间创建弯曲连接（BezierConnection）。
     * 自动从方块状态推断轴向和材质，兼容 Create 原版铁轨和 Railways 单轨等。
     *
     * @param level 服务端世界
     * @param pos1  第一个端点位置
     * @param pos2  第二个端点位置
     * @return 是否成功创建
     */
    public static boolean createTrackCurve(ServerLevel level, BlockPos pos1, BlockPos pos2) {
        ensureTrackHasBlockEntity(level, pos1);
        ensureTrackHasBlockEntity(level, pos2);

        BlockState state1 = level.getBlockState(pos1);
        BlockState state2 = level.getBlockState(pos2);

        if (!(state1.getBlock() instanceof ITrackBlock track1) || !(state2.getBlock() instanceof ITrackBlock track2)) {
            return false;
        }

        BlockEntity be1 = level.getBlockEntity(pos1);
        BlockEntity be2 = level.getBlockEntity(pos2);

        if (!(be1 instanceof TrackBlockEntity tbe1) || !(be2 instanceof TrackBlockEntity tbe2)) {
            return false;
        }

        if (tbe1.getConnections().containsKey(pos2)) {
            return false;
        }

        Vec3 axis1 = inferAxis(state1, pos1, pos2);
        Vec3 axis2 = inferAxis(state2, pos2, pos1);

        Vec3 start1 = track1.getCurveStart(level, pos1, state1, axis1);
        Vec3 start2 = track2.getCurveStart(level, pos2, state2, axis2);
        Vec3 normal1 = track1.getUpNormal(level, pos1, state1).normalize();
        Vec3 normal2 = track2.getUpNormal(level, pos2, state2).normalize();

        TrackMaterial material = TrackMaterial.ANDESITE;
        if (state1.getBlock() instanceof TrackBlock tb) {
            material = tb.getMaterial();
        }

        BezierConnection connection = new BezierConnection(
                Couple.create(pos1, pos2),
                Couple.create(start1, start2),
                Couple.create(axis1, axis2),
                Couple.create(normal1, normal2),
                true,
                false,
                material
        );

        tbe1.addConnection(connection);
        tbe2.addConnection(connection.secondary());

        scheduleRailUpdate(level, pos1);
        scheduleRailUpdate(level, pos2);
        return true;
    }

    // ==================== 轨道辅助方法 ====================

    /**
     * 从起始位置沿指定方向（同 Y 高度）搜索 TrackBlock，返回找到的位置。
     *
     * @param level       服务端世界
     * @param from        起始位置
     * @param dx          X 方向步进（-1, 0, 1）
     * @param dz          Z 方向步进（-1, 0, 1）
     * @param maxDistance  最大搜索距离
     * @return 找到的 TrackBlock 位置，未找到返回 null
     */
    public static BlockPos findTrackEndpoint(ServerLevel level, BlockPos from, int dx, int dz, int maxDistance) {
        BlockPos firstPos = from.offset(dx, 0, dz);
        BlockState firstState = level.getBlockState(firstPos);
        if (!(firstState.getBlock() instanceof TrackBlock)) return null;

        for (int i = maxDistance; i >= 2; i--) {
            BlockPos pos = from.offset(dx * i, 0, dz * i);
            BlockState state = level.getBlockState(pos);
            if (state.getBlock() instanceof TrackBlock) {
                return pos;
            }
        }
        return null;
    }

    /**
     * 扫描指定 chunk 某一 Y 层的所有 CR_O（交叉型）轨道方块位置。
     */
    public static List<BlockPos> findCrossings(ServerLevel level, int chunkX, int chunkZ, int y) {
        List<BlockPos> result = new ArrayList<>();
        if (!level.hasChunk(chunkX, chunkZ)) return result;
        LevelChunk chunk = level.getChunk(chunkX, chunkZ);

        int startX = chunk.getPos().getMinBlockX();
        int startZ = chunk.getPos().getMinBlockZ();

        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                BlockPos pos = new BlockPos(startX + x, y, startZ + z);
                BlockState state = chunk.getBlockState(pos);
                if (state.getBlock() instanceof TrackBlock
                        && state.getValue(TrackBlock.SHAPE) == TrackShape.CR_O) {
                    result.add(pos);
                }
            }
        }
        return result;
    }

    /**
     * 扫描指定 chunk 某一 Y 层，四条边上的 TrackBlock 位置。
     * 用于找到贴边轨道，然后向外延伸获取弯曲端点。
     */
    public static List<BlockPos> findEdgeTracks(ServerLevel level, int chunkX, int chunkZ, int y) {
        List<BlockPos> result = new ArrayList<>();
        if (!level.hasChunk(chunkX, chunkZ)) return result;

        int minX = chunkX << 4;
        int minZ = chunkZ << 4;

        for (int i = 0; i < 16; i++) {
            // 北边：local_z=0
            BlockPos n = new BlockPos(minX + i, y, minZ);
            if (level.getBlockState(n).getBlock() instanceof TrackBlock) result.add(n);
            // 南边：local_z=15
            BlockPos s = new BlockPos(minX + i, y, minZ + 15);
            if (level.getBlockState(s).getBlock() instanceof TrackBlock) result.add(s);
        }
        for (int i = 1; i < 15; i++) {
            // 西边：local_x=0
            BlockPos w = new BlockPos(minX, y, minZ + i);
            if (level.getBlockState(w).getBlock() instanceof TrackBlock) result.add(w);
            // 东边：local_x=15
            BlockPos e = new BlockPos(minX + 15, y, minZ + i);
            if (level.getBlockState(e).getBlock() instanceof TrackBlock) result.add(e);
        }
        return result;
    }

    /**
     * 确保指定位置的 TrackBlock 拥有 BlockEntity（HAS_BE = true）。
     * 创建弯曲连接前必须调用此方法。
     */
    public static void ensureTrackHasBlockEntity(ServerLevel level, BlockPos pos) {
        BlockState current = level.getBlockState(pos);
        if (current.getBlock() instanceof TrackBlock) {
            if (!current.getValue(TrackBlock.HAS_BE)) {
                level.setBlock(pos, current.setValue(TrackBlock.HAS_BE, true), Block.UPDATE_ALL);
            }
        }
    }

    // ==================== 内部方法 ====================

    /**
     * 根据轨道形状和目标位置推断弯曲轴向。
     */
    private static Vec3 inferAxis(BlockState state, BlockPos myPos, BlockPos otherPos) {
        if (!(state.getBlock() instanceof TrackBlock)) {
            return new Vec3(1, 0, 0);
        }

        TrackShape shape = state.getValue(TrackBlock.SHAPE);
        if (shape == TrackShape.ZO) {
            return new Vec3(0, 0, otherPos.getZ() > myPos.getZ() ? 1 : -1);
        } else if (shape == TrackShape.XO) {
            return new Vec3(otherPos.getX() > myPos.getX() ? 1 : -1, 0, 0);
        } else {
            Vec3 dir = new Vec3(otherPos.getX() - myPos.getX(), 0, otherPos.getZ() - myPos.getZ()).normalize();
            return dir;
        }
    }
}
