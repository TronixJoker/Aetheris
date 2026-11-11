package com.xiaozhi.android.control

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 歌词工具箱（「用自己的声音唱歌」v2.4.0，设计方案 §3.2/§5.1/§6.2-5）。
 *
 * 纯 Kotlin、零 Android 依赖，可在 JVM 单测直接覆盖（口径见 LyricKitTest）。
 * 职责链条：LRC 解析 → 清洗 → 选段（≤12 句 / ≤90s）→ 演唱指令组装。
 *
 * 设计边界（硬约束）：
 * - 只负责"文本形态"，不触碰 TTS/打断/状态机（BargeInPolicy/echoGuard/DeviceState 零改动）；
 * - 输出恒为普通字符串，经既有 sendSystemText / MCP 工具结果通道下发，无新通道；
 * - 所有失败路径（空输入/非法格式）返回空集合或 null，由调用方走即兴兜底，绝不抛异常。
 */
object LyricKit {

    /** 选段句数上限（§5.1：V1 = 前 N 句，确定性、可测试；R4 版权面控制：仅片段不整曲） */
    const val MAX_LINES = 12

    /** 选段累计时长上限（毫秒）：按 LRC 时间戳「末句 - 首句」计算（§5.1） */
    const val MAX_DURATION_MS = 90_000L

    /**
     * 即兴演唱指令（未点名模式，§3.2-1）。
     * 经 sing_song 工具结果直接下发：少一轮交互、零外部依赖、永远可用。
     */
    const val IMPROVISE_INSTRUCTION =
        "请即兴创作一首简短的原创小曲（4~8 句，内容轻快），然后用你自己的声音、放慢节奏、" +
            "逐句演唱出来，句间自然停顿，不要播放任何音乐。"

    /** 纯音乐/无词标记（网易云无词歌曲 LRC 正文常见措辞，整行丢弃） */
    private val INSTRUMENTAL_MARKERS = listOf("纯音乐", "请欣赏", "instrumental")

    /**
     * 曲头署名/制作人行过滤（评审🟡-2 + D-1 修复）：网易云 LRC 曲头普遍带
     * 「[00:01.00]作词 : 方文山」「[00:02.00]作曲：周杰伦」等行——有正文、带时间戳，
     * 既有过滤器不拦截，会混入选段被逐句唱出。行首匹配制作类标记词 + 半/全角冒号。
     *
     * D-1（回归报告 §五规格 A）：真实接口样本（晴天 2668397359/186016、稻香 185868）证明
     * Rev1 词表为封闭枚举且过短，按规格 A 扩充并允许后缀组合：
     * - 词/曲单字：「词：周杰伦」「曲：周杰伦」（真实变体）；
     * - 和/合声编写家族：「和声：」「和声编写：」「合声：」「合声编写：」（合≠和，两族都要）；
     *   （注：规格 A 原文记法「和声?编写?|合声?编写?」在正则语义上 ?仅作用于前一字符，
     *   等价"和+可选声+必含编+可选写"，漏裸「和声：/合声：」变体——2668397359 真实样本
     *   即「合声：周杰伦」，故按规格意图落为显式分组 (编写)?；「混音工程?」同理漏裸「混音：」，
     *   落为 混音(工程)?）；
     * - 录音(工程|助理|师|室)?：「录音工程：」「录音助理：」「录音师：」「录音室：」（稻香实证）；
     * - 混音(工程)?：「混音：」「混音工程：」；制作侧：制作人/出品人/发行方/执行制作/统筹/企划；
     * - 乐手及其他：吉他/贝斯/键盘/鼓/母带/弦乐/管弦乐/和音/伴唱/配唱/监制。
     *
     * 误伤面控制（规格 A 判定单字词/曲误伤风险极低）：`^` 行首锚定 + 紧随半/全角冒号——
     * 正文歌词行以「词：/曲：」开头且紧跟冒号的形态实际不存在；中段含署名字样的正文
     * （「你说过 作词的人已经走了」）不匹配；含破折号的正文歌词由 [TITLE_ARTIST_REGEX]
     * 的 5s 前奏窗单独守护。本过滤与时间窗无关——真实署名行可延展至 27s（D-1 实证，
     * 形制窗与时间过滤均不覆盖），故任何位置的署名形行均整行丢弃、不占选段配额。
     */
    private val CREDIT_LINE_REGEX =
        Regex(
            """^(作词|作曲|编曲|词曲|词|曲|混音(工程)?|制作人?|出品人?|发行方?|监制|""" +
                """和声(编写)?|合声(编写)?|吉他|贝斯|键盘|鼓|母带|录音(工程|助理|师|室)?|""" +
                """弦乐|管弦乐|和音|伴唱|配唱|执行制作|统筹|企划)\s*[:：]"""
        )

    /**
     * 曲头「《歌名》- 歌手」形制过滤（评审🟡-2）：如「[00:00.00]晴天 - 周杰伦」。
     * 仅限前奏窗（timeMs < [TITLE_LINE_MAX_MS]）内的行——正文中含破折号的歌词不受影响。
     */
    private val TITLE_ARTIST_REGEX = Regex("""^《?[^》]{1,30}》?\s*[-—]\s*.+$""")

    /** 曲头行判定窗：署名/曲名行几乎只出现在前奏 5s 内 */
    private const val TITLE_LINE_MAX_MS = 5_000L

    /** LRC 行级时间标签 [mm:ss.xx]；毫秒位 1~3 位，兼容 [mm:ss] 与 [mm:ss:xx] 变体 */
    private val TIME_TAG_REGEX = Regex("""\[(\d{1,2}):(\d{1,2})(?:[.:](\d{1,3}))?\]""")

    /** 逐字级增强标签 <mm:ss.xx>（网易云 kv=1 卡拉 OK 格式），清洗时剥离 */
    private val WORD_TAG_REGEX = Regex("""<\d{1,2}:\d{1,2}(?:[.:]\d{1,3})?>""")

    /** 句末标点（保留原文自带标点，不重复追加） */
    private val TRAILING_PUNCTUATION = "，。！？；、,.!?;"

    /** 一行歌词（timeMs = 该行首个时间标签；text = 已清洗正文） */
    data class LyricLine(val timeMs: Long, val text: String)

    // ==================== 1. LRC 解析 + 清洗 ====================

    /**
     * 解析并清洗 LRC 原文（§5.1 清洗规则 + 评审🟡-2 增补）。
     *
     * 清洗规则：
     * - 去 [mm:ss.xx] 行级时间戳与 <mm:ss.xx> 逐字级标签；
     * - 去 [ti:]/[ar:]/[al:]/[by:]/[offset:] 等元数据行（无时间标签 → 判非正文，整行丢弃）；
     * - 去空行、纯时间标签行、纯音乐标记行（"纯音乐，请欣赏"）；
     * - 去曲头署名/制作人行（"作词 : 方文山"等，行首制作类标记 + 冒号）；
     * - 去曲头「《歌名》- 歌手」形制行（仅前奏 5s 内，正文歌词不受影响）；
     * - 去翻译行：与已收录行共用同一时间戳的后续行视为翻译（原文在前约定），丢弃；
     * - 多时间标签行 [00:10.0][01:00.0]重复句 按 LRC 语义展开为多条目。
     *
     * 输出按 timeMs 升序稳定排序；空/全非法输入返回空集合。
     */
    fun parse(lrc: String): List<LyricLine> {
        if (lrc.isBlank()) return emptyList()
        val lines = mutableListOf<LyricLine>()
        val seenTimes = HashSet<Long>() // 翻译行去重（同时间戳保留首个 = 原文行）
        for (rawLine in lrc.lines()) {
            val timeTags = TIME_TAG_REGEX.findAll(rawLine).toList()
            // 无时间标签 → 元数据行（[ti:xxx] 键为字母，不匹配时间正则）或空行，非正文
            if (timeTags.isEmpty()) continue

            // 清洗：剥离行级时间戳 + 逐字级标签
            val text = rawLine
                .replace(TIME_TAG_REGEX, "")
                .replace(WORD_TAG_REGEX, "")
                .trim()
            if (text.isEmpty()) continue
            // 纯音乐/无词标记行：正文存在但无演唱价值，整行丢弃
            if (INSTRUMENTAL_MARKERS.any { text.contains(it, ignoreCase = true) }) continue
            // 曲头署名/制作人行（🟡-2）：与时间无关，整行丢弃，不占选段配额
            if (CREDIT_LINE_REGEX.containsMatchIn(text)) continue

            // 多时间标签展开；同时间戳只保留首个出现（翻译行过滤）；
            // 曲头「歌名-歌手」形制仅在前奏窗内判废（🟡-2），故判定放在展开循环内
            for (tag in timeTags) {
                val timeMs = tagToMillis(tag)
                if (timeMs < TITLE_LINE_MAX_MS && TITLE_ARTIST_REGEX.matches(text)) continue
                if (seenTimes.add(timeMs)) {
                    lines.add(LyricLine(timeMs = timeMs, text = text))
                }
            }
        }
        // 稳定排序：乱序 LRC 也能得到时间升序正文（同刻行保持文件原顺序）
        return lines.sortedBy { it.timeMs }
    }

    /** [mm:ss(.f)] 标签 → 毫秒；毫秒位右补零到 3 位（.5/.50/.500 均 = 500ms） */
    private fun tagToMillis(tag: MatchResult): Long {
        val minute = tag.groupValues[1].toLong()
        val second = tag.groupValues[2].toLong()
        val fracMs = tag.groupValues[3].ifEmpty { "0" }.padEnd(3, '0').toLong()
        return minute * 60_000L + second * 1_000L + fracMs
    }

    // ==================== 2. 选段 ====================

    /**
     * 选段（§5.1：V1 = 前 N 句，确定性、可测试）。
     * 从首句起顺序收录，同时满足：句数 ≤ [MAX_LINES]、累计时长（末句-首句）≤ [MAX_DURATION_MS]；
     * 任一上限触界即截断（截断句为首个越界句，不收录）。
     *
     * @param lines 须为 [parse] 输出（已按时间升序清洗）或等价序列
     * @return 选中的演唱片段；输入为空返回空集合
     */
    fun selectSegment(lines: List<LyricLine>): List<LyricLine> {
        if (lines.isEmpty()) return emptyList()
        val first = lines.first()
        val segment = mutableListOf(first)
        for (line in lines.drop(1)) {
            if (segment.size >= MAX_LINES) break
            if (line.timeMs - first.timeMs > MAX_DURATION_MS) break
            segment.add(line)
        }
        return segment
    }

    // ==================== 3. 演唱指令组装 ====================

    /**
     * 组装点名模式演唱指令（§3.2-2，经 sendSystemText 下发）。
     *
     * 结构：一行系统提示（含节奏/停顿/禁播原曲约束 + 开场口播歌名歌手要求，R8 同名翻唱自纠）+
     * 逐行歌词（一行 = 一句 → 服务端 TTS 按 sentence_start 逐句下发，天然"一句一停"；
     * 句内标点控制气口，非末句收"，"、末句收"。"）。
     *
     * @return 组装后的指令文本；片段为空返回空串（调用方应走即兴兜底，不应出现）
     */
    fun buildSingInstruction(songName: String, artist: String, segment: List<LyricLine>): String {
        if (segment.isEmpty()) return ""
        val artistLabel = if (artist.isBlank()) "" else "（$artist）"
        return buildString {
            append("（系统提示：请用你自己的声音清唱《").append(songName).append("》")
            append(artistLabel)
            append("的以下片段：放慢节奏、逐句演唱、句间自然停顿，不要播放原曲，不要逐字解释歌词。")
            append("演唱开始前先用一句话自然交代歌名和歌手，可以适当加入“啦啦啦”之类的衬词增强演唱感。）\n")
            segment.forEachIndexed { index, line ->
                append(normalizeLineEnding(line.text, isLast = index == segment.lastIndex))
                append("\n")
            }
        }.trim()
    }

    /**
     * 组装歌词缺失兜底指令（§5.3：搜索 miss / 超时 / 解析为空时经 sendSystemText 下发）。
     * 引导 LLM 先自然致歉（"这首歌的歌词我没找到，我给你即兴唱一段吧~"），
     * 再基于自身了解演绎标志性片段或即兴原创，不额外处理失败。
     */
    fun buildImproviseFallbackInstruction(songName: String): String {
        return "（系统提示：《$songName》的歌词没有找到。请先用一句话自然地告诉用户没找到歌词" +
            "（例如“这首歌的歌词我没找到，我给你即兴唱一段吧~”），然后用你自己的声音即兴演绎：" +
            "可以基于你对这首歌的了解清唱它的标志性片段，也可以即兴创作一段简短的原创小曲（4~8 句），" +
            "放慢节奏、逐句演唱、句间自然停顿，不要播放任何音乐。）"
    }

    /** 歌词行标点规整：已有句末标点则保留；否则非末句补"，"（气口）、末句补"。"（收句） */
    private fun normalizeLineEnding(text: String, isLast: Boolean): String {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return cleaned
        return if (cleaned.last() in TRAILING_PUNCTUATION) cleaned
        else cleaned + if (isLast) "。" else "，"
    }

    // ==================== 4. 网易云歌词接口响应提取（纯函数，供 ApiService 复用） ====================

    /**
     * 从网易云歌词接口（MUSIC_LYRIC：/api/song/lyric?id=xx&lv=1&kv=1）JSON 响应提取 LRC 原文。
     *
     * 判定口径：
     * - `nolyric:true`（纯音乐）→ null（调用方走即兴兜底）；
     * - `lrc.lyric` 缺失/空 → null；
     * - 非法 JSON / 结构异常 → null（不抛异常，兜底链保证总时长有界）。
     */
    fun extractLrcFromNeteaseJson(body: String): String? {
        return try {
            val obj = Json.parseToJsonElement(body).jsonObject
            if (obj["nolyric"]?.jsonPrimitive?.booleanOrNull == true) return null
            val lyric = obj["lrc"]?.jsonObject?.get("lyric")?.jsonPrimitive?.content
            if (lyric.isNullOrBlank()) null else lyric
        } catch (_: Exception) {
            null
        }
    }
}
