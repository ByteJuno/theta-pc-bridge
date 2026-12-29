package io.github.bytejuno.theta.plugin.pcbridge

import android.content.Context
import dalvik.system.BaseDexClassLoader
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import org.json.JSONObject

internal interface DaemonControl {
    fun readDaemonStatus(): BridgeStatusSnapshot?
    fun isInstalled(): Boolean
    fun restartDaemon()
    fun stopDaemon()
    fun syncConfigAndRestartIfInstalled(settings: BridgeSettings, token: String, certSha256: String, unlockCredential: String)
}

internal class RootDaemonController(
    private val appContext: Context,
    private val commandRunner: ((String, String?) -> String)? = null,
    private val apkResolver: (() -> File?)? = null,
) : DaemonControl {
    @Volatile private var rootAvailable: Boolean? = null

    fun isRootAvailable(): Boolean = rootAvailable ?: runCatching {
        execute("id").contains("uid=0")
    }.getOrDefault(false).also { rootAvailable = it }

    /** Never copy the host APK: validate the plugin manifest ID before accepting a candidate. */
    fun resolvePluginApkPath(): File? {
        apkResolver?.let { return it() }
        val candidates = mutableListOf<File>()
        runCatching { PcBridgePlugin::class.java.protectionDomain?.codeSource?.location?.toURI()?.let { candidates.add(File(it)) } }
        val loader = PcBridgePlugin::class.java.classLoader
        if (loader is BaseDexClassLoader) {
            // DexClassLoader (Theta) and PathClassLoader both expose dex paths in their diagnostic string.
            Regex("\"([^\"]+\\.(?:apk|zip|jar))\"").findAll(loader.toString()).forEach { candidates.add(File(it.groupValues[1])) }
        }
        val pluginDir = File(appContext.filesDir, "plugins/$PLUGIN_ID")
        if (pluginDir.isDirectory) candidates.addAll(pluginDir.walkTopDown().filter { it.isFile && it.extension == "apk" }.sortedByDescending { it.lastModified() }.toList())
        return candidates.distinct().firstOrNull { file ->
            file.isFile && runCatching {
                ZipFile(file).use { zip ->
                    val entry = zip.getEntry("assets/theta-plugin.json") ?: return@use false
                    JSONObject(zip.getInputStream(entry).bufferedReader().use { it.readText() }).optString("id") == PLUGIN_ID
                }
            }.getOrDefault(false)
        }
    }

    override fun isInstalled(): Boolean = isRootAvailable() && runCatching {
        execute("test -f $BOOT_SCRIPT && test -f $DIRECTORY/plugin.apk && test -f $DIRECTORY/config.json")
        true
    }.getOrDefault(false)

    fun isDaemonOutdated(): Boolean {
        if (!isInstalled()) return false
        val apk = resolvePluginApkPath() ?: return false
        return runCatching {
            val installed = execute("sha256sum $DIRECTORY/plugin.apk").split(Regex("\\s+")).firstOrNull()?.lowercase()
            installed != null && installed != sha256Hex(apk)
        }.getOrDefault(false)
    }

    private fun stageApkAndBootScript(apk: File) {
        val script = File.createTempFile("pc-bridge-", ".sh", appContext.cacheDir)
        try {
            script.writeText(generateBootScript())
            execute("umask 077; mkdir -p $DIRECTORY /data/adb/service.d && " +
                "chmod 755 $DIRECTORY && cp ${quote(apk.absolutePath)} $DIRECTORY/plugin.apk.tmp && " +
                "chmod 644 $DIRECTORY/plugin.apk.tmp && mv $DIRECTORY/plugin.apk.tmp $DIRECTORY/plugin.apk && " +
                "cp ${quote(script.absolutePath)} $BOOT_SCRIPT.tmp && " +
                "chmod 755 $BOOT_SCRIPT.tmp && mv $BOOT_SCRIPT.tmp $BOOT_SCRIPT")
        } finally { script.delete() }
    }

    fun installAndStart(settings: BridgeSettings, token: String, certSha256: String, unlockCredential: String) {
        check(isRootAvailable()) { BridgeL10n.tr("Root 不可用", "Root is unavailable", appContext) }
        val apk = checkNotNull(resolvePluginApkPath()) {
            BridgeL10n.tr("无法定位当前插件 APK，请重新安装插件后重试", "Cannot locate plugin APK. Reinstall the plugin and try again", appContext)
        }
        val config = daemonConfig(settings, token, certSha256, unlockCredential)
        stopDaemon()
        stageApkAndBootScript(apk)
        writePrivateConfig(config)
        restartDaemon()
    }

    override fun syncConfigAndRestartIfInstalled(settings: BridgeSettings, token: String, certSha256: String, unlockCredential: String) {
        if (!isInstalled()) return
        val config = daemonConfig(settings, token, certSha256, unlockCredential)
        val outdatedApk = resolvePluginApkPath()?.takeIf { apk ->
            runCatching {
                val installed = execute("sha256sum $DIRECTORY/plugin.apk").split(Regex("\\s+")).firstOrNull()?.lowercase()
                installed != null && installed != sha256Hex(apk)
            }.getOrDefault(false)
        }
        stopDaemon()
        if (outdatedApk != null) stageApkAndBootScript(outdatedApk)
        writePrivateConfig(config)
        restartDaemon()
    }

    private fun writePrivateConfig(config: BridgeEngine.Config) {
        // Keep JSON out of shell arguments and the host's cache directory.
        execute(
            "umask 077; cat > $DIRECTORY/config.json.tmp && chown 0:0 $DIRECTORY/config.json.tmp && " +
                "chmod 600 $DIRECTORY/config.json.tmp && mv $DIRECTORY/config.json.tmp $DIRECTORY/config.json",
            stdin = config.toJson().toString(),
        )
    }

    override fun restartDaemon() {
        check(isInstalled()) { BridgeL10n.tr("尚未安装 Root 守护", "Root daemon is not installed", appContext) }
        stopDaemon()
        // Script re-execs detached; immediate mode skips boot/network waits.
        execute("/system/bin/sh $BOOT_SCRIPT start")
        val deadline = System.currentTimeMillis() + 8000
        while (System.currentTimeMillis() < deadline) {
            if (readDaemonStatus() != null) return
            Thread.sleep(200)
        }
        error(
            BridgeL10n.tr(
                "守护未在 8 秒内启动，请检查 $DIRECTORY/daemon.log",
                "Daemon did not start within 8 seconds. Check $DIRECTORY/daemon.log",
                appContext,
            ),
        )
    }

    override fun stopDaemon() {
        if (!isRootAvailable()) return
        execute("if [ -f $BOOT_SCRIPT ]; then /system/bin/sh $BOOT_SCRIPT stop; fi")
    }

    fun uninstallDaemon() {
        stopDaemon()
        execute("rm -f $BOOT_SCRIPT && rm -rf $DIRECTORY")
    }

    override fun readDaemonStatus(): BridgeStatusSnapshot? {
        // Fast unprivileged read where SELinux allows it; su fallback is bounded.
        val text = runCatching { File("$DIRECTORY/status.json").readText() }.getOrNull()
            ?: if (isRootAvailable()) runCatching { execute("cat $DIRECTORY/status.json") }.getOrNull() else null
        return runCatching {
            val json = JSONObject(text ?: return null)
            val pid = json.optLong("pid", 0)
            val age = System.currentTimeMillis() - json.optLong("updatedAtMs", 0)
            if (pid <= 1 || age !in 0..6000) return null
            // PID reuse must never result in stopping an unrelated root process.
            execute("kill -0 $pid && tr '\\000' ' ' < /proc/$pid/cmdline | grep -q '$DAEMON_CLASS'")
            snapshotFromJson(json, RuntimeMode.ROOT_DAEMON)
        }.getOrNull()
    }

    private fun execute(command: String, stdin: String? = null): String {
        commandRunner?.let { return it(command, stdin) }
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        val output = StringBuilder()
        val reader = Thread {
            runCatching { process.inputStream.bufferedReader().useLines { lines -> lines.forEach { synchronized(output) { if (output.length < 32768) output.appendLine(it) } } } }
        }.apply { isDaemon = true; start() }
        try {
            process.outputStream.use { if (stdin != null) it.write(stdin.encodeToByteArray()) }
            check(process.waitFor(20, TimeUnit.SECONDS)) { BridgeL10n.tr("Root 命令超时", "Root command timed out", appContext) }
            reader.join(1000)
            check(process.exitValue() == 0) {
                BridgeL10n.tr("Root 操作失败 (${process.exitValue()})", "Root operation failed (${process.exitValue()})", appContext)
            }
            return synchronized(output) { output.toString().trim() }
        } finally { if (process.isAlive) process.destroyForcibly() }
    }

    companion object {
        const val PLUGIN_ID = "io.github.bytejuno.theta.plugin.pcbridge"
        const val DIRECTORY = "/data/adb/theta-pc-bridge"
        const val BOOT_SCRIPT = "/data/adb/service.d/theta_pc_bridge.sh"
        const val DAEMON_CLASS = "$PLUGIN_ID.BridgeDaemonMain"
        fun quote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"
        fun sha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(16384)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        /** POSIX shell, same script for boot, restart and stop. Dynamic data stays in JSON. */
        fun generateBootScript(): String = """
            #!/system/bin/sh
            DIR='$DIRECTORY'
            PIDFILE="${'$'}DIR/daemon.pid"
            CLASS='$DAEMON_CLASS'
            alive() {
                case "${'$'}1" in ''|*[!0-9]*) return 1 ;; esac
                [ "${'$'}1" -gt 1 ] && kill -0 "${'$'}1" 2>/dev/null &&
                    tr '\000' ' ' < "/proc/${'$'}1/cmdline" | grep -q "${'$'}CLASS"
            }
            stop_daemon() {
                pid=${'$'}(cat "${'$'}PIDFILE" 2>/dev/null)
                if alive "${'$'}pid"; then
                    kill "${'$'}pid" || return 1
                    n=0
                    while alive "${'$'}pid" && [ "${'$'}n" -lt 10 ]; do sleep 1; n=${'$'}((n + 1)); done
                    if alive "${'$'}pid"; then kill -9 "${'$'}pid" || return 1; fi
                fi
                rm -f "${'$'}PIDFILE" "${'$'}DIR/status.json"
            }
            stop_pending_start() {
                owner=${'$'}(cat "${'$'}DIR/start.lock/pid" 2>/dev/null)
                case "${'$'}owner" in ''|*[!0-9]*) return 0 ;; esac
                [ "${'$'}owner" -gt 1 ] || return 0
                if kill -0 "${'$'}owner" 2>/dev/null &&
                    tr '\000' ' ' < "/proc/${'$'}owner/cmdline" | grep -F -q '$BOOT_SCRIPT worker'; then
                    kill "${'$'}owner" 2>/dev/null
                    n=0
                    while kill -0 "${'$'}owner" 2>/dev/null && [ "${'$'}n" -lt 3 ]; do sleep 1; n=${'$'}((n + 1)); done
                    kill -0 "${'$'}owner" 2>/dev/null && kill -9 "${'$'}owner" 2>/dev/null
                    rm -f "${'$'}DIR/start.lock/pid"
                    rmdir "${'$'}DIR/start.lock" 2>/dev/null
                fi
                return 0
            }
            case "${'$'}1" in
                stop) touch "${'$'}DIR/stop.request"; stop_pending_start; stop_daemon; exit ${'$'}? ;;
                start) rm -f "${'$'}DIR/stop.request"; mode=now ;;
                worker) mode="${'$'}2" ;;
                *) rm -f "${'$'}DIR/stop.request"; mode=boot ;;
            esac
            if [ "${'$'}1" != worker ]; then
                nohup /system/bin/sh "${'$'}0" worker "${'$'}mode" </dev/null >>"${'$'}DIR/daemon.log" 2>&1 &
                exit 0
            fi
            # Serialize concurrent starts; never steal a live script's lock.
            if ! mkdir "${'$'}DIR/start.lock" 2>/dev/null; then
                owner=${'$'}(cat "${'$'}DIR/start.lock/pid" 2>/dev/null)
                case "${'$'}owner" in ''|*[!0-9]*) exit 1 ;; esac
                kill -0 "${'$'}owner" 2>/dev/null && exit 0
                rm -f "${'$'}DIR/start.lock/pid"
                rmdir "${'$'}DIR/start.lock" || exit 1
                mkdir "${'$'}DIR/start.lock" || exit 1
            fi
            echo ${'$'}${'$'} > "${'$'}DIR/start.lock/pid"
            trap 'rm -f "${'$'}DIR/start.lock/pid"; rmdir "${'$'}DIR/start.lock"' EXIT
            if [ "${'$'}mode" = boot ]; then
                until [ "${'$'}(getprop sys.boot_completed)" = 1 ]; do
                    [ -f "${'$'}DIR/stop.request" ] && exit 0
                    sleep 2
                done
                # Bounded wait; tunnel reconnect also handles late VPN/Wi-Fi availability.
                n=0
                until ip route get 1.1.1.1 >/dev/null 2>&1 || [ "${'$'}n" -ge 30 ]; do
                    [ -f "${'$'}DIR/stop.request" ] && exit 0
                    sleep 2; n=${'$'}((n + 1))
                done
            fi
            stop_daemon || exit 1
            # Config is generated with integer localAdbPort, so no shell data is evaluated.
            port=${'$'}(sed -n 's/.*"localAdbPort":\([0-9][0-9]*\).*/\1/p' "${'$'}DIR/config.json")
            case "${'$'}port" in ''|*[!0-9]*) exit 1 ;; esac
            [ "${'$'}port" -ge 1 ] && [ "${'$'}port" -le 65535 ] || exit 1
            # BridgeDaemonMain probes loopback with Socket.connect; only on refusal it runs:
            # setprop service.adb.tcp.port <port> && stop adbd && start adbd
            # Avoid nc options that differ between Android toybox versions.
            [ -f "${'$'}DIR/stop.request" ] && exit 0
            CLASSPATH="${'$'}DIR/plugin.apk" /system/bin/app_process64 /system/bin "${'$'}CLASS" "${'$'}DIR/config.json" "${'$'}DIR/status.json" </dev/null >>"${'$'}DIR/daemon.log" 2>&1 &
            echo ${'$'}! > "${'$'}PIDFILE"
            [ -f "${'$'}DIR/stop.request" ] && stop_daemon
        """.trimIndent() + "\n"
    }
}

internal fun daemonConfig(
    settings: BridgeSettings,
    token: String,
    certSha256: String,
    unlockCredential: String = "",
    allowRemoteUnlock: Boolean = settings.allowRemoteUnlock,
    autoUnlockOnConnect: Boolean = settings.autoUnlockOnConnect,
): BridgeEngine.Config =
    BridgeEngine.Config(JSONObject().apply {
        val hosts = settings.effectiveHosts
        put("pcHost", hosts.firstOrNull().orEmpty())
        put("pcHosts", org.json.JSONArray(hosts))
        put("tunnelPort", settings.tunnelPort)
        put("localAdbPort", settings.localAdbPort); put("deviceName", settings.deviceName)
        put("token", token); put("certSha256", certSha256)
        put("unlockCredential", unlockCredential)
        put("allowRemoteUnlock", allowRemoteUnlock)
        put("autoUnlockOnConnect", autoUnlockOnConnect)
    })
