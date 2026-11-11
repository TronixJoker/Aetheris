package com.xiaozhi.android.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「用自己的声音唱歌」v2.4.0 回归验证补充用例（测试工程师缺席，运维-系统监控员顶班质量把关轮新增）。
 *
 * 定位：与 LyricKitTest（实现随行自测，27 例）互补的独立回归资产，两类口径：
 * 1. 合成样本：对管理员指定的回归口径（署名过滤/形制窗边界/句数时长上限/空输入/兜底指令）
 *    用独立数据样本二次钉死，防实现方"按用例写代码"式的偶合通过；
 * 2. 真实样本（标 D-1）：嵌入 2026-11-01 从网易云歌词接口抓取的真实曲头快照（回归取证留档）。
 *    其中 2 例按"署名行不应被唱出"的预期行为断言，在 D-1（真实世界署名标记词覆盖不全）
 *    修复前将失败——这是有意保留的缺陷实证用例，修复 CREDIT_LINE_REGEX 词表后应自动翻绿。
 *
 * 样本快照取自（与 App 同口径 GET，Referer=music.163.com）：
 * - id=2668397359 「晴天 (原唱 周杰伦)」：曲头 16 行制作署名（词：/曲：/合声：/合声编写：/录音助理：/录音工程：/混音工程：…）
 * - id=186016 「晴天」（周杰伦原版）：曲头 11 行（和声编写：/录音工程：/录音助理：…）
 */
class LyricKitRegressionTest {

    // ==================== 真实样本层（D-1 缺陷实证，修复前预期失败） ====================

    @Test
    fun `真实样本D1_晴天原唱版2668397359_曲头署名行应全部被过滤`() {
        val lrc = """
            [00:00.000] 作词 : Chieh-lun Chou
            [00:00.000] 作曲 : Chieh-lun Chou
            [00:00.000]晴天 - 周杰伦 (Jay Chou)
            [00:02.250]词：周杰伦
            [00:04.500]曲：周杰伦
            [00:06.750]编曲：周杰伦
            [00:09.000]制作人：周杰伦
            [00:11.250]合声：周杰伦
            [00:13.500]合声编写：周杰伦
            [00:15.750]吉他：蔡科俊Again
            [00:18.000]贝斯：陈任佑
            [00:20.250]鼓：陈柏州
            [00:22.510]录音助理：刘勇志
            [00:24.760]录音工程：杨瑞代（Alfa Studio）
            [00:27.010]混音工程：杨大纬（杨大纬录音工作室）
            [00:29.260]故事的小黄花
            [00:32.710]从出生那年就飘着
            [00:36.240]童年的荡秋千
            [00:39.750]随记忆一直晃到现在
            [00:42.910]Re So So Si Do Si La
            [00:45.930]So La Si Si Si Si La Si La So
            [00:49.870]吹着前奏望着天空
            [00:53.200]我想起花瓣试着掉落
            [00:56.720]为你翘课的那一天
            [00:58.830]花落的那一天
            [01:00.600]教室的那一间
        """.trimIndent()
        val segment = LyricKit.selectSegment(LyricKit.parse(lrc))
        val instruction = LyricKit.buildSingInstruction("晴天", "周杰伦", segment)
        // 当前词表已覆盖的标记：实现应过滤（合成样本已验证，此处真实样本复核）
        listOf("作词", "作曲", "编曲", "制作", "吉他", "贝斯", "晴天 - 周杰伦").forEach { covered ->
            assertFalse("已覆盖署名标记在真实样本中漏出：$covered", instruction.contains(covered))
        }
        // D-1：真实样本中存在、当前 CREDIT_LINE_REGEX 词表未覆盖的署名变体（预期断言失败=缺陷实证）
        listOf(
            "词：周杰伦", "曲：周杰伦", "合声：周杰伦", "合声编写：周杰伦",
            "录音助理：刘勇志", "录音工程：杨瑞代", "混音工程：杨大纬"
        ).forEach { leak ->
            assertFalse("D-1 真实署名变体被唱出：$leak", instruction.contains(leak))
        }
        assertTrue("真实正文应被保留", instruction.contains("故事的小黄花"))
    }

    @Test
    fun `真实样本D1_晴天原版186016_曲头署名行应全部被过滤`() {
        val lrc = """
            [00:00.000] 作词 : 周杰伦
            [00:01.000] 作曲 : 周杰伦
            [00:02.000] 编曲 : 周杰伦
            [00:03.000] 制作人 : 周杰伦
            [00:04.000] 和声编写 : 周杰伦
            [00:05.000] 吉他 : 蔡科俊Again
            [00:06.000] 贝斯 : 陈任佑
            [00:07.000] 鼓 : 陈柏州
            [00:08.000] 录音工程 : 杨瑞代
            [00:09.000] 混音 : 杨大纬（杨大纬录音工作室）
            [00:10.000] 录音助理 : 刘勇志
            [00:28.950]故事的小黄花
            [00:32.380]从出生那年就飘着
            [00:35.870]童年的荡秋千
            [00:39.370]随记忆一直晃到现在
            [00:42.440]Re So So Si Do Si La
        """.trimIndent()
        val segment = LyricKit.selectSegment(LyricKit.parse(lrc))
        val instruction = LyricKit.buildSingInstruction("晴天", "周杰伦", segment)
        listOf("作词", "作曲", "编曲", "制作", "吉他", "贝斯", "鼓", "混音").forEach { covered ->
            assertFalse("已覆盖署名标记在真实样本中漏出：$covered", instruction.contains(covered))
        }
        // D-1：原版曲头 3 个未覆盖变体（预期断言失败=缺陷实证）
        listOf("和声编写", "录音工程", "录音助理").forEach { leak ->
            assertFalse("D-1 真实署名变体被唱出：$leak", instruction.contains(leak))
        }
        assertTrue("真实正文应被保留", instruction.contains("故事的小黄花"))
    }

    // ==================== 合成样本层（当前实现应全部通过） ====================

    @Test
    fun `合成样本_晴天经典曲头_演唱指令不含署名要素`() {
        val lrc = """
            [ti:晴天]
            [ar:周杰伦]
            [al:叶惠美]
            [offset:0]
            [00:00.00]晴天 - 周杰伦
            [00:01.00]作词 : 方文山
            [00:02.00]作曲 : 周杰伦
            [00:03.00]编曲 : 钟兴民
            [00:04.00]制作人 : 周杰伦
            [00:12.50]故事的小黄花
            [00:16.20]从出生那年就飘着
            [00:20.000]童年的荡秋千
            [01:05]随记忆一直晃到现在
        """.trimIndent()
        val lines = LyricKit.parse(lrc)
        assertEquals(4, lines.size)
        assertEquals("故事的小黄花", lines[0].text)
        val instruction = LyricKit.buildSingInstruction("晴天", "周杰伦", LyricKit.selectSegment(lines))
        listOf("作词", "作曲", "编曲", "制作", "方文山", "钟兴民", "晴天 - 周杰伦").forEach {
            assertFalse("演唱指令不应含署名要素：$it", instruction.contains(it))
        }
        assertTrue("指令应含歌名与歌手署名位", instruction.contains("《晴天》（周杰伦）"))
        assertTrue("指令应含正文首句", instruction.contains("故事的小黄花"))
        assertTrue("指令应含禁播原曲约束", instruction.contains("不要播放原曲"))
    }

    @Test
    fun `合成样本_曲头署名行不占选段句数配额`() {
        // 6 行曲头（署名+形制）+ 12 句正文：选段必须恰 12 句正文，不被曲头挤占
        val head = """
            [00:00.00]晴天 - 周杰伦
            [00:01.00]作词 : 方文山
            [00:02.00]作曲 : 周杰伦
            [00:03.00]编曲 : 钟兴民
            [00:04.00]制作人 : 周杰伦
            [00:04.50]词曲：测试
        """.trimIndent()
        val body = (1..12).joinToString("\n") { "[00:${"%02d".format(10 + it)}.00]正文${"%02d".format(it)}" }
        val segment = LyricKit.selectSegment(LyricKit.parse("$head\n$body"))
        assertEquals(12, segment.size)
        assertEquals("正文01", segment.first().text)
        assertEquals("正文12", segment.last().text)
        assertFalse(segment.any { it.text.contains("作词") || it.text.contains("方文山") })
    }

    @Test
    fun `合成样本_署名冒号空格与全半角变体均过滤`() {
        val lrc = """
            [00:01.00]作词:方文山
            [00:02.00]词曲：某某
            [00:03.00]发行 ：某公司
            [00:10.00]正文行
        """.trimIndent()
        val lines = LyricKit.parse(lrc)
        assertEquals(1, lines.size)
        assertEquals("正文行", lines[0].text)
    }

    @Test
    fun `合成样本_多标签署名行整体丢弃`() {
        val lrc = "[00:01.00][00:50.00]作词：方文山\n[00:10.00]正文行"
        val lines = LyricKit.parse(lrc)
        assertEquals(1, lines.size)
        assertEquals("正文行", lines[0].text)
    }

    @Test
    fun `合成样本_行首锚定_中段署名形行过滤而含署名字样正文保留`() {
        val lrc = """
            [00:30.00]作词：这行以署名开头应被过滤
            [00:35.00]你说过 作词的人已经走了
        """.trimIndent()
        val lines = LyricKit.parse(lrc)
        assertEquals(1, lines.size)
        assertEquals("你说过 作词的人已经走了", lines[0].text)
    }

    @Test
    fun `合成样本_形制过滤前奏窗边界_4999ms判废而5000ms整点保留`() {
        val lrc = """
            [00:04.999]某歌 - 某歌手
            [00:05.000]另一首 - 另一歌手
        """.trimIndent()
        val lines = LyricKit.parse(lrc)
        assertEquals(1, lines.size)
        assertEquals("另一首 - 另一歌手", lines[0].text)
        assertEquals(5000L, lines[0].timeMs)
    }

    @Test
    fun `合成样本_选段常量契约_12句90秒`() {
        assertEquals(12, LyricKit.MAX_LINES)
        assertEquals(90_000L, LyricKit.MAX_DURATION_MS)
    }

    @Test
    fun `合成样本_句数上限独立触界_3秒步长30句`() {
        val lines = (0 until 30).map { LyricKit.LyricLine(it * 3000L, "句${it + 1}") }
        val segment = LyricKit.selectSegment(lines)
        assertEquals(12, segment.size)
        assertEquals("句12", segment.last().text)
        assertEquals(33_000L, segment.last().timeMs)
    }

    @Test
    fun `合成样本_时长上限独立触界_9秒步长20句`() {
        val lines = (0 until 20).map { LyricKit.LyricLine(it * 9000L, "句${it + 1}") }
        val segment = LyricKit.selectSegment(lines)
        assertEquals(11, segment.size)
        assertEquals("句11", segment.last().text)
        assertEquals(90_000L, segment.last().timeMs)
    }

    @Test
    fun `合成样本_空输入与全署名输入返回空集合`() {
        assertTrue(LyricKit.parse("").isEmpty())
        assertTrue(LyricKit.parse("[00:01.00]作词：方文山\n[00:02.00]作曲：周杰伦").isEmpty())
        assertTrue(LyricKit.selectSegment(LyricKit.parse("[00:00.00]晴天 - 周杰伦")).isEmpty())
    }

    @Test
    fun `合成样本_乱序时间戳稳定升序复核`() {
        val lrc = """
            [01:00.0]末句
            [00:30]中句
            [00:05.250]首句
        """.trimIndent()
        val lines = LyricKit.parse(lrc)
        assertEquals(listOf(5250L, 30_000L, 60_000L), lines.map { it.timeMs })
        assertEquals(listOf("首句", "中句", "末句"), lines.map { it.text })
    }

    @Test
    fun `合成样本_网易云JSON提取_空白lyric与非对象结构返回null`() {
        assertNull(LyricKit.extractLrcFromNeteaseJson("""{"lrc":{"lyric":"   \n  "}}"""))
        assertNull(LyricKit.extractLrcFromNeteaseJson("""{"lrc":42}"""))
        assertNull(LyricKit.extractLrcFromNeteaseJson("""[1,2,3]"""))
    }

    @Test
    fun `合成样本_兜底指令契约_稻香`() {
        val fallback = LyricKit.buildImproviseFallbackInstruction("稻香")
        assertTrue(fallback.startsWith("（系统提示："))
        assertTrue(fallback.contains("《稻香》"))
        assertTrue(fallback.contains("没找到歌词"))
        assertTrue(fallback.contains("即兴"))
        assertTrue(fallback.contains("不要播放任何音乐"))
        assertFalse(fallback.contains("播放原曲"))
    }
}
