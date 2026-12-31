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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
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
import io.github.bytejuno.thetacore.sdk.ui.ThetaDialog
import io.github.bytejuno.thetacore.sdk.ui.ThetaPrimaryButton
import io.github.bytejuno.thetacore.sdk.ui.ThetaSecondaryButton
import io.github.bytejuno.thetacore.sdk.ui.ThetaSettingsPage
import io.github.bytejuno.thetacore.sdk.ui.ThetaTextField
import io.github.bytejuno.thetacore.sdk.ui.ThetaUi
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
    val isZh = BridgeL10n.isChineseUi()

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
        }.onFailure { showFeedback(it.message ?: BridgeL10n.tr("无法打开系统设置", "Unable to open system settings", appContext), true) }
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

    val tokens = ThetaUi.tokens
    val pairing = remember {
        // Older hosts still provide the manual connection form.
        try { io.github.bytejuno.thetacore.sdk.ui.LocalThetaPairing }
        catch (_: NoClassDefFoundError) { null }
    }?.current
    var pairingBusy by remember { mutableStateOf(false) }
    fun connectPair(raw: String) {
        if (pairingBusy) return
        pairingBusy = true
        scope.launch {
            try {
                val updated = withContext(Dispatchers.IO) {
                    configStore.applyPairingCode(raw)
                }
                syncFields(updated)
                currentPage = BridgePage.OVERVIEW
                client.configChanged().join()
                pairingInput = ""
                val hostSummary = if (updated.effectiveHosts.size > 1) {
                    BridgeL10n.tr(
                        "${updated.pcHost} 等 ${updated.effectiveHosts.size} 个地址",
                        "${updated.pcHost} (+${updated.effectiveHosts.size - 1} more)",
                        appContext,
                    )
                } else "${updated.pcHost}:${updated.tunnelPort}"
                showFeedback(
                    BridgeL10n.tr(
                        "配对成功，正在连接 $hostSummary",
                        "Paired. Connecting to $hostSummary",
                        appContext,
                    ),
                )
                val after = client.status.value
                if (after.runtimeMode != RuntimeMode.ROOT_DAEMON && after.phase == ConnectionPhase.DISCONNECTED) {
                    client.connect()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                showFeedback(BridgeL10n.tr("配对失败，请检查配对码", "Pairing failed. Check the code.", appContext), isError = true)
            } finally {
                pairingBusy = false
            }
        }
    }
    if (showPairingDialog) {
        ThetaDialog(
            title = bridgeUiTr("配对新电脑", "Pair new PC"),
            onDismissRequest = { showPairingDialog = false },
            confirmLabel = bridgeUiTr("导入并连接", "Import & connect"),
            confirmEnabled = pairingInput.isNotBlank(),
            onConfirm = {
                val raw = pairingInput
                showPairingDialog = false
                connectPair(raw)
            },
            dismissLabel = bridgeUiTr("取消", "Cancel"),
            onDismiss = { showPairingDialog = false },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    bridgeUiTr(
                        "从电脑端状态面板复制配对码，同电脑自动合并多地址，新电脑将自动新增独立配置。",
                        "Copy the pairing code from the PC dashboard. Addresses for the same PC merge automatically; new PCs create a separate profile.",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.onSurfaceVariant,
                )
                ThetaTextField(
                    value = pairingInput,
                    onValueChange = { pairingInput = it },
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    label = { Text(bridgeUiTr("粘贴配对码", "Paste pairing code")) },
                    placeholder = { Text("TBRIDGE1:...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    @Composable
    fun WirelessSetup() {
        WirelessPortCard(
            scanning = scanning,
            discovered = discovered,
            onScanMdns = {
                scope.launch {
                    scanning = true
                    discovered = emptyList()
                    try {
                        discovered = AdbMdnsDiscovery(appContext).discover()
                        showFeedback(
                            if (discovered.isEmpty()) {
                                BridgeL10n.tr(
                                    "未发现无线调试服务，请开启本机无线调试并连接 Wi-Fi",
                                    "No Wireless Debugging service found. Enable Wireless Debugging and connect to Wi-Fi",
                                    appContext,
                                )
                            } else {
                                BridgeL10n.tr(
                                    "发现 ${discovered.size} 个服务，可点击应用本机端口",
                                    "Found ${discovered.size} service(s). Tap to apply the local port",
                                    appContext,
                                )
                            },
                        )
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        showFeedback(e.message ?: BridgeL10n.tr("扫描失败", "Scan failed", appContext), true)
                    } finally { scanning = false }
                }
            },
            onApplyMdnsPort = { port ->
                scope.launch {
                    configStore.setLocalAdbPort(port)
                    localAdbPortText = port.toString()
                    saved = configStore.load()
                    client.configChanged().join()
                    showFeedback(
                        client.status.value.lastError ?: BridgeL10n.tr(
                            "已保存本机无线调试端口 $port",
                            "Saved local Wireless Debugging port $port",
                            appContext,
                        ),
                        client.status.value.lastError != null,
                    )
                }
            },
        )
    }

    val hostBack = ThetaUi.onBack
    Crossfade(targetState = currentPage, label = "pc_bridge_page") { page ->
        val pageTitle = when (page) {
            BridgePage.OVERVIEW -> bridgeUiTr("电脑桥接", "PC Bridge")
            BridgePage.PROFILES -> bridgeUiTr("已保存的电脑", "Saved PCs")
            BridgePage.MANUAL_CONFIG -> bridgeUiTr("手动连接配置", "Manual connection")
            BridgePage.BACKGROUND -> bridgeUiTr("后台运行与守护", "Background & daemon")
            BridgePage.UNLOCK -> bridgeUiTr("远程锁屏解锁", "Remote screen unlock")
            BridgePage.LOGS -> bridgeUiTr("实时连接日志", "Live connection log")
        }
        val pageBack: (() -> Unit)? = if (page == BridgePage.OVERVIEW) hostBack else { { currentPage = BridgePage.OVERVIEW } }
        ThetaSettingsPage(
            title = pageTitle,
            onBack = pageBack,
            subtitle = if (page == BridgePage.OVERVIEW && saved.isConfigured) {
                when (status.runtimeMode) {
                    RuntimeMode.ROOT_DAEMON -> bridgeUiTr("Root 守护", "Root daemon")
                    RuntimeMode.HOST_KEEP_ALIVE -> bridgeUiTr("宿主保活", "Host keep-alive")
                    RuntimeMode.IN_PROCESS -> bridgeUiTr("应用内", "In-process")
                }
            } else null,
        ) {
            feedbackMessage?.let { msg ->
                Surface(
                    color = if (feedbackIsError) tokens.errorContainer else tokens.primaryContainer,
                    shape = tokens.cardShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { feedbackMessage = null },
                ) {
                    Text(
                        text = msg,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (feedbackIsError) tokens.onErrorContainer else tokens.onPrimaryContainer,
                    )
                }
            }

            val initialSetup = !saved.isConfigured && status.phase != ConnectionPhase.CONNECTED
            if (pairing != null && ((page == BridgePage.OVERVIEW && initialSetup) || page == BridgePage.PROFILES)) {
                MiuixCard {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(bridgeUiTr("连接电脑", "Connect a PC"), style = MaterialTheme.typography.titleMedium)
                        Text(bridgeUiTr("打开电脑上的桥接面板，选择「显示二维码」。同一电脑的备用地址会自动合并。",
                            "Choose Show QR on the PC dashboard. Backup addresses merge automatically."),
                            style = MaterialTheme.typography.bodySmall, color = tokens.onSurfaceVariant)
                        pairing.Actions(!pairingBusy, { raw ->
                            runCatching {
                                val pc = parsePairingCode(raw)
                                pc.hosts.joinToString("\n") { host -> "$host:${pc.port}" } + "\nSHA-256  " + pc.certSha256
                            }.getOrNull()
                        }, ::connectPair)
                    }
                }
            }
            when (page) {
                BridgePage.OVERVIEW -> OverviewPage(
                    initialSetup = initialSetup,
                    rootAvailable = rootAvailable == true,
                    wirelessSetup = { WirelessSetup() },
                    status = status,
                    saved = saved,
                    nowMs = nowMs,
                    rootInstalled = rootInstalled,
                    rootOutdated = rootOutdated,
                    localAdbPortText = localAdbPortText,
                    client = client,
                    onOpenPairing = if (pairing == null) ({ showPairingDialog = true }) else null,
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
                                val tPort = tunnelPortText.toIntOrNull()
                                    ?: throw IllegalArgumentException(BridgeL10n.tr("隧道端口无效", "Invalid tunnel port", appContext))
                                val aPort = localAdbPortText.toIntOrNull()
                                    ?: throw IllegalArgumentException(BridgeL10n.tr("本地 ADB 端口无效", "Invalid local ADB port", appContext))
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
                                showFeedback(
                                    client.status.value.lastError ?: BridgeL10n.tr("配置已保存", "Settings saved", appContext),
                                    client.status.value.lastError != null,
                                )
                            } catch (e: Exception) {
                                showFeedback(e.message ?: BridgeL10n.tr("保存失败", "Save failed", appContext), isError = true)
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
                    wirelessSetup = { WirelessSetup() },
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
                                showFeedback(
                                    if (ok) BridgeL10n.tr("Root 守护已启用", "Root daemon enabled", appContext)
                                    else client.status.value.lastError ?: BridgeL10n.tr("守护启动失败", "Failed to start daemon", appContext),
                                    !ok,
                                )
                            } finally { busy = false }
                        }
                    },
                    onStopDaemon = {
                        scope.launch {
                            busy = true
                            try {
                                client.stopDaemon().join()
                                client.refreshStatus()
                                showFeedback(BridgeL10n.tr("Root 守护已停止", "Root daemon stopped", appContext))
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
                                showFeedback(
                                    if (rootInstalled) {
                                        BridgeL10n.tr(
                                            "卸载失败：${client.status.value.lastError.orEmpty()}",
                                            "Uninstall failed: ${client.status.value.lastError.orEmpty()}",
                                            appContext,
                                        )
                                    } else {
                                        BridgeL10n.tr("Root 守护已卸载", "Root daemon uninstalled", appContext)
                                    },
                                    rootInstalled,
                                )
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
private fun WirelessPortCard(
    scanning: Boolean,
    discovered: List<AdbMdnsService>,
    onScanMdns: () -> Unit,
    onApplyMdnsPort: (Int) -> Unit,
) {
    MiuixSectionTitle(bridgeUiTr("手机无线调试", "Wireless debugging"))
    MiuixCard {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                bridgeUiTr("使用无线调试时，先在系统中完成配对，再选择本机的连接端口。已使用固定端口可跳过。",
                    "For wireless debugging, pair in Android settings first, then select this device’s connection port. Skip for a fixed port."),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ThetaSecondaryButton(
                onClick = onScanMdns,
                enabled = !scanning,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (scanning) bridgeUiTr("正在扫描（约 5 秒）…", "Scanning (~5s)…") else bridgeUiTr("扫描本机无线调试端口", "Scan local Wireless Debugging port"))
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
                            "${service.host}:${service.port} · ${if (service.isLocal) bridgeUiTr("本机", "This device") else bridgeUiTr("其他设备", "Other device")}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(
                        enabled = service.isLocal,
                        onClick = { onApplyMdnsPort(service.port) },
                    ) { Text(bridgeUiTr("应用端口", "Use port")) }
                }
            }
        }
    }
}

@Composable
private fun OverviewPage(
    initialSetup: Boolean,
    rootAvailable: Boolean,
    wirelessSetup: @Composable () -> Unit,
    status: BridgeStatusSnapshot,
    saved: BridgeSettings,
    nowMs: Long,
    rootInstalled: Boolean,
    rootOutdated: Boolean,
    localAdbPortText: String,
    client: BridgeTunnelClient,
    onOpenPairing: (() -> Unit)?,
    onNavigate: (BridgePage) -> Unit,
    onFeedback: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val isZh = BridgeL10n.isChineseUi()
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    if (!initialSetup) MiuixCard {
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
                                    val extra = if (saved.effectiveHosts.size > 1) {
                                        if (isZh) " (+${saved.effectiveHosts.size - 1} 备用)" else " (+${saved.effectiveHosts.size - 1} backup)"
                                    } else ""
                                    if (isZh) "目标 ${saved.pcHost}:${saved.tunnelPort}$extra" else "Target ${saved.pcHost}:${saved.tunnelPort}$extra"
                                } else bridgeUiTr("请先扫描电脑端二维码或粘贴配对码", "Scan or paste a pairing code")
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
                        "device" -> bridgeUiTr("ADB 已连接", "ADB connected")
                        "unauthorized" -> bridgeUiTr("ADB 待授权", "ADB unauthorized")
                        "offline" -> bridgeUiTr("ADB 离线", "ADB offline")
                        else -> bridgeUiTr("ADB 待检测", "ADB unknown")
                    },
                    positive = status.pcAdbState == "device",
                    danger = status.pcAdbState == "unauthorized" || status.pcAdbState == "offline",
                )
            }

            // Compact inline telemetry strip
            val tokens = ThetaUi.tokens
            Surface(
                shape = tokens.statusShape,
                color = tokens.surfaceContainerHigh.copy(alpha = 0.55f),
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
                            text = if (isZh) "延迟 $rtt · 在线 $dur · ${status.activeStreams}/${status.totalStreams} 流"
                            else "RTT $rtt · Up $dur · ${status.activeStreams}/${status.totalStreams} streams",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = when (status.runtimeMode) {
                                RuntimeMode.ROOT_DAEMON -> bridgeUiTr("Root 守护", "Root daemon")
                                RuntimeMode.HOST_KEEP_ALIVE -> bridgeUiTr("宿主保活", "Host keep-alive")
                                RuntimeMode.IN_PROCESS -> bridgeUiTr("应用内", "In-process")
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
                            text = if (isZh) "流量 ↑ ${formatBytes(status.bytesUp)} · ↓ ${formatBytes(status.bytesDown)}"
                            else "Traffic ↑ ${formatBytes(status.bytesUp)} · ↓ ${formatBytes(status.bytesDown)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val localLabel = when (status.localAdbProbe) {
                            LocalAdbProbeState.REACHABLE -> if (isZh) "本地 ADB:${status.phoneLocalAdbPort} 可达" else "Local ADB:${status.phoneLocalAdbPort} reachable"
                            LocalAdbProbeState.UNREACHABLE -> if (isZh) "本地 ADB:${status.phoneLocalAdbPort} 未开启" else "Local ADB:${status.phoneLocalAdbPort} closed"
                            LocalAdbProbeState.UNKNOWN -> bridgeUiTr("本地 ADB 未检测", "Local ADB unchecked")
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
                    ThetaSecondaryButton(
                        onClick = { client.disconnect() },
                        modifier = Modifier.weight(1f),
                    ) { Text(bridgeUiTr("断开", "Disconnect"), maxLines = 1, softWrap = false) }
                    ThetaPrimaryButton(
                        onClick = { client.connect() },
                        modifier = Modifier.weight(1f),
                    ) { Text(bridgeUiTr("重连", "Reconnect"), maxLines = 1, softWrap = false) }
                } else {
                    ThetaPrimaryButton(
                        onClick = { client.connect() },
                        enabled = saved.isConfigured,
                        modifier = Modifier.weight(1f),
                    ) { Text(bridgeUiTr("连接电脑", "Connect"), maxLines = 1, softWrap = false) }
                }
                ThetaSecondaryButton(
                    onClick = {
                        scope.launch {
                            val port = localAdbPortText.toIntOrNull() ?: saved.localAdbPort
                            val ok = client.probeLocalAdb(port)
                            onFeedback(
                                if (ok) BridgeL10n.tr("本地 ADB 127.0.0.1:$port 正常监听中", "Local ADB 127.0.0.1:$port is listening", context)
                                else BridgeL10n.tr(
                                    "本地 ADB 127.0.0.1:$port 未监听（可点下方按钮或进「后台运行」扫描端口）",
                                    "Local ADB 127.0.0.1:$port is not listening (tap below or scan in Background & daemon)",
                                    context,
                                ),
                                !ok,
                            )
                        }
                    },
                ) { Text(bridgeUiTr("探测", "Probe"), maxLines = 1, softWrap = false) }
            }

            if (rootAvailable && status.localAdbProbe == LocalAdbProbeState.UNREACHABLE) {
                ThetaSecondaryButton(
                    onClick = {
                        scope.launch {
                            val port = localAdbPortText.toIntOrNull() ?: saved.localAdbPort
                            val (ok, msg) = client.enableLocalAdbViaRoot(port)
                            onFeedback(msg, !ok)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        if (isZh) "开启本地 ADB ${localAdbPortText.ifBlank { "5555" }} (Root)"
                        else "Enable local ADB ${localAdbPortText.ifBlank { "5555" }} (Root)",
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }

    if (initialSetup || status.localAdbProbe == LocalAdbProbeState.UNREACHABLE) wirelessSetup()

    // 2. Group: Connection
    MiuixSectionTitle(bridgeUiTr("连接", "Connection"))
    MiuixCard {
        val activeName = saved.pcNameHint.ifBlank { saved.pcHost.ifBlank { bridgeUiTr("未配置", "Not configured") } }
        val hostCount = saved.effectiveHosts.size
        val profileSummary = when {
            saved.profiles.isEmpty() && hostCount == 0 -> bridgeUiTr("尚未保存任何电脑，请先配对", "No PCs saved yet — pair one first")
            status.phase == ConnectionPhase.CONNECTED && status.pcHost.isNotBlank() ->
                if (isZh) "$activeName · 当前命中 ${status.pcHost}" else "$activeName · connected via ${status.pcHost}"
            else -> if (isZh) "$activeName · $hostCount 个候选地址" else "$activeName · $hostCount address(es)"
        }
        if (!initialSetup || saved.profiles.isNotEmpty()) {
            MiuixArrowRow(
                title = bridgeUiTr("电脑管理与配对", "Manage and pair PCs"),
                summary = profileSummary,
                valueText = if (saved.profiles.isNotEmpty()) (if (isZh) "${saved.profiles.size} 台" else "${saved.profiles.size}") else null,
                onClick = { onNavigate(BridgePage.PROFILES) },
            )
            MiuixDivider()
        }
        if (onOpenPairing != null) {
            MiuixArrowRow(
                title = bridgeUiTr("配对新电脑", "Pair new PC"),
                summary = bridgeUiTr("粘贴电脑端 TBRIDGE1: 配对码（同电脑自动合并多地址）", "Paste TBRIDGE1: pairing code from PC (merges addresses automatically)"),
                onClick = onOpenPairing,
            )
            MiuixDivider()
        }
        MiuixArrowRow(
            title = bridgeUiTr("手动连接配置", "Manual connection"),
            summary = if (isZh) "隧道端口 ${saved.tunnelPort} · 手机 ADB ${saved.localAdbPort} · ${saved.deviceName}"
            else "Tunnel ${saved.tunnelPort} · Phone ADB ${saved.localAdbPort} · ${saved.deviceName}",
            onClick = { onNavigate(BridgePage.MANUAL_CONFIG) },
        )
    }

    // 3. Group: Background & Security
    MiuixSectionTitle(bridgeUiTr("后台与安全", "Background & security"))
    MiuixCard {
        val bgSummary = when {
            rootInstalled && rootOutdated -> bridgeUiTr("守护版本落后于当前插件，请进入更新", "Daemon is older than this plugin — tap to update")
            status.runtimeMode == RuntimeMode.ROOT_DAEMON -> if (isZh) "Root 系统级守护运行中 (PID ${status.pid})" else "Root system daemon running (PID ${status.pid})"
            status.runtimeMode == RuntimeMode.HOST_KEEP_ALIVE -> bridgeUiTr("宿主前台保活 · 电池/mDNS 设置", "Host keep-alive · Battery & mDNS settings")
            else -> bridgeUiTr("配置 Root 开机守护、前台保活与 mDNS 扫描", "Configure Root boot daemon, keep-alive & mDNS scan")
        }
        MiuixArrowRow(
            title = bridgeUiTr("后台运行与守护", "Background & daemon"),
            summary = bgSummary,
            valueText = when {
                rootInstalled && rootOutdated -> bridgeUiTr("待更新", "Update")
                status.runtimeMode == RuntimeMode.ROOT_DAEMON -> "Root"
                status.runtimeMode == RuntimeMode.HOST_KEEP_ALIVE -> bridgeUiTr("前台", "Foreground")
                else -> null
            },
            valueColor = if (rootInstalled && rootOutdated) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
            onClick = { onNavigate(BridgePage.BACKGROUND) },
        )
        MiuixDivider()
        val unlockValue = when {
            !saved.allowRemoteUnlock -> bridgeUiTr("已关闭", "Off")
            saved.hasUnlockCredential -> if (status.runtimeMode == RuntimeMode.ROOT_DAEMON) bridgeUiTr("Root 本地", "Root local") else bridgeUiTr("ADB 转发", "ADB relay")
            else -> bridgeUiTr("未设置", "Not set")
        }
        val unlockSummary = when {
            !saved.allowRemoteUnlock -> bridgeUiTr("已拒绝电脑远程解锁请求", "Remote unlock requests from PC are blocked")
            saved.hasUnlockCredential && saved.autoUnlockOnConnect -> bridgeUiTr("已保存锁屏密码 · 隧道连上时自动解锁", "Password saved · Auto-unlocks on tunnel connect")
            saved.hasUnlockCredential -> bridgeUiTr("已保存锁屏密码 · 仅手动或脚本触发解锁", "Password saved · Manual/script unlock only")
            else -> bridgeUiTr("录入锁屏 PIN / 密码后支持电脑端一键或自动解锁", "Enter lock screen PIN / password for PC one-tap or auto unlock")
        }
        MiuixArrowRow(
            title = bridgeUiTr("远程锁屏解锁", "Remote screen unlock"),
            summary = unlockSummary,
            valueText = unlockValue,
            valueColor = if (saved.allowRemoteUnlock && saved.hasUnlockCredential) Color(0xFF16A34A)
            else MaterialTheme.colorScheme.onSurfaceVariant,
            onClick = { onNavigate(BridgePage.UNLOCK) },
        )
    }

    // 4. Group: Diagnostics
    MiuixSectionTitle(bridgeUiTr("诊断", "Diagnostics"))
    MiuixCard {
        val latest = status.events.lastOrNull()
        MiuixArrowRow(
            title = bridgeUiTr("实时连接日志", "Live connection log"),
            summary = latest?.let { "${it.time}  ${it.message}" } ?: bridgeUiTr("暂无连接事件记录", "No connection events yet"),
            valueText = if (isZh) "${status.events.size} 条" else "${status.events.size}",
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
    val isZh = BridgeL10n.isChineseUi()
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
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
                onUpdated(saved, e.message ?: BridgeL10n.tr("操作失败", "Operation failed", context), true)
            } finally {
                working = false
            }
        }
    }

    if (saved.profiles.isEmpty() && saved.effectiveHosts.isEmpty()) {
        MiuixCard {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(bridgeUiTr("暂无已保存的电脑", "No saved PCs"), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    bridgeUiTr(
                        "返回概览页扫码或粘贴 TBRIDGE1: 配对码。",
                        "Go back to Overview, tap \"Pair new PC\", and paste the TBRIDGE1: pairing code from your PC.",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }

    if (saved.profiles.isNotEmpty()) {
        MiuixSectionTitle(if (isZh) "已保存的电脑 (${saved.profiles.size})" else "Saved PCs (${saved.profiles.size})")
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
                                MiuixStatusBadge(label = bridgeUiTr("当前", "Active"), positive = true)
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
                                runChange(BridgeL10n.tr("已切换到 ${profile.displayName}", "Switched to ${profile.displayName}", context)) {
                                    configStore.selectProfile(profile.id)
                                }
                            },
                        ) { Text(bridgeUiTr("切换", "Switch")) }
                    }
                    TextButton(
                        enabled = !working,
                        onClick = {
                            runChange(BridgeL10n.tr("已删除 ${profile.displayName}", "Deleted ${profile.displayName}", context)) {
                                configStore.deleteProfile(profile.id)
                            }
                        },
                    ) { Text(bridgeUiTr("删除", "Delete"), color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }

    if (saved.effectiveHosts.isNotEmpty()) {
        MiuixSectionTitle(bridgeUiTr("当前电脑候选地址（首选断连自动切换）", "Candidate addresses (automatic failover)"))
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
                        label = if (idx == 0) bridgeUiTr("主", "Primary") else (if (isZh) "备$idx" else "#$idx"),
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
                                bridgeUiTr("当前已命中连接", "Currently connected"),
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF16A34A),
                            )
                        }
                    }
                    if (idx > 0) {
                        TextButton(
                            enabled = !working,
                            onClick = {
                                runChange(BridgeL10n.tr("已设 $host 为首选地址", "Set $host as primary address", context)) {
                                    configStore.promoteHostInActive(host)
                                }
                            },
                        ) { Text(bridgeUiTr("首选", "Primary")) }
                    }
                    if (saved.effectiveHosts.size > 1) {
                        TextButton(
                            enabled = !working,
                            onClick = {
                                runChange(BridgeL10n.tr("已移除地址 $host", "Removed address $host", context)) {
                                    configStore.removeHostFromActive(host)
                                }
                            },
                        ) { Text(bridgeUiTr("移除", "Remove")) }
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
                ThetaTextField(
                    value = newHostInput,
                    onValueChange = { newHostInput = it },
                    enabled = !working,
                    placeholder = { Text(bridgeUiTr("输入备用 IP（如 192.168.8.100）", "Backup IP (e.g. 192.168.8.100)")) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                ThetaPrimaryButton(
                    enabled = !working && newHostInput.isNotBlank(),
                    onClick = {
                        val candidate = newHostInput.trim()
                        newHostInput = ""
                        runChange(BridgeL10n.tr("已添加备用地址 $candidate", "Added backup address $candidate", context)) {
                            configStore.addHostToActive(candidate)
                        }
                    },
                ) { Text(bridgeUiTr("添加", "Add")) }
            }
        }
        MiuixHintText(
            bridgeUiTr(
                "提示：单地址超时 4 秒后会自动以 300ms 间隔切换至下一个备用地址，熄屏时也由 Root 守护自动完成。",
                "Tip: If an address times out after 4s, failover moves to the next candidate in 300ms — including in the background under Root daemon.",
            ),
        )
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
    MiuixSectionTitle(bridgeUiTr("连接参数", "Connection parameters"))
    MiuixCard {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ThetaTextField(
                value = pcHost,
                onValueChange = onPcHostChange,
                label = { Text(bridgeUiTr("首选电脑 IP / Tailscale 地址", "Primary PC IP / Tailscale address")) },
                placeholder = { Text(bridgeUiTr("例如 100.64.0.10 或 192.168.1.100", "e.g. 100.64.0.10 or 192.168.1.100")) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ThetaTextField(
                    value = tunnelPortText,
                    onValueChange = onTunnelPortChange,
                    label = { Text(bridgeUiTr("隧道端口", "Tunnel port")) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                ThetaTextField(
                    value = localAdbPortText,
                    onValueChange = onLocalAdbPortChange,
                    label = { Text(bridgeUiTr("手机 ADB 端口", "Phone ADB port")) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
            ThetaTextField(
                value = deviceName,
                onValueChange = onDeviceNameChange,
                label = { Text(bridgeUiTr("设备显示名", "Device name")) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            ThetaTextField(
                value = tokenInput,
                onValueChange = onTokenChange,
                label = {
                    Text(
                        if (saved.hasToken) bridgeUiTr("配对令牌（已加密保存，留空保持不变）", "Pairing token (encrypted; leave blank to keep)")
                        else bridgeUiTr("配对令牌", "Pairing token"),
                    )
                },
                singleLine = true,
                visualTransformation = if (tokenVisible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = onToggleTokenVisible) {
                        Text(if (tokenVisible) bridgeUiTr("隐藏", "Hide") else bridgeUiTr("显示", "Show"))
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            ThetaTextField(
                value = certShaInput,
                onValueChange = onCertShaChange,
                label = { Text(bridgeUiTr("电脑证书 SHA-256 指纹（防中间人攻击）", "PC cert SHA-256 fingerprint (MITM protection)")) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        MiuixDivider()
        MiuixSwitchRow(
            title = bridgeUiTr("启动 Theta 时自动连接", "Auto-connect on Theta launch"),
            summary = bridgeUiTr("进入 Theta 即自动建立反向隧道并保活重连", "Automatically establish and keep the reverse tunnel alive when Theta starts"),
            checked = autoConnect,
            onCheckedChange = onAutoConnectChange,
        )
    }
    ThetaPrimaryButton(
        onClick = onSave,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(bridgeUiTr("保存配置", "Save settings")) }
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
    wirelessSetup: @Composable () -> Unit,
    onInstallDaemon: () -> Unit,
    onStopDaemon: () -> Unit,
    onUninstallDaemon: () -> Unit,
    onToggleKeepAlive: (Boolean) -> Unit,
    onOpenBattery: () -> Unit,
    onOpenAppSettings: () -> Unit,
) {
    MiuixSectionTitle(bridgeUiTr("Root 系统级开机守护", "Root system boot daemon"))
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
                        true -> bridgeUiTr("Root 可用", "Root available")
                        false -> bridgeUiTr("当前无 Root 权限", "Root not available")
                        null -> bridgeUiTr("正在检测 Root…", "Checking Root…")
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                )
                MiuixStatusBadge(
                    label = when {
                        status.runtimeMode == RuntimeMode.ROOT_DAEMON -> if (BridgeL10n.isChineseUi()) "运行中 PID ${status.pid}" else "Running PID ${status.pid}"
                        rootInstalled -> bridgeUiTr("已安装未运行", "Installed (stopped)")
                        else -> bridgeUiTr("未安装", "Not installed")
                    },
                    positive = status.runtimeMode == RuntimeMode.ROOT_DAEMON,
                )
            }
            if (rootInstalled && rootOutdated) {
                Text(
                    bridgeUiTr(
                        "守护进程版本落后于当前插件，请点击下方「更新并重启守护」",
                        "Daemon is older than this plugin. Tap \"Update & restart daemon\" below",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (rootAvailable == true) {
                ThetaPrimaryButton(
                    onClick = onInstallDaemon,
                    enabled = !busy && saved.isConfigured,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (rootInstalled) bridgeUiTr("更新并重启守护", "Update & restart daemon") else bridgeUiTr("安装并启用 Root 开机守护", "Install & enable Root boot daemon"))
                }
                if (rootInstalled) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ThetaSecondaryButton(
                            onClick = onStopDaemon,
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                        ) { Text(bridgeUiTr("停止守护", "Stop daemon")) }
                        ThetaSecondaryButton(
                            onClick = onUninstallDaemon,
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                        ) { Text(bridgeUiTr("卸载守护", "Uninstall daemon"), color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
        }
    }

    MiuixSectionTitle(bridgeUiTr("宿主机前台保活（无 Root 适用）", "Host foreground keep-alive (no Root)"))
    MiuixCard {
        MiuixSwitchRow(
            title = bridgeUiTr("通过前台通知保持连接", "Keep alive with foreground notification"),
            summary = bridgeUiTr(
                "Root 守护独立运行；应用内连接由 Theta 宿主展示静音常驻通知防杀后台",
                "Root daemon runs independently; in-process mode uses a silent Theta host notification to prevent killing",
            ),
            checked = keepAlive,
            onCheckedChange = onToggleKeepAlive,
        )
        MiuixDivider()
        MiuixArrowRow(
            title = bridgeUiTr("电池优化设置", "Battery optimization"),
            summary = if (batteryUnrestricted) bridgeUiTr("已设为无限制", "Unrestricted")
            else bridgeUiTr("当前受省电策略限制，建议设为无限制", "Restricted — set to Unrestricted for reliability"),
            valueText = if (batteryUnrestricted) bridgeUiTr("已优化", "OK") else bridgeUiTr("去设置", "Open"),
            onClick = onOpenBattery,
        )
        MiuixDivider()
        MiuixArrowRow(
            title = bridgeUiTr("通知与自启动设置", "Notifications & auto-start"),
            summary = bridgeUiTr("允许常驻通知与后台自启动", "Allow persistent notification and background auto-start"),
            onClick = onOpenAppSettings,
        )
    }

    wirelessSetup()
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
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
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
                error = BridgeL10n.tr(
                    "锁屏密码需为 1–64 个可打印 ASCII 字符（含空格）",
                    "Screen unlock password must be 1–64 printable ASCII characters (spaces allowed)",
                    context,
                )
            } catch (_: Exception) {
                error = BridgeL10n.tr("无法更新锁屏设置", "Failed to update screen unlock settings", context)
            } finally {
                updating = false
            }
        }
    }

    MiuixSectionTitle(bridgeUiTr("锁屏凭据（仅在手机端录入，保存后不回显）", "Lock screen credential (stored locally, never shown again)"))
    MiuixCard {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (rootMode) bridgeUiTr("Root 本地解锁模式", "Root local unlock mode") else bridgeUiTr("宿主 TLS 转发模式", "Host TLS relay mode"),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                )
                MiuixStatusBadge(
                    label = if (saved.hasUnlockCredential) bridgeUiTr("已保存密码", "Saved") else bridgeUiTr("未设置", "Not set"),
                    positive = saved.hasUnlockCredential,
                )
            }
            Text(
                if (rootMode) {
                    bridgeUiTr(
                        "密码仅存放在本机 chmod 600 私有配置中，由 Root 守护本地直接解锁，全程不出手机。",
                        "Password is kept in a chmod 600 private file and used locally by Root daemon without leaving this device.",
                    )
                } else {
                    bridgeUiTr(
                        "密码加密保存在 Theta Keystore 中；解锁时仅经 TLS 1.3 加密隧道传给已鉴权电脑内存执行后立即丢弃，绝不落盘。",
                        "Password is encrypted in Theta Keystore and sent only over TLS 1.3 to the authenticated PC in memory, never written to disk.",
                    )
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ThetaTextField(
                value = input,
                onValueChange = { input = it; error = null },
                enabled = !updating,
                placeholder = { Text(bridgeUiTr("输入锁屏 PIN 或 ASCII 密码", "Enter lock screen PIN or ASCII password")) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = { visible = !visible }) {
                        Text(if (visible) bridgeUiTr("隐藏", "Hide") else bridgeUiTr("显示", "Show"))
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            error?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ThetaPrimaryButton(
                    onClick = { update(clearField = true) { configStore.saveUnlockCredential(input) } },
                    enabled = !updating && input.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                ) { Text(bridgeUiTr("保存密码", "Save password")) }
                ThetaSecondaryButton(
                    onClick = { update(clearField = true) { configStore.clearUnlockCredential() } },
                    enabled = !updating && saved.hasUnlockCredential,
                    modifier = Modifier.weight(1f),
                ) { Text(bridgeUiTr("清除密码", "Clear password")) }
            }
        }
    }

    MiuixSectionTitle(bridgeUiTr("触发策略", "Triggers"))
    MiuixCard {
        MiuixSwitchRow(
            title = bridgeUiTr("允许电脑远程解锁", "Allow remote unlock from PC"),
            summary = bridgeUiTr("关闭后将拒绝电脑面板与脚本发起的一切锁屏/解锁请求", "When off, all lock/unlock requests from PC dashboard and scripts are denied"),
            checked = saved.allowRemoteUnlock,
            enabled = !updating,
            onCheckedChange = { enabled -> update { configStore.setAllowRemoteUnlock(enabled) } },
        )
        MiuixDivider()
        MiuixSwitchRow(
            title = bridgeUiTr("隧道连上时自动解锁", "Auto-unlock when tunnel connects"),
            summary = bridgeUiTr("默认关闭；切网重连时会自动亮屏解锁，仅建议无人值守场景开启", "Off by default. Unlocks screen automatically on reconnect; use only for unattended setups"),
            checked = saved.autoUnlockOnConnect,
            enabled = !updating,
            onCheckedChange = { enabled -> update { configStore.setAutoUnlockOnConnect(enabled) } },
        )
    }
}

@Composable
private fun LogsSubpage(events: List<BridgeLogEvent>) {
    MiuixSectionTitle(if (BridgeL10n.isChineseUi()) "最近连接事件 (${events.size})" else "Recent events (${events.size})")
    MiuixCard {
        if (events.isEmpty()) {
            Text(
                text = bridgeUiTr("暂无连接记录", "No connection events yet"),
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
    ConnectionPhase.CONNECTED -> BridgeL10n.tr("已连接电脑", "Connected to PC")
    ConnectionPhase.CONNECTING -> BridgeL10n.tr("正在建立加密隧道…", "Establishing TLS tunnel…")
    ConnectionPhase.RECONNECTING -> BridgeL10n.tr("重连中 · 第 $attempt 次", "Reconnecting · attempt $attempt")
    ConnectionPhase.AUTH_FAILED -> BridgeL10n.tr("认证或指纹校验失败", "Auth or certificate check failed")
    ConnectionPhase.DISCONNECTED -> BridgeL10n.tr("未连接", "Disconnected")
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
