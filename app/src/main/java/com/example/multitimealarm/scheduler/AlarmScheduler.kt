package com.example.multitimealarm.scheduler

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.example.multitimealarm.data.AlarmTaskEntity
import com.example.multitimealarm.data.AlarmTimeEntity
import com.example.multitimealarm.data.AppDatabase
import com.example.multitimealarm.data.HolidayCalendar
import com.example.multitimealarm.util.TimeUtils

/**
 * 多时间点调度器。
 *
 * 核心策略：任务下的每个时间点注册一个独立的 AlarmManager 闹钟
 * （requestCode = 时间点 id），使用 setAlarmClock()（Doze 下精确触发并在状态栏显示闹钟图标，
 * Android 12+ 需要精确闹钟权限，缺失时降级为 setAndAllowWhileIdle）。
 *
 * - DAILY：触发后由 AlarmReceiver 自动续订到下一天
 * - ONCE：触发后该时间点自动禁用；全部触发完则任务自动关闭
 */
object AlarmScheduler {

    private const val TAG = "AlarmScheduler"

    const val EXTRA_TIME_ID = "extra_time_id"
    const val EXTRA_SNOOZE = "extra_snooze"

    /** 贪睡槽位偏移：与主闹钟区分，避免覆盖 DAILY 已续订的下一次闹钟 */
    private const val SNOOZE_REQUEST_OFFSET = 1_000_000

    /** 进程内全量重调度标记：开机广播与 Application.onCreate 都会触发，只执行一次 */
    private val fullRescheduleDone = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 重新调度一个任务的所有时间点，并顺手清理已过期的一次性时间点 */
    suspend fun rescheduleTask(context: Context, taskId: Long) {
        val db = AppDatabase.getInstance(context)
        val dao = db.alarmDao()
        val taskWithTimes = dao.getTaskWithTimes(taskId) ?: return
        val task = taskWithTimes.task
        // 整轮用同一个 now，避免逐个时间点取时导致前后判定基准不一致
        val now = System.currentTimeMillis()
        // 节假日数据每次重排读一次：整批时间点用同一份视图，避免中途数据更新造成前后不一致
        val calendar = runCatching { HolidayCalendar.from(db.holidayDao().getAll()) }
            .getOrDefault(HolidayCalendar.EMPTY)

        var scheduledAny = false
        for (time in taskWithTimes.times) {
            // 只取消"正常触发"槽位，保留贪睡槽位：
            // 用户点了贪睡后再发生一次重排（冷启动、改配置），贪睡闹钟不应被顺手取消
            cancelTime(context, time.id, includeSnooze = false)
            if (task.enabled && time.enabled) {
                val triggerAt = TimeUtils.nextTriggerAt(task, time, now, calendar)
                if (triggerAt != null) {
                    scheduleTime(context, time.id, triggerAt)
                    // 同步一份到 device-protected 存储：重启后未解锁时也能恢复这次闹钟
                    DirectBootAlarms.put(
                        context,
                        DirectBootAlarms.Item(
                            timeId = time.id,
                            triggerAt = triggerAt,
                            hour = time.hour,
                            minute = time.minute,
                            second = time.second,
                            taskName = task.name,
                            note = task.note,
                            snoozeMinutes = task.snoozeMinutes,
                            snoozeMaxCount = task.snoozeMaxCount,
                            snoozeCount = time.snoozeCount,
                            vibrate = task.vibrate,
                        ),
                    )
                    Log.i(TAG, "已调度 时间点=${time.id} 触发=${java.util.Date(triggerAt)}")
                    scheduledAny = true
                } else {
                    Log.i(TAG, "时间点 ${time.id} 无下次触发（type=${task.type}, unit=${task.intervalUnit}, value=${task.intervalValue}）")
                }
                if (triggerAt == null && task.type == com.example.multitimealarm.data.TaskType.ONCE) {
                    // 一次性时间点已过期（如错过触发），自动失效。
                    // 但若计划时刻刚过去几分钟，说明这次触发正在路上（闹钟到点冷启动时的竞态），
                    // 交给 AlarmReceiver 正常响铃，不能在这里关掉。
                    val firingNow = TimeUtils.isWithinTriggerGrace(
                        TimeUtils.onceTriggerAt(task, time), now,
                    )
                    if (firingNow) {
                        Log.i(TAG, "时间点 ${time.id} 正在触发窗口内，保留给接收器处理")
                        scheduledAny = true
                    } else {
                        dao.setTimeEnabled(time.id, false)
                    }
                }
            }
        }
        // 任务还开着却没有任何可触发的闹钟（错过的一次性闹钟、损坏的旧配置等）：
        // 直接关掉任务，避免列表出现"开关已开、显示已停止"的无效状态
        if (task.enabled && !scheduledAny) {
            Log.i(TAG, "任务 ${taskId} 没有可触发的闹钟，自动关闭")
            dao.setTaskEnabled(taskId, false)
        }
    }

    /**
     * 全量重调度所有已启用任务。
     *
     * - 进程冷启动（Application.onCreate）：同一进程内只跑一次，避免每次启动重复清算
     * - 开机 / App 更新 / 时区或系统时间变更：必须[force]，因为系统在这些时刻会清空
     *   本包已注册的闹钟（尤其是 App 更新后不清的话，用户不打开 App 就再也不会响），
     *   而且时区/时间变更后必须按新的时区重新计算「每天的 8:00」。
     */
    suspend fun rescheduleAll(context: Context, force: Boolean = false) {
        if (force) {
            fullRescheduleDone.set(true)
        } else if (!fullRescheduleDone.compareAndSet(false, true)) {
            return
        }
        try {
            val dao = AppDatabase.getInstance(context).alarmDao()
            for (task in dao.getEnabledTasks()) {
                rescheduleTask(context, task.task.id)
            }
        } catch (e: Exception) {
            fullRescheduleDone.set(false) // 失败放开，允许 BOOT 广播或下次启动重试
            throw e
        }
    }

    /** 取消任务下所有时间点的闹钟（任务关闭或删除时调用） */
    suspend fun cancelTask(context: Context, taskId: Long) {
        val dao = AppDatabase.getInstance(context).alarmDao()
        for (time in dao.getTimesOfTask(taskId)) {
            cancelTime(context, time.id)
        }
    }

    /**
     * 重启后、用户首次解锁前调用：按 [DirectBootAlarms] 里的绝对触发时刻恢复闹钟。
     *
     * 此时 Room / 普通 SharedPreferences 都不可用，因此只重注册系统闹钟，
     * 不重新计算、不写漏响计划表；解锁后 BootReceiver 的 BOOT_COMPLETED 会再全量重排一次。
     */
    fun restoreFromDirectBoot(context: Context) {
        val now = System.currentTimeMillis()
        DirectBootAlarms.all(context)
            .filter { it.triggerAt > now }
            .forEach { item ->
                runCatching {
                    scheduleAlarmClock(
                        context,
                        item.triggerAt,
                        pendingIntent(context, item.timeId.toInt()),
                    )
                }.onFailure {
                    Log.w(TAG, "直接启动恢复闹钟失败（时间点 ${item.timeId}）", it)
                }
            }
    }

    fun scheduleTime(context: Context, timeId: Long, triggerAt: Long) {
        scheduleAlarmClock(context, triggerAt, pendingIntent(context, timeId.toInt()))
        // 记下计划触发时刻，供冷启动时的漏响检测比对（取消 / 触发后会移除）
        com.example.multitimealarm.util.PendingAlarmStore.record(context, timeId, triggerAt)
    }

    fun cancelTime(context: Context, timeId: Long, includeSnooze: Boolean = true) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(pendingIntent(context, timeId.toInt()))
        if (includeSnooze) {
            am.cancel(pendingIntent(context, timeId.toInt() + SNOOZE_REQUEST_OFFSET))
        }
        com.example.multitimealarm.util.PendingAlarmStore.remove(context, timeId)
        // 任务被删除/关闭/时间点被删时，直接启动快照也要同步移除
        DirectBootAlarms.remove(context, timeId)
    }

    /** 贪睡：为该时间点追加一次 N 分钟后的一次性触发（独立 requestCode，不影响主闹钟） */
    fun snooze(context: Context, timeId: Long, delayMinutes: Long = TimeUtils.SNOOZE_MINUTES) {
        val triggerAt = System.currentTimeMillis() + delayMinutes * 60_000L
        scheduleAlarmClock(context, triggerAt, snoozePendingIntent(context, timeId.toInt()))
    }

    /**
     * 注册一个精确闹钟；缺少精确闹钟权限时降级。
     *
     * 降级不能用 setWindow：它在 Doze 下会被推迟到维护窗口，可能晚几个小时，等于失效。
     * `setAndAllowWhileIdle` 虽然不精确，但 Doze 中每 9 分钟就允许触发一次，最多晚几分钟。
     */
    private fun scheduleAlarmClock(context: Context, triggerAt: Long, pi: PendingIntent) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val info = AlarmManager.AlarmClockInfo(triggerAt, mainActivityIntent(context))
        // 精确闹钟权限既影响触发精度，也影响"到点后能否启动前台服务"的豁免：
        // 没有它时不要直接抛给下面的 setAndAllowWhileIdle（那会变成不精确闹钟）
        val canExact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
        if (canExact) {
            try {
                // setAlarmClock 属于"系统闹钟"，Doze 下精确触发，但 Android 12+ 同样需要精确闹钟权限
                am.setAlarmClock(info, pi)
                return
            } catch (e: SecurityException) {
                Log.w(TAG, "setAlarmClock 被拒绝（缺少精确闹钟权限）", e)
            }
        } else {
            Log.w(TAG, "未授权精确闹钟，降级为 setExactAndAllowWhileIdle")
        }

        // 退一步仍优先用精确通道；setExactAndAllowWhileIdle 在没有权限时同样会抛 SecurityException
        val exact = runCatching {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        }.onFailure {
            Log.w(TAG, "setExactAndAllowWhileIdle 不可用，降级 setAndAllowWhileIdle", it)
        }.isSuccess
        if (exact) return

        // 最后的兜底：不精确但与 setAlarmClock 的差别只是可能晚几分钟（Doze 维护窗口）
        runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi) }
            .onFailure { Log.e(TAG, "降级注册闹钟失败", it) }
    }

    private fun pendingIntent(context: Context, requestCode: Int): PendingIntent {
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            putExtra(EXTRA_TIME_ID, requestCode.toLong())
        }
        return alarmPendingIntent(context, requestCode, intent)
    }

    private fun snoozePendingIntent(context: Context, requestCode: Int): PendingIntent {
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            putExtra(EXTRA_TIME_ID, requestCode.toLong())
            putExtra(EXTRA_SNOOZE, true)
        }
        return alarmPendingIntent(context, requestCode + SNOOZE_REQUEST_OFFSET, intent)
    }

    private fun alarmPendingIntent(
        context: Context,
        requestCode: Int,
        intent: Intent,
    ): PendingIntent = PendingIntent.getBroadcast(
        context,
        requestCode,
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun mainActivityIntent(context: Context): PendingIntent {
        // 部分 ROM（如 ColorOS）可能返回 null，这里显式兜底到 MainActivity
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent(context, com.example.multitimealarm.MainActivity::class.java)
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
