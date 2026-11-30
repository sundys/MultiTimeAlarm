package com.example.multitimealarm.ui.timer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.multitimealarm.ui.TaskListItem
import com.example.multitimealarm.ui.components.PickerCell
import com.example.multitimealarm.ui.edit.NumberPickerColumn
import com.example.multitimealarm.util.LunarDateUtils
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val CREATE_DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy年M月d日")

/** 年份选择范围：今年起 11 年 */
private const val YEAR_COUNT = 11

/**
 * 标题、底部按钮、错误提示与垂直内边距占用的高度。
 * 正文区高度上限 = 弹窗可用高度 - 该预留值，保证按钮始终留在屏幕内。
 */
private val BODY_RESERVED_HEIGHT = 160.dp

/** 单行调节器（时 / 分 / 日等）的高度 */
private val PICKER_ROW_HEIGHT = 44.dp

/**
 * 新建 / 编辑倒计时任务。
 *
 * 日期默认按公历选择，打开「农历」后调节器切换为农历（年 / 月 / 日，含闰月），
 * 并同时显示换算后的公历日期；保存前校验：
 * - 所选日期真实存在（公历日期合法、农历小月没有三十、闰月必须与该农历年一致）
 * - 提醒时刻晚于当前时间
 *
 * [initial] 不为空时进入编辑模式，用任务现有数据预填。
 */
@Composable
fun CountdownCreateDialog(
    initial: TaskListItem? = null,
    onDismiss: () -> Unit,
    onConfirm: (name: String, dateEpochDay: Long, hour: Int, minute: Int, note: String) -> Unit,
) {
    val today = remember { LocalDate.now() }
    val todayLunar = remember(today) { LunarDateUtils.fromGregorian(today) }
    val defaultTime = remember { LocalTime.now().plusMinutes(5) }

    // 编辑模式：用任务现有的日期、时间、农历标记预填
    val initialDate = remember(initial) {
        initial?.data?.task?.dateEpochDay
            ?.let { runCatching { LocalDate.ofEpochDay(it) }.getOrNull() } ?: today
    }
    val initialLunar = remember(initialDate) { LunarDateUtils.fromGregorian(initialDate) }
    val initialTime = remember(initial) {
        initial?.data?.times?.minByOrNull { it.hour * 3600 + it.minute * 60 + it.second }
    }
    val initialIsLunar = remember(initial) {
        initial?.data?.task?.note?.startsWith("农历") == true
    }

    var name by remember { mutableStateOf(initial?.data?.task?.name.orEmpty()) }
    var hour by remember { mutableIntStateOf(initialTime?.hour ?: defaultTime.hour) }
    var minute by remember { mutableIntStateOf(initialTime?.minute ?: defaultTime.minute) }
    var lunarMode by remember { mutableStateOf(initialIsLunar) }
    var errorText by remember { mutableStateOf<String?>(null) }

    // 公历日期
    var gYear by remember { mutableIntStateOf(initialDate.year) }
    var gMonth by remember { mutableIntStateOf(initialDate.monthValue) }
    var gDay by remember { mutableIntStateOf(initialDate.dayOfMonth) }
    // 农历日期
    var lYear by remember { mutableIntStateOf(initialLunar.year) }
    var lMonth by remember { mutableIntStateOf(initialLunar.month) }
    var lDay by remember { mutableIntStateOf(initialLunar.day) }
    var leap by remember { mutableStateOf(initialLunar.leap) }

    // 编辑旧任务时年份可能早于今天，起点取两者较小值保证能定位到已选年份
    val gregorianYearBase = minOf(today.year, initialDate.year)
    val lunarYearBase = minOf(todayLunar.year, initialLunar.year)

    val gregorianMonthLength = remember(gYear, gMonth) { YearMonth.of(gYear, gMonth).lengthOfMonth() }
    LaunchedEffect(gregorianMonthLength) {
        if (gDay > gregorianMonthLength) gDay = gregorianMonthLength
    }
    val gregorianDate = remember(gYear, gMonth, gDay) {
        runCatching { LocalDate.of(gYear, gMonth, gDay) }.getOrNull()
    }

    // 农历相关计算（一年约 455 天逐日换算）只在农历模式下进行，避免公历模式打开弹窗时白算
    val leapMonthInYear = remember(lYear, lunarMode) {
        if (lunarMode) LunarDateUtils.leapMonthOf(lYear) else null
    }
    // 选中的月份不是该农历年的闰月时，闰月开关无效
    LaunchedEffect(lunarMode, lYear, lMonth) {
        if (leapMonthInYear != lMonth) leap = false
    }
    val lunarDate = remember(lYear, lMonth, lDay, leap, lunarMode) {
        if (!lunarMode) null
        else LunarDateUtils.toGregorian(LunarDateUtils.LunarDate(lYear, lMonth, lDay, leap))
    }

    val resolvedDate = if (lunarMode) lunarDate else gregorianDate
    val conversionText = if (lunarMode) {
        lunarDate?.let { "公历：${CREATE_DATE_FORMATTER.format(it)}" }
            ?: "该农历日期不存在，请重新选择"
    } else {
        gregorianDate?.let { "农历：${LunarDateUtils.textOf(LunarDateUtils.fromGregorian(it))}" }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            // 调节器改成单行后内容明显变矮：弹窗高度改为随内容自适应，
            // 只在内容超出屏幕时才把正文限制成可滚动，避免底部留出一大片空白
            val maxDialogHeight = maxHeight * 0.9f
            val bodyMaxHeight = (maxDialogHeight - BODY_RESERVED_HEIGHT).coerceAtLeast(120.dp)
            Surface(
                modifier = Modifier
                    .align(Alignment.Center)
                    .fillMaxWidth(0.94f)
                    .widthIn(max = 480.dp)
                    .heightIn(max = maxDialogHeight),
                shape = MaterialTheme.shapes.extraLarge,
                tonalElevation = 6.dp,
                color = MaterialTheme.colorScheme.surface,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                ) {
                    Text(
                        text = if (initial == null) "新建倒计时" else "编辑倒计时",
                        style = MaterialTheme.typography.headlineSmall,
                        modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = bodyMaxHeight)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it.take(30) },
                            label = { Text("任务名称") },
                            placeholder = { Text("例如：考试 / 生日 / 旅行") },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 12.dp),
                        )

                        // ============ 日期 ============
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "提醒日期",
                                style = MaterialTheme.typography.titleSmall,
                                modifier = Modifier.weight(1f),
                            )
                            Text("农历", style = MaterialTheme.typography.bodyMedium)
                            Spacer(Modifier.width(4.dp))
                            Switch(
                                checked = lunarMode,
                                onCheckedChange = { on ->
                                    if (on) {
                                        gregorianDate?.let {
                                            val lunar = LunarDateUtils.fromGregorian(it)
                                            lYear = lunar.year
                                            lMonth = lunar.month
                                            lDay = lunar.day
                                            leap = lunar.leap
                                        }
                                    } else {
                                        lunarDate?.let {
                                            gYear = it.year
                                            gMonth = it.monthValue
                                            gDay = it.dayOfMonth
                                        }
                                    }
                                    errorText = null
                                    lunarMode = on
                                },
                            )
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (lunarMode) {
                                PickerCell(label = "年", modifier = Modifier.weight(1f)) {
                                    NumberPickerColumn(
                                        value = (lYear - lunarYearBase).coerceIn(0, YEAR_COUNT - 1),
                                        count = YEAR_COUNT,
                                        onValueChange = { lYear = lunarYearBase + it },
                                        label = { (lunarYearBase + it).toString() },
                                        visibleRows = 1,
                                    )
                                }
                                PickerCell(label = "月", modifier = Modifier.weight(1f)) {
                                    NumberPickerColumn(
                                        value = lMonth - 1,
                                        count = 12,
                                        onValueChange = { lMonth = it + 1 },
                                        label = { LunarDateUtils.monthName(it + 1) },
                                        visibleRows = 1,
                                    )
                                }
                                PickerCell(label = "日", modifier = Modifier.weight(1f)) {
                                    NumberPickerColumn(
                                        value = lDay - 1,
                                        count = 30,
                                        onValueChange = { lDay = it + 1 },
                                        label = { "${it + 1}" },
                                        visibleRows = 1,
                                    )
                                }
                            } else {
                                PickerCell(label = "年", modifier = Modifier.weight(1f)) {
                                    NumberPickerColumn(
                                        value = (gYear - gregorianYearBase).coerceIn(0, YEAR_COUNT - 1),
                                        count = YEAR_COUNT,
                                        onValueChange = {
                                            gYear = gregorianYearBase + it
                                            errorText = null
                                        },
                                        label = { (gregorianYearBase + it).toString() },
                                        visibleRows = 1,
                                    )
                                }
                                PickerCell(label = "月", modifier = Modifier.weight(1f)) {
                                    NumberPickerColumn(
                                        value = gMonth - 1,
                                        count = 12,
                                        onValueChange = {
                                            gMonth = it + 1
                                            errorText = null
                                        },
                                        label = { "${it + 1}" },
                                        visibleRows = 1,
                                    )
                                }
                                PickerCell(label = "日", modifier = Modifier.weight(1f)) {
                                    NumberPickerColumn(
                                        value = (gDay - 1).coerceIn(0, gregorianMonthLength - 1),
                                        count = gregorianMonthLength,
                                        onValueChange = {
                                            gDay = it + 1
                                            errorText = null
                                        },
                                        label = { "${it + 1}" },
                                        visibleRows = 1,
                                    )
                                }
                            }
                        }

                        // 农历年存在闰月时，选中该月即可按闰月提醒
                        if (lunarMode && leapMonthInYear != null) {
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

                        if (conversionText != null) {
                            Text(
                                text = conversionText,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (resolvedDate == null) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 6.dp, start = 2.dp),
                            )
                        }

                        // ============ 时间 ============
                        Text(
                            text = "提醒时间",
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(top = 18.dp),
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp, bottom = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            PickerCell(label = "时", modifier = Modifier.weight(1f)) {
                                NumberPickerColumn(
                                    value = hour,
                                    count = 24,
                                    onValueChange = { hour = it },
                                    visibleRows = 1,
                                )
                            }
                            // 时与分之间的冒号，与数字行垂直居中
                            Box(
                                modifier = Modifier.height(PICKER_ROW_HEIGHT),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = ":",
                                    style = MaterialTheme.typography.headlineMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            PickerCell(label = "分", modifier = Modifier.weight(1f)) {
                                NumberPickerColumn(
                                    value = minute,
                                    count = 60,
                                    onValueChange = { minute = it },
                                    visibleRows = 1,
                                )
                            }
                        }
                    }

                    errorText?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp, bottom = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        OutlinedButton(
                            onClick = onDismiss,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                        ) {
                            Text("取消", style = MaterialTheme.typography.titleMedium)
                        }
                        Button(
                            onClick = {
                                val date = resolvedDate
                                if (date == null) {
                                    errorText = "所选日期不存在，请重新选择"
                                    return@Button
                                }
                                val target = date.atTime(hour, minute)
                                    .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                                if (target <= System.currentTimeMillis()) {
                                    errorText = "提醒时间需晚于当前时间"
                                    return@Button
                                }
                                val note = if (lunarMode) {
                                    "农历" + LunarDateUtils.textOf(
                                        LunarDateUtils.LunarDate(lYear, lMonth, lDay, leap)
                                    )
                                } else {
                                    ""
                                }
                                onConfirm(
                                    name.trim().ifBlank { "倒计时" },
                                    date.toEpochDay(),
                                    hour,
                                    minute,
                                    note,
                                )
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                        ) {
                            Text("保存", style = MaterialTheme.typography.titleMedium)
                        }
                    }
                }
            }
        }
    }
}
