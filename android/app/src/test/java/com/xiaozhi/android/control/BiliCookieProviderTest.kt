package com.xiaozhi.android.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BiliCookieProvider 纯函数单测（P0-B，内置API迭代②）。
 *
 * 覆盖 [BiliCookieProvider.extractCookieFromSpi]：spi 免登录指纹响应 → Cookie 头提取。
 * 该函数为纯字符串处理（无 Android 依赖），可在 JVM 直接测试；
 * getCookie 的单飞/TTL/降级逻辑依赖 SystemClock 与网络闭包，属真机验证范畴（锚点
 * API_BILI_BUVID），不在此覆盖。
 */
class BiliCookieProviderTest {

    @Test
    fun `spi响应b3b4均有时拼接完整Cookie头`() {
        // 依据巡检实测响应结构（data.b_3 / data.b_4）
        val body = """
            {"code":0,"message":"ok","data":{"b_3":"AB8A9C1B-8A0E-4C2D-9E3F-1234567890AB","b_4":"XYCD9876-5432-1ABC-DEF0-FEDCBA098765"}}
        """.trimIndent()
        val cookie = BiliCookieProvider.extractCookieFromSpi(body)
        assertEquals(
            "buvid3=AB8A9C1B-8A0E-4C2D-9E3F-1234567890AB; buvid4=XYCD9876-5432-1ABC-DEF0-FEDCBA098765",
            cookie
        )
    }

    @Test
    fun `spi响应仅有b3时只返回buvid3`() {
        val body = """{"code":0,"data":{"b_3":"ONLY-B3-VALUE","b_4":""}}"""
        val cookie = BiliCookieProvider.extractCookieFromSpi(body)
        assertEquals("buvid3=ONLY-B3-VALUE", cookie)
    }

    @Test
    fun `spi响应无b3字段返回null`() {
        assertNull(BiliCookieProvider.extractCookieFromSpi("""{"code":0,"data":{"b_4":"only-b4"}}"""))
        assertNull(BiliCookieProvider.extractCookieFromSpi("""{"code":-400,"message":"error"}"""))
    }

    @Test
    fun `spi响应b3为空串或畸形JSON返回null`() {
        assertNull(BiliCookieProvider.extractCookieFromSpi("""{"data":{"b_3":""}}"""))
        assertNull(BiliCookieProvider.extractCookieFromSpi("not a json"))
        assertNull(BiliCookieProvider.extractCookieFromSpi(""))
    }

    @Test
    fun `b3值含特殊字符时原样保留不转义`() {
        // buvid3 真实形态含 - 后缀 infoc 变体：值域由 spi 决定，不做二次加工
        val body = """{"data":{"b_3":"XUUID-test+slash/infoc"}}"""
        val cookie = BiliCookieProvider.extractCookieFromSpi(body)
        assertTrue("原样保留", cookie!!.startsWith("buvid3=XUUID-test+slash/infoc"))
    }
}
