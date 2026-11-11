package com.xiaozhi.android.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * L3 显式自声识别会话（SelfListenSession）单测（v2.5.0 设计 §4.5）。
 *
 * 覆盖面（设计 §7.1 门禁）：
 *  - 进入（voice_command / setting_toggle 两种 enter_reason）；
 *  - 超时自动退出（onTick 判定 + exit_reason=timeout + duration 口径）；
 *  - 语音「停止听手机」提前退出（voice_stop）；
 *  - 设置开关组合口径：selfListenActive = 会话激活 || 设置常开（四象限）；
 *  - 断连强制退出（disconnect，防状态悬挂）；
 *  - 状态恢复（退出后可反复进入，无残留；幂等退出无副作用）。
 *
 * 时钟注入：可控假钟逐毫秒推进（设计 §4.5「时钟注入」契约），不依赖真实墙钟。
 */
class SelfListenSessionTest {

    /** 可控假钟（生产=SystemClock.elapsedRealtime 单调钟，单测用本类） */
    private class FakeClock(var now: Long = 0L) {
        fun advance(ms: Long) { now += ms }
    }

    private fun newSession(clock: FakeClock, timeoutMs: Long = 20_000L) =
        SelfListenSession(timeoutMs = timeoutMs, clock = { clock.now })

    // ---------- 进入 ----------

    @Test
    fun `进入后激活且enter_reason留档`() {
        val clock = FakeClock(1000L)
        val s = newSession(clock)
        assertFalse("未进入不激活", s.isActive)
        s.enter(SelfListenSession.ENTER_VOICE_COMMAND)
        assertTrue(s.isActive)
        assertEquals(SelfListenSession.ENTER_VOICE_COMMAND, s.currentEnterReason())
    }

    @Test
    fun `从未进入 - onTick不判定且无留档`() {
        val clock = FakeClock()
        val s = newSession(clock)
        clock.advance(60_000L)
        assertFalse(s.onTick())
        assertNull(s.lastExitReason)
        assertEquals(-1L, s.lastDurationMs)
        assertEquals("", s.currentEnterReason())
    }

    // ---------- 超时自动退出 ----------

    @Test
    fun `超时前19秒999 - onTick不收口`() {
        val clock = FakeClock()
        val s = newSession(clock)
        s.enter(SelfListenSession.ENTER_VOICE_COMMAND)
        clock.advance(19_999L)
        assertFalse(s.onTick())
        assertTrue(s.isActive)
    }

    @Test
    fun `到达20秒 - onTick恰好收口并留档timeout与时长`() {
        val clock = FakeClock()
        val s = newSession(clock)
        s.enter(SelfListenSession.ENTER_VOICE_COMMAND)
        clock.advance(20_000L)
        assertTrue("到达会话时长上限应由本次心跳收口", s.onTick())
        assertFalse(s.isActive)
        assertEquals(SelfListenSession.TIMEOUT, s.lastExitReason)
        assertEquals(20_000L, s.lastDurationMs)
    }

    @Test
    fun `onTick接受显式nowMs入参 - 不依赖clock当前值`() {
        val clock = FakeClock()
        val s = newSession(clock)
        s.enter(SelfListenSession.ENTER_VOICE_COMMAND)
        // 显式入参越过 clock（设计签名口径：缺省回退 clock）
        assertFalse(s.onTick(nowMs = 19_000L))
        assertTrue(s.onTick(nowMs = 20_500L))
        assertEquals(SelfListenSession.TIMEOUT, s.lastExitReason)
        assertEquals(20_500L, s.lastDurationMs)
    }

    // ---------- 语音停止 / 断连强制退出 ----------

    @Test
    fun `语音停止退出 - voice_stop留档并记录真实时长`() {
        val clock = FakeClock(1234L)
        val s = newSession(clock)
        s.enter(SelfListenSession.ENTER_VOICE_COMMAND)
        clock.advance(3_766L)
        assertTrue(s.exit(SelfListenSession.VOICE_STOP))
        assertFalse(s.isActive)
        assertEquals(SelfListenSession.VOICE_STOP, s.lastExitReason)
        assertEquals(3_766L, s.lastDurationMs)
    }

    @Test
    fun `断连强制退出 - disconnect防状态悬挂`() {
        val clock = FakeClock()
        val s = newSession(clock)
        s.enter(SelfListenSession.ENTER_VOICE_COMMAND)
        clock.advance(500L)
        assertTrue(s.exit(SelfListenSession.DISCONNECT))
        assertEquals(SelfListenSession.DISCONNECT, s.lastExitReason)
        assertFalse(s.isActive)
    }

    @Test
    fun `重复退出幂等 - 无副作用不覆盖留档`() {
        val clock = FakeClock()
        val s = newSession(clock)
        s.enter(SelfListenSession.ENTER_VOICE_COMMAND)
        clock.advance(100L)
        assertTrue(s.exit(SelfListenSession.VOICE_STOP))
        // 二次退出（断连分支可能重复触发）：返回 false，留档保持首次退出原因
        assertFalse(s.exit(SelfListenSession.DISCONNECT))
        assertEquals(SelfListenSession.VOICE_STOP, s.lastExitReason)
        assertEquals(100L, s.lastDurationMs)
    }

    // ---------- 状态恢复（可反复进入） ----------

    @Test
    fun `退出后可再次进入 - 新会话时长独立计算`() {
        val clock = FakeClock()
        val s = newSession(clock)
        s.enter(SelfListenSession.ENTER_VOICE_COMMAND)
        clock.advance(20_000L)
        assertTrue(s.onTick())          // 首会话超时收口
        // 二次进入（状态恢复语义）：enter 重置计时起点
        s.enter(SelfListenSession.ENTER_VOICE_COMMAND)
        assertTrue(s.isActive)
        clock.advance(19_000L)
        assertFalse("新会话 19s 未到期", s.onTick())
        clock.advance(1_000L)
        assertTrue("新会话 20s 到期", s.onTick())
        assertEquals(20_000L, s.lastDurationMs)   // 只算新会话，不含首会话 20s
    }

    @Test
    fun `超时收口后exit幂等 - 不覆盖timeout留档`() {
        val clock = FakeClock()
        val s = newSession(clock)
        s.enter(SelfListenSession.ENTER_SETTING_TOGGLE)
        clock.advance(20_000L)
        assertTrue(s.onTick())
        // onTick 已内部收口，外部（如断连路径）再调 exit：幂等 false，不覆盖
        assertFalse(s.exit(SelfListenSession.DISCONNECT))
        assertEquals(SelfListenSession.TIMEOUT, s.lastExitReason)
    }

    // ---------- 设置开关组合口径（§4.5-2） ----------

    @Test
    fun `composeSelfListenActive四象限 - 会话激活或设置常开任一为真`() {
        assertFalse(SelfListenSession.composeSelfListenActive(false, false))
        assertTrue(SelfListenSession.composeSelfListenActive(true, false))
        assertTrue(SelfListenSession.composeSelfListenActive(false, true))
        assertTrue(SelfListenSession.composeSelfListenActive(true, true))
    }

    @Test
    fun `自定义会话时长 - 尊重timeoutMs参数`() {
        val clock = FakeClock()
        val s = newSession(clock, timeoutMs = 5_000L)
        s.enter(SelfListenSession.ENTER_VOICE_COMMAND)
        clock.advance(4_999L)
        assertFalse(s.onTick())
        clock.advance(1L)
        assertTrue(s.onTick())
        assertEquals(5_000L, s.lastDurationMs)
    }
}
