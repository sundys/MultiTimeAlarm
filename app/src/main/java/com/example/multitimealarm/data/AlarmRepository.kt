package com.example.multitimealarm.data

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import com.example.multitimealarm.notify.AlarmNotifier
import com.example.multitimealarm.scheduler.AlarmScheduler
import com.example.multitimealarm.util.TimeUtils
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * 数据仓库：写操作后统一触发对应任务的重新调度，
 * 保证数据库状态与系统闹钟注册始终一致。
 */
class AlarmRepository(context: Context) {

    private val db = AppDatabase.getInstance(context)
    private val dao = db.alarmDao()
    private val appContext = context.applicationContext

    private companion object {
        const val TAG = "AlarmRepository"
    }

    fun observeAllTasks(): Flow<List<TaskWithTimes>> = dao.observeAllTasks()

    /** 节假日视图（响应式）：同步或手动更新后，列表里的「下次响铃」立即重算 */
    fun observeHolidayCalendar(): Flow<HolidayCalendar> =
        db.holidayDao().observeAll().map { HolidayCalendar.from(it) }

    suspend fun loadHolidayCalendar(): HolidayCalendar =
        HolidayCalendar.from(db.holidayDao().getAll())

    suspend fun holidayYears(): List<Int> = db.holidayDao().getYears()

    /** 响铃历史（最近 500 条，新的在前） */
    fun observeHistory(): Flow<List<AlarmHistoryEntity>> = dao.observeHistory()

    suspend fun clearHistory() = dao.clearHistory()

    suspend fun getTaskWithTimes(taskId: Long): TaskWithTimes? =
        dao.getTaskWithTimes(taskId)

    /**
     * 任何会改变「下个闹钟」的写操作之后刷新常驻通知。
     * 开关没打开时是空操作；刷新失败只记日志，绝不影响闹钟本身。
     */
    private suspend fun refreshNextAlarmNotification() {
        runCatching { AlarmNotifier.refreshNextAlarmNotification(appContext) }
            .onFailure { Log.w(TAG, "刷新下个闹钟通知失败", it) }
    }

    /** 新建任务并注册其全部时间点（任务与时间点同一事务，避免中途失败留下半个闹钟） */
    suspend fun createTask(task: AlarmTaskEntity, times: List<AlarmTimeEntity>): Long {
        val taskId = db.withTransaction {
            val id = dao.insertTask(task)
            times.forEach { dao.insertTime(it.copy(taskId = id)) }
            id
        }
        AlarmScheduler.rescheduleTask(appContext, taskId)
        refreshNextAlarmNotification()
        return taskId
    }

    /** 更新任务：同步时间点的增删改（单事务），并整体重调度 */
    suspend fun updateTask(task: AlarmTaskEntity, times: List<AlarmTimeEntity>, removedTimeIds: List<Long>) {
        db.withTransaction {
            dao.updateTask(task)
            removedTimeIds.forEach { dao.deleteTimeById(it) }
            times.forEach { time ->
                if (time.id == 0L) dao.insertTime(time.copy(taskId = task.id))
                else dao.updateTime(time.copy(taskId = task.id))
            }
        }
        // 被删掉的时间点已经不在库里，rescheduleTask 遍历不到它们，必须单独取消系统注册，
        // 否则会残留一个查不到记录、到点被静默丢弃的闹钟（白唤醒一次，状态栏还会显示）。
        removedTimeIds.forEach { AlarmScheduler.cancelTime(appContext, it) }
        AlarmScheduler.rescheduleTask(appContext, task.id)
        refreshNextAlarmNotification()
    }

    /** 关闭任务并取消它的全部系统闹钟（开启走 [enableTask]，需要先做可用性校验） */
    suspend fun disableTask(taskId: Long) {
        dao.setTaskEnabled(taskId, false)
        AlarmScheduler.cancelTask(appContext, taskId)
        refreshNextAlarmNotification()
    }

    /**
     * 从「已停止」列表重新开启任务，并同时恢复它的时间点：
     *
     * - 单次：只有还存在晚于当前时刻的时间点时才开启，已过去的时间点保持关闭。
     *   日期早于今天、或日期是今天但时间都已过去时返回 false，由调用方引导用户编辑，
     *   避免开启一个永远不会响的无效闹钟。
     * - 其他类型：任务与时间点一起开启（默认全部开启），避免"任务开着、时间点全关"的无效闹钟。
     *
     * @return true 表示已开启并重新注册系统闹钟；false 表示没有可用时间点，需要用户先编辑
     */
    suspend fun enableTask(taskId: Long): Boolean {
        val entry = dao.getTaskWithTimes(taskId) ?: return false
        if (entry.times.isEmpty()) return false
        val now = System.currentTimeMillis()
        // 节假日数据参与「是否有未来触发时刻」的判断：仅剩假日 / 周末的任务不能算开启成功
        val calendar = runCatching { HolidayCalendar.from(db.holidayDao().getAll()) }
            .getOrDefault(HolidayCalendar.EMPTY)
        val enabledTask = entry.task.copy(enabled = true)
        val timeIdsToEnable: List<Long> = if (entry.task.type == TaskType.ONCE) {
            // 日期早于今天、或日期是今天但时间都已过去：一个未来时间点都不剩，需要用户重新编辑
            val futureTimes = entry.times.filter { time ->
                (TimeUtils.onceTriggerAt(entry.task, time) ?: Long.MIN_VALUE) > now
            }
            if (futureTimes.isEmpty()) return false
            futureTimes.map { it.id }
        } else {
            // 只恢复能真正触发的时间点，同时挡掉星期掩码/间隔配置本身无效的旧数据
            entry.times
                .filter {
                    TimeUtils.nextTriggerAt(
                        enabledTask, it.copy(enabled = true), now, calendar,
                    ) != null
                }
                .map { it.id }
        }
        if (timeIdsToEnable.isEmpty()) return false
        db.withTransaction {
            dao.setTaskEnabled(taskId, true)
            timeIdsToEnable.forEach { dao.setTimeEnabled(it, true) }
        }
        AlarmScheduler.rescheduleTask(appContext, taskId)
        refreshNextAlarmNotification()
        return true
    }

    /**
     * 更新倒计时任务（计时 Tab 的编辑入口）：改名称 / 日期 / 时间 / 农历备注，
     * 并重新启用该任务，让它按新的日期时间提醒一次。
     */
    suspend fun updateCountdownTask(
        taskId: Long,
        name: String,
        dateEpochDay: Long,
        hour: Int,
        minute: Int,
        note: String,
    ) {
        val entry = dao.getTaskWithTimes(taskId) ?: return
        val updatedTask = entry.task.copy(
            name = name,
            type = TaskType.ONCE,
            dateEpochDay = dateEpochDay,
            note = note,
            enabled = true,
        )
        val firstTime = entry.times.minByOrNull { it.hour * 3600 + it.minute * 60 + it.second }
        db.withTransaction {
            dao.updateTask(updatedTask)
            // 倒计时任务只有一个时间点；异常数据里的多余时间点先删掉，避免更新时撞唯一索引
            entry.times.filter { it.id != firstTime?.id }.forEach { dao.deleteTimeById(it.id) }
            if (firstTime != null) {
                dao.updateTime(firstTime.copy(hour = hour, minute = minute, second = 0, enabled = true))
            } else {
                dao.insertTime(AlarmTimeEntity(taskId = taskId, hour = hour, minute = minute))
            }
        }
        AlarmScheduler.rescheduleTask(appContext, taskId)
        refreshNextAlarmNotification()
    }

    suspend fun deleteTask(taskId: Long) {
        AlarmScheduler.cancelTask(appContext, taskId)
        val taskWithTimes = dao.getTaskWithTimes(taskId) ?: return
        dao.deleteTask(taskWithTimes.task)
        refreshNextAlarmNotification()
    }

    /** 清除全部闹钟：先取消全部系统闹钟注册，再清空数据库。返回清除的数量 */
    suspend fun deleteAll(): Int {
        val all = dao.getAllTasks()
        all.forEach { AlarmScheduler.cancelTask(appContext, it.task.id) }
        // 计时器不属于数据库里的闹钟，但「清除全部」同样应该让它停下来
        com.example.multitimealarm.scheduler.TimerScheduler.cancel(appContext)
        com.example.multitimealarm.util.TimerStore.clear(appContext)
        dao.deleteAllTasks()
        Log.i(TAG, "已清除全部闹钟（${all.size} 个）")
        refreshNextAlarmNotification()
        return all.size
    }

    /** 导出全部闹钟 JSON（编解码与校验集中在 AlarmBackup，便于单测覆盖） */
    suspend fun exportJson(): String = AlarmBackup.encode(dao.getAllTasks())

    /**
     * 从 JSON 恢复（覆盖当前全部闹钟）。返回恢复的任务数；格式非法抛 [org.json.JSONException]。
     *
     * 顺序很关键：
     * 1. 先把整份 JSON 解析校验完 —— 备份文件有问题时在这里就抛出，**用户现有闹钟一条都不会动**
     * 2. 清空与写入放进同一个事务，中途失败整体回滚
     * 3. 系统闹钟的取消/重注册放在事务提交之后（旧的 timeId 提前记下来，
     *    因为删库后就查不到了；中途进程被杀由冷启动的兜底重调度补上）
     */
    suspend fun restoreJson(json: String): Int {
        val parsed = AlarmBackup.decode(json)
        val oldTimeIds = dao.getAllTasks().flatMap { entry -> entry.times.map { it.id } }
        val newTaskIds = mutableListOf<Long>()
        db.withTransaction {
            dao.deleteAllTasks()
            parsed.entries.forEach { entry ->
                val taskId = dao.insertTask(entry.task)
                newTaskIds.add(taskId)
                entry.times.forEach { dao.insertTime(it.copy(taskId = taskId)) }
            }
        }
        oldTimeIds.forEach { AlarmScheduler.cancelTime(appContext, it) }
        newTaskIds.forEach { AlarmScheduler.rescheduleTask(appContext, it) }
        refreshNextAlarmNotification()
        if (parsed.skippedTasks > 0 || parsed.skippedTimes > 0) {
            Log.w(
                TAG,
                "恢复时跳过 ${parsed.skippedTasks} 条无有效时间点的任务、${parsed.skippedTimes} 个越界时间点",
            )
        }
        Log.i(TAG, "已恢复 ${parsed.count} 个闹钟")
        return parsed.count
    }
}
