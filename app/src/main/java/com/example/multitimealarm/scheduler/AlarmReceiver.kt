package com.example.multitimealarm.scheduler

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.multitimealarm.data.AlarmDao
import com.example.multitimealarm.data.AlarmHistoryEntity
import com.example.multitimealarm.data.AlarmTaskEntity
import com.example.multitimealarm.data.AlarmTimeEntity
import com.example.multitimealarm.data.AppDatabase
import com.example.multitimealarm.data.TaskType
import com.example.multitimealarm.notify.AlarmNotifier
import com.example.multitimealarm.util.TimeUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 闹钟触发入口。
 * 收到触发后：发出全屏响铃通知 → 按任务类型续订（DAILY 到明天 / ONCE 标记完成）。
 */
class AlarmReceiver : BroadcastReceiver() {

    private val TAG = "AlarmReceiver"

    override fun onReceive(context: Context, intent: Intent) {
        val timeId = intent.getLongExtra(AlarmScheduler.EXTRA_TIME_ID, -1L)
        if (timeId <= 0) return
        val snooze = intent.getBooleanExtra(AlarmScheduler.EXTRA_SNOOZE, false)

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // 任何调度/通知异常都不应让进程崩溃（崩溃会导致响铃丢失且应用无法打开）
                runCatching {
                    handleTrigger(context.applicationContext, timeId, snooze)
                }.onFailure { Log.e(TAG, "闹钟触发处理失败", it) }
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun handleTrigger(context: Context, timeId: Long, snooze: Boolean) {
        // 重启后、用户首次解锁前：Room 与普通 SharedPreferences 不可用，
        // 只能按 device-protected 快照响铃；真正的状态推进等解锁后 BOOT_COMPLETED 重排
        if (!isUserUnlocked(context)) {
            handleLockedTrigger(context, timeId, snooze)
            return
        }

        val dao = AppDatabase.getInstance(context).alarmDao()
        val time = dao.getTime(timeId) ?: return
        val taskWithTimes = dao.getTaskWithTimes(time.taskId) ?: return
        val task = taskWithTimes.task

        if (snooze) {
            // 贪睡触发：用户主动要求的提醒必须响铃。
            // 一次性任务首次响铃后任务会被自动关闭，此处不能以 enabled 为由丢弃贪睡；
            // 任务被彻底删除时上方 getTime/getTaskWithTimes 已返回 null。
            AlarmNotifier.notifyRing(context, task, time)
            return
        }

        // 开关已关闭时一般直接丢弃；但闹钟到点会把进程拉起来，冷启动的
        // Application 全量重排（见 AlarmScheduler.rescheduleTask）与本接收器并发，
        // 重排可能刚好把这次已到点的一次性时间点关掉。计划时刻仍在宽限窗口内时照常响铃。
        if (!task.enabled || !time.enabled) {
            val firingNow = task.type == TaskType.ONCE &&
                TimeUtils.isWithinTriggerGrace(TimeUtils.onceTriggerAt(task, time))
            if (!firingNow) {
                Log.i(TAG, "丢弃触发：任务 ${task.id} enabled=${task.enabled}，时间点 $timeId enabled=${time.enabled}")
                return
            }
            Log.i(TAG, "触发已到点但记录被并发关闭，继续响铃：时间点 $timeId")
        }

        // 先推进状态、再响铃：响铃期间进程被 ROM 杀掉也不会丢掉下一次；
        // 续订失败也不能影响本次响铃，所以单独兜住
        runCatching { advance(context, dao, task, timeId) }
            .onFailure { Log.e(TAG, "续订下一次失败（时间点 $timeId）", it) }

        // 真实触发：清零贪睡计数，响铃页据此显示剩余贪睡次数
        runCatching { dao.setSnoozeCount(timeId, 0) }
        AlarmNotifier.notifyRing(context, task, time.copy(snoozeCount = 0))

        // 记录响铃历史（失败不影响响铃与后续重排），便于回看是否有漏掉的提醒
        runCatching {
            dao.insertHistory(
                AlarmHistoryEntity(
                    taskId = task.id,
                    taskName = task.name,
                    timeId = time.id,
                    hour = time.hour,
                    minute = time.minute,
                    second = time.second,
                )
            )
            dao.pruneHistory(AlarmHistoryEntity.KEEP_COUNT)
        }.onFailure { Log.w(TAG, "记录响铃历史失败", it) }

        // ColorOS/Android 14+ 可能拒绝全屏意图权限，通知被降级为普通通知。
        // 尽力直接拉起响铃页（有精确闹钟权限或自启动授权的 ROM 上可行），失败也不影响通知。
        if (!AlarmNotifier.canUseFullScreenIntent(context)) {
            runCatching {
                context.startActivity(
                    AlarmNotifier.ringActivityIntent(
                        context, timeId, task.name,
                        task.snoozeMinutes, task.snoozeMaxCount, 0, task.note, task.vibrate,
                    )
                )
            }
        }

        // 响铃后续订或关闭会影响「下个闹钟」，同步刷新常驻通知
        runCatching { AlarmNotifier.refreshNextAlarmNotification(context) }
            .onFailure { Log.w(TAG, "刷新下个闹钟通知失败", it) }
    }

    /** 当前用户是否已解锁（直接启动阶段为 false，credential 存储不可用） */
    private fun isUserUnlocked(context: Context): Boolean = runCatching {
        context.getSystemService(android.os.UserManager::class.java)?.isUserUnlocked ?: true
    }.getOrDefault(true)

    /**
     * 解锁前的响铃：只带任务名称等最小信息，不读写数据库。
     *
     * 状态推进与下一次续订交给解锁后的 BOOT_COMPLETED 全量重排；
     * 这里最多响一次，不影响之后的正常调度。
     */
    private fun handleLockedTrigger(context: Context, timeId: Long, snooze: Boolean) {
        // 贪睡依赖 Room 与 PendingAlarmStore，解锁前不支持
        if (snooze) return
        val item = DirectBootAlarms.all(context).firstOrNull { it.timeId == timeId } ?: return
        DirectBootAlarms.remove(context, timeId)
        val task = AlarmTaskEntity(
            name = item.taskName.ifBlank { "定时提醒" },
            type = TaskType.ONCE,
            snoozeMinutes = item.snoozeMinutes,
            snoozeMaxCount = item.snoozeMaxCount,
            vibrate = item.vibrate,
            note = item.note,
        )
        val time = AlarmTimeEntity(
            id = item.timeId,
            taskId = 0L,
            hour = item.hour,
            minute = item.minute,
            second = item.second,
            snoozeCount = item.snoozeCount,
        )
        AlarmNotifier.notifyRing(context, task, time)
    }

    /**
     * 本次触发后的状态推进：
     * - 一次性：关闭该时间点，全部关闭则关闭任务
     * - DAILY / WEEKLY / MONTHLY / INTERVAL：重算下一次触发并续订
     */
    private suspend fun advance(
        context: Context,
        dao: AlarmDao,
        task: AlarmTaskEntity,
        timeId: Long,
    ) {
        when (task.type) {
            TaskType.ONCE -> {
                dao.setTimeEnabled(timeId, false)
                // 这次触发已完成，清掉计划表，避免冷启动时被当成"漏响"再记一条
                com.example.multitimealarm.util.PendingAlarmStore.remove(context, timeId)
                val remaining = dao.getTimesOfTask(task.id).count { it.enabled }
                if (remaining == 0) {
                    dao.setTaskEnabled(task.id, false)
                }
            }
            else -> AlarmScheduler.rescheduleTask(context, task.id)
        }
    }
}
