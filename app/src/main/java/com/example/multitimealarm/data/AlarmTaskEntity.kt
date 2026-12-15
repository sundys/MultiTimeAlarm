package com.example.multitimealarm.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/** 任务类型：每日 / 按星期 / 每月 / 间隔循环 / 单次 */
enum class TaskType { DAILY, WEEKLY, MONTHLY, INTERVAL, ONCE }

/**
 * 间隔循环的单位；天/月按日历计算（月份天数不固定）。
 *
 * [LUNAR_YEAR] 按农历年推进：每年农历同月同日提醒（生日等场景），
 * 该年没有所选的闰月时按普通月处理，小月没有三十时取该月最后一天。
 *
 * [SHIFT] 轮班：从「开始日期」起每隔 [AlarmTaskEntity.intervalValue] 天提醒一次，
 * 开始日期本身不提醒。例如 12/3 开始、每隔 6 天，则 12/9、12/15、12/21 …
 * 提醒；日期按实际日历天数推进，跨月/闰年不受影响。
 */
enum class IntervalUnit { MINUTE, HOUR, DAY, MONTH, LUNAR_YEAR, SHIFT }

/**
 * 定时任务。一个任务可包含多个提醒时间点（见 [AlarmTimeEntity]）。
 *
 * 各类型的附加字段：
 * - WEEKLY：[weekdaysMask] 位掩码，bit0=周一 … bit6=周日
 * - MONTHLY：[monthDays] 每月多个日期（如 1,3,9,25 或 1-15 组合）
 * - INTERVAL：[intervalMinutes] 间隔分钟数，时间点作为起始锚点；[intervalStartEpochDay] 为循环开始日期
 * - ONCE：[dateEpochDay] 所有时间点共用的目标日期
 * - DAILY：无附加字段
 *
 * 排除规则（仅 DAILY / WEEKLY 生效，数据来自本地节假日库）：
 * - [skipHolidays]：法定放假日不响铃
 * - [skipWeekends]：周六、周日不响铃
 * - [ringOnMakeUpDays]：调休补班日照常响铃，优先级高于 [skipWeekends]；
 *   按星期类型下即使补班日不是所选星期也会响
 *
 * 贪睡配置：[snoozeMinutes] 贪睡间隔（分钟）；[snoozeMaxCount] 贪睡次数上限，0 表示不限。
 */
@Entity(tableName = "alarm_tasks")
data class AlarmTaskEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val type: TaskType = TaskType.DAILY,
    val weekdaysMask: Int = 0,
    val monthDay: Int = 0,
    /** 每月多日期（逗号分隔升序，如 "1,3,9,25" 或 "2,4,21,22,23,24,25,26"）；为空时回退 monthDay 单日 */
    val monthDays: String = "",
    /** 每月类型：勾选后按"每月最后一天"触发，忽略 [monthDays] */
    val monthLastDay: Boolean = false,
    /**
     * 旧的间隔分钟数，仅为兼容旧数据与旧备份保留；实际调度使用
     * [intervalValue] + [intervalUnit]（月/天按日历计算）。
     */
    val intervalMinutes: Long = 0,
    /** 间隔数值，配合 [intervalUnit] 使用 */
    val intervalValue: Long = 0,
    /** 间隔单位：分钟 / 小时 / 天 / 月 / 年（农历）/ 轮班 */
    val intervalUnit: IntervalUnit = IntervalUnit.MINUTE,
    /**
     * 间隔循环的开始日期（epoch day）：作为循环锚点，提醒按 [intervalValue] 从该日期起推进，
     * 开始日期本身不提醒（首次提醒 = 开始日期 + 1 个间隔）；为空时回退到任务创建日（旧数据）。
     */
    val intervalStartEpochDay: Long? = null,
    val dateEpochDay: Long? = null,
    /** 排除规则：法定节假日不响铃（仅每天 / 按星期） */
    val skipHolidays: Boolean = false,
    /** 排除规则：周末不响铃（仅每天 / 按星期） */
    val skipWeekends: Boolean = false,
    /** 补班日正常响铃：压过周末规则，调休上班的日子一定响（仅每天 / 按星期） */
    val ringOnMakeUpDays: Boolean = false,
    val enabled: Boolean = true,
    val vibrate: Boolean = true,
    val snoozeMinutes: Int = 5,
    val snoozeMaxCount: Int = 3,
    /** 小憩条目（已废弃）：旧版"小憩"功能已移除，升级时统一并入普通闹钟 */
    val isNap: Boolean = false,
    /** 倒计时任务：在「计时」Tab 展示，按指定日期时间提醒一次 */
    val isCountdown: Boolean = false,
    /** 闹钟备注 */
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis(),
) {
    /** 该类型是否支持法定假日 / 周末排除规则 */
    val supportsExclusion: Boolean
        get() = type == TaskType.DAILY || type == TaskType.WEEKLY

    companion object {
        /** 星期位掩码：周一=bit0 … 周日=bit6 */
        const val MASK_EVERY_DAY = 0b01111111
        const val MASK_WEEKDAYS = 0b0011111   // 周一至周五
        const val MASK_WEEKEND = 0b1100000    // 周六、周日
    }
}
