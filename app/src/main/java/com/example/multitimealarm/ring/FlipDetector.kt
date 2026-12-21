package com.example.multitimealarm.ring

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * 翻转静音检测：响铃期间监听重力 / 加速度传感器，
 * 检测到手机从「屏幕朝上」翻转为「屏幕朝下」并稳定约 800ms 后触发一次回调。
 *
 * - 只在响铃期间注册（由 [RingService] 管理生命周期），避免后台耗电
 * - 必须先前观察到屏幕朝上，才开始等待翻到朝下：闹钟响起时手机本来就扣着的，
 *   不会一启动就误静音
 * - 每次响铃只触发一次（进入 5 分钟贪睡后传感器立即停止监听）
 * - 优先 TYPE_GRAVITY（已去噪），没有重力传感器时退回 TYPE_ACCELEROMETER；
 *   MIUI / HyperOS / ColorOS 等国产 ROM 上传感器由前台服务 + 唤醒锁承载，
 *   锁屏 / 黑屏期间同样能持续收到回调
 */
class FlipDetector(
    context: Context,
    private val onFlip: () -> Unit,
) : SensorEventListener {

    companion object {
        private const val TAG = "FlipDetector"
        /** 翻到朝下后需保持稳定的时间，过滤拿起、晃动等瞬时姿态 */
        private const val CONFIRM_MS = 800L
    }

    private val sensorManager =
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private val sensor: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private val handler = Handler(Looper.getMainLooper())
    private val state = FlipState()

    private val confirmRunnable = Runnable {
        if (state.onConfirm()) {
            Log.i(TAG, "检测到翻转朝下，触发静音贪睡")
            onFlip()
        }
    }

    fun start() {
        state.reset()
        handler.removeCallbacks(confirmRunnable)
        val target = sensor
        if (target == null) {
            Log.w(TAG, "设备没有重力 / 加速度传感器，翻转静音不可用")
            return
        }
        runCatching {
            sensorManager?.registerListener(
                this, target, SensorManager.SENSOR_DELAY_NORMAL, handler,
            )
        }.onFailure { Log.w(TAG, "注册传感器失败", it) }
    }

    fun stop() {
        runCatching { sensorManager?.unregisterListener(this) }
        handler.removeCallbacks(confirmRunnable)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.values.size < 3) return
        when (state.onSample(event.values[2])) {
            FlipAction.START_CONFIRM -> {
                handler.removeCallbacks(confirmRunnable)
                handler.postDelayed(confirmRunnable, CONFIRM_MS)
            }
            FlipAction.CANCEL_CONFIRM -> handler.removeCallbacks(confirmRunnable)
            FlipAction.NONE -> Unit
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}

internal enum class FlipAction { NONE, START_CONFIRM, CANCEL_CONFIRM }

/**
 * 翻转判定的纯状态机（与传感器 / Handler 解耦，便于单元测试）。
 *
 * z 轴取值约定：屏幕朝上约 +9.8，屏幕朝下约 -9.8。
 * 只有「先朝上、再朝下并稳定确认」才触发，且每次响铃最多触发一次。
 */
internal class FlipState {

    companion object {
        /** 屏幕朝下时 z 轴重力分量约为 -9.8，取 -7 作为判定阈值 */
        const val FACE_DOWN_Z = -7.0f
        /** 屏幕朝上时 z 轴约为 +9.8，取 4 作为「曾朝上」的判定阈值 */
        const val FACE_UP_Z = 4.0f
    }

    private var sawFaceUp = false
    private var pending = false
    private var triggered = false
    private var lastZ = 0f

    fun reset() {
        sawFaceUp = false
        pending = false
        triggered = false
        lastZ = 0f
    }

    /** 处理一次 z 轴采样，返回确认计时器应执行的动作 */
    fun onSample(z: Float): FlipAction {
        lastZ = z
        if (triggered) return FlipAction.NONE
        return when {
            z > FACE_UP_Z -> {
                sawFaceUp = true
                if (pending) {
                    pending = false
                    FlipAction.CANCEL_CONFIRM
                } else {
                    FlipAction.NONE
                }
            }
            z < FACE_DOWN_Z -> {
                if (sawFaceUp && !pending) {
                    pending = true
                    FlipAction.START_CONFIRM
                } else {
                    FlipAction.NONE
                }
            }
            else -> {
                if (pending) {
                    pending = false
                    FlipAction.CANCEL_CONFIRM
                } else {
                    FlipAction.NONE
                }
            }
        }
    }

    /** 确认计时到点：仍朝下且尚未触发时返回 true（每次响铃只触发一次） */
    fun onConfirm(): Boolean {
        if (!pending) return false
        pending = false
        if (!triggered && lastZ < FACE_DOWN_Z) {
            triggered = true
            return true
        }
        return false
    }
}
