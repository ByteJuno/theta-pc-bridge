package io.github.bytejuno.theta.plugin.pcbridge

import io.github.bytejuno.thetacore.sdk.Tool
import io.github.bytejuno.thetacore.sdk.ToolEffect
import io.github.bytejuno.thetacore.sdk.ToolEnv
import io.github.bytejuno.thetacore.sdk.ToolResult
import io.github.bytejuno.thetacore.sdk.ToolRisk
import io.github.bytejuno.thetacore.sdk.ToolSpec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

internal fun createBridgeTools(
    configStore: BridgeConfigStore,
    client: BridgeTunnelClient,
): List<Tool> = listOf(
    PcBridgeStatusTool(configStore, client),
    PcBridgeControlTool(configStore, client),
)

private class PcBridgeStatusTool(
    private val configStore: BridgeConfigStore,
    private val client: BridgeTunnelClient,
) : Tool {
    override val id = "pc_bridge_status"
    override val spec = ToolSpec(
        name = "pc_bridge_status",
        description = "Check the live PC Bridge encrypted ADB tunnel status, PC ADB state, RTT latency, traffic counters, and recent connection events.",
        inputSchema = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("probeLocalAdb") {
                    put("type", "boolean")
                    put("description", "Whether to actively probe local 127.0.0.1 ADB port before reporting status.")
                }
            }
        },
        risk = ToolRisk.READ,
        idempotent = true,
        parallelSafe = true,
    )

    override suspend fun call(args: JsonObject, env: ToolEnv): ToolResult {
        val probe = args["probeLocalAdb"]?.jsonPrimitive?.contentOrNull?.equals("true", ignoreCase = true) == true
        if (probe) {
            client.probeLocalAdb()
        }
        val settings = configStore.load()
        val s = client.refreshStatus()
        val uptimeSec = s.connectedSinceMs?.let { ((System.currentTimeMillis() - it) / 1000L).coerceAtLeast(0L) } ?: 0L
        val structured = buildJsonObject {
            put("phase", s.phase.name)
            put("runtimeMode", s.runtimeMode.name)
            s.pid?.let { put("pid", it) }
            put("configured", settings.isConfigured)
            put("unlockConfigured", settings.hasUnlockCredential)
            put("allowRemoteUnlock", settings.allowRemoteUnlock)
            put("autoUnlockOnConnect", settings.autoUnlockOnConnect)
            put("pcHost", s.pcHost.ifBlank { settings.pcHost })
            put("tunnelPort", s.tunnelPort)
            put("pcName", s.pcName)
            put("pcLocalAdbPort", s.pcLocalAdbPort)
            put("phoneLocalAdbPort", s.phoneLocalAdbPort)
            put("pcAdbState", s.pcAdbState)
            put("localAdbProbe", s.localAdbProbe.name)
            if (s.rttMs != null) put("rttMs", s.rttMs)
            put("uptimeSec", uptimeSec)
            put("activeStreams", s.activeStreams)
            put("totalStreams", s.totalStreams)
            put("bytesUp", s.bytesUp)
            put("bytesDown", s.bytesDown)
            if (!s.lastError.isNullOrBlank()) put("lastError", s.lastError)
        }
        val summary = buildString {
            append("PC Bridge 状态: ${s.phase.name} · ${s.runtimeMode.name}")
            if (s.pcName.isNotBlank()) append(" · 电脑: ${s.pcName}")
            if (s.phase == ConnectionPhase.CONNECTED) {
                append(" · 电脑暴露 127.0.0.1:${s.pcLocalAdbPort}")
                append(" · 电脑 ADB: ${s.pcAdbState}")
                s.rttMs?.let { append(" · 延迟 ${it}ms") }
                append(" · 已在线 ${uptimeSec}s")
            }
            append(" · 本地 ADB(${settings.localAdbPort}): ${s.localAdbProbe.name}")
            if (!s.lastError.isNullOrBlank()) append(" · 最近错误: ${s.lastError}")
        }
        return ToolResult(text = summary, structured = structured, isError = false, effect = ToolEffect.NONE)
    }
}

private class PcBridgeControlTool(
    private val configStore: BridgeConfigStore,
    private val client: BridgeTunnelClient,
) : Tool {
    override val id = "pc_bridge_control"
    override val spec = ToolSpec(
        name = "pc_bridge_control",
        description = "Connect, reconnect, or disconnect the encrypted PC Bridge ADB tunnel.",
        inputSchema = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("action") {
                    put("type", "string")
                    put("enum", buildJsonArray {
                        add(kotlinx.serialization.json.JsonPrimitive("connect"))
                        add(kotlinx.serialization.json.JsonPrimitive("disconnect"))
                    })
                    put("description", "Action to perform: 'connect' or 'disconnect'.")
                }
            }
            put("required", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("action")) })
        },
        risk = ToolRisk.WRITE,
    )

    override suspend fun call(args: JsonObject, env: ToolEnv): ToolResult {
        val action = args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase().orEmpty()
        return when (action) {
            "connect" -> {
                if (!configStore.load().isConfigured) {
                    return ToolResult(
                        text = "PC Bridge 尚未配置，请先在「扩展 → 电脑桥接」中粘贴电脑端配对码。",
                        isError = true,
                        effect = ToolEffect.NONE,
                    )
                }
                client.connect().join()
                val error = client.status.value.lastError
                ToolResult(text = error ?: "已发起 PC Bridge 加密隧道连接。", isError = error != null,
                    effect = if (error == null) ToolEffect.APPLIED else ToolEffect.NONE)
            }
            "disconnect" -> {
                client.disconnect("已通过对话指令断开连接").join()
                val running = client.refreshStatus().runtimeMode == RuntimeMode.ROOT_DAEMON
                ToolResult(text = if (running) "Root 守护仍在运行：${client.status.value.lastError.orEmpty()}" else "已断开 PC Bridge 加密隧道。",
                    isError = running, effect = if (running) ToolEffect.NONE else ToolEffect.APPLIED)
            }
            else -> ToolResult(
                text = "不支持的操作: $action（仅支持 connect / disconnect）",
                isError = true,
                effect = ToolEffect.NONE,
            )
        }
    }
}
