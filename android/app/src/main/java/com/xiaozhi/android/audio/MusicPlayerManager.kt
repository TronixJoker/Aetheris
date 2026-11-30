package com.xiaozhi.android.audio

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 音乐播放管理器：在 APP 内部播放音乐，不跳转到其他应用。
 *
 * 支持两种播放源：
 * 1. 直接URL（如网易云外链）- MediaPlayer 直接访问
 * 2. 需自定义请求头的URL（如 B站音频流需 Referer）- 通过 [LocalAudioProxyServer] 本地代理转发
 *
 * 注意：本地代理的 ServerSocket 绑定属于网络操作，必须在 IO 线程执行，
 * 否则在主线程会触发 NetworkOnMainThreadException 导致闪退。
 *
 * v2.5.0（「手机自声识别控制」设计 §4.3）：新增 LRC 歌词挂载与进度窗口透出——
 * 供 [SelfEchoSttFilter] 组装「当前播放进度 ±4s 歌词参照窗口」（L2 结果过滤）。
 * 歌词获取复用 sing_song 既有链路（searchNeteaseSong + fetchLyrics），由
 * MainViewModel 的 play_music 分支起播后异步 best-effort 抓取（4s 预算），
 * 失败则 L2 降级为仅歌名/歌手匹配，不阻塞播放。
 */
class MusicPlayerManager {
    companion object {
        private const val TAG = "MusicPlayerManager"

        /** L2 歌词参照窗口：时间半径（v2.5.0 设计附录 ±4s） */
        private const val windowMs = 4_000L

        /** L2 歌词参照窗口：行半径（v2.5.0 设计附录 ±2 行） */
        private const val windowLines = 2
    }

    /**
     * 带时间戳的歌词行（L2 参照窗口的原子单位，v2.5.0 §4.3）。
     * 与 LyricKit.LyricLine 字段同构，但独立定义于 audio 包——MusicPlayerManager
     * 不依赖 control 包（分层边界：播放器只消费时间轴+文本，不关心 LRC 解析）。
     * 定义于类体（非 companion）：跨包引用 `MusicPlayerManager.TimedLine` 的
     * 合法路径（companion 内嵌套类只能经 `.Companion.` 限定访问，不便外部构造）。
     */
    data class TimedLine(val timeMs: Long, val text: String)

    enum class PlayState {
        IDLE, LOADING, PLAYING, PAUSED, ERROR
    }

    private var mediaPlayer: MediaPlayer? = null
    private val proxyServer = LocalAudioProxyServer()
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private val _playState = MutableStateFlow(PlayState.IDLE)
    val playState: StateFlow<PlayState> = _playState.asStateFlow()

    private val _currentSong = MutableStateFlow<String?>(null)
    val currentSong: StateFlow<String?> = _currentSong.asStateFlow()

    private val _currentArtist = MutableStateFlow<String?>(null)
    val currentArtist: StateFlow<String?> = _currentArtist.asStateFlow()

    // ==================== v2.5.0 歌词挂载（设计 §4.3，L2 参照供给） ====================

    /** 当前挂载的歌词行（按 timeMs 升序；空 = 无 LRC，L2 降级为歌名/歌手匹配）。
     *  注意：MediaPlayer 释放/重播为异步流程，此处读写均在主线程（scope=Main），
     *  与 _currentSong 同线程域，无并发问题 */
    @Volatile private var lyrics: List<TimedLine> = emptyList()

    /** 歌词归属校验键（"歌名|歌手"）：切歌后旧歌词即失效，防止 A 歌词配 B 进度 */
    @Volatile private var lyricsSongKey: String? = null

    /**
     * P1-E（内置API迭代⑦）：一次性播放错误回调——由调用方（MainViewModel play_music
     * 分支）在起播前按源设置（仅网易云外链源设置），MediaPlayer onError 触发时取走
     * 执行一次，「取走即清空」由播放器保证，天然防循环降级。
     * audio 层不感知降级策略（不依赖 control 包），仅透传错误事件；
     * 未设置/已清空时行为不变（仅置 ERROR 态）。
     */
    @Volatile
    var onPlayErrorOnce: (() -> Unit)? = null

    /**
     * 播放音乐
     * @param url 播放URL
     * @param songName 歌曲名
     * @param artist 歌手名
     * @param headers 播放时附加的 HTTP 请求头（如 B站音频流的 Referer），为空则直接播放
     */
    fun play(url: String, songName: String, artist: String, headers: Map<String, String> = emptyMap()) {
        Log.d(TAG, "play: $songName - $artist, url=$url, headers=${headers.keys}")
        _playState.value = PlayState.LOADING
        _currentSong.value = songName
        _currentArtist.value = artist
        // v2.5.0：切歌清空旧歌词（设计 §4.3「切歌/停止清空」）——新曲的 LRC 由
        // MainViewModel 起播后异步 best-effort 重新挂载；期间 L2 降级为歌名/歌手参照
        lyrics = emptyList()
        lyricsSongKey = null

        // 先释放旧的播放器
        try { mediaPlayer?.release() } catch (e: Exception) {
            Log.w(TAG, "release old player: ${e.message}")
        }
        mediaPlayer = null

        scope.launch {
            // 有自定义头时通过本地代理转发；代理启动（ServerSocket 绑定）必须在 IO 线程
            val playUrl = if (headers.isNotEmpty()) {
                val proxyUrl = withContext(Dispatchers.IO) {
                    try {
                        val root = proxyServer.start()
                        if (root == null) {
                            Log.e(TAG, "Failed to start local proxy")
                            return@withContext null
                        }
                        proxyServer.buildProxyUrl(url, headers).also {
                            Log.d(TAG, "Playing via local proxy: $it")
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Proxy start failed: ${e.message}")
                        null
                    }
                }
                if (proxyUrl == null) {
                    _playState.value = PlayState.ERROR
                    _currentSong.value = null
                    _currentArtist.value = null
                    return@launch
                }
                proxyUrl
            } else {
                url
            }

            // 主线程创建 MediaPlayer（MediaPlayer 非线程安全，统一在 Main 线程操作）
            try {
                mediaPlayer = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .build()
                    )
                    setDataSource(playUrl)
                    setOnPreparedListener { mp ->
                        Log.d(TAG, "MediaPlayer prepared, starting playback")
                        _playState.value = PlayState.PLAYING
                        mp.start()
                    }
                    setOnCompletionListener {
                        Log.d(TAG, "Playback completed")
                        _playState.value = PlayState.IDLE
                        _currentSong.value = null
                        _currentArtist.value = null
                    }
                    setOnErrorListener { _, what, extra ->
                        Log.e(TAG, "MediaPlayer error: what=$what extra=$extra")
                        _playState.value = PlayState.ERROR
                        _currentSong.value = null
                        _currentArtist.value = null
                        // P1-E：错误事件透传给调用方的一次性回调（取走即清空，只触发一次）
                        val callback = onPlayErrorOnce
                        onPlayErrorOnce = null
                        callback?.invoke()
                        true
                    }
                    prepareAsync()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start playback: ${e.message}")
                _playState.value = PlayState.ERROR
                _currentSong.value = null
                _currentArtist.value = null
            }
        }
    }

    /**
     * 暂停播放
     */
    fun pause() {
        try {
            mediaPlayer?.let {
                if (it.isPlaying) {
                    it.pause()
                    _playState.value = PlayState.PAUSED
                    Log.d(TAG, "Playback paused")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Pause failed: ${e.message}")
        }
    }

    /**
     * 继续播放
     */
    fun resume() {
        try {
            mediaPlayer?.let {
                if (!it.isPlaying) {
                    it.start()
                    _playState.value = PlayState.PLAYING
                    Log.d(TAG, "Playback resumed")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Resume failed: ${e.message}")
        }
    }

    // ==================== v2.5.0 歌词挂载 API（设计 §4.3/§4.6-10） ====================

    /**
     * 当前播放进度（毫秒）。
     * @return 正在播放/暂停中返回 MediaPlayer.currentPosition；未在播放
     *         （IDLE/LOADING/ERROR 或播放器已释放）返回 null——调用方据此
     *         跳过歌词窗口组装（L2 降级为歌名/歌手参照）
     * @throws 不抛——MediaPlayer 进入 ERROR 态后 currentPosition 可能抛
     *         IllegalStateException，此处吞异常返回 null（查询语义，无自愈职责）
     */
    fun currentPositionMs(): Long? {
        return try {
            mediaPlayer?.takeIf { state -> playState.value == PlayState.PLAYING || playState.value == PlayState.PAUSED }
                ?.currentPosition?.toLong()
        } catch (e: Exception) {
            Log.w(TAG, "currentPosition failed: ${e.message}")
            null
        }
    }

    /**
     * 挂载歌词（play_music 起播后由 MainViewModel 异步 best-effort 调用）。
     *
     * @param songKey 归属校验键："歌名|歌手"——挂载时与当前播放曲目一致才生效，
     *        防止「异步抓词返回时用户已切歌」把 A 歌词挂到 B 歌上（进度轴错配
     *        会让 L2 参照窗口指向错误歌词，误拦截真人指令）
     * @param lines 解析后的歌词行（已按 timeMs 升序）；空列表 = 无词（清空挂载）
     */
    fun attachLyrics(songKey: String, lines: List<TimedLine>) {
        // 线程模型（v2.5.0 补充）：调用方 MainViewModel 在 IO 协程抓词，而本类
        // 播放状态/歌词挂载统一维护于 Main scope（MediaPlayer 同线程纪律）——
        // 写路径经 Main 跳板串行化，与 lyricWindowAt（主线程读）构成无锁一致视图
        scope.launch {
            attachLyricsInternal(songKey, lines)
        }
    }

    /** attachLyrics 的主线程实现体（归属校验 + 排序挂载） */
    private fun attachLyricsInternal(songKey: String, lines: List<TimedLine>) {
        // 归属校验：当前播放曲目已切换（key 不匹配）或已停止 → 丢弃本次挂载
        val current = currentSong.value
        val artist = currentArtist.value
        if (current == null || songKey != lyricKey(current, artist)) {
            Log.d(TAG, "attachLyrics dropped: key mismatch (song=$current)")
            return
        }
        lyrics = lines.sortedBy { it.timeMs }
        lyricsSongKey = songKey
        Log.d(TAG, "Lyrics attached: ${lyrics.size} lines for $songKey")
    }

    /**
     * 取当前进度 ±[windowMs]（±[windowLines] 行）的歌词参照窗口（L2 上下文供给）。
     * 口径（设计附录）：±4_000ms / ±2 行——比 LRC 行密度宽，容 MediaPlayer
     * 进度与 LRC 时间轴的秒级漂移。
     *
     * @param positionMs 播放进度（来自 [currentPositionMs]）
     * @return 时间窗内的歌词文本列表；无挂载歌词/不在窗内返回空列表
     */
    fun lyricWindowAt(positionMs: Long): List<String> {
        val key = lyricsSongKey ?: return emptyList()
        // 挂载后切歌（currentSong 变了但 attachLyrics 未重新调用）→ 歌词失效
        if (lyricKey(currentSong.value, currentArtist.value) != key) return emptyList()
        if (lyrics.isEmpty()) return emptyList()
        // 二分定位：第一个 timeMs > positionMs 的行，其前一行 = 当前正在唱的行
        var lo = 0
        var hi = lyrics.size
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (lyrics[mid].timeMs <= positionMs) lo = mid + 1 else hi = mid
        }
        // 当前行 = index lo-1（timeMs ≤ positionMs 的最后一行）
        val currentIdx = (lo - 1).coerceAtLeast(0)
        val from = (currentIdx - windowLines).coerceAtLeast(0)
        val to = (currentIdx + windowLines).coerceAtMost(lyrics.size - 1)
        if (to < from) return emptyList()
        // 行窗口内再按时间窗 ±4s 过滤（双条件取交集：既在行窗口也在时间窗口）
        return lyrics.subList(from, to + 1).filter { line ->
            kotlin.math.abs(line.timeMs - positionMs) <= windowMs
        }.map { it.text }
    }

    /** 歌词归属键口径（与 attachLyrics 的 songKey 构造方约定一致） */
    private fun lyricKey(song: String?, artist: String?): String? =
        if (song == null) null else "$song|$artist"

    /**
     * 停止播放
     */
    fun stop() {
        try {
            mediaPlayer?.let {
                it.stop()
                it.release()
            }
            mediaPlayer = null
        } catch (e: Exception) {
            Log.e(TAG, "Stop failed: ${e.message}")
        }
        _playState.value = PlayState.IDLE
        _currentSong.value = null
        _currentArtist.value = null
        Log.d(TAG, "Playback stopped")
    }

    /**
     * 释放资源（含本地代理服务器和协程作用域）
     */
    fun release() {
        try { mediaPlayer?.release() } catch (e: Exception) {
            Log.w(TAG, "Release failed: ${e.message}")
        }
        mediaPlayer = null
        proxyServer.stop()
        scope.cancel()
        _playState.value = PlayState.IDLE
        _currentSong.value = null
        _currentArtist.value = null
    }
}
