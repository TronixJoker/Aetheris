package com.xiaozhi.android.audio

/**
 * L3 显式自声识别会话（「手机自声识别控制」v2.5.0 设计 §4.5，纯 Kotlin 可单测）。
 *
 * 语义：进入会话后 L1 播放门控旁路 + 端点守卫旁路（恢复 v2.3.13 原生端点）+ L2 停用
 * → 手机自声与真人声一起上传识别，交给 LLM 应答（「现在放的是……」）。会话外一律
 * 默认态（手机自声永不作为用户输入被识别）。
 *
 * 生命周期（设计 §4.5 状态机 + 边界）：
 *  - 进入：语音指令（parseAndExecuteLocalCommand 关键词组）→ 限时会话 20s；
 *          设置页开关切换 → 常开模式（见 [composeSelfListenActive]，与语音指令
 *          会话共享同一 selfListenActive 状态位：`会话激活 || 设置常开`）；
 *  - 退出：超时自动（onTick 判定，默认 20s）/ 语音「停止听手机」（voice_stop）/
 *          设置开关关闭（setting_off，仅影响常开位，不触碰本会话状态）/
 *          断连强制（disconnect，防状态悬挂）；
 *  - 恢复：任何退出路径都会清干净内部状态（isActive=false、时长/原因留档），
 *          会话可反复进入，无残留（状态恢复语义）。
 *
 * 时钟注入：构造传入 [clock]（默认墙钟），单测用可控假钟逐毫秒推进；
 * 生产接线用 SystemClock::elapsedRealtime（单调，不受系统时间回拨影响）。
 * [onTick] 亦接受显式 nowMs 入参（设计签名口径），缺省回退 [clock]。
 *
 * 埋点契约（设计 §4.5 边界）：进入/退出各一条——
 *  SELF_LISTEN_SESSION{enter_reason=voice_command|setting_toggle}
 *  SELF_LISTEN_SESSION{exit_reason=timeout|voice_stop|setting_off|disconnect, duration_ms=…}
 * 由 MainViewModel 组装输出；本类只负责状态正确性。
 */
class SelfListenSession(
    /** 会话时长上限（毫秒），到期由 [onTick] 判定并自动收口 */
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    /** 单调时钟（毫秒），生产=SystemClock.elapsedRealtime，单测=假钟 */
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /** 会话是否激活（限时语音会话位；设置常开位由 [composeSelfListenActive] 组合） */
    val isActive: Boolean
        get() = active

    /** 最近一次退出原因（埋点/诊断用；从未进入或进行中为 null） */
    val lastExitReason: String?
        get() = lastExitReasonField

    /** 最近一次会话时长毫秒（从未进入或进行中为 -1） */
    val lastDurationMs: Long
        get() = lastDurationMsField

    private var active = false
    private var enteredAtMs = 0L
    private var enterReasonField = ""
    private var lastExitReasonField: String? = null
    private var lastDurationMsField = -1L

    /**
     * 进入（或续期）会话。
     *
     * @param reason 进入原因（埋点口径：voice_command | setting_toggle）
     * @return true = 本次调用新开了会话；false = 会话已在进行中（本次仅续期重置计时，
     *         语义=用户重复喊「听一下手机」→ 顺延 20s，不打断进行中的识别）
     */
    fun enter(reason: String): Boolean {
        if (active) {
            // 续期：重置计时起点，保持会话连续（重复语音指令不打断已开的会话）
            enteredAtMs = clock()
            return false
        }
        active = true
        enteredAtMs = clock()
        enterReasonField = reason
        lastExitReasonField = null
        lastDurationMsField = -1L
        return true
    }

    /**
     * 主动退出（语音停止 / 断连强制 / 设置切换等外部事件；幂等：未激活返回
     * false 且无副作用）。
     *
     * @param reason 退出原因（TIMEOUT / VOICE_STOP / SETTING_OFF / DISCONNECT，
     *        埋点口径见伴生常量）
     * @param nowMs 收口时刻（缺省取 [clock]）——收尾修复：onTick(显式 nowMs) 判定
     *        超时收口时必须把同一时刻传入，否则 duration 用 clock() 现算，假钟/
     *        时钟回拨场景下 duration 口径漂移（单测黄金用例：expected 20500 got 0）
     * @return true = 本次调用真实收口了一个进行中的会话（时长/原因已留档）
     */
    fun exit(reason: String, nowMs: Long = clock()): Boolean {
        if (!active) return false
        lastDurationMsField = nowMs - enteredAtMs
        lastExitReasonField = reason
        active = false
        return true
    }

    /**
     * 心跳超时判定（设计 §4.5：由 200ms 心跳驱动；MainViewModel 会话期起本地 200ms ticker）。
     *
     * @param nowMs 当前单调时钟毫秒（缺省取 [clock]）
     * @return true = 本次心跳恰好判定到期并已自动收口（exit_reason=timeout），
     *         调用方据此走恢复默认态的提示/埋点；false = 未激活或未到期
     */
    fun onTick(nowMs: Long = clock()): Boolean {
        if (!active) return false
        if (nowMs - enteredAtMs >= timeoutMs) {
            // 超时收口时刻 = 本次心跳的显式 nowMs（与判定同一时钟读数，见 exit 注释）
            exit(TIMEOUT, nowMs)
            return true
        }
        return false
    }

    /** 本次会话的进入原因（进行中返回当前值；从未进入返回空串）——埋点组装用 */
    fun currentEnterReason(): String = enterReasonField

    companion object {
        /** 设计附录默认值：L3 语音指令会话时长 */
        const val DEFAULT_TIMEOUT_MS = 20_000L

        // ===== 退出原因常量（埋点 wire 口径，设计 §4.5） =====
        const val TIMEOUT = "timeout"
        const val VOICE_STOP = "voice_stop"
        const val SETTING_OFF = "setting_off"
        const val DISCONNECT = "disconnect"

        // ===== 进入原因常量 =====
        const val ENTER_VOICE_COMMAND = "voice_command"
        const val ENTER_SETTING_TOGGLE = "setting_toggle"

        /**
         * §4.5 组合口径：selfListenActive = 限时会话激活 || 设置常开。
         * 单独抽出便于单测固定该语义（设置开关与语音会话共享同一状态位）。
         */
        fun composeSelfListenActive(sessionActive: Boolean, settingEnabled: Boolean): Boolean =
            sessionActive || settingEnabled

        /**
         * hotfix v2.5.1（RCA-1 场景护栏，SRE v4 §RCA-1/§7.1-a）：「应旁路」口径收窄。
         * 旧口径（[composeSelfListenActive]）把常开位放大为「等效永久会话」——L1 播放
         * 门控/伪端点守卫/L2 三防线整体旁路，TTS 尾音/清唱回声全量上传，是自问自答
         * 循环的直接制造机（判定成立·设计缺陷）。
         *
         * 新裁决：限时会话（20s 短窗显式授权，§2.3 定性的安全形态）保持旧语义；
         * 常开位仅在「音乐发声期（无 TTS 出声）」旁路——常开诉求是「问在放什么歌」，
         * 音乐上传有用户价值；TTS/清唱播放期（含与音乐叠加）回声=TTS 自身输出、
         * 无识别价值，一律保留 L1 门控与伪端点守卫。
         * 无播放期不旁路：行为与旧版等价（门控/守卫本就以 phoneAudioActive 为前置，
         * L2 参照窗也只在播放期有料——不旁路仅更安全）。
         */
        fun composeSelfListenBypass(
            sessionActive: Boolean,
            settingEnabled: Boolean,
            ttsPlaybackActive: Boolean,
            musicPlaybackActive: Boolean,
        ): Boolean =
            sessionActive || (settingEnabled && musicPlaybackActive && !ttsPlaybackActive)
    }
}
