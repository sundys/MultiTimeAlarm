package com.example.multitimealarm.scheduler

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 直接启动（Direct Boot）用的闹钟快照。
 *
 * 设备重启后、用户首次解锁前，应用的 Room 数据库和普通 SharedPreferences 都在
 * credential 加密存储里不可用。这个快照保存在 **device-protected** 存储里，
 * 让 `LOCKED_BOOT_COMPLETED` 能把已经排好的绝对触发时刻重新注册给系统，
 * 并且解锁前的触发也能带着任务名称去响铃。
 *
 * 只保存响铃需要的最小字段；真正的状态推进仍以解锁后的 Room 为准。
 */
object DirectBootAlarms {

    private const val PREFS_NAME = "direct_boot_alarms"
    private const val KEY_ITEMS = "items"

    data class Item(
        val timeId: Long,
        val triggerAt: Long,
        val hour: Int,
        val minute: Int,
        val second: Int,
        val taskName: String,
        val note: String,
        val snoozeMinutes: Int,
        val snoozeMaxCount: Int,
        val snoozeCount: Int,
        val vibrate: Boolean,
    )

    private fun prefs(context: Context) = context.createDeviceProtectedStorageContext()
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun put(context: Context, item: Item) {
        // 过期条目顺手清掉，避免快照随着时间推移无限增长
        val minimum = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        val items = all(context)
            .filter { it.timeId != item.timeId && it.triggerAt > minimum }
            .toMutableList()
        items += item
        save(context, items)
    }

    @Synchronized
    fun remove(context: Context, timeId: Long) {
        val items = all(context).filter { it.timeId != timeId }
        save(context, items)
    }

    @Synchronized
    fun all(context: Context): List<Item> = runCatching {
        val raw = prefs(context).getString(KEY_ITEMS, null) ?: return emptyList()
        val array = JSONArray(raw)
        buildList {
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: continue
                val timeId = o.optLong("timeId", -1L)
                if (timeId <= 0L) continue
                add(
                    Item(
                        timeId = timeId,
                        triggerAt = o.optLong("triggerAt", 0L),
                        hour = o.optInt("hour", 0),
                        minute = o.optInt("minute", 0),
                        second = o.optInt("second", 0),
                        taskName = o.optString("taskName"),
                        note = o.optString("note"),
                        snoozeMinutes = o.optInt("snoozeMinutes", 5),
                        snoozeMaxCount = o.optInt("snoozeMaxCount", 3),
                        snoozeCount = o.optInt("snoozeCount", 0),
                        vibrate = o.optBoolean("vibrate", true),
                    )
                )
            }
        }
    }.getOrDefault(emptyList())

    private fun save(context: Context, items: List<Item>) {
        runCatching {
            val array = JSONArray()
            items.forEach { item ->
                array.put(
                    JSONObject()
                        .put("timeId", item.timeId)
                        .put("triggerAt", item.triggerAt)
                        .put("hour", item.hour)
                        .put("minute", item.minute)
                        .put("second", item.second)
                        .put("taskName", item.taskName)
                        .put("note", item.note)
                        .put("snoozeMinutes", item.snoozeMinutes)
                        .put("snoozeMaxCount", item.snoozeMaxCount)
                        .put("snoozeCount", item.snoozeCount)
                        .put("vibrate", item.vibrate)
                )
            }
            prefs(context).edit().putString(KEY_ITEMS, array.toString()).apply()
        }
    }
}
