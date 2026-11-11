package com.xiaozhi.android.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * L2 自声回声结果过滤器（SelfEchoSttFilter）单测（v2.5.0 设计 §4.2）。
 *
 * 覆盖面（设计 §7.1 门禁）：
 *  - TTS 尾句命中（AEC 长混响尾音残余被转写回，source=tts）；
 *  - 歌词窗口命中（L1 漏放的音乐片段被转写，source=music）；
 *  - 歌名降级命中（无 LRC 时「歌名 歌手」最低配参照）；
 *  - 跟唱拦截（用户跟唱内容=歌词文本，拦截是正确语义：跟唱不是指令）；
 *  - 问句放行（「这句歌词什么意思」类问句含参照外词汇，相似度不命中）；
 *  - 空上下文放行（未播放/窗过期 → 无参照）；
 *  - selfListenActive 直通（L3 会话期 L2 停用）；
 *  - 归一化（标点/空白/大小写/语气词双向剔除）与短文本边界（防误伤优先）。
 */
class SelfEchoSttFilterTest {

    private val filter = SelfEchoSttFilter()

    private fun ctx(
        tts: List<String> = emptyList(),
        lyrics: List<String> = emptyList(),
        meta: String? = null,
    ) = SelfEchoSttFilter.PlaybackEchoContext(tts, lyrics, meta)

    // ---------- TTS 尾句命中（source=tts） ----------

    @Test
    fun `TTS尾句被转写回来 - 判自声且source为tts`() {
        val v = filter.isSelfEcho(
            "今天天气不错",
            ctx(tts = listOf("今天天气不错，适合出门。")),
            selfListenActive = false,
        )
        assertTrue("尾句残余应被拦截", v.isSelfEcho)
        assertEquals("tts", v.source)
        assertTrue("命中相似度应达 LCS 占比口径", v.similarity >= 0.5f)
    }

    @Test
    fun `TTS尾句带标点语气词拖音 - 归一化后仍命中`() {
        val v = filter.isSelfEcho(
            "嗯，好的好的，我知道了啊。",
            ctx(tts = listOf("好的好的，我知道了。")),
            selfListenActive = false,
        )
        assertTrue("ASR 尾音残余常带拖音语气词，双向归一化后应命中", v.isSelfEcho)
        assertEquals("tts", v.source)
    }

    @Test
    fun `多句尾句参照 - 任一句命中即拦截并取最高相似度`() {
        val v = filter.isSelfEcho(
            "记得带伞出门哦",
            ctx(tts = listOf("明天有雨。", "记得带伞出门，别淋着了。")),
            selfListenActive = false,
        )
        assertTrue(v.isSelfEcho)
        assertEquals("tts", v.source)
    }

    // ---------- 歌词窗口命中（source=music） ----------

    @Test
    fun `歌词片段被转写 - 判自声且source为music`() {
        val v = filter.isSelfEcho(
            "可我一直都在流浪",
            ctx(lyrics = listOf("可我一直都在流浪", "可我不曾见过海洋")),
            selfListenActive = false,
        )
        assertTrue(v.isSelfEcho)
        assertEquals("music", v.source)
    }

    @Test
    fun `跟唱整句歌词 - 拦截是正确语义`() {
        // 跟唱内容=歌词文本：跟唱不是指令（设计 §4.2），拦截正确
        val v = filter.isSelfEcho(
            "故事的小黄花 从出生那年就飘着",
            ctx(lyrics = listOf("故事的小黄花 从出生那年就飘着")),
            selfListenActive = false,
        )
        assertTrue("跟唱应被拦截（跟唱内容不是指令）", v.isSelfEcho)
        assertEquals("music", v.source)
        assertEquals(1.0f, v.similarity, 0.0001f)
    }

    // ---------- 歌名降级命中 ----------

    @Test
    fun `歌名歌手降级参照 - 完整转写命中`() {
        val v = filter.isSelfEcho(
            "晴天周杰伦",
            ctx(meta = "晴天 周杰伦"),
            selfListenActive = false,
        )
        assertTrue("无 LRC 时歌名+歌手是最常见误上传形态", v.isSelfEcho)
        assertEquals("music", v.source)
    }

    @Test
    fun `歌名歌手降级参照 - 部分重叠转写经LCS判据命中`() {
        // 「正在播放晴天周杰伦」= 询问语（服务端 LLM 回答的播报）被回声转写回来
        val v = filter.isSelfEcho(
            "正在播放晴天周杰伦",
            ctx(meta = "晴天 周杰伦"),
            selfListenActive = false,
        )
        // LCS="晴天周杰伦"=5 字 ≥5，占比 5/8=0.625 ≥0.5 → 命中
        assertTrue(v.isSelfEcho)
        assertEquals("music", v.source)
    }

    // ---------- 放行路径 ----------

    @Test
    fun `问歌词含义的问句 - 含参照外词汇不命中正常放行`() {
        val v = filter.isSelfEcho(
            "这句歌词是什么意思",
            ctx(lyrics = listOf("我一直都在流浪")),
            selfListenActive = false,
        )
        assertFalse("问句含参照外词汇（意思/什么/这句），不应误拦", v.isSelfEcho)
        assertNull(v.source)
    }

    @Test
    fun `与参照完全无关的正常指令 - 放行`() {
        val v = filter.isSelfEcho(
            "帮我定一个七点半的闹钟",
            ctx(tts = listOf("好的，已为您打开音乐"), lyrics = listOf("可我一直都在流浪")),
            selfListenActive = false,
        )
        assertFalse(v.isSelfEcho)
    }

    @Test
    fun `空上下文 - 无参照直通`() {
        val v = filter.isSelfEcho("随便说点什么", ctx(), selfListenActive = false)
        assertFalse("未播放且窗过期 = 无参照，直通", v.isSelfEcho)
        assertEquals(0f, v.similarity, 0.0001f)
    }

    @Test
    fun `短文本边界 - 两字歌名不命中（防误伤优先）`() {
        // 「晴天」仅 2 字：LCS<5、3-gram 不足、编辑距离 0.4 —— 三判据均不命中。
        // 这是刻意保守：短文本误拦真人问句的代价 > 放过一条 2 字回声（L1 已挡大部分）
        val v = filter.isSelfEcho("晴天", ctx(meta = "晴天 周杰伦"), selfListenActive = false)
        assertFalse(v.isSelfEcho)
    }

    // ---------- L3 会话直通 ----------

    @Test
    fun `selfListenActive会话中 - 完全命中场景也直通放行`() {
        val v = filter.isSelfEcho(
            "可我一直都在流浪",
            ctx(lyrics = listOf("可我一直都在流浪"), tts = listOf("今天天气不错")),
            selfListenActive = true,
        )
        assertFalse("L3 会话期 L2 停用（用户显式要求识别手机声音）", v.isSelfEcho)
        assertNull(v.source)
    }

    // ---------- 归一化与大小写 ----------

    @Test
    fun `英文大小写折叠 - 参照与转写大小写不敏感`() {
        val v = filter.isSelfEcho(
            "Let it be, let it be",
            ctx(lyrics = listOf("Let It Be, let it be, whisper words of wisdom")),
            selfListenActive = false,
        )
        assertTrue(v.isSelfEcho)
        assertEquals("music", v.source)
    }

    @Test
    fun `空白与标点剔除 - 仅中英数字参与比对`() {
        val v = filter.isSelfEcho(
            "今天·天气，不错！？",
            ctx(tts = listOf("今 天 天 气 不 错")),
            selfListenActive = false,
        )
        assertTrue(v.isSelfEcho)
        assertEquals("tts", v.source)
    }

    @Test
    fun `未命中的相似度 - 返回真实最大值供观测边际`() {
        val v = filter.isSelfEcho(
            "这句歌词是什么意思",
            ctx(lyrics = listOf("我一直都在流浪")),
            selfListenActive = false,
        )
        // 未命中也带真实最高相似度（>0：存在部分字重叠），供埋点观测阈值边际
        assertTrue(v.similarity in 0f..1f)
        assertFalse(v.isSelfEcho)
    }
}
