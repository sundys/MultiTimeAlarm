package com.example.multitimealarm.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.multitimealarm.data.AlarmHistoryEntity
import com.example.multitimealarm.data.AlarmRepository
import com.example.multitimealarm.data.AlarmTaskEntity
import com.example.multitimealarm.data.AlarmTimeEntity
import com.example.multitimealarm.data.TaskType
import com.example.multitimealarm.data.TaskWithTimes
import com.example.multitimealarm.scheduler.TimerScheduler
import com.example.multitimealarm.util.TimeUtils
import com.example.multitimealarm.util.TimerStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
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
    private val appContext = application.applicationContext

    // ============ 计时 Tab：倒计时状态 ============

    /** 倒计时剩余毫秒；null 表示未开始，圆形框显示第一行调节器的时间 */
    private val _timerRemaining = MutableStateFlow<Long?>(null)
    val timerRemaining: StateFlow<Long?> = _timerRemaining.asStateFlow()

    private val _timerRunning = MutableStateFlow(false)
    val timerRunning: StateFlow<Boolean> = _timerRunning.asStateFlow()

    private var timerEndAt = 0L
    private var timerJob: Job? = null

    init {
        restoreTimer()
    }

    /**
     * 乐观开关覆盖层：点击先翻 UI，数据库写入并重发射后自动收敛。
     *
     * 覆盖值**必须有过期时间**：此前条目不主动清除，只在"与库中一致"时自然失效，
     * 于是用户手动打开闹钟后，即使之后它已经响完被系统关闭（库里 enabled=false），
     * 列表仍会被这条旧的 true 覆盖，一直显示开启。
     */
    private data class PendingToggle(val value: Boolean, val at: Long)

    private val pendingEnabled = MutableStateFlow<Map<Long, PendingToggle>>(emptyMap())

    /**
     * 每分钟对齐一次的心跳。
     *
     * 列表里的「下次响铃 HH:mm / M月d日」是订阅那一刻算出来的，只靠数据库变更驱动重算；
     * 用户在列表页停留过夜、或应用长时间在后台时数据没有变化，文本就会停在旧时刻，
     * 看起来像"下一次"已经过去了。这里补一条时钟驱动，保证文本随时间前进。
     */
    private val minuteTick: Flow<Unit> = flow {
        while (currentCoroutineContext().isActive) {
            emit(Unit)
            // 对齐到下一个整分钟，08:00 这类边界能及时翻页；+50ms 避免整分钟瞬间 delay(0) 空转
            delay(60_000L - System.currentTimeMillis() % 60_000L + 50L)
        }
    }

    /** 闹钟列表：启用中按下一次响铃时间升序，已停止沉底；排序与文本计算在后台线程 */
    val tasks: StateFlow<List<TaskListItem>> =
        combine(
            repository.observeAllTasks(),
            pendingEnabled,
            minuteTick,
            // 节假日数据变化（首次同步 / 年度更新 / 手动更新）后列表要立刻按新规则重算
            repository.observeHolidayCalendar(),
        ) { list, pending, _, holidayCalendar ->
            val applied = list.map { entry ->
                pending[entry.task.id]
                    ?.takeIf { it.value != entry.task.enabled }
                    ?.let { entry.copy(task = entry.task.copy(enabled = it.value)) }
                    ?: entry
            }
            applied to holidayCalendar
        }
            .map { (list, holidayCalendar) ->
                list.map { entry ->
                    val next = entry.times
                        .mapNotNull { time ->
                            TimeUtils.nextTriggerAt(entry.task, time, calendar = holidayCalendar)
                        }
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

    /** 计时 Tab：按日期提醒的倒计时任务（只包含通过「创建」菜单添加的条目） */
    val countdownTasks: StateFlow<List<TaskListItem>> =
        tasks
            .map { list -> list.filter { it.data.task.isCountdown } }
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

    /** 关闭任务：先把开关翻过去，数据库写入并重发射后以库中状态为准 */
    private fun disableTask(taskId: Long) {
        val stamp = System.currentTimeMillis()
        pendingEnabled.update { it + (taskId to PendingToggle(false, stamp)) }
        viewModelScope.launch {
            runCatching { repository.disableTask(taskId) }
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
     * 开启时先做有效性校验（见 [AlarmRepository.enableTask]）：单次闹钟的日期/时间已过、
     * 或任务没有任何时间点时，不开启，改为回调 [onNeedEdit] 让调用方弹出编辑页，
     * 避免用户在列表里开启后得到一个"开关已开但时间点全是关闭"的无效闹钟。
     */
    fun toggleTaskEnabled(taskId: Long, enabled: Boolean, onNeedEdit: (Long) -> Unit) {
        if (!enabled) {
            disableTask(taskId)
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

    /**
     * 补发/刷新设置里开启的「下个闹钟」常驻通知（开关关闭时是空操作）。
     * 这类通知可能被 ROM 清理或被用户划掉，回到前台时重发一次即可恢复。
     */
    fun refreshNextAlarmNotification() {
        viewModelScope.launch(Dispatchers.IO) {
            com.example.multitimealarm.notify.AlarmNotifier.refreshNextAlarmNotification(appContext)
        }
    }

    /** 清除全部闹钟（含系统注册与数据库），回调清除的数量 */
    fun clearAllAlarms(onDone: (Int) -> Unit) {
        viewModelScope.launch {
            val count = repository.deleteAll()
            // 计时器不在数据库里，但同样属于"全部清空"的范围，界面状态一并重置
            resetTimer()
            onDone(count)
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

    /** 创建倒计时任务：指定日期时间提醒一次，显示在计时 Tab 列表 */
    fun createCountdownTask(
        name: String,
        dateEpochDay: Long,
        hour: Int,
        minute: Int,
        note: String = "",
    ) {
        viewModelScope.launch {
            val task = AlarmTaskEntity(
                name = name,
                type = TaskType.ONCE,
                dateEpochDay = dateEpochDay,
                isCountdown = true,
                note = note,
            )
            val time = AlarmTimeEntity(taskId = 0L, hour = hour, minute = minute)
            repository.createTask(task, listOf(time))
        }
    }

    /** 编辑倒计时任务：更新名称/日期/时间（含农历备注），并按新时刻重新调度 */
    fun updateCountdownTask(
        taskId: Long,
        name: String,
        dateEpochDay: Long,
        hour: Int,
        minute: Int,
        note: String = "",
    ) {
        viewModelScope.launch {
            repository.updateCountdownTask(taskId, name, dateEpochDay, hour, minute, note)
        }
    }

    // ============ 计时 Tab：倒计时控制 ============

    /** 按调节器设置的总时长开始倒计时；时长非法时返回 false */
    fun startTimer(totalMillis: Long): Boolean {
        if (totalMillis <= 0L) return false
        timerJob?.cancel()
        timerEndAt = System.currentTimeMillis() + totalMillis
        TimerStore.setEndAt(appContext, timerEndAt)
        // 到点响铃交给系统闹钟，界面只做显示
        TimerScheduler.schedule(appContext, timerEndAt)
        _timerRemaining.value = totalMillis
        _timerRunning.value = true
        launchTimerTicker()
        return true
    }

    /** 停止倒计时：取消系统闹钟，剩余时间定格在圆形框中 */
    fun stopTimer() {
        timerJob?.cancel()
        timerJob = null
        TimerScheduler.cancel(appContext)
        TimerStore.clear(appContext)
        _timerRunning.value = false
    }

    /** 重置：停止并让圆形框回到第一行调节器的时间 */
    fun resetTimer() {
        stopTimer()
        _timerRemaining.value = null
    }

    /** 未在计时时调整时/分/秒：圆形框同步为调节器的时间 */
    fun onTimerTimeChanged() {
        if (!_timerRunning.value) _timerRemaining.value = null
    }

    private fun launchTimerTicker() {
        timerJob = viewModelScope.launch {
            while (isActive) {
                val left = timerEndAt - System.currentTimeMillis()
                if (left <= 0L) {
                    // 响铃由系统闹钟触发，这里只把显示收敛到 00:00:00。
                    // 不清除 TimerStore：到点广播可能与本协程同时到达，由 TimerReceiver 负责清理。
                    _timerRemaining.value = 0L
                    _timerRunning.value = false
                    break
                }
                _timerRemaining.value = left
                delay(200L)
            }
        }
    }

    /** 进程重建后恢复仍在进行的倒计时；已结束的残留状态直接清掉 */
    private fun restoreTimer() {
        val endAt = TimerStore.endAt(appContext)
        if (endAt <= 0L) return
        if (endAt > System.currentTimeMillis()) {
            timerEndAt = endAt
            _timerRemaining.value = endAt - System.currentTimeMillis()
            _timerRunning.value = true
            // 系统闹钟在进程被杀后依然存在，这里再注册一次是幂等的保险
            TimerScheduler.schedule(appContext, endAt)
            launchTimerTicker()
        } else {
            TimerStore.clear(appContext)
        }
    }
}
