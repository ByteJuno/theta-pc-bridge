package io.github.bytejuno.theta.plugin.pcbridge

import android.os.Build
import io.github.bytejuno.thetacore.sdk.PluginPrefs
import io.github.bytejuno.thetacore.sdk.PluginSecrets
import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal const val PAIRING_PREFIX = "TBRIDGE1:"

internal fun validateUnlockCredential(credential: String) {
    require(credential.length in 1..64 && credential.all { it.code in 0x20..0x7e }) {
        "锁屏密码需为 1–64 个可打印 ASCII 字符（含空格）"
    }
}

internal data class BridgeSettings(
    val pcHost: String = "",
    val tunnelPort: Int = 18584,
    val localAdbPort: Int = 5555,
    val deviceName: String = defaultDeviceName(),
    val pcNameHint: String = "",
    val autoConnect: Boolean = true,
    val keepAliveInBackground: Boolean = true,
    val hasToken: Boolean = false,
    val certSha256: String = "",
    val hasUnlockCredential: Boolean = false,
    val allowRemoteUnlock: Boolean = true,
    val autoUnlockOnConnect: Boolean = false,
) {
    val isConfigured: Boolean
        get() = pcHost.isNotBlank() && tunnelPort in 1..65535 && localAdbPort in 1..65535 && hasToken && certSha256.length == 64
}

internal data class ParsedPairingCode(
    val host: String,
    val port: Int,
    val token: String,
    val certSha256: String,
    val localAdbPort: Int,
    val pcName: String,
)

internal fun defaultDeviceName(): String {
    val model = runCatching { Build.MODEL }.getOrNull()?.trim().orEmpty()
    return model.ifBlank { "Android" }
}

internal fun normalizeSha256Hex(raw: String): String =
    raw.trim().lowercase().replace(":", "").replace(" ", "")

internal fun parsePairingCode(code: String): ParsedPairingCode {
    val trimmed = code.trim()
    require(trimmed.startsWith(PAIRING_PREFIX)) {
        "配对码格式无效，应以 $PAIRING_PREFIX 开头"
    }
    val encoded = trimmed.removePrefix(PAIRING_PREFIX).trim()
    require(encoded.isNotEmpty()) { "配对码内容为空" }
    val decodedBytes = try {
        Base64.getUrlDecoder().decode(encoded)
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException("配对码 Base64 解码失败，请确认完整复制")
    }
    val obj: JsonObject = try {
        TunnelProtocol.json.parseToJsonElement(decodedBytes.decodeToString()).jsonObject
    } catch (_: Exception) {
        throw IllegalArgumentException("配对码 JSON 解析失败")
    }
    val host = obj["host"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    val port = obj["port"]?.jsonPrimitive?.intOrNull ?: 18584
    val token = obj["token"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    val sha256 = normalizeSha256Hex(obj["sha256"]?.jsonPrimitive?.contentOrNull.orEmpty())
    val adbPort = obj["adbPort"]?.jsonPrimitive?.intOrNull ?: 5555
    val pcName = obj["pc"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()

    require(host.isNotBlank()) { "配对码缺少电脑地址 (host)" }
    require(port in 1..65535) { "配对码端口无效 ($port)" }
    require(token.length >= 16) { "配对码令牌无效" }
    require(sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' }) {
        "配对码证书指纹无效"
    }
    require(adbPort in 1..65535) { "配对码本地 ADB 端口无效 ($adbPort)" }

    return ParsedPairingCode(
        host = host,
        port = port,
        token = token,
        certSha256 = sha256,
        localAdbPort = adbPort,
        pcName = pcName,
    )
}

internal class BridgeConfigStore(
    private val prefs: PluginPrefs,
    private val secrets: PluginSecrets,
) {
    fun load(): BridgeSettings {
        val host = prefs.get(KEY_HOST)?.trim().orEmpty()
        val tunnelPort = prefs.get(KEY_TUNNEL_PORT)?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 18584
        val adbPort = prefs.get(KEY_LOCAL_ADB_PORT)?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 5555
        val deviceName = prefs.get(KEY_DEVICE_NAME)?.trim().orEmpty().ifBlank { defaultDeviceName() }
        val pcNameHint = prefs.get(KEY_PC_NAME)?.trim().orEmpty()
        val autoConnect = prefs.get(KEY_AUTO_CONNECT)?.toBooleanStrictOrNull() ?: true
        val token = secrets.get(SECRET_TOKEN)?.trim().orEmpty()
        val certSha = normalizeSha256Hex(secrets.get(SECRET_CERT_SHA256).orEmpty())
        return BridgeSettings(
            pcHost = host,
            tunnelPort = tunnelPort,
            localAdbPort = adbPort,
            deviceName = deviceName,
            pcNameHint = pcNameHint,
            autoConnect = autoConnect,
            keepAliveInBackground = keepAliveEnabled(),
            hasToken = token.isNotEmpty(),
            certSha256 = certSha,
            hasUnlockCredential = unlockCredential().isNotEmpty(),
            allowRemoteUnlock = prefs.get(KEY_ALLOW_REMOTE_UNLOCK)?.toBooleanStrictOrNull() ?: true,
            autoUnlockOnConnect = prefs.get(KEY_AUTO_UNLOCK_ON_CONNECT)?.toBooleanStrictOrNull() ?: false,
        )
    }

    fun token(): String = secrets.get(SECRET_TOKEN)?.trim().orEmpty()

    fun certSha256(): String = normalizeSha256Hex(secrets.get(SECRET_CERT_SHA256).orEmpty())

    fun unlockCredential(): String = secrets.get(SECRET_UNLOCK_CREDENTIAL).orEmpty()

    fun saveUnlockCredential(credential: String) {
        validateUnlockCredential(credential)
        secrets.put(SECRET_UNLOCK_CREDENTIAL, credential)
    }

    fun clearUnlockCredential() = secrets.remove(SECRET_UNLOCK_CREDENTIAL)

    fun setAllowRemoteUnlock(enabled: Boolean) = prefs.put(KEY_ALLOW_REMOTE_UNLOCK, enabled.toString())

    fun setAutoUnlockOnConnect(enabled: Boolean) = prefs.put(KEY_AUTO_UNLOCK_ON_CONNECT, enabled.toString())

    fun keepAliveEnabled(): Boolean = prefs.get(KEY_KEEP_ALIVE)?.toBooleanStrictOrNull() ?: true

    fun setKeepAlive(enabled: Boolean) {
        prefs.put(KEY_KEEP_ALIVE, enabled.toString())
    }

    fun setLocalAdbPort(port: Int) {
        require(port in 1..65535)
        prefs.put(KEY_LOCAL_ADB_PORT, port.toString())
    }

    fun save(
        pcHost: String,
        tunnelPort: Int,
        localAdbPort: Int,
        deviceName: String,
        autoConnect: Boolean,
        token: String?,
        certSha256: String?,
        pcNameHint: String? = null,
    ): BridgeSettings {
        val cleanHost = pcHost.trim()
        require(cleanHost.isNotBlank()) { "请填写电脑 IP 或主机名" }
        require(tunnelPort in 1..65535) { "隧道端口需在 1-65535 之间" }
        require(localAdbPort in 1..65535) { "本地 ADB 端口需在 1-65535 之间" }

        prefs.put(KEY_HOST, cleanHost)
        prefs.put(KEY_TUNNEL_PORT, tunnelPort.toString())
        prefs.put(KEY_LOCAL_ADB_PORT, localAdbPort.toString())
        prefs.put(KEY_DEVICE_NAME, deviceName.trim().ifBlank { defaultDeviceName() })
        prefs.put(KEY_AUTO_CONNECT, autoConnect.toString())
        if (pcNameHint != null) {
            prefs.put(KEY_PC_NAME, pcNameHint.trim())
        }
        if (!token.isNullOrBlank()) {
            secrets.put(SECRET_TOKEN, token.trim())
        }
        if (!certSha256.isNullOrBlank()) {
            val normalized = normalizeSha256Hex(certSha256)
            require(normalized.length == 64 && normalized.all { it in '0'..'9' || it in 'a'..'f' }) {
                "证书 SHA-256 指纹需为 64 位十六进制字符"
            }
            secrets.put(SECRET_CERT_SHA256, normalized)
        }
        return load()
    }

    fun applyPairingCode(rawCode: String): BridgeSettings {
        val parsed = parsePairingCode(rawCode)
        val current = load()
        return save(
            pcHost = parsed.host,
            tunnelPort = parsed.port,
            localAdbPort = parsed.localAdbPort,
            deviceName = current.deviceName,
            autoConnect = current.autoConnect,
            token = parsed.token,
            certSha256 = parsed.certSha256,
            pcNameHint = parsed.pcName,
        )
    }

    fun clearToken() {
        secrets.remove(SECRET_TOKEN)
    }

    private companion object {
        const val KEY_HOST = "pc_host"
        const val KEY_TUNNEL_PORT = "tunnel_port"
        const val KEY_LOCAL_ADB_PORT = "local_adb_port"
        const val KEY_DEVICE_NAME = "device_name"
        const val KEY_PC_NAME = "pc_name"
        const val KEY_AUTO_CONNECT = "auto_connect"
        const val KEY_KEEP_ALIVE = "keep_alive_in_background"
        const val KEY_ALLOW_REMOTE_UNLOCK = "allow_remote_unlock"
        const val KEY_AUTO_UNLOCK_ON_CONNECT = "auto_unlock_on_connect"
        const val SECRET_UNLOCK_CREDENTIAL = "unlock_credential"
        const val SECRET_TOKEN = "bridge_token"
        const val SECRET_CERT_SHA256 = "bridge_cert_sha256"
    }
}
