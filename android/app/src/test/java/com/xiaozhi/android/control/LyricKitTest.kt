package com.xiaozhi.android.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LyricKit 单元测试（JVM 纯逻辑，无 Android 依赖；方案 §6.2-7 / §7-7）。
 * 覆盖：时间戳剥离、元数据/翻译/纯音乐行过滤、逐字级标签、多时间标签展开、
 * 12 句上限、90s 时长截断、空输入、演唱指令组装、网易云歌词 JSON 提取。
 * 评审 Rev1 增补（🟡-2/🟡-5）：曲头署名/制作人行过滤、「歌名-歌手」形制前奏窗
 * 过滤不误伤正文、冒号分秒变体等价换算、第 12 句恰落 90s 边界组合、
 * 多标签展开行与后续同刻不同文本行共存口径。
 */
class LyricKitTest {

    // ==================== LRC 解析与清洗 ====================

    @Test
    fun `解析剥离行级时间戳并换算毫秒`() {
        val lrc = """
            [00:12.50]故事的小黄花
            [00:16.20]从出生那年就飘着
            [00:20.000]童年的荡秋千
            [01:05]随记忆一直晃到现在
        """.trimIndent()
        val lines = LyricKit.parse(lrc)
        assertEquals(4, lines.size)
        assertEquals("故事的小黄花", lines[0].text)
        assertEquals(12_500L, lines[0].timeMs)
        assertEquals(16_200L, lines[1].timeMs)
        assertEquals(20_000L, lines[2].timeMs)
        // 无毫秒位 [01:05] = 65000ms；毫秒位右补零口径：.5/.50/.500 均 = 500ms
        assertEquals(65_000L, lines[3].timeMs)
        assertTrue(lines.all { it.text.isNotEmpty() && ']' !in it.text && '[' !in it.text })
    }

    @Test
    fun `毫秒位1到3位等价换算`() {
        // .5 / .50 / .500 三种写法都应换算为 500ms（网易云 kv=1 常见变体）
        assertEquals(LyricKit.parse("[00:01.5]A")[0].timeMs, 1_500L)
        assertEquals(LyricKit.parse("[00:01.50]A")[0].timeMs, 1_500L)
        assertEquals(LyricKit.parse("[00:01.500]A")[0].timeMs, 1_500L)
    }

    @Test
    fun `冒号分秒变体与点分变体等价换算`() {
        // 评审🟡-5：[mm:ss:xx] 冒号变体（部分源使用）与 [mm:ss.xx] 点分变体换算必须一致
        assertEquals(LyricKit.parse("[00:12:50]变体句")[0].timeMs, 12_500L)
        assertEquals(LyricKit.parse("[00:12.50]变体句")[0].timeMs, 12_500L)
        // 毫秒位 1 位：[01:05:5] = 65s + 500ms
        assertEquals(LyricKit.parse("[01:05:5]变体句")[0].timeMs, 65_500L)
    }

    @Test
    fun `元数据与空行被过滤`() {
        val lrc = """
            [ti:晴天]
            [ar:周杰伦]
            [al:叶惠美]
            [by:xiaozhi]
            [offset:0]

            [00:01.00]刮风这天我试过握着你手
        """.trimIndent()
        val lines = LyricKit.parse(lrc)
        assertEquals(1, lines.size)
        assertEquals("刮风这天我试过握着你手", lines[0].text)
    }

    @Test
    fun `纯时间标签行被过滤`() {
        val lines = LyricKit.parse("[00:01.00]\n[00:02.00]   \n[00:03.00]正文")
        assertEquals(1, lines.size)
        assertEquals("正文", lines[0].text)
    }

    @Test
    fun `纯音乐标记行被过滤`() {
        val lines = LyricKit.parse("[00:00.000]纯音乐，请欣赏\n[00:05.00]请欣赏\n[00:10.00]正文歌词")
        assertEquals(1, lines.size)
        assertEquals("正文歌词", lines[0].text)
    }

    @Test
    fun `翻译行同时间戳去重保留首个`() {
        // 双语 LRC 约定：原文在前、翻译在后共用同一时间戳 → 保留原文
        val lrc = """
            [00:10.00]so this is love
            [00:10.00]这就是爱
            [00:15.00]in the air
        """.trimIndent()
        val lines = LyricKit.parse(lrc)
        assertEquals(2, lines.size)
        assertEquals("so this is love", lines[0].text)
        assertEquals("in the air", lines[1].text)
    }

    @Test
    fun `逐字级增强标签被剥离`() {
        val lines = LyricKit.parse("[00:01.00]<00:01.2>故事<00:02.5>的<00:03.0>小黄花")
        assertEquals(1, lines.size)
        assertEquals("故事的小黄花", lines[0].text)
    }

    @Test
    fun `多时间标签行按LRC语义展开`() {
        val lines = LyricKit.parse("[00:10.00][01:00.00]重复句")
        assertEquals(2, lines.size)
        assertEquals(10_000L, lines[0].timeMs)
        assertEquals(60_000L, lines[1].timeMs)
        assertEquals("重复句", lines[1].text)
    }

    @Test
    fun `多标签展开行保留且后续同刻不同文本行仍被过滤`() {
        // 评审🟡-5 决策点 1 边界：多标签展开占位时间戳后，后续「同刻不同文本」行
        // 依然按翻译行规则丢弃——展开是「预占位」不是「让位」，口径唯一不漂移
        val lrc = """
            [00:10.00][01:00.00]重复句
            [00:10.00]这句是翻译行
        """.trimIndent()
        val lines = LyricKit.parse(lrc)
        assertEquals(2, lines.size)
        assertEquals("重复句", lines[0].text)
        assertEquals(10_000L, lines[0].timeMs)
        assertEquals("重复句", lines[1].text)
        assertEquals(60_000L, lines[1].timeMs)
    }

    // ==================== 曲头行过滤（评审🟡-2） ====================

    @Test
    fun `曲头署名与制作人行被过滤`() {
        // 网易云 LRC 曲头常见署名行：半/全角冒号、行首制作类标记词，均不应被唱出
        val lrc = """
            [00:00.50]晴天 - 周杰伦
            [00:01.00]作词 : 方文山
            [00:02.00]作曲：周杰伦
            [00:03.00]编曲 : 钟兴民
            [00:04.00]制作人：周杰伦
            [00:10.00]故事的小黄花
            [00:15.00]从出生那年就飘着
        """.trimIndent()
        val lines = LyricKit.parse(lrc)
        assertEquals(2, lines.size)
        assertEquals("故事的小黄花", lines[0].text)
        assertEquals("从出生那年就飘着", lines[1].text)
    }

    @Test
    fun `曲头歌名歌手形制仅前奏窗内过滤不误伤正文`() {
        // 形制行《歌名》- 歌手 / 歌名 - 歌手 仅在 timeMs < 5s 判废；
        // 前奏窗外含破折号的正文歌词必须保留（形制过滤的时间窗约束）
        val lrc = """
            [00:00.00]《晴天》- 周杰伦
            [00:30.00]童年的荡秋千 - 随记忆一直晃到现在
        """.trimIndent()
        val lines = LyricKit.parse(lrc)
        assertEquals(1, lines.size)
        assertEquals("童年的荡秋千 - 随记忆一直晃到现在", lines[0].text)
        assertEquals(30_000L, lines[0].timeMs)
    }

    @Test
    fun `乱序LRC按时间升序输出`() {
        val lines = LyricKit.parse("[00:30.00]后\n[00:05.00]先")
        assertEquals(5_000L, lines[0].timeMs)
        assertEquals(30_000L, lines[1].timeMs)
    }

    @Test
    fun `空输入返回空集合`() {
        assertTrue(LyricKit.parse("").isEmpty())
        assertTrue(LyricKit.parse("   \n  \n").isEmpty())
        assertTrue(LyricKit.parse("[ti:仅元数据]").isEmpty())
        assertTrue(LyricKit.selectSegment(emptyList()).isEmpty())
    }

    // ==================== 选段：12 句上限 / 90s 时长截断 ====================

    private fun makeLines(count: Int, stepMs: Long = 10_000L): List<LyricKit.LyricLine> =
        (0 until count).map { LyricKit.LyricLine(timeMs = it * stepMs, text = "第${it + 1}句") }

    @Test
    fun `超过12句只取前12句`() {
        // 步长 5s：第 12 句累计仅 55s（<90s），确保 12 句句数上限独立触界，
        // 不与 90s 时长上限混叠（时长上限由下方 10s 步长用例独立覆盖）
        val segment = LyricKit.selectSegment(makeLines(20, stepMs = 5_000L))
        assertEquals(LyricKit.MAX_LINES, segment.size)
        assertEquals("第1句", segment.first().text)
        assertEquals("第12句", segment.last().text)
    }

    @Test
    fun `不足12句全量保留`() {
        val segment = LyricKit.selectSegment(makeLines(5))
        assertEquals(5, segment.size)
    }

    @Test
    fun `按时间戳累计时长超过90s截断`() {
        // 步长 10s：第 1 句 0s 起，第 10 句 90s（边界内），第 11 句 100s（越界截断）
        val segment = LyricKit.selectSegment(makeLines(20, stepMs = 10_000L))
        assertEquals(10, segment.size)
        assertEquals(90_000L, segment.last().timeMs)
    }

    @Test
    fun `第12句恰好落在90s边界仍被收录`() {
        // 评审🟡-5 组合边界：句数上限与时长上限同时逼近——
        // 第 12 句 timeMs 恰为 首句+90s（边界含闭区间），必须收录；
        // 后续句（95s/99s）双上限均越界，必须截断。
        // 防回归：若时长判定误写为 >=，本用例将收 11 句；若句数判定差一，将收 13 句
        val times = listOf(0L, 8_000L, 16_000L, 24_000L, 32_000L, 40_000L, 48_000L, 56_000L, 64_000L, 72_000L, 80_000L, 90_000L, 95_000L, 99_000L)
        val lines = times.mapIndexed { idx, t -> LyricKit.LyricLine(timeMs = t, text = "句${idx + 1}") }
        val segment = LyricKit.selectSegment(lines)
        assertEquals(LyricKit.MAX_LINES, segment.size)
        assertEquals(90_000L, segment.last().timeMs)
        assertEquals("句12", segment.last().text)
    }

    @Test
    fun `首句即越界仍保留至少一句`() {
        // 首句不存在"相对时长"概念，永远收录；第二句 120s 越界 → 截断
        val lines = listOf(
            LyricKit.LyricLine(timeMs = 0, text = "唯一一句")
        )
        assertEquals(1, LyricKit.selectSegment(lines).size)

        val lines2 = listOf(
            LyricKit.LyricLine(timeMs = 0, text = "首句"),
            LyricKit.LyricLine(timeMs = 120_000, text = "越界句")
        )
        val segment2 = LyricKit.selectSegment(lines2)
        assertEquals(1, segment2.size)
        assertEquals("首句", segment2[0].text)
    }

    // ==================== 演唱指令组装 ====================

    @Test
    fun `点名模式指令含歌名歌手约束与逐句歌词`() {
        val segment = listOf(
            LyricKit.LyricLine(timeMs = 0, text = "故事的小黄花"),
            LyricKit.LyricLine(timeMs = 5_000, text = "从出生那年就飘着")
        )
        val instruction = LyricKit.buildSingInstruction("晴天", "周杰伦", segment)
        // 系统提示要件：歌名、歌手、清唱约束、开场口播要求（R8 同名翻唱自纠）
        assertTrue(instruction.contains("《晴天》"))
        assertTrue(instruction.contains("（周杰伦）"))
        assertTrue(instruction.contains("放慢节奏、逐句演唱、句间自然停顿"))
        assertTrue(instruction.contains("不要播放原曲"))
        assertTrue(instruction.contains("交代歌名和歌手"))
        // 歌词逐行下发：非末句收"，"（气口）、末句收"。"（收句）
        assertTrue(instruction.contains("故事的小黄花，\n从出生那年就飘着。"))
    }

    @Test
    fun `指令保留原文自带标点不重复追加`() {
        val segment = listOf(
            LyricKit.LyricLine(timeMs = 0, text = "童年的荡秋千，"),
            LyricKit.LyricLine(timeMs = 5_000, text = "随记忆一直晃到现在！")
        )
        val instruction = LyricKit.buildSingInstruction("晴天", "", segment)
        // 歌手为空时不拼接歌手括号
        assertTrue(!instruction.contains("（（"))
        assertTrue(instruction.contains("童年的荡秋千，\n随记忆一直晃到现在！"))
    }

    @Test
    fun `空片段组装返回空串`() {
        assertEquals("", LyricKit.buildSingInstruction("晴天", "周杰伦", emptyList()))
    }

    @Test
    fun `即兴指令与兜底指令契约`() {
        // 未点名模式指令（§3.2-1）：经工具结果直接下发，须含创作+演唱约束
        assertTrue(LyricKit.IMPROVISE_INSTRUCTION.contains("即兴创作"))
        assertTrue(LyricKit.IMPROVISE_INSTRUCTION.contains("不要播放任何音乐"))
        // 歌词缺失兜底指令（§5.3）：含歌名、致歉引导、即兴演绎
        val fallback = LyricKit.buildImproviseFallbackInstruction("晴天")
        assertTrue(fallback.contains("《晴天》的歌词没有找到"))
        assertTrue(fallback.contains("即兴演绎"))
    }

    // ==================== 网易云歌词接口 JSON 提取 ====================

    @Test
    fun `正常响应提取lrc原文`() {
        val body = """{"nolyric":false,"lrc":{"version":17,"lyric":"[ti:晴天]\n[00:12.50]故事的小黄花"},"klyric":{}}"""
        assertEquals("[ti:晴天]\n[00:12.50]故事的小黄花", LyricKit.extractLrcFromNeteaseJson(body))
    }

    @Test
    fun `纯音乐nolyric返回null`() {
        assertNull(LyricKit.extractLrcFromNeteaseJson("""{"nolyric":true}"""))
    }

    @Test
    fun `缺失lrc字段或空lyric返回null`() {
        assertNull(LyricKit.extractLrcFromNeteaseJson("""{"sgc":false,"sfy":false}"""))
        assertNull(LyricKit.extractLrcFromNeteaseJson("""{"lrc":{"version":17,"lyric":""}}"""))
    }

    @Test
    fun `非法JSON返回null不抛异常`() {
        assertNull(LyricKit.extractLrcFromNeteaseJson("not a json"))
        assertNull(LyricKit.extractLrcFromNeteaseJson(""))
        assertNull(LyricKit.extractLrcFromNeteaseJson("""{"lrc":"非对象结构"}"""))
    }
}
