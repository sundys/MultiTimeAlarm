package com.example.multitimealarm.util

import com.example.multitimealarm.data.AlarmTaskEntity
import com.example.multitimealarm.data.AlarmTimeEntity
import com.example.multitimealarm.data.HolidayCalendar
import com.example.multitimealarm.data.IntervalUnit
import com.example.multitimealarm.data.TaskType
import java.time.DayOfWeek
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

    /** 农历年循环最多向后看多少年（生日场景足够，避免异常值长时间空转） */
    private const val LUNAR_YEAR_LOOKAHEAD = 200

    /** 单步最多相隔多少个农历年 */
    private const val LUNAR_YEAR_MAX_STEP = 100

    /** 农历年上限：超出后农历换算表会越界 */
    private const val LUNAR_YEAR_MAX = 2199

    /** 轮班周期上限（天）：与备份里的间隔上限保持一致，防止异常值把日期推到溢出 */
    private const val SHIFT_MAX_STEP = 100_000

    /**
     * 排除规则（法定假日 / 周末）最多向后看多少天。
     *
     * 正常配置下最长的连续排除区间是春节 + 前后周末，不会超过 20 天；
     * 取一年是给数据异常（例如整年都被标成假日）留足余量，超出后回退到不套用排除规则的最近一次。
     */
    private const val EXCLUSION_LOOKAHEAD_DAYS = 370

    /**
     * 触发宽限窗口：计划时刻已经过去但不超过这个范围的，视为"正在触发"。
     *
     * 用于化解冷启动时的竞态——闹钟到点会把进程拉起来，`Application.onCreate` 的全量重排
     * 与 `AlarmReceiver` 同时运行；重排可能先把已过期的一次性时间点关掉，接收器随后读到
     * enabled=false 就会把这次触发丢掉。2 分钟足够覆盖查询与广播分发的耗时。
     */
    const val TRIGGER_GRACE_MS = 2 * 60_000L

    private val HHMM_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    private val MONTH_DAY_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("M月d日")
    private val YEAR_MONTH_DAY_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy年M月d日")

    /** 下次响铃时刻的 HH:mm（24 小时制） */
    fun formatHhmm(epochMillis: Long): String =
        HHMM_FORMATTER.format(LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneId.systemDefault()))

    /**
     * 时间戳对应的本地日期。
     *
     * 间隔循环的任务没有存开始日期时，调度会把「创建日」当锚点；
     * 编辑器与备份恢复也要用同一个换算，否则会出现"界面显示今天、实际按昨天触发"的偏差。
     */
    fun localDateOf(epochMillis: Long): LocalDate =
        Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()).toLocalDate()

    /** 下次响铃时刻的「M月d日」；不是今年时带上年份（生日等跨年提醒避免误读） */
    fun formatMonthDay(epochMillis: Long): String {
        val dateTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneId.systemDefault())
        return if (dateTime.year == LocalDate.now().year) {
            MONTH_DAY_FORMATTER.format(dateTime)
        } else {
            YEAR_MONTH_DAY_FORMATTER.format(dateTime)
        }
    }

    /** 周一到周日的单字标签，供星期选择器与文本格式化共用 */
    val WEEKDAY_SHORT_LABELS = listOf("一", "二", "三", "四", "五", "六", "日")

    /** 日期对应的星期文本，如「周一」「周日」（[LocalDate.dayOfWeek] 1=周一 … 7=周日） */
    fun weekdayText(date: LocalDate): String =
        "周" + WEEKDAY_SHORT_LABELS[date.dayOfWeek.value - 1]

    /**
     * 通知栏「下个闹钟」的文本：`12月4号 周五 15:30`；不是今年时带年份 `2027年10月7号 周四 13:15`。
     *
     * 用绝对日期而不是「明天 / 3 天后」：常驻通知可能跨天一直挂着，相对说法会过期，
     * 而「12月4号 周五 15:30」放多久都依然准确。
     */
    fun formatNextAlarmText(epochMillis: Long): String {
        val dateTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneId.systemDefault())
        val date = dateTime.toLocalDate()
        val yearPrefix = if (date.year == LocalDate.now().year) "" else "${date.year}年"
        return "$yearPrefix${date.monthValue}月${date.dayOfMonth}号 " +
            "${weekdayText(date)} ${HHMM_FORMATTER.format(dateTime)}"
    }

    /** 通知栏倒计时只显示 60 分钟以内的闹钟 */
    const val COUNTDOWN_WINDOW_MS = 60 * 60 * 1000L

    /**
     * 距离下次响铃的剩余时长文案：
     * - 小于 1 分钟：`即将响铃`
     * - 1～60 分钟：`30分后响铃`
     * - 超过 60 分钟或已过期：返回 null（通知栏不显示提示）
     */
    fun formatRemainingText(
        epochMillis: Long,
        now: Long = System.currentTimeMillis(),
    ): String? {
        val remain = epochMillis - now
        if (remain <= 0L || remain > COUNTDOWN_WINDOW_MS) return null
        if (remain < 60_000L) return "即将响铃"
        val minutes = remain / 60_000L
        return "${minutes}分后响铃"
    }

    /**
     * 计算一个时间点的下一次触发时刻（毫秒）。已过期或不可触发时返回 null。
     *
     * - DAILY：今天 hour:minute，若已过则为明天；开启排除规则时跳过法定假日 / 周末
     * - WEEKLY：下一个选中的星期几的 hour:minute（开启排除规则时会继续向后找）；补班日优先
     * - MONTHLY：未来某个月的 monthDay 日的 hour:minute（该月无此日期则跳过，最多看 4 年）
     * - INTERVAL：以 hour:minute 为起始锚点，之后每 intervalMinutes 一次（持续循环，含跨天）
     * - ONCE：任务指定日期的 hour:minute，若已过则返回 null（不再触发）
     *
     * [calendar] 是本地节假日数据；为空时（尚未同步）所有日期都按普通日期处理，
     * 不会因为网络异常导致闹钟静默不响。
     */
    fun nextTriggerAt(
        task: AlarmTaskEntity,
        time: AlarmTimeEntity,
        now: Long = System.currentTimeMillis(),
        calendar: HolidayCalendar = HolidayCalendar.EMPTY,
    ): Long? {
        if (!task.enabled || !time.enabled) return null
        // 备份/旧数据里可能有越界的日期或间隔值，任何计算异常都按"无下一次触发"处理，
        // 避免一个坏任务把整个列表 Flow 抛崩
        return runCatching {
            when (task.type) {
                TaskType.DAILY -> nextDaily(now, task, time, calendar)
                TaskType.WEEKLY -> nextWeekly(now, task, time, calendar)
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

    private fun nextDaily(
        now: Long,
        task: AlarmTaskEntity,
        time: AlarmTimeEntity,
        calendar: HolidayCalendar,
    ): Long? {
        // 每天都会命中，循环最多跑两轮就能返回；开启排除规则时会继续向后找第一个可响的日期
        return nextMatchingDay(now, task, time, calendar, EXCLUSION_LOOKAHEAD_DAYS) { true }
            // 数据异常（例如整年被标记为假日）时不静默停摆，回退到最近的普通日期
            ?: plainDaily(now, time)
    }

    private fun plainDaily(now: Long, time: AlarmTimeEntity): Long {
        val cal = calendarAt(now, time)
        if (cal.timeInMillis <= now) cal.add(Calendar.DAY_OF_YEAR, 1)
        return cal.timeInMillis
    }

    private fun nextWeekly(
        now: Long,
        task: AlarmTaskEntity,
        time: AlarmTimeEntity,
        calendar: HolidayCalendar,
    ): Long? {
        val mask = task.weekdaysMask
        if (mask == 0) return null
        // 补班日即使不是所选星期也要响（「补班日正常响铃」的语义），
        // 因此候选日 = 选中的星期几 ∪ 补班日，再交给排除规则过滤
        return nextMatchingDay(now, task, time, calendar, EXCLUSION_LOOKAHEAD_DAYS) { date ->
            mask and (1 shl (date.dayOfWeek.value - 1)) != 0 ||
                (task.ringOnMakeUpDays && calendar.isMakeUpWorkday(date))
        } ?: plainWeekly(now, mask, time)
    }

    private fun plainWeekly(now: Long, weekdaysMask: Int, time: AlarmTimeEntity): Long? {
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

    /**
     * 从今天起逐日向后找第一个既满足 [matches] 又没被排除规则跳过的触发时刻。
     *
     * 用 LocalDate 推进日期、用当前时区还原时刻，跨月 / 闰年都由日历处理，
     * 也不会因为夏令时（23/25 小时的一天）把整点算错。
     */
    private fun nextMatchingDay(
        now: Long,
        task: AlarmTaskEntity,
        time: AlarmTimeEntity,
        calendar: HolidayCalendar,
        maxDays: Int,
        matches: (LocalDate) -> Boolean,
    ): Long? {
        val zone = ZoneId.systemDefault()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        for (offset in 0..maxDays) {
            val date = today.plusDays(offset.toLong())
            val trigger = date.atTime(time.hour, time.minute, time.second)
                .atZone(zone).toInstant().toEpochMilli()
            if (trigger > now && matches(date) && dayAllowed(task, date, calendar)) {
                return trigger
            }
        }
        return null
    }

    /**
     * 该日期是否允许响铃（仅对 DAILY / WEEKLY 生效，其他类型忽略这些开关）。
     *
     * 优先级：补班日 > 法定假日 > 周末。补班日通常落在周末，开启「补班日正常响铃」时
     * 必须压过周末规则；法定假日与补班日在同一份数据里互斥，不会冲突。
     */
    fun dayAllowed(task: AlarmTaskEntity, date: LocalDate, calendar: HolidayCalendar): Boolean {
        if (task.ringOnMakeUpDays && calendar.isMakeUpWorkday(date)) return true
        if (task.skipHolidays && calendar.isHoliday(date)) return false
        val weekend = date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY
        if (task.skipWeekends && weekend) return false
        return true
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
     * 开始日期本身只是锚点、不触发提醒（与轮班一致）：首次提醒落在「锚点 + 1 个间隔」，
     * 锚点已过时按相位向后推进到下一个未来时刻。这样「每隔 90 天、今天开始」的下次提醒
     * 是 90 天后，列表显示的也始终是真正的下次提醒日，而不是开始日期当天。
     */
    private fun nextInterval(now: Long, task: AlarmTaskEntity, time: AlarmTimeEntity): Long? {
        val value = task.intervalValue
        if (value <= 0) return null
        val zone = ZoneId.systemDefault()
        val createdDate = Instant.ofEpochMilli(task.createdAt).atZone(zone).toLocalDate()
        val anchorDate = task.intervalStartEpochDay
            ?.let { runCatching { LocalDate.ofEpochDay(it) }.getOrNull() }
            ?: createdDate
        // 轮班：开始日期本身不是提醒日（首次提醒 = 开始日期 + N 天）
        if (task.intervalUnit == IntervalUnit.SHIFT) {
            return nextShift(now, value, anchorDate, time, zone)
        }
        val anchor = anchorDate.atTime(time.hour, time.minute, time.second).atZone(zone)

        val unit = task.intervalUnit
        if (unit == IntervalUnit.LUNAR_YEAR) {
            return nextLunarYearly(now, value, anchorDate, time, zone)
        }
        val chrono = when (unit) {
            IntervalUnit.MINUTE -> ChronoUnit.MINUTES
            IntervalUnit.HOUR -> ChronoUnit.HOURS
            IntervalUnit.DAY -> ChronoUnit.DAYS
            IntervalUnit.MONTH -> ChronoUnit.MONTHS
            IntervalUnit.LUNAR_YEAR -> return null
            IntervalUnit.SHIFT -> return null
        }
        val nowZoned = Instant.ofEpochMilli(now).atZone(zone)
        // 先估算周期数，再少量校正，避免锚点久远时逐周期累加
        var k = when (unit) {
            IntervalUnit.MINUTE -> ChronoUnit.MINUTES.between(anchor, nowZoned) / value
            IntervalUnit.HOUR -> ChronoUnit.HOURS.between(anchor, nowZoned) / value
            IntervalUnit.DAY -> ChronoUnit.DAYS.between(anchorDate, nowZoned.toLocalDate()) / value
            IntervalUnit.MONTH -> ChronoUnit.MONTHS.between(anchorDate, nowZoned.toLocalDate()) / value
            // 农历年、轮班在上面已单独处理，这里只为穷尽 when
            IntervalUnit.LUNAR_YEAR -> 0L
            IntervalUnit.SHIFT -> 0L
        }
        // 开始日期本身不提醒，周期数至少为 1（首次提醒 = 锚点 + 1 个间隔）
        if (k < 1) k = 1
        var candidate = anchor.plus(k * value, chrono)
        while (candidate.toInstant().toEpochMilli() <= now) {
            k += 1
            candidate = anchor.plus(k * value, chrono)
        }
        return candidate.toInstant().toEpochMilli()
    }

    /**
     * 轮班：从锚点（开始日期）起，每隔 [value] 天提醒一次，开始日期本身不提醒。
     *
     * 例如 12/3 开始、每隔 6 天：12/9、12/15、12/21 … 提醒（提醒日 = 开始日期 + k × value，k ≥ 1）。
     * 全部用 epochDay 做整数天运算，每月实际天数、跨月、闰年（2/29）都由日历自身处理，
     * 不受夏令时影响（不会因为 23/25 小时的一天而错位）。
     */
    private fun nextShift(
        now: Long,
        value: Long,
        anchorDate: LocalDate,
        time: AlarmTimeEntity,
        zone: ZoneId,
    ): Long? {
        val step = value.coerceIn(1L, SHIFT_MAX_STEP.toLong())
        val nowDate = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val elapsed = ChronoUnit.DAYS.between(anchorDate, nowDate)
        // 直接估算第几轮：第 k 个提醒日 = 开始日期 + k*step；k 至少为 1（开始日当天不提醒）
        var k = if (elapsed <= 0L) 1L else elapsed / step
        if (k < 1L) k = 1L
        // 今天正好是提醒日但时间已过时，顺延到下一轮；最多校正 3 次足够
        repeat(4) {
            val ringDate = anchorDate.plusDays(k * step)
            val trigger = ringDate.atTime(time.hour, time.minute, time.second)
                .atZone(zone).toInstant().toEpochMilli()
            if (trigger > now) return trigger
            k += 1
        }
        return null
    }


    /**
     * 农历年循环：从锚点日期的农历月日出发，每年农历同月同日提醒（生日等场景）。
     *
     * 锚点日期决定农历月日与闰月标记；[value] 是每隔几个农历年。
     * 与其它间隔单位一致，开始日期本身不提醒：首次提醒在锚点之后第 [value] 个农历年。
     * 该年没有所选闰月时按普通月，小月没有三十时取该月最后一天（见 [LunarDateUtils.yearlyOccurrence]）。
     */
    private fun nextLunarYearly(
        now: Long,
        value: Long,
        anchorDate: LocalDate,
        time: AlarmTimeEntity,
        zone: ZoneId,
    ): Long? {
        val anchorLunar = LunarDateUtils.fromGregorian(anchorDate)
        val step = value.coerceIn(1, LUNAR_YEAR_MAX_STEP.toLong()).toInt()
        // 开始日期所在农历年不提醒，从下一个（或下 N 个）农历年开始
        var year = anchorLunar.year + step
        repeat(LUNAR_YEAR_LOOKAHEAD) {
            if (year > LUNAR_YEAR_MAX) return null
            val date = LunarDateUtils.yearlyOccurrence(year, anchorLunar.month, anchorLunar.day, anchorLunar.leap)
            if (date != null) {
                val trigger = date.atTime(time.hour, time.minute, time.second)
                    .atZone(zone).toInstant().toEpochMilli()
                if (trigger > now) return trigger
            }
            year += step
        }
        return null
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

    /**
     * 计划触发时刻是否落在 [TRIGGER_GRACE_MS] 宽限窗口内（含正好到点的瞬间）。
     *
     * 只有一个方向：计划时刻可以略早于 now（系统分发/查库耗时），但不接受"还没到点"。
     */
    fun isWithinTriggerGrace(
        plannedAt: Long?,
        now: Long = System.currentTimeMillis(),
        graceMs: Long = TRIGGER_GRACE_MS,
    ): Boolean = plannedAt != null && now - plannedAt in 0..graceMs
}
