package com.xiaozhi.android.audio

/**
 * L2 自声回声结果过滤器（「手机自声识别控制」v2.5.0 设计 §4.2，纯 Kotlin 可单测）。
 *
 * 定位：**结果层安全网**，兜 L1（ListenGatePolicy 播放门控）的两个已知漏放场景：
 *  1. 音乐动态突变（前奏→副歌能量跃迁）瞬间 EMA 滞后导致的误开门——音乐片段
 *     漏进上传，服务端转写出歌词片段；
 *  2. TTS 尾音残余（AEC 失效机型 >600ms 混响长尾跨过 holdoff 窗）——播报尾句
 *     被 ASR 转写回来。
 * 并提供观测数据量化 L1 漏放率（SELF_ECHO_STT_FILTERED 埋点 = L2 命中数）。
 *
 * 能力边界（设计 §4.2 必须声明）：L2 拦不住服务端 LLM 已生成的应答——listen stop
 * 一旦上报，stt→LLM→tts 是服务端内部流程。它只防：本地命令误执行 + UI 污染 +
 * 漏放观测。**主防线永远是 L1**（设计 §6-R4）。
 *
 * 匹配算法（归一化后，任一命中即判自声，偏保守拦截）：
 *  ① 与任一参照的最长公共子串 ≥[lcsMinLen] 字且占比 ≥[lcsMinRatio]；
 *  ② 字符 3-gram Jaccard ≥[jaccardMin]；
 *  ③ 编辑距离相似度 ≥[editDistanceMin]。
 * 跟唱场景（用户跟着唱）拦截是正确语义（跟唱内容不是指令）；「这句歌词什么意思」
 * 类问句因含参照外词汇，相似度不命中，正常放行（设计 §6-R3）。
 *
 * 语义正确性声明：`selfListenActive=true`（L3 会话中）一律直通放行——用户显式
 * 要求识别手机声音，L2 在会话期停用（设计 §4.5）。
 */
class SelfEchoSttFilter {

    /**
     * 播放期回声上下文（L2 参照集合，由 MainViewModel 逐次 stt 到达时组装）。
     *
     * @param ttsTailSentences 最近 2 句 TTS 文本（播报结束后保留 3s 衰减窗，
     *        覆盖 AEC 长混响机型的尾音转写场景）
     * @param musicLyricWindow 当前播放进度 ±4s / ±2 行对应的歌词文本（应用内音乐
     *        经 LRC 抓取链路获得；无 LRC 时为空）
     * @param musicMeta "歌名 歌手" 降级参照（无 LRC 时的最低配匹配源——
     *        用户问"在放什么歌"被误上传的常见转写形态即歌名本身）
     */
    data class PlaybackEchoContext(
        val ttsTailSentences: List<String> = emptyList(),
        val musicLyricWindow: List<String> = emptyList(),
        val musicMeta: String? = null,
    )

    /**
     * 过滤结果。
     *
     * @param isSelfEcho true = 判定为手机自身声音（应拦截：不切 THINKING、
     *        不执行本地命令、保持 LISTENING 继续）
     * @param similarity 命中判定的最高综合相似度（0~1，未命中为各判定的最大值
     *        或 0——供埋点观测阈值边际，驱动后续调参）
     * @param source 命中参照源：`tts` | `music`（未命中为 null）——埋点区分
     *        尾音残余与音乐漏放，归因 L1 的两条漏放路径
     */
    data class FilterResult(
        val isSelfEcho: Boolean,
        val similarity: Float,
        val source: String?,
    )

    /** 放行结果（语义上等价 FilterResult(false, 0f, null)，常量复用避免分配） */
    private val passResult = FilterResult(false, 0f, null)

    /**
     * 判定一段 stt 转写文本是否为手机自身声音的回声转写。
     *
     * @param sttText 服务端 ASR 转写出的文本（非空才会被调用）
     * @param ctx 播放期上下文（参照集合）
     * @param selfListenActive L3 显式自声识别会话中 → 一律直通放行
     */
    fun isSelfEcho(
        sttText: String,
        ctx: PlaybackEchoContext,
        selfListenActive: Boolean,
    ): FilterResult {
        // L3 会话中：用户显式要求识别手机声音，L2 停用（设计 §4.5）
        if (selfListenActive) return passResult
        // 空输入防御：空 stt 本就不应进入本过滤器（调用方已拦），直通
        val stt = normalize(sttText)
        if (stt.isEmpty()) return passResult
        // 空上下文（未播放、尾句窗已过期且无歌词）→ 无参照，直通
        val hasTts = ctx.ttsTailSentences.any { normalize(it).isNotEmpty() }
        val hasMusic = ctx.musicLyricWindow.any { normalize(it).isNotEmpty() } ||
                (ctx.musicMeta != null && normalize(ctx.musicMeta).isNotEmpty())
        if (!hasTts && !hasMusic) return passResult

        // ---- 逐参照比对，取全局最高相似度（任一命中即判自声）----
        var best: FilterResult = passResult
        // TTS 尾句参照（source=tts）：尾音残余路径
        for (ref in ctx.ttsTailSentences) {
            val r = normalize(ref)
            if (r.isEmpty()) continue
            best = bestOf(best, matchAgainst(stt, r, "tts"))
        }
        // 歌词窗口参照（source=music）：音乐漏放路径
        for (ref in ctx.musicLyricWindow) {
            val r = normalize(ref)
            if (r.isEmpty()) continue
            best = bestOf(best, matchAgainst(stt, r, "music"))
        }
        // 歌名/歌手降级参照（source=music）：无 LRC 场景的最低配匹配
        ctx.musicMeta?.let { meta ->
            val r = normalize(meta)
            if (r.isNotEmpty()) {
                best = bestOf(best, matchAgainst(stt, r, "music"))
            }
        }
        return best
    }

    /** 两个结果取综合占优者（命中优先于未命中，其次相似度高者） */
    private fun bestOf(a: FilterResult, b: FilterResult): FilterResult = when {
        b.isSelfEcho && !a.isSelfEcho -> b
        a.isSelfEcho && !b.isSelfEcho -> a
        b.similarity > a.similarity -> b
        else -> a
    }

    /**
     * stt 与单个参照的三判据匹配。
     * 命中条件（设计 §4.2，或语义偏保守拦截）：
     *  ① LCS ≥[lcsMinLen]=5 字且 LCS/stt长度 ≥[lcsMinRatio]=0.5；
     *    占比分母 = **转写文本自身长度**（收尾修复：原实现取 max(len)，漏放音乐
     *    片段是歌词行的「前半段子串」（L2 核心场景①），max 口径会把该场景算成
     *    0.4x 漏拦；stt 口径的语义 = 「转写内容被自声参照解释的覆盖率」，问句
     *    类长文本因参照外词汇稀释到阈值下自然放行，§6-R3 语义不变）；
     *  ② 3-gram Jaccard ≥[jaccardMin]=0.55（参照或 stt 短于 3 字时该判据跳过）；
     *  ③ 编辑距离相似度 1 - dist/max(len) ≥[editDistanceMin]=0.65（全串逐字对齐
     *    程度，分母仍取 max(len)——编辑距离对长参照本就严格，方向相反的口径
     *    双保险防误放）。
     */
    private fun matchAgainst(stt: String, ref: String, source: String): FilterResult {
        val lcs = longestCommonSubstringLen(stt, ref)
        // 分母取 stt 长度：stt 非空调用方已保证（isSelfEcho 入口空判防御）
        val lcsRatio = lcs.toFloat() / stt.length
        val cond1 = lcs >= lcsMinLen && lcsRatio >= lcsMinRatio

        val jaccard = if (stt.length >= 3 && ref.length >= 3) {
            trigramJaccard(stt, ref)
        } else 0f
        val cond2 = jaccard >= jaccardMin

        val maxLen = maxOf(stt.length, ref.length)
        val edSim = if (maxLen == 0) 0f else 1f - editDistance(stt, ref).toFloat() / maxLen
        val cond3 = edSim >= editDistanceMin

        // 综合相似度：三判据取最大（0~1），未命中时仍返回真实最高值供观测边际
        val sim = maxOf(lcsRatio, jaccard, edSim)
        val hit = cond1 || cond2 || cond3
        return FilterResult(isSelfEcho = hit, similarity = sim, source = if (hit) source else null)
    }

    // ==================== 文本归一化 ====================

    /**
     * 归一化：去标点/空白/大小写折叠/常见语气词。
     * 语气词剔除（嗯啊吧呢…）——ASR 转写尾音残余常带拖音语气词，参照句本身不含；
     * 剔除后双向公平（参照句同样归一化）。
     */
    private fun normalize(text: String): String {
        if (text.isEmpty()) return text
        val lowered = text.lowercase()
        val sb = StringBuilder(lowered.length)
        for (ch in lowered) {
            if (ch.isLetterOrDigit() && !ch.isWhitespace()) {
                sb.append(ch)
            }
        }
        var result = sb.toString()
        for (m in modalParticles) {
            result = result.replace(m, "")
        }
        return result
    }

    /** 常见语气词（归一化后剔除，双向同口径） */
    private val modalParticles = listOf(
        "吧", "呢", "啊", "呀", "哦", "嗯", "嘛", "啦", "哎", "诶",
        "哈", "噢", "哟", "呦", "咯", "喽", "哇", "呀",
    )

    // ==================== 判据实现 ====================

    /** 最长公共子串长度（经典 DP，文本短（<64 字），O(n·m) 可接受） */
    private fun longestCommonSubstringLen(a: String, b: String): Int {
        if (a.isEmpty() || b.isEmpty()) return 0
        val n = a.length
        val m = b.length
        var prev = IntArray(m + 1)
        var curr = IntArray(m + 1)
        var best = 0
        for (i in 1..n) {
            for (j in 1..m) {
                curr[j] = if (a[i - 1] == b[j - 1]) prev[j - 1] + 1 else 0
                if (curr[j] > best) best = curr[j]
            }
            val tmp = prev
            prev = curr
            curr = tmp
            java.util.Arrays.fill(curr, 0)
        }
        return best
    }

    /** 字符 3-gram Jaccard 相似度：|A∩B| / |A∪B| */
    private fun trigramJaccard(a: String, b: String): Float {
        val ga = HashSet<String>(a.length * 2)
        val gb = HashSet<String>(b.length * 2)
        for (i in 0..a.length - 3) ga.add(a.substring(i, i + 3))
        for (i in 0..b.length - 3) gb.add(b.substring(i, i + 3))
        if (ga.isEmpty() || gb.isEmpty()) return 0f
        val intersection = ga.count { it in gb }
        val union = ga.size + gb.size - intersection
        return if (union == 0) 0f else intersection.toFloat() / union
    }

    /** 编辑距离（Levenshtein，滚动行 DP） */
    private fun editDistance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val n = a.length
        val m = b.length
        var prev = IntArray(m + 1) { it }
        var curr = IntArray(m + 1)
        for (i in 1..n) {
            curr[0] = i
            for (j in 1..m) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[m]
    }

    companion object {
        // ==================== 判据阈值（设计附录默认值） ====================
        /** 判据①：LCS 最短字数（≥5 字） */
        private const val lcsMinLen = 5

        /** 判据①：LCS 占比下限（≥0.5） */
        private const val lcsMinRatio = 0.5f

        /** 判据②：3-gram Jaccard 下限（≥0.55） */
        private const val jaccardMin = 0.55f

        /** 判据③：编辑距离相似度下限（≥0.65） */
        private const val editDistanceMin = 0.65f
    }
}
