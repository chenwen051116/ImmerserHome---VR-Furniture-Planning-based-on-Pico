package com.example.testfull.fengshui

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FengshuiCheckerTest — P2 JVM 单元测试（永久回归保护）。
 *
 * 不依赖 Android AssetManager；直接从 src/main/assets/fengshui/ 下读 JSON 文件 +
 * 用 org.json 解析构造 Scene/RuleMeta，再调 FengshuiChecker.check。
 *
 * 验收基准（来自 Python 参考实现 fengshui_l1.py 实测对拍）:
 *   layout_2br_violations → 6 条违规
 *     = FS-BED-001×2(bed-101/bed-201) + FS-BED-002×2(D-bed1/D-bed2)
 *       + FS-KIT-001(gap=0.4m) + FS-GEN-001(D-bed1↔D-bed2, dist=2.2m)
 *   layout_2br_clean       → 0 条违规
 *   sample_layout          → 6 条违规，
 *     rule_id 逐一: FS-BED-001、FS-BED-002、FS-ENT-001、FS-ENT-003、
 *                   FS-KIT-001、FS-GEN-001 各恰好一条
 */
class FengshuiCheckerTest {

    // 单元测试工作目录 = 模块根 app/，所以相对路径指向 src/main/assets/...
    private val rulesPath = "src/main/assets/fengshui/fengshui_rules_v1.json"
    private val violationsPath = "src/main/assets/fengshui/layout_2br_violations.json"
    private val cleanPath = "src/main/assets/fengshui/layout_2br_clean.json"
    private val samplePath = "src/main/assets/fengshui/sample_layout.json"

    // ---------- 自包含 JSON 解析（与 RuleLibrary.loadScene/loadRules 等价，但接受 String） ----------

    private fun JSONArray.vec2(): Vec = Vec(getDouble(0), getDouble(1))

    private fun loadSceneFromFile(path: String): Scene {
        val o = JSONObject(java.io.File(path).readText())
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

    private fun loadRulesFromFile(path: String): Map<String, RuleMeta> {
        val o = JSONObject(java.io.File(path).readText())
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

    // ---------- 三个测试 ----------

    /** 1) layout_2br_violations → 6 条违规 */
    @Test
    fun test_layout_2br_violations_has_6_violations() {
        val scene = loadSceneFromFile(violationsPath)
        val rules = loadRulesFromFile(rulesPath)
        val vs = FengshuiChecker.check(scene, rules)
        assertEquals(6, vs.size)
        // 顺便断言规则 id 组合（验收基准）
        val expectedIds = listOf(
            "FS-BED-001", "FS-BED-001",
            "FS-BED-002", "FS-BED-002",
            "FS-KIT-001",
            "FS-GEN-001",
        ).sorted()
        val actualIds = vs.map { it.ruleId }.sorted()
        // 用 multiset 比较（允许相同 ruleId 重复）
        assertEquals(
            "rule_id multiset mismatch; expected=$expectedIds actual=$actualIds",
            expectedIds, actualIds
        )
    }

    /** 2) layout_2br_clean → 0 条违规 */
    @Test
    fun test_layout_2br_clean_has_0_violations() {
        val scene = loadSceneFromFile(cleanPath)
        val rules = loadRulesFromFile(rulesPath)
        val vs = FengshuiChecker.check(scene, rules)
        // 调试输出：若不为 0，打印实际命中的规则 id 便于分析
        if (vs.isNotEmpty()) {
            val detail = vs.joinToString { "${it.ruleId} objs=${it.objects}" }
            throw AssertionError("expected 0 violations but got ${vs.size}: [$detail]")
        }
        assertEquals(0, vs.size)
    }

    /** 3) sample_layout → 6 条违规，rule_id 各恰好一条 */
    @Test
    fun test_sample_layout_has_6_distinct_rule_violations() {
        val scene = loadSceneFromFile(samplePath)
        val rules = loadRulesFromFile(rulesPath)
        val vs = FengshuiChecker.check(scene, rules)
        assertEquals(6, vs.size)

        val expectedUniqueIds = setOf(
            "FS-BED-001", "FS-BED-002",
            "FS-ENT-001", "FS-ENT-003",
            "FS-KIT-001", "FS-GEN-001",
        )
        val actualUniqueIds = vs.map { it.ruleId }.toSet()
        assertEquals(
            "rule_id set mismatch; expected=$expectedUniqueIds actual=$actualUniqueIds",
            expectedUniqueIds, actualUniqueIds
        )
        // "各恰好一条" → 每个 rule_id 在结果里出现次数 = 1
        for (rid in expectedUniqueIds) {
            val cnt = vs.count { it.ruleId == rid }
            assertEquals("rule $rid should appear exactly once; got $cnt", 1, cnt)
        }
    }
}
