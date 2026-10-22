package com.example.testfull.fengshui

import android.util.Log
import com.example.testfull.content.FloorPlan
import com.example.testfull.content.OpeningType
import com.example.testfull.content.PlanPoint
import com.example.testfull.content.PlacedSummary
import com.example.testfull.content.categorizeModel
import java.util.Locale

private const val TAG = "Fengshui"

/**
 * 把「当前户型 + 已摆家具快照」转成风水引擎的 2D 俯视场景。
 *
 * 坐标映射（Scene 为 2D 俯视 y-up）：世界 x 直接作场景 x，世界 z 映射为场景 y。
 * 户型先 [FloorPlan.normalized] 再减去 bounds 中心，与摆放模块的 navigation-root
 * 本地空间（localFootprint / placedSummaries）完全一致。
 *
 * - walls：PlanWall → 实体墙；该墙含 WINDOW opening 时 isWindowWall = true（FS-BED-001
 *   不认窗墙当床头靠墙）。
 * - doors：所有 DOOR 一律 kind = "entry"；normal 取墙方向单位法线并朝向房间质心
 *   （门的判定锥朝房内才有意义）。
 * - windows：同 normals 规则。
 * - furniture：宽/深/高用该对象自己的 halfExtents × scale（不是当前 ghost 的）。
 *   headingDeg = 归一化(90 - yawDegrees)：yaw 是模型 glTF 前向（+Z）在世界 XZ 的方位角，
 *   headingVec = (cos, sin)，故 heading = 90° - yaw 把模型前向映射为场景朝向；
 *   语义上 heading = 脚朝方向，床头在反向（FS-BED-001 用 backMidpoint）。
 *
 * 任何一步失败整体返回 null（不抛），调用方静默跳过即可。
 */
internal fun buildLiveScene(
    plan: FloorPlan,
    placed: List<PlacedSummary>,
): Scene? {
    return try {
        val normalized = plan.normalized()
        if (normalized.walls.isEmpty()) return null
        val bounds = normalized.bounds()
        fun toScene(p: PlanPoint) =
            Vec((p.x - bounds.centerX).toDouble(), (p.z - bounds.centerZ).toDouble())

        // 房间质心（墙端点平均）：用于把门/窗法线统一朝向房内。
        val centroid =
            Vec(
                normalized.walls.sumOf { (it.start.x + it.end.x).toDouble() } /
                    (normalized.walls.size * 2) - bounds.centerX,
                normalized.walls.sumOf { (it.start.z + it.end.z).toDouble() } /
                    (normalized.walls.size * 2) - bounds.centerZ,
            )

        val walls =
            normalized.walls.map { w ->
                Wall(
                    id = w.id.toString(),
                    a = toScene(w.start),
                    b = toScene(w.end),
                    solid = true,
                    isWindowWall =
                        normalized.openings.any {
                            it.wallId == w.id && it.type == OpeningType.WINDOW
                        },
                )
            }
        val wallById = normalized.walls.associateBy { it.id }
        val doors = mutableListOf<Door>()
        val windows = mutableListOf<Window2D>()
        normalized.openings.forEach { opening ->
            val wall = wallById[opening.wallId] ?: return@forEach
            val center = toScene(opening.worldPosition(wall))
            val dir = (toScene(wall.end) - toScene(wall.start)).unit()
            var normal = Vec(-dir.y, dir.x)
            val toCentroid = centroid - center
            if (normal.dot(toCentroid) < 0) normal = Vec(-normal.x, -normal.y)
            when (opening.type) {
                OpeningType.DOOR ->
                    doors +=
                        Door(
                            id = "door-wall${wall.id}",
                            kind = "entry",
                            center = center,
                            normal = normal,
                            width = opening.width.toDouble(),
                            wallId = wall.id.toString(),
                        )
                OpeningType.WINDOW ->
                    windows +=
                        Window2D(
                            id = "win-wall${wall.id}",
                            center = center,
                            normal = normal,
                            width = opening.width.toDouble(),
                        )
            }
        }
        val furniture =
            placed.map { p ->
                val width = (p.halfExtents.x * 2f * p.scale).toDouble()
                val depth = (p.halfExtents.z * 2f * p.scale).toDouble()
                val height = (p.halfExtents.y * 2f * p.scale).toDouble()
                val heading = ((90.0 - p.yawDegrees.toDouble()) % 360.0 + 360.0) % 360.0
                Furniture(
                    id = p.modelName,
                    type = categorizeModel(p.modelName).lowercase(Locale.US),
                    center = Vec(p.x.toDouble(), p.z.toDouble()),
                    headingDeg = heading,
                    size = width to depth,
                    height = height,
                )
            }
        Scene(walls, doors, windows, furniture)
    } catch (t: Throwable) {
        Log.w(TAG, "fengshui: buildLiveScene failed", t)
        null
    }
}
