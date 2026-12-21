package com.example.multitimealarm.ring

import android.annotation.SuppressLint
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.multitimealarm.R
import com.example.multitimealarm.data.AlarmTimeEntity
import com.example.multitimealarm.data.AlarmTaskEntity
import com.example.multitimealarm.data.AppDatabase
import com.example.multitimealarm.notify.AlarmNotifier
import com.example.multitimealarm.scheduler.AlarmScheduler
import com.example.multitimealarm.util.RingBehaviorStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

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
        /** 翻转静音 / 音量键静音：停止响铃并按任务配置的贪睡时长与次数贪睡 */
        const val ACTION_MUTE = "com.example.multitimealarm.ring.MUTE"
        /** 响铃被停止（静音贪睡 / 关闭 / 超时）：响铃页据此收起 */
        const val ACTION_RING_STOPPED = "com.example.multitimealarm.ring.STOPPED"

        /** 渐增音量：初始 10%，每 1.5 秒加 10%，13.5 秒达到 100%（15 秒内） */
        private const val VOLUME_INITIAL = 0.1f
        private const val VOLUME_STEP = 0.1f
        private const val VOLUME_STEP_MS = 1_500L
        private const val VOLUME_MAX = 1.0f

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

        /** 静音并贪睡（翻转静音 / 音量键静音 / 响铃页按键共用） */
        fun muteAndSnooze(context: Context) {
            runCatching {
                context.startService(Intent(context, RingService::class.java).setAction(ACTION_MUTE))
            }.onFailure { Log.w(TAG, "发送静音指令失败", it) }
        }
    }

    private var mediaPlayer: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private val handler = Handler(Looper.getMainLooper())

    /** 翻转静音检测（响铃期间注册） */
    private var flipDetector: FlipDetector? = null

    /**
     * 音量键静音的兜底通道。
     *
     * 响铃页在前台时由 [RingActivity.dispatchKeyEvent] 直接消费音量键；
     * 锁屏被 ROM 拦住全屏页、或用户停留在其他应用时，按键不会到达本应用 Activity，
     * 但系统会把音量键作用到正在发声的闹钟音量流上。这里监听闹钟音量设置的变化，
     * 变化即视为用户按了音量键 → 静音并按任务配置贪睡。
     * 标准 Android 与 MIUI / HyperOS / ColorOS 的闹钟音量键都走这条系统通道。
     */
    private var volumeObserver: ContentObserver? = null
    private var muteHandled = false

    /** 渐增音量状态 */
    private var gradualVolume = true
    private var rampVolume = VOLUME_MAX
    private var rampStep = 0
    private var rampStarted = false

    private val volumeRampRunnable = object : Runnable {
        override fun run() {
            val player = mediaPlayer ?: return
            rampStep++
            // 用步数计算，避免浮点累加误差导致多走一步
            rampVolume = (VOLUME_INITIAL + VOLUME_STEP * rampStep).coerceAtMost(VOLUME_MAX)
            Log.i(TAG, "渐增音量：${(rampVolume * 100).toInt()}%")
            runCatching { player.setVolume(rampVolume, rampVolume) }
            if (rampVolume < VOLUME_MAX) handler.postDelayed(this, VOLUME_STEP_MS)
        }
    }

    /**
     * 响铃期间持有的 CPU 唤醒锁。
     *
     * 这是锁屏/黑屏能否出声的关键：闹钟广播只带一段很短的唤醒锁，
     * 服务启动后如果不自己持锁，`MediaPlayer.prepareAsync()` 的回调可能一直等到
     * 用户点亮屏幕才执行，表现就是"解锁后才响"。
     */
    private var wakeLock: PowerManager.WakeLock? = null
    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null

    /** 默认铃声是否已经重试过，避免坏铃声导致无限重建播放器 */
    private var fallbackRingtoneTried = false

    // 超时后要用这些信息拼"错过闹钟"通知
    private var lastTimeId = -1L
    private var lastTaskName = ""
    private var lastNote = ""
    private var lastSnoozeMinutes = 5
    private var lastSnoozeMaxCount = 3
    private var lastSnoozeCount = 0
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
        if (intent?.action == ACTION_MUTE) {
            if (isRinging) {
                muteAndSnoozeInternal()
            } else {
                stopSelf()
            }
            return START_NOT_STICKY
        }

        val timeId = intent?.getLongExtra(EXTRA_TIME_ID, -1L) ?: -1L
        val taskName = intent?.getStringExtra(EXTRA_TASK_NAME).orEmpty()
        val snoozeMinutes = intent?.getIntExtra(EXTRA_SNOOZE_MINUTES, 5) ?: 5
        val snoozeMaxCount = intent?.getIntExtra(EXTRA_SNOOZE_MAX_COUNT, 3) ?: 3
        val snoozeCount = intent?.getIntExtra(EXTRA_SNOOZE_COUNT, 0) ?: 0
        val note = intent?.getStringExtra(EXTRA_TASK_NOTE).orEmpty()
        val vibrate = intent?.getBooleanExtra(EXTRA_VIBRATE, true) ?: true

        // 记录本次响铃信息，供超时后的"错过闹钟"通知与静音贪睡使用
        lastTimeId = timeId
        lastTaskName = taskName
        lastNote = note
        lastSnoozeMinutes = snoozeMinutes
        lastSnoozeMaxCount = snoozeMaxCount
        lastSnoozeCount = snoozeCount
        lastVibrate = vibrate
        muteHandled = false

        // 先持唤醒锁并请求音频焦点，再启动前台通知与播放：
        // 保证从服务启动到 MediaPlayer 真正出声期间 CPU 不会再次休眠（锁屏不响的主因）
        acquireWakeLock()
        requestAudioFocus()
        fallbackRingtoneTried = false

        val foregroundOk = startAsForeground(
            taskName, note, timeId, snoozeMinutes, snoozeMaxCount, snoozeCount, vibrate,
        )
        if (!foregroundOk) {
            // 前台服务起不来（权限缺失 / 被系统拒绝）：改成带闹钟声音的兜底通知，
            // 否则用户只会看到一条静音通知，锁屏时等于完全没提醒
            AlarmNotifier.postFallbackRingNotification(
                this, timeId, taskName, snoozeMinutes, snoozeMaxCount, snoozeCount, note, vibrate,
            )
            stopRing()
            stopSelf()
            return START_NOT_STICKY
        }

        startRing(vibrate)

        // 超时未处理自动停止响铃
        handler.removeCallbacks(timeoutRunnable)
        handler.postDelayed(timeoutRunnable, TIMEOUT_MS)

        isRinging = true
        startMuteGestures()
        return START_NOT_STICKY
    }

    /** 按设置启动翻转静音 / 音量键静音监听（只在响铃期间；贪睡次数用完后不再启用） */
    private fun startMuteGestures() {
        if (!canMuteSnooze()) {
            Log.i(TAG, "贪睡次数已用完（$lastSnoozeCount/$lastSnoozeMaxCount），禁用翻转/音量键静音")
            return
        }
        if (RingBehaviorStore.isFlipMuteEnabled(this)) {
            val detector = flipDetector ?: FlipDetector(this) { muteAndSnoozeInternal() }
                .also { flipDetector = it }
            detector.start()
        }
        if (RingBehaviorStore.isVolumeKeyMuteEnabled(this)) {
            startVolumeKeyWatchers()
        }
    }

    /**
     * 当前这次响铃是否还允许翻转 / 音量键静音贪睡。
     *
     * 任务闹钟与响铃页的「再等 N 分钟」按钮共用同一套贪睡次数上限：
     * 达到上限（[lastSnoozeMaxCount] 非 0 且 [lastSnoozeCount] 已不小于它）后，
     * 翻转与音量键不再静音，只能上划关闭；倒计时提醒没有贪睡次数概念，允许静音停止。
     */
    private fun canMuteSnooze(): Boolean {
        if (lastTimeId <= 0) return true
        return lastSnoozeMaxCount == 0 || lastSnoozeCount < lastSnoozeMaxCount
    }

    /**
     * 音量键静音的兜底监听。
     *
     * 响铃页在前台时会直接消费音量键（见 [RingActivity.dispatchKeyEvent]）；
     * 但锁屏被 ROM 拦住全屏页、或用户停留在其他应用时，按键不会到达本应用 Activity：
     * 系统会把音量键作用到正在发声的闹钟音量流（volume_alarm）上，
     * 这里监听该设置项的变化作为兜底。标准 Android 与 MIUI / HyperOS / ColorOS
     * 的音量键都会改变当前活跃的音频流，因此不依赖厂商私有接口。
     */
    private fun startVolumeKeyWatchers() {
        if (volumeObserver != null) return
        runCatching {
            val observer = object : ContentObserver(handler) {
                override fun onChange(selfChange: Boolean) {
                    // 仅锁屏状态下才把音量键当作静音操作；解锁后音量键只调节音量
                    if (isRinging && !muteHandled && isKeyguardLocked() && canMuteSnooze()) {
                        Log.i(TAG, "锁屏状态下检测到闹钟音量变化（音量键），触发静音贪睡")
                        muteAndSnoozeInternal()
                    }
                }
            }
            val uri = Settings.System.getUriFor("volume_alarm")
            contentResolver.registerContentObserver(uri, false, observer)
            volumeObserver = observer
        }.onFailure { Log.w(TAG, "监听闹钟音量变化失败", it) }
    }

    /** 当前是否处于锁屏状态（解锁后音量键只调节音量，不触发静音贪睡） */
    private fun isKeyguardLocked(): Boolean = runCatching {
        (getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager)
            ?.isKeyguardLocked == true
    }.getOrDefault(false)

    private fun stopMuteGestures() {
        flipDetector?.stop()
        flipDetector = null
        volumeObserver?.let { observer ->
            runCatching { contentResolver.unregisterContentObserver(observer) }
        }
        volumeObserver = null
    }

    /**
     * 静音并贪睡（翻转 / 音量键触发）。
     *
     * 贪睡时长与次数完全跟随任务配置：任务设置贪睡 3 分钟就贪睡 3 分钟，
     * 贪睡次数上限与响铃页「再等 N 分钟」按钮一致（0 表示不限）；
     * 次数用完后不再允许静音，只能上划关闭。
     * 倒计时提醒（timeId = 0）没有可续期的任务，只停止响铃。
     */
    private fun muteAndSnoozeInternal() {
        if (muteHandled) return
        if (!canMuteSnooze()) {
            Log.i(TAG, "贪睡次数已用完，忽略静音请求")
            return
        }
        muteHandled = true
        val timeId = lastTimeId
        val nextCount = lastSnoozeCount + 1
        val snoozeMinutes = lastSnoozeMinutes.coerceAtLeast(1).toLong()
        stopRing()
        if (timeId > 0) {
            runCatching { AlarmScheduler.snooze(this, timeId, snoozeMinutes) }
                .onFailure { Log.w(TAG, "静音后贪睡调度失败", it) }
            CoroutineScope(Dispatchers.IO).launch {
                runCatching {
                    AppDatabase.getInstance(applicationContext).alarmDao()
                        .setSnoozeCount(timeId, nextCount)
                }.onFailure { Log.w(TAG, "更新贪睡次数失败", it) }
            }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** @return 是否成功进入前台；失败时调用方改用带声音的兜底通知 */
    private fun startAsForeground(
        taskName: String,
        note: String,
        timeId: Long,
        snoozeMinutes: Int,
        snoozeMaxCount: Int,
        snoozeCount: Int,
        vibrate: Boolean,
    ): Boolean {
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
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(contentPi)
            .setFullScreenIntent(contentPi, true)
            .setOngoing(true)
            .build()
        return runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        }.onFailure {
            Log.e(TAG, "startForeground 失败，降级为带声音的兜底通知", it)
        }.getOrDefault(false)
    }

    /**
     * 持有一条带超时的 CPU 唤醒锁，覆盖 `prepareAsync` 回调与整个响铃过程。
     *
     * 闹钟广播自带的唤醒锁很短；如果不在这里续上，设备在锁屏后再次休眠，
     * 播放器回调会被推迟到用户点亮/解锁屏幕，表现就是"解锁后才响"。
     */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        runCatching {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "MultiTimeAlarm:ring",
            ).apply {
                setReferenceCounted(false)
                acquire(TIMEOUT_MS + 60_000L)
            }
        }.onFailure { Log.w(TAG, "获取响铃唤醒锁失败", it) }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
            .onFailure { Log.w(TAG, "释放响铃唤醒锁失败", it) }
        wakeLock = null
    }

    /**
     * 请求闹钟音频焦点。
     *
     * 除了避免被其他应用的音频压住，Android 15+ 对"未请求焦点的后台播放"会直接静音；
     * 提前请求可以把这类系统限制挡在前面。
     */
    private fun requestAudioFocus() {
        val manager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener { change ->
                // 闹钟坚持响完：即使其他应用抢焦点也保持播放，仅记录便于排查
                Log.i(TAG, "音频焦点变化：$change")
            }
            .build()
        audioManager = manager
        audioFocusRequest = request
        runCatching { manager.requestAudioFocus(request) }
            .onFailure { Log.w(TAG, "请求音频焦点失败", it) }
    }

    private fun releaseAudioFocus() {
        val manager = audioManager
        val request = audioFocusRequest
        if (manager != null && request != null) {
            runCatching { manager.abandonAudioFocusRequest(request) }
        }
        audioManager = null
        audioFocusRequest = null
    }

    private fun startRing(enableVibration: Boolean) {
        // 已经创建过就不再新建：prepareAsync 尚未就绪时 isPlaying 仍为 false，
        // 只用 isPlaying 判断会重复创建 MediaPlayer（双份铃声且旧实例永不释放）
        if (mediaPlayer == null) {
            // 渐增音量：只在播放器首次创建时初始化一次
            gradualVolume = RingBehaviorStore.isGradualVolumeEnabled(this)
            rampVolume = if (gradualVolume) VOLUME_INITIAL else VOLUME_MAX
            rampStep = 0
            rampStarted = false
            handler.removeCallbacks(volumeRampRunnable)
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

    /** 播放器就绪后启动渐增音量（关闭渐增或已到最大音量时不启动） */
    private fun startVolumeRampIfNeeded() {
        if (!gradualVolume || rampStarted || rampVolume >= VOLUME_MAX) return
        rampStarted = true
        handler.removeCallbacks(volumeRampRunnable)
        handler.postDelayed(volumeRampRunnable, VOLUME_STEP_MS)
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
            // 播放期间由播放器自己续持 CPU 唤醒锁，避免黑屏后音频被挂起。
            // 个别 ROM 未授予 WAKE_LOCK 时不影响播放本身，只记日志
            runCatching { player.setWakeMode(this@RingService, PowerManager.PARTIAL_WAKE_LOCK) }
                .onFailure { Log.w(TAG, "设置播放器唤醒模式失败", it) }
            player.isLooping = true
            player.setOnPreparedListener { prepared ->
                // 先套用当前渐增音量再开播，避免首帧以系统最大音量爆响
                runCatching { prepared.setVolume(rampVolume, rampVolume) }
                prepared.start()
                startVolumeRampIfNeeded()
            }
            player.setOnErrorListener { failed, what, extra ->
                Log.w(TAG, "铃声播放出错（what=$what, extra=$extra），尝试回退系统默认铃声")
                // 出错时释放，避免留下一个永远不响也无法复用的实例
                if (mediaPlayer === failed) mediaPlayer = null
                runCatching { failed.release() }
                // 异步播放失败（自定义铃声损坏、URI 失效等）时回退一次系统默认铃声，
                // 否则只会振动不出声，用户会以为闹钟坏了
                if (!fallbackRingtoneTried) {
                    fallbackRingtoneTried = true
                    val fallback = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                    if (fallback != null) mediaPlayer = openPlayer(fallback)
                }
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
        handler.removeCallbacks(volumeRampRunnable)
        rampStarted = false
        rampStep = 0
        rampVolume = VOLUME_MAX
        stopMuteGestures()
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
        releaseAudioFocus()
        releaseWakeLock()
        fallbackRingtoneTried = false
        // 通知响铃页收起（翻转静音 / 音量键静音 / 超时 / 关闭都走这里）
        runCatching {
            sendBroadcast(Intent(ACTION_RING_STOPPED).setPackage(packageName))
        }
    }

    override fun onDestroy() {
        stopRing()
        isRinging = false
        super.onDestroy()
    }
}
