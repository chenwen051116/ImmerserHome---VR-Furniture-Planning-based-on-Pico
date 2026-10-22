package com.example.testfull.content

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.TextField
import kotlinx.coroutines.launch

// Local color literals mirroring private tokens in FurniturePanels.kt. Per the P5 visibility
// contract only PanelFrame/AiToggleChip/AiActionButton/AiHint were promoted to internal, so
// these two are inlined here to avoid widening the contract further.
private val SettingsCardBg = Color(0xCCFFF6E6) // == AiCardBg
private val SettingsDisabled = Color(0x337C7C7C) // == AiAccentDisabled
private val SettingsCardTitle = Color(0xFF3C2015) // dark brown card title

internal data class SettingsProviderRow(
    val id: String,
    val displayName: String,
    val isLocal: Boolean,
    val keyConfigured: Boolean,
    val keyPrefill: String,
    val models: List<String>,
    val selectedModel: String,
)

@Composable
internal fun SettingsPanel(
    rows: List<SettingsProviderRow>,
    versionName: String,
    onSaveKey: (String, String) -> Unit,
    onClearKey: (String) -> Unit,
    onSelectModel: (String, String) -> Unit,
    onBack: () -> Unit,
) {
    var editingId by remember { mutableStateOf(rows.firstOrNull()?.id ?: "") }
    val row = rows.firstOrNull { it.id == editingId }

    PanelFrame(width = 420.dp, height = 700.dp) {
        // Top row: title + back button (right). AiActionButton always fills its parent width,
        // so wrap it in a fixed-width Box to keep it on the right of the title row.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "设置",
                style = PicoTheme.typography.displaySmall,
                fontSize = 21.sp,
                color = Color.White,
            )
            Box(Modifier.width(100.dp)) {
                AiActionButton(text = "返回", enabled = true, onClick = onBack)
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = "AI 模型管理",
            style = PicoTheme.typography.titleMedium,
            fontSize = 12.sp,
            color = AiHint,
        )
        Spacer(Modifier.height(4.dp))
        // Provider chips: switching here only changes which detail card is shown; it does not
        // change the AI panel's active provider (that is driven from the Arrange panel).
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            rows.chunked(3).forEach { rowProviders ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    rowProviders.forEach { p ->
                        AiToggleChip(
                            text = p.displayName,
                            active = editingId == p.id,
                            enabled = true,
                            onClick = { editingId = p.id },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    repeat(3 - rowProviders.size) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        if (row != null) {
            SettingsDetailCard(
                row = row,
                onSaveKey = onSaveKey,
                onClearKey = onClearKey,
                onSelectModel = onSelectModel,
            )
        }
        Spacer(Modifier.height(10.dp))
        Text(
            text = "关于",
            style = PicoTheme.typography.titleMedium,
            fontSize = 12.sp,
            color = AiHint,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = "版本 $versionName",
            style = PicoTheme.typography.titleMedium,
            fontSize = 11.sp,
            color = AiHint,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = "PICO 空间家居设计工具",
            style = PicoTheme.typography.titleMedium,
            fontSize = 11.sp,
            color = AiHint,
        )
    }
}

@Composable
private fun SettingsDetailCard(
    row: SettingsProviderRow,
    onSaveKey: (String, String) -> Unit,
    onClearKey: (String) -> Unit,
    onSelectModel: (String, String) -> Unit,
) {
    val keyStatusText = when {
        row.keyConfigured && row.isLocal && row.keyPrefill.isEmpty() -> "已内置"
        row.keyConfigured -> "已配置"
        else -> "未配置"
    }
    val keyStatusColor = if (keyStatusText == "未配置") SettingsDisabled else AiHint

    var keyDraft by remember(row.id, row.keyPrefill) { mutableStateOf(row.keyPrefill) }
    var testing by remember(row.id) { mutableStateOf(false) }
    var testResult by remember(row.id) { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(SettingsCardBg)
                .padding(12.dp),
    ) {
        Column {
            // Provider name + key status.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = row.displayName,
                    style = PicoTheme.typography.titleMedium,
                    fontSize = 14.sp,
                    color = SettingsCardTitle,
                )
                Text(
                    text = keyStatusText,
                    style = PicoTheme.typography.titleMedium,
                    fontSize = 11.sp,
                    color = keyStatusColor,
                )
            }
            Spacer(Modifier.height(8.dp))
            // API key input.
            TextField(
                value = keyDraft,
                onValueChange = { keyDraft = it },
                placeholder = {
                    Text(
                        if (row.isLocal) "留空则使用内置密钥" else "输入 API Key",
                        fontSize = 13.sp,
                    )
                },
                singleLine = true,
                enabled = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            // Save / clear button row. AiActionButton fills its parent width, so wrap each in a
            // weighted Box to share the row evenly.
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) {
                    AiActionButton(
                        text = "保存",
                        enabled = true,
                        onClick = { onSaveKey(row.id, keyDraft) },
                    )
                }
                Box(Modifier.weight(1f)) {
                    AiActionButton(
                        text = "清除",
                        enabled = true,
                        onClick = { onClearKey(row.id) },
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            // Connection test.
            AiActionButton(
                text = if (testing) "测试中…" else "测试连接",
                enabled = !testing,
                onClick = {
                    testing = true
                    scope.launch {
                        testResult = AiProviderRegistry.testAiEndpoint(context, row.id)
                        testing = false
                    }
                },
            )
            if (testResult != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = testResult!!,
                    style = PicoTheme.typography.titleMedium,
                    fontSize = 11.sp,
                    color = if (testResult!!.startsWith("失败")) SettingsDisabled else AiHint,
                )
            }
            Spacer(Modifier.height(8.dp))
            // Default model selector.
            Text(
                text = "默认模型",
                style = PicoTheme.typography.titleMedium,
                fontSize = 12.sp,
                color = AiHint,
            )
            Spacer(Modifier.height(4.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                row.models.chunked(2).forEach { rowModels ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        rowModels.forEach { id ->
                            AiToggleChip(
                                text = id,
                                active = row.selectedModel == id,
                                enabled = true,
                                onClick = { onSelectModel(row.id, id) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        repeat(2 - rowModels.size) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
            // Doubao custom model: only shown for the doubao provider.
            if (row.id == "doubao") {
                Spacer(Modifier.height(8.dp))
                val customPrefill =
                    if (row.selectedModel !in row.models) row.selectedModel else ""
                var customDraft by remember(row.id, customPrefill) { mutableStateOf(customPrefill) }
                Text(
                    text = "自定义模型名（可选）",
                    style = PicoTheme.typography.titleMedium,
                    fontSize = 12.sp,
                    color = AiHint,
                )
                Spacer(Modifier.height(4.dp))
                TextField(
                    value = customDraft,
                    onValueChange = { customDraft = it },
                    placeholder = { Text("如 ep-2024xxxx-xxxxx", fontSize = 13.sp) },
                    singleLine = true,
                    enabled = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "留空则使用默认模型",
                    style = PicoTheme.typography.titleMedium,
                    fontSize = 11.sp,
                    color = AiHint,
                )
                Spacer(Modifier.height(6.dp))
                AiActionButton(
                    text = "保存自定义",
                    enabled = true,
                    onClick = {
                        val trimmed = customDraft.trim()
                        if (trimmed.isNotEmpty()) onSelectModel(row.id, trimmed)
                    },
                )
            }
        }
    }
}
