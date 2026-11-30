package com.xiaozhi.android.control

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自定义 API 工具链单元测试（P1 修复①②配套，任务⑥：覆盖注入/执行/边界）。
 * JVM 纯逻辑测试，无 Android 依赖——被测对象 CustomApiTools 为纯 Kotlin object。
 *
 * 覆盖面：
 * - 注入（①）：tools/list 宣告条目生成（空列表 / 正常 / schema 规范性 / 重名去重 / 非法 URL 过滤
 *   / 64 字符截断 / 截断与序号叠加）
 * - 执行（②）：请求 URL 构造（{query} 占位符 / 参数追加）与响应截断；
 *   slug 反查一致性（裸名 / 重名 _2/_3 序号宣告名 / 名称自带序号叠加 / 超长截断复合场景）
 * - 边界：空白名称、纯中文名称、空 query、恰在截断阈值上等
 */
class CustomApiToolsTest {

    private fun src(name: String, url: String) = CustomApiTools.CustomApiSource(name, url)

    // ==================== ① 注入：slug 规范化 ====================

    @Test
    fun `slug_英文与空格转下划线并小写`() {
        assertEquals("custom_weather_api", CustomApiTools.toSlug("Weather API"))
        assertEquals("custom_abc_123", CustomApiTools.toSlug("abc-123"))
    }

    @Test
    fun `slug_连续非法字符合并为一个下划线`() {
        assertEquals("custom_a_b", CustomApiTools.toSlug("a!!!___b"))
    }

    @Test
    fun `slug_纯中文名称退化为fallback`() {
        // 中文名称 slug 化后无任何合法字符 → fallback "api"，
        // 语义路由由 description 中的原始名称承担（见 buildToolEntries 测试）
        assertEquals("custom_api", CustomApiTools.toSlug("天气查询"))
        assertEquals("custom_api", CustomApiTools.toSlug(""))
        assertEquals("custom_api", CustomApiTools.toSlug("   "))
        assertEquals("custom_api", CustomApiTools.toSlug("!!!"))
    }

    @Test
    fun `slug_超长名称截断至64字符内`() {
        // 缺陷 B 修复验证：MCP 服务端常见校验口径 name ≤ 64，超长名称必须截断
        assertEquals("custom_" + "x".repeat(57), CustomApiTools.toSlug("x".repeat(80)))
        assertTrue(
            "slug 应 ≤ 64 字符",
            CustomApiTools.toSlug("x".repeat(80)).length <= CustomApiTools.MAX_TOOL_NAME_LENGTH
        )
        // 未超长名称不受影响（56 字符主体 + 前缀 = 63 < 64）
        assertEquals("custom_" + "x".repeat(56), CustomApiTools.toSlug("x".repeat(56)))
        // 截断恰好切断在分隔下划线上时，截断后去掉悬挂下划线（不留尾部 _）
        assertEquals("custom_ab_" + "a".repeat(53), CustomApiTools.toSlug("ab " + "a".repeat(53) + " cb"))
    }

    // ==================== ① 注入：URL 合法性过滤 ====================

    @Test
    fun `isSupportedUrl_仅放行http与https`() {
        assertTrue(CustomApiTools.isSupportedUrl("https://api.example.com/q"))
        assertTrue(CustomApiTools.isSupportedUrl("http://api.example.com/q"))
        assertFalse(CustomApiTools.isSupportedUrl("ftp://api.example.com"))
        assertFalse(CustomApiTools.isSupportedUrl("www.example.com"))
        assertFalse(CustomApiTools.isSupportedUrl(""))
        // trim 语义：首尾空白放行（ConfigManager.addCustomApi 落盘前已 trim，此为宽容兜底）
        assertTrue(CustomApiTools.isSupportedUrl("  https://ok.com  "))
    }

    @Test
    fun `注入_空列表产出空条目`() {
        // 边界：用户未配置任何自定义 API → 不追加任何工具（与修复前行为一致）
        assertTrue(CustomApiTools.buildToolEntries(emptyList()).isEmpty())
    }

    @Test
    fun `注入_非法URL条目被过滤`() {
        val entries = CustomApiTools.buildToolEntries(
            listOf(src("合法", "https://ok.com"), src("非法", "ftp://bad.com"))
        )
        assertEquals("合法 URL 应产出条目、非法 URL 应被过滤", 1, entries.size)
        assertEquals("custom_api", entries[0]["name"]?.jsonPrimitive?.content)
    }

    @Test
    fun `注入_条目schema规范性`() {
        val entries = CustomApiTools.buildToolEntries(
            listOf(src("Music Finder", "https://api.example.com/search?q={query}"))
        )
        assertEquals(1, entries.size)
        val entry = entries[0]
        assertEquals("custom_music_finder", entry["name"]?.jsonPrimitive?.content)
        // description 必须携带用户原始名称（LLM 语义路由的主要依据）
        val desc = entry["description"]?.jsonPrimitive?.content ?: ""
        assertTrue("description 应包含原始名称", desc.contains("Music Finder"))
        assertTrue("description 应声明自定义接口语义", desc.contains("自定义接口"))
        // inputSchema：type=object、可选 query 参数、required 为空
        val schema = entry["inputSchema"]?.jsonObject
        assertEquals("object", schema?.get("type")?.jsonPrimitive?.content)
        val props = schema?.get("properties")?.jsonObject
        assertEquals("string", props?.get("query")?.jsonObject?.get("type")?.jsonPrimitive?.content)
        val required = schema?.get("required")
        assertTrue("required 应为空数组", required is kotlinx.serialization.json.JsonArray && required.isEmpty())
    }

    @Test
    fun `注入_重名条目slug去重加序号`() {
        val entries = CustomApiTools.buildToolEntries(
            listOf(src("Music Player", "https://a.com/1"), src("Music Player", "https://b.com/2"))
        )
        assertEquals(2, entries.size)
        assertEquals("custom_music_player", entries[0]["name"]?.jsonPrimitive?.content)
        assertEquals("custom_music_player_2", entries[1]["name"]?.jsonPrimitive?.content)
    }

    @Test
    fun `注入_多个纯中文名依次编号`() {
        val entries = CustomApiTools.buildToolEntries(
            listOf(src("天气", "https://a.com"), src("天气", "https://b.com"))
        )
        assertEquals(2, entries.size)
        assertEquals("custom_api", entries[0]["name"]?.jsonPrimitive?.content)
        assertEquals("custom_api_2", entries[1]["name"]?.jsonPrimitive?.content)
        // 中文名保留在 description，供 LLM 区分两个同名接口
        assertTrue(
            (entries[0]["description"]?.jsonPrimitive?.content ?: "").contains("天气")
        )
    }

    @Test
    fun `注入_超长重名条目截断加序号仍不超64`() {
        // 缺陷 B 复合场景：截断与 _2 去重后缀叠加，最终工具名仍不得超限
        val longName = "x".repeat(80)
        val entries = CustomApiTools.buildToolEntries(
            listOf(src(longName, "https://a.com"), src(longName, "https://b.com"))
        )
        assertEquals(2, entries.size)
        val n0 = entries[0]["name"]?.jsonPrimitive?.content ?: ""
        val n1 = entries[1]["name"]?.jsonPrimitive?.content ?: ""
        assertEquals("custom_" + "x".repeat(57), n0)
        assertTrue("序号条目应 ≤ 64 字符（实际 ${n1.length}）", n1.length <= CustomApiTools.MAX_TOOL_NAME_LENGTH)
        assertEquals("custom_" + "x".repeat(55) + "_2", n1)
    }

    // ==================== ② 执行：slug 反查一致性 ====================

    @Test
    fun `执行_按宣告名反查配置`() {
        // 宣告与执行共用同一 toSlug 函数，保证「宣告过的名字一定找得到」
        val apis = listOf(src("Music Player", "https://a.com"))
        assertEquals("https://a.com", CustomApiTools.findBySlug(apis, "custom_music_player")?.url)
    }

    @Test
    fun `执行_未宣告名返回null`() {
        val apis = listOf(src("Music Player", "https://a.com"))
        assertNull(CustomApiTools.findBySlug(apis, "custom_not_exist"))
        assertNull(CustomApiTools.findBySlug(emptyList(), "custom_music_player"))
    }

    @Test
    fun `执行_同名多配置时反查首个（与宣告顺序一致）`() {
        val apis = listOf(src("Music Player", "https://a.com"), src("Music Player", "https://b.com"))
        // 裸 slug 无冲突时保持裸名并指向首条配置；宣告与执行反查共用同一 assignSlugs 演算
        assertEquals("https://a.com", CustomApiTools.findBySlug(apis, "custom_music_player")?.url)
    }

    @Test
    fun `执行_重名序号宣告名反查对应配置`() {
        // 缺陷 A 修复验证：宣告侧对重名条目生成 custom_x_2/_3 序号宣告，服务端会调用这些
        // 已宣告名——执行侧必须能反查到对应配置（原 toSlug 裸匹配实现此处必 config_missing）
        val apis = listOf(
            src("Music Player", "https://a.com"),
            src("Music Player", "https://b.com"),
            src("Music Player", "https://c.com")
        )
        assertEquals("https://b.com", CustomApiTools.findBySlug(apis, "custom_music_player_2")?.url)
        assertEquals("https://c.com", CustomApiTools.findBySlug(apis, "custom_music_player_3")?.url)
    }

    @Test
    fun `执行_名称自带序号与去重序号叠加时按同一演算反查`() {
        // 边界：配置名本身以数字结尾（裸 slug 恰为 custom_x_2）与重名去重序号叠加时，
        // 宣告侧 usedSlugs 顺延出 custom_x_2_2；执行侧复用同一演算，反查必然一致
        val apis = listOf(
            src("Music Player", "https://a.com"),
            src("Music Player", "https://b.com"),
            src("Music Player 2", "https://c.com")
        )
        val entries = CustomApiTools.buildToolEntries(apis)
        assertEquals("custom_music_player", entries[0]["name"]?.jsonPrimitive?.content)
        assertEquals("custom_music_player_2", entries[1]["name"]?.jsonPrimitive?.content)
        assertEquals("custom_music_player_2_2", entries[2]["name"]?.jsonPrimitive?.content)
        assertEquals("https://b.com", CustomApiTools.findBySlug(apis, "custom_music_player_2")?.url)
        assertEquals("https://c.com", CustomApiTools.findBySlug(apis, "custom_music_player_2_2")?.url)
    }

    @Test
    fun `执行_超长重名条目按宣告名反查`() {
        // 缺陷 A×B 复合场景：超长重名条目的宣告名（截断 + _2）执行侧必须能反查到对应配置，
        // 以宣告侧产物为输入直接验证不变量「宣告过的工具一定找得到」
        val longName = "x".repeat(80)
        val apis = listOf(src(longName, "https://a.com"), src(longName, "https://b.com"))
        val entries = CustomApiTools.buildToolEntries(apis)
        val declared0 = entries[0]["name"]?.jsonPrimitive?.content ?: ""
        val declared1 = entries[1]["name"]?.jsonPrimitive?.content ?: ""
        assertEquals("https://a.com", CustomApiTools.findBySlug(apis, declared0)?.url)
        assertEquals("https://b.com", CustomApiTools.findBySlug(apis, declared1)?.url)
    }

    // ==================== ② 执行：请求 URL 构造 ====================

    @Test
    fun `请求构造_占位符替换为URL编码query`() {
        val url = CustomApiTools.buildRequestUrl("https://a.com/search?kw={query}", "周杰伦 晴天")
        assertTrue("占位符应被替换", url.startsWith("https://a.com/search?kw="))
        assertFalse("query 已编码，不应含原始空格", url.contains(" 周杰伦"))
        assertTrue(url != "https://a.com/search?kw={query}")
    }

    @Test
    fun `请求构造_无占位符且URL已带问号时追加参数`() {
        val url = CustomApiTools.buildRequestUrl("https://a.com/api?q=1", "hello")
        assertEquals("https://a.com/api?q=1&query=hello", url)
    }

    @Test
    fun `请求构造_无占位符且URL无问号时新开参数`() {
        val url = CustomApiTools.buildRequestUrl("https://a.com/api", "hello")
        assertEquals("https://a.com/api?query=hello", url)
    }

    @Test
    fun `请求构造_空query时保持原URL`() {
        // 边界：LLM 未下发 query 参数 → 不追加空参数（保留用户配置的原始地址）
        assertEquals("https://a.com/api", CustomApiTools.buildRequestUrl("https://a.com/api", ""))
        assertEquals("https://a.com/api", CustomApiTools.buildRequestUrl("https://a.com/api", "   "))
    }

    @Test
    fun `请求构造_占位符且空query时替换为空串`() {
        assertEquals("https://a.com/search?kw=", CustomApiTools.buildRequestUrl("https://a.com/search?kw={query}", ""))
    }

    // ==================== ② 执行：响应截断 ====================

    @Test
    fun `截断_恰好阈值不截断`() {
        val body = "x".repeat(CustomApiTools.MAX_RESULT_CHARS)
        assertEquals(body, CustomApiTools.truncateResponse(body))
    }

    @Test
    fun `截断_超阈值截断并带提示`() {
        val body = "a".repeat(CustomApiTools.MAX_RESULT_CHARS + 100)
        val out = CustomApiTools.truncateResponse(body)
        assertTrue(out.startsWith("a".repeat(CustomApiTools.MAX_RESULT_CHARS)))
        assertTrue(out.contains("已截断"))
    }

    @Test
    fun `截断_空串原样返回`() {
        assertEquals("", CustomApiTools.truncateResponse(""))
    }
}
