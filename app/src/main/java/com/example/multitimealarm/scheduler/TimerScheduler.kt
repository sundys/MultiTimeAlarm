package com.example.multitimealarm.scheduler

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 「计时」Tab 的倒计时闹钟。
 *
 * 与应用内计数分开：界面只负责显示剩余时间，到点响铃一律由系统闹钟触发
 * （[TimerReceiver]），这样即使 App 退到后台或进程被回收，倒计时结束也能响。
 * 同一时刻只允许一个倒计时，requestCode 固定，重新启动会覆盖上一次的注册。
 */
object TimerScheduler {

    private const val TAG = "TimerScheduler"

    /** 与时间点 id、贪睡槽位错开的一个固定槽位 */
    private const val REQUEST_CODE = 900_000_001

    fun schedule(context: Context, triggerAt: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = pendingIntent(context)
        val info = AlarmManager.AlarmClockInfo(triggerAt, launchIntent(context))
        try {
            am.setAlarmClock(info, pi)
        } catch (e: SecurityException) {
            // 精确闹钟权限缺失时不能用 setWindow：Doze 下会被推迟到维护窗口，可能晚几个小时。
            // setAndAllowWhileIdle 非精确，但 Doze 中每 9 分钟允许一次，最多晚几分钟。
            Log.w(TAG, "setAlarmClock 被拒绝，降级 setAndAllowWhileIdle", e)
            runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi) }
                .onFailure { Log.e(TAG, "降级注册倒计时失败", it) }
        }
    }

    fun cancel(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(pendingIntent(context))
    }

    /**
     * 开机 / 应用更新 / App 冷启动时恢复仍在进行的倒计时。
     * 结束时刻已过的（例如关机期间走完）只清理状态，不再补响。
     */
    fun restore(context: Context) {
        val endAt = com.example.multitimealarm.util.TimerStore.endAt(context)
        if (endAt <= 0L) return
        if (endAt > System.currentTimeMillis()) {
            schedule(context, endAt)
        } else {
            com.example.multitimealarm.util.TimerStore.clear(context)
        }
    }

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, TimerReceiver::class.java)
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun launchIntent(context: Context): PendingIntent {
        // 与闹钟一致：优先回到 App 启动页，取不到时显式指向 MainActivity
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent(context, com.example.multitimealarm.MainActivity::class.java)
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
