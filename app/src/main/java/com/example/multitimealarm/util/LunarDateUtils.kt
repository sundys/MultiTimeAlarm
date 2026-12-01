package com.example.multitimealarm.util

import android.icu.util.ChineseCalendar
import android.icu.util.TimeZone
import java.time.LocalDate
import java.time.ZoneId

/**
 * 农历日期工具。
 *
 * 基于系统自带的 ICU 中国农历实现（Android 8+ 可用），提供两个方向的双向转换：
 * - [fromGregorian]：公历 → 农历（用于「选中日期后显示对应的农历日期」）
 * - [toGregorian]：农历 → 公历（用户直接按农历选择日期时使用；该农历年没有这一天时返回 null）
 *
 * 农历→公历不使用 ICU 的 set 系列字段（闰月/闰年的字段含义在不同版本有差异），
 * 而是把该农历年覆盖的公历区间逐日转换后建表查找，结果稳定且能自然识别"不存在的日期"
 * （例如小月没有三十、该年没有所选的闰月）。
 */
object LunarDateUtils {

    /** 一条农历日期；[leap] 为 true 表示闰月 */
    data class LunarDate(val year: Int, val month: Int, val day: Int, val leap: Boolean = false)

    private val CHINA_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

    private val STEMS = listOf("甲", "乙", "丙", "丁", "戊", "己", "庚", "辛", "壬", "癸")
    private val BRANCHES = listOf("子", "丑", "寅", "卯", "辰", "巳", "午", "未", "申", "酉", "戌", "亥")
    private val MONTH_NAMES = listOf(
        "正月", "二月", "三月", "四月", "五月", "六月",
        "七月", "八月", "九月", "十月", "十一月", "十二月",
    )
    private val DAY_NAMES = listOf(
        "初一", "初二", "初三", "初四", "初五", "初六", "初七", "初八", "初九", "初十",
        "十一", "十二", "十三", "十四", "十五", "十六", "十七", "十八", "十九", "二十",
        "廿一", "廿二", "廿三", "廿四", "廿五", "廿六", "廿七", "廿八", "廿九", "三十",
    )

    /** 内部缓存键：月份 + 日 + 是否闰月 */
    private data class Key(val month: Int, val day: Int, val leap: Boolean)

    /** 每年一张「农历 → 公历」表，最多缓存 4 年，避免来回切换年份时重复扫描 */
    private val yearMaps = object : LinkedHashMap<Int, Map<Key, LocalDate>>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Map<Key, LocalDate>>): Boolean =
            size > 4
    }

    /** 公历日期对应的农历日期 */
    fun fromGregorian(date: LocalDate): LunarDate = lunarOf(date)

    /** 农历日期对应的公历日期；这一天在该农历年不存在时返回 null */
    fun toGregorian(lunar: LunarDate): LocalDate? =
        mapForYear(lunar.year)[Key(lunar.month, lunar.day, lunar.leap)]

    /** 某个农历年的闰月月份（1-12）；该年没有闰月返回 null */
    fun leapMonthOf(year: Int): Int? =
        mapForYear(year).keys.firstOrNull { it.leap }?.month

    /** 农历月份名（正月 / 二月 / … / 十二月），闰月由 [LunarDate.leap] 单独表示 */
    fun monthName(month: Int): String = MONTH_NAMES[(month - 1).coerceIn(0, 11)]

    /** 农历「月日」文本，如「十月廿二」「闰六月初一」，用于列表与提示 */
    fun monthDayText(month: Int, day: Int, leap: Boolean = false): String {
        val monthText = (if (leap) "闰" else "") + monthName(month)
        return monthText + DAY_NAMES[(day - 1).coerceIn(0, 29)]
    }

    /**
     * 某农历年某月（可为闰月）的天数：29 或 30；
     * 该年没有这个月（例如所选的闰月不存在于这一年）时返回 0。
     */
    fun daysInMonth(year: Int, month: Int, leap: Boolean = false): Int = when {
        toGregorian(LunarDate(year, month, 30, leap)) != null -> 30
        toGregorian(LunarDate(year, month, 29, leap)) != null -> 29
        else -> 0
    }

    /**
     * 每年重复时的实际公历日期：农历 [year] 年 [month] 月 [day] 日。
     *
     * 生日等每年重复的场景需要两个兜底：
     * - 该农历年没有所选的闰月 → 按普通月提醒，而不是整年跳过
     * - 该月是小月（没有三十）→ 取该月最后一天（廿九）
     */
    fun yearlyOccurrence(year: Int, month: Int, day: Int, leap: Boolean = false): LocalDate? {
        val actualLeap = leap && leapMonthOf(year) == month
        val maxDay = daysInMonth(year, month, actualLeap)
        if (maxDay <= 0) return null
        return toGregorian(LunarDate(year, month, day.coerceIn(1, maxDay), actualLeap))
    }

    /** 农历日期文本，如「丙午年十月廿八」「丙午年闰六月初一」 */
    fun textOf(lunar: LunarDate): String {
        val stemBranch = STEMS[floorMod(lunar.year - 4, 10)] + BRANCHES[floorMod(lunar.year - 4, 12)]
        val month = monthName(lunar.month)
        val day = DAY_NAMES[(lunar.day - 1).coerceIn(0, 29)]
        return "${stemBranch}年${if (lunar.leap) "闰" else ""}$month$day"
    }

    private fun mapForYear(year: Int): Map<Key, LocalDate> =
        yearMaps[year] ?: buildYearMap(year).also { yearMaps[year] = it }

    /**
     * 建立某个农历年覆盖的公历区间映射。
     *
     * 农历年 [year] 通常从该年的 1/2 月开始，跨到下一年的 1/2 月结束，
     * 因此扫描 [year]-01-01 到 [year+1]-03-31 足够覆盖该农历年的全部日期。
     */
    private fun buildYearMap(year: Int): Map<Key, LocalDate> {
        val result = HashMap<Key, LocalDate>(420)
        val end = LocalDate.of(year + 1, 3, 31)
        var date = LocalDate.of(year, 1, 1)
        while (!date.isAfter(end)) {
            val lunar = lunarOf(date)
            if (lunar.year == year) {
                result[Key(lunar.month, lunar.day, lunar.leap)] = date
            }
            date = date.plusDays(1)
        }
        return result
    }

    /** 公历 → 农历：月份、日期、闰月取自 ICU，年份按春节边界推算（见 [lunarYearOf]） */
    private fun lunarOf(date: LocalDate): LunarDate {
        val calendar = chineseCalendar(date)
        return LunarDate(
            year = lunarYearOf(date),
            month = calendar.get(ChineseCalendar.MONTH) + 1,
            day = calendar.get(ChineseCalendar.DAY_OF_MONTH),
            leap = calendar.get(ChineseCalendar.IS_LEAP_MONTH) == 1,
        )
    }

    /**
     * 公历日期所属的农历年（该农历年开始的那一个公历年）。
     *
     * ICU 的 YEAR 字段是干支循环年（1-60），不能直接当作年份展示；
     * 这里改为与春节比较：春节前属于上一个农历年。春节日期有缓存，查询很便宜。
     */
    private fun lunarYearOf(date: LocalDate): Int =
        if (!date.isBefore(chineseNewYear(date.year))) date.year else date.year - 1

    private val newYearCache = HashMap<Int, LocalDate>(8)

    /** 春节（农历正月初一）对应的公历日期；公历年的春节一定落在 1/21 - 2/20 之间 */
    private fun chineseNewYear(gregorianYear: Int): LocalDate =
        newYearCache[gregorianYear] ?: run {
            val end = LocalDate.of(gregorianYear, 2, 28)
            var date = LocalDate.of(gregorianYear, 1, 15)
            while (!date.isAfter(end)) {
                val calendar = chineseCalendar(date)
                val isNewYear = calendar.get(ChineseCalendar.MONTH) == 0 &&
                    calendar.get(ChineseCalendar.DAY_OF_MONTH) == 1
                if (isNewYear) {
                    newYearCache[gregorianYear] = date
                    return@run date
                }
                date = date.plusDays(1)
            }
            // 正常不会走到这里；兜底用大致日期，保证界面不至于崩溃
            LocalDate.of(gregorianYear, 2, 4).also { newYearCache[gregorianYear] = it }
        }

    /**
     * 农历以中国标准时间（UTC+8）为准：即使用户设备在别的时区，"公历某天对应的农历日期"
     * 也按中国的日历计算，避免边界日期差一天。
     */
    private fun chineseCalendar(date: LocalDate): ChineseCalendar = ChineseCalendar().apply {
        timeZone = TimeZone.getTimeZone(CHINA_ZONE.id)
        timeInMillis = date.atStartOfDay(CHINA_ZONE).toInstant().toEpochMilli()
    }

    private fun floorMod(value: Int, mod: Int): Int = ((value % mod) + mod) % mod
}
