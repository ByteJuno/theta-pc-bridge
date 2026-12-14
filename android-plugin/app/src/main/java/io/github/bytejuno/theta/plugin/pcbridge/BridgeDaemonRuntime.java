package io.github.bytejuno.theta.plugin.pcbridge;

import org.json.JSONObject;
import java.io.*;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static io.github.bytejuno.theta.plugin.pcbridge.BridgeEngine.failure;
import static io.github.bytejuno.theta.plugin.pcbridge.BridgeEngine.put;

/** Standalone process lifecycle and durable, public (but credential-free) status. */
public final class BridgeDaemonRuntime {
    private BridgeDaemonRuntime() { }
    public static JSONObject readJson(File path) throws Exception {
        String text = new String(Files.readAllBytes(path.toPath()), StandardCharsets.UTF_8);
        try { return new JSONObject(text); }
        catch (Exception ignored) { throw new IOException("Invalid bridge JSON"); }
    }
    public static synchronized void writeStatus(File path, JSONObject status, long pid) throws Exception {
        JSONObject json = BridgeEngine.copy(status);
        json.remove("unlockCredential");
        json.remove("credential");
        BridgeEngine.put(json, "pid", pid); BridgeEngine.put(json, "updatedAtMs", System.currentTimeMillis());
        File tmp = new File(path.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(BridgeEngine.bytes(json.toString())); out.getFD().sync();
        }
        if (!tmp.setReadable(true, false) || !tmp.setWritable(false, false) || !tmp.setWritable(true, true))
            throw new IOException("Cannot set status permissions");
        try { Files.move(tmp.toPath(), path.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (AtomicMoveNotSupportedException e) {
            // Same-directory rename is atomic on Android's Linux filesystems.
            if (!tmp.renameTo(path)) throw new IOException("Cannot rename status file", e);
        }
    }

    interface CommandRunner { String run(String... argv) throws Exception; }
    interface Sleeper { void sleep(long millis) throws InterruptedException; }

    private static String runCommand(String... argv) throws Exception {
        Process process = new ProcessBuilder(argv).redirectErrorStream(true).start();
        // dumpsys can fill a pipe before exit. Drain it without inheriting daemon.log.
        FutureTask<String> output = new FutureTask<>(() -> {
            try (InputStream in = process.getInputStream()) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        });
        BridgeEngine.thread("pc-bridge-command", output).start();
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS) || process.exitValue() != 0)
                throw new IOException("Device command failed");
            return output.get(1, TimeUnit.SECONDS);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    static final class LocalControl implements BridgeEngine.ControlHandler, BridgeEngine.Listener {
        private static final String INPUT = "/system/bin/input";
        private static final Pattern KEYGUARD = Pattern.compile(
                "\\b(?:mDreamingLockscreen|isStatusBarKeyguard|mShowingLockscreen)=(true|false)\\b");
        private static final Pattern SIZE = Pattern.compile("(\\d+)x(\\d+)");
        private final BridgeEngine.Config config;
        private final CommandRunner commands;
        private final Sleeper delay;
        private final AtomicBoolean busy = new AtomicBoolean();
        private final AtomicLong lastAutoUnlockMs = new AtomicLong(Long.MIN_VALUE);
        private boolean connected;
        private Thread automatic;

        LocalControl(BridgeEngine.Config config, CommandRunner commands, Sleeper delay) {
            this.config = config;
            this.commands = commands;
            this.delay = delay;
        }

        @Override public synchronized void changed(JSONObject status) {
            boolean next = "CONNECTED".equals(status.optString("phase"));
            if (connected == next) return;
            connected = next;
            if (!connected) {
                if (automatic != null) automatic.interrupt();
                return;
            }
            if (!config.autoUnlockOnConnect || !config.allowRemoteUnlock || config.unlockCredential.isEmpty()) return;
            long now = TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
            long last = lastAutoUnlockMs.get();
            if (last != Long.MIN_VALUE && now - last < 15000) return;
            if (!busy.compareAndSet(false, true)) return;
            lastAutoUnlockMs.set(now);
            automatic = BridgeEngine.thread("pc-bridge-auto-unlock", () -> perform("unlock"));
            automatic.start();
        }

        @Override public JSONObject handle(JSONObject request) {
            if (!busy.compareAndSet(false, true)) return failure("CONTROL_BUSY", "设备正在执行锁屏操作");
            return perform(request.optString("action", ""));
        }

        private JSONObject perform(String action) {
            try {
                if ("lock".equals(action)) {
                    commands.run(INPUT, "keyevent", "KEYCODE_SLEEP");
                    return success("locked", "已熄屏锁屏");
                }
                if (!"unlock".equals(action)) return failure("INVALID_ACTION", "不支持的控制操作");
                return unlock();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                return failure("CONTROL_CANCELLED", "设备操作已取消");
            } catch (Exception ignored) {
                return failure("CONTROL_FAILED", "无法确认锁屏状态或执行设备操作");
            } finally {
                busy.set(false);
            }
        }

        private boolean locked() throws Exception {
            Matcher match = KEYGUARD.matcher(commands.run("/system/bin/dumpsys", "window"));
            boolean known = false;
            while (match.find()) {
                known = true;
                if ("true".equals(match.group(1))) return true;
            }
            if (!known) throw new IOException("Unknown keyguard state");
            return false;
        }

        private JSONObject unlock() throws Exception {
            if (!locked()) {
                commands.run(INPUT, "keyevent", "KEYCODE_WAKEUP");
                return success("already_unlocked", "设备已处于解锁状态");
            }
            if (!config.unlockCredential.matches("[ -~]{1,64}"))
                return failure("INVALID_CREDENTIAL", "锁屏密码格式无效");
            commands.run(INPUT, "keyevent", "KEYCODE_WAKEUP");
            delay.sleep(400);
            Matcher size = SIZE.matcher(commands.run("/system/bin/wm", "size"));
            int width = 1080, height = 1920;
            if (size.find()) {
                width = Integer.parseInt(size.group(1));
                height = Integer.parseInt(size.group(2));
            }
            String x = Integer.toString(width / 2);
            commands.run(INPUT, "swipe", x, Integer.toString((int) (height * 0.82)),
                    x, Integer.toString((int) (height * 0.32)), "220");
            delay.sleep(800);
            // Android decodes %s as a space. Separate literal % and s before encoding spaces.
            for (String part : config.unlockCredential.split("(?<=%)(?=s)")) {
                commands.run(INPUT, "text", part.replace(" ", "%s"));
            }
            delay.sleep(300);
            commands.run(INPUT, "keyevent", "KEYCODE_ENTER");
            delay.sleep(1200);
            if (!locked()) return success("unlocked", "已通过 Root 守护解锁");
            JSONObject result = failure("UNLOCK_FAILED", "解锁未成功，已停止重试以避免触发锁屏冷却");
            put(result, "state", "locked");
            return result;
        }

        private static JSONObject success(String state, String message) {
            JSONObject result = new JSONObject();
            put(result, "ok", true);
            put(result, "mode", "root_local");
            put(result, "state", state);
            put(result, "message", message);
            return result;
        }
    }

    public static void main(String[] args) throws Exception {
        if (args == null || args.length != 2) throw new IllegalArgumentException("Expected configPath statusPath");
        File configPath = new File(args[0]), statusPath = new File(args[1]);
        try (RandomAccessFile lockFile = new RandomAccessFile(new File(configPath.getParentFile(), "daemon.lock"), "rw");
             FileLock lock = lockFile.getChannel().tryLock()) {
            if (lock == null) throw new IllegalStateException("Bridge daemon already running");
            BridgeEngine.Config config = new BridgeEngine.Config(readJson(configPath));
            long pid = processId();
            LocalControl controls = new LocalControl(config, BridgeDaemonRuntime::runCommand, Thread::sleep);
            BridgeEngine engine = new BridgeEngine(config, controls, controls, "root_local");
            CountDownLatch stopped = new CountDownLatch(1);
            Thread shutdown = new Thread(() -> {
                engine.close();
                try { writeStatus(statusPath, engine.snapshot(), pid); } catch (Exception ignored) { }
                stopped.countDown();
            }, "pc-bridge-shutdown");
            Runtime.getRuntime().addShutdownHook(shutdown);
            try {
                // On desktop E2E tests the echo port is already listening, so no Android commands run.
                if (!BridgeEngine.probe(config.localAdbPort)) {
                    Process p = new ProcessBuilder("/system/bin/sh", "-c", "setprop service.adb.tcp.port " + config.localAdbPort + " && stop adbd && start adbd")
                            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.INHERIT).start();
                    if (!p.waitFor(10, TimeUnit.SECONDS)) p.destroyForcibly();
                }
                engine.start();
                do { writeStatus(statusPath, engine.snapshot(), pid); } while (!stopped.await(1, TimeUnit.SECONDS));
            } finally {
                engine.close();
                writeStatus(statusPath, engine.snapshot(), pid);
                try { Runtime.getRuntime().removeShutdownHook(shutdown); } catch (IllegalStateException ignored) { }
            }
        }
    }
    private static long processId() throws Exception {
        File stat = new File("/proc/self/stat");
        if (stat.isFile()) return Long.parseLong(new String(Files.readAllBytes(stat.toPath()), StandardCharsets.UTF_8).split(" ")[0]);
        // Desktop JVM only; reflection keeps Android's class verifier independent of java.lang.management.
        Object bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getRuntimeMXBean").invoke(null);
        String name = (String) Class.forName("java.lang.management.RuntimeMXBean").getMethod("getName").invoke(bean);
        return Long.parseLong(name.split("@")[0]);
    }
}
