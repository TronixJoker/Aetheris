package com.xiaozhi.android.control

import org.jsoup.Jsoup

/**
 * 搜索/视频结果 HTML & JSON 解析器（纯函数，无 Android 依赖，可单元测试）。
 */
object HtmlParsers {

    /**
     * 解析必应中国搜索结果页 HTML。
     * 结构：li.b_algo > h2 > a（标题）+ .b_caption p / .b_lineclamp2 / .b_algoSlug（摘要）
     * @return 拼接好的搜索摘要（每行一条：标题：摘要），无结果返回空串
     */
    fun parseBingResults(html: String): String {
        return try {
            val doc = Jsoup.parse(html)
            val items = doc.select("li.b_algo")
            val parts = mutableListOf<String>()
            for (item in items.take(5)) {
                val title = item.selectFirst("h2 a")?.text()?.trim() ?: continue
                if (title.length < 4) continue
                val snippet = item.selectFirst(".b_caption p, .b_lineclamp2, .b_algoSlug")?.text()?.trim() ?: ""
                parts.add(if (snippet.isNotBlank()) "$title：${snippet.take(80)}" else title)
            }
            parts.joinToString("\n").take(600)
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * 解析必应新闻搜索结果页 HTML（P1-C，内置API迭代③）。
     *
     * 背景：百度新闻端点 `news.baidu.com/ns` 已废弃（301→error.html，巡检实测），
     * 新闻默认源切至 cn.bing.com/news/search（与主搜索同域同口径）。
     *
     * 结构：`div.newsitem` 新闻卡片内 `a.title`（标题）；备用选择器覆盖必应改版
     * 与移动端变体（.news-card / .t_s / .caption）。机房实测：news/search 路径对
     * 数据中心 IP 存在 302 风控（落回首页），真机蜂窝/家宽口径待运维复测；
     * 302 首页 HTML 下本解析器返回空列表（调用方据此回落兜底文案）。
     *
     * @return 标题列表（≤5 条，去重，长度>5 过滤噪声），无结果返回空列表
     */
    fun parseBingNewsResults(html: String): List<String> {
        return try {
            val doc = Jsoup.parse(html)
            val seen = LinkedHashSet<String>()
            val selectors = "div.newsitem a.title, .news-card .title, div.t_s h2 a, .caption a.title"
            for (el in doc.select(selectors)) {
                val title = el.text().trim()
                if (title.length > 5 && !seen.contains(title)) seen.add(title)
                if (seen.size >= 5) break
            }
            seen.toList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * 百度风控页判定（P2-C，内置API迭代⑤）——「HTTP 200 ≠ 成功」显性化。
     *
     * 依据运维差异复测（2026-11-26 T3）：百度出口信誉主导，被风控时返回的 200 页
     * 虽 title 带关键词，但**无结果容器、含 wappass 风控 JS**（JS 挑战壳页），
     * 随后升级为 302 → wappass 图形验证；部分口径 200 页内含 `/passport/` 跳转特征。
     * 此类响应不可当正常结果解析，必须显性判失败。
     *
     * 特征判定（实测口径，宽松包含匹配、忽略大小写）：
     * - `wappass.baidu.com`：风控 JS 挑战域（200 壳页与 302 验证页均含）；
     * - `/passport/`：登录/验证跳转路径特征。
     *
     * 注：正常百度结果页与天气卡片页实测不含上述两特征，无误判路径；
     * 解析不到结果容器属另一独立失败分支，由调用方按原失败语义处理。
     *
     * @return true 表示命中风控页（应按失败处理，调用方记锚点 BAIDU_RISKPAGE）
     */
    fun isBaiduRiskPage(html: String): Boolean {
        if (html.isBlank()) return false
        return html.contains("wappass.baidu.com", ignoreCase = true) ||
            html.contains("/passport/", ignoreCase = true)
    }

    /**
     * 解析腾讯行情单行数据（P1-D，内置API迭代④，新浪行情 403 备源）。
     *
     * 端点：`https://qt.gtimg.cn/q=sh600000,sz000001`（免登录，机房实测 200，
     * Content-Type `text/html; charset=GBK` —— OkHttp 按响应头 charset 自动解码，
     * 与新浪 suggest3 的 GBK 口径一致，无需手动转码）。
     *
     * 响应格式（~ 分隔，实测口径）：`v_sh600000="1~浦发银行~600000~10.72~10.67~…~0.05~0.47~…"`
     * 字段索引：[1]=名称 [2]=代码 [3]=现价 [4]=昨收 [31]=涨跌额 [32]=涨跌幅
     *
     * @return "浦发银行 最新价：10.72 0.05(0.47%)"（跌为负值），解析失败返回 null
     */
    fun parseTencentStockLine(line: String): String? {
        return try {
            val content = line.substringAfter("=\"").substringBeforeLast("\"")
            if (content.isBlank()) return null
            val parts = content.split("~")
            if (parts.size < 5) return null
            val name = parts.getOrNull(1)?.trim() ?: ""
            if (name.isBlank()) return null
            val code = parts.getOrNull(2)?.trim() ?: ""
            val price = parts.getOrNull(3)?.trim() ?: ""
            if (price.toFloatOrNull() == null) return null
            val change = parts.getOrNull(31)?.trim() ?: ""
            val changePct = parts.getOrNull(32)?.trim() ?: ""
            val changeText = if (change.toFloatOrNull() != null && changePct.toFloatOrNull() != null) {
                " $change($changePct%)"
            } else ""
            "$name($code) 最新价：$price$changeText"
        } catch (_: Exception) {
            null
        }
    }

    /** B 站视频条目 */
    data class VideoItem(val title: String, val author: String, val bvid: String)

    /**
     * 解析 B 站搜索 API 返回的 JSON（正则提取，兼容嵌套结构）。
     * @return 前 5 条（title/author/bvid 对齐的）视频条目，无 bvid 的条目被过滤
     */
    fun parseBilibiliResults(body: String): List<VideoItem> {
        val titleRegex = Regex(""""title"\s*:\s*"((?:[^"\\]|\\.)*)"""")
        val authorRegex = Regex(""""author"\s*:\s*"([^"]+)"""")
        val bvidRegex = Regex(""""bvid"\s*:\s*"(BV[A-Za-z0-9]+)"""")

        val titles = titleRegex.findAll(body).take(5).map { it.groupValues[1]
            .replace("\\\"", "\"")   // 先还原 JSON 转义（真实响应里标签是 <em class=\"keyword\"> 形式）
            .replace("<em class=\"keyword\">", "")  // 再去掉搜索关键词高亮标签
            .replace("</em>", "")
        }.toList()
        val authors = authorRegex.findAll(body).take(5).map { it.groupValues[1] }.toList()
        val bvids = bvidRegex.findAll(body).take(5).map { it.groupValues[1] }.toList()

        return titles.mapIndexed { i, title ->
            VideoItem(
                title = title.trim(),
                author = authors.getOrNull(i) ?: "",
                bvid = bvids.getOrNull(i) ?: ""
            )
        }.filter { it.title.isNotBlank() && it.bvid.isNotBlank() }
    }

    /**
     * 解析 B 站综合搜索接口 search/all/v2 的 JSON（结构化解析，非正则）。
     *
     * 背景：`/x/web-interface/search/type` 已被 B 站风控拦截（无 Cookie 返回 HTML 错误页），
     * 而 `/x/web-interface/search/all/v2` 可无 Cookie 直连。
     * 该接口 data.result 是"分块"数组（tips/brand_ad/bili_user/video...），
     * 视频条目只存在于 result_type=="video" 的块的 data 数组里，
     * 必须按块过滤，否则标题/UP主/bvid 会与其它块的字段错位。
     *
     * @return 前 5 条视频条目（title 已去高亮标签、解码 HTML 实体）
     */
    fun parseBilibiliSearchAllV2(body: String): List<VideoItem> {
        return try {
            val root = kotlinx.serialization.json.Json.parseToJsonElement(body)
                .let { it as? kotlinx.serialization.json.JsonObject } ?: return emptyList()
            val data = root["data"] as? kotlinx.serialization.json.JsonObject ?: return emptyList()
            val resultBlocks = data["result"] as? kotlinx.serialization.json.JsonArray ?: return emptyList()

            val items = mutableListOf<VideoItem>()
            for (block in resultBlocks) {
                if (items.size >= 5) break
                val blockObj = block as? kotlinx.serialization.json.JsonObject ?: continue
                val resultType = (blockObj["result_type"] as? kotlinx.serialization.json.JsonPrimitive)
                    ?.content ?: continue
                if (resultType != "video") continue
                val dataArr = blockObj["data"] as? kotlinx.serialization.json.JsonArray ?: continue
                for (item in dataArr) {
                    if (items.size >= 5) break
                    val obj = item as? kotlinx.serialization.json.JsonObject ?: continue
                    val bvid = (obj["bvid"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: continue
                    if (!bvid.startsWith("BV")) continue
                    val rawTitle = (obj["title"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: ""
                    val author = (obj["author"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: ""
                    val title = cleanBiliVideoTitle(rawTitle)
                    if (title.isBlank()) continue
                    items.add(VideoItem(title = title, author = author, bvid = bvid))
                }
            }
            items
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 清理 B 站标题：去搜索高亮 <em> 标签 + 解码常见 HTML 实体 */
    private fun cleanBiliVideoTitle(raw: String): String = raw
        .replace(Regex("<em[^>]*>"), "")
        .replace("</em>", "")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .trim()

    /** 网易云搜索候选（P1-E，内置API迭代⑦）：id/name/artist + fee 版权标记 */
    data class NeteaseSongPick(val id: Long, val name: String, val artist: String, val fee: Int?)

    /**
     * 从网易云搜索响应中选取可播优先级最高的曲目（P1-E，内置API迭代⑦）。
     *
     * 结构：`result.songs[]`（kotlinx.serialization 结构化解析，字段实测口径）：
     * id/name/artists[].name/fee。fee 实测语义（2026-11-26 探测）：
     * - 0 = 免费标准音质 → 外链可播；
     * - 8 = 低音质免费（试听）→ 外链 302 落真实 CDN，可播（实测 id=3443412579 200）；
     * - 1 = VIP / 4 = 购买专辑 → 外链 302 落 `/404` HTML，MediaPlayer 必 onError
     *   （实测 id=186016 落 404）。
     *
     * 选取策略：优先 fee∈{0,8}（可播版权面）中的首条；无候选仍取响应首条
     * （现状语义不变——交播放层「一跳降级 B站」兜底，见 MainViewModel 挂点）。
     *
     * 注：响应无 artistName 字段（旧正则失配致歌手恒为「未知歌手」，此处一并修复）。
     *
     * @return 选中的曲目；结构异常/无 songs 返回 null
     */
    fun pickPreferredNeteaseSong(body: String): NeteaseSongPick? {
        return try {
            val root = kotlinx.serialization.json.Json.parseToJsonElement(body)
                .let { it as? kotlinx.serialization.json.JsonObject } ?: return null
            val result = root["result"] as? kotlinx.serialization.json.JsonObject ?: return null
            val songs = result["songs"] as? kotlinx.serialization.json.JsonArray ?: return null

            var first: NeteaseSongPick? = null
            for (el in songs) {
                val song = el as? kotlinx.serialization.json.JsonObject ?: continue
                val id = (song["id"] as? kotlinx.serialization.json.JsonPrimitive)
                    ?.content?.toLongOrNull() ?: continue
                val name = (song["name"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: continue
                if (name.isBlank()) continue
                val artist = ((song["artists"] as? kotlinx.serialization.json.JsonArray)
                    ?.firstOrNull() as? kotlinx.serialization.json.JsonObject)
                    ?.get("name")?.let { it as? kotlinx.serialization.json.JsonPrimitive }?.content
                    ?: ""
                val pick = NeteaseSongPick(id = id, name = name, artist = artist.ifBlank { "未知歌手" },
                    fee = (song["fee"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull())
                if (first == null) first = pick
                if (pick.fee == 0 || pick.fee == 8) return pick
            }
            first
        } catch (_: Exception) {
            null
        }
    }
}
