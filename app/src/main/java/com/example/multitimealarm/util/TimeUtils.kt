package com.example.multitimealarm.util

import com.example.multitimealarm.data.AlarmTaskEntity
import com.example.multitimealarm.data.AlarmTimeEntity
import com.example.multitimealarm.data.IntervalUnit
import com.example.multitimealarm.data.TaskType
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Calendar

object TimeUtils {

    /** 默认贪睡间隔（分钟），任务未自定义时使用 */
    const val SNOOZE_MINUTES = 5L

    private val HHMM_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    private val MONTH_DAY_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("M月d日")

    /** 下次响铃时刻的 HH:mm（24 小时制） */
    fun formatHhmm(epochMillis: Long): String =
        HHMM_FORMATTER.format(LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneId.systemDefault()))

    /** 下次响铃时刻的「M月d日」 */
    fun formatMonthDay(epochMillis: Long): String =
        MONTH_DAY_FORMATTER.format(LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneId.systemDefault()))

    /**
     * 计算一个时间点的下一次触发时刻（毫秒）。已过期或不可触发时返回 null。
     *
     * - DAILY：今天 hour:minute，若已过则为明天
     * - WEEKLY：下一个选中的星期几的 hour:minute（最多向后看 7 天）
     * - MONTHLY：未来某个月的 monthDay 日的 hour:minute（该月无此日期则跳过，最多看 4 年）
     * - INTERVAL：以 hour:minute 为起始锚点，之后每 intervalMinutes 一次（持续循环，含跨天）
     * - ONCE：任务指定日期的 hour:minute，若已过则返回 null（不再触发）
     */
    fun nextTriggerAt(
        task: AlarmTaskEntity,
        time: AlarmTimeEntity,
        now: Long = System.currentTimeMillis(),
    ): Long? {
        if (!task.enabled || !time.enabled) return null
        // 备份/旧数据里可能有越界的日期或间隔值，任何计算异常都按"无下一次触发"处理，
        // 避免一个坏任务把整个列表 Flow 抛崩
        return runCatching {
            when (task.type) {
                TaskType.DAILY -> nextDaily(now, time)
                TaskType.WEEKLY -> nextWeekly(now, task.weekdaysMask, time)
                TaskType.MONTHLY -> nextMonthly(now, task, time)
                TaskType.INTERVAL -> nextInterval(now, task, time)
                TaskType.ONCE -> nextOnce(now, task.dateEpochDay, time)
            }
        }.getOrNull()
    }

    private fun calendarAt(now: Long, time: AlarmTimeEntity): Calendar =
        Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, time.hour)
            set(Calendar.MINUTE, time.minute)
            set(Calendar.SECOND, time.second)
            set(Calendar.MILLISECOND, 0)
        }

    private fun nextDaily(now: Long, time: AlarmTimeEntity): Long {
        val cal = calendarAt(now, time)
        if (cal.timeInMillis <= now) cal.add(Calendar.DAY_OF_YEAR, 1)
        return cal.timeInMillis
    }

    private fun nextWeekly(now: Long, weekdaysMask: Int, time: AlarmTimeEntity): Long? {
        if (weekdaysMask == 0) return null
        val cal = calendarAt(now, time)
        repeat(8) { // 从今天起最多看 7 天，共 8 个候选日
            val dayBit = weekdayBit(cal.get(Calendar.DAY_OF_WEEK))
            if (weekdaysMask and dayBit != 0 && cal.timeInMillis > now) {
                return cal.timeInMillis
            }
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return null
    }

    /** java.util.Calendar 的星期常量映射到掩码位：周一=bit0 … 周日=bit6 */
    fun weekdayBit(calendarDayOfWeek: Int): Int {
        // Calendar.SUNDAY=1 … SATURDAY=7；周一(2)->bit0，周日(1)->bit6
        val bitIndex = (calendarDayOfWeek + 5) % 7
        return 1 shl bitIndex
    }

    private fun nextMonthly(now: Long, task: AlarmTaskEntity, time: AlarmTimeEntity): Long? {
        val explicitDays = effectiveMonthlyDays(task)
        if (!task.monthLastDay && explicitDays.isEmpty()) return null
        val zone = ZoneId.systemDefault()
        val start = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(now), zone)
        var year = start.year
        var month = start.monthValue
        repeat(48) { // 最多向后看 4 年
            // 当月全部候选时刻中，取晚于 now 的最早一个；当月已全部过期则看下月
            val maxDay = YearMonth.of(year, month).lengthOfMonth()
            // 勾选"最后一天"时按每月实际天数取月末，否则用用户输入的日期（超出的日期自动跳过）
            val days = if (task.monthLastDay) listOf(maxDay) else explicitDays
            val upcoming = days
                .filter { it in 1..maxDay }
                .map { d ->
                    // 与其他类型一致，保留时间点的秒（此前固定为 0，导致每月闹钟设置到秒无效）
                    LocalDate.of(year, month, d).atTime(time.hour, time.minute, time.second)
                        .atZone(zone).toInstant().toEpochMilli()
                }
                .filter { it > now }
            if (upcoming.isNotEmpty()) return upcoming.min()
            month += 1
            if (month > 12) {
                month = 1
                year += 1
            }
        }
        return null
    }

    /** 每月生效日期集合：monthDays 优先，为空回退旧单日字段 */
    fun effectiveMonthlyDays(task: AlarmTaskEntity): List<Int> {
        val days = MonthDaysParser.fromStorageString(task.monthDays)
        return if (days.isNotEmpty()) days else listOf(task.monthDay).filter { it in 1..31 }
    }

    /**
     * 间隔循环的下一次触发。
     *
     * 以任务的开始日期（[AlarmTaskEntity.intervalStartEpochDay]，旧数据回退到创建日）为锚点，
     * 按所选的 分钟/小时/天/月 做**日历运算**：
     * - 天：加自然日，跨夏令时保持当地整点不变
     * - 月：`plusMonths` 按真实月份计算（1 月 31 日 + 1 月 = 2 月 28/29 日），
     *   每次都从锚点重新加，不会出现"2 月 28 日之后一直按 28 日"的漂移
     *
     * 锚点在将来时，第一次触发就是锚点当天的时间点；锚点已过则向后推进到下一个未来时刻。
     */
    private fun nextInterval(now: Long, task: AlarmTaskEntity, time: AlarmTimeEntity): Long? {
        val value = task.intervalValue
        if (value <= 0) return null
        val zone = ZoneId.systemDefault()
        val createdDate = Instant.ofEpochMilli(task.createdAt).atZone(zone).toLocalDate()
        val anchorDate = task.intervalStartEpochDay
            ?.let { runCatching { LocalDate.ofEpochDay(it) }.getOrNull() }
            ?: createdDate
        val anchor = anchorDate.atTime(time.hour, time.minute, time.second).atZone(zone)
        val anchorMillis = anchor.toInstant().toEpochMilli()
        if (anchorMillis > now) return anchorMillis

        val unit = task.intervalUnit
        val chrono = when (unit) {
            IntervalUnit.MINUTE -> ChronoUnit.MINUTES
            IntervalUnit.HOUR -> ChronoUnit.HOURS
            IntervalUnit.DAY -> ChronoUnit.DAYS
            IntervalUnit.MONTH -> ChronoUnit.MONTHS
        }
        val nowZoned = Instant.ofEpochMilli(now).atZone(zone)
        // 先估算周期数，再少量校正，避免锚点久远时逐周期累加
        var k = when (unit) {
            IntervalUnit.MINUTE -> ChronoUnit.MINUTES.between(anchor, nowZoned) / value
            IntervalUnit.HOUR -> ChronoUnit.HOURS.between(anchor, nowZoned) / value
            IntervalUnit.DAY -> ChronoUnit.DAYS.between(anchorDate, nowZoned.toLocalDate()) / value
            IntervalUnit.MONTH -> ChronoUnit.MONTHS.between(anchorDate, nowZoned.toLocalDate()) / value
        }
        if (k < 0) k = 0
        var candidate = anchor.plus(k * value, chrono)
        while (candidate.toInstant().toEpochMilli() <= now) {
            k += 1
            candidate = anchor.plus(k * value, chrono)
        }
        return candidate.toInstant().toEpochMilli()
    }

    private fun nextOnce(now: Long, dateEpochDay: Long?, time: AlarmTimeEntity): Long? {
        val epochDay = dateEpochDay ?: return null
        val date = LocalDate.ofEpochDay(epochDay)
        val cal = calendarAt(now, time).apply {
            set(date.year, date.monthValue - 1, date.dayOfMonth)
        }
        return if (cal.timeInMillis > now) cal.timeInMillis else null
    }

    /**
     * 一次性任务下某个时间点的绝对触发时刻（毫秒），忽略任务与时间点的 enabled 开关；
     * 未设置日期时返回 null。
     *
     * 重新开启已停止的单次闹钟时用它判断「日期 ≥ 今天、日期是今天时时间 > 当前时间」：
     * 已过去的时间点不能重新启用，一个未来时间点都不剩时应让用户编辑，而不是开启一个无效闹钟。
     */
    fun onceTriggerAt(task: AlarmTaskEntity, time: AlarmTimeEntity): Long? {
        val epochDay = task.dateEpochDay ?: return null
        return runCatching {
            val date = LocalDate.ofEpochDay(epochDay)
            val cal = Calendar.getInstance().apply {
                set(date.year, date.monthValue - 1, date.dayOfMonth, time.hour, time.minute, time.second)
                set(Calendar.MILLISECOND, 0)
            }
            cal.timeInMillis
        }.getOrNull()
    }
}
