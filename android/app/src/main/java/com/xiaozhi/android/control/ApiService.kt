package com.xiaozhi.android.control

import android.util.Log
import com.xiaozhi.android.config.ConfigManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 多源 API 服务：统一管理所有免费数据源的调用。
 * 所有 API 均为免费、无需 API Key。
 *
 * 数据源列表：
 * - DuckDuckGo Lite：通用搜索引擎（HTML 抓取）
 * - Wikipedia：百科知识（REST API，中文版）
 * - 新浪财经：股票/基金/外汇行情（HTTP 接口）
 * - B站搜索：视频搜索（HTTP API）
 * - 韩小韩API：天气查询（免费接口）
 * - MyMemory：翻译（免费 API）
 * - 百度新闻：新闻聚合（HTML 抓取）
 */
class ApiService {
    companion object {
        private const val TAG = "ApiService"
        private val client = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()

        /**
         * P0-A（内置API迭代①）：wttr.in 天气请求专用 UA。
         * 巡检实测（2026-11-25）：全局 Mozilla UA → 200 HTML（解析失效）；okhttp 口径 → 200 text/plain。
         * 仅经 getWeather 的 extraHeaders 覆盖，全局请求头不变。
         */
        private const val UA_OKHTTP = "okhttp/4.9.3"

        /**
         * P0-B（内置API迭代②）：B站免登录指纹接口（巡检实测 200，响应含 data.b_3/b_4）。
         * 由 [BiliCookieProvider] 经传入的 httpGet 闭包调用。
         * 🟡复审清理（P0 批）：spi URL 单一事实源——BiliCookieProvider 内部同样引用本常量，
         * 不再双处硬编码；故可见性从 private 放开（类内 const，同包可见）。
         */
        const val BILI_FINGER_SPI_URL = "https://api.bilibili.com/x/frontend/finger/spi"

        /**
         * P1-D（内置API迭代④）：腾讯行情备源端点（新浪 403 时自动切换）。
         * 免登录、机房实测 200；按方案约束以代码常量存在，不新增管理页条目。
         */
        private const val TENCENT_STOCK_URL = "https://qt.gtimg.cn/q="

        /**
         * P2-C（内置API迭代⑤）：百度类请求统一 Referer。
         * 依据巡检报告实测口径（反直觉）：`www.baidu.com/s?wd=` 裸请求 → 302 安全验证页；
         * App 同款 UA + `Referer: https://cn.bing.com/` → 200 完整结果页（2026-11-25 实测，
         * 为唯一有过「200 正常结果页」记录的口径，运维差异复测 B3/B4/B5 口径均无更优证据）。
         * 运维真机复测若确认百度自 Referer（https://www.baidu.com/）同样有效，再换用更自然的值。
         */
        private const val BAIDU_REFERER = "https://cn.bing.com/"

        /**
         * P2-G（内置API迭代⑥）：DDG/维基备源专用短超时客户端（connect/read 均 4s）。
         * multiSearch 已是「必应成功即 cancel」结构，仅必应失败时 DDG/维基各挂满
         * 10s 超时拖慢整体——本客户端将单源耗时封顶 4s（验收：必应失败场景 ≤6s）。
         */
        private val fastClient = OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .build()

        /** P2-G：DDG/维基调用限时（与 fastClient 口径一致，走 httpGet timeoutMs 入参） */
        private const val PROXY_ONLY_SOURCE_TIMEOUT_MS = 4000L
    }

    // ==================== 通用 HTTP 请求工具 ====================

    private fun buildRequest(url: String, extraHeaders: Map<String, String> = emptyMap()): Request {
        return Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .apply { extraHeaders.forEach { (k, v) -> header(k, v) } }
            .build()
    }

    /**
     * 通用 GET。P2-G 增加可选限时参数：timeoutMs 非空时改用 [fastClient]
     * （connect/read 均 4s），适用于国内直连不可达的备源（DDG/维基），
     * 失败即空、不拖慢多源合并主流程；默认 null 走全局 client，现有调用点零改动。
     * 说明：按方案「明确不做」清单，DDG/维基不新增开关功能、不做按源熔断
     * （引入状态管理，留待后续迭代评估）。
     */
    private suspend fun httpGet(
        url: String,
        extraHeaders: Map<String, String> = emptyMap(),
        timeoutMs: Long? = null
    ): String {
        val effectiveClient = if (timeoutMs != null) fastClient else client
        return withContext(Dispatchers.IO) {
            try {
                val response = effectiveClient.newCall(buildRequest(url, extraHeaders)).execute()
                if (!response.isSuccessful) {
                    Log.w(TAG, "HTTP ${response.code} from $url")
                    return@withContext ""
                }
                response.body?.string() ?: ""
            } catch (e: Exception) {
                Log.e(TAG, "HTTP GET failed: ${e.message}")
                ""
            }
        }
    }

    // ==================== 1. DuckDuckGo 搜索（已有逻辑迁移） ====================

    suspend fun searchDuckDuckGo(query: String): String {
        if (query.isBlank()) return ""
        return withContext(Dispatchers.IO) {
            try {
                val url = "${ConfigManager.getApiUrlSync(ConfigManager.ApiKey.SEARCH_DUCKDUCKGO)}${URLEncoder.encode(query, "UTF-8")}"
                // P2-G（内置API迭代⑥）：国内直连不可达的备源限 4s——失败即空，不拖慢 multiSearch
                val html = httpGet(url, timeoutMs = PROXY_ONLY_SOURCE_TIMEOUT_MS)
                if (html.isBlank()) return@withContext ""

                val doc = Jsoup.parse(html)
                val results = doc.select("a.result-link")
                if (results.isNotEmpty()) {
                    return@withContext results.take(5).map { it.text().trim() }
                        .filter { it.length > 10 }
                        .joinToString("\n")
                        .take(500)
                }

                // 备用：提取所有有效链接文本
                val allLinks = doc.select("a[href]")
                val snippets = allLinks.mapNotNull { link ->
                    val text = link.text().trim()
                    if (text.length > 20 && !text.contains("DuckDuckGo", ignoreCase = true)) text else null
                }.take(5)
                snippets.joinToString("\n").take(500)
            } catch (e: Exception) {
                Log.e(TAG, "DuckDuckGo search failed: ${e.message}")
                ""
            }
        }
    }

    // ==================== 1b. 必应中国搜索（国内可达的主搜索源） ====================

    /**
     * 必应中国搜索（国内直连可达，作为主搜索源）。
     * 解析 cn.bing.com 搜索结果页：li.b_algo > h2 > a（标题）+ 摘要。
     */
    suspend fun searchBing(query: String): String {
        if (query.isBlank()) return ""
        return withContext(Dispatchers.IO) {
            try {
                val url = "https://cn.bing.com/search?q=${URLEncoder.encode(query, "UTF-8")}&count=5&mkt=zh-CN"
                val html = httpGet(url, mapOf("Referer" to "https://cn.bing.com/"))
                if (html.isBlank()) return@withContext ""
                parseBingResults(html)
            } catch (e: Exception) {
                Log.e(TAG, "Bing search failed: ${e.message}")
                ""
            }
        }
    }

    /** 解析必应搜索结果 HTML（纯函数，便于单元测试） */
    fun parseBingResults(html: String): String = HtmlParsers.parseBingResults(html)

    // ==================== 2. Wikipedia 百科（免费 REST API） ====================

    /**
     * 搜索 Wikipedia 中文百科，返回摘要。
     * API: https://zh.wikipedia.org/w/api.php
     */
    suspend fun searchWikipedia(query: String): String {
        if (query.isBlank()) return ""
        return withContext(Dispatchers.IO) {
            try {
                // 先搜索匹配的条目标题
                val wikiApi = ConfigManager.getApiUrlSync(ConfigManager.ApiKey.WIKI)
                val searchUrl = wikiApi +
                    "action=query&list=search&srsearch=${URLEncoder.encode(query, "UTF-8")}" +
                    "&format=json&srlimit=1&utf8=1"
                val searchBody = httpGet(searchUrl, timeoutMs = PROXY_ONLY_SOURCE_TIMEOUT_MS)
                if (searchBody.isBlank()) return@withContext ""

                // 解析搜索结果获取标题
                val titleRegex = Regex(""""title"\s*:\s*"([^"]+)"""")
                val titleMatch = titleRegex.find(searchBody) ?: return@withContext ""
                val title = titleMatch.groupValues[1]

                // 获取条目摘要
                val extractUrl = wikiApi +
                    "action=query&prop=extracts&exintro=true&explaintext=true" +
                    "&titles=${URLEncoder.encode(title, "UTF-8")}&format=json&utf8=1"
                val extractBody = httpGet(extractUrl, timeoutMs = PROXY_ONLY_SOURCE_TIMEOUT_MS)
                if (extractBody.isBlank()) return@withContext ""

                // 提取 extract 内容（纯文本摘要）
                val extractRegex = Regex(""""extract"\s*:\s*"((?:[^"\\]|\\.)*)"""")
                val extractMatch = extractRegex.find(extractBody)
                if (extractMatch != null) {
                    val extract = extractMatch.groupValues[1]
                        .replace("\\n", "\n")
                        .replace("\\\"", "\"")
                        .replace("\\\\", "\\")
                    "【百科】$title：${extract.take(400)}"
                } else ""
            } catch (e: Exception) {
                Log.e(TAG, "Wikipedia search failed: ${e.message}")
                ""
            }
        }
    }

    // ==================== 3. 新浪财经股票行情（免费 HTTP 接口） ====================

    /**
     * 查询股票/基金/外汇行情。
     * 新浪财经实时接口：https://hq.sinajs.cn/list=code
     * 股票代码格式：sh600519（沪市）、sz000001（深市）、基金 fu_000001
     */
    suspend fun getStock(query: String): String {
        if (query.isBlank()) return ""
        return withContext(Dispatchers.IO) {
            try {
                // 智能推断股票代码
                val codes = inferStockCodes(query)
                if (codes.isEmpty()) {
                    // 如果不是代码格式，尝试用关键词搜索
                    return@withContext searchStockByName(query)
                }

                val url = "${ConfigManager.getApiUrlSync(ConfigManager.ApiKey.STOCK)}${codes.joinToString(",")}"
                val body = httpGet(url, mapOf("Referer" to "https://finance.sina.com.cn"))

                val lines = body.split("\n").filter { it.contains("=") }
                val results = lines.mapNotNull { line ->
                    parseSinaStockLine(line)
                }
                if (results.isNotEmpty()) return@withContext results.joinToString("\n")

                // P1-D（内置API迭代④）：新浪行情失败自动切腾讯备源（不新增管理页条目，
                // 备源以代码常量存在）。触发条件：新浪空响应（403/风控，机房实测口径）或
                // 解析不出有效条目。观测锚点 API_STOCK_FAILOVER。
                Log.i(TAG, "API_STOCK_FAILOVER from=sina to=tencent trigger=${if (body.isBlank()) "empty_body" else "parse_empty"}")
                val failoverResult = queryTencentStock(codes)
                if (failoverResult.isNotBlank()) return@withContext failoverResult

                if (body.isBlank()) "未获取到股票行情" else "未找到股票：$query"
            } catch (e: Exception) {
                Log.e(TAG, "Stock query failed: ${e.message}")
                "查询股票失败"
            }
        }
    }

    /**
     * 腾讯行情备源查询（P1-D，内置API迭代④）。
     * 端点 `https://qt.gtimg.cn/q=`（免登录，机房实测 200；字段口径见
     * [HtmlParsers.parseTencentStockLine]）。腾讯源仅支持 sh/sz 前缀的场内标的，
     * 新浪 fu_ 基金前缀无对应，直接跳过。
     * @return 行情文本（多标的换行拼接），全部失败返回空串（调用方回落原失败文案）
     */
    private suspend fun queryTencentStock(codes: List<String>): String {
        val supported = codes.filter { it.startsWith("sh") || it.startsWith("sz") }
        if (supported.isEmpty()) return ""
        return try {
            val url = TENCENT_STOCK_URL + supported.joinToString(",")
            val body = httpGet(url)
            if (body.isBlank()) {
                Log.i(TAG, "API_STOCK_FAILOVER result=empty")
                return ""
            }
            val results = body.split("\n").mapNotNull { HtmlParsers.parseTencentStockLine(it) }
            Log.i(TAG, "API_STOCK_FAILOVER result=ok items=${results.size}")
            results.joinToString("\n")
        } catch (e: Exception) {
            Log.i(TAG, "API_STOCK_FAILOVER result=exception err=${e.message?.take(60)}")
            ""
        }
    }

    /** 根据用户输入推断股票代码 */
    private fun inferStockCodes(input: String): List<String> {
        val codes = mutableListOf<String>()
        val cleaned = input.trim()

        // 纯数字：根据范围推断沪市/深市
        if (cleaned.matches(Regex("""\d{6}"""))) {
            codes.add("sh$cleaned")
            codes.add("sz$cleaned")
            return codes
        }
        // 已带前缀
        if (cleaned.matches(Regex("""[a-zA-Z]{2}\d{6}"""))) {
            codes.add(cleaned.lowercase())
            return codes
        }
        // 基金
        if (cleaned.matches(Regex("""\d{5,6}""")) && cleaned.startsWith("0")) {
            codes.add("fu_$cleaned")
        }
        return codes
    }

    /** 用关键词搜索股票代码 */
    private suspend fun searchStockByName(keyword: String): String {
        return try {
            val url = "${ConfigManager.getApiUrlSync(ConfigManager.ApiKey.STOCK_SUGGEST)}${URLEncoder.encode(keyword, "UTF-8")}&name=suggestdata"
            val body = httpGet(url, mapOf("Referer" to "https://finance.sina.com.cn"))
            if (body.isBlank()) return "未找到相关股票"

            // 解析格式：var suggestdata="贵州茅台,11,sh600519,茅台,贵州茅台;..."
            val matchResult = Regex("""="([^"]+)"""").find(body)
            if (matchResult != null) {
                val entries = matchResult.groupValues[1].split(";").filter { it.isNotBlank() }
                if (entries.isEmpty()) return "未找到相关股票"

                // 取前3条结果，用第一条查询详情
                val summary = entries.take(3).mapNotNull { entry ->
                    val parts = entry.split(",")
                    if (parts.size >= 3) "${parts[0]}(${parts[2]})" else null
                }.joinToString("、")

                // 查询第一条的实时行情
                if (entries.isNotEmpty()) {
                    val firstCode = entries[0].split(",").getOrNull(2) ?: ""
                    if (firstCode.isNotEmpty()) {
                        val detail = getStock(firstCode)
                        if (detail.isNotBlank() && !detail.startsWith("未")) {
                            return "$detail\n相关：$summary"
                        }
                    }
                }
                "找到相关股票：$summary"
            } else "未找到相关股票"
        } catch (e: Exception) {
            Log.e(TAG, "Stock search failed: ${e.message}")
            "搜索股票失败"
        }
    }

    /** 解析新浪财经返回的单行数据 */
    private fun parseSinaStockLine(line: String): String? {
        return try {
            val codeMatch = Regex("""var\s+(\w+)="""").find(line) ?: return null
            val contentMatch = Regex("""="([^"]*)""""").find(line) ?: return null
            val content = contentMatch.groupValues[1]
            if (content.isBlank()) return null

            val parts = content.split(",")
            if (parts.size < 3) return null

            // 新浪格式：名称,今开,昨收,最新价,最高,最低,买入,卖出,...
            val name = parts[0]
            val price = if (parts.size > 3) parts[3] else parts[1]
            val change = if (parts.size > 3) {
                val current = parts[3].toFloatOrNull() ?: 0f
                val yesterday = parts[2].toFloatOrNull() ?: 0f
                if (yesterday > 0) {
                    val pct = (current - yesterday) / yesterday * 100
                    String.format("%.2f(%+.2f%%)", current - yesterday, pct)
                } else ""
            } else ""
            String.format("%s 最新价：%s %s", name, price, change)
        } catch (e: Exception) {
            null
        }
    }

    // ==================== 4. B站视频搜索（免费 HTTP API） ====================

    /**
     * 搜索B站视频，返回标题和UP主信息。
     * API: https://api.bilibili.com/x/web-interface/search/type
     */
    /** B 站视频条目（结构化，供视频播放界面使用） */

    /** 最近一次视频搜索结果（缓存，供"播放第 N 个"引用） */
    @Volatile
    var lastVideoResults: List<HtmlParsers.VideoItem> = emptyList()
        private set

    suspend fun searchVideo(query: String): String {
        val items = searchVideoDetailed(query)
        return when {
            query.isBlank() -> ""
            items.isEmpty() -> "未找到相关视频"
            else -> {
                val results = items.mapIndexed { i, item ->
                    "${i + 1}. 《${item.title}》" +
                        if (item.author.isNotEmpty()) " UP主：${item.author}" else ""
                }.joinToString("\n")
                "【B站视频】\n$results\n可对我说：播放第几个视频"
            }
        }
    }

    /**
     * 搜索B站视频（结构化结果，含 bvid 供播放器使用）。
     * API 优先使用 https://api.bilibili.com/x/web-interface/search/all/v2 （无 Cookie 可直连）；
     * 兼容旧配置的 search/type 接口（现已被 B 站风控拦截，仅作降级路径）。
     */
    suspend fun searchVideoDetailed(query: String): List<HtmlParsers.VideoItem> {
        if (query.isBlank()) return emptyList()
        return withContext(Dispatchers.IO) {
            try {
                val base = ConfigManager.getApiUrlSync(ConfigManager.ApiKey.BILIBILI_SEARCH)
                val isAllV2 = base.contains("search/all/v2")
                val url = if (isAllV2) {
                    // all/v2 响应含非视频块（tips/brand_ad/bili_user 等），多取一些再过滤
                    "${base}keyword=${URLEncoder.encode(query, "UTF-8")}&page=1&page_size=20"
                } else {
                    "${base}search_type=video&keyword=${URLEncoder.encode(query, "UTF-8")}" +
                        "&page=1&page_size=5"
                }
                val body = httpGet(url, mapOf("Referer" to "https://search.bilibili.com"))
                if (body.isBlank()) return@withContext emptyList()

                val items = if (isAllV2) HtmlParsers.parseBilibiliSearchAllV2(body)
                            else HtmlParsers.parseBilibiliResults(body)
                lastVideoResults = items
                items
            } catch (e: Exception) {
                Log.e(TAG, "Bilibili search failed: ${e.message}")
                emptyList()
            }
        }
    }



    // ==================== 5. 天气查询（免费 API） ====================

    /**
     * 查询天气。使用 wttr.in（免费天气服务，无需Key）。
     * 格式简洁，适合语音播报。
     */
    suspend fun getWeather(city: String): String {
        if (city.isBlank()) return ""
        return withContext(Dispatchers.IO) {
            try {
                // wttr.in 免费天气 API，返回简洁文本格式
                val url = "${ConfigManager.getApiUrlSync(ConfigManager.ApiKey.WEATHER)}${URLEncoder.encode(city, "UTF-8")}?format=%l:+%c+%t+%h+%w+%p&lang=zh"
                // P0-A（内置API迭代①）：wttr.in 按请求 UA 分流响应形态——App 全局 Mozilla UA
                // 实测返回 HTML 页（文本解析失效）；okhttp/4.9.3 实测 200 + text/plain。
                // 此处经 extraHeaders 单独覆盖 UA（Request.Builder.header 为替换语义），
                // 不动全局 buildRequest 口径。观测锚点 API_WEATHER_UA。
                val body = httpGet(url, mapOf("User-Agent" to UA_OKHTTP))
                // P0-A 防御性补强：响应若为 HTML（UA 策略被服务端再次调整时），直接判失败
                // 走百度 fallback——防止把网页原文当天气播报给用户。
                val isHtml = body.contains("<html", ignoreCase = true) ||
                    body.contains("<!DOCTYPE", ignoreCase = true)
                Log.i(TAG, "API_WEATHER_UA result=${when {
                    isHtml -> "html_fallback"
                    body.isBlank() -> "empty"
                    else -> "ok"
                }} len=${body.length}")
                if (!isHtml && body.isNotBlank() && !body.contains("ERROR") && !body.contains("Unknown")) {
                    "【天气】$body"
                } else {
                    // 备用：尝试中文天气数据
                    getWeatherFallback(city)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Weather query failed: ${e.message}")
                getWeatherFallback(city)
            }
        }
    }

    private suspend fun getWeatherFallback(city: String): String {
        return try {
            // 备用方案：百度搜索天气 HTML 抓取
            val url = "${ConfigManager.getApiUrlSync(ConfigManager.ApiKey.WEATHER_FALLBACK)}${URLEncoder.encode("$city 天气", "UTF-8")}"
            // P2-C（内置API迭代⑤）：百度类请求统一 Referer。实测口径反直觉——
            // 带 `Referer: https://cn.bing.com/` 可过百度风控（巡检报告实测：裸请求
            // 302 安全验证页，带该 Referer 200 完整结果页）。常量注释保留依据；
            // 运维真机复测若确认百度自 Referer（https://www.baidu.com/）同样有效
            // 则改用更自然的值。
            val html = httpGet(url, mapOf("Referer" to BAIDU_REFERER))
            if (html.isBlank()) return ""

            // 运维差异复测提示（2026-11-26）：百度出口信誉主导，Referer 常量维持不变，但
            // 「HTTP 200 ≠ 成功」——风控壳页（wappass/passport 图形验证跳转）也是 200，
            // 2MB 壳页无结果容器、含 wappass 风控 JS。显式识别风控页特征判失败，
            // 避免把验证页当天气卡片解析（解析结果为空同理按失败处理，走原失败语义）。
            // 观测锚点 BAIDU_RISKPAGE（Logging only）。
            if (HtmlParsers.isBaiduRiskPage(html)) {
                Log.w(TAG, "BAIDU_RISKPAGE reason=wappass_shell url=baidu_weather_fallback")
                return ""
            }

            val doc = Jsoup.parse(html)
            // 百度天气卡片通常在 class="op_weather4_two49" 等容器中
            val weatherText = doc.select(".op_weather4_two49, .weather-icon, .today_weather").text()
            if (weatherText.isNotBlank()) {
                "【天气】$city $weatherText"
            } else ""
        } catch (e: Exception) {
            Log.e(TAG, "Weather fallback failed: ${e.message}")
            ""
        }
    }

    // ==================== 6. 翻译（MyMemory 免费 API） ====================

    /**
     * 翻译文本。使用 MyMemory 免费 API（每天5000字）。
     * @param text 要翻译的文本
     * @param to 目标语言代码（如 en、ja、ko、fr）
     */
    suspend fun translate(text: String, to: String): String {
        if (text.isBlank()) return ""
        val targetLang = to.trim().lowercase()
        // 默认中译英，如果目标语言是中文则英译中
        val sourceLang = if (targetLang == "zh" || targetLang == "zh-cn") "en" else "zh"

        return withContext(Dispatchers.IO) {
            try {
                val url = "${ConfigManager.getApiUrlSync(ConfigManager.ApiKey.TRANSLATE)}" +
                    "q=${URLEncoder.encode(text, "UTF-8")}" +
                    "&langpair=$sourceLang|$targetLang"
                val body = httpGet(url)
                if (body.isBlank()) return@withContext "翻译失败"

                // 解析翻译结果
                val translatedRegex = Regex(""""translatedText"\s*:\s*"((?:[^"\\]|\\.)*)"""")
                val match = translatedRegex.find(body)
                if (match != null) {
                    val translated = match.groupValues[1]
                        .replace("\\\"", "\"")
                        .replace("\\\\", "\\")
                    "【翻译】$text → $translated"
                } else "翻译失败"
            } catch (e: Exception) {
                Log.e(TAG, "Translate failed: ${e.message}")
                "翻译失败"
            }
        }
    }

    // ==================== 7. 新闻聚合（必应新闻 HTML 抓取，P1-C 换源） ====================

    /**
     * 获取最新新闻（P1-C，内置API迭代③）。
     *
     * 背景与依据：百度新闻端点 `news.baidu.com/ns` 已废弃（巡检实测 301→error.html，
     * 解析必失效），默认源切至 cn.bing.com/news/search（与主搜索同域、同 Referer 口径，
     * 国内直连可达）。解析下沉 [HtmlParsers.parseBingNewsResults]（纯函数可单测）。
     * 观测锚点 API_NEWS_SOURCE：记录实际命中源与条目数。
     *
     * 注：原「&tn=newsdy&from=news」为百度参数，随换源一并移除；空串返回口径不变
     * （由 CommandExecutor 包装层转「暂未获取到新闻」）。
     */
    suspend fun getNews(query: String = ""): String {
        return withContext(Dispatchers.IO) {
            try {
                val keyword = if (query.isBlank()) "今日热点新闻" else query
                val url = "${ConfigManager.getApiUrlSync(ConfigManager.ApiKey.NEWS)}${URLEncoder.encode(keyword, "UTF-8")}"
                // Referer 与 searchBing 同口径（必应主搜索已验证可用）
                val html = httpGet(url, mapOf("Referer" to "https://cn.bing.com/"))
                if (html.isBlank()) {
                    Log.i(TAG, "API_NEWS_SOURCE source=bing items=0 reason=empty_body")
                    return@withContext ""
                }
                val titles = HtmlParsers.parseBingNewsResults(html)
                Log.i(TAG, "API_NEWS_SOURCE source=bing items=${titles.size}")
                if (titles.isEmpty()) return@withContext ""
                "【新闻】\n${titles.joinToString("\n")}"
            } catch (e: Exception) {
                Log.e(TAG, "News fetch failed: ${e.message}")
                Log.i(TAG, "API_NEWS_SOURCE source=bing items=0 reason=exception")
                ""
            }
        }
    }

    // ==================== 多源合并搜索 ====================

    /**
     * 多源并行搜索：同时查询 DuckDuckGo + Wikipedia，合并结果。
     * 适用于通用知识问答，信息更全面。
     */
    suspend fun multiSearch(query: String): String {
        return coroutineScope {
            // 主源：必应中国（国内直连可达，通常 1-2 秒返回）
            // 备源：DuckDuckGo / Wikipedia（国内网络常不可达，并行启动但不阻塞主流程）
            val bingDeferred = async { searchBing(query) }
            val ddgDeferred = async { searchDuckDuckGo(query) }
            val wikiDeferred = async { searchWikipedia(query) }

            val bingResult = try { bingDeferred.await() } catch (_: Exception) { "" }

            val ddgResult = if (bingResult.isNotBlank()) {
                // 必应已拿到结果，取消慢源（DDG/Wiki 国内超时可达 10s+，避免拖慢回复）
                ddgDeferred.cancel()
                wikiDeferred.cancel()
                ""
            } else {
                try { ddgDeferred.await() } catch (_: Exception) { "" }
            }

            val wikiResult = try { wikiDeferred.await() } catch (_: Exception) { "" }

            val parts = mutableListOf<String>()
            if (wikiResult.isNotBlank()) parts.add(wikiResult)
            if (bingResult.isNotBlank()) parts.add("【搜索】$bingResult")
            if (ddgResult.isNotBlank()) parts.add("【搜索】$ddgResult")

            if (parts.isEmpty()) "" else parts.joinToString("\n\n")
        }
    }

    // ==================== 8. 音乐搜索（网易云音乐 API，免费无Key） ====================

    /**
     * 搜索音乐：通过网易云音乐搜索 API 查询歌曲信息。
     * 返回歌曲名、歌手、专辑等信息，供语音播报。
     * API: https://music.163.com/api/search/get
     *
     * @param query 歌曲名或歌手名
     * @return 搜索结果列表，失败返回空字符串
     */
    suspend fun searchMusic(query: String): String {
        if (query.isBlank()) return ""
        return withContext(Dispatchers.IO) {
            try {
                val url = "${ConfigManager.getApiUrlSync(ConfigManager.ApiKey.MUSIC_SEARCH)}" +
                    "s=${URLEncoder.encode(query, "UTF-8")}" +
                    "&type=1&limit=5&offset=0"
                val body = httpGet(url, mapOf("Referer" to "https://music.163.com"))
                if (body.isBlank()) return@withContext ""

                // 解析 JSON 中的歌曲信息
                val nameRegex = Regex(""""name"\s*:\s*"((?:[^"\\]|\\.)*)"""")
                val artistRegex = Regex(""""artistName"\s*:\s*"([^"]+)"""")
                val albumRegex = Regex(""""albumName"\s*:\s*"([^"]+)"""")

                val names = nameRegex.findAll(body).take(5).map {
                    it.groupValues[1].replace("\\\"", "\"")
                }.toList()
                val artists = artistRegex.findAll(body).take(5).map {
                    it.groupValues[1]
                }.toList()
                val albums = albumRegex.findAll(body).take(5).map {
                    it.groupValues[1]
                }.toList()

                if (names.isEmpty()) return@withContext "未找到相关音乐"

                val results = names.mapIndexed { i, name ->
                    val artist = artists.getOrNull(i) ?: ""
                    val album = albums.getOrNull(i) ?: ""
                    buildString {
                        append("《$name》")
                        if (artist.isNotEmpty()) append(" 歌手：$artist")
                        if (album.isNotEmpty()) append(" 专辑：$album")
                    }
                }.joinToString("\n")

                "【音乐搜索】\n$results"
            } catch (e: Exception) {
                Log.e(TAG, "Music search failed: ${e.message}")
                ""
            }
        }
    }

    /**
     * 搜索音乐并返回第一首歌的播放信息。
     *
     * 策略（多源回退，规避版权限制）：
     * 1. 优先：B站音乐视频音频流（覆盖最全，几乎不受版权限制）
     * 2. 兜底：网易云音乐外链接口（部分歌曲可播）
     *
     * @param query 歌曲名或歌手名
     * @return MusicInfo 包含歌曲名称、歌手和播放URL；失败返回 null
     */
    suspend fun searchMusicForPlay(query: String): MusicInfo? {
        if (query.isBlank()) return null

        // 优先使用 B 站音乐源（覆盖广、版权限制少）
        val biliResult = searchMusicBilibili(query)
        if (biliResult != null) {
            Log.d(TAG, "Bilibili music source OK: ${biliResult.name}")
            return biliResult
        }

        // 兜底：网易云外链
        return searchMusicNetease(query)
    }

    /**
     * B站音乐源：通过搜索B站音乐视频，获取其 DASH 音频流URL。
     * 适用于 MediaPlayer 直接播放（需配合 Referer 请求头）。
     *
     * 流程：搜索视频 → 取 bvid → 查 cid → 查 playurl(DASH) → 取音频流URL
     * 优化：使用普通搜索接口（非 wbi，避免风控）；关键词追加"音乐"提高命中率；
     * 标题解析兼容 《》、- 、多种格式。
     *
     * P1-E（内置API迭代⑦）：可见性 private→public——供 CommandExecutor 的
     * searchBilibiliMusicForPlay 包装（播放失败「一跳降级」专用通道），
     * 降级链路仅走本方法、不含网易云兜底，保证无循环回退。
     */
    suspend fun searchMusicBilibili(query: String): MusicInfo? {
        return withContext(Dispatchers.IO) {
            try {
                data class BiliVideo(val bvid: String, val title: String)

                // 关键词策略：原始query 和 query+" 音乐" 都搜，扩大命中
                val keywords = linkedSetOf(query, "$query 音乐", "$query 歌曲")

                for (kw in keywords) {
                    val videos = searchBilibiliVideos(kw)
                    if (videos.isEmpty()) continue
                    Log.d(TAG, "Bilibili search [$kw] found ${videos.size} videos")

                    // 逐个尝试获取音频流
                    for ((bvid, title) in videos) {
                        val audioUrl = try {
                            getBilibiliAudioStream(bvid)
                        } catch (e: Exception) {
                            Log.w(TAG, "getBilibiliAudioStream error for $bvid: ${e.message}")
                            null
                        }
                        if (audioUrl != null) {
                            val (songName, artist) = parseBiliTitle(title, query)
                            Log.d(TAG, "Bilibili audio stream OK: $songName - $artist")
                            return@withContext MusicInfo(
                                id = 0L,
                                name = songName,
                                artist = artist,
                                playUrl = audioUrl,
                                // B站音频流必须带 Referer 否则 403
                                headers = mapOf("Referer" to "https://www.bilibili.com")
                            )
                        }
                    }
                }
                null
            } catch (e: Exception) {
                Log.e(TAG, "searchMusicBilibili failed: ${e.message}")
                null
            }
        }
    }

    /**
     * 搜索B站视频，返回 (bvid, title) 列表（B站音乐播放的备选数据源）。
     * 与 searchVideoDetailed 相同的接口策略：all/v2 结构化解析，兼容旧 search/type。
     */
    private suspend fun searchBilibiliVideos(keyword: String): List<Pair<String, String>> {
        return try {
            val base = ConfigManager.getApiUrlSync(ConfigManager.ApiKey.BILIBILI_SEARCH)
            val isAllV2 = base.contains("search/all/v2")
            val searchUrl = if (isAllV2) {
                "${base}keyword=${URLEncoder.encode(keyword, "UTF-8")}&page=1&page_size=20"
            } else {
                "${base}search_type=video&keyword=${URLEncoder.encode(keyword, "UTF-8")}" +
                    "&page=1&page_size=8"
            }
            val searchBody = httpGet(
                searchUrl,
                mapOf(
                    "Referer" to "https://search.bilibili.com",
                    "User-Agent" to "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36"
                )
            )
            if (searchBody.isBlank()) return emptyList()

            if (isAllV2) {
                // all/v2：复用结构化解析器，保证 title/author/bvid 对齐（不与其它块错位）
                HtmlParsers.parseBilibiliSearchAllV2(searchBody).map { it.bvid to it.title }
            } else {
                // 旧接口：正则提取（结构扁平，title/bvid 顺序一致）
                val bvidRegex = Regex(""""bvid"\s*:\s*"(BV[A-Za-z0-9]+)"""")
                val titleRegex = Regex(""""title"\s*:\s*"((?:[^"\\]|\\.)*)"""")
                val bvids = bvidRegex.findAll(searchBody).map { it.groupValues[1] }.toList()
                val titles = titleRegex.findAll(searchBody).map {
                    it.groupValues[1]
                        .replace("<em class=\"keyword\">", "")
                        .replace("</em>", "")
                        .replace("\\\"", "\"")
                        .replace("\\/", "/")
                }.toList()
                val n = minOf(bvids.size, titles.size, 8)
                (0 until n).map { bvids[it] to titles[it] }
            }
        } catch (e: Exception) {
            Log.w(TAG, "searchBilibiliVideos failed: ${e.message}")
            emptyList()
        }
    }

    /**
     * 解析B站视频标题为 (歌名, 歌手)。
     * 兼容多种格式：
     *   "周杰伦 - 晴天" → (晴天, 周杰伦)
     *   "《晴天》周杰伦" → (晴天, 周杰伦)
     *   "周杰伦《晴天》" → (晴天, 周杰伦)
     *   "【周杰伦】晴天" → (晴天, 周杰伦)
     */
    private fun parseBiliTitle(rawTitle: String, query: String): Pair<String, String> {
        var t = rawTitle
            .replace(Regex("【[^】]*】"), "")
            .replace(Regex("\\[[^\\]]*\\]"), "")
            .replace(Regex("[(（][^)）]*[)）]"), "")
            .trim()

        // 优先提取《》中的内容作为歌名
        val bookMatch = Regex("《([^《》]+)》").find(t)
        if (bookMatch != null) {
            val songName = bookMatch.groupValues[1].trim()
            val artist = t.replace(bookMatch.value, "").trim()
                .replace(Regex("[-－—\\s]+"), "")
                .ifBlank { query }
            return songName to artist.ifBlank { "B站音乐" }
        }

        // 尝试 "歌手 - 歌名" / "歌名 - 歌手"
        val parts = t.split(Regex("\\s*[-－—]\\s*"), limit = 2)
        if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
            // 约定：B站音乐视频标题多为 "歌手 - 歌名"
            return parts[1].trim() to parts[0].trim()
        }

        // 兜底：整体作为歌名
        return t.ifBlank { query } to "B站音乐"
    }

    /**
     * 获取B站视频的 DASH 音频流URL。
     * @param bvid 视频BV号
     * @return 音频流URL，失败返回 null
     */
    private suspend fun getBilibiliAudioStream(bvid: String): String? {
        return withContext(Dispatchers.IO) {
            try {
                // P0-B（内置API迭代②）：view/playurl 免登录 buvid3 Cookie 防风控。
                // 机房同 IP 实测「无 Cookie → 412，带 buvid3 → 200」。spi 失败时 cookie
                // 为 null → 无 Cookie 直发（静默降级=现状语义）。搜索接口与音频 CDN
                // 不注入（不动已验证链路）。观测锚点 API_BILI_BUVID。
                val refererHeaders = mapOf("Referer" to "https://www.bilibili.com")
                // 🟡复审清理：闭包改用传入的 url 参数（BiliCookieProvider 内统一引用
                // ApiService.BILI_FINGER_SPI_URL），URL 单一事实源，本类不再散布字面量
                val cookie = BiliCookieProvider.getCookie { url ->
                    httpGet(url, refererHeaders)
                }
                val viewHeaders = cookie?.let {
                    refererHeaders + mapOf("Cookie" to it)
                } ?: refererHeaders

                // Step 1: 通过 bvid 获取 cid（view 无有效响应/风控页均提取不到 cid 时，
                // 强制刷新 buvid3 后重试一次——412 重试路径；仍失败按现状返回 null）
                val cidRegex = Regex(""""cid"\s*:\s*(\d+)""")
                val viewUrl = "${ConfigManager.getApiUrlSync(ConfigManager.ApiKey.BILIBILI_VIEW)}$bvid"
                var viewBody = httpGet(viewUrl, viewHeaders)
                var cidMatch = cidRegex.find(viewBody)
                if (cidMatch == null) {
                    Log.w(TAG, "API_BILI_BUVID result=refresh_retry reason=cid_extract_failed bvid=$bvid")
                    val freshCookie = BiliCookieProvider.getCookie(forceRefresh = true) { url ->
                        httpGet(url, refererHeaders)
                    }
                    viewBody = httpGet(viewUrl, freshCookie?.let {
                        refererHeaders + mapOf("Cookie" to it)
                    } ?: refererHeaders)
                    cidMatch = cidRegex.find(viewBody)
                }
                val cid = cidMatch?.groupValues?.get(1) ?: return@withContext null

                // Step 2: 获取播放地址（DASH 格式，P0-B：playurl 与 view 同口径注入 Cookie；
                // 若 Step 1 走了刷新路径，cookie 缓存已被 forceRefresh 更新，直接复用取新值）
                val playUrl = "${ConfigManager.getApiUrlSync(ConfigManager.ApiKey.BILIBILI_PLAYURL)}" +
                    "bvid=$bvid&cid=$cid&fnval=16&qn=16"
                val playCookie = BiliCookieProvider.getCookie { url ->
                    httpGet(url, refererHeaders)
                }
                val playBody = httpGet(playUrl, playCookie?.let {
                    refererHeaders + mapOf("Cookie" to it)
                } ?: refererHeaders)
                if (playBody.isBlank()) return@withContext null

                // 解析 DASH audio 列表，取最高码率
                val audioBlockRegex = Regex(""""audio"\s*:\s*\[(.*?)\]""", RegexOption.DOT_MATCHES_ALL)
                val audioBlock = audioBlockRegex.find(playBody)?.groupValues?.get(1)
                    ?: return@withContext null

                // 提取所有 baseUrl，并匹配 bandwidth 取最大
                val audioItemRegex = Regex("""\{[^{}]*"bandwidth"\s*:\s*(\d+)[^{}]*"baseUrl"\s*:\s*"([^"]+)"[^{}]*\}""")
                var bestUrl: String? = null
                var bestBand = -1L
                for (match in audioItemRegex.findAll(audioBlock)) {
                    val band = match.groupValues[1].toLongOrNull() ?: 0L
                    val url = match.groupValues[2]
                        .replace("\\/", "/")
                        .replace("\\u0026", "&")
                    if (band > bestBand) {
                        bestBand = band
                        bestUrl = url
                    }
                }
                bestUrl
            } catch (e: Exception) {
                Log.e(TAG, "getBilibiliAudioStream failed: ${e.message}")
                null
            }
        }
    }

    /**
     * 网易云音乐外链（兜底方案，部分歌曲受版权限制无法播放）。
     */
    private suspend fun searchMusicNetease(query: String): MusicInfo? {
        return withContext(Dispatchers.IO) {
            try {
                // P1-E（内置API迭代⑦）：limit 1→5 拉一批候选，交纯函数按版权标记选曲——
                // 优先 fee∈{0,8}（实测外链可播），跳过 fee==1/4（VIP/购买专辑，外链 302
                // 落 /404 HTML，MediaPlayer 必 onError）；无可播版权候选仍取响应首条
                // （现状语义不变，交播放层「一跳降级 B站」兜底）。
                // 解析下沉 [HtmlParsers.pickPreferredNeteaseSong]（结构化解析，可单测）。
                val url = "${ConfigManager.getApiUrlSync(ConfigManager.ApiKey.MUSIC_SEARCH)}" +
                    "s=${URLEncoder.encode(query, "UTF-8")}" +
                    "&type=1&limit=5&offset=0"
                val body = httpGet(url, mapOf("Referer" to "https://music.163.com"))
                if (body.isBlank()) return@withContext null

                val pick = HtmlParsers.pickPreferredNeteaseSong(body) ?: return@withContext null

                val playUrl = "${ConfigManager.getApiUrlSync(ConfigManager.ApiKey.MUSIC_PLAY)}${pick.id}.mp3"

                MusicInfo(
                    id = pick.id,
                    name = pick.name,
                    artist = pick.artist,
                    playUrl = playUrl,
                    headers = emptyMap()
                )
            } catch (e: Exception) {
                Log.e(TAG, "searchMusicNetease failed: ${e.message}")
                null
            }
        }
    }

    // ==================== 清唱取词（「用自己的声音唱歌」v2.4.0，方案 §6.2-3） ====================
    // 仅供 sing_song 点名模式使用：搜歌 → 按歌曲 id 抓 LRC 歌词原文。
    // 失败一律返回 null / 空（不抛异常），由 MainViewModel 的 4s 预算 + 即兴兜底链保证总时长有界。

    /**
     * 网易云搜索取首个匹配歌曲的结构化信息（id/name/artist，不构造播放 URL）。
     * 复用 [searchMusicNetease] 的 MUSIC_SEARCH 接口与正则解析口径（id/name/artistName），
     * 并补充 artists[0].name 兜底——部分响应变体无 artistName 顶层字段。
     * @return 搜索 miss / 网络失败返回 null
     */
    suspend fun searchNeteaseSong(query: String): NeteaseSong? {
        return withContext(Dispatchers.IO) {
            try {
                if (query.isBlank()) return@withContext null
                val url = "${ConfigManager.getApiUrlSync(ConfigManager.ApiKey.MUSIC_SEARCH)}" +
                    "s=${URLEncoder.encode(query, "UTF-8")}" +
                    "&type=1&limit=1&offset=0"
                val body = httpGet(url, mapOf("Referer" to "https://music.163.com"))
                if (body.isBlank()) return@withContext null

                // 与 searchMusicNetease 相同口径：首个 id 即歌曲 id，首个 name 即歌名
                val idMatch = Regex(""""id"\s*:\s*(\d+)""").find(body) ?: return@withContext null
                val nameMatch = Regex(""""name"\s*:\s*"((?:[^"\\]|\\.)*)"""").find(body)
                // 顶层 artistName 优先；缺省时兜底取 artists 数组首项的 name
                val artistMatch = Regex(""""artistName"\s*:\s*"([^"]+)"""").find(body)
                    ?: Regex(""""artists"\s*:\s*\[\s*\{[^{}]*?"name"\s*:\s*"([^"]+)"""").find(body)

                NeteaseSong(
                    id = idMatch.groupValues[1].toLong(),
                    name = nameMatch?.groupValues?.get(1)?.replace("\\\"", "\"") ?: query,
                    artist = artistMatch?.groupValues?.get(1) ?: "未知歌手"
                )
            } catch (e: Exception) {
                Log.e(TAG, "searchNeteaseSong failed: ${e.message}")
                null
            }
        }
    }

    /**
     * 按歌曲 id 抓取网易云 LRC 歌词原文（接口走 [ConfigManager.ApiKey.MUSIC_LYRIC] 可配置地址）。
     * 请求 lv=1（原词）+ kv=1（逐字），响应 JSON 的 nolyric/lrc.lyric 判定下沉
     * [LyricKit.extractLrcFromNeteaseJson]（纯函数可单测）。
     * @return 纯音乐 / 无词 / 网络失败 / 结构异常返回 null
     */
    suspend fun fetchLyrics(songId: Long): String? {
        return withContext(Dispatchers.IO) {
            try {
                val url = "${ConfigManager.getApiUrlSync(ConfigManager.ApiKey.MUSIC_LYRIC)}" +
                    "id=$songId&lv=1&kv=1"
                val body = httpGet(url, mapOf("Referer" to "https://music.163.com"))
                if (body.isBlank()) return@withContext null
                LyricKit.extractLrcFromNeteaseJson(body)
            } catch (e: Exception) {
                Log.e(TAG, "fetchLyrics failed: ${e.message}")
                null
            }
        }
    }
}

/**
 * 音乐信息数据类
 * @param headers 播放时需附加的 HTTP 请求头（如 B站音频流需要 Referer）
 */
data class MusicInfo(
    val id: Long,
    val name: String,
    val artist: String,
    val playUrl: String,
    val headers: Map<String, String> = emptyMap()
)

/**
 * 网易云歌曲结构化信息（清唱取词专用，方案 §6.2-3）。
 * 只含「搜到是哪首歌」，不含播放 URL——清唱不播原曲，播放链路仍归 play_music/MusicInfo。
 */
data class NeteaseSong(
    val id: Long,
    val name: String,
    val artist: String
)
