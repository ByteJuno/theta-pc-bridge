package io.github.bytejuno.theta.plugin.pcbridge

import android.os.Build
import io.github.bytejuno.thetacore.sdk.PluginPrefs
import io.github.bytejuno.thetacore.sdk.PluginSecrets
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal const val PAIRING_PREFIX = "TBRIDGE1:"
private const val MAX_HOSTS_PER_PROFILE = 8

internal fun validateUnlockCredential(credential: String) {
    require(credential.length in 1..64 && credential.all { it.code in 0x20..0x7e }) {
        BridgeL10n.tr(
            "锁屏密码需为 1–64 个可打印 ASCII 字符（含空格）",
            "Screen unlock password must be 1–64 printable ASCII characters (spaces allowed)",
        )
    }
}

internal fun normalizeHosts(primary: String, extras: List<String> = emptyList()): List<String> {
    val result = LinkedHashSet<String>()
    fun addTokens(raw: String) {
        raw.split(',', ';', '\n', '\r', ' ', '\t').forEach { token ->
            val clean = token.trim()
            if (clean.isNotEmpty() && result.size < MAX_HOSTS_PER_PROFILE) {
                result.add(clean)
            }
        }
    }
    addTokens(primary)
    extras.forEach(::addTokens)
    return result.toList()
}

internal data class BridgeProfile(
    val id: String,
    val name: String,
    val hosts: List<String>,
    val tunnelPort: Int = 18584,
    val localAdbPort: Int = 5555,
    val certSha256: String = "",
    val hasToken: Boolean = false,
) {
    val primaryHost: String get() = hosts.firstOrNull().orEmpty()
    val displayName: String get() = name.ifBlank { primaryHost.ifBlank { id } }
}

internal data class BridgeSettings(
    val pcHost: String = "",
    val pcHosts: List<String> = if (pcHost.isNotBlank()) listOf(pcHost) else emptyList(),
    val activeProfileId: String = "",
    val profiles: List<BridgeProfile> = emptyList(),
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
    val effectiveHosts: List<String>
        get() = normalizeHosts(pcHost, pcHosts)

    val isConfigured: Boolean
        get() = effectiveHosts.isNotEmpty() && tunnelPort in 1..65535 && localAdbPort in 1..65535 && hasToken && certSha256.length == 64
}

internal data class ParsedPairingCode(
    val host: String,
    val hosts: List<String>,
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

internal fun profileIdForCert(certSha256: String): String {
    val normalized = normalizeSha256Hex(certSha256)
    return if (normalized.length >= 16) normalized.take(16) else "default"
}

internal fun parsePairingCode(code: String): ParsedPairingCode {
    val trimmed = code.trim()
    require(trimmed.length <= 8192 && trimmed.startsWith(PAIRING_PREFIX)) {
        BridgeL10n.tr(
            "配对码格式无效，应以 $PAIRING_PREFIX 开头",
            "Invalid pairing code format; expected prefix $PAIRING_PREFIX",
        )
    }
    val encoded = trimmed.removePrefix(PAIRING_PREFIX).trim()
    require(encoded.isNotEmpty()) { BridgeL10n.tr("配对码内容为空", "Pairing code is empty") }
    val decodedBytes = try {
        Base64.getUrlDecoder().decode(encoded)
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException(
            BridgeL10n.tr(
                "配对码 Base64 解码失败，请确认完整复制",
                "Failed to decode pairing code (Base64). Please copy the full code",
            ),
        )
    }
    val obj: JsonObject = try {
        TunnelProtocol.json.parseToJsonElement(decodedBytes.decodeToString()).jsonObject
    } catch (_: Exception) {
        throw IllegalArgumentException(BridgeL10n.tr("配对码 JSON 解析失败", "Failed to parse pairing code JSON"))
    }
    require("v" !in obj || obj["v"]?.jsonPrimitive?.intOrNull == 1)
    val primaryHost = obj["host"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    val extraHosts = runCatching {
        obj["hosts"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }.orEmpty()
    }.getOrDefault(emptyList())
    val hosts = normalizeHosts(primaryHost, extraHosts)
    val port = obj["port"]?.jsonPrimitive?.intOrNull ?: 18584
    val token = obj["token"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    val sha256 = normalizeSha256Hex(obj["sha256"]?.jsonPrimitive?.contentOrNull.orEmpty())
    val adbPort = obj["adbPort"]?.jsonPrimitive?.intOrNull ?: 5555
    val pcName = obj["pc"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()

    require(hosts.all { host ->
        host.length <= 253 && host.all { it.isLetterOrDigit() || it in ".-_:%[]" }
    })
    require(pcName.none { it.isISOControl() || it.category == CharCategory.FORMAT })
    require(hosts.isNotEmpty()) { BridgeL10n.tr("配对码缺少电脑地址 (host)", "Pairing code is missing PC host") }
    require(port in 1..65535) { BridgeL10n.tr("配对码端口无效 ($port)", "Invalid port in pairing code ($port)") }
    require(token.length >= 16) { BridgeL10n.tr("配对码令牌无效", "Invalid token in pairing code") }
    require(sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' }) {
        BridgeL10n.tr("配对码证书指纹无效", "Invalid certificate fingerprint in pairing code")
    }
    require(adbPort in 1..65535) { BridgeL10n.tr("配对码本地 ADB 端口无效 ($adbPort)", "Invalid local ADB port in pairing code ($adbPort)") }

    return ParsedPairingCode(
        host = hosts.first(),
        hosts = hosts,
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
        val deviceName = prefs.get(KEY_DEVICE_NAME)?.trim().orEmpty().ifBlank { defaultDeviceName() }
        val autoConnect = prefs.get(KEY_AUTO_CONNECT)?.toBooleanStrictOrNull() ?: true
        val profiles = loadProfilesInternal()
        val activeId = prefs.get(KEY_ACTIVE_PROFILE_ID)?.trim().orEmpty()
        val active = profiles.firstOrNull { it.id == activeId } ?: profiles.firstOrNull()

        if (active != null) {
            val activeToken = token(active.id)
            return BridgeSettings(
                pcHost = active.primaryHost,
                pcHosts = active.hosts,
                activeProfileId = active.id,
                profiles = profiles,
                tunnelPort = active.tunnelPort,
                localAdbPort = active.localAdbPort,
                deviceName = deviceName,
                pcNameHint = active.name,
                autoConnect = autoConnect,
                keepAliveInBackground = keepAliveEnabled(),
                hasToken = activeToken.isNotEmpty(),
                certSha256 = active.certSha256,
                hasUnlockCredential = unlockCredential().isNotEmpty(),
                allowRemoteUnlock = prefs.get(KEY_ALLOW_REMOTE_UNLOCK)?.toBooleanStrictOrNull() ?: true,
                autoUnlockOnConnect = prefs.get(KEY_AUTO_UNLOCK_ON_CONNECT)?.toBooleanStrictOrNull() ?: false,
            )
        }

        val host = prefs.get(KEY_HOST)?.trim().orEmpty()
        val extraHosts = parseHostList(prefs.get(KEY_HOSTS))
        val hosts = normalizeHosts(host, extraHosts)
        val tunnelPort = prefs.get(KEY_TUNNEL_PORT)?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 18584
        val adbPort = prefs.get(KEY_LOCAL_ADB_PORT)?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 5555
        val pcNameHint = prefs.get(KEY_PC_NAME)?.trim().orEmpty()
        val token = secrets.get(SECRET_TOKEN)?.trim().orEmpty()
        val certSha = normalizeSha256Hex(secrets.get(SECRET_CERT_SHA256).orEmpty())
        return BridgeSettings(
            pcHost = hosts.firstOrNull().orEmpty(),
            pcHosts = hosts,
            activeProfileId = "",
            profiles = emptyList(),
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

    fun token(profileId: String? = null): String {
        val targetId = profileId?.takeIf(String::isNotBlank)
            ?: prefs.get(KEY_ACTIVE_PROFILE_ID)?.trim()?.takeIf(String::isNotEmpty)
            ?: loadProfilesInternal().firstOrNull()?.id
        if (!targetId.isNullOrBlank()) {
            secrets.get(profileTokenKey(targetId))?.trim()?.takeIf(String::isNotEmpty)?.let { return it }
        }
        return secrets.get(SECRET_TOKEN)?.trim().orEmpty()
    }

    fun certSha256(): String = load().certSha256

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
        val profiles = loadProfilesInternal().toMutableList()
        val activeId = prefs.get(KEY_ACTIVE_PROFILE_ID)?.trim().orEmpty()
        val idx = profiles.indexOfFirst { it.id == activeId }.takeIf { it >= 0 } ?: if (profiles.isNotEmpty()) 0 else -1
        if (idx >= 0) {
            profiles[idx] = profiles[idx].copy(localAdbPort = port)
            persistProfiles(profiles, profiles[idx].id)
        }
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
        extraHosts: List<String>? = null,
    ): BridgeSettings {
        val existing = load()
        val currentExtras = if (extraHosts != null) extraHosts else existing.pcHosts.filterNot { it == existing.pcHost }
        val hosts = normalizeHosts(pcHost, currentExtras)
        require(hosts.isNotEmpty()) { BridgeL10n.tr("请填写电脑 IP 或主机名", "Please enter a PC IP or hostname") }
        require(tunnelPort in 1..65535) { BridgeL10n.tr("隧道端口需在 1-65535 之间", "Tunnel port must be between 1 and 65535") }
        require(localAdbPort in 1..65535) { BridgeL10n.tr("本地 ADB 端口需在 1-65535 之间", "Local ADB port must be between 1 and 65535") }

        val finalCert = if (!certSha256.isNullOrBlank()) {
            val normalized = normalizeSha256Hex(certSha256)
            require(normalized.length == 64 && normalized.all { it in '0'..'9' || it in 'a'..'f' }) {
                BridgeL10n.tr(
                    "证书 SHA-256 指纹需为 64 位十六进制字符",
                    "Certificate SHA-256 fingerprint must be 64 hexadecimal characters",
                )
            }
            normalized
        } else {
            existing.certSha256
        }

        prefs.put(KEY_DEVICE_NAME, deviceName.trim().ifBlank { defaultDeviceName() })
        prefs.put(KEY_AUTO_CONNECT, autoConnect.toString())

        val profiles = loadProfilesInternal().toMutableList()
        val targetId = if (finalCert.length == 64) profileIdForCert(finalCert) else existing.activeProfileId.ifBlank { "default" }
        val existingIdx = profiles.indexOfFirst { it.id == targetId }
            .takeIf { it >= 0 }
            ?: profiles.indexOfFirst { it.id == existing.activeProfileId }

        val resolvedToken = token?.trim()?.takeIf(String::isNotEmpty)
            ?: if (existingIdx >= 0) token(profiles[existingIdx].id) else token()
        if (resolvedToken.isNotEmpty()) {
            secrets.put(profileTokenKey(targetId), resolvedToken)
        }

        val resolvedName = pcNameHint?.trim()
            ?: (if (existingIdx >= 0) profiles[existingIdx].name else existing.pcNameHint)
        val updatedProfile = BridgeProfile(
            id = targetId,
            name = resolvedName,
            hosts = hosts,
            tunnelPort = tunnelPort,
            localAdbPort = localAdbPort,
            certSha256 = finalCert,
            hasToken = resolvedToken.isNotEmpty(),
        )
        if (existingIdx >= 0) {
            val oldId = profiles[existingIdx].id
            profiles[existingIdx] = updatedProfile
            if (oldId != targetId && profiles.none { it.id == oldId }) {
                secrets.remove(profileTokenKey(oldId))
            }
        } else {
            profiles.add(updatedProfile)
        }
        persistProfiles(profiles, targetId)
        syncLegacyMirror(updatedProfile, resolvedToken)
        return load()
    }

    fun applyPairingCode(rawCode: String): BridgeSettings {
        val parsed = parsePairingCode(rawCode)
        val current = load()
        val profileId = profileIdForCert(parsed.certSha256)
        val profiles = loadProfilesInternal().toMutableList()
        val existingIdx = profiles.indexOfFirst { it.id == profileId }
        val mergedHosts = if (existingIdx >= 0) {
            normalizeHosts(parsed.host, parsed.hosts + profiles[existingIdx].hosts)
        } else {
            parsed.hosts
        }
        val profile = BridgeProfile(
            id = profileId,
            name = parsed.pcName.ifBlank { if (existingIdx >= 0) profiles[existingIdx].name else "" },
            hosts = mergedHosts,
            tunnelPort = parsed.port,
            // A local wireless debugging port is chosen on the phone, not on the PC.
            localAdbPort = profiles.getOrNull(existingIdx)?.localAdbPort
                ?: current.localAdbPort.takeIf { it != 5555 && parsed.localAdbPort == 5555 }
                ?: parsed.localAdbPort,
            certSha256 = parsed.certSha256,
            hasToken = true,
        )
        secrets.put(profileTokenKey(profileId), parsed.token)
        if (existingIdx >= 0) {
            profiles[existingIdx] = profile
        } else {
            profiles.add(profile)
        }
        prefs.put(KEY_DEVICE_NAME, current.deviceName)
        prefs.put(KEY_AUTO_CONNECT, current.autoConnect.toString())
        persistProfiles(profiles, profileId)
        syncLegacyMirror(profile, parsed.token)
        return load()
    }

    fun selectProfile(profileId: String): BridgeSettings {
        val profiles = loadProfilesInternal()
        val chosen = profiles.firstOrNull { it.id == profileId }
            ?: throw IllegalArgumentException(BridgeL10n.tr("未找到指定电脑配置", "PC profile not found"))
        persistProfiles(profiles, chosen.id)
        syncLegacyMirror(chosen, token(chosen.id))
        return load()
    }

    fun deleteProfile(profileId: String): BridgeSettings {
        val profiles = loadProfilesInternal().toMutableList()
        val removed = profiles.removeAll { it.id == profileId }
        if (!removed) return load()
        secrets.remove(profileTokenKey(profileId))
        val next = profiles.firstOrNull()
        if (next != null) {
            persistProfiles(profiles, next.id)
            syncLegacyMirror(next, token(next.id))
        } else {
            prefs.put(KEY_PROFILES, "[]")
            prefs.put(KEY_ACTIVE_PROFILE_ID, "")
            prefs.put(KEY_HOST, "")
            prefs.put(KEY_HOSTS, "")
            prefs.put(KEY_PC_NAME, "")
            secrets.remove(SECRET_TOKEN)
            secrets.remove(SECRET_CERT_SHA256)
        }
        return load()
    }

    fun addHostToActive(rawHost: String): BridgeSettings {
        val candidate = normalizeHosts(rawHost)
        require(candidate.isNotEmpty()) { BridgeL10n.tr("请输入有效的 IP 或主机名", "Please enter a valid IP or hostname") }
        val current = load()
        require(current.effectiveHosts.isNotEmpty()) { BridgeL10n.tr("请先配对或保存一台电脑", "Please pair or save a PC first") }
        val merged = normalizeHosts(current.pcHost, current.effectiveHosts + candidate)
        return updateActiveHosts(merged)
    }

    fun removeHostFromActive(host: String): BridgeSettings {
        val current = load()
        val remaining = current.effectiveHosts.filterNot { it == host }
        require(remaining.isNotEmpty()) { BridgeL10n.tr("至少需要保留一个连接地址", "At least one host address must be kept") }
        return updateActiveHosts(remaining)
    }

    fun promoteHostInActive(host: String): BridgeSettings {
        val current = load()
        val clean = host.trim()
        require(clean.isNotEmpty() && clean in current.effectiveHosts) { BridgeL10n.tr("未找到指定地址", "Host address not found") }
        val reordered = listOf(clean) + current.effectiveHosts.filterNot { it == clean }
        return updateActiveHosts(reordered)
    }

    fun clearToken() {
        val activeId = prefs.get(KEY_ACTIVE_PROFILE_ID)?.trim().orEmpty()
        if (activeId.isNotEmpty()) secrets.remove(profileTokenKey(activeId))
        secrets.remove(SECRET_TOKEN)
    }

    private fun updateActiveHosts(hosts: List<String>): BridgeSettings {
        val profiles = loadProfilesInternal().toMutableList()
        val activeId = prefs.get(KEY_ACTIVE_PROFILE_ID)?.trim().orEmpty()
        val idx = profiles.indexOfFirst { it.id == activeId }.takeIf { it >= 0 } ?: if (profiles.isNotEmpty()) 0 else -1
        if (idx >= 0) {
            val updated = profiles[idx].copy(hosts = hosts)
            profiles[idx] = updated
            persistProfiles(profiles, updated.id)
            syncLegacyMirror(updated, token(updated.id))
        } else {
            prefs.put(KEY_HOST, hosts.first())
            prefs.put(KEY_HOSTS, hosts.joinToString("\n"))
        }
        return load()
    }

    private fun loadProfilesInternal(): List<BridgeProfile> {
        val raw = prefs.get(KEY_PROFILES)?.trim()
        if (!raw.isNullOrEmpty()) {
            val parsed = runCatching {
                TunnelProtocol.json.parseToJsonElement(raw).jsonArray.mapNotNull { elem ->
                    val obj = elem.jsonObject
                    val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val hosts = obj["hosts"]?.jsonArray?.mapNotNull {
                        it.jsonPrimitive.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
                    }.orEmpty().let { list ->
                        if (list.isNotEmpty()) list
                        else normalizeHosts(obj["host"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    }
                    if (id.isEmpty() || hosts.isEmpty()) return@mapNotNull null
                    val cert = normalizeSha256Hex(obj["certSha256"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    val hasTok = !secrets.get(profileTokenKey(id))?.trim().isNullOrEmpty() ||
                        (id == prefs.get(KEY_ACTIVE_PROFILE_ID) && !secrets.get(SECRET_TOKEN)?.trim().isNullOrEmpty())
                    BridgeProfile(
                        id = id,
                        name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
                        hosts = hosts,
                        tunnelPort = obj["tunnelPort"]?.jsonPrimitive?.intOrNull?.takeIf { it in 1..65535 } ?: 18584,
                        localAdbPort = obj["localAdbPort"]?.jsonPrimitive?.intOrNull?.takeIf { it in 1..65535 } ?: 5555,
                        certSha256 = cert,
                        hasToken = hasTok,
                    )
                }
            }.getOrNull()
            if (parsed != null) return parsed
        }
        // Seamless migration from legacy single-PC preferences.
        val legacyHosts = normalizeHosts(prefs.get(KEY_HOST).orEmpty(), parseHostList(prefs.get(KEY_HOSTS)))
        val legacyCert = normalizeSha256Hex(secrets.get(SECRET_CERT_SHA256).orEmpty())
        val legacyToken = secrets.get(SECRET_TOKEN)?.trim().orEmpty()
        if (legacyHosts.isEmpty() && legacyCert.isEmpty()) return emptyList()
        val id = profileIdForCert(legacyCert)
        val migrated = BridgeProfile(
            id = id,
            name = prefs.get(KEY_PC_NAME)?.trim().orEmpty(),
            hosts = legacyHosts,
            tunnelPort = prefs.get(KEY_TUNNEL_PORT)?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 18584,
            localAdbPort = prefs.get(KEY_LOCAL_ADB_PORT)?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 5555,
            certSha256 = legacyCert,
            hasToken = legacyToken.isNotEmpty(),
        )
        return if (migrated.hosts.isNotEmpty()) listOf(migrated) else emptyList()
    }

    private fun persistProfiles(profiles: List<BridgeProfile>, activeId: String) {
        val array = buildJsonArray {
            profiles.forEach { p ->
                add(buildJsonObject {
                    put("id", p.id)
                    put("name", p.name)
                    put("hosts", JsonArray(p.hosts.map(::JsonPrimitive)))
                    put("tunnelPort", p.tunnelPort)
                    put("localAdbPort", p.localAdbPort)
                    put("certSha256", p.certSha256)
                })
            }
        }
        prefs.put(KEY_PROFILES, array.toString())
        prefs.put(KEY_ACTIVE_PROFILE_ID, activeId)
    }

    private fun syncLegacyMirror(profile: BridgeProfile, token: String) {
        prefs.put(KEY_HOST, profile.primaryHost)
        prefs.put(KEY_HOSTS, profile.hosts.joinToString("\n"))
        prefs.put(KEY_TUNNEL_PORT, profile.tunnelPort.toString())
        prefs.put(KEY_LOCAL_ADB_PORT, profile.localAdbPort.toString())
        prefs.put(KEY_PC_NAME, profile.name)
        if (token.isNotEmpty()) secrets.put(SECRET_TOKEN, token) else secrets.remove(SECRET_TOKEN)
        if (profile.certSha256.length == 64) secrets.put(SECRET_CERT_SHA256, profile.certSha256)
    }

    private fun parseHostList(raw: String?): List<String> =
        if (raw.isNullOrBlank()) emptyList() else normalizeHosts(raw)

    private fun profileTokenKey(profileId: String): String = "bridge_token_$profileId"

    private companion object {
        const val KEY_HOST = "pc_host"
        const val KEY_HOSTS = "pc_hosts"
        const val KEY_PROFILES = "bridge_profiles_v1"
        const val KEY_ACTIVE_PROFILE_ID = "active_profile_id"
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
