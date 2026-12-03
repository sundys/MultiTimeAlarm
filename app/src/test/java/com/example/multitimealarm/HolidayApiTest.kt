package com.example.multitimealarm

import com.example.multitimealarm.data.HolidayCalendar
import com.example.multitimealarm.data.HolidayApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class HolidayApiTest {

    private val timorJson = """
        {
          "code": 0,
          "holiday": {
            "01-01": {"holiday": true, "name": "元旦", "wage": 3, "date": "2027-01-01"},
            "01-31": {"holiday": false, "name": "春节前补班", "wage": 1, "date": "2027-01-31"},
            "02-05": {"holiday": true, "name": "除夕", "wage": 3, "date": "2027-02-05"},
            "12-31": {"holiday": true, "name": "跨年", "date": "2028-12-31"}
          }
        }
    """.trimIndent()

    @Test
    fun `timor parses holidays and make up workdays`() {
        val days = HolidayApi.parseTimor(timorJson, 2027)
        assertEquals(3, days.size)
        val newYear = days.first { it.date == LocalDate.of(2027, 1, 1) }
        assertTrue(newYear.holiday)
        assertEquals("元旦", newYear.name)
        val makeUp = days.first { it.date == LocalDate.of(2027, 1, 31) }
        assertFalse(makeUp.holiday)
        assertEquals("春节前补班", makeUp.name)
    }

    @Test
    fun `timor ignores entries from other years`() {
        // 接口偶尔会带上跨年的日期，必须按年份过滤，否则会覆盖别的年份的数据
        val days = HolidayApi.parseTimor(timorJson, 2027)
        assertTrue(days.none { it.date.year != 2027 })
    }

    @Test
    fun `timor rejects non zero code`() {
        val body = """{"code": 429, "msg": "too many requests"}"""
        assertThrows(IllegalStateException::class.java) {
            HolidayApi.parseTimor(body, 2027)
        }
    }

    @Test
    fun `timor falls back to year plus month-day key when date is missing`() {
        val body = """{"code":0,"holiday":{"05-01":{"holiday":true,"name":"劳动节"}}}"""
        val days = HolidayApi.parseTimor(body, 2026)
        assertEquals(LocalDate.of(2026, 5, 1), days.single().date)
    }

    @Test
    fun `holiday cn backup source is parsed with isOffDay`() {
        val body = """
            {
              "year": 2026,
              "days": [
                {"name": "元旦", "date": "2026-01-01", "isOffDay": true},
                {"name": "元旦后补班", "date": "2026-01-04", "isOffDay": false},
                {"name": "坏数据", "date": "not-a-date", "isOffDay": true}
              ]
            }
        """.trimIndent()
        val days = HolidayApi.parseHolidayCn(body, 2026)
        assertEquals(2, days.size)
        assertTrue(days.first { it.date == LocalDate.of(2026, 1, 1) }.holiday)
        assertFalse(days.first { it.date == LocalDate.of(2026, 1, 4) }.holiday)
    }

    // 本地视图：放假与补班必须分开，补班日不能被当成放假而跳过响铃
    @Test
    fun `holiday calendar separates holidays from make up workdays`() {
        val calendar = HolidayCalendar(
            holidays = setOf(LocalDate.of(2026, 10, 1).toEpochDay()),
            makeUpWorkdays = setOf(LocalDate.of(2026, 10, 10).toEpochDay()),
        )
        assertTrue(calendar.isHoliday(LocalDate.of(2026, 10, 1)))
        assertFalse(calendar.isHoliday(LocalDate.of(2026, 10, 10)))
        assertTrue(calendar.isMakeUpWorkday(LocalDate.of(2026, 10, 10)))
        assertFalse(calendar.isMakeUpWorkday(LocalDate.of(2026, 10, 1)))
    }
}
