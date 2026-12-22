package io.github.bytejuno.theta.plugin.pcbridge

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

import androidx.compose.foundation.background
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
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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

@Composable
internal fun BridgeSettingsScreen(
    configStore: BridgeConfigStore,
    client: BridgeTunnelClient,
    appContext: Context,
) {
    val scope = rememberCoroutineScope()
    val status by client.status.collectAsState()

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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // 1. Live Status Hero Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
        ) {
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
                                .size(12.dp)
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
                                    } else "请先粘贴电脑端配对码"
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

                    val adbBadgeColor = when (status.pcAdbState) {
                        "device" -> MaterialTheme.colorScheme.primary
                        "unauthorized", "offline" -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = adbBadgeColor.copy(alpha = 0.14f),
                    ) {
                        Text(
                            text = when (status.pcAdbState) {
                                "device" -> "ADB 已连接"
                                "unauthorized" -> "ADB 待授权"
                                "offline" -> "ADB 离线"
                                else -> "ADB 待检测"
                            },
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = adbBadgeColor,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }

                Surface(shape = RoundedCornerShape(999.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                    Text(
                        when (status.runtimeMode) {
                            RuntimeMode.ROOT_DAEMON -> "Root 系统级守护"
                            RuntimeMode.HOST_KEEP_ALIVE -> "宿主前台保活"
                            RuntimeMode.IN_PROCESS -> "应用内运行"
                        },
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }

                // Telemetry metrics row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    MetricChip(
                        label = "心跳延迟",
                        value = status.rttMs?.let { "${it} ms" } ?: "--",
                        modifier = Modifier.weight(1f),
                    )
                    MetricChip(
                        label = "在线时长",
                        value = status.connectedSinceMs?.let {
                            formatDuration(((nowMs - it) / 1000L).coerceAtLeast(0L))
                        } ?: "--",
                        modifier = Modifier.weight(1f),
                    )
                    MetricChip(
                        label = "活跃流",
                        value = "${status.activeStreams} / ${status.totalStreams}",
                        modifier = Modifier.weight(1f),
                    )
                }

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),

                ) {
                    Text(
                        text = "流量 ↑ ${formatBytes(status.bytesUp)} · ↓ ${formatBytes(status.bytesDown)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val localLabel = when (status.localAdbProbe) {
                        LocalAdbProbeState.REACHABLE -> "本地 ADB(${status.phoneLocalAdbPort}) 可达"
                        LocalAdbProbeState.UNREACHABLE -> "本地 ADB(${status.phoneLocalAdbPort}) 未开启"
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

                status.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = err,
                            modifier = Modifier.padding(10.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val active = status.phase == ConnectionPhase.CONNECTED ||
                        status.phase == ConnectionPhase.CONNECTING ||
                        status.phase == ConnectionPhase.RECONNECTING
                    if (active) {
                        OutlinedButton(
                            onClick = { client.disconnect() },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("断开", maxLines = 1, softWrap = false)
                        }
                        Button(
                            onClick = { client.connect() },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("重连", maxLines = 1, softWrap = false)
                        }
                    } else {
                        Button(
                            onClick = { client.connect() },
                            enabled = saved.isConfigured,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("连接电脑", maxLines = 1, softWrap = false)
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                val port = localAdbPortText.toIntOrNull() ?: saved.localAdbPort
                                val ok = client.probeLocalAdb(port)
                                showFeedback(
                                    if (ok) "本地 ADB 127.0.0.1:$port 正常监听中"
                                    else "本地 ADB 127.0.0.1:$port 未监听（可点下方「开启 5555 (Root)」一键拉起）",
                                    isError = !ok,
                                )
                            }
                        },
                    ) {
                        Text("探测 ADB", maxLines = 1, softWrap = false)
                    }
                }

                if (status.localAdbProbe == LocalAdbProbeState.UNREACHABLE) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                val port = localAdbPortText.toIntOrNull() ?: saved.localAdbPort
                                val (ok, msg) = client.enableLocalAdbViaRoot(port)
                                showFeedback(msg, isError = !ok)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("开启本地 ADB ${localAdbPortText.ifBlank { "5555" }} (Root)", maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        // 1.5 Saved Computers & Multi-Host Failover Card
        if (saved.profiles.isNotEmpty() || saved.effectiveHosts.isNotEmpty()) {
            SavedProfilesCard(
                saved = saved,
                connectedHost = if (status.phase == ConnectionPhase.CONNECTED) status.pcHost else null,
                configStore = configStore,
                client = client,
                onUpdated = { updated, message, isError ->
                    syncFields(updated)
                    if (message != null) showFeedback(message, isError)
                },
            )
        }

        // 2. One-Paste Pairing Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "连接新电脑",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "从电脑端状态面板复制配对码，同电脑自动合并多地址，新电脑将自动新增独立配置。",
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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = {
                            scope.launch {
                                try {
                                    val updated = withContext(Dispatchers.IO) {
                                        configStore.applyPairingCode(pairingInput)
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
                        enabled = pairingInput.isNotBlank(),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("配对并连接")
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("后台运行", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text("${when (rootAvailable) { true -> "Root 可用"; false -> "无 Root"; null -> "正在检测 Root…" }} · 电池：${if (batteryUnrestricted) "无限制" else "受优化限制"}")
                if (rootAvailable == true) {
                    Text(when {
                        status.runtimeMode == RuntimeMode.ROOT_DAEMON -> "运行中 (PID ${status.pid})"
                        rootInstalled -> "已安装未运行"
                        else -> "未安装"
                    })
                    if (rootInstalled && rootOutdated) {
                        Text(
                            "守护进程版本落后于当前插件，请点击「更新并重启守护」",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    Button(onClick = {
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
                    }, enabled = !busy && saved.isConfigured, modifier = Modifier.fillMaxWidth()) {
                        Text(if (rootInstalled) "更新并重启守护" else "安装并启用 Root 开机守护")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { scope.launch { busy = true; try { client.stopDaemon().join(); client.refreshStatus() } finally { busy = false } } },
                            enabled = !busy && rootInstalled) { Text("停止守护") }
                        OutlinedButton(onClick = { scope.launch {
                            busy = true
                            try {
                                client.stopDaemon(uninstall = true).join()
                                rootInstalled = withContext(Dispatchers.IO) { client.rootController?.isInstalled() == true }
                                rootOutdated = false
                                showFeedback(if (rootInstalled) "卸载失败：${client.status.value.lastError.orEmpty()}" else "Root 守护已卸载", rootInstalled)
                            } finally { busy = false }
                        } }, enabled = !busy && rootInstalled) { Text("卸载守护") }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("通过前台通知保持连接", modifier = Modifier.weight(1f))
                    Switch(checked = keepAlive, onCheckedChange = { enabled ->
                        keepAlive = enabled
                        scope.launch { client.setKeepAlive(enabled).join(); saved = configStore.load() }
                    })
                }
                Text("Root 守护独立运行；应用内连接由支持保活的 Theta 宿主显示前台通知。旧版宿主请同时设置电池无限制。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(onClick = {
                    scope.launch {
                        scanning = true; discovered = emptyList()
                        try {
                            discovered = AdbMdnsDiscovery(appContext).discover()
                            showFeedback(if (discovered.isEmpty()) "未发现无线调试服务，请开启本机无线调试并连接 Wi-Fi" else "发现 ${discovered.size} 个服务，可应用本机端口")
                        } catch (e: Exception) { showFeedback(e.message ?: "扫描失败", true) }
                        finally { scanning = false }
                    }
                }, enabled = !scanning, modifier = Modifier.fillMaxWidth()) {
                    Text(if (scanning) "正在扫描（约 5 秒）…" else "扫描无线调试端口 (mDNS)")
                }
                discovered.forEach { service ->
                    TextButton(onClick = {
                        scope.launch {
                            configStore.setLocalAdbPort(service.port)
                            localAdbPortText = service.port.toString(); saved = configStore.load()
                            client.configChanged().join()
                            showFeedback(client.status.value.lastError ?: "已保存本机无线调试端口 ${service.port}", client.status.value.lastError != null)
                        }
                    }, enabled = service.isLocal) {
                        Text("${service.serviceName} · ${service.host}:${service.port} · ${if (service.isLocal) "应用端口" else "其他设备"}")
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { openSystemSettings(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) }) { Text("电池无限制") }
                    TextButton(onClick = { openSystemSettings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, true) }) { Text("通知 / 自启动设置") }
                }
            }
        }

        // 3. Feedback Banner
        feedbackMessage?.let { msg ->
            Surface(
                color = if (feedbackIsError) MaterialTheme.colorScheme.errorContainer
                else MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = msg,
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (feedbackIsError) MaterialTheme.colorScheme.onErrorContainer
                    else MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
        }

        // 4. Manual Configuration Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "连接配置",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                OutlinedTextField(
                    value = pcHost,
                    onValueChange = { pcHost = it },
                    label = { Text("电脑 IP / Tailscale 地址") },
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
                        onValueChange = { tunnelPortText = it.filter(Char::isDigit) },
                        label = { Text("隧道端口") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = localAdbPortText,
                        onValueChange = { localAdbPortText = it.filter(Char::isDigit) },
                        label = { Text("手机 ADB 端口") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                OutlinedTextField(
                    value = deviceName,
                    onValueChange = { deviceName = it },
                    label = { Text("设备显示名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = tokenInput,
                    onValueChange = { tokenInput = it },
                    label = {
                        Text(if (saved.hasToken) "配对令牌（已加密保存，留空保持不变）" else "配对令牌")
                    },
                    singleLine = true,
                    visualTransformation = if (tokenVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(onClick = { tokenVisible = !tokenVisible }) {
                            Text(if (tokenVisible) "隐藏" else "显示")
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = certShaInput,
                    onValueChange = { certShaInput = it },
                    label = { Text("电脑证书 SHA-256 指纹（防中间人攻击）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("启动 Theta 时自动连接", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "开启后进入 Theta 即自动建立反向隧道并保活重连",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = autoConnect, onCheckedChange = { autoConnect = it })
                }

                Button(
                    onClick = {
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
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("保存配置")
                }
            }
        }

        UnlockSettingsCard(
            saved = saved,
            rootMode = status.runtimeMode == RuntimeMode.ROOT_DAEMON,
            configStore = configStore,
            client = client,
            onSaved = { saved = it },
        )

        // 5. Live Connection Event Log
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "实时连接日志 (${status.events.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (status.events.isEmpty()) {
                    Text(
                        text = "暂无连接记录",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    status.events.asReversed().forEachIndexed { idx, ev ->
                        if (idx > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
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

        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun SavedProfilesCard(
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

    Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "已保存的电脑 (${saved.profiles.size.coerceAtLeast(1)})",
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (saved.effectiveHosts.size > 1) {
                    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
                        Text(
                            "自动容灾 · ${saved.effectiveHosts.size} 地址",
                            Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }

            if (saved.profiles.size > 1) {
                saved.profiles.forEach { profile ->
                    val isActive = profile.id == saved.activeProfileId
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (isActive) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    profile.displayName + if (isActive) " · 当前" else "",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    profile.hosts.joinToString(" / ") + " :${profile.tunnelPort}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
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
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            }

            Text(
                "当前电脑候选地址（首选断连时自动按顺序切换）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            saved.effectiveHosts.forEachIndexed { idx, host ->
                val isLive = connectedHost == host
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            if (idx == 0) "主" else "备$idx",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isLive) Color(0xFF16A34A) else MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            host + if (isLive) " · 已命中" else "",
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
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
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = newHostInput,
                    onValueChange = { newHostInput = it },
                    enabled = !working,
                    placeholder = { Text("添加备用 IP（如 192.168.8.100）") },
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
    }
}

@Composable
private fun UnlockSettingsCard(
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

    Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("远程解锁设置", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
                    Text(if (saved.hasUnlockCredential) "已保存锁屏密码" else "未设置",
                        Modifier.padding(horizontal = 10.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium)
                }
            }
            Text(
                if (rootMode) "Root 守护：密码仅留本机本地解锁" else "宿主模式：解锁时经 TLS 加密隧道交由电脑 ADB 执行，不落盘",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = input,
                onValueChange = { input = it; error = null },
                enabled = !updating,
                placeholder = { Text("输入锁屏 PIN 或密码（保存后不回显）") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = { visible = !visible }) { Text(if (visible) "隐藏" else "显示") }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = { update(clearField = true) { configStore.saveUnlockCredential(input) } },
                    enabled = !updating && input.isNotEmpty(), modifier = Modifier.weight(1f),
                ) { Text("保存密码") }
                OutlinedButton(
                    onClick = { update(clearField = true) { configStore.clearUnlockCredential() } },
                    enabled = !updating && saved.hasUnlockCredential, modifier = Modifier.weight(1f),
                ) { Text("清除密码") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("允许电脑远程解锁", Modifier.weight(1f))
                Switch(checked = saved.allowRemoteUnlock, enabled = !updating,
                    onCheckedChange = { enabled -> update { configStore.setAllowRemoteUnlock(enabled) } })
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("隧道连上时自动解锁")
                    Text("默认关闭；切网重连时会自动亮屏解锁，仅建议无人值守场景开启",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = saved.autoUnlockOnConnect, enabled = !updating,
                    onCheckedChange = { enabled -> update { configStore.setAutoUnlockOnConnect(enabled) } })
            }
        }
    }
}

@Composable
private fun MetricChip(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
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
