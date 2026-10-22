package com.example.testfull.fengshui

/**
 * FengshuiChecker.kt — L1 判定器主入口（先做 6 条高频规则）
 *
 * 用法（Activity/Service 内）：
 *   val scene = RuleLibrary.loadScene(assets, "fengshui/sample_layout.json")
 *   val rules = RuleLibrary.loadRules(assets, "fengshui/fengshui_rules_v1.json")
 *   val violations = FengshuiChecker.check(scene, rules)
 *
 * 输出 List<Violation> 交给 L3 ViolationCardRenderer 渲染 AR 卡片。
 */
object FengshuiChecker {

    fun check(scene: Scene, rules: Map<String, RuleMeta>, params: Params = Params()): List<Violation> {
        val raw = listOf(
            fsBed001(scene, params), fsBed002(scene, params), fsEnt001(scene, params),
            fsEnt003(scene, params), fsKit001(scene, params), fsGen001(scene, params),
        ).flatten()
        return raw.mapNotNull { r ->
            val meta = rules[r.first] ?: return@mapNotNull null
            if (!meta.defaultOn) return@mapNotNull null  // 用户关闭的规则跳过
            var sug = meta.suggestionTemplate
            r.second.forEachIndexed { i, oid ->
                sug = sug.replace("{object_id${i + 1}}", oid)
                if (i == 0) sug = sug.replace("{object_id}", oid)
            }
            Violation(
                ruleId = r.first, objects = r.second, evidence = r.third,
                name = meta.name, severity = meta.severity,
                violationText = meta.violationText, suggestion = sug,
            )
        }
    }

    /** 门扇开启方向（进房方向）：显式 swing 优先；entry 默认 = normal，内门默认 = -normal */
    private fun doorSwing(door: Door): Vec =
        door.swing ?: if (door.kind == "entry") door.normal else Vec(-door.normal.x, -door.normal.y)

    // ---------- FS-BED-001 床头靠实墙（对每张床） ----------
    private fun fsBed001(s: Scene, P: Params): List<Triple<String, List<String>, Map<String, Double>>> {
        val out = mutableListOf<Triple<String, List<String>, Map<String, Double>>>()
        for (bed in s.furniture.filter { it.type == "bed" }) {
            val headMid = GeomUtils.backMidpoint(bed)
            var best: Double? = null
            var bestWall: Wall? = null
            for (w in s.walls) {
                if (!w.solid || w.isWindowWall) continue
                val d = GeomUtils.pointSegDist(headMid, w.a, w.b)
                if (best == null || d < best) { best = d; bestWall = w }
            }
            val gap = best ?: continue
            val wall = bestWall ?: continue
            if (gap > P.gapHeadWall || wall.length() < bed.size.first) {
                out.add(Triple("FS-BED-001", listOf(bed.id, wall.id), mapOf(
                    "head_gap_to_solid_wall" to rnd(gap), "gap_max" to P.gapHeadWall,
                    "wall_len" to rnd(wall.length()), "bed_width" to bed.size.first)))
            }
        }
        return out
    }

    // ---------- FS-BED-002 门冲床（对每张床 × 每扇门） ----------
    private fun fsBed002(s: Scene, P: Params): List<Triple<String, List<String>, Map<String, Double>>> {
        val out = mutableListOf<Triple<String, List<String>, Map<String, Double>>>()
        for (bed in s.furniture.filter { it.type == "bed" }) {
            val corners = GeomUtils.rectCorners(bed)
            val headMid = GeomUtils.backMidpoint(bed)
            for (door in s.doors) {
                if (door.kind == "balcony") continue
                val swing = doorSwing(door)
                val dist = GeomUtils.distPointRect(door.center, corners)
                if (dist >= P.distDoorBed) continue
                val wall = s.wallOf(door.wallId)
                if (wall != null &&
                    GeomUtils.pointSegDist(headMid, wall.a, wall.b) < P.headboardOnDoorWall) {
                    continue // 床头就在门这面墙上，不算门冲
                }
                if (GeomUtils.cornerInFan(door.center, swing, P.angleDoorFan, corners)) {
                    out.add(Triple("FS-BED-002", listOf(bed.id, door.id), mapOf(
                        "door_to_bed_dist" to rnd(dist), "dist_max" to P.distDoorBed,
                        "fan_half_angle" to P.angleDoorFan)))
                }
            }
        }
        return out
    }

    // ---------- FS-ENT-001 大门对卫生间门 ----------
    private fun fsEnt001(s: Scene, P: Params): List<Triple<String, List<String>, Map<String, Double>>> {
        val entry = s.doors.firstOrNull { it.kind == "entry" } ?: return emptyList()
        val toilet = s.doors.firstOrNull { it.kind == "toilet" } ?: return emptyList()
        val dist = (toilet.center - entry.center).len()
        val rel = GeomUtils.angleDeg(entry.normal, toilet.normal)
        if (dist < 3.0 && rel >= 160.0 && GeomUtils.los(s, entry.center, toilet.center)) {
            return listOf(Triple("FS-ENT-001", listOf(entry.id, toilet.id), mapOf(
                "center_dist" to rnd(dist), "dist_max" to 3.0, "normal_angle_deg" to rnd(rel))))
        }
        return emptyList()
    }

    // ---------- FS-ENT-003 穿堂煞 ----------
    private fun fsEnt003(s: Scene, P: Params): List<Triple<String, List<String>, Map<String, Double>>> {
        val entry = s.doors.firstOrNull { it.kind == "entry" } ?: return emptyList()
        val targets = s.windows.map { it.id to it.center } +
                s.doors.filter { it.kind == "balcony" }.map { it.id to it.center }
        for ((tid, tc) in targets) {
            val line = tc - entry.center
            if (line.len() < 1e-9) continue
            val ang = GeomUtils.angleDeg(entry.normal, line)
            if (ang < P.angleAligned && GeomUtils.los(s, entry.center, tc)) {
                return listOf(Triple("FS-ENT-003", listOf(entry.id, tid), mapOf(
                    "axis_angle_deg" to rnd(ang), "angle_tol" to P.angleAligned)))
            }
        }
        return emptyList()
    }

    // ---------- FS-KIT-001 灶-水槽间距 ----------
    private fun fsKit001(s: Scene, P: Params): List<Triple<String, List<String>, Map<String, Double>>> {
        val stove = s.find("stove") ?: return emptyList()
        val sink = s.find("sink") ?: return emptyList()
        val gap = GeomUtils.rectGap(GeomUtils.rectCorners(stove), GeomUtils.rectCorners(sink))
        if (gap < P.gapStoveSink) {
            return listOf(Triple("FS-KIT-001", listOf(stove.id, sink.id), mapOf(
                "gap" to rnd(gap), "gap_min" to P.gapStoveSink)))
        }
        return emptyList()
    }

    // ---------- FS-GEN-001 内门对冲 ----------
    private fun fsGen001(s: Scene, P: Params): List<Triple<String, List<String>, Map<String, Double>>> {
        val inner = s.doors.filter { it.kind != "entry" && it.kind != "balcony" }
        for (i in inner.indices) for (j in i + 1 until inner.size) {
            val a = inner[i]; val b = inner[j]
            val dist = (b.center - a.center).len()
            if (dist >= 3.0) continue
            val ab = b.center - a.center
            val ba = a.center - b.center
            val angA = GeomUtils.angleDeg(a.normal, ab)
            val angB = GeomUtils.angleDeg(b.normal, ba)
            if (angA < P.angleDoorFan && angB < P.angleDoorFan &&
                GeomUtils.los(s, a.center, b.center)) {
                return listOf(Triple("FS-GEN-001", listOf(a.id, b.id), mapOf(
                    "center_dist" to rnd(dist), "angle_a_deg" to rnd(angA),
                    "angle_b_deg" to rnd(angB))))
            }
        }
        return emptyList()
    }

    private fun rnd(v: Double) = kotlin.math.round(v * 1000.0) / 1000.0
}
