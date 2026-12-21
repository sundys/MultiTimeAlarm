package com.example.multitimealarm.notify

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.multitimealarm.R
import com.example.multitimealarm.data.AlarmTaskEntity
import com.example.multitimealarm.data.AlarmTimeEntity
import com.example.multitimealarm.ring.RingActivity

object AlarmNotifier {

    private const val TAG = "AlarmNotifier"

    private const val CHANNEL_ID = "alarm_ring"

    /**
     * 兜底响铃渠道：前台服务启动失败时由系统直接播放闹钟铃声。
     *
     * 与正常响铃渠道分开，因为渠道声音一旦创建就不可修改；
     * 这条渠道必须带声音，否则"服务没起来"就等同于"完全静默"。
     */
    private const val FALLBACK_CHANNEL_ID = "alarm_ring_fallback"

    /** 前台服务启动失败时的兜底通知 id（与 RingService 的响铃/错过通知错开） */
    private const val FALLBACK_NOTIFICATION_ID = 1003

    /** 「下个闹钟」常驻通知：渠道与 id 都与响铃通知分开，可单独开关 */
    private const val NEXT_ALARM_CHANNEL_ID = "next_alarm_v2"
    /** 旧渠道（LOW 重要性）：国产 ROM 不会在状态栏左上角显示其通知图标，升级后清理 */
    private const val LEGACY_NEXT_ALARM_CHANNEL_ID = "next_alarm"
    private const val NEXT_ALARM_NOTIFICATION_ID = 1004

    /** 倒计时每分钟刷新一次的闹钟请求码 */
    private const val NEXT_ALARM_TICK_REQUEST_CODE = 1005
    private const val MINUTE_MS = 60_000L

    private const val PREFS_NAME = "app_settings"
    private const val KEY_NEXT_ALARM_NOTIFY = "next_alarm_notify"

    fun ensureChannel(context: Context) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.alarm_channel_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.alarm_channel_desc)
            // 锁屏可见：全屏响铃页/响铃通知在锁屏上要能直接看到
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            // 不再调用 setBypassDnd(true)：它需要 ACCESS_NOTIFICATION_POLICY（通知策略访问），
            // 本应用没有声明该权限，渠道上的这个标记不会生效；
            // 免打扰下能否响铃由用户的渠道设置决定，渠道本身已是 IMPORTANCE_HIGH。
        }
        runCatching {
            context.getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
        ensureFallbackChannel(context)
    }

    /**
     * 兜底渠道：系统直接播放闹钟铃声与振动。
     *
     * 前台服务被 Android 12+ 的后台启动限制拒绝时，这是唯一还能出声的路径；
     * 渠道声音只在这里设置一次（之后不可改），用系统默认闹钟铃声 + USAGE_ALARM。
     */
    private fun ensureFallbackChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(FALLBACK_CHANNEL_ID) != null) return
        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val channel = NotificationChannel(
            FALLBACK_CHANNEL_ID,
            "闹钟响铃（兜底）",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "响铃服务无法启动时，由系统直接播放闹钟铃声"
            setSound(soundUri, attributes)
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 600, 400)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        runCatching { manager.createNotificationChannel(channel) }
    }

    /**
     * 「下个闹钟」常驻通知的渠道：无声无振动，但在状态栏左上角显示闹钟图标。
     *
     * 刻意用 DEFAULT 而不是 LOW / MIN：MIUI / HyperOS / ColorOS 等 ROM 会把低重要性渠道的
     * 通知折叠进「不重要通知」，状态栏不显示通知图标，用户就看不到桌面左上角的闹钟图标了。
     * 渠道重要性创建后不可修改，因此改用新渠道 ID（next_alarm_v2）并清理旧渠道。
     * 渠道本身关闭声音与振动，仍然是静默通知。
     */
    private fun ensureNextAlarmChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(NEXT_ALARM_CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            NEXT_ALARM_CHANNEL_ID,
            "下个闹钟",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "在下拉通知栏常驻显示下一个响铃闹钟的日期与时间，并在状态栏显示闹钟图标"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        runCatching {
            manager.createNotificationChannel(channel)
            manager.deleteNotificationChannel(LEGACY_NEXT_ALARM_CHANNEL_ID)
        }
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
            cancelNextAlarmTick(appContext)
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
        val now = System.currentTimeMillis()
        val text = if (next != null) {
            val base = "下个闹钟 " +
                com.example.multitimealarm.util.TimeUtils.formatNextAlarmText(next)
            // 60 分钟以内追加「X分后响铃 / 即将响铃」，超过 60 分钟只显示原有内容
            val remaining = com.example.multitimealarm.util.TimeUtils
                .formatRemainingText(next, now)
            if (remaining != null) "$base，$remaining" else base
        } else {
            "暂无已开启的闹钟"
        }
        val posted = postNextAlarmNotification(appContext, text)
        if (posted && next != null) {
            scheduleNextAlarmTick(appContext, next, now)
        } else {
            cancelNextAlarmTick(appContext)
        }
    }

    /**
     * 安排下一次刷新「下个闹钟」通知的闹钟。
     *
     * 倒计时是相对时间，常驻通知不刷新就会过期：
     * - 距响铃 60 分钟以上：只安排到进入 60 分钟窗口的那一刻，之后才开始倒计时
     * - 60 分钟以内：每个整分钟刷新一次，保证「X分后响铃」及时变化
     * 没有通知权限 / 通知关闭 / 无下个闹钟时由调用方取消这个闹钟。
     */
    private fun scheduleNextAlarmTick(context: Context, next: Long, now: Long) {
        val remain = next - now
        if (remain <= 0L) {
            cancelNextAlarmTick(context)
            return
        }
        val triggerAt = if (remain >= com.example.multitimealarm.util.TimeUtils.COUNTDOWN_WINDOW_MS) {
            next - com.example.multitimealarm.util.TimeUtils.COUNTDOWN_WINDOW_MS + 1L
        } else {
            now + (MINUTE_MS - now % MINUTE_MS)
        }
        runCatching {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = nextAlarmTickPendingIntent(context)
            val canExact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
            val exactOk = canExact && runCatching {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }.isSuccess
            if (!exactOk) {
                // 缺少精确闹钟权限时降级：通知倒计时刷新晚几分钟不影响响铃本身
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
        }.onFailure { Log.w(TAG, "安排下个闹钟通知刷新失败", it) }
    }

    private fun cancelNextAlarmTick(context: Context) {
        runCatching {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(nextAlarmTickPendingIntent(context))
        }
    }

    private fun nextAlarmTickPendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            NEXT_ALARM_TICK_REQUEST_CODE,
            Intent(context, NextAlarmTickReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    @SuppressLint("MissingPermission")
    private fun postNextAlarmNotification(context: Context, text: String): Boolean {
        if (!canPostNotifications(context)) return false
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
            .setSmallIcon(R.drawable.ic_stat_alarm)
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
        return runCatching {
            NotificationManagerCompat.from(context).notify(NEXT_ALARM_NOTIFICATION_ID, notification)
        }.onFailure { Log.w(TAG, "发送下个闹钟通知失败", it) }.isSuccess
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
        // 前台服务会起不来 → 连通知都不会有。这里降级为一条**带闹钟声音**的通知，
        // 保证锁屏/黑屏下至少能听到提醒。
        if (!started) {
            postFallbackRingNotification(
                context,
                timeId = time.id,
                taskName = task.name,
                snoozeMinutes = task.snoozeMinutes,
                snoozeMaxCount = task.snoozeMaxCount,
                snoozeCount = time.snoozeCount,
                note = task.note,
                vibrate = task.vibrate,
            )
        }
    }

    /**
     * 兜底响铃通知：前台服务启动失败时使用。
     *
     * 走 [FALLBACK_CHANNEL_ID]（渠道自带闹钟铃声与振动），并带全屏意图，
     * 这样即使进程无法长期存活，系统也会替我们出声并给出可点击的响铃入口。
     */
    @SuppressLint("MissingPermission")
    fun postFallbackRingNotification(
        context: Context,
        timeId: Long,
        taskName: String,
        snoozeMinutes: Int,
        snoozeMaxCount: Int,
        snoozeCount: Int,
        note: String,
        vibrate: Boolean,
    ) {
        if (!canPostNotifications(context)) return
        ensureFallbackChannel(context)
        val manager = NotificationManagerCompat.from(context)
        val contentIntent = PendingIntent.getActivity(
            context,
            (timeId and 0x7fffffffL).toInt(),
            ringActivityIntent(
                context, timeId, taskName,
                snoozeMinutes, snoozeMaxCount, snoozeCount, note, vibrate,
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, FALLBACK_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_alarm)
            .setContentTitle(taskName.ifBlank { context.getString(R.string.default_task_name) })
            .setContentText("提醒时间到，点击查看")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(contentIntent)
            .setFullScreenIntent(contentIntent, true)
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
