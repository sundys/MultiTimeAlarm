package com.example.multitimealarm.ring

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Build
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardDoubleArrowUp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.example.multitimealarm.data.AppDatabase
import com.example.multitimealarm.notify.AlarmNotifier
import com.example.multitimealarm.scheduler.AlarmScheduler
import com.example.multitimealarm.ui.theme.MultiTimeAlarmTheme
import com.example.multitimealarm.ui.theme.TABULAR_FIGURES
import com.example.multitimealarm.ui.theme.ThemeStore
import com.example.multitimealarm.util.RingBehaviorStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * 响铃页：锁屏全屏弹出。铃声与振动由 RingService 前台服务承载，
 * 本页仅展示 UI 与关闭/贪睡操作。
 *
 * launchMode=singleInstance：连续两次闹钟时通过 onNewIntent 刷新页面内容。
 */
class RingActivity : ComponentActivity() {

    companion object {
        const val EXTRA_TIME_ID = "extra_time_id"
        const val EXTRA_TASK_NAME = "extra_task_name"
        const val EXTRA_TASK_NOTE = "extra_task_note"
        const val EXTRA_SNOOZE_MINUTES = "extra_snooze_minutes"
        const val EXTRA_SNOOZE_MAX_COUNT = "extra_snooze_max_count" // 0 = 不限次数
        const val EXTRA_SNOOZE_COUNT = "extra_snooze_count"
        const val EXTRA_VIBRATE = "extra_vibrate"

        fun intent(
            context: Context,
            timeId: Long,
            taskName: String,
            snoozeMinutes: Int = 5,
            snoozeMaxCount: Int = 3,
            snoozeCount: Int = 0,
            note: String = "",
            vibrate: Boolean = true,
        ): Intent = Intent(context, RingActivity::class.java).apply {
            putExtra(EXTRA_TIME_ID, timeId)
            putExtra(EXTRA_TASK_NAME, taskName)
            putExtra(EXTRA_TASK_NOTE, note)
            putExtra(EXTRA_SNOOZE_MINUTES, snoozeMinutes)
            putExtra(EXTRA_SNOOZE_MAX_COUNT, snoozeMaxCount)
            putExtra(EXTRA_SNOOZE_COUNT, snoozeCount)
            putExtra(EXTRA_VIBRATE, vibrate)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /** 当前展示的响铃信息（可变状态：onNewIntent 覆盖） */
    private var ringInfo by mutableStateOf(
        RingInfo(
            timeId = -1L,
            taskName = "",
            note = "",
            snoozeMinutes = 5,
            snoozeMaxCount = 3,
            snoozeCount = 0,
            vibrate = true,
        )
    )

    private data class RingInfo(
        val timeId: Long,
        val taskName: String,
        val note: String,
        val snoozeMinutes: Int,
        val snoozeMaxCount: Int,
        val snoozeCount: Int,
        val vibrate: Boolean,
    )

    private fun readRingInfo(intent: Intent?): RingInfo = RingInfo(
        timeId = intent?.getLongExtra(EXTRA_TIME_ID, -1L) ?: -1L,
        taskName = intent?.getStringExtra(EXTRA_TASK_NAME).orEmpty(),
        note = intent?.getStringExtra(EXTRA_TASK_NOTE).orEmpty(),
        snoozeMinutes = intent?.getIntExtra(EXTRA_SNOOZE_MINUTES, 5) ?: 5,
        snoozeMaxCount = intent?.getIntExtra(EXTRA_SNOOZE_MAX_COUNT, 3) ?: 3,
        snoozeCount = intent?.getIntExtra(EXTRA_SNOOZE_COUNT, 0) ?: 0,
        vibrate = intent?.getBooleanExtra(EXTRA_VIBRATE, true) ?: true,
    )

    /** 服务停止响铃（翻转静音 / 音量键静音 / 超时）时收起响铃页 */
    private val ringStoppedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == RingService.ACTION_RING_STOPPED && !isFinishing && !isDestroyed) {
                finish()
            }
        }
    }

    /** 本次音量键按下是否已被响铃页消费（用于把对应的抬起事件也一并消费） */
    private var volumeKeyConsumed = false

    /**
     * 音量加 / 减键静音：仅锁屏状态下生效，响铃页直接消费按键避免系统先调音量。
     * 非锁屏（已解锁）状态下音量键只调节音量，不触发静音。
     * 锁屏被 ROM 拦住全屏页时，由 [RingService] 监听闹钟音量流变化兜底。
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (isVolumeMuteKey(keyCode)) {
            if (event.repeatCount == 0) muteByVolumeKey()
            volumeKeyConsumed = true
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (isVolumeMuteKey(keyCode) && volumeKeyConsumed) {
            volumeKeyConsumed = false
            // 按下已触发静音，抬起同样消费，防止系统再调一次音量
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    /** 锁屏状态下响铃时的音量键才视为静音操作；贪睡次数用完后恢复为调节音量 */
    private fun isVolumeMuteKey(keyCode: Int): Boolean {
        val isVolumeKey = keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        if (!isVolumeKey || !RingService.isRinging ||
            !RingBehaviorStore.isVolumeKeyMuteEnabled(this) || !isKeyguardLocked()
        ) {
            return false
        }
        val info = ringInfo
        // 倒计时提醒没有贪睡次数限制；任务闹钟与「再等 N 分钟」按钮共用贪睡次数上限
        return info.timeId <= 0 ||
            info.snoozeMaxCount == 0 ||
            info.snoozeCount < info.snoozeMaxCount
    }

    /** 当前是否处于锁屏状态 */
    private fun isKeyguardLocked(): Boolean = runCatching {
        (getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager)
            ?.isKeyguardLocked == true
    }.getOrDefault(false)

    /** 按音量键：静音并按任务配置贪睡（倒计时提醒没有可续期任务，直接停止响铃） */
    private fun muteByVolumeKey() {
        if (isFinishing || isDestroyed) return
        if (ringInfo.timeId > 0) {
            RingService.muteAndSnooze(this)
        } else {
            RingService.stop(this)
        }
        finish()
    }

    /** 从通知点入而服务已超时停止时，重新开始响铃 */
    private fun ensureRinging(info: RingInfo) {
        if (!RingService.isRinging && info.timeId > 0) {
            RingService.start(
                this, info.timeId, info.taskName, info.snoozeMinutes,
                info.snoozeMaxCount, info.snoozeCount, info.note, info.vibrate,
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // 注册到 onDestroy：锁屏 / 切到后台时也保持监听，服务静音后能及时收起响铃页
        ContextCompat.registerReceiver(
            this,
            ringStoppedReceiver,
            IntentFilter(RingService.ACTION_RING_STOPPED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setTurnScreenOn(true)
        } else {
            // API 26：setTurnScreenOn 尚不存在，用窗口标志实现同样的效果
            @Suppress("DEPRECATION")
            window.addFlags(
                android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        AlarmNotifier.cancel(this)
        ringInfo = readRingInfo(intent)
        ensureRinging(ringInfo)

        setContent {
            // 响铃页跟随用户在设置页选的配色（此前用的是默认浅色主题，按钮是默认紫）
            MultiTimeAlarmTheme(
                themeMode = ThemeStore.themeMode(this),
                dynamicColor = ThemeStore.dynamicColor(this),
            ) {
                RingPage()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        ringInfo = readRingInfo(intent)
        ensureRinging(ringInfo)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(ringStoppedReceiver) }
        super.onDestroy()
    }

    @Composable
    private fun RingPage() {
        val info = ringInfo
        // 锁屏场景固定纯黑背景，按钮与动效跟随主题主色
        Surface(modifier = Modifier.fillMaxSize(), color = Color.Black) {
            RingScreen(
                taskName = info.taskName,
                note = info.note,
                snoozeMinutes = info.snoozeMinutes,
                // 倒计时提醒（timeId = 0）没有可续期的任务，不提供贪睡
                snoozeAvailable = info.timeId > 0 &&
                    (info.snoozeMaxCount == 0 || info.snoozeCount < info.snoozeMaxCount),
                onDismiss = {
                    RingService.stop(this)
                    finish()
                },
                onSnooze = {
                    if (info.timeId > 0) snooze(info.timeId, info.snoozeMinutes, info.snoozeCount)
                    RingService.stop(this)
                    finish()
                },
            )
        }
    }

    /** 记录贪睡次数并按任务配置的间隔追加一次触发 */
    private fun snooze(timeId: Long, minutes: Int, currentCount: Int) {
        runCatching { AlarmScheduler.snooze(this, timeId, minutes.toLong()) }
            .onSuccess {
                lifecycleScope.launch(Dispatchers.IO) {
                    AppDatabase.getInstance(applicationContext).alarmDao()
                        .setSnoozeCount(timeId, currentCount + 1)
                }
            }
            .onFailure { android.util.Log.w("RingActivity", "贪睡调度失败", it) }
    }
}

@Composable
private fun RingScreen(
    taskName: String,
    note: String,
    snoozeMinutes: Int,
    snoozeAvailable: Boolean,
    onDismiss: () -> Unit,
    onSnooze: () -> Unit,
) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            now = System.currentTimeMillis()
        }
    }

    val timeText = remember(now) {
        LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
    }
    val accent = MaterialTheme.colorScheme.primary

    // 上划关闭：拖动距离按密度换算成像素，超过阈值松手即关闭
    val swipeThresholdPx = with(LocalDensity.current) { 120.dp.toPx() }
    var dragPx by remember { mutableFloatStateOf(0f) }
    val dismissProgress = (dragPx / swipeThresholdPx).coerceIn(0f, 1f)

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectVerticalDragGestures(
                    onDragEnd = {
                        if (dragPx >= swipeThresholdPx) onDismiss() else dragPx = 0f
                    },
                    onDragCancel = { dragPx = 0f },
                    onVerticalDrag = { change, dragAmount ->
                        // 只跟随向上拖动，向下拉不产生位移
                        if (dragAmount < 0f || dragPx > 0f) {
                            dragPx = (dragPx - dragAmount).coerceIn(0f, swipeThresholdPx * 1.3f)
                            change.consume()
                        }
                    },
                )
            }
            // 去掉可见的关闭按钮后，给读屏用户保留一个"关闭闹钟"操作
            .semantics {
                customActions = listOf(
                    CustomAccessibilityAction("关闭闹钟") {
                        onDismiss()
                        true
                    }
                )
            },
        color = Color.Black,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(32.dp)
                // 跟随手指上移并淡出：视觉上"把闹钟划走"
                .graphicsLayer {
                    translationY = -dragPx
                    alpha = 1f - dismissProgress * 0.75f
                },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            // 标题整体上移约两行，给下方的时间圆与按钮留出更宽松的层次
            Column(
                modifier = Modifier.offset(y = (-44).dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = taskName.ifBlank { "闹钟" },
                    style = MaterialTheme.typography.headlineMedium,
                    color = Color.White,
                    textAlign = TextAlign.Center,
                )
                if (note.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = note,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.7f),
                        textAlign = TextAlign.Center,
                    )
                }
            }

            Spacer(Modifier.height(36.dp))
            PulsingTime(timeText = timeText, accent = accent)

            // 贪睡按钮：宽度随文字自适应，填充色与时间圆保持一致
            if (snoozeAvailable) {
                Spacer(Modifier.height(28.dp))
                Button(
                    onClick = onSnooze,
                    modifier = Modifier.height(52.dp),
                    shape = RoundedCornerShape(26.dp),
                    colors = ButtonDefaults.buttonColors(
                        // 填充浅紫色（与主题主色一致），文字用主色上的对比色
                        containerColor = accent,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    contentPadding = PaddingValues(horizontal = 28.dp),
                ) {
                    Text(
                        text = "再等 $snoozeMinutes 分钟",
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            }

            // 上划指引放在贪睡按钮下面一行：远离屏幕底部的手势区，
            // 在这个高度上划不会被系统识别为回桌面 / 最近任务。
            // 再向下偏移约四行文字高度，进一步拉开与按钮的距离
            Spacer(Modifier.height(20.dp))
            SwipeUpHint(
                progress = dismissProgress,
                modifier = Modifier.offset(y = 88.dp),
            )
        }
    }
}

/**
 * 动态上划指引：箭头循环上浮 + 呼吸式透明度，拖动超过阈值后提示改为「松手关闭」。
 */
@Composable
private fun SwipeUpHint(progress: Float, modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "swipeUpHint")
    val floatY by transition.animateFloat(
        initialValue = 0f,
        targetValue = -10f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "hintY",
    )
    val hintAlpha by transition.animateFloat(
        initialValue = 0.45f,
        targetValue = 0.95f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "hintAlpha",
    )
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(
            // 双箭头图标：比单箭头更明确地表达"向上滑动"
            imageVector = Icons.Filled.KeyboardDoubleArrowUp,
            contentDescription = null,
            tint = Color.White.copy(alpha = hintAlpha),
            modifier = Modifier
                .size(32.dp)
                .offset(y = floatY.dp),
        )
        Text(
            text = if (progress >= 1f) "松手关闭" else "上划关闭",
            // 比原来的 bodyMedium（14sp）大 2 号
            style = MaterialTheme.typography.bodyLarge,
            color = Color.White.copy(alpha = 0.85f),
        )
    }
}

/** 大号当前时间 + 向外扩散的脉冲圆环（提示"正在响铃"） */
@Composable
private fun PulsingTime(timeText: String, accent: Color) {
    val transition = rememberInfiniteTransition(label = "ringPulse")
    val pulseScale by transition.animateFloat(
        initialValue = 1f,
        targetValue = 1.16f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "pulseScale",
    )
    val pulseAlpha by transition.animateFloat(
        initialValue = 0.28f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "pulseAlpha",
    )

    BoxWithConstraints(contentAlignment = Alignment.Center) {
        // 圆环随可用宽度自适应（手机上基本占满内容宽度，大屏封顶 300dp）
        val diameter = minOf(maxWidth, 300.dp)
        // 字号按圆直径计算，并换算成"固定 dp 大小"：
        // 不跟随系统字体缩放放大，否则大字号模式下 88sp 会把时间撑成两行、跑出圆外
        val fontSize = with(LocalDensity.current) { (diameter * 0.30f).toSp() }

        Box(
            modifier = Modifier
                .size(diameter)
                .scale(pulseScale)
                .alpha(pulseAlpha)
                .clip(CircleShape)
                .background(accent),
        )
        Box(
            modifier = Modifier
                .size(diameter)
                .clip(CircleShape)
                .background(accent.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = timeText,
                style = MaterialTheme.typography.displayLarge.copy(
                    fontSize = fontSize,
                    fontFeatureSettings = TABULAR_FIGURES,
                ),
                color = Color.White,
                maxLines = 1,
                softWrap = false,
                textAlign = TextAlign.Center,
            )
        }
    }
}
