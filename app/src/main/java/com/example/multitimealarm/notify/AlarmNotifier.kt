package com.example.multitimealarm.notify

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.multitimealarm.R
import com.example.multitimealarm.data.AlarmTaskEntity
import com.example.multitimealarm.data.AlarmTimeEntity
import com.example.multitimealarm.ring.RingActivity

object AlarmNotifier {

    private const val CHANNEL_ID = "alarm_ring"
    /** 前台服务启动失败时的兜底通知 id（与 RingService 的响铃/错过通知错开） */
    private const val FALLBACK_NOTIFICATION_ID = 1003

    /** 「下个闹钟」常驻通知：渠道与 id 都与响铃通知分开，可单独开关 */
    private const val NEXT_ALARM_CHANNEL_ID = "next_alarm"
    private const val NEXT_ALARM_NOTIFICATION_ID = 1004

    private const val PREFS_NAME = "app_settings"
    private const val KEY_NEXT_ALARM_NOTIFY = "next_alarm_notify"

    fun ensureChannel(context: Context) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.alarm_channel_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.alarm_channel_desc)
            // 不再调用 setBypassDnd(true)：它需要 ACCESS_NOTIFICATION_POLICY（通知策略访问），
            // 本应用没有声明该权限，渠道上的这个标记不会生效；
            // 免打扰下能否响铃由用户的渠道设置决定，渠道本身已是 IMPORTANCE_HIGH。
        }
        context.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(channel)
    }

    /**
     * 「下个闹钟」常驻通知的渠道：低优先级、无声无振动。
     *
     * 刻意不用 IMPORTANCE_MIN：MIUI / ColorOS / EMUI 等 ROM 会把 MIN 渠道的通知折叠进
     * 「不重要通知」，或在部分版本里直接不显示，用户就看不到下个闹钟了。
     * 渠道重要性创建后不可修改，因此这里固定 LOW，只保留通知栏可见、不打扰。
     */
    private fun ensureNextAlarmChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(NEXT_ALARM_CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            NEXT_ALARM_CHANNEL_ID,
            "下个闹钟",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "在下拉通知栏常驻显示下一个响铃闹钟的日期与时间"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        runCatching { manager.createNotificationChannel(channel) }
    }

    /** 设置页开关：是否常驻显示「下个闹钟」通知（默认关闭，升级后不打扰用户） */
    fun isNextAlarmNotificationEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_NEXT_ALARM_NOTIFY, false)

    fun setNextAlarmNotificationEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_NEXT_ALARM_NOTIFY, enabled).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * 刷新「下个闹钟」常驻通知。
     *
     * 需要在这些时机调用：开关变化、新建 / 修改 / 启停 / 删除闹钟、恢复备份、
     * 开机或系统时间变化后的重调度、闹钟响铃后重新排程、应用冷启动。
     *
     * 文本用绝对日期（`12月4号 周五 15:30`），通知长期挂着也不会跨天失真；
     * 下一次闹钟变化时会被重新刷新。
     */
    suspend fun refreshNextAlarmNotification(context: Context) {
        val appContext = context.applicationContext
        if (!isNextAlarmNotificationEnabled(appContext)) {
            runCatching {
                NotificationManagerCompat.from(appContext).cancel(NEXT_ALARM_NOTIFICATION_ID)
            }
            return
        }
        // 任何数据库/计算异常都不应影响闹钟本身，最坏情况只是这条通知不更新
        val next = runCatching {
            val db = com.example.multitimealarm.data.AppDatabase.getInstance(appContext)
            // 「下个闹钟」必须与调度用同一份节假日视图，否则通知显示的时间可能被排除规则跳过
            val calendar = com.example.multitimealarm.data.HolidayCalendar.from(
                db.holidayDao().getAll()
            )
            db.alarmDao()
                .getEnabledTasks()
                .flatMap { entry ->
                    entry.times.mapNotNull { time ->
                        com.example.multitimealarm.util.TimeUtils
                            .nextTriggerAt(entry.task, time, calendar = calendar)
                    }
                }
                .minOrNull()
        }.getOrNull()
        val text = if (next != null) {
            "下个闹钟 " + com.example.multitimealarm.util.TimeUtils.formatNextAlarmText(next)
        } else {
            "暂无已开启的闹钟"
        }
        postNextAlarmNotification(appContext, text)
    }

    @SuppressLint("MissingPermission")
    private fun postNextAlarmNotification(context: Context, text: String) {
        if (!canPostNotifications(context)) return
        ensureNextAlarmChannel(context)
        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent(context, com.example.multitimealarm.MainActivity::class.java)
        val contentIntent = PendingIntent.getActivity(
            context,
            NEXT_ALARM_NOTIFICATION_ID,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, NEXT_ALARM_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("多时闹钟")
            .setContentText(text)
            // 国产 ROM 常把通知内容行压窄，长文本用 BigText 展开仍可完整看到
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setContentIntent(contentIntent)
            .build()
        runCatching {
            NotificationManagerCompat.from(context).notify(NEXT_ALARM_NOTIFICATION_ID, notification)
        }
    }

    /** 是否允许全屏意图（Android 14+ 需用户授权，低版本默认允许） */
    fun canUseFullScreenIntent(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 34) return true
        return NotificationManagerCompat.from(context).canUseFullScreenIntent()
    }

    /** 发出响铃：改为启动前台服务（服务内发通知+播放铃声），不依赖响铃页是否被 ROM 放行 */
    fun notifyRing(context: Context, task: AlarmTaskEntity, time: AlarmTimeEntity) {
        ensureChannel(context)
        val started = com.example.multitimealarm.ring.RingService.start(
            context,
            time,
            task,
            time.snoozeCount,
        )
        // Android 12+ 后台启动前台服务受限、部分 ROM 直接拒绝启动时，
        // 前台服务会起不来 → 连通知都不会有。这里降级为一条高优先级通知，保证闹钟至少能被看到。
        if (!started) postFallbackRingNotification(context, task, time)
    }

    /** 前台服务启动失败时的兜底通知（权限已在 canPostNotifications 中显式检查） */
    @SuppressLint("MissingPermission")
    private fun postFallbackRingNotification(
        context: Context,
        task: AlarmTaskEntity,
        time: AlarmTimeEntity,
    ) {
        val manager = NotificationManagerCompat.from(context)
        if (!canPostNotifications(context)) return
        val contentIntent = PendingIntent.getActivity(
            context,
            time.id.toInt(),
            ringActivityIntent(
                context, time.id, task.name,
                task.snoozeMinutes, task.snoozeMaxCount, time.snoozeCount,
                task.note, task.vibrate,
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(task.name.ifBlank { context.getString(R.string.default_task_name) })
            .setContentText("提醒时间到，点击查看")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(FALLBACK_NOTIFICATION_ID, notification) }
    }

    private fun canPostNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    fun ringActivityIntent(
        context: Context,
        timeId: Long,
        taskName: String,
        snoozeMinutes: Int = 5,
        snoozeMaxCount: Int = 3,
        snoozeCount: Int = 0,
        note: String = "",
        vibrate: Boolean = true,
    ): Intent = Intent(context, RingActivity::class.java).apply {
        putExtra(RingActivity.EXTRA_TIME_ID, timeId)
        putExtra(RingActivity.EXTRA_TASK_NAME, taskName)
        putExtra(RingActivity.EXTRA_TASK_NOTE, note)
        putExtra(RingActivity.EXTRA_SNOOZE_MINUTES, snoozeMinutes)
        putExtra(RingActivity.EXTRA_SNOOZE_MAX_COUNT, snoozeMaxCount)
        putExtra(RingActivity.EXTRA_SNOOZE_COUNT, snoozeCount)
        putExtra(RingActivity.EXTRA_VIBRATE, vibrate)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** 取消兜底通知（前台服务通知由 RingService 自己管理） */
    fun cancel(context: Context) {
        NotificationManagerCompat.from(context).cancel(FALLBACK_NOTIFICATION_ID)
    }
}
