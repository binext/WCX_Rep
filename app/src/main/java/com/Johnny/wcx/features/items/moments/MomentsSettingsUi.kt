package com.Johnny.wcx.features.items.moments

import android.app.TimePickerDialog
import androidx.activity.ComponentActivity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.Johnny.wcx.ui.content.AlertDialogContent
import com.Johnny.wcx.ui.content.AppearanceSettingsSwitch
import com.Johnny.wcx.ui.content.Button
import com.Johnny.wcx.ui.content.TextButton
import com.Johnny.wcx.ui.style.WxPalette
import com.Johnny.wcx.ui.utils.showComposeDialog
import com.composables.icons.materialsymbols.MaterialSymbols
import com.composables.icons.materialsymbols.outlined.Chevron_right
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** 朋友圈专项使用的轻量设置组件，不改变其他功能样式。 */
@Composable
internal fun MomentsSettingsColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
}

@Composable
internal fun MomentsSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Text(title, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 3.dp, top = 3.dp))
        HorizontalDivider(color = WxPalette.textPrimary().copy(alpha = .10f))
        content()
    }
}

@Composable
internal fun MomentsEntry(title: String, value: String, description: String? = null, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClick = onClick)
        .heightIn(min = 48.dp).padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            if (description != null) Text(description, style = MaterialTheme.typography.bodySmall, color = WxPalette.textPrimary().copy(alpha = .64f))
        }
        Text(value, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 116.dp),
            style = MaterialTheme.typography.bodySmall, color = WxPalette.textPrimary().copy(alpha = .65f))
        Icon(MaterialSymbols.Outlined.Chevron_right, null, Modifier.size(18.dp), tint = WxPalette.textPrimary().copy(alpha = .55f))
    }
}

@Composable
internal fun MomentsSwitch(title: String, checked: Boolean, enabled: Boolean = true, description: String? = null, change: (Boolean) -> Unit) =
    AppearanceSettingsSwitch(title, checked, description, enabled, change)

@Composable
internal fun MomentsTypes(selected: Set<String>, change: (Set<String>) -> Unit) {
    val options = MomentsInteractionRules.typeOptions
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(if (selected.isEmpty()) "朋友圈类型 · 不限" else "朋友圈类型 · 已选 ${selected.size} 种", Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium)
        TextButton({ change(if (selected.containsAll(options.map { it.name })) emptySet() else options.map { it.name }.toSet()) }) {
            Text(if (selected.containsAll(options.map { it.name })) "清空" else "全选")
        }
    }
    options.chunked(3).forEach { row ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            row.forEach { kind ->
                MomentsChoice(kind.label, kind.name in selected, Modifier.weight(1f)) {
                    change(if (kind.name in selected) selected - kind.name else selected + kind.name)
                }
            }
            repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
        }
        Spacer(Modifier.height(5.dp))
    }
}

@Composable
internal fun MomentsChoice(label: String, selected: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true, click: () -> Unit) {
    val color = MaterialTheme.colorScheme.primary
    Surface(modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(22.dp)).clickable(enabled = enabled, onClick = click),
        shape = RoundedCornerShape(22.dp), color = if (selected) color.copy(alpha = .12f) else WxPalette.cardBackground(),
        border = BorderStroke(1.dp, if (selected) color.copy(alpha = .70f) else WxPalette.textPrimary().copy(alpha = .13f))) {
        Box(Modifier.padding(horizontal = 5.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
            Text((if (selected) "✓ " else "") + label, style = MaterialTheme.typography.labelMedium,
                color = if (selected) color else WxPalette.textPrimary(), maxLines = 2)
        }
    }
}

@Composable
internal fun MomentsTimeEntry(context: ComponentActivity, start: String, end: String, change: (String, String) -> Unit) =
    MomentsEntry("生效时段", if (start.isBlank() && end.isBlank()) "全天" else "$start – $end") {
        showComposeDialog(context) {
            var a by remember { mutableStateOf(start.ifBlank { "08:00" }) }
            var b by remember { mutableStateOf(end.ifBlank { "22:00" }) }
            var all by remember { mutableStateOf(start.isBlank() && end.isBlank()) }
            fun pick(s: String, set: (String) -> Unit) {
                val clock = runCatching { LocalTime.parse(s) }.getOrDefault(LocalTime.NOON)
                TimePickerDialog(context, { _, h, m -> set(LocalTime.of(h, m).format(DateTimeFormatter.ofPattern("HH:mm"))) },
                    clock.hour, clock.minute, true).show()
            }
            AlertDialogContent(title = { Text("生效时段") }, text = {
                Column {
                    MomentsSwitch("全天生效", all) { all = it }
                    if (!all) {
                        MomentsEntry("开始时间", a) { pick(a) { a = it } }
                        MomentsEntry("结束时间", b) { pick(b) { b = it } }
                        Text("结束早于开始时跨午夜；相同时全天。", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }, dismissButton = { TextButton(onDismiss) { Text("取消") } }, confirmButton = {
                Button({ change(if (all) "" else a, if (all) "" else b); onDismiss() }) { Text("确定") }
            })
        }
    }

@Composable
internal fun MomentsNumberEntry(context: ComponentActivity, title: String, value: String, unit: String,
    max: Long, presets: List<Long>, change: (String) -> Unit) {
    val display = value.toLongOrNull()?.takeIf { it > 0 }?.let { "$it $unit" } ?: "不限"
    MomentsEntry(title, display) {
        showComposeDialog(context) {
            var input by remember { mutableStateOf(value.ifBlank { "0" }) }
            val n = input.toLongOrNull()
            AlertDialogContent(title = { Text(title) }, text = {
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    presets.chunked(3).forEach { group ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            group.forEach { p ->
                                MomentsChoice(if (p == 0L) "不限" else "$p $unit", n == p, Modifier.weight(1f)) { input = p.toString() }
                            }
                            repeat(3 - group.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                    OutlinedTextField(input, { input = it.filter(Char::isDigit).take(9) }, label = { Text("自定义（$unit）") },
                        singleLine = true, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        isError = n == null || n !in 0..max)
                    Text("0 表示不限，最大 $max $unit。", style = MaterialTheme.typography.bodySmall)
                }
            }, dismissButton = { TextButton(onDismiss) { Text("取消") } }, confirmButton = {
                Button({ if (n != null && n in 0..max) { change(n.toString()); onDismiss() } }, enabled = n != null && n in 0..max) { Text("确定") }
            })
        }
    }
}

@Composable
internal fun MomentsFrequency(context: ComponentActivity, start: String, end: String, changeTime: (String, String) -> Unit,
    age: String, changeAge: (String) -> Unit, limit: String, changeLimit: (String) -> Unit,
    delay: String, changeDelay: (String) -> Unit, milliseconds: Boolean) {
    MomentsSection("时间与频率") {
        MomentsTimeEntry(context, start, end, changeTime)
        MomentsNumberEntry(context, "朋友圈有效期", age, "小时", 99999, listOf(0, 1, 6, 12, 24, 48), changeAge)
        MomentsNumberEntry(context, "单人每日上限", limit, "次", 99999, listOf(0, 1, 3, 5, 10), changeLimit)
        MomentsNumberEntry(context, if (milliseconds) "点赞操作间隔" else "评论间隔", delay,
            if (milliseconds) "毫秒" else "秒", if (milliseconds) 300000 else 300,
            listOf(0L, 3L, 5L, 10L, 30L).map { if (milliseconds) it * 1000 else it }, changeDelay)
    }
}

@Composable
internal fun MomentsKeywordEntry(context: ComponentActivity, title: String, value: String, change: (String) -> Unit) {
    val count = value.split(Regex("[\\r\\n,，;；]+")).count { it.isNotBlank() }
    MomentsEntry(title, if (count == 0) "未设置" else "$count 个关键词") {
        showComposeDialog(context) {
            var input by remember { mutableStateOf(value) }
            AlertDialogContent(title = { Text(title) }, text = {
                OutlinedTextField(input, { input = it }, modifier = Modifier.fillMaxWidth(), label = { Text("逗号或换行分隔") }, minLines = 3)
            }, dismissButton = { TextButton(onDismiss) { Text("取消") } }, confirmButton = {
                Button({ change(input); onDismiss() }) { Text("确定") }
            })
        }
    }
}
internal fun confirmMomentsClear(context: ComponentActivity, title: String, clear: () -> Unit) {
    showComposeDialog(context) {
        AlertDialogContent(title = { Text("清空$title") }, text = { Text("确定清空全部记录？此操作不可恢复，但不会清除防重复记录、统计次数或启用水位。") },
            dismissButton = { TextButton(onDismiss) { Text("取消") } }, confirmButton = {
                Button({ clear(); onDismiss() }) { Text("确认清空") }
            })
    }
}
