package com.example.multitimealarm

import com.example.multitimealarm.ring.FlipAction
import com.example.multitimealarm.ring.FlipState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlipDetectorTest {

    @Test
    fun `flip from face up to face down triggers after confirm`() {
        val state = FlipState()
        // 屏幕朝上
        assertEquals(FlipAction.NONE, state.onSample(9.5f))
        // 翻到屏幕朝下：开始确认计时
        assertEquals(FlipAction.START_CONFIRM, state.onSample(-9.5f))
        assertTrue(state.onConfirm())
        // 每次响铃只触发一次
        assertFalse(state.onConfirm())
        assertEquals(FlipAction.NONE, state.onSample(-9.5f))
    }

    @Test
    fun `starting face down does not trigger`() {
        val state = FlipState()
        assertEquals(FlipAction.NONE, state.onSample(-9.5f))
        assertEquals(FlipAction.NONE, state.onSample(-9.5f))
        assertFalse(state.onConfirm())
    }

    @Test
    fun `moving away before confirm cancels pending flip`() {
        val state = FlipState()
        state.onSample(9.5f)
        assertEquals(FlipAction.START_CONFIRM, state.onSample(-9.5f))
        // 被拿起 / 竖握：取消确认
        assertEquals(FlipAction.CANCEL_CONFIRM, state.onSample(0.5f))
        // 即使确认计时意外回调，也不再满足朝下条件
        assertFalse(state.onConfirm())
        // 再次翻到朝下仍可重新触发
        assertEquals(FlipAction.START_CONFIRM, state.onSample(-8.0f))
        assertTrue(state.onConfirm())
    }

    @Test
    fun `face up again before confirm cancels pending flip`() {
        val state = FlipState()
        state.onSample(9.5f)
        assertEquals(FlipAction.START_CONFIRM, state.onSample(-9.5f))
        assertEquals(FlipAction.CANCEL_CONFIRM, state.onSample(9.5f))
        assertFalse(state.onConfirm())
    }

    @Test
    fun `repeated face down samples do not restart confirm timer`() {
        val state = FlipState()
        state.onSample(9.5f)
        assertEquals(FlipAction.START_CONFIRM, state.onSample(-9.5f))
        assertEquals(FlipAction.NONE, state.onSample(-9.8f))
        assertTrue(state.onConfirm())
    }

    @Test
    fun `reset allows triggering again on next ringing`() {
        val state = FlipState()
        state.onSample(9.5f)
        state.onSample(-9.5f)
        assertTrue(state.onConfirm())
        state.reset()
        assertEquals(FlipAction.NONE, state.onSample(-9.5f))
        state.onSample(9.5f)
        assertEquals(FlipAction.START_CONFIRM, state.onSample(-9.5f))
        assertTrue(state.onConfirm())
    }
}
