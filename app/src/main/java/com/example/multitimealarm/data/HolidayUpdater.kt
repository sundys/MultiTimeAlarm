package com.example.multitimealarm.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.multitimealarm.notify.AlarmNotifier
import com.example.multitimealarm.scheduler.AlarmScheduler
import com.example.multitimealarm.scheduler.HolidayUpdateReceiver
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 法定节假日数据的同步编排。
 *
 * 同步时机：
 * 1. 用户首次打开应用（当年数据缺失时补全；11/25 之后顺带补次年）
 * 2. 每年 11 月 25 日凌晨自动更新一次（[scheduleAnnual] 注册的系统闹钟）
 * 3. 11/25 之后次年数据仍未拿到时，每天 03:00 自动重试（[scheduleRetry]），直到入库或跨年
 * 4. 设置页「关于 → 更新法定假日」手动更新
 *
 * 原则：数据只用于「跳过响铃」这类锦上添花的判断，任何失败都不能让闹钟停摆——
 * 没有数据时按普通日期响铃，已有数据时接口失败继续沿用旧数据。
 */
object HolidayUpdater {

    private const val TAG = "HolidayUpdater"

    private const val PREFS_NAME = "holiday_sync"
    private const val KEY_ATTEMPT_PREFIX = "attempt_"
    private const val KEY_LAST_SUCCESS = "last_success"

    /** 失败后的重试间隔：避免每次冷启动都在后台重复请求同一个失败年份 */
    private const val RETRY_INTERVAL_MS = 6L * 60 * 60 * 1000

    /** 年度自动更新：每年 11 月 25 日 03:00（此时次年放假安排通常已公布） */
    private const val UPDATE_MONTH = 11
    private const val UPDATE_DAY = 25
    private const val UPDATE_HOUR = 3

    /** 年度更新闹钟的 requestCode，与响铃闹钟（时间点 id）分开 */
    private const val REQUEST_CODE = 2_000_001

    /** 次日重试闹钟的 requestCode，与年度更新分开，互不覆盖 */
    private const val RETRY_REQUEST_CODE = 2_000_002

    /**
     * 一次同步的结果。
     *
     * [syncedYears] 成功写入的年份、[failedYears] 失败的年份、[totalDays] 实际写入条数。
     * [message] 是给用户看的简短原因（全部成功时为 null），
     * [notPublishedYears] 明确「还没公布」的年份——这种情况不该当成错误提示。
     */
    data class SyncResult(
        val syncedYears: List<Int>,
        val failedYears: List<Int>,
        val totalDays: Int,
        val message: String?,
        val notPublishedYears: List<Int> = emptyList(),
    ) {
        val success: Boolean get() = failedYears.isEmpty() && syncedYears.isNotEmpty()
    }

    /**
     * 是否处于「关注次年安排」的窗口：每年 11 月 25 日 ~ 12 月 31 日。
     *
     * 次年元旦 / 春节的放假与补班安排通常在 11 月下旬公布；
     * 12 月 31 日之后，原「次年」已变成当年，由 [targetYears] 的当年分支接管。
     */
    fun isAnnualWindow(today: LocalDate = LocalDate.now()): Boolean =
        today.monthValue > UPDATE_MONTH ||
            (today.monthValue == UPDATE_MONTH && today.dayOfMonth >= UPDATE_DAY)

    /**
     * 需要同步的年份：当年；处于年度窗口时再加上次年。
     */
    fun targetYears(today: LocalDate = LocalDate.now()): List<Int> {
        val years = mutableListOf(today.year)
        if (isAnnualWindow(today)) years += today.year + 1
        return years
    }

    /**
     * 冷启动 / 首次进入闹钟列表时调用：只补缺失的年份，失败留给下次。
     * 同时确保年度更新与失败重试的闹钟都已注册（开机、升级后系统会清空闹钟）。
     */
    suspend fun ensureFresh(context: Context) {
        runCatching { scheduleAnnual(context) }
            .onFailure { Log.w(TAG, "注册年度更新闹钟失败", it) }
        val repo = HolidayRepository(context)
        val stored = runCatching { repo.years() }.getOrDefault(emptyList()).toSet()
        val missing = targetYears().filter { it !in stored && !attemptedRecently(context, it) }
        if (missing.isNotEmpty()) {
            val result = refresh(context, missing)
            if (result.failedYears.isNotEmpty()) {
                Log.w(TAG, "节假日同步失败：${result.message}")
            }
        }
        // 11/25 之后次年仍缺失时安排每日重试；数据齐全时顺手取消重试
        syncRetryState(context)
    }

    /**
     * 强制重新拉取指定年份（手动更新与年度自动更新都走这里）。
     *
     * 每个年份独立成败：某一年接口失败不影响另一年；
     * 有任何一年成功就重排全部闹钟，让新的放假 / 补班数据立即生效。
     */
    suspend fun refresh(context: Context, years: List<Int>): SyncResult {
        val appContext = context.applicationContext
        val repo = HolidayRepository(appContext)
        val synced = mutableListOf<Int>()
        val failed = mutableListOf<Int>()
        val failures = mutableListOf<Pair<Int, Throwable>>()
        var totalDays = 0

        for (year in years.distinct()) {
            markAttempt(appContext, year)
            runCatching { repo.syncYear(year) }
                .onSuccess {
                    totalDays += it
                    synced += year
                }
                .onFailure {
                    failed += year
                    failures += year to it
                    Log.w(TAG, "同步 $year 年节假日失败", it)
                }
        }

        if (synced.isNotEmpty()) {
            prefs(appContext).edit()
                .putLong(KEY_LAST_SUCCESS, System.currentTimeMillis())
                .apply()
            applyUpdatedData(appContext)
        }

        return SyncResult(
            syncedYears = synced,
            failedYears = failed,
            totalDays = totalDays,
            message = summarize(failures),
            notPublishedYears = failures
                .filter { it.second is HolidayApi.FetchException.NotPublished }
                .map { it.first },
        )
    }

    /**
     * 根据当前日期与本地数据，决定是否持续做「次年数据」的每日重试。
     *
     * 11/25~12/31 期间次年数据缺失就排明天 03:00 再试；拿到数据或跨年后取消。
     * 这样即使年度闹钟触发时国务院还没公布安排、或接口临时不可用，
     * 也能在公告发布后的下一次重试自动补齐，不需要用户手动打开应用。
     */
    suspend fun syncRetryState(context: Context) {
        val today = LocalDate.now()
        if (!isAnnualWindow(today)) {
            cancelRetry(context)
            return
        }
        val nextYear = today.year + 1
        val stored = runCatching { HolidayRepository(context).years() }
            .getOrDefault(emptyList())
            .toSet()
        if (nextYear in stored) cancelRetry(context) else scheduleRetry(context)
    }

    /** 给用户看的失败原因：一句话，具体堆栈只写日志 */
    private fun summarize(failures: List<Pair<Int, Throwable>>): String? {
        if (failures.isEmpty()) return null
        val errors = failures.map { it.second }
        return when {
            errors.any { it is HolidayApi.FetchException.Network } ->
                "网络不可用，请检查网络连接后重试"
            errors.any { it is HolidayApi.FetchException.Service } ->
                "节假日服务暂时不可用，请稍后重试"
            else -> "节假日安排尚未公布，可稍后再更新"
        }
    }

    /** 数据变化后重排全部闹钟，并刷新「下个闹钟」常驻通知 */
    private suspend fun applyUpdatedData(context: Context) {
        runCatching { AlarmScheduler.rescheduleAll(context, force = true) }
            .onFailure { Log.w(TAG, "节假日更新后重排闹钟失败", it) }
        runCatching { AlarmNotifier.refreshNextAlarmNotification(context) }
            .onFailure { Log.w(TAG, "刷新下个闹钟通知失败", it) }
    }

    /** 注册下一次年度更新；重复调用只会覆盖同一个 PendingIntent，不会叠加 */
    fun scheduleAnnual(context: Context) {
        val zone = ZoneId.systemDefault()
        val now = LocalDateTime.now(zone)
        var target = LocalDate.of(now.year, UPDATE_MONTH, UPDATE_DAY).atTime(UPDATE_HOUR, 0)
        if (!target.isAfter(now)) {
            target = LocalDate.of(now.year + 1, UPDATE_MONTH, UPDATE_DAY).atTime(UPDATE_HOUR, 0)
        }
        setMaintenanceAlarm(context, REQUEST_CODE, target, retry = false)
    }

    /**
     * 年度数据未就绪时的每日重试：下一次 03:00（今天还没到就今天，否则明天）。
     *
     * 用系统闹钟而不是常驻轮询，只在 11/25~12/31 的窗口内存在，
     * 数据一旦入库或跨年就由 [syncRetryState] 取消。
     */
    private fun scheduleRetry(context: Context) {
        val zone = ZoneId.systemDefault()
        val now = LocalDateTime.now(zone)
        var target = now.toLocalDate().atTime(UPDATE_HOUR, 0)
        if (!target.isAfter(now)) {
            target = now.toLocalDate().plusDays(1).atTime(UPDATE_HOUR, 0)
        }
        setMaintenanceAlarm(context, RETRY_REQUEST_CODE, target, retry = true)
    }

    private fun cancelRetry(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        runCatching { am.cancel(maintenancePendingIntent(context, RETRY_REQUEST_CODE, retry = true)) }
    }

    private fun setMaintenanceAlarm(
        context: Context,
        requestCode: Int,
        target: LocalDateTime,
        retry: Boolean,
    ) {
        val triggerAt = target.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        // 维护类任务不需要精确到分秒，允许系统在 Doze 维护窗口内延后执行
        am.setAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            triggerAt,
            maintenancePendingIntent(context, requestCode, retry),
        )
    }

    private fun maintenancePendingIntent(
        context: Context,
        requestCode: Int,
        retry: Boolean,
    ): PendingIntent {
        val intent = Intent(context.applicationContext, HolidayUpdateReceiver::class.java)
        if (retry) intent.putExtra(HolidayUpdateReceiver.EXTRA_RETRY, true)
        return PendingIntent.getBroadcast(
            context.applicationContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun attemptedRecently(context: Context, year: Int): Boolean {
        val at = prefs(context).getLong(KEY_ATTEMPT_PREFIX + year, 0L)
        return at > 0L && System.currentTimeMillis() - at < RETRY_INTERVAL_MS
    }

    private fun markAttempt(context: Context, year: Int) {
        prefs(context).edit().putLong(KEY_ATTEMPT_PREFIX + year, System.currentTimeMillis()).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
