package com.example.multitimealarm.scheduler

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 系统事件触发的全量重调度。
 *
 * 以下五种系统事件都会让本包已注册的闹钟失效或算错，必须重新注册一遍：
 * - 开机完成（BOOT_COMPLETED）：重启后系统不保留任何 AlarmManager 注册
 * - App 被更新（MY_PACKAGE_REPLACED）：**包被替换时系统会清空该包的全部闹钟**，
 *   不清的话用户更新完不打开 App 就一直不会响
 * - 时区变更（TIMEZONE_CHANGED）：闹钟按绝对时刻注册，「每天 8:00」会随新时区漂移
 * - 系统时间被改（TIME_SET）：同理
 * - 重新授予精确闹钟权限（SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED，Android 12+）：
 *   权限被撤销时系统会**删除本包已注册的全部精确闹钟**，授权后不补排就要等下次开机
 *
 * 这些都是 Android 8+ 允许静态注册的隐式广播例外，可以直接在清单里声明。
 */
class BootReceiver : BroadcastReceiver() {

    private val rescheduleActions = setOf(
        Intent.ACTION_BOOT_COMPLETED,
        // 重启后用户首次解锁前：只能读 device-protected 存储，走快照恢复
        Intent.ACTION_LOCKED_BOOT_COMPLETED,
        Intent.ACTION_MY_PACKAGE_REPLACED,
        Intent.ACTION_TIMEZONE_CHANGED,
        Intent.ACTION_TIME_CHANGED,
        // 系统常量在 API 31 才公开，但它是编译期内联的字符串，低版本上只是永远收不到
        AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
    )

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in rescheduleActions) return
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (intent.action == Intent.ACTION_LOCKED_BOOT_COMPLETED || !isUserUnlocked(appContext)) {
                    // 直接启动阶段：Room 与普通 SharedPreferences 均不可用，
                    // 只按 device-protected 快照把已排好的绝对触发时刻恢复给系统
                    runCatching { AlarmScheduler.restoreFromDirectBoot(appContext) }
                        .onFailure { Log.e(TAG, "直接启动恢复闹钟失败", it) }
                    return@launch
                }
                // 调度异常只记日志，避免崩溃循环
                runCatching {
                    // 先补记漏响（关机期间 / 被系统清掉的那些），再重排；
                    // 顺序反了会被重排覆盖掉计划表，漏响就查不到了
                    MissedAlarmChecker.checkAndRecord(appContext)
                }.onFailure { Log.e(TAG, "漏响检测失败（${intent.action}）", it) }
                runCatching {
                    // force：这些事件发生后系统侧的注册已经不可信，必须按当前时区重算
                    AlarmScheduler.rescheduleAll(appContext, force = true)
                }.onFailure { Log.e(TAG, "系统事件重调度失败（${intent.action}）", it) }
                // 倒计时闹钟同样会被系统清空，按持久化的结束时刻补注册
                runCatching {
                    TimerScheduler.restore(appContext)
                }.onFailure { Log.e(TAG, "倒计时恢复失败（${intent.action}）", it) }
                // 更新安装完成后（进程已被替换）清理下载目录里的安装包
                runCatching {
                    com.example.multitimealarm.util.UpdateDownloader
                        .cleanupInstalledApks(appContext)
                }.onFailure { Log.w(TAG, "清理安装包失败", it) }
                // 系统事件后「下个闹钟」可能整体变了，刷新常驻通知
                runCatching {
                    com.example.multitimealarm.notify.AlarmNotifier
                        .refreshNextAlarmNotification(appContext)
                }.onFailure { Log.w(TAG, "刷新下个闹钟通知失败", it) }
                // 开机 / 应用更新同样会清掉本包注册的全部闹钟，年度节假日更新任务要重新登记
                runCatching {
                    com.example.multitimealarm.data.HolidayUpdater
                        .scheduleAnnual(appContext)
                }.onFailure { Log.w(TAG, "重排年度节假日更新失败", it) }
                // 11/25 之后如次年数据仍缺失，恢复每日重试（重启会清掉之前的注册）
                runCatching {
                    com.example.multitimealarm.data.HolidayUpdater
                        .syncRetryState(appContext)
                }.onFailure { Log.w(TAG, "恢复节假日重试失败", it) }
            } finally {
                pendingResult.finish()
            }
        }
    }

    /** 当前用户是否已解锁；未解锁时只能访问 device-protected 存储 */
    private fun isUserUnlocked(context: Context): Boolean = runCatching {
        context.getSystemService(android.os.UserManager::class.java)?.isUserUnlocked ?: true
    }.getOrDefault(true)

    private companion object {
        const val TAG = "BootReceiver"
    }
}
