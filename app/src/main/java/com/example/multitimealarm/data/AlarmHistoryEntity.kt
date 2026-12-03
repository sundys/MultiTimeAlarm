package com.example.multitimealarm.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 闹钟响铃历史：每次真实到点触发写一条（贪睡不重复记录）。
 *
 * 任务名、时间点都做快照保存——即使之后闹钟被修改或删除，历史记录仍然可读，
 * 用于回看某天到底响过哪些提醒、是否有漏掉的。
 *
 * [missed] 为 true 的记录不是响铃，而是"计划该响但没响"（关机、ROM 拦截、
 * 应用被强行停止等），由冷启动时的计划比对补写，方便用户知道某次提醒错过了。
 */
@Entity(
    tableName = "alarm_history",
    indices = [Index("triggeredAt")],
)
data class AlarmHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** 触发时对应的任务 id（任务可能已删除，仅作关联参考） */
    val taskId: Long,
    /** 任务名快照 */
    val taskName: String,
    /** 时间点 id 快照 */
    val timeId: Long,
    /** 计划触发的时 / 分 / 秒 */
    val hour: Int,
    val minute: Int,
    val second: Int,
    /** 实际响铃时间（毫秒）；[missed] 为 true 时是计划触发时间 */
    val triggeredAt: Long = System.currentTimeMillis(),
    /** 是否为"漏响"记录（计划时间已过但没有对应的响铃记录） */
    val missed: Boolean = false,
) {
    companion object {
        /** 历史最多保留的条数（响铃 + 漏响合计） */
        const val KEEP_COUNT = 500
    }
}
