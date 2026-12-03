package com.example.multitimealarm.util

import android.content.Context

/**
 * 「已注册的系统闹钟」计划表：时间点 id -> 计划触发时刻。
 *
 * 只服务于漏响检测：App 冷启动 / 开机时把计划与响铃历史比对，
 * 计划时刻已经过去却找不到对应的响铃记录，就补一条「未响铃」历史。
 *
 * 刻意不放进 Room：它是随注册 / 取消同步增删的运行时状态，
 * 用 SharedPreferences 保存可以避免为一份临时数据再改一次数据库结构。
 */
object PendingAlarmStore {

    private const val PREFS_NAME = "alarm_plan"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 记录（或覆盖）某个时间点的计划触发时刻；每次成功注册系统闹钟后调用 */
    fun record(context: Context, timeId: Long, plannedAt: Long) {
        prefs(context).edit().putLong(key(timeId), plannedAt).apply()
    }

    /** 取消注册 / 已经触发完成时移除，避免下一次启动误判成漏响 */
    fun remove(context: Context, timeId: Long) {
        prefs(context).edit().remove(key(timeId)).apply()
    }

    /** 当前计划表快照（一次性读出，遍历时不会被并发写入影响） */
    fun snapshot(context: Context): Map<Long, Long> =
        prefs(context).all.mapNotNull { (k, v) ->
            val timeId = k.toLongOrNull() ?: return@mapNotNull null
            // 只接受本版本写入的 Long 值，损坏数据直接忽略
            val plannedAt = v as? Long ?: return@mapNotNull null
            timeId to plannedAt
        }.toMap()

    private fun key(timeId: Long): String = timeId.toString()
}
