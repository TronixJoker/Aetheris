package com.xiaozhi.android.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ListenGatePolicy 播放感知扩展单测（v2.5.0 设计 §4.1，L1 主防线）。
 *
 * 门禁来源（设计 §7.1，黄金对照优先）：
 *  ① playbackActive=false 全参数组合与 v2.3.13 行为**逐帧对照**（防回归红线：
 *     默认参数向后兼容，非播放期逐字节等价）；
 *  ② 回声底 EMA 收敛（关门期更新 / 开门期冻结 / holdoff 期冻结 / 上升沿首帧初始化）；
 *  ③ 抬升开门：稳态音乐 600 + 真人叠加 1600 → 开门且预滚完整；
 *  ④ 误开门边界：稳态 600 → 突强 1400（>600×1.5=900）→ 允许开门（设计预期行为，
 *     标注 L2 兜底，非缺陷）；
 *  ⑤ 播放期 VAD 佐证禁用（vadActive 持续 1s 不武装、不观察放行）；
 *  ⑥ selfListenActive=true 旁路：播放期行为与 v2.3.13 完全一致（黄金对照）；
 *  ⑦ keepalive 帧维持（防 1005 空闲断链回归，v2.3.8 治理成果不回退）。
 *
 * 口径沿用既有 ListenGatePolicyTest：20ms/帧、预滚 600ms=30 帧、常规门槛 400、
 * marker（帧内唯一递增值）校验回放身份。
 */
class ListenGatePolicyPlaybackTest {

    private companion object {
        const val FRAME_MS = 20L
        const val OPEN_RMS = 2000f      // 典型近场真人声（远超一切门槛）
        const val NOISE_RMS = 300f      // 环境底噪
        const val MUSIC_STEADY = 600f   // 稳态音乐回声底（>常规门槛 400，<抬升门槛 900）
        const val VOICE_OVER_MUSIC = 1600f  // 真人叠加在音乐上（>抬升门槛 900）
        const val MUSIC_SURGE = 1400f   // 音乐动态突强（>抬升门槛 900，L2 兜底边界）
    }

    private var seq = 0
    private fun mkFrame(): ShortArray {
        seq++
        return ShortArray(320) { seq.toShort() }
    }

    private fun markerOf(frame: ShortArray) = frame[0].toInt()

    private fun feed(
        p: ListenGatePolicy,
        t: Long,
        rms: Float,
        vad: Boolean = false,
        playback: Boolean = false,
        selfListen: Boolean = false,
    ): List<ShortArray> = p.process(t, rms, mkFrame(), vad, playback, selfListen)

    // ==================== ① 黄金对照：默认参数逐字节等价 v2.3.13 ====================

    /**
     * 黄金对照骨架：两个同构实例，A 用 v2.3.13 旧形态调用（不传新参数），
     * B 显式传 playbackActive=false / selfListenActive=false，同帧同参数喂入，
     * 断言逐帧输出数量与帧身份（marker）完全一致 + 终态一致。
     */
    private fun goldenCompare(adaptive: Boolean, withVad: Boolean) {
        val a = ListenGatePolicy(adaptive = adaptive)
        val b = ListenGatePolicy(adaptive = adaptive)
        a.onListeningStart(0L, echoRisk = true)
        b.onListeningStart(0L, echoRisk = true)

        var t = 0L
        fun step(rms: Float, vad: Boolean) {
            val frame = mkFrame() // 同一帧对象喂两实例（process 不改写帧内容）
            val outA = a.process(t, rms, frame, vad)
            val outB = b.process(t, rms, frame, vad, playbackActive = false, selfListenActive = false)
            assertEquals("t=$t 输出帧数应一致", outA.size, outB.size)
            assertEquals(
                "t=$t 回放帧身份应逐帧一致",
                outA.map { markerOf(it) },
                outB.map { markerOf(it) },
            )
            t += FRAME_MS
        }

        // 场景脚本：安静预滚 → holdoff 边界开门 → hangover 停顿 → 关门 → 静默 →
        // 重开（quick holdoff）→ 再开门 → 长静默（keepalive 周期）
        repeat(30) { step(NOISE_RMS, withVad && it % 3 == 0) }          // holdoff 内填预滚
        repeat(5) { step(OPEN_RMS, withVad) }                            // t=600 开门 + 预滚回放
        repeat(10) { step(NOISE_RMS, false) }                            // hangover 句间停顿
        repeat(50) { step(NOISE_RMS, false) }                            // 关门 + 静默
        a.onListeningStart(t, echoRisk = false)
        b.onListeningStart(t, echoRisk = false)
        repeat(3) { step(OPEN_RMS, false) }                              // 新 holdoff 内超阈
        repeat(6) { step(OPEN_RMS, false) }                              // 出 holdoff 开门
        repeat(300) { step(NOISE_RMS, withVad && it % 50 == 0) }         // 长静默 keepalive

        assertEquals("终态 isOpen 应一致", a.isOpen, b.isOpen)
        assertEquals("终态 everOpened 应一致", a.everOpened, b.everOpened)
    }

    // 注：方法名内的版本号写作 v2_3_13——反引号名映射 JVM 方法名，'.' 非法
    @Test
    fun `黄金对照-非adaptive - 非播放期与v2_3_13逐帧等价`() {
        goldenCompare(adaptive = false, withVad = false)
    }

    @Test
    fun `黄金对照-非adaptive带vad - 非播放期与v2_3_13逐帧等价`() {
        goldenCompare(adaptive = false, withVad = true)
    }

    @Test
    fun `黄金对照-adaptive带vad路径 - 非播放期与v2_3_13逐帧等价`() {
        goldenCompare(adaptive = true, withVad = true)
    }

    @Test
    fun `黄金对照-L3自声会话 - 播放期行为与无播放完全一致`() {
        // ⑥ selfListenActive=true 旁路：B 播放中但处于 L3 会话 → playbackGated=false，
        // 一切行为（门槛/EMA/VAD 佐证/nf）与非播放的 A 完全一致
        val a = ListenGatePolicy(adaptive = true)
        val b = ListenGatePolicy(adaptive = true)
        a.onListeningStart(0L, echoRisk = true)
        b.onListeningStart(0L, echoRisk = true)
        var t = 0L
        fun step(rms: Float, vad: Boolean) {
            val frame = mkFrame()
            val outA = a.process(t, rms, frame, vad)
            val outB = b.process(t, rms, frame, vad, playbackActive = true, selfListenActive = true)
            assertEquals("t=$t L3 旁路下输出帧数应与非播放一致", outA.size, outB.size)
            assertEquals(
                "t=$t L3 旁路下回放帧身份应与非播放一致",
                outA.map { markerOf(it) },
                outB.map { markerOf(it) },
            )
            t += FRAME_MS
        }
        // 音乐稳态 600 会正常开门（L1 旁路=回到常规门槛 400）：行为与无播放一致
        repeat(30) { step(MUSIC_STEADY, false) }     // holdoff + 预滚
        repeat(5) { step(MUSIC_STEADY, true) }       // t=600 后 600>400 开门（同 A）
        repeat(10) { step(NOISE_RMS, true) }         // hangover
        repeat(60) { step(NOISE_RMS, false) }        // 关门静默
        assertEquals("L3 会话期开门状态应与非播放一致", a.isOpen, b.isOpen)
        assertEquals(a.everOpened, b.everOpened)
    }

    // ==================== ② 回声底 EMA 收敛与冻结 ====================

    @Test
    fun `回声底EMA - 上升沿中位数采集窗初始化且holdoff期冻结`() {
        val p = ListenGatePolicy()
        p.onListeningStart(0L, echoRisk = true)
        var t = 0L
        // hotfix v2.5.1 RCA-3-1：首帧不再立即初始化——进入 10 帧（200ms）中位数
        // 采集窗（旧实现首帧钉值：上升沿落弱拍/间隙时门槛形同虚设）
        feed(p, t, 700f, playback = true); t += FRAME_MS
        assertEquals("采集窗未满时 floor 不初始化（-1）", -1f, p.currentPlaybackFloorRms(), 0.001f)
        // 采集窗剩余 9 帧 700（holdoff 内）→ 第 10 帧（t=180）中位数初始化
        repeat(9) { feed(p, t, 700f, playback = true); t += FRAME_MS }
        assertEquals("采集窗满 → 中位数初始化 floor=700", 700f, p.currentPlaybackFloorRms(), 0.001f)
        // holdoff 内继续喂 900（t=200..580，共 20 帧）：EMA 冻结（更新要求出
        // holdoff），floor 保持 700
        repeat(20) { feed(p, t, 900f, playback = true); t += FRAME_MS }
        assertEquals("holdoff 期 EMA 应冻结", 700f, p.currentPlaybackFloorRms(), 0.001f)
        // 出 holdoff 后 EMA 开始向 900 收敛（t=600 ≥ holdoffUntilMs=600）
        feed(p, t, 900f, playback = true); t += FRAME_MS
        assertEquals("出 holdoff 后第一帧 EMA：700+0.2×200=740", 740f, p.currentPlaybackFloorRms(), 0.001f)
    }

    @Test
    fun `回声底EMA - 关门期持续收敛到稳态音乐水平`() {
        val p = ListenGatePolicy()
        p.onListeningStart(0L, echoRisk = true)
        var t = 0L
        // 上升沿 600 初始化（t=0），holdoff 内 30 帧不更新
        repeat(30) { feed(p, t, MUSIC_STEADY, playback = true); t += FRAME_MS }
        assertEquals(600f, p.currentPlaybackFloorRms(), 0.001f)
        // 出 holdoff 后喂 800：EMA 向 800 收敛（10 帧 → 600×0.8^10 + 800×(1-0.8^10) ≈ 778.5）
        repeat(10) { feed(p, t, 800f, playback = true); t += FRAME_MS }
        val floor10 = p.currentPlaybackFloorRms()
        assertTrue("10 帧后应收敛到 (770,790)，实际=$floor10", floor10 in 770f..790f)
        // 长期收敛：50 帧后贴近 800（<799 即视为收敛）
        repeat(40) { feed(p, t, 800f, playback = true); t += FRAME_MS }
        assertTrue("50 帧后应收敛到 ≈800", p.currentPlaybackFloorRms() > 799f)
    }

    @Test
    fun `回声底EMA - 开门期冻结不污染基线`() {
        val p = ListenGatePolicy()
        p.onListeningStart(0L, echoRisk = true)
        var t = 0L
        // 稳态音乐建立回声底 600（采集窗 10 帧 holdoff 内完成中位数初始化）
        repeat(30) { feed(p, t, MUSIC_STEADY, playback = true); t += FRAME_MS }
        // 真人叠加开门（1600 ≥ 600×2.0=1200 抬升门槛；hotfix v2.5.1：播放期开门
        // streak 翻倍 5×2=10 帧；vad=true 按 VAD 检出真人处理——不触发突强回填）
        repeat(10) { feed(p, t, VOICE_OVER_MUSIC, vad = true, playback = true); t += FRAME_MS }
        assertTrue(p.isOpen)
        val floorAtOpen = p.currentPlaybackFloorRms()
        assertEquals("开门时 floor 应为稳态 600（真人帧不污染回声底）", 600f, floorAtOpen, 0.001f)
        // 开门期间喂 800（真人叠加段）：floor 冻结（防真人声污染回声基线）
        repeat(10) { feed(p, t, 800f, playback = true); t += FRAME_MS }
        assertEquals("开门期 EMA 应冻结", floorAtOpen, p.currentPlaybackFloorRms(), 0.001f)
    }

    // ==================== ③④ 抬升门槛与开门行为 ====================

    @Test
    fun `播放期稳态音乐600 - 抬升门槛900下不开门且blocked计数累计`() {
        val p = ListenGatePolicy()
        p.onListeningStart(0L, echoRisk = true)
        var t = 0L
        repeat(230) { feed(p, t, MUSIC_STEADY, playback = true); t += FRAME_MS } // 4.6s
        assertFalse("稳态回声 600 < 抬升门槛 900，不应开门", p.isOpen)
        assertFalse(p.everOpened)
        // blocked 计数：达到常规门槛 400 但未达抬升门槛 900 的帧（含 holdoff 期 30 帧，
        // 计数条件不含 holdoff 限制——纯观测口径）
        assertEquals("全部 230 帧均为「本可开门」能量被抬升门槛挡下", 230L, p.playbackGateBlockedLoudFrames)
    }

    @Test
    fun `播放期真人叠加1600 - 开门且回放完整600ms预滚`() {
        val p = ListenGatePolicy()
        p.onListeningStart(0L, echoRisk = true)
        var t = 0L
        repeat(30) { feed(p, t, MUSIC_STEADY, playback = true); t += FRAME_MS } // holdoff + 预滚填满
        var flushed = emptyList<ShortArray>()
        repeat(10) { // t=600..780：1600 ≥ 1200 抬升门槛（v2.5.1 分档 2.0×600）→ 10 帧开门
            flushed = feed(p, t, VOICE_OVER_MUSIC, vad = true, playback = true)
            t += FRAME_MS
        }
        assertTrue("真人叠加声应穿透抬升门槛开门", p.isOpen)
        assertTrue(p.everOpened)
        assertEquals("开门回放应为完整 600ms 预滚（30 帧）", 30, flushed.size)
        // 已喂 40 帧，回放最近 30 帧：marker 11..40（无重复无遗漏）
        assertEquals(11, markerOf(flushed.first()))
        assertEquals(40, markerOf(flushed.last()))
        assertEquals(flushed.size, flushed.distinctBy { markerOf(it) }.size)
    }

    @Test
    fun `播放期突强1400 - 突强治理回填自锁挡下（v2_5_1 RCA-3-1 缺口关闭）`() {
        // hotfix v2.5.1 RCA-3-1 推翻 v2.5.0 设计 §7.1-④「突强允许开门」预期边界：
        // 稳态 600 → 突强 1400（超 600×2.0=1200 抬升门槛、VAD 未检出）→ 突强帧
        // α=0.5 快速回填回声底并退出开门累计，门槛自锁后突强落回门外——旧实现
        // 突强 5 帧直接开门，是「音乐突强 100ms 放行」主诉路径，L2 兜底口径废弃
        val p = ListenGatePolicy()
        p.onListeningStart(0L, echoRisk = true)
        var t = 0L
        repeat(30) { feed(p, t, MUSIC_STEADY, playback = true); t += FRAME_MS } // 稳态 600
        var opened = false
        repeat(5) {
            val out = feed(p, t, MUSIC_SURGE, playback = true)
            opened = p.isOpen
            t += FRAME_MS
        }
        assertFalse("突强帧不得凑满开门（v2.5.1 突强治理）", opened)
        // 回填自锁：floor 600 → 1000 → 1080 → …（α=0.5 首帧快跳 + EMA 跟进）
        assertTrue(
            "突强帧必须快速回填（不回填则保持 600）: ${p.currentPlaybackFloorRms()}",
            p.currentPlaybackFloorRms() > 600f
        )
    }

    @Test
    fun `停止播放后 - 门槛立即回落常规值不再抬升`() {
        val p = ListenGatePolicy()
        p.onListeningStart(0L, echoRisk = true)
        var t = 0L
        repeat(30) { feed(p, t, MUSIC_STEADY, playback = true); t += FRAME_MS } // 播放稳态不开门
        assertFalse(p.isOpen)
        // 播放停止（E8 场景）：playbackActive=false → 门槛回落 400 → 600 正常开门
        var flushed = emptyList<ShortArray>()
        repeat(5) {
            flushed = feed(p, t, MUSIC_STEADY, playback = false)
            t += FRAME_MS
        }
        assertTrue("停止播放后 600>400 应正常开门（门槛回落及时性）", p.isOpen)
        assertEquals(30, flushed.size)
    }

    // ==================== ⑤ 播放期 VAD 佐证禁用 ====================

    @Test
    fun `播放期vad持续2秒 - 不武装不观察放行`() {
        val p = ListenGatePolicy(adaptive = true)
        p.onListeningStart(0L, echoRisk = true)
        var t = 0L
        var uploaded = 0
        // holdoff(600ms) 后 vadActive 持续 100 帧（2s）：播放门控期佐证通道禁用
        repeat(30) { feed(p, t, NOISE_RMS, playback = true); t += FRAME_MS } // holdoff
        repeat(100) {
            uploaded += feed(p, t, NOISE_RMS, vad = true, playback = true).size
            t += FRAME_MS
        }
        assertEquals("播放期 VAD 佐证应全程禁用（0 上传）", 0, uploaded)
        assertFalse("播放期不得武装观察放行", p.isObserveFallbackArmed())
        assertFalse(p.isOpen)
    }

    @Test
    fun `非播放期同输入对照 - vad持续1秒正常武装并观察放行`() {
        // ⑤ 的对照组：同样输入去掉 playback → VAD 佐证路径正常（v2.3.13 行为不回退）
        val p = ListenGatePolicy(adaptive = true)
        p.onListeningStart(0L, echoRisk = true)
        var t = 0L
        repeat(30) { feed(p, t, NOISE_RMS); t += FRAME_MS } // holdoff
        var uploaded = 0
        var armedFrame = -1
        repeat(60) {
            val out = feed(p, t, NOISE_RMS, vad = true)
            if (out.isNotEmpty() && armedFrame < 0) armedFrame = it
            uploaded += out.size
            t += FRAME_MS
        }
        // 佐证累计自出 holdoff（600ms）后起算：第 50 个 vad 帧（下标 49，t=1580）
        // streak 恰满 1000ms → 当帧武装 + 当帧观察放行（与既有基线 ListenGatePolicyTest
        // 「VAD佐证武装条件」的 50 帧口径一致；收尾修正：原断言 50/30 为计数笔误）
        assertTrue("非播放期 vad 连续 1s 应武装", p.isObserveFallbackArmed())
        assertEquals("武装+放行帧应为第 49 帧（0 基 = 第 50 个 vad 帧）", 49, armedFrame)
        // 观察放行回放 30 帧预滚 + 其后 10 帧开门期直通帧（hangover 800ms 内）
        assertEquals("观察放行回放 30 帧预滚 + 开门期 10 帧直通", 40, uploaded)
        assertTrue(p.isOpen)
    }

    // ==================== ⑦ keepalive 维持（防 1005 回归） ====================

    @Test
    fun `播放门控期长时间关门 - 每5秒仍放行1帧keepalive`() {
        val p = ListenGatePolicy()
        p.onListeningStart(0L, echoRisk = true)
        var t = 0L
        var keepalives = 0
        repeat(600) { // 12s 稳态音乐（全程关门）
            val n = feed(p, t, MUSIC_STEADY, playback = true).size
            if (n > 0) keepalives++
            t += FRAME_MS
        }
        assertFalse(p.isOpen)
        assertEquals("12s 播放门控期应恰好放行 2 帧 keepalive（t=5s、t=10s）", 2, keepalives)
    }

    // ==================== 播放期底噪 nf 不更新（§4.1-4） ====================

    @Test
    fun `播放期底噪nf不更新 - 防止回声抬坏自适应门槛`() {
        val p = ListenGatePolicy(adaptive = true)
        p.onListeningStart(0L, echoRisk = true)
        var t = 0L
        // 播放期喂安静帧（250 < 抬升门槛）：warmup 不应执行（nf 不受回声污染）
        repeat(80) { feed(p, t, 250f, playback = true); t += FRAME_MS }
        assertEquals("播放期 nf 不应初始化（-1=未初始化）", -1f, p.currentNoiseFloorRms(), 0.001f)

        // 对照：同样输入无播放 → warmup 25 帧后 nf 初始化为中位数 250
        val q = ListenGatePolicy(adaptive = true)
        q.onListeningStart(0L, echoRisk = true)
        var t2 = 0L
        repeat(80) { feed(q, t2, 250f); t2 += FRAME_MS }
        assertEquals("非播放期 warmup 应初始化 nf≈250", 250f, q.currentNoiseFloorRms(), 0.001f)
    }

    // ==================== L3 会话期稳态音乐正常开门（旁路口径） ====================

    @Test
    fun `L3会话期稳态音乐600 - 常规门槛下正常开门（自声照常上传）`() {
        val p = ListenGatePolicy()
        p.onListeningStart(0L, echoRisk = true)
        var t = 0L
        repeat(30) { feed(p, t, MUSIC_STEADY, playback = true, selfListen = true); t += FRAME_MS }
        // L3 旁路：门槛回落 400 → 600 稳态音乐 5 帧即开门（手机自声照常上传识别）
        repeat(5) { feed(p, t, MUSIC_STEADY, playback = true, selfListen = true); t += FRAME_MS }
        assertTrue("L3 会话期自声应开门上传（这是会话的语义）", p.isOpen)
        assertEquals("L3 期回声底不建立（旁路）", -1f, p.currentPlaybackFloorRms(), 0.001f)
    }
}
