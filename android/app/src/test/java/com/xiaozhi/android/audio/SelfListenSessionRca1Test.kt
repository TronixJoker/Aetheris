package com.xiaozhi.android.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hotfix v2.5.1 RCA-1 场景护栏单测（SRE v4 §RCA-1/§7.1-a，回归防护 #7）。
 *
 * 固定 [SelfListenSession.composeSelfListenBypass] 的「应旁路」裁决矩阵——
 * 旧口径（composeSelfListenActive：会话||常开）把常开位放大为「等效永久会话」，
 * L1 播放门控/伪端点守卫/L2 三防线整体旁路（自问自答循环根因 RCA-1）。
 * 新裁决：限时会话照旧（短窗显式授权安全形态）；常开位仅「音乐发声期（无 TTS）」
 * 旁路；TTS/清唱播放期（含与音乐叠加）保留防线。
 *
 * 消费侧接线（MainViewModel.isSelfListenBypassed，四处消费点）在真机门禁
 * V1-2（常开 3 轮对话零自问自答）验证；本测试固定纯函数口径。
 */
class SelfListenSessionRca1Test {

    // ==================== 限时会话：短窗显式授权，旁路语义保持（§2.3 安全形态） ====================

    @Test
    fun `限时会话激活 - 无论TTS或音乐场景一律旁路（旧语义保持）`() {
        assertTrue(
            "限时会话+TTS 出声：显式授权优先（20s 短窗，安全形态不裁剪）",
            SelfListenSession.composeSelfListenBypass(
                sessionActive = true, settingEnabled = false,
                ttsPlaybackActive = true, musicPlaybackActive = false
            )
        )
        assertTrue(
            "限时会话+音乐发声期：照常旁路（问在放什么歌）",
            SelfListenSession.composeSelfListenBypass(
                sessionActive = true, settingEnabled = false,
                ttsPlaybackActive = false, musicPlaybackActive = true
            )
        )
        assertTrue(
            "限时会话+无播放：照常旁路（问答期空窗）",
            SelfListenSession.composeSelfListenBypass(
                sessionActive = true, settingEnabled = false,
                ttsPlaybackActive = false, musicPlaybackActive = false
            )
        )
    }

    // ==================== 常开位：场景护栏（RCA-1 核心修复） ====================

    @Test
    fun `常开加TTS播放期 - 不旁路（TTS回声无识别价值，保留L1与伪端点守卫）`() {
        assertFalse(
            "常开+TTS 播放期必须保留防线（旧语义整体旁路=RCA-1 根因）",
            SelfListenSession.composeSelfListenBypass(
                sessionActive = false, settingEnabled = true,
                ttsPlaybackActive = true, musicPlaybackActive = false
            )
        )
    }

    @Test
    fun `常开加TTS叠加音乐 - 不旁路（TTS 期一律不旁路，含与音乐叠加）`() {
        assertFalse(
            "TTS 与音乐叠加时以 TTS 为准（回声=TTS 自身输出，纯循环制造机）",
            SelfListenSession.composeSelfListenBypass(
                sessionActive = false, settingEnabled = true,
                ttsPlaybackActive = true, musicPlaybackActive = true
            )
        )
    }

    @Test
    fun `常开加音乐发声期无TTS - 旁路（问在放什么歌的诉求本体）`() {
        assertTrue(
            "常开+音乐发声期（应用内 PLAYING/LOADING 或外部 isMusicActive）旁路保持",
            SelfListenSession.composeSelfListenBypass(
                sessionActive = false, settingEnabled = true,
                ttsPlaybackActive = false, musicPlaybackActive = true
            )
        )
    }

    @Test
    fun `常开无播放期 - 不旁路（行为等价旧版且更安全：L2 尾句参照窗保留）`() {
        assertFalse(
            "无播放期不旁路——门控/守卫本就以 phoneAudioActive 为前置，不旁路仅更安全",
            SelfListenSession.composeSelfListenBypass(
                sessionActive = false, settingEnabled = true,
                ttsPlaybackActive = false, musicPlaybackActive = false
            )
        )
    }

    // ==================== 设置未开：永不旁路（回归红线） ====================

    @Test
    fun `设置未开 - 无论场景永不旁路`() {
        assertFalse(
            "设置未开+音乐播放：不旁路（v2.5.0 前行为）",
            SelfListenSession.composeSelfListenBypass(
                sessionActive = false, settingEnabled = false,
                ttsPlaybackActive = false, musicPlaybackActive = true
            )
        )
        assertFalse(
            "设置未开+TTS 播放：不旁路",
            SelfListenSession.composeSelfListenBypass(
                sessionActive = false, settingEnabled = false,
                ttsPlaybackActive = true, musicPlaybackActive = true
            )
        )
    }

    // ==================== 组合口径回归：旧口径函数语义不变（v2.5.0 基线留档） ====================

    @Test
    fun `旧组合口径 composeSelfListenActive 语义不变`() {
        assertTrue(SelfListenSession.composeSelfListenActive(true, false))
        assertTrue(SelfListenSession.composeSelfListenActive(false, true))
        assertFalse(SelfListenSession.composeSelfListenActive(false, false))
    }
}
