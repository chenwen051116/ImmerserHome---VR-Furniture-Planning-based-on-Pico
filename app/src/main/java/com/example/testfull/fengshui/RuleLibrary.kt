package com.example.testfull.fengshui

/**
 * L1 风水判定器 — 数据模型与场景加载（对应 Python 参考实现 fengshui_l1.py）
 *
 * 场景 schema（与 PICO AR 侧导出的布局 JSON 对齐，单位：米，2D 俯视 y-up）：
 *   walls[]     {id, a[x,y], b[x,y], solid, is_window_wall}
 *   doors[]     {id, kind(entry/toilet/kitchen/balcony/inner), center, normal, width, wall_id}
 *   windows[]   {id, center, normal, width, wall_id}
 *   furniture[] {id, type, center, heading(deg, 0=+x, 90=+y), size[w,d], height}
 *               heading = 家具朝向（脚朝的方向），床头/沙发背在反向。
 *
 * JSON 解析用 Android 自带 org.json，零新依赖，不用改 Gradle。
 */
import org.json.JSONArray
import org.json.JSONObject

data class Vec(val x: Double, val y: Double) {
    operator fun plus(o: Vec) = Vec(x + o.x, y + o.y)
    operator fun minus(o: Vec) = Vec(x - o.x, y - o.y)
    operator fun times(s: Double) = Vec(x * s, y * s)
    fun dot(o: Vec) = x * o.x + y * o.y
    fun len() = kotlin.math.hypot(x, y)
    fun unit(): Vec {
        val n = len(); return if (n < 1e-12) Vec(0.0, 0.0) else Vec(x / n, y / n)
    }
}

data class Wall(val id: String, val a: Vec, val b: Vec, val solid: Boolean, val isWindowWall: Boolean) {
    fun length() = (b - a).len()
}

data class Door(val id: String, val kind: String, val center: Vec, val normal: Vec,
                val width: Double, val wallId: String?, val swing: Vec? = null)

data class Window2D(val id: String, val center: Vec, val normal: Vec, val width: Double)

data class Furniture(val id: String, val type: String, val center: Vec,
                     val headingDeg: Double, val size: Pair<Double, Double>, val height: Double)

data class Scene(val walls: List<Wall>, val doors: List<Door>,
                 val windows: List<Window2D>, val furniture: List<Furniture>) {
    fun find(type: String) = furniture.firstOrNull { it.type == type }
    fun wallOf(id: String?) = walls.firstOrNull { it.id == id }
}

/** 规则元数据（来自 fengshui_rules_v1.json） */
data class RuleMeta(
    val id: String, val name: String, val severity: String, val defaultOn: Boolean,
    val violationText: String, val suggestionTemplate: String
)

/** 判定参数默认值（讨论稿第 1 节），可被场景 meta.params 覆盖 */
data class Params(
    val gapHeadWall: Double = 0.05,
    val distDoorBed: Double = 2.50,
    val angleDoorFan: Double = 30.0,
    val angleAligned: Double = 15.0,
    val gapStoveSink: Double = 0.60,
    val headboardOnDoorWall: Double = 0.30,
)

/** 单条违规结果 */
data class Violation(
    val ruleId: String,
    val objects: List<String>,
    val evidence: Map<String, Double>,
    val name: String,
    val severity: String,
    val violationText: String,
    val suggestion: String,
)

// ---------- org.json 解析 ----------
private fun JSONArray.vec2(): Vec = Vec(getDouble(0), getDouble(1))

object RuleLibrary {
    /** 从 assets 加载场景（如 assets/fengshui/sample_layout.json） */
    fun loadScene(assets: android.content.res.AssetManager, path: String): Scene {
        val o = JSONObject(assets.open(path).bufferedReader().readText())
        val walls = o.getJSONArray("walls").let { arr ->
            (0 until arr.length()).map { i ->
                val w = arr.getJSONObject(i)
                Wall(w.getString("id"), w.getJSONArray("a").vec2(), w.getJSONArray("b").vec2(),
                     w.optBoolean("solid", true), w.optBoolean("is_window_wall", false))
            }
        }
        val doors = o.getJSONArray("doors").let { arr ->
            (0 until arr.length()).map { i ->
                val d = arr.getJSONObject(i)
                Door(d.getString("id"), d.getString("kind"), d.getJSONArray("center").vec2(),
                     d.getJSONArray("normal").vec2(), d.optDouble("width", 0.9),
                     d.optString("wall_id", null),
                     d.optJSONArray("swing")?.let { Vec(it.getDouble(0), it.getDouble(1)) })
            }
        }
        val wins = o.optJSONArray("windows")?.let { arr ->
            (0 until arr.length()).map { i ->
                val w = arr.getJSONObject(i)
                Window2D(w.getString("id"), w.getJSONArray("center").vec2(),
                         w.getJSONArray("normal").vec2(), w.optDouble("width", 1.0))
            }
        } ?: emptyList()
        val furn = o.getJSONArray("furniture").let { arr ->
            (0 until arr.length()).map { i ->
                val f = arr.getJSONObject(i)
                val size = f.getJSONArray("size")
                Furniture(f.getString("id"), f.getString("type"), f.getJSONArray("center").vec2(),
                          f.optDouble("heading", 0.0), size.getDouble(0) to size.getDouble(1),
                          f.optDouble("height", 0.8))
            }
        }
        return Scene(walls, doors, wins, furn)
    }

    /** 从 assets 加载规则库元数据（assets/fengshui/fengshui_rules_v1.json） */
    fun loadRules(assets: android.content.res.AssetManager, path: String): Map<String, RuleMeta> {
        val o = JSONObject(assets.open(path).bufferedReader().readText())
        val map = mutableMapOf<String, RuleMeta>()
        val keys = o.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val r = o.getJSONObject(k)
            map[k] = RuleMeta(
                id = r.getString("id"),
                name = r.optString("name", k),
                severity = r.optString("severity", "medium"),
                defaultOn = r.optBoolean("default_on", true),
                violationText = r.optString("violation_text", ""),
                suggestionTemplate = r.optString("suggestion_template", ""),
            )
        }
        return map
    }
}
