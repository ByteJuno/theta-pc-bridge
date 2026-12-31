package io.github.bytejuno.theta.plugin.pcbridge

import io.github.bytejuno.thetacore.sdk.PluginPrefs
import io.github.bytejuno.thetacore.sdk.PluginSecrets
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test

class PcBridgeTest {
    private class MemoryPrefs : PluginPrefs {
        private val map = mutableMapOf<String, String>()
        override fun get(key: String): String? {
            if (Thread.currentThread().isInterrupted) throw java.nio.channels.ClosedByInterruptException()
            return map[key]
        }
        override fun put(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
        override fun remove(key: String) { map.remove(key) }
    }

    private class MemorySecrets : PluginSecrets {
        private val map = mutableMapOf<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
        override fun remove(key: String) { map.remove(key) }
    }

    @Test
    fun frameRoundTripMatchesWireFormat() {
        val out = ByteArrayOutputStream()
        val hello = TunnelProtocol.makeJsonFrame(
            TunnelProtocol.FRAME_HELLO,
            buildJsonObject {
                put("v", 1)
                put("token", "abc12345678901234567890")
                put("device", "PLK110")
                put("adbPort", 5555)
            },
        )
        val data = TunnelProtocol.Frame(TunnelProtocol.FRAME_DATA, 42, byteArrayOf(1, 2, 3, 4, 5))
        val ping = TunnelProtocol.makePingFrame(1733223344556L, rttMs = 18)

        TunnelProtocol.writeFrame(out, hello)
        TunnelProtocol.writeFrame(out, data)
        TunnelProtocol.writeFrame(out, ping)

        val input = DataInputStream(ByteArrayInputStream(out.toByteArray()))
        val r1 = TunnelProtocol.readFrame(input)
        assertNotNull(r1)
        assertEquals(TunnelProtocol.FRAME_HELLO, r1!!.type)
        assertEquals(0, r1.streamId)
        assertEquals("PLK110", r1.jsonObject()["device"]?.jsonPrimitive?.contentOrNull)

        val r2 = TunnelProtocol.readFrame(input)
        assertNotNull(r2)
        assertEquals(TunnelProtocol.FRAME_DATA, r2!!.type)
        assertEquals(42, r2.streamId)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), r2.payload)

        val r3 = TunnelProtocol.readFrame(input)
        assertNotNull(r3)
        val (ts, extra) = TunnelProtocol.parsePingPong(r3!!.payload)
        assertEquals(1733223344556L, ts)
        assertEquals(18, extra["rttMs"]?.jsonPrimitive?.int)

        assertNull(TunnelProtocol.readFrame(input))
    }

    @Test
    fun pairingCodeParsesAndPersistsInConfigStore() {
        val sha = "a".repeat(64)
        val rawJson = """{"v":1,"host":"100.64.0.9","port":18584,"token":"tok_0123456789abcdef0123456789","sha256":"$sha","adbPort":5555,"pc":"WORKSTATION"}"""
        val code = PAIRING_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(rawJson.encodeToByteArray())

        val store = BridgeConfigStore(MemoryPrefs(), MemorySecrets())
        assertFalse(store.load().isConfigured)

        for (bad in listOf(rawJson.replace("100.64.0.9", "user@pc"), rawJson.replace("\"v\":1", "\"v\":2"))) {
            val value = PAIRING_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bad.encodeToByteArray())
            assertTrue(runCatching { store.applyPairingCode(value) }.isFailure)
            assertFalse(store.load().isConfigured)
        }
        val saved = store.applyPairingCode(code)
        assertTrue(saved.isConfigured)
        assertEquals("100.64.0.9", saved.pcHost)
        assertEquals(18584, saved.tunnelPort)
        assertEquals(5555, saved.localAdbPort)
        assertEquals("WORKSTATION", saved.pcNameHint)
        assertEquals(sha, saved.certSha256)
        assertEquals("tok_0123456789abcdef0123456789", store.token())
    }

    @Test
    fun credentialStaysInSecretsAndPreservesWhitespace() {
        val prefs = MemoryPrefs()
        val secrets = MemorySecrets()
        val store = BridgeConfigStore(prefs, secrets)
        assertTrue(store.load().allowRemoteUnlock)
        assertFalse(store.load().autoUnlockOnConnect)
        assertFalse(store.load().hasUnlockCredential)
        val credential = " ${UUID.randomUUID()} ~ "
        store.saveUnlockCredential(credential)
        assertEquals(credential, secrets.get("unlock_credential"))
        assertNull(prefs.get("unlock_credential"))
        assertTrue(store.load().hasUnlockCredential)
        assertFalse(store.load().toString().contains(credential))
        for (bad in listOf("", "x".repeat(65), "line\nbreak", "\t", "\u007f", "汉字")) {
            val error = runCatching { store.saveUnlockCredential(bad) }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException)
            assertEquals(credential, store.unlockCredential())
        }
        store.saveUnlockCredential(" ")
        store.saveUnlockCredential("~".repeat(64))
        store.setAllowRemoteUnlock(false)
        store.setAutoUnlockOnConnect(true)
        val reloaded = BridgeConfigStore(prefs, secrets)
        assertFalse(reloaded.load().allowRemoteUnlock)
        assertTrue(reloaded.load().autoUnlockOnConnect)
        reloaded.clearUnlockCredential()
        assertNull(secrets.get("unlock_credential"))
        assertEquals("", store.unlockCredential())
        assertFalse(store.load().hasUnlockCredential)
    }

    private fun controlConfig(secret: String, allowed: Boolean = true, auto: Boolean = false) = daemonConfig(
        BridgeSettings(pcHost = "127.0.0.1", deviceName = "Test"), "test-token", "a".repeat(64), secret, allowed, auto,
    )

    private fun request(action: String) = JSONObject().put("action", action)

    @Test
    fun controlResponseRespectsModeAndNeverPublishesSecrets() {
        val secret = UUID.randomUUID().toString()
        val config = BridgeEngine.Config(controlConfig(secret, auto = true).toJson())
        val unlock = request("unlock").toString().encodeToByteArray()
        val lock = request("lock").toString().encodeToByteArray()
        val forward = BridgeEngine(config, null)
        assertEquals("adb_forward", forward.snapshot().getString("unlockMode"))
        assertEquals(secret, forward.controlResponse(unlock).getString("credential"))
        assertFalse(forward.controlResponse(lock).has("credential"))
        val local = BridgeEngine(config, null, { req ->
            assertEquals("unlock", req.getString("action"))
            JSONObject().put("ok", true).put("mode", "root_local").put("state", "unlocked")
                .put("credential", secret).put("unlockCredential", secret)
        }, "root_local")
        val response = local.controlResponse(unlock)
        assertTrue(response.getBoolean("ok"))
        assertEquals("root_local", response.getString("mode"))
        assertFalse(response.toString().contains(secret))
        for (engine in listOf(local, forward)) {
            val snapshot = engine.snapshot()
            assertTrue(snapshot.getBoolean("unlockConfigured"))
            assertTrue(snapshot.getBoolean("allowRemoteUnlock"))
            assertTrue(snapshot.getBoolean("autoUnlockOnConnect"))
            assertFalse(snapshot.toString().contains(secret))
            assertFalse(snapshot.has("unlockCredential"))
        }
        val throwing = BridgeEngine(config, null, { error(secret) }, "root_local")
        assertFalse(throwing.controlResponse(unlock).toString().contains(secret))
        assertFalse(throwing.snapshot().toString().contains(secret))
        val disabled = BridgeEngine(controlConfig(secret, allowed = false), null)
        assertEquals("disabled", disabled.snapshot().getString("unlockMode"))
        for (payload in listOf(lock, unlock)) {
            assertEquals("REMOTE_UNLOCK_DISABLED", disabled.controlResponse(payload).getString("code"))
        }
        val empty = BridgeEngine(controlConfig(""), null)
        assertEquals("NO_CREDENTIAL", empty.controlResponse(unlock).getString("code"))
        assertTrue(empty.controlResponse(lock).getBoolean("ok"))
        val legacy = BridgeEngine.Config(config.toJson().apply {
            remove("unlockCredential"); remove("allowRemoteUnlock"); remove("autoUnlockOnConnect")
        })
        assertEquals("", legacy.unlockCredential)
        assertFalse(legacy.allowRemoteUnlock)
        assertFalse(legacy.autoUnlockOnConnect)
    }

    @Test
    fun localControlChecksKeyguardBeforeTypingAndUsesDirectArgvOnce() {
        val secret = UUID.randomUUID().toString() + " \"';|&`$(x)"
        val checks = ArrayDeque(listOf(
            "mShowingLockscreen=false", "mDreamingLockscreen=false\nisStatusBarKeyguard=true",
            "mDreamingLockscreen=false", "mShowingLockscreen=true", "mShowingLockscreen=true", "unknown",
        ))
        val commands = mutableListOf<List<String>>()
        val sleeps = mutableListOf<Long>()
        val control = BridgeDaemonRuntime.LocalControl(controlConfig(secret), { args ->
            commands.add(args.toList())
            when (args[0]) {
                "/system/bin/dumpsys" -> checks.removeFirst()
                "/system/bin/wm" -> "Physical size: 1272x2772"
                "/system/bin/input" -> ""
                else -> error("Unexpected executable")
            }
        }, { sleeps.add(it) })
        val wakeup = listOf("/system/bin/input", "keyevent", "KEYCODE_WAKEUP")
        val check = listOf("/system/bin/dumpsys", "window")
        assertEquals("already_unlocked", control.handle(request("unlock")).getString("state"))
        assertEquals(listOf(check, wakeup), commands)
        commands.clear()
        assertEquals("unlocked", control.handle(request("unlock")).getString("state"))
        assertEquals(listOf(400L, 800L, 300L, 1200L), sleeps)
        assertEquals(listOf(check, wakeup, listOf("/system/bin/wm", "size"),
            listOf("/system/bin/input", "swipe", "636", "2273", "636", "887", "220"),
            listOf("/system/bin/input", "text", secret.replace(" ", "%s")),
            listOf("/system/bin/input", "keyevent", "KEYCODE_ENTER"), check), commands)
        commands.clear()
        val failed = control.handle(request("unlock"))
        assertEquals("UNLOCK_FAILED", failed.getString("code"))
        assertFalse(failed.toString().contains(secret))
        assertEquals(1, commands.count { it[1] == "text" })
        assertEquals(2, commands.count { it == check })
        commands.clear()
        assertFalse(control.handle(request("unlock")).getBoolean("ok"))
        assertEquals(listOf(check), commands)
        assertEquals("locked", control.handle(request("lock")).getString("state"))
        assertEquals(listOf("/system/bin/input", "keyevent", "KEYCODE_SLEEP"), commands.last())
    }

    @Test
    fun rootPreservesLiteralSpaceEscapeAndSubmitsOnlyOnce() {
        val secret = UUID.randomUUID().toString() + "%s ' %s;"
        val typed = StringBuilder()
        var enters = 0
        var locked = true
        val control = BridgeDaemonRuntime.LocalControl(controlConfig(secret), { args ->
            when (args[1]) {
                "text" -> typed.append(args[2].replace("%s", " "))
                "keyevent" -> if (args[2] == "KEYCODE_ENTER") { enters++; locked = false }
            }
            "mDreamingLockscreen=$locked"
        }, { })
        assertEquals("unlocked", control.handle(request("unlock")).getString("state"))
        assertEquals(secret, typed.toString())
        assertEquals(1, enters)
    }

    @Test
    fun rootAutoUnlockIsOptInSingleFlightAndCooledDownAfterFailure() {
        val secret = UUID.randomUUID().toString()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val checks = AtomicInteger()
        val typed = AtomicInteger()
        val runner = BridgeDaemonRuntime.CommandRunner { args ->
            if (args[1] == "text") typed.incrementAndGet()
            if (args[1] == "window") {
                if (checks.incrementAndGet() == 1) {
                    entered.countDown()
                    release.await(3, TimeUnit.SECONDS)
                } else completed.countDown()
            }
            "mDreamingLockscreen=true"
        }
        val connected = JSONObject().put("phase", "CONNECTED")
        val disconnected = JSONObject().put("phase", "RECONNECTING")
        for (config in listOf(controlConfig(secret), controlConfig("", auto = true), controlConfig(secret, false, true))) {
            BridgeDaemonRuntime.LocalControl(config, runner) { }.changed(connected)
        }
        assertFalse(entered.await(100, TimeUnit.MILLISECONDS))
        val control = BridgeDaemonRuntime.LocalControl(controlConfig(secret, auto = true), runner) { }
        control.changed(connected)
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        assertEquals("CONTROL_BUSY", control.handle(request("unlock")).getString("code"))
        repeat(5) { control.changed(connected) }
        release.countDown()
        assertTrue(completed.await(2, TimeUnit.SECONDS))
        control.changed(disconnected)
        control.changed(connected)
        assertEquals(1, typed.get())
        assertEquals(2, checks.get())
    }

    @Test
    fun daemonConfigAndAtomicStatusRoundTrip() {
        val dir = Files.createTempDirectory("bridge-status").toFile()
        try {
            val config = daemonConfig(BridgeSettings(pcHost = "127.0.0.1", deviceName = "测试手机", hasToken = true), "test-token", "a".repeat(64))
            val configFile = File(dir, "config.json").apply { writeText(config.toJson().toString()) }
            val decoded = BridgeEngine.Config(BridgeDaemonRuntime.readJson(configFile))
            assertEquals("测试手机", decoded.deviceName)
            assertEquals(config.token, decoded.token)
            val secret = UUID.randomUUID().toString()
            val engine = BridgeEngine(BridgeEngine.Config(decoded.toJson().put("unlockCredential", secret)), null)
            val statusFile = File(dir, "status.json")
            val json = engine.snapshot().put("phase", "CONNECTED").put("pcName", "PC").put("rttMs", 7)
                .put("bytesUp", 1234L).put("bytesDown", 5678L).put("connectedSinceMs", 123L)
            val events = org.json.JSONArray()
            repeat(35) { events.put(org.json.JSONObject().put("time", "12:00").put("message", "event-$it")) }
            json.put("events", events)
            BridgeDaemonRuntime.writeStatus(statusFile, json, 1234)
            repeat(10) { BridgeDaemonRuntime.writeStatus(statusFile, json.put("totalStreams", it), 1234) }
            val restored = snapshotFromJson(BridgeDaemonRuntime.readJson(statusFile), RuntimeMode.ROOT_DAEMON)
            assertEquals(RuntimeMode.ROOT_DAEMON, restored.runtimeMode)
            assertEquals(1234L, restored.pid)
            assertEquals(7, restored.rttMs)
            assertEquals(1234L, restored.bytesUp)
            assertEquals(5678L, restored.bytesDown)
            assertEquals(9L, restored.totalStreams)
            assertEquals(30, restored.events.size)
            assertFalse(File(dir, "status.json.tmp").exists())
            assertFalse(statusFile.readText().contains(config.token))
            assertFalse(statusFile.readText().contains(secret))
            assertFalse(statusFile.readText().contains("unlockCredential"))
            assertTrue(BridgeDaemonRuntime.readJson(statusFile).getBoolean("unlockConfigured"))
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun bootScriptUsesStandaloneDexAndSafeShell() {
        val script = RootDaemonController.generateBootScript()
        for (required in listOf("service.adb.tcp.port", "CLASSPATH=", "app_process64", "BridgeDaemonMain", "sys.boot_completed", "daemon.pid", "kill -0", "nohup")) {
            assertTrue("Missing $required", script.contains(required))
        }
        assertFalse(script.contains("\r"))
        assertEquals("'a'\"'\"'b'", RootDaemonController.quote("a'b"))
        val sh = listOf("D:/Git/usr/bin/sh.exe", "D:/DevTools/Git/usr/bin/sh.exe", "/bin/sh").firstOrNull { File(it).isFile }
        if (sh != null) {
            val file = File.createTempFile("bridge-boot", ".sh")
            try {
                file.writeText(script)
                val process = ProcessBuilder(sh, "-n", file.absolutePath).redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().readText()
                assertEquals(output, 0, process.waitFor())
            } finally { file.delete() }
        }
    }

    private class FakeKeepAlive : io.github.bytejuno.thetacore.sdk.KeepAliveBridge {
        override val supported = true
        var acquired = 0
        var released = 0
        val updates = java.util.concurrent.CopyOnWriteArrayList<String>()
        private val ids = mutableSetOf<String>()
        override fun activeLeaseIds(): Set<String> = ids.toSet()
        override fun acquire(id: String, title: String, detail: String): io.github.bytejuno.thetacore.sdk.KeepAliveLease {
            assertEquals("pc_bridge_tunnel", id)
            assertEquals(BridgeL10n.settingsTitle(), title)
            acquired++; ids.add(id)
            return object : io.github.bytejuno.thetacore.sdk.KeepAliveLease {
                override val id = id
                override fun updateStatus(title: String, detail: String) { updates.add("$title $detail") }
                override fun release() { released++; ids.remove(id) }
            }
        }
    }

    private class FakeDaemon : DaemonControl {
        var active: BridgeStatusSnapshot? = null
        var restarts = 0
        var stops = 0
        var syncs = 0
        override fun readDaemonStatus() = active
        override fun isInstalled() = true
        override fun restartDaemon() { restarts++ }
        override fun stopDaemon() { stops++; active = null }
        override fun syncConfigAndRestartIfInstalled(settings: BridgeSettings, token: String, certSha256: String, unlockCredential: String) { syncs++ }
    }

    @Test
    fun keepAliveAndRootConsoleNeverOpenCompetingEngine() = runBlocking {
        val store = BridgeConfigStore(MemoryPrefs(), MemorySecrets())
        store.save("127.0.0.1", ServerSocket(0).use { it.localPort }, 5555, "Test", false, "test-token", "a".repeat(64))
        val keepAlive = FakeKeepAlive()
        val daemon = FakeDaemon()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var created = 0
        lateinit var streamListener: BridgeEngine.Listener
        val client = BridgeTunnelClient(store, scope, HostKeepAliveCompat.from(keepAlive), daemon = daemon,
            engineFactory = { config, listener -> streamListener = listener; created++; BridgeEngine(config, listener) })
        try {
            client.connect().join()
            assertEquals(1, created)
            assertEquals(1, keepAlive.acquired)
            assertEquals(RuntimeMode.HOST_KEEP_ALIVE, client.status.value.runtimeMode)
            assertTrue(keepAlive.updates.isNotEmpty())
            // Simulate the final status callback on an interrupted forwarding thread.
            val callback = java.util.concurrent.FutureTask<Boolean> {
                Thread.currentThread().interrupt()
                streamListener.changed(JSONObject().put("phase", "RECONNECTING"))
                Thread.currentThread().isInterrupted
            }
            Thread(callback, "pc-bridge-stream").start()
            assertTrue(callback.get(5, java.util.concurrent.TimeUnit.SECONDS))
            client.setKeepAlive(false).join()
            assertEquals(1, keepAlive.released)
            assertFalse(store.load().keepAliveInBackground)
            client.setKeepAlive(true).join()
            assertEquals(2, keepAlive.acquired)
            daemon.active = BridgeStatusSnapshot(runtimeMode = RuntimeMode.ROOT_DAEMON, phase = ConnectionPhase.CONNECTED, pid = 321)
            client.refreshStatus()
            assertEquals(2, keepAlive.released)
            assertEquals(RuntimeMode.ROOT_DAEMON, client.status.value.runtimeMode)
            client.connect().join()
            assertEquals(1, daemon.restarts)
            assertEquals(1, created)
            client.configChanged().join()
            assertEquals(1, daemon.syncs)
            assertEquals(1, created)
            daemon.active = null
            client.refreshStatus()
            assertEquals(2, created) // daemon death -> local fallback
            assertEquals(3, keepAlive.acquired)
            client.disconnect().join()
            assertEquals(3, keepAlive.released)
            assertTrue(keepAlive.activeLeaseIds().isEmpty())
            daemon.active = BridgeStatusSnapshot(runtimeMode = RuntimeMode.ROOT_DAEMON, pid = 321)
            client.connect().join()
            assertEquals(2, created)
            client.disconnect().join()
            assertEquals(1, daemon.stops)
            client.connect().join()
            client.dispose()
            assertEquals(keepAlive.acquired, keepAlive.released)
        } finally { client.dispose(); scope.cancel() }
    }

    @Test
    fun multiProfileAndMultiHostMergeSwitchPromoteAndDelete() {
        val prefs = MemoryPrefs()
        val secrets = MemorySecrets()
        val store = BridgeConfigStore(prefs, secrets)

        val certA = "a".repeat(64)
        val certB = "b".repeat(64)
        val tokenA = "tokA".repeat(8)
        val tokenB = "tokB".repeat(8)

        fun pairingCode(host: String, hosts: List<String>, token: String, cert: String, pc: String): String {
            val payload = JSONObject().apply {
                put("v", 1); put("host", host); put("hosts", org.json.JSONArray(hosts))
                put("port", 18584); put("token", token); put("sha256", cert); put("adbPort", 5555); put("pc", pc)
            }.toString()
            return PAIRING_PREFIX + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(payload.encodeToByteArray())
        }

        store.setLocalAdbPort(36101)
        // 1. Pair PC-A with Tailscale + LAN hosts
        val s1 = store.applyPairingCode(pairingCode("100.64.0.1", listOf("100.64.0.1", "192.168.1.10"), tokenA, certA, "PC-A"))
        assertEquals(36101, s1.localAdbPort)
        store.setLocalAdbPort(36102)
        assertEquals(1, s1.profiles.size)
        assertEquals(listOf("100.64.0.1", "192.168.1.10"), s1.effectiveHosts)
        assertEquals(tokenA, store.token())

        // 2. Pair same PC-A again with a new Wi-Fi LAN IP -> merges into same profile, no duplicate!
        val s2 = store.applyPairingCode(pairingCode("10.18.129.235", listOf("10.18.129.235"), tokenA, certA, "PC-A"))
        assertEquals(36102, s2.localAdbPort)
        assertEquals(1, s2.profiles.size)
        assertEquals(listOf("10.18.129.235", "100.64.0.1", "192.168.1.10"), s2.effectiveHosts)

        // 3. Pair a second PC (PC-B, different cert) -> creates a second profile while preserving PC-A
        val s3 = store.applyPairingCode(pairingCode("100.64.0.2", listOf("100.64.0.2"), tokenB, certB, "PC-B"))
        assertEquals(2, s3.profiles.size)
        assertEquals("PC-B", s3.pcNameHint)
        assertEquals(tokenB, store.token())

        // 4. Switch back to PC-A, add/promote/remove backup host
        val idA = profileIdForCert(certA)
        val s4 = store.selectProfile(idA)
        assertEquals("PC-A", s4.pcNameHint)
        assertEquals(tokenA, store.token())
        val s5 = store.addHostToActive("192.168.8.100")
        assertTrue(s5.effectiveHosts.contains("192.168.8.100"))
        val s6 = store.promoteHostInActive("100.64.0.1")
        assertEquals("100.64.0.1", s6.pcHost)
        val s7 = store.removeHostFromActive("192.168.1.10")
        assertFalse(s7.effectiveHosts.contains("192.168.1.10"))

        // 5. Delete PC-A -> automatically selects remaining PC-B
        val s8 = store.deleteProfile(idA)
        assertEquals(1, s8.profiles.size)
        assertEquals("PC-B", s8.pcNameHint)
        assertEquals(tokenB, store.token())
    }

    @Test
    fun bridgeEngineFailsOverAutomaticallyToNextReachableHost() = runBlocking {
        val serverScript = File("../../../pc/bridge_server.py").canonicalFile
        val resolvedScript = if (serverScript.isFile) serverScript else File("../../pc/bridge_server.py").canonicalFile
        assumeTrue("PC bridge_server.py not found", resolvedScript.isFile)

        val stateDir = Files.createTempDirectory("theta-bridge-failover").toFile()
        val tunnelPort = ServerSocket(0).use { it.localPort }
        val localAdbPort = ServerSocket(0).use { it.localPort }
        val webPort = ServerSocket(0).use { it.localPort }
        val proc = ProcessBuilder(
            "python", resolvedScript.absolutePath,
            "--tunnel-host", "127.0.0.1",
            "--tunnel-port", tunnelPort.toString(),
            "--adb-port", localAdbPort.toString(),
            "--web-port", webPort.toString(),
            "--state-dir", stateDir.absolutePath,
            "--no-adb",
        ).redirectErrorStream(true).start()
        var engine: BridgeEngine? = null
        try {
            val deadline = System.currentTimeMillis() + 10_000
            var certSha = ""
            var token = ""
            while (System.currentTimeMillis() < deadline) {
                val cfgFile = File(stateDir, "config.json")
                if (cfgFile.isFile) {
                    val statusText = runCatching {
                        java.net.URL("http://127.0.0.1:$webPort/api/status").readText()
                    }.getOrNull()
                    if (statusText != null) {
                        certSha = JSONObject(statusText).getString("certSha256")
                        token = JSONObject(cfgFile.readText()).getString("token")
                        break
                    }
                }
                delay(100)
            }
            assertTrue("PC server did not start", certSha.length == 64 && token.isNotEmpty())
            val settings = BridgeSettings(
                pcHost = "unreachable.invalid",
                pcHosts = listOf("unreachable.invalid", "127.0.0.1"),
                tunnelPort = tunnelPort,
                localAdbPort = 5555,
                hasToken = true,
                certSha256 = certSha,
            )
            engine = BridgeEngine(daemonConfig(settings, token, certSha), null)
            engine.start()
            val connDeadline = System.currentTimeMillis() + 12_000
            while (System.currentTimeMillis() < connDeadline && engine.snapshot().optString("phase") != "CONNECTED") {
                delay(100)
            }
            val snap = engine.snapshot()
            assertEquals("CONNECTED", snap.getString("phase"))
            assertEquals("127.0.0.1", snap.getString("pcHost"))
        } finally {
            engine?.close()
            proc.destroyForcibly().waitFor()
            stateDir.deleteRecursively()
        }
    }

    @Test
    fun rootDaemonOutdatedCheckAndSyncRefreshStaleApk() {
        val tempDir = Files.createTempDirectory("pcbridge-root-sync").toFile()
        try {
            val currentApk = File(tempDir, "plugin-v121.apk").apply { writeText("new-apk-bytes") }
            val currentHash = RootDaemonController.sha256Hex(currentApk)
            val staleHash = "0".repeat(64)
            var installedHash = staleHash
            val commands = mutableListOf<String>()
            val context = object : android.content.ContextWrapper(null) {
                override fun getCacheDir(): File = tempDir
            }
            val now = System.currentTimeMillis()
            val statusJson = JSONObject().apply {
                put("phase", "CONNECTED")
                put("pid", 4242)
                put("updatedAtMs", now)
            }.toString()
            val controller = RootDaemonController(
                appContext = context,
                commandRunner = { cmd, _ ->
                    commands.add(cmd)
                    when {
                        cmd == "id" -> "uid=0(root)"
                        cmd.startsWith("sha256sum ") -> "$installedHash  /data/adb/theta-pc-bridge/plugin.apk"
                        cmd.startsWith("cat /data/adb/theta-pc-bridge/status.json") -> statusJson
                        cmd.contains("plugin.apk.tmp") -> {
                            installedHash = currentHash
                            ""
                        }
                        else -> ""
                    }
                },
                apkResolver = { currentApk },
            )
            assertTrue(controller.isDaemonOutdated())
            val settings = BridgeSettings(pcHost = "100.64.0.10", hasToken = true, certSha256 = "a".repeat(64))
            controller.syncConfigAndRestartIfInstalled(settings, "t".repeat(32), "a".repeat(64), "123456")
            assertTrue("Expected outdated APK to be copied atomically", commands.any { it.contains("plugin.apk.tmp") })
            assertTrue("Expected config.json to be written atomically", commands.any { it.contains("config.json.tmp") })
            assertFalse(controller.isDaemonOutdated())

            commands.clear()
            controller.syncConfigAndRestartIfInstalled(settings, "t".repeat(32), "a".repeat(64), "123456")
            assertFalse("Up-to-date APK should not be re-copied", commands.any { it.contains("plugin.apk.tmp") })
            assertTrue("config.json should still sync", commands.any { it.contains("config.json.tmp") })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun missingKeepAliveApiFallsBackWithoutCrashing() = runBlocking {
        val context = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader,
            arrayOf(io.github.bytejuno.thetacore.sdk.PluginContext::class.java)) { _, method, _ ->
            if (method.name == "getKeepAlive") throw NoSuchMethodError("API 1 host")
            null
        } as io.github.bytejuno.thetacore.sdk.PluginContext
        assertNull(HostKeepAliveCompat.from(context))
    }

    @Test
    fun daemonProcessInteroperatesWithoutKotlinOrHostRuntime() = runBlocking { runPythonInterop(true) }

    @Test
    fun kotlinClientInteroperatesWithPythonBridgeServerEndToEnd() = runBlocking { runPythonInterop(false) }

    @Test
    fun rootControlInteroperatesWithPythonWithoutForwardingCredential() = runBlocking {
        runPythonInterop(standalone = false, rootControl = true)
    }

    private suspend fun runPythonInterop(standalone: Boolean, rootControl: Boolean = false) {

        val serverScript = File("../../../pc/bridge_server.py").canonicalFile
        val resolvedScript = if (serverScript.isFile) serverScript else File("../../pc/bridge_server.py").canonicalFile
        assumeTrue("PC bridge_server.py not found", resolvedScript.isFile)

        val stateDir = Files.createTempDirectory("theta-bridge-e2e").toFile()
        val fakeAdbServer = ServerSocket(0)
        val fakeAdbPort = fakeAdbServer.localPort
        val tunnelPort = ServerSocket(0).use { it.localPort }
        val localAdbPort = ServerSocket(0).use { it.localPort }
        val webPort = ServerSocket(0).use { it.localPort }

        val echoThread = Thread {
            while (!fakeAdbServer.isClosed) {
                try {
                    val sock = fakeAdbServer.accept()
                    Thread {
                        sock.use { s ->
                            val buf = ByteArray(1024)
                            val n = s.getInputStream().read(buf)
                            if (n > 0) {
                                s.getOutputStream().write("PONG-ADB:".encodeToByteArray() + buf.copyOf(n))
                                s.getOutputStream().flush()
                            }
                        }
                    }.start()
                } catch (_: Exception) {
                    break
                }
            }
        }.apply { isDaemon = true; start() }

        // Exercise the real HTTP and TLS control path. Only the host-mode ADB runner is simulated.
        val python = if (standalone || rootControl) listOf("python", resolvedScript.absolutePath) else listOf(
            "python", "-c", """
                import bridge_server as bridge
                async def mock_adb(self, *args):
                    if args[-1].startswith('dumpsys window'):
                        return 'mDreamingLockscreen=false'
                    assert args[-1] == 'input keyevent KEYCODE_WAKEUP'
                    return ''
                bridge.BridgeServer._run_adb = mock_adb
                bridge.main()
            """.trimIndent(),
        )
        val proc = ProcessBuilder(
            *python.toTypedArray(),
            "--tunnel-host", "127.0.0.1",
            "--tunnel-port", tunnelPort.toString(),
            "--adb-port", localAdbPort.toString(),
            "--web-port", webPort.toString(),
            "--state-dir", stateDir.absolutePath,
            "--show-pairing-code",
            "--no-adb",
        ).directory(resolvedScript.parentFile).redirectErrorStream(true).start()

        fun web(path: String, method: String = "GET"): JSONObject {
            val connection = URL("http://127.0.0.1:$webPort$path").openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 3000
                connection.readTimeout = 8000
                connection.requestMethod = method
                return JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            } finally { connection.disconnect() }
        }

        val clientScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var daemonProcess: Process? = null
        var liveClient: BridgeTunnelClient? = null
        try {
            // Wait until server generates config.json & bridge.crt and starts listening
            val reader = proc.inputStream.bufferedReader()
            var pairingCode: String? = null
            val deadline = System.currentTimeMillis() + 10_000L
            while (System.currentTimeMillis() < deadline && pairingCode == null) {
                if (reader.ready()) {
                    val line = reader.readLine()?.trim() ?: break
                    if (line.startsWith(PAIRING_PREFIX)) {
                        pairingCode = line
                    }
                } else {
                    delay(50)
                }
            }
            assertNotNull("Expected TBRIDGE1 pairing code from Python server", pairingCode)

            val store = BridgeConfigStore(MemoryPrefs(), MemorySecrets())
            val parsed = parsePairingCode(pairingCode!!)
            store.save(
                pcHost = "127.0.0.1",
                tunnelPort = tunnelPort,
                localAdbPort = fakeAdbPort,
                deviceName = "PLK110-Test",
                autoConnect = false,
                token = parsed.token,
                certSha256 = parsed.certSha256,
            )

            val keepAlive = FakeKeepAlive()
            val daemonStatus = File(stateDir, "status.json")
            val secret = UUID.randomUUID().toString()
            val localChecks = AtomicInteger()
            if (standalone) {
                val daemonConfigFile = File(stateDir, "daemon-config.json").apply {
                    writeText(daemonConfig(store.load(), store.token(), store.certSha256()).toJson().toString())
                }
                // Deliberately omit Kotlin stdlib, coroutines, serialization, SDK and android.jar.
                val classpath = listOf(BridgeDaemonMain::class.java, BridgeEngine::class.java, org.json.JSONObject::class.java)
                    .map { File(requireNotNull(it.protectionDomain).codeSource.location.toURI()).absolutePath }.distinct().joinToString(File.pathSeparator)
                // The sandbox's Windows child JVM cannot reach its native entropy provider.
                // Supply cryptographic entropy from this already initialized JVM (test-only).
                val entropy = File(stateDir, "test-entropy.bin").apply {
                    writeBytes(ByteArray(65536).also { java.security.SecureRandom().nextBytes(it) })
                }
                daemonProcess = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").absolutePath,
                    "-Djava.security.egd=${entropy.toURI()}",
                    "-cp", classpath, BridgeDaemonMain::class.java.name, daemonConfigFile.absolutePath, daemonStatus.absolutePath)
                    .redirectErrorStream(true).redirectOutput(File(stateDir, "daemon.log")).start()
            } else {
                store.saveUnlockCredential(secret)
                liveClient = BridgeTunnelClient(store, clientScope, HostKeepAliveCompat.from(keepAlive),
                    engineFactory = { config, listener ->
                        if (rootControl) {
                            val controls = BridgeDaemonRuntime.LocalControl(config, { args ->
                                if (args[1] == "window") localChecks.incrementAndGet()
                                "mShowingLockscreen=false"
                            }, { })
                            BridgeEngine(config, listener, controls, "root_local")
                        } else BridgeEngine(config, listener)
                    })
                liveClient.connect().join()
            }
            fun snapshot(): BridgeStatusSnapshot = if (standalone) {
                runCatching { snapshotFromJson(BridgeDaemonRuntime.readJson(daemonStatus), RuntimeMode.ROOT_DAEMON) }.getOrDefault(BridgeStatusSnapshot())
            } else liveClient!!.status.value

            // Wait for TLS handshake + token auth + CONNECTED state
            val connectDeadline = System.currentTimeMillis() + 8_000L
            while (System.currentTimeMillis() < connectDeadline &&
                snapshot().phase != ConnectionPhase.CONNECTED
            ) {
                delay(50)
            }
            assertEquals(
                "Expected CONNECTED, lastError=${snapshot().lastError}, daemonLog=${File(stateDir, "daemon.log").takeIf { it.exists() }?.readText().orEmpty()}",
                ConnectionPhase.CONNECTED,
                snapshot().phase,
            )
            assertEquals(localAdbPort, snapshot().pcLocalAdbPort)

            // Wait briefly for first PING/PONG RTT measurement
            val pingDeadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < pingDeadline && snapshot().rttMs == null) {
                delay(50)
            }
            assertNotNull("Expected live RTT from PONG", snapshot().rttMs)

            val capabilities = web("/api/status")
            val mode = when {
                standalone -> "disabled"
                rootControl -> "root_local"
                else -> "adb_forward"
            }
            assertEquals(mode, capabilities.getString("unlockMode"))
            assertEquals(!standalone, capabilities.getBoolean("unlockConfigured"))
            assertTrue(capabilities.getBoolean("allowRemoteUnlock"))
            assertFalse(capabilities.getBoolean("autoUnlockOnConnect"))
            assertFalse(capabilities.toString().contains(secret))
            val result = web("/api/device/unlock", "POST")
            assertFalse(result.has("credential"))
            assertFalse(result.toString().contains(secret))
            if (standalone) {
                assertEquals("NO_CREDENTIAL", result.getString("code"))
            } else {
                assertEquals(mode, result.getString("mode"))
                assertEquals("already_unlocked", result.getString("state"))
                assertEquals(if (rootControl) 1 else 0, localChecks.get())
            }

            // Check that ADB multiplexing still works after a control request.
            Socket("127.0.0.1", localAdbPort).use { sock ->
                sock.soTimeout = 5_000
                sock.getOutputStream().write("hello-theta".encodeToByteArray())
                sock.getOutputStream().flush()
                val buf = ByteArray(64)
                val n = sock.getInputStream().read(buf)
                assertTrue(n > 0)
                assertEquals("PONG-ADB:hello-theta", buf.copyOf(n).decodeToString())
            }

            val trafficDeadline = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < trafficDeadline && (snapshot().bytesUp == 0L || snapshot().bytesDown == 0L)) delay(50)
            assertTrue(snapshot().bytesUp > 0)
            assertTrue(snapshot().bytesDown > 0)
            if (standalone) {
                assertTrue("Expected a daemon PID", snapshot().pid!! > 0)
                assertEquals(RuntimeMode.ROOT_DAEMON, snapshot().runtimeMode)
                // The status file is emitted by the isolated process, not synthesized by the host.
            } else {
                assertTrue(
                    keepAlive.updates.any {
                        (it.contains("已连接") || it.contains("Connected")) && it.contains("ADB:")
                    },
                )
                liveClient!!.disconnect().join()
                assertEquals(keepAlive.acquired, keepAlive.released)
            }
        } finally {
            liveClient?.dispose()
            daemonProcess?.destroy()
            daemonProcess?.let { process ->
                if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
            }
            clientScope.cancel()
            runCatching { fakeAdbServer.close() }
            proc.destroyForcibly().waitFor()
            stateDir.deleteRecursively()
        }
    }

    @Test
    fun settingsMetadataAndValidationSwitchDynamicallyByLocale() {
        val prev = java.util.Locale.getDefault()
        val store = BridgeConfigStore(MemoryPrefs(), MemorySecrets())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = BridgeTunnelClient(store, scope)
        val page = PcBridgeSettingsPage(store, client, appContext = null)
        try {
            java.util.Locale.setDefault(java.util.Locale.SIMPLIFIED_CHINESE)
            assertEquals("电脑桥接", page.title)
            assertEquals("TLS 1.3 反向隧道 · 多电脑配置与 Root 守护", page.summary)
            val zhErr = runCatching { parsePairingCode("BAD") }.exceptionOrNull()?.message.orEmpty()
            assertTrue(zhErr.contains("配对码格式无效"))

            java.util.Locale.setDefault(java.util.Locale.ENGLISH)
            assertEquals("PC Bridge", page.title)
            assertEquals("TLS 1.3 reverse tunnel · Multi-PC profiles & Root daemon", page.summary)
            val enErr = runCatching { parsePairingCode("BAD") }.exceptionOrNull()?.message.orEmpty()
            assertTrue(enErr.contains("Invalid pairing code format"))
        } finally {
            client.dispose()
            scope.cancel()
            java.util.Locale.setDefault(prev)
        }
    }
}
