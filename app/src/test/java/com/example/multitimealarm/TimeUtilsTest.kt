package com.example.multitimealarm

import com.example.multitimealarm.data.AlarmTaskEntity
import com.example.multitimealarm.data.AlarmTimeEntity
import com.example.multitimealarm.data.IntervalUnit
import com.example.multitimealarm.data.TaskType
import com.example.multitimealarm.util.TimeUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.util.Calendar

class TimeUtilsTest {

    private fun at(year: Int, month1: Int, day: Int, hour: Int, minute: Int): Long =
        Calendar.getInstance().apply {
            clear()
            set(year, month1 - 1, day, hour, minute, 0)
        }.timeInMillis

    private fun task(
        type: TaskType,
        weekdaysMask: Int = 0,
        monthDay: Int = 0,
        monthDays: String = "",
        monthLastDay: Boolean = false,
        intervalMinutes: Long = 0,
        intervalValue: Long = intervalMinutes,
        intervalUnit: IntervalUnit = IntervalUnit.MINUTE,
        intervalStartEpochDay: Long? = null,
        dateEpochDay: Long? = null,
        skipHolidays: Boolean = false,
        skipWeekends: Boolean = false,
        ringOnMakeUpDays: Boolean = false,
        enabled: Boolean = true,
        createdAt: Long = at(2026, 8, 29, 8, 0),
    ) = AlarmTaskEntity(
        id = 1, name = "t", type = type,
        weekdaysMask = weekdaysMask, monthDay = monthDay, monthDays = monthDays,
        monthLastDay = monthLastDay,
        intervalMinutes = intervalMinutes, intervalValue = intervalValue, intervalUnit = intervalUnit,
        intervalStartEpochDay = intervalStartEpochDay,
        dateEpochDay = dateEpochDay,
        skipHolidays = skipHolidays,
        skipWeekends = skipWeekends,
        ringOnMakeUpDays = ringOnMakeUpDays,
        enabled = enabled, createdAt = createdAt,
    )

    /** 手工构造一份节假日视图：放假日期 + 补班日期 */
    private fun holidayCalendar(
        holidays: List<LocalDate> = emptyList(),
        makeUps: List<LocalDate> = emptyList(),
    ) = com.example.multitimealarm.data.HolidayCalendar(
        holidays = holidays.map { it.toEpochDay() }.toSet(),
        makeUpWorkdays = makeUps.map { it.toEpochDay() }.toSet(),
    )

    private fun time(hour: Int, minute: Int, enabled: Boolean = true) =
        AlarmTimeEntity(id = 1, taskId = 1, hour = hour, minute = minute, enabled = enabled)

    private fun time(hour: Int, minute: Int, second: Int) =
        AlarmTimeEntity(id = 1, taskId = 1, hour = hour, minute = minute, second = second)

    // 一.1 单次闹钟：设定某天特定时间响一次
    @Test
    fun `once fires at given date and time`() {
        val t = task(TaskType.ONCE, dateEpochDay = LocalDate.of(2026, 8, 29).toEpochDay())
        val next = TimeUtils.nextTriggerAt(t, time(15, 30), now = at(2026, 8, 29, 10, 0))
        assertEquals(at(2026, 8, 29, 15, 30), next)
    }

    @Test
    fun `once in the past returns null`() {
        val t = task(TaskType.ONCE, dateEpochDay = LocalDate.of(2026, 8, 28).toEpochDay())
        val next = TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 8, 29, 10, 0))
        assertNull(next)
    }

    // 一.2 重新开启已停止的单次闹钟：按「日期 + 时间」判断是否还有未来触发时刻
    @Test
    fun `onceTriggerAt returns absolute time on the task date`() {
        val t = task(TaskType.ONCE, dateEpochDay = LocalDate.of(2026, 8, 29).toEpochDay())
        assertEquals(at(2026, 8, 29, 15, 30), TimeUtils.onceTriggerAt(t, time(15, 30)))
    }

    @Test
    fun `onceTriggerAt ignores disabled flags`() {
        val t = task(TaskType.ONCE, dateEpochDay = LocalDate.of(2026, 8, 30).toEpochDay(), enabled = false)
        assertEquals(
            at(2026, 8, 30, 8, 0),
            TimeUtils.onceTriggerAt(t, time(8, 0, enabled = false)),
        )
    }

    @Test
    fun `onceTriggerAt without date returns null`() {
        val t = task(TaskType.ONCE, dateEpochDay = null)
        assertNull(TimeUtils.onceTriggerAt(t, time(8, 0)))
    }

    // 备份/损坏数据里的越界日期不能把列表计算抛崩：统一按"无触发时刻"处理
    @Test
    fun `out of range epoch day returns null instead of throwing`() {
        for (bad in listOf(Long.MIN_VALUE, Long.MAX_VALUE)) {
            val t = task(TaskType.ONCE, dateEpochDay = bad)
            assertNull(TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 8, 29, 10, 0)))
            assertNull(TimeUtils.onceTriggerAt(t, time(8, 0)))
        }
    }

    // 二.1 每日提醒
    @Test
    fun `daily later today`() {
        val t = task(TaskType.DAILY)
        assertEquals(
            at(2026, 8, 29, 12, 0),
            TimeUtils.nextTriggerAt(t, time(12, 0), now = at(2026, 8, 29, 10, 0)),
        )
    }

    @Test
    fun `daily rolls to tomorrow`() {
        val t = task(TaskType.DAILY)
        assertEquals(
            at(2026, 8, 30, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 8, 29, 10, 0)),
        )
    }

    // 一.2 重复闹钟：按星期循环
    @Test
    fun `weekly picks next selected weekday`() {
        // 2026-08-29 是周六；只选周一 -> 下一次是 2026-08-31
        val monday = TimeUtils.weekdayBit(Calendar.MONDAY)
        val t = task(TaskType.WEEKLY, weekdaysMask = monday)
        assertEquals(
            at(2026, 8, 31, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 8, 29, 10, 0)),
        )
    }

    @Test
    fun `weekly workdays skip weekend`() {
        // 周五 2026-08-28 18:00 之后，下一次工作日是周一 2026-08-31
        val t = task(TaskType.WEEKLY, weekdaysMask = AlarmTaskEntity.MASK_WEEKDAYS)
        assertEquals(
            at(2026, 8, 31, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 8, 28, 18, 0)),
        )
    }

    @Test
    fun `weekly every day equals daily`() {
        val t = task(TaskType.WEEKLY, weekdaysMask = AlarmTaskEntity.MASK_EVERY_DAY)
        assertEquals(
            at(2026, 8, 30, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 8, 29, 10, 0)),
        )
    }

    @Test
    fun `weekly same day later time still today`() {
        // 周六 10:00 -> 选周六、时间 20:00 -> 今天 20:00
        val t = task(TaskType.WEEKLY, weekdaysMask = TimeUtils.weekdayBit(Calendar.SATURDAY))
        assertEquals(
            at(2026, 8, 29, 20, 0),
            TimeUtils.nextTriggerAt(t, time(20, 0), now = at(2026, 8, 29, 10, 0)),
        )
    }

    // 二.2 每月循环
    @Test
    fun `monthly next month when day passed`() {
        val t = task(TaskType.MONTHLY, monthDays = "1")
        assertEquals(
            at(2026, 9, 1, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 8, 29, 10, 0)),
        )
    }

    @Test
    fun `monthly skips months without the day`() {
        // 2月1日之后设每月31日：1月31日已过、2月无31日 -> 3月31日
        val t = task(TaskType.MONTHLY, monthDays = "31")
        assertEquals(
            at(2026, 3, 31, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 2, 1, 10, 0)),
        )
    }

    // 每月多日期
    @Test
    fun `monthly multi days picks earliest upcoming in current month`() {
        // 今天 8/29 10:00，日期 1,3,9,25 -> 9/1 为下月第一个
        val t = task(TaskType.MONTHLY, monthDays = "1,3,9,25")
        assertEquals(
            at(2026, 9, 1, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 8, 29, 10, 0)),
        )
    }

    @Test
    fun `monthly multi days later this month first`() {
        // 今天 8/29，日期 30,31 -> 8/30 08:00
        val t = task(TaskType.MONTHLY, monthDays = "30,31")
        assertEquals(
            at(2026, 8, 30, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 8, 29, 10, 0)),
        )
    }

    @Test
    fun `monthly multi days rolls to next month after all passed`() {
        // 今天 8/29 之后设 1,3 -> 下月 9/1
        val t = task(TaskType.MONTHLY, monthDays = "1,3")
        assertEquals(
            at(2026, 9, 1, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 8, 29, 23, 0)),
        )
    }

    @Test
    fun `monthly multi days triggered today rolls to next selected day`() {
        // 今天 8/29 13:41 已过，日期 12,4,8,21-26 排序后最近的是 9/21（8/29 当天无更早未过期日）
        val t = task(TaskType.MONTHLY, monthDays = "21-26,12,4,8")
        // 8/29 13:41 之后：8 月剩余 29-31 均不在集合中，下一个是 9/21 13:41
        assertEquals(
            at(2026, 9, 4, 13, 41),
            TimeUtils.nextTriggerAt(t, time(13, 41), now = at(2026, 8, 29, 13, 41)),
        )
    }

    @Test
    fun `monthly multi days same day later time still valid`() {
        // 今天 8/29 10:00，日期集合含 29 且时间为 13:41 -> 今天 13:41 仍有效
        val t = task(TaskType.MONTHLY, monthDays = "29,15")
        assertEquals(
            at(2026, 8, 29, 13, 41),
            TimeUtils.nextTriggerAt(t, time(13, 41), now = at(2026, 8, 29, 10, 0)),
        )
    }

    @Test
    fun `monthly falls back to single monthDay when monthDays empty`() {
        val t = task(TaskType.MONTHLY, monthDay = 1)
        assertEquals(
            at(2026, 9, 1, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 8, 29, 10, 0)),
        )
    }

    // 二.3 间隔循环
    @Test
    fun `interval every 2 hours from anchor`() {
        val t = task(TaskType.INTERVAL, intervalMinutes = 120)
        // 起始 08:00，现在 10:30 -> 12:00
        assertEquals(
            at(2026, 8, 29, 12, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 8, 29, 10, 30)),
        )
    }

    @Test
    fun `interval before anchor starts after one interval`() {
        val t = task(TaskType.INTERVAL, intervalMinutes = 120)
        // 起始时间 08:00 只是锚点，本身不提醒：首次提醒 10:00
        assertEquals(
            at(2026, 8, 29, 10, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 8, 29, 7, 30)),
        )
    }

    @Test
    fun `interval crosses midnight`() {
        val t = task(TaskType.INTERVAL, intervalMinutes = 120)
        // 08:00 起、每 2 小时，23:50 时的下一次是次日 00:00
        assertEquals(
            at(2026, 8, 30, 0, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 8, 29, 23, 50)),
        )
    }

    // 开关与配置校验
    @Test
    fun `disabled task returns null`() {
        val t = task(TaskType.DAILY, enabled = false)
        assertNull(TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 8, 29, 10, 0)))
    }

    @Test
    fun `disabled time returns null`() {
        val t = task(TaskType.DAILY)
        assertNull(TimeUtils.nextTriggerAt(t, time(8, 0, enabled = false), now = at(2026, 8, 29, 10, 0)))
    }

    @Test
    fun `weekly with no selected day returns null`() {
        val t = task(TaskType.WEEKLY, weekdaysMask = 0)
        assertNull(TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 8, 29, 10, 0)))
    }

    @Test
    fun `interval with zero interval returns null`() {
        val t = task(TaskType.INTERVAL, intervalMinutes = 0)
        assertNull(TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 8, 29, 10, 0)))
    }

    @Test
    fun `formatHhmm pads hour and minute to two digits`() {
        assertEquals("08:05", TimeUtils.formatHhmm(at(2026, 8, 20, 8, 5)))
    }

    @Test
    fun `formatHhmm keeps 24 hour clock in the evening`() {
        assertEquals("23:59", TimeUtils.formatHhmm(at(2026, 8, 20, 23, 59)))
    }

    @Test
    fun `formatMonthDay prints month and day without padding`() {
        assertEquals("8月20日", TimeUtils.formatMonthDay(at(2026, 8, 20, 8, 5)))
        assertEquals("12月3日", TimeUtils.formatMonthDay(at(2026, 12, 3, 0, 0)))
    }

    @Test
    fun `weekdayText uses chinese week names`() {
        // 2026-12-01 是周二，12-04 周五，12-06 周日
        assertEquals("周二", TimeUtils.weekdayText(LocalDate.of(2026, 12, 1)))
        assertEquals("周五", TimeUtils.weekdayText(LocalDate.of(2026, 12, 4)))
        assertEquals("周日", TimeUtils.weekdayText(LocalDate.of(2026, 12, 6)))
    }

    // 通知栏「下个闹钟」的文本：日期不补零、时间补零、带星期
    @Test
    fun `formatNextAlarmText prints month day weekday and padded time`() {
        val year = LocalDate.now().year
        val dec4 = LocalDate.of(year, 12, 4)
        assertEquals(
            "12月4号 ${TimeUtils.weekdayText(dec4)} 15:30",
            TimeUtils.formatNextAlarmText(at(year, 12, 4, 15, 30)),
        )
        assertEquals(
            "12月1号 ${TimeUtils.weekdayText(LocalDate.of(year, 12, 1))} 08:05",
            TimeUtils.formatNextAlarmText(at(year, 12, 1, 8, 5)),
        )
    }

    // 跨年的下个闹钟必须带年份，否则「10月7号」会被误读成今年
    @Test
    fun `formatNextAlarmText adds year for dates outside the current year`() {
        val target = LocalDate.of(LocalDate.now().year + 1, 3, 9)
        val millis = target.atTime(8, 5)
            .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        assertEquals(
            "${target.year}年3月9号 ${TimeUtils.weekdayText(target)} 08:05",
            TimeUtils.formatNextAlarmText(millis),
        )
    }

    @Test
    fun `formatRemainingText shows minutes within 60 minutes`() {
        val now = 1_700_000_000_000L
        assertEquals("30分后响铃", TimeUtils.formatRemainingText(now + 30 * 60_000L, now))
        assertEquals("60分后响铃", TimeUtils.formatRemainingText(now + 60 * 60_000L, now))
        assertEquals("1分后响铃", TimeUtils.formatRemainingText(now + 60_000L, now))
        // 不足 1 分钟显示「即将响铃」
        assertEquals("即将响铃", TimeUtils.formatRemainingText(now + 59_999L, now))
        assertEquals("即将响铃", TimeUtils.formatRemainingText(now + 1L, now))
    }

    @Test
    fun `formatRemainingText is hidden beyond 60 minutes and when expired`() {
        val now = 1_700_000_000_000L
        assertNull(TimeUtils.formatRemainingText(now + 60 * 60_000L + 1, now))
        assertNull(TimeUtils.formatRemainingText(now + 24 * 3_600_000L, now))
        assertNull(TimeUtils.formatRemainingText(now, now))
        assertNull(TimeUtils.formatRemainingText(now - 1, now))
    }

    @Test
    fun `monthly keeps the seconds of the time point`() {
        val t = task(TaskType.MONTHLY, monthDays = "1")
        val trigger = TimeUtils.nextTriggerAt(t, time(8, 0, 30), now = at(2026, 8, 20, 10, 0))
        assertNotNull(trigger)
        // 秒必须保留，而不是被截断到整分
        assertEquals(30_000L, trigger!! % 60_000L)
    }

    @Test
    fun `interval in days crosses month boundary`() {
        val t = task(
            TaskType.INTERVAL, intervalValue = 2, intervalUnit = IntervalUnit.DAY,
            createdAt = at(2026, 8, 29, 8, 0),
        )
        assertEquals(
            at(2026, 8, 31, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 8, 29, 9, 0)),
        )
        assertEquals(
            at(2026, 9, 2, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 8, 31, 9, 0)),
        )
    }

    @Test
    fun `interval in months uses real calendar months without drift`() {
        val t = task(
            TaskType.INTERVAL, intervalValue = 1, intervalUnit = IntervalUnit.MONTH,
            createdAt = at(2026, 1, 31, 8, 0),
        )
        // 1 月 31 日 + 1 个月 = 2 月 28 日（2026 非闰年）
        assertEquals(
            at(2026, 2, 28, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 2, 1, 0, 0)),
        )
        // 每次都从锚点重算，2 月之后应回到 3 月 31 日，而不是漂移成 28 日
        assertEquals(
            at(2026, 3, 31, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 2, 28, 9, 0)),
        )
    }

    // 一.7 间隔循环的开始日期：只是锚点，开始日期本身不提醒
    @Test
    fun `interval starts from the chosen start date`() {
        val start = LocalDate.of(2026, 9, 5)
        val t = task(
            TaskType.INTERVAL, intervalValue = 2, intervalUnit = IntervalUnit.DAY,
            intervalStartEpochDay = start.toEpochDay(),
            createdAt = at(2026, 8, 29, 8, 0),
        )
        // 开始日期还没到：开始日期本身不提醒，第一次提醒是开始日期 + 2 天
        assertEquals(
            at(2026, 9, 7, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 8, 29, 10, 0)),
        )
        // 开始日期当天的时间已过，下一次仍是开始日期 + 2 天
        assertEquals(
            at(2026, 9, 7, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 9, 5, 9, 0)),
        )
    }

    // 用户报的场景：每隔 90 天、今天开始，下次提醒应是 90 天后，而不是今天
    @Test
    fun `interval starting today rings one interval later`() {
        val today = LocalDate.of(2026, 12, 15)
        val now = at(2026, 12, 15, 10, 0)
        // 开始时间在今天晚些时候：开始日期本身不提醒，仍然顺延一个间隔
        val expected = at(2027, 3, 15, 20, 0)
        val cases = listOf(
            "90 天" to task(
                TaskType.INTERVAL, intervalValue = 90, intervalUnit = IntervalUnit.DAY,
                intervalStartEpochDay = today.toEpochDay(),
            ),
            "3 个月" to task(
                TaskType.INTERVAL, intervalValue = 3, intervalUnit = IntervalUnit.MONTH,
                intervalStartEpochDay = today.toEpochDay(),
            ),
            "90 天轮班" to task(
                TaskType.INTERVAL, intervalValue = 90, intervalUnit = IntervalUnit.SHIFT,
                intervalStartEpochDay = today.toEpochDay(),
            ),
        )
        cases.forEach { (label, t) ->
            assertEquals(
                "$label：开始日期今天也不在当天提醒",
                expected,
                TimeUtils.nextTriggerAt(t, time(20, 0), now = now),
            )
        }
        // 开始时间已过（今天 08:00）：下一次同样是 90 天后的 08:00
        val day = task(
            TaskType.INTERVAL, intervalValue = 90, intervalUnit = IntervalUnit.DAY,
            intervalStartEpochDay = today.toEpochDay(),
        )
        assertEquals(
            at(2027, 3, 15, 8, 0),
            TimeUtils.nextTriggerAt(day, time(8, 0), now = now),
        )
    }

    // 其它间隔单位同样：开始日期本身不提醒，首次提醒落在锚点 + 1 个间隔
    @Test
    fun `interval units all skip the start date`() {
        val today = LocalDate.of(2026, 12, 15)
        val start = today.toEpochDay()
        val now = at(2026, 12, 15, 10, 0)
        val t = time(20, 0)

        assertEquals(
            "分钟：20:00 起每隔 30 分钟，首次是 20:30",
            at(2026, 12, 15, 20, 30),
            TimeUtils.nextTriggerAt(
                task(
                    TaskType.INTERVAL, intervalValue = 30, intervalUnit = IntervalUnit.MINUTE,
                    intervalStartEpochDay = start,
                ),
                t, now,
            ),
        )
        assertEquals(
            "小时：20:00 起每隔 5 小时，首次是次日 01:00",
            at(2026, 12, 16, 1, 0),
            TimeUtils.nextTriggerAt(
                task(
                    TaskType.INTERVAL, intervalValue = 5, intervalUnit = IntervalUnit.HOUR,
                    intervalStartEpochDay = start,
                ),
                t, now,
            ),
        )
        // 农历年单位依赖 Android ICU（JVM 单测不可用），只验证它不会退化成今天触发
        val lunarNext = TimeUtils.nextTriggerAt(
            task(
                TaskType.INTERVAL, intervalValue = 1, intervalUnit = IntervalUnit.LUNAR_YEAR,
                intervalStartEpochDay = start,
            ),
            t, now,
        )
        if (lunarNext != null) {
            assertTrue("农历年：不能落在开始日期当天", lunarNext > at(2026, 12, 15, 23, 59))
        }
    }

    @Test
    fun `interval start date in the past advances to the next future slot`() {
        val t = task(
            TaskType.INTERVAL, intervalValue = 7, intervalUnit = IntervalUnit.DAY,
            intervalStartEpochDay = LocalDate.of(2026, 8, 1).toEpochDay(),
            createdAt = at(2026, 8, 29, 8, 0),
        )
        // 8 月 1 日起每 7 天：8/29 08:00 已过，下一次是 9/5
        assertEquals(
            at(2026, 9, 5, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 8, 29, 10, 0)),
        )
    }

    @Test
    fun `interval without start date falls back to created date`() {
        val t = task(
            TaskType.INTERVAL, intervalValue = 2, intervalUnit = IntervalUnit.DAY,
            createdAt = at(2026, 8, 29, 8, 0),
        )
        assertEquals(
            at(2026, 8, 31, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 8, 29, 10, 0)),
        )
    }

    // 一.8 轮班：从开始日期起每隔 N 天提醒一次（开始日期本身不提醒）
    @Test
    fun `shift rings every n days after the start date`() {
        val t = task(
            TaskType.INTERVAL, intervalValue = 3, intervalUnit = IntervalUnit.SHIFT,
            intervalStartEpochDay = LocalDate.of(2026, 12, 1).toEpochDay(),
            createdAt = at(2026, 11, 1, 8, 0),
        )
        // 12/1 开始、每隔 3 天：12/4、12/7、12/10 …
        assertEquals(
            at(2026, 12, 4, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 12, 1, 8, 0)),
        )
        assertEquals(
            at(2026, 12, 7, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 12, 4, 9, 0)),
        )
        // 距离下一次还有一天时，仍然指向同一个提醒日，不会提前
        assertEquals(
            at(2026, 12, 7, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 12, 6, 9, 0)),
        )
    }

    @Test
    fun `shift follows real month lengths and leap february`() {
        val crossMonth = task(
            TaskType.INTERVAL, intervalValue = 3, intervalUnit = IntervalUnit.SHIFT,
            intervalStartEpochDay = LocalDate.of(2026, 1, 30).toEpochDay(),
        )
        // 1/30 起每隔 3 天 → 2/2（1 月只有 31 天）
        assertEquals(
            at(2026, 2, 2, 8, 0),
            TimeUtils.nextTriggerAt(crossMonth, time(8, 0), now = at(2026, 1, 30, 8, 0)),
        )
        val leap = task(
            TaskType.INTERVAL, intervalValue = 3, intervalUnit = IntervalUnit.SHIFT,
            intervalStartEpochDay = LocalDate.of(2028, 2, 27).toEpochDay(),
        )
        // 闰年 2/27 起每隔 3 天 → 3/1（2/29 存在）
        assertEquals(
            at(2028, 3, 1, 8, 0),
            TimeUtils.nextTriggerAt(leap, time(8, 0), now = at(2028, 2, 27, 8, 0)),
        )
        // 3/1 当天的时间已过 → 下一次 3/4
        assertEquals(
            at(2028, 3, 4, 8, 0),
            TimeUtils.nextTriggerAt(leap, time(8, 0), now = at(2028, 3, 1, 9, 0)),
        )
    }

    @Test
    fun `shift of one day rings every day from the day after the start date`() {
        val t = task(
            TaskType.INTERVAL, intervalValue = 1, intervalUnit = IntervalUnit.SHIFT,
            intervalStartEpochDay = LocalDate.of(2026, 12, 1).toEpochDay(),
        )
        // 开始日当天不提醒，第一次是隔 1 天后的 12/2
        assertEquals(
            at(2026, 12, 2, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 11, 30, 9, 0)),
        )
        assertEquals(
            at(2026, 12, 3, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 12, 2, 9, 0)),
        )
    }

    @Test
    fun `monthly last day follows actual month length`() {
        val t = task(TaskType.MONTHLY, monthLastDay = true)
        assertEquals(
            at(2026, 2, 28, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 2, 1, 0, 0)),
        )
        assertEquals(
            at(2026, 3, 31, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 2, 28, 9, 0)),
        )
        // 闰年 2 月为 29 日
        assertEquals(
            at(2028, 2, 29, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2028, 2, 1, 0, 0)),
        )
    }

    // 一.9 无效配置必须返回 null —— 调度层据此关闭任务，避免"开关开着却永不响"的无效闹钟
    @Test
    fun `invalid configurations never produce a next trigger`() {
        val now = at(2026, 12, 1, 10, 0)
        assertNull(
            "星期掩码为空",
            TimeUtils.nextTriggerAt(task(TaskType.WEEKLY, weekdaysMask = 0), time(8, 0), now),
        )
        assertNull(
            "每月没有任何日期",
            TimeUtils.nextTriggerAt(
                task(TaskType.MONTHLY, monthDays = "", monthDay = 0), time(8, 0), now,
            ),
        )
        assertNull(
            "间隔值为 0",
            TimeUtils.nextTriggerAt(task(TaskType.INTERVAL, intervalValue = 0), time(8, 0), now),
        )
        assertNull(
            "轮班间隔值为 0",
            TimeUtils.nextTriggerAt(
                task(TaskType.INTERVAL, intervalValue = 0, intervalUnit = IntervalUnit.SHIFT),
                time(8, 0), now,
            ),
        )
        assertNull(
            "单次没有日期",
            TimeUtils.nextTriggerAt(task(TaskType.ONCE, dateEpochDay = null), time(8, 0), now),
        )
        assertNull(
            "单次日期已过",
            TimeUtils.nextTriggerAt(
                task(TaskType.ONCE, dateEpochDay = LocalDate.of(2026, 11, 30).toEpochDay()),
                time(8, 0), now,
            ),
        )
        assertNull(
            "任务已关闭",
            TimeUtils.nextTriggerAt(task(TaskType.DAILY, enabled = false), time(8, 0), now),
        )
        assertNull(
            "时间点已关闭",
            TimeUtils.nextTriggerAt(task(TaskType.DAILY), time(8, 0, enabled = false), now),
        )
    }

    // 反过来：所有合法配置都必须给出未来的触发时刻，否则保存下来的就是无效闹钟
    @Test
    fun `every valid configuration yields a future trigger`() {
        val now = at(2026, 12, 1, 10, 0)
        val configs = listOf(
            task(TaskType.DAILY),
            task(TaskType.WEEKLY, weekdaysMask = AlarmTaskEntity.MASK_EVERY_DAY),
            task(TaskType.WEEKLY, weekdaysMask = AlarmTaskEntity.MASK_WEEKDAYS),
            task(TaskType.MONTHLY, monthDays = "1,15"),
            task(TaskType.MONTHLY, monthLastDay = true),
            task(TaskType.INTERVAL, intervalValue = 5, intervalUnit = IntervalUnit.MINUTE),
            task(TaskType.INTERVAL, intervalValue = 3, intervalUnit = IntervalUnit.HOUR),
            task(TaskType.INTERVAL, intervalValue = 2, intervalUnit = IntervalUnit.DAY),
            task(TaskType.INTERVAL, intervalValue = 2, intervalUnit = IntervalUnit.MONTH),
            task(TaskType.INTERVAL, intervalValue = 3, intervalUnit = IntervalUnit.SHIFT),
            task(TaskType.ONCE, dateEpochDay = LocalDate.of(2026, 12, 5).toEpochDay()),
        )
        configs.forEach { config ->
            val label = "${config.type}/${config.intervalUnit}"
            val next = TimeUtils.nextTriggerAt(config, time(8, 0), now)
            assertNotNull("$label 应该能算出下次响铃", next)
            assertTrue("$label 的下次响铃必须晚于当前时间", next!! > now)
        }
    }

    @Test
    fun `interval anchor far in the past keeps the original phase`() {
        val start = LocalDate.of(2020, 1, 1)
        val t = task(
            TaskType.INTERVAL, intervalValue = 7, intervalUnit = IntervalUnit.DAY,
            intervalStartEpochDay = start.toEpochDay(),
        )
        val next = TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 12, 1, 10, 0))
        assertNotNull(next)
        val date = java.time.Instant.ofEpochMilli(next!!)
            .atZone(java.time.ZoneId.systemDefault()).toLocalDate()
        assertTrue(date.isAfter(LocalDate.of(2026, 12, 1)))
        // 仍落在 2020-01-01 起每 7 天的相位上
        assertEquals(0L, java.time.temporal.ChronoUnit.DAYS.between(start, date) % 7)
    }

    @Test
    fun `shift every six days starting today rings six days later`() {
        // 用户报的场景：12/3 开始、每隔 6 天 → 12/9、12/15、12/21
        val start = LocalDate.of(2026, 12, 3)
        val t = task(
            TaskType.INTERVAL, intervalValue = 6, intervalUnit = IntervalUnit.SHIFT,
            intervalStartEpochDay = start.toEpochDay(),
        )
        assertEquals(
            "首次提醒应在开始日期 6 天之后",
            at(2026, 12, 9, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 12, 3, 9, 0)),
        )
        // 间隔中途（12/5）查询，仍然指向 12/9，不会提前到 12/8
        assertEquals(
            at(2026, 12, 9, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 12, 5, 9, 0)),
        )
        // 12/9 响过之后，下一次是再隔 6 天的 12/15
        assertEquals(
            at(2026, 12, 15, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 12, 9, 9, 0)),
        )
        // 依此类推 12/21
        assertEquals(
            at(2026, 12, 21, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 12, 15, 9, 0)),
        )
    }

    @Test
    fun `shift uses created date when start date is missing`() {
        // 旧备份 / 旧数据没有开始日期时，锚点是创建日——编辑器也必须显示同一个日期
        val t = task(
            TaskType.INTERVAL, intervalValue = 6, intervalUnit = IntervalUnit.SHIFT,
            intervalStartEpochDay = null,
            createdAt = at(2026, 12, 2, 23, 50),
        )
        val next = TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 12, 3, 9, 0))
        assertEquals(at(2026, 12, 8, 8, 0), next)
    }

    // 二.4 排除规则：法定假日 / 周末 / 补班（仅每天与按星期生效）
    @Test
    fun `daily skips weekend when weekend skip is on`() {
        // 2026-08-28 周五 18:00，下一次 8:00 落在周六 → 跳过周末后为周一 8/31
        val t = task(TaskType.DAILY, skipWeekends = true)
        assertEquals(
            at(2026, 8, 31, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 8, 28, 18, 0)),
        )
    }

    @Test
    fun `daily skips public holidays and weekends together`() {
        val cal = holidayCalendar(
            holidays = listOf(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 2)),
        )
        val t = task(TaskType.DAILY, skipHolidays = true, skipWeekends = true)
        // 9/30 周三 18:00 → 10/1、10/2 放假，10/3、10/4 周末 → 10/5 周一
        assertEquals(
            at(2026, 10, 5, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 9, 30, 18, 0), calendar = cal),
        )
    }

    @Test
    fun `make up workday overrides weekend skip`() {
        val cal = holidayCalendar(makeUps = listOf(LocalDate.of(2026, 10, 10)))
        val t = task(TaskType.DAILY, skipWeekends = true, ringOnMakeUpDays = true)
        // 10/9 周五 18:00 → 10/10 周六补班，必须继续响
        assertEquals(
            at(2026, 10, 10, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 10, 9, 18, 0), calendar = cal),
        )
    }

    @Test
    fun `make up workday is skipped as weekend when the option is off`() {
        val cal = holidayCalendar(makeUps = listOf(LocalDate.of(2026, 10, 10)))
        val t = task(TaskType.DAILY, skipWeekends = true)
        // 未开启补班规则：10/10 只按普通周六处理 → 下一次 10/12 周一
        assertEquals(
            at(2026, 10, 12, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 10, 9, 18, 0), calendar = cal),
        )
    }

    @Test
    fun `weekly skips public holiday even when the weekday is selected`() {
        val cal = holidayCalendar(holidays = listOf(LocalDate.of(2026, 10, 1)))
        val t = task(
            TaskType.WEEKLY,
            weekdaysMask = AlarmTaskEntity.MASK_EVERY_DAY,
            skipHolidays = true,
        )
        // 9/30 周三 18:00 → 10/1 放假 → 10/2 周五
        assertEquals(
            at(2026, 10, 2, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 9, 30, 18, 0), calendar = cal),
        )
    }

    @Test
    fun `weekly make up day rings even if the weekday is not selected`() {
        val cal = holidayCalendar(makeUps = listOf(LocalDate.of(2026, 10, 10)))
        val t = task(
            TaskType.WEEKLY,
            weekdaysMask = AlarmTaskEntity.MASK_WEEKDAYS,
            skipWeekends = true,
            ringOnMakeUpDays = true,
        )
        // 只选工作日、且开启周末不响；10/10 周六补班仍要响（补班优先）
        assertEquals(
            at(2026, 10, 10, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 10, 9, 18, 0), calendar = cal),
        )
    }

    @Test
    fun `empty holiday data never blocks the alarm`() {
        // 尚未同步数据（离线首次使用）：任何日期都按普通日期处理
        val t = task(TaskType.DAILY, skipHolidays = true, skipWeekends = true)
        assertEquals(
            at(2026, 10, 1, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 9, 30, 18, 0)),
        )
    }

    @Test
    fun `exclusion rules do not affect monthly intervals`() {
        // 每月类型不套用排除规则：即使 10/1 是假日、开启了跳过，也照常按每月 1 号提醒
        val cal = holidayCalendar(holidays = listOf(LocalDate.of(2026, 10, 1)))
        val t = task(TaskType.MONTHLY, monthDays = "1", skipHolidays = true, skipWeekends = true)
        assertEquals(
            at(2026, 10, 1, 8, 0),
            TimeUtils.nextTriggerAt(t, time(8, 0), now = at(2026, 9, 30, 18, 0), calendar = cal),
        )
    }

    @Test
    fun `trigger grace accepts the planned moment and slightly late delivery`() {
        val now = at(2026, 12, 2, 8, 0)
        // 正好到点
        assertTrue(TimeUtils.isWithinTriggerGrace(now, now))
        // 广播分发 / 查库耗时导致晚了几十秒
        assertTrue(TimeUtils.isWithinTriggerGrace(now - 30_000, now))
        // 窗口边界本身也算（避免边界抖动）
        assertTrue(TimeUtils.isWithinTriggerGrace(now - TimeUtils.TRIGGER_GRACE_MS, now))
    }

    @Test
    fun `trigger grace rejects future moments and expired ones`() {
        val now = at(2026, 12, 2, 8, 0)
        // 还没到点，不能提前响
        assertFalse(TimeUtils.isWithinTriggerGrace(now + 1, now))
        // 超出窗口：这是漏掉的触发，不是正在触发的
        assertFalse(TimeUtils.isWithinTriggerGrace(now - TimeUtils.TRIGGER_GRACE_MS - 1, now))
        assertFalse(TimeUtils.isWithinTriggerGrace(null, now))
    }

    @Test
    fun `once trigger inside grace window is treated as firing now`() {
        val t = task(TaskType.ONCE, dateEpochDay = LocalDate.of(2026, 12, 2).toEpochDay())
        val planned = TimeUtils.onceTriggerAt(t, time(8, 0)) ?: error("应当能算出一次性触发时刻")
        // 闹钟到点冷启动：重排已经把它算成"过期"，但接收器应仍在窗口内照常响铃
        assertTrue(TimeUtils.isWithinTriggerGrace(planned, planned + 5_000))
        // 隔天再打开 App 时就不能再补响
        assertFalse(TimeUtils.isWithinTriggerGrace(planned, planned + TimeUtils.TRIGGER_GRACE_MS + 1))
    }
}
