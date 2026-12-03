package com.example.multitimealarm.data

import java.time.LocalDate

/**
 * 内存中的节假日视图：把 Room 里的全年数据整理成两个集合，供调度逐日判断。
 *
 * 刻意区分「放假」与「补班」：补班日虽然落在周末，但必须正常响铃，
 * 不能把它和普通周末混为一谈。
 */
data class HolidayCalendar(
    /** 法定放假日（epoch day） */
    val holidays: Set<Long> = emptySet(),
    /** 调休补班日（epoch day） */
    val makeUpWorkdays: Set<Long> = emptySet(),
) {

    fun isHoliday(date: LocalDate): Boolean = date.toEpochDay() in holidays

    fun isMakeUpWorkday(date: LocalDate): Boolean = date.toEpochDay() in makeUpWorkdays

    companion object {
        /** 尚未同步数据时的空视图：所有日期都按普通日期处理，保证闹钟照常响 */
        val EMPTY = HolidayCalendar()

        fun from(rows: List<HolidayEntity>): HolidayCalendar {
            if (rows.isEmpty()) return EMPTY
            val holidays = HashSet<Long>(rows.size)
            val makeUps = HashSet<Long>(rows.size / 4)
            rows.forEach { row ->
                if (row.holiday) holidays.add(row.epochDay) else makeUps.add(row.epochDay)
            }
            return HolidayCalendar(holidays, makeUps)
        }
    }
}
