package com.example.multitimealarm.ui.timer

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.example.multitimealarm.ui.TaskListItem
import com.example.multitimealarm.ui.components.PickerCell
import com.example.multitimealarm.ui.edit.NumberPickerColumn
import com.example.multitimealarm.ui.theme.TABULAR_FIGURES
import kotlinx.coroutines.delay
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

private val DATE_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy年M月d日 HH:mm")

/**
 * 计时 Tab：上方的时/分/秒倒计时 + 下方通过「创建」菜单添加的倒计时任务。
 *
 * 倒计时由 ViewModel 计时并交给系统闹钟到点响铃，这里只负责显示与操作。
 */
@Composable
fun TimerPage(
    countdownTasks: List<TaskListItem>,
    running: Boolean,
    remainingMillis: Long?,
    onStart: (Long) -> Unit,
    onStop: () -> Unit,
    onReset: () -> Unit,
    onTimeChanged: () -> Unit,
    onDeleteTask: (Long) -> Unit,
    onEditTask: (TaskListItem) -> Unit,
    onCreate: () -> Unit,
    onScrollingChanged: (Boolean) -> Unit,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(listState.isScrollInProgress) {
        onScrollingChanged(listState.isScrollInProgress)
    }

    // 第一行调节器：时 / 分 / 秒
    var hours by rememberSaveable { mutableIntStateOf(0) }
    var minutes by rememberSaveable { mutableIntStateOf(5) }
    var seconds by rememberSaveable { mutableIntStateOf(0) }
    val configuredMillis = ((hours * 60L + minutes) * 60L + seconds) * 1000L
    // 未开始时圆形框跟随调节器，计时中显示剩余时间
    val displayMillis = remainingMillis ?: configuredMillis

    // 每 30 秒刷新一次"剩余天数 / 已过期"，页面长时间停留也能跨天更新
    var refreshTick by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000L)
            refreshTick = System.currentTimeMillis()
        }
    }

    // 未到期的按目标时间升序排在前面，已过期的沉底
    val sortedTasks = remember(countdownTasks, refreshTick) {
        val now = refreshTick
        countdownTasks.sortedWith(
            compareBy(
                { targetOf(it)?.let { t -> t <= now } ?: true },
                { targetOf(it) ?: Long.MAX_VALUE },
            )
        )
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // ============ 第一行：时 / 分 / 秒调节器 ============
        item(key = "timer-pickers") {
            Surface(
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PickerCell(label = "时", modifier = Modifier.weight(1f)) {
                            NumberPickerColumn(
                                value = hours,
                                count = 24,
                                onValueChange = {
                                    hours = it
                                    onTimeChanged()
                                },
                                                                enabled = !running,
                                visibleRows = 1,
                            )
                        }
                        PickerCell(label = "分", modifier = Modifier.weight(1f)) {
                            NumberPickerColumn(
                                value = minutes,
                                count = 60,
                                onValueChange = {
                                    minutes = it
                                    onTimeChanged()
                                },
                                                                enabled = !running,
                                visibleRows = 1,
                            )
                        }
                        PickerCell(label = "秒", modifier = Modifier.weight(1f)) {
                            NumberPickerColumn(
                                value = seconds,
                                count = 60,
                                onValueChange = {
                                    seconds = it
                                    onTimeChanged()
                                },
                                                                enabled = !running,
                                visibleRows = 1,
                            )
                        }
                    }
                }
            }
        }

        // ============ 第二行：倒计时圆形显示 ============
        item(key = "timer-circle") {
            // 字号按圆的直径换算成固定 dp，不随系统字体缩放放大，避免撑出圆外
            val circleFontSize = with(LocalDensity.current) { (232.dp * 0.16f).toSp() }
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(232.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.40f))
                        .border(3.dp, MaterialTheme.colorScheme.primary, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = formatDuration(displayMillis),
                            style = MaterialTheme.typography.displaySmall.copy(
                                fontSize = circleFontSize,
                                fontFeatureSettings = TABULAR_FIGURES,
                                fontWeight = FontWeight.Light,
                            ),
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            softWrap = false,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = when {
                                running -> "倒计时中"
                                displayMillis == 0L && remainingMillis != null -> "已结束"
                                else -> "倒计时"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        // ============ 第三行：启动 / 停止 / 重置 ============
        item(key = "timer-actions") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = { onStart(configuredMillis) },
                    enabled = !running && configuredMillis > 0L,
                    shape = RoundedCornerShape(26.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(52.dp),
                ) {
                    Text("启动", style = MaterialTheme.typography.titleMedium)
                }
                FilledTonalButton(
                    onClick = onStop,
                    enabled = running,
                    shape = RoundedCornerShape(26.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(52.dp),
                ) {
                    Text("停止", style = MaterialTheme.typography.titleMedium)
                }
                OutlinedButton(
                    onClick = onReset,
                    enabled = running || remainingMillis != null,
                    shape = RoundedCornerShape(26.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(52.dp),
                ) {
                    Text("重置", style = MaterialTheme.typography.titleMedium)
                }
            }
        }

        // ============ 第四行：倒计时任务列表 ============
        item(key = "countdown-header") {
            Text(
                text = "倒计时任务",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, top = 4.dp),
            )
        }
        if (sortedTasks.isEmpty()) {
            item(key = "countdown-empty") {
                CountdownEmpty(onCreate = onCreate)
            }
        } else {
            items(sortedTasks, key = { "c${it.data.task.id}" }) { item ->
                CountdownCard(
                    item = item,
                    now = refreshTick,
                    onEdit = { onEditTask(item) },
                    onDelete = { onDeleteTask(item.data.task.id) },
                    modifier = Modifier.animateItem(),
                )
            }
        }
    }
}

/** 倒计时任务卡片：名称 + 日期时间 + 剩余天数（天数加粗）；点击编辑，长按弹出「编辑 / 删除 / 取消」菜单 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CountdownCard(
    item: TaskListItem,
    now: Long,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val task = item.data.task
    val targetMillis = targetOf(item)
    val date = task.dateEpochDay?.let { runCatching { LocalDate.ofEpochDay(it) }.getOrNull() }
    val expired = targetMillis == null || targetMillis <= now
    val days = date?.let { ChronoUnit.DAYS.between(LocalDate.now(), it) }

    Box(modifier = modifier.fillMaxWidth()) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = onEdit,
                    onLongClickLabel = "编辑或删除",
                    onLongClick = { menuExpanded = true },
                ),
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(
                // 与页面背景同色会看不出卡片轮廓，这里用带透明度的浅色容器保持 MD3 的层次
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(
                    alpha = if (expired) 0.22f else 0.38f,
                ),
            ),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = task.name,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = targetMillis?.let {
                            DATE_TIME_FORMATTER.format(
                                LocalDateTime.ofInstant(
                                    java.time.Instant.ofEpochMilli(it), ZoneId.systemDefault(),
                                )
                            )
                        } ?: "时间未设置",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (task.note.isNotBlank()) {
                        Text(
                            text = task.note,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                RemainingDays(days = days, expired = expired)
            }
        }

        DropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
        ) {
            DropdownMenuItem(
                text = { Text("编辑") },
                onClick = {
                    menuExpanded = false
                    onEdit()
                },
            )
            DropdownMenuItem(
                text = {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                },
                onClick = {
                    menuExpanded = false
                    onDelete()
                },
            )
            DropdownMenuItem(
                text = { Text("取消") },
                onClick = { menuExpanded = false },
            )
        }
    }
}

/** 剩余天数：数字加粗；今天 / 已过期用文字表达 */
@Composable
private fun RemainingDays(days: Long?, expired: Boolean) {
    val color = if (expired) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    val text = buildAnnotatedString {
        when {
            expired -> append("已过期")
            days == null -> append("未设置")
            days <= 0L -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append("今天") }
            else -> {
                append("剩余 ")
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(days.toString()) }
                append(" 天")
            }
        }
    }
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = color,
        maxLines = 1,
    )
}

@Composable
private fun CountdownEmpty(onCreate: () -> Unit) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "还没有倒计时任务\n点右下角 + 创建一个带日期的提醒",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                lineHeight = MaterialTheme.typography.bodyMedium.lineHeight,
            )
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onCreate) { Text("创建倒计时") }
        }
    }
}

/** 倒计时任务的目标时刻（取最早的时间点）；数据不完整时返回 null */
private fun targetOf(item: TaskListItem): Long? {
    val task = item.data.task
    val date = task.dateEpochDay?.let { runCatching { LocalDate.ofEpochDay(it) }.getOrNull() } ?: return null
    val time = item.data.times.minByOrNull { it.hour * 3600 + it.minute * 60 + it.second } ?: return null
    return date.atTime(time.hour, time.minute, time.second)
        .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
}

/** HH:mm:ss */
private fun formatDuration(millis: Long): String {
    val totalSeconds = (millis.coerceAtLeast(0L) + 999L) / 1000L
    val h = totalSeconds / 3600
    val m = totalSeconds % 3600 / 60
    val s = totalSeconds % 60
    return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
}
