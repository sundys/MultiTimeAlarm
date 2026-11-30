package com.example.multitimealarm

import com.example.multitimealarm.data.AlarmBackup
import com.example.multitimealarm.data.AlarmTaskEntity
import com.example.multitimealarm.data.AlarmTimeEntity
import com.example.multitimealarm.data.IntervalUnit
import com.example.multitimealarm.data.TaskType
import com.example.multitimealarm.data.TaskWithTimes
import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AlarmBackupTest {

    private fun time(hour: Int, minute: Int, second: Int = 0, enabled: Boolean = true) =
        AlarmTimeEntity(id = 0, taskId = 1, hour = hour, minute = minute, second = second, enabled = enabled)

    private fun task(
        name: String = "吃药提醒",
        type: TaskType = TaskType.DAILY,
        weekdaysMask: Int = 0,
        monthDays: String = "",
        monthLastDay: Boolean = false,
        intervalMinutes: Long = 0,
        intervalValue: Long = intervalMinutes,
        intervalUnit: IntervalUnit = IntervalUnit.MINUTE,
        intervalStartEpochDay: Long? = null,
        dateEpochDay: Long? = null,
        enabled: Boolean = true,
        isNap: Boolean = false,
        isCountdown: Boolean = false,
        note: String = "",
        snoozeMinutes: Int = 5,
        snoozeMaxCount: Int = 3,
        createdAt: Long = 1_700_000_000_000L,
    ) = AlarmTaskEntity(
        id = 1, name = name, type = type, weekdaysMask = weekdaysMask, monthDays = monthDays,
        monthLastDay = monthLastDay,
        intervalMinutes = intervalMinutes, intervalValue = intervalValue, intervalUnit = intervalUnit,
        intervalStartEpochDay = intervalStartEpochDay,
        dateEpochDay = dateEpochDay, enabled = enabled,
        isNap = isNap, isCountdown = isCountdown,
        note = note, snoozeMinutes = snoozeMinutes, snoozeMaxCount = snoozeMaxCount,
        createdAt = createdAt,
    )

    @Test
    fun `round trip keeps every field`() {
        val source = listOf(
            TaskWithTimes(task("吃药提醒", note = "饭后服用"), listOf(time(8, 0), time(12, 30, 15))),
            TaskWithTimes(
                task("月供", type = TaskType.MONTHLY, monthLastDay = true, enabled = false),
                listOf(time(9, 0)),
            ),
            TaskWithTimes(
                task(
                    "喝水", type = TaskType.INTERVAL, intervalValue = 3, intervalUnit = IntervalUnit.HOUR,
                    intervalStartEpochDay = 20_650L,
                ),
                listOf(time(9, 0)),
            ),
            TaskWithTimes(task("小憩 10 分钟", type = TaskType.ONCE, isNap = true, dateEpochDay = 20_600L), listOf(time(0, 5))),
            TaskWithTimes(
                task(
                    "考试倒计时", type = TaskType.ONCE, isCountdown = true,
                    dateEpochDay = 20_700L, note = "农历丙午年十月廿八",
                ),
                listOf(time(9, 0)),
            ),
        )

        val decoded = AlarmBackup.decode(AlarmBackup.encode(source))
        assertEquals(5, decoded.count)

        val first = decoded.entries[0]
        assertEquals("吃药提醒", first.task.name)
        assertEquals(TaskType.DAILY, first.task.type)
        assertEquals("饭后服用", first.task.note)
        assertEquals(1_700_000_000_000L, first.task.createdAt)
        assertEquals(listOf(8 to 0, 12 to 30), first.times.map { it.hour to it.minute })
        assertEquals(15, first.times[1].second)

        val monthly = decoded.entries[1]
        assertEquals(TaskType.MONTHLY, monthly.task.type)
        assertEquals(true, monthly.task.monthLastDay)
        assertEquals(false, monthly.task.enabled)

        val interval = decoded.entries[2]
        assertEquals(3L, interval.task.intervalValue)
        assertEquals(IntervalUnit.HOUR, interval.task.intervalUnit)
        assertEquals(20_650L, interval.task.intervalStartEpochDay)

        val nap = decoded.entries[3]
        assertTrue(nap.task.isNap)
        assertEquals(20_600L, nap.task.dateEpochDay)

        val countdown = decoded.entries[4]
        assertTrue(countdown.task.isCountdown)
        assertEquals(TaskType.ONCE, countdown.task.type)
        assertEquals("农历丙午年十月廿八", countdown.task.note)
        assertEquals(20_700L, countdown.task.dateEpochDay)
    }

    @Test
    fun `legacy backup derives interval unit from minutes`() {
        fun decodeInterval(minutes: Long): Pair<Long, IntervalUnit> {
            val json = """{"tasks":[{"name":"x","type":"INTERVAL","intervalMinutes":$minutes,
                "times":[{"hour":8,"minute":0}]}]}""".trimIndent()
            val task = AlarmBackup.decode(json).entries[0].task
            return task.intervalValue to task.intervalUnit
        }
        // 120 分钟 = 2 小时；2880 分钟 = 2 天；7 分钟保持分钟
        assertEquals(2L to IntervalUnit.HOUR, decodeInterval(120))
        assertEquals(2L to IntervalUnit.DAY, decodeInterval(2880))
        assertEquals(7L to IntervalUnit.MINUTE, decodeInterval(7))
    }

    @Test
    fun `time point enabled flag survives`() {
        val source = listOf(TaskWithTimes(task(), listOf(time(7, 0, enabled = false), time(8, 0))))
        val decoded = AlarmBackup.decode(AlarmBackup.encode(source))
        assertEquals(listOf(false, true), decoded.entries[0].times.map { it.enabled })
    }

    @Test
    fun `unknown task type falls back to daily`() {
        val json = """{"tasks":[{"name":"x","type":"SOME_FUTURE_TYPE","times":[{"hour":8,"minute":0}]}]}"""
        val decoded = AlarmBackup.decode(json)
        assertEquals(TaskType.DAILY, decoded.entries[0].task.type)
    }

    @Test
    fun `out of range time points are dropped`() {
        val json = """{"tasks":[
            {"name":"a","type":"DAILY","times":[{"hour":8,"minute":0},{"hour":99,"minute":0},{"hour":8,"minute":70}]},
            {"name":"b","type":"DAILY","times":[{"hour":25,"minute":0}]}
        ]}"""
        val decoded = AlarmBackup.decode(json)
        // a 保留 1 个合法时间点；b 因没有合法时间点整条跳过。
        // skippedTimes 统计所有被丢弃的越界时间点（含被跳过任务里的那些）
        assertEquals(1, decoded.count)
        assertEquals("a", decoded.entries[0].task.name)
        assertEquals(1, decoded.entries[0].times.size)
        assertEquals(1, decoded.skippedTasks)
        assertEquals(3, decoded.skippedTimes)
    }

    @Test
    fun `missing tasks array throws before touching anything`() {
        val thrown = runCatching { AlarmBackup.decode("""{"app":"MultiTimeAlarm","version":2}""") }
        assertTrue(thrown.exceptionOrNull() is JSONException)
    }

    @Test
    fun `malformed json throws`() {
        val thrown = runCatching { AlarmBackup.decode("not json at all") }
        assertTrue(thrown.exceptionOrNull() is JSONException)
    }

    @Test
    fun `empty tasks array decodes to empty`() {
        val decoded = AlarmBackup.decode("""{"tasks":[]}""")
        assertEquals(0, decoded.count)
        assertEquals(0, decoded.skippedTasks)
    }

    @Test
    fun `out of range fields are sanitized on decode`() {
        val json = """{"tasks":[
            {"name":"x","type":"ONCE","dateEpochDay":9223372036854775807,
             "createdAt":9223372036854775807,"times":[{"hour":8,"minute":0}]},
            {"name":"y","type":"INTERVAL","intervalValue":999999999999,
             "intervalStartEpochDay":9223372036854775807,
             "weekdaysMask":255,"snoozeMinutes":-5,"snoozeMaxCount":1000,
             "times":[{"hour":8,"minute":0}]}
        ]}"""
        val decoded = AlarmBackup.decode(json)
        val brokenDate = decoded.entries[0].task
        assertNull(brokenDate.dateEpochDay)
        // createdAt 回退到"当前时间"，不会保留极端值
        assertTrue(brokenDate.createdAt < 4_102_444_800_000L)

        val interval = decoded.entries[1].task
        assertEquals(100_000L, interval.intervalValue)
        assertEquals(0x7F, interval.weekdaysMask)
        assertEquals(1, interval.snoozeMinutes)
        assertEquals(99, interval.snoozeMaxCount)
        // 越界的开始日期当成未设置，调度会回退到创建日
        assertNull(interval.intervalStartEpochDay)
    }
}
