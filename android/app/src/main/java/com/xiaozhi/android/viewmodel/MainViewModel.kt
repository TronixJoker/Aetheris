package com.xiaozhi.android.viewmodel

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.xiaozhi.android.XiaozhiApp
import com.xiaozhi.android.activation.ActivationService
import com.xiaozhi.android.audio.AudioPlayer
import com.xiaozhi.android.audio.AudioRecorder
import com.xiaozhi.android.audio.BargeInPolicy
import com.xiaozhi.android.audio.EndpointGraceCoordinator
import com.xiaozhi.android.audio.ListenGatePolicy
import com.xiaozhi.android.audio.ListeningSessionWatchdogPolicy
import com.xiaozhi.android.audio.MicCaptureMonitor
import com.xiaozhi.android.audio.MicDiagnosticsFormatter
import com.xiaozhi.android.audio.MicForegroundPolicy
import com.xiaozhi.android.audio.MicSelfHealPolicy
import com.xiaozhi.android.audio.MusicPlayerManager
import com.xiaozhi.android.audio.OpusCodec
import com.xiaozhi.android.audio.SelfEchoSttFilter
import com.xiaozhi.android.audio.SelfListenSession
import com.xiaozhi.android.audio.XiaozhiForegroundService
import com.xiaozhi.android.config.ConfigManager
import com.xiaozhi.android.control.ApiService
import com.xiaozhi.android.control.CommandExecutor
import com.xiaozhi.android.control.CustomApiTools
import com.xiaozhi.android.control.LyricKit
import com.xiaozhi.android.control.NeteaseSong
import com.xiaozhi.android.model.DeviceState
import com.xiaozhi.android.network.ResultWaitWatchdogPolicy
import com.xiaozhi.android.network.WebSocketManager
import com.xiaozhi.android.pet.FloatingPetService
import com.xiaozhi.android.update.UpdateManager
import com.xiaozhi.android.update.VersionNudgePolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

class MainViewModel(application: Application) : AndroidViewModel(application) {
    companion object {
        private const val TAG = "MainViewModel"
        private val json = Json { ignoreUnknownKeys = true }

        // B1：启动聆听前观测"疑似他方采集客户端"的最长等待（方案 B1 规格：最多等 2s。
        // v2.3.7 回归修复后 B1 降级为「提示不拦截」——超时仅提示，不再取消本次聆听，
        // 麦克风真伪由 B2 首帧实证判定）
        private const val MIC_FREE_WAIT_TIMEOUT_MS = 2000L

        // v2.3.9.1 端点自适应/首包提速参数：
        // TTS 出声结束后的回声衰减观察窗——窗内开始聆听视为有回声风险（完整 holdoff）；
        // 超过该窗才开始的聆听（唤醒/手动）视为无回声风险（快速放行窗 200ms）
        private const val TTS_ECHO_DECAY_MS = 3000L
        // 端点收尾后多久内又开始聆听视为「秒续说」（上句大概率被切早，上调宽限）
        private const val RESUME_AFTER_FINALIZE_MS = 2500L

        // B1 配套：热词检测器停止后给系统 SpeechRecognizer 的麦克风归还窗口。
        // 识别器 stopListening/destroy 后系统异步归还音频输入，短暂等待可显著降低
        // B1 观测到残留会话的概率（等待期间事件驱动，不会阻塞真实释放事件）
        private const val WAKE_RELEASE_GRACE_MS = 200L

        // ==================== 清唱（sing_song）参数（方案 §5.1/§6.5） ====================
        // 点名模式「搜歌+抓词」总预算：远小于 ResultWaitWatchdogPolicy 的 tts-start 15s
        // 看门狗；超时立即走即兴兜底，保证任何网络状况下总时长有界（无卡死、无静音悬挂）
        private const val SING_LYRIC_FETCH_BUDGET_MS = 4_000L
        // R2 误路由观测窗：sing_song 触发后该窗口内 play_music 跟进 → SING_OVERLAP_SUSPECT
        private const val SING_OVERLAP_WINDOW_MS = 60_000L
        // 清唱播放守卫窗（hotfix v2.5.1，RCA-2 §7.2-3）：sing_song 触发后该窗口内的
        // TTS 出声按「清唱」裁决（打断门槛整体 ×1.5）。逐句演唱一首歌约 3~4min，
        // 5min 覆盖全曲；真人接管（stt 文本到达 / play_music 触发）提前收窗，见字段注释
        private const val SING_SONG_GUARD_WINDOW_MS = 5 * 60_000L

        // ==================== 手机自声识别控制（v2.5.0 设计附录） ====================
        // L2 TTS 尾句参照保留窗：播报出声结束后尾句文本仍作为 L2 匹配参照的时长
        //（兜 AEC 失效机型的长混响尾音，§6-R7）
        private const val TTS_TAIL_KEEP_MS = 3_000L
        // 伪端点守卫时间窗（hotfix v2.5.1 RCA-3-4，评审 🔴-1 修复）：收尾时刻距最后
        // 「开门态」时刻超过该窗且播放中 → 判为伪端点吞收尾。取值依据：真句收尾
        // （VAD 1.2s 静音切段）时门已 hangover 800ms 自然关、距最后开门态 ~0.4s，
        // 2s 窗给真句收尾 5 倍余量零误吞（约束③）；音乐持续污染场景距最后开门态
        // 随时间任意拉长 → 超 2s 即吞。接线 ListenGatePolicy.wasGateOpenWithinMs
        private const val PSEUDO_ENDPOINT_GUARD_WINDOW_MS = 2_000L
        // L3 限时会话时长（§4.5，超时自动恢复默认态）
        private const val SELF_LISTEN_TIMEOUT_MS = 20_000L
        // L3 会话心跳节拍（设计 §4.5「200ms UI 心跳」等价实现：会话期本地 ticker，
        // 仅会话激活时存在，空窗零开销——代码库中无全局 200ms 心跳可复用，见变更说明）
        private const val SELF_LISTEN_TICK_MS = 200L
        // play_music 起播后异步抓 LRC 预算（§4.3：best-effort，失败仅降级 L2 参照，
        // 不阻塞播放；口径与 sing_song SING_LYRIC_FETCH_BUDGET_MS 同源）
        private const val SELF_LRC_FETCH_BUDGET_MS = 4_000L
        // 弱先验轮询限频：AudioManager.isMusicActive 是跨进程 binder 查询，
        // 帧循环 20ms 一帧不可直查，按 200ms 限频缓存（§4.0）
        private const val IS_MUSIC_ACTIVE_QUERY_INTERVAL_MS = 200L

        // ==================== v2.5.2 修复②（P0）播放先验粘滞治理参数 ====================
        // TTS 粘滞看门狗（修复要求 b「音乐状态加超时自动复位、防粘滞卡死」）：
        // ttsPlaybackActive=true 但距最后一次 TTS 音频投喂超过该时长 → 强制复位 false。
        // AudioPlayer 自然播完判定（DRAIN_IDLE_QUIET_MS=600ms）已根除粘滞主源，
        // 本看门狗兜底防御 emit 链路异常丢失下降沿等未知回归，保证粘滞必然有界。
        // 取值考虑：TTS 句间网络抖动/LLM 分句间隔典型 <3s，5s 不会误伤连续播报。
        private const val TTS_STICKY_RESET_MS = 5_000L
        // 应用内音乐 LOADING 宽限（修复要求 b）：play_music 起 LOADING 超过该时长
        // 仍未出声 → 不再视作播放中（防 prepared 永不回调/网络挂起时 LOADING 粘滞）
        private const val MUSIC_LOADING_GRACE_MS = 10_000L
        // 会话级静音反证窗（修复要求 c「静音/无音频场景必须恢复正常聆听识别」）：
        // 播放先验声称播放中 → 扬声器紧贴麦克风，必然持续产生高于常规开门门槛的
        // 回声帧；若连续该时长一帧达阈都没有、且本会话被挡达阈帧=0（无任何真实
        // 播放声证据）→ 判定先验为误判，本会话强制恢复正常聆听门控。按 20ms 帧计。
        private const val PLAYBACK_PRIOR_SILENCE_RESET_FRAMES = 150 // 3s
    }

    private val configManager = ConfigManager(application)
    val activationService = ActivationService(configManager)

    // P1 修复①（customApis 接入宣告链）：预热自定义 API 缓存。
    // tools/list 宣告路径（handleMcpMessage，主线程）走 ConfigManager.getCustomApisSnapshot()
    // 只读内存快照、零 DataStore IO；此处冷启动异步预热一次，保证首个会话宣告前缓存已加载。
    // 管理页后续增删走 suspend 写路径同步刷新缓存，快照天然新鲜。
    init {
        viewModelScope.launch { configManager.getCustomApis() }
    }

    val webSocketManager = WebSocketManager()
    private val audioRecorder = AudioRecorder(application)

    // ==================== 方案 B 快速加固（架构师 v1 报告） ====================

    // B1/B5：麦克风采集会话监听器——事件驱动等待"无他方采集客户端"，
    // 并提供 activeRecordingConfigurations 摘要给观测埋点
    private val micMonitor = MicCaptureMonitor(
        application.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    )

    // B2：连续"静音自愈"轮数（由 1.5s 健康检查 / 空 stt 触发的重建计入；
    // 检测到有效音频或新一轮聆听时归零）。轮次上限后停止自动重启并明确提示。
    @Volatile private var silentRounds = 0

    // B4：本次聆听是否由 ViewModel 拉起了兜底前台服务（宠物未启用场景），聆听结束后回收
    @Volatile private var micFallbackServiceStarted = false

    private val audioPlayer = AudioPlayer()
    private val opusCodec = OpusCodec()
    private val commandExecutor = CommandExecutor(application)
    val musicPlayer = MusicPlayerManager()
    val updateManager = UpdateManager(application)

    // ==================== 清唱（sing_song，「用自己的声音唱歌」v2.4.0，方案 §5/§6.5） ====================
    // 取词专用 ApiService：CommandExecutor 内的实例为 private，为不扩大其 API 面
    // （§6.2 改动清单不含 CommandExecutor），这里单独持有；OkHttpClient 为
    // ApiService companion 级单例，多实例不产生额外连接池开销。
    private val lyricApiService = ApiService()

    // sing_song 最近触发时刻（elapsedRealtime 基准；0=从未触发）。
    // 用途：① R2 误路由观测——play_music 在 SING_OVERLAP_WINDOW_MS 内跟进打 SING_OVERLAP_SUSPECT；
    // ② 🔴-1 互斥补丁——play_music 在途搜索返回后若 lastSingTriggerAtMs 晚于其请求时刻则放弃播放。
    // 线程模型（评审🟡-3 更正）：incomingJson 经 viewModelScope（Main.immediate）collect，
    // handleMcpMessage 实际运行于主线程，本字段读写均在主线程、无竞态；
    // @Volatile 保留仅为 WS 分发线程模型未来变化时的防御性兜底（当前无害）。
    @Volatile private var lastSingTriggerAtMs = 0L

    /**
     * 清唱播放守卫窗截止时刻（hotfix v2.5.1，RCA-2 §7.2-3；elapsedRealtime 基准；
     * 0=未武装）：sing_song 触发时武装为 now + [SING_SONG_GUARD_WINDOW_MS]。
     * 用途：[isSingSongPlaybackActive] 判定「当前 TTS 出声是否清唱」→ 传
     * BargeInPolicy.singSongActive（清唱期打断门槛整体 ×1.5，AEC 态 3000/降级态 2250）。
     * 收窗三路：① 任何成功识别的用户文本到达（真人接管对话，防误抬后续播报门槛）；
     * ② play_music 触发（D3 互斥，播放源切回原曲）；③ 窗口自然过期兜底。
     * 线程模型：写=主线程（sing_song/stt/play_music 分支），读=录音帧循环
     * （@Volatile 直读，与 ttsPlaybackActive 同口径）；最坏陈旧一帧（20ms），
     * 对门槛语义无影响。
     */
    @Volatile private var singSongGuardUntilMs = 0L

    // ==================== 手机自声识别控制（v2.5.0 设计 §4.0/§4.2/§4.5） ====================

    /** L2 结果层安全网（§4.2）：stt 到达时对 TTS 尾句/歌词窗口/歌名做相似度匹配 */
    private val selfEchoSttFilter = SelfEchoSttFilter()

    /** L3 限时会话（§4.5）：语音指令进入，超时/语音停止/断连退出；时钟用单调 elapsedRealtime */
    private val selfListenSession = SelfListenSession(
        timeoutMs = SELF_LISTEN_TIMEOUT_MS,
        clock = SystemClock::elapsedRealtime,
    )

    /** L3 设置页常开开关（ConfigManager.selfVoiceRecognitionEnabled 热应用镜像） */
    @Volatile private var selfListenSettingEnabled = false

    /** L3 会话心跳任务（仅会话激活期间存在；驱动 onTick 超时判定，200ms 节拍） */
    private var selfListenTickJob: Job? = null

    /**
     * 弱先验缓存（§4.0）：AudioManager.isMusicActive 跨进程查询按 200ms 限频。
     * 线程模型：pcmData.collect 运行于录音分发上下文（与 listenGate.process 同
     * 线程域），stt 分支运行于主线程——读写交错最坏情况为「陈旧 ≤200ms 的先验」，
     * 对门控语义无影响（先验本就是短时窗布尔量），不加锁。
     */
    @Volatile private var isMusicActiveCached = false
    private var isMusicActiveLastQueryMs = 0L

    /** 弱先验查询句柄（惰性单次获取，[isPhoneAudioActive] 各线程共用；API 本身线程安全） */
    private val audioManager by lazy {
        getApplication<Application>().getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    /** 设置常开位开启时刻（elapsedRealtime，常开模式的 SELF_LISTEN_SESSION duration 口径） */
    private var selfListenSettingEnabledAtMs = 0L

    /**
     * L2 参照：最近 2 句 TTS 文本（§4.2，sentence_start 累积、tts start 清空）。
     * 尾句保留窗 [ttsTailKeepUntilMs]：播报出声结束后 3s 内仍作为匹配参照
     * （真实下降沿取自 audioPlayer.isPlayingState，见其 collector）。
     */
    private val ttsRecentSentences = ArrayDeque<String>(2)
    // @Volatile（v2.5.2 修复②补充）：TTS 粘滞看门狗（[consumeTtsStickyReset]）
    // 会在录音帧循环线程补写下降沿时刻（与 collector 主线程写交错，防 32 位
    // ART Long 撕裂，同 ListenGatePolicy.lastGateOpenMomentMs 的修复口径）
    @Volatile
    private var ttsTailKeepUntilMs = 0L

    // 热词唤醒检测器（检测"珩杬"自动触发聆听）
    private var wakeWordDetector: com.xiaozhi.android.audio.WakeWordDetector? = null
    private var wakeWordJob: kotlinx.coroutines.Job? = null

    // 更新提醒状态：非 null 表示有可用更新，UI 在设置入口显示红点提醒
    private val _updateInfo = MutableStateFlow<UpdateManager.UpdateResult?>(null)
    val updateInfo: StateFlow<UpdateManager.UpdateResult?> = _updateInfo

    // ==================== 更新强提醒（v2.3.13 §4.2 版本差距分 + 问题触发） ====================
    /** 强提醒弹窗状态：非 null = UI 必弹全屏级 AlertDialog（差距 ≥3 启动必弹 / 已知问题触发置顶） */
    data class ForceUpdatePrompt(
        val result: UpdateManager.UpdateResult,
        /** 触发原因：VERSION_GAP=版本差距分；KNOWN_ISSUE=用户遇到新版已修复的问题 */
        val reason: Reason,
    ) {
        enum class Reason { VERSION_GAP, KNOWN_ISSUE }
    }

    private val _forceUpdatePrompt = MutableStateFlow<ForceUpdatePrompt?>(null)
    val forceUpdatePrompt: StateFlow<ForceUpdatePrompt?> = _forceUpdatePrompt

    /** 本会话已弹过强提醒的远端 versionCode（进程内存级 → 每次启动复弹、同版本会话只弹一次） */
    private var lastForcePromptedRemoteVersionCode = -1

    /** 连续空识别计数（问题触发强提醒：**连续** ≥2 次 = 疑似踩中旧版已知问题）。
     *  评审 🔴-1 修复：任一次成功识别（非空 stt）即清零——否则退化为"进程累计"，
     *  正常用户第 2 次空识别起每次都弹模态升级建议，高频打断对话 */
    private var emptySttStreak = 0

    /** 本会话已弹过「已知问题」升级建议的远端 versionCode（评审 🔴-1 会话级哨兵）：
     *  与 [lastForcePromptedRemoteVersionCode] 同款语义——同一远端版本一个会话
     *  （进程生命周期）只弹一次，用户点「稍后再说」后不再被后续触发点反复打断 */
    private var lastKnownIssuePromptedRemoteVersionCode = -1

    // UI state
    private val _deviceState = MutableStateFlow(DeviceState.IDLE)
    val deviceState: StateFlow<DeviceState> = _deviceState

    private val _logMessages = MutableStateFlow<List<String>>(emptyList())
    val logMessages: StateFlow<List<String>> = _logMessages

    // [MicDiag] 诊断快照独立缓冲（2026-10-18 用户反馈：诊断快照影响连接日志观感）：
    // 快照不再写入用户可见的 logMessages，改存此处——诊断记录保留，
    // 供调试/开发者模式订阅查看（logcat 双通道输出不受影响，排障闭环不中断）
    private val _micDiagLogs = MutableStateFlow<List<String>>(emptyList())
    val micDiagLogs: StateFlow<List<String>> = _micDiagLogs

    private val _emotion = MutableStateFlow("neutral")
    val emotion: StateFlow<String> = _emotion

    private val _sessionId = MutableStateFlow<String?>(null)
    val sessionId: StateFlow<String?> = _sessionId

    private var isRunning = false
    private var audioChannelOpened = false
    // 是否已自动开启过聆听（每次进入APP只自动开启一次，避免反复打断）
    private var hasAutoStartedListening = false

    // ==================== 打断灵敏度治理（v2.3.9）：Barge-in 判定 + 聆听上传门槛 ====================
    // 旧实现（内联 RMS 判定：绝对阈值 500 + 8 帧约 160ms）过灵敏，环境噪音与
    // TTS 回声都会触发打断，形成「噪音→识别→应答→误打断」循环。
    // 治理：判定逻辑下沉为纯 Kotlin 策略类（可单测），VM 只做状态接线——
    //  - [BargeInPolicy]：能量门槛 500→1000、时长门槛 160ms→480ms（有效人声才允许打断）、
    //    TTS start 豁免窗 1s→1.5s、触发冷却 2s（防抖）、基线下限 150→300；
    //  - [ListenGatePolicy]：聆听期间低于门槛的噪音不再上传（收紧识别触发条件），
    //    带预滚防丢语音起始、带 keepalive 防 1005 空闲断链、带 holdoff 挡回声尾音。
    // 参数语义与根因详见各类注释。
    private val bargeInPolicy = BargeInPolicy()
    // v2.3.13 §2.1：启用「底噪 EMA 自适应门槛 + silero VAD 佐证」三件套，
    // 替代固定 RMS 400 的一刀切——安静房轻声整句不再被挡在门外（识别不到的
    // 主要根因），嘈杂房门槛仍封顶 400（抗噪效果不回退）。参数与语义见策略类注释。
    private val listenGate = ListenGatePolicy.adaptive()
    // 播放器是否正在实际出声（AudioPlayer.isPlayingState 回放最新值）：
    // 传入 [BargeInPolicy.process] 用于回声余量判定（播放中→更高能量门槛）
    // v2.5.2 修复②（P0）：AudioPlayer 增加 TTS 自然播完判定（静默窗 600ms），
    // 本标志的真实下降沿（播完 600ms 后）由此恢复——旧实现仅打断/destroy 才发
    // false，首轮 TTS 后本标志永久粘滞 true，是 P0 误判「音乐播放中」的主根因
    @Volatile
    private var ttsPlaybackActive = false
    // 最后一次 TTS 音频投喂时刻（elapsedRealtime；[handleIncomingAudio] 解码成功
    // 即更新）：[consumeTtsStickyReset] 据此判定 ttsPlaybackActive 是否粘滞
    // （要求 b「超时自动复位」）。写侧主线程（incomingAudio collector），读侧
    // 录音帧循环/VAD 线程，@Volatile 保证可见性。
    @Volatile
    private var lastTtsAudioFedElapsedMs = 0L
    // 应用内音乐进入 LOADING 态的时刻（elapsedRealtime；0=不在 LOADING）。
    // musicPlayer.playState collector 维护（主线程），供 [isPhoneAudioActive]
    // 做 LOADING 宽限判定（防 LOADING 粘滞，要求 b）。跨线程读 → @Volatile。
    @Volatile
    private var musicLoadingSinceElapsedMs = 0L
    // ==================== v2.5.2 修复②（P0）会话级「播放先验静音反证」 ====================
    // 修复要求 c「静音/无音频场景必须恢复正常聆听识别」：播放先验声称播放中、
    // 但聆听会话内连续 [PLAYBACK_PRIOR_SILENCE_RESET_FRAMES] 帧无任何达常规门槛
    // 的音频、且本会话 listenGate 从未拦下达阈帧（playbackGateBlockedLoudFrames==0，
    // 无真实播放回声证据）→ 判定先验误判，置位 [playbackPriorSuspended]，本会话
    // 剩余时间强制按非播放期门控（恢复正常聆听语义）。每次聆听会话启动复位。
    // 线程模型：写侧仅录音帧循环线程（与 listenGate.process 同域）+ 会话启动复位
    // （主线程）；读侧帧循环/主线程 → @Volatile。
    @Volatile
    private var playbackPriorSuspended = false
    private var playbackPriorSilentStreakFrames = 0
    // 调试：SPEAKING 期间每隔若干帧打印一次 RMS/基线，便于真机排查
    private var vadDebugCounter = 0

    // ==================== 端点自适应收尾（v2.3.9.1「说完→出结果」提速） ====================
    // 根因：v2.3.9 把本地 VAD 静音判定固定收紧到 1.6s，所有用户说完后都要等满
    // 1.6s 才 stopListening 通知服务端出结果。优化：静音判定回调 1.2s（切段）+
    // [EndpointGracePolicy] 弹性宽限（300-400ms 自适应）负责"真的说完了"的收尾——
    // 宽限期内续说不停机（句中停顿不切断），宽限满才通知服务端，治理效果不回退。
    // 帧级续说撤销收尾后必须补挂「尾扫兜底计时」（评审 🔴-1，见 scheduleEndpointTailScan），
    // 保证短促噪音不成段时也能兜底收尾，聆听态永不永久挂起。
    // VM 只做状态接线；世代/在途判定下沉 [EndpointGraceCoordinator]（纯逻辑可单测），
    // 伸缩规则见 [EndpointGracePolicy] 类注释。
    private val endpointGrace = com.xiaozhi.android.audio.EndpointGracePolicy()
    /** 端点收尾状态机：世代核对 + 在途收尾判定 + 宽限伸缩联动（VAD 线程/主线程混用，内部原子化） */
    private val endpointCoordinator = com.xiaozhi.android.audio.EndpointGraceCoordinator(endpointGrace)
    /** 在途的收尾任务句柄：用户手动停止/新会话启动时撤销，防止误杀新聆听会话 */
    @Volatile
    private var pendingEndpointJob: Job? = null
    /** 最近一次端点干净收尾时刻（elapsedRealtime）：供「收尾后秒续说→上调宽限」判定 */
    @Volatile
    private var lastEndpointFinalizeElapsed = 0L
    /**
     * 最近一次 TTS 实际出声结束时刻（elapsedRealtime）：供聆听会话启动时的
     * 回声风险分级判定（holdoff）与 [TTS_ECHO_DECAY_MS] 守门起点。
     * @Volatile（v2.5.1 起既有；v2.5.2 评审建议②补齐注释口径）：写点为主线程
     * isPlayingState collector 下降沿 + v2.5.2 新增的录音帧循环线程写点
     * （[consumeTtsStickyReset] 粘滞复位补下降沿），跨线程交错写并防
     * 32 位 ART Long 撕裂，口径同 [ttsTailKeepUntilMs]。
     */
    @Volatile
    private var lastTtsPlaybackEndElapsed = 0L

    private val _otaStatus = MutableStateFlow<String?>(null)
    val otaStatus: StateFlow<String?> = _otaStatus

    // ==================== 本地 VAD（sherpa-onnx） ====================
    // 客户端 VAD：说完话自动停止识别，不再依赖服务端判定。
    // 注：「人物识别（声纹）」已彻底移除（2026-09 派单）：其 CAM++ 模型加载
    //   （28MB / 1-2s）与每句串行推理原本拖慢「说完→出结果」链路，现已连同
    //   模型资产、配置项、设置页 UI 一并清除，不留开关；老用户本地残留的
    //   声纹档案由 [com.xiaozhi.android.audio.LegacySpeakerDataCleaner] 一次性清理。
    // R2（评审复评 🟡）：跨线程读写——录音回调线程 feed 分发读、VAD worker 回调链路
    // 间接读、主线程写（init/fatal 摘除/重建赋值），@Volatile 保证可见性与禁止重排序
    @Volatile
    private var speechEndDetector: com.xiaozhi.android.audio.SpeechEndDetector? = null
    @Volatile private var vadAutoStopEnabled = true

    // 防止 init() 被重复调用（Compose 重组会多次执行），避免重复 collect 和连接
    private var isInitialized = false

    fun init() {
        if (isInitialized) return
        isInitialized = true
        // 注册到 Application，供桌面宠物点击时触发聆听
        (getApplication<Application>() as? XiaozhiApp)?.lastViewModel = this

        // ===== B2 回调接入：AudioRecorder 首帧实证事件 → 观测 + 兜底提示 =====
        // 注：回调在 AudioRecorder 的 IO 读帧协程里触发，需切主线程操作 UI 状态
        audioRecorder.onSilentRebuild = { round ->
            viewModelScope.launch(Dispatchers.Main) {
                dumpMicDiagnostics("FIRST_FRAME_SILENT_R$round")
                addLog("⚠️ 检测到麦克风静音，已快速重建采集（第 $round/${MicSelfHealPolicy.MAX_SILENT_ROUNDS} 轮）...")
            }
        }
        audioRecorder.onMicSeized = {
            viewModelScope.launch(Dispatchers.Main) {
                // B2 轮次上限触发：连续 3 轮首帧仍全零 → 不再无限自愈，明确提示并复位。
                // v2.3.13 §3.2：APP 在后台时按「后台权限引导」文案提示（while-in-use
                // 策略下后台采集被系统静音，「始终允许」比"关闭占用应用"更对症）
                dumpMicDiagnostics("FIRST_FRAME_SILENT_GIVE_UP")
                addLog(selfHealGiveUpMessage())
                // §4.2.3 问题触发强提醒：麦克风占用是新版已修复/缓解的问题
                nudgeKnownIssueUpdate()
                if (_deviceState.value == DeviceState.LISTENING) {
                    stopListening()
                }
            }
        }
        // B5 观测埋点：VOICE_COMMUNICATION 持续全零触发音源降级（设备级路由问题证据）
        audioRecorder.onSourceEscalated = {
            viewModelScope.launch(Dispatchers.Main) {
                dumpMicDiagnostics("SOURCE_ESCALATED_TO_MIC")
            }
        }

        // 后台初始化本地 VAD（IO 线程加载模型，不阻塞连接），
        // 并顺带一次性清理历史版本遗留的声纹档案（人物识别已移除）
        initSpeechModules()

        viewModelScope.launch {
            // 同步初始化：只做本地配置，秒返回，不发起网络请求
            configManager.initializeClientId()
            activationService.initializeSync()

            // 立即用当前配置（默认或上次的）连接 WebSocket，不等 OTA
            addLog("🚀 启动连接...")
            startConnection()

            // OTA 在后台异步执行，不阻塞 UI
            viewModelScope.launch(Dispatchers.IO) {
                addLog("🔄 后台获取OTA配置...")
                val otaResult = activationService.fetchOtaAsync()
                when (otaResult) {
                    "activated" -> {
                        addLog("✅ 设备已激活，配置已更新，重新连接...")
                        webSocketManager.disconnect()
                        kotlinx.coroutines.delay(300)
                        startConnection()
                    }
                    "need_code" -> {
                        addLog("📋 设备未激活，请到 xiaozhi.me 输入验证码")
                    }
                    else -> {
                        val otaErr = activationService.otaError.value
                        if (otaErr != null) {
                            _otaStatus.value = otaErr
                            addLog("⚠️ $otaErr")
                        }
                    }
                }
            }
        }

        // Observe activation state
        viewModelScope.launch {
            activationService.activationState.collect { state ->
                if (state == ActivationService.ActivationState.ACTIVATION_SUCCESS) {
                    _otaStatus.value = null
                    startConnection()
                }
            }
        }

        // Observe WebSocket messages
        viewModelScope.launch {
            webSocketManager.incomingJson.collect { message ->
                handleJsonMessage(message)
            }
        }

        // Observe WebSocket audio
        viewModelScope.launch {
            webSocketManager.incomingAudio.collect { audioData ->
                handleIncomingAudio(audioData)
            }
        }

        // Observe WebSocket connection state
        viewModelScope.launch {
            webSocketManager.connectionState.collect { state ->
                when (state) {
                    WebSocketManager.ConnectionState.CONNECTED -> {
                        addLog("✅ 服务器已连接")
                        _deviceState.value = DeviceState.IDLE
                    }
                    WebSocketManager.ConnectionState.CONNECTING -> {
                        if (!isRunning) {
                            addLog("🔄 正在连接服务器...")
                        }
                        _deviceState.value = DeviceState.CONNECTING
                    }
                    WebSocketManager.ConnectionState.DISCONNECTED -> {
                        // v2.5.0 §4.5 边界：断连强制退出自声识别会话（防状态悬挂——
                        // 会话语义是「手机自声与真人声一起上传识别」，通道已断则无意义）
                        if (selfListenSession.isActive) {
                            finishSelfListenSession(SelfListenSession.DISCONNECT)
                        }
                        if (isRunning) {
                            val reason = webSocketManager.disconnectReason.value
                            if (reason != null) {
                                addLog("❌ 连接断开: ${reason.take(60)}")
                            } else {
                                addLog("❌ 连接已断开")
                            }
                            _deviceState.value = DeviceState.IDLE
                        }
                    }
                }
            }
        }

        // Observe audio recorder data
        viewModelScope.launch {
            audioRecorder.pcmData.collect { pcm ->
                when (_deviceState.value) {
                    DeviceState.LISTENING -> {
                        // 本地 VAD：喂给端点检测器（说完话自动停止，仅在 arm 状态消费；
                        // 端点检测需要完整音频，不受上传门槛影响）
                        speechEndDetector?.feed(pcm)
                        // 正常聆听：上传音频前先过 [ListenGatePolicy] 门槛——
                        // 低于门槛的环境噪音不再上传（收紧"识别触发条件"，
                        // 噪音不再被服务端当作语音转写），开门瞬间回放预滚不丢语音起始
                        if (audioChannelOpened) {
                            val nowMs = SystemClock.elapsedRealtime()
                            val rms = BargeInPolicy.rmsOf(pcm)
                            // v2.3.13 §2.1：VAD 佐证双条件——透传 silero 实时语音状态
                            // 供「观察放行」降级路径使用（能量门槛把真人轻声整句挡住
                            // 时，VAD 持续检出人声 ≥1s 即可信放行）；检测器未就绪
                            // （模型加载中）按无 VAD 处理，保持能量主路径不受影响
                            val vadActive = speechEndDetector?.isVadSpeechActive() ?: false
                            // v2.5.0 §4.6-3 播放感知门控接线：手机发声中（强/弱先验
                            // 聚合）传 playbackActive，L1 在播放期抬升开门门槛/禁 VAD
                            // 佐证；hotfix v2.5.1（RCA-1，SRE v4 §7.1-a）：旁路口径由
                            // [SelfListenSession.composeSelfListenBypass] 场景裁决——
                            // 限时会话照旧；常开位仅「音乐发声期且无 TTS」旁路，
                            // TTS/清唱播放期保留抬升门控（旧语义「常开=等效永久会话」
                            // 整体旁路已废弃，见 isSelfListenBypassed 注释）。非播放期
                            // 两参均为 false → 与 v2.3.13 逐字节等价（黄金对照门禁）。
                            // v2.5.2 修复②（P0，要求 a/c）：聆听语境先验消费点改用
                            // [isPhoneAudioActiveForListening]——叠加会话级静音反证
                            // 悬挂位（先验误判时本会话强制恢复非播放期门控，正常
                            // 聆听语义全部回来）；SPEAKING 打断判定（下方分支）仍用
                            // 原始聚合先验，回声余量语义不受悬挂影响（RCA-2 不回退）
                            val playbackActive = isPhoneAudioActiveForListening()
                            val selfListenActive = isSelfListenBypassed()
                            // v2.5.2 修复②（P0，要求 b/c）：会话级静音反证看门狗——
                            // 先验声称播放中但持续无声（无真实播放回声证据）时计时，
                            // 满 3s 判误判并置位悬挂（见 [updatePlaybackPriorSilenceWatch]）
                            updatePlaybackPriorSilenceWatch(nowMs, rms, vadActive, playbackActive, selfListenActive)
                            for (frame in listenGate.process(
                                    nowMs, rms, pcm, vadActive,
                                    playbackActive = playbackActive,
                                    selfListenActive = selfListenActive
                            )) {
                                val encoded = opusCodec.encode(frame)
                                if (encoded != null) {
                                    webSocketManager.sendAudio(encoded)
                                }
                            }
                        }
                    }
                    DeviceState.SPEAKING -> {
                        // AI 播报期间：用 [BargeInPolicy] 判定"有效人声"（时长+能量双门槛，
                        // 播放中叠加回声余量）才允许自动打断，环境噪音与 TTS 回声不再中断输出
                        val nowMs = SystemClock.elapsedRealtime()
                        val rms = BargeInPolicy.rmsOf(pcm)
                        // hotfix v2.5.1（RCA-2，SRE v4 §7.2-1）：打断判定接聚合先验——
                        // 旧实现只喂 ttsPlaybackActive，外部/应用内音乐播放期被按
                        // 「无回声」处理（与 L1 门的聚合口径割裂，报告 §RCA-5）；
                        // 新实现音乐期同样带回声余量。isMusicActiveLimited 为 200ms
                        // 限频弱先验，帧循环直查安全（同 L1 接线 §4.0 口径）
                        val playbackActive = isPhoneAudioActive()
                        vadDebugCounter++
                        if (vadDebugCounter >= 75) {
                            vadDebugCounter = 0
                            // hotfix 125.1（§1.2 观测最小集）：观测行补降级态 src 标记，
                            // 供真机门禁②③按日志归因（rms/baseline/src 三元组留档）；
                            // hotfix v2.5.1：补 phoneAudio 聚合先验值（归因音乐期误打断）
                            Log.d(TAG, "Barge-in 观测: rms=$rms baseline=${bargeInPolicy.baseline} playing=$ttsPlaybackActive phoneAudio=$playbackActive singSong=${isSingSongPlaybackActive(nowMs)} src=${if (audioRecorder.isEchoUnguarded()) "MIC(降级/保真)" else "VC(AEC)"}")
                        }
                        // hotfix 125.1（§1.2 接线，Rev 2）：透传「无硬件回声抑制」状态——
                        // 音源降级态（P1-A 粘性 MIC）/FAITHFUL 模式时打断门槛差异化
                        // （degradedEchoAbsoluteFactor=1.5）并激活 echoGuard 熔断器；
                        // AEC 正常态 micDegraded=false，打断参数零变化（误打断治理
                        // 不回退）。每帧两次 @Volatile 读（纳秒级），无锁无状态。
                        // hotfix v2.5.1（RCA-2 §7.2-1/§7.2-3）：
                        //  - playbackActive 改传聚合先验 [isPhoneAudioActive]（勿因
                        //    默认参数兼容漏接——旧位置参数 ttsPlaybackActive 已废弃）；
                        //  - singSongActive 接清唱播放守卫（[isSingSongPlaybackActive]），
                        //    清唱期打断门槛整体 ×1.5（AEC 3000/降级 2250）。
                        if (bargeInPolicy.process(
                                nowMs, rms, playbackActive,
                                micDegraded = audioRecorder.isEchoUnguarded(),
                                singSongActive = isSingSongPlaybackActive(nowMs)
                            )
                        ) {
                            // echoGuard TRIP 观测行（§1.2 观测最小集）：熔断发生时
                            // 输出 ECHO_GUARD_TRIP{rAvg, qFlat, newThreshold} 留档
                            // （SRE P2 数据锚点 + 真机门禁③ 熔断止损验证依据）
                            bargeInPolicy.consumeGuardTrip()?.let { trip ->
                                addLog("🛡 ECHO_GUARD_TRIP rAvg=${"%.0f".format(trip.rAvg)} qFlat=${"%.0f".format(trip.qFlat)} newThreshold=${"%.0f".format(trip.newThreshold)}（回声熔断，本会话打断门槛已抬升）")
                                Log.i(TAG, "ECHO_GUARD_TRIP{rAvg=${trip.rAvg}, qFlat=${trip.qFlat}, newThreshold=${trip.newThreshold}}")
                            }
                            addLog("🔊 检测到有效人声（能量+持续时长达标），自动打断")
                            interruptSpeaking()
                        }
                    }
                    else -> { /* IDLE / CONNECTING 不处理 */ }
                }
            }
        }

        // 播放器出声状态：回放最新值，供 [BargeInPolicy] 做回声余量判定；
        // 出声→静音的下降沿记录 [lastTtsPlaybackEndElapsed]，
        // 供聆听会话启动时的 holdoff 回声风险分级（v2.3.9.1 首包提速）
        viewModelScope.launch {
            audioPlayer.isPlayingState.collect { playing ->
                if (!playing && ttsPlaybackActive) {
                    lastTtsPlaybackEndElapsed = SystemClock.elapsedRealtime()
                    // v2.5.0 §4.2：TTS 尾句参照保留窗——播报出声真实结束（而非
                    // 服务端 tts stop 消息，其早于本端缓冲播完）后 3s 内，
                    // 尾句文本仍作为 L2 匹配参照（兜长混响尾音，§6-R7）
                    ttsTailKeepUntilMs = lastTtsPlaybackEndElapsed + TTS_TAIL_KEEP_MS
                }
                ttsPlaybackActive = playing
            }
        }

        // v2.5.2 修复②（P0·要求 b）：应用内音乐 LOADING 时刻跟踪——为
        // [isPhoneAudioActive] 的 LOADING 宽限判定供时钟锚点（LOADING 超过
        // [MUSIC_LOADING_GRACE_MS] 仍未出声 → 不再视作播放中，防 prepared
        // 永不回调/网络挂起时 LOADING 状态粘滞挡住聆听）。仅主线程写。
        viewModelScope.launch {
            musicPlayer.playState.collect { state ->
                musicLoadingSinceElapsedMs = if (state == MusicPlayerManager.PlayState.LOADING) {
                    if (musicLoadingSinceElapsedMs == 0L) SystemClock.elapsedRealtime() else musicLoadingSinceElapsedMs
                } else {
                    0L
                }
            }
        }

        // 热词唤醒：IDLE 状态持续检测"珩杬"，检测到自动开始聆听
        viewModelScope.launch {
            _deviceState.collect { state ->
                // 本地 VAD 门控：仅聆听状态下检测语音结束
                val detector = speechEndDetector
                if (state == DeviceState.LISTENING) detector?.arm() else detector?.disarm()
                wakeWordJob?.cancel()
                when (state) {
                    DeviceState.IDLE -> {
                        // 延迟启动，避免 TTS 结束后自动继续聆听的短暂 IDLE 误触发
                        wakeWordJob = viewModelScope.launch {
                            kotlinx.coroutines.delay(2000)
                            if (_deviceState.value == DeviceState.IDLE) {
                                startWakeWordDetection()
                            }
                        }
                    }
                    else -> {
                        wakeWordDetector?.stop()
                    }
                }
            }
        }

        // 启动后自动检查更新（延迟 3 秒，避免与启动连接争抢网络）
        viewModelScope.launch {
            kotlinx.coroutines.delay(3000)
            checkForUpdates()
        }
    }

    /**
     * 启动热词检测（热词识别是本地 SpeechRecognizer，不依赖服务器连接）。
     * SpeechRecognizer 占用麦克风，需确保 AudioRecorder 已停止。
     *
     * v2.3.7 回归修复：允许在 DISCONNECTED 状态运行。
     * 原因：服务端对长时间无上行音频的连接会主动断开（1005 现象），
     * 修复后为避免重连刷屏会在确认空闲后暂停自动重连（见 WebSocketManager），
     * 若热词仍被 CONNECTED 门控，断连期间热词将静默失效。
     * 放开后：热词持续可用，唤醒后经 startListening 的重连流程按需恢复连接。
     */
    private fun startWakeWordDetection() {
        val wsState = webSocketManager.connectionState.value
        if (wsState != WebSocketManager.ConnectionState.CONNECTED &&
            wsState != WebSocketManager.ConnectionState.DISCONNECTED
        ) return
        if (!audioChannelOpened) return
        if (wakeWordDetector == null) {
            wakeWordDetector = com.xiaozhi.android.audio.WakeWordDetector(
                context = getApplication(),
                onWakeWordDetected = {
                    addLog("🔔 检测到唤醒词「珩杬」，开始聆听...")
                    wakeWordDetector?.stop()
                    viewModelScope.launch {
                        kotlinx.coroutines.delay(500)
                        startListening()
                    }
                }
            )
            // B3：权限不足 / 连续音频错误导致热词检测停止自动重启时，给用户明确提示
            wakeWordDetector?.onErrorFatal = { message ->
                viewModelScope.launch(Dispatchers.Main) { addLog("❌ $message") }
            }
        }
        wakeWordDetector?.start()
    }

    /**
     * 检查更新（手动或自动触发）。
     * 检测到新版本时填充 [updateInfo]，UI 据此在设置入口显示红点提醒；
     * v2.3.13 §4.2.1：版本差距 ≥3 时额外触发启动强提醒弹窗（同版本会话只弹一次）。
     */
    fun checkForUpdates() {
        if (updateManager.updateState.value == UpdateManager.UpdateState.CHECKING ||
            updateManager.updateState.value == UpdateManager.UpdateState.DOWNLOADING) {
            return
        }
        addLog("🔄 检查更新...")
        updateManager.checkForUpdates { result ->
            if (result.hasUpdate) {
                addLog("✨ 发现新版本: ${result.versionName}")
                _updateInfo.value = result
                // §4.2.1 差距分：差 ≥3 必弹（同版本会话只弹一次，重启后复弹）
                val nudge = VersionNudgePolicy.decide(result.localVersionCode, result.versionCode)
                if (nudge == VersionNudgePolicy.NudgeLevel.FORCE_PROMPT &&
                    VersionNudgePolicy.shouldPromptAgain(lastForcePromptedRemoteVersionCode, result.versionCode)
                ) {
                    lastForcePromptedRemoteVersionCode = result.versionCode
                    _forceUpdatePrompt.value = ForceUpdatePrompt(result, ForceUpdatePrompt.Reason.VERSION_GAP)
                }
            } else {
                addLog("✅ 当前已是最新版本")
                _updateInfo.value = null
                // §4.2.4 检查失败可见化：全源失败（ERROR）时给出浏览器兜底直链，
                // 不再让"检查更新"静默失败（老版本用户唯一的自助升级路径）
                if (updateManager.updateState.value == UpdateManager.UpdateState.ERROR) {
                    addLog("⚠️ 更新检查失败（网络受限？）。可在浏览器打开下载页手动获取最新版：${UpdateManager.BROWSER_RELEASES_URL}")
                }
            }
        }
    }

    /** 关闭强提醒弹窗（「稍后再说」）；同版本本会话不再复弹（lastForcePromptedVersionCode 已记录） */
    fun dismissForceUpdatePrompt() {
        _forceUpdatePrompt.value = null
    }

    /** 强提醒弹窗「立即更新」：按设备 ABI 分包地址直接进入下载流程 */
    fun downloadLatestUpdate() {
        val prompt = _forceUpdatePrompt.value ?: return
        val info = prompt.result
        addLog("⬇️ 开始下载 v${info.versionName}...")
        updateManager.downloadUpdate(info.downloadUrl, info.sha256)
        _forceUpdatePrompt.value = null
    }

    /**
     * 问题触发强提醒（§4.2.3）：用户踩中「已知且新版已修复」的问题时置顶弹窗——
     * 比差距分更精准（不打扰问题用户以外的任何场景）：
     *  - B2 首帧实证放弃自愈（麦克风被占用的典型终态）；
     *  - B2 健康检查放弃自愈（同上）；
     *  - 连续 ≥2 次空识别（疑似全零音频送达服务端的典型症状）。
     * 前提：此前检查过更新且确有新版本（否则无从谈"新版已修复"）。
     * 评审 🔴-1：加会话级哨兵——同一远端版本每会话至多弹一次，三个触发点共享
     * 该去重（用户关掉弹窗后不再被反复弹模态打断）。
     */
    private fun nudgeKnownIssueUpdate() {
        val info = _updateInfo.value ?: return
        if (!info.hasUpdate) return
        // 评审 🔴-1：会话级哨兵——同一远端版本本会话只弹一次（复用 VERSION_GAP 的
        // shouldPromptAgain 语义），用户点「稍后再说」后不再被后续空识别/自愈放弃反复打断
        if (!VersionNudgePolicy.shouldPromptAgain(lastKnownIssuePromptedRemoteVersionCode, info.versionCode)) return
        lastKnownIssuePromptedRemoteVersionCode = info.versionCode
        _forceUpdatePrompt.value = ForceUpdatePrompt(info, ForceUpdatePrompt.Reason.KNOWN_ISSUE)
    }

    private suspend fun startConnection() {
        val wsUrl = configManager.getWebsocketUrl()
        val token = configManager.getAccessToken()
        val deviceId = configManager.getDeviceId() ?: "android-device"
        val clientId = configManager.getClientId()

        addLog("🔗 服务器: $wsUrl")
        addLog("🆔 设备ID: $deviceId")
        Log.i(TAG, "Connecting: wsUrl=$wsUrl, deviceId=$deviceId, clientId=$clientId")
        webSocketManager.configure(wsUrl, token, deviceId, clientId)
        webSocketManager.connect()
        isRunning = true

        // Initialize Opus codec
        // v2.3.13 §2.2 音源开关配套：「识别保真」(FAITHFUL) 模式下编码器切换为
        // OPUS_APPLICATION_AUDIO + 24kbps（不做语音增强，保真原始频谱）；
        // AUTO 模式维持 VOIP（与 v2.3.12 一致）。suspend 读取同时刷新 companion
        // 缓存，供 AudioRecorder.start() 同步消费（两者口径一致，见 ConfigManager）
        val faithful = configManager.getMicSourceMode() == ConfigManager.MicSourceMode.FAITHFUL
        // P1-A 止血配套：suspend 回读音源降级标志（mic_source_degraded）并回填
        // companion 缓存——AudioRecorder.start()（录音 IO 线程）靠 Sync 读消费。
        // 此处位于首次 startListening 之前，保证曾降级设备（VOICE_COMMUNICATION
        // 持续全零的机型）冷启动后第一句起即直接以 MIC 建源，消除会话开头丢音。
        // 存量用户无此键 → false，行为不变。
        configManager.getMicSourceDegraded()
        opusCodec.initialize(faithful)
        audioPlayer.start()
    }

    private fun handleJsonMessage(message: String) {
        try {
            val data = json.parseToJsonElement(message).jsonObject
            val type = data["type"]?.jsonPrimitive?.content ?: return

            when (type) {
                "hello" -> {
                    // Server hello response
                    Log.i(TAG, "Server hello received")
                    val sessionId = data["session_id"]?.jsonPrimitive?.content
                    if (sessionId != null) {
                        webSocketManager.updateSessionId(sessionId)
                        _sessionId.value = sessionId
                    }
                    audioChannelOpened = true
                    addLog("✅ 音频通道已就绪")
                    // 进入APP后自动开始聆听（仅首次），说话即识别内容
                    if (!hasAutoStartedListening) {
                        hasAutoStartedListening = true
                        viewModelScope.launch {
                            kotlinx.coroutines.delay(300)
                            if (_deviceState.value == DeviceState.IDLE) {
                                tryStartListeningInternal()
                            }
                        }
                    }
                }

                "mcp" -> {
                    // MCP protocol messages - must respond to requests
                    handleMcpMessage(data)
                }

                "tts" -> {
                    // TTS state changes
                    val state = data["state"]?.jsonPrimitive?.content
                    when (state) {
                        "start" -> {
                            // v2.5.0 §4.2：新播报开启 → 尾句参照集合换血（旧播报的
                            // 尾句对新回声不再有参照意义；本播报句子随后经
                            // sentence_start 重新累积），尾句保留窗同步失效
                            ttsRecentSentences.clear()
                            ttsTailKeepUntilMs = 0L
                            _deviceState.value = DeviceState.SPEAKING
                            // v2.3.10：TTS 开始 = 两个等待窗口全部解除（无论 stt 是否
                            // 先到——服务端也可能直接开说），撤销所有结果等待看门狗
                            cancelResultWaitWatchdogs()
                            // 重置播放器：清除上一轮打断后可能残留的音频，恢复播放
                            audioPlayer.resetForNewPlayback()
                            // TTS 开始：开启豁免窗（1.5s，旧实现实际只有 1s）——
                            // AEC 收敛期 + TTS 开场能量冲击期不判定打断、不吸基线，
                            // 防止自身回声被误判为用户语音（见 [BargeInPolicy] 类注释）
                            bargeInPolicy.onTtsStart(SystemClock.elapsedRealtime())
                            // 保持/启动麦克风录音，用于自动打断检测
                            if (!audioRecorder.isRunning()) {
                                audioRecorder.start()
                            }
                            addLog("AI 正在说话...")
                        }
                        "stop" -> {
                            _deviceState.value = DeviceState.IDLE
                            // AI 说完后停止麦克风（节省电量）
                            audioRecorder.stop()
                            addLog("AI 说话结束")
                            // 自动连续对话：0.4 秒后自动重新进入聆听
                            viewModelScope.launch {
                                kotlinx.coroutines.delay(400)
                                // 仅在仍处于 IDLE 且连接正常时自动开启聆听
                                if (_deviceState.value == DeviceState.IDLE &&
                                    webSocketManager.connectionState.value == WebSocketManager.ConnectionState.CONNECTED &&
                                    audioChannelOpened) {
                                    addLog("🔄 自动继续聆听，可直接说话")
                                    tryStartListeningInternal()
                                }
                            }
                        }
                        "sentence_start" -> {
                            val text = data["text"]?.jsonPrimitive?.content ?: ""
                            // v2.5.0 §4.2：TTS 尾句参照累积——保留最近 2 句（滚动），
                            // 供 L2 兜「播报尾音残余被 ASR 转写回来」场景；
                            // 空白句（防御）不入列
                            if (text.isNotBlank()) {
                                if (ttsRecentSentences.size >= 2) {
                                    ttsRecentSentences.removeFirst()
                                }
                                ttsRecentSentences.addLast(text)
                            }
                            addLog("AI: $text")
                        }
                    }
                }

                "stt" -> {
                    // Speech-to-text results
                    val text = data["text"]?.jsonPrimitive?.content ?: ""
                    if (text.isNotEmpty()) {
                        // ===== v2.5.0 §4.2 L2 结果层安全网（SelfEchoSttFilter） =====
                        // 兜 L1 两个已知漏放：音乐动态突变瞬间 EMA 滞后误开门、AEC 失效
                        // 机型 TTS 长混响尾音跨过 holdoff。命中 → 本地拦截：不切
                        // THINKING、不执行本地命令、不弹「用户:」前缀提示，状态留在
                        // WAITING_RESULT 等服务端后续消息（能力边界：listen stop 已
                        // 上报，stt→LLM→tts 是服务端内部流程，客户端拦不住 AI 应答，
                        // 仅防本地命令误执行 + UI 污染 + 漏放观测，§6-R4）。
                        // selfListenActive（旁路口径）时过滤器内部直通放行。
                        // hotfix v2.5.1（RCA-1，SRE v4 §7.1-a）：直通口径换场景护栏
                        // 裁决 [isSelfListenBypassed]——常开+TTS/清唱播放期不再直通，
                        // L2 恢复「播报/清唱尾句回声」匹配（安全网复位）；常开+音乐
                        // 发声期直通保持（歌词识别是常开诉求本身）。
                        val echoVerdict = selfEchoSttFilter.isSelfEcho(
                            text, buildPlaybackEchoContext(), isSelfListenBypassed()
                        )
                        if (echoVerdict.isSelfEcho) {
                            // 埋点口径（§6.5）：sim=综合相似度（三判据最大值），
                            // source=tts|music 归因 L1 的两条漏放路径
                            Log.i(TAG, "SELF_ECHO_STT_FILTERED{sim=${"%.2f".format(echoVerdict.similarity)}, source=${echoVerdict.source}}")
                            addLog("🌀 已忽略手机自身声音（${if (echoVerdict.source == "tts") "播报回声" else "音乐回声"}）")
                            return
                        }
                        // 评审 🔴-1 修复：任一次成功识别都打断「连续空识别」计数——
                        // 否则 streak 退化为进程累计，正常用户第 2 次空识别起每次都弹升级建议
                        emptySttStreak = 0
                        // hotfix v2.5.1（RCA-2 §7.2-3）：真人文本到达=用户接管对话，
                        // 提前收清唱守卫窗（防误抬后续播报的打断门槛，见字段注释）
                        singSongGuardUntilMs = 0L
                        // （原「声纹标注说话人前缀」已随人物识别功能移除）
                        addLog("用户: $text")
                        // 收到识别结果后切到 THINKING：停止"聆听中"粒子，
                        // 宠物显示思考动画，让用户知道"说完了，正在处理"
                        _deviceState.value = DeviceState.THINKING
                        // v2.3.10 看门狗接力：首个结果已到 → 撤销阶段一（收尾→结果），
                        // 改守阶段二"stt→tts start"窗口——LLM/TTS 链路挂起时
                        // 「正在思考」不再无限卡住（ResultWaitWatchdogPolicy）
                        resultWaitJob?.cancel()
                        armTtsStartWaitWatchdog()
                        // 本地命令解析：直接识别常用语音命令并执行，不依赖服务器 MCP 工具调用
                        parseAndExecuteLocalCommand(text)
                    } else {
                        // ===== v2.5.0 §4.4-2 播放期空 stt 三抑制 =====
                        // 播放期收到空 stt 的成因大概率是自声回声段（L1 漏放的音乐
                        // 片段被服务端转写为空）而非「全零音频」已知问题——若不抑制
                        // 会：①刷「未识别到内容」骚扰提示；②emptySttStreak 误累计弹
                        // 升级建议；③400ms 录音自愈重启在音乐里反复触发造成音频断流
                        // （与 §4.4-3 的 66s 无感滚动目标冲突）。只留埋点观测：
                        // SELF_ECHO_EMPTY_STT 的分布 = L1 漏放后「空转写」占比。
                        // hotfix v2.5.1（RCA-1，SRE v4 §7.1-a）：抑制口径换场景护栏
                        // 裁决——常开+TTS/清唱播放期的空 stt 一并抑制（漏放回声的
                        // 空转写不再弹「未识别到内容」、不触发录音自愈重启）
                        // v2.5.2 修复②（P0·要求 c）：先验消费换聆听语境口径
                        // [isPhoneAudioActiveForListening]——先验误判（未放歌却恒真）
                        // 且静音反证悬挂后，空 stt 不再被抑制：恢复「未识别到内容」
                        // 诚实反馈 + 400ms 录音自愈重启链路（静音场景的恢复路径）
                        if (isPhoneAudioActiveForListening() && !isSelfListenBypassed()) {
                            Log.i(TAG, "SELF_ECHO_EMPTY_STT")
                            return
                        }
                        // 空识别结果不能静默吞掉：给用户明确反馈，并触发一次录音自愈重启
                        // （服务端返回空文本通常意味着收到的是无效/全零音频，重开录音可恢复路由）
                        // B5 观测埋点：空 stt = 疑似全零音频送达服务端，dump 快照供用户反馈闭环
                        dumpMicDiagnostics("EMPTY_STT")
                        addLog("⚠️ 未识别到内容，请靠近手机再说一次")
                        // §4.2.3 问题触发强提醒：连续 ≥2 次空识别 = 疑似踩中
                        // 「全零音频送达服务端」旧版已知问题（新版 B2 自愈 + 音源
                        // 开关已大幅缓解）→ 有新版本时置顶提醒升级
                        emptySttStreak++
                        if (emptySttStreak >= 2) {
                            nudgeKnownIssueUpdate()
                        }
                        Log.w(TAG, "Received empty stt result, restarting capture for self-heal")
                        if (_deviceState.value == DeviceState.LISTENING && audioRecorder.isRunning()) {
                            audioRecorder.stop()
                            viewModelScope.launch {
                                kotlinx.coroutines.delay(400)
                                if (_deviceState.value == DeviceState.LISTENING) {
                                    audioRecorder.start()
                                }
                            }
                        }
                    }
                }

                "llm" -> {
                    // LLM emotion
                    val emotion = data["emotion"]?.jsonPrimitive?.content
                    if (emotion != null) {
                        _emotion.value = emotion
                    }
                }

                "error" -> {
                    val errorMsg = data["message"]?.jsonPrimitive?.content ?: "未知错误"
                    Log.e(TAG, "Server error: $errorMsg")
                    addLog("服务器错误: $errorMsg")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse message: ${e.message}")
        }
    }

    private fun handleMcpMessage(data: JsonObject) {
        try {
            val payload = data["payload"]?.jsonObject ?: return
            val method = payload["method"]?.jsonPrimitive?.content ?: return
            val mcpId = payload["id"]?.jsonPrimitive?.content
            val sessionId = data["session_id"]?.jsonPrimitive?.content ?: ""

            // Only respond to requests (messages with an id)
            if (mcpId == null) {
                Log.d(TAG, "MCP notification: $method")
                return
            }

            Log.d(TAG, "MCP request: $method (id=$mcpId)")

            val result: JsonObject = when (method) {
                "initialize" -> buildJsonObject {
                    put("protocolVersion", "2024-11-05")
                    put("capabilities", buildJsonObject {})
                    put("serverInfo", buildJsonObject {
                        put("name", "xiaozhi-android")
                        put("version", "1.1.0")
                    })
                }
                "tools/list" -> {
                    // P1 修复①（根因报告 R1）：动态注入用户自定义 API 为 MCP 工具。
                    // 此前 tools/list 为纯静态 18 工具，用户在管理页添加的自定义 API 从未
                    // 宣告给服务端 LLM（LLM 无从调用）。现于静态工具后追加 custom_* 条目，
                    // 使 AI 可感知并可触发；执行链见 CommandExecutor 的 custom 分支。
                    // 宣告走内存快照（getCustomApisSnapshot），主线程零 DataStore IO。
                    val customApis = configManager.getCustomApisSnapshot()
                    val customEntries = CustomApiTools.buildToolEntries(
                        customApis.map { CustomApiTools.CustomApiSource(it.name, it.url) }
                    )
                    // 观测锚点（⑤）：服务端侧决策问题（R3）定位依赖——
                    // 对照 logcat 中 MCP_TOOLS_LIST 与 MCP_TOOL_CALL 可判定宣告/触发断点
                    Log.i(TAG, "MCP_TOOLS_LIST builtin=18 custom=${customEntries.size} total=${18 + customEntries.size}")
                    buildJsonObject {
                    put("tools", buildJsonArray {
                        add(buildJsonObject {
                            put("name", "get_weather")
                            put("description", "【查询天气】当用户问天气、气温、下雨、穿什么衣服、是否需要带伞等问题时必须调用此工具。例如：今天天气怎么样、北京天气、明天会下雨吗。结果直接语音播报。Args: `city` - 城市名称（如北京、上海、深圳），不填则查询默认天气")
                            put("inputSchema", buildJsonObject {
                                put("type", "object")
                                put("properties", buildJsonObject {
                                    put("city", buildJsonObject { put("type", "string") })
                                })
                                put("required", buildJsonArray {})
                            })
                        })
                        add(buildJsonObject {
                            put("name", "set_alarm")
                            put("description", "【设置闹钟】当用户要求设闹钟、叫醒、提醒、起床时必须调用此工具。例如：设个7点的闹钟、明早6点半叫我、设闹钟。24小时制。Args: `hour` - 小时(0-23); `minute` - 分钟(0-59); `message` - 闹钟标签(可选)")
                            put("inputSchema", buildJsonObject {
                                put("type", "object")
                                put("properties", buildJsonObject {
                                    put("hour", buildJsonObject { put("type", "integer") })
                                    put("minute", buildJsonObject { put("type", "integer") })
                                    put("message", buildJsonObject { put("type", "string") })
                                })
                                put("required", buildJsonArray { add("hour"); add("minute") })
                            })
                        })
                        add(buildJsonObject {
                            put("name", "set_timer")
                            put("description", "【设置倒计时/定时器】当用户要求倒计时、定时N分钟/秒后提醒时必须调用。例如：5分钟后提醒我、倒计时30秒。Args: `seconds` - 秒数; `message` - 标签(可选)")
                            put("inputSchema", buildJsonObject {
                                put("type", "object")
                                put("properties", buildJsonObject {
                                    put("seconds", buildJsonObject { put("type", "integer") })
                                    put("message", buildJsonObject { put("type", "string") })
                                })
                                put("required", buildJsonArray { add("seconds") })
                            })
                        })
                        add(buildJsonObject {
                            put("name", "search")
                            put("description", "【搜索】当用户要求搜索信息、查资料、问问题且需要联网搜索时调用。例如：搜一下量子力学、查一下红烧肉怎么做。Args: `query` - 搜索关键词")
                            put("inputSchema", buildJsonObject {
                                put("type", "object")
                                put("properties", buildJsonObject {
                                    put("query", buildJsonObject { put("type", "string") })
                                })
                                put("required", buildJsonArray { add("query") })
                            })
                        })
                        add(buildJsonObject {
                            put("name", "search_web")
                            put("description", "【联网搜索】当用户问知识性问题、需要联网查询信息时调用。多源并行搜索（DuckDuckGo+Wikipedia百科），结果直接语音播报，不跳转页面。例如：量子力学是什么、红烧肉怎么做、珠穆朗玛峰有多高。Args: `query` - 搜索关键词")
                            put("inputSchema", buildJsonObject {
                                put("type", "object")
                                put("properties", buildJsonObject {
                                    put("query", buildJsonObject { put("type", "string") })
                                })
                                put("required", buildJsonArray { add("query") })
                            })
                        })
                        add(buildJsonObject {
                            put("name", "search_video")
                            put("description", "【搜索视频】当用户要求找视频、搜视频时调用。搜索B站视频，返回带序号的列表语音播报，用户可接着说「播放第几个」。例如：搜一下猫猫视频、找编程教程。Args: `query` - 视频关键词")
                            put("inputSchema", buildJsonObject {
                                put("type", "object")
                                put("properties", buildJsonObject {
                                    put("query", buildJsonObject { put("type", "string") })
                                })
                                put("required", buildJsonArray { add("query") })
                            })
                        })
                        add(buildJsonObject {
                            put("name", "play_video")
                            put("description", "【播放视频】当用户要求播放、观看、看视频时必须调用此工具（而不是只播报文字）。会在手机上打开视频播放界面并自动播放。三种用法：①用户指定序号（先 search_video 过）→ 传 index；②直接给视频名 → 传 query（自动搜索取第一个）；③已知B站视频ID → 传 bvid。例如：播放第2个视频（index=2）、播放流浪地球（query=流浪地球）。Args: `index` - 序号(1-5，可选)；`query` - 视频关键词(可选)；`bvid` - B站视频ID(可选)")
                            put("inputSchema", buildJsonObject {
                                put("type", "object")
                                put("properties", buildJsonObject {
                                    put("index", buildJsonObject { put("type", "integer") })
                                    put("query", buildJsonObject { put("type", "string") })
                                    put("bvid", buildJsonObject { put("type", "string") })
                                })
                            })
                        })
                        add(buildJsonObject {
                            put("name", "get_stock")
                            put("description", "【查询股票】当用户问股票行情、基金净值、股价时调用。支持股票代码（如600519）或股票名称（如贵州茅台）。结果直接语音播报。例如：贵州茅台股价、600519行情、腾讯股票。Args: `query` - 股票代码或名称")
                            put("inputSchema", buildJsonObject {
                                put("type", "object")
                                put("properties", buildJsonObject {
                                    put("query", buildJsonObject { put("type", "string") })
                                })
                                put("required", buildJsonArray { add("query") })
                            })
                        })
                        add(buildJsonObject {
                            put("name", "translate")
                            put("description", "【翻译】当用户要求翻译文本时调用。支持中英互译及其他多语言翻译。例如：翻译你好、把苹果翻译成英语、翻译成日语。Args: `text` - 要翻译的文本; `to` - 目标语言代码(en/ja/ko/fr/de/zh)")
                            put("inputSchema", buildJsonObject {
                                put("type", "object")
                                put("properties", buildJsonObject {
                                    put("text", buildJsonObject { put("type", "string") })
                                    put("to", buildJsonObject { put("type", "string") })
                                })
                                put("required", buildJsonArray { add("text") })
                            })
                        })
                        add(buildJsonObject {
                            put("name", "get_news")
                            put("description", "【获取新闻】当用户要求听新闻、看新闻、今天有什么新闻时调用。聚合百度新闻最新资讯，结果直接语音播报。例如：今天有什么新闻、科技新闻、体育新闻。Args: `query` - 新闻关键词(可选，为空则获取热点)")
                            put("inputSchema", buildJsonObject {
                                put("type", "object")
                                put("properties", buildJsonObject {
                                    put("query", buildJsonObject { put("type", "string") })
                                })
                                put("required", buildJsonArray {})
                            })
                        })
                        add(buildJsonObject {
                            put("name", "search_music")
                            put("description", "【搜索音乐】当用户要求搜索歌曲、查歌曲信息、找某歌手的歌时调用。通过网易云音乐搜索，返回歌曲名、歌手、专辑，结果直接语音播报。例如：搜一下周杰伦的歌、查一下晴天这首歌、有什么好听的歌。Args: `query` - 歌曲名或歌手名")
                            put("inputSchema", buildJsonObject {
                                put("type", "object")
                                put("properties", buildJsonObject {
                                    put("query", buildJsonObject { put("type", "string") })
                                })
                                put("required", buildJsonArray { add("query") })
                            })
                        })
                        add(buildJsonObject {
                            put("name", "play_music")
                            put("description", "【播放音乐】当用户要求播放歌曲、听音乐、放首歌时调用。在APP内直接播放，不跳转其他应用。例如：播放周杰伦的歌、来一首晴天、放一首夜曲。注意：用户明确要求\"用你的声音唱/你亲自唱/你自己唱/你来唱/清唱\"时，请改用 sing_song 工具。Args: `query` - 歌曲名或歌手名")
                            put("inputSchema", buildJsonObject {
                                put("type", "object")
                                put("properties", buildJsonObject {
                                    put("query", buildJsonObject { put("type", "string") })
                                })
                                put("required", buildJsonArray { add("query") })
                            })
                        })
                        // sing_song（「用自己的声音唱歌」v2.4.0，方案 §2.3）：
                        // 与 play_music 平行的自声明 MCP 工具，靠服务端 LLM 语义路由消歧，
                        // 客户端 V1 不做本地正则拦截。触发样例与反例见 §7 触发口径表。
                        add(buildJsonObject {
                            put("name", "sing_song")
                            put("description", "【清唱演唱】仅当用户明确要求助手（AI）用自己的声音唱歌、清唱、不要播放原曲时调用。助手会用语音逐句演唱歌词片段，不播放任何原曲音乐。例如：用你的声音唱歌、用你的声音唱晴天、你亲自唱一首、你自己唱、你来唱晴天给我听、别放音乐了你来唱、清唱一首晴天、你唱首歌吧。注意：用户只说\"唱首歌/来一首/放首歌/播放音乐\"而未明确要求助手本人唱时，请改用 play_music。Args: `query` - 歌曲名(可选，为空则即兴创作演唱)")
                            put("inputSchema", buildJsonObject {
                                put("type", "object")
                                put("properties", buildJsonObject {
                                    put("query", buildJsonObject { put("type", "string") })
                                })
                                put("required", buildJsonArray {})
                            })
                        })
                        add(buildJsonObject {
                            put("name", "open_app")
                            put("description", "【打开应用】当用户要求打开、启动、进入某个应用时调用。例如：打开微信、启动抖音、打开相机。Args: `name` - 应用名称（中文或英文均可）")
                            put("inputSchema", buildJsonObject {
                                put("type", "object")
                                put("properties", buildJsonObject {
                                    put("name", buildJsonObject { put("type", "string") })
                                })
                                put("required", buildJsonArray { add("name") })
                            })
                        })
                        add(buildJsonObject {
                            put("name", "send_sms")
                            put("description", "【发送短信】当用户要求发短信、发信息时调用。会打开短信应用预填内容和收件人，需用户确认发送。Args: `to` - 收件人手机号; `message` - 短信内容")
                            put("inputSchema", buildJsonObject {
                                put("type", "object")
                                put("properties", buildJsonObject {
                                    put("to", buildJsonObject { put("type", "string") })
                                    put("message", buildJsonObject { put("type", "string") })
                                })
                                put("required", buildJsonArray { add("to"); add("message") })
                            })
                        })
                        add(buildJsonObject {
                            put("name", "make_call")
                            put("description", "【拨打电话】当用户要求打电话、拨打某号码时调用。会打开拨号界面，需用户确认拨出。Args: `number` - 电话号码")
                            put("inputSchema", buildJsonObject {
                                put("type", "object")
                                put("properties", buildJsonObject {
                                    put("number", buildJsonObject { put("type", "string") })
                                })
                                put("required", buildJsonArray { add("number") })
                            })
                        })
                        add(buildJsonObject {
                            put("name", "open_url")
                            put("description", "【打开网页】当用户要求打开网址、访问网站时调用。Args: `url` - 网址")
                            put("inputSchema", buildJsonObject {
                                put("type", "object")
                                put("properties", buildJsonObject {
                                    put("url", buildJsonObject { put("type", "string") })
                                })
                                put("required", buildJsonArray { add("url") })
                            })
                        })
                        add(buildJsonObject {
                            put("name", "open_settings")
                            put("description", "【打开系统设置】当用户要求打开WiFi、蓝牙、显示、声音等系统设置时调用。Args: `page` - 设置页(wifi/bluetooth/display/sound/notifications/location/battery/apps)")
                            put("inputSchema", buildJsonObject {
                                put("type", "object")
                                put("properties", buildJsonObject {
                                    put("page", buildJsonObject { put("type", "string") })
                                })
                                put("required", buildJsonArray { add("page") })
                            })
                        })
                        // P1 修复①：追加动态注入的自定义 API 工具条目（空配置时为空列表，不追加）
                        customEntries.forEach { add(it) }
                    })
                    }
                }
                "tools/call" -> {
                    // 执行工具调用
                    val params = payload["params"]?.jsonObject ?: buildJsonObject {}
                    val toolName = params["name"]?.jsonPrimitive?.content ?: ""
                    val arguments = mutableMapOf<String, String>()
                    params["arguments"]?.jsonObject?.forEach { (key, value) ->
                        // 兼容整数/浮点/字符串：整数可能被序列化为 7.0，需取整
                        val primitive = value.jsonPrimitive
                        val content = primitive.content
                        arguments[key] = if (primitive.isString) content else {
                            // 非字符串：尝试取整（处理 7.0 -> 7）
                            content.toDoubleOrNull()?.let { it.toInt().toString() } ?: content
                        }
                    }
                    Log.i(TAG, "Tool call: $toolName, args=$arguments")
                    // 观测锚点（⑤）：MCP_ 前缀统一口径——与 tools/list 侧 MCP_TOOLS_LIST 对照，
                    // 可判定「服务端是否真的下发了 tool call」（R3 服务端决策问题的分界锚）
                    Log.i(TAG, "MCP_TOOL_CALL name=$toolName")
                    addLog("🔧 执行命令: $toolName")

                    // 拦截 sing_song（「用自己的声音唱歌」v2.4.0，方案 §3.1/§5）：
                    // 助手用自己的声音（TTS）清唱，不播原曲。复用 play_music 拦截样板（结果结构
                    // content:[{type:text}] 完全一致），硬约束：不动 BargeInPolicy/echoGuard/DeviceState。
                    if (toolName == "sing_song") {
                        // 兼容服务端参数名漂移（query/song/name），与 play_music 分支同口径
                        val singQuery = (arguments["query"] ?: arguments["song"] ?: arguments["name"] ?: "").trim()
                        val singMode = if (singQuery.isEmpty()) "default" else "named"
                        Log.i(TAG, "SING_TRIGGERED mode=$singMode query=$singQuery")
                        addLog(if (singQuery.isEmpty()) "🎤 清唱请求：即兴演唱" else "🎤 清唱请求：$singQuery")

                        // D3 互斥前置：TTS 与 MediaPlayer 同走 USAGE_MEDIA 总线，物理上会叠播，
                        // 必须在开口唱之前停掉应用内音乐（无论当前是否在播，stop 幂等安全）
                        val preempted = musicPlayer.playState.value == MusicPlayerManager.PlayState.PLAYING
                        musicPlayer.stop()
                        Log.i(TAG, "SING_MUSIC_PREEMPTED=$preempted")
                        if (preempted) addLog("⏹️ 已停止音乐，切换清唱")

                        // R2 误路由观测锚点：记录触发时刻，play_music 分支 60s 内再触发即打 SING_OVERLAP_SUSPECT
                        lastSingTriggerAtMs = SystemClock.elapsedRealtime()
                        // hotfix v2.5.1（RCA-2 §7.2-3）：武装清唱播放守卫窗——窗口内的
                        // TTS 出声按清唱裁决（打断门槛整体 ×1.5，收窗三路见字段注释）
                        singSongGuardUntilMs = lastSingTriggerAtMs + SING_SONG_GUARD_WINDOW_MS

                        if (singQuery.isEmpty()) {
                            // 未点名（default）模式：即兴指令直接经工具结果下发（§3.2-1：
                            // 少一轮交互、零外部依赖、永远可用），LLM 收到后自行开唱
                            Log.i(TAG, "SING_IMPROVISE reason=default")
                            buildJsonObject {
                                put("content", buildJsonArray {
                                    add(buildJsonObject {
                                        put("type", "text")
                                        put("text", LyricKit.IMPROVISE_INSTRUCTION)
                                    })
                                })
                            }
                        } else {
                            // 点名（named）模式：先同步返回 ack（引导 LLM 简短回应，喂饱
                            // ResultWaitWatchdogPolicy 的 tts-start 15s 看门狗，避免静音悬挂），
                            // 再异步「搜歌+抓词」（4s 预算）→ sendSystemText 下发演唱指令
                            viewModelScope.launch { singNamedSong(singQuery) }
                            buildJsonObject {
                                put("content", buildJsonArray {
                                    add(buildJsonObject {
                                        put("type", "text")
                                        put("text", "好的，我准备一下《$singQuery》的歌词，马上开始清唱。")
                                    })
                                })
                            }
                        }
                    }
                    // 拦截 play_music：在 APP 内搜索并播放，不跳转其他应用
                    else if (toolName == "play_music") {
                        // R2 误路由观测（§6.5）：sing_song 后 60s 内又触发 play_music，
                        // 提示「你唱首歌吧→唱完立刻放原曲」疑似路由漂移，供埋点统计（不打断正常行为）
                        if (lastSingTriggerAtMs != 0L &&
                            SystemClock.elapsedRealtime() - lastSingTriggerAtMs < SING_OVERLAP_WINDOW_MS
                        ) {
                            Log.i(TAG, "SING_OVERLAP_SUSPECT=true")
                        }
                        // hotfix v2.5.1（RCA-2 §7.2-3）：play_music 触发=D3 互斥生效、
                        // 播放源切回原曲，提前收清唱守卫窗（防误抬后续播报的打断门槛）
                        singSongGuardUntilMs = 0L
                        val musicQuery = arguments["query"] ?: arguments["song"] ?: arguments["name"] ?: ""
                        if (musicQuery.isNotBlank()) {
                            // 🔴-1（评审）：launch 前记录本播放请求时刻——搜索期间用户改口清唱
                            // （sing_song 在本请求之后触发）时，搜索返回后据此判定放弃，杜绝
                            // 「stop 停了个寂寞 → 搜索完成起播 → 音乐与清唱叠播」的竞态缺口
                            val playRequestedAt = SystemClock.elapsedRealtime()
                            viewModelScope.launch {
                                addLog("🎵 搜索音乐: $musicQuery")
                                val musicInfo = commandExecutor.searchMusicForPlay(musicQuery)
                                // D3 互斥补丁（评审🔴-1）：搜索期间用户改口清唱（sing_song 在本播放
                                // 请求之后触发）→ 统一放弃播放/未找到播报，让位清唱流，避免音乐在
                                // 清唱期间起播叠播。sing 早于本请求（含 60s 观测窗内 LLM 双调用）
                                // 不拦截——R2「先观测不打断」口径不变。
                                // 守卫必须位于 searchMusicForPlay 返回之后、两个出口之前：「未找到」
                                // 播报同样让位，避免与演唱指令交错下发。
                                if (lastSingTriggerAtMs > playRequestedAt) {
                                    Log.i(TAG, "SING_PLAY_ABORTED=true")
                                    addLog("⏭️ 已切换清唱，跳过音乐播放")
                                    return@launch
                                }
                                if (musicInfo != null) {
                                    addLog("▶️ 播放: ${musicInfo.name} - ${musicInfo.artist}")
                                    // P1-E（内置API迭代⑦）：网易云外链源播放失败「一跳降级」B站源重搜。
                                    // 挂点选 MainViewModel（play_music 分支）而非 MusicPlayerManager 内部：
                                    // audio 层零依赖 control 包，播放器内做降级重搜需反向依赖
                                    // CommandExecutor 破坏分层；清唱取词（sing_song）只搜词不触发
                                    // musicPlayer.play()，监听 MediaPlayer onError 不会误入清唱路径。
                                    // 一跳语义：降级仅走 B站单通道（searchBilibiliMusicForPlay，无网易云
                                    // 兜底）；回调「取走即清空」由播放器保证，降级播放再失败不再降级。
                                    if (musicInfo.playUrl.contains("music.163.com")) {
                                        musicPlayer.onPlayErrorOnce = {
                                            viewModelScope.launch {
                                                Log.i(TAG, "API_NETEASE_FALLBACK trigger=play_error query=$musicQuery")
                                                // 清唱互斥复用（与主链路同口径）：错误回调延迟到达期间
                                                // 用户已改口清唱 → 降级让位，避免与演唱指令叠播
                                                if (lastSingTriggerAtMs > playRequestedAt) {
                                                    Log.i(TAG, "API_NETEASE_FALLBACK aborted reason=sing_guard")
                                                    return@launch
                                                }
                                                addLog("⚠️ 网易云源播放失败，尝试B站源")
                                                val fallback = commandExecutor.searchBilibiliMusicForPlay(musicQuery)
                                                // 二次复查：B站重搜（网络耗时）期间清唱触发 → 同样让位
                                                if (fallback != null && lastSingTriggerAtMs <= playRequestedAt) {
                                                    musicPlayer.play(fallback.playUrl, fallback.name, fallback.artist, fallback.headers)
                                                    webSocketManager.sendSystemText("网易云源播放失败，已切换B站源播放《${fallback.name}》")
                                                    // 与主链路同口径：best-effort 抓词挂载，不阻塞播放
                                                    fetchAndAttachLyrics(fallback.name, fallback.artist)
                                                } else if (fallback == null) {
                                                    addLog("⚠️ B站源也未找到可播放曲目")
                                                    webSocketManager.sendSystemText("网易云与B站源均未找到可播放的《$musicQuery》")
                                                }
                                            }
                                        }
                                    } else {
                                        // 非网易云源（B站直出）：清空残留回调，防上一次请求的旧降级误触发
                                        musicPlayer.onPlayErrorOnce = null
                                    }
                                    musicPlayer.play(musicInfo.playUrl, musicInfo.name, musicInfo.artist, musicInfo.headers)
                                    webSocketManager.sendSystemText("正在播放：${musicInfo.name}，歌手：${musicInfo.artist}")
                                    // v2.5.0 §4.3：起播即异步 best-effort 抓 LRC 挂载到
                                    // MusicPlayerManager（L2 歌词参照供给；失败仅降级
                                    // 「歌名 歌手」匹配，不阻塞播放）；同步进行、4s 预算
                                    fetchAndAttachLyrics(musicInfo.name, musicInfo.artist)
                                } else {
                                    addLog("⚠️ 未找到音乐")
                                    webSocketManager.sendSystemText("抱歉，未找到相关音乐，请换个关键词试试")
                                }
                            }
                            buildJsonObject {
                                put("content", buildJsonArray {
                                    add(buildJsonObject {
                                        put("type", "text")
                                        put("text", "正在搜索并播放：$musicQuery")
                                    })
                                })
                            }
                        } else {
                            buildJsonObject {
                                put("content", buildJsonArray {
                                    add(buildJsonObject {
                                        put("type", "text")
                                        put("text", "播放内容为空")
                                    })
                                })
                            }
                        }
                    } else {
                        val execResult = commandExecutor.execute(toolName, arguments) { asyncResult ->
                            // 异步结果回调：将 API 查询结果通过 sendSystemText 发给 AI 语音播报
                            Log.d(TAG, "Async result for $toolName: ${asyncResult.take(80)}")
                            addLog("→ $asyncResult")
                            webSocketManager.sendSystemText(asyncResult)
                        }
                        addLog("→ $execResult")
                        buildJsonObject {
                            put("content", buildJsonArray {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", execResult)
                                })
                            })
                        }
                    }
                }
                else -> buildJsonObject {}
            }

            val response = buildJsonObject {
                put("type", "mcp")
                put("session_id", sessionId)
                put("payload", buildJsonObject {
                    put("jsonrpc", "2.0")
                    val idLong = mcpId.toLongOrNull()
                    if (idLong != null) {
                        put("id", idLong)
                    } else {
                        put("id", mcpId)
                    }
                    put("result", result)
                })
            }

            webSocketManager.sendText(response.toString())
            Log.d(TAG, "Sent MCP response for $method")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to handle MCP message: ${e.message}")
        }
    }

    /**
     * sing_song 点名模式异步取词流程（「用自己的声音唱歌」v2.4.0，方案 §5.1）。
     *
     * 链路：网易云搜歌 [ApiService.searchNeteaseSong] → 抓 LRC [ApiService.fetchLyrics] →
     * [LyricKit] 清洗选段（≤12 句/≤90s）→ [WebSocketManager.sendSystemText] 下发演唱指令
     * （LLM 收到后开始 TTS 演唱，唱歌即标准 SPEAKING 态，打断/看门狗/续听全部走既有链路）。
     *
     * 时序安全（§5.1 约束逐条落实）：
     * - 总预算 [SING_LYRIC_FETCH_BUDGET_MS]=4s（withTimeoutOrNull），远小于 tts-start 15s 看门狗；
     * - 任何一步失败（搜索 miss/超时/纯音乐/解析为空）→ 即兴演绎兜底指令，无卡死、无静音悬挂；
     * - 外层 try-catch 兜底保证异步任务永不向 viewModelScope 抛异常。
     *
     * 埋点（§6.5）：成功打 SING_LYRICS_OK；失败打 SING_LYRICS_MISS（reason 口径：
     * search_miss / timeout / empty / api_error）+ SING_IMPROVISE reason=lyrics_miss。
     */
    private suspend fun singNamedSong(query: String) {
        val startedAt = SystemClock.elapsedRealtime()
        // miss 原因追踪：默认 timeout（withTimeoutOrNull 超时中断时保持该值）
        var missReason = "timeout"
        try {
            // 「搜歌+抓词」整体纳入 4s 预算：搜索内部吞异常返回 null（api_error 归并到 null 语义，
            // 网络失败与无词不可区分，统一记 api_error——口径见 §6.5 reason 枚举）
            val fetched: Pair<NeteaseSong, String>? = withTimeoutOrNull(SING_LYRIC_FETCH_BUDGET_MS) {
                val song = lyricApiService.searchNeteaseSong(query)
                if (song == null) {
                    missReason = "search_miss"
                    null
                } else {
                    val lrc = lyricApiService.fetchLyrics(song.id)
                    if (lrc == null) {
                        // 抓词失败：接口异常 / 纯音乐（nolyric）/ 无词——对清唱而言都拿不到词
                        missReason = "api_error"
                        null
                    } else {
                        song to lrc
                    }
                }
            }

            // 歌词清洗选段（≤12 句/≤90s）：拿不到词（fetched=null）或清洗后无正文（全空）
            // 都走兜底；missReason 口径：search_miss / timeout / api_error / empty
            var song: NeteaseSong? = null
            var segment: List<LyricKit.LyricLine> = emptyList()
            if (fetched != null) {
                song = fetched.first
                segment = LyricKit.selectSegment(LyricKit.parse(fetched.second))
                if (segment.isEmpty()) missReason = "empty"
            }

            if (song == null || segment.isEmpty()) {
                // 兜底（§5.3）：歌词取不到 → 引导 LLM 先自然致歉、再即兴演绎（基于其对该曲的
                // 了解或原创小曲），指令同样经 sendSystemText 下发，链路形态与正常路径一致
                Log.i(TAG, "SING_LYRICS_MISS query=$query reason=$missReason")
                Log.i(TAG, "SING_IMPROVISE reason=lyrics_miss")
                addLog("✨ 未找到歌词，即兴演绎")
                webSocketManager.sendSystemText(LyricKit.buildImproviseFallbackInstruction(query))
                return
            }

            // 成功：组装演唱指令下发。歌词文本由 LLM 演绎输出，TTS 链路按既有 sentence_start
            // 分句控节奏（一行 LRC = 一句，指令中已要求句间自然停顿）
            val fetchMs = SystemClock.elapsedRealtime() - startedAt
            Log.i(TAG, "SING_LYRICS_OK song=${song.name} lines=${segment.size} fetchMs=$fetchMs")
            addLog("📖 歌词就绪（${segment.size} 句），开始清唱")
            webSocketManager.sendSystemText(
                LyricKit.buildSingInstruction(song.name, song.artist, segment)
            )
        } catch (e: Exception) {
            // 理论不可达（ApiService/LyricKit 均吞异常），防御性兜底：保证任何异常都有出口
            Log.e(TAG, "SING flow unexpected error: ${e.message}")
            Log.i(TAG, "SING_LYRICS_MISS query=$query reason=api_error")
            Log.i(TAG, "SING_IMPROVISE reason=lyrics_miss")
            addLog("✨ 未找到歌词，即兴演绎")
            try {
                webSocketManager.sendSystemText(LyricKit.buildImproviseFallbackInstruction(query))
            } catch (ignore: Exception) {
                // WS 已断开等极端场景：放弃下发，交由既有断连恢复链路处理
                Log.w(TAG, "Fallback instruction send failed: ${ignore.message}")
            }
        }
    }

    private fun handleIncomingAudio(audioData: ByteArray) {
        val decoded = opusCodec.decode(audioData)
        if (decoded != null) {
            // v2.5.2 修复②（P0·要求 b）：TTS 音频投喂时钟锚点——[consumeTtsStickyReset]
            // 据此判定 ttsPlaybackActive 是否粘滞（超 [TTS_STICKY_RESET_MS] 无投喂
            // 仍声称出声 → 强制复位，保证粘滞必然有界）
            lastTtsAudioFedElapsedMs = SystemClock.elapsedRealtime()
            audioPlayer.enqueueAudio(decoded)
        }
    }

    fun toggleListening() {
        when (_deviceState.value) {
            DeviceState.IDLE -> startListening()
            DeviceState.LISTENING -> stopListening()
            DeviceState.SPEAKING -> interruptSpeaking()
            DeviceState.CONNECTING -> {
                addLog("⏳ 正在连接中，请稍候...")
            }
            DeviceState.THINKING -> {
                addLog("⏳ 正在思考中，请稍候...")
            }
            DeviceState.WAITING_RESULT -> {
                // v2.3.10：收尾→结果窗口的等待态，与 THINKING 同为"轮次进行中"，
                // 点按不切换状态；若服务端结果迟迟不到，看门狗（≤6s）会自动恢复聆听
                addLog("⏳ 正在识别中，请稍候...")
            }
        }
    }

    /**
     * 连接与音频通道是否就绪、可立即进入聆听（v2.3.13 §3.1 冷启动自动聆听配套）：
     * WebSocket 已 CONNECTED 且收到 hello 开启音频通道（[audioChannelOpened]）。
     * 供 MainActivity 冷启动路径轮询——就绪即刻开听，不必干等固定 3s。
     */
    fun isReadyToListen(): Boolean =
        webSocketManager.connectionState.value == WebSocketManager.ConnectionState.CONNECTED &&
                audioChannelOpened

    fun startListening() {
        val wsState = webSocketManager.connectionState.value
        if (wsState != WebSocketManager.ConnectionState.CONNECTED) {
            val stateText = when (wsState) {
                WebSocketManager.ConnectionState.CONNECTING -> "正在连接服务器，请稍候..."
                WebSocketManager.ConnectionState.DISCONNECTED -> "连接已断开，正在强制重连..."
                else -> "连接状态异常"
            }
            addLog("⚠️ $stateText")
            // 断开或正在连接时，启动强制重连+等待流程
            viewModelScope.launch {
                addLog("🔄 强制重连中...")
                // 重置音频通道标志，必须等收到新的 hello 才能算就绪
                audioChannelOpened = false
                // 重新读取配置并 configure（防止后台被杀后配置丢失）
                val wsUrl = configManager.getWebsocketUrl()
                val token = configManager.getAccessToken()
                val deviceId = configManager.getDeviceId() ?: "android-device"
                val clientId = configManager.getClientId()
                webSocketManager.configure(wsUrl, token, deviceId, clientId)
                // 强制重连（绕过重连次数限制）
                webSocketManager.forceReconnect()
                _deviceState.value = DeviceState.CONNECTING
                // 轮询等待连接+音频通道就绪，最多等 15 秒
                var waited = 0
                while (waited < 15000) {
                    kotlinx.coroutines.delay(500)
                    waited += 500
                    val state = webSocketManager.connectionState.value
                    if (state == WebSocketManager.ConnectionState.CONNECTED && audioChannelOpened) {
                        addLog("✅ 连接就绪")
                        tryStartListeningInternal()
                        return@launch
                    }
                    if (state == WebSocketManager.ConnectionState.DISCONNECTED) {
                        // 重连失败，再试一次
                        addLog("⚠️ 重连失败，再试...")
                        kotlinx.coroutines.delay(1000)
                        webSocketManager.forceReconnect()
                    }
                }
                addLog("❌ 连接超时，请检查网络后重试")
                _deviceState.value = DeviceState.IDLE
            }
            return
        }
        viewModelScope.launch { tryStartListeningInternal() }
    }

    private suspend fun tryStartListeningInternal() {
        // 已在聆听中 → 忽略重复触发（多路径并发：自动续听 / 热词唤醒 / 手动点按 / 桌面宠物）
        if (_deviceState.value == DeviceState.LISTENING) return
        val wsState = webSocketManager.connectionState.value
        if (wsState != WebSocketManager.ConnectionState.CONNECTED) {
            addLog("⚠️ 仍未连接，稍后重试")
            return
        }
        if (!audioRecorder.hasPermission()) {
            addLog("⚠️ 没有录音权限，请在设置中开启")
            return
        }
        if (!audioChannelOpened) {
            addLog("⚠️ 音频通道未就绪，请稍候再试...")
            return
        }
        // ===== B1 观测等待（v2.3.7 回归修复：降级为「提示不拦截」） =====
        // 回归根因（两个都成立，任一都会导致误判）：
        // 1) 自身会话误判：AudioManager.activeRecordingConfigurations /
        //    AudioRecordingCallback 会把本 APP 自己的 AudioRecord 会话也上报，
        //    且 AudioRecordingConfiguration 无公开 UID 可区分调用方。上一轮录音的
        //    VOICE_COMMUNICATION 会话在列表中残留（或尚未释放）时被算作"他方"——
        //    用户埋点 sess=10489 src=VOICE_COMMUNICATION 正是自家音源特征；
        // 2) 系统 SpeechRecognizer 常驻不释放：热词检测器停掉后，系统识别服务的
        //    采集会话释放是异步的且部分 ROM 长时间不归还，2s 预检必然超时。
        // 旧逻辑超时即取消本次聆听 → 用户点按开始对话必然失败 → 完全无法对话。
        //
        // 修复原则：B1 只做观测与短暂等待，超时仅提示，绝不拦截本次聆听；
        // 麦克风真伪由 B2 首帧实证判定（300ms 全零 → 换音源重建 → 轮次上限自愈）。
        // 1) 先停热词检测器：stop() 已改为主线程同步执行（stopListening + destroy
        //    + removeCallbacks 清退队列里的重启任务），返回时释放动作已发出；
        // 2) 取消挂起的 wakeWordJob：防止 B1 等待期间 IDLE 态的 2s 定时任务
        //    又把热词检测器拉起来抢麦克风（状态此时仍为 IDLE）。
        val wakeDetector = wakeWordDetector
        wakeWordJob?.cancel()
        val wakeWasRunning = wakeDetector?.isRunning == true
        wakeDetector?.stop()
        if (wakeWasRunning) {
            // 给系统一小段归还窗口：SpeechRecognizer 释放是异步的，
            // 200ms 足够让 destroy 的释放动作反映到活跃会话列表，
            // 避免 B1 一进等待就撞上必然存在的残留会话而白耗等待预算
            kotlinx.coroutines.delay(WAKE_RELEASE_GRACE_MS)
        }
        // 3) 排除自身会话后再判定（AudioRecorder 记录了最近一次自身 AudioRecord 会话 ID）
        if (!micMonitor.awaitMicFree(MIC_FREE_WAIT_TIMEOUT_MS, audioRecorder.activeAudioSessionIds())) {
            // ⚠️ 降级语义：仅观测埋点 + 用户提示，仍照常启动录音；
            //    真被抢占时 B2 首帧实证（全零）会自动自愈或明确给出占用结论
            dumpMicDiagnostics("B1_BUSY_HINT")
            addLog("⚠️ 麦克风可能被其他应用/系统服务占用（等待 ${MIC_FREE_WAIT_TIMEOUT_MS / 1000}s），仍尝试启动聆听；若录到静音将自动自愈")
            Log.w(TAG, "B1 疑似占用（不拦截）: ${micMonitor.dumpActiveConfigurations()}")
        }

        // ===== B4 麦克风资格兜底：宠物悬浮窗未启用时拉起 microphone 类型前台服务 =====
        ensureMicForegroundService()

        // 先重置上传门槛再切状态（评审 🟡 换序竞态修复）：若先切 LISTENING 再重置 gate，
        // 已在队列中的一帧音频（20ms）会以旧门状态被处理——极端情况下旧门仍开着，
        // 会放行一帧陈旧音频；先重置保证新状态下的第一帧必然走新 holdoff 窗。
        // holdoff 回声风险分级（v2.3.9.1 首包提速）：TTS 出声中/刚结束（3s 衰减窗内）
        // → 完整 600ms 回声衰减窗（治理效果不变）；冷启动/唤醒等无近期 TTS 场景
        // → 200ms 快速放行窗，首包提前 400ms（语音起始仍由预滚兜底不丢失）
        val gateStartMs = SystemClock.elapsedRealtime()
        val echoRisk = ttsPlaybackActive ||
            (gateStartMs - lastTtsPlaybackEndElapsed < TTS_ECHO_DECAY_MS)
        listenGate.onListeningStart(gateStartMs, echoRisk)
        // v2.5.2 修复②（P0）：新聆听会话启动 → 复位播放先验静音反证看门狗
        // （会话级状态：suspension 只在本会话生效，不跨会话回摆）
        resetPlaybackPriorSilenceWatch()
        // 秒续说上调宽限（v2.3.9.1 端点自适应）：上一轮收尾后 2.5s 内又开始说话，
        // 大概率上句在宽限外被切早了（意犹未尽）→ 抬宽本轮收尾宽限（自适应上浮）
        if (lastEndpointFinalizeElapsed > 0 &&
            gateStartMs - lastEndpointFinalizeElapsed < RESUME_AFTER_FINALIZE_MS
        ) {
            endpointGrace.onResumeWithinGrace()
        }
        // 撤销上一会话遗留的在途收尾任务：防止旧任务在新会话中误触发 stopListening
        // （任务内有世代号+状态双保险，此处显式取消是最直接的防线）
        pendingEndpointJob?.cancel()
        endpointCoordinator.reset()
        _deviceState.value = DeviceState.LISTENING
        webSocketManager.sendListenStart("auto")
        if (!audioRecorder.start()) {
            // 启动失败：等 500ms 再重试一次（麦克风可能刚释放还没就绪）
            addLog("⚠️ 麦克风启动失败，重试中...")
            kotlinx.coroutines.delay(500)
            if (!audioRecorder.start()) {
                dumpMicDiagnostics("AUDIO_RECORD_START_FAIL")
                addLog("❌ 麦克风启动失败，可能被其他应用占用，请重试")
                _deviceState.value = DeviceState.IDLE
                webSocketManager.sendListenStop()
                return
            }
        }
        addLog("🎤 开始聆听...")
        // 会话级兜底看门狗（v2.3.11）：正常/自动续听/唤醒路径进入聆听后挂载，
        // 保证本轮聆听无论如何都在 MAX_LISTEN_SESSION_MS 内收敛
        armListeningSessionWatchdog()
        // B2：新一轮聆听重置"连续静音自愈轮数"
        silentRounds = 0
        // 麦克风健康自检：1.5 秒后若仍无任何有效音频（数字静音），进入带轮次上限的自愈流程
        scheduleMicHealthCheck()
    }

    /** 麦克风健康自检任务（每次开始聆听时重新调度） */
    private var micHealthJob: kotlinx.coroutines.Job? = null

    /**
     * 自愈机制：聆听开始 1.5 秒后检查麦克风是否真正在输出音频。
     * "启动成功但读到全零"是麦克风被占用/路由失败的典型表现
     * （真实麦克风必然有底噪，不会是绝对零）。
     * B2 改造：失效后进入 [rebuildCaptureAfterSilence]——带轮次上限的自愈，
     * 连续 [MicSelfHealPolicy.MAX_SILENT_ROUNDS] 轮仍静音则停止自动重启并明确提示。
     */
    private fun scheduleMicHealthCheck() {
        micHealthJob?.cancel()
        micHealthJob = viewModelScope.launch {
            kotlinx.coroutines.delay(1500)
            if (_deviceState.value != DeviceState.LISTENING) return@launch
            if (!audioRecorder.isRunning()) return@launch
            if (audioRecorder.hasAudioSinceStart()) {
                // 已有有效音频 → 重置连续静音轮数（B2：正常使用即清零）
                silentRounds = 0
                return@launch
            }
            rebuildCaptureAfterSilence()
        }
    }

    /**
     * B2 静音自愈统一入口（1.5s 健康检查 / 空 stt 共用）：
     *  - 轮次未达上限：停止录音 → 等 400ms → 重启 → 继续自检；
     *  - 达到上限（连续 3 轮静音）：停止无限自愈，dump 观测埋点，
     *    明确提示"麦克风被占用"，把控制权交还用户。
     */
    /**
     * B2 放弃自愈的用户提示文案（v2.3.13 §3.2 宠物后台权限引导）：
     * APP 在前台 → 「麦克风被占用」原文案；APP 在后台（宠物窗/熄屏场景，
     * while-in-use 策略下后台采集被系统静音、录到全零）→ 按「始终允许」
     * 权限引导提示，比"关闭占用应用"更对症。见 [MicSelfHealPolicy].
     * USER_MESSAGE_BACKGROUND。
     */
    private fun selfHealGiveUpMessage(): String {
        val appForeground =
            (getApplication<Application>() as? XiaozhiApp)?.isAppInForeground ?: true
        return if (appForeground) {
            MicSelfHealPolicy.USER_MESSAGE
        } else {
            MicSelfHealPolicy.USER_MESSAGE_BACKGROUND
        }
    }

    private suspend fun rebuildCaptureAfterSilence() {
        silentRounds++
        if (!MicSelfHealPolicy.shouldAutoRebuild(silentRounds)) {
            // B2：不再无限自愈（v2.3.13 §3.2：后台场景按「始终允许」权限引导提示）
            dumpMicDiagnostics("SELF_HEAL_GIVE_UP")
            addLog(selfHealGiveUpMessage())
            // §4.2.3 问题触发强提醒：麦克风被占用是新版已修复/缓解的问题
            nudgeKnownIssueUpdate()
            if (_deviceState.value == DeviceState.LISTENING) {
                stopListening()
            }
            return
        }
        dumpMicDiagnostics("SELF_HEAL_ROUND_$silentRounds")
        addLog("⚠️ 检测到麦克风无输入，自动恢复中（第 $silentRounds/${MicSelfHealPolicy.MAX_SILENT_ROUNDS} 轮）...")
        audioRecorder.stop()
        kotlinx.coroutines.delay(400)
        if (_deviceState.value == DeviceState.LISTENING) {
            if (audioRecorder.start()) {
                addLog("✅ 麦克风已重启，请说话")
                scheduleMicHealthCheck() // 恢复后再自检一轮，确认真正恢复
            } else {
                dumpMicDiagnostics("SELF_HEAL_RESTART_FAIL")
                // v2.3.11 悬挂治理：重启失败后聆听态不得挂着——录音已死，端点链路
                //（切段需要静音帧喂入）必然永不完成，收尾看门狗也要干等 60s。
                // 立即退出聆听态，把控制权交还用户（提示明确，用户点按即重开）
                addLog("❌ 麦克风恢复失败，已自动停止聆听（请点按重试；其他应用可能占用麦克风）")
                stopListening()
            }
        }
    }

    // ==================== B4 兜底前台服务 ====================

    /**
     * B4 麦克风资格兜底：宠物悬浮窗未启用而后台聆听时，
     * 进程内没有带 microphone 类型的前台服务，Android 11+ 的 while-in-use
     * 策略会直接静音后台采集（录到全零）——这正是"桌面识别不到说话"的根因之一。
     * 此时真正拉起 [XiaozhiForegroundService]（microphone 类型 FGS）兜底。
     * 仅在宠物未显示时启动，避免与宠物服务的常驻通知重复。
     */
    private fun ensureMicForegroundService() {
        // B4 判定下沉 MicForegroundPolicy：宠物未启用才需要兜底（可单测）
        if (!MicForegroundPolicy.shouldStartFallback(FloatingPetService.petVisible)) {
            // 宠物 FGS 已带 MICROPHONE 类型，无需兜底
            return
        }
        try {
            val context = getApplication<Application>()
            val intent = Intent(context, XiaozhiForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            micFallbackServiceStarted = true
            Log.i(TAG, "B4: 宠物未启用，已拉起 XiaozhiForegroundService 兜底麦克风资格")
        } catch (e: Exception) {
            // 后台启动 FGS 可能被系统限制（无 SYSTEM_ALERT_WINDOW 豁免的场景），
            // 失败不阻断聆听流程，由 B1/B2 的实证与提示兜底
            Log.w(TAG, "B4: 启动兜底前台服务失败: ${e.message}")
        }
    }

    /** 聆听结束后回收 B4 兜底前台服务（宠物未启用时） */
    private fun maybeStopMicForegroundService() {
        // B4 判定下沉 MicForegroundPolicy：仅回收"自己拉起的"兜底服务，且宠物仍未启用
        if (!MicForegroundPolicy.shouldStopFallback(micFallbackServiceStarted, FloatingPetService.petVisible)) return
        try {
            getApplication<Application>().stopService(
                Intent(getApplication(), XiaozhiForegroundService::class.java)
            )
            Log.i(TAG, "B4: 聆听结束，已停止兜底前台服务")
        } catch (e: Exception) {
            Log.w(TAG, "B4: 停止兜底前台服务失败: ${e.message}")
        }
        micFallbackServiceStarted = false
    }

    // ==================== B5 观测埋点 ====================

    /**
     * B5 观测埋点：出现全零/空 stt 等异常场景时输出诊断快照，形成用户反馈闭环。
     * 内容：触发原因、当前音源、帧统计（帧数/最大绝对值/重建轮数）、
     * 系统活跃采集会话摘要（activeRecordingConfigurations）、设备型号与系统版本。
     *
     * 2026-10-18 用户反馈调整（只隐藏展示，不改采集与自愈）：
     * 快照不再无条件写入用户可见的连接日志面板，改按 [MicDiagnosticsFormatter.shouldShowInUserPanel]
     * 判定——release 构建仅走 logcat + [micDiagLogs] 诊断缓冲，debug 构建保留面板展示
     * 供开发者自测。所有触发点（EMPTY_STT / SOURCE_ESCALATED_TO_MIC / 自愈轮次等）零改动。
     */
    private fun dumpMicDiagnostics(reason: String) {
        try {
            // B5 快照格式下沉 MicDiagnosticsFormatter（格式锁定由单测保证）
            val snapshot = MicDiagnosticsFormatter.build(
                MicDiagnosticsFormatter.Fields(
                    reason = reason,
                    sourceName = audioRecorder.currentSourceName(),
                    // v2.3.13 §2.2：采集模式入快照（AUTO/FAITHFUL），排障时区分
                    // 「模式配错」与「设备路由故障」
                    mode = audioRecorder.currentSourceModeName(),
                    frames = audioRecorder.framesReadSinceStart(),
                    frameMax = audioRecorder.frameMaxSinceStart(),
                    rebuildRounds = audioRecorder.silentRebuildRounds,
                    healRounds = silentRounds,
                    activeConfigSummary = micMonitor.dumpActiveConfigurations(),
                    device = "${Build.MANUFACTURER} ${Build.MODEL}",
                    androidVersion = "${Build.VERSION.RELEASE}(SDK ${Build.VERSION.SDK_INT})"
                )
            )
            // 通道一（不变）：logcat 始终输出，用户导出日志/adb 抓取排障不受影响
            Log.w(TAG, snapshot)
            // 通道二（不变）：诊断缓冲始终记录，调试/开发者模式可订阅 micDiagLogs 查看
            addDiagLog("🩺 ${MicDiagnosticsFormatter.forUiLog(snapshot)}")
            // 通道三（新增判定）：仅 debug 构建进用户可见的连接日志面板；
            // release 构建面板不再出现 [MicDiag] 快照（用户反馈影响观感）
            val debuggable = (getApplication<Application>().applicationInfo.flags
                    and ApplicationInfo.FLAG_DEBUGGABLE) != 0
            if (MicDiagnosticsFormatter.shouldShowInUserPanel(debuggable)) {
                addLog("🩺 ${MicDiagnosticsFormatter.forUiLog(snapshot)}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "B5 诊断 dump 失败: ${e.message}")
        }
    }

    fun stopListening() {
        // ===== v2.5.0 §6.5 SELF_ECHO_GATE_BLOCKED 会话级汇总埋点 =====
        // 本轮聆听「播放门控期被抬升门槛挡下的帧数」（达到常规门槛但未达抬升
        // 门槛）。stopListening 是所有收尾路径的必经点（注释见下），且先于下一次
        // onListeningStart 的计数清零 → 每轮聆听至多输出一条；frames>0 才输出，
        // 非播放会话零打扰。联动 currentPlaybackFloorRms/currentOpenThresholdRms
        // 供 §6-R1（播乐中轻声指令被挡）的分布归因。
        val gateBlockedFrames = listenGate.playbackGateBlockedLoudFrames
        if (gateBlockedFrames > 0L) {
            Log.i(TAG, "SELF_ECHO_GATE_BLOCKED{frames=$gateBlockedFrames, " +
                "playback_floor_rms=${listenGate.currentPlaybackFloorRms()}, " +
                "open_threshold_rms=${listenGate.currentOpenThresholdRms()}")
        }
        // 撤销在途的自适应端点收尾任务（v2.3.9.1）：用户手动停止/状态切换时，
        // 不能让宽限计时任务稍后误发 stop。若本方法由收尾任务自身调用，
        // 自取消无副作用——协程取消是协作式的，方法内无挂起点，剩余语句照常执行
        pendingEndpointJob?.cancel()
        endpointCoordinator.reset()
        micHealthJob?.cancel()
        // 撤销会话级兜底看门狗（v2.3.11）：正常收尾/手动停止后不再需要；
        // stopListening 是所有收尾路径（干净收尾/尾扫兜底/会话超时/手动）的必经点
        sessionListenJob?.cancel()
        // 撤销结果等待看门狗（v2.3.10）：手动停止/收尾清理时不再需要；
        // 正常收尾路径会在 stopListening 之后重新挂载（进入 WAITING_RESULT 态）
        cancelResultWaitWatchdogs()
        _deviceState.value = DeviceState.IDLE
        webSocketManager.sendListenStop()
        audioRecorder.stop()
        // B2：聆听会话结束，重置连续静音轮数
        silentRounds = 0
        // B4：回收兜底前台服务（宠物未启用时）
        maybeStopMicForegroundService()
        addLog("停止聆听")
    }

    // ==================== 会话级最长聆听看门狗（v2.3.11） ====================
    // 修复「说完话不自动停止、一直聆听」悬挂的最后防线：
    // v2.3.10 的结果等待看门狗只覆盖【收尾后】的 WAITING_RESULT/THINKING 窗口，
    // LISTENING 态本身无任何时长上限——端点链路任一环失效（VAD 工作线程被 native
    // 异常瘫痪、AudioRecorder 自愈重建期间喂帧断流、尾扫顺延路径等）都会让聆听态
    // 永久挂起，用户只能杀 APP。现按 [ListeningSessionWatchdogPolicy] 给单次聆听
    // 会话设 60s 硬上限：到期仍 LISTENING → 强制收尾（stopListening → WAITING_RESULT
    // → 结果等待看门狗接管）：服务端已收到的语音正常出结果；从未收到则 6s 后自动
    // 恢复聆听。把「永久悬挂」收敛为「有界会话 + 可恢复」，满足不变量
    // 「任何异常/噪音/竞态路径下聆听态都不得永久挂起」。

    /** 会话级看门狗 Job（挂载/撤销见 [armListeningSessionWatchdog]/[stopListening]） */
    private var sessionListenJob: kotlinx.coroutines.Job? = null

    /** 本轮聆听会话开始时刻（elapsedRealtime，主线程维护） */
    private var sessionListenStartElapsed = 0L

    /**
     * 挂载会话级看门狗。所有进入 LISTENING 态的入口都必须调用：
     * [tryStartListeningInternal]（正常/自动续听/唤醒路径）与 [interruptSpeaking]
     * （打断重听路径），漏一处即存在无兜底会话。
     */
    private fun armListeningSessionWatchdog() {
        sessionListenStartElapsed = SystemClock.elapsedRealtime()
        sessionListenJob?.cancel()
        sessionListenJob = viewModelScope.launch(Dispatchers.Main) {
            kotlinx.coroutines.delay(ListeningSessionWatchdogPolicy.MAX_LISTEN_SESSION_MS)
            val elapsed = SystemClock.elapsedRealtime() - sessionListenStartElapsed
            // 到期双核对（策略判定）：仍处于 LISTENING 才动作；正常收尾/被打断/
            // 手动停止的会话已提前由 stopListening 撤销本 Job，不会到达这里
            if (!ListeningSessionWatchdogPolicy.shouldForceFinalize(
                    sessionElapsedMs = elapsed,
                    stillListening = _deviceState.value == DeviceState.LISTENING,
                )
            ) return@launch
            forceFinalizeListeningSession("SESSION_TIMEOUT(${elapsed / 1000}s)")
        }
    }

    /**
     * 会话级兜底强制收尾：与干净收尾同动作链（保证「说完必然出结果」路径被走一遍），
     * 仅多一步诊断埋点与用户提示——服务端若已收到有效语音则正常出结果，
     * 若从未收到（feed 断流/门槛挡下）则空结果处理 + 结果等待看门狗 6s 恢复聆听。
     * @param reason 触发原因（诊断埋点/日志用）：SESSION_TIMEOUT / VAD_FATAL
     */
    private fun forceFinalizeListeningSession(reason: String) {
        Log.w(TAG, "聆听会话兜底强制收尾: $reason")
        dumpMicDiagnostics("LISTEN_SESSION_FORCE_FINALIZE")
        lastEndpointFinalizeElapsed = SystemClock.elapsedRealtime()
        stopListening()
        _deviceState.value = DeviceState.WAITING_RESULT
        armResultWaitWatchdog()
        addLog("⏱️ 本次聆听已达上限（${ListeningSessionWatchdogPolicy.MAX_LISTEN_SESSION_MS / 1000}s），自动结束等待识别结果；若无结果将自动恢复聆听")
    }

    // ==================== 结果等待看门狗（v2.3.10） ====================
    // 修复「说完话后停留在识别中迟迟不结束 / 停止之后半天识别不出内容」：
    // 收尾上报 listen stop 之后，客户端对服务端结果（stt / tts start）原先是
    // 无限等待——STT/LLM/TTS 链路任一环节挂起都会让用户永远卡在等待态。
    // 现按 [ResultWaitWatchdogPolicy] 对两个窗口分别设防（有界等待+自动恢复）：
    //   阶段一 WAITING_RESULT（收尾→首个结果）：超时恢复聆听；
    //   阶段二 THINKING（stt→tts start）：超时恢复聆听。
    // 服务端稍后补发的结果不受影响：stt/tts start 处理器照常切换状态。
    // 手动停止（stopListening）会撤销两个看门狗。

    /** 阶段一看门狗 Job：WAITING_RESULT 态等待 stt / tts start */
    private var resultWaitJob: kotlinx.coroutines.Job? = null

    /** 阶段二看门狗 Job：THINKING 态等待 tts start */
    private var ttsStartWaitJob: kotlinx.coroutines.Job? = null

    /** 收尾后挂载：阶段一看门狗（结果迟迟不到 → 提示 + 自动恢复聆听） */
    private fun armResultWaitWatchdog() {
        resultWaitJob?.cancel()
        resultWaitJob = viewModelScope.launch(Dispatchers.Main) {
            kotlinx.coroutines.delay(ResultWaitWatchdogPolicy.RESULT_WAIT_TIMEOUT_MS)
            val shouldRecover = ResultWaitWatchdogPolicy.shouldRecover(
                phase = ResultWaitWatchdogPolicy.WaitPhase.WAIT_RESULT,
                elapsedMs = ResultWaitWatchdogPolicy.RESULT_WAIT_TIMEOUT_MS,
                stillWaiting = _deviceState.value == DeviceState.WAITING_RESULT,
                connected = webSocketManager.connectionState.value ==
                    WebSocketManager.ConnectionState.CONNECTED
            )
            if (shouldRecover) {
                // B5 风格埋点：等待超时=疑似服务端未返回结果（或整句未送达），
                // dump 快照供用户反馈闭环
                dumpMicDiagnostics("STT_RESULT_TIMEOUT")
                addLog("⏳ 迟迟未收到识别结果，已自动恢复聆听，请再说一次")
                tryStartListeningInternal()
            }
        }
    }

    /** 非空 stt 到达后挂载：阶段二看门狗（tts start 迟迟不到 → 提示 + 自动恢复聆听） */
    private fun armTtsStartWaitWatchdog() {
        ttsStartWaitJob?.cancel()
        ttsStartWaitJob = viewModelScope.launch(Dispatchers.Main) {
            kotlinx.coroutines.delay(ResultWaitWatchdogPolicy.TTS_START_WAIT_TIMEOUT_MS)
            val shouldRecover = ResultWaitWatchdogPolicy.shouldRecover(
                phase = ResultWaitWatchdogPolicy.WaitPhase.WAIT_TTS_START,
                elapsedMs = ResultWaitWatchdogPolicy.TTS_START_WAIT_TIMEOUT_MS,
                stillWaiting = _deviceState.value == DeviceState.THINKING,
                connected = webSocketManager.connectionState.value ==
                    WebSocketManager.ConnectionState.CONNECTED
            )
            if (shouldRecover) {
                addLog("⏳ AI 迟迟未开始回复，已自动恢复聆听")
                tryStartListeningInternal()
            }
        }
    }

    /** 撤销两个结果等待看门狗（手动停止 / tts start 到达 / 正常轮次推进时调用） */
    private fun cancelResultWaitWatchdogs() {
        resultWaitJob?.cancel()
        ttsStartWaitJob?.cancel()
    }

    // ==================== 本地 VAD ====================

    /**
     * 后台初始化本地 VAD（IO 线程加载模型，约 1 秒内）。
     * 失败不影响基础语音功能，仅关闭对应特性。
     * （原「声纹识别初始化」已随人物识别功能移除，见类字段注释）
     */
    private fun initSpeechModules() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                vadAutoStopEnabled = configManager.isVadEnabled()
            } catch (e: Exception) {
                Log.w(TAG, "读取语音设置失败，使用默认值: ${e.message}")
            }

            // 本地 VAD：说完话自动停止识别
            if (vadAutoStopEnabled) {
                buildSpeechEndDetector()
            }

            // 人物识别（声纹）已彻底移除，不再加载 speaker_model.onnx，
            // 也不再产生任何初始化耗时与常驻内存。
            // 唯一保留动作：一次性清理老版本升级用户的遗留声纹档案数据
            // （生物特征隐私数据，静默删除，失败不影响任何功能）
            runCatching {
                // 注意：getApplication<T> 是泛型方法（T : Application），直接传给
                // 形参为 File 的清理函数会让类型推断产生双上界冲突，故显式指定
                val removed = com.xiaozhi.android.audio.LegacySpeakerDataCleaner
                    .purgeLegacySpeakerProfiles(getApplication<android.app.Application>().filesDir)
                if (removed > 0) Log.i(TAG, "已清理历史版本遗留声纹档案 $removed 个文件")
            }
        }
    }

    /**
     * 创建并启动本地 VAD 检测器（IO 线程调用；初始化与 VAD 故障重建共用）。
     * v2.3.11：新增 [SpeechEndDetector.onVadWorkerFatal] 接线——工作线程推理
     * 连续异常自愈失败时上报，本端兜底收尾当前聆听会话并重建整个检测器，
     * 确保故障不静默、后续会话不失去本地 VAD（否则每轮都退化到 60s 看门狗）。
     */
    private fun buildSpeechEndDetector() {
        try {
            val detector = com.xiaozhi.android.audio.SpeechEndDetector(getApplication())
            detector.onSpeechEnd = { samples, durationMs ->
                onLocalSpeechEnd(samples, durationMs)
            }
            // 帧级续说信号（v2.3.9.1）：弹性宽限期内 VAD 重新检出人声 →
            // 撤销在途收尾，句中停顿不切断（详见 [onLocalSpeechResumed]）
            detector.onSpeechStart = {
                onLocalSpeechResumed()
            }
            // VAD 工作线程致命故障上报（v2.3.11）：自愈重建连续失败，检测器已不可用。
            // 回调来自 VAD 工作线程 → 切主线程处理状态与 UI
            detector.onVadWorkerFatal = { reason ->
                onVadWorkerFatal(reason)
            }
            if (detector.start()) {
                speechEndDetector = detector
                addLog("✅ 本地VAD已启用：说完话将自动停止识别")
            } else {
                addLog("⚠️ 本地VAD模型加载失败，使用服务端停止判定")
            }
        } catch (e: Exception) {
            Log.w(TAG, "VAD 初始化失败: ${e.message}")
            addLog("⚠️ 本地VAD初始化失败：${e.message}")
        }
    }

    /**
     * VAD 工作线程致命故障处理（v2.3.11，回调来自 VAD 工作线程 → 切主线程）：
     *  1. 先摘除瘫痪实例（主线程，杜绝后续路径再使用）；
     *  2. 当前处于 LISTENING → 立即兜底强制收尾（本会话端点感知已失效，
     *     不收尾 = 聆听态悬挂到 60s 看门狗才收敛，用户等待体验极差）；
     *  3. 重建整个检测器——旧实例释放与模型加载（约 1s）全部在 IO 线程执行
     *     （评审 🟡-2：主线程加载模型会卡 UI；[SpeechEndDetector.start] 的
     *     KDoc 亦约定必须在后台线程调用）；
     *  4. 重建完成回主线程补 arm：覆盖「结果看门狗 6s 恢复聆听时新实例尚未
     *     就绪（_deviceState.collect 读到 null 未 arm）」的竞态——只要恢复的
     *     会话仍在聆听，新实例就绪后立即接管端点感知，该会话不失去本地 VAD。
     */
    private fun onVadWorkerFatal(reason: String) {
        viewModelScope.launch(Dispatchers.Main) {
            addLog("⚠️ 本地VAD推理异常（$reason），正在自动重建...")
            Log.w(TAG, "VAD worker fatal($reason)，重建检测器")
            val old = speechEndDetector
            speechEndDetector = null
            // 立即兜底收尾本会话：服务端按已上传音频出结果，空则结果看门狗 6s 恢复聆听
            if (_deviceState.value == DeviceState.LISTENING) {
                forceFinalizeListeningSession("VAD_FATAL")
            }
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    old?.stop()
                } catch (e: Exception) {
                    Log.w(TAG, "旧 VAD 实例停止异常: ${e.message}")
                }
                if (vadAutoStopEnabled) {
                    buildSpeechEndDetector() // 模型加载 ~1s，仅在 IO 线程执行
                }
                viewModelScope.launch(Dispatchers.Main) {
                    // 竞态补 arm（见方法 KDoc 第 4 点）：重复 arm 只重置一次静默期，无副作用
                    if (_deviceState.value == DeviceState.LISTENING) {
                        speechEndDetector?.arm()
                    }
                }
            }
        }
    }

    /**
     * 本地 VAD 检测到一段语音结束（VAD 工作线程回调）。
     * 过 [EndpointGracePolicy] 弹性宽限后自动结束本轮聆听（v2.3.9.1 端点自适应）。
     *
     * 人物识别移除说明（2026-09 派单）：原实现会在本回调内【同步】执行声纹
     * 提取（CAM++ 模型，1 线程 CPU，整段音频前向推理），带来两重延迟——
     *  ① 推理耗时直接串在端点收尾之前，宽限计时起点被推迟 → 每句话的
     *     「说完→出结果」固定叠加数十至数百毫秒（低端机更久）；
     *  ② 推理期间 VAD 工作线程被占死，帧级续说检测（[onLocalSpeechResumed]）
     *     无法及时感知，宽限内续说的撤销灵敏度被拖低。
     * 移除后本回调只做端点收尾，零额外耗时。
     *
     * v2.3.9.1 语义变化：本地 VAD 在静音 1.2s 时切段（v2.3.9 固定 1.6s）——切段
     * ≠ 说完了：切段后先启动一道弹性宽限计时（300-400ms 自适应），宽限内用户
     * 继续说 → 撤销收尾、同一轮聆听继续（句中停顿不切断语义）；宽限期满无续说
     * → 才 stopListening 通知服务端出结果。
     * 「宽限内续说」的感知走两条线：
     *  - 帧级主路径：[SpeechEndDetector.onSpeechStart] → [onLocalSpeechResumed]，
     *    ~32ms 粒度在宽限窗内撤销收尾（撤销后【必须】补挂尾扫兜底计时，见
     *    [scheduleEndpointTailScan]，否则短促噪音撤销收尾后聆听态会永久挂起）；
     *  - 世代核对兜底：收尾任务到期时 [EndpointGraceCoordinator.onFinalizeDue]
     *    发现世代已前进（宽限内又切出新段）则作废本次收尾。
     * 端点总时长 = 1.2s + grace：首轮 1.6s（与 v2.3.9 持平，升级首日不劣化），
     * 干净收尾逐轮收敛至 1.5s（评审 🔴-2 下限 300ms），误切/秒续说自动上浮回 1.6s 封顶。
     */
    private fun onLocalSpeechEnd(samples: FloatArray, durationMs: Long) {
        // 评审 🔴 配套观测（everOpened 漏判埋点）：本地 VAD（置信度判定，独立于上传
        // 门槛）认为用户说了一句话，但本次聆听从未开过上传门 → 整句语音大概率被
        // 门槛挡下、服务端一个字都没收到（轻声/远场漏判路径，用户"说了话无反应"）。
        // 输出 B5 风格诊断快照，让该漏判在真机数据中可见（门限是否需要继续调整，
        // 以这里的观测分布为准）。
        // hotfix v2.5.1（评审 🔴-1 修复注意①）：本观测段口径保持不变（仅 !everOpened
        // 触发，GATE_NEVER_OPENED 快照+提示）；伪端点守卫自本段抬出独立判定（见下）。
        if (!listenGate.everOpened) {
            Log.w(TAG, "ListenGate 漏判观测: 本地VAD判定说完(${durationMs}ms)但上传门从未打开，本次语音未上传服务端")
            dumpMicDiagnostics("GATE_NEVER_OPENED")
        }

        // ===== v2.5.0 §4.4-1 播放期伪端点守卫（自声主导的假"说完"） =====
        // hotfix v2.5.1（RCA-3-4，评审 🔴-1）：守卫自 !everOpened 观测段抬出，升级为
        // 时间窗语义——吞伪端点条件 = 播放中（[isPhoneAudioActive]）+ 非旁路
        // （[isSelfListenBypassed]，RCA-1 场景护栏）+ 收尾时刻不在「最后开门态」
        // [PSEUDO_ENDPOINT_GUARD_WINDOW_MS] 时间窗内（ListenGatePolicy
        // .wasGateOpenWithinMs）。三分支覆盖：
        //  - 从未开门（everOpened=false，lastGateOpenMomentMs=0）→ 窗判定恒 false
        //    → 照旧吞（v2.5.0 原口径行为不变）；
        //  - 开过门但距最后开门态 >2s（真句收尾通常 <1s；报告 §3.2 证据二场景：
        //    真人开门一次 → 音乐继续污染 VAD → 伪端点劫持应答）→ 同样吞（本次
        //    修复核心——旧实现 everOpened=true 对整个会话豁免守卫，音乐继续污染
        //    VAD 的伪端点漏吞）；
        //  - 窗内收尾（真句 <2s）→ 放行正常收尾（约束③：真人语句不被吞）。
        // hotfix v2.5.1（RCA-1，SRE v4 §7.1-a）：豁免口径换场景护栏裁决
        // [isSelfListenBypassed]——常开+TTS/清唱播放期不再豁免守卫
        // （伪端点照吞）；常开+音乐发声期豁免保持（音乐上传是常开诉求
        // 本身）；限时会话豁免照旧（安全形态）。
        // 线程模型（评审 🔴-1 修复注意②）：本方法在 VAD 工作线程直调，
        // lastGateOpenMomentMs 由录音帧循环线程写——ListenGatePolicy 侧已补
        // @Volatile（防 32 位 ART Long 撕裂 + 可见性）；nowMs 用
        // SystemClock.elapsedRealtime() 与帧循环（listenGate.process 注入时钟）
        // 同钟，避免与可回拨的 System.currentTimeMillis 混钟导致窗口误判。
        // v2.5.2 修复②（P0·要求 a「无真实音乐播放时绝不进入该提示与拦截」）：
        // 守卫增加「真实音频正证据」门禁 [listenGate.playbackGateBlockedLoudFrames]
        // >0——本会话至少存在「达常规门槛但被播放抬升门槛挡下」的帧（麦克风里
        // 真实存在播放回声）。误判场景（静音房间/无音频，播放先验为粘滞假象）：
        // 被挡帧恒 0 → 不吞收尾、不出「音乐播放中」提示，落到下方正常收尾/
        // 漏判观测链路（真人语音恢复识别）；真·播放场景回声必然产生达阈被挡帧
        // （>0），v2.5.1 守卫语义不变。先验消费同步换
        // [isPhoneAudioActiveForListening]（静音反证悬挂时守卫不再拦截）。
        val gateGuardNowMs = SystemClock.elapsedRealtime()
        if (isPhoneAudioActiveForListening() && !isSelfListenBypassed() &&
            listenGate.playbackGateBlockedLoudFrames > 0L &&
            !listenGate.wasGateOpenWithinMs(PSEUDO_ENDPOINT_GUARD_WINDOW_MS, gateGuardNowMs)
        ) {
            if (!listenGate.everOpened) {
                Log.i(TAG, "SELF_ECHO_ENDPOINT_SWALLOWED{duration_ms=$durationMs}")
                // 用户文案复用本漏判观测位：播放期成因大概率是「被音乐盖住」（回声底
                // 抬升门槛挡下），给出可行动指引而非泛泛的"音量偏轻"
                addLog("🎵 音乐播放中，你的声音被音乐盖住未能识别（可暂停音乐或大声一点）")
            } else {
                // 独立埋点（评审 🔴-1 修复注意①）：「开过门但超窗」吞支路与「从未
                // 开门」吞支路分开计数——真机观测分别归因「门槛挡下整句」与「开门
                // 后音乐继续污染 VAD」两类伪端点（GATE_NEVER_OPENED 观测段口径不变）
                Log.i(TAG, "SELF_ECHO_ENDPOINT_SWALLOWED_STALE=1{duration_ms=$durationMs}")
                addLog("🎵 音乐播放中，你的声音被音乐盖住未能识别（可暂停音乐或大声一点）")
            }
            // 吞收尾公共动作：上报 listen stop 只会换来一次空 stt 的无谓往返。
            // 取消在途收尾任务、reset 端点协调器（世代归零，下一段从头计时）继续等
            // 真人开门。兜底：60s 聆听看门狗强制收尾 → 空 stt 走 §4.4-2 三抑制 →
            // ~66s 无感滚动一轮（设计 §4.4-3，看门狗零改动复用）。
            pendingEndpointJob?.cancel()
            endpointCoordinator.reset()
            return
        }

        if (!listenGate.everOpened) {
            // v2.3.10：用户可见提示——整句被上传门槛挡下、服务端一个字都没收到，
            // 后续必然「未识别到内容」。明确告知原因（而不是让用户面对无解释的
            // "识别不出"），上传门槛治理本身保持不变（守噪音治理成果）
            addLog("⚠️ 听到你说话但音量偏轻，未能上传（可靠近手机或稍微大声一点）")
        }

        if (!vadAutoStopEnabled) return

        // ===== 自适应端点收尾（v2.3.9.1） =====
        // 本方法在 VAD 工作线程调用；世代/在途判定下沉 [EndpointGraceCoordinator]
        // （原子状态机，跨线程安全），计时任务在主线程执行。
        // 时序示例（grace=400ms，句中停顿 1.3s 场景）：
        //   seg1 切段（gen=1，pending=true，job1 定时 400ms）
        //   └ +100ms 用户续说：VAD 帧级检出人声 → [onLocalSpeechResumed] 撤销 job1、
        //     宽限上调（停顿型用户自适应）→ 同一轮聆听继续，silero 积累新段
        //   └ 新段说完 +1.2s 静音 → seg2 切段（gen=2，pending=true，job2 定时宽限）
        //   └ job2 到期：世代核对通过且状态仍 LISTENING → 干净收尾：
        //     宽限下调（收敛）、stopListening 通知服务端出结果
        val plan = endpointCoordinator.onSegmentArrive()
        pendingEndpointJob = viewModelScope.launch(Dispatchers.Main) {
            kotlinx.coroutines.delay(plan.graceMs)
            // 先核对聆听状态：会话已结束（手动停止/断连）则不动协调器状态
            if (_deviceState.value != DeviceState.LISTENING) return@launch
            // 世代核对：宽限期间用户又说话（新段已自增世代）→ 不是说完，继续聆听
            if (!endpointCoordinator.onFinalizeDue(plan.generation)) return@launch
            // 干净收尾：确实说完了。记录收尾时刻（秒续说观测用），stopListening 通知服务端
            lastEndpointFinalizeElapsed = SystemClock.elapsedRealtime()
            stopListening()
            // v2.3.10：收尾后进入「识别中」（WAITING_RESULT）而非回落 IDLE——
            // 会话仍在进行、服务端正在识别，旧实现显示"点击按钮开始对话"与事实
            // 相悖（用户误以为对话卡死）；同时挂结果等待看门狗（6s 有界自愈）
            _deviceState.value = DeviceState.WAITING_RESULT
            armResultWaitWatchdog()
            addLog("🛑 检测到你说完了（${durationMs / 1000.0}s），等待识别结果...")
        }
    }

    /**
     * 帧级续说信号（VAD 工作线程回调，[SpeechEndDetector.onSpeechStart] 接线）：
     * 宽限期内 VAD 重新检出人声 = 上一段切在句中停顿里、用户还在继续说。
     * 撤销在途收尾任务、同一轮聆听继续；协调器同时上调宽限（停顿型用户自适应，
     * 端点永不慢于 v2.3.9 的 1.6s 封顶）。无在途收尾时（会话内首次开口）为空操作。
     *
     * v2.3.9.1 评审 🔴-1：撤销成功后【必须】补挂尾扫兜底计时——
     * 若该次续说是 <0.4s 的短促人声型噪音（不成段 → 世代不前进），撤销后
     * 在途收尾队列即被清空，之后用户不再说话时无人收尾，聆听态将永久挂起、
     * 识别结果永不返回。尾扫兜底见 [scheduleEndpointTailScan]。
     */
    private fun onLocalSpeechResumed() {
        val claimedGeneration = endpointCoordinator.onSpeechResumedWithinGrace()
        if (claimedGeneration >= 0) {
            pendingEndpointJob?.cancel()
            Log.d(TAG, "端点宽限内检出续说（句中停顿兜住），收尾撤销，grace=${endpointGrace.graceMs}ms")
            // 🔴-1 防线：撤销的同时补挂「尾扫兜底计时」，恢复「说完必然收尾」闭环
            scheduleEndpointTailScan(claimedGeneration)
        }
    }

    /**
     * 尾扫兜底计时（v2.3.9.1 评审 🔴-1 防线，主线程）。
     *
     * 挂载时机：帧级续说撤销在途收尾后（[onLocalSpeechResumed]）。
     * 消除的挂起路径：宽限内出现短促人声型噪音（"嗯"、咳嗽等 <0.4s 不成段）
     * → 帧级续说撤销了正常收尾 → 若用户此后不再说话，世代不再前进、收尾队列
     * 已空 → 聆听态永久挂起（keepalive 维持连接，连 1005 空闲断链都不触发）。
     *
     * 防线设计（世代键控 + 链上限 + 到期先查最后说话时刻，三层过滤）：
     *  1. 延迟 = VAD 静音线 1.2s + 当前宽限：若宽限内续说是真语音（≥0.4s），
     *     新段会在「其结束后 1.2s」成段并接管正常收尾 → 尾扫到期世代核对失败，
     *     自动作废（不与正常路径抢跑）；
     *  2. 链上限（v2.3.11 修复「恒顺延无上限」）：POSTPONE 的顺延条件是「距最后
     *     检出人声 <1s」，持续人声型噪音（电视/音乐）会让该条件永远成立——旧实现
     *     无限顺延、聆听态永久挂起。现记录尾扫链起点，顺延透传不清零，总时长
     *     达 [EndpointGraceCoordinator.TAIL_SCAN_MAX_CHAIN_MS] 即强制收尾；
     *  3. 到期时核查 [SpeechEndDetector.msSinceLastVoiceMs]（检测器帧级维护，
     *     说话中持续刷新）：距最后说话不足 1s = 还在说话/刚开口 → 顺延重挂，
     *     连续说话一路顺延直到真正静音（不伤连续语流）；
     *  4. 世代未变 + 已静音超 1s → 兜底收尾（与干净收尾同规则下调宽限）。
     * 任何收尾都会被 [stopListening]/[reset]/打断路径的 cancel+reset 双保险清理。
     *
     * @param claimedGeneration 被撤销收尾的世代号
     * @param chainStartElapsed 尾扫链起点（elapsedRealtime）；默认 now = 新链首挂
     */
    private fun scheduleEndpointTailScan(
        claimedGeneration: Long,
        chainStartElapsed: Long = SystemClock.elapsedRealtime(),
    ) {
        pendingEndpointJob = viewModelScope.launch(Dispatchers.Main) {
            kotlinx.coroutines.delay(endpointCoordinator.tailScanDelayMs())
            // 先核对聆听状态：会话已结束（手动停止/断连）则不碰协调器状态
            if (_deviceState.value != DeviceState.LISTENING) return@launch
            val voiceAgeMs = speechEndDetector?.msSinceLastVoiceMs() ?: Long.MAX_VALUE
            val chainElapsed = SystemClock.elapsedRealtime() - chainStartElapsed
            when (endpointCoordinator.onTailScanDue(claimedGeneration, voiceAgeMs, chainElapsed)) {
                EndpointGraceCoordinator.TailScanDecision.FINALIZE -> {
                    // 兜底收尾：确实说完了。与正常收尾同规则记录时刻并通知服务端
                    lastEndpointFinalizeElapsed = SystemClock.elapsedRealtime()
                    Log.d(TAG, "尾扫兜底收尾：gen=$claimedGeneration 距最后说话 ${voiceAgeMs}ms")
                    stopListening()
                    // 与干净收尾同语义：进入「识别中」+ 挂结果等待看门狗（v2.3.10）
                    _deviceState.value = DeviceState.WAITING_RESULT
                    armResultWaitWatchdog()
                    addLog("🛑 检测到你说完了，等待识别结果...")
                }
                EndpointGraceCoordinator.TailScanDecision.FORCE_FINALIZE -> {
                    // 链上限强制收尾（v2.3.11）：持续噪音使「还在说话」永远成立时，
                    // 必须在有限时长内终结尾扫链——最坏代价是噪音段出一条空结果，
                    // 换取聆听态绝不永久挂起（见协调器 TAIL_SCAN_MAX_CHAIN_MS 注释）
                    Log.w(TAG, "尾扫链达上限强制收尾：gen=$claimedGeneration 链长=${chainElapsed}ms")
                    dumpMicDiagnostics("TAIL_SCAN_FORCE_FINALIZE")
                    stopListening()
                    _deviceState.value = DeviceState.WAITING_RESULT
                    armResultWaitWatchdog()
                    addLog("🛑 环境音持续，已按兜底规则结束聆听...")
                }
                EndpointGraceCoordinator.TailScanDecision.POSTPONE ->
                    // 还在说话/刚开口：顺延重挂（同一世代键控 + 同一链起点，静音或达上限后再收）
                    scheduleEndpointTailScan(claimedGeneration, chainStartElapsed)
                EndpointGraceCoordinator.TailScanDecision.VOID ->
                    // 宽限内续说真的又成段（正常收尾已接管）或会话已重置：作废
                    Unit
            }
        }
    }

    /** 设置页保存后热应用语音设置（无需重启）。
     *  （原声纹阈值/称呼热应用逻辑已随人物识别功能移除，仅保留 VAD 开关热应用） */
    fun applySpeechSettings() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                vadAutoStopEnabled = configManager.isVadEnabled()
                // ===== v2.5.0 §4.5-2 L3 设置常开开关热应用（无需重启聆听） =====
                // hotfix v2.5.1（RCA-1 场景护栏，SRE v4 §7.1-a）口径更新：
                // 开关位即时生效；常开语义不再是「等效永久自声识别会话」（旧三防线
                // 整体旁路已废弃——L1 旁路/端点守卫旁路/L2 停用是自问自答循环根因），
                // 改由 [SelfListenSession.composeSelfListenBypass] 场景裁决：
                // 仅「音乐发声期（无 TTS 出声）」旁路，TTS/清唱播放期保留
                // L1 门控与伪端点守卫。埋点：常开位开→关时按
                // setting_toggle→setting_off 口径出一条 SELF_LISTEN_SESSION
                // （duration=常开持续时长，§4.5 状态机）
                val newSelfListen = configManager.isSelfVoiceRecognitionEnabled()
                if (newSelfListen != selfListenSettingEnabled) {
                    val now = SystemClock.elapsedRealtime()
                    if (newSelfListen) {
                        selfListenSettingEnabledAtMs = now
                        addLog("🎧 已开启「识别手机声音」常开模式")
                    } else {
                        val durationMs = if (selfListenSettingEnabledAtMs > 0L) {
                            now - selfListenSettingEnabledAtMs
                        } else 0L
                        selfListenSettingEnabledAtMs = 0L
                        // 限时语音会话（若有）不受常开位关闭影响——独立状态位，
                        // 由自身超时/语音停止/断连路径收口（§4.5 边界）
                        addLog("🎧 已关闭「识别手机声音」，恢复默认模式")
                        Log.i(TAG, "SELF_LISTEN_SESSION{enter_reason=${SelfListenSession.ENTER_SETTING_TOGGLE}, " +
                            "exit_reason=${SelfListenSession.SETTING_OFF}, duration_ms=$durationMs}")
                    }
                    selfListenSettingEnabled = newSelfListen
                }
            } catch (e: Exception) {
                Log.w(TAG, "应用语音设置失败: ${e.message}")
            }
        }
    }

    fun interruptSpeaking() {
        // 1. 通知服务器中止 TTS 下发
        webSocketManager.sendAbort()
        // 2. 立即停止本地音频播放并清空缓冲（关键修复：否则已缓冲的 TTS 会继续播完）
        audioPlayer.stopAndClear()
        // 2.5 撤销可能遗留的端点收尾任务（防御）：正常时序下 SPEAKING 态不会有在途
        //     收尾（收尾仅在 LISTENING 态调度，且到期有状态核对），但断连等异常路径
        //     可能让旧任务存活到本方法之后——进入新聆听会话前显式清掉最稳妥
        pendingEndpointJob?.cancel()
        endpointCoordinator.reset()
        // 3. 先重置上传门槛再切聆听状态（评审 🟡 换序竞态修复，同 tryStartListeningInternal）：
        //    上传门槛重置 + holdoff 窗：打断瞬间扬声器仍在出声（回声尾音衰减需数百 ms），
        //    600ms 内不放行上传，避免回声尾音被服务端转写为"用户语音"而形成
        //    「打断→识别回声→AI 再应答→再打断」的循环（见 [ListenGatePolicy] 类注释）。
        //    打断路径 TTS 必然正在出声 → 显式 echoRisk=true，走完整 600ms 回声衰减窗
        //    （v2.3.9.1 的快速放行窗只用于无近期 TTS 的冷启动/唤醒场景，此处不适用）
        listenGate.onListeningStart(SystemClock.elapsedRealtime(), echoRisk = true)
        // v2.5.2 修复②（P0）：打断后立即重新聆听 = 新会话，复位静音反证看门狗
        resetPlaybackPriorSilenceWatch()
        _deviceState.value = DeviceState.LISTENING
        webSocketManager.sendListenStart("auto")
        if (!audioRecorder.isRunning()) {
            audioRecorder.start()
        }
        // 会话级兜底看门狗（v2.3.11）：打断重听路径同样挂载（漏挂=该路径无兜底）
        armListeningSessionWatchdog()
        addLog("打断说话，重新聆听...")
    }

    // 旧内联 RMS 打断判定（detectUserInterruption）已删除，
    // 逻辑下沉至 [BargeInPolicy]（纯 Kotlin 策略类，带单测），
    // 接线点见上方 pcmData 采集分发的 DeviceState.SPEAKING 分支。

    fun retryOta() {
        viewModelScope.launch(Dispatchers.IO) {
            _otaStatus.value = null
            addLog("正在重试OTA请求...")
            val otaResult = activationService.fetchOtaAsync()
            when (otaResult) {
                "activated" -> {
                    addLog("✅ 设备已激活，配置已更新，重新连接...")
                    webSocketManager.disconnect()
                    kotlinx.coroutines.delay(300)
                    startConnection()
                }
                "need_code" -> {
                    addLog("📋 设备未激活，请到 xiaozhi.me 输入验证码")
                }
                else -> {
                    val otaErr = activationService.otaError.value
                    if (otaErr != null) {
                        _otaStatus.value = otaErr
                        addLog("⚠️ $otaErr")
                    }
                }
            }
        }
    }

    /**
     * 用户在 xiaozhi.me 网页绑定设备后，手动触发重新检查 OTA。
     * 如果服务器确认已激活，则更新配置并重连。
     */
    fun checkAfterBinding() {
        viewModelScope.launch(Dispatchers.IO) {
            addLog("🔍 正在检查设备是否已绑定...")
            val otaResult = activationService.fetchOtaAsync()
            when (otaResult) {
                "activated" -> {
                    addLog("✅ 设备已激活！正在连接服务器...")
                    webSocketManager.disconnect()
                    kotlinx.coroutines.delay(300)
                    startConnection()
                }
                "need_code" -> {
                    addLog("❌ 设备还未绑定，请在 xiaozhi.me 完成添加后再点此按钮")
                }
                else -> {
                    val otaErr = activationService.otaError.value
                    if (otaErr != null) {
                        _otaStatus.value = otaErr
                        addLog("⚠️ $otaErr")
                    }
                }
            }
        }
    }

    fun skipOtaAndConnect() {
        viewModelScope.launch {
            webSocketManager.disconnect()
            _otaStatus.value = null
            addLog("🚫 跳过OTA，重置配置并直接连接...")
            // 强制重置网络配置为默认值，防止之前被改错
            configManager.resetNetworkConfig()
            // 强制设置为已激活状态
            activationService.forceActivated()
            startConnection()
        }
    }

    fun reconnectWebSocket() {
        viewModelScope.launch {
            if (webSocketManager.connectionState.value == WebSocketManager.ConnectionState.CONNECTED) {
                addLog("已经在连接中")
                return@launch
            }
            addLog("🔄 重新连接服务器...")
            webSocketManager.disconnect()
            kotlinx.coroutines.delay(500)
            startConnection()
        }
    }

    /**
     * 开启/关闭桌面宠物悬浮窗。
     * 需要悬浮窗权限（SYSTEM_ALERT_WINDOW），没有权限时引导用户去授权。
     * @return true=已发起开启/关闭操作, false=需要授权
     */
    fun togglePet(): Boolean {
        val context = getApplication<Application>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !android.provider.Settings.canDrawOverlays(context)) {
            addLog("⚠️ 需要悬浮窗权限，请在设置中开启\"显示在其他应用上层\"")
            // 引导用户授权（通过 Activity 触发，这里只返回 false 让 UI 处理）
            return false
        }
        val intent = Intent(context, FloatingPetService::class.java).apply {
            action = FloatingPetService.ACTION_TOGGLE
        }
        // Android 8+ 必须用 startForegroundService 启动前台服务，否则后台启动会被系统拒绝
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
        addLog("🐾 切换桌面宠物 (当前: ${if (FloatingPetService.petVisible) "显示中" else "隐藏"})")
        return true
    }

    fun resetDeviceIdentity() {
        viewModelScope.launch {
            webSocketManager.disconnect()
            _otaStatus.value = null
            addLog("正在重置设备身份...")
            activationService.resetDeviceIdentity()
            val otaErr = activationService.otaError.value
            if (otaErr != null) {
                _otaStatus.value = otaErr
                addLog("⚠️ $otaErr")
            } else {
                addLog("✅ 设备身份已重置")
            }
            // Reconnect with current config
            startConnection()
        }
    }

    private fun addLog(message: String) {
        val current = _logMessages.value.toMutableList()
        current.add(message)
        if (current.size > 100) current.removeAt(0)
        _logMessages.value = current
    }

    /**
     * [MicDiag] 诊断快照专用写入（淘汰语义与 [addLog] 一致：FIFO 保留最新 100 条）：
     * 写入 [micDiagLogs] 独立缓冲，不进用户可见的连接日志面板。
     * 线程模型（评审 🟡-1 修正）：13 处触发点大多在主线程，但 GATE_NEVER_OPENED
     * 在 onLocalSpeechEnd 内由 SpeechEndDetector.onSpeechEnd 在 VAD 工作线程直调，
     * 存在跨线程并发写入——故必须用 update{} 原子读改写（CAS），消除
     * last-write-wins 丢记录的竞态（旧 addLog 同款竞态为既有遗留，另行跟进）。
     */
    private fun addDiagLog(message: String) {
        _micDiagLogs.update { current -> (current + message).takeLast(100) }
    }

    /**
     * 本地命令解析：从用户语音文本中识别常用命令并直接执行。
     * 这是 AI 服务器 MCP 工具调用的保底方案——即使 AI 只回复文字不调工具，
     * 本地也能识别并执行闹钟、天气、拨号等操作。
     */
    /**
     * 把本地工具（天气/新闻/股票/视频/搜索/翻译/音乐等 API）查询到的结果，
     * 交给小智大模型（LLM）做合理总结后用语音播报给用户。
     *
     * 实现方式：把 API 原始结果包装成一段明确的「系统提示」，
     * 通过 sendSystemText（模拟 STT）发给 AI 服务器，让 LLM 把它理解为
     * 「这是本地工具查询到的信息，需要整理成自然口语播报给用户」，
     * 而不是把原始数据直接念出来或当成用户输入。
     *
     * @param intent  用户意图描述（如"北京天气""贵州茅台股票"），用于让 LLM 知道语境
     * @param result  本地工具返回的原始结果
     */
    private fun reportToolResult(intent: String, result: String) {
        if (result.isBlank()) return
        val prompt = "（系统提示：用户询问$intent，本地工具查询到以下信息，" +
            "请基于这些信息用自然、简洁的口语向用户播报要点，不要复述原始格式。）\n$result"
        addLog("🤖 交由大模型整理播报：$intent")
        webSocketManager.sendSystemText(prompt)
    }

    // ==================== 手机自声识别控制 v2.5.0：聚合先验/上下文供给/会话管理（设计 §4.0/§4.2/§4.5） ====================

    /**
     * 手机发声中（聚合先验，§4.0）：三个发声源按强弱先验聚合——
     *  ① TTS 缓冲出声（ttsPlaybackActive，强先验：本端已知。状态机互斥下
     *     LISTENING 期的残余存活形态 = tts stop 后缓冲仍在冲刷的尾音窗，恰是
     *     回声残余需要门控的窗口，§6-R7；
     *     v2.5.2 修复②：真实下降沿由 AudioPlayer 自然播完判定（静默窗 600ms）
     *     发出，尾音窗恢复「短窗」设计语义；再叠加 [consumeTtsStickyReset]
     *     粘滞看门狗兜底，粘滞必然有界）；
     *  ② 应用内音乐 playState ∈ {PLAYING, LOADING}（强先验，含起播缓冲期——
     *     LOADING 时扬声器尚未出声但即将出声，提前抬门防止起播瞬间的静音帧
     *     被误判「环境安静」而开门；v2.5.2 修复②：LOADING 加
     *     [MUSIC_LOADING_GRACE_MS] 宽限，防 prepared 永不回调时 LOADING 粘滞）；
     *  ③ 外部音乐 isMusicActive（弱先验，200ms 限频的跨进程查询，无法区分
     *     哪个 App 在放，但「有第三方媒体在响」对本门控语义已足够）。
     *
     * 线程模型：录音帧循环（LISTENING 门控）/VAD 工作线程（端点守卫）/主线程
     * （stt 分支）三方调用；各字段为 StateFlow 只读或 @Volatile，无锁安全。
     */
    private fun isPhoneAudioActive(): Boolean {
        // TTS 出声取 @Volatile ttsPlaybackActive 镜像（isPlayingState 的 collector 维护，
        // 见下方 collector 接线——SharedFlow 无同步 .value，replay 缓存读取不如镜像直白）
        // v2.5.2 修复②（要求 b）：经粘滞看门狗消费——出声标志超时无投喂则强制复位
        if (consumeTtsStickyReset(SystemClock.elapsedRealtime())) return true
        val musicState = musicPlayer.playState.value
        when (musicState) {
            MusicPlayerManager.PlayState.PLAYING -> return true
            MusicPlayerManager.PlayState.LOADING -> {
                // v2.5.2 修复②（要求 b）：LOADING 只在宽限窗内视作播放中，
                // 防 prepared 永不回调/网络挂起时 LOADING 粘滞挡住聆听。
                // 超宽限不改 MusicPlayerManager 状态机（避免扩大改动面），
                // 仅本先验不再视作播放 + 埋点观测
                val since = musicLoadingSinceElapsedMs
                if (since == 0L || SystemClock.elapsedRealtime() - since <= MUSIC_LOADING_GRACE_MS) {
                    return true
                }
                Log.w(TAG, "MUSIC_LOADING_STALE{since_ms=${SystemClock.elapsedRealtime() - since}}（LOADING 超宽限，不再视作播放中）")
            }
            else -> { /* IDLE/PAUSED/ERROR 非播放 */ }
        }
        return isMusicActiveLimited()
    }

    /**
     * v2.5.2 修复②（P0·要求 a/c）：聆听语境先验——聚合先验叠加会话级
     * 「静音反证」悬挂位。仅限聆听门控与伪端点守卫两个消费点；SPEAKING
     * 打断判定保持原始聚合先验（回声余量语义不受悬挂影响，RCA-2 不回退）。
     */
    private fun isPhoneAudioActiveForListening(): Boolean =
        isPhoneAudioActive() && !playbackPriorSuspended

    /**
     * v2.5.2 修复②（P0·要求 b「音乐状态加超时自动复位、防粘滞卡死」）：
     * TTS 粘滞看门狗。ttsPlaybackActive=true 但距最后一次 TTS 音频投喂
     * （[lastTtsAudioFedElapsedMs]）超过 [TTS_STICKY_RESET_MS] → 判定粘滞，
     * 强制复位并补齐下降沿语义（lastTtsPlaybackEndElapsed/ttsTailKeepUntilMs
     * 与 collector 下降沿同口径），返回复位后的 false。
     * 正常链路下降沿已由 AudioPlayer 自然播完判定发出（播完 600ms 后），
     * 本看门狗是兜底路径——幂等重复置位无副作用（间隔只会更大）。
     * @return true = TTS 确实在出声；false = 不出声（含粘滞复位）
     */
    private fun consumeTtsStickyReset(nowMs: Long): Boolean {
        if (!ttsPlaybackActive) return false
        if (nowMs - lastTtsAudioFedElapsedMs <= TTS_STICKY_RESET_MS) return true
        // 粘滞复位：补下降沿（幂等）
        ttsPlaybackActive = false
        lastTtsPlaybackEndElapsed = nowMs
        ttsTailKeepUntilMs = nowMs + TTS_TAIL_KEEP_MS
        Log.w(TAG, "TTS_STICKY_RESET{idle_ms=${nowMs - lastTtsAudioFedElapsedMs}}（出声标志超时自动复位）")
        return false
    }

    /**
     * v2.5.2 修复②（P0·要求 b/c）：会话级「播放先验静音反证」看门狗。
     *
     * 反证逻辑：播放先验声称播放中 → 扬声器紧贴麦克风，麦克风必然持续听到
     * 高于常规开门门槛的声音；若聆听会话内连续 [PLAYBACK_PRIOR_SILENCE_RESET_FRAMES]
     * （3s）无任何达阈帧、且本会话 [ListenGatePolicy] 从未拦下任何达常规门槛的帧
     * （playbackGateBlockedLoudFrames==0，即从未见过真实播放回声证据）→
     * 「播放中」必为误判（v2.5.1 用户实证：未放歌却全程报「音乐播放中」且
     * 一句都无法识别）。此时置位 [playbackPriorSuspended]，本会话剩余时间
     * 强制按非播放期门控——恢复正常聆听的全部语义（常规门槛/常规 streak/
     * VAD 佐证放行/底噪 warmup），伪端点守卫同步放行（消费同一位）。
     *
     * 为什么还需此看门狗（已有 AudioPlayer 播完判定 + TTS 粘滞看门狗）：
     * 覆盖「外部弱先验 isMusicActive 机型级粘滞/第三方应用卡 PLAYING 态」
     * 这两个本端代码无法根除的误判源——静音反证与真实播放场景物理正交
     * （真在放歌麦克风必有达阈回声，反证不误触发；真播放期 loud 帧会把
     * streak 清零、blockedFrames>0 也不会触发悬挂）。
     *
     * 「无声」判据：rms < 常规开门门槛（[ListenGatePolicy.currentOpenThresholdRms]
     * 即 v2.3.13 非播放期门槛，播放抬升量不参与）且 VAD 未检出人声。门槛口径
     * 不能用播放抬升门槛——误判场景下播放底噪窗以静音初始化，抬升门槛恒等于
     * 底噪×2.0≈环境噪音，永远判不出「无声」；常规门槛对「环境完全静音」
     * 的判定足够稳健。
     *
     * 线程模型：仅录音帧循环线程调用（与 listenGate.process 同域），
     * playbackPriorSuspended 跨线程读 → @Volatile。
     */
    private fun updatePlaybackPriorSilenceWatch(
        nowMs: Long,
        rms: Float,
        vadActive: Boolean,
        playbackActive: Boolean,
        selfListenActive: Boolean
    ) {
        if (playbackPriorSuspended) return
        // 非播放语境/旁路语境：不构成反证，清 streak（悬挂位已置位时直接返回，
        // 本会话不再回摆，避免门槛抖动）
        if (!playbackActive || selfListenActive) {
            playbackPriorSilentStreakFrames = 0
            return
        }
        // 有声即清零：达常规门槛（真实播放必有）或 VAD 检出人声
        if (vadActive || rms >= listenGate.currentOpenThresholdRms()) {
            playbackPriorSilentStreakFrames = 0
            return
        }
        playbackPriorSilentStreakFrames++
        if (playbackPriorSilentStreakFrames >= PLAYBACK_PRIOR_SILENCE_RESET_FRAMES &&
            listenGate.playbackGateBlockedLoudFrames == 0L
        ) {
            playbackPriorSuspended = true
            playbackPriorSilentStreakFrames = 0
            Log.i(TAG, "MUSIC_PRIOR_SILENT_RESET{silent_frames=$PLAYBACK_PRIOR_SILENCE_RESET_FRAMES, blocked_frames=0}（播放先验静音反证成立，本会话恢复正常聆听门控）")
            addLog("🔇 未检测到手机发声，恢复正常聆听")
        }
    }

    /**
     * v2.5.2 修复②（P0）：新聆听会话启动时复位静音反证看门狗（会话级状态）。
     * 在两处 listenGate.onListeningStart 调用点接线（tryStartListeningInternal /
     * interruptSpeaking）。
     */
    private fun resetPlaybackPriorSilenceWatch() {
        playbackPriorSuspended = false
        playbackPriorSilentStreakFrames = 0
    }

    /**
     * 弱先验限频查询（§4.0）：[AudioManager.isMusicActive] 是跨进程 binder 查询，
     * 帧循环 20ms/帧不可直查，按 [IS_MUSIC_ACTIVE_QUERY_INTERVAL_MS] 缓存。
     */
    private fun isMusicActiveLimited(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - isMusicActiveLastQueryMs >= IS_MUSIC_ACTIVE_QUERY_INTERVAL_MS) {
            isMusicActiveLastQueryMs = now
            isMusicActiveCached = audioManager.isMusicActive
        }
        return isMusicActiveCached
    }

    /**
     * hotfix v2.5.1（RCA-1 场景护栏，SRE v4 §RCA-1/§7.1-a）：自声识别「应旁路」组合态。
     * 旧口径（会话||常开，[SelfListenSession.composeSelfListenActive]）把常开位放大为
     * 「等效永久自声识别会话」——L1 门控/伪端点守卫/L2 三防线整体旁路（RCA-1，判定
     * 成立·设计缺陷）。新口径由 [SelfListenSession.composeSelfListenBypass] 裁决
     * （纯函数单测固定）：限时会话照旧；常开位仅「音乐发声期（无 TTS）」旁路。
     *
     * 消费点四处（原 isSelfListenActive 消费点全量换用）：L1 门控 selfListenActive
     * 传参（pcmData.collect）/伪端点守卫（onLocalSpeechEnd）/L2 直通（stt 分支）/
     * 播放期空 stt 三抑制（SELF_ECHO_EMPTY_STT）。
     * 线程模型：录音帧循环/VAD 工作线程/主线程三方调用——各字段为 StateFlow 只读
     * 或 @Volatile（ttsPlaybackActive/selfListenSettingEnabled），musicPlayer.playState
     * 为 StateFlow .value，同 [isPhoneAudioActive] 无锁口径。
     */
    private fun isSelfListenBypassed(): Boolean =
        SelfListenSession.composeSelfListenBypass(
            sessionActive = selfListenSession.isActive,
            settingEnabled = selfListenSettingEnabled,
            ttsPlaybackActive = ttsPlaybackActive,
            musicPlaybackActive = isMusicOnlyPlaybackActive(),
        )

    /**
     * 音乐发声期判据（RCA-1 场景护栏的「音乐」侧，无 TTS 强先验）：
     * 应用内音乐 PLAYING/LOADING（强先验）或外部音乐 isMusicActive（弱先验限频）。
     * TTS 出声态不并入——由 [isSelfListenBypassed] 的 ttsPlaybackActive 分支单独
     * 裁决（TTS 期一律不旁路，含与音乐叠加的场景）。
     */
    private fun isMusicOnlyPlaybackActive(): Boolean {
        val musicState = musicPlayer.playState.value
        return musicState == MusicPlayerManager.PlayState.PLAYING ||
            musicState == MusicPlayerManager.PlayState.LOADING ||
            isMusicActiveLimited()
    }

    /**
     * 当前 TTS 出声是否清唱（sing_song）播放期（hotfix v2.5.1，RCA-2 §7.2-3）：
     * TTS 出声中 && 清唱守卫窗未过期（[singSongGuardUntilMs]）。供
     * BargeInPolicy.singSongActive——清唱期打断门槛整体 ×1.5
     * （[BargeInPolicy.singSongEchoFactor]）。
     * @param nowMs 调用方单调时钟（elapsedRealtime 基准，录音帧循环传入）
     */
    private fun isSingSongPlaybackActive(nowMs: Long): Boolean =
        ttsPlaybackActive && nowMs < singSongGuardUntilMs

    /**
     * 组装 L2 回声匹配上下文（§4.3 供给三源，stt 每次到达时逐次现算）：
     *  ① TTS 尾句：出声结束 +3s 保留窗内的最近 2 句（兜 AEC 长混响尾音）；
     *  ② 歌词窗口：应用内音乐 PLAYING 且有 LRC 挂载时，按当前进度 ±4s/±2 行；
     *  ③ 歌名歌手降级参照：无 LRC 时的最低配匹配源（「在放什么歌」的常见
     *     误上传转写形态即歌名本身）。
     * 任一时刻非播放态三源全空 → 过滤器自然全放行（上下文为空 = 无参照）。
     */
    private fun buildPlaybackEchoContext(): SelfEchoSttFilter.PlaybackEchoContext {
        // ① TTS 尾句（保留窗判定用单调时钟，与 isPlayingState collector 同源）
        val ttsTail = if (ttsTailKeepUntilMs > 0L &&
            SystemClock.elapsedRealtime() < ttsTailKeepUntilMs
        ) ttsRecentSentences.toList() else emptyList()
        // ②③ 应用内音乐参照（主线程调用，MediaPlayer 进度查询安全）
        var lyricWindow: List<String> = emptyList()
        var musicMeta: String? = null
        if (musicPlayer.playState.value == MusicPlayerManager.PlayState.PLAYING) {
            val song = musicPlayer.currentSong.value
            if (song != null) {
                val artist = musicPlayer.currentArtist.value
                musicMeta = if (artist.isNullOrBlank()) song else "$song $artist"
                musicPlayer.currentPositionMs()?.let { pos ->
                    lyricWindow = musicPlayer.lyricWindowAt(pos)
                }
            }
        }
        return SelfEchoSttFilter.PlaybackEchoContext(ttsTail, lyricWindow, musicMeta)
    }

    /**
     * 进入 L3 限时会话（§4.5-1 语音指令入口）：enter + 用户提示 + 起会话期 ticker。
     * 会话语义：L1 门控旁路 + 端点守卫旁路 + L2 停用（三处消费
     * [isSelfListenBypassed]——hotfix v2.5.1（RCA-1）：限时会话为短窗显式授权
     * 安全形态，旁路语义保持；常开位走同口裁决但被场景护栏收窄），
     * 手机自声与真人声一起上传识别；20s 超时 / 「停止听手机」/ 断连 三路退出。
     */
    private fun startSelfListenSession(enterReason: String) {
        selfListenSession.enter(enterReason)
        Log.i(TAG, "SELF_LISTEN_SESSION_ENTER{reason=$enterReason}")
        addLog("🎧 正在聆听手机的声音（约20秒，说“停止听手机”结束）")
        // 会话期 ticker：200ms 节拍驱动 onTick 超时判定（代码库无全局 UI 心跳可复用，
        // 会话期才有任务、空窗零开销；主线程 delay 保证埋点/提示不乱序）
        selfListenTickJob?.cancel()
        selfListenTickJob = viewModelScope.launch(Dispatchers.Main) {
            while (true) {
                kotlinx.coroutines.delay(SELF_LISTEN_TICK_MS)
                // onTick 内部已完成 exit(timeout) 收口（幂等），此处只补埋点+提示
                if (selfListenSession.onTick()) {
                    reportSelfListenSessionEnded()
                    break
                }
            }
        }
    }

    /**
     * 会话结束统一收口（埋点 + 用户提示 + 停 ticker）——只读留档、不动会话状态：
     * 超时路径（onTick 已收口）与外部退出路径（[finishSelfListenSession] 先 exit）
     * 汊流到此处，保证 SELF_LISTEN_SESSION 埋点语义完整（enter/exit/duration 三元组）。
     */
    private fun reportSelfListenSessionEnded() {
        selfListenTickJob?.cancel()
        selfListenTickJob = null
        val exitReason = selfListenSession.lastExitReason ?: return  // 从未进入过会话（防御）
        val durationMs = selfListenSession.lastDurationMs
        val enterReason = selfListenSession.currentEnterReason().ifBlank { "unknown" }
        Log.i(TAG, "SELF_LISTEN_SESSION{enter_reason=$enterReason, exit_reason=$exitReason, duration_ms=$durationMs}")
        addLog("🎧 已恢复默认模式（手机自身声音不再识别）")
    }

    /**
     * 外部退出 L3 会话（§4.5 三路：voice_stop 语音指令 / setting_off / disconnect 断连）。
     * 幂等：无活跃会话时为空操作（断连分支可能重复触发）。
     */
    private fun finishSelfListenSession(exitReason: String) {
        if (!selfListenSession.isActive) return
        selfListenSession.exit(exitReason)
        reportSelfListenSessionEnded()
    }

    /**
     * play_music 起播后的异步 best-effort LRC 抓取（§4.3）：
     * 复用 sing_song 取词链路（searchNeteaseSong → fetchLyrics → LyricKit.parse），
     * 4s 预算内完成则挂载到 [MusicPlayerManager.attachLyrics]（归属校验防切歌错配），
     * 失败/超时仅降级 L2 为「歌名 歌手」参照，不阻塞播放不报错。
     */
    private fun fetchAndAttachLyrics(songName: String, artist: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val lines = withTimeoutOrNull(SELF_LRC_FETCH_BUDGET_MS) {
                    val song = lyricApiService.searchNeteaseSong("$songName $artist")
                        ?: return@withTimeoutOrNull null
                    val lrcBody = lyricApiService.fetchLyrics(song.id) ?: return@withTimeoutOrNull null
                    LyricKit.parse(lrcBody).takeIf { it.isNotEmpty() }
                }
                if (lines != null) {
                    musicPlayer.attachLyrics(
                        "$songName|$artist",
                        lines.map { MusicPlayerManager.TimedLine(it.timeMs, it.text) }
                    )
                    Log.i(TAG, "SELF_LRC_ATTACHED{lines=${lines.size}, song=$songName}")
                } else {
                    // 设计 §4.3：降级为仅歌名/歌手匹配（musicMeta 参照仍在），仅留观测
                    Log.i(TAG, "SELF_LRC_MISS{song=$songName}")
                }
            } catch (e: Exception) {
                // best-effort 兜底：任何异常只丢歌词参照，播放与主链路无感
                Log.w(TAG, "fetchAndAttachLyrics failed: ${e.message}")
            }
        }
    }

    private fun parseAndExecuteLocalCommand(text: String) {
        val lower = text.lowercase().trim()
        Log.d(TAG, "Local command parsing: $text")

        // ★★ v2.5.0 §4.5 L3「听手机」语音指令——优先级最高（先于天气/搜索）：
        // 处理顺序 ① 会话中「停止」关键词 → ② 「在放什么歌」元数据直答特例 →
        // ③ 进入会话关键词。直答特例先于进入：APP 自己知道在放什么时永远不开麦
        // （§1.2「首选应答路径是本地元数据直答」）。
        if (selfListenSession.isActive && containsAny(lower,
                "停止听手机", "停止识别手机", "别听手机", "不用听手机", "停止聆听手机")) {
            finishSelfListenSession(SelfListenSession.VOICE_STOP)
            return
        }
        val asksPlayingMeta = containsAny(lower, "什么歌", "哪首歌", "什么音乐", "什么曲子", "歌名", "这首歌叫什么", "这是什么歌")
        if (asksPlayingMeta && containsAny(lower, "手机", "现在", "当前", "正在", "放", "播")) {
            val song = musicPlayer.currentSong.value
            if (song != null) {
                // ② 元数据直答（应用内正在播）：本地已知，直接交由 LLM 播报，不开麦识别
                val artist = musicPlayer.currentArtist.value
                val metaText = if (artist.isNullOrBlank()) "《$song》" else "《$song》，$artist"
                addLog("🎵 本地直答：正在播放 $metaText")
                webSocketManager.sendSystemText(
                    "（系统提示：用户询问当前正在播放的音乐。设备本地已知当前正在播放 $metaText。" +
                        "请直接、简洁地向用户播报这一事实，不要调用任何工具。）"
                )
                return
            }
            if (!isMusicActiveLimited()) {
                // 应用内无曲目 + 外部也无媒体在响 → 同样本地直答（不进会话空听 20s）
                addLog("🎵 本地直答：现在没有在播放音乐")
                webSocketManager.sendSystemText(
                    "（系统提示：用户询问当前正在播放的音乐，但设备当前没有在播放任何音乐。" +
                        "请直接向用户播报：现在没有在播放音乐，不要调用任何工具。）"
                )
                return
            }
            // 应用内无曲目但弱先验有外部音乐 → 本地无元数据可直答，落入③进会话识别
        }
        if (containsAny(lower,
                "听一下手机", "听听手机", "听手机", "识别手机", "手机的声音",
                "手机在说什么", "手机在唱什么", "手机在放什么", "手机在播什么")) {
            if (!isPhoneAudioActive()) {
                // 完全静音时进会话没有意义（无自声可识别），提示后不进入
                addLog("🎧 当前手机没有在发声（先播放音乐或让我说点什么吧）")
                return
            }
            startSelfListenSession(SelfListenSession.ENTER_VOICE_COMMAND)
            return
        }

        // ★ 天气优先级最高：含天气/体感/出行词时直接查天气，避免被搜索拦截
        // （如"今天冷吗""出门要带伞吗"含问句词会被误判为搜索）
        if (containsAny(text, "天气", "气温", "温度", "几度", "多少度",
                "下雨", "下雪", "刮风", "打雷", "雾霾", "PM2", "pm2",
                "冷不冷", "热不热", "冷吗", "热吗", "冻", "晒",
                "穿什么", "穿几件", "带伞", "带雨伞", "出门",
                "晴", "阴天", "多云", "阵雨", "暴雨", "大风")) {
            val city = extractCity(text)
            addLog("🌤️ 本地解析天气查询: ${city.ifBlank { "默认" }}")
            viewModelScope.launch {
                val result = commandExecutor.getWeatherVoice(city)
                addLog("→ $result")
                reportToolResult("${city.ifBlank { "当前" }}天气", result)
            }
            return
        }

        // 0. 联网搜索：识别问句或搜索意图
        if (isSearchQuery(text)) {
            val query = extractSearchQuery(text)
            addLog("🔍 本地解析搜索: $query")

            // 判断用户是否明确要求跳转页面
            val wantBrowser = containsAny(text, "打开网页", "跳转", "浏览器", "链接", "网址", "网站", "页面")

            if (wantBrowser) {
                val result = commandExecutor.search(query)
                addLog("→ $result")
            } else {
                viewModelScope.launch {
                    addLog("🌐 正在联网搜索...")
                    val summary = commandExecutor.searchWeb(query)
                    if (summary.isNotBlank()) {
                        addLog("📖 搜索结果：$summary")
                        reportToolResult(query, summary)
                    } else {
                        addLog("⚠️ 搜索失败，建议您手动搜索")
                        webSocketManager.sendSystemText("抱歉，联网搜索暂时不可用，请稍后再试")
                    }
                }
            }
            return
        }

        // 1. 查新闻（关键词扩展：新闻词 + 时事问法）
        if (containsAny(text, "新闻", "头条", "热点", "资讯", "早报", "晚报", "日报",
                "最近发生", "有什么事", "新鲜事", "时事", "时政", "要闻")) {
            val query = text
                .replace(Regex("""(今天|有什么|最新|最近|看|听|帮我|给我|查一下|发生了)?"""), "")
                .replace(Regex("""(新闻|头条|热点|资讯|早报|晚报|日报|事|时事|时政|要闻)"""), "")
                .trim()
            addLog("📰 本地解析新闻: ${query.ifBlank { "热点" }}")
            viewModelScope.launch {
                val result = commandExecutor.getNews(query)
                addLog("→ $result")
                reportToolResult("${query.ifBlank { "热点" }}新闻", result)
            }
            return
        }

        // 2. 查股票（关键词扩展：行情词 + 知名标的 + 代码特征）
        if (containsAny(text, "股票", "股价", "行情", "基金", "A股", "港股", "美股",
                "涨停", "跌停", "涨了", "跌了", "多少钱", "走势", "市值",
                "市盈率", "K线", "盘面", "大盘", "创业板", "科创板") ||
            Regex("""(茅台|腾讯|阿里|比亚迪|宁德时代|中石油|工商银行|平安|京东|美团|小米|百度|网易)[^\s]{0,6}(多少钱|股价|行情|涨|跌)?""").containsMatchIn(text) ||
            Regex("""\b(60[0-9]{4}|00[0-9]{4}|30[0-9]{4}|688[0-9]{3})\b""").containsMatchIn(text)) {
            val query = text
                .replace(Regex("""(帮我|给我|查一下|看一下|查询|现在|今天)?"""), "")
                .replace(Regex("""(股票|股价|行情|基金|A股|港股|美股|的|了|多少钱|走势|市值)"""), "")
                .trim()
            if (query.isNotEmpty()) {
                addLog("📈 本地解析股票: $query")
                viewModelScope.launch {
                    val result = commandExecutor.getStock(query)
                    addLog("→ $result")
                    reportToolResult("$query 股票行情", result)
                }
                return
            }
        }

        // 3. 视频意图（关键词扩展：平台词 + 视频意图词）
        if (containsAny(text, "搜视频", "找视频", "B站", "b站", "bilibili", "看视频",
                "抖音", "快手", "推荐视频", "有意思的视频", "短视频", "视频")) {
            val query = text
                .replace(Regex("""(帮我|给我|搜一下|搜索|找一下|找|推荐|有意思的)?"""), "")
                .replace(Regex("""(视频|B站|b站|bilibili|抖音|快手|短视频|的)"""), "")
                .trim()
            if (query.isNotEmpty()) {
                // 意图区分：明确要"播放/观看" → 直接打开播放界面；
                // 只是"搜/找" → 播报带序号的列表（用户可再说"播放第N个"）
                val wantPlay = containsAny(text, "播放", "观看", "放个", "放一", "来个", "来一", "看一下", "看个")
                if (wantPlay) {
                    addLog("🎬 本地解析播放视频: $query")
                    viewModelScope.launch {
                        val result = commandExecutor.playVideo(null, "", query, "")
                        addLog("→ $result")
                        reportToolResult("$query 视频", result)
                    }
                } else {
                    addLog("🎬 本地解析视频搜索: $query")
                    viewModelScope.launch {
                        val result = commandExecutor.searchVideo(query)
                        addLog("→ $result")
                        reportToolResult("$query 视频", result)
                    }
                }
                return
            }
        }

        // 3b. 播放搜索结果序号（"播放第2个"/"看第二个"）——引用最近一次视频搜索
        val playIndexMatch = Regex("""(?:播放|看|观看|打开)第?([一二两三四五\d]+)个""").find(text)
        if (playIndexMatch != null) {
            val idxStr = playIndexMatch.groupValues[1]
            val idx = when (idxStr) {
                "一" -> 1; "两" -> 2; "二" -> 2; "三" -> 3; "四" -> 4; "五" -> 5
                else -> idxStr.toIntOrNull()
            }
            if (idx != null && idx in 1..5) {
                addLog("🎬 本地解析播放第 $idx 个视频")
                viewModelScope.launch {
                    val result = commandExecutor.playVideo(idx, "", "", "")
                    addLog("→ $result")
                    reportToolResult("播放视频", result)
                }
                return
            }
        }

        // 4. 翻译（关键词扩展：翻译动词 + "怎么说/怎么拼"等口语问法）
        if (containsAny(text, "翻译", "译成", "翻译成", "怎么说", "怎么拼", "用英语说", "用英文说",
                "用日语说", "用韩语说", "英文翻译", "英语翻译")) {
            val targetLang = when {
                text.contains("英语") || text.contains("英文") || text.contains("en") -> "en"
                text.contains("日语") || text.contains("日文") || text.contains("jp") -> "ja"
                text.contains("韩语") || text.contains("韩文") || text.contains("ko") -> "ko"
                text.contains("法语") || text.contains("法文") || text.contains("fr") -> "fr"
                text.contains("德语") || text.contains("德文") || text.contains("de") -> "de"
                text.contains("中文") || text.contains("汉语") -> "zh"
                else -> "en"
            }
            val content = text
                .replace(Regex("""(帮我|给我|请)?"""), "")
                .replace(Regex("""(翻译|译成|翻译成|怎么说|怎么拼|用|说)"""), "")
                .replace(Regex("""(英语|英文|日语|日文|韩语|韩文|法语|法文|德语|德文|中文|汉语|en|jp|ko|fr|de)"""), "")
                .replace(Regex("""(成|为)"""), "")
                .trim()
            if (content.isNotEmpty()) {
                addLog("🌐 本地解析翻译: $content -> $targetLang")
                viewModelScope.launch {
                    val result = commandExecutor.translate(content, targetLang)
                    addLog("→ $result")
                    reportToolResult("$content 翻译", result)
                }
                return
            }
        }

        // 5. 设置闹钟
        if (containsAny(text, "闹钟", "设个", "设一", "叫醒", "起床", "提醒我")) {
            parseAlarmFromText(text)?.let { (hour, minute, label) ->
                addLog("🔔 本地解析闹钟: ${hour}点${minute}分")
                val result = commandExecutor.setAlarm(hour, minute, label)
                addLog("→ $result")
            }
        }

        // 6. 设置定时器
        if (containsAny(text, "倒计时", "定时", "几秒", "秒", "分钟后", "计时器")) {
            parseTimerFromText(text)?.let { (seconds, label) ->
                addLog("⏱️ 本地解析定时器: ${seconds}秒")
                val result = commandExecutor.setTimer(seconds, label)
                addLog("→ $result")
            }
        }

        // 7. 查天气（已上移到最前，此处保留编号占位）

        // 8. 拨号
        if (containsAny(text, "打给", "拨打", "打电话", "call")) {
            val number = extractPhoneNumber(text)
            if (number.isNotEmpty()) {
                addLog("📞 本地解析拨号: $number")
                val result = commandExecutor.makeCall(number)
                addLog("→ $result")
            }
        }

        // 9. 发短信
        if (containsAny(text, "发短信", "发消息", "告诉")) {
            val match = Regex("""(?:给|跟|发)?([\d]{7,11})""").find(text)
            if (match != null) {
                val phone = match.groupValues[1]
                addLog("📱 本地解析短信: $phone")
                val result = commandExecutor.sendSms(phone, "")
                addLog("→ $result")
            }
        }

        // 10. 搜索音乐信息（搜歌、查歌、找歌）
        // 注意：播放音乐统一由服务器 MCP play_music 工具调用处理，本地不再执行播放，
        // 避免本地与 MCP 同时触发导致"显示未找到但实际在播放"的矛盾，以及重复播放。
        val musicQuery = extractMusicQuery(text)
        if (musicQuery.isNotEmpty() && containsAny(text, "歌", "音乐") &&
            containsAny(text, "搜", "搜索", "查一下", "查查", "找一下", "有什么")) {
            addLog("🎵 本地解析搜索音乐: $musicQuery")
            viewModelScope.launch {
                val result = commandExecutor.searchMusic(musicQuery)
                addLog("→ $result")
                reportToolResult("$musicQuery 音乐搜索", result)
            }
        }
    }

    /**
     * 判断是否为需要联网搜索的问题。
     * 触发条件：问句（什么/怎么/为什么/多少...）或 搜索意图（搜/查/找...）
     * 或知识获取意图（想知道/了解一下/科普/是什么意思）
     */
    private fun isSearchQuery(text: String): Boolean {
        val questionWords = listOf(
            "什么", "怎么", "如何", "为什么", "谁", "哪", "多少", "几", "吗", "呢",
            "是不是", "啥", "为何", "啥意思", "什么意思", "是什么意思", "区别"
        )
        val searchWords = listOf(
            "搜", "搜索", "查一下", "查查", "找一下", "百度", "谷歌", "查查看",
            "想知道", "了解一下", "了解下", "科普", "百科", "解释一下", "介绍一下"
        )

        val hasQuestion = questionWords.any { text.contains(it) }
        val hasSearchIntent = searchWords.any { text.contains(it) }

        // 问句且长度>5，或明确搜索意图
        return (hasQuestion && text.length > 5) || hasSearchIntent
    }

    /**
     * 从文本中提取搜索关键词（去掉问句词）
     */
    private fun extractSearchQuery(text: String): String {
        return text
            .replace(Regex("""(请问|帮我|给我|我想|我要|麻烦|请你)?"""), "")
            .replace(Regex("""(搜一下|搜索|查一下|查查|找一下|百度|谷歌)"""), "")
            .replace(Regex("""(是什么|怎么样|如何|为什么|多少|是谁|在哪)"""), "")
            .replace(Regex("""(吗|呢|啊|吧|呀)"""), "")
            .trim()
            .ifBlank { text }
    }

    private fun containsAny(text: String, vararg keywords: String): Boolean {
        return keywords.any { text.contains(it, ignoreCase = true) }
    }

    /**
     * 从文本中解析闹钟时间。
     * 支持格式：
     *   "7点的闹钟" → 7:00
     *   "设个7点半的闹钟" → 7:30
     *   "明早6点叫我" → 6:00
     *   "半小时后提醒我" → 自动计算
     *   "18:30的闹钟" → 18:30
     */
    private fun parseAlarmFromText(text: String): Triple<Int, Int, String>? {
        // 匹配 "X点Y分" / "X点半" / "X点"
        val timeRegex = Regex("""(\d{1,2})\s*(?:点|时|:|：)\s*(半|(\d{1,2})\s*(?:分|分钟))?""")
        val match = timeRegex.find(text) ?: return null
        
        val hour = match.groupValues[1].toIntOrNull() ?: return null
        val minuteStr = match.groupValues[3]
        val minute = when {
            match.groupValues[2] == "半" -> 30
            minuteStr.isNotEmpty() -> minuteStr.toIntOrNull() ?: 0
            else -> 0
        }
        
        if (hour !in 0..23 || minute !in 0..59) return null
        
        // 提取标签（闹钟用途）
        val label = when {
            text.contains("起床") -> "起床闹钟"
            text.contains("叫醒") -> "叫醒闹钟"
            text.contains("提醒") -> "提醒闹钟"
            else -> ""
        }
        
        return Triple(hour, minute, label)
    }

    /**
     * 从文本中解析定时器秒数。
     * 支持："5分钟" → 300, "30秒" → 30, "1小时" → 3600
     */
    private fun parseTimerFromText(text: String): Pair<Int, String>? {
        // 匹配 "N分钟" / "N秒" / "N小时"
        val minMatch = Regex("""(\d+)\s*(?:分钟|分|min)""").find(text)
        if (minMatch != null) {
            val mins = minMatch.groupValues[1].toIntOrNull() ?: return null
            return Pair(mins * 60, "定时器")
        }
        val secMatch = Regex("""(\d+)\s*(?:秒|秒钟|sec)""").find(text)
        if (secMatch != null) {
            val secs = secMatch.groupValues[1].toIntOrNull() ?: return null
            return Pair(secs, "定时器")
        }
        val hourMatch = Regex("""(\d+)\s*(?:小时|钟头|h)""").find(text)
        if (hourMatch != null) {
            val hours = hourMatch.groupValues[1].toIntOrNull() ?: return null
            return Pair(hours * 3600, "定时器")
        }
        return null
    }

    /**
     * 从文本中提取城市名
     */
    private fun extractCity(text: String): String {
        // 常见城市名列表（简化版）
        val cities = listOf(
            "北京", "上海", "广州", "深圳", "杭州", "成都", "武汉", "南京",
            "西安", "重庆", "天津", "苏州", "郑州", "长沙", "青岛", "大连",
            "厦门", "福州", "宁波", "合肥", "无锡", "昆明", "哈尔滨", "沈阳",
            "石家庄", "济南", "长春", "太原", "贵阳", "南宁", "兰州", "南昌",
            "珠海", "东莞", "佛山", "中山", "惠州", "温州", "嘉兴", "绍兴",
            "洛阳", "桂林", "柳州", "扬州", "徐州", "烟台", "潍坊", "唐山"
        )
        return cities.firstOrNull { text.contains(it) } ?: ""
    }

    /**
     * 从文本中提取电话号码
     */
    private fun extractPhoneNumber(text: String): String {
        // 匹配手机号（1开头11位）或座机
        val mobileMatch = Regex("""1[3-9]\d{9}""").find(text)
        if (mobileMatch != null) return mobileMatch.value
        // 匹配带区号座机
        val landlineMatch = Regex("""0\d{2,3}-?\d{7,8}""").find(text)
        if (landlineMatch != null) return landlineMatch.value
        // 匹配文本中的数字序列
        val digitMatch = Regex("""(\d{7,11})""").find(text)
        return digitMatch?.value ?: ""
    }

    /**
     * 从文本中提取音乐查询关键词
     */
    private fun extractMusicQuery(text: String): String {
        // 去掉 "播放"、"放"、"听" 等动词
        val cleaned = text
            .replace(Regex("""(请|帮我|给我)?(播放|放|听|来|要|我想|我要)?"""), "")
            .replace(Regex("""(一首歌|首歌|音乐|歌曲|的歌)"""), "")
            .replace(Regex("""(吧|一下|下|来)"""), "")
            .trim()
        return cleaned
    }

    override fun onCleared() {
        super.onCleared()
        (getApplication<Application>() as? XiaozhiApp)?.lastViewModel = null
        isRunning = false
        wakeWordDetector?.stop()
        audioRecorder.destroy()
        audioPlayer.destroy()
        opusCodec.release()
        webSocketManager.destroy()
        activationService.destroy()
        musicPlayer.release()
        updateManager.destroy()
    }
}