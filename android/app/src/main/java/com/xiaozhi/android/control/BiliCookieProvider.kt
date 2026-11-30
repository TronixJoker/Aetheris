package com.xiaozhi.android.control

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * B站免登录 Cookie（buvid3/buvid4）提供者（P0-B，内置API迭代②）。
 *
 * 背景：B站 `x/web-interface/view` 接口对无 Cookie 请求返回 412（风控），
 * 机房同 IP 实测「无 Cookie → 412，带 buvid3 → 200」。本类负责：
 * 1. 单飞（single-flight，Mutex 双检）调用免登录指纹接口
 *    `x/frontend/finger/spi`（实测 200，响应含 data.b_3/b_4）提取 Cookie；
 * 2. 进程内缓存 24h TTL；
 * 3. spi 拉取失败 → 返回 null（调用方静默降级为无 Cookie 直发 = 现状语义，
 *    仅打日志锚点，不阻塞播放链路）。
 *
 * 设计约束：
 * - 不持有 OkHttpClient——HTTP 获取经 [fetch] 闭包注入（复用 ApiService 全局
 *   client/请求头口径），本类保持零网络依赖，[extractCookieFromSpi] 为纯函数可单测；
 * - Cookie 仅注入 view/playurl 两接口，搜索接口与音频 CDN 不注入
 *   （不动已验证链路，见迭代方案 P0-B）。
 */
object BiliCookieProvider {
    private const val TAG = "BiliCookieProvider"

    /** 缓存 TTL：24h（方案口径） */
    private const val TTL_MS = 24 * 60 * 60 * 1000L

    @Volatile
    private var cachedCookie: String? = null

    @Volatile
    private var cachedAtElapsedMs = 0L

    /** 单飞互斥锁：并发首播时只允许一个协程真正请求 spi */
    private val mutex = Mutex()

    /**
     * 纯函数（可单测）：从 spi 响应 JSON 中提取 buvid3/buvid4 并拼接 Cookie 头。
     * 响应结构：`{"code":0,"data":{"b_3":"xxx","b_4":"yyy"},...}`
     * @return 形如 `buvid3=xxx; buvid4=yyy`；buvid3 缺失/为空返回 null
     */
    fun extractCookieFromSpi(body: String): String? {
        val b3 = Regex(""""b_3"\s*:\s*"([^"]+)"""")
            .find(body)?.groupValues?.get(1)?.trim()
            ?.takeIf { it.isNotBlank() } ?: return null
        val b4 = Regex(""""b_4"\s*:\s*"([^"]+)"""")
            .find(body)?.groupValues?.get(1)?.trim()
        return buildString {
            append("buvid3=").append(b3)
            if (!b4.isNullOrBlank()) append("; buvid4=").append(b4)
        }
    }

    /**
     * 获取 B站 Cookie 头值（suspend）。
     * @param forceRefresh 强制刷新（view 412 重试路径使用；忽略并重写缓存）
     * @param fetch HTTP 获取闭包（由 ApiService 注入 httpGet，保证全局 UA/头口径一致）
     * @return Cookie 头值；spi 失败/无字段返回 null（调用方静默降级为现状无 Cookie 直发）
     */
    suspend fun getCookie(
        forceRefresh: Boolean = false,
        fetch: suspend (String) -> String
    ): String? {
        // 快路径：缓存有效直接返回（volatile 读，免锁）
        cachedCookie?.takeIf { !forceRefresh && !isExpired() }?.let { return it }
        return mutex.withLock {
            // 双检：等锁期间其他协程可能已完成刷新
            cachedCookie?.takeIf { !forceRefresh && !isExpired() }?.let { return@withLock it }
            try {
                // 🟡复审清理（P0 批）：spi URL 收口为单一事实源——此前本类内硬编码字面量，
                // 与 ApiService.BILI_FINGER_SPI_URL 双处定义；现统一引用 ApiService 常量，
                // 端点变更只需改一处。
                val body = fetch(ApiService.BILI_FINGER_SPI_URL)
                val cookie = extractCookieFromSpi(body)
                if (cookie != null) {
                    cachedCookie = cookie
                    cachedAtElapsedMs = SystemClock.elapsedRealtime()
                    Log.i(TAG, "API_BILI_BUVID result=spi_ok")
                } else {
                    // 响应可达但无 b_3 字段：不写入缓存（下次调用重试），降级无 Cookie
                    Log.i(TAG, "API_BILI_BUVID result=spi_no_field")
                }
                cookie
            } catch (e: Exception) {
                // spi 网络失败：静默降级为现状语义（无 Cookie 直发），不阻塞播放链路
                Log.i(TAG, "API_BILI_BUVID result=spi_failed err=${e.message?.take(80)}")
                null
            }
        }
    }

    private fun isExpired(): Boolean =
        SystemClock.elapsedRealtime() - cachedAtElapsedMs >= TTL_MS
}
