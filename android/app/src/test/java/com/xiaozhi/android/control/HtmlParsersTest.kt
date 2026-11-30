package com.xiaozhi.android.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 搜索/视频解析器单元测试（JVM 纯逻辑，无 Android 依赖）。
 * 覆盖本次修复的两个核心解析路径：
 * - 必应中国搜索结果解析（新增的国内可达主搜索源）
 * - B 站视频搜索结果解析（含 bvid 提取，供视频播放界面使用）
 */
class HtmlParsersTest {

    // ==================== 必应搜索解析 ====================

    @Test
    fun `必应正常结果解析出标题和摘要`() {
        val html = """
            <html><body><ol id="b_results">
            <li class="b_algo"><h2><a href="https://example.com/1">人工智能的发展历史</a></h2>
                <div class="b_caption"><p>人工智能是计算机科学的一个分支，它企图了解智能的实质。</p></div></li>
            <li class="b_algo"><h2><a href="https://example.com/2">机器学习入门教程</a></h2>
                <div class="b_caption"><p>机器学习是人工智能的核心研究领域之一。</p></div></li>
            </ol></body></html>
        """.trimIndent()

        val result = HtmlParsers.parseBingResults(html)
        assertTrue("应包含第一条标题", result.contains("人工智能的发展历史"))
        assertTrue("应包含第一条摘要", result.contains("人工智能是计算机科学"))
        assertTrue("应包含第二条标题", result.contains("机器学习入门教程"))
    }

    @Test
    fun `必应无结果返回空串`() {
        val html = "<html><body><div>没有匹配的结果</div></body></html>"
        assertEquals("", HtmlParsers.parseBingResults(html))
    }

    @Test
    fun `必应空HTML返回空串`() {
        assertEquals("", HtmlParsers.parseBingResults(""))
    }

    @Test
    fun `必应短标题被过滤`() {
        // 标题 < 4 字符的条目应被跳过（垃圾结果过滤）
        val html = """
            <html><body><ol>
            <li class="b_algo"><h2><a href="#">ab</a></h2><div class="b_caption"><p>摘要内容</p></div></li>
            <li class="b_algo"><h2><a href="#">正常长度标题</a></h2><div class="b_caption"><p>正常摘要</p></div></li>
            </ol></body></html>
        """.trimIndent()
        val result = HtmlParsers.parseBingResults(html)
        assertTrue("短标题应被过滤", !result.contains("ab："))
        assertTrue("正常标题保留", result.contains("正常长度标题"))
    }

    @Test
    fun `必应超过5条只取前5条`() {
        val items = (1..8).joinToString("") { i ->
            """<li class="b_algo"><h2><a href="#">搜索结果标题第${i}条</a></h2></li>"""
        }
        val html = "<html><body><ol>$items</ol></body></html>"
        val result = HtmlParsers.parseBingResults(html)
        assertTrue("第1条在", result.contains("第1条"))
        assertTrue("第5条在", result.contains("第5条"))
        assertTrue("第6条应被截断", !result.contains("第6条"))
    }

    // ==================== B 站视频解析 ====================

    @Test
    fun `B站正常结果解析出标题UP主和bvid`() {
        // 模拟 B 站搜索 API 返回结构（data.result 数组）
        val body = """
            {"code":0,"message":"ok","data":{"result":[
            {"title":"三体动画全集","author":"艺画开天","bvid":"BV1xx411c7mD","play":12000000},
            {"title":"<em class=\"keyword\">流浪地球</em>解说","author":"电影笔记","bvid":"BV2yy411d8nE","play":5000000}
            ]}}
        """.trimIndent()

        val items = HtmlParsers.parseBilibiliResults(body)
        assertEquals(2, items.size)
        assertEquals("三体动画全集", items[0].title)
        assertEquals("艺画开天", items[0].author)
        assertEquals("BV1xx411c7mD", items[0].bvid)
        // <em> 高亮标签应被清除
        assertEquals("流浪地球解说", items[1].title)
        assertEquals("BV2yy411d8nE", items[1].bvid)
    }

    @Test
    fun `B站无bvid条目被过滤`() {
        val body = """
            {"data":{"result":[
            {"title":"有bvid的视频","author":"UP1","bvid":"BV1ab411c7mD"},
            {"title":"没有bvid的视频","author":"UP2"}
            ]}}
        """.trimIndent()
        val items = HtmlParsers.parseBilibiliResults(body)
        assertEquals(1, items.size)
        assertEquals("有bvid的视频", items[0].title)
    }

    @Test
    fun `B站空返回空列表`() {
        assertTrue(HtmlParsers.parseBilibiliResults("").isEmpty())
        assertTrue(HtmlParsers.parseBilibiliResults("""{"code":-400,"message":"error"}""").isEmpty())
    }

    @Test
    fun `B站超过5条只取前5条`() {
        val results = (1..8).joinToString(",") { i ->
            """{"title":"视频标题${i}","author":"UP${i}","bvid":"BV${i}xxxx411c7mD"}"""
        }
        val body = """{"data":{"result":[$results]}}"""
        val items = HtmlParsers.parseBilibiliResults(body)
        assertEquals(5, items.size)
        assertEquals("视频标题1", items[0].title)
        assertEquals("视频标题5", items[4].title)
    }

    @Test
    fun `B站标题内引号转义正确还原`() {
        val body = """
            {"data":{"result":[
            {"title":"所谓的\"绝绝子\"是什么意思","author":"科普君","bvid":"BV1qQ4y1B7mE"}
            ]}}
        """.trimIndent()
        val items = HtmlParsers.parseBilibiliResults(body)
        assertEquals(1, items.size)
        assertTrue("转义引号应还原", items[0].title.contains("\"绝绝子\""))
    }

    // ==================== B站 search/all/v2 结构化解析 ====================

    @Test
    fun `all-v2 仅提取video块且与非视频块不错位`() {
        // 模拟真实响应：video 块之前存在 tips / bili_user 等块（含 title/author 字段）
        val body = """
            {"code":0,"message":"OK","data":{"result":[
              {"result_type":"tips","data":[{"title":"这是搜索提示不是视频","author":"提示块"}]},
              {"result_type":"bili_user","data":[{"title":"UP主主页","author":"某UP主","mid":123}]},
              {"result_type":"video","data":[
                 {"title":"<em class=\"keyword\">流浪地球</em>&amp;花絮","author":"染柒影视","bvid":"BV1VtRqBwEfv"},
                 {"title":"刘慈欣原著授权 预告片","author":"流浪地球望日","bvid":"BV1tSYx66EvP"}
              ]},
              {"result_type":"video","data":[
                 {"title":"一口气看完流浪地球","author":"军师姜伯约","bvid":"BV11P411R7vz"}
              ]}
            ]}}
        """.trimIndent()
        val items = HtmlParsers.parseBilibiliSearchAllV2(body)
        assertEquals(3, items.size)
        assertEquals("流浪地球&花絮", items[0].title)   // 高亮标签与 HTML 实体均应清理
        assertEquals("BV1VtRqBwEfv", items[0].bvid)
        assertEquals("流浪地球望日", items[1].author)
        assertEquals("BV11P411R7vz", items[2].bvid)
    }

    @Test
    fun `all-v2 超过5条只取前5条`() {
        val videos = (1..8).joinToString(",") { i ->
            """{"title":"视频标题$i","author":"UP$i","bvid":"BV${i}xxxx411c7mD"}"""
        }
        val body = """{"data":{"result":[{"result_type":"video","data":[$videos]}]}}"""
        val items = HtmlParsers.parseBilibiliSearchAllV2(body)
        assertEquals(5, items.size)
        assertEquals("视频标题1", items[0].title)
        assertEquals("视频标题5", items[4].title)
    }

    @Test
    fun `all-v2 无video块或非法JSON返回空列表`() {
        assertTrue(HtmlParsers.parseBilibiliSearchAllV2(
            """{"data":{"result":[{"result_type":"tips","data":[]}]}}"""
        ).isEmpty())
        assertTrue(HtmlParsers.parseBilibiliSearchAllV2("not a json").isEmpty())
        assertTrue(HtmlParsers.parseBilibiliSearchAllV2("").isEmpty())
    }

    // ==================== P1-C：必应新闻解析（内置API迭代③） ====================

    @Test
    fun `必应新闻正常卡片解析出标题`() {
        val html = """
            <html><body>
            <div class="newsitem"><a class="title" href="#">神舟十九号乘组平安抵达空间站</a></div>
            <div class="newsitem"><a class="title" href="#">国产大飞机完成首航验证</a></div>
            </body></html>
        """.trimIndent()
        val titles = HtmlParsers.parseBingNewsResults(html)
        assertEquals(2, titles.size)
        assertEquals("神舟十九号乘组平安抵达空间站", titles[0])
        assertEquals("国产大飞机完成首航验证", titles[1])
    }

    @Test
    fun `必应新闻备用选择器生效`() {
        // 必应改版/移动端变体：.news-card .title 结构
        val html = """
            <html><body>
            <div class="news-card"><div class="title">全球气候峰会达成新共识</div></div>
            </body></html>
        """.trimIndent()
        val titles = HtmlParsers.parseBingNewsResults(html)
        assertEquals(1, titles.size)
        assertEquals("全球气候峰会达成新共识", titles[0])
    }

    @Test
    fun `必应新闻短标题与重复标题被过滤`() {
        val html = """
            <html><body>
            <div class="newsitem"><a class="title" href="#">短</a></div>
            <div class="newsitem"><a class="title" href="#">重复的新闻标题示例</a></div>
            <div class="newsitem"><a class="title" href="#">重复的新闻标题示例</a></div>
            <div class="newsitem"><a class="title" href="#">另一条不同的新闻标题内容</a></div>
            </body></html>
        """.trimIndent()
        val titles = HtmlParsers.parseBingNewsResults(html)
        assertEquals(2, titles.size)
        assertEquals("重复的新闻标题示例", titles[0])
        assertEquals("另一条不同的新闻标题内容", titles[1])
    }

    @Test
    fun `必应新闻风控首页与空HTML返回空列表`() {
        // 机房 302 落首页的形态：无 newsitem 卡片 → 空列表（调用方回落兜底文案）
        assertTrue(HtmlParsers.parseBingNewsResults("<html><body><a href=\"/\">必应首页</a></body></html>").isEmpty())
        assertTrue(HtmlParsers.parseBingNewsResults("").isEmpty())
        assertTrue(HtmlParsers.parseBingNewsResults("Object moved").isEmpty())
    }

    @Test
    fun `必应新闻超过5条只取前5条`() {
        val items = (1..8).joinToString("") { i ->
            """<div class="newsitem"><a class="title" href="#">新闻标题第${i}条内容</a></div>"""
        }
        val titles = HtmlParsers.parseBingNewsResults("<html><body>$items</body></html>")
        assertEquals(5, titles.size)
        assertEquals("新闻标题第1条内容", titles[0])
        assertEquals("新闻标题第5条内容", titles[4])
    }

    // ==================== P1-D：腾讯行情解析（内置API迭代④） ====================

    @Test
    fun `腾讯行情正常行解析出名称代码现价涨跌`() {
        // 2026-11-26 机房实测真身响应（GBK 由 OkHttp 按响应头解码后形态）
        val line = """v_sh600000="1~浦发银行~600000~10.72~10.67~10.68~526041~269863~256178~0.00~0~0.00~0~0.00~0~0.00~0~0.00~0~10.72~814~0.00~0~0.00~0~0.00~0~0.00~0~~20261126151311~0.05~0.47~10.72~10.53~10.72/526041/560353213~526041~56035~0.16~6.90~~10.72~10.53~1.78~3570.39~3570.39~0.47~11.74~9.60~0.67~-814~10.65~6.60";"""
        val result = HtmlParsers.parseTencentStockLine(line)
        assertTrue("应解析成功", result != null)
        assertTrue("名称+代码", result!!.contains("浦发银行(600000)"))
        assertTrue("现价", result.contains("最新价：10.72"))
        assertTrue("涨跌额(涨跌%)", result.contains("0.05(0.47%)"))
    }

    @Test
    fun `腾讯行情下跌为负值原样保留`() {
        val line = """v_sz000001="1~平安银行~000001~12.30~12.42~12.40~1~2~3~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~0~20261126151311~-0.12~-0.97~12.42~12.28~x~1~1~1~1~1~1~12.42~12.28~1~1~1~1~1~1~1~1";"""
        val result = HtmlParsers.parseTencentStockLine(line)
        assertTrue("跌为负值", result!!.contains("-0.12(-0.97%)"))
    }

    @Test
    fun `腾讯行情字段不足或空内容返回null`() {
        assertTrue(HtmlParsers.parseTencentStockLine("v_sh600000=\"1~只有两段\"") == null)
        assertTrue(HtmlParsers.parseTencentStockLine("v_sh600000=\"\"") == null)
        assertTrue(HtmlParsers.parseTencentStockLine("") == null)
        assertTrue(HtmlParsers.parseTencentStockLine("not a stock line") == null)
    }

    @Test
    fun `腾讯行情价格非法或名称为空返回null`() {
        // 现价非数字 → null（风控壳页/异常形态防御）
        assertTrue(HtmlParsers.parseTencentStockLine(
            """v_sh600000="1~浦发银行~600000~~10.67~10.68~0~0"""") == null)
        // 名称空 → null
        assertTrue(HtmlParsers.parseTencentStockLine(
            """v_sh600000="1~~600000~10.72~10.67~10.68~0~0"""") == null)
    }

    // ==================== P1-E：网易云选曲解析（内置API迭代⑦） ====================

    @Test
    fun `网易云fee为0的曲目优先命中`() {
        val body = """
            {"code":200,"result":{"songs":[
            {"id":101,"name":"VIP版歌曲","artists":[{"id":1,"name":"歌手A"}],"fee":1},
            {"id":102,"name":"免费版歌曲","artists":[{"id":2,"name":"歌手B"}],"fee":0}
            ]}}
        """.trimIndent()
        val pick = HtmlParsers.pickPreferredNeteaseSong(body)
        assertEquals(102L, pick!!.id)
        assertEquals("免费版歌曲", pick.name)
        assertEquals("歌手B", pick.artist)
        assertEquals(0, pick.fee)
    }

    @Test
    fun `网易云无fee0时fee8低音质免费次选`() {
        // 实测口径：fee==8（低音质免费）外链 302 落真实 CDN 可播，次优先级
        val body = """
            {"result":{"songs":[
            {"id":201,"name":"VIP独占","artists":[{"name":"歌手C"}],"fee":1},
            {"id":202,"name":"低音质免费","artists":[{"name":"歌手D"}],"fee":8}
            ]}}
        """.trimIndent()
        val pick = HtmlParsers.pickPreferredNeteaseSong(body)
        assertEquals(202L, pick!!.id)
        assertEquals(8, pick.fee)
    }

    @Test
    fun `网易云全VIP时仍取响应首条`() {
        // 无 {0,8} 候选 → 现状语义不变（交播放层一跳降级 B站兜底）
        val body = """
            {"result":{"songs":[
            {"id":301,"name":"VIP曲一","artists":[{"name":"歌手E"}],"fee":1},
            {"id":302,"name":"VIP曲二","artists":[{"name":"歌手F"}],"fee":1}
            ]}}
        """.trimIndent()
        val pick = HtmlParsers.pickPreferredNeteaseSong(body)
        assertEquals(301L, pick!!.id)
        assertEquals("VIP曲一", pick.name)
    }

    @Test
    fun `网易云歌手名从artists提取且空名回退未知歌手`() {
        val pickNormal = HtmlParsers.pickPreferredNeteaseSong("""{"result":{"songs":[
            {"id":401,"name":"正常歌手","artists":[{"name":"周杰伦"}],"fee":0}]}}""")
        assertEquals("周杰伦", pickNormal!!.artist)
        // artists 数组为空 → 回退「未知歌手」（现状兜底语义）
        val pickEmpty = HtmlParsers.pickPreferredNeteaseSong("""{"result":{"songs":[
            {"id":402,"name":"无歌手条目","artists":[],"fee":0}]}}""")
        assertEquals("未知歌手", pickEmpty!!.artist)
    }

    @Test
    fun `网易云空响应或异常结构返回null`() {
        assertTrue(HtmlParsers.pickPreferredNeteaseSong("") == null)
        assertTrue(HtmlParsers.pickPreferredNeteaseSong("not a json") == null)
        assertTrue(HtmlParsers.pickPreferredNeteaseSong("""{"code":400}""") == null)
        assertTrue(HtmlParsers.pickPreferredNeteaseSong("""{"result":{"songs":[]}}""") == null)
    }

    // ==================== P2-C：百度风控页判定（内置API迭代⑤） ====================

    @Test
    fun `百度wappass壳页判定为风控页`() {
        // 运维差异复测（2026-11-26 T3）实测形态：200·2MB·title 带关键词·无结果容器·含 wappass JS
        val shell = """
            <html><head><title>北京天气 - 百度</title></head>
            <body><script src="https://wappass.baidu.com/static/passpc/tuxing/js/verify.js"></script>
            </body></html>
        """.trimIndent()
        assertTrue("含 wappass 域应判风控", HtmlParsers.isBaiduRiskPage(shell))
    }

    @Test
    fun `百度passport跳转特征判定为风控页`() {
        // 真实形态：壳页内的相对路径跳转 /passport/...（运维实测口径「含 /passport/ 跳转特征」）
        val passportPage = """
            <html><script>location.replace("/passport/?verify&u=https%3A%2F%2Fwww.baidu.com%2Fs%3Fwd%3Dx");</script></html>
        """.trimIndent()
        assertTrue("含 /passport/ 跳转特征应判风控", HtmlParsers.isBaiduRiskPage(passportPage))
    }

    @Test
    fun `百度正常天气卡片页不误判为风控页`() {
        // 正常天气卡片页实测不含 wappass/passport 特征（含 baidu.com 但非 wappass 域）
        val normal = """
            <html><head><title>北京天气 - 百度</title></head>
            <body><div class="op_weather4_two49"><div class="weather-icon">晴</div>8℃</div></body></html>
        """.trimIndent()
        assertFalse("正常结果页不应误判", HtmlParsers.isBaiduRiskPage(normal))
    }

    @Test
    fun `百度风控判定空输入与大小写容错`() {
        assertFalse("空串不判风控（由空响应分支处理）", HtmlParsers.isBaiduRiskPage(""))
        // 大小写不敏感（wappass 大写变体）
        assertTrue(HtmlParsers.isBaiduRiskPage("<script src=\"https://WAPPASS.BAIDU.COM/x.js\">"))
        // 302 落地验证页形态（tuxing_v2 图形验证，运维实测口径）
        assertTrue(HtmlParsers.isBaiduRiskPage(
            "<html>滑动验证 tuxing_v2 https://wappass.baidu.com/passStatic/</html>"))
    }
}
