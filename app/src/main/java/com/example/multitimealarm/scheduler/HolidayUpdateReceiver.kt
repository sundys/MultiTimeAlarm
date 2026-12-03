package com.example.multitimealarm.scheduler

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.multitimealarm.data.HolidayUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.LocalDate

/**
 * 法定节假日数据自动更新入口。
 *
 * 两种触发：
 * - 每年 11 月 25 日凌晨的年度更新，抢先拿到次年放假与补班安排
 * - 11/25 之后次年数据仍缺失时的每日重试（[EXTRA_RETRY]），直到数据入库
 *
 * 失败只记日志，沿用上一次成功同步的数据，绝不因为网络问题影响闹钟。
 * 跨年后的重试直接结束：原「次年」已变成当年，由应用启动时的补全逻辑接管。
 */
class HolidayUpdateReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        val isRetry = intent.getBooleanExtra(EXTRA_RETRY, false)
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (!HolidayUpdater.isAnnualWindow()) {
                    // 1 月 1 日残留的重试：新的一年由 ensureFresh 负责，不再请求
                    Log.i(TAG, "已跨年，跳过节假日重试（isRetry=$isRetry）")
                } else {
                    runCatching {
                        val today = LocalDate.now()
                        HolidayUpdater.refresh(appContext, listOf(today.year, today.year + 1))
                    }.onFailure { Log.w(TAG, "节假日自动更新失败（isRetry=$isRetry）", it) }
                }
            } finally {
                // 无论成败都排下一年；重试状态按数据是否已入库决定继续或取消
                runCatching { HolidayUpdater.scheduleAnnual(appContext) }
                    .onFailure { Log.w(TAG, "重排年度更新闹钟失败", it) }
                runCatching { HolidayUpdater.syncRetryState(appContext) }
                    .onFailure { Log.w(TAG, "更新重试状态失败", it) }
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "HolidayUpdateReceiver"

        /** 标记本次广播是「次年数据缺失」的每日重试，而不是年度更新 */
        const val EXTRA_RETRY = "extra_retry"
    }
}
