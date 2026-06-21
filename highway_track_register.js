// CRL 高速公路轨道处理（TrackGraph 注册 + 交叉口弯曲）
//
// 边缘轨道由 LostCities 正常生成，不再删除。
// TrackGraph 注册由 CRLApi.registerTracksInGraph() 完成。
// 交叉口弯曲由 CRLApi.createTrackCurve() 完成。
//
// 流程：
// 1. HighwaysMixin（worldgen）→ ChunkMarkManager.markHighway() + markCrossing()
// 2. ChunkEvent.Load → 读取标记 → 注册 TrackGraph + 创建弯曲

var BlockPos = Java.loadClass('net.minecraft.core.BlockPos')

// 端点向外延伸格数
var OUTWARD = 3

var crossingQueue = []

ForgeEvents.onEvent('net.minecraftforge.event.level.ChunkEvent$Load', function (event) {
    var level = event.getLevel()
    // 只处理服务端
    if (level.isClientSide()) return

    var CRLApi = Java.loadClass('com.xlxyvergil.crl.CRLApi')
    var chunk = event.getChunk()
    var chunkPos = chunk.getPos()
    var cx = chunkPos.x
    var cz = chunkPos.z

    var trackYList = CRLApi.consumeHighway(cx, cz)
    var crossingY = CRLApi.consumeCrossing(cx, cz)

    if (trackYList == null && crossingY == null) return

    // 第一步：注册轨道进 TrackGraph
    if (trackYList != null) {
        for (var i = 0; i < trackYList.size(); i++) {
            CRLApi.registerTracksInGraph(level, cx, cz, trackYList.get(i))
        }
    }

    // 第二步：如果是交叉口，入队等待处理弯曲
    if (crossingY != null) {
        crossingQueue.push({
            level: level,
            cx: cx,
            cz: cz,
            crossingY: parseInt(crossingY)
        })
    }
})

ForgeEvents.onEvent('net.minecraftforge.event.TickEvent$ServerTickEvent', function (event) {
    if (event.phase.toString() != 'END') return
    if (crossingQueue.length == 0) return

    var entry = crossingQueue.shift()
    var CRLApi = Java.loadClass('com.xlxyvergil.crl.CRLApi')

    processHighwayCrossing(CRLApi, entry.level, entry.cx, entry.cz, entry.crossingY)
})

function processHighwayCrossing(CRLApi, level, chunkX, chunkZ, trackY) {
    var edgeTracks = CRLApi.findEdgeTracks(level, chunkX, chunkZ, trackY)
    if (edgeTracks.size() < 8) return

    var minX = chunkX * 16
    var minZ = chunkZ * 16

    var north = [], south = [], east = [], west = []
    for (var i = 0; i < edgeTracks.size(); i++) {
        var pos = edgeTracks.get(i)
        var x = pos.getX()
        var z = pos.getZ()
        // findEdgeTracks 返回的是 local 0/15 位置的轨道
        if (z == minZ)           north.push(pos)
        else if (z == minZ + 15) south.push(pos)
        else if (x == minX)      west.push(pos)
        else if (x == minX + 15) east.push(pos)
    }

    if (north.length < 2 || south.length < 2 || east.length < 2 || west.length < 2) return

    north.sort(function(a, b) { return a.getX() - b.getX() })
    east.sort(function(a, b)  { return a.getZ() - b.getZ() })
    south.sort(function(a, b) { return b.getX() - a.getX() })
    west.sort(function(a, b)  { return b.getZ() - a.getZ() })

    var a = north[0], b = north[1]
    var c = east[0],  d = east[1]
    var e = south[0], f = south[1]
    var g = west[0],  h = west[1]

    // h-a: NW
    connectPair(CRLApi, level,
        new BlockPos(h.getX() - OUTWARD, trackY, h.getZ()),
        new BlockPos(a.getX(), trackY, a.getZ() - OUTWARD))
    // b-c: NE
    connectPair(CRLApi, level,
        new BlockPos(b.getX(), trackY, b.getZ() - OUTWARD),
        new BlockPos(c.getX() + OUTWARD, trackY, c.getZ()))
    // d-e: SE
    connectPair(CRLApi, level,
        new BlockPos(d.getX() + OUTWARD, trackY, d.getZ()),
        new BlockPos(e.getX(), trackY, e.getZ() + OUTWARD))
    // f-g: SW
    connectPair(CRLApi, level,
        new BlockPos(f.getX(), trackY, f.getZ() + OUTWARD),
        new BlockPos(g.getX() - OUTWARD, trackY, g.getZ()))
}

function connectPair(CRLApi, level, ep1, ep2) {
    CRLApi.createTrackCurve(level, ep1, ep2)
}
