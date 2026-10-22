package com.example.testfull.fengshui

import android.content.res.AssetManager
import android.util.Log

/**
 * FengshuiController — P2 运行时接线器。
 *
 * 持有规则元数据表 + 当前 Scene，暴露 recheck() 与 switchScene()。
 * 本阶段只做 Log.i 输出，不修改场景实体（UI 联动留待后续 P3）。
 *
 * 使用方（HomeStage）：
 *   LaunchedEffect(Unit) { FengshuiController.init(context.assets) }
 *
 * 任意方法失败只打日志，不抛 — 避免把运行时风水判定接入错误放大成面板崩溃。
 */
object FengshuiController {
    private const val TAG = "Fengshui"

    @Volatile private var rules: Map<String, RuleMeta> = emptyMap()
    @Volatile private var scene: Scene? = null
    @Volatile private var currentAsset: String? = null

    /** 启动初始化：只加载规则库。[defaultScene] 非 null 时才加载 assets 演示场景。 */
    fun init(assets: AssetManager, defaultScene: String? = null) {
        try {
            rules = RuleLibrary.loadRules(assets, "fengshui/fengshui_rules_v1.json")
            Log.i(TAG, "fengshui: rules loaded (${rules.size} entries)")
        } catch (t: Throwable) {
            Log.e(TAG, "fengshui: loadRules failed", t)
            rules = emptyMap()
        }
        if (defaultScene != null) switchScene(assets, defaultScene)
    }

    /**
     * 活场景接入：把 [buildLiveScene] 构建的当前房间场景喂给引擎，recheck() 优先用它。
     * 演示 JSON 仍保留在 assets，但不再随启动加载。
     */
    fun updateScene(scene: Scene) {
        this.scene = scene
        Log.i(TAG, "fengshui: live scene updated (furniture=${scene.furniture.size})")
    }

    /** 当前场景内的家具数量（0 = 空房间，面板据此显示引导文案）。 */
    fun liveFurnitureCount(): Int = scene?.furniture?.size ?: 0

    /** 切换当前布局 JSON。失败只打日志，scene 保持原值（或 null）。 */
    fun switchScene(assets: AssetManager, assetFileName: String) {
        try {
            scene = RuleLibrary.loadScene(assets, assetFileName)
            currentAsset = assetFileName
            Log.i(
                TAG,
                "fengshui: scene switched to $assetFileName " +
                    "(furniture=${scene?.furniture?.size ?: 0})"
            )
        } catch (t: Throwable) {
            Log.e(TAG, "fengshui: switchScene($assetFileName) failed", t)
        }
    }

    /** 重新判定，返回违规列表并逐条 Log.i 规则 id 与涉及对象。scene 未就绪时返回空。 */
    fun recheck(): List<Violation> {
        val s = scene
        if (s == null) {
            Log.w(TAG, "fengshui: recheck called before scene loaded")
            return emptyList()
        }
        val vs = try {
            FengshuiChecker.check(s, rules)
        } catch (t: Throwable) {
            Log.e(TAG, "fengshui: check threw", t)
            return emptyList()
        }
        Log.i(TAG, String.format("fengshui: %d violations", vs.size))
        for (v in vs) {
            Log.i(
                TAG,
                "  [${v.ruleId}] ${v.name} objs=${v.objects} sev=${v.severity}"
            )
        }
        return vs
    }

    /** 测试/调试入口：只读当前场景文件名。 */
    fun currentAssetName(): String? = currentAsset
}
