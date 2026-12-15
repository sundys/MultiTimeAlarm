package com.example.multitimealarm.ui.edit

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.multitimealarm.data.AlarmTaskEntity
import com.example.multitimealarm.data.AlarmTimeEntity
import com.example.multitimealarm.data.HolidayCalendar
import com.example.multitimealarm.data.HolidayRepository
import com.example.multitimealarm.data.IntervalUnit
import com.example.multitimealarm.data.TaskType
import com.example.multitimealarm.ui.components.SettingDivider
import com.example.multitimealarm.ui.components.SettingSection
import com.example.multitimealarm.util.LunarDateUtils
import com.example.multitimealarm.util.TimeUtils
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** 编辑页内部的时间行（id=0 表示尚未入库的新增时间点） */
private data class TimeRow(val id: Long, val hour: Int, val minute: Int, val second: Int, val enabled: Boolean)

private val WEEKDAY_LABELS = TimeUtils.WEEKDAY_SHORT_LABELS

/** 提醒类型选项（顺序即展示顺序） */
private val TYPE_OPTIONS = listOf(
    TaskType.DAILY to "每天",
    TaskType.WEEKLY to "按星期",
    TaskType.MONTHLY to "每月",
    TaskType.INTERVAL to "间隔循环",
    TaskType.ONCE to "单次",
)

private fun IntervalUnit.label(): String = when (this) {
    IntervalUnit.MINUTE -> "分钟"
    IntervalUnit.HOUR -> "小时"
    IntervalUnit.DAY -> "天"
    IntervalUnit.MONTH -> "月"
    IntervalUnit.LUNAR_YEAR -> "年"
    IntervalUnit.SHIFT -> "轮班"
}


/** 日期对应的星期文本，如「周一」「周日」（DayOfWeek 1=周一 … 7=周日） */
private fun LocalDate.weekdayText(): String = TimeUtils.weekdayText(this)

/** 时间点文本：秒为 0 时省略秒，与列表页显示习惯一致 */
private fun formatTimeText(hour: Int, minute: Int, second: Int): String =
    if (second == 0) {
        String.format(java.util.Locale.US, "%02d:%02d", hour, minute)
    } else {
        String.format(java.util.Locale.US, "%02d:%02d:%02d", hour, minute, second)
    }

/**
 * 单次：已开启的时间点中是否还有未来触发时刻。
 *
 * 保存条件为「提醒日期 ≥ 今天」，日期是今天时还要求「时间 > 当前时间」，
 * 两者不成立就保存，只会得到保存即失效的无效闹钟，这里统一挡下。
 */
private fun hasFutureOnceTime(dateEpochDay: Long, times: List<TimeRow>): Boolean {
    val date = LocalDate.ofEpochDay(dateEpochDay)
    val zone = java.time.ZoneId.systemDefault()
    val now = System.currentTimeMillis()
    return times.any { row ->
        row.enabled && date.atTime(row.hour, row.minute, row.second)
            .atZone(zone).toInstant().toEpochMilli() > now
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun AlarmEditScreen(
    taskId: Long?,
    loadTask: suspend (Long) -> com.example.multitimealarm.data.TaskWithTimes?,
    onSave: (AlarmTaskEntity, List<AlarmTimeEntity>, List<Long>) -> Unit,
    onBack: () -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var type by remember { mutableStateOf(TaskType.DAILY) }
    var weekdaysMask by remember { mutableStateOf(AlarmTaskEntity.MASK_EVERY_DAY) }
    // 排除规则（仅每天 / 按星期）：法定假日、周末、补班
    var skipHolidays by remember { mutableStateOf(false) }
    var skipWeekends by remember { mutableStateOf(false) }
    var ringOnMakeUpDays by remember { mutableStateOf(false) }
    // 本地节假日数据：用于保存时判断「是否还有未来的有效触发时刻」以及提示数据覆盖年份
    val context = LocalContext.current
    var holidayCalendar by remember { mutableStateOf(HolidayCalendar.EMPTY) }
    var holidayYears by remember { mutableStateOf<List<Int>>(emptyList()) }
    LaunchedEffect(Unit) {
        val repository = HolidayRepository(context)
        holidayCalendar = runCatching { repository.loadCalendar() }
            .getOrDefault(HolidayCalendar.EMPTY)
        holidayYears = runCatching { repository.years() }.getOrDefault(emptyList())
    }
    var monthDaysText by remember { mutableStateOf("1") }
    var monthLastDay by remember { mutableStateOf(false) }
    var intervalValueText by remember { mutableStateOf("2") }
    var intervalUnit by remember { mutableStateOf(IntervalUnit.HOUR) }
    // 间隔循环的开始日期：不选择时默认今天
    var intervalStartEpochDay by remember { mutableStateOf(LocalDate.now().toEpochDay()) }
    // 开始日期是否由用户按农历选的（用于提示「单位选年才是每年农历同日」）
    var pickedLunarDate by remember { mutableStateOf(false) }
    var showIntervalUnitMenu by remember { mutableStateOf(false) }
    var dateEpochDay by remember { mutableStateOf<Long?>(null) }
    var vibrate by remember { mutableStateOf(true) }
    var createdAt by remember { mutableStateOf(0L) }
    var snoozeMinutesText by remember { mutableStateOf("5") }
    var snoozeMaxCountText by remember { mutableStateOf("3") }
    var note by remember { mutableStateOf("") }
    val times = remember { mutableStateListOf<TimeRow>() }
    val removedIds = remember { mutableStateListOf<Long>() }
    var isLoaded by remember { mutableStateOf(taskId == null) }

    // 编辑模式下载入已有任务
    LaunchedEffect(taskId) {
        if (taskId != null) {
            loadTask(taskId)?.let { loaded ->
                name = loaded.task.name
                type = loaded.task.type
                weekdaysMask = loaded.task.weekdaysMask
                skipHolidays = loaded.task.skipHolidays
                skipWeekends = loaded.task.skipWeekends
                ringOnMakeUpDays = loaded.task.ringOnMakeUpDays
                monthLastDay = loaded.task.monthLastDay
                monthDaysText = if (loaded.task.monthLastDay) {
                    ""
                } else {
                    com.example.multitimealarm.util.MonthDaysParser
                        .toStorageString(
                            com.example.multitimealarm.util.TimeUtils.effectiveMonthlyDays(loaded.task)
                        )
                        .ifEmpty { "1" }
                }
                intervalUnit = loaded.task.intervalUnit
                // 与调度保持一致：没有存开始日期的旧任务按「创建日」计算锚点，
                // 这里也必须显示创建日，否则用户看到的是今天、实际却按创建日（可能早一天）触发，
                // 表现就是"设每 6 天，却在第 5 天响"
                intervalStartEpochDay = loaded.task.intervalStartEpochDay
                    ?: TimeUtils.localDateOf(loaded.task.createdAt).toEpochDay()
                intervalValueText = when {
                    loaded.task.intervalValue > 0 -> loaded.task.intervalValue.toString()
                    loaded.task.intervalMinutes > 0 -> loaded.task.intervalMinutes.toString()
                    else -> "2"
                }
                dateEpochDay = loaded.task.dateEpochDay
                vibrate = loaded.task.vibrate
                createdAt = loaded.task.createdAt
                snoozeMinutesText = loaded.task.snoozeMinutes.toString()
                snoozeMaxCountText = loaded.task.snoozeMaxCount.toString()
                note = loaded.task.note
                times.clear()
                times.addAll(loaded.times.map { TimeRow(it.id, it.hour, it.minute, it.second, it.enabled) })
                isLoaded = true
            }
        }
    }

    var showTimePicker by remember { mutableStateOf(false) }
    var editingTimeIndex by remember { mutableStateOf<Int?>(null) }
    var showDatePicker by remember { mutableStateOf(false) }
    // 日期小窗当前修改的是哪一项：true = 间隔循环开始日期，false = 单次提醒日期
    var datePickerForInterval by remember { mutableStateOf(false) }
    // 校验失败信息统一走 Snackbar 提示，展示后即清空
    var errorText by remember { mutableStateOf<String?>(null) }
    // 每月日期输入框的字段级错误态
    var monthDaysError by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(errorText) {
        val message = errorText ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        errorText = null
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (taskId == null) "新建闹钟" else "编辑闹钟") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
        bottomBar = {
            // 取消在左、保存在右；保存常驻底部，长表单不需要滚到底
            Surface(tonalElevation = 3.dp) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedButton(
                        onClick = onBack,
                        modifier = Modifier
                            .weight(1f)
                            .height(52.dp),
                    ) {
                        Text("取消", style = MaterialTheme.typography.titleMedium)
                    }
                    Button(
                        onClick = {
                            val snoozeMinutes = snoozeMinutesText.toIntOrNull()?.coerceIn(1, 999) ?: 5
                            val snoozeMaxCount = snoozeMaxCountText.toIntOrNull()?.coerceIn(0, 99) ?: 3
                            val intervalValue = intervalValueText.toLongOrNull() ?: 0L
                            // 旧字段仅用于兼容旧备份/旧版本：天、月按近似值折算，实际调度用 intervalValue + intervalUnit
                            val intervalMinutes = when (intervalUnit) {
                                IntervalUnit.MINUTE -> intervalValue
                                IntervalUnit.HOUR -> intervalValue * 60L
                                IntervalUnit.DAY -> intervalValue * 24L * 60L
                                IntervalUnit.MONTH -> intervalValue * 30L * 24L * 60L
                                // 农历年没有固定的分钟数，旧字段留 0（调度只认 intervalValue + intervalUnit）
                                IntervalUnit.LUNAR_YEAR -> 0L
                                // 轮班按天折算：旧版本不认识轮班时至少还能按「每 N 天」继续提醒
                                IntervalUnit.SHIFT -> intervalValue * 24L * 60L
                            }
                            // 每月多日期：解析校验（全角已实时转换，此处再兜底转换）；勾选"最后一天"时跳过
                            val monthDays = try {
                                if (type == TaskType.MONTHLY && !monthLastDay)
                                    com.example.multitimealarm.util.MonthDaysParser.parse(monthDaysText)
                                else emptyList()
                            } catch (e: com.example.multitimealarm.util.MonthDaysParser.InvalidMonthDaysException) {
                                monthDaysError = true
                                errorText = e.message
                                return@Button
                            }
                            // 不再限制"本月已过/本月没有的日期"：调度会从下个月或下一个有该日期的月份
                            // 开始提醒（如 11 月 28 日设置 1 号、30 天月设置 31 号都是合法周期闹钟）
                            val monthDay = monthDays.firstOrNull() ?: 0

                            // 重复的时间点会导致同一分钟响两次（且续订时第二个会被判为已过而推到次日）
                            val duplicate = times
                                .groupBy { Triple(it.hour, it.minute, it.second) }
                                .entries
                                .firstOrNull { it.value.size > 1 }
                                ?.key

                            val validation = when {
                                times.isEmpty() ->
                                    if (type == TaskType.INTERVAL) "至少添加一个起始时间" else "至少添加一个提醒时间"
                                // 时间点全部关闭时闹钟不可能响，保存等于制造无效闹钟
                                times.none { it.enabled } ->
                                    "所有时间点都是关闭状态，请至少开启一个提醒时间"
                                duplicate != null ->
                                    "提醒时间重复：${formatTimeText(duplicate.first, duplicate.second, duplicate.third)}" +
                                        "，请删除多余的时间点"
                                type == TaskType.WEEKLY && weekdaysMask == 0 -> "请至少选择一个星期"
                                type == TaskType.MONTHLY && !monthLastDay && monthDay !in 1..31 ->
                                    "每月几号需在 1-31 之间"
                                type == TaskType.INTERVAL && intervalValue <= 0 -> "间隔数值必须大于 0"
                                // 调度层最多按 100 个农历年推进，超出的数会被静默截断，这里直接挡下
                                type == TaskType.INTERVAL && intervalUnit == IntervalUnit.LUNAR_YEAR &&
                                    intervalValue > 100L -> "农历年间隔需在 1-100 之间"
                                type == TaskType.ONCE && dateEpochDay == null -> "请选择提醒日期"
                                type == TaskType.ONCE && dateEpochDay?.let { hasFutureOnceTime(it, times) } == false ->
                                    "单次的提醒日期已过或时间早于当前时间，请重新选择日期或时间"
                                else -> null
                            }
                            if (validation != null) {
                                errorText = validation
                                return@Button
                            }

                            val supportsExclusion =
                                type == TaskType.DAILY || type == TaskType.WEEKLY
                            val task = AlarmTaskEntity(
                                id = taskId ?: 0L,
                                name = name.ifBlank { "定时提醒" },
                                type = type,
                                weekdaysMask = if (type == TaskType.WEEKLY) weekdaysMask else 0,
                                monthDay = if (type == TaskType.MONTHLY) monthDay else 0,
                                monthDays = if (type == TaskType.MONTHLY && !monthLastDay)
                                    com.example.multitimealarm.util.MonthDaysParser.toStorageString(monthDays)
                                else "",
                                monthLastDay = type == TaskType.MONTHLY && monthLastDay,
                                intervalMinutes = if (type == TaskType.INTERVAL) intervalMinutes else 0,
                                intervalValue = if (type == TaskType.INTERVAL) intervalValue else 0,
                                intervalUnit = if (type == TaskType.INTERVAL) intervalUnit else IntervalUnit.MINUTE,
                                intervalStartEpochDay = if (type == TaskType.INTERVAL) intervalStartEpochDay else null,
                                dateEpochDay = if (type == TaskType.ONCE) dateEpochDay else null,
                                // 排除规则只对每天 / 按星期生效，切换类型后不保留无效开关
                                skipHolidays = supportsExclusion && skipHolidays,
                                skipWeekends = supportsExclusion && skipWeekends,
                                ringOnMakeUpDays = supportsExclusion && ringOnMakeUpDays,
                                // 启用状态不在这里选：保存时按"是否存在未来触发时刻"自动决定
                                enabled = true,
                                vibrate = vibrate,
                                snoozeMinutes = snoozeMinutes,
                                snoozeMaxCount = snoozeMaxCount,
                                note = note,
                                createdAt = if (createdAt != 0L) createdAt else System.currentTimeMillis(),
                            )
                            val timeEntities = times.map {
                                AlarmTimeEntity(
                                    id = it.id, taskId = task.id,
                                    hour = it.hour, minute = it.minute, second = it.second,
                                    enabled = it.enabled,
                                )
                            }
                            // 保存时只要还存在未来的触发时刻就自动启用（不再依赖编辑页开关），
                            // 全部时间点都已过期或被关闭时才保存为停用
                            val hasFuture = timeEntities.any { time ->
                                com.example.multitimealarm.util.TimeUtils.nextTriggerAt(
                                    task, time, calendar = holidayCalendar,
                                ) != null
                            }
                            val finalTask = task.copy(enabled = hasFuture)
                            onSave(finalTask, timeEntities, removedIds.toList())
                            onBack()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(52.dp),
                        enabled = isLoaded,
                    ) {
                        Text("保存", style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
        ) {
            // ============ 提醒时间（视觉重心，放最上面） ============
            SettingSection(
                if (type == TaskType.INTERVAL) "起始时间（${times.size} 个）" else "提醒时间（${times.size} 个）"
            ) {
                if (times.isEmpty()) {
                    Text(
                        text = if (type == TaskType.INTERVAL) "还没有起始时间，点下方按钮添加" else "还没有提醒时间，点下方按钮添加",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 18.dp),
                    )
                } else {
                    times.forEachIndexed { index, row ->
                        if (index > 0) SettingDivider()
                        TimeRowItem(
                            row = row,
                            onPick = { editingTimeIndex = index },
                            onToggle = { checked -> times[index] = row.copy(enabled = checked) },
                            onDelete = {
                                if (row.id != 0L) removedIds.add(row.id)
                                times.removeAt(index)
                            },
                        )
                    }
                }
                SettingDivider()
                Row(modifier = Modifier.padding(12.dp)) {
                    FilledTonalButton(
                        onClick = { showTimePicker = true },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text(if (type == TaskType.INTERVAL) "添加起始时间" else "添加时间点")
                    }
                }
            }

            // ============ 基本信息 ============
            SettingSection("基本信息") {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("闹钟名称") },
                        placeholder = { Text("例如：吃药 / 开会 / 喝水") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = note,
                        onValueChange = { note = it },
                        label = { Text("备注（可选）") },
                        placeholder = { Text("例如：饭后服用") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                }
            }

            // ============ 提醒规则 ============
            SettingSection("提醒规则") {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // 类型选项单行横向滚动，避免折行造成的视觉断裂
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TYPE_OPTIONS.forEach { (option, label) ->
                            FilterChip(
                                selected = type == option,
                                onClick = {
                                    type = option
                                    if (option == TaskType.ONCE && dateEpochDay == null) {
                                        datePickerForInterval = false
                                        showDatePicker = true
                                    }
                                },
                                label = { Text(label) },
                            )
                        }
                    }
                    Text(
                        text = when (type) {
                            TaskType.DAILY -> "闹钟会在每天的下列时间点各提醒一次"
                            TaskType.WEEKLY -> "闹钟会在所选星期的下列时间点各提醒一次"
                            TaskType.MONTHLY -> "闹钟会在每月所选日期的下列时间点各提醒一次"
                            TaskType.INTERVAL -> "从开始日期起，按起始时间每隔设定的间隔循环提醒一次（持续循环）"
                            TaskType.ONCE -> "闹钟会在指定日期的下列时间点各提醒一次，全部提醒完后自动关闭"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    // 按星期：星期选择 + 快捷预设
                    if (type == TaskType.WEEKLY) {
                        // 7 个按钮在窄屏/大字号下放不进一行，用 FlowRow 自动换行，保证"六、日"也能显示
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            WEEKDAY_LABELS.forEachIndexed { index, label ->
                                val bit = 1 shl index
                                FilterChip(
                                    selected = weekdaysMask and bit != 0,
                                    onClick = { weekdaysMask = weekdaysMask xor bit },
                                    label = { Text(label) },
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = weekdaysMask == AlarmTaskEntity.MASK_EVERY_DAY,
                                onClick = { weekdaysMask = AlarmTaskEntity.MASK_EVERY_DAY },
                                label = { Text("每天") },
                            )
                            FilterChip(
                                selected = weekdaysMask == AlarmTaskEntity.MASK_WEEKDAYS,
                                onClick = { weekdaysMask = AlarmTaskEntity.MASK_WEEKDAYS },
                                label = { Text("工作日") },
                            )
                            FilterChip(
                                selected = weekdaysMask == AlarmTaskEntity.MASK_WEEKEND,
                                onClick = { weekdaysMask = AlarmTaskEntity.MASK_WEEKEND },
                                label = { Text("周末") },
                            )
                        }
                    }

                    // 每月：自定义日期 + 「最后一天」勾选
                    if (type == TaskType.MONTHLY) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedTextField(
                                value = monthDaysText,
                                onValueChange = {
                                    monthDaysText = com.example.multitimealarm.util.MonthDaysParser
                                        .normalize(it).take(200)
                                    monthDaysError = false
                                },
                                // 勾选"最后一天"后自定义输入不可用，并已清空内容
                                enabled = !monthLastDay,
                                label = { Text("每月日期") },
                                placeholder = { Text("如 1,3,9,25") },
                                isError = monthDaysError,
                                modifier = Modifier.weight(1f),
                                singleLine = true,
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("最后一天", style = MaterialTheme.typography.bodyMedium)
                            Checkbox(
                                checked = monthLastDay,
                                onCheckedChange = { checked ->
                                    monthLastDay = checked
                                    if (checked) {
                                        monthDaysText = ""
                                        monthDaysError = false
                                    }
                                },
                            )
                        }
                        Text(
                            text = if (monthLastDay) {
                                // 每月按实际天数取月末（2 月 28/29、4 月 30、大月 31）
                                val lastDay = java.time.YearMonth.now().lengthOfMonth()
                                "按每月最后一天提醒（本月为 $lastDay 号），与上方自定义日期互斥"
                            } else {
                                "多日期用英文逗号分隔，支持范围如 1-15（中文逗号自动转换）"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }

                    // 间隔循环：数值 + 单位（分钟 / 小时 / 天 / 月）
                    if (type == TaskType.INTERVAL) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedTextField(
                                value = intervalValueText,
                                onValueChange = { intervalValueText = it.filter(Char::isDigit).take(3) },
                                label = { Text("每隔") },
                                modifier = Modifier.weight(1f),
                                singleLine = true,
                            )
                            // 点击单位弹出小窗选择；默认小时
                            Box {
                                OutlinedButton(onClick = { showIntervalUnitMenu = true }) {
                                    Text(intervalUnit.label() + " ▾")
                                }
                                DropdownMenu(
                                    expanded = showIntervalUnitMenu,
                                    onDismissRequest = { showIntervalUnitMenu = false },
                                ) {
                                    IntervalUnit.entries.forEach { unit ->
                                        DropdownMenuItem(
                                            text = { Text(unit.label()) },
                                            onClick = {
                                                intervalUnit = unit
                                                showIntervalUnitMenu = false
                                            },
                                        )
                                    }
                                }
                            }
                        }
                        // 开始日期：循环从这天的各时间点起算；新建时未选择则为今天。
                        // 点击后可在弹窗里切到「农历」按农历生日选择
                        val startDate = LocalDate.ofEpochDay(intervalStartEpochDay)
                        val startLunar = remember(intervalStartEpochDay) {
                            LunarDateUtils.fromGregorian(startDate)
                        }
                        Surface(
                            onClick = {
                                datePickerForInterval = true
                                showDatePicker = true
                            },
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "开始日期",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        // 日期后面带上星期几，方便对照轮班/生日当天的星期
                                        text = startDate.format(DateTimeFormatter.ofPattern("yyyy年MM月dd日")) +
                                            " " + startDate.weekdayText(),
                                        style = MaterialTheme.typography.titleMedium,
                                        modifier = Modifier.padding(top = 2.dp),
                                    )
                                    if (intervalUnit == IntervalUnit.LUNAR_YEAR) {
                                        Text(
                                            text = "农历 " + LunarDateUtils.textOf(startLunar),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.padding(top = 2.dp),
                                        )
                                    }
                                }
                            }
                        }
                        Text(
                            text = when (intervalUnit) {
                                IntervalUnit.LUNAR_YEAR -> {
                                    val step = intervalValueText.toLongOrNull() ?: 1L
                                    val cycle = if (step > 1L) "每 $step 个农历年" else "每年"
                                    "${cycle}农历" +
                                        LunarDateUtils.monthDayText(
                                            startLunar.month, startLunar.day, startLunar.leap
                                        ) +
                                        "提醒（开始日期本身不提醒）；该年没有所选闰月时按普通月，小月没有三十时按月末"
                                }
                                IntervalUnit.SHIFT -> {
                                    val step = (intervalValueText.toLongOrNull() ?: 0L).coerceAtLeast(1L)
                                    // 列出前 3 次提醒日：开始日期 + k × step（开始日期本身不提醒）
                                    val preview = (1L..3L).joinToString("、") { k ->
                                        startDate.plusDays(k * step)
                                            .format(DateTimeFormatter.ofPattern("M月d日"))
                                    }
                                    "从 " + startDate.format(DateTimeFormatter.ofPattern("yyyy年M月d日")) +
                                        " 起，每隔 $step 天提醒：$preview …；" +
                                        "按实际日历天数计算，跨月、闰年自动对齐" +
                                        if (pickedLunarDate) "。想每年农历同日提醒，把单位改为「年」" else ""
                                }
                                else -> {
                                    "从 " + startDate.format(DateTimeFormatter.ofPattern("yyyy年M月d日")) +
                                        " 起，每隔 ${intervalValueText.ifBlank { "?" }} ${intervalUnit.label()}提醒一次" +
                                        "（开始日期本身不提醒）；" +
                                        "天按自然日、月按实际日历月份计算" +
                                        if (pickedLunarDate) "。想每年农历同日提醒，把单位改为「年」" else ""
                                }
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }

                    // 单次：日期选择
                    if (type == TaskType.ONCE) {
                        Surface(
                            onClick = {
                                datePickerForInterval = false
                                showDatePicker = true
                            },
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "提醒日期",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = dateEpochDay
                                            ?.let {
                                                LocalDate.ofEpochDay(it)
                                                    .format(DateTimeFormatter.ofPattern("yyyy年MM月dd日"))
                                            }
                                            ?: "点击选择日期",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = if (dateEpochDay == null) MaterialTheme.colorScheme.error
                                        else MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.padding(top = 2.dp),
                                    )
                                }
                            }
                        }
                    }

                    // 排除规则：法定假日 / 周末 / 补班，只对「每天」「按星期」生效
                    if (type == TaskType.DAILY || type == TaskType.WEEKLY) {
                        androidx.compose.material3.HorizontalDivider(
                            modifier = Modifier.padding(vertical = 4.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        )
                        Text(
                            text = "排除规则",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        CompactSwitchRow(
                            title = "法定节假日不响铃",
                            subtitle = "法定放假期间不提醒，补班日不受影响",
                            checked = skipHolidays,
                            onCheckedChange = { skipHolidays = it },
                        )
                        CompactSwitchRow(
                            title = "周末不响铃",
                            subtitle = "周六、周日不提醒",
                            checked = skipWeekends,
                            onCheckedChange = { skipWeekends = it },
                        )
                        CompactSwitchRow(
                            title = "补班日正常响铃",
                            subtitle = if (type == TaskType.WEEKLY) {
                                "调休补班日即使落在周末、或不是所选星期，也一定响铃（优先于周末规则）"
                            } else {
                                "调休补班日即使落在周末也一定响铃（优先于周末规则）"
                            },
                            checked = ringOnMakeUpDays,
                            onCheckedChange = { ringOnMakeUpDays = it },
                        )
                        Text(
                            text = holidayDataHint(holidayYears),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
            }

            // ============ 提醒方式 ============
            SettingSection("提醒方式") {
                SwitchRow(
                    title = "振动",
                    subtitle = "响铃时同时振动提醒",
                    checked = vibrate,
                    onCheckedChange = { vibrate = it },
                )
                SettingDivider()
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = "贪睡",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = snoozeMinutesText,
                            onValueChange = { snoozeMinutesText = it.filter(Char::isDigit).take(3) },
                            label = { Text("间隔") },
                            suffix = { Text("分钟") },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                        )
                        OutlinedTextField(
                            value = snoozeMaxCountText,
                            onValueChange = { snoozeMaxCountText = it.filter(Char::isDigit).take(2) },
                            label = { Text("次数上限") },
                            suffix = { Text("次") },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                        )
                    }
                    // 提示放在行下方，避免只有一侧带 supportingText 造成两个输入框高度不齐
                    Text(
                        text = "次数上限填 0 表示不限次数",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }

    // 时/分/秒三列数字滚动选择器
    if (showTimePicker || editingTimeIndex != null) {
        val editingRow = editingTimeIndex?.let { times.getOrNull(it) }
        // 修改模式默认该行当前值，新增模式默认当前时间
        val now = remember(editingTimeIndex) { java.time.LocalTime.now() }
        var pickedHour by remember { mutableStateOf(editingRow?.hour ?: now.hour) }
        var pickedMinute by remember { mutableStateOf(editingRow?.minute ?: now.minute) }
        var pickedSecond by remember { mutableStateOf(editingRow?.second ?: 0) }
        AlertDialog(
            onDismissRequest = {
                // 编辑既有时间点时也要清掉索引，否则弹窗条件始终成立、点外部/返回关不掉
                showTimePicker = false
                editingTimeIndex = null
            },
            title = {
                Text(
                    when {
                        editingTimeIndex != null -> "修改提醒时间"
                        type == TaskType.INTERVAL -> "选择起始时间"
                        else -> "选择提醒时间"
                    }
                )
            },
            text = {
                Row(
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        NumberPickerColumn(
                            value = pickedHour, count = 24,
                            onValueChange = { pickedHour = it },
                            modifier = Modifier.width(72.dp),
                                                    )
                        Text("时", style = MaterialTheme.typography.bodySmall)
                    }
                    Text(":", style = MaterialTheme.typography.headlineSmall)
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        NumberPickerColumn(
                            value = pickedMinute, count = 60,
                            onValueChange = { pickedMinute = it },
                            modifier = Modifier.width(72.dp),
                                                    )
                        Text("分", style = MaterialTheme.typography.bodySmall)
                    }
                    Text(":", style = MaterialTheme.typography.headlineSmall)
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        NumberPickerColumn(
                            value = pickedSecond, count = 60,
                            onValueChange = { pickedSecond = it },
                            modifier = Modifier.width(72.dp),
                                                    )
                        Text("秒", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val editIdx = editingTimeIndex
                    if (editIdx != null && editIdx < times.size) {
                        times[editIdx] = times[editIdx].copy(hour = pickedHour, minute = pickedMinute, second = pickedSecond)
                    } else {
                        times.add(TimeRow(0L, pickedHour, pickedMinute, pickedSecond, enabled = true))
                    }
                    errorText = null
                    showTimePicker = false
                    editingTimeIndex = null
                }) { Text(if (editingTimeIndex != null) "确定" else "添加") }
            },
            dismissButton = {
                TextButton(onClick = {
                    showTimePicker = false
                    editingTimeIndex = null
                }) { Text("取消") }
            },
        )
    }

    // 年/月/日三列滚动选择器（紧凑小窗）；间隔循环的开始日期可切到农历选择
    if (showDatePicker) {
        val today = remember { LocalDate.now() }
        val yearBase = 2025
        val yearCount = 2099 - yearBase + 1
        // 直接用任务已有日期初始化，避免选择器先按"今天"完成滚动、之后无法跟随状态回填
        val initial = remember(datePickerForInterval) {
            val epochDay = if (datePickerForInterval) intervalStartEpochDay else dateEpochDay
            epochDay?.let { runCatching { LocalDate.ofEpochDay(it) }.getOrNull() }
        }
        var pickedYearOffset by remember {
            mutableStateOf(
                ((initial?.year ?: today.year) - yearBase).coerceIn(0, yearCount - 1)
            )
        }
        var pickedMonth by remember { mutableStateOf(initial?.monthValue ?: today.monthValue) }
        var pickedDay by remember { mutableStateOf(initial?.dayOfMonth ?: today.dayOfMonth) }
        val monthLen = remember(pickedYearOffset, pickedMonth) {
            java.time.YearMonth.of(yearBase + pickedYearOffset, pickedMonth).lengthOfMonth()
        }
        // 显示的日期一律取"收敛到本月天数"的值：滚动到小月时当天即刻变成月末，
        // 不会出现状态里还留着 31 日、渲染却按 30 日算的错位
        val pickedDaySafe = pickedDay.coerceIn(1, monthLen)
        // 月份/年份变化后收拢超界日期
        LaunchedEffect(pickedYearOffset, pickedMonth, monthLen) {
            if (pickedDay != pickedDaySafe) pickedDay = pickedDaySafe
        }

        // ===== 农历模式（仅间隔循环的开始日期）：按农历月日选择，用于生日等每年重复的提醒 =====
        // 公历 / 农历完全由用户在这里自行切换，默认公历
        var lunarMode by remember { mutableStateOf(false) }
        val todayLunar = remember(today) { LunarDateUtils.fromGregorian(today) }
        val initialLunar = remember(initial) { initial?.let { LunarDateUtils.fromGregorian(it) } ?: todayLunar }
        // 年份范围：今年农历年起 11 年；编辑旧任务时往前覆盖到它的年份
        val lunarYearBase = minOf(todayLunar.year, initialLunar.year)
        val lunarYearCount = maxOf(11, todayLunar.year - lunarYearBase + 11)
        var lYear by remember { mutableIntStateOf(initialLunar.year) }
        var lMonth by remember { mutableIntStateOf(initialLunar.month) }
        var lDay by remember { mutableIntStateOf(initialLunar.day) }
        var leap by remember { mutableStateOf(initialLunar.leap) }
        val leapMonthInYear = remember(lYear, lunarMode) {
            if (lunarMode) LunarDateUtils.leapMonthOf(lYear) else null
        }
        // 选中的月份不是该农历年的闰月时，闰月开关失效
        LaunchedEffect(lunarMode, lYear, lMonth) {
            if (leapMonthInYear != lMonth) leap = false
        }
        // 该农历月的实际天数（29/30）；换算与「确定」都用收敛后的日期，
        // 切换到大月/小月时不会闪一下「该农历日期不存在」
        val lunarMonthLen = remember(lYear, lMonth, leap) {
            LunarDateUtils.daysInMonth(lYear, lMonth, leap).coerceIn(1, 30)
        }
        val lunarDay = lDay.coerceIn(1, lunarMonthLen)
        LaunchedEffect(lunarMonthLen) {
            if (lDay != lunarDay) lDay = lunarDay
        }
        val lunarDate = remember(lYear, lMonth, lunarDay, leap, lunarMode) {
            if (!lunarMode) null
            else LunarDateUtils.toGregorian(LunarDateUtils.LunarDate(lYear, lMonth, lunarDay, leap))
        }

        AlertDialog(
            onDismissRequest = { showDatePicker = false },
            title = { Text(if (datePickerForInterval) "选择开始日期" else "选择提醒日期") },
            text = {
                Column {
                    // 只有间隔循环的开始日期支持按农历选（生日每年按农历重复）
                    if (datePickerForInterval) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "按农历选择",
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Switch(checked = lunarMode, onCheckedChange = { lunarMode = it })
                        }
                        Spacer(Modifier.height(8.dp))
                    }

                    if (lunarMode) {
                        Row(
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                NumberPickerColumn(
                                    value = (lYear - lunarYearBase).coerceIn(0, lunarYearCount - 1),
                                    count = lunarYearCount,
                                    onValueChange = { lYear = lunarYearBase + it },
                                    modifier = Modifier.width(76.dp),
                                    label = { (lunarYearBase + it).toString() },
                                )
                                Text("年", style = MaterialTheme.typography.bodySmall)
                            }
                            Spacer(Modifier.width(8.dp))
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                NumberPickerColumn(
                                    value = lMonth - 1, count = 12,
                                    onValueChange = { lMonth = it + 1 },
                                    // 十一月 / 十二月 是三个字，列宽要比公历的两位数更宽
                                    modifier = Modifier.width(88.dp),
                                    label = { LunarDateUtils.monthName(it + 1) },
                                )
                                Text("月", style = MaterialTheme.typography.bodySmall)
                            }
                            Spacer(Modifier.width(8.dp))
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                NumberPickerColumn(
                                    value = lunarDay - 1,
                                    count = lunarMonthLen,
                                    onValueChange = { lDay = it + 1 },
                                    modifier = Modifier.width(64.dp),
                                    label = { "${it + 1}" },
                                )
                                Text("日", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        if (leapMonthInYear != null) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "该农历年闰${LunarDateUtils.monthName(leapMonthInYear)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                if (leapMonthInYear == lMonth) {
                                    Text("按闰月", style = MaterialTheme.typography.bodySmall)
                                    Spacer(Modifier.width(4.dp))
                                    Switch(checked = leap, onCheckedChange = { leap = it })
                                }
                            }
                        }
                        Text(
                            text = lunarDate?.let {
                                "公历：" + it.format(DateTimeFormatter.ofPattern("yyyy年MM月dd日"))
                            } ?: "该农历日期不存在，请重新选择",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (lunarDate == null) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    } else {
                        Row(
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                NumberPickerColumn(
                                    value = pickedYearOffset, count = yearCount,
                                    onValueChange = { pickedYearOffset = it },
                                    modifier = Modifier.width(76.dp),
                                    label = { String.format(java.util.Locale.US, "%04d", yearBase + it) },
                                )
                                Text("年", style = MaterialTheme.typography.bodySmall)
                            }
                            Spacer(Modifier.width(8.dp))
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                NumberPickerColumn(
                                    value = pickedMonth - 1, count = 12,
                                    onValueChange = { pickedMonth = it + 1 },
                                    modifier = Modifier.width(88.dp),
                                    label = { String.format(java.util.Locale.US, "%02d", it + 1) },
                                )
                                Text("月", style = MaterialTheme.typography.bodySmall)
                            }
                            Spacer(Modifier.width(8.dp))
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                NumberPickerColumn(
                                    value = pickedDaySafe - 1, count = monthLen,
                                    onValueChange = { pickedDay = it + 1 },
                                    modifier = Modifier.width(64.dp),
                                    label = { String.format(java.util.Locale.US, "%02d", it + 1) },
                                )
                                Text("日", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !lunarMode || lunarDate != null,
                    onClick = {
                        if (lunarMode) {
                            val date = lunarDate ?: return@TextButton
                            intervalStartEpochDay = date.toEpochDay()
                            pickedLunarDate = true
                        } else {
                            val epochDay = LocalDate.of(yearBase + pickedYearOffset, pickedMonth, pickedDaySafe).toEpochDay()
                            if (datePickerForInterval) {
                                intervalStartEpochDay = epochDay
                                pickedLunarDate = false
                            } else {
                                dateEpochDay = epochDay
                            }
                        }
                        showDatePicker = false
                    },
                ) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) { Text("取消") }
            },
        )
    }
}

/** 时间点行：大号时间可点改，右侧开关与删除 */
@Composable
private fun TimeRowItem(
    row: TimeRow,
    onPick: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onPick)
            .padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = formatTimeText(row.hour, row.minute, row.second),
            style = MaterialTheme.typography.displaySmall,
            color = if (row.enabled) MaterialTheme.colorScheme.onSurface
            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Switch(checked = row.enabled, onCheckedChange = onToggle)
        IconButton(onClick = onDelete) {
            Icon(
                imageVector = Icons.Default.Delete,
                contentDescription = "删除该时间点",
                tint = MaterialTheme.colorScheme.error,
            )
        }
    }
}

/** 卡片内的开关行：标题 + 说明 + 右侧开关 */
@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.titleMedium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/**
 * 编辑页规则区内的紧凑开关行：不加额外横向内边距，与上方的星期 / 日期控件左对齐。
 */
@Composable
private fun CompactSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/** 节假日数据覆盖提示：没有数据时明确说明会按普通日期响铃，避免用户以为开关没生效 */
private fun holidayDataHint(years: List<Int>): String = if (years.isEmpty()) {
    "尚未获取节假日数据，联网并打开应用后自动同步；未同步时所有日期都按正常日期响铃"
} else {
    "节假日数据：${years.joinToString("、")} 年" +
        "（设置 → 关于 → 更新法定假日 可手动更新）"
}
