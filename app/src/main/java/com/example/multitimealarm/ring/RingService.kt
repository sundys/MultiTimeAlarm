package com.example.multitimealarm.ring

import android.annotation.SuppressLint
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.multitimealarm.R
import com.example.multitimealarm.data.AlarmTimeEntity
import com.example.multitimealarm.data.AlarmTaskEntity

/**
 * 响铃前台服务：铃声与振动由前台服务承载，
 * 即使 ROM 拦截了响铃页弹出，进程仍为前台重要性（不会被缓存回收处决），铃声持续播放。
 */
class RingService : Service() {

    companion object {
        private const val TAG = "RingService"
        private const val NOTIFICATION_ID = 1001
        /** 响铃超时后留下的"错过闹钟"通知（与响铃通知区分，便于各自取消） */
        private const val MISSED_NOTIFICATION_ID = 1002
        private const val CHANNEL_ID = "alarm_ring"

        /**
         * 最长响铃时长。超时只是停止铃声与振动，并换一条可点击的"错过闹钟"通知，
         * 不再像以前那样连通知一起消失——否则用户错过 3 分钟后就没有任何痕迹。
         */
        private const val TIMEOUT_MS = 10 * 60_000L

        const val ACTION_STOP = "com.example.multitimealarm.ring.STOP"
        const val EXTRA_TIME_ID = "time_id"
        const val EXTRA_TASK_NAME = "task_name"
        const val EXTRA_SNOOZE_MINUTES = "snooze_minutes"
        const val EXTRA_SNOOZE_MAX_COUNT = "snooze_max_count"
        const val EXTRA_SNOOZE_COUNT = "snooze_count"
        const val EXTRA_TASK_NOTE = "task_note"
        const val EXTRA_VIBRATE = "vibrate"

        @Volatile
        var isRinging: Boolean = false
            private set

        fun start(
            context: Context,
            time: AlarmTimeEntity,
            task: AlarmTaskEntity,
            snoozeCount: Int,
        ): Boolean = start(
            context,
            time.id,
            task.name,
            task.snoozeMinutes,
            task.snoozeMaxCount,
            snoozeCount,
            task.note,
            task.vibrate,
        )

        /** @return 前台服务是否成功启动；失败时调用方应降级为普通通知，避免闹钟彻底静默 */
        fun start(
            context: Context,
            timeId: Long,
            taskName: String,
            snoozeMinutes: Int,
            snoozeMaxCount: Int,
            snoozeCount: Int,
            note: String = "",
            vibrate: Boolean = true,
        ): Boolean {
            val intent = Intent(context, RingService::class.java).apply {
                putExtra(EXTRA_TIME_ID, timeId)
                putExtra(EXTRA_TASK_NAME, taskName)
                putExtra(EXTRA_SNOOZE_MINUTES, snoozeMinutes)
                putExtra(EXTRA_SNOOZE_MAX_COUNT, snoozeMaxCount)
                putExtra(EXTRA_SNOOZE_COUNT, snoozeCount)
                putExtra(EXTRA_TASK_NOTE, note)
                putExtra(EXTRA_VIBRATE, vibrate)
            }
            return try {
                // minSdk 26：直接用前台服务启动接口
                context.startForegroundService(intent)
                true
            } catch (e: Exception) {
                // Android 12+ 后台启动前台服务受限、部分 ROM 也会直接拒绝
                Log.e(TAG, "前台服务启动失败，需要降级为通知", e)
                false
            }
        }

        fun stop(context: Context) {
            isRinging = false
            // 后台启动服务在 Android 8+ 可能被系统拒绝（例如从通知进入后又切走），
            // 失败时退化为直接 stopService，避免"关不掉铃声"或抛异常崩溃
            runCatching {
                context.startService(Intent(context, RingService::class.java).setAction(ACTION_STOP))
            }.onFailure {
                runCatching { context.stopService(Intent(context, RingService::class.java)) }
            }
        }
    }

    private var mediaPlayer: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private val handler = Handler(Looper.getMainLooper())

    // 超时后要用这些信息拼"错过闹钟"通知
    private var lastTimeId = -1L
    private var lastTaskName = ""
    private var lastNote = ""
    private var lastSnoozeMinutes = 5
    private var lastSnoozeMaxCount = 3
    private var lastVibrate = true

    private val timeoutRunnable = Runnable {
        showMissedNotification()
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopRing()
            stopSelf()
            return START_NOT_STICKY
        }

        val timeId = intent?.getLongExtra(EXTRA_TIME_ID, -1L) ?: -1L
        val taskName = intent?.getStringExtra(EXTRA_TASK_NAME).orEmpty()
        val snoozeMinutes = intent?.getIntExtra(EXTRA_SNOOZE_MINUTES, 5) ?: 5
        val snoozeMaxCount = intent?.getIntExtra(EXTRA_SNOOZE_MAX_COUNT, 3) ?: 3
        val snoozeCount = intent?.getIntExtra(EXTRA_SNOOZE_COUNT, 0) ?: 0
        val note = intent?.getStringExtra(EXTRA_TASK_NOTE).orEmpty()
        val vibrate = intent?.getBooleanExtra(EXTRA_VIBRATE, true) ?: true

        // 记录本次响铃信息，供超时后的"错过闹钟"通知使用
        lastTimeId = timeId
        lastTaskName = taskName
        lastNote = note
        lastSnoozeMinutes = snoozeMinutes
        lastSnoozeMaxCount = snoozeMaxCount
        lastVibrate = vibrate

        startAsForeground(
            taskName, note, timeId, snoozeMinutes, snoozeMaxCount, snoozeCount, vibrate,
        )
        startRing(vibrate)

        // 超时未处理自动停止响铃
        handler.removeCallbacks(timeoutRunnable)
        handler.postDelayed(timeoutRunnable, TIMEOUT_MS)

        isRinging = true
        return START_NOT_STICKY
    }

    private fun startAsForeground(
        taskName: String,
        note: String,
        timeId: Long,
        snoozeMinutes: Int,
        snoozeMaxCount: Int,
        snoozeCount: Int,
        vibrate: Boolean,
    ) {
        val fullScreenIntent = RingActivity.intent(
            this, timeId, taskName, snoozeMinutes, snoozeMaxCount, snoozeCount, note, vibrate,
        )
        val contentPi = android.app.PendingIntent.getActivity(
            this,
            timeId.toInt(),
            fullScreenIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(taskName.ifBlank { getString(R.string.default_task_name) })
            .setContentText("提醒时间到")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(contentPi)
            .setFullScreenIntent(contentPi, true)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startRing(enableVibration: Boolean) {
        // 已经创建过就不再新建：prepareAsync 尚未就绪时 isPlaying 仍为 false，
        // 只用 isPlaying 判断会重复创建 MediaPlayer（双份铃声且旧实例永不释放）
        if (mediaPlayer == null) {
            // resolveUri 返回 null 只表示用户选了「静音」，此时保持不响
            val preferred = com.example.multitimealarm.util.RingtoneStore.resolveUri(this)
            if (preferred != null) {
                mediaPlayer = openPlayer(preferred)
                // 选中的铃声打不开（URI 失效、文件损坏）时退回系统默认铃声：
                // 宁可响错声音，也不能让用户以为闹钟坏了
                if (mediaPlayer == null) {
                    val fallback = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                    if (fallback != null && fallback != preferred) {
                        mediaPlayer = openPlayer(fallback)
                    }
                }
            }
        }
        // 任务关闭了振动时只播放铃声
        if (!enableVibration) return
        vibrator = resolveVibrator()
        vibrator?.let { v ->
            val pattern = longArrayOf(0, 600, 400)
            v.vibrate(VibrationEffect.createWaveform(pattern, 0))
        }
    }

    /** 按 URI 创建一个循环播放的 MediaPlayer；创建失败返回 null（调用方可退回默认铃声） */
    private fun openPlayer(uri: android.net.Uri): MediaPlayer? {
        val player = MediaPlayer()
        return try {
            player.setDataSource(this@RingService, uri)
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            player.isLooping = true
            player.setOnPreparedListener { it.start() }
            player.setOnErrorListener { failed, _, _ ->
                // 出错时释放，避免留下一个永远不响也无法复用的实例
                if (mediaPlayer === failed) mediaPlayer = null
                runCatching { failed.release() }
                true
            }
            player.prepareAsync()
            player
        } catch (e: Exception) {
            Log.w(TAG, "铃声播放失败：$uri", e)
            runCatching { player.release() }
            null
        }
    }

    /** 响铃超时：换一条常驻可点击的通知，避免铃声和通知一起消失、用户毫无察觉 */
    @SuppressLint("MissingPermission")
    private fun showMissedNotification() {
        val manager = androidx.core.app.NotificationManagerCompat.from(this)
        if (!canPostNotifications()) return
        val contentIntent = android.app.PendingIntent.getActivity(
            this,
            MISSED_NOTIFICATION_ID,
            RingActivity.intent(
                this, lastTimeId, lastTaskName,
                lastSnoozeMinutes, lastSnoozeMaxCount, 0, lastNote, lastVibrate,
            ),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(lastTaskName.ifBlank { getString(R.string.default_task_name) })
            .setContentText("已停止响铃，点击可继续查看或贪睡")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(MISSED_NOTIFICATION_ID, notification) }
    }

    /** 通知权限是否可用（Android 13+ 需 POST_NOTIFICATIONS） */
    private fun canPostNotifications(): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.POST_NOTIFICATIONS,
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return androidx.core.app.NotificationManagerCompat.from(this).areNotificationsEnabled()
    }

    private fun resolveVibrator(): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? android.os.VibratorManager)
                ?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }

    private fun stopRing() {
        handler.removeCallbacks(timeoutRunnable)
        mediaPlayer?.run {
            try {
                if (isPlaying) stop()
                release()
            } catch (_: Exception) {
            }
        }
        mediaPlayer = null
        vibrator?.cancel()
        vibrator = null
    }

    override fun onDestroy() {
        stopRing()
        isRinging = false
        super.onDestroy()
    }
}
