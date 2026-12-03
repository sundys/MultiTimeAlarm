package com.example.multitimealarm.data

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId

/**
 * 备份/恢复的纯数据层：只负责「实体 ↔ JSON」的转换与校验，
 * 不碰数据库、不碰系统闹钟，因此可以完整地做单元测试。
 *
 * 恢复时先把整份 JSON 解析校验完、再交给仓库写库，
 * 保证「备份文件有问题」这种情况不会破坏用户现有的闹钟数据。
 */
object AlarmBackup {

    private const val APP_TAG = "MultiTimeAlarm"

    /** 格式版本：v1 无 createdAt；v2 起写入 createdAt；v3 起写入 isCountdown；
     *  v4 起写入 intervalStartEpochDay；v5 起写入节假日排除规则 */
    private const val FORMAT_VERSION = 5

    /** 允许的日期范围（1900-01-01 ~ 2200-12-31），超出视为损坏数据 */
    private val MIN_EPOCH_DAY = LocalDate.of(1900, 1, 1).toEpochDay()
    private val MAX_EPOCH_DAY = LocalDate.of(2200, 12, 31).toEpochDay()
    private val MIN_TIMESTAMP = LocalDate.of(1900, 1, 1)
        .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val MAX_TIMESTAMP = LocalDate.of(2200, 12, 31)
        .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    /** 间隔值上限：防止极端值在 plus(...) 时溢出、或生成几十年后的日期 */
    private const val MAX_INTERVAL = 100_000L

    /** 一条待恢复的任务及其时间点（id 均为 0，由数据库重新分配） */
    data class Entry(val task: AlarmTaskEntity, val times: List<AlarmTimeEntity>)

    data class DecodeResult(
        val entries: List<Entry>,
        /** 因时间点全部非法而整条跳过的任务数 */
        val skippedTasks: Int,
        /** 越界被丢弃的时间点数 */
        val skippedTimes: Int,
    ) {
        val count: Int get() = entries.size
    }

    fun encode(tasks: List<TaskWithTimes>): String {
        val arr = JSONArray()
        tasks.forEach { entry ->
            val o = JSONObject()
            o.put("name", entry.task.name)
            o.put("type", entry.task.type.name)
            o.put("weekdaysMask", entry.task.weekdaysMask)
            o.put("monthDay", entry.task.monthDay)
            o.put("monthDays", entry.task.monthDays)
            o.put("monthLastDay", entry.task.monthLastDay)
            o.put("intervalMinutes", entry.task.intervalMinutes)
            o.put("intervalValue", entry.task.intervalValue)
            o.put("intervalUnit", entry.task.intervalUnit.name)
            entry.task.intervalStartEpochDay?.let { o.put("intervalStartEpochDay", it) }
            entry.task.dateEpochDay?.let { o.put("dateEpochDay", it) }
            o.put("enabled", entry.task.enabled)
            o.put("vibrate", entry.task.vibrate)
            o.put("snoozeMinutes", entry.task.snoozeMinutes)
            o.put("snoozeMaxCount", entry.task.snoozeMaxCount)
            o.put("isNap", entry.task.isNap)
            o.put("isCountdown", entry.task.isCountdown)
            // 节假日排除规则：旧版本备份没有这三个字段，恢复时按关闭处理
            o.put("skipHolidays", entry.task.skipHolidays)
            o.put("skipWeekends", entry.task.skipWeekends)
            o.put("ringOnMakeUpDays", entry.task.ringOnMakeUpDays)
            o.put("note", entry.task.note)
            // createdAt 用于恢复后保持列表顺序；时间点的 snoozeCount 属于"上次响铃后的临时状态"，
            // 有意不备份，恢复后从 0 开始
            o.put("createdAt", entry.task.createdAt)

            val times = JSONArray()
            entry.times.forEach { t ->
                times.put(
                    JSONObject()
                        .put("hour", t.hour)
                        .put("minute", t.minute)
                        .put("second", t.second)
                        .put("enabled", t.enabled)
                )
            }
            o.put("times", times)
            arr.put(o)
        }
        return JSONObject()
            .put("app", APP_TAG)
            .put("version", FORMAT_VERSION)
            .put("count", tasks.size)
            .put("tasks", arr)
            .toString(2)
    }

    /**
     * 解析并校验备份。结构性问题（不是合法 JSON、缺少 tasks 数组）直接抛出，
     * 调用方在此之前不应改动数据库；单个时间点越界则丢弃并计入 skippedTimes。
     */
    fun decode(json: String): DecodeResult {
        val root = JSONObject(json)
        val arr = root.getJSONArray("tasks")
        val entries = mutableListOf<Entry>()
        var skippedTasks = 0
        var skippedTimes = 0

        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val times = mutableListOf<AlarmTimeEntity>()
            val rawTimes = o.optJSONArray("times") ?: JSONArray()
            for (j in 0 until rawTimes.length()) {
                val t = rawTimes.getJSONObject(j)
                val hour = t.optInt("hour", -1)
                val minute = t.optInt("minute", -1)
                val second = t.optInt("second", 0)
                if (!isValidTime(hour, minute, second)) {
                    skippedTimes++
                    continue
                }
                times.add(
                    AlarmTimeEntity(
                        taskId = 0L,
                        hour = hour,
                        minute = minute,
                        second = second,
                        enabled = t.optBoolean("enabled", true),
                    )
                )
            }
            if (times.isEmpty()) {
                // 没有任何有效时间点的任务没有意义，与其恢复成一条永远不响的闹钟，不如跳过
                skippedTasks++
                continue
            }

            // 旧备份（v1/v2）没有间隔单位：按分钟折算成最合适的 分钟/小时/天
            val legacyMinutes = o.optLong("intervalMinutes", 0).coerceIn(0L, MAX_INTERVAL)
            val derivedInterval = deriveInterval(legacyMinutes)
            val intervalValue = (
                if (o.has("intervalValue")) o.optLong("intervalValue", derivedInterval.first)
                else derivedInterval.first
                ).coerceIn(0L, MAX_INTERVAL)
            val intervalUnit = runCatching { IntervalUnit.valueOf(o.optString("intervalUnit")) }
                .getOrDefault(derivedInterval.second)
            // 越界日期直接丢弃（当成未设置），否则 LocalDate.ofEpochDay 会在列表计算时抛异常
            val dateEpochDay = (if (o.has("dateEpochDay")) o.optLong("dateEpochDay") else null)
                ?.takeIf { it in MIN_EPOCH_DAY..MAX_EPOCH_DAY }
            // createdAt 是间隔循环的锚点，越界值同样回退到当前时间
            val createdAt = o.optLong("createdAt", System.currentTimeMillis())
                .takeIf { it in MIN_TIMESTAMP..MAX_TIMESTAMP }
                ?: System.currentTimeMillis()
            val type = runCatching { TaskType.valueOf(o.getString("type")) }
                .getOrDefault(TaskType.DAILY)
            // 间隔循环的开始日期：越界按未设置处理；v3 及更早的备份没有这个字段，
            // 调度会回退到创建日，这里也显式补成创建日，避免"界面显示今天、实际按创建日触发"
            val intervalStartEpochDay =
                (if (o.has("intervalStartEpochDay")) o.optLong("intervalStartEpochDay") else null)
                    ?.takeIf { it in MIN_EPOCH_DAY..MAX_EPOCH_DAY }
                    ?: if (type == TaskType.INTERVAL) {
                        com.example.multitimealarm.util.TimeUtils.localDateOf(createdAt).toEpochDay()
                    } else {
                        null
                    }

            entries.add(
                Entry(
                    task = AlarmTaskEntity(
                        id = 0L,
                        name = o.optString("name", "定时提醒"),
                        type = type,
                        weekdaysMask = o.optInt("weekdaysMask", 0) and 0x7F,
                        monthDay = o.optInt("monthDay", 0).coerceIn(0, 31),
                        monthDays = o.optString("monthDays", ""),
                        monthLastDay = o.optBoolean("monthLastDay", false),
                        intervalMinutes = legacyMinutes,
                        intervalValue = intervalValue,
                        intervalUnit = intervalUnit,
                        intervalStartEpochDay = intervalStartEpochDay,
                        dateEpochDay = dateEpochDay,
                        // 排除规则只对每天 / 按星期有意义，其他类型恢复时强制关闭，避免脏数据误导界面
                        skipHolidays = (type == TaskType.DAILY || type == TaskType.WEEKLY) &&
                            o.optBoolean("skipHolidays", false),
                        skipWeekends = (type == TaskType.DAILY || type == TaskType.WEEKLY) &&
                            o.optBoolean("skipWeekends", false),
                        ringOnMakeUpDays = (type == TaskType.DAILY || type == TaskType.WEEKLY) &&
                            o.optBoolean("ringOnMakeUpDays", false),
                        enabled = o.optBoolean("enabled", true),
                        vibrate = o.optBoolean("vibrate", true),
                        snoozeMinutes = o.optInt("snoozeMinutes", 5).coerceIn(1, 999),
                        snoozeMaxCount = o.optInt("snoozeMaxCount", 3).coerceIn(0, 99),
                        isNap = o.optBoolean("isNap", false),
                        isCountdown = o.optBoolean("isCountdown", false),
                        note = o.optString("note", ""),
                        createdAt = createdAt,
                    ),
                    times = times,
                )
            )
        }
        return DecodeResult(entries, skippedTasks, skippedTimes)
    }

    private fun isValidTime(hour: Int, minute: Int, second: Int): Boolean =
        hour in 0..23 && minute in 0..59 && second in 0..59

    /** 旧备份只存了分钟数：折算成最合适的单位 */
    private fun deriveInterval(minutes: Long): Pair<Long, IntervalUnit> = when {
        minutes > 0 && minutes % 1440 == 0L -> (minutes / 1440) to IntervalUnit.DAY
        minutes > 0 && minutes % 60 == 0L -> (minutes / 60) to IntervalUnit.HOUR
        else -> minutes to IntervalUnit.MINUTE
    }
}
