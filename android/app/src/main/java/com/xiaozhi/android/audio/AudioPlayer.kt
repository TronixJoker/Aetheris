package com.xiaozhi.android.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import java.util.concurrent.ConcurrentLinkedQueue

class AudioPlayer {
    companion object {
        private const val TAG = "AudioPlayer"
        private const val SAMPLE_RATE = 24000
        private const val CHANNEL = AudioFormat.CHANNEL_OUT_MONO
        private const val FORMAT = AudioFormat.ENCODING_PCM_16BIT

        /**
         * v2.5.2 修复②（P0）自然播完静默窗：写循环内队列连续空窗超过该时长即判定
         * 「本轮 TTS 已自然播完」。取值依据：内部 AudioTrack 缓冲 = 2×minBufferSize
         * （24kHz/mono/16bit 典型 ≤170ms），600ms ≥ 3.5×缓冲时长，判定时轨道必然
         * 已出完数据；同时远大于句间音频到达抖动（典型 <300ms），不误伤连续播报。
         * 句间网络抖动一旦超过 600ms 会先按空闲处理（pause+emit false），下一包
         * 到达时 [ensureTrackPlayingForFeed] 自动恢复播放并补发 true——间隙内 TTS
         * 本身无声，打断余量/门控语义均为真值，无回退风险。
         */
        private const val DRAIN_IDLE_QUIET_MS = 600L
    }

    private var audioTrack: AudioTrack? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val bufferQueue = ConcurrentLinkedQueue<ShortArray>()
    private var isPlaying = false
    private var playJob: Job? = null

    /**
     * v2.5.2 修复②（P0）自然播完判定状态：
     *  - [lastAudioActivityElapsedMs]：最后一次向 AudioTrack 写入数据的时刻（elapsedRealtime）。
     *    写点不止 playJob IO 线程：[start]/[stopAndClear]/[resumePlayback]/
     *    [resetForNewPlayback]/[stop] 均由调用方线程写入（[ensureTrackPlayingForFeed]
     *    仅在 playJob 写循环内调用），读点在 playJob IO 线程——跨线程访问，
     *    @Volatile（v2.5.2 评审建议①补充）保证可见性并防 32 位 ART Long 撕裂，
     *    口径同 MainViewModel.ttsTailKeepUntilMs；原「仅 playJob IO 线程读写」的
     *    注释与事实不符，一并修正（零逻辑变更）；
     *  - [drainIdleEmitted]：当前静默窗是否已按「自然播完」发过 false（防重复发）。
     */
    @Volatile
    private var lastAudioActivityElapsedMs = 0L
    private var drainIdleEmitted = false

    private val _isPlayingState = MutableSharedFlow<Boolean>(replay = 1)
    val isPlayingState: SharedFlow<Boolean> = _isPlayingState

    fun start() {
        if (isPlaying) return
        isPlaying = true

        val bufferSize = AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNEL, FORMAT)
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(FORMAT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(CHANNEL)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        audioTrack?.play()

        lastAudioActivityElapsedMs = SystemClock.elapsedRealtime()
        drainIdleEmitted = false

        playJob = scope.launch {
            while (isActive && isPlaying) {
                val buffer = bufferQueue.poll()
                if (buffer != null) {
                    // v2.5.2 修复②（P0）：投喂前确保轨道处于 PLAYING——自然播完判定
                    // 可能已把轨道 pause（媒体流不再活跃），新一轮音频到达时先恢复
                    ensureTrackPlayingForFeed()
                    audioTrack?.write(buffer, 0, buffer.size)
                    lastAudioActivityElapsedMs = SystemClock.elapsedRealtime()
                } else {
                    // v2.5.2 修复②（P0）TTS 自然播完判定：队列空且静默窗满 → 判定本轮播完。
                    // 旧实现此处只 delay 等待，isPlayingState 永远停留在 true（仅打断/
                    // destroy 才发 false）——下游 MainViewModel.ttsPlaybackActive 粘滞为
                    // true，聆听期 isPhoneAudioActive() 恒真，v2.5.1 播放门控把真人语音
                    // 整句挡下（P0「未放歌却报音乐播放中、一句都识别不出」根因）。
                    // 播完判定后：
                    //  ① emit(false)：ttsPlaybackActive 正确下降沿（尾句保留窗/holdoff
                    //     回声分级恢复 v2.5.0 设计语义）；
                    //  ② pause 轨道：无声 AudioTrack 不再占用媒体流，AudioManager
                    //     .isMusicActive 不再被本端静音轨道粘滞拉高（第二条粘滞源一并根除）。
                    val nowMs = SystemClock.elapsedRealtime()
                    if (!drainIdleEmitted && nowMs - lastAudioActivityElapsedMs >= DRAIN_IDLE_QUIET_MS) {
                        drainIdleEmitted = true
                        try {
                            audioTrack?.apply {
                                if (playState == AudioTrack.PLAYSTATE_PLAYING) pause()
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "drain idle pause failed", e)
                        }
                        Log.d(TAG, "TTS natural drain detected (quiet ${DRAIN_IDLE_QUIET_MS}ms), emit isPlaying=false")
                        scope.launch { _isPlayingState.emit(false) }
                    }
                    delay(10)
                }
            }
        }

        scope.launch { _isPlayingState.emit(true) }
    }

    /**
     * v2.5.2 修复②（P0）：投喂前确保轨道处于 PLAYING——自然播完判定可能已把
     * 轨道 pause（静音轨道不占媒体流，isMusicActive 不粘滞），新一轮音频到达时
     * 在写入前恢复播放，并补发 isPlayingState=true（对齐「出声→静音→出声」沿语义，
     * 下游 ttsPlaybackActive/尾句保留窗正确回到出声态）。
     */
    private fun ensureTrackPlayingForFeed() {
        val track = audioTrack ?: return
        try {
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                track.play()
            }
        } catch (e: Exception) {
            Log.w(TAG, "ensureTrackPlayingForFeed failed", e)
        }
        if (drainIdleEmitted) {
            drainIdleEmitted = false
            lastAudioActivityElapsedMs = SystemClock.elapsedRealtime()
            scope.launch { _isPlayingState.emit(true) }
        }
    }

    fun enqueueAudio(pcmData: ShortArray) {
        bufferQueue.offer(pcmData)
    }

    /**
     * 立即停止播放并清空所有已缓冲的音频（用于打断场景）。
     * 不释放 AudioTrack，保持播放器存活以便下一轮 TTS 使用。
     */
    fun stopAndClear() {
        bufferQueue.clear()
        audioTrack?.apply {
            try {
                pause()
                flush()
            } catch (e: Exception) {
                Log.w(TAG, "stopAndClear flush failed", e)
            }
        }
        // v2.5.2 修复②（P0）：打断已发出 false，同步对齐自然播完判定状态
        // （防打断后的静默窗再重复发一次 false）
        drainIdleEmitted = true
        lastAudioActivityElapsedMs = SystemClock.elapsedRealtime()
        scope.launch { _isPlayingState.emit(false) }
    }

    /**
     * 从中断状态恢复播放（用于打断后新一轮 TTS）。
     */
    fun resumePlayback() {
        audioTrack?.apply {
            try {
                if (playState != AudioTrack.PLAYSTATE_PLAYING) {
                    play()
                }
            } catch (e: Exception) {
                Log.w(TAG, "resumePlayback failed", e)
            }
        }
        // v2.5.2 修复②（P0）：显式恢复出声 → 退出自然播完空闲态（不再重复发 false）
        drainIdleEmitted = false
        lastAudioActivityElapsedMs = SystemClock.elapsedRealtime()
        scope.launch { _isPlayingState.emit(true) }
    }

    /**
     * 为新一轮 TTS 重置播放器：清空残留缓冲、flush 已写入数据、恢复播放。
     * 用于 tts "start" 时确保上一轮打断后的残留音频不会先播出来。
     */
    fun resetForNewPlayback() {
        bufferQueue.clear()
        audioTrack?.apply {
            try {
                pause()
                flush()
                play()
            } catch (e: Exception) {
                Log.w(TAG, "resetForNewPlayback failed", e)
            }
        }
        // v2.5.2 修复②（P0）：新一轮播报 → 退出自然播完空闲态，静默窗从现在起算
        // （避免上一轮残余的静默窗立即误判本轮播完）
        drainIdleEmitted = false
        lastAudioActivityElapsedMs = SystemClock.elapsedRealtime()
        scope.launch { _isPlayingState.emit(true) }
    }

    fun stop() {
        isPlaying = false
        playJob?.cancel()
        bufferQueue.clear()
        audioTrack?.apply {
            stop()
            release()
        }
        audioTrack = null
        drainIdleEmitted = false
        lastAudioActivityElapsedMs = 0L
        scope.launch { _isPlayingState.emit(false) }
    }

    fun destroy() {
        stop()
        scope.cancel()
    }
}