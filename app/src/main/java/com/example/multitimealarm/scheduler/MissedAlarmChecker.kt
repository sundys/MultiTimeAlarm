package com.example.multitimealarm.scheduler

import android.content.Context
import android.util.Log
import com.example.multitimealarm.data.AlarmDao
import com.example.multitimealarm.data.AlarmHistoryEntity
import com.example.multitimealarm.data.AppDatabase
import com.example.multitimealarm.util.PendingAlarmStore
import com.example.multitimealarm.util.TimeUtils
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 漏响检测：把「计划触发过、但没有响铃记录」的闹钟补记到响铃历史。
 *
 * 覆盖系统闹钟到点却没能响的场景：关机期间走完、应用被强行停止后系统清掉闹钟、
 * ROM 在休眠时吞掉广播等。这些情况下用户只会觉得"闹钟没响"，App 里没有任何痕迹；
 * 检测把它们变成历史里一条明确的「未响铃」。
 *
 * 时机关键：必须在**重排之前**执行（[AlarmScheduler.rescheduleTask] 会先 cancel 再重新
 * 记录计划，跑晚了就会把待判定的计划覆盖掉）。因此调用点在冷启动与开机广播里，
 * 都放在 `rescheduleAll` 之前。
 *
 * 只在冷启动与开机时比对，不做常驻轮询——这是有意的取舍：漏响是"事后可查"的需求，
 * 不值得为它增加长期唤醒。
 */
object MissedAlarmChecker {

    private const val TAG = "MissedAlarmChecker"

    /**
     * 响铃记录的时间容差：真实触发可能比计划晚几十秒到几分钟（系统分发、ROM 延迟），
     * 只要这条时间点在这个区间里有响铃记录，就认为它响过了。
     */
    private const val RING_MATCH_BEFORE_MS = 60_000L
    private const val RING_MATCH_AFTER_MS = 10 * 60_000L

    /** 进程内串行化：冷启动与系统广播可能同时触发检测，不能各自补记一遍 */
    private val mutex = Mutex()

    /**
     * 纯判定：计划时刻是否算"漏响"。
     *
     * - 还没过点、或刚过点还在触发宽限窗口内 → 不算（可能正在路上）
     * - 已有响铃记录 → 不算
     */
    fun shouldReportMissed(plannedAt: Long, now: Long, hasRingRecord: Boolean): Boolean =
        plannedAt <= now - TimeUtils.TRIGGER_GRACE_MS && !hasRingRecord

    /** 扫描计划表，补写漏响记录；任何异常都只记日志，不影响闹钟本身 */
    suspend fun checkAndRecord(context: Context) = mutex.withLock {
        val appContext = context.applicationContext
        // 快照必须在锁内读取：冷启动时 Application.onCreate 与系统广播（如开机）可能同时进来，
        // 两次读到同一份计划就会各自补记一条，历史里出现重复的「未响铃」
        val plans = runCatching { PendingAlarmStore.snapshot(appContext) }.getOrNull().orEmpty()
        if (plans.isEmpty()) return@withLock

        val dao = AppDatabase.getInstance(appContext).alarmDao()
        val now = System.currentTimeMillis()
        var recorded = 0

        for ((timeId, plannedAt) in plans) {
            // 未来的计划不动它，等它真正到点
            if (plannedAt > now - TimeUtils.TRIGGER_GRACE_MS) continue
            val hasRing = runCatching {
                dao.countRingRecords(
                    timeId,
                    plannedAt - RING_MATCH_BEFORE_MS,
                    plannedAt + RING_MATCH_AFTER_MS,
                ) > 0
            }.getOrDefault(true) // 查询失败时按"已响过"处理，宁可漏报也不误报
            if (shouldReportMissed(plannedAt, now, hasRing)) {
                // 再挡一层：极端情况下（例如进程内有两个调用方都持有旧快照）也不重复写
                val alreadyRecorded = runCatching {
                    dao.countMissedRecords(timeId, plannedAt) > 0
                }.getOrDefault(true)
                if (!alreadyRecorded) {
                    runCatching { recordMissed(dao, timeId, plannedAt) }
                        .onSuccess { recorded += 1 }
                        .onFailure { Log.w(TAG, "补写漏响记录失败（时间点 $timeId）", it) }
                }
            }
            // 无论是否补记，这条计划都已经结算完，移除以避免重复判定
            PendingAlarmStore.remove(appContext, timeId)
        }

        if (recorded > 0) {
            runCatching { dao.pruneHistory(AlarmHistoryEntity.KEEP_COUNT) }
            Log.i(TAG, "补记 $recorded 条漏响记录")
        }
    }

    private suspend fun recordMissed(
        dao: AlarmDao,
        timeId: Long,
        plannedAt: Long,
    ) {
        // 任务 / 时间点可能已被删除，尽量保留可读快照
        val time = runCatching { dao.getTime(timeId) }.getOrNull()
        val task = time?.let { runCatching { dao.getTaskWithTimes(it.taskId) }.getOrNull()?.task }
        dao.insertHistory(
            AlarmHistoryEntity(
                taskId = task?.id ?: 0L,
                taskName = task?.name?.takeIf { it.isNotBlank() }
                    ?: (time?.let { "闹钟 ${it.hour.toString().padStart(2, '0')}:${it.minute.toString().padStart(2, '0')}" }
                        ?: "已删除的闹钟"),
                timeId = timeId,
                hour = time?.hour ?: 0,
                minute = time?.minute ?: 0,
                second = time?.second ?: 0,
                triggeredAt = plannedAt,
                missed = true,
            )
        )
    }
}
