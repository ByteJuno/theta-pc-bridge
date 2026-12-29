package io.github.bytejuno.theta.plugin.pcbridge

import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal enum class ConnectionPhase {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    AUTH_FAILED,
}

internal enum class LocalAdbProbeState {
    UNKNOWN,
    REACHABLE,
    UNREACHABLE,
}

internal data class BridgeLogEvent(
    val time: String,
    val message: String,
    val isError: Boolean = false,
)

internal enum class RuntimeMode { IN_PROCESS, HOST_KEEP_ALIVE, ROOT_DAEMON }

internal data class BridgeStatusSnapshot(
    val runtimeMode: RuntimeMode = RuntimeMode.IN_PROCESS,
    val pid: Long? = null,
    val phase: ConnectionPhase = ConnectionPhase.DISCONNECTED,
    val pcHost: String = "",
    val tunnelPort: Int = 18584,
    val pcName: String = "",
    val pcLocalAdbPort: Int = 18583,
    val phoneLocalAdbPort: Int = 5555,
    val pcAdbState: String = "disconnected",
    val rttMs: Int? = null,
    val connectedSinceMs: Long? = null,
    val activeStreams: Int = 0,
    val totalStreams: Long = 0,
    val bytesUp: Long = 0,
    val bytesDown: Long = 0,
    val reconnectAttempt: Int = 0,
    val localAdbProbe: LocalAdbProbeState = LocalAdbProbeState.UNKNOWN,
    val lastError: String? = null,
    val events: List<BridgeLogEvent> = emptyList(),
)

internal class BridgeTunnelClient(
    private val configStore: BridgeConfigStore,
    private val parentScope: CoroutineScope,
    private val keepAlive: HostKeepAlive? = null,
    val rootController: RootDaemonController? = null,
    private val daemon: DaemonControl? = rootController,
    private val engineFactory: (BridgeEngine.Config, BridgeEngine.Listener) -> BridgeEngine = { config, listener -> BridgeEngine(config, listener) },
) {
    private val _status = MutableStateFlow(BridgeStatusSnapshot())
    val status: StateFlow<BridgeStatusSnapshot> = _status.asStateFlow()
    private val operations = Mutex()
    private val leaseLock = Any()
    // Callbacks may run on interrupted streams; avoid file-backed preference reads.
    @Volatile private var keepAliveRequested = false
    private var lease: HostLease? = null
    @Volatile private var engine: BridgeEngine? = null
    @Volatile private var disposed = false
    private var desired = false
    private var monitor: Job? = null

    fun startIfAutoConnectEnabled() {
        parentScope.launch(Dispatchers.IO) {
            operations.withLock {
                val root = daemon?.readDaemonStatus()
                if (root != null) {
                    desired = true
                    adoptRoot(root)
                    startMonitor()
                } else if (configStore.load().let { it.autoConnect && it.isConfigured }) {
                    desired = true
                    startLocal()
                    startMonitor()
                }
            }
        }
    }

    fun connect(): Job = action {
        desired = true
        stopLocal()
        val root = daemon?.readDaemonStatus()
        if (root != null) {
            daemon.restartDaemon()
            adoptRoot(checkNotNull(daemon.readDaemonStatus()) { BridgeL10n.tr("守护启动后未报告状态", "Daemon did not report status after starting") })
        } else startLocal()
        startMonitor()
    }

    fun disconnect(reason: String = BridgeL10n.tr("已手动断开连接", "Disconnected manually")): Job = action {
        desired = false
        monitor?.cancel(); monitor = null
        stopLocal()
        if (daemon?.readDaemonStatus() != null) daemon.stopDaemon()
        _status.value = _status.value.copy(
            phase = ConnectionPhase.DISCONNECTED, runtimeMode = RuntimeMode.IN_PROCESS, pid = null,
            connectedSinceMs = null, rttMs = null, activeStreams = 0, pcAdbState = "disconnected",
            events = (_status.value.events + BridgeLogEvent("", reason)).takeLast(30),
        )
    }

    /** Cleanup never stops an independently installed system daemon. */
    fun dispose() {
        disposed = true
        monitor?.cancel()
        releaseLease()
        val old = engine
        engine = null
        // The engine closes sockets synchronously before joining its worker.
        old?.close()
    }

    private fun action(block: suspend () -> Unit): Job = parentScope.launch(Dispatchers.IO) {
        operations.withLock {
            if (disposed) return@withLock
            try { block() } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                if (engine == null) releaseLease()
                _status.update { it.copy(lastError = e.message ?: BridgeL10n.tr("桥接操作失败", "Bridge operation failed")) }
            }
        }
    }

    private fun startMonitor() {
        if (monitor?.isActive == true) return
        monitor = parentScope.launch(Dispatchers.IO) {
            while (isActive && !disposed) {
                delay(2000)
                // In-process mode watches for external root takeover. A detached root daemon
                // needs no host work: console polls only with an open UI (or status tool call).
                if (engine != null || _status.subscriptionCount.value > 0) refreshStatus()
            }
        }
    }

    suspend fun refreshStatus(): BridgeStatusSnapshot = withContext(Dispatchers.IO) {
        operations.withLock {
            if (!disposed) {
                val root = daemon?.readDaemonStatus()
                if (root != null) adoptRoot(root)
                else if (_status.value.runtimeMode == RuntimeMode.ROOT_DAEMON) {
                    _status.value = BridgeStatusSnapshot()
                    if (desired) startLocal()
                }
            }
            _status.value
        }
    }

    private fun adoptRoot(root: BridgeStatusSnapshot) {
        stopLocal()
        desired = true
        _status.value = root.copy(runtimeMode = RuntimeMode.ROOT_DAEMON)
    }

    private fun startLocal() {
        if (disposed) return
        val settings = configStore.load()
        if (!settings.isConfigured) {
            desired = false
            _status.value = BridgeStatusSnapshot(lastError = BridgeL10n.tr("配置不完整，请先导入电脑端配对码", "Incomplete configuration. Import a pairing code from your PC first"))
            return
        }
        // Recheck ownership immediately before creating a socket (including daemon death fallback).
        daemon?.readDaemonStatus()?.let { adoptRoot(it); return }
        _status.value = BridgeStatusSnapshot(phase = ConnectionPhase.CONNECTING,
            pcHost = settings.pcHost, tunnelPort = settings.tunnelPort, phoneLocalAdbPort = settings.localAdbPort)
        val config = daemonConfig(settings, configStore.token(), configStore.certSha256(), configStore.unlockCredential())
        keepAliveRequested = settings.keepAliveInBackground
        updateLease(wanted = true)
        lateinit var created: BridgeEngine
        created = engineFactory(config, BridgeEngine.Listener { json ->
            if (!disposed && engine === created) {
                _status.value = snapshotFromJson(json).copy(runtimeMode = if (hasLease()) RuntimeMode.HOST_KEEP_ALIVE else RuntimeMode.IN_PROCESS)
                updateLease(wanted = _status.value.phase != ConnectionPhase.AUTH_FAILED && _status.value.phase != ConnectionPhase.DISCONNECTED)
            }
        })
        engine = created
        if (disposed) { engine = null; created.close(); releaseLease() } else created.start()
    }

    private fun stopLocal() {
        val old = engine
        engine = null // Discard late callbacks from the retired session.
        old?.close()
        releaseLease()
    }

    private fun hasLease(): Boolean = synchronized(leaseLock) { lease != null }
    private fun releaseLease() = synchronized(leaseLock) {
        val old = lease; lease = null
        runCatching { old?.release() }
    }
    private fun updateLease(wanted: Boolean) = synchronized(leaseLock) {
        if (disposed || !wanted || !keepAliveRequested || _status.value.runtimeMode == RuntimeMode.ROOT_DAEMON) {
            releaseLease()
        } else {
            if (lease == null) lease = runCatching { keepAlive?.acquire() }.getOrNull()
            val s = _status.value
            runCatching {
                lease?.update(
                    if (s.phase == ConnectionPhase.CONNECTED) BridgeL10n.tr("电脑桥接 · 已连接", "PC Bridge · Connected")
                    else BridgeL10n.tr("电脑桥接 · 正在连接", "PC Bridge · Connecting"),
                    if (s.phase == ConnectionPhase.CONNECTED) {
                        val rtt = s.rttMs?.let { "${it}ms" } ?: BridgeL10n.tr("测量中", "measuring")
                        "${s.pcName.ifBlank { s.pcHost }} · ADB: ${s.pcAdbState} · $rtt"
                    } else BridgeL10n.tr("正在连接...", "Connecting..."),
                )
            }
        }
        if (_status.value.runtimeMode != RuntimeMode.ROOT_DAEMON) {
            _status.update { it.copy(runtimeMode = if (lease != null) RuntimeMode.HOST_KEEP_ALIVE else RuntimeMode.IN_PROCESS) }
        }
    }

    fun setKeepAlive(enabled: Boolean): Job = action {
        configStore.setKeepAlive(enabled)
        keepAliveRequested = enabled
        updateLease(engine != null && _status.value.phase != ConnectionPhase.AUTH_FAILED)
    }

    fun configChanged(): Job = action {
        val active = engine != null
        stopLocal()
        val settings = configStore.load()
        if (!settings.isConfigured) {
            desired = false
            daemon?.stopDaemon()
            _status.value = BridgeStatusSnapshot()
            return@action
        }
        daemon?.syncConfigAndRestartIfInstalled(settings, configStore.token(), configStore.certSha256(), configStore.unlockCredential())
        val root = daemon?.readDaemonStatus()
        if (root != null) { desired = true; adoptRoot(root); startMonitor() }
        else if (active || desired) startLocal()
    }

    fun installDaemon(): Job = action {
        val root = checkNotNull(rootController)
        stopLocal()
        try {
            root.installAndStart(configStore.load(), configStore.token(), configStore.certSha256(), configStore.unlockCredential())
            desired = true
            adoptRoot(checkNotNull(root.readDaemonStatus()) { BridgeL10n.tr("守护未报告状态", "Daemon did not report status") })
            startMonitor()
        } catch (e: Exception) {
            // Installation may have started a daemon before reporting an error. Check first.
            val running = root.readDaemonStatus()
            if (running != null) adoptRoot(running) else if (desired) startLocal()
            throw e
        }
    }

    fun stopDaemon(uninstall: Boolean = false): Job = action {
        desired = false
        stopLocal()
        if (uninstall) rootController?.uninstallDaemon() else daemon?.stopDaemon()
        monitor?.cancel(); monitor = null
        _status.value = BridgeStatusSnapshot()
    }

    suspend fun probeLocalAdb(port: Int = configStore.load().localAdbPort): Boolean = withContext(Dispatchers.IO) {
        val reachable = BridgeEngine.probe(port)
        _status.update { it.copy(phoneLocalAdbPort = port,
            localAdbProbe = if (reachable) LocalAdbProbeState.REACHABLE else LocalAdbProbeState.UNREACHABLE) }
        reachable
    }

    suspend fun enableLocalAdbViaRoot(port: Int = configStore.load().localAdbPort): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        require(port in 1024..65535)
        runCatching {
            val proc = ProcessBuilder("su", "-c", "setprop service.adb.tcp.port $port && stop adbd && start adbd")
                .redirectErrorStream(true).redirectOutput(java.io.File("/dev/null")).start()
            try {
                check(proc.waitFor(15, java.util.concurrent.TimeUnit.SECONDS) && proc.exitValue() == 0) {
                    BridgeL10n.tr("Root 开启 ADB 失败", "Failed to enable ADB via Root")
                }
            } finally { if (proc.isAlive) proc.destroyForcibly() }
            delay(1200)
            val ok = probeLocalAdb(port)
            ok to if (ok) {
                BridgeL10n.tr("已开启本地 ADB 端口 $port", "Enabled local ADB port $port")
            } else {
                BridgeL10n.tr("已执行重启 adbd，端口尚未监听", "Restarted adbd, port is not listening yet")
            }
        }.getOrElse { false to (it.message ?: BridgeL10n.tr("Root 操作失败", "Root operation failed")) }
    }
}

internal fun snapshotFromJson(json: JSONObject, mode: RuntimeMode = RuntimeMode.IN_PROCESS): BridgeStatusSnapshot {
    val events = json.optJSONArray("events")
    return BridgeStatusSnapshot(
        runtimeMode = mode, pid = if (json.has("pid")) json.getLong("pid") else null,
        phase = ConnectionPhase.valueOf(json.optString("phase", "DISCONNECTED")),
        pcHost = json.optString("pcHost", ""), tunnelPort = json.optInt("tunnelPort", 18584),
        pcName = json.optString("pcName", ""), pcLocalAdbPort = json.optInt("pcLocalAdbPort", 18583),
        phoneLocalAdbPort = json.optInt("phoneLocalAdbPort", 5555), pcAdbState = json.optString("pcAdbState", "disconnected"),
        rttMs = if (json.isNull("rttMs")) null else json.getInt("rttMs"),
        connectedSinceMs = if (json.isNull("connectedSinceMs")) null else json.getLong("connectedSinceMs"),
        activeStreams = json.optInt("activeStreams"), totalStreams = json.optLong("totalStreams"),
        bytesUp = json.optLong("bytesUp"), bytesDown = json.optLong("bytesDown"),
        reconnectAttempt = json.optInt("reconnectAttempt"),
        localAdbProbe = LocalAdbProbeState.valueOf(json.optString("localAdbProbe", "UNKNOWN")),
        lastError = if (json.isNull("lastError")) null else json.getString("lastError"),
        events = (maxOf(0, (events?.length() ?: 0) - 30) until (events?.length() ?: 0)).map { index ->
            val event = events!!.getJSONObject(index)
            BridgeLogEvent(event.optString("time"), event.optString("message"), event.optBoolean("isError"))
        },
    )
}
