package com.example.multitimealarm.util

import android.annotation.SuppressLint
import android.content.Context

/**
 * 「计时」Tab 的倒计时状态持久化。
 *
 * 只记录本次倒计时的结束时刻：进程被回收后重新打开 App 能恢复剩余时间，
 * 系统闹钟（[com.example.multitimealarm.scheduler.TimerScheduler]）则负责到点响铃。
 */
object TimerStore {

    private const val PREFS_NAME = "timer_state"
    private const val KEY_END_AT = "end_at"

    /** 本次倒计时的结束时刻（毫秒）；没有正在进行的倒计时返回 0 */
    fun endAt(context: Context): Long =
        prefs(context).getLong(KEY_END_AT, 0L)

    @SuppressLint("ApplySharedPref")
    fun setEndAt(context: Context, endAt: Long) {
        // 用 commit 同步落盘：紧接着就要注册系统闹钟，进程若被回收也能恢复
        prefs(context).edit().putLong(KEY_END_AT, endAt).commit()
    }

    @SuppressLint("ApplySharedPref")
    fun clear(context: Context) {
        prefs(context).edit().remove(KEY_END_AT).commit()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
