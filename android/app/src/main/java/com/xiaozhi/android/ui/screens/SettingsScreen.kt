package com.xiaozhi.android.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.xiaozhi.android.config.ConfigManager
import com.xiaozhi.android.update.UpdateManager
import com.xiaozhi.android.viewmodel.MainViewModel
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onNavigateBack: () -> Unit,
    onNavigateToApiManagement: () -> Unit,
    viewModel: MainViewModel = viewModel()
) {
    val scope = rememberCoroutineScope()
    val context = viewModel.getApplication<android.app.Application>()
    var wsUrl by remember { mutableStateOf("") }
    var accessToken by remember { mutableStateOf("") }
    var otaUrl by remember { mutableStateOf("") }
    var deviceId by remember { mutableStateOf("") }
    var clientId by remember { mutableStateOf("") }
    var activationVersion by remember { mutableStateOf("") }
    var showUpdateDialog by remember { mutableStateOf(false) }
    var updateResult by remember { mutableStateOf<UpdateManager.UpdateResult?>(null) }

    // 语音设置（本地 VAD）
    // （声纹人物识别相关设置项已随该功能彻底移除，不留开关）
    var vadEnabled by remember { mutableStateOf(true) }
    // v2.3.13 §2.2 音源开关：「识别保真」= 强制普通 MIC 原始采集 + 关硬件 AEC/NS
    // + OPUS_AUDIO 编码（默认关 = AUTO，与 v2.3.12 行为一致，方案要求默认值不反转）
    var faithfulMic by remember { mutableStateOf(false) }
    // v2.5.0 §4.5 L3「识别手机声音」设置页常开开关（默认 false = 默认态不变量：
    // 手机自身发声永不作为用户输入被识别）。开启 = 等效永久自声识别会话
    //（L1 播放门控旁路 + 端点守卫旁路 + L2 结果过滤停用，与语音指令会话同口径）
    var selfVoiceRecognition by remember { mutableStateOf(false) }

    val updateManager = remember { UpdateManager(context) }
    val updateState by updateManager.updateState.collectAsStateWithLifecycle()
    val downloadProgress by updateManager.downloadProgress.collectAsStateWithLifecycle()
    val downloadSize by updateManager.downloadSize.collectAsStateWithLifecycle()
    val downloadSource by updateManager.downloadSource.collectAsStateWithLifecycle()

    // Get current version from package
    val currentVersionName = remember {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0.0"
        } catch (e: Exception) {
            "1.0.0"
        }
    }

    // Load current settings
    LaunchedEffect(Unit) {
        val configManager = ConfigManager(viewModel.getApplication())
        wsUrl = configManager.getWebsocketUrl()
        accessToken = configManager.getAccessToken()
        otaUrl = configManager.getOtaUrl()
        deviceId = configManager.getDeviceId() ?: ""
        clientId = configManager.getClientId()
        activationVersion = configManager.getActivationVersion()
        vadEnabled = configManager.isVadEnabled()
        // suspend 读取同时刷新 companion 缓存（AudioRecorder.start 同步消费同源值）
        faithfulMic = configManager.getMicSourceMode() == ConfigManager.MicSourceMode.FAITHFUL
        // v2.5.0 §4.5：L3 自声识别常开开关（默认 false）
        selfVoiceRecognition = configManager.isSelfVoiceRecognitionEnabled()
    }

    /** 语音设置改动即保存并热应用 */
    fun saveSpeechSettings() {
        scope.launch {
            val configManager = ConfigManager(viewModel.getApplication())
            configManager.setVadEnabled(vadEnabled)
            // v2.3.13 §2.2：音源模式入库 + 刷新缓存；下次 AudioRecord 建立即生效
            // （Opus 编码器口径在下次建连时对齐，见 MainViewModel.startConnection）
            configManager.setMicSourceMode(
                if (faithfulMic) ConfigManager.MicSourceMode.FAITHFUL
                else ConfigManager.MicSourceMode.AUTO
            )
            // v2.5.0 §4.5：自声识别常开开关入库；applySpeechSettings 热应用
            //（组合位 selfListenActive = 会话激活 || 常开，无需重启聆听会话）
            configManager.setSelfVoiceRecognitionEnabled(selfVoiceRecognition)
            viewModel.applySpeechSettings()
        }
    }

    // Auto-close dialog for certain states
    LaunchedEffect(updateState) {
        when (updateState) {
            UpdateManager.UpdateState.ERROR -> {
                // 延长到 15 秒：给用户时间点"用浏览器下载"逃生通道
                kotlinx.coroutines.delay(15000)
                showUpdateDialog = false
                updateManager.reset()
            }
            UpdateManager.UpdateState.NO_UPDATE -> {
                kotlinx.coroutines.delay(2000)
                showUpdateDialog = false
                updateManager.reset()
            }
            else -> {}
        }
    }

    // Update dialog
    if (showUpdateDialog) {
        AlertDialog(
            onDismissRequest = {
                showUpdateDialog = false
                updateManager.reset()
            },
            title = {
                Text(
                    when (updateState) {
                        UpdateManager.UpdateState.UPDATE_AVAILABLE -> "发现新版本"
                        UpdateManager.UpdateState.DOWNLOAD_COMPLETE -> "下载完成"
                        UpdateManager.UpdateState.INSTALLING -> "正在安装"
                        UpdateManager.UpdateState.NEED_PERMISSION -> "需要安装权限"
                        UpdateManager.UpdateState.ERROR -> "更新失败"
                        else -> "检查更新"
                    },
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column {
                    when (updateState) {
                        UpdateManager.UpdateState.CHECKING -> {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(12.dp))
                                Text("正在检查更新...")
                            }
                        }
                        UpdateManager.UpdateState.UPDATE_AVAILABLE -> {
                            if (updateResult != null && updateResult!!.hasUpdate) {
                                Text("新版本: ${updateResult!!.versionName}")
                                Spacer(Modifier.height(8.dp))
                                if (updateResult!!.changelog.isNotEmpty()) {
                                    Text("更新内容:", fontWeight = FontWeight.Medium, fontSize = 14.sp)
                                    Spacer(Modifier.height(4.dp))
                                    // v2.5.2 修复①：「发现新版本」弹窗更新说明过长时内容区
                                    // 无法滚动、底部内容看不到——改为限高 + 垂直滚动：
                                    //  - 高度上限 = 屏幕高度的 55%（小屏自动缩小，大屏不吃满），
                                    //    与标题/版本行/按钮共存不溢出；
                                    //  - verticalScroll 让任意长度的更新说明都能完整查看。
                                    // 其余状态（CHECKING/DOWNLOADING 等内容有限）布局不变。
                                    val changelogMaxHeight =
                                        (LocalConfiguration.current.screenHeightDp * 0.55f).dp
                                    Text(updateResult!!.changelog, fontSize = 13.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(max = changelogMaxHeight)
                                            .verticalScroll(rememberScrollState()))
                                }
                            }
                        }
                        UpdateManager.UpdateState.DOWNLOADING -> {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("正在下载更新...", modifier = Modifier.fillMaxWidth())
                                // 下载源可见：卡住/切换源时用户能看到当前状态
                                if (downloadSource.isNotBlank()) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        "下载源：$downloadSource",
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Spacer(Modifier.height(12.dp))
                                if (downloadProgress >= 0) {
                                    LinearProgressIndicator(
                                        progress = { downloadProgress / 100f },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    Text("$downloadProgress%  ($downloadSize)", fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                } else {
                                    // Unknown size - show indeterminate progress
                                    LinearProgressIndicator(
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    Text("已下载 $downloadSize", fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                // 逃生通道：下载卡住时用浏览器下载（支持断点续传、更抗干扰）
                                if (downloadProgress < 5) {
                                    Spacer(Modifier.height(8.dp))
                                    Text(
                                        "下载慢或卡住？",
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    TextButton(onClick = {
                                        val rawUrl = updateResult?.downloadUrl ?: return@TextButton
                                        try {
                                            val browserUrl = updateManager.getBrowserDownloadUrl(rawUrl)
                                            val intent = android.content.Intent(
                                                android.content.Intent.ACTION_VIEW,
                                                android.net.Uri.parse(browserUrl)
                                            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                            context.startActivity(intent)
                                        } catch (e: Exception) {
                                            android.util.Log.w("Settings", "Browser download failed: ${e.message}")
                                        }
                                    }) {
                                        Text("用浏览器下载")
                                    }
                                }
                            }
                        }
                        UpdateManager.UpdateState.DOWNLOAD_COMPLETE -> {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("下载完成，正在准备安装...")
                            }
                        }
                        UpdateManager.UpdateState.INSTALLING -> {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(12.dp))
                                Text("正在打开安装界面...")
                            }
                        }
                        UpdateManager.UpdateState.NEED_PERMISSION -> {
                            Column {
                                Text("已跳转到系统设置，请开启\"允许安装未知应用\"权限。")
                                Spacer(Modifier.height(8.dp))
                                Text("授权完成后返回此页面，点击下方按钮继续安装。",
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        UpdateManager.UpdateState.NO_UPDATE -> {
                            Text("当前已是最新版本")
                        }
                        UpdateManager.UpdateState.ERROR -> {
                            Column {
                                Text("更新失败，请检查网络连接后重试")
                                // 失败时提供浏览器下载逃生通道
                                if (updateResult?.downloadUrl?.isNotBlank() == true) {
                                    Spacer(Modifier.height(8.dp))
                                    TextButton(onClick = {
                                        val rawUrl = updateResult?.downloadUrl ?: return@TextButton
                                        try {
                                            val browserUrl = updateManager.getBrowserDownloadUrl(rawUrl)
                                            val intent = android.content.Intent(
                                                android.content.Intent.ACTION_VIEW,
                                                android.net.Uri.parse(browserUrl)
                                            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                            context.startActivity(intent)
                                        } catch (e: Exception) {
                                            android.util.Log.w("Settings", "Browser download failed: ${e.message}")
                                        }
                                    }) {
                                        Text("用浏览器下载安装包")
                                    }
                                }
                            }
                        }
                        UpdateManager.UpdateState.IDLE -> {}
                    }
                }
            },
            confirmButton = {
                when (updateState) {
                    UpdateManager.UpdateState.UPDATE_AVAILABLE -> {
                        TextButton(onClick = {
                            // 评审 R2：把元数据下发的预期 SHA-256 一并传入下载流程，
                            // 下载完成后校验通过才会进入安装（无哈希时传 null，自动禁用第三方镜像）
                            updateManager.downloadUpdate(
                                updateResult!!.downloadUrl,
                                updateResult!!.sha256.ifBlank { null }
                            )
                        }) {
                            Text("立即更新")
                        }
                    }
                    UpdateManager.UpdateState.NEED_PERMISSION -> {
                        TextButton(onClick = {
                            updateManager.retryInstall()
                        }) {
                            Text("已授权，重新安装")
                        }
                    }
                    UpdateManager.UpdateState.DOWNLOADING,
                    UpdateManager.UpdateState.CHECKING,
                    UpdateManager.UpdateState.INSTALLING -> {
                        // 进行中状态不显示确认按钮
                        Spacer(Modifier.width(0.dp))
                    }
                    else -> {
                        TextButton(onClick = {
                            showUpdateDialog = false
                            updateManager.reset()
                        }) {
                            Text("确定")
                        }
                    }
                }
            },
            dismissButton = {
                when (updateState) {
                    UpdateManager.UpdateState.UPDATE_AVAILABLE -> {
                        TextButton(onClick = {
                            showUpdateDialog = false
                            updateManager.reset()
                        }) {
                            Text("稍后")
                        }
                    }
                    UpdateManager.UpdateState.NEED_PERMISSION -> {
                        TextButton(onClick = {
                            showUpdateDialog = false
                            updateManager.reset()
                        }) {
                            Text("取消")
                        }
                    }
                    else -> {}
                }
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("设置") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Update section
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
                )
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.SystemUpdate, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(12.dp))
                            Column {
                                Text("版本更新", fontWeight = FontWeight.Medium)
                                Text("当前版本 $currentVersionName", fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        // 检查更新按钮：有新版本时右上角显示红点提醒
                        Box(contentAlignment = Alignment.TopEnd) {
                            Button(onClick = {
                                showUpdateDialog = true
                                updateManager.checkForUpdates { result ->
                                    updateResult = result
                                }
                            }) {
                                Text("检查更新")
                            }
                            if (updateResult != null && updateResult!!.hasUpdate) {
                                Badge(
                                    modifier = Modifier
                                        .offset(x = 6.dp, y = (-6).dp)
                                        .size(10.dp)
                                )
                            }
                        }
                    }
                }
            }

            // ==================== 语音识别设置（本地 VAD） ====================
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("语音识别", fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        // （原"识别当前说话人身份"描述已随人物识别功能移除）
                        "本地运行，不上传任何音频。说完话自动停止识别。",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(12.dp))

                    // VAD 自动停止开关
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("说完话自动停止识别", fontSize = 14.sp)
                            Text(
                                "关闭后将依赖服务器判定语音结束",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = vadEnabled,
                            onCheckedChange = {
                                vadEnabled = it
                                saveSpeechSettings()
                            }
                        )
                    }

                    Spacer(Modifier.height(12.dp))

                    // v2.3.13 §2.2 音源开关：「识别保真」
                    // 开 = MIC 原始采集 + 关硬件 AEC/NS + OPUS_AUDIO 编码；
                    // 关 = AUTO（默认，与 v2.3.12 一致）。轻声/远场识别不到时开启
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("识别保真模式", fontSize = 14.sp)
                            Text(
                                "轻声或离得远时识别不到可开启：关闭硬件降噪，" +
                                    "保留原始声音（适合安静环境，噪音大时建议关闭）",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = faithfulMic,
                            onCheckedChange = {
                                faithfulMic = it
                                saveSpeechSettings()
                            }
                        )
                    }

                    Spacer(Modifier.height(12.dp))

                    // v2.5.0 §4.5 L3「识别手机声音」常开开关（默认关 = 默认态）。
                    // 开启后手机自身发出的声音（音乐/播报）也会作为输入被识别，
                    // 适合「现在放的是什么歌」类交互；平时保持关闭可防止 AI 把
                    // 自己的播报/音乐当成用户说话。也可在聆听中用语音指令临时
                    // 进入（「听一下手机」约 20 秒，无需改此开关）。
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("识别手机的声音", fontSize = 14.sp)
                            Text(
                                "开启后手机播放的音乐和播报也会被当作输入识别" +
                                    "（如询问正在播放的歌）。平时建议关闭，也可直接说" +
                                    "「听一下手机」临时开启约20秒",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = selfVoiceRecognition,
                            onCheckedChange = {
                                selfVoiceRecognition = it
                                saveSpeechSettings()
                            }
                        )
                    }
                }
            }

            OutlinedTextField(
                value = wsUrl,
                onValueChange = { wsUrl = it },
                label = { Text("WebSocket 地址") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            OutlinedTextField(
                value = accessToken,
                onValueChange = { accessToken = it },
                label = { Text("访问令牌") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            OutlinedTextField(
                value = otaUrl,
                onValueChange = { otaUrl = it },
                label = { Text("OTA 服务器地址") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            OutlinedTextField(
                value = deviceId,
                onValueChange = {},
                label = { Text("设备 ID") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                enabled = false
            )

            OutlinedTextField(
                value = clientId,
                onValueChange = {},
                label = { Text("客户端 ID") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                enabled = false
            )

            // ==================== API 管理入口（点击进入独立管理页） ====================
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onNavigateToApiManagement() },
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.3f)
                )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("API 管理", fontWeight = FontWeight.Medium)
                        Text(
                            // 文案纠偏（④）：原「管理 APP 调用的所有 API」存在双重误导——
                            // ① 内置 API 是功能数据源地址（改地址≠新增 AI 工具）；
                            // ② 自定义 API 保存后才是 AI 可调用的工具。现明确两者边界。
                            "内置 API：功能数据源地址，可改不可删；自定义 API：可增删，保存后自动宣告给 AI 语音调用",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Icon(
                        Icons.Filled.ChevronRight,
                        contentDescription = "进入",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Button(
                onClick = {
                    scope.launch {
                        val configManager = ConfigManager(viewModel.getApplication())
                        configManager.setWebsocketUrl(wsUrl)
                        configManager.setAccessToken(accessToken)
                        configManager.setOtaUrl(otaUrl)
                    }
                    onNavigateBack()
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("保存设置")
            }

            OutlinedButton(
                onClick = {
                    scope.launch {
                        val configManager = ConfigManager(viewModel.getApplication())
                        configManager.resetNetworkConfig()
                        // 更新界面显示
                        wsUrl = ConfigManager.DEFAULT_WS_URL
                        accessToken = "test-token"
                        otaUrl = ConfigManager.DEFAULT_OTA_URL
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("恢复默认配置")
            }
        }
    }
}