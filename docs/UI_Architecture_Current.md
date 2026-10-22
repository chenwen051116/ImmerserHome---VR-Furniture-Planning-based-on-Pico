# UI 架构现状文档（重建参考）

> 用途：本文件是对 **当前** PICO Room Planner UI 的功能架构快照，供重建 UI 时作为对照参考。
> 领域逻辑（`fengshui/*`、`AiArranger`、`ModelLibrary`、`ObjectPlacement` 等）**保留复用**，因此 UI ↔ 逻辑的契约必须精确复刻或显式决定改写。
> 代码签名保持 Kotlin 原文。文件路径均为 `app/src/main/java/com/example/testfull/` 下。

---

## 0. 变更记录（Changelog）

### 2026-10-22 面板跟随 → 固定悬浮窗（重大行为变更）

- **背景**：模拟器上 UI 明显闪卡。根因：面板表面每次 Transform 变更都整面重绘（RUNBOOK §9.6），
  而 UI rig 以 20Hz、placement HUD 以 150ms 持续 `setPosition`，等于持续整面重绘。
- **变更**：`main-panel` / `ui-launcher` / `placement-hud` 三个面板全部改为**固定悬浮窗**——
  只在 UI 打开（或摆放开始）时按当前 HMD 位姿**吸附一次**，之后钉死在世界坐标，不再跟头。
  UI 重新打开时会重新吸附到用户正前方（保留旧版的「重开居中」体验）。
- **实现**（`content/HomeStage.kt`）：删除 `rigTick` 常驻 ticker、`UiRigFollowState` / `HudFollowState`
  及全部跟随常量（`UI_RIG_*` / `HUD_*`）和 `lerpAngleDegrees` / `angleDeltaDegrees`；改为
  `PanelAnchors`（rigDone/hudDone 两个一次性标志）+ 自终止的 10Hz 锚定脉冲
  （`rigAnchorPulse` / `hudAnchorPulse`，锚定成功即停）。
- **影响**：本文档 §3.2–§3.4 已按新机制重写；§9.4、§10.3、§10.4 等旧「跟随」条目标记为历史，
  重建时**不要**复刻持续跟随，除非先解决面板重绘成本。

---

## 1. 概览（Overview）

应用名：**PICO Room Planner**（包名 `com.example.testfull`），基于 PICO Spatial SDK + Jetpack Compose + SpatialUI，在 PICO 空间运行时中以 3D 空间面板形式渲染。

### 功能定位
- **房间扫描/规划**：在 2D 平面图上画墙、开门洞（门/窗），生成 3D 房间实体（带物理墙体/地板/天花板）。
- **AI 家具布置**：自然语言 prompt + 模型库 → AI 返回 placements JSON → 解析、校验、生成家具（含 Plan Mode / Iterate 自我改进 / Advanced Thinking 风水前置 prompt）。
- **手动家具摆放**：从模型库选 .glb → 进入 Placement HUD（一次性吸附的固定 HUD）→ 旋转滑块 + Drop/Undo/Delete。
- **风水判定**：`FengshuiController.recheck()` 对场景 JSON 跑规则，输出 `Violation` 列表，独立玻璃悬浮卡片展示，支持忽略单条 + 重新判定。

### 面板架构（4 个面板）
| 面板 | 宿主位置 | Composable 入口 | 当前状态 |
|------|----------|----------------|----------|
| Room Plan | `main-panel` 附件 + MainPanelSwitcher | `FloorPlanExperiencePanel` | 已挂载 |
| Furniture Library | `main-panel` 附件 + MainPanelSwitcher | `FurnitureLibraryPanel` | 已挂载 |
| AI Arrange | `main-panel` 附件 + MainPanelSwitcher | `AiArrangePanel` | 已挂载 |
| Fengshui Check | **独立 SpatialPopup**（未挂进 HomeStage） | `FengshuiPanel` / `FengshuiPanelContent` | 已实现但未接线 |

> **关键发现**：风水面板是独立 `SpatialPopup`，**没有**接入 `MainPanelSwitcher`，也未在 `HomeStage` 的 `attachments {}` 中被调用。`FengshuiPanel.kt` 注释明确写「未改 FurniturePanels.kt 与现有面板切换逻辑」。重建时需决定是接入主面板切换器、还是保留独立弹窗。

### 顶层装配
- `HomeStage()` （`content/HomeStage.kt`）是唯一入口 `@Composable fun HomeStage()`。
- 通过 `SpatialView(initial = { content, attachments -> ... }, update = { ... }, attachments = { ... })` 装配：
  - `initial`：生成房间、加载 showcase 场景、绑定 `placementController`、定位三个 attachment 实体。
  - `update`：驱动 UI 面板的一次性锚定（固定悬浮窗，见 §3.3/§3.4）、房间重建（`applyRevision` 变化时）、环境切换。
  - `attachments`：声明三个 `AttachmentPanel`：`ui-launcher` / `main-panel` / `placement-hud`。

---

## 2. 面板逐项功能分解（Panel-by-panel）

### 2.1 Room Plan 面板（`FloorPlanExperiencePanel`）

**位置**：`content/FloorPlanDesigner.kt`

```kotlin
@Composable
internal fun FloorPlanExperiencePanel(
    plan: FloorPlan,
    appliedPlan: FloorPlan,
    selectedEnvironment: AppEnvironment,
    showcaseAvailable: Boolean,
    roomAvailable: Boolean,
    expanded: Boolean,              // 编辑器展开态
    status: String,
    availableTextures: List<TextureSpec>,
    selectedTextures: Map<SurfaceSlot, String?>,
    onPlanChange: (FloorPlan) -> Unit,
    onApplyPlan: () -> Unit,
    onEnvironmentSelected: (AppEnvironment) -> Unit,
    onTextureSlotChange: (SurfaceSlot, String?) -> Unit,
    onApplyTextures: () -> Unit,
    onExpandedChange: (Boolean) -> Unit,
)
```

- **用途**：2D 平面图设计器（画墙/开门洞）+ 环境切换 + 纹理换肤。
- **展示**：可绘制 Canvas 平面图（墙、门、窗、网格）、状态文本、纹理卡（`TexturesCard` 委托到 `FurniturePanels.kt`）。
- **用户动作**：选择/墙/门/窗模式切换（`GlassButton`）、拖动连接点、调整墙长/角度、Demo/Clear、Apply Plan、Showcase/Room 环境切换、纹理槽位选择 + Apply。
- **回调**：`onPlanChange`、`onApplyPlan`（→ `appliedPlan = draftPlan.normalized(); applyRevision += 1`）、`onEnvironmentSelected`、`onTextureSlotChange`、`onApplyTextures`、`onExpandedChange`。
- **状态读取**：`draftPlan`、`appliedPlan`、`selectedEnvironment`、`showcaseScene != null`、`roomAvailable`、`status`、`availableTextures`、`selectedTextures`、`editorExpanded`。
- **枚举**：`AppEnvironment { SHOWCASE, ROOM }`、`DesignerMode { SELECT, WALL, DOOR, WINDOW }`、`SelectionKind { WALL, OPENING }`。

### 2.2 Furniture Library 面板（`FurnitureLibraryPanel`）

**位置**：`content/FurniturePanels.kt`

```kotlin
@Composable
internal fun FurnitureLibraryPanel(
    availableModels: List<LibraryModel>,
    selectedModelName: String?,
    modelScale: Float,
    placedCount: Int,
    roomAvailable: Boolean,
    onScanModels: () -> Unit,
    onModelSelected: (LibraryModel) -> Unit,
    onModelScaleChange: (Float) -> Unit,
    onClearPlaced: () -> Unit,
)
```

- **用途**：扫描本地 .glb 模型 → 按分类浏览 → 确认选中 → 进入 Placement HUD。
- **展示**：分类 chip 行（`CategoryChip`）、预览卡（真实 PNG → 分类 drawable → 生成的彩色缩略图）、文件大小 + 分类、`‹` `›` 翻页 + `N/M` 指示、警示条、Confirm selection 按钮、Model scale `DimensionField`、Clear placed 按钮。
- **分类函数**（私有，UI 内部）：
  ```kotlin
  private fun categorizeModel(name: String): String  // sofa/chair/table/bed/cabinet/lamp/rug/plant/Other
  ```
- **预览加载**：`private fun loadModelPreview(modelFile: File): ImageBitmap?` 三级回退：模型同名 PNG/JPG → 分类 PNG → bundled drawable（`R.drawable.furniture_sofa/chair/table`）→ `generateCategoryThumbnail`。
- **回调**：
  - `onScanModels` → `availableModels = scanModels(context); availableTextures = scanTextures(context); buildCatalog(...)`
  - `onModelSelected` → 检查 `roomAvailable` → `placementController.selectModel(file, displayName)` → 设 `selectedModelName`、`modelScale = defaultScale`、`placementActive = true`、**`uiOpen = false`**（自动隐藏主面板让 HUD 不被遮挡）。
  - `onModelScaleChange` → `modelScale = it; placementController.scale = it`
  - `onClearPlaced` → `placementController.clearPlaced(); placedCount = 0`
- **关键约束**：Confirm selection 按钮 `enabled = roomAvailable`；scale 范围 5%..500%，步进 25%。

### 2.3 AI Arrange 面板（`AiArrangePanel`）

**位置**：`content/FurniturePanels.kt`

```kotlin
@Composable
internal fun AiArrangePanel(
    aiPrompt: String,
    aiBusy: Boolean,
    aiStatus: String,
    roomAvailable: Boolean,
    advancedThinking: Boolean,
    planMode: Boolean,
    iterateMode: Boolean,
    aiModel: String,
    onAdvancedThinkingChange: (Boolean) -> Unit,
    onPlanModeChange: (Boolean) -> Unit,
    onIterateModeChange: (Boolean) -> Unit,
    onAiPromptChange: (String) -> Unit,
    onAiModelChange: (String) -> Unit,
    onArrangeWithAi: () -> Unit,
    onResetRoom: () -> Unit,
)
```

- **用途**：自然语言 prompt + 预设 + 模型选择 + 三个选项 toggle → 调用 AI 布置。
- **展示**：模型 chip 网格（`AI_MODEL_OPTIONS` 来自 `BuildConfig.AI_API_MODELS` 逗号分隔，去 `gpt-` 前缀，每行 `AI_MODEL_CHIPS_PER_ROW = 4`）、`TextField` prompt 框、6 个预设 chip（Cozy/Dining/Lounge/Bedroom/Office/Studio）、3 个 `AiToggleChip`（Advanced Thinking / Plan Mode / Iterate）、动态提示文本、`AiActionButton`（Arrange / Reset）。
- **选项语义**：
  - `advancedThinking`：从 assets 加载 `adventurex_fengshui_ai_config_v1.json`，经 `distillFengshuiPrompt` 蒸馏后作为 pre-prompt 前置。
  - `planMode`：AI 只返回 `suggestions` + `notes`，不摆放。
  - `iterateMode`：AI 自我评估最多 `ITERATE_MAX_ITERATIONS = 3` 轮，每轮要么 `satisfied=true` 停止，要么返回完整修订布局。**在 planMode 下禁用**。
- **回调**：`onArrangeWithAi = runAiArrange`（见 HomeStage 内的 `runAiArrange` lambda）、`onResetRoom`（清空、重置 draftPlan/appliedPlan、清纹理、`applyRevision += 1`）。
- **按钮启用条件**：`enabled = roomAvailable && !aiBusy && aiPrompt.isNotBlank()`。

### 2.4 Placement HUD 面板（`PlacementHudPanel`）

**位置**：`content/FurniturePanels.kt`

```kotlin
@Composable
internal fun PlacementHudPanel(
    selectedModelName: String?,
    placementActive: Boolean,
    placedCount: Int,
    aimStatus: String,
    roomAvailable: Boolean,
    rotationDegrees: Float,
    onPlacementActiveChange: (Boolean) -> Unit,
    onDropNow: () -> Unit,
    onClearPlaced: () -> Unit,
    onRotationChange: (Float) -> Unit,
    onUndo: () -> Unit,
)
```

- **用途**：摆放进行中一次性吸附的固定 HUD，显示当前模型名、旋转滑块、Drop/Undo/Delete all/Done。
- **展示**：标题（模型名或 "Place Furniture"）、`RotationSlider`（0–360°，拖动实时改 ghost yaw）、Drop here（`ButtonDefaults.Max`）、Undo + Delete all（`weight(1f)` 并排）、Done (N placed)、`PanelHint(aimStatus)` + 操作提示。
- **回调**：
  - `onDropNow` → `placementController.drop()` → 更新 `placedCount`
  - `onRotationChange` → `modelRotation = it; placementController.setManualYaw(it)`
  - `onUndo` → `placementController.undoLast()` → 更新 `placedCount`
  - `onPlacementActiveChange(false)` → `placementController.hideGhost(); uiOpen = true`（重开主面板）
  - `onClearPlaced` → 清空
- **面板容器**：`PanelFrame(width=340.dp, height=460.dp, transparent=true)` —— 用 `Color(0x3DFFFFFF)` 而非 `backgroundMaterial`，因 HUD 要透出场景。

### 2.5 Fengshui 面板（`FengshuiPanel` / `FengshuiPanelContent`）

**位置**：`content/FengshuiPanel.kt`

```kotlin
@Composable
fun FengshuiPanel(
    visible: Boolean,
    onDismiss: () -> Unit,
)

@Composable
fun FengshuiPanelContent()
```

- **用途**：展示风水违规列表 + 忽略单条 + 重新判定 + 复检通过绿色 snackbar。
- **状态（内部）**：`violations: List<Violation>`、`ignoredRules: Set<String>`、`expandedRuleId: String?`、`LocalSnackbarHostState.current`。
- **数据源**：`FengshuiController.recheck()` → 过滤 `ignoredRules` → 若空则 `snackbarState.show("复检通过", backgroundColor = passable)`。
- **生命周期**：`LaunchedEffect(Unit) { doRecheck() }` 面板出现即判定一次。
- **子组件**：
  - `ViolationRow(violation, expanded, onToggleExpand, onIgnore)`：`SeverityBadge` + 规则名 + 一句话建议 + `AnimatedVisibility` 展开 `violationText` + `evidence` + `objects` + `ToggleableChip(label="忽略本条", isToggleOn=false, onClick=onIgnore)`。
  - `SeverityBadge(severity: String)`：`high→error / medium→alert / low→passable / else→interaction`，用 `BadgeDefaults.badgeColors(backgroundColor, contentColor=labelPrimaryLight)`。
- **重新判定按钮**：
  ```kotlin
  Button(
      onClick = { doRecheck() },
      size = ButtonDefaults.Small,
      colors = ButtonDefaults.buttonColors(
          containerColor = PicoTheme.colorScheme.interaction,
          contentColor = PicoTheme.colorScheme.labelPrimaryLight,
      ),
      modifier = Modifier.fillMaxWidth(),
  )
  ```

---

## 3. 面板挂载与 3D 定位（Panel mounting & 3D placement）

### 3.1 三个 attachment ID
在 `SpatialView` 的 `initial` 块中定位：
| ID | 初始位置 (Vector3) | 用途 |
|----|-------------------|------|
| `main-panel` | `(0, 1.3, -0.5)` | 主面板（承载 switcher，三选一） |
| `ui-launcher` | `(0, 0.82, -1.05)` | 常驻 home 图标，一键折叠/展开 |
| `placement-hud` | `(0, 1.2, -0.7)`，初始 `enabled = false` | 摆放时一次性吸附的固定 HUD |

### 3.2 `placePanel` 函数（update 块内私有局部函数，仅供一次性锚定）
```kotlin
fun placePanel(id: String, ahead: Float, side: Float, dy: Float) {
    attachments.entity(id = id)?.let { panel ->
        if (!panel.enabled) return@let
        val target = Vector3(
            eye.x + fwd.x * ahead + left.x * side,
            eye.y + dy,
            eye.z + fwd.z * ahead + left.z * side,
        )
        panel.components[TransformComponent::class.java]?.apply {
            setPosition(target)
            setEulerAngles(EulerAngles(yaw = yawFacingUserDegrees(target, eye)))
        }
    }
}
```
- 坐标系：`eye` = HMD 位置，`fwd` = 水平投影后的朝向，`left = Vector3(fwd.z, 0, -fwd.x)`（右手系，x 朝右）。
- 调用（锚定偏移在这改）：
  - `if (uiOpen) placePanel("main-panel", 0.5f, 0f, -0.2f)` —— 主面板 0.5m 前、下 0.2m。
  - `placePanel("ui-launcher", 0.55f, 0f, -0.78f)` —— launcher 0.55m 前、下 0.78m。
- **可读性距离**：主面板 0.5m、launcher 0.55m，均为 1m 内的近场可读距离。

### 3.3 UI rig：固定悬浮窗锚定（2026-10-22 起，原 20Hz 跟随已删除）

- **现状**：UI 打开时（含启动首次、每次重新展开）按当前 HMD 位姿锚定一次，之后**不再移动**。
  带头部走动/转动时面板固定在原处——这是刻意为之：面板表面每次 Transform 变更都整面重绘，
  持续跟头 = 持续重绘 = 模拟器上闪卡（见 §0 变更记录）。
- **触发链**：`LaunchedEffect(uiOpen)` → 重置 `anchors.rigDone = false` → 10Hz `rigAnchorPulse`
  重试（等 attachment 实体与首个 HMD 位姿就绪）→ update 块消费脉冲完成锚定、置 `rigDone = true`
  → 脉冲循环自停。锚定失败（实体/位姿未就绪）会持续重试，不会吞掉请求。
- **已删除**：`UI_RIG_UPDATE_INTERVAL_MS = 50L`、`UI_RIG_MIN_MOVE_METERS`、
  `UI_RIG_MIN_YAW_DEGREES`、`UI_RIG_SNAP_YAW_DEGREES`、`UiRigFollowState`、常驻 `rigTick` ticker。

### 3.4 Placement HUD：一次性吸附（2026-10-22 起，原 150ms lerp 跟随已删除）

- **现状**：摆放开始（`placementActive && selectedModelName != null`）时 snap 到用户正前方
  0.5m、下 0.2m 并朝向用户，之后固定不动；摆放结束复位，下次摆放重新吸附。
- **触发链**：与 §3.3 同构——`LaunchedEffect(placementActive, selectedModelName)` +
  `hudAnchorPulse` 重试 + `anchors.hudDone` 一次性标志。
- **已删除**：`HUD_UPDATE_INTERVAL_MS = 150L`、`HUD_SNAP_DISTANCE_METERS`、`HUD_MIN_MOVE_METERS`、
  `HUD_MIN_YAW_DEGREES`、`HudFollowState`、`lerpAngleDegrees` / `angleDeltaDegrees` 及 0.35f 平滑。

### 3.5 主面板切换器（`MainPanelSwitcher`）

```kotlin
@Composable
private fun MainPanelSwitcher(
    activePanel: MainPanel,
    onPanelChange: (MainPanel) -> Unit,
    content: @Composable (MainPanel) -> Unit,
)
```
- **布局**：`Row(verticalAlignment = CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp))` —— 左箭头 + `Box(Center){ AnimatedContent }` + 右箭头。
- **为何 Row + 16dp gap**：注释写明「Row places arrows beside the panel (not overlapping it), so the panel's glass material surface can't cover the arrows」。之前箭头叠在面板上会被玻璃材质盖住（**offset-clipping 教训**）。
- **循环顺序**：`RoomPlan → FurnitureLibrary → AiArrange → RoomPlan`（左箭头反向）。

### 3.6 `PanelArrow`（半透明圆形箭头）
```kotlin
@Composable
private fun PanelArrow(direction: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(Color(0x44FFFFFF))   // 半透明
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = if (direction < 0) "‹" else "›", color = Color.White, fontSize = 32.sp)
    }
}
```
- **`Color(0x44FFFFFF)`** ≈ rgba(255,255,255,0.27)，半透明圆。

### 3.7 `UiLauncherPanel`（常驻 home 图标）
```kotlin
@Composable
internal fun UiLauncherPanel(uiOpen: Boolean, onToggle: () -> Unit)
```
- 140dp 宽，`backgroundMaterial(true, Material.Regular)`，`R.drawable.ui_logo` 96dp，`onToggle` → `uiOpen = !uiOpen`。

---

## 4. 面板切换逻辑（Panel switching）

### 4.1 一次只显示一个主面板
- `MainPanel` 枚举：`RoomPlan / FurnitureLibrary / AiArrange`。
- `var activePanel by remember { mutableStateOf(MainPanel.RoomPlan) }`。
- `MainPanelSwitcher` 内 `AnimatedContent(targetState = activePanel, ...)` 只渲染当前一个。

### 4.2 AnimatedContent 300ms 滑动
```kotlin
transitionSpec = {
    if (targetState.ordinal > initialState.ordinal) {
        slideIntoContainer(SlideDirection.Left, tween(300)) togetherWith
            slideOutOfContainer(SlideDirection.Left, tween(300))
    } else {
        slideIntoContainer(SlideDirection.Right, tween(300)) togetherWith
            slideOutOfContainer(SlideDirection.Right, tween(300))
    }
},
contentKey = { it },
```
- 用 `ordinal` 比较决定方向：右箭头（递增）向左滑入，左箭头（递减）向右滑入。

### 4.3 切换器箭头逻辑
- 右箭头（direction=1）：`RoomPlan→FurnitureLibrary→AiArrange→RoomPlan`。
- 左箭头（direction=-1）：`RoomPlan→AiArrange→FurnitureLibrary→RoomPlan`。

### 4.4 主面板可见性
- `attachments.entity("main-panel")?.let { if (panel.enabled != uiOpen) panel.enabled = uiOpen }` —— launcher 折叠一切。
- 选模型后 `uiOpen = false` 自动隐藏主面板，让出 HUD 视野；Done 按钮恢复 `uiOpen = true`。

---

## 5. 数据流与契约（Data flow & contracts）

> **重建铁律**：新 UI 必须保留以下契约，或显式决定改写并同步改领域逻辑。

### 5.1 FengshuiController（`fengshui/FengshuiController.kt`，`object`）
```kotlin
object FengshuiController {
    fun init(assets: AssetManager, defaultScene: String = "fengshui/layout_2br_violations.json")
    fun switchScene(assets: AssetManager, assetFileName: String)
    fun recheck(): List<Violation>
    fun currentAssetName(): String?
}
```
- **UI 调用**：
  - `HomeStage` 的 `LaunchedEffect(Unit)`：`FengshuiController.init(context.assets, "fengshui/layout_2br_clean.json")` + `recheck()`（注意：HomeStage 用的是 `layout_2br_clean.json`，**与 Controller 默认的 `layout_2br_violations.json` 不同**）。
  - `FengshuiPanelContent.doRecheck()`：`FengshuiController.recheck()` → 过滤 `ignoredRules` → 空 则弹绿色 snack。
- **失败语义**：任意方法失败只 `Log`，不抛；`scene == null` 时 `recheck()` 返回 `emptyList()`。

### 5.2 Violation 数据形状（`fengshui/RuleLibrary.kt`）
```kotlin
data class Violation(
    val ruleId: String,
    val objects: List<String>,
    val evidence: Map<String, Double>,
    val name: String,
    val severity: String,           // "high" / "medium" / "low"（小写）
    val violationText: String,
    val suggestion: String,
)
data class RuleMeta(
    val id: String, val name: String, val severity: String,
    val defaultOn: Boolean, val violationText: String, val suggestionTemplate: String,
)
```
- `FengshuiChecker.check(scene, rules, params = Params()): List<Violation>` 是判定主入口。
- `Params`（默认值）：`gapHeadWall=0.05, distDoorBed=2.50, angleDoorFan=30.0, angleAligned=15.0, gapStoveSink=0.60, headboardOnDoorWall=0.30`。
- 6 条规则：`FS-BED-001`（床头靠实墙）、`FS-BED-002`（门冲床）、`FS-ENT-001`（大门对卫生间门）、`FS-ENT-003`（穿堂煞）、`FS-KIT-001`（灶-水槽间距）、`FS-GEN-001`（内门对冲）。
- `RuleLibrary.loadScene(assets, path): Scene` / `loadRules(assets, path): Map<String, RuleMeta>`。

### 5.3 AiArranger（`content/AiArranger.kt`）—— UI 入口
```kotlin
internal suspend fun requestAiLayout(
    userPrompt: String,
    walls: List<PlanWall>,
    openings: List<OpeningDesc>,
    catalog: List<CatalogModel>,
    currentPlacements: List<PlacedSummary>,
    textureCatalog: List<TextureSpec> = emptyList(),
    zoneNotes: String? = null,
    prePrompt: String? = null,
    planMode: Boolean = false,
    iterate: Boolean = false,
    iteration: Int = 0,
    maxIterations: Int = 3,
    previousNotes: String? = null,
    rooms: List<DetectedRoom> = emptyList(),
    aiModel: String = "",
): AiLayout

internal fun parseAiLayout(content: String): AiLayout
internal fun resolveAiPlacements(layout, catalog, walls, baseMargin, rooms): ResolvedAiLayout
internal fun resolveAiTextures(textures, catalog): ResolvedAiTextures
internal fun distillFengshuiPrompt(rawJson: String): String
internal suspend fun buildCatalog(models: List<LibraryModel>): List<CatalogModel>
```

**AiLayout 形状**：
```kotlin
internal data class AiLayout(
    val placements: List<AiPlacement>,
    val notes: String?,
    val textures: Map<SurfaceSlot, String> = emptyMap(),
    val suggestions: List<String> = emptyList(),
    val satisfied: Boolean = false,
)
internal data class AiPlacement(
    val modelName: String, val x: Float, val z: Float,
    val yawDegrees: Float, val scale: Float,
)
```

**响应解析格式（两种都接受）**：
- 标准：`{"placements":[{"model":"...","x":1.0,"z":2.0,"yaw":90,"scale":1}], "notes":"...", "textures":{"wall":"..."}, "satisfied":bool, "suggestions":[...]}`
- 兼容：`{"position":[x,y,z]}` 也接受（取 index 0 和 2）。
- 数组键名回退顺序：`placements` → `placement` → `items` → `furniture` → `layout`。
- markdown fence ```` ```json ... ``` ```` 会被剥离。
- `scale` 钳制到 `[MIN_AI_SCALE=0.05, MAX_AI_SCALE=5]`。

**HomeStage 内的 `runAiArrange` lambda** 是 UI 调 AI 的总入口，做了：
1. 按需 `scanModels` / `scanTextures` / `buildCatalog`。
2. `localFootprint(appliedPlan)` + `localOpenings(appliedPlan)` + `detectRooms(FloorPlan(walls=footprintWalls))`。
3. Advanced Thinking 时加载 `adventurex_fengshui_ai_config_v1.json` → `distillFengshuiPrompt`。
4. `requestAiLayout(...)` → Plan Mode 直接展示 suggestions；否则 `applyTextures`（先重建房间）→ `spawnLayout`（`resolveAiPlacements` → `placementController.placeFromAi` 每个 placement）。
5. Iterate 模式循环最多 3 轮，每轮 `requestAiLayout(iterate=true, iteration=k)`，`satisfied=true` 或空 placements 则停。
6. `finally`：`aiBusy=false`，若 `selectedModelName != null` 则 `placementController.reloadSelection()`（恢复 ghost）。

### 5.4 ModelLibrary（`content/ModelLibrary.kt`）
```kotlin
internal data class LibraryModel(val file: File, val displayName: String)
internal fun scanModels(context: Context): List<LibraryModel>   // 含 seedBundledAssetsIfNeeded
internal fun scanModelsIn(directory: File): List<LibraryModel>
internal val SUPPORTED_MODEL_EXTENSIONS = setOf("glb", "gltf", "usda", "usdc", "usdz")
internal fun modelDisplayName(fileName: String): String
internal suspend fun buildCatalog(models: List<LibraryModel>): List<CatalogModel>
internal data class CatalogModel(
    val file: File, val displayName: String,
    val center: Vector3, val halfExtents: Vector3, val bottomOffset: Float,
    val details: String? = null, val defaultScale: Float = 1f,
)
```
- 模型目录：`context.getExternalFilesDir(null)/models`（无需存储权限）。
- `buildCatalog` 通过 `.bounds-cache.json` 缓存测量结果（mtime 校验），避免重复 native 测量。

### 5.5 onModelSelected 房间可用性检查
```kotlin
onModelSelected = { model ->
    scope.launch {
        if (!roomAvailable) {
            status = "Generate a room first before placing furniture."
            return@launch
        }
        try {
            if (placementController.selectModel(model.file, model.displayName)) {
                selectedModelName = model.displayName
                val defaultScale = modelCatalog
                    .firstOrNull { it.displayName == model.displayName }?.defaultScale ?: 1f
                modelScale = defaultScale
                placementController.scale = defaultScale
                modelRotation = 0f
                placementActive = true
                uiOpen = false   // 自动隐藏主面板
            } else {
                selectedModelName = null
                status = "Could not load model ${model.displayName}."
            }
        } catch (e: Exception) { ... }
    }
}
```
- **契约**：必须先有房间（`roomAvailable`），否则拒绝；选中后从 `modelCatalog` 取 `defaultScale` 作为初始滑块值。

### 5.6 ObjectPlacement / PlacementController（`content/ObjectPlacement.kt`）
```kotlin
internal class PlacementController {
    var scale: Float = 1f
    var manualYaw: Float? = null
    val selectedModelName: String?
    val placedCount: Int
    val hasAimTarget: Boolean
    var isGhostBlocked: Boolean

    fun bind(navigationRoot: Entity)
    fun setFootprint(walls: List<PlanWall>, margin: Float)
    fun onRoomDestroyed()
    suspend fun selectModel(file: File, displayName: String): Boolean
    fun setManualYaw(degrees: Float?)
    suspend fun reloadSelection(): Boolean
    fun updateAim(originScene: Vector3, rotationScene: Quat, userPositionScene: Vector3?)
    fun hideGhost()
    fun releaseSelectionGhost()
    suspend fun drop(): Boolean
    suspend fun placeFromAi(model: CatalogModel, x: Float, z: Float, yawDegrees: Float, scale: Float): Boolean
    fun placedSummaries(): List<PlacedSummary>
    fun clearPlaced()
    fun undoLast(): Boolean
    fun dispose()
}
internal data class PlacedSummary(val modelName: String, val x: Float, val z: Float, val yawDegrees: Float)
```
- **生命周期**：`bind`（房间生成后）→ `selectModel`（用户选）→ `updateAim`（每帧）→ `drop`（扳机沿）。房间重建时 `onRoomDestroyed` → `bind` 新 root → `reloadSelection`。
- **ghost 颜色**：`GHOST_FREE_COLOR = Color4(0.35, 0.85, 0.65, 0.45)` 绿；`GHOST_BLOCKED_COLOR = Color4(0.95, 0.3, 0.22, 0.5)` 红。

### 5.7 FloorPlanModel（`content/FloorPlanModel.kt`）
```kotlin
internal data class FloorPlan(walls, openings, scale=1f, zoneNotes: String?)
internal data class PlanWall(id: Int, start: PlanPoint, end: PlanPoint, height=2.8f, thickness=0.16f)
internal data class PlanOpening(id, wallId, type: OpeningType, position, width, height, sill, depth=0.04f)
internal enum class OpeningType { DOOR, WINDOW }
internal fun demoFloorPlan(): FloorPlan   // 12m×6m 单间 open studio
internal fun FloorPlan.normalized(): FloorPlan
internal fun detectRooms(plan: FloorPlan): List<DetectedRoom>
internal fun clampToFootprint(walls, point, margin, rooms): PlanPoint
```

### 5.8 GeneratedRoom / TextureLibrary（`content/GeneratedRoom.kt` / `TextureLibrary.kt`）
```kotlin
internal class GeneratedRoom(val root: Entity, val navigationRoot: Entity, ...)
internal fun generateRoom(planInput: FloorPlan, textures: RoomTextures = RoomTextures()): GeneratedRoom
internal data class RoomTextures(wall, floor, ceiling, door, window: TexturedSurface? = null)
internal enum class SurfaceSlot { WALL, FLOOR, CEILING, DOOR, WINDOW }  // key = name.lowercase()
internal data class TextureSpec(file, displayName, surfaces, styles, roughness, metallic, normalMap, details)
internal fun scanTextures(context): List<TextureSpec>   // 在 HomeStage 内被调用
```

### 5.9 HomeStage 内的辅助函数（私有）
```kotlin
private fun localFootprint(plan: FloorPlan): Pair<List<PlanWall>, Float>
private fun localOpenings(plan: FloorPlan): List<OpeningDesc>
private suspend fun resolveRoomTextures(selection, catalog, cache): RoomTextures
private fun defaultRoughness(slot: SurfaceSlot): Float
private fun lerpAngleDegrees(from: Float, to: Float, t: Float): Float
private fun angleDeltaDegrees(a: Float, b: Float): Float
private fun yawFacingUserDegrees(from: Vector3, user: Vector3): Float   // 在 ObjectPlacement.kt
private fun roomStatus(plan: FloorPlan): String
```

---

## 6. 设计系统与 Token（Design system & tokens）

### 6.1 玻璃拟态（glassmorphism）
| Token | 值 | 用途 |
|-------|----|----|
| `AiGlassFill` | `Color(0x3DFFFFFF)` ≈ rgba(255,255,255,0.24) | 磨砂玻璃 pill 填充 |
| `AiGlassBorder` | `Color(0x33FFFFFF)` | 1px 半透明边框 |
| `AiCardBg` | `Color(0xCCFFF6E6)` | 奶白卡面 |
| `AiAccent` | `Color(0xFF7C7C7C)` 灰 | AI 主操作色 |
| `AiAccentDisabled` | `Color(0x337C7C7C)` | 禁用态 |
| `AiHint` | `Color(0x995A4632)` | 暖灰棕提示文 |
| `FigGlassBg` | `Color(0x4DFFFFFF)` ≈ 0.30 | Room Plan 按钮填充 |
| `FigGlassBgActive` | `Color(0xFFFFFEFE)` | 选中态实色 |
| `FigAccent` | `Color(0xFFFF9165)` 橙 | Room Plan 选中/活动 |
| `FurPreviewGradientStart/End` | `#F8E3CA / #F6AD88` | 家具预览卡渐变 |
| `FurAlertBg` | `Color(0xFFF6BFA9)` 暖桃 | 警示条 |
| `PanelArrow` 背景 | `Color(0x44FFFFFF)` ≈ 0.27 | 切换箭头半透明圆 |

### 6.2 圆角
- `PanelFrame`：`RoundedCornerShape(20.dp)`（外框）
- `CategoryChip` / `AiChip` / `AiToggleChip`：`RoundedCornerShape(5–8.dp)`
- `AiActionButton`：`RoundedCornerShape(8.dp)`
- `TexturesCard` / 预览卡：`RoundedCornerShape(14–23.dp)`
- `ViolationRow`：`RoundedCornerShape(12.dp)`
- `RotationSlider` 轨道：`RoundedCornerShape(3.dp)`
- `PanelArrow`：`CircleShape`

### 6.3 PicoTheme.colorScheme 语义色
风水面板强制使用语义色，**不硬编码十六进制**：
- `labelPrimary` —— 主文本（**所有 Text 必须显式设此色**，PicoTheme 不提供 `LocalContentColor`，默认黑色）。
- `labelPrimaryLight` —— Badge contentColor / Button contentColor。
- `labelSecondary` —— 次要文本（一句话建议、evidence）。
- `labelTertiary` —— 三级文本（条目数、evidence 标签、涉及对象）。
- `error` —— high severity。
- `alert` —— medium severity。
- `passable` —— low severity + 复检通过 snack 背景（绿色系）。
- `interaction` —— 重新判定按钮 containerColor + 未知 severity Badge 回退。
- `fillPrimary` —— **仅用于内部卡片容器**（如 `FengshuiPanelContent` 的根 Column），**禁止铺窗口根**（会盖掉系统 Vibrant 玻璃材质）。
- `fillSecondary` —— `ViolationRow` 容器。
- `dividerLine` —— 边框。

### 6.4 `fillPrimary` 铁律
> 卡片底色用 `PicoTheme.colorScheme.fillPrimary`（fill 系只用于**内部卡片容器**，禁止铺窗口根，会盖掉系统玻璃材质 Vibrant）。

`FurniturePanels.kt` 的 `PanelFrame` 用 `backgroundMaterial(true, Material.Regular)`（系统玻璃），风水面板因包在 `SpatialPopup` 内（自带 `Material.Thick` 玻璃壳），内部卡才用 `fillPrimary`。

### 6.5 Text 显式 color 铁律
> 所有 Text 显式 `color = PicoTheme.colorScheme.labelPrimary`（PicoTheme 不提供 `LocalContentColor`，不设会默认黑色）。

`FurniturePanels.kt` 早期代码大量用硬编码 `Color.White` / `Color(0xFFEEEEEE)` 等，**与新设计规范不一致**——重建时应统一改用语义色。

### 6.6 SpatialPopup vs placePanel
- **SpatialPopup**（`com.pico.spatial.ui.design.windows.SpatialPopup`）：**首选**，轻量空间弹窗，自带 `Material.Thick` 玻璃壳，`onDismissRequest` 可空，`popupPositionProvider` 有默认。
  - 风水面板用法：`SpatialPopup(onDismissRequest = onDismiss) { PicoTheme { SnackbarHost { FengshuiPanelContent() } } }`。
- **placePanel**（HomeStage 内私有）：用于把常驻面板（主面板、launcher）**一次性锚定**到世界坐标的 helper，通过 attachment entity 定位。

### 6.7 PICO Button / ButtonDefaults
- `Button(onClick, size = ButtonDefaults.Small|Max, colors = ButtonDefaults.buttonColors(...), modifier)`
- 风水重新判定按钮：`size = Small`，`containerColor = interaction`，`contentColor = labelPrimaryLight`。
- HUD Drop 按钮：`size = ButtonDefaults.Max`，`Modifier.fillMaxWidth()`。
- Undo/Delete：`size = Small`，`Modifier.weight(1f)` 并排。

### 6.8 其他组件
- `TextField`（prompt 框）、`NumberField` / `NumberFieldDefaults`（scale 输入，包装为 `DimensionField`）、`Badge` / `BadgeDefaults.badgeColors`、`ToggleableChip`（忽略本条）、`SnackbarHost` / `LocalSnackbarHostState`。

---

## 7. 交互模式（Interaction patterns）

### 7.1 RotationSlider（旋转滑块）
```kotlin
@Composable
private fun RotationSlider(value: Float, onValueChange: (Float) -> Unit, modifier: Modifier = Modifier)
```
- **手势**：`pointerInput(Unit) { detectDragGestures(onDragStart = { offset -> ... }) { change, _ -> change.consume(); ... } }` —— 触摸拖动任意位置实时改 ghost yaw。
- **`contentAlignment = Alignment.CenterStart`** —— 内容左对齐，拖动从左边缘开始。
- **进度计算**：`fraction = (offset.x / trackWidthPx).coerceIn(0,1)`，`onValueChange(fraction * 360f)`。
- **thumb 位置**：`thumbX = progress * trackWidthPx - 12f`，钳制到 `[0, trackWidthPx - 24f]`。
- **`onSizeChanged`** 读取 `trackWidthPx`。

### 7.2 HUD 一次性吸附【2026-10-22 起，原 rate-limit follow 已删除】
- ~~150ms + jitter dead-zone（`HUD_MIN_MOVE_METERS=0.02f` + `HUD_MIN_YAW_DEGREES=2f`），原因：每帧重绘 surface 触发模拟器 ANR watchdog。~~
- ~~大转向（>0.6m 或 >2°）瞬时 snap。~~
- **现状**：摆放开始时吸附一次即固定（见 §3.4）。

### 7.3 模型选择流
1. `onScanModels` → `scanModels` + `scanTextures` + `buildCatalog`（异步）。
2. 用户翻分类 chip → 翻 `‹›` → 点 Confirm selection。
3. `onModelSelected` → 检查 `roomAvailable` → `placementController.selectModel` → 设 `placementActive=true` + `uiOpen=false`。
4. 进入 HUD：`RotationSlider` 拖动改 yaw，Drop here / Undo / Delete all / Done。
5. Drop：`placementController.drop()`（ghost 销毁后重建）→ `placedCount` 更新。
6. Done：`placementActive=false` + `hideGhost()` + `uiOpen=true`。

### 7.4 风水「忽略本条」+ 重新判定
- `ToggleableChip(label = { Text("忽略本条") }, isToggleOn = false, onClick = onIgnore)`。
- `onIgnore`：`ignoredRules = ignoredRules + v.ruleId` → `doRecheck()`（规则从列表消失 + 重新判定）。
- `doRecheck()`：`FengshuiController.recheck()` → `filter { it.ruleId !in ignoredRules }` → 空则 `snackbarState.show("复检通过", backgroundColor = passable)`。

### 7.5 重新判定 Button
```kotlin
Button(
    onClick = { doRecheck() },
    size = ButtonDefaults.Small,
    colors = ButtonDefaults.buttonColors(
        containerColor = PicoTheme.colorScheme.interaction,
        contentColor = PicoTheme.colorScheme.labelPrimaryLight,
    ),
    modifier = Modifier.fillMaxWidth(),
) { Text("重新判定") }
```

### 7.6 SnackbarHost 绿色「复检通过」
- `SnackbarHost { FengshuiPanelContent() }` 包在 `PicoTheme` 内。
- `snackbarState.show(message = "复检通过", backgroundColor = passColor)` —— `passColor = PicoTheme.colorScheme.passable`（绿色系）。
- **注意**：`passable` 等 colorScheme 角色是 `@Composable getter`，必须在 Composable 作用域提前读取（`val passColor = PicoTheme.colorScheme.passable`），不能放进非 Composable 的 `doRecheck()` 里。

### 7.7 AI 模型选择
- `AI_MODEL_OPTIONS` 来自 `BuildConfig.AI_API_MODELS`（逗号分隔，去 `gpt-` 前缀）。
- `AI_MODEL_CHIPS_PER_ROW = 4`，`chunked` 后每行用 `weight(1f)`，末行用 `Spacer(weight(1f))` 补齐避免拉伸。
- `aiModel` 默认 `BuildConfig.AI_API_MODEL`，可运行时切换。

---

## 8. 风水面板细节（Fengshui panel specifics）

### 8.1 severity Badge 颜色
```kotlin
@Composable
private fun SeverityBadge(severity: String) {
    val (backgroundColor, label) = when (severity.lowercase()) {
        "high" -> PicoTheme.colorScheme.error to "high"
        "medium" -> PicoTheme.colorScheme.alert to "med"
        "low" -> PicoTheme.colorScheme.passable to "low"
        else -> PicoTheme.colorScheme.interaction to severity
    }
    Badge(
        badgeColor = BadgeDefaults.badgeColors(
            backgroundColor = backgroundColor,
            contentColor = PicoTheme.colorScheme.labelPrimaryLight,
        ),
    ) { Text(text = label, style = PicoTheme.typography.labelSmall, fontSize = 10.sp) }
}
```
- Badge 签名是 `badgeColor: BadgeColors`（**非** `containerColor/contentColor`），必须用 `BadgeDefaults.badgeColors(...)` 构造。
- content 为 `RowScope` 尾随 lambda，文本颜色由 `BadgeColors.contentColor` 提供。

### 8.2 可展开 violation_text + evidence
- `ViolationRow` 整行 `clickable(onClick = onToggleExpand)`。
- `AnimatedVisibility(visible = expanded, enter = expandVertically(), exit = shrinkVertically())`：
  - `violation.violationText`（非空时）→ `bodySmall` 12sp，`labelPrimary`。
  - `"evidence:"` 标签 → `labelMedium` 11sp，`labelTertiary`。
  - `evidence.entries.joinToString("\n") { "  ${it.key} = ${it.value}" }` → `bodySmall` 12sp，`labelSecondary`。
  - `objects` 非空时 `"涉及对象: ${objects.joinToString(", ")}"` → `labelMedium` 11sp，`labelTertiary`。

### 8.3 忽略 toggle + 重新判定
见 §7.4。`ToggleableChip(label = { Text("忽略本条", labelMedium, 12.sp) }, isToggleOn = false, onClick = onIgnore)` —— `label` 是**首个参数**（非尾随 lambda），需显式传。

### 8.4 SpatialPopup 包裹顺序
```kotlin
SpatialPopup(onDismissRequest = onDismiss) {
    PicoTheme {                       // 1. PicoTheme 根
        SnackbarHost {                // 2. SnackbarHost 提供 LocalSnackbarHostState
            FengshuiPanelContent()    // 3. 内容
        }
    }
}
```
- `PicoTheme` 必须包在最外层，提供 colorScheme / typography / `LocalSnackbarHostState`。
- `SnackbarHost` 必须在内容外层，否则 `LocalSnackbarHostState.current` 在 Stage 上下文会静默失败（只在 WindowContainer/Popup 内生效）。

### 8.5 卡片容器
```kotlin
Column(
    modifier = Modifier.width(420.dp).height(540.dp)
        .clip(RoundedCornerShape(20.dp))
        .background(PicoTheme.colorScheme.fillPrimary)   // 仅内部卡
        .border(1.dp, PicoTheme.colorScheme.dividerLine, RoundedCornerShape(20.dp))
        .padding(20.dp)
        .verticalScroll(rememberScrollState()),
)
```

---

## 9. 已知痛点 / 重建时应改进处（Known pain points）

### 9.1 面板切换逻辑耦合在 FurniturePanels.kt
- `MainPanelSwitcher` + `PanelArrow` 定义在 `HomeStage.kt`，但三个被切换的面板 `FloorPlanExperiencePanel` / `FurnitureLibraryPanel` / `AiArrangePanel` 分散在 `FloorPlanDesigner.kt` / `FurniturePanels.kt`。
- **风水面板未接入 switcher**：`FengshuiPanel` 是独立 `SpatialPopup`，`FengshuiPanel.kt` 注释「未改 FurniturePanels.kt 与现有面板切换逻辑」——重建需决定是接入主切换器（变 4 选 1）还是保留独立弹窗。

### 9.2 offset-clipping workaround
- `MainPanelSwitcher` 用 `Row(spacedBy(16.dp))` 把箭头放面板**外侧**，而非叠加。注释：「the panel's glass material surface can't cover the arrows」。
- 重建若想用叠加式箭头，需验证玻璃材质不会盖住可点击区域。

### 9.3 HUD rate-limit 必要性【2026-10-22 已废止】
- ~~150ms + dead-zone 是**模拟器 ANR watchdog** 的权宜之计。真机上可能可以更快，但重建时不应直接去掉——应保留为可配置常量，或在真机验证后调小。~~
- **现状**：HUD 不再持续移动（一次性吸附），该问题随之消失。重建若恢复跟随，需重新评估该代价。

### 9.4 UI rig 1:1 跟踪（无平滑）的副作用【2026-10-22 已废止】
- ~~位置 + yaw 都 1:1 跟踪，注释解释 lerp 会导致椭圆摆动。但 1:1 意味着头部抖动会直接传到面板。`UI_RIG_MIN_MOVE_METERS=0.03f` 死区缓解亚毫米，但 yaw 无死区（旧 3° 死区已移除因导致椭圆）。重建需重新权衡。~~
- **现状**：持续跟踪已整体删除，面板改为一次性锚定的固定悬浮窗（见 §0 变更记录与 §3.3）。
  重建时若想恢复跟随，必须先解决「面板表面每次 Transform 变更整面重绘」的成本问题，否则会复现闪卡。

### 9.5 硬编码颜色 vs 语义色不一致
- `FurniturePanels.kt` 早期面板大量用 `Color.White` / `Color(0xFFEEEEEE)` / `FurPrimaryText` 等硬编码色。
- `FengshuiPanel.kt`（新规范）强制用 `PicoTheme.colorScheme.*` 语义色。
- **重建应统一改用语义色**，否则两套面板视觉不一致且无法随主题切换。

### 9.6 硬编码数值应为 token
- 面板宽高（420/550/620/460/540dp）、箭头 48dp、间距 16dp、圆角 5–23dp、字号 10–21sp、距离 0.5/0.55/0.78m 等，都散落各处。
- 重建应集中为 design token 常量。

### 9.7 HomeStage.kt 巨大（>64KB）
- 单文件含全部装配 + 状态 + runAiArrange lambda（几百行）+ 固定悬浮窗锚定 + 房间重建 + debug hook。
- 重建时应拆分：状态持有、AI 编排、跟踪 rig、面板装配各自独立模块。

### 9.8 runAiArrange 内联在 HomeStage
- 整个 AI 编排（扫描/测量/prompt/iterate/spawn/texture）以 `val runAiArrange: () -> Unit = runAiArrange@{ ... }` 内联在 `HomeStage` 内，数百行。
- 重建应抽到独立 `AiArrangeOrchestrator` / ViewModel，UI 只触发 `onArrangeWithAi`。

### 9.9 debug hook 文件触发
- `ai_test_prompt.txt` 文件轮询（`if (BuildConfig.DEBUG)`）支持 `place:<name>` / `ui:toggle` / 任意 prompt。重建可保留作为 e2e 测试入口，但应隔离到独立 debug 模块。

### 9.10 风水场景文件不一致
- `FengshuiController.init` 默认 `layout_2br_violations.json`，但 `HomeStage` 调用时传 `layout_2br_clean.json`。重建应明确默认场景策略。

### 9.11 风水面板未感知真实场景
- 当前风水判定读的是 `assets/fengshui/*.json` 静态场景，**不感知**用户实际摆放的家具（`placementController.placedSummaries()` 未喂给 FengshuiController）。
- 重建若想联动，需新增 `FengshuiController.switchSceneFromPlaced(placedSummaries, walls)` 之类的契约。

---

## 10. 重建清单（Rebuild checklist）

> 勾选确认新 UI 实现了以下功能，契约保持一致或显式改写。

### 10.1 面板装配
- [ ] 单入口 `HomeStage()` → `SpatialView(initial, update, attachments)`。
- [ ] 三个 attachment：`main-panel` / `placement-hud` / `ui-launcher`。
- [ ] 初始位置：main-panel `(0,1.3,-0.5)`、launcher `(0,0.82,-1.05)`、placement-hud `(0,1.2,-0.7)` 且 `enabled=false`。
- [ ] 决定风水面板挂载方式（接入 switcher / 独立 SpatialPopup / 其他）。

### 10.2 主面板切换器
- [ ] `MainPanel` 枚举（至少 RoomPlan / FurnitureLibrary / AiArrange，可选 Fengshui）。
- [ ] `MainPanelSwitcher`：`Row(spacedBy=16.dp)` + 左右 `PanelArrow` + `AnimatedContent(tween(300), slideIntoContainer/slideOutOfContainer)`。
- [ ] `PanelArrow`：48dp、`CircleShape`、`Color(0x44FFFFFF)`、`‹`/`›` 32sp White。
- [ ] 循环顺序 RoomPlan→FurnitureLibrary→AiArrange→RoomPlan。

### 10.3 UI rig：固定悬浮窗锚定（2026-10-22 起，原「跟随」清单已废止）
- [x] UI 打开时一次性锚定（`LaunchedEffect(uiOpen)` + `anchors.rigDone` + `rigAnchorPulse` 自终止重试）。
- [ ] 若重建后要恢复跟头：先解决面板整面重绘成本，再决定 yaw-only / 位置+yaw / 平滑方案。
- [ ] `placePanel(id, ahead, side, dy)` 用 `eye + fwd*ahead + left*side`（锚定偏移仍在此调）。
- [ ] 主面板 `placePanel("main-panel", 0.5f, 0f, -0.2f)`（仅 `uiOpen` 时）。
- [ ] launcher `placePanel("ui-launcher", 0.55f, 0f, -0.78f)`（始终）。
- [ ] ~~100ms ticker 驱动 update 重跑~~（已删除；仅锚定未成功时脉冲重试）。
- [ ] `uiOpen` 切换时 force snap（`uiRig.eye = null`）。

### 10.4 Placement HUD：一次性吸附（2026-10-22 起，原「跟随」清单已废止）
- [x] 摆放开始时 snap 到正前方 0.5m、下 0.2m 并朝向用户，之后固定（`anchors.hudDone` + `hudAnchorPulse`）。
- [x] 隐藏时重置，下次摆放重新吸附。
- [ ] ~~150ms rate-limit + 0.02m/2° dead-zone + 0.6m snap~~（已删除）。
- [ ] ~~lerp 0.35f + `lerpAngleDegrees` 最短弧~~（已删除）。

### 10.5 各面板契约
- [ ] **RoomPlan**：`FloorPlanExperiencePanel(plan, appliedPlan, selectedEnvironment, showcaseAvailable, roomAvailable, expanded, status, availableTextures, selectedTextures, onPlanChange, onApplyPlan, onEnvironmentSelected, onTextureSlotChange, onApplyTextures, onExpandedChange)` —— 签名保持或显式重构。
- [ ] **FurnitureLibrary**：`FurnitureLibraryPanel(availableModels, selectedModelName, modelScale, placedCount, roomAvailable, onScanModels, onModelSelected, onModelScaleChange, onClearPlaced)`。
- [ ] **AiArrange**：`AiArrangePanel(aiPrompt, aiBusy, aiStatus, roomAvailable, advancedThinking, planMode, iterateMode, aiModel, onAdvancedThinkingChange, onPlanModeChange, onIterateModeChange, onAiPromptChange, onAiModelChange, onArrangeWithAi, onResetRoom)`。
- [ ] **PlacementHud**：`PlacementHudPanel(selectedModelName, placementActive, placedCount, aimStatus, roomAvailable, rotationDegrees, onPlacementActiveChange, onDropNow, onClearPlaced, onRotationChange, onUndo)`。
- [ ] **Fengshui**：`FengshuiPanel(visible, onDismiss)` + `FengshuiPanelContent()`，`SpatialPopup { PicoTheme { SnackbarHost { content } } }`。

### 10.6 领域逻辑契约（保留复用）
- [ ] `FengshuiController.init / switchScene / recheck / currentAssetName` 签名不变。
- [ ] `Violation` / `RuleMeta` / `Params` 数据形状不变。
- [ ] `requestAiLayout / parseAiLayout / resolveAiPlacements / resolveAiTextures / distillFengshuiPrompt / buildCatalog` 签名不变。
- [ ] `AiLayout` / `AiPlacement` / `ResolvedAiLayout` / `ResolvedAiPlacement` 形状不变。
- [ ] AI 响应解析兼容两种格式：`{"x":..,"z":..}` 与 `{"position":[x,y,z]}`。
- [ ] 数组键名回退：`placements`/`placement`/`items`/`furniture`/`layout`。
- [ ] `PlacementController` 全公开方法签名不变（`bind/setFootprint/selectModel/reloadSelection/updateAim/drop/placeFromAi/placedSummaries/clearPlaced/undoLast/onRoomDestroyed/releaseSelectionGhost/hideGhost/dispose`）。
- [ ] `LibraryModel` / `CatalogModel` / `TextureSpec` / `SurfaceSlot` / `FloorPlan` / `PlanWall` / `PlacedSummary` 形状不变。
- [ ] `scanModels / scanTextures / buildCatalog / generateRoom / detectRooms / clampToFootprint` 不变。

### 10.7 onModelSelected 流程
- [ ] 检查 `roomAvailable`，否则 `status = "Generate a room first before placing furniture."`。
- [ ] `placementController.selectModel(file, displayName)` 成功 → 设 `selectedModelName`、`modelScale = modelCatalog.defaultScale`、`placementController.scale`、`modelRotation=0`、`placementActive=true`、`uiOpen=false`。
- [ ] 失败 → `selectedModelName=null`、`status` 报错。

### 10.8 runAiArrange 编排（可抽到独立模块，但流程不变）
- [ ] 按需 `scanModels` / `scanTextures` / `buildCatalog`。
- [ ] `localFootprint` + `localOpenings` + `detectRooms`。
- [ ] Advanced Thinking → 加载 `adventurex_fengshui_ai_config_v1.json` → `distillFengshuiPrompt`。
- [ ] `requestAiLayout(...)` → Plan Mode 展示 suggestions；否则 `applyTextures`（先重建）→ `spawnLayout`（`resolveAiPlacements` → `placeFromAi`，每个 `delay(200)` 防 ANR）。
- [ ] Iterate 循环最多 3 轮，`satisfied=true` 或空 placements 停。
- [ ] `finally`：`aiBusy=false`，若 `selectedModelName != null` 则 `reloadSelection()`。

### 10.9 设计系统
- [ ] 玻璃拟态：`Color(0x3DFFFFFF)` 填充、`0x33FFFFFF` 边框、圆角 5–23dp。
- [ ] 灰色 accent `#7C7C7C`（AI 面板）。
- [ ] **所有 Text 显式 `color = PicoTheme.colorScheme.labelPrimary`**（或对应语义色），不用硬编码 `Color.White`。
- [ ] `fillPrimary` **仅内部卡片**，不铺窗口根。
- [ ] `SpatialPopup` 优先用于轻量弹窗；常驻面板的一次性锚定用 `placePanel`。
- [ ] PICO `Button` / `ButtonDefaults.Small|Max` / `buttonColors`。
- [ ] `Badge` / `BadgeDefaults.badgeColors`（非 containerColor/contentColor）。
- [ ] `ToggleableChip(label = {...}, isToggleOn, onClick)` —— label 是首个参数。

### 10.10 交互模式
- [ ] `RotationSlider`：`detectDragGestures`、`contentAlignment=Alignment.CenterStart`、`onSizeChanged` 读 trackWidth、thumb 钳制。
- [ ] ~~HUD rate-limit 150ms + dead-zone（保留为可配置常量）~~（2026-10-22 已删除，HUD 改为一次性吸附）。
- [ ] 风水「忽略本条」+ `doRecheck()` + 绿色 `snackbarState.show("复检通过", backgroundColor=passable)`。
- [ ] 重新判定 Button：`Small` + `containerColor=interaction` + `contentColor=labelPrimaryLight`。
- [ ] AI 模型 chip 网格：`chunked(4)` + 末行 `Spacer(weight(1f))` 补齐。

### 10.11 调试与边界
- [ ] `BuildConfig.DEBUG` 时保留 `ai_test_prompt.txt` 文件触发 hook（`place:` / `ui:toggle` / prompt）。
- [ ] `FengshuiController.init` 默认场景与 HomeStage 调用场景对齐（明确选 `layout_2br_clean.json` 还是 `violations.json`）。
- [ ] 房间重建时 `onRoomDestroyed` → `bind` 新 root → `reloadSelection`（非 aiBusy 时）。
- [ ] `placementController.dispose()` + `textureCache.close()` 在 `DisposableEffect(Unit)` onDispose。

---

## 附：关键文件路径速查

| 文件 | 作用 |
|------|------|
| `content/HomeStage.kt` | 入口、装配、固定悬浮窗锚定（UI rig + HUD）、runAiArrange、MainPanelSwitcher、PanelArrow |
| `content/FurniturePanels.kt` | UiLauncherPanel、FurnitureLibraryPanel、PlacementHudPanel、AiArrangePanel、TexturesCard、RotationSlider、AiToggleChip、AiChip、AiActionButton、CategoryChip、PanelFrame、categorizeModel、loadModelPreview |
| `content/FengshuiPanel.kt` | FengshuiPanel（SpatialPopup 壳）、FengshuiPanelContent、ViolationRow、SeverityBadge |
| `content/FloorPlanDesigner.kt` | FloorPlanExperiencePanel、GlassButton、AppEnvironment、DesignerMode、PlanCanvasTransform |
| `content/AiArranger.kt` | requestAiLayout、buildArrangementMessages、parseAiLayout、resolveAiPlacements、resolveAiTextures、distillFengshuiPrompt、buildCatalog、CatalogModel、AiLayout、AiPlacement |
| `content/ModelLibrary.kt` | LibraryModel、scanModels、buildCatalog 支持、measureModelBounds、computeDefaultScale、distillModelDetails |
| `content/ObjectPlacement.kt` | PlacementController、YawBox、PlacedSummary、yawFacingUserDegrees、yawBoxesOverlap |
| `content/FloorPlanModel.kt` | FloorPlan、PlanWall、PlanOpening、demoFloorPlan、detectRooms、clampToFootprint、DetectedRoom |
| `content/GeneratedRoom.kt` | GeneratedRoom、generateRoom、RoomTextures、TexturedSurface |
| `content/TextureLibrary.kt` | SurfaceSlot、TextureSpec、scanTextures |
| `fengshui/FengshuiController.kt` | FengshuiController（init/switchScene/recheck/currentAssetName） |
| `fengshui/FengshuiChecker.kt` | FengshuiChecker.check、6 条规则实现 |
| `fengshui/RuleLibrary.kt` | Violation、RuleMeta、Params、Scene、Wall、Door、Furniture、loadScene、loadRules |
| `fengshui/GeomUtils.kt` | 2D 几何工具（headingVec、angleDeg、pointSegDist、segCross、los、rectCorners、backMidpoint、rectsIntersect、rectGap、cornerInFan） |
