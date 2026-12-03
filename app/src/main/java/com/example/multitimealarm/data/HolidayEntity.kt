package com.example.multitimealarm.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 本地节假日数据（来自 Timor 节假日 API，备用 holiday-cn）。
 *
 * 一条记录对应一天：
 * - [holiday] = true：法定放假日，开启「法定节假日不响铃」时跳过
 * - [holiday] = false：调休补班日，开启「补班日正常响铃」时即使落在周末也照常响
 *
 * 只记录国务院公告的放假 / 补班安排，普通周末不写入，由客户端按星期直接判断。
 */
@Entity(tableName = "holiday_days", indices = [Index("year")])
data class HolidayEntity(
    /** 本地日期对应的 epoch day，同时作为主键（同一天只会有一条记录） */
    @PrimaryKey val epochDay: Long,
    /** 所属年份，用于按年整体替换与判断某年数据是否已同步 */
    val year: Int,
    /** true = 放假，false = 调休补班 */
    val holiday: Boolean,
    /** 节日名称，如「春节」「国庆节」「春节前补班」 */
    val name: String = "",
)
