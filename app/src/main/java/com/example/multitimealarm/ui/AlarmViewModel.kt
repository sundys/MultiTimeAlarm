package com.example.multitimealarm.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.multitimealarm.data.AlarmHistoryEntity
import com.example.multitimealarm.data.AlarmRepository
import com.example.multitimealarm.data.AlarmTaskEntity
import com.example.multitimealarm.data.AlarmTimeEntity
import com.example.multitimealarm.data.TaskWithTimes
import com.example.multitimealarm.util.TimeUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** 列表开关乐观覆盖的有效期：超过后一律以数据库为准 */
private const val PENDING_TTL_MS = 1500L

/** 列表页 UI 模型：任务数据 + 预计算好的下次响铃时刻与展示文本（后台线程一次算好，渲染时直接用） */
data class TaskListItem(
    val data: TaskWithTimes,
    val next: Long?,
    /** 下次响铃时间的 HH:mm，无下次触发时为 null */
    val nextTimeText: String?,
    /** 下次响铃日期的 M月d日，无下次触发时为 null */
    val nextDateText: String?,
)

class AlarmViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = AlarmRepository(application)

    /**
     * 乐观开关覆盖层：点击先翻 UI，数据库写入并重发射后自动收敛。
     *
     * 覆盖值**必须有过期时间**：此前条目不主动清除，只在"与库中一致"时自然失效，
     * 于是用户手动打开闹钟后，即使之后它已经响完被系统关闭（库里 enabled=false），
     * 列表仍会被这条旧的 true 覆盖，一直显示开启。
     */
    private data class PendingToggle(val value: Boolean, val at: Long)

    private val pendingEnabled = MutableStateFlow<Map<Long, PendingToggle>>(emptyMap())

    /** 闹钟列表：启用中按下一次响铃时间升序，已停止沉底；排序与文本计算在后台线程 */
    val tasks: StateFlow<List<TaskListItem>> =
        combine(repository.observeAllTasks(), pendingEnabled) { list, pending ->
            list.map { entry ->
                pending[entry.task.id]
                    ?.takeIf { it.value != entry.task.enabled }
                    ?.let { entry.copy(task = entry.task.copy(enabled = it.value)) }
                    ?: entry
            }
        }
            .map { list ->
                list.map { entry ->
                    val next = entry.times
                        .mapNotNull { time -> TimeUtils.nextTriggerAt(entry.task, time) }
                        .minOrNull()
                    TaskListItem(
                        data = entry,
                        next = next,
                        nextTimeText = next?.let { TimeUtils.formatHhmm(it) },
                        nextDateText = next?.let { TimeUtils.formatMonthDay(it) },
                    )
                }.sortedWith(
                    compareBy<TaskListItem> { !it.data.task.enabled }
                        .thenBy { it.next ?: Long.MAX_VALUE }
                )
            }
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 响铃历史：最近 500 条，新的在前 */
    val history: StateFlow<List<AlarmHistoryEntity>> =
        repository.observeHistory()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun clearHistory() {
        viewModelScope.launch { repository.clearHistory() }
    }

    suspend fun loadTask(taskId: Long): TaskWithTimes? =
        repository.getTaskWithTimes(taskId)

    fun saveTask(task: AlarmTaskEntity, times: List<AlarmTimeEntity>, removedTimeIds: List<Long>) {
        viewModelScope.launch {
            if (task.id == 0L) {
                repository.createTask(task, times)
            } else {
                repository.updateTask(task, times, removedTimeIds)
            }
        }
    }

    fun setTaskEnabled(taskId: Long, enabled: Boolean) {
        val stamp = System.currentTimeMillis()
        pendingEnabled.update { it + (taskId to PendingToggle(enabled, stamp)) }
        viewModelScope.launch {
            runCatching { repository.setTaskEnabled(taskId, enabled) }
            // 给数据库 Flow 留出回流时间，然后撤销覆盖；之后一律以库中状态为准
            delay(PENDING_TTL_MS)
            pendingEnabled.update { map ->
                if (map[taskId]?.at == stamp) map - taskId else map
            }
        }
    }

    /**
     * 列表开关的统一切换入口。
     *
     * 开启时先做有效性校验（见 [AlarmRepository.enableTask]）：仅一次闹钟的日期/时间已过、
     * 或任务没有任何时间点时，不开启，改为回调 [onNeedEdit] 让调用方弹出编辑页，
     * 避免用户在列表里开启后得到一个"开关已开但时间点全是关闭"的无效闹钟。
     */
    fun toggleTaskEnabled(taskId: Long, enabled: Boolean, onNeedEdit: (Long) -> Unit) {
        if (!enabled) {
            setTaskEnabled(taskId, false)
            return
        }
        viewModelScope.launch {
            val opened = runCatching { repository.enableTask(taskId) }.getOrDefault(false)
            if (!opened) {
                onNeedEdit(taskId)
                return@launch
            }
            val stamp = System.currentTimeMillis()
            pendingEnabled.update { it + (taskId to PendingToggle(true, stamp)) }
            delay(PENDING_TTL_MS)
            pendingEnabled.update { map ->
                if (map[taskId]?.at == stamp) map - taskId else map
            }
        }
    }

    fun deleteTask(taskId: Long) {
        viewModelScope.launch { repository.deleteTask(taskId) }
    }

    /** 清除全部闹钟（含系统注册与数据库），回调清除的数量 */
    fun clearAllAlarms(onDone: (Int) -> Unit) {
        viewModelScope.launch {
            onDone(repository.deleteAll())
        }
    }

    /** 导出全部闹钟 JSON（在 IO 线程调用） */
    suspend fun exportAlarmsJson(): String = repository.exportJson()

    /** 从 JSON 恢复（覆盖当前），onResult 回调 (恢复数, null) 或 (0, 错误信息) */
    fun restoreAlarmsJson(json: String, onResult: (Int, String?) -> Unit) {
        viewModelScope.launch {
            runCatching { repository.restoreJson(json) }
                .onSuccess { onResult(it, null) }
                .onFailure { onResult(0, it.message ?: "恢复失败") }
        }
    }

    /** 小憩倒计时：N 分钟后响一次，实现为一次性单时间点任务（自动纳入开机恢复等既有机制） */
    fun createNapTask(minutes: Int) {
        viewModelScope.launch {
            val trigger = java.util.Calendar.getInstance().apply {
                add(java.util.Calendar.MINUTE, minutes)
            }
            val dateEpochDay = java.time.Instant.ofEpochMilli(trigger.timeInMillis)
                .atZone(java.time.ZoneId.systemDefault())
                .toLocalDate().toEpochDay()
            val task = AlarmTaskEntity(
                name = "小憩 $minutes 分钟",
                type = com.example.multitimealarm.data.TaskType.ONCE,
                dateEpochDay = dateEpochDay,
                vibrate = true,
                isNap = true,
            )
            val time = AlarmTimeEntity(
                taskId = 0L,
                hour = trigger.get(java.util.Calendar.HOUR_OF_DAY),
                minute = trigger.get(java.util.Calendar.MINUTE),
            )
            repository.createTask(task, listOf(time))
        }
    }
}
