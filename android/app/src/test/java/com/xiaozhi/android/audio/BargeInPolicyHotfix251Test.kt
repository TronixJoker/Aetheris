package com.xiaozhi.android.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hotfix v2.5.1 RCA-2 单测（SRE v4 §7.2-1/§7.2-2/§7.2-3，回归防护 #7）。
 *
 * 覆盖三块（门槛数值口径：AEC 态静态 2000=1000×2.0，自适应 1.3×回声均值，
 * 降级态 1500=1000×1.5，清唱整体 ×1.5；时长 360ms=18 帧@20ms；基线默认 300，
 * 相对阈 3.5×300=1050；播放期基线不更新）：
 *  ① AEC 态门槛自适应：回声实测 ≥40 帧（0.8s）后门槛=max(2000, 1.3×均值)——
 *     2200 级回声残余不再凑满 360ms 打断（旧恒定 2000 必打断=RCA-2 缺口）；
 *     真人叠加（3000 级持续）仍可打断（约束③：召回真人）；
 *  ② AEC 态三条件熔断（Rev 2 口径两态统一）：两次「无叠加抬升」打断且间隔
 *     ≤12s → TRIP，门槛=max(2000, 1.3×rAvg) 对 AEC 态生效（4200 挡下）；
 *     真人打断（rAvg ≥ 1.5×qFlat 有抬升）不计数、不熔断；
 *  ③ 清唱（sing_song）守卫：门槛整体 ×1.5（AEC 3000/降级 2250）——
 *     2050/1600 级回声在清唱期不再误打断（旧门槛必打断），真人 3200/2400 仍可打断；
 *  ④ playbackActive 聚合先验（§7.2-1 接线）：音乐-only 播放期同样带回声余量
 *     （1200 打不断）——MainViewModel 接线点见变更说明（勿因默认参数漏接）。
 *
 * 时间口径：onTtsStart(0) → 豁免窗至 1000ms；帧从 t=1000 起喂。
 */
class BargeInPolicyHotfix251Test {

    companion object {
        const val FRAME_MS = 20L
        const val GRACE_MS = 1000L
    }

    private fun feed(
        p: BargeInPolicy,
        t: Long,
        rms: Float,
        playback: Boolean,
        micDegraded: Boolean = false,
        singSong: Boolean = false,
    ): Boolean = p.process(t, rms, playback, micDegraded, singSong)

    // ==================== ① AEC 态门槛自适应（§7.2-2） ====================

    @Test
    fun `AEC自适应 - 2200级回声残余在实测均值1600时不再打断（旧恒定2000必打断）`() {
        val p = BargeInPolicy()
        p.onTtsStart(0L)
        var t = GRACE_MS
        // 50 帧（1s）稳态回声 1600 → 环形窗 ≥40 帧 → 自适应门槛 = max(2000, 1.3×1600)=2080
        repeat(50) { assertFalse("回声期不应打断", feed(p, t, 1600f, playback = true)); t += FRAME_MS }
        // 2200 级回声残余：首帧 ≥2080 可起步，但自适应门槛随均值上追
        // （1.3×(80000+2200k)/(50+k)，k≤9 后超出）→ 凑不满 18 帧（360ms），永不打断
        repeat(20) { assertFalse("2200 残余回声不得凑满时长（自适应门槛生效）", feed(p, t, 2200f, playback = true)); t += FRAME_MS }
    }

    @Test
    fun `AEC自适应 - 真人3000级持续叠加仍可打断（召回真人约束）`() {
        val p = BargeInPolicy()
        p.onTtsStart(0L)
        var t = GRACE_MS
        repeat(50) { feed(p, t, 1600f, playback = true); t += FRAME_MS }
        // 真人插话 3000 级持续：门槛上追后仍有 54 帧余量 ≥18 帧 → 触发
        var triggered = false
        repeat(25) {
            if (feed(p, t, 3000f, playback = true)) triggered = true
            t += FRAME_MS
        }
        assertTrue("3000 级真人叠加必须打断（自适应不得压死召回）", triggered)
    }

    // ==================== ② AEC 态三条件熔断（Rev 2 两态统一，§7.2-2） ====================

    @Test
    fun `AEC熔断 - 两次无抬升打断且间隔小于12s 触发TRIP 门槛抬至1点3倍rAvg`() {
        val p = BargeInPolicy()
        // ===== 第 1 次：稳态回声 1600 + 回声残余 2400（2400<1.5×qFlat≈1812 → 无抬升）=====
        // 数值注记：稳态回声必须 < 2000（AEC 态静态门槛）——≥2000 的「稳态」自身
        // 第 18 帧即触发打断，后续残余段全落冷却窗（旧稿 2300/3400 即败于此）
        p.onTtsStart(0L)
        var t = GRACE_MS
        repeat(50) { feed(p, t, 1600f, playback = true); t += FRAME_MS }
        var firstTrigger = false
        repeat(25) {
            if (feed(p, t, 2400f, playback = true)) firstTrigger = true
            t += FRAME_MS
        }
        assertTrue("第 1 次回声打断应触发（熔断计数 1/2）", firstTrigger)
        assertNull("仅 1 次不熔断", p.consumeGuardTrip())
        val firstTriggerMs = t - FRAME_MS

        // ===== 第 2 次：新播放期（onTtsStart 清环形窗，strike 会话级保留）=====
        p.onTtsStart(firstTriggerMs + 2000L + 500L)
        t = firstTriggerMs + 2000L + 500L + GRACE_MS
        repeat(50) { feed(p, t, 1600f, playback = true); t += FRAME_MS }
        var secondTrigger = false
        repeat(25) {
            if (feed(p, t, 2400f, playback = true)) secondTrigger = true
            t += FRAME_MS
        }
        assertTrue("第 2 次回声打断应触发", secondTrigger)
        val trip = p.consumeGuardTrip()
        assertNotNull("两次无抬升打断（≤12s 循环节奏）必须 TRIP", trip)
        assertEquals("rAvg=触发窗均值（全部 2400）", 2400f, trip!!.rAvg, 0.001f)
        assertEquals("TRIP 门槛 = max(2000, 1.3×2400) = 3120", 3120f, trip.newThreshold, 0.001f)

        // ===== TRIP 后 AEC 态门槛生效：2800 < 3120 被挡（RCA-2 存量缺口修复点）=====
        p.onTtsStart(t + 2000L)
        t += 2000L + GRACE_MS
        repeat(50) { feed(p, t, 1600f, playback = true); t += FRAME_MS }
        repeat(20) { assertFalse("TRIP 后 2800 低于 3120 门槛不得打断", feed(p, t, 2800f, playback = true)); t += FRAME_MS }
    }

    @Test
    fun `AEC熔断 - 真人打断有叠加抬升 不计数不熔断`() {
        val p = BargeInPolicy()
        // 回声底 1600（qFlat），真人 3000：rAvg=3000 ≥ 1.5×1600=2400 → 有抬升
        p.onTtsStart(0L)
        var t = GRACE_MS
        repeat(50) { feed(p, t, 1600f, playback = true); t += FRAME_MS }
        var triggered = false
        repeat(25) {
            if (feed(p, t, 3000f, playback = true)) triggered = true
            t += FRAME_MS
        }
        assertTrue("真人打断应触发", triggered)
        assertNull("有抬升（疑似真人）→ 不熔断", p.consumeGuardTrip())
        // 同节奏再来一次真人打断（换新播放期）→ 仍无 TRIP（strike 未累计）
        p.onTtsStart(t + 2000L)
        t += 2000L + GRACE_MS
        repeat(50) { feed(p, t, 1600f, playback = true); t += FRAME_MS }
        var secondTrigger = false
        repeat(25) {
            if (feed(p, t, 3000f, playback = true)) secondTrigger = true
            t += FRAME_MS
        }
        assertTrue("第二次真人打断仍应触发", secondTrigger)
        assertNull("真人打断永不熔断（strike 不计数）", p.consumeGuardTrip())
    }

    // ==================== ③ 清唱（sing_song）守卫门槛 ×1.5（§7.2-3） ====================

    @Test
    fun `清唱降级态 - 1600级回声不再打断（2250=1500乘15生效）而2400真人可打断`() {
        val p = BargeInPolicy()
        p.onTtsStart(0L)
        var t = GRACE_MS
        // 20 帧（0.4s）清唱回声 1600：降级态门槛 1500×1.5=2250 → 不打断
        // （旧无清唱守卫：1600 ≥ 1500 → 第 18 帧必打断=RCA-2 清唱误打断缺口）
        repeat(20) { assertFalse("清唱期 1600 回声不得打断", feed(p, t, 1600f, playback = true, micDegraded = true, singSong = true)); t += FRAME_MS }
        // 真人 2400 ≥ 2250 → 18 帧后打断（约束③）
        var triggered = false
        repeat(20) {
            if (feed(p, t, 2400f, playback = true, micDegraded = true, singSong = true)) triggered = true
            t += FRAME_MS
        }
        assertTrue("清唱期 2400 真人叠加仍可打断", triggered)
    }

    @Test
    fun `清唱AEC态 - 2050级回声不再打断（3000=2000乘15生效）而3200真人可打断`() {
        val p = BargeInPolicy()
        p.onTtsStart(0L)
        var t = GRACE_MS
        // 控制组锚点：同帧数不开 singSong → 2050 ≥ 2000 → 第 18 帧必打断
        // （在独立实例上证明门槛差真实存在）
        run {
            val ctrl = BargeInPolicy()
            ctrl.onTtsStart(0L)
            var ct = GRACE_MS
            var ctrlTriggered = false
            repeat(20) {
                if (feed(ctrl, ct, 2050f, playback = true)) ctrlTriggered = true
                ct += FRAME_MS
            }
            assertTrue("控制组（无清唱守卫）2050 回声应打断（证明守卫价值）", ctrlTriggered)
        }
        // 20 帧（<40 帧自适应样本阀）清唱回声 2050：门槛 2000×1.5=3000 → 不打断
        repeat(20) { assertFalse("清唱期 2050 回声不得打断", feed(p, t, 2050f, playback = true, singSong = true)); t += FRAME_MS }
        // 真人 3200 ≥ 3000（环形窗 20+18=38 帧 <40 → 自适应不介入，门槛恒 3000）
        var triggered = false
        repeat(20) {
            if (feed(p, t, 3200f, playback = true, singSong = true)) triggered = true
            t += FRAME_MS
        }
        assertTrue("清唱期 3200 真人叠加仍可打断", triggered)
    }

    // ==================== ④ playbackActive 聚合先验（§7.2-1 接线语义） ====================

    @Test
    fun `聚合先验 - 音乐only播放期1200级不再打断（门槛2000）非播放期可打断`() {
        val p = BargeInPolicy()
        p.onTtsStart(0L)
        var t = GRACE_MS
        // 音乐-only 播放期（接线后 isPhoneAudioActive=true）：门槛 2000 → 1200 不打断
        // （旧接线只喂 ttsPlaybackActive=false → 门槛 1000 → 1200 必打断=RCA-2 割裂）
        repeat(25) { assertFalse("音乐播放期 1200 级回声/噪声不得打断", feed(p, t, 1200f, playback = true)); t += FRAME_MS }
        // 非播放期（音乐停了）：门槛回 1000 → 1200 真人可打断
        var triggered = false
        repeat(20) {
            if (feed(p, t, 1200f, playback = false)) triggered = true
            t += FRAME_MS
        }
        assertTrue("非播放期 1200 真人语音可打断", triggered)
    }
}
