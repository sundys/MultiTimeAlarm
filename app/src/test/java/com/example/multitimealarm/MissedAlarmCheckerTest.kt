package com.example.multitimealarm

import com.example.multitimealarm.scheduler.MissedAlarmChecker
import com.example.multitimealarm.util.TimeUtils
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 漏响判定：计划时刻已过、且找不到对应响铃记录时才算漏响。
 *
 * 这层逻辑直接决定历史里会不会出现"其实已经响过"的误报，
 * 以及刚过点、可能正在路上的触发会不会被提前判定。
 */
class MissedAlarmCheckerTest {

    private val now = 1_796_300_000_000L

    @Test
    fun `planned time inside grace window is not reported`() {
        // 刚到点，触发可能还在路上
        assertFalse(MissedAlarmChecker.shouldReportMissed(now, now, hasRingRecord = false))
        // 宽限窗口内的稍早时刻同样不判定
        assertFalse(
            MissedAlarmChecker.shouldReportMissed(
                now - TimeUtils.TRIGGER_GRACE_MS + 1, now, hasRingRecord = false,
            )
        )
    }

    @Test
    fun `planned time past the grace window without ring record is reported`() {
        assertTrue(
            MissedAlarmChecker.shouldReportMissed(
                now - TimeUtils.TRIGGER_GRACE_MS - 1, now, hasRingRecord = false,
            )
        )
        // 几天前的计划也一样补记
        assertTrue(MissedAlarmChecker.shouldReportMissed(now - 3 * 86_400_000L, now, hasRingRecord = false))
    }

    @Test
    fun `planned time with a matching ring record is never reported`() {
        assertFalse(
            MissedAlarmChecker.shouldReportMissed(
                now - 3 * 86_400_000L, now, hasRingRecord = true,
            )
        )
    }

    @Test
    fun `future plan is not reported`() {
        assertFalse(MissedAlarmChecker.shouldReportMissed(now + 60_000L, now, hasRingRecord = false))
    }
}
