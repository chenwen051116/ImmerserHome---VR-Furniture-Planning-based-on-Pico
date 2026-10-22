package com.example.testfull.fengshui

/**
 * GeomUtils.kt — 2D 几何工具（讨论稿第 1 节几何约定的 Kotlin 翻译）
 * 与 Python 参考实现 fengshui_l1.py 逐函数对应。
 */
object GeomUtils {
    private const val EPS = 1e-9

    fun headingVec(deg: Double): Vec {
        val r = Math.toRadians(deg)
        return Vec(kotlin.math.cos(r), kotlin.math.sin(r))
    }

    fun angleDeg(u: Vec, w: Vec): Double {
        val c = (u.dot(w)) / (u.len() * w.len() + 1e-12)
        return Math.toDegrees(kotlin.math.acos(c.coerceIn(-1.0, 1.0)))
    }

    fun pointSegDist(p: Vec, a: Vec, b: Vec): Double {
        val ab = b - a
        val ap = p - a
        val l2 = ab.dot(ab)
        if (l2 < EPS) return ap.len()
        val t = (ap.dot(ab) / l2).coerceIn(0.0, 1.0)
        return (p - (a + ab * t)).len()
    }

    fun segLen(a: Vec, b: Vec) = (b - a).len()

    /** 线段严格相交（端点接触不算） */
    fun segCross(p1: Vec, p2: Vec, q1: Vec, q2: Vec): Boolean {
        fun cross(o: Vec, a: Vec, b: Vec) =
            (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x)
        val d1 = cross(q1, q2, p1); val d2 = cross(q1, q2, p2)
        val d3 = cross(p1, p2, q1); val d4 = cross(p1, p2, q2)
        val e = 1e-9
        return ((d1 > e) != (d2 > e)) && ((d3 > e) != (d4 > e))
    }

    /** 视线连通：不穿过任何实墙内部（端点所在墙除外） */
    fun los(scene: Scene, p1: Vec, p2: Vec): Boolean {
        for (w in scene.walls) {
            if (!w.solid) continue
            if (pointSegDist(p1, w.a, w.b) < 1e-6 ||
                pointSegDist(p2, w.a, w.b) < 1e-6) continue
            if (segCross(p1, p2, w.a, w.b)) return false
        }
        return true
    }

    /** 旋转矩形四角：size=(w,d)，w 垂直于朝向、d 沿朝向 */
    fun rectCorners(f: Furniture): List<Vec> {
        val h = headingVec(f.headingDeg)
        val p = Vec(-h.y, h.x)
        val hw = f.size.first / 2.0
        val hd = f.size.second / 2.0
        val c = f.center
        return listOf(
            c - h * hd - p * hw, c - h * hd + p * hw,
            c + h * hd + p * hw, c + h * hd - p * hw,
        )
    }

    /** 床头/沙发背中点 = 中心 - 朝向 * (depth/2) */
    fun backMidpoint(f: Furniture): Vec = f.center - headingVec(f.headingDeg) * (f.size.second / 2.0)

    fun pointInRect(p: Vec, corners: List<Vec>): Boolean {
        var sign = 0
        for (i in corners.indices) {
            val a = corners[i]; val b = corners[(i + 1) % corners.size]
            val c = (b.x - a.x) * (p.y - a.y) - (b.y - a.y) * (p.x - a.x)
            if (kotlin.math.abs(c) < 1e-12) continue
            val s = if (c > 0) 1 else -1
            if (sign == 0) sign = s else if (s != sign) return false
        }
        return true
    }

    fun rectsIntersect(c1: List<Vec>, c2: List<Vec>): Boolean {
        if (c1.any { pointInRect(it, c2) }) return true
        if (c2.any { pointInRect(it, c1) }) return true
        for (i in 0 until 4) {
            val a1 = c1[i]; val a2 = c1[(i + 1) % 4]
            for (j in 0 until 4) {
                if (segCross(a1, a2, c2[j], c2[(j + 1) % 4])) return true
            }
        }
        return false
    }

    /** 不相交旋转矩形的最小间隙（相交返回 0） */
    fun rectGap(c1: List<Vec>, c2: List<Vec>): Double {
        if (rectsIntersect(c1, c2)) return 0.0
        var best = Double.MAX_VALUE
        for (i in 0 until 4) {
            val a1 = c1[i]; val a2 = c1[(i + 1) % 4]
            for (p in c2) best = minOf(best, pointSegDist(p, a1, a2))
        }
        for (j in 0 until 4) {
            val b1 = c2[j]; val b2 = c2[(j + 1) % 4]
            for (p in c1) best = minOf(best, pointSegDist(p, b1, b2))
        }
        return best
    }

    fun distPointRect(p: Vec, corners: List<Vec>): Double {
        if (pointInRect(p, corners)) return 0.0
        var best = Double.MAX_VALUE
        for (i in corners.indices) {
            best = minOf(best, pointSegDist(p, corners[i], corners[(i + 1) % corners.size]))
        }
        return best
    }

    /** 任一角点落在以 center 为顶点、normal 为轴、±halfAngle 的视线锥内 */
    fun cornerInFan(center: Vec, normal: Vec, halfAngle: Double, corners: List<Vec>): Boolean {
        for (c in corners) {
            val d = c - center
            if (d.len() < 1e-9) return true
            if (angleDeg(normal, d) <= halfAngle) return true
        }
        return false
    }
}
