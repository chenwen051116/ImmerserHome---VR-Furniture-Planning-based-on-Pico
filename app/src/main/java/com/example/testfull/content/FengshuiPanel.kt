package com.example.testfull.content

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.testfull.fengshui.FengshuiController
import com.example.testfull.fengshui.Violation
import com.pico.spatial.ui.design.Badge
import com.pico.spatial.ui.design.BadgeDefaults
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.ToggleableChip
import com.pico.spatial.ui.design.windows.LocalSnackbarHostState
import com.pico.spatial.ui.design.windows.SnackbarHost
import com.pico.spatial.ui.design.windows.SpatialPopup
import kotlinx.coroutines.launch

/**
 * FengshuiPanel — 独立玻璃拟态悬浮卡片面板。
 *
 * 设计约束（与 spatial-ui-design-style skill 对齐）：
 * - 根布局包 [PicoTheme]；组件只用 `com.pico.spatial.ui.design.*`，禁 Material。
 * - 优先用官方 [SpatialPopup]（轻量空间弹窗）实现悬浮；[SpatialPopup] 自带 Material.Thick
 *   玻璃壳，内部卡片再用 [PicoTheme.colorScheme.fillPrimary] 区分容器层次。
 * - 卡片底色用 [PicoTheme.colorScheme.fillPrimary]（fill 系只用于内部卡片容器，禁止铺窗口根，
 *   会盖掉系统玻璃材质 Vibrant）。
 * - 所有 Text 显式 `color = PicoTheme.colorScheme.labelPrimary`（PicoTheme 不提供 LocalContentColor）。
 * - severity 用官方 [Badge] 标注，颜色取语义色（high=error / medium=alert / low=passable），
 *   不硬编码十六进制。
 *
 * 数据源：[FengshuiController.recheck] 返回 [List]<[Violation]>。本面板不修改场景实体，
 * 仅渲染违规与触发重新判定（判定本身已在 Controller 内闭合 try-catch）。
 *
 * 宿主方式：调用 [FengshuiPanel]（含 [SpatialPopup] 悬浮壳），或直接宿主 [FengshuiPanelContent]
 * 嵌入任意窗口。未改 FurniturePanels.kt 与现有面板切换逻辑。
 *
 * @param visible 是否显示弹窗。
 * @param onDismiss 弹窗关闭回调（用户点外部时触发）。
 */
@Composable
fun FengshuiPanel(
    visible: Boolean,
    onDismiss: () -> Unit,
) {
    if (!visible) return
    // 优先用官方 SpatialPopup 实现悬浮。onDismissRequest 可空；popupPositionProvider 有默认值，
    // content 为 BoxScope 尾随 lambda。SpatialPopup 自带 Material.Thick 玻璃壳。
    SpatialPopup(onDismissRequest = onDismiss) {
        PicoTheme {
            // SnackbarHost 只收 content，内部经 LocalSnackbarHostState 暴露状态；
            // 复检通过时在窗口底部弹 snack（Stage 上下文会静默失败，WindowContainer/Popup 内生效）。
            SnackbarHost {
                FengshuiPanelContent()
            }
        }
    }
}

/**
 * 风水违规卡片本体。PicoTheme 包裹下使用；内部卡片容器用 [PicoTheme.colorScheme.fillPrimary]，
 * Text 一律显式 [PicoTheme.colorScheme.labelPrimary]。
 */
@Composable
fun FengshuiPanelContent() {
    // ---- 状态 ----
    // 当前显示的违规（已剔除被忽略的规则）。
    var violations by remember { mutableStateOf<List<Violation>>(emptyList()) }
    // 被用户「忽略本条」关闭的规则 id 集合；关闭后从列表消失并触发重新判定。
    var ignoredRules by remember { mutableStateOf<Set<String>>(emptySet()) }
    // 当前点开查看全文的规则 id（null=全部折叠）。
    var expandedRuleId by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    // LocalSnackbarHostState 由 PicoTheme 默认提供；在 SnackbarHost content 内必定可用。
    val snackbarState = LocalSnackbarHostState.current
    // colorScheme 各角色是 @Composable getter，须在 Composable 作用域提前读取，
    // 不能放进非 Composable 的 doRecheck() 里。
    val passColor = PicoTheme.colorScheme.passable

    // ---- 判定逻辑 ----
    /** 重新判定：过滤掉已忽略的规则；若结果为空则弹绿色「复检通过」。 */
    fun doRecheck() {
        val raw = FengshuiController.recheck()
        violations = raw.filter { it.ruleId !in ignoredRules }
        if (violations.isEmpty()) {
            // passable 语义色为绿色系，作为 snack 背景实现「绿色复检通过」。
            scope.launch {
                snackbarState.show(
                    message = "复检通过",
                    backgroundColor = passColor,
                )
            }
        }
    }

    // 面板出现时立即判定一次。
    LaunchedEffect(Unit) { doRecheck() }

    // ---- 卡片容器（fillPrimary 仅用于内部卡片，不铺窗口根） ----
    Column(
        modifier =
            Modifier
                .width(420.dp)
                .height(540.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(PicoTheme.colorScheme.fillPrimary)
                .border(1.dp, PicoTheme.colorScheme.dividerLine, RoundedCornerShape(20.dp))
                .padding(20.dp)
                .verticalScroll(rememberScrollState()),
    ) {
        // ---- 标题 ----
        Text(
            text = "风水诊断",
            style = PicoTheme.typography.displaySmall,
            fontSize = 21.sp,
            color = PicoTheme.colorScheme.labelPrimary,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "判定结果与改进建议；点条目查看详情，或忽略单条规则后重新判定。",
            style = PicoTheme.typography.titleMedium,
            fontSize = 13.sp,
            color = PicoTheme.colorScheme.labelSecondary,
        )
        Spacer(Modifier.height(12.dp))

        // ---- 顶部「重新判定」按钮 ----
        Button(
            onClick = { doRecheck() },
            size = ButtonDefaults.Small,
            colors =
                ButtonDefaults.buttonColors(
                    containerColor = PicoTheme.colorScheme.interaction,
                    contentColor = PicoTheme.colorScheme.labelPrimaryLight,
                ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("重新判定")
        }
        Spacer(Modifier.height(12.dp))

        // ---- 违规列表 ----
        if (violations.isEmpty()) {
            if (FengshuiController.liveFurnitureCount() == 0) {
                // 活场景里没有家具：给引导文案，而不是误报「复检通过」。
                Text(
                    text = "房间里还没有家具，先布置几件再来诊断",
                    style = PicoTheme.typography.titleMedium,
                    fontSize = 14.sp,
                    color = PicoTheme.colorScheme.labelSecondary,
                )
            } else {
                Text(
                    text = "无违规，复检通过。",
                    style = PicoTheme.typography.titleMedium,
                    fontSize = 14.sp,
                    color = PicoTheme.colorScheme.passable,
                )
            }
        } else {
            Text(
                text = "${violations.size} 条违规",
                style = PicoTheme.typography.labelMedium,
                fontSize = 12.sp,
                color = PicoTheme.colorScheme.labelTertiary,
            )
            Spacer(Modifier.height(8.dp))
            violations.forEach { v ->
                ViolationRow(
                    violation = v,
                    expanded = expandedRuleId == v.ruleId,
                    onToggleExpand = {
                        expandedRuleId = if (expandedRuleId == v.ruleId) null else v.ruleId
                    },
                    onIgnore = {
                        // 关闭「忽略本条」→ 该规则加入忽略集 → 从列表消失 → 触发重新判定。
                        ignoredRules = ignoredRules + v.ruleId
                        doRecheck()
                    },
                )
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

/**
 * 单条违规行：规则名 + 一句话建议 + severity [Badge] + 点开显示全文与 evidence +
 * 「忽略本条」[ToggleableChip]（关闭后从列表消失并触发重新判定）。
 */
@Composable
private fun ViolationRow(
    violation: Violation,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onIgnore: () -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(PicoTheme.colorScheme.fillSecondary)
                .border(1.dp, PicoTheme.colorScheme.dividerLine, RoundedCornerShape(12.dp))
                .clickable(onClick = onToggleExpand)
                .padding(12.dp),
    ) {
        // 第一行：severity Badge + 规则名
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SeverityBadge(severity = violation.severity)
            Text(
                text = violation.name,
                style = PicoTheme.typography.titleMedium,
                fontSize = 15.sp,
                color = PicoTheme.colorScheme.labelPrimary,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(4.dp))
        // 一句话建议
        Text(
            text = violation.suggestion,
            style = PicoTheme.typography.bodyMedium,
            fontSize = 13.sp,
            color = PicoTheme.colorScheme.labelSecondary,
        )

        // 点开：violation_text 全文 + evidence 数值
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(),
            exit = shrinkVertically(),
        ) {
            Column(modifier = Modifier.padding(top = 8.dp)) {
                if (violation.violationText.isNotBlank()) {
                    Text(
                        text = violation.violationText,
                        style = PicoTheme.typography.bodySmall,
                        fontSize = 12.sp,
                        color = PicoTheme.colorScheme.labelPrimary,
                    )
                    Spacer(Modifier.height(6.dp))
                }
                if (violation.evidence.isNotEmpty()) {
                    Text(
                        text = "证据：",
                        style = PicoTheme.typography.labelMedium,
                        fontSize = 11.sp,
                        color = PicoTheme.colorScheme.labelTertiary,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = violation.evidence.entries.joinToString("\n") { "  ${it.key} = ${it.value}" },
                        style = PicoTheme.typography.bodySmall,
                        fontSize = 12.sp,
                        color = PicoTheme.colorScheme.labelSecondary,
                    )
                    if (violation.objects.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "涉及对象: ${violation.objects.joinToString(", ")}",
                            style = PicoTheme.typography.labelMedium,
                            fontSize = 11.sp,
                            color = PicoTheme.colorScheme.labelTertiary,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        // 「忽略本条」开关：官方 ToggleableChip。label 为首个参数（非尾随），需显式传；
        // isToggleOn 表示当前是否已忽略；显示中的违规均未忽略故为 false，点击 onIgnore 后
        // 规则从列表消失并触发重新判定。
        ToggleableChip(
            label = {
                Text(
                    text = "忽略本条",
                    style = PicoTheme.typography.labelMedium,
                    fontSize = 12.sp,
                )
            },
            isToggleOn = false,
            onClick = onIgnore,
        )
    }
}

/**
 * severity [Badge]：颜色取 [PicoTheme.colorScheme] 语义色，不硬编码十六进制。
 * - high → [PicoTheme.colorScheme.error]
 * - medium → [PicoTheme.colorScheme.alert]
 * - low → [PicoTheme.colorScheme.passable]
 * 未知 severity 回退到 [PicoTheme.colorScheme.interaction]。
 *
 * Badge 签名：badgeColor: BadgeColors（非 containerColor/contentColor），用
 * [BadgeDefaults.badgeColors] 构造；content 为 RowScope 尾随 lambda，文本颜色由
 * BadgeColors.contentColor 提供（默认 labelPrimaryLight）。
 */
@Composable
private fun SeverityBadge(severity: String) {
    val (backgroundColor, label) =
        when (severity.lowercase()) {
            "high" -> PicoTheme.colorScheme.error to "高"
            "medium" -> PicoTheme.colorScheme.alert to "中"
            "low" -> PicoTheme.colorScheme.passable to "低"
            else -> PicoTheme.colorScheme.interaction to severity
        }
    Badge(
        badgeColor =
            BadgeDefaults.badgeColors(
                backgroundColor = backgroundColor,
                contentColor = PicoTheme.colorScheme.labelPrimaryLight,
            ),
    ) {
        Text(
            text = label,
            style = PicoTheme.typography.labelSmall,
            fontSize = 10.sp,
        )
    }
}
