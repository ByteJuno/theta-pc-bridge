package io.github.bytejuno.theta.plugin.pcbridge

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class BridgePage {
    OVERVIEW,
    PROFILES,
    MANUAL_CONFIG,
    BACKGROUND,
    UNLOCK,
    LOGS,
}

@Composable
internal fun BridgeSettingsScreen(
    configStore: BridgeConfigStore,
    client: BridgeTunnelClient,
    appContext: Context,
) {
    val scope = rememberCoroutineScope()
    val status by client.status.collectAsState()

    var currentPage by remember { mutableStateOf(BridgePage.OVERVIEW) }
    var showPairingDialog by remember { mutableStateOf(false) }

    var saved by remember { mutableStateOf(BridgeSettings()) }
    var pairingInput by remember { mutableStateOf("") }
    var pcHost by remember { mutableStateOf("") }
    var tunnelPortText by remember { mutableStateOf("18584") }
    var localAdbPortText by remember { mutableStateOf("5555") }
    var deviceName by remember { mutableStateOf(defaultDeviceName()) }
    var tokenInput by remember { mutableStateOf("") }
    var certShaInput by remember { mutableStateOf("") }
    var autoConnect by remember { mutableStateOf(true) }
    var tokenVisible by remember { mutableStateOf(false) }
    var rootAvailable by remember { mutableStateOf<Boolean?>(null) }
    var rootInstalled by remember { mutableStateOf(false) }
    var rootOutdated by remember { mutableStateOf(false) }
    var batteryUnrestricted by remember { mutableStateOf(false) }
    var keepAlive by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var discovered by remember { mutableStateOf(emptyList<AdbMdnsService>()) }

    var feedbackMessage by remember { mutableStateOf<String?>(null) }
    var feedbackIsError by remember { mutableStateOf(false) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    fun showFeedback(message: String, isError: Boolean = false) {
        feedbackMessage = message
        feedbackIsError = isError
    }

    fun syncFields(settings: BridgeSettings) {
        saved = settings
        pcHost = settings.pcHost
        tunnelPortText = settings.tunnelPort.toString()
        localAdbPortText = settings.localAdbPort.toString()
        deviceName = settings.deviceName
        certShaInput = settings.certSha256
        autoConnect = settings.autoConnect
        keepAlive = settings.keepAliveInBackground
        tokenInput = ""
    }

    LaunchedEffect(client) {
        while (true) {
            client.refreshStatus()
            withContext(Dispatchers.IO) {
                rootAvailable = client.rootController?.isRootAvailable() ?: false
                rootInstalled = client.rootController?.isInstalled() ?: false
                rootOutdated = if (rootInstalled) (client.rootController?.isDaemonOutdated() ?: false) else false
            }
            batteryUnrestricted = (appContext.getSystemService(Context.POWER_SERVICE) as PowerManager)
                .isIgnoringBatteryOptimizations(appContext.packageName)
            delay(2000)
        }
    }

    fun openSystemSettings(action: String, appDetails: Boolean = false) {
        runCatching {
            val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (appDetails) intent.data = Uri.fromParts("package", appContext.packageName, null)
            appContext.startActivity(intent)
        }.onFailure { showFeedback(it.message ?: "无法打开系统设置", true) }
    }

    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) { runCatching { configStore.load() }.getOrDefault(BridgeSettings()) }
        syncFields(loaded)
        client.probeLocalAdb(loaded.localAdbPort)
    }

    LaunchedEffect(status.connectedSinceMs) {
        while (status.connectedSinceMs != null) {
            nowMs = System.currentTimeMillis()
            delay(1000L)
        }
    }

    if (showPairingDialog) {
        AlertDialog(
            onDismissRequest = { showPairingDialog = false },
            title = { Text("配对新电脑") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "从电脑端状态面板复制配对码，同电脑自动合并多地址，新电脑将自动新增独立配置。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = pairingInput,
                        onValueChange = { pairingInput = it },
                        label = { Text("粘贴配对码") },
                        placeholder = { Text("TBRIDGE1:...") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = pairingInput.isNotBlank(),
                    onClick = {
                        val raw = pairingInput
                        showPairingDialog = false
                        scope.launch {
                            try {
                                val updated = withContext(Dispatchers.IO) {
                                    configStore.applyPairingCode(raw)
                                }
                                syncFields(updated)
                                client.configChanged().join()
                                pairingInput = ""
                                val hostSummary = if (updated.effectiveHosts.size > 1) {
                                    "${updated.pcHost} 等 ${updated.effectiveHosts.size} 个地址"
                                } else "${updated.pcHost}:${updated.tunnelPort}"
                                showFeedback("配对成功，正在连接 $hostSummary")
                                val after = client.status.value
                                if (after.runtimeMode != RuntimeMode.ROOT_DAEMON && after.phase == ConnectionPhase.DISCONNECTED) {
                                    client.connect()
                                }
                            } catch (e: Exception) {
                                showFeedback(e.message ?: "配对码无效", isError = true)
                            }
                        }
                    },
                ) { Text("导入并连接") }
            },
            dismissButton = {
                TextButton(onClick = { showPairingDialog = false }) { Text("取消") }
            },
        )
    }

    Crossfade(targetState = currentPage, label = "pc_bridge_page") { page ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (page != BridgePage.OVERVIEW) {
                MiuixSubpageHeader(
                    title = when (page) {
                        BridgePage.PROFILES -> "已保存的电脑"
                        BridgePage.MANUAL_CONFIG -> "手动连接配置"
                        BridgePage.BACKGROUND -> "后台运行与守护"
                        BridgePage.UNLOCK -> "远程锁屏解锁"
                        BridgePage.LOGS -> "实时连接日志"
                        BridgePage.OVERVIEW -> ""
                    },
                    onBack = { currentPage = BridgePage.OVERVIEW },
                )
            }

            feedbackMessage?.let { msg ->
                Surface(
                    color = if (feedbackIsError) MaterialTheme.colorScheme.errorContainer
                    else MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { feedbackMessage = null },
                ) {
                    Text(
                        text = msg,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (feedbackIsError) MaterialTheme.colorScheme.onErrorContainer
                        else MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }

            when (page) {
                BridgePage.OVERVIEW -> OverviewPage(
                    status = status,
                    saved = saved,
                    nowMs = nowMs,
                    rootInstalled = rootInstalled,
                    rootOutdated = rootOutdated,
                    localAdbPortText = localAdbPortText,
                    client = client,
                    onOpenPairing = { showPairingDialog = true },
                    onNavigate = { currentPage = it },
                    onFeedback = ::showFeedback,
                )

                BridgePage.PROFILES -> SavedProfilesSubpage(
                    saved = saved,
                    connectedHost = if (status.phase == ConnectionPhase.CONNECTED) status.pcHost else null,
                    configStore = configStore,
                    client = client,
                    onUpdated = { updated, message, isError ->
                        syncFields(updated)
                        if (message != null) showFeedback(message, isError)
                    },
                )

                BridgePage.MANUAL_CONFIG -> ManualConfigSubpage(
                    saved = saved,
                    pcHost = pcHost,
                    onPcHostChange = { pcHost = it },
                    tunnelPortText = tunnelPortText,
                    onTunnelPortChange = { tunnelPortText = it.filter(Char::isDigit) },
                    localAdbPortText = localAdbPortText,
                    onLocalAdbPortChange = { localAdbPortText = it.filter(Char::isDigit) },
                    deviceName = deviceName,
                    onDeviceNameChange = { deviceName = it },
                    tokenInput = tokenInput,
                    onTokenChange = { tokenInput = it },
                    tokenVisible = tokenVisible,
                    onToggleTokenVisible = { tokenVisible = !tokenVisible },
                    certShaInput = certShaInput,
                    onCertShaChange = { certShaInput = it },
                    autoConnect = autoConnect,
                    onAutoConnectChange = { autoConnect = it },
                    onSave = {
                        scope.launch {
                            try {
                                val tPort = tunnelPortText.toIntOrNull() ?: throw IllegalArgumentException("隧道端口无效")
                                val aPort = localAdbPortText.toIntOrNull() ?: throw IllegalArgumentException("本地 ADB 端口无效")
                                val updated = withContext(Dispatchers.IO) {
                                    configStore.save(
                                        pcHost = pcHost,
                                        tunnelPort = tPort,
                                        localAdbPort = aPort,
                                        deviceName = deviceName,
                                        autoConnect = autoConnect,
                                        token = tokenInput.takeIf { it.isNotBlank() },
                                        certSha256 = certShaInput.takeIf { it.isNotBlank() },
                                    )
                                }
                                syncFields(updated)
                                client.configChanged().join()
                                showFeedback(client.status.value.lastError ?: "配置已保存", client.status.value.lastError != null)
                            } catch (e: Exception) {
                                showFeedback(e.message ?: "保存失败", isError = true)
                            }
                        }
                    },
                )

                BridgePage.BACKGROUND -> BackgroundSubpage(
                    status = status,
                    saved = saved,
                    rootAvailable = rootAvailable,
                    rootInstalled = rootInstalled,
                    rootOutdated = rootOutdated,
                    batteryUnrestricted = batteryUnrestricted,
                    keepAlive = keepAlive,
                    busy = busy,
                    scanning = scanning,
                    discovered = discovered,
                    onInstallDaemon = {
                        scope.launch {
                            busy = true
                            try {
                                client.installDaemon().join()
                                withContext(Dispatchers.IO) {
                                    rootInstalled = client.rootController?.isInstalled() == true
                                    rootOutdated = if (rootInstalled) (client.rootController?.isDaemonOutdated() ?: false) else false
                                }
                                val ok = client.status.value.runtimeMode == RuntimeMode.ROOT_DAEMON
                                showFeedback(if (ok) "Root 守护已启用" else client.status.value.lastError ?: "守护启动失败", !ok)
                            } finally { busy = false }
                        }
                    },
                    onStopDaemon = {
                        scope.launch {
                            busy = true
                            try {
                                client.stopDaemon().join()
                                client.refreshStatus()
                                showFeedback("Root 守护已停止")
                            } finally { busy = false }
                        }
                    },
                    onUninstallDaemon = {
                        scope.launch {
                            busy = true
                            try {
                                client.stopDaemon(uninstall = true).join()
                                rootInstalled = withContext(Dispatchers.IO) { client.rootController?.isInstalled() == true }
                                rootOutdated = false
                                showFeedback(if (rootInstalled) "卸载失败：${client.status.value.lastError.orEmpty()}" else "Root 守护已卸载", rootInstalled)
                            } finally { busy = false }
                        }
                    },
                    onToggleKeepAlive = { enabled ->
                        keepAlive = enabled
                        scope.launch {
                            client.setKeepAlive(enabled).join()
                            saved = configStore.load()
                        }
                    },
                    onScanMdns = {
                        scope.launch {
                            scanning = true
                            discovered = emptyList()
                            try {
                                discovered = AdbMdnsDiscovery(appContext).discover()
                                showFeedback(if (discovered.isEmpty()) "未发现无线调试服务，请开启本机无线调试并连接 Wi-Fi" else "发现 ${discovered.size} 个服务，可点击应用本机端口")
                            } catch (e: Exception) {
                                showFeedback(e.message ?: "扫描失败", true)
                            } finally { scanning = false }
                        }
                    },
                    onApplyMdnsPort = { port ->
                        scope.launch {
                            configStore.setLocalAdbPort(port)
                            localAdbPortText = port.toString()
                            saved = configStore.load()
                            client.configChanged().join()
                            showFeedback(client.status.value.lastError ?: "已保存本机无线调试端口 $port", client.status.value.lastError != null)
                        }
                    },
                    onOpenBattery = { openSystemSettings(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) },
                    onOpenAppSettings = { openSystemSettings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, true) },
                )

                BridgePage.UNLOCK -> UnlockSubpage(
                    saved = saved,
                    rootMode = status.runtimeMode == RuntimeMode.ROOT_DAEMON,
                    configStore = configStore,
                    client = client,
                    onSaved = { saved = it },
                )

                BridgePage.LOGS -> LogsSubpage(events = status.events)
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun OverviewPage(
    status: BridgeStatusSnapshot,
    saved: BridgeSettings,
    nowMs: Long,
    rootInstalled: Boolean,
    rootOutdated: Boolean,
    localAdbPortText: String,
    client: BridgeTunnelClient,
    onOpenPairing: () -> Unit,
    onNavigate: (BridgePage) -> Unit,
    onFeedback: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()

    // 1. Compact Miuix Status Hero Card
    MiuixCard {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(11.dp)
                            .clip(CircleShape)
                            .background(phaseColor(status.phase)),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = phaseLabel(status.phase, status.reconnectAttempt),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val subtitle = when (status.phase) {
                            ConnectionPhase.CONNECTED -> {
                                val pc = status.pcName.ifBlank { saved.pcNameHint.ifBlank { status.pcHost } }
                                val via = status.pcHost.takeIf { it.isNotBlank() && it != pc }?.let { " ($it)" }.orEmpty()
                                "$pc$via · 127.0.0.1:${status.pcLocalAdbPort}"
                            }
                            ConnectionPhase.CONNECTING, ConnectionPhase.RECONNECTING ->
                                "${status.pcHost}:${status.tunnelPort}"
                            else ->
                                if (saved.isConfigured) {
                                    val extra = if (saved.effectiveHosts.size > 1) " (+${saved.effectiveHosts.size - 1} 备用)" else ""
                                    "目标 ${saved.pcHost}:${saved.tunnelPort}$extra"
                                } else "请点击下方「配对新电脑」导入配对码"
                        }
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                MiuixStatusBadge(
                    label = when (status.pcAdbState) {
                        "device" -> "ADB 已连接"
                        "unauthorized" -> "ADB 待授权"
                        "offline" -> "ADB 离线"
                        else -> "ADB 待检测"
                    },
                    positive = status.pcAdbState == "device",
                    danger = status.pcAdbState == "unauthorized" || status.pcAdbState == "offline",
                )
            }

            // Compact inline telemetry strip
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.55f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val rtt = status.rttMs?.let { "${it} ms" } ?: "--"
                        val dur = status.connectedSinceMs?.let {
                            formatDuration(((nowMs - it) / 1000L).coerceAtLeast(0L))
                        } ?: "--"
                        Text(
                            text = "延迟 $rtt · 在线 $dur · ${status.activeStreams}/${status.totalStreams} 流",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = when (status.runtimeMode) {
                                RuntimeMode.ROOT_DAEMON -> "Root 守护"
                                RuntimeMode.HOST_KEEP_ALIVE -> "宿主保活"
                                RuntimeMode.IN_PROCESS -> "应用内"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "流量 ↑ ${formatBytes(status.bytesUp)} · ↓ ${formatBytes(status.bytesDown)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val localLabel = when (status.localAdbProbe) {
                            LocalAdbProbeState.REACHABLE -> "本地 ADB:${status.phoneLocalAdbPort} 可达"
                            LocalAdbProbeState.UNREACHABLE -> "本地 ADB:${status.phoneLocalAdbPort} 未开启"
                            LocalAdbProbeState.UNKNOWN -> "本地 ADB 未检测"
                        }
                        val localColor = when (status.localAdbProbe) {
                            LocalAdbProbeState.REACHABLE -> Color(0xFF16A34A)
                            LocalAdbProbeState.UNREACHABLE -> Color(0xFFD97706)
                            LocalAdbProbeState.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        Text(
                            text = localLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = localColor,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }

            status.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = err,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val active = status.phase == ConnectionPhase.CONNECTED ||
                    status.phase == ConnectionPhase.CONNECTING ||
                    status.phase == ConnectionPhase.RECONNECTING
                if (active) {
                    OutlinedButton(
                        onClick = { client.disconnect() },
                        modifier = Modifier.weight(1f),
                    ) { Text("断开", maxLines = 1, softWrap = false) }
                    Button(
                        onClick = { client.connect() },
                        modifier = Modifier.weight(1f),
                    ) { Text("重连", maxLines = 1, softWrap = false) }
                } else {
                    Button(
                        onClick = { client.connect() },
                        enabled = saved.isConfigured,
                        modifier = Modifier.weight(1f),
                    ) { Text("连接电脑", maxLines = 1, softWrap = false) }
                }
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            val port = localAdbPortText.toIntOrNull() ?: saved.localAdbPort
                            val ok = client.probeLocalAdb(port)
                            onFeedback(
                                if (ok) "本地 ADB 127.0.0.1:$port 正常监听中"
                                else "本地 ADB 127.0.0.1:$port 未监听（可点下方按钮或进「后台运行」扫描端口）",
                                !ok,
                            )
                        }
                    },
                ) { Text("探测", maxLines = 1, softWrap = false) }
            }

            if (status.localAdbProbe == LocalAdbProbeState.UNREACHABLE) {
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            val port = localAdbPortText.toIntOrNull() ?: saved.localAdbPort
                            val (ok, msg) = client.enableLocalAdbViaRoot(port)
                            onFeedback(msg, !ok)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("开启本地 ADB ${localAdbPortText.ifBlank { "5555" }} (Root)", maxLines = 1, softWrap = false)
                }
            }
        }
    }

    // 2. Group: Connection
    MiuixSectionTitle("连接")
    MiuixCard {
        val activeName = saved.pcNameHint.ifBlank { saved.pcHost.ifBlank { "未配置" } }
        val hostCount = saved.effectiveHosts.size
        val profileSummary = when {
            saved.profiles.isEmpty() && hostCount == 0 -> "尚未保存任何电脑，请先配对"
            status.phase == ConnectionPhase.CONNECTED && status.pcHost.isNotBlank() ->
                "$activeName · 当前命中 ${status.pcHost}"
            else -> "$activeName · $hostCount 个候选地址"
        }
        MiuixArrowRow(
            title = "已保存的电脑与地址",
            summary = profileSummary,
            valueText = if (saved.profiles.isNotEmpty()) "${saved.profiles.size} 台" else null,
            onClick = { onNavigate(BridgePage.PROFILES) },
        )
        MiuixDivider()
        MiuixArrowRow(
            title = "配对新电脑",
            summary = "粘贴电脑端 TBRIDGE1: 配对码（同电脑自动合并多地址）",
            onClick = onOpenPairing,
        )
        MiuixDivider()
        MiuixArrowRow(
            title = "手动连接配置",
            summary = "隧道端口 ${saved.tunnelPort} · 手机 ADB ${saved.localAdbPort} · ${saved.deviceName}",
            onClick = { onNavigate(BridgePage.MANUAL_CONFIG) },
        )
    }

    // 3. Group: Background & Security
    MiuixSectionTitle("后台与安全")
    MiuixCard {
        val bgSummary = when {
            rootInstalled && rootOutdated -> "守护版本落后于当前插件，请进入更新"
            status.runtimeMode == RuntimeMode.ROOT_DAEMON -> "Root 系统级守护运行中 (PID ${status.pid})"
            status.runtimeMode == RuntimeMode.HOST_KEEP_ALIVE -> "宿主前台保活 · 电池/mDNS 设置"
            else -> "配置 Root 开机守护、前台保活与 mDNS 扫描"
        }
        MiuixArrowRow(
            title = "后台运行与守护",
            summary = bgSummary,
            valueText = when {
                rootInstalled && rootOutdated -> "待更新"
                status.runtimeMode == RuntimeMode.ROOT_DAEMON -> "Root"
                status.runtimeMode == RuntimeMode.HOST_KEEP_ALIVE -> "前台"
                else -> null
            },
            valueColor = if (rootInstalled && rootOutdated) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
            onClick = { onNavigate(BridgePage.BACKGROUND) },
        )
        MiuixDivider()
        val unlockValue = when {
            !saved.allowRemoteUnlock -> "已关闭"
            saved.hasUnlockCredential -> if (status.runtimeMode == RuntimeMode.ROOT_DAEMON) "Root 本地" else "ADB 转发"
            else -> "未设置"
        }
        val unlockSummary = when {
            !saved.allowRemoteUnlock -> "已拒绝电脑远程解锁请求"
            saved.hasUnlockCredential && saved.autoUnlockOnConnect -> "已保存锁屏密码 · 隧道连上时自动解锁"
            saved.hasUnlockCredential -> "已保存锁屏密码 · 仅手动或脚本触发解锁"
            else -> "录入锁屏 PIN / 密码后支持电脑端一键或自动解锁"
        }
        MiuixArrowRow(
            title = "远程锁屏解锁",
            summary = unlockSummary,
            valueText = unlockValue,
            valueColor = if (saved.allowRemoteUnlock && saved.hasUnlockCredential) Color(0xFF16A34A)
            else MaterialTheme.colorScheme.onSurfaceVariant,
            onClick = { onNavigate(BridgePage.UNLOCK) },
        )
    }

    // 4. Group: Diagnostics
    MiuixSectionTitle("诊断")
    MiuixCard {
        val latest = status.events.lastOrNull()
        MiuixArrowRow(
            title = "实时连接日志",
            summary = latest?.let { "${it.time}  ${it.message}" } ?: "暂无连接事件记录",
            valueText = "${status.events.size} 条",
            onClick = { onNavigate(BridgePage.LOGS) },
        )
    }
}

@Composable
private fun SavedProfilesSubpage(
    saved: BridgeSettings,
    connectedHost: String?,
    configStore: BridgeConfigStore,
    client: BridgeTunnelClient,
    onUpdated: (BridgeSettings, String?, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var newHostInput by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }

    fun runChange(successMessage: String, block: () -> BridgeSettings) {
        if (working) return
        working = true
        scope.launch {
            try {
                val updated = withContext(Dispatchers.IO) { block() }
                client.configChanged().join()
                val err = client.status.value.lastError
                onUpdated(updated, err ?: successMessage, err != null)
            } catch (e: Exception) {
                onUpdated(saved, e.message ?: "操作失败", true)
            } finally {
                working = false
            }
        }
    }

    if (saved.profiles.isEmpty() && saved.effectiveHosts.isEmpty()) {
        MiuixCard {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("暂无已保存的电脑", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    "返回概览页点击「配对新电脑」，粘贴电脑端 TBRIDGE1: 配对码即可添加。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }

    if (saved.profiles.isNotEmpty()) {
        MiuixSectionTitle("已保存的电脑 (${saved.profiles.size})")
        MiuixCard {
            saved.profiles.forEachIndexed { index, profile ->
                if (index > 0) MiuixDivider()
                val isActive = profile.id == saved.activeProfileId
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                profile.displayName,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (isActive) {
                                MiuixStatusBadge(label = "当前", positive = true)
                            }
                        }
                        Text(
                            profile.hosts.joinToString(" / ") + " :${profile.tunnelPort}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (!isActive) {
                        TextButton(
                            enabled = !working,
                            onClick = {
                                runChange("已切换到 ${profile.displayName}") {
                                    configStore.selectProfile(profile.id)
                                }
                            },
                        ) { Text("切换") }
                    }
                    TextButton(
                        enabled = !working,
                        onClick = {
                            runChange("已删除 ${profile.displayName}") {
                                configStore.deleteProfile(profile.id)
                            }
                        },
                    ) { Text("删除", color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }

    if (saved.effectiveHosts.isNotEmpty()) {
        MiuixSectionTitle("当前电脑候选地址（首选断连自动切换）")
        MiuixCard {
            saved.effectiveHosts.forEachIndexed { idx, host ->
                if (idx > 0) MiuixDivider()
                val isLive = connectedHost == host
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    MiuixStatusBadge(
                        label = if (idx == 0) "主" else "备$idx",
                        positive = isLive || idx == 0,
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            host,
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (isLive) {
                            Text(
                                "当前已命中连接",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF16A34A),
                            )
                        }
                    }
                    if (idx > 0) {
                        TextButton(
                            enabled = !working,
                            onClick = {
                                runChange("已设 $host 为首选地址") {
                                    configStore.promoteHostInActive(host)
                                }
                            },
                        ) { Text("首选") }
                    }
                    if (saved.effectiveHosts.size > 1) {
                        TextButton(
                            enabled = !working,
                            onClick = {
                                runChange("已移除地址 $host") {
                                    configStore.removeHostFromActive(host)
                                }
                            },
                        ) { Text("移除") }
                    }
                }
            }
            MiuixDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = newHostInput,
                    onValueChange = { newHostInput = it },
                    enabled = !working,
                    placeholder = { Text("输入备用 IP（如 192.168.8.100）") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    enabled = !working && newHostInput.isNotBlank(),
                    onClick = {
                        val candidate = newHostInput.trim()
                        newHostInput = ""
                        runChange("已添加备用地址 $candidate") {
                            configStore.addHostToActive(candidate)
                        }
                    },
                ) { Text("添加") }
            }
        }
        MiuixHintText("提示：单地址超时 4 秒后会自动以 300ms 间隔切换至下一个备用地址，熄屏时也由 Root 守护自动完成。")
    }
}

@Composable
private fun ManualConfigSubpage(
    saved: BridgeSettings,
    pcHost: String,
    onPcHostChange: (String) -> Unit,
    tunnelPortText: String,
    onTunnelPortChange: (String) -> Unit,
    localAdbPortText: String,
    onLocalAdbPortChange: (String) -> Unit,
    deviceName: String,
    onDeviceNameChange: (String) -> Unit,
    tokenInput: String,
    onTokenChange: (String) -> Unit,
    tokenVisible: Boolean,
    onToggleTokenVisible: () -> Unit,
    certShaInput: String,
    onCertShaChange: (String) -> Unit,
    autoConnect: Boolean,
    onAutoConnectChange: (Boolean) -> Unit,
    onSave: () -> Unit,
) {
    MiuixSectionTitle("连接参数")
    MiuixCard {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedTextField(
                value = pcHost,
                onValueChange = onPcHostChange,
                label = { Text("首选电脑 IP / Tailscale 地址") },
                placeholder = { Text("例如 100.64.0.10 或 192.168.1.100") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = tunnelPortText,
                    onValueChange = onTunnelPortChange,
                    label = { Text("隧道端口") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = localAdbPortText,
                    onValueChange = onLocalAdbPortChange,
                    label = { Text("手机 ADB 端口") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
            OutlinedTextField(
                value = deviceName,
                onValueChange = onDeviceNameChange,
                label = { Text("设备显示名") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = tokenInput,
                onValueChange = onTokenChange,
                label = {
                    Text(if (saved.hasToken) "配对令牌（已加密保存，留空保持不变）" else "配对令牌")
                },
                singleLine = true,
                visualTransformation = if (tokenVisible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = onToggleTokenVisible) {
                        Text(if (tokenVisible) "隐藏" else "显示")
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = certShaInput,
                onValueChange = onCertShaChange,
                label = { Text("电脑证书 SHA-256 指纹（防中间人攻击）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        MiuixDivider()
        MiuixSwitchRow(
            title = "启动 Theta 时自动连接",
            summary = "进入 Theta 即自动建立反向隧道并保活重连",
            checked = autoConnect,
            onCheckedChange = onAutoConnectChange,
        )
    }
    Button(
        onClick = onSave,
        modifier = Modifier.fillMaxWidth(),
    ) { Text("保存配置") }
}

@Composable
private fun BackgroundSubpage(
    status: BridgeStatusSnapshot,
    saved: BridgeSettings,
    rootAvailable: Boolean?,
    rootInstalled: Boolean,
    rootOutdated: Boolean,
    batteryUnrestricted: Boolean,
    keepAlive: Boolean,
    busy: Boolean,
    scanning: Boolean,
    discovered: List<AdbMdnsService>,
    onInstallDaemon: () -> Unit,
    onStopDaemon: () -> Unit,
    onUninstallDaemon: () -> Unit,
    onToggleKeepAlive: (Boolean) -> Unit,
    onScanMdns: () -> Unit,
    onApplyMdnsPort: (Int) -> Unit,
    onOpenBattery: () -> Unit,
    onOpenAppSettings: () -> Unit,
) {
    MiuixSectionTitle("Root 系统级开机守护")
    MiuixCard {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    when (rootAvailable) {
                        true -> "Root 可用"
                        false -> "当前无 Root 权限"
                        null -> "正在检测 Root…"
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                )
                MiuixStatusBadge(
                    label = when {
                        status.runtimeMode == RuntimeMode.ROOT_DAEMON -> "运行中 PID ${status.pid}"
                        rootInstalled -> "已安装未运行"
                        else -> "未安装"
                    },
                    positive = status.runtimeMode == RuntimeMode.ROOT_DAEMON,
                )
            }
            if (rootInstalled && rootOutdated) {
                Text(
                    "守护进程版本落后于当前插件，请点击下方「更新并重启守护」",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (rootAvailable == true) {
                Button(
                    onClick = onInstallDaemon,
                    enabled = !busy && saved.isConfigured,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (rootInstalled) "更新并重启守护" else "安装并启用 Root 开机守护")
                }
                if (rootInstalled) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = onStopDaemon,
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                        ) { Text("停止守护") }
                        OutlinedButton(
                            onClick = onUninstallDaemon,
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                        ) { Text("卸载守护", color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
        }
    }

    MiuixSectionTitle("宿主机前台保活（无 Root 适用）")
    MiuixCard {
        MiuixSwitchRow(
            title = "通过前台通知保持连接",
            summary = "Root 守护独立运行；应用内连接由 Theta 宿主展示静音常驻通知防杀后台",
            checked = keepAlive,
            onCheckedChange = onToggleKeepAlive,
        )
        MiuixDivider()
        MiuixArrowRow(
            title = "电池优化设置",
            summary = if (batteryUnrestricted) "已设为无限制" else "当前受省电策略限制，建议设为无限制",
            valueText = if (batteryUnrestricted) "已优化" else "去设置",
            onClick = onOpenBattery,
        )
        MiuixDivider()
        MiuixArrowRow(
            title = "通知与自启动设置",
            summary = "允许常驻通知与后台自启动",
            onClick = onOpenAppSettings,
        )
    }

    MiuixSectionTitle("无线调试端口发现 (mDNS)")
    MiuixCard {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = onScanMdns,
                enabled = !scanning,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (scanning) "正在扫描（约 5 秒）…" else "扫描本机无线调试端口")
            }
            discovered.forEach { service ->
                MiuixDivider(insetStart = 0.dp)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(service.serviceName, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "${service.host}:${service.port} · ${if (service.isLocal) "本机" else "其他设备"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(
                        enabled = service.isLocal,
                        onClick = { onApplyMdnsPort(service.port) },
                    ) { Text("应用端口") }
                }
            }
        }
    }
}

@Composable
private fun UnlockSubpage(
    saved: BridgeSettings,
    rootMode: Boolean,
    configStore: BridgeConfigStore,
    client: BridgeTunnelClient,
    onSaved: (BridgeSettings) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var input by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    var updating by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun update(clearField: Boolean = false, change: () -> Unit) {
        if (updating) return
        updating = true
        error = null
        scope.launch {
            try {
                val settings = withContext(Dispatchers.IO) {
                    change()
                    configStore.load()
                }
                client.configChanged().join()
                val syncError = client.status.value.lastError
                if (clearField) {
                    input = ""
                    visible = false
                }
                onSaved(settings)
                if (!syncError.isNullOrBlank()) error = syncError
            } catch (_: IllegalArgumentException) {
                error = "锁屏密码需为 1–64 个可打印 ASCII 字符（含空格）"
            } catch (_: Exception) {
                error = "无法更新锁屏设置"
            } finally {
                updating = false
            }
        }
    }

    MiuixSectionTitle("锁屏凭据（仅在手机端录入，保存后不回显）")
    MiuixCard {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (rootMode) "Root 本地解锁模式" else "宿主 TLS 转发模式",
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                )
                MiuixStatusBadge(
                    label = if (saved.hasUnlockCredential) "已保存密码" else "未设置",
                    positive = saved.hasUnlockCredential,
                )
            }
            Text(
                if (rootMode) "密码仅存放在本机 chmod 600 私有配置中，由 Root 守护本地直接解锁，全程不出手机。"
                else "密码加密保存在 Theta Keystore 中；解锁时仅经 TLS 1.3 加密隧道传给已鉴权电脑内存执行后立即丢弃，绝不落盘。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = input,
                onValueChange = { input = it; error = null },
                enabled = !updating,
                placeholder = { Text("输入锁屏 PIN 或 ASCII 密码") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = { visible = !visible }) { Text(if (visible) "隐藏" else "显示") }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            error?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = { update(clearField = true) { configStore.saveUnlockCredential(input) } },
                    enabled = !updating && input.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                ) { Text("保存密码") }
                OutlinedButton(
                    onClick = { update(clearField = true) { configStore.clearUnlockCredential() } },
                    enabled = !updating && saved.hasUnlockCredential,
                    modifier = Modifier.weight(1f),
                ) { Text("清除密码") }
            }
        }
    }

    MiuixSectionTitle("触发策略")
    MiuixCard {
        MiuixSwitchRow(
            title = "允许电脑远程解锁",
            summary = "关闭后将拒绝电脑面板与脚本发起的一切锁屏/解锁请求",
            checked = saved.allowRemoteUnlock,
            enabled = !updating,
            onCheckedChange = { enabled -> update { configStore.setAllowRemoteUnlock(enabled) } },
        )
        MiuixDivider()
        MiuixSwitchRow(
            title = "隧道连上时自动解锁",
            summary = "默认关闭；切网重连时会自动亮屏解锁，仅建议无人值守场景开启",
            checked = saved.autoUnlockOnConnect,
            enabled = !updating,
            onCheckedChange = { enabled -> update { configStore.setAutoUnlockOnConnect(enabled) } },
        )
    }
}

@Composable
private fun LogsSubpage(events: List<BridgeLogEvent>) {
    MiuixSectionTitle("最近连接事件 (${events.size})")
    MiuixCard {
        if (events.isEmpty()) {
            Text(
                text = "暂无连接记录",
                modifier = Modifier.padding(16.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            events.asReversed().forEachIndexed { idx, ev ->
                if (idx > 0) MiuixDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = ev.time,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = ev.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (ev.isError) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

private fun phaseColor(phase: ConnectionPhase): Color = when (phase) {
    ConnectionPhase.CONNECTED -> Color(0xFF22C55E)
    ConnectionPhase.CONNECTING, ConnectionPhase.RECONNECTING -> Color(0xFFF59E0B)
    ConnectionPhase.AUTH_FAILED -> Color(0xFFEF4444)
    ConnectionPhase.DISCONNECTED -> Color(0xFF94A3B8)
}

private fun phaseLabel(phase: ConnectionPhase, attempt: Int): String = when (phase) {
    ConnectionPhase.CONNECTED -> "已连接电脑"
    ConnectionPhase.CONNECTING -> "正在建立加密隧道…"
    ConnectionPhase.RECONNECTING -> "重连中 · 第 $attempt 次"
    ConnectionPhase.AUTH_FAILED -> "认证或指纹校验失败"
    ConnectionPhase.DISCONNECTED -> "未连接"
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
}

private fun formatDuration(sec: Long): String {
    val h = sec / 3600L
    val m = (sec % 3600L) / 60L
    val s = sec % 60L
    return buildString {
        if (h > 0) append("${h}h ")
        if (m > 0 || h > 0) append("${m}m ")
        append("${s}s")
    }
}
