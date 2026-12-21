package com.example.multitimealarm.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 「下个闹钟」常驻通知的每分钟刷新入口。
 *
 * 倒计时是相对时间，常驻通知不会自己变化；由 [AlarmNotifier] 在 60 分钟窗口内
 * 每个整分钟注册一次闹钟触发本接收器，重新计算剩余时间并刷新通知（同时安排下一次）。
 */
class NextAlarmTickReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                runCatching {
                    AlarmNotifier.refreshNextAlarmNotification(context.applicationContext)
                }.onFailure { Log.w("NextAlarmTickReceiver", "刷新下个闹钟倒计时失败", it) }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
