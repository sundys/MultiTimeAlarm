package com.example.multitimealarm

import com.example.multitimealarm.data.HolidayUpdater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * 年度窗口与目标年份的边界：长期使用每年都要在 11/25 之后把「下一年」纳入同步目标。
 */
class HolidayUpdaterTest {

    private fun date(year: Int, month: Int, day: Int) = LocalDate.of(year, month, day)

    @Test
    fun `annual window starts on november 25`() {
        assertFalse(HolidayUpdater.isAnnualWindow(date(2026, 11, 24)))
        assertTrue(HolidayUpdater.isAnnualWindow(date(2026, 11, 25)))
        assertTrue(HolidayUpdater.isAnnualWindow(date(2026, 12, 31)))
        assertFalse(HolidayUpdater.isAnnualWindow(date(2027, 1, 1)))
    }

    @Test
    fun `target years include next year only inside the annual window`() {
        assertEquals(listOf(2026), HolidayUpdater.targetYears(date(2026, 1, 1)))
        assertEquals(listOf(2026), HolidayUpdater.targetYears(date(2026, 11, 24)))
        assertEquals(listOf(2026, 2027), HolidayUpdater.targetYears(date(2026, 11, 25)))
        assertEquals(listOf(2026, 2027), HolidayUpdater.targetYears(date(2026, 12, 31)))
        assertEquals(listOf(2027), HolidayUpdater.targetYears(date(2027, 1, 1)))
    }

    @Test
    fun `window works for every year so long term usage keeps rolling`() {
        // 连续多年检查：每一年 11/25 都要把该年的下一年纳入目标，跨年后不重复拖旧年
        (2027..2040).forEach { year ->
            assertEquals(
                "每年 11/25 必须把下一年纳入同步目标（$year）",
                listOf(year, year + 1),
                HolidayUpdater.targetYears(date(year, 11, 25)),
            )
            assertEquals(
                "跨年后只关注当年（$year）",
                listOf(year),
                HolidayUpdater.targetYears(date(year, 1, 1)),
            )
        }
    }
}
