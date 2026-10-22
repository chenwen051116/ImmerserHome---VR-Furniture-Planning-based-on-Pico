package com.example.testfull.content

import android.util.Log
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.core.tween
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.testfull.BuildConfig
import com.example.testfull.fengshui.FengshuiController
import com.example.testfull.fengshui.buildLiveScene
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.AssetBundle
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.tracking.controller.ControllerTrackingProvider
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.content.SpatialView
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class GeneratedRoomHolder {
    var room: GeneratedRoom? = null
    var revision: Int = -1
}

private class AttachedEnvironmentHolder {
    var environment: AppEnvironment? = null
}

private data class RoomNavigationPosition(
    val x: Float = 0f,
    val z: Float = 0f,
)

/**
 * One-shot anchor bookkeeping. The main panel and launcher are anchored once when the
 * UI rig is (re)activated; the placement HUD snaps once per placement session. None of
 * the panels follow the head afterwards: every transform change redraws the panel
 * surface, which is what made the emulator stutter when they followed every tick.
 */
private class PanelAnchors {
    /** UI rig (main panel + launcher): true once anchored for the current activation. */
    var rigDone = false

    /** Placement HUD: true once snapped for the current placement session. */
    var hudDone = false
}

/** Thread-safe slot for the latest tracking data; providers post off the main thread. */
private class AimState {
    @Volatile var controllerPosition: Vector3? = null
    @Volatile var controllerRotation: Quat? = null
    @Volatile var controllerUpdatedAt: Long = 0L
    @Volatile var hmdPosition: Vector3? = null
    @Volatile var hmdRotation: Quat? = null
    @Volatile var hmdUpdatedAt: Long = 0L
    @Volatile var dropRequested: Boolean = false
    @Volatile var lastTriggerPressed: Boolean = false
    @Volatile var triggerEventCount: Int = 0
}

private const val AIM_UPDATE_INTERVAL_MS = 33L
private const val AIM_SOURCE_STALE_MS = 600L
private const val TAG = "HomeStage"

/**
 * Cap on ITERATE-mode self-improvement turns after the seed layout. Each turn asks the AI to
 * evaluate the just-placed furniture and either confirm (satisfied=true) or return a full
 * revised layout. Three gives the AI room to course-correct without runaway cost.
 */
private const val ITERATE_MAX_ITERATIONS = 3

/** Extra clearance (beyond half the wall thickness) kept between placed objects and walls. */
private const val FOOTPRINT_CLEARANCE_METERS = 0.05f

/**
 * The room's wall segments translated into navigation-root-local coordinates (the generated room
 * recenters the plan around its bounds center), plus the clearance margin for placement.
 */
private fun localFootprint(plan: FloorPlan): Pair<List<PlanWall>, Float> {
    val normalized = plan.normalized()
    if (normalized.walls.isEmpty()) return emptyList<PlanWall>() to 0f
    val bounds = normalized.bounds()
    val walls =
        normalized.walls.map { wall ->
            wall.copy(
                start =
                    PlanPoint(
                        wall.start.x - bounds.centerX,
                        wall.start.z - bounds.centerZ,
                    ),
                end =
                    PlanPoint(
                        wall.end.x - bounds.centerX,
                        wall.end.z - bounds.centerZ,
                    ),
            )
        }
    val margin = normalized.walls.maxOf { it.thickness } / 2f + FOOTPRINT_CLEARANCE_METERS
    return walls to margin
}

/** The plan's doors/windows translated into navigation-root-local coordinates, for the AI. */
private fun localOpenings(plan: FloorPlan): List<OpeningDesc> {
    val normalized = plan.normalized()
    if (normalized.walls.isEmpty()) return emptyList()
    val bounds = normalized.bounds()
    return normalized.openings.mapNotNull { opening ->
        val wall =
            normalized.walls.firstOrNull { it.id == opening.wallId } ?: return@mapNotNull null
        val center = opening.worldPosition(wall)
        OpeningDesc(
            type = opening.type,
            wallId = opening.wallId,
            x = center.x - bounds.centerX,
            z = center.z - bounds.centerZ,
            width = opening.width,
        )
    }
}

private fun defaultRoughness(slot: SurfaceSlot): Float =
    when (slot) {
        SurfaceSlot.WALL -> 0.82f
        SurfaceSlot.FLOOR -> 0.9f
        SurfaceSlot.CEILING -> 0.92f
        SurfaceSlot.DOOR -> 0.68f
        SurfaceSlot.WINDOW -> 0.1f
    }

/**
 * Resolves the per-slot texture selections into loaded [TexturedSurface]s for [generateRoom].
 * Loads happen through [cache] (shared across rebuilds); slots with no selection, an unknown
 * name, or a failed load stay at their default flat material.
 */
private suspend fun resolveRoomTextures(
    selection: Map<SurfaceSlot, String?>,
    catalog: List<TextureSpec>,
    cache: TextureCache,
): RoomTextures {
    suspend fun slot(slot: SurfaceSlot): TexturedSurface? {
        val name = selection[slot] ?: return null
        val spec = catalog.firstOrNull { it.displayName == name } ?: return null
        val base = cache.load(spec.file) ?: return null
        val normal = spec.normalMap?.let { cache.load(it) }
        return TexturedSurface(
            baseColor = base,
            normal = normal,
            roughness = spec.roughness ?: defaultRoughness(slot),
            metallic = spec.metallic ?: 0f,
        )
    }
    return RoomTextures(
        wall = slot(SurfaceSlot.WALL),
        floor = slot(SurfaceSlot.FLOOR),
        ceiling = slot(SurfaceSlot.CEILING),
        door = slot(SurfaceSlot.DOOR),
        window = slot(SurfaceSlot.WINDOW),
    )
}

private enum class MainPanel { RoomPlan, FurnitureLibrary, AiArrange, Settings }

@Composable
fun HomeStage() {
    var selectedEnvironment by remember { mutableStateOf(AppEnvironment.ROOM) }
    var showcaseScene by remember { mutableStateOf<Entity?>(null) }
    var roomAvailable by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("正在构建房间…") }
    var editorExpanded by remember { mutableStateOf(false) }
    // The launcher icon folds every main panel away (or opens them all) with one tap.
    var uiOpen by remember { mutableStateOf(true) }
    // Single active panel in the main switcher (room plan / furniture / AI arrange).
    var activePanel by remember { mutableStateOf(MainPanel.RoomPlan) }
    // Tracks which panel was shown before opening Settings, so "返回" returns there.
    var panelBeforeSettings by remember { mutableStateOf(MainPanel.RoomPlan) }
    // Bumped whenever a provider key/model changes so SettingsPanel rows refresh.
    var aiConfigRevision by remember { mutableIntStateOf(0) }
    var draftPlan by remember { mutableStateOf(demoFloorPlan()) }
    var appliedPlan by remember { mutableStateOf(draftPlan) }
    var applyRevision by remember { mutableIntStateOf(0) }
    var roomNavigationPosition by remember { mutableStateOf(RoomNavigationPosition()) }
    val generatedRoom = remember { GeneratedRoomHolder() }
    val attachedEnvironment = remember { AttachedEnvironmentHolder() }

    // --- Model placement state ---
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // P6 风水：启动只加载规则库；场景改由 syncFengshuiScene() 用活房间数据喂入
    // （静态演示 JSON 保留在 assets，不再随启动加载）。
    LaunchedEffect(Unit) {
        try {
            FengshuiController.init(context.assets)
        } catch (t: Throwable) {
            android.util.Log.w("Fengshui", "fengshui: init threw", t)
        }
    }
    val placementController = remember { PlacementController() }
    val aimState = remember { AimState() }
    val anchors = remember { PanelAnchors() }
    // TEMP DIAG: counts SpatialView update-lambda invocations (plain var, no recomposition).
    var updateDiagTick = 0
    // One-shot anchor pulse: SpatialView's update lambda only re-runs when a state it
    // reads changes, so this counter nudges it while the HUD snap is still pending. It
    // stops as soon as the snap lands — the HUD never moves afterwards.
    var hudAnchorPulse by remember { mutableIntStateOf(0) }
    // Same one-shot pulse for the UI rig: it re-anchors the fixed floating panels whenever
    // the UI opens, retrying until the attachment entities and the first HMD pose are ready.
    var rigAnchorPulse by remember { mutableIntStateOf(0) }
    val controllerProvider = remember { ControllerTrackingProvider() }
    val hmdProvider = remember { HMDTrackingProvider() }
    var availableModels by remember { mutableStateOf<List<LibraryModel>>(emptyList()) }
    var selectedModelName by remember { mutableStateOf<String?>(null) }
    var placementActive by remember { mutableStateOf(false) }
    var modelScale by remember { mutableStateOf(1f) }
    var modelRotation by remember { mutableStateOf(0f) }
    var placedCount by remember { mutableIntStateOf(0) }
    var aimStatus by remember { mutableStateOf("瞄准：待命") }
    var ghostHidden by remember { mutableStateOf(false) }
    // 风水诊断弹窗（P6）：AiArrangePanel「风水诊断」按钮触发，SpatialPopup 玻璃壳内置。
    var fengshuiVisible by remember { mutableStateOf(false) }
    // AI Arrange option toggles. Advanced Thinking prepends the AdventureX fengshui
    // config JSON as a pre-prompt; Plan Mode makes the AI return analysis/suggestions
    // only without placing any furniture; Iterate makes the AI self-evaluate and
    // re-arrange up to ITERATE_MAX_ITERATIONS times until it declares satisfaction.
    var advancedThinking by remember { mutableStateOf(false) }
    var planMode by remember { mutableStateOf(false) }
    var iterateMode by remember { mutableStateOf(false) }

    // --- AI Arrange state ---
    var modelCatalog by remember { mutableStateOf<List<CatalogModel>>(emptyList()) }
    var aiPrompt by remember { mutableStateOf("") }
    var aiBusy by remember { mutableStateOf(false) }
    var aiStatus by remember { mutableStateOf("") }
    // Selected AI provider + model — initialized from the per-provider SharedPreferences
    // (P5 settings UI will let the user switch providers and edit models). The "local"
    // provider mirrors the BuildConfig relay (local.properties ai.api.base/ai.api.models)
    // so existing behavior is preserved until a cloud provider is configured with a key.
    var aiProviderId by remember {
        mutableStateOf(AiProviderRegistry.selectedProviderId(context))
    }
    var aiModel by remember {
        mutableStateOf(AiProviderRegistry.selectedModel(context, aiProviderId))
    }

    // --- Surface texture state ---
    var availableTextures by remember { mutableStateOf<List<TextureSpec>>(emptyList()) }
    var selectedTextures by remember { mutableStateOf<Map<SurfaceSlot, String?>>(emptyMap()) }
    var roomTextures by remember { mutableStateOf(RoomTextures()) }
    val textureCache = remember { TextureCache() }

    // 活场景同步（P6）：把当前户型 + 已摆家具快照喂给风水引擎；构建失败静默跳过。
    // 附带 heading 验证日志：放一张床后对照此输出确认 heading=脚朝方向（床头在反向）。
    fun syncFengshuiScene() {
        val scene =
            buildLiveScene(appliedPlan, placementController.placedSummaries()) ?: return
        FengshuiController.updateScene(scene)
        scene.furniture.forEach {
            android.util.Log.i(
                "Fengshui",
                "live: ${it.id} type=${it.type} heading=${it.headingDeg} " +
                    "size=${it.size.first}x${it.size.second} h=${it.height} " +
                    "@(${it.center.x},${it.center.y})",
            )
        }
    }

    // Single entry point for AI arranging, used by the panel button and the debug hook.
    val runAiArrange: () -> Unit = runAiArrange@{
        Log.w(
            TAG,
            "runAiArrange: busy=$aiBusy promptLen=${aiPrompt.length} " +
                "models=${availableModels.size} catalog=${modelCatalog.size}",
        )
        if (aiBusy) return@runAiArrange
        if (AiProviderRegistry.resolveAiEndpoint(context, aiProviderId, aiModel).apiKey.isEmpty()) {
            aiStatus = "未配置 API 密钥：${AiProviderRegistry.byId(aiProviderId)?.displayName ?: aiProviderId}"
            return@runAiArrange
        }
        scope.launch {
            aiBusy = true
            aiStatus = "正在询问 AI（$aiModel）…"
            try {
                // Scan/measure on demand so the button works even when the user never pressed
                // "Scan models folder".
                if (availableModels.isEmpty()) {
                    availableModels = scanModels(context)
                }
                if (availableTextures.isEmpty()) {
                    availableTextures = scanTextures(context)
                }
                if (modelCatalog.isEmpty()) {
                    aiStatus = "正在测量模型…"
                    modelCatalog = buildCatalog(availableModels)
                }
                if (modelCatalog.isEmpty()) {
                    aiStatus = "没有可用模型，请先将 .glb 文件放入应用的 files/models 文件夹"
                    return@launch
                }
                val (footprintWalls, footprintMargin) = localFootprint(appliedPlan)
                val openings = localOpenings(appliedPlan)
                // Segment the floor plan into separate rooms (zones) so the AI can place
                // furniture per-room instead of clustering at the global center — critical
                // for divided plans like the demo (living room + bedroom with an open
                // passage). Computed in the same navigation-root-local coords as
                // footprintWalls, so room bounds/centroids line up with the AI's coordinate
                // system. Empty for single-room or open plans (the AI falls back to global).
                val detectedRooms = detectRooms(FloorPlan(walls = footprintWalls))
                // Load the AdventureX fengshui/国学 config from assets when Advanced
                // Thinking is on, so it can be prepended to the system prompt.
                val prePrompt =
                    if (advancedThinking) {
                        runCatching {
                            val raw = context.assets
                                .open("adventurex_fengshui_ai_config_v1.json")
                                .bufferedReader()
                                .use { it.readText() }
                            // Distill the 1300-line fengshui JSON into a concise, schema-
                            // compatible prompt. The raw config has its own conflicting
                            // output_schema (scores/issues/recommendations) that confuses
                            // the AI into returning an analysis instead of placements —
                            // distilling keeps the cultural rules but explicitly tells the
                            // AI to still output {placements, notes, textures}.
                            distillFengshuiPrompt(raw)
                        }.getOrElse {
                            Log.w(TAG, "could not load advanced pre-prompt: ${it.message}")
                            null
                        }
                    } else {
                        null
                    }

                // Shared spawn helper: resolves the AI placements against the catalog,
                // frees the ghost, wipes the room, and spawns the new layout. Reports
                // progress via aiStatus while spawning and returns a one-line summary
                // (without notes) the caller can fold into its final status. Used for
                // both the seed turn and each ITERATE turn.
                val spawnLayout: suspend (AiLayout) -> String = { layout ->
                    val resolved =
                        resolveAiPlacements(
                            layout = layout,
                            catalog = modelCatalog,
                            walls = footprintWalls,
                            baseMargin = footprintMargin,
                            rooms = detectedRooms,
                        )
                    // Apply = replace: the AI's layout is the full desired state, which also
                    // covers "move the existing furniture". Free the ghost too: a large one
                    // plus the spawn sequence trips the kernel low-memory killer. It is
                    // rebuilt after the run (see finally).
                    placementController.releaseSelectionGhost()
                    placementController.clearPlaced()
                    var spawned = 0
                    resolved.accepted.forEach { placement ->
                        val placed =
                            placementController.placeFromAi(
                                model = placement.model,
                                x = placement.x,
                                z = placement.z,
                                yawDegrees = placement.yawDegrees,
                                scale = placement.scale,
                            )
                        if (placed) {
                            spawned += 1
                            aiStatus = "正在摆放… $spawned/${resolved.accepted.size}"
                        }
                        // Let frames through between physics spawns (ANR guard for the emulator).
                        delay(200)
                    }
                    placedCount = placementController.placedCount
                    buildString {
                        append("AI 已摆放 $spawned/${layout.placements.size} 件")
                        if (resolved.adjusted.isNotEmpty()) {
                            append(" 已调整：")
                            append(resolved.adjusted.joinToString(", "))
                            append(".")
                        }
                        if (resolved.skipped.isNotEmpty()) {
                            append(" 已跳过：")
                            append(resolved.skipped.joinToString(", "))
                            append(".")
                        }
                    }
                }

                // Helper: apply any texture reskins the AI returned. Rebuilds the room
                // (which destroys placed furniture — always call BEFORE spawnLayout).
                // Returns a "Textures skipped: …" note when entries were ignored.
                val applyTextures: suspend (AiLayout) -> String = { layout ->
                    if (layout.textures.isEmpty()) {
                        ""
                    } else {
                        val resolvedTextures =
                            resolveAiTextures(layout.textures, availableTextures)
                        if (resolvedTextures.resolved.isNotEmpty()) {
                            aiStatus = "正在应用贴图…"
                            selectedTextures =
                                selectedTextures +
                                    resolvedTextures.resolved.mapValues { it.value.displayName }
                            roomTextures =
                                resolveRoomTextures(
                                    selectedTextures,
                                    availableTextures,
                                    textureCache,
                                )
                            val oldRoom = generatedRoom.room
                            applyRevision += 1
                            var waited = 0
                            while (generatedRoom.room === oldRoom && waited < 200) {
                                delay(100)
                                waited++
                            }
                        }
                        if (resolvedTextures.skipped.isNotEmpty()) {
                            " 贴图已跳过：" +
                                resolvedTextures.skipped.joinToString(", ") + "."
                        } else {
                            ""
                        }
                    }
                }

                val layout =
                    requestAiLayout(
                        userPrompt = aiPrompt,
                        walls = footprintWalls,
                        openings = openings,
                        catalog = modelCatalog,
                        currentPlacements = placementController.placedSummaries(),
                        textureCatalog = availableTextures,
                        zoneNotes = appliedPlan.zoneNotes,
                        prePrompt = prePrompt,
                        planMode = planMode,
                        iterate = iterateMode && !planMode,
                        iteration = 0,
                        maxIterations = ITERATE_MAX_ITERATIONS,
                        rooms = detectedRooms,
                        endpoint = AiProviderRegistry.resolveAiEndpoint(
                            context, aiProviderId, aiModel,
                        ),
                    )
                // Plan Mode: the AI returned analysis/suggestions only (no placements).
                // Surface them in the status and skip the spawn/texture steps entirely.
                if (planMode) {
                    val suggestionCount = layout.suggestions.size
                    aiStatus =
                        buildString {
                            append("方案模式 — 共 $suggestionCount 条建议。")
                            layout.notes?.let { append(" $it") }
                            if (layout.suggestions.isNotEmpty()) {
                                append(" • ")
                                append(layout.suggestions.joinToString(" | "))
                            }
                        }
                    return@launch
                }
                // Surface reskins requested by the AI: rebuild the room FIRST (a rebuild
                // destroys placed furniture — which we're about to replace anyway) and wait
                // for it, so the spawns below land in the new room.
                val textureNote = applyTextures(layout)
                val spawnNote = spawnLayout(layout)
                syncFengshuiScene()
                aiStatus =
                    buildString {
                        append(spawnNote)
                        append(textureNote)
                        layout.notes?.let { append(" $it") }
                        append(" · 可点风水诊断查看建议")
                    }

                // ITERATE mode: re-invoke the AI with the now-placed layout and let it
                // self-evaluate. Stops when the AI returns satisfied=true (or an empty
                // revision), or after ITERATE_MAX_ITERATIONS turns. Each turn replaces the
                // room's furniture with the AI's revised layout.
                if (iterateMode) {
                    var lastNotes = layout.notes
                    var iter = 1
                    while (iter <= ITERATE_MAX_ITERATIONS) {
                        aiStatus = "迭代中 $iter/$ITERATE_MAX_ITERATIONS — 正在评估布局…"
                        val iterLayout =
                            requestAiLayout(
                                userPrompt = aiPrompt,
                                walls = footprintWalls,
                                openings = openings,
                                catalog = modelCatalog,
                                currentPlacements = placementController.placedSummaries(),
                                textureCatalog = availableTextures,
                                zoneNotes = appliedPlan.zoneNotes,
                                prePrompt = prePrompt,
                                planMode = false,
                                iterate = true,
                                iteration = iter,
                                maxIterations = ITERATE_MAX_ITERATIONS,
                                previousNotes = lastNotes,
                                rooms = detectedRooms,
                                endpoint = AiProviderRegistry.resolveAiEndpoint(
                                    context, aiProviderId, aiModel,
                                ),
                            )
                        if (iterLayout.satisfied) {
                            aiStatus =
                                buildString {
                                    append("AI 在 $iter 次迭代后满意。")
                                    iterLayout.notes?.let { append(" $it") }
                                }
                            break
                        }
                        // Defensive stop: AI didn't say "satisfied" but also returned no
                        // revision — accept the current layout rather than wiping the room.
                        if (iterLayout.placements.isEmpty()) {
                            aiStatus =
                                buildString {
                                    append("AI 在第 $iter 次迭代停止（无修改）。")
                                    iterLayout.notes?.let { append(" $it") }
                                }
                            break
                        }
                        val iterTextureNote = applyTextures(iterLayout)
                        val iterSpawnNote = spawnLayout(iterLayout)
                        syncFengshuiScene()
                        aiStatus =
                            buildString {
                                append("迭代 $iter/$ITERATE_MAX_ITERATIONS：")
                                append(iterSpawnNote)
                                append(iterTextureNote)
                                iterLayout.notes?.let { append(" $it") }
                            }
                        lastNotes = iterLayout.notes
                        iter += 1
                    }
                }
            } catch (error: AiArrangeException) {
                aiStatus = "AI 错误：${error.message}"
            } catch (error: Exception) {
                aiStatus = "AI 布置失败：${error.message}"
            } finally {
                aiBusy = false
                // The ghost was released to keep memory low during the spawn sequence;
                // rebuild it now so manual placing continues where it left off.
                if (selectedModelName != null) {
                    placementController.reloadSelection()
                }
            }
        }
    }

    // Tracking listeners post into aimState; the main-thread loop below consumes them.
    remember {
        controllerProvider.addListener { data ->
            val pose = data.right ?: data.left
            if (pose != null) {
                aimState.controllerPosition = pose.position
                aimState.controllerRotation = pose.rotation
                aimState.controllerUpdatedAt = System.currentTimeMillis()
            }
        }
        controllerProvider.addControllerActionListener { action ->
            val trigger = action.right.triggerPressed || action.left.triggerPressed
            if (trigger && !aimState.lastTriggerPressed) {
                aimState.dropRequested = true
                aimState.triggerEventCount += 1
            }
            aimState.lastTriggerPressed = trigger
        }
        hmdProvider.addListener { data ->
            aimState.hmdPosition = data.hmdPose.position
            aimState.hmdRotation = data.hmdPose.rotation
            aimState.hmdUpdatedAt = System.currentTimeMillis()
        }
        true
    }

    // HMD tracking runs all the time: the UI panels are anchored once in front of the user
    // when opened (fixed floating windows), and the placement HUD needs the same one-shot
    // anchor. Controller tracking is only needed while placing.
    DisposableEffect(Unit) {
        hmdProvider.start()
        onDispose { hmdProvider.stop() }
    }

    // Anchor the fixed floating UI panels once whenever the UI opens (the initial state is
    // open, so this also fires at startup). The panels used to track the head 1:1 at 20 Hz;
    // every transform change redraws the whole panel surface, which stuttered the emulator.
    // The pulse retries at 10 Hz until the attachment entities and the first HMD pose are
    // ready, then stops — afterwards the panels stay fixed in world space.
    LaunchedEffect(uiOpen) {
        if (uiOpen) {
            anchors.rigDone = false
            while (!anchors.rigDone) {
                rigAnchorPulse += 1
                delay(100)
            }
        }
    }

    // Snap the placement HUD once when placing starts, then leave it fixed until placement
    // ends (the update block resets hudDone on hide, so the next session re-snaps).
    LaunchedEffect(placementActive, selectedModelName) {
        if (placementActive && selectedModelName != null) {
            anchors.hudDone = false
            while (!anchors.hudDone) {
                hudAnchorPulse += 1
                delay(100)
            }
        }
    }

    DisposableEffect(placementActive) {
        if (placementActive) {
            controllerProvider.start()
        }
        onDispose {
            controllerProvider.stop()
            placementController.hideGhost()
        }
    }

    // Main-thread aim/drop loop while placement mode is on. Uses whichever tracking source
    // reported most recently: controllers in headset mode, head gaze otherwise.
    LaunchedEffect(placementActive) {
        if (!placementActive) return@LaunchedEffect
        while (true) {
            val now = System.currentTimeMillis()
            val useController =
                aimState.controllerPosition != null &&
                    aimState.controllerRotation != null &&
                    now - aimState.controllerUpdatedAt <= AIM_SOURCE_STALE_MS
            val useHmd =
                !useController &&
                    aimState.hmdPosition != null &&
                    aimState.hmdRotation != null &&
                    now - aimState.hmdUpdatedAt <= AIM_SOURCE_STALE_MS

            val position: Vector3?
            val rotation: Quat?
            val source: String
            when {
                useController -> {
                    position = aimState.controllerPosition
                    rotation = aimState.controllerRotation
                    source = "controller"
                }
                useHmd -> {
                    position = aimState.hmdPosition
                    rotation = aimState.hmdRotation
                    source = "headset gaze"
                }
                else -> {
                    position = null
                    rotation = null
                    source = "none"
                }
            }

            if (position != null && rotation != null) {
                val userPosition = aimState.hmdPosition ?: position
                placementController.updateAim(position, rotation, userPosition)
            } else {
                placementController.hideGhost()
            }
            if (aimState.dropRequested) {
                aimState.dropRequested = false
                if (placementController.drop()) {
                    placedCount = placementController.placedCount
                    ghostHidden = true
                    syncFengshuiScene()
                }
            }
            val nextStatus =
                if (source == "none") {
                    "瞄准：待命"
                } else {
                    val src = when (source) {
                        "controller" -> "手柄"
                        "headset gaze" -> "视线"
                        else -> source
                    }
                    val target = if (placementController.hasAimTarget) "有" else "无"
                    val blocked =
                        if (placementController.isGhostBlocked)
                            " · 被阻挡（${placementController.blockedReason ?: "无空位"}）"
                        else ""
                    "瞄准：$src · 目标: $target$blocked · 扳机次数: ${aimState.triggerEventCount}"
                }
            if (nextStatus != aimStatus) {
                aimStatus = nextStatus
            }
            delay(AIM_UPDATE_INTERVAL_MS)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            placementController.dispose()
            textureCache.close()
        }
    }

    // Debug-only test hook: an ai_test_prompt.txt pushed into the app's files dir runs the AI
    // arrange flow with that prompt once, then deletes the file. Lets the full pipeline be
    // driven end-to-end from adb without UI input.
    if (BuildConfig.DEBUG) {
        LaunchedEffect(Unit) {
            val triggerFile = File(context.getExternalFilesDir(null), "ai_test_prompt.txt")
            while (true) {
                if (triggerFile.exists() && !aiBusy) {
                    val prompt = runCatching { triggerFile.readText().trim() }.getOrDefault("")
                    runCatching { triggerFile.delete() }
                    Log.w(TAG, "debug hook: prompt file -> \"$prompt\"")
                    when {
                        prompt.isEmpty() -> Unit
                        prompt == "ui:toggle" -> {
                            uiOpen = !uiOpen
                            Log.w(TAG, "debug hook: uiOpen -> $uiOpen")
                        }
                        // "place:<name>" simulates picking a model: selects it and turns
                        // placing on (drives the view-following placement HUD without a
                        // controller).
                        prompt.startsWith("place:") -> {
                            val query = prompt.removePrefix("place:")
                            val model =
                                scanModels(context).firstOrNull {
                                    it.displayName.contains(query, ignoreCase = true)
                                } ?: scanModels(context).firstOrNull()
                            if (model == null) {
                                Log.w(TAG, "debug hook: no model for '$query'")
                            } else {
                                availableModels = scanModels(context)
                                scope.launch {
                                    if (
                                        placementController.selectModel(
                                            model.file,
                                            model.displayName,
                                        )
                                    ) {
                                        selectedModelName = model.displayName
                                        modelRotation = 0f
                                        placementActive = true
                                        uiOpen = false
                                        Log.w(TAG, "debug hook: placing ${model.displayName}")
                                    }
                                }
                            }
                        }
                        else -> {
                            aiPrompt = prompt
                            runAiArrange()
                        }
                    }
                }
                delay(1000)
            }
        }
    }

    SpatialView(
        initial = { content, attachments ->
            val failures = mutableListOf<String>()

            try {
                val room = generateRoom(appliedPlan, roomTextures)
                room.setVirtualUserPosition(
                    roomNavigationPosition.x,
                    roomNavigationPosition.z,
                )
                room.root.enabled = true
                content.addEntity(room.root)
                generatedRoom.room = room
                generatedRoom.revision = applyRevision
                attachedEnvironment.environment = AppEnvironment.ROOM
                roomAvailable = true
                placementController.bind(room.navigationRoot)
                val (footprintWalls, footprintMargin) = localFootprint(appliedPlan)
                placementController.setFootprint(footprintWalls, footprintMargin)
            } catch (_: Exception) {
                failures += "生成的房间"
            }

            try {
                val bundle =
                    withContext(Dispatchers.IO) {
                        AssetBundle.load("asset://editor-asset.bundle")
                    }
                try {
                    showcaseScene =
                        runCatching {
                                Entity.loadSuspend(modelName = "MyScene", bundle = bundle)
                            }
                            .onFailure { failures += "展示场景" }
                            .getOrNull()
                            ?.apply {
                                components[TransformComponent::class.java]?.setPosition(
                                    Vector3(0f, 1.5f, -1f)
                                )
                                enabled = true
                            }
                } finally {
                    bundle.close()
                }
            } catch (_: Exception) {
                failures += "资产包"
            }

            if (!roomAvailable && showcaseScene != null) {
                selectedEnvironment = AppEnvironment.SHOWCASE
                showcaseScene?.let { content.addEntity(it) }
                attachedEnvironment.environment = AppEnvironment.SHOWCASE
            }
            status =
                when {
                    roomAvailable && failures.isEmpty() ->
                        roomStatus(appliedPlan)
                    roomAvailable ->
                        "${roomStatus(appliedPlan)} 缺失 ${failures.distinct().joinToString()}。"
                    else -> "房间生成失败"
                }

            listOf("main-panel", "placement-hud", "ui-launcher").forEach {
                Log.w(TAG, "attachment entity($it) = ${attachments.entity(id = it) != null}")
            }
            // Single main panel hosts the switcher (room plan / furniture / AI arrange).
            // Closer to the user since only one panel shows at a time.
            attachments.entity(id = "main-panel")?.apply {
                components[TransformComponent::class.java]?.setPosition(
                    Vector3(0f, 1.3f, -0.5f)
                )
                content.addEntity(this)
            }
            attachments.entity(id = "ui-launcher")?.apply {
                components[TransformComponent::class.java]?.setPosition(
                    Vector3(0f, 0.82f, -1.05f)
                )
                content.addEntity(this)
            }
            // The placement HUD starts hidden; the update loop shows it and snaps it once
            // in front of the user when placing starts (fixed while placing).
            attachments.entity(id = "placement-hud")?.apply {
                enabled = false
                components[TransformComponent::class.java]?.setPosition(
                    Vector3(0f, 1.2f, -0.7f)
                )
                content.addEntity(this)
            }
        },
        update = { content, attachments ->
            // TEMP DIAG
            updateDiagTick += 1
            Log.w(
                TAG,
                "update diag: tick=$updateDiagTick uiOpen=$uiOpen placementActive=$placementActive " +
                    "model=$selectedModelName rigDone=${anchors.rigDone} hudDone=${anchors.hudDone} " +
                    "rigPulse=$rigAnchorPulse hudPulse=$hudAnchorPulse " +
                    "posNull=${aimState.hmdPosition == null} rotNull=${aimState.hmdRotation == null}",
            )
            // The launcher folds/opens the main panel (which hosts the switcher). The placement
            // HUD keeps its own visibility rules (it only exists while placing) and the launcher
            // itself stays visible so the interface can always be reopened.
            attachments.entity(id = "main-panel")?.let { panel ->
                if (panel.enabled != uiOpen) panel.enabled = uiOpen
            }

            // --- Fixed floating UI panels ---
            // The rig used to track the head 1:1 at 20 Hz — every transform change redraws
            // the whole panel surface, which stuttered badly on the emulator. The panels are
            // now anchored once, in front of the user, when the UI opens (or reopens), then
            // stay fixed in world space like a floating window. Reading rigAnchorPulse
            // subscribes this block to the retry pulses while the anchor is still pending.
            val rigAnchorObserved = rigAnchorPulse
            if (!anchors.rigDone) {
                val pos = aimState.hmdPosition
                val rot = aimState.hmdRotation
                val mainPanel = attachments.entity(id = "main-panel")
                val launcher = attachments.entity(id = "ui-launcher")
                if (pos != null && rot != null && mainPanel != null && launcher != null) {
                    val rawFwd = rot.rotateVector(Vector3(0f, 0f, -1f))
                    val flatLen = kotlin.math.hypot(rawFwd.x.toDouble(), rawFwd.z.toDouble()).toFloat()
                    if (flatLen > 1e-4f) {
                        val fwd = Vector3(rawFwd.x / flatLen, 0f, rawFwd.z / flatLen)
                        val eye = pos
                        // left = up × forward (x points right when facing -z)
                        val left = Vector3(fwd.z, 0f, -fwd.x)

                        fun placePanel(id: String, ahead: Float, side: Float, dy: Float) {
                            attachments.entity(id = id)?.let { panel ->
                                if (!panel.enabled) return@let
                                val target =
                                    Vector3(
                                        eye.x + fwd.x * ahead + left.x * side,
                                        eye.y + dy,
                                        eye.z + fwd.z * ahead + left.z * side,
                                    )
                                panel.components[TransformComponent::class.java]?.apply {
                                    setPosition(target)
                                    setEulerAngles(
                                        EulerAngles(yaw = yawFacingUserDegrees(target, eye))
                                    )
                                }
                            }
                        }

                        // Single main panel centered and closer (only one shows at a time),
                        // so the UI is easier to read. Launcher stays below.
                        if (uiOpen) {
                            placePanel("main-panel", 0.5f, 0f, -0.2f)
                        }
                        placePanel("ui-launcher", 0.55f, 0f, -0.78f)
                        anchors.rigDone = true
                        Log.w(
                            TAG,
                            "ui rig: anchored fixed panels at eye=$eye pulse=$rigAnchorObserved",
                        )
                    }
                }
            }

            // Placement HUD: visible only while placing. It used to follow the head with
            // rate-limited lerp updates — every transform change redraws its surface, which
            // stuttered the emulator. It is now snapped once, in front of the user, when
            // placement starts, and stays fixed until placement ends. Reading hudAnchorPulse
            // subscribes this block to the retry pulses while the snap is still pending.
            // TEMP DIAG: HUD segment pre-state (purely additive).
            if (placementActive || selectedModelName != null) {
                val diagHud = attachments.entity(id = "placement-hud")
                Log.w(
                    TAG,
                    "hud diag: entity=${diagHud != null} placementActive=$placementActive " +
                        "model=$selectedModelName hudDone=${anchors.hudDone} " +
                        "posNull=${aimState.hmdPosition == null}",
                )
            }
            val hudAnchorObserved = hudAnchorPulse
            attachments.entity(id = "placement-hud")?.let { hud ->
                val show = placementActive && selectedModelName != null
                if (hud.enabled != show) hud.enabled = show
                if (show) {
                    if (!anchors.hudDone) {
                        val hmdPos = aimState.hmdPosition
                        val hmdRot = aimState.hmdRotation
                        if (hmdPos != null && hmdRot != null) {
                            // TEMP DIAG: surface any throw from the snap path.
                            runCatching {
                                val forward = hmdRot.rotateVector(Vector3(0f, 0f, -1f))
                                val target =
                                    Vector3(
                                        hmdPos.x + forward.x * 0.5f,
                                        hmdPos.y - 0.2f,
                                        hmdPos.z + forward.z * 0.5f,
                                    )
                                val targetYaw = yawFacingUserDegrees(target, hmdPos)
                                anchors.hudDone = true
                                hud.components[TransformComponent::class.java]?.apply {
                                    setPosition(target)
                                    setEulerAngles(EulerAngles(yaw = targetYaw))
                                }
                                Log.w(
                                    TAG,
                                    "placement hud: snapped fixed at $target pulse=$hudAnchorObserved",
                                )
                            }.onFailure { t ->
                                Log.w(
                                    TAG,
                                    "hud diag: snap FAILED ${t::class.simpleName}: ${t.message}",
                                )
                            }
                        }
                    }
                } else {
                    // Reset so the next placement session snaps fresh in front of the user.
                    anchors.hudDone = false
                }
            }

            generatedRoom.room?.setVirtualUserPosition(
                roomNavigationPosition.x,
                roomNavigationPosition.z,
            )

            if (generatedRoom.revision != applyRevision) {
                generatedRoom.revision = applyRevision
                runCatching { generateRoom(appliedPlan, roomTextures) }
                    .onSuccess { nextRoom ->
                        nextRoom.setVirtualUserPosition(
                            roomNavigationPosition.x,
                            roomNavigationPosition.z,
                        )
                        // Detach whichever scene is currently active before replacing the room.
                        // Previously, applying while Showcase was active added the new room and
                        // overwrote this tracker, leaving the Showcase root visible underneath.
                        when (attachedEnvironment.environment) {
                            AppEnvironment.SHOWCASE ->
                                showcaseScene?.let {
                                    it.enabled = false
                                    content.removeEntity(it)
                                }
                            AppEnvironment.ROOM ->
                                generatedRoom.room?.let {
                                    it.root.enabled = false
                                    content.removeEntity(it.root)
                                }
                            null -> Unit
                        }
                        attachedEnvironment.environment = null

                        generatedRoom.room?.let { previousRoom ->
                            // The ghost and dropped objects die with the old room's entity tree.
                            placementController.onRoomDestroyed()
                            placedCount = 0
                            previousRoom.destroy()
                        }
                        generatedRoom.room = nextRoom
                        if (selectedEnvironment == AppEnvironment.ROOM) {
                            nextRoom.root.enabled = true
                            content.addEntity(nextRoom.root)
                            attachedEnvironment.environment = AppEnvironment.ROOM
                        }
                        placementController.bind(nextRoom.navigationRoot)
                        val (footprintWalls, footprintMargin) = localFootprint(appliedPlan)
                        placementController.setFootprint(footprintWalls, footprintMargin)
                        // While an AI arrange is spawning into the new room, don't also
                        // reload the ghost — concurrent heavy loads killed the process.
                        if (selectedModelName != null && !aiBusy) {
                            scope.launch { placementController.reloadSelection() }
                        }
                        roomAvailable = true
                        status = roomStatus(appliedPlan)
                        // 户型变化后（应用新布局/重置/贴图重建）同步活场景：此刻新户型已生效、
                        // 旧家具已随旧房间销毁，快照最准确。
                        syncFengshuiScene()
                    }
                    .onFailure {
                        roomAvailable = generatedRoom.room != null
                        status = "房间重建失败，仍在使用原房间"
                    }
            }

            if (attachedEnvironment.environment != selectedEnvironment) {
                when (attachedEnvironment.environment) {
                    AppEnvironment.SHOWCASE ->
                        showcaseScene?.let {
                            it.enabled = false
                            content.removeEntity(it)
                        }
                    AppEnvironment.ROOM ->
                        generatedRoom.room?.let {
                            it.root.enabled = false
                            content.removeEntity(it.root)
                        }
                    null -> Unit
                }
                attachedEnvironment.environment = null

                when (selectedEnvironment) {
                    AppEnvironment.SHOWCASE ->
                        showcaseScene?.let {
                            it.enabled = true
                            content.addEntity(it)
                            attachedEnvironment.environment = AppEnvironment.SHOWCASE
                        }
                    AppEnvironment.ROOM ->
                        generatedRoom.room?.let {
                            it.root.enabled = true
                            content.addEntity(it.root)
                            attachedEnvironment.environment = AppEnvironment.ROOM
                        }
                }
            }
            // TEMP DIAG: if a tick has no matching "done" line, the lambda threw above.
            Log.w(TAG, "update diag: done tick=$updateDiagTick")
        },
        attachments = {
            AttachmentPanel(id = "ui-launcher") {
                UiLauncherPanel(
                    uiOpen = uiOpen,
                    onToggle = {
                        uiOpen = !uiOpen
                        Log.w(TAG, "ui launcher: uiOpen -> $uiOpen")
                    },
                    onOpenSettings = {
                        if (activePanel != MainPanel.Settings) {
                            panelBeforeSettings = activePanel
                        }
                        activePanel = MainPanel.Settings
                        uiOpen = true
                    },
                )
            }
            AttachmentPanel(id = "main-panel") {
                MainPanelSwitcher(
                    activePanel = activePanel,
                    onPanelChange = { activePanel = it },
                ) { panel ->
                    when (panel) {
                        MainPanel.RoomPlan -> FloorPlanExperiencePanel(
                            plan = draftPlan,
                            appliedPlan = appliedPlan,
                            selectedEnvironment = selectedEnvironment,
                            showcaseAvailable = showcaseScene != null,
                            roomAvailable = roomAvailable,
                            expanded = editorExpanded,
                            status = status,
                            availableTextures = availableTextures,
                            selectedTextures = selectedTextures,
                            onPlanChange = { draftPlan = it },
                            onApplyPlan = {
                                roomNavigationPosition = RoomNavigationPosition()
                                appliedPlan = draftPlan.normalized()
                                applyRevision += 1
                            },
                            onEnvironmentSelected = { selectedEnvironment = it },
                            onTextureSlotChange = { slot, name ->
                                selectedTextures =
                                    if (name == null) {
                                        selectedTextures - slot
                                    } else {
                                        selectedTextures + (slot to name)
                                    }
                            },
                            onApplyTextures = {
                                scope.launch {
                                    aiStatus = "正在应用贴图…"
                                    roomTextures =
                                        resolveRoomTextures(
                                            selectedTextures,
                                            availableTextures,
                                            textureCache,
                                        )
                                    applyRevision += 1
                                }
                            },
                            onExpandedChange = { editorExpanded = it },
                        )
                        MainPanel.FurnitureLibrary -> FurnitureLibraryPanel(
                            availableModels = availableModels,
                            selectedModelName = selectedModelName,
                            modelScale = modelScale,
                            placedCount = placedCount,
                            roomAvailable = roomAvailable,
                            onScanModels = {
                                availableModels = scanModels(context)
                                availableTextures = scanTextures(context)
                                scope.launch {
                                    modelCatalog = buildCatalog(availableModels)
                                    aiStatus =
                                        "模型：找到 ${availableModels.size} 个，" +
                                            "${modelCatalog.size} 个可用于 AI 布置。"
                                }
                            },
                            onModelSelected = { model ->
                                scope.launch {
                                    if (!roomAvailable) {
                                        status = "请先生成房间，再摆放家具"
                                        return@launch
                                    }
                                    try {
                                        if (placementController.selectModel(model.file, model.displayName)) {
                                            selectedModelName = model.displayName
                                            // Start the slider at the model's intended real-world scale
                                            // (sidecar geometry vs measured bounds); 1 when unknown.
                                            val defaultScale =
                                                modelCatalog
                                                    .firstOrNull { it.displayName == model.displayName }
                                                    ?.defaultScale ?: 1f
                                            modelScale = defaultScale
                                            placementController.scale = defaultScale
                                            modelRotation = 0f
                                            placementActive = true
                                            ghostHidden = false
                                            // Auto-hide the main panel so the placement HUD is unobstructed.
                                            uiOpen = false
                                        } else {
                                            selectedModelName = null
                                            status = "无法加载模型 ${model.displayName}。"
                                        }
                                    } catch (e: Exception) {
                                        selectedModelName = null
                                        status = "模型加载出错：${e.message}"
                                    }
                                }
                            },
                            onModelScaleChange = { newScale ->
                                modelScale = newScale
                                placementController.scale = newScale
                            },
                            onClearPlaced = {
                                placementController.clearPlaced()
                                placedCount = 0
                                syncFengshuiScene()
                            },
                        )
                        MainPanel.AiArrange -> AiArrangePanel(
                            aiPrompt = aiPrompt,
                            aiBusy = aiBusy,
                            aiStatus = aiStatus,
                            roomAvailable = roomAvailable,
                            advancedThinking = advancedThinking,
                            planMode = planMode,
                            iterateMode = iterateMode,
                            aiModel = aiModel,
                            aiProviderId = aiProviderId,
                            aiProviders = AiProviderRegistry.providers.map { it.id to it.displayName },
                            aiProviderModels = run {
                                val models = AiProviderRegistry.byId(aiProviderId)?.defaultModels ?: emptyList()
                                val current = AiProviderRegistry.selectedModel(context, aiProviderId)
                                if (current in models) models else models + current
                            },
                            aiKeyMissing = AiProviderRegistry.resolveAiEndpoint(context, aiProviderId, aiModel).apiKey.isEmpty(),
                            onAdvancedThinkingChange = { advancedThinking = it },
                            onPlanModeChange = { planMode = it },
                            onIterateModeChange = { iterateMode = it },
                            onAiPromptChange = { aiPrompt = it },
                            onAiModelChange = {
                                aiModel = it
                                AiProviderRegistry.saveModel(context, aiProviderId, it)
                            },
                            onAiProviderChange = { id ->
                                aiProviderId = id
                                aiModel = AiProviderRegistry.selectedModel(context, id)
                                AiProviderRegistry.saveProvider(context, id)
                            },
                            onArrangeWithAi = runAiArrange,
                            onOpenFengshui = {
                                syncFengshuiScene()
                                fengshuiVisible = true
                            },
                            onResetRoom = {
                                placementController.clearPlaced()
                                placedCount = 0
                                selectedModelName = null
                                placementActive = false
                                placementController.hideGhost()
                                draftPlan = demoFloorPlan()
                                appliedPlan = draftPlan.normalized()
                                roomNavigationPosition = RoomNavigationPosition()
                                selectedTextures = emptyMap()
                                roomTextures = RoomTextures()
                                applyRevision += 1
                                status = "房间已重置为默认布局"
                            },
                        )
                        MainPanel.Settings -> SettingsPanel(
                            rows = remember(aiConfigRevision) {
                                AiProviderRegistry.providers.map { p ->
                                    SettingsProviderRow(
                                        id = p.id,
                                        displayName = p.displayName,
                                        isLocal = p.isLocal,
                                        keyConfigured = AiProviderRegistry
                                            .resolveAiEndpoint(context, p.id, "").apiKey.isNotEmpty(),
                                        keyPrefill = AiProviderRegistry.savedKey(context, p.id),
                                        models = p.defaultModels,
                                        selectedModel = AiProviderRegistry.selectedModel(context, p.id),
                                    )
                                }
                            },
                            versionName = BuildConfig.VERSION_NAME,
                            onSaveKey = { id, key ->
                                AiProviderRegistry.saveKey(context, id, key)
                                aiConfigRevision += 1
                            },
                            onClearKey = { id ->
                                AiProviderRegistry.clearKey(context, id)
                                aiConfigRevision += 1
                            },
                            onSelectModel = { id, model ->
                                AiProviderRegistry.saveModel(context, id, model)
                                if (id == aiProviderId) aiModel = model
                                aiConfigRevision += 1
                            },
                            onBack = { activePanel = panelBeforeSettings },
                        )
                    }
                }
            }
            AttachmentPanel(id = "placement-hud") {
                PlacementHudPanel(
                    selectedModelName = selectedModelName,
                    placementActive = placementActive,
                    placedCount = placedCount,
                    aimStatus = aimStatus,
                    roomAvailable = roomAvailable,
                    rotationDegrees = modelRotation,
                    onPlacementActiveChange = { active ->
                        placementActive = active
                        if (!active) {
                            placementController.disarmGhost()
                            ghostHidden = false
                            // Reopen the main panel when the user stops placing.
                            uiOpen = true
                        }
                    },
                    onDropNow = {
                        scope.launch {
                            if (placementController.drop()) {
                                placedCount = placementController.placedCount
                                ghostHidden = true
                                syncFengshuiScene()
                            }
                        }
                    },
                    onClearPlaced = {
                        placementController.clearPlaced()
                        placedCount = 0
                        syncFengshuiScene()
                    },
                    onRotationChange = { degrees ->
                        modelRotation = degrees
                        placementController.setManualYaw(degrees)
                    },
                    onUndo = {
                        if (placementController.undoLast()) {
                            placedCount = placementController.placedCount
                            syncFengshuiScene()
                        }
                    },
                    ghostHidden = ghostHidden,
                    onResumeGhost = {
                        scope.launch {
                            placementController.resumeGhost()
                            ghostHidden = false
                        }
                    },
                )
            }
        },
    )

    // 风水诊断弹窗（P6）：宿主在根布局末尾；SpatialPopup 玻璃壳由面板内部提供。
    FengshuiPanel(
        visible = fengshuiVisible,
        onDismiss = { fengshuiVisible = false },
    )
}

private fun roomStatus(plan: FloorPlan): String =
    "房间就绪：${plan.walls.size} 面墙，${plan.openings.size} 个门窗。"

/**
 * Hosts one main panel at a time with semi-transparent arrow buttons on both sides and a
 * sliding transition between panels. Cycles RoomPlan -> FurnitureLibrary -> AiArrange.
 */
@Composable
private fun MainPanelSwitcher(
    activePanel: MainPanel,
    onPanelChange: (MainPanel) -> Unit,
    content: @Composable (MainPanel) -> Unit,
) {
    // Row places arrows beside the panel (not overlapping it), so the panel's glass
    // material surface can't cover the arrows. The AnimatedContent slides between
    // the two arrows which stay fixed during the transition.
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        PanelArrow(
            direction = -1,
            onClick = {
                onPanelChange(
                    when (activePanel) {
                        MainPanel.RoomPlan -> MainPanel.AiArrange
                        MainPanel.FurnitureLibrary -> MainPanel.RoomPlan
                        MainPanel.AiArrange -> MainPanel.FurnitureLibrary
                        MainPanel.Settings -> MainPanel.Settings
                    },
                )
            },
        )

        Box(contentAlignment = Alignment.Center) {
            AnimatedContent(
                targetState = activePanel,
                transitionSpec = {
                    if (targetState.ordinal > initialState.ordinal) {
                        slideIntoContainer(AnimatedContentTransitionScope.SlideDirection.Left, tween(300)) togetherWith
                            slideOutOfContainer(AnimatedContentTransitionScope.SlideDirection.Left, tween(300))
                    } else {
                        slideIntoContainer(AnimatedContentTransitionScope.SlideDirection.Right, tween(300)) togetherWith
                            slideOutOfContainer(AnimatedContentTransitionScope.SlideDirection.Right, tween(300))
                    }
                },
                contentKey = { it },
            ) { panel ->
                content(panel)
            }
        }

        PanelArrow(
            direction = 1,
            onClick = {
                onPanelChange(
                    when (activePanel) {
                        MainPanel.RoomPlan -> MainPanel.FurnitureLibrary
                        MainPanel.FurnitureLibrary -> MainPanel.AiArrange
                        MainPanel.AiArrange -> MainPanel.RoomPlan
                        MainPanel.Settings -> MainPanel.Settings
                    },
                )
            },
        )
    }
}

/** Semi-transparent circular arrow button used to cycle the main panels. */
@Composable
private fun PanelArrow(
    direction: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier =
            modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(Color(0x44FFFFFF))
                .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = if (direction < 0) "‹" else "›",
            color = Color.White,
            fontSize = 32.sp,
        )
    }
}
