package com.example.multitimealarm.notify

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * 一项「响铃保障」检查结果。
 *
 * [critical] = true 表示会直接导致"到点没有提示"，其余只是降低可靠性。
 */
data class AlarmHealthIssue(
    val title: String,
    val detail: String,
    val critical: Boolean,
)

/**
 * 响铃保障自检：把"用户以为设好了、实际到点可能不响"的系统设置集中检查一遍。
 *
 * 只做能可靠检测的项目（通知、渠道、全屏意图、精确闹钟、电池优化）；
 * 自启动 / 后台运行这类厂商私有权限无法通用检测，仍在设置页里做人工引导。
 */
object AlarmHealth {

    private const val RING_CHANNEL_ID = "alarm_ring"

    /** 按严重程度返回当前存在的问题；空列表表示没有发现问题 */
    fun issues(context: Context): List<AlarmHealthIssue> {
        val issues = mutableListOf<AlarmHealthIssue>()

        if (!notificationsAllowed(context)) {
            issues += AlarmHealthIssue(
                title = "通知权限未开启",
                detail = "到点不会有任何通知提示，只能在锁屏界面看到响铃页",
                critical = true,
            )
        } else if (isRingChannelMuted(context)) {
            issues += AlarmHealthIssue(
                title = "闹钟通知渠道被关闭",
                detail = "系统通知设置里把这个渠道重新打开，否则到点没有提示",
                critical = true,
            )
        }

        if (!canFullScreen(context)) {
            issues += AlarmHealthIssue(
                title = "全屏通知未授权",
                detail = "锁屏时不会自动弹出响铃页（铃声与通知仍会响），需要全屏提醒请在系统设置里允许",
                critical = false,
            )
        }

        if (!ignoringBattery(context)) {
            issues += AlarmHealthIssue(
                title = "未忽略电池优化",
                detail = "省电策略可能在休眠时延迟或拦截提醒",
                critical = false,
            )
        }

        if (!exactAlarmAllowed(context)) {
            issues += AlarmHealthIssue(
                title = "精确闹钟未授权",
                detail = "锁屏/休眠时可能不响或明显延迟，请在系统设置里允许「闹钟和提醒」",
                critical = true,
            )
        }

        // 影响"能不能响"的排在前面，同级保持上面的检查顺序
        return issues.sortedByDescending { it.critical }
    }

    /** 通知总开关 + Android 13 的运行时权限 */
    fun notificationsAllowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    /**
     * 响铃通知渠道是否被用户单独关掉（应用级开关开着也会发生）。
     *
     * 渠道不存在说明还没创建（首次启动前），按"没有关闭"处理。
     */
    fun isRingChannelMuted(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        val channel = manager.getNotificationChannel(RING_CHANNEL_ID) ?: return false
        return channel.importance == NotificationManager.IMPORTANCE_NONE
    }

    /** Android 14+ 需要用户授予全屏意图权限；低版本默认允许 */
    fun canFullScreen(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 34) return true
        return runCatching { NotificationManagerCompat.from(context).canUseFullScreenIntent() }
            .getOrDefault(true)
    }

    fun ignoringBattery(context: Context): Boolean {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return true
        return powerManager.isIgnoringBatteryOptimizations(context.packageName)
    }

    /** Android 12+ 精确闹钟权限（声明了 USE_EXACT_ALARM 时通常恒为 true） */
    fun exactAlarmAllowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return true
        return alarmManager.canScheduleExactAlarms()
    }
}
