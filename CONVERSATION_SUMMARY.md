# VR 房间规划器 — 对话工作总结

## 概述
本次对话围绕 PICO VR 房间规划应用的 AI 家具摆放功能进行了多项改进，涵盖多房间检测、AI 提示词优化、模型选择器、代理超时修复等。

---

## 1. 多房间 AI 摆放改进

### 问题
当房间被分隔成两个小房间时，AI 无法识别分隔，按整个区域的中心点摆放家具，导致家具放在了错误的位置。

### 解决方案
- **`detectRooms()` 洪水填充算法** — 在 `FloorPlanModel.kt` 中新增房间分割函数，使用网格洪水填充识别独立房间区域
- **虚拟通道段** — 通过 `computePassageSegments()` 连接悬空墙端点，识别开放式通道（如 2.4m 宽的过道）
- **丰富的 AI 上下文** — 在 AI 提示词中加入 `rooms` 数组（每个房间的边界、质心、面积、关联墙 ID）
- **房间感知夹紧** — 修改 `clampToFootprint` 使用最近房间的质心而非全局质心，避免家具被拉过隔墙

---

## 2. 通道区域家具阻挡

### 问题
即使实现了多房间检测，AI 仍将家具放在两个房间之间的开放通道中。

### 原因
`clampToFootprint` 的约束检查只验证"是否在足迹内"和"是否离墙够远"。通道区域同时满足两个条件（在外墙多边形内、离真实墙远），因此夹紧逻辑直接返回原坐标。

### 修复
- 提取 `computePassageSegments()` 为独立函数，供 `detectRooms` 和夹紧逻辑共享
- 新增 `isNearPassage()` 检查 — 点在通道段 `margin` 范围内则视为约束违规
- 修改多房间 `clampToFootprint` 的约束函数：`footprintConstraintOk(walls, p, margin) && !isNearPassage(passages, p, margin)`

---

## 3. 默认房间简化

### 问题
多房间逻辑复杂，通道阻挡仍有边界情况。

### 修复
将 `demoFloorPlan()` 从双房间（客厅+卧室+分隔墙+2.4m 通道）简化为**单间开放式工作室**（12m × 6m 矩形，无内墙）。多房间检测代码保留，供用户自绘分隔墙时使用。

---

## 4. AI 提示词优化

### 4.1 完整性提示
AI 摆放家具过少（仅 2-3 件）。在系统提示词中新增 **"COMPLETENESS — be generous, not timid"** 段落：
- 明确目标数量：客厅 8-14 件，卧室 5-8 件，餐厅 4-6 件
- 鼓励使用同模型多件（"4 chairs" = 4 条目）
- 鼓励添加点缀件（地毯、灯具、植物、边桌）
- 硬性下限："NEVER return fewer than 5 placements"

### 4.2 风水提示词蒸馏
高级思考模式加载的 1335 行 JSON 配置自带冲突的 `output_schema`，导致 AI 返回分析对象而非摆放 JSON。

新增 `distillFengshuiPrompt()` 函数：
- 解析 JSON，提取 5 个核心概念 + 15 条摆放规则 + 优先级顺序
- 输出 ~40 行简洁提示，明确要求"仍输出 {placements, notes, textures}"
- 失败时回退到硬编码摘要

### 4.3 提示词精简
为减少 524 超时，精简系统提示词各段落（空间词汇、房间语义、多房间、家具数据、风格请求），减少约 30-40% token。

---

## 5. 模型选择器

### 功能
在 AI Arrange 面板新增模型选择芯片行，支持运行时切换 8 个顶级模型：

| 芯片标签 | 模型 ID |
|----------|---------|
| 5.6-sol | gpt-5.6-sol |
| 5.4 | gpt-5.4 |
| 5.5 | gpt-5.5 |
| 5.6-terra | gpt-5.6-terra |
| 5.6-luna | gpt-5.6-luna |
| 5.2 | gpt-5.2 |
| 5.4-nano | gpt-5.4-nano |
| 5.3-codex | gpt-5.3-codex-spark |

- 默认选中 `local.properties` 中配置的模型
- 状态栏显示当前模型：`Asking AI (gpt-5.4-pro)…`
- 模型列表可通过 `ai.api.models` 在 `local.properties` 中配置

---

## 6. 预设提示词扩展

在 AI Arrange 面板新增 3 个预设提示词，与原有 3 个组成 2 行 × 3 列布局：

| 芯片 | 提示词 | 用途 |
|------|--------|------|
| Cozy | Cozy living room for movie night | 温馨客厅（原有） |
| Dining | Dining setup for two | 餐饮区（原有） |
| **Lounge** | Modern lounge with sofa, coffee table, accent chairs and rug | 现代社交休息区（新增） |
| Bedroom | Study bedroom with a bed, a cabinet and a desk | 卧室（原有） |
| **Office** | Home office with desk, chair, bookshelf and storage cabinet | 家庭办公（新增） |
| **Studio** | Studio apartment with sleeping area, work desk, and lounge corner | 多功能区工作室（新增） |

面板高度从 580dp 增至 620dp 以容纳第二行芯片。

---

## 7. HTTP 超时与 502 错误

### 524 修复
- 代理 (`ai-proxy.js`) 超时从默认提升至 330 秒（5.5 分钟）
- 精简系统提示词减少 token，降低生成时间

### 502 排查
- 测试中继站所有顶级模型，确认均可用
- 502 原因：中继站 Cloudflare 边缘超时（~100s）或上游连接中断
- 建议：5.4-pro 超时时切换到 5.4 或 5.5（响应 1-2 秒）

---

## 修改的文件清单

| 文件 | 改动内容 |
|------|---------|
| `FloorPlanModel.kt` | `detectRooms()`, `computePassageSegments()`, `isNearPassage()`, 多房间 `clampToFootprint`, `demoFloorPlan()` 简化 |
| `AiArranger.kt` | 多房间提示词、COMPLETENESS 段落、`distillFengshuiPrompt()`、`aiModel` 参数传递、提示词精简 |
| `FurniturePanels.kt` | 模型选择器芯片、6 个预设提示词、面板高度调整 |
| `HomeStage.kt` | `aiModel` 状态、`detectRooms` 调用、风水蒸馏调用、多房间夹紧调用 |
| `ai-proxy.js` | 上游超时提升至 330 秒 |
