package com.xiaozhi.android.control

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.net.URLEncoder

/**
 * 自定义 API 工具链（P1 修复①：customApis 接入 MCP 宣告与执行链）。
 *
 * 背景（根因报告 R1）：用户在 API 管理页添加的自定义 API 此前仅落盘 DataStore，
 * tools/list 不宣告、CommandExecutor 无执行分支，服务端 LLM 永远感知不到其存在。
 * 本类收口「宣告 schema 构建 + 执行请求构造」两条链路的纯逻辑，供 JVM 单测覆盖。
 *
 * 纯 Kotlin 设计：不含 Android 依赖，MainViewModel（宣告）与 CommandExecutor（执行）
 * 共用同一套 slug/URL 逻辑，保证「宣告的名字」与「执行时查找的名字」必然一致。
 */
object CustomApiTools {

    /** 自定义工具名前缀：tools/list 中所有动态注入的工具均以此为前缀，执行链据此分发。 */
    const val TOOL_NAME_PREFIX = "custom_"

    /** MCP 工具名全退化（名称无任何合法字符）时的 fallback。 */
    private const val SLUG_FALLBACK = "api"

    /** 自定义 API 响应体回灌播报的最大字符数（防超长响应挤爆 TTS 与 LLM 上下文）。 */
    const val MAX_RESULT_CHARS = 500

    /** 请求 URL 中的查询占位符：命中则整串替换为 URL 编码后的 query。 */
    const val QUERY_PLACEHOLDER = "{query}"

    /** 自定义 API 请求超时预算（秒）：connect / read，与 ApiService 客户端口径对齐。 */
    const val TIMEOUT_CONNECT_SECONDS = 5L
    const val TIMEOUT_READ_SECONDS = 8L

    /**
     * 缺陷 C 修复：执行侧响应体的内存限量读取上限（字节）。
     * OkHttp peekBody 最多缓冲该字节数进内存，防异常/恶意端点返回超大响应导致 OOM；
     * 读入后再由 [truncateResponse] 按 [MAX_RESULT_CHARS] 截断播报。
     */
    const val MAX_PEEK_BODY_BYTES = 256L * 1024L

    /**
     * 缺陷 B 修复：MCP 工具名总长上限（字符）。
     * MCP 服务端常见校验口径为 name ≤ 64，宣告超长可能被拒；slug 生成与去重后缀
     * 叠加均须保证最终工具名不超过该值。
     */
    const val MAX_TOOL_NAME_LENGTH = 64

    /** slug 主体（不含 custom_ 前缀）的最大长度，保证裸 slug 总长 ≤ [MAX_TOOL_NAME_LENGTH]。 */
    private const val SLUG_BODY_MAX = MAX_TOOL_NAME_LENGTH - TOOL_NAME_PREFIX.length

    /** 宣告/执行共用的最小数据源（脱离 ConfigManager 嵌套类，纯 JVM 可测）。 */
    data class CustomApiSource(val name: String, val url: String)

    /**
     * 工具名 slug 规范化：仅保留 [A-Za-z0-9]，其余字符（含中文/空格/符号）转下划线；
     * 合并连续下划线、去首尾下划线、统一小写后拼 [TOOL_NAME_PREFIX]。
     * 名称不含任何合法字符（如纯中文「天气」）时退化为 `custom_api`。
     * 缺陷 B 修复：主体超长时截断，保证裸 slug 总长 ≤ [MAX_TOOL_NAME_LENGTH]
     * （截断可能切断在合并后的单个下划线上，故截断后再次去尾部下划线；
     * 合并阶段已保证无连续下划线、且截断保留的首字符必为合法字符，不会截成空串）。
     * 语义路由由 description（含用户原始名称）承担，工具名仅作通道标识。
     */
    fun toSlug(name: String): String {
        val cleaned = name.trim()
            .map { c -> if (c.isLetterOrDigit() && c.code < 128) c.lowercaseChar() else '_' }
            .joinToString("")
            .replace(Regex("_{2,}"), "_")
            .trim('_')
            .take(SLUG_BODY_MAX)
            .trimEnd('_')
        return TOOL_NAME_PREFIX + cleaned.ifEmpty { SLUG_FALLBACK }
    }

    /**
     * 去重序号 slug：裸 slug 追加 `_<seq>` 后缀（缺陷 A：与 [buildToolEntries]/[findBySlug]
     * 的去重演算共用，保证执行侧反查口径与宣告侧完全一致）。
     * 缺陷 B：叠加后缀若超出 [MAX_TOOL_NAME_LENGTH]，先截断裸 slug 再拼后缀，
     * 保证「截断 + 去重」复合场景下最终工具名仍不超限。
     */
    private fun dedupSlug(baseSlug: String, seq: Int): String {
        val suffix = "_$seq"
        return if (baseSlug.length + suffix.length > MAX_TOOL_NAME_LENGTH) {
            baseSlug.take(MAX_TOOL_NAME_LENGTH - suffix.length).trimEnd('_') + suffix
        } else {
            baseSlug + suffix
        }
    }

    /**
     * slug 分配演算（缺陷 A 核心收口）：按宣告顺序为每条合法配置分配最终工具名——
     * 裸 slug 冲突者依次追加 `_2`、`_3` 序号（叠加后超限时先截断裸 slug）。
     *
     * 宣告（[buildToolEntries]）与执行反查（[findBySlug]）共用本函数，
     * 使「宣告名 → 配置」映射成为同一份确定性演算的产物：
     * 只要配置列表与宣告时一致，执行侧必然能还原宣告侧分配结果，
     * 从构造上保证不变量「宣告过的工具一定找得到」（含重名 _2/_3 与超长截断复合场景）。
     *
     * @return (配置, 最终工具名) 有序对列表；非法 URL 条目不参与分配（不宣告，亦不可被调用）
     */
    private fun assignSlugs(apis: List<CustomApiSource>): List<Pair<CustomApiSource, String>> {
        val usedSlugs = HashSet<String>()
        val result = ArrayList<Pair<CustomApiSource, String>>()
        for (api in apis) {
            if (!isSupportedUrl(api.url)) continue

            // slug 去重：首个条目保持裸 slug，冲突者追加序号（序号在 usedSlugs 中未占用为止）
            var slug = toSlug(api.name)
            var seq = 2
            while (!usedSlugs.add(slug)) {
                slug = dedupSlug(toSlug(api.name), seq)
                seq++
            }
            result.add(api to slug)
        }
        return result
    }

    /**
     * URL 合法性校验：仅放行 http/https。
     * 非法 URL（空串/无 scheme/其他协议）的条目不宣告——避免 LLM 调用一个必然失败的工具。
     */
    fun isSupportedUrl(url: String): Boolean {
        val u = url.trim()
        return u.startsWith("http://") || u.startsWith("https://")
    }

    /**
     * 构建自定义 API 的 MCP 工具宣告条目（追加在 tools/list 静态 18 工具之后）。
     *
     * 规则：
     * - 非法 URL 条目直接过滤（不宣告）；
     * - slug 冲突去重：同 slug 的后续条目追加 `_2`、`_3` 序号后缀；
     * - description 携带用户原始名称（LLM 语义路由的主要依据）并约束「内置工具优先」，
     *   降低与 get_weather/search 等内置工具的误路由概率；
     * - inputSchema 提供可选 `query` 参数（required 为空，与 sing_song 口径一致）。
     *
     * @return 按传入顺序生成的 JsonObject 条目列表（可直接 add 进 tools 数组）
     */
    fun buildToolEntries(apis: List<CustomApiSource>): List<JsonObject> {
        // 缺陷 A：去重演算收口到 assignSlugs，与 findBySlug 共用同一份「配置 → 最终工具名」分配
        return assignSlugs(apis).map { (api, slug) ->
            val desc = "【自定义接口「${api.name}」】用户自行配置的自定义 API。当用户的请求明确指向" +
                "「${api.name}」（内置工具无法满足该请求）时调用，将向用户配置的地址发起请求并播报返回内容。" +
                "Args: `query` - 请求参数（可选，将拼接到接口地址中）"
            buildJsonObject {
                put("name", slug)
                put("description", desc)
                put("inputSchema", buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("query", buildJsonObject {
                            put("type", "string")
                            put("description", "请求参数，可选")
                        })
                    })
                    put("required", buildJsonArray { })
                })
            }
        }
    }

    /**
     * 按 slug（tools/call 下发的工具名）查找对应的自定义 API 配置。
     * 缺陷 A 修复：复用与 [buildToolEntries] 完全相同的 [assignSlugs] 演算反查，
     * 重名条目的 `_2`/`_3` 序号宣告名（含超长截断复合场景）同样能定位到对应配置，
     * 保证宣告过的工具一定找得到；未宣告（非法 URL）的条目天然不会被调用。
     */
    fun findBySlug(apis: List<CustomApiSource>, toolName: String): CustomApiSource? {
        return assignSlugs(apis).firstOrNull { it.second == toolName }?.first
    }

    /**
     * 构造实际请求 URL：
     * - URL 含 [QUERY_PLACEHOLDER]：替换为 URL 编码后的 query（编码空格为 +，表单口径）；
     * - 无占位符：query 非空时追加 query 参数（已有 `?` 用 `&` 衔接，否则新开 `?`），
     *   query 空白则原样返回（用户配置的地址可能本身不带参数）。
     */
    fun buildRequestUrl(url: String, query: String): String {
        val q = query.trim()
        return if (url.contains(QUERY_PLACEHOLDER)) {
            url.replace(QUERY_PLACEHOLDER, URLEncoder.encode(q, "UTF-8"))
        } else if (q.isNotEmpty()) {
            val encoded = URLEncoder.encode(q, "UTF-8")
            if (url.contains('?')) "$url&query=$encoded" else "$url?query=$encoded"
        } else {
            url
        }
    }

    /**
     * 响应体截断：超过 [MAX_RESULT_CHARS] 字符时截取前 [MAX_RESULT_CHARS] 字符
     * 并附加截断提示，防超长响应撑爆语音播报与 LLM 上下文。
     */
    fun truncateResponse(body: String): String {
        if (body.length <= MAX_RESULT_CHARS) return body
        return body.take(MAX_RESULT_CHARS) + "…（内容过长已截断）"
    }
}
