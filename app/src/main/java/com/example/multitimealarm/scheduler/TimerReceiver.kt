package com.example.multitimealarm.scheduler

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.multitimealarm.data.AlarmTaskEntity
import com.example.multitimealarm.data.AlarmTimeEntity
import com.example.multitimealarm.notify.AlarmNotifier
import com.example.multitimealarm.util.TimerStore

/**
 * 「计时」Tab 倒计时到点入口。
 *
 * 倒计时不是数据库里的闹钟任务，这里用一个 id=0 的临时任务让响铃链路
 * （前台服务 + 全屏响铃页）完整复用；id=0 的响铃页不提供"贪睡"（没有可续期的任务）。
 */
class TimerReceiver : BroadcastReceiver() {

    private val TAG = "TimerReceiver"

    override fun onReceive(context: Context, intent: Intent) {
        val appContext = context.applicationContext
        val endAt = TimerStore.endAt(appContext)
        TimerStore.clear(appContext)
        // 结束时刻已被停止/重置清掉（例如取消与触发竞争的残留广播）时不再响
        if (endAt <= 0L) return
        val task = AlarmTaskEntity(id = 0L, name = "计时提醒", note = "倒计时结束")
        val time = AlarmTimeEntity(id = 0L, taskId = 0L, hour = 0, minute = 0)
        runCatching { AlarmNotifier.notifyRing(appContext, task, time) }
            .onFailure { Log.e(TAG, "倒计时响铃失败", it) }
    }
}
