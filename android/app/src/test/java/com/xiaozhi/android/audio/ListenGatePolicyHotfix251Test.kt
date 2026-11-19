package com.xiaozhi.android.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hotfix v2.5.1 RCA-3 L1 加固单测（SRE v4 §3/§7.3-1~4，回归防护 #7）。
 *
 * 逐项对应（数值口径：常规门槛 400、holdoff 600ms（echoRisk=true）、
 * 预滚 600ms、播放期开门 streak=5×2=10 帧、回声底采集窗 10 帧（200ms）
 * 取中位数、抬升系数分档 2.0/2.5（档界 1500）、突强回填 α=0.5、
 * EMA α=0.2）：
 *  ① RCA-3-1 上升沿中位数初始化：弱拍+瞬态混合采集窗 → floor=中位数（非均值），
 *     抬升门槛真实生效；
 *  ② RCA-3-1 突强帧回填且不计 streak：1500 级器乐突强 1 帧回填（floor 700→1100）、
 *     门槛自锁 2200，后续突强落回门外 → 旧实现（不回填+计入 streak）必开门；
 *     回声底采集窗内 streak 冻结（unprotected 窗不得凑满开门）；
 *  ③ RCA-3-2 分档抬升：floor<1500 → 2.0×（2050 可开门）；floor≥1500 → 2.5×
 *     （3300 挡下、4200 放行）；
 *  ④ RCA-3-2 streak 翻倍：播放期 10 帧才开门（非播放期保持 5 帧）；
 *  ⑤ RCA-3-3 holdoff 冻结 streak：holdoff 内 40 帧超阈不累计，holdoff 结束重新
 *     计满 10 帧才开门（旧实现 holdoff 一到立即带全量回声预滚开门）；
 *  ⑥ RCA-3-4 时间窗守卫 wasGateOpenWithinMs：开门态刷新基准、超窗归 false、
 *     新会话复位归 false（旧 everOpened 会话级一次性失效语义废弃）。
 *  ⑦⑧ 修复轮（评审 🔴-1，接线层）：MainViewModel.onLocalSpeechEnd 守卫自
 *     !everOpened 观测段抬出后的生产接线契约——吞伪端点条件 =
 *     播放中（isPhoneAudioActive）+ 非旁路（SelfListenSession
 *     .composeSelfListenBypass 真函数裁决）+ !wasGateOpenWithinMs(2000)。
 *     ⑦ 复现报告 §3.2 证据二场景（真人开门一次 → 音乐继续污染 VAD → 超窗伪
 *     端点必须吞；真句收尾 <2s 窗内放行）；⑧ 守卫判定矩阵（旁路豁免 × 播放态 ×
 *     窗内/超窗 × 从未开门口径回归）。
 *
 * 时间口径：onListeningStart(0, echoRisk=true) → holdoff 至 600ms；
 * 采集窗 10 帧 t=0..180；测试帧自 t=600 起（出 holdoff）。
 */
class ListenGatePolicyHotfix251Test {

    companion object {
        const val FRAME_MS = 20L
        const val HOLDOFF_END = 600L
        /** 守卫时间窗（对齐 MainViewModel.PSEUDO_ENDPOINT_GUARD_WINDOW_MS=2000） */
        const val WINDOW_MS = 2000L
    }

    private fun feed(
        p: ListenGatePolicy,
        t: Long,
        rms: Float,
        vad: Boolean = false,
        playback: Boolean = false,
        selfListen: Boolean = false,
    ): List<ShortArray> = p.process(t, rms, mkFrame(), vad, playback, selfListen)

    private fun mkFrame(): ShortArray = ShortArray(320)

    // ==================== ① RCA-3-1 中位数初始化 ====================

    @Test
    fun `回声底上升沿 - 中位数初始化抗瞬态污染（500×9加5000 → floor=500 而非均值950）`() {
        val p = ListenGatePolicy()
        p.onListeningStart(0L, echoRisk = true)
        var t = 0L
        // 10 帧采集窗：9 帧 500 弱拍 + 1 帧 5000 瞬态 → 中位数 500（均值 950 被瞬态污染）
        repeat(9) { feed(p, t, 500f, playback = true); t += FRAME_MS }
        feed(p, t, 5000f, playback = true); t += FRAME_MS
        assertEquals("回声底必须取中位数（抗瞬态）", 500f, p.currentPlaybackFloorRms(), 0.001f)
        // 中位数 500 → 抬升门槛 = max(400, 1000)=1000：900 级回声（>常规 400）挡下
        t = HOLDOFF_END
        repeat(12) { feed(p, t, 900f, vad = true, playback = true); t += FRAME_MS }
        assertFalse("900 < 抬升门槛 1000，不得开门（首帧初始化会被 5000 钉低/均值被抬高均失真）", p.isOpen)
    }

    // ==================== ② RCA-3-1 突强回填 + 采集窗冻结 ====================

    @Test
    fun `突强帧治理 - 回填自锁门槛且不计streak 旧实现必开门新实现挡下`() {
        val p = ListenGatePolicy()
        p.onListeningStart(0L, echoRisk = true)
        var t = 0L
        // 采集窗：稳态 700 → floor=700 → 抬升门槛 1400
        repeat(10) { feed(p, t, 700f, playback = true); t += FRAME_MS }
        assertEquals(700f, p.currentPlaybackFloorRms(), 0.001f)
        // holdoff 内填充（不出 holdoff，无状态副作用）
        t = 200L
        repeat(20) { feed(p, t, 700f, playback = true); t += FRAME_MS }
        // 突强序列 t=600 起：1500 ≥ 1400 达抬升门槛、VAD 未检出 → 突强帧回填
        // （α=0.5：700→1100），门槛自锁 max(400,2200)=2200 → 后续 1500 落回门外。
        // 帧数取 3（旧稿 15 帧）：1500 低于自锁门槛的帧会被既有 EMA（欠阈帧更新
        // 语义，α=0.2）持续吸收——15 帧后 floor≈1482、门槛≈2965，会把后续真人
        // 2600 压在门外（约束③判据失效，与突强治理无关）；3 帧即可验证回填+自锁
        repeat(3) { feed(p, t, 1500f, playback = true); t += FRAME_MS }
        assertFalse("器乐突强 1500 不得凑满开门（旧实现不回填+计入 streak 必开门）", p.isOpen)
        val floor = p.currentPlaybackFloorRms()
        assertTrue(
            "突强帧必须快速回填（3 帧 700→1100→1180→1244；不回填 3 帧 EMA 仅≈1090）: $floor",
            floor > 1150f && floor < 1350f
        )
        // 硬约束③：真人叠加（VAD 检出、2600 > 回填后门槛 ≈2489）仍可开门
        // （10 帧 streak 翻倍后开门，回声底不被真人帧污染——vad 帧不回填）
        var opened = false
        repeat(12) {
            if (feed(p, t, 2600f, vad = true, playback = true).isNotEmpty()) opened = p.isOpen
            t += FRAME_MS
        }
        assertTrue("真人叠加 2600 必须可开门（突强治理不得压死召回）", opened)
    }

    // ==================== ③ RCA-3-2 分档抬升 2.0/2.5 ====================

    @Test
    fun `分档抬升 - 低底噪1000用2倍抬升 2050真人可开门`() {
        val p = ListenGatePolicy()
        p.onListeningStart(0L, echoRisk = true)
        var t = 0L
        repeat(10) { feed(p, t, 1000f, playback = true); t += FRAME_MS }
        assertEquals(1000f, p.currentPlaybackFloorRms(), 0.001f)
        t = HOLDOFF_END
        var opened = false
        repeat(12) {
            if (feed(p, t, 2050f, vad = true, playback = true).isNotEmpty()) opened = p.isOpen
            t += FRAME_MS
        }
        assertTrue("floor=1000(<1500) → 门槛 2000×2.0 → 2050 必须开门（若误用 2.5 档则挡下）", opened)
    }

    @Test
    fun `分档抬升 - 高底噪1600用2点5倍 3300挡下4200放行`() {
        val p = ListenGatePolicy()
        p.onListeningStart(0L, echoRisk = true)
        var t = 0L
        repeat(10) { feed(p, t, 1600f, playback = true); t += FRAME_MS }
        assertEquals(1600f, p.currentPlaybackFloorRms(), 0.001f)
        t = HOLDOFF_END
        // 高档 2.5×：入场视图门槛 max(400, 1600×2.5)=4000 → 3300 未达抬升门槛
        // → 不参与开门累计且计入 blocked 观测（falsifiable：若误用 2.0 档，
        // 3300 ≥ 3200 首帧即 loud——本段 blocked 增量=9 ≠ 10 且 streak 会开始累计）
        val blockedBefore = p.playbackGateBlockedLoudFrames
        repeat(10) { feed(p, t, 3300f, vad = true, playback = true); t += FRAME_MS }
        assertEquals(
            "3300 段 10 帧全部计入 blocked（2.0 档误用则首帧 loud，增量=9）",
            blockedBefore + 10L, p.playbackGateBlockedLoudFrames
        )
        assertFalse("高底噪分档抬升必须生效", p.isOpen)
        // 4200 ≥ 2.5×1600=4000 → 真人可开门（约束③）。用干净实例：上段 3300 帧
        // 低于门槛被既有 EMA 语义逐步吸收（floor 已偏离 1600），混入会引入无关变量
        val p2 = ListenGatePolicy()
        p2.onListeningStart(0L, echoRisk = true)
        var t2 = 0L
        repeat(10) { feed(p2, t2, 1600f, playback = true); t2 += FRAME_MS }
        var opened = false
        var t3 = HOLDOFF_END
        repeat(12) {
            if (feed(p2, t3, 4200f, vad = true, playback = true).isNotEmpty()) opened = p2.isOpen
            t3 += FRAME_MS
        }
        assertTrue("4200 ≥ 4000 真人必须可开门（约束③）", opened)
    }

    // ==================== ④ RCA-3-2 streak 翻倍 ====================

    @Test
    fun `streak翻倍 - 播放期10帧才开门 非播放期保持5帧`() {
        // 非播放期对照（v2.3.13 行为零回退）：5 帧开门
        val p2 = ListenGatePolicy()
        p2.onListeningStart(0L, echoRisk = true)
        var t2 = HOLDOFF_END
        repeat(4) { assertFalse(feed(p2, t2, 500f).isEmpty() && p2.isOpen); t2 += FRAME_MS }
        assertFalse("非播放期 4 帧不得开门", p2.isOpen)
        feed(p2, t2, 500f); t2 += FRAME_MS
        assertTrue("非播放期第 5 帧开门（v2.3.13 语义）", p2.isOpen)

        // 播放期：门槛抬升后超阈帧需 10 帧（200ms）才开门
        val p = ListenGatePolicy()
        p.onListeningStart(0L, echoRisk = true)
        var t = 0L
        repeat(10) { feed(p, t, 300f, playback = true); t += FRAME_MS } // floor=300 → 门槛 600
        t = HOLDOFF_END
        repeat(5) { assertFalse("播放期 5 帧（旧 openFrames）不得开门", feed(p, t, 650f, vad = true, playback = true).isNotEmpty() && p.isOpen); t += FRAME_MS }
        assertFalse("streak 翻倍必须生效（650 ≥ 600×2.0=600 达阈）", p.isOpen)
        repeat(5) { feed(p, t, 650f, vad = true, playback = true); t += FRAME_MS }
        assertTrue("播放期第 10 帧开门（5×2 翻倍）", p.isOpen)
    }

    // ==================== ⑤ RCA-3-3 holdoff 冻结 streak ====================

    @Test
    fun `holdoff冻结 - 持续回声holdoff内不累计 出holdoff重新计满10帧才开门`() {
        // holdoff 拉长到 1000ms 以隔离「采集窗完成后再冻结 800ms」的观测窗
        val p = ListenGatePolicy(holdoffMs = 1000L)
        p.onListeningStart(0L, echoRisk = true)
        var t = 0L
        repeat(10) { feed(p, t, 500f, playback = true); t += FRAME_MS } // floor=500 → 门槛 1000
        // holdoff 内持续超阈回声（vad=true 真人形态，避免突强回填分支）：
        // 40 帧（800ms）不累计——旧实现此处 streak=40，holdoff 一到立即开门
        repeat(40) { feed(p, t, 1400f, vad = true, playback = true); t += FRAME_MS }
        assertFalse("holdoff 内 streak 必须冻结（t=980 未出 holdoff）", p.isOpen)
        // 出 holdoff：重新计满 10 帧（200ms）才开门
        feed(p, 1000L, 1400f, vad = true, playback = true)
        assertFalse("holdoff 结束第 1 帧不得立即开门（旧实现带全量回声预滚开门=RCA-3-3 缺口）", p.isOpen)
        repeat(9) { feed(p, t + FRAME_MS, 1400f, vad = true, playback = true); t += FRAME_MS }
        assertTrue("出 holdoff 后计满 10 帧开门", p.isOpen)
    }

    // ==================== ⑥ RCA-3-4 时间窗守卫 wasGateOpenWithinMs ====================

    @Test
    fun `时间窗守卫 - 开门态刷新基准 超窗false 新会话复位false`() {
        val p = ListenGatePolicy()
        p.onListeningStart(0L, echoRisk = true)
        // 从未开门：任意时刻 false
        assertFalse("从未开门 → false（守卫可吞）", p.wasGateOpenWithinMs(2000L, 5000L))
        // 非播放期开门（t=600..680 第 5 帧），开门态继续刷新基准
        var t = HOLDOFF_END
        repeat(5) { feed(p, t, 500f); t += FRAME_MS }
        assertTrue("第 5 帧应开门", p.isOpen)
        feed(p, t, 500f); t += FRAME_MS  // 开门态帧刷新 lastGateOpenMomentMs=t
        val lastOpenMoment = t - FRAME_MS
        assertTrue("刚处于开门态 → true（收尾有真人上下文）", p.wasGateOpenWithinMs(2000L, lastOpenMoment))
        assertTrue("窗内（+900ms ≤ 2000ms）→ true", p.wasGateOpenWithinMs(2000L, lastOpenMoment + 900L))
        assertFalse("超窗（+2100ms > 2000ms）→ false（守卫恢复吞伪端点）", p.wasGateOpenWithinMs(2000L, lastOpenMoment + 2100L))
        // 新聆听会话复位（旧 everOpened 会话级失效语义废弃的时间窗等价红线）
        p.onListeningStart(t + 5000L, echoRisk = true)
        assertFalse("新会话复位 → false", p.wasGateOpenWithinMs(2000L, t + 5000L))
    }

    // ==================== ⑦⑧ 修复轮（评审 🔴-1）：接线层契约 ====================

    /**
     * 构造「真人开门过一次 → 门已关」的播放期会话（RCA-3-4 接线层场景基座，
     * 报告 §3.2 证据二前置状态）：
     *  - 采集窗 10 帧 @300（播放期）→ floor=300 → 抬升门槛 max(400,600)=600；
     *  - t=600（出 holdoff）起 10 帧 @2600 vad=true → 播放期 streak 翻倍 10 帧开门
     *    （everOpened=true，旧实现守卫自此对整个会话失明的起点）；
     *  - 之后静音帧 @100：hangover 800ms 到期自然关门——关门帧先刷新
     *    lastGateOpenMomentMs 再置 isOpen=false（策略实现顺序），故关门帧时刻
     *    即「最后开门态时刻」（与 wasGateOpenWithinMs 基准严格对齐）。
     * 返回最后开门态时刻（closedAt）。
     */
    private fun openOnceThenGateClosed(p: ListenGatePolicy): Long {
        p.onListeningStart(0L, echoRisk = true)
        var t = 0L
        repeat(10) { feed(p, t, 300f, playback = true); t += FRAME_MS }
        t = HOLDOFF_END
        repeat(9) {
            feed(p, t, 2600f, vad = true, playback = true); t += FRAME_MS
        }
        assertFalse("播放期 streak 翻倍：第 9 帧不得提前开门", p.isOpen)
        feed(p, t, 2600f, vad = true, playback = true); t += FRAME_MS
        assertTrue("真人开门（证据二前提：everOpened=true）", p.isOpen && p.everOpened)
        var closedAt = -1L
        var guard = 0
        while (p.isOpen && guard < 80) {
            feed(p, t, 100f, playback = true)
            if (!p.isOpen) closedAt = t
            t += FRAME_MS
            guard++
        }
        assertTrue("静音超 hangover(800ms) 应关门（真句结束后门自然关）", closedAt > 0L)
        return closedAt
    }

    /**
     * 生产接线契约复刻（MainViewModel.onLocalSpeechEnd，评审 🔴-1 修复后的守卫）：
     * 吞伪端点 = 播放中 && 非旁路 && 收尾时刻不在「最后开门态」时间窗内。
     * 三个消费项均为生产真源：playbackActive 对应 isPhoneAudioActive 场景输入；
     * bypassed 用 SelfListenSession.composeSelfListenBypass 真函数裁决（勿手写
     * 等价式——接线回归必须钉住生产实现）；窗判定走真实策略状态。
     */
    private fun pseudoEndpointSwallowed(
        p: ListenGatePolicy,
        playbackActive: Boolean,
        sessionActive: Boolean,
        settingEnabled: Boolean,
        ttsPlaybackActive: Boolean,
        atMs: Long,
    ): Boolean {
        val bypassed = SelfListenSession.composeSelfListenBypass(
            sessionActive = sessionActive,
            settingEnabled = settingEnabled,
            ttsPlaybackActive = ttsPlaybackActive,
            musicPlaybackActive = playbackActive,
        )
        return playbackActive && !bypassed && !p.wasGateOpenWithinMs(WINDOW_MS, atMs)
    }

    @Test
    fun `接线层伪端点守卫 - 真人开门后音乐继续污染VAD 超窗伪端点必须吞 窗内真句收尾放行`() {
        val p = ListenGatePolicy()
        val closedAt = openOnceThenGateClosed(p)
        // 真句收尾时间线：最后真声帧 = HOLDOFF_END+10×20=800 → VAD 1.2s 静音切段
        // =2000 → 门 hangover 关于 1600（closedAt）→ 收尾距最后开门态 = 400ms，
        // 换算必须严格自洽（falsifiable：口径错位立即暴露）
        val speechEndMs = HOLDOFF_END + 10 * FRAME_MS
        val vadEndpointMs = speechEndMs + 1200L
        assertEquals("真句收尾=关门后 400ms（VAD 切段 1.2s - hangover 0.8s）",
            closedAt + 400L, vadEndpointMs)
        // 证据二核心断言：音乐继续污染 VAD，伪端点在关门 2.1s 后触发 → 必须吞
        // （旧实现 everOpened=true 会话级豁免 → 伪端点劫持应答 = SRE §3.2 证据二）
        assertTrue(
            "超窗伪端点必须吞（RCA-3-4 接线：everOpened=true 不再豁免整个会话）",
            pseudoEndpointSwallowed(
                p, playbackActive = true, sessionActive = false, settingEnabled = false,
                ttsPlaybackActive = false, atMs = closedAt + 2100L
            )
        )
        // 对照：真句收尾（400ms，窗内 2s）→ 不吞，正常收尾（约束③）
        assertFalse(
            "窗内真句收尾必须放行（约束③：收尾距最后开门态 400ms < 2s）",
            pseudoEndpointSwallowed(
                p, playbackActive = true, sessionActive = false, settingEnabled = false,
                ttsPlaybackActive = false, atMs = vadEndpointMs
            )
        )
    }

    @Test
    fun `接线层守卫判定矩阵 - 旁路豁免×播放态×窗内超窗×从未开门口径回归`() {
        val p = ListenGatePolicy()
        val closedAt = openOnceThenGateClosed(p)
        val staleMs = closedAt + 2100L   // 超窗伪端点（>2s）
        val freshMs = closedAt + 400L    // 窗内真句收尾
        // 超窗 + 播放 + 非旁路 → 吞（修复核心）
        // 传参序：p, playbackActive, sessionActive, settingEnabled, ttsPlaybackActive, atMs
        assertTrue(pseudoEndpointSwallowed(p, true, false, false, false, staleMs))
        // 超窗 + 播放 + 限时会话旁路（sessionActive=true 豁免照旧，安全形态）→ 不吞
        assertFalse(pseudoEndpointSwallowed(p, true, true, false, false, staleMs))
        // 超窗 + 播放 + 常开位音乐发声期（settingEnabled=true 无 TTS → RCA-1 豁免保持）
        // → 不吞（音乐上传是常开诉求本身，守卫让位）
        assertFalse(pseudoEndpointSwallowed(p, true, false, true, false, staleMs))
        // 超窗 + 播放 + 常开位 TTS 期（TTS 出声不豁免，RCA-1 场景护栏）→ 吞
        assertTrue(pseudoEndpointSwallowed(p, true, false, true, true, staleMs))
        // 超窗 + 非播放期 → 守卫不介入（不吞，正常收尾，v2.3.x 行为零回退）
        assertFalse(pseudoEndpointSwallowed(p, false, false, false, false, staleMs))
        // 窗内真句收尾 + 播放 + 非旁路 → 不吞（约束③）
        assertFalse(pseudoEndpointSwallowed(p, true, false, false, false, freshMs))
        // 从未开门（新会话复位 lastGateOpenMomentMs=0）+ 播放 + 非旁路 → 吞
        // （v2.5.0 原口径保持：GATE_NEVER_OPENED 观测段行为不变）
        p.onListeningStart(staleMs + 5000L, echoRisk = true)
        assertTrue(pseudoEndpointSwallowed(p, true, false, false, false, staleMs + 5100L))
    }
}
