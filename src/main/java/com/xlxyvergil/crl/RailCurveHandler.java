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


import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

public class RailCurveHandler {

    private static final int ENDPOINT_DISTANCE = 9;
    private static final int MAX_RETRIES = 5;
    private static final int MAX_CHUNKS_PER_TICK = 4;
    private static int processedThisTick = 0;

    public record RailwayMark(int railY, boolean needsCurves) {}
    private static final Map<Long, RailwayMark> railwayMarks = new ConcurrentHashMap<>();
    private static final ConcurrentLinkedQueue<DeferredCurve> deferredQueue = new ConcurrentLinkedQueue<>();

    private record EdgeTrack(BlockPos endpointPos, Vec3 axis, TrackShape shape) {}
    private record DeferredCurve(ServerLevel level, ChunkPos chunkPos, int railY, boolean needsCurves, int retries) {}

    public static void markRailway(int chunkX, int chunkZ, int railY, boolean needsCurves) {
        railwayMarks.put(ChunkPos.asLong(chunkX, chunkZ), new RailwayMark(railY, needsCurves));
    }

    @SubscribeEvent(priority = EventPriority.HIGH)
    public static void onChunkLoad(ChunkEvent.Load event) {
        if (!(event.getLevel() instanceof ServerLevel level)) return;

        ChunkPos chunkPos = event.getChunk().getPos();
        RailwayMark railMark = railwayMarks.remove(ChunkPos.asLong(chunkPos.x, chunkPos.z));
        if (railMark == null) return;

        deferredQueue.add(new DeferredCurve(level, chunkPos, railMark.railY(), railMark.needsCurves(), 0));
    }

    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;

        boolean hadWork = false;

        if (!deferredQueue.isEmpty() && processedThisTick < MAX_CHUNKS_PER_TICK) {
            processedThisTick++;
            DeferredCurve entry = deferredQueue.poll();
            if (entry != null) {
                try {
                    processChunk(entry.level, entry.chunkPos, entry.railY(), entry.needsCurves(), entry.retries());
                    hadWork = true;
                } catch (Exception e) {
                    if (entry.retries() < MAX_RETRIES) {
                        deferredQueue.add(new DeferredCurve(entry.level, entry.chunkPos, entry.railY(), entry.needsCurves(), entry.retries() + 1));
                    }
                }
            }
        }

        if (deferredQueue.isEmpty()) {
            processedThisTick = 0;
        }

        if (hadWork) {
            for (ServerLevel level : CRLApi.pendingRailUpdates.keySet()) {
                CRLApi.flushPendingRailUpdates(level);
            }
        }
    }

    private static void processChunk(ServerLevel level, ChunkPos chunkPos, int railY, boolean needsCurves, int retries) {
        if (!level.hasChunk(chunkPos.x, chunkPos.z)) {
            if (retries < MAX_RETRIES) {
                deferredQueue.add(new DeferredCurve(level, chunkPos, railY, needsCurves, retries + 1));
            }
            return;
        }

        registerTracksInGraph(level, chunkPos, railY);

        if (needsCurves) {
            boolean neighborsLoaded = level.hasChunk(chunkPos.x - 1, chunkPos.z)
                    && level.hasChunk(chunkPos.x + 1, chunkPos.z)
                    && level.hasChunk(chunkPos.x, chunkPos.z - 1)
                    && level.hasChunk(chunkPos.x, chunkPos.z + 1);

            if (!neighborsLoaded) {
                if (retries < MAX_RETRIES) {
                    deferredQueue.add(new DeferredCurve(level, chunkPos, railY, needsCurves, retries + 1));
                }
                return;
            }

            handleCurves(level, chunkPos, railY);
        }
    }

    public static void registerTracksInGraph(ServerLevel level, ChunkPos chunkPos, int trackY) {
        if (!level.hasChunk(chunkPos.x, chunkPos.z)) return;

        LevelChunk chunk = level.getChunk(chunkPos.x, chunkPos.z);
        int minX = chunkPos.getMinBlockX();
        int minZ = chunkPos.getMinBlockZ();

        Set<BlockPos> visited = new HashSet<>();

        for (int y = trackY; y < trackY + 9; y++) {
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    BlockPos pos = new BlockPos(minX + x, y, minZ + z);
                    if (visited.contains(pos)) continue;

                    BlockState state = chunk.getBlockState(pos);
                    if (state.getBlock() instanceof ITrackBlock) {
                        CRLApi.scheduleRailUpdate(level, pos);
                        markConnectedTracksVisited(chunk, pos, visited);
                    }
                }
            }
        }
    }

    private static void markConnectedTracksVisited(LevelChunk chunk, BlockPos startPos, Set<BlockPos> visited) {
        Set<BlockPos> queue = new HashSet<>();
        queue.add(startPos);
        visited.add(startPos);

        int minX = chunk.getPos().getMinBlockX();
        int minZ = chunk.getPos().getMinBlockZ();
        int maxX = minX + 15;
        int maxZ = minZ + 15;

        while (!queue.isEmpty()) {
            BlockPos pos = queue.iterator().next();
            queue.remove(pos);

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

    private static void handleCurves(ServerLevel level, ChunkPos chunkPos, int railY) {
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
    }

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

        CRLApi.scheduleRailUpdate(level, pos1);
        CRLApi.scheduleRailUpdate(level, pos2);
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
