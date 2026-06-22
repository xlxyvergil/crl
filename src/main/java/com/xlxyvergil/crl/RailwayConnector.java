package com.xlxyvergil.crl;

import com.simibubi.create.content.trains.track.*;
import net.createmod.catnip.data.Couple;
import net.createmod.catnip.math.AngleHelper;
import net.createmod.catnip.math.VecHelper;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.*;

/**
 * 轨道弯道连接逻辑：扫描中心区块外一圈（第17格）的轨道，按顺时针方向配对连接。
 * 由 {@link RailwayConnectEvents} 在区块进入玩家加载范围时调用。
 */
public final class RailwayConnector {

    private RailwayConnector() {
    }

    /**
     * 扫描中心区块外一圈（第17格）的轨道，按位置分组后配对连接。
     */
    public static void scanAndConnect(ServerLevel level, int cx, int cz, int trackY) {
        int minX = cx * 16;
        int minZ = cz * 16;
        int maxX = minX + 15;
        int maxZ = minZ + 15;
        double centerX = minX + 7.5;
        double centerZ = minZ + 7.5;

        // 扫描中心区块内边缘（第16格）的所有轨道
        List<BlockPos> allTracks = new ArrayList<>();
        allTracks.addAll(scanOuterRing(level, minX, minZ, maxX, maxZ, trackY, Direction.NORTH));
        allTracks.addAll(scanOuterRing(level, minX, minZ, maxX, maxZ, trackY, Direction.EAST));
        allTracks.addAll(scanOuterRing(level, minX, minZ, maxX, maxZ, trackY, Direction.SOUTH));
        allTracks.addAll(scanOuterRing(level, minX, minZ, maxX, maxZ, trackY, Direction.WEST));

        if (allTracks.isEmpty()) return;

        // 1. 根据端点坐标与中心区块中心坐标的相对位置，判断每个端点属于哪个方向组
        Map<Direction, List<BlockPos>> directionGroups = new HashMap<>();
        directionGroups.put(Direction.NORTH, new ArrayList<>());
        directionGroups.put(Direction.EAST, new ArrayList<>());
        directionGroups.put(Direction.SOUTH, new ArrayList<>());
        directionGroups.put(Direction.WEST, new ArrayList<>());

        for (BlockPos pos : allTracks) {
            Direction dir = getDirectionFromCenter(pos, centerX, centerZ);
            directionGroups.get(dir).add(pos);
        }

        // 2. 每个方向组按顺时针排序（北:西->东, 东:北->南, 南:东->西, 西:南->北）
        sortGroupClockwise(directionGroups.get(Direction.NORTH), Direction.NORTH);
        sortGroupClockwise(directionGroups.get(Direction.EAST), Direction.EAST);
        sortGroupClockwise(directionGroups.get(Direction.SOUTH), Direction.SOUTH);
        sortGroupClockwise(directionGroups.get(Direction.WEST), Direction.WEST);

        // 3. 按顺时针顺序组队：每对取各自最贴近本拐角的端点
        // 北方最后一个 + 东方第一个
        connectPair(level, directionGroups.get(Direction.NORTH), directionGroups.get(Direction.EAST), centerX, centerZ, true, true);
        // 东方最后一个 + 南方第一个
        connectPair(level, directionGroups.get(Direction.EAST), directionGroups.get(Direction.SOUTH), centerX, centerZ, true, true);
        // 南方最后一个 + 西方第一个
        connectPair(level, directionGroups.get(Direction.SOUTH), directionGroups.get(Direction.WEST), centerX, centerZ, true, true);
        // 西方最后一个 + 北方第一个
        connectPair(level, directionGroups.get(Direction.WEST), directionGroups.get(Direction.NORTH), centerX, centerZ, true, true);
    }

    /**
     * 根据端点坐标与中心区块中心坐标的相对位置，判断端点属于哪个方向组。
     */
    private static Direction getDirectionFromCenter(BlockPos pos, double centerX, double centerZ) {
        double dx = pos.getX() - centerX;
        double dz = pos.getZ() - centerZ;

        // 判断主要方向（绝对值大的方向）
        if (Math.abs(dx) > Math.abs(dz)) {
            // 主要在东西方向
            return dx > 0 ? Direction.EAST : Direction.WEST;
        } else {
            // 主要在南北方向
            return dz > 0 ? Direction.SOUTH : Direction.NORTH;
        }
    }

    /**
     * 对同方向组做顺时针排序：北(西->东 x升)、东(北->南 z升)、南(东->西 x降)、西(南->北 z降)。
     * 排序后，顺时针链 N->E->S->W 中取「前组末尾 + 后组开头」即得各拐角两侧最贴近的端点。
     */
    private static void sortGroupClockwise(List<BlockPos> group, Direction dir) {
        switch (dir) {
            case NORTH -> group.sort(Comparator.comparingInt(BlockPos::getX));
            case EAST -> group.sort(Comparator.comparingInt(BlockPos::getZ));
            case SOUTH -> group.sort(Comparator.<BlockPos>comparingInt(BlockPos::getX).reversed());
            case WEST -> group.sort(Comparator.<BlockPos>comparingInt(BlockPos::getZ).reversed());
            default -> {
            }
        }
    }

    /**
     * 扫描中心区块自身内边缘（第16格）指定方向的轨道。
     * 内边缘的格子必属于已加载的中心区块，避免外圈格落在尚未加载的相邻区块而漏检。
     * 顺时针方向：北方从左到右，东方从上到下，南方从右到左，西方从下到上。
     */
    private static List<BlockPos> scanOuterRing(ServerLevel level, int minX, int minZ, int maxX, int maxZ,
                                                int trackY, Direction direction) {
        List<BlockPos> tracks = new ArrayList<>();

        switch (direction) {
            case NORTH -> {
                // 北面内边缘：z = minZ，x 从 minX 到 maxX（从左到右）
                int z = minZ;
                for (int x = minX; x <= maxX; x++) {
                    BlockPos pos = new BlockPos(x, trackY, z);
                    if (hasTrackAt(level, pos)) {
                        tracks.add(pos);
                    }
                }
            }
            case EAST -> {
                // 东面内边缘：x = maxX，z 从 minZ 到 maxZ（从上到下）
                int x = maxX;
                for (int z = minZ; z <= maxZ; z++) {
                    BlockPos pos = new BlockPos(x, trackY, z);
                    if (hasTrackAt(level, pos)) {
                        tracks.add(pos);
                    }
                }
            }
            case SOUTH -> {
                // 南面内边缘：z = maxZ，x 从 maxX 到 minX（从右到左）
                int z = maxZ;
                for (int x = maxX; x >= minX; x--) {
                    BlockPos pos = new BlockPos(x, trackY, z);
                    if (hasTrackAt(level, pos)) {
                        tracks.add(pos);
                    }
                }
            }
            case WEST -> {
                // 西面内边缘：x = minX，z 从 maxZ 到 minZ（从下到上）
                int x = minX;
                for (int z = maxZ; z >= minZ; z--) {
                    BlockPos pos = new BlockPos(x, trackY, z);
                    if (hasTrackAt(level, pos)) {
                        tracks.add(pos);
                    }
                }
            }
        }

        return tracks;
    }

    /**
     * 配对连接两个方向的轨道。
     * @param firstTracks 第一个方向的轨道列表
     * @param secondTracks 第二个方向的轨道列表
     * @param centerX 中心区块X坐标
     * @param centerZ 中心区块Z坐标
     * @param useFirstLast 是否使用第一个方向的最后一个轨道
     * @param useSecondFirst 是否使用第二个方向的第一个轨道
     */
    private static void connectPair(ServerLevel level,
                                   List<BlockPos> firstTracks, List<BlockPos> secondTracks,
                                   double centerX, double centerZ,
                                   boolean useFirstLast, boolean useSecondFirst) {
        if (firstTracks.isEmpty() || secondTracks.isEmpty()) return;

        // 获取要连接的轨道端点（取各自最贴近本拐角的端点）
        BlockPos firstPos = useFirstLast ? firstTracks.get(firstTracks.size() - 1) : firstTracks.get(0);
        BlockPos secondPos = useSecondFirst ? secondTracks.get(0) : secondTracks.get(secondTracks.size() - 1);

        // 3. 根据端点坐标与中心区块中心坐标的相对位置，动态计算各自延伸方向（远离中心）
        Direction firstDir = getExtendDirection(firstPos, centerX, centerZ);
        Direction secondDir = getExtendDirection(secondPos, centerX, centerZ);

        // 两个端点各自独立向外延伸：按总延伸量从小到大遍历，优先最贴近路口的弯道。
        // 不能同步延伸——两条轨道相对路口的距离往往不等，同步延伸会因一侧提前到达轨道末端而漏连。
        int max = 16;
        for (int sum = 0; sum <= max * 2; sum++) {
            for (int i = 0; i <= Math.min(sum, max); i++) {
                int j = sum - i;
                if (j > max) continue;
                BlockPos p1 = firstPos.relative(firstDir, i);
                BlockPos p2 = secondPos.relative(secondDir, j);
                if (!hasTrackAt(level, p1) || !hasTrackAt(level, p2)) continue;
                if (tryConnect(level, p1, p2)) return;
            }
        }
    }

    /**
     * 根据端点坐标与中心区块中心坐标的相对位置，计算延伸方向（远离中心）。
     */
    private static Direction getExtendDirection(BlockPos pos, double centerX, double centerZ) {
        double dx = pos.getX() - centerX;
        double dz = pos.getZ() - centerZ;

        // 判断主要方向（绝对值大的方向），延伸方向为远离中心的方向
        if (Math.abs(dx) > Math.abs(dz)) {
            // 主要在东西方向
            return dx > 0 ? Direction.EAST : Direction.WEST;
        } else {
            // 主要在南北方向
            return dz > 0 ? Direction.SOUTH : Direction.NORTH;
        }
    }

    private static boolean hasTrackAt(ServerLevel level, BlockPos pos) {
        int cx = pos.getX() >> 4;
        int cz = pos.getZ() >> 4;
        if (!level.hasChunk(cx, cz)) return false;
        BlockState state = level.getChunk(cx, cz).getBlockState(pos);
        return state.getBlock() instanceof TrackBlock;
    }

    /** 在两条已存在的直轨道间创建弯曲连接，材质取自实际轨道方块。 */
    private static boolean tryConnect(ServerLevel level, BlockPos pos1, BlockPos pos2) {
        BlockState state1 = level.getBlockState(pos1);
        BlockState state2 = level.getBlockState(pos2);
        if (!(state1.getBlock() instanceof TrackBlock)) return false;
        if (!(state2.getBlock() instanceof TrackBlock)) return false;

        if (!ensureTrackWithBE(level, pos1)) return false;
        if (!ensureTrackWithBE(level, pos2)) return false;

        state1 = level.getBlockState(pos1);
        state2 = level.getBlockState(pos2);
        if (!(state1.getBlock() instanceof ITrackBlock track1)) return false;
        if (!(state2.getBlock() instanceof ITrackBlock track2)) return false;

        BlockEntity be1 = level.getBlockEntity(pos1);
        BlockEntity be2 = level.getBlockEntity(pos2);
        if (!(be1 instanceof TrackBlockEntity tbe1)) return false;
        if (!(be2 instanceof TrackBlockEntity tbe2)) return false;

        if (tbe1.getConnections().containsKey(pos2)) return true;

        BezierConnection connection = computeCurve(level, pos1, state1, track1, pos2, state2, track2);
        if (connection == null) return false;

        tbe1.addConnection(connection);
        tbe2.addConnection(connection.secondary());
        TrackPropagator.onRailAdded(level, pos1, level.getBlockState(pos1));
        TrackPropagator.onRailAdded(level, pos2, level.getBlockState(pos2));
        return true;
    }

    private static boolean ensureTrackWithBE(ServerLevel level, BlockPos pos) {
        BlockState current = level.getBlockState(pos);
        if (!(current.getBlock() instanceof TrackBlock)) return false;
        if (!current.getValue(TrackBlock.HAS_BE)) {
            level.setBlock(pos, current.setValue(TrackBlock.HAS_BE, true), Block.UPDATE_ALL);
        }
        return true;
    }

    private static BezierConnection computeCurve(ServerLevel level,
            BlockPos pos1, BlockState state1, ITrackBlock track1,
            BlockPos pos2, BlockState state2, ITrackBlock track2) {
        Vec3 axis1 = shapeAxis(state1);
        Vec3 axis2 = shapeAxis(state2);
        Vec3 normal1 = track1.getUpNormal(level, pos1, state1).normalize();
        Vec3 normal2 = track2.getUpNormal(level, pos2, state2).normalize();
        Vec3 end1 = track1.getCurveStart(level, pos1, state1, axis1);
        Vec3 end2 = track2.getCurveStart(level, pos2, state2, axis2);

        if (axis1.dot(end2.subtract(end1)) < 0) {
            axis1 = axis1.scale(-1);
            end1 = track1.getCurveStart(level, pos1, state1, axis1);
        }
        Vec3 normedAxis1 = axis1.normalize();
        Vec3 normedAxis2 = axis2.normalize();

        double[] intersect = VecHelper.intersect(end1, end2, normedAxis1, normedAxis2, Direction.Axis.Y);
        boolean parallel = intersect == null;

        if ((parallel && normedAxis1.dot(normedAxis2) > 0)
                || (!parallel && (intersect[0] < 0 || intersect[1] < 0))) {
            axis2 = axis2.scale(-1);
            normedAxis2 = axis2.normalize();
            end2 = track2.getCurveStart(level, pos2, state2, axis2);
            intersect = VecHelper.intersect(end1, end2, normedAxis1, normedAxis2, Direction.Axis.Y);
            parallel = intersect == null;
        }

        if (parallel) return null;

        double a1 = Mth.atan2(normedAxis2.z, normedAxis2.x);
        double a2 = Mth.atan2(normedAxis1.z, normedAxis1.x);
        double angle = a1 - a2;
        double absAscend = Math.abs(end2.subtract(end1).y);

        float absAngle = Math.abs(AngleHelper.deg(angle));
        if (absAngle < 60 || absAngle > 300) return null;

        if (intersect[0] < 0 || intersect[1] < 0) return null;
        double dist1 = Math.abs(intersect[0]);
        double dist2 = Math.abs(intersect[1]);
        double turnSize = Math.min(dist1, dist2) - .1d;
        boolean ninety = (absAngle + .25f) % 90 < 1;
        double minTurnSize = ninety ? 7 : 3.25;
        double turnSizeToFitAscend = minTurnSize
                + (ninety ? Math.max(0, absAscend - 3) * 2 : Math.max(0, absAscend - 1.5) * 1.5);

        if (turnSize < minTurnSize) return null;
        if (turnSize < turnSizeToFitAscend) return null;

        return new BezierConnection(
                Couple.create(pos1, pos2),
                Couple.create(end1, end2),
                Couple.create(normedAxis1, normedAxis2),
                Couple.create(normal1, normal2),
                true, false, track1.getMaterial());
    }

    private static Vec3 shapeAxis(BlockState state) {
        if (state.getBlock() instanceof TrackBlock
                && state.getValue(TrackBlock.SHAPE) == TrackShape.XO)
            return new Vec3(1, 0, 0);
        return new Vec3(0, 0, 1);
    }
}