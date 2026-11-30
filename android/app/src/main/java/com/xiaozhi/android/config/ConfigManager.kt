package com.xiaozhi.android.config

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.util.UUID

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "xiaozhi_settings")

class ConfigManager(private val context: Context) {

    /**
     * v2.3.13 麦克风采集模式（架构师方案 §2.2 音源「识别保真」开关）。
     * 注意：放在 class 顶层而非 companion object 内（同 [ApiKey] 的原因，
     * 避免 Kotlin K2 跨文件访问报 Unresolved reference）。
     */
    enum class MicSourceMode {
        /**
         * 自动（默认，= v2.3.12 现行为）：系统通话音源（VOICE_COMMUNICATION）+
         * 硬件 AEC/NS/AGC，抗回声/抗噪最优；持续全零时自动降级普通 MIC（自愈链路保留）。
         */
        AUTO,

        /**
         * 识别保真：普通 MIC 音源原始采集，不启用硬件 AEC/NS/AGC，编码切
         * OPUS_AUDIO + 24kbps——轻声/远场弱信号频谱细节保留更完整，识别更准；
         * 代价是自身 TTS 回声抑制变弱（打断误触发风险升高，由 BargeInPolicy 能量
         * 豁免窗兜底）。默认值不反转，供用户按场景手动切换，后续按 B5 数据决策。
         */
        FAITHFUL,
    }

    // ==================== 外部 API URL 配置项 ====================
    // 用 ApiKey 枚举统一管理所有外部 API 的配置项，避免重复样板代码。
    // 注意：放在 class 顶层（而非 companion object 内），否则 Kotlin K2 在跨文件
    // 通过 ConfigManager.ApiKey 访问时会报 "Unresolved reference 'ApiKey'"。
    enum class ApiKey(
        val prefKey: Preferences.Key<String>,
        val defaultUrl: String,
        val displayName: String,
    ) {
        WEATHER(
            stringPreferencesKey("api_weather"),
            "https://wttr.in/",
            "天气查询 API (wttr.in)"
        ),
        WEATHER_FALLBACK(
            stringPreferencesKey("api_weather_fallback"),
            "https://www.baidu.com/s?wd=",
            "天气备用搜索 URL (百度)"
        ),
        NEWS(
            stringPreferencesKey("api_news"),
            // P1-C（内置API迭代③）：百度新闻端点已废弃（巡检实测 301→error.html），
            // 默认源切必应新闻搜索（与主搜索同域同口径）。存量用户若已持久化旧 URL，
            // 仍按用户配置走（getNews 已不再追加百度参数，旧端点行为由其自身决定）。
            "https://cn.bing.com/news/search?q=",
            "必应新闻搜索 API"
        ),
        STOCK(
            stringPreferencesKey("api_stock"),
            "https://hq.sinajs.cn/list=",
            "新浪股票行情 API"
        ),
        STOCK_SUGGEST(
            stringPreferencesKey("api_stock_suggest"),
            "https://suggest3.sinajs.cn/suggest/type=&key=",
            "新浪股票搜索建议 API"
        ),
        MUSIC_SEARCH(
            stringPreferencesKey("api_music_search"),
            "https://music.163.com/api/search/get?",
            "网易云音乐搜索 API"
        ),
        MUSIC_PLAY(
            stringPreferencesKey("api_music_play"),
            "https://music.163.com/song/media/outer/url?id=",
            "网易云音乐外链播放 URL"
        ),
        MUSIC_LYRIC(
            stringPreferencesKey("api_music_lyric"),
            "https://music.163.com/api/song/lyric?",
            "网易云音乐歌词 API（清唱取词，调用侧追加 id/lv/kv 参数）"
        ),
        BILIBILI_SEARCH(
            stringPreferencesKey("api_bilibili_search"),
            "https://api.bilibili.com/x/web-interface/search/all/v2?",
            "B站视频搜索 API（all/v2 无 Cookie 可直连；旧 search/type 已被风控拦截）"
        ),
        BILIBILI_VIEW(
            stringPreferencesKey("api_bilibili_view"),
            "https://api.bilibili.com/x/web-interface/view?bvid=",
            "B站视频信息 API"
        ),
        BILIBILI_PLAYURL(
            stringPreferencesKey("api_bilibili_playurl"),
            "https://api.bilibili.com/x/player/playurl?",
            "B站音频流 API"
        ),
        SEARCH_BAIDU(
            stringPreferencesKey("api_search_baidu"),
            "https://www.baidu.com/s?wd=",
            "百度网页搜索 URL"
        ),
        SEARCH_DUCKDUCKGO(
            stringPreferencesKey("api_search_duckduckgo"),
            "https://lite.duckduckgo.com/lite/?q=",
            // P2-G（内置API迭代⑥）：管理页文案标注（纯文案，不加开关功能、
            // 不新增条目；代码侧已限 4s 失败即空）
            "DuckDuckGo 搜索 URL（国内直连不可达，代理环境可用）"
        ),
        WIKI(
            stringPreferencesKey("api_wiki"),
            "https://zh.wikipedia.org/w/api.php?",
            // P2-G（内置API迭代⑥）：同上口径标注
            "维基百科 API（国内直连不可达，代理环境可用）"
        ),
        TRANSLATE(
            stringPreferencesKey("api_translate"),
            "https://api.mymemory.translated.net/get?",
            "MyMemory 翻译 API"
        ),
    }

    // ==================== 自定义 API 条目（用户可在管理页增删改） ====================
    // 与内置 ApiKey 区分：内置的由 ApiService 代码引用，不可删除只能改 URL；
    // 自定义的完全由用户管理，存储为 JSON 列表。
    @Serializable
    data class CustomApi(
        val name: String,
        val url: String,
    )

    companion object {
        private val KEY_WEBSOCKET_URL = stringPreferencesKey("websocket_url")
        private val KEY_ACCESS_TOKEN = stringPreferencesKey("access_token")
        private val KEY_DEVICE_ID = stringPreferencesKey("device_id")
        private val KEY_CLIENT_ID = stringPreferencesKey("client_id")
        private val KEY_OTA_URL = stringPreferencesKey("ota_url")
        private val KEY_ACTIVATION_VERSION = stringPreferencesKey("activation_version")
        private val KEY_ACTIVATED = stringPreferencesKey("activated")
        private val KEY_HMAC_KEY = stringPreferencesKey("hmac_key")
        private val KEY_SERIAL_NUMBER = stringPreferencesKey("serial_number")
        private val KEY_CUSTOM_APIS = stringPreferencesKey("custom_apis")

        // 语音端点检测（VAD）
        // （声纹/人物识别配置项 KEY_SPEAKER_* 已随功能彻底移除，不留开关）
        private val KEY_VAD_ENABLED = booleanPreferencesKey("vad_enabled")

        // v2.3.13 麦克风采集模式（架构师方案 §2.2 音源「识别保真」开关）
        private val KEY_MIC_SOURCE_MODE = stringPreferencesKey("mic_source_mode")

        // P1-A 止血修复：VOICE_COMMUNICATION→MIC 音源降级标志（跨进程持久化）。
        // 背景：升级分支触发降级后仅置实例内存标志（escalatedToMicSource），实例重建
        // （App 重启）后 preferredSource 回落 VOICE_COMMUNICATION，冷启动首个聆听
        // 会话须重新踩「全零→300ms~1s 检测→降级」的坑，期间音频全零 = 会话开头丢音。
        // 持久化后：曾降级设备每次 start() 直接以 MIC 建源，不再反复踩坑。
        private val KEY_MIC_SOURCE_DEGRADED = booleanPreferencesKey("mic_source_degraded")

        // v2.5.0「手机自声识别控制」设计 §4.5：L3 设置页常开开关
        //（selfVoiceRecognitionEnabled，默认 false = 默认态：手机自声不识别）
        private val KEY_SELF_VOICE_RECOGNITION_ENABLED =
            booleanPreferencesKey("self_voice_recognition_enabled")

        // 自定义 API 列表的 JSON 序列化器与缓存
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }
        private val customApisCache: MutableList<CustomApi> = mutableListOf()
        @Volatile
        private var customApisLoaded = false

        const val DEFAULT_WS_URL = "wss://api.tenclass.net/xiaozhi/v1/"
        const val DEFAULT_OTA_URL = "https://api.tenclass.net/xiaozhi/ota/"
        const val ACTIVATION_V1 = "v1"
        const val ACTIVATION_V2 = "v2"

        // 内存缓存：ApiService 在同步代码中读取，避免每次都 runBlocking 拉取 DataStore
        private val apiUrlCache = HashMap<ApiKey, String>()

        // v2.3.13 麦克风采集模式缓存：AudioRecorder.start()（录音线程）与诊断快照
        // （主线程）同步读取，避免 runBlocking DataStore。suspend 读写路径负责维护。
        @Volatile
        private var micSourceModeCache: MicSourceMode? = null

        // P1-A：音源降级标志缓存（口径同上 micSourceModeCache——录音线程同步读、
        // suspend 路径维护）。缓存未命中（冷启动后首次 start() 早于任何 suspend
        // 读取）时回退 false = 与存量用户现状一致，不产生行为反转。
        @Volatile
        private var micSourceDegradedCache: Boolean? = null

        // 全局实例，供 ApiService 静态访问（在 Application.onCreate 中初始化）
        @Volatile
        private var globalInstance: ConfigManager? = null

        fun initGlobal(context: Context) {
            if (globalInstance == null) {
                globalInstance = ConfigManager(context.applicationContext)
            }
        }

        // 同步读取 API URL（给 ApiService 用），命中缓存则直接返回，否则 runBlocking 拉取并缓存
        @JvmStatic
        fun getApiUrlSync(apiKey: ApiKey): String {
            apiUrlCache[apiKey]?.let { return it }
            val inst = globalInstance ?: return apiKey.defaultUrl
            val value = runBlocking { inst.readApiUrl(apiKey) }
            apiUrlCache[apiKey] = value
            return value
        }

        /**
         * 同步读取麦克风采集模式（v2.3.13）：供 AudioRecorder.start()（录音 IO 线程）
         * 与诊断快照（主线程）免 runBlocking 读取。
         * 缓存未命中（冷启动后首次 start 早于任何 suspend 读取）时回退默认 AUTO——
         * 与 DataStore 缺省值一致，之后 suspend 路径（ViewModel 初始化/设置保存）
         * 会立即回填缓存，下一次 start() 起读到真实值。
         */
        @JvmStatic
        fun getMicSourceModeSync(): MicSourceMode = micSourceModeCache ?: MicSourceMode.AUTO

        /**
         * P1-A：同步读取音源降级标志（供 AudioRecorder.start()——录音 IO 线程免
         * runBlocking 读取）。缓存未命中回退 false（不劣于存量行为），suspend 读取
         * 路径（MainViewModel 连接初始化，见 [getMicSourceDegraded]）会立即回填，
         * 之后 start() 读到真实值。
         */
        @JvmStatic
        fun getMicSourceDegradedSync(): Boolean = micSourceDegradedCache ?: false

        /**
         * P1-A：静态写桥（供 AudioRecorder 读帧协程降级瞬间调用——它不持有
         * ConfigManager 实例）。先刷缓存（同步读侧立即生效，DataStore 落盘失败
         * 也不影响本进程行为），再 best-effort 落盘；无全局实例时仅内存生效。
         */
        @JvmStatic
        suspend fun persistMicSourceDegraded(degraded: Boolean) {
            micSourceDegradedCache = degraded
            globalInstance?.let { inst ->
                runCatching { inst.writeMicSourceDegraded(degraded) }
                    .onFailure {
                        android.util.Log.w(
                            "ConfigManager",
                            "音源降级标志落盘失败（仅内存生效）: ${it.message}"
                        )
                    }
            }
        }
    }

    private var _clientId: String? = null

    suspend fun initializeClientId(): String {
        if (_clientId != null) return _clientId!!
        val stored = context.dataStore.data.first()[KEY_CLIENT_ID]
        if (stored != null) {
            _clientId = stored
            return stored
        }
        val newId = UUID.randomUUID().toString()
        context.dataStore.edit { it[KEY_CLIENT_ID] = newId }
        _clientId = newId
        return newId
    }

    // 读取某个外部 API 的 URL（含默认值），同时写入内存缓存供 ApiService 同步读取
    private suspend fun readApiUrl(apiKey: ApiKey): String {
        val value = context.dataStore.data.first()[apiKey.prefKey] ?: apiKey.defaultUrl
        apiUrlCache[apiKey] = value
        return value
    }

    // 设置某个外部 API 的 URL，同时更新内存缓存
    suspend fun setApiUrl(apiKey: ApiKey, url: String) {
        context.dataStore.edit { it[apiKey.prefKey] = url }
        apiUrlCache[apiKey] = url
    }

    // 批量读取所有外部 API 配置（设置页初始化用）
    suspend fun getAllApiUrls(): Map<ApiKey, String> {
        val prefs = context.dataStore.data.first()
        return ApiKey.values().associateWith { apiKey ->
            (prefs[apiKey.prefKey] ?: apiKey.defaultUrl).also { apiUrlCache[apiKey] = it }
        }
    }

    // 批量设置所有外部 API 配置（设置页保存用）
    suspend fun setAllApiUrls(urls: Map<ApiKey, String>) {
        context.dataStore.edit { prefs ->
            urls.forEach { (apiKey, url) ->
                prefs[apiKey.prefKey] = url
                apiUrlCache[apiKey] = url
            }
        }
    }

    // 重置所有外部 API 配置为默认值
    suspend fun resetApiUrls() {
        context.dataStore.edit { prefs ->
            ApiKey.values().forEach { apiKey ->
                prefs.remove(apiKey.prefKey)
                apiUrlCache[apiKey] = apiKey.defaultUrl
            }
        }
    }

    // ==================== 自定义 API 列表的读写 ====================

    /** 读取全部自定义 API（首次读取后缓存）。 */
    suspend fun getCustomApis(): List<CustomApi> {
        if (customApisLoaded) return customApisCache.toList()
        val raw = context.dataStore.data.first()[KEY_CUSTOM_APIS]
        val list = if (raw.isNullOrBlank()) {
            emptyList()
        } else {
            try {
                json.decodeFromString(ListSerializer(CustomApi.serializer()), raw)
            } catch (e: Exception) {
                emptyList()
            }
        }
        synchronized(customApisCache) {
            customApisCache.clear()
            customApisCache.addAll(list)
            customApisLoaded = true
        }
        return list
    }

    /** 整体写入自定义 API 列表（增删改都基于此），并刷新缓存。 */
    suspend fun setCustomApis(list: List<CustomApi>) {
        val raw = json.encodeToString(ListSerializer(CustomApi.serializer()), list)
        context.dataStore.edit { it[KEY_CUSTOM_APIS] = raw }
        synchronized(customApisCache) {
            customApisCache.clear()
            customApisCache.addAll(list)
            customApisLoaded = true
        }
    }

    /** 追加一个自定义 API。 */
    suspend fun addCustomApi(name: String, url: String) {
        val current = getCustomApis().toMutableList()
        current.add(CustomApi(name = name.trim(), url = url.trim()))
        setCustomApis(current)
    }

    /** 删除指定下标的自定义 API。 */
    suspend fun removeCustomApi(index: Int) {
        val current = getCustomApis().toMutableList()
        if (index in current.indices) {
            current.removeAt(index)
            setCustomApis(current)
        }
    }

    /**
     * 同步读取自定义 API 快照（P1 修复①新增，非 suspend）。
     * 仅当缓存已加载（曾有任何 suspend 读写路径执行过）时返回缓存内容，否则返回空列表；
     * 不发起 DataStore IO，专供主线程 tools/list 宣告路径（handleMcpMessage）调用。
     * 缓存新鲜度由 suspend 读写路径维护：管理页增删（addCustomApi/removeCustomApi）
     * 每次都会刷新 customApisCache；冷启动兜底见 MainViewModel 的 init 预热。
     */
    fun getCustomApisSnapshot(): List<CustomApi> {
        if (!customApisLoaded) return emptyList()
        return synchronized(customApisCache) { customApisCache.toList() }
    }

    suspend fun getWebsocketUrl(): String =
        context.dataStore.data.first()[KEY_WEBSOCKET_URL] ?: DEFAULT_WS_URL

    suspend fun getAccessToken(): String =
        context.dataStore.data.first()[KEY_ACCESS_TOKEN] ?: "test-token"

    suspend fun getDeviceId(): String? =
        context.dataStore.data.first()[KEY_DEVICE_ID]

    suspend fun getClientId(): String =
        context.dataStore.data.first()[KEY_CLIENT_ID] ?: initializeClientId()

    suspend fun getOtaUrl(): String =
        context.dataStore.data.first()[KEY_OTA_URL] ?: DEFAULT_OTA_URL

    suspend fun getActivationVersion(): String =
        context.dataStore.data.first()[KEY_ACTIVATION_VERSION] ?: ACTIVATION_V1

    suspend fun isActivated(): Boolean =
        context.dataStore.data.first()[KEY_ACTIVATED] == "true"

    suspend fun getHmacKey(): String? =
        context.dataStore.data.first()[KEY_HMAC_KEY]

    suspend fun getSerialNumber(): String? =
        context.dataStore.data.first()[KEY_SERIAL_NUMBER]

    suspend fun setWebsocketUrl(url: String) {
        context.dataStore.edit { it[KEY_WEBSOCKET_URL] = url }
    }

    suspend fun setAccessToken(token: String) {
        context.dataStore.edit { it[KEY_ACCESS_TOKEN] = token }
    }

    suspend fun setDeviceId(id: String) {
        context.dataStore.edit { it[KEY_DEVICE_ID] = id }
    }

    suspend fun setOtaUrl(url: String) {
        context.dataStore.edit { it[KEY_OTA_URL] = url }
    }

    suspend fun setActivationVersion(version: String) {
        context.dataStore.edit { it[KEY_ACTIVATION_VERSION] = version }
    }

    suspend fun setActivated(activated: Boolean) {
        context.dataStore.edit { it[KEY_ACTIVATED] = activated.toString() }
    }

    suspend fun setHmacKey(key: String) {
        context.dataStore.edit { it[KEY_HMAC_KEY] = key }
    }

    suspend fun setSerialNumber(sn: String) {
        context.dataStore.edit { it[KEY_SERIAL_NUMBER] = sn }
    }

    /**
     * 重置所有网络配置为默认值（OTA URL、WebSocket URL、Token）
     * 用于配置被改错导致连不上的情况
     */
    suspend fun resetNetworkConfig() {
        context.dataStore.edit {
            it.remove(KEY_WEBSOCKET_URL)
            it.remove(KEY_ACCESS_TOKEN)
            it.remove(KEY_OTA_URL)
        }
    }

    // ==================== VAD 配置 ====================
    // （声纹人物识别配置 isSpeakerIdEnabled / getSpeakerThreshold /
    //   getSpeakerOwnerName 等已随功能彻底移除，不留开关；
    //   老用户 DataStore 中残留的 speaker_* 键无任何代码路径消费，
    //   属无害存量数据，不做主动擦除，避免为清理而新增常驻逻辑）

    /** 客户端 VAD（说完话自动停止识别）是否启用，默认开 */
    suspend fun isVadEnabled(): Boolean =
        context.dataStore.data.first()[KEY_VAD_ENABLED] ?: true

    suspend fun setVadEnabled(enabled: Boolean) {
        context.dataStore.edit { it[KEY_VAD_ENABLED] = enabled }
    }

    // ==================== 手机自声识别（v2.5.0 设计 §4.5 L3 设置开关） ====================

    /**
     * 「识别手机声音」设置页常开开关，默认 **false**（= 默认态不变量：手机自身
     * 发声永不作为用户输入被识别）。开启后等效永久自声识别会话
     * （selfListenActive = 会话激活 || 设置常开，组合口径见 SelfListenSession）。
     * MainViewModel 经 [com.xiaozhi.android.viewmodel.MainViewModel.applySpeechSettings]
     * 热应用，无需重启聆听会话。
     */
    suspend fun isSelfVoiceRecognitionEnabled(): Boolean =
        context.dataStore.data.first()[KEY_SELF_VOICE_RECOGNITION_ENABLED] ?: false

    /** 落盘自声识别常开开关（设置页 Switch 切换时调用） */
    suspend fun setSelfVoiceRecognitionEnabled(enabled: Boolean) {
        context.dataStore.edit { it[KEY_SELF_VOICE_RECOGNITION_ENABLED] = enabled }
    }

    // ==================== 麦克风采集模式（v2.3.13 §2.2 音源开关） ====================

    /** 读取麦克风采集模式，默认 AUTO（= v2.3.12 现行为，方案要求默认值不反转）。
     *  读取同时刷新 companion 缓存，供录音线程/诊断快照同步消费 */
    suspend fun getMicSourceMode(): MicSourceMode {
        val mode = (context.dataStore.data.first()[KEY_MIC_SOURCE_MODE])
            ?.let { stored ->
                runCatching { MicSourceMode.valueOf(stored) }.getOrNull()
            }
            ?: MicSourceMode.AUTO
        micSourceModeCache = mode
        return mode
    }

    /** 保存麦克风采集模式并刷新缓存（下次 AudioRecord 建立即生效，见 AudioRecorder.start） */
    suspend fun setMicSourceMode(mode: MicSourceMode) {
        micSourceModeCache = mode
        context.dataStore.edit { it[KEY_MIC_SOURCE_MODE] = mode.name }
    }

    // ==================== P1-A：音源降级标志持久化（止血） ====================

    /**
     * 读取音源降级标志并回填 companion 缓存（suspend，主线程/IO 挂起上下文调用）。
     * 接线点：MainViewModel 连接初始化（startConnection）——发生在首次 startListening
     * 之前，保证 AudioRecorder.start() 的同步读能命中真实值。
     * 缺省 false：DataStore 无此键的存量用户行为不变（不自动降级）。
     */
    suspend fun getMicSourceDegraded(): Boolean {
        val degraded = context.dataStore.data.first()[KEY_MIC_SOURCE_DEGRADED] ?: false
        micSourceDegradedCache = degraded
        return degraded
    }

    /** 落盘降级标志（实例内部实现，统一经 [persistMicSourceDegraded] 静态桥调用） */
    private suspend fun writeMicSourceDegraded(degraded: Boolean) {
        context.dataStore.edit { it[KEY_MIC_SOURCE_DEGRADED] = degraded }
    }
}
