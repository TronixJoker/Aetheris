package com.xiaozhi.android.audio

/**
 * 聆听状态上传门槛策略（纯 Kotlin，可单测）。
 *
 * 背景（v2.3.9 用户反馈）：「一点动静（环境噪音）就被当作语音开始识别内容」。
 * 旧实现 LISTENING 状态把麦克风音频**全量**上传服务端，存在两个问题：
 *  1) 环境噪音直达服务端被当作"用户语音"转写——这是「噪音被识别」的常态面根因；
 *  2) 打断（barge-in）瞬间 / TTS 播完瞬间，扬声器回声尾音会被上传并转写，
 *     形成「噪音 → 识别 → AI 应答 → 回声/噪音再次误打断」的循环放大器。
 *
 * 基础设计（收紧识别触发条件，同时不丢失真实语音的起始信息）：
 *  - 平时关门：低于开门门槛的帧不上传；
 *  - 开门条件：累计 [openFrames] 帧（100ms）RMS ≥ 门槛，帧间允许 ≤
 *    [streakGapTolerateFrames] 帧短暂回落（gap 容忍，评审 🔴 修复）——
 *    轻声/远场语音的起振波动（响-轻-响-轻）不再因凑不满"严格连续"而整句漏传；
 *    短促噪声（关门、碰撞）的单次瞬态 + 混响尾仍凑不满 100ms 有效能量，不上传；
 *  - 开门即回放 [preRollMs] 预滚缓冲：语音真正开始的数百毫秒不丢，
 *    不影响服务端识别准确率（开门判定本身有 100ms 延迟，预滚补齐）；
 *  - 开门后 hangover [hangoverMs]：句间自然停顿（换气/思考）不关门；
 *  - holdoff：每次进入聆听后 [holdoffMs] 内延迟开门——覆盖 TTS 尾音/打断瞬间
 *    的回声衰减窗。期间持续超阈的真人插话会在 holdoff 结束时带预滚一起放行，
 *    不会丢失（已衰减的回声则被挡下）；
 *  - keepalive：关门期间每 [keepaliveIntervalMs] 放行 1 帧真实音频，
 *    维持服务端「连接有上行」的判定（避免触发 v2.3.8 刚治理过的 1005 空闲断链）；
 *    孤立单帧也不会被服务端 VAD 当作语音内容。
 *
 * v2.3.13 自适应三件套（[adaptive] = true，架构师方案 §2.1，修复「识别不准/识别不到」）：
 * 固定门槛 400 是跷跷板——安静房底噪 RMS≈100~150 时轻声语音（RMS≈300~400）被整句
 * 挡在门外（服务端只收到 keepalive 单帧 →「识别不到」），直接下调门槛则噪音回流。
 * 三件套在**不动抗噪上限**的前提下按环境自动降门槛：
 *  1. 底噪基线跟踪：关门期（未开门且未在 holdoff）对帧 RMS 做 EMA
 *     `noiseFloor = noiseFloor×0.9 + rms×0.1`（[noiseFloorEmaAlpha]=0.1）；
 *     冷启动（nf 未初始化）用前 [noiseFloorWarmupFrames] 帧的**中位数**初始化
 *     （中位数抗关门/碰撞瞬态污染）；开门期不更新（语音会抬高基线）；
 *     达到/超过当前门槛的帧不参与 EMA（防语音抬底噪——基线的语义是"稳态噪音"）。
 *  2. 动态开门门槛：`threshold = clamp(nf × [noiseFloorMultiplier], [adaptiveThresholdMinRms], [adaptiveThresholdMaxRms])`：
 *     - 安静房 nf=130 → 门槛 250（轻声全过，本次修复的主要受益场景）；
 *     - 普通房 nf=230 → 门槛 400（= 现状，抗噪效果不变）；
 *     - 嘈杂房 nf≥223 → 400 封顶（不高于现状，杜绝门槛随噪音失控上浮）；
 *     - warmup 未完成时用上限门槛（= 旧行为，安全起步）。
 *  3. VAD 佐证观察放行（降级路径，双条件防无脑降级）：silero VAD 帧级人声持续
 *     ≥ [vadCorroborateSpeechMs] 且门仍未开（能量门槛把真人语音挡住了的实证）→
 *     本会话剩余时间进入观察放行——VAD 在说话（[process] 的 vadActive=true）的帧
 *     直接带预滚放行，不再要求 RMS 过门槛。holdoff 窗结束前不武装（回声尾音期
 *     VAD 可能被扬声器声音误触发），且佐证累计同样只从出 holdoff 起算
 *     （评审 🟡-1：holdoff 内 vadActive 直接清零累计——回声持续跨过 holdoff
 *     时不得用窗内时长凑满 1s 武装，否则回声帧会被当人声放行）。每次
 *     [onListeningStart] 撤销武装，需重新观察。
 *
 * 构造签名兼容：默认参数 = v2.3.12 固定门槛行为（adaptive=false，既有单测不破坏）；
 * 生产接线用 [adaptive] 工厂方法启用三件套。
 *
 * hotfix v2.5.1（自声回声输出中断，SRE v4 报告 RCA-3 / §7.3 四项 L1 加固）：
 *  1. 回声底上升沿初始化改「前 N 帧中位数」+ 突强帧快速回填（器乐跃迁帧
 *     vadActive=false 达阈时以 α=0.5 回填并退出开门累计）——堵「音乐突强
 *     100ms 就放行」的 EMA 滞后缺口（§3.1）；
 *  2. 播放期抬升系数 1.5 → 2.0/2.5 分档（回声底 ≥1500 用高段，§7.3-1）+
 *     播放期开门 streak 翻倍（5→10 帧，§7.3-2）；
 *  3. 播放期 holdoff 冻结 streak 计数——持续回声不再能"holdoff 一到立即带
 *     全回声预滚开门"（§3.3）；非播放期 holdoff 语义不变（首包提速保留）；
 *  4. 新增 [wasGateOpenWithinMs] 时间窗基准：伪端点守卫从「everOpened 会话级
 *     一次性失效」升级为「距最后开门态 >2s 且播放中即吞」（§3.2/§7.3-4）。
 * 黄金对照不变量：非播放期（playbackActive=false）全路径与 v2.3.13 逐字节等价。
 *
 * v2.5.0 播放感知扩展（「手机自声识别控制」设计 §4.1，L1 主防线）：
 * 手机自身发声（TTS 播报 / 应用内音乐 / 可探测外部音乐）期间，麦克风必然收到
 * 回声（扬声器→空气→麦克物理通路，硬件 AEC 失效机型更甚），旧版会把回声当
 * "用户语音"开门上传 → 服务端转写出伪输入 → AI 对着自家播报/歌词自问自答。
 * 播放期（[process] 的 playbackActive=true 且 selfListenActive=false）四条行为：
 *  1. 回声底估计 [playbackFloorRms]：EMA(α=0.2)，仅关门期且出 holdoff 且**低于
 *     抬升门槛**的帧更新（与底噪 nf 同语义：达阈帧=候选真人/瞬态，不污染基线），
 *     播放上升沿以首帧 RMS 初始化（跟得上音乐包络）；
 *  2. 开门门槛抬升：`max(常规门槛, 回声底 × 1.5)`——近场真人 vs 回声物理增益差
 *     3~10× 的保守下沿，偏召回真人；开门后上传/hangover/预滚逻辑全部不变；
 *  3. VAD 佐证路径禁用：播放期不累计佐证、armed 不触发观察放行（音乐人声
 *     必然污染 silero VAD）；
 *  4. 底噪 nf 不更新（回声不是环境底噪，防止播放期把自适应门槛抬坏）。
 * 兼容红线（设计 §7 黄金门禁）：playbackActive=false（默认）时行为**逐字节等价
 * v2.3.13**——全部新增状态变更收敛在 playbackGated 分支内，既有 263+ 单测零破坏。
 *
 * 时间语义：所有时间参数使用调用方注入的单调时钟毫秒（App 侧用 SystemClock.elapsedRealtime），
 * 本类不读系统时钟，保证可确定性单测。
 */
class ListenGatePolicy(
    /** 固定开门能量门槛（PCM16 RMS）：450→400（评审 🔴 修复，380–400 建议区间取 400）。
     *  adaptive=false 时即实际门槛；adaptive=true 时仅作为动态门槛的上限缺省 */
    private val openThresholdRms: Float = 400f,
    /** 累计超阈帧数达到该值才开门（5 帧 × 20ms = 100ms 持续能量） */
    private val openFrames: Int = 5,
    /** streak 的 gap 容忍帧数（评审 🔴 修复）：累计超阈帧之间允许 ≤N 帧低于
     *  门槛不清零（1–2 帧覆盖语音起振波动；回落帧本身不计入 streak） */
    private val streakGapTolerateFrames: Int = 2,
    /** 开门后的挂起保持时间：最后一次超阈帧之后仍保持开门的毫秒数 */
    private val hangoverMs: Long = 800L,
    /** 预滚缓冲时长：开门时回放开门前这么多毫秒的音频 */
    private val preRollMs: Long = 600L,
    /** 进入聆听后的延迟开门窗口（TTS 尾音/打断回声衰减期，回声风险场景使用） */
    private val holdoffMs: Long = 600L,
    /** 快速放行窗（echoRisk=false 的冷启动/唤醒场景）：无近期 TTS 出声时
     *  回声风险低，holdoff 不必等满 600ms 回声衰减窗——首包提速 400ms，
     *  语音起始仍由 600ms 预滚兜底不丢失（v2.3.9.1 首包提速） */
    private val quickStartHoldoffMs: Long = 200L,
    /** 关门期间的 keepalive 帧间隔 */
    private val keepaliveIntervalMs: Long = 5000L,
    /** 单帧时长（AudioRecorder 固定 20ms/帧） */
    private val frameMs: Long = 20L,

    // ==================== v2.3.13 自适应三件套（默认关闭 = v2.3.12 行为） ====================
    /** 是否启用底噪自适应门槛 + VAD 佐证观察放行（false = v2.3.12 固定门槛行为） */
    private val adaptive: Boolean = false,
    /** 底噪 EMA 平滑系数（方案 §2.1：nf = nf×0.9 + rms×0.1） */
    private val noiseFloorEmaAlpha: Float = 0.1f,
    /** 动态门槛 = 底噪 × 该倍数（方案指定 1.8） */
    private val noiseFloorMultiplier: Float = 1.8f,
    /** 动态门槛下限（方案指定 250）：安静房轻声全过的主要受益水位 */
    private val adaptiveThresholdMinRms: Float = 250f,
    /** 动态门槛上限（方案指定 400 封顶 = v2.3.12 固定门槛，抗噪不回退） */
    private val adaptiveThresholdMaxRms: Float = openThresholdRms,
    /** 冷启动底噪初始化采样帧数（方案指定 25 帧 = 500ms，取中位数） */
    private val noiseFloorWarmupFrames: Int = 25,
    /** VAD 佐证观察放行的武装条件：帧级人声持续时长（方案指定 ≥1s） */
    private val vadCorroborateSpeechMs: Long = 1000L,

    // ==================== v2.5.0 播放感知扩展（手机自声识别控制 §4.1，L1 主防线） ====================

    /**
     * 播放期开门门槛抬升系数：`抬升门槛 = max(常规门槛, 回声底 × 本系数)`。
     * 依据（设计 §4.1-2）：近场真人 vs 扬声器回声物理增益差 3~10×，取保守下沿
     * 偏召回真人（漏识别真人的代价 > 音乐瞬态漏进一帧的代价，后者由 L2 兜底）。
     *
     * hotfix v2.5.1（RCA-3-2，SRE v4 §7.3-1）：1.5 → 2.0。实测锚点：流行乐副歌
     * 跃迁 3~10× 时 1.5× 的滞后窗内门槛持续低于真实回声（α=0.2 收敛 63% 需
     * 100ms），「音乐突强 100ms 就放行」；2.0× 下副歌回声（≈2×稳态底）落回
     * 门外，3× 物理增益下沿的真人不受伤。
     */
    private val playbackLiftFactor: Float = 2.0f,

    /** hotfix v2.5.1（RCA-3-2，SRE v4 §7.3-1「按回声底分段：底噪越高抬得越多」）：
     *  回声底 ≥ [playbackLiftTierBoundaryRms] 时改用高段系数——大回声环境的
     *  AEC 残余/大音量外放场景绝对余量需求更高（1.3~1.5× 阶跃常见的现场） */
    private val playbackLiftFactorHigh: Float = 2.5f,

    /** hotfix v2.5.1：高段抬升系数的分档边界（回声底 RMS） */
    private val playbackLiftTierBoundaryRms: Float = 1500f,

    /**
     * 播放期突强帧回填系数（hotfix v2.5.1，RCA-3-1，SRE v4 §3.1/§7.3）：
     * 旧实现 EMA 仅「低于抬升门槛」帧更新——突强帧不回填基线，回声底永远滞后
     * 于音乐包络峰值。现播放期关门期「达抬升门槛且 VAD 未检出人声」的帧
     * （=器乐突强/瞬态，非真人声）以快速 α 回填回声底：门槛在 1~2 帧（20~40ms）
     * 内追平包络跃迁并自锁（突强帧随后落回门外），堵「突强 100ms 放行」缺口。
     * 真人声帧（vadActive=true）不回填——防真人叠加把回声底抬高、门槛升到
     * 真人能量之上（硬约束③「播乐中真人指令仍可识别」，对照原「低于门槛」
     * 门控的收尾修复语义）。
     */
    private val playbackBurstBackfillAlpha: Float = 0.5f,

    /**
     * 播放期开门 streak 翻倍系数（hotfix v2.5.1，RCA-3-2，SRE v4 §7.3-2）：
     * 播放期开门所需连续超阈帧数 = [openFrames] × 本系数（5→10 帧 = 200ms），
     * 与抬升门槛 2.0× 叠加，音乐突强/人声副歌回声更难凑满开门窗。
     * 非播放期不变（v2.3.13 行为零回退，黄金对照门禁）。
     */
    private val playbackOpenFramesFactor: Int = 2,

    /**
     * 播放期回声底上升沿初始化采样帧数（hotfix v2.5.1，RCA-3-1，SRE v4 §7.3
     * 「上升沿初始化改用前 N 帧峰值中位数」）：首帧 RMS 若落在弱拍/乐句间隙，
     * 回声底被钉在极低值、抬升门槛形同虚设。改为采集前 N 帧（200ms）取中位数
     * 初始化（与底噪 warmup 同构，中位数抗瞬态污染）；采集期内 streak 冻结
     * （门槛尚未抬升，防止音乐人声在 unprotected 窗内凑满开门）。
     */
    private val playbackFloorInitFrames: Int = 10,

    /** 回声底 EMA 平滑系数（设计 §4.1-1）：时间常数 ≈100ms（50 帧收敛 90%+），
     *  可跟上音乐包络变化（前奏→副歌的能量跃迁） */
    private val playbackFloorEmaAlpha: Float = 0.2f,
) {

    /** 是否处于开门（上传放行）状态 */
    var isOpen: Boolean = false
        private set

    /** 本次聆听是否曾开过门（评审 🔴 配套观测标记）：onLocalSpeechEnd 时若为
     *  false，说明本地 VAD 判定"说完了"但整句语音从未过门槛上传——即
     *  轻声/远场漏判路径，调用方应输出诊断快照形成真机观测闭环 */
    var everOpened: Boolean = false
        private set

    /**
     * 最后一次处于「开门态」的时刻（单调时钟毫秒，hotfix v2.5.1 / RCA-3-4）：
     * 开门瞬间置位、开门态每帧刷新、[onListeningStart] 复位为 0。
     * 供 MainViewModel 播放期伪端点守卫做**时间窗语义**判定（SRE v4 §7.3-4）：
     * 旧实现 `!everOpened` 是会话级一次性失效——真人开过一次门后守卫对整个
     * 会话失明，音乐继续污染 VAD 的伪端点不再被吞（报告 §3.2 翻车场景）。
     * 新语义：收尾时刻距最后开门态时刻 ≤2s 视为「收尾有真人上下文」正常放行，
     * 否则播放中即吞（真句收尾距最后一次开门态通常 <1s，不受影响）。
     */
    // @Volatile（hotfix v2.5.1 评审 🔴-1 接线修复，RCA-3-4）：本字段由录音帧循环
    // 线程（process 写：开门置位 + 开门态逐帧刷新）与 VAD 工作线程
    // （MainViewModel.onLocalSpeechEnd → wasGateOpenWithinMs 读）跨线程共享——
    // Long 字段在 32 位 ART 上非原子（JLS §17.7 允许撕裂读），必须 volatile
    // 防撕裂并保证跨线程可见性（接线后 wasGateOpenWithinMs 成为第二读点）。
    @Volatile
    private var lastGateOpenMomentMs = 0L

    /**
     * 播放期伪端点守卫的时间窗判定（RCA-3-4，SRE v4 §7.3-4）：
     * 收尾时刻（[nowMs]）距最后一次开门态时刻 ≤[windowMs] → true（收尾有真人
     * 上下文，守卫放行）；从未开过门或距最后开门态已超窗 → false（守卫可吞）。
     */
    fun wasGateOpenWithinMs(windowMs: Long, nowMs: Long): Boolean =
        lastGateOpenMomentMs > 0L && nowMs - lastGateOpenMomentMs <= windowMs

    /** 预滚环形缓冲（容量 = preRollMs / frameMs 帧） */
    private val preRollCapacity = (preRollMs / frameMs).toInt().coerceAtLeast(1)
    private val preRoll = ArrayDeque<ShortArray>(preRollCapacity)

    private var holdoffUntilMs = 0L
    private var loudStreak = 0
    /** streak 的 gap 容忍计数：回落帧计数，超容忍窗即清零 streak */
    private var quietGapFrames = 0
    private var lastLoudMs = 0L
    private var lastKeepaliveMs = 0L

    // ==================== v2.3.13 自适应状态（单线程：仅录音帧循环调用 process） ====================

    /** 底噪 EMA（null = 尚未初始化，warmup 采样中） */
    private var noiseFloorRms: Float? = null

    /** warmup 采样缓冲：首 [noiseFloorWarmupFrames] 帧关门期 RMS，取中位数初始化底噪 */
    private val warmupSamples = ArrayList<Float>(noiseFloorWarmupFrames)

    /** VAD 佐证连续人声累计（帧级，非 vadActive 帧清零） */
    private var vadSpeechStreakMs = 0L

    /** 观察放行是否已武装（武装后本会话剩余时间有效，onListeningStart 撤销） */
    var observeFallbackArmed: Boolean = false
        private set

    // ==================== v2.5.0 播放感知状态（单线程：仅录音帧循环调用 process） ====================

    /**
     * 回声底估计（v2.5.0 §4.1-1）：播放期扬声器回声在麦克里的稳态 RMS 基线。
     *  - 播放上升沿采集前 [playbackFloorInitFrames] 帧取中位数初始化
     *    （hotfix v2.5.1 RCA-3-1：原首帧 RMS 初始化在弱拍起步会把回声底钉低，
     *    中位数抗乐句间隙/瞬态污染，与底噪 warmup 同构）；
     *  - 仅「关门期且出 holdoff」做 EMA 更新（开门期/holdoff 期不更新——与底噪 nf
     *    同语义，防真人叠加与瞬态污染基线）；
     *    hotfix v2.5.1 RCA-3-1 追加：达抬升门槛且 vadActive=false 的突强帧
     *    （器乐跃迁，非真人声）以 [playbackBurstBackfillAlpha] 快速回填——
     *    旧实现突强帧不回填导致基线永远滞后于音乐包络峰值（SRE v4 §3.1）；
     *  - null = 未初始化（非播放期或上升沿采样窗未满，此时抬升门槛不生效）。
     *  跨会话保留：音乐持续跨聆听会话时基线不重学（与 nf 同生命周期语义）。
     */
    private var playbackFloorRms: Float? = null

    /** 上升沿初始化采样窗（hotfix v2.5.1 RCA-3-1）：填满取中位数后清空 */
    private val playbackFloorInitSamples = ArrayList<Float>(playbackFloorInitFrames)

    /** 上一帧的播放门控态（播放上升沿检测用，纯簿记变量，不影响输出） */
    private var playbackActivePrev = false

    /**
     * v2.5.0 观测计数（§6.5 SELF_ECHO_GATE_BLOCKED）：本聆听会话内，播放门控期
     * 被「抬升门槛」挡下的高能量帧数——即 rms 达到常规门槛（v2.3.13 本可计入
     * 开门累计）但未达抬升门槛的帧。会话级汇总埋点用（onListeningStart 清零，
     * MainViewModel 在会话收尾路径读取，每会话至多输出一条），不参与任何输出判定。
     */
    var playbackGateBlockedLoudFrames: Long = 0L
        private set

    /**
     * 当前生效的开门门槛（RMS）。
     *  - 固定模式：[openThresholdRms]；
     *  - 自适应模式：warmup 未完成 → 上限门槛（安全起步，等同旧行为）；
     *    warmup 完成 → clamp(nf × 1.8, 下限, 上限)。
     */
    fun currentOpenThresholdRms(): Float {
        if (!adaptive) return openThresholdRms
        val nf = noiseFloorRms ?: return adaptiveThresholdMaxRms
        return (nf * noiseFloorMultiplier)
            .coerceIn(adaptiveThresholdMinRms, adaptiveThresholdMaxRms)
    }

    /** 当前底噪基线估计（未初始化返回 -1f），供诊断打点 */
    fun currentNoiseFloorRms(): Float = noiseFloorRms ?: -1f

    /** 当前回声底估计（v2.5.0 播放感知，未初始化返回 -1f），供诊断打点与真机
     *  观测（L1 漏放率归因：SELF_ECHO_* 埋点与回声底/抬升门槛联动分析） */
    fun currentPlaybackFloorRms(): Float = playbackFloorRms ?: -1f

    /** 观察放行（VAD 佐证降级路径）是否已武装，供诊断打点 */
    fun isObserveFallbackArmed(): Boolean = observeFallbackArmed

    /**
     * 进入聆听状态（LISTENING）时调用：清空历史缓冲、关门并开启 holdoff 窗。
     * 自适应状态处置：观察放行武装撤销（新会话重新观察 1s，防陈旧佐证误放行）；
     * 底噪基线与 warmup 状态**跨会话保留**（同一环境连续对话不重学，EMA 在关门期
     * 持续跟踪环境变化，~0.5s 内收敛 90%）。
     *
     * @param nowMs 单调时钟毫秒
     * @param echoRisk 回声风险：true = TTS 出声中/刚结束（打断、自动续听），
     *                 使用完整 [holdoffMs] 回声衰减窗；false = 冷启动/唤醒/手动
     *                 开启且近期（约 3s 内）无 TTS 出声，使用 [quickStartHoldoffMs]
     *                 快速放行窗——首包不等满回声窗（预滚保语音起始不丢）
     */
    fun onListeningStart(nowMs: Long, echoRisk: Boolean = true) {
        isOpen = false
        everOpened = false
        loudStreak = 0
        quietGapFrames = 0
        lastLoudMs = 0L
        lastKeepaliveMs = nowMs
        holdoffUntilMs = nowMs + if (echoRisk) holdoffMs else quickStartHoldoffMs
        preRoll.clear()
        // v2.3.13：观察放行撤销武装；底噪基线跨会话保留（见方法注释）
        observeFallbackArmed = false
        vadSpeechStreakMs = 0L
        // v2.5.0：播放门控观测计数按会话清零（会话级汇总口径，§6.5）
        playbackGateBlockedLoudFrames = 0L
        // hotfix v2.5.1 RCA-3-4：时间窗守卫基准复位——新聆听会话内守卫恢复
        // 「未开门即吞」语义（与 everOpened 复位对齐），开门后随帧刷新
        lastGateOpenMomentMs = 0L
        // hotfix v2.5.1 RCA-3-1：上升沿初始化采样窗复位（跨会话残留会导致
        // 新播放期用陈旧样本初始化回声底）
        playbackFloorInitSamples.clear()
    }

    /**
     * 逐帧处理（LISTENING 状态下的每一帧麦克风音频调用一次）。
     *
     * @param nowMs 单调时钟毫秒
     * @param rms 本帧 PCM RMS
     * @param frame 本帧 PCM 数据（会按需进入预滚缓冲 / 作为返回值放行）
     * @param vadActive 本帧时刻 silero VAD 是否检出人声（[SpeechEndDetector.isVadSpeechActive]，
     *        录音帧循环轮询，粒度 ~32ms 略滞后于 20ms 音频帧）。仅自适应模式消费：
     *        用于「观察放行」武装判定与放行；默认 false = 无 VAD 信息（观察放行
     *        永不武装，保持旧行为，既有调用/单测兼容）。
     * @param playbackActive v2.5.0 新增（§4.6-3）：手机发声中（TTS 播报/应用内音乐/
     *        可探测外部音乐的强/弱先验聚合，由 MainViewModel.isPhoneAudioActive 供给）。
     *        播放期启用回声底 EMA + 开门门槛抬升 + VAD 佐证禁用 + 底噪不更新；
     *        默认 false = 非播放期，**逐字节等价 v2.3.13 行为**（黄金对照门禁）。
     * @param selfListenActive v2.5.0 新增（§4.5 L3）；hotfix v2.5.1（RCA-1 场景护栏，
     *        SRE v4 §7.1-a）语义收窄为「调用方裁决的应旁路口径」（MainViewModel
     *        .isSelfListenBypassed 供给，纯函数 SelfListenSession.composeSelfListenBypass
     *        单测固定）：限时会话激活，或常开位开启且处于音乐发声期（无 TTS 出声）。
     *        true → 旁路全部播放门控逻辑（等效 playbackActive=false）。
     *        旧语义「常开=等效永久会话（三防线整体旁路）」已废弃——TTS/清唱播放期
     *        常开位不再旁路（自问自答循环直接根因 RCA-1），本策略侧保持不变：
     *        场景裁决在调用方，本类只消费裁决结果（纯 Kotlin 可单测边界不变）。
     * @return 需要上传的帧（开门：当前帧；开门瞬间：预滚 + 当前帧；
     *         关门且到 keepalive 时刻：当前帧；其余：空列表 = 不上传）
     */
    fun process(
        nowMs: Long,
        rms: Float,
        frame: ShortArray,
        vadActive: Boolean = false,
        playbackActive: Boolean = false,
        selfListenActive: Boolean = false,
    ): List<ShortArray> {
        // 预滚缓冲始终维护（关门期间也在滚动，保证开门瞬间有完整上下文）
        preRoll.addLast(frame)
        if (preRoll.size > preRollCapacity) {
            preRoll.removeFirst()
        }

        // ===== v2.5.0 播放门控聚合（§4.1）：应旁路帧（hotfix v2.5.1 RCA-1 后=
        // 限时会话或常开+音乐发声期，裁决在调用方）旁路一切播放门控逻辑 =====
        val playbackGated = playbackActive && !selfListenActive
        // 常规门槛先算（纯函数无副作用）：本帧抬升门槛与回声底更新条件共用
        val baseThresholdRms = currentOpenThresholdRms()
        if (playbackGated) {
            // 播放上升沿：回声底采集窗启动（hotfix v2.5.1 RCA-3-1，§4.1-1）。
            // 旧实现以首帧 RMS 初始化——上升沿若落在弱拍/乐句间隙，回声底被钉在
            // 极低值、抬升门槛形同虚设（SRE v4 §3.1 证据链末条）。改为采集
            // [playbackFloorInitFrames] 帧取**中位数**初始化（抗瞬态污染，与底噪
            // warmup 同构）；采集期内 streak 冻结（见下方 initFrozen），门槛尚未
            // 抬升的 unprotected 窗内不得凑满开门。
            // 音乐跨会话持续时 playbackActivePrev 保持 true，基线不重学（跨会话保留）
            if (!playbackActivePrev) {
                playbackFloorInitSamples.clear()
                playbackFloorInitSamples.add(rms)
            } else if (playbackFloorRms == null) {
                playbackFloorInitSamples.add(rms)
                if (playbackFloorInitSamples.size >= playbackFloorInitFrames) {
                    val sorted = playbackFloorInitSamples.sorted()
                    playbackFloorRms = sorted[sorted.size / 2]
                    playbackFloorInitSamples.clear()
                }
            }
            // 本帧抬升门槛以「入场时」的回声底计算（判定与基线更新共用同一门槛
            // 视图，本帧 EMA 更新不反馈进本帧更新条件——避免先更新后判定的
            // 顺序耦合）。hotfix v2.5.1 RCA-3-2：系数按回声底分档（高底噪环境
            // 抬得更多，§7.3-1）
            val liftFactorNow = if ((playbackFloorRms ?: 0f) >= playbackLiftTierBoundaryRms) {
                playbackLiftFactorHigh
            } else {
                playbackLiftFactor
            }
            val openThresholdNow = maxOf(baseThresholdRms, (playbackFloorRms ?: 0f) * liftFactorNow)
            // 回声底 EMA：仅「关门期且出 holdoff 且低于抬升门槛」的帧更新。
            // 收尾修复（对照 §4.1-2 与单测黄金用例）：原实现缺「低于门槛」门控，
            // 真人叠加/音乐突强帧会持续把基线抬高 → 门槛跟着升到能量之上 →
            // streak 永远凑不满（硬约束③「播乐中真人指令仍可识别」回归）。
            // 与底噪 nf 同语义：达到/超过门槛的帧 = 候选真人/瞬态，不参与基线。
            if (!isOpen && nowMs >= holdoffUntilMs && rms < openThresholdNow) {
                playbackFloorRms = playbackFloorRms?.let { pf ->
                    pf + playbackFloorEmaAlpha * (rms - pf)
                } ?: rms
            }
        }
        // 纯簿记：上升沿检测基准（不参与任何输出判定）
        playbackActivePrev = playbackGated

        // ===== 自适应门槛（v2.3.13）：warmup / 底噪 EMA 更新 =====
        // 更新条件（方案 §2.1）：关门期（未开门）且未在 holdoff；达到/超过当前
        // 门槛的帧不参与（防语音与瞬态抬高基线，基线语义=稳态噪音）
        // v2.5.0 §4.1-4：播放期底噪 nf 不更新——回声不是环境底噪，防止播放期把
        // 门槛自适应抬坏（停播后门槛回落由 nf 跨会话 EMA 自然恢复）
        // （baseThresholdRms 已前移至播放门控块之前计算，此处直接复用）
        val openThreshold = if (playbackGated) {
            // 播放期抬升门槛（§4.1-2）：max(常规门槛, 回声底 × 分档系数)。
            // hotfix v2.5.1 RCA-3-2（SRE v4 §7.3-1）：系数 1.5 → 2.0/2.5 分档。
            // 回声底未初始化（上升沿采样窗未满）时回落常规门槛，行为安全。
            // 注：此处回声底为本帧 EMA/回填更新后的值，但 loud 判定与「入场视图」
            // 逐帧等价：入场达阈 ⇒ EMA/回填跳过（门槛不变）；入场欠阈 ⇒ 更新后的
            // 门槛仍高于本帧 rms（floor1 介于 floor0 与 rms 之间，分档系数不因
            // 欠阈更新跨档翻转：floor1∈[floor0,rms)，若 floor0 与 rms 同档则
            // floor1 亦同档；跨档情形 floor1 更大、门槛更高、欠阈帧依旧欠阈），
            // 两视图判定一致
            val liftFactor = if ((playbackFloorRms ?: 0f) >= playbackLiftTierBoundaryRms) {
                playbackLiftFactorHigh
            } else {
                playbackLiftFactor
            }
            val lifted = (playbackFloorRms ?: 0f) * liftFactor
            maxOf(baseThresholdRms, lifted)
        } else {
            baseThresholdRms
        }
        if (adaptive && !playbackGated && !isOpen && nowMs >= holdoffUntilMs && rms < openThreshold) {
            val nf = noiseFloorRms
            if (nf == null) {
                // warmup：前 N 帧采样，取中位数初始化（中位数抗瞬态污染）
                warmupSamples.add(rms)
                if (warmupSamples.size >= noiseFloorWarmupFrames) {
                    val sorted = warmupSamples.sorted()
                    noiseFloorRms = sorted[sorted.size / 2]
                    warmupSamples.clear()
                }
            } else {
                // EMA：nf = nf×(1-α) + rms×α（α=0.1，方案指定）
                noiseFloorRms = nf + noiseFloorEmaAlpha * (rms - nf)
            }
        }

        // ===== VAD 佐证观察放行：武装判定 =====
        // 帧级人声连续 ≥1s 且门仍未开且已出 holdoff（回声尾音期 VAD 不可信）。
        // 评审 🟡-1 修复：佐证累计同样只在出 holdoff 后进行——holdoff 内 vadActive
        // 视为回声嫌疑直接清零，杜绝「回声持续跨过 holdoff」用窗内时长凑满 1s
        // 武装放行 → 回声帧被当人声放行（幽灵识别）
        // v2.5.0 §4.1-3：播放期 VAD 佐证累计清零（音乐人声必然污染 silero，
        // 该通道是自声被误放行的必经之路之一——通道①禁用）
        if (adaptive && !isOpen) {
            if (vadActive && !playbackGated && nowMs >= holdoffUntilMs) {
                vadSpeechStreakMs += frameMs
            } else {
                vadSpeechStreakMs = 0L
            }
            if (!observeFallbackArmed &&
                nowMs >= holdoffUntilMs &&
                vadSpeechStreakMs >= vadCorroborateSpeechMs
            ) {
                observeFallbackArmed = true
            }
        }

        val loud = rms >= openThreshold
        // hotfix v2.5.1 RCA-3-1（SRE v4 §3.1/§7.3）：播放期器乐突强帧治理——
        // 「达抬升门槛且 VAD 未检出人声」的关门帧（器乐跃迁/瞬态，非真人声）：
        //  ① 以快速 α 回填回声底：门槛 1~2 帧（20~40ms）内追平包络跃迁并自锁，
        //     堵「音乐突强 100ms 就放行」（旧实现突强帧不回填基线，滞后窗全开）；
        //  ② 不计入开门 streak（突强帧不再为开门积累能量）。
        // 真人声帧（vadActive=true）不回填也不排除——硬约束③（播乐中真人指令
        // 仍可识别）：silero 检出的人声按开门候选处理，其能量不污染回声底。
        // 采集窗内（回声底未初始化）不回填（streak 冻结已覆盖该窗，见下）。
        val playbackSurgeBlocked = playbackGated && !isOpen &&
            nowMs >= holdoffUntilMs && playbackFloorRms != null &&
            loud && !vadActive
        if (playbackSurgeBlocked) {
            playbackFloorRms = playbackFloorRms?.let { pf ->
                pf + playbackBurstBackfillAlpha * (rms - pf)
            }
        }
        // hotfix v2.5.1 RCA-3-3（SRE v4 §3.3/§7.3-3）：播放期 holdoff 冻结 streak——
        // 旧实现 holdoff 只延迟开门动作、超阈计数照常累计，持续回声在 holdoff 内
        // 计满 5 帧 → holdoff 一到立即带 600ms 全回声预滚开门（报告 §3.3）。
        // 播放期 holdoff 内超阈帧不累计（出 holdoff 后重新计满才开门）；非播放期
        // holdoff 语义不变（v2.3.9.1 首包提速：真人打断场景 holdoff 结束瞬间带预滚
        // 开门，保留）。同理回声底采集窗（门槛未抬升的 unprotected 窗）也冻结。
        val playbackStreakFrozen = playbackGated && !isOpen &&
            (nowMs < holdoffUntilMs || playbackFloorRms == null)
        // v2.5.0 观测计数（§6.5 SELF_ECHO_GATE_BLOCKED）：播放门控期被挡下的
        // 「达常规门槛」帧——原口径=达到常规门槛但未达抬升门槛；hotfix 扩展：
        // 被 streak 冻结/突强治理挡下的达常规门槛帧一并计入（观测口径 =
        // 「常规门槛下本可参与开门累计、但被播放门控挡下」的帧总量）。
        // 纯埋点，不影响任何判定（详见字段注释）
        if (playbackGated && !isOpen && rms >= baseThresholdRms &&
            (!loud || playbackStreakFrozen || playbackSurgeBlocked)
        ) {
            playbackGateBlockedLoudFrames++
        }
        if (loud && !playbackSurgeBlocked && !playbackStreakFrozen) {
            loudStreak++
            quietGapFrames = 0
            lastLoudMs = nowMs
        } else if (!playbackStreakFrozen && loudStreak > 0 && quietGapFrames < streakGapTolerateFrames) {
            // gap 容忍（评审 🔴 修复）：累计未清零且回落未超容忍窗 → 保持 streak。
            // 轻声/远场语音"响-轻-响-轻"的起振波动不再整句漏传；
            // 回落帧本身不计入 streak，有效能量要求不变
            // hotfix：突强帧（surgeBlocked）视同回落帧走容忍窗，不清零 streak
            quietGapFrames++
        } else if (!playbackStreakFrozen) {
            loudStreak = 0
            quietGapFrames = 0
        }

        // ===== 开门态 =====
        if (isOpen) {
            // hotfix v2.5.1 RCA-3-4：开门态每帧刷新时间窗守卫基准（收尾时刻距
            // 「最后处于开门态」的时长是守卫判据，见 [wasGateOpenWithinMs]）
            lastGateOpenMomentMs = nowMs
            if (nowMs - lastLoudMs <= hangoverMs) {
                // 挂起保持：句间自然停顿不上传断流。
                // 开门期间预滚无意义，随手清空，防止关门后重开时回放陈旧音频
                preRoll.clear()
                return listOf(frame)
            }
            // 静音超过 hangover → 关门（回到门槛判定）
            isOpen = false
            preRoll.clear()
            lastKeepaliveMs = nowMs
            return emptyList()
        }

        // ===== 关门态 =====
        // holdoff：进入聆听初期，只积累预滚与连续超阈计数，不放行也不 keepalive。
        // 若真人在此期间持续说话（如打断场景），holdoff 结束的第一帧即可带预滚开门。
        // hotfix v2.5.1 RCA-3-3 例外：播放期 holdoff 内 streak 已冻结（见上），
        // 持续回声不再能"holdoff 一到立即开门"。
        if (nowMs < holdoffUntilMs) {
            return emptyList()
        }
        // 开门条件（能量主路径）：累计超阈帧数足够（loud 帧计满 openFrames，
        // 容忍窗内的回落帧不计入；播放期按 [playbackOpenFramesFactor] 翻倍）。
        // 观察放行（佐证降级路径，v2.3.13）：武装后 VAD 在说话的帧直接放行——
        // 能量门槛把真人轻声整句挡住的实证下，silero VAD 持续检出人声 ≥1s 即
        // 可信为真人语音，不再要求 RMS 过门槛。
        // v2.5.0 §4.1-3：播放期「armed 不触发观察放行」——即使武装在播放开始前
        // 已合法获得，播放期也不得经此通道放行（音乐人声污染 silero）
        val observeReleasePermitted = observeFallbackArmed && vadActive && !playbackGated
        val requiredOpenFrames = if (playbackGated) {
            openFrames * playbackOpenFramesFactor
        } else {
            openFrames
        }
        if (loudStreak >= requiredOpenFrames || observeReleasePermitted) {
            isOpen = true
            everOpened = true
            // hotfix v2.5.1 RCA-3-4：开门瞬间置位时间窗守卫基准
            lastGateOpenMomentMs = nowMs
            if (!loud) {
                // 观察放行开门：当前帧低于能量门槛（轻声），lastLoudMs 需对齐
                // hangover 语义（该帧时刻起保持开门），否则下一帧立即判关门
                lastLoudMs = nowMs
            }
            val flushed = preRoll.toList()
            preRoll.clear()
            return flushed
        }
        // keepalive：长时间关门时周期性放行 1 帧，维持服务端"有上行"判定
        return if (nowMs - lastKeepaliveMs >= keepaliveIntervalMs) {
            lastKeepaliveMs = nowMs
            listOf(frame)
        } else {
            emptyList()
        }
    }

    companion object {
        /**
         * v2.3.13 生产接线工厂：启用底噪自适应三件套（方案 §2.1 推荐档参数），
         * 其余参数沿用默认（与 v2.3.12 固定门槛版一致，单点差异便于归因）。
         */
        fun adaptive(): ListenGatePolicy = ListenGatePolicy(adaptive = true)
    }
}
