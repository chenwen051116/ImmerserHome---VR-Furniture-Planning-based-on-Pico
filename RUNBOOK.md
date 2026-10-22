# PICO Room Planner — 完整运行与开发手册（给另一台设备的你 / Kimi)

这份文档的目标是：**在全新设备上读一遍就能把整套系统跑起来，并能安全地修改任何代码。**
内容按"先跑起来 → 再理解系统 → 再动手改"的顺序组织。

---

## 0. 这个包里有什么

```
TestFull/
├── app/                        # Android 应用（PICO Spatial SDK, Kotlin + Compose）
│   ├── src/main/...            # 全部源码（见 §8 代码地图）
│   └── build.gradle.kts        # 含 BuildConfig 注入（ai.api.* → AI_API_*）
├── editor-asset/src/           # Showcase 场景源资产（Gradle 构建出 .bundle）
├── models/                     # 家具模型库（glb + 每个模型一个 sidecar .json）
│                               # 和表面纹理（jpg/png + sidecar .json）
├── tools/                      # 离线工具（Python）
│   ├── glb-rescale.py          # 量尺寸 / 把真实尺寸烘进 GLB
│   ├── glb-shrink-textures.py  # 把 GLB 内嵌贴图缩到 ≤1024（防模拟器 OOM）
│   └── seed-bounds-cache.py    # 离线计算包围盒并推送 .bounds-cache.json
├── model-manager/              # 设备文件管理网页工具（Node，零依赖）
├── floor-plan-tool/            # 平面图网页小工具（独立于 app）
├── docs/                       # Figma 远程 Dev Mode 方案
├── gradle/, gradlew*           # Gradle Wrapper（会自行下载 Gradle）
├── build.gradle.kts, settings.gradle.kts, gradle.properties
├── local.properties.example    # 复制成 local.properties 后改路径（见 §2）
├── push-model.sh / .cmd        # 老的单模型推送脚本（现在推荐 Model Manager）
├── RUNBOOK.md                  # 本文件
└── .git/                       # 完整 git 历史（可以查每个改动为什么发生）
```

不包含（需要你自行安装，见 §1)：JDK、Android SDK、PICO SDK 与模拟器本体、Gradle 发行版。
不包含的几处是故意的：`build/`（构建产物，重新生成即可）、`models/*.zip`（未转换的原始模型存档，
体积大；当前 models/ 目录里的文件已是"真实尺寸 + 贴图≤1024"的成品）。

---

## 1. 前置环境（一次性安装）

| 需要 | 用途 | 安装方式 |
|---|---|---|
| JDK 17 | 构建 Android 应用 | 直接用 Android Studio 自带的 JBR；或任意 JDK 17+。构建时设 `JAVA_HOME` |
| Android SDK (platform-tools, API 36) | adb、编译 | Android Studio → SDK Manager |
| PICO SDK 0.13.x + pico-cli + Emulator bundle | 空间 SDK 依赖与模拟器 | PICO 开发者官网下载；装完 `pico-cli emulator doctor` 自检 |
| Python 3.9+ 与 `Pillow`、`numpy` | tools/ 三个脚本 | `pip install pillow numpy` |
| Node.js 18+ | model-manager 网页工具 | 官方安装包 |

模拟器安装与启动（装完 PICO SDK 后）：

```bash
pico-cli emulator doctor      # 环境自检
pico-cli emulator install     # 下载模拟器镜像
pico-cli emulator create      # 创建 AVD（默认 Pico_Emulator_0_13, RAM 6144MB）
pico-cli emulator start       # 启动（首次冷启动很慢，几分钟）
pico-cli emulator status      # 确认 ADB online: yes
```

> **AVD 放哪**：默认在 `C:\Users\<你>\AppData\Local\PICO\sdk\avd`。创建需要 ~12GB 磁盘。
> C 盘不够就挂到别的盘：把该目录移到 D 盘后做 junction：
> `mklink /J "C:\Users\<你>\AppData\Local\PICO\sdk\avd" "D:\pico-avd"`(cmd 管理员窗口执行）。
> **RAM**:PICO 运行时基线自己就要 ~3.6GB,6144MB 的默认 AVD 能跑本应用（含 1 个重模型峰值）;
> 想同时摆多张大床建议 8192MB（改 AVD 目录下 config.ini 与 hardware-qemu.ini 的 hw.ramSize 后重启）。

---

## 2. 配置 local.properties

```bash
cp local.properties.example local.properties
# 编辑 sdk.dir（你的 Android SDK 路径）和 spatial.tools.dir（你的 PICO 工具路径）
```

`ai.api.*` 三项是 AI 布置功能的 OpenAI 兼容端点（示例里是当前可用的 relay 与 key,`gpt-5`)。
它们会在构建时注入 `BuildConfig.AI_API_BASE / AI_API_KEY / AI_API_MODEL`——**改了要重新构建**。
想换模型：`ai.api.model=gpt-4o-mini`（快但布局质量差）或任何 relay 上的 OpenAI 兼容模型。

> **⚠️ 改 local.properties 必须走 clean 构建（重要纪律）**
>
> `BuildConfig` 的 `String` 字段在 Kotlin 编译期会被**内联**到引用处的字节码里（不是运行时读取）。
> 如果只改 `local.properties` 后跑 `./gradlew.bat assembleDebug`，Gradle 会重新生成 `BuildConfig.java`
> （新值进入了 `classes4.dex` 里的 BuildConfig.class），但因为没有任何 `.kt` 源文件变动，
> `compileDebugKotlin` 任务 `UP-TO-DATE`，`AiProvider.kt` / `FurniturePanels.kt` 等引用点
> **不会被重编译**——它们的 `classes3.dex` 字节码里仍然内联着旧值（旧密钥、旧模型列表）。
> 表现：装机后运行时拿到旧 `AI_API_MODEL`、旧 `AI_API_MODELS`、旧 `AI_API_KEY`，新配置不生效。
>
> **正确做法（二选一）**：
> - **方案 A（推荐，慢但可靠）**：`./gradlew.bat clean assembleDebug`。`clean` 强制全量重编译，
>   所有引用 `BuildConfig.AI_API_*` 的 `.kt` 文件都会被重新编译，新值进入所有 `classes*.dex`。
>   构建耗时比增量长很多，给足 10 分钟超时。
> - **方案 B（快，需手动维护）**：只跑 `assembleDebug` 之前，先 `touch` 一下这两个文件
>   （它们是仅有的 `BuildConfig.AI_API_*` 内联点）：
>   ```bash
>   touch app/src/main/java/com/example/testfull/content/AiProvider.kt
>   touch app/src/main/java/com/example/testfull/content/FurniturePanels.kt
>   ```
>   这样 `compileDebugKotlin` 会重编译这两个文件，新 BuildConfig 值进入 `classes3.dex`。
>   如果未来又新增了引用 `BuildConfig.AI_API_*` 的 `.kt` 文件，必须把新文件也加进 `touch` 列表。
>
> **验证标准**：构建日志里 `compileDebugKotlin` 必须是真实执行（带 `> Task :app:compileDebugKotlin`
> 而非 `> Task :app:compileDebugKotlin UP-TO-DATE`）；装机后状态文案与芯片显示的模型名应等于
> `local.properties` 里的 `ai.api.model`，而非 BuildConfig 默认值。

---

## 3. 构建、安装、启动

Git Bash（Windows）下：

```bash
export JAVA_HOME="/c/Program Files/Android/Android Studio1/jbr"   # 按你的 JBR 路径改
./gradlew.bat :app:testDebugUnitTest :app:assembleDebug --console=plain

pico-cli app install app/build/outputs/apk/debug/app-debug.apk
ADB="/c/Users/Taven/AppData/Local/Android/Sdk/platform-tools/adb.exe"   # 按你的 adb 路径改
"$ADB" shell am force-stop com.example.testfull      # pico-cli launch 不会重启已运行的 app
pico-cli app launch com.example.testfull
```

> 单元测试全程不需要模拟器；`:app:testDebugUnitTest` 全绿即代码健康。

---

## 4. 家具模型管线（models/ 里的东西怎么来的、怎么加）

设备上的模型目录：`/sdcard/Android/data/com.example.testfull/files/models/`。
**推送方式**（三选一）:
- `node model-manager/server.js` 后开 http://localhost:8931，网页拖放上传（推荐，也能删/清空）;
- `./push-model.sh <file.glb>`;
- 手动 `adb push file /sdcard/Android/data/com.example.testfull/files/models/`(Git Bash 下务必先
  `export MSYS_NO_PATHCONV=1`，否则 `/sdcard` 会被改写成 `C:/Program Files/Git/sdcard`)。

**新模型入库两步走**（重要！否则尺寸错、还可能崩）:
```bash
python tools/glb-shrink-textures.py new.glb          # 1) 内嵌贴图缩到 ≤1024（防 LMK 杀进程）
python tools/glb-rescale.py measure new.glb          # 2) 量真实包围盒（含节点变换）
python tools/glb-rescale.py bake new.glb 宽 深 高     # 3) 把真实尺寸烘进 GLB（米）
# 4) 给 new.json 写 sidecar（schema 见 §4.1）,geometry 填 bake 后的实际值
```
推送到设备后，在 app 的 Furniture 面板点 Scan 即可；AI 也会把它列入目录。

### 4.1 家具 sidecar JSON(schema_version 1，全部可空；空字段会被"蒸馏"剔除不进 prompt)

```json
{
  "schema_version": 1,
  "identity": {"id": "bed-001", "name": "圆枕软包床", "description": "…", "status": "draft"},
  "classification": {"category": "bed", "room_types": ["bedroom"]},
  "geometry": {"width_m": 2.008, "depth_m": 1.414, "height_m": 0.698},
  "appearance": {"colors": [], "materials": []},
  "style_assessment": {"scores": {"style.nordic": {"score": 0.6}, "style.chinese": {"score": null}}},
  "placement": {"support_surface": "floor", "against_wall": null,
                "front_clearance_m": null, "side_clearance_m": null},
  "notes": null
}
```
- `geometry.*` 是**真实尺寸**(app 用它算 defaultScale；若与 GLB 实测一致则 scale=1，即现状）。
- `classification.room_types` 供 AI 分区摆放；`style_assessment.scores` 供风格匹配（0~1)。
- app 还会显示每个模型文件大小，供判断加载轻重。

### 4.2 纹理（表面皮肤）

纹理 = 图片（png/jpg/webp，建议 1024² POT,sRGB)+ 同名 `.json`:
```json
{"schema_version":1, "type":"surface_texture",
 "identity":{"id":"red-brick-wall","name":"Red brick"},
 "classification":{"surfaces":["wall"], "styles":["industrial","loft"]},
 "maps":{"base_color":"red-brick-wall.jpg","normal":"red-brick-wall_n.jpg"},
 "material":{"roughness":0.95,"metallic":0.0},
 "tiling":{"meters_per_tile":1.0}}
```
- 命名约定：`<名>.jpg` + 可选法线 `<名>_n.jpg`（无 sidecar 时也会自动关联）。
- `surfaces` 限制可贴的面（wall/floor/ceiling/door/window);AI 换肤也强制遵守。
- 窗可以用 RGBA（框不透明、玻璃半透明）。

### 4.3 包围盒缓存（必须做，否则首次 Scan/AI 会逐个原生测量，慢且可能崩）

```bash
python tools/seed-bounds-cache.py --models-dir models --package com.example.testfull --push
```
它离线算好每个模型的包围盒并推送 `.bounds-cache.json`（按设备文件 mtime 校验）。
**模型变动后要重跑一次**(mtime 变了缓存才失效）。

---

## 5. AI 系统怎么工作（改它之前先读）

入口：AI Arrange 面板（或调试钩子）。流程：

1. `buildCatalog` 量好库（缓存优先）→ 每个模型得到 center/halfExtents/bottomOffset/defaultScale/details（蒸馏后的 sidecar)。
2. `buildArrangementMessages` 组 prompt:
   - **system preprompt**：室内设计师角色 + 空间词汇表（next to=0.05–0.3m 缝隙、against wall、around X 且朝向 X、facing、opposite、corner、走道≥0.6m、门前≥1m)+ 房间语义（闭合墙环=一个房间；卧室/浴室/客厅/餐厅/办公的典型组成）+ 家具数据规则（schema v1 字段含义、null=未知、可复用同名模型）+ 风格规则（modern/cozy)+ 输出 schema + 示例。
   - **user**：结构化 ROOM JSON(bounds/walls(带 id)/openings(door|window, 所属墙， 中心， 宽）/已在场的家具（带尺寸）)+ 完整 LIBRARY（名称 + 真实尺寸 + DETAILS)+ 可选 TEXTURES（面/风格/DETAILS)+ 用户请求 + 规则。
3. POST `{base}/chat/completions`(`response_format: json_object`, temperature 0.4, 读超时 180s;gpt-5 约 90s)。
4. `parseAiLayout` 容错解析 → `resolveAiPlacements` 物理校验：
   - 未知模型跳过；位置按"半对角线+基础边距"夹回房间多边形内（45° 旋转也不穿墙）;
   - 与已接受项 XZ 包围盒相交 → 沿远离方向 0.05m 步进推开（tolerance=0，推不开才跳过，最多 4m);
   - AI 的 scale × 模型 defaultScale = 有效 scale（校验与生成共用）。
   - 纹理选择 `resolveAiTextures`（名称模糊归一化匹配 + surfaces 强制）。
5. 应用：有纹理则**先重建房间并等待完成**，再清空旧家具，逐个 `placeFromAi` 生成（全包围盒碰撞体 + CCD + 0.08m 抬升落下）。状态栏报告 placed/adjusted/skipped/notes。

改 prompt 在 `AiArranger.kt` 的 `buildArrangementMessages`；改校验在 `resolveAiPlacements` / `separateFromBoxes`。

---

## 6. 调试手段（都非常用）

- **调试钩子**(debug 包专属）：往设备写文件即触发，无需点 UI:
  ```bash
  adb shell "echo 'give me a modern bedroom' > /sdcard/Android/data/com.example.testfull/files/ai_test_prompt.txt && chmod 666 /sdcard/Android/data/com.example.testfull/files/ai_test_prompt.txt"
  # 触发一次完整 AI 布置。chmod 666 必须（app 读不到 660 的文件，会读到空串并删除）
  adb shell "echo 'place:bed-001' > ...同路径... && chmod 666 ..."   # 模拟"选中模型"（加载 ghost 并开摆放）
  ```
- **日志**(user 版镜像不可见 D 级日志，所以关键日志都打的是 W):`adb logcat -d | grep -E "HomeStage|AiArranger|ModelLibrary|PlacementController|TextureLibrary"`。
  全请求（ROOM JSON）与 AI 原文都在 `AiArranger` 标签里。
- **截图**:`adb exec-out screencap -p > shot.png`。
- **单元测试**:`./gradlew.bat :app:testDebugUnitTest`(PlacementMath/AiArranger/ModelLibrary/TextureLibrary/FloorPlanModel 五个测试类）。
- **Model Manager**:`node model-manager/server.js` → http://localhost:8931（传/删/清空设备 models 目录）。

---

## 7. 模拟器生存指南（真机没有这些破事）

- **启动必弹"没有响应"**:x86 模拟器用 Houdini 翻译 ARM 空间运行时，冷启动卡 >5s 触发启动 ANR。
  **点"等待"**（不是"关闭应用")，一次就好。
- **LMK（低内存杀手）**：内存紧张时内核连系统进程一起杀（logcat 见 `Zygote: Process X exited due to signal 9`)。
  应对：贴图 ≤1024(§4)、AI 生成前释放 ghost（代码已做）、大模型一个个来、必要时 `pico-cli emulator stop/start`。
- **性能**：正常 ~1–15 FPS;`FRAME_TOO_SLOW` 刷屏是常态不是病。
- **不要在应用运行时强推覆盖安装后立即交互**，先 force-stop 再 launch。
- **save-state/快照**删了没关系（冷启动一次），`sdcard.img/userdata` 别删（有你的模型和 app)。

---

## 8. 代码地图（改哪里，看这里）

`app/src/main/java/com/example/testfull/`:

- `content/HomeStage.kt` — 总装配。状态（plan/模型/纹理/AI)、四个面板的挂点与位置、固定悬浮窗
  锚定（UI 打开/摆放开始时各吸附一次，之后不再跟随，防整面重绘卡顿）、房间重建流程、AI 编排
  `runAiArrange`、调试钩子。
- `content/FloorPlanDesigner.kt` — **平面图编辑器面板**（墙/门/窗绘制、属性 Inspector、环境切换、虚拟行走）。
- `content/FurniturePanels.kt` — 另外三个面板：FurnitureLibrary（选模型/缩放/清空）、PlacementHud（跟随
  视线的摆放 HUD)、AiArrange(prompt/预设/纹理槽）。PanelFrame 统一外壳。
- `content/ObjectPlacement.kt` — 摆放引擎 `PlacementController`：瞄准射线 + ghost 预览（真实尺寸、面向
  用户、重叠时滑开）、drop/AI 生成共用的 `spawnPlaced`（每物体独立 ShapeResource!)、**选择代际计数**
  （防快速连点产生幽灵实体）、`dropInFlight` 防并发加载。
- `content/AiArranger.kt` — prompt 构建、JSON 解析、物理校验（夹取/推开）、纹理解析、HTTP、模型目录
  （含 defaultScale 计算与 bounds 缓存读取）。
- `content/ModelLibrary.kt` — 模型扫描、sidecar 读取与"蒸馏"（递归剔除 null/空，保留决策字段）、
  intended-size 解析、defaultScale 计算、bounds 缓存读写、实体可视包围盒测量。
- `content/TextureLibrary.kt` — 纹理扫描/sidecar 解析/TextureCache。
- `content/GeneratedRoom.kt` — 由平面图生成房间（墙体 solids、门窗洞口、地板/天花/灯光、每面材质）。
- `content/FloorPlanModel.kt` — 平面图数据与几何（`demoFloorPlan()` 默认户型在这改！)、夹取工具。
- `platform/LaunchActivity.kt`, `platform/SpatialApplication.kt`, `Main.kt` — 启动壳。
- `AndroidManifest.xml` — `pico.spatial.stage.*` 元数据（style: 0 自动/1 Mixed/2 Progressive/3 Full, immersion)。

测试：`app/src/test/java/com/example/testfull/content/*Test.kt`。

---

## 9. SDK/环境的事实清单（都是踩过的坑，别再踩）

1. `MeshResource.load(path, FROM_STORAGE)` **不支持 GLB**(FORMAT_UNSUPPORTED)；量包围盒用
   `Entity.getVisualBounds(relativeTo = entity, recursive = true)`(**必须主线程**；且不含场景根节点
   自身变换——烘尺寸时要烘到顶点/子节点，别只改根）。
2. `Entity.loadSuspend` 大模型（>10MB）内存峰值 ~2×,**连续/并发加载会触发 LMK**；先释放旧 ghost 再加载。
3. 每个掉落物必须**独立 ShapeResource/材质**，共享句柄会被 SDK 提前关闭（"not shape resource id: 0")。
4. SDK 会随实体销毁关闭其材质 —— **不要把材质缓存了复用到别的实体**(ghost 材质必须每次新建）。
5. `ModelComponent.materials` getter 每次都回 native 拉取 —— 一次取值用到底，别在循环里反复读（ANR)。
6. 面板表面每次 Transform 变更都整面重绘 —— **任何持续跟头的面板移动都会卡**。当前方案：main-panel /
   ui-launcher / placement-hud 全是固定悬浮窗，只在 UI 打开（或摆放开始）时按当前 HMD 位姿吸附一次
   （`HomeStage.kt` update 块里的 `placePanel` / HUD snap)，之后钉死在世界坐标。要恢复跟随必须先解决
   重绘成本，别直接加回每 tick setPosition。
7. user 版镜像 logcat 看不到 `Log.d`，诊断日志用 `Log.w`。
8. `CollisionComponent` 无 per-shape 偏移，用 `ShapeResource.offsetByTranslation(center)`（中间体记得 close)。
9. glTF 根节点变换会被 SDK 折进实体 TransformComponent;`spawnPlaced` 显式 setScale 会覆盖它。

---

## 10. 常见任务食谱

- **加家具**:§4 两步处理 + sidecar + 推送 + seed 缓存。
- **改默认户型**:`FloorPlanModel.kt` 的 `demoFloorPlan()`；注意 `FloorPlanModelTest` 里有关联断言。
- **换 AI 模型/端点/key**:`local.properties` 的 `ai.api.*` + 重新构建安装。
- **换默认纹理**:AI Arrange 面板五个槽位循环选择 → Apply textures（会重建房间、清空家具）。
- **调面板位置/尺寸**:`HomeStage.kt` 初始定位（room-plan/furniture-library/ai-arrange 的坐标与 yaw)
  和 `FurniturePanels.kt` 的 `PanelFrame(width, height)`；悬浮窗的**锚定偏移**在 update 块的
  `placePanel("main-panel", 0.5f, 0f, -0.2f)` / `placePanel("ui-launcher", 0.55f, 0f, -0.78f)`
  和 placement-hud 的 snap 目标处改（前/右/上下三个分量，相对于吸附时的头部位姿）。
- **AI 改 prompt**:`AiArranger.kt` 的 `buildArrangementMessages`；改完跑 `AiArrangerTest`。
- **全新设备首跑顺序**:§1 环境 → §2 配置 → §3 构建安装 → `pico-cli emulator start` → §4.3 seed 缓存
  → app 里 Furniture → Scan → 开玩。

---

## 11. 环境修复档案（2026-10-20 基线验证，永久存档）

本机（Acer，JBR 21.0.8 在 `E:\Program Files\Android\Android Studio\jbr`）基线验证时发现的
环境问题与修复，供后续复现。**未改任何项目源码**；仅改了两个 gitignored/环境配置文件：

### 11.1 local.properties 修复（构建必做，否则 SpatialPackPlugin 报 toolsRoot 不存在）

```diff
- spatial.tools.dir=C\:\\Users\\Acer\\AppData\\Local\\PICO\\sdk   # 该路径不存在
+ spatial.tools.dir=D\:\\Dev\\PICO\\sdk                            # 含 0.13\ editor + emulator
```
PICO Spatial Tools 实装在 `D:\Dev\PICO\sdk`（下有 `0.13\`、`6.1\`、`licenses\`）。
构建用 JBR：`$env:JAVA_HOME="E:\Program Files\Android\Android Studio\jbr"`（`run.sh` 里写死的
`E:\7.25\jdk17` 在本机不存在，构建时改用环境变量传入，**未改 run.sh**）。

### 11.2 AVD config.ini 修复（`C:\Users\Acer\.pico\avd\PICO_0.13.avd\config.ini`）

原 `image.sysdir.*` 与本机 sdkRoot 布局不匹配，emulator 报 `PANIC: Broken AVD system path` /
`No initial system image`。备份为 `config.ini.bak-20261020`（pristine 原始）后，**仅改 image.sysdir 两行**：

```diff
- image.sysdir.0=system-images
- image.sysdir.1=0.13\emulator\system-images\system-images\
+ image.sysdir.0=system-images/system-images
+ image.sysdir.1=system-images/system-images
```
改成 sdkRoot 无关的通用相对路径，对 `D:\Dev\PICO\sdk\0.13\emulator` 与
`D:\Dev\PICO\sdk\6.1\emulator` 都解析到 `<sdkRoot>\system-images\system-images\`（kernel-ranchu/ramdisk 所在）。

### 11.3 模拟器启动命令行（三种组合，均卡在 GPU 渲染初始化）

环境变量基线：`ANDROID_AVD_HOME=C:\Users\Acer\.pico\avd`，`PICO_HOME=C:\Users\Acer\.pico`。
GPU = NVIDIA RTX 3050 Ti Laptop（10de:25a0）。三连试：

```powershell
# 组合 A：6.1 引擎（emulator 6.1.0.0）+ 6.1 镜像（含 system.img）+ 默认 GPU
$emu="D:\Dev\PICO\sdk\6.1\emulator\emulator.exe"
$env:ANDROID_HOME="D:\Dev\PICO\sdk\6.1\emulator"; $env:ANDROID_SDK_ROOT=$env:ANDROID_HOME
& $emu -avd PICO_0.13
# 结果：systemPath 找到、build.prop 读到、qemu/WHPX 起、GRPC 8554 起、skin 窗口建；
#       崩在 OpenGLES 初始化：cannot open vulkan lib ...\lib64\vulkan\vulkan-1.dll
#       （6.1 安装的 lib64 只有 gles_angle + qt，缺 vulkan 与 gles_swiftshader）→ 0xc0000005

# 组合 B：6.1 引擎 + 6.1 镜像 + -gpu swiftshader_indirect
& $emu -avd PICO_0.13 -gpu swiftshader_indirect
# 结果：emuglConfig_init: Invalid GPU mode 'swiftshader_indirect'... installation may be corrupt
#       → 同样 OpenGLES emulation failed to initialize → 0xc0000005（6.1 缺 swiftshader 库）

# 组合 C：0.13 引擎（emulator 0.13.0.0，lib64\gles_swiftshader 有 libEGL/libGLESv2/libGLES_CM）
#         + 6.1 sdkRoot 镜像（补 system.img）+ -gpu swiftshader_indirect
$emu="D:\Dev\PICO\sdk\0.13\emulator\emulator.exe"
$env:ANDROID_HOME="D:\Dev\PICO\sdk\6.1\emulator"; $env:ANDROID_SDK_ROOT=$env:ANDROID_HOME
& $emu -avd PICO_0.13 -gpu swiftshader_indirect
# 结果：systemPath 找到、build.prop 读到、进入 opengles.cpp:285 android_startOpenglesRenderer
#       打印 "GPU #1 / Model: NVIDIA RTX 3050 Ti" 后即段错误 0xc0000005（无明确错误文本）
```

### 11.4 结论与未走路线

- **构建** ✓：`gradlew :app:assembleDebug` BUILD SUCCESSFUL，APK `app\build\outputs\apk\debug\app-debug.apk` 200.67 MB。
- **模拟器** ✗：三种本地组合均在 GPU/渲染初始化崩。根因是本机两套 PICO 模拟器实装都**渲染库残缺**
  （6.1 缺 vulkan+swiftshader；0.13 引擎在 swiftshader_indirect 下段错误），非 config/镜像问题。
- **未走路线（待用户确认）**：`pico-cli emulator install`（PICO_HOME→`E:\pico-home`，E 盘 398GB）以
  重装/修复模拟器 bundle 补齐渲染库；会触发下载，非零下载。pico-cli 自身也从未 `setup`
  （PICO_HOME/`.pico-env.json` 缺失，但构建不依赖它，仅模拟器流程依赖）。
- **运行时/三面板** 未验证（模拟器未起）。
```

---

## 12. pico-cli 0.6.0 备胎线封存（2026-10-21，主线已过 P0/P2）

主线模拟器（Pico_Emulator_0_13，6.1 bundle via `pico-cli emulator start`）已通过 P0/P2 验收
（三面板渲染正常，详见 project_memory 2026-10-21 16:22 topics）。本 pico-cli 0.6.0 重装线降级
为备胎，封存以下只读检查结论。**未执行 install/start，未改任何配置或环境变量。**

### 12.1 pico-cli 0.6.0 doctor 关键字段

- 版本：`pico-cli/0.6.0 (public) win32-x64 node-v24.18.0`
- PICO_HOME：`E:\pico-home`（已 `setx` 持久化 + 当前会话同步）
- doctor 退出码 4（PARTIAL，1 prerequisite warning）
- **三个 C 盘路径**（storageLayout，违反 C 盘硬约束，触发停止条件）：
  - `avdPath` = `C:\Users\Acer\.pico\avd`（当前 192.36 MB，运行后会增长）
  - `cliDataPath` = `C:\Users\Acer\.pico\cli`（0.53 MB）
  - `legacyEmulatorHomePath` = `C:\Users\Acer\picoAvdConfig`（0.01 MB，待迁移）
  - 警告原文："Legacy emulator storage requires migration: `C:\Users\Acer\picoAvdConfig`. Run an explicit emulator setup, install, or start command to migrate it."
  - 对应 E 盘 legacy 路径（未生效）：`legacyAvdPath=E:\pico-home\avd`、`legacyCliDataPath=E:\pico-home\cli`
- **无需下载**：emulator bundle 已在 `E:\pico-home\6.1\emulator\emulator.exe`（6.1.0），`resources: []` 为空，无待下载组件清单/体积。
- **两个 AVD 均指向 6.1 bundle**：
  - `PICO_0.13`（displayName "PICO 0.13"，ini 在 `C:\Users\Acer\.pico\avd\PICO_0.13.ini`）
  - `Pico_Emulator_0_13`（displayName "PICO Emulator 0.13.0"，ini 在 `C:\Users\Acer\.pico\avd\Pico_Emulator_0_13.ini`）
  - 二者 `bundleRoot`/`emulatorPath`/`sdkRoot` 均为 `E:\pico-home\6.1\emulator`，version 6.1.0，apiLevel 36，x86_64
- **C 盘当前余量**：14.32 GB

### 12.2 E:\pico-home 6.1 bundle lib64 渲染库状态

`E:\pico-home\6.1\emulator\lib64\` 存在，渲染库目录情况：

| 目录 | 状态 | 说明 |
|---|---|---|
| `vulkan`（顶层） | **MISSING** | 无独立 vulkan 目录 |
| `gles_swiftshader` | **FOUND（6 项，完整）** | 软件渲染所需库齐备，见下表 |
| `gles_angle` | FOUND（6 项） | 与 gles_swiftshader 内容完全相同 |
| `gles_mesa` | MISSING | — |

`gles_swiftshader` 目录内容：

| 文件 | 大小 |
|---|---|
| libEGL.dll | 546 KB |
| libGLESv2.dll | 13.8 MB |
| vulkan-1.dll | 1.44 MB |
| vk_swiftshader.dll | 4.3 MB |
| vk_swiftshader_icd.json | 106 B |
| d3dcompiler_47.dll | 4.9 MB |

**与 §11.3 的关键差异（重要）**：§11.3 诊断的是 `D:\Dev\PICO\sdk\6.1\emulator`（"lib64 只有
gles_angle + qt，缺 vulkan 与 gles_swiftshader"）。本 `E:\pico-home\6.1\emulator` bundle 状态更好 ——
`gles_swiftshader` 目录存在且含 `vulkan-1.dll` + `vk_swiftshader.dll` + `libEGL`/`libGLESv2`，
swiftshader 软件渲染路径所需库齐备。顶层 `vulkan` 目录虽缺，但 `vulkan-1.dll` 已在 `gles_swiftshader`
内，`-gpu swiftshader_indirect` 模式有库可用。

### 12.3 备胎启用条件（仅当主线模拟器日后失效时再回来评估）

届时可评估：
1. 放行 C 盘写入（14.32 GB 余量下 AVD 迁移体积可控，当前 AVD 数据仅 192 MB）；
2. 或排查 pico-cli 是否支持把 `avdPath`/`cliDataPath` 重定向到 `E:\pico-home\avd`（需查 pico-cli 配置/环境变量）；
3. 本 bundle 的 gles_swiftshader 库完整 —— 与 §11.3 D:\Dev bundle 不同，swiftshader_indirect 模式有库可用，值得重试。
